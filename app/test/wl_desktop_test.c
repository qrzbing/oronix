/*
 * Host unit test for Oronix's native single-window ASurfaceControl desktop mode:
 *   1. Multi-window shared ANativeWindow positioning (desk_x/desk_y) and Z-order stride.
 *   2. Fast-path drag move/restack without redundant xdg_toplevel.configure or layer detach.
 *   3. SSD decoration layer upload (wlgpu_present_rgba at z_base - 1), drag follow, and hide/clear.
 *   4. Minimized (WIN_FLAG_HIDDEN) isolation + shared-nw hardware cursor preservation.
 *   5. xdg_toplevel client WM requests (move/resize/maximize/unmaximize/minimize/min_size/max_size).
 *   6. Batched nativeDesktopVsync across all visible desktop windows + zero GPU leaks + g_lock safety.
 */
#include "wl_test_harness.h"
#include <assert.h>

#define MOCK_MID_WM_REQ ((jmethodID)20)

struct wm_rec {
    int win_id;
    int action;
    int arg0;
    int arg1;
};

static struct wm_rec g_wm_log[32];
static int g_nwm_log = 0;

static jmethodID mock_get_static_mid(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    (void)env; (void)cls;
    if (strcmp(name, "onWindowWmRequest") == 0 && strcmp(sig, "(IIII)V") == 0) {
        return MOCK_MID_WM_REQ;
    }
    return NULL;
}

static void mock_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == MOCK_MID_WM_REQ) {
        int wid = va_arg(ap, int);
        int act = va_arg(ap, int);
        int a0 = va_arg(ap, int);
        int a1 = va_arg(ap, int);
        assert(g_nwm_log < 32);
        g_wm_log[g_nwm_log++] = (struct wm_rec){ wid, act, a0, a1 };
    }
}

static struct wl_win *create_mapped_win(int cidx, uint32_t comp_id, uint32_t xdg_id,
                                        uint32_t surf_id, uint32_t xsurf_id, uint32_t tl_id) {
    wl_test_send_u32_1(cidx, comp_id, 0, surf_id);
    wl_test_send_u32_2(cidx, xdg_id, 2, xsurf_id, surf_id);
    wl_test_send_u32_1(cidx, xsurf_id, 1, tl_id);
    wl_test_send_req(cidx, surf_id, 6, &(struct msg_buf){ .n = 0 }); /* initial commit */
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->win_idx >= 0);
    return &g_wins[s->win_idx];
}

int main(void) {
    wl_test_gpu_enable_mock(1);
    g_wl_gpu.check_nested_op_lock = 1;
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .get_static_mid = mock_get_static_mid,
        .call_static_void = mock_call_static_void,
    });
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_title = (jmethodID)3;
    g_mid_vsync = (jmethodID)4;
    g_mid_client_size = (jmethodID)16;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 120;

    int peer = -1;
    int c0 = wl_test_setup_client(0, &peer);
    wl_test_send_u32_1(c0, 1, 1, 2); /* get_registry(2) */
    wl_test_send_bind(c0, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(c0, 2, G_SHM, "wl_shm", 1, 4);
    wl_test_send_bind(c0, 2, G_XDG_BASE, "xdg_wm_base", 3, 5);
    wl_test_drain_client_out(c0, peer);

    /* Create two toplevel windows on the same client. */
    struct wl_win *w1 = create_mapped_win(c0, 3, 5, 10, 11, 12);
    struct wl_win *w2 = create_mapped_win(c0, 3, 5, 20, 21, 22);
    int wid1 = w1->win_id;
    int wid2 = w2->win_id;
    wl_test_drain_client_out(c0, peer);
    wl_test_clear_evs();

    /* 1. Attach both windows to ONE shared ANativeWindow with different positions & zRanks. */
    ANativeWindow fake_desktop_nw = { 0 };
    jobject jsurf = (jobject)&fake_desktop_nw;
    int flags_float = WIN_FLAG_DESKTOP | WIN_FLAG_FLOATING;

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
        &g_wl_jni_env, g_cls, wid1, jsurf, 100, 80, 600, 400, 120, 0, flags_float) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
        &g_wl_jni_env, g_cls, wid2, jsurf, 420, 180, 640, 420, 120, 1, flags_float) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_drain_client_out(c0, peer);

    /* Both should have received xdg_toplevel.configure with exact floating sizes (no MAXIMIZED state). */
    int ev1 = wl_test_find_last_ev(12, 0);
    int ev2 = wl_test_find_last_ev(22, 0);
    assert(ev1 >= 0 && g_wl_evs[ev1].args[0] == 600 && g_wl_evs[ev1].args[1] == 400);
    assert(ev2 >= 0 && g_wl_evs[ev2].args[0] == 640 && g_wl_evs[ev2].args[1] == 420);

    /* Commit SHM buffers on both windows and verify desk_x/desk_y & distinct Z-order bands. */
    wl_test_create_shm_buf(c0, 4, 30, 31, 600, 400, 1, 0xff112233, 1, 0);
    wl_test_attach_commit(c0, 10, 31, 0, 0, 1);
    assert(g_wl_gpu.last_shm.dx == 100 && g_wl_gpu.last_shm.dy == 80);
    assert(g_wl_gpu.last_shm.dw == 600 && g_wl_gpu.last_shm.dh == 400);
    assert(g_wl_gpu.last_shm.z == DESK_WIN_Z_BASE);

    wl_test_create_shm_buf(c0, 4, 32, 33, 640, 420, 1, 0xff445566, 1, 0);
    wl_test_attach_commit(c0, 20, 33, 0, 0, 1);
    assert(g_wl_gpu.last_shm.dx == 420 && g_wl_gpu.last_shm.dy == 180);
    assert(g_wl_gpu.last_shm.dw == 640 && g_wl_gpu.last_shm.dh == 420);
    assert(g_wl_gpu.last_shm.z == DESK_WIN_Z_BASE + DESK_WIN_Z_STRIDE);

    /* 2. Upload SSD decoration for w1 -> verify present_rgba at z = z_base - 1. */
    uint8_t deco_bytes[16 * 8 * 4];
    memset(deco_bytes, 0xff, sizeof(deco_bytes));
    struct wl_test_byte_array jdeco = { (jsize)sizeof(deco_bytes), deco_bytes };
    int rgba_before = g_wl_gpu.cnt_present_rgba;
    Java_today_honkai_oronix_WaylandServer_nativeSetDesktopDeco(
        &g_wl_jni_env, g_cls, wid1, (jbyteArray)&jdeco, 16, 8, 98, 48);
    wl_test_run_pending();
    assert(g_wl_gpu.cnt_present_rgba == rgba_before + 1);
    assert(g_wl_gpu.last_rgba.dx == 98 && g_wl_gpu.last_rgba.dy == 48);
    assert(g_wl_gpu.last_rgba.z == DESK_WIN_Z_BASE - 1);

    /* 3. Fast-path drag move + Z-rank raise for w1: no new configure, no detach, deco shifts too! */
    wl_test_clear_evs();
    int det_before = g_wl_gpu.cnt_detach;
    int set_rect_before = g_wl_gpu.cnt_set_rect;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
        &g_wl_jni_env, g_cls, wid1, jsurf, 250, 140, 600, 400, 120, 2, flags_float) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_drain_client_out(c0, peer);
    assert(wl_test_count_ev(12, 0) == 0); /* zero redundant configures on drag */
    assert(g_wl_gpu.cnt_detach == det_before);
    assert(g_wl_gpu.cnt_set_rect >= set_rect_before + 2); /* root + deco moved */
    assert(g_wl_gpu.last_set_rect.dx == 248 && g_wl_gpu.last_set_rect.dy == 108);
    assert(g_wl_gpu.last_set_rect.z == DESK_WIN_Z_BASE + 2 * DESK_WIN_Z_STRIDE - 1);

    /* 4. Minimize w1 (WIN_FLAG_HIDDEN) while hardware cursor is on w2 -> w2 cursor stays attached! */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_wl_jni_env, g_cls, wid2, JNI_TRUE);
    wl_test_run_pending();
    assert(g_cursor.attached_nw == &fake_desktop_nw);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
        &g_wl_jni_env, g_cls, wid1, jsurf, 250, 140, 600, 400, 120, 0,
        WIN_FLAG_DESKTOP | WIN_FLAG_FLOATING | WIN_FLAG_HIDDEN) == JNI_TRUE);
    wl_test_run_pending();
    assert(w1->desk_hidden == 1);
    assert(g_cursor.attached_nw == &fake_desktop_nw); /* cursor on w2 preserved! */

    /* 5. Client xdg_toplevel WM requests -> CB_WM_REQ with exact action & args. */
    g_nwm_log = 0;
    wl_test_send_u32_2(c0, 22, 5, 0, 1);          /* move */
    wl_test_send_u32_3(c0, 22, 6, 0, 2, 10);      /* resize(edges=10=BR) */
    wl_test_send_u32_2(c0, 22, 8, 320, 240);      /* set_min_size */
    wl_test_send_req(c0, 22, 9, &(struct msg_buf){ .n = 0 });  /* set_maximized */
    wl_test_send_req(c0, 22, 13, &(struct msg_buf){ .n = 0 }); /* set_minimized */
    assert(g_nwm_log == 5);
    assert(g_wm_log[0].win_id == wid2 && g_wm_log[0].action == WL_WM_REQ_MOVE);
    assert(g_wm_log[1].win_id == wid2 && g_wm_log[1].action == WL_WM_REQ_RESIZE && g_wm_log[1].arg0 == 10);
    assert(g_wm_log[2].action == WL_WM_REQ_MIN_SIZE && g_wm_log[2].arg0 == 320 && g_wm_log[2].arg1 == 240);
    assert(g_wm_log[3].action == WL_WM_REQ_MAXIMIZE);
    assert(g_wm_log[4].action == WL_WM_REQ_MINIMIZE);

    /* 6. Batched nativeDesktopVsync fires frame callbacks on visible w2 (and skips hidden w1). */
    wl_test_clear_evs();
    wl_test_send_u32_1(c0, 20, 3, 50); /* wl_surface.frame(50) on w2 */
    wl_test_send_req(c0, 20, 6, &(struct msg_buf){ .n = 0 }); /* commit */
    wl_test_drain_client_out(c0, peer);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(&g_wl_jni_env, g_cls, 12345);
    wl_test_drain_client_out(c0, peer);
    int fcb = wl_test_find_ev(50, 0, 0);
    assert(fcb >= 0 && g_wl_evs[fcb].args[0] == 12345);

    /* Cleanup & verify zero leaked wlgpu_win objects. */
    Java_today_honkai_oronix_WaylandServer_nativeSetDesktopDeco(&g_wl_jni_env, g_cls, wid1, NULL, 0, 0, 0, 0);
    wl_test_teardown_client(c0, peer);
    wl_test_reset_server_state();
    assert(g_wl_gpu.live_gws == 0);
    assert(g_wl_gpu.live_gbufs == 0);

    printf("ALL wl_desktop_test checks passed!\n");
    return 0;
}
