/*
 * Host unit test for pabridge tiered low-latency buffer sizing, overflow safety,
 * Bluetooth A2DP reconnect ratchet regression, early_requests, resampling pad,
 * and AAudio callback / latency reporting accounting.
 */
#include "pabridge_priv.h"
#include <assert.h>

/* --- pabridge.c globals & helpers required by pa_audio.c / pa_cmd.c --- */
uint8_t g_cookie[PA_COOKIE_LEN];
uint32_t g_sink_vol = PA_VOL_NORM;
int g_sink_muted = 0;
int32_t g_sink_gain_q16 = 65536;
int g_global_streams = 0;
uint32_t g_server_cookie = 0x12345678U;

static int g_wake_count = 0;
void wake_fd(int efd) { (void)efd; g_wake_count++; }
static uint64_t g_mock_now_ms = 10000ULL;
uint64_t now_ms(void) { return g_mock_now_ms; }

/* --- Mock AAudio backend --- */
struct AAudioStreamBuilderStruct {
    int32_t req_device_id;
    aaudio_performance_mode_t req_perf;
    int32_t req_rate;
    int32_t req_ch;
    aaudio_format_t req_fmt;
    AAudioStream_dataCallback data_cb;
    void *data_ud;
    AAudioStream_errorCallback err_cb;
    void *err_ud;
};

struct AAudioStreamStruct {
    int32_t req_device_id;
    int32_t actual_device_id;
    int32_t post_start_device_id;
    int32_t req_rate;
    aaudio_performance_mode_t req_perf;
    int32_t rate;
    int32_t burst;
    int32_t cap;
    int32_t buf_frames;
    int32_t last_set_buf;
    aaudio_performance_mode_t perf;
    int mmap;
    aaudio_stream_state_t state;
    int64_t frames_written;
    int64_t frames_read;
    int32_t xruns;
    AAudioStream_dataCallback data_cb;
    void *data_ud;
    AAudioStream_errorCallback err_cb;
    void *err_ud;
};

struct mock_open_rec {
    int32_t req_dev;
    aaudio_performance_mode_t req_perf;
    int32_t req_rate;
    int succeeded;
    int32_t actual_dev;
};

static struct {
    int32_t rate;
    int32_t burst;
    int32_t cap;
    int32_t default_buf;
    aaudio_performance_mode_t granted_perf;
    int mmap;
    int fail_low_latency;
    int honor_req_perf;
    int32_t default_actual_dev;
    int32_t explicit_low_lat_actual_dev;
    int32_t explicit_none_actual_dev;
    int32_t post_start_actual_dev;
    int32_t fail_explicit_dev;
    int fail_explicit_none_native_rate;
    int fail_all_opens;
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
    g_mock_hw.honor_req_perf = 0;
    g_mock_hw.default_actual_dev = 0;
    g_mock_hw.explicit_low_lat_actual_dev = -1;
    g_mock_hw.explicit_none_actual_dev = -1;
    g_mock_hw.post_start_actual_dev = -1;
    g_mock_hw.fail_explicit_dev = 0;
    g_mock_hw.fail_explicit_none_native_rate = 0;
    g_mock_hw.fail_all_opens = 0;
    g_mock_hw.fire_err_cb_on_close = 0;
    g_mock_hw.close_count = 0;
    g_mock_hw.open_log_count = 0;
}

aaudio_result_t AAudio_createStreamBuilder(AAudioStreamBuilder **builder) {
    *builder = calloc(1, sizeof(AAudioStreamBuilder));
    return *builder ? AAUDIO_OK : AAUDIO_ERROR_INTERNAL;
}
void AAudioStreamBuilder_setDirection(AAudioStreamBuilder *b, aaudio_direction_t d) { (void)b; (void)d; }
void AAudioStreamBuilder_setDeviceId(AAudioStreamBuilder *b, int32_t deviceId) { b->req_device_id = deviceId; }
void AAudioStreamBuilder_setSharingMode(AAudioStreamBuilder *b, aaudio_sharing_mode_t m) { (void)b; (void)m; }
void AAudioStreamBuilder_setPerformanceMode(AAudioStreamBuilder *b, aaudio_performance_mode_t m) { b->req_perf = m; }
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
    if (g_mock_hw.fail_explicit_dev > 0 && b->req_device_id == g_mock_hw.fail_explicit_dev) fail = 1;
    if (g_mock_hw.fail_explicit_none_native_rate &&
        b->req_device_id > 0 && b->req_perf == AAUDIO_PERFORMANCE_MODE_NONE && b->req_rate == 0) {
        fail = 1;
    }

    int32_t actual_dev = g_mock_hw.default_actual_dev;
    if (b->req_device_id > 0) {
        if (b->req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) {
            actual_dev = (g_mock_hw.explicit_low_lat_actual_dev >= 0)
                ? g_mock_hw.explicit_low_lat_actual_dev : b->req_device_id;
        } else {
            actual_dev = (g_mock_hw.explicit_none_actual_dev >= 0)
                ? g_mock_hw.explicit_none_actual_dev : b->req_device_id;
        }
    }

    if (g_mock_hw.open_log_count < 32) {
        struct mock_open_rec *rec = &g_mock_hw.open_log[g_mock_hw.open_log_count++];
        rec->req_dev = b->req_device_id;
        rec->req_perf = b->req_perf;
        rec->req_rate = b->req_rate;
        rec->succeeded = fail ? 0 : 1;
        rec->actual_dev = fail ? 0 : actual_dev;
    }
    if (fail) return AAUDIO_ERROR_INTERNAL;

    AAudioStream *hw = calloc(1, sizeof(*hw));
    if (!hw) return AAUDIO_ERROR_INTERNAL;
    hw->req_device_id = b->req_device_id;
    hw->actual_device_id = actual_dev;
    hw->post_start_device_id = g_mock_hw.post_start_actual_dev;
    hw->req_rate = b->req_rate;
    hw->req_perf = b->req_perf;
    hw->rate = g_mock_hw.rate;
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
    if (hw->post_start_device_id >= 0) {
        hw->actual_device_id = hw->post_start_device_id;
    }
    return AAUDIO_OK;
}
aaudio_result_t AAudioStream_requestPause(AAudioStream *hw) { hw->state = AAUDIO_STREAM_STATE_PAUSED; return AAUDIO_OK; }
aaudio_result_t AAudioStream_requestFlush(AAudioStream *hw) { hw->state = AAUDIO_STREAM_STATE_FLUSHED; return AAUDIO_OK; }
aaudio_result_t AAudioStream_waitForStateChange(AAudioStream *hw, aaudio_stream_state_t in,
                                                aaudio_stream_state_t *next, int64_t timeout) {
    (void)in; (void)timeout;
    if (next) *next = hw->state;
    return AAUDIO_OK;
}
aaudio_stream_state_t AAudioStream_getState(AAudioStream *hw) { return hw->state; }
int32_t AAudioStream_getDeviceId(AAudioStream *hw) { return hw ? hw->actual_device_id : 0; }
int32_t AAudioStream_getSampleRate(AAudioStream *hw) { return hw->rate; }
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

/* --- Routing & Snapshot Unit Tests --- */

static uint32_t snap_actual_dev(uint64_t snap) { return (uint32_t)(snap & 0xFFFFFFFFULL); }
static uint32_t snap_active(uint64_t snap)     { return (uint32_t)((snap >> 32) & 0xFFULL); }
static uint32_t snap_mismatch(uint64_t snap)   { return (uint32_t)((snap >> 40) & 0xFFULL); }
static uint32_t snap_fallback(uint64_t snap)   { return (uint32_t)((snap >> 48) & 0xFFULL); }
static uint32_t snap_flags(uint64_t snap)      { return (uint32_t)((snap >> 56) & 0xFFULL); }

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

static void test_route_auto_mode(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(-5); /* negative normalizes to 0 */
    assert(pa_audio_get_output_device_id() == 0);
    assert(pa_audio_set_output_device_id(0) == 0); /* unchanged */

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.default_actual_dev = 2;

    struct pa_stream s = make_stream(48000, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 1);
    assert(g_mock_hw.open_log[0].req_dev == AAUDIO_UNSPECIFIED);
    assert(g_mock_hw.open_log[0].req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    assert(g_mock_hw.open_log[0].req_rate == 0);
    assert(s.hw_req_device_id == 0);
    assert(s.hw_actual_device_id == 2);
    assert(s.hw_fell_back == 0);

    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 0U);
    assert(snap_fallback(snap) == 0U);
    assert(snap_flags(snap) == 0U);

    stream_close_hw(&s);
    assert(pa_audio_get_route_snapshot() == 0ULL);
    printf("[Route 1: Auto mode] PASS\n");
}

static void test_route_explicit_low_latency_match(void) {
    g_mock_now_ms = 10000ULL;
    assert(pa_audio_set_output_device_id(2) == 1);
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.explicit_low_lat_actual_dev = 2;

    struct pa_stream s = make_stream(48000, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 1);
    assert(g_mock_hw.close_count == 0);
    assert(g_mock_hw.open_log[0].req_dev == 2);
    assert(g_mock_hw.open_log[0].req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    assert(s.hw_perf_mode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    assert(s.hw_mmap == 1);
    assert(s.hw_actual_device_id == 2);
    assert(s.hw_fell_back == 0);

    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 0U);
    assert(snap_fallback(snap) == 0U);
    assert(snap_flags(snap) == 0U);

    stream_close_hw(&s);
    pa_audio_set_output_device_id(0);
    printf("[Route 2: Explicit LOW_LATENCY match] PASS\n");
}

static void test_route_explicit_low_latency_mismatch_retries_none(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.explicit_low_lat_actual_dev = 9; /* MMAP/FastMixer ignored setDeviceId(2) -> HDMI(9) */
    g_mock_hw.explicit_none_actual_dev = 2;    /* NONE honors setDeviceId(2) */

    struct pa_stream s = make_stream(44100, 0, 0, 0, 0, 0, 1, 0);
    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 2);
    assert(g_mock_hw.close_count == 1);
    assert(g_mock_hw.open_log[0].req_dev == 2);
    assert(g_mock_hw.open_log[0].req_perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    assert(g_mock_hw.open_log[0].req_rate == 0);
    assert(g_mock_hw.open_log[1].req_dev == 2);
    assert(g_mock_hw.open_log[1].req_perf == AAUDIO_PERFORMANCE_MODE_NONE);
    assert(g_mock_hw.open_log[1].req_rate == 0); /* native sample rate! */
    assert(s.hw_perf_mode == AAUDIO_PERFORMANCE_MODE_NONE);
    assert(s.hw_actual_device_id == 2);
    assert(s.hw_fell_back == 0);

    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 0U);
    assert(snap_fallback(snap) == 0U);
    stream_close_hw(&s);

    /* Attempt 1b: if NONE native rate fails, retries NONE with spec.rate */
    mock_hw_set(44100, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.explicit_low_lat_actual_dev = 9;
    g_mock_hw.explicit_none_actual_dev = 2;
    g_mock_hw.fail_explicit_none_native_rate = 1;
    assert(stream_open_hw(&s) == 0);
    assert(g_mock_hw.open_log_count == 3);
    assert(g_mock_hw.open_log[1].req_perf == AAUDIO_PERFORMANCE_MODE_NONE);
    assert(g_mock_hw.open_log[1].req_rate == 0);
    assert(g_mock_hw.open_log[1].succeeded == 0);
    assert(g_mock_hw.open_log[2].req_perf == AAUDIO_PERFORMANCE_MODE_NONE);
    assert(g_mock_hw.open_log[2].req_rate == 44100);
    assert(g_mock_hw.open_log[2].succeeded == 1);
    assert(s.hw_actual_device_id == 2);
    assert(s.hw_fell_back == 0);

    stream_close_hw(&s);
    pa_audio_set_output_device_id(0);
    printf("[Route 3: Explicit LOW_LATENCY wrong device -> NONE native rate] PASS\n");
}

static void test_route_explicit_persistent_oem_override(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 10);

    mock_hw_set(48000, 480, 1920, 960, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.explicit_low_lat_actual_dev = 9; /* OEM forces HDMI(9) on LOW_LATENCY */
    g_mock_hw.explicit_none_actual_dev = 9;    /* OEM ALSO forces HDMI(9) on NONE */

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(40, 48000, 4), 0U, PA_INVALID_IDX, 0, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    struct pa_stream *s = &c.streams[0];
    assert(s->in_use && s->hw != NULL);
    assert(g_mock_hw.open_log_count == 2);
    assert(s->hw_req_device_id == 2);
    assert(s->hw_actual_device_id == 9);
    assert(s->hw_fell_back == 0);
    assert(s->need_reopen == 0);

    /* Calling service_streams repeatedly must NOT reopen on mismatch! */
    for (int i = 0; i < 5; i++) {
        g_mock_now_ms += 100ULL;
        assert(service_streams(&c) == 0);
        drain_replies(fds[1]);
    }
    assert(g_mock_hw.open_log_count == 2);
    assert(s->in_use && s->hw != NULL);

    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 9U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 1U);
    assert(snap_fallback(snap) == 0U);
    assert(snap_flags(snap) == 0U);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 4: Persistent OEM override keeps playing + reports mismatch] PASS\n");
}

static void test_route_explicit_open_failure_fallback(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(5);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 11);

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.fail_explicit_dev = 5;   /* unplugged device 5 fails all explicit attempts */
    g_mock_hw.default_actual_dev = 2;  /* fallback default opens Speaker(2) */

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    struct pa_stream *s = &c.streams[0];
    assert(s->in_use && s->hw != NULL);
    /* 3 failed explicit attempts (LOW_LATENCY/0, NONE/0, NONE/48000) + 1 successful default attempt */
    assert(g_mock_hw.open_log_count == 4);
    assert(g_mock_hw.open_log[0].req_dev == 5 && !g_mock_hw.open_log[0].succeeded);
    assert(g_mock_hw.open_log[1].req_dev == 5 && !g_mock_hw.open_log[1].succeeded);
    assert(g_mock_hw.open_log[2].req_dev == 5 && !g_mock_hw.open_log[2].succeeded);
    assert(g_mock_hw.open_log[3].req_dev == AAUDIO_UNSPECIFIED && g_mock_hw.open_log[3].succeeded);
    assert(s->hw_req_device_id == 5);
    assert(s->hw_actual_device_id == 2);
    assert(s->hw_fell_back == 1);

    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 0U); /* fallback must NOT double-count as mismatch */
    assert(snap_fallback(snap) == 1U);
    assert(snap_flags(snap) == 0U);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 5: Explicit open failure -> fallback to default] PASS\n");
}

static void test_route_post_start_verification(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 12);

    /* Subcase A: openStream returns actual=0, first callback reveals OEM override actual=9 != req=2 */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 0;

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    struct pa_stream *s = &c.streams[0];
    assert(s->hw_started == 1);
    assert(s->hw_actual_device_id == 0);
    assert(s->hw_verified_post_start == 0);
    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 0U);
    assert(snap_mismatch(snap) == 0U);

    /* Simulate AudioTrack::updateRoutedDeviceId_l() updating device to 9 when audio starts flowing */
    s->hw->actual_device_id = 9;
    uint8_t pcm[96 * 4];
    memset(pcm, 0x12, sizeof(pcm));
    push_frames(s, pcm, 96);
    uint8_t out_buf[96 * 4];
    assert(s->hw->data_cb(s->hw, s->hw->data_ud, out_buf, 96) == AAUDIO_CALLBACK_RESULT_CONTINUE);
    assert(__atomic_load_n(&s->notify_started, __ATOMIC_ACQUIRE) == 1);

    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(g_mock_hw.open_log_count == 1); /* MUST NOT reopen! */
    assert(s->hw_actual_device_id == 9);
    assert(s->hw_verified_post_start == 1);
    assert(s->need_reopen == 0);
    snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 9U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 1U);
    assert(snap_fallback(snap) == 0U);

    /* Subcase B: elapsed >= 50ms check (no notify_started) */
    s->hw_actual_device_id = 0;
    s->hw_verified_post_start = 0;
    s->hw_opened_at_ms = g_mock_now_ms;
    s->hw_started_at_ms = g_mock_now_ms;
    s->hw->actual_device_id = 9;
    g_mock_now_ms += 40ULL;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_verified_post_start == 0);
    g_mock_now_ms += 10ULL; /* +50ms total */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_actual_device_id == 9);
    assert(s->hw_verified_post_start == 1);
    assert(g_mock_hw.open_log_count == 1);

    /* Subcase C: requestStart() immediately reveals actual=9 */
    stream_destroy(s);
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 0;
    g_mock_hw.post_start_actual_dev = 9;
    build_create_stream_cmd(&w, 2, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    s = &c.streams[0];
    assert(s->hw_started == 1);
    assert(s->hw_actual_device_id == 9);
    assert(s->hw_verified_post_start == 0); /* still pending final service_streams verify */
    snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 9U);
    assert(snap_mismatch(snap) == 1U);

    /* Subcase D: getDeviceId() remains 0 -> stops polling after >= 250ms */
    s->hw->actual_device_id = 0;
    s->hw_actual_device_id = 0;
    s->hw_opened_at_ms = g_mock_now_ms;
    s->hw_started_at_ms = g_mock_now_ms;
    g_mock_now_ms += 100ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw_verified_post_start == 0);
    g_mock_now_ms += 150ULL; /* +250ms */
    assert(service_streams(&c) == 0);
    assert(s->hw_verified_post_start == 1);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 6: Post-start verification (requestStart / first cb / 50ms / 250ms cap)] PASS\n");
}

static void test_route_live_hotswitch_and_ring_preservation(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 13);

    /* Start on Speaker(2) with MMAP LOW_LATENCY 2ms burst */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 2;

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(15, 48000, 4),
                            PA_INVALID_IDX, PA_INVALID_IDX, 1, 1);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    struct pa_stream *s = &c.streams[0];
    uint32_t orig_tl = s->tlength;
    uint32_t orig_mr = s->minreq;
    uint32_t orig_pb = s->prebuf;
    assert(orig_tl == ms_bytes(12, 48000, 4));

    /* Fill ring with known PCM pattern and simulate partial consumption */
    int16_t pcm[200 * 2];
    for (int i = 0; i < 400; i++) pcm[i] = (int16_t)(1000 + i);
    push_frames(s, (const uint8_t *)pcm, 200);
    s->rpos_frames = 50;

    /* No-op idempotence when setting the same device ID */
    uint32_t gen0 = pa_audio_get_route_gen();
    assert(pa_audio_set_output_device_id(2) == 0);
    assert(pa_audio_get_route_gen() == gen0);

    /* Live switch Speaker(2) -> BT A2DP(7) */
    mock_hw_set(48000, 960, 3840, 1920, AAUDIO_PERFORMANCE_MODE_NONE, 0);
    g_mock_hw.explicit_low_lat_actual_dev = 7;
    assert(pa_audio_set_output_device_id(7) == 1);
    assert(pa_audio_get_route_gen() == gen0 + 1U);

    /* Before service_streams runs, REOPEN_PENDING flag MUST be set */
    uint64_t pending_snap = pa_audio_get_route_snapshot();
    assert((snap_flags(pending_snap) & PA_ROUTE_FLAG_REOPEN_PENDING) != 0U);

    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_req_device_id == 7);
    assert(s->hw_actual_device_id == 7);
    assert(s->hw_route_gen == gen0 + 1U);
    assert(s->tlength == ms_bytes(80, 48000, 4));
    assert(s->wpos_frames == 200ULL && s->rpos_frames == 50ULL);
    uint64_t bt_snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(bt_snap) == 7U);
    assert(snap_active(bt_snap) == 1U);
    assert(snap_mismatch(bt_snap) == 0U);
    assert(snap_fallback(bt_snap) == 0U);
    assert(snap_flags(bt_snap) == 0U);

    /* Live switch BT A2DP(7) -> Speaker(2): restores original low latency with zero ratchet & ring intact */
    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 2;
    assert(pa_audio_set_output_device_id(2) == 1);
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_actual_device_id == 2);
    assert(s->tlength == orig_tl);
    assert(s->minreq == orig_mr);
    assert(s->prebuf == orig_pb);
    assert(s->hw_latency_us == 6000ULL);
    assert(s->wpos_frames == 200ULL && s->rpos_frames == 50ULL);
    const int16_t *ring_s16 = (const int16_t *)(s->ring + (50ULL & (s->ring_cap_frames - 1ULL)) * s->frame_out);
    assert(ring_s16[0] == (int16_t)(1000 + 100) && ring_s16[1] == (int16_t)(1000 + 101));

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 7: Live hot-switch Speaker <-> BT A2DP, idempotence & ring preserved] PASS\n");
}

static void test_route_error_backoff_fallback_and_kill(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(5);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 14);

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 5;
    g_mock_hw.default_actual_dev = 2;

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];
    assert(s->hw_req_device_id == 5 && s->hw_actual_device_id == 5 && s->hw_fell_back == 0);

    /* Err #1 & #2: immediate reopen (0ms backoff) still allowing explicit device 5 */
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 1U && s->hw != NULL && s->next_reopen_ms == 0ULL);
    assert(s->hw->req_device_id == 5 && s->hw_fell_back == 0);

    g_mock_now_ms += 10ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 2U && s->hw != NULL && s->next_reopen_ms == 0ULL);
    assert(s->hw->req_device_id == 5 && s->hw_fell_back == 0);

    /* Err #3: enters 50ms backoff, quiesces hw, sets REOPEN_PENDING */
    g_mock_now_ms += 10ULL; /* 10020 */
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 3U && s->hw == NULL && s->next_reopen_ms == 10070ULL);
    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_active(snap) == 1U);
    assert((snap_flags(snap) & PA_ROUTE_FLAG_REOPEN_PENDING) != 0U);

    /* Before backoff deadline -> remains closed */
    g_mock_now_ms = 10069ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw == NULL);

    /* At backoff deadline -> reopens with allow_explicit=0 (fallback to System Default!) */
    g_mock_now_ms = 10070ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL && s->next_reopen_ms == 0ULL);
    assert(s->hw->req_device_id == AAUDIO_UNSPECIFIED);
    assert(s->hw_req_device_id == 5 && s->hw_actual_device_id == 2 && s->hw_fell_back == 1);
    snap = pa_audio_get_route_snapshot();
    assert(snap_mismatch(snap) == 0U && snap_fallback(snap) == 1U && snap_actual_dev(snap) == 2U && snap_flags(snap) == 0U);

    /* Err #4: 150ms backoff */
    g_mock_now_ms = 10080ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 4U && s->hw == NULL && s->next_reopen_ms == 10230ULL);
    g_mock_now_ms = 10230ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL && s->hw->req_device_id == AAUDIO_UNSPECIFIED && s->hw_fell_back == 1);

    /* Err #5: 400ms backoff */
    g_mock_now_ms = 10240ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->consec_err_reopens == 5U && s->hw == NULL && s->next_reopen_ms == 10640ULL);
    g_mock_now_ms = 10640ULL;
    assert(service_streams(&c) == 0);
    assert(s->hw != NULL && s->hw->req_device_id == AAUDIO_UNSPECIFIED);

    /* Err #6: >= 6 cap -> stream killed cleanly with CMD_PLAYBACK_STREAM_KILLED */
    drain_replies(fds[1]);
    g_mock_now_ms = 10650ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->in_use == 0 && s->hw == NULL);
    assert(pa_audio_get_route_snapshot() == 0ULL);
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
    assert(s->consec_err_reopens == 1U); /* reset then incremented to 1! */
    assert(s->hw != NULL && s->hw->req_device_id == 5 && s->hw_fell_back == 0);

    /* Destroy during backoff MUST clear route slot cleanly (no leaked slot) */
    g_mock_now_ms += 10ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    g_mock_now_ms += 10ULL;
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    assert(service_streams(&c) == 0);
    assert(s->hw == NULL && (snap_flags(pa_audio_get_route_snapshot()) & PA_ROUTE_FLAG_REOPEN_PENDING) != 0U);
    stream_destroy(s);
    assert(pa_audio_get_route_snapshot() == 0ULL);

    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 8: Error disconnect backoff, fallback, kill cap & healthy reset] PASS\n");
}

static void test_route_multi_stream_snapshot(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 15);

    /* Stream 0: matches req_dev=2 */
    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 2;
    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    /* Stream 1: overridden to HDMI(9) */
    mock_hw_set(48000, 480, 1920, 960, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.honor_req_perf = 1;
    g_mock_hw.explicit_low_lat_actual_dev = 9;
    g_mock_hw.explicit_none_actual_dev = 9;
    build_create_stream_cmd(&w, 2, 48000, PA_INVALID_IDX, ms_bytes(40, 48000, 4), 0U, PA_INVALID_IDX, 0, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);

    /* Snapshot must report active=2, mismatch=1, MIXED_ACTUAL, and prefer overridden actual=9 */
    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 9U);
    assert(snap_active(snap) == 2U);
    assert(snap_mismatch(snap) == 1U);
    assert(snap_fallback(snap) == 0U);
    assert(snap_flags(snap) == PA_ROUTE_FLAG_MIXED_ACTUAL);

    /* Changing output device without servicing sets REOPEN_PENDING alongside MIXED_ACTUAL */
    assert(pa_audio_set_output_device_id(7) == 1);
    snap = pa_audio_get_route_snapshot();
    assert(snap_flags(snap) == (PA_ROUTE_FLAG_MIXED_ACTUAL | PA_ROUTE_FLAG_REOPEN_PENDING));

    /* Destroy Stream 1 -> clears MIXED_ACTUAL, leaves Stream 0 with actual=2 */
    stream_destroy(&c.streams[1]);
    snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U);
    assert(snap_active(snap) == 1U);
    assert(snap_mismatch(snap) == 0U);
    assert(snap_flags(snap) == PA_ROUTE_FLAG_REOPEN_PENDING);

    /* Destroy Stream 0 -> completely empty snapshot */
    stream_destroy(&c.streams[0]);
    assert(pa_audio_get_route_snapshot() == 0ULL);

    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 9: Multi-stream snapshot (MIXED_ACTUAL, REOPEN_PENDING, destroy cleanup)] PASS\n");
}

static void test_route_corked_delayed_start_post_verify(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(2);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 16);

    mock_hw_set(48000, 96, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 0;

    /* Create stream initially corked=1 */
    struct pa_wr w;
    build_create_stream_cmd_ex(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4),
                               0U, PA_INVALID_IDX, 1, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];
    assert(s->hw != NULL && s->hw_started == 0 && s->hw_started_at_ms == 0ULL);
    assert(s->hw_verified_post_start == 0);

    /* Wait 5 seconds while corked -> must NOT prematurely verify */
    g_mock_now_ms += 5000ULL; /* 15000 */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_started == 0 && s->hw_verified_post_start == 0);

    /* Uncork at t=15000 -> hw_started_at_ms must anchor at 15000, NOT hw_opened_at_ms (10000) */
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 2);
    tw_u32(&w, s->channel);
    tw_bool(&w, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(s->hw_started == 1 && s->hw_started_at_ms == 15000ULL);
    assert(s->hw_verified_post_start == 0);

    /* Immediately after uncork (0ms post-start, 5000ms post-open): MUST NOT mark verified yet! */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_verified_post_start == 0);

    /* +40ms post-start: still waiting for 50ms window */
    g_mock_now_ms += 40ULL; /* 15040 */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_verified_post_start == 0);

    /* +100ms post-start while live_id still 0: checked, but <250ms post-start so stays unverified */
    g_mock_now_ms += 60ULL; /* 15100 */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_verified_post_start == 0);

    /* Now AudioTrack updates routed device to 9 at +120ms post-start -> MUST detect mismatch! */
    s->hw->actual_device_id = 9;
    g_mock_now_ms += 20ULL; /* 15120 */
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw_actual_device_id == 9);
    assert(s->hw_verified_post_start == 1);
    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 9U && snap_mismatch(snap) == 1U && snap_fallback(snap) == 0U);

    /* Verify 250ms post-start cap when live_id remains 0 on a second delayed-uncork stream */
    stream_destroy(s);
    g_mock_now_ms = 20000ULL;
    build_create_stream_cmd_ex(&w, 3, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4),
                               0U, PA_INVALID_IDX, 1, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    s = &c.streams[0];
    g_mock_now_ms += 4000ULL; /* 24000 */
    tw_init(&w, CMD_CORK_PLAYBACK_STREAM, 4);
    tw_u32(&w, s->channel);
    tw_bool(&w, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    g_mock_now_ms += 249ULL; /* +249ms post-start */
    assert(service_streams(&c) == 0);
    assert(s->hw_verified_post_start == 0);
    g_mock_now_ms += 1ULL; /* +250ms post-start */
    assert(service_streams(&c) == 0);
    assert(s->hw_verified_post_start == 1);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 10: Corked delayed-start post-verification anchored to hw_started_at_ms] PASS\n");
}

static void test_route_backoff_commands_and_stale_err_cb(void) {
    g_mock_now_ms = 10000ULL;
    pa_audio_set_output_device_id(5);

    int fds[2];
    struct pa_client c;
    init_test_client(&c, fds, 17);

    mock_hw_set(48000, 192, 1920, 768, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 1);
    g_mock_hw.explicit_low_lat_actual_dev = 5;
    g_mock_hw.default_actual_dev = 2;

    struct pa_wr w;
    build_create_stream_cmd(&w, 1, 48000, PA_INVALID_IDX, ms_bytes(20, 48000, 4), 0U, PA_INVALID_IDX, 1, 0);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    struct pa_stream *s = &c.streams[0];

    /* 1. Stale aaudio_err_cb firing during AAudioStream_close on route change must NOT trigger spurious reopen */
    g_mock_hw.fire_err_cb_on_close = 1;
    assert(pa_audio_set_output_device_id(7) == 1);
    g_mock_hw.explicit_low_lat_actual_dev = 7;
    int opens_before = g_mock_hw.open_log_count;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(g_mock_hw.open_log_count == opens_before + 1);
    assert(__atomic_load_n(&s->need_reopen, __ATOMIC_ACQUIRE) == 0);
    assert(service_streams(&c) == 0);
    assert(g_mock_hw.open_log_count == opens_before + 1); /* NO spurious second reopen! */

    /* 2. Drive into err #3 backoff (50ms) WITH stale err_cb firing during close -> must keep backoff intact */
    pa_audio_set_output_device_id(5);
    g_mock_hw.explicit_low_lat_actual_dev = 5;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);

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

    /* 3. Commands arriving during error-backoff (hw == NULL, next_reopen_ms > 0) must not crash or break backoff */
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
    /* Sample rate update during backoff: must preserve backoff & route slot and apply rate on reopen */
    tw_init(&w, CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE, 14);
    tw_u32(&w, s->channel);
    tw_u32(&w, 44100);
    assert(dispatch_cmd(&c, &w) == 0);
    drain_replies(fds[1]);
    assert(s->hw == NULL && s->next_reopen_ms == saved_reopen_ms && s->spec.rate == 44100U);
    uint64_t snap = pa_audio_get_route_snapshot();
    assert(snap_active(snap) == 1U && (snap_flags(snap) & PA_ROUTE_FLAG_REOPEN_PENDING) != 0U);

    /* When backoff deadline arrives, stream reopens at new rate (44100) on fallback default (2) */
    g_mock_now_ms = saved_reopen_ms;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw != NULL && s->spec.rate == 44100U && s->hw_fell_back == 1U);
    snap = pa_audio_get_route_snapshot();
    assert(snap_actual_dev(snap) == 2U && snap_fallback(snap) == 1U && snap_mismatch(snap) == 0U);

    /* 4. Open failure during CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE must schedule recovery (no zombie) */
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
    snap = pa_audio_get_route_snapshot();
    assert(snap_active(snap) == 1U && (snap_flags(snap) & PA_ROUTE_FLAG_REOPEN_PENDING) != 0U);

    g_mock_hw.fail_all_opens = 0;
    assert(service_streams(&c) == 0);
    drain_replies(fds[1]);
    assert(s->hw != NULL && s->spec.rate == 96000U);

    stream_destroy(s);
    free(c.out_buf);
    close(fds[0]);
    close(fds[1]);
    pa_audio_set_output_device_id(0);
    printf("[Route 11: Backoff commands, rate-change recovery & stale err_cb race] PASS\n");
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
    test_route_auto_mode();
    test_route_explicit_low_latency_match();
    test_route_explicit_low_latency_mismatch_retries_none();
    test_route_explicit_persistent_oem_override();
    test_route_explicit_open_failure_fallback();
    test_route_post_start_verification();
    test_route_live_hotswitch_and_ring_preservation();
    test_route_error_backoff_fallback_and_kill();
    test_route_multi_stream_snapshot();
    test_route_corked_delayed_start_post_verify();
    test_route_backoff_commands_and_stale_err_cb();
    printf("ALL pabridge_latency_test PASSED\n");
    return 0;
}
