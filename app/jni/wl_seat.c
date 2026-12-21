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

void clip_write_close(struct clip_write *cw) {
    if (cw->fd >= 0) { close(cw->fd); cw->fd = -1; }
    if (cw->src_fd >= 0) { close(cw->src_fd); cw->src_fd = -1; }
    free(cw->buf);
    cw->buf = NULL;
}

int clip_write_step(struct clip_write *cw) {
    size_t budget = 256 * 1024;
    for (;;) {
        if (cw->off < cw->len) {
            ssize_t n = write(cw->fd, cw->buf + cw->off, cw->len - cw->off);
            if (n > 0) {
                cw->off += (size_t)n;
                if (cw->off >= cw->len && cw->src_fd < 0) return 1;
                if ((size_t)n >= budget) return 0;
                budget -= (size_t)n;
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
            return 1;
        }
        if (cw->src_fd < 0) return 1;
        ssize_t r = read(cw->src_fd, cw->buf, cw->cap);
        if (r > 0) {
            cw->off = 0;
            cw->len = (size_t)r;
            continue;
        }
        if (r < 0 && errno == EINTR) continue;
        return 1; /* EOF or read error */
    }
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
    g_clip_writes[g_nclip_writes++] = (struct clip_write){
        .fd = fd, .src_fd = -1, .buf = cp, .len = len - off, .off = 0, .cap = len - off,
    };
}

void start_clip_write_file(int fd, const char *path) {
    if (!path || !path[0]) { close(fd); return; }
    int sfd = open(path, O_RDONLY | O_CLOEXEC);
    if (sfd < 0) { close(fd); return; }
    struct stat st;
    if (fstat(sfd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(sfd); close(fd); return;
    }
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    uint8_t *buf = malloc(CLIP_FILE_CHUNK);
    if (!buf) { close(sfd); close(fd); return; }
    struct clip_write cw = {
        .fd = fd, .src_fd = sfd, .buf = buf, .len = 0, .off = 0, .cap = CLIP_FILE_CHUNK,
    };
    if (clip_write_step(&cw) || g_nclip_writes >= MAX_CLIP_WRITES) {
        clip_write_close(&cw);
        return;
    }
    g_clip_writes[g_nclip_writes++] = cw;
}

/* --- Host-to-Wayland Drag & Drop (wl_data_device v3) helpers --- */

uint32_t find_client_data_dev(struct wl_client *c, uint8_t *out_ver) {
    if (!c || !c->in_use || c->dead) return 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_DATA_DEV && !c->objs[i].aux) {
            if (out_ver) *out_ver = c->objs[i].ver;
            return i;
        }
    }
    return 0;
}

static void dnd_drop_free(struct wl_dnd_drop *d) {
    if (!d || !d->in_use) return;
    for (int i = 0; i < d->nentries; i++) {
        free(d->entries[i].data);
        free(d->entries[i].file_path);
    }
    memset(d, 0, sizeof(*d));
}

struct wl_dnd_drop *dnd_drop_find(int cidx, uint32_t offer_id, uint32_t gen) {
    if (!gen) return NULL;
    for (int i = 0; i < MAX_DND_DROPS; i++) {
        struct wl_dnd_drop *d = &g_dnd_drops[i];
        if (d->in_use && d->gen == gen && d->client_idx == cidx && d->offer_id == offer_id) {
            return d;
        }
    }
    return NULL;
}

struct wl_dnd_drop *dnd_drop_alloc(void) {
    static uint32_t drop_seq = 1;
    int slot = -1;
    for (int i = 0; i < MAX_DND_DROPS; i++) {
        if (!g_dnd_drops[i].in_use) { slot = i; break; }
    }
    if (slot < 0) {
        for (int pass = 0; pass < 2 && slot < 0; pass++) {
            for (int i = 0; i < MAX_DND_DROPS; i++) {
                if (pass == 0 && !g_dnd_drops[i].finished) continue;
                if (slot < 0 || (int32_t)(g_dnd_drops[i].seq - g_dnd_drops[slot].seq) < 0) {
                    slot = i;
                }
            }
        }
        dnd_drop_free(&g_dnd_drops[slot]);
    }
    struct wl_dnd_drop *d = &g_dnd_drops[slot];
    memset(d, 0, sizeof(*d));
    d->in_use = 1;
    d->seq = drop_seq++;
    return d;
}

void dnd_drop_release(int cidx, uint32_t offer_id, uint32_t gen) {
    struct wl_dnd_drop *d = dnd_drop_find(cidx, offer_id, gen);
    if (d) dnd_drop_free(d);
}

uint32_t dnd_send_offer_and_enter(struct wl_client *c, uint32_t dev_id, uint8_t dev_ver,
                                  uint32_t surf_id, int32_t fx, int32_t fy,
                                  const char *const *mimes, int nmimes,
                                  uint32_t gen, uint32_t *out_serial) {
    uint32_t oid = srv_offer_new(c, gen, 1, -1, 0, OBJ_DND_OFFER);
    if (!oid) return 0;
    struct srv_obj *so = srv_obj_get(c, oid);
    if (so) so->ver = dev_ver;
    wl_send_raw(c, dev_id, 0, &oid, 4, -1); /* wl_data_device.data_offer */
    for (int i = 0; i < nmimes; i++) {
        if (!mimes[i] || !mimes[i][0]) continue;
        struct msg_buf m = {.n = 0};
        mb_str(&m, mimes[i]);
        wl_send_raw(c, oid, 0, m.b, m.n, -1); /* wl_data_offer.offer */
    }
    if (dev_ver >= 3) {
        uint32_t act = 1U; /* WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY */
        wl_send_raw(c, oid, 1, &act, 4, -1); /* wl_data_offer.source_actions */
        wl_send_raw(c, oid, 2, &act, 4, -1); /* wl_data_offer.action */
    }
    uint32_t ser = next_serial();
    struct msg_buf em = {.n = 0};
    mb_u32(&em, ser);
    mb_u32(&em, surf_id);
    mb_i32(&em, fx);
    mb_i32(&em, fy);
    mb_u32(&em, oid);
    wl_send_raw(c, dev_id, 1, em.b, em.n, -1); /* wl_data_device.enter */
    if (out_serial) *out_serial = ser;
    return oid;
}

void dnd_send_motion(struct wl_client *c, uint32_t dev_id, uint32_t time_ms, int32_t fx, int32_t fy) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, time_ms);
    mb_i32(&m, fx);
    mb_i32(&m, fy);
    wl_send_raw(c, dev_id, 3, m.b, m.n, -1); /* wl_data_device.motion */
}

void dnd_hover_cancel(int send_leave) {
    if (!g_dnd.active) return;
    int cidx = g_dnd.client_idx;
    uint32_t dev_id = g_dnd.data_dev_id;
    memset(&g_dnd, 0, sizeof(g_dnd));
    if (send_leave && cidx >= 0 && cidx < MAX_CLIENTS) {
        struct wl_client *c = &g_clients[cidx];
        if (c->in_use && !c->dead) {
            struct wl_obj *d = obj_get(c, dev_id);
            if (d && d->type == OBJ_DATA_DEV && !d->aux) {
                wl_send_raw(c, dev_id, 2, NULL, 0, -1); /* wl_data_device.leave */
                flush_or_wake(c);
            }
        }
    }
}

void dnd_on_client_destroy(int cidx) {
    if (g_dnd.active && g_dnd.client_idx == cidx) {
        memset(&g_dnd, 0, sizeof(g_dnd));
    }
    for (int i = 0; i < MAX_DND_DROPS; i++) {
        if (g_dnd_drops[i].in_use && g_dnd_drops[i].client_idx == cidx) {
            dnd_drop_free(&g_dnd_drops[i]);
        }
    }
}

void dnd_on_win_destroy(int win_idx, int send_leave) {
    if (g_dnd.active && g_dnd.win_idx == win_idx) {
        dnd_hover_cancel(send_leave);
    }
}

void dnd_on_surface_destroy(int cidx, uint32_t surf_id, int send_leave) {
    if (g_dnd.active && g_dnd.client_idx == cidx && g_dnd.target_surf == surf_id) {
        dnd_hover_cancel(send_leave);
    }
}

void dnd_reset_all(void) {
    memset(&g_dnd, 0, sizeof(g_dnd));
    for (int i = 0; i < MAX_DND_DROPS; i++) dnd_drop_free(&g_dnd_drops[i]);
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
    t->focused_surf = 0;
    t->tip_down = 0;
    t->btns = 0;
    t->grab_surf = 0;
    t->grab_ox = 0.0f;
    t->grab_oy = 0.0f;
    t->grab_popup = 0;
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

