/*
 * Host unit test for wl_region soundness, wl_surface.set_opaque_region double-buffering,
 * logical coordinates (buffer scale + wp_viewport destination), dmabuf/wl_shm opaque
 * propagation without mutating shared wlgpu_buf, and synchronous subsurface caching.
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
    OID_DMABUF   = 7,
    OID_VP_MGR   = 8,
};

static void bind_globals(int cidx) {
    wl_test_send_u32_1(cidx, 1, 1, OID_REG); /* wl_display.get_registry */
    wl_test_send_bind(cidx, OID_REG, G_COMPOSITOR, "wl_compositor", 6, OID_COMP);
    wl_test_send_bind(cidx, OID_REG, G_SHM, "wl_shm", 1, OID_SHM);
    wl_test_send_bind(cidx, OID_REG, G_XDG_BASE, "xdg_wm_base", 3, OID_XDG_BASE);
    wl_test_send_bind(cidx, OID_REG, G_SUBCOMP, "wl_subcompositor", 1, OID_SUBCOMP);
    wl_test_send_bind(cidx, OID_REG, G_DMABUF, "zwp_linux_dmabuf_v1", 3, OID_DMABUF);
    wl_test_send_bind(cidx, OID_REG, G_VIEWPORTER, "wp_viewporter", 1, OID_VP_MGR);
}

static void create_region(int cidx, uint32_t rid) {
    wl_test_send_u32_1(cidx, OID_COMP, 1, rid); /* wl_compositor.create_region */
}

static void region_add(int cidx, uint32_t rid, int32_t x, int32_t y, int32_t w, int32_t h) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, x); mb_i32(&m, y); mb_i32(&m, w); mb_i32(&m, h);
    wl_test_send_req(cidx, rid, 1, &m); /* wl_region.add */
}

static void region_subtract(int cidx, uint32_t rid, int32_t x, int32_t y, int32_t w, int32_t h) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, x); mb_i32(&m, y); mb_i32(&m, w); mb_i32(&m, h);
    wl_test_send_req(cidx, rid, 2, &m); /* wl_region.subtract */
}

static void region_destroy(int cidx, uint32_t rid) {
    wl_test_send_req(cidx, rid, 0, NULL); /* wl_region.destroy */
}

static void set_opaque_region(int cidx, uint32_t sid, uint32_t rid) {
    wl_test_send_u32_1(cidx, sid, 4, rid); /* wl_surface.set_opaque_region */
}

static void set_buffer_scale(int cidx, uint32_t sid, int32_t scale) {
    struct msg_buf m = {.n = 0};
    mb_i32(&m, scale);
    wl_test_send_req(cidx, sid, 8, &m); /* wl_surface.set_buffer_scale */
}

static struct wl_win *create_mapped_toplevel(int cidx, uint32_t sid, uint32_t xid, uint32_t tid,
                                             ANativeWindow *nw, int32_t w_px, int32_t h_px) {
    wl_test_send_u32_1(cidx, OID_COMP, 0, sid);         /* create_surface */
    wl_test_send_u32_2(cidx, OID_XDG_BASE, 2, xid, sid);/* get_xdg_surface */
    wl_test_send_u32_1(cidx, xid, 1, tid);              /* get_toplevel */
    wl_test_send_req(cidx, sid, 6, NULL);               /* initial commit */
    struct wl_surf *s = surf_get(&g_clients[cidx], sid);
    assert(s != NULL && s->win_idx >= 0);
    struct wl_win *w = &g_wins[s->win_idx];
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, w->win_id, (jobject)nw, w_px, h_px, w_px, h_px, 120, 0) == JNI_TRUE);
    return w;
}

static void test_toplevel_shm_and_dmabuf_opaque(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 1 };
    struct wl_win *w = create_mapped_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    assert(w != NULL);

    /* Create ARGB8888 (fmt=0) and XRGB8888 (fmt=1) wl_shm buffers */
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 800, 600, 0, 0x00112233U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 800, 600, 1, 0x00112233U, 1, 1);

    /* 1. Default ARGB8888 without opaque region -> opaque=0; XRGB8888 -> opaque=1 */
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    wl_test_attach_commit(cidx, 20, 103, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 2);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 2. Full coverage on ARGB8888 + immediate region mutation/destroy before commit -> opaque=1 */
    create_region(cidx, 40);
    region_add(cidx, 40, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 40);
    /* Wayland requires set_opaque_region to copy region state immediately */
    region_subtract(cidx, 40, 0, 0, 800, 600);
    region_destroy(cidx, 40);
    /* Still uncommitted: committed region must remain empty until commit */
    struct wl_surf *s = surf_get(&g_clients[cidx], 20);
    assert(s->c_opaque_reg.empty == 1);
    assert(s->has_pending_opaque == 1);

    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 3);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 3. Subsequent frame without calling set_opaque_region again stays opaque=1 */
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 4);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 4. Partial coverage (1px short on right / bottom / shifted right by 1px) -> opaque=0 */
    create_region(cidx, 41);
    region_add(cidx, 41, 0, 0, 799, 600);
    set_opaque_region(cidx, 20, 41);
    region_destroy(cidx, 41);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    create_region(cidx, 42);
    region_add(cidx, 42, 0, 0, 800, 599);
    set_opaque_region(cidx, 20, 42);
    region_destroy(cidx, 42);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    create_region(cidx, 43);
    region_add(cidx, 43, 1, 0, 800, 600);
    set_opaque_region(cidx, 20, 43);
    region_destroy(cidx, 43);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 5. Negative-origin superseding rect and INT32_MAX rect (overflow-safe) -> opaque=1 */
    create_region(cidx, 44);
    region_add(cidx, 44, -16, -16, 832, 632);
    set_opaque_region(cidx, 20, 44);
    region_destroy(cidx, 44);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    create_region(cidx, 45);
    region_add(cidx, 45, -100, -100, INT32_MAX, INT32_MAX);
    set_opaque_region(cidx, 20, 45);
    region_destroy(cidx, 45);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 6. rid=0 resets opaque region cleanly (double-buffered) -> opaque=0 */
    set_opaque_region(cidx, 20, 0);
    assert(surf_is_fully_opaque(s) == 1); /* not committed yet */
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);
    assert(surf_is_fully_opaque(s) == 0);

    /* 7. Empty wl_region (never added) -> opaque=0 */
    create_region(cidx, 46);
    set_opaque_region(cidx, 20, 46);
    region_destroy(cidx, 46);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 8. dmabuf ARGB8888 & XRGB8888: opaque_override must NOT mutate shared struct wlgpu_buf */
    wl_test_create_dmabuf(cidx, OID_DMABUF, 110, 111, 800, 600, 0x34325241U /* ARGB8888 */, 1, 1);
    wl_test_create_dmabuf(cidx, OID_DMABUF, 112, 113, 800, 600, 0x34325258U /* XRGB8888 */, 1, 1);
    struct wl_obj *bo_argb = obj_get(&g_clients[cidx], 111);
    assert(bo_argb && bo_argb->ptr);
    struct shm_buf *sb_argb = (struct shm_buf *)bo_argb->ptr;
    assert(sb_argb->format == 0x34325241U);
    assert(sb_argb->gpu->opaque == 0);

    wl_test_attach_commit(cidx, 20, 111, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_try == 1);
    assert(g_wl_gpu.last_rect.opaque == 0);

    create_region(cidx, 47);
    region_add(cidx, 47, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 47);
    region_destroy(cidx, 47);
    wl_test_attach_commit(cidx, 20, 111, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_try == 2);
    assert(g_wl_gpu.last_rect.opaque == 1);
    assert(sb_argb->gpu->opaque == 0); /* Shared wlgpu_buf stayed immutable! */

    /* Clear opaque region and re-present SAME dmabuf -> returns to opaque=0 */
    set_opaque_region(cidx, 20, 0);
    wl_test_attach_commit(cidx, 20, 111, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_try == 3);
    assert(g_wl_gpu.last_rect.opaque == 0);

    /* XRGB8888 dmabuf is always opaque even with empty opaque region */
    wl_test_attach_commit(cidx, 20, 113, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_try == 4);
    assert(g_wl_gpu.last_rect.opaque == 1);

    /* 9. Mailbox drain path preserves opaque_override */
    create_region(cidx, 48);
    region_add(cidx, 48, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 48);
    region_destroy(cidx, 48);
    g_wl_gpu.present_try_rc = WLGPU_PRESENT_BUSY;
    wl_test_attach_commit(cidx, 20, 111, 0, 0, 1);
    assert(w->mb_buf != NULL);
    g_wl_gpu.present_try_rc = 1;
    g_wl_gpu.last_rect.opaque = 0;
    wl_test_run_pending();
    assert(w->mb_buf == NULL);
    assert(g_wl_gpu.last_rect.opaque == 1);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 1: toplevel wl_shm & dmabuf set_opaque_region + mailbox + immutability\n");
}

static void test_sound_region_csd_and_geometry(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 2 };
    create_mapped_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 800, 600, 0, 0x00112233U, 1, 1);

    /* 1. CSD rounded corner: add(0,0,800,600) then subtract(0,0,12,12) -> MUST stay opaque=0! */
    create_region(cidx, 50);
    region_add(cidx, 50, 0, 0, 800, 600);
    region_subtract(cidx, 50, 0, 0, 12, 12);
    set_opaque_region(cidx, 20, 50);
    region_destroy(cidx, 50);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 2. CSD interior cutout: add(0,0,800,600) then subtract(100,100,40,40) -> opaque=0 */
    create_region(cidx, 51);
    region_add(cidx, 51, 0, 0, 800, 600);
    region_subtract(cidx, 51, 100, 100, 40, 40);
    set_opaque_region(cidx, 20, 51);
    region_destroy(cidx, 51);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 3. Disjoint diagonal rects whose bbox is [0,800)x[0,600) -> MUST stay opaque=0! */
    create_region(cidx, 52);
    region_add(cidx, 52, 0, 0, 400, 300);
    region_add(cidx, 52, 400, 300, 400, 300);
    set_opaque_region(cidx, 20, 52);
    region_destroy(cidx, 52);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 4. Non-touching horizontal strips (1px gap at y=300) -> opaque=0 */
    create_region(cidx, 53);
    region_add(cidx, 53, 0, 0, 800, 300);
    region_add(cidx, 53, 0, 301, 800, 299);
    set_opaque_region(cidx, 20, 53);
    region_destroy(cidx, 53);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 5. Exact touching vertical & horizontal edge merges -> opaque=1 */
    create_region(cidx, 54);
    region_add(cidx, 54, 0, 0, 800, 300);
    region_add(cidx, 54, 0, 300, 800, 300);
    set_opaque_region(cidx, 20, 54);
    region_destroy(cidx, 54);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    create_region(cidx, 55);
    region_add(cidx, 55, 0, 0, 400, 600);
    region_add(cidx, 55, 400, 0, 400, 600);
    set_opaque_region(cidx, 20, 55);
    region_destroy(cidx, 55);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 6. Disjoint subtract leaves exact rect intact -> opaque=1 */
    create_region(cidx, 56);
    region_add(cidx, 56, 0, 0, 800, 600);
    region_subtract(cidx, 56, 900, 0, 100, 600);
    set_opaque_region(cidx, 20, 56);
    region_destroy(cidx, 56);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 7. Full-edge strip trim outside [0,800) leaves exact [0,800)x[0,600) -> opaque=1;
     *    trimming inside leaves [10,800) -> opaque=0 */
    create_region(cidx, 57);
    region_add(cidx, 57, -10, 0, 810, 600);
    region_subtract(cidx, 57, -10, 0, 10, 600);
    set_opaque_region(cidx, 20, 57);
    region_destroy(cidx, 57);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    create_region(cidx, 58);
    region_add(cidx, 58, 0, 0, 800, 600);
    region_subtract(cidx, 58, 0, 0, 10, 600);
    set_opaque_region(cidx, 20, 58);
    region_destroy(cidx, 58);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 8. Subsuming add after non-exact subtract restores exact_rect=1 -> opaque=1 */
    create_region(cidx, 59);
    region_add(cidx, 59, 0, 0, 800, 600);
    region_subtract(cidx, 59, 0, 0, 12, 12);
    region_add(cidx, 59, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 59);
    region_destroy(cidx, 59);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 9. Full subtract clears region completely -> opaque=0 */
    create_region(cidx, 60);
    region_add(cidx, 60, 0, 0, 800, 600);
    region_subtract(cidx, 60, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 60);
    region_destroy(cidx, 60);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 2: sound wl_region geometry (zero CSD/disjoint false positives)\n");
}

static void test_scale_and_viewport_logical_bounds(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 3 };
    create_mapped_toplevel(cidx, 20, 21, 22, &nw, 1600, 1200);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 1600, 1200, 0, 0x00112233U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 1601, 1200, 0, 0x00112233U, 1, 1);

    /* 1. scale=2 on 1600x1200 buffer -> logical size 800x600 */
    set_buffer_scale(cidx, 20, 2);
    create_region(cidx, 40);
    region_add(cidx, 40, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 40);
    region_destroy(cidx, 40);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 1px short in logical coordinates (799x600) -> opaque=0 */
    create_region(cidx, 41);
    region_add(cidx, 41, 0, 0, 799, 600);
    set_opaque_region(cidx, 20, 41);
    region_destroy(cidx, 41);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* Odd buffer width 1601 with scale=2 -> ceil(1601/2)=801: 800x600 stays opaque=0, 801x600 -> opaque=1 */
    create_region(cidx, 42);
    region_add(cidx, 42, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 42);
    region_destroy(cidx, 42);
    wl_test_attach_commit(cidx, 20, 103, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    create_region(cidx, 43);
    region_add(cidx, 43, 0, 0, 801, 600);
    set_opaque_region(cidx, 20, 43);
    region_destroy(cidx, 43);
    wl_test_attach_commit(cidx, 20, 103, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* Reset back to scale=1 with 800x600 region on 1600x1200 buffer -> opaque=0 */
    set_buffer_scale(cidx, 20, 1);
    create_region(cidx, 44);
    region_add(cidx, 44, 0, 0, 800, 600);
    set_opaque_region(cidx, 20, 44);
    region_destroy(cidx, 44);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* 2. wp_viewport destination (400x300) overrides buffer size / scale */
    wl_test_send_u32_2(cidx, OID_VP_MGR, 1, 70, 20); /* get_viewport(70, surf=20) */
    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, 400); mb_i32(&m, 300);
        wl_test_send_req(cidx, 70, 2, &m); /* set_destination(400, 300) */
    }
    create_region(cidx, 45);
    region_add(cidx, 45, 0, 0, 400, 300);
    set_opaque_region(cidx, 20, 45);
    region_destroy(cidx, 45);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    /* 399x300 < 400x300 destination -> opaque=0 */
    create_region(cidx, 46);
    region_add(cidx, 46, 0, 0, 399, 300);
    set_opaque_region(cidx, 20, 46);
    region_destroy(cidx, 46);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    /* Clearing viewport destination (-1, -1) reverts logical bounds to 1600x1200 -> 400x300 is opaque=0 */
    create_region(cidx, 47);
    region_add(cidx, 47, 0, 0, 400, 300);
    set_opaque_region(cidx, 20, 47);
    region_destroy(cidx, 47);
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 1);

    {
        struct msg_buf m = {.n = 0};
        mb_i32(&m, -1); mb_i32(&m, -1);
        wl_test_send_req(cidx, 70, 2, &m); /* unset destination */
    }
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.last_shm.opaque == 0);

    wl_test_send_req(cidx, 70, 0, NULL); /* wp_viewport.destroy */
    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 3: buffer scale > 1 and wp_viewport logical bounds\n");
}

static void test_sync_subsurface_cached_opaque(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    int peer = -1;
    int cidx = wl_test_setup_client(0, &peer);
    bind_globals(cidx);

    ANativeWindow nw = { .dummy = 4 };
    create_mapped_toplevel(cidx, 20, 21, 22, &nw, 800, 600);
    wl_test_create_shm_buf(cidx, OID_SHM, 100, 101, 800, 600, 0, 0x00112233U, 1, 1);
    wl_test_create_shm_buf(cidx, OID_SHM, 102, 103, 200, 150, 0, 0x00445566U, 1, 1);
    wl_test_create_dmabuf(cidx, OID_DMABUF, 110, 111, 200, 150, 0x34325241U, 1, 1);

    /* Present parent once */
    wl_test_attach_commit(cidx, 20, 101, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 1);

    /* Create synchronous subsurface (default sync=1) */
    wl_test_send_u32_1(cidx, OID_COMP, 0, 30);             /* child surface 30 */
    wl_test_send_u32_3(cidx, OID_SUBCOMP, 1, 31, 30, 20);  /* get_subsurface(31, surf=30, parent=20) */
    struct wl_surf *cs = surf_get(&g_clients[cidx], 30);
    assert(cs && cs->sub && cs->sub->sync == 1);

    /* 1. Child commits ARGB8888 + full opaque region while sync -> must be cached, NOT presented yet */
    create_region(cidx, 60);
    region_add(cidx, 60, 0, 0, 200, 150);
    set_opaque_region(cidx, 30, 60);
    region_destroy(cidx, 60);
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 1); /* not presented until parent commits */
    assert(cs->sub->has_cached_opaque == 1);
    assert(cs->c_opaque_reg.empty == 1);

    /* Parent commit applies cached opaque region & presents child with opaque=1 */
    wl_test_send_req(cidx, 20, 6, NULL);
    assert(g_wl_gpu.cnt_present_shm == 2);
    assert(g_wl_gpu.last_shm.gw == cs->sub_layer);
    assert(g_wl_gpu.last_shm.opaque == 1);
    assert(cs->sub->has_cached_opaque == 0);
    assert(surf_is_fully_opaque(cs) == 1);

    /* 2. Child clears opaque region (rid=0) while sync -> stays opaque until parent commits */
    set_opaque_region(cidx, 30, 0);
    wl_test_attach_commit(cidx, 30, 103, 0, 0, 1);
    assert(g_wl_gpu.cnt_present_shm == 2);
    assert(cs->sub->has_cached_opaque == 1);
    assert(surf_is_fully_opaque(cs) == 1);

    wl_test_send_req(cidx, 20, 6, NULL);
    assert(g_wl_gpu.cnt_present_shm == 3);
    assert(g_wl_gpu.last_shm.gw == cs->sub_layer);
    assert(g_wl_gpu.last_shm.opaque == 0);
    assert(surf_is_fully_opaque(cs) == 0);

    /* 3. Child caches opaque region on bufferless commit, then attaches ARGB dmabuf, then set_desync */
    create_region(cidx, 61);
    region_add(cidx, 61, 0, 0, 200, 150);
    set_opaque_region(cidx, 30, 61);
    region_destroy(cidx, 61);
    wl_test_send_req(cidx, 30, 6, NULL); /* bufferless sync commit caches opaque region */
    assert(cs->sub->has_cached_opaque == 1);

    wl_test_attach_commit(cidx, 30, 111, 0, 0, 1); /* sync commit caches dmabuf */
    assert(g_wl_gpu.cnt_present_try == 0);

    wl_test_send_req(cidx, 31, 5, NULL); /* wl_subsurface.set_desync flushes cached state */
    assert(g_wl_gpu.cnt_present_try == 1);
    assert(g_wl_gpu.last_rect.gw == cs->sub_layer);
    assert(g_wl_gpu.last_rect.opaque == 1);

    wl_test_teardown_client(cidx, peer);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_gbufs == 0);
    printf("  [PASS] Suite 4: synchronous & desync subsurface cached opaque state\n");
}

int main(void) {
    printf("Running wl_opaque_region_test...\n");
    test_toplevel_shm_and_dmabuf_opaque();
    test_sound_region_csd_and_geometry();
    test_scale_and_viewport_logical_bounds();
    test_sync_subsurface_cached_opaque();
    printf("wl_opaque_region_test: all tests passed\n");
    return 0;
}
