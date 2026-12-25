/*
 * Host unit test for pabridge tiered low-latency buffer sizing, overflow safety,
 * Bluetooth A2DP reconnect ratchet regression, early_requests, resampling pad,
 * and AAudio callback / latency reporting accounting.
 */
#include "pabridge_priv.h"
#include <assert.h>

/* --- pabridge.c globals & helpers required by pa_audio.c / pa_cmd.c --- */
uint8_t g_cookie[PA_COOKIE_LEN];
uint64_t g_sink_state = PA_VOL_STATE_PACK(PA_VOL_NORM, 0);
int32_t g_sink_gain_q16 = 65536;
uint64_t g_source_state = PA_VOL_STATE_PACK(PA_VOL_NORM, 0);
int32_t g_host_gain_q16 = 65536;
uint64_t g_mic_state = 0;
uint64_t g_mic_preset_state = PA_MIC_PRESET_VOICE_COMM;
int g_global_streams = 0;
int g_global_record_streams = 0;
int g_active_record_streams = 0;
uint32_t g_server_cookie = 0x12345678U;

static int g_active_streams_cnt = 0;
static int g_active_notified = 0;
static int g_active_cb_count = 0;
static int g_active_cb_log[32];
static int g_active_rec_notified = 0;
static int g_active_rec_cb_count = 0;
static int g_active_rec_cb_log[32];

static void reset_active_cb_log(void) {
    g_active_streams_cnt = 0;
    g_active_notified = 0;
    g_active_cb_count = 0;
    g_active_rec_notified = 0;
    g_active_rec_cb_count = 0;
}

void pa_active_streams_delta(int delta) {
    g_active_streams_cnt += delta;
    if (g_active_streams_cnt < 0) g_active_streams_cnt = 0;
    int want = g_active_streams_cnt > 0 ? 1 : 0;
    if (want != g_active_notified) {
        g_active_notified = want;
        if (g_active_cb_count < 32) g_active_cb_log[g_active_cb_count++] = want;
    }
}

void pa_active_record_streams_delta(int delta) {
    g_active_record_streams += delta;
    if (g_active_record_streams < 0) g_active_record_streams = 0;
    int want = g_active_record_streams > 0 ? 1 : 0;
    if (want != g_active_rec_notified) {
        g_active_rec_notified = want;
        if (g_active_rec_cb_count < 32) g_active_rec_cb_log[g_active_rec_cb_count++] = want;
    }
}

static int g_wake_count = 0;
void wake_fd(int efd) { (void)efd; g_wake_count++; }
void wake_all_clients(void) { g_wake_count++; }
static uint64_t g_mock_now_ms = 10000ULL;
uint64_t now_ms(void) { return g_mock_now_ms; }

/* --- Mock AAudio backend --- */
struct AAudioStreamBuilderStruct {
    aaudio_direction_t req_dir;
    aaudio_performance_mode_t req_perf;
    aaudio_input_preset_t req_preset;
    int32_t req_rate;
    int32_t req_ch;
    aaudio_format_t req_fmt;
    AAudioStream_dataCallback data_cb;
    void *data_ud;
    AAudioStream_errorCallback err_cb;
    void *err_ud;
};

struct AAudioStreamStruct {
    aaudio_direction_t dir;
    aaudio_input_preset_t preset;
    int32_t req_rate;
    aaudio_performance_mode_t req_perf;
    int32_t rate;
    int32_t ch;
    aaudio_format_t fmt;
    int32_t burst;
    int32_t cap;
    int32_t buf_frames;
    int32_t last_set_buf;
    aaudio_performance_mode_t perf;
    int mmap;
    aaudio_stream_state_t state;
    int stop_count;
    int pause_count;
    int64_t frames_written;
    int64_t frames_read;
    int32_t xruns;
    AAudioStream_dataCallback data_cb;
    void *data_ud;
    AAudioStream_errorCallback err_cb;
    void *err_ud;
};

struct mock_open_rec {
    aaudio_performance_mode_t req_perf;
    int32_t req_rate;
    int32_t req_ch;
    aaudio_format_t req_fmt;
    aaudio_input_preset_t req_preset;
    int succeeded;
};

static struct {
    int32_t rate;
    int32_t burst;
    int32_t cap;
    int32_t default_buf;
    aaudio_performance_mode_t granted_perf;
    int mmap;
    int fail_low_latency;
    int fail_none_native_rate;
    int honor_req_perf;
    int fail_all_opens;
    int fail_input_preset;
    int fail_input_stereo_or_float;
    int force_input_ch;
    aaudio_format_t force_input_fmt;
    int fire_err_cb_on_close;
    int close_count;
    int open_log_count;
    struct mock_open_rec open_log[32];
    struct AAudioStreamStruct *last_opened;
} g_mock_hw;

static void mock_hw_set(int32_t rate, int32_t burst, int32_t cap, int32_t default_buf,
                        aaudio_performance_mode_t perf, int mmap) {
    g_mock_hw.rate = rate;
    g_mock_hw.burst = burst;
    g_mock_hw.cap = cap;
    g_mock_hw.default_buf = default_buf;
    g_mock_hw.granted_perf = perf;
    g_mock_hw.mmap = mmap;
    g_mock_hw.fail_low_latency = 0;
    g_mock_hw.fail_none_native_rate = 0;
    g_mock_hw.honor_req_perf = 0;
    g_mock_hw.fail_all_opens = 0;
    g_mock_hw.fail_input_preset = 0;
    g_mock_hw.fail_input_stereo_or_float = 0;
    g_mock_hw.force_input_ch = 0;
    g_mock_hw.force_input_fmt = 0;
    g_mock_hw.fire_err_cb_on_close = 0;
    g_mock_hw.close_count = 0;
    g_mock_hw.open_log_count = 0;
}

aaudio_result_t AAudio_createStreamBuilder(AAudioStreamBuilder **builder) {
    *builder = calloc(1, sizeof(AAudioStreamBuilder));
    return *builder ? AAUDIO_OK : AAUDIO_ERROR_INTERNAL;
}
void AAudioStreamBuilder_setDirection(AAudioStreamBuilder *b, aaudio_direction_t d) { b->req_dir = d; }
void AAudioStreamBuilder_setDeviceId(AAudioStreamBuilder *b, int32_t deviceId) { (void)b; (void)deviceId; }
void AAudioStreamBuilder_setSharingMode(AAudioStreamBuilder *b, aaudio_sharing_mode_t m) { (void)b; (void)m; }
void AAudioStreamBuilder_setPerformanceMode(AAudioStreamBuilder *b, aaudio_performance_mode_t m) { b->req_perf = m; }
void AAudioStreamBuilder_setInputPreset(AAudioStreamBuilder *b, aaudio_input_preset_t p) { b->req_preset = p; }
void AAudioStreamBuilder_setSampleRate(AAudioStreamBuilder *b, int32_t r) { b->req_rate = r; }
void AAudioStreamBuilder_setChannelCount(AAudioStreamBuilder *b, int32_t c) { b->req_ch = c; }
void AAudioStreamBuilder_setFormat(AAudioStreamBuilder *b, aaudio_format_t f) { b->req_fmt = f; }
void AAudioStreamBuilder_setDataCallback(AAudioStreamBuilder *b, AAudioStream_dataCallback cb, void *ud) {
    b->data_cb = cb; b->data_ud = ud;
}
void AAudioStreamBuilder_setErrorCallback(AAudioStreamBuilder *b, AAudioStream_errorCallback cb, void *ud) {
    b->err_cb = cb; b->err_ud = ud;
}
aaudio_result_t AAudioStreamBuilder_openStream(AAudioStreamBuilder *b, AAudioStream **stream) {
    int fail = 0;
    if (g_mock_hw.fail_all_opens) fail = 1;
    if (g_mock_hw.fail_low_latency && b->req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) fail = 1;
    if (g_mock_hw.fail_none_native_rate &&
        b->req_perf == AAUDIO_PERFORMANCE_MODE_NONE && b->req_rate == 0) {
        fail = 1;
    }
    if (b->req_dir == AAUDIO_DIRECTION_INPUT && g_mock_hw.fail_input_preset != 0 &&
        b->req_preset == g_mock_hw.fail_input_preset) {
        fail = 1;
    }
    if (b->req_dir == AAUDIO_DIRECTION_INPUT && g_mock_hw.fail_input_stereo_or_float &&
        (b->req_ch > 1 || b->req_fmt == AAUDIO_FORMAT_PCM_FLOAT)) {
        fail = 1;
    }

    if (g_mock_hw.open_log_count < 32) {
        struct mock_open_rec *rec = &g_mock_hw.open_log[g_mock_hw.open_log_count++];
        rec->req_perf = b->req_perf;
        rec->req_rate = b->req_rate;
        rec->req_ch = b->req_ch;
        rec->req_fmt = b->req_fmt;
        rec->req_preset = b->req_preset;
        rec->succeeded = fail ? 0 : 1;
    }
    if (fail) return AAUDIO_ERROR_INTERNAL;

    AAudioStream *hw = calloc(1, sizeof(*hw));
    if (!hw) return AAUDIO_ERROR_INTERNAL;
    hw->dir = b->req_dir;
    hw->preset = b->req_preset;
    hw->req_rate = b->req_rate;
    hw->req_perf = b->req_perf;
    hw->rate = g_mock_hw.rate;
    hw->ch = (b->req_dir == AAUDIO_DIRECTION_INPUT && g_mock_hw.force_input_ch > 0)
        ? g_mock_hw.force_input_ch : (b->req_ch > 0 ? b->req_ch : 1);
    hw->fmt = (b->req_dir == AAUDIO_DIRECTION_INPUT && g_mock_hw.force_input_fmt != 0)
        ? g_mock_hw.force_input_fmt : (b->req_fmt ? b->req_fmt : AAUDIO_FORMAT_PCM_I16);
    hw->burst = g_mock_hw.burst;
    hw->cap = g_mock_hw.cap;
    hw->buf_frames = g_mock_hw.default_buf;
    hw->last_set_buf = -1;
    if (g_mock_hw.honor_req_perf && b->req_perf == AAUDIO_PERFORMANCE_MODE_NONE) {
        hw->perf = AAUDIO_PERFORMANCE_MODE_NONE;
        hw->mmap = 0;
    } else {
        hw->perf = g_mock_hw.granted_perf;
        hw->mmap = g_mock_hw.mmap;
    }
    hw->state = AAUDIO_STREAM_STATE_OPEN;
    hw->data_cb = b->data_cb;
    hw->data_ud = b->data_ud;
    hw->err_cb = b->err_cb;
    hw->err_ud = b->err_ud;
    g_mock_hw.last_opened = hw;
    *stream = hw;
    return AAUDIO_OK;
}
aaudio_result_t AAudioStreamBuilder_delete(AAudioStreamBuilder *b) { free(b); return AAUDIO_OK; }
aaudio_result_t AAudioStream_close(AAudioStream *hw) {
    if (g_mock_hw.fire_err_cb_on_close && hw && hw->err_cb) {
        g_mock_hw.fire_err_cb_on_close = 0;
        hw->err_cb(hw, hw->err_ud, AAUDIO_ERROR_INTERNAL);
    }
    g_mock_hw.close_count++;
    if (g_mock_hw.last_opened == hw) g_mock_hw.last_opened = NULL;
    free(hw);
    return AAUDIO_OK;
}
aaudio_result_t AAudioStream_requestStart(AAudioStream *hw) {
    hw->state = AAUDIO_STREAM_STATE_STARTED;
    return AAUDIO_OK;
}
aaudio_result_t AAudioStream_requestPause(AAudioStream *hw) {
    hw->pause_count++;
    hw->state = AAUDIO_STREAM_STATE_PAUSED;
    return AAUDIO_OK;
}
aaudio_result_t AAudioStream_requestStop(AAudioStream *hw) {
    hw->stop_count++;
    hw->state = AAUDIO_STREAM_STATE_STOPPED;
    return AAUDIO_OK;
}
aaudio_result_t AAudioStream_requestFlush(AAudioStream *hw) { hw->state = AAUDIO_STREAM_STATE_FLUSHED; return AAUDIO_OK; }
aaudio_result_t AAudioStream_waitForStateChange(AAudioStream *hw, aaudio_stream_state_t in,
                                                aaudio_stream_state_t *next, int64_t timeout) {
    (void)in; (void)timeout;
    if (next) *next = hw->state;
    return AAUDIO_OK;
}
aaudio_stream_state_t AAudioStream_getState(AAudioStream *hw) { return hw->state; }
int32_t AAudioStream_getDeviceId(AAudioStream *hw) { (void)hw; return 0; }
int32_t AAudioStream_getSampleRate(AAudioStream *hw) { return hw->rate; }
int32_t AAudioStream_getChannelCount(AAudioStream *hw) { return hw->ch; }
aaudio_format_t AAudioStream_getFormat(AAudioStream *hw) { return hw->fmt; }
int32_t AAudioStream_getFramesPerBurst(AAudioStream *hw) { return hw->burst; }
int32_t AAudioStream_getBufferCapacityInFrames(AAudioStream *hw) { return hw->cap; }
aaudio_performance_mode_t AAudioStream_getPerformanceMode(AAudioStream *hw) { return hw->perf; }
aaudio_result_t AAudioStream_setBufferSizeInFrames(AAudioStream *hw, int32_t n) {
    if (hw->cap > 0 && n > hw->cap) n = hw->cap;
    hw->buf_frames = n;
    hw->last_set_buf = n;
    return n;
}
int32_t AAudioStream_getBufferSizeInFrames(AAudioStream *hw) { return hw->buf_frames; }
int64_t AAudioStream_getFramesWritten(AAudioStream *hw) { return hw->frames_written; }
int64_t AAudioStream_getFramesRead(AAudioStream *hw) { return hw->frames_read; }
int32_t AAudioStream_getXRunCount(AAudioStream *hw) { return hw->xruns; }
const char *AAudio_convertResultToText(aaudio_result_t r) { (void)r; return "MOCK"; }
int aaudio_test_is_mmap(AAudioStream *hw) { return hw ? hw->mmap : -1; }

/* --- Helpers --- */
static struct pa_stream make_stream(uint32_t rate, uint32_t hw_rate, uint32_t burst, uint32_t hw_buf,
                                    int32_t perf, int mmap, int adj, int early) {
    struct pa_stream s;
    memset(&s, 0, sizeof(s));
    s.spec.fmt = FMT_S16LE;
    s.spec.ch = 2;
    s.spec.rate = rate;
    s.out_fmt = AAUDIO_FORMAT_PCM_I16;
    s.in_bps = 2;
    s.out_bps = 2;
    s.frame_in = 4;
    s.frame_out = 4;
    s.hw_rate = hw_rate;
    s.hw_burst_frames = burst;
    s.hw_buf_frames = hw_buf;
    s.hw_perf_mode = perf;
    s.hw_mmap = mmap;
    s.adjust_latency = adj;
    s.early_requests = early;
    return s;
}

static double bytes_to_ms(uint32_t bytes, uint32_t rate, uint32_t frame_in) {
    return (double)bytes * 1000.0 / ((double)rate * (double)frame_in);
}

static uint32_t ms_bytes(uint32_t ms, uint32_t rate, uint32_t frame_in) {
    return (uint32_t)(((uint64_t)rate * frame_in * ms) / 1000ULL);
}

static void assert_attr_invariants(const struct pa_stream *s) {
    uint32_t f = s->frame_in;
    assert(s->tlength > 0 && (s->tlength % f) == 0);
    assert(s->minreq > 0 && (s->minreq % f) == 0);
    assert(s->maxlength >= s->tlength && (s->maxlength % f) == 0);
    assert((s->prebuf % f) == 0);
    assert(s->minreq <= s->tlength / 2);
    assert(s->prebuf <= s->tlength - s->minreq);
    assert(s->tlength_frames == s->tlength / f);
    assert(s->prebuf_frames == s->prebuf / f);
}

/* Dispatch a PA command encoded in a pa_wr directly into handle_cmd(). */
static int dispatch_cmd(struct pa_client *c, const struct pa_wr *w) {
    assert(w->ok);
    size_t plen = w->n - PA_DESC_BYTES;
    c->in_buf = (uint8_t *)(w->b + PA_DESC_BYTES);
    c->in_len = (uint32_t)plen;
    c->in_chan = PA_CHAN_CTRL;
    return handle_cmd(c);
}

/* Read one PA packet sent over client socketpair peer fd. */
static int read_reply(int peer_fd, uint8_t *buf, size_t cap, uint32_t *out_len) {
    uint8_t hdr[PA_DESC_BYTES];
    ssize_t n = recv(peer_fd, hdr, sizeof(hdr), MSG_DONTWAIT);
    if (n <= 0) return 0;
    assert(n == (ssize_t)sizeof(hdr));
    uint32_t len = rd_be32(hdr + 0);
    assert(len <= cap);
    if (len > 0) {
        ssize_t m = recv(peer_fd, buf, len, MSG_DONTWAIT);
        assert(m == (ssize_t)len);
    }
    *out_len = len;
    return 1;
}

static void build_create_stream_cmd_ex(struct pa_wr *w, uint32_t tag, uint32_t rate,
                                       uint32_t req_max, uint32_t req_tl, uint32_t req_pre, uint32_t req_min,
                                       int corked, int adjust_latency, int early_requests) {
    struct pa_cmap cm = { .ch = 2, .map = { 1, 2 } };
    struct pa_cvol cv = { .ch = 2, .val = { PA_VOL_NORM, PA_VOL_NORM } };
    tw_init(w, CMD_CREATE_PLAYBACK_STREAM, tag);
    tw_spec(w, FMT_S16LE, 2, rate);
    tw_cmap(w, &cm);
    tw_u32(w, 0); /* sink_idx */
    tw_str(w, SINK_NAME);
    tw_u32(w, req_max);
    tw_bool(w, corked);
    tw_u32(w, req_tl);
    tw_u32(w, req_pre);
    tw_u32(w, req_min);
    tw_u32(w, 0); /* syncid */
    tw_cvol(w, &cv);
    /* v12: no_remap, no_remix, fix_fmt, fix_rate, fix_ch, no_move, var_rate */
    for (int i = 0; i < 7; i++) tw_bool(w, 0);
    /* v13: muted, adjust_latency, proplist */
    tw_bool(w, 0);
    tw_bool(w, adjust_latency);
    tw_empty_proplist(w);
    /* v14: volume_set, early_requests */
    tw_bool(w, 1);
    tw_bool(w, early_requests);
    /* v15: 3 bools */
    tw_bool(w, 0); tw_bool(w, 0); tw_bool(w, 0);
    /* v17: relative_volume */
    tw_bool(w, 0);
    /* v18: passthrough */
    tw_bool(w, 0);
    /* v21: n_formats = 0 */
    tw_u8(w, 0);
}

static void build_create_stream_cmd(struct pa_wr *w, uint32_t tag, uint32_t rate,
                                    uint32_t req_max, uint32_t req_tl, uint32_t req_pre, uint32_t req_min,
                                    int adjust_latency, int early_requests) {
    build_create_stream_cmd_ex(w, tag, rate, req_max, req_tl, req_pre, req_min, 0,
                               adjust_latency, early_requests);
}

static void test_tier1a_mmap_game(void) {
    /* 1a-i: Flagship 2ms burst (96f @ 48kHz), hw_buf = 3*burst = 288f (6ms), req_tl = 15ms */
    struct pa_stream s = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(15, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    double tl_ms = bytes_to_ms(s.tlength, 48000, 4);
    double hw_ms = (double)s.hw_buf_frames * 1000.0 / 48000.0;
    double tot_ms = tl_ms + hw_ms;
    printf("[Tier 1a 2ms burst, req=15ms] tl=%.2fms mr=%.2fms pb=%.2fms hw=%.2fms total=%.2fms\n",
           tl_ms, bytes_to_ms(s.minreq, 48000, 4), bytes_to_ms(s.prebuf, 48000, 4), hw_ms, tot_ms);
    assert(s.tlength == ms_bytes(12, 48000, 4));
    assert(tot_ms >= 17.9 && tot_ms <= 18.1);
    assert(s.prebuf == s.tlength / 2);

    /* 1a-ii: Flagship 2ms burst, req_tl = 20ms -> exact 20ms total (14ms tl + 6ms hw) */
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(20, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    tl_ms = bytes_to_ms(s.tlength, 48000, 4);
    tot_ms = tl_ms + hw_ms;
    printf("[Tier 1a 2ms burst, req=20ms] tl=%.2fms mr=%.2fms pb=%.2fms hw=%.2fms total=%.2fms\n",
           tl_ms, bytes_to_ms(s.minreq, 48000, 4), bytes_to_ms(s.prebuf, 48000, 4), hw_ms, tot_ms);
    assert(s.tlength == ms_bytes(14, 48000, 4));
    assert(tot_ms >= 19.9 && tot_ms <= 20.1);

    /* 1a-iii: 4ms burst (192f @ 48kHz), hw_buf = 2*burst = 384f (8ms), req_tl = 15ms & 20ms -> 20ms total */
    s = make_stream(48000, 48000, 192, 384, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(15, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    tl_ms = bytes_to_ms(s.tlength, 48000, 4);
    hw_ms = (double)s.hw_buf_frames * 1000.0 / 48000.0;
    tot_ms = tl_ms + hw_ms;
    printf("[Tier 1a 4ms burst, req=15ms] tl=%.2fms mr=%.2fms pb=%.2fms hw=%.2fms total=%.2fms\n",
           tl_ms, bytes_to_ms(s.minreq, 48000, 4), bytes_to_ms(s.prebuf, 48000, 4), hw_ms, tot_ms);
    assert(s.tlength == ms_bytes(12, 48000, 4));
    assert(s.minreq == ms_bytes(4, 48000, 4));
    assert(tot_ms >= 19.9 && tot_ms <= 20.1);

    /* 1a-iv: 5ms burst (240f @ 48kHz), hw_buf = 2*burst = 480f (10ms), req_tl = 20ms -> 25ms total */
    s = make_stream(48000, 48000, 240, 480, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(20, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    tot_ms = bytes_to_ms(s.tlength, 48000, 4) + 10.0;
    printf("[Tier 1a 5ms burst, req=20ms] tl=%.2fms mr=%.2fms hw=10.00ms total=%.2fms\n",
           bytes_to_ms(s.tlength, 48000, 4), bytes_to_ms(s.minreq, 48000, 4), tot_ms);
    assert(tot_ms >= 18.0 && tot_ms <= 26.0);

    /* 1a-v: Unspecified req_tl with adjust_latency=1 MUST NOT force low latency on media streams */
    s = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    assert(s.tlength >= ms_bytes(60, 48000, 4));
}

static void test_tier1b_mmap_media(void) {
    /* Default media stream: req_tl = PA_INVALID_IDX, adjust_latency = 0 -> ~60-83ms, NOT shrunk to 15ms */
    struct pa_stream s = make_stream(48000, 48000, 192, 576, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 0, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    double tl_ms = bytes_to_ms(s.tlength, 48000, 4);
    double tot_ms = tl_ms + 12.0;
    printf("[Tier 1b media default] tl=%.2fms mr=%.2fms pb=%.2fms hw=12.00ms total=%.2fms\n",
           tl_ms, bytes_to_ms(s.minreq, 48000, 4), bytes_to_ms(s.prebuf, 48000, 4), tot_ms);
    assert(tl_ms >= 60.0 && tl_ms <= 84.0);
    assert(s.minreq == ms_bytes(20, 48000, 4));

    /* Explicit small req_tl = 24ms without adjust_latency -> honors 24ms with clamped mr */
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(24, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    assert(s.tlength == ms_bytes(24, 48000, 4));
    assert(s.minreq == ms_bytes(6, 48000, 4));

    /* Explicit tiny req_tl = 10ms -> clamped at 20ms floor */
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(10, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    assert(s.tlength == ms_bytes(20, 48000, 4));
}

static void test_tier2_fastmixer(void) {
    /* FastMixer (hw_mmap = 0 and API < 30 hw_mmap = -1) with adjust_latency = 1 -> ~24ms floor */
    for (int mmap_val = -1; mmap_val <= 0; mmap_val++) {
        struct pa_stream s = make_stream(48000, 48000, 192, 576, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, mmap_val, 1, 0);
        stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(20, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
        assert_attr_invariants(&s);
        if (mmap_val == 0) {
            printf("[Tier 2 FastMixer adj=1, req=20ms] tl=%.2fms mr=%.2fms hw=12.00ms total=%.2fms\n",
                   bytes_to_ms(s.tlength, 48000, 4), bytes_to_ms(s.minreq, 48000, 4),
                   bytes_to_ms(s.tlength, 48000, 4) + 12.0);
        }
        assert(s.tlength == ms_bytes(24, 48000, 4));
        assert(s.minreq == ms_bytes(4, 48000, 4));

        /* Explicit 40ms total with adjust_latency=1 subtracts 12ms hw_buf -> 28ms tl */
        stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(40, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
        assert_attr_invariants(&s);
        assert(s.tlength == ms_bytes(28, 48000, 4));
    }

    /* FastMixer with adjust_latency = 0 -> safe baseline >= 40ms and hw_buf + 2*mr, no subtraction */
    struct pa_stream s = make_stream(48000, 48000, 192, 576, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, 0, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(20, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    printf("[Tier 2 FastMixer adj=0, req=20ms] tl=%.2fms mr=%.2fms\n",
           bytes_to_ms(s.tlength, 48000, 4), bytes_to_ms(s.minreq, 48000, 4));
    assert(s.minreq == ms_bytes(20, 48000, 4));
    assert(s.tlength == ms_bytes(52, 48000, 4)); /* hw_buf(12) + 2*mr(40) = 52ms */
}

static void test_tier3_bluetooth_a2dp(void) {
    /* Bluetooth A2DP: NONE perf mode, 20ms burst (960f), 40ms hw_buf (1920f) */
    struct pa_stream s = make_stream(48000, 48000, 960, 1920, AAUDIO_PERFORMANCE_MODE_NONE, 0, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(15, 48000, 4), PA_INVALID_IDX, ms_bytes(4, 48000, 4), 32768);
    assert_attr_invariants(&s);
    printf("[Tier 3 BT A2DP 20ms burst, req=15ms adj=1] tl=%.2fms mr=%.2fms\n",
           bytes_to_ms(s.tlength, 48000, 4), bytes_to_ms(s.minreq, 48000, 4));
    assert(s.minreq == ms_bytes(20, 48000, 4));
    assert(s.tlength >= ms_bytes(60, 48000, 4)); /* >= 3*burst */
    assert(s.tlength == ms_bytes(80, 48000, 4)); /* hw_buf(40) + 2*mr(40) */

    /* NEVER subtract hw_buf_b in Tier 3 even with adjust_latency = 1 */
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(100, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s);
    assert(s.tlength == ms_bytes(100, 48000, 4));

    /* Smaller normal-mode burst (10ms = 480f, hw_buf = 20ms = 960f): >= 40ms floor */
    s = make_stream(48000, 48000, 480, 960, AAUDIO_PERFORMANCE_MODE_NONE, 0, 1, 0);
    stream_compute_attr(&s, PA_INVALID_IDX, ms_bytes(15, 48000, 4), PA_INVALID_IDX, ms_bytes(4, 48000, 4), 32768);
    assert_attr_invariants(&s);
    assert(s.minreq == ms_bytes(10, 48000, 4));
    assert(s.tlength == ms_bytes(40, 48000, 4));
}

static void test_overflow_safety(void) {
    assert(align_up(UINT32_MAX - 1U, 4U) == 0xFFFFFFFCU);
    assert(align_up(UINT32_MAX, 4U) == 0xFFFFFFFCU);
    assert(align_up(UINT32_MAX - 1U, 6U) == align_dn(UINT32_MAX, 6U));
    assert(align_up(UINT32_MAX - 1U, 4U) != 0U);

    uint64_t cap_frames = 32768ULL;
    uint32_t max_bytes = (uint32_t)(cap_frames * 4ULL);

    /* Tier 1a with UINT32_MAX - 1 for all attrs: must saturate to upper bounds, never wrap to 0 */
    struct pa_stream s = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s, UINT32_MAX - 1U, UINT32_MAX - 1U, UINT32_MAX - 1U, UINT32_MAX - 1U, cap_frames);
    assert_attr_invariants(&s);
    assert(s.maxlength == max_bytes);
    assert(s.tlength == max_bytes); /* min_tl > max_bytes/2 due to huge mr -> max_tl falls back to max_bytes */
    assert(s.minreq == max_bytes / 4U);
    assert(s.prebuf == s.tlength - s.minreq);

    /* Tier 1a with UINT32_MAX - 1 only on req_tl & req_max (default req_min) */
    stream_compute_attr(&s, UINT32_MAX - 1U, UINT32_MAX - 1U, PA_INVALID_IDX, PA_INVALID_IDX, cap_frames);
    assert_attr_invariants(&s);
    assert(s.maxlength == max_bytes);
    assert(s.tlength == max_bytes / 2U); /* NOT wrapped to 0 -> 12ms! */

    /* Tier 3 with UINT32_MAX - 1 */
    s = make_stream(48000, 48000, 960, 1920, AAUDIO_PERFORMANCE_MODE_NONE, 0, 0, 0);
    stream_compute_attr(&s, UINT32_MAX - 1U, UINT32_MAX - 1U, UINT32_MAX - 1U, PA_INVALID_IDX, cap_frames);
    assert_attr_invariants(&s);
    assert(s.maxlength == max_bytes);
    assert(s.tlength == max_bytes / 2U);
    assert(s.prebuf == s.tlength - s.minreq);
}

static void test_resampler_prebuf_and_early_requests(void) {
    /* Catmull-Rom 44.1kHz -> 48kHz rs_pad = 4 * f = 16 bytes */
    struct pa_stream s_rs = make_stream(44100, 48000, 192, 384, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    struct pa_stream s_eq = make_stream(44100, 44100, 177, 353, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    stream_compute_attr(&s_rs, PA_INVALID_IDX, ms_bytes(15, 44100, 4), 100U, PA_INVALID_IDX, 32768);
    stream_compute_attr(&s_eq, PA_INVALID_IDX, ms_bytes(15, 44100, 4), 100U, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s_rs);
    assert_attr_invariants(&s_eq);
    printf("[44.1->48kHz rs_pad] tl=%u (vs %u no-rs) pb=%u (vs %u no-rs)\n",
           s_rs.tlength, s_eq.tlength, s_rs.prebuf, s_eq.prebuf);
    /* burst_f = ceil(192*44100/48000) = 177 frames = 708 bytes; rs_pad = 16 bytes */
    assert(s_eq.prebuf == 708U);
    assert(s_rs.prebuf == 708U + 16U); /* min_pb = burst_b + rs_pad, NOT hw_buf_b + 8*f (1444) */
    assert(s_rs.tlength == 3U * 708U + 16U);
    assert(s_eq.tlength == 3U * 708U);

    /* prebuf == 0 immediate-start semantics preserved even when resampling */
    stream_compute_attr(&s_rs, PA_INVALID_IDX, ms_bytes(15, 44100, 4), 0U, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s_rs);
    assert(s_rs.prebuf == 0U && s_rs.prebuf_frames == 0U);

    /* early_requests == 1 caps mr <= max(lo_mr, min(tl/3, 2*burst_b)) */
    struct pa_stream s_no_early = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    struct pa_stream s_early    = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 1);
    stream_compute_attr(&s_no_early, PA_INVALID_IDX, ms_bytes(30, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    stream_compute_attr(&s_early,    PA_INVALID_IDX, ms_bytes(30, 48000, 4), PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s_no_early);
    assert_attr_invariants(&s_early);
    /* Without early_requests: eff_req_tl=24ms -> mr=6ms (1152B). With early_requests: cap at 2*burst=4ms (768B). */
    assert(s_no_early.minreq == ms_bytes(6, 48000, 4));
    assert(s_early.minreq == ms_bytes(4, 48000, 4));

    /* Tier 1b media stream with early_requests=1 caps mr from 20ms down to 4ms */
    struct pa_stream s_m = make_stream(48000, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 0, 1);
    stream_compute_attr(&s_m, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, PA_INVALID_IDX, 32768);
    assert_attr_invariants(&s_m);
    assert(s_m.tlength == ms_bytes(60, 48000, 4));
    assert(s_m.minreq == ms_bytes(4, 48000, 4));
}

static void test_open_hw_sizing_and_latency_init(void) {
    /* 1. MMAP + adjust_latency=1 + burst=192 (>=4ms @ 48kHz) -> want_buf = 2*burst = 384 (8ms) */
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    struct pa_stream s = make_stream(48000, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(s.hw_buf_frames == 384U);
    assert(s.hw_latency_us == 8000ULL);
    stream_close_hw(&s);

    /* 2. MMAP + adjust_latency=1 + burst=96 (<4ms @ 48kHz) -> want_buf = 3*burst = 288 (6ms) */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    s = make_stream(48000, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(s.hw_buf_frames == 288U);
    assert(s.hw_latency_us == 6000ULL);
    stream_close_hw(&s);

    /* 3. MMAP + adjust_latency=0 + burst=192 -> want_buf = 3*burst = 576 (12ms) */
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    s = make_stream(48000, 0, 0, 0, 0, 0, 0, 0);
    assert(stream_open_hw(&s) == 0);
    assert(s.hw_buf_frames == 576U);
    assert(s.hw_latency_us == 12000ULL);
    stream_close_hw(&s);

    /* 4. FastMixer (mmap=0) + adjust_latency=1 + burst=192 -> want_buf = 3*burst = 576 (12ms) */
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0);
    s = make_stream(48000, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(s.hw_buf_frames == 576U);
    assert(s.hw_latency_us == 12000ULL);
    stream_close_hw(&s);
}

static void test_bt_ratchet_and_commands_e2e(void) {
    int fds[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, fds) == 0);

    struct pa_client c;
    memset(&c, 0, sizeof(c));
    c.in_use = 1;
    c.idx = 1;
    c.fd = fds[0];
    c.efd = -1;
    c.ver = PA_PROTO_VER;
    c.authorized = 1;

    /* Step 1: Open MMAP game stream (15ms req_tl, adjust_latency=1, early_requests=1) */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(15, 48000, 4),
                            PA_INVALID_IDX, PA_INVALID_IDX, 1, 1);
    assert(dispatch_cmd(&c, &w) == 0);

    uint8_t rep[4096];
    uint32_t rlen = 0;
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);

    struct pa_stream *s = &c.streams[0];
    assert(s->in_use);
    assert(s->req_tl == ms_bytes(15, 48000, 4));
    assert(s->req_min == PA_INVALID_IDX);
    assert(s->req_pre == PA_INVALID_IDX);
    assert(s->adjust_latency == 1);
    assert(s->early_requests == 1);
    assert(s->tlength == ms_bytes(12, 48000, 4)); /* 12ms + 6ms hw = 18ms */
    assert(s->hw_latency_us == 6000ULL);
    uint32_t orig_tl = s->tlength;
    uint32_t orig_mr = s->minreq;
    uint32_t orig_pb = s->prebuf;

    /* Step 2: Route switch to Bluetooth A2DP (NONE, 20ms burst, 40ms hw_buf) via need_reopen */
    mock_hw_set(48000, 960, 3840, 1920, AAUDIO_PERFORMANCE_MODE_NONE, 0);
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    /* Drain any CMD_REQUEST emitted during service_streams */
    while (read_reply(fds[1], rep, sizeof(rep), &rlen) == 1) {}
    assert(s->tlength == ms_bytes(80, 48000, 4));
    assert(s->minreq == ms_bytes(20, 48000, 4));
    assert(s->hw_latency_us == 40000ULL);

    /* Step 3: Route switch BACK to MMAP speaker -> MUST restore original ~18ms latency (NO ratchet!) */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    while (read_reply(fds[1], rep, sizeof(rep), &rlen) == 1) {}
    printf("[BT Ratchet Regression] MMAP(tl=%u) -> BT(80ms) -> MMAP(tl=%u, hw_us=%llu)\n",
           orig_tl, s->tlength, (unsigned long long)s->hw_latency_us);
    assert(s->tlength == orig_tl);
    assert(s->minreq == orig_mr);
    assert(s->prebuf == orig_pb);
    assert(s->hw_latency_us == 6000ULL);

    /* Step 4: CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE 48k -> 96k -> 48k must NOT ratchet */
    mock_hw_set(96000, 192, 3840, 1536, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    tw_init(&w, CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE, 2);
    tw_u32(&w, s->channel);
    tw_u32(&w, 96000);
    assert(dispatch_cmd(&c, &w) == 0);
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);

    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    tw_init(&w, CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE, 3);
    tw_u32(&w, s->channel);
    tw_u32(&w, 48000);
    assert(dispatch_cmd(&c, &w) == 0);
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);
    assert(s->tlength == orig_tl);
    assert(s->minreq == orig_mr);

    /* Step 5: CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR updates req_* + adjust_latency + early_requests */
    tw_init(&w, CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR, 4);
    tw_u32(&w, s->channel);
    tw_u32(&w, PA_INVALID_IDX);
    tw_u32(&w, ms_bytes(30, 48000, 4));
    tw_u32(&w, 0U); /* prebuf = 0 */
    tw_u32(&w, PA_INVALID_IDX);
    tw_bool(&w, 1); /* adjust_latency */
    tw_bool(&w, 1); /* early_requests */
    assert(dispatch_cmd(&c, &w) == 0);
    while (read_reply(fds[1], rep, sizeof(rep), &rlen) == 1) {}
    assert(s->req_tl == ms_bytes(30, 48000, 4));
    assert(s->req_pre == 0U);
    assert(s->adjust_latency == 1);
    assert(s->early_requests == 1);
    assert(s->tlength == ms_bytes(24, 48000, 4)); /* 30 - 6 = 24ms */
    assert(s->minreq == ms_bytes(4, 48000, 4));   /* early_requests capped 6ms -> 4ms (2*burst) */
    assert(s->prebuf == 0U && s->prebuffering == 0);

    /* Step 6: Verify stream_maybe_request triggers promptly when need >= mr */
    s->wpos_frames = s->tlength / s->frame_in;
    s->rpos_frames = 0;
    s->in_flight_req = 0;
    s->partial_in = 0;
    /* Consume less than minreq (half of minreq): should NOT emit CMD_REQUEST */
    s->rpos_frames = (s->minreq / s->frame_in) / 2;
    assert(service_streams(&c) == 0);
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 0);
    /* Consume exactly minreq: MUST emit CMD_REQUEST promptly */
    s->rpos_frames = s->minreq / s->frame_in;
    assert(service_streams(&c) == 0);
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);
    struct pa_rd rd = { rep, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REQUEST);
    (void)tr_u32(&rd); /* tag */
    assert(tr_u32(&rd) == s->channel);
    assert(tr_u32(&rd) == s->minreq);
    assert(rd.ok);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
}

static void test_callback_partial_underrun_and_latency(void) {
    int fds[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, fds) == 0);

    struct pa_client c;
    memset(&c, 0, sizeof(c));
    c.in_use = 1;
    c.idx = 2;
    c.fd = fds[0];
    c.efd = -1;
    c.ver = PA_PROTO_VER;
    c.authorized = 1;

    /* 44.1 kHz stream on 48 kHz MMAP HW with prebuf = 0 */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    struct pa_wr w;
    build_create_stream_cmd(&w, 10, 44100, PA_INVALID_IDX, ms_bytes(15, 44100, 4),
                            0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    uint8_t rep[4096];
    uint32_t rlen = 0;
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);

    struct pa_stream *s = &c.streams[0];
    assert(s->hw != NULL && s->hw->data_cb != NULL);
    assert(s->hw_started == 1);
    assert(s->prebuffering == 0);
    assert(s->hw_latency_us == 6000ULL);

    /* Push 40 input frames @ 44.1kHz (~43.5 output frames @ 48kHz), ask callback for 96 @ 48kHz -> partial underrun */
    uint8_t pcm[40 * 4];
    memset(pcm, 0x11, sizeof(pcm));
    push_frames(s, pcm, 40);

    uint8_t out_buf[96 * 4];
    s->hw->frames_written = 288;
    s->hw->frames_read = 0;
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_buf, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);

    /* Must have accumulated playing_frames even on partial underrun! */
    uint64_t consumed = s->rpos_frames;
    assert(consumed > 0 && consumed <= 40);
    assert(s->playing_frames == consumed);

    /* Underrun frames must be converted from 48kHz miss to 44.1kHz spec.rate domain (strictly < raw miss) */
    /* Approximately 40 in-frames produced ~42 out-frames => miss ~54 @ 48kHz => ~50 @ 44.1kHz */
    assert(s->underrun_frames > 0);
    assert(s->underrun_frames < 56); /* raw 48kHz miss would be larger than converted 44.1kHz miss */

    /* Verify CMD_GET_PLAYBACK_LATENCY reports hw_latency_us and spec.rate-domain underrun bytes */
    tw_init(&w, CMD_GET_PLAYBACK_LATENCY, 11);
    tw_u32(&w, s->channel);
    tw_tv(&w, 123, 456);
    assert(dispatch_cmd(&c, &w) == 0);
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);
    struct pa_rd rd = { rep, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY);
    assert(tr_u32(&rd) == 11U);
    assert(tr_tag(&rd, 'U'));
    uint64_t sink_us = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(tr_tag(&rd, 'U')); rd.pos += 8; /* source_us */
    int playing = tr_bool(&rd);
    uint32_t ts = 0, tu = 0;
    tr_tv(&rd, &ts, &tu);
    tr_tv(&rd, &ts, &tu);
    assert(tr_tag(&rd, 'r')); rd.pos += 8; /* wi */
    assert(tr_tag(&rd, 'r')); rd.pos += 8; /* ri */
    assert(tr_tag(&rd, 'R'));
    uint64_t ur_bytes = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(tr_tag(&rd, 'R'));
    uint64_t pf_bytes = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(rd.ok);
    assert(sink_us == 6000ULL);
    assert(playing == 0);
    assert(ur_bytes == s->underrun_frames * s->frame_in);
    assert(pf_bytes == 0ULL);

    /* Now feed plenty of frames and run a full callback -> playing recovers and pf includes partial frames! */
    uint8_t pcm2[200 * 4];
    memset(pcm2, 0x22, sizeof(pcm2));
    push_frames(s, pcm2, 200);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_buf, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(s->underrun_frames == 0ULL);
    assert(s->playing_frames == s->rpos_frames);
    assert(s->playing_frames > consumed);

    /* Verify exact miss conversion on 100% silence callback (0 frames available, 96 @ 48kHz miss -> 88 @ 44.1kHz) */
    s->wpos_frames = s->rpos_frames;
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_buf, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    uint64_t expected_miss_in = (96ULL * 44100ULL + 24000ULL) / 48000ULL; /* 88 */
    assert(s->underrun_frames == expected_miss_in);
    printf("[Callback Accounting] partial_consumed=%llu full_played=%llu 96f@48k_miss->%lluf@44.1k\n",
           (unsigned long long)consumed, (unsigned long long)s->playing_frames,
           (unsigned long long)s->underrun_frames);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
}

/* --- Open Fallback & Disconnect Recovery Tests --- */

static void init_test_client(struct pa_client *c, int fds[2], uint32_t idx) {
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, fds) == 0);
    memset(c, 0, sizeof(*c));
    c->in_use = 1;
    c->idx = idx;
    c->fd = fds[0];
    c->efd = -1;
    c->ver = PA_PROTO_VER;
    c->authorized = 1;
}

static void drain_replies(int peer_fd) {
    uint8_t rep[4096];
    uint32_t rlen = 0;
    while (read_reply(peer_fd, rep, sizeof(rep), &rlen) == 1) {}
}

static void test_open_hw_fallback_chain(void) {
    g_mock_now_ms = 10000ULL;

    /* 1. LOW_LATENCY fails -> retries NONE at native rate (0) */
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.fail_low_latency = 1;

    struct pa_stream s = make_stream(44100, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 2);
    assert(g_mock_hw.open_log[0].req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY && g_mock_hw.open_log[0].req_rate == 0 && !g_mock_hw.open_log[0].succeeded);
    assert(g_mock_hw.open_log[1].req_perf == AAUDIO_PERFORMANCE_MODE_NONE && g_mock_hw.open_log[1].req_rate == 0 && g_mock_hw.open_log[1].succeeded);
    assert(s.hw_perf_mode == AAUDIO_PERFORMANCE_MODE_NONE);
    stream_close_hw(&s);

    /* 2. LOW_LATENCY + NONE(native rate) both fail -> falls back to NONE(spec.rate) */
    mock_hw_set(44100, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.fail_low_latency = 1;
    g_mock_hw.fail_none_native_rate = 1;

    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 3);
    assert(g_mock_hw.open_log[2].req_perf == AAUDIO_PERFORMANCE_MODE_NONE && g_mock_hw.open_log[2].req_rate == 44100 && g_mock_hw.open_log[2].succeeded);
    stream_close_hw(&s);
    printf("[Open Fallback: LOW_LATENCY -> NONE(native) -> NONE(spec.rate)] PASS\n");
}

static void test_error_backoff_and_kill(void) {
    g_mock_now_ms = 10000ULL;

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 14);

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];

    /* Err #1 & #2: immediate reopen (0ms backoff) */
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 1U && s->hw != NULL && s->next_reopen_ms == 0ULL);

    g_mock_now_ms += 10ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 2U && s->hw != NULL && s->next_reopen_ms == 0ULL);

    /* Err #3: enters 50ms backoff and quiesces hw */
    g_mock_now_ms += 10ULL; /* 10020 */
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 3U && s->hw == NULL && s->next_reopen_ms == 10070ULL);

    /* Before backoff deadline -> remains closed */
    g_mock_now_ms = 10069ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw == NULL);

    /* At backoff deadline -> reopens cleanly */
    g_mock_now_ms = 10070ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL && s->next_reopen_ms == 0ULL);

    /* Err #4: 150ms backoff */
    g_mock_now_ms = 10080ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 4U && s->hw == NULL && s->next_reopen_ms == 10230ULL);
    g_mock_now_ms = 10230ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL);

    /* Err #5: 400ms backoff */
    g_mock_now_ms = 10240ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 5U && s->hw == NULL && s->next_reopen_ms == 10640ULL);
    g_mock_now_ms = 10640ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL);

    /* Err #6: >= 6 cap -> stream killed cleanly with CMD_PLAYBACK_STREAM_KILLED */
    drain_replies(fds[1]);
    g_mock_now_ms = 10650ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->in_use == 0 && s->hw == NULL);
    uint8_t rep[4096];
    uint32_t rlen = 0;
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);
    struct pa_rd rd = { rep, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_PLAYBACK_STREAM_KILLED);

    /* Healthy playback (> 2000ms) resets consec_err_reopens */
    g_mock_now_ms = 20000ULL;
    build_create_stream_cmd(&w, 2, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    s = &c.streams[0];
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    g_mock_now_ms += 10ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 2U);

    g_mock_now_ms += 2001ULL; /* > 2000ms healthy playback */
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 1U); /* reset then incremented to 1 */
    assert(s->hw != NULL);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    printf("[Error Recovery: disconnect backoff, kill cap & healthy reset] PASS\n");
}

static void test_backoff_commands_and_stale_err_cb(void) {
    g_mock_now_ms = 10000ULL;

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 17);

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];

    /* 1. Drive into err #3 backoff (50ms) WITH stale err_cb firing during close -> must keep backoff intact */
    for (int k = 0; k < 2; k++) {
        g_mock_now_ms += 10ULL;
        __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
        assert(service_streams(&c) == 0);
    }
    g_mock_now_ms += 10ULL;
    g_mock_hw.fire_err_cb_on_close = 1;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 3U && s->hw == NULL && s->next_reopen_ms == g_mock_now_ms + 50ULL);
    assert(__atomic_load_n(&s->need_reopen, __ATOMIC_ACQUIRE) == 0);
    /* Immediate service_streams before deadline must NOT jump to consec_err_reopens=4 */
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 3U && s->hw == NULL);

    /* 2. Commands arriving during error-backoff (hw == NULL, next_reopen_ms > 0) must not crash or break backoff */
    uint64_t saved_reopen_ms = s->next_reopen_ms;
    tw_init(&w, CMD_FLUSH_PLAYBACK_STREAM, 10);
    tw_u32(&w, s->channel);
    assert(dispatch_cmd(&c, &w) == 0);
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 11);
    tw_u32(&w, s->channel);
    tw_bool(&w, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 12);
    tw_u32(&w, s->channel);
    tw_bool(&w, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    tw_init(&w, CMD_DRAIN_PLAYBACK_STREAM, 13);
    tw_u32(&w, s->channel);
    assert(dispatch_cmd(&c, &w) == 0);
    /* PCM data arriving during backoff */
    uint8_t pcm[32 * 4];
    memset(pcm, 0x33, sizeof(pcm));
    c.in_buf = pcm;
    c.in_len = sizeof(pcm);
    c.in_chan = s->channel;
    c.in_flags = 0;
    c.in_off = 0;
    assert(handle_pcm(&c) == 0);
    /* Sample rate update during backoff: must preserve backoff and apply rate on reopen */
    tw_init(&w, CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE, 14);
    tw_u32(&w, s->channel);
    tw_u32(&w, 44100);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(s->hw == NULL && s->next_reopen_ms == saved_reopen_ms && s->spec.rate == 44100U);

    /* When backoff deadline arrives, stream reopens at new rate (44100) */
    g_mock_now_ms = saved_reopen_ms;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw != NULL && s->spec.rate == 44100U);

    /* 3. Open failure during CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE must schedule recovery (no zombie) */
    g_mock_now_ms += 3000ULL; /* reset consec_err_reopens on next error */
    g_mock_hw.fail_all_opens = 1;
    tw_init(&w, CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE, 15);
    tw_u32(&w, s->channel);
    tw_u32(&w, 96000);
    assert(dispatch_cmd(&c, &w) == 0);
    uint8_t rep[4096];
    uint32_t rlen = 0;
    assert(read_reply(fds[1], rep, sizeof(rep), &rlen) == 1);
    struct pa_rd rd = { rep, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR);
    assert(s->hw == NULL && __atomic_load_n(&s->need_reopen, __ATOMIC_ACQUIRE) == 1);

    g_mock_hw.fail_all_opens = 0;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw != NULL && s->spec.rate == 96000U);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    printf("[Backoff Commands: rate-change recovery & stale err_cb race] PASS\n");
}

static void fill_const_i16(int16_t *buf, size_t nframes, uint8_t ch, int16_t val) {
    for (size_t i = 0; i < nframes * ch; i++) buf[i] = val;
}

static void fill_const_f32(float *buf, size_t nframes, uint8_t ch, float val) {
    for (size_t i = 0; i < nframes * ch; i++) buf[i] = val;
}

static void test_host_gain_soft_ramp(void) {
    /* 1. Full (65536) -> Mute (0) -> Duck (16384) -> Full (65536) across 96-frame callbacks (I16) */
    g_sink_gain_q16 = 65536;
    g_host_gain_q16 = 65536;

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 20);
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];
    assert(s->hw != NULL && s->hw_started == 1);

    int16_t in_pcm[1024 * 2];
    fill_const_i16(in_pcm, 1024, 2, 16000);
    push_frames(s, (const uint8_t *)in_pcm, 1024);

    /* Prime past initial 32-frame fade-in at full gain */
    int16_t out_i16[192 * 2];
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 64) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_i16[63 * 2] == 16000 && out_i16[63 * 2 + 1] == 16000);

    /* Transition: Full (65536) -> Mute (0) across two 96-frame callbacks (96 + 32 = 128 ramp + 64 silent) */
    __atomic_store_n(&g_host_gain_q16, 0, __ATOMIC_RELEASE);
    uint64_t rpos_before = s->rpos_frames;
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(s->rpos_frames == rpos_before + 96); /* guest clock advances normally while muting */
    assert(s->hw->state == AAUDIO_STREAM_STATE_STARTED); /* AAudio stream NEVER paused/closed */
    /* Frame 0: 65536 - 512 = 65024 -> (16000 * 65024) >> 16 = 15875 */
    assert(out_i16[0] == 15875);
    /* Frame 63 (step 64/128): 32768 -> 8000 */
    assert(out_i16[63 * 2] == 8000 && out_i16[63 * 2 + 1] == 8000);
    /* Monotonically decreasing across the first 96 frames */
    for (int f = 1; f < 96; f++) assert(out_i16[f * 2] <= out_i16[(f - 1) * 2]);
    assert(out_i16[95 * 2] == 4000); /* step 96/128 -> 16384 -> 4000 */

    /* Second 96-frame callback completes remaining 32 ramp frames and holds 0 */
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(s->rpos_frames == rpos_before + 192);
    assert(out_i16[0] == 3875); /* step 97/128 -> 15872 -> 3875 */
    for (int f = 1; f < 32; f++) assert(out_i16[f * 2] <= out_i16[(f - 1) * 2]);
    assert(out_i16[31 * 2] == 0); /* step 128/128 -> exact 0 */
    for (int f = 32; f < 96; f++) assert(out_i16[f * 2] == 0 && out_i16[f * 2 + 1] == 0);

    /* Transition: Mute (0) -> Duck (16384) in a single 192-frame callback with orthogonal 50% guest sink gain */
    __atomic_store_n(&g_sink_gain_q16, 32768, __ATOMIC_RELEASE);
    __atomic_store_n(&g_host_gain_q16, 16384, __ATOMIC_RELEASE);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 192) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    /* Guest 50% scales 16000 -> 8000; host 0 -> 16384 (25%) scales 8000 -> 2000 over 128 frames */
    assert(out_i16[0] == 15); /* (8000 * 128) >> 16 = 15 */
    assert(out_i16[63 * 2] == 1000); /* step 64/128 -> 8192 -> 1000 */
    for (int f = 1; f < 128; f++) assert(out_i16[f * 2] >= out_i16[(f - 1) * 2]);
    assert(out_i16[127 * 2] == 2000); /* step 128/128 -> exact 2000 (16000 * 0.5 * 0.25) */
    for (int f = 128; f < 192; f++) assert(out_i16[f * 2] == 2000);
    /* Verify orthogonality: host gain change left guest sink gain and stream gain untouched */
    assert(__atomic_load_n(&g_sink_gain_q16, __ATOMIC_RELAXED) == 32768);
    assert(s->gain_q16 == 65536);

    /* Transition: Duck (16384) -> Full (65536) with guest sink gain restored to 100% */
    __atomic_store_n(&g_sink_gain_q16, 65536, __ATOMIC_RELEASE);
    __atomic_store_n(&g_host_gain_q16, 65536, __ATOMIC_RELEASE);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 192) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_i16[0] == 4093); /* 16000 * (16384 + 384) >> 16 = 4093 */
    assert(out_i16[63 * 2] == 10000); /* 16000 * 40960 >> 16 = 10000 */
    for (int f = 1; f < 128; f++) assert(out_i16[f * 2] >= out_i16[(f - 1) * 2]);
    assert(out_i16[127 * 2] == 16000);
    for (int f = 128; f < 192; f++) assert(out_i16[f * 2] == 16000);

    /* Mid-ramp retargeting: Full -> Mute for 64 frames (reaches 32768), then retarget -> Full (65536) */
    __atomic_store_n(&g_host_gain_q16, 0, __ATOMIC_RELEASE);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 64) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_i16[63 * 2] == 8000);
    __atomic_store_n(&g_host_gain_q16, 65536, __ATOMIC_RELEASE);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 160) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_i16[0] == 8062); /* 16000 * (32768 + 256) >> 16 = 8062 */
    assert(out_i16[63 * 2] == 12000);
    assert(out_i16[127 * 2] == 16000);
    assert(out_i16[159 * 2] == 16000);

    stream_destroy(s);

    /* 2. New stream opened while host is already muted (0) must start silent with zero initial burst */
    __atomic_store_n(&g_host_gain_q16, 0, __ATOMIC_RELEASE);
    build_create_stream_cmd(&w, 2, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    s = &c.streams[0];
    push_frames(s, (const uint8_t *)in_pcm, 256);
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_i16, 128) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    for (int f = 0; f < 128 * 2; f++) assert(out_i16[f] == 0);
    stream_destroy(s);

    /* 3. Float32 + resampled (44.1 -> 48kHz) host gain soft ramp */
    __atomic_store_n(&g_host_gain_q16, 65536, __ATOMIC_RELEASE);
    struct pa_stream sf = make_stream(44100, 48000, 96, 288, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1, 1, 0);
    sf.spec.fmt = FMT_F32LE;
    sf.out_fmt = AAUDIO_FORMAT_PCM_FLOAT;
    sf.in_bps = 4; sf.out_bps = 4; sf.frame_in = 8; sf.frame_out = 8;
    sf.gain_q16 = 65536;
    sf.client = &c;
    sf.ring_cap_frames = 2048;
    sf.ring = calloc(2048, 8);
    assert(sf.ring != NULL);
    assert(stream_open_hw(&sf) == 0);
    sf.prebuffering = 0;
    float in_f32[1024 * 2];
    fill_const_f32(in_f32, 1024, 2, 0.8f);
    push_frames(&sf, (const uint8_t *)in_f32, 1024);
    float out_f32[192 * 2];
    /* Prime fade-in & resampler */
    assert(sf.hw->data_cb(sf.hw, sf.hw->data_ud, out_f32, 64) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_f32[63 * 2] > 0.79f && out_f32[63 * 2] < 0.81f);
    /* Ramp 1.0 -> 0.25 over 128 frames */
    __atomic_store_n(&g_host_gain_q16, 16384, __ATOMIC_RELEASE);
    assert(sf.hw->data_cb(sf.hw, sf.hw->data_ud, out_f32, 192) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(out_f32[0] > 0.79f && out_f32[0] < 0.80f);
    assert(out_f32[63 * 2] > 0.495f && out_f32[63 * 2] < 0.505f); /* 0.8 * 0.625 = 0.5 */
    assert(out_f32[127 * 2] > 0.195f && out_f32[127 * 2] < 0.205f); /* 0.8 * 0.25 = 0.2 */
    assert(out_f32[191 * 2] > 0.195f && out_f32[191 * 2] < 0.205f);
    stream_close_hw(&sf);
    free(sf.ring);

    /* Reset host gain for remaining tests */
    __atomic_store_n(&g_host_gain_q16, 65536, __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink_gain_q16, 65536, __ATOMIC_RELEASE);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    printf("[Host Gain Soft Ramp: 128f linear I16/F32 + orthogonal sink gain] PASS\n");
}

static void test_active_stream_transitions(void) {
    reset_active_cb_log();
    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 21);
    c.efd = 42; /* mock positive eventfd so wake_fd() counter exercises wakeup throttling */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);

    struct pa_wr w;
    /* 1. Create corked stream -> stays 0 active, no callback */
    build_create_stream_cmd_ex(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 0 && g_active_streams_cnt == 0);

    /* 2. Uncork stream 0 -> 0 -> 1 callback */
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 2);
    tw_u32(&w, 0); tw_bool(&w, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 1 && g_active_cb_log[0] == 1 && g_active_streams_cnt == 1);

    /* 3. Create second uncorked stream -> 1 -> 2, NO extra callback */
    build_create_stream_cmd_ex(&w, 3, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 0, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 1 && g_active_streams_cnt == 2);

    /* 4. Route-change reopen on stream 0 must NOT drop active stream count */
    __atomic_store_n(&c.streams[0].need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 1 && g_active_streams_cnt == 2);

    /* 5. Destroy stream 0 -> 2 -> 1, NO callback */
    stream_destroy(&c.streams[0]);
    assert(g_active_cb_count == 1 && g_active_streams_cnt == 1);

    /* 6. Cork stream 1 -> 1 -> 0 callback */
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 4);
    tw_u32(&w, 1); tw_bool(&w, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 2 && g_active_cb_log[1] == 0 && g_active_streams_cnt == 0);

    /* 7. Destroy corked stream 1 -> stays 0, NO callback */
    stream_destroy(&c.streams[1]);
    assert(g_active_cb_count == 2 && g_active_streams_cnt == 0);

    /* 8. Failed stream open must NOT emit spurious 0 -> 1 -> 0 bounce */
    g_mock_hw.fail_all_opens = 1;
    build_create_stream_cmd_ex(&w, 5, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 0, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_active_cb_count == 2 && g_active_streams_cnt == 0);
    g_mock_hw.fail_all_opens = 0;

    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    printf("[Active Streams 0 <-> 1 Transitions: cork, multi-stream, reopen, destroy] PASS\n");
}

static void build_create_record_cmd(struct pa_wr *w, uint32_t tag, uint8_t fmt, uint8_t ch,
                                    uint32_t rate, uint32_t maxlength, uint32_t fragsize,
                                    int corked, int peak_detect, int adjust_latency) {
    struct pa_cmap cm = {0};
    cm.ch = ch;
    if (ch == 1) cm.map[0] = 0;
    else for (uint8_t i = 0; i < ch; i++) cm.map[i] = (uint8_t)(i + 1);
    tw_init(w, CMD_CREATE_RECORD_STREAM, tag);
    tw_spec(w, fmt, ch, rate);
    tw_cmap(w, &cm);
    tw_u32(w, PA_INVALID_IDX); /* source_idx */
    tw_str(w, NULL);           /* default source */
    tw_u32(w, maxlength);
    tw_bool(w, corked);
    tw_u32(w, fragsize);
    /* v12 */
    tw_bool(w, 0); tw_bool(w, 0);
    tw_bool(w, 0); tw_bool(w, 0); tw_bool(w, 0);
    tw_bool(w, 0); tw_bool(w, 0);
    /* v13 */
    tw_bool(w, peak_detect);
    tw_bool(w, adjust_latency);
    tw_empty_proplist(w);
    tw_u32(w, PA_INVALID_IDX); /* direct_on_input */
    /* v14 */
    tw_bool(w, 0); /* early_requests */
    /* v15 */
    tw_bool(w, 0); tw_bool(w, 0);
}

static size_t read_one_frame(int fd, uint32_t *out_chan, uint8_t *buf, size_t cap) {
    uint8_t hdr[PA_DESC_BYTES];
    ssize_t n = recv(fd, hdr, sizeof(hdr), MSG_DONTWAIT);
    assert(n == (ssize_t)sizeof(hdr));
    uint32_t len = rd_be32(hdr + 0);
    uint32_t chan = rd_be32(hdr + 4);
    assert(len <= cap);
    if (len > 0) {
        size_t got = 0;
        while (got < len) {
            ssize_t r = recv(fd, buf + got, len - got, MSG_DONTWAIT);
            assert(r > 0);
            got += (size_t)r;
        }
    }
    if (out_chan) *out_chan = chan;
    return (size_t)len;
}

static void test_microphone_record_lifecycle_and_dsp(void) {
    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 21);
    c.efd = 42; /* mock positive eventfd so wake_fd() counter exercises wakeup throttling */
    mock_hw_set(48000, 96, 1920, 384, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.force_input_ch = 1;
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_I16;

    rec_hub_reset();
    __atomic_store_n(&g_mic_state, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_mic_preset_state, PA_MIC_PRESET_VOICE_COMM, __ATOMIC_RELEASE);
    __atomic_store_n(&g_source_state, PA_VOL_STATE_PACK(PA_VOL_NORM, 0), __ATOMIC_RELEASE);
    g_global_record_streams = 0;
    g_active_record_streams = 0;
    reset_active_cb_log();

    struct pa_wr w;
    _Alignas(8) uint8_t rbuf[8192];
    uint32_t rchan = 0;

    /* 1. Disabled by default: NULL LOOKUP_SOURCE -> ERR_INVALID; SOURCE_NAME -> ERR_NOENTITY */
    tw_init(&w, CMD_LOOKUP_SOURCE, 100);
    tw_str(&w, NULL);
    assert(dispatch_cmd(&c, &w) == 0);
    size_t rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    struct pa_rd rd = { rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR && tr_u32(&rd) == 100 && tr_u32(&rd) == ERR_INVALID);

    tw_init(&w, CMD_LOOKUP_SOURCE, 1);
    tw_str(&w, SOURCE_NAME);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    assert(rchan == PA_CHAN_CTRL);
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR && tr_u32(&rd) == 1 && tr_u32(&rd) == ERR_NOENTITY);

    build_create_record_cmd(&w, 2, FMT_S16LE, 1, 48000, PA_INVALID_IDX, ms_bytes(10, 48000, 2), 0, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR && tr_u32(&rd) == 2 && tr_u32(&rd) == ERR_NOENTITY);
    assert(g_active_record_streams == 0 && g_active_cb_count == 0 && g_active_rec_cb_count == 0);

    /* 2. Subscribe to source/server events, then enable microphone -> hot-plug events emitted */
    tw_init(&w, CMD_SUBSCRIBE, 3);
    tw_u32(&w, PA_SUB_MASK_SOURCE | PA_SUB_MASK_SERVER);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    assert(pa_mic_state_set_enabled(1) == 1);
    /* Updating subscribe mask while event pending must NOT drop pending hot-plug events */
    tw_init(&w, CMD_SUBSCRIBE, 30);
    tw_u32(&w, PA_SUB_MASK_SOURCE | PA_SUB_MASK_SERVER);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    assert(service_streams(&c) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_SUBSCRIBE_EVENT && tr_u32(&rd) == PA_INVALID_IDX);
    assert(tr_u32(&rd) == (PA_SUB_EVT_SOURCE | PA_SUB_EVT_NEW) && tr_u32(&rd) == 0);

    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_SUBSCRIBE_EVENT && tr_u32(&rd) == PA_INVALID_IDX);
    assert(tr_u32(&rd) == (PA_SUB_EVT_SERVER | PA_SUB_EVT_CHANGE) && tr_u32(&rd) == PA_INVALID_IDX);

    /* 2b. Verify GET_SOURCE_INFO reports correct pa_source_flags_t (0x0066) and IDLE state */
    tw_init(&w, CMD_GET_SOURCE_INFO, 31);
    tw_u32(&w, 0); tw_str(&w, NULL);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 31);
    assert(tr_u32(&rd) == 0); /* idx */
    assert(strcmp(tr_str(&rd), SOURCE_NAME) == 0);
    assert(strcmp(tr_str(&rd), "Android Microphone") == 0);
    struct pa_spec qss; tr_spec(&rd, &qss);
    struct pa_cmap qcm; tr_cmap(&rd, &qcm);
    (void)tr_u32(&rd); /* owner module */
    struct pa_cvol qcv; tr_cvol(&rd, &qcv);
    assert(tr_bool(&rd) == 0); /* muted */
    (void)tr_u32(&rd); (void)tr_str(&rd); /* monitor_of_sink */
    assert(tr_tag(&rd, 'U')); rd.pos += 8; /* latency */
    assert(strcmp(tr_str(&rd), "module-aaudio-source.c") == 0);
    uint32_t sflags = tr_u32(&rd);
    assert(sflags == (PA_SOURCE_LATENCY | PA_SOURCE_HARDWARE |
                      PA_SOURCE_DECIBEL_VOLUME | PA_SOURCE_DYNAMIC_LATENCY));
    tr_skip_proplist(&rd);
    assert(tr_tag(&rd, 'U')); rd.pos += 8; /* configured latency */
    assert(tr_tag(&rd, 'V')); rd.pos += 4; /* base_volume */
    assert(tr_u32(&rd) == 1U); /* PA_SOURCE_IDLE */
    assert(rd.ok);

    /* 2c. Creating a corked stream stays dormant without touching AAudio mic hardware */
    build_create_record_cmd(&w, 32, FMT_S16LE, 1, 48000, PA_INVALID_IDX, ms_bytes(10, 48000, 2), 1, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 32);
    uint32_t corked_ch = tr_u32(&rd);
    assert(rec_hub_get_hw_for_test() == NULL);
    assert(g_active_record_streams == 0 && g_global_record_streams == 1);
    /* Delete dormant corked stream */
    tw_init(&w, CMD_DELETE_RECORD_STREAM, 33); tw_u32(&w, corked_ch);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(g_global_record_streams == 0);

    /* 3. Create mono 48k S16LE record stream (fast path) */
    uint32_t frag10 = ms_bytes(10, 48000, 2); /* 480 frames = 960 bytes */
    build_create_record_cmd(&w, 4, FMT_S16LE, 1, 48000, PA_INVALID_IDX, frag10, 0, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 4);
    uint32_t rec_ch = tr_u32(&rd);
    uint32_t rec_so = tr_u32(&rd);
    uint32_t ml = tr_u32(&rd), frag = tr_u32(&rd);
    assert(rd.ok && ml >= frag && frag == frag10);
    assert(g_active_record_streams == 1);
    assert(g_active_cb_count == 0); /* Recording must NOT trigger playback AudioFocus! */
    assert(g_active_rec_cb_count == 1 && g_active_rec_cb_log[0] == 1);

    /* Verify CMD_MOVE_SOURCE_OUTPUT & CMD_SET_DEFAULT_SOURCE succeed on valid source */
    tw_init(&w, CMD_MOVE_SOURCE_OUTPUT, 40);
    tw_u32(&w, rec_so); tw_u32(&w, 0); tw_str(&w, NULL);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 40);

    tw_init(&w, CMD_SET_DEFAULT_SOURCE, 41);
    tw_str(&w, "bogus-source");
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR && tr_u32(&rd) == 41 && tr_u32(&rd) == ERR_NOENTITY);

    struct pa_stream *rs = &c.streams[rec_ch];
    AAudioStream *hub_hw = rec_hub_get_hw_for_test();
    assert(rs->in_use && rs->is_record && rs->rec_slot != NULL && hub_hw != NULL);
    assert(hub_hw->dir == AAUDIO_DIRECTION_INPUT);
    assert(hub_hw->preset == AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION);
    int opens_after_first = g_mock_hw.open_log_count;

    /* Push 480 mono frames via shared AAudio hub callback and verify PCM arrives on rec_ch */
    int16_t cap_in[480];
    for (int i = 0; i < 480; i++) cap_in[i] = (int16_t)(1000 + i);
    hub_hw->frames_written = 576;
    hub_hw->frames_read = 480;
    assert(hub_hw->data_cb(hub_hw, hub_hw->data_ud, cap_in, 480) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(service_streams(&c) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    assert(rchan == rec_ch && rlen == frag10);
    const int16_t *got_pcm = (const int16_t *)rbuf;
    assert(got_pcm[0] == 1000 && got_pcm[479] == 1479);
    assert(rs->rec_sent_bytes == frag10);

    /* 4. Mute source (strict XOR: idx=0, name=NULL) -> captured PCM is zeroed */
    tw_init(&w, CMD_SET_SOURCE_MUTE, 5);
    tw_u32(&w, 0); tw_str(&w, NULL); tw_bool(&w, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(hub_hw->data_cb(hub_hw, hub_hw->data_ud, cap_in, 480) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(service_streams(&c) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    assert(rchan == PA_CHAN_CTRL);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    assert(rchan == rec_ch && rlen == frag10);
    for (size_t i = 0; i < 480; i++) assert(((const int16_t *)rbuf)[i] == 0);
    pa_source_set_mute(0);

    /* 5. Cork last record stream cleanly closes AAudio input hardware (no requestStop reuse bug) */
    int closes_before = g_mock_hw.close_count;
    tw_init(&w, CMD_CORK_RECORD_STREAM, 6);
    tw_u32(&w, rec_ch); tw_bool(&w, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(rec_hub_get_hw_for_test() == NULL);
    assert(g_mock_hw.close_count == closes_before + 1);
    assert(g_active_record_streams == 0);
    assert(g_active_rec_cb_count == 2 && g_active_rec_cb_log[1] == 0);

    /* Uncork reopens shared AAudio hub cleanly */
    tw_init(&w, CMD_CORK_RECORD_STREAM, 7);
    tw_u32(&w, rec_ch); tw_bool(&w, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    hub_hw = rec_hub_get_hw_for_test();
    assert(hub_hw != NULL && g_active_record_streams == 1);

    /* 6. Switching mic preset live reopens shared AAudio hub with new preset */
    assert(pa_mic_preset_set(PA_MIC_PRESET_UNPROCESSED) == 1);
    assert(service_streams(&c) == 0);
    hub_hw = rec_hub_get_hw_for_test();
    assert(hub_hw != NULL && hub_hw->preset == AAUDIO_INPUT_PRESET_UNPROCESSED);

    /* 7. Second concurrent record stream SHARES the single AAudio hub (0 extra openStream!) */
    opens_after_first = g_mock_hw.open_log_count;
    build_create_record_cmd(&w, 8, FMT_F32LE, 2, 16000, PA_INVALID_IDX, ms_bytes(10, 16000, 8), 0, 0, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 8);
    uint32_t rec_ch2 = tr_u32(&rd);
    struct pa_stream *rs2 = &c.streams[rec_ch2];
    assert(g_mock_hw.open_log_count == opens_after_first); /* Shared hub! */
    assert(rs2->hw_ch == 1 && rs2->spec.ch == 2 && rs2->spec.rate == 16000);
    assert(g_active_record_streams == 2);

    /* One AAudio callback fans out to BOTH streams simultaneously */
    int16_t dc_in[600];
    for (int i = 0; i < 600; i++) dc_in[i] = 16384; /* +0.5 */
    assert(hub_hw->data_cb(hub_hw, hub_hw->data_ud, dc_in, 600) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(service_streams(&c) == 0);
    int got_ch1 = 0, got_ch2 = 0;
    for (int i = 0; i < 2; i++) {
        rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
        if (rchan == rec_ch) {
            assert(rlen == frag10 && ((const int16_t *)rbuf)[0] == 16384);
            got_ch1 = 1;
        } else if (rchan == rec_ch2) {
            assert(rlen == ms_bytes(10, 16000, 8));
            const float *got_f32 = (const float *)rbuf;
            assert(got_f32[10 * 2 + 0] > 0.49f && got_f32[10 * 2 + 0] < 0.51f);
            assert(got_f32[10 * 2 + 1] > 0.49f && got_f32[10 * 2 + 1] < 0.51f);
            got_ch2 = 1;
        }
    }
    assert(got_ch1 && got_ch2);

    /* 8. Disabling mic immediately makes RT callback return STOP and kills streams BEFORE SOURCE|REMOVE */
    assert(pa_mic_state_set_enabled(0) == 1);
    assert(hub_hw->data_cb(hub_hw, hub_hw->data_ud, dc_in, 96) == AAUDIO_CALLBACK_RESULT_STOP);
    assert(service_streams(&c) == 0);
    assert(!c.streams[rec_ch].in_use && !c.streams[rec_ch2].in_use);
    assert(rec_hub_get_hw_for_test() == NULL);
    assert(g_active_record_streams == 0 && g_global_record_streams == 0);

    /* Verify 2x CMD_RECORD_STREAM_KILLED arrive BEFORE PA_SUB_EVT_SOURCE | REMOVE */
    int killed_cnt = 0, removed_evt = 0;
    for (int i = 0; i < 4; i++) {
        rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
        assert(rchan == PA_CHAN_CTRL);
        rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
        uint32_t cmd = tr_u32(&rd);
        (void)tr_u32(&rd);
        if (cmd == CMD_RECORD_STREAM_KILLED) {
            assert(removed_evt == 0); /* Kill must precede SOURCE|REMOVE */
            killed_cnt++;
        } else if (cmd == CMD_SUBSCRIBE_EVENT && tr_u32(&rd) == (PA_SUB_EVT_SOURCE | PA_SUB_EVT_REMOVE)) {
            removed_evt++;
        }
    }
    assert(killed_cnt == 2 && removed_evt == 1);

    /* 9. Rapid 1 -> 0 -> 1 toggle before service_streams still kills pre-toggle streams and emits REMOVE+NEW */
    assert(pa_mic_state_set_enabled(1) == 1);
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    build_create_record_cmd(&w, 9, FMT_S16LE, 1, 48000, PA_INVALID_IDX, frag10, 0, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 9);
    uint32_t rapid_ch = tr_u32(&rd);
    assert(pa_mic_state_set_enabled(0) == 1);
    assert(pa_mic_state_set_enabled(1) == 1);
    assert(service_streams(&c) == 0);
    assert(!c.streams[rapid_ch].in_use);
    int r_killed = 0, r_rem = 0, r_new = 0;
    for (int i = 0; i < 5; i++) {
        rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
        rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
        uint32_t cmd = tr_u32(&rd); (void)tr_u32(&rd);
        if (cmd == CMD_RECORD_STREAM_KILLED) r_killed++;
        else if (cmd == CMD_SUBSCRIBE_EVENT) {
            uint32_t ev = tr_u32(&rd);
            if (ev == (PA_SUB_EVT_SOURCE | PA_SUB_EVT_REMOVE)) r_rem++;
            else if (ev == (PA_SUB_EVT_SOURCE | PA_SUB_EVT_NEW)) r_new++;
        }
    }
    assert(r_killed == 1 && r_rem == 1 && r_new == 1);

    free(c.out_buf);
    free(c.rec_tx_buf);
    close(fds[0]);
    close(fds[1]);
    rec_hub_reset();
    printf("[Microphone Record Lifecycle, Shared Hub, Hot-Plug & Kill-Switch] PASS\n");
}

static void test_microphone_peak_detect_and_dsp_formats(void) {
    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 21);
    c.efd = 42; /* mock positive eventfd so wake_fd() counter exercises wakeup throttling */
    mock_hw_set(48000, 96, 1920, 384, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.force_input_ch = 1;
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_I16;

    rec_hub_reset();
    __atomic_store_n(&g_mic_state, 0, __ATOMIC_RELEASE);
    pa_mic_state_set_enabled(1);
    __atomic_store_n(&g_source_state, PA_VOL_STATE_PACK(PA_VOL_NORM, 0), __ATOMIC_RELEASE);
    g_global_record_streams = 0;
    g_active_record_streams = 0;

    struct pa_wr w;
    _Alignas(8) uint8_t rbuf[8192];
    uint32_t rchan = 0;

    /* 1. 1 Hz peak_detect @ 48 kHz HW must NOT deadlock (incremental peak accumulation) */
    build_create_record_cmd(&w, 1, FMT_F32LE, 1, 1, PA_INVALID_IDX, 4, 0, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    size_t rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    struct pa_rd rd = { rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 1);
    uint32_t ch_1hz = tr_u32(&rd);

    /* Also open 48 kHz peak_detect (spec.rate == hw_rate) concurrently on shared hub */
    build_create_record_cmd(&w, 2, FMT_F32LE, 1, 48000, PA_INVALID_IDX, 4 * 480, 0, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 2);
    uint32_t ch_48k = tr_u32(&rd);

    AAudioStream *hw = rec_hub_get_hw_for_test();
    assert(hw != NULL);
    int16_t chunk[4800];
    int got_1hz = 0;
    float peaks_1hz[2] = { 0.0f, 0.0f };
    int checked_48k = 0;
    for (int step = 0; step < 20; step++) { /* 20 * 4800 = 96,000 frames = 2.0 s */
        for (int i = 0; i < 4800; i++) {
            chunk[i] = (step < 10) ? (int16_t)-16384 : (int16_t)24576;
        }
        assert(hw->data_cb(hw, hw->data_ud, chunk, 4800) == AAUDIO_CALLBACK_RESULT_CONTINUE);
        assert(service_streams(&c) == 0);
        for (;;) {
            struct pollfd p = { .fd = fds[1], .events = POLLIN };
            if (poll(&p, 1, 0) <= 0) break;
            rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
            if (rchan == ch_1hz) {
                float fv = 0.0f; memcpy(&fv, rbuf, 4);
                assert(got_1hz < 2);
                peaks_1hz[got_1hz++] = fv;
            } else if (rchan == ch_48k && !checked_48k) {
                /* 48 kHz peak_detect on -16384 must output rectified +0.5, NOT -0.5! */
                float fv = 0.0f; memcpy(&fv, rbuf, 4);
                assert(fv > 0.49f && fv < 0.51f);
                checked_48k = 1;
            }
        }
    }
    assert(got_1hz == 2 && checked_48k == 1);
    assert(peaks_1hz[0] > 0.49f && peaks_1hz[0] < 0.51f);
    assert(peaks_1hz[1] > 0.74f && peaks_1hz[1] < 0.76f);
    assert(c.streams[ch_1hz].rec_slot->overflow_drops == 0);

    stream_destroy(&c.streams[ch_1hz]);
    stream_destroy(&c.streams[ch_48k]);

    /* 2. Anti-aliasing LPF test: 48 kHz -> 8 kHz with alternating +1/-1 (24 kHz Nyquist tone) must be strongly attenuated */
    build_create_record_cmd(&w, 3, FMT_F32LE, 1, 8000, PA_INVALID_IDX, 4 * 80, 0, 0, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    hw = rec_hub_get_hw_for_test();
    assert(hw != NULL);
    int16_t nyq[960];
    for (int i = 0; i < 960; i++) nyq[i] = (i & 1) ? 16384 : -16384; /* 24 kHz alternating */
    assert(hw->data_cb(hw, hw->data_ud, nyq, 960) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(service_streams(&c) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    assert(rlen == 4 * 80);
    float max_alias = 0.0f;
    for (int i = 20; i < 80; i++) {
        float fv = 0.0f; memcpy(&fv, rbuf + i * 4, 4);
        if (fv < 0.0f) fv = -fv;
        if (fv > max_alias) max_alias = fv;
    }
    assert(max_alias < 0.05f); /* > 20 dB attenuation vs unfiltered 0.50! */
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) stream_destroy(&c.streams[i]);
    drain_replies(fds[1]);

    /* 3. All 8 PA PCM formats + stereo->mono downmix + PCM_FLOAT HW */
    g_mock_hw.force_input_ch = 2;
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_FLOAT;
    static const uint8_t fmts[8] = {
        FMT_U8, FMT_S16LE, FMT_S16BE, FMT_F32LE, FMT_F32BE, FMT_S32LE, FMT_S24LE, FMT_S24_32LE
    };
    for (size_t fi = 0; fi < 8; fi++) {
        uint32_t bps = 0; aaudio_format_t of = 0;
        uint32_t ib = fmt_info(fmts[fi], &of, &bps);
        build_create_record_cmd(&w, (uint32_t)(10 + fi), fmts[fi], 1, 48000, PA_INVALID_IDX, ib * 64, 0, 0, 0);
        assert(dispatch_cmd(&c, &w) == 0);
        rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
        rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
        assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == (uint32_t)(10 + fi));
        uint32_t fch = tr_u32(&rd);
        hw = rec_hub_get_hw_for_test();
        assert(hw != NULL);
        float st_in[128]; /* 64 stereo frames: L=-0.75, R=-0.25 -> mono avg = -0.50 */
        for (int i = 0; i < 64; i++) { st_in[i * 2] = -0.75f; st_in[i * 2 + 1] = -0.25f; }
        assert(hw->data_cb(hw, hw->data_ud, st_in, 64) == AAUDIO_CALLBACK_RESULT_CONTINUE);
        assert(service_streams(&c) == 0);
        rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
        assert(rchan == fch && rlen == ib * 64);
        if (fmts[fi] == FMT_U8) {
            assert(rbuf[0] >= 62 && rbuf[0] <= 66); /* ~64 for -0.5 */
        } else if (fmts[fi] == FMT_S16LE) {
            int16_t v = 0; memcpy(&v, rbuf, 2);
            assert(v < -16000 && v > -16800);
        } else if (fmts[fi] == FMT_S24_32LE) {
            uint32_t u = 0; memcpy(&u, rbuf, 4);
            assert((u & 0xFF000000U) == 0U);
        }
        stream_destroy(&c.streams[fch]);
    }

    free(c.out_buf);
    free(c.rec_tx_buf);
    close(fds[0]);
    close(fds[1]);
    rec_hub_reset();
    printf("[Microphone Peak Detect (1Hz/48kHz), Anti-Aliasing LPF & All 8 Formats] PASS\n");
}

static void test_microphone_backpressure_reopen_and_latency(void) {
    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 21);
    c.efd = 42; /* mock positive eventfd so wake_fd() counter exercises wakeup throttling */
    mock_hw_set(48000, 96, 1920, 384, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.force_input_ch = 1;
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_I16;

    rec_hub_reset();
    __atomic_store_n(&g_mic_state, 0, __ATOMIC_RELEASE);
    pa_mic_state_set_enabled(1);
    __atomic_store_n(&g_mic_preset_state, PA_MIC_PRESET_VOICE_COMM, __ATOMIC_RELEASE);
    __atomic_store_n(&g_source_state, PA_VOL_STATE_PACK(PA_VOL_NORM, 0), __ATOMIC_RELEASE);
    g_global_record_streams = 0;
    g_active_record_streams = 0;
    g_mock_now_ms = 50000ULL;

    struct pa_wr w;
    _Alignas(8) uint8_t rbuf[8192];
    uint32_t rchan = 0;

    /* 1. Unsupported HW format (PCM_I24_PACKED) is rejected instead of clobbered to I16 */
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_I24_PACKED;
    build_create_record_cmd(&w, 1, FMT_S16LE, 1, 48000, PA_INVALID_IDX, 960, 0, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    size_t rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    struct pa_rd rd = { rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_ERROR && tr_u32(&rd) == 1 && tr_u32(&rd) == ERR_INTERNAL);
    g_mock_hw.force_input_fmt = AAUDIO_FORMAT_PCM_I16;

    /* 2. Open fallback ladder: failing UNPROCESSED falls back to GENERIC, stereo/float tries LOW_LATENCY 1ch I16 first */
    pa_mic_preset_set(PA_MIC_PRESET_UNPROCESSED);
    g_mock_hw.fail_input_preset = AAUDIO_INPUT_PRESET_UNPROCESSED;
    g_mock_hw.open_log_count = 0;
    build_create_record_cmd(&w, 2, FMT_F32LE, 2, 48000, PA_INVALID_IDX, 3840, 0, 0, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 2);
    uint32_t fb_ch = tr_u32(&rd);
    AAudioStream *hw = rec_hub_get_hw_for_test();
    assert(hw != NULL && hw->preset == AAUDIO_INPUT_PRESET_GENERIC);
    /* Verify attempt #2 was (LOW_LATENCY, 1ch, PCM_I16) before dropping to NONE */
    assert(g_mock_hw.open_log_count >= 2 &&
           g_mock_hw.open_log[1].req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY &&
           g_mock_hw.open_log[1].req_ch == 1 &&
           g_mock_hw.open_log[1].req_fmt == AAUDIO_FORMAT_PCM_I16);
    stream_destroy(&c.streams[fb_ch]);
    g_mock_hw.fail_input_preset = 0;
    pa_mic_preset_set(PA_MIC_PRESET_VOICE_COMM);

    /* 3. Wakeup throttling + monotonic write_index across FLUSH + stalled client backpressure survival */
    uint32_t frag20 = ms_bytes(20, 48000, 2); /* 960 frames = 1920 bytes */
    build_create_record_cmd(&w, 3, FMT_S16LE, 1, 48000, PA_INVALID_IDX, frag20, 0, 0, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 3);
    uint32_t ch = tr_u32(&rd);
    hw = rec_hub_get_hw_for_test();
    assert(hw != NULL);

    /* Push 10 x 96-frame (2ms) bursts -> should wake efd only ONCE (at 960 frames), not 10x */
    int16_t burst96[96];
    memset(burst96, 0, sizeof(burst96));
    g_wake_count = 0;
    for (int i = 0; i < 10; i++) {
        assert(hw->data_cb(hw, hw->data_ud, burst96, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    }
    assert(g_wake_count == 1);

    /* Query latency -> record wi_before, then FLUSH, then query latency -> wi must NOT go backwards! */
    tw_init(&w, CMD_GET_RECORD_LATENCY, 4); tw_u32(&w, ch); tw_tv(&w, 1, 2);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 4);
    assert(tr_tag(&rd, 'U')); rd.pos += 8;
    assert(tr_tag(&rd, 'U')); rd.pos += 8;
    assert(tr_bool(&rd) == 1);
    uint32_t ts = 0, tu = 0; tr_tv(&rd, &ts, &tu); tr_tv(&rd, &ts, &tu);
    assert(tr_tag(&rd, 'r')); uint64_t wi_before = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(tr_tag(&rd, 'r')); uint64_t ri_before = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(wi_before == frag20 && ri_before == 0);

    tw_init(&w, CMD_FLUSH_RECORD_STREAM, 5); tw_u32(&w, ch);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    tw_init(&w, CMD_GET_RECORD_LATENCY, 6); tw_u32(&w, ch); tw_tv(&w, 1, 2);
    assert(dispatch_cmd(&c, &w) == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_REPLY && tr_u32(&rd) == 6);
    assert(tr_tag(&rd, 'U')); rd.pos += 8;
    assert(tr_tag(&rd, 'U')); rd.pos += 8;
    (void)tr_bool(&rd); tr_tv(&rd, &ts, &tu); tr_tv(&rd, &ts, &tu);
    assert(tr_tag(&rd, 'r')); uint64_t wi_after = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(tr_tag(&rd, 'r')); uint64_t ri_after = ((uint64_t)rd_be32(rd.p + rd.pos) << 32) | rd_be32(rd.p + rd.pos + 4); rd.pos += 8;
    assert(wi_after >= wi_before && ri_after == wi_before);

    /* Stalled client backpressure: pre-fill out_buf near limit and run 1000 overflow bursts -> must NOT disconnect! */
    c.out_cap = MAX_OUT_BUF;
    c.out_buf = realloc(c.out_buf, c.out_cap);
    assert(c.out_buf != NULL);
    c.out_off = 0;
    c.out_len = MAX_OUT_BUF - 16384U; /* exactly at 16 KB control headroom boundary */
    int16_t burst480[480];
    memset(burst480, 0, sizeof(burst480));
    for (int i = 0; i < 1000; i++) {
        assert(hw->data_cb(hw, hw->data_ud, burst480, 480) == AAUDIO_CALLBACK_RESULT_CONTINUE);
        assert(service_streams(&c) == 0);
    }
    /* Zero CMD_OVERFLOW spam: out_len stays completely untouched at 16 KB headroom! */
    assert(c.out_len == MAX_OUT_BUF - 16384U);
    assert(c.streams[ch].in_use && c.streams[ch].rec_slot->overflow_drops > 0);
    c.out_len = c.out_off = 0;
    drain_replies(fds[1]);

    /* 4. Error recovery backoff: transient openStream failure schedules retry instead of instant kill */
    g_mock_hw.fail_all_opens = 1;
    hw->err_cb(hw, hw->err_ud, AAUDIO_ERROR_DISCONNECTED);
    assert(service_streams(&c) == 0);
    assert(c.streams[ch].in_use); /* Survived transient openStream failure via backoff! */
    assert(rec_hub_next_reopen_ms() > g_mock_now_ms);

    /* Route settles -> backoff retry succeeds! */
    g_mock_hw.fail_all_opens = 0;
    g_mock_now_ms = rec_hub_next_reopen_ms() + 1ULL;
    assert(service_streams(&c) == 0);
    assert(c.streams[ch].in_use && rec_hub_get_hw_for_test() != NULL);
    drain_replies(fds[1]);

    /* Persistent openStream failure exhausts 6 retries and cleanly emits CMD_RECORD_STREAM_KILLED */
    g_mock_hw.fail_all_opens = 1;
    hw = rec_hub_get_hw_for_test();
    hw->err_cb(hw, hw->err_ud, AAUDIO_ERROR_DISCONNECTED);
    for (int step = 0; step < 10 && c.streams[ch].in_use; step++) {
        assert(service_streams(&c) == 0);
        uint64_t next_ms = rec_hub_next_reopen_ms();
        if (next_ms > g_mock_now_ms) g_mock_now_ms = next_ms + 1ULL;
    }
    assert(!c.streams[ch].in_use && g_active_record_streams == 0);
    rlen = read_one_frame(fds[1], &rchan, rbuf, sizeof(rbuf));
    rd = (struct pa_rd){ rbuf, rlen, 0, 1 };
    assert(tr_u32(&rd) == CMD_RECORD_STREAM_KILLED && tr_u32(&rd) == PA_INVALID_IDX && tr_u32(&rd) == ch);

    free(c.out_buf);
    free(c.rec_tx_buf);
    close(fds[0]);
    close(fds[1]);
    rec_hub_reset();
    printf("[Microphone Backpressure Survival, Wakeup Throttling, Monotonic Latency & Reopen Backoff] PASS\n");
}

int main(void) {
    test_tier1a_mmap_game();
    test_tier1b_mmap_media();
    test_tier2_fastmixer();
    test_tier3_bluetooth_a2dp();
    test_overflow_safety();
    test_resampler_prebuf_and_early_requests();
    test_open_hw_sizing_and_latency_init();
    test_bt_ratchet_and_commands_e2e();
    test_callback_partial_underrun_and_latency();
    test_open_hw_fallback_chain();
    test_error_backoff_and_kill();
    test_backoff_commands_and_stale_err_cb();
    test_host_gain_soft_ramp();
    test_active_stream_transitions();
    test_microphone_record_lifecycle_and_dsp();
    test_microphone_peak_detect_and_dsp_formats();
    test_microphone_backpressure_reopen_and_latency();
    printf("ALL pabridge_latency_test PASSED\n");
    return 0;
}
