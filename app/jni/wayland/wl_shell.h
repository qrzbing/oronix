#ifndef ORONIX_WL_SHELL_H
#define ORONIX_WL_SHELL_H

#include "wl_wire.h"

#pragma GCC visibility push(hidden)

extern struct wl_win g_wins[MAX_WINS];

static inline int32_t win_base_z(const struct wl_win *w) {
    if (w && w->in_use && w->desk_active && w->desk_z_base > 0) return w->desk_z_base;
    return DMABUF_BASE_Z;
}

static inline ANativeWindow *popup_host_nw(const struct wl_popup *p) {
    if (!p || !p->in_use) return NULL;
    if (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use) {
        if (g_wins[p->win_idx].desk_hidden) return NULL;
        return g_wins[p->win_idx].nw;
    }
    return NULL;
}

/* wl_shell.c */
struct wl_win *find_win(int win_id);
struct wl_popup *find_popup(int popup_id);
int find_win_idx_for_surf(struct wl_client *c, uint32_t sid);
int win_effective_modal(const struct wl_client *c, const struct wl_win *w);
int32_t win_eff_scale120(struct wl_client *c, const struct wl_win *w);
int32_t win_v2d_x(const struct wl_win *w, int32_t v);
int32_t win_v2d_y(const struct wl_win *w, int32_t v);
void win_rect_v2d(const struct wl_win *w, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
float win_d2v_x(const struct wl_win *w, float d);
float win_d2v_y(const struct wl_win *w, float d);
int win_root_disp_rect(struct wl_client *c, const struct wl_win *w, const struct wl_surf *s, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
int32_t client_agreed_output_scale(struct wl_client *c);
void sync_client_output_scale(struct wl_client *c);
int find_surf_host(struct wl_client *c, struct wl_surf *s, struct surf_host *h);
int surf_log_size(const struct wl_surf *s, int32_t *lw, int32_t *lh);
int root_phys_rect(const struct wl_surf *s, int32_t s120, int32_t host_w, int32_t host_h, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
void send_frac_scale(struct wl_client *c, struct wl_surf *s);
void send_win_configure(struct wl_win *w);
void win_mailbox_discard(struct wl_client *c, struct wl_win *w, int send_release);
void on_win_eff_scale_changed(struct wl_client *c, struct wl_win *w, struct wl_surf *root);
void destroy_win(struct wl_win *w, int notify_java);
void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver);
void broadcast_output_info_locked(int scale_changed);

/* wl_present.c */
int present_shm_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                         int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                         int32_t z_order, float hz, struct shm_buf *b,
                         int32_t sx, int32_t sy, int32_t sw, int32_t sh);

/* wl_subsurface.c */
void slist_remove(struct wl_sub_list *l, uint32_t id);
int slist_find(const struct wl_sub_list *l, uint32_t id);
int slist_insert(struct wl_sub_list *l, int pos, uint32_t id);
int sub_is_eff_sync(struct wl_client *c, struct wl_surf *s);
void send_tree_frac_scale(struct wl_client *c, struct wl_surf *s, int depth);
void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale);
void collect_stream_surf_tree_locked(struct wl_client *c, struct wl_surf *root,
                                     const struct wl_win *w, struct wlgpu_win *root_gw,
                                     int32_t disp_ox, int32_t disp_oy,
                                     int32_t root_dx, int32_t root_dy, int32_t root_dw, int32_t root_dh,
                                     int is_popup, int win_first_layer,
                                     struct wlgpu_stream_layer *out, int *n, int cap);
void collect_detach_sub_tree(struct wl_client *c, struct wl_surf *s, struct gw_list *out, int depth);
void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth);
void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
int surf_tree_has_frame_cb(struct wl_client *c, struct wl_surf *s, int depth);
void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms, int depth);
void sub_detach_and_free(struct wl_client *c, struct wl_sub *sub);
void present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s, struct shm_buf *buf, uint32_t buf_id);
void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth);
void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth);

/* wl_popup.c */
int popup_root_disp_rect(const struct wl_win *w, const struct wl_popup *p, const struct wl_surf *ps, int32_t s120, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh);
void place_popup(struct wl_popup *p, const struct xdg_pos *pos);
void popup_release_held(struct wl_client *c, struct wl_popup *p);
void dismiss_popup_tree_collect(int pidx, struct gw_list *det);
void dismiss_popup_tree(int pidx);
void send_popup_configure(struct wl_client *c, struct wl_popup *p);
int dismiss_win_grabbed_popups_collect(int win_idx, int keep_pidx, struct gw_list *det);
int dismiss_win_grabbed_popups(int win_idx, int keep_pidx);
void raise_popup_if_occluded(int pidx);
void destroy_popup(struct wl_popup *p, int notify_java);
void present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p, struct shm_buf *buf, uint32_t buf_id, int32_t sx, int32_t sy, int32_t sw, int32_t sh);
void sync_win_popup_z_orders(int wi);
void sync_win_popups_scale(struct wl_client *c, struct wl_win *w, int send_scale);

/* wl_dispatch_surface.c */
void dispatch_surface(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_xdg(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);
void dispatch_subcomp(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r);

#pragma GCC visibility pop

#endif
