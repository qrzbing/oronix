/*
 * Host unit tests for Aquicast v1 P2-Lite Shared Multi-Window Atlas Sink:
 *   1. Shared sink open/close, replace-on-reopen, invalid args, idempotent close
 *   2. Multi-window 1..4 nativeStreamSetLayout: local detach preserving has_slot,
 *      pre-stream geometry/scale save & restore, configure dedup on tile-only move,
 *      screen-off nativeDetachSurfaceIfMatch immunity, zero CB_VSYNC
 *   3. Tail-frame coalescing timer: burst commits never drop final frame, strict 0 FPS when idle
 *   4. nativeStreamResubmitLast (async non-blocking 1 fresh frame -> idle) &
 *      nativeStreamLookupMeta (exact + <=16us tolerance + miss)
 *   5. Two-phase lock-free wl_subsurface (above & below) + in-window xdg_popup flattening,
 *      popup wl_callback.done firing under stream_active, popup dismiss marks dirty
 *   6. Window destroy safety (force_resubmit clears stale tile), concurrent sink-close race
 *      during in-flight dmabuf present, hot switchback to local ASurfaceControl, zero leaks
 */
#include "wl_test_harness.h"
#include <assert.h>

static int g_cb_vsync_cnt = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID m, va_list ap) {
    (void)e; (void)c; (void)ap;
    if (m == g_mid_vsync) g_cb_vsync_cnt++;
}

static int create_mapped_win(int cidx, uint32_t surf_id, uint32_t xdg_id, uint32_t top_id,
                             uint32_t frac_id, struct wl_win **out_win) {
    wl_test_send_u32_1(cidx, 3, 0, surf_id);          /* wl_compositor.create_surface */
    wl_test_send_u32_2(cidx, 5, 2, xdg_id, surf_id);  /* xdg_wm_base.get_xdg_surface */
    wl_test_send_u32_1(cidx, xdg_id, 1, top_id);      /* xdg_surface.get_toplevel */
    if (frac_id) {
        wl_test_send_u32_2(cidx, 8, 1, frac_id, surf_id); /* wp_fractional_scale_mgr.get */
    }
    wl_test_send_req(cidx, surf_id, 6, NULL);         /* initial commit -> maps window */
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->win_idx >= 0);
    if (out_win) *out_win = &g_wins[s->win_idx];
    return g_wins[s->win_idx].win_id;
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
        &g_wl_jni_env, g_cls, epoch,
        (jintArray)&a_w, (jintArray)&a_t, (jintArray)&a_l, (jintArray)&a_s);
}

struct sink_close_race_ctx {
    pthread_t th;
    int spawned;
};
static struct sink_close_race_ctx g_race;

static void *sink_close_thread(void *arg) {
    (void)arg;
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_wl_jni_env, g_cls);
    return NULL;
}

static int hook_sink_close_race(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    wl_test_assert_glock_unlocked("hook_sink_close_race");
    assert(pthread_create(&g_race.th, NULL, sink_close_thread, NULL) == 0);
    g_race.spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

struct mid_attach_race_ctx {
    struct wl_win *target_win;
    int wid_other;
    int wid_target;
    int expect_ext_vsync;
    int fired;
};
static struct mid_attach_race_ctx g_attach_race;

static void hook_mid_attach_set_layout(struct wlgpu_win *gw) {
    (void)gw;
    wl_test_assert_glock_unlocked("hook_mid_attach_set_layout");
    struct wl_win *tw = g_attach_race.target_win;
    assert(tw != NULL);
    assert(tw->nw == NULL);
    assert(tw->attach_pending == 1);
    assert(tw->external_vsync == g_attach_race.expect_ext_vsync);
    jint w[2] = { g_attach_race.wid_other, g_attach_race.wid_target };
    jint t[8] = { 0, 0, 1248, 688, 1312, 0, 1248, 688 };
    jint l[4] = { 1248, 688, 1248, 688 };
    jint s[2] = { 120, 120 };
    assert(call_set_layout(17, 2, w, t, l, s) == JNI_TRUE);
    /* Mid-attach window MUST NOT have been stolen into Aquicast! */
    assert(tw->stream_active == 0 && tw->nw == NULL && tw->attach_pending == 1);
    g_attach_race.fired++;
}

int main(void) {
    const int64_t MS = 1000000LL;
    wl_test_gpu_enable_mock(1);
    g_wl_gpu.check_nested_op_lock = 1;
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .call_static_void = mock_call_static_void,
    });
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_vsync = (jmethodID)4;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;
    g_disp_w = 1080; g_disp_h = 2400; g_disp_scale120 = 360; g_disp_refresh_mhz = 120000;

    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    wl_test_send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    wl_test_send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx, 2, G_SHM,        "wl_shm", 1, 4);
    wl_test_send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
    wl_test_send_bind(cidx, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
    wl_test_send_bind(cidx, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);
    wl_test_send_bind(cidx, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 8);
    wl_test_send_bind(cidx, 2, G_PRESENTATION, "wp_presentation", 1, 9);

    struct wl_win *win1 = NULL, *win2 = NULL, *win3 = NULL, *win4 = NULL;
    int wid1 = create_mapped_win(cidx, 10, 11, 12, 13, &win1);
    int wid2 = create_mapped_win(cidx, 20, 21, 22, 23, &win2);
    int wid3 = create_mapped_win(cidx, 30, 31, 32, 33, &win3);
    int wid4 = create_mapped_win(cidx, 40, 41, 42, 43, &win4);

    ANativeWindow local_nw1 = { .dummy = 1 };
    ANativeWindow local_nw2 = { .dummy = 2 };
    ANativeWindow enc_nw1 = { .dummy = 10 };
    ANativeWindow enc_nw2 = { .dummy = 11 };

    /* Attach local SurfaceViews on win1 & win2 with 3x phone geometry */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw1, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid2, (jobject)&local_nw2, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();

    /* Create reusable dmabuf & SHM buffers */
    wl_test_create_dmabuf(cidx, 7, 100, 200, 1248, 688, 0x34325258U, 1, 1);
    wl_test_create_shm_buf(cidx, 4, 300, 301, 200, 100, 0, 0x80112233U, 1, 1); /* ARGB8888 */
    wl_test_create_shm_buf(cidx, 4, 302, 303, 120, 80,  0, 0x80445566U, 1, 1); /* ARGB8888 */

    /* --- Suite 1: Sink open/close, invalid args, reopen replaces old sink --- */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, NULL, 1920, 1080, 60) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw1, 0, 1080, 60) == JNI_FALSE);
    /* Layout fails when sink is closed */
    {
        jint w[1] = { wid1 }, t[4] = { 0, 0, 1920, 1080 }, l[2] = { 1920, 1080 }, s[1] = { 120 };
        assert(call_set_layout(1, 1, w, t, l, s) == JNI_FALSE);
    }
    /* Open sink 1, attach win1, then reopen sink 2 -> must cleanly detach win1 first! */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw1, 1920, 1080, 60) == JNI_TRUE);
    assert(g_wl_gpu.cnt_sink_open == 1);
    {
        jint w[1] = { wid1 }, t[4] = { 0, 0, 1920, 1080 }, l[2] = { 1920, 1080 }, s[1] = { 120 };
        assert(call_set_layout(1, 1, w, t, l, s) == JNI_TRUE);
    }
    assert(win1->stream_active == 1 && win1->nw == &enc_nw1);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw2, 2560, 1440, 60) == JNI_TRUE);
    assert(g_wl_gpu.cnt_sink_close == 1 && g_wl_gpu.cnt_sink_open == 2);
    /* win1 was cleanly detached and restored to pre-stream 1080x2400@360 QUIETLY (zero configure flash)! */
    assert(win1->stream_active == 0 && win1->stream_culled == 0 && win1->nw == NULL && win1->external_vsync == 0);
    assert(win1->disp_w == 1080 && win1->disp_h == 2400 && win1->scale120 == 360);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(12, 0, 0) < 0); /* ZERO transient xdg_toplevel.configure on reopen */
    assert(wl_test_find_ev(11, 0, 0) < 0); /* ZERO transient xdg_surface.configure on reopen */
    assert(wl_test_find_ev(13, 0, 0) < 0); /* ZERO transient wp_fractional_scale.preferred_scale */

    /* Reattach local_nw1 + render 1 local frame so win1->gpu->has_slot == 1 before streaming */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw1, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    assert(win1->gpu && win1->gpu->has_slot == 1);

    /* --- Suite 2: Multi-window 1..4 layout, clamping, dedup configure, screen-off guard --- */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    g_cb_vsync_cnt = 0;

    /* 2x2 layout with 4 windows on 2560x1440 (64px gutter), fractional scale + clamping */
    {
        jint w[4] = { wid1, wid2, wid3, wid4 };
        jint t[16] = {
               0,   0, 1248, 688,
            1312,   0, 1248, 688,
               0, 752, 1248, 688,
            1312, 752, 1248, 688,
        };
        /* win1: 832x459 @ 180 (1.5x) -> round(832*1.5)=1248, round(459*1.5)=689 clamped to 688! */
        jint l[8] = { 832, 459, 1248, 688, 624, 344, 1248, 688 };
        jint s[4] = { 180, 120, 240, 120 };
        assert(call_set_layout(10, 4, w, t, l, s) == JNI_TRUE);
    }
    assert(win1->stream_active == 1 && win1->nw == &enc_nw2 && win1->external_vsync == 1);
    assert(win1->refresh_hz == 60.0f && win1->disp_w == 1248 && win1->disp_h == 688 && win1->scale120 == 180);
    assert(win1->gpu->has_slot == 1); /* local detach preserved last_slot! */
    assert(win2->stream_active == 1 && win2->stream_tile_x == 1312 && win2->disp_w == 1248 && win2->scale120 == 120);
    assert(win3->stream_active == 1 && win3->stream_tile_y == 752 && win3->disp_w == 1248 && win3->scale120 == 240);
    assert(win4->stream_active == 1 && win4->stream_tile_x == 1312 && win4->stream_tile_y == 752);

    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(13, 0, 0) >= 0); /* wp_fractional_scale.preferred_scale sent for win1 */
    assert(wl_test_find_ev(12, 0, 0) >= 0); /* xdg_toplevel.configure sent for win1 */
    assert(g_cb_vsync_cnt == 0);

    /* Screen-off WaylandActivity.surfaceDestroyed(local_nw1) MUST NOT detach streamed win1 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw1) == JNI_FALSE);
    assert(win1->stream_active == 1 && win1->nw == &enc_nw2);

    /* Shrink layout to 2 windows (win1 moved tile, SAME size/scale -> NO configure; win3/win4 detached!) */
    wl_test_clear_evs();
    {
        jint w[2] = { wid1, wid2 };
        jint t[8] = {
            1312, 0, 1248, 688, /* win1 moved from x=0 to x=1312, same size/scale */
               0, 0, 1248, 688, /* win2 moved from x=1312 to x=0, same size/scale */
        };
        jint l[4] = { 832, 459, 1248, 688 };
        jint s[2] = { 180, 120 };
        assert(call_set_layout(11, 2, w, t, l, s) == JNI_TRUE);
    }
    wl_test_drain_client_out(cidx, peer);
    assert(win1->stream_tile_x == 1312 && win2->stream_tile_x == 0);
    assert(wl_test_find_ev(12, 0, 0) < 0); /* Staying window tile-only move MUST NOT spam configure! */
    assert(wl_test_find_ev(22, 0, 0) < 0);
    assert(win3->stream_active == 0 && win3->nw == NULL && win3->external_vsync == 0);
    assert(win4->stream_active == 0 && win4->nw == NULL && win4->external_vsync == 0);
    assert(win3->scale120 == 360); /* restored to pre-stream default scale */

    /* --- Suite 3: Tail-frame coalescing timer (zero dropped tail frame, strict 0 FPS idle) --- */
    /* Layout epoch 11 set force_resubmit=1 and win1 ALREADY has_slot=1 from pre-stream local frame! */
    int64_t t_now = 1000 * MS;
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == 0);
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 1);
    assert(g_wl_gpu.last_composite_epoch == 11);
    /* Immediately after composite, idle -> poll_timeout == -1 (STRICT 0 FPS!) */
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 1 * MS) == -1);
    assert(wl_stream_maybe_composite_at(t_now + 50 * MS) == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 1);

    /* Burst of 3 rapid commits within one 16.67ms frame window (t+2ms, t+5ms, t+8ms) */
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    assert(wl_stream_maybe_composite_at(t_now + 2 * MS) == 0); /* paced, NOT dropped! */
    wl_test_attach_commit(cidx, 20, 200, 0, 0, 1);
    assert(wl_stream_maybe_composite_at(t_now + 5 * MS) == 0);
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    assert(wl_stream_maybe_composite_at(t_now + 8 * MS) == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 1);
    /* Timer must be armed for remaining ~9ms so tail frame is NEVER dropped */
    int rem_ms = wlgpu_stream_sink_poll_timeout_ms(t_now + 8 * MS);
    assert(rem_ms == 9);
    /* Wake at exact pacing tick t + 17ms with NO new commit -> tail frame composites! */
    assert(wl_stream_maybe_composite_at(t_now + 17 * MS) == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 2);
    /* Immediately returns to strict 0 FPS idle */
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 18 * MS) == -1);
    assert(wl_stream_maybe_composite_at(t_now + 100 * MS) == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 2);

    /* --- Suite 4: nativeStreamResubmitLast + nativeStreamLookupMeta --- */
    t_now = 1200 * MS;
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == -1);
    int comp_before = g_wl_gpu.cnt_sink_composite;
    Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLast(&g_wl_jni_env, g_cls);
    /* Must NOT run EGL synchronously on caller thread! */
    assert(g_wl_gpu.cnt_sink_composite == comp_before);
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == 0);
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 3);
    assert(g_wl_gpu.last_composite_forced == 1);
    /* Returns immediately to strict 0 FPS */
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 1 * MS) == -1);

    /* Lookup metadata ring: exact, +12us, -16us hit; +17us miss */
    int64_t last_pts = g_wl_gpu.sink_last_pts_us;
    struct wl_test_long_array out_meta = { .len = 2 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
        &g_wl_jni_env, g_cls, (jlong)last_pts, (jlongArray)&out_meta) == JNI_TRUE);
    assert(out_meta.data[0] == 11 && out_meta.data[1] == t_now / 1000LL);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
        &g_wl_jni_env, g_cls, (jlong)(last_pts + 12LL), (jlongArray)&out_meta) == JNI_TRUE);
    assert(out_meta.data[0] == 11);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
        &g_wl_jni_env, g_cls, (jlong)(last_pts - 16LL), (jlongArray)&out_meta) == JNI_TRUE);
    assert(out_meta.data[0] == 11);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
        &g_wl_jni_env, g_cls, (jlong)(last_pts + 17LL), (jlongArray)&out_meta) == JNI_FALSE);

    /* --- Suite 5: Two-phase wl_subsurface (below + above) & xdg_popup flattening + frame cb --- */
    /* Put win1 at tile (0, 0, 1248, 688) @ 1x and win2 at (1312, 0, 1248, 688) @ 1x for crisp coord checks */
    {
        jint w[2] = { wid1, wid2 };
        jint t[8] = { 0, 0, 1248, 688, 1312, 0, 1248, 688 };
        jint l[4] = { 1248, 688, 1248, 688 };
        jint s[2] = { 120, 120 };
        assert(call_set_layout(12, 2, w, t, l, s) == JNI_TRUE);
    }
    /* Create sub_below (surf 50, sub 51) placed BELOW win1 root, and sub_above (surf 52, sub 53) ABOVE */
    wl_test_send_u32_1(cidx, 3, 0, 50);
    wl_test_send_u32_3(cidx, 6, 1, 51, 50, 10); /* get_subsurface(51, 50, parent=10) */
    wl_test_send_u32_1(cidx, 51, 3, 10);        /* place_below(10) */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 10); mb_i32(&pm, 20);
        wl_test_send_req(cidx, 51, 1, &pm);     /* set_position(10, 20) */
    }
    wl_test_send_u32_1(cidx, 3, 0, 52);
    wl_test_send_u32_3(cidx, 6, 1, 53, 52, 10); /* get_subsurface(53, 52, parent=10) */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 30); mb_i32(&pm, 40);
        wl_test_send_req(cidx, 53, 1, &pm);     /* set_position(30, 40) */
    }
    int shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 50, 301, 0, 0, 1); /* cached on synced sub_below */
    wl_test_attach_commit(cidx, 52, 303, 0, 0, 1); /* cached on synced sub_above */
    wl_test_send_req(cidx, 10, 6, NULL);           /* parent commit flushes both subsurfaces! */
    assert(g_wl_gpu.cnt_present_shm == shm_before + 2); /* Subsurfaces MUST upload, NOT be skipped! */

    /* Create mapped in-window xdg_popup (surf 60, xdg 61, pos 62, popup 63) on win1 with frame callback 600 */
    wl_test_send_u32_1(cidx, 3, 0, 60);
    wl_test_send_u32_2(cidx, 5, 2, 61, 60);
    wl_test_send_u32_1(cidx, 5, 1, 62);
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 200); mb_i32(&pm, 100);
        wl_test_send_req(cidx, 62, 1, &pm); /* set_size(200, 100) */
    }
    {
        struct msg_buf am = {.n = 0}; mb_i32(&am, 100); mb_i32(&am, 50); mb_i32(&am, 1); mb_i32(&am, 1);
        wl_test_send_req(cidx, 62, 2, &am); /* set_anchor_rect(100, 50, 1, 1) */
    }
    wl_test_send_u32_1(cidx, 62, 3, 5); /* anchor=TOP_LEFT */
    wl_test_send_u32_1(cidx, 62, 4, 8); /* gravity=BOTTOM_RIGHT -> placed at (100, 50) */
    wl_test_send_u32_3(cidx, 61, 2, 63, 11, 62); /* get_popup(63, parent=11, pos=62) */
    wl_test_send_req(cidx, 60, 6, NULL); /* initial commit maps popup */

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_send_u32_1(cidx, 60, 3, 600); /* popup wl_surface.frame(600) */
    wl_test_attach_commit(cidx, 60, 301, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1); /* Popup MUST upload under stream_active! */
    assert(win1->ext_vsync_armed == 1);
    assert(g_cb_vsync_cnt == 0);

    /* Composite at t = 1300ms and inspect exact flattened Z-order & geometry! */
    t_now = 1300 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    struct wl_surf *s_below = surf_get(&g_clients[cidx], 50);
    struct wl_surf *s_above = surf_get(&g_clients[cidx], 52);
    struct wl_surf *s_pop = surf_get(&g_clients[cidx], 60);
    struct wl_popup *pop = &g_popups[s_pop->popup_idx];
    assert(s_below && s_below->sub_layer && s_above && s_above->sub_layer && pop && pop->gpu);

    /* Expected 5 layers: [sub_below, win1_root, sub_above, win1_popup, win2_root] */
    assert(g_wl_gpu.last_composite_nlayers == 5);
    assert(g_wl_gpu.last_composite_layers[0].gw == s_below->sub_layer);
    assert(g_wl_gpu.last_composite_layers[0].dst_x == 10 && g_wl_gpu.last_composite_layers[0].dst_y == 20);
    assert(g_wl_gpu.last_composite_layers[0].opaque == 0);

    assert(g_wl_gpu.last_composite_layers[1].gw == win1->gpu);
    assert(g_wl_gpu.last_composite_layers[1].dst_x == 0 && g_wl_gpu.last_composite_layers[1].dst_y == 0);
    assert(g_wl_gpu.last_composite_layers[1].opaque == 0); /* sub_below is beneath root -> preserve root alpha! */

    assert(g_wl_gpu.last_composite_layers[2].gw == s_above->sub_layer);
    assert(g_wl_gpu.last_composite_layers[2].dst_x == 30 && g_wl_gpu.last_composite_layers[2].dst_y == 40);
    assert(g_wl_gpu.last_composite_layers[2].opaque == 0);

    assert(g_wl_gpu.last_composite_layers[3].gw == pop->gpu);
    assert(g_wl_gpu.last_composite_layers[3].dst_x == 100 && g_wl_gpu.last_composite_layers[3].dst_y == 50);
    assert(g_wl_gpu.last_composite_layers[3].tile_w == 1248 && g_wl_gpu.last_composite_layers[3].tile_h == 688);
    assert(g_wl_gpu.last_composite_layers[3].opaque == 0);

    assert(g_wl_gpu.last_composite_layers[4].gw == win2->gpu);
    assert(g_wl_gpu.last_composite_layers[4].tile_x == 1312 && g_wl_gpu.last_composite_layers[4].dst_x == 1312);
    assert(g_wl_gpu.last_composite_layers[4].opaque == 1); /* bottom-most root with nothing below -> opaque! */

    /* Popup wl_callback.done (600) MUST fire under stream_active (fixes Firefox/GTK4 menu freeze!) */
    wl_test_clear_evs();
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us() + 20000ULL);
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(600, 0, 0) >= 0);

    /* Destroying popup marks sink dirty and removes popup layer from next composite */
    wl_test_send_req(cidx, 63, 0, NULL); /* xdg_popup.destroy */
    t_now = 1400 * MS;
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == 0);
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(g_wl_gpu.last_composite_nlayers == 4);

    /* --- Suite 6: Window destroy safety, concurrent sink close race, hot switchback, zero leaks --- */
    /* Destroy streamed win2 -> force_resubmit=1 immediately, stale tile disappears! */
    wl_test_send_req(cidx, 22, 0, NULL); /* xdg_toplevel.destroy(win2) */
    t_now = 1500 * MS;
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == 0);
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(g_wl_gpu.last_composite_nlayers == 3); /* only win1 + its 2 subsurfaces remain */
    drain_deferred_gpu_work();

    /* Concurrent nativeStreamSinkClose race during in-flight dmabuf present on win1 */
    memset(&g_race, 0, sizeof(g_race));
    g_wl_gpu.ops.on_present_rect_try = hook_sink_close_race;
    int sclose_before = g_wl_gpu.cnt_sink_close;
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    g_wl_gpu.ops.on_present_rect_try = NULL;
    assert(g_race.spawned == 1);
    pthread_join(g_race.th, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_gpu.cnt_sink_close == sclose_before + 1);
    assert(win1->stream_active == 0 && win1->stream_culled == 0 && win1->nw == NULL && win1->external_vsync == 0);
    /* Pre-stream geometry/scale restored with configure notification & has_slot preserved! */
    assert(win1->disp_w == 1080 && win1->disp_h == 2400 && win1->scale120 == 360);
    assert(win1->gpu && win1->gpu->has_slot == 1 && win1->gpu->stream_culled == 0);
    assert(wl_test_find_ev(12, 0, 0) >= 0); /* nativeStreamSinkClose notifies restore configure */
    assert(wl_test_find_ev(13, 0, 0) >= 0); /* nativeStreamSinkClose notifies restore frac scale */
    assert(wl_test_find_ev(200, 0, 0) >= 0); /* Buffer released cleanly after abort */
    /* Closed sink returns 0 submitted & JNI_FALSE on LookupMeta */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
        &g_wl_jni_env, g_cls, (jlong)last_pts, (jlongArray)&out_meta) == JNI_FALSE);

    /* Idempotent close + hot switchback to local ASurfaceControl */
    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_wl_jni_env, g_cls);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw1, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    assert(win1->nw == &local_nw1 && win1->stream_active == 0 && win1->external_vsync == 0);

    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_gpu.last_rect.nw == &local_nw1);
    assert(wl_test_find_ev(200, 0, 0) >= 0);

    /* --- Suite 7: External projection (WIN_FLAG_EXTERNAL_VSYNC) non-preemption guard --- */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw1, 2560, 1440, 60) == JNI_TRUE);
    ANativeWindow ext_nw = { .dummy = 99 };
    struct wl_win *win_ext = NULL;
    int wid_ext = create_mapped_win(cidx, 70, 71, 72, 73, &win_ext);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&ext_nw,
        1920, 1080, 1920, 1080, 120, WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_attach_commit(cidx, 70, 200, 0, 0, 1);
    assert(win_ext->nw == &ext_nw && win_ext->external_vsync == 1 && win_ext->stream_active == 0);

    /* Layout containing both normal phone win1 and active WaylandPresentation win_ext:
     * win1 is taken into stream, win_ext MUST NOT be preempted (visible OR culled)! */
    {
        jint w[2] = { wid1, wid_ext };
        jint t[8] = { 0, 0, 1248, 688, 1312, 0, 1248, 688 };
        jint l[4] = { 1248, 688, 1248, 688 };
        jint s[2] = { 120, 120 };
        assert(call_set_layout(15, 2, w, t, l, s) == JNI_TRUE);
    }
    assert(win1->stream_active == 1 && win1->nw == &enc_nw1 && win1->stream_culled == 0);
    assert(win_ext->nw == &ext_nw && win_ext->external_vsync == 1 &&
           win_ext->stream_active == 0 && win_ext->stream_culled == 0 &&
           win_ext->disp_w == 1920 && win_ext->disp_h == 1080);
    {
        jint w[2] = { wid1, wid_ext };
        jint t[8] = { 0, 0, 1248, 688, 0, 0, 0, 0 };
        jint l[4] = { 1248, 688, 1248, 688 };
        jint s[2] = { 120, 120 };
        assert(call_set_layout(16, 2, w, t, l, s) == JNI_TRUE);
    }
    assert(win_ext->nw == &ext_nw && win_ext->external_vsync == 1 &&
           win_ext->stream_active == 0 && win_ext->stream_culled == 0);
    t_now = 1800 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    for (int i = 0; i < g_wl_gpu.last_composite_nlayers; i++) {
        assert(g_wl_gpu.last_composite_layers[i].gw != win_ext->gpu);
    }
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&ext_nw) == JNI_TRUE);
    assert(win_ext->nw == NULL && win_ext->external_vsync == 0);

    /* Mid-attach race guard: attach_pending > 0 & preserved external_vsync block nativeStreamSetLayout
     * during Phase 1 unlock gap (both local->external handoff AND local->local re-attach)! */
    ANativeWindow ext_nw2 = { .dummy = 100 };
    ANativeWindow local_ext_prev = { .dummy = 101 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&local_ext_prev,
        1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_attach_commit(cidx, 70, 200, 0, 0, 1);
    assert(win_ext->nw == &local_ext_prev && win_ext->gpu != NULL && win_ext->attach_pending == 0);

    /* Case A: local -> external handoff while nativeStreamSetLayout races inside Phase 1 unlock gap */
    memset(&g_attach_race, 0, sizeof(g_attach_race));
    g_attach_race.target_win = win_ext;
    g_attach_race.wid_other = wid1;
    g_attach_race.wid_target = wid_ext;
    g_attach_race.expect_ext_vsync = 1;
    g_wl_gpu.ops.on_pre_detach = hook_mid_attach_set_layout;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&ext_nw2,
        1920, 1080, 1920, 1080, 120, WIN_FLAG_EXTERNAL_VSYNC) == JNI_TRUE);
    g_wl_gpu.ops.on_pre_detach = NULL;
    assert(g_attach_race.fired == 1);
    assert(win_ext->attach_pending == 0 && win_ext->stream_active == 0 &&
           win_ext->nw == &ext_nw2 && win_ext->external_vsync == 1 &&
           win_ext->disp_w == 1920 && win_ext->disp_h == 1080);

    /* Case B: local -> local re-attach (external_vsync==0) still blocked solely by attach_pending > 0 */
    ANativeWindow local_ext_reattach = { .dummy = 102 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&ext_nw2) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&local_ext_prev,
        1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    wl_test_attach_commit(cidx, 70, 200, 0, 0, 1);
    memset(&g_attach_race, 0, sizeof(g_attach_race));
    g_attach_race.target_win = win_ext;
    g_attach_race.wid_other = wid1;
    g_attach_race.wid_target = wid_ext;
    g_attach_race.expect_ext_vsync = 0;
    g_wl_gpu.ops.on_pre_detach = hook_mid_attach_set_layout;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&local_ext_reattach,
        1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    g_wl_gpu.ops.on_pre_detach = NULL;
    assert(g_attach_race.fired == 1);
    assert(win_ext->attach_pending == 0 && win_ext->stream_active == 0 &&
           win_ext->nw == &local_ext_reattach && win_ext->external_vsync == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_wl_jni_env, g_cls, wid_ext, (jobject)&local_ext_reattach) == JNI_TRUE);
    assert(win_ext->nw == NULL && win_ext->attach_pending == 0);

    /* --- Suite 8: >4 windows validation + Mode 3 stream_culled occlusion residency --- */
    ANativeWindow local_nw3 = { .dummy = 3 };
    struct wl_win *win5 = NULL, *win6 = NULL, *win7 = NULL;
    int wid5 = create_mapped_win(cidx, 80, 81, 82, 83, &win5); /* brand-new unconfigured */
    int wid6 = create_mapped_win(cidx, 90, 91, 92, 93, &win6); /* brand-new unconfigured */
    int wid7 = create_mapped_win(cidx, 110, 111, 112, 113, &win7);
    assert(win5->configured == 0 && win6->configured == 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid3, (jobject)&local_nw2, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid4, (jobject)&local_nw2, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid7, (jobject)&local_nw3, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();

    /* Reject >4 visible tiles */
    {
        jint w[5] = { wid1, wid3, wid4, wid5, wid6 };
        jint t[20] = {
            0, 0, 1248, 688,   1312, 0, 1248, 688,
            0, 752, 1248, 688, 1312, 752, 1248, 688,
            0, 0, 1248, 688
        };
        jint l[10] = { 1248, 688, 1248, 688, 1248, 688, 1248, 688, 1248, 688 };
        jint s[5] = { 120, 120, 120, 120, 120 };
        assert(call_set_layout(19, 5, w, t, l, s) == JNI_FALSE);
    }
    /* Reject invalid half-zero / negative tile rects & invalid logical sizes & n > MAX_WINS */
    {
        jint w[1] = { wid1 }, l[2] = { 1248, 688 }, s[1] = { 120 };
        jint t_hz1[4] = { 0, 0, 0, 688 };
        jint t_hz2[4] = { 0, 0, 1248, 0 };
        jint t_neg1[4] = { 0, 0, -1, 688 };
        jint t_neg2[4] = { 0, 0, 1248, -1 };
        jint t_ok[4] = { 0, 0, 0, 0 };
        jint l_bad[2] = { 0, 688 };
        assert(call_set_layout(19, 1, w, t_hz1, l, s) == JNI_FALSE);
        assert(call_set_layout(19, 1, w, t_hz2, l, s) == JNI_FALSE);
        assert(call_set_layout(19, 1, w, t_neg1, l, s) == JNI_FALSE);
        assert(call_set_layout(19, 1, w, t_neg2, l, s) == JNI_FALSE);
        assert(call_set_layout(19, 1, w, t_ok, l_bad, s) == JNI_FALSE);
        struct wl_test_int_array too_many = { .len = MAX_WINS + 1 };
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
            &g_wl_jni_env, g_cls, 19,
            (jintArray)&too_many, (jintArray)&too_many, (jintArray)&too_many, (jintArray)&too_many) == JNI_FALSE);
    }

    /* Accept 6 windows: 2 visible (win1, win3) + 4 culled (win4, win5, win6, win7) */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    {
        jint w[6] = { wid1, wid3, wid4, wid5, wid6, wid7 };
        jint t[24] = {
               0, 0, 1248, 688, /* win1 visible */
            1312, 0, 1248, 688, /* win3 visible */
               0, 0,    0,   0, /* win4 culled (already configured 1080x2400@360) */
               0, 0,    0,   0, /* win5 culled (brand-new unconfigured -> 1 configure) */
               0, 0,    0,   0, /* win6 culled (brand-new unconfigured -> 800x600@1.5x = 1200x900) */
               0, 0,    0,   0, /* win7 culled (already configured 1080x2400@360) */
        };
        jint l[12] = { 1248, 688, 1248, 688, 1248, 688, 1248, 688, 800, 600, 1248, 688 };
        jint s[6] = { 120, 120, 120, 120, 180, 120 };
        assert(call_set_layout(20, 6, w, t, l, s) == JNI_TRUE);
    }
    wl_test_drain_client_out(cidx, peer);
    assert(win1->stream_active == 1 && win1->stream_culled == 0 && win1->gpu->stream_culled == 0);
    assert(win3->stream_active == 1 && win3->stream_culled == 0 && win3->gpu->stream_culled == 0);
    assert(win4->stream_active == 1 && win4->stream_culled == 1 && win4->gpu->stream_culled == 1);
    assert(win5->stream_active == 1 && win5->stream_culled == 1 && win5->gpu->stream_culled == 1);
    assert(win6->stream_active == 1 && win6->stream_culled == 1 && win6->gpu->stream_culled == 1);
    assert(win7->stream_active == 1 && win7->stream_culled == 1 && win7->gpu->stream_culled == 1);
    assert(win4->stream_tile_w == 0 && win4->stream_tile_h == 0 && win4->ext_vsync_armed == 0);
    assert(win5->stream_tile_w == 0 && win5->stream_tile_h == 0 && win5->ext_vsync_armed == 0);
    /* Brand-new offscreen windows got exactly ONE initial configure (no tile clamp!) */
    assert(win5->configured == 1 && win5->disp_w == 1248 && win5->disp_h == 688 && win5->scale120 == 120);
    assert(wl_test_count_ev(82, 0) == 1);
    assert(win6->configured == 1 && win6->disp_w == 1200 && win6->disp_h == 900 && win6->scale120 == 180);
    assert(wl_test_count_ev(92, 0) == 1);
    /* Already-configured offscreen windows got ZERO configure & kept prior geometry */
    assert(wl_test_count_ev(42, 0) == 0 && win4->disp_w == 1080 && win4->disp_h == 2400 && win4->scale120 == 360);
    assert(wl_test_count_ev(112, 0) == 0 && win7->disp_w == 1080 && win7->disp_h == 2400 && win7->scale120 == 360);

    /* Commit visible win3 and composite layout epoch 20 -> returns to strict 0 FPS idle */
    wl_test_attach_commit(cidx, 30, 200, 0, 0, 1);
    t_now = 2000 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    for (int i = 0; i < g_wl_gpu.last_composite_nlayers; i++) {
        struct wlgpu_win *lgw = g_wl_gpu.last_composite_layers[i].gw;
        assert(lgw != win4->gpu && lgw != win5->gpu && lgw != win6->gpu && lgw != win7->gpu);
    }
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 1 * MS) == -1);

    /* Culled window commits (dmabuf, SHM, and subsurface) stage last_slot with ZERO dirty & paused frame_cb! */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    jlong sub_before = Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls);
    wl_test_send_u32_1(cidx, 80, 3, 700); /* win5 wl_surface.frame(700) */
    wl_test_send_u32_2(cidx, 9, 1, 80, 751); /* feedback on culled win5 -> must discard immediately! */
    wl_test_attach_commit(cidx, 80, 200, 0, 0, 1); /* dmabuf on culled win5 */
    assert(win5->gpu->has_slot == 1);
    assert(win5->ext_vsync_armed == 0 && win5->gpu->ext_wake == 0);
    assert(g_wl_gpu.sink_dirty == 0);
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 50 * MS) == -1);
    assert(wl_stream_maybe_composite_at(t_now + 50 * MS) == 0);

    wl_test_send_u32_1(cidx, 90, 3, 701); /* win6 wl_surface.frame(701) */
    wl_test_send_u32_2(cidx, 9, 1, 90, 752); /* feedback on culled win6 -> must discard immediately! */
    wl_test_attach_commit(cidx, 90, 301, 0, 0, 1); /* SHM on culled win6 */
    assert(win6->gpu->has_slot == 1);
    assert(win6->ext_vsync_armed == 0 && win6->gpu->ext_wake == 0);
    assert(g_wl_gpu.sink_dirty == 0);
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 60 * MS) == -1);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(751, 2, 0) >= 0 && wl_test_find_ev(752, 2, 0) >= 0);
    assert(g_clients[cidx].pres_fb_inflight == 0);

    /* Subsurface commit + restack on culled win5 MUST also avoid marking sink dirty */
    wl_test_send_u32_1(cidx, 3, 0, 120);
    wl_test_send_u32_3(cidx, 6, 1, 121, 120, 80); /* get_subsurface(121, 120, parent=80) */
    wl_test_attach_commit(cidx, 120, 301, 0, 0, 1);
    wl_test_send_req(cidx, 80, 6, NULL); /* parent commit flushes synced subsurface */
    struct wl_surf *s_sub5 = surf_get(&g_clients[cidx], 120);
    assert(s_sub5 && s_sub5->sub_layer && s_sub5->sub_layer->has_slot == 1 && s_sub5->sub_layer->stream_culled == 1);
    assert(g_wl_gpu.sink_dirty == 0);
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now + 70 * MS) == -1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == sub_before);

    /* Advancing external vsync while culled MUST NOT fire paused frame_cb 700 or 701 */
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us() + 100000ULL);
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(700, 0, 0) < 0);
    assert(wl_test_find_ev(701, 0, 0) < 0);

    /* Scroll win1 (visible -> culled) and win5 (culled -> visible) with SAME logical size 1248x688@120:
     * ZERO xdg_toplevel.configure emitted, win1's active feedback 750 discarded, win5 pending frame_cb wakes & staged last_slot composites! */
    wl_test_send_u32_2(cidx, 9, 1, 10, 750); /* active feedback on visible win1 right before culling */
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    assert(g_clients[cidx].pres_fb_inflight == 1);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    {
        jint w[6] = { wid1, wid3, wid4, wid5, wid6, wid7 };
        jint t[24] = {
               0, 0,    0,   0, /* win1 scrolled offscreen (culled) */
            1312, 0, 1248, 688, /* win3 stays visible */
               0, 0,    0,   0, /* win4 stays culled */
               0, 0, 1248, 688, /* win5 scrolled onscreen (visible, same 1248x688@120) */
               0, 0,    0,   0, /* win6 stays culled */
               0, 0,    0,   0, /* win7 stays culled */
        };
        jint l[12] = { 1248, 688, 1248, 688, 1248, 688, 1248, 688, 800, 600, 1248, 688 };
        jint s[6] = { 120, 120, 120, 120, 180, 120 };
        assert(call_set_layout(21, 6, w, t, l, s) == JNI_TRUE);
    }
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(750, 2, 0) >= 0 && g_clients[cidx].pres_fb_inflight == 0); /* win1 culled -> 750 discarded! */
    assert(wl_test_count_ev(12, 0) == 0);  /* win1 visible -> culled: ZERO configure! */
    assert(wl_test_count_ev(82, 0) == 0);  /* win5 culled -> visible (same size): ZERO configure! */
    assert(wl_test_count_ev(32, 0) == 0);
    assert(wl_test_count_ev(42, 0) == 0);
    assert(wl_test_count_ev(92, 0) == 0);
    assert(wl_test_count_ev(112, 0) == 0);
    assert(win1->stream_culled == 1 && win1->gpu->stream_culled == 1 && win1->ext_vsync_armed == 0);
    assert(win5->stream_culled == 0 && win5->gpu->stream_culled == 0 && s_sub5->sub_layer->stream_culled == 0);
    assert(win5->ext_vsync_armed == 1); /* pending frame_cb 700 woken immediately! */

    /* Immediate composite picks up win5's staged last_slot + subsurface without waiting for a new commit */
    t_now = 2100 * MS;
    assert(wlgpu_stream_sink_poll_timeout_ms(t_now) == 0);
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls) == sub_before + 1);
    {
        int saw_win5 = 0, saw_sub5 = 0, saw_win3 = 0, saw_win1 = 0;
        for (int i = 0; i < g_wl_gpu.last_composite_nlayers; i++) {
            struct wlgpu_win *lgw = g_wl_gpu.last_composite_layers[i].gw;
            if (lgw == win5->gpu) saw_win5 = 1;
            if (lgw == s_sub5->sub_layer) saw_sub5 = 1;
            if (lgw == win3->gpu) saw_win3 = 1;
            if (lgw == win1->gpu) saw_win1 = 1;
        }
        assert(saw_win5 && saw_sub5 && saw_win3 && !saw_win1);
    }

    /* External vsync now fires win5's woken frame_cb 700 (while still-culled win6's 701 stays paused!) */
    wl_test_clear_evs();
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us() + 20000ULL);
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(700, 0, 0) >= 0);
    assert(wl_test_find_ev(701, 0, 0) < 0);
    assert(wl_test_find_ev(751, 1, 0) < 0 && wl_test_find_ev(750, 1, 0) < 0); /* NO stale presented after uncull! */

    /* Scroll win1 back culled -> visible (same 1248x688@120): STILL ZERO configure! */
    wl_test_clear_evs();
    {
        jint w[6] = { wid1, wid3, wid4, wid5, wid6, wid7 };
        jint t[24] = {
               0, 0, 1248, 688, /* win1 back to visible */
            1312, 0, 1248, 688, /* win3 stays visible */
               0, 0,    0,   0,
               0, 0,    0,   0, /* win5 back to culled */
               0, 0,    0,   0,
               0, 0,    0,   0,
        };
        jint l[12] = { 1248, 688, 1248, 688, 1248, 688, 1248, 688, 800, 600, 1248, 688 };
        jint s[6] = { 120, 120, 120, 120, 180, 120 };
        assert(call_set_layout(22, 6, w, t, l, s) == JNI_TRUE);
    }
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(12, 0) == 0);
    assert(wl_test_count_ev(82, 0) == 0);
    assert(win1->stream_culled == 0 && win1->gpu->stream_culled == 0);
    assert(win5->stream_culled == 1 && win5->gpu->stream_culled == 1);

    /* Quiet detach on nativeStreamSinkOpen across 6 mixed visible+culled windows:
     * restores pre-stream fields & clears stream_culled with ZERO transient configure! */
    wl_test_clear_evs();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw2, 1920, 1080, 60) == JNI_TRUE);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_count_ev(12, 0) == 0);
    assert(wl_test_count_ev(32, 0) == 0);
    assert(wl_test_count_ev(42, 0) == 0);
    assert(wl_test_count_ev(82, 0) == 0);
    assert(wl_test_count_ev(92, 0) == 0);
    assert(wl_test_count_ev(112, 0) == 0);
    assert(win1->stream_active == 0 && win1->stream_culled == 0 && win1->gpu->stream_culled == 0 &&
           win1->disp_w == 1080 && win1->disp_h == 2400 && win1->scale120 == 360);
    assert(win5->stream_active == 0 && win5->stream_culled == 0 && win5->gpu->stream_culled == 0 &&
           s_sub5->sub_layer->stream_culled == 0);
    assert(win7->stream_active == 0 && win7->stream_culled == 0 && win7->gpu->stream_culled == 0 &&
           win7->disp_w == 1080 && win7->disp_h == 2400 && win7->scale120 == 360);

    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_wl_jni_env, g_cls);

    /* --- Suite 9: Stubborn fixed-size app stream aspect-fit reverse-mapping + ptr_view invalidation --- */
    /* Bind wl_seat + pointer + relative_pointer + touch on a fresh client to test letterboxed input */
    int peer2 = -1;
    int cidx2 = wl_test_setup_client(1, &peer2);
    wl_test_send_u32_1(cidx2, 1, 1, 2); /* get_registry(2) */
    wl_test_send_bind(cidx2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx2, 2, G_SHM,        "wl_shm", 1, 4);
    wl_test_send_bind(cidx2, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
    wl_test_send_bind(cidx2, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);
    wl_test_send_bind(cidx2, 2, G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1, 8);
    wl_test_send_bind(cidx2, 2, G_SEAT,       "wl_seat", 5, 9);
    wl_test_send_bind(cidx2, 2, G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1, 14);
    wl_test_send_u32_1(cidx2, 9, 0, 15);      /* wl_seat.get_pointer(15) */
    wl_test_send_u32_2(cidx2, 14, 1, 16, 15); /* get_relative_pointer(16, 15) */
    wl_test_send_u32_1(cidx2, 9, 2, 17);      /* wl_seat.get_touch(17) */

    struct wl_win *wstub = NULL;
    int wid_stub = create_mapped_win(cidx2, 10, 11, 12, 13, &wstub);
    wl_test_create_dmabuf(cidx2, 7, 100, 200, 1920, 1080, 0x34325258U, 1, 1); /* stubborn 1920x1080 */
    wl_test_create_dmabuf(cidx2, 7, 101, 201, 960,  1080, 0x34325258U, 1, 1); /* resized 960x1080 */

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw1, 960, 1080, 60) == JNI_TRUE);
    {
        /* Portrait tile 960x1080 @ 1.0x while stubborn app commits 1920x1080 -> fitted to (0, 270, 960, 540) */
        jint w[1] = { wid_stub }, t[4] = { 0, 0, 960, 1080 }, l[2] = { 960, 1080 }, s[1] = { 120 };
        assert(call_set_layout(30, 1, w, t, l, s) == JNI_TRUE);
    }
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_wl_jni_env, g_cls, wid_stub, JNI_TRUE);
    wl_test_attach_commit(cidx2, 10, 200, 0, 0, 1); /* commits 1920x1080 ignoring 960x1080 configure */
    /* Establish ptr_view_valid before composite changes stream_fit_active 0 -> 1 */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 100, 100.0f, 100.0f, 0);
    assert(g_clients[cidx2].ptr_view_valid == 1);

    t_now = 3000 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(wstub->stream_fit_active == 1);
    assert(wstub->stream_fit_x == 0 && wstub->stream_fit_y == 270 &&
           wstub->stream_fit_w == 960 && wstub->stream_fit_h == 540);
    assert(wstub->stream_fit_src_w == 1920 && wstub->stream_fit_src_h == 1080);
    assert(g_clients[cidx2].ptr_view_valid == 0); /* fit transition invalidated ptr_view_valid! */

    /* Pointer move at tile center (480, 540) -> surface center (960, 540), zero phantom relative jump */
    wl_test_drain_client_out(cidx2, peer2);
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 110, 480.0f, 540.0f, 0);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int mi = wl_test_find_ev(15, 2, 0);
        assert(mi >= 0);
        assert((int32_t)g_wl_evs[mi].args[1] == 960 * 256 && (int32_t)g_wl_evs[mi].args[2] == 540 * 256);
        assert(wl_test_find_ev(16, 0, 0) < 0); /* ptr_view_valid was cleared, so zero jump */
    }

    /* Second move (+10, +5) in tile px -> (+20, +10) in surface px -> both absolute and relative match! */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 120, 490.0f, 545.0f, 0);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int mi = wl_test_find_ev(15, 2, 0);
        int ri = wl_test_find_ev(16, 0, 0);
        assert(mi >= 0 && ri >= 0);
        assert((int32_t)g_wl_evs[mi].args[1] == 980 * 256 && (int32_t)g_wl_evs[mi].args[2] == 550 * 256);
        assert((int32_t)g_wl_evs[ri].args[2] == 20 * 256 && (int32_t)g_wl_evs[ri].args[3] == 10 * 256);
    }

    /* Click in top/bottom black letterbox bars clamps cleanly to [0..1920] x [0..1080] */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 130, 240.0f, 50.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 140, 720.0f, 1000.0f, 0);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int m1 = wl_test_find_ev(15, 2, 0);
        int m2 = wl_test_find_ev(15, 2, m1 + 1);
        assert(m1 >= 0 && m2 > m1);
        assert((int32_t)g_wl_evs[m1].args[1] == 480 * 256 && (int32_t)g_wl_evs[m1].args[2] == 0);
        assert((int32_t)g_wl_evs[m2].args[1] == 1440 * 256 && (int32_t)g_wl_evs[m2].args[2] == 1080 * 256);
    }

    /* nativeTouch (down + motion) inside letterboxed tile also reverse-maps accurately */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 150, 1, 240.0f, 405.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 1, 160, 1, 720.0f, 675.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 2, 170, 1, 0.0f, 0.0f);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int td = wl_test_find_ev(17, 0, 0); /* wl_touch.down */
        int tm = wl_test_find_ev(17, 2, 0); /* wl_touch.motion */
        assert(td >= 0 && tm > td);
        /* (240, 405): x=480, y=(405-270)*1080/540 = 270; (720, 675): x=1440, y=(675-270)*1080/540 = 810 */
        assert((int32_t)g_wl_evs[td].args[4] == 480 * 256 && (int32_t)g_wl_evs[td].args[5] == 270 * 256);
        assert((int32_t)g_wl_evs[tm].args[2] == 1440 * 256 && (int32_t)g_wl_evs[tm].args[3] == 810 * 256);
    }

    /* Layout geometry/scale change clears ptr_view_valid (zero phantom jump on next move) */
    assert(g_clients[cidx2].ptr_view_valid == 1);
    {
        jint w[1] = { wid_stub }, t[4] = { 0, 0, 960, 1080 }, l[2] = { 480, 540 }, s[1] = { 240 };
        assert(call_set_layout(31, 1, w, t, l, s) == JNI_TRUE);
    }
    assert(g_clients[cidx2].ptr_view_valid == 0);

    /* App finally resizes to fit tile (960x1080 buffer @ 2.0x -> 480x540 logical? Use 1.0x 960x1080!) */
    {
        jint w[1] = { wid_stub }, t[4] = { 0, 0, 960, 1080 }, l[2] = { 960, 1080 }, s[1] = { 120 };
        assert(call_set_layout(32, 1, w, t, l, s) == JNI_TRUE);
    }
    wl_test_attach_commit(cidx2, 10, 201, 0, 0, 1); /* 960x1080 fits 960x1080 tile! */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 180, 480.0f, 540.0f, 0);
    assert(g_clients[cidx2].ptr_view_valid == 1);
    t_now = 3100 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(wstub->stream_fit_active == 0);
    assert(g_clients[cidx2].ptr_view_valid == 0); /* fit 1 -> 0 invalidated ptr_view_valid! */

    /* Re-enable fit, then verify mapped popup hit-testing & touch use raw tile coords (NOT unmap_stream_fit),
     * while crossing from popup to letterboxed root produces zero phantom relative jump! */
    wl_test_attach_commit(cidx2, 10, 200, 0, 0, 1);
    t_now = 3200 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(wstub->stream_fit_active == 1);
    assert(wstub->stream_fit_x == 0 && wstub->stream_fit_y == 270 &&
           wstub->stream_fit_w == 960 && wstub->stream_fit_h == 540);

    /* Create mapped popup on wstub at raw tile rect (20, 20, 120, 80) — inside top letterbox bar */
    wl_test_send_u32_1(cidx2, 3, 0, 60);
    wl_test_send_u32_2(cidx2, 5, 2, 61, 60);
    wl_test_send_u32_1(cidx2, 5, 1, 62);
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 120); mb_i32(&pm, 80);
        wl_test_send_req(cidx2, 62, 1, &pm); /* set_size(120, 80) */
    }
    {
        struct msg_buf am = {.n = 0}; mb_i32(&am, 20); mb_i32(&am, 20); mb_i32(&am, 1); mb_i32(&am, 1);
        wl_test_send_req(cidx2, 62, 2, &am); /* set_anchor_rect(20, 20, 1, 1) */
    }
    wl_test_send_u32_1(cidx2, 62, 3, 5); /* TOP_LEFT */
    wl_test_send_u32_1(cidx2, 62, 4, 8); /* BOTTOM_RIGHT -> placed at (20, 20) */
    wl_test_send_u32_3(cidx2, 61, 2, 63, 11, 62); /* get_popup(63, parent=11, pos=62) */
    wl_test_send_req(cidx2, 60, 6, NULL); /* initial commit maps popup */
    wl_test_drain_client_out(cidx2, peer2);

    /* Pointer move at raw tile (60, 50) hits popup surf 60 at popup-local (40, 30), NOT unmapped root! */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 185, 60.0f, 50.0f, 0);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int ei = wl_test_find_ev(15, 0, 0); /* wl_pointer.enter */
        int mi = wl_test_find_ev(15, 2, 0); /* wl_pointer.motion */
        assert(ei >= 0 && g_wl_evs[ei].args[1] == 60U);
        assert((int32_t)g_wl_evs[ei].args[2] == 40 * 256 && (int32_t)g_wl_evs[ei].args[3] == 30 * 256);
        assert(mi >= 0 && (int32_t)g_wl_evs[mi].args[1] == 40 * 256 && (int32_t)g_wl_evs[mi].args[2] == 30 * 256);
        assert(g_clients[cidx2].ptr_view_fit == 0);
    }

    /* Crossing from popup (raw tile space) into letterboxed root (fit space) at tile (480, 540):
     * enters root at unmapped (960, 540) with ZERO phantom relative_motion jump across spaces! */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 186, 480.0f, 540.0f, 0);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int ei = wl_test_find_ev(15, 0, 0);
        int mi = wl_test_find_ev(15, 2, 0);
        assert(ei >= 0 && g_wl_evs[ei].args[1] == 10U);
        assert((int32_t)g_wl_evs[mi].args[1] == 960 * 256 && (int32_t)g_wl_evs[mi].args[2] == 540 * 256);
        assert(wl_test_find_ev(16, 0, 0) < 0); /* ZERO cross-space phantom relative delta! */
        assert(g_clients[cidx2].ptr_view_fit == 1);
    }

    /* Touch down + motion on popup (raw tile space) stays in popup-local coords without unmap_stream_fit! */
    wl_test_clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 187, 2, 50.0f, 45.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 1, 188, 2, 70.0f, 65.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(&g_wl_jni_env, g_cls, wid_stub, 0, 2, 189, 2, 0.0f, 0.0f);
    wl_test_drain_client_out(cidx2, peer2);
    {
        int td = wl_test_find_ev(17, 0, 0);
        int tm = wl_test_find_ev(17, 2, 0);
        assert(td >= 0 && tm > td);
        assert(g_wl_evs[td].args[2] == 60U); /* popup surface 60! */
        assert((int32_t)g_wl_evs[td].args[4] == 30 * 256 && (int32_t)g_wl_evs[td].args[5] == 25 * 256);
        assert((int32_t)g_wl_evs[tm].args[2] == 50 * 256 && (int32_t)g_wl_evs[tm].args[3] == 45 * 256);
    }
    wl_test_send_req(cidx2, 63, 0, NULL); /* destroy popup */
    wl_test_drain_client_out(cidx2, peer2);

    /* Verify culling clears stream_fit_active = 0 & ptr_view_valid = 0 */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_wl_jni_env, g_cls, wid_stub, 0, 0, 190, 480.0f, 540.0f, 0);
    assert(g_clients[cidx2].ptr_view_valid == 1);
    {
        jint w[1] = { wid_stub }, t[4] = { 0, 0, 0, 0 }, l[2] = { 960, 1080 }, s[1] = { 120 };
        assert(call_set_layout(33, 1, w, t, l, s) == JNI_TRUE);
    }
    assert(wstub->stream_fit_active == 0 && g_clients[cidx2].ptr_view_valid == 0);

    /* A2-Bug1 regression: Atlas CSD window with shadow margins (buffer 1008x1128, set_window_geometry 960x1080)
     * must compare effective content size c_gw/c_gh against tile (960x1080) and NOT trigger false stream_fit_active. */
    {
        jint w[1] = { wid_stub }, t[4] = { 0, 0, 960, 1080 }, l[2] = { 960, 1080 }, s[1] = { 120 };
        assert(call_set_layout(34, 1, w, t, l, s) == JNI_TRUE);
    }
    wl_test_create_dmabuf(cidx2, 7, 290, 291, 1008, 1128, 0x34325241, 1, 1);
    {
        struct msg_buf gm = {.n = 0};
        mb_i32(&gm, 24); mb_i32(&gm, 24); mb_i32(&gm, 960); mb_i32(&gm, 1080);
        wl_test_send_req(cidx2, 11, 3, &gm); /* xdg_surface.set_window_geometry(24, 24, 960, 1080) */
    }
    wl_test_attach_commit(cidx2, 10, 291, 0, 0, 1);
    t_now += 20 * MS;
    assert(wl_stream_maybe_composite_at(t_now) == 1);
    assert(wstub->stream_fit_active == 0);

    Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(&g_wl_jni_env, g_cls);
    wl_test_teardown_client(cidx2, peer2);

    /* Teardown & zero-leak check */
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0);
    assert(g_wl_gpu.live_gbufs == 0);

    printf("ALL wl_stream_test checks passed! (sink_open=%d sink_close=%d composites=%d)\n",
           g_wl_gpu.cnt_sink_open, g_wl_gpu.cnt_sink_close, g_wl_gpu.cnt_sink_composite);
    return 0;
}
