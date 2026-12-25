#ifndef ORONIX_WL_SEAT_H
#define ORONIX_WL_SEAT_H

#include "wl_wire.h"

#pragma GCC visibility push(hidden)

/* wl_data.c */
extern const char *const HOST_CLIP_MIMES[4];
int is_host_text_mime(const char *m);
const char *find_host_clip_file(const char *mime);
void clear_host_clip_files(void);
int populate_host_sel_mimes(void);
void clip_read_abort(void);
static inline int dc_supports_prim(const struct wl_obj *dev) {
    return dev && dev->type == OBJ_DATA_DEV && (dev->aux == 1 || (dev->aux == 2 && dev->ver >= 2));
}
int cancel_data_src(struct wl_client *c, uint32_t src_id);
void cancel_client_selection_source(void);
int send_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc);
void send_selection_to_client(struct wl_client *c, int force);
void broadcast_selection_to_focused(void);
int cancel_prim_src(struct wl_client *c, uint32_t src_id);
void cancel_prim_selection_source(void);
int send_prim_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc);
void send_prim_selection_to_client(struct wl_client *c, int force);
void broadcast_prim_selection_to_focused(void);
void on_prim_source_gone(int cidx, uint32_t src_id);
void maybe_start_clip_sync(void);
void start_clip_write(int fd, const uint8_t *data, size_t len);
void start_clip_write_file(int fd, const char *path);
int clip_write_step(struct clip_write *cw);
void clip_write_close(struct clip_write *cw);
uint32_t find_client_data_dev(struct wl_client *c, uint8_t *out_ver);
struct wl_dnd_drop *dnd_drop_find(int cidx, uint32_t offer_id, uint32_t gen);
struct wl_dnd_drop *dnd_drop_alloc(void);
void dnd_drop_release(int cidx, uint32_t offer_id, uint32_t gen);
uint32_t dnd_send_offer_and_enter(struct wl_client *c, uint32_t dev_id, uint8_t dev_ver,
                                  uint32_t surf_id, int32_t fx, int32_t fy,
                                  const char *const *mimes, int nmimes,
                                  uint32_t gen, uint32_t *out_serial);
void dnd_send_motion(struct wl_client *c, uint32_t dev_id, uint32_t time_ms, int32_t fx, int32_t fy);
void dnd_hover_cancel(int send_leave);
void dnd_on_client_destroy(int cidx);
void dnd_on_win_destroy(int win_idx, int send_leave);
void dnd_on_surface_destroy(int cidx, uint32_t surf_id, int send_leave);
void dnd_reset_all(void);
void on_data_source_gone(int cidx, uint32_t src_id);
void handle_clip_read_ready(short revents);
void data_reset_on_stop(void);

/* wl_seat.c */
size_t utf8_clamp(const uint8_t *s, size_t len, size_t max);
size_t utf8_floor_boundary(const uint8_t *s, size_t len, size_t pos);
void send_ti_str(struct wl_client *c, uint32_t ti_id, uint16_t op, const uint8_t *s, size_t len, int has_cursor, int32_t cb, int32_t ce);
void send_keyboard_leave(struct wl_client *c, uint32_t surf_id);
void focus_win_keyboard(struct wl_win *win);
void cancel_win_touches(struct wl_client *c, struct wl_win *win);
int surf_in_root(struct wl_client *c, uint32_t sid, uint32_t root_id);
uint32_t hit_test_root(struct wl_client *c, uint32_t root_id, int32_t s120, float px, float py, float *out_ox_px, float *out_oy_px);
int find_popup_at(int win_idx, float px, float py);
void tablet_seat_announce(struct wl_client *c, uint32_t seat_obj_id);
void tablet_tool_leave(struct wl_client *c, struct wl_tablet_tool *t, uint32_t time_ms, int send_events);
void tablet_leave_surface(struct wl_client *c, uint32_t surf_id, int send_events);
void tablet_leave_root(struct wl_client *c, uint32_t root_id, int send_events);
int client_has_tablet(struct wl_client *c);

/* wl_pointer.c */
static inline void invalidate_client_ptr_view_locked(struct wl_client *c, int win_id) {
    if (c && c->in_use && c->ptr_view_valid && c->ptr_view_win_id == win_id) {
        c->ptr_view_valid = 0;
    }
}
void send_pointer_frame(struct wl_client *c);
int send_ptr_button(struct wl_client *c, uint32_t timeMs, uint32_t btn, uint32_t state);
void release_client_ptr_buttons(struct wl_client *c, uint32_t time_ms);
void send_pointer_leave(struct wl_client *c, uint32_t surf_id);
void ensure_pointer_enter(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy);
void ensure_pointer_at_locked(struct wl_client *c, uint32_t target, uint32_t time_ms, int32_t fx, int32_t fy);
void ptr_clear_saved_for_root(struct wl_client *c, uint32_t root_id);
void send_relative_motion(struct wl_client *c, uint64_t time_us,
                          int32_t dx, int32_t dy, int32_t dx_unaccel, int32_t dy_unaccel);
struct wl_ptr_constraint *ptr_constraint_find_for_surf(struct wl_client *c, uint32_t surf_id);
struct wl_ptr_constraint *ptr_active_lock_for_win(struct wl_client *c, int win_idx);
struct wl_ptr_constraint *ptr_wanted_lock_for_win(struct wl_client *c, int win_idx);
struct wl_ptr_constraint *ptr_active_confine_for_win(struct wl_client *c, int win_idx);
void ptr_constraint_clamp_pos(struct wl_client *c, const struct wl_ptr_constraint *pc, int32_t *fx, int32_t *fy);
void ptr_constraint_maybe_activate(struct wl_client *c, struct wl_ptr_constraint *pc);
void ptr_constraints_maybe_activate_for_surf(struct wl_client *c, uint32_t surf_id);
void ptr_constraint_deactivate(struct wl_client *c, struct wl_ptr_constraint *pc, int send_event, int keep_focus);
void ptr_constraints_deactivate_surf(struct wl_client *c, uint32_t surf_id, int send_event, int keep_focus);
void ptr_constraints_deactivate_root(struct wl_client *c, uint32_t root_id, int send_event);
void ptr_locks_deactivate_win(struct wl_client *c, int win_idx, int send_event, int keep_focus);
void ptr_constraints_unlock_win(struct wl_client *c, int win_idx, int send_event, int keep_focus);
void ptr_constraints_on_surface_commit(struct wl_client *c, uint32_t surf_id);
void ptr_constraints_on_surface_destroy(struct wl_client *c, uint32_t surf_id);
void ptr_on_pointer_release(struct wl_client *c, uint32_t ptr_id);
void sync_client_ptr_locks(struct wl_client *c);
int client_has_pointer_gestures(struct wl_client *c);
int client_has_pointer_pinch(struct wl_client *c);
void ptr_gesture_begin(struct wl_client *c, uint8_t kind, uint32_t surf_id, uint32_t time_ms, uint32_t fingers);
void ptr_gesture_update(struct wl_client *c, uint8_t kind, uint32_t time_ms,
                        int32_t dfx, int32_t dfy, int32_t fscale, int32_t frot);
void ptr_gesture_end(struct wl_client *c, uint8_t kind, uint32_t time_ms, int cancelled);
void ptr_gesture_cancel_if_active(struct wl_client *c, uint32_t time_ms);
void ptr_gesture_cancel_if_surf(struct wl_client *c, uint32_t surf_id, uint32_t time_ms);
void ptr_gesture_cancel_for_root(struct wl_client *c, uint32_t root_id, uint32_t time_ms);

/* wl_dispatch_input.c */
void dispatch_srv_obj(int cidx, struct wl_client *c, uint32_t oid, uint16_t op, struct rd *r);
void dispatch_data_device(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_text_input(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_activation(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_input_ext(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);

/* wl_jni_input.c helpers shared with wl_jni_data.c / wl_wm_ipc.c / host tests */
int32_t to_fixed(jfloat px, int32_t scale120);
int32_t to_fixed_raw(double v);
void surf_local_fixed(struct wl_client *c, struct wl_win *win, int popupId,
                      uint32_t surf_id, float x, float y, int32_t eff_s120,
                      int32_t *out_fx, int32_t *out_fy);
void wl_input_route_touch_logical_c(int win_id, int popup_id, int orwm_action,
                                    uint32_t time_ms, int32_t pid,
                                    float local_x, float local_y);
void wl_input_route_pointer_logical_c(int win_id, int popup_id, int orwm_kind,
                                      uint32_t time_ms, float local_x, float local_y,
                                      int32_t arg);
void wl_input_route_key_c(int win_id, uint32_t time_ms, int evdev_key, int state,
                          int mods_depressed, int mods_locked);

/* wl_cursor.c fast-move snapshot (symmetric lock protocol: prepare under g_lock, exec after unlock) */
struct cursor_fast_move_snap {
    struct wlgpu_win *gw;
    ANativeWindow *nw;
    uint32_t snap_gen;
    int32_t dx, dy, dw, dh;
};
int cursor_prepare_fast_move_locked(struct wl_win *win, struct cursor_fast_move_snap *out);
void cursor_exec_fast_move_unlocked(const struct cursor_fast_move_snap *snap);

#pragma GCC visibility pop

#endif
