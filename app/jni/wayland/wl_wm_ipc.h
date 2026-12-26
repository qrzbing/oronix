/*
 * Host-side C binary IPC server for Oronix External Desktop WM v1 (oronix-wm-v1).
 *
 * Drives wlgpu_stream.c and Wayland input delivery directly in C with zero JNI hop
 * on hot paths and a lock-light C hit-rect fast-path for 1-finger touch and pointer events.
 */
#ifndef ORONIX_WL_WM_IPC_H
#define ORONIX_WL_WM_IPC_H

#include "oronix_wm_proto.h"
#include <stddef.h>
#include <stdint.h>

#pragma GCC visibility push(hidden)

struct wl_wm_ipc_cbs {
    void (*on_client_state)(int connected, const char *name);
    void (*on_focused_win_changed)(int win_id);
    void (*on_win_action)(int win_id, int action);
    void (*on_host_action)(int action, uint32_t arg);
};

/* Lifecycle (never call while holding g_lock or g_stream_ctl_lock). */
int  wl_wm_ipc_start(uint64_t owner_token, const char *sock_path,
                     const struct orwm_h2c_hello *initial_hello,
                     const struct wl_wm_ipc_cbs *cbs);
void wl_wm_ipc_stop(void);

/* Lock-free state queries. */
int  wl_wm_ipc_is_connected(void);
int  wl_wm_ipc_wants_vsync(void);
int  wl_wm_ipc_get_hit_rect(uint32_t win_id, struct orwm_hit_rect *out);

/* C-side hit-rect input fast-path (returns 1 if routed directly to Wayland in C, 0 if sent to WM). */
int  wl_wm_ipc_dispatch_touch(uint32_t action, uint32_t time_ms, uint32_t active_id,
                              uint32_t count, const struct orwm_touch_pt *pts);
int  wl_wm_ipc_dispatch_pointer(uint32_t kind, uint32_t time_ms, float x, float y, int32_t arg);

/* Non-blocking H2C event emitters (never block caller; disconnect wedged WM on ring overflow). */
void wl_wm_ipc_send_output(const struct orwm_h2c_output *out);
void wl_wm_ipc_send_win_meta(int is_update, uint32_t win_id, uint32_t parent_id,
                             int32_t client_w, int32_t client_h, uint32_t flags,
                             const char *title, const char *app_id);
void wl_wm_ipc_send_win_close(uint32_t win_id);
void wl_wm_ipc_send_win_req(uint32_t win_id, uint32_t req_kind, uint32_t arg0, uint32_t arg1);
void wl_wm_ipc_send_vsync(uint64_t now_ns);
void wl_wm_ipc_send_key(uint32_t time_ms, uint32_t evdev_key, uint32_t state,
                        uint32_t mods_depressed, uint32_t mods_locked);
void wl_wm_ipc_send_back(void);

#pragma GCC visibility pop

#endif /* ORONIX_WL_WM_IPC_H */
