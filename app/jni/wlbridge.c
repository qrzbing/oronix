/*
 * Minimal zero-dependency rootless Wayland server for LGD.
 * Maps each xdg_toplevel 1:1 to a native Android Activity Surface (ANativeWindow),
 * xdg_popup to non-focusable PopupWindow, and wl_subsurface to child ASurfaceControl.
 *
 * shortcut: wl_data_device cancels DnD
 * (clipboard only) and bridges plain UTF-8 with Android ClipboardManager (client-to-client
 * supports arbitrary MIME types); wl_subsurface rendering requires API 29+ ASurfaceControl.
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
#include <setjmp.h>
#include <signal.h>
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
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002U
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#define F_SEAL_SEAL 0x0001
#define F_SEAL_SHRINK 0x0002
#define F_SEAL_GROW 0x0004
#define F_SEAL_WRITE 0x0008
#endif
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LGDWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "LGDWL", __VA_ARGS__)

#define MAX_CLIENTS      32
#define MAX_WINS         64
#define MAX_POPUPS       32
#define MAX_OBJS         65536
#define MAX_SRV_OBJS     128
#define WL_SERVER_ID_START 0xff000000U
#define MAX_FDS          128
#define MAX_PENDING_RELS 128
#define MAX_IN_BUF       (4 * 1024 * 1024)
#define MAX_OUT_BUF      (4 * 1024 * 1024)
#define MAX_MIMES        16
#define MAX_MIME_LEN     96
#define MAX_CLIP_BYTES   (1024 * 1024)
#define MAX_CLIP_WRITES  8
#define MAX_TOUCH_PTS    16
#define MAX_SUB_DEPTH    32
#define DMABUF_BASE_Z    1000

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
    G_TEXT_INPUT = 12,
    G_DATA_CTRL  = 13,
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
    OBJ_XDG_POPUP,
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
    OBJ_DATA_OFFER,
    OBJ_DC_OFFER,
    OBJ_DMABUF,
    OBJ_DMABUF_PARAMS,
    OBJ_FRAC_SCALE_MGR,
    OBJ_FRAC_SCALE,
    OBJ_VIEWPORTER,
    OBJ_VIEWPORT,
    OBJ_TEXT_INPUT_MGR,
    OBJ_TEXT_INPUT,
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

struct wl_region {
    int empty;
    int32_t x, y, w, h;
};

struct xdg_pos {
    int32_t w, h;
    int32_t ax, ay, aw, ah;
    int32_t ox, oy;
    uint32_t anchor, gravity, constraint;
};

struct wl_sub_list {
    uint32_t *ids;
    int n, cap;
};

struct wl_sub {
    uint32_t id;
    uint32_t surf_id;
    uint32_t parent_id;
    int sync;
    int32_t p_x, p_y, c_x, c_y;
    int has_p_pos;
    int has_cached;
    int has_cached_buf;
    struct shm_buf *cached_buf;
    uint32_t cached_buf_id;
    uint32_t cached_frame_cb;
    int has_cached_src;
    int32_t ch_sx, ch_sy, ch_sw, ch_sh;
    int has_cached_dst;
    int32_t ch_dw, ch_dh;
    int has_cached_scale;
    int32_t ch_scale;
    int has_cached_input;
    int ch_input_empty;
    int32_t z_order;
};

struct wl_surf {
    uint32_t id;
    int win_idx;   /* -1 if no toplevel */
    int popup_idx; /* -1 if no popup */
    struct wl_sub *sub;
    struct wlgpu_win *sub_layer;
    int sub_mapped;
    uint32_t c_bw, c_bh;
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
    int has_pending_dst;
    int32_t p_dw, p_dh;
    int32_t c_dw, c_dh;
    int has_pending_geom;
    int32_t p_gx, p_gy, p_gw, p_gh;
    int32_t c_gx, c_gy, c_gw, c_gh;
    int has_pending_input;
    int p_input_empty, c_input_empty;
    int32_t scale;
    int has_pending_scale;
    int32_t p_scale;
    struct wl_sub_list p_stack, c_stack;
    int stack_dirty;
    int has_role;
};

struct touch_pt {
    int active;
    int32_t pid;
    uint32_t surf_id;
    float ox, oy; /* target surface origin in parent Android View pixels */
    int popup_id;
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
    struct touch_pt touches[MAX_TOUCH_PTS];
};

struct wl_popup {
    int in_use;
    int popup_id;
    int client_idx;
    int win_idx;
    int parent_popup_idx;
    uint32_t surf_id;
    uint32_t xdg_surf_id;
    uint32_t popup_obj_id;
    int mapped;
    int done_sent;
    int grabbed;
    uint32_t order;
    int32_t rel_x, rel_y;
    int32_t abs_x, abs_y;
    int32_t log_w, log_h;
    int32_t phys_x, phys_y, phys_w, phys_h;
    ANativeWindow *nw;
    struct wlgpu_win *gpu;
    int has_held;
    struct shm_buf *held_buf;
    uint32_t held_buf_id;
    int32_t held_sx, held_sy, held_sw, held_sh;
};

struct wl_data_src {
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    int nmimes;
};

struct srv_obj {
    uint32_t id;
    uint8_t type;
    uint32_t gen;
    int is_host;
    int src_cidx;
    uint32_t src_id;
};

struct wl_sel {
    int kind; /* 0=none, 1=client, 2=host */
    uint32_t gen;
    int src_cidx;
    uint32_t src_id;
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    int nmimes;
    int sync_started;
};

struct clip_read {
    int fd;
    uint32_t gen;
    int aborted;
    uint8_t *buf;
    size_t len, cap;
};

struct clip_write {
    int fd;
    uint8_t *buf;
    size_t len, off;
};

struct wl_text_input {
    uint32_t id;
    uint32_t focused_surf;
    uint32_t serial;
    int p_state; /* 0=none, 1=enable, -1=disable */
    int enabled;
    int has_p_content;
    uint32_t p_hint, p_purpose;
    uint32_t hint, purpose;
    int has_p_surr;
    uint8_t *p_surr;
    size_t p_surr_len;
    int32_t p_cursor, p_anchor;
    uint32_t p_cause;
    int has_p_cur, has_cur;
    int32_t p_cx, p_cy, p_cw, p_ch;
    int32_t cx, cy, cw, ch;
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
    struct srv_obj *srv_objs;
    uint32_t next_srv_id;

    uint32_t focused_kb_surf;
    uint32_t focused_ptr_surf;
    uint32_t mods_depressed;
    uint32_t mods_locked;
    uint32_t last_sel_gen;
    int sel_sent_focused;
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
enum cb_kind {
    CB_OPEN = 1, CB_CLOSE = 2, CB_TITLE = 3, CB_VSYNC = 4,
    CB_POPUP_OPEN = 5, CB_POPUP_CLOSE = 6, CB_POPUP_UPDATE = 7, CB_POPUP_RAISE = 12,
    CB_CLIP_SET = 8, CB_IME_STATE = 9, CB_IME_SURR = 10, CB_IME_CURSOR = 11,
};
struct java_cb {
    enum cb_kind kind;
    int win_id;
    int32_t i0, i1, i2, i3, i4;
    char a[256];
    char b[128];
    uint8_t *bytes;
    size_t blen;
};
#define MAX_CBS 128

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static JavaVM *g_jvm;
static jclass g_cls;
static jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_vsync;
static jmethodID g_mid_popup_open, g_mid_popup_close, g_mid_popup_update, g_mid_popup_raise;
static jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor;

static int g_running;
static int g_listen_fd = -1;
static int g_wake_fd = -1;
static pthread_t g_thread;
static char g_sock_path[256];
static int32_t g_disp_w = 1920, g_disp_h = 1080, g_disp_mm_w = 240, g_disp_mm_h = 150;
static int32_t g_disp_scale120 = 240, g_disp_refresh_mhz = 60000;
static uint32_t g_serial = 1;
static int g_next_win_id = 1;
static int g_next_popup_id = 1;
static uint32_t g_popup_order = 1;
static int g_keymap_fd = -1;

static struct wl_client g_clients[MAX_CLIENTS];
static struct wl_win g_wins[MAX_WINS];
static struct wl_popup g_popups[MAX_POPUPS];
static struct java_cb g_cbs[MAX_CBS];
static int g_ncbs;
static struct pending_rel g_rels[MAX_PENDING_RELS];
static int g_nrels;

static struct wl_sel g_sel;
static uint8_t *g_host_clip;
static size_t g_host_clip_len;
static uint32_t g_host_clip_gen;
static struct clip_read g_clip_read = { .fd = -1 };
static struct clip_write g_clip_writes[MAX_CLIP_WRITES];
static int g_nclip_writes;

static int32_t log_to_phys(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int64_t p = (int64_t)v * s120;
    return (int32_t)(p >= 0 ? (p + 60) / 120 : (p - 60) / 120);
}

static int32_t phys_to_log(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int32_t l = (int32_t)(((int64_t)v * 120 + s120 / 2) / s120);
    return l > 0 ? l : 1;
}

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

static struct java_cb *alloc_cb(enum cb_kind kind, int win_id) {
    if (g_ncbs >= MAX_CBS) return NULL;
    struct java_cb *cb = &g_cbs[g_ncbs++];
    memset(cb, 0, sizeof(*cb));
    cb->kind = kind;
    cb->win_id = win_id;
    return cb;
}

static void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    if (a) snprintf(cb->a, sizeof(cb->a), "%s", a);
    if (b) snprintf(cb->b, sizeof(cb->b), "%s", b);
}

static void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2; cb->i3 = i3; cb->i4 = i4;
}

static void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len,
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
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2);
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
        }
        free(local[i].bytes);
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
    if (id >= WL_SERVER_ID_START) return; /* server-allocated ids are never delete_id'd */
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

static void flush_or_wake(struct wl_client *c) {
    if (!c || !c->in_use) return;
    client_flush(c);
    if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
}

static struct srv_obj *srv_obj_get(struct wl_client *c, uint32_t id) {
    if (!c || !c->srv_objs || id < WL_SERVER_ID_START) return NULL;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        if (c->srv_objs[i].id == id) return &c->srv_objs[i];
    }
    return NULL;
}

static uint32_t srv_offer_new(struct wl_client *c, uint32_t gen, int is_host,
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

static struct wl_surf *surf_get(struct wl_client *c, uint32_t id) {
    struct wl_obj *o = obj_get(c, id);
    return (o && o->type == OBJ_SURFACE) ? (struct wl_surf *)o->ptr : NULL;
}

static void release_buf_if_live(struct wl_client *c, uint32_t buf_id, struct shm_buf *buf) {
    if (!c || !c->in_use || c->dead || !buf_id) return;
    struct wl_obj *bo = obj_get(c, buf_id);
    if (bo && bo->type == OBJ_BUFFER && (!buf || bo->ptr == buf)) {
        wl_send_raw(c, buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
    }
}

static void send_pointer_leave(struct wl_client *c, uint32_t surf_id);
static int blit_shm_to_window(ANativeWindow *nw, struct shm_buf *b,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh);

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
static void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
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
static void dismiss_popup_tree(int pidx);
static void destroy_popup(struct wl_popup *p, int notify_java);
static void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth);

/* --- Window & popup helpers --- */

static struct wl_win *find_win(int win_id) {
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].win_id == win_id) return &g_wins[i];
    }
    return NULL;
}

static struct wl_popup *find_popup(int popup_id) {
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].popup_id == popup_id) return &g_popups[i];
    }
    return NULL;
}

static int find_win_idx_for_surf(struct wl_client *c, uint32_t sid) {
    for (int d = 0; d < MAX_SUB_DEPTH && sid; d++) {
        struct wl_surf *s = surf_get(c, sid);
        if (!s) return -1;
        if (s->win_idx >= 0) return s->win_idx;
        if (s->popup_idx >= 0) return g_popups[s->popup_idx].win_idx;
        sid = s->sub ? s->sub->parent_id : 0;
    }
    return -1;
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

/* --- Subsurface helpers --- */

static void slist_remove(struct wl_sub_list *l, uint32_t id) {
    for (int i = 0; i < l->n; i++) {
        if (l->ids[i] == id) {
            memmove(&l->ids[i], &l->ids[i + 1], (size_t)(l->n - 1 - i) * sizeof(uint32_t));
            l->n--;
            return;
        }
    }
}

static int slist_find(const struct wl_sub_list *l, uint32_t id) {
    for (int i = 0; i < l->n; i++) if (l->ids[i] == id) return i;
    return -1;
}

static int slist_insert(struct wl_sub_list *l, int pos, uint32_t id) {
    if (l->n >= l->cap) {
        int nc = l->cap ? l->cap * 2 : 8;
        uint32_t *ni = realloc(l->ids, (size_t)nc * sizeof(uint32_t));
        if (!ni) return 0;
        l->ids = ni; l->cap = nc;
    }
    if (pos < 0) pos = 0;
    if (pos > l->n) pos = l->n;
    memmove(&l->ids[pos + 1], &l->ids[pos], (size_t)(l->n - pos) * sizeof(uint32_t));
    l->ids[pos] = id;
    l->n++;
    return 1;
}

static int slist_copy(struct wl_sub_list *dst, const struct wl_sub_list *src) {
    if (src->n == 0) { dst->n = 0; return 1; }
    if (src->n > dst->cap) {
        uint32_t *ni = realloc(dst->ids, (size_t)src->n * sizeof(uint32_t));
        if (!ni) return 0;
        dst->ids = ni; dst->cap = src->n;
    }
    memcpy(dst->ids, src->ids, (size_t)src->n * sizeof(uint32_t));
    dst->n = src->n;
    return 1;
}

static int sub_is_eff_sync(struct wl_client *c, struct wl_surf *s) {
    for (int d = 0; d < MAX_SUB_DEPTH && s && s->sub; d++) {
        if (s->sub->sync) return 1;
        s = surf_get(c, s->sub->parent_id);
    }
    return 0;
}

struct surf_host {
    struct wl_surf *root;
    ANativeWindow *nw;
    int32_t s120;
    int win_id;
    int32_t ox, oy; /* cumulative logical offset from root */
    int32_t base_z;
    int mapped;
};

static int find_surf_host(struct wl_client *c, struct wl_surf *s, struct surf_host *h) {
    memset(h, 0, sizeof(*h));
    int32_t ox = 0, oy = 0;
    struct wl_surf *cur = s;
    for (int d = 0; d < MAX_SUB_DEPTH && cur; d++) {
        if (cur->win_idx >= 0) {
            struct wl_win *w = &g_wins[cur->win_idx];
            if (!w->in_use) return 0;
            h->root = cur; h->nw = w->nw; h->s120 = w->scale120 > 0 ? w->scale120 : 120;
            h->win_id = w->win_id; h->ox = ox - cur->c_gx; h->oy = oy - cur->c_gy;
            h->base_z = wlgpu_has_sc() ? DMABUF_BASE_Z : 0; h->mapped = w->mapped;
            return 1;
        }
        if (cur->popup_idx >= 0) {
            struct wl_popup *p = &g_popups[cur->popup_idx];
            if (!p->in_use) return 0;
            struct wl_win *w = &g_wins[p->win_idx];
            h->root = cur; h->nw = p->nw; h->s120 = (w->in_use && w->scale120 > 0) ? w->scale120 : g_disp_scale120;
            h->win_id = w->in_use ? w->win_id : 0; h->ox = ox - cur->c_gx; h->oy = oy - cur->c_gy;
            h->base_z = wlgpu_has_sc() ? DMABUF_BASE_Z : 0; h->mapped = p->mapped && !p->done_sent;
            return 1;
        }
        if (!cur->sub || !cur->sub->parent_id) return 0;
        ox += cur->sub->c_x;
        oy += cur->sub->c_y;
        cur = surf_get(c, cur->sub->parent_id);
    }
    return 0;
}

static int surf_log_size(const struct wl_surf *s, int32_t *lw, int32_t *lh) {
    if (!s) return 0;
    if (s->c_dw > 0 && s->c_dh > 0) { *lw = s->c_dw; *lh = s->c_dh; return 1; }
    int32_t sc = s->scale > 0 ? s->scale : 1;
    if (s->c_sw > 0 && s->c_sh > 0) {
        *lw = s->c_sw / sc > 0 ? s->c_sw / sc : 1;
        *lh = s->c_sh / sc > 0 ? s->c_sh / sc : 1;
        return 1;
    }
    if (s->c_bw > 0 && s->c_bh > 0) {
        *lw = (int32_t)s->c_bw / sc > 0 ? (int32_t)s->c_bw / sc : 1;
        *lh = (int32_t)s->c_bh / sc > 0 ? (int32_t)s->c_bh / sc : 1;
        return 1;
    }
    return 0;
}

/* Place xdg_surface window-geometry origin at (0,0) of the host SurfaceView without squishing. */
static int root_phys_rect(const struct wl_surf *s, int32_t s120,
                          int32_t host_w, int32_t host_h,
                          int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    int32_t lw = 0, lh = 0;
    if (!surf_log_size(s, &lw, &lh)) return 0;
    int32_t x = -log_to_phys(s->c_gx, s120);
    int32_t y = -log_to_phys(s->c_gy, s120);
    int32_t w = log_to_phys(lw, s120); if (w < 1) w = 1;
    int32_t h = log_to_phys(lh, s120); if (h < 1) h = 1;
    if (x == 0 && host_w > 0 && w >= host_w - 1 && w <= host_w + 1) w = host_w;
    if (y == 0 && host_h > 0 && h >= host_h - 1 && h <= host_h + 1) h = host_h;
    *dx = x; *dy = y; *dw = w; *dh = h;
    return 1;
}

static void send_frac_scale(struct wl_client *c, struct wl_surf *s) {
    if (!c || !s || !s->frac_scale_id) return;
    struct surf_host h;
    uint32_t s120 = (uint32_t)(find_surf_host(c, s, &h) ? h.s120 : g_disp_scale120);
    wl_send_raw(c, s->frac_scale_id, 0, &s120, 4, -1); /* preferred_scale */
}

static void collect_stack_dfs(struct wl_client *c, struct wl_surf *s, uint32_t *out, int *n, int cap, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    if (s->c_stack.n == 0) {
        if (*n < cap) out[(*n)++] = s->id;
        return;
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t id = s->c_stack.ids[i];
        if (id == s->id) {
            if (*n < cap) out[(*n)++] = s->id;
        } else {
            collect_stack_dfs(c, surf_get(c, id), out, n, cap, depth + 1);
        }
    }
}

static void sync_sub_geometries_rec(struct wl_client *c, struct wl_surf *s, const struct surf_host *rh,
                                    int32_t ox, int32_t oy, int parent_vis, int send_scale, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    int vis = parent_vis;
    if (s->sub) {
        ox += s->sub->c_x;
        oy += s->sub->c_y;
        vis = parent_vis && s->sub_mapped;
        if (send_scale) send_frac_scale(c, s);
        int32_t lw = 0, lh = 0;
        if (vis && rh->nw && surf_log_size(s, &lw, &lh)) {
            int32_t px = log_to_phys(ox, rh->s120);
            int32_t py = log_to_phys(oy, rh->s120);
            int32_t pw = log_to_phys(lw, rh->s120); if (pw < 1) pw = 1;
            int32_t ph = log_to_phys(lh, rh->s120); if (ph < 1) ph = 1;
            wlgpu_win_set_rect(s->sub_layer, rh->nw, px, py, pw, ph, s->sub->z_order, 1);
        } else if (s->sub_layer) {
            wlgpu_win_set_rect(s->sub_layer, rh->nw, 0, 0, 0, 0, s->sub->z_order, 0);
        }
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        sync_sub_geometries_rec(c, surf_get(c, cid), rh, ox, oy, vis, send_scale, depth + 1);
    }
}

static void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale) {
    if (!root) return;
    struct surf_host h;
    if (!find_surf_host(c, root, &h) || h.root != root) return;
    uint32_t order[256];
    int n = 0;
    collect_stack_dfs(c, root, order, &n, 256, 0);
    int rpos = 0;
    for (int i = 0; i < n; i++) if (order[i] == root->id) { rpos = i; break; }
    for (int i = 0; i < n; i++) {
        if (order[i] == root->id) continue;
        struct wl_surf *cs = surf_get(c, order[i]);
        if (cs && cs->sub) cs->sub->z_order = h.base_z + (i - rpos);
    }
    if (root->win_idx >= 0) {
        struct wl_win *w = &g_wins[root->win_idx];
        int32_t dx, dy, dw, dh;
        if (w->gpu && w->nw && root_phys_rect(root, h.s120, w->phys_w, w->phys_h, &dx, &dy, &dw, &dh)) {
            wlgpu_win_set_rect(w->gpu, w->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 1);
        }
    } else if (root->popup_idx >= 0) {
        struct wl_popup *p = &g_popups[root->popup_idx];
        int32_t dx, dy, dw, dh;
        if (p->gpu && p->nw && root_phys_rect(root, h.s120, p->phys_w, p->phys_h, &dx, &dy, &dw, &dh)) {
            wlgpu_win_set_rect(p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 1);
        }
    }
    sync_sub_geometries_rec(c, root, &h, -root->c_gx, -root->c_gy, h.mapped && h.nw != NULL, send_scale, 0);
}

static void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub_layer) wlgpu_win_detach(cs->sub_layer);
            detach_sub_tree(c, cs, depth + 1);
        }
    }
}

static void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_cached && (!cs->sub->sync || cs->sub->has_cached_buf)) {
            apply_sub_cached(c, cidx, cs, depth + 1);
        } else {
            flush_attached_subs(c, cidx, cs, depth + 1);
        }
    }
}

static void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    if (s->committed_frame_cb) {
        uint32_t cb = s->committed_frame_cb;
        s->committed_frame_cb = 0;
        send_callback_done(c, cb, time_ms);
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id) fire_tree_frames(c, surf_get(c, cid), time_ms, depth + 1);
    }
}

static void sub_free_cached(struct wl_client *c, struct wl_sub *sub) {
    if (sub->has_cached_buf) {
        release_buf_if_live(c, sub->cached_buf_id, sub->cached_buf);
        buf_unref(sub->cached_buf);
        sub->cached_buf = NULL;
        sub->cached_buf_id = 0;
        sub->has_cached_buf = 0;
    }
    if (sub->cached_frame_cb) {
        if (c && c->in_use && !c->dead) send_callback_done(c, sub->cached_frame_cb, now_ms());
        sub->cached_frame_cb = 0;
    }
    sub->has_cached = sub->has_cached_src = sub->has_cached_dst = sub->has_cached_scale = sub->has_cached_input = 0;
}

static void sub_detach_and_free(struct wl_client *c, struct wl_sub *sub) {
    if (!sub) return;
    struct wl_surf *ps = surf_get(c, sub->parent_id);
    if (ps) {
        slist_remove(&ps->p_stack, sub->surf_id);
        slist_remove(&ps->c_stack, sub->surf_id);
        if (ps->p_stack.n == 1 && ps->p_stack.ids[0] == ps->id) ps->p_stack.n = 0;
        if (ps->c_stack.n == 1 && ps->c_stack.ids[0] == ps->id) ps->c_stack.n = 0;
    }
    struct wl_surf *s = surf_get(c, sub->surf_id);
    if (s) {
        wlgpu_win_destroy(&s->sub_layer);
        detach_sub_tree(c, s, 0);
        s->sub = NULL;
        s->has_role = 0;
        s->sub_mapped = 0;
        if (c->focused_ptr_surf == s->id) {
            send_pointer_leave(c, s->id);
            c->focused_ptr_surf = 0;
        }
    }
    sub_free_cached(c, sub);
    free(sub);
    if (ps) {
        struct surf_host h;
        if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

static void present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s,
                               struct shm_buf *buf, uint32_t buf_id) {
    int deferred = 0;
    if (!buf) {
        s->sub_mapped = 0;
        s->c_bw = s->c_bh = 0;
        if (s->sub_layer) wlgpu_win_set_rect(s->sub_layer, NULL, 0, 0, 0, 0, s->sub->z_order, 0);
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
        return;
    }
    s->c_bw = buf->w;
    s->c_bh = buf->h;
    s->sub_mapped = 1;
    struct surf_host h;
    int32_t lw = 0, lh = 0;
    if (find_surf_host(c, s, &h) && h.mapped && h.nw && surf_log_size(s, &lw, &lh)) {
        int32_t px = log_to_phys(h.ox, h.s120);
        int32_t py = log_to_phys(h.oy, h.s120);
        int32_t pw = log_to_phys(lw, h.s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, h.s120); if (ph < 1) ph = 1;
        ANativeWindow_acquire(h.nw);
        if (buf->is_dmabuf) {
            int done_fd = -1;
            float hz = (float)g_disp_refresh_mhz / 1000.0f;
            wlgpu_present_rect(&s->sub_layer, h.nw, px, py, pw, ph, s->sub->z_order, hz,
                               s->c_sx, s->c_sy, s->c_sw, s->c_sh, buf->gpu, &done_fd);
            if (done_fd >= 0) deferred = add_pending_rel(done_fd, cidx, buf_id, buf);
        } else {
            present_shm_layer(c, &s->sub_layer, h.nw, px, py, pw, ph, s->sub->z_order, 0.0f,
                              buf, s->c_sx, s->c_sy, s->c_sw, s->c_sh, 0);
        }
        ANativeWindow_release(h.nw);
    } else if (s->sub) {
        /* Hold latest buffer until host ANativeWindow attaches (e.g. popup or unattached toplevel) */
        if (s->sub->has_cached_buf) {
            release_buf_if_live(c, s->sub->cached_buf_id, s->sub->cached_buf);
            buf_unref(s->sub->cached_buf);
        }
        buf->refs++;
        s->sub->cached_buf = buf;
        s->sub->cached_buf_id = buf_id;
        s->sub->has_cached_buf = 1;
        s->sub->has_cached = 1;
        return;
    }
    if (!deferred) release_buf_if_live(c, buf_id, buf);
}

static void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    int need_restack = 0, need_geom = 0;
    if (s->stack_dirty) {
        slist_copy(&s->c_stack, &s->p_stack);
        s->stack_dirty = 0;
        need_restack = 1;
    }
    if (need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_p_pos) {
            cs->sub->c_x = cs->sub->p_x;
            cs->sub->c_y = cs->sub->p_y;
            cs->sub->has_p_pos = 0;
            need_geom = 1;
        }
        if (cs->sub->sync && cs->sub->has_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            need_geom = 1;
        }
    }
    if (need_geom || need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

static void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    struct wl_sub *sub = s->sub;
    if (!sub || !sub->has_cached || depth >= MAX_SUB_DEPTH) return;
    if (sub->has_cached_src) {
        s->c_sx = sub->ch_sx; s->c_sy = sub->ch_sy; s->c_sw = sub->ch_sw; s->c_sh = sub->ch_sh;
        sub->has_cached_src = 0;
    }
    int dst_changed = 0;
    if (sub->has_cached_dst) {
        s->c_dw = sub->ch_dw; s->c_dh = sub->ch_dh;
        sub->has_cached_dst = 0;
        dst_changed = 1;
    }
    if (sub->has_cached_scale) {
        s->scale = sub->ch_scale;
        sub->has_cached_scale = 0;
        dst_changed = 1;
    }
    if (sub->has_cached_input) {
        s->c_input_empty = sub->ch_input_empty;
        sub->has_cached_input = 0;
    }
    int has_buf = sub->has_cached_buf;
    struct shm_buf *buf = sub->cached_buf;
    uint32_t buf_id = sub->cached_buf_id;
    sub->has_cached_buf = 0;
    sub->cached_buf = NULL;
    sub->cached_buf_id = 0;
    uint32_t fcb = sub->cached_frame_cb;
    sub->cached_frame_cb = 0;
    sub->has_cached = 0;

    if (has_buf) {
        present_sub_buffer(c, cidx, s, buf, buf_id);
        buf_unref(buf);
    } else if (dst_changed) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
    if (fcb) {
        if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
        s->committed_frame_cb = fcb;
        struct surf_host h;
        if (find_surf_host(c, s, &h) && h.nw && h.win_id > 0) queue_cb(CB_VSYNC, h.win_id, NULL, NULL);
    }
    commit_child_subsurfaces(c, cidx, s, depth + 1);
}

/* --- Popup positioning & lifecycle --- */

static uint32_t flip_edge(uint32_t e, int horiz) {
    if (horiz) {
        switch (e) {
        case 3: return 4; case 4: return 3;
        case 5: return 7; case 7: return 5;
        case 6: return 8; case 8: return 6;
        default: return e;
        }
    }
    switch (e) {
    case 1: return 2; case 2: return 1;
    case 5: return 6; case 6: return 5;
    case 7: return 8; case 8: return 7;
    default: return e;
    }
}

static int32_t anchor_pt(int32_t a, int32_t aw, uint32_t anchor, int horiz) {
    if (horiz) {
        if (anchor == 3 || anchor == 5 || anchor == 6) return a;
        if (anchor == 4 || anchor == 7 || anchor == 8) return a + aw;
    } else {
        if (anchor == 1 || anchor == 5 || anchor == 7) return a;
        if (anchor == 2 || anchor == 6 || anchor == 8) return a + aw;
    }
    return a + aw / 2;
}

static int32_t gravity_pt(int32_t pt, int32_t sz, uint32_t gravity, int horiz) {
    if (horiz) {
        if (gravity == 3 || gravity == 5 || gravity == 6) return pt - sz;
        if (gravity == 4 || gravity == 7 || gravity == 8) return pt;
    } else {
        if (gravity == 1 || gravity == 5 || gravity == 7) return pt - sz;
        if (gravity == 2 || gravity == 6 || gravity == 8) return pt;
    }
    return pt - sz / 2;
}

static int32_t axis_overflow(int32_t p, int32_t sz, int32_t lim) {
    int32_t lo = p < 0 ? -p : 0;
    int32_t hi = (p + sz > lim) ? (p + sz - lim) : 0;
    return lo + hi;
}

static void place_axis(int32_t a, int32_t aw, int32_t sz, int32_t off,
                       uint32_t anchor, uint32_t gravity, uint32_t ca,
                       int32_t parent_off, int32_t lim, int horiz,
                       int32_t *out_abs, int32_t *out_sz) {
    if (sz < 1) sz = 1;
    int32_t pos = parent_off + gravity_pt(anchor_pt(a, aw, anchor, horiz), sz, gravity, horiz) + off;
    uint32_t slide_bit = horiz ? 1U : 2U;
    uint32_t flip_bit = horiz ? 4U : 8U;
    uint32_t resize_bit = horiz ? 16U : 32U;
    if (axis_overflow(pos, sz, lim) > 0 && (ca & flip_bit)) {
        uint32_t fa = flip_edge(anchor, horiz), fg = flip_edge(gravity, horiz);
        int32_t fpos = parent_off + gravity_pt(anchor_pt(a, aw, fa, horiz), sz, fg, horiz) - off;
        if (axis_overflow(fpos, sz, lim) < axis_overflow(pos, sz, lim)) pos = fpos;
    }
    if (axis_overflow(pos, sz, lim) > 0 && (ca & slide_bit)) {
        if (pos + sz > lim) pos = lim - sz;
        if (pos < 0) pos = 0;
    }
    if (axis_overflow(pos, sz, lim) > 0 && (ca & resize_bit)) {
        if (pos < 0) { sz += pos; pos = 0; }
        if (pos + sz > lim) sz = lim - pos;
        if (sz < 1) sz = 1;
    }
    *out_abs = pos;
    *out_sz = sz;
}

static void place_popup(struct wl_popup *p, const struct xdg_pos *pos) {
    struct wl_win *w = &g_wins[p->win_idx];
    int32_t s120 = w->scale120 > 0 ? w->scale120 : g_disp_scale120;
    int32_t lim_w = phys_to_log(w->phys_w > 0 ? w->phys_w : g_disp_w, s120);
    int32_t lim_h = phys_to_log(w->phys_h > 0 ? w->phys_h : g_disp_h, s120);
    int32_t p_abs_x = 0, p_abs_y = 0;
    if (p->parent_popup_idx >= 0 && g_popups[p->parent_popup_idx].in_use) {
        p_abs_x = g_popups[p->parent_popup_idx].abs_x;
        p_abs_y = g_popups[p->parent_popup_idx].abs_y;
    }
    int32_t abs_x = 0, abs_y = 0, lw = pos->w, lh = pos->h;
    place_axis(pos->ax, pos->aw, pos->w, pos->ox, pos->anchor, pos->gravity,
               pos->constraint, p_abs_x, lim_w, 1, &abs_x, &lw);
    place_axis(pos->ay, pos->ah, pos->h, pos->oy, pos->anchor, pos->gravity,
               pos->constraint, p_abs_y, lim_h, 0, &abs_y, &lh);
    p->abs_x = abs_x; p->abs_y = abs_y;
    p->rel_x = abs_x - p_abs_x;
    p->rel_y = abs_y - p_abs_y;
    p->log_w = lw; p->log_h = lh;
    p->phys_x = log_to_phys(abs_x, s120);
    p->phys_y = log_to_phys(abs_y, s120);
    p->phys_w = log_to_phys(lw, s120); if (p->phys_w < 1) p->phys_w = 1;
    p->phys_h = log_to_phys(lh, s120); if (p->phys_h < 1) p->phys_h = 1;
}

static void popup_release_held(struct wl_client *c, struct wl_popup *p) {
    if (!p->has_held) return;
    release_buf_if_live(c, p->held_buf_id, p->held_buf);
    buf_unref(p->held_buf);
    p->held_buf = NULL;
    p->held_buf_id = 0;
    p->has_held = 0;
}

static void dismiss_popup_tree(int pidx) {
    if (pidx < 0 || pidx >= MAX_POPUPS || !g_popups[pidx].in_use) return;
    /* Dismiss descendant popups topmost-first per xdg-shell spec */
    for (;;) {
        int best = -1;
        for (int i = 0; i < MAX_POPUPS; i++) {
            if (g_popups[i].in_use && g_popups[i].parent_popup_idx == pidx && !g_popups[i].done_sent) {
                if (best < 0 || g_popups[i].order > g_popups[best].order) best = i;
            }
        }
        if (best < 0) break;
        dismiss_popup_tree(best);
    }
    struct wl_popup *p = &g_popups[pidx];
    if (p->done_sent) return;
    p->done_sent = 1;
    p->grabbed = 0;
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        popup_release_held(c, p);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) detach_sub_tree(c, s, 0);
        if (c->focused_ptr_surf == p->surf_id) {
            send_pointer_leave(c, p->surf_id);
            c->focused_ptr_surf = 0;
        }
        if (!c->dead && p->popup_obj_id) {
            wl_send_raw(c, p->popup_obj_id, 1, NULL, 0, -1); /* xdg_popup.popup_done */
        }
    }
    if (p->mapped) {
        p->mapped = 0;
        queue_cb(CB_POPUP_CLOSE, p->popup_id, NULL, NULL);
    }
}

static int popup_is_ancestor_or_self(int pidx, int anc_idx) {
    for (int d = 0; d < MAX_POPUPS && pidx >= 0; d++) {
        if (pidx == anc_idx) return 1;
        pidx = g_popups[pidx].in_use ? g_popups[pidx].parent_popup_idx : -1;
    }
    return 0;
}

static void send_popup_configure(struct wl_client *c, struct wl_popup *p) {
    struct msg_buf pm = {.n = 0};
    mb_i32(&pm, p->rel_x); mb_i32(&pm, p->rel_y);
    mb_i32(&pm, p->log_w); mb_i32(&pm, p->log_h);
    wl_send_raw(c, p->popup_obj_id, 0, pm.b, pm.n, -1); /* xdg_popup.configure */
    struct msg_buf sm = {.n = 0};
    mb_u32(&sm, next_serial());
    wl_send_raw(c, p->xdg_surf_id, 0, sm.b, sm.n, -1); /* xdg_surface.configure */
}

static int dismiss_win_grabbed_popups(int win_idx, int keep_pidx) {
    int count = 0;
    for (;;) {
        int best = -1;
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != win_idx || p->done_sent || !p->grabbed) continue;
            if (keep_pidx >= 0 && popup_is_ancestor_or_self(keep_pidx, i)) continue;
            if (best < 0 || p->order > g_popups[best].order) best = i;
        }
        if (best < 0) break;
        dismiss_popup_tree(best);
        count++;
    }
    return count;
}

/* Bring an occluded ungrabbed popup (and its descendants) to the front on tap/click. */
static void raise_popup_if_occluded(int pidx) {
    if (pidx < 0 || pidx >= MAX_POPUPS) return;
    struct wl_popup *p = &g_popups[pidx];
    if (!p->in_use || !p->mapped || p->done_sent || p->grabbed) return;
    int wi = p->win_idx, occluded = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *q = &g_popups[i];
        if (q->in_use && q->win_idx == wi && q->mapped && !q->done_sent
            && q->order > p->order && !popup_is_ancestor_or_self(i, pidx)) {
            occluded = 1;
            break;
        }
    }
    if (!occluded) return;
    int list[MAX_POPUPS], n = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *q = &g_popups[i];
        if (q->in_use && q->win_idx == wi && q->mapped && !q->done_sent
            && popup_is_ancestor_or_self(i, pidx)) {
            list[n++] = i;
        }
    }
    for (int i = 0; i < n; i++) {
        for (int j = i + 1; j < n; j++) {
            if (g_popups[list[j]].order < g_popups[list[i]].order) {
                int tmp = list[i]; list[i] = list[j]; list[j] = tmp;
            }
        }
    }
    for (int i = 0; i < n; i++) {
        struct wl_popup *q = &g_popups[list[i]];
        q->order = g_popup_order++;
        queue_cb(CB_POPUP_RAISE, q->popup_id, NULL, NULL);
    }
}

static void destroy_popup(struct wl_popup *p, int notify_java) {
    if (!p || !p->in_use) return;
    int pidx = (int)(p - g_popups);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].parent_popup_idx == pidx) {
            dismiss_popup_tree(i);
            g_popups[i].parent_popup_idx = -1;
        }
    }
    int pid = p->popup_id;
    int was_mapped = p->mapped;
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        popup_release_held(c, p);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) {
            detach_sub_tree(c, s, 0);
            s->popup_idx = -1;
            s->has_role = 0;
        }
        if (c->focused_ptr_surf == p->surf_id) {
            if (!c->dead) send_pointer_leave(c, p->surf_id);
            c->focused_ptr_surf = 0;
        }
    }
    wlgpu_win_destroy(&p->gpu);
    if (p->nw) { ANativeWindow_release(p->nw); p->nw = NULL; }
    memset(p, 0, sizeof(*p));
    if (notify_java && was_mapped) queue_cb(CB_POPUP_CLOSE, pid, NULL, NULL);
}

static void present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p,
                              struct shm_buf *buf, uint32_t buf_id,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    int deferred = 0;
    if (buf && p->nw) {
        int had_gpu = (p->gpu != NULL);
        struct wl_surf *ps = surf_get(c, p->surf_id);
        int32_t s120 = (g_wins[p->win_idx].in_use && g_wins[p->win_idx].scale120 > 0)
                       ? g_wins[p->win_idx].scale120 : g_disp_scale120;
        int32_t dx = 0, dy = 0, dw = p->phys_w, dh = p->phys_h;
        if (ps) root_phys_rect(ps, s120, p->phys_w, p->phys_h, &dx, &dy, &dw, &dh);
        ANativeWindow_acquire(p->nw);
        if (buf->is_dmabuf) {
            int done_fd = -1;
            wlgpu_present_rect(&p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 0.0f,
                               sx, sy, sw, sh, buf->gpu, &done_fd);
            if (done_fd >= 0) deferred = add_pending_rel(done_fd, cidx, buf_id, buf);
        } else {
            present_shm_layer(c, &p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 0.0f,
                              buf, sx, sy, sw, sh, 1);
        }
        ANativeWindow_release(p->nw);
        if (!had_gpu && p->gpu && ps) restack_and_sync_tree(c, ps, 0);
    }
    if (!deferred) release_buf_if_live(c, buf_id, buf);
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
    int32_t lw = phys_to_log(w->phys_w, s120);
    int32_t lh = phys_to_log(w->phys_h, s120);

    uint32_t states[6];
    uint32_t ns = 0;
    states[ns++] = 1; /* XDG_TOPLEVEL_STATE_MAXIMIZED (drops GTK3/GTK4/Firefox CSD shadow margins) */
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
    int wi = (int)(w - g_wins);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].win_idx == wi) destroy_popup(&g_popups[i], notify_java);
    }
    int wid = w->win_id;
    int was_mapped = w->mapped;
    wlgpu_win_destroy(&w->gpu);
    if (w->nw) {
        ANativeWindow_release(w->nw);
        w->nw = NULL;
    }
    struct wl_client *c = &g_clients[w->client_idx];
    if (c->in_use) {
        struct wl_surf *s = surf_get(c, w->surf_id);
        if (s) {
            detach_sub_tree(c, s, 0);
            s->win_idx = -1;
            s->has_role = 0;
        }
        if (c->focused_kb_surf == w->surf_id) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_TEXT_INPUT && c->objs[i].ptr) {
                    struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
                    if (ti->focused_surf == w->surf_id) {
                        if (!c->dead) wl_send_raw(c, i, 1, &w->surf_id, 4, -1);
                        ti->focused_surf = 0;
                        ti->enabled = 0;
                    }
                }
            }
            c->focused_kb_surf = 0;
            c->sel_sent_focused = 0;
        }
        if (c->focused_ptr_surf == w->surf_id) c->focused_ptr_surf = 0;
    }
    memset(w, 0, sizeof(*w));
    if (notify_java && was_mapped) queue_cb(CB_CLOSE, wid, NULL, NULL);
}

static int blit_shm_to_window(ANativeWindow *nw, struct shm_buf *b,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!nw || !b || !b->pool || !b->pool->data) return 0;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)b->pool->size) return 0;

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
        if (ANativeWindow_setBuffersGeometry(nw, rw, rh, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) != 0) return 0;
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(nw, &out, NULL) != 0) return 0;

    uint32_t cw = (uint32_t)(out.width < rw ? out.width : rw);
    uint32_t ch = (uint32_t)(out.height < rh ? out.height : rh);
    const uint8_t *src_base = b->pool->data + b->offset + (size_t)cy * b->stride + (size_t)cx * 4;
    uint32_t *dst_base = (uint32_t *)out.bits;
    int copied = wl_shm_copy_bgra(dst_base, (uint32_t)out.stride, src_base, b->stride, cw, ch, b->format == 1);
    ANativeWindow_unlockAndPost(nw);
    return copied ? 1 : -1;
}

static void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver) {
    struct msg_buf gm = {.n = 0};
    mb_i32(&gm, 0); mb_i32(&gm, 0);
    mb_i32(&gm, g_disp_mm_w); mb_i32(&gm, g_disp_mm_h);
    mb_i32(&gm, 0); /* subpixel unknown */
    mb_str(&gm, "LGD"); mb_str(&gm, "AndroidDisplay");
    mb_i32(&gm, 0); /* transform normal */
    wl_send_raw(c, oid, 0, gm.b, gm.n, -1); /* geometry */

    struct msg_buf mm = {.n = 0};
    mb_u32(&mm, 3); /* current | preferred */
    mb_i32(&mm, g_disp_w); mb_i32(&mm, g_disp_h);
    mb_i32(&mm, g_disp_refresh_mhz);
    wl_send_raw(c, oid, 1, mm.b, mm.n, -1); /* mode */

    if (ver >= 4) {
        struct msg_buf nm = {.n = 0};
        mb_str(&nm, "LGD-0");
        wl_send_raw(c, oid, 4, nm.b, nm.n, -1); /* name */
        struct msg_buf dm = {.n = 0};
        mb_str(&dm, "LGD Android Display");
        wl_send_raw(c, oid, 5, dm.b, dm.n, -1); /* description */
    }
    if (ver >= 2) {
        struct msg_buf sm = {.n = 0};
        mb_i32(&sm, ceil_int_scale(g_disp_scale120));
        wl_send_raw(c, oid, 3, sm.b, sm.n, -1); /* scale */
        wl_send_raw(c, oid, 2, NULL, 0, -1);    /* done */
    }
}

/* --- Clipboard (wl_data_device_manager) helpers --- */

static const char *const HOST_CLIP_MIMES[] = {
    "text/plain;charset=utf-8", "UTF8_STRING", "text/plain", "TEXT",
};

static int is_host_text_mime(const char *m) {
    if (!m) return 0;
    for (size_t i = 0; i < sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]); i++) {
        if (strcmp(m, HOST_CLIP_MIMES[i]) == 0) return 1;
    }
    return 0;
}

static const char *pick_best_text_mime(const char mimes[MAX_MIMES][MAX_MIME_LEN], int n) {
    for (size_t p = 0; p < 3; p++) {
        for (int i = 0; i < n; i++) {
            if (strcmp(mimes[i], HOST_CLIP_MIMES[p]) == 0) return mimes[i];
        }
    }
    return NULL;
}

static void clip_read_abort(void) {
    if (g_clip_read.fd >= 0) { close(g_clip_read.fd); g_clip_read.fd = -1; }
    free(g_clip_read.buf);
    memset(&g_clip_read, 0, sizeof(g_clip_read));
    g_clip_read.fd = -1;
}

static int cancel_data_src(struct wl_client *c, uint32_t src_id) {
    struct wl_obj *so = obj_get(c, src_id);
    if (!so || so->type != OBJ_DATA_SRC) return 0;
    wl_send_raw(c, src_id, so->aux ? 1 : 2, NULL, 0, -1); /* ext_data_control_source/wl_data_source.cancelled */
    return 1;
}

static void cancel_client_selection_source(void) {
    if (g_sel.kind != 1) return;
    if (g_sel.src_cidx >= 0 && g_sel.src_cidx < MAX_CLIENTS) {
        struct wl_client *sc = &g_clients[g_sel.src_cidx];
        if (sc->in_use && !sc->dead && cancel_data_src(sc, g_sel.src_id)) {
            flush_or_wake(sc);
        }
    }
}

static int send_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc) {
    uint16_t sel_op = is_dc ? 1 : 5;
    if (g_sel.kind == 0 || g_sel.nmimes <= 0) {
        uint32_t zero = 0;
        wl_send_raw(c, dev_id, sel_op, &zero, 4, -1);
        return 1;
    }
    uint32_t oid = srv_offer_new(c, g_sel.gen, g_sel.kind == 2, g_sel.src_cidx, g_sel.src_id,
                                 is_dc ? OBJ_DC_OFFER : OBJ_DATA_OFFER);
    if (!oid) return 0;
    wl_send_raw(c, dev_id, 0, &oid, 4, -1); /* data_offer */
    for (int k = 0; k < g_sel.nmimes; k++) {
        struct msg_buf m = {.n = 0};
        mb_str(&m, g_sel.mimes[k]);
        wl_send_raw(c, oid, 0, m.b, m.n, -1); /* offer */
    }
    wl_send_raw(c, dev_id, sel_op, &oid, 4, -1); /* selection */
    return 1;
}

static void send_selection_to_client(struct wl_client *c, int force) {
    if (!c || !c->in_use || c->dead || !c->focused_kb_surf) return;
    if (!force && c->sel_sent_focused && c->last_sel_gen == g_sel.gen) return;
    int sent = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_DATA_DEV && !c->objs[i].aux && send_selection_to_dev(c, i, 0)) {
            sent = 1;
        }
    }
    if (sent || g_sel.kind == 0) {
        c->last_sel_gen = g_sel.gen;
        c->sel_sent_focused = 1;
    }
}

static void broadcast_selection_to_focused(void) {
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct wl_client *c = &g_clients[i];
        if (!c->in_use || c->dead) continue;
        int dirty = 0;
        if (c->focused_kb_surf) { send_selection_to_client(c, 1); dirty = 1; }
        for (uint32_t j = 1; j < c->objs_hi; j++) {
            if (c->objs[j].type == OBJ_DATA_DEV && c->objs[j].aux && send_selection_to_dev(c, j, 1)) {
                dirty = 1;
            }
        }
        if (dirty) flush_or_wake(c);
    }
}

static void maybe_start_clip_sync(void) {
    if (g_sel.kind != 1 || g_sel.sync_started) return;
    const char *mime = pick_best_text_mime(g_sel.mimes, g_sel.nmimes);
    if (!mime) return;
    struct wl_client *sc = &g_clients[g_sel.src_cidx];
    if (!sc->in_use || sc->dead) return;
    struct wl_obj *so = obj_get(sc, g_sel.src_id);
    if (!so || so->type != OBJ_DATA_SRC) return;
    int pfd[2];
    if (pipe2(pfd, O_NONBLOCK | O_CLOEXEC) != 0) return;
    clip_read_abort();
    g_clip_read.fd = pfd[0];
    g_clip_read.gen = g_sel.gen;
    g_sel.sync_started = 1;
    struct msg_buf m = {.n = 0};
    mb_str(&m, mime);
    wl_send_raw(sc, g_sel.src_id, so->aux ? 0 : 1, m.b, m.n, pfd[1]); /* send */
    close(pfd[1]);
}

static void start_clip_write(int fd, const uint8_t *data, size_t len) {
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n > 0) { off += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        close(fd);
        return;
    }
    if (off >= len || g_nclip_writes >= MAX_CLIP_WRITES) {
        close(fd);
        return;
    }
    uint8_t *cp = malloc(len - off);
    if (!cp) { close(fd); return; }
    memcpy(cp, data + off, len - off);
    g_clip_writes[g_nclip_writes++] = (struct clip_write){ .fd = fd, .buf = cp, .len = len - off, .off = 0 };
}

static void on_data_source_gone(int cidx, uint32_t src_id) {
    if (g_sel.kind != 1 || g_sel.src_cidx != cidx) return;
    if (src_id != 0 && g_sel.src_id != src_id) return;
    /* Keep copied UTF-8 alive as host selection if already synced, matching Android clipboard persistence */
    if (g_host_clip && g_host_clip_len > 0 && g_host_clip_gen == g_sel.gen) {
        g_sel.kind = 2;
        g_sel.gen++;
        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
        for (int i = 0; i < g_sel.nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[i]);
    } else {
        g_sel.kind = 0;
        g_sel.gen++;
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
}

/* --- Text input (zwp_text_input_v3) helpers --- */

static size_t utf8_clamp(const uint8_t *s, size_t len, size_t max) {
    if (len <= max) return len;
    size_t n = max;
    while (n > 0 && (s[n] & 0xC0) == 0x80) n--;
    return n > 0 ? n : max;
}

static void send_ti_str(struct wl_client *c, uint32_t ti_id, uint16_t op,
                        const uint8_t *s, size_t len, int has_cursor, int32_t cb, int32_t ce) {
    uint8_t buf[4096];
    if (len > 4000) len = utf8_clamp(s, len, 4000);
    uint32_t slen = (uint32_t)len + 1U;
    size_t pad = align4(slen);
    size_t pos = 0;
    memcpy(buf + pos, &slen, 4); pos += 4;
    for (size_t i = 0; i < len; i++) buf[pos + i] = s[i] ? s[i] : ' ';
    memset(buf + pos + len, 0, pad - len);
    pos += pad;
    if (has_cursor) {
        memcpy(buf + pos, &cb, 4); pos += 4;
        memcpy(buf + pos, &ce, 4); pos += 4;
    }
    wl_send_raw(c, ti_id, op, buf, pos, -1);
}

static void send_ti_enter(struct wl_client *c, uint32_t surf_id) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
        struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
        if (ti->focused_surf == surf_id) continue;
        if (ti->focused_surf) wl_send_raw(c, i, 1, &ti->focused_surf, 4, -1); /* leave */
        ti->focused_surf = surf_id;
        ti->enabled = 0;
        ti->p_state = 0;
        wl_send_raw(c, i, 0, &surf_id, 4, -1); /* enter */
    }
}

static void send_ti_leave(struct wl_client *c, uint32_t surf_id) {
    int wi = find_win_idx_for_surf(c, surf_id);
    int wid = (wi >= 0 && g_wins[wi].in_use) ? g_wins[wi].win_id : 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
        struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
        if (ti->focused_surf != surf_id) continue;
        wl_send_raw(c, i, 1, &surf_id, 4, -1); /* leave */
        int was = ti->enabled;
        ti->focused_surf = 0;
        ti->enabled = 0;
        ti->p_state = 0;
        if (was && wid > 0) queue_cb_ints(CB_IME_STATE, wid, 0, 0, 0, 0, 0);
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
    send_ti_enter(c, surf_id);
    send_selection_to_client(c, 0);
}

static void send_keyboard_leave(struct wl_client *c, uint32_t surf_id) {
    send_ti_leave(c, surf_id);
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, surf_id);
        wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_keyboard.leave */
    }
    c->sel_sent_focused = 0;
}

static void focus_win_keyboard(struct wl_win *win) {
    struct wl_client *c = &g_clients[win->client_idx];
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (i == win->client_idx || !g_clients[i].in_use || !g_clients[i].focused_kb_surf) continue;
        if (!g_clients[i].dead) send_keyboard_leave(&g_clients[i], g_clients[i].focused_kb_surf);
        g_clients[i].focused_kb_surf = 0;
        flush_or_wake(&g_clients[i]);
    }
    if (c->focused_kb_surf != win->surf_id) {
        if (c->focused_kb_surf) send_keyboard_leave(c, c->focused_kb_surf);
        c->focused_kb_surf = win->surf_id;
        send_keyboard_enter(c, win->surf_id);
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

static int surf_in_root(struct wl_client *c, uint32_t sid, uint32_t root_id) {
    for (int d = 0; d < MAX_SUB_DEPTH && sid; d++) {
        if (sid == root_id) return 1;
        struct wl_surf *s = surf_get(c, sid);
        sid = (s && s->sub) ? s->sub->parent_id : 0;
    }
    return 0;
}

static int hit_test_sub_rec(struct wl_client *c, struct wl_surf *s, int32_t ox, int32_t oy,
                            double lx, double ly, uint32_t *out_sid, int32_t *out_ox, int32_t *out_oy, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return 0;
    if (s->sub && !s->sub_mapped) return 0;
    for (int i = s->c_stack.n - 1; i >= 0; i--) {
        uint32_t id = s->c_stack.ids[i];
        if (id == s->id) {
            if (s->sub && !s->c_input_empty) {
                int32_t lw = 0, lh = 0;
                if (surf_log_size(s, &lw, &lh) && lx >= ox && lx < ox + lw && ly >= oy && ly < oy + lh) {
                    *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                    return 1;
                }
            } else if (!s->sub) {
                *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                return 1;
            }
        } else {
            struct wl_surf *cs = surf_get(c, id);
            if (cs && cs->sub && hit_test_sub_rec(c, cs, ox + cs->sub->c_x, oy + cs->sub->c_y,
                                                  lx, ly, out_sid, out_ox, out_oy, depth + 1)) {
                return 1;
            }
        }
    }
    if (s->c_stack.n == 0) {
        if (s->sub && !s->c_input_empty) {
            int32_t lw = 0, lh = 0;
            if (surf_log_size(s, &lw, &lh) && lx >= ox && lx < ox + lw && ly >= oy && ly < oy + lh) {
                *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                return 1;
            }
        } else if (!s->sub) {
            *out_sid = s->id; *out_ox = ox; *out_oy = oy;
            return 1;
        }
    }
    return 0;
}

static uint32_t hit_test_root(struct wl_client *c, uint32_t root_id, int32_t s120,
                              float px, float py, float *out_ox_px, float *out_oy_px) {
    struct wl_surf *root = surf_get(c, root_id);
    double sc = s120 > 0 ? (double)s120 : 120.0;
    int32_t rgx = root ? root->c_gx : 0, rgy = root ? root->c_gy : 0;
    float def_ox = (float)(-(double)rgx * sc / 120.0);
    float def_oy = (float)(-(double)rgy * sc / 120.0);
    if (!root || root->c_stack.n == 0) { *out_ox_px = def_ox; *out_oy_px = def_oy; return root_id; }
    double lx = (double)px * 120.0 / sc;
    double ly = (double)py * 120.0 / sc;
    uint32_t sid = root_id;
    int32_t ox = -rgx, oy = -rgy;
    if (hit_test_sub_rec(c, root, -rgx, -rgy, lx, ly, &sid, &ox, &oy, 0)) {
        *out_ox_px = (float)((double)ox * sc / 120.0);
        *out_oy_px = (float)((double)oy * sc / 120.0);
        return sid;
    }
    *out_ox_px = def_ox; *out_oy_px = def_oy;
    return root_id;
}

static int find_popup_at(int win_idx, float px, float py) {
    int best = -1;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != win_idx || !p->mapped || p->done_sent) continue;
        if (px >= (float)p->phys_x && px < (float)(p->phys_x + p->phys_w) &&
            py >= (float)p->phys_y && py < (float)(p->phys_y + p->phys_h)) {
            if (best < 0 || p->order > g_popups[best].order) best = i;
        }
    }
    return best;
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
    struct rd r = { payload, 0, plen, 1 };

    if (oid >= WL_SERVER_ID_START) {
        struct srv_obj *so = srv_obj_get(c, oid);
        int is_dc = (so && so->type == OBJ_DC_OFFER);
        if (!so || (so->type != OBJ_DATA_OFFER && !is_dc)) {
            if (op == 1) { int fd = pop_in_fd(c); if (fd >= 0) close(fd); }
            return;
        }
        uint16_t recv_op = is_dc ? 0 : 1, dest_op = is_dc ? 1 : 2;
        if (op == recv_op) { /* receive(mime, fd) */
            const char *mime = rd_str(&r);
            int fd = pop_in_fd(c);
            if (!r.ok || fd < 0) { if (fd >= 0) close(fd); return; }
            if (so->gen != g_sel.gen) { close(fd); return; }
            if (so->is_host) {
                if (is_host_text_mime(mime) && g_host_clip && g_host_clip_len > 0) {
                    start_clip_write(fd, g_host_clip, g_host_clip_len);
                } else {
                    close(fd);
                }
            } else if (so->src_cidx >= 0 && so->src_cidx < MAX_CLIENTS) {
                struct wl_client *sc = &g_clients[so->src_cidx];
                struct wl_obj *src_o = (sc->in_use && !sc->dead) ? obj_get(sc, so->src_id) : NULL;
                if (src_o && src_o->type == OBJ_DATA_SRC && g_sel.kind == 1 &&
                    g_sel.src_cidx == so->src_cidx && g_sel.src_id == so->src_id) {
                    struct msg_buf m = {.n = 0};
                    mb_str(&m, mime);
                    wl_send_raw(sc, so->src_id, src_o->aux ? 0 : 1, m.b, m.n, fd); /* send */
                    client_flush(sc);
                }
                close(fd);
            } else {
                close(fd);
            }
        } else if (op == dest_op) { /* destroy (no delete_id for server-allocated ids) */
            so->id = 0;
        }
        return;
    }

    struct wl_obj *o = obj_get(c, oid);
    if (!o) {
        send_error(c, 1, 0, "invalid object");
        return;
    }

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
                { G_XDG_BASE,   "xdg_wm_base", 3 },
                { G_SEAT,       "wl_seat", 5 },
                { G_OUTPUT,     "wl_output", 4 },
                { G_DECO_MGR,   "zxdg_decoration_manager_v1", 1 },
                { G_SUBCOMP,    "wl_subcompositor", 1 },
                { G_DATA_MGR,   "wl_data_device_manager", 3 },
                { G_DATA_CTRL,  "ext_data_control_manager_v1", 1 },
                { G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1 },
                { G_VIEWPORTER, "wp_viewporter", 1 },
                { G_TEXT_INPUT, "zwp_text_input_manager_v3", 1 },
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
                obj_set(c, nid, OBJ_XDG_BASE, v > 3 ? 3 : v, NULL, 0);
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
                uint8_t ov = v > 4 ? 4 : v;
                if (obj_set(c, nid, OBJ_OUTPUT, ov, NULL, 0)) send_output_info(c, nid, ov);
            } else if (name == G_DECO_MGR) {
                obj_set(c, nid, OBJ_DECO_MGR, v, NULL, 0);
            } else if (name == G_SUBCOMP) {
                obj_set(c, nid, OBJ_SUBCOMP, v, NULL, 0);
            } else if (name == G_DATA_MGR) {
                obj_set(c, nid, OBJ_DATA_MGR, v, NULL, 0);
            } else if (name == G_DATA_CTRL) {
                obj_set(c, nid, OBJ_DATA_MGR, v > 1 ? 1 : v, NULL, 1);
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
            } else if (name == G_TEXT_INPUT) {
                obj_set(c, nid, OBJ_TEXT_INPUT_MGR, v, NULL, 0);
            }
        }
        break;

    case OBJ_COMPOSITOR:
        if (op == 0) { /* create_surface */
            uint32_t sid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_surf *s = calloc(1, sizeof(*s));
            if (!s) { send_error(c, 1, 2, "oom"); return; }
            s->id = sid; s->win_idx = -1; s->popup_idx = -1; s->scale = 1;
            if (!obj_set(c, sid, OBJ_SURFACE, o->ver, s, 0)) free(s);
        } else if (op == 1) { /* create_region */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_region *reg = calloc(1, sizeof(*reg));
            if (!reg) { send_error(c, 1, 2, "oom"); return; }
            reg->empty = 1;
            if (!obj_set(c, rid, OBJ_REGION, 1, reg, 0)) free(reg);
        }
        break;

    case OBJ_REGION: {
        struct wl_region *reg = (struct wl_region *)o->ptr;
        if (op == 0) {
            free(reg);
            obj_del(c, oid, 1);
        } else if (op == 1 && reg) { /* add(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok && w > 0 && h > 0) {
                if (reg->empty) { reg->x = x; reg->y = y; reg->w = w; reg->h = h; reg->empty = 0; }
                else {
                    int32_t x2 = reg->x + reg->w, y2 = reg->y + reg->h;
                    if (x < reg->x) reg->x = x;
                    if (y < reg->y) reg->y = y;
                    if (x + w > x2) x2 = x + w;
                    if (y + h > y2) y2 = y + h;
                    reg->w = x2 - reg->x; reg->h = y2 - reg->y;
                }
            }
        } else if (op == 2 && reg && !reg->empty) { /* subtract(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok && w > 0 && h > 0 &&
                x <= reg->x && y <= reg->y && x + w >= reg->x + reg->w && y + h >= reg->y + reg->h) {
                reg->empty = 1;
            }
        }
        break;
    }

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
                (uint64_t)st < (uint64_t)w * 4 || (uint64_t)off + (uint64_t)st * (uint64_t)h > (uint64_t)p->size) {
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
            if (s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
            if (s->sub) {
                struct wl_sub *sub = s->sub;
                struct wl_surf *ps = surf_get(c, sub->parent_id);
                if (ps) { slist_remove(&ps->p_stack, s->id); slist_remove(&ps->c_stack, s->id); }
                sub->surf_id = 0;
                sub->parent_id = 0;
                s->sub = NULL;
                wlgpu_win_destroy(&s->sub_layer);
                if (ps) {
                    struct surf_host h;
                    if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
                }
            }
            for (int i = 0; i < s->p_stack.n; i++) {
                if (s->p_stack.ids[i] == s->id) continue;
                struct wl_surf *cs = surf_get(c, s->p_stack.ids[i]);
                if (cs && cs->sub) { cs->sub->parent_id = 0; detach_sub_tree(c, cs, 0); wlgpu_win_detach(cs->sub_layer); }
            }
            for (int i = 0; i < s->c_stack.n; i++) {
                if (s->c_stack.ids[i] == s->id) continue;
                struct wl_surf *cs = surf_get(c, s->c_stack.ids[i]);
                if (cs && cs->sub) { cs->sub->parent_id = 0; detach_sub_tree(c, cs, 0); wlgpu_win_detach(cs->sub_layer); }
            }
            if (c->focused_ptr_surf == s->id) c->focused_ptr_surf = 0;
            free(s->p_stack.ids);
            free(s->c_stack.ids);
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
        } else if (op == 5) { /* set_input_region(region?) */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
            s->has_pending_input = 1;
            if (rid == 0) {
                s->p_input_empty = 0;
            } else {
                struct wl_obj *ro = obj_get(c, rid);
                s->p_input_empty = (ro && ro->type == OBJ_REGION && ro->ptr &&
                                    ((struct wl_region *)ro->ptr)->empty) ? 1 : 0;
            }
        } else if (op == 6) { /* commit */
            if (s->sub && sub_is_eff_sync(c, s)) {
                struct wl_sub *sub = s->sub;
                if (s->has_pending_src) {
                    sub->ch_sx = s->p_sx; sub->ch_sy = s->p_sy; sub->ch_sw = s->p_sw; sub->ch_sh = s->p_sh;
                    sub->has_cached_src = 1; s->has_pending_src = 0;
                }
                if (s->has_pending_dst) {
                    sub->ch_dw = s->p_dw; sub->ch_dh = s->p_dh;
                    sub->has_cached_dst = 1; s->has_pending_dst = 0;
                }
                if (s->has_pending_scale) {
                    sub->ch_scale = s->p_scale; sub->has_cached_scale = 1; s->has_pending_scale = 0;
                }
                if (s->has_pending_input) {
                    sub->ch_input_empty = s->p_input_empty; sub->has_cached_input = 1; s->has_pending_input = 0;
                }
                if (s->has_pending_buf) {
                    if (sub->has_cached_buf) {
                        release_buf_if_live(c, sub->cached_buf_id, sub->cached_buf);
                        buf_unref(sub->cached_buf);
                    }
                    sub->cached_buf = s->pending_buf;
                    sub->cached_buf_id = s->pending_buf_id;
                    sub->has_cached_buf = 1;
                    s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                }
                if (s->pending_frame_cb) {
                    if (sub->cached_frame_cb) send_callback_done(c, sub->cached_frame_cb, now_ms());
                    sub->cached_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                }
                sub->has_cached = 1;
                break;
            }

            if (s->has_pending_src) {
                s->c_sx = s->p_sx; s->c_sy = s->p_sy; s->c_sw = s->p_sw; s->c_sh = s->p_sh;
                s->has_pending_src = 0;
            }
            int dst_changed = 0;
            if (s->has_pending_dst) {
                s->c_dw = s->p_dw; s->c_dh = s->p_dh; s->has_pending_dst = 0; dst_changed = 1;
            }
            if (s->has_pending_scale) {
                s->scale = s->p_scale; s->has_pending_scale = 0; dst_changed = 1;
            }
            if (s->has_pending_input) {
                s->c_input_empty = s->p_input_empty; s->has_pending_input = 0;
            }
            int geom_changed = 0;
            if (s->has_pending_geom) {
                if (s->c_gx != s->p_gx || s->c_gy != s->p_gy) geom_changed = 1;
                s->c_gx = s->p_gx; s->c_gy = s->p_gy; s->c_gw = s->p_gw; s->c_gh = s->p_gh;
                s->has_pending_geom = 0;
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
                int presented = 0;
                if (s->has_pending_buf) {
                    int deferred = 0;
                    if (s->pending_buf) { s->c_bw = s->pending_buf->w; s->c_bh = s->pending_buf->h; }
                    if (s->pending_buf && w->nw) {
                        int had_gpu = (w->gpu != NULL);
                        int32_t dx = 0, dy = 0, dw = w->phys_w, dh = w->phys_h;
                        root_phys_rect(s, w->scale120, w->phys_w, w->phys_h, &dx, &dy, &dw, &dh);
                        ANativeWindow *nw = w->nw;
                        ANativeWindow_acquire(nw);
                        if (s->pending_buf->is_dmabuf) {
                            int done_fd = -1;
                            float hz = (float)g_disp_refresh_mhz / 1000.0f;
                            wlgpu_present_rect(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                               s->c_sx, s->c_sy, s->c_sw, s->c_sh,
                                               s->pending_buf->gpu, &done_fd);
                            if (done_fd >= 0) {
                                deferred = add_pending_rel(done_fd, cidx, s->pending_buf_id, s->pending_buf);
                            }
                        } else {
                            float hz = (float)g_disp_refresh_mhz / 1000.0f;
                            present_shm_layer(c, &w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                              s->pending_buf, s->c_sx, s->c_sy, s->c_sw, s->c_sh, 1);
                        }
                        ANativeWindow_release(nw);
                        if (!c->dead) {
                            presented = 1;
                            if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                s->stack_dirty = 1;
                            }
                        }
                    }
                    if (!deferred) release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL;
                    s->pending_buf_id = 0;
                    s->has_pending_buf = 0;
                }
                if (c->dead) break;
                commit_child_subsurfaces(c, cidx, s, 0);
                if (geom_changed || (!presented && dst_changed)) restack_and_sync_tree(c, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    if (w->nw) queue_cb(CB_VSYNC, w->win_id, NULL, NULL);
                }
            } else if (s->popup_idx >= 0) {
                struct wl_popup *p = &g_popups[s->popup_idx];
                if (!p->done_sent && !p->mapped) {
                    p->mapped = 1;
                    for (uint32_t i = 1; i < c->objs_hi; i++) {
                        if (c->objs[i].type == OBJ_OUTPUT) wl_send_raw(c, s->id, 0, &i, 4, -1);
                    }
                    send_frac_scale(c, s);
                    send_popup_configure(c, p);
                    int wid = g_wins[p->win_idx].in_use ? g_wins[p->win_idx].win_id : 0;
                    if (wid > 0) {
                        queue_cb_ints(CB_POPUP_OPEN, p->popup_id, wid,
                                      p->phys_x, p->phys_y, p->phys_w, p->phys_h);
                    }
                }
                int presented = 0;
                if (s->has_pending_buf) {
                    if (s->pending_buf && !p->done_sent) {
                        s->c_bw = s->pending_buf->w; s->c_bh = s->pending_buf->h;
                        if (p->nw) {
                            present_popup_buf(c, cidx, p, s->pending_buf, s->pending_buf_id,
                                              s->c_sx, s->c_sy, s->c_sw, s->c_sh);
                            presented = 1;
                        } else {
                            /* Hold initial popup frame until Android PopupWindow's SurfaceView attaches */
                            popup_release_held(c, p);
                            p->held_buf = s->pending_buf;
                            p->held_buf->refs++;
                            p->held_buf_id = s->pending_buf_id;
                            p->held_sx = s->c_sx; p->held_sy = s->c_sy;
                            p->held_sw = s->c_sw; p->held_sh = s->c_sh;
                            p->has_held = 1;
                        }
                    } else {
                        release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
                    }
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                }
                commit_child_subsurfaces(c, cidx, s, 0);
                if (geom_changed || (!presented && dst_changed)) restack_and_sync_tree(c, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    if (p->nw && g_wins[p->win_idx].in_use) {
                        queue_cb(CB_VSYNC, g_wins[p->win_idx].win_id, NULL, NULL);
                    }
                }
            } else if (s->sub) {
                /* Desynchronized subsurface: apply immediately */
                if (s->has_pending_buf) {
                    present_sub_buffer(c, cidx, s, s->pending_buf, s->pending_buf_id);
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                } else if (dst_changed) {
                    struct surf_host h;
                    if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
                }
                commit_child_subsurfaces(c, cidx, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    struct surf_host h;
                    if (find_surf_host(c, s, &h) && h.nw && h.win_id > 0) {
                        queue_cb(CB_VSYNC, h.win_id, NULL, NULL);
                    }
                }
            } else {
                /* Unassigned surface (e.g. cursor): release buffer & fire frame immediately */
                if (s->has_pending_buf) {
                    release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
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
            if (r.ok && sc > 0) { s->p_scale = sc; s->has_pending_scale = 1; }
        }
        break;
    }

    case OBJ_XDG_BASE:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_positioner */
            uint32_t pid = rd_u32(&r);
            if (!r.ok) return;
            struct xdg_pos *pos = calloc(1, sizeof(*pos));
            if (!pos) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, pid, OBJ_XDG_POS, o->ver, pos, 0)) free(pos);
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

    case OBJ_XDG_POS: {
        struct xdg_pos *pos = (struct xdg_pos *)o->ptr;
        if (op == 0) {
            free(pos);
            obj_del(c, oid, 1);
        } else if (pos) {
            if (op == 1) { /* set_size(w, h) */
                int32_t w = rd_i32(&r), h = rd_i32(&r);
                if (r.ok) {
                    if (w <= 0 || h <= 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->w = w; pos->h = h;
                }
            } else if (op == 2) { /* set_anchor_rect(x, y, w, h) */
                int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
                if (r.ok) {
                    if (w < 0 || h < 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->ax = x; pos->ay = y; pos->aw = w; pos->ah = h;
                }
            } else if (op == 3) {
                uint32_t a = rd_u32(&r); if (r.ok) pos->anchor = a;
            } else if (op == 4) {
                uint32_t g = rd_u32(&r); if (r.ok) pos->gravity = g;
            } else if (op == 5) {
                uint32_t ca = rd_u32(&r); if (r.ok) pos->constraint = ca;
            } else if (op == 6) {
                int32_t ox = rd_i32(&r), oy = rd_i32(&r);
                if (r.ok) { pos->ox = ox; pos->oy = oy; }
            } else if (op == 7) { /* set_reactive (v3) */
            } else if (op == 8) { /* set_parent_size (v3) */
                (void)rd_i32(&r); (void)rd_i32(&r);
            } else if (op == 9) { /* set_parent_configure (v3) */
                (void)rd_u32(&r);
            }
        }
        break;
    }

    case OBJ_XDG_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            if (s && s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
            if (s && s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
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
        } else if (op == 2) { /* get_popup(id, parent?, positioner) */
            uint32_t pid = rd_u32(&r), parent_xid = rd_u32(&r), pos_id = rd_u32(&r);
            if (!r.ok || !pid || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
            struct wl_obj *pxo = parent_xid ? obj_get(c, parent_xid) : NULL;
            struct wl_obj *pso = obj_get(c, pos_id);
            struct wl_surf *ps = (pxo && pxo->type == OBJ_XDG_SURFACE) ? (struct wl_surf *)pxo->ptr : NULL;
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            int wi = -1, ppi = -1;
            if (ps) {
                if (ps->win_idx >= 0 && g_wins[ps->win_idx].in_use) {
                    wi = ps->win_idx;
                } else if (ps->popup_idx >= 0 && g_popups[ps->popup_idx].in_use && !g_popups[ps->popup_idx].done_sent) {
                    ppi = ps->popup_idx;
                    wi = g_popups[ppi].win_idx;
                }
            }
            int pi = -1;
            if (wi >= 0 && pos && pos->w > 0 && pos->h > 0) {
                for (int i = 0; i < MAX_POPUPS; i++) if (!g_popups[i].in_use) { pi = i; break; }
            }
            if (pi < 0) {
                obj_set(c, pid, OBJ_XDG_POPUP, o->ver, NULL, MAX_POPUPS);
                wl_send_raw(c, pid, 1, NULL, 0, -1); /* xdg_popup.popup_done */
                break;
            }
            struct wl_popup *p = &g_popups[pi];
            memset(p, 0, sizeof(*p));
            p->in_use = 1;
            p->popup_id = g_next_popup_id++;
            p->client_idx = cidx;
            p->win_idx = wi;
            p->parent_popup_idx = ppi;
            p->surf_id = s->id;
            p->xdg_surf_id = oid;
            p->popup_obj_id = pid;
            p->order = g_popup_order++;
            place_popup(p, pos);
            s->popup_idx = pi;
            s->has_role = 1;
            obj_set(c, pid, OBJ_XDG_POPUP, o->ver, p, (uint32_t)pi);
        } else if (op == 3 && s) { /* set_window_geometry(x, y, w, h) */
            int32_t gx = rd_i32(&r), gy = rd_i32(&r), gw = rd_i32(&r), gh = rd_i32(&r);
            if (r.ok && gw > 0 && gh > 0) {
                s->p_gx = gx; s->p_gy = gy; s->p_gw = gw; s->p_gh = gh; s->has_pending_geom = 1;
            }
        }
        break;
    }

    case OBJ_XDG_POPUP: {
        uint32_t pi = o->aux;
        struct wl_popup *p = (pi < MAX_POPUPS && g_popups[pi].in_use &&
                              g_popups[pi].client_idx == cidx && g_popups[pi].popup_obj_id == oid)
                             ? &g_popups[pi] : NULL;
        if (op == 0) { /* destroy */
            if (p) destroy_popup(p, 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* grab(seat, serial) */
            (void)rd_u32(&r); (void)rd_u32(&r);
            if (r.ok && p && !p->done_sent) {
                if (g_wins[p->win_idx].in_use && g_wins[p->win_idx].focused) {
                    p->grabbed = 1;
                } else {
                    dismiss_popup_tree((int)pi);
                }
            }
        } else if (op == 2) { /* reposition(positioner, token) (v3) */
            uint32_t pos_id = rd_u32(&r), token = rd_u32(&r);
            struct wl_obj *pso = obj_get(c, pos_id);
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            if (!r.ok || !p || p->done_sent || !g_wins[p->win_idx].in_use) break;
            if (!pos || pos->w <= 0 || pos->h <= 0) {
                send_error(c, oid, 0, "invalid_positioner");
                return;
            }
            place_popup(p, pos);
            wl_send_raw(c, p->popup_obj_id, 2, &token, 4, -1); /* xdg_popup.repositioned */
            send_popup_configure(c, p);
            if (p->mapped) {
                queue_cb_ints(CB_POPUP_UPDATE, p->popup_id, 0, p->phys_x, p->phys_y, p->phys_w, p->phys_h);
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
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_subsurface(id, surface, parent) */
            uint32_t id = rd_u32(&r), sid = rd_u32(&r), pid = rd_u32(&r);
            if (!r.ok || !id) return;
            struct wl_surf *s = surf_get(c, sid);
            struct wl_surf *ps = surf_get(c, pid);
            if (!s || s->has_role || sid == pid) { send_error(c, oid, 0, "bad_surface"); return; }
            if (!ps) { send_error(c, oid, 1, "bad_parent"); return; }
            /* Reject cycles where parent is already a descendant of surface */
            struct wl_surf *anc = ps;
            for (int d = 0; d < MAX_SUB_DEPTH && anc && anc->sub; d++) {
                if (anc->sub->parent_id == sid) { send_error(c, oid, 0, "bad_surface"); return; }
                anc = surf_get(c, anc->sub->parent_id);
            }
            struct wl_sub *sub = calloc(1, sizeof(*sub));
            if (!sub) { send_error(c, 1, 2, "oom"); return; }
            sub->id = id; sub->surf_id = sid; sub->parent_id = pid; sub->sync = 1;
            if (ps->p_stack.n == 0) {
                if (!slist_insert(&ps->p_stack, 0, pid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            }
            if (!slist_insert(&ps->p_stack, ps->p_stack.n, sid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            ps->stack_dirty = 1;
            s->sub = sub;
            s->has_role = 1;
            if (!obj_set(c, id, OBJ_SUBSURFACE, 1, sub, sid)) {
                sub_detach_and_free(c, sub);
                return;
            }
            send_frac_scale(c, s);
        }
        break;
    case OBJ_SUBSURFACE: {
        struct wl_sub *sub = (struct wl_sub *)o->ptr;
        if (op == 0) { /* destroy */
            sub_detach_and_free(c, sub);
            obj_del(c, oid, 1);
        } else if (sub && sub->surf_id) {
            if (op == 1) { /* set_position(x, y) */
                int32_t x = rd_i32(&r), y = rd_i32(&r);
                if (r.ok) { sub->p_x = x; sub->p_y = y; sub->has_p_pos = 1; }
            } else if (op == 2 || op == 3) { /* place_above / place_below(sibling) */
                uint32_t sib = rd_u32(&r);
                if (!r.ok) return;
                struct wl_surf *ps = surf_get(c, sub->parent_id);
                if (!ps) break;
                int si = slist_find(&ps->p_stack, sib);
                int ci = slist_find(&ps->p_stack, sub->surf_id);
                if (si < 0 || ci < 0) { send_error(c, oid, 0, "bad_surface"); return; }
                if (sib != sub->surf_id) {
                    slist_remove(&ps->p_stack, sub->surf_id);
                    si = slist_find(&ps->p_stack, sib);
                    slist_insert(&ps->p_stack, op == 2 ? si + 1 : si, sub->surf_id);
                    ps->stack_dirty = 1;
                }
            } else if (op == 4) { /* set_sync */
                sub->sync = 1;
            } else if (op == 5) { /* set_desync */
                struct wl_surf *s = surf_get(c, sub->surf_id);
                int was = s ? sub_is_eff_sync(c, s) : 0;
                sub->sync = 0;
                if (s && was && !sub_is_eff_sync(c, s) && sub->has_cached) {
                    apply_sub_cached(c, cidx, s, 0);
                }
            }
        }
        break;
    }
    case OBJ_DATA_MGR:
        if (op == 0) { /* create_data_source(id) */
            uint32_t id = rd_u32(&r);
            if (!r.ok || !id) return;
            struct wl_data_src *ds = calloc(1, sizeof(*ds));
            if (!ds) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, id, OBJ_DATA_SRC, o->ver, ds, o->aux)) free(ds);
        } else if (op == 1) { /* get_data_device(id, seat) */
            uint32_t id = rd_u32(&r);
            (void)rd_u32(&r);
            if (r.ok && id && obj_set(c, id, OBJ_DATA_DEV, o->ver, NULL, o->aux)) {
                if (o->aux) send_selection_to_dev(c, id, 1);
                else if (c->focused_kb_surf) send_selection_to_client(c, 1);
            }
        } else if (op == 2 && o->aux) { /* ext_data_control_manager_v1.destroy */
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_DATA_DEV: {
        int is_dc = (o->aux != 0);
        if (!is_dc && op == 0) { /* start_drag(source?, origin, icon?, serial) - shortcut: cancel DnD immediately */
            uint32_t src_id = rd_u32(&r);
            (void)rd_u32(&r); (void)rd_u32(&r); (void)rd_u32(&r);
            if (r.ok && src_id) cancel_data_src(c, src_id);
        } else if ((!is_dc && op == 1) || (is_dc && op == 0)) { /* set_selection(source?[, serial]) */
            uint32_t src_id = rd_u32(&r);
            if (!is_dc) (void)rd_u32(&r);
            if (!r.ok) return;
            if (!is_dc && !c->focused_kb_surf) {
                if (src_id) cancel_data_src(c, src_id);
                break;
            }
            if (src_id == 0) {
                cancel_client_selection_source();
                clip_read_abort();
                free(g_host_clip); g_host_clip = NULL; g_host_clip_len = 0; g_host_clip_gen = 0;
                memset(&g_sel, 0, sizeof(g_sel));
                g_sel.gen = next_serial();
                broadcast_selection_to_focused();
                break;
            }
            struct wl_obj *so = obj_get(c, src_id);
            struct wl_data_src *ds = (so && so->type == OBJ_DATA_SRC && so->aux == o->aux)
                                     ? (struct wl_data_src *)so->ptr : NULL;
            if (!ds) break;
            if (g_sel.kind == 1 && !(g_sel.src_cidx == cidx && g_sel.src_id == src_id)) {
                cancel_client_selection_source();
            }
            clip_read_abort();
            g_sel.kind = 1;
            g_sel.gen = next_serial();
            g_sel.src_cidx = cidx;
            g_sel.src_id = src_id;
            g_sel.nmimes = ds->nmimes;
            for (int i = 0; i < ds->nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", ds->mimes[i]);
            g_sel.sync_started = 0;
            maybe_start_clip_sync();
            broadcast_selection_to_focused();
        } else if (is_dc && op == 2) { /* set_primary_selection(source?) - shortcut: primary selection unsupported */
            uint32_t src_id = rd_u32(&r);
            if (r.ok && src_id) cancel_data_src(c, src_id);
        } else if ((!is_dc && op == 2) || (is_dc && op == 1)) {
            obj_del(c, oid, 1); /* release / destroy */
        }
        break;
    }
    case OBJ_DATA_SRC: {
        struct wl_data_src *ds = (struct wl_data_src *)o->ptr;
        if (op == 0 && ds) { /* offer(mime_type) */
            const char *mime = rd_str(&r);
            if (r.ok && mime[0] && ds->nmimes < MAX_MIMES) {
                int dup = 0;
                for (int i = 0; i < ds->nmimes; i++) if (strcmp(ds->mimes[i], mime) == 0) { dup = 1; break; }
                if (!dup) {
                    snprintf(ds->mimes[ds->nmimes++], MAX_MIME_LEN, "%s", mime);
                    if (g_sel.kind == 1 && g_sel.src_cidx == cidx && g_sel.src_id == oid &&
                        g_sel.nmimes < MAX_MIMES) {
                        snprintf(g_sel.mimes[g_sel.nmimes++], MAX_MIME_LEN, "%s", mime);
                        maybe_start_clip_sync();
                    }
                }
            }
        } else if (op == 1) { /* destroy */
            on_data_source_gone(cidx, oid);
            free(ds);
            obj_del(c, oid, 1);
        }
        break;
    }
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
                s->has_pending_dst = 1;
                s->p_dw = s->p_dh = 0;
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
            if (dw == -1 && dh == -1) {
                s->has_pending_dst = 1; s->p_dw = s->p_dh = 0;
            } else if (dw > 0 && dh > 0) {
                s->has_pending_dst = 1; s->p_dw = dw; s->p_dh = dh;
            } else {
                send_error(c, oid, 0, "bad_value");
            }
        }
        break;
    }
    case OBJ_TEXT_INPUT_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_text_input(id, seat) */
            uint32_t tid = rd_u32(&r);
            (void)rd_u32(&r);
            if (!r.ok || !tid) return;
            struct wl_text_input *ti = calloc(1, sizeof(*ti));
            if (!ti) { send_error(c, 1, 2, "oom"); return; }
            ti->id = tid;
            if (!obj_set(c, tid, OBJ_TEXT_INPUT, o->ver, ti, 0)) { free(ti); return; }
            if (c->focused_kb_surf) {
                ti->focused_surf = c->focused_kb_surf;
                wl_send_raw(c, tid, 0, &c->focused_kb_surf, 4, -1); /* enter */
            }
        }
        break;
    case OBJ_TEXT_INPUT: {
        struct wl_text_input *ti = (struct wl_text_input *)o->ptr;
        if (op == 0) { /* destroy */
            if (ti) {
                if (ti->enabled && ti->focused_surf) {
                    int wi = find_win_idx_for_surf(c, ti->focused_surf);
                    if (wi >= 0 && g_wins[wi].in_use) {
                        queue_cb_ints(CB_IME_STATE, g_wins[wi].win_id, 0, 0, 0, 0, 0);
                    }
                }
                free(ti->p_surr);
                free(ti);
            }
            obj_del(c, oid, 1);
        } else if (!ti) {
            break;
        } else if (op == 1) { /* enable */
            ti->p_state = 1;
            ti->has_p_content = 1; ti->p_hint = 0; ti->p_purpose = 0;
            ti->has_p_surr = 0; free(ti->p_surr); ti->p_surr = NULL; ti->p_surr_len = 0;
            ti->p_cause = 0; ti->has_p_cur = 0;
        } else if (op == 2) { /* disable */
            ti->p_state = -1;
        } else if (op == 3) { /* set_surrounding_text(text, cursor, anchor) */
            const char *txt = rd_str(&r);
            int32_t cur = rd_i32(&r), anc = rd_i32(&r);
            if (!r.ok) return;
            size_t len = strlen(txt);
            if (len > 4000) len = utf8_clamp((const uint8_t *)txt, len, 4000);
            free(ti->p_surr);
            ti->p_surr = len > 0 ? malloc(len) : NULL;
            if (ti->p_surr && len > 0) memcpy(ti->p_surr, txt, len);
            ti->p_surr_len = ti->p_surr ? len : 0;
            ti->p_cursor = cur; ti->p_anchor = anc;
            ti->has_p_surr = 1;
        } else if (op == 4) { /* set_text_change_cause */
            uint32_t cause = rd_u32(&r);
            if (r.ok) ti->p_cause = cause;
        } else if (op == 5) { /* set_content_type(hint, purpose) */
            uint32_t hint = rd_u32(&r), purpose = rd_u32(&r);
            if (r.ok) { ti->p_hint = hint; ti->p_purpose = purpose; ti->has_p_content = 1; }
        } else if (op == 6) { /* set_cursor_rectangle(x, y, w, h) */
            int32_t cx = rd_i32(&r), cy = rd_i32(&r), cw = rd_i32(&r), ch = rd_i32(&r);
            if (r.ok && cw >= 0 && ch >= 0) {
                ti->p_cx = cx; ti->p_cy = cy; ti->p_cw = cw; ti->p_ch = ch; ti->has_p_cur = 1;
            }
        } else if (op == 7) { /* commit */
            /* serial counts every commit issued on this zwp_text_input_v3 object */
            ti->serial++;
            if (ti->focused_surf) {
                int was = ti->enabled;
                int re_en = 0;
                if (ti->p_state == 1) {
                    ti->enabled = 1; re_en = 1;
                    ti->hint = 0; ti->purpose = 0;
                } else if (ti->p_state == -1) {
                    ti->enabled = 0;
                }
                if (re_en || !ti->enabled) ti->has_cur = 0;
                if (ti->enabled && ti->has_p_content) {
                    ti->hint = ti->p_hint; ti->purpose = ti->p_purpose;
                }
                int wi = find_win_idx_for_surf(c, ti->focused_surf);
                int wid = (wi >= 0 && g_wins[wi].in_use) ? g_wins[wi].win_id : 0;
                if (wid > 0) {
                    if (re_en) {
                        queue_cb_ints(CB_IME_STATE, wid, was ? 2 : 1, (int32_t)ti->hint, (int32_t)ti->purpose, 0, 0);
                    } else if (was && !ti->enabled) {
                        queue_cb_ints(CB_IME_STATE, wid, 0, 0, 0, 0, 0);
                    }
                    if (ti->enabled && ti->has_p_surr) {
                        queue_cb_bytes(CB_IME_SURR, wid, ti->p_surr, ti->p_surr_len,
                                       ti->p_cursor, ti->p_anchor, (int32_t)ti->p_cause);
                    }
                    if (ti->enabled && ti->has_p_cur && (ti->p_cw > 0 || ti->p_ch > 0)) {
                        struct surf_host h;
                        if (find_surf_host(c, surf_get(c, ti->focused_surf), &h) && h.root && h.root->win_idx >= 0) {
                            int32_t px = log_to_phys(h.ox + ti->p_cx, h.s120);
                            int32_t py = log_to_phys(h.oy + ti->p_cy, h.s120);
                            int32_t pw = ti->p_cw > 0 ? log_to_phys(ti->p_cw, h.s120) : 0;
                            int32_t ph = ti->p_ch > 0 ? log_to_phys(ti->p_ch, h.s120) : 0;
                            if (!ti->has_cur || px != ti->cx || py != ti->cy || pw != ti->cw || ph != ti->ch) {
                                ti->cx = px; ti->cy = py; ti->cw = pw; ti->ch = ph; ti->has_cur = 1;
                                queue_cb_ints(CB_IME_CURSOR, wid, px, py, pw, ph, 0);
                            }
                        }
                    }
                }
            }
            ti->p_state = 0; ti->has_p_content = 0; ti->has_p_surr = 0; ti->p_cause = 0; ti->has_p_cur = 0;
            free(ti->p_surr); ti->p_surr = NULL; ti->p_surr_len = 0;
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
            else if (t == OBJ_REGION || t == OBJ_XDG_POS || t == OBJ_DATA_SRC) free(p);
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
    free(c->srv_objs);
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
            while (!done && cw->off < cw->len) {
                ssize_t n = write(cw->fd, cw->buf + cw->off, cw->len - cw->off);
                if (n > 0) { cw->off += (size_t)n; continue; }
                if (n < 0 && errno == EINTR) continue;
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                done = 1;
                break;
            }
            if (done || cw->off >= cw->len) {
                close(cw->fd);
                free(cw->buf);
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
Java_today_honkai_lgd_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint flags = (wlgpu_available() ? 1 : 0) | (wlgpu_has_ubwc() ? 2 : 0) | (wlgpu_has_sync_fd() ? 4 : 0);
    pthread_mutex_unlock(&g_lock);
    return flags;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_lgd_WaylandServer_nativeStart(JNIEnv *env, jclass cls, jstring jPath,
                                             jint w, jint h, jint mmW, jint mmH,
                                             jint scale, jint refreshMhz) {
    pthread_mutex_lock(&g_lock);
    if (g_running) { pthread_mutex_unlock(&g_lock); return JNI_TRUE; }

    if (!g_jvm) (*env)->GetJavaVM(env, &g_jvm);
    if (!g_cls) {
        g_cls = (*env)->NewGlobalRef(env, cls);
        g_mid_open         = (*env)->GetStaticMethodID(env, g_cls, "onWindowOpen",     "(ILjava/lang/String;Ljava/lang/String;)V");
        g_mid_close        = (*env)->GetStaticMethodID(env, g_cls, "onWindowClose",    "(I)V");
        g_mid_title        = (*env)->GetStaticMethodID(env, g_cls, "onWindowTitle",    "(ILjava/lang/String;)V");
        g_mid_vsync        = (*env)->GetStaticMethodID(env, g_cls, "onRequestVsync",   "(I)V");
        g_mid_popup_open   = (*env)->GetStaticMethodID(env, g_cls, "onPopupOpen",      "(IIIIII)V");
        g_mid_popup_close  = (*env)->GetStaticMethodID(env, g_cls, "onPopupClose",     "(I)V");
        g_mid_popup_update = (*env)->GetStaticMethodID(env, g_cls, "onPopupUpdate",    "(IIIII)V");
        g_mid_popup_raise  = (*env)->GetStaticMethodID(env, g_cls, "onPopupRaise",     "(I)V");
        g_mid_clip_set     = (*env)->GetStaticMethodID(env, g_cls, "onGuestClipboard", "([B)V");
        g_mid_ime_state    = (*env)->GetStaticMethodID(env, g_cls, "onImeState",       "(IIII)V");
        g_mid_ime_surr     = (*env)->GetStaticMethodID(env, g_cls, "onImeSurrounding", "(I[BIII)V");
        g_mid_ime_cursor   = (*env)->GetStaticMethodID(env, g_cls, "onImeCursor",      "(IIIII)V");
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
        int kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        if (kfd < 0) kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC);
        if (kfd >= 0) {
            size_t len = sizeof(MIN_XKB_KEYMAP);
            if (write(kfd, MIN_XKB_KEYMAP, len) == (ssize_t)len) {
                lseek(kfd, 0, SEEK_SET);
                (void)fcntl(kfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
                char pfd[32];
                snprintf(pfd, sizeof(pfd), "/proc/self/fd/%d", kfd);
                int ro = open(pfd, O_RDONLY | O_CLOEXEC);
                if (ro >= 0) { close(kfd); kfd = ro; }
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
Java_today_honkai_lgd_WaylandServer_nativeStop(JNIEnv *env, jclass cls) {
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
    for (int i = 0; i < MAX_POPUPS; i++) destroy_popup(&g_popups[i], 0);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    clip_read_abort();
    for (int i = 0; i < g_nclip_writes; i++) {
        close(g_clip_writes[i].fd);
        free(g_clip_writes[i].buf);
    }
    g_nclip_writes = 0;
    free(g_host_clip); g_host_clip = NULL; g_host_clip_len = 0; g_host_clip_gen = 0;
    memset(&g_sel, 0, sizeof(g_sel));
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
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    g_ncbs = 0;
    pthread_mutex_unlock(&g_lock);
    (void)env;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_lgd_WaylandServer_nativeAttachSurface(JNIEnv *env, jclass cls, jint winId,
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
    int wi = (int)(win - g_wins);
    int nw_changed = (win->nw != nw);
    if (nw_changed) {
        struct wl_client *oc = &g_clients[win->client_idx];
        if (oc->in_use) detach_sub_tree(oc, surf_get(oc, win->surf_id), 0);
        wlgpu_win_detach(win->gpu);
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
        struct wl_surf *root = surf_get(c, win->surf_id);
        if (scale_changed || !win->configured) {
            if (root) send_frac_scale(c, root);
        }
        send_win_configure(win);
        if (win->focused) focus_win_keyboard(win);
        if (nw && root) {
            flush_attached_subs(c, win->client_idx, root, 0);
            restack_and_sync_tree(c, root, scale_changed || !win->configured);
            if (root->committed_frame_cb) queue_cb(CB_VSYNC, win->win_id, NULL, NULL);
        }
        if (scale_changed) {
            for (int i = 0; i < MAX_POPUPS; i++) {
                struct wl_popup *p = &g_popups[i];
                if (!p->in_use || p->win_idx != wi || !p->mapped || p->done_sent) continue;
                p->phys_x = log_to_phys(p->abs_x, new_s120);
                p->phys_y = log_to_phys(p->abs_y, new_s120);
                p->phys_w = log_to_phys(p->log_w, new_s120); if (p->phys_w < 1) p->phys_w = 1;
                p->phys_h = log_to_phys(p->log_h, new_s120); if (p->phys_h < 1) p->phys_h = 1;
                queue_cb_ints(CB_POPUP_UPDATE, p->popup_id, 0, p->phys_x, p->phys_y, p->phys_w, p->phys_h);
                send_frac_scale(c, surf_get(c, p->surf_id));
            }
        }
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeDetachSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        /* Keep ungrabbed popups (e.g. xwayland-satellite dialogs): popup_done triggers XUnmapWindow,
         * which can leave a Qt modal dialog invisibly stuck in QDialog::exec() across backgrounding. */
        dismiss_win_grabbed_popups(wi, -1);
        if (c->in_use) detach_sub_tree(c, surf_get(c, win->surf_id), 0);
        wlgpu_win_detach(win->gpu);
        if (win->nw) {
            ANativeWindow_release(win->nw);
            win->nw = NULL;
        }
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_lgd_WaylandServer_nativeAttachPopupSurface(JNIEnv *env, jclass cls, jint popupId,
                                                          jobject jSurface, jint w, jint h) {
    (void)cls;
    ANativeWindow *nw = jSurface ? ANativeWindow_fromSurface(env, jSurface) : NULL;
    pthread_mutex_lock(&g_lock);
    struct wl_popup *p = find_popup(popupId);
    if (!p || p->done_sent) {
        pthread_mutex_unlock(&g_lock);
        if (nw) ANativeWindow_release(nw);
        return JNI_FALSE;
    }
    struct wl_client *c = &g_clients[p->client_idx];
    if (p->nw != nw) {
        if (c->in_use) detach_sub_tree(c, surf_get(c, p->surf_id), 0);
        wlgpu_win_detach(p->gpu);
    }
    if (p->nw) ANativeWindow_release(p->nw);
    p->nw = nw;
    if (w > 0) p->phys_w = w;
    if (h > 0) p->phys_h = h;
    if (nw && c->in_use && !c->dead) {
        int had_held = p->has_held;
        if (had_held) {
            struct shm_buf *hb = p->held_buf;
            uint32_t hbid = p->held_buf_id;
            int32_t sx = p->held_sx, sy = p->held_sy, sw = p->held_sw, sh = p->held_sh;
            p->held_buf = NULL; p->held_buf_id = 0; p->has_held = 0;
            present_popup_buf(c, p->client_idx, p, hb, hbid, sx, sy, sw, sh);
            buf_unref(hb);
        }
        struct wl_surf *root = surf_get(c, p->surf_id);
        if (root) {
            flush_attached_subs(c, p->client_idx, root, 0);
            restack_and_sync_tree(c, root, 0);
            /* API 26-28 lacks ASurfaceControl's cached last_slot; nudge a repaint on re-attach. */
            if (!had_held && !p->gpu && root->c_bw > 0) send_popup_configure(c, p);
            if (root->committed_frame_cb && g_wins[p->win_idx].in_use) {
                queue_cb(CB_VSYNC, g_wins[p->win_idx].win_id, NULL, NULL);
            }
        }
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeDetachPopupSurface(JNIEnv *env, jclass cls, jint popupId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_popup *p = find_popup(popupId);
    if (p) {
        struct wl_client *c = &g_clients[p->client_idx];
        if (c->in_use) detach_sub_tree(c, surf_get(c, p->surf_id), 0);
        wlgpu_win_detach(p->gpu);
        if (p->nw) { ANativeWindow_release(p->nw); p->nw = NULL; }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_lgd_WaylandServer_nativeDismissPopups(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    int dismissed = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        dismissed = dismiss_win_grabbed_popups((int)(win - g_wins), -1);
        if (dismissed > 0) flush_or_wake(&g_clients[win->client_idx]);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return dismissed > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeSetFocus(JNIEnv *env, jclass cls, jint winId, jboolean focused) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        int f = focused ? 1 : 0;
        if (win->focused != f) {
            win->focused = f;
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead) {
                if (f) {
                    focus_win_keyboard(win);
                } else {
                    dismiss_win_grabbed_popups(wi, -1);
                    if (c->focused_kb_surf == win->surf_id) {
                        send_keyboard_leave(c, win->surf_id);
                        c->focused_kb_surf = 0;
                    }
                }
                if (win->configured) send_win_configure(win);
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeRequestClose(JNIEnv *env, jclass cls, jint winId) {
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
Java_today_honkai_lgd_WaylandServer_nativeVsync(JNIEnv *env, jclass cls, jint winId, jint timeMs) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->nw) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            fire_tree_frames(c, surf_get(c, win->surf_id), (uint32_t)timeMs, 0);
            for (int i = 0; i < MAX_POPUPS; i++) {
                if (g_popups[i].in_use && g_popups[i].win_idx == wi && g_popups[i].nw && !g_popups[i].done_sent) {
                    fire_tree_frames(c, surf_get(c, g_popups[i].surf_id), (uint32_t)timeMs, 0);
                }
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

static void dispatch_pointer_locked(struct wl_win *win, int popupId, int kind,
                                    uint32_t timeMs, float x, float y, int arg) {
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    uint32_t root_sid = win->surf_id;
    int hit_pi = -1;
    float rx = x, ry = y;
    if (popupId > 0) {
        struct wl_popup *p = find_popup(popupId);
        if (!p || p->win_idx != wi || !p->mapped || p->done_sent) return;
        root_sid = p->surf_id;
        hit_pi = (int)(p - g_popups);
    } else if (kind == 0 || kind == 1 || kind == 2) {
        int pi = find_popup_at(wi, x, y);
        if (pi >= 0) {
            hit_pi = pi;
            root_sid = g_popups[pi].surf_id;
            rx = x - (float)g_popups[pi].phys_x;
            ry = y - (float)g_popups[pi].phys_y;
        }
    }
    if (kind == 4) {
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, root_sid)) {
            send_pointer_leave(c, c->focused_ptr_surf);
            c->focused_ptr_surf = 0;
        }
    } else if (kind == 3) {
        /* arg & 3: 0=wheel, 1=finger scroll, 2=finger stop (bits 2/3 = vertical/horizontal axes) */
        int mode = arg & 3;
        int32_t vx = (int32_t)(x * 256.0), vy = (int32_t)(y * 256.0);
        if (mode == 2 ? (arg & 12) == 0 : (vx == 0 && vy == 0)) return;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            if (mode == 1 && c->objs[i].ver >= 5) {
                uint32_t src = 1U; /* wl_pointer.axis_source.finger */
                wl_send_raw(c, i, 6, &src, 4, -1);
            }
            if (mode != 2) {
                if (vx != 0) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 0); mb_i32(&m, vx);
                    wl_send_raw(c, i, 4, m.b, m.n, -1);
                }
                if (vy != 0) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 1); mb_i32(&m, vy);
                    wl_send_raw(c, i, 4, m.b, m.n, -1);
                }
            } else if (c->objs[i].ver >= 5) {
                if (arg & 4) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 0);
                    wl_send_raw(c, i, 7, m.b, m.n, -1); /* wl_pointer.axis_stop */
                }
                if (arg & 8) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 1);
                    wl_send_raw(c, i, 7, m.b, m.n, -1);
                }
            }
        }
        send_pointer_frame(c);
    } else {
        if (kind == 1) {
            dismiss_win_grabbed_popups(wi, hit_pi);
            raise_popup_if_occluded(hit_pi);
        }
        float ox = 0.0f, oy = 0.0f;
        uint32_t target = hit_test_root(c, root_sid, win->scale120, rx, ry, &ox, &oy);
        int32_t fx = to_fixed(rx - ox, win->scale120), fy = to_fixed(ry - oy, win->scale120);
        ensure_pointer_enter(c, target, fx, fy);
        uint32_t ser = (kind == 1 || kind == 2) ? next_serial() : 0;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            if (kind == 0) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, timeMs); mb_i32(&m, fx); mb_i32(&m, fy);
                wl_send_raw(c, i, 2, m.b, m.n, -1);
            } else {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, ser); mb_u32(&m, timeMs);
                mb_u32(&m, (uint32_t)arg); mb_u32(&m, kind == 1 ? 1U : 0U);
                wl_send_raw(c, i, 3, m.b, m.n, -1);
            }
        }
        send_pointer_frame(c);
    }
    flush_or_wake(c);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativePointer(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                               jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)cls;
    /* kind: 0=motion, 1=down(arg=btn), 2=up(arg=btn), 3=axis(x=v,y=h), 4=leave */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            dispatch_pointer_locked(win, popupId, kind, (uint32_t)timeMs, x, y, arg);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_lgd_WaylandServer_nativeHasTouch(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_TOUCH) { has = JNI_TRUE; break; }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeTouch(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                             jint kind, jint timeMs, jint pid, jfloat x, jfloat y) {
    (void)cls;
    /* kind: 0=down, 1=motion, 2=up, 3=frame, 4=cancel */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            uint32_t target = win->surf_id;
            float lx_px = x, ly_px = y;
            if (kind == 0) {
                uint32_t root_sid = win->surf_id;
                int hit_pi = -1;
                float base_x = 0.0f, base_y = 0.0f;
                if (popupId > 0) {
                    struct wl_popup *p = find_popup(popupId);
                    if (!p || p->win_idx != wi || !p->mapped || p->done_sent) {
                        pthread_mutex_unlock(&g_lock);
                        return;
                    }
                    root_sid = p->surf_id;
                    hit_pi = (int)(p - g_popups);
                } else {
                    int pi = find_popup_at(wi, x, y);
                    if (pi >= 0) {
                        hit_pi = pi;
                        root_sid = g_popups[pi].surf_id;
                        base_x = (float)g_popups[pi].phys_x;
                        base_y = (float)g_popups[pi].phys_y;
                    }
                }
                dismiss_win_grabbed_popups(wi, hit_pi);
                raise_popup_if_occluded(hit_pi);
                float ox = 0.0f, oy = 0.0f;
                target = hit_test_root(c, root_sid, win->scale120, x - base_x, y - base_y, &ox, &oy);
                lx_px = x - base_x - ox;
                ly_px = y - base_y - oy;
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (!win->touches[i].active || win->touches[i].pid == pid) {
                        win->touches[i] = (struct touch_pt){
                            .active = 1, .pid = pid, .surf_id = target,
                            .ox = base_x + ox, .oy = base_y + oy, .popup_id = popupId,
                        };
                        break;
                    }
                }
            } else if (kind == 1) {
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                        lx_px = x - win->touches[i].ox;
                        ly_px = y - win->touches[i].oy;
                        break;
                    }
                }
            } else if (kind == 2) {
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                        win->touches[i].active = 0;
                    }
                }
            } else if (kind == 4) {
                memset(win->touches, 0, sizeof(win->touches));
            }
            uint32_t ser = (kind == 0 || kind == 2) ? next_serial() : 0;
            int32_t fx = to_fixed(lx_px, win->scale120), fy = to_fixed(ly_px, win->scale120);
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TOUCH) continue;
                struct msg_buf m = {.n = 0};
                if (kind == 0) {
                    mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs); mb_u32(&m, target);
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
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeKey(JNIEnv *env, jclass cls, jint winId,
                                           jint timeMs, jint evdevKey, jint state,
                                           jint modsDepressed, jint modsLocked) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            focus_win_keyboard(win);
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
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeSetHostClipboard(JNIEnv *env, jclass cls, jbyteArray jUtf8) {
    (void)cls;
    uint8_t *cp = NULL;
    size_t len = 0;
    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            len = (size_t)n > MAX_CLIP_BYTES ? MAX_CLIP_BYTES : (size_t)n;
            cp = malloc(len);
            if (!cp) return;
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cp);
        }
    }
    pthread_mutex_lock(&g_lock);
    if (!g_running) { pthread_mutex_unlock(&g_lock); free(cp); return; }
    cancel_client_selection_source();
    clip_read_abort();
    free(g_host_clip);
    g_host_clip = cp;
    g_host_clip_len = len;
    g_sel.gen = next_serial();
    g_host_clip_gen = g_sel.gen;
    if (len > 0) {
        g_sel.kind = 2;
        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
        for (int i = 0; i < g_sel.nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[i]);
    } else {
        g_sel.kind = 0;
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_WaylandServer_nativeImeUpdate(JNIEnv *env, jclass cls, jint winId,
                                                 jint delBefore, jint delAfter,
                                                 jbyteArray jCommit, jbyteArray jPreedit,
                                                 jint preeditCursor) {
    (void)cls;
    jbyte *cbuf = NULL, *pbuf = NULL;
    size_t clen = 0, plen = 0;
    if (jCommit) {
        jsize n = (*env)->GetArrayLength(env, jCommit);
        if (n > 0) { cbuf = (*env)->GetByteArrayElements(env, jCommit, NULL); clen = cbuf ? (size_t)n : 0; }
    }
    if (jPreedit) {
        jsize n = (*env)->GetArrayLength(env, jPreedit);
        if (n > 0) { pbuf = (*env)->GetByteArrayElements(env, jPreedit, NULL); plen = pbuf ? (size_t)n : 0; }
    }

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
                struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
                if (ti->focused_surf != win->surf_id || !ti->enabled) continue;
                if (delBefore > 0 || delAfter > 0) {
                    struct msg_buf dm = {.n = 0};
                    mb_u32(&dm, delBefore > 0 ? (uint32_t)delBefore : 0U);
                    mb_u32(&dm, delAfter > 0 ? (uint32_t)delAfter : 0U);
                    wl_send_raw(c, i, 4, dm.b, dm.n, -1); /* delete_surrounding_text */
                }
                if (clen > 0) {
                    size_t off = 0;
                    while (off < clen) {
                        size_t chunk = utf8_clamp((const uint8_t *)cbuf + off, clen - off, 4000);
                        send_ti_str(c, i, 3, (const uint8_t *)cbuf + off, chunk, 0, 0, 0); /* commit_string */
                        off += chunk;
                        if (off < clen) wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                    }
                }
                if (plen > 0) {
                    size_t pl = utf8_clamp((const uint8_t *)pbuf, plen, 4000);
                    int32_t cur = preeditCursor;
                    if (cur < 0) cur = 0;
                    if ((size_t)cur > pl) cur = (int32_t)pl;
                    cur = (int32_t)utf8_clamp((const uint8_t *)pbuf, pl, (size_t)cur);
                    send_ti_str(c, i, 2, (const uint8_t *)pbuf, pl, 1, cur, cur); /* preedit_string */
                }
                wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                break;
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);

    if (cbuf) (*env)->ReleaseByteArrayElements(env, jCommit, cbuf, JNI_ABORT);
    if (pbuf) (*env)->ReleaseByteArrayElements(env, jPreedit, pbuf, JNI_ABORT);
}
