#include "wlbridge_priv.h"

const char MIN_XKB_KEYMAP[] =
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
"  <LWIN> = 133; <RWIN> = 134; <I166> = 166; <I167> = 167;\n"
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
"  key <I166> { [ XF86Back ] }; key <I167> { [ XF86Forward ] };\n"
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
const size_t MIN_XKB_KEYMAP_SIZE = sizeof(MIN_XKB_KEYMAP);

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
JavaVM *g_jvm;
jclass g_cls;
jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
jmethodID g_mid_popup_open, g_mid_popup_close, g_mid_popup_update, g_mid_popup_raise;
jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;

int g_running;
int g_listen_fd = -1;
int g_wake_fd = -1;
pthread_t g_thread;
char g_sock_path[256];
int32_t g_disp_w = 1920, g_disp_h = 1080, g_disp_mm_w = 240, g_disp_mm_h = 150;
int32_t g_disp_scale120 = 240, g_disp_refresh_mhz = 60000;
static uint32_t g_serial = 1;
int g_next_win_id = 1;
int g_next_popup_id = 1;
uint32_t g_popup_order = 1;
char g_act_tokens[MAX_ACT_TOKENS][32];
int g_act_tok_next;
uint32_t g_act_tok_seq;
int g_keymap_fd = -1;

struct wl_client g_clients[MAX_CLIENTS];
struct wl_win g_wins[MAX_WINS];
struct wl_popup g_popups[MAX_POPUPS];
struct java_cb g_cbs[MAX_CBS];
int g_ncbs;
struct pending_rel g_rels[MAX_PENDING_RELS];
int g_nrels;

struct wl_sel g_sel;
uint8_t *g_host_clip;
size_t g_host_clip_len;
uint32_t g_host_clip_gen;
struct clip_read g_clip_read = { .fd = -1 };
struct clip_write g_clip_writes[MAX_CLIP_WRITES];
int g_nclip_writes;
struct wl_dnd_hover g_dnd;
struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];

int32_t log_to_phys(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int64_t p = (int64_t)v * s120;
    return (int32_t)(p >= 0 ? (p + 60) / 120 : (p - 60) / 120);
}

int32_t phys_to_log(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int32_t l = (int32_t)(((int64_t)v * 120 + s120 / 2) / s120);
    return l > 0 ? l : 1;
}

int32_t ceil_int_scale(int32_t s120) {
    return s120 > 0 ? (s120 + 119) / 120 : 1;
}

uint32_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)((uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL);
}

uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}

uint32_t next_serial(void) {
    uint32_t s = g_serial++;
    if (g_serial == 0) g_serial = 1;
    return s;
}

size_t align4(size_t n) { return (n + 3U) & ~3U; }

void wake_server(void) {
    int fd = __atomic_load_n(&g_wake_fd, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        uint64_t one = 1;
        ssize_t r = write(fd, &one, sizeof(one));
        (void)r;
    }
}

static struct java_cb *alloc_cb(enum cb_kind kind, int win_id) {
    if (g_ncbs >= MAX_CBS) return NULL;
    struct java_cb *cb = &g_cbs[g_ncbs++];
    memset(cb, 0, sizeof(*cb));
    cb->kind = kind;
    cb->win_id = win_id;
    return cb;
}

void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    if (a) snprintf(cb->a, sizeof(cb->a), "%s", a);
    if (b) snprintf(cb->b, sizeof(cb->b), "%s", b);
}

void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2; cb->i3 = i3; cb->i4 = i4;
}

void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len,
                           int32_t i0, int32_t i1, int32_t i2) {
    uint8_t *cp = NULL;
    if (len > 0 && data) {
        cp = malloc(len);
        if (!cp) return;
        memcpy(cp, data, len);
    }
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) { free(cp); return; }
    cb->bytes = cp;
    cb->blen = len;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2;
}

static jbyteArray to_jbytes(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr && len > 0 && data) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
    return arr;
}

void drain_cbs(JNIEnv *env) {
    struct java_cb local[MAX_CBS];
    int n = 0;
    pthread_mutex_lock(&g_lock);
    n = g_ncbs;
    if (n > 0) {
        memcpy(local, g_cbs, (size_t)n * sizeof(local[0]));
        g_ncbs = 0;
    }
    pthread_mutex_unlock(&g_lock);

    for (int i = 0; i < n; i++) {
        if (!env || !g_cls) { free(local[i].bytes); continue; }
        switch (local[i].kind) {
        case CB_OPEN: {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            jstring ja = (*env)->NewStringUTF(env, local[i].b);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_open, (jint)local[i].win_id, jt, ja);
            (*env)->DeleteLocalRef(env, jt);
            (*env)->DeleteLocalRef(env, ja);
            break;
        }
        case CB_CLOSE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_close, (jint)local[i].win_id);
            break;
        case CB_TITLE: {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_title, (jint)local[i].win_id, jt);
            (*env)->DeleteLocalRef(env, jt);
            break;
        }
        case CB_APP_ID: {
            jstring ja = (*env)->NewStringUTF(env, local[i].a);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_app_id, (jint)local[i].win_id, ja);
            (*env)->DeleteLocalRef(env, ja);
            break;
        }
        case CB_ACTIVATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_activate, (jint)local[i].win_id);
            break;
        case CB_PARENT:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_parent, (jint)local[i].win_id, (jint)local[i].i0);
            break;
        case CB_CLIENT_SIZE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_client_size, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1);
            break;
        case CB_VSYNC:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_vsync, (jint)local[i].win_id);
            break;
        case CB_POPUP_OPEN:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_open, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2,
                                         (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_POPUP_CLOSE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_close, (jint)local[i].win_id);
            break;
        case CB_POPUP_UPDATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_update, (jint)local[i].win_id,
                                         (jint)local[i].i1, (jint)local[i].i2, (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_POPUP_RAISE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_raise, (jint)local[i].win_id);
            break;
        case CB_CLIP_SET: {
            jbyteArray jb = to_jbytes(env, local[i].bytes, local[i].blen);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_clip_set, jb);
            if (jb) (*env)->DeleteLocalRef(env, jb);
            break;
        }
        case CB_IME_STATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_state, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2,
                                         (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_IME_SURR: {
            jbyteArray jb = to_jbytes(env, local[i].bytes, local[i].blen);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_surr, (jint)local[i].win_id, jb,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2);
            if (jb) (*env)->DeleteLocalRef(env, jb);
            break;
        }
        case CB_IME_CURSOR:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_cursor, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1,
                                         (jint)local[i].i2, (jint)local[i].i3);
            break;
        case CB_PTR_LOCK:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ptr_lock,
                                         (jint)local[i].win_id, local[i].i0 ? JNI_TRUE : JNI_FALSE);
            break;
        }
        free(local[i].bytes);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
    }
}

/* --- Ref-counted SHM pool & buffer --- */

void pool_unref(struct shm_pool *p) {
    if (!p) return;
    if (--p->refs > 0) return;
    if (p->data && p->data != MAP_FAILED) munmap(p->data, p->size);
    if (p->fd >= 0) close(p->fd);
    free(p);
}

void buf_unref(struct shm_buf *b) {
    if (!b) return;
    if (--b->refs > 0) return;
    if (b->is_dmabuf) wlgpu_free_dmabuf(b->gpu);
    else pool_unref(b->pool);
    free(b);
}

/* --- Client output & wire helpers --- */

void client_flush(struct wl_client *c) {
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

void wl_send_raw(struct wl_client *c, uint32_t obj, uint16_t op,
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

void mb_u32(struct msg_buf *m, uint32_t v) {
    if (m->n + 4 <= sizeof(m->b)) { memcpy(m->b + m->n, &v, 4); m->n += 4; }
}
void mb_i32(struct msg_buf *m, int32_t v) { mb_u32(m, (uint32_t)v); }
void mb_str(struct msg_buf *m, const char *s) {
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
void mb_arr(struct msg_buf *m, const void *d, uint32_t len) {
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
    if (id >= WL_SERVER_ID_START) return; /* server-allocated ids are never delete_id'd */
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id);
    wl_send_raw(c, 1, 1, m.b, m.n, -1); /* wl_display.delete_id */
}

void send_callback_done(struct wl_client *c, uint32_t cb_id, uint32_t data) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, data);
    wl_send_raw(c, cb_id, 0, m.b, m.n, -1); /* wl_callback.done */
    send_delete_id(c, cb_id);
}

void send_error(struct wl_client *c, uint32_t obj, uint32_t code, const char *msg) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, obj); mb_u32(&m, code); mb_str(&m, msg);
    wl_send_raw(c, 1, 0, m.b, m.n, -1); /* wl_display.error */
    client_flush(c);
    c->dead = 1;
}

/* --- Object table --- */

struct wl_obj *obj_get(struct wl_client *c, uint32_t id) {
    if (id == 0 || id >= c->objs_cap) return NULL;
    return c->objs[id].type != OBJ_NONE ? &c->objs[id] : NULL;
}

struct wl_obj *obj_set(struct wl_client *c, uint32_t id, uint8_t type, uint8_t ver, void *ptr, uint32_t aux) {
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

void obj_del(struct wl_client *c, uint32_t id, int notify) {
    if (id > 0 && id < c->objs_cap) {
        memset(&c->objs[id], 0, sizeof(c->objs[id]));
        if (notify) send_delete_id(c, id);
    }
}

void flush_or_wake(struct wl_client *c) {
    if (!c || !c->in_use) return;
    client_flush(c);
    if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
}

struct srv_obj *srv_obj_get(struct wl_client *c, uint32_t id) {
    if (!c || !c->srv_objs || id < WL_SERVER_ID_START) return NULL;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        if (c->srv_objs[i].id == id) return &c->srv_objs[i];
    }
    return NULL;
}

uint32_t srv_offer_new(struct wl_client *c, uint32_t gen, int is_host,
                              int src_cidx, uint32_t src_id, uint8_t type) {
    if (!c->srv_objs) {
        c->srv_objs = calloc(MAX_SRV_OBJS, sizeof(*c->srv_objs));
        if (!c->srv_objs) return 0;
    }
    int slot = -1;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        if (c->srv_objs[i].id == 0) { slot = i; break; }
    }
    if (slot < 0) return 0;
    uint32_t id = c->next_srv_id;
    if (id < WL_SERVER_ID_START || id == 0xffffffffU) id = WL_SERVER_ID_START;
    c->next_srv_id = (id == 0xfffffffeU) ? WL_SERVER_ID_START : (id + 1U);
    if (srv_obj_get(c, id)) return 0;
    c->srv_objs[slot] = (struct srv_obj){
        .id = id, .type = type, .gen = gen,
        .is_host = is_host, .src_cidx = src_cidx, .src_id = src_id,
    };
    return id;
}

struct wl_surf *surf_get(struct wl_client *c, uint32_t id) {
    struct wl_obj *o = obj_get(c, id);
    return (o && o->type == OBJ_SURFACE) ? (struct wl_surf *)o->ptr : NULL;
}

void release_buf_if_live(struct wl_client *c, uint32_t buf_id, struct shm_buf *buf) {
    if (!c || !c->in_use || c->dead || !buf_id) return;
    struct wl_obj *bo = obj_get(c, buf_id);
    if (bo && bo->type == OBJ_BUFFER && (!buf || bo->ptr == buf)) {
        wl_send_raw(c, buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
    }
}


/* Single static SIGBUS guard serialized by g_lock so the signal handler never touches dynamic TLS. */
static pthread_once_t g_sigbus_once = PTHREAD_ONCE_INIT;
static struct sigaction g_old_sigbus;
static pid_t g_shm_guard_tid;
static uintptr_t g_shm_guard_lo;
static uintptr_t g_shm_guard_hi;
static sigjmp_buf g_shm_guard_jmp;

static void shm_sigbus_handler(int sig, siginfo_t *info, void *uctx) {
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (tid > 0 && __atomic_load_n(&g_shm_guard_tid, __ATOMIC_ACQUIRE) == tid && info) {
        uintptr_t addr = (uintptr_t)info->si_addr;
        if (addr >= g_shm_guard_lo && addr < g_shm_guard_hi) {
            __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELAXED);
            siglongjmp(g_shm_guard_jmp, 1);
        }
    }
    if ((g_old_sigbus.sa_flags & SA_SIGINFO) && g_old_sigbus.sa_sigaction) {
        g_old_sigbus.sa_sigaction(sig, info, uctx);
        return;
    }
    if (g_old_sigbus.sa_handler == SIG_IGN) return;
    if (g_old_sigbus.sa_handler != SIG_DFL && g_old_sigbus.sa_handler != NULL) {
        g_old_sigbus.sa_handler(sig);
        return;
    }
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigaction(sig, &dfl, NULL);
    if (info && info->si_code <= 0) {
        sigset_t set;
        sigemptyset(&set);
        sigaddset(&set, sig);
        sigprocmask(SIG_UNBLOCK, &set, NULL);
        raise(sig);
    }
}

static void install_sigbus_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = shm_sigbus_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGBUS, &sa, &g_old_sigbus);
}

static __attribute__((noinline)) void copy_bgra_rows(uint32_t *dst_base, uint32_t dst_stride_px,
                                                     const uint8_t *src_base, uint32_t src_stride,
                                                     uint32_t w, uint32_t h, int opaque) {
    uint32_t alpha_or = opaque ? 0xFF000000U : 0U; /* XRGB8888 -> opaque */
    for (uint32_t y = 0; y < h; y++) {
        const uint32_t * restrict src = (const uint32_t *)(src_base + (size_t)y * src_stride);
        uint32_t * restrict dst = dst_base + (size_t)y * dst_stride_px;
        for (uint32_t x = 0; x < w; x++) {
            uint32_t p = src[x];
            dst[x] = (p & 0xFF00FF00U) | ((p & 0x00FF0000U) >> 16) | ((p & 0x000000FFU) << 16) | alpha_or;
        }
    }
}

int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque) {
    if (w == 0 || h == 0) return 1;
    pthread_once(&g_sigbus_once, install_sigbus_handler);
    g_shm_guard_lo = (uintptr_t)src_base;
    g_shm_guard_hi = (uintptr_t)(src_base + (size_t)(h - 1) * src_stride + (size_t)w * 4);
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (sigsetjmp(g_shm_guard_jmp, 1) != 0) {
        __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
        return 0;
    }
    __atomic_store_n(&g_shm_guard_tid, tid, __ATOMIC_RELEASE);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    copy_bgra_rows(dst_base, dst_stride_px, src_base, src_stride, w, h, opaque);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
    return 1;
}

/* Route wl_shm through ASurfaceControl on API 29+ so the host SurfaceView BLAST layer never
 * gets a buffer-to-display scale transform that would distort child subsurface coordinates. */
void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                              int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                              int32_t z_order, float hz, struct shm_buf *b,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                              int allow_nw_fallback) {
    if (!c || !c->in_use || c->dead || !nw || !b || !b->pool || !b->pool->data) return;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)b->pool->size) return;
    int rc = 0;
    if (wlgpu_has_sc()) {
        rc = wlgpu_present_shm(layer, nw, dx, dy, dw, dh, z_order, hz, b->format == 1,
                               b->pool->data + b->offset, b->stride, b->w, b->h, sx, sy, sw, sh);
    } else if (allow_nw_fallback) {
        rc = blit_shm_to_window(nw, b, sx, sy, sw, sh);
    }
    if (rc < 0) {
        LOGW("SIGBUS reading wl_shm buffer (%ux%u stride=%u offset=%u pool=%zu); disconnecting client",
             b->w, b->h, b->stride, b->offset, b->pool->size);
        if (c && c->in_use && !c->dead) send_error(c, 1, 3, "truncated shm pool");
    }
}

int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf) {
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


void client_destroy(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    if (!c->in_use) return;
    dnd_on_client_destroy(cidx);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].client_idx == cidx) destroy_popup(&g_popups[i], 1);
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx) destroy_win(&g_wins[i], 1);
    }
    on_data_source_gone(cidx, 0);
    for (int i = 0; i < g_nrels; i++) {
        if (g_rels[i].cidx == cidx) g_rels[i].cidx = -1;
    }
    if (c->objs) {
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            uint8_t t = c->objs[i].type;
            void *p = c->objs[i].ptr;
            if (t == OBJ_SHM_POOL) pool_unref((struct shm_pool *)p);
            else if (t == OBJ_BUFFER) buf_unref((struct shm_buf *)p);
            else if (t == OBJ_REGION || t == OBJ_XDG_POS || t == OBJ_DATA_SRC ||
                     t == OBJ_LOCKED_PTR || t == OBJ_CONFINED_PTR) free(p);
            else if (t == OBJ_SUBSURFACE && p) {
                struct wl_sub *sub = (struct wl_sub *)p;
                buf_unref(sub->cached_buf);
                free(sub);
            } else if (t == OBJ_TEXT_INPUT && p) {
                struct wl_text_input *ti = (struct wl_text_input *)p;
                free(ti->p_surr);
                free(ti);
            } else if (t == OBJ_SURFACE && p) {
                struct wl_surf *s = (struct wl_surf *)p;
                wlgpu_win_destroy(&s->sub_layer);
                free(s->p_stack.ids);
                free(s->c_stack.ids);
                buf_unref(s->pending_buf);
                free(s);
            } else if (t == OBJ_DMABUF_PARAMS && p) {
                struct dmabuf_params *dp = (struct dmabuf_params *)p;
                if (dp->fd >= 0) close(dp->fd);
                free(dp);
            }
        }
        free(c->objs);
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) free(c->srv_objs[i].tool);
        free(c->srv_objs);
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

static void drain_win_mailboxes(void) {
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->mb_buf) continue;
        struct wl_client *c = &g_clients[w->client_idx];
        if (!c->in_use || c->dead) {
            win_mailbox_discard(c, w, 0);
            continue;
        }
        if (!w->nw) {
            win_mailbox_discard(c, w, 1);
            client_flush(c);
            continue;
        }
        struct wl_surf *s = surf_get(c, w->surf_id);
        int had_gpu = (w->gpu != NULL);
        int32_t dx, dy, dw, dh;
        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
        float hz = (float)g_disp_refresh_mhz / 1000.0f;
        int done_fd = -1;
        uint32_t age = (uint32_t)(now_ms() - w->mb_ts_ms);
        int max_busy = (w->mb_has_frame_cb || (s && s->committed_frame_cb != 0)) ? 4 : 2;
        ANativeWindow *nw = w->nw;
        ANativeWindow_acquire(nw);
        int rc;
        if (age >= 50U) {
            rc = wlgpu_present_rect(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                    w->mb_sx, w->mb_sy, w->mb_sw, w->mb_sh,
                                    w->mb_buf->gpu, &done_fd);
        } else {
            rc = wlgpu_present_rect_try(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                        w->mb_sx, w->mb_sy, w->mb_sw, w->mb_sh,
                                        w->mb_buf->gpu, max_busy, &done_fd);
        }
        ANativeWindow_release(nw);
        if (rc == WLGPU_PRESENT_BUSY) continue;

        struct shm_buf *mb = w->mb_buf;
        uint32_t mb_id = w->mb_buf_id;
        w->mb_buf = NULL;
        w->mb_buf_id = 0;
        w->mb_sx = w->mb_sy = w->mb_sw = w->mb_sh = 0;
        w->mb_has_frame_cb = 0;
        w->mb_ts_ms = 0;

        int deferred = 0;
        if (rc == 1) {
            if (done_fd >= 0) {
                deferred = add_pending_rel(done_fd, w->client_idx, mb_id, mb);
            }
            if (!had_gpu && w->gpu && s && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                s->stack_dirty = 1;
                restack_and_sync_tree(c, s, 0);
            }
        } else if (done_fd >= 0) {
            close(done_fd);
        }
        if (!deferred) {
            release_buf_if_live(c, mb_id, mb);
            client_flush(c);
        }
        buf_unref(mb);
    }
}

void *server_loop(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) return NULL;
    LOGI("Wayland server loop started on %s (%dx%d scale=%.3f %.1fHz)",
         g_sock_path, g_disp_w, g_disp_h, (double)g_disp_scale120 / 120.0,
         (double)g_disp_refresh_mhz / 1000.0);

    for (;;) {
        struct pollfd pfds[3 + MAX_CLIENTS + MAX_PENDING_RELS + MAX_CLIP_WRITES];
        int map[MAX_CLIENTS];
        int rel_map[MAX_PENDING_RELS];
        int cw_map[MAX_CLIP_WRITES];
        int nfds = 0, ncli = 0, nr = 0, ncw = 0, cr_idx = -1;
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
        if (g_clip_read.fd >= 0) {
            cr_idx = nfds;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_read.fd, .events = POLLIN };
        }
        int cw_base = nfds;
        for (int i = 0; i < g_nclip_writes; i++) {
            cw_map[ncw++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_writes[i].fd, .events = POLLOUT };
        }
        int poll_ms = -1;
        for (int i = 0; i < MAX_WINS; i++) {
            if (g_wins[i].in_use && g_wins[i].mb_buf) { poll_ms = 50; break; }
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);

        int pr = poll(pfds, (nfds_t)nfds, poll_ms);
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
        drain_win_mailboxes();
        if (cr_idx >= 0 && g_clip_read.fd >= 0 &&
            (pfds[cr_idx].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            int done = 0;
            for (;;) {
                if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
                if (g_clip_read.len == g_clip_read.cap) {
                    size_t nc = g_clip_read.cap ? g_clip_read.cap * 2 : 4096;
                    if (nc > MAX_CLIP_BYTES) nc = MAX_CLIP_BYTES;
                    uint8_t *nb = realloc(g_clip_read.buf, nc);
                    if (!nb) { done = 1; break; }
                    g_clip_read.buf = nb; g_clip_read.cap = nc;
                }
                ssize_t n = read(g_clip_read.fd, g_clip_read.buf + g_clip_read.len,
                                 g_clip_read.cap - g_clip_read.len);
                if (n > 0) { g_clip_read.len += (size_t)n; continue; }
                if (n < 0 && errno == EINTR) continue;
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                done = 1;
                break;
            }
            if (done || (pfds[cr_idx].revents & (POLLERR | POLLNVAL))) {
                if (!g_clip_read.aborted && g_clip_read.len > 0 && g_clip_read.buf) {
                    uint8_t *hc = malloc(g_clip_read.len);
                    if (hc) {
                        memcpy(hc, g_clip_read.buf, g_clip_read.len);
                        free(g_host_clip);
                        g_host_clip = hc;
                        g_host_clip_len = g_clip_read.len;
                        g_host_clip_gen = g_clip_read.gen;
                    }
                    if (g_sel.kind == 0 && g_host_clip && g_host_clip_len > 0) {
                        g_sel.kind = 2;
                        g_sel.gen = next_serial();
                        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
                        for (int k = 0; k < g_sel.nmimes; k++) {
                            snprintf(g_sel.mimes[k], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[k]);
                        }
                        broadcast_selection_to_focused();
                    }
                    queue_cb_bytes(CB_CLIP_SET, 0, g_clip_read.buf, g_clip_read.len, 0, 0, 0);
                }
                clip_read_abort();
            }
        }
        for (int i = ncw - 1; i >= 0; i--) {
            if (!(pfds[cw_base + i].revents & (POLLOUT | POLLERR | POLLHUP | POLLNVAL))) continue;
            int wi = cw_map[i];
            if (wi >= g_nclip_writes) continue;
            struct clip_write *cw = &g_clip_writes[wi];
            int done = (pfds[cw_base + i].revents & (POLLERR | POLLHUP | POLLNVAL)) != 0;
            if (!done) done = clip_write_step(cw);
            if (done) {
                clip_write_close(cw);
                g_clip_writes[wi] = g_clip_writes[--g_nclip_writes];
            }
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
                struct ucred cred;
                socklen_t clen = sizeof(cred);
                if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0 &&
                    clen == sizeof(cred) && cred.pid > 0) {
                    g_clients[slot].pid = cred.pid;
                }
                g_clients[slot].next_srv_id = WL_SERVER_ID_START;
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
        drain_win_mailboxes();
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
    }

    drain_cbs(env);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("Wayland server loop stopped");
    return NULL;
}

