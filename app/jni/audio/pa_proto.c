#include "pabridge_priv.h"

int32_t vol_to_q16(uint32_t vol, int muted) {
    if (muted || vol == 0) return 0;
    if (vol == PA_VOL_NORM) return 65536;
    double lin = (double)vol / (double)PA_VOL_NORM;
    lin = lin * lin * lin;
    if (lin > 2.0) lin = 2.0;
    return (int32_t)(lin * 65536.0 + 0.5);
}

int pa_mic_state_set_enabled(int want) {
    int w = want ? 1 : 0;
    uint64_t prev = __atomic_load_n(&g_mic_state, __ATOMIC_RELAXED);
    for (;;) {
        if (PA_MIC_STATE_ENABLED(prev) == w) return 0;
        uint32_t ep = (PA_MIC_STATE_EPOCH(prev) + 1U) & 0x7FFFFFFFU;
        uint32_t vg = PA_MIC_STATE_VGEN(prev);
        uint64_t next = ((uint64_t)ep << 33) | ((uint64_t)vg << 1) | (uint64_t)w;
        if (__atomic_compare_exchange_n(&g_mic_state, &prev, next, 1,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            return 1;
        }
    }
}

void pa_mic_state_bump_vgen(void) {
    uint64_t prev = __atomic_load_n(&g_mic_state, __ATOMIC_RELAXED);
    for (;;) {
        uint32_t ep = PA_MIC_STATE_EPOCH(prev);
        uint32_t vg = PA_MIC_STATE_VGEN(prev) + 1U;
        uint64_t en = (uint64_t)PA_MIC_STATE_ENABLED(prev);
        uint64_t next = ((uint64_t)ep << 33) | ((uint64_t)vg << 1) | en;
        if (__atomic_compare_exchange_n(&g_mic_state, &prev, next, 1,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            return;
        }
    }
}

int pa_mic_preset_set(int preset) {
    uint64_t p = (uint64_t)(preset & 0xFF);
    uint64_t prev = __atomic_load_n(&g_mic_preset_state, __ATOMIC_RELAXED);
    for (;;) {
        if ((prev & 0xFFULL) == p) return 0;
        uint64_t gen = (prev >> 8) + 1ULL;
        uint64_t next = (gen << 8) | p;
        if (__atomic_compare_exchange_n(&g_mic_preset_state, &prev, next, 1,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            return 1;
        }
    }
}

void pa_source_set_vol(uint32_t vol) {
    uint64_t prev = __atomic_load_n(&g_source_state, __ATOMIC_RELAXED);
    for (;;) {
        uint64_t next = PA_VOL_STATE_PACK(vol, PA_VOL_STATE_MUTED(prev));
        if (__atomic_compare_exchange_n(&g_source_state, &prev, next, 1,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            return;
        }
    }
}

void pa_source_set_mute(int muted) {
    uint64_t prev = __atomic_load_n(&g_source_state, __ATOMIC_RELAXED);
    for (;;) {
        uint64_t next = PA_VOL_STATE_PACK(PA_VOL_STATE_VOL(prev), muted);
        if (__atomic_compare_exchange_n(&g_source_state, &prev, next, 1,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            return;
        }
    }
}

static pthread_mutex_t g_sink_vol_lock = PTHREAD_MUTEX_INITIALIZER;

void pa_sink_set_vol(uint32_t vol) {
    pthread_mutex_lock(&g_sink_vol_lock);
    uint64_t prev = __atomic_load_n(&g_sink_state, __ATOMIC_RELAXED);
    int muted = PA_VOL_STATE_MUTED(prev);
    __atomic_store_n(&g_sink_state, PA_VOL_STATE_PACK(vol, muted), __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink_gain_q16, vol_to_q16(vol, muted), __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_sink_vol_lock);
}

void pa_sink_set_mute(int muted) {
    pthread_mutex_lock(&g_sink_vol_lock);
    uint64_t prev = __atomic_load_n(&g_sink_state, __ATOMIC_RELAXED);
    uint32_t vol = PA_VOL_STATE_VOL(prev);
    __atomic_store_n(&g_sink_state, PA_VOL_STATE_PACK(vol, muted), __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink_gain_q16, vol_to_q16(vol, muted), __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_sink_vol_lock);
}

uint32_t cvol_avg(const struct pa_cvol *cv) {
    if (cv->ch == 0) return PA_VOL_NORM;
    uint64_t sum = 0;
    for (uint8_t i = 0; i < cv->ch; i++) sum += cv->val[i];
    return (uint32_t)(sum / cv->ch);
}

uint32_t fmt_info(uint8_t fmt, aaudio_format_t *out_fmt, uint32_t *out_bps) {
    switch (fmt) {
    case FMT_U8:       *out_fmt = AAUDIO_FORMAT_PCM_I16;   *out_bps = 2; return 1;
    case FMT_S16LE:
    case FMT_S16BE:    *out_fmt = AAUDIO_FORMAT_PCM_I16;   *out_bps = 2; return 2;
    case FMT_F32LE:
    case FMT_F32BE:
    case FMT_S32LE:
    case FMT_S24_32LE: *out_fmt = AAUDIO_FORMAT_PCM_FLOAT; *out_bps = 4; return 4;
    case FMT_S24LE:    *out_fmt = AAUDIO_FORMAT_PCM_FLOAT; *out_bps = 4; return 3;
    default: return 0;
    }
}

const char *fmt_name(uint8_t fmt) {
    switch (fmt) {
    case FMT_U8: return "u8";
    case FMT_S16LE: return "s16le";
    case FMT_S16BE: return "s16be";
    case FMT_F32LE: return "float32le";
    case FMT_F32BE: return "float32be";
    case FMT_S32LE: return "s32le";
    case FMT_S24LE: return "s24le";
    case FMT_S24_32LE: return "s24_32le";
    default: return "s16le";
    }
}

int parse_fmt_name(const char *s, size_t n, uint8_t *out) {
    if (n >= 2 && s[0] == '"' && s[n - 1] == '"') { s++; n -= 2; }
    static const struct { const char *name; uint8_t fmt; } tab[] = {
        { "u8", FMT_U8 }, { "s16le", FMT_S16LE }, { "s16be", FMT_S16BE },
        { "float32le", FMT_F32LE }, { "float32be", FMT_F32BE },
        { "s32le", FMT_S32LE }, { "s24le", FMT_S24LE }, { "s24_32le", FMT_S24_32LE },
    };
    for (size_t i = 0; i < sizeof(tab) / sizeof(tab[0]); i++) {
        if (strlen(tab[i].name) == n && memcmp(s, tab[i].name, n) == 0) { *out = tab[i].fmt; return 1; }
    }
    return 0;
}

/* --- Tagstruct reader/writer --- */

int tr_tag(struct pa_rd *r, uint8_t t) {
    if (!r->ok || r->pos >= r->len || r->p[r->pos] != t) { r->ok = 0; return 0; }
    r->pos++;
    return 1;
}
uint8_t tr_u8(struct pa_rd *r) {
    if (!tr_tag(r, 'B') || r->pos >= r->len) { r->ok = 0; return 0; }
    return r->p[r->pos++];
}
uint32_t tr_u32(struct pa_rd *r) {
    if (!tr_tag(r, 'L') || r->len - r->pos < 4) { r->ok = 0; return 0; }
    uint32_t v = rd_be32(r->p + r->pos);
    r->pos += 4;
    return v;
}
int tr_bool(struct pa_rd *r) {
    if (!r->ok || r->pos >= r->len) { r->ok = 0; return 0; }
    uint8_t t = r->p[r->pos++];
    if (t == '1') return 1;
    if (t == '0') return 0;
    r->ok = 0;
    return 0;
}
const char *tr_str(struct pa_rd *r) {
    if (!r->ok || r->pos >= r->len) { r->ok = 0; return NULL; }
    uint8_t t = r->p[r->pos++];
    if (t == 'N') return NULL;
    if (t != 't') { r->ok = 0; return NULL; }
    const uint8_t *nul = memchr(r->p + r->pos, 0, r->len - r->pos);
    if (!nul) { r->ok = 0; return NULL; }
    const char *s = (const char *)(r->p + r->pos);
    r->pos = (size_t)(nul - r->p) + 1;
    return s;
}
const uint8_t *tr_arb(struct pa_rd *r, uint32_t *out_len) {
    if (!tr_tag(r, 'x') || r->len - r->pos < 4) { r->ok = 0; return NULL; }
    uint32_t n = rd_be32(r->p + r->pos);
    r->pos += 4;
    if (r->len - r->pos < n) { r->ok = 0; return NULL; }
    const uint8_t *d = r->p + r->pos;
    r->pos += n;
    if (out_len) *out_len = n;
    return d;
}
void tr_spec(struct pa_rd *r, struct pa_spec *ss) {
    if (!tr_tag(r, 'a') || r->len - r->pos < 6) { r->ok = 0; return; }
    ss->fmt = r->p[r->pos++];
    ss->ch = r->p[r->pos++];
    ss->rate = rd_be32(r->p + r->pos);
    r->pos += 4;
}
void tr_cmap(struct pa_rd *r, struct pa_cmap *cm) {
    if (!tr_tag(r, 'm') || r->pos >= r->len) { r->ok = 0; return; }
    uint8_t ch = r->p[r->pos++];
    if (ch > PA_CHANNELS_MAX || r->len - r->pos < ch) { r->ok = 0; return; }
    cm->ch = ch;
    memcpy(cm->map, r->p + r->pos, ch);
    r->pos += ch;
}
void tr_cvol(struct pa_rd *r, struct pa_cvol *cv) {
    if (!tr_tag(r, 'v') || r->pos >= r->len) { r->ok = 0; return; }
    uint8_t ch = r->p[r->pos++];
    if (ch > PA_CHANNELS_MAX || r->len - r->pos < (size_t)ch * 4) { r->ok = 0; return; }
    cv->ch = ch;
    for (uint8_t i = 0; i < ch; i++) {
        cv->val[i] = rd_be32(r->p + r->pos);
        r->pos += 4;
    }
}
void tr_tv(struct pa_rd *r, uint32_t *sec, uint32_t *usec) {
    if (!tr_tag(r, 'T') || r->len - r->pos < 8) { r->ok = 0; return; }
    *sec = rd_be32(r->p + r->pos);
    *usec = rd_be32(r->p + r->pos + 4);
    r->pos += 8;
}
void tr_skip_proplist(struct pa_rd *r) {
    if (!tr_tag(r, 'P')) return;
    while (r->ok) {
        const char *k = tr_str(r);
        if (!k) break;
        (void)tr_u32(r); /* redundant length emitted by pa_tagstruct_put_proplist */
        (void)tr_arb(r, NULL);
    }
}

void tw_init(struct pa_wr *w, uint32_t cmd, uint32_t tag) {
    w->n = PA_DESC_BYTES;
    w->ok = 1;
    w->b[w->n++] = 'L'; wr_be32(w->b + w->n, cmd); w->n += 4;
    w->b[w->n++] = 'L'; wr_be32(w->b + w->n, tag); w->n += 4;
}
static void tw_raw(struct pa_wr *w, const void *d, size_t n) {
    if (!w->ok || sizeof(w->b) - w->n < n) { w->ok = 0; return; }
    if (n) memcpy(w->b + w->n, d, n);
    w->n += n;
}
static void tw_byte(struct pa_wr *w, uint8_t v) { tw_raw(w, &v, 1); }
static void tw_be32(struct pa_wr *w, uint32_t v) { uint8_t t[4]; wr_be32(t, v); tw_raw(w, t, 4); }
void tw_u8(struct pa_wr *w, uint8_t v) { tw_byte(w, 'B'); tw_byte(w, v); }
void tw_u32(struct pa_wr *w, uint32_t v) { tw_byte(w, 'L'); tw_be32(w, v); }
void tw_u64(struct pa_wr *w, uint8_t tag, uint64_t v) {
    tw_byte(w, tag); tw_be32(w, (uint32_t)(v >> 32)); tw_be32(w, (uint32_t)v);
}
void tw_bool(struct pa_wr *w, int v) { tw_byte(w, v ? '1' : '0'); }
void tw_str(struct pa_wr *w, const char *s) {
    if (!s) { tw_byte(w, 'N'); return; }
    tw_byte(w, 't'); tw_raw(w, s, strlen(s) + 1);
}
void tw_spec(struct pa_wr *w, uint8_t fmt, uint8_t ch, uint32_t rate) {
    tw_byte(w, 'a'); tw_byte(w, fmt); tw_byte(w, ch); tw_be32(w, rate);
}
void tw_cmap(struct pa_wr *w, const struct pa_cmap *cm) {
    tw_byte(w, 'm'); tw_byte(w, cm->ch); tw_raw(w, cm->map, cm->ch);
}
void tw_cvol(struct pa_wr *w, const struct pa_cvol *cv) {
    tw_byte(w, 'v'); tw_byte(w, cv->ch);
    for (uint8_t i = 0; i < cv->ch; i++) tw_be32(w, cv->val[i]);
}
void tw_vol(struct pa_wr *w, uint32_t v) { tw_byte(w, 'V'); tw_be32(w, v); }
void tw_tv(struct pa_wr *w, uint32_t sec, uint32_t usec) {
    tw_byte(w, 'T'); tw_be32(w, sec); tw_be32(w, usec);
}
void tw_empty_proplist(struct pa_wr *w) { tw_byte(w, 'P'); tw_byte(w, 'N'); }

static void tw_prop_str(struct pa_wr *w, const char *k, const char *v) {
    uint32_t n = (uint32_t)strlen(v) + 1;
    tw_str(w, k);
    tw_u32(w, n);
    tw_byte(w, 'x'); tw_be32(w, n); tw_raw(w, v, n);
}

void tw_source_proplist(struct pa_wr *w) {
    tw_byte(w, 'P');
    tw_prop_str(w, "device.description", "Android Microphone");
    tw_prop_str(w, "device.class", "sound");
    tw_prop_str(w, "device.form_factor", "microphone");
    tw_prop_str(w, "device.icon_name", "audio-input-microphone");
    tw_byte(w, 'N');
}

void tw_pcm_format_info(struct pa_wr *w, const struct pa_spec *ss) {
    tw_byte(w, 'f');
    tw_u8(w, 1); /* PA_ENCODING_PCM */
    if (!ss) { tw_empty_proplist(w); return; }
    char fbuf[32], rbuf[16], cbuf[16];
    snprintf(fbuf, sizeof(fbuf), "\"%s\"", fmt_name(ss->fmt));
    snprintf(rbuf, sizeof(rbuf), "%u", ss->rate);
    snprintf(cbuf, sizeof(cbuf), "%u", (unsigned)ss->ch);
    tw_byte(w, 'P');
    tw_prop_str(w, "format.sample_format", fbuf);
    tw_prop_str(w, "format.rate", rbuf);
    tw_prop_str(w, "format.channels", cbuf);
    if (ss->ch == 1) tw_prop_str(w, "format.channel_map", "\"mono\"");
    else if (ss->ch == 2) tw_prop_str(w, "format.channel_map", "\"front-left,front-right\"");
    tw_byte(w, 'N');
}

size_t client_out_free(const struct pa_client *c) {
    size_t pending = (c->out_len >= c->out_off) ? (c->out_len - c->out_off) : 0;
    return pending < MAX_OUT_BUF ? (MAX_OUT_BUF - pending) : 0;
}

static int client_queue_bytes(struct pa_client *c, const uint8_t *buf1, size_t n1,
                              const uint8_t *buf2, size_t n2) {
    size_t total = n1 + n2;
    if (total == 0) return 0;
    size_t pending = c->out_len - c->out_off;
    if (pending == 0) {
        c->out_len = c->out_off = 0;
        ssize_t n;
        if (n2 == 0) {
            do {
                n = send(c->fd, buf1, n1, MSG_NOSIGNAL | MSG_DONTWAIT);
            } while (n < 0 && errno == EINTR);
        } else {
            struct iovec iov[2] = {
                { .iov_base = (void *)buf1, .iov_len = n1 },
                { .iov_base = (void *)buf2, .iov_len = n2 },
            };
            struct msghdr msg;
            memset(&msg, 0, sizeof(msg));
            msg.msg_iov = iov;
            msg.msg_iovlen = 2;
            do {
                n = sendmsg(c->fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
            } while (n < 0 && errno == EINTR);
        }
        if (n == (ssize_t)total) return 0;
        if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) return -1;
        size_t sent = n > 0 ? (size_t)n : 0;
        size_t rem = total - sent;
        if (rem > MAX_OUT_BUF) return -1;
        if (rem > c->out_cap) {
            size_t nc = (size_t)next_pow2(rem < 4096 ? 4096 : rem);
            if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
            uint8_t *nb = realloc(c->out_buf, nc);
            if (!nb) return -1;
            c->out_buf = nb; c->out_cap = nc;
        }
        if (sent < n1) {
            size_t r1 = n1 - sent;
            memcpy(c->out_buf, buf1 + sent, r1);
            if (n2 > 0) memcpy(c->out_buf + r1, buf2, n2);
        } else if (n2 > 0) {
            memcpy(c->out_buf, buf2 + (sent - n1), rem);
        }
        c->out_len = rem;
        return 0;
    }
    if (pending + total > MAX_OUT_BUF) return -1;
    if (c->out_len + total > c->out_cap) {
        if (c->out_off > 0) {
            memmove(c->out_buf, c->out_buf + c->out_off, pending);
            c->out_len = pending; c->out_off = 0;
        }
        if (pending + total > c->out_cap) {
            size_t nc = (size_t)next_pow2(pending + total);
            if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
            uint8_t *nb = realloc(c->out_buf, nc);
            if (!nb) return -1;
            c->out_buf = nb; c->out_cap = nc;
        }
    }
    if (n1 > 0) memcpy(c->out_buf + c->out_len, buf1, n1);
    if (n2 > 0) memcpy(c->out_buf + c->out_len + n1, buf2, n2);
    c->out_len += total;
    return 0;
}

int client_send(struct pa_client *c, struct pa_wr *w) {
    if (!w->ok || __atomic_load_n(&c->closing, __ATOMIC_ACQUIRE)) return -1;
    uint32_t payload = (uint32_t)(w->n - PA_DESC_BYTES);
    wr_be32(w->b + 0, payload);
    wr_be32(w->b + 4, PA_CHAN_CTRL);
    wr_be32(w->b + 8, 0);
    wr_be32(w->b + 12, 0);
    wr_be32(w->b + 16, 0);
    return client_queue_bytes(c, w->b, w->n, NULL, 0);
}

int client_send_raw(struct pa_client *c, uint32_t chan, const uint8_t *data, size_t len) {
    if (__atomic_load_n(&c->closing, __ATOMIC_ACQUIRE) || len == 0 || len > UINT32_MAX) return -1;
    uint8_t hdr[PA_DESC_BYTES];
    wr_be32(hdr + 0, (uint32_t)len);
    wr_be32(hdr + 4, chan);
    wr_be32(hdr + 8, 0);
    wr_be32(hdr + 12, 0);
    wr_be32(hdr + 16, 0);
    return client_queue_bytes(c, hdr, sizeof(hdr), data, len);
}

int send_ack(struct pa_client *c, uint32_t tag) {
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    return client_send(c, &w);
}
int send_err(struct pa_client *c, uint32_t tag, uint32_t code) {
    struct pa_wr w; tw_init(&w, CMD_ERROR, tag); tw_u32(&w, code);
    return client_send(c, &w);
}
