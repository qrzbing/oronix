/*
 * Hardware cursor (wl_pointer.set_cursor + API 29+ ASurfaceControl) and
 * Trackpad/relative soft-cursor JNI bridge for Oronix.
 */
#include "wlbridge_priv.h"

struct wl_soft_cursor g_cursor = {
    .uploaded_cidx = -1,
};

/* --- Immutable refcounted RGBA8888 cursor pixel buffer --- */

struct cursor_pix *cursor_pix_alloc(uint32_t w, uint32_t h) {
    if (w == 0 || h == 0 || w > MAX_CURSOR_DIM || h > MAX_CURSOR_DIM) return NULL;
    size_t npix = (size_t)w * (size_t)h;
    struct cursor_pix *p = malloc(sizeof(*p) + npix * sizeof(uint32_t));
    if (!p) return NULL;
    p->refs = 1;
    p->w = w;
    p->h = h;
    return p;
}

void cursor_pix_ref(struct cursor_pix *p) {
    if (p) __atomic_fetch_add(&p->refs, 1, __ATOMIC_RELAXED);
}

void cursor_pix_unref(struct cursor_pix *p) {
    if (!p) return;
    if (__atomic_sub_fetch(&p->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        free(p);
    }
}

/* --- Small math helpers (zero libm dependency) --- */

static inline int32_t round_f32(float v) {
    return (int32_t)(v >= 0.0f ? (v + 0.5f) : (v - 0.5f));
}

static inline float clamp_f32(float v, float lo, float hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

static void win_disp_bounds(const struct wl_win *win, float *out_w, float *out_h) {
    int32_t w = (win && win->disp_w > 0) ? win->disp_w : ((win && win->phys_w > 0) ? win->phys_w : g_disp_w);
    int32_t h = (win && win->disp_h > 0) ? win->disp_h : ((win && win->phys_h > 0) ? win->phys_h : g_disp_h);
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    *out_w = (float)w;
    *out_h = (float)h;
}

/* --- Procedural HiDPI premultiplied-RGBA8888 default arrow rasterizer --- */

static int32_t cursor_default_size_px(const struct wl_win *win, int32_t eff_s120) {
    int32_t sz = win_v2d_x(win, log_to_phys(24, eff_s120));
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    return sz;
}

static int32_t cursor_default_hotspot(int32_t sz) {
    int32_t m = sz / 16;
    return m >= 2 ? m : 2;
}

static int point_in_poly(float x, float y, const float *vx, const float *vy, int n) {
    int inside = 0;
    for (int i = 0, j = n - 1; i < n; j = i++) {
        if (((vy[i] > y) != (vy[j] > y)) &&
            (x < (vx[j] - vx[i]) * (y - vy[i]) / (vy[j] - vy[i]) + vx[i])) {
            inside = !inside;
        }
    }
    return inside;
}

static float seg_dist_sq(float px, float py, float ax, float ay, float bx, float by) {
    float abx = bx - ax, aby = by - ay;
    float apx = px - ax, apy = py - ay;
    float denom = abx * abx + aby * aby;
    float t = denom > 0.0f ? (apx * abx + apy * aby) / denom : 0.0f;
    if (t < 0.0f) t = 0.0f;
    else if (t > 1.0f) t = 1.0f;
    float dx = px - (ax + t * abx);
    float dy = py - (ay + t * aby);
    return dx * dx + dy * dy;
}

static struct cursor_pix *cursor_rasterize_default_arrow(int32_t sz) {
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    struct cursor_pix *pix = cursor_pix_alloc((uint32_t)sz, (uint32_t)sz);
    if (!pix) return NULL;

    static const float nx[7] = { 0.00f, 0.00f, 0.21f, 0.36f, 0.49f, 0.34f, 0.59f };
    static const float ny[7] = { 0.00f, 0.78f, 0.60f, 0.90f, 0.84f, 0.54f, 0.54f };
    int32_t margin = cursor_default_hotspot(sz);
    float sc = (float)(sz - 2 * margin);
    float vx[7], vy[7];
    for (int i = 0; i < 7; i++) {
        vx[i] = (float)margin + nx[i] * sc;
        vy[i] = (float)margin + ny[i] * sc;
    }
    float bw = (float)sz * 0.055f;
    if (bw < 1.25f) bw = 1.25f;
    float bw2 = bw * bw;

    for (int32_t y = 0; y < sz; y++) {
        uint32_t *row = pix->rgba + (size_t)y * (size_t)sz;
        for (int32_t x = 0; x < sz; x++) {
            uint32_t sum_rgb = 0, sum_a = 0;
            for (int sy = 0; sy < 4; sy++) {
                float py = (float)y + ((float)sy + 0.5f) * 0.25f;
                for (int sx = 0; sx < 4; sx++) {
                    float px = (float)x + ((float)sx + 0.5f) * 0.25f;
                    if (point_in_poly(px, py, vx, vy, 7)) {
                        sum_rgb += 255U;
                        sum_a += 255U;
                    } else {
                        float md2 = bw2 + 1.0f;
                        for (int i = 0, j = 6; i < 7; j = i++) {
                            float d2 = seg_dist_sq(px, py, vx[j], vy[j], vx[i], vy[i]);
                            if (d2 < md2) md2 = d2;
                        }
                        if (md2 <= bw2) {
                            sum_a += 255U; /* opaque black outline */
                        }
                    }
                }
            }
            uint32_t c = (sum_rgb + 8U) >> 4;
            uint32_t a = (sum_a + 8U) >> 4;
            if (c > a) c = a; /* guarantee valid premultiplied alpha */
            row[x] = (a << 24) | (c << 16) | (c << 8) | c;
        }
    }
    return pix;
}

static struct cursor_pix *cursor_rasterize_tablet_reticle(int32_t sz) {
    if (sz < 24) sz = 24;
    if (sz > 96) sz = 96;
    struct cursor_pix *pix = cursor_pix_alloc((uint32_t)sz, (uint32_t)sz);
    if (!pix) return NULL;

    float half = (float)(sz / 2);
    float cx = half + 0.5f;
    float cy = half + 0.5f;
    float stroke_half = (float)sz * 0.032f;
    if (stroke_half < 0.75f) stroke_half = 0.75f;
    float halo = (float)sz * 0.042f;
    if (halo < 1.0f) halo = 1.0f;
    float dot_r = stroke_half * 1.25f;
    float dot_r2 = dot_r * dot_r;
    float dot_halo_r = dot_r + halo;
    float dot_halo_r2 = dot_halo_r * dot_halo_r;
    float halo2 = halo * halo;
    float arm_in = half * 0.36f;
    if (arm_in < dot_halo_r + 1.2f) arm_in = dot_halo_r + 1.2f;
    float arm_out = half * 0.82f;
    if (arm_out + halo > half - 1.5f) arm_out = half - 1.5f - halo;
    if (arm_out < arm_in + 2.0f) arm_out = arm_in + 2.0f;

    for (int32_t y = 0; y < sz; y++) {
        uint32_t *row = pix->rgba + (size_t)y * (size_t)sz;
        for (int32_t x = 0; x < sz; x++) {
            uint32_t sum_rgb = 0, sum_a = 0;
            for (int sy = 0; sy < 4; sy++) {
                float py = (float)y + ((float)sy + 0.5f) * 0.25f;
                float dy = py - cy;
                float ady = dy >= 0.0f ? dy : -dy;
                for (int sx = 0; sx < 4; sx++) {
                    float px = (float)x + ((float)sx + 0.5f) * 0.25f;
                    float dx = px - cx;
                    float adx = dx >= 0.0f ? dx : -dx;
                    float r2 = dx * dx + dy * dy;
                    int in_white = (r2 <= dot_r2) ||
                                   (ady <= stroke_half && adx >= arm_in && adx <= arm_out) ||
                                   (adx <= stroke_half && ady >= arm_in && ady <= arm_out);
                    if (in_white) {
                        sum_rgb += 255U;
                        sum_a += 255U;
                    } else {
                        int in_halo = (r2 <= dot_halo_r2);
                        if (!in_halo) {
                            float qx = adx < arm_in ? (arm_in - adx)
                                                    : (adx > arm_out ? (adx - arm_out) : 0.0f);
                            float qy = ady > stroke_half ? (ady - stroke_half) : 0.0f;
                            if (qx * qx + qy * qy <= halo2) in_halo = 1;
                        }
                        if (!in_halo) {
                            float vx = adx > stroke_half ? (adx - stroke_half) : 0.0f;
                            float vy = ady < arm_in ? (arm_in - ady)
                                                    : (ady > arm_out ? (ady - arm_out) : 0.0f);
                            if (vx * vx + vy * vy <= halo2) in_halo = 1;
                        }
                        if (in_halo) {
                            sum_a += 255U; /* opaque black outline */
                        }
                    }
                }
            }
            uint32_t c = (sum_rgb + 8U) >> 4;
            uint32_t a = (sum_a + 8U) >> 4;
            if (c > a) c = a; /* guarantee valid premultiplied alpha */
            row[x] = (a << 24) | (c << 16) | (c << 8) | c;
        }
    }
    return pix;
}

/* --- Cursor visibility, geometry & lifecycle helpers (caller holds g_lock) --- */

static struct wl_tablet_tool *cursor_active_tablet_tool_locked(struct wl_client *c) {
    if (!c || !c->in_use || c->dead) return NULL;
    if (g_cursor.active_src != WL_CURSOR_SRC_TABLET || !g_cursor.active_tool_id) return NULL;
    struct srv_obj *so = srv_obj_get(c, g_cursor.active_tool_id);
    if (!so || so->type != OBJ_TABLET_TOOL || !so->tool) return NULL;
    return so->tool;
}

static int cursor_surf_is_bound_locked(struct wl_client *c, uint32_t sid) {
    if (!c || !c->in_use || !sid) return 0;
    if (c->cursor_surf_id == sid) return 1;
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                so->tool->cursor_surf_id == sid) {
                return 1;
            }
        }
    }
    return 0;
}

static int cursor_is_active_surf_locked(struct wl_client *c, uint32_t sid) {
    if (!c || !c->in_use || !sid) return 0;
    if (g_cursor.active_src == WL_CURSOR_SRC_TABLET) {
        struct wl_win *cwin = (g_cursor.enabled && g_cursor.win_id > 0) ? find_win(g_cursor.win_id) : NULL;
        if (cwin && cwin->in_use && cwin->client_idx == (int)(c - g_clients)) {
            struct wl_tablet_tool *t = cursor_active_tablet_tool_locked(c);
            return (t && t->cursor_mode == WL_CURSOR_CUSTOM && t->cursor_surf_id == sid) ? 1 : 0;
        }
    }
    return (c->cursor_mode == WL_CURSOR_CUSTOM && c->cursor_surf_id == sid) ? 1 : 0;
}

static int cursor_compute_visible_locked(const struct wl_win *win, struct wl_client *c) {
    if (!win || !win->in_use || !c || !c->in_use || c->dead) return 0;
    if (!win->focused) return 0;
    int wi = (int)(win - g_wins);
    if (win->ptr_locked || ptr_active_lock_for_win(c, wi) != NULL) return 0;
    if (g_cursor.active_src == WL_CURSOR_SRC_TABLET) {
        if (g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE) return 1;
        struct wl_tablet_tool *t = cursor_active_tablet_tool_locked(c);
        if (t) {
            if (t->cursor_mode == WL_CURSOR_HIDDEN) return 0;
            if (t->cursor_mode == WL_CURSOR_CUSTOM) {
                struct wl_surf *s = surf_get(c, t->cursor_surf_id);
                if (!s) return 1; /* fallback to reticle */
                return s->cursor_has_buf ? 1 : 0;
            }
        }
        return 1; /* WL_CURSOR_UNSET or vanished tool -> built-in tablet reticle */
    }
    if (c->cursor_mode == WL_CURSOR_HIDDEN) return 0;
    if (c->cursor_mode == WL_CURSOR_CUSTOM) {
        struct wl_surf *s = surf_get(c, c->cursor_surf_id);
        if (!s) return 1; /* fallback to default arrow */
        return s->cursor_has_buf ? 1 : 0;
    }
    return 1; /* WL_CURSOR_UNSET -> built-in default arrow */
}

static void cursor_compute_custom_rect(const struct wl_win *win,
                                       const struct wl_surf *cs, int32_t hx, int32_t hy,
                                       int32_t eff_s120,
                                       int32_t *out_dw, int32_t *out_dh,
                                       int32_t *out_hx_d, int32_t *out_hy_d) {
    int32_t lw = 0, lh = 0;
    if (!surf_log_size(cs, &lw, &lh) || lw <= 0 || lh <= 0) {
        lw = cs->c_bw > 0 ? (int32_t)cs->c_bw : 24;
        lh = cs->c_bh > 0 ? (int32_t)cs->c_bh : 24;
    }
    int32_t vw = log_to_phys(lw, eff_s120); if (vw < 1) vw = 1;
    int32_t vh = log_to_phys(lh, eff_s120); if (vh < 1) vh = 1;
    int32_t dw = win_v2d_x(win, vw); if (dw < 1) dw = 1;
    int32_t dh = win_v2d_y(win, vh); if (dh < 1) dh = 1;
    int32_t hx_d = win_v2d_x(win, log_to_phys(hx, eff_s120));
    int32_t hy_d = win_v2d_y(win, log_to_phys(hy, eff_s120));
    *out_dw = dw;
    *out_dh = dh;
    *out_hx_d = hx_d;
    *out_hy_d = hy_d;
}

static void cursor_ensure_pos_locked(struct wl_win *win) {
    if (!win || !win->in_use) return;
    if (g_cursor.win_id == win->win_id && g_cursor.pos_init) return;
    float bw, bh;
    win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    if (win->has_last_ptr) {
        g_cursor.x = clamp_f32(win->last_ptr_x, 0.0f, max_x);
        g_cursor.y = clamp_f32(win->last_ptr_y, 0.0f, max_y);
    } else {
        g_cursor.x = bw * 0.5f;
        g_cursor.y = bh * 0.5f;
    }
    if (g_cursor.win_id == win->win_id) {
        g_cursor.pos_init = 1;
    }
    g_cursor.pos_seq++;
}

static void cursor_hit_test_locked(struct wl_win *win, struct wl_client *c, float x, float y,
                                   uint32_t *out_target, int32_t *out_fx, int32_t *out_fy) {
    int wi = (int)(win - g_wins);
    int32_t eff_s120 = win_eff_scale120(c, win);
    struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
    if (conf) {
        uint32_t target = conf->surf_id;
        int32_t fx = 0, fy = 0;
        surf_local_fixed(c, win, 0, target, x, y, eff_s120, &fx, &fy);
        ptr_constraint_clamp_pos(c, conf, &fx, &fy);
        *out_target = target;
        *out_fx = fx;
        *out_fy = fy;
        return;
    }
    uint32_t root_sid = win->surf_id;
    float rx = x, ry = y;
    int pi = find_popup_at(wi, x, y);
    if (pi < 0 && c->nptr_btns > 0 && c->ptr_grab_popup_id > 0) {
        struct wl_popup *gp = find_popup(c->ptr_grab_popup_id);
        if (gp && gp->win_idx == wi && gp->mapped && !gp->done_sent) {
            pi = (int)(gp - g_popups);
        }
    }
    if (pi >= 0) {
        root_sid = g_popups[pi].surf_id;
        rx = x - (float)g_popups[pi].phys_x;
        ry = y - (float)g_popups[pi].phys_y;
    }
    float vx = win_d2v_x(win, rx), vy = win_d2v_y(win, ry);
    float ox = 0.0f, oy = 0.0f;
    *out_target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
    *out_fx = to_fixed(vx - ox, eff_s120);
    *out_fy = to_fixed(vy - oy, eff_s120);
}

static void cursor_release_surf_dmabuf(struct wl_client *c, uint32_t sid) {
    if (!c || !c->in_use || !sid) return;
    struct wl_surf *cs = surf_get(c, sid);
    if (cs && cs->cursor_dmabuf) {
        if (!c->dead) {
            release_buf_if_live(c, cs->cursor_dmabuf_id, cs->cursor_dmabuf);
            flush_or_wake(c);
        }
        buf_unref(cs->cursor_dmabuf);
        cs->cursor_dmabuf = NULL;
        cs->cursor_dmabuf_id = 0;
    }
}

void cursor_release_surf_dmabuf_if_unused(struct wl_client *c, uint32_t sid) {
    if (!c || !c->in_use || !sid) return;
    if (cursor_surf_is_bound_locked(c, sid)) return;
    cursor_release_surf_dmabuf(c, sid);
}

static void cursor_release_queued_dmabuf(struct wl_client *c) {
    if (!c || !c->in_use) return;
    if (c->cursor_surf_id) cursor_release_surf_dmabuf(c, c->cursor_surf_id);
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool && so->tool->cursor_surf_id) {
                cursor_release_surf_dmabuf(c, so->tool->cursor_surf_id);
            }
        }
    }
}

void cursor_surf_clear_staging(struct wl_client *c, struct wl_surf *s) {
    if (!s) return;
    cursor_pix_unref(s->cursor_pix);
    s->cursor_pix = NULL;
    if (s->cursor_dmabuf) {
        if (c && c->in_use && !c->dead) {
            release_buf_if_live(c, s->cursor_dmabuf_id, s->cursor_dmabuf);
        }
        buf_unref(s->cursor_dmabuf);
        s->cursor_dmabuf = NULL;
        s->cursor_dmabuf_id = 0;
    }
    s->cursor_has_buf = 0;
}

void cursor_on_surface_destroy(struct wl_client *c, struct wl_surf *s) {
    if (!s) return;
    cursor_surf_clear_staging(c, s);
    int changed = 0;
    if (c && c->in_use) {
        int cidx = (int)(c - g_clients);
        if (g_cursor.uploaded_cidx == cidx && g_cursor.uploaded_surf_id == s->id) {
            g_cursor.uploaded_kind = 0;
            g_cursor.uploaded_cidx = -1;
            g_cursor.uploaded_surf_id = 0;
            g_cursor.uploaded_ver = 0;
        }
        if (c->cursor_surf_id == s->id) {
            c->cursor_surf_id = 0;
            c->cursor_hx = 0;
            c->cursor_hy = 0;
            c->cursor_mode = WL_CURSOR_UNSET;
            changed = 1;
        }
        if (c->srv_objs) {
            for (int i = 0; i < MAX_SRV_OBJS; i++) {
                struct srv_obj *so = &c->srv_objs[i];
                if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                    so->tool->cursor_surf_id == s->id) {
                    so->tool->cursor_surf_id = 0;
                    so->tool->cursor_hx = 0;
                    so->tool->cursor_hy = 0;
                    so->tool->cursor_mode = WL_CURSOR_UNSET;
                    changed = 1;
                }
            }
        }
    }
    if (changed) {
        cursor_on_client_change(c, 1);
    }
}

void cursor_on_client_change(struct wl_client *c, int pixels_changed) {
    if (!c || !g_cursor.enabled || g_cursor.win_id <= 0) return;
    struct wl_win *win = find_win(g_cursor.win_id);
    if (!win || !win->in_use) return;
    int cidx = (int)(c - g_clients);
    if (win->client_idx != cidx) return;
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    if (pixels_changed) {
        g_cursor.needs_sync = 1;
    } else {
        g_cursor.needs_move = 1;
    }
    wake_server();
}

void cursor_on_client_destroy(int cidx) {
    if (g_cursor.uploaded_cidx == cidx) {
        g_cursor.uploaded_kind = 0;
        g_cursor.uploaded_cidx = -1;
        g_cursor.uploaded_surf_id = 0;
        g_cursor.uploaded_ver = 0;
    }
}

void cursor_on_win_destroy(int win_id) {
    if (g_cursor.win_id != win_id) return;
    struct wl_win *win = find_win(win_id);
    if (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS) {
        cursor_release_queued_dmabuf(&g_clients[win->client_idx]);
    }
    g_cursor.enabled = 0;
    g_cursor.win_id = 0;
    g_cursor.pos_init = 0;
    g_cursor.visible = 0;
    g_cursor.needs_sync = 0;
    g_cursor.needs_move = 0;
    g_cursor.active_src = WL_CURSOR_SRC_POINTER;
    g_cursor.active_tool_id = 0;
    g_cursor.attached_nw = NULL;
    g_cursor.uploaded_kind = 0;
    g_cursor.uploaded_cidx = -1;
    g_cursor.uploaded_surf_id = 0;
    g_cursor.uploaded_ver = 0;
    defer_destroy_gpu_win(&g_cursor.gpu);
}

void cursor_on_win_focus_change(struct wl_win *win) {
    if (!win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    struct wl_client *c = &g_clients[win->client_idx];
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    g_cursor.needs_sync = 1;
    wake_server();
}

void cursor_on_win_geom_change(struct wl_win *win, int nw_changed, int scale_changed, int geom_changed) {
    if (!win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    if (geom_changed && g_cursor.pos_init) {
        float bw, bh;
        win_disp_bounds(win, &bw, &bh);
        float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
        float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
        g_cursor.x = clamp_f32(g_cursor.x, 0.0f, max_x);
        g_cursor.y = clamp_f32(g_cursor.y, 0.0f, max_y);
        g_cursor.pos_seq++;
    }
    struct wl_client *c = &g_clients[win->client_idx];
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    if (win->nw && (nw_changed || scale_changed || geom_changed)) {
        g_cursor.needs_sync = 1;
        wake_server();
    }
}

void cursor_on_lock_change(struct wl_win *win, struct wl_client *c) {
    if (!win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    g_cursor.needs_sync = 1;
    wake_server();
}

void cursor_on_tablet_tool_gone(struct wl_client *c, uint32_t tool_id) {
    if (!c || !tool_id || !g_cursor.enabled || g_cursor.win_id <= 0) return;
    if (g_cursor.active_src != WL_CURSOR_SRC_TABLET || g_cursor.active_tool_id != tool_id) return;
    struct wl_win *win = find_win(g_cursor.win_id);
    int cidx = (int)(c - g_clients);
    if (!win || !win->in_use || win->client_idx != cidx) return;
    g_cursor.active_src = WL_CURSOR_SRC_POINTER;
    g_cursor.active_tool_id = 0;
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    g_cursor.needs_sync = 1;
    wake_server();
}

void cursor_switch_to_pointer_locked(struct wl_win *win, struct wl_client *c) {
    if (!win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    if (g_cursor.active_src == WL_CURSOR_SRC_POINTER && g_cursor.active_tool_id == 0) return;
    uint32_t old_tid = g_cursor.active_tool_id;
    g_cursor.active_src = WL_CURSOR_SRC_POINTER;
    g_cursor.active_tool_id = 0;
    if (old_tid && c && c->in_use) {
        struct srv_obj *so = srv_obj_get(c, old_tid);
        if (so && so->type == OBJ_TABLET_TOOL && so->tool &&
            so->tool->cursor_surf_id && so->tool->cursor_surf_id != c->cursor_surf_id) {
            cursor_release_surf_dmabuf(c, so->tool->cursor_surf_id);
        }
    }
    g_cursor.visible = cursor_compute_visible_locked(win, c);
    g_cursor.needs_sync = 1;
    wake_server();
}

void cursor_sync_from_tablet_locked(struct wl_win *win, struct wl_client *c,
                                    uint32_t active_tool_id, float disp_x, float disp_y) {
    if (!win || !win->in_use || !c || !c->in_use || c->dead) return;
    if (!g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    float bw, bh;
    win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    float cx = clamp_f32(disp_x, 0.0f, max_x);
    float cy = clamp_f32(disp_y, 0.0f, max_y);
    win->last_ptr_x = cx;
    win->last_ptr_y = cy;
    win->has_last_ptr = 1;
    g_cursor.x = cx;
    g_cursor.y = cy;
    g_cursor.pos_init = 1;
    g_cursor.pos_seq++;
    if (g_cursor.active_src != WL_CURSOR_SRC_TABLET || g_cursor.active_tool_id != active_tool_id) {
        if (g_cursor.active_src == WL_CURSOR_SRC_POINTER && c->cursor_surf_id) {
            struct srv_obj *nso = srv_obj_get(c, active_tool_id);
            uint32_t new_csid = (nso && nso->type == OBJ_TABLET_TOOL && nso->tool)
                                ? nso->tool->cursor_surf_id : 0;
            if (c->cursor_surf_id != new_csid) {
                cursor_release_surf_dmabuf(c, c->cursor_surf_id);
            }
        }
        g_cursor.active_src = WL_CURSOR_SRC_TABLET;
        g_cursor.active_tool_id = active_tool_id;
        g_cursor.visible = cursor_compute_visible_locked(win, c);
        g_cursor.needs_sync = 1;
        wake_server();
    } else {
        g_cursor.needs_move = 1;
    }
}

void cursor_collect_detach_for_nw(ANativeWindow *nw, int win_id, struct gw_list *det) {
    int matches_nw = (nw != NULL && g_cursor.attached_nw == nw);
    int matches_win = (win_id > 0 && g_cursor.win_id == win_id);
    if (!matches_nw && !matches_win) return;
    if (g_cursor.gpu) {
        gw_list_push_cancel(det, g_cursor.gpu);
    }
    g_cursor.attached_nw = NULL;
    g_cursor.needs_sync = 0;
    g_cursor.needs_move = 0;
}

void cursor_sync_from_surf_fixed(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy) {
    if (!c || !c->in_use || !surf_id) return;
    struct wl_surf *s = surf_get(c, surf_id);
    struct surf_host h;
    if (!s || !find_surf_host(c, s, &h) || !h.win || !h.win->in_use) return;
    struct wl_win *win = h.win;
    double sc = h.s120 > 0 ? (double)h.s120 : 120.0;
    double lx = (double)fx / 256.0;
    double ly = (double)fy / 256.0;
    double vx = (lx + (double)h.ox) * sc / 120.0;
    double vy = (ly + (double)h.oy) * sc / 120.0;
    double dx = (win->phys_w > 0 && win->disp_w > 0 && win->disp_w != win->phys_w)
                ? (vx * (double)win->disp_w / (double)win->phys_w) : vx;
    double dy = (win->phys_h > 0 && win->disp_h > 0 && win->disp_h != win->phys_h)
                ? (vy * (double)win->disp_h / (double)win->phys_h) : vy;
    if (h.root && h.root->popup_idx >= 0) {
        struct wl_popup *p = &g_popups[h.root->popup_idx];
        dx += (double)p->phys_x;
        dy += (double)p->phys_y;
    }
    float bw, bh;
    win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    float cx = clamp_f32((float)dx, 0.0f, max_x);
    float cy = clamp_f32((float)dy, 0.0f, max_y);
    win->last_ptr_x = cx;
    win->last_ptr_y = cy;
    win->has_last_ptr = 1;
    if (g_cursor.enabled && g_cursor.win_id == win->win_id) {
        g_cursor.x = cx;
        g_cursor.y = cy;
        g_cursor.pos_init = 1;
        g_cursor.pos_seq++;
        g_cursor.needs_move = 1;
        wake_server();
    }
}

void cursor_sync_from_disp_locked(struct wl_win *win, float disp_x, float disp_y) {
    if (!win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return;
    float bw, bh;
    win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    g_cursor.x = clamp_f32(disp_x, 0.0f, max_x);
    g_cursor.y = clamp_f32(disp_y, 0.0f, max_y);
    g_cursor.pos_init = 1;
    g_cursor.pos_seq++;
    g_cursor.needs_move = 1;
}

int cursor_prepare_fast_move_locked(struct wl_win *win, struct cursor_fast_move_snap *out) {
    if (!out || !win || !win->in_use || !g_cursor.enabled || g_cursor.win_id != win->win_id) return 0;
    if (!wlgpu_has_sc() || !win->nw) return 0;
    if (!g_cursor.needs_sync && g_cursor.gpu && g_cursor.attached_nw == win->nw) {
        if (!g_cursor.visible) {
            g_cursor.needs_move = 0;
            return 0;
        }
        if (g_cursor.uploaded_dw > 0 && g_cursor.uploaded_dh > 0) {
            struct wlgpu_win *gw = g_cursor.gpu;
            wlgpu_win_ref(gw);
            ANativeWindow *nw = win->nw;
            ANativeWindow_acquire(nw);
            out->gw = gw;
            out->nw = nw;
            out->snap_gen = wlgpu_win_detach_gen(gw);
            out->dx = round_f32(g_cursor.x) - g_cursor.uploaded_hx_d;
            out->dy = round_f32(g_cursor.y) - g_cursor.uploaded_hy_d;
            out->dw = g_cursor.uploaded_dw;
            out->dh = g_cursor.uploaded_dh;
            g_cursor.needs_move = 0;
            return 1;
        }
        return 0;
    }
    g_cursor.needs_move = 1;
    wake_server();
    return 0;
}

void cursor_exec_fast_move_unlocked(const struct cursor_fast_move_snap *snap) {
    if (!snap || !snap->gw || !snap->nw) return;
    wlgpu_cursor_move(snap->gw, snap->snap_gen, snap->nw,
                      snap->dx, snap->dy, snap->dw, snap->dh, CURSOR_Z, 1);
    ANativeWindow_release(snap->nw);
    wlgpu_win_unref(snap->gw);
}

int cursor_find_vsync_win_id(struct wl_client *c) {
    if (!c || !c->in_use || c->dead) return 0;
    int cidx = (int)(c - g_clients);
    if (cidx < 0 || cidx >= MAX_CLIENTS) return 0;
    if (g_cursor.enabled && g_cursor.win_id > 0) {
        struct wl_win *cw = find_win(g_cursor.win_id);
        if (cw && cw->in_use && cw->client_idx == cidx && cw->nw) return cw->win_id;
    }
    if (c->focused_ptr_surf) {
        int wi = find_win_idx_for_surf(c, c->focused_ptr_surf);
        if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].nw) return g_wins[wi].win_id;
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool && so->tool->focused_surf) {
                int wi = find_win_idx_for_surf(c, so->tool->focused_surf);
                if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].nw) return g_wins[wi].win_id;
            }
        }
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx && g_wins[i].focused && g_wins[i].nw) {
            return g_wins[i].win_id;
        }
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx && g_wins[i].nw) {
            return g_wins[i].win_id;
        }
    }
    return 0;
}

static void cursor_fire_surf_frame_locked(struct wl_client *c, struct wl_win *win,
                                          uint32_t sid, uint32_t time_ms) {
    if (!sid) return;
    struct wl_surf *cs = surf_get(c, sid);
    if (cs && cs->committed_frame_cb) {
        int vwid = cursor_find_vsync_win_id(c);
        if (vwid == win->win_id || vwid == 0) {
            uint32_t cb = cs->committed_frame_cb;
            cs->committed_frame_cb = 0;
            send_callback_done(c, cb, time_ms);
        }
    }
}

void cursor_fire_vsync_frames_locked(struct wl_client *c, struct wl_win *win, uint32_t time_ms) {
    if (!c || !c->in_use || c->dead || !win || !win->in_use) return;
    if (c->cursor_surf_id) {
        cursor_fire_surf_frame_locked(c, win, c->cursor_surf_id, time_ms);
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool && so->tool->cursor_surf_id) {
                cursor_fire_surf_frame_locked(c, win, so->tool->cursor_surf_id, time_ms);
            }
        }
    }
}

static void cursor_sync_one_surf_locked(struct wl_client *c, struct wl_win *win, uint32_t sid,
                                        int send_scale, int check_vsync) {
    if (!sid) return;
    struct wl_surf *cs = surf_get(c, sid);
    if (!cs) return;
    if (send_scale) send_frac_scale(c, cs);
    if (check_vsync && cs->committed_frame_cb) {
        int vwid = cursor_find_vsync_win_id(c);
        if (vwid == win->win_id || vwid == 0) win_request_vsync_locked(win);
    }
}

void cursor_sync_client_surfaces_locked(struct wl_client *c, struct wl_win *win,
                                        int send_scale, int check_vsync) {
    if (!c || !c->in_use || c->dead || !win || !win->in_use) return;
    if (c->cursor_surf_id) {
        cursor_sync_one_surf_locked(c, win, c->cursor_surf_id, send_scale, check_vsync);
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                so->tool->cursor_surf_id && so->tool->cursor_surf_id != c->cursor_surf_id) {
                cursor_sync_one_surf_locked(c, win, so->tool->cursor_surf_id, send_scale, check_vsync);
            }
        }
    }
}

void cursor_commit_surface(int cidx, struct wl_client *c, struct wl_surf *s,
                           int32_t off_x, int32_t off_y, int dst_changed) {
    if (!c || !c->in_use || c->dead || !s) return;
    uint32_t snap_sid = s->id;
    int is_cur = s->is_cursor;
    int is_active_cur = (is_cur && cursor_is_active_surf_locked(c, snap_sid));

    if (is_cur && (off_x != 0 || off_y != 0)) {
        if (c->cursor_mode == WL_CURSOR_CUSTOM && c->cursor_surf_id == snap_sid) {
            c->cursor_hx -= off_x;
            c->cursor_hy -= off_y;
        }
        if (c->srv_objs) {
            for (int i = 0; i < MAX_SRV_OBJS; i++) {
                struct srv_obj *so = &c->srv_objs[i];
                if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                    so->tool->cursor_mode == WL_CURSOR_CUSTOM &&
                    so->tool->cursor_surf_id == snap_sid) {
                    so->tool->cursor_hx -= off_x;
                    so->tool->cursor_hy -= off_y;
                }
            }
        }
    }

    if (s->has_pending_buf) {
        struct shm_buf *pbuf = s->pending_buf;
        uint32_t pbuf_id = s->pending_buf_id;
        s->pending_buf = NULL;
        s->pending_buf_id = 0;
        s->has_pending_buf = 0;

        if (!pbuf) {
            cursor_surf_clear_staging(c, s);
            s->c_bw = 0;
            s->c_bh = 0;
            s->cursor_buf_ver++;
            if (is_active_cur) cursor_on_client_change(c, 1);
        } else if (pbuf->is_dmabuf) {
            struct wl_win *cwin = (g_cursor.enabled && g_cursor.win_id > 0) ? find_win(g_cursor.win_id) : NULL;
            int forced_reticle = (g_cursor.active_src == WL_CURSOR_SRC_TABLET &&
                                  g_cursor.tablet_cursor_mode == WL_TABLET_CURSOR_RETICLE);
            int can_queue_dmabuf = (is_active_cur && !forced_reticle &&
                                    cwin && cwin->in_use && cwin->client_idx == cidx &&
                                    wlgpu_has_sc() && wlgpu_available() &&
                                    pbuf->w > 0 && pbuf->h > 0 &&
                                    pbuf->w <= MAX_CURSOR_DIM && pbuf->h <= MAX_CURSOR_DIM);
            if (can_queue_dmabuf) {
                cursor_surf_clear_staging(c, s);
                s->cursor_dmabuf = pbuf; /* transfers ref */
                s->cursor_dmabuf_id = pbuf_id;
                s->c_bw = pbuf->w;
                s->c_bh = pbuf->h;
                s->cursor_has_buf = 1;
                s->cursor_buf_ver++;
                cursor_on_client_change(c, 1);
            } else {
                if (is_cur) {
                    cursor_surf_clear_staging(c, s);
                    if (pbuf->w > 0 && pbuf->h > 0 &&
                        pbuf->w <= MAX_CURSOR_DIM && pbuf->h <= MAX_CURSOR_DIM) {
                        s->c_bw = pbuf->w;
                        s->c_bh = pbuf->h;
                        s->cursor_has_buf = 1;
                    } else {
                        s->c_bw = 0;
                        s->c_bh = 0;
                        s->cursor_has_buf = 0;
                    }
                    s->cursor_buf_ver++;
                    if (is_active_cur) cursor_on_client_change(c, 1);
                }
                release_buf_if_live(c, pbuf_id, pbuf);
                buf_unref(pbuf);
            }
        } else {
            /* SHM buffer: copy to immutable premultiplied RGBA8888 outside g_lock, then release immediately */
            struct shm_map *map = (pbuf->pool && pbuf->pool->map && pbuf->pool->map->data)
                                  ? pbuf->pool->map : NULL;
            int32_t cx = 0, cy = 0, rw = (int32_t)pbuf->w, rh = (int32_t)pbuf->h;
            if (s->c_sw > 0 && s->c_sh > 0 && s->c_sx < (int32_t)pbuf->w && s->c_sy < (int32_t)pbuf->h) {
                cx = s->c_sx > 0 ? s->c_sx : 0;
                cy = s->c_sy > 0 ? s->c_sy : 0;
                rw = (s->c_sx + s->c_sw < (int32_t)pbuf->w ? s->c_sx + s->c_sw : (int32_t)pbuf->w) - cx;
                rh = (s->c_sy + s->c_sh < (int32_t)pbuf->h ? s->c_sy + s->c_sh : (int32_t)pbuf->h) - cy;
                if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = (int32_t)pbuf->w; rh = (int32_t)pbuf->h; }
            }
            int valid = (map != NULL && pbuf->w > 0 && pbuf->h > 0 &&
                         rw > 0 && rh > 0 && rw <= MAX_CURSOR_DIM && rh <= MAX_CURSOR_DIM &&
                         (uint64_t)pbuf->offset + (uint64_t)pbuf->stride * (uint64_t)pbuf->h <= (uint64_t)map->size);
            struct cursor_pix *pix = valid ? cursor_pix_alloc((uint32_t)rw, (uint32_t)rh) : NULL;
            if (pix) {
                uint32_t offset = pbuf->offset, stride = pbuf->stride, bw = pbuf->w, bh = pbuf->h;
                int opaque = (pbuf->format == 1);
                size_t map_size = map->size;
                shm_map_ref(map);

                pthread_mutex_unlock(&g_lock);
                const uint8_t *sp = map->data + offset + (size_t)cy * stride + (size_t)cx * 4;
                int copied = wl_shm_copy_bgra(pix->rgba, (uint32_t)rw, sp, stride, (uint32_t)rw, (uint32_t)rh, opaque);
                shm_map_unref(map);
                pthread_mutex_lock(&g_lock);

                if (!copied) {
                    cursor_pix_unref(pix);
                    LOGW("SIGBUS reading cursor wl_shm buffer (%ux%u stride=%u offset=%u pool=%zu); disconnecting client",
                         bw, bh, stride, offset, map_size);
                    if (c->in_use && !c->dead) send_error(c, 1, 3, "truncated shm pool");
                    buf_unref(pbuf);
                    return;
                }
                if (!c->in_use || c->dead) {
                    cursor_pix_unref(pix);
                    buf_unref(pbuf);
                    return;
                }
                s = surf_get(c, snap_sid);
                if (!s || (!s->is_cursor && s->has_role)) {
                    cursor_pix_unref(pix);
                    release_buf_if_live(c, pbuf_id, pbuf);
                    buf_unref(pbuf);
                    return;
                }
                cursor_surf_clear_staging(c, s);
                s->cursor_pix = pix;
                s->cursor_has_buf = 1;
                s->c_bw = bw;
                s->c_bh = bh;
                s->cursor_buf_ver++;
                release_buf_if_live(c, pbuf_id, pbuf);
                buf_unref(pbuf);
                is_cur = s->is_cursor;
                is_active_cur = (is_cur && cursor_is_active_surf_locked(c, snap_sid));
                if (is_active_cur) cursor_on_client_change(c, 1);
            } else {
                if (is_cur) {
                    cursor_surf_clear_staging(c, s);
                    s->c_bw = 0;
                    s->c_bh = 0;
                    s->cursor_buf_ver++;
                    if (is_active_cur) cursor_on_client_change(c, 1);
                }
                release_buf_if_live(c, pbuf_id, pbuf);
                buf_unref(pbuf);
            }
        }
    } else if (is_active_cur) {
        if (dst_changed) {
            cursor_on_client_change(c, 1);
        } else if (off_x != 0 || off_y != 0) {
            cursor_on_client_change(c, 0);
        }
    }

    if (!c->in_use || c->dead) return;
    s = surf_get(c, snap_sid);
    if (!s) return;
    if (s->pending_frame_cb) {
        if (s->is_cursor) {
            if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
            s->committed_frame_cb = s->pending_frame_cb;
            s->pending_frame_cb = 0;
            if (cursor_surf_is_bound_locked(c, s->id)) {
                int vwid = cursor_find_vsync_win_id(c);
                if (vwid > 0) win_request_vsync_locked(find_win(vwid));
            }
        } else {
            send_callback_done(c, s->pending_frame_cb, now_ms());
            s->pending_frame_cb = 0;
        }
    }
}

/* Called under g_lock by drain_pending_surface_ops(); unlocks around wlgpu calls and relocks. */
void drain_soft_cursor(void) {
    for (int pass = 0; pass < 4; pass++) {
        if (!g_cursor.enabled) {
            g_cursor.needs_sync = 0;
            g_cursor.needs_move = 0;
            return;
        }
        if (!g_cursor.needs_sync && !g_cursor.needs_move) return;
        g_cursor.needs_sync = 0;
        g_cursor.needs_move = 0;

        int snap_wid = g_cursor.win_id;
        struct wl_win *win = find_win(snap_wid);
        if (!win || !win->in_use) {
            g_cursor.visible = 0;
            return;
        }
        int cidx = win->client_idx;
        struct wl_client *c = &g_clients[cidx];
        int vis = cursor_compute_visible_locked(win, c);
        g_cursor.visible = vis;
        if (!wlgpu_has_sc() || !win->nw) return;

        if (!vis) {
            if (g_cursor.gpu) {
                struct wlgpu_win *gw = g_cursor.gpu;
                wlgpu_win_ref(gw);
                uint32_t snap_gen = wlgpu_win_detach_gen(gw);
                pthread_mutex_unlock(&g_lock);
                wlgpu_cursor_move(gw, snap_gen, NULL, 0, 0, 0, 0, CURSOR_Z, 0);
                wlgpu_win_unref(gw);
                pthread_mutex_lock(&g_lock);
            }
            continue;
        }

        int32_t eff_s120 = win_eff_scale120(c, win);
        uint32_t snap_pos_seq = g_cursor.pos_seq;
        ANativeWindow *nw = win->nw;

        int is_tablet = (g_cursor.active_src == WL_CURSOR_SRC_TABLET);
        struct wl_surf *cs = NULL;
        int32_t custom_hx = 0, custom_hy = 0;
        if (is_tablet) {
            if (g_cursor.tablet_cursor_mode != WL_TABLET_CURSOR_RETICLE) {
                struct wl_tablet_tool *t = cursor_active_tablet_tool_locked(c);
                if (t && t->cursor_mode == WL_CURSOR_CUSTOM && t->cursor_surf_id) {
                    cs = surf_get(c, t->cursor_surf_id);
                    custom_hx = t->cursor_hx;
                    custom_hy = t->cursor_hy;
                }
            }
        } else if (c->cursor_mode == WL_CURSOR_CUSTOM && c->cursor_surf_id) {
            cs = surf_get(c, c->cursor_surf_id);
            custom_hx = c->cursor_hx;
            custom_hy = c->cursor_hy;
        }
        int want_custom = (cs != NULL && cs->cursor_has_buf != 0);

        if (want_custom) {
            int32_t dw = 0, dh = 0, hx_d = 0, hy_d = 0;
            cursor_compute_custom_rect(win, cs, custom_hx, custom_hy, eff_s120, &dw, &dh, &hx_d, &hy_d);
            int32_t dx = round_f32(g_cursor.x) - hx_d;
            int32_t dy = round_f32(g_cursor.y) - hy_d;
            int same_uploaded = (g_cursor.gpu != NULL &&
                                 (g_cursor.uploaded_kind == 2 || g_cursor.uploaded_kind == 3) &&
                                 g_cursor.uploaded_cidx == cidx &&
                                 g_cursor.uploaded_surf_id == cs->id &&
                                 g_cursor.uploaded_ver == cs->cursor_buf_ver);

            if (same_uploaded && cs->cursor_dmabuf == NULL &&
                (g_cursor.attached_nw == nw || g_cursor.uploaded_kind == 3)) {
                struct wlgpu_win *gw = g_cursor.gpu;
                wlgpu_win_ref(gw);
                uint32_t snap_gen = wlgpu_win_detach_gen(gw);
                ANativeWindow_acquire(nw);
                pthread_mutex_unlock(&g_lock);
                wlgpu_cursor_move(gw, snap_gen, nw, dx, dy, dw, dh, CURSOR_Z, 1);
                ANativeWindow_release(nw);
                wlgpu_win_unref(gw);
                pthread_mutex_lock(&g_lock);

                struct wl_win *wn = find_win(snap_wid);
                if (g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
                    wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
                    g_cursor.attached_nw = nw;
                    g_cursor.uploaded_dw = dw;
                    g_cursor.uploaded_dh = dh;
                    g_cursor.uploaded_hx_d = hx_d;
                    g_cursor.uploaded_hy_d = hy_d;
                    if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
                }
                continue;
            }

            if (cs->cursor_pix != NULL) {
                struct wlgpu_win *gw = wlgpu_win_ensure(&g_cursor.gpu);
                if (!gw) return;
                struct cursor_pix *pix = cs->cursor_pix;
                uint32_t snap_sid = cs->id;
                uint32_t snap_ver = cs->cursor_buf_ver;
                cursor_pix_ref(pix);
                wlgpu_win_ref(gw);
                uint32_t snap_gen = wlgpu_win_detach_gen(gw);
                ANativeWindow_acquire(nw);

                pthread_mutex_unlock(&g_lock);
                int rc = wlgpu_present_rgba(gw, snap_gen, nw, dx, dy, dw, dh, CURSOR_Z,
                                            pix->rgba, pix->w, pix->h);
                cursor_pix_unref(pix);
                ANativeWindow_release(nw);
                wlgpu_win_unref(gw);
                pthread_mutex_lock(&g_lock);

                struct wl_win *wn = find_win(snap_wid);
                if (rc == 1 && g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
                    wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
                    g_cursor.attached_nw = nw;
                    g_cursor.uploaded_kind = 2;
                    g_cursor.uploaded_cidx = cidx;
                    g_cursor.uploaded_surf_id = snap_sid;
                    g_cursor.uploaded_ver = snap_ver;
                    g_cursor.uploaded_dw = dw;
                    g_cursor.uploaded_dh = dh;
                    g_cursor.uploaded_hx_d = hx_d;
                    g_cursor.uploaded_hy_d = hy_d;
                    if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
                } else if (rc == WLGPU_PRESENT_ABORTED) {
                    g_cursor.attached_nw = NULL;
                    if (g_cursor.enabled && g_cursor.win_id == snap_wid && wn && wn->in_use && wn->nw) {
                        g_cursor.needs_sync = 1;
                    }
                }
                continue;
            }

            if (cs->cursor_dmabuf != NULL) {
                struct shm_buf *db = cs->cursor_dmabuf;
                uint32_t db_id = cs->cursor_dmabuf_id;
                cs->cursor_dmabuf = NULL;
                cs->cursor_dmabuf_id = 0;
                uint32_t snap_sid = cs->id;
                uint32_t snap_ver = cs->cursor_buf_ver;
                int32_t sx = cs->c_sx, sy = cs->c_sy, sw = cs->c_sw, sh = cs->c_sh;
                struct wlgpu_buf *gbuf = db->gpu;
                struct wlgpu_win *gw = wlgpu_win_ensure(&g_cursor.gpu);
                if (!gw) {
                    if (c->in_use && !c->dead) {
                        release_buf_if_live(c, db_id, db);
                        client_flush(c);
                    }
                    buf_unref(db);
                    return;
                }
                wlgpu_win_ref(gw);
                uint32_t snap_gen = wlgpu_win_detach_gen(gw);
                ANativeWindow_acquire(nw);

                pthread_mutex_unlock(&g_lock);
                int done_fd = -1;
                int rc = wlgpu_present_rect(gw, snap_gen, nw, dx, dy, dw, dh, CURSOR_Z, 0.0f,
                                            sx, sy, sw, sh, gbuf, &done_fd);
                ANativeWindow_release(nw);
                wlgpu_win_unref(gw);
                pthread_mutex_lock(&g_lock);

                int deferred = 0;
                c = &g_clients[cidx];
                if (done_fd >= 0) {
                    deferred = add_pending_rel(done_fd, (c->in_use && !c->dead) ? cidx : -1, db_id, db);
                }
                if (!deferred && c->in_use && !c->dead) {
                    release_buf_if_live(c, db_id, db);
                    client_flush(c);
                }
                buf_unref(db);

                struct wl_win *wn = find_win(snap_wid);
                if (rc == 1 && g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
                    wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
                    g_cursor.attached_nw = nw;
                    g_cursor.uploaded_kind = 3;
                    g_cursor.uploaded_cidx = cidx;
                    g_cursor.uploaded_surf_id = snap_sid;
                    g_cursor.uploaded_ver = snap_ver;
                    g_cursor.uploaded_dw = dw;
                    g_cursor.uploaded_dh = dh;
                    g_cursor.uploaded_hx_d = hx_d;
                    g_cursor.uploaded_hy_d = hy_d;
                    if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
                } else if (rc == WLGPU_PRESENT_ABORTED) {
                    g_cursor.attached_nw = NULL;
                    if (g_cursor.enabled && g_cursor.win_id == snap_wid && wn && wn->in_use && wn->nw) {
                        g_cursor.needs_sync = 1;
                    }
                }
                continue;
            }
            /* Custom surface had a dmabuf committed while disabled and already released: fall back to arrow. */
        }

        /* Built-in procedural default arrow (kind 1) or tablet reticle (kind 4) */
        int want_kind = is_tablet ? 4 : 1;
        int32_t sz = cursor_default_size_px(win, eff_s120);
        int32_t hx_d = is_tablet ? (sz / 2) : cursor_default_hotspot(sz);
        int32_t hy_d = hx_d;
        int32_t dx = round_f32(g_cursor.x) - hx_d;
        int32_t dy = round_f32(g_cursor.y) - hy_d;

        if (g_cursor.gpu && g_cursor.uploaded_kind == want_kind &&
            g_cursor.uploaded_dw == sz && g_cursor.uploaded_dh == sz &&
            g_cursor.attached_nw == nw) {
            struct wlgpu_win *gw = g_cursor.gpu;
            wlgpu_win_ref(gw);
            uint32_t snap_gen = wlgpu_win_detach_gen(gw);
            ANativeWindow_acquire(nw);
            pthread_mutex_unlock(&g_lock);
            wlgpu_cursor_move(gw, snap_gen, nw, dx, dy, sz, sz, CURSOR_Z, 1);
            ANativeWindow_release(nw);
            wlgpu_win_unref(gw);
            pthread_mutex_lock(&g_lock);

            struct wl_win *wn = find_win(snap_wid);
            if (g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
                wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
                g_cursor.uploaded_hx_d = hx_d;
                g_cursor.uploaded_hy_d = hy_d;
                if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
            }
            continue;
        }

        struct cursor_pix **cache_pix = is_tablet ? &g_cursor.reticle_pix : &g_cursor.def_pix;
        int32_t *cache_sz = is_tablet ? &g_cursor.reticle_size_px : &g_cursor.def_size_px;
        if (!*cache_pix || *cache_sz != sz) {
            struct cursor_pix *dp = is_tablet ? cursor_rasterize_tablet_reticle(sz)
                                              : cursor_rasterize_default_arrow(sz);
            if (!dp) return;
            cursor_pix_unref(*cache_pix);
            *cache_pix = dp;
            *cache_sz = sz;
        }
        struct wlgpu_win *gw = wlgpu_win_ensure(&g_cursor.gpu);
        if (!gw) return;
        struct cursor_pix *dp = *cache_pix;
        cursor_pix_ref(dp);
        wlgpu_win_ref(gw);
        uint32_t snap_gen = wlgpu_win_detach_gen(gw);
        ANativeWindow_acquire(nw);

        pthread_mutex_unlock(&g_lock);
        int rc = wlgpu_present_rgba(gw, snap_gen, nw, dx, dy, sz, sz, CURSOR_Z,
                                    dp->rgba, dp->w, dp->h);
        cursor_pix_unref(dp);
        ANativeWindow_release(nw);
        wlgpu_win_unref(gw);
        pthread_mutex_lock(&g_lock);

        struct wl_win *wn = find_win(snap_wid);
        if (rc == 1 && g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
            wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
            g_cursor.attached_nw = nw;
            g_cursor.uploaded_kind = want_kind;
            g_cursor.uploaded_cidx = -1;
            g_cursor.uploaded_surf_id = 0;
            g_cursor.uploaded_ver = 0;
            g_cursor.uploaded_dw = sz;
            g_cursor.uploaded_dh = sz;
            g_cursor.uploaded_hx_d = hx_d;
            g_cursor.uploaded_hy_d = hy_d;
            if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
        } else if (rc == WLGPU_PRESENT_ABORTED) {
            g_cursor.attached_nw = NULL;
            if (g_cursor.enabled && g_cursor.win_id == snap_wid && wn && wn->in_use && wn->nw) {
                g_cursor.needs_sync = 1;
            }
        }
    }
}

void cursor_reset_on_stop(void) {
    defer_destroy_gpu_win(&g_cursor.gpu);
    cursor_pix_unref(g_cursor.def_pix);
    cursor_pix_unref(g_cursor.reticle_pix);
    memset(&g_cursor, 0, sizeof(g_cursor));
    g_cursor.uploaded_cidx = -1;
}

/* --- Frozen JNI contract: soft-cursor & relative pointer dispatch --- */

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(JNIEnv *env, jclass cls,
                                                           jint winId, jboolean enabled) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    if (!enabled) {
        if (g_cursor.win_id != winId) {
            pthread_mutex_unlock(&g_lock);
            return;
        }
        struct wl_win *win = find_win(winId);
        if (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS) {
            cursor_release_queued_dmabuf(&g_clients[win->client_idx]);
        }
        g_cursor.enabled = 0;
        g_cursor.win_id = 0;
        g_cursor.pos_init = 0;
        g_cursor.visible = 0;
        g_cursor.needs_sync = 0;
        g_cursor.needs_move = 0;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
        g_cursor.attached_nw = NULL;
        g_cursor.uploaded_kind = 0;
        g_cursor.uploaded_cidx = -1;
        g_cursor.uploaded_surf_id = 0;
        g_cursor.uploaded_ver = 0;
        defer_destroy_gpu_win(&g_cursor.gpu);
        pthread_mutex_unlock(&g_lock);
        return;
    }

    if (g_cursor.win_id != winId) {
        struct wl_win *old_win = (g_cursor.win_id > 0) ? find_win(g_cursor.win_id) : NULL;
        if (old_win && old_win->in_use && old_win->client_idx >= 0 && old_win->client_idx < MAX_CLIENTS) {
            cursor_release_queued_dmabuf(&g_clients[old_win->client_idx]);
        }
        struct wlgpu_win *old_gw = g_cursor.gpu;
        g_cursor.enabled = 1;
        g_cursor.win_id = winId;
        g_cursor.pos_init = 0;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
        g_cursor.attached_nw = NULL;
        g_cursor.uploaded_kind = 0;
        g_cursor.uploaded_cidx = -1;
        g_cursor.uploaded_surf_id = 0;
        g_cursor.uploaded_ver = 0;
        if (old_gw) {
            wlgpu_win_ref(old_gw);
            wlgpu_win_cancel_wait(old_gw);
            pthread_mutex_unlock(&g_lock);
            wlgpu_win_detach(old_gw);
            wlgpu_win_unref(old_gw);
            pthread_mutex_lock(&g_lock);
            if (!g_cursor.enabled || g_cursor.win_id != winId) {
                pthread_mutex_unlock(&g_lock);
                drain_cbs(env);
                return;
            }
        }
    } else {
        if (g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id) {
            struct wl_win *cur_win = find_win(winId);
            if (cur_win && cur_win->in_use && cur_win->client_idx >= 0 && cur_win->client_idx < MAX_CLIENTS) {
                struct wl_client *cur_c = &g_clients[cur_win->client_idx];
                if (cur_c->in_use) {
                    struct srv_obj *so = srv_obj_get(cur_c, g_cursor.active_tool_id);
                    if (so && so->type == OBJ_TABLET_TOOL && so->tool &&
                        so->tool->cursor_surf_id && so->tool->cursor_surf_id != cur_c->cursor_surf_id) {
                        cursor_release_surf_dmabuf(cur_c, so->tool->cursor_surf_id);
                    }
                }
            }
        }
        g_cursor.enabled = 1;
        g_cursor.win_id = winId;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
    }

    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        cursor_ensure_pos_locked(win);
        if (c->in_use && !c->dead && ptr_active_lock_for_win(c, wi) == NULL) {
            uint32_t target = 0;
            int32_t fx = 0, fy = 0;
            cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
            if (target) {
                uint32_t prev = c->focused_ptr_surf;
                ensure_pointer_enter(c, target, fx, fy);
                c->ptr_fx = fx;
                c->ptr_fy = fy;
                c->ptr_pos_valid = 1;
                if (prev != target) {
                    send_pointer_frame(c);
                    ptr_constraints_maybe_activate_for_surf(c, target);
                }
                flush_or_wake(c);
            }
        }
        if (c->in_use && !c->dead) {
            cursor_sync_client_surfaces_locked(c, win, 1, 0);
            flush_or_wake(c);
        }
        g_cursor.visible = cursor_compute_visible_locked(win, c);
    } else {
        g_cursor.visible = 0;
    }
    g_cursor.needs_sync = 1;
    wake_server();
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(JNIEnv *env, jclass cls, jint mode) {
    (void)env; (void)cls;
    int m = (mode == WL_TABLET_CURSOR_RETICLE) ? WL_TABLET_CURSOR_RETICLE : WL_TABLET_CURSOR_AUTO;
    pthread_mutex_lock(&g_lock);
    if (g_cursor.tablet_cursor_mode != m) {
        g_cursor.tablet_cursor_mode = m;
        if (g_cursor.enabled && g_cursor.win_id > 0 &&
            g_cursor.active_src == WL_CURSOR_SRC_TABLET) {
            struct wl_win *win = find_win(g_cursor.win_id);
            if (win && win->in_use) {
                struct wl_client *c = &g_clients[win->client_idx];
                if (m == WL_TABLET_CURSOR_RETICLE) {
                    struct wl_tablet_tool *t = cursor_active_tablet_tool_locked(c);
                    if (t && t->cursor_surf_id && t->cursor_surf_id != c->cursor_surf_id) {
                        cursor_release_surf_dmabuf(c, t->cursor_surf_id);
                    }
                }
                g_cursor.visible = cursor_compute_visible_locked(win, c);
                g_cursor.needs_sync = 1;
                wake_server();
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(JNIEnv *env, jclass cls,
                                                              jint winId, jint timeMs,
                                                              jfloat dxLog, jfloat dyLog) {
    (void)cls;
    if (!(dxLog == dxLog) || !(dyLog == dyLog)) return;
    if (dxLog == 0.0f && dyLog == 0.0f) return;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win || !win->in_use) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->in_use || c->dead) {
        pthread_mutex_unlock(&g_lock);
        return;
    }

    cursor_ensure_pos_locked(win);
    if (g_cursor.enabled && g_cursor.win_id == winId &&
        g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
        cursor_switch_to_pointer_locked(win, c);
    }

    if (ptr_active_lock_for_win(c, wi) != NULL) {
        if (g_cursor.enabled && g_cursor.win_id == winId) g_cursor.visible = 0;
        int32_t dfx = to_fixed_raw((double)dxLog);
        int32_t dfy = to_fixed_raw((double)dyLog);
        if (dfx != 0 || dfy != 0) {
            uint64_t tus = timeMs ? ((uint64_t)(uint32_t)timeMs * 1000ULL) : now_us();
            send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
            send_pointer_frame(c);
            flush_or_wake(c);
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
        return;
    }

    int32_t raw_dfx = to_fixed_raw((double)dxLog);
    int32_t raw_dfy = to_fixed_raw((double)dyLog);
    int32_t eff_s120 = win_eff_scale120(c, win);
    double dx_virt = (double)dxLog * (double)eff_s120 / 120.0;
    double dy_virt = (double)dyLog * (double)eff_s120 / 120.0;
    double dx_disp = (win->phys_w > 0 && win->disp_w > 0)
                     ? (dx_virt * (double)win->disp_w / (double)win->phys_w) : dx_virt;
    double dy_disp = (win->phys_h > 0 && win->disp_h > 0)
                     ? (dy_virt * (double)win->disp_h / (double)win->phys_h) : dy_virt;

    float bw, bh;
    win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    g_cursor.x = clamp_f32((float)((double)g_cursor.x + dx_disp), 0.0f, max_x);
    g_cursor.y = clamp_f32((float)((double)g_cursor.y + dy_disp), 0.0f, max_y);

    struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
    uint32_t target = 0;
    int32_t fx = 0, fy = 0;
    if (conf) {
        target = conf->surf_id;
        surf_local_fixed(c, win, 0, target, g_cursor.x, g_cursor.y, eff_s120, &fx, &fy);
        ptr_constraint_clamp_pos(c, conf, &fx, &fy);
        cursor_sync_from_surf_fixed(c, target, fx, fy);
    } else {
        win->last_ptr_x = g_cursor.x;
        win->last_ptr_y = g_cursor.y;
        win->has_last_ptr = 1;
        g_cursor.pos_seq++;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
    }

    ensure_pointer_enter(c, target, fx, fy);
    c->ptr_fx = fx;
    c->ptr_fy = fy;
    c->ptr_pos_valid = 1;
    c->ptr_view_valid = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, (uint32_t)timeMs);
        mb_i32(&m, fx);
        mb_i32(&m, fy);
        wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
    }
    if (raw_dfx != 0 || raw_dfy != 0) {
        uint64_t tus = timeMs ? ((uint64_t)(uint32_t)timeMs * 1000ULL) : now_us();
        send_relative_motion(c, tus, raw_dfx, raw_dfy, raw_dfx, raw_dfy);
    }
    send_pointer_frame(c);
    if (!conf) ptr_constraints_maybe_activate_for_surf(c, target);
    flush_or_wake(c);

    struct cursor_fast_move_snap fast_move;
    int do_fast_move = cursor_prepare_fast_move_locked(win, &fast_move);

    pthread_mutex_unlock(&g_lock);
    if (do_fast_move) cursor_exec_fast_move_unlocked(&fast_move);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(JNIEnv *env, jclass cls,
                                                                   jint winId, jint timeMs,
                                                                   jint button, jboolean down) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            cursor_ensure_pos_locked(win);
            if (ptr_active_lock_for_win(c, wi) != NULL) {
                dispatch_pointer_locked(win, 0, down ? 5 : 6, (uint32_t)timeMs, 0.0f, 0.0f, (int)button);
            } else {
                dispatch_pointer_locked(win, 0, down ? 1 : 2, (uint32_t)timeMs,
                                        g_cursor.x, g_cursor.y, (int)button);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

static void cursor_sync_pointer_for_wheel_locked(struct wl_win *win, struct wl_client *c, uint32_t time_ms) {
    int wi = (int)(win - g_wins);
    if (ptr_active_lock_for_win(c, wi) == NULL) {
        uint32_t target = 0;
        int32_t fx = 0, fy = 0;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
        if (target) {
            ensure_pointer_at_locked(c, target, time_ms, fx, fy);
        }
    } else if (!c->focused_ptr_surf) {
        uint32_t target = 0;
        int32_t fx = 0, fy = 0;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
        if (target) {
            ensure_pointer_enter(c, target, fx, fy);
            send_pointer_frame(c);
        }
    }
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(JNIEnv *env, jclass cls,
                                                                 jint winId, jint timeMs,
                                                                 jfloat vAxisLog, jfloat hAxisLog,
                                                                 jint axisFlags) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if ((axisFlags & 3) == 2) {
                if (c->focused_ptr_surf) {
                    dispatch_pointer_locked(win, 0, 3, (uint32_t)timeMs, vAxisLog, hAxisLog, (int)axisFlags);
                }
            } else if (vAxisLog == vAxisLog && hAxisLog == hAxisLog &&
                       vAxisLog > -1e6f && vAxisLog < 1e6f &&
                       hAxisLog > -1e6f && hAxisLog < 1e6f &&
                       ((int32_t)(vAxisLog * 256.0) != 0 || (int32_t)(hAxisLog * 256.0) != 0)) {
                cursor_ensure_pos_locked(win);
                if (g_cursor.enabled && g_cursor.win_id == winId &&
                    g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                    cursor_switch_to_pointer_locked(win, c);
                }
                cursor_sync_pointer_for_wheel_locked(win, c, (uint32_t)timeMs);
                if (c->focused_ptr_surf) {
                    dispatch_pointer_locked(win, 0, 3, (uint32_t)timeMs, vAxisLog, hAxisLog, (int)axisFlags);
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint discreteSteps) {
    (void)cls;
    int32_t steps = (int32_t)discreteSteps;
    if (steps == 0) return;
    if (steps < -4) steps = -4;
    else if (steps > 4) steps = 4;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            cursor_ensure_pos_locked(win);
            if (g_cursor.enabled && g_cursor.win_id == winId &&
                g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                cursor_switch_to_pointer_locked(win, c);
            }
            cursor_sync_pointer_for_wheel_locked(win, c, (uint32_t)timeMs);
            if (c->focused_ptr_surf) {
                uint32_t saved_mods = 0;
                int injected = kb_temp_ctrl_begin_locked(win, c, (uint32_t)timeMs, &saved_mods);
                int32_t vfixed = steps * 15 * 256;
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_POINTER) continue;
                    if (c->objs[i].ver >= 5) {
                        uint32_t src = 0U; /* wl_pointer.axis_source.wheel */
                        wl_send_raw(c, i, 6, &src, 4, -1);
                        struct msg_buf dm = {.n = 0};
                        mb_u32(&dm, 0U);
                        mb_i32(&dm, steps);
                        wl_send_raw(c, i, 8, dm.b, dm.n, -1); /* wl_pointer.axis_discrete */
                    }
                    struct msg_buf am = {.n = 0};
                    mb_u32(&am, (uint32_t)timeMs);
                    mb_u32(&am, 0U);
                    mb_i32(&am, vfixed);
                    wl_send_raw(c, i, 4, am.b, am.n, -1); /* wl_pointer.axis */
                }
                send_pointer_frame(c);
                if (injected) {
                    kb_temp_ctrl_end_locked(c, (uint32_t)timeMs, saved_mods);
                }
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint kind, jint phase,
    jint timeMs, jint fingers, jfloat dxLog, jfloat dyLog,
    jfloat scale, jfloat rotation) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (phase == 0) {
                if (ptr_active_lock_for_win(c, wi) == NULL &&
                    (kind == PTR_GESTURE_SWIPE || kind == PTR_GESTURE_PINCH || kind == PTR_GESTURE_HOLD)) {
                    cursor_ensure_pos_locked(win);
                    if (g_cursor.enabled && g_cursor.win_id == winId &&
                        g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                        cursor_switch_to_pointer_locked(win, c);
                    }
                    uint32_t target = 0;
                    int32_t fx = 0, fy = 0;
                    cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
                    if (target) {
                        ensure_pointer_at_locked(c, target, (uint32_t)timeMs, fx, fy);
                        uint32_t nf = fingers > 0 ? (uint32_t)fingers : 1U;
                        ptr_gesture_begin(c, (uint8_t)kind, target, (uint32_t)timeMs, nf);
                        flush_or_wake(c);
                    }
                }
            } else if (phase == 1) {
                int32_t dfx = to_fixed_raw((double)dxLog);
                int32_t dfy = to_fixed_raw((double)dyLog);
                int32_t fscale = to_fixed_raw((double)scale);
                int32_t frot = to_fixed_raw((double)rotation);
                ptr_gesture_update(c, (uint8_t)kind, (uint32_t)timeMs, dfx, dfy, fscale, frot);
                flush_or_wake(c);
            } else if (phase == 2 || phase == 3) {
                ptr_gesture_end(c, (uint8_t)kind, (uint32_t)timeMs, phase == 3 ? 1 : 0);
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(JNIEnv *env, jclass cls,
                                                              jint winId, jfloatArray outXY) {
    (void)cls;
    jfloat xy[2] = { -1.0f, -1.0f };
    jboolean vis = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    int active = (g_cursor.enabled && g_cursor.win_id == winId && g_cursor.pos_init);
    if (active) {
        xy[0] = g_cursor.x;
        xy[1] = g_cursor.y;
        if (g_cursor.visible) vis = JNI_TRUE;
    }
    pthread_mutex_unlock(&g_lock);
    if (outXY && (*env)->GetArrayLength(env, outXY) >= 2) {
        (*env)->SetFloatArrayRegion(env, outXY, 0, 2, xy);
    }
    return vis;
}
