#ifndef ORONIX_WLGPU_H
#define ORONIX_WLGPU_H

#include <android/native_window.h>
#include <stdint.h>

#define WLGPU_MOD_LINEAR 0ULL
#define WLGPU_MOD_QCOM_COMPRESSED 0x0500000000000001ULL
#define WLGPU_PRESENT_BUSY    (-1)
#define WLGPU_PRESENT_ABORTED (-2)

struct wlgpu_buf;
struct wlgpu_win;

/* Init optional API 30/31 ASurfaceControl extensions and host Turnip Vulkan ICD (if any). Returns 1 if ready. */
int wlgpu_init(const char *driver_path);
void wlgpu_shutdown(void);
void wlgpu_set_wake_cb(void (*cb)(void));
void wlgpu_wait_idle(void);
int wlgpu_available(void);
int wlgpu_has_ubwc(void);
#define WLGPU_SYNC_FD_CAP       1
#define WLGPU_SYNC_EXPORT_OK    2
#define WLGPU_SYNC_POLL_FALLBK  4
int wlgpu_has_sync_fd(void);
const char *wlgpu_last_error(void);

/* Takes ownership of dmabuf fd on both success and failure (closes on failure).
 * Must be called without holding g_lock. */
struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier);
void wlgpu_free_dmabuf(struct wlgpu_buf *b);

/* Lightweight layer lifecycle helpers safe while holding g_lock (zero Vulkan/Binder). */
struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp);
void wlgpu_win_ref(struct wlgpu_win *w);
void wlgpu_win_unref(struct wlgpu_win *w);
uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *w);
uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *w);
void wlgpu_win_set_tx_wake(struct wlgpu_win *w, int ext_vsync, int wake);
void wlgpu_win_set_stream_culled(struct wlgpu_win *w, int culled);
uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *w, uint64_t *out_us);

/* Blit imported dmabuf (optional src crop when sw>0 && sh>0) into a pooled AHardwareBuffer
 * and present via child ASurfaceControl at (dx,dy,dw,dh) with relative z_order.
 * Must be called without holding g_lock. Returns 1 on present, WLGPU_PRESENT_ABORTED (-2)
 * if detach_gen != expected_gen or destroyed, or 0 on error.
 * When async sync_fd is active and the blit is still in flight, *out_done_fd receives a
 * sync_file fd (caller closes) signaling read completion; otherwise *out_done_fd is -1. */
int wlgpu_present_rect(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float target_hz,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd);

/* Non-blocking variant for mailbox frame coalescing. Must be called without holding g_lock.
 * Returns 1 on present, WLGPU_PRESENT_BUSY (-1) if >= max_busy slots are in flight or no
 * slot is ready, WLGPU_PRESENT_ABORTED (-2) if cancelled/destroyed, or 0 on error. */
int wlgpu_present_rect_try(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz,
                           int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int max_busy, int *out_done_fd);

/* Upload a wl_shm ARGB8888/XRGB8888 buffer (optional src crop) to a child ASurfaceControl.
 * Works on API 29+ even when Turnip Vulkan is unavailable (for wl_subsurface layers).
 * Must be called without holding g_lock.
 * Returns 1 on success, 0 on transient/setup failure, -1 if reading src triggered SIGBUS,
 * or WLGPU_PRESENT_ABORTED (-2) if detach_gen != expected_gen or destroyed. */
int wlgpu_present_shm(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z_order, float target_hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh);

/* SIGBUS-guarded BGRA/BGRX -> RGBA/RGBX copy (internally serialized by g_shm_guard_lock).
 * Returns 1 on success, 0 if reading src_base raised SIGBUS (e.g. truncated memfd). */
int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque);

/* Upload a premultiplied RGBA8888 buffer (e.g. hardware cursor) to a child ASurfaceControl.
 * Works on API 29+ without Vulkan. Must be called without holding g_lock.
 * Returns 1 on success, 0 on transient/setup failure, or WLGPU_PRESENT_ABORTED (-2) if
 * detach_gen != expected_gen or destroyed. */
int wlgpu_present_rgba(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, const uint32_t *rgba, uint32_t w_px, uint32_t h_px);

/* Fast-path cursor reposition/visibility update on an existing ASurfaceControl.
 * On API 31+ when geometry scale/size/z/visibility are unchanged, updates ONLY txSetPosition.
 * Must be called without holding g_lock. Aborts if detach_gen != expected_gen or destroyed. */
void wlgpu_cursor_move(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, int visible);

/* Update geometry, z-order, and visibility of an existing layer (reattaches last buffer if nw changed).
 * Must be called without holding g_lock. Aborts if detach_gen != expected_gen or destroyed. */
void wlgpu_win_set_rect(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z_order, int visible);
/* Detach ASurfaceControl under per-layer op_lock. Must be called without holding g_lock. */
void wlgpu_win_detach(struct wlgpu_win *w);
/* Detach and release all GPU slots under op_lock, then drop owner ref. Must be called without holding g_lock. */
void wlgpu_win_destroy(struct wlgpu_win **winp);

#define WLGPU_STREAM_MAX_WINS   4
#define WLGPU_STREAM_MAX_LAYERS 64
#define WLGPU_STREAM_META_CAP   64

struct wlgpu_stream_layer {
    struct wlgpu_win *gw;
    int32_t tile_x, tile_y, tile_w, tile_h;
    int32_t dst_x, dst_y, dst_w, dst_h;
    int opaque;
};

/* Shared multi-window atlas hardware stream sink (lazy dlopen EGL/GLES2 -> generic ANativeWindow*).
 * open/close/composite MUST be called without holding g_lock. */
int wlgpu_stream_sink_open(ANativeWindow *enc_nw, int32_t width, int32_t height, int32_t fps);
void wlgpu_stream_sink_close(void);
int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps);

/* Lock-free atomic / leaf-lock sink state helpers safe under g_lock or any JNI thread. */
void wlgpu_stream_sink_set_layout_epoch(uint32_t epoch);
int wlgpu_stream_sink_request_resubmit(void);
void wlgpu_stream_sink_mark_dirty(void);
uint64_t wlgpu_stream_sink_submitted_count(void);
int wlgpu_stream_sink_lookup_meta(int64_t pts_us, uint32_t *out_epoch, int64_t *out_submit_mono_us);

/* Tail-frame coalescing timer helpers for server_loop(). */
int wlgpu_stream_sink_poll_timeout_ms(int64_t now_ns);
int wlgpu_stream_sink_take_due(int64_t now_ns, uint32_t *out_epoch, int *out_was_forced);

/* Phase 2 composite (MUST be called without holding g_lock). */
int wlgpu_stream_sink_composite(const struct wlgpu_stream_layer *layers, int nlayers,
                                uint32_t layout_epoch, int force_resubmit, int64_t now_ns);

/* Pure aspect-fit letterbox viewport math (unit-tested on host). */
void wlgpu_stream_calc_aspect_fit(int32_t src_w, int32_t src_h,
                                  int32_t dst_w, int32_t dst_h,
                                  int32_t *out_x, int32_t *out_y,
                                  int32_t *out_w, int32_t *out_h);

#endif
