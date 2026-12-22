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
