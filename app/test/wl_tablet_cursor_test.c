/*
 * Comprehensive host unit test for Oronix Graphics Tablet Mode cursor support:
 *   - zwp_tablet_tool_v2.set_cursor protocol validation, role checks, SHM/dmabuf/VSync
 *   - Built-in procedural pen reticle rasterization (4x4 SSAA premultiplied RGBA8888)
 *   - nativeSetTabletCursorMode (AUTO vs FORCE_RETICLE, persistence, focus/lock interaction)
 *   - Dual-source (wl_pointer vs zwp_tablet_tool_v2) handoff & pen <-> eraser switching
 *   - Zero-overhead invariant when g_cursor.enabled == 0 (or targeting another window)
 *   - Lifecycle safety (surface/tool/window/client destroy, multi-client server-id isolation,
 *     zero GPU handle leaks, nativeGetSoftCursorPos tracking)
 */
#include "wlbridge_priv.h"
#include <assert.h>
#include <math.h>

/* --- Instrumented wlgpu stubs (assert g_lock unlocked & capture exact call parameters) --- */

struct wlgpu_buf {
    int magic;
    int fd;
    uint32_t w, h;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    uint32_t detach_gen;
    int destroyed;
    int attached;
};

static void assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

static int g_stub_available = 1;
static int g_stub_present_rect_done_fd = -1;

static int g_live_gws = 0;
static int g_live_gbufs = 0;

static int g_cnt_present_rgba = 0;
static int g_cnt_cursor_move = 0;
static int g_cnt_present_shm = 0;
static int g_cnt_present_rect = 0;
static int g_cnt_set_rect = 0;
static int g_cnt_detach = 0;
static int g_cnt_destroy = 0;

struct call_rec {
    struct wlgpu_win *gw;
    ANativeWindow *nw;
    int32_t dx, dy, dw, dh, z;
    int visible;
    uint32_t w_px, h_px;
    uint32_t first_px;
    uint32_t corner_px;
    uint32_t center_px;
    uint32_t non_zero_px;
    int premul_ok;
};

static struct call_rec g_last_rgba;
static struct call_rec g_last_move;
static struct call_rec g_last_shm;
static struct call_rec g_last_rect;
static struct call_rec g_last_set_rect;

int wlgpu_init(const char *p) { (void)p; return 1; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return g_stub_available; }
int wlgpu_has_ubwc(void) { return 0; }
int wlgpu_has_sync_fd(void) { return g_stub_available ? 1 : 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { (void)cb; }
void wlgpu_wait_idle(void) { assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)o; (void)s; (void)f; (void)m;
    assert_glock_unlocked("wlgpu_import_dmabuf");
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = 0x54414242;
    b->fd = fd;
    b->w = w;
    b->h = h;
    __atomic_fetch_add(&g_live_gbufs, 1, __ATOMIC_RELAXED);
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == 0x54414242);
    b->magic = 0;
    if (b->fd >= 0) close(b->fd);
    free(b);
    __atomic_fetch_sub(&g_live_gbufs, 1, __ATOMIC_RELAXED);
}

struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (*winp) return *winp;
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    assert(gw != NULL);
    gw->refs = 1;
    pthread_mutex_init(&gw->op_lock, NULL);
    __atomic_fetch_add(&g_live_gws, 1, __ATOMIC_RELAXED);
    *winp = gw;
    return gw;
}

void wlgpu_win_ref(struct wlgpu_win *gw) {
    if (gw) __atomic_fetch_add(&gw->refs, 1, __ATOMIC_RELAXED);
}

void wlgpu_win_unref(struct wlgpu_win *gw) {
    if (!gw) return;
    if (__atomic_sub_fetch(&gw->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        pthread_mutex_destroy(&gw->op_lock);
        free(gw);
        __atomic_fetch_sub(&g_live_gws, 1, __ATOMIC_RELAXED);
    }
}

uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *gw) {
    return gw ? __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL) : 0U;
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}
void wlgpu_win_set_tx_wake(struct wlgpu_win *w, int e, int wk) { (void)w; (void)e; (void)wk; }
uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *w, uint64_t *u) { (void)w; if (u) *u = 0; return 0; }

static int stub_win_lock_op(struct wlgpu_win *gw, uint32_t expected_gen) {
    assert_glock_unlocked("stub_win_lock_op");
    if (!gw) return 0;
    pthread_mutex_lock(&gw->op_lock);
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    return 1;
}

static void stub_win_unlock_op(struct wlgpu_win *gw) {
    if (gw) pthread_mutex_unlock(&gw->op_lock);
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)hz; (void)sx; (void)sy; (void)sw; (void)sh; (void)b;
    assert_glock_unlocked("wlgpu_present_rect");
    if (out_done_fd) *out_done_fd = -1;
    if (!stub_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_rect++;
    g_last_rect = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1
    };
    if (out_done_fd && g_stub_present_rect_done_fd >= 0) {
        *out_done_fd = g_stub_present_rect_done_fd;
        g_stub_present_rect_done_fd = -1;
    }
    gw->attached = 1;
    stub_win_unlock_op(gw);
    return 1;
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *out_done_fd) {
    (void)mb;
    return wlgpu_present_rect(gw, expected_gen, nw, dx, dy, dw, dh, z, hz, sx, sy, sw, sh, b, out_done_fd);
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)hz; (void)opaque; (void)src_base; (void)src_stride;
    (void)sx; (void)sy; (void)sw; (void)sh;
    assert_glock_unlocked("wlgpu_present_shm");
    if (!stub_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_shm++;
    g_last_shm = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .w_px = bw, .h_px = bh
    };
    gw->attached = 1;
    stub_win_unlock_op(gw);
    return 1;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    assert_glock_unlocked("wlgpu_present_rgba");
    if (!stub_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_rgba++;
    int premul_ok = 1;
    uint32_t nz = 0;
    for (uint32_t i = 0; i < w_px * h_px; i++) {
        uint32_t p = rgba[i];
        uint32_t r = p & 0xFFU, g = (p >> 8) & 0xFFU, b = (p >> 16) & 0xFFU, a = (p >> 24) & 0xFFU;
        if (r > a || g > a || b > a) premul_ok = 0;
        if (a > 0) nz++;
    }
    g_last_rgba = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .w_px = w_px, .h_px = h_px,
        .first_px = (w_px && h_px) ? rgba[0] : 0,
        .corner_px = (w_px && h_px) ? rgba[w_px - 1] : 0,
        .center_px = (w_px && h_px) ? rgba[(size_t)(h_px / 2) * (size_t)w_px + (size_t)(w_px / 2)] : 0,
        .non_zero_px = nz,
        .premul_ok = premul_ok,
    };
    gw->attached = 1;
    stub_win_unlock_op(gw);
    return 1;
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, int visible) {
    assert_glock_unlocked("wlgpu_cursor_move");
    if (!stub_win_lock_op(gw, expected_gen)) return;
    g_cnt_cursor_move++;
    g_last_move = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    stub_win_unlock_op(gw);
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    assert_glock_unlocked("wlgpu_win_set_rect");
    if (!stub_win_lock_op(gw, expected_gen)) return;
    g_cnt_set_rect++;
    g_last_set_rect = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    stub_win_unlock_op(gw);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
    gw->attached = 0;
    g_cnt_detach++;
    pthread_mutex_unlock(&gw->op_lock);
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    assert_glock_unlocked("wlgpu_win_destroy");
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    gw->attached = 0;
    g_cnt_destroy++;
    pthread_mutex_unlock(&gw->op_lock);
    wlgpu_win_unref(gw);
}

/* --- JNI exports under test --- */
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint, jint, jint, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetFocus(JNIEnv *, jclass, jint, jboolean);
extern void Java_today_honkai_oronix_WaylandServer_nativeVsync(JNIEnv *, jclass, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointer(
    JNIEnv *, jclass, jint, jint, jint, jint, jfloat, jfloat, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeKey(
    JNIEnv *, jclass, jint, jint, jint, jint, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(JNIEnv *, jclass, jint, jboolean);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(
    JNIEnv *, jclass, jint, jint, jfloat, jfloat);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(
    JNIEnv *, jclass, jint, jint, jfloat, jfloat, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(
    JNIEnv *, jclass, jint, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
    JNIEnv *, jclass, jint, jint, jint, jint, jint, jfloat, jfloat, jfloat, jfloat);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
    JNIEnv *, jclass, jint, jfloatArray);
extern void Java_today_honkai_oronix_WaylandServer_nativeTablet(
    JNIEnv *, jclass, jint, jint, jint, jint, jint,
    jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jint);

/* --- Mock JNI environment --- */

struct mock_farr {
    jsize len;
    jfloat data[4];
};

static int g_cb_vsync_cnt = 0;
static int g_cb_vsync_last_wid = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID mid, ...) {
    (void)e; (void)c;
    va_list ap;
    va_start(ap, mid);
    if (mid == g_mid_vsync) {
        g_cb_vsync_last_wid = va_arg(ap, int);
        g_cb_vsync_cnt++;
    }
    va_end(ap);
}
static jstring mock_new_str(JNIEnv *e, const char *s) { (void)e; (void)s; return (jstring)1; }
static void mock_del_ref(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jboolean mock_exc_check(JNIEnv *e) { (void)e; return JNI_FALSE; }
static jsize mock_arr_len(JNIEnv *e, jarray a) {
    (void)e;
    return a ? ((struct mock_farr *)a)->len : 0;
}
static void mock_set_farr(JNIEnv *e, jfloatArray a, jsize start, jsize len, const jfloat *buf) {
    (void)e;
    struct mock_farr *fa = (struct mock_farr *)a;
    assert(fa && start >= 0 && start + len <= fa->len);
    memcpy(fa->data + start, buf, (size_t)len * sizeof(jfloat));
}

static const struct JNINativeInterface_ g_mock_jni_vtable = {
    .CallStaticVoidMethod = mock_call_static_void,
    .NewStringUTF = mock_new_str,
    .DeleteLocalRef = mock_del_ref,
    .GetArrayLength = mock_arr_len,
    .SetFloatArrayRegion = mock_set_farr,
    .ExceptionCheck = mock_exc_check,
};
static JNIEnv g_mock_env = &g_mock_jni_vtable;

/* --- Wire capture & client protocol helpers --- */

struct ev_msg {
    uint32_t obj;
    uint16_t op;
    uint32_t args[16];
    size_t plen;
};

static struct ev_msg g_evs[512];
static int g_nevs = 0;

static void clear_evs(void) { g_nevs = 0; }

static void drain_client_out(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_flush(&g_clients[cidx]);
    pthread_mutex_unlock(&g_lock);
    uint8_t buf[65536];
    ssize_t n = recv(peer_fd, buf, sizeof(buf), MSG_DONTWAIT);
    if (n <= 0) return;
    size_t off = 0;
    while (off + 8 <= (size_t)n) {
        uint32_t hdr[2];
        memcpy(hdr, buf + off, 8);
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xffffU);
        assert(sz >= 8 && off + sz <= (size_t)n);
        if (g_nevs < 512) {
            struct ev_msg *e = &g_evs[g_nevs++];
            memset(e, 0, sizeof(*e));
            e->obj = hdr[0];
            e->op = op;
            e->plen = sz - 8;
            size_t nw = e->plen / 4;
            if (nw > 16) nw = 16;
            for (size_t i = 0; i < nw; i++) memcpy(&e->args[i], buf + off + 8 + i * 4, 4);
        }
        off += sz;
    }
}

static int find_ev(uint32_t obj, uint16_t op) {
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) return i;
    }
    return -1;
}

static int count_ev(uint32_t obj, uint16_t op) {
    int n = 0;
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) n++;
    }
    return n;
}

static void run_pending(void) {
    pthread_mutex_lock(&g_lock);
    drain_pending_surface_ops();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_mock_env);
}

static void send_req(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    pthread_mutex_lock(&g_lock);
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
}

static void send_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); send_req(cidx, oid, op, &m);
}
static void send_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); send_req(cidx, oid, op, &m);
}
static void send_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t c) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, c); send_req(cidx, oid, op, &m);
}

static void reset_server_state(void) {
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) client_destroy(i);
    for (int i = 0; i < MAX_POPUPS; i++) destroy_popup(&g_popups[i], 0);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    cursor_reset_on_stop();
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    g_ncbs = 0;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 120;
    g_next_win_id = 1; g_next_popup_id = 1; g_popup_order = 1;
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();

    g_stub_available = 1;
    g_stub_present_rect_done_fd = -1;
    g_cnt_present_rgba = g_cnt_cursor_move = g_cnt_present_shm = 0;
    g_cnt_present_rect = g_cnt_set_rect = g_cnt_detach = g_cnt_destroy = 0;
    g_cb_vsync_cnt = 0;
    g_cb_vsync_last_wid = 0;
    memset(&g_last_rgba, 0, sizeof(g_last_rgba));
    memset(&g_last_move, 0, sizeof(g_last_move));
    memset(&g_last_shm, 0, sizeof(g_last_shm));
    memset(&g_last_rect, 0, sizeof(g_last_rect));
    memset(&g_last_set_rect, 0, sizeof(g_last_set_rect));
    clear_evs();
}

struct test_client {
    int cidx;
    int peer_fd;
    int win_id;
    int win_idx;
    uint32_t pen_id;
    uint32_t eraser_id;
};

/* Standard client fixture IDs:
 *  2=registry, 3=compositor(v6), 4=shm, 5=xdg_base(v3), 6=subcomp, 7=seat(v5),
 *  8=pointer(v5), 9=output(v4), 10=frac_mgr, 11=viewporter, 14=constr_mgr,
 *  15=tablet_mgr(v1), 16=tablet_seat, 18=dmabuf(v3),
 *  20=win_surf, 21=win_xdg, 22=win_top, 23=win_frac
 */
static struct test_client setup_tablet_client(int cidx) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sv) == 0);
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    memset(c, 0, sizeof(*c));
    c->in_use = 1;
    c->fd = sv[0];
    c->next_srv_id = WL_SERVER_ID_START;
    obj_set(c, 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    struct { uint32_t g; const char *n; uint32_t v; uint32_t id; } binds[] = {
        { G_COMPOSITOR, "wl_compositor",                  6, 3 },
        { G_SHM,        "wl_shm",                         1, 4 },
        { G_XDG_BASE,   "xdg_wm_base",                    3, 5 },
        { G_SUBCOMP,    "wl_subcompositor",               1, 6 },
        { G_SEAT,       "wl_seat",                        5, 7 },
        { G_OUTPUT,     "wl_output",                      4, 9 },
        { G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 10 },
        { G_VIEWPORTER, "wp_viewporter",                  1, 11 },
        { G_PTR_CONSTR, "zwp_pointer_constraints_v1",     1, 14 },
        { G_TABLET_MGR, "zwp_tablet_manager_v2",          1, 15 },
    };
    for (size_t i = 0; i < sizeof(binds) / sizeof(binds[0]); i++) {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, binds[i].g); mb_str(&m, binds[i].n); mb_u32(&m, binds[i].v); mb_u32(&m, binds[i].id);
        send_req(cidx, 2, 0, &m);
    }
    if (g_stub_available) {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, G_DMABUF); mb_str(&m, "zwp_linux_dmabuf_v1"); mb_u32(&m, 3); mb_u32(&m, 18);
        send_req(cidx, 2, 0, &m);
    }
    send_u32_1(cidx, 7, 0, 8);          /* seat.get_pointer(8) */
    send_u32_2(cidx, 15, 0, 16, 7);     /* tablet_mgr.get_tablet_seat(16, seat=7) */

    /* Create and map toplevel window (surf=20, xdg=21, top=22, frac=23) */
    send_u32_1(cidx, 3, 0, 20);
    send_u32_2(cidx, 5, 2, 21, 20);
    send_u32_1(cidx, 21, 1, 22);
    send_u32_2(cidx, 10, 1, 23, 20);
    send_req(cidx, 20, 6, NULL);

    uint32_t pen_id = 0, eraser_id = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_surf *ws = surf_get(&g_clients[cidx], 20);
    assert(ws && ws->win_idx >= 0);
    int wi = ws->win_idx;
    int wid = g_wins[wi].win_id;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &g_clients[cidx].srv_objs[i];
        if (so->id && so->type == OBJ_TABLET_TOOL && so->tool) {
            if (so->tool->tool_kind == 0) pen_id = so->id;
            else if (so->tool->tool_kind == 1) eraser_id = so->id;
        }
    }
    pthread_mutex_unlock(&g_lock);
    assert(pen_id >= WL_SERVER_ID_START && eraser_id >= WL_SERVER_ID_START);

    drain_cbs(&g_mock_env);
    drain_client_out(cidx, sv[1]);
    clear_evs();
    return (struct test_client){
        .cidx = cidx, .peer_fd = sv[1], .win_id = wid, .win_idx = wi,
        .pen_id = pen_id, .eraser_id = eraser_id,
    };
}

static uint32_t create_shm_buf(int cidx, uint32_t pool_id, uint32_t buf_id,
                               uint32_t w, uint32_t h, uint32_t fmt, uint32_t fill_bgra) {
    size_t sz = (size_t)w * (size_t)h * 4U;
    int fd = (int)syscall(__NR_memfd_create, "wl-tab-shm", MFD_CLOEXEC);
    assert(fd >= 0);
    assert(ftruncate(fd, (off_t)sz) == 0);
    uint32_t *px = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(px != MAP_FAILED);
    for (size_t i = 0; i < (size_t)w * (size_t)h; i++) px[i] = fill_bgra;
    munmap(px, sz);

    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    pthread_mutex_unlock(&g_lock);

    struct msg_buf pm = {.n = 0};
    mb_u32(&pm, pool_id); mb_i32(&pm, (int32_t)sz);
    send_req(cidx, 4, 0, &pm); /* wl_shm.create_pool */

    struct msg_buf bm = {.n = 0};
    mb_u32(&bm, buf_id); mb_i32(&bm, 0); mb_i32(&bm, (int32_t)w); mb_i32(&bm, (int32_t)h);
    mb_i32(&bm, (int32_t)(w * 4U)); mb_u32(&bm, fmt);
    send_req(cidx, pool_id, 0, &bm); /* wl_shm_pool.create_buffer */
    return buf_id;
}

static void create_dmabuf_buf(int cidx, uint32_t params_id, uint32_t buf_id, uint32_t w, uint32_t h) {
    send_u32_1(cidx, 18, 1, params_id); /* dmabuf.create_params */
    int fd = (int)syscall(__NR_memfd_create, "wl-tab-dma", MFD_CLOEXEC);
    assert(fd >= 0);
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    pthread_mutex_unlock(&g_lock);

    struct msg_buf am = {.n = 0};
    mb_u32(&am, 0); mb_u32(&am, 0); mb_u32(&am, w * 4U); mb_u32(&am, 0); mb_u32(&am, 0);
    send_req(cidx, params_id, 1, &am); /* params.add */

    struct msg_buf cm = {.n = 0};
    mb_u32(&cm, buf_id); mb_i32(&cm, (int32_t)w); mb_i32(&cm, (int32_t)h);
    mb_u32(&cm, 0x34325241U); mb_u32(&cm, 0);
    send_req(cidx, params_id, 3, &cm); /* params.create_immed */
}

static void send_set_cursor(int cidx, uint32_t obj_id, uint32_t serial, uint32_t surf_id,
                            int32_t hx, int32_t hy) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, serial); mb_u32(&m, surf_id); mb_i32(&m, hx); mb_i32(&m, hy);
    send_req(cidx, obj_id, 0, &m);
}

static void send_attach_commit(int cidx, uint32_t surf_id, uint32_t buf_id, int32_t ax, int32_t ay) {
    struct msg_buf am = {.n = 0};
    mb_u32(&am, buf_id); mb_i32(&am, ax); mb_i32(&am, ay);
    send_req(cidx, surf_id, 1, &am);
    send_req(cidx, surf_id, 6, NULL);
}

static void create_popup(int cidx, uint32_t parent_xdg, uint32_t surf_id, uint32_t xdg_id,
                         uint32_t pos_id, uint32_t pop_id,
                         int32_t ax, int32_t ay, int32_t w, int32_t h) {
    send_u32_1(cidx, 3, 0, surf_id);
    send_u32_2(cidx, 5, 2, xdg_id, surf_id);
    send_u32_1(cidx, 5, 1, pos_id);
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, w); mb_i32(&pm, h);
        send_req(cidx, pos_id, 1, &pm);
    }
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, ax); mb_i32(&pm, ay); mb_i32(&pm, 1); mb_i32(&pm, 1);
        send_req(cidx, pos_id, 2, &pm);
    }
    send_u32_1(cidx, pos_id, 3, 5);
    send_u32_1(cidx, pos_id, 4, 8);
    send_u32_3(cidx, xdg_id, 2, pop_id, parent_xdg, pos_id);
    send_req(cidx, surf_id, 6, NULL);
}

static struct wl_tablet_tool *get_tool(int cidx, uint32_t tid) {
    struct srv_obj *so = srv_obj_get(&g_clients[cidx], tid);
    return (so && so->type == OBJ_TABLET_TOOL) ? so->tool : NULL;
}

/* ============================================================================
 * Suite 1: zwp_tablet_tool_v2.set_cursor protocol, SHM/dmabuf, fast move & VSync
 * ============================================================================ */
static void test_suite1_tablet_set_cursor_protocol(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 900, 600, 900, 600, 180, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();

    /* 1a. Stale serial before proximity_in -> silent ignore, surface keeps has_role == 0 */
    send_u32_1(0, 3, 0, 100);
    send_u32_2(0, 10, 1, 101, 100); /* wp_fractional_scale for cursor surf 100 */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    send_set_cursor(0, tc.pen_id, 9999, 100, 2, 2);
    drain_client_out(0, tc.peer_fd);
    assert(!g_clients[0].dead && find_ev(1, 0) < 0);
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s100 = surf_get(&g_clients[0], 100);
    assert(s100 && !s100->is_cursor && !s100->has_role);
    pthread_mutex_unlock(&g_lock);

    /* 1b. Hover emits proximity_in with real serial stored in t->prox_in_serial */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 300.0f, 200.0f, 0.0f, 0.4f, 5.0f, -5.0f, 0);
    drain_client_out(0, tc.peer_fd);
    int pi = find_ev(tc.pen_id, 6); /* zwp_tablet_tool_v2.proximity_in */
    assert(pi >= 0);
    uint32_t prox_ser = g_evs[pi].args[0];
    assert(prox_ser != 0);
    pthread_mutex_lock(&g_lock);
    struct wl_tablet_tool *pen = get_tool(0, tc.pen_id);
    assert(pen && pen->prox_in_serial == prox_ser && pen->cursor_mode == WL_CURSOR_UNSET);
    pthread_mutex_unlock(&g_lock);

    /* Wrong serial while in proximity -> silent ignore */
    clear_evs();
    send_set_cursor(0, tc.pen_id, prox_ser + 77, 100, 3, 3);
    drain_client_out(0, tc.peer_fd);
    assert(!g_clients[0].dead && find_ev(1, 0) < 0);
    pthread_mutex_lock(&g_lock);
    assert(pen->cursor_mode == WL_CURSOR_UNSET && pen->cursor_surf_id == 0);
    pthread_mutex_unlock(&g_lock);

    /* 1c. set_cursor(prox_ser, NULL) hides cursor */
    run_pending();
    assert(g_cursor.visible == 1 && g_cursor.uploaded_kind == 4);
    int move_before = g_cnt_cursor_move;
    send_set_cursor(0, tc.pen_id, prox_ser, 0, 0, 0);
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_cnt_cursor_move == move_before + 1 && g_last_move.visible == 0);

    /* 1d. Valid custom SHM surface (Pattern A): enter, frac scale=180, immediate release, BGRA->RGBA */
    clear_evs();
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 4, 2);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(100, 0) == 1); /* wl_surface.enter(output=9) */
    int fsi = find_ev(101, 0);     /* wp_fractional_scale_v1.preferred_scale */
    assert(fsi >= 0 && g_evs[fsi].args[0] == 180);

    create_shm_buf(0, 200, 201, 24, 24, 0, 0x80112233U);
    clear_evs();
    int rgba_before = g_cnt_present_rgba;
    send_attach_commit(0, 100, 201, 0, 0);
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(201, 0) >= 0); /* immediate wl_buffer.release */
    run_pending();
    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_cursor.uploaded_kind == 2);
    assert(g_last_rgba.z == CURSOR_Z && g_last_rgba.premul_ok == 1);
    assert(g_last_rgba.first_px == 0x80332211U);
    /* (300,200) @ 1.5x (180): dw=36, dh=36, hx_d=6, hy_d=3 -> dx=294, dy=197 */
    assert(g_last_rgba.dw == 36 && g_last_rgba.dh == 36);
    assert(g_last_rgba.dx == 294 && g_last_rgba.dy == 197);

    /* 1e. Hotspot-only update & wl_surface.offset move WITHOUT re-upload */
    rgba_before = g_cnt_present_rgba;
    move_before = g_cnt_cursor_move;
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 10, 8);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_last_move.dx == 300 - 15 && g_last_move.dy == 200 - 12);

    move_before = g_cnt_cursor_move;
    {
        struct msg_buf om = {.n = 0}; mb_i32(&om, 2); mb_i32(&om, -2);
        send_req(0, 100, 10, &om); /* offset(2, -2) -> hx=8, hy=10 */
        send_req(0, 100, 6, NULL);
    }
    run_pending();
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_last_move.dx == 300 - 12 && g_last_move.dy == 200 - 15);

    /* 1f. Fast-path tablet move directly inside nativeTablet without holding g_lock or needing run_pending */
    rgba_before = g_cnt_present_rgba;
    move_before = g_cnt_cursor_move;
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 20, 420.0f, 310.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_last_move.dx == 420 - 12 && g_last_move.dy == 310 - 15 && g_last_move.visible == 1);

    /* 1g. Animated tablet cursor VSync throttling (frame -> CB_VSYNC -> nativeVsync) + detach/attach resume */
    clear_evs();
    int vsync_before = g_cb_vsync_cnt;
    send_u32_1(0, 100, 3, 301); /* wl_surface.frame(301) */
    send_attach_commit(0, 100, 201, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(301, 0) < 0);
    assert(g_cb_vsync_cnt == vsync_before + 1 && g_cb_vsync_last_wid == tc.win_id);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, tc.win_id, 7171);
    drain_client_out(0, tc.peer_fd);
    int cbi = find_ev(301, 0);
    assert(cbi >= 0 && g_evs[cbi].args[0] == 7171);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, tc.win_id);
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(tc.pen_id, 7) >= 0); /* detach cleanly emits proximity_out */
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    clear_evs();
    vsync_before = g_cb_vsync_cnt;
    send_u32_1(0, 100, 3, 302);
    send_attach_commit(0, 100, 201, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(302, 0) < 0 && g_cb_vsync_cnt == vsync_before);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 900, 600, 900, 600, 180, 0) == JNI_TRUE);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 25, 420.0f, 310.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    pi = find_ev(tc.pen_id, 6);
    assert(pi >= 0);
    prox_ser = g_evs[pi].args[0];
    assert(prox_ser != 0);
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 8, 10);
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == vsync_before + 1);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, tc.win_id, 8282);
    drain_client_out(0, tc.peer_fd);
    cbi = find_ev(302, 0);
    assert(cbi >= 0 && g_evs[cbi].args[0] == 8282);

    /* 1h. Dmabuf custom tablet cursor */
    create_dmabuf_buf(0, 220, 221, 32, 32);
    clear_evs();
    int rect_before = g_cnt_present_rect;
    send_attach_commit(0, 100, 221, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(g_cnt_present_rect == rect_before + 1);
    assert(g_cursor.uploaded_kind == 3);
    assert(find_ev(221, 0) >= 0);

    /* 1i. Role conflict: set_cursor on toplevel surface 20 -> error code 0 (zwp_tablet_tool_v2.error.role) */
    clear_evs();
    send_set_cursor(0, tc.pen_id, prox_ser, 20, 0, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].dead);
    int erri = find_ev(1, 0);
    assert(erri >= 0 && g_evs[erri].args[0] == tc.pen_id && g_evs[erri].args[1] == 0);
    close(tc.peer_fd);

    /* 1j. Permanent cursor role: after tablet set_cursor(100), get_subsurface(100) errors */
    reset_server_state();
    tc = setup_tablet_client(0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 100.0f, 100.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    prox_ser = g_evs[find_ev(tc.pen_id, 6)].args[0];
    send_u32_1(0, 3, 0, 100);
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 0, 0);
    clear_evs();
    send_u32_3(0, 6, 1, 104, 100, 20); /* get_subsurface on cursor surface -> protocol error */
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].dead && find_ev(1, 0) >= 0);
    close(tc.peer_fd);

    printf("  [PASS] Suite 1: zwp_tablet_tool_v2.set_cursor protocol, SHM/dmabuf, fast move & VSync\n");
}

/* ============================================================================
 * Suite 2: Built-in procedural reticle rasterization & HiDPI sizing
 * ============================================================================ */
static void test_suite2_procedural_reticle(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    ANativeWindow nw1 = {1};
    /* 2.0x HiDPI (scale120=240) -> reticle size = 48px, hotspot = (24, 24) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1000, 800, 1000, 800, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    assert(g_cursor.uploaded_kind == 1 && g_cursor.def_pix != NULL && g_cursor.reticle_pix == NULL);

    /* Hover pen at (350, 250) with UNSET cursor -> uploads procedural reticle (kind=4) */
    int rgba_before = g_cnt_present_rgba;
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 350.0f, 250.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    run_pending();

    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_cursor.uploaded_kind == 4);
    assert(g_cursor.reticle_pix != NULL && g_cursor.reticle_size_px == 48);
    assert(g_last_rgba.w_px == 48 && g_last_rgba.h_px == 48);
    assert(g_last_rgba.dw == 48 && g_last_rgba.dh == 48);
    assert(g_last_rgba.z == CURSOR_Z);
    assert(g_last_rgba.premul_ok == 1);
    assert(g_last_rgba.non_zero_px > 100 && g_last_rgba.non_zero_px < 48 * 48);
    assert(g_last_rgba.first_px == 0x00000000U && g_last_rgba.corner_px == 0x00000000U);
    assert(g_last_rgba.center_px == 0xFFFFFFFFU); /* crisp opaque white center dot at (sz/2, sz/2) */
    /* Centered hotspot (24, 24) -> dx = 350 - 24 = 326, dy = 250 - 24 = 226 */
    assert(g_cursor.uploaded_hx_d == 24 && g_cursor.uploaded_hy_d == 24);
    assert(g_last_rgba.dx == 326 && g_last_rgba.dy == 226);

    /* Min/max clamping: 24px min, 96px max */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 500, 400, 1000, 800, 120, 0) == JNI_TRUE);
    run_pending();
    assert(g_cursor.uploaded_kind == 4 && g_last_rgba.w_px == 24 && g_last_rgba.premul_ok == 1);
    assert(g_last_rgba.first_px == 0x00000000U && g_last_rgba.center_px == 0xFFFFFFFFU);
    assert(g_cursor.uploaded_hx_d == 12 && g_cursor.uploaded_hy_d == 12);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1920, 1080, 1920, 1080, 600, 0) == JNI_TRUE);
    run_pending();
    assert(g_cursor.uploaded_kind == 4 && g_last_rgba.w_px == 96 && g_last_rgba.premul_ok == 1);
    assert(g_cursor.uploaded_hx_d == 48 && g_cursor.uploaded_hy_d == 48);

    close(tc.peer_fd);
    printf("  [PASS] Suite 2: built-in procedural reticle rasterization & HiDPI clamping\n");
}

/* ============================================================================
 * Suite 3: nativeSetTabletCursorMode (AUTO vs FORCE_RETICLE, persistence, focus/lock)
 * ============================================================================ */
static void test_suite3_tablet_cursor_mode(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();

    /* Enter with pen and hide cursor via set_cursor(NULL) */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 200.0f, 150.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    uint32_t prox_ser = g_evs[find_ev(tc.pen_id, 6)].args[0];

    send_set_cursor(0, tc.pen_id, prox_ser, 0, 0, 0);
    run_pending();
    assert(g_cursor.visible == 0 && g_last_move.visible == 0);

    /* FORCE_RETICLE (1) overrides set_cursor(NULL) -> reticle visible */
    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_RETICLE);
    assert(g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE && g_cursor.visible == 1);
    run_pending();
    assert(g_cursor.uploaded_kind == 4 && g_last_move.visible == 1);

    /* Back to AUTO (0) restores hidden state */
    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_AUTO);
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_last_move.visible == 0);

    /* Custom SHM cursor overridden by FORCE_RETICLE and restored by AUTO */
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 20, 20, 0, 0xFF11AA22U);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 5, 5);
    run_pending();
    assert(g_cursor.visible == 1 && g_cursor.uploaded_kind == 2 && g_last_rgba.w_px == 20);

    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_RETICLE);
    run_pending();
    assert(g_cursor.uploaded_kind == 4 && g_last_rgba.w_px == 24);

    /* Dmabuf committed while in FORCE_RETICLE is released immediately (never stalled!) */
    create_dmabuf_buf(0, 220, 221, 24, 24);
    clear_evs();
    send_attach_commit(0, 100, 221, 0, 0);
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(221, 0) >= 0);

    /* Re-commit SHM & switch back to AUTO -> custom cursor restored */
    send_attach_commit(0, 100, 201, 0, 0);
    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_AUTO);
    run_pending();
    assert(g_cursor.uploaded_kind == 2 && g_last_rgba.w_px == 20);

    /* Focus loss & ptr_locked still hide cursor even under FORCE_RETICLE */
    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_RETICLE);
    run_pending();
    assert(g_cursor.visible == 1);

    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc.win_id, JNI_FALSE);
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_last_move.visible == 0);

    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 20, 210.0f, 160.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.visible == 1 && g_cursor.uploaded_kind == 4);

    /* Lock pointer -> hides even under FORCE_RETICLE */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 25, 210.0f, 160.0f, 0);
    {
        struct msg_buf lm = {.n = 0};
        mb_u32(&lm, 300); mb_u32(&lm, 20); mb_u32(&lm, 8); mb_u32(&lm, 0); mb_u32(&lm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 1, &lm);
    }
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 30, 220.0f, 170.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
    assert(g_cursor.visible == 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, tc.win_id);
    send_req(0, 300, 0, NULL);

    /* Persistence across setSoftCursor toggles, cleared on cursor_reset_on_stop */
    assert(g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_FALSE);
    assert(g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    assert(g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE);

    pthread_mutex_lock(&g_lock);
    cursor_reset_on_stop();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    assert(g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_AUTO);

    close(tc.peer_fd);
    printf("  [PASS] Suite 3: nativeSetTabletCursorMode (AUTO/FORCE_RETICLE, persistence, focus/lock)\n");
}

/* ============================================================================
 * Suite 4: Dual-source handoff (pointer <-> tablet, pen <-> eraser, popups, cancel)
 * ============================================================================ */
static void test_suite4_dual_source_handoff(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.uploaded_kind == 1);

    /* 4a. Tablet hover -> down -> move -> up tracks coordinates & fast-moves */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 120.0f, 140.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id == tc.pen_id);
    run_pending();
    assert(g_cursor.uploaded_kind == 4);
    assert(fabsf(g_cursor.x - 120.0f) < 0.01f && fabsf(g_cursor.y - 140.0f) < 0.01f);

    int move_before = g_cnt_cursor_move;
    int rgba_before = g_cnt_present_rgba;
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 1, 0, 11, 130.0f, 150.0f, 0.5f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 2, 0, 12, 160.0f, 190.0f, 0.7f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 3, 0, 13, 175.0f, 205.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    assert(g_cnt_cursor_move == move_before + 3);
    assert(g_cnt_present_rgba == rgba_before);
    assert(fabsf(g_cursor.x - 175.0f) < 0.01f && fabsf(g_cursor.y - 205.0f) < 0.01f);
    assert(fabsf(g_wins[tc.win_idx].last_ptr_x - 175.0f) < 0.01f);
    assert(fabsf(g_wins[tc.win_idx].last_ptr_y - 205.0f) < 0.01f);
    assert(g_last_move.dx == 175 - 12 && g_last_move.dy == 205 - 12);

    /* 4b. Popup-local coordinates (popupId > 0) add popup phys_x/phys_y */
    create_popup(0, 21, 50, 51, 52, 53, 100, 80, 200, 150);
    int pop_id = g_popups[surf_get(&g_clients[0], 50)->popup_idx].popup_id;
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, pop_id, 0, 0, 14, 25.0f, 35.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    assert(fabsf(g_cursor.x - 125.0f) < 0.01f && fabsf(g_cursor.y - 115.0f) < 0.01f);
    send_req(0, 53, 0, NULL); /* destroy popup */

    /* 4c. proximity_out switches cleanly back to WL_CURSOR_SRC_POINTER (default arrow) */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 15, 200.0f, 200.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.uploaded_kind == 4);

    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 4, 0, 16, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    pthread_mutex_lock(&g_lock);
    assert(get_tool(0, tc.pen_id)->prox_in_serial == 0);
    pthread_mutex_unlock(&g_lock);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    /* 4d. Pointer motion & MoveDelta & setSoftCursor(true) switch active tablet back to POINTER */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 20, 250.0f, 250.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.uploaded_kind == 4);

    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 21, 300.0f, 300.0f, 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 22, 310.0f, 310.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.uploaded_kind == 4);

    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, tc.win_id, 23, 10.0f, -5.0f);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 24, 320.0f, 320.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    /* 4e. Pen <-> Eraser switch updates active_tool_id and tool cursor cleanly */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 30, 400.0f, 300.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    uint32_t pen_ser = get_tool(0, tc.pen_id)->prox_in_serial;
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 18, 18, 0, 0xFF223344U);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, tc.pen_id, pen_ser, 100, 2, 2);
    run_pending();
    assert(g_cursor.active_tool_id == tc.pen_id && g_cursor.uploaded_kind == 2 && g_last_rgba.w_px == 18);

    /* Switch to eraser (toolKind=1) -> leaves pen, enters eraser with reticle */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 1, 31, 410.0f, 310.0f, 0.0f, 0.3f, 0.0f, 0.0f, 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id == tc.eraser_id);
    assert(get_tool(0, tc.pen_id)->focused_surf == 0 && get_tool(0, tc.pen_id)->prox_in_serial == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 4);

    /* Give eraser its own custom 28x28 cursor */
    send_u32_1(0, 3, 0, 110);
    create_shm_buf(0, 210, 211, 28, 28, 0, 0xFF556677U);
    send_attach_commit(0, 110, 211, 0, 0);
    send_set_cursor(0, tc.eraser_id, get_tool(0, tc.eraser_id)->prox_in_serial, 110, 4, 4);
    run_pending();
    assert(g_cursor.uploaded_kind == 2 && g_last_rgba.w_px == 28);

    /* Cancel (kind=5) leaves eraser and restores pointer */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 5, -1, 32, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    close(tc.peer_fd);
    printf("  [PASS] Suite 4: dual-source handoff (pointer <-> tablet, pen <-> eraser, popups, cancel)\n");
}

/* ============================================================================
 * Suite 5: Zero-overhead invariant when g_cursor.enabled == 0 (or other window)
 * ============================================================================ */
static void test_suite5_zero_overhead_invariant(void) {
    reset_server_state();
    struct test_client tc1 = setup_tablet_client(0);
    struct test_client tc2 = setup_tablet_client(1);
    ANativeWindow nw1 = {1}, nw2 = {2};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc1.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc2.win_id, (jobject)&nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);

    /* Full tablet drawing cycle with g_cursor.enabled == 0 */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 0, 0, 10, 100.0f, 100.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 24, 24, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, tc1.pen_id, get_tool(0, tc1.pen_id)->prox_in_serial, 100, 2, 2);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 1, 0, 11, 120.0f, 130.0f, 0.5f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 2, 0, 12, 200.0f, 220.0f, 0.8f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 3, 0, 13, 210.0f, 230.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 4, 0, 14, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    run_pending();

    assert(g_cursor.enabled == 0);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    assert(g_cursor.pos_init == 0 && g_cursor.pos_seq == 0 && g_cursor.visible == 0);
    assert(g_cursor.needs_sync == 0 && g_cursor.needs_move == 0);
    assert(g_cursor.gpu == NULL && g_live_gws == 0);
    assert(g_cnt_present_rgba == 0 && g_cnt_cursor_move == 0 && g_cnt_present_rect == 0);

    /* Soft cursor enabled on win1: tablet events on win2 must NOT disturb win1's g_cursor */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc1.win_id, JNI_TRUE);
    run_pending();
    float x0 = g_cursor.x, y0 = g_cursor.y;
    uint32_t seq0 = g_cursor.pos_seq;
    int rgba_before = g_cnt_present_rgba, move_before = g_cnt_cursor_move;

    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc2.win_id, 0, 0, 0, 20, 50.0f, 60.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc2.win_id, 0, 1, 0, 21, 55.0f, 65.0f, 0.5f, 0.0f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc2.win_id, 0, 4, 0, 22, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    run_pending();

    assert(g_cursor.win_id == tc1.win_id && g_cursor.active_src == WL_CURSOR_SRC_POINTER);
    assert(g_cursor.x == x0 && g_cursor.y == y0 && g_cursor.pos_seq == seq0);
    assert(g_cnt_present_rgba == rgba_before && g_cnt_cursor_move == move_before);

    close(tc1.peer_fd);
    close(tc2.peer_fd);
    printf("  [PASS] Suite 5: zero-overhead invariant when disabled or targeting another window\n");
}

/* ============================================================================
 * Suite 6: Lifecycle safety, multi-client isolation, zero leaks & getSoftCursorPos
 * ============================================================================ */
static void test_suite6_lifecycle_and_fallback(void) {
    reset_server_state();
    struct test_client tc1 = setup_tablet_client(0);
    struct test_client tc2 = setup_tablet_client(1);
    /* Verify both clients share the same server-allocated pen_id (0xff000001) */
    assert(tc1.pen_id == tc2.pen_id);

    ANativeWindow nw1 = {1}, nw2 = {2};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc1.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc2.win_id, (jobject)&nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc1.win_id, JNI_TRUE);
    run_pending();

    /* 6a. Destroying active tablet cursor surface falls back to procedural reticle cleanly */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 0, 0, 10, 220.0f, 180.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 20, 20, 0, 0xFF8899AAU);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, tc1.pen_id, get_tool(0, tc1.pen_id)->prox_in_serial, 100, 3, 3);
    run_pending();
    assert(g_cursor.uploaded_kind == 2 && g_last_rgba.w_px == 20);

    send_req(0, 100, 0, NULL); /* wl_surface.destroy */
    assert(get_tool(0, tc1.pen_id)->cursor_mode == WL_CURSOR_UNSET);
    assert(get_tool(0, tc1.pen_id)->cursor_surf_id == 0);
    assert(g_cursor.visible == 1);
    run_pending();
    assert(g_cursor.uploaded_kind == 4 && g_last_rgba.w_px == 24);

    /* 6b. Multi-client isolation: Client 1 leaving/destroying its same-id pen does NOT disturb Client 0 */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc2.win_id, 0, 0, 0, 11, 50.0f, 50.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc2.win_id, 0, 4, 0, 12, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0);
    send_req(1, tc2.pen_id, 1, NULL); /* Client 1 destroys its pen tool */
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id == tc1.pen_id);
    assert(g_cursor.visible == 1 && g_cursor.uploaded_kind == 4);

    /* 6c. Destroying Client 0's active tablet tool switches g_cursor cleanly back to POINTER */
    send_req(0, tc1.pen_id, 1, NULL); /* zwp_tablet_tool_v2.destroy */
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    run_pending();
    assert(g_cursor.uploaded_kind == 1);

    /* 6d. Window switch & client destroy clean up with zero g_live_gws / g_live_gbufs leaks */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc1.win_id, 0, 0, 1, 20, 300.0f, 250.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    send_u32_1(0, 3, 0, 120);
    create_dmabuf_buf(0, 220, 221, 32, 32);
    send_set_cursor(0, tc1.eraser_id, get_tool(0, tc1.eraser_id)->prox_in_serial, 120, 0, 0);
    send_attach_commit(0, 120, 221, 0, 0); /* queued dmabuf on active tablet cursor */

    /* Switch soft cursor to win2 -> releases queued dmabuf on win1 & resets active_src=POINTER */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc2.win_id, JNI_TRUE);
    assert(g_cursor.win_id == tc2.win_id && g_cursor.active_src == WL_CURSOR_SRC_POINTER);
    run_pending();

    /* Destroy client 0 & client 1 */
    pthread_mutex_lock(&g_lock);
    client_destroy(0);
    client_destroy(1);
    pthread_mutex_unlock(&g_lock);
    run_pending();
    assert(g_cursor.enabled == 0 && g_cursor.gpu == NULL);
    assert(g_live_gws == 0 && g_live_gbufs == 0);
    close(tc1.peer_fd);
    close(tc2.peer_fd);

    /* 6e. nativeGetSoftCursorPos tracks exact tablet coords & visibility (including wl_shm-only mode) */
    reset_server_state();
    g_stub_available = 0;
    struct test_client tc3 = setup_tablet_client(0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc3.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc3.win_id, JNI_TRUE);
    run_pending();

    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc3.win_id, 0, 0, 0, 10, 333.5f, 222.25f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    struct mock_farr fa = { .len = 2, .data = { 0, 0 } };
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc3.win_id, (jfloatArray)&fa) == JNI_TRUE);
    assert(fabsf(fa.data[0] - 333.5f) < 0.01f && fabsf(fa.data[1] - 222.25f) < 0.01f);

    /* Client hides tablet cursor -> returns FALSE, yet outXY still holds exact tablet coords */
    send_set_cursor(0, tc3.pen_id, get_tool(0, tc3.pen_id)->prox_in_serial, 0, 0, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc3.win_id, 0, 0, 0, 11, 444.0f, 111.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc3.win_id, (jfloatArray)&fa) == JNI_FALSE);
    assert(fabsf(fa.data[0] - 444.0f) < 0.01f && fabsf(fa.data[1] - 111.0f) < 0.01f);

    /* FORCE_RETICLE restores visibility & renders reticle via SC */
    Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(&g_mock_env, g_cls, WL_TABLET_CURSOR_RETICLE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc3.win_id, (jfloatArray)&fa) == JNI_TRUE);
    assert(fabsf(fa.data[0] - 444.0f) < 0.01f && fabsf(fa.data[1] - 111.0f) < 0.01f);
    int rgba_before = g_cnt_present_rgba;
    run_pending();
    assert(g_cnt_present_rgba > rgba_before && g_cursor.uploaded_kind == 4);
    pthread_mutex_lock(&g_lock);
    client_destroy(0);
    pthread_mutex_unlock(&g_lock);
    run_pending();
    assert(g_live_gws == 0 && g_live_gbufs == 0);

    close(tc3.peer_fd);
    printf("  [PASS] Suite 6: lifecycle safety, multi-client isolation, zero leaks & getSoftCursorPos\n");
}

/* ============================================================================
 * Suite 7: Detach tablet leave & redundant nativeSetSoftCursor dmabuf release
 * ============================================================================ */
static void test_suite7_detach_leave_and_redundant_soft_cursor(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();

    /* 7a. nativeDetachSurface cleanly leaves active tablet tool (up + button release + prox_out)
     *     and restores WL_CURSOR_SRC_POINTER without leaking queued cursor dmabuf. */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 200.0f, 180.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 1, 0, 11, 210.0f, 190.0f, 0.6f, 0.0f, 0.0f, 0.0f, 1);
    drain_client_out(0, tc.peer_fd);
    int pi = find_ev(tc.pen_id, 6);
    assert(pi >= 0);
    uint32_t prox_ser = g_evs[pi].args[0];

    send_u32_1(0, 3, 0, 100);
    create_dmabuf_buf(0, 200, 201, 24, 24);
    send_set_cursor(0, tc.pen_id, prox_ser, 100, 2, 2);
    send_attach_commit(0, 100, 201, 0, 0); /* queued dmabuf on active tablet cursor */
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id == tc.pen_id);
    assert(g_live_gbufs == 1);
    pthread_mutex_lock(&g_lock);
    struct wl_tablet_tool *pen = get_tool(0, tc.pen_id);
    assert(pen && pen->focused_surf == 20 && pen->tip_down == 1 && pen->btns == 1);
    pthread_mutex_unlock(&g_lock);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, tc.win_id);
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(tc.pen_id, 9) >= 0);  /* zwp_tablet_tool_v2.up */
    int bi = find_ev(tc.pen_id, 17);     /* zwp_tablet_tool_v2.button release */
    assert(bi >= 0 && g_evs[bi].args[1] == 0x14bU && g_evs[bi].args[2] == 0U);
    assert(find_ev(tc.pen_id, 7) >= 0);  /* zwp_tablet_tool_v2.proximity_out */
    assert(find_ev(tc.pen_id, 18) >= 0); /* zwp_tablet_tool_v2.frame */
    assert(find_ev(201, 0) >= 0);        /* wl_buffer.release on queued dmabuf */
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    pthread_mutex_lock(&g_lock);
    assert(pen->focused_surf == 0 && pen->tip_down == 0 && pen->btns == 0);
    assert(pen->prox_in_serial == 0 && pen->cursor_surf_id == 0);
    assert(surf_get(&g_clients[0], 100)->cursor_dmabuf == NULL);
    pthread_mutex_unlock(&g_lock);
    send_req(0, 201, 0, NULL); /* wl_buffer.destroy */
    run_pending();
    assert(g_live_gbufs == 0);

    /* 7b. Redundant nativeSetSoftCursor(sameWinId, true) releases queued dmabuf on active tablet cursor */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    run_pending();
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 20, 320.0f, 240.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    pi = find_ev(tc.pen_id, 6);
    assert(pi >= 0);
    prox_ser = g_evs[pi].args[0];

    send_u32_1(0, 3, 0, 130);
    create_dmabuf_buf(0, 230, 231, 32, 32);
    send_set_cursor(0, tc.pen_id, prox_ser, 130, 4, 4);
    send_attach_commit(0, 130, 231, 0, 0); /* queued dmabuf on active tablet cursor, NOT yet drained */
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id == tc.pen_id);
    assert(g_live_gbufs == 1);
    pthread_mutex_lock(&g_lock);
    assert(surf_get(&g_clients[0], 130)->cursor_dmabuf != NULL);
    pthread_mutex_unlock(&g_lock);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    drain_client_out(0, tc.peer_fd);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    assert(find_ev(231, 0) >= 0); /* wl_buffer.release emitted immediately */
    pthread_mutex_lock(&g_lock);
    assert(surf_get(&g_clients[0], 130)->cursor_dmabuf == NULL);
    pthread_mutex_unlock(&g_lock);
    send_req(0, 231, 0, NULL); /* wl_buffer.destroy */
    run_pending();
    assert(g_live_gbufs == 0);
    assert(g_cursor.uploaded_kind == 1); /* pointer default arrow restored */

    pthread_mutex_lock(&g_lock);
    client_destroy(0);
    pthread_mutex_unlock(&g_lock);
    run_pending();
    assert(g_live_gws == 0 && g_live_gbufs == 0);
    close(tc.peer_fd);
    printf("  [PASS] Suite 7: detach tablet leave & redundant nativeSetSoftCursor(sameWinId, true) dmabuf release\n");
}

/* ============================================================================
 * Suite 8: Stale pointer position sync after tablet move (Gesture / Axis / CtrlWheel)
 * ============================================================================ */
static void test_suite8_tablet_to_gesture_axis_ctrlwheel_sync(void) {
    reset_server_state();
    struct test_client tc = setup_tablet_client(0);
    /* Bind zwp_pointer_gestures_v1 (19), pinch (24), wl_keyboard (25), rel_ptr_mgr (26), rel_ptr (27) */
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, G_PTR_GESTURES); mb_str(&m, "zwp_pointer_gestures_v1"); mb_u32(&m, 3); mb_u32(&m, 19);
        send_req(0, 2, 0, &m);
    }
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, G_REL_PTR); mb_str(&m, "zwp_relative_pointer_manager_v1"); mb_u32(&m, 1); mb_u32(&m, 26);
        send_req(0, 2, 0, &m);
    }
    send_u32_2(0, 19, 1, 24, 8); /* get_pinch_gesture(24, ptr=8) */
    send_u32_1(0, 7, 1, 25);     /* seat.get_keyboard(25) */
    send_u32_2(0, 26, 1, 27, 8); /* get_relative_pointer(27, ptr=8) */

    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    /* Establish keyboard focus and view-coord pointer anchor at center (400, 300) */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 1, 0, 0, 0, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 5, 400.0f, 300.0f, 0);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    assert(g_clients[0].focused_ptr_surf == 20U);
    assert(g_clients[0].ptr_fx == 400 * 256 && g_clients[0].ptr_fy == 300 * 256);
    assert(g_clients[0].ptr_view_valid == 1);

    /* 8a. Stylus moves g_cursor on SAME surface 20 to (620, 410); wl_pointer stays stale at (400, 300).
     *     nativePointerGestureAtCursor(phase=0) MUST emit wl_pointer.motion + frame BEFORE pinch.begin! */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 10, 620.0f, 410.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.uploaded_kind == 4);
    assert(g_clients[0].focused_ptr_surf == 20U);
    assert(g_clients[0].ptr_fx == 400 * 256 && g_clients[0].ptr_fy == 300 * 256);
    drain_client_out(0, tc.peer_fd);
    clear_evs();

    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 0, 100, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(0, tc.peer_fd);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0);
    assert(g_clients[0].ptr_fx == 620 * 256 && g_clients[0].ptr_fy == 410 * 256);
    assert(g_clients[0].ptr_view_valid == 0);
    assert(count_ev(8, 0) == 0); /* same surface: no duplicate enter */
    assert(g_nevs == 3);
    assert(g_evs[0].obj == 8  && g_evs[0].op == 2 && g_evs[0].args[0] == 100U &&
           (int32_t)g_evs[0].args[1] == 620 * 256 && (int32_t)g_evs[0].args[2] == 410 * 256);
    assert(g_evs[1].obj == 8  && g_evs[1].op == 5);
    assert(g_evs[2].obj == 24 && g_evs[2].op == 0 && g_evs[2].args[2] == 20U && g_evs[2].args[3] == 2U);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 2, 105, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(0, tc.peer_fd);

    /* Unchanged cursor position emits ZERO extra wl_pointer.motion / wl_pointer.frame */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 0, 110, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 2, 115, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 2) == 0 && count_ev(8, 5) == 0 && count_ev(8, 0) == 0);
    assert(find_ev(24, 0) >= 0 && find_ev(24, 2) >= 0);

    /* 8b. Stylus moves g_cursor to (180, 520): axis_stop does NOT move pointer or switch cursor;
     *     non-stop AxisAtCursor emits motion + frame BEFORE axis + frame; unchanged pos emits zero extra motion. */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 120, 180.0f, 520.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET);
    drain_client_out(0, tc.peer_fd);
    clear_evs();

    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 200, 0.0f, 0.0f, 2 | 4);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 2) == 0 && count_ev(8, 0) == 0);
    assert(g_clients[0].ptr_fx == 620 * 256 && g_clients[0].ptr_fy == 410 * 256);
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET);
    assert(find_ev(8, 7) >= 0); /* axis_stop still delivered while focused */

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 210, 12.0f, 0.0f, 1);
    drain_client_out(0, tc.peer_fd);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER);
    assert(g_clients[0].ptr_fx == 180 * 256 && g_clients[0].ptr_fy == 520 * 256);
    assert(g_nevs == 5);
    assert(g_evs[0].obj == 8 && g_evs[0].op == 2 && g_evs[0].args[0] == 210U &&
           (int32_t)g_evs[0].args[1] == 180 * 256 && (int32_t)g_evs[0].args[2] == 520 * 256);
    assert(g_evs[1].obj == 8 && g_evs[1].op == 5); /* frame after motion */
    assert(g_evs[2].obj == 8 && g_evs[2].op == 6 && g_evs[2].args[0] == 1U); /* axis_source.finger */
    assert(g_evs[3].obj == 8 && g_evs[3].op == 4 && g_evs[3].args[0] == 210U && (int32_t)g_evs[3].args[2] == 12 * 256);
    assert(g_evs[4].obj == 8 && g_evs[4].op == 5); /* frame after axis */

    /* Second axis at unchanged (180, 520) emits ZERO extra motion/frame */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 215, 10.0f, 0.0f, 1);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 2) == 0 && count_ev(8, 5) == 1 && count_ev(8, 4) == 1);

    /* axis_stop while unfocused does NOT re-enter surface or emit axis_stop */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 4, 218, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].focused_ptr_surf == 0U);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 220, 0.0f, 0.0f, 2 | 4);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 0 && g_clients[0].focused_ptr_surf == 0U);

    /* 8c. nativePointerCtrlWheelAtCursor after tablet move: switches tablet->pointer, syncs coords, emits atomic Ctrl+Wheel */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 225, 180.0f, 520.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 230, 510.0f, 270.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    run_pending();
    assert(g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.uploaded_kind == 4);
    drain_client_out(0, tc.peer_fd);
    clear_evs();

    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 300, -1);
    drain_client_out(0, tc.peer_fd);
    assert(g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0 && g_cursor.needs_sync == 1);
    assert(g_clients[0].ptr_fx == 510 * 256 && g_clients[0].ptr_fy == 270 * 256);
    assert(g_clients[0].ptr_view_valid == 0);
    assert(g_nevs == 10);
    assert(g_evs[0].obj == 8  && g_evs[0].op == 2 && g_evs[0].args[0] == 300U &&
           (int32_t)g_evs[0].args[1] == 510 * 256 && (int32_t)g_evs[0].args[2] == 270 * 256);
    assert(g_evs[1].obj == 8  && g_evs[1].op == 5);
    assert(g_evs[2].obj == 25 && g_evs[2].op == 3 && g_evs[2].args[2] == 29U && g_evs[2].args[3] == 1U);
    assert(g_evs[3].obj == 25 && g_evs[3].op == 4 && g_evs[3].args[1] == WL_VIRT_MOD_CTRL);
    assert(g_evs[4].obj == 8  && g_evs[4].op == 6 && g_evs[4].args[0] == 0U);
    assert(g_evs[5].obj == 8  && g_evs[5].op == 8 && g_evs[5].args[0] == 0U && (int32_t)g_evs[5].args[1] == -1);
    assert(g_evs[6].obj == 8  && g_evs[6].op == 4 && g_evs[6].args[0] == 300U && (int32_t)g_evs[6].args[2] == -3840);
    assert(g_evs[7].obj == 8  && g_evs[7].op == 5);
    assert(g_evs[8].obj == 25 && g_evs[8].op == 3 && g_evs[8].args[2] == 29U && g_evs[8].args[3] == 0U);
    assert(g_evs[9].obj == 25 && g_evs[9].op == 4 && g_evs[9].args[1] == 0U);
    run_pending();
    assert(g_cursor.uploaded_kind == 1); /* default pointer arrow restored */

    /* discreteSteps == 0 while tablet active is a strict no-op (does NOT switch cursor!) */
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 310, 600.0f, 300.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 315, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 0 && g_cursor.active_src == WL_CURSOR_SRC_TABLET);

    /* 8d. Out-of-band ensure_pointer_at_locked invalidates ptr_view_valid in BOTH motion and enter branches,
     *     so subsequent nativePointer(kind=0) emits NO bogus zwp_relative_pointer_v1 jump. */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 320, 180.0f, 520.0f, 0);
    assert(g_clients[0].ptr_view_valid == 1);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 322, 510.0f, 270.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 325, 10.0f, 0.0f, 1);
    assert(g_clients[0].ptr_view_valid == 0);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 330, 515.0f, 275.0f, 0);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(27, 0) == 0); /* zero bogus relative_motion spike from stale (180, 520) */
    assert(g_clients[0].ptr_view_valid == 1);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 335, 525.0f, 285.0f, 0);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(27, 0) == 1);
    {
        int ri = find_ev(27, 0);
        assert(ri >= 0 && (int32_t)g_evs[ri].args[2] == 10 * 256 && (int32_t)g_evs[ri].args[3] == 10 * 256);
    }

    /* Enter branch: focused_ptr_surf != target (including from 0) also invalidates ptr_view_valid */
    pthread_mutex_lock(&g_lock);
    g_clients[0].focused_ptr_surf = 0;
    g_clients[0].ptr_view_valid = 1;
    g_clients[0].ptr_view_x = 10.0f;
    g_clients[0].ptr_view_y = 10.0f;
    pthread_mutex_unlock(&g_lock);
    Java_today_honkai_oronix_WaylandServer_nativeTablet(
        &g_mock_env, g_cls, tc.win_id, 0, 0, 0, 338, 600.0f, 300.0f, 0.0f, 0.4f, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 0, 340, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    assert(g_clients[0].ptr_view_valid == 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 2, 342, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 345, 605.0f, 305.0f, 0);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(27, 0) == 0); /* zero bogus relative_motion spike from stale (10, 10) */

    close(tc.peer_fd);
    printf("  [PASS] Suite 8: stale pointer sync after tablet move (Gesture / Axis / axis_stop / CtrlWheel)\n");
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_vsync = (jmethodID)4;

    printf("Running wl_tablet_cursor_test (8 suites)...\n");
    test_suite1_tablet_set_cursor_protocol();
    test_suite2_procedural_reticle();
    test_suite3_tablet_cursor_mode();
    test_suite4_dual_source_handoff();
    test_suite5_zero_overhead_invariant();
    test_suite6_lifecycle_and_fallback();
    test_suite7_detach_leave_and_redundant_soft_cursor();
    test_suite8_tablet_to_gesture_axis_ctrlwheel_sync();
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0);
    printf("ALL wl_tablet_cursor tests passed! (8/8 suites)\n");
    return 0;
}
