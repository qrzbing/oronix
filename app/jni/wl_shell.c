#include "wlbridge_priv.h"

/* --- Window & popup lookup helpers --- */

struct wl_win *find_win(int win_id) {
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].win_id == win_id) return &g_wins[i];
    }
    return NULL;
}

struct wl_popup *find_popup(int popup_id) {
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].popup_id == popup_id) return &g_popups[i];
    }
    return NULL;
}

int find_win_idx_for_surf(struct wl_client *c, uint32_t sid) {
    for (int d = 0; d < MAX_SUB_DEPTH && sid; d++) {
        struct wl_surf *s = surf_get(c, sid);
        if (!s) return -1;
        if (s->win_idx >= 0) return s->win_idx;
        if (s->popup_idx >= 0) return g_popups[s->popup_idx].win_idx;
        sid = s->sub ? s->sub->parent_id : 0;
    }
    return -1;
}

int win_effective_modal(const struct wl_client *c, const struct wl_win *w) {
    if (!w || !w->in_use) return WL_MODAL_LEGACY_UNKNOWN;
    if (w->dialog_modal) return WL_MODAL_EXPLICIT_TRUE;
    if (!c && w->client_idx >= 0 && w->client_idx < MAX_CLIENTS && g_clients[w->client_idx].in_use) {
        c = &g_clients[w->client_idx];
    }
    if (w->dialog_id != 0 || (c && c->has_xdg_dialog_mgr)) return WL_MODAL_EXPLICIT_FALSE;
    return WL_MODAL_LEGACY_UNKNOWN;
}

int32_t win_eff_scale120(struct wl_client *c, const struct wl_win *w) {
    int32_t raw = (w && w->in_use && w->scale120 > 0) ? w->scale120 : g_disp_scale120;
    if (raw <= 0) raw = 120;
    if (!c && w && w->in_use && w->client_idx >= 0 && w->client_idx < MAX_CLIENTS &&
        g_clients[w->client_idx].in_use) {
        c = &g_clients[w->client_idx];
    }
    struct wl_surf *s = (c && w && w->in_use) ? surf_get(c, w->surf_id) : NULL;
    if (s && s->frac_scale_id != 0) return raw;
    return ceil_int_scale(raw) * 120;
}

static int32_t scale_v2d(int32_t v, int32_t disp, int32_t phys) {
    if (phys <= 0 || disp <= 0 || disp == phys) return v;
    int64_t p = (int64_t)v * disp;
    return (int32_t)(p >= 0 ? (p + phys / 2) / phys : (p - phys / 2) / phys);
}

int32_t win_v2d_x(const struct wl_win *w, int32_t v) {
    return w ? scale_v2d(v, w->disp_w, w->phys_w) : v;
}

int32_t win_v2d_y(const struct wl_win *w, int32_t v) {
    return w ? scale_v2d(v, w->disp_h, w->phys_h) : v;
}

void win_rect_v2d(const struct wl_win *w, int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    if (!w) return;
    if (w->phys_w > 0 && w->disp_w > 0 && w->disp_w != w->phys_w) {
        int32_t nx = win_v2d_x(w, *dx);
        int32_t x1 = win_v2d_x(w, *dx + *dw);
        *dx = nx;
        *dw = (x1 - nx > 1) ? (x1 - nx) : 1;
    }
    if (w->phys_h > 0 && w->disp_h > 0 && w->disp_h != w->phys_h) {
        int32_t ny = win_v2d_y(w, *dy);
        int32_t y1 = win_v2d_y(w, *dy + *dh);
        *dy = ny;
        *dh = (y1 - ny > 1) ? (y1 - ny) : 1;
    }
}

float win_d2v_x(const struct wl_win *w, float d) {
    if (!w || w->phys_w <= 0 || w->disp_w <= 0 || w->disp_w == w->phys_w) return d;
    return (float)((double)d * (double)w->phys_w / (double)w->disp_w);
}

float win_d2v_y(const struct wl_win *w, float d) {
    if (!w || w->phys_h <= 0 || w->disp_h <= 0 || w->disp_h == w->phys_h) return d;
    return (float)((double)d * (double)w->phys_h / (double)w->disp_h);
}

int win_root_disp_rect(struct wl_client *c, const struct wl_win *w, const struct wl_surf *s,
                       int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    if (s && w && root_phys_rect(s, win_eff_scale120(c, w), w->phys_w, w->phys_h, dx, dy, dw, dh)) {
        win_rect_v2d(w, dx, dy, dw, dh);
        return 1;
    }
    *dx = 0;
    *dy = 0;
    *dw = w ? (w->disp_w > 0 ? w->disp_w : w->phys_w) : 0;
    *dh = w ? (w->disp_h > 0 ? w->disp_h : w->phys_h) : 0;
    return 0;
}

int32_t client_agreed_output_scale(struct wl_client *c) {
    if (!c || !c->in_use) return ceil_int_scale(g_disp_scale120);
    int cidx = (int)(c - g_clients);
    if (cidx < 0 || cidx >= MAX_CLIENTS) return ceil_int_scale(g_disp_scale120);
    int32_t agreed = 0;
    int count = 0;
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || w->client_idx != cidx) continue;
        if (!w->nw && w->scale120 <= 0) continue;
        int32_t sc = ceil_int_scale(w->scale120 > 0 ? w->scale120 : g_disp_scale120);
        if (count == 0) agreed = sc;
        else if (sc != agreed) return 0;
        count++;
    }
    return count > 0 ? agreed : ceil_int_scale(g_disp_scale120);
}

void sync_client_output_scale(struct wl_client *c) {
    if (!c || !c->in_use || c->dead) return;
    int32_t want = client_agreed_output_scale(c);
    if (want <= 0 || want == c->last_output_scale) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_OUTPUT && c->objs[i].ver >= 2) {
            struct msg_buf sm = {.n = 0};
            mb_i32(&sm, want);
            wl_send_raw(c, i, 3, sm.b, sm.n, -1); /* wl_output.scale */
            wl_send_raw(c, i, 2, NULL, 0, -1);    /* wl_output.done */
        }
    }
    c->last_output_scale = want;
}

int find_surf_host(struct wl_client *c, struct wl_surf *s, struct surf_host *h) {
    memset(h, 0, sizeof(*h));
    int32_t ox = 0, oy = 0;
    struct wl_surf *cur = s;
    for (int d = 0; d < MAX_SUB_DEPTH && cur; d++) {
        if (cur->win_idx >= 0) {
            struct wl_win *w = &g_wins[cur->win_idx];
            if (!w->in_use) return 0;
            h->root = cur; h->win = w; h->nw = w->nw;
            h->raw_s120 = w->scale120 > 0 ? w->scale120 : g_disp_scale120;
            h->s120 = win_eff_scale120(c, w);
            h->win_id = w->win_id; h->ox = ox - cur->c_gx; h->oy = oy - cur->c_gy;
            h->base_z = wlgpu_has_sc() ? DMABUF_BASE_Z : 0; h->mapped = w->mapped;
            return 1;
        }
        if (cur->popup_idx >= 0) {
            struct wl_popup *p = &g_popups[cur->popup_idx];
            if (!p->in_use) return 0;
            struct wl_win *w = (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use)
                               ? &g_wins[p->win_idx] : NULL;
            int parent_sc = popup_uses_parent_sc();
            h->root = cur; h->win = w; h->nw = popup_host_nw(p);
            h->raw_s120 = (w && w->scale120 > 0) ? w->scale120 : g_disp_scale120;
            h->s120 = win_eff_scale120(c, w);
            h->win_id = w ? w->win_id : 0; h->ox = ox - cur->c_gx; h->oy = oy - cur->c_gy;
            h->disp_ox = parent_sc ? p->phys_x : 0;
            h->disp_oy = parent_sc ? p->phys_y : 0;
            h->base_z = parent_sc ? (p->z_base > 0 ? p->z_base : POPUP_BASE_Z)
                                  : (wlgpu_has_sc() ? DMABUF_BASE_Z : 0);
            h->mapped = p->mapped && !p->done_sent;
            return 1;
        }
        if (!cur->sub || !cur->sub->parent_id) return 0;
        ox += cur->sub->c_x;
        oy += cur->sub->c_y;
        cur = surf_get(c, cur->sub->parent_id);
    }
    return 0;
}

int surf_log_size(const struct wl_surf *s, int32_t *lw, int32_t *lh) {
    if (!s) return 0;
    if (s->c_dw > 0 && s->c_dh > 0) { *lw = s->c_dw; *lh = s->c_dh; return 1; }
    int32_t sc = s->scale > 0 ? s->scale : 1;
    if (s->c_sw > 0 && s->c_sh > 0) {
        *lw = s->c_sw / sc > 0 ? s->c_sw / sc : 1;
        *lh = s->c_sh / sc > 0 ? s->c_sh / sc : 1;
        return 1;
    }
    if (s->c_bw > 0 && s->c_bh > 0) {
        *lw = (int32_t)s->c_bw / sc > 0 ? (int32_t)s->c_bw / sc : 1;
        *lh = (int32_t)s->c_bh / sc > 0 ? (int32_t)s->c_bh / sc : 1;
        return 1;
    }
    return 0;
}

/* Place xdg_surface window-geometry origin at (0,0) of the host SurfaceView without squishing. */
int root_phys_rect(const struct wl_surf *s, int32_t s120,
                   int32_t host_w, int32_t host_h,
                   int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    int32_t lw = 0, lh = 0;
    if (!surf_log_size(s, &lw, &lh)) return 0;
    if (s120 <= 0) s120 = 120;
    int32_t x = -log_to_phys(s->c_gx, s120);
    int32_t y = -log_to_phys(s->c_gy, s120);
    int32_t w = log_to_phys(lw, s120); if (w < 1) w = 1;
    int32_t h = log_to_phys(lh, s120); if (h < 1) h = 1;
    int32_t snap = (s120 % 120 == 0) ? (s120 / 240) : ((s120 / 2 + 60) / 120);
    if (snap < 1) snap = 1;
    if (x == 0 && host_w > 0 && w >= host_w - snap && w <= host_w + snap) w = host_w;
    if (y == 0 && host_h > 0 && h >= host_h - snap && h <= host_h + snap) h = host_h;
    *dx = x; *dy = y; *dw = w; *dh = h;
    return 1;
}

void send_frac_scale(struct wl_client *c, struct wl_surf *s) {
    if (!c || !s) return;
    struct surf_host h;
    int32_t raw_s120 = 0;
    if (find_surf_host(c, s, &h)) {
        raw_s120 = h.raw_s120;
    } else if (s->is_cursor) {
        int cidx = (int)(c - g_clients);
        if (c->srv_objs) {
            for (int i = 0; i < MAX_SRV_OBJS; i++) {
                struct srv_obj *so = &c->srv_objs[i];
                if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                    so->tool->focused_surf && so->tool->cursor_surf_id == s->id) {
                    int wi = find_win_idx_for_surf(c, so->tool->focused_surf);
                    if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].scale120 > 0) {
                        raw_s120 = g_wins[wi].scale120;
                        break;
                    }
                }
            }
        }
        if (raw_s120 <= 0 && c->focused_ptr_surf) {
            int wi = find_win_idx_for_surf(c, c->focused_ptr_surf);
            if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].scale120 > 0) raw_s120 = g_wins[wi].scale120;
        }
        if (raw_s120 <= 0 && c->srv_objs) {
            for (int i = 0; i < MAX_SRV_OBJS; i++) {
                struct srv_obj *so = &c->srv_objs[i];
                if (so->id && so->type == OBJ_TABLET_TOOL && so->tool && so->tool->focused_surf) {
                    int wi = find_win_idx_for_surf(c, so->tool->focused_surf);
                    if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].scale120 > 0) {
                        raw_s120 = g_wins[wi].scale120;
                        break;
                    }
                }
            }
        }
        if (raw_s120 <= 0 && g_cursor.enabled && g_cursor.win_id > 0) {
            struct wl_win *cw = find_win(g_cursor.win_id);
            if (cw && cw->in_use && cw->client_idx == cidx && cw->scale120 > 0) raw_s120 = cw->scale120;
        }
        if (raw_s120 <= 0 && cidx >= 0 && cidx < MAX_CLIENTS) {
            for (int i = 0; i < MAX_WINS; i++) {
                if (g_wins[i].in_use && g_wins[i].client_idx == cidx && g_wins[i].focused && g_wins[i].scale120 > 0) {
                    raw_s120 = g_wins[i].scale120;
                    break;
                }
            }
        }
    }
    if (raw_s120 <= 0) raw_s120 = g_disp_scale120 > 0 ? g_disp_scale120 : 120;
    if (s->frac_scale_id && s->last_frac_scale != raw_s120) {
        s->last_frac_scale = raw_s120;
        uint32_t u = (uint32_t)raw_s120;
        wl_send_raw(c, s->frac_scale_id, 0, &u, 4, -1); /* preferred_scale */
    }
    struct wl_obj *so = obj_get(c, s->id);
    if (so && so->type == OBJ_SURFACE && so->ver >= 6) {
        int32_t pref = ceil_int_scale(raw_s120);
        if (s->last_pref_scale != pref) {
            s->last_pref_scale = pref;
            wl_send_raw(c, s->id, 2, &pref, 4, -1); /* wl_surface.preferred_buffer_scale */
        }
        if (!s->pref_transform_sent) {
            s->pref_transform_sent = 1;
            uint32_t tr = 0; /* WL_OUTPUT_TRANSFORM_NORMAL */
            wl_send_raw(c, s->id, 3, &tr, 4, -1); /* wl_surface.preferred_buffer_transform */
        }
    }
}

void send_win_configure(struct wl_win *w) {
    if (!w || !w->in_use || !w->mapped || w->phys_w <= 0 || w->phys_h <= 0) return;
    struct wl_client *c = &g_clients[w->client_idx];
    if (!c->in_use || c->dead) return;

    if (w->deco_id && !w->configured) {
        struct msg_buf dm = {.n = 0};
        mb_u32(&dm, 2); /* server_side */
        wl_send_raw(c, w->deco_id, 0, dm.b, dm.n, -1);
    }

    int32_t lw = 0, lh = 0;
    if (!w->unmaximized) {
        int32_t s120 = win_eff_scale120(c, w);
        lw = phys_to_log(w->phys_w, s120);
        lh = phys_to_log(w->phys_h, s120);
    }

    uint32_t states[6];
    uint32_t ns = 0;
    if (!w->unmaximized) {
        states[ns++] = 1; /* XDG_TOPLEVEL_STATE_MAXIMIZED (drops GTK3/GTK4/Firefox CSD shadow margins) */
    }
    if (w->focused) states[ns++] = 4; /* XDG_TOPLEVEL_STATE_ACTIVATED */
    struct wl_obj *to = obj_get(c, w->toplevel_id);
    if (to && to->ver >= 2) {
        /* Tell clients (like Hyprland) to drop CSD shadows and fit Android's exact bounds */
        states[ns++] = 5; states[ns++] = 6; states[ns++] = 7; states[ns++] = 8;
    }

    struct msg_buf tm = {.n = 0};
    mb_i32(&tm, lw);
    mb_i32(&tm, lh);
    mb_arr(&tm, states, ns * sizeof(uint32_t));
    wl_send_raw(c, w->toplevel_id, 0, tm.b, tm.n, -1); /* xdg_toplevel.configure */

    struct msg_buf sm = {.n = 0};
    mb_u32(&sm, next_serial());
    wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1); /* xdg_surface.configure */
    w->configured = 1;
}

void win_mailbox_discard(struct wl_client *c, struct wl_win *w, int send_release) {
    if (!w || !w->mb_buf) return;
    if (send_release && c && c->in_use && !c->dead) {
        release_buf_if_live(c, w->mb_buf_id, w->mb_buf);
    }
    buf_unref(w->mb_buf);
    w->mb_buf = NULL;
    w->mb_buf_id = 0;
    w->mb_sx = w->mb_sy = w->mb_sw = w->mb_sh = 0;
    w->mb_has_frame_cb = 0;
    w->mb_ts_ms = 0;
}

void on_win_eff_scale_changed(struct wl_client *c, struct wl_win *w, struct wl_surf *root) {
    if (!c || !c->in_use || c->dead || !w || !w->in_use || !w->configured) return;
    w->geom_gen++;
    send_win_configure(w);
    sync_win_popups_scale(c, w, 0);
    if (root) restack_and_sync_tree(c, root, 0);
    cursor_sync_client_surfaces_locked(c, w, 1, 0);
    cursor_on_win_geom_change(w, 0, 1, 0);
}

void destroy_win(struct wl_win *w, int notify_java) {
    if (!w || !w->in_use) return;
    int wi = (int)(w - g_wins);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].win_idx == wi) destroy_popup(&g_popups[i], notify_java);
    }
    int wid = w->win_id;
    int was_mapped = w->mapped;
    cursor_on_win_destroy(wid);
    struct wl_client *c = &g_clients[w->client_idx];
    win_mailbox_discard(c, w, c->in_use && !c->dead);
    defer_destroy_gpu_win(&w->gpu);
    if (w->nw) {
        ANativeWindow_release(w->nw);
        w->nw = NULL;
    }
    if (c->in_use) {
        cancel_win_touches(c, w);
        ptr_gesture_cancel_for_root(c, w->surf_id, now_ms());
        if (c->focused_kb_surf == w->surf_id) {
            send_keyboard_leave(c, w->surf_id);
            c->focused_kb_surf = 0;
        }
        ptr_constraints_deactivate_root(c, w->surf_id, !c->dead);
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, w->surf_id)) {
            release_client_ptr_buttons(c, now_ms());
            c->focused_ptr_surf = 0;
            c->ptr_pos_valid = 0;
            c->ptr_view_valid = 0;
        }
        tablet_leave_root(c, w->surf_id, !c->dead);
        struct wl_surf *s = surf_get(c, w->surf_id);
        if (s) {
            detach_sub_tree(c, s, 0);
            s->win_idx = -1;
            s->has_role = 0;
        }
    }
    dnd_on_win_destroy(wi, c->in_use && !c->dead);
    for (int i = 0; i < MAX_WINS; i++) {
        if (i != wi && g_wins[i].in_use && g_wins[i].parent_win_id == wid) {
            g_wins[i].parent_win_id = 0;
            if (notify_java && g_wins[i].mapped) {
                queue_cb_ints(CB_PARENT, g_wins[i].win_id, 0, 0, 0, 0, 0);
            }
        }
    }
    w->dialog_id = 0;
    w->dialog_modal = 0;
    memset(w, 0, sizeof(*w));
    if (c->in_use && !c->dead) sync_client_output_scale(c);
    if (notify_java && was_mapped) queue_cb(CB_CLOSE, wid, NULL, NULL);
}

/* API 26-28 fallback: called OUTSIDE g_lock, serialized against nativeDetachSurface by gw->op_lock + expected_gen.
 * Returns 1 on success, 0 on transient error, -1 on SIGBUS, WLGPU_PRESENT_ABORTED if cancelled/destroyed. */
int blit_shm_to_window(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       const uint8_t *src_base, uint32_t src_stride,
                       uint32_t bw, uint32_t bh, int opaque,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!gw || !nw || !src_base || bw == 0 || bh == 0) return 0;

    int32_t ibw = (int32_t)bw, ibh = (int32_t)bh;
    int32_t cx = 0, cy = 0, rw = ibw, rh = ibh;
    if (sw > 0 && sh > 0 && sx < ibw && sy < ibh) {
        cx = sx > 0 ? sx : 0;
        cy = sy > 0 ? sy : 0;
        rw = (sx + sw < ibw ? sx + sw : ibw) - cx;
        rh = (sy + sh < ibh ? sy + sh : ibh) - cy;
        if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = ibw; rh = ibh; }
    }
    if (!wlgpu_win_lock_op(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    if (ANativeWindow_getWidth(nw) != rw || ANativeWindow_getHeight(nw) != rh ||
        ANativeWindow_getFormat(nw) != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        if (ANativeWindow_setBuffersGeometry(nw, rw, rh, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) != 0) {
            wlgpu_win_unlock_op(gw);
            return 0;
        }
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(nw, &out, NULL) != 0) {
        wlgpu_win_unlock_op(gw);
        return 0;
    }

    uint32_t cw = (uint32_t)(out.width < rw ? out.width : rw);
    uint32_t ch = (uint32_t)(out.height < rh ? out.height : rh);
    const uint8_t *sp = src_base + (size_t)cy * src_stride + (size_t)cx * 4;
    uint32_t *dp = (uint32_t *)out.bits;
    int copied = wl_shm_copy_bgra(dp, (uint32_t)out.stride, sp, src_stride, cw, ch, opaque);
    ANativeWindow_unlockAndPost(nw);
    wlgpu_win_unlock_op(gw);
    return copied ? 1 : -1;
}

static void send_output_geom_mode(struct wl_client *c, uint32_t oid) {
    struct msg_buf gm = {.n = 0};
    mb_i32(&gm, 0); mb_i32(&gm, 0);
    mb_i32(&gm, g_disp_mm_w); mb_i32(&gm, g_disp_mm_h);
    mb_i32(&gm, 0); /* subpixel unknown */
    mb_str(&gm, "Oronix"); mb_str(&gm, "AndroidDisplay");
    mb_i32(&gm, 0); /* transform normal */
    wl_send_raw(c, oid, 0, gm.b, gm.n, -1); /* geometry */

    struct msg_buf mm = {.n = 0};
    mb_u32(&mm, 3); /* current | preferred */
    mb_i32(&mm, g_disp_w); mb_i32(&mm, g_disp_h);
    mb_i32(&mm, g_disp_refresh_mhz);
    wl_send_raw(c, oid, 1, mm.b, mm.n, -1); /* mode */
}

void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver) {
    send_output_geom_mode(c, oid);

    if (ver >= 4) {
        struct msg_buf nm = {.n = 0};
        mb_str(&nm, "Oronix-0");
        wl_send_raw(c, oid, 4, nm.b, nm.n, -1); /* name */
        struct msg_buf dm = {.n = 0};
        mb_str(&dm, "Oronix Android Display");
        wl_send_raw(c, oid, 5, dm.b, dm.n, -1); /* description */
    }
    if (ver >= 2) {
        int32_t sc = client_agreed_output_scale(c);
        if (sc <= 0) sc = ceil_int_scale(g_disp_scale120);
        struct msg_buf sm = {.n = 0};
        mb_i32(&sm, sc);
        wl_send_raw(c, oid, 3, sm.b, sm.n, -1); /* scale */
        wl_send_raw(c, oid, 2, NULL, 0, -1);    /* done */
        c->last_output_scale = sc;
    }
}

void broadcast_output_info_locked(int scale_changed) {
    for (int ci = 0; ci < MAX_CLIENTS; ci++) {
        struct wl_client *c = &g_clients[ci];
        if (!c->in_use || c->dead) continue;
        int sent = 0;
        int32_t agreed = client_agreed_output_scale(c);
        int sent_scale = 0;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_OUTPUT) continue;
            send_output_geom_mode(c, i);
            if (c->objs[i].ver >= 2) {
                if (agreed > 0) {
                    struct msg_buf sm = {.n = 0};
                    mb_i32(&sm, agreed);
                    wl_send_raw(c, i, 3, sm.b, sm.n, -1); /* wl_output.scale */
                    sent_scale = 1;
                }
                wl_send_raw(c, i, 2, NULL, 0, -1); /* wl_output.done */
            }
            sent = 1;
        }
        if (sent_scale) c->last_output_scale = agreed;
        if (scale_changed) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_SURFACE || !c->objs[i].ptr) continue;
                struct wl_surf *s = (struct wl_surf *)c->objs[i].ptr;
                if (s->win_idx < 0 && s->popup_idx < 0 && !s->sub &&
                    (s->last_frac_scale != 0 || s->last_pref_scale != 0)) {
                    size_t before = c->out_len;
                    send_frac_scale(c, s);
                    if (c->out_len != before) sent = 1;
                }
            }
        }
        if (sent) flush_or_wake(c);
    }
}
