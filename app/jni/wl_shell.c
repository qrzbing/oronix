#include "wlbridge_priv.h"

/* --- Window & popup helpers --- */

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

static int popup_root_disp_rect(const struct wl_win *w, const struct wl_popup *p,
                                const struct wl_surf *ps, int32_t s120,
                                int32_t *dx, int32_t *dy, int32_t *dw, int32_t *dh) {
    int32_t vw = log_to_phys(p->log_w, s120); if (vw < 1) vw = 1;
    int32_t vh = log_to_phys(p->log_h, s120); if (vh < 1) vh = 1;
    if (ps && root_phys_rect(ps, s120, vw, vh, dx, dy, dw, dh)) {
        win_rect_v2d(w, dx, dy, dw, dh);
        return 1;
    }
    *dx = 0; *dy = 0; *dw = p->phys_w; *dh = p->phys_h;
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
            struct wl_win *w = &g_wins[p->win_idx];
            h->root = cur; h->win = w->in_use ? w : NULL; h->nw = p->nw;
            h->raw_s120 = (w->in_use && w->scale120 > 0) ? w->scale120 : g_disp_scale120;
            h->s120 = win_eff_scale120(c, w->in_use ? w : NULL);
            h->win_id = w->in_use ? w->win_id : 0; h->ox = ox - cur->c_gx; h->oy = oy - cur->c_gy;
            h->base_z = wlgpu_has_sc() ? DMABUF_BASE_Z : 0; h->mapped = p->mapped && !p->done_sent;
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
    int32_t raw_s120 = find_surf_host(c, s, &h) ? h.raw_s120 : g_disp_scale120;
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

/* --- Popup positioning & lifecycle --- */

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

static int32_t axis_overflow(int32_t p, int32_t sz, int32_t lim) {
    int32_t lo = p < 0 ? -p : 0;
    int32_t hi = (p + sz > lim) ? (p + sz - lim) : 0;
    return lo + hi;
}

static void place_axis(int32_t a, int32_t aw, int32_t sz, int32_t off,
                       uint32_t anchor, uint32_t gravity, uint32_t ca,
                       int32_t parent_off, int32_t lim, int horiz,
                       int32_t *out_abs, int32_t *out_sz) {
    if (sz < 1) sz = 1;
    int32_t pos = parent_off + gravity_pt(anchor_pt(a, aw, anchor, horiz), sz, gravity, horiz) + off;
    uint32_t slide_bit = horiz ? 1U : 2U;
    uint32_t flip_bit = horiz ? 4U : 8U;
    uint32_t resize_bit = horiz ? 16U : 32U;
    if (axis_overflow(pos, sz, lim) > 0 && (ca & flip_bit)) {
        uint32_t fa = flip_edge(anchor, horiz), fg = flip_edge(gravity, horiz);
        int32_t fpos = parent_off + gravity_pt(anchor_pt(a, aw, fa, horiz), sz, fg, horiz) - off;
        if (axis_overflow(fpos, sz, lim) < axis_overflow(pos, sz, lim)) pos = fpos;
    }
    if (axis_overflow(pos, sz, lim) > 0 && (ca & slide_bit)) {
        if (pos + sz > lim) pos = lim - sz;
        if (pos < 0) pos = 0;
    }
    if (axis_overflow(pos, sz, lim) > 0 && (ca & resize_bit)) {
        if (pos < 0) { sz += pos; pos = 0; }
        if (pos + sz > lim) sz = lim - pos;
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
    int32_t lim_w = phys_to_log(w->phys_w > 0 ? w->phys_w : g_disp_w, s120);
    int32_t lim_h = phys_to_log(w->phys_h > 0 ? w->phys_h : g_disp_h, s120);
    int32_t p_abs_x = 0, p_abs_y = 0;
    if (p->parent_popup_idx >= 0 && g_popups[p->parent_popup_idx].in_use) {
        p_abs_x = g_popups[p->parent_popup_idx].abs_x;
        p_abs_y = g_popups[p->parent_popup_idx].abs_y;
    }
    int32_t abs_x = 0, abs_y = 0, lw = pos->w, lh = pos->h;
    place_axis(pos->ax, pos->aw, pos->w, pos->ox, pos->anchor, pos->gravity,
               pos->constraint, p_abs_x, lim_w, 1, &abs_x, &lw);
    place_axis(pos->ay, pos->ah, pos->h, pos->oy, pos->anchor, pos->gravity,
               pos->constraint, p_abs_y, lim_h, 0, &abs_y, &lh);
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
    if (!p->has_held) return;
    release_buf_if_live(c, p->held_buf_id, p->held_buf);
    buf_unref(p->held_buf);
    p->held_buf = NULL;
    p->held_buf_id = 0;
    p->has_held = 0;
}

void dismiss_popup_tree(int pidx) {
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
        dismiss_popup_tree(best);
    }
    struct wl_popup *p = &g_popups[pidx];
    if (p->done_sent) return;
    p->done_sent = 1;
    p->grabbed = 0;
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        popup_release_held(c, p);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) detach_sub_tree(c, s, 0);
        if (c->focused_ptr_surf == p->surf_id) {
            send_pointer_leave(c, p->surf_id);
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
        queue_cb(CB_POPUP_CLOSE, p->popup_id, NULL, NULL);
    }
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

int dismiss_win_grabbed_popups(int win_idx, int keep_pidx) {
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
        dismiss_popup_tree(best);
        count++;
    }
    return count;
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
        queue_cb(CB_POPUP_RAISE, q->popup_id, NULL, NULL);
    }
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
    int was_mapped = p->mapped;
    struct wl_client *c = &g_clients[p->client_idx];
    if (c->in_use) {
        popup_release_held(c, p);
        struct wl_surf *s = surf_get(c, p->surf_id);
        if (s) {
            detach_sub_tree(c, s, 0);
            s->popup_idx = -1;
            s->has_role = 0;
        }
        if (c->focused_ptr_surf == p->surf_id) {
            if (!c->dead) send_pointer_leave(c, p->surf_id);
            c->focused_ptr_surf = 0;
        }
        ptr_constraints_deactivate_root(c, p->surf_id, !c->dead);
        tablet_leave_root(c, p->surf_id, !c->dead);
    }
    wlgpu_win_destroy(&p->gpu);
    if (p->nw) { ANativeWindow_release(p->nw); p->nw = NULL; }
    memset(p, 0, sizeof(*p));
    if (notify_java && was_mapped) queue_cb(CB_POPUP_CLOSE, pid, NULL, NULL);
}

void present_popup_buf(struct wl_client *c, int cidx, struct wl_popup *p,
                              struct shm_buf *buf, uint32_t buf_id,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    int deferred = 0;
    if (buf && p->nw) {
        int had_gpu = (p->gpu != NULL);
        struct wl_surf *ps = surf_get(c, p->surf_id);
        struct wl_win *w = g_wins[p->win_idx].in_use ? &g_wins[p->win_idx] : NULL;
        int32_t s120 = win_eff_scale120(c, w);
        int32_t dx, dy, dw, dh;
        popup_root_disp_rect(w, p, ps, s120, &dx, &dy, &dw, &dh);
        ANativeWindow_acquire(p->nw);
        if (buf->is_dmabuf) {
            int done_fd = -1;
            wlgpu_present_rect(&p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 0.0f,
                               sx, sy, sw, sh, buf->gpu, &done_fd);
            if (done_fd >= 0) deferred = add_pending_rel(done_fd, cidx, buf_id, buf);
        } else {
            present_shm_layer(c, &p->gpu, p->nw, dx, dy, dw, dh, DMABUF_BASE_Z, 0.0f,
                              buf, sx, sy, sw, sh, 1);
        }
        ANativeWindow_release(p->nw);
        if (!had_gpu && p->gpu && ps) restack_and_sync_tree(c, ps, 0);
    }
    if (!deferred) release_buf_if_live(c, buf_id, buf);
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

void sync_win_popups_scale(struct wl_client *c, struct wl_win *w, int send_scale) {
    if (!c || !w || !w->in_use) return;
    int wi = (int)(w - g_wins);
    int32_t eff_s120 = win_eff_scale120(c, w);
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
            queue_cb_ints(CB_POPUP_UPDATE, p->popup_id, 0, p->phys_x, p->phys_y, p->phys_w, p->phys_h);
        }
        struct wl_surf *ps = surf_get(c, p->surf_id);
        if (ps) {
            if (send_scale) send_frac_scale(c, ps);
            restack_and_sync_tree(c, ps, send_scale);
        }
    }
}

void on_win_eff_scale_changed(struct wl_client *c, struct wl_win *w, struct wl_surf *root) {
    if (!c || !c->in_use || c->dead || !w || !w->in_use || !w->configured) return;
    send_win_configure(w);
    if (root) restack_and_sync_tree(c, root, 0);
    sync_win_popups_scale(c, w, 0);
}

void destroy_win(struct wl_win *w, int notify_java) {
    if (!w || !w->in_use) return;
    int wi = (int)(w - g_wins);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].win_idx == wi) destroy_popup(&g_popups[i], notify_java);
    }
    int wid = w->win_id;
    int was_mapped = w->mapped;
    struct wl_client *c = &g_clients[w->client_idx];
    win_mailbox_discard(c, w, c->in_use && !c->dead);
    wlgpu_win_destroy(&w->gpu);
    if (w->nw) {
        ANativeWindow_release(w->nw);
        w->nw = NULL;
    }
    if (c->in_use) {
        struct wl_surf *s = surf_get(c, w->surf_id);
        if (s) {
            detach_sub_tree(c, s, 0);
            s->win_idx = -1;
            s->has_role = 0;
        }
        if (c->focused_kb_surf == w->surf_id) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_TEXT_INPUT && c->objs[i].ptr) {
                    struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
                    if (ti->focused_surf == w->surf_id) {
                        if (!c->dead) wl_send_raw(c, i, 1, &w->surf_id, 4, -1);
                        ti->focused_surf = 0;
                        ti->enabled = 0;
                    }
                }
            }
            c->focused_kb_surf = 0;
            c->sel_sent_focused = 0;
        }
        ptr_constraints_deactivate_root(c, w->surf_id, !c->dead);
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, w->surf_id)) {
            c->focused_ptr_surf = 0;
            c->ptr_pos_valid = 0;
            c->ptr_view_valid = 0;
        }
        tablet_leave_root(c, w->surf_id, !c->dead);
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
    memset(w, 0, sizeof(*w));
    if (c->in_use && !c->dead) sync_client_output_scale(c);
    if (notify_java && was_mapped) queue_cb(CB_CLOSE, wid, NULL, NULL);
}

int blit_shm_to_window(ANativeWindow *nw, struct shm_buf *b,
                              int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!nw || !b || !b->pool || !b->pool->data) return 0;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)b->pool->size) return 0;

    int32_t bw = (int32_t)b->w, bh = (int32_t)b->h;
    int32_t cx = 0, cy = 0, rw = bw, rh = bh;
    if (sw > 0 && sh > 0 && sx < bw && sy < bh) {
        cx = sx > 0 ? sx : 0;
        cy = sy > 0 ? sy : 0;
        rw = (sx + sw < bw ? sx + sw : bw) - cx;
        rh = (sy + sh < bh ? sy + sh : bh) - cy;
        if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = bw; rh = bh; }
    }
    if (ANativeWindow_getWidth(nw) != rw || ANativeWindow_getHeight(nw) != rh ||
        ANativeWindow_getFormat(nw) != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        if (ANativeWindow_setBuffersGeometry(nw, rw, rh, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) != 0) return 0;
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(nw, &out, NULL) != 0) return 0;

    uint32_t cw = (uint32_t)(out.width < rw ? out.width : rw);
    uint32_t ch = (uint32_t)(out.height < rh ? out.height : rh);
    const uint8_t *src_base = b->pool->data + b->offset + (size_t)cy * b->stride + (size_t)cx * 4;
    uint32_t *dst_base = (uint32_t *)out.bits;
    int copied = wl_shm_copy_bgra(dst_base, (uint32_t)out.stride, src_base, b->stride, cw, ch, b->format == 1);
    ANativeWindow_unlockAndPost(nw);
    return copied ? 1 : -1;
}

void send_output_info(struct wl_client *c, uint32_t oid, uint8_t ver) {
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

