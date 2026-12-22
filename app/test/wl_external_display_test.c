/*
 * Comprehensive host unit test for Step 2 / S2-1 External Display compositor support:
 *   1. Dynamic single wl_output hot-update (v4/v2/v1 wire broadcast, mixed scale, unhosted surfaces, no-op storm guard)
 *   2. 10-site zero-CB_VSYNC isolation for WIN_FLAG_EXTERNAL_VSYNC + Display-0 isolation + lazy wlgpu_win sync
 *   3. External VSync pacing, hardware latch, anti-spin floor, dynamic refresh rate clamping, idle -1 poll timeout
 *   4. nativeDetachSurfaceIfMatch ownership race guard + Phase-1 unlock race
 *   5. Phone 3x <-> 4K 1080p@fit projection round trip
 *   6. Mouse capture + locked/confined pointer + cross-DPI window switch + hover-fallback hardware cursor sync
 *   7. Real eventfd wakeup & lock ordering (on_tx_complete binder thread vs g_lock held)
 */
#include "wlbridge_priv.h"
#include <assert.h>
#include <math.h>

/* --- Instrumented wlgpu stubs (assert g_lock unlocked & emulate leaf gw->lock) --- */

struct wlgpu_buf {
    int magic;
    int fd;
    uint32_t w, h;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    pthread_mutex_t lock;
    uint32_t detach_gen;
    int destroyed;
    int attached;
    int ext_vsync;
    int ext_wake;
    uint32_t tx_done_seq;
    uint64_t tx_done_us;
};

static void assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

static int g_stub_has_sc = 1;
static int g_stub_available = 1;
static void (*g_stub_wake_cb)(void) = NULL;

static int g_live_gws = 0;
static int g_live_gbufs = 0;
static int g_cnt_present_rgba = 0;
static int g_cnt_cursor_move = 0;
static int g_cnt_present_shm = 0;
static int g_cnt_present_rect = 0;
static int g_cnt_detach = 0;
static int g_cnt_destroy = 0;

struct call_rec {
    struct wlgpu_win *gw;
    ANativeWindow *nw;
    int32_t dx, dy, dw, dh, z;
    int visible;
    float hz;
};

static struct call_rec g_last_move;
static struct call_rec g_last_rgba;
static struct call_rec g_last_shm;
static struct call_rec g_last_rect;

typedef void (*detach_hook_fn)(struct wlgpu_win *gw);
static detach_hook_fn g_detach_hook = NULL;

int wlgpu_init(const char *p) { (void)p; return 1; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return g_stub_available; }
int wlgpu_has_ubwc(void) { return 0; }
int wlgpu_has_sc(void) { return g_stub_has_sc; }
int wlgpu_has_sync_fd(void) { return g_stub_available ? 1 : 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { __atomic_store_n(&g_stub_wake_cb, cb, __ATOMIC_RELEASE); }
void wlgpu_wait_idle(void) { assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)o; (void)s; (void)f; (void)m;
    assert_glock_unlocked("wlgpu_import_dmabuf");
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = 0x45585442;
    b->fd = fd;
    b->w = w;
    b->h = h;
    __atomic_fetch_add(&g_live_gbufs, 1, __ATOMIC_RELAXED);
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == 0x45585442);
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
    pthread_mutex_init(&gw->lock, NULL);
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
        pthread_mutex_destroy(&gw->lock);
        pthread_mutex_destroy(&gw->op_lock);
        free(gw);
        __atomic_fetch_sub(&g_live_gws, 1, __ATOMIC_RELAXED);
    }
}

uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *gw) {
    if (!gw) return 0U;
    pthread_mutex_lock(&gw->lock);
    uint32_t gen = __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    pthread_mutex_unlock(&gw->lock);
    return gen;
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}

void wlgpu_win_set_tx_wake(struct wlgpu_win *gw, int ext_vsync, int wake) {
    if (!gw) return;
    pthread_mutex_lock(&gw->lock);
    gw->ext_vsync = ext_vsync ? 1 : 0;
    gw->ext_wake = (ext_vsync && wake) ? 1 : 0;
    pthread_mutex_unlock(&gw->lock);
}

uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *gw, uint64_t *out_us) {
    if (!gw) {
        if (out_us) *out_us = 0;
        return 0U;
    }
    struct wlgpu_win *w = (struct wlgpu_win *)gw;
    pthread_mutex_lock(&w->lock);
    uint32_t seq = w->tx_done_seq;
    if (out_us) *out_us = w->tx_done_us;
    pthread_mutex_unlock(&w->lock);
    return seq;
}

/* Simulates SurfaceFlinger binder on_tx_complete: strictly leaf gw->lock ONLY, then g_wake_cb() unlocked. */
static void stub_simulate_tx_complete(struct wlgpu_win *gw, uint64_t latch_us) {
    assert(gw != NULL);
    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    if (!gw->destroyed) {
        gw->tx_done_us = latch_us;
        gw->tx_done_seq++;
        if (gw->ext_wake) {
            gw->ext_wake = 0;
            do_wake = 1;
        }
    }
    pthread_mutex_unlock(&gw->lock);
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_stub_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
}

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

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b;
    assert_glock_unlocked("wlgpu_present_rect");
    if (out_done_fd) *out_done_fd = -1;
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_rect++;
    g_last_rect = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1, .hz = hz
    };
    gw->attached = 1;
    wlgpu_win_unlock_op(gw);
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
    (void)opaque; (void)src_base; (void)src_stride; (void)bw; (void)bh;
    (void)sx; (void)sy; (void)sw; (void)sh;
    assert_glock_unlocked("wlgpu_present_shm");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_shm++;
    g_last_shm = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1, .hz = hz
    };
    gw->attached = 1;
    wlgpu_win_unlock_op(gw);
    return 1;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    (void)rgba; (void)w_px; (void)h_px;
    assert_glock_unlocked("wlgpu_present_rgba");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    g_cnt_present_rgba++;
    g_last_rgba = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1
    };
    gw->attached = 1;
    wlgpu_win_unlock_op(gw);
    return 1;
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, int visible) {
    assert_glock_unlocked("wlgpu_cursor_move");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return;
    g_cnt_cursor_move++;
    g_last_move = (struct call_rec){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    wlgpu_win_unlock_op(gw);
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    (void)nw; (void)dx; (void)dy; (void)dw; (void)dh; (void)z; (void)visible;
    assert_glock_unlocked("wlgpu_win_set_rect");
    if (!wlgpu_win_lock_op(gw, expected_gen)) return;
    wlgpu_win_unlock_op(gw);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    if (g_detach_hook) {
        detach_hook_fn fn = g_detach_hook;
        g_detach_hook = NULL;
        fn(gw);
    }
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
    pthread_mutex_lock(&gw->lock);
    gw->attached = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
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
    pthread_mutex_lock(&gw->lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    gw->attached = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    g_cnt_destroy++;
    pthread_mutex_unlock(&gw->op_lock);
    wlgpu_win_unref(gw);
}

/* --- JNI exports under test --- */
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint, jint, jint, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(JNIEnv *, jclass, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
    JNIEnv *, jclass, jint, jobject);
extern void Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
    JNIEnv *, jclass, jint, jint, jint, jint, jint, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(
    JNIEnv *, jclass, jint, jfloat);
extern void Java_today_honkai_oronix_WaylandServer_nativeVsync(JNIEnv *, jclass, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointer(
    JNIEnv *, jclass, jint, jint, jint, jint, jfloat, jfloat, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
    JNIEnv *, jclass, jint, jfloat, jfloat, jlong);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(JNIEnv *, jclass, jint, jboolean);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(
    JNIEnv *, jclass, jint, jint, jfloat, jfloat);

/* --- Mock JNI environment --- */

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

static const struct JNINativeInterface_ g_mock_jni_vtable = {
    .CallStaticVoidMethod = mock_call_static_void,
    .NewStringUTF = mock_new_str,
    .DeleteLocalRef = mock_del_ref,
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
    for (;;) {
        ssize_t n = recv(peer_fd, buf, sizeof(buf), MSG_DONTWAIT);
        if (n <= 0) break;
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
}

static int find_ev(uint32_t obj, uint16_t op) {
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) return i;
    }
    return -1;
}

static int find_last_ev(uint32_t obj, uint16_t op) {
    for (int i = g_nevs - 1; i >= 0; i--) {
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

static void send_bind(int cidx, uint32_t reg_id, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    send_req(cidx, reg_id, 0, &m);
}

static void send_attach_commit(int cidx, uint32_t sid, uint32_t bid) {
    struct msg_buf a = {.n = 0};
    mb_u32(&a, bid); mb_i32(&a, 0); mb_i32(&a, 0);
    send_req(cidx, sid, 1, &a); /* wl_surface.attach */
    send_req(cidx, sid, 6, NULL); /* wl_surface.commit */
}

static void send_set_cursor(int cidx, uint32_t ptr_id, uint32_t ser, uint32_t sid, int32_t hx, int32_t hy) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, ser); mb_u32(&m, sid); mb_i32(&m, hx); mb_i32(&m, hy);
    send_req(cidx, ptr_id, 0, &m);
}

static void create_shm_buf(int cidx, uint32_t pool_id, uint32_t buf_id,
                           uint32_t w, uint32_t h, uint32_t fmt, uint32_t pixel) {
    size_t sz = (size_t)w * (size_t)h * 4;
    int fd = (int)syscall(__NR_memfd_create, "ext-test-shm", MFD_CLOEXEC);
    assert(fd >= 0);
    assert(ftruncate(fd, (off_t)sz) == 0);
    uint32_t *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(p != MAP_FAILED);
    for (size_t i = 0; i < (size_t)w * (size_t)h; i++) p[i] = pixel;
    munmap(p, sz);

    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    pthread_mutex_unlock(&g_lock);

    struct msg_buf cp = {.n = 0};
    mb_u32(&cp, pool_id); mb_i32(&cp, (int32_t)sz);
    send_req(cidx, 4, 0, &cp); /* wl_shm.create_pool */

    struct msg_buf cb = {.n = 0};
    mb_u32(&cb, buf_id); mb_i32(&cb, 0); mb_i32(&cb, (int32_t)w);
    mb_i32(&cb, (int32_t)h); mb_i32(&cb, (int32_t)(w * 4)); mb_u32(&cb, fmt);
    send_req(cidx, pool_id, 0, &cb); /* wl_shm_pool.create_buffer */
}

static void create_dmabuf_buf(int cidx, uint32_t dmabuf_mgr_id, uint32_t params_id,
                              uint32_t buf_id, uint32_t w, uint32_t h) {
    int fd = (int)syscall(__NR_memfd_create, "ext-test-dma", MFD_CLOEXEC);
    assert(fd >= 0);
    send_u32_1(cidx, dmabuf_mgr_id, 1, params_id); /* create_params */
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    c->in_fds[c->in_nfds++] = fd;
    pthread_mutex_unlock(&g_lock);
    struct msg_buf add = {.n = 0};
    mb_u32(&add, 0); mb_u32(&add, 0); mb_u32(&add, w * 4); mb_u32(&add, 0); mb_u32(&add, 0);
    send_req(cidx, params_id, 1, &add); /* add */
    struct msg_buf ci = {.n = 0};
    mb_u32(&ci, buf_id); mb_i32(&ci, (int32_t)w); mb_i32(&ci, (int32_t)h);
    mb_u32(&ci, 0x34325258U); mb_u32(&ci, 0);
    send_req(cidx, params_id, 3, &ci); /* create_immed */
    send_req(cidx, params_id, 0, NULL); /* destroy params */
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
    int wfd = __atomic_exchange_n(&g_wake_fd, -1, __ATOMIC_ACQ_REL);
    if (wfd >= 0) close(wfd);
    g_disp_w = 1920; g_disp_h = 1080; g_disp_mm_w = 240; g_disp_mm_h = 150;
    g_disp_scale120 = 120; g_disp_refresh_mhz = 60000;
    g_next_win_id = 1; g_next_popup_id = 1; g_popup_order = 1;
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();

    g_stub_has_sc = 1;
    g_stub_available = 1;
    wlgpu_set_wake_cb(NULL);
    g_detach_hook = NULL;
    g_cnt_present_rgba = g_cnt_cursor_move = g_cnt_present_shm = 0;
    g_cnt_present_rect = g_cnt_detach = g_cnt_destroy = 0;
    g_cb_vsync_cnt = g_cb_vsync_last_wid = 0;
    memset(&g_last_move, 0, sizeof(g_last_move));
    memset(&g_last_rgba, 0, sizeof(g_last_rgba));
    memset(&g_last_shm, 0, sizeof(g_last_shm));
    memset(&g_last_rect, 0, sizeof(g_last_rect));
    clear_evs();
}

/* Standard client object IDs:
 *  2=registry, 3=compositor(v6), 4=shm, 5=xdg_base(v3), 6=subcomp, 7=seat(v5),
 *  8=pointer(v5), 9=output(out_ver), 10=frac_mgr, 11=viewporter, 12=rel_mgr,
 *  13=rel_ptr, 14=ptr_constr, 15=dmabuf_mgr
 */
static int setup_base_client(int cidx, uint32_t out_ver) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sp) == 0);
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    memset(c, 0, sizeof(*c));
    c->in_use = 1;
    c->fd = sp[0];
    c->next_srv_id = WL_SERVER_ID_START;
    obj_set(c, 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_SHM, "wl_shm", 1, 4);
    send_bind(cidx, 2, G_XDG_BASE, "xdg_wm_base", 3, 5);
    send_bind(cidx, 2, G_SUBCOMP, "wl_subcompositor", 1, 6);
    send_bind(cidx, 2, G_SEAT, "wl_seat", 5, 7);
    send_u32_1(cidx, 7, 0, 8); /* get_pointer(8) */
    if (out_ver > 0) send_bind(cidx, 2, G_OUTPUT, "wl_output", out_ver, 9);
    send_bind(cidx, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 10);
    send_bind(cidx, 2, G_VIEWPORTER, "wp_viewporter", 1, 11);
    send_bind(cidx, 2, G_REL_PTR, "zwp_relative_pointer_manager_v1", 1, 12);
    send_u32_2(cidx, 12, 1, 13, 8); /* get_relative_pointer(13, 8) */
    send_bind(cidx, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 14);
    if (g_stub_available) send_bind(cidx, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 3, 15);
    return sp[1];
}

static int create_toplevel_win(int cidx, uint32_t surf_id, uint32_t xdg_id, uint32_t top_id, uint32_t frac_id) {
    send_u32_1(cidx, 3, 0, surf_id);         /* create_surface */
    send_u32_2(cidx, 5, 2, xdg_id, surf_id); /* get_xdg_surface */
    send_u32_1(cidx, xdg_id, 1, top_id);     /* get_toplevel */
    if (frac_id) send_u32_2(cidx, 10, 1, frac_id, surf_id);
    send_req(cidx, surf_id, 6, NULL);        /* initial commit -> mapped */
    drain_cbs(&g_mock_env);
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->win_idx >= 0);
    int wid = g_wins[s->win_idx].win_id;
    pthread_mutex_unlock(&g_lock);
    return wid;
}

static int create_popup_on(int cidx, uint32_t parent_xdg_id, uint32_t pos_id,
                           uint32_t surf_id, uint32_t xdg_id, uint32_t pop_id,
                           int32_t w, int32_t h) {
    send_u32_1(cidx, 5, 1, pos_id); /* create_positioner */
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, w); mb_i32(&m, h);
        send_req(cidx, pos_id, 1, &m); /* set_size */
    }
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 10); mb_i32(&m, 10); mb_i32(&m, 20); mb_i32(&m, 20);
        send_req(cidx, pos_id, 2, &m); /* set_anchor_rect */
    }
    send_u32_1(cidx, 3, 0, surf_id);
    send_u32_2(cidx, 5, 2, xdg_id, surf_id);
    send_u32_3(cidx, xdg_id, 2, pop_id, parent_xdg_id, pos_id);
    send_req(cidx, surf_id, 6, NULL); /* initial commit -> mapped */
    drain_cbs(&g_mock_env);
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->popup_idx >= 0);
    int pid = g_popups[s->popup_idx].popup_id;
    pthread_mutex_unlock(&g_lock);
    return pid;
}

/* ============================================================================
 * Suite 1: Dynamic single wl_output hot-update (v4/v2/v1, mixed scale, no-op)
 * ============================================================================ */
static void test_suite1_output_hot_update(void) {
    reset_server_state();
    ANativeWindow nw1 = {1}, nw2 = {2}, nw3 = {3};

    /* Client 0: wl_output v4, no windows, one unhosted scaled surface + one untouched fresh surface */
    int fd0 = setup_base_client(0, 4);
    /* Verify initial bind sent geometry(0), mode(1), name(4), description(5), scale(3), done(2) */
    clear_evs();
    drain_client_out(0, fd0);
    assert(count_ev(9, 0) == 1 && count_ev(9, 1) == 1);
    assert(count_ev(9, 4) == 1 && count_ev(9, 5) == 1);
    assert(count_ev(9, 3) == 1 && count_ev(9, 2) == 1);

    send_u32_1(0, 3, 0, 50);     /* unhosted surface with fractional scale */
    send_u32_2(0, 10, 1, 51, 50);
    send_u32_1(0, 3, 0, 52);     /* untouched unhosted surface (last_frac_scale==0 && last_pref_scale==0) */

    /* Client 1: wl_output v2, 1 hosted window at scale 240 (agreed = 2) */
    int fd1 = setup_base_client(1, 2);
    int w1 = create_toplevel_win(1, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w1, (jobject)&nw1, 1920, 1080, 1920, 1080, 240, 0) == JNI_TRUE);

    /* Client 2: wl_output v1 */
    int fd2 = setup_base_client(2, 1);

    /* Client 3: wl_output v4, 2 windows with MIXED scales (120 vs 360 -> agreed == 0) */
    int fd3 = setup_base_client(3, 4);
    int w3a = create_toplevel_win(3, 20, 21, 22, 23);
    int w3b = create_toplevel_win(3, 30, 31, 32, 33);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w3a, (jobject)&nw2, 1920, 1080, 1920, 1080, 120, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w3b, (jobject)&nw3, 1200, 900, 1200, 900, 360, 0) == JNI_TRUE);
    pthread_mutex_lock(&g_lock);
    assert(client_agreed_output_scale(&g_clients[3]) == 0);
    g_clients[3].last_output_scale = 7; /* sentinel to verify preservation when agreed == 0 */
    pthread_mutex_unlock(&g_lock);

    /* Flush all initial setup events */
    drain_client_out(0, fd0); drain_client_out(1, fd1);
    drain_client_out(2, fd2); drain_client_out(3, fd3);

    /* Invalid dimensions (w <= 0 || h <= 0) rejected immediately without broadcasting */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 0, 1080, 300, 200, 240, 60000);
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 1920, -5, 300, 200, 240, 60000);
    drain_client_out(0, fd0);
    assert(g_nevs == 0 && g_disp_w == 1920 && g_disp_h == 1080);

    /* Normalization: mmW<=0->240, mmH<=0->150, scale<120->120, refresh<=0->60000 -> matches current -> no-op! */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 1920, 1080, 0, -1, 60, 0);
    drain_client_out(0, fd0);
    assert(g_nevs == 0);

    /* Hot-update to 4K 2x @ 60Hz (mm=600x340, scale120=240, refresh=60000) */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 3840, 2160, 600, 340, 240, 60000);
    assert(g_disp_w == 3840 && g_disp_h == 2160 && g_disp_mm_w == 600 && g_disp_mm_h == 340);
    assert(g_disp_scale120 == 240 && g_disp_refresh_mhz == 60000);

    /* Client 0 (v4): geometry, mode, scale(2), done; ZERO name/description; unhosted s50 gets scale, s52 gets ZERO */
    clear_evs();
    drain_client_out(0, fd0);
    assert(count_ev(9, 0) == 1 && count_ev(9, 1) == 1);
    assert(count_ev(9, 4) == 0 && count_ev(9, 5) == 0);
    assert(count_ev(9, 3) == 1 && count_ev(9, 2) == 1);
    int gi = find_ev(9, 0);
    assert((int32_t)g_evs[gi].args[2] == 600 && (int32_t)g_evs[gi].args[3] == 340);
    int mi = find_ev(9, 1);
    assert(g_evs[mi].args[0] == 3U && (int32_t)g_evs[mi].args[1] == 3840 &&
           (int32_t)g_evs[mi].args[2] == 2160 && (int32_t)g_evs[mi].args[3] == 60000);
    int si = find_ev(9, 3);
    assert((int32_t)g_evs[si].args[0] == 2);
    assert(find_ev(9, 2) > si); /* done comes AFTER scale */
    int fi = find_ev(51, 0); /* wp_fractional_scale_v1.preferred_scale on unhosted s50 */
    assert(fi >= 0 && g_evs[fi].args[0] == 240U);
    int pi = find_ev(50, 2); /* wl_surface.preferred_buffer_scale on unhosted s50 */
    assert(pi >= 0 && (int32_t)g_evs[pi].args[0] == 2);
    assert(count_ev(52, 2) == 0); /* untouched s52 NOT spammed */

    /* Client 1 (v2): geometry, mode, scale(2), done; hosted surface s20 NOT re-sent frac scale */
    clear_evs();
    drain_client_out(1, fd1);
    assert(count_ev(9, 0) == 1 && count_ev(9, 1) == 1);
    assert(count_ev(9, 3) == 1 && count_ev(9, 2) == 1);
    assert(count_ev(9, 4) == 0 && count_ev(9, 5) == 0);
    assert(count_ev(23, 0) == 0 && count_ev(20, 2) == 0);

    /* Client 2 (v1): ONLY geometry & mode; NEVER scale or done */
    clear_evs();
    drain_client_out(2, fd2);
    assert(count_ev(9, 0) == 1 && count_ev(9, 1) == 1);
    assert(count_ev(9, 2) == 0 && count_ev(9, 3) == 0 && count_ev(9, 4) == 0 && count_ev(9, 5) == 0);

    /* Client 3 (v4 mixed scale): geometry, mode, done; ZERO scale; last_output_scale preserved! */
    clear_evs();
    drain_client_out(3, fd3);
    assert(count_ev(9, 0) == 1 && count_ev(9, 1) == 1);
    assert(count_ev(9, 3) == 0 && count_ev(9, 2) == 1);
    assert(count_ev(9, 4) == 0 && count_ev(9, 5) == 0);
    assert(g_clients[3].last_output_scale == 7);

    /* No-op storm guard: identical 6 values emit ZERO events */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 3840, 2160, 600, 340, 240, 60000);
    drain_client_out(0, fd0); drain_client_out(1, fd1);
    drain_client_out(2, fd2); drain_client_out(3, fd3);
    assert(g_nevs == 0);

    /* Refresh-only update (scale unchanged): broadcasts output, zero unhosted surface scale events */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(&g_mock_env, g_cls, 3840, 2160, 600, 340, 240, 120000);
    drain_client_out(0, fd0);
    assert(count_ev(9, 1) == 1 && (int32_t)g_evs[find_ev(9, 1)].args[3] == 120000);
    assert(count_ev(51, 0) == 0 && count_ev(50, 2) == 0);

    close(fd0); close(fd1); close(fd2); close(fd3);
    printf("  [PASS] Suite 1: wl_output hot-update (v4/v2/v1, mixed scale, unhosted surf, no-op)\n");
}

/* ============================================================================
 * Suite 2: 10-site zero-CB_VSYNC isolation + Display-0 separation + lazy gpu sync
 * ============================================================================ */
static void test_suite2_zero_cb_vsync_all_10_sites(void) {
    reset_server_state();
    ANativeWindow nw_ext = {1}, nw_ext2 = {2}, nw_d0 = {3}, nw_pop_legacy = {4};
    int fd = setup_base_client(0, 4);
    int w_ext = create_toplevel_win(0, 20, 21, 22, 23);

    /* Attach w_ext with WIN_FLAG_EXTERNAL_VSYNC */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_ext, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    struct wl_win *we = find_win(w_ext);
    assert(we && we->external_vsync == 1);

    /* Lazy wlgpu_win sync on SHM toplevel commit + Site 1: toplevel commit with frame_cb */
    create_shm_buf(0, 200, 201, 64, 64, 0, 0xFF112233U);
    send_u32_1(0, 20, 3, 501); /* wl_surface.frame(501) */
    send_attach_commit(0, 20, 201);
    run_pending();
    assert(we->gpu != NULL && we->gpu->ext_vsync == 1 && we->gpu->ext_wake == 1);
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* nativeVsync on external window is strict no-op */
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, w_ext, 7777);
    drain_client_out(0, fd);
    assert(find_ev(501, 0) < 0);
    we->ext_vsync_armed = 0;

    /* Lazy wlgpu_win sync on dmabuf toplevel commit as well (fresh window) */
    int w_dma = create_toplevel_win(0, 25, 26, 27, 28);
    ANativeWindow nw_dma = {5};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_dma, (jobject)&nw_dma, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    create_dmabuf_buf(0, 15, 210, 211, 64, 64);
    send_attach_commit(0, 25, 211);
    run_pending();
    struct wl_win *wd = find_win(w_dma);
    assert(wd && wd->gpu != NULL && wd->gpu->ext_vsync == 1);
    send_req(0, 27, 0, NULL); /* destroy w_dma */
    run_pending();

    /* Site 2: popup commit with frame_cb (parent-SC mode) */
    (void)create_popup_on(0, 21, 30, 31, 32, 33, 200, 120);
    send_u32_1(0, 31, 3, 502);
    send_req(0, 31, 6, NULL);
    run_pending();
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);
    we->ext_vsync_armed = 0;

    /* Site 3: desync subsurface commit with frame_cb */
    send_u32_1(0, 3, 0, 40);
    send_u32_3(0, 6, 1, 41, 40, 20); /* get_subsurface(41, 40, parent=20) */
    send_req(0, 41, 5, NULL);        /* set_desync */
    send_req(0, 20, 6, NULL);        /* parent commit updates c_stack */
    send_u32_1(0, 40, 3, 503);
    send_req(0, 40, 6, NULL);
    run_pending();
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);
    we->ext_vsync_armed = 0;

    /* Site 4: sync subsurface cached frame_cb applied on parent commit (wl_subsurface.c) */
    send_u32_1(0, 3, 0, 42);
    send_u32_3(0, 6, 1, 43, 42, 20); /* default sync=1 */
    send_u32_1(0, 42, 3, 504);
    send_req(0, 42, 6, NULL);        /* cached */
    send_req(0, 20, 6, NULL);        /* parent commit applies cached frame_cb */
    run_pending();
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);
    we->ext_vsync_armed = 0;

    /* Site 5: cursor_commit_surface with frame_cb (wl_cursor.c) */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, w_ext, JNI_TRUE);
    run_pending();
    uint32_t enter_ser = g_clients[0].ptr_enter_serial;
    assert(enter_ser != 0);
    send_u32_1(0, 3, 0, 60); /* cursor surface */
    send_set_cursor(0, 8, enter_ser, 60, 0, 0);
    send_u32_1(0, 60, 3, 505);
    send_attach_commit(0, 60, 201);
    run_pending();
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);
    we->ext_vsync_armed = 0;

    /* Site 6: wl_pointer.set_cursor when cursor surface already has committed_frame_cb (wl_dispatch.c) */
    send_set_cursor(0, 8, enter_ser, 60, 1, 1);
    run_pending();
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* Sites 7, 8, 9: nativeAttachSurface checking root subsurface tree, popup tree, and cursor */
    /* Clear root's own committed_frame_cb so ONLY child subsurface 40 has committed_frame_cb! */
    pthread_mutex_lock(&g_lock);
    surf_get(&g_clients[0], 20)->committed_frame_cb = 0;
    surf_get(&g_clients[0], 31)->committed_frame_cb = 0;
    surf_get(&g_clients[0], 60)->committed_frame_cb = 0;
    assert(surf_get(&g_clients[0], 40)->committed_frame_cb == 503);
    pthread_mutex_unlock(&g_lock);

    /* Site 7: root subsurface tree has 503 -> arms external vsync, zero CB_VSYNC */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_ext, (jobject)&nw_ext2, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* Site 8: ONLY popup subsurface tree has committed_frame_cb -> arms external vsync, zero CB_VSYNC */
    send_u32_1(0, 3, 0, 44);
    send_u32_3(0, 6, 1, 45, 44, 31); /* subsurface of popup 31 */
    send_u32_1(0, 44, 3, 508);
    send_req(0, 44, 6, NULL);
    send_req(0, 31, 6, NULL);
    pthread_mutex_lock(&g_lock);
    surf_get(&g_clients[0], 40)->committed_frame_cb = 0;
    surf_get(&g_clients[0], 42)->committed_frame_cb = 0;
    surf_get(&g_clients[0], 31)->committed_frame_cb = 0;
    assert(surf_get(&g_clients[0], 44)->committed_frame_cb == 508);
    pthread_mutex_unlock(&g_lock);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_ext, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* Site 9: ONLY cursor has committed_frame_cb -> arms external vsync, zero CB_VSYNC */
    pthread_mutex_lock(&g_lock);
    surf_get(&g_clients[0], 44)->committed_frame_cb = 0;
    surf_get(&g_clients[0], 60)->committed_frame_cb = 509;
    pthread_mutex_unlock(&g_lock);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_ext, (jobject)&nw_ext2, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* Display-0 isolation: second window w_d0 on Display-0 emits CB_VSYNC and does NOT steal w_ext's cursor cb 509 */
    int w_d0 = create_toplevel_win(0, 70, 71, 72, 73);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_d0, (jobject)&nw_d0, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    send_u32_1(0, 70, 3, 510);
    send_req(0, 70, 6, NULL);
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == 1 && g_cb_vsync_last_wid == w_d0);

    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, w_d0, 2222);
    drain_client_out(0, fd);
    assert(find_ev(510, 0) >= 0); /* Display-0 window fired */
    assert(find_ev(509, 0) < 0);  /* External cursor callback NOT stolen by Display-0! */

    /* Now external drain fires cursor callback 509 */
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(we->ext_vsync_next_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(509, 0) >= 0);

    /* Site 10: nativeAttachPopupSurface (API 26-28 legacy fallback: g_stub_has_sc = 0) -> ZERO CB_VSYNC */
    g_stub_has_sc = 0;
    int pid_leg = create_popup_on(0, 21, 80, 81, 82, 83, 150, 100);
    send_u32_1(0, 81, 3, 511);
    send_req(0, 81, 6, NULL);
    we->ext_vsync_armed = 0;
    int vsync_before = g_cb_vsync_cnt;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
        &g_mock_env, g_cls, pid_leg, (jobject)&nw_pop_legacy, 150, 100) == JNI_TRUE);
    assert(we->ext_vsync_armed == 1);
    assert(g_cb_vsync_cnt == vsync_before); /* ZERO CB_VSYNC! */

    close(fd);
    printf("  [PASS] Suite 2: all 10 CB_VSYNC sites isolated on WIN_FLAG_EXTERNAL_VSYNC\n");
}

/* ============================================================================
 * Suite 3: Pacing, hardware latch, anti-spin floor, refresh clamp, idle -1
 * ============================================================================ */
static void test_suite3_pacing_latch_antispin_idle(void) {
    reset_server_state();
    ANativeWindow nw1 = {1};
    int fd = setup_base_client(0, 4);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw1, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 60.0f);
    create_shm_buf(0, 200, 201, 32, 32, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 20, 201); /* creates w->gpu */
    run_pending();

    struct wl_win *w = find_win(wid);
    assert(w && w->gpu && w->gpu->ext_vsync == 1);

    /* Idle when unarmed: poll timeout == -1 (zero CPU spin!) */
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(now_us()) == -1);
    pthread_mutex_unlock(&g_lock);

    /* Arm frame 1 via wl_surface.frame(601) */
    send_u32_1(0, 20, 3, 601);
    send_req(0, 20, 6, NULL);
    assert(w->ext_vsync_armed == 1 && w->gpu->ext_wake == 1);
    uint64_t next1 = w->ext_vsync_next_us;
    assert(next1 > 0);

    /* Well before deadline: timeout > 0 and drain does NOT fire */
    drain_client_out(0, fd);
    clear_evs();
    pthread_mutex_lock(&g_lock);
    uint64_t early_t = next1 - 10000ULL;
    int tmo = ext_vsync_poll_timeout_locked(early_t);
    assert(tmo >= 9 && tmo <= 11);
    drain_external_vsyncs_locked(early_t);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(601, 0) < 0 && w->ext_vsync_armed == 1);

    /* Within 500us coalescing window -> poll_timeout == 0, drain fires & goes idle (-1) */
    pthread_mutex_lock(&g_lock);
    uint64_t coal_t = next1 - 400ULL;
    assert(ext_vsync_poll_timeout_locked(coal_t) == 0);
    drain_external_vsyncs_locked(coal_t);
    assert(w->ext_vsync_armed == 0 && w->gpu->ext_wake == 0);
    assert(ext_vsync_poll_timeout_locked(coal_t) == -1);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(601, 0) >= 0);

    /* Hardware latch anti-spin floor: set ext_vsync_last_us = base, arm frame 2 (602) */
    uint64_t base_us = w->ext_vsync_last_us;
    send_u32_1(0, 20, 3, 602);
    send_req(0, 20, 6, NULL);
    assert(w->ext_vsync_armed == 1 && w->gpu->ext_wake == 1);
    /* Phase-locked deadline = base_us + 16667 */
    assert(w->ext_vsync_next_us == base_us + 16667ULL);

    /* Premature latch at base + 4000us (< 16667 * 5 / 8 = 10416us): ignored & re-arms ext_wake=1! */
    clear_evs();
    stub_simulate_tx_complete(w->gpu, base_us + 4000ULL);
    assert(w->gpu->ext_wake == 0); /* cleared by simulated on_tx_complete */
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(base_us + 4000ULL) == 0); /* wakes to inspect latch */
    drain_external_vsyncs_locked(base_us + 4000ULL);
    assert(w->ext_vsync_armed == 1);      /* did NOT fire prematurely */
    assert(w->gpu->ext_wake == 1);        /* re-armed for next latch! */
    assert(ext_vsync_poll_timeout_locked(base_us + 4000ULL) > 0); /* does NOT spin */
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(602, 0) < 0);

    /* Valid hardware latch at base + 12000us (>= 10416us): fires & phase-locks ext_vsync_last_us! */
    uint64_t latch_us = base_us + 12000ULL;
    stub_simulate_tx_complete(w->gpu, latch_us);
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(latch_us) == 0);
    drain_external_vsyncs_locked(latch_us);
    assert(w->ext_vsync_armed == 0 && w->gpu->ext_wake == 0);
    assert(w->ext_vsync_last_us == latch_us);
    assert(ext_vsync_poll_timeout_locked(latch_us) == -1);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    int fi = find_ev(602, 0);
    assert(fi >= 0 && g_evs[fi].args[0] == (uint32_t)(latch_us / 1000ULL));

    /* Dynamic nativeSetWindowRefreshRate: 30Hz -> 120Hz clamps ext_vsync_next_us immediately */
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 30.0f);
    pthread_mutex_lock(&g_lock);
    w->ext_vsync_last_us = 0;
    pthread_mutex_unlock(&g_lock);
    send_u32_1(0, 20, 3, 603);
    send_req(0, 20, 6, NULL);
    uint64_t t_before = now_us();
    assert(w->ext_vsync_next_us >= t_before + 25000ULL);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 120.0f);
    uint64_t t_after = now_us();
    assert(w->ext_vsync_next_us <= t_after + 8334ULL);
    pthread_mutex_lock(&g_lock);
    int fast_tmo = ext_vsync_poll_timeout_locked(t_after);
    assert(fast_tmo >= 0 && fast_tmo <= 9);
    pthread_mutex_unlock(&g_lock);

    /* Detach clears all external vsync state -> idle -1 */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    assert(w->external_vsync == 0 && w->ext_vsync_armed == 0 && w->gpu->ext_vsync == 0 && w->gpu->ext_wake == 0);
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(now_us()) == -1);
    pthread_mutex_unlock(&g_lock);

    close(fd);
    printf("  [PASS] Suite 3: pacing, hardware latch, anti-spin floor, refresh clamp & idle -1\n");
}

/* ============================================================================
 * Suite 4: nativeDetachSurfaceIfMatch race guard + Phase-1 unlock race
 * ============================================================================ */
static int g_race_wid = 0;
static ANativeWindow *g_race_old_nw = NULL;
static jboolean g_race_hook_ret = JNI_TRUE;
static uint32_t g_race_seq_before = 0;
static uint32_t g_race_seq_after = 0;

static void phase1_race_detach_hook(struct wlgpu_win *gw) {
    (void)gw;
    /* Called OUTSIDE g_lock during Phase-1 of nativeAttachSurface(wid, nwB) while win->nw == NULL! */
    struct wl_win *w = find_win(g_race_wid);
    g_race_seq_before = w->attach_seq;
    g_race_hook_ret = Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, g_race_wid, (jobject)g_race_old_nw);
    g_race_seq_after = w->attach_seq;
}

static void test_suite4_detach_if_match_and_phase1_race(void) {
    reset_server_state();
    ANativeWindow nwA = {10}, nwB = {20};
    int fd = setup_base_client(0, 4);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nwA, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    create_shm_buf(0, 200, 201, 32, 32, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 20, 201); /* ensures w->gpu exists so Phase 1 invokes wlgpu_win_detach */
    run_pending();

    struct wl_win *w = find_win(wid);
    assert(w && w->nw == &nwA && w->gpu != NULL);
    uint32_t seq0 = w->attach_seq;
    int det0 = g_cnt_detach;

    /* NULL expectedSurface -> JNI_FALSE, zero state change */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, NULL) == JNI_FALSE);
    assert(w->nw == &nwA && w->attach_seq == seq0 && g_cnt_detach == det0);

    /* Mismatched surface nwB -> JNI_FALSE, attach_seq NOT bumped, nwA intact */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, (jobject)&nwB) == JNI_FALSE);
    assert(w->nw == &nwA && w->attach_seq == seq0 && g_cnt_detach == det0);

    /* Unknown window ID -> JNI_FALSE */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, 9999, (jobject)&nwA) == JNI_FALSE);

    /* Phase-1 race: old Activity's surfaceDestroyed fires nativeDetachSurfaceIfMatch(wid, nwA)
     * while new external surface nwB is mid-Phase-1 detach! Must return FALSE, NOT bump attach_seq,
     * and Phase-2 must install nwB cleanly! */
    g_race_wid = wid;
    g_race_old_nw = &nwA;
    g_race_hook_ret = JNI_TRUE;
    g_detach_hook = phase1_race_detach_hook;

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nwB, 3840, 2160, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    assert(g_detach_hook == NULL); /* hook ran! */
    assert(g_race_hook_ret == JNI_FALSE);
    assert(g_race_seq_before == g_race_seq_after); /* attach_seq untouched by stale detach! */
    assert(w->nw == &nwB && w->external_vsync == 1);

    /* Exact match nwB -> JNI_TRUE, clears nw & external_vsync, bumps attach_seq */
    uint32_t seq_b = w->attach_seq;
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, (jobject)&nwB) == JNI_TRUE);
    assert(w->nw == NULL && w->external_vsync == 0 && w->ext_vsync_armed == 0);
    assert(w->attach_seq == seq_b + 1);

    /* Second detach with nwB (now win->nw == NULL) -> JNI_FALSE without bumping attach_seq */
    uint32_t seq_after = w->attach_seq;
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, (jobject)&nwB) == JNI_FALSE);
    assert(w->attach_seq == seq_after);

    close(fd);
    printf("  [PASS] Suite 4: nativeDetachSurfaceIfMatch ownership guard & Phase-1 race\n");
}

/* ============================================================================
 * Suite 5: Phone 3x <-> 4K 1080p@fit round trip
 * ============================================================================ */
static void test_suite5_phone_3x_4k_1080p_fit_roundtrip(void) {
    reset_server_state();
    ANativeWindow nw_phone = {1}, nw_tv = {2};
    g_disp_w = 2400; g_disp_h = 1080; g_disp_mm_w = 150; g_disp_mm_h = 68;
    g_disp_scale120 = 360; g_disp_refresh_mhz = 120000;

    int fd = setup_base_client(0, 4);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_phone, 2400, 1080, 2400, 1080, 360, 0) == JNI_TRUE);
    drain_client_out(0, fd);
    clear_evs();

    /* Project Phone 3x -> 4K TV (3840x2160) in 1080p@fit (virt 1920x1080, scale 120, 60Hz) */
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
        &g_mock_env, g_cls, 3840, 2160, 1210, 680, 120, 60000);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 60.0f);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_tv, 3840, 2160, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);

    /* Stale Phone surfaceDestroyed arrives late -> rejected! */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, (jobject)&nw_phone) == JNI_FALSE);

    struct wl_win *w = find_win(wid);
    assert(w && w->nw == &nw_tv && w->external_vsync == 1);
    assert(w->disp_w == 3840 && w->disp_h == 2160 && w->phys_w == 1920 && w->phys_h == 1080);

    drain_client_out(0, fd);
    int mi = find_last_ev(9, 1); /* wl_output.mode */
    assert(mi >= 0 && (int32_t)g_evs[mi].args[1] == 3840 && (int32_t)g_evs[mi].args[2] == 2160 &&
           (int32_t)g_evs[mi].args[3] == 60000);
    int fi = find_last_ev(23, 0); /* wp_fractional_scale_v1.preferred_scale */
    assert(fi >= 0 && g_evs[fi].args[0] == 120U);
    int ci = find_last_ev(22, 0); /* xdg_toplevel.configure */
    assert(ci >= 0 && (int32_t)g_evs[ci].args[0] == 1920 && (int32_t)g_evs[ci].args[1] == 1080);

    /* External VSync works, zero CB_VSYNC */
    send_u32_1(0, 20, 3, 701);
    send_req(0, 20, 6, NULL);
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == 0 && w->ext_vsync_armed == 1);
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(w->ext_vsync_next_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(701, 0) >= 0);

    /* Return 4K TV -> Phone 3x (2400x1080 @ 120Hz, scale 360 -> logical 800x360) */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
        &g_mock_env, g_cls, 2400, 1080, 150, 68, 360, 120000);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 120.0f);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_phone, 2400, 1080, 2400, 1080, 360, 0) == JNI_TRUE);

    /* Stale TV detach arrives late -> rejected! */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_mock_env, g_cls, wid, (jobject)&nw_tv) == JNI_FALSE);
    assert(w->nw == &nw_phone && w->external_vsync == 0);

    drain_client_out(0, fd);
    mi = find_last_ev(9, 1);
    assert(mi >= 0 && (int32_t)g_evs[mi].args[1] == 2400 && (int32_t)g_evs[mi].args[2] == 1080 &&
           (int32_t)g_evs[mi].args[3] == 120000);
    fi = find_last_ev(23, 0);
    assert(fi >= 0 && g_evs[fi].args[0] == 360U);
    ci = find_last_ev(22, 0);
    assert(ci >= 0 && (int32_t)g_evs[ci].args[0] == 800 && (int32_t)g_evs[ci].args[1] == 360);

    /* Display-0 VSync resumes via CB_VSYNC + nativeVsync */
    send_u32_1(0, 20, 3, 702);
    send_req(0, 20, 6, NULL);
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == 1 && g_cb_vsync_last_wid == wid);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 8888);
    drain_client_out(0, fd);
    assert(find_ev(702, 0) >= 0 && g_evs[find_ev(702, 0)].args[0] == 8888U);

    close(fd);
    printf("  [PASS] Suite 5: Phone 3x <-> 4K 1080p@fit projection round trip\n");
}

/* ============================================================================
 * Suite 6: Mouse capture + locked/confined + cross-DPI switch + hover fallback
 * ============================================================================ */
static void test_suite6_cursor_cross_dpi_hover_and_constraints(void) {
    reset_server_state();
    ANativeWindow nw_phone = {1}, nw_ext = {2};
    int fd = setup_base_client(0, 4);

    /* Same client has win1 on Phone (3x, 1200x900) and win2 on External (1x, 1920x1080) */
    int w1 = create_toplevel_win(0, 20, 21, 22, 23);
    int w2 = create_toplevel_win(0, 30, 31, 32, 33);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w1, (jobject)&nw_phone, 1200, 900, 1200, 900, 360, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w2, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);

    /* Enable soft cursor on w1 and bind custom cursor surface 100 with wp_fractional_scale 101 */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, w1, JNI_TRUE);
    run_pending();
    uint32_t enter_ser = g_clients[0].ptr_enter_serial;
    send_u32_1(0, 3, 0, 100);
    send_u32_2(0, 10, 1, 101, 100);
    create_shm_buf(0, 200, 201, 32, 32, 0, 0xFF00FF00U);
    send_set_cursor(0, 8, enter_ser, 100, 4, 6);
    send_attach_commit(0, 100, 201);
    run_pending();
    drain_client_out(0, fd);

    /* Cross-DPI window switch w1 (360) -> w2 (120): nativeSetSoftCursor immediately sends new scale to cursor! */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, w2, JNI_TRUE);
    drain_client_out(0, fd);
    int fi = find_last_ev(101, 0);
    assert(fi >= 0 && g_evs[fi].args[0] == 120U);
    int pi = find_last_ev(100, 2);
    assert(pi >= 0 && (int32_t)g_evs[pi].args[0] == 1);
    run_pending();
    assert(g_cursor.attached_nw == &nw_ext && g_cursor.visible == 1);

    /* Hover-fallback sync via nativePointer(kind=0): updates g_cursor & fast-moves outside g_lock! */
    int move_before = g_cnt_cursor_move;
    int rgba_before = g_cnt_present_rgba;
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_mock_env, g_cls, w2, 0, 0, 100, 640.0f, 360.0f, 0);
    assert(fabsf(g_cursor.x - 640.0f) < 0.01f && fabsf(g_cursor.y - 360.0f) < 0.01f);
    assert(g_cursor.needs_move == 0);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_last_move.nw == &nw_ext && g_last_move.z == CURSOR_Z && g_last_move.visible == 1);
    assert(g_last_move.dx == 640 - 4 && g_last_move.dy == 360 - 6);

    /* Confined pointer on w2 ([100..300, 100..200]): hover fallback clamps g_cursor inside region */
    send_u32_1(0, 3, 1, 310); /* create_region(310) */
    {
        struct msg_buf rm = {.n = 0};
        mb_i32(&rm, 100); mb_i32(&rm, 100); mb_i32(&rm, 200); mb_i32(&rm, 100);
        send_req(0, 310, 1, &rm); /* region.add(100, 100, 200, 100) */
    }
    {
        struct msg_buf cm = {.n = 0};
        mb_u32(&cm, 311); mb_u32(&cm, 30); mb_u32(&cm, 8); mb_u32(&cm, 310); mb_u32(&cm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 2, &cm); /* confine_pointer(311, surf=30) */
    }
    /* Move inside region [100..300, 100..200] to activate confinement, then try escaping to (900, 800) */
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_mock_env, g_cls, w2, 0, 0, 105, 150.0f, 150.0f, 0);
    move_before = g_cnt_cursor_move;
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_mock_env, g_cls, w2, 0, 0, 110, 900.0f, 800.0f, 0);
    assert(g_cursor.x >= 99.0f && g_cursor.x <= 300.0f);
    assert(g_cursor.y >= 99.0f && g_cursor.y <= 200.0f);
    assert(g_cnt_cursor_move == move_before + 1);
    send_req(0, 311, 0, NULL); /* destroy confined_pointer */

    /* Locked pointer + captured mouse relative motion: hides cursor, ignores hover cursor sync, emits relative */
    {
        struct msg_buf lm = {.n = 0};
        mb_u32(&lm, 312); mb_u32(&lm, 30); mb_u32(&lm, 8); mb_u32(&lm, 0); mb_u32(&lm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 1, &lm); /* lock_pointer(312, surf=30) */
    }
    assert(g_cursor.visible == 0);
    run_pending();
    float locked_x = g_cursor.x, locked_y = g_cursor.y;
    move_before = g_cnt_cursor_move;
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_mock_env, g_cls, w2, 0, 0, 120, 1200.0f, 700.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
        &g_mock_env, g_cls, w2, 22.0f, -14.0f, 120000);
    assert(g_cursor.x == locked_x && g_cursor.y == locked_y && g_cursor.visible == 0);
    assert(g_cnt_cursor_move == move_before); /* ZERO fast-moves while locked! */
    drain_client_out(0, fd);
    assert(count_ev(8, 2) == 0); /* NO wl_pointer.motion while locked */
    int rmi = find_last_ev(13, 0);
    assert(rmi >= 0 && (int32_t)g_evs[rmi].args[2] == 22 * 256 && (int32_t)g_evs[rmi].args[3] == -14 * 256);

    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, w2);
    assert(g_cursor.visible == 1);
    send_req(0, 312, 0, NULL);

    /* Disable soft cursor -> zero cost on nativePointer (zero wlgpu_cursor_move) */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, w2, JNI_FALSE);
    run_pending();
    move_before = g_cnt_cursor_move;
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_mock_env, g_cls, w2, 0, 0, 130, 500.0f, 400.0f, 0);
    assert(g_cnt_cursor_move == move_before && g_cursor.enabled == 0);

    close(fd);
    printf("  [PASS] Suite 6: cross-DPI switch, hover-fallback fast move, confined/locked & capture\n");
}

/* ============================================================================
 * Suite 7: Real eventfd wakeup & lock ordering (binder thread while g_lock held)
 * ============================================================================ */
struct binder_arg {
    struct wlgpu_win *gw;
    uint64_t latch_us;
};

static void *binder_latch_thread(void *arg) {
    struct binder_arg *ba = (struct binder_arg *)arg;
    struct timespec ts = { .tv_sec = 0, .tv_nsec = 2000000L }; /* 2ms */
    nanosleep(&ts, NULL);
    ba->latch_us = now_us();
    stub_simulate_tx_complete(ba->gw, ba->latch_us);
    return NULL;
}

static void test_suite7_real_eventfd_wakeup_and_lock_order(void) {
    reset_server_state();
    ANativeWindow nw1 = {1};

    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    assert(efd >= 0);
    __atomic_store_n(&g_wake_fd, efd, __ATOMIC_RELEASE);
    wlgpu_set_wake_cb(wake_server);

    int fd = setup_base_client(0, 4);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw1, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 60.0f);
    create_shm_buf(0, 200, 201, 32, 32, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 20, 201);
    run_pending();

    struct wl_win *w = find_win(wid);
    assert(w && w->gpu != NULL);

    /* Arm frame callback 801 -> sets ext_vsync_armed=1, ext_wake=1, writes eventfd */
    send_u32_1(0, 20, 3, 801);
    send_req(0, 20, 6, NULL);
    assert(w->ext_vsync_armed == 1 && w->gpu->ext_wake == 1);

    /* Drain any prior eventfd wakeup so poll() strictly awaits the binder thread */
    uint64_t tmp = 0;
    while (read(efd, &tmp, sizeof(tmp)) > 0) {}

    drain_client_out(0, fd);
    clear_evs();

    /* Hold g_lock across poll(efd) while background binder thread runs on_tx_complete!
     * Succeeding proves on_tx_complete -> wake_server() NEVER touches g_lock (deadlock-free!). */
    struct binder_arg ba = { .gw = w->gpu, .latch_us = 0 };
    pthread_t th;
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(now_us()) > 0);
    assert(pthread_create(&th, NULL, binder_latch_thread, &ba) == 0);

    struct pollfd pfd = { .fd = efd, .events = POLLIN };
    int pr = poll(&pfd, 1, 500);
    assert(pr == 1 && (pfd.revents & POLLIN));
    assert(read(efd, &tmp, sizeof(tmp)) == (ssize_t)sizeof(tmp) && tmp >= 1);

    /* Latch arrived -> timeout is 0, drain delivers frame callback 801 and goes idle (-1) */
    uint64_t now = now_us();
    assert(ext_vsync_poll_timeout_locked(now) == 0);
    drain_external_vsyncs_locked(now);
    assert(w->ext_vsync_armed == 0 && w->gpu->ext_wake == 0);
    assert(ext_vsync_poll_timeout_locked(now) == -1);
    pthread_mutex_unlock(&g_lock);

    pthread_join(th, NULL);
    drain_client_out(0, fd);
    int fi = find_ev(801, 0);
    assert(fi >= 0 && g_evs[fi].args[0] == (uint32_t)(ba.latch_us / 1000ULL));

    close(fd);
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0);
    printf("  [PASS] Suite 7: real eventfd wakeup & lock-ordering deadlock freedom\n");
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_title = (jmethodID)3;
    g_mid_app_id = (jmethodID)4;
    g_mid_activate = (jmethodID)5;
    g_mid_parent = (jmethodID)6;
    g_mid_client_size = (jmethodID)7;
    g_mid_vsync = (jmethodID)8;
    g_mid_popup_open = (jmethodID)9;
    g_mid_popup_close = (jmethodID)10;
    g_mid_popup_update = (jmethodID)11;
    g_mid_popup_raise = (jmethodID)12;
    g_mid_clip_set = (jmethodID)13;
    g_mid_ime_state = (jmethodID)14;
    g_mid_ime_surr = (jmethodID)15;
    g_mid_ime_cursor = (jmethodID)16;
    g_mid_ptr_lock = (jmethodID)17;

    printf("Running wl_external_display_test...\n");
    test_suite1_output_hot_update();
    test_suite2_zero_cb_vsync_all_10_sites();
    test_suite3_pacing_latch_antispin_idle();
    test_suite4_detach_if_match_and_phase1_race();
    test_suite5_phone_3x_4k_1080p_fit_roundtrip();
    test_suite6_cursor_cross_dpi_hover_and_constraints();
    test_suite7_real_eventfd_wakeup_and_lock_order();
    printf("ALL 7 wl_external_display_test SUITES PASSED!\n");
    return 0;
}
