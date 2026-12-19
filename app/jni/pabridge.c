/*
 * Minimal pure-C PulseAudio native protocol (v21) TCP server -> Android AAudio (API 26+).
 *
 * Binds 127.0.0.1:0 (ephemeral loopback port) and requires a 256-byte random cookie
 * (PULSE_COOKIE=/run/user/0/pulse-cookie, 0600 inside Oronix's 0700 cache dir) so other
 * local Android apps cannot inject audio. Using TCP avoids AF_UNIX SCM_CREDENTIALS
 * UID mismatch under lkernel fake-root and disables SHM/memfd/srbchannel transport.
 *
 * shortcut: playback-only (no recording), PCM-only (no AC3/DTS passthrough), and mono
 * scalar volume gain (averaged cvolume); extend if recording or balance is needed.
 */
#define _GNU_SOURCE
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OronixPA", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "OronixPA", __VA_ARGS__)

#define PA_PROTO_VER       21U
#define PA_VER_MASK        0x0000FFFFU
#define PA_COOKIE_LEN      256
#define PA_DESC_BYTES      20
#define PA_CHAN_CTRL       0xFFFFFFFFU
#define PA_INVALID_IDX     0xFFFFFFFFU
#define PA_VOL_NORM        0x10000U
#define PA_CHANNELS_MAX    32
#define PA_FLAG_SHMMASK    0xFF000000U
#define PA_FLAG_SEEKMASK   0x000000FFU
#define MAX_FRAME_LEN      (4U * 1024U * 1024U)
#define MAX_OUT_BUF        (256U * 1024U)
#define MAX_CLIENTS        16
#define MAX_CLIENT_STREAMS 8
#define MAX_GLOBAL_STREAMS 12
#define MAX_RING_BYTES     (2U * 1024U * 1024U)
#define AUTH_TIMEOUT_MS    5000
#define SINK_NAME          "oronix-sink"
#define DEFAULT_RATE       48000U

enum {
    CMD_ERROR = 0,
    CMD_REPLY = 2,
    CMD_CREATE_PLAYBACK_STREAM = 3,
    CMD_DELETE_PLAYBACK_STREAM = 4,
    CMD_EXIT = 7,
    CMD_AUTH = 8,
    CMD_SET_CLIENT_NAME = 9,
    CMD_LOOKUP_SINK = 10,
    CMD_LOOKUP_SOURCE = 11,
    CMD_DRAIN_PLAYBACK_STREAM = 12,
    CMD_STAT = 13,
    CMD_GET_PLAYBACK_LATENCY = 14,
    CMD_GET_SERVER_INFO = 20,
    CMD_GET_SINK_INFO = 21,
    CMD_GET_SINK_INFO_LIST = 22,
    CMD_GET_SOURCE_INFO = 23,
    CMD_GET_SOURCE_INFO_LIST = 24,
    CMD_GET_MODULE_INFO_LIST = 26,
    CMD_GET_CLIENT_INFO_LIST = 28,
    CMD_GET_SINK_INPUT_INFO = 29,
    CMD_GET_SINK_INPUT_INFO_LIST = 30,
    CMD_GET_SOURCE_OUTPUT_INFO_LIST = 32,
    CMD_GET_SAMPLE_INFO_LIST = 34,
    CMD_SUBSCRIBE = 35,
    CMD_SET_SINK_VOLUME = 36,
    CMD_SET_SINK_INPUT_VOLUME = 37,
    CMD_SET_SINK_MUTE = 39,
    CMD_CORK_PLAYBACK_STREAM = 41,
    CMD_FLUSH_PLAYBACK_STREAM = 42,
    CMD_TRIGGER_PLAYBACK_STREAM = 43,
    CMD_SET_DEFAULT_SINK = 44,
    CMD_SET_PLAYBACK_STREAM_NAME = 46,
    CMD_PREBUF_PLAYBACK_STREAM = 60,
    CMD_REQUEST = 61,
    CMD_UNDERFLOW = 63,
    CMD_PLAYBACK_STREAM_KILLED = 64,
    CMD_SET_SINK_INPUT_MUTE = 69,
    CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR = 72,
    CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE = 74,
    CMD_UPDATE_PLAYBACK_STREAM_PROPLIST = 81,
    CMD_UPDATE_CLIENT_PROPLIST = 82,
    CMD_REMOVE_PLAYBACK_STREAM_PROPLIST = 84,
    CMD_REMOVE_CLIENT_PROPLIST = 85,
    CMD_STARTED = 86,
    CMD_GET_CARD_INFO_LIST = 89,
    CMD_SET_SINK_PORT = 96,
};

enum {
    ERR_ACCESS = 1,
    ERR_INVALID = 3,
    ERR_NOENTITY = 5,
    ERR_INTERNAL = 10,
    ERR_VERSION = 17,
    ERR_NOTSUPPORTED = 19,
    ERR_BUSY = 24,
};

enum {
    FMT_U8 = 0,
    FMT_S16LE = 3,
    FMT_S16BE = 4,
    FMT_F32LE = 5,
    FMT_F32BE = 6,
    FMT_S32LE = 7,
    FMT_S24LE = 9,
    FMT_S24_32LE = 11,
};

struct pa_spec { uint8_t fmt, ch; uint32_t rate; };
struct pa_cmap { uint8_t ch, map[PA_CHANNELS_MAX]; };
struct pa_cvol { uint8_t ch; uint32_t val[PA_CHANNELS_MAX]; };

struct pa_client;

struct pa_stream {
    int in_use;
    uint32_t channel;
    uint32_t si_idx;
    struct pa_client *client;
    struct pa_spec spec;
    struct pa_cmap cmap;
    struct pa_cvol cvol;
    int muted;
    int32_t gain_q16;
    aaudio_format_t out_fmt;
    uint32_t in_bps, out_bps, frame_in, frame_out;
    uint32_t maxlength, tlength, prebuf, minreq;
    uint32_t tlength_frames, prebuf_frames, drain_tail_frames;

    AAudioStream *hw;
    int hw_started;
    int need_reopen;
    uint32_t hw_rate;
    uint32_t hw_burst_frames;
    uint32_t hw_buf_frames;
    int32_t hw_perf_mode;
    int hw_mmap;

    /* Lock-free SPSC ring & atomic control state shared between client_thread and aaudio_data_cb. */
    uint8_t *ring;
    uint64_t ring_cap_frames; /* power of 2 */
    uint64_t wpos_frames;     /* producer-written monotonic frames */
    uint64_t rpos_frames;     /* consumer-written monotonic frames */
    uint64_t flush_to_frames; /* producer target for async flush */
    uint32_t flush_gen;       /* producer increments on flush/reset */
    uint32_t cb_flush_gen;    /* consumer-only shadow */
    uint64_t playing_frames;
    uint64_t underrun_frames;
    uint64_t total_underrun_cbs;
    uint64_t last_underrun_log_ms;
    uint64_t drain_silence_frames;
    uint64_t hw_latency_us;
    uint8_t partial_buf[64];
    uint32_t partial_in;
    int64_t in_flight_req;
    int corked;
    int prebuffering;
    int drain_pending;
    int drain_done;
    int notify_started;
    int notify_underflow;
    uint32_t drain_tag;

    /* Consumer-only resampler (4-point Catmull-Rom) and anti-click ramp state. */
    uint64_t rs_step; /* 32.32 fixed-point (spec.rate / hw_rate) */
    uint64_t rs_frac;
    int rs_primed;
    float rs_hist[4][8];
    float last_out[8];
    int need_fade_in;
};

struct pa_client {
    int in_use;
    int joinable;
    int closing;
    uint32_t idx;
    pthread_t th;
    int fd;
    int efd;
    uint32_t ver;
    int authorized;
    uint8_t hdr[PA_DESC_BYTES];
    uint32_t hdr_got;
    uint32_t in_len, in_chan, in_flags, in_got, in_cap;
    int64_t in_off;
    uint8_t *in_buf;
    uint8_t *out_buf;
    size_t out_len, out_cap, out_off;
    struct pa_stream streams[MAX_CLIENT_STREAMS];
};

static pthread_mutex_t g_srv_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_running = 0;
static int g_listen_fd = -1;
static int g_accept_efd = -1;
static int g_port = 0;
static pthread_t g_accept_th;
static char g_cookie_path[512];
static uint8_t g_cookie[PA_COOKIE_LEN];
static struct pa_client g_clients[MAX_CLIENTS];
static uint32_t g_sink_vol = PA_VOL_NORM;
static int g_sink_muted = 0;
static int32_t g_sink_gain_q16 = 65536;
static int g_global_streams = 0;
static uint32_t g_next_client_id = 1;
static uint32_t g_server_cookie = 0;

static uint32_t rd_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}
static void wr_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);  p[3] = (uint8_t)v;
}

static int32_t vol_to_q16(uint32_t vol, int muted) {
    if (muted || vol == 0) return 0;
    if (vol == PA_VOL_NORM) return 65536;
    double lin = (double)vol / (double)PA_VOL_NORM;
    lin = lin * lin * lin;
    if (lin > 2.0) lin = 2.0;
    return (int32_t)(lin * 65536.0 + 0.5);
}

static uint32_t cvol_avg(const struct pa_cvol *cv) {
    if (cv->ch == 0) return PA_VOL_NORM;
    uint64_t sum = 0;
    for (uint8_t i = 0; i < cv->ch; i++) sum += cv->val[i];
    return (uint32_t)(sum / cv->ch);
}

static void wake_fd(int efd) {
    if (efd < 0) return;
    uint64_t one = 1;
    ssize_t r = write(efd, &one, sizeof(one));
    (void)r;
}

static uint64_t now_ms(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (uint64_t)tv.tv_sec * 1000ULL + (uint64_t)tv.tv_usec / 1000ULL;
}

static uint32_t fmt_info(uint8_t fmt, aaudio_format_t *out_fmt, uint32_t *out_bps) {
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

static const char *fmt_name(uint8_t fmt) {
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

static int parse_fmt_name(const char *s, size_t n, uint8_t *out) {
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

static uint64_t next_pow2(uint64_t v) {
    if (v <= 1) return 1;
    v--;
    v |= v >> 1; v |= v >> 2; v |= v >> 4; v |= v >> 8; v |= v >> 16; v |= v >> 32;
    return v + 1;
}

static uint32_t align_up(uint32_t v, uint32_t a) { return a ? ((v + a - 1) / a) * a : v; }
static uint32_t align_dn(uint32_t v, uint32_t a) { return a ? (v / a) * a : v; }

/* --- Tagstruct reader/writer --- */

struct pa_rd { const uint8_t *p; size_t len, pos; int ok; };

static int tr_tag(struct pa_rd *r, uint8_t t) {
    if (!r->ok || r->pos >= r->len || r->p[r->pos] != t) { r->ok = 0; return 0; }
    r->pos++;
    return 1;
}
static uint8_t tr_u8(struct pa_rd *r) {
    if (!tr_tag(r, 'B') || r->pos >= r->len) { r->ok = 0; return 0; }
    return r->p[r->pos++];
}
static uint32_t tr_u32(struct pa_rd *r) {
    if (!tr_tag(r, 'L') || r->len - r->pos < 4) { r->ok = 0; return 0; }
    uint32_t v = rd_be32(r->p + r->pos);
    r->pos += 4;
    return v;
}
static int tr_bool(struct pa_rd *r) {
    if (!r->ok || r->pos >= r->len) { r->ok = 0; return 0; }
    uint8_t t = r->p[r->pos++];
    if (t == '1') return 1;
    if (t == '0') return 0;
    r->ok = 0;
    return 0;
}
static const char *tr_str(struct pa_rd *r) {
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
static const uint8_t *tr_arb(struct pa_rd *r, uint32_t *out_len) {
    if (!tr_tag(r, 'x') || r->len - r->pos < 4) { r->ok = 0; return NULL; }
    uint32_t n = rd_be32(r->p + r->pos);
    r->pos += 4;
    if (r->len - r->pos < n) { r->ok = 0; return NULL; }
    const uint8_t *d = r->p + r->pos;
    r->pos += n;
    if (out_len) *out_len = n;
    return d;
}
static void tr_spec(struct pa_rd *r, struct pa_spec *ss) {
    if (!tr_tag(r, 'a') || r->len - r->pos < 6) { r->ok = 0; return; }
    ss->fmt = r->p[r->pos++];
    ss->ch = r->p[r->pos++];
    ss->rate = rd_be32(r->p + r->pos);
    r->pos += 4;
}
static void tr_cmap(struct pa_rd *r, struct pa_cmap *cm) {
    if (!tr_tag(r, 'm') || r->pos >= r->len) { r->ok = 0; return; }
    uint8_t ch = r->p[r->pos++];
    if (ch > PA_CHANNELS_MAX || r->len - r->pos < ch) { r->ok = 0; return; }
    cm->ch = ch;
    memcpy(cm->map, r->p + r->pos, ch);
    r->pos += ch;
}
static void tr_cvol(struct pa_rd *r, struct pa_cvol *cv) {
    if (!tr_tag(r, 'v') || r->pos >= r->len) { r->ok = 0; return; }
    uint8_t ch = r->p[r->pos++];
    if (ch > PA_CHANNELS_MAX || r->len - r->pos < (size_t)ch * 4) { r->ok = 0; return; }
    cv->ch = ch;
    for (uint8_t i = 0; i < ch; i++) {
        cv->val[i] = rd_be32(r->p + r->pos);
        r->pos += 4;
    }
}
static void tr_tv(struct pa_rd *r, uint32_t *sec, uint32_t *usec) {
    if (!tr_tag(r, 'T') || r->len - r->pos < 8) { r->ok = 0; return; }
    *sec = rd_be32(r->p + r->pos);
    *usec = rd_be32(r->p + r->pos + 4);
    r->pos += 8;
}
static void tr_skip_proplist(struct pa_rd *r) {
    if (!tr_tag(r, 'P')) return;
    while (r->ok) {
        const char *k = tr_str(r);
        if (!k) break;
        (void)tr_u32(r); /* redundant length emitted by pa_tagstruct_put_proplist */
        (void)tr_arb(r, NULL);
    }
}

struct pa_wr { uint8_t b[4096]; size_t n; int ok; };

static void tw_init(struct pa_wr *w, uint32_t cmd, uint32_t tag) {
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
static void tw_u8(struct pa_wr *w, uint8_t v) { tw_byte(w, 'B'); tw_byte(w, v); }
static void tw_u32(struct pa_wr *w, uint32_t v) { tw_byte(w, 'L'); tw_be32(w, v); }
static void tw_u64(struct pa_wr *w, uint8_t tag, uint64_t v) {
    tw_byte(w, tag); tw_be32(w, (uint32_t)(v >> 32)); tw_be32(w, (uint32_t)v);
}
static void tw_bool(struct pa_wr *w, int v) { tw_byte(w, v ? '1' : '0'); }
static void tw_str(struct pa_wr *w, const char *s) {
    if (!s) { tw_byte(w, 'N'); return; }
    tw_byte(w, 't'); tw_raw(w, s, strlen(s) + 1);
}
static void tw_spec(struct pa_wr *w, uint8_t fmt, uint8_t ch, uint32_t rate) {
    tw_byte(w, 'a'); tw_byte(w, fmt); tw_byte(w, ch); tw_be32(w, rate);
}
static void tw_cmap(struct pa_wr *w, const struct pa_cmap *cm) {
    tw_byte(w, 'm'); tw_byte(w, cm->ch); tw_raw(w, cm->map, cm->ch);
}
static void tw_cvol(struct pa_wr *w, const struct pa_cvol *cv) {
    tw_byte(w, 'v'); tw_byte(w, cv->ch);
    for (uint8_t i = 0; i < cv->ch; i++) tw_be32(w, cv->val[i]);
}
static void tw_vol(struct pa_wr *w, uint32_t v) { tw_byte(w, 'V'); tw_be32(w, v); }
static void tw_tv(struct pa_wr *w, uint32_t sec, uint32_t usec) {
    tw_byte(w, 'T'); tw_be32(w, sec); tw_be32(w, usec);
}
static void tw_empty_proplist(struct pa_wr *w) { tw_byte(w, 'P'); tw_byte(w, 'N'); }

static void tw_prop_str(struct pa_wr *w, const char *k, const char *v) {
    uint32_t n = (uint32_t)strlen(v) + 1;
    tw_str(w, k);
    tw_u32(w, n);
    tw_byte(w, 'x'); tw_be32(w, n); tw_raw(w, v, n);
}

static void tw_pcm_format_info(struct pa_wr *w, const struct pa_spec *ss) {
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

static int client_send(struct pa_client *c, struct pa_wr *w) {
    if (!w->ok || c->closing) return -1;
    uint32_t payload = (uint32_t)(w->n - PA_DESC_BYTES);
    wr_be32(w->b + 0, payload);
    wr_be32(w->b + 4, PA_CHAN_CTRL);
    wr_be32(w->b + 8, 0);
    wr_be32(w->b + 12, 0);
    wr_be32(w->b + 16, 0);

    size_t pending = c->out_len - c->out_off;
    if (pending == 0) {
        c->out_len = c->out_off = 0;
        ssize_t n = send(c->fd, w->b, w->n, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n == (ssize_t)w->n) return 0;
        if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) return -1;
        size_t sent = n > 0 ? (size_t)n : 0;
        size_t rem = w->n - sent;
        if (rem > MAX_OUT_BUF) return -1;
        if (rem > c->out_cap) {
            size_t nc = (size_t)next_pow2(rem < 4096 ? 4096 : rem);
            if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
            uint8_t *nb = realloc(c->out_buf, nc);
            if (!nb) return -1;
            c->out_buf = nb; c->out_cap = nc;
        }
        memcpy(c->out_buf, w->b + sent, rem);
        c->out_len = rem;
        return 0;
    }
    if (pending + w->n > MAX_OUT_BUF) return -1;
    if (c->out_len + w->n > c->out_cap) {
        if (c->out_off > 0) {
            memmove(c->out_buf, c->out_buf + c->out_off, pending);
            c->out_len = pending; c->out_off = 0;
        }
        if (pending + w->n > c->out_cap) {
            size_t nc = (size_t)next_pow2(pending + w->n);
            if (nc > MAX_OUT_BUF) nc = MAX_OUT_BUF;
            uint8_t *nb = realloc(c->out_buf, nc);
            if (!nb) return -1;
            c->out_buf = nb; c->out_cap = nc;
        }
    }
    memcpy(c->out_buf + c->out_len, w->b, w->n);
    c->out_len += w->n;
    return 0;
}

static int send_ack(struct pa_client *c, uint32_t tag) {
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    return client_send(c, &w);
}
static int send_err(struct pa_client *c, uint32_t tag, uint32_t code) {
    struct pa_wr w; tw_init(&w, CMD_ERROR, tag); tw_u32(&w, code);
    return client_send(c, &w);
}

/* --- AAudio stream callbacks & lifecycle --- */

#define RAMP_FRAMES 32U

typedef bool (*aaudio_is_mmap_fn)(AAudioStream *);

static int check_aaudio_mmap(AAudioStream *hw) {
    static int resolved = 0;
    static aaudio_is_mmap_fn fn = NULL;
    if (!__atomic_load_n(&resolved, __ATOMIC_ACQUIRE)) {
        fn = (aaudio_is_mmap_fn)dlsym(RTLD_DEFAULT, "AAudioStream_isMMapUsed");
        __atomic_store_n(&resolved, 1, __ATOMIC_RELEASE);
    }
    return (fn && hw) ? (fn(hw) ? 1 : 0) : -1;
}

static inline float clamp_f32(float v) {
    if (!(v == v)) return 0.0f; /* sanitize NaN */
    if (v > 1.0f) return 1.0f;
    if (v < -1.0f) return -1.0f;
    return v;
}

static inline int16_t f32_to_i16(float v) {
    v = clamp_f32(v);
    int32_t iv = (int32_t)(v * 32767.0f + (v >= 0.0f ? 0.5f : -0.5f));
    if (iv > 32767) iv = 32767;
    else if (iv < -32768) iv = -32768;
    return (int16_t)iv;
}

static void copy_gain_i16(int16_t *dst, const int16_t *src, size_t samples, int32_t g) {
    if (g == 0) { memset(dst, 0, samples * 2); return; }
    if (g == 65536) { memcpy(dst, src, samples * 2); return; }
    for (size_t i = 0; i < samples; i++) {
        int32_t v = (int32_t)(((int64_t)src[i] * g) >> 16);
        if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
        dst[i] = (int16_t)v;
    }
}

static void copy_gain_f32(float *dst, const float *src, size_t samples, int32_t g) {
    if (g == 0) { memset(dst, 0, samples * 4); return; }
    if (g == 65536) {
        for (size_t i = 0; i < samples; i++) dst[i] = clamp_f32(src[i]);
        return;
    }
    float fg = (float)g * (1.0f / 65536.0f);
    for (size_t i = 0; i < samples; i++) dst[i] = clamp_f32(src[i] * fg);
}

static inline void read_ring_frame_f32(const struct pa_stream *s, uint64_t frame_idx, float *out) {
    uint64_t idx = frame_idx & (s->ring_cap_frames - 1);
    uint8_t nch = s->spec.ch;
    if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
        const int16_t *p = (const int16_t *)(s->ring + idx * s->frame_out);
        for (uint8_t ch = 0; ch < nch; ch++) out[ch] = (float)p[ch] * (1.0f / 32768.0f);
    } else {
        const float *p = (const float *)(s->ring + idx * s->frame_out);
        for (uint8_t ch = 0; ch < nch; ch++) out[ch] = clamp_f32(p[ch]);
    }
}

static inline void save_last_out(struct pa_stream *s, const uint8_t *frame_ptr) {
    uint8_t nch = s->spec.ch;
    if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
        const int16_t *p = (const int16_t *)frame_ptr;
        for (uint8_t ch = 0; ch < nch; ch++) s->last_out[ch] = (float)p[ch] * (1.0f / 32768.0f);
    } else {
        const float *p = (const float *)frame_ptr;
        for (uint8_t ch = 0; ch < nch; ch++) s->last_out[ch] = p[ch];
    }
}

static void apply_fade_in(struct pa_stream *s, uint8_t *dst, size_t nframes) {
    size_t ramp = nframes < RAMP_FRAMES ? nframes : RAMP_FRAMES;
    if (ramp == 0) return;
    uint8_t nch = s->spec.ch;
    float inv = 1.0f / (float)ramp;
    if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
        int16_t *p = (int16_t *)dst;
        for (size_t i = 0; i < ramp; i++) {
            float k = (float)(i + 1) * inv;
            for (uint8_t ch = 0; ch < nch; ch++) {
                p[i * nch + ch] = (int16_t)((float)p[i * nch + ch] * k);
            }
        }
    } else {
        float *p = (float *)dst;
        for (size_t i = 0; i < ramp; i++) {
            float k = (float)(i + 1) * inv;
            for (uint8_t ch = 0; ch < nch; ch++) p[i * nch + ch] *= k;
        }
    }
}

static void write_fade_out_silence(struct pa_stream *s, uint8_t *dst, size_t nframes) {
    if (nframes == 0) return;
    uint8_t nch = s->spec.ch;
    int non_zero = 0;
    for (uint8_t ch = 0; ch < nch; ch++) {
        if (s->last_out[ch] != 0.0f) { non_zero = 1; break; }
    }
    size_t ramp = non_zero ? (nframes < RAMP_FRAMES ? nframes : RAMP_FRAMES) : 0;
    if (ramp > 0) {
        float inv = 1.0f / (float)ramp;
        if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
            int16_t *p = (int16_t *)dst;
            for (size_t i = 0; i < ramp; i++) {
                float k = (float)(ramp - 1 - i) * inv;
                for (uint8_t ch = 0; ch < nch; ch++) {
                    p[i * nch + ch] = f32_to_i16(s->last_out[ch] * k);
                }
            }
        } else {
            float *p = (float *)dst;
            for (size_t i = 0; i < ramp; i++) {
                float k = (float)(ramp - 1 - i) * inv;
                for (uint8_t ch = 0; ch < nch; ch++) p[i * nch + ch] = s->last_out[ch] * k;
            }
        }
    }
    if (nframes > ramp) {
        memset(dst + ramp * s->frame_out, 0, (nframes - ramp) * s->frame_out);
    }
    memset(s->last_out, 0, sizeof(s->last_out));
    s->need_fade_in = 1;
}

static aaudio_data_callback_result_t aaudio_data_cb(AAudioStream *hw, void *ud,
                                                    void *audio, int32_t num_frames) {
    struct pa_stream *s = (struct pa_stream *)ud;
    if (num_frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
    size_t want = (size_t)num_frames;
    uint8_t *dst = (uint8_t *)audio;

    /* Lock-free, wait-free consumer path: never blocks or trylock-drops audio bursts. */
    int64_t fw = AAudioStream_getFramesWritten(hw);
    int64_t fr = AAudioStream_getFramesRead(hw);
    if (fw > fr && s->hw_rate > 0) {
        uint64_t us = (uint64_t)(fw - fr) * 1000000ULL / s->hw_rate;
        if (us > 500000ULL) us = 500000ULL;
        __atomic_store_n(&s->hw_latency_us, us, __ATOMIC_RELAXED);
    }

    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_RELAXED);
    uint32_t fg = __atomic_load_n(&s->flush_gen, __ATOMIC_ACQUIRE);
    if (fg != s->cb_flush_gen) {
        uint64_t ft = __atomic_load_n(&s->flush_to_frames, __ATOMIC_ACQUIRE);
        if (ft > rpos) {
            rpos = ft;
            __atomic_store_n(&s->rpos_frames, rpos, __ATOMIC_RELEASE);
        }
        s->cb_flush_gen = fg;
        s->rs_primed = 0;
        s->rs_frac = 0;
        s->need_fade_in = 1;
        memset(s->last_out, 0, sizeof(s->last_out));
    }

    if (__atomic_load_n(&s->corked, __ATOMIC_ACQUIRE) || !s->ring) {
        write_fade_out_silence(s, dst, want);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    int drain_pending = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
    int started_now = 0, uflow_now = 0, drain_done_now = 0;

    if (__atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE)) {
        uint32_t pb_f = __atomic_load_n(&s->prebuf_frames, __ATOMIC_ACQUIRE);
        uint32_t tl_f = __atomic_load_n(&s->tlength_frames, __ATOMIC_ACQUIRE);
        uint64_t burst_need = (s->spec.rate == s->hw_rate)
            ? want
            : (((uint64_t)want * s->spec.rate + s->hw_rate - 1) / s->hw_rate + 3ULL);
        uint64_t gate = pb_f > burst_need ? pb_f : burst_need;
        if (tl_f > 0 && gate > tl_f) gate = tl_f;
        if (avail >= gate || drain_pending) {
            __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->notify_started, 1, __ATOMIC_RELEASE);
            started_now = 1;
        } else {
            write_fade_out_silence(s, dst, want);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
    }

    int32_t sg = __atomic_load_n(&s->gain_q16, __ATOMIC_RELAXED);
    int32_t gg = __atomic_load_n(&g_sink_gain_q16, __ATOMIC_RELAXED);
    int32_t g = (int32_t)(((int64_t)sg * (int64_t)gg) >> 16);

    uint64_t in_consumed = 0;
    size_t out_done = 0;

    if (s->spec.rate == s->hw_rate) {
        uint64_t pop = avail < want ? avail : want;
        uint64_t mask = s->ring_cap_frames - 1;
        uint64_t copied = 0;
        while (copied < pop) {
            uint64_t idx = (rpos + copied) & mask;
            uint64_t chunk = s->ring_cap_frames - idx;
            if (chunk > pop - copied) chunk = pop - copied;
            size_t nsamp = (size_t)(chunk * s->spec.ch);
            const uint8_t *src = s->ring + idx * s->frame_out;
            uint8_t *out = dst + copied * s->frame_out;
            if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
                copy_gain_i16((int16_t *)out, (const int16_t *)src, nsamp, g);
            } else {
                copy_gain_f32((float *)out, (const float *)src, nsamp, g);
            }
            copied += chunk;
        }
        in_consumed = pop;
        out_done = (size_t)pop;
    } else {
        uint8_t nch = s->spec.ch;
        float fgain = (float)g * (1.0f / 65536.0f);
        while (out_done < want) {
            if (!s->rs_primed) {
                if (avail - in_consumed < 3) break;
                read_ring_frame_f32(s, rpos + in_consumed, s->rs_hist[1]);
                memcpy(s->rs_hist[0], s->rs_hist[1], nch * sizeof(float));
                read_ring_frame_f32(s, rpos + in_consumed + 1, s->rs_hist[2]);
                read_ring_frame_f32(s, rpos + in_consumed + 2, s->rs_hist[3]);
                in_consumed += 3;
                s->rs_primed = 1;
                s->rs_frac = 0;
            }
            uint64_t adv = s->rs_frac >> 32;
            if (adv > 0) {
                if (avail - in_consumed < adv) break;
                for (uint64_t k = 0; k < adv; k++) {
                    memcpy(s->rs_hist[0], s->rs_hist[1], nch * sizeof(float));
                    memcpy(s->rs_hist[1], s->rs_hist[2], nch * sizeof(float));
                    memcpy(s->rs_hist[2], s->rs_hist[3], nch * sizeof(float));
                    read_ring_frame_f32(s, rpos + in_consumed, s->rs_hist[3]);
                    in_consumed++;
                }
                s->rs_frac &= 0xFFFFFFFFULL;
            }
            float t = (float)s->rs_frac * (1.0f / 4294967296.0f);
            if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
                int16_t *outp = (int16_t *)(dst + out_done * s->frame_out);
                for (uint8_t ch = 0; ch < nch; ch++) {
                    float y0 = s->rs_hist[0][ch], y1 = s->rs_hist[1][ch];
                    float y2 = s->rs_hist[2][ch], y3 = s->rs_hist[3][ch];
                    float c0 = y1;
                    float c1 = 0.5f * (y2 - y0);
                    float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
                    float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
                    float v = (((c3 * t + c2) * t + c1) * t + c0) * fgain;
                    outp[ch] = f32_to_i16(v);
                }
            } else {
                float *outp = (float *)(dst + out_done * s->frame_out);
                for (uint8_t ch = 0; ch < nch; ch++) {
                    float y0 = s->rs_hist[0][ch], y1 = s->rs_hist[1][ch];
                    float y2 = s->rs_hist[2][ch], y3 = s->rs_hist[3][ch];
                    float c0 = y1;
                    float c1 = 0.5f * (y2 - y0);
                    float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
                    float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
                    float v = (((c3 * t + c2) * t + c1) * t + c0) * fgain;
                    outp[ch] = clamp_f32(v);
                }
            }
            s->rs_frac += s->rs_step;
            out_done++;
        }
    }

    if (out_done > 0) {
        if (s->need_fade_in) {
            apply_fade_in(s, dst, out_done);
            s->need_fade_in = 0;
        }
        save_last_out(s, dst + (out_done - 1) * s->frame_out);
    }

    uint64_t played = __atomic_load_n(&s->playing_frames, __ATOMIC_RELAXED);
    if (in_consumed > 0) {
        if (played == 0) {
            __atomic_store_n(&s->notify_started, 1, __ATOMIC_RELEASE);
            started_now = 1;
        }
        __atomic_store_n(&s->rpos_frames, rpos + in_consumed, __ATOMIC_RELEASE);
    }

    if (out_done < want) {
        size_t miss = want - out_done;
        write_fade_out_silence(s, dst + out_done * s->frame_out, miss);
        if (drain_pending) {
            uint64_t dsf = __atomic_add_fetch(&s->drain_silence_frames, miss, __ATOMIC_RELAXED);
            if (dsf >= s->drain_tail_frames) {
                __atomic_store_n(&s->drain_done, 1, __ATOMIC_RELEASE);
                drain_done_now = 1;
            }
        } else if (played > 0) {
            uint64_t prev_ur = __atomic_load_n(&s->underrun_frames, __ATOMIC_RELAXED);
            if (prev_ur == 0) {
                __atomic_store_n(&s->notify_underflow, 1, __ATOMIC_RELEASE);
                uflow_now = 1;
            }
            __atomic_fetch_add(&s->total_underrun_cbs, 1, __ATOMIC_RELAXED);
            /* Never re-arm prebuffering on transient underflow: avoid cascading silence drops. */
        }
        __atomic_fetch_add(&s->underrun_frames, miss, __ATOMIC_RELAXED);
    } else {
        __atomic_store_n(&s->playing_frames, played + in_consumed, __ATOMIC_RELAXED);
        __atomic_store_n(&s->underrun_frames, 0, __ATOMIC_RELAXED);
    }

    uint32_t tl_f = __atomic_load_n(&s->tlength_frames, __ATOMIC_ACQUIRE);
    uint64_t rem_avail = avail > in_consumed ? (avail - in_consumed) : 0;
    int should_wake = (in_consumed > 0) || (out_done < want && rem_avail < tl_f && !drain_pending)
        || drain_done_now || started_now || uflow_now;
    if (should_wake) wake_fd(s->client->efd);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_err_cb(AAudioStream *hw, void *ud, aaudio_result_t err) {
    (void)hw;
    struct pa_stream *s = (struct pa_stream *)ud;
    LOGW("AAudio error %d (%s) on si=%u", (int)err, AAudio_convertResultToText(err), s->si_idx);
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    wake_fd(s->client->efd);
}

static void stream_close_hw(struct pa_stream *s) {
    if (!s->hw) return;
    AAudioStream *hw = s->hw;
    s->hw = NULL;
    s->hw_started = 0;
    AAudioStream_close(hw);
}

static int stream_open_hw(struct pa_stream *s) {
    AAudioStream *hw = NULL;
    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;

    /* Prefer LOW_LATENCY at native device sample rate (enables MMAP / FastMixer); fall back to NONE. */
    for (int attempt = 0; attempt < 2 && !hw; attempt++) {
        AAudioStreamBuilder *b = NULL;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK || !b) return -1;
        AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
        if (attempt == 0) {
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        } else {
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
            AAudioStreamBuilder_setSampleRate(b, (int32_t)s->spec.rate);
        }
        AAudioStreamBuilder_setChannelCount(b, (int32_t)s->spec.ch);
        AAudioStreamBuilder_setFormat(b, s->out_fmt);
        AAudioStreamBuilder_setDataCallback(b, aaudio_data_cb, s);
        AAudioStreamBuilder_setErrorCallback(b, aaudio_err_cb, s);
        r = AAudioStreamBuilder_openStream(b, &hw);
        AAudioStreamBuilder_delete(b);
        if (r != AAUDIO_OK) hw = NULL;
    }
    if (!hw) {
        LOGW("AAudio openStream failed: %d (%s) rate=%u ch=%u fmt=%d",
             (int)r, AAudio_convertResultToText(r), s->spec.rate, s->spec.ch, (int)s->out_fmt);
        return -1;
    }

    int32_t hrate = AAudioStream_getSampleRate(hw);
    if (hrate <= 0) hrate = (int32_t)s->spec.rate;
    int32_t burst = AAudioStream_getFramesPerBurst(hw);
    int32_t cap = AAudioStream_getBufferCapacityInFrames(hw);
    int32_t perf = AAudioStream_getPerformanceMode(hw);
    if (perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY && burst > 0) {
        /* 3 bursts (~6-12ms) on <=10ms bursts gives XRun headroom under heavy CPU load while staying low latency. */
        int32_t mult = (burst <= hrate / 100) ? 3 : 2;
        int32_t want_buf = burst * mult;
        if (cap > 0 && want_buf > cap) want_buf = cap;
        AAudioStream_setBufferSizeInFrames(hw, want_buf);
    }
    int32_t bsz = AAudioStream_getBufferSizeInFrames(hw);
    if (burst <= 0) burst = hrate / 50;
    if (bsz <= 0) bsz = burst * 2;

    s->hw_rate = (uint32_t)hrate;
    s->hw_burst_frames = (uint32_t)burst;
    s->hw_buf_frames = (uint32_t)bsz;
    s->hw_perf_mode = perf;
    s->hw_mmap = check_aaudio_mmap(hw);
    s->rs_step = (((uint64_t)s->spec.rate << 32) + (s->hw_rate / 2U)) / s->hw_rate;
    s->rs_frac = 0;
    s->rs_primed = 0;
    s->need_fade_in = 1;
    memset(s->last_out, 0, sizeof(s->last_out));

    uint32_t cap_tail = s->hw_rate / 10; /* cap extra drain flush silence at 100 ms */
    s->drain_tail_frames = (s->hw_buf_frames < cap_tail) ? s->hw_buf_frames : cap_tail;
    s->hw = hw;
    s->hw_started = 0;
    return 0;
}

static void stream_ensure_started(struct pa_stream *s) {
    if (!s->hw || s->hw_started) return;
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_ACQUIRE);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    uint32_t pb_f = __atomic_load_n(&s->prebuf_frames, __ATOMIC_ACQUIRE);
    int corked = __atomic_load_n(&s->corked, __ATOMIC_ACQUIRE);
    int prebuf = __atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE);
    int drain = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
    if (corked || (prebuf && avail < pb_f && !drain)) return;
    if (AAudioStream_requestStart(s->hw) == AAUDIO_OK) {
        s->hw_started = 1;
    } else {
        __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    }
}

static void stream_destroy(struct pa_stream *s) {
    if (!s->in_use) return;
    stream_close_hw(s);
    free(s->ring);
    s->ring = NULL;
    s->in_use = 0;
    __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
}

static void stream_compute_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_tl,
                                uint32_t req_pre, uint32_t req_min, uint64_t cap_frames) {
    uint32_t f = s->frame_in;
    uint32_t bps = s->spec.rate * f;
    uint32_t max_bytes = (uint32_t)(cap_frames * f);

    uint32_t hw_r = s->hw_rate ? s->hw_rate : s->spec.rate;
    uint32_t burst_f = s->hw_burst_frames
        ? (uint32_t)(((uint64_t)s->hw_burst_frames * s->spec.rate + hw_r - 1) / hw_r)
        : (s->spec.rate / 50);
    uint32_t hw_buf_f = s->hw_buf_frames
        ? (uint32_t)(((uint64_t)s->hw_buf_frames * s->spec.rate + hw_r - 1) / hw_r)
        : (burst_f * 2);
    uint32_t burst_b = align_up(burst_f * f, f);
    uint32_t hw_buf_b = align_up(hw_buf_f * f, f);

    uint32_t lo_mr = align_up(bps / 200, f); /* 5 ms */
    if (lo_mr < f) lo_mr = f;
    uint32_t def_mr = align_up(bps / 50, f); /* 20 ms */
    uint32_t mr = (req_min == 0 || req_min == PA_INVALID_IDX) ? def_mr : align_up(req_min, f);
    if (mr < lo_mr) mr = lo_mr;
    if (mr > max_bytes / 4) mr = align_dn(max_bytes / 4, f);
    if (mr < f) mr = f;

    /* Enforce real PA headroom: tlength >= max(40ms, 3*burst, hw_buf + 2*minreq). */
    uint32_t min_tl = align_up(bps / 25, f); /* 40 ms */
    if (burst_b * 3 > min_tl) min_tl = burst_b * 3;
    if (hw_buf_b + mr * 2 > min_tl) min_tl = hw_buf_b + mr * 2;
    if (min_tl < f * 4) min_tl = f * 4;
    uint32_t def_tl = align_up(bps / 12, f); /* ~83 ms */
    if (def_tl < min_tl) def_tl = min_tl;
    uint32_t max_tl = align_dn(max_bytes / 2, f);
    if (max_tl < min_tl) max_tl = align_dn(max_bytes, f);

    uint32_t tl = (req_tl == 0 || req_tl == PA_INVALID_IDX) ? def_tl : align_up(req_tl, f);
    if (tl < min_tl) tl = min_tl;
    if (tl > max_tl) tl = max_tl;

    if (mr > tl / 2) mr = align_dn(tl / 2, f);
    if (mr < f) mr = f;

    uint32_t max_pb = (tl > mr) ? (tl - mr) : f;
    uint32_t pb = (req_pre == PA_INVALID_IDX) ? max_pb : align_dn(req_pre, f);
    uint32_t min_pb = hw_buf_b + f * 8;
    if (pb > 0 && pb < min_pb) pb = min_pb;
    if (pb > max_pb) pb = max_pb;

    uint32_t ml = (req_max == 0 || req_max == PA_INVALID_IDX) ? max_bytes : align_up(req_max, f);
    if (ml < tl) ml = tl;
    if (ml > max_bytes) ml = max_bytes;

    s->maxlength = ml;
    s->tlength = tl;
    s->minreq = mr;
    s->prebuf = pb;
    __atomic_store_n(&s->tlength_frames, tl / f, __ATOMIC_RELEASE);
    __atomic_store_n(&s->prebuf_frames, pb / f, __ATOMIC_RELEASE);
}

static int stream_maybe_request(struct pa_client *c, struct pa_stream *s) {
    if (!s->in_use) return 0;
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail_f = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t avail_bytes = avail_f * s->frame_in + s->partial_in;
    int64_t need = (int64_t)s->tlength - (int64_t)avail_bytes - s->in_flight_req;
    int64_t room = (int64_t)s->maxlength - (int64_t)avail_bytes - s->in_flight_req;
    if (need > room) need = room;
    int prebuf = __atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE);
    int drain = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
    int64_t thresh = prebuf ? (int64_t)s->frame_in : (int64_t)s->minreq;
    uint32_t req = 0;
    if (need >= thresh && !drain) {
        req = (uint32_t)need;
        s->in_flight_req += req;
    }
    if (!req) return 0;
    struct pa_wr w;
    tw_init(&w, CMD_REQUEST, PA_INVALID_IDX);
    tw_u32(&w, s->channel);
    tw_u32(&w, req);
    return client_send(c, &w);
}

static void convert_samples(uint8_t fmt, uint8_t *dst, const uint8_t *src, size_t nsamp) {
    if (fmt == FMT_S16LE) { memcpy(dst, src, nsamp * 2); return; }
    if (fmt == FMT_F32LE) { memcpy(dst, src, nsamp * 4); return; }
    if (fmt == FMT_U8) {
        int16_t *d = (int16_t *)dst;
        for (size_t i = 0; i < nsamp; i++) d[i] = (int16_t)(((int32_t)src[i] - 128) << 8);
    } else if (fmt == FMT_S16BE) {
        uint16_t *d = (uint16_t *)dst;
        for (size_t i = 0; i < nsamp; i++) d[i] = (uint16_t)((src[i * 2] << 8) | src[i * 2 + 1]);
    } else if (fmt == FMT_F32BE) {
        uint32_t *d = (uint32_t *)dst;
        for (size_t i = 0; i < nsamp; i++) d[i] = rd_be32(src + i * 4);
    } else if (fmt == FMT_S32LE) {
        float *d = (float *)dst;
        for (size_t i = 0; i < nsamp; i++) {
            int32_t v; memcpy(&v, src + i * 4, 4);
            d[i] = (float)v * (1.0f / 2147483648.0f);
        }
    } else if (fmt == FMT_S24LE) {
        float *d = (float *)dst;
        for (size_t i = 0; i < nsamp; i++) {
            int32_t v = (int32_t)((uint32_t)src[i * 3] | ((uint32_t)src[i * 3 + 1] << 8) |
                                  ((uint32_t)src[i * 3 + 2] << 16));
            if (v & 0x800000) v |= ~0xFFFFFF;
            d[i] = (float)v * (1.0f / 8388608.0f);
        }
    } else if (fmt == FMT_S24_32LE) {
        float *d = (float *)dst;
        for (size_t i = 0; i < nsamp; i++) {
            uint32_t u; memcpy(&u, src + i * 4, 4);
            int32_t v = (int32_t)(u << 8);
            d[i] = (float)v * (1.0f / 2147483648.0f);
        }
    }
}

static void push_frames(struct pa_stream *s, const uint8_t *src, size_t nframes) {
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t used = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t free_f = (used < s->ring_cap_frames) ? (s->ring_cap_frames - used) : 0;
    if (nframes > free_f) nframes = (size_t)free_f;
    uint64_t mask = s->ring_cap_frames - 1;
    size_t done = 0;
    while (done < nframes) {
        uint64_t idx = (wpos + done) & mask;
        size_t chunk = (size_t)(s->ring_cap_frames - idx);
        if (chunk > nframes - done) chunk = nframes - done;
        if (src) {
            convert_samples(s->spec.fmt, s->ring + idx * s->frame_out,
                            src + done * s->frame_in, chunk * s->spec.ch);
        } else {
            memset(s->ring + idx * s->frame_out, 0, chunk * s->frame_out);
        }
        done += chunk;
    }
    __atomic_store_n(&s->wpos_frames, wpos + nframes, __ATOMIC_RELEASE);
}

/* --- Command dispatch --- */

static int sink_name_ok(const char *name) {
    return !name || strcmp(name, SINK_NAME) == 0 || strcmp(name, "0") == 0 ||
        strcmp(name, "@DEFAULT_SINK@") == 0;
}

static void fill_sink_info(struct pa_client *c, struct pa_wr *w) {
    struct pa_cmap cm = { .ch = 2, .map = { 1, 2 } }; /* FRONT_LEFT, FRONT_RIGHT */
    uint32_t sv = __atomic_load_n(&g_sink_vol, __ATOMIC_RELAXED);
    int sm = __atomic_load_n(&g_sink_muted, __ATOMIC_RELAXED);
    struct pa_cvol cv = { .ch = 2, .val = { sv, sv } };
    int running = __atomic_load_n(&g_global_streams, __ATOMIC_RELAXED) > 0;
    tw_u32(w, 0);
    tw_str(w, SINK_NAME);
    tw_str(w, "Android AAudio");
    tw_spec(w, FMT_S16LE, 2, DEFAULT_RATE);
    tw_cmap(w, &cm);
    tw_u32(w, PA_INVALID_IDX);
    tw_cvol(w, &cv);
    tw_bool(w, sm);
    tw_u32(w, PA_INVALID_IDX);
    tw_str(w, NULL);
    tw_u64(w, 'U', 30000ULL);
    tw_str(w, "module-aaudio-sink.c");
    tw_u32(w, 0x0002U | 0x0080U); /* PA_SINK_LATENCY | PA_SINK_DYNAMIC_LATENCY */
    if (c->ver >= 13) {
        tw_empty_proplist(w);
        tw_u64(w, 'U', 30000ULL);
    }
    if (c->ver >= 15) {
        tw_vol(w, PA_VOL_NORM);
        tw_u32(w, running ? 0U : 1U); /* RUNNING / IDLE */
        tw_u32(w, 65537U);
        tw_u32(w, PA_INVALID_IDX);
    }
    if (c->ver >= 16) {
        tw_u32(w, 0);
        tw_str(w, NULL);
    }
    if (c->ver >= 21) {
        tw_u8(w, 1);
        tw_pcm_format_info(w, NULL); /* any PCM */
    }
}

static void fill_sink_input_info(struct pa_client *c, struct pa_wr *w, struct pa_stream *s) {
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t buf_us = s->spec.rate ? avail * 1000000ULL / s->spec.rate : 0;
    uint64_t hw_us = __atomic_load_n(&s->hw_latency_us, __ATOMIC_RELAXED);
    int muted = s->muted;
    int corked = __atomic_load_n(&s->corked, __ATOMIC_RELAXED);
    tw_u32(w, s->si_idx);
    tw_str(w, "oronix-stream");
    tw_u32(w, PA_INVALID_IDX);
    tw_u32(w, c->idx);
    tw_u32(w, 0);
    tw_spec(w, s->spec.fmt, s->spec.ch, s->spec.rate);
    tw_cmap(w, &s->cmap);
    tw_cvol(w, &s->cvol);
    tw_u64(w, 'U', buf_us);
    tw_u64(w, 'U', hw_us);
    tw_str(w, "copy");
    tw_str(w, "protocol-native.c");
    if (c->ver >= 11) tw_bool(w, muted);
    if (c->ver >= 13) tw_empty_proplist(w);
    if (c->ver >= 19) tw_bool(w, corked);
    if (c->ver >= 20) { tw_bool(w, 1); tw_bool(w, 1); }
    if (c->ver >= 21) tw_pcm_format_info(w, &s->spec);
}

static struct pa_stream *find_chan(struct pa_client *c, uint32_t ch) {
    if (ch >= MAX_CLIENT_STREAMS || !c->streams[ch].in_use) return NULL;
    return &c->streams[ch];
}

static struct pa_stream *find_si(struct pa_client *c, uint32_t si) {
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        if (c->streams[i].in_use && c->streams[i].si_idx == si) return &c->streams[i];
    }
    return NULL;
}

static int handle_cmd(struct pa_client *c) {
    struct pa_rd r = { c->in_buf, c->in_len, 0, 1 };
    uint32_t cmd = tr_u32(&r);
    uint32_t tag = tr_u32(&r);
    if (!r.ok) return -1;

    if (cmd == CMD_AUTH) {
        uint32_t raw_ver = tr_u32(&r);
        uint32_t clen = 0;
        const uint8_t *ck = tr_arb(&r, &clen);
        if (!r.ok || clen != PA_COOKIE_LEN) return -1;
        uint32_t ver = raw_ver & PA_VER_MASK;
        if (ver < 8) return send_err(c, tag, ERR_VERSION);
        uint8_t diff = 0;
        for (int i = 0; i < PA_COOKIE_LEN; i++) diff |= ck[i] ^ g_cookie[i];
        if (diff != 0) {
            LOGW("Rejected client with invalid PulseAudio cookie");
            send_err(c, tag, ERR_ACCESS);
            return -1;
        }
        c->ver = ver < PA_PROTO_VER ? ver : PA_PROTO_VER;
        c->authorized = 1;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, PA_PROTO_VER); /* no SHM (0x80000000) or memfd (0x40000000) flags */
        return client_send(c, &w);
    }

    if (!c->authorized) return send_err(c, tag, ERR_ACCESS);

    switch (cmd) {
    case CMD_SET_CLIENT_NAME: {
        if (c->ver < 13) (void)tr_str(&r); else tr_skip_proplist(&r);
        if (!r.ok) return -1;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        if (c->ver >= 13) tw_u32(&w, c->idx);
        return client_send(c, &w);
    }
    case CMD_GET_SERVER_INFO: {
        struct pa_cmap cm = { .ch = 2, .map = { 1, 2 } };
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_str(&w, "pulseaudio");
        tw_str(&w, "17.0.0-oronix");
        tw_str(&w, "root");
        tw_str(&w, "localhost");
        tw_spec(&w, FMT_S16LE, 2, DEFAULT_RATE);
        tw_str(&w, SINK_NAME);
        tw_str(&w, NULL);
        tw_u32(&w, g_server_cookie);
        if (c->ver >= 15) tw_cmap(&w, &cm);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INFO: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_info(c, &w);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_info(c, &w);
        return client_send(c, &w);
    }
    case CMD_LOOKUP_SINK: {
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if (!sink_name_ok(name)) return send_err(c, tag, ERR_NOENTITY);
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, 0);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INPUT_INFO: {
        uint32_t si = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_input_info(c, &w, s);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INPUT_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
            if (c->streams[i].in_use) fill_sink_input_info(c, &w, &c->streams[i]);
        }
        return client_send(c, &w);
    }
    case CMD_STAT: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        for (int i = 0; i < 5; i++) tw_u32(&w, 0);
        return client_send(c, &w);
    }
    case CMD_LOOKUP_SOURCE:
    case CMD_GET_SOURCE_INFO:
        return send_err(c, tag, ERR_NOENTITY);
    case CMD_GET_SOURCE_INFO_LIST:
    case CMD_GET_MODULE_INFO_LIST:
    case CMD_GET_CLIENT_INFO_LIST:
    case CMD_GET_SOURCE_OUTPUT_INFO_LIST:
    case CMD_GET_SAMPLE_INFO_LIST:
    case CMD_GET_CARD_INFO_LIST:
    case CMD_SUBSCRIBE:
    case CMD_SET_DEFAULT_SINK:
    case CMD_SET_PLAYBACK_STREAM_NAME:
    case CMD_UPDATE_PLAYBACK_STREAM_PROPLIST:
    case CMD_UPDATE_CLIENT_PROPLIST:
    case CMD_REMOVE_PLAYBACK_STREAM_PROPLIST:
    case CMD_REMOVE_CLIENT_PROPLIST:
    case CMD_SET_SINK_PORT:
        return send_ack(c, tag);
    case CMD_SET_SINK_VOLUME: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        struct pa_cvol cv; tr_cvol(&r, &cv);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        uint32_t v = cvol_avg(&cv);
        __atomic_store_n(&g_sink_vol, v, __ATOMIC_RELAXED);
        int m = __atomic_load_n(&g_sink_muted, __ATOMIC_RELAXED);
        __atomic_store_n(&g_sink_gain_q16, vol_to_q16(v, m), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_MUTE: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        int m = tr_bool(&r);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        __atomic_store_n(&g_sink_muted, m, __ATOMIC_RELAXED);
        uint32_t v = __atomic_load_n(&g_sink_vol, __ATOMIC_RELAXED);
        __atomic_store_n(&g_sink_gain_q16, vol_to_q16(v, m), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_INPUT_VOLUME: {
        uint32_t si = tr_u32(&r);
        struct pa_cvol cv; tr_cvol(&r, &cv);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        s->cvol = cv;
        __atomic_store_n(&s->gain_q16, vol_to_q16(cvol_avg(&cv), s->muted), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_INPUT_MUTE: {
        uint32_t si = tr_u32(&r);
        int m = tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        s->muted = m;
        __atomic_store_n(&s->gain_q16, vol_to_q16(cvol_avg(&s->cvol), m), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_CREATE_PLAYBACK_STREAM: {
        struct pa_spec ss = {0};
        struct pa_cmap cm = {0};
        struct pa_cvol cv = {0};
        if (c->ver < 13) (void)tr_str(&r);
        tr_spec(&r, &ss);
        tr_cmap(&r, &cm);
        uint32_t sink_idx = tr_u32(&r);
        const char *sink_name = tr_str(&r);
        uint32_t req_max = tr_u32(&r);
        int corked = tr_bool(&r);
        uint32_t req_tl = tr_u32(&r);
        uint32_t req_pre = tr_u32(&r);
        uint32_t req_min = tr_u32(&r);
        (void)tr_u32(&r); /* syncid */
        tr_cvol(&r, &cv);
        int fix_fmt = 0, fix_rate = 0, fix_ch = 0, muted = 0, vol_set = 1;
        if (c->ver >= 12) {
            (void)tr_bool(&r); (void)tr_bool(&r); /* no_remap, no_remix */
            fix_fmt = tr_bool(&r); fix_rate = tr_bool(&r); fix_ch = tr_bool(&r);
            (void)tr_bool(&r); (void)tr_bool(&r); /* no_move, variable_rate */
        }
        if (c->ver >= 13) {
            muted = tr_bool(&r);
            (void)tr_bool(&r); /* adjust_latency */
            tr_skip_proplist(&r);
        }
        if (c->ver >= 14) {
            vol_set = tr_bool(&r);
            (void)tr_bool(&r); /* early_requests */
        }
        if (c->ver >= 15) {
            (void)tr_bool(&r); (void)tr_bool(&r); (void)tr_bool(&r);
        }
        if (c->ver >= 17) (void)tr_bool(&r); /* relative_volume */
        if (c->ver >= 18) (void)tr_bool(&r); /* passthrough */
        uint8_t n_formats = 0;
        int got_pcm = 0;
        if (c->ver >= 21) {
            n_formats = tr_u8(&r);
            for (uint8_t fi = 0; fi < n_formats && r.ok; fi++) {
                if (!tr_tag(&r, 'f')) break;
                uint8_t enc = tr_u8(&r);
                if (!tr_tag(&r, 'P')) break;
                struct pa_spec fss = { FMT_S16LE, 2, DEFAULT_RATE };
                int fmt_ok = (enc == 0 || enc == 1); /* ANY or PCM */
                while (r.ok) {
                    const char *k = tr_str(&r);
                    if (!k) break;
                    (void)tr_u32(&r);
                    uint32_t vlen = 0;
                    const uint8_t *vd = tr_arb(&r, &vlen);
                    if (!r.ok || !vd || vlen == 0 || !fmt_ok || got_pcm) continue;
                    size_t sl = strnlen((const char *)vd, vlen);
                    if (strcmp(k, "format.sample_format") == 0) {
                        if (!parse_fmt_name((const char *)vd, sl, &fss.fmt)) fmt_ok = 0;
                    } else if (strcmp(k, "format.rate") == 0) {
                        char nb[16]; size_t cn = sl < 15 ? sl : 15; memcpy(nb, vd, cn); nb[cn] = '\0';
                        unsigned long rv = strtoul(nb, NULL, 10);
                        if (rv >= 8000 && rv <= 192000) fss.rate = (uint32_t)rv;
                    } else if (strcmp(k, "format.channels") == 0) {
                        char nb[16]; size_t cn = sl < 15 ? sl : 15; memcpy(nb, vd, cn); nb[cn] = '\0';
                        unsigned long cv2 = strtoul(nb, NULL, 10);
                        if (cv2 >= 1 && cv2 <= 8) fss.ch = (uint8_t)cv2;
                    }
                }
                if (fmt_ok && !got_pcm) { ss = fss; got_pcm = 1; }
            }
        }
        if (!r.ok) return -1;
        if (n_formats > 0 && !got_pcm) return send_err(c, tag, ERR_NOTSUPPORTED);
        if ((sink_idx != 0 && sink_idx != PA_INVALID_IDX) || !sink_name_ok(sink_name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        if (fix_fmt) ss.fmt = FMT_S16LE;
        if (fix_rate) ss.rate = DEFAULT_RATE;
        if (fix_ch) { ss.ch = 2; cm.ch = 2; cm.map[0] = 1; cm.map[1] = 2; }
        aaudio_format_t out_fmt;
        uint32_t out_bps = 0;
        uint32_t in_bps = fmt_info(ss.fmt, &out_fmt, &out_bps);
        if (!in_bps || ss.ch == 0 || ss.ch > 8 || ss.rate < 8000 || ss.rate > 192000) {
            return send_err(c, tag, ERR_NOTSUPPORTED);
        }
        if (cm.ch != ss.ch) {
            cm.ch = ss.ch;
            if (ss.ch == 1) cm.map[0] = 0;
            else for (uint8_t i = 0; i < ss.ch; i++) cm.map[i] = (uint8_t)(i + 1);
        }
        int slot = -1;
        for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
            if (!c->streams[i].in_use) { slot = i; break; }
        }
        if (slot < 0 || __atomic_add_fetch(&g_global_streams, 1, __ATOMIC_RELAXED) > MAX_GLOBAL_STREAMS) {
            if (slot >= 0) __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
            return send_err(c, tag, ERR_BUSY);
        }

        struct pa_stream *s = &c->streams[slot];
        memset(s, 0, sizeof(*s));
        s->in_use = 1;
        s->channel = (uint32_t)slot;
        s->si_idx = c->idx * 16U + (uint32_t)slot;
        s->client = c;
        s->spec = ss;
        s->cmap = cm;
        if (vol_set && cv.ch == ss.ch) {
            s->cvol = cv;
        } else {
            s->cvol.ch = ss.ch;
            for (uint8_t i = 0; i < ss.ch; i++) s->cvol.val[i] = PA_VOL_NORM;
        }
        s->muted = muted;
        s->gain_q16 = vol_to_q16(cvol_avg(&s->cvol), muted);
        s->out_fmt = out_fmt;
        s->in_bps = in_bps;
        s->out_bps = out_bps;
        s->frame_in = ss.ch * in_bps;
        s->frame_out = ss.ch * out_bps;

        uint64_t half_sec = (uint64_t)ss.rate * s->frame_in / 2;
        uint64_t want_bytes = (req_max != 0 && req_max != PA_INVALID_IDX) ? req_max : half_sec;
        if (want_bytes < half_sec) want_bytes = half_sec;
        if (req_tl != 0 && req_tl != PA_INVALID_IDX && (uint64_t)req_tl * 2 > want_bytes) want_bytes = (uint64_t)req_tl * 2;
        if (want_bytes < 65536) want_bytes = 65536;
        uint64_t max_in = (uint64_t)MAX_RING_BYTES * s->frame_in / s->frame_out;
        if (want_bytes > max_in) want_bytes = max_in;
        uint64_t cap_f = next_pow2(want_bytes / s->frame_in);
        while (cap_f * s->frame_out > MAX_RING_BYTES && cap_f > 256) cap_f >>= 1;
        s->ring_cap_frames = cap_f;
        s->ring = calloc((size_t)cap_f, s->frame_out);
        if (!s->ring) { stream_destroy(s); return send_err(c, tag, ERR_INTERNAL); }

        /* Open AAudio before computing buffer attrs so tlength/prebuf respect actual burst & HW FIFO. */
        if (stream_open_hw(s) != 0) {
            stream_destroy(s);
            return send_err(c, tag, ERR_INTERNAL);
        }
        stream_compute_attr(s, req_max, req_tl, req_pre, req_min, cap_f);
        __atomic_store_n(&s->corked, corked, __ATOMIC_RELEASE);
        __atomic_store_n(&s->prebuffering, s->prebuf_frames > 0 ? 1 : 0, __ATOMIC_RELEASE);
        s->in_flight_req = s->tlength;
        stream_ensure_started(s);

        uint64_t sink_cfg_us = s->hw_rate ? (uint64_t)s->hw_buf_frames * 1000000ULL / s->hw_rate : 30000ULL;
        LOGI("Opened playback stream si=%u ch=%u fmt=%u rate=%u->%u perf=%d mmap=%d burst=%u hwbuf=%u tl=%u mr=%u pb=%u corked=%d",
             s->si_idx, ss.ch, ss.fmt, ss.rate, s->hw_rate, s->hw_perf_mode, s->hw_mmap,
             s->hw_burst_frames, s->hw_buf_frames, s->tlength, s->minreq, s->prebuf, corked);

        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, s->channel);
        tw_u32(&w, s->si_idx);
        tw_u32(&w, s->tlength); /* initial requested bytes */
        if (c->ver >= 9) {
            tw_u32(&w, s->maxlength);
            tw_u32(&w, s->tlength);
            tw_u32(&w, s->prebuf);
            tw_u32(&w, s->minreq);
        }
        if (c->ver >= 12) {
            tw_spec(&w, ss.fmt, ss.ch, ss.rate);
            tw_cmap(&w, &cm);
            tw_u32(&w, 0);
            tw_str(&w, SINK_NAME);
            tw_bool(&w, 0);
        }
        if (c->ver >= 13) tw_u64(&w, 'U', sink_cfg_us);
        if (c->ver >= 21) tw_pcm_format_info(&w, &ss);
        return client_send(c, &w);
    }
    case CMD_DELETE_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        stream_destroy(s);
        return send_ack(c, tag);
    }
    case CMD_CORK_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        int cork = tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        __atomic_store_n(&s->corked, cork, __ATOMIC_RELEASE);
        if (cork) __atomic_store_n(&s->underrun_frames, 0, __ATOMIC_RELAXED);
        if (cork && s->hw && s->hw_started) {
            AAudioStream_requestPause(s->hw);
            s->hw_started = 0;
        } else if (!cork) {
            stream_ensure_started(s);
        }
        return send_ack(c, tag);
    }
    case CMD_FLUSH_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        int hw_quiesced = 1;
        if (s->hw) {
            aaudio_stream_state_t st = AAUDIO_STREAM_STATE_UNKNOWN;
            if (s->hw_started) {
                AAudioStream_requestPause(s->hw);
                AAudioStream_waitForStateChange(s->hw, AAUDIO_STREAM_STATE_PAUSING, &st, 40000000LL);
                s->hw_started = 0;
            }
            AAudioStream_requestFlush(s->hw);
            AAudioStream_waitForStateChange(s->hw, AAUDIO_STREAM_STATE_FLUSHING, &st, 40000000LL);
            st = AAudioStream_getState(s->hw);
            hw_quiesced = (st == AAUDIO_STREAM_STATE_OPEN || st == AAUDIO_STREAM_STATE_PAUSED ||
                           st == AAUDIO_STREAM_STATE_FLUSHED || st == AAUDIO_STREAM_STATE_STOPPED);
        }
        uint32_t dtag = 0;
        int had_drain = 0;
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        __atomic_store_n(&s->flush_to_frames, wpos, __ATOMIC_RELEASE);
        __atomic_fetch_add(&s->flush_gen, 1, __ATOMIC_RELEASE);
        if (hw_quiesced) {
            __atomic_store_n(&s->rpos_frames, wpos, __ATOMIC_RELEASE);
            s->rs_primed = 0;
            s->rs_frac = 0;
            s->need_fade_in = 1;
            memset(s->last_out, 0, sizeof(s->last_out));
        }
        s->partial_in = 0;
        __atomic_store_n(&s->prebuffering, s->prebuf_frames > 0 ? 1 : 0, __ATOMIC_RELEASE);
        __atomic_store_n(&s->underrun_frames, 0, __ATOMIC_RELAXED);
        if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
            had_drain = 1; dtag = s->drain_tag;
            __atomic_store_n(&s->drain_pending, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->drain_done, 0, __ATOMIC_RELEASE);
        }
        if (had_drain && send_ack(c, dtag) != 0) return -1;
        if (send_ack(c, tag) != 0) return -1;
        stream_ensure_started(s);
        return stream_maybe_request(c, s);
    }
    case CMD_TRIGGER_PLAYBACK_STREAM:
    case CMD_PREBUF_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        if (cmd == CMD_TRIGGER_PLAYBACK_STREAM) {
            __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
            stream_ensure_started(s);
        } else if (s->prebuf_frames > 0) {
            __atomic_store_n(&s->prebuffering, 1, __ATOMIC_RELEASE);
        }
        return send_ack(c, tag);
    }
    case CMD_DRAIN_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        int immediate = 0, busy = 0;
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
            busy = 1;
        } else if (!s->hw || (__atomic_load_n(&s->corked, __ATOMIC_ACQUIRE) && wpos <= rpos)) {
            immediate = 1;
        } else {
            s->drain_tag = tag;
            __atomic_store_n(&s->drain_done, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->drain_silence_frames, 0, __ATOMIC_RELAXED);
            __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->drain_pending, 1, __ATOMIC_RELEASE);
        }
        if (busy) return send_err(c, tag, ERR_BUSY);
        if (immediate) return send_ack(c, tag);
        stream_ensure_started(s);
        return 0;
    }
    case CMD_GET_PLAYBACK_LATENCY: {
        uint32_t ch = tr_u32(&r);
        uint32_t tv_s = 0, tv_u = 0;
        tr_tv(&r, &tv_s, &tv_u);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        struct timeval now; gettimeofday(&now, NULL);
        uint64_t sink_us = __atomic_load_n(&s->hw_latency_us, __ATOMIC_RELAXED);
        uint64_t ur_f = __atomic_load_n(&s->underrun_frames, __ATOMIC_RELAXED);
        uint64_t pf_f = __atomic_load_n(&s->playing_frames, __ATOMIC_RELAXED);
        int playing = (!__atomic_load_n(&s->corked, __ATOMIC_RELAXED)
                       && !__atomic_load_n(&s->prebuffering, __ATOMIC_RELAXED)
                       && ur_f == 0 && s->hw_started);
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        int64_t wi = (int64_t)(wpos * s->frame_in + s->partial_in);
        int64_t ri = (int64_t)(rpos * s->frame_in);
        uint64_t ur = ur_f * s->frame_in;
        uint64_t pf = playing ? pf_f * s->frame_in : 0;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u64(&w, 'U', sink_us);
        tw_u64(&w, 'U', 0);
        tw_bool(&w, playing);
        tw_tv(&w, tv_s, tv_u);
        tw_tv(&w, (uint32_t)now.tv_sec, (uint32_t)now.tv_usec);
        tw_u64(&w, 'r', (uint64_t)wi);
        tw_u64(&w, 'r', (uint64_t)ri);
        if (c->ver >= 13) {
            tw_u64(&w, 'R', ur);
            tw_u64(&w, 'R', pf);
        }
        return client_send(c, &w);
    }
    case CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR: {
        uint32_t ch = tr_u32(&r);
        uint32_t ml = tr_u32(&r), tl = tr_u32(&r), pb = tr_u32(&r), mr = tr_u32(&r);
        if (c->ver >= 13) (void)tr_bool(&r);
        if (c->ver >= 14) (void)tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        stream_compute_attr(s, ml, tl, pb, mr, s->ring_cap_frames);
        uint64_t sink_cfg_us = s->hw_rate ? (uint64_t)s->hw_buf_frames * 1000000ULL / s->hw_rate : 30000ULL;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, s->maxlength);
        tw_u32(&w, s->tlength);
        tw_u32(&w, s->prebuf);
        tw_u32(&w, s->minreq);
        if (c->ver >= 13) tw_u64(&w, 'U', sink_cfg_us);
        if (client_send(c, &w) != 0) return -1;
        return stream_maybe_request(c, s);
    }
    case CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE: {
        uint32_t ch = tr_u32(&r);
        uint32_t rate = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        if (rate < 8000 || rate > 192000) return send_err(c, tag, ERR_INVALID);
        if (rate != s->spec.rate) {
            stream_close_hw(s);
            s->spec.rate = rate;
            if (stream_open_hw(s) != 0) return send_err(c, tag, ERR_INTERNAL);
            stream_compute_attr(s, s->maxlength, s->tlength, s->prebuf, s->minreq, s->ring_cap_frames);
            stream_ensure_started(s);
        }
        return send_ack(c, tag);
    }
    case CMD_EXIT:
        return send_err(c, tag, ERR_ACCESS);
    default:
        return send_err(c, tag, ERR_NOTSUPPORTED);
    }
}

static int handle_pcm(struct pa_client *c) {
    if (!c->authorized || (c->in_flags & PA_FLAG_SHMMASK)) return -1;
    struct pa_stream *s = find_chan(c, c->in_chan);
    if (!s) return 0;

    uint32_t seek = c->in_flags & PA_FLAG_SEEKMASK;
    s->in_flight_req -= (int64_t)c->in_len;
    if (seek == 0 && c->in_off != 0) s->in_flight_req -= c->in_off;
    if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
        __atomic_store_n(&s->drain_silence_frames, 0, __ATOMIC_RELAXED);
    }

    if (seek == 0 && c->in_off > 0) {
        size_t pad = (size_t)c->in_off / s->frame_in;
        if (pad > 0) push_frames(s, NULL, pad);
    } else if ((seek == 0 && c->in_off < 0) || seek == 1 || seek == 2) {
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        int64_t cur_w = (int64_t)wpos * s->frame_in;
        int64_t margin_f = s->hw_burst_frames
            ? (int64_t)((uint64_t)s->hw_burst_frames * s->spec.rate / (s->hw_rate ? s->hw_rate : s->spec.rate) * 2ULL)
            : 0;
        int64_t safe_r = (int64_t)(rpos + (uint64_t)margin_f) * s->frame_in;
        int64_t cur_r = (int64_t)rpos * s->frame_in;
        int64_t tgt = (seek == 0) ? cur_w + c->in_off : (seek == 2 ? cur_r + c->in_off : c->in_off);
        if (tgt < safe_r) tgt = safe_r;
        if (tgt < cur_w) {
            __atomic_store_n(&s->wpos_frames, (uint64_t)(tgt / s->frame_in), __ATOMIC_RELEASE);
            s->partial_in = 0;
        }
    }

    const uint8_t *p = c->in_buf;
    size_t rem = c->in_len;
    if (s->partial_in > 0 && s->frame_in <= sizeof(s->partial_buf)) {
        size_t need = s->frame_in - s->partial_in;
        size_t take = rem < need ? rem : need;
        memcpy(s->partial_buf + s->partial_in, p, take);
        s->partial_in += (uint32_t)take;
        p += take; rem -= take;
        if (s->partial_in == s->frame_in) {
            push_frames(s, s->partial_buf, 1);
            s->partial_in = 0;
        }
    }
    size_t nf = rem / s->frame_in;
    if (nf > 0) {
        push_frames(s, p, nf);
        p += nf * s->frame_in;
        rem -= nf * s->frame_in;
    }
    if (rem > 0 && rem < sizeof(s->partial_buf)) {
        memcpy(s->partial_buf, p, rem);
        s->partial_in = (uint32_t)rem;
    }

    stream_ensure_started(s);
    return stream_maybe_request(c, s);
}

static int service_streams(struct pa_client *c) {
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        struct pa_stream *s = &c->streams[i];
        if (!s->in_use) continue;
        if (__atomic_exchange_n(&s->need_reopen, 0, __ATOMIC_ACQ_REL)) {
            stream_close_hw(s);
            if (stream_open_hw(s) == 0) {
                stream_compute_attr(s, s->maxlength, s->tlength, s->prebuf, s->minreq, s->ring_cap_frames);
                stream_ensure_started(s);
            } else {
                uint32_t ch = s->channel;
                stream_destroy(s);
                struct pa_wr w; tw_init(&w, CMD_PLAYBACK_STREAM_KILLED, PA_INVALID_IDX);
                tw_u32(&w, ch);
                if (client_send(c, &w) != 0) return -1;
                continue;
            }
        }
        int started = __atomic_exchange_n(&s->notify_started, 0, __ATOMIC_ACQ_REL);
        int uflow = __atomic_exchange_n(&s->notify_underflow, 0, __ATOMIC_ACQ_REL);
        int ddone = 0;
        uint32_t dtag = 0;
        if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE) &&
            __atomic_exchange_n(&s->drain_done, 0, __ATOMIC_ACQ_REL)) {
            ddone = 1; dtag = s->drain_tag;
            __atomic_store_n(&s->drain_pending, 0, __ATOMIC_RELEASE);
        }
        if (uflow) {
            uint64_t t = now_ms();
            if (t - s->last_underrun_log_ms >= 5000ULL) {
                s->last_underrun_log_ms = t;
                int32_t xruns = s->hw ? AAudioStream_getXRunCount(s->hw) : -1;
                LOGW("Stream si=%u underrun_cbs=%llu hw_xruns=%d",
                     s->si_idx,
                     (unsigned long long)__atomic_load_n(&s->total_underrun_cbs, __ATOMIC_RELAXED),
                     xruns);
            }
        }
        if (started) {
            struct pa_wr w; tw_init(&w, CMD_STARTED, PA_INVALID_IDX); tw_u32(&w, s->channel);
            if (client_send(c, &w) != 0) return -1;
        }
        if (uflow) {
            struct pa_wr w; tw_init(&w, CMD_UNDERFLOW, PA_INVALID_IDX); tw_u32(&w, s->channel);
            if (client_send(c, &w) != 0) return -1;
        }
        if (ddone && send_ack(c, dtag) != 0) return -1;
        if (stream_maybe_request(c, s) != 0) return -1;
    }
    return 0;
}

static void *client_thread(void *arg) {
    struct pa_client *c = (struct pa_client *)arg;
    uint64_t deadline = now_ms() + AUTH_TIMEOUT_MS;
    int alive = 1;

    while (alive && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE) && !c->closing) {
        struct pollfd pfds[2] = {
            { .fd = c->fd, .events = POLLIN | (c->out_len > c->out_off ? POLLOUT : 0) },
            { .fd = c->efd, .events = POLLIN },
        };
        int timeout = c->authorized ? 500 : (int)(deadline > now_ms() ? deadline - now_ms() : 0);
        int pr = poll(pfds, 2, timeout);
        if (pr < 0) { if (errno == EINTR) continue; break; }
        if (!c->authorized && now_ms() >= deadline) break;

        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            while (read(c->efd, &tmp, sizeof(tmp)) > 0) {}
        }
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) break;

        if (pfds[0].revents & POLLOUT) {
            while (c->out_len > c->out_off) {
                ssize_t n = send(c->fd, c->out_buf + c->out_off, c->out_len - c->out_off,
                                 MSG_NOSIGNAL | MSG_DONTWAIT);
                if (n > 0) { c->out_off += (size_t)n; continue; }
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                alive = 0; break;
            }
            if (c->out_off == c->out_len) c->out_off = c->out_len = 0;
        }

        if (alive && (pfds[0].revents & POLLIN)) {
            for (;;) {
                if (c->hdr_got < PA_DESC_BYTES) {
                    ssize_t n = recv(c->fd, c->hdr + c->hdr_got, PA_DESC_BYTES - c->hdr_got, MSG_DONTWAIT);
                    if (n == 0) { alive = 0; break; }
                    if (n < 0) { if (errno == EAGAIN || errno == EWOULDBLOCK) break; alive = 0; break; }
                    c->hdr_got += (uint32_t)n;
                    if (c->hdr_got < PA_DESC_BYTES) break;
                    c->in_len = rd_be32(c->hdr + 0);
                    c->in_chan = rd_be32(c->hdr + 4);
                    c->in_off = (int64_t)(((uint64_t)rd_be32(c->hdr + 8) << 32) | rd_be32(c->hdr + 12));
                    c->in_flags = rd_be32(c->hdr + 16);
                    c->in_got = 0;
                    if (c->in_len > MAX_FRAME_LEN) { alive = 0; break; }
                    if (c->in_len > c->in_cap) {
                        uint8_t *nb = realloc(c->in_buf, c->in_len);
                        if (!nb) { alive = 0; break; }
                        c->in_buf = nb; c->in_cap = c->in_len;
                    }
                }
                if (c->in_got < c->in_len) {
                    ssize_t n = recv(c->fd, c->in_buf + c->in_got, c->in_len - c->in_got, MSG_DONTWAIT);
                    if (n == 0) { alive = 0; break; }
                    if (n < 0) { if (errno == EAGAIN || errno == EWOULDBLOCK) break; alive = 0; break; }
                    c->in_got += (uint32_t)n;
                    if (c->in_got < c->in_len) break;
                }
                int rc = (c->in_chan == PA_CHAN_CTRL) ? handle_cmd(c) : handle_pcm(c);
                c->hdr_got = 0;
                if (c->in_cap > 262144U) { free(c->in_buf); c->in_buf = NULL; c->in_cap = 0; }
                if (rc != 0) { alive = 0; break; }
            }
        }
        if (alive && c->authorized && service_streams(c) != 0) alive = 0;
    }

    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) stream_destroy(&c->streams[i]);
    free(c->in_buf); c->in_buf = NULL; c->in_cap = 0;
    free(c->out_buf); c->out_buf = NULL; c->out_cap = 0;

    pthread_mutex_lock(&g_srv_lock);
    int fd = c->fd, efd = c->efd;
    c->fd = -1; c->efd = -1;
    c->in_use = 0;
    c->joinable = 1;
    pthread_mutex_unlock(&g_srv_lock);
    if (fd >= 0) close(fd);
    if (efd >= 0) close(efd);
    return NULL;
}

static void reap_finished_clients(void) {
    pthread_t to_join[MAX_CLIENTS];
    int nj = 0;
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (!g_clients[i].in_use && g_clients[i].joinable) {
            to_join[nj++] = g_clients[i].th;
            g_clients[i].joinable = 0;
        }
    }
    pthread_mutex_unlock(&g_srv_lock);
    for (int i = 0; i < nj; i++) pthread_join(to_join[i], NULL);
}

static void *accept_thread(void *arg) {
    (void)arg;
    while (__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        struct pollfd pfds[2] = {
            { .fd = g_listen_fd, .events = POLLIN },
            { .fd = g_accept_efd, .events = POLLIN },
        };
        int pr = poll(pfds, 2, -1);
        if (pr < 0) { if (errno == EINTR) continue; break; }
        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            while (read(g_accept_efd, &tmp, sizeof(tmp)) > 0) {}
            if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) break;
        }
        if (!(pfds[0].revents & POLLIN)) continue;

        reap_finished_clients();
        int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) continue;
        int one = 1;
        setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (efd < 0) { close(cfd); continue; }

        pthread_mutex_lock(&g_srv_lock);
        struct pa_client *slot = NULL;
        if (g_running) {
            for (int i = 0; i < MAX_CLIENTS; i++) {
                if (!g_clients[i].in_use && !g_clients[i].joinable) { slot = &g_clients[i]; break; }
            }
        }
        if (slot) {
            memset(slot, 0, sizeof(*slot));
            slot->in_use = 1;
            slot->idx = g_next_client_id++;
            slot->fd = cfd;
            slot->efd = efd;
            if (pthread_create(&slot->th, NULL, client_thread, slot) != 0) {
                slot->in_use = 0;
                slot->fd = slot->efd = -1;
                slot = NULL;
            }
        }
        pthread_mutex_unlock(&g_srv_lock);
        if (!slot) { close(efd); close(cfd); }
    }
    return NULL;
}

static int init_cookie(const char *path) {
    int ufd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (ufd < 0) return -1;
    size_t got = 0;
    while (got < sizeof(g_cookie)) {
        ssize_t n = read(ufd, g_cookie + got, sizeof(g_cookie) - got);
        if (n <= 0) { if (errno == EINTR) continue; close(ufd); return -1; }
        got += (size_t)n;
    }
    close(ufd);
    memcpy(&g_server_cookie, g_cookie, 4);

    unlink(path);
    int cfd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (cfd < 0) return -1;
    fchmod(cfd, 0600);
    size_t put = 0;
    while (put < sizeof(g_cookie)) {
        ssize_t n = write(cfd, g_cookie + put, sizeof(g_cookie) - put);
        if (n <= 0) { if (errno == EINTR) continue; close(cfd); unlink(path); return -1; }
        put += (size_t)n;
    }
    close(cfd);
    return 0;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PulseServer_nativeStart(JNIEnv *env, jclass cls, jstring jCookiePath) {
    (void)cls;
    if (!jCookiePath) return 0;
    const char *path = (*env)->GetStringUTFChars(env, jCookiePath, NULL);
    if (!path) return 0;

    pthread_mutex_lock(&g_srv_lock);
    if (g_running) {
        int p = g_port;
        pthread_mutex_unlock(&g_srv_lock);
        (*env)->ReleaseStringUTFChars(env, jCookiePath, path);
        return p;
    }
    size_t plen = strlen(path);
    if (plen == 0 || plen >= sizeof(g_cookie_path) || init_cookie(path) != 0) {
        pthread_mutex_unlock(&g_srv_lock);
        (*env)->ReleaseStringUTFChars(env, jCookiePath, path);
        return 0;
    }
    memcpy(g_cookie_path, path, plen + 1);
    (*env)->ReleaseStringUTFChars(env, jCookiePath, path);

    int lfd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = 0;
    socklen_t slen = sizeof(sa);
    int one = 1;
    if (lfd < 0 || efd < 0 ||
        setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0 ||
        bind(lfd, (struct sockaddr *)&sa, sizeof(sa)) != 0 ||
        listen(lfd, 16) != 0 ||
        getsockname(lfd, (struct sockaddr *)&sa, &slen) != 0) {
        if (lfd >= 0) close(lfd);
        if (efd >= 0) close(efd);
        unlink(g_cookie_path);
        pthread_mutex_unlock(&g_srv_lock);
        return 0;
    }

    g_listen_fd = lfd;
    g_accept_efd = efd;
    g_port = (int)ntohs(sa.sin_port);
    __atomic_store_n(&g_sink_vol, PA_VOL_NORM, __ATOMIC_RELAXED);
    __atomic_store_n(&g_sink_muted, 0, __ATOMIC_RELAXED);
    __atomic_store_n(&g_sink_gain_q16, 65536, __ATOMIC_RELAXED);
    __atomic_store_n(&g_running, 1, __ATOMIC_RELEASE);
    if (pthread_create(&g_accept_th, NULL, accept_thread, NULL) != 0) {
        __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
        close(lfd); close(efd);
        g_listen_fd = g_accept_efd = -1; g_port = 0;
        unlink(g_cookie_path);
        pthread_mutex_unlock(&g_srv_lock);
        return 0;
    }
    int port = g_port;
    pthread_mutex_unlock(&g_srv_lock);
    LOGI("PulseAudio TCP bridge listening on 127.0.0.1:%d (proto v%u)", port, PA_PROTO_VER);
    return port;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PulseServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_srv_lock);
    if (!g_running) { pthread_mutex_unlock(&g_srv_lock); return; }
    __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
    wake_fd(g_accept_efd);
    pthread_t ath = g_accept_th;
    pthread_mutex_unlock(&g_srv_lock);

    pthread_join(ath, NULL);

    pthread_t to_join[MAX_CLIENTS];
    int nj = 0;
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (g_clients[i].in_use || g_clients[i].joinable) {
            g_clients[i].closing = 1;
            if (g_clients[i].fd >= 0) shutdown(g_clients[i].fd, SHUT_RDWR);
            wake_fd(g_clients[i].efd);
            to_join[nj++] = g_clients[i].th;
            g_clients[i].joinable = 0;
        }
    }
    int lfd = g_listen_fd, efd = g_accept_efd;
    g_listen_fd = g_accept_efd = -1;
    g_port = 0;
    pthread_mutex_unlock(&g_srv_lock);

    for (int i = 0; i < nj; i++) pthread_join(to_join[i], NULL);
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) g_clients[i].joinable = 0;
    if (g_cookie_path[0]) { unlink(g_cookie_path); g_cookie_path[0] = '\0'; }
    pthread_mutex_unlock(&g_srv_lock);
    if (lfd >= 0) close(lfd);
    if (efd >= 0) close(efd);
    LOGI("PulseAudio TCP bridge stopped");
}
