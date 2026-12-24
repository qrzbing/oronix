/*
 * Android AAudio stream lifecycle, MMAP probe, and automatic system-route recovery.
 */
#include "pabridge_priv.h"

#ifndef PABRIDGE_HOST_TEST
typedef bool (*aaudio_is_mmap_fn)(AAudioStream *);
static pthread_once_t g_aaudio_mmap_once = PTHREAD_ONCE_INIT;
static aaudio_is_mmap_fn g_aaudio_is_mmap_fn = NULL;

static void resolve_aaudio_mmap_once(void) {
    g_aaudio_is_mmap_fn = (aaudio_is_mmap_fn)dlsym(RTLD_DEFAULT, "AAudioStream_isMMapUsed");
}
#endif

static int check_aaudio_mmap(AAudioStream *hw) {
#ifdef PABRIDGE_HOST_TEST
    return hw ? aaudio_test_is_mmap(hw) : -1;
#else
    pthread_once(&g_aaudio_mmap_once, resolve_aaudio_mmap_once);
    return (g_aaudio_is_mmap_fn && hw) ? (g_aaudio_is_mmap_fn(hw) ? 1 : 0) : -1;
#endif
}

static void aaudio_err_cb(AAudioStream *hw, void *ud, aaudio_result_t err) {
    (void)hw;
    struct pa_stream *s = (struct pa_stream *)ud;
    LOGW("AAudio error %d (%s) on si=%u", (int)err, AAudio_convertResultToText(err), s->si_idx);
    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
    wake_fd(s->client->efd);
}

void stream_close_hw(struct pa_stream *s) {
    s->hw_started = 0;
    if (!s->hw) return;
    AAudioStream *hw = s->hw;
    s->hw = NULL;
    AAudioStream_close(hw);
    /* Discard any stale error callback queued on the closed stream before reopen/backoff. */
    __atomic_store_n(&s->need_reopen, 0, __ATOMIC_RELEASE);
}

static AAudioStream *try_open_once(struct pa_stream *s, aaudio_performance_mode_t perf_mode,
                                   int32_t req_rate, aaudio_result_t *out_res) {
    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK || !b) {
        if (out_res) *out_res = (r != AAUDIO_OK) ? r : AAUDIO_ERROR_INTERNAL;
        return NULL;
    }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(b, perf_mode);
    if (req_rate > 0) {
        AAudioStreamBuilder_setSampleRate(b, req_rate);
    }
    AAudioStreamBuilder_setChannelCount(b, (int32_t)s->spec.ch);
    AAudioStreamBuilder_setFormat(b, s->out_fmt);
    AAudioStreamBuilder_setDataCallback(b, aaudio_data_cb, s);
    AAudioStreamBuilder_setErrorCallback(b, aaudio_err_cb, s);
    AAudioStream *hw = NULL;
    r = AAudioStreamBuilder_openStream(b, &hw);
    AAudioStreamBuilder_delete(b);
    if (out_res) *out_res = r;
    if (r != AAUDIO_OK) return NULL;
    return hw;
}

int stream_open_hw(struct pa_stream *s) {
    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;
    /* Follow Android's default media output: prefer LOW_LATENCY at native rate,
     * then fall back to NONE at native rate and finally at the stream's sample rate. */
    AAudioStream *hw = try_open_once(s, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, &r);
    if (!hw) {
        hw = try_open_once(s, AAUDIO_PERFORMANCE_MODE_NONE, 0, &r);
    }
    if (!hw) {
        hw = try_open_once(s, AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)s->spec.rate, &r);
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
    int mmap = check_aaudio_mmap(hw);
    if (perf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY && burst > 0) {
        /* MMAP + adjust_latency uses 2 bursts on >=4ms bursts; keep 3 bursts on <4ms bursts or non-MMAP/media. */
        int32_t mult = (mmap == 1 && s->adjust_latency && burst >= hrate / 250)
            ? 2
            : ((burst <= hrate / 100) ? 3 : 2);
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
    s->hw_mmap = mmap;
    uint64_t init_lat_us = s->hw_rate ? (uint64_t)s->hw_buf_frames * 1000000ULL / s->hw_rate : 0ULL;
    if (init_lat_us > 500000ULL) init_lat_us = 500000ULL;
    __atomic_store_n(&s->hw_latency_us, init_lat_us, __ATOMIC_RELAXED);
    s->rs_step = (((uint64_t)s->spec.rate << 32) + (s->hw_rate / 2U)) / s->hw_rate;
    s->rs_frac = 0;
    s->rs_primed = 0;
    s->need_fade_in = 1;
    memset(s->last_out, 0, sizeof(s->last_out));
    sync_host_gain_silent(s);

    uint32_t cap_tail = s->hw_rate / 10; /* cap extra drain flush silence at 100 ms */
    s->drain_tail_frames = (s->hw_buf_frames < cap_tail) ? s->hw_buf_frames : cap_tail;
    s->hw = hw;
    s->hw_started = 0;
    s->hw_opened_at_ms = now_ms();
    s->next_reopen_ms = 0;
    return 0;
}

static aaudio_input_preset_t map_input_preset(int preset) {
    switch (preset) {
    case PA_MIC_PRESET_GENERIC:     return AAUDIO_INPUT_PRESET_GENERIC;
    case PA_MIC_PRESET_UNPROCESSED: return AAUDIO_INPUT_PRESET_UNPROCESSED;
    case PA_MIC_PRESET_VOICE_COMM:
    default:                        return AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION;
    }
}

static AAudioStream *try_open_record_once(struct pa_stream *s, aaudio_performance_mode_t perf_mode,
                                          int32_t req_rate, int32_t req_ch, aaudio_format_t req_fmt,
                                          aaudio_input_preset_t preset, aaudio_result_t *out_res) {
    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK || !b) {
        if (out_res) *out_res = (r != AAUDIO_OK) ? r : AAUDIO_ERROR_INTERNAL;
        return NULL;
    }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_INPUT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(b, perf_mode);
    AAudioStreamBuilder_setInputPreset(b, preset);
    if (req_rate > 0) {
        AAudioStreamBuilder_setSampleRate(b, req_rate);
    }
    AAudioStreamBuilder_setChannelCount(b, req_ch);
    AAudioStreamBuilder_setFormat(b, req_fmt);
    AAudioStreamBuilder_setDataCallback(b, aaudio_rec_data_cb, s);
    AAudioStreamBuilder_setErrorCallback(b, aaudio_err_cb, s);
    AAudioStream *hw = NULL;
    r = AAudioStreamBuilder_openStream(b, &hw);
    AAudioStreamBuilder_delete(b);
    if (out_res) *out_res = r;
    if (r != AAUDIO_OK) return NULL;
    return hw;
}

int stream_open_record_hw(struct pa_stream *s) {
    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;
    int preset_idx = __atomic_load_n(&g_mic_preset, __ATOMIC_ACQUIRE);
    uint32_t preset_gen = __atomic_load_n(&g_mic_preset_gen, __ATOMIC_ACQUIRE);
    aaudio_input_preset_t preset = map_input_preset(preset_idx);
    int32_t want_ch = (s->spec.ch >= 2) ? 2 : 1;
    aaudio_format_t want_fmt = (s->out_fmt == AAUDIO_FORMAT_PCM_FLOAT)
        ? AAUDIO_FORMAT_PCM_FLOAT : AAUDIO_FORMAT_PCM_I16;

    AAudioStream *hw = try_open_record_once(s, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, want_ch, want_fmt, preset, &r);
    if (!hw) {
        hw = try_open_record_once(s, AAUDIO_PERFORMANCE_MODE_NONE, 0, want_ch, want_fmt, preset, &r);
    }
    if (!hw && (want_ch != 1 || want_fmt != AAUDIO_FORMAT_PCM_I16)) {
        hw = try_open_record_once(s, AAUDIO_PERFORMANCE_MODE_NONE, 0, 1, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw && s->spec.rate >= 8000 && s->spec.rate <= 192000) {
        hw = try_open_record_once(s, AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)s->spec.rate, 1, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw) {
        LOGW("AAudio input openStream failed: %d (%s) rate=%u ch=%u fmt=%d preset=%d",
             (int)r, AAudio_convertResultToText(r), s->spec.rate, s->spec.ch, (int)want_fmt, preset_idx);
        return -1;
    }

    int32_t hrate = AAudioStream_getSampleRate(hw);
    if (hrate <= 0) hrate = (int32_t)(s->spec.rate >= 8000 ? s->spec.rate : DEFAULT_RATE);
    int32_t hch = AAudioStream_getChannelCount(hw);
    if (hch <= 0) hch = 1;
    aaudio_format_t hfmt = AAudioStream_getFormat(hw);
    if (hfmt != AAUDIO_FORMAT_PCM_I16 && hfmt != AAUDIO_FORMAT_PCM_FLOAT) {
        hfmt = AAUDIO_FORMAT_PCM_I16;
    }
    if (hch > 2) {
        LOGW("AAudio input unsupported hw_ch=%d", hch);
        AAudioStream_close(hw);
        return -1;
    }
    uint32_t hw_bps = (hfmt == AAUDIO_FORMAT_PCM_FLOAT) ? 4U : 2U;
    uint32_t hw_fb = (uint32_t)hch * hw_bps;

    /* Allocate or resize HW-domain SPSC capture ring (at least ~500 ms, power of 2). */
    uint64_t want_f = (uint64_t)hrate / 2ULL;
    if (want_f < 4096ULL) want_f = 4096ULL;
    if (s->req_max != 0 && s->req_max != PA_INVALID_IDX && s->frame_in > 0 && s->spec.rate > 0) {
        uint64_t req_client_f = (uint64_t)s->req_max / s->frame_in;
        uint64_t req_hw_f = (req_client_f * (uint64_t)hrate + s->spec.rate - 1ULL) / s->spec.rate;
        if (req_hw_f > want_f) want_f = req_hw_f;
    }
    uint64_t cap_f = next_pow2(want_f);
    while (cap_f * hw_fb > MAX_RING_BYTES && cap_f > 256ULL) cap_f >>= 1;
    if (!s->ring || s->ring_cap_frames != cap_f || s->hw_frame_bytes != hw_fb) {
        uint8_t *nr = calloc((size_t)cap_f, hw_fb);
        if (!nr) {
            AAudioStream_close(hw);
            return -1;
        }
        free(s->ring);
        s->ring = nr;
        s->ring_cap_frames = cap_f;
    }

    int32_t burst = AAudioStream_getFramesPerBurst(hw);
    int32_t bsz = AAudioStream_getBufferSizeInFrames(hw);
    int32_t perf = AAudioStream_getPerformanceMode(hw);
    int mmap = check_aaudio_mmap(hw);
    if (burst <= 0) burst = hrate / 50;
    if (bsz <= 0) bsz = burst * 2;

    s->hw_rate = (uint32_t)hrate;
    s->hw_ch = (uint32_t)hch;
    s->hw_fmt = hfmt;
    s->hw_frame_bytes = hw_fb;
    s->hw_burst_frames = (uint32_t)burst;
    s->hw_buf_frames = (uint32_t)bsz;
    s->hw_perf_mode = perf;
    s->hw_mmap = mmap;
    s->rec_preset_gen = preset_gen;
    uint64_t init_lat_us = s->hw_rate ? (uint64_t)s->hw_burst_frames * 1000000ULL / s->hw_rate : 0ULL;
    if (init_lat_us > 500000ULL) init_lat_us = 500000ULL;
    __atomic_store_n(&s->hw_latency_us, init_lat_us, __ATOMIC_RELAXED);
    __atomic_store_n(&s->wpos_frames, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&s->rpos_frames, 0, __ATOMIC_RELEASE);
    s->rs_step = (((uint64_t)s->hw_rate << 32) + (s->spec.rate / 2U)) / s->spec.rate;
    s->rs_frac = 0;
    s->rs_primed = 0;
    s->hw = hw;
    s->hw_started = 0;
    s->hw_opened_at_ms = now_ms();
    s->next_reopen_ms = 0;
    return 0;
}

void stream_ensure_started(struct pa_stream *s) {
    if (!s->hw || s->hw_started) return;
    int corked = __atomic_load_n(&s->corked, __ATOMIC_ACQUIRE);
    if (corked) return;
    if (!s->is_record) {
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_ACQUIRE);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
        uint32_t pb_f = __atomic_load_n(&s->prebuf_frames, __ATOMIC_ACQUIRE);
        int prebuf = __atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE);
        int drain = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
        if (prebuf && avail < pb_f && !drain) return;
    }
    if (AAudioStream_requestStart(s->hw) == AAUDIO_OK) {
        s->hw_started = 1;
    } else {
        __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
        if (s->client) wake_fd(s->client->efd);
    }
}

void stream_set_active(struct pa_stream *s, int active) {
    int want = active ? 1 : 0;
    if (s->active_counted == want) return;
    s->active_counted = want;
    if (s->is_record) {
        pa_active_record_streams_delta(want ? 1 : -1);
    } else {
        pa_active_streams_delta(want ? 1 : -1);
    }
}

void stream_destroy(struct pa_stream *s) {
    if (!s->in_use) return;
    int was_record = s->is_record;
    stream_set_active(s, 0);
    stream_close_hw(s);
    free(s->ring);
    s->ring = NULL;
    s->in_use = 0;
    if (was_record) {
        __atomic_sub_fetch(&g_global_record_streams, 1, __ATOMIC_RELAXED);
    } else {
        __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
    }
}
