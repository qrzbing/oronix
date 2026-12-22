#include "wlbridge_priv.h"

/* --- Subsurface helpers --- */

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

static void sync_sub_geometries_rec(struct wl_client *c, struct wl_surf *s, const struct surf_host *rh,
                                    int32_t ox, int32_t oy, int parent_vis, int send_scale, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    int vis = parent_vis;
    if (s->sub) {
        ox += s->sub->c_x;
        oy += s->sub->c_y;
        vis = parent_vis && s->sub_mapped;
        if (send_scale) send_frac_scale(c, s);
        int32_t lw = 0, lh = 0;
        if (vis && rh->nw && surf_log_size(s, &lw, &lh)) {
            int32_t px = log_to_phys(ox, rh->s120);
            int32_t py = log_to_phys(oy, rh->s120);
            int32_t pw = log_to_phys(lw, rh->s120); if (pw < 1) pw = 1;
            int32_t ph = log_to_phys(lh, rh->s120); if (ph < 1) ph = 1;
            win_rect_v2d(rh->win, &px, &py, &pw, &ph);
            wlgpu_win_set_rect(s->sub_layer, rh->nw, px, py, pw, ph, s->sub->z_order, 1);
        } else if (s->sub_layer) {
            wlgpu_win_set_rect(s->sub_layer, rh->nw, 0, 0, 0, 0, s->sub->z_order, 0);
        }
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        sync_sub_geometries_rec(c, surf_get(c, cid), rh, ox, oy, vis, send_scale, depth + 1);
    }
}

void restack_and_sync_tree(struct wl_client *c, struct wl_surf *root, int send_scale) {
    if (!root) return;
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
    if (root->win_idx >= 0) {
        struct wl_win *w = &g_wins[root->win_idx];
        int32_t dx, dy, dw, dh;
        if (w->gpu && w->nw && win_root_disp_rect(c, w, root, &dx, &dy, &dw, &dh)) {
            wlgpu_win_set_rect(w->gpu, w->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 1);
        }
    } else if (root->popup_idx >= 0) {
        struct wl_popup *p = &g_popups[root->popup_idx];
        int32_t dx, dy, dw, dh;
        if (p->gpu && p->nw && popup_root_disp_rect(h.win, p, root, h.s120, &dx, &dy, &dw, &dh)) {
            wlgpu_win_set_rect(p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 1);
        }
    }
    sync_sub_geometries_rec(c, root, &h, -root->c_gx, -root->c_gy, h.mapped && h.nw != NULL, send_scale, 0);
}

void detach_sub_tree(struct wl_client *c, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub_layer) wlgpu_win_detach(cs->sub_layer);
            detach_sub_tree(c, cs, depth + 1);
        }
    }
}

void flush_attached_subs(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (!cs || !cs->sub) continue;
        if (cs->sub->has_cached && (!cs->sub->sync || cs->sub->has_cached_buf)) {
            apply_sub_cached(c, cidx, cs, depth + 1);
        } else {
            flush_attached_subs(c, cidx, cs, depth + 1);
        }
    }
}

void fire_tree_frames(struct wl_client *c, struct wl_surf *s, uint32_t time_ms, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    if (s->committed_frame_cb) {
        uint32_t cb = s->committed_frame_cb;
        s->committed_frame_cb = 0;
        send_callback_done(c, cb, time_ms);
    }
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid != s->id) fire_tree_frames(c, surf_get(c, cid), time_ms, depth + 1);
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
    if (sub->cached_frame_cb) {
        if (c && c->in_use && !c->dead) send_callback_done(c, sub->cached_frame_cb, now_ms());
        sub->cached_frame_cb = 0;
    }
    sub->has_cached = sub->has_cached_src = sub->has_cached_dst = sub->has_cached_scale = sub->has_cached_input = 0;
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
        wlgpu_win_destroy(&s->sub_layer);
        detach_sub_tree(c, s, 0);
        s->sub = NULL;
        s->has_role = 0;
        s->sub_mapped = 0;
        if (c->focused_ptr_surf == s->id) {
            send_pointer_leave(c, s->id);
            c->focused_ptr_surf = 0;
        }
        dnd_on_surface_destroy((int)(c - g_clients), s->id, !c->dead);
    }
    sub_free_cached(c, sub);
    free(sub);
    if (ps) {
        struct surf_host h;
        if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

void present_sub_buffer(struct wl_client *c, int cidx, struct wl_surf *s,
                        struct shm_buf *buf, uint32_t buf_id) {
    int deferred = 0;
    if (!buf) {
        s->sub_mapped = 0;
        s->c_bw = s->c_bh = 0;
        if (s->sub_layer) wlgpu_win_set_rect(s->sub_layer, NULL, 0, 0, 0, 0, s->sub->z_order, 0);
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
        return;
    }
    s->c_bw = buf->w;
    s->c_bh = buf->h;
    s->sub_mapped = 1;
    struct surf_host h;
    int32_t lw = 0, lh = 0;
    if (find_surf_host(c, s, &h) && h.mapped && h.nw && surf_log_size(s, &lw, &lh)) {
        int32_t px = log_to_phys(h.ox, h.s120);
        int32_t py = log_to_phys(h.oy, h.s120);
        int32_t pw = log_to_phys(lw, h.s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, h.s120); if (ph < 1) ph = 1;
        win_rect_v2d(h.win, &px, &py, &pw, &ph);
        ANativeWindow_acquire(h.nw);
        if (buf->is_dmabuf) {
            int done_fd = -1;
            float hz = (float)g_disp_refresh_mhz / 1000.0f;
            wlgpu_present_rect(&s->sub_layer, h.nw, px, py, pw, ph, s->sub->z_order, hz,
                               s->c_sx, s->c_sy, s->c_sw, s->c_sh, buf->gpu, &done_fd);
            if (done_fd >= 0) deferred = add_pending_rel(done_fd, cidx, buf_id, buf);
        } else {
            present_shm_layer(c, &s->sub_layer, h.nw, px, py, pw, ph, s->sub->z_order, 0.0f,
                              buf, s->c_sx, s->c_sy, s->c_sw, s->c_sh, 0);
        }
        ANativeWindow_release(h.nw);
    } else if (s->sub) {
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
        return;
    }
    if (!deferred) release_buf_if_live(c, buf_id, buf);
}

void commit_child_subsurfaces(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return;
    int need_restack = 0, need_geom = 0;
    if (s->stack_dirty) {
        slist_copy(&s->c_stack, &s->p_stack);
        s->stack_dirty = 0;
        need_restack = 1;
    }
    if (need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 1);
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
        if (cs->sub->sync && cs->sub->has_cached) {
            apply_sub_cached(c, cidx, cs, depth + 1);
            need_geom = 1;
        }
    }
    if (need_geom || need_restack) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
}

void apply_sub_cached(struct wl_client *c, int cidx, struct wl_surf *s, int depth) {
    struct wl_sub *sub = s->sub;
    if (!sub || !sub->has_cached || depth >= MAX_SUB_DEPTH) return;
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
    ptr_constraints_on_surface_commit(c, s->id);
    int has_buf = sub->has_cached_buf;
    struct shm_buf *buf = sub->cached_buf;
    uint32_t buf_id = sub->cached_buf_id;
    sub->has_cached_buf = 0;
    sub->cached_buf = NULL;
    sub->cached_buf_id = 0;
    uint32_t fcb = sub->cached_frame_cb;
    sub->cached_frame_cb = 0;
    sub->has_cached = 0;

    if (has_buf) {
        present_sub_buffer(c, cidx, s, buf, buf_id);
        buf_unref(buf);
    } else if (dst_changed) {
        struct surf_host h;
        if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
    }
    if (fcb) {
        if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
        s->committed_frame_cb = fcb;
        struct surf_host h;
        if (find_surf_host(c, s, &h) && h.nw && h.win_id > 0) queue_cb(CB_VSYNC, h.win_id, NULL, NULL);
    }
    commit_child_subsurfaces(c, cidx, s, depth + 1);
}
