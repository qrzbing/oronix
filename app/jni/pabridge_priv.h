/*
 * Minimal pure-C PulseAudio native protocol (v21) TCP server -> Android AAudio (API 26+).
 * Internal shared definitions for pabridge modular compilation units.
 */
#ifndef ORONIX_PABRIDGE_PRIV_H
#define ORONIX_PABRIDGE_PRIV_H

#define _GNU_SOURCE
#ifdef PABRIDGE_HOST_TEST
#include <stdbool.h>
#include <stdint.h>
typedef struct AAudioStreamStruct AAudioStream;
typedef struct AAudioStreamBuilderStruct AAudioStreamBuilder;
typedef int32_t aaudio_format_t;
typedef int32_t aaudio_result_t;
typedef int32_t aaudio_direction_t;
typedef int32_t aaudio_sharing_mode_t;
typedef int32_t aaudio_performance_mode_t;
typedef int32_t aaudio_stream_state_t;
typedef int32_t aaudio_data_callback_result_t;
typedef aaudio_data_callback_result_t (*AAudioStream_dataCallback)(
    AAudioStream *stream, void *userData, void *audioData, int32_t numFrames);
typedef void (*AAudioStream_errorCallback)(
    AAudioStream *stream, void *userData, aaudio_result_t error);

#define AAUDIO_UNSPECIFIED 0
enum {
    AAUDIO_OK = 0,
    AAUDIO_ERROR_INTERNAL = -896,
};
enum {
    AAUDIO_DIRECTION_OUTPUT = 0,
};
enum {
    AAUDIO_SHARING_MODE_EXCLUSIVE = 0,
    AAUDIO_SHARING_MODE_SHARED = 1,
};
enum {
    AAUDIO_FORMAT_PCM_I16 = 1,
    AAUDIO_FORMAT_PCM_FLOAT = 2,
};
enum {
    AAUDIO_PERFORMANCE_MODE_NONE = 10,
    AAUDIO_PERFORMANCE_MODE_POWER_SAVING = 11,
    AAUDIO_PERFORMANCE_MODE_LOW_LATENCY = 12,
};
enum {
    AAUDIO_CALLBACK_RESULT_CONTINUE = 0,
    AAUDIO_CALLBACK_RESULT_STOP = 1,
};
enum {
    AAUDIO_STREAM_STATE_UNINITIALIZED = 0,
    AAUDIO_STREAM_STATE_UNKNOWN = 1,
    AAUDIO_STREAM_STATE_OPEN = 2,
    AAUDIO_STREAM_STATE_STARTING = 3,
    AAUDIO_STREAM_STATE_STARTED = 4,
    AAUDIO_STREAM_STATE_PAUSING = 5,
    AAUDIO_STREAM_STATE_PAUSED = 6,
    AAUDIO_STREAM_STATE_FLUSHING = 7,
    AAUDIO_STREAM_STATE_FLUSHED = 8,
    AAUDIO_STREAM_STATE_STOPPING = 9,
    AAUDIO_STREAM_STATE_STOPPED = 10,
};

aaudio_result_t AAudio_createStreamBuilder(AAudioStreamBuilder **builder);
void AAudioStreamBuilder_setDirection(AAudioStreamBuilder *builder, aaudio_direction_t dir);
void AAudioStreamBuilder_setDeviceId(AAudioStreamBuilder *builder, int32_t deviceId);
void AAudioStreamBuilder_setSharingMode(AAudioStreamBuilder *builder, aaudio_sharing_mode_t mode);
void AAudioStreamBuilder_setPerformanceMode(AAudioStreamBuilder *builder, aaudio_performance_mode_t mode);
void AAudioStreamBuilder_setSampleRate(AAudioStreamBuilder *builder, int32_t sampleRate);
void AAudioStreamBuilder_setChannelCount(AAudioStreamBuilder *builder, int32_t channelCount);
void AAudioStreamBuilder_setFormat(AAudioStreamBuilder *builder, aaudio_format_t format);
void AAudioStreamBuilder_setDataCallback(AAudioStreamBuilder *builder, AAudioStream_dataCallback cb, void *ud);
void AAudioStreamBuilder_setErrorCallback(AAudioStreamBuilder *builder, AAudioStream_errorCallback cb, void *ud);
aaudio_result_t AAudioStreamBuilder_openStream(AAudioStreamBuilder *builder, AAudioStream **stream);
aaudio_result_t AAudioStreamBuilder_delete(AAudioStreamBuilder *builder);
aaudio_result_t AAudioStream_close(AAudioStream *stream);
aaudio_result_t AAudioStream_requestStart(AAudioStream *stream);
aaudio_result_t AAudioStream_requestPause(AAudioStream *stream);
aaudio_result_t AAudioStream_requestFlush(AAudioStream *stream);
aaudio_result_t AAudioStream_waitForStateChange(AAudioStream *stream, aaudio_stream_state_t inputState,
                                                aaudio_stream_state_t *nextState, int64_t timeoutNanoseconds);
aaudio_stream_state_t AAudioStream_getState(AAudioStream *stream);
int32_t AAudioStream_getDeviceId(AAudioStream *stream);
int32_t AAudioStream_getSampleRate(AAudioStream *stream);
int32_t AAudioStream_getFramesPerBurst(AAudioStream *stream);
int32_t AAudioStream_getBufferCapacityInFrames(AAudioStream *stream);
aaudio_performance_mode_t AAudioStream_getPerformanceMode(AAudioStream *stream);
aaudio_result_t AAudioStream_setBufferSizeInFrames(AAudioStream *stream, int32_t numFrames);
int32_t AAudioStream_getBufferSizeInFrames(AAudioStream *stream);
int64_t AAudioStream_getFramesWritten(AAudioStream *stream);
int64_t AAudioStream_getFramesRead(AAudioStream *stream);
int32_t AAudioStream_getXRunCount(AAudioStream *stream);
const char *AAudio_convertResultToText(aaudio_result_t returnCode);
int aaudio_test_is_mmap(AAudioStream *hw);
#else
#include <aaudio/AAudio.h>
#endif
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

#define PA_ROUTE_FLAG_MIXED_ACTUAL   0x01U
#define PA_ROUTE_FLAG_REOPEN_PENDING 0x02U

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
    uint32_t req_max, req_tl, req_pre, req_min;
    int adjust_latency;
    int early_requests;
    uint32_t tlength_frames, prebuf_frames, drain_tail_frames;

    AAudioStream *hw;
    int hw_started;
    int need_reopen;
    uint32_t hw_rate;
    uint32_t hw_burst_frames;
    uint32_t hw_buf_frames;
    int32_t hw_perf_mode;
    int hw_mmap;
    uint32_t hw_route_gen;
    int32_t hw_req_device_id;
    int32_t hw_actual_device_id;
    uint8_t hw_fell_back;
    uint8_t hw_verified_post_start;
    uint32_t consec_err_reopens;
    uint64_t hw_opened_at_ms;
    uint64_t hw_started_at_ms;
    uint64_t next_reopen_ms;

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
extern uint32_t g_sink_vol;
extern int g_sink_muted;
extern int32_t g_sink_gain_q16;
extern int g_global_streams;
extern uint32_t g_server_cookie;

void wake_fd(int efd);
uint64_t now_ms(void);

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
void tw_pcm_format_info(struct pa_wr *w, const struct pa_spec *ss);

int client_send(struct pa_client *c, struct pa_wr *w);
int send_ack(struct pa_client *c, uint32_t tag);
int send_err(struct pa_client *c, uint32_t tag, uint32_t code);

/* pa_audio.c */
int pa_audio_set_output_device_id(int32_t id);
int32_t pa_audio_get_output_device_id(void);
uint32_t pa_audio_get_route_gen(void);
uint64_t pa_audio_get_route_snapshot(void);
void stream_close_hw(struct pa_stream *s);
int stream_open_hw_ex(struct pa_stream *s, int allow_explicit);
int stream_open_hw(struct pa_stream *s);
void stream_ensure_started(struct pa_stream *s);
void stream_refresh_actual_device(struct pa_stream *s, int mark_verified);
void stream_mark_reopen_pending(struct pa_stream *s);
void stream_destroy(struct pa_stream *s);
void stream_compute_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_tl,
                         uint32_t req_pre, uint32_t req_min, uint64_t cap_frames);
void push_frames(struct pa_stream *s, const uint8_t *src, size_t nframes);

/* pa_cmd.c */
int handle_cmd(struct pa_client *c);
int handle_pcm(struct pa_client *c);
int service_streams(struct pa_client *c);

#pragma GCC visibility pop

#endif
