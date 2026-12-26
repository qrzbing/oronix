#include "wlbridge_priv.h"

/* --- Subsurface helpers --- */

int g_nsub_mbs = 0;

void sub_mailbox_discard(struct wl_client *c, struct wl_sub *sub, int send_release) {
    if (!sub) return;
    if (sub->mb_pres_n > 0) {
        pres_discard_list(c, sub->mb_pres_fb, &sub->mb_pres_n);
    }
    if (!sub->mb_buf) return;
    struct shm_buf *b = sub->mb_buf;
    uint32_t bid = sub->mb_buf_id;
    sub->mb_buf = NULL;
    sub->mb_buf_id = 0;
    sub->mb_sx = sub->mb_sy = sub->mb_sw = sub->mb_sh = 0;
    sub->mb_ts_ms = 0;
    if (g_nsub_mbs > 0) g_nsub_mbs--;
    if (send_release && c && c->in_use && !c->dead) release_buf_if_live(c, bid, b);
    buf_unref(b);
}

static void sub_mailbox_set(struct wl_client *c, struct wl_sub *sub,
                            struct shm_buf *buf, uint32_t buf_id,
                            int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                            uint32_t ts_ms) {
    if (!sub || !buf) return;
    if (sub->mb_buf) sub_mailbox_discard(c, sub, 1);
    sub->mb_buf = buf;
    sub->mb_buf->refs++;
    sub->mb_buf_id = buf_id;
    sub->mb_sx = sx; sub->mb_sy = sy;
    sub->mb_sw = sw; sub->mb_sh = sh;
    sub->mb_ts_ms = ts_ms;
    g_nsub_mbs++;
}

void slist_remove(struct wl_sub_list *l, uint32_t id) {
    for (int i = 0; i < l->n; i++) {
        if (l->ids[i] == id) {
            memmove(&l->ids[i], &l->ids[i + 1], (size_t)(l->n - 1 - i) * sizeof(uint32_t));
            l->n--;
            return;
        }
    }
}

int slist_find(const struct wl_sub_list *l, uint32_t id) {
    for (int i = 0; i < l->n; i++) if (l->ids[i] == id) return i;
    return -1;
}

int slist_insert(struct wl_sub_list *l, int pos, uint32_t id) {
    if (l->n >= l->cap) {
        int nc = l->cap ? l->cap * 2 : 8;
        uint32_t *ni = realloc(l->ids, (size_t)nc * sizeof(uint32_t));
        if (!ni) return 0;
        l->ids = ni; l->cap = nc;
    }
    if (pos < 0) pos = 0;
    if (pos > l->n) pos = l->n;
    memmove(&l->ids[pos + 1], &l->ids[pos], (size_t)(l->n - pos) * sizeof(uint32_t));
    l->ids[pos] = id;
    l->n++;
    return 1;
}

static int slist_copy(struct wl_sub_list *dst, const struct wl_sub_list *src) {
    if (src->n == 0) { dst->n = 0; return 1; }
    if (src->n > dst->cap) {
        uint32_t *ni = realloc(dst->ids, (size_t)src->n * sizeof(uint32_t));
        if (!ni) return 0;
        dst->ids = ni; dst->cap = src->n;
    }
    memcpy(dst->ids, src->ids, (size_t)src->n * sizeof(uint32_t));
    dst->n = src->n;
    return 1;
}

int sub_is_eff_sync(struct wl_client *c, struct wl_surf *s) {
    for (int d = 0; d < MAX_SUB_DEPTH && s && s->sub; d++) {
        if (s->sub->sync) return 1;
        s = surf_get(c, s->sub->parent_id);
    }
    return 0;
}

int sub_in_committed_tree(struct wl_client *c, struct wl_surf *s) {
    for (int d = 0; d < MAX_SUB_DEPTH && s && s->sub; d++) {
        struct wl_surf *ps = surf_get(c, s->sub->parent_id);
        if (!ps || slist_find(&ps->c_stack, s->id) < 0) return 0;
        s = ps;
    }
    return (s && (s->win_idx >= 0 || s->popup_idx >= 0)) ? 1 : 0;
}

static void collect_stack_dfs(struct wl_client *c, struct wl_surf *s, uint32_t *out, int *n, int cap, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    if (s->c_stack.n == 0) {
        if (*n < cap) out[(*n)++] = s->id;
        return;
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t id = s->c_stack.ids[i];
        if (id == s->id) {
            if (*n < cap) out[(*n)++] = s->id;
        } else {
            collect_stack_dfs(c, surf_get(c, id), out, n, cap, depth + 1);
        }
    }
}

struct rect_op {
    struct wlgpu_win *gw;
    uint32_t expected_gen;
    ANativeWindow *nw;
    int32_t dx, dy, dw, dh, z;
    int visible;
};

void send_tree_frac_scale(struct wl_client *c, struct wl_surf *s, int depth) {
    if (!c || !s || depth >= MAX_SUB_DEPTH) return;
    if (s->sub) send_frac_scale(c, s);
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id) send_tree_frac_scale(c, surf_get(c, cid), depth + 1);
    }
    for (int i = 0; i < s->p_stack.n; i++) {
        uint32_t cid = s->p_stack.ids[i];
        if (cid != s->id && slist_find(&s->c_stack, cid) < 0) {
            send_tree_frac_scale(c, surf_get(c, cid), depth + 1);
        }
    }
}

static void collect_sub_geometries_rec(struct wl_client *c, struct wl_surf *s, const struct surf_host *rh,
                                       int32_t ox, int32_t oy, int parent_vis, int send_scale,
                                       struct rect_op *ops, int *nops, int cap, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    int vis = parent_vis;
    if (s->sub) {
        ox += s->sub->c_x;
        oy += s->sub->c_y;
        vis = parent_vis && s->sub_mapped;
        if (send_scale) send_frac_scale(c, s);
        int32_t lw = 0, lh = 0;
        if (s->sub_layer && *nops < cap) {
            struct rect_op *op = &ops[(*nops)++];
            op->gw = s->sub_layer;
            wlgpu_win_ref(op->gw);
            op->expected_gen = wlgpu_win_detach_gen(op->gw);
            op->z = s->sub->z_order;
            if (vis && rh->nw && surf_log_size(s, &lw, &lh)) {
                int32_t px = log_to_phys(ox, rh->s120);
                int32_t py = log_to_phys(oy, rh->s120);
                int32_t pw = log_to_phys(lw, rh->s120); if (pw < 1) pw = 1;
                int32_t ph = log_to_phys(lh, rh->s120); if (ph < 1) ph = 1;
                win_rect_v2d(rh->win, &px, &py, &pw, &ph);
                op->nw = rh->nw;
                ANativeWindow_acquire(op->nw);
                op->dx = px + rh->disp_ox; op->dy = py + rh->disp_oy; op->dw = pw; op->dh = ph;
                op->visible = 1;
            } else {
                op->nw = NULL;
                op->dx = op->dy = op->dw = op->dh = 0;
                op->visible = 0;
            }
        }
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        collect_sub_geometries_rec(c, surf_get(c, cid), rh, ox, oy, vis, send_scale, ops, nops, cap, depth + 1);
    }
}

void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale) {
    if (!c || !c->in_use || c->dead || !root) return;
    struct surf_host h;
    if (!find_surf_host(c, root, &h) || h.root != root) return;
    uint32_t order[256];
    int n = 0;
    collect_stack_dfs(c, root, order, &n, 256, 0);
    int rpos = 0;
    for (int i = 0; i < n; i++) if (order[i] == root->id) { rpos = i; break; }
    for (int i = 0; i < n; i++) {
        if (order[i] == root->id) continue;
        struct wl_surf *cs = surf_get(c, order[i]);
        if (cs && cs->sub) cs->sub->z_order = h.base_z + (i - rpos);
    }

    if (h.win && h.win->stream_active) {
        if (send_scale) send_tree_frac_scale(c, root, 0);
        if (!h.win->stream_culled) {
            wlgpu_stream_sink_mark_dirty();
            if (h.win->stream_is_desktop) queue_cb_desktop_vsync_locked();
            else wake_server();
        }
        return;
    }

    struct rect_op ops[256];
    int nops = 0;
    int host_win_idx = root->win_idx;
    int host_win_id = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].win_id : 0;
    int host_popup_idx = root->popup_idx;
    int host_popup_id = (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].popup_id : 0;
    uint32_t snap_geom = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].geom_gen
                       : ((host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].geom_gen : 0);

    if (host_win_idx >= 0) {
        struct wl_win *w = &g_wins[host_win_idx];
        int32_t dx, dy, dw, dh;
        if (w->gpu && w->nw && !w->stream_active && win_root_disp_rect(c, w, root, &dx, &dy, &dw, &dh)) {
            struct rect_op *op = &ops[nops++];
            op->gw = w->gpu;
            wlgpu_win_ref(op->gw);
            op->expected_gen = wlgpu_win_detach_gen(op->gw);
            op->nw = w->nw;
            ANativeWindow_acquire(op->nw);
            op->dx = dx; op->dy = dy; op->dw = dw; op->dh = dh;
            op->z = DMABUF_BASE_Z;
            op->visible = 1;
        }
    } else if (host_popup_idx >= 0) {
        struct wl_popup *p = &g_popups[host_popup_idx];
        ANativeWindow *pnw = popup_host_nw(p);
        int32_t dx, dy, dw, dh;
        if (p->gpu && pnw && popup_root_disp_rect(h.win, p, root, h.s120, &dx, &dy, &dw, &dh)) {
            struct rect_op *op = &ops[nops++];
            op->gw = p->gpu;
            wlgpu_win_ref(op->gw);
            op->expected_gen = wlgpu_win_detach_gen(op->gw);
            op->nw = pnw;
            ANativeWindow_acquire(op->nw);
            op->dx = dx; op->dy = dy; op->dw = dw; op->dh = dh;
            op->z = h.base_z;
            op->visible = 1;
        }
    }
    collect_sub_geometries_rec(c, root, &h, -root->c_gx, -root->c_gy,
                               h.mapped && h.nw != NULL && !(h.win && h.win->stream_active),
                               send_scale, ops, &nops, 256, 0);
    if (nops == 0) return;

    pthread_mutex_unlock(&g_lock);
    for (int i = 0; i < nops; i++) {
        wlgpu_win_set_rect(ops[i].gw, ops[i].expected_gen, ops[i].nw,
                           ops[i].dx, ops[i].dy, ops[i].dw, ops[i].dh,
                           ops[i].z, ops[i].visible);
        if (ops[i].nw) ANativeWindow_release(ops[i].nw);
        wlgpu_win_unref(ops[i].gw);
    }
    pthread_mutex_lock(&g_lock);

    if (host_win_idx >= 0 && g_wins[host_win_idx].in_use &&
        g_wins[host_win_idx].win_id == host_win_id &&
        g_wins[host_win_idx].geom_gen != snap_geom && g_wins[host_win_idx].nw) {
        g_wins[host_win_idx].needs_resync = 1;
    } else if (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use &&
               g_popups[host_popup_idx].popup_id == host_popup_id &&
               !g_popups[host_popup_idx].done_sent &&
               g_popups[host_popup_idx].geom_gen != snap_geom && popup_host_nw(&g_popups[host_popup_idx])) {
        g_popups[host_popup_idx].needs_resync = 1;
    }
}

void collect_detach_sub_tree(struct wl_client *c, struct wl_surf *s, struct gw_list *out, int depth) {
    if (!c || !s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub) sub_mailbox_discard(c, cs->sub, !c->dead);
            if (cs->sub_layer) gw_list_push_cancel(out, cs->sub_layer);
            collect_detach_sub_tree(c, cs, out, depth + 1);
        }
    }
    for (int i = 0; i < s->p_stack.n; i++) {
        uint32_t cid = s->p_stack.ids[i];
        if (cid == s->id || slist_find(&s->c_stack, cid) >= 0) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub) sub_mailbox_discard(c, cs->sub, !c->dead);
            if (cs->sub_layer) gw_list_push_cancel(out, cs->sub_layer);
            collect_detach_sub_tree(c, cs, out, depth + 1);
        }
    }
}

void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth) {
    collect_detach_sub_tree(c, s, NULL, depth);
}

void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    uint32_t snap_sid = s->id;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_cached && !cs->sub->has_sync_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            cs = surf_get(c, cid);
            if (!cs) continue;
        }
        flush_attached_subs(c, cidx, cs, depth + 1);
        if (!c->in_use || c->dead) return;
        s = surf_get(c, snap_sid);
        if (!s) return;
    }
}

int surf_tree_has_frame_cb(struct wl_client *c, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return 0;
    if (s->committed_frame_cb_n > 0 || s->c_pres_n > 0) return 1;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id && surf_tree_has_frame_cb(c, surf_get(c, cid), depth + 1)) return 1;
    }
    return 0;
}

void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms,
                      const struct wl_pres_info *pi, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    if (s->committed_frame_cb_n > 0) {
        frame_cb_fire_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n, time_ms);
    }
    const struct wl_pres_info *eff_pi = (s->sub && !s->sub_mapped) ? NULL : pi;
    if (s->c_pres_n > 0) {
        pres_present_list(c, s->c_pres_fb, &s->c_pres_n, eff_pi);
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id) fire_tree_frames(c, surf_get(c, cid), time_ms, eff_pi, depth + 1);
    }
}

void pres_discard_tree(struct wl_client *c, struct wl_surf *s, int include_pending, int depth) {
    if (!c || !s || depth >= MAX_SUB_DEPTH) return;
    if (s->c_pres_n > 0) pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
    if (include_pending && s->p_pres_n > 0) pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
    if (s->sub) {
        if (s->sub->cached_pres_n > 0) {
            pres_discard_list(c, s->sub->cached_pres_fb, &s->sub->cached_pres_n);
        }
        if (s->sub->mb_pres_n > 0) {
            pres_discard_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n);
        }
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id) pres_discard_tree(c, surf_get(c, cid), include_pending, depth + 1);
    }
    for (int i = 0; i < s->p_stack.n; i++) {
        uint32_t cid = s->p_stack.ids[i];
        if (cid != s->id && slist_find(&s->c_stack, cid) < 0) {
            pres_discard_tree(c, surf_get(c, cid), include_pending, depth + 1);
        }
    }
}

static void sub_free_cached(struct wl_client *c, struct wl_sub *sub) {
    if (sub->has_cached_buf) {
        release_buf_if_live(c, sub->cached_buf_id, sub->cached_buf);
        buf_unref(sub->cached_buf);
        sub->cached_buf = NULL;
        sub->cached_buf_id = 0;
        sub->has_cached_buf = 0;
    }
    if (sub->cached_frame_cb_n > 0) {
        frame_cb_fire_list(c, sub->cached_frame_cbs, &sub->cached_frame_cb_n, now_ms());
    }
    if (sub->cached_pres_n > 0) {
        pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
    }
    sub->has_cached = sub->has_sync_cached = sub->has_cached_src = sub->has_cached_dst =
        sub->has_cached_scale = sub->has_cached_input = sub->has_cached_opaque = 0;
}

void sub_detach_and_free(struct wl_client *c, struct wl_sub *sub) {
    if (!sub) return;
    struct wl_surf *ps = surf_get(c, sub->parent_id);
    if (ps) {
        slist_remove(&ps->p_stack, sub->surf_id);
        slist_remove(&ps->c_stack, sub->surf_id);
        if (ps->p_stack.n == 1 && ps->p_stack.ids[0] == ps->id) ps->p_stack.n = 0;
        if (ps->c_stack.n == 1 && ps->c_stack.ids[0] == ps->id) ps->c_stack.n = 0;
    }
    struct wl_surf *s = surf_get(c, sub->surf_id);
    if (s) {
        ptr_gesture_cancel_for_root(c, s->id, now_ms());
        ptr_clear_saved_for_root(c, s->id);
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, s->id)) {
            send_pointer_leave(c, c->focused_ptr_surf);
            c->focused_ptr_surf = 0;
        }
        pres_discard_tree(c, s, 1, 0);
        defer_destroy_gpu_win(&s->sub_layer);
        detach_sub_tree(c, s, 0);
        s->sub = NULL;
        s->has_role = 0;
        s->sub_mapped = 0;
        dnd_on_surface_destroy((int)(c - g_clients), s->id, !c->dead);
    }
    sub_mailbox_discard(c, sub, !c->dead);
    sub_free_cached(c, sub);
    free(sub);
    if (ps) {
        struct surf_host h;
        if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

enum sub_pres_rc present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s,
                                    struct shm_buf *buf, uint32_t buf_id) {
    if (!c || !c->in_use || c->dead || !s) return SUB_PRES_FAILED;
    int deferred = 0;
    uint32_t snap_sid = s->id;
    if (!buf) {
        if (s->sub) sub_mailbox_discard(c, s->sub, 1);
        s->sub_mapped = 0;
        s->c_bw = s->c_bh = 0;
        if (s->sub_layer) {
            struct wlgpu_win *gw = s->sub_layer;
            wlgpu_win_ref(gw);
            uint32_t snap_gen = wlgpu_win_detach_gen(gw);
            int32_t z = s->sub ? s->sub->z_order : 0;
            pthread_mutex_unlock(&g_lock);
            wlgpu_win_set_rect(gw, snap_gen, NULL, 0, 0, 0, 0, z, 0);
            wlgpu_win_unref(gw);
            pthread_mutex_lock(&g_lock);
            if (!c->in_use || c->dead) return SUB_PRES_UNMAPPED;
            s = surf_get(c, snap_sid);
            if (!s) return SUB_PRES_UNMAPPED;
        }
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
        return SUB_PRES_UNMAPPED;
    }
    s->c_bw = buf->w;
    s->c_bh = buf->h;
    s->sub_mapped = 1;
    struct surf_host h;
    int32_t lw = 0, lh = 0;
    if (find_surf_host(c, s, &h) && h.mapped && h.nw && surf_log_size(s, &lw, &lh)) {
        int host_win_idx = (h.root && h.root->win_idx >= 0) ? h.root->win_idx : -1;
        int host_win_id = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].win_id : 0;
        int host_popup_idx = (h.root && h.root->popup_idx >= 0) ? h.root->popup_idx : -1;
        int host_popup_id = (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].popup_id : 0;
        int nw_win_idx = (h.win && h.win->in_use) ? (int)(h.win - g_wins) : -1;
        int nw_win_id = (nw_win_idx >= 0) ? g_wins[nw_win_idx].win_id : 0;
        uint32_t snap_attach_seq = (nw_win_idx >= 0) ? g_wins[nw_win_idx].attach_seq : 0;
        uint32_t snap_geom = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].geom_gen
                           : ((host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].geom_gen : 0);

        int32_t px = log_to_phys(h.ox, h.s120);
        int32_t py = log_to_phys(h.oy, h.s120);
        int32_t pw = log_to_phys(lw, h.s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, h.s120); if (ph < 1) ph = 1;
        win_rect_v2d(h.win, &px, &py, &pw, &ph);
        px += h.disp_ox;
        py += h.disp_oy;
        int32_t z = (s->sub && s->sub->z_order != 0) ? s->sub->z_order : h.base_z;
        int32_t sx = s->c_sx, sy = s->c_sy, sw = s->c_sw, sh = s->c_sh;

        int sub_culled = (h.win && h.win->stream_active && h.win->stream_culled) ? 1 : 0;
        int surf_opaque = surf_is_fully_opaque(s);
        buf->refs++;
        int rc = 0;
        enum sub_pres_rc res = SUB_PRES_FAILED;
        if (buf->is_dmabuf) {
            if (s->sub && s->sub->mb_buf) {
                /* 1-slot Mailbox coalescing hot path: 100% inside g_lock, zero slot stealing. */
                uint32_t ts = s->sub->mb_ts_ms;
                sub_mailbox_set(c, s->sub, buf, buf_id, sx, sy, sw, sh, ts);
                buf_unref(buf);
                return SUB_PRES_MAILBOX;
            }
            struct dmabuf_present_req req = {
                .c = c, .cidx = cidx, .layer = &s->sub_layer, .nw = h.nw,
                .buf = buf, .buf_id = buf_id,
                .dx = px, .dy = py, .dw = pw, .dh = ph,
                .z_order = z, .hz = win_target_refresh_hz(h.win),
                .opaque_override = surf_opaque,
                .sx = sx, .sy = sy, .sw = sw, .sh = sh,
                .nonblock = 1, .max_busy = 3, .flush_on_release = 0,
                .skip_release_on_busy = 1,
                .stream_culled = sub_culled,
                .live_win_idx = -1, .live_popup_idx = -1,
            };
            rc = present_dmabuf_unlocked(&req);
            deferred = req.out_released;
            int same_attach = (nw_win_idx >= 0 && g_wins[nw_win_idx].in_use &&
                               g_wins[nw_win_idx].win_id == nw_win_id &&
                               g_wins[nw_win_idx].attach_seq == snap_attach_seq);
            if (rc == WLGPU_PRESENT_BUSY) {
                s = (c->in_use && !c->dead) ? surf_get(c, snap_sid) : NULL;
                struct surf_host h2;
                if (s && s->sub && s->sub_mapped && same_attach &&
                    find_surf_host(c, s, &h2) && h2.mapped && h2.nw && h2.win == &g_wins[nw_win_idx]) {
                    sub_mailbox_set(c, s->sub, buf, buf_id, sx, sy, sw, sh, now_ms());
                    deferred = 1;
                    res = SUB_PRES_MAILBOX;
                }
            } else if (rc == 1) {
                s = (c->in_use && !c->dead) ? surf_get(c, snap_sid) : NULL;
                struct surf_host h2;
                if (s && s->sub && s->sub_mapped && same_attach &&
                    find_surf_host(c, s, &h2) && h2.mapped && h2.nw && h2.win == &g_wins[nw_win_idx]) {
                    res = SUB_PRES_OK;
                    if (h2.win->stream_active && h2.win->stream_is_desktop && !h2.win->stream_culled) {
                        queue_cb_desktop_vsync_locked();
                    }
                }
            }
        } else {
            if (s->sub) sub_mailbox_discard(c, s->sub, 1);
            if (sub_culled) {
                struct wlgpu_win *sgw = wlgpu_win_ensure(&s->sub_layer);
                if (sgw) wlgpu_win_set_stream_culled(sgw, 1);
            } else if (s->sub_layer) {
                wlgpu_win_set_stream_culled(s->sub_layer, 0);
            }
            rc = present_shm_opaque_unlocked(c, &s->sub_layer, h.nw, px, py, pw, ph, z, 0.0f,
                                             buf, sx, sy, sw, sh, surf_opaque);
            int same_attach = (nw_win_idx >= 0 && g_wins[nw_win_idx].in_use &&
                               g_wins[nw_win_idx].win_id == nw_win_id &&
                               g_wins[nw_win_idx].attach_seq == snap_attach_seq);
            if (rc == 1) {
                s = (c->in_use && !c->dead) ? surf_get(c, snap_sid) : NULL;
                struct surf_host h2;
                if (s && s->sub && s->sub_mapped && same_attach &&
                    find_surf_host(c, s, &h2) && h2.mapped && h2.nw && h2.win == &g_wins[nw_win_idx]) {
                    res = SUB_PRES_OK;
                    if (h2.win->stream_active && h2.win->stream_is_desktop && !h2.win->stream_culled) {
                        queue_cb_desktop_vsync_locked();
                    }
                }
            }
        }
        if (rc == 1 && host_win_idx >= 0 && g_wins[host_win_idx].in_use &&
            g_wins[host_win_idx].win_id == host_win_id) {
            wl_hud_record_frame(&g_wins[host_win_idx], 1,
                                buf->is_dmabuf ? WL_HUD_MODE_DMABUF : WL_HUD_MODE_SC_SHM);
        }
        if (rc == 1 || rc == WLGPU_PRESENT_ABORTED) {
            if (host_win_idx >= 0 && g_wins[host_win_idx].in_use &&
                g_wins[host_win_idx].win_id == host_win_id &&
                g_wins[host_win_idx].geom_gen != snap_geom && g_wins[host_win_idx].nw) {
                g_wins[host_win_idx].needs_resync = 1;
            } else if (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use &&
                       g_popups[host_popup_idx].popup_id == host_popup_id &&
                       !g_popups[host_popup_idx].done_sent &&
                       g_popups[host_popup_idx].geom_gen != snap_geom && popup_host_nw(&g_popups[host_popup_idx])) {
                g_popups[host_popup_idx].needs_resync = 1;
            }
        }
        if (!deferred && c->in_use && !c->dead) release_buf_if_live(c, buf_id, buf);
        buf_unref(buf);
        return res;
    } else if (s->sub) {
        sub_mailbox_discard(c, s->sub, 1);
        /* Hold latest buffer until host ANativeWindow attaches (e.g. popup or unattached toplevel) */
        if (s->sub->has_cached_buf) {
            release_buf_if_live(c, s->sub->cached_buf_id, s->sub->cached_buf);
            buf_unref(s->sub->cached_buf);
        }
        buf->refs++;
        s->sub->cached_buf = buf;
        s->sub->cached_buf_id = buf_id;
        s->sub->has_cached_buf = 1;
        s->sub->has_cached = 1;
        return SUB_PRES_CACHED;
    }
    if (!deferred && c->in_use && !c->dead) release_buf_if_live(c, buf_id, buf);
    return SUB_PRES_FAILED;
}

void sub_finish_pres_commit(struct wl_client *c, struct wl_surf *s, int has_buf, enum sub_pres_rc prc,
                            uint32_t *pfb, int *pn, int *need_pres_vsync) {
    if (!c || !s) {
        pres_discard_list(c, pfb, pn);
        return;
    }
    if (has_buf) {
        switch (prc) {
        case SUB_PRES_UNMAPPED:
            pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
            pres_discard_list(c, pfb, pn);
            break;
        case SUB_PRES_MAILBOX: {
            struct surf_host h;
            if (s->sub && s->sub->mb_buf && s->sub_mapped && sub_in_committed_tree(c, s) &&
                find_surf_host(c, s, &h) && h.mapped && win_can_present_vsync(h.win)) {
                if (*pn > 0) {
                    pres_move_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n, pfb, pn);
                } else {
                    pres_discard_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n);
                }
            } else {
                if (s->sub) pres_discard_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n);
                pres_discard_list(c, pfb, pn);
            }
            break;
        }
        case SUB_PRES_CACHED:
            pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
            if (s->sub && s->sub->has_cached_buf) {
                if (*pn > 0) {
                    pres_move_list(c, s->sub->cached_pres_fb, &s->sub->cached_pres_n, pfb, pn);
                } else {
                    pres_discard_list(c, s->sub->cached_pres_fb, &s->sub->cached_pres_n);
                }
            } else {
                pres_discard_list(c, pfb, pn);
            }
            break;
        case SUB_PRES_OK: {
            struct surf_host h;
            if (s->sub_mapped && sub_in_committed_tree(c, s) &&
                find_surf_host(c, s, &h) && h.mapped && win_can_present_vsync(h.win)) {
                if (*pn > 0) {
                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, pn);
                } else {
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                }
                if (s->c_pres_n > 0 && need_pres_vsync) *need_pres_vsync = 1;
            } else {
                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                pres_discard_list(c, pfb, pn);
            }
            break;
        }
        case SUB_PRES_FAILED:
        default:
            pres_discard_list(c, pfb, pn);
            break;
        }
    } else if (*pn > 0) {
        struct surf_host h;
        if (s->sub_mapped && sub_in_committed_tree(c, s) &&
            find_surf_host(c, s, &h) && h.mapped && win_can_present_vsync(h.win)) {
            if (s->sub && s->sub->mb_buf) {
                pres_move_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n, pfb, pn);
            } else {
                pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, pn);
                if (need_pres_vsync) *need_pres_vsync = 1;
            }
        } else {
            pres_discard_list(c, pfb, pn);
        }
    }
}

void drain_sub_mailboxes(void) {
    if (g_nsub_mbs <= 0) return;
    for (int cidx = 0; cidx < MAX_CLIENTS && g_nsub_mbs > 0; cidx++) {
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) continue;
        for (uint32_t oid = 1; oid < c->objs_hi && g_nsub_mbs > 0; oid++) {
            if (!c->in_use || c->dead) break;
            if (c->objs[oid].type != OBJ_SURFACE) continue;
            struct wl_surf *s = (struct wl_surf *)c->objs[oid].ptr;
            if (!s || !s->sub || !s->sub->mb_buf) continue;
            struct wl_sub *sub = s->sub;
            struct surf_host h;
            int32_t lw = 0, lh = 0;
            if (!s->sub_mapped || !find_surf_host(c, s, &h) || !h.mapped || !h.nw ||
                !surf_log_size(s, &lw, &lh)) {
                sub_mailbox_discard(c, sub, 1);
                client_flush(c);
                continue;
            }
            uint32_t snap_sid = s->id;
            int host_win_idx = (h.root && h.root->win_idx >= 0) ? h.root->win_idx : -1;
            int host_win_id = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].win_id : 0;
            int host_popup_idx = (h.root && h.root->popup_idx >= 0) ? h.root->popup_idx : -1;
            int host_popup_id = (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].popup_id : 0;
            int nw_win_idx = (h.win && h.win->in_use) ? (int)(h.win - g_wins) : -1;
            int nw_win_id = (nw_win_idx >= 0) ? g_wins[nw_win_idx].win_id : 0;
            uint32_t snap_attach_seq = (nw_win_idx >= 0) ? g_wins[nw_win_idx].attach_seq : 0;
            uint32_t snap_geom = (host_win_idx >= 0 && g_wins[host_win_idx].in_use) ? g_wins[host_win_idx].geom_gen
                               : ((host_popup_idx >= 0 && g_popups[host_popup_idx].in_use) ? g_popups[host_popup_idx].geom_gen : 0);

            int32_t px = log_to_phys(h.ox, h.s120);
            int32_t py = log_to_phys(h.oy, h.s120);
            int32_t pw = log_to_phys(lw, h.s120); if (pw < 1) pw = 1;
            int32_t ph = log_to_phys(lh, h.s120); if (ph < 1) ph = 1;
            win_rect_v2d(h.win, &px, &py, &pw, &ph);
            px += h.disp_ox;
            py += h.disp_oy;
            int32_t z = (sub->z_order != 0) ? sub->z_order : h.base_z;
            int sub_culled = (h.win && h.win->stream_active && h.win->stream_culled) ? 1 : 0;

            /* Pop under g_lock so concurrent detach/destroy cannot double-release. */
            struct shm_buf *mb = sub->mb_buf;
            uint32_t mb_id = sub->mb_buf_id;
            int32_t sx = sub->mb_sx, sy = sub->mb_sy, sw = sub->mb_sw, sh = sub->mb_sh;
            uint32_t ts_ms = sub->mb_ts_ms;
            uint32_t age = (uint32_t)(now_ms() - ts_ms);
            uint32_t mb_pfb[MAX_PRES_FBS];
            int mb_pn = 0;
            pres_take_list(mb_pfb, &mb_pn, sub->mb_pres_fb, &sub->mb_pres_n);
            sub->mb_buf = NULL;
            sub->mb_buf_id = 0;
            sub->mb_sx = sub->mb_sy = sub->mb_sw = sub->mb_sh = 0;
            sub->mb_ts_ms = 0;
            if (g_nsub_mbs > 0) g_nsub_mbs--;

            struct dmabuf_present_req req = {
                .c = c, .cidx = cidx, .layer = &s->sub_layer, .nw = h.nw,
                .buf = mb, .buf_id = mb_id,
                .dx = px, .dy = py, .dw = pw, .dh = ph,
                .z_order = z, .hz = win_target_refresh_hz(h.win),
                .opaque_override = surf_is_fully_opaque(s),
                .sx = sx, .sy = sy, .sw = sw, .sh = sh,
                .nonblock = (age < 500U), .max_busy = 3,
                .flush_on_release = 1, .skip_release_on_busy = 1,
                .stream_culled = sub_culled,
                .live_win_idx = -1, .live_popup_idx = -1,
            };
            int rc = present_dmabuf_unlocked(&req);

            c = &g_clients[cidx];
            s = (c->in_use && !c->dead) ? surf_get(c, snap_sid) : NULL;
            int same_attach = (nw_win_idx >= 0 && g_wins[nw_win_idx].in_use &&
                               g_wins[nw_win_idx].win_id == nw_win_id &&
                               g_wins[nw_win_idx].attach_seq == snap_attach_seq);
            if (rc == WLGPU_PRESENT_BUSY) {
                struct surf_host h2;
                if (s && s->sub && s->sub_mapped && !s->sub->mb_buf && same_attach &&
                    find_surf_host(c, s, &h2) && h2.mapped && h2.nw && h2.win == &g_wins[nw_win_idx]) {
                    s->sub->mb_buf = mb;
                    s->sub->mb_buf_id = mb_id;
                    s->sub->mb_sx = sx; s->sub->mb_sy = sy;
                    s->sub->mb_sw = sw; s->sub->mb_sh = sh;
                    s->sub->mb_ts_ms = ts_ms;
                    if (mb_pn > 0) {
                        if (sub_in_committed_tree(c, s) && win_can_present_vsync(h2.win)) {
                            pres_move_list(c, s->sub->mb_pres_fb, &s->sub->mb_pres_n, mb_pfb, &mb_pn);
                        } else {
                            pres_discard_list(c, mb_pfb, &mb_pn);
                            client_flush(c);
                        }
                    }
                    g_nsub_mbs++;
                    continue;
                }
                pres_discard_list(c, mb_pfb, &mb_pn);
                if (c->in_use && !c->dead) {
                    release_buf_if_live(c, mb_id, mb);
                    client_flush(c);
                }
                buf_unref(mb);
                continue;
            }
            if (rc == 1 && same_attach) {
                if (host_win_idx >= 0 && g_wins[host_win_idx].in_use &&
                    g_wins[host_win_idx].win_id == host_win_id) {
                    wl_hud_record_frame(&g_wins[host_win_idx], 1, WL_HUD_MODE_DMABUF);
                    if (g_wins[host_win_idx].stream_active &&
                        g_wins[host_win_idx].stream_is_desktop &&
                        !g_wins[host_win_idx].stream_culled) {
                        queue_cb_desktop_vsync_locked();
                    }
                }
                struct surf_host h2;
                if (s && s->sub && s->sub_mapped && sub_in_committed_tree(c, s) &&
                    find_surf_host(c, s, &h2) && h2.mapped && win_can_present_vsync(h2.win)) {
                    int prev_pres = s->c_pres_n;
                    if (mb_pn > 0) {
                        pres_move_list(c, s->c_pres_fb, &s->c_pres_n, mb_pfb, &mb_pn);
                    } else {
                        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    }
                    if (s->c_pres_n > 0) win_request_vsync_locked(h2.win);
                    if (prev_pres > 0) client_flush(c);
                } else {
                    int had_pres = (mb_pn > 0) || (s && s->c_pres_n > 0);
                    if (s) pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    pres_discard_list(c, mb_pfb, &mb_pn);
                    if (had_pres && c->in_use && !c->dead) client_flush(c);
                }
            } else {
                int had_mb_pres = (mb_pn > 0);
                pres_discard_list(c, mb_pfb, &mb_pn);
                if (had_mb_pres && c->in_use && !c->dead) client_flush(c);
            }
            if (rc == 1 || rc == WLGPU_PRESENT_ABORTED) {
                if (host_win_idx >= 0 && g_wins[host_win_idx].in_use &&
                    g_wins[host_win_idx].win_id == host_win_id &&
                    g_wins[host_win_idx].geom_gen != snap_geom && g_wins[host_win_idx].nw) {
                    g_wins[host_win_idx].needs_resync = 1;
                } else if (host_popup_idx >= 0 && g_popups[host_popup_idx].in_use &&
                           g_popups[host_popup_idx].popup_id == host_popup_id &&
                           !g_popups[host_popup_idx].done_sent &&
                           g_popups[host_popup_idx].geom_gen != snap_geom && popup_host_nw(&g_popups[host_popup_idx])) {
                    g_popups[host_popup_idx].needs_resync = 1;
                }
            }
            buf_unref(mb);
        }
    }
}

static void flush_sync_child_caches(struct wl_client *c, int cidx, struct wl_surf *s,
                                    int *need_geom, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    uint32_t snap_sid = s->id;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_sync_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            if (need_geom) *need_geom = 1;
        } else {
            flush_sync_child_caches(c, cidx, cs, need_geom, depth + 1);
        }
        if (!c->in_use || c->dead) return;
        s = surf_get(c, snap_sid);
        if (!s) return;
    }
}

static void flush_desync_child_caches_rec(struct wl_client *c, int cidx, struct wl_surf *s,
                                          int *need_geom, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    uint32_t snap_sid = s->id;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub || cs->sub->sync) continue;
        if (cs->sub->has_sync_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            if (need_geom) *need_geom = 1;
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            cs = surf_get(c, cid);
            if (!cs || !cs->sub || cs->sub->sync) continue;
        }
        flush_desync_child_caches_rec(c, cidx, cs, need_geom, depth + 1);
        if (!c->in_use || c->dead) return;
        s = surf_get(c, snap_sid);
        if (!s) return;
    }
}

void flush_desync_child_caches(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    uint32_t snap_sid = s->id;
    int need_geom = 0;
    flush_desync_child_caches_rec(c, cidx, s, &need_geom, depth);
    if (need_geom && c->in_use && !c->dead) {
        s = surf_get(c, snap_sid);
        if (s) {
            struct surf_host h;
            if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
        }
    }
}

void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    uint32_t snap_sid = s->id;
    int need_restack = 0, need_geom = 0;
    if (s->stack_dirty) {
        slist_copy(&s->c_stack, &s->p_stack);
        s->stack_dirty = 0;
        need_restack = 1;
    }
    if (need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 1);
        if (!c->in_use || c->dead) return;
        s = surf_get(c, snap_sid);
        if (!s) return;
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_p_pos) {
            cs->sub->c_x = cs->sub->p_x;
            cs->sub->c_y = cs->sub->p_y;
            cs->sub->has_p_pos = 0;
            need_geom = 1;
        }
        if (cs->sub->has_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            need_geom = 1;
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
        } else if (sub_is_eff_sync(c, cs)) {
            flush_sync_child_caches(c, cidx, cs, &need_geom, depth + 1);
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
        }
    }
    if (need_geom || need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

static void collect_stream_emit_surf(struct wl_surf *s, struct wl_surf *root,
                                     const struct wl_win *w, int32_t s120,
                                     struct wlgpu_win *root_gw,
                                     int32_t disp_ox, int32_t disp_oy,
                                     int32_t cur_ox, int32_t cur_oy,
                                     int32_t root_dx, int32_t root_dy, int32_t root_dw, int32_t root_dh,
                                     int is_popup, int win_first_layer,
                                     struct wlgpu_stream_layer *out, int *n, int cap) {
    if (!s || *n >= cap) return;
    struct wlgpu_win *gw = NULL;
    int32_t dx = 0, dy = 0, dw = 0, dh = 0;
    int opaque = 0;
    if (s == root) {
        if (!root_gw) return;
        gw = root_gw;
        dx = root_dx; dy = root_dy; dw = root_dw; dh = root_dh;
        opaque = (!is_popup && !w->stream_is_desktop && (*n == win_first_layer)) ? 1 : 0;
    } else if (s->sub) {
        if (!s->sub_layer) return;
        int32_t lw = 0, lh = 0;
        if (!surf_log_size(s, &lw, &lh)) return;
        int32_t px = log_to_phys(cur_ox, s120);
        int32_t py = log_to_phys(cur_oy, s120);
        int32_t pw = log_to_phys(lw, s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, s120); if (ph < 1) ph = 1;
        win_rect_v2d(w, &px, &py, &pw, &ph);
        gw = s->sub_layer;
        dx = px + disp_ox; dy = py + disp_oy; dw = pw; dh = ph;
        opaque = 0;
    } else {
        return;
    }
    if (dw <= 0 || dh <= 0) return;
    wlgpu_win_ref(gw);
    out[(*n)++] = (struct wlgpu_stream_layer){
        .gw = gw,
        .tile_x = w->stream_tile_x,
        .tile_y = w->stream_tile_y,
        .tile_w = w->stream_tile_w,
        .tile_h = w->stream_tile_h,
        .dst_x = w->stream_tile_x + dx,
        .dst_y = w->stream_tile_y + dy,
        .dst_w = dw,
        .dst_h = dh,
        .opaque = opaque,
    };
}

static void collect_stream_tree_rec(struct wl_client *c, struct wl_surf *s, struct wl_surf *root,
                                    const struct wl_win *w, int32_t s120,
                                    struct wlgpu_win *root_gw,
                                    int32_t disp_ox, int32_t disp_oy,
                                    int32_t ox, int32_t oy, int parent_vis,
                                    int32_t root_dx, int32_t root_dy, int32_t root_dw, int32_t root_dh,
                                    int is_popup, int win_first_layer,
                                    struct wlgpu_stream_layer *out, int *n, int cap, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH || *n >= cap) return;
    int32_t cur_ox = ox;
    int32_t cur_oy = oy;
    int vis = parent_vis;
    if (s->sub) {
        cur_ox += s->sub->c_x;
        cur_oy += s->sub->c_y;
        vis = parent_vis && s->sub_mapped;
    }
    if (!vis) return;
    if (s->c_stack.n == 0) {
        collect_stream_emit_surf(s, root, w, s120, root_gw, disp_ox, disp_oy,
                                 cur_ox, cur_oy, root_dx, root_dy, root_dw, root_dh,
                                 is_popup, win_first_layer, out, n, cap);
        return;
    }
    for (int i = 0; i < s->c_stack.n && *n < cap; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) {
            collect_stream_emit_surf(s, root, w, s120, root_gw, disp_ox, disp_oy,
                                     cur_ox, cur_oy, root_dx, root_dy, root_dw, root_dh,
                                     is_popup, win_first_layer, out, n, cap);
        } else {
            collect_stream_tree_rec(c, surf_get(c, cid), root, w, s120, root_gw,
                                    disp_ox, disp_oy, cur_ox, cur_oy, vis,
                                    root_dx, root_dy, root_dw, root_dh,
                                    is_popup, win_first_layer, out, n, cap, depth + 1);
        }
    }
}

void collect_stream_surf_tree_locked(struct wl_client *c, struct wl_surf *root,
                                     const struct wl_win *w, struct wlgpu_win *root_gw,
                                     int32_t disp_ox, int32_t disp_oy,
                                     int32_t root_dx, int32_t root_dy, int32_t root_dw, int32_t root_dh,
                                     int is_popup, int win_first_layer,
                                     struct wlgpu_stream_layer *out, int *n, int cap) {
    if (!c || !root || !w || !out || !n || *n >= cap) return;
    int32_t s120 = win_eff_scale120(c, w);
    collect_stream_tree_rec(c, root, root, w, s120, root_gw,
                            disp_ox, disp_oy, -root->c_gx, -root->c_gy, 1,
                            root_dx, root_dy, root_dw, root_dh,
                            is_popup, win_first_layer, out, n, cap, 0);
}

/* --- Desktop compositor layer tree collection (never hardcodes opaque=1; supports CSD crop) --- */

static void collect_desktop_emit_surf(struct wl_surf *s, struct wl_surf *root,
                                      const struct wl_win *w, int32_t s120,
                                      struct wlgpu_win *root_gw,
                                      int32_t disp_ox, int32_t disp_oy,
                                      int32_t cur_ox, int32_t cur_oy,
                                      float base_x, float base_y, float scale_x, float scale_y,
                                      float root_dst_x, float root_dst_y, float root_dst_w, float root_dst_h,
                                      int is_popup, const struct wlgpu_comp_layer *tmpl,
                                      struct wlgpu_comp_layer *out, int *n, int cap) {
    if (!s || *n >= cap) return;
    struct wlgpu_comp_layer L = *tmpl;
    L.kind = WLGPU_LAYER_WAYLAND_AHB;
    L.opaque = 0; /* Never hardcode opaque=1 in Desktop mode; let real slot_opaque decide. */
    L.tex_id = 0;

    if (s == root) {
        if (!root_gw) return;
        L.gw = root_gw;
        L.dst_x = root_dst_x;
        L.dst_y = root_dst_y;
        L.dst_w = root_dst_w;
        L.dst_h = root_dst_h;
        if (is_popup) {
            L.border_width = 0.0f;
            L.corner_radius = 0.0f;
            L.flags &= (uint16_t)~(WLGPU_LAYER_FLAG_UV_CROP | WLGPU_LAYER_FLAG_CSD_CROP |
                                   WLGPU_LAYER_FLAG_FORCE_OPAQUE);
        } else {
            L.flags &= (uint16_t)~WLGPU_LAYER_FLAG_FORCE_OPAQUE;
            int do_csd_crop = ((tmpl->flags & WLGPU_LAYER_FLAG_CSD_CROP) != 0) ||
                              ((w->wm_states & WL_DESK_STATE_CSD_CROP) != 0);
            if (do_csd_crop && root->c_gw > 0 && root->c_gh > 0) {
                int32_t lw = 0, lh = 0;
                if (surf_log_size(root, &lw, &lh) && lw > 0 && lh > 0 &&
                    (root->c_gx != 0 || root->c_gy != 0 || root->c_gw != lw || root->c_gh != lh)) {
                    float cu0 = (float)root->c_gx / (float)lw;
                    float cv0 = (float)root->c_gy / (float)lh;
                    float cu1 = (float)(root->c_gx + root->c_gw) / (float)lw;
                    float cv1 = (float)(root->c_gy + root->c_gh) / (float)lh;
                    if (cu0 < 0.0f) cu0 = 0.0f;
                    if (cv0 < 0.0f) cv0 = 0.0f;
                    if (cu1 > 1.0f) cu1 = 1.0f;
                    if (cv1 > 1.0f) cv1 = 1.0f;
                    if (cu1 > cu0 + 1e-4f && cv1 > cv0 + 1e-4f) {
                        if (L.flags & WLGPU_LAYER_FLAG_UV_CROP) {
                            float su = cu1 - cu0;
                            float sv = cv1 - cv0;
                            L.uv_u0 = cu0 + L.uv_u0 * su;
                            L.uv_v0 = cv0 + L.uv_v0 * sv;
                            L.uv_u1 = cu0 + L.uv_u1 * su;
                            L.uv_v1 = cv0 + L.uv_v1 * sv;
                        } else {
                            L.uv_u0 = cu0;
                            L.uv_v0 = cv0;
                            L.uv_u1 = cu1;
                            L.uv_v1 = cv1;
                            L.flags |= WLGPU_LAYER_FLAG_UV_CROP;
                        }
                    }
                }
            }
        }
    } else if (s->sub) {
        if (!s->sub_layer) return;
        int32_t lw = 0, lh = 0;
        if (!surf_log_size(s, &lw, &lh)) return;
        int32_t px = log_to_phys(cur_ox, s120);
        int32_t py = log_to_phys(cur_oy, s120);
        int32_t pw = log_to_phys(lw, s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, s120); if (ph < 1) ph = 1;
        win_rect_v2d(w, &px, &py, &pw, &ph);
        px += disp_ox;
        py += disp_oy;
        L.gw = s->sub_layer;
        L.dst_x = base_x + (float)px * scale_x;
        L.dst_y = base_y + (float)py * scale_y;
        L.dst_w = (float)pw * scale_x;
        L.dst_h = (float)ph * scale_y;
        L.border_width = 0.0f;
        L.corner_radius = 0.0f;
        L.uv_u0 = 0.0f; L.uv_v0 = 0.0f; L.uv_u1 = 1.0f; L.uv_v1 = 1.0f;
        L.flags &= (uint16_t)~(WLGPU_LAYER_FLAG_UV_CROP | WLGPU_LAYER_FLAG_CSD_CROP |
                               WLGPU_LAYER_FLAG_CLIP_ROUNDED | WLGPU_LAYER_FLAG_FORCE_OPAQUE);
    } else {
        return;
    }

    if (!(L.dst_w > 0.0f && L.dst_h > 0.0f)) return;
    wlgpu_win_ref(L.gw);
    out[(*n)++] = L;
}

static void collect_desktop_tree_rec(struct wl_client *c, struct wl_surf *s, struct wl_surf *root,
                                     const struct wl_win *w, int32_t s120,
                                     struct wlgpu_win *root_gw,
                                     int32_t disp_ox, int32_t disp_oy,
                                     int32_t ox, int32_t oy, int parent_vis,
                                     float base_x, float base_y, float scale_x, float scale_y,
                                     float root_dst_x, float root_dst_y, float root_dst_w, float root_dst_h,
                                     int is_popup, const struct wlgpu_comp_layer *tmpl,
                                     struct wlgpu_comp_layer *out, int *n, int cap, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH || *n >= cap) return;
    int32_t cur_ox = ox;
    int32_t cur_oy = oy;
    int vis = parent_vis;
    if (s->sub) {
        cur_ox += s->sub->c_x;
        cur_oy += s->sub->c_y;
        vis = parent_vis && s->sub_mapped;
    }
    if (!vis) return;
    if (s->c_stack.n == 0) {
        collect_desktop_emit_surf(s, root, w, s120, root_gw, disp_ox, disp_oy,
                                  cur_ox, cur_oy, base_x, base_y, scale_x, scale_y,
                                  root_dst_x, root_dst_y, root_dst_w, root_dst_h,
                                  is_popup, tmpl, out, n, cap);
        return;
    }
    for (int i = 0; i < s->c_stack.n && *n < cap; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) {
            collect_desktop_emit_surf(s, root, w, s120, root_gw, disp_ox, disp_oy,
                                      cur_ox, cur_oy, base_x, base_y, scale_x, scale_y,
                                      root_dst_x, root_dst_y, root_dst_w, root_dst_h,
                                      is_popup, tmpl, out, n, cap);
        } else {
            collect_desktop_tree_rec(c, surf_get(c, cid), root, w, s120, root_gw,
                                     disp_ox, disp_oy, cur_ox, cur_oy, vis,
                                     base_x, base_y, scale_x, scale_y,
                                     root_dst_x, root_dst_y, root_dst_w, root_dst_h,
                                     is_popup, tmpl, out, n, cap, depth + 1);
        }
    }
}

void collect_desktop_win_layers_locked(struct wl_client *c, struct wl_surf *root,
                                       const struct wl_win *w, struct wlgpu_win *root_gw,
                                       const struct wlgpu_comp_layer *tmpl,
                                       int32_t canvas_w, int32_t canvas_h,
                                       struct wlgpu_comp_layer *out, int *n, int cap) {
    (void)canvas_w; (void)canvas_h;
    if (!c || !root || !w || !tmpl || !out || !n || *n >= cap) return;
    int32_t s120 = win_eff_scale120(c, w);
    float ref_w = 0.0f, ref_h = 0.0f;
    if (root->c_gw > 0 && root->c_gh > 0) {
        ref_w = (float)win_v2d_x(w, log_to_phys(root->c_gw, s120));
        ref_h = (float)win_v2d_y(w, log_to_phys(root->c_gh, s120));
    } else if (w->phys_w > 0 && w->phys_h > 0) {
        ref_w = (float)(w->disp_w > 0 ? w->disp_w : w->phys_w);
        ref_h = (float)(w->disp_h > 0 ? w->disp_h : w->phys_h);
    }
    float sx = (ref_w > 0.5f) ? (tmpl->dst_w / ref_w) : 1.0f;
    float sy = (ref_h > 0.5f) ? (tmpl->dst_h / ref_h) : 1.0f;
    collect_desktop_tree_rec(c, root, root, w, s120, root_gw,
                             0, 0, -root->c_gx, -root->c_gy, 1,
                             tmpl->dst_x, tmpl->dst_y, sx, sy,
                             tmpl->dst_x, tmpl->dst_y, tmpl->dst_w, tmpl->dst_h,
                             0, tmpl, out, n, cap, 0);
}

void collect_desktop_popups_locked(struct wl_client *c, const struct wl_win *w,
                                   int popup_id_filter, float anchor_x, float anchor_y,
                                   float scale_x, float scale_y,
                                   const struct wlgpu_comp_layer *tmpl,
                                   int32_t canvas_w, int32_t canvas_h,
                                   struct wlgpu_comp_layer *out, int *n, int cap) {
    (void)canvas_w; (void)canvas_h;
    if (!c || !w || !w->in_use || !tmpl || !out || !n || *n >= cap) return;
    int wi = (int)(w - g_wins);
    if (wi < 0 || wi >= MAX_WINS) return;
    if (!(scale_x > 0.0f)) scale_x = 1.0f;
    if (!(scale_y > 0.0f)) scale_y = 1.0f;

    int plist[MAX_POPUPS];
    int np = 0;
    for (int pi = 0; pi < MAX_POPUPS; pi++) {
        struct wl_popup *p = &g_popups[pi];
        if (!p->in_use || p->win_idx != wi || !p->mapped || p->done_sent) continue;
        if (popup_id_filter > 0 && p->popup_id != popup_id_filter) continue;
        plist[np++] = pi;
    }
    for (int i = 0; i < np; i++) {
        for (int j = i + 1; j < np; j++) {
            if (g_popups[plist[j]].order < g_popups[plist[i]].order) {
                int tmp = plist[i];
                plist[i] = plist[j];
                plist[j] = tmp;
            }
        }
    }
    int32_t s120 = win_eff_scale120(c, w);
    for (int i = 0; i < np && *n < cap; i++) {
        struct wl_popup *p = &g_popups[plist[i]];
        struct wl_surf *ps = surf_get(c, p->surf_id);
        if (!ps) continue;
        int32_t pdx = 0, pdy = 0, pdw = 0, pdh = 0;
        popup_root_disp_rect(w, p, ps, s120, &pdx, &pdy, &pdw, &pdh);
        float rx = anchor_x + (float)pdx * scale_x;
        float ry = anchor_y + (float)pdy * scale_y;
        float rw = (float)pdw * scale_x;
        float rh = (float)pdh * scale_y;
        collect_desktop_tree_rec(c, ps, ps, w, s120, p->gpu,
                                 p->phys_x, p->phys_y, -ps->c_gx, -ps->c_gy, 1,
                                 anchor_x, anchor_y, scale_x, scale_y,
                                 rx, ry, rw, rh,
                                 1, tmpl, out, n, cap, 0);
    }
}

void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!c || !c->in_use || c->dead || !s || depth >= MAX_SUB_DEPTH) return;
    struct wl_sub *sub = s->sub;
    if (!sub || !sub->has_cached) return;
    uint32_t snap_sid = s->id;
    if (sub->has_cached_src) {
        s->c_sx = sub->ch_sx; s->c_sy = sub->ch_sy; s->c_sw = sub->ch_sw; s->c_sh = sub->ch_sh;
        sub->has_cached_src = 0;
    }
    int dst_changed = 0;
    if (sub->has_cached_dst) {
        s->c_dw = sub->ch_dw; s->c_dh = sub->ch_dh;
        sub->has_cached_dst = 0;
        dst_changed = 1;
    }
    if (sub->has_cached_scale) {
        s->scale = sub->ch_scale;
        sub->has_cached_scale = 0;
        dst_changed = 1;
    }
    if (sub->has_cached_input) {
        s->c_input_empty = sub->ch_input_empty;
        sub->has_cached_input = 0;
    }
    if (sub->has_cached_opaque) {
        s->c_opaque_reg = sub->ch_opaque_reg;
        sub->has_cached_opaque = 0;
    }
    ptr_constraints_on_surface_commit(c, s->id);
    int was_sync_cached = sub->has_sync_cached;
    int has_buf = sub->has_cached_buf;
    struct shm_buf *buf = sub->cached_buf;
    uint32_t buf_id = sub->cached_buf_id;
    sub->has_cached_buf = 0;
    sub->cached_buf = NULL;
    sub->cached_buf_id = 0;
    uint32_t fcbs[WL_MAX_FRAME_CBS];
    int fcb_n = 0;
    frame_cb_take_list(fcbs, &fcb_n, sub->cached_frame_cbs, &sub->cached_frame_cb_n);
    uint32_t pfb[MAX_PRES_FBS];
    int pn = 0;
    pres_take_list(pfb, &pn, sub->cached_pres_fb, &sub->cached_pres_n);
    sub->has_cached = 0;
    sub->has_sync_cached = 0;

    enum sub_pres_rc prc = SUB_PRES_FAILED;
    if (has_buf) {
        prc = present_sub_buffer(c, cidx, s, buf, buf_id);
        buf_unref(buf);
    } else if (dst_changed) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
    if (!c->in_use || c->dead) {
        pres_discard_list(c, pfb, &pn);
        return;
    }
    s = surf_get(c, snap_sid);
    if (!s) {
        pres_discard_list(c, pfb, &pn);
        frame_cb_delete_list(c, fcbs, &fcb_n);
        return;
    }
    int need_vsync = 0;
    sub_finish_pres_commit(c, s, has_buf, prc, pfb, &pn, &need_vsync);
    if (fcb_n > 0) {
        frame_cb_append_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n, fcbs, &fcb_n);
        need_vsync = 1;
    }
    if (need_vsync) {
        struct surf_host h;
        if (find_surf_host(c, s, &h) && h.nw && h.win && h.win->in_use) win_request_vsync_locked(h.win);
    }
    if (was_sync_cached) {
        commit_child_subsurfaces(c, cidx, s, depth + 1);
    }
}
