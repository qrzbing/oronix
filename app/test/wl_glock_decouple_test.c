/*
 * Host unit test verifying Wave 2B decoupling of global g_lock from GPU/Binder/SHM present,
 * detach_gen cancellation, immutable refcounted shm_map resize safety, geom_gen resync,
 * deferred GPU destroy/free queues, mailbox hot path, pending_rel overflow unlock, and
 * UI-thread JNI surface attach/detach non-blocking invariants.
 */
#include "wlbridge_priv.h"
#include <assert.h>
#include <stdarg.h>

/* --- Instrumented wlgpu stubs asserting g_lock is NEVER held on blocking/GPU/Binder ops --- */

struct wlgpu_buf {
    int magic;
    int fd;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    uint32_t detach_gen;
    int destroyed;
    int attached;
};

static _Thread_local int t_op_locks_held = 0;

static void assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

static void enter_op_lock(struct wlgpu_win *gw, const char *where) {
    if (t_op_locks_held != 0) {
        fprintf(stderr, "FAIL: nested op_lock acquisition inside %s (held=%d)\n", where, t_op_locks_held);
        abort();
    }
    pthread_mutex_lock(&gw->op_lock);
    t_op_locks_held++;
}

static void leave_op_lock(struct wlgpu_win *gw) {
    t_op_locks_held--;
    pthread_mutex_unlock(&gw->op_lock);
}

static int g_stub_has_sc = 1;
static int g_stub_available = 1;
static int g_stub_present_rect_rc = 1;
static int g_stub_present_try_rc = 1;
static int g_stub_present_shm_rc = 1;

static int g_cnt_import = 0;
static int g_cnt_free_dmabuf = 0;
static int g_cnt_present_rect = 0;
static int g_cnt_present_try = 0;
static int g_cnt_present_shm = 0;
static int g_cnt_set_rect = 0;
static int g_cnt_detach = 0;
static int g_cnt_destroy = 0;
static int g_cnt_lock_op = 0;
static int g_live_gws = 0;
static int g_live_gbufs = 0;

static struct wlgpu_win *g_last_rect_gw = NULL;
static int32_t g_last_rect_dx, g_last_rect_dy, g_last_rect_dw, g_last_rect_dh, g_last_rect_z;
static int g_last_rect_vis;
static float g_last_present_hz = 0.0f;

typedef int (*present_try_hook_fn)(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd);
typedef int (*present_shm_hook_fn)(struct wlgpu_win *gw, uint32_t expected_gen,
                                   const uint8_t *src_base, uint32_t src_stride,
                                   uint32_t bw, uint32_t bh, int opaque);
static present_try_hook_fn g_present_try_hook = NULL;
static present_shm_hook_fn g_present_shm_hook = NULL;

int wlgpu_init(const char *p) { (void)p; return 1; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return g_stub_available; }
int wlgpu_has_ubwc(void) { return 0; }
int wlgpu_has_sc(void) { return g_stub_has_sc; }
int wlgpu_has_sync_fd(void) { return 1; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { (void)cb; }
void wlgpu_wait_idle(void) { assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)w; (void)h; (void)o; (void)s; (void)f; (void)m;
    assert_glock_unlocked("wlgpu_import_dmabuf");
    __atomic_fetch_add(&g_cnt_import, 1, __ATOMIC_RELAXED);
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = 0x574C4742;
    b->fd = fd;
    __atomic_fetch_add(&g_live_gbufs, 1, __ATOMIC_RELAXED);
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == 0x574C4742);
    b->magic = 0;
    if (b->fd >= 0) close(b->fd);
    free(b);
    __atomic_fetch_add(&g_cnt_free_dmabuf, 1, __ATOMIC_RELAXED);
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
    if (!gw) return 0;
    return __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}
void wlgpu_win_set_tx_wake(struct wlgpu_win *w, int e, int wk) { (void)w; (void)e; (void)wk; }
uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *w, uint64_t *u) { (void)w; if (u) *u = 0; return 0; }

int wlgpu_win_lock_op(struct wlgpu_win *gw, uint32_t expected_gen) {
    assert_glock_unlocked("wlgpu_win_lock_op");
    __atomic_fetch_add(&g_cnt_lock_op, 1, __ATOMIC_RELAXED);
    if (!gw) return 0;
    enter_op_lock(gw, "wlgpu_win_lock_op");
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        leave_op_lock(gw);
        return 0;
    }
    return 1;
}

void wlgpu_win_unlock_op(struct wlgpu_win *gw) {
    if (gw) leave_op_lock(gw);
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                       int32_t x, int32_t y, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b;
    assert_glock_unlocked("wlgpu_present_rect");
    if (out_done_fd) *out_done_fd = -1;
    __atomic_fetch_add(&g_cnt_present_rect, 1, __ATOMIC_RELAXED);
    enter_op_lock(gw, "wlgpu_present_rect");
    int rc;
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        rc = WLGPU_PRESENT_ABORTED;
    } else {
        g_last_present_hz = hz;
        gw->attached = 1;
        rc = g_stub_present_rect_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                           int32_t x, int32_t y, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *out_done_fd) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)mb;
    assert_glock_unlocked("wlgpu_present_rect_try");
    if (out_done_fd) *out_done_fd = -1;
    __atomic_fetch_add(&g_cnt_present_try, 1, __ATOMIC_RELAXED);
    enter_op_lock(gw, "wlgpu_present_rect_try");
    int rc;
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        rc = WLGPU_PRESENT_ABORTED;
    } else if (g_present_try_hook) {
        g_last_present_hz = hz;
        rc = g_present_try_hook(gw, expected_gen, out_done_fd);
    } else {
        g_last_present_hz = hz;
        gw->attached = 1;
        rc = g_stub_present_try_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                      int32_t x, int32_t y, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z;
    (void)sx; (void)sy; (void)sw; (void)sh;
    assert_glock_unlocked("wlgpu_present_shm");
    __atomic_fetch_add(&g_cnt_present_shm, 1, __ATOMIC_RELAXED);
    enter_op_lock(gw, "wlgpu_present_shm");
    int rc;
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        rc = WLGPU_PRESENT_ABORTED;
    } else if (g_present_shm_hook) {
        g_last_present_hz = hz;
        rc = g_present_shm_hook(gw, expected_gen, src_base, src_stride, bw, bh, opaque);
    } else {
        g_last_present_hz = hz;
        gw->attached = 1;
        rc = g_stub_present_shm_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    (void)gw; (void)expected_gen; (void)n; (void)dx; (void)dy; (void)dw; (void)dh;
    (void)z; (void)rgba; (void)w_px; (void)h_px;
    assert_glock_unlocked("wlgpu_present_rgba");
    return 1;
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, int visible) {
    (void)gw; (void)expected_gen; (void)n; (void)dx; (void)dy; (void)dw; (void)dh;
    (void)z; (void)visible;
    assert_glock_unlocked("wlgpu_cursor_move");
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *n,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    (void)n;
    assert_glock_unlocked("wlgpu_win_set_rect");
    __atomic_fetch_add(&g_cnt_set_rect, 1, __ATOMIC_RELAXED);
    enter_op_lock(gw, "wlgpu_win_set_rect");
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) == expected_gen &&
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) == 0) {
        g_last_rect_gw = gw;
        g_last_rect_dx = dx; g_last_rect_dy = dy;
        g_last_rect_dw = dw; g_last_rect_dh = dh;
        g_last_rect_z = z; g_last_rect_vis = visible;
    }
    leave_op_lock(gw);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_detach");
    gw->attached = 0;
    __atomic_fetch_add(&g_cnt_detach, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    assert_glock_unlocked("wlgpu_win_destroy");
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_destroy");
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    gw->attached = 0;
    __atomic_fetch_add(&g_cnt_destroy, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
    wlgpu_win_unref(gw);
}

/* --- JNI exports from wl_jni.c --- */
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint, jint, jint, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(
    JNIEnv *, jclass, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
    JNIEnv *, jclass, jint, jobject, jint, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeDetachPopupSurface(
    JNIEnv *, jclass, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(
    JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(
    JNIEnv *, jclass, jint, jfloat);

/* --- Mock JNI environment --- */
static int g_cb_vsync_log[MAX_CBS];
static int g_cb_vsync_cnt = 0;
static int g_cb_record_vsync = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID m, ...) {
    (void)e; (void)c;
    if (g_cb_record_vsync && m == g_mid_vsync) {
        assert_glock_unlocked("drain_cbs");
        va_list ap;
        va_start(ap, m);
        jint wid = va_arg(ap, jint);
        va_end(ap);
        if (g_cb_vsync_cnt < MAX_CBS) g_cb_vsync_log[g_cb_vsync_cnt++] = (int)wid;
    }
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

/* --- Wire message capture & helpers --- */
struct ev_msg {
    uint32_t obj;
    uint16_t op;
    uint32_t args[16];
};
static struct ev_msg g_evs[256];
static int g_nevs = 0;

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
        uint16_t op = (uint16_t)(hdr[1] & 0xffff);
        assert(sz >= 8 && (sz & 3) == 0 && off + sz <= (size_t)n);
        assert(g_nevs < 256);
        struct ev_msg *e = &g_evs[g_nevs++];
        memset(e, 0, sizeof(*e));
        e->obj = hdr[0];
        e->op = op;
        size_t plen = sz - 8;
        size_t nw = plen / 4;
        if (nw > 16) nw = 16;
        if (nw > 0) memcpy(e->args, buf + off + 8, nw * 4);
        off += sz;
    }
}

static void clear_evs(void) { g_nevs = 0; }
static int find_ev(uint32_t obj, uint16_t op) {
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) return i;
    }
    return -1;
}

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

static int make_memfd(size_t sz, uint32_t fill_px) {
    int fd = (int)syscall(__NR_memfd_create, "wl-test-shm", MFD_CLOEXEC);
    assert(fd >= 0);
    assert(ftruncate(fd, (off_t)sz) == 0);
    if (fill_px) {
        uint32_t *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        assert(p != MAP_FAILED);
        for (size_t i = 0; i < sz / 4; i++) p[i] = fill_px;
        munmap(p, sz);
    }
    return fd;
}

static void create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                          uint32_t w, uint32_t h) {
    send_u32_1(cidx, dmabuf_oid, 1, params_id); /* create_params */
    int fd = make_memfd((size_t)w * h * 4, 0);
    struct msg_buf add = {.n = 0};
    mb_u32(&add, 0); mb_u32(&add, 0); mb_u32(&add, w * 4); mb_u32(&add, 0); mb_u32(&add, 0);
    send_req_fd(cidx, params_id, 1, &add, fd); /* add */
    struct msg_buf ci = {.n = 0};
    mb_u32(&ci, buf_id); mb_i32(&ci, (int32_t)w); mb_i32(&ci, (int32_t)h);
    mb_u32(&ci, 0x34325258U); mb_u32(&ci, 0);
    send_req(cidx, params_id, 3, &ci); /* create_immed */
    send_req(cidx, params_id, 0, NULL); /* destroy params */
}

static void attach_and_commit(int cidx, uint32_t surf_id, uint32_t buf_id) {
    struct msg_buf a = {.n = 0};
    mb_u32(&a, buf_id); mb_i32(&a, 0); mb_i32(&a, 0);
    send_req(cidx, surf_id, 1, &a); /* wl_surface.attach */
    send_req(cidx, surf_id, 6, NULL); /* wl_surface.commit */
}

static void run_server_pending_ops(void) {
    pthread_mutex_lock(&g_lock);
    drain_pending_surface_ops();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_mock_env);
}

/* --- Hook contexts for concurrency tests --- */

struct detach_race_ctx {
    int win_id;
    pthread_t th;
    int spawned;
};
static struct detach_race_ctx g_detach_race;

static void *ui_detach_thread(void *arg) {
    int wid = *(int *)arg;
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    return NULL;
}

static int hook_dmabuf_detach_race(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    assert_glock_unlocked("hook_dmabuf_detach_race");
    assert(pthread_create(&g_detach_race.th, NULL, ui_detach_thread, &g_detach_race.win_id) == 0);
    g_detach_race.spawned = 1;
    /* Wait until UI thread calls wlgpu_win_cancel_wait under g_lock (proving g_lock is free!). */
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

static int hook_shm_detach_race(struct wlgpu_win *gw, uint32_t expected_gen,
                                const uint8_t *src_base, uint32_t src_stride,
                                uint32_t bw, uint32_t bh, int opaque) {
    (void)src_base; (void)src_stride; (void)bw; (void)bh; (void)opaque;
    assert_glock_unlocked("hook_shm_detach_race");
    assert(pthread_create(&g_detach_race.th, NULL, ui_detach_thread, &g_detach_race.win_id) == 0);
    g_detach_race.spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

struct shm_resize_ctx {
    int cidx;
    uint32_t pool_oid;
    int backing_fd;
    int verified;
};
static struct shm_resize_ctx g_shm_resize;

static int hook_shm_concurrent_resize(struct wlgpu_win *gw, uint32_t expected_gen,
                                      const uint8_t *src_base, uint32_t src_stride,
                                      uint32_t bw, uint32_t bh, int opaque) {
    (void)gw; (void)expected_gen;
    assert_glock_unlocked("hook_shm_concurrent_resize");

    /* Trigger wl_shm_pool.resize(8192) WHILE snapshot present holds old shm_map! */
    assert(ftruncate(g_shm_resize.backing_fd, 8192) == 0);
    pthread_mutex_lock(&g_lock);
    struct wl_obj *po = obj_get(&g_clients[g_shm_resize.cidx], g_shm_resize.pool_oid);
    assert(po && po->type == OBJ_SHM_POOL);
    struct shm_pool *pool = (struct shm_pool *)po->ptr;
    struct shm_map *old_map = pool->map;
    assert(old_map && old_map->size == 4096 && __atomic_load_n(&old_map->refs, __ATOMIC_ACQUIRE) == 2);
    struct msg_buf rm = {.n = 0};
    mb_i32(&rm, 8192);
    dispatch_msg(g_shm_resize.cidx, g_shm_resize.pool_oid, 2, rm.b, rm.n); /* wl_shm_pool.resize */
    assert(pool->map != old_map && pool->map->size == 8192);
    /* Old map MUST still be alive with ref=1 for our in-flight snapshot (NOT munmapped!) */
    assert(__atomic_load_n(&old_map->refs, __ATOMIC_ACQUIRE) == 1);
    pthread_mutex_unlock(&g_lock);

    /* Now read EVERY pixel from old_map via wl_shm_copy_bgra -> would SIGSEGV if old_map was UAF'd! */
    uint32_t dst[16 * 16];
    memset(dst, 0, sizeof(dst));
    int ok = wl_shm_copy_bgra(dst, 16, src_base, src_stride, bw, bh, opaque);
    assert(ok == 1);
    for (int i = 0; i < 16 * 16; i++) {
        /* Input BGRA 0x00112233 with XRGB8888 (opaque=1) -> RGBA 0xFF332211 */
        assert(dst[i] == 0xFF332211U);
    }
    g_shm_resize.verified = 1;
    return 1;
}

struct geom_race_ctx {
    int win_id;
    ANativeWindow *nw;
    int triggered;
};
static struct geom_race_ctx g_geom_race;

static int hook_dmabuf_inflight_resize(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)gw; (void)expected_gen; (void)out_done_fd;
    assert_glock_unlocked("hook_dmabuf_inflight_resize");
    int set_rect_before = g_cnt_set_rect;
    int present_before = g_cnt_present_try + g_cnt_present_rect + g_cnt_present_shm;
    /* UI thread resizes surface from 800x600 -> 1280x720 mid-present (same ANativeWindow) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, g_geom_race.win_id, (jobject)g_geom_race.nw,
        1280, 720, 1280, 720, 120, 0) == JNI_TRUE);
    /* UI thread MUST NOT invoke blocking present or set_rect! */
    assert(g_cnt_set_rect == set_rect_before);
    assert(g_cnt_present_try + g_cnt_present_rect + g_cnt_present_shm == present_before);
    g_geom_race.triggered = 1;
    return 1;
}

struct overflow_ctx {
    int write_fd;
    int acquired_glock;
};

static void *overflow_waker_thread(void *arg) {
    struct overflow_ctx *ctx = (struct overflow_ctx *)arg;
    /* Must acquire g_lock while add_pending_rel is blocked in poll(200ms) -> proves g_lock was unlocked! */
    pthread_mutex_lock(&g_lock);
    ctx->acquired_glock = 1;
    pthread_mutex_unlock(&g_lock);
    char b = 1;
    ssize_t r = write(ctx->write_fd, &b, 1);
    (void)r;
    return NULL;
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_vsync = (jmethodID)4;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;
    g_mid_popup_update = (jmethodID)7;
    g_mid_client_size = (jmethodID)16;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 120; g_disp_refresh_mhz = 60000;

    int peer = -1;
    int cidx = setup_client(0, &peer);

    /* Bind core globals */
    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_SHM,        "wl_shm", 1, 4);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
    send_bind(cidx, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
    send_bind(cidx, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);

    /* Create mapped toplevel window */
    send_u32_1(cidx, 3, 0, 10);       /* create_surface(10) */
    send_u32_2(cidx, 5, 2, 11, 10);   /* get_xdg_surface(11, 10) */
    send_u32_1(cidx, 11, 1, 12);      /* get_toplevel(12) */
    send_req(cidx, 10, 6, NULL);      /* initial commit -> maps window */

    struct wl_surf *root = surf_get(&g_clients[cidx], 10);
    assert(root && root->win_idx >= 0);
    struct wl_win *win = &g_wins[root->win_idx];
    int wid = win->win_id;

    ANativeWindow fake_nw1 = { .dummy = 1 };
    ANativeWindow fake_nw2 = { .dummy = 2 };
    ANativeWindow fake_nw_pop = { .dummy = 3 };

    /* 1. UI-thread nativeAttachSurface must NOT call blocking present or set_rect */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_present_rect == 0 && g_cnt_present_try == 0 && g_cnt_present_shm == 0 && g_cnt_set_rect == 0);
    assert(win->needs_attach_flush == 1 && win->needs_resync == 1);
    run_server_pending_ops();
    assert(win->needs_attach_flush == 0 && win->needs_resync == 0);

    /* 2. Unlocked dmabuf import & present + 1-slot Mailbox coalescing hot path */
    create_dmabuf(cidx, 7, 100, 200, 800, 600);
    create_dmabuf(cidx, 7, 101, 201, 800, 600);
    create_dmabuf(cidx, 7, 102, 202, 800, 600);
    assert(g_cnt_import == 3);

    drain_client_out(cidx, peer);
    clear_evs();
    g_stub_present_try_rc = 1;
    attach_and_commit(cidx, 10, 200);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 1);
    assert(find_ev(200, 0) >= 0); /* wl_buffer.release */

    /* Return BUSY on frame 201 -> queued into 1-slot mailbox */
    clear_evs();
    g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, 10, 201);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 2);
    assert(win->mb_buf != NULL && win->mb_buf_id == 201);
    assert(find_ev(201, 0) < 0);

    /* Frame 202 replaces mailbox 100% inside g_lock with ZERO present call! */
    clear_evs();
    attach_and_commit(cidx, 10, 202);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 2); /* UNCHANGED: pure g_lock hot path! */
    assert(find_ev(201, 0) >= 0);   /* Replaced frame 201 released immediately */
    assert(win->mb_buf != NULL && win->mb_buf_id == 202);

    /* Drain mailbox -> presents frame 202 unlocked */
    clear_evs();
    g_stub_present_try_rc = 1;
    run_server_pending_ops();
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 3);
    assert(win->mb_buf == NULL);
    assert(find_ev(202, 0) >= 0);

    /* 3(a). detach_gen race abort returning WLGPU_PRESENT_ABORTED (dmabuf) */
    clear_evs();
    memset(&g_detach_race, 0, sizeof(g_detach_race));
    g_detach_race.win_id = wid;
    g_present_try_hook = hook_dmabuf_detach_race;
    int detach_before = g_cnt_detach;
    attach_and_commit(cidx, 10, 200);
    g_present_try_hook = NULL;
    assert(g_detach_race.spawned == 1);
    pthread_join(g_detach_race.th, NULL);
    drain_client_out(cidx, peer);
    assert(g_cnt_detach > detach_before);
    assert(win->nw == NULL && win->mb_buf == NULL);
    assert(g_clients[cidx].dead == 0);
    assert(find_ev(200, 0) >= 0); /* Buffer released cleanly after WLGPU_PRESENT_ABORTED */

    /* Re-attach nw1 for SHM tests */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    run_server_pending_ops();

    /* 3(b). wl_shm_pool.resize concurrent with unlocked SHM snapshot present (NO UAF on old shm_map!) */
    int shm_fd = make_memfd(4096, 0x00112233U);
    int shm_fd_dup = fcntl(shm_fd, F_DUPFD_CLOEXEC, 0);
    assert(shm_fd_dup >= 0);
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 300); mb_i32(&m, 4096);
        send_req_fd(cidx, 4, 0, &m, shm_fd_dup); /* wl_shm.create_pool(300, fd, 4096) */
    }
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 301); mb_i32(&m, 0); mb_i32(&m, 16); mb_i32(&m, 16);
        mb_i32(&m, 16 * 4); mb_u32(&m, 1); /* XRGB8888 */
        send_req(cidx, 300, 0, &m); /* create_buffer(301) */
    }
    clear_evs();
    g_shm_resize = (struct shm_resize_ctx){ .cidx = cidx, .pool_oid = 300, .backing_fd = shm_fd, .verified = 0 };
    g_present_shm_hook = hook_shm_concurrent_resize;
    attach_and_commit(cidx, 10, 301);
    g_present_shm_hook = NULL;
    drain_client_out(cidx, peer);
    assert(g_shm_resize.verified == 1);
    assert(g_clients[cidx].dead == 0);
    assert(find_ev(301, 0) >= 0);

    /* 3(a2). detach_gen race abort on SHM present must NOT trigger SIGBUS disconnect (rc == -2 != -1) */
    clear_evs();
    memset(&g_detach_race, 0, sizeof(g_detach_race));
    g_detach_race.win_id = wid;
    g_present_shm_hook = hook_shm_detach_race;
    attach_and_commit(cidx, 10, 301);
    g_present_shm_hook = NULL;
    assert(g_detach_race.spawned == 1);
    pthread_join(g_detach_race.th, NULL);
    drain_client_out(cidx, peer);
    assert(g_clients[cidx].dead == 0); /* WLGPU_PRESENT_ABORTED (-2) is NOT SIGBUS (-1)! */
    assert(find_ev(301, 0) >= 0);     /* Clean wl_buffer.release */

    /* 4(c). geom_gen resync after in-flight resize */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    run_server_pending_ops();
    create_dmabuf(cidx, 7, 103, 203, 1280, 720);
    g_geom_race = (struct geom_race_ctx){ .win_id = wid, .nw = &fake_nw1, .triggered = 0 };
    g_present_try_hook = hook_dmabuf_inflight_resize;
    attach_and_commit(cidx, 10, 203);
    g_present_try_hook = NULL;
    assert(g_geom_race.triggered == 1);
    assert(win->needs_resync == 1); /* Detected geom_gen != snap_geom after unlock! */

    g_last_rect_dw = g_last_rect_dh = 0;
    int sr_before = g_cnt_set_rect;
    run_server_pending_ops();
    assert(g_cnt_set_rect > sr_before);
    assert(g_last_rect_gw == win->gpu);
    assert(g_last_rect_dw == 1280 && g_last_rect_dh == 720 && g_last_rect_vis == 1);
    assert(win->needs_resync == 0);

    /* 5(d). UI-thread nativeAttachSurface / nativeAttachPopupSurface / nativeDetachSurface / nativeDismissPopups */
    /* Detach window first so subsurface & popup buffers stay cached/held until re-attach */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    assert(win->nw == NULL);

    /* Create synced subsurface (id 41, surf 40) with cached SHM buffer */
    send_u32_1(cidx, 3, 0, 40);         /* create_surface(40) */
    send_u32_3(cidx, 6, 1, 41, 40, 10); /* get_subsurface(41, 40, parent=10) */
    attach_and_commit(cidx, 40, 301);   /* cached on synced sub */
    send_req(cidx, 10, 6, NULL);        /* parent commit -> sub cached until host nw attaches */

    /* Create grabbed popup (surf 50, xdg 51, popup 53) with held SHM buffer */
    send_u32_1(cidx, 3, 0, 50);         /* create_surface(50) */
    send_u32_2(cidx, 5, 2, 51, 50);     /* get_xdg_surface(51, 50) */
    send_u32_1(cidx, 5, 1, 52);         /* create_positioner(52) */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 200); mb_i32(&pm, 100);
        send_req(cidx, 52, 1, &pm);     /* positioner.set_size(200, 100) */
    }
    send_u32_3(cidx, 51, 2, 53, 11, 52); /* get_popup(53, parent=11, pos=52) */
    send_u32_2(cidx, 53, 1, 0, 1);       /* grab */
    send_req(cidx, 50, 6, NULL);         /* map popup */
    attach_and_commit(cidx, 50, 301);    /* held until popup nw attaches */

    struct wl_surf *pop_surf = surf_get(&g_clients[cidx], 50);
    assert(pop_surf && pop_surf->popup_idx >= 0);
    struct wl_popup *pop = &g_popups[pop_surf->popup_idx];
    assert(pop->has_held == 1 && pop->grabbed == 1);
    int pop_id = pop->popup_id;

    /* Attach BOTH window and popup surfaces from UI thread: ZERO present/set_rect calls allowed! */
    int p_before = g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm;
    sr_before = g_cnt_set_rect;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(
        &g_mock_env, g_cls, pop_id, (jobject)&fake_nw_pop, 200, 100) == JNI_TRUE);
    assert(g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm == p_before);
    assert(g_cnt_set_rect == sr_before);
    assert(win->needs_attach_flush == 1 && win->needs_resync == 1);
    assert(pop->needs_attach_flush == 1 && pop->needs_resync == 1 && pop->has_held == 1);

    /* Server loop drains attach flush + resync off UI thread (all asserting g_lock unlocked!) */
    int shm_before = g_cnt_present_shm;
    run_server_pending_ops();
    assert(g_cnt_present_shm == shm_before + 2); /* Both popup held buf AND subsurface cached buf presented! */
    assert(pop->has_held == 0 && pop->gpu != NULL);
    struct wl_surf *sub_surf = surf_get(&g_clients[cidx], 40);
    assert(sub_surf && sub_surf->sub_layer != NULL);

    /* Window surface swap nw1 -> nw2 detaches win->gpu, sub_layer, and unified parent-SC pop->gpu outside g_lock */
    detach_before = g_cnt_detach;
    p_before = g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm;
    sr_before = g_cnt_set_rect;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_detach == detach_before + 3); /* win->gpu + sub_layer + parent-SC pop->gpu detached outside g_lock */
    assert(g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm == p_before);
    assert(g_cnt_set_rect == sr_before);

    /* nativeDismissPopups & nativeDetachPopupSurface detach popup outside g_lock */
    detach_before = g_cnt_detach;
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    assert(pop->done_sent == 1);
    assert(g_cnt_detach > detach_before);
    Java_today_honkai_oronix_WaylandServer_nativeDetachPopupSurface(&g_mock_env, g_cls, pop_id);
    assert(pop->nw == NULL);

    /* 6. API 26-28 blit_shm_to_window op_lock + detach_gen abort path */
    g_stub_has_sc = 0;
    int lock_op_before = g_cnt_lock_op;
    attach_and_commit(cidx, 10, 301);
    assert(g_cnt_lock_op > lock_op_before); /* Exercised wlgpu_win_lock_op outside g_lock */
    /* Explicit abort test on blit_shm_to_window with stale expected_gen */
    {
        uint32_t stale_gen = wlgpu_win_detach_gen(win->gpu);
        wlgpu_win_cancel_wait(win->gpu);
        uint32_t dummy_px[4] = {0};
        int brc = blit_shm_to_window(win->gpu, stale_gen, &fake_nw2, (const uint8_t *)dummy_px, 8, 2, 2, 1, 0, 0, 0, 0);
        assert(brc == WLGPU_PRESENT_ABORTED);
    }
    g_stub_has_sc = 1;

    /* 7. add_pending_rel overflow (128 full) unlocks g_lock around poll + close */
    {
        int pipes[MAX_PENDING_RELS][2];
        struct shm_buf dummy_buf;
        memset(&dummy_buf, 0, sizeof(dummy_buf));
        dummy_buf.refs = 1;
        pthread_mutex_lock(&g_lock);
        assert(g_nrels == 0);
        for (int i = 0; i < MAX_PENDING_RELS; i++) {
            assert(pipe(pipes[i]) == 0);
            assert(add_pending_rel(pipes[i][0], -1, 0, &dummy_buf) == 1);
        }
        assert(g_nrels == MAX_PENDING_RELS);

        int ov_pipe[2];
        assert(pipe(ov_pipe) == 0);
        struct overflow_ctx octx = { .write_fd = ov_pipe[1], .acquired_glock = 0 };
        pthread_t wth;
        assert(pthread_create(&wth, NULL, overflow_waker_thread, &octx) == 0);
        /* Blocks in poll(ov_pipe[0], 200ms) with g_lock UNLOCKED until wth acquires g_lock & writes! */
        int added = add_pending_rel(ov_pipe[0], -1, 0, &dummy_buf);
        pthread_mutex_unlock(&g_lock);
        pthread_join(wth, NULL);
        assert(added == 0);
        assert(octx.acquired_glock == 1);
        close(ov_pipe[1]);

        /* Clean up 128 pending_rels */
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < g_nrels; i++) {
            close(g_rels[i].fd);
            close(pipes[i][1]);
            dummy_buf.refs--;
        }
        g_nrels = 0;
        pthread_mutex_unlock(&g_lock);
        assert(dummy_buf.refs == 1);
    }

    /* 7b. Per-window refresh_hz propagation across toplevel dmabuf, mailbox drain, toplevel SHM, subsurface dmabuf, and out-of-range fallback */
    {
        /* Default (refresh_hz == 0) falls back to g_disp_refresh_mhz / 1000.0f (60 Hz) */
        assert(win->refresh_hz == 0.0f);
        g_last_present_hz = 0.0f;
        g_stub_present_try_rc = 1;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 60.0f);

        /* Toplevel dmabuf direct commit */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 144.0f);
        assert(win->refresh_hz == 144.0f);
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 144.0f);

        /* Mailbox drain */
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(cidx, 10, 201);
        drain_client_out(cidx, peer);
        assert(win->mb_buf != NULL && win->mb_buf_id == 201);
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 120.0f);
        g_stub_present_try_rc = 1;
        g_last_present_hz = 0.0f;
        run_server_pending_ops();
        drain_client_out(cidx, peer);
        assert(win->mb_buf == NULL);
        assert(g_last_present_hz == 120.0f);

        /* Toplevel SHM */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 90.0f);
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 301);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 90.0f);

        /* Subsurface dmabuf */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 165.0f);
        g_last_present_hz = 0.0f;
        int pr_before = g_cnt_present_rect;
        attach_and_commit(cidx, 40, 200); /* cached on synced subsurface 40 */
        send_req(cidx, 10, 6, NULL);      /* parent commit flushes subsurface dmabuf */
        drain_client_out(cidx, peer);
        assert(g_cnt_present_rect == pr_before + 1);
        assert(g_last_present_hz == 165.0f);

        /* Out-of-range / NaN / Inf values reset win->refresh_hz to 0 and fall back to g_disp_refresh_mhz */
        float bad_vals[] = { 0.0f, -60.0f, 23.9f, 480.1f, strtof("nan", NULL), strtof("inf", NULL) };
        for (size_t bi = 0; bi < sizeof(bad_vals) / sizeof(bad_vals[0]); bi++) {
            Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 144.0f);
            assert(win->refresh_hz == 144.0f);
            Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, bad_vals[bi]);
            assert(win->refresh_hz == 0.0f);
        }
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 60.0f);
    }

    /* 8. Deferred wlgpu_win_destroy & wlgpu_free_dmabuf: NEVER called under g_lock, drained outside g_lock */
    int des_before = g_cnt_destroy;
    int free_before = g_cnt_free_dmabuf;
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    /* Still holding g_lock: destroy/free MUST have been deferred! */
    assert(g_cnt_destroy == des_before);
    assert(g_cnt_free_dmabuf == free_before);
    pthread_mutex_unlock(&g_lock);

    drain_deferred_gpu_work();
    assert(g_cnt_destroy == des_before + 3);      /* win->gpu + sub_layer + pop->gpu */
    assert(g_cnt_free_dmabuf == free_before + 4); /* 4 imported dmabufs */
    assert(g_live_gws == 0);
    assert(g_live_gbufs == 0);

    /* 9. drain_cbs() >16 burst path preserves exact FIFO order outside g_lock + MAX_CBS overflow safety */
    {
        drain_cbs(&g_mock_env);
        g_cb_vsync_cnt = 0;
        g_cb_record_vsync = 1;

        pthread_mutex_lock(&g_lock);
        for (int i = 1; i <= 40; i++) queue_cb(CB_VSYNC, i, NULL, NULL);
        assert(g_ncbs == 40);
        pthread_mutex_unlock(&g_lock);

        drain_cbs(&g_mock_env);
        assert(g_ncbs == 0);
        assert(g_cb_vsync_cnt == 40);
        for (int i = 0; i < 40; i++) assert(g_cb_vsync_log[i] == i + 1);

        g_cb_vsync_cnt = 0;
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_CBS + 5; i++) queue_cb(CB_VSYNC, 100 + i, NULL, NULL);
        assert(g_ncbs == MAX_CBS);
        pthread_mutex_unlock(&g_lock);

        drain_cbs(&g_mock_env);
        assert(g_ncbs == 0);
        assert(g_cb_vsync_cnt == MAX_CBS);
        for (int i = 0; i < MAX_CBS; i++) assert(g_cb_vsync_log[i] == 100 + i);
        g_cb_record_vsync = 0;
    }

    close(shm_fd);
    close(peer);

    printf("ALL wl_glock_decouple tests passed! (import=%d free=%d present_try=%d present_shm=%d set_rect=%d detach=%d destroy=%d)\n",
           g_cnt_import, g_cnt_free_dmabuf, g_cnt_present_try, g_cnt_present_shm,
           g_cnt_set_rect, g_cnt_detach, g_cnt_destroy);
    return 0;
}
