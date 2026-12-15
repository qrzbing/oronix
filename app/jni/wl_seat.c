#include "wlbridge_priv.h"

/* --- Clipboard (wl_data_device_manager) helpers --- */

const char *const HOST_CLIP_MIMES[4] = {
    "text/plain;charset=utf-8", "UTF8_STRING", "text/plain", "TEXT",
};

int is_host_text_mime(const char *m) {
    if (!m) return 0;
    for (size_t i = 0; i < sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]); i++) {
        if (strcmp(m, HOST_CLIP_MIMES[i]) == 0) return 1;
    }
    return 0;
}

static const char *pick_best_text_mime(const char mimes[MAX_MIMES][MAX_MIME_LEN], int n) {
    for (size_t p = 0; p < 3; p++) {
        for (int i = 0; i < n; i++) {
            if (strcmp(mimes[i], HOST_CLIP_MIMES[p]) == 0) return mimes[i];
        }
    }
    return NULL;
}

void clip_read_abort(void) {
    if (g_clip_read.fd >= 0) { close(g_clip_read.fd); g_clip_read.fd = -1; }
    free(g_clip_read.buf);
    memset(&g_clip_read, 0, sizeof(g_clip_read));
    g_clip_read.fd = -1;
}

int cancel_data_src(struct wl_client *c, uint32_t src_id) {
    struct wl_obj *so = obj_get(c, src_id);
    if (!so || so->type != OBJ_DATA_SRC) return 0;
    wl_send_raw(c, src_id, so->aux ? 1 : 2, NULL, 0, -1); /* ext_data_control_source/wl_data_source.cancelled */
    return 1;
}

void cancel_client_selection_source(void) {
    if (g_sel.kind != 1) return;
    if (g_sel.src_cidx >= 0 && g_sel.src_cidx < MAX_CLIENTS) {
        struct wl_client *sc = &g_clients[g_sel.src_cidx];
        if (sc->in_use && !sc->dead && cancel_data_src(sc, g_sel.src_id)) {
            flush_or_wake(sc);
        }
    }
}

int send_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc) {
    uint16_t sel_op = is_dc ? 1 : 5;
    if (g_sel.kind == 0 || g_sel.nmimes <= 0) {
        uint32_t zero = 0;
        wl_send_raw(c, dev_id, sel_op, &zero, 4, -1);
        return 1;
    }
    uint32_t oid = srv_offer_new(c, g_sel.gen, g_sel.kind == 2, g_sel.src_cidx, g_sel.src_id,
                                 is_dc ? OBJ_DC_OFFER : OBJ_DATA_OFFER);
    if (!oid) return 0;
    wl_send_raw(c, dev_id, 0, &oid, 4, -1); /* data_offer */
    for (int k = 0; k < g_sel.nmimes; k++) {
        struct msg_buf m = {.n = 0};
        mb_str(&m, g_sel.mimes[k]);
        wl_send_raw(c, oid, 0, m.b, m.n, -1); /* offer */
    }
    wl_send_raw(c, dev_id, sel_op, &oid, 4, -1); /* selection */
    return 1;
}

void send_selection_to_client(struct wl_client *c, int force) {
    if (!c || !c->in_use || c->dead || !c->focused_kb_surf) return;
    if (!force && c->sel_sent_focused && c->last_sel_gen == g_sel.gen) return;
    int sent = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_DATA_DEV && !c->objs[i].aux && send_selection_to_dev(c, i, 0)) {
            sent = 1;
        }
    }
    if (sent || g_sel.kind == 0) {
        c->last_sel_gen = g_sel.gen;
        c->sel_sent_focused = 1;
    }
}

void broadcast_selection_to_focused(void) {
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct wl_client *c = &g_clients[i];
        if (!c->in_use || c->dead) continue;
        int dirty = 0;
        if (c->focused_kb_surf) { send_selection_to_client(c, 1); dirty = 1; }
        for (uint32_t j = 1; j < c->objs_hi; j++) {
            if (c->objs[j].type == OBJ_DATA_DEV && c->objs[j].aux && send_selection_to_dev(c, j, 1)) {
                dirty = 1;
            }
        }
        if (dirty) flush_or_wake(c);
    }
}

void maybe_start_clip_sync(void) {
    if (g_sel.kind != 1 || g_sel.sync_started) return;
    const char *mime = pick_best_text_mime(g_sel.mimes, g_sel.nmimes);
    if (!mime) return;
    struct wl_client *sc = &g_clients[g_sel.src_cidx];
    if (!sc->in_use || sc->dead) return;
    struct wl_obj *so = obj_get(sc, g_sel.src_id);
    if (!so || so->type != OBJ_DATA_SRC) return;
    int pfd[2];
    if (pipe2(pfd, O_NONBLOCK | O_CLOEXEC) != 0) return;
    clip_read_abort();
    g_clip_read.fd = pfd[0];
    g_clip_read.gen = g_sel.gen;
    g_sel.sync_started = 1;
    struct msg_buf m = {.n = 0};
    mb_str(&m, mime);
    wl_send_raw(sc, g_sel.src_id, so->aux ? 0 : 1, m.b, m.n, pfd[1]); /* send */
    close(pfd[1]);
}

void start_clip_write(int fd, const uint8_t *data, size_t len) {
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n > 0) { off += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        close(fd);
        return;
    }
    if (off >= len || g_nclip_writes >= MAX_CLIP_WRITES) {
        close(fd);
        return;
    }
    uint8_t *cp = malloc(len - off);
    if (!cp) { close(fd); return; }
    memcpy(cp, data + off, len - off);
    g_clip_writes[g_nclip_writes++] = (struct clip_write){ .fd = fd, .buf = cp, .len = len - off, .off = 0 };
}

void on_data_source_gone(int cidx, uint32_t src_id) {
    if (g_sel.kind != 1 || g_sel.src_cidx != cidx) return;
    if (src_id != 0 && g_sel.src_id != src_id) return;
    /* Keep copied UTF-8 alive as host selection if already synced, matching Android clipboard persistence */
    if (g_host_clip && g_host_clip_len > 0 && g_host_clip_gen == g_sel.gen) {
        g_sel.kind = 2;
        g_sel.gen++;
        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
        for (int i = 0; i < g_sel.nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[i]);
    } else {
        g_sel.kind = 0;
        g_sel.gen++;
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
}

/* --- Text input (zwp_text_input_v3) helpers --- */

size_t utf8_clamp(const uint8_t *s, size_t len, size_t max) {
    if (len <= max) return len;
    size_t n = max;
    while (n > 0 && (s[n] & 0xC0) == 0x80) n--;
    return n > 0 ? n : max;
}

void send_ti_str(struct wl_client *c, uint32_t ti_id, uint16_t op,
                        const uint8_t *s, size_t len, int has_cursor, int32_t cb, int32_t ce) {
    uint8_t buf[4096];
    if (len > 4000) len = utf8_clamp(s, len, 4000);
    uint32_t slen = (uint32_t)len + 1U;
    size_t pad = align4(slen);
    size_t pos = 0;
    memcpy(buf + pos, &slen, 4); pos += 4;
    for (size_t i = 0; i < len; i++) buf[pos + i] = s[i] ? s[i] : ' ';
    memset(buf + pos + len, 0, pad - len);
    pos += pad;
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
        ti->p_state = 0;
        if (was && wid > 0) queue_cb_ints(CB_IME_STATE, wid, 0, 0, 0, 0, 0);
    }
}

static void send_keyboard_enter(struct wl_client *c, uint32_t surf_id) {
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
        mb_u32(&mm, c->mods_depressed); mb_u32(&mm, 0);
        mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
        wl_send_raw(c, i, 4, mm.b, mm.n, -1); /* wl_keyboard.modifiers */
    }
    send_ti_enter(c, surf_id);
    send_selection_to_client(c, 0);
}

void send_keyboard_leave(struct wl_client *c, uint32_t surf_id) {
    send_ti_leave(c, surf_id);
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser);
        mb_u32(&m, surf_id);
        wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_keyboard.leave */
    }
    c->sel_sent_focused = 0;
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

void send_pointer_frame(struct wl_client *c) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_POINTER && c->objs[i].ver >= 5) {
            wl_send_raw(c, i, 5, NULL, 0, -1);
        }
    }
}

void send_pointer_leave(struct wl_client *c, uint32_t surf_id) {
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
}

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

