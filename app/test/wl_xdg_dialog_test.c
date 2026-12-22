/*
 * Host unit test for Oronix's Wayland xdg-dialog-v1 (stable v1) protocol:
 * global advertisement/binding, 3-state effective modal classification,
 * duplicate get_xdg_dialog already_used error, immediate set_modal/unset_modal,
 * manager destroy lifetime, dialog destroy reset, and inert anti-aliasing
 * across g_wins[] slot reuse after destroy_win.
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

/* --- Mock JNI environment capturing CB_OPEN / CB_CLOSE / CB_PARENT / CB_MODAL --- */
#define MOCK_MID_MODAL ((jmethodID)18)

struct cb_rec {
    enum cb_kind kind;
    int win_id;
    int arg0;
};

static struct cb_rec g_cb_log[64];
static int g_ncb_log = 0;
static int g_modal_mid_lookups = 0;

static jmethodID mock_get_static_mid(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    (void)env; (void)cls;
    if (strcmp(name, "onWindowModal") == 0 && strcmp(sig, "(II)V") == 0) {
        g_modal_mid_lookups++;
        return MOCK_MID_MODAL;
    }
    return NULL;
}

static void mock_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, ...) {
    (void)env; (void)cls;
    va_list ap;
    va_start(ap, mid);
    if (mid == g_mid_open) {
        int wid = va_arg(ap, int);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_OPEN, wid, 0 };
    } else if (mid == g_mid_close) {
        int wid = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_CLOSE, wid, 0 };
    } else if (mid == g_mid_parent) {
        int wid = va_arg(ap, int);
        int pid = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_PARENT, wid, pid };
    } else if (mid == MOCK_MID_MODAL) {
        int wid = va_arg(ap, int);
        int mode = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_MODAL, wid, mode };
    }
    va_end(ap);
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
static void clear_cbs(void) { g_ncb_log = 0; }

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

static void teardown_client(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_mock_env);
    close(peer_fd);
}

static int find_ev(uint32_t obj, uint16_t op, int start) {
    for (int i = start; i < g_nevs; i++) {
        if (g_evs[i].obj == obj && g_evs[i].op == op) return i;
    }
    return -1;
}

static int find_delete_id(uint32_t deleted_id) {
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == 1 && g_evs[i].op == 1 && g_evs[i].args[0] == deleted_id) return i;
    }
    return -1;
}

static struct wl_win *create_toplevel(int cidx, uint32_t comp_id, uint32_t xdg_id,
                                      uint32_t surf_id, uint32_t xsurf_id, uint32_t tl_id) {
    send_u32_1(cidx, comp_id, 0, surf_id);          /* wl_compositor.create_surface */
    send_u32_2(cidx, xdg_id, 2, xsurf_id, surf_id); /* xdg_wm_base.get_xdg_surface */
    send_u32_1(cidx, xsurf_id, 1, tl_id);           /* xdg_surface.get_toplevel */
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->win_idx >= 0);
    return &g_wins[s->win_idx];
}

int main(void) {
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_parent = (jmethodID)15;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 240;

    /* 1. Verify registry advertises xdg_wm_dialog_v1 (v1) as G_XDG_DIALOG (18),
     *    and a legacy client that never binds it maps with CB_MODAL(..., WL_MODAL_LEGACY_UNKNOWN = 0). */
    int peer0 = -1;
    int c0 = setup_client(0, &peer0);
    send_u32_1(c0, 1, 1, 2); /* wl_display.get_registry(2) */
    drain_client_out(c0, peer0);
    int saw_dialog = 0;
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == 2 && g_evs[i].op == 0) {
            uint32_t gid = g_evs[i].args[0];
            uint32_t slen = g_evs[i].args[1];
            const char *name = (const char *)(g_evs[i].raw + 8);
            uint32_t ver = 0;
            memcpy(&ver, g_evs[i].raw + 8 + align4(slen), 4);
            if (gid == G_XDG_DIALOG && gid == 18U &&
                strcmp(name, "xdg_wm_dialog_v1") == 0 && ver == 1U) {
                saw_dialog = 1;
            }
        }
    }
    assert(saw_dialog == 1);

    send_bind(c0, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(c0, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    assert(g_clients[c0].has_xdg_dialog_mgr == 0);

    clear_cbs();
    struct wl_win *w_leg1 = create_toplevel(c0, 3, 4, 10, 11, 12);
    int wid_leg1 = w_leg1->win_id;
    send_req(c0, 10, 6, NULL); /* wl_surface.commit -> initial map */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_leg1);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_leg1 &&
           g_cb_log[1].arg0 == WL_MODAL_LEGACY_UNKNOWN);

    /* Legacy child with set_parent before commit: CB_OPEN -> CB_PARENT -> CB_MODAL(0) */
    clear_cbs();
    struct wl_win *w_leg2 = create_toplevel(c0, 3, 4, 13, 14, 15);
    int wid_leg2 = w_leg2->win_id;
    send_u32_1(c0, 15, 1, 12); /* xdg_toplevel.set_parent(12) */
    send_req(c0, 13, 6, NULL); /* wl_surface.commit */
    assert(g_ncb_log == 3);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_leg2);
    assert(g_cb_log[1].kind == CB_PARENT && g_cb_log[1].win_id == wid_leg2 && g_cb_log[1].arg0 == wid_leg1);
    assert(g_cb_log[2].kind == CB_MODAL && g_cb_log[2].win_id == wid_leg2 &&
           g_cb_log[2].arg0 == WL_MODAL_LEGACY_UNKNOWN);
    teardown_client(c0, peer0);

    /* 2. Client that binds xdg_wm_dialog_v1 without calling get_xdg_dialog maps with MODAL_EXPLICIT_FALSE (1),
     *    and xdg_dialog_v1 lifecycle (default=1, set_modal=2, unset_modal=1, manager destroy, dialog destroy=1). */
    int peer1 = -1;
    int c1 = setup_client(1, &peer1);
    send_u32_1(c1, 1, 1, 2);
    send_bind(c1, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(c1, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(c1, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);
    assert(g_clients[c1].has_xdg_dialog_mgr == 1);
    drain_client_out(c1, peer1);
    clear_evs();

    /* 2a. Window without get_xdg_dialog maps with WL_MODAL_EXPLICIT_FALSE (1) */
    clear_cbs();
    struct wl_win *w_plain = create_toplevel(c1, 3, 4, 10, 11, 12);
    int wid_plain = w_plain->win_id;
    send_req(c1, 10, 6, NULL);
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_plain);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_plain &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* 2b. Window with get_xdg_dialog before commit: default state is EXPLICIT_FALSE (1), aux stores win_id */
    clear_cbs();
    struct wl_win *w_dlg = create_toplevel(c1, 3, 4, 20, 21, 22);
    int wid_dlg = w_dlg->win_id;
    send_u32_2(c1, 5, 1, 30, 22); /* xdg_wm_dialog_v1.get_xdg_dialog(30, 22) */
    struct wl_obj *dlg_obj = obj_get(&g_clients[c1], 30);
    assert(dlg_obj && dlg_obj->type == OBJ_XDG_DIALOG);
    assert(dlg_obj->ptr == NULL);
    assert(dlg_obj->aux == (uint32_t)wid_dlg);
    assert(w_dlg->dialog_id == 30U && w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 0); /* unmapped: no CB_MODAL yet */

    send_req(c1, 20, 6, NULL); /* initial map */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_dlg);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_dlg &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Immediate set_modal (op 1) without commit -> CB_MODAL(..., 2) */
    clear_cbs();
    send_req(c1, 30, 1, NULL);
    assert(w_dlg->dialog_modal == 1);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Immediate unset_modal (op 2) without commit -> CB_MODAL(..., 1) */
    clear_cbs();
    send_req(c1, 30, 2, NULL);
    assert(w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Destroy xdg_wm_dialog_v1 manager (op 0): existing xdg_dialog_v1 (30) stays valid */
    clear_evs(); clear_cbs();
    send_req(c1, 5, 0, NULL);
    drain_client_out(c1, peer1);
    assert(find_delete_id(5) >= 0);
    assert(g_clients[c1].has_xdg_dialog_mgr == 1);

    send_req(c1, 30, 1, NULL); /* set_modal still works after manager destroy */
    assert(w_dlg->dialog_modal == 1);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Destroy xdg_dialog_v1 (op 0): resets dialog_id/dialog_modal and emits CB_MODAL(..., 1) */
    clear_evs(); clear_cbs();
    send_req(c1, 30, 0, NULL);
    drain_client_out(c1, peer1);
    assert(find_delete_id(30) >= 0);
    assert(w_dlg->dialog_id == 0U && w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Re-bind manager and verify pre-map set_modal maps directly as WL_MODAL_EXPLICIT_TRUE (2) */
    send_bind(c1, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 6);
    clear_cbs();
    struct wl_win *w_pre = create_toplevel(c1, 3, 4, 23, 24, 25);
    int wid_pre = w_pre->win_id;
    send_u32_2(c1, 6, 1, 31, 25); /* get_xdg_dialog(31, 25) */
    send_req(c1, 31, 1, NULL);    /* set_modal before commit */
    assert(g_ncb_log == 0);       /* not mapped yet */
    send_req(c1, 23, 6, NULL);    /* initial commit -> maps directly with modal=2 */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_pre);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_pre &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Re-attaching a new dialog on w_dlg after destroying dialog 30 succeeds */
    clear_cbs();
    send_u32_2(c1, 6, 1, 32, 22);
    assert(w_dlg->dialog_id == 32U && w_dlg->dialog_modal == 0);
    send_req(c1, 32, 1, NULL);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);
    teardown_client(c1, peer1);

    /* 3. Duplicate get_xdg_dialog on the same toplevel emits protocol error already_used (code 0) */
    int peer2 = -1;
    int c2 = setup_client(2, &peer2);
    send_u32_1(c2, 1, 1, 2);
    send_bind(c2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(c2, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(c2, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);
    (void)create_toplevel(c2, 3, 4, 10, 11, 12);
    send_u32_2(c2, 5, 1, 30, 12); /* first dialog -> ok */
    assert(g_clients[c2].dead == 0);
    drain_client_out(c2, peer2);
    clear_evs();

    send_u32_2(c2, 5, 1, 31, 12); /* duplicate dialog -> already_used (0) */
    drain_client_out(c2, peer2);
    int ei = find_ev(1, 0, 0); /* wl_display.error */
    assert(ei >= 0);
    assert(g_evs[ei].args[0] == 5U); /* object id = xdg_wm_dialog_v1 */
    assert(g_evs[ei].args[1] == 0U); /* error code 0 = already_used */
    assert(strcmp((const char *)(g_evs[ei].raw + 12), "already_used") == 0);
    assert(g_clients[c2].dead == 1);
    teardown_client(c2, peer2);

    /* 4. Inert behavior after destroy_win + exact g_wins[] slot reuse anti-aliasing test */
    int peer3 = -1;
    int c3 = setup_client(3, &peer3);
    send_u32_1(c3, 1, 1, 2);
    send_bind(c3, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(c3, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(c3, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);

    struct wl_win *w_old = create_toplevel(c3, 3, 4, 10, 11, 12);
    int old_slot_idx = (int)(w_old - g_wins);
    int old_wid = w_old->win_id;
    send_u32_2(c3, 5, 1, 50, 12); /* dialog 50 -> w_old */
    send_req(c3, 50, 1, NULL);    /* set_modal */
    send_req(c3, 10, 6, NULL);    /* map w_old */
    assert(w_old->dialog_id == 50U && w_old->dialog_modal == 1);

    /* Destroy toplevel/surface while keeping dialog 50 alive */
    clear_cbs();
    send_req(c3, 12, 0, NULL); /* xdg_toplevel.destroy -> destroy_win */
    send_req(c3, 11, 0, NULL); /* xdg_surface.destroy */
    send_req(c3, 10, 0, NULL); /* wl_surface.destroy */
    assert(g_wins[old_slot_idx].in_use == 0);
    assert(g_wins[old_slot_idx].dialog_id == 0U);
    assert(g_wins[old_slot_idx].dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_CLOSE && g_cb_log[0].win_id == old_wid);

    /* Allocate a new window and verify it reuses the EXACT same g_wins[] slot with a fresh win_id */
    clear_cbs();
    struct wl_win *w_new = create_toplevel(c3, 3, 4, 20, 21, 22);
    assert((int)(w_new - g_wins) == old_slot_idx);
    assert(w_new->win_id > old_wid);
    int new_wid = w_new->win_id;
    send_req(c3, 20, 6, NULL); /* map w_new -> non-modal (1) */
    assert(g_ncb_log == 2 && g_cb_log[1].kind == CB_MODAL &&
           g_cb_log[1].win_id == new_wid && g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Requests on stale/inert dialog 50 MUST NOT crash, emit CB_MODAL, or alias w_new */
    clear_cbs(); clear_evs();
    send_req(c3, 50, 1, NULL); /* inert set_modal */
    send_req(c3, 50, 2, NULL); /* inert unset_modal */
    send_req(c3, 50, 1, NULL); /* inert set_modal */
    assert(g_ncb_log == 0);
    assert(w_new->dialog_id == 0U && w_new->dialog_modal == 0);

    /* Attach a real dialog 51 to w_new and set modal, then destroy inert dialog 50 */
    send_u32_2(c3, 5, 1, 51, 22);
    send_req(c3, 51, 1, NULL);
    assert(w_new->dialog_id == 51U && w_new->dialog_modal == 1);
    drain_client_out(c3, peer3);
    clear_cbs(); clear_evs();

    send_req(c3, 50, 0, NULL); /* destroy inert dialog 50 */
    drain_client_out(c3, peer3);
    assert(find_delete_id(50) >= 0);
    assert(g_ncb_log == 0); /* must NOT reset or emit CB_MODAL for w_new */
    assert(w_new->dialog_id == 51U && w_new->dialog_modal == 1);
    assert(obj_get(&g_clients[c3], 50) == NULL);

    /* Destroy live dialog 51 cleanly */
    clear_cbs(); clear_evs();
    send_req(c3, 51, 0, NULL);
    drain_client_out(c3, peer3);
    assert(find_delete_id(51) >= 0);
    assert(w_new->dialog_id == 0U && w_new->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == new_wid && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);
    teardown_client(c3, peer3);

    /* Verify drain_cbs resolved WaylandServer.onWindowModal(II)V once and cached it */
    assert(g_modal_mid_lookups == 1);

    printf("ALL wl_xdg_dialog tests passed!\n");
    return 0;
}
