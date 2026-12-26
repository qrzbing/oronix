/*
 * Host unit test verifying Wave 2B decoupling of global g_lock from GPU/Binder/SHM present,
 * detach_gen cancellation, immutable refcounted shm_map resize safety, geom_gen resync,
 * deferred GPU destroy/free queues, mailbox hot path, pending_rel overflow unlock, and
 * UI-thread JNI surface attach/detach non-blocking invariants.
 */
#include "wl_test_harness.h"
#include <assert.h>

/* --- Mock JNI callback recorder for CB_VSYNC --- */
static int g_cb_vsync_log[MAX_CBS];
static int g_cb_vsync_cnt = 0;
static int g_cb_record_vsync = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID m, va_list ap) {
    (void)e; (void)c;
    if (g_cb_record_vsync && m == g_mid_vsync) {
        wl_test_assert_glock_unlocked("drain_cbs");
        jint wid = va_arg(ap, jint);
        if (g_cb_vsync_cnt < MAX_CBS) g_cb_vsync_log[g_cb_vsync_cnt++] = (int)wid;
    }
}

#define assert_glock_unlocked wl_test_assert_glock_unlocked
#define g_mock_env g_wl_jni_env
#define g_evs g_wl_evs
#define g_nevs g_wl_nevs
#define drain_client_out wl_test_drain_client_out
#define clear_evs wl_test_clear_evs
#define send_req wl_test_send_req
#define send_req_fd wl_test_send_req_fd
#define send_u32_1 wl_test_send_u32_1
#define send_u32_2 wl_test_send_u32_2
#define send_u32_3 wl_test_send_u32_3
#define send_bind wl_test_send_bind
#define setup_client wl_test_setup_client
#define run_server_pending_ops wl_test_run_pending

#define g_stub_present_try_rc g_wl_gpu.present_try_rc
#define g_cnt_import g_wl_gpu.cnt_import
#define g_cnt_free_dmabuf g_wl_gpu.cnt_free_dmabuf
#define g_cnt_present_rect g_wl_gpu.cnt_present_rect
#define g_cnt_present_try g_wl_gpu.cnt_present_try
#define g_cnt_present_shm g_wl_gpu.cnt_present_shm
#define g_cnt_set_rect g_wl_gpu.cnt_set_rect
#define g_cnt_detach g_wl_gpu.cnt_detach
#define g_cnt_destroy g_wl_gpu.cnt_destroy
#define g_live_gws g_wl_gpu.live_gws
#define g_live_gbufs g_wl_gpu.live_gbufs
#define g_last_rect_gw g_wl_gpu.last_set_rect.gw
#define g_last_rect_dw g_wl_gpu.last_set_rect.dw
#define g_last_rect_dh g_wl_gpu.last_set_rect.dh
#define g_last_rect_vis g_wl_gpu.last_set_rect.visible
#define g_last_present_hz g_wl_gpu.last_present_hz
#define g_present_try_hook g_wl_gpu.ops.on_present_rect_try
#define g_present_shm_hook g_wl_gpu.ops.on_present_shm

static int find_ev(uint32_t obj, uint16_t op) { return wl_test_find_ev(obj, op, 0); }
static int make_memfd(size_t sz, uint32_t fill_px) { return wl_test_make_memfd("wl-test-shm", sz, fill_px); }
static void create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                          uint32_t w, uint32_t h) {
    wl_test_create_dmabuf(cidx, dmabuf_oid, params_id, buf_id, w, h, 0x34325258U, 1, 1);
}
static void attach_and_commit(int cidx, uint32_t surf_id, uint32_t buf_id) {
    wl_test_attach_commit(cidx, surf_id, buf_id, 0, 0, 1);
}

/* --- Hook contexts for concurrency tests --- */

struct detach_race_ctx {
    int win_id;
    pthread_t th;
    int spawned;
};
static struct detach_race_ctx g_detach_race;

static void *ui_detach_thread(void *arg) {
    int wid = *(int *)arg;
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    return NULL;
}

static int hook_dmabuf_detach_race(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    assert_glock_unlocked("hook_dmabuf_detach_race");
    assert(pthread_create(&g_detach_race.th, NULL, ui_detach_thread, &g_detach_race.win_id) == 0);
    g_detach_race.spawned = 1;
    /* Wait until UI thread calls wlgpu_win_cancel_wait under g_lock (proving g_lock is free!). */
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

static int hook_sub_busy_detach_race(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)out_done_fd;
    assert_glock_unlocked("hook_sub_busy_detach_race");
    assert(pthread_create(&g_detach_race.th, NULL, ui_detach_thread, &g_detach_race.win_id) == 0);
    g_detach_race.spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_BUSY;
}

static int hook_shm_detach_race(struct wlgpu_win *gw, uint32_t expected_gen,
                                const uint8_t *src_base, uint32_t src_stride,
                                uint32_t bw, uint32_t bh, int opaque) {
    (void)src_base; (void)src_stride; (void)bw; (void)bh; (void)opaque;
    assert_glock_unlocked("hook_shm_detach_race");
    assert(pthread_create(&g_detach_race.th, NULL, ui_detach_thread, &g_detach_race.win_id) == 0);
    g_detach_race.spawned = 1;
    for (int i = 0; i < 5000; i++) {
        if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen) break;
        usleep(100);
    }
    assert(__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen);
    return WLGPU_PRESENT_ABORTED;
}

struct shm_resize_ctx {
    int cidx;
    uint32_t pool_oid;
    int backing_fd;
    int verified;
};
static struct shm_resize_ctx g_shm_resize;

static int hook_shm_concurrent_resize(struct wlgpu_win *gw, uint32_t expected_gen,
                                      const uint8_t *src_base, uint32_t src_stride,
                                      uint32_t bw, uint32_t bh, int opaque) {
    (void)gw; (void)expected_gen;
    assert_glock_unlocked("hook_shm_concurrent_resize");

    /* Trigger wl_shm_pool.resize(8192) WHILE snapshot present holds old shm_map! */
    assert(ftruncate(g_shm_resize.backing_fd, 8192) == 0);
    pthread_mutex_lock(&g_lock);
    struct wl_obj *po = obj_get(&g_clients[g_shm_resize.cidx], g_shm_resize.pool_oid);
    assert(po && po->type == OBJ_SHM_POOL);
    struct shm_pool *pool = (struct shm_pool *)po->ptr;
    struct shm_map *old_map = pool->map;
    assert(old_map && old_map->size == 4096 && __atomic_load_n(&old_map->refs, __ATOMIC_ACQUIRE) == 2);
    struct msg_buf rm = {.n = 0};
    mb_i32(&rm, 8192);
    dispatch_msg(g_shm_resize.cidx, g_shm_resize.pool_oid, 2, rm.b, rm.n); /* wl_shm_pool.resize */
    assert(pool->map != old_map && pool->map->size == 8192);
    /* Old map MUST still be alive with ref=1 for our in-flight snapshot (NOT munmapped!) */
    assert(__atomic_load_n(&old_map->refs, __ATOMIC_ACQUIRE) == 1);
    pthread_mutex_unlock(&g_lock);

    /* Now read EVERY pixel from old_map via wl_shm_copy_bgra -> would SIGSEGV if old_map was UAF'd! */
    uint32_t dst[16 * 16];
    memset(dst, 0, sizeof(dst));
    int ok = wl_shm_copy_bgra(dst, 16, src_base, src_stride, bw, bh, opaque);
    assert(ok == 1);
    for (int i = 0; i < 16 * 16; i++) {
        /* Input BGRA 0x00112233 with XRGB8888 (opaque=1) -> RGBA 0xFF332211 */
        assert(dst[i] == 0xFF332211U);
    }
    g_shm_resize.verified = 1;
    return 1;
}

struct geom_race_ctx {
    int win_id;
    ANativeWindow *nw;
    int triggered;
};
static struct geom_race_ctx g_geom_race;

static int hook_dmabuf_inflight_resize(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)gw; (void)expected_gen; (void)out_done_fd;
    assert_glock_unlocked("hook_dmabuf_inflight_resize");
    int set_rect_before = g_cnt_set_rect;
    int present_before = g_cnt_present_try + g_cnt_present_rect + g_cnt_present_shm;
    /* UI thread resizes surface from 800x600 -> 1280x720 mid-present (same ANativeWindow) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, g_geom_race.win_id, (jobject)g_geom_race.nw,
        1280, 720, 1280, 720, 120, 0) == JNI_TRUE);
    /* UI thread MUST NOT invoke blocking present or set_rect! */
    assert(g_cnt_set_rect == set_rect_before);
    assert(g_cnt_present_try + g_cnt_present_rect + g_cnt_present_shm == present_before);
    g_geom_race.triggered = 1;
    return 1;
}

struct overflow_ctx {
    int write_fd;
    int acquired_glock;
};

static void *overflow_waker_thread(void *arg) {
    struct overflow_ctx *ctx = (struct overflow_ctx *)arg;
    /* Must acquire g_lock while add_pending_rel is blocked in poll(200ms) -> proves g_lock was unlocked! */
    pthread_mutex_lock(&g_lock);
    ctx->acquired_glock = 1;
    pthread_mutex_unlock(&g_lock);
    char b = 1;
    ssize_t r = write(ctx->write_fd, &b, 1);
    (void)r;
    return NULL;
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
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;
    g_mid_client_size = (jmethodID)16;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 120; g_disp_refresh_mhz = 60000;

    int peer = -1;
    int cidx = setup_client(0, &peer);

    /* Bind core globals */
    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    send_bind(cidx, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    send_bind(cidx, 2, G_SHM,        "wl_shm", 1, 4);
    send_bind(cidx, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
    send_bind(cidx, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
    send_bind(cidx, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);

    /* Create mapped toplevel window */
    send_u32_1(cidx, 3, 0, 10);       /* create_surface(10) */
    send_u32_2(cidx, 5, 2, 11, 10);   /* get_xdg_surface(11, 10) */
    send_u32_1(cidx, 11, 1, 12);      /* get_toplevel(12) */
    send_req(cidx, 10, 6, NULL);      /* initial commit -> maps window */

    struct wl_surf *root = surf_get(&g_clients[cidx], 10);
    assert(root && root->win_idx >= 0);
    struct wl_win *win = &g_wins[root->win_idx];
    int wid = win->win_id;

    ANativeWindow fake_nw1 = { .dummy = 1 };
    ANativeWindow fake_nw2 = { .dummy = 2 };

    /* 1. UI-thread nativeAttachSurface must NOT call blocking present or set_rect */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_present_rect == 0 && g_cnt_present_try == 0 && g_cnt_present_shm == 0 && g_cnt_set_rect == 0);
    assert(win->needs_attach_flush == 1 && win->needs_resync == 1);
    run_server_pending_ops();
    assert(win->needs_attach_flush == 0 && win->needs_resync == 0);

    /* 2. Unlocked dmabuf import & present + 1-slot Mailbox coalescing hot path */
    create_dmabuf(cidx, 7, 100, 200, 800, 600);
    create_dmabuf(cidx, 7, 101, 201, 800, 600);
    create_dmabuf(cidx, 7, 102, 202, 800, 600);
    assert(g_cnt_import == 3);

    drain_client_out(cidx, peer);
    clear_evs();
    g_stub_present_try_rc = 1;
    g_wl_gpu.last_max_busy = 0;
    attach_and_commit(cidx, 10, 200);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 1);
    assert(g_wl_gpu.last_max_busy == 3); /* Uncapped root dmabuf (has_frame_cb==0) must allow max_busy=3 */
    assert(find_ev(200, 0) >= 0); /* wl_buffer.release */

    /* Return BUSY on frame 201 -> queued into 1-slot mailbox */
    clear_evs();
    g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
    g_wl_gpu.last_max_busy = 0;
    attach_and_commit(cidx, 10, 201);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 2);
    assert(g_wl_gpu.last_max_busy == 3);
    assert(win->mb_buf != NULL && win->mb_buf_id == 201);
    assert(find_ev(201, 0) < 0);

    /* Frame 202 replaces mailbox 100% inside g_lock with ZERO present call! */
    clear_evs();
    attach_and_commit(cidx, 10, 202);
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 2); /* UNCHANGED: pure g_lock hot path! */
    assert(find_ev(201, 0) >= 0);   /* Replaced frame 201 released immediately */
    assert(win->mb_buf != NULL && win->mb_buf_id == 202);

    /* Drain mailbox -> presents frame 202 unlocked with max_busy=3 even without frame callback */
    clear_evs();
    g_stub_present_try_rc = 1;
    g_wl_gpu.last_max_busy = 0;
    run_server_pending_ops();
    drain_client_out(cidx, peer);
    assert(g_cnt_present_try == 3);
    assert(g_wl_gpu.last_max_busy == 3);
    assert(win->mb_buf == NULL);
    assert(find_ev(202, 0) >= 0);

    /* 3(a). detach_gen race abort returning WLGPU_PRESENT_ABORTED (dmabuf) */
    clear_evs();
    memset(&g_detach_race, 0, sizeof(g_detach_race));
    g_detach_race.win_id = wid;
    g_present_try_hook = hook_dmabuf_detach_race;
    int detach_before = g_cnt_detach;
    attach_and_commit(cidx, 10, 200);
    g_present_try_hook = NULL;
    assert(g_detach_race.spawned == 1);
    pthread_join(g_detach_race.th, NULL);
    drain_client_out(cidx, peer);
    assert(g_cnt_detach > detach_before);
    assert(win->nw == NULL && win->mb_buf == NULL);
    assert(g_clients[cidx].dead == 0);
    assert(find_ev(200, 0) >= 0); /* Buffer released cleanly after WLGPU_PRESENT_ABORTED */

    /* Re-attach nw1 for SHM tests */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    run_server_pending_ops();

    /* 3(b). wl_shm_pool.resize concurrent with unlocked SHM snapshot present (NO UAF on old shm_map!) */
    int shm_fd = make_memfd(4096, 0x00112233U);
    int shm_fd_dup = fcntl(shm_fd, F_DUPFD_CLOEXEC, 0);
    assert(shm_fd_dup >= 0);
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 300); mb_i32(&m, 4096);
        send_req_fd(cidx, 4, 0, &m, shm_fd_dup); /* wl_shm.create_pool(300, fd, 4096) */
    }
    {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, 301); mb_i32(&m, 0); mb_i32(&m, 16); mb_i32(&m, 16);
        mb_i32(&m, 16 * 4); mb_u32(&m, 1); /* XRGB8888 */
        send_req(cidx, 300, 0, &m); /* create_buffer(301) */
    }
    clear_evs();
    g_shm_resize = (struct shm_resize_ctx){ .cidx = cidx, .pool_oid = 300, .backing_fd = shm_fd, .verified = 0 };
    g_present_shm_hook = hook_shm_concurrent_resize;
    attach_and_commit(cidx, 10, 301);
    g_present_shm_hook = NULL;
    drain_client_out(cidx, peer);
    assert(g_shm_resize.verified == 1);
    assert(g_clients[cidx].dead == 0);
    assert(find_ev(301, 0) >= 0);

    /* 3(a2). detach_gen race abort on SHM present must NOT trigger SIGBUS disconnect (rc == -2 != -1) */
    clear_evs();
    memset(&g_detach_race, 0, sizeof(g_detach_race));
    g_detach_race.win_id = wid;
    g_present_shm_hook = hook_shm_detach_race;
    attach_and_commit(cidx, 10, 301);
    g_present_shm_hook = NULL;
    assert(g_detach_race.spawned == 1);
    pthread_join(g_detach_race.th, NULL);
    drain_client_out(cidx, peer);
    assert(g_clients[cidx].dead == 0); /* WLGPU_PRESENT_ABORTED (-2) is NOT SIGBUS (-1)! */
    assert(find_ev(301, 0) >= 0);     /* Clean wl_buffer.release */

    /* 4(c). geom_gen resync after in-flight resize */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    run_server_pending_ops();
    create_dmabuf(cidx, 7, 103, 203, 1280, 720);
    g_geom_race = (struct geom_race_ctx){ .win_id = wid, .nw = &fake_nw1, .triggered = 0 };
    g_present_try_hook = hook_dmabuf_inflight_resize;
    attach_and_commit(cidx, 10, 203);
    g_present_try_hook = NULL;
    assert(g_geom_race.triggered == 1);
    assert(win->needs_resync == 1); /* Detected geom_gen != snap_geom after unlock! */

    g_last_rect_dw = g_last_rect_dh = 0;
    int sr_before = g_cnt_set_rect;
    run_server_pending_ops();
    assert(g_cnt_set_rect > sr_before);
    assert(g_last_rect_gw == win->gpu);
    assert(g_last_rect_dw == 1280 && g_last_rect_dh == 720 && g_last_rect_vis == 1);
    assert(win->needs_resync == 0);

    /* 5(d). UI-thread nativeAttachSurface / nativeDetachSurface / nativeDismissPopups */
    /* Detach window first so subsurface & popup buffers stay cached/held until re-attach */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, wid);
    assert(win->nw == NULL);

    /* Create synced subsurface (id 41, surf 40) with cached SHM buffer */
    send_u32_1(cidx, 3, 0, 40);         /* create_surface(40) */
    send_u32_3(cidx, 6, 1, 41, 40, 10); /* get_subsurface(41, 40, parent=10) */
    attach_and_commit(cidx, 40, 301);   /* cached on synced sub */
    send_req(cidx, 10, 6, NULL);        /* parent commit -> sub cached until host nw attaches */

    /* Create grabbed popup (surf 50, xdg 51, popup 53) with held SHM buffer */
    send_u32_1(cidx, 3, 0, 50);         /* create_surface(50) */
    send_u32_2(cidx, 5, 2, 51, 50);     /* get_xdg_surface(51, 50) */
    send_u32_1(cidx, 5, 1, 52);         /* create_positioner(52) */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 200); mb_i32(&pm, 100);
        send_req(cidx, 52, 1, &pm);     /* positioner.set_size(200, 100) */
    }
    send_u32_3(cidx, 51, 2, 53, 11, 52); /* get_popup(53, parent=11, pos=52) */
    send_u32_2(cidx, 53, 1, 0, 1);       /* grab */
    send_req(cidx, 50, 6, NULL);         /* map popup */
    attach_and_commit(cidx, 50, 301);    /* held until parent window nw attaches */

    struct wl_surf *pop_surf = surf_get(&g_clients[cidx], 50);
    assert(pop_surf && pop_surf->popup_idx >= 0);
    struct wl_popup *pop = &g_popups[pop_surf->popup_idx];
    assert(pop->has_held == 1 && pop->grabbed == 1);

    /* Attach parent window surface from UI thread: ZERO present/set_rect calls allowed! */
    int p_before = g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm;
    sr_before = g_cnt_set_rect;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm == p_before);
    assert(g_cnt_set_rect == sr_before);
    assert(win->needs_attach_flush == 1 && win->needs_resync == 1);
    assert(pop->needs_attach_flush == 1 && pop->needs_resync == 1 && pop->has_held == 1);

    /* Server loop drains attach flush + resync off UI thread (all asserting g_lock unlocked!) */
    int shm_before = g_cnt_present_shm;
    run_server_pending_ops();
    assert(g_cnt_present_shm == shm_before + 2); /* Both popup held buf AND subsurface cached buf presented! */
    assert(pop->has_held == 0 && pop->gpu != NULL);
    struct wl_surf *sub_surf = surf_get(&g_clients[cidx], 40);
    assert(sub_surf && sub_surf->sub_layer != NULL);

    /* Window surface swap nw1 -> nw2 detaches win->gpu, sub_layer, and unified parent-SC pop->gpu outside g_lock */
    detach_before = g_cnt_detach;
    p_before = g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm;
    sr_before = g_cnt_set_rect;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, wid, (jobject)&fake_nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_detach == detach_before + 3); /* win->gpu + sub_layer + parent-SC pop->gpu detached outside g_lock */
    assert(g_cnt_present_rect + g_cnt_present_try + g_cnt_present_shm == p_before);
    assert(g_cnt_set_rect == sr_before);

    /* nativeDismissPopups detaches popup outside g_lock */
    detach_before = g_cnt_detach;
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasGrabbedPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasGrabbedPopups(&g_mock_env, g_cls, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(&g_mock_env, g_cls, wid) == JNI_TRUE);
    assert(pop->done_sent == 1);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasGrabbedPopups(&g_mock_env, g_cls, wid) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeHasGrabbedPopups(&g_mock_env, g_cls, 0) == JNI_FALSE);
    assert(g_cnt_detach > detach_before);

    /* 6. add_pending_rel overflow (128 full) unlocks g_lock around poll + close */
    {
        int pipes[MAX_PENDING_RELS][2];
        struct shm_buf dummy_buf;
        memset(&dummy_buf, 0, sizeof(dummy_buf));
        dummy_buf.refs = 1;
        pthread_mutex_lock(&g_lock);
        assert(g_nrels == 0);
        for (int i = 0; i < MAX_PENDING_RELS; i++) {
            assert(pipe(pipes[i]) == 0);
            assert(add_pending_rel(pipes[i][0], -1, 0, &dummy_buf) == 1);
        }
        assert(g_nrels == MAX_PENDING_RELS);

        int ov_pipe[2];
        assert(pipe(ov_pipe) == 0);
        struct overflow_ctx octx = { .write_fd = ov_pipe[1], .acquired_glock = 0 };
        pthread_t wth;
        assert(pthread_create(&wth, NULL, overflow_waker_thread, &octx) == 0);
        /* Blocks in poll(ov_pipe[0], 200ms) with g_lock UNLOCKED until wth acquires g_lock & writes! */
        int added = add_pending_rel(ov_pipe[0], -1, 0, &dummy_buf);
        pthread_mutex_unlock(&g_lock);
        pthread_join(wth, NULL);
        assert(added == 0);
        assert(octx.acquired_glock == 1);
        close(ov_pipe[1]);

        /* Clean up 128 pending_rels */
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < g_nrels; i++) {
            close(g_rels[i].fd);
            close(pipes[i][1]);
            dummy_buf.refs--;
        }
        g_nrels = 0;
        pthread_mutex_unlock(&g_lock);
        assert(dummy_buf.refs == 1);
    }

    /* 7b. Per-window refresh_hz propagation across toplevel dmabuf, mailbox drain, toplevel SHM, subsurface dmabuf, and out-of-range fallback */
    {
        /* Default (refresh_hz == 0) falls back to g_disp_refresh_mhz / 1000.0f (60 Hz) */
        assert(win->refresh_hz == 0.0f);
        g_last_present_hz = 0.0f;
        g_stub_present_try_rc = 1;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 60.0f);

        /* Toplevel dmabuf direct commit */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 144.0f);
        assert(win->refresh_hz == 144.0f);
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 144.0f);

        /* Mailbox drain */
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(cidx, 10, 201);
        drain_client_out(cidx, peer);
        assert(win->mb_buf != NULL && win->mb_buf_id == 201);
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 120.0f);
        g_stub_present_try_rc = 1;
        g_last_present_hz = 0.0f;
        run_server_pending_ops();
        drain_client_out(cidx, peer);
        assert(win->mb_buf == NULL);
        assert(g_last_present_hz == 120.0f);

        /* Toplevel SHM */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 90.0f);
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 301);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 90.0f);

        /* Subsurface dmabuf (non-blocking mailbox present_try path) */
        Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 165.0f);
        g_last_present_hz = 0.0f;
        int pt_before = g_cnt_present_try;
        attach_and_commit(cidx, 40, 200); /* cached on synced subsurface 40 */
        send_req(cidx, 10, 6, NULL);      /* parent commit flushes subsurface dmabuf */
        drain_client_out(cidx, peer);
        assert(g_cnt_present_try == pt_before + 1);
        assert(g_last_present_hz == 165.0f);

        /* Out-of-range / NaN / Inf values reset win->refresh_hz to 0 and fall back to g_disp_refresh_mhz */
        float bad_vals[] = { 0.0f, -60.0f, 23.9f, 480.1f, strtof("nan", NULL), strtof("inf", NULL) };
        for (size_t bi = 0; bi < sizeof(bad_vals) / sizeof(bad_vals[0]); bi++) {
            Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, 144.0f);
            assert(win->refresh_hz == 144.0f);
            Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(&g_mock_env, g_cls, wid, bad_vals[bi]);
            assert(win->refresh_hz == 0.0f);
        }
        g_last_present_hz = 0.0f;
        attach_and_commit(cidx, 10, 200);
        drain_client_out(cidx, peer);
        assert(g_last_present_hz == 60.0f);
    }

    /* 8. Deferred wlgpu_win_destroy & wlgpu_free_dmabuf: NEVER called under g_lock, drained outside g_lock */
    int des_before = g_cnt_destroy;
    int free_before = g_cnt_free_dmabuf;
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    /* Still holding g_lock: destroy/free MUST have been deferred! */
    assert(g_cnt_destroy == des_before);
    assert(g_cnt_free_dmabuf == free_before);
    pthread_mutex_unlock(&g_lock);

    drain_deferred_gpu_work();
    assert(g_cnt_destroy == des_before + 3);      /* win->gpu + sub_layer + pop->gpu */
    assert(g_cnt_free_dmabuf == free_before + 4); /* 4 imported dmabufs */
    assert(g_live_gws == 0);
    assert(g_live_gbufs == 0);
    assert(g_nsub_mbs == 0);

    /* 8b. Subsurface mailbox teardown paths (P0) & concurrent detach during WLGPU_PRESENT_BUSY (P2) */
    {
        int peer2 = -1;
        int c2 = setup_client(0, &peer2);
        send_u32_1(c2, 1, 1, 2);
        send_bind(c2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
        send_bind(c2, 2, G_XDG_BASE,   "xdg_wm_base", 3, 5);
        send_bind(c2, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
        send_bind(c2, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);

        send_u32_1(c2, 3, 0, 10);
        send_u32_2(c2, 5, 2, 11, 10);
        send_u32_1(c2, 11, 1, 12);
        send_req(c2, 10, 6, NULL);

        struct wl_surf *root2 = surf_get(&g_clients[c2], 10);
        assert(root2 && root2->win_idx >= 0);
        struct wl_win *win2 = &g_wins[root2->win_idx];
        int wid2 = win2->win_id;
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_mock_env, g_cls, wid2, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
        run_server_pending_ops();

        /* 8b-1: Subsurface coalescing releases overwritten DMA1 immediately & DMA2 on drain (zero extra present_try) */
        create_dmabuf(c2, 7, 100, 200, 64, 64);
        create_dmabuf(c2, 7, 101, 201, 64, 64);
        send_u32_1(c2, 3, 0, 30);          /* SUB_S = 30 */
        send_u32_3(c2, 6, 1, 31, 30, 10);  /* SUB_O = 31 */
        send_req(c2, 31, 5, NULL);         /* set_desync */
        send_req(c2, 10, 6, NULL);         /* commit parent */

        drain_client_out(c2, peer2);
        clear_evs();
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        int pt0 = g_cnt_present_try;
        attach_and_commit(c2, 30, 200);
        drain_client_out(c2, peer2);
        assert(g_cnt_present_try == pt0 + 1);
        assert(g_nsub_mbs == 1);
        assert(find_ev(200, 0) < 0);

        clear_evs();
        attach_and_commit(c2, 30, 201);    /* coalesces inside g_lock */
        drain_client_out(c2, peer2);
        assert(g_cnt_present_try == pt0 + 1);
        assert(g_nsub_mbs == 1);
        assert(find_ev(200, 0) >= 0);      /* overwritten DMA1 released */
        assert(find_ev(201, 0) < 0);

        clear_evs();
        g_stub_present_try_rc = 1;
        run_server_pending_ops();
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 0);
        assert(find_ev(201, 0) >= 0);      /* drained DMA2 released */

        /* 8b-2 (path a): Destroy subsurface wl_surface BEFORE wl_subsurface while holding active mb_buf */
        clear_evs();
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(c2, 30, 200);
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 1);
        assert(find_ev(200, 0) < 0);

        clear_evs();
        send_req(c2, 30, 0, NULL);         /* wl_surface.destroy(30) BEFORE wl_subsurface.destroy(31) */
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 0);
        assert(find_ev(200, 0) >= 0);      /* wl_buffer.release emitted immediately */
        {
            struct wl_obj *so = obj_get(&g_clients[c2], 31);
            assert(so && so->type == OBJ_SUBSURFACE && so->ptr);
            assert(((struct wl_sub *)so->ptr)->mb_buf == NULL);
        }
        send_req(c2, 31, 0, NULL);         /* wl_subsurface.destroy(31): idempotent */
        send_req(c2, 200, 0, NULL);        /* wl_buffer.destroy(200) */
        send_req(c2, 201, 0, NULL);        /* wl_buffer.destroy(201) */
        drain_deferred_gpu_work();
        assert(g_nsub_mbs == 0);
        assert(g_live_gbufs == 0);

        /* 8b-3 (path b): Destroy intermediate parent subsurface wl_surface whose children (c_stack & p_stack) hold mb_buf */
        create_dmabuf(c2, 7, 102, 202, 64, 64);
        create_dmabuf(c2, 7, 103, 203, 64, 64);
        send_u32_1(c2, 3, 0, 40);          /* MID_S = 40 */
        send_u32_3(c2, 6, 1, 41, 40, 10);  /* MID_O = 41 -> parent toplevel 10 */
        send_req(c2, 41, 5, NULL);         /* set_desync */
        send_u32_1(c2, 3, 0, 42);          /* CHILD_S = 42 (committed into MID_S->c_stack & p_stack) */
        send_u32_3(c2, 6, 1, 43, 42, 40);  /* CHILD_O = 43 -> parent MID_S */
        send_req(c2, 43, 5, NULL);         /* set_desync */
        send_req(c2, 10, 6, NULL);         /* commit toplevel */
        send_req(c2, 40, 6, NULL);         /* commit MID_S so CHILD_S is in c_stack */

        /* PCHILD_S = 44 stays ONLY in MID_S->p_stack (MID_S not committed again) */
        send_u32_1(c2, 3, 0, 44);
        send_u32_3(c2, 6, 1, 45, 44, 40);
        send_req(c2, 45, 5, NULL);         /* set_desync */

        drain_client_out(c2, peer2);
        clear_evs();
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(c2, 42, 202);    /* CHILD_S holds DMA 202 in mb_buf */
        attach_and_commit(c2, 44, 203);    /* PCHILD_S holds DMA 203 in mb_buf */
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 2);
        assert(find_ev(202, 0) < 0 && find_ev(203, 0) < 0);

        clear_evs();
        send_req(c2, 40, 0, NULL);         /* destroy intermediate parent wl_surface(40) */
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 0);
        assert(find_ev(202, 0) >= 0);      /* CHILD_S mb_buf released immediately */
        assert(find_ev(203, 0) >= 0);      /* PCHILD_S mb_buf released immediately */
        assert(surf_get(&g_clients[c2], 42)->sub->mb_buf == NULL);
        assert(surf_get(&g_clients[c2], 44)->sub->mb_buf == NULL);

        send_req(c2, 45, 0, NULL); send_req(c2, 44, 0, NULL);
        send_req(c2, 43, 0, NULL); send_req(c2, 42, 0, NULL);
        send_req(c2, 41, 0, NULL);
        send_req(c2, 202, 0, NULL); send_req(c2, 203, 0, NULL);
        drain_deferred_gpu_work();
        assert(g_nsub_mbs == 0);
        assert(g_live_gbufs == 0);

        /* 8b-4 (P2): Concurrent nativeDetachSurface during WLGPU_PRESENT_BUSY in present_sub_buffer() & drain_sub_mailboxes() */
        create_dmabuf(c2, 7, 104, 204, 64, 64);
        send_u32_1(c2, 3, 0, 50);          /* SUB_D = 50 */
        send_u32_3(c2, 6, 1, 51, 50, 10);  /* SUB_DO = 51 */
        send_req(c2, 51, 5, NULL);         /* set_desync */
        send_req(c2, 10, 6, NULL);         /* commit parent */

        /* 8b-4a: present_sub_buffer() gets WLGPU_PRESENT_BUSY while UI thread detaches win2->nw */
        drain_client_out(c2, peer2);
        clear_evs();
        memset(&g_detach_race, 0, sizeof(g_detach_race));
        g_detach_race.win_id = wid2;
        g_present_try_hook = hook_sub_busy_detach_race;
        attach_and_commit(c2, 50, 204);
        g_present_try_hook = NULL;
        assert(g_detach_race.spawned == 1);
        pthread_join(g_detach_race.th, NULL);
        drain_client_out(c2, peer2);
        assert(win2->nw == NULL);
        assert(surf_get(&g_clients[c2], 50)->sub->mb_buf == NULL);
        assert(g_nsub_mbs == 0);
        assert(find_ev(204, 0) >= 0);      /* wl_buffer.release emitted instead of stalling in mailbox */

        /* 8b-4b: drain_sub_mailboxes() gets WLGPU_PRESENT_BUSY while UI thread detaches win2->nw */
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_mock_env, g_cls, wid2, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
        run_server_pending_ops();
        drain_client_out(c2, peer2);
        clear_evs();
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(c2, 50, 204);
        drain_client_out(c2, peer2);
        assert(g_nsub_mbs == 1);
        assert(surf_get(&g_clients[c2], 50)->sub->mb_buf != NULL);
        assert(find_ev(204, 0) < 0);

        clear_evs();
        memset(&g_detach_race, 0, sizeof(g_detach_race));
        g_detach_race.win_id = wid2;
        g_present_try_hook = hook_sub_busy_detach_race;
        run_server_pending_ops();
        g_present_try_hook = NULL;
        assert(g_detach_race.spawned == 1);
        pthread_join(g_detach_race.th, NULL);
        drain_client_out(c2, peer2);
        assert(win2->nw == NULL);
        assert(surf_get(&g_clients[c2], 50)->sub->mb_buf == NULL);
        assert(g_nsub_mbs == 0);
        assert(find_ev(204, 0) >= 0);      /* wl_buffer.release emitted & flushed */

        /* 8b-5 (path c1): Disconnect client (client_destroy) while subsurface holds active mb_buf */
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_mock_env, g_cls, wid2, (jobject)&fake_nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
        run_server_pending_ops();
        g_stub_present_try_rc = WLGPU_PRESENT_BUSY;
        attach_and_commit(c2, 50, 204);
        assert(g_nsub_mbs == 1);
        assert(g_live_gbufs == 1);

        pthread_mutex_lock(&g_lock);
        client_destroy(c2);
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        drain_cbs(&g_mock_env);
        close(peer2);
        assert(g_nsub_mbs == 0);
        assert(g_live_gws == 0);
        assert(g_live_gbufs == 0);

        /* 8b-6 (path c2): Direct client_destroy() OBJ_SUBSURFACE cleanup (both oid orders, no wl_win) */
        int peer3 = -1;
        int c3 = setup_client(0, &peer3);
        send_u32_1(c3, 1, 1, 2);
        send_bind(c3, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
        send_bind(c3, 2, G_SUBCOMP,    "wl_subcompositor", 1, 6);
        send_bind(c3, 2, G_DMABUF,     "zwp_linux_dmabuf_v1", 3, 7);

        /* Order 1: OBJ_BUFFER (15) < OBJ_SUBSURFACE (25) */
        create_dmabuf(c3, 7, 14, 15, 64, 64);
        send_u32_1(c3, 3, 0, 20);
        send_u32_1(c3, 3, 0, 21);
        send_u32_3(c3, 6, 1, 25, 21, 20);

        /* Order 2: OBJ_SUBSURFACE (35) < OBJ_BUFFER (45) */
        send_u32_1(c3, 3, 0, 30);
        send_u32_1(c3, 3, 0, 31);
        send_u32_3(c3, 6, 1, 35, 31, 30);
        create_dmabuf(c3, 7, 44, 45, 64, 64);

        pthread_mutex_lock(&g_lock);
        struct wl_sub *sub_a = (struct wl_sub *)obj_get(&g_clients[c3], 25)->ptr;
        struct shm_buf *buf_a = (struct shm_buf *)obj_get(&g_clients[c3], 15)->ptr;
        sub_a->mb_buf = buf_a; buf_a->refs++; sub_a->mb_buf_id = 15; g_nsub_mbs++;

        struct wl_sub *sub_b = (struct wl_sub *)obj_get(&g_clients[c3], 35)->ptr;
        struct shm_buf *buf_b = (struct shm_buf *)obj_get(&g_clients[c3], 45)->ptr;
        sub_b->mb_buf = buf_b; buf_b->refs++; sub_b->mb_buf_id = 45; g_nsub_mbs++;
        assert(g_nsub_mbs == 2);

        client_destroy(c3);
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        drain_cbs(&g_mock_env);
        close(peer3);
        assert(g_nsub_mbs == 0);
        assert(g_live_gws == 0);
        assert(g_live_gbufs == 0);
        g_stub_present_try_rc = 1;
    }

    /* 9. drain_cbs() >16 burst path preserves exact FIFO order outside g_lock + MAX_CBS overflow safety */
    {
        drain_cbs(&g_mock_env);
        g_cb_vsync_cnt = 0;
        g_cb_record_vsync = 1;

        pthread_mutex_lock(&g_lock);
        for (int i = 1; i <= 40; i++) queue_cb(CB_VSYNC, i, NULL, NULL);
        assert(g_ncbs == 40);
        pthread_mutex_unlock(&g_lock);

        drain_cbs(&g_mock_env);
        assert(g_ncbs == 0);
        assert(g_cb_vsync_cnt == 40);
        for (int i = 0; i < 40; i++) assert(g_cb_vsync_log[i] == i + 1);

        g_cb_vsync_cnt = 0;
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_CBS + 5; i++) queue_cb(CB_VSYNC, 100 + i, NULL, NULL);
        assert(g_ncbs == MAX_CBS);
        pthread_mutex_unlock(&g_lock);

        drain_cbs(&g_mock_env);
        assert(g_ncbs == 0);
        assert(g_cb_vsync_cnt == MAX_CBS);
        for (int i = 0; i < MAX_CBS; i++) assert(g_cb_vsync_log[i] == 100 + i);
        g_cb_record_vsync = 0;
    }

    /* 10. nativeInitGpu / nativeProbeSystemVulkan / nativeStart g_lock decoupling & reuse */
    {
        int sh_before = g_wl_gpu.cnt_shutdown;
        int it_before = g_wl_gpu.cnt_init_target;
        int pr_before = g_wl_gpu.cnt_probe_sysvk;

        /* nativeInitGpu shuts down existing GPU and initializes target OUTSIDE g_lock */
        g_wl_gpu.available = 1;
        g_wl_gpu.init_target_fail = 0;
        assert(Java_today_honkai_oronix_WaylandServer_nativeInitGpu(
            &g_mock_env, g_cls, (jstring)"/fake/libvulkan_panfrost.so", WLGPU_TARGET_CUSTOM_ICD) == JNI_TRUE);
        assert(g_wl_gpu.cnt_shutdown == sh_before + 1);
        assert(g_wl_gpu.cnt_init_target == it_before + 1);
        assert(g_wl_gpu.last_init_target_mode == WLGPU_TARGET_CUSTOM_ICD);
        assert(strcmp(g_wl_gpu.last_init_path, "/fake/libvulkan_panfrost.so") == 0);
        assert(wlgpu_available() == 1);

        /* Switch target to SYSVK: shuts down previous first, initializes SYSVK outside g_lock */
        assert(Java_today_honkai_oronix_WaylandServer_nativeInitGpu(
            &g_mock_env, g_cls, NULL, WLGPU_TARGET_SYSVK) == JNI_TRUE);
        assert(g_wl_gpu.cnt_shutdown == sh_before + 2);
        assert(g_wl_gpu.cnt_init_target == it_before + 2);
        assert(g_wl_gpu.last_init_target_mode == WLGPU_TARGET_SYSVK);
        assert(wlgpu_driver_mode() == WLGPU_MODE_SYSVK);

        /* nativeProbeSystemVulkan runs outside g_lock */
        jstring pstr = Java_today_honkai_oronix_WaylandServer_nativeProbeSystemVulkan(&g_mock_env, g_cls);
        assert(pstr != NULL && strncmp((const char *)pstr, "dev=", 4) == 0);
        assert(g_wl_gpu.cnt_probe_sysvk == pr_before + 1);

        /* nativeStart with legacyTurnipPath==NULL reuses pre-initialized GPU (zero extra init/shutdown) */
        char tmp_dir[] = "/tmp/oronix-glock-test-XXXXXX";
        assert(mkdtemp(tmp_dir) != NULL);
        char sock_path[256];
        snprintf(sock_path, sizeof(sock_path), "%s/wl.sock", tmp_dir);
        int init_before_start = g_wl_gpu.cnt_init;
        int sh_before_start = g_wl_gpu.cnt_shutdown;
        assert(Java_today_honkai_oronix_WaylandServer_nativeStart(
            &g_mock_env, g_cls, (jstring)sock_path, 1920, 1080, 240, 150, 120, 60000, NULL) == JNI_TRUE);
        assert(g_wl_gpu.cnt_init == init_before_start);
        assert(g_wl_gpu.cnt_shutdown == sh_before_start);
        assert(wlgpu_available() == 1 && wlgpu_driver_mode() == WLGPU_MODE_SYSVK);

        /* g_running == 1 guard rejects nativeInitGpu without touching active GPU */
        int it_running = g_wl_gpu.cnt_init_target;
        int sh_running = g_wl_gpu.cnt_shutdown;
        assert(Java_today_honkai_oronix_WaylandServer_nativeInitGpu(
            &g_mock_env, g_cls, NULL, WLGPU_TARGET_SYSVK) == JNI_FALSE);
        assert(g_wl_gpu.cnt_init_target == it_running);
        assert(g_wl_gpu.cnt_shutdown == sh_running);

        /* nativeProbeSystemVulkan never blocks on g_lock even while another thread holds g_lock */
        g_wl_gpu.check_glock_unlocked = 0;
        pthread_mutex_lock(&g_lock);
        pstr = Java_today_honkai_oronix_WaylandServer_nativeProbeSystemVulkan(&g_mock_env, g_cls);
        assert(pstr != NULL && strncmp((const char *)pstr, "dev=", 4) == 0);
        pthread_mutex_unlock(&g_lock);
        g_wl_gpu.check_glock_unlocked = 1;

        /* nativeStop cleans up outside g_lock */
        Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, g_cls);
        assert(g_wl_gpu.cnt_shutdown == sh_running + 1);
        assert(wlgpu_available() == 0);

        /* nativeStart failure shuts down pre-initialized GPU outside g_lock */
        assert(Java_today_honkai_oronix_WaylandServer_nativeInitGpu(
            &g_mock_env, g_cls, NULL, WLGPU_TARGET_SYSVK) == JNI_TRUE);
        assert(wlgpu_available() == 1);
        int sh_fail_before = g_wl_gpu.cnt_shutdown;
        assert(Java_today_honkai_oronix_WaylandServer_nativeStart(
            &g_mock_env, g_cls, (jstring)"/nonexistent-oronix-dir-999/wl.sock",
            1920, 1080, 240, 150, 120, 60000, NULL) == JNI_FALSE);
        assert(g_wl_gpu.cnt_shutdown == sh_fail_before + 1);
        assert(wlgpu_available() == 0);

        /* Legacy nativeStart with non-NULL turnip path calls wlgpu_init outside g_lock */
        int init_legacy_before = g_wl_gpu.cnt_init;
        assert(Java_today_honkai_oronix_WaylandServer_nativeStart(
            &g_mock_env, g_cls, (jstring)sock_path, 1920, 1080, 240, 150, 120, 60000,
            (jstring)"/fake/libvulkan_freedreno.so") == JNI_TRUE);
        assert(g_wl_gpu.cnt_init == init_legacy_before + 1);
        assert(strcmp(g_wl_gpu.last_init_path, "/fake/libvulkan_freedreno.so") == 0);
        Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, g_cls);
        rmdir(tmp_dir);
    }

    close(shm_fd);
    close(peer);

    printf("ALL wl_glock_decouple tests passed! (import=%d free=%d present_try=%d present_shm=%d set_rect=%d detach=%d destroy=%d)\n",
           g_cnt_import, g_cnt_free_dmabuf, g_cnt_present_try, g_cnt_present_shm,
           g_cnt_set_rect, g_cnt_detach, g_cnt_destroy);
    return 0;
}
