/*
 * Minimal zero-dependency rootless Wayland server for Oronix.
 * Maps each xdg_toplevel 1:1 to a native Android Activity Surface (ANativeWindow),
 * and xdg_popup / wl_subsurface / cursor layers to child ASurfaceControl.
 */
#ifndef ORONIX_WLBRIDGE_PRIV_H
#define ORONIX_WLBRIDGE_PRIV_H

#include "wl_types.h"
#include "wl_wire.h"
#include "wl_shell.h"
#include "wl_seat.h"

#pragma GCC visibility push(hidden)

extern pthread_mutex_t g_lock;
extern JavaVM *g_jvm;
extern jclass g_cls;
extern jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
extern jmethodID g_mid_popup_open, g_mid_popup_close;
extern jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;
extern jmethodID g_mid_modal, g_mid_clip_file;
extern jmethodID g_mid_deco_mode, g_mid_toplevel_req, g_mid_toplevel_limits, g_mid_desktop_vsync;
extern jmethodID g_mid_wm_client_state, g_mid_wm_focused_win, g_mid_wm_win_action, g_mid_wm_host_action;
extern int g_running;
extern int g_hud_enabled;
extern int g_allow_data_control;
extern int g_listen_fd;
extern int g_wake_fd;
extern pthread_t g_thread;
extern char g_sock_path[256];
extern int32_t g_disp_w, g_disp_h, g_disp_mm_w, g_disp_mm_h;
extern int32_t g_disp_scale120, g_disp_refresh_mhz;
extern int g_next_win_id;
extern int g_next_popup_id;
extern uint32_t g_popup_order;
extern char g_act_tokens[MAX_ACT_TOKENS][32];
extern int g_act_tok_next;
extern uint32_t g_act_tok_seq;
extern int g_keymap_fd;
extern struct wl_client g_clients[MAX_CLIENTS];
extern struct wl_win g_wins[MAX_WINS];
extern struct wl_popup g_popups[MAX_POPUPS];
extern struct java_cb g_cbs[MAX_CBS];
extern int g_ncbs;
extern struct pending_rel g_rels[MAX_PENDING_RELS];
extern int g_nrels;
extern struct wl_sel g_sel;
extern struct wl_sel g_prim_sel;
extern char g_clip_dir[256];
extern struct wl_host_clip_file g_host_clip_files[MAX_HOST_CLIP_FILES];
extern int g_nhost_clip_files;
extern uint8_t *g_host_clip;
extern size_t g_host_clip_len;
extern uint32_t g_host_clip_gen;
extern struct clip_read g_clip_read;
extern struct clip_write g_clip_writes[MAX_CLIP_WRITES];
extern int g_nclip_writes;
extern struct wl_dnd_hover g_dnd;
extern struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];
extern struct wl_soft_cursor g_cursor;

/* wlbridge.c */
static inline void wl_hud_record_frame(struct wl_win *w, int is_sub, uint32_t mode) {
    if (__builtin_expect(__atomic_load_n(&g_hud_enabled, __ATOMIC_RELAXED) == 0, 1)) return;
    if (!w) return;
    if (is_sub) {
        uint32_t f = __atomic_load_n(&w->hud_sub_frames, __ATOMIC_RELAXED);
        __atomic_store_n(&w->hud_sub_frames, f + 1U, __ATOMIC_RELAXED);
    } else {
        uint32_t f = __atomic_load_n(&w->hud_top_frames, __ATOMIC_RELAXED);
        __atomic_store_n(&w->hud_top_frames, f + 1U, __ATOMIC_RELAXED);
    }
    uint32_t shift = is_sub ? WL_HUD_SUB_MODE_SHIFT : WL_HUD_TOP_MODE_SHIFT;
    uint32_t mask = 3U << shift;
    uint32_t cur = __atomic_load_n(&w->hud_mode_flags, __ATOMIC_RELAXED);
    uint32_t next = (cur & ~mask) | ((mode & 3U) << shift);
    if (next != cur) {
        __atomic_store_n(&w->hud_mode_flags, next, __ATOMIC_RELAXED);
    }
}

static inline float win_target_refresh_hz(const struct wl_win *w) {
    if (w && w->in_use && w->refresh_hz > 0.0f) return w->refresh_hz;
    return (float)g_disp_refresh_mhz / 1000.0f;
}

static inline int win_can_present_vsync(const struct wl_win *w) {
    return w && w->in_use && w->nw != NULL && !(w->stream_active && w->stream_culled);
}

static inline uint64_t win_vsync_period_us(const struct wl_win *w) {
    float hz = win_target_refresh_hz(w);
    if (!(hz >= 24.0f)) hz = 24.0f;
    if (hz > 480.0f) hz = 480.0f;
    uint64_t p = (uint64_t)(1000000.0 / (double)hz + 0.5);
    return p > 0 ? p : 16667ULL;
}

static inline uint32_t win_vsync_period_ns(const struct wl_win *w) {
    float hz = win_target_refresh_hz(w);
    if (!(hz >= 24.0f)) hz = 24.0f;
    if (hz > 480.0f) hz = 480.0f;
    uint64_t ns = (uint64_t)(1000000000.0 / (double)hz + 0.5);
    return ns > 0 ? (uint32_t)ns : 16666667U;
}

static inline uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static inline uint64_t clip_now_ms(void) {
    return now_us() / 1000ULL;
}

void wake_server(void);
void wl_server_set_allow_data_control(int allow);
void win_request_vsync_locked(struct wl_win *w);
void fire_win_vsync_locked(struct wl_win *win, uint32_t time_ms, uint64_t pres_ns, uint32_t pres_flags);
void drain_external_vsyncs_locked(uint64_t now);
int ext_vsync_poll_timeout_locked(uint64_t now);
void client_destroy(int cidx);
void *server_loop(void *arg);

/* wl_cb.c */
void cb_init_mids(JNIEnv *env, jclass cls);
void cb_reset_on_stop(void);
void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b);
void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4);
void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len, int32_t i0, int32_t i1, int32_t i2);
void queue_cb_desktop_vsync_locked(void);
void cb_desktop_vsync_ack_locked(void);
void wl_retire_jobject(jobject gref);
void wl_drain_retired_jobjects(JNIEnv *env);
void drain_cbs(JNIEnv *env);

/* wl_present.c */
struct dmabuf_present_req {
    struct wl_client *c;
    int cidx;
    struct wlgpu_win **layer;
    ANativeWindow *nw;
    struct shm_buf *buf;
    uint32_t buf_id;
    int32_t dx, dy, dw, dh, z_order;
    float hz;
    int opaque_override;
    int32_t sx, sy, sw, sh;
    int nonblock;
    int max_busy;
    int ext_vsync;
    int ext_vsync_armed;
    int stream_culled;
    int flush_on_release;
    int skip_release_on_busy;
    int live_win_idx;
    int live_popup_idx;
    int live_id;
    struct wlgpu_win *out_gw;
    uint32_t out_snap_gen;
    int out_released;
};

int surf_is_fully_opaque(const struct wl_surf *s);
int present_dmabuf_unlocked(struct dmabuf_present_req *req);
int present_shm_opaque_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                                int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                int32_t z_order, float hz, struct shm_buf *b,
                                int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                                int surf_opaque);
void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw, int32_t dx, int32_t dy, int32_t dw, int32_t dh, int32_t z_order, float hz, struct shm_buf *b, int32_t sx, int32_t sy, int32_t sw, int32_t sh);

static inline int buf_format_is_opaque(const struct shm_buf *b) {
    if (!b) return 0;
    if (b->is_dmabuf) {
        return (b->format == 0x34325258U || b->format == 0x34324258U) ? 1 : 0; /* XRGB8888 / XBGR8888 */
    }
    return (b->format == 1U) ? 1 : 0; /* WL_SHM_FORMAT_XRGB8888 */
}

static inline void win_log_first_frame_locked(struct wl_win *w, const struct shm_buf *b, int eff_opaque) {
    if (!w || !b || w->first_frame_logged) return;
    w->first_frame_logged = 1;
    if (b->is_dmabuf) {
        LOGI("win %d first frame: dmabuf %ux%u fmt=0x%x opaque=%d",
             w->win_id, b->w, b->h, b->format, eff_opaque ? 1 : 0);
    } else {
        LOGI("win %d first frame: wl_shm %ux%u fmt=%u opaque=%d",
             w->win_id, b->w, b->h, b->format, eff_opaque ? 1 : 0);
    }
}
int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf);
int has_immediate_work_locked(void);
void present_reset_on_stop(void);
int wl_stream_maybe_composite_at(int64_t now_ns);
int wl_stream_maybe_composite(void);
int wl_desktop_expand_scene_cb(const int32_t *ints, const float *floats, int ncmds,
                               struct wlgpu_comp_layer *out_layers, int cap,
                               int32_t canvas_w, int32_t canvas_h, void *user);

/* wl_shell.c / wl_subsurface.c desktop extensions */
uint8_t win_negotiate_deco_mode(const struct wl_win *w);
void collect_desktop_win_layers_locked(struct wl_client *c, struct wl_surf *root,
                                       const struct wl_win *w, struct wlgpu_win *root_gw,
                                       const struct wlgpu_comp_layer *tmpl,
                                       int32_t canvas_w, int32_t canvas_h,
                                       struct wlgpu_comp_layer *out, int *n, int cap);
void collect_desktop_popups_locked(struct wl_client *c, const struct wl_win *w,
                                   int popup_id_filter, float anchor_x, float anchor_y,
                                   float scale_x, float scale_y,
                                   const struct wlgpu_comp_layer *tmpl,
                                   int32_t canvas_w, int32_t canvas_h,
                                   struct wlgpu_comp_layer *out, int *n, int cap);

/* wl_dispatch.c */
void dispatch_msg(int cidx, uint32_t oid, uint16_t op, const uint8_t *payload, size_t plen);

/* wl_cursor_raster.c */
struct cursor_pix *cursor_pix_alloc(uint32_t w, uint32_t h);
void cursor_pix_ref(struct cursor_pix *p);
void cursor_pix_unref(struct cursor_pix *p);
int32_t round_f32(float v);
float clamp_f32(float v, float lo, float hi);
int32_t cursor_default_size_px(const struct wl_win *win, int32_t eff_s120);
int32_t cursor_default_hotspot(int32_t sz);
struct cursor_pix *cursor_rasterize_default_arrow(int32_t sz);
struct cursor_pix *cursor_rasterize_tablet_reticle(int32_t sz);

/* wl_cursor.c */
void cursor_win_disp_bounds(const struct wl_win *win, float *out_w, float *out_h);
struct wl_tablet_tool *cursor_active_tablet_tool_locked(struct wl_client *c);
int cursor_compute_visible_locked(const struct wl_win *win, struct wl_client *c);
void cursor_ensure_pos_locked(struct wl_win *win);
void cursor_release_surf_dmabuf(struct wl_client *c, uint32_t sid);
void cursor_release_queued_dmabuf(struct wl_client *c);
void cursor_surf_clear_staging(struct wl_client *c, struct wl_surf *s);
void cursor_release_surf_dmabuf_if_unused(struct wl_client *c, uint32_t sid);
void cursor_set_surface_locked(struct wl_client *c, uint32_t err_oid,
                               int focused_ok, uint32_t expected_serial,
                               uint32_t serial, uint32_t sid, int32_t hx, int32_t hy,
                               uint32_t *dst_surf_id, int32_t *dst_hx, int32_t *dst_hy,
                               uint8_t *dst_mode);
void cursor_on_surface_destroy(struct wl_client *c, struct wl_surf *s);
void cursor_on_client_change(struct wl_client *c, int pixels_changed);
void cursor_on_client_destroy(int cidx);
void cursor_on_win_destroy(int win_id);
void cursor_on_win_focus_change(struct wl_win *win);
void cursor_on_win_geom_change(struct wl_win *win, int nw_changed, int scale_changed, int geom_changed);
void cursor_on_lock_change(struct wl_win *win, struct wl_client *c);
void cursor_on_tablet_tool_gone(struct wl_client *c, uint32_t tool_id);
void cursor_switch_to_pointer_locked(struct wl_win *win, struct wl_client *c);
void cursor_sync_from_tablet_locked(struct wl_win *win, struct wl_client *c,
                                    uint32_t active_tool_id, float disp_x, float disp_y);
void cursor_collect_detach_for_nw(ANativeWindow *nw, int win_id, struct gw_list *det);
void cursor_sync_from_surf_fixed(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy);
void cursor_sync_from_disp_locked(struct wl_win *win, float disp_x, float disp_y);
int cursor_find_vsync_win_id(struct wl_client *c);
void cursor_fire_vsync_frames_locked(struct wl_client *c, struct wl_win *win, uint32_t time_ms);
void cursor_sync_client_surfaces_locked(struct wl_client *c, struct wl_win *win, int send_scale, int check_vsync);
void cursor_commit_surface(int cidx, struct wl_client *c, struct wl_surf *s,
                           int32_t off_x, int32_t off_y, int dst_changed);
void drain_soft_cursor(void);
void cursor_reset_on_stop(void);
void cursor_desktop_update(ANativeWindow *cursor_parent_nw, int target_win_id,
                           float canvas_x, float canvas_y, int cursor_shape, int visible,
                           int32_t canvas_w, int32_t canvas_h);
void cursor_desktop_detach(void);

/* wl_jni.c */
int wl_create_keymap_fd_ex(const char *sock_path, int allow_proc_reopen);
int wl_desktop_set_windows_c(int64_t owner_token,
                             const int32_t *win_ids, const int32_t *log_sizes,
                             const int32_t *scales120, const uint32_t *wm_flags,
                             const int32_t *culled_arr, int count, float refresh_hz);
int wl_desktop_submit_scene_c(int64_t owner_token,
                              const int32_t *ints, const float *floats,
                              int layer_count, uint32_t clear_argb, uint32_t layout_epoch);
int wl_desktop_upload_overlay_c(int64_t owner_token, int32_t tex_id,
                                int32_t width, int32_t height,
                                int32_t dirty_x, int32_t dirty_y,
                                int32_t dirty_w, int32_t dirty_h,
                                const uint8_t *rgba_base, size_t buf_cap,
                                size_t byte_offset, int32_t stride_bytes);
void wl_desktop_free_overlay_c(int64_t owner_token, int32_t tex_id);

#pragma GCC visibility pop

#endif
