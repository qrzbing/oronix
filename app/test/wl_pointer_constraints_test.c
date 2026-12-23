/*
 * Host unit test for Oronix's Wayland zwp_relative_pointer_manager_v1 and
 * zwp_pointer_constraints_v1 wire protocol, scaling, cursor hints, regions,
 * lifetime semantics, and destruction safety.
 */
#include "wlbridge_priv.h"
#include <assert.h>

/* --- Minimal wlgpu stubs for host-side testing --- */
struct wlgpu_win { int refs; uint32_t detach_gen; };
int wlgpu_init(const char *p) { (void)p; return 0; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return 0; }
int wlgpu_has_ubwc(void) { return 0; }
int wlgpu_has_sc(void) { return 0; }
int wlgpu_has_sync_fd(void) { return 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { (void)cb; }
struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h, uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)fd; (void)w; (void)h; (void)o; (void)s; (void)f; (void)m; return NULL;
}
void wlgpu_free_dmabuf(struct wlgpu_buf *b) { (void)b; }
struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (!*winp) {
        *winp = calloc(1, sizeof(**winp));
        if (*winp) (*winp)->refs = 1;
    }
    return *winp;
}
void wlgpu_win_ref(struct wlgpu_win *w) { if (w) w->refs++; }
void wlgpu_win_unref(struct wlgpu_win *w) { if (w && --w->refs == 0) free(w); }
uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *w) { return w ? ++w->detach_gen : 0; }
uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *w) { return w ? w->detach_gen : 0; }
void wlgpu_win_set_tx_wake(struct wlgpu_win *w, int e, int wk) { (void)w; (void)e; (void)wk; }
uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *w, uint64_t *u) { (void)w; if (u) *u = 0; return 0; }
int wlgpu_win_lock_op(struct wlgpu_win *w, uint32_t g) { return w && w->detach_gen == g; }
void wlgpu_win_unlock_op(struct wlgpu_win *w) { (void)w; }
int wlgpu_present_rect(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *fd) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)fd; return 0;
}
int wlgpu_present_rect_try(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *fd) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)mb; (void)fd; return 0;
}
int wlgpu_present_shm(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opq, const uint8_t *px, uint32_t st, uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz; (void)opq;
    (void)px; (void)st; (void)bw; (void)bh; (void)sx; (void)sy; (void)sw; (void)sh; return 0;
}
int wlgpu_present_rgba(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, const uint32_t *px, uint32_t wp, uint32_t hp) { (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)px; (void)wp; (void)hp; return 0; }
void wlgpu_cursor_move(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, int v) { (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)v; }
void wlgpu_win_set_rect(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                        int32_t z, int v) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)v;
}
void wlgpu_win_detach(struct wlgpu_win *w) { (void)w; }
void wlgpu_win_destroy(struct wlgpu_win **w) {
    if (w && *w) {
        struct wlgpu_win *gw = *w;
        *w = NULL;
        wlgpu_win_unref(gw);
    }
}
void wlgpu_wait_idle(void) {}

/* --- JNI exports from wl_jni.c we call directly --- */
extern void Java_today_honkai_oronix_WaylandServer_nativePointer(
    JNIEnv *, jclass, jint, jint, jint, jint, jfloat, jfloat, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerRelative(
    JNIEnv *, jclass, jint, jfloat, jfloat, jlong);
extern void Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(
    JNIEnv *, jclass, jint);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(
    JNIEnv *, jclass, jint);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
    JNIEnv *, jclass, jint, jboolean);

/* --- Mock JNI environment to capture CB_PTR_LOCK callbacks --- */
static struct {
    int win_id;
    int locked;
} g_lock_cbs[32];
static int g_nlock_cbs = 0;

static void mock_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, ...) {
    (void)env; (void)cls;
    va_list ap;
    va_start(ap, mid);
    if (mid == g_mid_ptr_lock) {
        int wid = va_arg(ap, int);
        int locked = va_arg(ap, int);
        assert(g_nlock_cbs < 32);
        g_lock_cbs[g_nlock_cbs].win_id = wid;
        g_lock_cbs[g_nlock_cbs].locked = locked;
        g_nlock_cbs++;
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

/* --- Wire message capture & parser --- */
struct ev_msg {
    uint32_t obj;
    uint16_t op;
    uint32_t args[16];
    size_t plen;
    uint8_t raw[256];
};

static struct ev_msg g_evs[256];
static int g_nevs = 0;

static void drain_client_out(int cidx, int peer_fd) {
    struct wl_client *c = &g_clients[cidx];
    client_flush(c);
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
        e->plen = sz - 8;
        if (e->plen > 0) {
            assert(e->plen <= sizeof(e->raw));
            memcpy(e->raw, buf + off + 8, e->plen);
            size_t nwords = e->plen / 4;
            if (nwords > 16) nwords = 16;
            memcpy(e->args, e->raw, nwords * 4);
        }
        off += sz;
    }
    assert(off == (size_t)n);
}

static void clear_evs(void) { g_nevs = 0; }
static void clear_lock_cbs(void) { g_nlock_cbs = 0; }

static void send_req(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    pthread_mutex_lock(&g_lock);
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
static void send_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    send_req(cidx, reg, 0, &m);
}
static void send_constraint(int cidx, uint32_t mgr, uint16_t op,
                            uint32_t id, uint32_t surf, uint32_t ptr, uint32_t reg, uint32_t life) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id); mb_u32(&m, surf); mb_u32(&m, ptr); mb_u32(&m, reg); mb_u32(&m, life);
    send_req(cidx, mgr, op, &m);
}

static int setup_client(int cidx, int *peer_fd_out) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sp) == 0);
    memset(&g_clients[cidx], 0, sizeof(g_clients[cidx]));
    g_clients[cidx].in_use = 1;
    g_clients[cidx].fd = sp[0];
    g_clients[cidx].next_srv_id = WL_SERVER_ID_START;
    obj_set(&g_clients[cidx], 1, OBJ_DISPLAY, 1, NULL, 0);
    *peer_fd_out = sp[1];
    return cidx;
}

static int find_ev(uint32_t obj, uint16_t op, int start) {
    for (int i = start; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) return i;
    }
    return -1;
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_ptr_lock = (jmethodID)17;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 240;

    int peer = -1;
    int cidx = setup_client(0, &peer);

    /* 1. Verify registry advertises zwp_relative_pointer_manager_v1 (v1) & zwp_pointer_constraints_v1 (v1) */
    send_u32_1(cidx, 1, 1, 2); /* wl_display.get_registry(2) */
    drain_client_out(cidx, peer);
    int saw_rel = 0, saw_constr = 0;
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == 2 && g_evs[i].op == 0) {
            uint32_t gid = g_evs[i].args[0];
            uint32_t slen = g_evs[i].args[1];
            const char *name = (const char *)(g_evs[i].raw + 8);
            uint32_t ver = 0;
            memcpy(&ver, g_evs[i].raw + 8 + align4(slen), 4);
            if (gid == G_REL_PTR && strcmp(name, "zwp_relative_pointer_manager_v1") == 0 && ver == 1) saw_rel = 1;
            if (gid == G_PTR_CONSTR && strcmp(name, "zwp_pointer_constraints_v1") == 0 && ver == 1) saw_constr = 1;
        }
    }
    assert(saw_rel && saw_constr);

    /* Bind core + new globals and create a mapped toplevel window */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(cidx, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx, 2, G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1, 6);
    send_bind(cidx, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 7);
    send_bind(cidx, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 8);

    send_u32_1(cidx, 3, 0, 10); /* create_surface(10) */
    send_u32_2(cidx, 4, 2, 11, 10); /* get_xdg_surface(11, 10) */
    send_u32_1(cidx, 11, 1, 12); /* get_toplevel(12) */
    send_u32_2(cidx, 8, 1, 13, 10); /* get_fractional_scale(13, 10) */
    send_req(cidx, 10, 6, NULL); /* wl_surface.commit -> maps window */

    struct wl_surf *surf = surf_get(&g_clients[cidx], 10);
    assert(surf && surf->win_idx >= 0);
    struct wl_win *win = &g_wins[surf->win_idx];
    int wid = win->win_id;
    /* Virtual resolution 1920x1280 rendered in 3000x2000 view at 2.0x fractional scale (scale120=240)
     * => logical size 960x640; view_to_log factor = (1920/3000) * (120/240) = 0.32 */
    win->disp_w = 3000; win->disp_h = 2000;
    win->phys_w = 1920; win->phys_h = 1280;
    win->scale120 = 240;
    win->focused = 1;
    surf->c_dw = 960; surf->c_dh = 640;

    send_u32_1(cidx, 5, 0, 20); /* wl_seat.get_pointer(20) */
    send_u32_2(cidx, 6, 1, 21, 20); /* zwp_relative_pointer_manager_v1.get_relative_pointer(21, 20) */
    drain_client_out(cidx, peer);
    clear_evs();
    clear_lock_cbs();

    /* 2. Normal unlocked motion: first enter has no jump; second move emits motion + scaled relative_motion + frame */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 100, 300.0f, 200.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(20, 0, 0) >= 0); /* wl_pointer.enter */
    assert(find_ev(20, 2, 0) >= 0); /* wl_pointer.motion */
    assert(find_ev(21, 0, 0) < 0);  /* no bogus jump on first enter */
    assert(find_ev(20, 5, 0) >= 0); /* wl_pointer.frame */

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 110, 330.0f, 220.0f, 0);
    drain_client_out(cidx, peer);
    int mi = find_ev(20, 2, 0), ri = find_ev(21, 0, 0), fi = find_ev(20, 5, 0);
    assert(mi >= 0 && ri >= 0 && fi > ri);
    /* dx_view=30 -> dvx=19.2 -> dlog=9.6 -> fixed=round(9.6*256)=2458
     * dy_view=20 -> dvy=12.8 -> dlog=6.4 -> fixed=round(6.4*256)=1638 */
    assert(g_evs[ri].args[0] == 0 && g_evs[ri].args[1] == 110000U);
    assert((int32_t)g_evs[ri].args[2] == 2458 && (int32_t)g_evs[ri].args[3] == 1638);
    assert((int32_t)g_evs[ri].args[4] == 2458 && (int32_t)g_evs[ri].args[5] == 1638);

    /* 3. Lock pointer (PERSISTENT, NULL region) -> activates immediately + CB_PTR_LOCK(true) */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 30, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx, peer);
    assert(find_ev(30, 0, 0) >= 0); /* zwp_locked_pointer_v1.locked */
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid && g_lock_cbs[0].locked == 1);

    /* Fallback non-captured motion while locked suppresses wl_pointer.motion, emits relative_motion + frame */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 120, 340.0f, 210.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(20, 2, 0) < 0); /* wl_pointer.motion suppressed */
    ri = find_ev(21, 0, 0);
    assert(ri >= 0 && find_ev(20, 5, ri) > ri);
    /* dx_view=+10 -> fixed=819, dy_view=-10 -> fixed=-819 */
    assert((int32_t)g_evs[ri].args[2] == 819 && (int32_t)g_evs[ri].args[3] == -819);

    /* Captured relative motion (64-bit utime_hi/lo + RAW 1:1 counts independent of disp/phys & scale120) */
    clear_evs();
    int64_t tus64 = ((int64_t)0x00000002LL << 32) | 0x00001234LL;
    Java_today_honkai_oronix_WaylandServer_nativePointerRelative(&g_mock_env, g_cls, wid, 50.0f, -25.0f, tus64);
    drain_client_out(cidx, peer);
    assert(find_ev(20, 2, 0) < 0);
    ri = find_ev(21, 0, 0);
    assert(ri >= 0 && find_ev(20, 5, ri) > ri);
    assert(g_evs[ri].args[0] == 2U && g_evs[ri].args[1] == 0x1234U);
    /* Raw counts: 50 * 256 = 12800, -25 * 256 = -6400 (never attenuated by 0.32x virtual/HiDPI scale) */
    assert((int32_t)g_evs[ri].args[2] == 12800 && (int32_t)g_evs[ri].args[3] == -6400);
    assert((int32_t)g_evs[ri].args[4] == 12800 && (int32_t)g_evs[ri].args[5] == -6400);
    /* Saturation & NaN guard in to_fixed_raw */
    assert(to_fixed_raw(1e12) == INT32_MAX);
    assert(to_fixed_raw(-1e12) == INT32_MIN);
    assert(to_fixed_raw(0.0 / 0.0) == 0);

    /* Captured buttons (kind 5/6) and scroll (kind 3) still deliver while locked */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 5, 130, 0.0f, 0.0f, 0x112);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 3, 131, 15.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 6, 132, 0.0f, 0.0f, 0x112);
    drain_client_out(cidx, peer);
    int b1 = find_ev(20, 3, 0);
    assert(b1 >= 0 && g_evs[b1].args[2] == 0x112 && g_evs[b1].args[3] == 1U);
    assert(find_ev(20, 4, b1) >= 0); /* wl_pointer.axis */
    int b2 = find_ev(20, 3, b1 + 1);
    assert(b2 >= 0 && g_evs[b2].args[2] == 0x112 && g_evs[b2].args[3] == 0U);

    /* 4. set_cursor_position_hint (double-buffered on wl_surface.commit) + warp on destroy */
    clear_evs(); clear_lock_cbs();
    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, 100 * 256 + 128); /* 100.5 */
        mb_i32(&m, 200 * 256 + 64);  /* 200.25 */
        send_req(cidx, 30, 1, &m);   /* set_cursor_position_hint */
    }
    send_req(cidx, 10, 6, NULL); /* wl_surface.commit */
    send_req(cidx, 30, 0, NULL); /* zwp_locked_pointer_v1.destroy */
    drain_client_out(cidx, peer);
    assert(find_ev(30, 1, 0) < 0); /* MUST NOT send unlocked() after client destroy */
    mi = find_ev(20, 2, 0);
    assert(mi >= 0 && (int32_t)g_evs[mi].args[1] == 100 * 256 + 128 && (int32_t)g_evs[mi].args[2] == 200 * 256 + 64);
    assert(find_ev(20, 5, mi) > mi);
    assert(find_ev(1, 1, 0) >= 0); /* wl_display.delete_id */
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid && g_lock_cbs[0].locked == 0);

    /* First normal move after captured relative + hint warp must NOT produce a giant delta jump */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 140, 900.0f, 800.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(20, 2, 0) >= 0);
    assert(find_ev(21, 0, 0) < 0); /* ptr_view_valid was cleared, so zero jump! */

    /* 5. Oneshot lock: host unlock sends unlocked() + clamped hint warp + CB_PTR_LOCK(0) and NEVER reactivates */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 31, 10, 20, 0, PTR_LIFETIME_ONESHOT);
    drain_client_out(cidx, peer);
    assert(find_ev(31, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, -50 * 256);    /* clamp to 0 */
        mb_i32(&m, 99999 * 256);  /* clamp to 640*256 - 1 */
        send_req(cidx, 31, 1, &m);
    }
    send_req(cidx, 10, 6, NULL);
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, wid);
    drain_client_out(cidx, peer);
    int ui = find_ev(31, 1, 0);
    mi = find_ev(20, 2, 0);
    assert(ui >= 0 && mi > ui); /* unlocked() then warped motion */
    assert((int32_t)g_evs[mi].args[1] == 0 && (int32_t)g_evs[mi].args[2] == 640 * 256 - 1);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);
    /* Focus cycle & motion must NOT reactivate defunct oneshot */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 150, 100.0f, 100.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(31, 0, 0) < 0 && g_nlock_cbs == 0);
    send_req(cidx, 31, 0, NULL); /* destroy defunct oneshot */
    drain_client_out(cidx, peer);

    /* 6. Persistent lock reactivates across focus loss -> regain */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 32, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx, peer);
    assert(find_ev(32, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    assert(find_ev(32, 1, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);
    assert(find_ev(32, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_TRUE);

    /* 6b. Ctrl+Alt+G escape on PERSISTENT lock inhibits 1px re-lock loop across motion/scroll/commit/recreate */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, wid);
    drain_client_out(cidx, peer);
    assert(find_ev(32, 1, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Motion (kind=0), scroll (kind=3), commit, and client recreating lock MUST NOT re-lock while inhibited */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 151, 101.0f, 100.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 3, 152, 15.0f, 0.0f, 0);
    send_req(cidx, 10, 6, NULL); /* wl_surface.commit */
    drain_client_out(cidx, peer);
    assert(find_ev(32, 0, 0) < 0 && g_nlock_cbs == 0);

    send_req(cidx, 32, 0, NULL); /* aggressive client destroys and recreates lock_pointer */
    drain_client_out(cidx, peer);
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 36, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx, peer);
    assert(find_ev(36, 0, 0) < 0 && g_nlock_cbs == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Explicit non-captured mouse click (kind=1) clears inhibition and re-locks */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 153, 100.0f, 100.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 2, 154, 100.0f, 100.0f, 0x110);
    drain_client_out(cidx, peer);
    assert(find_ev(36, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_TRUE);
    send_req(cidx, 36, 0, NULL); /* destroy */
    drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* 7. confine_pointer with wl_region + immediate wl_region destroy + clamping + set_region commit */
    clear_evs(); clear_lock_cbs();
    send_u32_1(cidx, 3, 1, 40); /* create_region(40) */
    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, 50); mb_i32(&m, 40); mb_i32(&m, 100); mb_i32(&m, 80); /* [50..150) x [40..120) */
        send_req(cidx, 40, 1, &m); /* wl_region.add */
    }
    /* Pointer is currently at view (100, 100) => logical (32, 32), OUTSIDE [50..150) x [40..120) */
    send_constraint(cidx, 7, 2, 33, 10, 20, 40, PTR_LIFETIME_PERSISTENT);
    send_req(cidx, 40, 0, NULL); /* destroy region immediately -> must not UAF */
    drain_client_out(cidx, peer);
    assert(find_ev(33, 0, 0) < 0); /* outside region -> not confined yet */
    assert(g_nlock_cbs == 0);      /* confine never triggers Android pointer lock */

    /* Move pointer inside region: view (250, 250) => logical (80, 80) */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 160, 250.0f, 250.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(33, 0, 0) >= 0); /* zwp_confined_pointer_v1.confined */
    assert(g_nlock_cbs == 0);

    /* Move outside region to view (2000, 1500) => logical (640, 480) -> clamped to (149.996, 119.996) + raw delta */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 170, 2000.0f, 1500.0f, 0);
    drain_client_out(cidx, peer);
    mi = find_ev(20, 2, 0); ri = find_ev(21, 0, 0);
    assert(mi >= 0 && ri >= 0);
    assert((int32_t)g_evs[mi].args[1] == 150 * 256 - 1 && (int32_t)g_evs[mi].args[2] == 120 * 256 - 1);
    /* Raw unclamped delta: (2000-250)*0.32*256 = 143360, (1500-250)*0.32*256 = 102400 */
    assert((int32_t)g_evs[ri].args[2] == 143360 && (int32_t)g_evs[ri].args[3] == 102400);

    /* set_region(empty) + commit -> unconfined; set_region(NULL) + commit -> re-confined */
    clear_evs();
    send_u32_1(cidx, 3, 1, 41); /* empty region */
    send_u32_1(cidx, 33, 1, 41); /* zwp_confined_pointer_v1.set_region(41) */
    send_req(cidx, 41, 0, NULL);
    send_req(cidx, 10, 6, NULL); /* commit */
    drain_client_out(cidx, peer);
    assert(find_ev(33, 1, 0) >= 0); /* unconfined */

    clear_evs();
    send_u32_1(cidx, 33, 1, 0); /* set_region(NULL) */
    send_req(cidx, 10, 6, NULL); /* commit */
    drain_client_out(cidx, peer);
    assert(find_ev(33, 0, 0) >= 0); /* re-confined */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_TRUE);

    /* 7b. Ctrl+Alt+G escape (nativePointerUnlock) also escapes OBJ_CONFINED_PTR & inhibits re-confine until click */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, wid);
    drain_client_out(cidx, peer);
    assert(find_ev(33, 1, 0) >= 0); /* unconfined */
    assert(g_nlock_cbs == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_FALSE);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 175, 260.0f, 260.0f, 0);
    drain_client_out(cidx, peer);
    assert(find_ev(33, 0, 0) < 0); /* stays unconfined across motion */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_FALSE);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 176, 260.0f, 260.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 2, 177, 260.0f, 260.0f, 0x110);
    drain_client_out(cidx, peer);
    assert(find_ev(33, 0, 0) >= 0); /* re-confined on explicit click */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid) == JNI_TRUE);
    send_req(cidx, 33, 0, NULL); /* destroy */
    drain_client_out(cidx, peer);

    /* 8. wl_pointer.release while locked + surface destroy while locked: zero UAF, clean unlock */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 34, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx, peer);
    assert(find_ev(34, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    clear_evs(); clear_lock_cbs();
    send_req(cidx, 20, 1, NULL); /* wl_pointer.release */
    drain_client_out(cidx, peer);
    assert(find_ev(34, 1, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);
    /* Motion after pointer release must not send to dead rel_ptr 21 or crash */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerRelative(&g_mock_env, g_cls, wid, 10.0f, 10.0f, 999999);
    drain_client_out(cidx, peer);
    assert(find_ev(21, 0, 0) < 0);
    send_req(cidx, 21, 0, NULL); /* destroy inert rel_ptr */
    send_req(cidx, 34, 0, NULL); /* destroy inert locked_ptr */

    /* Re-acquire pointer, lock, then destroy surface before locked_ptr */
    send_u32_1(cidx, 5, 0, 22); /* get_pointer(22) */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx, 7, 1, 35, 10, 22, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx, peer);
    assert(find_ev(35, 0, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    clear_evs(); clear_lock_cbs();
    send_req(cidx, 10, 0, NULL); /* wl_surface.destroy */
    drain_client_out(cidx, peer);
    assert(find_ev(35, 1, 0) >= 0 && g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);
    send_req(cidx, 35, 0, NULL); /* destroy inert locked_ptr */
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer);

    /* 9. already_constrained protocol error (error code 1 on zwp_pointer_constraints_v1) */
    int peer2 = -1;
    int cidx2 = setup_client(1, &peer2);
    send_u32_1(cidx2, 1, 1, 2);
    send_bind(cidx2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx2, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx2, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 7);
    send_u32_1(cidx2, 3, 0, 10);
    send_u32_1(cidx2, 5, 0, 20);
    send_constraint(cidx2, 7, 1, 30, 10, 20, 0, PTR_LIFETIME_ONESHOT);
    drain_client_out(cidx2, peer2);
    clear_evs();
    send_constraint(cidx2, 7, 2, 31, 10, 20, 0, PTR_LIFETIME_PERSISTENT); /* duplicate -> protocol error! */
    drain_client_out(cidx2, peer2);
    int ei = find_ev(1, 0, 0); /* wl_display.error */
    assert(ei >= 0 && g_evs[ei].args[0] == 7U && g_evs[ei].args[1] == 1U);
    assert(g_clients[cidx2].dead == 1);
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx2);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer2);

    /* 10. Box64 client omits unwrapped data-control globals and suppresses wl_data_source callbacks */
    int peer3 = -1;
    int cidx3 = setup_client(2, &peer3);
    g_clients[cidx3].is_box64 = 1;
    clear_evs();
    send_u32_1(cidx3, 1, 1, 2); /* wl_display.get_registry(2) */
    drain_client_out(cidx3, peer3);
    int saw_data_mgr = 0, saw_ext_dc = 0, saw_wlr_dc = 0;
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == 2 && g_evs[i].op == 0) {
            uint32_t gid = g_evs[i].args[0];
            if (gid == G_DATA_MGR) saw_data_mgr = 1;
            if (gid == G_DATA_CTRL) saw_ext_dc = 1;
            if (gid == G_WLR_DATA_CTRL) saw_wlr_dc = 1;
        }
    }
    assert(saw_data_mgr == 1 && saw_ext_dc == 0 && saw_wlr_dc == 0);
    /* Binding core wl_data_device_manager and setting selection must not emit wl_data_source.send/cancelled */
    send_bind(cidx3, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx3, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx3, 2, G_DATA_MGR,   "wl_data_device_manager", 3, 8);
    send_u32_1(cidx3, 3, 0, 10); /* create_surface(10) */
    g_clients[cidx3].focused_kb_surf = 10;
    send_u32_2(cidx3, 8, 1, 11, 5); /* get_data_device(11, seat=5) */
    send_u32_1(cidx3, 8, 0, 12);    /* create_data_source(12) */
    {
        struct msg_buf m = {.n = 0};
        mb_str(&m, "text/plain;charset=utf-8");
        send_req(cidx3, 12, 0, &m); /* wl_data_source.offer */
    }
    drain_client_out(cidx3, peer3);
    clear_evs();
    send_u32_2(cidx3, 11, 1, 12, 1); /* wl_data_device.set_selection(src=12, serial=1) */
    drain_client_out(cidx3, peer3);
    assert(find_ev(12, 1, 0) < 0); /* no wl_data_source.send */
    assert(find_ev(12, 2, 0) < 0); /* no wl_data_source.cancelled */
    clear_evs();
    send_u32_2(cidx3, 11, 1, 0, 2); /* clear selection -> must not emit cancelled to Box64 client */
    drain_client_out(cidx3, peer3);
    assert(find_ev(12, 2, 0) < 0);
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx3);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer3);

    printf("ALL wl_pointer_constraints tests passed!\n");
    return 0;
}
