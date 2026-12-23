#include "wlbridge_priv.h"

/* --- Clipboard & Drag-and-Drop global state --- */
struct wl_sel g_sel;
struct wl_sel g_prim_sel;
char g_clip_dir[256];
struct wl_host_clip_file g_host_clip_files[MAX_HOST_CLIP_FILES];
int g_nhost_clip_files;
uint8_t *g_host_clip;
size_t g_host_clip_len;
uint32_t g_host_clip_gen;
struct clip_read g_clip_read = { .fd = -1, .out_fd = -1 };
struct clip_write g_clip_writes[MAX_CLIP_WRITES];
int g_nclip_writes;
struct wl_dnd_hover g_dnd;
struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];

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

const char *find_host_clip_file(const char *mime) {
    if (!mime || !mime[0]) return NULL;
    for (int i = 0; i < g_nhost_clip_files; i++) {
        if (strcmp(g_host_clip_files[i].mime, mime) == 0 && g_host_clip_files[i].path[0]) {
            return g_host_clip_files[i].path;
        }
    }
    return NULL;
}

void clear_host_clip_files(void) {
    memset(g_host_clip_files, 0, sizeof(g_host_clip_files));
    g_nhost_clip_files = 0;
}

int populate_host_sel_mimes(void) {
    int n = 0;
    for (int i = 0; i < g_nhost_clip_files && n < MAX_CLIP_MIMES; i++) {
        if (g_host_clip_files[i].mime[0] && g_host_clip_files[i].path[0]) {
            snprintf(g_sel.mimes[n++], MAX_MIME_LEN, "%s", g_host_clip_files[i].mime);
        }
    }
    if (g_host_clip && g_host_clip_len > 0) {
        int nt = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
        for (int i = 0; i < nt && n < MAX_CLIP_MIMES; i++) {
            int dup = 0;
            for (int k = 0; k < n; k++) {
                if (strcmp(g_sel.mimes[k], HOST_CLIP_MIMES[i]) == 0) { dup = 1; break; }
            }
            if (!dup) snprintf(g_sel.mimes[n++], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[i]);
        }
    }
    g_sel.nmimes = n;
    return n;
}

static int ascii_ieq(const char *a, const char *b) {
    if (!a || !b) return 0;
    while (*a && *b) {
        unsigned char ca = (unsigned char)*a++;
        unsigned char cb = (unsigned char)*b++;
        if (ca >= 'A' && ca <= 'Z') ca = (unsigned char)(ca + ('a' - 'A'));
        if (cb >= 'A' && cb <= 'Z') cb = (unsigned char)(cb + ('a' - 'A'));
        if (ca != cb) return 0;
    }
    return *a == '\0' && *b == '\0';
}

/* Matches ClipboardLogic.selectGuestSyncTarget priority exactly:
 * returns 0=none, 1=plain text, 2=raster image. */
static int pick_best_sync_mime(const char mimes[MAX_CLIP_MIMES][MAX_MIME_LEN], int n,
                               const char **out_raw, const char **out_canon, const char **out_ext) {
    int best_text_rank = 100;
    const char *best_text_raw = NULL;
    int best_img_rank = 100;
    const char *best_img_raw = NULL;
    const char *best_img_canon = NULL;
    const char *best_img_ext = NULL;

    for (int i = 0; i < n; i++) {
        const char *m = mimes[i];
        if (!m[0]) continue;

        int tr = -1;
        if (ascii_ieq(m, "text/plain;charset=utf-8") || ascii_ieq(m, "text/plain; charset=utf-8")) tr = 0;
        else if (strcmp(m, "UTF8_STRING") == 0) tr = 1;
        else if (ascii_ieq(m, "text/plain")) tr = 2;
        if (tr >= 0) {
            if (tr < best_text_rank) {
                best_text_rank = tr;
                best_text_raw = m;
            }
            continue;
        }

        int ir = -1;
        const char *canon = NULL;
        const char *ext = NULL;
        if (ascii_ieq(m, "image/png")) { ir = 0; canon = "image/png"; ext = "png"; }
        else if (ascii_ieq(m, "image/jpeg")) { ir = 1; canon = "image/jpeg"; ext = "jpg"; }
        else if (ascii_ieq(m, "image/jpg")) { ir = 2; canon = "image/jpeg"; ext = "jpg"; }
        else if (ascii_ieq(m, "image/webp")) { ir = 3; canon = "image/webp"; ext = "webp"; }
        else if (ascii_ieq(m, "image/gif")) { ir = 4; canon = "image/gif"; ext = "gif"; }
        else if (ascii_ieq(m, "image/bmp")) { ir = 5; canon = "image/bmp"; ext = "bmp"; }
        else if (ascii_ieq(m, "image/x-bmp")) { ir = 6; canon = "image/bmp"; ext = "bmp"; }
        else if (ascii_ieq(m, "image/x-ms-bmp")) { ir = 7; canon = "image/bmp"; ext = "bmp"; }
        if (ir >= 0 && ir < best_img_rank) {
            best_img_rank = ir;
            best_img_raw = m;
            best_img_canon = canon;
            best_img_ext = ext;
        }
    }

    if (best_text_raw) {
        if (out_raw) *out_raw = best_text_raw;
        if (out_canon) *out_canon = "text/plain";
        if (out_ext) *out_ext = NULL;
        return 1;
    }
    if (best_img_raw) {
        if (out_raw) *out_raw = best_img_raw;
        if (out_canon) *out_canon = best_img_canon;
        if (out_ext) *out_ext = best_img_ext;
        return 2;
    }
    return 0;
}

static void fill_random_hex32(char out[33]) {
    static const char hex[] = "0123456789abcdef";
    static uint64_t fallback_seq = 1;
    uint8_t rnd[16];
    size_t got = 0;
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        while (got < sizeof(rnd)) {
            ssize_t r = read(fd, rnd + got, sizeof(rnd) - got);
            if (r > 0) { got += (size_t)r; continue; }
            if (r < 0 && errno == EINTR) continue;
            break;
        }
        close(fd);
    }
    if (got < sizeof(rnd)) {
        uint64_t t = now_us();
        uint64_t c = ((uint64_t)(uint32_t)getpid() << 32) ^ (++fallback_seq * 0x9e3779b97f4a7c15ULL);
        uint64_t a = t ^ (c * 0xbf58476d1ce4e5b9ULL);
        uint64_t b = (t * 0x94d049bb133111ebULL) ^ c;
        memcpy(rnd, &a, 8);
        memcpy(rnd + 8, &b, 8);
    }
    for (int i = 0; i < 16; i++) {
        out[i * 2] = hex[rnd[i] >> 4];
        out[i * 2 + 1] = hex[rnd[i] & 0x0f];
    }
    out[32] = '\0';
}

void clip_read_abort(void) {
    if (g_clip_read.fd >= 0) { close(g_clip_read.fd); g_clip_read.fd = -1; }
    if (g_clip_read.out_fd >= 0) { close(g_clip_read.out_fd); g_clip_read.out_fd = -1; }
    if (g_clip_read.is_file && g_clip_read.tmp_path[0]) {
        unlink(g_clip_read.tmp_path);
    }
    free(g_clip_read.buf);
    memset(&g_clip_read, 0, sizeof(g_clip_read));
    g_clip_read.fd = -1;
    g_clip_read.out_fd = -1;
}

int cancel_data_src(struct wl_client *c, uint32_t src_id) {
    if (!c || c->is_box64) return 0; /* Box64 0.4.4 does not wrap wl_data_source_listener */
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
        if (g_allow_data_control) {
            for (uint32_t j = 1; j < c->objs_hi; j++) {
                if (c->objs[j].type == OBJ_DATA_DEV && c->objs[j].aux && send_selection_to_dev(c, j, 1)) {
                    dirty = 1;
                }
            }
        }
        if (dirty) flush_or_wake(c);
    }
}

/* --- Primary selection (zwp_primary_selection_v1) helpers ---
 * Strictly isolated from g_sel and Android clipboard: never syncs or emits CB_CLIP_*. */

int cancel_prim_src(struct wl_client *c, uint32_t src_id) {
    if (!c || c->is_box64) return 0;
    struct wl_obj *so = obj_get(c, src_id);
    if (!so || (so->type != OBJ_PRIM_SRC && !(so->type == OBJ_DATA_SRC && so->aux != 0))) return 0;
    wl_send_raw(c, src_id, 1, NULL, 0, -1); /* zwp_primary_selection_source / data_control_source.cancelled */
    return 1;
}

void cancel_prim_selection_source(void) {
    if (g_prim_sel.kind != 1) return;
    if (g_prim_sel.src_cidx >= 0 && g_prim_sel.src_cidx < MAX_CLIENTS) {
        struct wl_client *sc = &g_clients[g_prim_sel.src_cidx];
        if (sc->in_use && !sc->dead && cancel_prim_src(sc, g_prim_sel.src_id)) {
            flush_or_wake(sc);
        }
    }
}

int send_prim_selection_to_dev(struct wl_client *c, uint32_t dev_id, int is_dc) {
    uint16_t sel_op = is_dc ? 3 : 1; /* data_control_device.primary_selection : zwp_primary_selection_device.selection */
    if (g_prim_sel.kind == 0 || g_prim_sel.nmimes <= 0) {
        uint32_t zero = 0;
        wl_send_raw(c, dev_id, sel_op, &zero, 4, -1);
        return 1;
    }
    uint32_t oid = srv_offer_new(c, g_prim_sel.gen, 0, g_prim_sel.src_cidx, g_prim_sel.src_id,
                                 is_dc ? OBJ_DC_PRIM_OFFER : OBJ_PRIM_OFFER);
    if (!oid) return 0;
    wl_send_raw(c, dev_id, 0, &oid, 4, -1); /* data_offer */
    for (int k = 0; k < g_prim_sel.nmimes; k++) {
        struct msg_buf m = {.n = 0};
        mb_str(&m, g_prim_sel.mimes[k]);
        wl_send_raw(c, oid, 0, m.b, m.n, -1); /* offer */
    }
    wl_send_raw(c, dev_id, sel_op, &oid, 4, -1); /* selection / primary_selection */
    return 1;
}

void send_prim_selection_to_client(struct wl_client *c, int force) {
    if (!c || !c->in_use || c->dead || !c->focused_kb_surf) return;
    if (!force && c->prim_sel_sent_focused && c->last_prim_sel_gen == g_prim_sel.gen) return;
    int sent = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == OBJ_PRIM_DEV && send_prim_selection_to_dev(c, i, 0)) {
            sent = 1;
        }
    }
    if (sent || g_prim_sel.kind == 0) {
        c->last_prim_sel_gen = g_prim_sel.gen;
        c->prim_sel_sent_focused = 1;
    }
}

void broadcast_prim_selection_to_focused(void) {
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct wl_client *c = &g_clients[i];
        if (!c->in_use || c->dead) continue;
        int dirty = 0;
        if (c->focused_kb_surf) { send_prim_selection_to_client(c, 1); dirty = 1; }
        if (g_allow_data_control) {
            for (uint32_t j = 1; j < c->objs_hi; j++) {
                if (dc_supports_prim(&c->objs[j]) && send_prim_selection_to_dev(c, j, 1)) {
                    dirty = 1;
                }
            }
        }
        if (dirty) flush_or_wake(c);
    }
}

void on_prim_source_gone(int cidx, uint32_t src_id) {
    if (g_prim_sel.kind != 1 || g_prim_sel.src_cidx != cidx) return;
    if (src_id != 0 && g_prim_sel.src_id != src_id) return;
    memset(&g_prim_sel, 0, sizeof(g_prim_sel));
    g_prim_sel.gen = next_serial();
    broadcast_prim_selection_to_focused();
}

void maybe_start_clip_sync(void) {
    if (g_sel.kind != 1 || g_sel.sync_started) return;
    const char *raw_mime = NULL;
    const char *canon_mime = NULL;
    const char *ext = NULL;
    int kind = pick_best_sync_mime(g_sel.mimes, g_sel.nmimes, &raw_mime, &canon_mime, &ext);
    if (kind == 0 || !raw_mime) return;
    if (kind == 2 && (!g_clip_dir[0] || !ext)) return;
    struct wl_client *sc = &g_clients[g_sel.src_cidx];
    if (!sc->in_use || sc->dead || sc->is_box64) return;
    struct wl_obj *so = obj_get(sc, g_sel.src_id);
    if (!so || so->type != OBJ_DATA_SRC) return;

    int out_fd = -1;
    char tmp_path[256];
    char final_path[256];
    tmp_path[0] = '\0';
    final_path[0] = '\0';

    if (kind == 2) {
        static uint32_t tmp_seq = 1;
        if (strlen(g_clip_dir) > sizeof(tmp_path) - 48) return;
        char hex32[33];
        fill_random_hex32(hex32);
        int tn = snprintf(tmp_path, sizeof(tmp_path), "%s/.g-%u-%u.tmp",
                          g_clip_dir, g_sel.gen, tmp_seq++);
        int fn = snprintf(final_path, sizeof(final_path), "%s/g-%s.%s",
                          g_clip_dir, hex32, ext);
        if (tn < 0 || (size_t)tn >= sizeof(tmp_path) ||
            fn < 0 || (size_t)fn >= sizeof(final_path)) {
            return;
        }
        out_fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (out_fd < 0) return;
    }

    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        if (out_fd >= 0) { close(out_fd); unlink(tmp_path); }
        return;
    }
    int rfl = fcntl(pfd[0], F_GETFL, 0);
    if (rfl >= 0) (void)fcntl(pfd[0], F_SETFL, rfl | O_NONBLOCK);

    clip_read_abort();
    uint64_t now = clip_now_ms();
    g_clip_read.fd = pfd[0];
    g_clip_read.is_file = (kind == 2) ? 1 : 0;
    g_clip_read.out_fd = out_fd;
    g_clip_read.gen = g_sel.gen;
    g_clip_read.aborted = 0;
    g_clip_read.start_ms = now;
    g_clip_read.last_rx_ms = now;
    if (kind == 2) {
        snprintf(g_clip_read.mime, sizeof(g_clip_read.mime), "%s", canon_mime);
        memcpy(g_clip_read.tmp_path, tmp_path, sizeof(g_clip_read.tmp_path));
        memcpy(g_clip_read.final_path, final_path, sizeof(g_clip_read.final_path));
    }
    g_sel.sync_started = 1;
    struct msg_buf m = {.n = 0};
    mb_str(&m, raw_mime);
    wl_send_raw(sc, g_sel.src_id, so->aux >= 1 ? 0 : 1, m.b, m.n, pfd[1]); /* send */
    close(pfd[1]);
    flush_or_wake(sc);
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
    /* Keep copied UTF-8 / image alive as host selection if already synced */
    if (g_host_clip_gen == g_sel.gen &&
        ((g_host_clip && g_host_clip_len > 0) || g_nhost_clip_files > 0)) {
        g_sel.kind = 2;
        g_sel.gen = next_serial();
        g_host_clip_gen = g_sel.gen;
        populate_host_sel_mimes();
    } else {
        g_sel.kind = 0;
        g_sel.gen = next_serial();
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
}

void handle_clip_read_ready(short revents) {
    uint8_t tmp[16384];
    size_t tick_bytes = 0;
    int done = 0;
    while (tick_bytes < CLIP_READ_BUDGET) {
        size_t want = sizeof(tmp);
        if (want > CLIP_READ_BUDGET - tick_bytes) want = CLIP_READ_BUDGET - tick_bytes;
        if (!g_clip_read.is_file) {
            if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
            size_t rem_text = MAX_CLIP_BYTES - g_clip_read.len;
            if (want > rem_text) want = rem_text;
        }
        ssize_t n = read(g_clip_read.fd, tmp, want);
        if (n > 0) {
            g_clip_read.last_rx_ms = clip_now_ms();
            tick_bytes += (size_t)n;
            if (g_clip_read.is_file) {
                if (g_clip_read.len + (size_t)n > MAX_CLIP_IMG_BYTES) {
                    g_clip_read.aborted = 1;
                    done = 1;
                    break;
                }
                size_t woff = 0;
                while (woff < (size_t)n) {
                    ssize_t w = write(g_clip_read.out_fd, tmp + woff, (size_t)n - woff);
                    if (w > 0) { woff += (size_t)w; continue; }
                    if (w < 0 && errno == EINTR) continue;
                    g_clip_read.aborted = 1;
                    done = 1;
                    break;
                }
                if (done) break;
                g_clip_read.len += (size_t)n;
            } else {
                if (g_clip_read.len + (size_t)n > g_clip_read.cap) {
                    size_t nc = g_clip_read.cap ? g_clip_read.cap : 4096;
                    while (nc < g_clip_read.len + (size_t)n) nc *= 2;
                    if (nc > MAX_CLIP_BYTES) nc = MAX_CLIP_BYTES;
                    uint8_t *nb = realloc(g_clip_read.buf, nc);
                    if (!nb) { g_clip_read.aborted = 1; done = 1; break; }
                    g_clip_read.buf = nb;
                    g_clip_read.cap = nc;
                }
                memcpy(g_clip_read.buf + g_clip_read.len, tmp, (size_t)n);
                g_clip_read.len += (size_t)n;
                if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
            }
            continue;
        }
        if (n == 0) { done = 1; break; }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        g_clip_read.aborted = 1;
        done = 1;
        break;
    }

    if (!done && (revents & (POLLERR | POLLNVAL))) {
        g_clip_read.aborted = 1;
        done = 1;
    }
    if (!done) return;

    if (g_clip_read.is_file) {
        if (g_clip_read.out_fd >= 0) {
            int cr = close(g_clip_read.out_fd);
            g_clip_read.out_fd = -1;
            if (cr != 0) g_clip_read.aborted = 1;
        }
        if (!g_clip_read.aborted && g_clip_read.len > 0 &&
            g_clip_read.tmp_path[0] && g_clip_read.final_path[0]) {
            if (rename(g_clip_read.tmp_path, g_clip_read.final_path) == 0) {
                g_clip_read.tmp_path[0] = '\0';
                uint32_t cb_gen = g_clip_read.gen;
                char cb_path[256];
                char cb_mime[MAX_MIME_LEN];
                memcpy(cb_path, g_clip_read.final_path, sizeof(cb_path));
                memcpy(cb_mime, g_clip_read.mime, sizeof(cb_mime));

                free(g_host_clip);
                g_host_clip = NULL;
                g_host_clip_len = 0;
                clear_host_clip_files();
                memcpy(g_host_clip_files[0].mime, cb_mime, sizeof(g_host_clip_files[0].mime));
                memcpy(g_host_clip_files[0].path, cb_path, sizeof(g_host_clip_files[0].path));
                g_nhost_clip_files = 1;
                g_host_clip_gen = cb_gen;

                if (g_sel.kind == 0) {
                    g_sel.kind = 2;
                    g_sel.gen = next_serial();
                    g_host_clip_gen = g_sel.gen;
                    populate_host_sel_mimes();
                    broadcast_selection_to_focused();
                }
                queue_cb(CB_CLIP_FILE, (int)cb_gen, cb_path, cb_mime);
            }
        }
    } else if (!g_clip_read.aborted && g_clip_read.len > 0 && g_clip_read.buf) {
        uint8_t *hc = malloc(g_clip_read.len);
        if (hc) {
            memcpy(hc, g_clip_read.buf, g_clip_read.len);
            free(g_host_clip);
            g_host_clip = hc;
            g_host_clip_len = g_clip_read.len;
            clear_host_clip_files();
            g_host_clip_gen = g_clip_read.gen;
        }
        if (g_sel.kind == 0 && g_host_clip && g_host_clip_len > 0) {
            g_sel.kind = 2;
            g_sel.gen = next_serial();
            g_host_clip_gen = g_sel.gen;
            populate_host_sel_mimes();
            broadcast_selection_to_focused();
        }
        queue_cb_bytes(CB_CLIP_SET, 0, g_clip_read.buf, g_clip_read.len, 0, 0, 0);
    }
    clip_read_abort();
}

void data_reset_on_stop(void) {
    clip_read_abort();
    for (int i = 0; i < g_nclip_writes; i++) clip_write_close(&g_clip_writes[i]);
    g_nclip_writes = 0;
    dnd_reset_all();
    free(g_host_clip);
    g_host_clip = NULL;
    g_host_clip_len = 0;
    g_host_clip_gen = 0;
    clear_host_clip_files();
    g_clip_dir[0] = '\0';
    memset(&g_sel, 0, sizeof(g_sel));
    memset(&g_prim_sel, 0, sizeof(g_prim_sel));
}
