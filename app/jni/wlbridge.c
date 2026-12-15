/*
 * Minimal zero-dependency rootless Wayland server for ArchDroid.
 * Maps each xdg_toplevel 1:1 to a native Android Activity Surface (ANativeWindow),
 * delegating window layout, stacking, split-screen, and compositing to Android.
 *
 * shortcut: no xdg_popup (immediately closed), real wl_subcompositor, real
 * wl_data_device_manager (clipboard), zwp_text_input_v3 (IME), or SIGBUS guard on
 * unsealed wl_shm pools; upgrade in the daily-GUI interaction pass.
 */
#define _GNU_SOURCE
#include "wlgpu.h"
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#elif defined(__x86_64__)
#define __NR_memfd_create 319
#endif
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ArchDroidWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ArchDroidWL", __VA_ARGS__)

#define MAX_CLIENTS      32
#define MAX_WINS         64
#define MAX_OBJS         65536
#define MAX_FDS          128
#define MAX_PENDING_RELS 128
#define MAX_IN_BUF       (4 * 1024 * 1024)
#define MAX_OUT_BUF      (4 * 1024 * 1024)

enum global_name {
    G_COMPOSITOR = 1,
    G_SHM        = 2,
    G_XDG_BASE   = 3,
    G_SEAT       = 4,
    G_OUTPUT     = 5,
    G_DECO_MGR   = 6,
    G_SUBCOMP    = 7,
    G_DATA_MGR   = 8,
    G_DMABUF     = 9,
    G_FRAC_SCALE = 10,
    G_VIEWPORTER = 11,
};

enum obj_type {
    OBJ_NONE = 0,
    OBJ_DISPLAY,
    OBJ_REGISTRY,
    OBJ_COMPOSITOR,
    OBJ_SURFACE,
    OBJ_REGION,
    OBJ_SHM,
    OBJ_SHM_POOL,
    OBJ_BUFFER,
    OBJ_XDG_BASE,
    OBJ_XDG_POS,
    OBJ_XDG_SURFACE,
    OBJ_XDG_TOPLEVEL,
    OBJ_SEAT,
    OBJ_POINTER,
    OBJ_KEYBOARD,
    OBJ_TOUCH,
    OBJ_OUTPUT,
    OBJ_DECO_MGR,
    OBJ_DECO,
    OBJ_SUBCOMP,
    OBJ_SUBSURFACE,
    OBJ_DATA_MGR,
    OBJ_DATA_DEV,
    OBJ_DATA_SRC,
    OBJ_DMABUF,
    OBJ_DMABUF_PARAMS,
    OBJ_FRAC_SCALE_MGR,
    OBJ_FRAC_SCALE,
    OBJ_VIEWPORTER,
    OBJ_VIEWPORT,
};

struct shm_pool {
    int refs;
    int fd;
    size_t size;
    uint8_t *data;
};

struct shm_buf {
    int refs;
    int is_dmabuf;
    struct wlgpu_buf *gpu;
    struct shm_pool *pool;
    uint32_t offset;
    uint32_t w, h, stride;
    uint32_t format; /* 0 = ARGB8888, 1 = XRGB8888 */
};

struct dmabuf_params {
    int fd;
    uint32_t offset, stride;
    uint64_t modifier;
    int bad;
};

struct wl_surf {
    uint32_t id;
    int win_idx; /* -1 if no toplevel */
    int has_pending_buf;
    struct shm_buf *pending_buf;
    uint32_t pending_buf_id;
    uint32_t pending_frame_cb;
    uint32_t committed_frame_cb;
    uint32_t frac_scale_id;
    uint32_t viewport_id;
    int has_pending_src;
    int32_t p_sx, p_sy, p_sw, p_sh;
    int32_t c_sx, c_sy, c_sw, c_sh;
    int32_t scale;
    int has_role;
};

struct wl_win {
    int in_use;
    int win_id;
    int client_idx;
    uint32_t surf_id;
    uint32_t xdg_surf_id;
    uint32_t toplevel_id;
    uint32_t deco_id;
    int mapped;      /* initial commit received, Activity requested */
    int configured;  /* first xdg_surface.configure sent */
    int focused;
    ANativeWindow *nw;
    struct wlgpu_win *gpu;
    int32_t phys_w, phys_h;
    int32_t scale120; /* 120 = 1.0x (wp_fractional_scale_v1 units) */
    char title[256];
    char app_id[128];
};

struct pending_rel {
    int fd;
    int cidx; /* -1 after owning client disconnects; keeps buf ref alive until GPU read finishes */
    uint32_t buf_id;
    struct shm_buf *buf;
};

struct wl_obj {
    uint8_t type;
    uint8_t ver;
    void *ptr;
    uint32_t aux; /* linked object id */
};

struct out_fd_entry {
    size_t pos;
    int fd;
};

struct wl_client {
    int in_use;
    int fd;
    int dead;
    uint8_t *in_buf;
    size_t in_len, in_cap;
    int in_fds[MAX_FDS];
    int in_nfds;

    uint8_t *out_buf;
    size_t out_len, out_cap;
    struct out_fd_entry out_fds[MAX_FDS];
    int out_nfds;

    struct wl_obj *objs;
    uint32_t objs_cap;
    uint32_t objs_hi;

    uint32_t focused_kb_surf;
    uint32_t focused_ptr_surf;
    uint32_t mods_depressed;
    uint32_t mods_locked;
};

static const char MIN_XKB_KEYMAP[] =
"xkb_keymap {\n"
"xkb_keycodes \"evdev_min\" {\n"
"  minimum = 8; maximum = 255;\n"
"  <ESC> = 9;\n"
"  <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;\n"
"  <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19;\n"
"  <AE11> = 20; <AE12> = 21; <BKSP> = 22; <TAB> = 23;\n"
"  <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28;\n"
"  <AD06> = 29; <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33;\n"
"  <AD11> = 34; <AD12> = 35; <RTRN> = 36; <LCTL> = 37;\n"
"  <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42;\n"
"  <AC06> = 43; <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47;\n"
"  <AC11> = 48; <TLDE> = 49; <LFSH> = 50; <BKSL> = 51;\n"
"  <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55; <AB05> = 56;\n"
"  <AB06> = 57; <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61;\n"
"  <RTSH> = 62; <LALT> = 64; <SPCE> = 65; <CAPS> = 66;\n"
"  <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71;\n"
"  <FK06> = 72; <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76;\n"
"  <FK11> = 95; <FK12> = 96; <RCTL> = 105; <RALT> = 108;\n"
"  <HOME> = 110; <UP> = 111; <PGUP> = 112; <LEFT> = 113; <RGHT> = 114;\n"
"  <END> = 115; <DOWN> = 116; <PGDN> = 117; <INS> = 118; <DELE> = 119;\n"
"  <LWIN> = 133; <RWIN> = 134;\n"
"};\n"
"xkb_types \"min\" {\n"
"  type \"ONE_LEVEL\" { modifiers=none; level_name[Level1]=\"Any\"; };\n"
"  type \"TWO_LEVEL\" { modifiers=Shift; map[Shift]=Level2; level_name[Level1]=\"Base\"; level_name[Level2]=\"Shift\"; };\n"
"  type \"ALPHABETIC\" {\n"
"    modifiers=Shift+Lock;\n"
"    map[Shift]=Level2; map[Lock]=Level2; map[Shift+Lock]=Level1;\n"
"    level_name[Level1]=\"Base\"; level_name[Level2]=\"Caps\";\n"
"  };\n"
"};\n"
"xkb_compatibility \"min\" {\n"
"  interpret.useModMapMods=AnyLevel;\n"
"  interpret VoidSymbol { repeat=True; };\n"
"  interpret Caps_Lock { action=LockMods(modifiers=Lock); };\n"
"};\n"
"xkb_symbols \"us_min\" {\n"
"  name[group1]=\"English (US)\";\n"
"  key.type=\"ONE_LEVEL\";\n"
"  key <ESC> { [ Escape ] }; key <BKSP> { [ BackSpace ] };\n"
"  key <RTRN> { [ Return ] }; key <SPCE> { [ space ] };\n"
"  key <CAPS> { [ Caps_Lock ] };\n"
"  key <LFSH> { [ Shift_L ] }; key <RTSH> { [ Shift_R ] };\n"
"  key <LCTL> { [ Control_L ] }; key <RCTL> { [ Control_R ] };\n"
"  key <LALT> { [ Alt_L ] }; key <RALT> { [ Alt_R ] };\n"
"  key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
"  key <FK01> { [ F1 ] }; key <FK02> { [ F2 ] }; key <FK03> { [ F3 ] }; key <FK04> { [ F4 ] };\n"
"  key <FK05> { [ F5 ] }; key <FK06> { [ F6 ] }; key <FK07> { [ F7 ] }; key <FK08> { [ F8 ] };\n"
"  key <FK09> { [ F9 ] }; key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
"  key <HOME> { [ Home ] }; key <END> { [ End ] }; key <PGUP> { [ Prior ] }; key <PGDN> { [ Next ] };\n"
"  key <INS> { [ Insert ] }; key <DELE> { [ Delete ] };\n"
"  key <UP> { [ Up ] }; key <DOWN> { [ Down ] }; key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] };\n"
"  key.type=\"TWO_LEVEL\";\n"
"  key <TAB> { [ Tab, ISO_Left_Tab ] };\n"
"  key <TLDE> { [ grave, asciitilde ] };\n"
"  key <AE01> { [ 1, exclam ] }; key <AE02> { [ 2, at ] }; key <AE03> { [ 3, numbersign ] };\n"
"  key <AE04> { [ 4, dollar ] }; key <AE05> { [ 5, percent ] }; key <AE06> { [ 6, asciicircum ] };\n"
"  key <AE07> { [ 7, ampersand ] }; key <AE08> { [ 8, asterisk ] }; key <AE09> { [ 9, parenleft ] };\n"
"  key <AE10> { [ 0, parenright ] }; key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
"  key <AD11> { [ bracketleft, braceleft ] }; key <AD12> { [ bracketright, braceright ] };\n"
"  key <BKSL> { [ backslash, bar ] }; key <AC10> { [ semicolon, colon ] };\n"
"  key <AC11> { [ apostrophe, quotedbl ] }; key <AB08> { [ comma, less ] };\n"
"  key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
"  key.type=\"ALPHABETIC\";\n"
"  key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] }; key <AD04> { [ r, R ] };\n"
"  key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] }; key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] };\n"
"  key <AD09> { [ o, O ] }; key <AD10> { [ p, P ] };\n"
"  key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] }; key <AC04> { [ f, F ] };\n"
"  key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] }; key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] };\n"
"  key <AC09> { [ l, L ] };\n"
"  key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] }; key <AB04> { [ v, V ] };\n"
"  key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] }; key <AB07> { [ m, M ] };\n"
"  modifier_map Shift { <LFSH>, <RTSH> };\n"
"  modifier_map Lock { <CAPS> };\n"
"  modifier_map Control { <LCTL>, <RCTL> };\n"
"  modifier_map Mod1 { <LALT>, <RALT> };\n"
"  modifier_map Mod4 { <LWIN>, <RWIN> };\n"
"};\n"
"};\n";

/* Pending callbacks emitted after dropping g_lock */
enum cb_kind { CB_OPEN = 1, CB_CLOSE = 2, CB_TITLE = 3, CB_VSYNC = 4 };
struct java_cb {
    enum cb_kind kind;
    int win_id;
    char a[256];
    char b[128];
};
#define MAX_CBS 128

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static JavaVM *g_jvm;
static jclass g_cls;
static jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_vsync;

static int g_running;
static int g_listen_fd = -1;
static int g_wake_fd = -1;
static pthread_t g_thread;
static char g_sock_path[256];
static int32_t g_disp_w = 1920, g_disp_h = 1080, g_disp_mm_w = 240, g_disp_mm_h = 150;
static int32_t g_disp_scale120 = 240, g_disp_refresh_mhz = 60000;
static uint32_t g_serial = 1;
static int g_next_win_id = 1;
static int g_keymap_fd = -1;

static struct wl_client g_clients[MAX_CLIENTS];
static struct wl_win g_wins[MAX_WINS];
static struct java_cb g_cbs[MAX_CBS];
static int g_ncbs;
static struct pending_rel g_rels[MAX_PENDING_RELS];
static int g_nrels;

static int32_t ceil_int_scale(int32_t s120) {
    return s120 > 0 ? (s120 + 119) / 120 : 1;
}

static uint32_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)((uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL);
}

static uint32_t next_serial(void) {
    uint32_t s = g_serial++;
    if (g_serial == 0) g_serial = 1;
    return s;
}

static size_t align4(size_t n) { return (n + 3U) & ~3U; }

static void wake_server(void) {
    if (g_wake_fd >= 0) {
        uint64_t one = 1;
        ssize_t r = write(g_wake_fd, &one, sizeof(one));
        (void)r;
    }
}

static void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b) {
    if (g_ncbs >= MAX_CBS) return;
    struct java_cb *cb = &g_cbs[g_ncbs++];
    cb->kind = kind;
    cb->win_id = win_id;
    cb->a[0] = '\0';
    cb->b[0] = '\0';
    if (a) snprintf(cb->a, sizeof(cb->a), "%s", a);
    if (b) snprintf(cb->b, sizeof(cb->b), "%s", b);
}

static void drain_cbs(JNIEnv *env) {
    struct java_cb local[MAX_CBS];
    int n = 0;
    pthread_mutex_lock(&g_lock);
    n = g_ncbs;
    if (n > 0) {
        memcpy(local, g_cbs, (size_t)n * sizeof(local[0]));
        g_ncbs = 0;
    }
    pthread_mutex_unlock(&g_lock);

    if (!env || !g_cls) return;
    for (int i = 0; i < n; i++) {
        if (local[i].kind == CB_OPEN) {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            jstring ja = (*env)->NewStringUTF(env, local[i].b);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_open, (jint)local[i].win_id, jt, ja);
            (*env)->DeleteLocalRef(env, jt);
            (*env)->DeleteLocalRef(env, ja);
        } else if (local[i].kind == CB_CLOSE) {
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_close, (jint)local[i].win_id);
        } else if (local[i].kind == CB_TITLE) {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_title, (jint)local[i].win_id, jt);
            (*env)->DeleteLocalRef(env, jt);
        } else if (local[i].kind == CB_VSYNC) {
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_vsync, (jint)local[i].win_id);
        }
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
    }
}

/* --- Ref-counted SHM pool & buffer --- */

static void pool_unref(struct shm_pool *p) {
    if (!p) return;
    if (--p->refs > 0) return;
    if (p->data && p->data != MAP_FAILED) munmap(p->data, p->size);
    if (p->fd >= 0) close(p->fd);
    free(p);
}

static void buf_unref(struct shm_buf *b) {
    if (!b) return;
    if (--b->refs > 0) return;
    if (b->is_dmabuf) wlgpu_free_dmabuf(b->gpu);
    else pool_unref(b->pool);
    free(b);
}

/* --- Client output & wire helpers --- */

static void client_flush(struct wl_client *c) {
    while (c->in_use && !c->dead && (c->out_len > 0 || c->out_nfds > 0)) {
        size_t chunk = c->out_len;
        int send_fd = -1;
        if (c->out_nfds > 0) {
            if (c->out_fds[0].pos > 0) {
                /* Stop right before the fd-bearing message so SCM_RIGHTS stays aligned */
                chunk = c->out_fds[0].pos;
            } else {
                send_fd = c->out_fds[0].fd;
                if (c->out_nfds > 1 && c->out_fds[1].pos < chunk) chunk = c->out_fds[1].pos;
            }
        }
        struct iovec iov = { .iov_base = c->out_buf, .iov_len = chunk };
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        char cbuf[CMSG_SPACE(sizeof(int))];
        if (send_fd >= 0) {
            memset(cbuf, 0, sizeof(cbuf));
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
            struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cm), &send_fd, sizeof(int));
        }
        ssize_t n = sendmsg(c->fd, &msg, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) return;
            c->dead = 1;
            return;
        }
        if (n == 0) {
            c->dead = 1;
            return;
        }
        if (send_fd >= 0) {
            close(send_fd);
            memmove(&c->out_fds[0], &c->out_fds[1], (size_t)(c->out_nfds - 1) * sizeof(c->out_fds[0]));
            c->out_nfds--;
        }
        for (int i = 0; i < c->out_nfds; i++) c->out_fds[i].pos -= (size_t)n;
        c->out_len -= (size_t)n;
        if (c->out_len > 0) memmove(c->out_buf, c->out_buf + n, c->out_len);
    }
}

static void wl_send_raw(struct wl_client *c, uint32_t obj, uint16_t op,
                        const void *payload, size_t plen, int fd_to_dup) {
    if (!c || !c->in_use || c->dead) return;
    size_t total = 8 + plen;
    if (total > 0xffff || c->out_len + total > MAX_OUT_BUF) {
        c->dead = 1;
        return;
    }
    if (fd_to_dup >= 0) {
        if (c->out_nfds >= MAX_FDS) { c->dead = 1; return; }
    }
    if (c->out_len + total > c->out_cap) {
        size_t nc = c->out_cap ? c->out_cap * 2 : 16384;
        while (nc < c->out_len + total) nc *= 2;
        if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
        uint8_t *nb = realloc(c->out_buf, nc);
        if (!nb) { c->dead = 1; return; }
        c->out_buf = nb;
        c->out_cap = nc;
    }
    if (fd_to_dup >= 0) {
        int dfd = fcntl(fd_to_dup, F_DUPFD_CLOEXEC, 0);
        if (dfd < 0) { c->dead = 1; return; }
        c->out_fds[c->out_nfds].pos = c->out_len;
        c->out_fds[c->out_nfds].fd = dfd;
        c->out_nfds++;
    }
    uint32_t hdr[2] = { obj, ((uint32_t)total << 16) | op };
    memcpy(c->out_buf + c->out_len, hdr, 8);
    if (plen > 0) memcpy(c->out_buf + c->out_len + 8, payload, plen);
    c->out_len += total;
}

struct msg_buf {
    uint8_t b[1024];
    size_t n;
};
static void mb_u32(struct msg_buf *m, uint32_t v) {
    if (m->n + 4 <= sizeof(m->b)) { memcpy(m->b + m->n, &v, 4); m->n += 4; }
}
static void mb_i32(struct msg_buf *m, int32_t v) { mb_u32(m, (uint32_t)v); }
static void mb_str(struct msg_buf *m, const char *s) {
    uint32_t len = s ? (uint32_t)strlen(s) + 1 : 0;
    size_t pad = align4(len);
    if (m->n + 4 + pad <= sizeof(m->b)) {
        memcpy(m->b + m->n, &len, 4); m->n += 4;
        if (len > 0) {
            memset(m->b + m->n, 0, pad);
            memcpy(m->b + m->n, s, len);
            m->n += pad;
        }
    }
}
static void mb_arr(struct msg_buf *m, const void *d, uint32_t len) {
    size_t pad = align4(len);
    if (m->n + 4 + pad <= sizeof(m->b)) {
        memcpy(m->b + m->n, &len, 4); m->n += 4;
        if (len > 0) {
            memset(m->b + m->n, 0, pad);
            memcpy(m->b + m->n, d, len);
            m->n += pad;
        }
    }
}

static void send_delete_id(struct wl_client *c, uint32_t id) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id);
    wl_send_raw(c, 1, 1, m.b, m.n, -1); /* wl_display.delete_id */
}

static void send_callback_done(struct wl_client *c, uint32_t cb_id, uint32_t data) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, data);
    wl_send_raw(c, cb_id, 0, m.b, m.n, -1); /* wl_callback.done */
    send_delete_id(c, cb_id);
}

static void send_error(struct wl_client *c, uint32_t obj, uint32_t code, const char *msg) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, obj); mb_u32(&m, code); mb_str(&m, msg);
    wl_send_raw(c, 1, 0, m.b, m.n, -1); /* wl_display.error */
    client_flush(c);
    c->dead = 1;
}

/* --- Object table --- */

static struct wl_obj *obj_get(struct wl_client *c, uint32_t id) {
    if (id == 0 || id >= c->objs_cap) return NULL;
    return c->objs[id].type != OBJ_NONE ? &c->objs[id] : NULL;
}

static struct wl_obj *obj_set(struct wl_client *c, uint32_t id, uint8_t type, uint8_t ver, void *ptr, uint32_t aux) {
    if (id == 0 || id >= MAX_OBJS) {
        send_error(c, 1, 2, "object id out of range");
        return NULL;
    }
    if (id >= c->objs_cap) {
        uint32_t nc = c->objs_cap ? c->objs_cap * 2 : 256;
        while (nc <= id) nc *= 2;
        if (nc > MAX_OBJS) nc = MAX_OBJS;
        struct wl_obj *no = calloc(nc, sizeof(*no));
        if (!no) { send_error(c, 1, 2, "oom"); return NULL; }
        if (c->objs) {
            memcpy(no, c->objs, c->objs_cap * sizeof(*no));
            free(c->objs);
        }
        c->objs = no;
        c->objs_cap = nc;
    }
    struct wl_obj *o = &c->objs[id];
    o->type = type;
    o->ver = ver;
    o->ptr = ptr;
    o->aux = aux;
    if (id + 1 > c->objs_hi) c->objs_hi = id + 1;
    return o;
}

static void obj_del(struct wl_client *c, uint32_t id, int notify) {
    if (id > 0 && id < c->objs_cap) {
        memset(&c->objs[id], 0, sizeof(c->objs[id]));
        if (notify) send_delete_id(c, id);
    }
}

/* --- Window helpers --- */

static struct wl_win *find_win(int win_id) {
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].win_id == win_id) return &g_wins[i];
    }
    return NULL;
}

static int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf) {
    if (g_nrels < MAX_PENDING_RELS) {
        buf->refs++;
        g_rels[g_nrels++] = (struct pending_rel){ .fd = fd, .cidx = cidx, .buf_id = buf_id, .buf = buf };
        return 1;
    }
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, 200);
    close(fd);
    return 0;
}

static void send_frac_scale(struct wl_client *c, struct wl_surf *s) {
    if (!c || !s || !s->frac_scale_id) return;
    uint32_t s120 = (uint32_t)(s->win_idx >= 0 && g_wins[s->win_idx].scale120 > 0
                               ? g_wins[s->win_idx].scale120 : g_disp_scale120);
    wl_send_raw(c, s->frac_scale_id, 0, &s120, 4, -1); /* preferred_scale */
}

static void send_win_configure(struct wl_win *w) {
    if (!w || !w->in_use || !w->mapped || w->phys_w <= 0 || w->phys_h <= 0) return;
    struct wl_client *c = &g_clients[w->client_idx];
    if (!c->in_use || c->dead) return;

    if (w->deco_id && !w->configured) {
        struct msg_buf dm = {.n = 0};
        mb_u32(&dm, 2); /* server_side */
        wl_send_raw(c, w->deco_id, 0, dm.b, dm.n, -1);
    }

    int32_t s120 = w->scale120 > 0 ? w->scale120 : 120;
    int32_t lw = (int32_t)(((int64_t)w->phys_w * 120 + s120 / 2) / s120); if (lw < 1) lw = 1;
    int32_t lh = (int32_t)(((int64_t)w->phys_h * 120 + s120 / 2) / s120); if (lh < 1) lh = 1;

    uint32_t states[6];
    uint32_t ns = 0;
    if (w->focused) states[ns++] = 4; /* XDG_TOPLEVEL_STATE_ACTIVATED */
    struct wl_obj *to = obj_get(c, w->toplevel_id);
    if (to && to->ver >= 2) {
        /* Tell clients (like Hyprland) to drop CSD shadows and fit Android's exact bounds */
        states[ns++] = 5; states[ns++] = 6; states[ns++] = 7; states[ns++] = 8;
    }

    struct msg_buf tm = {.n = 0};
    mb_i32(&tm, lw);
    mb_i32(&tm, lh);
    mb_arr(&tm, states, ns * sizeof(uint32_t));
    wl_send_raw(c, w->toplevel_id, 0, tm.b, tm.n, -1); /* xdg_toplevel.configure */

    struct msg_buf sm = {.n = 0};
    mb_u32(&sm, next_serial());
    wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1); /* xdg_surface.configure */
    w->configured = 1;
}

static void destroy_win(struct wl_win *w, int notify_java) {
    if (!w || !w->in_use) return;
    int wid = w->win_id;
    int was_mapped = w->mapped;
    wlgpu_win_destroy(&w->gpu);
    if (w->nw) {
        ANativeWindow_release(w->nw);
        w->nw = NULL;
    }
    struct wl_client *c = &g_clients[w->client_idx];
    if (c->in_use) {
        struct wl_obj *so = obj_get(c, w->surf_id);
        if (so && so->type == OBJ_SURFACE && so->ptr) {
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            s->win_idx = -1;
            s->has_role = 0;
        }
        if (c->focused_kb_surf == w->surf_id) c->focused_kb_surf = 0;
        if (c->focused_ptr_surf == w->surf_id) c->focused_ptr_surf = 0;
    }
    memset(w, 0, sizeof(*w));
    if (notify_java && was_mapped) queue_cb(CB_CLOSE, wid, NULL, NULL);
}

static void blit_shm_to_window(ANativeWindow *nw, struct shm_buf *b,
                               int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!nw || !b || !b->pool || !b->pool->data) return;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)b->pool->size) return;

    int32_t bw = (int32_t)b->w, bh = (int32_t)b->h;
    int32_t cx = 0, cy = 0, rw = bw, rh = bh;
    if (sw > 0 && sh > 0 && sx < bw && sy < bh) {
        cx = sx > 0 ? sx : 0;
        cy = sy > 0 ? sy : 0;
        rw = (sx + sw < bw ? sx + sw : bw) - cx;
        rh = (sy + sh < bh ? sy + sh : bh) - cy;
        if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = bw; rh = bh; }
    }
    if (ANativeWindow_getWidth(nw) != rw || ANativeWindow_getHeight(nw) != rh ||
        ANativeWindow_getFormat(nw) != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        if (ANativeWindow_setBuffersGeometry(nw, rw, rh, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) != 0) return;
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(nw, &out, NULL) != 0) return;

    uint32_t cw = (uint32_t)(out.width < rw ? out.width : rw);
    uint32_t ch = (uint32_t)(out.height < rh ? out.height : rh);
    const uint8_t *src_base = b->pool->data + b->offset + (size_t)cy * b->stride + (size_t)cx * 4;
    uint32_t *dst_base = (uint32_t *)out.bits;
    uint32_t alpha_or = (b->format == 1) ? 0xFF000000U : 0U; /* XRGB8888 -> opaque */

    for (uint32_t y = 0; y < ch; y++) {
        const uint32_t * restrict src = (const uint32_t *)(src_base + (size_t)y * b->stride);
        uint32_t * restrict dst = dst_base + (size_t)y * (size_t)out.stride;
        for (uint32_t x = 0; x < cw; x++) {
            uint32_t p = src[x];
            dst[x] = (p & 0xFF00FF00U) | ((p & 0x00FF0000U) >> 16) | ((p & 0x000000FFU) << 16) | alpha_or;
        }
    }
    ANativeWindow_unlockAndPost(nw);
}

static void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver) {
    struct msg_buf gm = {.n = 0};
    mb_i32(&gm, 0); mb_i32(&gm, 0);
    mb_i32(&gm, g_disp_mm_w); mb_i32(&gm, g_disp_mm_h);
    mb_i32(&gm, 0); /* subpixel unknown */
    mb_str(&gm, "ArchDroid"); mb_str(&gm, "AndroidDisplay");
    mb_i32(&gm, 0); /* transform normal */
    wl_send_raw(c, oid, 0, gm.b, gm.n, -1); /* geometry */

    struct msg_buf mm = {.n = 0};
    mb_u32(&mm, 3); /* current | preferred */
    mb_i32(&mm, g_disp_w); mb_i32(&mm, g_disp_h);
    mb_i32(&mm, g_disp_refresh_mhz);
    wl_send_raw(c, oid, 1, mm.b, mm.n, -1); /* mode */

    if (ver >= 2) {
        struct msg_buf sm = {.n = 0};
        mb_i32(&sm, ceil_int_scale(g_disp_scale120));
        wl_send_raw(c, oid, 3, sm.b, sm.n, -1); /* scale */
        wl_send_raw(c, oid, 2, NULL, 0, -1);    /* done */
    }
}

static void send_keyboard_enter(struct wl_client *c, uint32_t surf_id) {
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, surf_id);
        mb_arr(&m, NULL, 0);
        wl_send_raw(c, i, 1, m.b, m.n, -1); /* wl_keyboard.enter */
        struct msg_buf mm = {.n = 0};
        mb_u32(&mm, ser);
        mb_u32(&mm, c->mods_depressed); mb_u32(&mm, 0);
        mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
        wl_send_raw(c, i, 4, mm.b, mm.n, -1); /* wl_keyboard.modifiers */
    }
}

static void send_keyboard_leave(struct wl_client *c, uint32_t surf_id) {
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, surf_id);
        wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_keyboard.leave */
    }
}

static void send_pointer_frame(struct wl_client *c) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_POINTER && c->objs[i].ver >= 5) {
            wl_send_raw(c, i, 5, NULL, 0, -1);
        }
    }
}

static void send_pointer_leave(struct wl_client *c, uint32_t surf_id) {
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, surf_id);
        wl_send_raw(c, i, 1, m.b, m.n, -1);
    }
    send_pointer_frame(c);
}

static void ensure_pointer_enter(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy) {
    if (c->focused_ptr_surf == surf_id) return;
    if (c->focused_ptr_surf) send_pointer_leave(c, c->focused_ptr_surf);
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, surf_id); mb_i32(&m, fx); mb_i32(&m, fy);
        wl_send_raw(c, i, 0, m.b, m.n, -1); /* wl_pointer.enter */
    }
    c->focused_ptr_surf = surf_id;
}

/* --- Incoming request reader --- */

struct rd {
    const uint8_t *p;
    size_t off, len;
    int ok;
};

static uint32_t rd_u32(struct rd *r) {
    if (!r->ok || r->off + 4 > r->len) { r->ok = 0; return 0; }
    uint32_t v;
    memcpy(&v, r->p + r->off, 4);
    r->off += 4;
    return v;
}
static int32_t rd_i32(struct rd *r) { return (int32_t)rd_u32(r); }
static const char *rd_str(struct rd *r) {
    uint32_t sl = rd_u32(r);
    if (!r->ok) return "";
    if (sl == 0) return "";
    size_t pad = align4(sl);
    if (r->off + pad > r->len || r->p[r->off + sl - 1] != '\0') { r->ok = 0; return ""; }
    const char *s = (const char *)(r->p + r->off);
    r->off += pad;
    return s;
}

static int pop_in_fd(struct wl_client *c) {
    if (c->in_nfds <= 0) return -1;
    int fd = c->in_fds[0];
    memmove(&c->in_fds[0], &c->in_fds[1], (size_t)(c->in_nfds - 1) * sizeof(int));
    c->in_nfds--;
    return fd;
}

static void dispatch_msg(int cidx, uint32_t oid, uint16_t op, const uint8_t *payload, size_t plen) {
    struct wl_client *c = &g_clients[cidx];
    struct wl_obj *o = obj_get(c, oid);
    if (!o) {
        send_error(c, 1, 0, "invalid object");
        return;
    }
    struct rd r = { payload, 0, plen, 1 };

    switch (o->type) {
    case OBJ_DISPLAY:
        if (op == 0) { /* sync(new_id cb) */
            uint32_t cb = rd_u32(&r);
            if (r.ok && cb) send_callback_done(c, cb, next_serial());
        } else if (op == 1) { /* get_registry(new_id reg) */
            uint32_t reg = rd_u32(&r);
            if (!r.ok || !obj_set(c, reg, OBJ_REGISTRY, 1, NULL, 0)) return;
            static const struct { uint32_t id; const char *name; uint32_t ver; } globs[] = {
                { G_COMPOSITOR, "wl_compositor", 4 },
                { G_SHM,        "wl_shm", 1 },
                { G_XDG_BASE,   "xdg_wm_base", 2 },
                { G_SEAT,       "wl_seat", 5 },
                { G_OUTPUT,     "wl_output", 3 },
                { G_DECO_MGR,   "zxdg_decoration_manager_v1", 1 },
                { G_SUBCOMP,    "wl_subcompositor", 1 },
                { G_DATA_MGR,   "wl_data_device_manager", 3 },
                { G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1 },
                { G_VIEWPORTER, "wp_viewporter", 1 },
            };
            for (size_t i = 0; i < sizeof(globs) / sizeof(globs[0]); i++) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, globs[i].id); mb_str(&m, globs[i].name); mb_u32(&m, globs[i].ver);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
            if (wlgpu_available()) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, G_DMABUF); mb_str(&m, "zwp_linux_dmabuf_v1"); mb_u32(&m, 3);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
        }
        break;

    case OBJ_REGISTRY:
        if (op == 0) { /* bind(name, iface_str, ver, new_id) */
            uint32_t name = rd_u32(&r);
            (void)rd_str(&r);
            uint32_t ver = rd_u32(&r);
            uint32_t nid = rd_u32(&r);
            if (!r.ok) return;
            uint8_t v = ver > 255 ? 255 : (uint8_t)ver;
            if (name == G_COMPOSITOR) {
                obj_set(c, nid, OBJ_COMPOSITOR, v, NULL, 0);
            } else if (name == G_SHM) {
                if (obj_set(c, nid, OBJ_SHM, v, NULL, 0)) {
                    uint32_t f0 = 0, f1 = 1; /* ARGB8888, XRGB8888 */
                    wl_send_raw(c, nid, 0, &f0, 4, -1);
                    wl_send_raw(c, nid, 0, &f1, 4, -1);
                }
            } else if (name == G_XDG_BASE) {
                obj_set(c, nid, OBJ_XDG_BASE, v, NULL, 0);
            } else if (name == G_SEAT) {
                if (obj_set(c, nid, OBJ_SEAT, v, NULL, 0)) {
                    uint32_t caps = 1 | 2 | 4; /* pointer | keyboard | touch */
                    wl_send_raw(c, nid, 0, &caps, 4, -1);
                    if (v >= 2) {
                        struct msg_buf m = {.n = 0};
                        mb_str(&m, "seat0");
                        wl_send_raw(c, nid, 1, m.b, m.n, -1);
                    }
                }
            } else if (name == G_OUTPUT) {
                if (obj_set(c, nid, OBJ_OUTPUT, v, NULL, 0)) send_output_info(c, nid, v);
            } else if (name == G_DECO_MGR) {
                obj_set(c, nid, OBJ_DECO_MGR, v, NULL, 0);
            } else if (name == G_SUBCOMP) {
                obj_set(c, nid, OBJ_SUBCOMP, v, NULL, 0);
            } else if (name == G_DATA_MGR) {
                obj_set(c, nid, OBJ_DATA_MGR, v, NULL, 0);
            } else if (name == G_DMABUF && wlgpu_available()) {
                if (obj_set(c, nid, OBJ_DMABUF, v, NULL, 0)) {
                    static const uint32_t fmts[] = { 0x34325258U, 0x34325241U, 0x34324258U, 0x34324241U };
                    int ubwc = wlgpu_has_ubwc();
                    for (size_t i = 0; i < sizeof(fmts) / sizeof(fmts[0]); i++) {
                        wl_send_raw(c, nid, 0, &fmts[i], 4, -1); /* format */
                        if (v >= 3) {
                            if (ubwc) {
                                struct msg_buf um = {.n = 0};
                                mb_u32(&um, fmts[i]);
                                mb_u32(&um, (uint32_t)(WLGPU_MOD_QCOM_COMPRESSED >> 32));
                                mb_u32(&um, (uint32_t)WLGPU_MOD_QCOM_COMPRESSED);
                                wl_send_raw(c, nid, 1, um.b, um.n, -1);
                            }
                            struct msg_buf mm = {.n = 0};
                            mb_u32(&mm, fmts[i]); mb_u32(&mm, 0); mb_u32(&mm, 0); /* LINEAR */
                            wl_send_raw(c, nid, 1, mm.b, mm.n, -1);
                        }
                    }
                }
            } else if (name == G_FRAC_SCALE) {
                obj_set(c, nid, OBJ_FRAC_SCALE_MGR, v, NULL, 0);
            } else if (name == G_VIEWPORTER) {
                obj_set(c, nid, OBJ_VIEWPORTER, v, NULL, 0);
            }
        }
        break;

    case OBJ_COMPOSITOR:
        if (op == 0) { /* create_surface */
            uint32_t sid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_surf *s = calloc(1, sizeof(*s));
            if (!s) { send_error(c, 1, 2, "oom"); return; }
            s->id = sid; s->win_idx = -1; s->scale = 1;
            if (!obj_set(c, sid, OBJ_SURFACE, o->ver, s, 0)) free(s);
        } else if (op == 1) { /* create_region */
            uint32_t rid = rd_u32(&r);
            if (r.ok) obj_set(c, rid, OBJ_REGION, 1, NULL, 0);
        }
        break;

    case OBJ_REGION:
        if (op == 0) obj_del(c, oid, 1);
        break;

    case OBJ_SHM:
        if (op == 0) { /* create_pool(id, fd, size) */
            uint32_t pid = rd_u32(&r);
            int32_t sz = rd_i32(&r);
            int fd = pop_in_fd(c);
            if (!r.ok || fd < 0 || sz <= 0) {
                if (fd >= 0) close(fd);
                send_error(c, oid, 1, "invalid shm pool");
                return;
            }
            uint8_t *data = mmap(NULL, (size_t)sz, PROT_READ, MAP_SHARED, fd, 0);
            if (data == MAP_FAILED) {
                close(fd);
                send_error(c, oid, 2, "mmap shm pool failed");
                return;
            }
            struct shm_pool *p = calloc(1, sizeof(*p));
            if (!p) { munmap(data, (size_t)sz); close(fd); send_error(c, 1, 2, "oom"); return; }
            p->refs = 1; p->fd = fd; p->size = (size_t)sz; p->data = data;
            if (!obj_set(c, pid, OBJ_SHM_POOL, 1, p, 0)) pool_unref(p);
        } else if (op == 1) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SHM_POOL: {
        struct shm_pool *p = (struct shm_pool *)o->ptr;
        if (op == 0) { /* create_buffer(id, off, w, h, stride, fmt) */
            uint32_t bid = rd_u32(&r);
            int32_t off = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r), st = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            if (!r.ok || (fmt != 0 && fmt != 1) || off < 0 || w <= 0 || h <= 0 ||
                st < w * 4 || (uint64_t)off + (uint64_t)st * (uint64_t)h > (uint64_t)p->size) {
                send_error(c, oid, 1, "invalid shm buffer");
                return;
            }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->pool = p; p->refs++;
            b->offset = (uint32_t)off; b->w = (uint32_t)w; b->h = (uint32_t)h;
            b->stride = (uint32_t)st; b->format = fmt;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
        } else if (op == 1) { /* destroy */
            pool_unref(p);
            obj_del(c, oid, 1);
        } else if (op == 2) { /* resize(size) */
            int32_t nsz = rd_i32(&r);
            if (!r.ok || nsz < (int32_t)p->size) { send_error(c, oid, 1, "invalid pool resize"); return; }
            if ((size_t)nsz > p->size) {
                uint8_t *nd = mmap(NULL, (size_t)nsz, PROT_READ, MAP_SHARED, p->fd, 0);
                if (nd == MAP_FAILED) { send_error(c, oid, 2, "remap failed"); return; }
                munmap(p->data, p->size);
                p->data = nd;
                p->size = (size_t)nsz;
            }
        }
        break;
    }

    case OBJ_BUFFER:
        if (op == 0) {
            buf_unref((struct shm_buf *)o->ptr);
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            if (s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
            buf_unref(s->pending_buf);
            free(s);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* attach(buf, x, y) */
            uint32_t bid = rd_u32(&r);
            (void)rd_i32(&r); (void)rd_i32(&r);
            if (!r.ok) return;
            buf_unref(s->pending_buf);
            s->pending_buf = NULL;
            s->pending_buf_id = 0;
            s->has_pending_buf = 1;
            if (bid != 0) {
                struct wl_obj *bo = obj_get(c, bid);
                if (bo && bo->type == OBJ_BUFFER && bo->ptr) {
                    s->pending_buf = (struct shm_buf *)bo->ptr;
                    s->pending_buf->refs++;
                    s->pending_buf_id = bid;
                }
            }
        } else if (op == 3) { /* frame(cb) */
            uint32_t cb = rd_u32(&r);
            if (r.ok) s->pending_frame_cb = cb;
        } else if (op == 6) { /* commit */
            if (s->has_pending_src) {
                s->c_sx = s->p_sx; s->c_sy = s->p_sy; s->c_sw = s->p_sw; s->c_sh = s->p_sh;
                s->has_pending_src = 0;
            }
            if (s->win_idx >= 0) {
                struct wl_win *w = &g_wins[s->win_idx];
                if (!w->mapped) {
                    w->mapped = 1;
                    if (w->nw && w->phys_w > 0 && w->phys_h > 0) {
                        send_win_configure(w);
                    } else {
                        queue_cb(CB_OPEN, w->win_id, w->title[0] ? w->title : "Linux", w->app_id);
                    }
                }
                if (s->has_pending_buf) {
                    int deferred = 0;
                    if (s->pending_buf && w->nw) {
                        ANativeWindow *nw = w->nw;
                        ANativeWindow_acquire(nw);
                        if (s->pending_buf->is_dmabuf) {
                            int done_fd = -1;
                            float hz = (float)g_disp_refresh_mhz / 1000.0f;
                            wlgpu_present(&w->gpu, nw, w->phys_w, w->phys_h, hz,
                                          s->c_sx, s->c_sy, s->c_sw, s->c_sh,
                                          s->pending_buf->gpu, &done_fd);
                            if (done_fd >= 0) {
                                deferred = add_pending_rel(done_fd, cidx, s->pending_buf_id, s->pending_buf);
                            }
                        } else {
                            blit_shm_to_window(nw, s->pending_buf, s->c_sx, s->c_sy, s->c_sw, s->c_sh);
                        }
                        ANativeWindow_release(nw);
                    }
                    if (!deferred && s->pending_buf_id && obj_get(c, s->pending_buf_id)) {
                        wl_send_raw(c, s->pending_buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
                    }
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL;
                    s->pending_buf_id = 0;
                    s->has_pending_buf = 0;
                }
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    if (w->nw) queue_cb(CB_VSYNC, w->win_id, NULL, NULL);
                }
            } else {
                /* Non-toplevel surface (e.g. cursor): release buffer & fire frame immediately */
                if (s->has_pending_buf) {
                    if (s->pending_buf_id && obj_get(c, s->pending_buf_id)) {
                        wl_send_raw(c, s->pending_buf_id, 0, NULL, 0, -1);
                    }
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL;
                    s->pending_buf_id = 0;
                    s->has_pending_buf = 0;
                }
                if (s->pending_frame_cb) {
                    send_callback_done(c, s->pending_frame_cb, now_ms());
                    s->pending_frame_cb = 0;
                }
            }
        } else if (op == 8) { /* set_buffer_scale */
            int32_t sc = rd_i32(&r);
            if (r.ok && sc > 0) s->scale = sc;
        }
        break;
    }

    case OBJ_XDG_BASE:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_positioner */
            uint32_t pid = rd_u32(&r);
            if (r.ok) obj_set(c, pid, OBJ_XDG_POS, 1, NULL, 0);
        } else if (op == 2) { /* get_xdg_surface(id, surface) */
            uint32_t xid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !so || so->type != OBJ_SURFACE) {
                send_error(c, oid, 0, "invalid surface for xdg_surface");
                return;
            }
            obj_set(c, xid, OBJ_XDG_SURFACE, o->ver, so->ptr, sid);
        }
        break;

    case OBJ_XDG_POS:
        if (op == 0) obj_del(c, oid, 1);
        break;

    case OBJ_XDG_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            if (s && s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel(id) */
            uint32_t tid = rd_u32(&r);
            if (!r.ok || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
            int wi = -1;
            for (int i = 0; i < MAX_WINS; i++) if (!g_wins[i].in_use) { wi = i; break; }
            if (wi < 0) { send_error(c, 1, 2, "too many windows"); return; }
            struct wl_win *w = &g_wins[wi];
            memset(w, 0, sizeof(*w));
            w->in_use = 1;
            w->win_id = g_next_win_id++;
            w->client_idx = cidx;
            w->surf_id = s->id;
            w->xdg_surf_id = oid;
            w->toplevel_id = tid;
            w->scale120 = g_disp_scale120;
            w->focused = 1;
            s->win_idx = wi;
            s->has_role = 1;
            obj_set(c, tid, OBJ_XDG_TOPLEVEL, o->ver, w, (uint32_t)wi);
        } else if (op == 2) { /* get_popup(id, parent, pos) - shortcut: close immediately */
            uint32_t pid = rd_u32(&r);
            if (r.ok && pid) {
                obj_set(c, pid, OBJ_REGION, 1, NULL, 0); /* stub so destroy emits delete_id */
                wl_send_raw(c, pid, 1, NULL, 0, -1);     /* xdg_popup.popup_done */
            }
        }
        break;
    }

    case OBJ_XDG_TOPLEVEL: {
        struct wl_win *w = (struct wl_win *)o->ptr;
        if (op == 0) { /* destroy */
            destroy_win(w, 1);
            obj_del(c, oid, 1);
        } else if (op == 2) { /* set_title */
            const char *t = rd_str(&r);
            if (r.ok && w && w->in_use) {
                snprintf(w->title, sizeof(w->title), "%s", t);
                if (w->mapped) queue_cb(CB_TITLE, w->win_id, w->title, NULL);
            }
        } else if (op == 3) { /* set_app_id */
            const char *a = rd_str(&r);
            if (r.ok && w && w->in_use) snprintf(w->app_id, sizeof(w->app_id), "%s", a);
        }
        break;
    }

    case OBJ_DECO_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel_decoration(id, toplevel) */
            uint32_t did = rd_u32(&r), tid = rd_u32(&r);
            struct wl_obj *to = obj_get(c, tid);
            if (!r.ok || !to || to->type != OBJ_XDG_TOPLEVEL) return;
            struct wl_win *w = (struct wl_win *)to->ptr;
            if (w && w->in_use) w->deco_id = did;
            obj_set(c, did, OBJ_DECO, 1, w, tid);
        }
        break;

    case OBJ_DECO: {
        struct wl_win *w = (struct wl_win *)o->ptr;
        if (op == 0) {
            if (w && w->in_use && w->deco_id == oid) w->deco_id = 0;
            obj_del(c, oid, 1);
        } else if (op == 1 || op == 2) { /* set_mode / unset_mode -> always prefer SSD */
            if (w && w->in_use && w->configured) {
                struct msg_buf dm = {.n = 0};
                mb_u32(&dm, 2); /* server_side */
                wl_send_raw(c, oid, 0, dm.b, dm.n, -1);
                struct msg_buf sm = {.n = 0};
                mb_u32(&sm, next_serial());
                wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1);
            }
        }
        break;
    }

    case OBJ_SEAT:
        if (op == 0) { /* get_pointer */
            uint32_t pid = rd_u32(&r);
            if (r.ok) obj_set(c, pid, OBJ_POINTER, o->ver, NULL, 0);
        } else if (op == 1) { /* get_keyboard */
            uint32_t kid = rd_u32(&r);
            if (r.ok && obj_set(c, kid, OBJ_KEYBOARD, o->ver, NULL, 0)) {
                if (g_keymap_fd >= 0) {
                    struct msg_buf km = {.n = 0};
                    mb_u32(&km, 1); /* xkb_v1 */
                    mb_u32(&km, (uint32_t)sizeof(MIN_XKB_KEYMAP));
                    wl_send_raw(c, kid, 0, km.b, km.n, g_keymap_fd);
                }
                if (o->ver >= 4) {
                    struct msg_buf rm = {.n = 0};
                    mb_i32(&rm, 25); mb_i32(&rm, 400);
                    wl_send_raw(c, kid, 5, rm.b, rm.n, -1);
                }
            }
        } else if (op == 2) { /* get_touch */
            uint32_t tid = rd_u32(&r);
            if (r.ok) obj_set(c, tid, OBJ_TOUCH, o->ver, NULL, 0);
        } else if (op == 3) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_POINTER:
        if (op == 1) obj_del(c, oid, 1);
        break;
    case OBJ_KEYBOARD:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_TOUCH:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_OUTPUT:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_SUBCOMP:
        /* shortcut: stub wl_subcompositor so clients like foot start; replace with child ASurfaceControl when rendering subsurfaces */
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_subsurface(id, surface, parent) */
            uint32_t id = rd_u32(&r);
            if (r.ok && id) obj_set(c, id, OBJ_SUBSURFACE, 1, NULL, 0);
        }
        break;
    case OBJ_SUBSURFACE:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_DATA_MGR:
        /* shortcut: stub wl_data_device_manager so clients like foot start; wire ClipboardManager later */
        if (op == 0 || op == 1) {
            uint32_t id = rd_u32(&r);
            if (r.ok && id) obj_set(c, id, op == 0 ? OBJ_DATA_SRC : OBJ_DATA_DEV, o->ver, NULL, 0);
        }
        break;
    case OBJ_DATA_DEV:
        if (op == 2) obj_del(c, oid, 1); /* release */
        break;
    case OBJ_DATA_SRC:
        if (op == 1) obj_del(c, oid, 1); /* destroy */
        break;
    case OBJ_DMABUF:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_params */
            uint32_t pid = rd_u32(&r);
            if (!r.ok || !pid) break;
            struct dmabuf_params *dp = calloc(1, sizeof(*dp));
            if (!dp) { send_error(c, 1, 2, "oom"); return; }
            dp->fd = -1;
            if (!obj_set(c, pid, OBJ_DMABUF_PARAMS, o->ver, dp, 0)) free(dp);
        }
        break;
    case OBJ_DMABUF_PARAMS: {
        struct dmabuf_params *dp = (struct dmabuf_params *)o->ptr;
        if (op == 0) { /* destroy */
            if (dp) { if (dp->fd >= 0) close(dp->fd); free(dp); }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* add(fd, plane_idx, offset, stride, mod_hi, mod_lo) */
            int fd = pop_in_fd(c);
            uint32_t plane = rd_u32(&r), off = rd_u32(&r), st = rd_u32(&r);
            uint32_t mhi = rd_u32(&r), mlo = rd_u32(&r);
            if (!r.ok || !dp || fd < 0 || plane != 0 || dp->fd >= 0) {
                if (fd >= 0) close(fd);
                if (dp) dp->bad = 1;
                break;
            }
            dp->fd = fd; dp->offset = off; dp->stride = st;
            dp->modifier = ((uint64_t)mhi << 32) | mlo;
        } else if (op == 2) { /* create (v1 async server-allocated id) - shortcut: reject, clients on v3 use create_immed */
            if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
            wl_send_raw(c, oid, 1, NULL, 0, -1); /* failed */
        } else if (op == 3) { /* create_immed(buffer_id, w, h, format, flags) */
            uint32_t bid = rd_u32(&r);
            int32_t w = rd_i32(&r), h = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            (void)rd_u32(&r); /* flags */
            if (!r.ok || !dp || dp->bad || dp->fd < 0 || w <= 0 || h <= 0) {
                if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
                send_error(c, oid, 2, "invalid dmabuf params");
                return;
            }
            int fd = dp->fd; dp->fd = -1;
            struct wlgpu_buf *gb = wlgpu_import_dmabuf(fd, (uint32_t)w, (uint32_t)h,
                                                       dp->offset, dp->stride, fmt, dp->modifier);
            if (!gb) { send_error(c, oid, 3, "dmabuf import failed"); return; }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { wlgpu_free_dmabuf(gb); send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->is_dmabuf = 1; b->gpu = gb; b->w = (uint32_t)w; b->h = (uint32_t)h;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
        }
        break;
    }
    case OBJ_FRAC_SCALE_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_fractional_scale(id, surface) */
            uint32_t fid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !fid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->frac_scale_id) { send_error(c, oid, 0, "fractional_scale_exists"); return; }
            if (obj_set(c, fid, OBJ_FRAC_SCALE, 1, NULL, sid)) {
                s->frac_scale_id = fid;
                send_frac_scale(c, s);
            }
        }
        break;
    case OBJ_FRAC_SCALE:
        if (op == 0) {
            struct wl_obj *so = obj_get(c, o->aux);
            if (so && so->type == OBJ_SURFACE && so->ptr) {
                struct wl_surf *s = (struct wl_surf *)so->ptr;
                if (s->frac_scale_id == oid) s->frac_scale_id = 0;
            }
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_VIEWPORTER:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_viewport(id, surface) */
            uint32_t vid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !vid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->viewport_id) { send_error(c, oid, 0, "viewport_exists"); return; }
            if (obj_set(c, vid, OBJ_VIEWPORT, 1, NULL, sid)) s->viewport_id = vid;
        }
        break;
    case OBJ_VIEWPORT: {
        struct wl_obj *so = obj_get(c, o->aux);
        struct wl_surf *s = (so && so->type == OBJ_SURFACE && so->ptr &&
                             ((struct wl_surf *)so->ptr)->viewport_id == oid)
                            ? (struct wl_surf *)so->ptr : NULL;
        if (op == 0) {
            if (s) {
                s->viewport_id = 0;
                s->has_pending_src = 1;
                s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
            }
            obj_del(c, oid, 1);
        } else if (!s) {
            send_error(c, oid, 3, "no_surface");
        } else if (op == 1) { /* set_source(fixed x, y, w, h) */
            int32_t fx = rd_i32(&r), fy = rd_i32(&r), fw = rd_i32(&r), fh = rd_i32(&r);
            if (!r.ok) return;
            if (fx == -256 && fy == -256 && fw == -256 && fh == -256) {
                s->has_pending_src = 1; s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
            } else if (fx >= 0 && fy >= 0 && fw > 0 && fh > 0) {
                s->has_pending_src = 1;
                s->p_sx = fx >> 8; s->p_sy = fy >> 8;
                s->p_sw = (fw + 128) >> 8; s->p_sh = (fh + 128) >> 8;
                if (s->p_sw < 1) s->p_sw = 1;
                if (s->p_sh < 1) s->p_sh = 1;
            } else {
                send_error(c, oid, 0, "bad_value");
            }
        } else if (op == 2) { /* set_destination(int w, h) */
            int32_t dw = rd_i32(&r), dh = rd_i32(&r);
            if (!r.ok) return;
            if (!((dw == -1 && dh == -1) || (dw > 0 && dh > 0))) {
                send_error(c, oid, 0, "bad_value");
            }
        }
        break;
    }
    default:
        break;
    }
}

static void client_destroy(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    if (!c->in_use) return;
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx) destroy_win(&g_wins[i], 1);
    }
    for (int i = 0; i < g_nrels; i++) {
        if (g_rels[i].cidx == cidx) g_rels[i].cidx = -1;
    }
    if (c->objs) {
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type == OBJ_SHM_POOL) pool_unref((struct shm_pool *)c->objs[i].ptr);
            else if (c->objs[i].type == OBJ_BUFFER) buf_unref((struct shm_buf *)c->objs[i].ptr);
            else if (c->objs[i].type == OBJ_SURFACE && c->objs[i].ptr) {
                struct wl_surf *s = (struct wl_surf *)c->objs[i].ptr;
                buf_unref(s->pending_buf);
                free(s);
            } else if (c->objs[i].type == OBJ_DMABUF_PARAMS && c->objs[i].ptr) {
                struct dmabuf_params *dp = (struct dmabuf_params *)c->objs[i].ptr;
                if (dp->fd >= 0) close(dp->fd);
                free(dp);
            }
        }
        free(c->objs);
    }
    for (int i = 0; i < c->in_nfds; i++) close(c->in_fds[i]);
    for (int i = 0; i < c->out_nfds; i++) close(c->out_fds[i].fd);
    free(c->in_buf);
    free(c->out_buf);
    if (c->fd >= 0) close(c->fd);
    memset(c, 0, sizeof(*c));
    c->fd = -1;
}

static void client_read(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    for (;;) {
        if (c->in_cap - c->in_len < 16384) {
            if (c->in_cap >= MAX_IN_BUF) { c->dead = 1; return; }
            size_t nc = c->in_cap ? c->in_cap * 2 : 65536;
            if (nc > MAX_IN_BUF) nc = MAX_IN_BUF;
            uint8_t *nb = realloc(c->in_buf, nc);
            if (!nb) { c->dead = 1; return; }
            c->in_buf = nb;
            c->in_cap = nc;
        }
        struct iovec iov = { .iov_base = c->in_buf + c->in_len, .iov_len = c->in_cap - c->in_len };
        char cbuf[CMSG_SPACE(sizeof(int) * 32)];
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);

        ssize_t n = recvmsg(c->fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            c->dead = 1;
            return;
        }
        if (n == 0) { c->dead = 1; return; }
        c->in_len += (size_t)n;

        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                int nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                int *fds = (int *)CMSG_DATA(cm);
                for (int i = 0; i < nf; i++) {
                    if (c->in_nfds < MAX_FDS) c->in_fds[c->in_nfds++] = fds[i];
                    else { close(fds[i]); c->dead = 1; }
                }
            }
        }
    }

    size_t off = 0;
    while (!c->dead && c->in_len - off >= 8) {
        uint32_t hdr[2];
        memcpy(hdr, c->in_buf + off, 8);
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xffff);
        if (sz < 8 || (sz & 3) != 0) { c->dead = 1; break; }
        if (c->in_len - off < sz) break;
        dispatch_msg(cidx, hdr[0], op, c->in_buf + off + 8, sz - 8);
        off += sz;
    }
    if (off > 0) {
        c->in_len -= off;
        if (c->in_len > 0) memmove(c->in_buf, c->in_buf + off, c->in_len);
    }
    client_flush(c);
}

static void *server_loop(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) return NULL;
    LOGI("Wayland server loop started on %s (%dx%d scale=%.3f %.1fHz)",
         g_sock_path, g_disp_w, g_disp_h, (double)g_disp_scale120 / 120.0,
         (double)g_disp_refresh_mhz / 1000.0);

    for (;;) {
        struct pollfd pfds[2 + MAX_CLIENTS + MAX_PENDING_RELS];
        int map[MAX_CLIENTS];
        int rel_map[MAX_PENDING_RELS];
        int nfds = 0, ncli = 0, nr = 0;
        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        pfds[nfds++] = (struct pollfd){ .fd = g_listen_fd, .events = POLLIN };
        pfds[nfds++] = (struct pollfd){ .fd = g_wake_fd, .events = POLLIN };
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (!g_clients[i].in_use) continue;
            if (g_clients[i].dead) { client_destroy(i); continue; }
            short ev = POLLIN;
            if (g_clients[i].out_len > 0 || g_clients[i].out_nfds > 0) ev |= POLLOUT;
            map[ncli++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clients[i].fd, .events = ev };
        }
        int rel_base = nfds;
        for (int i = 0; i < g_nrels; i++) {
            rel_map[nr++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_rels[i].fd, .events = POLLIN };
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);

        int pr = poll(pfds, (nfds_t)nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            ssize_t r = read(g_wake_fd, &tmp, sizeof(tmp));
            (void)r;
        }
        /* Reap completed async GPU blit fences in reverse order before processing new reads */
        for (int i = nr - 1; i >= 0; i--) {
            if (!(pfds[rel_base + i].revents & (POLLIN | POLLERR | POLLHUP | POLLNVAL))) continue;
            int ri = rel_map[i];
            if (ri >= g_nrels) continue;
            struct pending_rel pr_ent = g_rels[ri];
            if (pr_ent.cidx >= 0) {
                struct wl_client *rc = &g_clients[pr_ent.cidx];
                if (rc->in_use && !rc->dead && pr_ent.buf_id) {
                    struct wl_obj *bo = obj_get(rc, pr_ent.buf_id);
                    if (bo && bo->type == OBJ_BUFFER && bo->ptr == pr_ent.buf) {
                        wl_send_raw(rc, pr_ent.buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
                        client_flush(rc);
                    }
                }
            }
            buf_unref(pr_ent.buf);
            close(pr_ent.fd);
            g_rels[ri] = g_rels[--g_nrels];
        }
        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (cfd < 0) break;
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (!g_clients[i].in_use) { slot = i; break; }
                if (slot < 0) { close(cfd); continue; }
                memset(&g_clients[slot], 0, sizeof(g_clients[slot]));
                g_clients[slot].in_use = 1;
                g_clients[slot].fd = cfd;
                obj_set(&g_clients[slot], 1, OBJ_DISPLAY, 1, NULL, 0);
            }
        }
        for (int i = 0; i < ncli; i++) {
            int ci = map[i];
            if (!g_clients[ci].in_use) continue;
            if (pfds[2 + i].revents & (POLLERR | POLLHUP | POLLNVAL)) g_clients[ci].dead = 1;
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLIN)) client_read(ci);
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLOUT)) client_flush(&g_clients[ci]);
            if (g_clients[ci].dead) client_destroy(ci);
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
    }

    drain_cbs(env);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("Wayland server loop stopped");
    return NULL;
}

/* --- JNI exports --- */

static int32_t to_fixed(jfloat px, int32_t scale120) {
    double s = scale120 > 0 ? (double)scale120 : 120.0;
    return (int32_t)((double)px * 120.0 / s * 256.0);
}

JNIEXPORT jint JNICALL
Java_dev_archdroid_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint flags = (wlgpu_available() ? 1 : 0) | (wlgpu_has_ubwc() ? 2 : 0) | (wlgpu_has_sync_fd() ? 4 : 0);
    pthread_mutex_unlock(&g_lock);
    return flags;
}

JNIEXPORT jboolean JNICALL
Java_dev_archdroid_WaylandServer_nativeStart(JNIEnv *env, jclass cls, jstring jPath,
                                             jint w, jint h, jint mmW, jint mmH,
                                             jint scale, jint refreshMhz) {
    pthread_mutex_lock(&g_lock);
    if (g_running) { pthread_mutex_unlock(&g_lock); return JNI_TRUE; }

    if (!g_jvm) (*env)->GetJavaVM(env, &g_jvm);
    if (!g_cls) {
        g_cls = (*env)->NewGlobalRef(env, cls);
        g_mid_open  = (*env)->GetStaticMethodID(env, g_cls, "onWindowOpen",  "(ILjava/lang/String;Ljava/lang/String;)V");
        g_mid_close = (*env)->GetStaticMethodID(env, g_cls, "onWindowClose", "(I)V");
        g_mid_title = (*env)->GetStaticMethodID(env, g_cls, "onWindowTitle", "(ILjava/lang/String;)V");
        g_mid_vsync = (*env)->GetStaticMethodID(env, g_cls, "onRequestVsync", "(I)V");
    }

    const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
    if (!path || strlen(path) >= sizeof(((struct sockaddr_un *)0)->sun_path)) {
        if (path) (*env)->ReleaseStringUTFChars(env, jPath, path);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }
    snprintf(g_sock_path, sizeof(g_sock_path), "%s", path);
    (*env)->ReleaseStringUTFChars(env, jPath, path);

    unlink(g_sock_path);
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (sfd < 0) { pthread_mutex_unlock(&g_lock); return JNI_FALSE; }

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, g_sock_path);
    if (bind(sfd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(g_sock_path) + 1)) != 0 ||
        listen(sfd, 16) != 0) {
        LOGW("bind/listen(%s) failed: %s", g_sock_path, strerror(errno));
        close(sfd);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }

    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) { close(sfd); unlink(g_sock_path); pthread_mutex_unlock(&g_lock); return JNI_FALSE; }

    if (g_keymap_fd < 0) {
        int kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC);
        if (kfd >= 0) {
            size_t len = sizeof(MIN_XKB_KEYMAP);
            if (write(kfd, MIN_XKB_KEYMAP, len) == (ssize_t)len) {
                lseek(kfd, 0, SEEK_SET);
                g_keymap_fd = kfd;
            } else {
                close(kfd);
            }
        }
    }

    g_disp_w = w > 0 ? w : 1920;
    g_disp_h = h > 0 ? h : 1080;
    g_disp_mm_w = mmW > 0 ? mmW : 240;
    g_disp_mm_h = mmH > 0 ? mmH : 150;
    g_disp_scale120 = scale >= 120 ? scale : 120;
    g_disp_refresh_mhz = refreshMhz > 0 ? refreshMhz : 60000;
    g_listen_fd = sfd;
    g_wake_fd = efd;
    (void)wlgpu_init();
    g_running = 1;

    if (pthread_create(&g_thread, NULL, server_loop, NULL) != 0) {
        g_running = 0;
        wlgpu_shutdown();
        close(sfd); close(efd); unlink(g_sock_path);
        g_listen_fd = g_wake_fd = -1;
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    if (!g_running) { pthread_mutex_unlock(&g_lock); return; }
    g_running = 0;
    wake_server();
    pthread_t th = g_thread;
    pthread_mutex_unlock(&g_lock);

    pthread_join(th, NULL);

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) client_destroy(i);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    wlgpu_wait_idle();
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    wlgpu_shutdown();
    if (g_listen_fd >= 0) { close(g_listen_fd); g_listen_fd = -1; }
    if (g_wake_fd >= 0) { close(g_wake_fd); g_wake_fd = -1; }
    if (g_sock_path[0]) { unlink(g_sock_path); g_sock_path[0] = '\0'; }
    g_ncbs = 0;
    pthread_mutex_unlock(&g_lock);
    (void)env;
}

JNIEXPORT jboolean JNICALL
Java_dev_archdroid_WaylandServer_nativeAttachSurface(JNIEnv *env, jclass cls, jint winId,
                                                     jobject jSurface, jint w, jint h, jint scale) {
    (void)cls;
    ANativeWindow *nw = jSurface ? ANativeWindow_fromSurface(env, jSurface) : NULL;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win) {
        pthread_mutex_unlock(&g_lock);
        if (nw) ANativeWindow_release(nw);
        return JNI_FALSE;
    }
    if (win->nw) ANativeWindow_release(win->nw);
    int32_t new_s120 = scale >= 120 ? scale : 120;
    int scale_changed = (win->scale120 != new_s120);
    win->nw = nw;
    win->phys_w = w;
    win->phys_h = h;
    win->scale120 = new_s120;

    struct wl_client *c = &g_clients[win->client_idx];
    if (c->in_use && !c->dead) {
        if (!win->configured) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_OUTPUT) {
                    wl_send_raw(c, win->surf_id, 0, &i, 4, -1); /* wl_surface.enter */
                }
            }
        }
        if (scale_changed || !win->configured) {
            struct wl_obj *so = obj_get(c, win->surf_id);
            if (so && so->type == OBJ_SURFACE && so->ptr) send_frac_scale(c, (struct wl_surf *)so->ptr);
        }
        send_win_configure(win);
        if (win->focused && c->focused_kb_surf != win->surf_id) {
            if (c->focused_kb_surf) send_keyboard_leave(c, c->focused_kb_surf);
            send_keyboard_enter(c, win->surf_id);
            c->focused_kb_surf = win->surf_id;
        }
        if (nw) {
            struct wl_obj *so = obj_get(c, win->surf_id);
            if (so && so->ptr && ((struct wl_surf *)so->ptr)->committed_frame_cb) {
                queue_cb(CB_VSYNC, win->win_id, NULL, NULL);
            }
        }
        client_flush(c);
        if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeDetachSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        wlgpu_win_detach(win->gpu);
        if (win->nw) {
            ANativeWindow_release(win->nw);
            win->nw = NULL;
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeSetFocus(JNIEnv *env, jclass cls, jint winId, jboolean focused) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int f = focused ? 1 : 0;
        if (win->focused != f) {
            win->focused = f;
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead) {
                if (f) {
                    if (c->focused_kb_surf && c->focused_kb_surf != win->surf_id) {
                        send_keyboard_leave(c, c->focused_kb_surf);
                    }
                    send_keyboard_enter(c, win->surf_id);
                    c->focused_kb_surf = win->surf_id;
                } else if (c->focused_kb_surf == win->surf_id) {
                    send_keyboard_leave(c, win->surf_id);
                    c->focused_kb_surf = 0;
                }
                if (win->configured) send_win_configure(win);
                client_flush(c);
                if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeRequestClose(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            wl_send_raw(c, win->toplevel_id, 1, NULL, 0, -1); /* xdg_toplevel.close */
            client_flush(c);
            if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeVsync(JNIEnv *env, jclass cls, jint winId, jint timeMs) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->nw) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            struct wl_obj *so = obj_get(c, win->surf_id);
            if (so && so->ptr) {
                struct wl_surf *s = (struct wl_surf *)so->ptr;
                if (s->committed_frame_cb) {
                    uint32_t cb = s->committed_frame_cb;
                    s->committed_frame_cb = 0;
                    send_callback_done(c, cb, (uint32_t)timeMs);
                    client_flush(c);
                    if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativePointer(JNIEnv *env, jclass cls, jint winId,
                                               jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)env; (void)cls;
    /* kind: 0=motion, 1=down(arg=btn), 2=up(arg=btn), 3=axis(x=v,y=h), 4=leave */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (kind == 4) {
                if (c->focused_ptr_surf == win->surf_id) {
                    send_pointer_leave(c, win->surf_id);
                    c->focused_ptr_surf = 0;
                }
            } else if (kind == 3) {
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_POINTER) continue;
                    if (x != 0.0f) {
                        struct msg_buf m = {.n = 0};
                        mb_u32(&m, (uint32_t)timeMs); mb_u32(&m, 0); mb_i32(&m, (int32_t)(x * 256.0));
                        wl_send_raw(c, i, 4, m.b, m.n, -1);
                    }
                    if (y != 0.0f) {
                        struct msg_buf m = {.n = 0};
                        mb_u32(&m, (uint32_t)timeMs); mb_u32(&m, 1); mb_i32(&m, (int32_t)(y * 256.0));
                        wl_send_raw(c, i, 4, m.b, m.n, -1);
                    }
                }
                send_pointer_frame(c);
            } else {
                int32_t fx = to_fixed(x, win->scale120), fy = to_fixed(y, win->scale120);
                ensure_pointer_enter(c, win->surf_id, fx, fy);
                uint32_t ser = (kind == 1 || kind == 2) ? next_serial() : 0;
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_POINTER) continue;
                    if (kind == 0) {
                        struct msg_buf m = {.n = 0};
                        mb_u32(&m, (uint32_t)timeMs); mb_i32(&m, fx); mb_i32(&m, fy);
                        wl_send_raw(c, i, 2, m.b, m.n, -1);
                    } else {
                        struct msg_buf m = {.n = 0};
                        mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs);
                        mb_u32(&m, (uint32_t)arg); mb_u32(&m, kind == 1 ? 1U : 0U);
                        wl_send_raw(c, i, 3, m.b, m.n, -1);
                    }
                }
                send_pointer_frame(c);
            }
            client_flush(c);
            if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeTouch(JNIEnv *env, jclass cls, jint winId,
                                             jint kind, jint timeMs, jint pid, jfloat x, jfloat y) {
    (void)env; (void)cls;
    /* kind: 0=down, 1=motion, 2=up, 3=frame, 4=cancel */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            uint32_t ser = (kind == 0 || kind == 2) ? next_serial() : 0;
            int32_t fx = to_fixed(x, win->scale120), fy = to_fixed(y, win->scale120);
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TOUCH) continue;
                struct msg_buf m = {.n = 0};
                if (kind == 0) {
                    mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs); mb_u32(&m, win->surf_id);
                    mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                    wl_send_raw(c, i, 0, m.b, m.n, -1);
                } else if (kind == 1) {
                    mb_u32(&m, (uint32_t)timeMs); mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                    wl_send_raw(c, i, 2, m.b, m.n, -1);
                } else if (kind == 2) {
                    mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs); mb_i32(&m, pid);
                    wl_send_raw(c, i, 1, m.b, m.n, -1);
                } else if (kind == 3) {
                    wl_send_raw(c, i, 3, NULL, 0, -1);
                } else if (kind == 4) {
                    wl_send_raw(c, i, 4, NULL, 0, -1);
                }
            }
            client_flush(c);
            if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_WaylandServer_nativeKey(JNIEnv *env, jclass cls, jint winId,
                                           jint timeMs, jint evdevKey, jint state,
                                           jint modsDepressed, jint modsLocked) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (c->focused_kb_surf != win->surf_id) {
                if (c->focused_kb_surf) send_keyboard_leave(c, c->focused_kb_surf);
                send_keyboard_enter(c, win->surf_id);
                c->focused_kb_surf = win->surf_id;
            }
            uint32_t ser = next_serial();
            if (c->mods_depressed != (uint32_t)modsDepressed || c->mods_locked != (uint32_t)modsLocked) {
                c->mods_depressed = (uint32_t)modsDepressed;
                c->mods_locked = (uint32_t)modsLocked;
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_KEYBOARD) continue;
                    struct msg_buf mm = {.n = 0};
                    mb_u32(&mm, ser); mb_u32(&mm, c->mods_depressed); mb_u32(&mm, 0);
                    mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
                    wl_send_raw(c, i, 4, mm.b, mm.n, -1);
                }
            }
            if (evdevKey > 0) {
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_KEYBOARD) continue;
                    struct msg_buf km = {.n = 0};
                    mb_u32(&km, ser); mb_u32(&km, (uint32_t)timeMs);
                    mb_u32(&km, (uint32_t)evdevKey); mb_u32(&km, state ? 1U : 0U);
                    wl_send_raw(c, i, 3, km.b, km.n, -1);
                }
            }
            client_flush(c);
            if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}
