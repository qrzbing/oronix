#include "wlbridge_priv.h"

/* --- Text input (zwp_text_input_v3) helpers --- */

size_t utf8_clamp(const uint8_t *s, size_t len, size_t max) {
    if (len <= max) return len;
    size_t n = max;
    while (n > 0 && (s[n] & 0xC0) == 0x80) n--;
    return n > 0 ? n : max;
}

size_t utf8_floor_boundary(const uint8_t *s, size_t len, size_t pos) {
    if (pos >= len) return len;
    while (pos > 0 && (s[pos] & 0xC0) == 0x80) pos--;
    return pos;
}

void send_ti_str(struct wl_client *c, uint32_t ti_id, uint16_t op,
                 const uint8_t *s, size_t len, int has_cursor, int32_t cb, int32_t ce) {
    uint8_t buf[4096];
    size_t pos = 0;
    if (!s) {
        uint32_t slen = 0U; /* Wayland NULL string (allow-null="true") */
        memcpy(buf + pos, &slen, 4); pos += 4;
    } else {
        if (len > 4000) len = utf8_clamp(s, len, 4000);
        uint32_t slen = (uint32_t)len + 1U;
        size_t pad = align4(slen);
        memcpy(buf + pos, &slen, 4); pos += 4;
        for (size_t i = 0; i < len; i++) buf[pos + i] = s[i] ? s[i] : ' ';
        memset(buf + pos + len, 0, pad - len);
        pos += pad;
    }
    if (has_cursor) {
        memcpy(buf + pos, &cb, 4); pos += 4;
        memcpy(buf + pos, &ce, 4); pos += 4;
    }
    wl_send_raw(c, ti_id, op, buf, pos, -1);
}

static void send_ti_enter(struct wl_client *c, uint32_t surf_id) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
        struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
        if (ti->focused_surf == surf_id) continue;
        if (ti->focused_surf) wl_send_raw(c, i, 1, &ti->focused_surf, 4, -1); /* leave */
        ti->focused_surf = surf_id;
        ti->enabled = 0;
        ti->has_preedit = 0;
        ti->p_state = 0;
        wl_send_raw(c, i, 0, &surf_id, 4, -1); /* enter */
    }
}

static void send_ti_leave(struct wl_client *c, uint32_t surf_id) {
    int wi = find_win_idx_for_surf(c, surf_id);
    int wid = (wi >= 0 && g_wins[wi].in_use) ? g_wins[wi].win_id : 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
        struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
        if (ti->focused_surf != surf_id) continue;
        wl_send_raw(c, i, 1, &surf_id, 4, -1); /* leave */
        int was = ti->enabled;
        ti->focused_surf = 0;
        ti->enabled = 0;
        ti->has_preedit = 0;
        ti->p_state = 0;
        if (was && wid > 0) queue_cb_ints(CB_IME_STATE, wid, 0, 0, 0, 0, 0);
    }
}

/* --- Keyboard focus & modifiers --- */

static void send_keyboard_enter(struct wl_client *c, uint32_t surf_id) {
    uint32_t eff = c->phys_mods_depressed | c->virt_mods_depressed;
    c->mods_depressed = eff;
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, surf_id);
        mb_arr(&m, NULL, 0);
        wl_send_raw(c, i, 1, m.b, m.n, -1); /* wl_keyboard.enter */
        struct msg_buf mm = {.n = 0};
        mb_u32(&mm, ser);
        mb_u32(&mm, eff); mb_u32(&mm, 0);
        mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
        wl_send_raw(c, i, 4, mm.b, mm.n, -1); /* wl_keyboard.modifiers */
    }
    send_ti_enter(c, surf_id);
    send_selection_to_client(c, 0);
    send_prim_selection_to_client(c, 0);
}

void send_keyboard_leave(struct wl_client *c, uint32_t surf_id) {
    send_ti_leave(c, surf_id);
    if (!c->dead && (c->mods_depressed | c->phys_mods_depressed | c->virt_mods_depressed) != 0U) {
        /* Clear depressed modifiers via wl_keyboard.modifiers rather than synthetic Alt/Ctrl key UP
         * so Alt+Tab focus loss never triggers client menu bars. */
        uint32_t mser = next_serial();
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_KEYBOARD) continue;
            struct msg_buf mm = {.n = 0};
            mb_u32(&mm, mser);
            mb_u32(&mm, 0);
            mb_u32(&mm, 0);
            mb_u32(&mm, c->mods_locked);
            mb_u32(&mm, 0);
            wl_send_raw(c, i, 4, mm.b, mm.n, -1); /* wl_keyboard.modifiers */
        }
    }
    c->mods_depressed = 0;
    c->phys_mods_depressed = 0;
    c->virt_mods_depressed = 0;
    c->virt_keys_down = 0;
    memset(c->virt_wire_keys, 0, sizeof(c->virt_wire_keys));
    c->nkeys_down = 0;
    if (!c->dead) {
        uint32_t ser = next_serial();
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_KEYBOARD) continue;
            struct msg_buf m = {.n = 0};
            mb_u32(&m, ser);
            mb_u32(&m, surf_id);
            wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_keyboard.leave */
        }
    }
    c->sel_sent_focused = 0;
    c->prim_sel_sent_focused = 0;
}

void cancel_win_touches(struct wl_client *c, struct wl_win *win) {
    if (!win) return;
    int any = 0;
    for (int i = 0; i < MAX_TOUCH_PTS; i++) {
        if (win->touches[i].active) { any = 1; break; }
    }
    memset(win->touches, 0, sizeof(win->touches));
    if (!any || !c || !c->in_use || c->dead) return;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_TOUCH) {
            wl_send_raw(c, i, 4, NULL, 0, -1); /* wl_touch.cancel */
        }
    }
}

void focus_win_keyboard(struct wl_win *win) {
    struct wl_client *c = &g_clients[win->client_idx];
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (i == win->client_idx || !g_clients[i].in_use || !g_clients[i].focused_kb_surf) continue;
        if (!g_clients[i].dead) send_keyboard_leave(&g_clients[i], g_clients[i].focused_kb_surf);
        g_clients[i].focused_kb_surf = 0;
        flush_or_wake(&g_clients[i]);
    }
    if (c->focused_kb_surf != win->surf_id) {
        if (c->focused_kb_surf) send_keyboard_leave(c, c->focused_kb_surf);
        c->focused_kb_surf = win->surf_id;
        send_keyboard_enter(c, win->surf_id);
    }
}

/* --- Hit-testing helpers --- */

int surf_in_root(struct wl_client *c, uint32_t sid, uint32_t root_id) {
    for (int d = 0; d < MAX_SUB_DEPTH && sid; d++) {
        if (sid == root_id) return 1;
        struct wl_surf *s = surf_get(c, sid);
        sid = (s && s->sub) ? s->sub->parent_id : 0;
    }
    return 0;
}

static int hit_test_sub_rec(struct wl_client *c, struct wl_surf *s, int32_t ox, int32_t oy,
                            double lx, double ly, uint32_t *out_sid, int32_t *out_ox, int32_t *out_oy, int depth) {
    if (!s || depth >= MAX_SUB_DEPTH) return 0;
    if (s->sub && !s->sub_mapped) return 0;
    for (int i = s->c_stack.n - 1; i >= 0; i--) {
        uint32_t id = s->c_stack.ids[i];
        if (id == s->id) {
            if (s->sub && !s->c_input_empty) {
                int32_t lw = 0, lh = 0;
                if (surf_log_size(s, &lw, &lh) && lx >= ox && lx < ox + lw && ly >= oy && ly < oy + lh) {
                    *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                    return 1;
                }
            } else if (!s->sub) {
                *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                return 1;
            }
        } else {
            struct wl_surf *cs = surf_get(c, id);
            if (cs && cs->sub && hit_test_sub_rec(c, cs, ox + cs->sub->c_x, oy + cs->sub->c_y,
                                                  lx, ly, out_sid, out_ox, out_oy, depth + 1)) {
                return 1;
            }
        }
    }
    if (s->c_stack.n == 0) {
        if (s->sub && !s->c_input_empty) {
            int32_t lw = 0, lh = 0;
            if (surf_log_size(s, &lw, &lh) && lx >= ox && lx < ox + lw && ly >= oy && ly < oy + lh) {
                *out_sid = s->id; *out_ox = ox; *out_oy = oy;
                return 1;
            }
        } else if (!s->sub) {
            *out_sid = s->id; *out_ox = ox; *out_oy = oy;
            return 1;
        }
    }
    return 0;
}

uint32_t hit_test_root(struct wl_client *c, uint32_t root_id, int32_t s120,
                       float px, float py, float *out_ox_px, float *out_oy_px) {
    struct wl_surf *root = surf_get(c, root_id);
    double sc = s120 > 0 ? (double)s120 : 120.0;
    int32_t rgx = root ? root->c_gx : 0, rgy = root ? root->c_gy : 0;
    float def_ox = (float)(-(double)rgx * sc / 120.0);
    float def_oy = (float)(-(double)rgy * sc / 120.0);
    if (!root || root->c_stack.n == 0) { *out_ox_px = def_ox; *out_oy_px = def_oy; return root_id; }
    double lx = (double)px * 120.0 / sc;
    double ly = (double)py * 120.0 / sc;
    uint32_t sid = root_id;
    int32_t ox = -rgx, oy = -rgy;
    if (hit_test_sub_rec(c, root, -rgx, -rgy, lx, ly, &sid, &ox, &oy, 0)) {
        *out_ox_px = (float)((double)ox * sc / 120.0);
        *out_oy_px = (float)((double)oy * sc / 120.0);
        return sid;
    }
    *out_ox_px = def_ox; *out_oy_px = def_oy;
    return root_id;
}

int find_popup_at(int win_idx, float px, float py) {
    int best = -1;
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != win_idx || !p->mapped || p->done_sent) continue;
        if (px >= (float)p->phys_x && px < (float)(p->phys_x + p->phys_w) &&
            py >= (float)p->phys_y && py < (float)(p->phys_y + p->phys_h)) {
            if (best < 0 || p->order > g_popups[best].order) best = i;
        }
    }
    return best;
}

/* --- Tablet (zwp_tablet_manager_v2) helpers --- */

void tablet_seat_announce(struct wl_client *c, uint32_t seat_obj_id) {
    if (!c || !c->in_use || c->dead) return;
    uint32_t tab_id = srv_offer_new(c, 0, 0, -1, 0, OBJ_TABLET);
    if (!tab_id) return;
    wl_send_raw(c, seat_obj_id, 0, &tab_id, 4, -1); /* zwp_tablet_seat_v2.tablet_added */
    {
        struct msg_buf m = {.n = 0};
        mb_str(&m, "Oronix Stylus");
        wl_send_raw(c, tab_id, 0, m.b, m.n, -1); /* zwp_tablet_v2.name */
    }
    wl_send_raw(c, tab_id, 3, NULL, 0, -1); /* zwp_tablet_v2.done */

    static const uint32_t types[2] = { 0x140U, 0x141U }; /* pen, eraser */
    static const uint32_t caps[3] = { 1U, 2U, 3U };      /* tilt, pressure, distance */
    for (int k = 0; k < 2; k++) {
        uint32_t tid = srv_offer_new(c, 0, 0, -1, 0, OBJ_TABLET_TOOL);
        if (!tid) break;
        struct srv_obj *so = srv_obj_get(c, tid);
        struct wl_tablet_tool *tool = calloc(1, sizeof(*tool));
        if (!so || !tool) {
            free(tool);
            if (so) so->id = 0;
            break;
        }
        tool->tool_id = tid;
        tool->tablet_id = tab_id;
        tool->tool_kind = (uint8_t)k;
        so->tool = tool;

        wl_send_raw(c, seat_obj_id, 1, &tid, 4, -1); /* zwp_tablet_seat_v2.tool_added */
        wl_send_raw(c, tid, 0, &types[k], 4, -1);    /* zwp_tablet_tool_v2.type */
        {
            struct msg_buf m = {.n = 0};
            mb_u32(&m, 0U);
            mb_u32(&m, (uint32_t)(k + 1));
            wl_send_raw(c, tid, 1, m.b, m.n, -1); /* zwp_tablet_tool_v2.hardware_serial */
        }
        for (int ci = 0; ci < 3; ci++) {
            wl_send_raw(c, tid, 3, &caps[ci], 4, -1); /* zwp_tablet_tool_v2.capability */
        }
        wl_send_raw(c, tid, 4, NULL, 0, -1); /* zwp_tablet_tool_v2.done */
    }
}

void tablet_tool_leave(struct wl_client *c, struct wl_tablet_tool *t, uint32_t time_ms, int send_events) {
    if (!c || !t || !t->focused_surf) return;
    if (send_events && c->in_use && !c->dead) {
        if (t->tip_down) {
            wl_send_raw(c, t->tool_id, 9, NULL, 0, -1); /* zwp_tablet_tool_v2.up */
        }
        if (t->btns) {
            static const uint32_t codes[2] = { 0x14bU, 0x14cU }; /* BTN_STYLUS, BTN_STYLUS2 */
            for (int b = 0; b < 2; b++) {
                if (!(t->btns & (1U << b))) continue;
                struct msg_buf m = {.n = 0};
                mb_u32(&m, next_serial());
                mb_u32(&m, codes[b]);
                mb_u32(&m, 0U); /* released */
                wl_send_raw(c, t->tool_id, 17, m.b, m.n, -1); /* zwp_tablet_tool_v2.button */
            }
        }
        wl_send_raw(c, t->tool_id, 7, NULL, 0, -1); /* zwp_tablet_tool_v2.proximity_out */
        wl_send_raw(c, t->tool_id, 18, &time_ms, 4, -1); /* zwp_tablet_tool_v2.frame */
    }
    uint32_t old_csid = t->cursor_surf_id;
    t->focused_surf = 0;
    t->prox_in_serial = 0;
    t->cursor_surf_id = 0;
    t->cursor_hx = 0;
    t->cursor_hy = 0;
    t->cursor_mode = WL_CURSOR_UNSET;
    t->tip_down = 0;
    t->btns = 0;
    t->grab_surf = 0;
    t->grab_ox = 0.0f;
    t->grab_oy = 0.0f;
    t->grab_popup = 0;
    if (old_csid) cursor_release_surf_dmabuf_if_unused(c, old_csid);
    cursor_on_tablet_tool_gone(c, t->tool_id);
}

void tablet_leave_surface(struct wl_client *c, uint32_t surf_id, int send_events) {
    if (!c || !c->srv_objs || !surf_id) return;
    uint32_t tms = now_ms();
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &c->srv_objs[i];
        if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
            (so->tool->focused_surf == surf_id || so->tool->grab_surf == surf_id)) {
            tablet_tool_leave(c, so->tool, tms, send_events);
        }
    }
}

void tablet_leave_root(struct wl_client *c, uint32_t root_id, int send_events) {
    if (!c || !c->srv_objs || !root_id) return;
    uint32_t tms = now_ms();
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &c->srv_objs[i];
        if (so->id && so->type == OBJ_TABLET_TOOL && so->tool && so->tool->focused_surf &&
            surf_in_root(c, so->tool->focused_surf, root_id)) {
            tablet_tool_leave(c, so->tool, tms, send_events);
        }
    }
}

int client_has_tablet(struct wl_client *c) {
    if (!c || !c->in_use || c->dead || !c->srv_objs) return 0;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &c->srv_objs[i];
        if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
            so->tool->tablet_id && srv_obj_get(c, so->tool->tablet_id)) {
            return 1;
        }
    }
    return 0;
}
