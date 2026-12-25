/*
 * Host unit test for Oronix Wayland input robustness:
 *  (a) Focus-loss / close-window / detach / popup-dismiss modifier, button, and touch cleanup
 *      without synthetic Alt/Ctrl key UP or bogus wl_pointer.enter on unfocused windows;
 *      modsLocked preservation on synthetic keys (< 0).
 *  (b) zwp_pointer_gestures_v1 v3 swipe/pinch/hold protocol lifecycle, raw scale/rotation units,
 *      single-active-gesture invariant, no wl_pointer.frame, and cancellation on leave/focus/lock/
 *      destroy/detach/popup/subsurface/pointer-release.
 *  (c) MIN_XKB_KEYMAP numpad completeness, NumLock/Mod2/KEYPAD structure, and trailing NUL.
 */
#include "wl_test_harness.h"
#include <assert.h>

#define g_mock_env g_wl_jni_env
#define g_evs g_wl_evs
#define g_nevs g_wl_nevs
#define drain_client_out wl_test_drain_client_out
#define clear_evs wl_test_clear_evs
#define find_ev wl_test_find_ev
#define count_ev wl_test_count_ev
#define send_req wl_test_send_req
#define send_u32_1 wl_test_send_u32_1
#define send_u32_2 wl_test_send_u32_2
#define send_u32_3 wl_test_send_u32_3
#define send_bind wl_test_send_bind
#define setup_client wl_test_setup_client

static void send_constraint(int cidx, uint32_t mgr, uint16_t op,
                            uint32_t id, uint32_t surf, uint32_t ptr, uint32_t reg, uint32_t life) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id); mb_u32(&m, surf); mb_u32(&m, ptr); mb_u32(&m, reg); mb_u32(&m, life);
    wl_test_send_req(cidx, mgr, op, &m);
}

static void test_focus_and_cleanup(void) {
    int peer = -1;
    int cidx = setup_client(0, &peer);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(cidx, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 6);

    send_u32_1(cidx, 3, 0, 10);       /* surface 10 */
    send_u32_2(cidx, 4, 2, 11, 10);   /* xdg_surface 11 */
    send_u32_1(cidx, 11, 1, 12);      /* toplevel 12 */
    send_u32_2(cidx, 6, 1, 13, 10);   /* frac_scale 13 */
    send_req(cidx, 10, 6, NULL);      /* commit -> maps win */

    struct wl_surf *surf = surf_get(&g_clients[cidx], 10);
    assert(surf && surf->win_idx >= 0);
    struct wl_win *win = &g_wins[surf->win_idx];
    int wid = win->win_id;
    win->disp_w = 1920; win->disp_h = 1080;
    win->phys_w = 1920; win->phys_h = 1080;
    win->scale120 = 120;
    win->focused = 1;
    surf->c_dw = 1920; surf->c_dh = 1080;

    send_u32_1(cidx, 5, 0, 20); /* wl_pointer 20 */
    send_u32_1(cidx, 5, 1, 21); /* wl_keyboard 21 */
    send_u32_1(cidx, 5, 2, 22); /* wl_touch 22 */
    drain_client_out(cidx, peer);
    clear_evs();

    /* 1. Keyboard focus-loss clears depressed modifiers WITHOUT emitting synthetic Alt UP;
     *    orphaned UP after refocus is ignored while modifier sync still runs;
     *    synthetic key with modsLocked = -1 preserves CapsLock | NumLock (18). */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 100, 56, 1, 8, 18); /* Alt DOWN, Caps+NumLock */
    drain_client_out(cidx, peer);
    assert(find_ev(21, 3, 0) >= 0); /* wl_keyboard.key DOWN */
    assert(g_clients[cidx].mods_depressed == 8U && g_clients[cidx].mods_locked == 18U);
    assert(g_clients[cidx].nkeys_down == 1);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    int mi = find_ev(21, 4, 0); /* wl_keyboard.modifiers */
    int li = find_ev(21, 2, 0); /* wl_keyboard.leave */
    assert(mi >= 0 && li > mi);
    assert(g_evs[mi].args[1] == 0U);  /* mods_depressed cleared to 0 */
    assert(g_evs[mi].args[3] == 18U); /* mods_locked preserved */
    assert(count_ev(21, 3) == 0);     /* NO synthetic physical Alt UP! */
    assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].nkeys_down == 0);

    /* Refocus -> orphaned Alt UP dropped; orphaned key UP with mod change still syncs modifiers */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);
    assert(find_ev(21, 1, 0) >= 0); /* wl_keyboard.enter */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 120, 56, 0, 0, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0); /* orphaned Alt UP dropped */

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 125, 30, 0, 1, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0); /* orphaned A UP dropped */
    mi = find_ev(21, 4, 0);
    assert(mi >= 0 && g_evs[mi].args[1] == 1U && g_evs[mi].args[3] == 18U); /* modifier sync STILL ran */

    /* Synthetic key with modsLocked = -1 preserves mods_locked == 18 */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 130, 1, 1, 0, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 131, 1, 0, 0, -1);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2); /* Esc DOWN + UP */
    assert(g_clients[cidx].mods_locked == 18U);
    mi = find_ev(21, 4, 0);
    assert(mi >= 0 && g_evs[mi].args[1] == 0U && g_evs[mi].args[3] == 18U);

    /* 2. Pointer button release on focus loss + kind=6 dropped when unfocused + saved ptr restore */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 200, 400.0f, 300.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 205, 400.0f, 300.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_mock_env, g_cls, wid, 0, 0, 206, 7, 100.0f, 100.0f);
    drain_client_out(cidx, peer);
    assert(g_clients[cidx].nptr_btns == 1);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    int b_up = find_ev(20, 3, 0);   /* wl_pointer.button UP */
    int p_lv = find_ev(20, 1, 0);   /* wl_pointer.leave */
    int t_cn = find_ev(22, 4, 0);   /* wl_touch.cancel */
    assert(b_up >= 0 && g_evs[b_up].args[2] == 0x110U && g_evs[b_up].args[3] == 0U);
    assert(p_lv > b_up);
    assert(t_cn >= 0);
    assert(g_clients[cidx].focused_ptr_surf == 0U && g_clients[cidx].nptr_btns == 0);
    assert(win->has_saved_ptr == 1 && win->saved_ptr_surf == 10U);

    /* kind=6 (captured release) while unfocused MUST be dropped with ZERO wl_pointer.enter */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 6, 210, 0.0f, 0.0f, 0x110);
    drain_client_out(cidx, peer);
    assert(count_ev(20, 0) == 0 && count_ev(20, 3) == 0);
    assert(g_clients[cidx].focused_ptr_surf == 0U);

    /* Refocus restores saved wl_pointer.enter + frame */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);
    int p_en = find_ev(20, 0, 0);
    assert(p_en >= 0 && g_evs[p_en].args[1] == 10U);
    assert((int32_t)g_evs[p_en].args[2] == 400 * 256 && (int32_t)g_evs[p_en].args[3] == 300 * 256);
    assert(find_ev(20, 5, p_en) > p_en);

    /* Real ACTION_HOVER_EXIT (kind=4) clears has_saved_ptr so refocus does not re-enter */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 4, 220, 0.0f, 0.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);
    assert(count_ev(20, 0) == 0);

    /* 3. nativeDetachSurface cancels touches and leaves pointer */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 230, 50.0f, 50.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_mock_env, g_cls, wid, 0, 0, 231, 1, 50.0f, 50.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(cidx, peer);
    assert(find_ev(22, 4, 0) >= 0); /* wl_touch.cancel */
    assert(find_ev(20, 1, 0) >= 0); /* wl_pointer.leave */
    assert(win->has_saved_ptr == 0);

    /* 4. dismiss_popup_tree cancels active touches */
    send_u32_1(cidx, 3, 0, 50);     /* popup surface 50 */
    send_u32_2(cidx, 4, 2, 51, 50); /* popup xdg_surface 51 */
    send_u32_1(cidx, 4, 1, 52);     /* positioner 52 */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 200); mb_i32(&pm, 100); send_req(cidx, 52, 1, &pm); /* set_size */
        struct msg_buf am = {.n = 0}; mb_i32(&am, 10); mb_i32(&am, 10); mb_i32(&am, 20); mb_i32(&am, 20);
        send_req(cidx, 52, 2, &am); /* set_anchor_rect */
    }
    send_u32_3(cidx, 51, 2, 53, 11, 52); /* get_popup(53, parent=11, pos=52) */
    send_u32_2(cidx, 53, 1, 5, 1);       /* grab(seat=5, serial=1) */
    send_req(cidx, 50, 6, NULL);         /* commit -> maps popup */
    drain_client_out(cidx, peer);

    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_mock_env, g_cls, wid, 0, 0, 240, 2, 15.0f, 15.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    drain_client_out(cidx, peer);
    assert(find_ev(22, 4, 0) >= 0); /* wl_touch.cancel */
    assert(find_ev(53, 1, 0) >= 0); /* xdg_popup.popup_done */

    /* 5. destroy_win cleans up modifiers, buttons, and touches with zero synthetic key UP */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 250, 29, 1, 4, 18); /* Ctrl DOWN */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 251, 60.0f, 60.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 252, 60.0f, 60.0f, 0x111);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_mock_env, g_cls, wid, 0, 0, 253, 3, 60.0f, 60.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    send_req(cidx, 12, 0, NULL); /* xdg_toplevel.destroy -> destroy_win */
    drain_client_out(cidx, peer);
    assert(find_ev(22, 4, 0) >= 0); /* wl_touch.cancel */
    b_up = find_ev(20, 3, 0);
    assert(b_up >= 0 && g_evs[b_up].args[2] == 0x111U && g_evs[b_up].args[3] == 0U);
    mi = find_ev(21, 4, 0);
    li = find_ev(21, 2, 0);
    assert(mi >= 0 && li > mi && g_evs[mi].args[1] == 0U && g_evs[mi].args[3] == 18U);
    assert(count_ev(21, 3) == 0); /* zero synthetic Ctrl UP */
    assert(g_clients[cidx].nkeys_down == 0 && g_clients[cidx].nptr_btns == 0);

    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer);
}

static void test_pointer_gestures(void) {
    int peer = -1;
    int cidx = setup_client(0, &peer);

    /* 1. Verify registry advertises G_PTR_GESTURES = 19 ("zwp_pointer_gestures_v1", v3) */
    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    drain_client_out(cidx, peer);
    int saw_gest = 0;
    for (int i = 0; i < g_nevs; i++) {
        if (g_evs[i].obj == 2 && g_evs[i].op == 0) {
            uint32_t gid = g_evs[i].args[0];
            uint32_t slen = g_evs[i].args[1];
            const char *name = (const char *)(g_evs[i].raw + 8);
            uint32_t ver = 0;
            memcpy(&ver, g_evs[i].raw + 8 + align4(slen), 4);
            if (gid == G_PTR_GESTURES && strcmp(name, "zwp_pointer_gestures_v1") == 0 && ver == 3) saw_gest = 1;
        }
    }
    assert(saw_gest);

    send_bind(cidx, 2, G_COMPOSITOR,   "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_XDG_BASE,     "xdg_wm_base", 3, 4);
    send_bind(cidx, 2, G_SEAT,         "wl_seat", 5, 5);
    send_bind(cidx, 2, G_PTR_CONSTR,   "zwp_pointer_constraints_v1", 1, 6);
    send_bind(cidx, 2, G_FRAC_SCALE,   "wp_fractional_scale_manager_v1", 1, 7);
    send_bind(cidx, 2, G_PTR_GESTURES, "zwp_pointer_gestures_v1", 3, 8);
    send_bind(cidx, 2, G_SUBCOMP,      "wl_subcompositor", 1, 9);
    send_bind(cidx, 2, G_REL_PTR,      "zwp_relative_pointer_manager_v1", 1, 14);

    send_u32_1(cidx, 3, 0, 10);       /* root surface 10 */
    send_u32_2(cidx, 4, 2, 11, 10);   /* xdg_surface 11 */
    send_u32_1(cidx, 11, 1, 12);      /* toplevel 12 */
    send_u32_2(cidx, 7, 1, 13, 10);   /* frac_scale 13 */
    send_req(cidx, 10, 6, NULL);      /* commit -> maps win */

    struct wl_surf *surf = surf_get(&g_clients[cidx], 10);
    assert(surf && surf->win_idx >= 0);
    struct wl_win *win = &g_wins[surf->win_idx];
    int wid = win->win_id;
    /* Virtual 1920x1280 in 3000x2000 view at 2.0x (scale120=240) => disp-to-log factor = 0.32 */
    win->disp_w = 3000; win->disp_h = 2000;
    win->phys_w = 1920; win->phys_h = 1280;
    win->scale120 = 240;
    win->focused = 1;
    surf->c_dw = 960; surf->c_dh = 640;

    send_u32_1(cidx, 5, 0, 20); /* wl_pointer 20 */
    send_u32_2(cidx, 14, 1, 26, 20); /* get_relative_pointer(26, 20) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, 9999) == JNI_FALSE);

    /* Swipe + hold without pinch: HasPointerGestures=TRUE, HasPointerPinch=FALSE */
    send_u32_2(cidx, 8, 0, 21, 20); /* get_swipe_gesture(21, 20) */
    send_u32_2(cidx, 8, 3, 23, 20); /* get_hold_gesture(23, 20) (v3) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(&g_mock_env, g_cls, wid) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Binding pinch flips HasPointerPinch=TRUE; destroying pinch flips it back to FALSE while swipe+hold keep Gestures=TRUE */
    send_u32_2(cidx, 8, 1, 22, 20); /* get_pinch_gesture(22, 20) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_TRUE);
    send_req(cidx, 22, 0, NULL);    /* zwp_pointer_gesture_pinch_v1.destroy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(&g_mock_env, g_cls, wid) == JNI_TRUE);
    send_u32_2(cidx, 8, 1, 22, 20); /* re-bind get_pinch_gesture(22, 20) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_TRUE);

    /* Enter pointer on surface 10 first */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 10, 300.0f, 200.0f, 0);
    drain_client_out(cidx, peer);
    clear_evs();

    /* 2. Pinch lifecycle: dx/dy scaled by 0.32x; scale & rotation use RAW to_fixed_raw; NO wl_pointer.frame */
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 100, 2, 300.0f, 200.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 1, 110, 2, -1.0f, -1.0f, 100.0f, 50.0f, 1.5f, -22.5f);
    /* Mismatched swipe update while pinch is active MUST be dropped */
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 1, 115, 3, -1.0f, -1.0f, 10.0f, 10.0f, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 2, 120, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.5f, 0.0f);
    drain_client_out(cidx, peer);

    assert(count_ev(20, 5) == 0); /* NO wl_pointer.frame emitted by gestures */
    assert(count_ev(21, 1) == 0); /* mismatched swipe update dropped */
    int pb = find_ev(22, 0, 0);
    int pu = find_ev(22, 1, 0);
    int pe = find_ev(22, 2, 0);
    assert(pb >= 0 && pu > pb && pe > pu);
    assert(g_evs[pb].args[1] == 100U && g_evs[pb].args[2] == 10U && g_evs[pb].args[3] == 2U);
    /* dx=100*0.32*256=8192, dy=50*0.32*256=4096; scale=1.5*256=384 (raw!); rot=-22.5*256=-5760 (raw!) */
    assert(g_evs[pu].args[0] == 110U);
    assert((int32_t)g_evs[pu].args[1] == 8192 && (int32_t)g_evs[pu].args[2] == 4096);
    assert((int32_t)g_evs[pu].args[3] == 384 && (int32_t)g_evs[pu].args[4] == -5760);
    assert(g_evs[pe].args[1] == 120U && (int32_t)g_evs[pe].args[2] == 0);

    /* 2b. Stale pointer coordinate sync on same surface in nativePointerGesture(phase=0):
     *     new coords emit wl_pointer.motion + frame BEFORE pinch.begin, clear ptr_view_valid so
     *     subsequent nativePointer(kind=0) emits NO bogus relative jump; unchanged coords emit ZERO motion/frame. */
    assert(g_clients[cidx].ptr_view_valid == 1);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 130, 2, 600.0f, 400.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    assert(g_clients[cidx].ptr_view_valid == 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 2, 135, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    assert(count_ev(20, 0) == 0); /* same surface: no re-enter */
    {
        int pm = find_ev(20, 2, 0); /* wl_pointer.motion */
        int pf = find_ev(20, 5, 0); /* wl_pointer.frame */
        int pbg = find_ev(22, 0, 0); /* pinch.begin */
        assert(pm >= 0 && pf > pm && pbg > pf);
        assert(g_evs[pm].args[0] == 130U);
        assert((int32_t)g_evs[pm].args[1] == 49152 && (int32_t)g_evs[pm].args[2] == 32768);
        assert(g_clients[cidx].ptr_fx == 49152 && g_clients[cidx].ptr_fy == 32768);
    }
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 140, 2, 600.0f, 400.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 2, 145, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    assert(count_ev(20, 2) == 0 && count_ev(20, 5) == 0); /* unchanged position -> zero extra motion/frame */
    assert(find_ev(22, 0, 0) >= 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 150, 610.0f, 410.0f, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(26, 0) == 0); /* zero bogus relative_motion spike from stale (300, 200) */
    assert(g_clients[cidx].ptr_view_valid == 1);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 155, 660.0f, 460.0f, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(26, 0) == 1);
    {
        int rm = find_ev(26, 0, 0);
        assert(rm >= 0 && (int32_t)g_evs[rm].args[2] == 4096 && (int32_t)g_evs[rm].args[3] == 4096);
    }

    /* Enter branch of ensure_pointer_at_locked also invalidates ptr_view_valid */
    pthread_mutex_lock(&g_lock);
    g_clients[cidx].focused_ptr_surf = 0;
    g_clients[cidx].ptr_view_valid = 1;
    g_clients[cidx].ptr_view_x = 10.0f;
    g_clients[cidx].ptr_view_y = 10.0f;
    pthread_mutex_unlock(&g_lock);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 160, 2, 700.0f, 500.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    assert(g_clients[cidx].ptr_view_valid == 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 2, 165, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 170, 710.0f, 510.0f, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(26, 0) == 0); /* zero bogus relative_motion spike from stale (10, 10) */

    /* 3. Single active gesture invariant: beginning swipe cancels active pinch; hold has begin/end(op=1) only */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 200, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 0, 210, 3, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 1, 220, 3, -1.0f, -1.0f, 50.0f, -25.0f, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 2, 230, 3, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    drain_client_out(cidx, peer);
    pb = find_ev(22, 0, 0);
    pe = find_ev(22, 2, pb + 1);
    int sb = find_ev(21, 0, pe + 1);
    int su = find_ev(21, 1, sb + 1);
    int se = find_ev(21, 2, su + 1);
    assert(pb >= 0 && pe > pb && (int32_t)g_evs[pe].args[2] == 1); /* prior pinch cancelled */
    assert(sb > pe && g_evs[sb].args[3] == 3U);
    assert(su > sb && (int32_t)g_evs[su].args[1] == 4096 && (int32_t)g_evs[su].args[2] == -2048);
    assert(se > su && (int32_t)g_evs[se].args[2] == 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_HOLD, 0, 240, 2, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_HOLD, 1, 245, 2, -1.0f, -1.0f, 5.0f, 5.0f, 0.0f, 0.0f); /* ignored */
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_HOLD, 2, 250, 2, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    drain_client_out(cidx, peer);
    int hb = find_ev(23, 0, 0);
    int he = find_ev(23, 1, hb + 1);
    assert(hb >= 0 && he > hb && count_ev(23, 1) == 1 && (int32_t)g_evs[he].args[2] == 0);

    /* 4. Cancel on send_pointer_leave (kind=4) */
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 300, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 4, 305, 0.0f, 0.0f, 0);
    drain_client_out(cidx, peer);
    pe = find_ev(22, 2, 0);
    int lv = find_ev(20, 1, 0);
    assert(pe >= 0 && (int32_t)g_evs[pe].args[2] == 1 && lv > pe);

    /* 5. Cancel on lock_pointer activation AND reject new gestures while locked */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 310, 300.0f, 200.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 0, 315, 3, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    send_constraint(cidx, 6, 1, 30, 10, 20, 0, PTR_LIFETIME_PERSISTENT); /* lock_pointer activates */
    drain_client_out(cidx, peer);
    se = find_ev(21, 2, 0);
    assert(se >= 0 && (int32_t)g_evs[se].args[2] == 1); /* swipe cancelled on lock */
    assert(find_ev(30, 0, se + 1) > se);                /* then locked */

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 320, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    assert(count_ev(22, 0) == 0); /* rejected while locked */
    send_req(cidx, 30, 0, NULL);  /* destroy lock */
    drain_client_out(cidx, peer);

    /* 6. Cancel on nativeSetFocus(false) and nativeDetachSurface */
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 330, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    pe = find_ev(22, 2, 0);
    assert(pe >= 0 && (int32_t)g_evs[pe].args[2] == 1);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);

    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_SWIPE, 0, 335, 3, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(cidx, peer);
    se = find_ev(21, 2, 0);
    assert(se >= 0 && (int32_t)g_evs[se].args[2] == 1);

    /* 6b. Cancel on dismiss_popup_tree when gesture targets a popup */
    send_u32_1(cidx, 3, 0, 50);     /* popup surface 50 */
    send_u32_2(cidx, 4, 2, 51, 50); /* popup xdg_surface 51 */
    send_u32_1(cidx, 4, 1, 52);     /* positioner 52 */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 200); mb_i32(&pm, 100); send_req(cidx, 52, 1, &pm);
        struct msg_buf am = {.n = 0}; mb_i32(&am, 10); mb_i32(&am, 10); mb_i32(&am, 20); mb_i32(&am, 20);
        send_req(cidx, 52, 2, &am);
    }
    send_u32_3(cidx, 51, 2, 53, 11, 52); /* get_popup */
    send_u32_2(cidx, 53, 1, 5, 1);       /* grab */
    send_req(cidx, 50, 6, NULL);         /* commit -> maps popup */
    struct wl_surf *pop_s = surf_get(&g_clients[cidx], 50);
    assert(pop_s && pop_s->popup_idx >= 0);
    int pid = g_popups[pop_s->popup_idx].popup_id;
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, pid, PTR_GESTURE_PINCH, 0, 338, 2, 10.0f, 10.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    drain_client_out(cidx, peer);
    pe = find_ev(22, 2, 0);
    assert(pe >= 0 && (int32_t)g_evs[pe].args[2] == 1);

    /* 7. Cancel on sub_detach_and_free (subsurface gesture) */
    send_u32_1(cidx, 3, 0, 40);       /* child surface 40 */
    send_u32_3(cidx, 9, 1, 41, 40, 10); /* get_subsurface(41, 40, parent=10) */
    struct wl_surf *sub_s = surf_get(&g_clients[cidx], 40);
    assert(sub_s && sub_s->sub);
    sub_s->sub_mapped = 1;
    sub_s->c_dw = 200; sub_s->c_dh = 200;
    {
        /* Point focused_ptr_surf to child subsurface 40 directly and start pinch */
        pthread_mutex_lock(&g_lock);
        ensure_pointer_enter(&g_clients[cidx], 40, 0, 0);
        pthread_mutex_unlock(&g_lock);
    }
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 340, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    send_req(cidx, 41, 0, NULL); /* wl_subsurface.destroy -> sub_detach_and_free */
    drain_client_out(cidx, peer);
    pe = find_ev(22, 2, 0);
    assert(pe >= 0 && (int32_t)g_evs[pe].args[2] == 1);

    /* 8. Cancel on wl_pointer.release & nativeHasPointerGestures becomes false */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 350, 300.0f, 200.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_HOLD, 0, 355, 2, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    send_req(cidx, 20, 1, NULL); /* wl_pointer.release */
    drain_client_out(cidx, peer);
    he = find_ev(23, 1, 0);
    assert(he >= 0 && (int32_t)g_evs[he].args[2] == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Re-acquire pointer & pinch gesture, verify HasPointerPinch=TRUE and cancel on OBJ_SURFACE destroy */
    send_u32_1(cidx, 5, 0, 24);     /* get_pointer(24) */
    send_u32_2(cidx, 8, 1, 25, 24); /* get_pinch_gesture(25, 24) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(&g_mock_env, g_cls, wid) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 360, 300.0f, 200.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointerGesture(&g_mock_env, g_cls, wid, 0, PTR_GESTURE_PINCH, 0, 365, 2, -1.0f, -1.0f, 0.0f, 0.0f, 1.0f, 0.0f);
    drain_client_out(cidx, peer);
    clear_evs();
    send_req(cidx, 10, 0, NULL); /* wl_surface.destroy */
    drain_client_out(cidx, peer);
    pe = find_ev(25, 2, 0);
    assert(pe >= 0 && (int32_t)g_evs[pe].args[2] == 1);

    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer);

    /* 9. Version gate: binding zwp_pointer_gestures_v1 v2 and calling op 3 (get_hold_gesture) MUST error */
    int peer2 = -1;
    int cidx2 = setup_client(1, &peer2);
    send_u32_1(cidx2, 1, 1, 2);
    send_bind(cidx2, 2, G_SEAT, "wl_seat", 5, 5);
    send_bind(cidx2, 2, G_PTR_GESTURES, "zwp_pointer_gestures_v1", 2, 8);
    send_u32_1(cidx2, 5, 0, 20);
    drain_client_out(cidx2, peer2);
    clear_evs();
    send_u32_2(cidx2, 8, 3, 23, 20); /* get_hold_gesture on v2 -> protocol error */
    drain_client_out(cidx2, peer2);
    assert(find_ev(1, 0, 0) >= 0); /* wl_display.error */
    assert(g_clients[cidx2].dead == 1);
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx2);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer2);
}

static void test_xkb_numpad_keymap(void) {
    /* Trailing NUL byte required by wl_keyboard.keymap */
    assert(MIN_XKB_KEYMAP_SIZE == strlen(MIN_XKB_KEYMAP) + 1);
    assert(MIN_XKB_KEYMAP[MIN_XKB_KEYMAP_SIZE - 1] == '\0');

    /* Balanced braces check */
    int depth = 0;
    for (size_t i = 0; i < MIN_XKB_KEYMAP_SIZE - 1; i++) {
        if (MIN_XKB_KEYMAP[i] == '{') depth++;
        else if (MIN_XKB_KEYMAP[i] == '}') { depth--; assert(depth >= 0); }
    }
    assert(depth == 0);

    /* Required numpad keycodes, virtual modifier, KEYPAD type, compatibility rule, Mod2 map, and KP_* syms */
    static const char *const required[] = {
        "<KPMU> = 63;", "<NMLK> = 77;",
        "<KP7> = 79;", "<KP8> = 80;", "<KP9> = 81;", "<KPSU> = 82;",
        "<KP4> = 83;", "<KP5> = 84;", "<KP6> = 85;", "<KPAD> = 86;",
        "<KP1> = 87;", "<KP2> = 88;", "<KP3> = 89;", "<KP0> = 90;", "<KPDL> = 91;",
        "<KPEN> = 104;", "<KPDV> = 106;", "<KPEQ> = 125;", "<KPCO> = 129;",
        "<I187> = 187;", "<I188> = 188;",
        "virtual_modifiers NumLock;",
        "type \"KEYPAD\"",
        "modifiers=Shift+NumLock;",
        "interpret Num_Lock+Any",
        "modifier_map Mod2 { <NMLK> };",
        "key <NMLK> { [ Num_Lock ] };",
        "key <KPEN> { [ KP_Enter ] };",
        "key <KPDV> { [ KP_Divide ] };",
        "key <KPMU> { [ KP_Multiply ] };",
        "key <KPSU> { [ KP_Subtract ] };",
        "key <KPAD> { [ KP_Add ] };",
        "key <KPEQ> { [ KP_Equal ] };",
        "key <KPCO> { [ KP_Separator ] };",
        "key <KP7> { [ KP_Home, KP_7 ] };",
        "key <KP8> { [ KP_Up, KP_8 ] };",
        "key <KP9> { [ KP_Prior, KP_9 ] };",
        "key <KP4> { [ KP_Left, KP_4 ] };",
        "key <KP5> { [ KP_Begin, KP_5 ] };",
        "key <KP6> { [ KP_Right, KP_6 ] };",
        "key <KP1> { [ KP_End, KP_1 ] };",
        "key <KP2> { [ KP_Down, KP_2 ] };",
        "key <KP3> { [ KP_Next, KP_3 ] };",
        "key <KP0> { [ KP_Insert, KP_0 ] };",
        "key <KPDL> { [ KP_Delete, KP_Decimal ] };",
        /* Xwayland 24.1 ProcXkbGetIndicatorMap dereferences desc->indicators unconditionally */
        "indicator 1 = \"Caps Lock\";",
        "indicator 2 = \"Num Lock\";",
        "indicator 3 = \"Scroll Lock\";",
        "indicator \"Caps Lock\"",
        "indicator \"Num Lock\"",
        "indicator \"Scroll Lock\"",
    };
    for (size_t i = 0; i < sizeof(required) / sizeof(required[0]); i++) {
        assert(strstr(MIN_XKB_KEYMAP, required[i]) != NULL);
    }
}

#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
#endif

static void assert_keymap_mmap_ro(int fd) {
    assert(fd >= 0);
    assert((fcntl(fd, F_GETFD) & FD_CLOEXEC) != 0);

    void *shared = mmap(NULL, MIN_XKB_KEYMAP_SIZE, PROT_READ, MAP_SHARED, fd, 0);
    assert(shared != MAP_FAILED);
    assert(memcmp(shared, MIN_XKB_KEYMAP, MIN_XKB_KEYMAP_SIZE) == 0);
    assert(munmap(shared, MIN_XKB_KEYMAP_SIZE) == 0);

    void *priv = mmap(NULL, MIN_XKB_KEYMAP_SIZE, PROT_READ, MAP_PRIVATE, fd, 0);
    assert(priv != MAP_FAILED);
    assert(memcmp(priv, MIN_XKB_KEYMAP, MIN_XKB_KEYMAP_SIZE) == 0);
    assert(munmap(priv, MIN_XKB_KEYMAP_SIZE) == 0);

    void *rw = mmap(NULL, MIN_XKB_KEYMAP_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(rw == MAP_FAILED);

    char dummy = 'x';
    assert(write(fd, &dummy, 1) == -1);
}

static void test_xkb_keymap_fd(void) {
    /* 1. Primary path: unlinked O_RDONLY regular file next to socket */
    char dir_tmpl[] = "/tmp/oronix-wl-xkb-XXXXXX";
    char *dir = mkdtemp(dir_tmpl);
    assert(dir != NULL);
    char sock_path[256];
    snprintf(sock_path, sizeof(sock_path), "%s/wayland-0", dir);
    char kpath[300];
    snprintf(kpath, sizeof(kpath), "%s.xkb", sock_path);

    int fd = wl_create_keymap_fd_ex(sock_path, 1);
    assert(fd >= 0);
    struct stat st;
    assert(stat(kpath, &st) == -1 && errno == ENOENT);
    assert((fcntl(fd, F_GETFL) & O_ACCMODE) == O_RDONLY);
    assert(fstat(fd, &st) == 0);
    assert(S_ISREG(st.st_mode));
    assert((st.st_mode & 0777) == 0400);
    assert(st.st_nlink == 0);
    assert((size_t)st.st_size == MIN_XKB_KEYMAP_SIZE);
    assert_keymap_mmap_ro(fd);
    close(fd);
    assert(rmdir(dir) == 0);

    /* 2. Memfd fallback with /proc/self/fd O_RDONLY reopen */
    int mfd_ro = wl_create_keymap_fd_ex(NULL, 1);
    assert(mfd_ro >= 0);
    assert((fcntl(mfd_ro, F_GETFL) & O_ACCMODE) == O_RDONLY);
    int seals_ro = fcntl(mfd_ro, F_GET_SEALS);
    assert(seals_ro >= 0);
    assert((seals_ro & (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL)) ==
           (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL));
    assert_keymap_mmap_ro(mfd_ro);
    close(mfd_ro);

    /* 3. Memfd fallback when SELinux denies /proc/self/fd reopen (O_RDWR + F_SEAL_FUTURE_WRITE) */
    int mfd_rw = wl_create_keymap_fd_ex(NULL, 0);
    assert(mfd_rw >= 0);
    int seals_rw = fcntl(mfd_rw, F_GET_SEALS);
    assert(seals_rw >= 0);
    assert((seals_rw & F_SEAL_WRITE) == 0);
    assert((seals_rw & (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL)) ==
           (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL));
    if (seals_rw & F_SEAL_FUTURE_WRITE) {
        assert_keymap_mmap_ro(mfd_rw);
    } else {
        void *shared = mmap(NULL, MIN_XKB_KEYMAP_SIZE, PROT_READ, MAP_SHARED, mfd_rw, 0);
        assert(shared != MAP_FAILED);
        assert(memcmp(shared, MIN_XKB_KEYMAP, MIN_XKB_KEYMAP_SIZE) == 0);
        assert(munmap(shared, MIN_XKB_KEYMAP_SIZE) == 0);
    }
    close(mfd_rw);
}

static void test_virtual_modifiers_and_locked_mmb(void) {
    int peer = -1;
    int cidx = setup_client(0, &peer);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(cidx, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx, 2, G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1, 6);
    send_bind(cidx, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 7);

    send_u32_1(cidx, 3, 0, 10);     /* surface 10 */
    send_u32_2(cidx, 4, 2, 11, 10); /* xdg_surface 11 */
    send_u32_1(cidx, 11, 1, 12);    /* toplevel 12 */
    send_req(cidx, 10, 6, NULL);    /* commit -> maps win */

    struct wl_surf *surf = surf_get(&g_clients[cidx], 10);
    assert(surf && surf->win_idx >= 0);
    struct wl_win *win = &g_wins[surf->win_idx];
    int wid = win->win_id;
    win->disp_w = 1920; win->disp_h = 1080;
    win->phys_w = 1920; win->phys_h = 1080;
    win->scale120 = 120;
    win->focused = 1;
    surf->c_dw = 1920; surf->c_dh = 1080;

    send_u32_1(cidx, 5, 0, 20);     /* wl_pointer 20 */
    send_u32_1(cidx, 5, 1, 21);     /* wl_keyboard 21 */
    send_u32_2(cidx, 6, 1, 22, 20); /* get_relative_pointer(22, 20) */
    drain_client_out(cidx, peer);
    clear_evs();

    /* Establish focus and CapsLock|NumLock = 18 */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 10, 0, 0, 0, 18);
    drain_client_out(cidx, peer);
    clear_evs();

    /* 1. Basic virtual modifiers: mask filtering, 1:1 key emission (all 4 mods incl. Super 125), single modifiers event */
    assert(WL_VIRT_MOD_MASK == 0x4DU);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0xFF);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 4); /* Ctrl(29), Shift(42), Alt(56), Super(125) DOWN */
    assert(count_ev(21, 4) == 1); /* single wl_keyboard.modifiers */
    {
        int saw_29 = 0, saw_42 = 0, saw_56 = 0, saw_125 = 0;
        for (int i = 0; i < g_nevs; i++) {
            if (g_evs[i].obj == 21 && g_evs[i].op == 3) {
                assert(g_evs[i].args[3] == 1U);
                if (g_evs[i].args[2] == 29U) saw_29++;
                if (g_evs[i].args[2] == 42U) saw_42++;
                if (g_evs[i].args[2] == 56U) saw_56++;
                if (g_evs[i].args[2] == 125U) saw_125++;
            }
        }
        assert(saw_29 == 1 && saw_42 == 1 && saw_56 == 1 && saw_125 == 1);
    }
    int mi = find_ev(21, 4, 0);
    assert(g_evs[mi].args[1] == WL_VIRT_MOD_MASK && g_evs[mi].args[3] == 18U);
    assert(g_clients[cidx].virt_mods_depressed == WL_VIRT_MOD_MASK);
    assert(g_clients[cidx].virt_keys_down == WL_VIRT_MOD_MASK);
    assert(g_clients[cidx].mods_depressed == WL_VIRT_MOD_MASK);
    assert(g_clients[cidx].virt_wire_keys[0] == 29U && g_clients[cidx].virt_wire_keys[1] == 42U
        && g_clients[cidx].virt_wire_keys[2] == 56U && g_clients[cidx].virt_wire_keys[3] == 125U);

    /* Idempotent call emits zero wire events */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_MASK);
    drain_client_out(cidx, peer);
    assert(g_nevs == 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 4 && count_ev(21, 4) == 1);
    mi = find_ev(21, 4, 0);
    assert(g_evs[mi].args[1] == 0U && g_evs[mi].args[3] == 18U);
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) assert(g_clients[cidx].virt_wire_keys[m] == 0U);

    /* 2. All 4 phys/virt Left-Ctrl (29) interleavings maintain strict 1:1 wire_down */
    /* 2a: Phys DOWN -> Virt DOWN -> Phys UP -> Virt UP */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 20, 29, 1, 4, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 1U);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 21, 29, 0, 0, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0);
    assert(g_clients[cidx].mods_depressed == 4U && g_clients[cidx].nkeys_down == 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
    assert(count_ev(21, 4) == 1 && g_evs[find_ev(21, 4, 0)].args[1] == 0U);

    /* 2b: Virt DOWN -> Phys DOWN -> Virt UP -> Phys UP */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 1U);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 22, 29, 1, 4, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0 && g_clients[cidx].nkeys_down == 1);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0 && g_clients[cidx].mods_depressed == 4U);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 23, 29, 0, 0, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
    assert(count_ev(21, 4) == 1 && g_evs[find_ev(21, 4, 0)].args[1] == 0U);

    /* 2c: Phys DOWN -> Virt DOWN -> Virt UP -> Phys UP */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 24, 29, 1, 4, 18);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 25, 29, 0, 0, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2);
    int k1 = find_ev(21, 3, 0);
    int k2 = find_ev(21, 3, k1 + 1);
    assert(g_evs[k1].args[2] == 29U && g_evs[k1].args[3] == 1U);
    assert(g_evs[k2].args[2] == 29U && g_evs[k2].args[3] == 0U);
    assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].nkeys_down == 0);

    /* 2d: Virt DOWN -> Phys DOWN -> Phys UP -> Virt UP */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 26, 29, 1, 4, 18);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 27, 29, 0, 0, 18);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2);
    k1 = find_ev(21, 3, 0);
    k2 = find_ev(21, 3, k1 + 1);
    assert(g_evs[k1].args[2] == 29U && g_evs[k1].args[3] == 1U);
    assert(g_evs[k2].args[2] == 29U && g_evs[k2].args[3] == 0U);
    assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].nkeys_down == 0);

    /* 3. Right-Ctrl (97) stays independent from Virtual Left-Ctrl (29) */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 30, 97, 1, 4, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2); /* key 29 DOWN + key 97 DOWN */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
    assert(count_ev(21, 4) == 0 && g_clients[cidx].mods_depressed == 4U); /* Right Ctrl still holds Ctrl mask */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 31, 97, 0, 0, 18);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 97U && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
    assert(count_ev(21, 4) == 1 && g_evs[find_ev(21, 4, 0)].args[1] == 0U);

    /* 3b. Part 3A: symmetric right-modifier dedup & 1:1 wire adoption for all 4 families (54/97/100/126) + Left+Right+Virt */
    {
        static const struct { uint32_t bit; uint32_t lk; uint32_t rk; } fams[4] = {
            { WL_VIRT_MOD_SHIFT, 42U,  54U  },
            { WL_VIRT_MOD_CTRL,  29U,  97U  },
            { WL_VIRT_MOD_ALT,   56U,  100U },
            { WL_VIRT_MOD_SUPER, 125U, 126U },
        };
        for (int f = 0; f < 4; f++) {
            uint32_t bit = fams[f].bit, lk = fams[f].lk, rk = fams[f].rk;

            /* R1: Phys Right DOWN -> Virt DOWN (no dup!) -> Phys Right UP (adopted!) -> Virt UP (releases right!) */
            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 32, (jint)rk, 1, (jint)bit, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == rk && g_evs[find_ev(21, 3, 0)].args[3] == 1U);

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, (jint)bit);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0); /* ZERO double-press! */

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 33, (jint)rk, 0, 0, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0); /* Right key adopted! */
            assert(g_clients[cidx].mods_depressed == bit && g_clients[cidx].nkeys_down == 0);

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == rk && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
            assert(count_ev(21, 4) == 1 && g_evs[find_ev(21, 4, 0)].args[1] == 0U);

            /* R2: Phys Right DOWN -> Virt DOWN -> Virt UP -> Phys Right UP */
            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 34, (jint)rk, 1, (jint)bit, 18);
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, (jint)bit);
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 35, (jint)rk, 0, 0, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 2);
            int rk1 = find_ev(21, 3, 0);
            int rk2 = find_ev(21, 3, rk1 + 1);
            assert(g_evs[rk1].args[2] == rk && g_evs[rk1].args[3] == 1U);
            assert(g_evs[rk2].args[2] == rk && g_evs[rk2].args[3] == 0U);
            assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].nkeys_down == 0);

            /* R3: Left + Right + Virt: Phys Left DOWN -> Phys Right DOWN -> Virt DOWN -> Phys Right UP -> Phys Left UP (adopts Left) -> Virt UP */
            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 36, (jint)lk, 1, (jint)bit, 18);
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 36, (jint)rk, 1, (jint)bit, 18);
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, (jint)bit);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 2); /* lk DOWN + rk DOWN, zero virt dup */

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 37, (jint)rk, 0, (jint)bit, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == rk && g_evs[find_ev(21, 3, 0)].args[3] == 0U);

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 38, (jint)lk, 0, 0, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 0 && count_ev(21, 4) == 0); /* lk adopted */

            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == lk && g_evs[find_ev(21, 3, 0)].args[3] == 0U);
            assert(count_ev(21, 4) == 1 && g_evs[find_ev(21, 4, 0)].args[1] == 0U);

            /* R4: Re-pressing adopted right key suppresses dup DOWN and hands release back to physical UP */
            clear_evs();
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 39, (jint)rk, 1, (jint)bit, 18);
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, (jint)bit);
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 39, (jint)rk, 0, 0, 18);
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 39, (jint)rk, 1, (jint)bit, 18);
            Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
            Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 39, (jint)rk, 0, 0, 18);
            drain_client_out(cidx, peer);
            assert(count_ev(21, 3) == 2);
            rk1 = find_ev(21, 3, 0);
            rk2 = find_ev(21, 3, rk1 + 1);
            assert(g_evs[rk1].args[2] == rk && g_evs[rk1].args[3] == 1U);
            assert(g_evs[rk2].args[2] == rk && g_evs[rk2].args[3] == 0U);
            assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].nkeys_down == 0);
        }
    }

    /* 4. Part 3B: modsDepressed == -1 preserves phys_mods_depressed (synthetic key + temp Shift overlay) */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 40, 29, 1, 4, 18); /* Phys Ctrl held */
    drain_client_out(cidx, peer);
    clear_evs();
    /* Plain synthetic key with modsDepressed = -1, modsLocked = -1 preserves Ctrl (4) & locked (18) */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 41, 30, 1, -1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 41, 30, 0, -1, -1);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2 && count_ev(21, 4) == 0);
    assert(g_clients[cidx].phys_mods_depressed == 4U && g_clients[cidx].mods_depressed == 4U && g_clients[cidx].mods_locked == 18U);

    /* Shifted synthetic key (sendSyntheticKey flow) overlays temporary Shift on top of held Phys Ctrl */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_SHIFT);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 42, 30, 1, -1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 42, 30, 0, -1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 4); /* 42 DOWN, 30 DOWN, 30 UP, 42 UP */
    assert(count_ev(21, 4) == 2); /* modifiers(5), modifiers(4) */
    mi = find_ev(21, 4, 0);
    assert(g_evs[mi].args[1] == (WL_VIRT_MOD_CTRL | WL_VIRT_MOD_SHIFT) && g_evs[mi].args[3] == 18U);
    mi = find_ev(21, 4, mi + 1);
    assert(g_evs[mi].args[1] == WL_VIRT_MOD_CTRL && g_evs[mi].args[3] == 18U);
    assert(g_clients[cidx].phys_mods_depressed == 4U && g_clients[cidx].mods_depressed == 4U);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 43, 29, 0, 0, 18); /* Release Phys Ctrl */
    drain_client_out(cidx, peer);

    /* Shifted synthetic key while Phys Right-Shift (54) is already held: zero dup Shift key & preserves Phys Shift */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 44, 54, 1, 1, 18);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_SHIFT);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 45, 30, 1, -1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 45, 30, 0, -1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2 && count_ev(21, 4) == 0); /* ONLY 30 DOWN + UP */
    assert(g_clients[cidx].phys_mods_depressed == 1U && g_clients[cidx].mods_depressed == 1U);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 46, 54, 0, 0, 18);
    drain_client_out(cidx, peer);

    /* 4b. Legacy Synthetic Shift+A while Virtual Shift is active: zero duplicate key 42 */
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_SHIFT);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 40, 42, 1, 1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 40, 30, 1, 1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 40, 30, 0, 1, -1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid, 40, 42, 0, 0, -1);
    drain_client_out(cidx, peer);
    assert(count_ev(21, 3) == 2); /* ONLY key 30 DOWN + UP, zero duplicate 42 */
    k1 = find_ev(21, 3, 0);
    k2 = find_ev(21, 3, k1 + 1);
    assert(g_evs[k1].args[2] == 30U && g_evs[k1].args[3] == 1U);
    assert(g_evs[k2].args[2] == 30U && g_evs[k2].args[3] == 0U);
    assert(count_ev(21, 4) == 0 && g_clients[cidx].mods_depressed == 1U && g_clients[cidx].mods_locked == 18U);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);

    /* 5. Focus-loss with Virtual Alt active: zero synthetic Alt UP + unfocused drop */
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_ALT);
    drain_client_out(cidx, peer);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    mi = find_ev(21, 4, 0);
    int li = find_ev(21, 2, 0);
    assert(mi >= 0 && li > mi && g_evs[mi].args[1] == 0U && g_evs[mi].args[3] == 18U);
    assert(count_ev(21, 3) == 0); /* ZERO synthetic Alt UP! */
    assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].phys_mods_depressed == 0U);
    assert(g_clients[cidx].virt_mods_depressed == 0U && g_clients[cidx].virt_keys_down == 0U);
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) assert(g_clients[cidx].virt_wire_keys[m] == 0U);
    assert(g_clients[cidx].focused_kb_surf == 0U);

    /* Unfocused nativeSetVirtualModifiers MUST drop without stealing focus */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    drain_client_out(cidx, peer);
    assert(g_nevs == 0);
    assert(g_clients[cidx].focused_kb_surf == 0U && g_clients[cidx].virt_mods_depressed == 0U);

    /* Silent clear while unfocused with focused_kb_surf == 0 clears virt_wire_keys too */
    g_clients[cidx].virt_mods_depressed = WL_VIRT_MOD_SHIFT;
    g_clients[cidx].virt_keys_down = WL_VIRT_MOD_SHIFT;
    g_clients[cidx].virt_wire_keys[1] = 42U;
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);
    assert(g_nevs == 0 && g_clients[cidx].virt_mods_depressed == 0U && g_clients[cidx].virt_keys_down == 0U);
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) assert(g_clients[cidx].virt_wire_keys[m] == 0U);

    /* Refocus + Part 3C re-sync of locked virtual modifier after focus regain */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_CTRL);
    drain_client_out(cidx, peer);
    assert(find_ev(21, 1, 0) >= 0); /* wl_keyboard.enter */
    assert(count_ev(21, 3) == 1 && g_evs[find_ev(21, 3, 0)].args[2] == 29U && g_evs[find_ev(21, 3, 0)].args[3] == 1U);
    assert(g_clients[cidx].virt_mods_depressed == WL_VIRT_MOD_CTRL && g_clients[cidx].virt_wire_keys[0] == 29U);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, 0);
    drain_client_out(cidx, peer);

    /* 5b. Part 3C multi-window focus recovery: win->focused already 1 while another client stole focused_kb_surf */
    {
        int peer2 = -1;
        int cidx2 = setup_client(1, &peer2);
        send_u32_1(cidx2, 1, 1, 2);
        send_bind(cidx2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
        send_bind(cidx2, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
        send_bind(cidx2, 2, G_SEAT,       "wl_seat", 5, 5);
        send_u32_1(cidx2, 3, 0, 10);
        send_u32_2(cidx2, 4, 2, 11, 10);
        send_u32_1(cidx2, 11, 1, 12);
        send_req(cidx2, 10, 6, NULL);
        send_u32_1(cidx2, 5, 1, 21); /* wl_keyboard 21 on client 2 */
        struct wl_surf *s2 = surf_get(&g_clients[cidx2], 10);
        assert(s2 && s2->win_idx >= 0);
        int wid2 = g_wins[s2->win_idx].win_id;
        drain_client_out(cidx2, peer2);

        /* Client 2 takes keyboard focus while win1->focused is still 1 (e.g. concurrent multi-window open) */
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid2, JNI_TRUE);
        drain_client_out(cidx, peer);
        drain_client_out(cidx2, peer2);
        assert(win->focused == 1 && g_clients[cidx].focused_kb_surf == 0U);
        assert(g_clients[cidx2].focused_kb_surf == 10U);

        /* Calling nativeSetFocus(wid, true) when win->focused == 1 MUST recover keyboard focus for client 1! */
        clear_evs();
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
        drain_client_out(cidx, peer);
        assert(g_clients[cidx].focused_kb_surf == 10U);
        assert(g_clients[cidx2].focused_kb_surf == 0U);
        assert(find_ev(21, 1, 0) >= 0); /* wl_keyboard.enter emitted to client 1 */

        pthread_mutex_lock(&g_lock);
        client_destroy(cidx2);
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        close(peer2);
    }

    /* 6. Locked pointer kind=1 re-anchor prevents jump delta on consecutive drags */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 100, 400.0f, 300.0f, 0);
    send_constraint(cidx, 7, 1, 30, 10, 20, 0, PTR_LIFETIME_PERSISTENT); /* lock_pointer */
    drain_client_out(cidx, peer);
    assert(win->ptr_locked == 1);

    /* Drag 1: press at (400,300), move to (450,320), release */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 110, 400.0f, 300.0f, 0x112);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 115, 450.0f, 320.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 2, 120, 450.0f, 320.0f, 0x112);
    drain_client_out(cidx, peer);
    int rm1 = find_ev(22, 0, 0); /* zwp_relative_pointer_v1.relative_motion */
    assert(rm1 >= 0);
    assert((int32_t)g_evs[rm1].args[2] == 50 * 256 && (int32_t)g_evs[rm1].args[3] == 20 * 256);

    /* Drag 2 at completely different screen coords (100,100) -> (110,105): kind=1 re-anchors -> delta (+10,+5), ZERO jump! */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 1, 130, 100.0f, 100.0f, 0x112);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 0, 135, 110.0f, 105.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid, 0, 2, 140, 110.0f, 105.0f, 0x112);
    drain_client_out(cidx, peer);
    assert(count_ev(22, 0) == 1);
    int rm2 = find_ev(22, 0, 0);
    assert((int32_t)g_evs[rm2].args[2] == 10 * 256 && (int32_t)g_evs[rm2].args[3] == 5 * 256);

    /* 7. destroy_win with Virtual Alt active: zero synthetic Alt UP and all 5 fields zeroed */
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, wid, WL_VIRT_MOD_ALT);
    drain_client_out(cidx, peer);
    clear_evs();
    send_req(cidx, 12, 0, NULL); /* xdg_toplevel.destroy */
    drain_client_out(cidx, peer);
    mi = find_ev(21, 4, 0);
    li = find_ev(21, 2, 0);
    assert(mi >= 0 && li > mi && g_evs[mi].args[1] == 0U && g_evs[mi].args[3] == 18U);
    assert(count_ev(21, 3) == 0);
    assert(g_clients[cidx].mods_depressed == 0U && g_clients[cidx].phys_mods_depressed == 0U);
    assert(g_clients[cidx].virt_mods_depressed == 0U && g_clients[cidx].virt_keys_down == 0U);
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) assert(g_clients[cidx].virt_wire_keys[m] == 0U);
    assert(g_clients[cidx].nkeys_down == 0);

    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer);
}

static void call_ime(int wid, int del_b, int del_a, const char *commit, const char *preedit, int cursor) {
    struct wl_test_byte_array cb = { .len = commit ? (jsize)strlen(commit) : 0, .data = (const uint8_t *)commit };
    struct wl_test_byte_array pb = { .len = preedit ? (jsize)strlen(preedit) : 0, .data = (const uint8_t *)preedit };
    Java_today_honkai_oronix_WaylandServer_nativeImeUpdate(
        &g_mock_env, g_cls, wid, del_b, del_a,
        commit ? (jbyteArray)&cb : NULL,
        preedit ? (jbyteArray)&pb : NULL,
        cursor);
}

static void assert_preedit_ev(int idx, const char *expected_text, int32_t expected_cur) {
    assert(idx >= 0 && g_evs[idx].op == 2);
    uint32_t slen = g_evs[idx].args[0];
    size_t cur_off;
    if (!expected_text) {
        assert(slen == 0U);
        cur_off = 4;
    } else {
        size_t elen = strlen(expected_text);
        assert(slen == (uint32_t)(elen + 1U));
        assert(memcmp(g_evs[idx].raw + 4, expected_text, elen + 1) == 0);
        cur_off = 4 + align4(slen);
    }
    int32_t cb = 0, ce = 0;
    memcpy(&cb, g_evs[idx].raw + cur_off, 4);
    memcpy(&ce, g_evs[idx].raw + cur_off + 4, 4);
    assert(cb == expected_cur && ce == expected_cur);
}

static void assert_commit_ev(int idx, const char *expected_text) {
    assert(idx >= 0 && g_evs[idx].op == 3);
    size_t elen = strlen(expected_text);
    assert(g_evs[idx].args[0] == (uint32_t)(elen + 1U));
    assert(memcmp(g_evs[idx].raw + 4, expected_text, elen + 1) == 0);
}

static void test_text_input_ime(void) {
    int peer = -1;
    int cidx = setup_client(0, &peer);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(cidx, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx, 2, G_TEXT_INPUT, "zwp_text_input_manager_v3", 1, 6);

    send_u32_1(cidx, 3, 0, 10);       /* surface 10 */
    send_u32_2(cidx, 4, 2, 11, 10);   /* xdg_surface 11 */
    send_u32_1(cidx, 11, 1, 12);      /* toplevel 12 */
    send_req(cidx, 10, 6, NULL);      /* commit -> maps win */

    struct wl_surf *surf = surf_get(&g_clients[cidx], 10);
    assert(surf && surf->win_idx >= 0);
    int wid = g_wins[surf->win_idx].win_id;

    /* Before binding text_input object: neither hasTextInput nor hasActiveTextInput */
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasTextInput(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Bind text_input 20, focus window, but do not enable yet */
    send_u32_2(cidx, 6, 1, 20, 5); /* get_text_input(20, seat=5) */
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasTextInput(&g_mock_env, g_cls, wid) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(&g_mock_env, g_cls, wid) == JNI_FALSE);

    /* Updates while disabled are dropped without sending events */
    clear_evs();
    call_ime(wid, 0, 0, "abc", NULL, 0);
    drain_client_out(cidx, peer);
    assert(g_nevs == 0);

    /* Enable + commit -> serial becomes 1, hasActiveTextInput becomes TRUE */
    send_req(cidx, 20, 1, NULL); /* enable */
    send_req(cidx, 20, 7, NULL); /* commit */
    drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(&g_mock_env, g_cls, wid) == JNI_TRUE);

    /* 1. Preedit update ("zhong", cursor=5) */
    clear_evs();
    call_ime(wid, 0, 0, NULL, "zhong", 5);
    drain_client_out(cidx, peer);
    assert(g_nevs == 2);
    assert_preedit_ev(0, "zhong", 5);
    assert(g_evs[1].obj == 20 && g_evs[1].op == 5 && g_evs[1].args[0] == 1U); /* done(serial=1) */

    /* 2. Composition cancel (empty commit + empty preedit) MUST emit preedit_string(NULL, 0, 0) + done */
    clear_evs();
    call_ime(wid, 0, 0, NULL, NULL, 0);
    drain_client_out(cidx, peer);
    assert(g_nevs == 2);
    assert_preedit_ev(0, NULL, 0);
    assert(g_evs[1].obj == 20 && g_evs[1].op == 5 && g_evs[1].args[0] == 1U);

    /* Second cancel when no preedit active sends done only (no spurious preedit_string) */
    clear_evs();
    call_ime(wid, 0, 0, NULL, NULL, 0);
    drain_client_out(cidx, peer);
    assert(g_nevs == 1);
    assert(g_evs[0].obj == 20 && g_evs[0].op == 5 && g_evs[0].args[0] == 1U);

    /* 3. Preedit followed by commit ("中文", empty preedit) emits commit_string + preedit_string(NULL) + done */
    call_ime(wid, 0, 0, NULL, "zhongwen", 8);
    drain_client_out(cidx, peer);
    clear_evs();
    call_ime(wid, 0, 0, "\xe4\xb8\xad\xe6\x96\x87", NULL, 0); /* "中文" */
    drain_client_out(cidx, peer);
    assert(g_nevs == 3);
    assert_commit_ev(0, "\xe4\xb8\xad\xe6\x96\x87");
    assert_preedit_ev(1, NULL, 0);
    assert(g_evs[2].obj == 20 && g_evs[2].op == 5 && g_evs[2].args[0] == 1U);

    /* Direct commit without prior preedit emits commit_string + done (no spurious preedit_string) */
    clear_evs();
    call_ime(wid, 0, 0, "\xe4\xbd\xa0\xe5\xa5\xbd", NULL, 0); /* "你好" */
    drain_client_out(cidx, peer);
    assert(g_nevs == 2);
    assert_commit_ev(0, "\xe4\xbd\xa0\xe5\xa5\xbd");
    assert(g_evs[1].obj == 20 && g_evs[1].op == 5);

    /* 4. Out-of-bounds and mid-UTF-8 cursor clamping (including inside the FIRST multibyte char!) */
    const char *zh = "\xe4\xb8\xad\xe6\x96\x87"; /* "中文": 6 bytes (0..3, 3..6) */
    const int in_cursors[]  = { -5, 0, 1, 2, 3, 4, 5, 6, 99 };
    const int exp_cursors[] = {  0, 0, 0, 0, 3, 3, 3, 6,  6 };
    for (size_t k = 0; k < sizeof(in_cursors) / sizeof(in_cursors[0]); k++) {
        clear_evs();
        call_ime(wid, 0, 0, NULL, zh, in_cursors[k]);
        drain_client_out(cidx, peer);
        assert(g_nevs == 2);
        assert_preedit_ev(0, zh, exp_cursors[k]);
    }
    /* 4-byte emoji "😀a" (5 bytes: 0..4, 4..5): offsets 1,2,3 must floor to 0 */
    const char *emoji = "\xf0\x9f\x98\x80" "a";
    for (int cur = 1; cur <= 3; cur++) {
        clear_evs();
        call_ime(wid, 0, 0, NULL, emoji, cur);
        drain_client_out(cidx, peer);
        assert(g_nevs == 2);
        assert_preedit_ev(0, emoji, 0);
    }
    clear_evs();
    call_ime(wid, 0, 0, NULL, emoji, 4);
    drain_client_out(cidx, peer);
    assert_preedit_ev(0, emoji, 4);

    /* 5. delete_surrounding_text + commit_string + preedit_string combined */
    clear_evs();
    call_ime(wid, 3, 2, "ok", "next", 2);
    drain_client_out(cidx, peer);
    assert(g_nevs == 4);
    assert(g_evs[0].obj == 20 && g_evs[0].op == 4 && g_evs[0].args[0] == 3U && g_evs[0].args[1] == 2U);
    assert_commit_ev(1, "ok");
    assert_preedit_ev(2, "next", 2);
    assert(g_evs[3].obj == 20 && g_evs[3].op == 5);

    /* 6. Multi-chunk (>4000B) UTF-8 commit while preedit is active clears preedit on first done */
    char big[4500];
    size_t blen = 0;
    while (blen + 3 <= 4200) {
        big[blen++] = '\xe4'; big[blen++] = '\xb8'; big[blen++] = '\xad'; /* 1400 x "中" = 4200 bytes */
    }
    big[blen] = '\0';
    clear_evs();
    call_ime(wid, 0, 0, big, NULL, 0);
    drain_client_out(cidx, peer);
    /* Expect: commit(3999B) + preedit(NULL) + done + commit(201B) + done */
    assert(g_nevs == 5);
    assert(g_evs[0].obj == 20 && g_evs[0].op == 3 && g_evs[0].args[0] == 3999U + 1U);
    assert_preedit_ev(1, NULL, 0);
    assert(g_evs[2].obj == 20 && g_evs[2].op == 5);
    assert(g_evs[3].obj == 20 && g_evs[3].op == 3 && g_evs[3].args[0] == 201U + 1U);
    assert(g_evs[4].obj == 20 && g_evs[4].op == 5);

    /* 7. Focus loss clears enabled & has_preedit; refocus + enable starts clean */
    call_ime(wid, 0, 0, NULL, "abc", 3);
    drain_client_out(cidx, peer);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_FALSE);
    drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(&g_mock_env, g_cls, wid) == JNI_FALSE);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid, JNI_TRUE);
    send_req(cidx, 20, 1, NULL); /* enable */
    send_req(cidx, 20, 7, NULL); /* commit -> serial=2 */
    drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(&g_mock_env, g_cls, wid) == JNI_TRUE);
    clear_evs();
    call_ime(wid, 0, 0, "x", NULL, 0);
    drain_client_out(cidx, peer);
    assert(g_nevs == 2); /* commit + done(serial=2), NO stale preedit clear from prior focus */
    assert_commit_ev(0, "x");
    assert(g_evs[1].obj == 20 && g_evs[1].op == 5 && g_evs[1].args[0] == 2U);

    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer);
}

int main(void) {
    wl_test_gpu_reset();
    wl_test_jni_reset();
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_ptr_lock = (jmethodID)17;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 240;

    test_focus_and_cleanup();
    test_pointer_gestures();
    test_xkb_numpad_keymap();
    test_xkb_keymap_fd();
    test_virtual_modifiers_and_locked_mmb();
    test_text_input_ime();

    printf("ALL wl_input_gestures tests passed!\n");
    return 0;
}
