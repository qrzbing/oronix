#ifndef ORONIX_WL_WIRE_H
#define ORONIX_WL_WIRE_H

#include "wl_types.h"

/* --- Incoming request reader --- */

struct rd {
    const uint8_t *p;
    size_t off, len;
    int ok;
};

#pragma GCC visibility push(hidden)

extern const char MIN_XKB_KEYMAP[];
extern const size_t MIN_XKB_KEYMAP_SIZE;

/* wl_wire.c */
int32_t log_to_phys(int32_t v, int32_t s120);
int32_t phys_to_log(int32_t v, int32_t s120);
int32_t ceil_int_scale(int32_t s120);
uint32_t now_ms(void);
uint64_t now_us(void);
uint32_t next_serial(void);
size_t align4(size_t n);
struct shm_map *shm_map_new(uint8_t *data, size_t size);
void shm_map_ref(struct shm_map *m);
void shm_map_unref(struct shm_map *m);
void pool_unref(struct shm_pool *p);
void buf_unref(struct shm_buf *b);
void defer_free_gpu_buf(struct wlgpu_buf *gb);
void defer_destroy_gpu_win(struct wlgpu_win **winp);
void defer_detach_gpu_win(struct wlgpu_win *gw);
void drain_deferred_gpu_work(void);
void drain_pending_surface_ops(void);
void gw_list_init(struct gw_list *l);
void gw_list_push_cancel(struct gw_list *l, struct wlgpu_win *gw);
void gw_list_detach_and_free(struct gw_list *l);
void client_flush(struct wl_client *c);
void wl_send_raw(struct wl_client *c, uint32_t obj, uint16_t op, const void *payload, size_t plen, int fd_to_dup);
void mb_u32(struct msg_buf *m, uint32_t v);
void mb_i32(struct msg_buf *m, int32_t v);
void mb_str(struct msg_buf *m, const char *s);
void mb_arr(struct msg_buf *m, const void *d, uint32_t len);
void send_callback_done(struct wl_client *c, uint32_t cb_id, uint32_t data);
void frame_cb_push(struct wl_client *c, uint32_t *ids, int *n, uint32_t cb_id);
void frame_cb_append_list(struct wl_client *c, uint32_t *dst, int *dst_n, uint32_t *src, int *src_n);
void frame_cb_take_list(uint32_t *out, int *out_n, uint32_t *src, int *src_n);
void frame_cb_fire_list(struct wl_client *c, uint32_t *ids, int *n, uint32_t time_ms);
void frame_cb_delete_list(struct wl_client *c, uint32_t *ids, int *n);
void send_pres_discarded(struct wl_client *c, uint32_t fb_id);
void send_pres_presented(struct wl_client *c, uint32_t fb_id, const struct wl_pres_info *pi);
void pres_push_fb(struct wl_client *c, uint32_t *ids, int *n, uint32_t fbid);
void pres_discard_list(struct wl_client *c, uint32_t *ids, int *n);
void pres_move_list(struct wl_client *c, uint32_t *dst, int *dst_n, uint32_t *src, int *src_n);
void pres_take_list(uint32_t *out, int *out_n, uint32_t *src, int *src_n);
void pres_present_list(struct wl_client *c, uint32_t *ids, int *n, const struct wl_pres_info *pi);
void send_error(struct wl_client *c, uint32_t obj, uint32_t code, const char *msg);
void send_shm_sigbus_error(struct wl_client *c, const struct shm_buf *b);
struct wl_obj *obj_get(struct wl_client *c, uint32_t id);
struct wl_obj *obj_set(struct wl_client *c, uint32_t id, uint8_t type, uint8_t ver, void *ptr, uint32_t aux);
void obj_del(struct wl_client *c, uint32_t id, int notify);
void flush_or_wake(struct wl_client *c);
struct srv_obj *srv_obj_get(struct wl_client *c, uint32_t id);
uint32_t srv_offer_new(struct wl_client *c, uint32_t gen, int is_host, int src_cidx, uint32_t src_id, uint8_t type);
struct wl_surf *surf_get(struct wl_client *c, uint32_t id);
void release_buf_if_live(struct wl_client *c, uint32_t buf_id, struct shm_buf *buf);

#pragma GCC visibility pop

static inline uint32_t rd_u32(struct rd *r) {
    if (!r->ok || r->off + 4 > r->len) { r->ok = 0; return 0; }
    uint32_t v;
    memcpy(&v, r->p + r->off, 4);
    r->off += 4;
    return v;
}

static inline int32_t rd_i32(struct rd *r) {
    return (int32_t)rd_u32(r);
}

static inline const char *rd_str(struct rd *r) {
    uint32_t sl = rd_u32(r);
    if (!r->ok) return "";
    if (sl == 0) return "";
    size_t pad = align4(sl);
    if (r->off + pad > r->len || r->p[r->off + sl - 1] != '\0') { r->ok = 0; return ""; }
    const char *s = (const char *)(r->p + r->off);
    r->off += pad;
    return s;
}

static inline int pop_in_fd(struct wl_client *c) {
    if (c->in_nfds <= 0) return -1;
    int fd = c->in_fds[0];
    memmove(&c->in_fds[0], &c->in_fds[1], (size_t)(c->in_nfds - 1) * sizeof(int));
    c->in_nfds--;
    return fd;
}

#endif
