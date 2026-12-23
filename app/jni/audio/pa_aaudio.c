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

void stream_ensure_started(struct pa_stream *s) {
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
        if (s->client) wake_fd(s->client->efd);
    }
}

void stream_set_active(struct pa_stream *s, int active) {
    int want = active ? 1 : 0;
    if (s->active_counted == want) return;
    s->active_counted = want;
    pa_active_streams_delta(want ? 1 : -1);
}

void stream_destroy(struct pa_stream *s) {
    if (!s->in_use) return;
    stream_set_active(s, 0);
    stream_close_hw(s);
    free(s->ring);
    s->ring = NULL;
    s->in_use = 0;
    __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
}
