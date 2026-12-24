/*
 * Shared host-side Wayland test harness implementation.
 */
#include "wl_test_harness.h"
#include <assert.h>

#define WLGPU_TEST_BUF_MAGIC 0x574C4742

/* ============================================================================
 * 1. Mock wlgpu backend
 * ============================================================================ */

struct wl_test_gpu_state g_wl_gpu = {
    .present_rect_done_fd = -1,
};

static _Thread_local int t_op_locks_held = 0;

void wl_test_assert_glock_unlocked(const char *where) {
    int rc = pthread_mutex_trylock(&g_lock);
    if (rc != 0) {
        fprintf(stderr, "FAIL: g_lock WAS HELD inside %s (trylock=%d)\n", where, rc);
        abort();
    }
    pthread_mutex_unlock(&g_lock);
}

static void maybe_assert_glock_unlocked(const char *where) {
    if (g_wl_gpu.check_glock_unlocked) wl_test_assert_glock_unlocked(where);
}

static void enter_op_lock(struct wlgpu_win *gw, const char *where) {
    if (g_wl_gpu.check_nested_op_lock && t_op_locks_held != 0) {
        fprintf(stderr, "FAIL: nested op_lock acquisition inside %s (held=%d)\n",
                where, t_op_locks_held);
        abort();
    }
    pthread_mutex_lock(&gw->op_lock);
    t_op_locks_held++;
}

static void leave_op_lock(struct wlgpu_win *gw) {
    t_op_locks_held--;
    pthread_mutex_unlock(&gw->op_lock);
}

static int lock_op_if_valid(struct wlgpu_win *gw, uint32_t expected_gen, const char *where) {
    maybe_assert_glock_unlocked(where);
    if (!gw) return 0;
    enter_op_lock(gw, where);
    if (__atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
        __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0) {
        leave_op_lock(gw);
        return 0;
    }
    return 1;
}

void wl_test_gpu_reset(void) {
    int live_gws = __atomic_load_n(&g_wl_gpu.live_gws, __ATOMIC_ACQUIRE);
    int live_gbufs = __atomic_load_n(&g_wl_gpu.live_gbufs, __ATOMIC_ACQUIRE);
    memset(&g_wl_gpu, 0, sizeof(g_wl_gpu));
    g_wl_gpu.present_rect_done_fd = -1;
    __atomic_store_n(&g_wl_gpu.live_gws, live_gws, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.live_gbufs, live_gbufs, __ATOMIC_RELEASE);
}

void wl_test_gpu_enable_mock(int check_glock_unlocked) {
    wl_test_gpu_reset();
    g_wl_gpu.available = 1;
    g_wl_gpu.sync_fd_flags = 1;
    g_wl_gpu.present_rect_rc = 1;
    g_wl_gpu.present_try_rc = 1;
    g_wl_gpu.present_shm_rc = 1;
    g_wl_gpu.present_rgba_rc = 1;
    g_wl_gpu.check_glock_unlocked = check_glock_unlocked;
}

void wl_test_gpu_simulate_tx_complete(struct wlgpu_win *gw, uint64_t latch_us) {
    assert(gw != NULL);
    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    if (!gw->destroyed) {
        gw->tx_done_us = latch_us;
        gw->tx_done_seq++;
        if (gw->ext_wake) {
            gw->ext_wake = 0;
            do_wake = 1;
        }
    }
    pthread_mutex_unlock(&gw->lock);
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wl_gpu.wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
}

int wlgpu_init_target(const char *p, int target_mode) {
    maybe_assert_glock_unlocked("wlgpu_init_target");
    __atomic_fetch_add(&g_wl_gpu.cnt_init_target, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_init_target_mode = target_mode;
    snprintf(g_wl_gpu.last_init_path, sizeof(g_wl_gpu.last_init_path), "%s", p ? p : "");
    if (g_wl_gpu.init_target_fail ||
        (target_mode != WLGPU_TARGET_CUSTOM_ICD && target_mode != WLGPU_TARGET_SYSVK) ||
        (target_mode == WLGPU_TARGET_CUSTOM_ICD && (!p || !p[0]))) {
        g_wl_gpu.available = 0;
        g_wl_gpu.driver_mode = WLGPU_MODE_NONE;
        g_wl_gpu.has_drm_mod = 0;
        return 0;
    }
    g_wl_gpu.available = 1;
    g_wl_gpu.has_drm_mod = 1;
    g_wl_gpu.driver_mode = (target_mode == WLGPU_TARGET_SYSVK) ? WLGPU_MODE_SYSVK : WLGPU_MODE_TURNIP;
    return 1;
}
int wlgpu_init(const char *p) {
    maybe_assert_glock_unlocked("wlgpu_init");
    __atomic_fetch_add(&g_wl_gpu.cnt_init, 1, __ATOMIC_RELAXED);
    snprintf(g_wl_gpu.last_init_path, sizeof(g_wl_gpu.last_init_path), "%s", p ? p : "");
    return g_wl_gpu.available;
}
void wlgpu_shutdown(void) {
    maybe_assert_glock_unlocked("wlgpu_shutdown");
    __atomic_fetch_add(&g_wl_gpu.cnt_shutdown, 1, __ATOMIC_RELAXED);
    g_wl_gpu.available = 0;
    g_wl_gpu.driver_mode = WLGPU_MODE_NONE;
    g_wl_gpu.has_drm_mod = 0;
}
int wlgpu_available(void) { return g_wl_gpu.available; }
int wlgpu_driver_mode(void) { return g_wl_gpu.available ? g_wl_gpu.driver_mode : WLGPU_MODE_NONE; }
int wlgpu_has_ubwc(void) { return g_wl_gpu.available && g_wl_gpu.has_ubwc; }
int wlgpu_has_drm_mod(void) { return g_wl_gpu.available && g_wl_gpu.has_drm_mod; }
int wlgpu_has_afbc(void) { return g_wl_gpu.available && g_wl_gpu.has_afbc; }
int wlgpu_has_sync_fd(void) { return g_wl_gpu.available ? g_wl_gpu.sync_fd_flags : 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_copy_last_error(char *out, size_t cap) {
    if (out && cap > 0) out[0] = '\0';
}
int wlgpu_probe_system_vulkan(char *out_buf, size_t out_cap) {
    maybe_assert_glock_unlocked("wlgpu_probe_system_vulkan");
    __atomic_fetch_add(&g_wl_gpu.cnt_probe_sysvk, 1, __ATOMIC_RELAXED);
    if (!out_buf || out_cap == 0) return 0;
    const char *msg = g_wl_gpu.probe_sysvk_reply
        ? g_wl_gpu.probe_sysvk_reply
        : "dev=MockGPU api=1.3.296 drv=0x1 mem_fd=1 dmabuf=1 drm_mod=1 ahb=1 fence_fd=1 sem_fd=1 sync_fd=1 lin_mod=1";
    snprintf(out_buf, out_cap, "%s", msg);
    return strncmp(msg, "err=", 4) != 0;
}
void wlgpu_set_wake_cb(void (*cb)(void)) { __atomic_store_n(&g_wl_gpu.wake_cb, cb, __ATOMIC_RELEASE); }
void wlgpu_wait_idle(void) { maybe_assert_glock_unlocked("wlgpu_wait_idle"); }

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)o; (void)s; (void)f; (void)m;
    maybe_assert_glock_unlocked("wlgpu_import_dmabuf");
    if (!g_wl_gpu.available) {
        if (fd >= 0) close(fd);
        return NULL;
    }
    __atomic_fetch_add(&g_wl_gpu.cnt_import, 1, __ATOMIC_RELAXED);
    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->magic = WLGPU_TEST_BUF_MAGIC;
    b->fd = fd;
    b->w = w;
    b->h = h;
    __atomic_fetch_add(&g_wl_gpu.live_gbufs, 1, __ATOMIC_RELAXED);
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    maybe_assert_glock_unlocked("wlgpu_free_dmabuf");
    if (!b) return;
    assert(b->magic == WLGPU_TEST_BUF_MAGIC);
    b->magic = 0;
    if (b->fd >= 0) close(b->fd);
    free(b);
    __atomic_fetch_add(&g_wl_gpu.cnt_free_dmabuf, 1, __ATOMIC_RELAXED);
    __atomic_fetch_sub(&g_wl_gpu.live_gbufs, 1, __ATOMIC_RELAXED);
}

struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (*winp) return *winp;
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    assert(gw != NULL);
    gw->refs = 1;
    pthread_mutex_init(&gw->op_lock, NULL);
    pthread_mutex_init(&gw->lock, NULL);
    __atomic_fetch_add(&g_wl_gpu.live_gws, 1, __ATOMIC_RELAXED);
    *winp = gw;
    return gw;
}

void wlgpu_win_ref(struct wlgpu_win *gw) {
    if (gw) __atomic_fetch_add(&gw->refs, 1, __ATOMIC_RELAXED);
}

void wlgpu_win_unref(struct wlgpu_win *gw) {
    if (!gw) return;
    if (__atomic_sub_fetch(&gw->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        pthread_mutex_destroy(&gw->lock);
        pthread_mutex_destroy(&gw->op_lock);
        free(gw);
        __atomic_fetch_sub(&g_wl_gpu.live_gws, 1, __ATOMIC_RELAXED);
    }
}

uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *gw) {
    if (!gw) return 0U;
    pthread_mutex_lock(&gw->lock);
    uint32_t gen = __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    pthread_mutex_unlock(&gw->lock);
    return gen;
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}

void wlgpu_win_set_tx_wake(struct wlgpu_win *gw, int ext_vsync, int wake) {
    if (!gw) return;
    pthread_mutex_lock(&gw->lock);
    gw->ext_vsync = ext_vsync ? 1 : 0;
    gw->ext_wake = (ext_vsync && wake) ? 1 : 0;
    pthread_mutex_unlock(&gw->lock);
}

void wlgpu_win_set_stream_culled(struct wlgpu_win *gw, int culled) {
    if (!gw) return;
    __atomic_store_n(&gw->stream_culled, culled ? 1 : 0, __ATOMIC_RELEASE);
}

uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *gw, uint64_t *out_us) {
    if (!gw) {
        if (out_us) *out_us = 0;
        return 0U;
    }
    struct wlgpu_win *w = (struct wlgpu_win *)gw;
    pthread_mutex_lock(&w->lock);
    uint32_t seq = w->tx_done_seq;
    if (out_us) *out_us = w->tx_done_us;
    pthread_mutex_unlock(&w->lock);
    return seq;
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b;
    if (out_done_fd) *out_done_fd = -1;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rect")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_rect, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    g_wl_gpu.last_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1, .hz = hz
    };
    if (out_done_fd && g_wl_gpu.present_rect_done_fd >= 0) {
        *out_done_fd = g_wl_gpu.present_rect_done_fd;
        g_wl_gpu.present_rect_done_fd = -1;
    }
    gw->attached = 1;
    gw->has_slot = 1;
    if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
        if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
            __atomic_store_n(&g_wl_gpu.sink_dirty, 1, __ATOMIC_RELEASE);
        }
        wl_test_gpu_simulate_tx_complete(gw, now_us());
    }
    int rc = g_wl_gpu.present_rect_rc;
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *out_done_fd) {
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)mb;
    if (out_done_fd) *out_done_fd = -1;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rect_try")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_try, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    g_wl_gpu.last_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = 1, .hz = hz
    };
    int rc;
    if (g_wl_gpu.ops.on_present_rect_try) {
        rc = g_wl_gpu.ops.on_present_rect_try(gw, expected_gen, out_done_fd);
    } else {
        if (out_done_fd && g_wl_gpu.present_rect_done_fd >= 0) {
            *out_done_fd = g_wl_gpu.present_rect_done_fd;
            g_wl_gpu.present_rect_done_fd = -1;
        }
        gw->attached = 1;
        gw->has_slot = 1;
        if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
            if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
                __atomic_store_n(&g_wl_gpu.sink_dirty, 1, __ATOMIC_RELEASE);
            }
            wl_test_gpu_simulate_tx_complete(gw, now_us());
        }
        rc = g_wl_gpu.present_try_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)sx; (void)sy; (void)sw; (void)sh;
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_shm")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_shm, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_present_hz = hz;
    g_wl_gpu.last_shm = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .hz = hz, .w_px = bw, .h_px = bh
    };
    int rc;
    if (g_wl_gpu.ops.on_present_shm) {
        rc = g_wl_gpu.ops.on_present_shm(gw, expected_gen, src_base, src_stride, bw, bh, opaque);
    } else {
        gw->attached = 1;
        gw->has_slot = 1;
        if (nw && __atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE) && nw == g_wl_gpu.sink_nw) {
            if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
                __atomic_store_n(&g_wl_gpu.sink_dirty, 1, __ATOMIC_RELEASE);
            }
            wl_test_gpu_simulate_tx_complete(gw, now_us());
        }
        rc = g_wl_gpu.present_shm_rc;
    }
    leave_op_lock(gw);
    return rc;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    maybe_assert_glock_unlocked("wlgpu_present_rgba");
    if (g_wl_gpu.ops.on_pre_present_rgba) {
        void (*fn)(struct wlgpu_win *) = g_wl_gpu.ops.on_pre_present_rgba;
        g_wl_gpu.ops.on_pre_present_rgba = NULL;
        fn(gw);
    }
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_present_rgba")) return WLGPU_PRESENT_ABORTED;
    __atomic_fetch_add(&g_wl_gpu.cnt_present_rgba, 1, __ATOMIC_RELAXED);
    int premul_ok = 1;
    uint32_t nz = 0;
    if (rgba) {
        for (uint32_t i = 0; i < w_px * h_px; i++) {
            uint32_t p = rgba[i];
            uint32_t r = p & 0xFFU, g = (p >> 8) & 0xFFU, b = (p >> 16) & 0xFFU, a = (p >> 24) & 0xFFU;
            if (r > a || g > a || b > a) premul_ok = 0;
            if (a > 0) nz++;
        }
    }
    g_wl_gpu.last_rgba = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z,
        .visible = 1, .w_px = w_px, .h_px = h_px,
        .first_px = (rgba && w_px && h_px) ? rgba[0] : 0,
        .corner_px = (rgba && w_px && h_px) ? rgba[w_px - 1] : 0,
        .center_px = (rgba && w_px && h_px) ? rgba[(size_t)(h_px / 2) * (size_t)w_px + (size_t)(w_px / 2)] : 0,
        .non_zero_px = nz,
        .premul_ok = premul_ok,
    };
    gw->attached = 1;
    int rc = g_wl_gpu.present_rgba_rc;
    leave_op_lock(gw);
    return rc;
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z, int visible) {
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_cursor_move")) return;
    __atomic_fetch_add(&g_wl_gpu.cnt_cursor_move, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_move = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    leave_op_lock(gw);
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z, int visible) {
    if (!lock_op_if_valid(gw, expected_gen, "wlgpu_win_set_rect")) return;
    __atomic_fetch_add(&g_wl_gpu.cnt_set_rect, 1, __ATOMIC_RELAXED);
    g_wl_gpu.last_set_rect = (struct wl_test_gpu_call){
        .gw = gw, .nw = nw, .dx = dx, .dy = dy, .dw = dw, .dh = dh, .z = z, .visible = visible
    };
    leave_op_lock(gw);
}

void wlgpu_batch_set_rect(const struct wlgpu_rect_item *items, int count) {
    for (int i = 0; i < count; i++) {
        wlgpu_win_set_rect(items[i].gw, items[i].expected_gen, items[i].nw,
                           items[i].dx, items[i].dy, items[i].dw, items[i].dh,
                           items[i].z_order, items[i].visible);
    }
}

int wlgpu_desk_flush_step(ANativeWindow *nw, int32_t w, int32_t h, int min_frames) {
    maybe_assert_glock_unlocked("wlgpu_desk_flush_step");
    (void)nw; (void)w; (void)h; (void)min_frames;
    return 0;
}

void wlgpu_desk_flush_shutdown(void) {
    maybe_assert_glock_unlocked("wlgpu_desk_flush_shutdown");
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    maybe_assert_glock_unlocked("wlgpu_win_detach");
    if (!gw) return;
    if (g_wl_gpu.ops.on_pre_detach) {
        void (*fn)(struct wlgpu_win *) = g_wl_gpu.ops.on_pre_detach;
        g_wl_gpu.ops.on_pre_detach = NULL;
        fn(gw);
    }
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_detach");
    pthread_mutex_lock(&gw->lock);
    gw->attached = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    __atomic_fetch_add(&g_wl_gpu.cnt_detach, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    maybe_assert_glock_unlocked("wlgpu_win_destroy");
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    enter_op_lock(gw, "wlgpu_win_destroy");
    pthread_mutex_lock(&gw->lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    gw->attached = 0;
    gw->has_slot = 0;
    gw->ext_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    __atomic_fetch_add(&g_wl_gpu.cnt_destroy, 1, __ATOMIC_RELAXED);
    leave_op_lock(gw);
    wlgpu_win_unref(gw);
}

static pthread_mutex_t g_mock_sink_lock = PTHREAD_MUTEX_INITIALIZER;

int wlgpu_stream_sink_open(ANativeWindow *enc_nw, int32_t width, int32_t height, int32_t fps) {
    maybe_assert_glock_unlocked("wlgpu_stream_sink_open");
    if (!enc_nw || width <= 0 || height <= 0 || fps <= 0 || g_wl_gpu.sink_open_fail) return 0;
    pthread_mutex_lock(&g_mock_sink_lock);
    g_wl_gpu.sink_nw = enc_nw;
    g_wl_gpu.sink_w = width;
    g_wl_gpu.sink_h = height;
    g_wl_gpu.sink_fps = fps;
    __atomic_store_n(&g_wl_gpu.sink_dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_force_resubmit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_layout_epoch, 0U, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_next_submit_ns, 0LL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_submitted, 0ULL, __ATOMIC_RELEASE);
    g_wl_gpu.sink_last_pts_us = 0;
    memset(g_wl_gpu.sink_meta, 0, sizeof(g_wl_gpu.sink_meta));
    g_wl_gpu.sink_meta_write_idx = 0;
    g_wl_gpu.last_composite_nlayers = 0;
    __atomic_store_n(&g_wl_gpu.sink_open, 1, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_wl_gpu.cnt_sink_open, 1, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&g_mock_sink_lock);
    return 1;
}

void wlgpu_stream_sink_close(void) {
    maybe_assert_glock_unlocked("wlgpu_stream_sink_close");
    pthread_mutex_lock(&g_mock_sink_lock);
    int was = __atomic_exchange_n(&g_wl_gpu.sink_open, 0, __ATOMIC_ACQ_REL);
    __atomic_store_n(&g_wl_gpu.sink_dirty, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_force_resubmit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_next_submit_ns, 0LL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_submitted, 0ULL, __ATOMIC_RELEASE);
    g_wl_gpu.sink_nw = NULL;
    g_wl_gpu.sink_w = g_wl_gpu.sink_h = g_wl_gpu.sink_fps = 0;
    memset(g_wl_gpu.sink_meta, 0, sizeof(g_wl_gpu.sink_meta));
    g_wl_gpu.sink_meta_write_idx = 0;
    if (was) __atomic_fetch_add(&g_wl_gpu.cnt_sink_close, 1, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&g_mock_sink_lock);
}

int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) {
        if (out_nw) *out_nw = NULL;
        if (out_w) *out_w = 0;
        if (out_h) *out_h = 0;
        if (out_fps) *out_fps = 0;
        return 0;
    }
    if (out_nw) *out_nw = g_wl_gpu.sink_nw;
    if (out_w) *out_w = g_wl_gpu.sink_w;
    if (out_h) *out_h = g_wl_gpu.sink_h;
    if (out_fps) *out_fps = g_wl_gpu.sink_fps;
    return 1;
}

void wlgpu_stream_sink_set_layout_epoch(uint32_t epoch) {
    __atomic_store_n(&g_wl_gpu.sink_layout_epoch, epoch, __ATOMIC_RELEASE);
    __atomic_store_n(&g_wl_gpu.sink_force_resubmit, 1, __ATOMIC_RELEASE);
}

int wlgpu_stream_sink_request_resubmit(void) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return 0;
    __atomic_store_n(&g_wl_gpu.sink_force_resubmit, 1, __ATOMIC_RELEASE);
    return 1;
}

void wlgpu_stream_sink_mark_dirty(void) {
    if (__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) {
        __atomic_store_n(&g_wl_gpu.sink_dirty, 1, __ATOMIC_RELEASE);
    }
}

uint64_t wlgpu_stream_sink_submitted_count(void) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return 0ULL;
    return __atomic_load_n(&g_wl_gpu.sink_submitted, __ATOMIC_ACQUIRE);
}

int wlgpu_stream_sink_lookup_meta(int64_t pts_us, uint32_t *out_epoch, int64_t *out_submit_mono_us) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return 0;
    pthread_mutex_lock(&g_mock_sink_lock);
    for (uint32_t k = 0; k < WLGPU_STREAM_META_CAP; k++) {
        uint32_t idx = (g_wl_gpu.sink_meta_write_idx - 1U - k) % WLGPU_STREAM_META_CAP;
        if (g_wl_gpu.sink_meta[idx].valid && g_wl_gpu.sink_meta[idx].pts_us == pts_us) {
            if (out_epoch) *out_epoch = g_wl_gpu.sink_meta[idx].epoch;
            if (out_submit_mono_us) *out_submit_mono_us = g_wl_gpu.sink_meta[idx].submit_mono_us;
            pthread_mutex_unlock(&g_mock_sink_lock);
            return 1;
        }
    }
    int found = 0;
    uint64_t best_diff = 17ULL;
    uint32_t best_ep = 0;
    int64_t best_mono = 0;
    for (uint32_t k = 0; k < WLGPU_STREAM_META_CAP; k++) {
        uint32_t idx = (g_wl_gpu.sink_meta_write_idx - 1U - k) % WLGPU_STREAM_META_CAP;
        if (!g_wl_gpu.sink_meta[idx].valid) continue;
        int64_t p = g_wl_gpu.sink_meta[idx].pts_us;
        uint64_t d = (p >= pts_us) ? ((uint64_t)p - (uint64_t)pts_us) : ((uint64_t)pts_us - (uint64_t)p);
        if (d <= 16ULL && d < best_diff) {
            best_diff = d;
            best_ep = g_wl_gpu.sink_meta[idx].epoch;
            best_mono = g_wl_gpu.sink_meta[idx].submit_mono_us;
            found = 1;
        }
    }
    pthread_mutex_unlock(&g_mock_sink_lock);
    if (found) {
        if (out_epoch) *out_epoch = best_ep;
        if (out_submit_mono_us) *out_submit_mono_us = best_mono;
        return 1;
    }
    return 0;
}

int wlgpu_stream_sink_poll_timeout_ms(int64_t now_ns) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return -1;
    int d = __atomic_load_n(&g_wl_gpu.sink_dirty, __ATOMIC_ACQUIRE);
    int f = __atomic_load_n(&g_wl_gpu.sink_force_resubmit, __ATOMIC_ACQUIRE);
    if (!d && !f) return -1;
    int64_t next_ns = __atomic_load_n(&g_wl_gpu.sink_next_submit_ns, __ATOMIC_ACQUIRE);
    if (next_ns <= 0 || now_ns >= next_ns) return 0;
    int64_t ms = (next_ns - now_ns + 999999LL) / 1000000LL;
    return ms < 1LL ? 1 : (int)ms;
}

int wlgpu_stream_sink_take_due(int64_t now_ns, uint32_t *out_epoch, int *out_was_forced) {
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) return 0;
    int d = __atomic_load_n(&g_wl_gpu.sink_dirty, __ATOMIC_ACQUIRE);
    int f = __atomic_load_n(&g_wl_gpu.sink_force_resubmit, __ATOMIC_ACQUIRE);
    if (!d && !f) return 0;
    int64_t next_ns = __atomic_load_n(&g_wl_gpu.sink_next_submit_ns, __ATOMIC_ACQUIRE);
    if (next_ns > 0 && now_ns < next_ns) return 0;
    int gd = __atomic_exchange_n(&g_wl_gpu.sink_dirty, 0, __ATOMIC_ACQ_REL);
    int gf = __atomic_exchange_n(&g_wl_gpu.sink_force_resubmit, 0, __ATOMIC_ACQ_REL);
    if (!gd && !gf) return 0;
    if (out_epoch) *out_epoch = __atomic_load_n(&g_wl_gpu.sink_layout_epoch, __ATOMIC_ACQUIRE);
    if (out_was_forced) *out_was_forced = gf ? 1 : 0;
    return 1;
}

int wlgpu_stream_sink_composite(const struct wlgpu_stream_layer *layers, int nlayers,
                                uint32_t layout_epoch, int force_resubmit, int64_t now_ns) {
    maybe_assert_glock_unlocked("wlgpu_stream_sink_composite");
    if (nlayers < 0) nlayers = 0;
    if (nlayers > WLGPU_STREAM_MAX_LAYERS) nlayers = WLGPU_STREAM_MAX_LAYERS;

    pthread_mutex_lock(&g_mock_sink_lock);
    if (!__atomic_load_n(&g_wl_gpu.sink_open, __ATOMIC_ACQUIRE)) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }
    int nready = 0;
    for (int i = 0; i < nlayers; i++) {
        if (layers[i].gw && !layers[i].gw->destroyed && layers[i].gw->has_slot) nready++;
    }
    uint64_t submitted = __atomic_load_n(&g_wl_gpu.sink_submitted, __ATOMIC_ACQUIRE);
    if (nready == 0 && (submitted == 0ULL || !force_resubmit)) {
        pthread_mutex_unlock(&g_mock_sink_lock);
        return 0;
    }

    int32_t fps = (g_wl_gpu.sink_fps >= 15 && g_wl_gpu.sink_fps <= 120) ? g_wl_gpu.sink_fps : 60;
    int64_t period_ns = 1000000000LL / (int64_t)fps;
    int64_t prev_next = __atomic_load_n(&g_wl_gpu.sink_next_submit_ns, __ATOMIC_ACQUIRE);
    int64_t next_ns = (prev_next > 0 && now_ns >= prev_next && (now_ns - prev_next) < period_ns)
                      ? (prev_next + period_ns) : (now_ns + period_ns);
    __atomic_store_n(&g_wl_gpu.sink_next_submit_ns, next_ns, __ATOMIC_RELEASE);

    g_wl_gpu.last_composite_nlayers = nlayers;
    if (nlayers > 0) {
        memcpy(g_wl_gpu.last_composite_layers, layers, (size_t)nlayers * sizeof(*layers));
    }
    g_wl_gpu.last_composite_epoch = layout_epoch;
    g_wl_gpu.last_composite_forced = force_resubmit;

    int64_t pts_us = now_ns / 1000LL;
    if (pts_us <= g_wl_gpu.sink_last_pts_us) pts_us = g_wl_gpu.sink_last_pts_us + 1LL;
    g_wl_gpu.sink_last_pts_us = pts_us;
    uint32_t midx = g_wl_gpu.sink_meta_write_idx % WLGPU_STREAM_META_CAP;
    g_wl_gpu.sink_meta[midx].valid = 1;
    g_wl_gpu.sink_meta[midx].pts_us = pts_us;
    g_wl_gpu.sink_meta[midx].epoch = layout_epoch;
    g_wl_gpu.sink_meta[midx].submit_mono_us = now_ns / 1000LL;
    g_wl_gpu.sink_meta_write_idx++;

    __atomic_fetch_add(&g_wl_gpu.sink_submitted, 1ULL, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_wl_gpu.cnt_sink_composite, 1, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&g_mock_sink_lock);

    for (int i = 0; i < nlayers; i++) {
        if (layers[i].gw) wl_test_gpu_simulate_tx_complete(layers[i].gw, (uint64_t)pts_us);
    }
    return 1;
}

/* ============================================================================
 * 2. Shared Mock JNIEnv / JavaVM
 * ============================================================================ */

static struct wl_test_jni_hooks g_jni_hooks;

static jint harness_attach_thread(JavaVM *vm, JNIEnv **penv, void *args) {
    (void)vm; (void)args;
    *penv = &g_wl_jni_env;
    return JNI_OK;
}
static jint harness_detach_thread(JavaVM *vm) { (void)vm; return JNI_OK; }

static const struct JNIInvokeInterface_ g_harness_vm_vtable = {
    .AttachCurrentThread = harness_attach_thread,
    .DetachCurrentThread = harness_detach_thread,
};
JavaVM g_wl_jvm = &g_harness_vm_vtable;

static jint harness_get_vm(JNIEnv *e, JavaVM **pvm) { (void)e; *pvm = &g_wl_jvm; return JNI_OK; }
static jobject harness_new_gref(JNIEnv *e, jobject o) { (void)e; return o; }
static void harness_del_lref(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jstring harness_new_str(JNIEnv *e, const char *s) {
    (void)e;
    snprintf(g_wl_gpu.last_jni_str, sizeof(g_wl_gpu.last_jni_str), "%s", s ? s : "");
    return (jstring)g_wl_gpu.last_jni_str;
}
static const char *harness_get_str(JNIEnv *e, jstring s, jboolean *isCopy) {
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    return (const char *)s;
}
static void harness_rel_str(JNIEnv *e, jstring s, const char *utf) {
    (void)e; (void)s; (void)utf;
}
static jboolean harness_exc_check(JNIEnv *e) { (void)e; return JNI_FALSE; }
static void harness_exc_desc(JNIEnv *e) { (void)e; }
static void harness_exc_clear(JNIEnv *e) { (void)e; }

static jmethodID harness_get_static_mid(JNIEnv *e, jclass c, const char *name, const char *sig) {
    if (g_jni_hooks.get_static_mid) return g_jni_hooks.get_static_mid(e, c, name, sig);
    return NULL;
}

static void harness_call_static_void(JNIEnv *e, jclass c, jmethodID mid, ...) {
    if (g_jni_hooks.call_static_void) {
        va_list ap;
        va_start(ap, mid);
        g_jni_hooks.call_static_void(e, c, mid, ap);
        va_end(ap);
    }
}

static jsize harness_arr_len(JNIEnv *e, jarray a) {
    (void)e;
    return a ? ((struct wl_test_float_array *)a)->len : 0;
}

static void harness_get_iarr(JNIEnv *e, jintArray a, jsize start, jsize len, jint *buf) {
    (void)e;
    struct wl_test_int_array *ia = (struct wl_test_int_array *)a;
    assert(ia && start >= 0 && start + len <= ia->len);
    memcpy(buf, ia->data + start, (size_t)len * sizeof(jint));
}

static void harness_set_larr(JNIEnv *e, jlongArray a, jsize start, jsize len, const jlong *buf) {
    (void)e;
    struct wl_test_long_array *la = (struct wl_test_long_array *)a;
    assert(la && start >= 0 && start + len <= la->len);
    memcpy(la->data + start, buf, (size_t)len * sizeof(jlong));
}

static void harness_set_farr(JNIEnv *e, jfloatArray a, jsize start, jsize len, const jfloat *buf) {
    (void)e;
    struct wl_test_float_array *fa = (struct wl_test_float_array *)a;
    assert(fa && start >= 0 && start + len <= fa->len);
    memcpy(fa->data + start, buf, (size_t)len * sizeof(jfloat));
}

static jbyte *harness_get_barr(JNIEnv *e, jbyteArray a, jboolean *isCopy) {
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    struct wl_test_byte_array *ba = (struct wl_test_byte_array *)a;
    return ba ? (jbyte *)ba->data : NULL;
}

static void harness_get_barr_region(JNIEnv *e, jbyteArray a, jsize start, jsize len, jbyte *buf) {
    (void)e;
    struct wl_test_byte_array *ba = (struct wl_test_byte_array *)a;
    assert(ba && start >= 0 && start + len <= ba->len);
    memcpy(buf, ba->data + start, (size_t)len);
}

static void harness_rel_barr(JNIEnv *e, jbyteArray a, jbyte *elems, jint mode) {
    (void)e; (void)a; (void)elems; (void)mode;
}

static const struct JNINativeInterface_ g_harness_jni_vtable = {
    .GetJavaVM = harness_get_vm,
    .NewGlobalRef = harness_new_gref,
    .DeleteLocalRef = harness_del_lref,
    .GetStaticMethodID = harness_get_static_mid,
    .CallStaticVoidMethod = harness_call_static_void,
    .NewStringUTF = harness_new_str,
    .GetStringUTFChars = harness_get_str,
    .ReleaseStringUTFChars = harness_rel_str,
    .GetIntArrayRegion = harness_get_iarr,
    .SetLongArrayRegion = harness_set_larr,
    .SetFloatArrayRegion = harness_set_farr,
    .GetByteArrayRegion = harness_get_barr_region,
    .GetByteArrayElements = harness_get_barr,
    .ReleaseByteArrayElements = harness_rel_barr,
    .GetArrayLength = harness_arr_len,
    .ExceptionCheck = harness_exc_check,
    .ExceptionDescribe = harness_exc_desc,
    .ExceptionClear = harness_exc_clear,
};
JNIEnv g_wl_jni_env = &g_harness_jni_vtable;

void wl_test_jni_reset(void) {
    memset(&g_jni_hooks, 0, sizeof(g_jni_hooks));
}

void wl_test_jni_set_hooks(const struct wl_test_jni_hooks *hooks) {
    if (hooks) g_jni_hooks = *hooks;
    else memset(&g_jni_hooks, 0, sizeof(g_jni_hooks));
}

/* ============================================================================
 * 3. Shared Wire Event Capture & Protocol Helpers
 * ============================================================================ */

struct wl_test_ev g_wl_evs[WL_TEST_MAX_EVS];
int g_wl_nevs = 0;

void wl_test_clear_evs(void) { g_wl_nevs = 0; }

void wl_test_drain_client_out(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_flush(&g_clients[cidx]);
    pthread_mutex_unlock(&g_lock);
    uint8_t buf[65536];
    for (;;) {
        ssize_t n = recv(peer_fd, buf, sizeof(buf), MSG_DONTWAIT);
        if (n <= 0) break;
        size_t off = 0;
        while (off + 8 <= (size_t)n) {
            uint32_t hdr[2];
            memcpy(hdr, buf + off, 8);
            uint32_t sz = hdr[1] >> 16;
            uint16_t op = (uint16_t)(hdr[1] & 0xffffU);
            assert(sz >= 8 && (sz & 3) == 0 && off + sz <= (size_t)n);
            if (g_wl_nevs < WL_TEST_MAX_EVS) {
                struct wl_test_ev *e = &g_wl_evs[g_wl_nevs++];
                memset(e, 0, sizeof(*e));
                e->obj = hdr[0];
                e->op = op;
                e->plen = sz - 8;
                size_t copy_len = e->plen < sizeof(e->raw) ? e->plen : sizeof(e->raw);
                if (copy_len > 0) memcpy(e->raw, buf + off + 8, copy_len);
                size_t nw = copy_len / 4;
                if (nw > 16) nw = 16;
                if (nw > 0) memcpy(e->args, e->raw, nw * 4);
            }
            off += sz;
        }
        assert(off == (size_t)n);
    }
}

int wl_test_find_ev(uint32_t obj, uint16_t op, int start) {
    for (int i = start; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) return i;
    }
    return -1;
}

int wl_test_find_last_ev(uint32_t obj, uint16_t op) {
    for (int i = g_wl_nevs - 1; i >= 0; i--) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) return i;
    }
    return -1;
}

int wl_test_count_ev(uint32_t obj, uint16_t op) {
    int n = 0;
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == obj && g_wl_evs[i].op == op) n++;
    }
    return n;
}

void wl_test_dispatch(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    pthread_mutex_lock(&g_lock);
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
}

void wl_test_dispatch_fd(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m, int fd) {
    pthread_mutex_lock(&g_lock);
    struct wl_client *c = &g_clients[cidx];
    assert(c->in_nfds < MAX_FDS);
    c->in_fds[c->in_nfds++] = fd;
    dispatch_msg(cidx, oid, op, m ? m->b : NULL, m ? m->n : 0);
    pthread_mutex_unlock(&g_lock);
}

void wl_test_dispatch_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t c) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, c);
    wl_test_dispatch(cidx, oid, op, &m);
}

void wl_test_dispatch_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    wl_test_dispatch(cidx, reg, 0, &m);
}

void wl_test_send_req(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m) {
    wl_test_dispatch(cidx, oid, op, m);
    drain_cbs(&g_wl_jni_env);
}

void wl_test_send_req_fd(int cidx, uint32_t oid, uint16_t op, const struct msg_buf *m, int fd) {
    wl_test_dispatch_fd(cidx, oid, op, m, fd);
    drain_cbs(&g_wl_jni_env);
}

void wl_test_send_u32_1(int cidx, uint32_t oid, uint16_t op, uint32_t a) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_u32_2(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_u32_3(int cidx, uint32_t oid, uint16_t op, uint32_t a, uint32_t b, uint32_t c) {
    struct msg_buf m = {.n = 0}; mb_u32(&m, a); mb_u32(&m, b); mb_u32(&m, c);
    wl_test_send_req(cidx, oid, op, &m);
}

void wl_test_send_bind(int cidx, uint32_t reg, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    wl_test_send_req(cidx, reg, 0, &m);
}

void wl_test_run_pending(void) {
    pthread_mutex_lock(&g_lock);
    drain_pending_surface_ops();
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_wl_jni_env);
}

int wl_test_setup_client(int cidx, int *peer_fd_out) {
    int sp[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sp) == 0);
    pthread_mutex_lock(&g_lock);
    memset(&g_clients[cidx], 0, sizeof(g_clients[cidx]));
    g_clients[cidx].in_use = 1;
    g_clients[cidx].fd = sp[0];
    g_clients[cidx].next_srv_id = WL_SERVER_ID_START;
    obj_set(&g_clients[cidx], 1, OBJ_DISPLAY, 1, NULL, 0);
    pthread_mutex_unlock(&g_lock);
    *peer_fd_out = sp[1];
    return cidx;
}

void wl_test_teardown_client(int cidx, int peer_fd) {
    pthread_mutex_lock(&g_lock);
    client_destroy(cidx);
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    drain_cbs(&g_wl_jni_env);
    close(peer_fd);
}

void wl_test_reset_server_state(void) {
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) client_destroy(i);
    for (int i = 0; i < MAX_POPUPS; i++) destroy_popup(&g_popups[i], 0);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    cursor_reset_on_stop();
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    g_ncbs = 0;
    int wfd = __atomic_exchange_n(&g_wake_fd, -1, __ATOMIC_ACQ_REL);
    if (wfd >= 0) close(wfd);
    g_disp_w = 1920; g_disp_h = 1080; g_disp_mm_w = 240; g_disp_mm_h = 150;
    g_disp_scale120 = 120; g_disp_refresh_mhz = 60000;
    g_next_win_id = 1; g_next_popup_id = 1; g_popup_order = 1;
    pthread_mutex_unlock(&g_lock);
    drain_deferred_gpu_work();
    wl_test_clear_evs();
}

int wl_test_make_memfd(const char *name, size_t sz, uint32_t fill_px) {
    int fd = (int)syscall(__NR_memfd_create, name ? name : "wl-test", MFD_CLOEXEC);
    assert(fd >= 0);
    if (sz > 0) {
        assert(ftruncate(fd, (off_t)sz) == 0);
        if (fill_px) {
            uint32_t *p = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            assert(p != MAP_FAILED);
            for (size_t i = 0; i < sz / 4; i++) p[i] = fill_px;
            munmap(p, sz);
        }
    }
    return fd;
}

void wl_test_create_shm_buf(int cidx, uint32_t shm_oid, uint32_t pool_id, uint32_t buf_id,
                            uint32_t w, uint32_t h, uint32_t fmt, uint32_t fill_px,
                            int destroy_pool, int drain) {
    size_t sz = (size_t)w * (size_t)h * 4U;
    int fd = wl_test_make_memfd("wl-test-shm", sz, fill_px);
    struct msg_buf cp = {.n = 0};
    mb_u32(&cp, pool_id); mb_i32(&cp, (int32_t)sz);
    if (drain) wl_test_send_req_fd(cidx, shm_oid, 0, &cp, fd);
    else wl_test_dispatch_fd(cidx, shm_oid, 0, &cp, fd);

    struct msg_buf cb = {.n = 0};
    mb_u32(&cb, buf_id); mb_i32(&cb, 0); mb_i32(&cb, (int32_t)w);
    mb_i32(&cb, (int32_t)h); mb_i32(&cb, (int32_t)(w * 4U)); mb_u32(&cb, fmt);
    if (drain) wl_test_send_req(cidx, pool_id, 0, &cb);
    else wl_test_dispatch(cidx, pool_id, 0, &cb);

    if (destroy_pool) {
        if (drain) wl_test_send_req(cidx, pool_id, 1, NULL);
        else wl_test_dispatch(cidx, pool_id, 1, NULL);
    }
}

void wl_test_create_dmabuf(int cidx, uint32_t dmabuf_oid, uint32_t params_id, uint32_t buf_id,
                           uint32_t w, uint32_t h, uint32_t drm_fmt,
                           int destroy_params, int drain) {
    if (drain) wl_test_send_u32_1(cidx, dmabuf_oid, 1, params_id);
    else wl_test_dispatch_u32_1(cidx, dmabuf_oid, 1, params_id);

    int fd = wl_test_make_memfd("wl-test-dma", (size_t)w * (size_t)h * 4U, 0);
    struct msg_buf add = {.n = 0};
    mb_u32(&add, 0); mb_u32(&add, 0); mb_u32(&add, w * 4U); mb_u32(&add, 0); mb_u32(&add, 0);
    if (drain) wl_test_send_req_fd(cidx, params_id, 1, &add, fd);
    else wl_test_dispatch_fd(cidx, params_id, 1, &add, fd);

    struct msg_buf ci = {.n = 0};
    mb_u32(&ci, buf_id); mb_i32(&ci, (int32_t)w); mb_i32(&ci, (int32_t)h);
    mb_u32(&ci, drm_fmt); mb_u32(&ci, 0);
    if (drain) wl_test_send_req(cidx, params_id, 3, &ci);
    else wl_test_dispatch(cidx, params_id, 3, &ci);

    if (destroy_params) {
        if (drain) wl_test_send_req(cidx, params_id, 0, NULL);
        else wl_test_dispatch(cidx, params_id, 0, NULL);
    }
}

void wl_test_attach_commit(int cidx, uint32_t surf_id, uint32_t buf_id,
                           int32_t ax, int32_t ay, int drain) {
    struct msg_buf a = {.n = 0};
    mb_u32(&a, buf_id); mb_i32(&a, ax); mb_i32(&a, ay);
    if (drain) {
        wl_test_send_req(cidx, surf_id, 1, &a);
        wl_test_send_req(cidx, surf_id, 6, NULL);
    } else {
        wl_test_dispatch(cidx, surf_id, 1, &a);
        wl_test_dispatch(cidx, surf_id, 6, NULL);
    }
}
