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
#include "wl_test_harness.h"
#include <assert.h>
#include <math.h>

/* --- Mock JNI callback counters --- */
static int g_cb_vsync_cnt = 0;
static int g_cb_vsync_last_wid = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID mid, va_list ap) {
    (void)e; (void)c;
    if (mid == g_mid_vsync) {
        g_cb_vsync_last_wid = va_arg(ap, int);
        g_cb_vsync_cnt++;
    }
}

#define g_mock_env g_wl_jni_env
#define g_evs g_wl_evs
#define g_nevs g_wl_nevs
#define drain_client_out wl_test_drain_client_out
#define clear_evs wl_test_clear_evs
#define find_last_ev wl_test_find_last_ev
#define count_ev wl_test_count_ev
#define run_pending wl_test_run_pending
#define send_req wl_test_dispatch
#define send_u32_1 wl_test_dispatch_u32_1
#define send_u32_2 wl_test_dispatch_u32_2
#define send_u32_3 wl_test_dispatch_u32_3
#define send_bind wl_test_dispatch_bind
#define stub_simulate_tx_complete wl_test_gpu_simulate_tx_complete

#define g_stub_available g_wl_gpu.available
#define g_live_gws g_wl_gpu.live_gws
#define g_live_gbufs g_wl_gpu.live_gbufs
#define g_cnt_present_rgba g_wl_gpu.cnt_present_rgba
#define g_cnt_cursor_move g_wl_gpu.cnt_cursor_move
#define g_cnt_present_shm g_wl_gpu.cnt_present_shm
#define g_cnt_present_rect g_wl_gpu.cnt_present_rect
#define g_cnt_detach g_wl_gpu.cnt_detach
#define g_cnt_destroy g_wl_gpu.cnt_destroy
#define g_last_move g_wl_gpu.last_move
#define g_last_rgba g_wl_gpu.last_rgba
#define g_last_shm g_wl_gpu.last_shm
#define g_last_rect g_wl_gpu.last_rect
#define g_detach_hook g_wl_gpu.ops.on_pre_detach

static int find_ev(uint32_t obj, uint16_t op) { return wl_test_find_ev(obj, op, 0); }

static void send_attach_commit(int cidx, uint32_t sid, uint32_t bid) {
    wl_test_attach_commit(cidx, sid, bid, 0, 0, 0);
}

static void send_set_cursor(int cidx, uint32_t ptr_id, uint32_t ser, uint32_t sid, int32_t hx, int32_t hy) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, ser); mb_u32(&m, sid); mb_i32(&m, hx); mb_i32(&m, hy);
    send_req(cidx, ptr_id, 0, &m);
}

static void create_shm_buf(int cidx, uint32_t pool_id, uint32_t buf_id,
                           uint32_t w, uint32_t h, uint32_t fmt, uint32_t pixel) {
    wl_test_create_shm_buf(cidx, 4, pool_id, buf_id, w, h, fmt, pixel, 0, 0);
}

static void create_dmabuf_buf(int cidx, uint32_t dmabuf_mgr_id, uint32_t params_id,
                              uint32_t buf_id, uint32_t w, uint32_t h) {
    wl_test_create_dmabuf(cidx, dmabuf_mgr_id, params_id, buf_id, w, h, 0x34325258U, 1, 0);
}

static void reset_server_state(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    g_cb_vsync_cnt = g_cb_vsync_last_wid = 0;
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
 * Suite 2: 9-site zero-CB_VSYNC isolation + Display-0 separation + lazy gpu sync
 * ============================================================================ */
static void test_suite2_zero_cb_vsync_all_9_sites(void) {
    reset_server_state();
    ANativeWindow nw_ext = {1}, nw_ext2 = {2}, nw_d0 = {3};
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
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, w_ext, 7777LL * 1000000LL);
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
    surf_get(&g_clients[0], 20)->committed_frame_cb_n = 0;
    surf_get(&g_clients[0], 31)->committed_frame_cb_n = 0;
    surf_get(&g_clients[0], 60)->committed_frame_cb_n = 0;
    assert(surf_get(&g_clients[0], 40)->committed_frame_cb_n == 1 &&
           surf_get(&g_clients[0], 40)->committed_frame_cbs[0] == 503);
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
    surf_get(&g_clients[0], 40)->committed_frame_cb_n = 0;
    surf_get(&g_clients[0], 42)->committed_frame_cb_n = 0;
    surf_get(&g_clients[0], 31)->committed_frame_cb_n = 0;
    assert(surf_get(&g_clients[0], 44)->committed_frame_cb_n == 1 &&
           surf_get(&g_clients[0], 44)->committed_frame_cbs[0] == 508);
    pthread_mutex_unlock(&g_lock);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, w_ext, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    assert(we->ext_vsync_armed == 1 && g_cb_vsync_cnt == 0);

    /* Site 9: ONLY cursor has committed_frame_cb -> arms external vsync, zero CB_VSYNC */
    pthread_mutex_lock(&g_lock);
    surf_get(&g_clients[0], 44)->committed_frame_cb_n = 0;
    surf_get(&g_clients[0], 60)->committed_frame_cbs[0] = 509;
    surf_get(&g_clients[0], 60)->committed_frame_cb_n = 1;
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
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, w_d0, 2222LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(510, 0) >= 0); /* Display-0 window fired */
    assert(find_ev(509, 0) < 0);  /* External cursor callback NOT stolen by Display-0! */

    /* Now external drain fires cursor callback 509 */
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(we->ext_vsync_next_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(509, 0) >= 0);

    close(fd);
    printf("  [PASS] Suite 2: all 9 CB_VSYNC sites isolated on WIN_FLAG_EXTERNAL_VSYNC\n");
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
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 8888LL * 1000000LL);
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

/* ============================================================================
 * Suite 8: wp_presentation v1 (clock_id, exact ns, flags, seq=0, output recovery,
 *          external display latch vs Aquicast stream flags=0)
 * ============================================================================ */
static void test_suite8_wp_presentation_v1(void) {
    reset_server_state();
    ANativeWindow nw = {88}, nw_ext = {89}, enc_nw = {90};
    int fd = setup_base_client(0, 4); /* binds wl_output on oid 9 */
    assert(g_clients[0].primary_output_id == 9U);
    assert(g_clients[0].pres_fb_inflight == 0);

    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 144.0f);

    /* Bind wp_presentation v1 -> immediate clock_id(CLOCK_MONOTONIC) */
    clear_evs();
    send_bind(0, 2, G_PRESENTATION, "wp_presentation", 1, 61);
    drain_client_out(0, fd);
    int clk_ev = find_ev(61, 0);
    assert(clk_ev >= 0 && g_evs[clk_ev].args[0] == (uint32_t)CLOCK_MONOTONIC);

    /* 0. Bufferless commit on unmapped toplevel BEFORE any buffer attach -> discarded (never bogus presented!) */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 68);
    send_req(0, 20, 6, NULL);
    drain_client_out(0, fd);
    assert(find_ev(68, 2) >= 0 && find_ev(68, 1) < 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* Attach an initial SHM buffer so surface 20 is mapped with c_bw/c_bh > 0 for bufferless commits below */
    create_shm_buf(0, 200, 201, 64, 64, 0, 0xFF112233U);
    send_attach_commit(0, 20, 201);
    run_pending();
    drain_client_out(0, fd);

    /* 1. Exact nanosecond passthrough (including >32-bit sec), 144Hz refresh_ns, seq==0, flags==VSYNC only (NO HW_CLOCK) */
    clear_evs();
    send_u32_1(0, 20, 3, 69);     /* wl_surface.frame(69) */
    send_u32_2(0, 61, 1, 20, 70); /* wp_presentation.feedback(surf=20, cb=70) */
    send_req(0, 20, 6, NULL);     /* commit */
    assert(g_clients[0].pres_fb_inflight == 1);
    send_u32_2(0, 61, 1, 20, 71); /* wp_presentation.feedback(surf=20, cb=71) */
    send_req(0, 20, 6, NULL);     /* supersede commit */
    assert(g_clients[0].pres_fb_inflight == 1);
    drain_client_out(0, fd);
    assert(find_ev(70, 2) >= 0);  /* 70 discarded */

    clear_evs();
    const uint64_t ts_sec = 0x10000002AULL; /* >32-bit sec: hi=1, lo=0x2A */
    const uint32_t ts_nsec = 987654321U;
    const jlong ts_ns = (jlong)(ts_sec * 1000000000ULL + ts_nsec);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, ts_ns);
    drain_client_out(0, fd);
    assert(g_clients[0].pres_fb_inflight == 0);
    int fcb_ev = find_ev(69, 0);
    assert(fcb_ev >= 0 && g_evs[fcb_ev].args[0] == (uint32_t)((uint64_t)ts_ns / 1000000ULL));
    int so_ev = find_ev(71, 0);
    int pr_ev = find_ev(71, 1);
    assert(so_ev >= 0 && g_evs[so_ev].args[0] == 9U);        /* sync_output(wl_output=9) */
    assert(pr_ev >= 0);
    assert(g_evs[pr_ev].args[0] == 1U);                      /* tv_sec_hi */
    assert(g_evs[pr_ev].args[1] == 0x2AU);                   /* tv_sec_lo */
    assert(g_evs[pr_ev].args[2] == ts_nsec);                 /* tv_nsec exact */
    assert(g_evs[pr_ev].args[3] == 6944444U);                /* 144Hz refresh_ns */
    assert(g_evs[pr_ev].args[4] == 0U && g_evs[pr_ev].args[5] == 0U); /* seq == 0 (never fabricated!) */
    assert(g_evs[pr_ev].args[6] == 0x1U);                    /* VSYNC only, NO HW_CLOCK (0x2U)! */

    /* 2. Overflow > MAX_PRES_FBS in pending list drops oldest with discarded & keeps inflight exact */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 72);
    send_u32_2(0, 61, 1, 20, 73);
    send_u32_2(0, 61, 1, 20, 74);
    send_u32_2(0, 61, 1, 20, 75);
    assert(g_clients[0].pres_fb_inflight == 4);
    send_u32_2(0, 61, 1, 20, 76); /* 5th drops 72 */
    assert(g_clients[0].pres_fb_inflight == 4);
    drain_client_out(0, fd);
    assert(find_ev(72, 2) >= 0);
    send_req(0, 20, 6, NULL);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 5000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(73, 1) >= 0 && find_ev(74, 1) >= 0 && find_ev(75, 1) >= 0 && find_ev(76, 1) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* 3. primary_output_id recovery when first wl_output(9) is released while second wl_output(62) stays bound */
    send_bind(0, 2, G_OUTPUT, "wl_output", 4, 62);
    assert(g_clients[0].primary_output_id == 9U); /* first remains cached */
    send_req(0, 9, 0, NULL); /* wl_output(9).release */
    assert(g_clients[0].primary_output_id == 0U);
    send_u32_2(0, 61, 1, 20, 77);
    send_req(0, 20, 6, NULL);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 6000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(g_clients[0].primary_output_id == 62U); /* lazily recovered and cached */
    assert(find_ev(77, 0) >= 0 && g_evs[find_ev(77, 0)].args[0] == 62U);
    assert(find_ev(77, 1) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* Release last wl_output(62) -> sync_output omitted, presented still emitted */
    send_req(0, 62, 0, NULL);
    assert(g_clients[0].primary_output_id == 0U);
    send_u32_2(0, 61, 1, 20, 78);
    send_req(0, 20, 6, NULL);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 7000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(78, 0) < 0 && find_ev(78, 1) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* Rebind wl_output(63) -> cached immediately */
    send_bind(0, 2, G_OUTPUT, "wl_output", 4, 63);
    assert(g_clients[0].primary_output_id == 63U);

    /* 4. External display (WIN_FLAG_EXTERNAL_VSYNC): uses hardware latch timestamp, flags == 0x1U (NO HW_CLOCK), seq == 0 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 120.0f);
    send_u32_2(0, 61, 1, 20, 79);
    send_attach_commit(0, 20, 201);
    run_pending();
    struct wl_win *w = find_win(wid);
    assert(w && w->gpu && w->external_vsync == 1 && w->ext_vsync_armed == 1 && w->stream_active == 0);
    drain_client_out(0, fd);
    clear_evs();
    const uint64_t ext_latch_us = 123456789ULL; /* 123s + 456789000ns */
    stub_simulate_tx_complete(w->gpu, ext_latch_us);
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(ext_latch_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    pr_ev = find_ev(79, 1);
    assert(pr_ev >= 0);
    assert(g_evs[pr_ev].args[0] == 0U && g_evs[pr_ev].args[1] == 123U);
    assert(g_evs[pr_ev].args[2] == 456789000U);
    assert(g_evs[pr_ev].args[3] == 8333333U);  /* 120Hz refresh_ns */
    assert(g_evs[pr_ev].args[4] == 0U && g_evs[pr_ev].args[5] == 0U);
    assert(g_evs[pr_ev].args[6] == 0x1U);      /* VSYNC ONLY, NO HW_CLOCK */
    assert(g_clients[0].pres_fb_inflight == 0);

    /* 5. Aquicast stream (stream_active == 1): flags == 0U (NO VSYNC, NO HW_CLOCK), seq == 0 */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw, 1920, 1080, 60) == JNI_TRUE);
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 1920, 1080 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 1, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    assert(w->stream_active == 1 && w->external_vsync == 1);
    send_u32_2(0, 61, 1, 20, 80);
    send_attach_commit(0, 20, 201);
    run_pending();
    assert(w->ext_vsync_armed == 1);
    drain_client_out(0, fd);
    clear_evs();
    uint64_t stream_fire_us = w->ext_vsync_next_us;
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(stream_fire_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    pr_ev = find_ev(80, 1);
    assert(pr_ev >= 0);
    assert(g_evs[pr_ev].args[3] == 16666667U); /* 60Hz sink refresh_ns */
    assert(g_evs[pr_ev].args[4] == 0U && g_evs[pr_ev].args[5] == 0U);
    assert(g_evs[pr_ev].args[6] == 0U);        /* stream_active -> flags == 0U (neither VSYNC nor HW_CLOCK!) */
    assert(g_clients[0].pres_fb_inflight == 0);

    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    close(fd);
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0 && g_nsub_mbs == 0);
    printf("  [PASS] Suite 8: wp_presentation v1 exact ns, flags, seq=0, output recovery & stream flags=0\n");
}

/* ============================================================================
 * Suite 9: wp_presentation discard coverage, unmapped protection & Mailbox synergy
 * ============================================================================ */
static void test_suite9_wp_presentation_discards_and_mailbox(void) {
    reset_server_state();
    ANativeWindow nw = {91};
    int fd = setup_base_client(0, 4);
    send_bind(0, 2, G_PRESENTATION, "wp_presentation", 1, 61);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    create_shm_buf(0, 200, 201, 64, 64, 0, 0xFF112233U);
    create_dmabuf_buf(0, 15, 210, 211, 64, 64);
    create_dmabuf_buf(0, 15, 212, 213, 64, 64);
    create_dmabuf_buf(0, 15, 214, 215, 64, 64);
    drain_client_out(0, fd);

    /* --- 1. New buffer commit WITHOUT new feedback discards previous c_pres_fb --- */
    /* 1a. Toplevel (SHM & dmabuf) */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 301);
    send_attach_commit(0, 20, 201);
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 20, 201); /* new buffer, NO new feedback -> 301 discarded! */
    drain_client_out(0, fd);
    assert(find_ev(301, 2) >= 0 && find_ev(301, 1) < 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    clear_evs();
    send_u32_2(0, 61, 1, 20, 302);
    send_attach_commit(0, 20, 211); /* dmabuf */
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 20, 213); /* new dmabuf, NO feedback -> 302 discarded! */
    drain_client_out(0, fd);
    assert(find_ev(302, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 1b. Popup (attached) */
    (void)create_popup_on(0, 21, 30, 31, 32, 33, 200, 120);
    clear_evs();
    send_u32_2(0, 61, 1, 31, 303);
    send_attach_commit(0, 31, 201);
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 31, 201); /* new buffer, NO feedback -> 303 discarded! */
    drain_client_out(0, fd);
    assert(find_ev(303, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 1c. Desync subsurface */
    send_u32_1(0, 3, 0, 40);
    send_u32_3(0, 6, 1, 41, 40, 20);
    send_req(0, 41, 5, NULL); /* set_desync */
    send_req(0, 20, 6, NULL); /* parent commit puts 40 in c_stack */
    clear_evs();
    send_u32_2(0, 61, 1, 40, 304);
    send_attach_commit(0, 40, 201);
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 40, 201); /* new buffer, NO feedback -> 304 discarded! */
    drain_client_out(0, fd);
    assert(find_ev(304, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 1d. Sync subsurface: cached_pres_fb discarded on buffer replace without feedback,
     *     and c_pres_fb discarded when parent applies new buffer without feedback */
    send_u32_1(0, 3, 0, 42);
    send_u32_3(0, 6, 1, 43, 42, 20); /* sync=1 */
    send_req(0, 20, 6, NULL);
    clear_evs();
    send_u32_2(0, 61, 1, 42, 305);
    send_attach_commit(0, 42, 201); /* cached_pres_fb = [305] */
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 42, 201); /* new buffer, NO feedback -> 305 discarded! */
    drain_client_out(0, fd);
    assert(find_ev(305, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    clear_evs();
    send_u32_2(0, 61, 1, 42, 306);
    send_attach_commit(0, 42, 201);
    send_req(0, 20, 6, NULL); /* parent applies -> 306 in c_pres_fb */
    assert(g_clients[0].pres_fb_inflight == 1);
    send_attach_commit(0, 42, 201); /* sync commit with NO feedback */
    send_req(0, 20, 6, NULL); /* parent applies -> supersedes 306 with discard! */
    drain_client_out(0, fd);
    assert(find_ev(306, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- 2. attach(NULL) + commit discards feedback & unmapped subsurface never gets presented --- */
    /* 2a. Toplevel attach(NULL) */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 310);
    send_attach_commit(0, 20, 201);
    send_u32_2(0, 61, 1, 20, 311);
    send_attach_commit(0, 20, 0); /* NULL buffer -> both 310 and 311 discarded */
    drain_client_out(0, fd);
    assert(find_ev(310, 2) >= 0 && find_ev(311, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 2b. Popup attach(NULL) discards c_pres_fb and p_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 31, 309);
    send_attach_commit(0, 31, 201);
    send_u32_2(0, 61, 1, 31, 308);
    send_attach_commit(0, 31, 0);
    drain_client_out(0, fd);
    assert(find_ev(309, 2) >= 0 && find_ev(308, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 2c. Desync subsurface attach(NULL) + unmapped protection */
    clear_evs();
    send_u32_2(0, 61, 1, 40, 312);
    send_attach_commit(0, 40, 201);
    send_u32_2(0, 61, 1, 40, 313);
    send_attach_commit(0, 40, 0); /* unmaps 40 -> discards both 312 and 313 */
    drain_client_out(0, fd);
    assert(find_ev(312, 2) >= 0 && find_ev(313, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* Bufferless commit with feedback on unmapped desync subsurface -> immediately discarded */
    clear_evs();
    send_u32_2(0, 61, 1, 40, 314);
    send_req(0, 40, 6, NULL);
    drain_client_out(0, fd);
    assert(find_ev(314, 2) >= 0 && find_ev(314, 1) < 0 && g_clients[0].pres_fb_inflight == 0);

    /* Even if a subsurface with c_pres_fb becomes unmapped before VSync, fire_tree_frames discards (never presents) */
    clear_evs();
    send_u32_2(0, 61, 1, 40, 315);
    send_attach_commit(0, 40, 201);
    pthread_mutex_lock(&g_lock);
    surf_get(&g_clients[0], 40)->sub_mapped = 0;
    pthread_mutex_unlock(&g_lock);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 9000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(315, 2) >= 0 && find_ev(315, 1) < 0 && g_clients[0].pres_fb_inflight == 0);
    send_attach_commit(0, 40, 201); /* remap 40 */

    /* 2c. Sync subsurface attach(NULL) discards cached_pres_fb + p_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 42, 316);
    send_attach_commit(0, 42, 201);
    send_u32_2(0, 61, 1, 42, 317);
    send_attach_commit(0, 42, 0);
    drain_client_out(0, fd);
    assert(find_ev(316, 2) >= 0 && find_ev(317, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 20, 6, NULL); /* flush NULL to unmap 42 */

    /* 2d. Cursor surface commit discards both p_pres_fb and c_pres_fb */
    clear_evs();
    send_u32_1(0, 3, 0, 49);
    send_u32_2(0, 61, 1, 49, 318);
    send_attach_commit(0, 49, 201);
    drain_client_out(0, fd);
    assert(find_ev(318, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 49, 0, NULL);

    /* --- 3. All 5 destroy / dismiss / detach lifecycle paths --- */
    /* 3a. nativeDetachSurface discards committed c_pres_fb/cached_pres_fb/popup c_pres_fb
     *     WHILE PRESERVING uncommitted p_pres_fb! */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 320);
    send_attach_commit(0, 20, 201);     /* root c_pres_fb = [320] */
    send_u32_2(0, 61, 1, 31, 321);
    send_attach_commit(0, 31, 201);     /* popup c_pres_fb = [321] */
    send_u32_2(0, 61, 1, 40, 322);
    send_attach_commit(0, 40, 201);     /* desync sub c_pres_fb = [322] */
    send_u32_2(0, 61, 1, 42, 323);
    send_attach_commit(0, 42, 201);     /* sync sub cached_pres_fb = [323] */
    send_u32_2(0, 61, 1, 20, 324);      /* UNCOMMITTED root p_pres_fb = [324] */
    assert(g_clients[0].pres_fb_inflight == 5);
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(0, fd);
    assert(find_ev(320, 2) >= 0 && find_ev(321, 2) >= 0 && find_ev(322, 2) >= 0 && find_ev(323, 2) >= 0);
    assert(find_ev(324, 2) < 0);        /* uncommitted p_pres_fb PRESERVED across detach! */
    assert(g_clients[0].pres_fb_inflight == 1);

    /* Popup held-buffer feedback while parent detached -> promoted on attach drain, fires on VSync */
    send_u32_2(0, 61, 1, 31, 325);
    send_attach_commit(0, 31, 201);     /* held in p->held_pres_fb */
    assert(g_clients[0].pres_fb_inflight == 2);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending();                      /* drains popup held_buf -> promotes 325 to c_pres_fb */
    send_attach_commit(0, 20, 201);     /* commits preserved 324 into root c_pres_fb */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 10000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(324, 1) >= 0 && find_ev(325, 1) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* 3b. dismiss_popup & destroy_popup emit discarded */
    send_u32_2(0, 33, 1, 7, 1); /* grab popup 33 so nativeDismissPopups dismisses it */
    clear_evs();
    send_u32_2(0, 61, 1, 31, 326);
    send_attach_commit(0, 31, 201);
    send_u32_2(0, 61, 1, 31, 327); /* pending on popup */
    assert(g_clients[0].pres_fb_inflight == 2);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    drain_client_out(0, fd);
    assert(find_ev(326, 2) >= 0 && find_ev(327, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    /* Commit on dismissed popup immediately discards */
    clear_evs();
    send_u32_2(0, 61, 1, 31, 328);
    send_attach_commit(0, 31, 201);
    drain_client_out(0, fd);
    assert(find_ev(328, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 33, 0, NULL); send_req(0, 32, 0, NULL); send_req(0, 31, 0, NULL); send_req(0, 30, 0, NULL);

    /* Second popup destroyed via xdg_popup.destroy */
    (void)create_popup_on(0, 21, 30, 31, 32, 33, 200, 120);
    clear_evs();
    send_u32_2(0, 61, 1, 31, 329);
    send_attach_commit(0, 31, 201);
    send_req(0, 33, 0, NULL); /* destroy_popup */
    drain_client_out(0, fd);
    assert(find_ev(329, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 32, 0, NULL); send_req(0, 31, 0, NULL); send_req(0, 30, 0, NULL);

    /* 3c. sub_detach_and_free (wl_subsurface.destroy) discards p_pres_fb + c_pres_fb + cached_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 40, 330);
    send_attach_commit(0, 40, 201); /* c_pres_fb = [330] */
    send_u32_2(0, 61, 1, 40, 331);  /* p_pres_fb = [331] */
    assert(g_clients[0].pres_fb_inflight == 2);
    send_req(0, 41, 0, NULL);       /* wl_subsurface.destroy(41) -> sub_detach_and_free */
    drain_client_out(0, fd);
    assert(find_ev(330, 2) >= 0 && find_ev(331, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 40, 0, NULL);

    /* 3d. wl_surface.destroy with sync cached_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 42, 332);
    send_attach_commit(0, 42, 201); /* sync cached_pres_fb = [332] */
    send_u32_2(0, 61, 1, 42, 333);  /* p_pres_fb = [333] */
    assert(g_clients[0].pres_fb_inflight == 2);
    send_req(0, 42, 0, NULL);       /* wl_surface.destroy BEFORE wl_subsurface.destroy! */
    drain_client_out(0, fd);
    assert(find_ev(332, 2) >= 0 && find_ev(333, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 43, 0, NULL);

    /* --- 4. Mailbox x wp_presentation synergy: Root Window (w->mb_buf) --- */
    /* 4a. Frame A succeeds -> c_pres_fb=[401]; Frame B hits BUSY -> mb_pres_fb=[402] (NOT c_pres_fb!) */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 401);
    send_attach_commit(0, 20, 211);
    drain_cbs(&g_mock_env);
    assert(g_clients[0].pres_fb_inflight == 1);

    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    int vsync_before_mb = g_cb_vsync_cnt;
    send_u32_2(0, 61, 1, 20, 402);
    send_attach_commit(0, 20, 213); /* enters mailbox */
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == vsync_before_mb); /* NO VSync requested solely for mailbox frame! */
    assert(g_clients[0].pres_fb_inflight == 2);
    struct wl_win *w = find_win(wid);
    assert(w->mb_buf != NULL && w->mb_pres_n == 1 && w->mb_pres_fb[0] == 402U);

    /* Intervening VSync presents 401 (on-screen frame), MUST NOT present 402 (still in mailbox)! */
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 11000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(401, 1) >= 0);
    assert(find_ev(402, 1) < 0 && find_ev(402, 2) < 0);
    assert(g_clients[0].pres_fb_inflight == 1);

    /* Frame C coalesces into mailbox -> 402 IMMEDIATELY discarded & buf 213 released; 403 enters mb_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 403);
    send_attach_commit(0, 20, 215);
    drain_client_out(0, fd);
    assert(find_ev(402, 2) >= 0 && find_ev(213, 0) >= 0);
    assert(find_ev(403, 1) < 0 && find_ev(403, 2) < 0);
    assert(w->mb_pres_n == 1 && w->mb_pres_fb[0] == 403U && g_clients[0].pres_fb_inflight == 1);

    /* Mailbox drain succeeds -> 403 promoted to c_pres_fb + CB_VSYNC requested -> VSync emits presented */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    int vsync_before_drain = g_cb_vsync_cnt;
    run_pending();
    assert(w->mb_buf == NULL && w->mb_pres_n == 0);
    assert(g_cb_vsync_cnt == vsync_before_drain + 1);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 12000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(403, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* Mailbox drain WITHOUT feedback supersedes existing c_pres_fb with discarded */
    send_u32_2(0, 61, 1, 20, 404);
    send_attach_commit(0, 20, 211); /* c_pres_fb = [404] */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_attach_commit(0, 20, 213); /* mailbox frame with NO feedback */
    drain_client_out(0, fd);
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    run_pending(); /* drains 213 -> supersedes 404! */
    drain_client_out(0, fd);
    assert(find_ev(404, 2) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* Mailbox frame on root detached via nativeDetachSurface -> discarded */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 405);
    send_attach_commit(0, 20, 215);
    assert(w->mb_pres_n == 1 && g_clients[0].pres_fb_inflight == 1);
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(0, fd);
    assert(find_ev(405, 2) >= 0 && w->mb_buf == NULL && w->mb_pres_n == 0 && g_clients[0].pres_fb_inflight == 0);

    /* Re-attach for subsurface mailbox synergy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending();

    /* --- 5. Mailbox x wp_presentation synergy: Subsurface (sub->mb_buf) --- */
    send_u32_1(0, 3, 0, 50);
    send_u32_3(0, 6, 1, 51, 50, 20);
    send_req(0, 51, 5, NULL); /* set_desync */
    send_req(0, 20, 6, NULL); /* parent commit puts 50 in c_stack */

    /* Sub frame A succeeds -> c_pres_fb=[501]; Sub frame B BUSY -> sub->mb_pres_fb=[502] */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 50, 501);
    send_attach_commit(0, 50, 211);
    drain_cbs(&g_mock_env);
    assert(g_clients[0].pres_fb_inflight == 1 && g_nsub_mbs == 0);

    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    vsync_before_mb = g_cb_vsync_cnt;
    send_u32_2(0, 61, 1, 50, 502);
    send_attach_commit(0, 50, 213);
    drain_cbs(&g_mock_env);
    assert(g_cb_vsync_cnt == vsync_before_mb); /* NO VSync for subsurface mailbox! */
    assert(g_nsub_mbs == 1 && g_clients[0].pres_fb_inflight == 2);

    /* Intervening VSync presents 501, MUST NOT present 502! */
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 13000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(501, 1) >= 0);
    assert(find_ev(502, 1) < 0 && find_ev(502, 2) < 0);
    assert(g_clients[0].pres_fb_inflight == 1);

    /* Sub frame C coalesces into mailbox -> 502 discarded & buf 213 released; 503 enters sub->mb_pres_fb */
    clear_evs();
    send_u32_2(0, 61, 1, 50, 503);
    send_attach_commit(0, 50, 215);
    drain_client_out(0, fd);
    assert(find_ev(502, 2) >= 0 && find_ev(213, 0) >= 0);
    assert(find_ev(503, 1) < 0 && find_ev(503, 2) < 0);
    assert(g_nsub_mbs == 1 && g_clients[0].pres_fb_inflight == 1);

    /* Sub mailbox drain succeeds -> 503 promoted to c_pres_fb + CB_VSYNC requested -> VSync emits presented */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    vsync_before_drain = g_cb_vsync_cnt;
    run_pending();
    assert(g_nsub_mbs == 0);
    assert(g_cb_vsync_cnt == vsync_before_drain + 1);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 14000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(503, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* Sub mailbox drain WITHOUT feedback supersedes existing sub c_pres_fb with discarded */
    send_u32_2(0, 61, 1, 50, 506);
    send_attach_commit(0, 50, 211); /* sub c_pres_fb = [506] */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_attach_commit(0, 50, 213); /* sub mailbox with NO feedback */
    drain_client_out(0, fd);
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    run_pending(); /* drains 213 -> supersedes 506! */
    drain_client_out(0, fd);
    assert(find_ev(506, 2) >= 0 && g_nsub_mbs == 0 && g_clients[0].pres_fb_inflight == 0);

    /* Sub mailbox frame detached via nativeDetachSurface -> discarded */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 50, 507);
    send_attach_commit(0, 50, 215);
    assert(g_nsub_mbs == 1 && g_clients[0].pres_fb_inflight == 1);
    drain_client_out(0, fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(0, fd);
    assert(find_ev(507, 2) >= 0 && g_nsub_mbs == 0 && g_clients[0].pres_fb_inflight == 0);

    /* Re-attach & verify nativeStreamSetLayout Phase A discards c_pres_fb while preserving uncommitted p_pres_fb */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 508);
    send_attach_commit(0, 20, 211); /* root c_pres_fb = [508] */
    send_u32_2(0, 61, 1, 20, 509); /* uncommitted p_pres_fb = [509] */
    drain_client_out(0, fd);
    clear_evs();
    ANativeWindow enc_nw2 = {92};
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw2, 1920, 1080, 60) == JNI_TRUE);
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 1920, 1080 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 1, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    drain_client_out(0, fd);
    assert(find_ev(508, 2) >= 0 && find_ev(509, 2) < 0 && g_clients[0].pres_fb_inflight == 1);
    /* Close stream sink (detach_stream_win_locked) -> still preserves uncommitted 509, re-attach & commit -> presented */
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending();
    send_attach_commit(0, 20, 211);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 15000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(509, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* 3e. destroy_win discards root mailbox + subsurface mailbox + root c_pres_fb */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 504);
    send_attach_commit(0, 20, 211); /* root mb_pres_fb = [504] */
    send_u32_2(0, 61, 1, 50, 505);
    send_attach_commit(0, 50, 213); /* sub mb_pres_fb = [505] */
    assert(g_nsub_mbs == 1 && g_clients[0].pres_fb_inflight == 2);
    drain_client_out(0, fd);
    clear_evs();
    send_req(0, 22, 0, NULL); /* xdg_toplevel.destroy -> destroy_win */
    drain_client_out(0, fd);
    assert(find_ev(504, 2) >= 0 && find_ev(505, 2) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0 && g_nsub_mbs == 0);

    send_req(0, 51, 0, NULL); send_req(0, 50, 0, NULL);
    send_req(0, 21, 0, NULL); send_req(0, 20, 0, NULL);
    send_req(0, 211, 0, NULL); send_req(0, 213, 0, NULL); send_req(0, 215, 0, NULL);
    send_req(0, 201, 0, NULL); send_req(0, 200, 0, NULL);
    drain_deferred_gpu_work();
    assert(g_nsub_mbs == 0 && g_live_gbufs == 0 && g_clients[0].pres_fb_inflight == 0);

    close(fd);
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0 && g_nsub_mbs == 0);
    printf("  [PASS] Suite 9: wp_presentation discard coverage, unmapped guard & Mailbox synergy\n");
}

/* ============================================================================
 * Suite 10: Red-team audit regressions (direct nw swap + ABA attach_seq,
 *           culled stream, bufferless-vs-mailbox/held ordering, p_stack-only
 *           desync subsurface, unmapped toplevel/popup bufferless guard)
 * ============================================================================ */
static int g_aba_wid = 0;
static ANativeWindow *g_aba_new_nw = NULL;
static int g_aba_ret_rc = 1;
static int g_aba_fired = 0;
static pthread_t g_aba_th;
static int g_aba_spawned = 0;

static void *aba_attach_thread(void *arg) {
    (void)arg;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, g_aba_wid, (jobject)g_aba_new_nw,
        1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    return NULL;
}

static int aba_concurrent_swap_hook(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    wl_test_assert_glock_unlocked("aba_concurrent_swap_hook");
    g_wl_gpu.ops.on_present_rect_try = NULL;
    assert(pthread_create(&g_aba_th, NULL, aba_attach_thread, NULL) == 0);
    g_aba_spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    g_aba_fired++;
    return g_aba_ret_rc;
}

static int aba_seq_bump_hook(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)gw; (void)expected_gen; (void)out_done_fd;
    wl_test_assert_glock_unlocked("aba_seq_bump_hook");
    g_wl_gpu.ops.on_present_rect_try = NULL;
    /* Simulate a completed old_nw -> new_nw ABA swap where w->nw is non-NULL again but attach_seq advanced. */
    pthread_mutex_lock(&g_lock);
    struct wl_win *w = find_win(g_aba_wid);
    assert(w && w->nw != NULL);
    w->attach_seq++;
    pthread_mutex_unlock(&g_lock);
    g_aba_fired++;
    return g_aba_ret_rc;
}

static void test_suite10_wp_presentation_audit_hardening(void) {
    reset_server_state();
    ANativeWindow nw_d0 = {101}, nw_ext = {102}, enc_nw = {103}, nw_alt1 = {104}, nw_alt2 = {105};
    int fd = setup_base_client(0, 4);
    send_bind(0, 2, G_PRESENTATION, "wp_presentation", 1, 61);
    int wid = create_toplevel_win(0, 20, 21, 22, 23);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_d0, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    create_shm_buf(0, 200, 201, 64, 64, 0, 0xFF112233U);
    create_dmabuf_buf(0, 15, 210, 211, 64, 64);
    create_dmabuf_buf(0, 15, 212, 213, 64, 64);
    create_dmabuf_buf(0, 15, 214, 215, 64, 64);

    /* Create mapped popup (31) and committed desync subsurface (40) on root 20 */
    (void)create_popup_on(0, 21, 30, 31, 32, 33, 200, 120);
    send_u32_1(0, 3, 0, 40);
    send_u32_3(0, 6, 1, 41, 40, 20);
    send_req(0, 41, 5, NULL); /* set_desync */
    send_req(0, 20, 6, NULL); /* parent commit puts 40 into c_stack */
    drain_client_out(0, fd);
    struct wl_win *w = find_win(wid);
    assert(w != NULL);

    /* --- Finding 1a: Direct Display-0 (nw_d0) -> External Display (nw_ext) surface swap --- */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 601);
    send_attach_commit(0, 20, 211); /* root c_pres_fb = [601] */
    send_u32_2(0, 61, 1, 31, 602);
    send_attach_commit(0, 31, 201); /* popup c_pres_fb = [602] */
    send_u32_2(0, 61, 1, 40, 603);
    send_attach_commit(0, 40, 201); /* desync sub c_pres_fb = [603] */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 604);
    send_attach_commit(0, 20, 213); /* root w->mb_pres_fb = [604] */
    send_u32_2(0, 61, 1, 20, 605);  /* UNCOMMITTED root p_pres_fb = [605] */
    assert(w->mb_buf != NULL && w->mb_pres_n == 1 && g_clients[0].pres_fb_inflight == 5);
    drain_client_out(0, fd);
    clear_evs();

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_ext, 1920, 1080, 1920, 1080, 120,
        WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    drain_client_out(0, fd);
    assert(find_ev(601, 2) >= 0 && find_ev(602, 2) >= 0 && find_ev(603, 2) >= 0 && find_ev(604, 2) >= 0);
    assert(find_ev(605, 2) < 0); /* uncommitted p_pres_fb preserved across direct swap! */
    assert(w->mb_buf == NULL && w->mb_pres_n == 0 && g_clients[0].pres_fb_inflight == 1);

    /* Commit preserved 605 on external display -> presented on external latch */
    g_wl_gpu.present_try_rc = 1;
    send_attach_commit(0, 20, 211);
    run_pending();
    drain_client_out(0, fd);
    clear_evs();
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(w->ext_vsync_next_us);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    assert(find_ev(605, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- Finding 1b: Direct Aquicast stream (enc_nw) -> Display-0 (nw_d0) surface swap --- */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_mock_env, g_cls, (jobject)&enc_nw, 1920, 1080, 60) == JNI_TRUE);
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 1920, 1080 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 1, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    assert(w->stream_active == 1 && w->nw == &enc_nw);
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 606);
    send_attach_commit(0, 20, 211); /* c_pres_fb = [606] */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 607);
    send_attach_commit(0, 20, 213); /* w->mb_pres_fb = [607] */
    send_u32_2(0, 61, 1, 20, 608);  /* uncommitted p_pres_fb = [608] */
    assert(w->mb_buf != NULL && g_clients[0].pres_fb_inflight == 3);
    drain_client_out(0, fd);
    clear_evs();

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_d0, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    drain_client_out(0, fd);
    assert(w->stream_active == 0 && w->nw == &nw_d0);
    assert(find_ev(606, 2) >= 0 && find_ev(607, 2) >= 0 && find_ev(608, 2) < 0);
    assert(w->mb_buf == NULL && w->mb_pres_n == 0 && g_clients[0].pres_fb_inflight == 1);
    g_wl_gpu.present_try_rc = 1;
    send_attach_commit(0, 20, 211);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 20000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(608, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- Finding 1c: Mid-blit ABA attach_seq guard (concurrent swap + deterministic non-NULL nw ABA for rc==1 & BUSY) --- */
    clear_evs();
    g_aba_wid = wid;
    g_aba_new_nw = &nw_alt1;
    g_aba_ret_rc = 1;
    g_aba_fired = 0;
    g_aba_spawned = 0;
    g_wl_gpu.ops.on_present_rect_try = aba_concurrent_swap_hook;
    send_u32_2(0, 61, 1, 20, 609);
    send_attach_commit(0, 20, 211);
    assert(g_aba_spawned == 1);
    pthread_join(g_aba_th, NULL);
    drain_client_out(0, fd);
    assert(g_aba_fired == 1 && w->nw == &nw_alt1);
    assert(find_ev(609, 2) >= 0 && find_ev(609, 1) < 0 && g_clients[0].pres_fb_inflight == 0);

    clear_evs();
    g_aba_ret_rc = 1;
    g_aba_fired = 0;
    g_wl_gpu.ops.on_present_rect_try = aba_seq_bump_hook;
    send_u32_2(0, 61, 1, 20, 611);
    send_attach_commit(0, 20, 211);
    drain_client_out(0, fd);
    assert(g_aba_fired == 1 && w->nw == &nw_alt1);
    assert(find_ev(611, 2) >= 0 && find_ev(611, 1) < 0 && g_clients[0].pres_fb_inflight == 0);

    clear_evs();
    g_aba_new_nw = &nw_alt2;
    g_aba_ret_rc = WLGPU_PRESENT_BUSY;
    g_aba_fired = 0;
    g_wl_gpu.ops.on_present_rect_try = aba_seq_bump_hook;
    send_u32_2(0, 61, 1, 20, 610);
    send_attach_commit(0, 20, 213);
    drain_client_out(0, fd);
    assert(g_aba_fired == 1 && w->nw == &nw_alt1 && w->mb_buf == NULL);
    assert(find_ev(610, 2) >= 0 && find_ev(610, 1) < 0 && g_clients[0].pres_fb_inflight == 0);
    (void)nw_alt2;

    /* --- Finding 2: Aquicast culled window (tw == 0 && th == 0) --- */
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 1920, 1080 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 2, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    assert(w->stream_active == 1 && w->stream_culled == 0);
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 620);
    send_attach_commit(0, 20, 211); /* visible root c_pres_fb = [620] */
    send_u32_2(0, 61, 1, 31, 621);
    send_attach_commit(0, 31, 201); /* visible popup c_pres_fb = [621] */
    send_u32_2(0, 61, 1, 40, 622);
    send_attach_commit(0, 40, 201); /* visible desync sub c_pres_fb = [622] */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 623);
    send_attach_commit(0, 20, 213); /* visible root mb_pres_fb = [623] */
    send_u32_2(0, 61, 1, 20, 624);  /* uncommitted root p_pres_fb = [624] */
    assert(g_clients[0].pres_fb_inflight == 5);
    drain_client_out(0, fd);
    clear_evs();

    /* Transition visible -> culled (tw==0 && th==0): discards 620..623 immediately, preserves uncommitted 624 */
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 0, 0 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 3, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    drain_client_out(0, fd);
    assert(w->stream_culled == 1 && w->mb_buf == NULL && w->mb_pres_n == 0);
    assert(find_ev(620, 2) >= 0 && find_ev(621, 2) >= 0 && find_ev(622, 2) >= 0 && find_ev(623, 2) >= 0);
    assert(find_ev(624, 2) < 0 && g_clients[0].pres_fb_inflight == 1);

    /* Committing while culled (SHM, dmabuf, bufferless, popup, desync sub) emits discarded & never strands inflight */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_attach_commit(0, 20, 201); /* commits 624 while culled -> discarded */
    send_u32_2(0, 61, 1, 20, 625);
    send_attach_commit(0, 20, 211); /* dmabuf while culled -> discarded */
    send_u32_2(0, 61, 1, 20, 626);
    send_req(0, 20, 6, NULL);       /* bufferless while culled -> discarded */
    send_u32_2(0, 61, 1, 31, 627);
    send_attach_commit(0, 31, 201); /* popup while culled -> discarded */
    send_u32_2(0, 61, 1, 40, 628);
    send_attach_commit(0, 40, 201); /* desync sub while culled -> discarded */
    drain_client_out(0, fd);
    assert(find_ev(624, 2) >= 0 && find_ev(625, 2) >= 0 && find_ev(626, 2) >= 0 &&
           find_ev(627, 2) >= 0 && find_ev(628, 2) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* Unculling later & firing external VSync MUST NOT emit any stale presented! */
    clear_evs();
    {
        struct wl_test_int_array a_w = { .len = 1, .data = { wid } };
        struct wl_test_int_array a_t = { .len = 4, .data = { 0, 0, 1920, 1080 } };
        struct wl_test_int_array a_l = { .len = 2, .data = { 1920, 1080 } };
        struct wl_test_int_array a_s = { .len = 1, .data = { 120 } };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_mock_env, g_cls, 4, (jintArray)&a_w, (jintArray)&a_t,
            (jintArray)&a_l, (jintArray)&a_s) == JNI_TRUE);
    }
    assert(w->stream_culled == 0);
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us() + 50000ULL);
    pthread_mutex_unlock(&g_lock);
    drain_client_out(0, fd);
    for (uint32_t id = 620; id <= 628; id++) assert(find_ev(id, 1) < 0);
    assert(g_clients[0].pres_fb_inflight == 0);

    /* Close stream and re-attach Display-0 for Findings 3, 4, 5 */
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_mock_env, g_cls);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_d0, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending();

    /* --- Finding 3a: Bufferless commit while root w->mb_buf is occupied --- */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 20, 630);
    send_attach_commit(0, 20, 211); /* on-screen c_pres_fb = [630] */
    drain_cbs(&g_mock_env);
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 20, 631);
    send_attach_commit(0, 20, 213); /* enters w->mb_buf, w->mb_pres_fb = [631] */
    drain_cbs(&g_mock_env);
    int vsync_before = g_cb_vsync_cnt;
    drain_client_out(0, fd);
    clear_evs();
    send_u32_2(0, 61, 1, 20, 632);
    send_req(0, 20, 6, NULL); /* bufferless commit -> replaces 631 in mb_pres_fb, keeps 630 in c_pres_fb! */
    drain_cbs(&g_mock_env);
    drain_client_out(0, fd);
    assert(g_cb_vsync_cnt == vsync_before); /* NO extra VSync requested! */
    assert(find_ev(631, 2) >= 0);           /* older mailbox feedback discarded */
    assert(find_ev(630, 2) < 0);            /* on-screen c_pres_fb NOT clobbered! */
    assert(w->mb_pres_n == 1 && w->mb_pres_fb[0] == 632U && g_clients[0].pres_fb_inflight == 2);

    /* Intervening VSync presents 630 (NOT 632!) */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 21000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(630, 1) >= 0 && find_ev(632, 1) < 0 && find_ev(632, 2) < 0);
    assert(g_clients[0].pres_fb_inflight == 1);

    /* Mailbox drain promotes 632 -> next VSync presents 632 */
    g_wl_gpu.present_try_rc = 1;
    run_pending();
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 22000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(632, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- Finding 3b: Bufferless commit while subsurface sub->mb_buf is occupied --- */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 40, 633);
    send_attach_commit(0, 40, 211); /* on-screen sub c_pres_fb = [633] */
    drain_cbs(&g_mock_env);
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 40, 634);
    send_attach_commit(0, 40, 213); /* sub->mb_buf, sub->mb_pres_fb = [634] */
    drain_cbs(&g_mock_env);
    vsync_before = g_cb_vsync_cnt;
    drain_client_out(0, fd);
    clear_evs();
    send_u32_2(0, 61, 1, 40, 635);
    send_req(0, 40, 6, NULL); /* bufferless -> replaces 634 in sub->mb_pres_fb, keeps 633 in c_pres_fb! */
    drain_cbs(&g_mock_env);
    drain_client_out(0, fd);
    assert(g_cb_vsync_cnt == vsync_before);
    assert(find_ev(634, 2) >= 0 && find_ev(633, 2) < 0);
    assert(g_nsub_mbs == 1 && g_clients[0].pres_fb_inflight == 2);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 23000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(633, 1) >= 0 && find_ev(635, 1) < 0 && find_ev(635, 2) < 0);
    assert(g_clients[0].pres_fb_inflight == 1);

    g_wl_gpu.present_try_rc = 1;
    run_pending();
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 24000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(635, 1) >= 0 && g_nsub_mbs == 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- Finding 3c: Bufferless commit while popup p->has_held is occupied --- */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    drain_client_out(0, fd);
    clear_evs();
    send_u32_2(0, 61, 1, 31, 636);
    send_attach_commit(0, 31, 201); /* held in p->held_pres_fb = [636] */
    send_u32_2(0, 61, 1, 31, 637);
    send_req(0, 31, 6, NULL);       /* bufferless -> supersedes 636 in p->held_pres_fb! */
    drain_client_out(0, fd);
    assert(find_ev(636, 2) >= 0 && find_ev(637, 2) < 0 && g_clients[0].pres_fb_inflight == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&nw_d0, 1080, 2400, 1080, 2400, 240, 0) == JNI_TRUE);
    run_pending(); /* drains popup held_buf -> promotes 637 */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 25000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(637, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    /* --- Finding 4: Desync subsurface p_stack-only (before parent commit) discards instead of stranding --- */
    send_u32_1(0, 3, 0, 55);
    send_u32_3(0, 6, 1, 56, 55, 20);
    send_req(0, 56, 5, NULL); /* set_desync, parent 20 NOT yet committed -> p_stack-only! */
    clear_evs();
    g_wl_gpu.present_try_rc = 1;
    send_u32_2(0, 61, 1, 55, 640);
    send_attach_commit(0, 55, 201); /* SHM commit while p_stack-only -> discarded! */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    send_u32_2(0, 61, 1, 55, 641);
    send_attach_commit(0, 55, 211); /* dmabuf BUSY while p_stack-only -> discarded! */
    send_u32_2(0, 61, 1, 55, 642);
    send_req(0, 55, 6, NULL);       /* bufferless while p_stack-only -> discarded! */
    drain_client_out(0, fd);
    assert(find_ev(640, 2) >= 0 && find_ev(641, 2) >= 0 && find_ev(642, 2) >= 0);
    assert(g_clients[0].pres_fb_inflight == 0);
    pthread_mutex_lock(&g_lock);
    assert(surf_get(&g_clients[0], 55)->c_pres_n == 0);
    pthread_mutex_unlock(&g_lock);
    g_wl_gpu.present_try_rc = 1;
    run_pending(); /* drain p_stack-only mailbox buffer */
    assert(g_nsub_mbs == 0 && g_clients[0].pres_fb_inflight == 0);

    /* Once parent commits (55 enters c_stack), feedback presents normally */
    send_req(0, 20, 6, NULL);
    clear_evs();
    send_u32_2(0, 61, 1, 55, 643);
    send_attach_commit(0, 55, 201);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 26000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(643, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 56, 0, NULL); send_req(0, 55, 0, NULL);

    /* --- Finding 5: Bufferless commit on unmapped popup/toplevel (before buffer & after attach(NULL)) --- */
    /* 5a. Fresh popup: initial bufferless configure commit WITH feedback -> discarded! */
    send_u32_1(0, 5, 1, 70); /* create_positioner(70) */
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 160); mb_i32(&m, 80);
        send_req(0, 70, 1, &m);
    }
    {
        struct msg_buf m = {.n = 0}; mb_i32(&m, 10); mb_i32(&m, 10); mb_i32(&m, 20); mb_i32(&m, 20);
        send_req(0, 70, 2, &m);
    }
    send_u32_1(0, 3, 0, 71);
    send_u32_2(0, 5, 2, 72, 71);
    send_u32_3(0, 72, 2, 73, 21, 70);
    clear_evs();
    send_u32_2(0, 61, 1, 71, 650); /* feedback on initial bufferless configure commit! */
    send_req(0, 71, 6, NULL);
    send_u32_2(0, 61, 1, 71, 651); /* second bufferless commit still before any buffer! */
    send_req(0, 71, 6, NULL);
    drain_client_out(0, fd);
    assert(find_ev(650, 2) >= 0 && find_ev(651, 2) >= 0);
    assert(find_ev(650, 1) < 0 && find_ev(651, 1) < 0 && g_clients[0].pres_fb_inflight == 0);

    /* 5b. Popup attach real buffer -> presented; attach(NULL) -> clears c_bw/c_bh -> bufferless discarded! */
    clear_evs();
    send_u32_2(0, 61, 1, 71, 652);
    send_attach_commit(0, 71, 201);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 27000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(652, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    send_attach_commit(0, 71, 0); /* attach(NULL) */
    pthread_mutex_lock(&g_lock);
    assert(surf_get(&g_clients[0], 71)->c_bw == 0 && surf_get(&g_clients[0], 71)->c_bh == 0);
    pthread_mutex_unlock(&g_lock);
    clear_evs();
    send_u32_2(0, 61, 1, 71, 653);
    send_req(0, 71, 6, NULL); /* bufferless after attach(NULL) -> discarded! */
    drain_client_out(0, fd);
    assert(find_ev(653, 2) >= 0 && find_ev(653, 1) < 0 && g_clients[0].pres_fb_inflight == 0);
    send_req(0, 73, 0, NULL); send_req(0, 72, 0, NULL); send_req(0, 71, 0, NULL); send_req(0, 70, 0, NULL);

    /* 5c. Toplevel attach(NULL) -> clears c_bw/c_bh -> bufferless commit discarded! */
    send_attach_commit(0, 20, 0);
    pthread_mutex_lock(&g_lock);
    assert(surf_get(&g_clients[0], 20)->c_bw == 0 && surf_get(&g_clients[0], 20)->c_bh == 0);
    pthread_mutex_unlock(&g_lock);
    clear_evs();
    send_u32_2(0, 61, 1, 20, 654);
    send_req(0, 20, 6, NULL);
    drain_client_out(0, fd);
    assert(find_ev(654, 2) >= 0 && find_ev(654, 1) < 0 && g_clients[0].pres_fb_inflight == 0);

    /* Re-attaching a buffer restores normal presentation */
    clear_evs();
    send_u32_2(0, 61, 1, 20, 655);
    send_attach_commit(0, 20, 201);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, wid, 28000LL * 1000000LL);
    drain_client_out(0, fd);
    assert(find_ev(655, 1) >= 0 && g_clients[0].pres_fb_inflight == 0);

    close(fd);
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0 && g_nsub_mbs == 0);
    printf("  [PASS] Suite 10: wp_presentation audit hardening (direct swap/ABA, culled, mb order, p_stack, unmapped)\n");
}

int main(void) {
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .call_static_void = mock_call_static_void,
    });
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
    g_mid_clip_set = (jmethodID)13;
    g_mid_ime_state = (jmethodID)14;
    g_mid_ime_surr = (jmethodID)15;
    g_mid_ime_cursor = (jmethodID)16;
    g_mid_ptr_lock = (jmethodID)17;

    printf("Running wl_external_display_test...\n");
    test_suite1_output_hot_update();
    test_suite2_zero_cb_vsync_all_9_sites();
    test_suite3_pacing_latch_antispin_idle();
    test_suite4_detach_if_match_and_phase1_race();
    test_suite5_phone_3x_4k_1080p_fit_roundtrip();
    test_suite6_cursor_cross_dpi_hover_and_constraints();
    test_suite7_real_eventfd_wakeup_and_lock_order();
    test_suite8_wp_presentation_v1();
    test_suite9_wp_presentation_discards_and_mailbox();
    test_suite10_wp_presentation_audit_hardening();
    printf("ALL 10 wl_external_display_test SUITES PASSED!\n");
    return 0;
}
