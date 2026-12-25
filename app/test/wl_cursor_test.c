/*
 * Comprehensive host unit test for Oronix hardware cursor (wl_pointer.set_cursor + ASurfaceControl),
 * Trackpad/relative soft-cursor JNI bridge, and unified API 29+ child-ASurfaceControl popups.
 *
 * 8 test suites:
 *   1. Protocol / serial / role errors & nativeGpuStatus bit 3
 *   2. Pattern A & B SHM + immediate release + hotspot-only move + offset + dmabuf cursor
 *   3. Hidden cursor (set_cursor NULL / NULL buffer) + procedural HiDPI default arrow + destroy/release
 *   4. HiDPI & @fit coordinate math (buffer_scale, wp_viewport, fractional_scale, delta scaling)
 *   5. Animated cursor VSync throttling (CB_VSYNC, nativeVsync, detach pause & attach resume)
 *   6. Zero-overhead disable, window switch, last_ptr handoff, detach/swap/focus/pos_seq races
 *   7. nativePointerMoveDelta (logical units!), locked/confined pointer, Button/Axis/GestureAtCursor, getSoftCursorPos
 *   8. Unified API 29+ child-SC popups, dense Z-order, popup subsurface offset, implicit drag grab,
 *      hover-exit on popup, and ungrabbed detach/reattach
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <math.h>

/* --- Mock JNI callback counters --- */
static int g_cb_vsync_cnt = 0;
static int g_cb_vsync_last_wid = 0;
static int g_cb_popup_open_cnt = 0;
static int g_cb_popup_close_cnt = 0;

static void mock_call_static_void(JNIEnv *e, jclass c, jmethodID mid, va_list ap) {
    (void)e; (void)c;
    if (mid == g_mid_vsync) {
        g_cb_vsync_last_wid = va_arg(ap, int);
        g_cb_vsync_cnt++;
    } else if (mid == g_mid_popup_open) {
        g_cb_popup_open_cnt++;
    } else if (mid == g_mid_popup_close) {
        g_cb_popup_close_cnt++;
    }
}

#define g_mock_env g_wl_jni_env
#define g_evs g_wl_evs
#define g_nevs g_wl_nevs
#define drain_client_out wl_test_drain_client_out
#define clear_evs wl_test_clear_evs
#define count_ev wl_test_count_ev
#define run_pending wl_test_run_pending
#define send_req wl_test_dispatch
#define send_u32_1 wl_test_dispatch_u32_1
#define send_u32_2 wl_test_dispatch_u32_2
#define send_u32_3 wl_test_dispatch_u32_3

#define g_stub_available g_wl_gpu.available
#define g_stub_present_rect_done_fd g_wl_gpu.present_rect_done_fd
#define g_live_gws g_wl_gpu.live_gws
#define g_live_gbufs g_wl_gpu.live_gbufs
#define g_cnt_present_rgba g_wl_gpu.cnt_present_rgba
#define g_cnt_cursor_move g_wl_gpu.cnt_cursor_move
#define g_cnt_present_shm g_wl_gpu.cnt_present_shm
#define g_cnt_present_rect g_wl_gpu.cnt_present_rect
#define g_cnt_set_rect g_wl_gpu.cnt_set_rect
#define g_cnt_detach g_wl_gpu.cnt_detach
#define g_cnt_destroy g_wl_gpu.cnt_destroy
#define g_last_rgba g_wl_gpu.last_rgba
#define g_last_move g_wl_gpu.last_move
#define g_last_shm g_wl_gpu.last_shm
#define g_last_rect g_wl_gpu.last_rect
#define g_last_set_rect g_wl_gpu.last_set_rect
#define g_rgba_hook g_wl_gpu.ops.on_pre_present_rgba

static int find_ev(uint32_t obj, uint16_t op) { return wl_test_find_ev(obj, op, 0); }

static void reset_server_state(void) {
    wl_test_reset_server_state();
    wl_test_gpu_enable_mock(1);
    g_cb_vsync_cnt = g_cb_popup_open_cnt = g_cb_popup_close_cnt = 0;
}

/* Standard client fixture IDs:
 *  2=registry, 3=compositor(v6), 4=shm, 5=xdg_base(v3), 6=subcomp, 7=seat(v5),
 *  8=pointer(v5), 9=output(v4), 10=frac_mgr, 11=viewporter, 12=rel_mgr, 13=rel_ptr,
 *  14=constr_mgr, 15=gest_mgr, 16=swipe, 17=pinch, 18=dmabuf(v3),
 *  20=win_surf, 21=win_xdg, 22=win_top, 23=win_frac
 */
struct test_client {
    int cidx;
    int peer_fd;
    int win_id;
    int win_idx;
};

static struct test_client setup_client(int cidx, uint32_t comp_ver) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sv) == 0);
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    memset(c, 0, sizeof(*c));
    c->in_use = 1;
    c->fd = sv[0];
    c->next_srv_id = WL_SERVER_ID_START;
    obj_set(c, 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);

    send_u32_1(cidx, 1, 1, 2); /* get_registry(2) */
    struct { uint32_t g; const char *n; uint32_t v; uint32_t id; } binds[] = {
        { G_COMPOSITOR,   "wl_compositor",                  comp_ver, 3 },
        { G_SHM,          "wl_shm",                         1,        4 },
        { G_XDG_BASE,     "xdg_wm_base",                    3,        5 },
        { G_SUBCOMP,      "wl_subcompositor",               1,        6 },
        { G_SEAT,         "wl_seat",                        5,        7 },
        { G_OUTPUT,       "wl_output",                      4,        9 },
        { G_FRAC_SCALE,   "wp_fractional_scale_manager_v1", 1,       10 },
        { G_VIEWPORTER,   "wp_viewporter",                  1,       11 },
        { G_REL_PTR,      "zwp_relative_pointer_manager_v1",1,       12 },
        { G_PTR_CONSTR,   "zwp_pointer_constraints_v1",     1,       14 },
        { G_PTR_GESTURES, "zwp_pointer_gestures_v1",        3,       15 },
    };
    for (size_t i = 0; i < sizeof(binds) / sizeof(binds[0]); i++) {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, binds[i].g); mb_str(&m, binds[i].n); mb_u32(&m, binds[i].v); mb_u32(&m, binds[i].id);
        send_req(cidx, 2, 0, &m);
    }
    if (g_stub_available) {
        struct msg_buf m = {.n = 0};
        mb_u32(&m, G_DMABUF); mb_str(&m, "zwp_linux_dmabuf_v1"); mb_u32(&m, 3); mb_u32(&m, 18);
        send_req(cidx, 2, 0, &m);
    }
    send_u32_1(cidx, 7, 0, 8);          /* seat.get_pointer(8) */
    send_u32_2(cidx, 12, 1, 13, 8);     /* rel_mgr.get_relative_pointer(13, 8) */
    send_u32_2(cidx, 15, 0, 16, 8);     /* gest_mgr.get_swipe_gesture(16, 8) */
    send_u32_2(cidx, 15, 1, 17, 8);     /* gest_mgr.get_pinch_gesture(17, 8) */

    /* Create and map toplevel window (surf=20, xdg=21, top=22, frac=23) */
    send_u32_1(cidx, 3, 0, 20);
    send_u32_2(cidx, 5, 2, 21, 20);
    send_u32_1(cidx, 21, 1, 22);
    send_u32_2(cidx, 10, 1, 23, 20);
    send_req(cidx, 20, 6, NULL); /* initial commit -> map */

    pthread_mutex_lock(&g_lock);
    struct wl_surf *ws = surf_get(&g_clients[cidx], 20);
    assert(ws && ws->win_idx >= 0);
    int wi = ws->win_idx;
    int wid = g_wins[wi].win_id;
    pthread_mutex_unlock(&g_lock);

    drain_cbs(&g_mock_env);
    drain_client_out(cidx, sv[1]);
    clear_evs();
    return (struct test_client){ .cidx = cidx, .peer_fd = sv[1], .win_id = wid, .win_idx = wi };
}

static uint32_t create_shm_buf(int cidx, uint32_t pool_id, uint32_t buf_id,
                               uint32_t w, uint32_t h, uint32_t fmt, uint32_t fill_bgra) {
    wl_test_create_shm_buf(cidx, 4, pool_id, buf_id, w, h, fmt, fill_bgra, 0, 0);
    return buf_id;
}

static void create_dmabuf_buf(int cidx, uint32_t params_id, uint32_t buf_id, uint32_t w, uint32_t h) {
    wl_test_create_dmabuf(cidx, 18, params_id, buf_id, w, h, 0x34325241U, 0, 0);
}

static void send_set_cursor(int cidx, uint32_t ptr_id, uint32_t serial, uint32_t surf_id, int32_t hx, int32_t hy) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, serial); mb_u32(&m, surf_id); mb_i32(&m, hx); mb_i32(&m, hy);
    send_req(cidx, ptr_id, 0, &m);
}

static void send_attach_commit(int cidx, uint32_t surf_id, uint32_t buf_id, int32_t ax, int32_t ay) {
    wl_test_attach_commit(cidx, surf_id, buf_id, ax, ay, 0);
}

static void create_popup(int cidx, uint32_t parent_xdg, uint32_t surf_id, uint32_t xdg_id,
                         uint32_t pos_id, uint32_t pop_id,
                         int32_t ax, int32_t ay, int32_t w, int32_t h, int grab) {
    send_u32_1(cidx, 3, 0, surf_id);
    send_u32_2(cidx, 5, 2, xdg_id, surf_id);
    send_u32_1(cidx, 5, 1, pos_id);
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, w); mb_i32(&pm, h);
        send_req(cidx, pos_id, 1, &pm); /* set_size */
    }
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, ax); mb_i32(&pm, ay); mb_i32(&pm, 1); mb_i32(&pm, 1);
        send_req(cidx, pos_id, 2, &pm); /* set_anchor_rect */
    }
    send_u32_1(cidx, pos_id, 3, 5); /* anchor TOP_LEFT */
    send_u32_1(cidx, pos_id, 4, 8); /* gravity BOTTOM_RIGHT */
    send_u32_3(cidx, xdg_id, 2, pop_id, parent_xdg, pos_id);
    if (grab) send_u32_2(cidx, pop_id, 1, 7, 1);
    send_req(cidx, surf_id, 6, NULL); /* initial commit -> map */
}

/* ============================================================================
 * Suite 1: Protocol / serial / role errors & nativeGpuStatus bit 3
 * ============================================================================ */
static void test_suite1_protocol_and_roles(void) {
    reset_server_state();
    /* nativeGpuStatus bit 3 (ASurfaceControl) is always set on API 29+ */
    g_stub_available = 0;
    assert((Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(&g_mock_env, g_cls) & 8) == 8);
    g_stub_available = 1;

    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);

    /* 1a. Serial mismatch before pointer enter -> silent ignore, surface does NOT gain is_cursor */
    send_u32_1(0, 3, 0, 100); /* cursor candidate surf 100 */
    send_set_cursor(0, 8, 9999, 100, 2, 2);
    drain_client_out(0, tc.peer_fd);
    assert(!g_clients[0].dead);
    assert(find_ev(1, 0) < 0); /* no wl_display.error */
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s100 = surf_get(&g_clients[0], 100);
    assert(s100 && !s100->is_cursor && !s100->has_role);
    pthread_mutex_unlock(&g_lock);

    /* Enter pointer -> get real enter serial */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 10, 100.0f, 100.0f, 0);
    drain_client_out(0, tc.peer_fd);
    int ei = find_ev(8, 0); /* wl_pointer.enter */
    assert(ei >= 0);
    uint32_t enter_ser = g_evs[ei].args[0];
    assert(enter_ser != 0 && g_clients[0].ptr_enter_serial == enter_ser);

    /* Wrong serial while entered -> silent ignore */
    clear_evs();
    send_set_cursor(0, 8, enter_ser + 123, 100, 1, 1);
    drain_client_out(0, tc.peer_fd);
    assert(!g_clients[0].dead && find_ev(1, 0) < 0);
    assert(g_clients[0].cursor_mode == WL_CURSOR_UNSET);

    /* 1b. Staging cleanup when unassigned surface with SHM buffer is reassigned to toplevel */
    send_u32_1(0, 3, 0, 101);
    create_shm_buf(0, 200, 201, 16, 16, 0, 0xFF112233U);
    send_attach_commit(0, 101, 201, 0, 0);
    pthread_mutex_lock(&g_lock);
    struct wl_surf *s101 = surf_get(&g_clients[0], 101);
    assert(s101 && s101->cursor_pix != NULL && s101->cursor_has_buf == 1);
    pthread_mutex_unlock(&g_lock);
    send_u32_2(0, 5, 2, 102, 101); /* get_xdg_surface */
    send_u32_1(0, 102, 1, 103);    /* get_toplevel -> clears staging cursor_pix! */
    pthread_mutex_lock(&g_lock);
    s101 = surf_get(&g_clients[0], 101);
    assert(s101 && s101->cursor_pix == NULL && s101->cursor_has_buf == 0 && s101->win_idx >= 0);
    pthread_mutex_unlock(&g_lock);

    /* 1c. Permanent cursor role: set_cursor(100), then set_cursor(0), then get_subsurface(100) -> error! */
    send_set_cursor(0, 8, enter_ser, 100, 0, 0);
    send_set_cursor(0, 8, enter_ser, 0, 0, 0);
    pthread_mutex_lock(&g_lock);
    s100 = surf_get(&g_clients[0], 100);
    assert(s100 && s100->is_cursor == 1 && s100->has_role == 1);
    pthread_mutex_unlock(&g_lock);
    clear_evs();
    send_u32_3(0, 6, 1, 104, 100, 20); /* get_subsurface on cursor surface -> protocol error! */
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].dead);
    assert(find_ev(1, 0) >= 0);
    close(tc.peer_fd);

    /* 1d. Role conflict: set_cursor on toplevel surface -> WL_POINTER_ERROR_ROLE (0) */
    reset_server_state();
    tc = setup_client(0, 6);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 10, 100.0f, 100.0f, 0);
    drain_client_out(0, tc.peer_fd);
    enter_ser = g_clients[0].ptr_enter_serial;
    clear_evs();
    send_set_cursor(0, 8, enter_ser, 20, 0, 0); /* 20 is toplevel! */
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].dead);
    int erri = find_ev(1, 0);
    assert(erri >= 0 && g_evs[erri].args[0] == 8 && g_evs[erri].args[1] == 0);
    close(tc.peer_fd);

    /* 1e. Invalid object ID in set_cursor -> protocol error */
    reset_server_state();
    tc = setup_client(0, 6);
    clear_evs();
    send_set_cursor(0, 8, 1, 55555, 0, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].dead);
    assert(find_ev(1, 0) >= 0);
    close(tc.peer_fd);

    printf("  [PASS] Suite 1: protocol / serial / role errors & nativeGpuStatus bit 3\n");
}

/* ============================================================================
 * Suite 2: Pattern A & B SHM + immediate release + hotspot-only + offset + dmabuf
 * ============================================================================ */
static void test_suite2_patterns_hotspot_offset_dmabuf(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};
    /* Window scale 180 (1.5x) differs from global g_disp_scale120 (120) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 900, 600, 900, 600, 180, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    uint32_t enter_ser = g_clients[0].ptr_enter_serial;
    assert(enter_ser != 0);

    /* 2a. Pattern A: set_cursor -> attach(SHM ARGB8888 BGRA) -> commit */
    send_u32_1(0, 3, 0, 100);       /* cursor surf 100 */
    send_u32_2(0, 10, 1, 101, 100); /* get_fractional_scale(101, 100) */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    send_set_cursor(0, 8, enter_ser, 100, 4, 2);
    drain_client_out(0, tc.peer_fd);
    /* wl_surface.enter(output=9) sent ONCE, fractional_scale = 180 (focused win's raw_s120!) */
    assert(count_ev(100, 0) == 1);
    int fsi = find_ev(101, 0);
    assert(fsi >= 0 && g_evs[fsi].args[0] == 180);

    /* Attach 24x24 ARGB8888 buffer (BGRA 0x80112233 -> RGBA 0x80332211) */
    create_shm_buf(0, 200, 201, 24, 24, 0, 0x80112233U);
    clear_evs();
    int rgba_before = g_cnt_present_rgba;
    send_attach_commit(0, 100, 201, 0, 0);
    drain_client_out(0, tc.peer_fd);
    /* Immediate wl_buffer.release on commit BEFORE drain_soft_cursor! */
    assert(find_ev(201, 0) >= 0);

    run_pending();
    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_last_rgba.z == CURSOR_Z);
    assert(g_last_rgba.w_px == 24 && g_last_rgba.h_px == 24);
    /* BGRA 0x80112233 (A=80,R=11,G=22,B=33) -> RGBA (A=80,B=33,G=22,R=11) = 0x80332211 */
    assert(g_last_rgba.first_px == 0x80332211U);
    assert(g_last_rgba.premul_ok == 1);
    /* Center = (450, 300), scale=180 (1.5x): dw=36, dh=36, hx_d=6, hy_d=3 -> dx=444, dy=297 */
    assert(g_last_rgba.dw == 36 && g_last_rgba.dh == 36);
    assert(g_last_rgba.dx == 444 && g_last_rgba.dy == 297);

    /* 2b. Hotspot-only fast path -> ZERO wlgpu_present_rgba re-upload! */
    rgba_before = g_cnt_present_rgba;
    int move_before = g_cnt_cursor_move;
    send_set_cursor(0, 8, enter_ser, 100, 10, 8);
    assert(g_cursor.needs_sync == 0 && g_cursor.needs_move == 1);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_cnt_cursor_move == move_before + 1);
    /* hx_d = log_to_phys(10, 180) = 15, hy_d = log_to_phys(8, 180) = 12 -> dx=435, dy=288 */
    assert(g_last_move.dx == 435 && g_last_move.dy == 288 && g_last_move.visible == 1);
    /* Calling set_cursor again doesn't re-send wl_surface.enter */
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(100, 0) == 0);

    /* 2c. v5 wl_surface.offset(dx, dy) shifts hotspot by (-dx, -dy) with ZERO AHB re-upload */
    rgba_before = g_cnt_present_rgba;
    move_before = g_cnt_cursor_move;
    {
        struct msg_buf om = {.n = 0}; mb_i32(&om, 2); mb_i32(&om, -2);
        send_req(0, 100, 10, &om); /* offset(2, -2) -> hx=8, hy=10 */
        send_req(0, 100, 6, NULL); /* commit */
    }
    assert(g_clients[0].cursor_hx == 8 && g_clients[0].cursor_hy == 10);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_last_move.dx == 450 - 12 && g_last_move.dy == 300 - 15);

    /* 2d. Pattern B (attach -> commit -> set_cursor) + cached re-bind (s100 -> s110 -> s100) */
    send_u32_1(0, 3, 0, 110);
    create_shm_buf(0, 210, 211, 16, 16, 1, 0x00445566U); /* XRGB8888 -> alpha forced 0xFF! */
    send_attach_commit(0, 110, 211, 0, 0);
    rgba_before = g_cnt_present_rgba;
    send_set_cursor(0, 8, enter_ser, 110, 0, 0);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_last_rgba.w_px == 16 && g_last_rgba.h_px == 16);
    assert(g_last_rgba.first_px == 0xFF665544U);

    /* Re-bind cached s100 without re-committing -> uploads cached s100->cursor_pix */
    rgba_before = g_cnt_present_rgba;
    send_set_cursor(0, 8, enter_ser, 100, 0, 0);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_last_rgba.w_px == 24 && g_last_rgba.first_px == 0x80332211U);

    /* 2e. Dmabuf cursor: immediate release (done_fd < 0) & async pending_rel (done_fd >= 0) */
    create_dmabuf_buf(0, 220, 221, 32, 32);
    clear_evs();
    int rect_before = g_cnt_present_rect;
    send_attach_commit(0, 100, 221, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(g_cnt_present_rect == rect_before + 1);
    assert(g_last_rect.z == CURSOR_Z);
    assert(find_ev(221, 0) >= 0); /* released immediately when done_fd < 0 */

    int pfd[2];
    assert(pipe(pfd) == 0);
    g_stub_present_rect_done_fd = pfd[0];
    create_dmabuf_buf(0, 222, 223, 32, 32);
    clear_evs();
    send_attach_commit(0, 100, 223, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(223, 0) < 0); /* still pending on fence fd! */
    assert(g_nrels == 1 && g_rels[0].buf_id == 223);
    close(pfd[1]);
    close(tc.peer_fd);

    /* 2f. v4 wl_surface.attach(buf, dx, dy) adjusts hotspot on pre-v5 compositor */
    reset_server_state();
    tc = setup_client(0, 4);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    enter_ser = g_clients[0].ptr_enter_serial;
    send_u32_1(0, 3, 0, 100);
    send_set_cursor(0, 8, enter_ser, 100, 10, 10);
    create_shm_buf(0, 200, 201, 24, 24, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 100, 201, 3, -4); /* v4 attach offset -> hx=7, hy=14 */
    assert(g_clients[0].cursor_hx == 7 && g_clients[0].cursor_hy == 14);
    close(tc.peer_fd);

    printf("  [PASS] Suite 2: Pattern A/B SHM, immediate release, hotspot-only, offset, dmabuf\n");
}

/* ============================================================================
 * Suite 3: Hidden cursor + procedural default arrow + destroy / release
 * ============================================================================ */
static void test_suite3_hidden_and_default_arrow(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1000, 800, 1000, 800, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();

    /* Default arrow at 2.0x (scale120=240): size = 24 * 2 = 48px, valid premul RGBA, transparent far corner */
    assert(g_cnt_present_rgba == 1);
    assert(g_last_rgba.w_px == 48 && g_last_rgba.h_px == 48);
    assert(g_last_rgba.dw == 48 && g_last_rgba.dh == 48);
    assert(g_last_rgba.z == CURSOR_Z);
    assert(g_last_rgba.premul_ok == 1);
    assert(g_last_rgba.non_zero_px > 100 && g_last_rgba.non_zero_px < 48 * 48);
    assert(g_last_rgba.corner_px == 0x00000000U); /* top-right corner transparent */
    assert(g_cursor.def_pix != NULL && g_cursor.def_size_px == 48);

    uint32_t enter_ser = g_clients[0].ptr_enter_serial;

    /* set_cursor(0) hides cursor */
    int move_before = g_cnt_cursor_move;
    send_set_cursor(0, 8, enter_ser, 0, 0, 0);
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_last_move.visible == 0);

    /* Custom cursor surface with SHM buffer -> visible; NULL buffer attach -> hidden */
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 20, 20, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, 8, enter_ser, 100, 0, 0);
    assert(g_cursor.visible == 1);
    run_pending();
    assert(g_last_rgba.w_px == 20 && g_last_rgba.visible == 1);

    move_before = g_cnt_cursor_move;
    send_attach_commit(0, 100, 0, 0, 0); /* NULL buffer hides cursor */
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_cnt_cursor_move == move_before + 1 && g_last_move.visible == 0);

    /* Re-attach buffer -> visible again */
    send_attach_commit(0, 100, 201, 0, 0);
    assert(g_cursor.visible == 1);
    run_pending();
    assert(g_last_rgba.w_px == 20 && g_last_rgba.visible == 1);

    /* Destroy active cursor surface -> falls back to procedural default arrow */
    int rgba_before = g_cnt_present_rgba;
    send_req(0, 100, 0, NULL); /* wl_surface.destroy */
    assert(g_clients[0].cursor_mode == WL_CURSOR_UNSET && g_clients[0].cursor_surf_id == 0);
    assert(g_cursor.visible == 1);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before + 1);
    assert(g_last_rgba.w_px == 48 && g_last_rgba.h_px == 48);

    /* Hide again, then release last wl_pointer -> resets cursor_mode to UNSET -> default arrow restored */
    send_set_cursor(0, 8, enter_ser, 0, 0, 0);
    run_pending();
    assert(g_cursor.visible == 0);
    send_req(0, 8, 1, NULL); /* wl_pointer.release */
    assert(g_clients[0].cursor_mode == WL_CURSOR_UNSET && g_cursor.visible == 1);
    run_pending();
    assert(g_last_move.visible == 1);

    close(tc.peer_fd);
    printf("  [PASS] Suite 3: hidden cursor, procedural default arrow, surface destroy & pointer release\n");
}

/* ============================================================================
 * Suite 4: HiDPI & @fit math
 * ============================================================================ */
static void test_suite4_hidpi_and_fit_math(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};

    /* 4a. 2.0x HiDPI with set_buffer_scale(2) on 48x48 cursor, logical hotspot (4, 2) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1000, 800, 1000, 800, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    uint32_t enter_ser = g_clients[0].ptr_enter_serial;

    send_u32_1(0, 3, 0, 100);
    send_set_cursor(0, 8, enter_ser, 100, 4, 2);
    create_shm_buf(0, 200, 201, 48, 48, 0, 0xFFFFFFFFU);
    send_u32_1(0, 100, 8, 2); /* set_buffer_scale(2) -> logical 24x24 */
    send_attach_commit(0, 100, 201, 0, 0);
    run_pending();
    /* Center=(500,400), dw=48, dh=48, hx_d=8, hy_d=4 -> dx=492, dy=396 */
    assert(g_last_rgba.dw == 48 && g_last_rgba.dh == 48);
    assert(g_last_rgba.dx == 492 && g_last_rgba.dy == 396);

    /* 4b. 1.5x fractional with wp_viewport.set_destination(24, 24) on 36x36 buffer */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1000, 800, 1000, 800, 180, 0) == JNI_TRUE);
    send_u32_2(0, 11, 1, 105, 100); /* get_viewport(105, 100) */
    {
        struct msg_buf dm = {.n = 0}; mb_i32(&dm, 24); mb_i32(&dm, 24);
        send_req(0, 105, 2, &dm); /* set_destination(24, 24) */
    }
    create_shm_buf(0, 202, 203, 36, 36, 0, 0xFFFFFFFFU);
    send_u32_1(0, 100, 8, 1); /* scale=1, viewport dst=24x24 */
    send_attach_commit(0, 100, 203, 0, 0);
    run_pending();
    assert(g_last_rgba.w_px == 36 && g_last_rgba.dw == 36 && g_last_rgba.dh == 36);
    assert(g_last_rgba.dx == 500 - 6 && g_last_rgba.dy == 400 - 3);

    /* 4c. @fit scaling (phys=1920x1080, disp=960x540, eff_s120=240):
     * Cursor logical 24x24 -> virt 48x48 -> disp 24x24; hotspot (4,2) -> virt (8,4) -> disp (4,2).
     * Same nw1 & same uploaded buffer -> rescaled via wlgpu_cursor_move with ZERO AHB re-upload!
     * Move delta dxLog=10.0, dyLog=5.0 -> virt (+20,+10) -> disp (+10,+5), motion delta = exact (+10,+5) logical! */
    int rgba_before = g_cnt_present_rgba;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 960, 540, 1920, 1080, 240, 0) == JNI_TRUE);
    run_pending();
    assert(g_cnt_present_rgba == rgba_before);
    assert(g_last_move.dw == 24 && g_last_move.dh == 24);
    assert(g_cursor.uploaded_hx_d == 4 && g_cursor.uploaded_hy_d == 2);
    float x0 = g_cursor.x, y0 = g_cursor.y;
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, tc.win_id, 100, 10.0f, 5.0f);
    assert(fabsf(g_cursor.x - (x0 + 10.0f)) < 0.01f);
    assert(fabsf(g_cursor.y - (y0 + 5.0f)) < 0.01f);
    drain_client_out(0, tc.peer_fd);
    int rmi = find_ev(13, 0); /* zwp_relative_pointer_v1.relative_motion */
    assert(rmi >= 0);
    assert((int32_t)g_evs[rmi].args[2] == 10 * 256);
    assert((int32_t)g_evs[rmi].args[3] == 5 * 256);

    /* 4d. Default arrow clamping: min=24 (@fit 0.5x @ 120 -> 12 -> clamps to 24), max=96 (scale=600 -> 120 -> clamps to 96) */
    send_req(0, 100, 0, NULL); /* destroy custom cursor -> fallback to default arrow */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 960, 540, 1920, 1080, 120, 0) == JNI_TRUE);
    run_pending();
    assert(g_last_rgba.w_px == 24 && g_last_rgba.dw == 24);

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 1920, 1080, 1920, 1080, 600, 0) == JNI_TRUE);
    run_pending();
    assert(g_last_rgba.w_px == 96 && g_last_rgba.dw == 96);

    close(tc.peer_fd);
    printf("  [PASS] Suite 4: HiDPI, wp_viewport, @fit math & arrow size clamping\n");
}

/* ============================================================================
 * Suite 5: Animated cursor VSync throttling
 * ============================================================================ */
static void test_suite5_animated_cursor_vsync(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    uint32_t enter_ser = g_clients[0].ptr_enter_serial;

    send_u32_1(0, 3, 0, 100);
    send_set_cursor(0, 8, enter_ser, 100, 0, 0);
    create_shm_buf(0, 200, 201, 24, 24, 0, 0xFFFFFFFFU);

    /* Commit with frame callback 301 -> NOT fired immediately; CB_VSYNC queued */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    int vsync_before = g_cb_vsync_cnt;
    send_u32_1(0, 100, 3, 301); /* wl_surface.frame(301) */
    send_attach_commit(0, 100, 201, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(301, 0) < 0); /* throttled! */
    assert(g_cb_vsync_cnt == vsync_before + 1 && g_cb_vsync_last_wid == tc.win_id);

    /* nativeVsync fires 301 with exact timestamp */
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, tc.win_id, 4242LL * 1000000LL);
    drain_client_out(0, tc.peer_fd);
    int cbi = find_ev(301, 0);
    assert(cbi >= 0 && g_evs[cbi].args[0] == 4242);

    /* Detach window -> commit with frame callback 302 pauses without spinning or queuing CB_VSYNC */
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, tc.win_id);
    clear_evs();
    vsync_before = g_cb_vsync_cnt;
    send_u32_1(0, 100, 3, 302);
    send_attach_commit(0, 100, 201, 0, 0);
    run_pending();
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(302, 0) < 0);
    assert(g_cb_vsync_cnt == vsync_before);

    /* Re-attach surface -> resumes animation by queuing CB_VSYNC, then nativeVsync fires 302 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cb_vsync_cnt == vsync_before + 1);
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, tc.win_id, 5555LL * 1000000LL);
    drain_client_out(0, tc.peer_fd);
    cbi = find_ev(302, 0);
    assert(cbi >= 0 && g_evs[cbi].args[0] == 5555);

    close(tc.peer_fd);
    printf("  [PASS] Suite 5: animated cursor VSync throttling & detach/attach resume\n");
}

/* ============================================================================
 * Suite 6: Zero-overhead, lifecycle, detach/swap/focus & pos_seq convergence
 * ============================================================================ */
static int g_hook_win_id = 0;
static void mid_upload_move_hook(struct wlgpu_win *gw) {
    (void)gw;
    /* Runs OUTSIDE g_lock during wlgpu_present_rgba -> bumps pos_seq! */
    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, g_hook_win_id, 99, 25.0f, 15.0f);
}

static void test_suite6_zero_overhead_and_lifecycle(void) {
    reset_server_state();
    struct test_client tc1 = setup_client(0, 6);
    struct test_client tc2 = setup_client(1, 6);
    ANativeWindow nw1 = {1}, nw2 = {2}, nw3 = {3};

    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc1.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc2.win_id, (jobject)&nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);

    /* Zero overhead when off */
    assert(g_cursor.enabled == 0 && g_cursor.gpu == NULL && g_live_gws == 0);

    /* Physical mouse move seeds last_ptr_x/y -> zero jump when enabling soft cursor! */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc1.win_id, 0, 0, 10, 123.0f, 234.0f, 0);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc1.win_id, JNI_TRUE);
    assert(fabsf(g_cursor.x - 123.0f) < 0.01f && fabsf(g_cursor.y - 234.0f) < 0.01f);

    /* pos_seq convergence: move cursor mid-upload while g_lock is unlocked */
    g_hook_win_id = tc1.win_id;
    g_rgba_hook = mid_upload_move_hook;
    run_pending();
    assert(fabsf(g_cursor.x - 148.0f) < 0.01f && fabsf(g_cursor.y - 249.0f) < 0.01f);
    assert(g_cnt_cursor_move >= 1);
    assert(g_last_move.dx == 148 - g_cursor.uploaded_hx_d && g_last_move.dy == 249 - g_cursor.uploaded_hy_d);
    assert(g_cursor.needs_move == 0 && g_cursor.needs_sync == 0);

    /* Disable on WRONG winId is strict no-op */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc2.win_id, JNI_FALSE);
    assert(g_cursor.enabled == 1 && g_cursor.win_id == tc1.win_id && g_cursor.gpu != NULL);

    /* Switch window win1 -> win2 detaches old gpu outside g_lock and seeds center on win2 (no last_ptr) */
    int det_before = g_cnt_detach;
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc2.win_id, JNI_TRUE);
    assert(g_cnt_detach == det_before + 1);
    assert(g_cursor.win_id == tc2.win_id);
    assert(fabsf(g_cursor.x - 400.0f) < 0.01f && fabsf(g_cursor.y - 300.0f) < 0.01f);
    run_pending();
    assert(g_last_rgba.nw == &nw2);

    /* Focus loss hides cursor; focus gain restores cursor */
    int move_before = g_cnt_cursor_move;
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc2.win_id, JNI_FALSE);
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_cnt_cursor_move == move_before + 1 && g_last_move.visible == 0);

    move_before = g_cnt_cursor_move;
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc2.win_id, JNI_TRUE);
    assert(g_cursor.visible == 1);
    run_pending();
    assert(g_cnt_cursor_move == move_before + 1 && g_last_move.visible == 1);

    /* Surface swap nw2 -> nw3 detaches cursor gpu outside g_lock and re-presents on nw3 */
    det_before = g_cnt_detach;
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc2.win_id, (jobject)&nw3, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(g_cnt_detach == det_before + 1);
    assert(g_cursor.attached_nw == NULL);
    run_pending();
    assert(g_cursor.attached_nw == &nw3 && g_last_rgba.nw == &nw3);

    /* Detach surface detaches cursor gpu outside g_lock */
    det_before = g_cnt_detach;
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, tc2.win_id);
    assert(g_cnt_detach == det_before + 1 && g_cursor.attached_nw == NULL);

    /* Disable destroys gpu win -> zero live wlgpu_win */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc2.win_id, JNI_FALSE);
    run_pending();
    assert(g_cursor.enabled == 0 && g_cursor.gpu == NULL && g_live_gws == 0);

    /* Re-enable on win1 then destroy_win cleans up cleanly */
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc1.win_id, JNI_TRUE);
    run_pending();
    assert(g_live_gws == 1);
    send_req(0, 22, 0, NULL); /* xdg_toplevel.destroy */
    run_pending();
    assert(g_cursor.enabled == 0 && g_cursor.gpu == NULL && g_live_gws == 0);

    close(tc1.peer_fd);
    close(tc2.peer_fd);
    printf("  [PASS] Suite 6: zero-overhead, lifecycle, detach/swap/focus & pos_seq convergence\n");
}

/* ============================================================================
 * Suite 7: MoveDelta + locked/confined + Button/Axis/GestureAtCursor + getSoftCursorPos
 * ============================================================================ */
static void test_suite7_move_constraints_at_cursor_and_pos(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1};
    /* 2.0x HiDPI + 0.5x @fit -> disp 800x600, phys 1600x1200, logical 800x600 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 1600, 1200, 240, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();

    /* 7a. Direct wlgpu_cursor_move fast path on nativePointerMoveDelta (zero wake/drain needed!) */
    int move_before = g_cnt_cursor_move;
    int rgba_before = g_cnt_present_rgba;
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, tc.win_id, 100, 12.5f, -7.5f);
    assert(g_cnt_cursor_move == move_before + 1);
    assert(g_cnt_present_rgba == rgba_before);
    assert(fabsf(g_cursor.x - 412.5f) < 0.01f && fabsf(g_cursor.y - 292.5f) < 0.01f);

    /* 7b. getSoftCursorPos: visible vs active-but-hidden (IME tap-reshow!) vs disabled */
    struct wl_test_float_array fa = { .len = 2, .data = { 0, 0 } };
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc.win_id, (jfloatArray)&fa) == JNI_TRUE);
    assert(fabsf(fa.data[0] - 412.5f) < 0.01f && fabsf(fa.data[1] - 292.5f) < 0.01f);

    /* Client hides cursor -> returns FALSE, yet outXY STILL holds valid [x, y]! */
    send_set_cursor(0, 8, g_clients[0].ptr_enter_serial, 0, 0, 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc.win_id, (jfloatArray)&fa) == JNI_FALSE);
    assert(fabsf(fa.data[0] - 412.5f) < 0.01f && fabsf(fa.data[1] - 292.5f) < 0.01f);

    /* Wrong winId -> returns FALSE and [-1, -1] */
    assert(Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(
        &g_mock_env, g_cls, tc.win_id + 99, (jfloatArray)&fa) == JNI_FALSE);
    assert(fa.data[0] == -1.0f && fa.data[1] == -1.0f);

    /* Restore cursor via default arrow (destroy cursor? already unset? no, reset by client creating + destroying or re-enter) */
    send_u32_1(0, 3, 0, 100);
    create_shm_buf(0, 200, 201, 24, 24, 0, 0xFFFFFFFFU);
    send_attach_commit(0, 100, 201, 0, 0);
    send_set_cursor(0, 8, g_clients[0].ptr_enter_serial, 100, 0, 0);
    run_pending();
    assert(g_cursor.visible == 1);

    /* 7c. locked_pointer: hides cursor, MoveDelta keeps (x,y) fixed & emits unscaled 1:1 relative_motion,
     * ButtonAtCursor works in locked mode, unlock with cursor_position_hint warps cursor & restores visibility! */
    {
        struct msg_buf lm = {.n = 0};
        mb_u32(&lm, 300); mb_u32(&lm, 20); mb_u32(&lm, 8); mb_u32(&lm, 0); mb_u32(&lm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 1, &lm); /* lock_pointer(300, surf=20, ptr=8, null, PERSISTENT) */
    }
    assert(g_cursor.visible == 0);
    run_pending();
    assert(g_last_move.visible == 0);

    float lx = g_cursor.x, ly = g_cursor.y;
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, tc.win_id, 200, 33.0f, -17.0f);
    assert(g_cursor.x == lx && g_cursor.y == ly && g_cursor.visible == 0);
    drain_client_out(0, tc.peer_fd);
    assert(find_ev(8, 2) < 0); /* NO wl_pointer.motion while locked */
    int rmi = find_ev(13, 0);
    assert(rmi >= 0 && (int32_t)g_evs[rmi].args[2] == 33 * 256 && (int32_t)g_evs[rmi].args[3] == -17 * 256);

    /* ButtonAtCursor while locked dispatches button down/up onto locked focus */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 201, 0x110, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 202, 0x110, JNI_FALSE);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 3) == 2);

    /* Set cursor_position_hint(200.0, 150.0) logical, commit, then unlock -> cursor warps to (200, 150) & visible! */
    {
        struct msg_buf hm = {.n = 0}; mb_i32(&hm, 200 * 256); mb_i32(&hm, 150 * 256);
        send_req(0, 300, 1, &hm); /* set_cursor_position_hint */
        send_req(0, 20, 6, NULL); /* commit */
    }
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, tc.win_id);
    assert(g_cursor.visible == 1);
    assert(fabsf(g_cursor.x - 200.0f) < 0.01f && fabsf(g_cursor.y - 150.0f) < 0.01f);
    send_req(0, 300, 0, NULL); /* destroy locked_pointer */
    /* Re-enable constraints after unlock inhibition via click */
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 210, 0x110, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 211, 0x110, JNI_FALSE);

    /* 7d. confined_pointer: MoveDelta clamps cursor + region shrink on commit clamps & syncs cursor */
    send_u32_1(0, 3, 1, 310); /* create_region(310) */
    {
        struct msg_buf rm = {.n = 0}; mb_i32(&rm, 100); mb_i32(&rm, 100); mb_i32(&rm, 200); mb_i32(&rm, 200);
        send_req(0, 310, 1, &rm); /* region.add(100, 100, 200, 200) -> [100..300) */
    }
    {
        struct msg_buf cm = {.n = 0};
        mb_u32(&cm, 311); mb_u32(&cm, 20); mb_u32(&cm, 8); mb_u32(&cm, 310); mb_u32(&cm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 2, &cm); /* confine_pointer(311, 20, 8, reg=310) */
    }
    /* Move far right/down -> clamped to < 300 */
    Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(&g_mock_env, g_cls, tc.win_id, 220, 500.0f, 500.0f);
    assert(g_cursor.x >= 299.0f && g_cursor.x < 300.0f);
    assert(g_cursor.y >= 299.0f && g_cursor.y < 300.0f);

    /* Shrink confine region to [100..180) and commit -> cursor syncs to < 180 */
    send_u32_1(0, 3, 1, 312);
    {
        struct msg_buf rm = {.n = 0}; mb_i32(&rm, 100); mb_i32(&rm, 100); mb_i32(&rm, 80); mb_i32(&rm, 80);
        send_req(0, 312, 1, &rm);
    }
    send_u32_1(0, 311, 1, 312); /* confined_pointer.set_region(312) */
    send_req(0, 20, 6, NULL);   /* commit */
    assert(g_cursor.x >= 179.0f && g_cursor.x < 180.0f);
    assert(g_cursor.y >= 179.0f && g_cursor.y < 180.0f);
    send_req(0, 311, 0, NULL); /* destroy confined_pointer */

    /* 7e. ButtonAtCursor outside grabbed popup dismisses popup */
    create_popup(0, 21, 90, 91, 92, 93, 10, 10, 80, 60, 1); /* grabbed popup at [10..90) x [10..70) */
    struct wl_popup *gpop = &g_popups[surf_get(&g_clients[0], 90)->popup_idx];
    assert(gpop->grabbed == 1 && !gpop->done_sent);
    /* Cursor is around (179, 179), outside [10..90)x[10..70) -> ButtonAtCursor dismisses grabbed popup! */
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 225, 0x110, JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(&g_mock_env, g_cls, tc.win_id, 226, 0x110, JNI_FALSE);
    assert(gpop->done_sent == 1);

    /* 7f. AxisAtCursor lazily enters pointer if unfocused & emits axis */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 4, 230, 0.0f, 0.0f, 0); /* leave */
    assert(g_clients[0].focused_ptr_surf == 0);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 231, 15.0f, -5.0f, 1);
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].focused_ptr_surf == 20);
    assert(find_ev(8, 0) >= 0); /* wl_pointer.enter */
    assert(count_ev(8, 4) == 2); /* vertical + horizontal axis */

    /* 7f. GestureAtCursor: logical dxLog/dyLog NOT double-scaled under 2.0x HiDPI + @fit! */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 0, 300, 2, 0.0f, 0.0f, 1.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 1, 305, 2, 12.0f, -8.0f, 1.5f, 30.0f);
    Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
        &g_mock_env, g_cls, tc.win_id, PTR_GESTURE_PINCH, 2, 310, 2, 0.0f, 0.0f, 1.5f, 30.0f);
    drain_client_out(0, tc.peer_fd);
    int pbi = find_ev(17, 0);
    int pui = find_ev(17, 1);
    int pei = find_ev(17, 2);
    assert(pbi >= 0 && pui >= 0 && pei >= 0);
    assert((int32_t)g_evs[pui].args[1] == 12 * 256);  /* exact logical fixed, NOT double-scaled! */
    assert((int32_t)g_evs[pui].args[2] == -8 * 256);
    assert((int32_t)g_evs[pui].args[3] == 384);       /* 1.5 * 256 */
    assert((int32_t)g_evs[pui].args[4] == 30 * 256);

    close(tc.peer_fd);
    printf("  [PASS] Suite 7: MoveDelta, locked/confined, Button/Axis/GestureAtCursor, getSoftCursorPos\n");
}

/* ============================================================================
 * Suite 8: Unified API 29+ child-SC popups, dense Z-order, subsurface offset,
 *          implicit drag grab, hover-exit, and ungrabbed detach/reattach
 * ============================================================================ */
static void test_suite8_unified_sc_popups(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    ANativeWindow nw1 = {1}, nw2 = {2};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    create_shm_buf(0, 200, 201, 200, 100, 0, 0xFF112233U);
    create_shm_buf(0, 202, 203, 50, 40, 0, 0xFF445566U);

    /* 8a. Create 3 ungrabbed popups P1(100,80), P2(150,120), P3(200,160) -> dense ranks 20000, 20512, 21024 */
    create_popup(0, 21, 50, 51, 52, 53, 100, 80, 200, 100, 0);
    create_popup(0, 21, 60, 61, 62, 63, 150, 120, 200, 100, 0);
    create_popup(0, 21, 70, 71, 72, 73, 200, 160, 200, 100, 0);
    struct wl_popup *p1 = &g_popups[surf_get(&g_clients[0], 50)->popup_idx];
    struct wl_popup *p2 = &g_popups[surf_get(&g_clients[0], 60)->popup_idx];
    struct wl_popup *p3 = &g_popups[surf_get(&g_clients[0], 70)->popup_idx];
    assert(p1->z_base == POPUP_BASE_Z + 0 * POPUP_Z_STRIDE);
    assert(p2->z_base == POPUP_BASE_Z + 1 * POPUP_Z_STRIDE);
    assert(p3->z_base == POPUP_BASE_Z + 2 * POPUP_Z_STRIDE);
    assert(p3->z_base < CURSOR_Z);
    assert(popup_host_nw(p1) == &nw1);

    /* Commit buffer on P1 -> presented onto parent nw1 at (100, 80) with z=20000 */
    send_attach_commit(0, 50, 201, 0, 0);
    assert(g_last_shm.nw == &nw1 && g_last_shm.dx == 100 && g_last_shm.dy == 80 && g_last_shm.z == 20000);
    send_attach_commit(0, 60, 201, 0, 0);
    assert(g_last_shm.nw == &nw1 && g_last_shm.dx == 150 && g_last_shm.dy == 120 && g_last_shm.z == 20512);
    send_attach_commit(0, 70, 201, 0, 0);
    assert(g_last_shm.nw == &nw1 && g_last_shm.dx == 200 && g_last_shm.dy == 160 && g_last_shm.z == 21024);

    /* 8b. Subsurface S(80) inside P1 at logical (20, 15) -> disp (120, 95), z=20001, no double-subtract in surf_local_fixed! */
    send_u32_1(0, 3, 0, 80);          /* create_surface(80) */
    send_u32_3(0, 6, 1, 81, 80, 50);  /* get_subsurface(81, 80, parent=50) */
    {
        struct msg_buf pm = {.n = 0}; mb_i32(&pm, 20); mb_i32(&pm, 15);
        send_req(0, 81, 1, &pm);      /* set_position(20, 15) */
    }
    send_attach_commit(0, 80, 203, 0, 0); /* cached on synced sub */
    send_req(0, 50, 6, NULL);             /* parent P1 commit -> applies sub */
    assert(g_last_shm.nw == &nw1 && g_last_shm.dx == 120 && g_last_shm.dy == 95 && g_last_shm.z == 20001);
    /* Verify surf_local_fixed on subsurface S at window Display (125, 100) -> exact (5, 5) logical! */
    int32_t sfx = 0, sfy = 0;
    pthread_mutex_lock(&g_lock);
    surf_local_fixed(&g_clients[0], &g_wins[tc.win_idx], 0, 80, 125.0f, 100.0f, 120, &sfx, &sfy);
    pthread_mutex_unlock(&g_lock);
    assert(sfx == 5 * 256 && sfy == 5 * 256);

    /* 8c. Raising occluded P1 via click re-normalizes dense ranks: P2=20000, P3=20512, P1=21024 */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 1, 50, 110.0f, 90.0f, 0x110);
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 2, 51, 110.0f, 90.0f, 0x110);
    assert(p2->z_base == 20000 && p3->z_base == 20512 && p1->z_base == 21024);
    run_pending();

    /* Dismiss/destroy middle popup P3 -> remaining re-normalized: P2=20000, P1=20512 */
    send_req(0, 73, 0, NULL); /* destroy P3 */
    assert(p2->z_base == 20000 && p1->z_base == 20512);

    /* 8d. Implicit popup drag grab: press inside P1, drag outside P1, release outside P1 */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 1, 60, 110.0f, 90.0f, 0x110);
    assert(g_clients[0].focused_ptr_surf == 50);
    assert(g_clients[0].ptr_grab_popup_id == p1->popup_id);
    /* Drag far outside P1 to (10, 10) -> STILL focused on P1 with local coords (-90, -70)! */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 61, 10.0f, 10.0f, 0);
    assert(g_clients[0].focused_ptr_surf == 50);
    drain_client_out(0, tc.peer_fd);
    int mi = find_ev(8, 2); /* wl_pointer.motion */
    assert(mi >= 0 && (int32_t)g_evs[mi].args[1] == -90 * 256 && (int32_t)g_evs[mi].args[2] == -70 * 256);
    /* Button UP outside P1 -> delivered to P1 & clears ptr_grab_popup_id */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 2, 62, 10.0f, 10.0f, 0x110);
    assert(g_clients[0].ptr_grab_popup_id == 0);
    /* Next move at (10, 10) enters parent window surface 20 */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 63, 10.0f, 10.0f, 0);
    assert(g_clients[0].focused_ptr_surf == 20);

    /* 8e. ACTION_HOVER_EXIT (kind=4, popupId=0) while focused on popup P1 emits wl_pointer.leave(50)! */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 70, 110.0f, 90.0f, 0);
    assert(g_clients[0].focused_ptr_surf == 50);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 4, 71, 0.0f, 0.0f, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_clients[0].focused_ptr_surf == 0);
    int li = find_ev(8, 1); /* wl_pointer.leave */
    assert(li >= 0 && g_evs[li].args[1] == 50);

    /* 8f. Ungrabbed popups survive nativeDetachSurface (detaching gpu+sub off old_nw) & reattach on nw2 */
    int det_before = g_cnt_detach;
    Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_mock_env, g_cls, tc.win_id);
    assert(!p1->done_sent && !p2->done_sent);
    /* Detached: p1->gpu + sub(80) + p2->gpu = at least 3 layers */
    assert(g_cnt_detach >= det_before + 3);
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    assert(p1->needs_resync == 1 && p2->needs_resync == 1);
    int sr_before = g_cnt_set_rect;
    run_pending();
    assert(g_cnt_set_rect > sr_before);
    assert(g_last_set_rect.nw == &nw2);

    /* Popup frame callback fires on nativeVsync via parent nw */
    send_u32_1(0, 50, 3, 401); /* frame(401) on P1 */
    send_req(0, 50, 6, NULL);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_mock_env, g_cls, tc.win_id, 7777LL * 1000000LL);
    drain_client_out(0, tc.peer_fd);
    int fci = find_ev(401, 0);
    assert(fci >= 0 && g_evs[fci].args[0] == 7777);
    close(tc.peer_fd);

    printf("  [PASS] Suite 8: unified child-SC popups, dense Z, sub offset, drag grab & hover-exit\n");
}

/* ============================================================================
 * Suite 9: Atomic Ctrl+Wheel fallback (nativePointerCtrlWheelAtCursor) & lock/version guards
 * ============================================================================ */
static void test_suite9_ctrl_wheel_at_cursor(void) {
    reset_server_state();
    struct test_client tc = setup_client(0, 6);
    send_u32_1(0, 7, 1, 19); /* seat.get_keyboard(19) */
    ANativeWindow nw1 = {1};
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_mock_env, g_cls, tc.win_id, (jobject)&nw1, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    run_pending();
    /* Establish keyboard focus and CapsLock|NumLock = 18 */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 10, 0, 0, 0, 18);
    drain_client_out(0, tc.peer_fd);
    clear_evs();

    struct wl_client *c = &g_clients[0];

    /* 9a. Exact atomic wire sequence for steps=-1 (wheel UP -> zoom IN) and zero client state mutation */
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 500, -1);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 8);
    assert(g_evs[0].obj == 19 && g_evs[0].op == 3 && g_evs[0].args[1] == 500U && g_evs[0].args[2] == 29U && g_evs[0].args[3] == 1U);
    assert(g_evs[1].obj == 19 && g_evs[1].op == 4 && g_evs[1].args[1] == WL_VIRT_MOD_CTRL && g_evs[1].args[3] == 18U);
    assert(g_evs[2].obj == 8  && g_evs[2].op == 6 && g_evs[2].args[0] == 0U);
    assert(g_evs[3].obj == 8  && g_evs[3].op == 8 && g_evs[3].args[0] == 0U && (int32_t)g_evs[3].args[1] == -1);
    assert(g_evs[4].obj == 8  && g_evs[4].op == 4 && g_evs[4].args[0] == 500U && g_evs[4].args[1] == 0U && (int32_t)g_evs[4].args[2] == -3840);
    assert(g_evs[5].obj == 8  && g_evs[5].op == 5);
    assert(g_evs[6].obj == 19 && g_evs[6].op == 3 && g_evs[6].args[1] == 500U && g_evs[6].args[2] == 29U && g_evs[6].args[3] == 0U);
    assert(g_evs[7].obj == 19 && g_evs[7].op == 4 && g_evs[7].args[1] == 0U && g_evs[7].args[3] == 18U);
    assert(c->mods_depressed == 0U && c->phys_mods_depressed == 0U && c->virt_mods_depressed == 0U);
    assert(c->virt_keys_down == 0U && c->nkeys_down == 0 && c->mods_locked == 18U);
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) assert(c->virt_wire_keys[m] == 0U);

    /* 9b. Existing physical Shift is preserved during temporary Ctrl overlay */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 504, 42, 1, WL_VIRT_MOD_SHIFT, 18);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 505, 1);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 8);
    assert(g_evs[1].obj == 19 && g_evs[1].op == 4 && g_evs[1].args[1] == (WL_VIRT_MOD_SHIFT | WL_VIRT_MOD_CTRL) && g_evs[1].args[3] == 18U);
    assert(g_evs[3].obj == 8  && g_evs[3].op == 8 && (int32_t)g_evs[3].args[1] == 1);
    assert(g_evs[4].obj == 8  && g_evs[4].op == 4 && (int32_t)g_evs[4].args[2] == 3840);
    assert(g_evs[7].obj == 19 && g_evs[7].op == 4 && g_evs[7].args[1] == WL_VIRT_MOD_SHIFT && g_evs[7].args[3] == 18U);
    assert(c->mods_depressed == WL_VIRT_MOD_SHIFT && c->phys_mods_depressed == WL_VIRT_MOD_SHIFT);
    assert(c->nkeys_down == 1 && c->keys_down[0] == 42U);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 506, 42, 0, 0, 18);
    drain_client_out(0, tc.peer_fd);

    /* 9c. Physical Left-Ctrl (29) or Right-Ctrl (97) already held -> ZERO extra Ctrl events */
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 510, 29, 1, WL_VIRT_MOD_CTRL, 18);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 511, -2);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(19, 3) == 0 && count_ev(19, 4) == 0);
    assert(g_nevs == 4);
    assert(g_evs[0].obj == 8 && g_evs[0].op == 6 && g_evs[0].args[0] == 0U);
    assert(g_evs[1].obj == 8 && g_evs[1].op == 8 && (int32_t)g_evs[1].args[1] == -2);
    assert(g_evs[2].obj == 8 && g_evs[2].op == 4 && (int32_t)g_evs[2].args[2] == -7680);
    assert(g_evs[3].obj == 8 && g_evs[3].op == 5);
    assert(c->mods_depressed == WL_VIRT_MOD_CTRL && c->phys_mods_depressed == WL_VIRT_MOD_CTRL && c->nkeys_down == 1);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 512, 29, 0, 0, 18);
    drain_client_out(0, tc.peer_fd);

    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 515, 97, 1, WL_VIRT_MOD_CTRL, 18);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 516, -1);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(19, 3) == 0 && count_ev(19, 4) == 0 && count_ev(8, 4) == 1);
    assert(c->mods_depressed == WL_VIRT_MOD_CTRL && c->nkeys_down == 1 && c->keys_down[0] == 97U);
    Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, tc.win_id, 517, 97, 0, 0, 18);
    drain_client_out(0, tc.peer_fd);

    /* 9d. Virtual Ctrl already held -> ZERO extra Ctrl events and virt state untouched */
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, tc.win_id, WL_VIRT_MOD_CTRL);
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 520, 1);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(19, 3) == 0 && count_ev(19, 4) == 0 && count_ev(8, 4) == 1);
    assert(c->virt_mods_depressed == WL_VIRT_MOD_CTRL && c->virt_keys_down == WL_VIRT_MOD_CTRL);
    assert(c->virt_wire_keys[0] == 29U && c->mods_depressed == WL_VIRT_MOD_CTRL);
    Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(&g_mock_env, g_cls, tc.win_id, 0);
    drain_client_out(0, tc.peer_fd);

    /* 9e. Clamping [-4, 4] and 0 no-op */
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 525, 0);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 0);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 526, -10);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 8);
    assert((int32_t)g_evs[3].args[1] == -4 && (int32_t)g_evs[4].args[2] == -15360);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 527, 9);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 8);
    assert((int32_t)g_evs[3].args[1] == 4 && (int32_t)g_evs[4].args[2] == 15360);

    /* 9f. Unfocused window does NOT steal keyboard focus or inject Ctrl */
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc.win_id, JNI_FALSE);
    drain_client_out(0, tc.peer_fd);
    assert(g_wins[tc.win_idx].focused == 0 && c->focused_kb_surf == 0);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 530, -1);
    drain_client_out(0, tc.peer_fd);
    assert(c->focused_kb_surf == 0);
    assert(count_ev(19, 1) == 0 && count_ev(19, 3) == 0 && count_ev(19, 4) == 0);
    assert(find_ev(8, 0) >= 0); /* lazily entered pointer on surface 20 */
    assert(count_ev(8, 8) == 1 && count_ev(8, 4) == 1);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, g_cls, tc.win_id, JNI_TRUE);
    drain_client_out(0, tc.peer_fd);

    /* 9g. Locked pointer suppresses wl_pointer.motion on AxisAtCursor & CtrlWheelAtCursor */
    Java_today_honkai_oronix_WaylandServer_nativePointer(&g_mock_env, g_cls, tc.win_id, 0, 0, 535, 300.0f, 200.0f, 0);
    {
        struct msg_buf lm = {.n = 0};
        mb_u32(&lm, 300); mb_u32(&lm, 20); mb_u32(&lm, 8); mb_u32(&lm, 0); mb_u32(&lm, PTR_LIFETIME_PERSISTENT);
        send_req(0, 14, 1, &lm); /* lock_pointer */
    }
    drain_client_out(0, tc.peer_fd);
    /* Perturb g_cursor.x/y slightly while locked to verify neither call emits wl_pointer.motion */
    g_cursor.x = 550.0f; g_cursor.y = 450.0f;
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 540, 15.0f, 0.0f, 1);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 2) == 0 && count_ev(8, 4) == 1);

    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, tc.win_id, 541, -1);
    drain_client_out(0, tc.peer_fd);
    assert(count_ev(8, 2) == 0 && count_ev(8, 4) == 1 && count_ev(19, 3) == 2 && count_ev(19, 4) == 2);
    Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(&g_mock_env, g_cls, tc.win_id);
    send_req(0, 300, 0, NULL);

    /* 9g2. Non-finite / overflow values passed to nativePointerAxisAtCursor are safely ignored */
    drain_client_out(0, tc.peer_fd);
    clear_evs();
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 545, INFINITY, 0.0f, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 546, -INFINITY, 0.0f, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 547, 0.0f, INFINITY, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 548, 0.0f, -INFINITY, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 549, NAN, 0.0f, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 550, 0.0f, NAN, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 551, 1e7f, 0.0f, 1);
    Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(&g_mock_env, g_cls, tc.win_id, 552, 0.0f, -1e7f, 1);
    drain_client_out(0, tc.peer_fd);
    assert(g_nevs == 0);

    /* 9h. wl_seat v4 client omits v5 axis_source, axis_discrete & frame */
    {
        int sv[2];
        assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sv) == 0);
        pthread_mutex_lock(&g_lock);
        struct wl_client *c1 = &g_clients[1];
        memset(c1, 0, sizeof(*c1));
        c1->in_use = 1; c1->fd = sv[0]; c1->next_srv_id = WL_SERVER_ID_START;
        obj_set(c1, 1, OBJ_DISPLAY, 1, NULL, 0);
        pthread_mutex_unlock(&g_lock);
        send_u32_1(1, 1, 1, 2);
        struct { uint32_t g; const char *n; uint32_t v; uint32_t id; } b4[] = {
            { G_COMPOSITOR, "wl_compositor", 4, 3 },
            { G_XDG_BASE,   "xdg_wm_base",   3, 5 },
            { G_SEAT,       "wl_seat",       4, 7 },
        };
        for (size_t i = 0; i < 3; i++) {
            struct msg_buf m = {.n = 0};
            mb_u32(&m, b4[i].g); mb_str(&m, b4[i].n); mb_u32(&m, b4[i].v); mb_u32(&m, b4[i].id);
            send_req(1, 2, 0, &m);
        }
        send_u32_1(1, 7, 0, 8);  /* pointer v4 */
        send_u32_1(1, 7, 1, 19); /* keyboard v4 */
        send_u32_1(1, 3, 0, 20);
        send_u32_2(1, 5, 2, 21, 20);
        send_u32_1(1, 21, 1, 22);
        send_req(1, 20, 6, NULL);
        int wid1 = g_wins[surf_get(&g_clients[1], 20)->win_idx].win_id;
        ANativeWindow nw2 = {2};
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_mock_env, g_cls, wid1, (jobject)&nw2, 800, 600, 800, 600, 120, 0) == JNI_TRUE);
        Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(&g_mock_env, g_cls, wid1, JNI_TRUE);
        Java_today_honkai_oronix_WaylandServer_nativeKey(&g_mock_env, g_cls, wid1, 10, 0, 0, 0, 0);
        drain_client_out(1, sv[1]);
        clear_evs();

        Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(&g_mock_env, g_cls, wid1, 600, -1);
        drain_client_out(1, sv[1]);
        assert(g_nevs == 5);
        assert(g_evs[0].obj == 19 && g_evs[0].op == 3 && g_evs[0].args[2] == 29U && g_evs[0].args[3] == 1U);
        assert(g_evs[1].obj == 19 && g_evs[1].op == 4 && g_evs[1].args[1] == WL_VIRT_MOD_CTRL);
        assert(g_evs[2].obj == 8  && g_evs[2].op == 4 && (int32_t)g_evs[2].args[2] == -3840);
        assert(g_evs[3].obj == 19 && g_evs[3].op == 3 && g_evs[3].args[2] == 29U && g_evs[3].args[3] == 0U);
        assert(g_evs[4].obj == 19 && g_evs[4].op == 4 && g_evs[4].args[1] == 0U);
        assert(count_ev(8, 5) == 0 && count_ev(8, 6) == 0 && count_ev(8, 8) == 0);
        close(sv[1]);
    }

    close(tc.peer_fd);
    printf("  [PASS] Suite 9: atomic Ctrl+Wheel fallback (wire seq, mods, clamping, unfocused, lock, v4)\n");
}

int main(void) {
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .call_static_void = mock_call_static_void,
    });
    g_cls = (jclass)1;
    g_mid_vsync = (jmethodID)4;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;

    printf("Running wl_cursor_test (9 suites)...\n");
    test_suite1_protocol_and_roles();
    test_suite2_patterns_hotspot_offset_dmabuf();
    test_suite3_hidden_and_default_arrow();
    test_suite4_hidpi_and_fit_math();
    test_suite5_animated_cursor_vsync();
    test_suite6_zero_overhead_and_lifecycle();
    test_suite7_move_constraints_at_cursor_and_pos();
    test_suite8_unified_sc_popups();
    test_suite9_ctrl_wheel_at_cursor();
    reset_server_state();
    assert(g_live_gws == 0 && g_live_gbufs == 0);
    printf("ALL wl_cursor tests passed! (9/9 suites)\n");
    return 0;
}
