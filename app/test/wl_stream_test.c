/*
 * Host unit tests for W7 Single-Window Cast Probe Wayland stream lifecycle:
 *   1. nativeFirstWindowId selection (empty, unmapped, mapped, focused preference)
 *   2. nativeAttachStreamSurface: unlocked EGL attach, external_vsync=1 @ fps,
 *      zero CB_VSYNC (screen-off safe), idle 0-FPS invariance
 *   3. Turnip dmabuf + wl_shm submission, subsurface buffer release without ASurfaceControl,
 *      and screen-off nativeDetachSurfaceIfMatch immunity
 *   4. Concurrent stream detach race during in-flight present (g_lock free, clean abort)
 *   5. nativeDetachStreamSurface idempotency + clean hot-switchback to local ASurfaceControl
 */
#include "wl_test_harness.h"
#include <assert.h>

static int g_cb_vsync_cnt = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID m, va_list ap) {
    (void)e; (void)c; (void)ap;
    if (m == g_mid_vsync) g_cb_vsync_cnt++;
}

struct stream_detach_race_ctx {
    int win_id;
    pthread_t th;
    int spawned;
};
static struct stream_detach_race_ctx g_race;

static void *stream_detach_thread(void *arg) {
    int wid = *(int *)arg;
    Java_today_honkai_oronix_WaylandServer_nativeDetachStreamSurface(&g_wl_jni_env, g_cls, wid);
    return NULL;
}

static int hook_stream_detach_race(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    wl_test_assert_glock_unlocked("hook_stream_detach_race");
    assert(pthread_create(&g_race.th, NULL, stream_detach_thread, &g_race.win_id) == 0);
    g_race.spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

int main(void) {
    wl_test_gpu_enable_mock(1);
    g_wl_gpu.check_nested_op_lock = 1;
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .call_static_void = mock_call_static_void,
    });
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_vsync = (jmethodID)4;
    g_disp_w = 1080; g_disp_h = 2400; g_disp_scale120 = 360; g_disp_refresh_mhz = 120000;

    /* 1. nativeFirstWindowId: empty -> 0, unmapped -> 0, mapped -> focused preferred */
    assert(Java_today_honkai_oronix_WaylandServer_nativeFirstWindowId(&g_wl_jni_env, g_cls) == 0);

    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    wl_test_send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    wl_test_send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx, 2, G_SHM,        "wl_shm", 1, 4);
    wl_test_send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
    wl_test_send_bind(cidx, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
    wl_test_send_bind(cidx, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);

    /* Unmapped window 1 */
    wl_test_send_u32_1(cidx, 3, 0, 10);
    wl_test_send_u32_2(cidx, 5, 2, 11, 10);
    wl_test_send_u32_1(cidx, 11, 1, 12);
    assert(Java_today_honkai_oronix_WaylandServer_nativeFirstWindowId(&g_wl_jni_env, g_cls) == 0);

    /* Map window 1, then unfocus it and map window 2 (focused) */
    wl_test_send_req(cidx, 10, 6, NULL);
    struct wl_surf *root1 = surf_get(&g_clients[cidx], 10);
    assert(root1 && root1->win_idx >= 0);
    struct wl_win *win1 = &g_wins[root1->win_idx];
    int wid1 = win1->win_id;
    assert(Java_today_honkai_oronix_WaylandServer_nativeFirstWindowId(&g_wl_jni_env, g_cls) == wid1);

    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_wl_jni_env, g_cls, wid1, JNI_FALSE);
    wl_test_send_u32_1(cidx, 3, 0, 20);
    wl_test_send_u32_2(cidx, 5, 2, 21, 20);
    wl_test_send_u32_1(cidx, 21, 1, 22);
    wl_test_send_req(cidx, 20, 6, NULL);
    struct wl_surf *root2 = surf_get(&g_clients[cidx], 20);
    int wid2 = g_wins[root2->win_idx].win_id;
    assert(Java_today_honkai_oronix_WaylandServer_nativeFirstWindowId(&g_wl_jni_env, g_cls) == wid2);

    /* Attach local SurfaceView on window 1 first */
    ANativeWindow local_nw = { .dummy = 1 };
    ANativeWindow enc_nw = { .dummy = 2 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    assert(win1->nw == &local_nw && win1->external_vsync == 0 && win1->stream_active == 0);

    /* 2. Attach stream surface -> detaches local surface, sets external_vsync=1 @ 60Hz, zero CB_VSYNC */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    g_cb_vsync_cnt = 0;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachStreamSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&enc_nw, 1920, 1080, 60) == JNI_TRUE);
    assert(g_wl_gpu.cnt_stream_attach == 1);
    assert(win1->stream_active == 1);
    assert(win1->nw == &enc_nw);
    assert(win1->external_vsync == 1);
    assert(win1->refresh_hz == 60.0f);
    assert(win1->disp_w == 1920 && win1->disp_h == 1080 && win1->scale120 == 120);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls, wid1) == 0);

    /* Idle 0-FPS invariance: no client commit -> ext_vsync_poll_timeout_locked == -1 and submitted == 0 */
    pthread_mutex_lock(&g_lock);
    assert(ext_vsync_poll_timeout_locked(now_us()) == -1);
    pthread_mutex_unlock(&g_lock);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls, wid1) == 0);

    /* Screen-off WaylandActivity.surfaceDestroyed calls nativeDetachSurfaceIfMatch(local_nw) -> MUST NOT detach stream */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw) == JNI_FALSE);
    assert(win1->stream_active == 1 && win1->nw == &enc_nw);

    /* 3. Dmabuf + SHM commits route cleanly and drive external_vsync (zero CB_VSYNC!) */
    wl_test_create_dmabuf(cidx, 7, 100, 200, 1920, 1080, 0x34325258U, 1, 1);
    wl_test_create_shm_buf(cidx, 4, 300, 301, 64, 64, 1, 0xFF112233U, 1, 1);

    /* Request frame callback + commit dmabuf */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 10, 3, 500); /* wl_surface.frame(500) */
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    assert(g_cb_vsync_cnt == 0); /* Screen-off safe: never asks Choreographer! */
    assert(win1->ext_vsync_armed == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls, wid1) == 1);
    assert(wl_test_find_ev(200, 0, 0) >= 0); /* wl_buffer.release */

    /* Simulate stream tx_done completion -> fires wl_surface.frame(500) via external_vsync */
    wl_test_clear_evs();
    wl_test_gpu_simulate_tx_complete(win1->gpu, now_us());
    pthread_mutex_lock(&g_lock);
    drain_external_vsyncs_locked(now_us());
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(500, 0, 0) >= 0); /* wl_callback.done */
    assert(win1->ext_vsync_armed == 0);

    /* SHM commit while streaming also increments submitted count */
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 10, 301, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(&g_wl_jni_env, g_cls, wid1) == 2);
    assert(wl_test_find_ev(301, 0, 0) >= 0);

    /* Subsurface commit while streaming releases buffer cleanly without ASurfaceControl present */
    wl_test_send_u32_1(cidx, 3, 0, 40);
    wl_test_send_u32_3(cidx, 6, 1, 41, 40, 10);
    int shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 40, 301, 0, 0, 1);
    wl_test_send_req(cidx, 10, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_gpu.cnt_present_shm == shm_before); /* Did NOT try ASurfaceControl on enc_nw */
    assert(wl_test_find_ev(301, 0, 0) >= 0);        /* Subsurface buffer released cleanly */

    /* 4. Concurrent nativeDetachStreamSurface race during in-flight dmabuf present */
    memset(&g_race, 0, sizeof(g_race));
    g_race.win_id = wid1;
    g_wl_gpu.ops.on_present_rect_try = hook_stream_detach_race;
    int sdet_before = g_wl_gpu.cnt_stream_detach;
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    g_wl_gpu.ops.on_present_rect_try = NULL;
    assert(g_race.spawned == 1);
    pthread_join(g_race.th, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_gpu.cnt_stream_detach == sdet_before + 1);
    assert(win1->stream_active == 0 && win1->nw == NULL && win1->external_vsync == 0);
    assert(wl_test_find_ev(200, 0, 0) >= 0); /* Buffer released cleanly after abort */

    /* 5. Hot-switchback to local ASurfaceControl + idempotent nativeDetachStreamSurface */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, wid1, (jobject)&local_nw, 1080, 2400, 1080, 2400, 360, 0) == JNI_TRUE);
    wl_test_run_pending();
    assert(win1->nw == &local_nw && win1->stream_active == 0 && win1->external_vsync == 0);

    /* Calling nativeDetachStreamSurface again MUST NOT disturb the reattached local surface! */
    Java_today_honkai_oronix_WaylandServer_nativeDetachStreamSurface(&g_wl_jni_env, g_cls, wid1);
    assert(win1->nw == &local_nw && win1->stream_active == 0);

    /* Local dmabuf present resumes cleanly on local_nw */
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 10, 200, 0, 0, 1);
    wl_test_drain_client_out(cidx, peer);
    assert(g_wl_gpu.last_rect.nw == &local_nw);
    assert(wl_test_find_ev(200, 0, 0) >= 0);

    /* Teardown & zero-leak check */
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0);
    assert(g_wl_gpu.live_gbufs == 0);

    printf("ALL wl_stream_test checks passed! (stream_attach=%d stream_detach=%d)\n",
           g_wl_gpu.cnt_stream_attach, g_wl_gpu.cnt_stream_detach);
    return 0;
}
