/*
 * Host unit test for Wave B1c Zero-Overhead Real-Time GPU/FPS HUD:
 * zero-write when disabled, dmabuf immediate + mailbox coalesce/drain + ABORTED/BUSY excluded,
 * non-sticky mode switches (DMABUF -> SC_SHM -> DMABUF), subsurface dmabuf/SC-SHM
 * counted & popup/popup-subsurface excluded, wlgpu_has_sync_fd() bitmask states,
 * trylock busy returning -1L without blocking, invalid/destroyed winId returning 0L,
 * slot reuse zeroing, 0->1 mode clear, and nativeStop() disable.
 */
#include "wl_test_harness.h"
#include <assert.h>

/* --- Bitfield decode helpers mirroring HudLogic.java --- */
static uint32_t unpack_top_frames(jlong p) { return (uint32_t)((uint64_t)p & 0xFFFFFFULL); }
static uint32_t unpack_sub_frames(jlong p) { return (uint32_t)(((uint64_t)p >> 24) & 0xFFFFFFULL); }
static uint32_t unpack_top_mode(jlong p)   { return (uint32_t)(((uint64_t)p >> 48) & 3ULL); }
static uint32_t unpack_sub_mode(jlong p)   { return (uint32_t)(((uint64_t)p >> 50) & 3ULL); }
static uint32_t unpack_drv_mode(jlong p)   { return (uint32_t)(((uint64_t)p >> 59) & 7ULL); }
static int unpack_bit(jlong p, int bit)    { return (((uint64_t)p >> bit) & 1ULL) != 0; }

#define g_mock_env g_wl_jni_env
#define send_req wl_test_send_req
#define send_u32_1 wl_test_send_u32_1
#define send_u32_2 wl_test_send_u32_2
#define send_u32_3 wl_test_send_u32_3
#define send_bind wl_test_send_bind
#define setup_client wl_test_setup_client
#define teardown_client wl_test_teardown_client
#define run_pending_ops wl_test_run_pending

static void create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                          uint32_t w, uint32_t h) {
    wl_test_create_dmabuf(cidx, dmabuf_oid, params_id, buf_id, w, h, 0x34325258U, 1, 1);
}

static void create_shm_buf(int cidx, uint32_t shm_oid, uint32_t pool_id, uint32_t buf_id,
                           uint32_t w, uint32_t h) {
    wl_test_create_shm_buf(cidx, shm_oid, pool_id, buf_id, w, h, 1, 0, 1, 1);
}

static void attach_and_commit(int cidx, uint32_t surf_id, uint32_t buf_id) {
    wl_test_attach_commit(cidx, surf_id, buf_id, 0, 0, 1);
}

/* --- Simulated 3-slot busy counter for uncapped pipelining + mailbox coalescing HUD test --- */
static int g_sim_busy_slots = 0;

static int hook_sim_busy_pipeline(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd) {
    (void)gw; (void)expected_gen; (void)out_done_fd;
    if (g_wl_gpu.last_max_busy > 0 && g_sim_busy_slots >= g_wl_gpu.last_max_busy) {
        return WLGPU_PRESENT_BUSY;
    }
    g_sim_busy_slots++;
    return 1;
}

/* --- Helper thread for trylock busy test --- */
struct lock_hold_ctx {
    int locked;
    int release;
};

static void *hold_glock_thread(void *arg) {
    struct lock_hold_ctx *ctx = (struct lock_hold_ctx *)arg;
    pthread_mutex_lock(&g_lock);
    __atomic_store_n(&ctx->locked, 1, __ATOMIC_RELEASE);
    while (!__atomic_load_n(&ctx->release, __ATOMIC_ACQUIRE)) {
        usleep(500);
    }
    pthread_mutex_unlock(&g_lock);
    return NULL;
}

int main(void) {
    wl_test_gpu_enable_mock(1);
    g_wl_gpu.has_ubwc = 1;
    g_wl_gpu.sync_fd_flags = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;
    wl_test_jni_reset();
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;

    int peer_fd = -1;
    int cidx = setup_client(0, &peer_fd);

    /* Bind core globals */
    const uint32_t REG = 2, COMP = 3, SHM = 4, XDG = 5, SUBC = 6, DMABUF = 7;
    send_u32_1(cidx, 1, 1, REG); /* wl_display.get_registry */
    send_bind(cidx, REG, G_COMPOSITOR, "wl_compositor", 4, COMP);
    send_bind(cidx, REG, G_SHM, "wl_shm", 1, SHM);
    send_bind(cidx, REG, G_XDG_BASE, "xdg_wm_base", 3, XDG);
    send_bind(cidx, REG, G_SUBCOMP, "wl_subcompositor", 1, SUBC);
    send_bind(cidx, REG, G_DMABUF, "zwp_linux_dmabuf_v1", 3, DMABUF);

    /* Create toplevel window */
    const uint32_t SURF = 10, XSURF = 11, TL = 12;
    send_u32_1(cidx, COMP, 0, SURF);
    send_u32_2(cidx, XDG, 2, XSURF, SURF);
    send_u32_1(cidx, XSURF, 1, TL);
    send_req(cidx, SURF, 6, NULL); /* initial map commit */

    struct wl_surf *root = surf_get(&g_clients[cidx], SURF);
    assert(root && root->win_idx == 0);
    struct wl_win *w = &g_wins[0];
    int win_id = w->win_id;
    assert(win_id > 0);

    ANativeWindow fake_nw = { .dummy = 1 };
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, win_id, (jobject)&fake_nw, 1920, 1080, 1920, 1080, 120, 0) == JNI_TRUE);

    /* Create reusable buffers (dmabuf & shm) */
    const uint32_t DMA1 = 20, DMA2 = 21, SHM1 = 22;
    create_dmabuf(cidx, DMABUF, 100, DMA1, 64, 64);
    create_dmabuf(cidx, DMABUF, 101, DMA2, 64, 64);
    create_shm_buf(cidx, SHM, 102, SHM1, 64, 64);

    /* Create desynchronized subsurface on toplevel */
    const uint32_t SUB_SURF = 30, SUB_OBJ = 31;
    send_u32_1(cidx, COMP, 0, SUB_SURF);
    send_u32_3(cidx, SUBC, 1, SUB_OBJ, SUB_SURF, SURF);
    send_req(cidx, SUB_OBJ, 5, NULL); /* wl_subsurface.set_desync */
    send_req(cidx, SURF, 6, NULL);    /* commit parent so stack is active */

    /* === TEST 1: Zero-write when disabled === */
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);
    attach_and_commit(cidx, SURF, DMA1);     /* immediate dmabuf */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA2);     /* queued in mailbox */
    g_wl_gpu.present_try_rc = 1;
    run_pending_ops();                       /* mailbox drain */
    attach_and_commit(cidx, SURF, SHM1);     /* SC_SHM */
    attach_and_commit(cidx, SUB_SURF, DMA1); /* subsurface dmabuf */
    attach_and_commit(cidx, SUB_SURF, SHM1); /* subsurface SC_SHM */

    assert(w->hud_top_frames == 0U);
    assert(w->hud_sub_frames == 0U);
    assert(w->hud_mode_flags == 0U);
    jlong st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(st > 0);
    assert(unpack_top_frames(st) == 0U);
    assert(unpack_sub_frames(st) == 0U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_bit(st, 58) == 0);
    assert(unpack_bit(st, 62) == 1);
    assert(unpack_bit(st, 63) == 0);

    /* === TEST 2: Enable HUD (0->1) + dmabuf immediate + mailbox coalesce/drain + BUSY/ABORTED/set_rect excluded === */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 1);

    /* 2 immediate dmabuf presents */
    attach_and_commit(cidx, SURF, DMA1);
    attach_and_commit(cidx, SURF, DMA2);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* BUSY enters mailbox + second frame coalesces in mailbox: neither counted */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA1);
    attach_and_commit(cidx, SURF, DMA2);
    assert(w->mb_buf != NULL);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Mailbox drain returning ABORTED: NOT counted */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_ABORTED;
    g_wl_gpu.present_rect_rc = WLGPU_PRESENT_ABORTED;
    run_pending_ops();
    assert(w->mb_buf == NULL);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Immediate dmabuf returning ABORTED: NOT counted */
    attach_and_commit(cidx, SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 2U);

    /* Queue in mailbox via BUSY, then drain with rc == 1 -> counted as DMABUF */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SURF, DMA1);
    assert(w->mb_buf != NULL);
    g_wl_gpu.present_try_rc = 1;
    g_wl_gpu.present_rect_rc = 1;
    run_pending_ops();
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 3U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Uncapped root dmabuf (no wl_surface.frame) pipelines 3 busy slots before coalescing into
     * w->mb_buf, and HUD excludes coalesced overwrites while counting the drained tail frame. */
    wl_test_drain_client_out(cidx, peer_fd);
    wl_test_clear_evs();
    g_sim_busy_slots = 0;
    g_wl_gpu.ops.on_present_rect_try = hook_sim_busy_pipeline;
    int pt_pipe_start = g_wl_gpu.cnt_present_try;
    attach_and_commit(cidx, SURF, DMA1); /* busy 0 -> 1 */
    assert(g_wl_gpu.last_max_busy == 3 && g_sim_busy_slots == 1 && w->mb_buf == NULL);
    attach_and_commit(cidx, SURF, DMA2); /* busy 1 -> 2 */
    assert(g_wl_gpu.last_max_busy == 3 && g_sim_busy_slots == 2 && w->mb_buf == NULL);
    attach_and_commit(cidx, SURF, DMA1); /* busy 2 -> 3 (previously hit SLOT_BUSY at max_busy=2!) */
    assert(g_wl_gpu.last_max_busy == 3 && g_sim_busy_slots == 3 && w->mb_buf == NULL);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);

    /* 4th uncapped frame hits busy==3 -> enters mailbox; 5th coalesces in g_lock (HUD stays 6) */
    wl_test_drain_client_out(cidx, peer_fd);
    wl_test_clear_evs();
    attach_and_commit(cidx, SURF, DMA1); /* busy==3 -> WLGPU_PRESENT_BUSY -> mb_buf = DMA1 */
    assert(g_wl_gpu.cnt_present_try == pt_pipe_start + 4);
    assert(w->mb_buf != NULL && w->mb_buf_id == DMA1);
    wl_test_drain_client_out(cidx, peer_fd);
    assert(wl_test_find_ev(DMA1, 0, 0) < 0);

    wl_test_clear_evs();
    attach_and_commit(cidx, SURF, DMA2); /* coalesces overwrite inside g_lock: zero present_try! */
    assert(g_wl_gpu.cnt_present_try == pt_pipe_start + 4);
    assert(w->mb_buf != NULL && w->mb_buf_id == DMA2);
    wl_test_drain_client_out(cidx, peer_fd);
    assert(wl_test_find_ev(DMA1, 0, 0) >= 0); /* overwritten DMA1 released immediately */
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 6U);      /* coalesced overwrite excluded from HUD */

    /* Simulate on_tx_complete freeing 1 slot (busy 3 -> 2), then drain mailbox -> counts DMA2 */
    g_sim_busy_slots = 2;
    wl_test_clear_evs();
    run_pending_ops();
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_wl_gpu.last_max_busy == 3 && g_sim_busy_slots == 3 && w->mb_buf == NULL);
    assert(wl_test_find_ev(DMA2, 0, 0) >= 0);
    g_wl_gpu.ops.on_present_rect_try = NULL;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 7U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Geometry-only restack (wlgpu_win_set_rect) must NOT count as a frame */
    int sr_before = g_wl_gpu.cnt_set_rect;
    struct msg_buf gm = {.n = 0};
    mb_i32(&gm, 10); mb_i32(&gm, 10); mb_i32(&gm, 800); mb_i32(&gm, 600);
    send_req(cidx, XSURF, 3, &gm); /* xdg_surface.set_window_geometry */
    send_req(cidx, SURF, 6, NULL); /* commit without buffer -> restack_and_sync_tree */
    assert(g_wl_gpu.cnt_set_rect > sr_before);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 7U);

    /* === TEST 3: Non-sticky mode switches (DMABUF -> SC_SHM -> DMABUF) === */
    g_wl_gpu.present_shm_rc = 1;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 8U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_SC_SHM);

    /* SC_SHM ABORTED does not increment */
    g_wl_gpu.present_shm_rc = WLGPU_PRESENT_ABORTED;
    attach_and_commit(cidx, SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 8U);
    g_wl_gpu.present_shm_rc = 1;

    /* Switch back to DMABUF */
    attach_and_commit(cidx, SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 9U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* === TEST 4: Subsurface dmabuf & SC_SHM counted; ABORTED, popup & popup-subsurface excluded === */
    attach_and_commit(cidx, SUB_SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 9U);
    assert(unpack_sub_frames(st) == 1U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_DMABUF);
    assert(unpack_bit(st, 58) == 1);

    /* Subsurface non-sticky switch DMABUF -> SC_SHM */
    attach_and_commit(cidx, SUB_SURF, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 9U);
    assert(unpack_sub_frames(st) == 2U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_SC_SHM);

    /* Subsurface ABORTED excluded (mode stays SC_SHM) */
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_ABORTED;
    attach_and_commit(cidx, SUB_SURF, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_sub_frames(st) == 2U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_SC_SHM);

    /* Subsurface BUSY coalesces in 1-slot mailbox without stealing or double-counting, emits
     * wl_buffer.release for overwritten DMA1 immediately, and releases DMA2 after drain */
    wl_test_drain_client_out(cidx, peer_fd);
    wl_test_clear_evs();
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    attach_and_commit(cidx, SUB_SURF, DMA1);
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_nsub_mbs == 1);
    assert(wl_test_find_ev(DMA1, 0, 0) < 0); /* held in mailbox, not released yet */

    wl_test_clear_evs();
    attach_and_commit(cidx, SUB_SURF, DMA2);
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_nsub_mbs == 1);
    assert(wl_test_find_ev(DMA1, 0, 0) >= 0); /* coalesced/overwritten DMA1 released immediately */
    assert(wl_test_find_ev(DMA2, 0, 0) < 0);  /* DMA2 now held in mailbox */
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_sub_frames(st) == 2U);

    wl_test_clear_evs();
    g_wl_gpu.present_try_rc = 1;
    run_pending_ops();
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_nsub_mbs == 0);
    assert(wl_test_find_ev(DMA2, 0, 0) >= 0); /* DMA2 released after drain_sub_mailboxes() */
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_sub_frames(st) == 3U);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_DMABUF);
    g_wl_gpu.present_rect_rc = 1;

    /* Popup & popup-subsurface excluded */
    const uint32_t POS = 40, POP_SURF = 41, POP_XSURF = 42, POP_OBJ = 43;
    const uint32_t POP_SUB_SURF = 44, POP_SUB_OBJ = 45;
    send_u32_1(cidx, XDG, 1, POS); /* create_positioner */
    {
        struct msg_buf pm = {.n = 0};
        mb_i32(&pm, 200); mb_i32(&pm, 150);
        send_req(cidx, POS, 1, &pm); /* set_size */
        pm.n = 0;
        mb_i32(&pm, 0); mb_i32(&pm, 0); mb_i32(&pm, 100); mb_i32(&pm, 40);
        send_req(cidx, POS, 2, &pm); /* set_anchor_rect */
    }
    send_u32_1(cidx, COMP, 0, POP_SURF);
    send_u32_2(cidx, XDG, 2, POP_XSURF, POP_SURF);
    send_u32_3(cidx, POP_XSURF, 2, POP_OBJ, XSURF, POS); /* get_popup */
    send_req(cidx, POP_SURF, 6, NULL); /* initial map commit */
    struct wl_surf *psurf = surf_get(&g_clients[cidx], POP_SURF);
    assert(psurf && psurf->popup_idx >= 0);

    /* Popup presents dmabuf & SHM via parent SC -> must NOT affect host toplevel counters */
    attach_and_commit(cidx, POP_SURF, DMA1);
    attach_and_commit(cidx, POP_SURF, SHM1);

    /* Desync subsurface parented to popup -> must NOT affect host toplevel counters */
    send_u32_1(cidx, COMP, 0, POP_SUB_SURF);
    send_u32_3(cidx, SUBC, 1, POP_SUB_OBJ, POP_SUB_SURF, POP_SURF);
    send_req(cidx, POP_SUB_OBJ, 5, NULL); /* set_desync */
    send_req(cidx, POP_SURF, 6, NULL);
    attach_and_commit(cidx, POP_SUB_SURF, DMA1);
    attach_and_commit(cidx, POP_SUB_SURF, SHM1);

    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_top_frames(st) == 9U);
    assert(unpack_sub_frames(st) == 3U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_DMABUF);

    /* === TEST 5: wlgpu_has_sync_fd() bitmask states & capability bits === */
    /* 5a. sync_fd = 0 (unsupported) */
    g_wl_gpu.available = 1; g_wl_gpu.has_ubwc = 1;
    g_wl_gpu.sync_fd_flags = 0;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 52) == 1 && unpack_bit(st, 53) == 1 && unpack_bit(st, 57) == 1);
    assert(unpack_bit(st, 54) == 0 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) == 0);

    /* 5b. sync_fd = WLGPU_SYNC_FD_CAP (probing / unknown export state) */
    g_wl_gpu.sync_fd_flags = WLGPU_SYNC_FD_CAP;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5c. sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK */
    g_wl_gpu.sync_fd_flags = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 1 && unpack_bit(st, 56) == 0);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5d. sync_fd = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_POLL_FALLBK */
    g_wl_gpu.sync_fd_flags = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_POLL_FALLBK;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 54) == 1 && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 1);
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 4) != 0);

    /* 5e. GPU unavailable (ASurfaceControl still guaranteed on API 29+) */
    g_wl_gpu.available = 0;
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(unpack_bit(st, 52) == 0 && unpack_bit(st, 53) == 0 && unpack_bit(st, 54) == 0
        && unpack_bit(st, 55) == 0 && unpack_bit(st, 56) == 0 && unpack_bit(st, 57) == 1);
    g_wl_gpu.available = 1;
    g_wl_gpu.sync_fd_flags = WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK;

    /* === TEST 6: trylock busy returns -1L without blocking === */
    struct lock_hold_ctx lctx = { .locked = 0, .release = 0 };
    pthread_t th;
    assert(pthread_create(&th, NULL, hold_glock_thread, &lctx) == 0);
    while (!__atomic_load_n(&lctx.locked, __ATOMIC_ACQUIRE)) usleep(200);
    jlong busy = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id);
    assert(busy == (jlong)-1);
    __atomic_store_n(&lctx.release, 1, __ATOMIC_RELEASE);
    pthread_join(th, NULL);

    /* === TEST 7: Invalid / destroyed winId returns 0L === */
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, 0) == (jlong)0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, -7) == (jlong)0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, 99999) == (jlong)0);

    /* Destroy window 1 -> returns 0L */
    send_req(cidx, TL, 0, NULL); /* xdg_toplevel.destroy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win_id) == (jlong)0);

    /* === TEST 8: Slot reuse zeroing & 0->1 mode clear & nativeStop disable === */
    const uint32_t SURF2 = 60, XSURF2 = 61, TL2 = 62;
    send_u32_1(cidx, COMP, 0, SURF2);
    send_u32_2(cidx, XDG, 2, XSURF2, SURF2);
    send_u32_1(cidx, XSURF2, 1, TL2);
    send_req(cidx, SURF2, 6, NULL);
    struct wl_surf *root2 = surf_get(&g_clients[cidx], SURF2);
    assert(root2 && root2->win_idx == 0); /* reused g_wins[0]! */
    int win2_id = g_wins[0].win_id;
    assert(win2_id != win_id);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(st > 0);
    assert(unpack_top_frames(st) == 0U);
    assert(unpack_sub_frames(st) == 0U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, win2_id, (jobject)&fake_nw, 1920, 1080, 1920, 1080, 120, 0) == JNI_TRUE);
    attach_and_commit(cidx, SURF2, DMA1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U && unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* 1->1 setHudEnabled(true) MUST NOT clear mode bits */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Disable (1->0): commits while disabled do NOT mutate counters or mode bits */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_FALSE);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);
    attach_and_commit(cidx, SURF2, SHM1);
    attach_and_commit(cidx, SURF2, SHM1);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_DMABUF);

    /* Re-enable (0->1): clears stale hud_mode_flags on live windows */
    Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(&g_mock_env, g_cls, JNI_TRUE);
    st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
    assert(unpack_top_frames(st) == 1U);
    assert(unpack_top_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_sub_mode(st) == WL_HUD_MODE_NONE);
    assert(unpack_bit(st, 58) == 0);

    /* === TEST 9: nativeGpuStatus bits 4..10 & HUD bits 59..61 driver mode encoding === */
    {
        /* Unavailable GPU: bits 0..2 = 0, bit 3 = 1 (ASurfaceControl), bits 4..10 = 0 */
        g_wl_gpu.available = 0;
        g_wl_gpu.driver_mode = WLGPU_MODE_PANVK;
        g_wl_gpu.has_drm_mod = 1;
        g_wl_gpu.has_afbc = 1;
        g_wl_gpu.needs_guest_sync = 1;
        g_wl_gpu.has_dmaheap_import = 1;
        jint gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(gs == 8);
        st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
        assert(st > 0 && unpack_bit(st, 62) == 1 && unpack_bit(st, 63) == 0);
        assert(unpack_drv_mode(st) == WLGPU_MODE_NONE);

        /* Available GPU across all frozen 3-bit modes 0..5 (incl. legacy compat mode==0) */
        const int modes[] = {
            WLGPU_MODE_NONE, WLGPU_MODE_TURNIP, WLGPU_MODE_PANVK,
            WLGPU_MODE_SYSVK, WLGPU_MODE_EXT_AHB, WLGPU_MODE_ICD_EXT
        };
        for (size_t i = 0; i < sizeof(modes) / sizeof(modes[0]); i++) {
            int m = modes[i];
            g_wl_gpu.available = 1;
            g_wl_gpu.driver_mode = m;
            g_wl_gpu.has_ubwc = (m == WLGPU_MODE_TURNIP) ? 1 : 0;
            g_wl_gpu.sync_fd_flags = (m == WLGPU_MODE_SYSVK) ? 0 : (WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK);
            g_wl_gpu.has_drm_mod = (m != WLGPU_MODE_NONE) ? 1 : 0;
            g_wl_gpu.has_afbc = 0;
            g_wl_gpu.needs_guest_sync = 0;
            g_wl_gpu.has_dmaheap_import = 0;

            gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
            assert((gs & 1) == 1);
            assert(((gs >> 1) & 1) == g_wl_gpu.has_ubwc);
            assert(((gs >> 2) & 1) == (g_wl_gpu.sync_fd_flags != 0 ? 1 : 0));
            assert(((gs >> 3) & 1) == 1);
            assert(((gs >> 4) & 7) == m);
            assert(((gs >> 7) & 1) == g_wl_gpu.has_drm_mod);
            assert(((gs >> 8) & 1) == 0);
            assert(((gs >> 9) & 1) == 0);
            assert(((gs >> 10) & 1) == 0);

            st = Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(&g_mock_env, g_cls, win2_id);
            assert(st > 0);
            assert(unpack_bit(st, 52) == 1);
            assert(unpack_bit(st, 53) == g_wl_gpu.has_ubwc);
            assert(unpack_bit(st, 57) == 1);
            assert(unpack_drv_mode(st) == (uint32_t)m);
            assert(unpack_bit(st, 62) == 1);
            assert(unpack_bit(st, 63) == 0);
        }

        /* Explicit afbc bit 8 wiring check */
        g_wl_gpu.has_afbc = 1;
        gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(((gs >> 8) & 1) == 1);
        g_wl_gpu.has_afbc = 0;

        /* Explicit guest present sync bit 9 wiring check */
        g_wl_gpu.needs_guest_sync = 1;
        gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(((gs >> 9) & 1) == 1);
        g_wl_gpu.needs_guest_sync = 0;
        gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(((gs >> 9) & 1) == 0);

        /* Explicit dma_heap linear dmabuf import bit 10 wiring check */
        g_wl_gpu.has_dmaheap_import = 1;
        gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(((gs >> 10) & 1) == 1);
        g_wl_gpu.has_dmaheap_import = 0;
        gs = Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls);
        assert(((gs >> 10) & 1) == 0);
    }

    /* nativeStop() resets g_hud_enabled to 0 */
    Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, g_cls);
    assert(__atomic_load_n(&g_hud_enabled, __ATOMIC_ACQUIRE) == 0);

    teardown_client(cidx, peer_fd);
    printf("wl_hud_test: all checks passed\n");
    return 0;
}
