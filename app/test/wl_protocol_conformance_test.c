/*
 * Host unit tests for Wayland core protocol conformance fixes:
 *   Suite 1: wl_shm_pool.create_buffer negative stride 64-bit wraparound, overflow,
 *            format error code (0 vs 1), wl_shm_pool.resize bounds, and SHM SIGBUS error code.
 *   Suite 2: Nested wl_subsurface sync parent + desync grandchild cached state & position,
 *            desync parent + sync grandchild isolation, and set_desync propagation.
 *   Suite 3: wl_surface.frame multi-callback array (FIFO order, back-to-back commits,
 *            sync subsurface cache merge, overflow graceful flush, and destroy delete_id).
 *   Suite 4: wl_surface.set_buffer_scale(scale <= 0) WL_SURFACE_ERROR_INVALID_SCALE (0).
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <limits.h>

enum {
    OID_REG      = 2,
    OID_COMP     = 3,
    OID_SHM      = 4,
    OID_XDG_BASE = 5,
    OID_SUBCOMP  = 6,
    OID_SEAT     = 7,
    OID_PTR      = 8,
};

static void bind_globals(int cidx) {
    wl_test_send_u32_1(cidx, 1, 1, OID_REG); /* wl_display.get_registry */
    wl_test_send_bind(cidx, OID_REG, G_COMPOSITOR, "wl_compositor", 6, OID_COMP);
    wl_test_send_bind(cidx, OID_REG, G_SHM, "wl_shm", 1, OID_SHM);
    wl_test_send_bind(cidx, OID_REG, G_XDG_BASE, "xdg_wm_base", 3, OID_XDG_BASE);
    wl_test_send_bind(cidx, OID_REG, G_SUBCOMP, "wl_subcompositor", 1, OID_SUBCOMP);
    wl_test_send_bind(cidx, OID_REG, G_SEAT, "wl_seat", 7, OID_SEAT);
    wl_test_send_u32_1(cidx, OID_SEAT, 0, OID_PTR); /* wl_seat.get_pointer */
}

static struct wl_win *create_mapped_toplevel(int cidx, uint32_t sid, uint32_t xid, uint32_t tid,
                                             ANativeWindow *nw, int32_t w_px, int32_t h_px) {
    wl_test_send_u32_1(cidx, OID_COMP, 0, sid);          /* create_surface */
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, xid, sid); /* get_xdg_surface */
    wl_test_send_u32_1(cidx, xid, 1, tid);               /* get_toplevel */
    wl_test_send_req(cidx, sid, 6, NULL);                /* initial commit */
    struct wl_surf *s = surf_get(&g_clients[cidx], sid);
    assert(s != NULL && s->win_idx >= 0);
    struct wl_win *w = &g_wins[s->win_idx];
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, w->win_id, (jobject)nw, w_px, h_px, w_px, h_px, 120, 0) == JNI_TRUE);
    return w;
}

static void send_create_pool(int cidx, uint32_t pool_id, int fd, int32_t size) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, pool_id);
    mb_i32(&m, size);
    wl_test_send_req_fd(cidx, OID_SHM, 0, &m, fd);
}

static void send_create_buffer(int cidx, uint32_t pool_id, uint32_t buf_id,
                               int32_t off, int32_t w, int32_t h, int32_t st, uint32_t fmt) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, buf_id);
    mb_i32(&m, off);
    mb_i32(&m, w);
    mb_i32(&m, h);
    mb_i32(&m, st);
    mb_u32(&m, fmt);
    wl_test_send_req(cidx, pool_id, 0, &m);
}

static void send_pool_resize(int cidx, uint32_t pool_id, int32_t new_size) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, new_size);
    wl_test_send_req(cidx, pool_id, 2, &m);
}

static void send_sub_position(int cidx, uint32_t sub_id, int32_t x, int32_t y) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, x);
    mb_i32(&m, y);
    wl_test_send_req(cidx, sub_id, 1, &m); /* wl_subsurface.set_position */
}

static void send_set_buffer_scale(int cidx, uint32_t surf_id, int32_t scale) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, scale);
    wl_test_send_req(cidx, surf_id, 8, &m); /* wl_surface.set_buffer_scale */
}

static void assert_protocol_error(int cidx, int peer_fd, uint32_t expected_oid, uint32_t expected_code) {
    wl_test_drain_client_out(cidx, peer_fd);
    assert(g_clients[cidx].dead == 1);
    int idx = wl_test_find_last_ev(1, 0); /* wl_display.error */
    assert(idx >= 0);
    assert(g_wl_evs[idx].args[0] == expected_oid);
    assert(g_wl_evs[idx].args[1] == expected_code);
}

static int find_delete_id(uint32_t deleted_id, int start) {
    for (int i = start; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 1 && g_wl_evs[i].op == 1 && g_wl_evs[i].args[0] == deleted_id) {
            return i;
        }
    }
    return -1;
}

/* ============================================================================
 * Suite 1: wl_shm_pool.create_buffer, resize, and SIGBUS error conformance
 * ============================================================================ */

static void assert_shm_buf_rejected(int32_t pool_sz, int32_t off, int32_t w, int32_t h,
                                    int32_t st, uint32_t fmt, uint32_t expected_code) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int fd = wl_test_make_memfd("shm-reject", (size_t)pool_sz, 0xFF000000U);
    send_create_pool(cidx, 100, fd, pool_sz);
    assert(g_clients[cidx].dead == 0);

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    send_create_buffer(cidx, 100, 101, off, w, h, st, fmt);
    assert_protocol_error(cidx, peer, 100, expected_code);
    assert(obj_get(&g_clients[cidx], 101) == NULL);

    wl_test_teardown_client(cidx, peer);
}

static void assert_shm_resize_rejected(int32_t init_sz, int32_t new_sz, uint32_t expected_code) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int fd = wl_test_make_memfd("shm-resize-bad", (size_t)init_sz, 0xFF000000U);
    send_create_pool(cidx, 100, fd, init_sz);
    assert(g_clients[cidx].dead == 0);

    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    send_pool_resize(cidx, 100, new_sz);
    assert_protocol_error(cidx, peer, 100, expected_code);

    wl_test_teardown_client(cidx, peer);
}

static void test_suite1_shm_pool_bounds_and_errors(void) {
    /* 1a. High-severity negative stride 64-bit wraparound: off=8, w=1, h=2, st=-4 -> error 1 */
    assert_shm_buf_rejected(16, 8, 1, 2, -4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 16, 1, 4, -4, 1, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1b. Negative/zero dimensions, offset, stride, and stride < w*4 -> error 1 */
    assert_shm_buf_rejected(64, -4, 1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 0, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, -1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, 0, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, -1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 1, 1, 0, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(64, 0, 2, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1c. Large stride*h / w*4 / off+stride*h overflow cases -> error 1 */
    assert_shm_buf_rejected(4096, 0, 0x40000000, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 0, 1, 0x40000000, 16, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, 0, 1, INT32_MAX, INT32_MAX, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(4096, INT32_MAX, 1, 1, 4, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_buf_rejected(8, 1, 1, 2, 4, 0, WL_SHM_ERROR_INVALID_STRIDE); /* off+st*h == 9 > 8 */

    /* 1d. Invalid format MUST report WL_SHM_ERROR_INVALID_FORMAT (0), NOT 1 */
    assert_shm_buf_rejected(64, 0, 2, 2, 8, 2, WL_SHM_ERROR_INVALID_FORMAT);
    assert_shm_buf_rejected(64, 0, 2, 2, 8, 0x34325241U, WL_SHM_ERROR_INVALID_FORMAT);

    /* 1e. resize negative, zero, and shrink MUST report WL_SHM_ERROR_INVALID_STRIDE (1) */
    assert_shm_resize_rejected(64, -1, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, INT32_MIN, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, 0, WL_SHM_ERROR_INVALID_STRIDE);
    assert_shm_resize_rejected(64, 63, WL_SHM_ERROR_INVALID_STRIDE);

    /* 1f. Valid create_buffer (both ARGB8888=0 & XRGB8888=1, exact boundary) + same/grow resize */
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    int backing_fd = wl_test_make_memfd("shm-valid", 16, 0x11223344U);
    int dup_fd = fcntl(backing_fd, F_DUPFD_CLOEXEC, 0);
    assert(dup_fd >= 0);
    send_create_pool(cidx, 100, dup_fd, 16);
    assert(g_clients[cidx].dead == 0);

    /* Exact boundary: off=0, w=2, h=2, st=8 => 16 bytes; and off=8, w=1, h=2, st=4 => 16 bytes */
    send_create_buffer(cidx, 100, 101, 0, 2, 2, 8, 0);
    send_create_buffer(cidx, 100, 102, 8, 1, 2, 4, 1);
    assert(g_clients[cidx].dead == 0);
    struct wl_obj *bo1 = obj_get(&g_clients[cidx], 101);
    struct wl_obj *bo2 = obj_get(&g_clients[cidx], 102);
    assert(bo1 && bo1->type == OBJ_BUFFER && bo1->ptr != NULL);
    assert(bo2 && bo2->type == OBJ_BUFFER && bo2->ptr != NULL);

    /* Same-size resize is a legal no-op */
    send_pool_resize(cidx, 100, 16);
    assert(g_clients[cidx].dead == 0);

    /* Grow backing file and pool, then create buffer in the extended range */
    assert(ftruncate(backing_fd, 64) == 0);
    send_pool_resize(cidx, 100, 64);
    assert(g_clients[cidx].dead == 0);
    send_create_buffer(cidx, 100, 103, 32, 2, 4, 8, 0);
    assert(g_clients[cidx].dead == 0);
    assert(obj_get(&g_clients[cidx], 103) != NULL);

    /* 1g. SIGBUS on SHM present reports WL_SHM_ERROR_INVALID_FD (2) on live wl_buffer */
    wl_test_gpu_enable_mock(1);
    ANativeWindow nw = { .dummy = 1 };
    create_mapped_toplevel(cidx, 20, 21, 22, &nw, 64, 64);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    g_wl_gpu.present_shm_rc = -1;
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    g_wl_gpu.present_shm_rc = 1;
    assert_protocol_error(cidx, peer, 101, WL_SHM_ERROR_INVALID_FD);

    close(backing_fd);
    wl_test_teardown_client(cidx, peer);

    /* 1h. Real SIGBUS on truncated cursor SHM pool reports WL_SHM_ERROR_INVALID_FD (2) */
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    ANativeWindow nw_cur = { .dummy = 2 };
    create_mapped_toplevel(cidx, 20, 21, 22, &nw_cur, 64, 64);
    int trunc_fd = wl_test_make_memfd("shm-trunc-cur", 4096, 0xFFFFFFFFU);
    int trunc_dup = fcntl(trunc_fd, F_DUPFD_CLOEXEC, 0);
    assert(trunc_dup >= 0);
    send_create_pool(cidx, 110, trunc_dup, 4096);
    send_create_buffer(cidx, 110, 111, 0, 16, 16, 64, 0);
    assert(ftruncate(trunc_fd, 0) == 0); /* Truncate backing file to provoke real SIGBUS on read */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30); /* cursor/unassigned surface */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();
    wl_test_attach_commit(cidx, 30, 111, 0, 0, 1);
    assert_protocol_error(cidx, peer, 111, WL_SHM_ERROR_INVALID_FD);

    close(trunc_fd);
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 1: wl_shm_pool bounds, stride wraparound, format/resize/SIGBUS errors\n");
}

/* ============================================================================
 * Suite 2: Nested wl_subsurface (sync parent -> desync grandchild)
 * ============================================================================ */

static void test_suite2_nested_subsurface_commits(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 10 };
    struct wl_win *w = create_mapped_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    assert(w != NULL);

    /* Create SHM buffers with distinct dimensions to verify exactly which buffer was applied */
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 200, 150, 1, 0xFF111111U, 1, 1); /* root */
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 100, 80,  0, 0xFF222222U, 1, 1); /* parent P */
    wl_test_create_shm_buf(cidx, OID_SHM, 104, 105, 32,  24,  0, 0xFF333333U, 1, 1); /* grandchild G v1 */
    wl_test_create_shm_buf(cidx, OID_SHM, 106, 107, 40,  30,  0, 0xFF444444U, 1, 1); /* grandchild G v2 */
    wl_test_create_shm_buf(cidx, OID_SHM, 108, 109, 48,  36,  0, 0xFF555555U, 1, 1); /* grandchild G v3 */
    wl_test_create_shm_buf(cidx, OID_SHM, 110, 111, 56,  42,  0, 0xFF666666U, 1, 1); /* grandchild G v4 */

    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 1);

    /* Build tree: Toplevel 20 -> Sync child P (30, sub 31) -> Desync grandchild G (40, sub 41) */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20); /* P: sync=1 by default */
    send_sub_position(cidx, 31, 10, 20);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 40);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 41, 40, 30); /* G under P */
    wl_test_send_req(cidx, 41, 5, NULL);                  /* G: set_desync (sync=0) */
    send_sub_position(cidx, 41, 5, 7);

    struct wl_surf *sp = surf_get(&g_clients[cidx], 30);
    struct wl_surf *sg = surf_get(&g_clients[cidx], 40);
    assert(sp && sp->sub && sp->sub->sync == 1);
    assert(sg && sg->sub && sg->sub->sync == 0);
    assert(sub_is_eff_sync(&g_clients[cidx], sg) == 1);

    /* 2a. Grandchild G commits first: MUST NOT apply immediately (effectively synchronized via P) */
    int shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 40, 105, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->sub_mapped == 0 && sg->c_bw == 0 && sg->c_bh == 0);
    assert(sg->sub->has_cached == 1 && sg->sub->has_sync_cached == 1);
    assert(sg->sub->c_x == 0 && sg->sub->c_y == 0);

    /* 2b. Sync parent P commits: STILL must NOT apply P or G until root T commits */
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sp->sub_mapped == 0 && sg->sub_mapped == 0);
    assert(sp->sub->has_cached == 1 && sg->sub->has_cached == 1);

    /* 2c. Root T commits: BOTH P and desync grandchild G MUST apply with positions & buffers! */
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(g_wl_gpu.cnt_present_shm == shm_before + 2);
    assert(sp->sub_mapped == 1 && sp->c_bw == 100 && sp->c_bh == 80);
    assert(sp->sub->c_x == 10 && sp->sub->c_y == 20 && sp->sub->has_cached == 0);
    assert(sg->sub_mapped == 1 && sg->c_bw == 32 && sg->c_bh == 24);
    assert(sg->sub->c_x == 5 && sg->sub->c_y == 7 && sg->sub->has_cached == 0);
    /* Last SHM present was grandchild G at cumulative offset (10+5, 20+7) = (15, 27), size 32x24 */
    assert(g_wl_gpu.last_shm.dx == 15 && g_wl_gpu.last_shm.dy == 27);
    assert(g_wl_gpu.last_shm.dw == 32 && g_wl_gpu.last_shm.dh == 24);

    /* 2d. Subsequent G commit while P has no new commit: stays cached until T commits,
     *     then flushes on T commit WITHOUT prematurely applying uncommitted P->p_pos! */
    shm_before = g_wl_gpu.cnt_present_shm;
    send_sub_position(cidx, 41, 12, 18); /* scheduled on P's next commit, NOT committed on P yet */
    wl_test_attach_commit(cidx, 40, 107, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->c_bw == 32 && sg->sub->has_cached == 1);

    wl_test_send_req(cidx, 20, 6, NULL); /* T commits without P committing */
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(sg->c_bw == 40 && sg->c_bh == 30 && sg->sub->has_cached == 0);
    assert(sg->sub->c_x == 5 && sg->sub->c_y == 7); /* P has not committed yet! */
    assert(sg->sub->has_p_pos == 1);

    /* Now P commits + T commits -> G's scheduled position (12, 18) takes effect */
    wl_test_attach_commit(cidx, 40, 109, 0, 0, 1);
    wl_test_send_req(cidx, 30, 6, NULL);
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(sg->c_bw == 48 && sg->c_bh == 36);
    assert(sg->sub->c_x == 12 && sg->sub->c_y == 18 && sg->sub->has_p_pos == 0);
    assert(g_wl_gpu.last_shm.dx == 22 && g_wl_gpu.last_shm.dy == 38);

    /* 2e. set_desync on P while P has no cached commit but desync grandchild G does -> flushes G */
    shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 40, 111, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(sg->sub->has_cached == 1);
    wl_test_send_req(cidx, 31, 5, NULL); /* P: set_desync -> G is no longer effectively sync */
    assert(sub_is_eff_sync(&g_clients[cidx], sg) == 0);
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(sg->c_bw == 56 && sg->c_bh == 42 && sg->sub->has_cached == 0);

    /* 2f. Isolation check: desync parent D (50, sub 51) -> sync grandchild S (60, sub 61).
     *     Root T commit MUST NOT flush S; only D commit flushes S. */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 50);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 51, 50, 20);
    wl_test_send_req(cidx, 51, 5, NULL); /* D: desync */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 60);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 61, 60, 50); /* S: sync */
    wl_test_attach_commit(cidx, 60, 105, 0, 0, 1);
    wl_test_attach_commit(cidx, 50, 103, 0, 0, 1);
    wl_test_send_req(cidx, 20, 6, NULL); /* map D in T->c_stack */
    struct wl_surf *ss = surf_get(&g_clients[cidx], 60);
    assert(ss && ss->sub && ss->sub_mapped == 1 && ss->c_bw == 32);

    shm_before = g_wl_gpu.cnt_present_shm;
    wl_test_attach_commit(cidx, 60, 107, 0, 0, 1); /* cached on sync S */
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(ss->sub->has_cached == 1 && ss->c_bw == 32);

    wl_test_send_req(cidx, 20, 6, NULL); /* T commits: D is desync so S MUST remain cached! */
    assert(g_wl_gpu.cnt_present_shm == shm_before);
    assert(ss->sub->has_cached == 1 && ss->c_bw == 32);

    wl_test_send_req(cidx, 50, 6, NULL); /* D commits: S MUST apply immediately! */
    assert(g_wl_gpu.cnt_present_shm == shm_before + 1);
    assert(ss->sub->has_cached == 0 && ss->c_bw == 40 && ss->c_bh == 30);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 2: nested wl_subsurface sync parent + desync grandchild conformance\n");
}

/* ============================================================================
 * Suite 3: wl_surface.frame multi-callback array
 * ============================================================================ */

static void test_suite3_multi_frame_callbacks(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 20 };
    struct wl_win *w = create_mapped_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    assert(w != NULL);
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    /* 3a. Three consecutive wl_surface.frame() before a single commit -> all 3 fire in FIFO order on VSync */
    wl_test_send_u32_1(cidx, 20, 3, 601);
    wl_test_send_u32_1(cidx, 20, 3, 602);
    wl_test_send_u32_1(cidx, 20, 3, 603);
    wl_test_send_req(cidx, 20, 6, NULL); /* commit */

    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(601, 0, 0) < 0);
    assert(wl_test_find_ev(602, 0, 0) < 0);
    assert(wl_test_find_ev(603, 0, 0) < 0);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 1234LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    int i1 = wl_test_find_ev(601, 0, 0);
    int i2 = wl_test_find_ev(602, 0, 0);
    int i3 = wl_test_find_ev(603, 0, 0);
    assert(i1 >= 0 && i2 > i1 && i3 > i2);
    assert(g_wl_evs[i1].args[0] == 1234U);
    assert(g_wl_evs[i2].args[0] == 1234U);
    assert(g_wl_evs[i3].args[0] == 1234U);
    assert(find_delete_id(601, i1) > i1);
    assert(find_delete_id(602, i2) > i2);
    assert(find_delete_id(603, i3) > i3);
    assert(surf_get(&g_clients[cidx], 20)->committed_frame_cb_n == 0);

    /* 3b. Back-to-back commits before VSync accumulate all callbacks without dropping earlier ones */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 20, 3, 611);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_send_u32_1(cidx, 20, 3, 612);
    wl_test_send_u32_1(cidx, 20, 3, 613);
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(611, 0, 0) < 0);
    assert(wl_test_find_ev(612, 0, 0) < 0);
    assert(wl_test_find_ev(613, 0, 0) < 0);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 2345LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    i1 = wl_test_find_ev(611, 0, 0);
    i2 = wl_test_find_ev(612, 0, 0);
    i3 = wl_test_find_ev(613, 0, 0);
    assert(i1 >= 0 && i2 > i1 && i3 > i2);
    assert(g_wl_evs[i1].args[0] == 2345U && g_wl_evs[i2].args[0] == 2345U && g_wl_evs[i3].args[0] == 2345U);

    /* 3c. Sync subsurface caches multiple frame callbacks across commits and delivers all on parent commit + VSync */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);
    wl_test_send_u32_1(cidx, 30, 3, 621);
    wl_test_send_u32_1(cidx, 30, 3, 622);
    wl_test_send_req(cidx, 30, 6, NULL);
    wl_test_send_u32_1(cidx, 30, 3, 623);
    wl_test_send_req(cidx, 30, 6, NULL);
    wl_test_send_req(cidx, 20, 6, NULL); /* parent commit promotes all 3 to committed_frame_cbs */
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(621, 0, 0) < 0);
    assert(wl_test_find_ev(622, 0, 0) < 0);
    assert(wl_test_find_ev(623, 0, 0) < 0);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 3456LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    i1 = wl_test_find_ev(621, 0, 0);
    i2 = wl_test_find_ev(622, 0, 0);
    i3 = wl_test_find_ev(623, 0, 0);
    assert(i1 >= 0 && i2 > i1 && i3 > i2);
    assert(g_wl_evs[i1].args[0] == 3456U && g_wl_evs[i2].args[0] == 3456U && g_wl_evs[i3].args[0] == 3456U);

    /* 3d. Overflow past WL_MAX_FRAME_CBS (16): oldest callbacks flush gracefully (no leak/drop),
     *     remaining 16 fire in order on VSync */
    wl_test_clear_evs();
    for (uint32_t cb = 700; cb < 700 + WL_MAX_FRAME_CBS + 2; cb++) {
        wl_test_send_u32_1(cidx, 20, 3, cb);
    }
    wl_test_send_req(cidx, 20, 6, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(700, 0, 0) >= 0 && find_delete_id(700, 0) >= 0);
    assert(wl_test_find_ev(701, 0, 0) >= 0 && find_delete_id(701, 0) >= 0);
    assert(wl_test_find_ev(702, 0, 0) < 0);

    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, w->win_id, 4567LL * 1000000LL);
    wl_test_drain_client_out(cidx, peer);
    int prev = -1;
    for (uint32_t cb = 702; cb < 700 + WL_MAX_FRAME_CBS + 2; cb++) {
        int idx = wl_test_find_ev(cb, 0, 0);
        assert(idx > prev);
        assert(g_wl_evs[idx].args[0] == 4567U);
        assert(find_delete_id(cb, idx) > idx);
        prev = idx;
    }

    /* 3e. wl_surface.destroy deletes pending, committed, and cached frame callback IDs without firing done */
    wl_test_clear_evs();
    wl_test_send_u32_1(cidx, 30, 3, 750);
    wl_test_send_req(cidx, 30, 6, NULL); /* cached on sync sub 30 */
    wl_test_send_req(cidx, 20, 6, NULL); /* committed on sub 30 */
    wl_test_send_u32_1(cidx, 30, 3, 751);
    wl_test_send_req(cidx, 30, 6, NULL); /* cached on sub 30 */
    wl_test_send_u32_1(cidx, 30, 3, 752); /* pending on sub 30 */
    wl_test_send_req(cidx, 30, 0, NULL); /* wl_surface.destroy(30) */
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(750, 0, 0) < 0 && find_delete_id(750, 0) >= 0);
    assert(wl_test_find_ev(751, 0, 0) < 0 && find_delete_id(751, 0) >= 0);
    assert(wl_test_find_ev(752, 0, 0) < 0 && find_delete_id(752, 0) >= 0);
    /* Destroying wl_subsurface afterwards must not fire already-deleted 751 */
    wl_test_clear_evs();
    wl_test_send_req(cidx, 31, 0, NULL);
    wl_test_drain_client_out(cidx, peer);
    assert(wl_test_find_ev(751, 0, 0) < 0);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 3: wl_surface.frame multi-callback array, subsurface merge & destroy cleanup\n");
}

/* ============================================================================
 * Suite 4: wl_surface.set_buffer_scale(scale <= 0) protocol error
 * ============================================================================ */

static void assert_bad_buffer_scale(int32_t bad_scale) {
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    wl_test_send_u32_1(cidx, OID_COMP, 0, 20); /* create_surface(20) */
    wl_test_drain_client_out(cidx, peer);
    wl_test_clear_evs();

    send_set_buffer_scale(cidx, 20, bad_scale);
    assert_protocol_error(cidx, peer, 20, WL_SURFACE_ERROR_INVALID_SCALE);

    wl_test_teardown_client(cidx, peer);
}

static void test_suite4_set_buffer_scale_validation(void) {
    /* 4a. Non-positive scales MUST trigger WL_SURFACE_ERROR_INVALID_SCALE (0) on wl_surface */
    assert_bad_buffer_scale(0);
    assert_bad_buffer_scale(-1);
    assert_bad_buffer_scale(INT32_MIN);

    /* 4b. Positive scales remain valid and double-buffered */
    wl_test_reset_server_state();
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);
    wl_test_send_u32_1(cidx, OID_COMP, 0, 20);
    struct wl_surf *s = surf_get(&g_clients[cidx], 20);
    assert(s != NULL && s->scale == 1);

    send_set_buffer_scale(cidx, 20, 2);
    assert(g_clients[cidx].dead == 0);
    assert(s->scale == 1 && s->has_pending_scale == 1 && s->p_scale == 2);

    wl_test_send_req(cidx, 20, 6, NULL); /* commit */
    assert(g_clients[cidx].dead == 0);
    assert(s->scale == 2 && s->has_pending_scale == 0);

    wl_test_teardown_client(cidx, peer);
    printf("  [PASS] Suite 4: wl_surface.set_buffer_scale(scale <= 0) WL_SURFACE_ERROR_INVALID_SCALE\n");
}

int main(void) {
    printf("Running wl_protocol_conformance_test...\n");
    test_suite1_shm_pool_bounds_and_errors();
    test_suite2_nested_subsurface_commits();
    test_suite3_multi_frame_callbacks();
    test_suite4_set_buffer_scale_validation();
    printf("ALL wl_protocol_conformance_test PASSED\n");
    return 0;
}
