/*
 * Host unit test for Wave B1c Zero-Overhead Real-Time GPU/FPS HUD:
 * zero-write when disabled, dmabuf immediate + mailbox coalesce/drain + ABORTED/BUSY excluded,
 * non-sticky mode switches (DMABUF -> SC_SHM -> CPU_SHM -> DMABUF), subsurface dmabuf/SC-SHM
 * counted & popup/popup-subsurface excluded, wlgpu_has_sync_fd() bitmask states,
 * trylock busy returning -1L without blocking, invalid/destroyed winId returning 0L,
 * slot reuse zeroing, 0->1 mode clear, and nativeStop() disable.
 */
#include "wlbridge_priv.h"
#include <assert.h>

/* --- Instrumented wlgpu stubs + --wrap=blit_shm_to_window --- */

struct wlgpu_buf {
    int magic;
    int fd;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    uint32_t detach_gen;
    int destroyed;
};

static int g_stub_available = 1;
static int g_stub_has_ubwc = 1;
static int g_stub_has_sc = 1;
static int g_stub_sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;
static int g_stub_present_rect_rc = 1;
static int g_stub_present_try_rc = 1;
static int g_stub_present_shm_rc = 1;
static int g_stub_cpu_shm_rc = 1;

static int g_cnt_set_rect = 0;
static int g_cnt_cpu_shm = 0;

static void assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

int wlgpu_init(const char *p) { (void)p; return 1; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return g_stub_available; }
int wlgpu_has_ubwc(void) { return g_stub_available && g_stub_has_ubwc; }
int wlgpu_has_sc(void) { return g_stub_has_sc; }
int wlgpu_has_sync_fd(void) { return g_stub_available ? g_stub_sync_fd : 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { (void)cb; }
void wlgpu_wait_idle(void) { assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)w; (void)h; (void)o; (void)s; (void)f; (void)m;
    assert_glock_unlocked("wlgpu_import_dmabuf");
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = 0x48554442;
    b->fd = fd;
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == 0x48554442);
    b->magic = 0;
    if (b->fd >= 0) close(b->fd);
    free(b);
}

struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (*winp) return *winp;
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    assert(gw != NULL);
    gw->refs = 1;
    pthread_mutex_init(&gw->op_lock, NULL);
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

int wlgpu_win_lock_op(struct wlgpu_win *gw, uint32_t expected_gen) {
    assert_glock_unlocked("wlgpu_win_lock_op");
    if (!gw) return 0;
    pthread_mutex_lock(&gw->op_lock);
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    return 1;
}

void wlgpu_win_unlock_op(struct wlgpu_win *gw) {
    if (gw) pthread_mutex_unlock(&gw->op_lock);
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                       int32_t x, int32_t y, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b;
    assert_glock_unlocked("wlgpu_present_rect");
    if (out_done_fd) *out_done_fd = -1;
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    int rc = g_stub_present_rect_rc;
    wlgpu_win_unlock_op(gw);
    return rc;
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                           int32_t x, int32_t y, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *out_done_fd) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)mb;
    assert_glock_unlocked("wlgpu_present_rect_try");
    if (out_done_fd) *out_done_fd = -1;
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    int rc = g_stub_present_try_rc;
    wlgpu_win_unlock_op(gw);
    return rc;
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                      int32_t x, int32_t y, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz; (void)opaque;
    (void)src_base; (void)src_stride; (void)bw; (void)bh;
    (void)sx; (void)sy; (void)sw; (void)sh;
    assert_glock_unlocked("wlgpu_present_shm");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    int rc = g_stub_present_shm_rc;
    wlgpu_win_unlock_op(gw);
    return rc;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, const uint32_t *px, uint32_t wp, uint32_t hp) { (void)gw; (void)expected_gen; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)px; (void)wp; (void)hp; assert_glock_unlocked("wlgpu_present_rgba"); return 1; }
void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, int v) { (void)gw; (void)expected_gen; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)v; assert_glock_unlocked("wlgpu_cursor_move"); }
void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    (void)gw; (void)expected_gen; (void)n; (void)dx; (void)dy; (void)dw; (void)dh;
    (void)z; (void)visible;
    assert_glock_unlocked("wlgpu_win_set_rect");
    __atomic_fetch_add(&g_cnt_set_rect, 1, __ATOMIC_RELAXED);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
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
    pthread_mutex_unlock(&gw->op_lock);
    wlgpu_win_unref(gw);
}

/* Linker-wrapped CPU SHM path (exercised when wlgpu_has_sc() == 0). */
int __wrap_blit_shm_to_window(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                              const uint8_t *src_base, uint32_t src_stride,
                              uint32_t bw, uint32_t bh, int opaque,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)nw; (void)src_base; (void)src_stride; (void)bw; (void)bh; (void)opaque;
    (void)sx; (void)sy; (void)sw; (void)sh;
    assert_glock_unlocked("__wrap_blit_shm_to_window");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_cnt_cpu_shm, 1, __ATOMIC_RELAXED);
    int rc = g_stub_cpu_shm_rc;
    wlgpu_win_unlock_op(gw);
    return rc;
}

/* --- JNI exports from wl_jni.c --- */
extern jint Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *, jclass);
extern void Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *, jclass);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint, jint, jint, jint, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(
    JNIEnv *, jclass, jboolean);
extern jlong Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(
    JNIEnv *, jclass, jint);

/* --- Mock JNI environment --- */
static jmethodID mock_get_static_mid(JNIEnv *e, jclass c, const char *n, const char *s) {
    (void)e; (void)c; (void)n; (void)s;
    return NULL;
}
static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID m, ...) {
    (void)e; (void)c; (void)m;
}
static jstring mock_new_str(JNIEnv *e, const char *s) { (void)e; (void)s; return (jstring)1; }
static void mock_del_ref(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jboolean mock_exc_check(JNIEnv *e) { (void)e; return JNI_FALSE; }

static const struct JNINativeInterface_ g_mock_jni_vtable = {
    .GetStaticMethodID = mock_get_static_mid,
    .CallStaticVoidMethod = mock_call_static_void,
    .NewStringUTF = mock_new_str,
    .DeleteLocalRef = mock_del_ref,
    .ExceptionCheck = mock_exc_check,
};
static JNIEnv g_mock_env = &g_mock_jni_vtable;

/* --- Bitfield decode helpers mirroring HudLogic.java --- */
static uint32_t unpack_top_frames(jlong p) { return (uint32_t)((uint64_t)p & 0xFFFFFFULL); }
static uint32_t unpack_sub_frames(jlong p) { return (uint32_t)(((uint64_t)p >> 24) & 0xFFFFFFULL); }
static uint32_t unpack_top_mode(jlong p)   { return (uint32_t)(((uint64_t)p >> 48) & 3ULL); }
static uint32_t unpack_sub_mode(jlong p)   { return (uint32_t)(((uint64_t)p >> 50) & 3ULL); }
static int unpack_bit(jlong p, int bit)    { return (((uint64_t)p >> bit) & 1ULL) != 0; }

/* --- Protocol dispatch helpers --- */
static void send_req(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    pthread_mutex_lock(&g_lock);
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
    drain_cbs(&g_mock_env);
}

static void send_req_fd(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m, int fd) {
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
    drain_cbs(&g_mock_env);
}

static void send_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); send_req(cidx, oid, op, &m);
}
static void send_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); send_req(cidx, oid, op, &m);
}
static void send_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t d) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, d); send_req(cidx, oid, op, &m);
}
static void send_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    send_req(cidx, reg, 0, &m);
}

static int setup_client(int cidx, int *peer_fd_out) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sp) == 0);
    pthread_mutex_lock(&g_lock);
    memset(&g_clients[cidx], 0, sizeof(g_clients[cidx]));
    g_clients[cidx].in_use = 1;
    g_clients[cidx].fd = sp[0];
    g_clients[cidx].next_srv_id = WL_SERVER_ID_START;
    obj_set(&g_clients[cidx], 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);
    *peer_fd_out = sp[1];
    return cidx;
}

static void teardown_client(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_mock_env);
    close(peer_fd);
}

static int make_memfd(size_t sz) {
    int fd = (int)syscall(__NR_memfd_create, "wl-hud-test", MFD_CLOEXEC);
    assert(fd >= 0);
    assert(ftruncate(fd, (off_t)sz) == 0);
    return fd;
}

static void create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                          uint32_t w, uint32_t h) {
    send_u32_1(cidx, dmabuf_oid, 1, params_id); /* create_params */
    int fd = make_memfd((size_t)w * h * 4);
    struct msg_buf add = {.n = 0};
    mb_u32(&add, 0); mb_u32(&add, 0); mb_u32(&add, w * 4); mb_u32(&add, 0); mb_u32(&add, 0);
    send_req_fd(cidx, params_id, 1, &add, fd); /* add */
    struct msg_buf ci = {.n = 0};
    mb_u32(&ci, buf_id); mb_i32(&ci, (int32_t)w); mb_i32(&ci, (int32_t)h);
    mb_u32(&ci, 0x34325258U); mb_u32(&ci, 0);
    send_req(cidx, params_id, 3, &ci); /* create_immed */
    send_req(cidx, params_id, 0, NULL); /* destroy params */
}

static void create_shm_buf(int cidx, uint32_t shm_oid, uint32_t pool_id, uint32_t buf_id,
                           uint32_t w, uint32_t h) {
    size_t sz = (size_t)w * h * 4;
    int fd = make_memfd(sz);
    struct msg_buf cp = {.n = 0};
    mb_u32(&cp, pool_id); mb_i32(&cp, (int32_t)sz);
    send_req_fd(cidx, shm_oid, 0, &cp, fd); /* wl_shm.create_pool */
    struct msg_buf cb = {.n = 0};
    mb_u32(&cb, buf_id); mb_i32(&cb, 0); mb_i32(&cb, (int32_t)w);
    mb_i32(&cb, (int32_t)h); mb_i32(&cb, (int32_t)(w * 4)); mb_u32(&cb, 1); /* XRGB8888 */
    send_req(cidx, pool_id, 0, &cb); /* wl_shm_pool.create_buffer */
    send_req(cidx, pool_id, 1, NULL); /* wl_shm_pool.destroy */
}

static void attach_and_commit(int cidx, uint32_t surf_id, uint32_t buf_id) {
    struct msg_buf a = {.n = 0};
    mb_u32(&a, buf_id); mb_i32(&a, 0); mb_i32(&a, 0);
    send_req(cidx, surf_id, 1, &a); /* wl_surface.attach */
    send_req(cidx, surf_id, 6, NULL); /* wl_surface.commit */
}

static void run_pending_ops(void) {
    pthread_mutex_lock(&g_lock);
    drain_pending_surface_ops();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_mock_env);
}

/* --- Helper thread for trylock busy test --- */
struct lock_hold_ctx {
    int locked;
    int release;
};

static void *hold_glock_thread(void *arg) {
    struct lock_hold_ctx *ctx = (struct lock_hold_ctx *)arg;
    pthread_mutex_lock(&g_lock);
    __atomic_store_n(&ctx->locked, 1, __ATOMIC_RELEASE);
    while (!__atomic_load_n(&ctx->release, __ATOMIC_ACQUIRE)) {
        usleep(500);
    }
    pthread_mutex_unlock(&g_lock);
    return NULL;
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;

    int peer_fd = -1;
    int cidx = setup_client(0, &peer_fd);

    /* Bind core globals */
    const uint32_t REG = 2, COMP = 3, SHM = 4, XDG = 5, SUBC = 6, DMABUF = 7;
    send_u32_1(cidx, 1, 1, REG); /* wl_display.get_registry */
    send_bind(cidx, REG, G_COMPOSITOR, "wl_compositor", 4, COMP);
    send_bind(cidx, REG, G_SHM, "wl_shm", 1, SHM);
    send_bind(cidx, REG, G_XDG_BASE, "xdg_wm_base", 3, XDG);
    send_bind(cidx, REG, G_SUBCOMP, "wl_subcompositor", 1, SUBC);
    send_bind(cidx, REG, G_DMABUF, "zwp_linux_dmabuf_v1", 3, DMABUF);

    /* Create toplevel window */
    const uint32_t SURF = 10, XSURF = 11, TL = 12;
    send_u32_1(cidx, COMP, 0, SURF);
    send_u32_2(cidx, XDG, 2, XSURF, SURF);
    send_u32_1(cidx, XSURF, 1, TL);
    send_req(cidx, SURF, 6, NULL); /* initial map commit */

    struct wl_surf *root = surf_get(&g_clients[cidx], SURF);
    assert(root && root->win_idx == 0);
    struct wl_win *w = &g_wins[0];
    int win_id = w->win_id;
    assert(win_id > 0);

    ANativeWindow fake_nw = { .dummy = 1 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, win_id, (jobject)&fake_nw, 1920, 1080, 1920, 1080, 120, 0) == JNI_TRUE);

    /* Create reusable buffers (dmabuf & shm) */
    const uint32_t DMA1 = 20, DMA2 = 21, SHM1 = 22;
    create_dmabuf(cidx, DMABUF, 100, DMA1, 64, 64);
    create_dmabuf(cidx, DMABUF, 101, DMA2, 64, 64);
    create_shm_buf(cidx, SHM, 102, SHM1, 64, 64);

    /* Create desynchronized subsurface on toplevel */
    const uint32_t SUB_SURF = 30, SUB_OBJ = 31;
    send_u32_1(cidx, COMP, 0, SUB_SURF);
    send_u32_3(cidx, SUBC, 1, SUB_OBJ, SUB_SURF, SURF);
    send_req(cidx, SUB_OBJ, 5, NULL); /* wl_subsurface.set_desync */
    send_req(cidx, SURF, 6, NULL);    /* commit parent so stack is active */

    /* === TEST 1: Zero-write when disabled === */
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);
    attach_and_commit(cidx, SURF, DMA1);     /* immediate dmabuf */
    g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA2);     /* queued in mailbox */
    g_stub_present_try_rc = 1;
    run_pending_ops();                       /* mailbox drain */
    attach_and_commit(cidx, SURF, SHM1);     /* SC_SHM */
    g_stub_has_sc = 0;
    attach_and_commit(cidx, SURF, SHM1);     /* CPU_SHM */
    assert(g_cnt_cpu_shm == 1);
    g_stub_has_sc = 1;
    attach_and_commit(cidx, SUB_SURF, DMA1); /* subsurface dmabuf */
    attach_and_commit(cidx, SUB_SURF, SHM1); /* subsurface SC_SHM */

    assert(w->hud_top_frames == 0U);
    assert(w->hud_sub_frames == 0U);
    assert(w->hud_mode_flags == 0U);
    jlong st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(st > 0);
    assert(unpack_top_frames(st) == 0U);
    assert(unpack_sub_frames(st) == 0U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_bit(st, 58) == 0);
    assert(unpack_bit(st, 62) == 1);
    assert(unpack_bit(st, 63) == 0);

    /* === TEST 2: Enable HUD (0->1) + dmabuf immediate + mailbox coalesce/drain + BUSY/ABORTED/set_rect excluded === */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 1);

    /* 2 immediate dmabuf presents */
    attach_and_commit(cidx, SURF, DMA1);
    attach_and_commit(cidx, SURF, DMA2);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* BUSY enters mailbox + second frame coalesces in mailbox: neither counted */
    g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA1);
    attach_and_commit(cidx, SURF, DMA2);
    assert(w->mb_buf != NULL);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Mailbox drain returning ABORTED: NOT counted */
    g_stub_present_try_rc = WLGPU_PRESENT_ABORTED;
    g_stub_present_rect_rc = WLGPU_PRESENT_ABORTED;
    run_pending_ops();
    assert(w->mb_buf == NULL);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Immediate dmabuf returning ABORTED: NOT counted */
    attach_and_commit(cidx, SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Queue in mailbox via BUSY, then drain with rc == 1 -> counted as DMABUF */
    g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA1);
    assert(w->mb_buf != NULL);
    g_stub_present_try_rc = 1;
    g_stub_present_rect_rc = 1;
    run_pending_ops();
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 3U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Geometry-only restack (wlgpu_win_set_rect) must NOT count as a frame */
    int sr_before = g_cnt_set_rect;
    struct msg_buf gm = {.n = 0};
    mb_i32(&gm, 10); mb_i32(&gm, 10); mb_i32(&gm, 800); mb_i32(&gm, 600);
    send_req(cidx, XSURF, 3, &gm); /* xdg_surface.set_window_geometry */
    send_req(cidx, SURF, 6, NULL); /* commit without buffer -> restack_and_sync_tree */
    assert(g_cnt_set_rect > sr_before);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 3U);

    /* === TEST 3: Non-sticky mode switches (DMABUF -> SC_SHM -> CPU_SHM -> DMABUF) === */
    g_stub_has_sc = 1;
    g_stub_present_shm_rc = 1;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 4U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_SC_SHM);

    /* SC_SHM ABORTED does not increment */
    g_stub_present_shm_rc = WLGPU_PRESENT_ABORTED;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 4U);
    g_stub_present_shm_rc = 1;

    /* Switch to CPU_SHM (wlgpu_has_sc() == 0) */
    g_stub_has_sc = 0;
    g_stub_cpu_shm_rc = 1;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 5U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_CPU_SHM);

    /* CPU_SHM ABORTED does not increment */
    g_stub_cpu_shm_rc = WLGPU_PRESENT_ABORTED;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 5U);
    g_stub_cpu_shm_rc = 1;

    /* Switch back to DMABUF */
    g_stub_has_sc = 1;
    attach_and_commit(cidx, SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* === TEST 4: Subsurface dmabuf & SC_SHM counted; ABORTED, popup & popup-subsurface excluded === */
    attach_and_commit(cidx, SUB_SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);
    assert(unpack_sub_frames(st) == 1U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_DMABUF);
    assert(unpack_bit(st, 58) == 1);

    /* Subsurface non-sticky switch DMABUF -> SC_SHM */
    attach_and_commit(cidx, SUB_SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);
    assert(unpack_sub_frames(st) == 2U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_SC_SHM);

    /* Subsurface ABORTED excluded (mode stays SC_SHM) */
    g_stub_present_rect_rc = WLGPU_PRESENT_ABORTED;
    attach_and_commit(cidx, SUB_SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_sub_frames(st) == 2U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_SC_SHM);
    g_stub_present_rect_rc = 1;

    /* Popup & popup-subsurface excluded */
    const uint32_t POS = 40, POP_SURF = 41, POP_XSURF = 42, POP_OBJ = 43;
    const uint32_t POP_SUB_SURF = 44, POP_SUB_OBJ = 45;
    send_u32_1(cidx, XDG, 1, POS); /* create_positioner */
    {
        struct msg_buf pm = {.n = 0};
        mb_i32(&pm, 200); mb_i32(&pm, 150);
        send_req(cidx, POS, 1, &pm); /* set_size */
        pm.n = 0;
        mb_i32(&pm, 0); mb_i32(&pm, 0); mb_i32(&pm, 100); mb_i32(&pm, 40);
        send_req(cidx, POS, 2, &pm); /* set_anchor_rect */
    }
    send_u32_1(cidx, COMP, 0, POP_SURF);
    send_u32_2(cidx, XDG, 2, POP_XSURF, POP_SURF);
    send_u32_3(cidx, POP_XSURF, 2, POP_OBJ, XSURF, POS); /* get_popup */
    send_req(cidx, POP_SURF, 6, NULL); /* initial map commit */
    struct wl_surf *psurf = surf_get(&g_clients[cidx], POP_SURF);
    assert(psurf && psurf->popup_idx >= 0);
    int popup_id = g_popups[psurf->popup_idx].popup_id;
    ANativeWindow fake_pop_nw = { .dummy = 2 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
        &g_mock_env, g_cls, popup_id, (jobject)&fake_pop_nw, 200, 150) == JNI_TRUE);

    /* Popup presents dmabuf & SHM -> must NOT affect host toplevel counters */
    attach_and_commit(cidx, POP_SURF, DMA1);
    attach_and_commit(cidx, POP_SURF, SHM1);

    /* Desync subsurface parented to popup -> must NOT affect host toplevel counters */
    send_u32_1(cidx, COMP, 0, POP_SUB_SURF);
    send_u32_3(cidx, SUBC, 1, POP_SUB_OBJ, POP_SUB_SURF, POP_SURF);
    send_req(cidx, POP_SUB_OBJ, 5, NULL); /* set_desync */
    send_req(cidx, POP_SURF, 6, NULL);
    attach_and_commit(cidx, POP_SUB_SURF, DMA1);
    attach_and_commit(cidx, POP_SUB_SURF, SHM1);

    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);
    assert(unpack_sub_frames(st) == 2U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_SC_SHM);

    /* === TEST 5: wlgpu_has_sync_fd() bitmask states & capability bits === */
    /* 5a. sync_fd = 0 (unsupported) */
    g_stub_available = 1; g_stub_has_ubwc = 1; g_stub_has_sc = 1;
    g_stub_sync_fd = 0;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 52) == 1 && unpack_bit(st, 53) == 1 && unpack_bit(st, 57) == 1);
    assert(unpack_bit(st, 54) == 0 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) == 0);

    /* 5b. sync_fd = WLGPU_SYNC_FD_CAP (probing / unknown export state) */
    g_stub_sync_fd = WLGPU_SYNC_FD_CAP;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5c. sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK */
    g_stub_sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 1 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5d. sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_POLL_FALLBK */
    g_stub_sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_POLL_FALLBK;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 1);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5e. GPU unavailable, SC unavailable */
    g_stub_available = 0; g_stub_has_sc = 0;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 52) == 0 && unpack_bit(st, 53) == 0 && unpack_bit(st, 54) == 0
        && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0 && unpack_bit(st, 57) == 0);
    g_stub_available = 1; g_stub_has_sc = 1;
    g_stub_sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;

    /* === TEST 6: trylock busy returns -1L without blocking === */
    struct lock_hold_ctx lctx = { .locked = 0, .release = 0 };
    pthread_t th;
    assert(pthread_create(&th, NULL, hold_glock_thread, &lctx) == 0);
    while (!__atomic_load_n(&lctx.locked, __ATOMIC_ACQUIRE)) usleep(200);
    jlong busy = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(busy == (jlong)-1);
    __atomic_store_n(&lctx.release, 1, __ATOMIC_RELEASE);
    pthread_join(th, NULL);

    /* === TEST 7: Invalid / destroyed winId returns 0L === */
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, 0) == (jlong)0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, -7) == (jlong)0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, 99999) == (jlong)0);

    /* Destroy window 1 -> returns 0L */
    send_req(cidx, TL, 0, NULL); /* xdg_toplevel.destroy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id) == (jlong)0);

    /* === TEST 8: Slot reuse zeroing & 0->1 mode clear & nativeStop disable === */
    const uint32_t SURF2 = 60, XSURF2 = 61, TL2 = 62;
    send_u32_1(cidx, COMP, 0, SURF2);
    send_u32_2(cidx, XDG, 2, XSURF2, SURF2);
    send_u32_1(cidx, XSURF2, 1, TL2);
    send_req(cidx, SURF2, 6, NULL);
    struct wl_surf *root2 = surf_get(&g_clients[cidx], SURF2);
    assert(root2 && root2->win_idx == 0); /* reused g_wins[0]! */
    int win2_id = g_wins[0].win_id;
    assert(win2_id != win_id);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(st > 0);
    assert(unpack_top_frames(st) == 0U);
    assert(unpack_sub_frames(st) == 0U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, win2_id, (jobject)&fake_nw, 1920, 1080, 1920, 1080, 120, 0) == JNI_TRUE);
    attach_and_commit(cidx, SURF2, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U && unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* 1->1 setHudEnabled(true) MUST NOT clear mode bits */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Disable (1->0): commits while disabled do NOT mutate counters or mode bits */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_FALSE);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);
    attach_and_commit(cidx, SURF2, SHM1);
    attach_and_commit(cidx, SURF2, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Re-enable (0->1): clears stale hud_mode_flags on live windows */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_bit(st, 58) == 0);

    /* nativeStop() resets g_hud_enabled to 0 */
    Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, g_cls);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);

    teardown_client(cidx, peer_fd);
    printf("wl_hud_test: all checks passed\n");
    return 0;
}
