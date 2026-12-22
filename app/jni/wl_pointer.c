#include "wlbridge_priv.h"

void send_pointer_frame(struct wl_client *c) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_POINTER && c->objs[i].ver >= 5) {
            wl_send_raw(c, i, 5, NULL, 0, -1);
        }
    }
}

void send_pointer_leave(struct wl_client *c, uint32_t surf_id) {
    ptr_constraints_deactivate_surf(c, surf_id, !c->dead, 0);
    c->ptr_pos_valid = 0;
    c->ptr_view_valid = 0;
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, surf_id);
        wl_send_raw(c, i, 1, m.b, m.n, -1);
    }
    send_pointer_frame(c);
}

void ensure_pointer_enter(struct wl_client *c, uint32_t surf_id, int32_t fx, int32_t fy) {
    if (c->focused_ptr_surf == surf_id) return;
    if (c->focused_ptr_surf) send_pointer_leave(c, c->focused_ptr_surf);
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, surf_id); mb_i32(&m, fx); mb_i32(&m, fy);
        wl_send_raw(c, i, 0, m.b, m.n, -1); /* wl_pointer.enter */
    }
    c->focused_ptr_surf = surf_id;
    c->ptr_pos_valid = 1;
    c->ptr_fx = fx;
    c->ptr_fy = fy;
}

/* --- Relative pointer & pointer constraints (zwp_relative_pointer_v1 / zwp_pointer_constraints_v1) --- */

static int is_ptr_constraint_obj(const struct wl_obj *o) {
    return o && (o->type == OBJ_LOCKED_PTR || o->type == OBJ_CONFINED_PTR) && o->ptr;
}

void send_relative_motion(struct wl_client *c, uint64_t time_us,
                          int32_t dx, int32_t dy, int32_t dx_unaccel, int32_t dy_unaccel) {
    if (!c || !c->in_use || c->dead || !c->focused_ptr_surf) return;
    if (dx == 0 && dy == 0 && dx_unaccel == 0 && dy_unaccel == 0) return;
    uint32_t hi = (uint32_t)(time_us >> 32);
    uint32_t lo = (uint32_t)(time_us & 0xffffffffULL);
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_REL_PTR || c->objs[i].aux == 0) continue;
        struct wl_obj *po = obj_get(c, c->objs[i].aux);
        if (!po || po->type != OBJ_POINTER) { c->objs[i].aux = 0; continue; }
        struct msg_buf m = {.n = 0};
        mb_u32(&m, hi);
        mb_u32(&m, lo);
        mb_i32(&m, dx);
        mb_i32(&m, dy);
        mb_i32(&m, dx_unaccel);
        mb_i32(&m, dy_unaccel);
        wl_send_raw(c, i, 0, m.b, m.n, -1); /* zwp_relative_pointer_v1.relative_motion */
    }
}

static int surf_constraint_log_size(struct wl_client *c, uint32_t surf_id, int32_t *lw, int32_t *lh) {
    struct wl_surf *s = surf_get(c, surf_id);
    if (!s) return 0;
    if (surf_log_size(s, lw, lh)) return 1;
    if (s->win_idx >= 0 && g_wins[s->win_idx].in_use) {
        struct wl_win *w = &g_wins[s->win_idx];
        if (w->phys_w > 0 && w->phys_h > 0) {
            int32_t s120 = win_eff_scale120(c, w);
            *lw = phys_to_log(w->phys_w, s120);
            *lh = phys_to_log(w->phys_h, s120);
            return 1;
        }
    }
    return 0;
}

/* Returns 1 if non-empty fixed-point inclusive bounds [fx0..fx1] x [fy0..fy1] exist,
 * 0 if region/intersection is empty, -1 if unbounded (NULL region & surface size unknown).
 * shortcut: wl_region stores a single bounding box; upgrade to rect list if clients need non-rectangular confine regions. */
static int ptr_constraint_bounds(struct wl_client *c, const struct wl_ptr_constraint *pc,
                                 int32_t *fx0, int32_t *fy0, int32_t *fx1, int32_t *fy1) {
    int32_t lw = 0, lh = 0;
    int has_surf = surf_constraint_log_size(c, pc->surf_id, &lw, &lh);
    int64_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    int has_rect = 0;
    if (has_surf && lw > 0 && lh > 0) {
        x0 = 0; y0 = 0; x1 = lw; y1 = lh;
        has_rect = 1;
    }
    if (pc->has_region) {
        if (pc->region.empty || pc->region.w <= 0 || pc->region.h <= 0) return 0;
        int64_t rx0 = pc->region.x, ry0 = pc->region.y;
        int64_t rx1 = rx0 + pc->region.w, ry1 = ry0 + pc->region.h;
        if (has_rect) {
            if (rx0 > x0) x0 = rx0;
            if (ry0 > y0) y0 = ry0;
            if (rx1 < x1) x1 = rx1;
            if (ry1 < y1) y1 = ry1;
        } else {
            x0 = rx0; y0 = ry0; x1 = rx1; y1 = ry1;
            has_rect = 1;
        }
        if (x0 >= x1 || y0 >= y1) return 0;
    }
    if (!has_rect) return -1;
    *fx0 = (int32_t)(x0 * 256);
    *fy0 = (int32_t)(y0 * 256);
    *fx1 = (int32_t)(x1 * 256 - 1);
    *fy1 = (int32_t)(y1 * 256 - 1);
    return 1;
}

static void clamp_fixed_to_surf(struct wl_client *c, uint32_t surf_id, int32_t *fx, int32_t *fy) {
    int32_t lw = 0, lh = 0;
    if (surf_constraint_log_size(c, surf_id, &lw, &lh) && lw > 0 && lh > 0) {
        int32_t mx = lw * 256 - 1, my = lh * 256 - 1;
        if (*fx < 0) *fx = 0;
        if (*fy < 0) *fy = 0;
        if (*fx > mx) *fx = mx;
        if (*fy > my) *fy = my;
    } else {
        if (*fx < 0) *fx = 0;
        if (*fy < 0) *fy = 0;
    }
}

void ptr_constraint_clamp_pos(struct wl_client *c, const struct wl_ptr_constraint *pc,
                              int32_t *fx, int32_t *fy) {
    int32_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    if (ptr_constraint_bounds(c, pc, &x0, &y0, &x1, &y1) == 1) {
        if (*fx < x0) *fx = x0;
        if (*fy < y0) *fy = y0;
        if (*fx > x1) *fx = x1;
        if (*fy > y1) *fy = y1;
    }
}

struct wl_ptr_constraint *ptr_constraint_find_for_surf(struct wl_client *c, uint32_t surf_id) {
    if (!c || !c->in_use || !surf_id) return NULL;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->surf_id == surf_id) return pc;
    }
    return NULL;
}

struct wl_ptr_constraint *ptr_active_lock_for_win(struct wl_client *c, int win_idx) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return NULL;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_LOCKED_PTR || !c->objs[i].ptr) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id && find_win_idx_for_surf(c, pc->surf_id) == win_idx) {
            return pc;
        }
    }
    return NULL;
}

struct wl_ptr_constraint *ptr_active_confine_for_win(struct wl_client *c, int win_idx) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return NULL;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_CONFINED_PTR || !c->objs[i].ptr) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id && find_win_idx_for_surf(c, pc->surf_id) == win_idx) {
            return pc;
        }
    }
    return NULL;
}

void sync_client_ptr_locks(struct wl_client *c) {
    if (!c || !c->in_use) return;
    int cidx = (int)(c - g_clients);
    if (cidx < 0 || cidx >= MAX_CLIENTS) return;
    for (int wi = 0; wi < MAX_WINS; wi++) {
        struct wl_win *w = &g_wins[wi];
        if (!w->in_use || w->client_idx != cidx) continue;
        int want = (ptr_active_lock_for_win(c, wi) != NULL) ? 1 : 0;
        if (want != w->ptr_locked) {
            w->ptr_locked = want;
            if (w->mapped) queue_cb_ints(CB_PTR_LOCK, w->win_id, want, 0, 0, 0, 0);
        }
    }
}

void ptr_constraint_maybe_activate(struct wl_client *c, struct wl_ptr_constraint *pc) {
    if (!c || !c->in_use || c->dead || !pc || pc->active || pc->defunct) return;
    if (!pc->surf_id || !pc->ptr_id || c->focused_ptr_surf != pc->surf_id) return;
    struct wl_obj *po = obj_get(c, pc->ptr_id);
    if (!po || po->type != OBJ_POINTER) { pc->ptr_id = 0; pc->defunct = 1; return; }
    int wi = find_win_idx_for_surf(c, pc->surf_id);
    if (wi < 0 || !g_wins[wi].in_use || !g_wins[wi].focused) return;

    int32_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    int br = ptr_constraint_bounds(c, pc, &x0, &y0, &x1, &y1);
    if (br == 0) return; /* empty region */
    if (pc->has_region && br == 1 && c->ptr_pos_valid) {
        if (c->ptr_fx < x0 || c->ptr_fx > x1 || c->ptr_fy < y0 || c->ptr_fy > y1) return;
    }

    pc->active = 1;
    wl_send_raw(c, pc->id, 0, NULL, 0, -1); /* locked / confined */
    sync_client_ptr_locks(c);
}

void ptr_constraints_maybe_activate_for_surf(struct wl_client *c, uint32_t surf_id) {
    if (!c || !c->in_use || c->dead || !surf_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->surf_id == surf_id) ptr_constraint_maybe_activate(c, pc);
    }
}

void ptr_constraint_deactivate(struct wl_client *c, struct wl_ptr_constraint *pc,
                               int send_event, int keep_focus) {
    if (!c || !pc || !pc->active) return;
    pc->active = 0;
    if (pc->lifetime == PTR_LIFETIME_ONESHOT) pc->defunct = 1;
    if (send_event && c->in_use && !c->dead && pc->id) {
        wl_send_raw(c, pc->id, 1, NULL, 0, -1); /* unlocked / unconfined */
    }
    if (keep_focus && pc->kind == PTR_CONSTR_LOCK && pc->has_hint &&
        c->in_use && !c->dead && c->focused_ptr_surf == pc->surf_id) {
        int32_t wx = pc->hint_fx, wy = pc->hint_fy;
        clamp_fixed_to_surf(c, pc->surf_id, &wx, &wy);
        c->ptr_fx = wx;
        c->ptr_fy = wy;
        c->ptr_pos_valid = 1;
        c->ptr_view_valid = 0;
        uint32_t tms = now_ms();
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            struct msg_buf m = {.n = 0};
            mb_u32(&m, tms); mb_i32(&m, wx); mb_i32(&m, wy);
            wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
        }
        send_pointer_frame(c);
    }
    pc->has_hint = 0;
    sync_client_ptr_locks(c);
}

void ptr_constraints_deactivate_surf(struct wl_client *c, uint32_t surf_id,
                                     int send_event, int keep_focus) {
    if (!c || !c->in_use || !surf_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id == surf_id) {
            ptr_constraint_deactivate(c, pc, send_event, keep_focus);
        }
    }
}

void ptr_constraints_deactivate_root(struct wl_client *c, uint32_t root_id, int send_event) {
    if (!c || !c->in_use || !root_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id && surf_in_root(c, pc->surf_id, root_id)) {
            ptr_constraint_deactivate(c, pc, send_event, 0);
        }
    }
}

void ptr_constraints_unlock_win(struct wl_client *c, int win_idx, int send_event, int keep_focus) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_LOCKED_PTR || !c->objs[i].ptr) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id && find_win_idx_for_surf(c, pc->surf_id) == win_idx) {
            ptr_constraint_deactivate(c, pc, send_event, keep_focus);
        }
    }
}

void ptr_constraints_on_surface_commit(struct wl_client *c, uint32_t surf_id) {
    if (!c || !c->in_use || !surf_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->surf_id != surf_id) continue;
        if (pc->has_pending_hint) {
            pc->hint_fx = pc->p_hint_fx;
            pc->hint_fy = pc->p_hint_fy;
            pc->has_hint = 1;
            pc->has_pending_hint = 0;
        }
        if (pc->has_pending_region) {
            pc->has_region = pc->p_has_region;
            pc->region = pc->p_region;
            pc->has_pending_region = 0;
            int32_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
            int br = ptr_constraint_bounds(c, pc, &x0, &y0, &x1, &y1);
            if (pc->active) {
                if (br == 0) {
                    ptr_constraint_deactivate(c, pc, !c->dead, 1);
                } else if (pc->kind == PTR_CONSTR_CONFINE && br == 1 && c->ptr_pos_valid &&
                           c->focused_ptr_surf == surf_id) {
                    int32_t nx = c->ptr_fx, ny = c->ptr_fy;
                    if (nx < x0) nx = x0;
                    if (ny < y0) ny = y0;
                    if (nx > x1) nx = x1;
                    if (ny > y1) ny = y1;
                    if ((nx != c->ptr_fx || ny != c->ptr_fy) && !c->dead) {
                        c->ptr_fx = nx;
                        c->ptr_fy = ny;
                        uint32_t tms = now_ms();
                        for (uint32_t j = 1; j < c->objs_hi; j++) {
                            if (c->objs[j].type != OBJ_POINTER) continue;
                            struct msg_buf m = {.n = 0};
                            mb_u32(&m, tms); mb_i32(&m, nx); mb_i32(&m, ny);
                            wl_send_raw(c, j, 2, m.b, m.n, -1); /* wl_pointer.motion */
                        }
                        send_pointer_frame(c);
                    }
                }
            } else if (!pc->defunct) {
                ptr_constraint_maybe_activate(c, pc);
            }
        }
    }
}

void ptr_constraints_on_surface_destroy(struct wl_client *c, uint32_t surf_id) {
    if (!c || !c->in_use || !surf_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->surf_id != surf_id) continue;
        if (pc->active) ptr_constraint_deactivate(c, pc, !c->dead, 0);
        pc->surf_id = 0;
        pc->defunct = 1;
    }
}

void ptr_on_pointer_release(struct wl_client *c, uint32_t ptr_id) {
    if (!c || !c->in_use || !ptr_id) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_REL_PTR && c->objs[i].aux == ptr_id) {
            c->objs[i].aux = 0;
        } else if (is_ptr_constraint_obj(&c->objs[i])) {
            struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
            if (pc->ptr_id == ptr_id) {
                if (pc->active) ptr_constraint_deactivate(c, pc, !c->dead, 0);
                pc->ptr_id = 0;
                pc->defunct = 1;
            }
        }
    }
}
