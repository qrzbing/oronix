#include "wlbridge_priv.h"

const char MIN_XKB_KEYMAP[] =
"xkb_keymap {\n"
"xkb_keycodes \"evdev_min\" {\n"
"  minimum = 8; maximum = 255;\n"
"  <ESC> = 9;\n"
"  <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;\n"
"  <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19;\n"
"  <AE11> = 20; <AE12> = 21; <BKSP> = 22; <TAB> = 23;\n"
"  <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28;\n"
"  <AD06> = 29; <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33;\n"
"  <AD11> = 34; <AD12> = 35; <RTRN> = 36; <LCTL> = 37;\n"
"  <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42;\n"
"  <AC06> = 43; <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47;\n"
"  <AC11> = 48; <TLDE> = 49; <LFSH> = 50; <BKSL> = 51;\n"
"  <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55; <AB05> = 56;\n"
"  <AB06> = 57; <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61;\n"
  "  <RTSH> = 62; <KPMU> = 63; <LALT> = 64; <SPCE> = 65; <CAPS> = 66;\n"
  "  <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71;\n"
  "  <FK06> = 72; <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76;\n"
  "  <NMLK> = 77; <KP7> = 79; <KP8> = 80; <KP9> = 81; <KPSU> = 82;\n"
  "  <KP4> = 83; <KP5> = 84; <KP6> = 85; <KPAD> = 86;\n"
  "  <KP1> = 87; <KP2> = 88; <KP3> = 89; <KP0> = 90; <KPDL> = 91;\n"
  "  <FK11> = 95; <FK12> = 96; <KPEN> = 104; <RCTL> = 105; <KPDV> = 106; <RALT> = 108;\n"
  "  <HOME> = 110; <UP> = 111; <PGUP> = 112; <LEFT> = 113; <RGHT> = 114;\n"
  "  <END> = 115; <DOWN> = 116; <PGDN> = 117; <INS> = 118; <DELE> = 119;\n"
  "  <KPEQ> = 125; <KPCO> = 129; <LWIN> = 133; <RWIN> = 134;\n"
"  <I166> = 166; <I167> = 167; <I187> = 187; <I188> = 188;\n"
"  indicator 1 = \"Caps Lock\";\n"
"  indicator 2 = \"Num Lock\";\n"
"  indicator 3 = \"Scroll Lock\";\n"
"};\n"
  "xkb_types \"min\" {\n"
  "  virtual_modifiers NumLock;\n"
  "  type \"ONE_LEVEL\" { modifiers=none; level_name[Level1]=\"Any\"; };\n"
  "  type \"TWO_LEVEL\" { modifiers=Shift; map[Shift]=Level2; level_name[Level1]=\"Base\"; level_name[Level2]=\"Shift\"; };\n"
  "  type \"ALPHABETIC\" {\n"
  "    modifiers=Shift+Lock;\n"
  "    map[Shift]=Level2; map[Lock]=Level2; map[Shift+Lock]=Level1;\n"
  "    level_name[Level1]=\"Base\"; level_name[Level2]=\"Caps\";\n"
  "  };\n"
  "  type \"KEYPAD\" {\n"
  "    modifiers=Shift+NumLock;\n"
  "    map[Shift]=Level2; map[NumLock]=Level2; map[Shift+NumLock]=Level1;\n"
  "    level_name[Level1]=\"Base\"; level_name[Level2]=\"Number\";\n"
  "  };\n"
  "};\n"
  "xkb_compatibility \"min\" {\n"
  "  virtual_modifiers NumLock;\n"
  "  interpret.useModMapMods=AnyLevel;\n"
  "  interpret VoidSymbol { repeat=True; };\n"
  "  interpret Caps_Lock { action=LockMods(modifiers=Lock); };\n"
"  interpret Num_Lock+Any { virtualModifier=NumLock; action=LockMods(modifiers=NumLock); };\n"
"  indicator \"Caps Lock\" { !allowExplicit; whichModState=locked; modifiers=Lock; };\n"
"  indicator \"Num Lock\" { !allowExplicit; whichModState=locked; modifiers=NumLock; };\n"
"  indicator \"Scroll Lock\" { !allowExplicit; whichModState=locked; modifiers=Mod3; };\n"
"};\n"
  "xkb_symbols \"us_min\" {\n"
  "  name[group1]=\"English (US)\";\n"
  "  virtual_modifiers NumLock;\n"
  "  key.type=\"ONE_LEVEL\";\n"
  "  key <ESC> { [ Escape ] }; key <BKSP> { [ BackSpace ] };\n"
  "  key <RTRN> { [ Return ] }; key <SPCE> { [ space ] };\n"
  "  key <CAPS> { [ Caps_Lock ] }; key <NMLK> { [ Num_Lock ] };\n"
  "  key <KPDV> { [ KP_Divide ] }; key <KPMU> { [ KP_Multiply ] };\n"
  "  key <KPSU> { [ KP_Subtract ] }; key <KPAD> { [ KP_Add ] };\n"
  "  key <KPEN> { [ KP_Enter ] }; key <KPEQ> { [ KP_Equal ] };\n"
  "  key <KPCO> { [ KP_Separator ] };\n"
  "  key <I187> { [ parenleft ] }; key <I188> { [ parenright ] };\n"
"  key <LFSH> { [ Shift_L ] }; key <RTSH> { [ Shift_R ] };\n"
"  key <LCTL> { [ Control_L ] }; key <RCTL> { [ Control_R ] };\n"
"  key <LALT> { [ Alt_L ] }; key <RALT> { [ Alt_R ] };\n"
"  key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
"  key <FK01> { [ F1 ] }; key <FK02> { [ F2 ] }; key <FK03> { [ F3 ] }; key <FK04> { [ F4 ] };\n"
"  key <FK05> { [ F5 ] }; key <FK06> { [ F6 ] }; key <FK07> { [ F7 ] }; key <FK08> { [ F8 ] };\n"
"  key <FK09> { [ F9 ] }; key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
"  key <HOME> { [ Home ] }; key <END> { [ End ] }; key <PGUP> { [ Prior ] }; key <PGDN> { [ Next ] };\n"
"  key <INS> { [ Insert ] }; key <DELE> { [ Delete ] };\n"
"  key <UP> { [ Up ] }; key <DOWN> { [ Down ] }; key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] };\n"
"  key <I166> { [ XF86Back ] }; key <I167> { [ XF86Forward ] };\n"
"  key.type=\"TWO_LEVEL\";\n"
"  key <TAB> { [ Tab, ISO_Left_Tab ] };\n"
"  key <TLDE> { [ grave, asciitilde ] };\n"
"  key <AE01> { [ 1, exclam ] }; key <AE02> { [ 2, at ] }; key <AE03> { [ 3, numbersign ] };\n"
"  key <AE04> { [ 4, dollar ] }; key <AE05> { [ 5, percent ] }; key <AE06> { [ 6, asciicircum ] };\n"
"  key <AE07> { [ 7, ampersand ] }; key <AE08> { [ 8, asterisk ] }; key <AE09> { [ 9, parenleft ] };\n"
"  key <AE10> { [ 0, parenright ] }; key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
"  key <AD11> { [ bracketleft, braceleft ] }; key <AD12> { [ bracketright, braceright ] };\n"
"  key <BKSL> { [ backslash, bar ] }; key <AC10> { [ semicolon, colon ] };\n"
"  key <AC11> { [ apostrophe, quotedbl ] }; key <AB08> { [ comma, less ] };\n"
"  key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
"  key.type=\"ALPHABETIC\";\n"
"  key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] }; key <AD04> { [ r, R ] };\n"
"  key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] }; key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] };\n"
"  key <AD09> { [ o, O ] }; key <AD10> { [ p, P ] };\n"
"  key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] }; key <AC04> { [ f, F ] };\n"
"  key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] }; key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] };\n"
"  key <AC09> { [ l, L ] };\n"
"  key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] }; key <AB04> { [ v, V ] };\n"
"  key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] }; key <AB07> { [ m, M ] };\n"
"  key.type=\"KEYPAD\";\n"
"  key <KP7> { [ KP_Home, KP_7 ] }; key <KP8> { [ KP_Up, KP_8 ] }; key <KP9> { [ KP_Prior, KP_9 ] };\n"
"  key <KP4> { [ KP_Left, KP_4 ] }; key <KP5> { [ KP_Begin, KP_5 ] }; key <KP6> { [ KP_Right, KP_6 ] };\n"
"  key <KP1> { [ KP_End, KP_1 ] }; key <KP2> { [ KP_Down, KP_2 ] }; key <KP3> { [ KP_Next, KP_3 ] };\n"
"  key <KP0> { [ KP_Insert, KP_0 ] }; key <KPDL> { [ KP_Delete, KP_Decimal ] };\n"
"  modifier_map Shift { <LFSH>, <RTSH> };\n"
"  modifier_map Lock { <CAPS> };\n"
"  modifier_map Control { <LCTL>, <RCTL> };\n"
"  modifier_map Mod1 { <LALT>, <RALT> };\n"
"  modifier_map Mod2 { <NMLK> };\n"
"  modifier_map Mod4 { <LWIN>, <RWIN> };\n"
"};\n"
"};\n";
const size_t MIN_XKB_KEYMAP_SIZE = sizeof(MIN_XKB_KEYMAP);

static uint32_t g_serial = 1;

int32_t log_to_phys(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int64_t p = (int64_t)v * s120;
    return (int32_t)(p >= 0 ? (p + 60) / 120 : (p - 60) / 120);
}

int32_t phys_to_log(int32_t v, int32_t s120) {
    if (s120 <= 0) s120 = 120;
    int32_t l = (int32_t)(((int64_t)v * 120 + s120 / 2) / s120);
    return l > 0 ? l : 1;
}

int32_t ceil_int_scale(int32_t s120) {
    return s120 > 0 ? (s120 + 119) / 120 : 1;
}

uint32_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)((uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL);
}

uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}

uint32_t next_serial(void) {
    uint32_t s = g_serial++;
    if (g_serial == 0) g_serial = 1;
    return s;
}

size_t align4(size_t n) { return (n + 3U) & ~3U; }

/* --- Ref-counted SHM map, pool & buffer --- */

struct shm_map *shm_map_new(uint8_t *data, size_t size) {
    struct shm_map *m = calloc(1, sizeof(*m));
    if (!m) return NULL;
    m->refs = 1;
    m->data = data;
    m->size = size;
    return m;
}

void shm_map_ref(struct shm_map *m) {
    if (m) __atomic_fetch_add(&m->refs, 1, __ATOMIC_RELAXED);
}

void shm_map_unref(struct shm_map *m) {
    if (!m) return;
    if (__atomic_sub_fetch(&m->refs, 1, __ATOMIC_ACQ_REL) > 0) return;
    if (m->data && m->data != MAP_FAILED) munmap(m->data, m->size);
    free(m);
}

void pool_unref(struct shm_pool *p) {
    if (!p) return;
    if (--p->refs > 0) return;
    shm_map_unref(p->map);
    if (p->fd >= 0) close(p->fd);
    free(p);
}

void buf_unref(struct shm_buf *b) {
    if (!b) return;
    if (--b->refs > 0) return;
    if (b->is_dmabuf) defer_free_gpu_buf(b->gpu);
    else pool_unref(b->pool);
    free(b);
}

/* --- Client output & wire helpers --- */

void client_flush(struct wl_client *c) {
    while (c->in_use && !c->dead && (c->out_len > 0 || c->out_nfds > 0)) {
        size_t chunk = c->out_len;
        int send_fd = -1;
        if (c->out_nfds > 0) {
            if (c->out_fds[0].pos > 0) {
                /* Stop right before the fd-bearing message so SCM_RIGHTS stays aligned */
                chunk = c->out_fds[0].pos;
            } else {
                send_fd = c->out_fds[0].fd;
                if (c->out_nfds > 1 && c->out_fds[1].pos < chunk) chunk = c->out_fds[1].pos;
            }
        }
        struct iovec iov = { .iov_base = c->out_buf, .iov_len = chunk };
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        char cbuf[CMSG_SPACE(sizeof(int))];
        if (send_fd >= 0) {
            memset(cbuf, 0, sizeof(cbuf));
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
            struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cm), &send_fd, sizeof(int));
        }
        ssize_t n = sendmsg(c->fd, &msg, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) return;
            c->dead = 1;
            return;
        }
        if (n == 0) {
            c->dead = 1;
            return;
        }
        if (send_fd >= 0) {
            close(send_fd);
            memmove(&c->out_fds[0], &c->out_fds[1], (size_t)(c->out_nfds - 1) * sizeof(c->out_fds[0]));
            c->out_nfds--;
        }
        for (int i = 0; i < c->out_nfds; i++) c->out_fds[i].pos -= (size_t)n;
        c->out_len -= (size_t)n;
        if (c->out_len > 0) memmove(c->out_buf, c->out_buf + n, c->out_len);
    }
}

void wl_send_raw(struct wl_client *c, uint32_t obj, uint16_t op,
                 const void *payload, size_t plen, int fd_to_dup) {
    if (!c || !c->in_use || c->dead) return;
    size_t total = 8 + plen;
    if (total > 0xffff || c->out_len + total > MAX_OUT_BUF) {
        c->dead = 1;
        return;
    }
    if (fd_to_dup >= 0) {
        if (c->out_nfds >= MAX_FDS) { c->dead = 1; return; }
    }
    if (c->out_len + total > c->out_cap) {
        size_t nc = c->out_cap ? c->out_cap * 2 : 16384;
        while (nc < c->out_len + total) nc *= 2;
        if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
        uint8_t *nb = realloc(c->out_buf, nc);
        if (!nb) { c->dead = 1; return; }
        c->out_buf = nb;
        c->out_cap = nc;
    }
    if (fd_to_dup >= 0) {
        int dfd = fcntl(fd_to_dup, F_DUPFD_CLOEXEC, 0);
        if (dfd < 0) { c->dead = 1; return; }
        c->out_fds[c->out_nfds].pos = c->out_len;
        c->out_fds[c->out_nfds].fd = dfd;
        c->out_nfds++;
    }
    uint32_t hdr[2] = { obj, ((uint32_t)total << 16) | op };
    memcpy(c->out_buf + c->out_len, hdr, 8);
    if (plen > 0) memcpy(c->out_buf + c->out_len + 8, payload, plen);
    c->out_len += total;
}

void mb_u32(struct msg_buf *m, uint32_t v) {
    if (m->n + 4 <= sizeof(m->b)) { memcpy(m->b + m->n, &v, 4); m->n += 4; }
}
void mb_i32(struct msg_buf *m, int32_t v) { mb_u32(m, (uint32_t)v); }
void mb_str(struct msg_buf *m, const char *s) {
    uint32_t len = s ? (uint32_t)strlen(s) + 1 : 0;
    size_t pad = align4(len);
    if (m->n + 4 + pad <= sizeof(m->b)) {
        memcpy(m->b + m->n, &len, 4); m->n += 4;
        if (len > 0) {
            memset(m->b + m->n, 0, pad);
            memcpy(m->b + m->n, s, len);
            m->n += pad;
        }
    }
}
void mb_arr(struct msg_buf *m, const void *d, uint32_t len) {
    size_t pad = align4(len);
    if (m->n + 4 + pad <= sizeof(m->b)) {
        memcpy(m->b + m->n, &len, 4); m->n += 4;
        if (len > 0) {
            memset(m->b + m->n, 0, pad);
            memcpy(m->b + m->n, d, len);
            m->n += pad;
        }
    }
}

static void send_delete_id(struct wl_client *c, uint32_t id) {
    if (id >= WL_SERVER_ID_START) return; /* server-allocated ids are never delete_id'd */
    struct msg_buf m = {.n = 0};
    mb_u32(&m, id);
    wl_send_raw(c, 1, 1, m.b, m.n, -1); /* wl_display.delete_id */
}

void send_callback_done(struct wl_client *c, uint32_t cb_id, uint32_t data) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, data);
    wl_send_raw(c, cb_id, 0, m.b, m.n, -1); /* wl_callback.done */
    send_delete_id(c, cb_id);
}

void frame_cb_push(struct wl_client *c, uint32_t *ids, int *n, uint32_t cb_id) {
    if (!ids || !n || !cb_id) return;
    if (*n < 0) *n = 0;
    if (*n >= WL_MAX_FRAME_CBS) {
        uint32_t oldest = ids[0];
        memmove(&ids[0], &ids[1], (size_t)(WL_MAX_FRAME_CBS - 1) * sizeof(uint32_t));
        *n = WL_MAX_FRAME_CBS - 1;
        if (oldest && c && c->in_use && !c->dead) {
            send_callback_done(c, oldest, now_ms());
        }
    }
    ids[(*n)++] = cb_id;
}

void frame_cb_append_list(struct wl_client *c, uint32_t *dst, int *dst_n,
                          uint32_t *src, int *src_n) {
    if (!dst || !dst_n || !src || !src_n || *src_n <= 0) return;
    if (dst == src) return;
    int cnt = *src_n;
    if (cnt > WL_MAX_FRAME_CBS) cnt = WL_MAX_FRAME_CBS;
    *src_n = 0;
    for (int i = 0; i < cnt; i++) {
        if (src[i]) frame_cb_push(c, dst, dst_n, src[i]);
    }
}

void frame_cb_take_list(uint32_t *out, int *out_n, uint32_t *src, int *src_n) {
    if (!out || !out_n) return;
    *out_n = 0;
    if (!src || !src_n || *src_n <= 0) return;
    int cnt = *src_n;
    if (cnt > WL_MAX_FRAME_CBS) cnt = WL_MAX_FRAME_CBS;
    for (int i = 0; i < cnt; i++) out[i] = src[i];
    *out_n = cnt;
    *src_n = 0;
}

void frame_cb_fire_list(struct wl_client *c, uint32_t *ids, int *n, uint32_t time_ms) {
    if (!ids || !n) return;
    int cnt = *n;
    if (cnt <= 0) { *n = 0; return; }
    if (cnt > WL_MAX_FRAME_CBS) cnt = WL_MAX_FRAME_CBS;
    *n = 0;
    if (!c || !c->in_use || c->dead) return;
    for (int i = 0; i < cnt; i++) {
        if (ids[i]) send_callback_done(c, ids[i], time_ms);
    }
}

void frame_cb_delete_list(struct wl_client *c, uint32_t *ids, int *n) {
    if (!ids || !n) return;
    int cnt = *n;
    if (cnt <= 0) { *n = 0; return; }
    if (cnt > WL_MAX_FRAME_CBS) cnt = WL_MAX_FRAME_CBS;
    *n = 0;
    if (!c || !c->in_use || c->dead) return;
    for (int i = 0; i < cnt; i++) {
        if (ids[i]) send_delete_id(c, ids[i]);
    }
}

void send_pres_discarded(struct wl_client *c, uint32_t fb_id) {
    if (!c || !c->in_use || c->dead || !fb_id) return;
    wl_send_raw(c, fb_id, 2, NULL, 0, -1); /* wp_presentation_feedback.discarded */
    send_delete_id(c, fb_id);
}

void send_pres_presented(struct wl_client *c, uint32_t fb_id, const struct wl_pres_info *pi) {
    if (!c || !c->in_use || c->dead || !fb_id || !pi) return;
    if (pi->output_id) {
        wl_send_raw(c, fb_id, 0, &pi->output_id, 4, -1); /* sync_output */
    }
    struct msg_buf m = {.n = 0};
    mb_u32(&m, (uint32_t)(pi->sec >> 32));
    mb_u32(&m, (uint32_t)(pi->sec & 0xffffffffU));
    mb_u32(&m, pi->nsec);
    mb_u32(&m, pi->refresh_ns);
    mb_u32(&m, (uint32_t)(pi->seq >> 32));
    mb_u32(&m, (uint32_t)(pi->seq & 0xffffffffU));
    mb_u32(&m, pi->flags);
    wl_send_raw(c, fb_id, 1, m.b, m.n, -1); /* presented */
    send_delete_id(c, fb_id);
}

void pres_push_fb(struct wl_client *c, uint32_t *ids, int *n, uint32_t fbid) {
    if (!c || !ids || !n || !fbid) return;
    if (*n >= MAX_PRES_FBS) {
        uint32_t dropped = ids[0];
        for (int i = 1; i < MAX_PRES_FBS; i++) ids[i - 1] = ids[i];
        *n = MAX_PRES_FBS - 1;
        if (c->pres_fb_inflight > 0) c->pres_fb_inflight--;
        if (dropped) send_pres_discarded(c, dropped);
    }
    ids[(*n)++] = fbid;
    c->pres_fb_inflight++;
}

void pres_discard_list(struct wl_client *c, uint32_t *ids, int *n) {
    if (!ids || !n) return;
    int cnt = *n;
    if (cnt <= 0) { *n = 0; return; }
    if (cnt > MAX_PRES_FBS) cnt = MAX_PRES_FBS;
    *n = 0;
    if (c) {
        c->pres_fb_inflight -= cnt;
        if (c->pres_fb_inflight < 0) c->pres_fb_inflight = 0;
    }
    if (!c || !c->in_use || c->dead) return;
    for (int i = 0; i < cnt; i++) {
        if (ids[i]) send_pres_discarded(c, ids[i]);
    }
}

void pres_move_list(struct wl_client *c, uint32_t *dst, int *dst_n, uint32_t *src, int *src_n) {
    if (!dst || !dst_n || !src || !src_n || *src_n <= 0) return;
    if (dst == src) return;
    if (*dst_n > 0) pres_discard_list(c, dst, dst_n);
    int cnt = *src_n;
    if (cnt > MAX_PRES_FBS) cnt = MAX_PRES_FBS;
    for (int i = 0; i < cnt; i++) dst[i] = src[i];
    *dst_n = cnt;
    *src_n = 0;
}

void pres_take_list(uint32_t *out, int *out_n, uint32_t *src, int *src_n) {
    if (!out || !out_n) return;
    *out_n = 0;
    if (!src || !src_n || *src_n <= 0) return;
    int cnt = *src_n;
    if (cnt > MAX_PRES_FBS) cnt = MAX_PRES_FBS;
    for (int i = 0; i < cnt; i++) out[i] = src[i];
    *out_n = cnt;
    *src_n = 0;
}

void pres_present_list(struct wl_client *c, uint32_t *ids, int *n, const struct wl_pres_info *pi) {
    if (!ids || !n) return;
    int cnt = *n;
    if (cnt <= 0) { *n = 0; return; }
    if (cnt > MAX_PRES_FBS) cnt = MAX_PRES_FBS;
    *n = 0;
    if (c) {
        c->pres_fb_inflight -= cnt;
        if (c->pres_fb_inflight < 0) c->pres_fb_inflight = 0;
    }
    if (!c || !c->in_use || c->dead) return;
    for (int i = 0; i < cnt; i++) {
        if (!ids[i]) continue;
        if (pi) send_pres_presented(c, ids[i], pi);
        else send_pres_discarded(c, ids[i]);
    }
}

void send_error(struct wl_client *c, uint32_t obj, uint32_t code, const char *msg) {
    if (!c) return;
    int cidx = (c >= g_clients && c < g_clients + MAX_CLIENTS) ? (int)(c - g_clients) : -1;
    LOGW("wl_display.error client=%d obj=%u code=%u: %s", cidx, obj, code, msg ? msg : "");
    struct msg_buf m = {.n = 0};
    mb_u32(&m, obj); mb_u32(&m, code); mb_str(&m, msg);
    wl_send_raw(c, 1, 0, m.b, m.n, -1); /* wl_display.error */
    client_flush(c);
    c->dead = 1;
}

void send_shm_sigbus_error(struct wl_client *c, const struct shm_buf *b) {
    if (!c || !c->in_use || c->dead) return;
    uint32_t err_oid = 0;
    uint32_t pool_oid = 0;
    uint32_t shm_oid = 0;
    if (c->objs) {
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            uint8_t t = c->objs[i].type;
            if (b && t == OBJ_BUFFER && c->objs[i].ptr == b) { err_oid = i; break; }
            if (b && b->pool && !pool_oid && t == OBJ_SHM_POOL && c->objs[i].ptr == b->pool) pool_oid = i;
            if (!shm_oid && t == OBJ_SHM) shm_oid = i;
        }
    }
    if (!err_oid) err_oid = pool_oid ? pool_oid : shm_oid;
    if (err_oid) send_error(c, err_oid, WL_SHM_ERROR_INVALID_FD, "truncated shm pool");
    else send_error(c, 1, 3, "truncated shm pool");
}

/* --- Object table --- */

struct wl_obj *obj_get(struct wl_client *c, uint32_t id) {
    if (id == 0 || id >= c->objs_cap) return NULL;
    return c->objs[id].type != OBJ_NONE ? &c->objs[id] : NULL;
}

struct wl_obj *obj_set(struct wl_client *c, uint32_t id, uint8_t type, uint8_t ver, void *ptr, uint32_t aux) {
    if (id == 0 || id >= MAX_OBJS) {
        send_error(c, 1, 2, "object id out of range");
        return NULL;
    }
    if (id >= c->objs_cap) {
        uint32_t nc = c->objs_cap ? c->objs_cap * 2 : 256;
        while (nc <= id) nc *= 2;
        if (nc > MAX_OBJS) nc = MAX_OBJS;
        struct wl_obj *no = calloc(nc, sizeof(*no));
        if (!no) { send_error(c, 1, 2, "oom"); return NULL; }
        if (c->objs) {
            memcpy(no, c->objs, c->objs_cap * sizeof(*no));
            free(c->objs);
        }
        c->objs = no;
        c->objs_cap = nc;
    }
    struct wl_obj *o = &c->objs[id];
    o->type = type;
    o->ver = ver;
    o->ptr = ptr;
    o->aux = aux;
    if (id + 1 > c->objs_hi) c->objs_hi = id + 1;
    return o;
}

void obj_del(struct wl_client *c, uint32_t id, int notify) {
    if (id > 0 && id < c->objs_cap) {
        memset(&c->objs[id], 0, sizeof(c->objs[id]));
        if (notify) send_delete_id(c, id);
    }
}

void flush_or_wake(struct wl_client *c) {
    if (!c || !c->in_use) return;
    client_flush(c);
    if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
}

struct srv_obj *srv_obj_get(struct wl_client *c, uint32_t id) {
    if (!c || !c->srv_objs || id < WL_SERVER_ID_START) return NULL;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        if (c->srv_objs[i].id == id) return &c->srv_objs[i];
    }
    return NULL;
}

uint32_t srv_offer_new(struct wl_client *c, uint32_t gen, int is_host,
                       int src_cidx, uint32_t src_id, uint8_t type) {
    if (!c->srv_objs) {
        c->srv_objs = calloc(MAX_SRV_OBJS, sizeof(*c->srv_objs));
        if (!c->srv_objs) return 0;
    }
    int slot = -1;
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        if (c->srv_objs[i].id == 0) { slot = i; break; }
    }
    if (slot < 0) return 0;
    uint32_t id = c->next_srv_id;
    if (id < WL_SERVER_ID_START || id == 0xffffffffU) id = WL_SERVER_ID_START;
    c->next_srv_id = (id == 0xfffffffeU) ? WL_SERVER_ID_START : (id + 1U);
    if (srv_obj_get(c, id)) return 0;
    c->srv_objs[slot] = (struct srv_obj){
        .id = id, .type = type, .gen = gen,
        .is_host = is_host, .src_cidx = src_cidx, .src_id = src_id,
    };
    return id;
}

struct wl_surf *surf_get(struct wl_client *c, uint32_t id) {
    struct wl_obj *o = obj_get(c, id);
    return (o && o->type == OBJ_SURFACE) ? (struct wl_surf *)o->ptr : NULL;
}

void release_buf_if_live(struct wl_client *c, uint32_t buf_id, struct shm_buf *buf) {
    if (!c || !c->in_use || c->dead || !buf_id) return;
    struct wl_obj *bo = obj_get(c, buf_id);
    if (bo && bo->type == OBJ_BUFFER && (!buf || bo->ptr == buf)) {
        wl_send_raw(c, buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
    }
}

/* Single static SIGBUS guard serialized by leaf g_shm_guard_lock so the signal handler never touches dynamic TLS. */
static pthread_mutex_t g_shm_guard_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_sigbus_once = PTHREAD_ONCE_INIT;
static struct sigaction g_old_sigbus;
static pid_t g_shm_guard_tid;
static uintptr_t g_shm_guard_lo;
static uintptr_t g_shm_guard_hi;
static sigjmp_buf g_shm_guard_jmp;

static void shm_sigbus_handler(int sig, siginfo_t *info, void *uctx) {
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (tid > 0 && __atomic_load_n(&g_shm_guard_tid, __ATOMIC_ACQUIRE) == tid && info) {
        uintptr_t addr = (uintptr_t)info->si_addr;
        if (addr >= g_shm_guard_lo && addr < g_shm_guard_hi) {
            __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELAXED);
            siglongjmp(g_shm_guard_jmp, 1);
        }
    }
    if ((g_old_sigbus.sa_flags & SA_SIGINFO) && g_old_sigbus.sa_sigaction) {
        g_old_sigbus.sa_sigaction(sig, info, uctx);
        return;
    }
    if (g_old_sigbus.sa_handler == SIG_IGN) return;
    if (g_old_sigbus.sa_handler != SIG_DFL && g_old_sigbus.sa_handler != NULL) {
        g_old_sigbus.sa_handler(sig);
        return;
    }
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigaction(sig, &dfl, NULL);
    if (info && info->si_code <= 0) {
        sigset_t set;
        sigemptyset(&set);
        sigaddset(&set, sig);
        sigprocmask(SIG_UNBLOCK, &set, NULL);
        raise(sig);
    }
}

static void install_sigbus_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = shm_sigbus_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGBUS, &sa, &g_old_sigbus);
}

static __attribute__((noinline)) void copy_bgra_rows(uint32_t *dst_base, uint32_t dst_stride_px,
                                                     const uint8_t *src_base, uint32_t src_stride,
                                                     uint32_t w, uint32_t h, int opaque) {
    uint32_t alpha_or = opaque ? 0xFF000000U : 0U; /* XRGB8888 -> opaque */
    for (uint32_t y = 0; y < h; y++) {
        const uint32_t * restrict src = (const uint32_t *)(src_base + (size_t)y * src_stride);
        uint32_t * restrict dst = dst_base + (size_t)y * dst_stride_px;
        for (uint32_t x = 0; x < w; x++) {
            uint32_t p = src[x];
            dst[x] = (p & 0xFF00FF00U) | ((p & 0x00FF0000U) >> 16) | ((p & 0x000000FFU) << 16) | alpha_or;
        }
    }
}

int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque) {
    if (w == 0 || h == 0) return 1;
    pthread_once(&g_sigbus_once, install_sigbus_handler);
    pthread_mutex_lock(&g_shm_guard_lock);
    g_shm_guard_lo = (uintptr_t)src_base;
    g_shm_guard_hi = (uintptr_t)(src_base + (size_t)(h - 1) * src_stride + (size_t)w * 4);
    pid_t tid = (pid_t)syscall(__NR_gettid);
    if (sigsetjmp(g_shm_guard_jmp, 1) != 0) {
        __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_shm_guard_lock);
        return 0;
    }
    __atomic_store_n(&g_shm_guard_tid, tid, __ATOMIC_RELEASE);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    copy_bgra_rows(dst_base, dst_stride_px, src_base, src_stride, w, h, opaque);
    __atomic_signal_fence(__ATOMIC_SEQ_CST);
    __atomic_store_n(&g_shm_guard_tid, 0, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_shm_guard_lock);
    return 1;
}
