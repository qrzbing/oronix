#ifndef ORONIX_WLGPU_H
#define ORONIX_WLGPU_H

#include <android/native_window.h>
#include <stddef.h>
#include <stdint.h>

#define WLGPU_MOD_LINEAR 0ULL
#define WLGPU_MOD_QCOM_COMPRESSED 0x0500000000000001ULL
#define WLGPU_PRESENT_BUSY    (-1)
#define WLGPU_PRESENT_ABORTED (-2)

/* 3-bit Host GPU backend mode (nativeGpuStatus bits 4..6 & HUD bits 59..61). */
enum {
    WLGPU_MODE_NONE    = 0, /* wl_shm only (available==1 && mode==0 compat -> Turnip) */
    WLGPU_MODE_TURNIP  = 1, /* Custom dlopen Adreno Turnip ICD */
    WLGPU_MODE_PANVK   = 2, /* Custom dlopen Mali PanVK-kbase ICD */
    WLGPU_MODE_SYSVK   = 3, /* Android system libvulkan.so (Mode 2A) */
    WLGPU_MODE_EXT_AHB = 4, /* Reserved for Phase M2 Track 2 (MIT Venus + AHB) */
    WLGPU_MODE_ICD_EXT = 5, /* Other third-party custom Vulkan ICD */
};

/* Single-target initialization mode (no silent cross-mode fallback in C). */
enum {
    WLGPU_TARGET_CUSTOM_ICD = 1, /* Only try dlopen(driver_path) */
    WLGPU_TARGET_SYSVK      = 2, /* Only try Android system libvulkan.so */
};

struct wlgpu_buf;
struct wlgpu_win;

/* Single-target GPU presenter init (must be called outside g_lock). Returns 1 if ready. */
int wlgpu_init_target(const char *driver_path, int target_mode);
/* Backward-compatible wrapper equivalent to target_mode=WLGPU_TARGET_CUSTOM_ICD. */
int wlgpu_init(const char *driver_path);
void wlgpu_shutdown(void);
void wlgpu_set_wake_cb(void (*cb)(void));
void wlgpu_wait_idle(void);
int wlgpu_available(void);
int wlgpu_driver_mode(void);
int wlgpu_has_ubwc(void);
int wlgpu_has_drm_mod(void);
int wlgpu_has_afbc(void); /* M1 always returns 0 */
#define WLGPU_SYNC_FD_CAP       1
#define WLGPU_SYNC_EXPORT_OK    2
#define WLGPU_SYNC_POLL_FALLBK  4
int wlgpu_has_sync_fd(void);
int wlgpu_needs_guest_present_sync(void);
int wlgpu_has_dmaheap_import(void);
const char *wlgpu_last_error(void);
void wlgpu_copy_last_error(char *out, size_t cap);
/* Read-only system Vulkan capability probe (zero g_vk mutation, never acquires g_lock). */
int wlgpu_probe_system_vulkan(char *out_buf, size_t out_cap);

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
 * opaque_override marks the presented layer opaque (e.g. full-surface wl_surface.set_opaque_region)
 * without mutating the shared struct wlgpu_buf.
 * Must be called without holding g_lock. Returns 1 on present, WLGPU_PRESENT_ABORTED (-2)
 * if detach_gen != expected_gen or destroyed, or 0 on error.
 * When async sync_fd is active and the blit is still in flight, *out_done_fd receives a
 * sync_file fd (caller closes) signaling read completion; otherwise *out_done_fd is -1. */
int wlgpu_present_rect(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float target_hz, int opaque_override,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd);

/* Non-blocking variant for mailbox frame coalescing. Must be called without holding g_lock.
 * Returns 1 on present, WLGPU_PRESENT_BUSY (-1) if >= max_busy slots are in flight or no
 * slot is ready, WLGPU_PRESENT_ABORTED (-2) if cancelled/destroyed, or 0 on error. */
int wlgpu_present_rect_try(struct wlgpu_win *w, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz, int opaque_override,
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

#define WLGPU_STREAM_MAX_WINS          4
#define WLGPU_DESKTOP_MAX_WINS         16
#define WLGPU_STREAM_MAX_LAYERS        192
#define WLGPU_STREAM_META_CAP          64

#define WLGPU_OVERLAY_MAX_SLOTS        64
#define WLGPU_OVERLAY_MAX_DIM_PX       4096
#define WLGPU_OVERLAY_SINGLE_BYTES_CAP (16U * 1024U * 1024U)
#define WLGPU_OVERLAY_TOTAL_BYTES_CAP  (32U * 1024U * 1024U)

#define WLGPU_SCENE_MAX_INPUT_LAYERS   128
#define WLGPU_SCENE_INT_STRIDE         8
#define WLGPU_SCENE_FLOAT_STRIDE       16

/* DesktopFrameOut intData[0..7] offsets (frozen SPI v1) */
enum {
    WLGPU_SCENE_I_TYPE        = 0,
    WLGPU_SCENE_I_TARGET_ID   = 1,
    WLGPU_SCENE_I_SUB_TARGET  = 2,
    WLGPU_SCENE_I_Z_ORDER     = 3,
    WLGPU_SCENE_I_FLAGS       = 4,
    WLGPU_SCENE_I_COLOR0_ARGB = 5,
    WLGPU_SCENE_I_COLOR1_ARGB = 6,
    WLGPU_SCENE_I_BORDER_ARGB = 7,
};

/* DesktopFrameOut floatData[0..15] offsets (frozen SPI v1) */
enum {
    WLGPU_SCENE_F_DST_X         = 0,
    WLGPU_SCENE_F_DST_Y         = 1,
    WLGPU_SCENE_F_DST_W         = 2,
    WLGPU_SCENE_F_DST_H         = 3,
    WLGPU_SCENE_F_CLIP_X        = 4,
    WLGPU_SCENE_F_CLIP_Y        = 5,
    WLGPU_SCENE_F_CLIP_W        = 6,
    WLGPU_SCENE_F_CLIP_H        = 7,
    WLGPU_SCENE_F_UV_L          = 8,
    WLGPU_SCENE_F_UV_T          = 9,
    WLGPU_SCENE_F_UV_R          = 10,
    WLGPU_SCENE_F_UV_B          = 11,
    WLGPU_SCENE_F_CORNER_RADIUS = 12,
    WLGPU_SCENE_F_ALPHA         = 13,
    WLGPU_SCENE_F_BORDER_WIDTH  = 14,
    WLGPU_SCENE_F_SHADOW_SPREAD = 14,
    WLGPU_SCENE_F_SHADOW_BLUR   = 15,
};

/* DesktopLayerSpec TYPE_* */
enum {
    WLGPU_SCENE_TYPE_SOLID_RECT      = 1,
    WLGPU_SCENE_TYPE_WAYLAND_WINDOW  = 2,
    WLGPU_SCENE_TYPE_WAYLAND_POPUP   = 3,
    WLGPU_SCENE_TYPE_OVERLAY_TEXTURE = 4,
    WLGPU_SCENE_TYPE_SHADOW_RECT     = 5,
};

/* DesktopLayerSpec FLAG_* */
#define WLGPU_SCENE_FLAG_OPAQUE         (1U << 0)
#define WLGPU_SCENE_FLAG_CLIP_RECT      (1U << 1)
#define WLGPU_SCENE_FLAG_CLIP_ROUNDED   (1U << 2)
#define WLGPU_SCENE_FLAG_INCLUDE_POPUPS (1U << 3)
#define WLGPU_SCENE_FLAG_FILTER_NEAREST (1U << 4)
#define WLGPU_SCENE_FLAG_PREMULTIPLIED  (1U << 5)
#define WLGPU_SCENE_FLAG_UV_CROP        (1U << 6)
#define WLGPU_SCENE_FLAG_GRAD_HORIZ     (1U << 7)
#define WLGPU_SCENE_FLAG_SHADOW_HOLLOW  (1U << 8)
#define WLGPU_SCENE_FLAG_CSD_CROP       (1U << 9)

enum wlgpu_sink_mode {
    WLGPU_SINK_MODE_ATLAS   = 0,
    WLGPU_SINK_MODE_DESKTOP = 1,
};

enum wlgpu_layer_kind {
    WLGPU_LAYER_WAYLAND_AHB = 0,
    WLGPU_LAYER_SOLID_RECT  = 1,
    WLGPU_LAYER_SHADOW      = 2,
    WLGPU_LAYER_OVERLAY_TEX = 3,
    WLGPU_LAYER_CURSOR_TEX  = 4,
};

#define WLGPU_LAYER_FLAG_UV_CROP       (1U << 0)
#define WLGPU_LAYER_FLAG_GRAD_HORIZ    (1U << 1)
#define WLGPU_LAYER_FLAG_PREMULT_SRC   (1U << 2)
#define WLGPU_LAYER_FLAG_NEAREST       (1U << 3)
#define WLGPU_LAYER_FLAG_SHADOW_HOLLOW (1U << 4)
#define WLGPU_LAYER_FLAG_CSD_CROP      (1U << 5)
#define WLGPU_LAYER_FLAG_CLIP_RECT     (1U << 6)
#define WLGPU_LAYER_FLAG_CLIP_ROUNDED  (1U << 7)
#define WLGPU_LAYER_FLAG_FORCE_OPAQUE  (1U << 8)

struct wlgpu_comp_layer {
    uint8_t  kind;
    uint8_t  opaque;
    uint16_t flags;
    struct wlgpu_win *gw;
    uint32_t tex_id;
    float    dst_x, dst_y, dst_w, dst_h;
    int32_t  clip_x, clip_y, clip_w, clip_h;
    float    uv_u0, uv_v0, uv_u1, uv_v1;
    float    alpha;
    float    corner_radius;
    uint32_t color0;
    uint32_t color1;
    uint32_t border_color;
    float    border_width;
    float    shadow_blur;
    float    shadow_spread;
};

struct wlgpu_stream_layer {
    struct wlgpu_win *gw;
    int32_t tile_x, tile_y, tile_w, tile_h;
    int32_t dst_x, dst_y, dst_w, dst_h;
    int opaque;
};

typedef int (*wlgpu_desktop_expand_fn)(const int32_t *ints, const float *floats, int ncmds,
                                       struct wlgpu_comp_layer *out_layers, int cap,
                                       int32_t canvas_w, int32_t canvas_h, void *user);

/* Shared multi-window atlas & desktop hardware sink (lazy dlopen EGL/GLES2 -> generic ANativeWindow*).
 * open/close/composite MUST be called without holding g_lock. */
int wlgpu_stream_sink_open(ANativeWindow *enc_nw, int32_t width, int32_t height, int32_t fps);
int wlgpu_stream_sink_open_ex(ANativeWindow *enc_nw, int32_t width, int32_t height,
                              int32_t fps, int mode,
                              void *host_ref, void (*retire_host_ref)(void *),
                              wlgpu_desktop_expand_fn expand_fn, void *expand_user);
void wlgpu_stream_sink_close(void);
/* Bounded close for anti-ANR teardown: returns 1 if joined synchronously (setting *out_host_ref),
 * or 0 if timed out after max_wait_ms and handed off to background wl-sink-reaper. */
int wlgpu_stream_sink_close_bounded(int max_wait_ms, void **out_host_ref);
int wlgpu_stream_sink_info(ANativeWindow **out_nw, int32_t *out_w, int32_t *out_h, int32_t *out_fps);
int wlgpu_stream_sink_mode(void);

/* Desktop compositor control APIs (safe without holding g_lock; never acquire g_lock). */
int wlgpu_desktop_resize_sink(int32_t width, int32_t height);
void wlgpu_desktop_set_paused(int paused);
int wlgpu_desktop_submit_scene(const int32_t *ints, const float *floats, int ncmds,
                               uint32_t clear_argb, uint32_t layout_epoch);
int wlgpu_desktop_recomposite_if_dirty(void);
int wlgpu_desktop_upload_overlay(int32_t tex_id, int32_t width, int32_t height,
                                 int32_t dirty_x, int32_t dirty_y, int32_t dirty_w, int32_t dirty_h,
                                 const uint8_t *rgba_base, size_t buf_cap,
                                 size_t byte_offset, int32_t stride_bytes);
void wlgpu_desktop_free_overlay(int32_t tex_id);
void wlgpu_desktop_set_soft_cursor(float canvas_x, float canvas_y, int32_t hx, int32_t hy,
                                   const uint32_t *rgba, uint32_t w_px, uint32_t h_px, int visible);

/* Lock-free atomic / leaf-lock sink state helpers safe under g_lock or any JNI thread. */
void wlgpu_stream_sink_set_layout_epoch(uint32_t epoch);
int wlgpu_stream_sink_request_resubmit(void);
void wlgpu_stream_sink_mark_dirty(void);
uint64_t wlgpu_stream_sink_submitted_count(void);
int wlgpu_stream_sink_lookup_meta(int64_t pts_us, uint32_t *out_epoch, int64_t *out_submit_mono_us);

/* Tail-frame coalescing timer helpers for server_loop(). */
int wlgpu_stream_sink_poll_timeout_ms(int64_t now_ns);
int wlgpu_stream_sink_take_due(int64_t now_ns, uint32_t *out_epoch, int *out_was_forced);

/* Phase 2 composite for ATLAS mode (MUST be called without holding g_lock). */
int wlgpu_stream_sink_composite(const struct wlgpu_stream_layer *layers, int nlayers,
                                uint32_t layout_epoch, int force_resubmit, int64_t now_ns);

/* Pure math & validation helpers in wlgpu_sc.c (unit-tested on host). */
void wlgpu_stream_calc_aspect_fit(int32_t src_w, int32_t src_h,
                                  int32_t dst_w, int32_t dst_h,
                                  int32_t *out_x, int32_t *out_y,
                                  int32_t *out_w, int32_t *out_h);
int wlgpu_overlay_validate_upload(int32_t tex_id, int32_t width, int32_t height,
                                  int32_t dirty_x, int32_t dirty_y, int32_t dirty_w, int32_t dirty_h,
                                  size_t buf_cap, size_t byte_offset, int32_t stride_bytes,
                                  size_t cur_slot_bytes, size_t total_bytes,
                                  int32_t *out_dx, int32_t *out_dy, int32_t *out_dw, int32_t *out_dh,
                                  size_t *out_new_slot_bytes);
int wlgpu_shadow_build_vertices(int32_t canvas_w, int32_t canvas_h,
                                float dst_x, float dst_y, float dst_w, float dst_h,
                                float corner_radius, float shadow_blur, float shadow_spread,
                                int hollow, float out_verts[40]);

#endif
