#include "wlbridge_priv.h"

void send_pointer_frame(struct wl_client *c) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_POINTER && c->objs[i].ver >= 5) {
            wl_send_raw(c, i, 5, NULL, 0, -1);
        }
    }
}

int send_ptr_button(struct wl_client *c, uint32_t timeMs, uint32_t btn, uint32_t state) {
    if (!c || !c->in_use) return 0;
    if (state) {
        int found = 0;
        for (int i = 0; i < c->nptr_btns; i++) {
            if (c->ptr_btns[i] == btn) { found = 1; break; }
        }
        if (!found && c->nptr_btns < (int)(sizeof(c->ptr_btns) / sizeof(c->ptr_btns[0]))) {
            c->ptr_btns[c->nptr_btns++] = btn;
        }
    } else {
        int idx = -1;
        for (int i = 0; i < c->nptr_btns; i++) {
            if (c->ptr_btns[i] == btn) { idx = i; break; }
        }
        if (idx < 0) return 0;
        c->ptr_btns[idx] = c->ptr_btns[--c->nptr_btns];
    }
    if (c->dead) return 0;
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, timeMs);
        mb_u32(&m, btn); mb_u32(&m, state ? 1U : 0U);
        wl_send_raw(c, i, 3, m.b, m.n, -1); /* wl_pointer.button */
    }
    return 1;
}

void release_client_ptr_buttons(struct wl_client *c, uint32_t time_ms) {
    if (!c || !c->in_use || c->nptr_btns <= 0) return;
    if (!c->dead) {
        for (int i = c->nptr_btns - 1; i >= 0; i--) {
            uint32_t btn = c->ptr_btns[i];
            uint32_t ser = next_serial();
            for (uint32_t oi = 1; oi < c->objs_hi; oi++) {
                if (c->objs[oi].type != OBJ_POINTER) continue;
                struct msg_buf m = {.n = 0};
                mb_u32(&m, ser); mb_u32(&m, time_ms);
                mb_u32(&m, btn); mb_u32(&m, 0U);
                wl_send_raw(c, oi, 3, m.b, m.n, -1); /* wl_pointer.button UP */
            }
        }
        send_pointer_frame(c);
    }
    c->nptr_btns = 0;
    c->ptr_grab_popup_id = 0;
}

void ptr_clear_saved_for_root(struct wl_client *c, uint32_t root_id) {
    if (!c || !c->in_use || !root_id) return;
    int cidx = (int)(c - g_clients);
    if (cidx < 0 || cidx >= MAX_CLIENTS) return;
    for (int wi = 0; wi < MAX_WINS; wi++) {
        struct wl_win *w = &g_wins[wi];
        if (!w->in_use || w->client_idx != cidx || !w->has_saved_ptr) continue;
        if (w->saved_ptr_surf == root_id || surf_in_root(c, w->saved_ptr_surf, root_id)) {
            w->has_saved_ptr = 0;
            w->saved_ptr_surf = 0;
        }
    }
}

void send_pointer_leave(struct wl_client *c, uint32_t surf_id) {
    uint32_t tms = now_ms();
    ptr_gesture_cancel_if_active(c, tms);
    ptr_constraints_deactivate_surf(c, surf_id, !c->dead, 0);
    release_client_ptr_buttons(c, tms);
    c->ptr_grab_popup_id = 0;
    c->ptr_enter_serial = 0;
    c->ptr_pos_valid = 0;
    c->ptr_view_valid = 0;
    if (!c->dead) {
        uint32_t ser = next_serial();
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            struct msg_buf m = {.n = 0};
            mb_u32(&m, ser); mb_u32(&m, surf_id);
            wl_send_raw(c, i, 1, m.b, m.n, -1);
        }
        send_pointer_frame(c);
    }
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
    c->ptr_enter_serial = ser;
    c->ptr_pos_valid = 1;
    c->ptr_fx = fx;
    c->ptr_fy = fy;
}

void ensure_pointer_at_locked(struct wl_client *c, uint32_t target, uint32_t time_ms, int32_t fx, int32_t fy) {
    if (!c || !c->in_use || c->dead || !target) return;
    if (c->focused_ptr_surf != target) {
        ensure_pointer_enter(c, target, fx, fy);
        c->ptr_view_valid = 0;
        send_pointer_frame(c);
    } else if (!c->ptr_pos_valid || c->ptr_fx != fx || c->ptr_fy != fy) {
        c->ptr_fx = fx;
        c->ptr_fy = fy;
        c->ptr_pos_valid = 1;
        c->ptr_view_valid = 0;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            struct msg_buf m = {.n = 0};
            mb_u32(&m, time_ms); mb_i32(&m, fx); mb_i32(&m, fy);
            wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
        }
        send_pointer_frame(c);
    }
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

struct wl_ptr_constraint *ptr_wanted_lock_for_win(struct wl_client *c, int win_idx) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return NULL;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_LOCKED_PTR || !c->objs[i].ptr) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (!pc->defunct && pc->surf_id && pc->ptr_id &&
            find_win_idx_for_surf(c, pc->surf_id) == win_idx) {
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
        int active_lock = (ptr_active_lock_for_win(c, wi) != NULL) ? 1 : 0;
        int active_conf = (ptr_active_confine_for_win(c, wi) != NULL) ? 1 : 0;
        int wanted_lock = (ptr_wanted_lock_for_win(c, wi) != NULL) ? 1 : 0;
        w->ptr_constrained = (active_lock || active_conf) ? 1 : 0;
        int is_remote_stream = (w->stream_active && !w->stream_is_desktop);
        if (is_remote_stream && !wanted_lock) {
            w->stream_ptr_locked = 0;
        }
        if (active_lock != w->ptr_locked) {
            w->ptr_locked = active_lock;
            cursor_on_lock_change(w, c);
        }
        int report_lock = is_remote_stream ? wanted_lock : active_lock;
        if (report_lock != w->ptr_lock_reported) {
            w->ptr_lock_reported = report_lock;
            if (w->mapped) queue_cb_ints(CB_PTR_LOCK, w->win_id, report_lock, 0, 0, 0, 0);
        }
    }
}

void ptr_constraint_maybe_activate(struct wl_client *c, struct wl_ptr_constraint *pc) {
    if (!c || !c->in_use || c->dead || !pc || pc->active || pc->defunct) return;
    if (!pc->surf_id || !pc->ptr_id || c->focused_ptr_surf != pc->surf_id) return;
    struct wl_obj *po = obj_get(c, pc->ptr_id);
    if (!po || po->type != OBJ_POINTER) {
        pc->ptr_id = 0;
        pc->defunct = 1;
        sync_client_ptr_locks(c);
        return;
    }
    int wi = find_win_idx_for_surf(c, pc->surf_id);
    if (wi < 0 || !g_wins[wi].in_use || !g_wins[wi].focused || g_wins[wi].ptr_constr_inhibited) return;
    if (pc->kind == PTR_CONSTR_LOCK && g_wins[wi].stream_active &&
        !g_wins[wi].stream_is_desktop && !g_wins[wi].stream_ptr_locked) {
        sync_client_ptr_locks(c);
        return;
    }

    int32_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    int br = ptr_constraint_bounds(c, pc, &x0, &y0, &x1, &y1);
    if (br == 0) return; /* empty region */
    if (pc->has_region && br == 1 && c->ptr_pos_valid) {
        if (c->ptr_fx < x0 || c->ptr_fx > x1 || c->ptr_fy < y0 || c->ptr_fy > y1) return;
    }

    if (pc->kind == PTR_CONSTR_LOCK) {
        ptr_gesture_cancel_if_active(c, now_ms());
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
        cursor_sync_from_surf_fixed(c, pc->surf_id, wx, wy);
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

void ptr_locks_deactivate_win(struct wl_client *c, int win_idx, int send_event, int keep_focus) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_LOCKED_PTR || !c->objs[i].ptr) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->active && pc->surf_id && find_win_idx_for_surf(c, pc->surf_id) == win_idx) {
            ptr_constraint_deactivate(c, pc, send_event, keep_focus);
        }
    }
}

void ptr_constraints_unlock_win(struct wl_client *c, int win_idx, int send_event, int keep_focus) {
    if (!c || !c->in_use || win_idx < 0 || win_idx >= MAX_WINS) return;
    if (g_wins[win_idx].in_use) {
        g_wins[win_idx].ptr_constr_inhibited = 1;
        g_wins[win_idx].stream_ptr_locked = 0;
    }
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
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
                        cursor_sync_from_surf_fixed(c, surf_id, nx, ny);
                    }
                }
            } else if (!pc->defunct) {
                ptr_constraint_maybe_activate(c, pc);
            }
        }
    }
}

static uint8_t gesture_obj_type(uint8_t kind) {
    switch (kind) {
    case PTR_GESTURE_SWIPE: return OBJ_PTR_GESTURE_SWIPE;
    case PTR_GESTURE_PINCH: return OBJ_PTR_GESTURE_PINCH;
    case PTR_GESTURE_HOLD:  return OBJ_PTR_GESTURE_HOLD;
    default: return OBJ_NONE;
    }
}

static void ptr_gesture_end_internal(struct wl_client *c, uint32_t time_ms, int cancelled) {
    if (!c || !c->in_use || c->gesture_kind == PTR_GESTURE_NONE) return;
    uint8_t kind = c->gesture_kind;
    uint8_t otype = gesture_obj_type(kind);
    uint16_t end_op = (kind == PTR_GESTURE_HOLD) ? 1 : 2;
    c->gesture_kind = PTR_GESTURE_NONE;
    c->gesture_surf = 0;
    c->gesture_fingers = 0;
    if (c->dead || otype == OBJ_NONE) return;
    uint32_t ser = next_serial();
    int32_t canc = cancelled ? 1 : 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != otype || c->objs[i].aux == 0) continue;
        struct wl_obj *po = obj_get(c, c->objs[i].aux);
        if (!po || po->type != OBJ_POINTER) { c->objs[i].aux = 0; continue; }
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, time_ms);
        mb_i32(&m, canc);
        wl_send_raw(c, i, end_op, m.b, m.n, -1); /* end (no wl_pointer.frame) */
    }
}

int client_has_pointer_gestures(struct wl_client *c) {
    if (!c || !c->in_use || c->dead) return 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        uint8_t t = c->objs[i].type;
        if ((t == OBJ_PTR_GESTURE_SWIPE || t == OBJ_PTR_GESTURE_PINCH || t == OBJ_PTR_GESTURE_HOLD) &&
            c->objs[i].aux != 0) {
            struct wl_obj *po = obj_get(c, c->objs[i].aux);
            if (po && po->type == OBJ_POINTER) return 1;
            c->objs[i].aux = 0;
        }
    }
    return 0;
}

int client_has_pointer_pinch(struct wl_client *c) {
    if (!c || !c->in_use || c->dead) return 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_PTR_GESTURE_PINCH && c->objs[i].aux != 0) {
            struct wl_obj *po = obj_get(c, c->objs[i].aux);
            if (po && po->type == OBJ_POINTER) return 1;
            c->objs[i].aux = 0;
        }
    }
    return 0;
}

void ptr_gesture_begin(struct wl_client *c, uint8_t kind, uint32_t surf_id, uint32_t time_ms, uint32_t fingers) {
    if (!c || !c->in_use || c->dead || !surf_id) return;
    uint8_t otype = gesture_obj_type(kind);
    if (otype == OBJ_NONE) return;
    if (c->gesture_kind != PTR_GESTURE_NONE) {
        ptr_gesture_end_internal(c, time_ms, 1);
    }
    uint32_t nf = fingers > 0 ? fingers : 1U;
    uint32_t ser = next_serial();
    int sent = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != otype || c->objs[i].aux == 0) continue;
        struct wl_obj *po = obj_get(c, c->objs[i].aux);
        if (!po || po->type != OBJ_POINTER) { c->objs[i].aux = 0; continue; }
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, time_ms);
        mb_u32(&m, surf_id);
        mb_u32(&m, nf);
        wl_send_raw(c, i, 0, m.b, m.n, -1); /* begin (no wl_pointer.frame) */
        sent = 1;
    }
    if (sent) {
        c->gesture_kind = kind;
        c->gesture_surf = surf_id;
        c->gesture_fingers = nf;
    }
}

void ptr_gesture_update(struct wl_client *c, uint8_t kind, uint32_t time_ms,
                        int32_t dfx, int32_t dfy, int32_t fscale, int32_t frot) {
    if (!c || !c->in_use || c->dead) return;
    if (c->gesture_kind == PTR_GESTURE_NONE || c->gesture_kind != kind) return;
    if (kind != PTR_GESTURE_SWIPE && kind != PTR_GESTURE_PINCH) return;
    uint8_t otype = gesture_obj_type(kind);
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != otype || c->objs[i].aux == 0) continue;
        struct wl_obj *po = obj_get(c, c->objs[i].aux);
        if (!po || po->type != OBJ_POINTER) { c->objs[i].aux = 0; continue; }
        struct msg_buf m = {.n = 0};
        mb_u32(&m, time_ms);
        mb_i32(&m, dfx);
        mb_i32(&m, dfy);
        if (kind == PTR_GESTURE_PINCH) {
            mb_i32(&m, fscale);
            mb_i32(&m, frot);
        }
        wl_send_raw(c, i, 1, m.b, m.n, -1); /* update (no wl_pointer.frame) */
    }
}

void ptr_gesture_end(struct wl_client *c, uint8_t kind, uint32_t time_ms, int cancelled) {
    if (!c || !c->in_use || c->gesture_kind == PTR_GESTURE_NONE || c->gesture_kind != kind) return;
    ptr_gesture_end_internal(c, time_ms, cancelled);
}

void ptr_gesture_cancel_if_active(struct wl_client *c, uint32_t time_ms) {
    if (!c || !c->in_use || c->gesture_kind == PTR_GESTURE_NONE) return;
    ptr_gesture_end_internal(c, time_ms, 1);
}

void ptr_gesture_cancel_if_surf(struct wl_client *c, uint32_t surf_id, uint32_t time_ms) {
    if (!c || !c->in_use || c->gesture_kind == PTR_GESTURE_NONE || !surf_id) return;
    if (c->gesture_surf == surf_id) ptr_gesture_end_internal(c, time_ms, 1);
}

void ptr_gesture_cancel_for_root(struct wl_client *c, uint32_t root_id, uint32_t time_ms) {
    if (!c || !c->in_use || c->gesture_kind == PTR_GESTURE_NONE || !root_id || !c->gesture_surf) return;
    if (c->gesture_surf == root_id || surf_in_root(c, c->gesture_surf, root_id)) {
        ptr_gesture_end_internal(c, time_ms, 1);
    }
}

void ptr_constraints_on_surface_destroy(struct wl_client *c, uint32_t surf_id) {
    if (!c || !c->in_use || !surf_id) return;
    uint32_t tms = now_ms();
    ptr_clear_saved_for_root(c, surf_id);
    ptr_gesture_cancel_for_root(c, surf_id, tms);
    if (c->focused_ptr_surf == surf_id) {
        release_client_ptr_buttons(c, tms);
    }
    int touched = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (!is_ptr_constraint_obj(&c->objs[i])) continue;
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
        if (pc->surf_id != surf_id) continue;
        pc->defunct = 1;
        if (pc->active) ptr_constraint_deactivate(c, pc, !c->dead, 0);
        pc->surf_id = 0;
        touched = 1;
    }
    if (touched) sync_client_ptr_locks(c);
}

void ptr_on_pointer_release(struct wl_client *c, uint32_t ptr_id) {
    if (!c || !c->in_use || !ptr_id) return;
    if (c->gesture_kind != PTR_GESTURE_NONE) {
        uint8_t otype = gesture_obj_type(c->gesture_kind);
        uint16_t end_op = (c->gesture_kind == PTR_GESTURE_HOLD) ? 1 : 2;
        int matched = 0, other_live = 0;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != otype || c->objs[i].aux == 0) continue;
            if (c->objs[i].aux == ptr_id) matched = 1;
            else {
                struct wl_obj *po = obj_get(c, c->objs[i].aux);
                if (po && po->type == OBJ_POINTER) other_live = 1;
            }
        }
        if (matched) {
            if (!c->dead) {
                uint32_t ser = next_serial();
                uint32_t tms = now_ms();
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type == otype && c->objs[i].aux == ptr_id) {
                        struct msg_buf m = {.n = 0};
                        mb_u32(&m, ser); mb_u32(&m, tms); mb_i32(&m, 1);
                        wl_send_raw(c, i, end_op, m.b, m.n, -1);
                    }
                }
            }
            if (!other_live) {
                c->gesture_kind = PTR_GESTURE_NONE;
                c->gesture_surf = 0;
                c->gesture_fingers = 0;
            }
        }
    }
    int other_ptr_live = 0;
    int constr_touched = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        uint8_t t = c->objs[i].type;
        if (t == OBJ_POINTER && i != ptr_id) {
            other_ptr_live = 1;
        } else if ((t == OBJ_REL_PTR || t == OBJ_PTR_GESTURE_SWIPE ||
             t == OBJ_PTR_GESTURE_PINCH || t == OBJ_PTR_GESTURE_HOLD) &&
            c->objs[i].aux == ptr_id) {
            c->objs[i].aux = 0;
        } else if (is_ptr_constraint_obj(&c->objs[i])) {
            struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)c->objs[i].ptr;
            if (pc->ptr_id == ptr_id) {
                pc->defunct = 1;
                if (pc->active) ptr_constraint_deactivate(c, pc, !c->dead, 0);
                pc->ptr_id = 0;
                constr_touched = 1;
            }
        }
    }
    if (constr_touched) sync_client_ptr_locks(c);
    if (!other_ptr_live) {
        c->cursor_surf_id = 0;
        c->cursor_hx = 0;
        c->cursor_hy = 0;
        c->cursor_mode = WL_CURSOR_UNSET;
        c->ptr_enter_serial = 0;
        cursor_on_client_change(c, 1);
    }
}
