/*
 * Hardware cursor (wl_pointer.set_cursor / zwp_tablet_tool_v2.set_cursor +
 * API 29+ ASurfaceControl) state machine and off-UI-thread presentation.
 */
#include "wlbridge_priv.h"

struct wl_soft_cursor g_cursor = {
    .uploaded_cidx = -1,
};

void cursor_win_disp_bounds(const struct wl_win *win, float *out_w, float *out_h) {
    int32_t w = (win && win->disp_w > 0) ? win->disp_w : ((win && win->phys_w > 0) ? win->phys_w : g_disp_w);
    int32_t h = (win && win->disp_h > 0) ? win->disp_h : ((win && win->phys_h > 0) ? win->phys_h : g_disp_h);
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    *out_w = (float)w;
    *out_h = (float)h;
}

/* --- Cursor visibility, geometry & lifecycle helpers (caller holds g_lock) --- */

struct wl_tablet_tool *cursor_active_tablet_tool_locked(struct wl_client *c) {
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

int cursor_compute_visible_locked(const struct wl_win *win, struct wl_client *c) {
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

void cursor_ensure_pos_locked(struct wl_win *win) {
    if (!win || !win->in_use) return;
    if (g_cursor.win_id == win->win_id && g_cursor.pos_init) return;
    float bw, bh;
    cursor_win_disp_bounds(win, &bw, &bh);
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

void cursor_release_surf_dmabuf(struct wl_client *c, uint32_t sid) {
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

void cursor_release_queued_dmabuf(struct wl_client *c) {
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

/* Unified set_cursor handler for both wl_pointer.set_cursor and zwp_tablet_tool_v2.set_cursor. */
void cursor_set_surface_locked(struct wl_client *c, uint32_t err_oid,
                               int focused_ok, uint32_t expected_serial,
                               uint32_t serial, uint32_t sid, int32_t hx, int32_t hy,
                               uint32_t *dst_surf_id, int32_t *dst_hx, int32_t *dst_hy,
                               uint8_t *dst_mode) {
    struct wl_surf *s = NULL;
    if (sid != 0) {
        struct wl_obj *surf_o = obj_get(c, sid);
        if (!surf_o || surf_o->type != OBJ_SURFACE || !surf_o->ptr) {
            send_error(c, 1, 0, "invalid cursor surface");
            return;
        }
        s = (struct wl_surf *)surf_o->ptr;
        if (s->has_role && !s->is_cursor) {
            send_error(c, err_oid, 0, "surface already has role");
            return;
        }
    }
    if (!focused_ok || expected_serial == 0 || serial != expected_serial) {
        return;
    }
    if (sid == 0) {
        uint32_t old_csid = *dst_surf_id;
        *dst_surf_id = 0;
        *dst_hx = 0;
        *dst_hy = 0;
        *dst_mode = WL_CURSOR_HIDDEN;
        if (old_csid) cursor_release_surf_dmabuf_if_unused(c, old_csid);
        cursor_on_client_change(c, 1);
        return;
    }
    s->is_cursor = 1;
    s->has_role = 1;
    if (!s->cursor_output_entered) {
        s->cursor_output_entered = 1;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type == OBJ_OUTPUT) {
                wl_send_raw(c, s->id, 0, &i, 4, -1); /* wl_surface.enter */
            }
        }
    }
    int same_surf = (*dst_mode == WL_CURSOR_CUSTOM && *dst_surf_id == sid);
    int hs_changed = (*dst_hx != hx || *dst_hy != hy);
    uint32_t old_csid = (!same_surf) ? *dst_surf_id : 0;
    *dst_surf_id = sid;
    *dst_hx = hx;
    *dst_hy = hy;
    *dst_mode = WL_CURSOR_CUSTOM;
    send_frac_scale(c, s);
    if (old_csid) cursor_release_surf_dmabuf_if_unused(c, old_csid);
    if (same_surf) {
        if (hs_changed) cursor_on_client_change(c, 0);
    } else {
        cursor_on_client_change(c, 1);
    }
    if (s->committed_frame_cb) {
        int vwid = cursor_find_vsync_win_id(c);
        if (vwid > 0) win_request_vsync_locked(find_win(vwid));
    }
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
        cursor_win_disp_bounds(win, &bw, &bh);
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
    cursor_win_disp_bounds(win, &bw, &bh);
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
    cursor_win_disp_bounds(win, &bw, &bh);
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
    cursor_win_disp_bounds(win, &bw, &bh);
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
    if (!win->nw || win->stream_active) return 0;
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
                                    wlgpu_available() &&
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
    if (s->p_pres_n > 0) {
        pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
    }
    if (s->c_pres_n > 0) {
        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
    }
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

/* --- Decomposed drain_soft_cursor() helpers (called under g_lock; unlock around wlgpu) --- */

static void cursor_hide_unlocked(void) {
    if (!g_cursor.gpu) return;
    struct wlgpu_win *gw = g_cursor.gpu;
    wlgpu_win_ref(gw);
    uint32_t snap_gen = wlgpu_win_detach_gen(gw);
    pthread_mutex_unlock(&g_lock);
    wlgpu_cursor_move(gw, snap_gen, NULL, 0, 0, 0, 0, CURSOR_Z, 0);
    wlgpu_win_unref(gw);
    pthread_mutex_lock(&g_lock);
}

static void cursor_move_cached_unlocked(int snap_wid, ANativeWindow *nw, uint32_t snap_pos_seq,
                                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                        int32_t hx_d, int32_t hy_d, int update_size) {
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
        if (update_size) {
            g_cursor.attached_nw = nw;
            g_cursor.uploaded_dw = dw;
            g_cursor.uploaded_dh = dh;
        }
        g_cursor.uploaded_hx_d = hx_d;
        g_cursor.uploaded_hy_d = hy_d;
        if (g_cursor.pos_seq != snap_pos_seq) g_cursor.needs_move = 1;
    }
}

static void cursor_apply_upload_result_locked(int rc, struct wlgpu_win *gw, uint32_t snap_gen,
                                              int snap_wid, ANativeWindow *nw, uint32_t snap_pos_seq,
                                              int uploaded_kind, int cidx, uint32_t snap_sid, uint32_t snap_ver,
                                              int32_t dw, int32_t dh, int32_t hx_d, int32_t hy_d) {
    struct wl_win *wn = find_win(snap_wid);
    if (rc == 1 && g_cursor.enabled && g_cursor.win_id == snap_wid && g_cursor.gpu == gw &&
        wn && wn->in_use && wn->nw == nw && wlgpu_win_detach_gen(gw) == snap_gen) {
        g_cursor.attached_nw = nw;
        g_cursor.uploaded_kind = uploaded_kind;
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
}

static int cursor_upload_rgba_unlocked(int snap_wid, ANativeWindow *nw, uint32_t snap_pos_seq,
                                       struct cursor_pix *pix, int uploaded_kind,
                                       int cidx, uint32_t snap_sid, uint32_t snap_ver,
                                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                       int32_t hx_d, int32_t hy_d) {
    struct wlgpu_win *gw = wlgpu_win_ensure(&g_cursor.gpu);
    if (!gw) return 0;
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

    cursor_apply_upload_result_locked(rc, gw, snap_gen, snap_wid, nw, snap_pos_seq,
                                      uploaded_kind, cidx, snap_sid, snap_ver,
                                      dw, dh, hx_d, hy_d);
    return 1;
}

static int cursor_upload_dmabuf_unlocked(int snap_wid, int cidx, struct wl_client *c, struct wl_surf *cs,
                                         ANativeWindow *nw, uint32_t snap_pos_seq,
                                         int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                         int32_t hx_d, int32_t hy_d) {
    struct shm_buf *db = cs->cursor_dmabuf;
    uint32_t db_id = cs->cursor_dmabuf_id;
    cs->cursor_dmabuf = NULL;
    cs->cursor_dmabuf_id = 0;
    uint32_t snap_sid = cs->id;
    uint32_t snap_ver = cs->cursor_buf_ver;

    struct dmabuf_present_req req = {
        .c = c, .cidx = cidx, .layer = &g_cursor.gpu, .nw = nw,
        .buf = db, .buf_id = db_id,
        .dx = dx, .dy = dy, .dw = dw, .dh = dh,
        .z_order = CURSOR_Z, .hz = 0.0f,
        .sx = cs->c_sx, .sy = cs->c_sy, .sw = cs->c_sw, .sh = cs->c_sh,
        .nonblock = 0, .flush_on_release = 1,
        .live_win_idx = -1, .live_popup_idx = -1,
    };
    int rc = present_dmabuf_unlocked(&req);
    buf_unref(db);
    if (!req.out_gw) return 0;

    cursor_apply_upload_result_locked(rc, req.out_gw, req.out_snap_gen, snap_wid, nw, snap_pos_seq,
                                      3, cidx, snap_sid, snap_ver, dw, dh, hx_d, hy_d);
    return 1;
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
        if (!win->nw || win->stream_active) return;

        if (!vis) {
            cursor_hide_unlocked();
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
                cursor_move_cached_unlocked(snap_wid, nw, snap_pos_seq, dx, dy, dw, dh, hx_d, hy_d, 1);
                continue;
            }
            if (cs->cursor_pix != NULL) {
                if (!cursor_upload_rgba_unlocked(snap_wid, nw, snap_pos_seq, cs->cursor_pix,
                                                 2, cidx, cs->id, cs->cursor_buf_ver,
                                                 dx, dy, dw, dh, hx_d, hy_d)) {
                    return;
                }
                continue;
            }
            if (cs->cursor_dmabuf != NULL) {
                if (!cursor_upload_dmabuf_unlocked(snap_wid, cidx, c, cs, nw, snap_pos_seq,
                                                   dx, dy, dw, dh, hx_d, hy_d)) {
                    return;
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
            cursor_move_cached_unlocked(snap_wid, nw, snap_pos_seq, dx, dy, sz, sz, hx_d, hy_d, 0);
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
        if (!cursor_upload_rgba_unlocked(snap_wid, nw, snap_pos_seq, *cache_pix,
                                         want_kind, -1, 0, 0, dx, dy, sz, sz, hx_d, hy_d)) {
            return;
        }
    }
}

/* --- Desktop zero-wakeup hardware cursor (dual-sibling SurfaceControl or soft fallback) --- */

struct wl_desk_cursor_state {
    struct wlgpu_win *gpu;
    ANativeWindow *attached_nw;
    int uploaded_kind; /* 0=none, 1=procedural, 2=client_pix */
    int uploaded_shape;
    int uploaded_cidx;
    uint32_t uploaded_surf_id;
    uint32_t uploaded_ver;
    int32_t uploaded_dw, uploaded_dh;
    int32_t uploaded_hx, uploaded_hy;
    int soft_active;
    struct cursor_pix *shape_pix[7];
    int32_t shape_sz[7];
};

static struct wl_desk_cursor_state g_desk_cursor = {
    .uploaded_cidx = -1,
};

static void desk_set_px(uint32_t *rgba, int32_t sz, int32_t x, int32_t y, uint32_t col) {
    if (x >= 0 && x < sz && y >= 0 && y < sz) rgba[(size_t)y * (size_t)sz + (size_t)x] = col;
}

static struct cursor_pix *cursor_rasterize_desktop_shape(int shape, int32_t sz) {
    if (shape <= WL_DESK_CURSOR_ARROW || shape > WL_DESK_CURSOR_GRAB) {
        return cursor_rasterize_default_arrow(sz);
    }
    if (sz < 16) sz = 16;
    if (sz > MAX_CURSOR_DIM) sz = MAX_CURSOR_DIM;
    struct cursor_pix *pix = cursor_pix_alloc((uint32_t)sz, (uint32_t)sz);
    if (!pix) return NULL;
    const uint32_t W = 0xFFFFFFFFU;
    const uint32_t K = 0xFF111111U;
    int32_t mid = sz / 2;
    int32_t arm = sz / 3;
    int32_t head = sz / 6;
    if (head < 3) head = 3;

    if (shape == WL_DESK_CURSOR_RESIZE_EW || shape == WL_DESK_CURSOR_RESIZE_NS) {
        int horiz = (shape == WL_DESK_CURSOR_RESIZE_EW);
        for (int32_t i = -arm; i <= arm; i++) {
            for (int32_t t = -2; t <= 2; t++) {
                uint32_t col = (t == -2 || t == 2) ? K : W;
                int32_t x = horiz ? (mid + i) : (mid + t);
                int32_t y = horiz ? (mid + t) : (mid + i);
                desk_set_px(pix->rgba, sz, x, y, col);
            }
        }
        for (int s = -1; s <= 1; s += 2) {
            for (int32_t d = 0; d <= head; d++) {
                int32_t span = head - d;
                for (int32_t t = -span - 1; t <= span + 1; t++) {
                    uint32_t col = (t == -span - 1 || t == span + 1 || d == head) ? K : W;
                    int32_t p = mid + s * (arm - head + d);
                    int32_t x = horiz ? p : (mid + t);
                    int32_t y = horiz ? (mid + t) : p;
                    desk_set_px(pix->rgba, sz, x, y, col);
                }
            }
        }
    } else if (shape == WL_DESK_CURSOR_RESIZE_NWSE || shape == WL_DESK_CURSOR_RESIZE_NESW) {
        int flip = (shape == WL_DESK_CURSOR_RESIZE_NESW) ? -1 : 1;
        for (int32_t i = -arm; i <= arm; i++) {
            for (int32_t dx = -1; dx <= 1; dx++) {
                for (int32_t dy = -1; dy <= 1; dy++) {
                    int32_t x = mid + i + dx;
                    int32_t y = mid + flip * i + dy;
                    uint32_t col = (dx == 0 && dy == 0) ? W : K;
                    if (pix->rgba[(size_t)(y >= 0 && y < sz ? y : 0) * (size_t)sz +
                                  (size_t)(x >= 0 && x < sz ? x : 0)] != W) {
                        desk_set_px(pix->rgba, sz, x, y, col);
                    }
                }
            }
        }
        for (int s = -1; s <= 1; s += 2) {
            int32_t tip_x = mid + s * arm;
            int32_t tip_y = mid + flip * s * arm;
            for (int32_t d = 0; d <= head; d++) {
                desk_set_px(pix->rgba, sz, tip_x - s * d, tip_y, W);
                desk_set_px(pix->rgba, sz, tip_x, tip_y - flip * s * d, W);
                desk_set_px(pix->rgba, sz, tip_x - s * d, tip_y + flip * s, K);
                desk_set_px(pix->rgba, sz, tip_x + s, tip_y - flip * s * d, K);
            }
        }
    } else { /* WL_DESK_CURSOR_GRAB: compact open hand / grab disc */
        int32_t r = sz / 4;
        if (r < 4) r = 4;
        for (int32_t dy = -r - 1; dy <= r + 1; dy++) {
            for (int32_t dx = -r - 1; dx <= r + 1; dx++) {
                int32_t d2 = dx * dx + dy * dy;
                if (d2 <= r * r) desk_set_px(pix->rgba, sz, mid + dx, mid + dy, W);
                else if (d2 <= (r + 1) * (r + 1)) desk_set_px(pix->rgba, sz, mid + dx, mid + dy, K);
            }
        }
    }
    return pix;
}

static void cursor_desktop_reset_locked(void) {
    defer_destroy_gpu_win(&g_desk_cursor.gpu);
    for (int i = 0; i < 7; i++) {
        cursor_pix_unref(g_desk_cursor.shape_pix[i]);
    }
    memset(&g_desk_cursor, 0, sizeof(g_desk_cursor));
    g_desk_cursor.uploaded_cidx = -1;
}

void cursor_desktop_detach(void) {
    struct wlgpu_win *gw = NULL;
    struct cursor_pix *old_pix[7];
    int was_soft = 0;
    pthread_mutex_lock(&g_lock);
    gw = g_desk_cursor.gpu;
    g_desk_cursor.gpu = NULL;
    was_soft = g_desk_cursor.soft_active;
    for (int i = 0; i < 7; i++) {
        old_pix[i] = g_desk_cursor.shape_pix[i];
        g_desk_cursor.shape_pix[i] = NULL;
        g_desk_cursor.shape_sz[i] = 0;
    }
    g_desk_cursor.attached_nw = NULL;
    g_desk_cursor.uploaded_kind = 0;
    g_desk_cursor.uploaded_shape = 0;
    g_desk_cursor.uploaded_cidx = -1;
    g_desk_cursor.uploaded_surf_id = 0;
    g_desk_cursor.uploaded_ver = 0;
    g_desk_cursor.uploaded_dw = 0;
    g_desk_cursor.uploaded_dh = 0;
    g_desk_cursor.soft_active = 0;
    pthread_mutex_unlock(&g_lock);

    if (gw) wlgpu_win_destroy(&gw);
    for (int i = 0; i < 7; i++) cursor_pix_unref(old_pix[i]);
    if (was_soft) {
        wlgpu_desktop_set_soft_cursor(0.0f, 0.0f, 0, 0, NULL, 0, 0, 0);
    }
}

void cursor_desktop_update(ANativeWindow *cursor_parent_nw, int target_win_id,
                           float canvas_x, float canvas_y, int cursor_shape, int visible,
                           int32_t canvas_w, int32_t canvas_h) {
    if (canvas_w > 0) canvas_x = clamp_f32(canvas_x, 0.0f, (float)(canvas_w > 1 ? canvas_w - 1 : 0));
    if (canvas_h > 0) canvas_y = clamp_f32(canvas_y, 0.0f, (float)(canvas_h > 1 ? canvas_h - 1 : 0));

    int eff_vis = visible ? 1 : 0;
    int eff_shape = cursor_shape;
    if (eff_shape < WL_DESK_CURSOR_CLIENT || eff_shape > WL_DESK_CURSOR_GRAB) {
        eff_shape = WL_DESK_CURSOR_ARROW;
    }

    struct cursor_pix *pix = NULL;
    int want_kind = 1; /* 1=procedural, 2=client_pix */
    int cidx = -1;
    uint32_t surf_id = 0, surf_ver = 0;
    int32_t dw = 0, dh = 0, hx = 0, hy = 0;

    pthread_mutex_lock(&g_lock);
    int32_t s120 = g_disp_scale120 > 0 ? g_disp_scale120 : 120;
    if (eff_vis && eff_shape == WL_DESK_CURSOR_CLIENT && target_win_id > 0) {
        struct wl_win *win = find_win(target_win_id);
        if (win && win->in_use) {
            int wi = (int)(win - g_wins);
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead) {
                s120 = win_eff_scale120(c, win);
                if (win->ptr_locked || ptr_active_lock_for_win(c, wi) != NULL ||
                    c->cursor_mode == WL_CURSOR_HIDDEN) {
                    eff_vis = 0;
                } else if (c->cursor_mode == WL_CURSOR_CUSTOM && c->cursor_surf_id) {
                    struct wl_surf *cs = surf_get(c, c->cursor_surf_id);
                    if (cs && !cs->cursor_has_buf) {
                        eff_vis = 0;
                    } else if (cs && cs->cursor_pix) {
                        want_kind = 2;
                        cidx = win->client_idx;
                        surf_id = cs->id;
                        surf_ver = cs->cursor_buf_ver;
                        pix = cs->cursor_pix;
                        cursor_pix_ref(pix);
                        cursor_compute_custom_rect(win, cs, c->cursor_hx, c->cursor_hy,
                                                   s120, &dw, &dh, &hx, &hy);
                    }
                }
            }
        }
    }

    if (eff_vis && want_kind == 1) {
        int shape_idx = (eff_shape == WL_DESK_CURSOR_CLIENT) ? WL_DESK_CURSOR_ARROW : eff_shape;
        int32_t sz = cursor_default_size_px(NULL, s120);
        if (!g_desk_cursor.shape_pix[shape_idx] || g_desk_cursor.shape_sz[shape_idx] != sz) {
            struct cursor_pix *np = cursor_rasterize_desktop_shape(shape_idx, sz);
            if (np) {
                cursor_pix_unref(g_desk_cursor.shape_pix[shape_idx]);
                g_desk_cursor.shape_pix[shape_idx] = np;
                g_desk_cursor.shape_sz[shape_idx] = sz;
            }
        }
        pix = g_desk_cursor.shape_pix[shape_idx];
        if (pix) cursor_pix_ref(pix);
        dw = sz;
        dh = sz;
        if (shape_idx == WL_DESK_CURSOR_ARROW) {
            hx = cursor_default_hotspot(sz);
            hy = hx;
        } else {
            hx = sz / 2;
            hy = sz / 2;
        }
        eff_shape = shape_idx;
    }

    if (cursor_parent_nw) {
        int clear_soft = g_desk_cursor.soft_active;
        g_desk_cursor.soft_active = 0;

        if (!eff_vis) {
            struct wlgpu_win *gw = g_desk_cursor.gpu;
            uint32_t snap_gen = 0;
            if (gw) {
                wlgpu_win_ref(gw);
                snap_gen = wlgpu_win_detach_gen(gw);
            }
            pthread_mutex_unlock(&g_lock);
            if (gw) {
                wlgpu_cursor_move(gw, snap_gen, NULL, 0, 0, 0, 0, CURSOR_Z, 0);
                wlgpu_win_unref(gw);
            }
            if (clear_soft) wlgpu_desktop_set_soft_cursor(0.0f, 0.0f, 0, 0, NULL, 0, 0, 0);
            cursor_pix_unref(pix);
            return;
        }

        struct wlgpu_win *gw = wlgpu_win_ensure(&g_desk_cursor.gpu);
        if (!gw || !pix) {
            pthread_mutex_unlock(&g_lock);
            cursor_pix_unref(pix);
            return;
        }
        wlgpu_win_ref(gw);
        uint32_t snap_gen = wlgpu_win_detach_gen(gw);
        int32_t dx = round_f32(canvas_x) - hx;
        int32_t dy = round_f32(canvas_y) - hy;
        int same_uploaded = (g_desk_cursor.attached_nw == cursor_parent_nw &&
                             g_desk_cursor.uploaded_kind == want_kind &&
                             g_desk_cursor.uploaded_dw == dw &&
                             g_desk_cursor.uploaded_dh == dh &&
                             ((want_kind == 1 && g_desk_cursor.uploaded_shape == eff_shape) ||
                              (want_kind == 2 && g_desk_cursor.uploaded_cidx == cidx &&
                               g_desk_cursor.uploaded_surf_id == surf_id &&
                               g_desk_cursor.uploaded_ver == surf_ver)));
        pthread_mutex_unlock(&g_lock);

        if (clear_soft) wlgpu_desktop_set_soft_cursor(0.0f, 0.0f, 0, 0, NULL, 0, 0, 0);

        if (same_uploaded) {
            wlgpu_cursor_move(gw, snap_gen, cursor_parent_nw, dx, dy, dw, dh, CURSOR_Z, 1);
        } else {
            int rc = wlgpu_present_rgba(gw, snap_gen, cursor_parent_nw, dx, dy, dw, dh, CURSOR_Z,
                                        pix->rgba, pix->w, pix->h);
            if (rc == 1) {
                pthread_mutex_lock(&g_lock);
                if (g_desk_cursor.gpu == gw && wlgpu_win_detach_gen(gw) == snap_gen) {
                    g_desk_cursor.attached_nw = cursor_parent_nw;
                    g_desk_cursor.uploaded_kind = want_kind;
                    g_desk_cursor.uploaded_shape = eff_shape;
                    g_desk_cursor.uploaded_cidx = cidx;
                    g_desk_cursor.uploaded_surf_id = surf_id;
                    g_desk_cursor.uploaded_ver = surf_ver;
                    g_desk_cursor.uploaded_dw = dw;
                    g_desk_cursor.uploaded_dh = dh;
                    g_desk_cursor.uploaded_hx = hx;
                    g_desk_cursor.uploaded_hy = hy;
                }
                pthread_mutex_unlock(&g_lock);
            }
        }
        wlgpu_win_unref(gw);
        cursor_pix_unref(pix);
        return;
    }

    /* Fallback without cursorParentSurface: update soft-cursor state without waking wl-comp. */
    g_desk_cursor.soft_active = eff_vis;
    pthread_mutex_unlock(&g_lock);

    if (eff_vis && pix) {
        wlgpu_desktop_set_soft_cursor(canvas_x, canvas_y, hx, hy,
                                      pix->rgba, pix->w, pix->h, 1);
    } else {
        wlgpu_desktop_set_soft_cursor(canvas_x, canvas_y, 0, 0, NULL, 0, 0, 0);
    }
    cursor_pix_unref(pix);
}

void cursor_reset_on_stop(void) {
    cursor_desktop_reset_locked();
    defer_destroy_gpu_win(&g_cursor.gpu);
    cursor_pix_unref(g_cursor.def_pix);
    cursor_pix_unref(g_cursor.reticle_pix);
    memset(&g_cursor, 0, sizeof(g_cursor));
    g_cursor.uploaded_cidx = -1;
}
