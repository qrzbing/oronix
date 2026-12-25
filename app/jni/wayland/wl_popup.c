#include "wlbridge_priv.h"

/* --- Popup positioning & lifecycle --- */

int popup_root_disp_rect(const struct wl_win *w, const struct wl_popup *p,
                         const struct wl_surf *ps, int32_t s120,
                         int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    int32_t ox = p->phys_x;
    int32_t oy = p->phys_y;
    int32_t vw = log_to_phys(p->log_w, s120); if (vw < 1) vw = 1;
    int32_t vh = log_to_phys(p->log_h, s120); if (vh < 1) vh = 1;
    if (ps && root_phys_rect(ps, s120, vw, vh, dx, dy, dw, dh)) {
        win_rect_v2d(w, dx, dy, dw, dh);
        *dx += ox;
        *dy += oy;
        return 1;
    }
    *dx = ox; *dy = oy; *dw = p->phys_w; *dh = p->phys_h;
    return 0;
}

void sync_win_popup_z_orders(int wi) {
    if (wi < 0 || wi >= MAX_WINS) return;
    int list[MAX_POPUPS], n = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (p->in_use && p->win_idx == wi && p->mapped && !p->done_sent) {
            list[n++] = i;
        }
    }
    for (int i = 0; i < n; i++) {
        for (int j = i + 1; j < n; j++) {
            if (g_popups[list[j]].order < g_popups[list[i]].order) {
                int tmp = list[i]; list[i] = list[j]; list[j] = tmp;
            }
        }
    }
    int any_changed = 0;
    for (int rank = 0; rank < n; rank++) {
        struct wl_popup *p = &g_popups[list[rank]];
        int32_t want_z = POPUP_BASE_Z + rank * POPUP_Z_STRIDE;
        if (p->z_base != want_z) {
            p->z_base = want_z;
            p->geom_gen++;
            p->needs_resync = 1;
            any_changed = 1;
        }
    }
    if (any_changed) wake_server();
}

static uint32_t flip_edge(uint32_t e, int horiz) {
    if (horiz) {
        switch (e) {
        case 3: return 4; case 4: return 3;
        case 5: return 7; case 7: return 5;
        case 6: return 8; case 8: return 6;
        default: return e;
        }
    }
    switch (e) {
    case 1: return 2; case 2: return 1;
    case 5: return 6; case 6: return 5;
    case 7: return 8; case 8: return 7;
    default: return e;
    }
}

static int32_t anchor_pt(int32_t a, int32_t aw, uint32_t anchor, int horiz) {
    if (horiz) {
        if (anchor == 3 || anchor == 5 || anchor == 6) return a;
        if (anchor == 4 || anchor == 7 || anchor == 8) return a + aw;
    } else {
        if (anchor == 1 || anchor == 5 || anchor == 7) return a;
        if (anchor == 2 || anchor == 6 || anchor == 8) return a + aw;
    }
    return a + aw / 2;
}

static int32_t gravity_pt(int32_t pt, int32_t sz, uint32_t gravity, int horiz) {
    if (horiz) {
        if (gravity == 3 || gravity == 5 || gravity == 6) return pt - sz;
        if (gravity == 4 || gravity == 7 || gravity == 8) return pt;
    } else {
        if (gravity == 1 || gravity == 5 || gravity == 7) return pt - sz;
        if (gravity == 2 || gravity == 6 || gravity == 8) return pt;
    }
    return pt - sz / 2;
}

static int32_t phys_to_log_signed(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int64_t p = (int64_t)v * 120;
    return (int32_t)(p >= 0 ? (p + s120 / 2) / s120 : (p - s120 / 2) / s120);
}

static int32_t axis_overflow(int32_t p, int32_t sz, int32_t min_lim, int32_t max_lim) {
    int32_t lo = p < min_lim ? (min_lim - p) : 0;
    int32_t hi = (p + sz > max_lim) ? (p + sz - max_lim) : 0;
    return lo + hi;
}

static void place_axis(int32_t a, int32_t aw, int32_t sz, int32_t off,
                       uint32_t anchor, uint32_t gravity, uint32_t ca,
                       int32_t parent_off, int32_t min_lim, int32_t max_lim, int horiz,
                       int32_t *out_abs, int32_t *out_sz) {
    if (sz < 1) sz = 1;
    int32_t pos = parent_off + gravity_pt(anchor_pt(a, aw, anchor, horiz), sz, gravity, horiz) + off;
    uint32_t slide_bit = horiz ? 1U : 2U;
    uint32_t flip_bit = horiz ? 4U : 8U;
    uint32_t resize_bit = horiz ? 16U : 32U;
    if (axis_overflow(pos, sz, min_lim, max_lim) > 0 && (ca & flip_bit)) {
        uint32_t fa = flip_edge(anchor, horiz), fg = flip_edge(gravity, horiz);
        int32_t fpos = parent_off + gravity_pt(anchor_pt(a, aw, fa, horiz), sz, fg, horiz) - off;
        if (axis_overflow(fpos, sz, min_lim, max_lim) < axis_overflow(pos, sz, min_lim, max_lim)) pos = fpos;
    }
    if (axis_overflow(pos, sz, min_lim, max_lim) > 0 && (ca & slide_bit)) {
        if (pos + sz > max_lim) pos = max_lim - sz;
        if (pos < min_lim) pos = min_lim;
    }
    if (axis_overflow(pos, sz, min_lim, max_lim) > 0 && (ca & resize_bit)) {
        if (pos < min_lim) { sz -= (min_lim - pos); pos = min_lim; }
        if (pos + sz > max_lim) sz = max_lim - pos;
        if (sz < 1) sz = 1;
    }
    *out_abs = pos;
    *out_sz = sz;
}

void place_popup(struct wl_popup *p, const struct xdg_pos *pos) {
    struct wl_win *w = &g_wins[p->win_idx];
    struct wl_client *c = (p->client_idx >= 0 && p->client_idx < MAX_CLIENTS && g_clients[p->client_idx].in_use)
                          ? &g_clients[p->client_idx] : NULL;
    int32_t s120 = win_eff_scale120(c, w->in_use ? w : NULL);
    int32_t min_x = 0, min_y = 0;
    int32_t max_x = phys_to_log(w->phys_w > 0 ? w->phys_w : g_disp_w, s120);
    int32_t max_y = phys_to_log(w->phys_h > 0 ? w->phys_h : g_disp_h, s120);
    if (w->in_use && w->stream_is_desktop && w->desk_w > 0 && w->desk_h > 0) {
        min_x = -phys_to_log_signed(w->desk_x, s120);
        max_x = phys_to_log_signed(w->desk_w - w->desk_x, s120);
        min_y = -phys_to_log_signed(w->desk_y, s120);
        max_y = phys_to_log_signed(w->desk_h - w->desk_y, s120);
        if (max_x <= min_x) max_x = min_x + 1;
        if (max_y <= min_y) max_y = min_y + 1;
    }
    int32_t p_abs_x = 0, p_abs_y = 0;
    if (p->parent_popup_idx >= 0 && g_popups[p->parent_popup_idx].in_use) {
        p_abs_x = g_popups[p->parent_popup_idx].abs_x;
        p_abs_y = g_popups[p->parent_popup_idx].abs_y;
    }
    int32_t abs_x = 0, abs_y = 0, lw = pos->w, lh = pos->h;
    place_axis(pos->ax, pos->aw, pos->w, pos->ox, pos->anchor, pos->gravity,
               pos->constraint, p_abs_x, min_x, max_x, 1, &abs_x, &lw);
    place_axis(pos->ay, pos->ah, pos->h, pos->oy, pos->anchor, pos->gravity,
               pos->constraint, p_abs_y, min_y, max_y, 0, &abs_y, &lh);
    p->abs_x = abs_x; p->abs_y = abs_y;
    p->rel_x = abs_x - p_abs_x;
    p->rel_y = abs_y - p_abs_y;
    p->log_w = lw; p->log_h = lh;
    p->phys_x = log_to_phys(abs_x, s120);
    p->phys_y = log_to_phys(abs_y, s120);
    p->phys_w = log_to_phys(lw, s120); if (p->phys_w < 1) p->phys_w = 1;
    p->phys_h = log_to_phys(lh, s120); if (p->phys_h < 1) p->phys_h = 1;
    if (w->in_use) win_rect_v2d(w, &p->phys_x, &p->phys_y, &p->phys_w, &p->phys_h);
}

void popup_release_held(struct wl_client *c, struct wl_popup *p) {
    if (!p) return;
    if (p->held_pres_n > 0) {
        pres_discard_list(c, p->held_pres_fb, &p->held_pres_n);
    }
    if (!p->has_held) return;
    release_buf_if_live(c, p->held_buf_id, p->held_buf);
    buf_unref(p->held_buf);
    p->held_buf = NULL;
    p->held_buf_id = 0;
    p->has_held = 0;
}

void dismiss_popup_tree_collect(int pidx, struct gw_list *det) {
    if (pidx < 0 || pidx >= MAX_POPUPS || !g_popups[pidx].in_use) return;
    /* Dismiss descendant popups topmost-first per xdg-shell spec */
    for (;;) {
        int best = -1;
        for (int i = 0; i < MAX_POPUPS; i++) {
            if (g_popups[i].in_use && g_popups[i].parent_popup_idx == pidx && !g_popups[i].done_sent) {
                if (best < 0 || g_popups[i].order > g_popups[best].order) best = i;
            }
        }
        if (best < 0) break;
        dismiss_popup_tree_collect(best, det);
    }
    struct wl_popup *p = &g_popups[pidx];
    if (p->done_sent) return;
    p->done_sent = 1;
    p->grabbed = 0;
    p->needs_attach_flush = 0;
    p->needs_resync = 0;
    p->geom_gen++;
    if (p->gpu) gw_list_push_cancel(det, p->gpu);
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        if (c->ptr_grab_popup_id == p->popup_id) c->ptr_grab_popup_id = 0;
        popup_release_held(c, p);
        if (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use) {
            cancel_win_touches(c, &g_wins[p->win_idx]);
        }
        ptr_gesture_cancel_for_root(c, p->surf_id, now_ms());
        ptr_clear_saved_for_root(c, p->surf_id);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) {
            pres_discard_tree(c, s, 1, 0);
            collect_detach_sub_tree(c, s, det, 0);
        }
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, p->surf_id)) {
            send_pointer_leave(c, c->focused_ptr_surf);
            c->focused_ptr_surf = 0;
        }
        ptr_constraints_deactivate_root(c, p->surf_id, !c->dead);
        tablet_leave_root(c, p->surf_id, !c->dead);
        if (!c->dead && p->popup_obj_id) {
            wl_send_raw(c, p->popup_obj_id, 1, NULL, 0, -1); /* xdg_popup.popup_done */
        }
    }
    if (p->mapped) {
        p->mapped = 0;
        sync_win_popup_z_orders(p->win_idx);
        if (p->win_idx >= 0 && p->win_idx < MAX_WINS &&
            g_wins[p->win_idx].in_use && g_wins[p->win_idx].stream_active &&
            !g_wins[p->win_idx].stream_culled) {
            if (g_wins[p->win_idx].stream_is_desktop) {
                wlgpu_stream_sink_mark_dirty();
                queue_cb_desktop_vsync_locked();
            } else {
                wlgpu_stream_sink_mark_dirty();
                wake_server();
            }
        }
        queue_cb(CB_POPUP_CLOSE, p->popup_id, NULL, NULL);
    }
}

void dismiss_popup_tree(int pidx) {
    dismiss_popup_tree_collect(pidx, NULL);
}

static int popup_is_ancestor_or_self(int pidx, int anc_idx) {
    for (int d = 0; d < MAX_POPUPS && pidx >= 0; d++) {
        if (pidx == anc_idx) return 1;
        pidx = g_popups[pidx].in_use ? g_popups[pidx].parent_popup_idx : -1;
    }
    return 0;
}

void send_popup_configure(struct wl_client *c, struct wl_popup *p) {
    struct msg_buf pm = {.n = 0};
    mb_i32(&pm, p->rel_x); mb_i32(&pm, p->rel_y);
    mb_i32(&pm, p->log_w); mb_i32(&pm, p->log_h);
    wl_send_raw(c, p->popup_obj_id, 0, pm.b, pm.n, -1); /* xdg_popup.configure */
    struct msg_buf sm = {.n = 0};
    mb_u32(&sm, next_serial());
    wl_send_raw(c, p->xdg_surf_id, 0, sm.b, sm.n, -1); /* xdg_surface.configure */
}

int dismiss_win_grabbed_popups_collect(int win_idx, int keep_pidx, struct gw_list *det) {
    int count = 0;
    for (;;) {
        int best = -1;
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != win_idx || p->done_sent || !p->grabbed) continue;
            if (keep_pidx >= 0 && popup_is_ancestor_or_self(keep_pidx, i)) continue;
            if (best < 0 || p->order > g_popups[best].order) best = i;
        }
        if (best < 0) break;
        dismiss_popup_tree_collect(best, det);
        count++;
    }
    return count;
}

int dismiss_win_grabbed_popups(int win_idx, int keep_pidx) {
    return dismiss_win_grabbed_popups_collect(win_idx, keep_pidx, NULL);
}

/* Bring an occluded ungrabbed popup (and its descendants) to the front on tap/click. */
void raise_popup_if_occluded(int pidx) {
    if (pidx < 0 || pidx >= MAX_POPUPS) return;
    struct wl_popup *p = &g_popups[pidx];
    if (!p->in_use || !p->mapped || p->done_sent || p->grabbed) return;
    int wi = p->win_idx, occluded = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *q = &g_popups[i];
        if (q->in_use && q->win_idx == wi && q->mapped && !q->done_sent
            && q->order > p->order && !popup_is_ancestor_or_self(i, pidx)) {
            occluded = 1;
            break;
        }
    }
    if (!occluded) return;
    int list[MAX_POPUPS], n = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *q = &g_popups[i];
        if (q->in_use && q->win_idx == wi && q->mapped && !q->done_sent
            && popup_is_ancestor_or_self(i, pidx)) {
            list[n++] = i;
        }
    }
    for (int i = 0; i < n; i++) {
        for (int j = i + 1; j < n; j++) {
            if (g_popups[list[j]].order < g_popups[list[i]].order) {
                int tmp = list[i]; list[i] = list[j]; list[j] = tmp;
            }
        }
    }
    for (int i = 0; i < n; i++) {
        struct wl_popup *q = &g_popups[list[i]];
        q->order = g_popup_order++;
    }
    sync_win_popup_z_orders(wi);
}

void destroy_popup(struct wl_popup *p, int notify_java) {
    if (!p || !p->in_use) return;
    int pidx = (int)(p - g_popups);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].parent_popup_idx == pidx) {
            dismiss_popup_tree(i);
            g_popups[i].parent_popup_idx = -1;
        }
    }
    int pid = p->popup_id;
    int wi = p->win_idx;
    int was_mapped = p->mapped;
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        if (c->ptr_grab_popup_id == p->popup_id) c->ptr_grab_popup_id = 0;
        popup_release_held(c, p);
        ptr_gesture_cancel_for_root(c, p->surf_id, now_ms());
        ptr_clear_saved_for_root(c, p->surf_id);
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, p->surf_id)) {
            if (!c->dead) send_pointer_leave(c, c->focused_ptr_surf);
            else release_client_ptr_buttons(c, now_ms());
            c->focused_ptr_surf = 0;
        } else if (!c->focused_ptr_surf) {
            release_client_ptr_buttons(c, now_ms());
        }
        ptr_constraints_deactivate_root(c, p->surf_id, !c->dead);
        tablet_leave_root(c, p->surf_id, !c->dead);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) {
            pres_discard_tree(c, s, 1, 0);
            detach_sub_tree(c, s, 0);
            s->popup_idx = -1;
            s->has_role = 0;
        }
    }
    defer_destroy_gpu_win(&p->gpu);
    memset(p, 0, sizeof(*p));
    if (was_mapped) {
        sync_win_popup_z_orders(wi);
        if (wi >= 0 && wi < MAX_WINS && g_wins[wi].in_use &&
            g_wins[wi].stream_active && !g_wins[wi].stream_culled) {
            if (g_wins[wi].stream_is_desktop) {
                wlgpu_stream_sink_mark_dirty();
                queue_cb_desktop_vsync_locked();
            } else {
                wlgpu_stream_sink_mark_dirty();
                wake_server();
            }
        }
        if (notify_java) queue_cb(CB_POPUP_CLOSE, pid, NULL, NULL);
    }
}

int present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p,
                      struct shm_buf *buf, uint32_t buf_id,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    int deferred = 0;
    if (!c || !c->in_use || c->dead) return 0;
    ANativeWindow *host_nw = (p && p->in_use && !p->done_sent) ? popup_host_nw(p) : NULL;
    if (buf && host_nw) {
        int pidx = (int)(p - g_popups);
        int snap_pid = p->popup_id;
        uint32_t snap_sid = p->surf_id;
        uint32_t snap_geom = p->geom_gen;
        int had_gpu = (p->gpu != NULL);
        struct wl_surf *ps = surf_get(c, p->surf_id);
        struct wl_win *w = (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use)
                           ? &g_wins[p->win_idx] : NULL;
        int32_t s120 = win_eff_scale120(c, w);
        int32_t dx, dy, dw, dh;
        popup_root_disp_rect(w, p, ps, s120, &dx, &dy, &dw, &dh);
        int32_t pz = p->z_base > 0 ? p->z_base : POPUP_BASE_Z;

        int pop_culled = (w && w->stream_active && w->stream_culled) ? 1 : 0;
        buf->refs++;
        int rc = 0;
        if (buf->is_dmabuf) {
            struct dmabuf_present_req req = {
                .c = c, .cidx = cidx, .layer = &p->gpu, .nw = host_nw,
                .buf = buf, .buf_id = buf_id,
                .dx = dx, .dy = dy, .dw = dw, .dh = dh,
                .z_order = pz, .hz = 0.0f,
                .sx = sx, .sy = sy, .sw = sw, .sh = sh,
                .nonblock = 0, .flush_on_release = 0,
                .stream_culled = pop_culled,
                .live_win_idx = -1, .live_popup_idx = pidx, .live_id = snap_pid,
            };
            rc = present_dmabuf_unlocked(&req);
            deferred = req.out_released;
        } else {
            if (pop_culled) {
                struct wlgpu_win *pgw = wlgpu_win_ensure(&p->gpu);
                if (pgw) wlgpu_win_set_stream_culled(pgw, 1);
            } else if (p->gpu) {
                wlgpu_win_set_stream_culled(p->gpu, 0);
            }
            rc = present_shm_unlocked(c, &p->gpu, host_nw, dx, dy, dw, dh, pz, 0.0f,
                                      buf, sx, sy, sw, sh);
        }
        p = &g_popups[pidx];
        int live = (c->in_use && !c->dead && p->in_use && p->popup_id == snap_pid && !p->done_sent);
        int ok = 0;
        if (rc == 1 && live) {
            if (p->geom_gen != snap_geom) p->needs_resync = 1;
            if (!had_gpu && p->gpu) {
                ps = surf_get(c, snap_sid);
                if (ps) restack_and_sync_tree(c, ps, 0);
                p = &g_popups[pidx];
                live = (c->in_use && !c->dead && p->in_use && p->popup_id == snap_pid && !p->done_sent);
            }
            if (live && popup_host_nw(p)) ok = 1;
        } else if (rc == WLGPU_PRESENT_ABORTED && live && p->geom_gen != snap_geom && popup_host_nw(p)) {
            p->needs_resync = 1;
        }
        if (!deferred && c->in_use && !c->dead) release_buf_if_live(c, buf_id, buf);
        buf_unref(buf);
        return ok;
    }
    if (!deferred) release_buf_if_live(c, buf_id, buf);
    return 0;
}

void sync_win_popups_scale(struct wl_client *c, struct wl_win *w, int send_scale) {
    if (!c || !w || !w->in_use) return;
    int wi = (int)(w - g_wins);
    int32_t eff_s120 = win_eff_scale120(c, w);
    int any_resync = 0;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != wi || !p->mapped || p->done_sent) continue;
        int32_t nx = log_to_phys(p->abs_x, eff_s120);
        int32_t ny = log_to_phys(p->abs_y, eff_s120);
        int32_t nw = log_to_phys(p->log_w, eff_s120); if (nw < 1) nw = 1;
        int32_t nh = log_to_phys(p->log_h, eff_s120); if (nh < 1) nh = 1;
        win_rect_v2d(w, &nx, &ny, &nw, &nh);
        if (nx != p->phys_x || ny != p->phys_y || nw != p->phys_w || nh != p->phys_h) {
            p->phys_x = nx; p->phys_y = ny; p->phys_w = nw; p->phys_h = nh;
        }
        struct wl_surf *ps = surf_get(c, p->surf_id);
        if (ps && send_scale) {
            send_frac_scale(c, ps);
            send_tree_frac_scale(c, ps, 0);
        }
        p->geom_gen++;
        p->needs_resync = 1;
        any_resync = 1;
    }
    if (any_resync) wake_server();
}
