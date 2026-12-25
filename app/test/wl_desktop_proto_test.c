/*
 * Host unit tests for Stage 1A Wayland protocol extensions & A2 fixes:
 *   Suite 1: zxdg_decoration_manager_v1 / OBJ_DECO CSD/SSD negotiation & slot-reuse anti-UAF
 *   Suite 2: xdg_toplevel ops 4..13 (show_window_menu phys px, move/resize guards, limits, max/fs/min + configure ack)
 *   Suite 3: send_win_configure states[10] (MAX/FS/RESIZING/ACT/TILED_*) & nativeSetFocus sync
 *   Suite 4: place_popup cross-parent Desktop canvas bounds & negative desk_x signed rounding
 *   Suite 5: A2 fixes (Desktop skips stream_fit_active, root never hardcoded opaque=1, CSD_CROP UV, 0x0 exit restore)
 *   Suite 6: Local Desktop pointer lock (no stream_ptr_locked wait), VSYNC(0x1U) flag, coalesced CB_DESKTOP_VSYNC
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

enum {
    MID_OPEN = 1,
    MID_CLOSE = 2,
    MID_VSYNC = 4,
    MID_POPUP_OPEN = 5,
    MID_POPUP_CLOSE = 6,
    MID_PTR_LOCK = 17,
    MID_MODAL = 18,
    MID_DECO = 20,
    MID_TOPLEVEL_REQ = 21,
    MID_TOPLEVEL_LIMITS = 22,
    MID_DESKTOP_VSYNC = 23,
};

struct cb_rec {
    int mid;
    int a0, a1, a2, a3, a4;
};

#define MAX_CB_RECS 128
static struct cb_rec g_cb_recs[MAX_CB_RECS];
static int g_ncb_recs = 0;

static void clear_cb_recs(void) { g_ncb_recs = 0; }

static jmethodID proto_get_mid(JNIEnv *e, jclass c, const char *name, const char *sig) {
    (void)e; (void)c; (void)sig;
    if (strcmp(name, "onWindowDecoration") == 0) return (jmethodID)MID_DECO;
    if (strcmp(name, "onWindowToplevelRequest") == 0) return (jmethodID)MID_TOPLEVEL_REQ;
    if (strcmp(name, "onWindowLimits") == 0) return (jmethodID)MID_TOPLEVEL_LIMITS;
    if (strcmp(name, "onDesktopVsyncRequest") == 0) return (jmethodID)MID_DESKTOP_VSYNC;
    if (strcmp(name, "onWindowModal") == 0) return (jmethodID)MID_MODAL;
    return NULL;
}

static void proto_call_void(JNIEnv *e, jclass c, jmethodID mid, va_list ap) {
    (void)e; (void)c;
    if (g_ncb_recs >= MAX_CB_RECS) return;
    struct cb_rec *r = &g_cb_recs[g_ncb_recs++];
    memset(r, 0, sizeof(*r));
    r->mid = (int)(intptr_t)mid;
    if (r->mid == MID_DECO) {
        r->a0 = va_arg(ap, int);
        r->a1 = va_arg(ap, int); /* jboolean promoted to int */
        r->a2 = va_arg(ap, int);
        r->a3 = va_arg(ap, int);
    } else if (r->mid == MID_TOPLEVEL_REQ) {
        r->a0 = va_arg(ap, int);
        r->a1 = va_arg(ap, int);
        r->a2 = va_arg(ap, int);
        r->a3 = va_arg(ap, int);
    } else if (r->mid == MID_TOPLEVEL_LIMITS) {
        r->a0 = va_arg(ap, int);
        r->a1 = va_arg(ap, int);
        r->a2 = va_arg(ap, int);
        r->a3 = va_arg(ap, int);
        r->a4 = va_arg(ap, int);
    } else if (r->mid == MID_PTR_LOCK) {
        r->a0 = va_arg(ap, int);
        r->a1 = va_arg(ap, int);
    } else if (r->mid == MID_VSYNC || r->mid == MID_CLOSE) {
        r->a0 = va_arg(ap, int);
    }
}

static int count_cb(int mid) {
    int n = 0;
    for (int i = 0; i < g_ncb_recs; i++) if (g_cb_recs[i].mid == mid) n++;
    return n;
}

static const struct cb_rec *last_cb(int mid) {
    for (int i = g_ncb_recs - 1; i >= 0; i--) {
        if (g_cb_recs[i].mid == mid) return &g_cb_recs[i];
    }
    return NULL;
}

static void init_proto_env(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    wl_test_jni_reset();
    struct wl_test_jni_hooks h = {
        .get_static_mid = proto_get_mid,
        .call_static_void = proto_call_void,
    };
    wl_test_jni_set_hooks(&h);
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)MID_OPEN;
    g_mid_close = (jmethodID)MID_CLOSE;
    g_mid_vsync = (jmethodID)MID_VSYNC;
    g_mid_popup_open = (jmethodID)MID_POPUP_OPEN;
    g_mid_popup_close = (jmethodID)MID_POPUP_CLOSE;
    g_mid_ptr_lock = (jmethodID)MID_PTR_LOCK;
    g_mid_modal = (jmethodID)MID_MODAL;
    g_mid_deco_mode = (jmethodID)MID_DECO;
    g_mid_toplevel_req = (jmethodID)MID_TOPLEVEL_REQ;
    g_mid_toplevel_limits = (jmethodID)MID_TOPLEVEL_LIMITS;
    g_mid_desktop_vsync = (jmethodID)MID_DESKTOP_VSYNC;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 240; g_disp_refresh_mhz = 120000;
    clear_cb_recs();
}

static void bind_std_globals(int cidx) {
    wl_test_send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    wl_test_send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx, 2, G_XDG_BASE, "xdg_wm_base", 3, 4);
    wl_test_send_bind(cidx, 2, G_DECO_MGR, "zxdg_decoration_manager_v1", 1, 5);
    wl_test_send_bind(cidx, 2, G_SEAT, "wl_seat", 7, 6);
    wl_test_send_bind(cidx, 2, G_OUTPUT, "wl_output", 4, 7);
    wl_test_send_bind(cidx, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 8);
    wl_test_send_bind(cidx, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 4, 9);
    wl_test_send_bind(cidx, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 10);
    wl_test_send_bind(cidx, 2, G_PRESENTATION, "wp_presentation", 1, 11);
    wl_test_send_bind(cidx, 2, G_SUBCOMP, "wl_subcompositor", 1, 12);
    wl_test_send_u32_1(cidx, 6, 0, 13); /* wl_seat.get_pointer(13) */
}

static struct wl_win *create_win(int cidx, uint32_t sid, uint32_t xid, uint32_t tid, int do_commit) {
    wl_test_send_u32_1(cidx, 3, 0, sid);       /* create_surface */
    wl_test_send_u32_2(cidx, 4, 2, xid, sid);  /* get_xdg_surface */
    wl_test_send_u32_1(cidx, xid, 1, tid);     /* get_toplevel */
    if (do_commit) wl_test_send_req(cidx, sid, 6, NULL);
    struct wl_surf *s = surf_get(&g_clients[cidx], sid);
    assert(s && s->win_idx >= 0);
    return &g_wins[s->win_idx];
}

static void set_desk_win(jlong tok, int wid, int lw, int lh, int s120, int wm, int culled) {
    struct wl_test_int_array w = { .len = 1, .data = { wid } };
    struct wl_test_int_array l = { .len = 2, .data = { lw, lh } };
    struct wl_test_int_array s = { .len = 1, .data = { s120 } };
    struct wl_test_int_array f = { .len = 1, .data = { wm } };
    struct wl_test_int_array c = { .len = 1, .data = { culled } };
    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
        &g_wl_jni_env, g_cls, tok, (jintArray)&w, (jintArray)&l,
        (jintArray)&s, (jintArray)&f, (jintArray)&c, 1, 120.0f);
}

/* Suite 1: OBJ_DECO lifecycle, CSD/SSD negotiation, duplicate error, slot-reuse anti-UAF */
static void test_suite1_deco_lifecycle_and_safe_lookup(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    clear_cb_recs();

    /* Bind deco BEFORE initial commit -> emitted on map with SSD in rootless */
    struct wl_win *w1 = create_win(cidx, 20, 21, 22, 0);
    int wid1 = w1->win_id;
    wl_test_send_u32_2(cidx, 5, 1, 23, 22); /* get_toplevel_decoration(23, 22) */
    wl_test_send_u32_1(cidx, 23, 1, WL_DECO_MODE_CLIENT); /* request CSD */
    assert(w1->deco_bound == 1 && w1->deco_client_req == WL_DECO_MODE_CLIENT);
    assert(count_cb(MID_DECO) == 0); /* not mapped yet */

    wl_test_send_req(cidx, 20, 6, NULL); /* initial commit -> map */
    const struct cb_rec *dc = last_cb(MID_DECO);
    assert(dc && dc->a0 == wid1 && dc->a1 == 1 &&
           dc->a2 == WL_DECO_MODE_CLIENT && dc->a3 == WL_DECO_MODE_SERVER);

    /* Rootless attach always configures SSD (mode=2) even when client asked for CSD */
    ANativeWindow nw1 = { .dummy = 1 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&nw1, 1200, 800, 1200, 800, 240, 0) == JNI_TRUE);
    wl_test_drain_client_out(cidx, peer);
    int ev = wl_test_find_last_ev(23, 0); /* zxdg_toplevel_decoration_v1.configure */
    assert(ev >= 0 && g_wl_evs[ev].args[0] == WL_DECO_MODE_SERVER);
    assert(w1->deco_mode_sent == WL_DECO_MODE_SERVER);

    /* Entering Desktop mode negotiates CSD (mode=1) because client requested CLIENT_SIDE */
    ANativeWindow enc_nw = { .dummy = 2 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);
    wl_test_clear_evs();
    clear_cb_recs();
    set_desk_win(tok, wid1, 600, 400, 240, WL_DESK_STATE_ACTIVATED, 0);
    wl_test_drain_client_out(cidx, peer);
    ev = wl_test_find_last_ev(23, 0);
    assert(ev >= 0 && g_wl_evs[ev].args[0] == WL_DECO_MODE_CLIENT);
    assert(w1->deco_mode_sent == WL_DECO_MODE_CLIENT);
    dc = last_cb(MID_DECO);
    assert(dc && dc->a0 == wid1 && dc->a1 == 1 && dc->a3 == WL_DECO_MODE_CLIENT);

    /* Client unset_mode in Desktop -> falls back to SSD (mode=2) */
    wl_test_clear_evs();
    clear_cb_recs();
    wl_test_send_req(cidx, 23, 2, NULL); /* unset_mode */
    wl_test_drain_client_out(cidx, peer);
    ev = wl_test_find_last_ev(23, 0);
    assert(ev >= 0 && g_wl_evs[ev].args[0] == WL_DECO_MODE_SERVER);
    assert(w1->deco_client_req == WL_DECO_MODE_UNSET && w1->deco_mode_sent == WL_DECO_MODE_SERVER);

    /* Slot-reuse anti-UAF: destroy w1 while keeping OBJ_DECO(23) alive; create w2 reusing g_wins[0] */
    wl_test_send_req(cidx, 22, 0, NULL); /* xdg_toplevel.destroy */
    struct wl_win *w2 = create_win(cidx, 30, 31, 32, 1);
    assert(w2 == w1 && w2->win_id != wid1); /* same slot reused, new win_id */
    wl_test_send_u32_2(cidx, 5, 1, 33, 32); /* valid deco on w2 */
    assert(w2->deco_id == 33 && w2->deco_bound == 1);

    /* Stale OBJ_DECO(23) requests MUST be inert and MUST NOT touch w2! */
    wl_test_send_u32_1(cidx, 23, 1, WL_DECO_MODE_CLIENT);
    wl_test_send_req(cidx, 23, 0, NULL); /* destroy stale deco 23 */
    assert(w2->deco_id == 33 && w2->deco_bound == 1 && w2->deco_client_req == WL_DECO_MODE_UNSET);

    /* Duplicate get_toplevel_decoration on w2 sends protocol error already_constructed (code 1) */
    wl_test_clear_evs();
    wl_test_send_u32_2(cidx, 5, 1, 34, 32);
    wl_test_drain_client_out(cidx, peer);
    int err_ev = wl_test_find_ev(1, 0, 0); /* wl_display.error */
    assert(err_ev >= 0 && g_wl_evs[err_ev].args[0] == 5U && g_wl_evs[err_ev].args[1] == 1U);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 1: OBJ_DECO CSD/SSD negotiation, duplicate guard & slot-reuse anti-UAF\n");
}

/* Suite 2: xdg_toplevel ops 4..13 */
static void test_suite2_toplevel_ops_4_to_13(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);

    struct wl_win *w = create_win(cidx, 20, 21, 22, 0);
    int wid = w->win_id;
    /* Pre-map set_min_size / set_max_size with negative clamping */
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, -10); mb_i32(&m, 240);
        wl_test_send_req(cidx, 22, 8, &m); /* set_min_size */
    }
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 1600); mb_i32(&m, -5);
        wl_test_send_req(cidx, 22, 7, &m); /* set_max_size */
    }
    assert(w->min_w == 0 && w->min_h == 240 && w->max_w == 1600 && w->max_h == 0);
    assert(count_cb(MID_TOPLEVEL_LIMITS) == 0);

    clear_cb_recs();
    wl_test_send_req(cidx, 20, 6, NULL); /* initial commit -> emits CB_TOPLEVEL_LIMITS */
    const struct cb_rec *lim = last_cb(MID_TOPLEVEL_LIMITS);
    assert(lim && lim->a0 == wid && lim->a1 == 0 && lim->a2 == 240 && lim->a3 == 1600 && lim->a4 == 0);

    /* Open desktop sink and attach window at scale120=240 (2.0x) with window geometry offset (10, 20) */
    ANativeWindow enc_nw = { .dummy = 3 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);
    set_desk_win(tok, wid, 600, 400, 240, WL_DESK_STATE_ACTIVATED, 0);
    {
        struct msg_buf gm = {.n = 0};
        mb_i32(&gm, 10); mb_i32(&gm, 20); mb_i32(&gm, 600); mb_i32(&gm, 400);
        wl_test_send_req(cidx, 21, 3, &gm); /* set_window_geometry */
        wl_test_send_req(cidx, 20, 6, NULL);
    }

    /* op 4: show_window_menu(seat, serial, x=60, y=50) -> rel=(50,30) logical * 2.0x = (100,60) phys px */
    clear_cb_recs();
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 6); mb_u32(&m, 99); mb_i32(&m, 60); mb_i32(&m, 50);
        wl_test_send_req(cidx, 22, 4, &m);
    }
    const struct cb_rec *rq = last_cb(MID_TOPLEVEL_REQ);
    assert(rq && rq->a0 == wid && rq->a1 == WL_TOPLEVEL_REQ_SHOW_MENU && rq->a2 == 100 && rq->a3 == 60);

    /* op 5 (move) & op 6 (resize) REJECTED without active pointer/touch press */
    clear_cb_recs();
    wl_test_send_u32_2(cidx, 22, 5, 6, 101); /* move */
    wl_test_send_u32_3(cidx, 22, 6, 6, 102, 10); /* resize bottom-right (2|8=10) */
    assert(count_cb(MID_TOPLEVEL_REQ) == 0);

    /* Press mouse button -> move & valid resize ACCEPTED, invalid edges (top|bottom=3) REJECTED */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid, 0, 1, 10, 50.0f, 50.0f, 0x110);
    clear_cb_recs();
    wl_test_send_u32_2(cidx, 22, 5, 6, 201);
    rq = last_cb(MID_TOPLEVEL_REQ);
    assert(rq && rq->a1 == WL_TOPLEVEL_REQ_MOVE && rq->a3 == 201);

    clear_cb_recs();
    wl_test_send_u32_3(cidx, 22, 6, 6, 202, 3); /* invalid: top+bottom */
    assert(count_cb(MID_TOPLEVEL_REQ) == 0);
    wl_test_send_u32_3(cidx, 22, 6, 6, 203, 10); /* valid: bottom-right */
    rq = last_cb(MID_TOPLEVEL_REQ);
    assert(rq && rq->a1 == WL_TOPLEVEL_REQ_RESIZE && rq->a2 == 10 && rq->a3 == 203);

    /* ops 9..13: set/unset max, set/unset fs (with output u32), set_minimized + configure ack on 9..12 */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    clear_cb_recs();
    wl_test_send_req(cidx, 22, 9, NULL); /* set_maximized */
    assert(last_cb(MID_TOPLEVEL_REQ)->a1 == WL_TOPLEVEL_REQ_SET_MAXIMIZED);
    wl_test_send_req(cidx, 22, 10, NULL); /* unset_maximized */
    assert(last_cb(MID_TOPLEVEL_REQ)->a1 == WL_TOPLEVEL_REQ_UNSET_MAXIMIZED);
    wl_test_send_u32_1(cidx, 22, 11, 7); /* set_fullscreen(output=7) */
    assert(last_cb(MID_TOPLEVEL_REQ)->a1 == WL_TOPLEVEL_REQ_SET_FULLSCREEN);
    wl_test_send_req(cidx, 22, 12, NULL); /* unset_fullscreen */
    assert(last_cb(MID_TOPLEVEL_REQ)->a1 == WL_TOPLEVEL_REQ_UNSET_FULLSCREEN);
    wl_test_send_req(cidx, 22, 13, NULL); /* set_minimized */
    assert(last_cb(MID_TOPLEVEL_REQ)->a1 == WL_TOPLEVEL_REQ_SET_MINIMIZED);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(22, 0) == 4); /* 4 configure acks for ops 9..12 */

    /* Unfocused window cannot trigger show_window_menu or move */
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_wl_jni_env, g_cls, wid, JNI_FALSE);
    clear_cb_recs();
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 6); mb_u32(&m, 300); mb_i32(&m, 10); mb_i32(&m, 10);
        wl_test_send_req(cidx, 22, 4, &m);
    }
    assert(count_cb(MID_TOPLEVEL_REQ) == 0);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 2: xdg_toplevel ops 4..13, menu phys px, input guards & configure acks\n");
}

/* Suite 3: states[10] encoding & nativeSetFocus ACTIVATED sync */
static void test_suite3_states_array_and_focus_sync(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);

    struct wl_win *w = create_win(cidx, 20, 21, 22, 1);
    int wid = w->win_id;
    ANativeWindow enc_nw = { .dummy = 4 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    uint32_t all_states = WL_DESK_STATE_MAXIMIZED | WL_DESK_STATE_FULLSCREEN |
                          WL_DESK_STATE_RESIZING | WL_DESK_STATE_ACTIVATED |
                          WL_DESK_STATE_TILED_LEFT | WL_DESK_STATE_TILED_RIGHT |
                          WL_DESK_STATE_TILED_TOP | WL_DESK_STATE_TILED_BOTTOM;
    set_desk_win(tok, wid, 800, 600, 120, (int)all_states, 0);
    wl_test_drain_client_out(cidx, peer);

    int ev = wl_test_find_last_ev(22, 0); /* xdg_toplevel.configure */
    assert(ev >= 0);
    assert((int32_t)g_wl_evs[ev].args[0] == 800 && (int32_t)g_wl_evs[ev].args[1] == 600);
    uint32_t arr_bytes = g_wl_evs[ev].args[2];
    assert(arr_bytes == 8 * sizeof(uint32_t));
    for (uint32_t k = 0; k < 8; k++) {
        assert(g_wl_evs[ev].args[3 + k] == k + 1);
    }

    /* nativeSetFocus(false) clears WL_DESK_STATE_ACTIVATED and re-configures without state 4 */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_wl_jni_env, g_cls, wid, JNI_FALSE);
    wl_test_drain_client_out(cidx, peer);
    assert((w->wm_states & WL_DESK_STATE_ACTIVATED) == 0);
    ev = wl_test_find_last_ev(22, 0);
    assert(ev >= 0 && g_wl_evs[ev].args[2] == 7 * sizeof(uint32_t));

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 3: send_win_configure states[10] encoding & nativeSetFocus sync\n");
}

/* Suite 4: place_popup cross-parent desktop canvas bounds & signed phys_to_log */
static void test_suite4_popup_desktop_bounds(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);

    struct wl_win *w = create_win(cidx, 20, 21, 22, 1);
    int wid = w->win_id;
    ANativeWindow enc_nw = { .dummy = 5 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);
    set_desk_win(tok, wid, 400, 300, 120, WL_DESK_STATE_ACTIVATED, 0);

    /* Place floating 400x300 window at canvas (100, 100) on 1920x1080 desktop */
    w->desk_x = 100; w->desk_y = 100; w->desk_w = 1920; w->desk_h = 1080;

    /* Create positioner for a 250x400 menu anchored at (350, 250) with slide+flip (1|2|4|8=15) */
    wl_test_send_u32_1(cidx, 4, 1, 40); /* create_positioner(40) */
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 250); mb_i32(&m, 400);
        wl_test_send_req(cidx, 40, 1, &m); /* set_size(250, 400) */
    }
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 350); mb_i32(&m, 250); mb_i32(&m, 1); mb_i32(&m, 1);
        wl_test_send_req(cidx, 40, 2, &m); /* set_anchor_rect(350, 250, 1, 1) */
    }
    wl_test_send_u32_1(cidx, 40, 3, 8); /* anchor bottom-right */
    wl_test_send_u32_1(cidx, 40, 4, 8); /* gravity bottom-right */
    wl_test_send_u32_1(cidx, 40, 5, 15); /* slide_x|slide_y|flip_x|flip_y */

    wl_test_send_u32_1(cidx, 3, 0, 41); /* popup surface */
    wl_test_send_u32_2(cidx, 4, 2, 42, 41); /* xdg_surface */
    wl_test_send_u32_3(cidx, 42, 2, 43, 21, 40); /* get_popup(43, parent=21, pos=40) */
    struct wl_surf *ps = surf_get(&g_clients[cidx], 41);
    assert(ps && ps->popup_idx >= 0);
    struct wl_popup *p = &g_popups[ps->popup_idx];
    /* Allowed to spill outside 400x300 parent window cleanly! */
    assert(p->abs_x == 351 && p->abs_y == 251 && p->log_w == 250 && p->log_h == 400);

    /* Move window near right edge (desk_x=1600): menu [351..601] exceeds 1920-1600=320 -> flips left to 100 then slides flush to 70 ([70..320])! */
    w->desk_x = 1600;
    wl_test_send_u32_2(cidx, 43, 2, 40, 77); /* xdg_popup.reposition */
    assert(p->abs_x == 70 && p->abs_x + p->log_w == 320);

    /* Partially offscreen left (desk_x=-200): min_x = +200 slides menu into visible canvas [0..1920]! */
    w->desk_x = -200;
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 10); mb_i32(&m, 10); mb_i32(&m, 1); mb_i32(&m, 1);
        wl_test_send_req(cidx, 40, 2, &m);
    }
    wl_test_send_u32_2(cidx, 43, 2, 40, 78);
    assert(p->abs_x >= 200);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 4: place_popup cross-parent desktop canvas bounds & signed rounding\n");
}

/* Suite 5: A2 fixes (root opaque=0, CSD_CROP UV, Desktop skips stream_fit_active, 0x0 exit restore) */
static void test_suite5_a2_fixes_and_0x0_restore(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);

    /* w_pre exists BEFORE Desktop with saved 1080x2400@360; w_born is created INSIDE Desktop (0x0 pre-state) */
    struct wl_win *w_pre = create_win(cidx, 20, 21, 22, 1);
    int wid_pre = w_pre->win_id;
    ANativeWindow nw_pre = { .dummy = 10 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_pre, (jobject)&nw_pre, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);

    ANativeWindow enc_nw = { .dummy = 11 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);

    struct wl_win *w_born = create_win(cidx, 30, 31, 32, 1);
    int wid_born = w_born->win_id;
    assert(w_born->phys_w == 0 && w_born->phys_h == 0); /* 0x0 before desktop */

    {
        struct wl_test_int_array w = { .len = 2, .data = { wid_pre, wid_born } };
        struct wl_test_int_array l = { .len = 4, .data = { 500, 400, 400, 300 } };
        struct wl_test_int_array s = { .len = 2, .data = { 120, 120 } };
        struct wl_test_int_array f = { .len = 2, .data = { WL_DESK_STATE_ACTIVATED | WL_DESK_STATE_CSD_CROP, WL_DESK_STATE_ACTIVATED } };
        struct wl_test_int_array c = { .len = 2, .data = { 0, 0 } };
        Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
            &g_wl_jni_env, g_cls, tok, (jintArray)&w, (jintArray)&l,
            (jintArray)&s, (jintArray)&f, (jintArray)&c, 2, 120.0f);
    }

    /* Commit oversized CSD buffer (548x448 with window geometry (24,24,500,400)) on w_pre */
    wl_test_create_dmabuf(cidx, 9, 100, 101, 548, 448, 0x34325241, 1, 1);
    {
        struct msg_buf gm = {.n = 0};
        mb_i32(&gm, 24); mb_i32(&gm, 24); mb_i32(&gm, 500); mb_i32(&gm, 400);
        wl_test_send_req(cidx, 21, 3, &gm);
    }
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(w_pre->stream_fit_active == 0); /* Desktop NEVER uses stream_fit_active */

    /* Expand Desktop scene and verify: root opaque == 0 AND CSD_CROP computed exact normalized UVs */
    int32_t ints[WLGPU_SCENE_INT_STRIDE] = {
        WLGPU_SCENE_TYPE_WAYLAND_WINDOW, wid_pre, 0, 1000,
        (int32_t)(WLGPU_SCENE_FLAG_OPAQUE | WLGPU_SCENE_FLAG_CSD_CROP),
        (int32_t)0xFFFFFFFFU, 0, 0
    };
    float floats[WLGPU_SCENE_FLOAT_STRIDE] = {
        120.0f, 80.0f, 500.0f, 400.0f,
        0, 0, 0, 0,
        0.0f, 0.0f, 1.0f, 1.0f,
        12.0f, 1.0f, 0.0f, 0.0f
    };
    struct wlgpu_comp_layer out[8];
    int nl = wl_desktop_expand_scene_cb(ints, floats, 1, out, 8, 1920, 1080, NULL);
    assert(nl == 1);
    assert(out[0].kind == WLGPU_LAYER_WAYLAND_AHB);
    assert(out[0].opaque == 0); /* NEVER hardcoded opaque=1 on Desktop root! */
    assert((out[0].flags & WLGPU_LAYER_FLAG_UV_CROP) != 0);
    assert(fabsf(out[0].uv_u0 - (24.0f / 548.0f)) < 1e-4f);
    assert(fabsf(out[0].uv_v0 - (24.0f / 448.0f)) < 1e-4f);
    assert(fabsf(out[0].uv_u1 - (524.0f / 548.0f)) < 1e-4f);
    assert(fabsf(out[0].uv_v1 - (424.0f / 448.0f)) < 1e-4f);
    assert(w_pre->desk_x == 120 && w_pre->desk_y == 80 && w_pre->desk_w == 1920 && w_pre->desk_h == 1080);
    wlgpu_win_unref(out[0].gw);

    /* Exit Desktop (notifyRestore=true): w_pre restores 1080x2400@360, w_born restores g_disp (1920x1080@240), NOT 0x0! */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_drain_client_out(cidx, peer);
    assert(w_pre->phys_w == 1080 && w_pre->phys_h == 2400 && w_pre->scale120 == 360);
    assert(w_born->phys_w == 1920 && w_born->phys_h == 1080 && w_born->scale120 == 240 && w_born->unmaximized == 0);
    assert(wl_test_find_last_ev(32, 0) >= 0); /* w_born received rootless restore configure! */

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 5: A2 fixes (root alpha, CSD_CROP UV, no stream_fit, 0x0 exit restore)\n");
}

/* Suite 6: Local Desktop pointer lock, VSYNC(0x1U) presentation flag & coalesced CB_DESKTOP_VSYNC */
static void test_suite6_ptr_lock_vsync_and_coalesced_cb(void) {
    init_proto_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_std_globals(cidx);

    struct wl_win *w = create_win(cidx, 20, 21, 22, 1);
    int wid = w->win_id;
    ANativeWindow enc_nw = { .dummy = 12 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);
    set_desk_win(tok, wid, 800, 600, 120, WL_DESK_STATE_ACTIVATED, 0);

    /* Enter pointer on surface 20, then request lock_pointer -> activates IMMEDIATELY without stream_ptr_locked! */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid, 0, 0, 1, 100.0f, 100.0f, 0);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 50); mb_u32(&m, 20); mb_u32(&m, 13); mb_u32(&m, 0); mb_u32(&m, 2);
        wl_test_send_req(cidx, 10, 1, &m); /* zwp_pointer_constraints_v1.lock_pointer */
    }
    wl_test_drain_client_out(cidx, peer);
    assert(w->ptr_locked == 1 && w->stream_ptr_locked == 0);
    assert(wl_test_find_ev(50, 0, 0) >= 0); /* zwp_locked_pointer_v1.locked sent immediately! */

    /* Rapid commits with frame callbacks coalesce into a SINGLE CB_DESKTOP_VSYNC until nativeDesktopVsync acks */
    wl_test_create_dmabuf(cidx, 9, 120, 121, 800, 600, 0x34325241, 1, 1);
    wl_test_create_dmabuf(cidx, 9, 122, 123, 800, 600, 0x34325241, 1, 1);
    clear_cb_recs();
    wl_test_send_u32_1(cidx, 20, 3, 60); /* wl_surface.frame(60) */
    wl_test_send_u32_2(cidx, 11, 1, 20, 61); /* wp_presentation.feedback(surf=20, fb=61) */
    wl_test_attach_commit(cidx, 20, 121, 0, 0, 1);
    wl_test_send_u32_1(cidx, 20, 3, 62);
    wl_test_send_u32_2(cidx, 11, 1, 20, 64); /* wp_presentation.feedback(surf=20, fb=64) on superseding commit */
    wl_test_attach_commit(cidx, 20, 123, 0, 0, 1);
    assert(count_cb(MID_DESKTOP_VSYNC) == 1); /* coalesced! */

    /* nativeDesktopVsync fires wp_presentation.presented with VSYNC flag (0x1U) and re-arms CB_DESKTOP_VSYNC */
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(61, 2, 0) >= 0); /* fb=61 cleanly discarded when superseded by commit #2 */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(&g_wl_jni_env, g_cls, tok, 123456789000LL);
    wl_test_drain_client_out(cidx, peer);
    int pev = wl_test_find_ev(64, 1, 0); /* wp_presentation_feedback.presented */
    assert(pev >= 0);
    /* presented args: tv_sec_hi(0), tv_sec_lo(1), tv_nsec(2), refresh(3), seq_hi(4), seq_lo(5), flags(6) */
    assert(g_wl_evs[pev].args[6] == 0x1U); /* VSYNC preserved on physical Desktop! */
    assert(wl_test_find_ev(62, 0, 0) >= 0); /* frame callback done */

    /* Re-armed after ack: next commit emits another CB_DESKTOP_VSYNC */
    clear_cb_recs();
    wl_test_send_u32_1(cidx, 20, 3, 63);
    wl_test_attach_commit(cidx, 20, 121, 0, 0, 1);
    assert(count_cb(MID_DESKTOP_VSYNC) == 1);

    /* Static external WM: once a scene is submitted, subsequent client commits re-composite on VSync
     * without requiring the WM to re-send SUBMIT_SCENE; clean VSyncs do not spuriously re-composite. */
    {
        int32_t sints[WLGPU_SCENE_INT_STRIDE] = { 0 };
        float   sfloats[WLGPU_SCENE_FLOAT_STRIDE] = { 0 };
        sints[WLGPU_SCENE_I_TYPE] = WLGPU_SCENE_TYPE_WAYLAND_WINDOW;
        sints[WLGPU_SCENE_I_TARGET_ID] = wid;
        sfloats[WLGPU_SCENE_F_DST_W] = 800.0f;
        sfloats[WLGPU_SCENE_F_DST_H] = 600.0f;
        sfloats[WLGPU_SCENE_F_UV_R] = 1.0f;
        sfloats[WLGPU_SCENE_F_UV_B] = 1.0f;
        sfloats[WLGPU_SCENE_F_ALPHA] = 1.0f;
        assert(wl_desktop_submit_scene_c((int64_t)tok, sints, sfloats, 1, 0xFF0E131DU, 1) == 1);
        for (int tries = 0; tries < 200 && wlgpu_stream_sink_submitted_count() < 1ULL; tries++) usleep(1000);
        uint64_t before = wlgpu_stream_sink_submitted_count();
        assert(before >= 1ULL);

        /* New client frame -> nativeDesktopVsync must wake wl-comp to re-composite cached scene */
        wl_test_attach_commit(cidx, 20, 123, 0, 0, 1);
        Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(&g_wl_jni_env, g_cls, tok, 123465000000LL);
        for (int tries = 0; tries < 200 && wlgpu_stream_sink_submitted_count() <= before; tries++) usleep(1000);
        uint64_t after = wlgpu_stream_sink_submitted_count();
        assert(after == before + 1ULL);

        /* Second VSync with no new client commit must NOT spuriously re-composite */
        Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(&g_wl_jni_env, g_cls, tok, 123473000000LL);
        usleep(10000);
        assert(wlgpu_stream_sink_submitted_count() == after);
    }

    /* Also verify drain_external_vsyncs_locked preserves VSYNC(0x1U) on Desktop windows */
    w->external_vsync = 1;
    w->ext_vsync_armed = 1;
    w->ext_vsync_next_us = 1;
    wl_test_send_u32_2(cidx, 11, 1, 20, 65);
    wl_test_attach_commit(cidx, 20, 121, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us());
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cidx, peer);
    pev = wl_test_find_ev(65, 1, 0);
    assert(pev >= 0 && g_wl_evs[pev].args[6] == 0x1U);
    w->external_vsync = 0;

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 6: Local Desktop pointer lock, VSYNC(0x1U) & coalesced CB_DESKTOP_VSYNC\n");
}

int main(void) {
    printf("Running wl_desktop_proto_test (6 suites)...\n");
    test_suite1_deco_lifecycle_and_safe_lookup();
    test_suite2_toplevel_ops_4_to_13();
    test_suite3_states_array_and_focus_sync();
    test_suite4_popup_desktop_bounds();
    test_suite5_a2_fixes_and_0x0_restore();
    test_suite6_ptr_lock_vsync_and_coalesced_cb();
    printf("ALL wl_desktop_proto_test checks passed! (6/6 suites)\n");
    return 0;
}
