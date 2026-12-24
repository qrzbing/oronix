/*
 * Host unit test for Oronix's Wayland zwp_relative_pointer_manager_v1 and
 * zwp_pointer_constraints_v1 wire protocol, scaling, cursor hints, regions,
 * lifetime semantics, and destruction safety.
 */
#include "wl_test_harness.h"
#include <assert.h>

/* --- Mock JNI callback recorder for CB_PTR_LOCK --- */
static struct {
    int win_id;
    int locked;
} g_lock_cbs[32];
static int g_nlock_cbs = 0;

static void mock_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == g_mid_ptr_lock) {
        int wid = va_arg(ap, int);
        int locked = va_arg(ap, int);
        assert(g_nlock_cbs < 32);
        g_lock_cbs[g_nlock_cbs].win_id = wid;
        g_lock_cbs[g_nlock_cbs].locked = locked;
        g_nlock_cbs++;
    }
}

static void clear_lock_cbs(void) { g_nlock_cbs = 0; }

#define g_mock_env g_wl_jni_env
#define g_evs g_wl_evs
#define g_nevs g_wl_nevs
#define drain_client_out wl_test_drain_client_out
#define clear_evs wl_test_clear_evs
#define find_ev wl_test_find_ev
#define send_req wl_test_send_req
#define send_u32_1 wl_test_send_u32_1
#define send_u32_2 wl_test_send_u32_2
#define send_bind wl_test_send_bind
#define setup_client wl_test_setup_client

static void send_constraint(int cidx, uint32_t mgr, uint16_t op,
                            uint32_t id, uint32_t surf, uint32_t ptr, uint32_t reg, uint32_t life) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id); mb_u32(&m, surf); mb_u32(&m, ptr); mb_u32(&m, reg); mb_u32(&m, life);
    wl_test_send_req(cidx, mgr, op, &m);
}

static jboolean call_set_layout(jint epoch, int n, const jint *wids, const jint *tiles,
                                const jint *logs, const jint *scales) {
    struct wl_test_int_array a_w = { .len = n };
    struct wl_test_int_array a_t = { .len = n * 4 };
    struct wl_test_int_array a_l = { .len = n * 2 };
    struct wl_test_int_array a_s = { .len = n };
    if (n > 0 && wids && tiles && logs && scales) {
        assert(n <= MAX_WINS);
        memcpy(a_w.data, wids, (size_t)n * sizeof(jint));
        memcpy(a_t.data, tiles, (size_t)(n * 4) * sizeof(jint));
        memcpy(a_l.data, logs, (size_t)(n * 2) * sizeof(jint));
        memcpy(a_s.data, scales, (size_t)n * sizeof(jint));
    }
    return Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
        &g_mock_env, g_cls, epoch,
        (jintArray)&a_w, (jintArray)&a_t, (jintArray)&a_l, (jintArray)&a_s);
}

int main(void) {
    wl_test_gpu_reset();
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .call_static_void = mock_call_static_void,
    });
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

    /* 11. ptr_view_valid invalidation across nativeAttachSurface & nativeStreamSetLayout transitions
     *     (portrait <-> landscape / scale / cull / detach -> zero phantom relative_motion jump!) */
    wl_test_gpu_enable_mock(1);
    int peer4 = -1;
    int cidx4 = setup_client(3, &peer4);
    send_u32_1(cidx4, 1, 1, 2);
    send_bind(cidx4, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx4, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    send_bind(cidx4, 2, G_SEAT,       "wl_seat", 5, 5);
    send_bind(cidx4, 2, G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1, 6);
    send_bind(cidx4, 2, G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1, 7);
    send_bind(cidx4, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 8);

    send_u32_1(cidx4, 3, 0, 10);
    send_u32_2(cidx4, 4, 2, 11, 10);
    send_u32_1(cidx4, 11, 1, 12);
    send_u32_2(cidx4, 8, 1, 13, 10);
    send_req(cidx4, 10, 6, NULL); /* initial commit maps window */
    send_u32_1(cidx4, 5, 0, 20);  /* wl_pointer */
    send_u32_2(cidx4, 6, 1, 21, 20); /* zwp_relative_pointer_v1 */
    drain_client_out(cidx4, peer4);

    struct wl_surf *s4 = surf_get(&g_clients[cidx4], 10);
    assert(s4 && s4->win_idx >= 0);
    struct wl_win *w4 = &g_wins[s4->win_idx];
    int wid4 = w4->win_id;
    s4->c_dw = 1080; s4->c_dh = 1920;

    ANativeWindow local_nw = { .dummy = 41 };
    ANativeWindow enc_nw1 = { .dummy = 42 };
    ANativeWindow enc_nw2 = { .dummy = 43 };

    /* Local attach (portrait 1080x2400 @ 240) + focus + establish ptr_view_valid */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid4, (jobject)&local_nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, wid4, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 10, 100.0f, 100.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 20, 120.0f, 110.0f, 0);
    assert(g_clients[cidx4].ptr_view_valid == 1);
    drain_client_out(cidx4, peer4);

    /* Local geometry change via nativeAttachSurface (portrait -> landscape) MUST clear ptr_view_valid */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid4, (jobject)&local_nw, 2400, 1080, 2400, 1080, 240, 0) == JNI_TRUE);
    assert(g_clients[cidx4].ptr_view_valid == 0);
    drain_client_out(cidx4, peer4);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 30, 1200.0f, 500.0f, 0);
    drain_client_out(cidx4, peer4);
    assert(find_ev(20, 2, 0) >= 0); /* motion sent */
    assert(find_ev(21, 0, 0) < 0);  /* ZERO phantom relative_motion jump! */
    assert(g_clients[cidx4].ptr_view_valid == 1);

    /* Local scale change via nativeAttachSurface MUST also clear ptr_view_valid */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid4, (jobject)&local_nw, 2400, 1080, 2400, 1080, 360, 0) == JNI_TRUE);
    assert(g_clients[cidx4].ptr_view_valid == 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 40, 800.0f, 400.0f, 0);
    assert(g_clients[cidx4].ptr_view_valid == 1);
    drain_client_out(cidx4, peer4);

    /* 12. Host-Coordinated Stream Pointer Lock full lifecycle */
    /* 12a. Pre-existing active local PERSISTENT lock -> entering stream deactivates local lock
     *      and reports CB_PTR_LOCK(1) to stream host! */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx4, 7, 1, 30, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx4, peer4);
    assert(find_ev(30, 0, 0) >= 0); /* local locked */
    assert(w4->ptr_locked == 1 && w4->ptr_lock_reported == 1 && w4->stream_ptr_locked == 0);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 1);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw1, 1920, 1080, 60) == JNI_TRUE);
    clear_evs(); clear_lock_cbs();
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 1920, 1080 }, l[2] = { 1920, 1080 }, s[1] = { 120 };
        assert(call_set_layout(1, 1, w, t, l, s) == JNI_TRUE);
    }
    drain_client_out(cidx4, peer4);
    assert(w4->stream_active == 1 && w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && w4->ptr_lock_reported == 1);
    assert(g_clients[cidx4].ptr_view_valid == 0); /* entering stream cleared ptr_view_valid */
    assert(find_ev(30, 1, 0) >= 0); /* stale local lock deactivated (unlocked sent to guest) */
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 1);

    /* Destroy lock while inactive in stream -> CB_PTR_LOCK(0) MUST fire! */
    clear_evs(); clear_lock_cbs();
    send_req(cidx4, 30, 0, NULL); /* destroy inactive OBJ_LOCKED_PTR */
    drain_client_out(cidx4, peer4);
    assert(w4->ptr_lock_reported == 0 && w4->stream_ptr_locked == 0);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 0);

    /* 12b. Guest creates OBJ_LOCKED_PTR while stream_active=1 (even BEFORE pointer enter!)
     *      -> pc->active stays 0, CB_PTR_LOCK(1) fires immediately; unlocked motion emits
     *      wl_pointer.motion and suppresses relative_motion (no osu! phantom drift!). */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 4, 50, 0.0f, 0.0f, 0); /* leave */
    assert(g_clients[cidx4].focused_ptr_surf == 0);
    drain_client_out(cidx4, peer4);

    clear_evs(); clear_lock_cbs();
    send_constraint(cidx4, 7, 1, 31, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx4, peer4);
    assert(find_ev(31, 0, 0) < 0); /* NOT activated until browser confirms Pointer Lock */
    assert(w4->ptr_locked == 0 && w4->stream_ptr_locked == 0 && w4->ptr_lock_reported == 1);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 1);

    /* Unlocked mouse moves in stream while ptr_lock_reported=1 && !stream_ptr_locked:
     * MUST deliver wl_pointer.motion, MUST NOT deliver relative_motion, MUST NOT activate lock! */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 60, 400.0f, 300.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 70, 450.0f, 320.0f, 0);
    drain_client_out(cidx4, peer4);
    assert(find_ev(20, 2, 0) >= 0); /* wl_pointer.motion delivered */
    assert(find_ev(21, 0, 0) < 0);  /* relative_motion suppressed! */
    assert(find_ev(31, 0, 0) < 0);  /* still not locked! */
    assert(g_nlock_cbs == 0);

    /* 12c. Host confirms DOM Pointer Lock even if pointer was left (top-bar Lock button):
     *      auto-enters center (lw*128, lh*128) + sends locked + nativePointerRelative + kind=5/6 */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 4, 75, 0.0f, 0.0f, 0); /* leave */
    assert(g_clients[cidx4].focused_ptr_surf == 0);
    s4->c_dw = 1920; s4->c_dh = 1080;
    drain_client_out(cidx4, peer4);

    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    int enter_i = find_ev(20, 0, 0);
    int lock_i = find_ev(31, 0, 0);
    assert(enter_i >= 0 && lock_i > enter_i);
    assert((int32_t)g_evs[enter_i].args[2] == 1920 * 128 && (int32_t)g_evs[enter_i].args[3] == 1080 * 128);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1 && w4->ptr_lock_reported == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(&g_mock_env, g_cls, wid4) == JNI_TRUE);
    assert(g_nlock_cbs == 0); /* already reported 1 */

    /* nativePointerRelative delivers raw 1:1 deltas, kind=5/6 delivers buttons without touching ptr_view_x/y */
    g_clients[cidx4].ptr_view_valid = 1;
    g_clients[cidx4].ptr_view_x = 123.0f;
    g_clients[cidx4].ptr_view_y = 456.0f;
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 5, 80, 0.0f, 0.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 6, 81, 0.0f, 0.0f, 0x110);
    drain_client_out(cidx4, peer4);
    assert(g_clients[cidx4].ptr_view_valid == 1 &&
           g_clients[cidx4].ptr_view_x == 123.0f && g_clients[cidx4].ptr_view_y == 456.0f);
    assert(find_ev(20, 3, 0) >= 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerRelative(&g_mock_env, g_cls, wid4, 15.0f, -8.0f, 82000LL);
    drain_client_out(cidx4, peer4);
    int rli = find_ev(21, 0, 0);
    assert(rli >= 0 && (int32_t)g_evs[rli].args[2] == 15 * 256 && (int32_t)g_evs[rli].args[3] == -8 * 256);
    assert(g_clients[cidx4].ptr_view_valid == 0);

    /* 12d. Seamless encoder reopen (nativeStreamSinkOpen + nativeStreamSetLayout):
     *      preserves stream_ptr_locked=1 and active lock while clearing ptr_view_valid=0! */
    g_clients[cidx4].ptr_view_valid = 1;
    g_clients[cidx4].ptr_view_win_id = wid4;
    clear_evs(); clear_lock_cbs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw2, 1080, 1920, 60) == JNI_TRUE);
    assert(g_clients[cidx4].ptr_view_valid == 0);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1 && w4->ptr_lock_reported == 1);
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 1080, 1920 }, l[2] = { 1080, 1920 }, s[1] = { 120 };
        assert(call_set_layout(2, 1, w, t, l, s) == JNI_TRUE);
    }
    drain_client_out(cidx4, peer4);
    assert(w4->stream_active == 1 && w4->stream_ptr_locked == 1 && w4->ptr_locked == 1 && w4->ptr_lock_reported == 1);
    assert(g_clients[cidx4].ptr_view_valid == 0);
    assert(find_ev(31, 1, 0) < 0); /* ZERO transient unlocked! */
    assert(find_ev(31, 0, 0) < 0); /* ZERO duplicate locked! */
    assert(g_nlock_cbs == 0);      /* ZERO CB_PTR_LOCK flicker! */

    /* 12e. Browser Esc -> nativeStreamSetPointerLock(JNI_FALSE):
     *      sends unlocked, CB_PTR_LOCK stays 1 (PERSISTENT), next JNI_TRUE immediately re-locks! */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_FALSE);
    drain_client_out(cidx4, peer4);
    assert(find_ev(31, 1, 0) >= 0); /* zwp_locked_pointer_v1.unlocked */
    assert(w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && w4->ptr_lock_reported == 1);
    assert(g_nlock_cbs == 0); /* stays 1 so browser knows guest still wants lock on next click */

    /* Unlocked motion after browser Esc sends wl_pointer.motion and suppresses relative_motion */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 90, 200.0f, 200.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 95, 240.0f, 210.0f, 0);
    drain_client_out(cidx4, peer4);
    assert(find_ev(20, 2, 0) >= 0 && find_ev(21, 0, 0) < 0 && find_ev(31, 0, 0) < 0);

    /* Next browser confirmation immediately re-locks */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(find_ev(31, 0, 0) >= 0);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1 && w4->ptr_lock_reported == 1);
    assert(g_nlock_cbs == 0);

    /* 12f. Culling a stream-locked window (tw=0, th=0) deactivates lock & clears stream_ptr_locked */
    g_clients[cidx4].ptr_view_valid = 1;
    g_clients[cidx4].ptr_view_win_id = wid4;
    clear_evs(); clear_lock_cbs();
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 0, 0 }, l[2] = { 1080, 1920 }, s[1] = { 120 };
        assert(call_set_layout(3, 1, w, t, l, s) == JNI_TRUE);
    }
    drain_client_out(cidx4, peer4);
    assert(w4->stream_culled == 1 && w4->stream_ptr_locked == 0 && w4->ptr_locked == 0);
    assert(g_clients[cidx4].ptr_view_valid == 0);
    assert(find_ev(31, 1, 0) >= 0); /* unlocked sent on cull */
    assert(w4->ptr_lock_reported == 1); /* PERSISTENT guest lock still wanted once unculled */
    /* Stale lock confirmation while culled must be ignored */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && find_ev(31, 0, 0) < 0);

    /* Uncull -> re-lock -> guest destroys ACTIVE PERSISTENT OBJ_LOCKED_PTR -> CB_PTR_LOCK(0) & reset! */
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 1080, 1920 }, l[2] = { 1080, 1920 }, s[1] = { 120 };
        assert(call_set_layout(4, 1, w, t, l, s) == JNI_TRUE);
    }
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1);

    clear_evs(); clear_lock_cbs();
    send_req(cidx4, 31, 0, NULL); /* guest destroys ACTIVE PERSISTENT OBJ_LOCKED_PTR */
    drain_client_out(cidx4, peer4);
    assert(find_ev(31, 1, 0) < 0); /* never send unlocked after client destroy */
    assert(w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && w4->ptr_lock_reported == 0);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 0);

    /* 12g. Leaving stream via nativeStreamSinkClose clears stream_ptr_locked & reports CB_PTR_LOCK(0),
     *      and stale nativeStreamSetPointerLock(JNI_TRUE) after leaving stream is ignored. */
    clear_evs(); clear_lock_cbs();
    send_constraint(cidx4, 7, 1, 32, 10, 20, 0, PTR_LIFETIME_PERSISTENT);
    drain_client_out(cidx4, peer4);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].locked == 1);
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1);

    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_active == 0 && w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && w4->ptr_lock_reported == 0);
    assert(find_ev(32, 1, 0) >= 0); /* unlocked sent on stream close */
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].win_id == wid4 && g_lock_cbs[0].locked == 0);

    /* Stale nativeStreamSetPointerLock(JNI_TRUE) after leaving stream is ignored */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && find_ev(32, 0, 0) < 0 && g_nlock_cbs == 0);

    /* 12h. Quiet reopen followed by sink close (window never re-entered layout) cleanly resets lock */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw1, 1920, 1080, 60) == JNI_TRUE);
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 1920, 1080 }, l[2] = { 1920, 1080 }, s[1] = { 120 };
        assert(call_set_layout(5, 1, w, t, l, s) == JNI_TRUE);
    }
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1 && w4->ptr_lock_reported == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw2, 1080, 1920, 60) == JNI_TRUE);
    assert(w4->stream_active == 0 && w4->stream_ptr_locked == 1);
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    drain_client_out(cidx4, peer4);
    assert(w4->stream_ptr_locked == 0 && w4->ptr_locked == 0 && w4->ptr_lock_reported == 0);
    assert(find_ev(32, 1, 0) >= 0);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);

    /* 12i. wl_pointer.release while INACTIVE OBJ_LOCKED_PTR in stream -> CB_PTR_LOCK(0) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw1, 1920, 1080, 60) == JNI_TRUE);
    clear_lock_cbs();
    {
        jint w[1] = { wid4 }, t[4] = { 0, 0, 1920, 1080 }, l[2] = { 1920, 1080 }, s[1] = { 120 };
        assert(call_set_layout(6, 1, w, t, l, s) == JNI_TRUE);
    }
    drain_client_out(cidx4, peer4);
    assert(w4->ptr_lock_reported == 1 && w4->ptr_locked == 0);
    clear_lock_cbs();
    send_req(cidx4, 20, 1, NULL); /* wl_pointer.release */
    drain_client_out(cidx4, peer4);
    assert(w4->ptr_lock_reported == 0 && w4->stream_ptr_locked == 0);
    assert(g_nlock_cbs == 1 && g_lock_cbs[0].locked == 0);

    /* 12j. Region-constrained OBJ_LOCKED_PTR already entered outside region:
     *      nativeStreamSetPointerLock(JNI_TRUE) clamps pointer into region and activates lock;
     *      idempotent repeated nativeStreamSetPointerLock(JNI_TRUE) emits zero duplicate locked/CB flicker;
     *      and nativePointerRelative auto-recovers focus if focused_ptr_surf was cleared while stream_ptr_locked=1. */
    send_req(cidx4, 32, 0, NULL); /* destroy inert locked_ptr 32 */
    send_req(cidx4, 21, 0, NULL); /* destroy inert rel_ptr 21 */
    send_u32_1(cidx4, 5, 0, 23);  /* wl_seat.get_pointer(23) */
    send_u32_2(cidx4, 6, 1, 24, 23); /* get_relative_pointer(24, 23) */
    send_u32_1(cidx4, 3, 1, 45);  /* create_region(45) */
    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, 500); mb_i32(&m, 400); mb_i32(&m, 200); mb_i32(&m, 150); /* [500..700) x [400..550) */
        send_req(cidx4, 45, 1, &m);
    }
    /* Enter surface at (10, 10) — outside [500..700) x [400..550) */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4, 0, 0, 200, 10.0f, 10.0f, 0);
    send_constraint(cidx4, 7, 1, 37, 10, 23, 45, PTR_LIFETIME_PERSISTENT);
    send_req(cidx4, 45, 0, NULL);
    drain_client_out(cidx4, peer4);
    assert(w4->ptr_lock_reported == 1 && w4->ptr_locked == 0);

    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(find_ev(37, 0, 0) >= 0); /* locked activated after clamping into region! */
    assert(w4->stream_ptr_locked == 1 && w4->ptr_locked == 1);
    assert(g_clients[cidx4].ptr_fx == 500 * 256 && g_clients[cidx4].ptr_fy == 400 * 256);

    /* Idempotent re-sync (simulates CastServer.applyStreamLayoutLocked post-layout re-apply) */
    clear_evs(); clear_lock_cbs();
    Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(&g_mock_env, g_cls, wid4, JNI_TRUE);
    drain_client_out(cidx4, peer4);
    assert(find_ev(37, 0, 0) < 0 && find_ev(37, 1, 0) < 0 && g_nlock_cbs == 0);

    /* Simulated focused_ptr_surf loss while stream_ptr_locked=1 -> nativePointerRelative recovers & delivers */
    g_clients[cidx4].focused_ptr_surf = 0;
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerRelative(&g_mock_env, g_cls, wid4, 7.0f, -3.0f, 210000LL);
    drain_client_out(cidx4, peer4);
    assert(g_clients[cidx4].focused_ptr_surf == 10U);
    {
        int ri = find_ev(24, 0, 0);
        assert(ri >= 0 && (int32_t)g_evs[ri].args[2] == 7 * 256 && (int32_t)g_evs[ri].args[3] == -3 * 256);
    }

    /* 12k. Multi-window client (same wl_client, e.g., Xwayland-satellite):
     *      kind=5 locked button down on window B while pointer hovered on window A switches focus to B! */
    send_u32_1(cidx4, 3, 0, 50); /* surface 50 (window B) */
    send_u32_2(cidx4, 4, 2, 51, 50);
    send_u32_1(cidx4, 51, 1, 52);
    send_req(cidx4, 50, 6, NULL); /* maps window B */
    drain_client_out(cidx4, peer4);
    struct wl_surf *s4b = surf_get(&g_clients[cidx4], 50);
    assert(s4b && s4b->win_idx >= 0);
    int wid4b = g_wins[s4b->win_idx].win_id;
    assert(g_clients[cidx4].focused_ptr_surf == 10U); /* currently on window A */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4b, 0, 5, 220, 0.0f, 0.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, wid4b, 0, 6, 221, 0.0f, 0.0f, 0x110);
    drain_client_out(cidx4, peer4);
    assert(g_clients[cidx4].focused_ptr_surf == 50U); /* switched to window B before button press! */
    {
        int ei = find_ev(23, 0, 0);
        int bi = find_ev(23, 3, 0);
        assert(ei >= 0 && g_evs[ei].args[1] == 50U && bi > ei);
    }

    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx4);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    close(peer4);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);

    printf("ALL wl_pointer_constraints tests passed!\n");
    return 0;
}
