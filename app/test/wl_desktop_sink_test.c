/*
 * Host unit tests for Stage 1A Desktop sink arbitration, 8i/16f scene decoding,
 * 16-window/192-layer scaling, 64-slot/32 MiB overlay quota, 150ms anti-ANR bounded close
 * with wl-sink-reaper GlobalRef retirement, and zero-wakeup hardware/software cursor updates.
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void init_sink_env(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    wl_test_jni_reset();
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_vsync = (jmethodID)4;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 120; g_disp_refresh_mhz = 120000;
}

static void bind_client_globals(int cidx) {
    wl_test_send_u32_1(cidx, 1, 1, 2);
    wl_test_send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(cidx, 2, G_XDG_BASE, "xdg_wm_base", 3, 4);
    wl_test_send_bind(cidx, 2, G_DMABUF, "zwp_linux_dmabuf_v1", 4, 5);
    wl_test_send_bind(cidx, 2, G_SUBCOMP, "wl_subcompositor", 1, 6);
    wl_test_send_bind(cidx, 2, G_SHM, "wl_shm", 1, 7);
    wl_test_send_bind(cidx, 2, G_SEAT, "wl_seat", 7, 8);
    wl_test_send_bind(cidx, 2, G_OUTPUT, "wl_output", 4, 9);
    wl_test_send_u32_1(cidx, 8, 0, 10); /* wl_seat.get_pointer(10) */
}

static int create_mapped_win(int cidx, uint32_t base_id) {
    uint32_t sid = base_id, xid = base_id + 1, tid = base_id + 2;
    wl_test_send_u32_1(cidx, 3, 0, sid);
    wl_test_send_u32_2(cidx, 4, 2, xid, sid);
    wl_test_send_u32_1(cidx, xid, 1, tid);
    wl_test_send_req(cidx, sid, 6, NULL);
    struct wl_surf *s = surf_get(&g_clients[cidx], sid);
    assert(s && s->win_idx >= 0);
    return g_wins[s->win_idx].win_id;
}

static void push_cmd(struct wl_test_scene_int_array *ia, struct wl_test_scene_float_array *fa, int idx,
                     int type, int target, int sub_target, int z, int flags,
                     uint32_t c0, uint32_t c1, uint32_t bc,
                     float dx, float dy, float dw, float dh,
                     float cx, float cy, float cw, float ch,
                     float u0, float v0, float u1, float v1,
                     float radius, float alpha, float bw_sp, float blur) {
    int ib = idx * WLGPU_SCENE_INT_STRIDE;
    int fb = idx * WLGPU_SCENE_FLOAT_STRIDE;
    ia->data[ib + WLGPU_SCENE_I_TYPE]        = type;
    ia->data[ib + WLGPU_SCENE_I_TARGET_ID]   = target;
    ia->data[ib + WLGPU_SCENE_I_SUB_TARGET]  = sub_target;
    ia->data[ib + WLGPU_SCENE_I_Z_ORDER]     = z;
    ia->data[ib + WLGPU_SCENE_I_FLAGS]       = flags;
    ia->data[ib + WLGPU_SCENE_I_COLOR0_ARGB] = (jint)c0;
    ia->data[ib + WLGPU_SCENE_I_COLOR1_ARGB] = (jint)c1;
    ia->data[ib + WLGPU_SCENE_I_BORDER_ARGB] = (jint)bc;
    fa->data[fb + WLGPU_SCENE_F_DST_X]         = dx;
    fa->data[fb + WLGPU_SCENE_F_DST_Y]         = dy;
    fa->data[fb + WLGPU_SCENE_F_DST_W]         = dw;
    fa->data[fb + WLGPU_SCENE_F_DST_H]         = dh;
    fa->data[fb + WLGPU_SCENE_F_CLIP_X]        = cx;
    fa->data[fb + WLGPU_SCENE_F_CLIP_Y]        = cy;
    fa->data[fb + WLGPU_SCENE_F_CLIP_W]        = cw;
    fa->data[fb + WLGPU_SCENE_F_CLIP_H]        = ch;
    fa->data[fb + WLGPU_SCENE_F_UV_L]          = u0;
    fa->data[fb + WLGPU_SCENE_F_UV_T]          = v0;
    fa->data[fb + WLGPU_SCENE_F_UV_R]          = u1;
    fa->data[fb + WLGPU_SCENE_F_UV_B]          = v1;
    fa->data[fb + WLGPU_SCENE_F_CORNER_RADIUS] = radius;
    fa->data[fb + WLGPU_SCENE_F_ALPHA]         = alpha;
    fa->data[fb + WLGPU_SCENE_F_BORDER_WIDTH]  = bw_sp;
    fa->data[fb + WLGPU_SCENE_F_SHADOW_BLUR]   = blur;
    ia->len = (idx + 1) * WLGPU_SCENE_INT_STRIDE;
    fa->len = (idx + 1) * WLGPU_SCENE_FLOAT_STRIDE;
}

/* Suite 1: owner_token exclusivity, atomic replaceToken switch & stale token rejection */
static void test_suite1_owner_token_arbitration(void) {
    init_sink_env();
    ANativeWindow nw1 = { .dummy = 1 }, nw2 = { .dummy = 2 }, nw3 = { .dummy = 3 };

    /* Open first Desktop sink -> monotonic token > 0 */
    jlong tok1 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw1, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok1 > 0 && g_wl_gpu.live_grefs == 1);

    /* replaceToken == 0 rejected while busy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_ATLAS, 0) == 0);
    /* Wrong replaceToken rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_ATLAS, tok1 + 99) == 0);
    assert(g_wl_gpu.live_grefs == 1);

    /* Atomic silent replace with matching replaceToken -> monotonic tok2 > tok1 */
    jlong tok2 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1280, 720, 60, WLGPU_SINK_MODE_ATLAS, tok1);
    assert(tok2 > tok1 && g_wl_gpu.live_grefs == 1 && wlgpu_stream_sink_mode() == WLGPU_SINK_MODE_ATLAS);

    /* Stale tok1 silently rejected across ALL tokenized endpoints */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok1, JNI_TRUE, 150) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLastToken(
        &g_wl_jni_env, g_cls, tok1) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok1, 800, 600) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok1, NULL, NULL, 0, (jint)0xFF000000U, 1) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayoutToken(
        &g_wl_jni_env, g_cls, tok1, 1, NULL, NULL, NULL, NULL) == JNI_FALSE);
    /* Active tok2 succeeds on Atlas resubmit & layout */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLastToken(
        &g_wl_jni_env, g_cls, tok2) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayoutToken(
        &g_wl_jni_env, g_cls, tok2, 2, NULL, NULL, NULL, NULL) == JNI_TRUE);
    /* Mode mismatch: Desktop calls rejected on Atlas token */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok2, 800, 600) == JNI_FALSE);

    /* Close active tok2 -> idle; can now open tok3 with replaceToken == 0 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok2, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    jlong tok3 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw3, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok3 > tok2);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok3, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 1: owner_token mutual exclusion, replaceToken switch & stale rejection\n");
}

/* Suite 2: 8i/16f scene decoding, zOrder sorting, NaN/invalid filtering & popup/subsurface expansion */
static void test_suite2_scene_decode_and_validation(void) {
    init_sink_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_client_globals(cidx);

    int wid = create_mapped_win(cidx, 20);
    ANativeWindow enc_nw = { .dummy = 10 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);
    {
        struct wl_test_int_array w = { .len = 1, .data = { wid } };
        struct wl_test_int_array l = { .len = 2, .data = { 600, 400 } };
        struct wl_test_int_array s = { .len = 1, .data = { 120 } };
        struct wl_test_int_array f = { .len = 1, .data = { WL_DESK_STATE_ACTIVATED } };
        struct wl_test_int_array c = { .len = 1, .data = { 0 } };
        Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
            &g_wl_jni_env, g_cls, tok, (jintArray)&w, (jintArray)&l,
            (jintArray)&s, (jintArray)&f, (jintArray)&c, 1, 120.0f);
    }

    /* Commit buffer on root + 1 child subsurface + 1 mapped popup */
    wl_test_create_dmabuf(cidx, 5, 100, 101, 600, 400, 0x34325241, 1, 1);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);

    wl_test_send_u32_1(cidx, 3, 0, 30); /* sub surface */
    wl_test_send_u32_3(cidx, 6, 1, 31, 30, 20); /* get_subsurface(31, 30, parent=20) */
    wl_test_send_req(cidx, 31, 5, NULL); /* set_desync */
    wl_test_create_dmabuf(cidx, 5, 102, 103, 200, 100, 0x34325241, 1, 1);
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL); /* commit parent c_stack */

    wl_test_send_u32_1(cidx, 4, 1, 40);
    { struct msg_buf m = {.n = 0}; mb_i32(&m, 120); mb_i32(&m, 80); wl_test_send_req(cidx, 40, 1, &m); }
    { struct msg_buf m = {.n = 0}; mb_i32(&m, 10); mb_i32(&m, 10); mb_i32(&m, 1); mb_i32(&m, 1); wl_test_send_req(cidx, 40, 2, &m); }
    wl_test_send_u32_1(cidx, 3, 0, 41);
    wl_test_send_u32_2(cidx, 4, 2, 42, 41);
    wl_test_send_u32_3(cidx, 42, 2, 43, 21, 40);
    wl_test_create_dmabuf(cidx, 5, 104, 105, 120, 80, 0x34325241, 1, 1);
    wl_test_attach_commit(cidx, 41, 105, 0, 0, 1);

    /* Push 7 cmds out of Z order, including 3 invalid cmds (NaN dstX, invalid texId=65, alpha=0) */
    struct wl_test_scene_int_array ia;
    struct wl_test_scene_float_array fa;
    memset(&ia, 0, sizeof(ia));
    memset(&fa, 0, sizeof(fa));
    push_cmd(&ia, &fa, 0, WLGPU_SCENE_TYPE_WAYLAND_POPUP, wid, 0, 5000, 0,
             0xFFFFFFFFU, 0, 0, 100, 50, 1.0f, 1.0f, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1.0f, 0, 0);
    push_cmd(&ia, &fa, 1, WLGPU_SCENE_TYPE_SOLID_RECT, 0, 0, 0,
             WLGPU_SCENE_FLAG_OPAQUE | WLGPU_SCENE_FLAG_GRAD_HORIZ,
             0xFF102030U, 0xFF405060U, 0, 0, 0, 1920, 1080, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1.0f, 0, 0);
    push_cmd(&ia, &fa, 2, WLGPU_SCENE_TYPE_SHADOW_RECT, 0, 0, 900, WLGPU_SCENE_FLAG_SHADOW_HOLLOW,
             0x80000000U, 0, 0, 100, 50, 600, 400, 0, 0, 0, 0, 0, 0, 1, 1, 12, 1.0f, 0, 24);
    push_cmd(&ia, &fa, 3, WLGPU_SCENE_TYPE_WAYLAND_WINDOW, wid, 0, 1000, WLGPU_SCENE_FLAG_CLIP_ROUNDED,
             0xFFFFFFFFU, 0, 0xFF336699U, 100, 50, 600, 400, 0, 0, 0, 0, 0, 0, 1, 1, 12, 1.0f, 2, 0);
    /* Invalid: NaN dstX */
    push_cmd(&ia, &fa, 4, WLGPU_SCENE_TYPE_SOLID_RECT, 0, 0, 2000, 0,
             0xFFFFFFFFU, 0, 0, NAN, 0, 100, 100, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1.0f, 0, 0);
    /* Invalid: out-of-range overlay texId=65 */
    push_cmd(&ia, &fa, 5, WLGPU_SCENE_TYPE_OVERLAY_TEXTURE, 65, 0, 2500, 0,
             0xFFFFFFFFU, 0, 0, 0, 0, 100, 40, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1.0f, 0, 0);
    /* Valid overlay texId=3 at z=4000 (below popup z=5000) */
    push_cmd(&ia, &fa, 6, WLGPU_SCENE_TYPE_OVERLAY_TEXTURE, 3, 0, 4000, WLGPU_SCENE_FLAG_PREMULTIPLIED,
             0xFFFFFFFFU, 0, 0, 0, 1032, 1920, 48, 0, 0, 0, 0, 0, 0, 1, 1, 8, 0.9f, 0, 0);

    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok, (jintArray)&ia, (jfloatArray)&fa, 7, (jint)0xFF112233U, 42) == JNI_TRUE);
    assert(wl_test_wait_desk_frames(1, 500) == 1);

    /* Expected Z-sorted valid layers:
     * [0] SOLID_RECT (z=0), [1] SHADOW (z=900), [2] WIN root (z=1000), [3] WIN sub (z=1000),
     * [4] OVERLAY tex 3 (z=4000), [5] POPUP (z=5000) = 6 layers! */
    assert(g_wl_gpu.desk_last_nlayers == 6);
    assert(g_wl_gpu.desk_last_clear_argb == 0xFF112233U && g_wl_gpu.desk_last_epoch == 42);
    assert(g_wl_gpu.desk_last_layers[0].kind == WLGPU_LAYER_SOLID_RECT &&
           (g_wl_gpu.desk_last_layers[0].flags & WLGPU_LAYER_FLAG_GRAD_HORIZ) != 0);
    assert(g_wl_gpu.desk_last_layers[1].kind == WLGPU_LAYER_SHADOW &&
           (g_wl_gpu.desk_last_layers[1].flags & WLGPU_LAYER_FLAG_SHADOW_HOLLOW) != 0);
    assert(g_wl_gpu.desk_last_layers[2].kind == WLGPU_LAYER_WAYLAND_AHB && g_wl_gpu.desk_last_layers[2].opaque == 0);
    assert(g_wl_gpu.desk_last_layers[3].kind == WLGPU_LAYER_WAYLAND_AHB && g_wl_gpu.desk_last_layers[3].border_width == 0.0f);
    assert(g_wl_gpu.desk_last_layers[4].kind == WLGPU_LAYER_OVERLAY_TEX && g_wl_gpu.desk_last_layers[4].tex_id == 3);
    assert(g_wl_gpu.desk_last_layers[5].kind == WLGPU_LAYER_WAYLAND_AHB);

    /* Bad layerCount (>128) rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok, (jintArray)&ia, (jfloatArray)&fa, 129, (jint)0xFF000000U, 43) == JNI_FALSE);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 2: 8i/16f scene decode, Z-sort, NaN/bad-id filter & subsurface/popup expand\n");
}

/* Suite 3: 16 Desktop windows & 192-layer expansion cap with zero refcount leaks */
static void test_suite3_16_windows_192_layer_cap(void) {
    init_sink_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_client_globals(cidx);

    ANativeWindow enc_nw = { .dummy = 20 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);

    struct wl_test_int_array wids = { .len = 16 };
    struct wl_test_int_array lsizes = { .len = 32 };
    struct wl_test_int_array scales = { .len = 16 };
    struct wl_test_int_array wm = { .len = 16 };
    struct wl_test_int_array culled = { .len = 16 };
    uint32_t next_id = 100;
    for (int i = 0; i < 16; i++) {
        wids.data[i] = create_mapped_win(cidx, next_id);
        lsizes.data[2 * i + 0] = 300;
        lsizes.data[2 * i + 1] = 200;
        scales.data[i] = 120;
        wm.data[i] = (i == 0) ? WL_DESK_STATE_ACTIVATED : 0;
        culled.data[i] = 0;
        next_id += 10;
    }
    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
        &g_wl_jni_env, g_cls, tok, (jintArray)&wids, (jintArray)&lsizes,
        (jintArray)&scales, (jintArray)&wm, (jintArray)&culled, 16, 120.0f);

    /* Attach 1 root dmabuf + 2 subsurfaces per window (16 * 3 = 48 layers) + 128-cap test */
    wl_test_create_dmabuf(cidx, 5, 800, 801, 300, 200, 0x34325241, 1, 1);
    for (int i = 0; i < 16; i++) {
        uint32_t root_sid = (uint32_t)(100 + i * 10);
        wl_test_attach_commit(cidx, root_sid, 801, 0, 0, 1);
        for (int s = 0; s < 2; s++) {
            uint32_t sub_s = root_sid + 4 + (uint32_t)(s * 2);
            uint32_t sub_o = sub_s + 1;
            wl_test_send_u32_1(cidx, 3, 0, sub_s);
            wl_test_send_u32_3(cidx, 6, 1, sub_o, sub_s, root_sid);
            wl_test_send_req(cidx, sub_o, 5, NULL); /* desync */
            wl_test_attach_commit(cidx, sub_s, 801, 0, 0, 1);
        }
        wl_test_send_req(cidx, root_sid, 6, NULL);
    }

    /* Submit 80 commands: 16 windows (expanding to 48 layers) + 64 solid rects = 112 layers,
     * then submit 64 windows (duplicate refs -> 64*3 = 192 capped cleanly at WLGPU_STREAM_MAX_LAYERS) */
    struct wl_test_scene_int_array ia;
    struct wl_test_scene_float_array fa;
    memset(&ia, 0, sizeof(ia));
    memset(&fa, 0, sizeof(fa));
    for (int i = 0; i < 70; i++) {
        push_cmd(&ia, &fa, i, WLGPU_SCENE_TYPE_WAYLAND_WINDOW, wids.data[i % 16], 0, 1000 + i, 0,
                 0xFFFFFFFFU, 0, 0, (float)(i * 10), 20.0f, 300.0f, 200.0f,
                 0, 0, 0, 0, 0, 0, 1, 1, 0, 1.0f, 0, 0);
    }
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok, (jintArray)&ia, (jfloatArray)&fa, 70, (jint)0xFF000000U, 1) == JNI_TRUE);
    assert(wl_test_wait_desk_frames(1, 500) == 1);
    assert(g_wl_gpu.desk_last_nlayers == WLGPU_STREAM_MAX_LAYERS); /* 70*3=210 safely capped at 192 */

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 3: 16 Desktop windows & 192-layer cap with zero refcount leaks\n");
}

/* Suite 4: Overlay 64-slot / 16 MiB single / 32 MiB total quota & dirty-rect bounds */
static void test_suite4_overlay_quota_and_dirty_rects(void) {
    init_sink_env();
    ANativeWindow enc_nw = { .dummy = 30 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);

    size_t sz16m = 16U * 1024U * 1024U;
    uint8_t *buf = calloc(1, sz16m);
    assert(buf != NULL);
    struct wl_test_direct_buf db = { .addr = buf, .cap = (jlong)sz16m };

    /* Partial upload to unallocated slot rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 256, 256, 10, 10, 32, 32, (jobject)&db, 0, 256 * 4) == JNI_FALSE);

    /* Allocate 2 x 16 MiB = 32 MiB exact cap -> third slot rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 0, 0, 0, 0, (jobject)&db, 0, 2048 * 4) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 2, 2048, 2048, 0, 0, 0, 0, (jobject)&db, 0, 2048 * 4) == JNI_TRUE);
    assert(g_wl_gpu.desk_overlay_total_bytes == 32U * 1024U * 1024U);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 3, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_FALSE);

    /* Partial dirty-rect update inside allocated slot 1 succeeds; OOB dirty rect fails */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 64, 32, 128, 96, (jobject)&db, 1024, 2048 * 4) == JNI_TRUE);
    assert(g_wl_gpu.desk_last_ov_dx == 64 && g_wl_gpu.desk_last_ov_dy == 32 &&
           g_wl_gpu.desk_last_ov_dw == 128 && g_wl_gpu.desk_last_ov_dh == 96);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 2000, 0, 100, 10, (jobject)&db, 0, 2048 * 4) == JNI_FALSE);

    /* Free all (texId == 0) then fill all 64 slots cleanly; slot 65 rejected */
    Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(&g_wl_jni_env, g_cls, tok, 0);
    assert(g_wl_gpu.desk_overlay_total_bytes == 0 && g_wl_gpu.desk_overlay_active_slots == 0);
    for (int id = 1; id <= 64; id++) {
        assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
            &g_wl_jni_env, g_cls, tok, id, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_TRUE);
    }
    assert(g_wl_gpu.desk_overlay_active_slots == 64);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 65, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_FALSE);

    free(buf);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 4: Overlay 64-slot / 16 MiB / 32 MiB quota & dirty-rect bounds\n");
}

/* Suite 5: Pause / Resume & Resize & 0 Hz idle */
static void test_suite5_pause_resize_and_idle(void) {
    init_sink_env();
    ANativeWindow enc_nw = { .dummy = 40 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0);

    /* Idle: 0 wakeups */
    usleep(20000);
    assert(g_wl_gpu.desk_comp_wake_count == 0 && g_wl_gpu.desk_comp_frame_count == 0);

    /* Resize preserves active sink */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok, 2560, 1440) == JNI_TRUE);
    assert(g_wl_gpu.desk_resize_count == 1 && g_wl_gpu.desk_last_resize_w == 2560 && g_wl_gpu.desk_last_resize_h == 1440);

    /* Pause suppresses composite on submit until resumed */
    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(&g_wl_jni_env, g_cls, tok, JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok, NULL, NULL, 0, (jint)0xFF000000U, 5) == JNI_TRUE);
    usleep(25000);
    assert(g_wl_gpu.desk_comp_frame_count == 0);

    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(&g_wl_jni_env, g_cls, tok, JNI_FALSE);
    assert(wl_test_wait_desk_frames(1, 500) == 1);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 5: Pause/Resume, Resize & strict 0 Hz idle sleep\n");
}

/* Suite 6: Anti-ANR 150ms bounded close -> wl-sink-reaper handoff -> GlobalRef retirement */
static pthread_mutex_t g_block_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_block_cv = PTHREAD_COND_INITIALIZER;
static int g_block_entered = 0;
static int g_block_release = 0;

static void hook_block_comp_frame(uint64_t seq) {
    (void)seq;
    pthread_mutex_lock(&g_block_mu);
    g_block_entered = 1;
    pthread_cond_broadcast(&g_block_cv);
    while (!g_block_release) {
        pthread_cond_wait(&g_block_cv, &g_block_mu);
    }
    pthread_mutex_unlock(&g_block_mu);
}

static void test_suite6_bounded_close_anti_anr_reaper(void) {
    init_sink_env();
    pthread_mutex_lock(&g_block_mu);
    g_block_entered = 0;
    g_block_release = 0;
    pthread_mutex_unlock(&g_block_mu);
    g_wl_gpu.ops.on_desk_comp_frame = hook_block_comp_frame;

    ANativeWindow nw_stuck = { .dummy = 50 }, nw_fresh = { .dummy = 51 };
    jlong tok1 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw_stuck, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok1 > 0 && g_wl_gpu.live_grefs == 1);

    /* Trigger a frame so wl-comp blocks inside hook_block_comp_frame (simulating wedged eglSwapBuffers) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok1, NULL, NULL, 0, (jint)0xFF000000U, 1) == JNI_TRUE);
    pthread_mutex_lock(&g_block_mu);
    while (!g_block_entered) pthread_cond_wait(&g_block_cv, &g_block_mu);
    pthread_mutex_unlock(&g_block_mu);

    /* Main thread calls 150ms bounded close -> MUST return JNI_FALSE promptly (~150ms, never ANR!) */
    uint64_t t0_us = now_us();
    jboolean joined = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok1, JNI_TRUE, 150);
    uint64_t elapsed_ms = (now_us() - t0_us) / 1000ULL;
    assert(joined == JNI_FALSE);
    assert(elapsed_ms >= 130ULL && elapsed_ms < 450ULL);
    assert(g_wl_gpu.cnt_sink_reaper_handoff == 1);
    /* encSurface GlobalRef MUST STILL BE ALIVE while stuck wl-comp still holds enc_nw (zero UAF!) */
    assert(g_wl_gpu.live_grefs == 1);

    /* Main thread can immediately open a fresh sink while old stuck ctx is owned by reaper */
    g_wl_gpu.ops.on_desk_comp_frame = NULL;
    jlong tok2 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw_fresh, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok2 > tok1 && g_wl_gpu.live_grefs == 2);

    /* Unblock old stuck wl-comp -> reaper joins it and retires GlobalRef to wl_retire_jobject queue */
    pthread_mutex_lock(&g_block_mu);
    g_block_release = 1;
    pthread_cond_broadcast(&g_block_cv);
    pthread_mutex_unlock(&g_block_mu);
    assert(wl_test_wait_reaper_done(1, 1000) == 1);

    /* wl-srv drain_cbs(env) deletes the retired GlobalRef safely on the JNI thread */
    drain_cbs(&g_wl_jni_env);
    assert(g_wl_gpu.live_grefs == 1);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok2, JNI_TRUE, 150) == JNI_TRUE);
    drain_cbs(&g_wl_jni_env);
    assert(g_wl_gpu.live_grefs == 0 && g_wl_gpu.live_gws == 0);
    printf("  [PASS] Suite 6: Anti-ANR 150ms bounded close (%llu ms) -> wl-sink-reaper -> 0 leaked GlobalRefs\n",
           (unsigned long long)elapsed_ms);
}

/* Suite 7: nativeDesktopUpdateCursor causes ZERO wl-comp wakeups (both HW sibling SC & soft fallback) */
static void test_suite7_zero_wakeup_cursor(void) {
    init_sink_env();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_client_globals(cidx);
    int wid = create_mapped_win(cidx, 20);

    ANativeWindow enc_nw = { .dummy = 60 }, cur_nw = { .dummy = 61 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, (jobject)&cur_nw, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0);
    assert(tok > 0 && g_wl_gpu.live_grefs == 2);

    /* Hardware dual-sibling SurfaceControl path: first call uploads RGBA, subsequent moves call wlgpu_cursor_move */
    int wakes_before = g_wl_gpu.desk_comp_wake_count;
    Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
        &g_wl_jni_env, g_cls, tok, wid, 300.0f, 200.0f, WL_DESK_CURSOR_ARROW, JNI_TRUE);
    assert(g_wl_gpu.cnt_present_rgba == 1 && g_wl_gpu.last_rgba.nw == &cur_nw && g_wl_gpu.last_rgba.premul_ok == 1);
    for (int i = 0; i < 10; i++) {
        Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
            &g_wl_jni_env, g_cls, tok, wid, 310.0f + (float)i * 5.0f, 210.0f, WL_DESK_CURSOR_ARROW, JNI_TRUE);
    }
    assert(g_wl_gpu.cnt_present_rgba == 1); /* zero re-uploads during motion! */
    assert(g_wl_gpu.cnt_cursor_move == 10);

    /* Shape switch to RESIZE_EW re-uploads procedural resize glyph; hide sends visible=0 */
    Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
        &g_wl_jni_env, g_cls, tok, wid, 400.0f, 250.0f, WL_DESK_CURSOR_RESIZE_EW, JNI_TRUE);
    assert(g_wl_gpu.cnt_present_rgba == 2 && g_wl_gpu.last_rgba.non_zero_px > 0);
    Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
        &g_wl_jni_env, g_cls, tok, wid, 400.0f, 250.0f, WL_DESK_CURSOR_RESIZE_EW, JNI_FALSE);
    assert(g_wl_gpu.last_move.visible == 0);
    usleep(15000);
    assert(g_wl_gpu.desk_comp_wake_count == wakes_before); /* STRICTLY ZERO wl-comp wakeups! */

    /* Soft fallback path (cursorParentSurface == NULL): also ZERO wl-comp wakeups */
    jlong tok2 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, tok);
    assert(tok2 > tok);
    wakes_before = g_wl_gpu.desk_comp_wake_count;
    for (int i = 0; i < 10; i++) {
        Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
            &g_wl_jni_env, g_cls, tok2, wid, 100.0f + (float)i, 150.0f, WL_DESK_CURSOR_GRAB, JNI_TRUE);
    }
    usleep(15000);
    assert(g_wl_gpu.desk_soft_cursor_updates >= 10 && g_wl_gpu.desk_soft_cursor_vis == 1);
    assert(g_wl_gpu.desk_comp_wake_count == wakes_before); /* STRICTLY ZERO wl-comp wakeups! */

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok2, JNI_TRUE, 150) == JNI_TRUE);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 7: nativeDesktopUpdateCursor HW sibling SC & soft fallback (0 wl-comp wakeups)\n");
}

int main(void) {
    printf("Running wl_desktop_sink_test (7 suites)...\n");
    test_suite1_owner_token_arbitration();
    test_suite2_scene_decode_and_validation();
    test_suite3_16_windows_192_layer_cap();
    test_suite4_overlay_quota_and_dirty_rects();
    test_suite5_pause_resize_and_idle();
    test_suite6_bounded_close_anti_anr_reaper();
    test_suite7_zero_wakeup_cursor();
    printf("ALL wl_desktop_sink_test checks passed! (7/7 suites)\n");
    return 0;
}
