/*
 * Minimal pure-C PulseAudio native protocol (v21) TCP server -> Android AAudio (API 26+).
 * Internal shared definitions for pabridge modular compilation units.
 */
#ifndef ORONIX_PABRIDGE_PRIV_H
#define ORONIX_PABRIDGE_PRIV_H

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
#include <sched.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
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
#define PA_MAX_PLAYBACK_CH 8
#define PA_FLAG_SHMMASK    0xFF000000U
#define PA_FLAG_SEEKMASK   0x000000FFU
#define MAX_FRAME_LEN      (4U * 1024U * 1024U)
#define MAX_OUT_BUF        (256U * 1024U)
#define MAX_CLIENTS        16
#define MAX_CLIENT_STREAMS 12
#define MAX_GLOBAL_STREAMS 12
#define MAX_GLOBAL_RECORD_STREAMS 4
#define MAX_RING_BYTES     (2U * 1024U * 1024U)
#define AUTH_TIMEOUT_MS    5000
#define SINK_NAME          "oronix-sink"
#define SOURCE_NAME        "oronix-source"
#define DEFAULT_RATE       48000U
#define HOST_GAIN_RAMP_FRAMES 128U

#define PA_SUB_MASK_SOURCE 0x0002U
#define PA_SUB_MASK_SERVER 0x0080U
#define PA_SUB_EVT_SOURCE  0x0001U
#define PA_SUB_EVT_SERVER  0x0007U
#define PA_SUB_EVT_NEW     0x0000U
#define PA_SUB_EVT_CHANGE  0x0010U
#define PA_SUB_EVT_REMOVE  0x0020U

/* PulseAudio pa_source_flags_t (note: DYNAMIC_LATENCY is 0x0040, unlike sink's 0x0080). */
#define PA_SOURCE_LATENCY         0x0002U
#define PA_SOURCE_HARDWARE        0x0004U
#define PA_SOURCE_DECIBEL_VOLUME  0x0020U
#define PA_SOURCE_DYNAMIC_LATENCY 0x0040U

/* Packed atomic global state helpers:
 * - g_sink_state / g_source_state: (muted << 32) | vol
 * - g_mic_state: (toggle_epoch << 33) | (vol_gen << 1) | enabled
 * - g_mic_preset_state: (preset_gen << 8) | preset
 */
#define PA_VOL_STATE_PACK(vol, muted) \
    (((uint64_t)((muted) ? 1U : 0U) << 32) | (uint64_t)(uint32_t)(vol))
#define PA_VOL_STATE_VOL(st)   ((uint32_t)((st) & 0xFFFFFFFFULL))
#define PA_VOL_STATE_MUTED(st) ((int)(((st) >> 32) & 1ULL))

#define PA_MIC_STATE_ENABLED(st) ((int)((st) & 1ULL))
#define PA_MIC_STATE_VGEN(st)    ((uint32_t)(((st) >> 1) & 0xFFFFFFFFULL))
#define PA_MIC_STATE_EPOCH(st)   ((uint32_t)(((st) >> 33) & 0x7FFFFFFFULL))

#define PA_PRESET_STATE_PRESET(st) ((int)((st) & 0xFFULL))
#define PA_PRESET_STATE_GEN(st)    ((uint64_t)((st) >> 8))

enum {
    PA_MIC_PRESET_VOICE_COMM = 0,
    PA_MIC_PRESET_GENERIC = 1,
    PA_MIC_PRESET_UNPROCESSED = 2,
};

enum {
    CMD_ERROR = 0,
    CMD_REPLY = 2,
    CMD_CREATE_PLAYBACK_STREAM = 3,
    CMD_DELETE_PLAYBACK_STREAM = 4,
    CMD_CREATE_RECORD_STREAM = 5,
    CMD_DELETE_RECORD_STREAM = 6,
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
    CMD_GET_SOURCE_OUTPUT_INFO = 31,
    CMD_GET_SOURCE_OUTPUT_INFO_LIST = 32,
    CMD_GET_SAMPLE_INFO_LIST = 34,
    CMD_SUBSCRIBE = 35,
    CMD_SET_SINK_VOLUME = 36,
    CMD_SET_SINK_INPUT_VOLUME = 37,
    CMD_SET_SOURCE_VOLUME = 38,
    CMD_SET_SINK_MUTE = 39,
    CMD_SET_SOURCE_MUTE = 40,
    CMD_CORK_PLAYBACK_STREAM = 41,
    CMD_FLUSH_PLAYBACK_STREAM = 42,
    CMD_TRIGGER_PLAYBACK_STREAM = 43,
    CMD_SET_DEFAULT_SINK = 44,
    CMD_SET_DEFAULT_SOURCE = 45,
    CMD_SET_PLAYBACK_STREAM_NAME = 46,
    CMD_SET_RECORD_STREAM_NAME = 47,
    CMD_GET_RECORD_LATENCY = 57,
    CMD_CORK_RECORD_STREAM = 58,
    CMD_FLUSH_RECORD_STREAM = 59,
    CMD_PREBUF_PLAYBACK_STREAM = 60,
    CMD_REQUEST = 61,
    CMD_OVERFLOW = 62,
    CMD_UNDERFLOW = 63,
    CMD_PLAYBACK_STREAM_KILLED = 64,
    CMD_RECORD_STREAM_KILLED = 65,
    CMD_SUBSCRIBE_EVENT = 66,
    CMD_MOVE_SOURCE_OUTPUT = 68,
    CMD_SET_SINK_INPUT_MUTE = 69,
    CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR = 72,
    CMD_SET_RECORD_STREAM_BUFFER_ATTR = 73,
    CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE = 74,
    CMD_UPDATE_RECORD_STREAM_SAMPLE_RATE = 75,
    CMD_UPDATE_RECORD_STREAM_PROPLIST = 80,
    CMD_UPDATE_PLAYBACK_STREAM_PROPLIST = 81,
    CMD_UPDATE_CLIENT_PROPLIST = 82,
    CMD_REMOVE_RECORD_STREAM_PROPLIST = 83,
    CMD_REMOVE_PLAYBACK_STREAM_PROPLIST = 84,
    CMD_REMOVE_CLIENT_PROPLIST = 85,
    CMD_STARTED = 86,
    CMD_GET_CARD_INFO_LIST = 89,
    CMD_SET_SINK_PORT = 96,
    CMD_SET_SOURCE_PORT = 97,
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
struct pa_rec_slot;

struct pa_stream {
    int in_use;
    int is_record;
    int peak_detect;
    int active_counted;
    uint32_t channel;
    uint32_t si_idx; /* sink-input index (playback) or source-output index (record) */
    struct pa_client *client;
    struct pa_spec spec;
    struct pa_cmap cmap;
    struct pa_cvol cvol;
    int muted;
    int32_t gain_q16;
    aaudio_format_t out_fmt;
    /* Note: for record streams, frame_in holds the client-facing wire frame size,
     * while hw_frame_bytes holds the AAudio input hardware frame size. */
    uint32_t in_bps, out_bps, frame_in, frame_out;
    uint32_t maxlength, tlength, prebuf, minreq, fragsize;
    uint32_t req_max, req_tl, req_pre, req_min, req_frag;
    int adjust_latency;
    int early_requests;
    uint32_t tlength_frames, prebuf_frames, drain_tail_frames;

    AAudioStream *hw;
    int hw_started;
    int need_reopen;
    uint32_t hw_rate;
    uint32_t hw_ch;
    aaudio_format_t hw_fmt;
    uint32_t hw_frame_bytes;
    uint32_t hw_burst_frames;
    uint32_t hw_buf_frames;
    int32_t hw_perf_mode;
    int hw_mmap;
    uint32_t opened_mic_epoch;
    uint32_t rec_hw_gen;
    uint32_t rec_fail_gen;
    struct pa_rec_slot *rec_slot;
    uint32_t consec_err_reopens;
    uint64_t hw_opened_at_ms;
    uint64_t next_reopen_ms;

    /* Lock-free SPSC ring & atomic control state shared between client_thread and AAudio cb. */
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
    uint64_t rec_sent_bytes;
    uint64_t rec_read_bytes;  /* monotonic sent + flushed/discarded client bytes */
    uint64_t rec_write_hwm;   /* monotonic high-water mark for GET_RECORD_LATENCY wi */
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

    /* Consumer-only resampler (4-point Catmull-Rom), incremental peak detector,
     * anti-aliasing downsampling biquad LPF, and anti-click ramp state. */
    uint64_t rs_step; /* 32.32 fixed-point (spec.rate/hw_rate playback; hw_rate/spec.rate record) */
    uint64_t rs_frac;
    int rs_primed;
    float rs_hist[4][PA_MAX_PLAYBACK_CH];
    float peak_acc[PA_MAX_PLAYBACK_CH];
    uint64_t peak_rem_hw;
    int lpf_enabled;
    int lpf_primed;
    float lpf_b0, lpf_b1, lpf_b2, lpf_a1, lpf_a2;
    float lpf_z1[PA_MAX_PLAYBACK_CH];
    float lpf_z2[PA_MAX_PLAYBACK_CH];
    float last_out[PA_MAX_PLAYBACK_CH];
    int need_fade_in;
    int32_t host_gain_cur_q16;
    int32_t host_gain_start_q16;
    int32_t host_gain_target_q16;
    uint32_t host_gain_ramp_pos;
    int host_gain_inited;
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
    uint32_t sub_mask;
    uint64_t seen_mic_state;
    uint8_t hdr[PA_DESC_BYTES];
    uint32_t hdr_got;
    uint32_t in_len, in_chan, in_flags, in_got, in_cap;
    int64_t in_off;
    uint8_t *in_buf;
    uint8_t *out_buf;
    size_t out_len, out_cap, out_off;
    uint8_t *rec_tx_buf;
    size_t rec_tx_cap;
    struct pa_stream streams[MAX_CLIENT_STREAMS];
};

/* Per-stream subscription slot owned by the shared single-AAudio capture hub.
 * Slot memory/ring is allocated, consumed, and freed strictly by its owning client_thread
 * while slot->subscribed == 0 and hub->cb_active == 0 (Dekker SEQ_CST barrier). */
struct pa_rec_slot {
    int claimed;
    int subscribed;           /* _Atomic SEQ_CST: 1 = RT callback may write ring & wake efd */
    int efd;
    uint8_t *ring;
    uint64_t ring_cap_frames; /* power of 2 */
    uint64_t wpos_frames;     /* _Atomic producer monotonic frames */
    uint64_t rpos_frames;     /* _Atomic consumer monotonic frames */
    uint32_t wake_hw_frames;  /* _Atomic minimum buffered HW frames before waking efd */
    uint64_t overflow_drops;  /* _Atomic diagnostic drop count */
    uint64_t last_ovf_log_ms;
};

struct pa_rd { const uint8_t *p; size_t len, pos; int ok; };
struct pa_wr { uint8_t b[4096]; size_t n; int ok; };

static inline uint32_t rd_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}
static inline void wr_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);  p[3] = (uint8_t)v;
}
static inline uint64_t next_pow2(uint64_t v) {
    if (v <= 1) return 1;
    v--;
    v |= v >> 1; v |= v >> 2; v |= v >> 4; v |= v >> 8; v |= v >> 16; v |= v >> 32;
    return v + 1;
}
static inline uint32_t align_dn(uint32_t v, uint32_t a) { return a ? (v / a) * a : v; }
static inline uint32_t align_up(uint32_t v, uint32_t a) {
    if (!a) return v;
    uint64_t r = (((uint64_t)v + (uint64_t)a - 1ULL) / (uint64_t)a) * (uint64_t)a;
    if (r > UINT32_MAX) return align_dn(UINT32_MAX, a);
    return (uint32_t)r;
}

#pragma GCC visibility push(hidden)

/* pabridge.c globals & helpers */
extern uint8_t g_cookie[PA_COOKIE_LEN];
extern uint64_t g_sink_state;
extern int32_t g_sink_gain_q16;
extern uint64_t g_source_state;
extern int32_t g_host_gain_q16;
extern uint64_t g_mic_state;
extern uint64_t g_mic_preset_state;
extern int g_global_streams;
extern int g_global_record_streams;
extern int g_active_record_streams;
extern uint32_t g_server_cookie;

void wake_fd(int efd);
void wake_all_clients(void);
uint64_t now_ms(void);
void pa_active_streams_delta(int delta);
void pa_active_record_streams_delta(int delta);

/* Atomic state mutators (pa_proto.c) */
int pa_mic_state_set_enabled(int want);
void pa_mic_state_bump_vgen(void);
int pa_mic_preset_set(int preset);
void pa_source_set_vol(uint32_t vol);
void pa_source_set_mute(int muted);
void pa_sink_set_vol(uint32_t vol);
void pa_sink_set_mute(int muted);

/* pa_proto.c */
int32_t vol_to_q16(uint32_t vol, int muted);
uint32_t cvol_avg(const struct pa_cvol *cv);
uint32_t fmt_info(uint8_t fmt, aaudio_format_t *out_fmt, uint32_t *out_bps);
const char *fmt_name(uint8_t fmt);
int parse_fmt_name(const char *s, size_t n, uint8_t *out);

int tr_tag(struct pa_rd *r, uint8_t t);
uint8_t tr_u8(struct pa_rd *r);
uint32_t tr_u32(struct pa_rd *r);
int tr_bool(struct pa_rd *r);
const char *tr_str(struct pa_rd *r);
const uint8_t *tr_arb(struct pa_rd *r, uint32_t *out_len);
void tr_spec(struct pa_rd *r, struct pa_spec *ss);
void tr_cmap(struct pa_rd *r, struct pa_cmap *cm);
void tr_cvol(struct pa_rd *r, struct pa_cvol *cv);
void tr_tv(struct pa_rd *r, uint32_t *sec, uint32_t *usec);
void tr_skip_proplist(struct pa_rd *r);

void tw_init(struct pa_wr *w, uint32_t cmd, uint32_t tag);
void tw_u8(struct pa_wr *w, uint8_t v);
void tw_u32(struct pa_wr *w, uint32_t v);
void tw_u64(struct pa_wr *w, uint8_t tag, uint64_t v);
void tw_bool(struct pa_wr *w, int v);
void tw_str(struct pa_wr *w, const char *s);
void tw_spec(struct pa_wr *w, uint8_t fmt, uint8_t ch, uint32_t rate);
void tw_cmap(struct pa_wr *w, const struct pa_cmap *cm);
void tw_cvol(struct pa_wr *w, const struct pa_cvol *cv);
void tw_vol(struct pa_wr *w, uint32_t v);
void tw_tv(struct pa_wr *w, uint32_t sec, uint32_t usec);
void tw_empty_proplist(struct pa_wr *w);
void tw_source_proplist(struct pa_wr *w);
void tw_pcm_format_info(struct pa_wr *w, const struct pa_spec *ss);

size_t client_out_free(const struct pa_client *c);
int client_send(struct pa_client *c, struct pa_wr *w);
int client_send_raw(struct pa_client *c, uint32_t chan, const uint8_t *data, size_t len);
int send_ack(struct pa_client *c, uint32_t tag);
int send_err(struct pa_client *c, uint32_t tag, uint32_t code);

/* pa_aaudio.c */
void stream_close_hw(struct pa_stream *s);
int stream_open_hw(struct pa_stream *s);
void stream_ensure_started(struct pa_stream *s);
void stream_set_active(struct pa_stream *s, int active);
void stream_destroy(struct pa_stream *s);

void rec_hub_reset(void);
int rec_hub_subscribe(struct pa_stream *s);
void rec_hub_unsubscribe(struct pa_stream *s);
int rec_hub_service_stream(struct pa_stream *s, uint64_t now);
uint64_t rec_hub_next_reopen_ms(void);
int rec_hub_hw_running(void);
uint64_t rec_hub_hw_latency_us(void);
void rec_hub_get_nominal_hw(uint32_t *out_rate, uint32_t *out_burst);
void rec_hub_update_slot_wake(struct pa_stream *s);
void rec_hub_flush_stream(struct pa_stream *s);
void rec_hub_read_pos(const struct pa_stream *s, uint64_t *out_wpos, uint64_t *out_rpos);
void rec_hub_advance_rpos(struct pa_stream *s, uint64_t new_rpos);
#ifdef PABRIDGE_HOST_TEST
AAudioStream *rec_hub_get_hw_for_test(void);
#endif

/* pa_dsp.c */
void sync_host_gain_silent(struct pa_stream *s);
aaudio_data_callback_result_t aaudio_data_cb(AAudioStream *hw, void *ud,
                                             void *audio, int32_t num_frames);
void stream_compute_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_tl,
                         uint32_t req_pre, uint32_t req_min, uint64_t cap_frames);
void stream_compute_record_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_frag,
                                uint64_t cap_frames);
void stream_reset_record_dsp(struct pa_stream *s);
void push_frames(struct pa_stream *s, const uint8_t *src, size_t nframes);
size_t pull_record_frames(struct pa_stream *s, uint8_t *dst, size_t max_out_frames);

/* pa_cmd.c */
int handle_cmd(struct pa_client *c);
int handle_pcm(struct pa_client *c);
int service_streams(struct pa_client *c);

#pragma GCC visibility pop

#endif
