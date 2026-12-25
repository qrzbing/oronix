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
    if (s->client) wake_fd(s->client->efd);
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

/*
 * Single shared AAudio input capture hub:
 * - Prevents Android 10-16 concurrent capture conflicts (VOICE_COMMUNICATION
 *   privacySensitive=true on API 30+, single FastCapture/MMAP/AEC HAL tracks).
 * - Fans captured HW frames lock-free into per-stream SPSC rings in the RT callback.
 * - Each slot's ring is allocated, read, and freed exclusively by its owning client_thread
 *   while slot->subscribed == 0 and g_rec_hub.cb_active == 0 (SEQ_CST Dekker barrier).
 */
struct pa_rec_hub {
    pthread_mutex_t lock;
    AAudioStream *hw;
    int hw_started;
    uint32_t hw_rate;
    uint32_t hw_ch;
    aaudio_format_t hw_fmt;
    uint32_t hw_frame_bytes;
    uint32_t hw_burst_frames;
    uint32_t hw_buf_frames;
    int32_t hw_perf_mode;
    int hw_mmap;
    uint64_t hw_latency_us;
    uint64_t hw_opened_at_ms;
    uint64_t preset_gen;
    uint32_t hw_gen;
    uint32_t failed_gen;
    int active_subs;
    int need_reopen;
    uint32_t consec_err_reopens;
    uint64_t next_reopen_ms;
    int cb_active;
    struct pa_rec_slot slots[MAX_GLOBAL_RECORD_STREAMS];
};

static struct pa_rec_hub g_rec_hub = {
    .lock = PTHREAD_MUTEX_INITIALIZER,
};

static aaudio_data_callback_result_t aaudio_rec_hub_data_cb(AAudioStream *hw, void *ud,
                                                            void *audio, int32_t num_frames) {
    (void)ud;
    if (num_frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
    /* Instant hardware kill-switch: stop capturing immediately when mic is disabled. */
    if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE))) {
        return AAUDIO_CALLBACK_RESULT_STOP;
    }

    uint32_t hw_rate = __atomic_load_n(&g_rec_hub.hw_rate, __ATOMIC_RELAXED);
    int64_t fw = AAudioStream_getFramesWritten(hw);
    int64_t fr = AAudioStream_getFramesRead(hw);
    if (fw > fr && hw_rate > 0) {
        uint64_t us = (uint64_t)(fw - fr) * 1000000ULL / hw_rate;
        if (us > 500000ULL) us = 500000ULL;
        __atomic_store_n(&g_rec_hub.hw_latency_us, us, __ATOMIC_RELAXED);
    }

    __atomic_fetch_add(&g_rec_hub.cb_active, 1, __ATOMIC_SEQ_CST);
    uint32_t hw_fb = __atomic_load_n(&g_rec_hub.hw_frame_bytes, __ATOMIC_RELAXED);
    const uint8_t *src = (const uint8_t *)audio;
    size_t nframes = (size_t)num_frames;

    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        struct pa_rec_slot *slot = &g_rec_hub.slots[i];
        if (__atomic_load_n(&slot->subscribed, __ATOMIC_SEQ_CST) != 1) continue;
        uint8_t *ring = slot->ring;
        uint64_t cap = slot->ring_cap_frames;
        if (!ring || cap == 0 || hw_fb == 0) continue;

        uint64_t wpos = __atomic_load_n(&slot->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&slot->rpos_frames, __ATOMIC_ACQUIRE);
        uint64_t used = (wpos > rpos) ? (wpos - rpos) : 0;
        uint64_t free_f = (used < cap) ? (cap - used) : 0;
        size_t to_write = nframes;
        if (to_write > free_f) {
            uint64_t dropped = (uint64_t)(to_write - (size_t)free_f);
            __atomic_fetch_add(&slot->overflow_drops, dropped, __ATOMIC_RELAXED);
            to_write = (size_t)free_f;
        }
        if (to_write > 0) {
            uint64_t mask = cap - 1;
            size_t done = 0;
            while (done < to_write) {
                uint64_t idx = (wpos + done) & mask;
                size_t chunk = (size_t)(cap - idx);
                if (chunk > to_write - done) chunk = to_write - done;
                memcpy(ring + idx * hw_fb, src + done * hw_fb, chunk * hw_fb);
                done += chunk;
            }
            __atomic_store_n(&slot->wpos_frames, wpos + to_write, __ATOMIC_RELEASE);
        }
        /* Throttle eventfd wakeups to fragment cadence (avoids 500 Hz wakeup storm on 2 ms MMAP). */
        uint32_t wake_f = __atomic_load_n(&slot->wake_hw_frames, __ATOMIC_RELAXED);
        uint64_t new_used = used + to_write;
        int crossed = (wake_f == 0) ||
                      (used < wake_f && new_used >= wake_f) ||
                      (used < cap / 2ULL && new_used >= cap / 2ULL);
        if (crossed && slot->efd >= 0) {
            wake_fd(slot->efd);
        }
    }

    __atomic_fetch_sub(&g_rec_hub.cb_active, 1, __ATOMIC_SEQ_CST);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_rec_hub_err_cb(AAudioStream *hw, void *ud, aaudio_result_t err) {
    (void)hw; (void)ud;
    LOGW("AAudio input error %d (%s)", (int)err, AAudio_convertResultToText(err));
    __atomic_store_n(&g_rec_hub.need_reopen, 1, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_rec_hub.cb_active, 1, __ATOMIC_SEQ_CST);
    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        struct pa_rec_slot *slot = &g_rec_hub.slots[i];
        if (__atomic_load_n(&slot->subscribed, __ATOMIC_SEQ_CST) == 1 && slot->efd >= 0) {
            wake_fd(slot->efd);
        }
    }
    __atomic_fetch_sub(&g_rec_hub.cb_active, 1, __ATOMIC_SEQ_CST);
}

static AAudioStream *try_open_record_once(aaudio_performance_mode_t perf_mode,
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
    if (req_ch > 0) {
        AAudioStreamBuilder_setChannelCount(b, req_ch);
    }
    AAudioStreamBuilder_setFormat(b, req_fmt);
    AAudioStreamBuilder_setDataCallback(b, aaudio_rec_hub_data_cb, NULL);
    AAudioStreamBuilder_setErrorCallback(b, aaudio_rec_hub_err_cb, NULL);
    AAudioStream *hw = NULL;
    r = AAudioStreamBuilder_openStream(b, &hw);
    AAudioStreamBuilder_delete(b);
    if (out_res) *out_res = r;
    if (r != AAUDIO_OK) return NULL;
    return hw;
}

static void rec_hub_quiesce_cb(void) {
    while (__atomic_load_n(&g_rec_hub.cb_active, __ATOMIC_SEQ_CST) != 0) {
        sched_yield();
    }
}

static void rec_hub_pause_and_close_hw_locked(void) {
    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        __atomic_store_n(&g_rec_hub.slots[i].subscribed, 0, __ATOMIC_SEQ_CST);
    }
    rec_hub_quiesce_cb();
    __atomic_store_n(&g_rec_hub.hw_started, 0, __ATOMIC_RELEASE);
    if (g_rec_hub.hw) {
        AAudioStream *hw = g_rec_hub.hw;
        g_rec_hub.hw = NULL;
        AAudioStream_close(hw);
        /* Discard any stale error callback queued during close. */
        __atomic_store_n(&g_rec_hub.need_reopen, 0, __ATOMIC_RELEASE);
    }
}

static void rec_hub_wake_claimed_locked(void) {
    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        if (g_rec_hub.slots[i].claimed && g_rec_hub.slots[i].efd >= 0) {
            wake_fd(g_rec_hub.slots[i].efd);
        }
    }
}

static int rec_hub_open_hw_locked(int32_t pref_ch, aaudio_format_t pref_fmt, uint32_t pref_rate) {
    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;
    uint64_t ps = __atomic_load_n(&g_mic_preset_state, __ATOMIC_ACQUIRE);
    int preset_idx = PA_PRESET_STATE_PRESET(ps);
    uint64_t preset_gen = PA_PRESET_STATE_GEN(ps);
    aaudio_input_preset_t preset = map_input_preset(preset_idx);
    int32_t want_ch = (pref_ch >= 2) ? 2 : 1;
    aaudio_format_t want_fmt = (pref_fmt == AAUDIO_FORMAT_PCM_FLOAT)
        ? AAUDIO_FORMAT_PCM_FLOAT : AAUDIO_FORMAT_PCM_I16;

    AAudioStream *hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, want_ch, want_fmt, preset, &r);
    if (!hw && (want_ch != 1 || want_fmt != AAUDIO_FORMAT_PCM_I16)) {
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, 1, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw) {
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_NONE, 0, want_ch, want_fmt, preset, &r);
    }
    if (!hw && (want_ch != 1 || want_fmt != AAUDIO_FORMAT_PCM_I16)) {
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_NONE, 0, 1, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw) {
        /* Unspecified channel count fallback (e.g., stereo-only USB-C interfaces). */
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_NONE, 0, AAUDIO_UNSPECIFIED, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw && pref_rate >= 8000 && pref_rate <= 192000) {
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)pref_rate, 1, AAUDIO_FORMAT_PCM_I16, preset, &r);
    }
    if (!hw && preset != AAUDIO_INPUT_PRESET_GENERIC) {
        hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, 1, AAUDIO_FORMAT_PCM_I16, AAUDIO_INPUT_PRESET_GENERIC, &r);
        if (!hw) {
            hw = try_open_record_once(AAUDIO_PERFORMANCE_MODE_NONE, 0, 1, AAUDIO_FORMAT_PCM_I16, AAUDIO_INPUT_PRESET_GENERIC, &r);
        }
    }
    if (!hw) {
        LOGW("AAudio input openStream failed after fallback ladder: last=%d (%s) req_rate=%u req_ch=%d preset=%d",
             (int)r, AAudio_convertResultToText(r), pref_rate, want_ch, preset_idx);
        return -1;
    }

    int32_t hrate = AAudioStream_getSampleRate(hw);
    if (hrate <= 0) hrate = (int32_t)(pref_rate >= 8000 ? pref_rate : DEFAULT_RATE);
    int32_t hch = AAudioStream_getChannelCount(hw);
    if (hch <= 0 || hch > 2) {
        LOGW("AAudio input unsupported hw_ch=%d", hch);
        AAudioStream_close(hw);
        return -1;
    }
    aaudio_format_t hfmt = AAudioStream_getFormat(hw);
    if (hfmt != AAUDIO_FORMAT_PCM_I16 && hfmt != AAUDIO_FORMAT_PCM_FLOAT) {
        LOGW("AAudio input unsupported hw_fmt=%d", (int)hfmt);
        AAudioStream_close(hw);
        return -1;
    }

    aaudio_result_t sr = AAudioStream_requestStart(hw);
    if (sr != AAUDIO_OK) {
        LOGW("AAudio input requestStart failed: %d (%s)", (int)sr, AAudio_convertResultToText(sr));
        AAudioStream_close(hw);
        return -1;
    }

    uint32_t hw_bps = (hfmt == AAUDIO_FORMAT_PCM_FLOAT) ? 4U : 2U;
    uint32_t hw_fb = (uint32_t)hch * hw_bps;
    int32_t burst = AAudioStream_getFramesPerBurst(hw);
    int32_t bsz = AAudioStream_getBufferSizeInFrames(hw);
    int32_t perf = AAudioStream_getPerformanceMode(hw);
    int mmap = check_aaudio_mmap(hw);
    if (burst <= 0) burst = hrate / 50;
    if (bsz <= 0) bsz = burst * 2;

    g_rec_hub.hw = hw;
    __atomic_store_n(&g_rec_hub.hw_started, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&g_rec_hub.hw_rate, (uint32_t)hrate, __ATOMIC_RELEASE);
    g_rec_hub.hw_ch = (uint32_t)hch;
    g_rec_hub.hw_fmt = hfmt;
    __atomic_store_n(&g_rec_hub.hw_frame_bytes, hw_fb, __ATOMIC_RELEASE);
    g_rec_hub.hw_burst_frames = (uint32_t)burst;
    g_rec_hub.hw_buf_frames = (uint32_t)bsz;
    g_rec_hub.hw_perf_mode = perf;
    g_rec_hub.hw_mmap = mmap;
    uint64_t init_lat_us = hrate > 0 ? (uint64_t)burst * 1000000ULL / (uint64_t)hrate : 0ULL;
    if (init_lat_us > 500000ULL) init_lat_us = 500000ULL;
    __atomic_store_n(&g_rec_hub.hw_latency_us, init_lat_us, __ATOMIC_RELAXED);
    g_rec_hub.hw_opened_at_ms = now_ms();
    __atomic_store_n(&g_rec_hub.preset_gen, preset_gen, __ATOMIC_RELEASE);
    __atomic_store_n(&g_rec_hub.next_reopen_ms, 0, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_rec_hub.hw_gen, 1, __ATOMIC_RELEASE);
    return 0;
}

static void rec_stream_account_discarded_locked(struct pa_stream *s) {
    struct pa_rec_slot *slot = s->rec_slot;
    if (!slot || s->frame_in == 0 || s->hw_rate == 0) return;
    uint64_t wpos = __atomic_load_n(&slot->wpos_frames, __ATOMIC_ACQUIRE);
    uint64_t rpos = __atomic_load_n(&slot->rpos_frames, __ATOMIC_RELAXED);
    if (wpos > rpos) {
        uint64_t pending_hw = wpos - rpos;
        uint64_t pending_cf = (pending_hw * (uint64_t)s->spec.rate) / (uint64_t)s->hw_rate;
        uint64_t disc_bytes = pending_cf * (uint64_t)s->frame_in;
        s->rec_read_bytes += disc_bytes;
        if (s->rec_read_bytes > s->rec_write_hwm) s->rec_write_hwm = s->rec_read_bytes;
    }
}

static uint32_t rec_compute_wake_frames(const struct pa_stream *s, uint64_t cap_frames) {
    if (s->frame_in == 0 || s->fragsize == 0 || s->spec.rate == 0 || s->hw_rate == 0) return 0;
    uint64_t frag_f = s->fragsize / s->frame_in;
    if (frag_f == 0) frag_f = 1;
    uint64_t wake_hw;
    if (s->peak_detect) {
        wake_hw = (frag_f * (uint64_t)s->hw_rate + (uint64_t)s->spec.rate - 1ULL) / (uint64_t)s->spec.rate;
        if (wake_hw > cap_frames / 4ULL) wake_hw = cap_frames / 4ULL;
    } else if (s->hw_rate == s->spec.rate) {
        wake_hw = frag_f;
    } else {
        wake_hw = (frag_f * (uint64_t)s->hw_rate + (uint64_t)s->spec.rate - 1ULL) / (uint64_t)s->spec.rate + 4ULL;
    }
    if (wake_hw > cap_frames / 2ULL) wake_hw = cap_frames / 2ULL;
    if (wake_hw < 1ULL) wake_hw = 1ULL;
    return (uint32_t)wake_hw;
}

static int rec_slot_attach_stream_locked(struct pa_stream *s, struct pa_rec_slot *slot) {
    uint32_t hrate = g_rec_hub.hw_rate;
    uint32_t hw_fb = g_rec_hub.hw_frame_bytes;
    uint64_t max_cap_f = (hw_fb > 0) ? ((uint64_t)MAX_RING_BYTES / (uint64_t)hw_fb) : 4096ULL;
    uint64_t want_f = (uint64_t)hrate / 2ULL;
    if (want_f < 4096ULL) want_f = 4096ULL;
    if (s->req_max != 0 && s->req_max != PA_INVALID_IDX && s->frame_in > 0 && s->spec.rate > 0) {
        uint64_t req_client_f = (uint64_t)s->req_max / s->frame_in;
        uint64_t req_hw_f = (req_client_f * (uint64_t)hrate + s->spec.rate - 1ULL) / s->spec.rate;
        if (req_hw_f > want_f) want_f = req_hw_f;
    }
    if (want_f > max_cap_f) want_f = max_cap_f;
    uint64_t cap_f = next_pow2(want_f);
    while (cap_f * (uint64_t)hw_fb > MAX_RING_BYTES && cap_f > 256ULL) cap_f >>= 1;

    if (!slot->ring || slot->ring_cap_frames != cap_f || s->hw_frame_bytes != hw_fb) {
        uint8_t *nr = calloc((size_t)cap_f, hw_fb);
        if (!nr) return -1;
        free(slot->ring);
        slot->ring = nr;
        slot->ring_cap_frames = cap_f;
    }

    __atomic_store_n(&slot->wpos_frames, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&slot->rpos_frames, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&slot->overflow_drops, 0, __ATOMIC_RELAXED);
    slot->efd = s->client ? s->client->efd : -1;

    s->hw_rate = hrate;
    s->hw_ch = g_rec_hub.hw_ch;
    s->hw_fmt = g_rec_hub.hw_fmt;
    s->hw_frame_bytes = hw_fb;
    s->hw_burst_frames = g_rec_hub.hw_burst_frames;
    s->hw_buf_frames = g_rec_hub.hw_buf_frames;
    s->hw_perf_mode = g_rec_hub.hw_perf_mode;
    s->hw_mmap = g_rec_hub.hw_mmap;
    s->ring = slot->ring;
    s->ring_cap_frames = slot->ring_cap_frames;
    s->rec_hw_gen = __atomic_load_n(&g_rec_hub.hw_gen, __ATOMIC_ACQUIRE);
    s->rec_fail_gen = __atomic_load_n(&g_rec_hub.failed_gen, __ATOMIC_ACQUIRE);

    stream_reset_record_dsp(s);
    stream_compute_record_attr(s, s->req_max, s->req_frag, s->ring_cap_frames);
    __atomic_store_n(&slot->wake_hw_frames, rec_compute_wake_frames(s, s->ring_cap_frames), __ATOMIC_RELEASE);
    return 0;
}

void rec_hub_reset(void) {
    pthread_mutex_lock(&g_rec_hub.lock);
    rec_hub_pause_and_close_hw_locked();
    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        free(g_rec_hub.slots[i].ring);
        memset(&g_rec_hub.slots[i], 0, sizeof(g_rec_hub.slots[i]));
        g_rec_hub.slots[i].efd = -1;
    }
    g_rec_hub.active_subs = 0;
    g_rec_hub.consec_err_reopens = 0;
    __atomic_store_n(&g_rec_hub.next_reopen_ms, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_rec_hub.need_reopen, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_rec_hub.hw_latency_us, 0, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_rec_hub.lock);
}

int rec_hub_subscribe(struct pa_stream *s) {
    pthread_mutex_lock(&g_rec_hub.lock);
    if (s->rec_slot) {
        pthread_mutex_unlock(&g_rec_hub.lock);
        return 0;
    }
    struct pa_rec_slot *slot = NULL;
    for (int i = 0; i < MAX_GLOBAL_RECORD_STREAMS; i++) {
        if (!g_rec_hub.slots[i].claimed) { slot = &g_rec_hub.slots[i]; break; }
    }
    if (!slot) {
        pthread_mutex_unlock(&g_rec_hub.lock);
        return -1;
    }

    int opened_here = 0;
    if (!g_rec_hub.hw) {
        if (rec_hub_open_hw_locked((int32_t)s->spec.ch, s->out_fmt, s->spec.rate) != 0) {
            pthread_mutex_unlock(&g_rec_hub.lock);
            return -1;
        }
        g_rec_hub.consec_err_reopens = 0;
        opened_here = 1;
    }

    if (rec_slot_attach_stream_locked(s, slot) != 0) {
        if (opened_here && g_rec_hub.active_subs == 0) {
            rec_hub_pause_and_close_hw_locked();
        }
        pthread_mutex_unlock(&g_rec_hub.lock);
        return -1;
    }

    slot->claimed = 1;
    s->rec_slot = slot;
    g_rec_hub.active_subs++;
    __atomic_store_n(&slot->subscribed, 1, __ATOMIC_SEQ_CST);
    pthread_mutex_unlock(&g_rec_hub.lock);

    stream_set_active(s, 1);
    return 0;
}

void rec_hub_unsubscribe(struct pa_stream *s) {
    stream_set_active(s, 0);
    pthread_mutex_lock(&g_rec_hub.lock);
    struct pa_rec_slot *slot = s->rec_slot;
    if (!slot) {
        pthread_mutex_unlock(&g_rec_hub.lock);
        return;
    }
    __atomic_store_n(&slot->subscribed, 0, __ATOMIC_SEQ_CST);
    rec_hub_quiesce_cb();
    rec_stream_account_discarded_locked(s);

    free(slot->ring);
    slot->ring = NULL;
    slot->ring_cap_frames = 0;
    slot->efd = -1;
    slot->claimed = 0;
    s->rec_slot = NULL;
    s->ring = NULL;
    s->ring_cap_frames = 0;

    if (g_rec_hub.active_subs > 0) g_rec_hub.active_subs--;
    if (g_rec_hub.active_subs == 0) {
        rec_hub_pause_and_close_hw_locked();
        g_rec_hub.consec_err_reopens = 0;
        __atomic_store_n(&g_rec_hub.next_reopen_ms, 0, __ATOMIC_RELEASE);
    }
    pthread_mutex_unlock(&g_rec_hub.lock);
}

int rec_hub_service_stream(struct pa_stream *s, uint64_t now) {
    if (!s->rec_slot) return 0;

    uint64_t pgen = PA_PRESET_STATE_GEN(__atomic_load_n(&g_mic_preset_state, __ATOMIC_ACQUIRE));
    int need = __atomic_load_n(&g_rec_hub.need_reopen, __ATOMIC_ACQUIRE);
    uint64_t nrm = __atomic_load_n(&g_rec_hub.next_reopen_ms, __ATOMIC_ACQUIRE);
    uint64_t cur_pgen = __atomic_load_n(&g_rec_hub.preset_gen, __ATOMIC_ACQUIRE);

    if (need || (nrm > 0 && now >= nrm) || (cur_pgen != pgen && nrm == 0)) {
        static const uint64_t backoff_ms[6] = { 0ULL, 0ULL, 50ULL, 150ULL, 300ULL, 600ULL };
        pthread_mutex_lock(&g_rec_hub.lock);
        if (g_rec_hub.active_subs > 0) {
            uint64_t pgen2 = PA_PRESET_STATE_GEN(__atomic_load_n(&g_mic_preset_state, __ATOMIC_ACQUIRE));
            int err = __atomic_exchange_n(&g_rec_hub.need_reopen, 0, __ATOMIC_ACQ_REL);
            uint64_t nrm2 = __atomic_load_n(&g_rec_hub.next_reopen_ms, __ATOMIC_ACQUIRE);

            if (err) {
                if (g_rec_hub.hw && now > g_rec_hub.hw_opened_at_ms &&
                    (now - g_rec_hub.hw_opened_at_ms) > 2000ULL) {
                    g_rec_hub.consec_err_reopens = 0;
                }
                g_rec_hub.consec_err_reopens++;
                rec_hub_pause_and_close_hw_locked();
                if (g_rec_hub.consec_err_reopens >= 6U) {
                    LOGW("Killing record streams after %u consecutive AAudio input errors",
                         g_rec_hub.consec_err_reopens);
                    __atomic_fetch_add(&g_rec_hub.failed_gen, 1, __ATOMIC_RELEASE);
                    rec_hub_wake_claimed_locked();
                } else {
                    uint64_t bo = backoff_ms[g_rec_hub.consec_err_reopens];
                    if (bo > 0ULL) {
                        __atomic_store_n(&g_rec_hub.next_reopen_ms, now + bo, __ATOMIC_RELEASE);
                    } else if (rec_hub_open_hw_locked((int32_t)s->spec.ch, s->out_fmt, s->spec.rate) != 0) {
                        g_rec_hub.consec_err_reopens++;
                        if (g_rec_hub.consec_err_reopens >= 6U) {
                            __atomic_fetch_add(&g_rec_hub.failed_gen, 1, __ATOMIC_RELEASE);
                            rec_hub_wake_claimed_locked();
                        } else {
                            __atomic_store_n(&g_rec_hub.next_reopen_ms,
                                             now + backoff_ms[g_rec_hub.consec_err_reopens], __ATOMIC_RELEASE);
                        }
                    } else {
                        rec_hub_wake_claimed_locked();
                    }
                }
            } else if (nrm2 > 0 && now >= nrm2) {
                __atomic_store_n(&g_rec_hub.next_reopen_ms, 0, __ATOMIC_RELEASE);
                rec_hub_pause_and_close_hw_locked();
                if (rec_hub_open_hw_locked((int32_t)s->spec.ch, s->out_fmt, s->spec.rate) != 0) {
                    g_rec_hub.consec_err_reopens++;
                    if (g_rec_hub.consec_err_reopens >= 6U) {
                        LOGW("Killing record streams after %u consecutive AAudio input reopen failures",
                             g_rec_hub.consec_err_reopens);
                        __atomic_fetch_add(&g_rec_hub.failed_gen, 1, __ATOMIC_RELEASE);
                        rec_hub_wake_claimed_locked();
                    } else {
                        __atomic_store_n(&g_rec_hub.next_reopen_ms,
                                         now + backoff_ms[g_rec_hub.consec_err_reopens], __ATOMIC_RELEASE);
                    }
                } else {
                    rec_hub_wake_claimed_locked();
                }
            } else if (__atomic_load_n(&g_rec_hub.preset_gen, __ATOMIC_ACQUIRE) != pgen2 && nrm2 == 0) {
                rec_hub_pause_and_close_hw_locked();
                if (rec_hub_open_hw_locked((int32_t)s->spec.ch, s->out_fmt, s->spec.rate) != 0) {
                    /* Enter backoff instead of immediately killing active streams on transient HAL busy. */
                    g_rec_hub.consec_err_reopens = 2;
                    __atomic_store_n(&g_rec_hub.next_reopen_ms, now + backoff_ms[2], __ATOMIC_RELEASE);
                } else {
                    g_rec_hub.consec_err_reopens = 0;
                    rec_hub_wake_claimed_locked();
                }
            }
        }
        pthread_mutex_unlock(&g_rec_hub.lock);
    }

    if (s->rec_fail_gen != __atomic_load_n(&g_rec_hub.failed_gen, __ATOMIC_ACQUIRE)) {
        return -1;
    }

    if (s->rec_hw_gen != __atomic_load_n(&g_rec_hub.hw_gen, __ATOMIC_ACQUIRE)) {
        pthread_mutex_lock(&g_rec_hub.lock);
        if (g_rec_hub.hw && s->rec_slot) {
            /* Strictly owned by s's client_thread; slot->subscribed is already 0 and cb_active == 0
             * from rec_hub_pause_and_close_hw_locked, re-quiesce defensively before touching ring. */
            __atomic_store_n(&s->rec_slot->subscribed, 0, __ATOMIC_SEQ_CST);
            rec_hub_quiesce_cb();
            rec_stream_account_discarded_locked(s);
            if (rec_slot_attach_stream_locked(s, s->rec_slot) != 0) {
                pthread_mutex_unlock(&g_rec_hub.lock);
                return -1;
            }
            __atomic_store_n(&s->rec_slot->subscribed, 1, __ATOMIC_SEQ_CST);
        }
        pthread_mutex_unlock(&g_rec_hub.lock);
    }

    /* Rate-limited overflow diagnostic log (never floods CMD_OVERFLOW on record streams). */
    uint64_t drops = __atomic_load_n(&s->rec_slot->overflow_drops, __ATOMIC_RELAXED);
    if (drops > 0 && now - s->rec_slot->last_ovf_log_ms >= 5000ULL) {
        s->rec_slot->last_ovf_log_ms = now;
        LOGW("Record stream so=%u ring overflow dropped=%llu hw_frames",
             s->si_idx, (unsigned long long)drops);
    }
    return 0;
}

uint64_t rec_hub_next_reopen_ms(void) {
    return __atomic_load_n(&g_rec_hub.next_reopen_ms, __ATOMIC_ACQUIRE);
}

int rec_hub_hw_running(void) {
    return __atomic_load_n(&g_rec_hub.hw_started, __ATOMIC_ACQUIRE);
}

uint64_t rec_hub_hw_latency_us(void) {
    return __atomic_load_n(&g_rec_hub.hw_latency_us, __ATOMIC_RELAXED);
}

void rec_hub_get_nominal_hw(uint32_t *out_rate, uint32_t *out_burst) {
    pthread_mutex_lock(&g_rec_hub.lock);
    if (g_rec_hub.hw && g_rec_hub.hw_rate > 0) {
        if (out_rate) *out_rate = g_rec_hub.hw_rate;
        if (out_burst) *out_burst = g_rec_hub.hw_burst_frames;
    } else {
        if (out_rate) *out_rate = DEFAULT_RATE;
        if (out_burst) *out_burst = DEFAULT_RATE / 50U;
    }
    pthread_mutex_unlock(&g_rec_hub.lock);
}

void rec_hub_update_slot_wake(struct pa_stream *s) {
    if (!s->rec_slot) return;
    __atomic_store_n(&s->rec_slot->wake_hw_frames,
                     rec_compute_wake_frames(s, s->ring_cap_frames), __ATOMIC_RELEASE);
}

void rec_hub_flush_stream(struct pa_stream *s) {
    struct pa_rec_slot *slot = s->rec_slot;
    if (!slot) {
        stream_reset_record_dsp(s);
        return;
    }
    uint64_t wpos = __atomic_load_n(&slot->wpos_frames, __ATOMIC_ACQUIRE);
    uint64_t rpos = __atomic_load_n(&slot->rpos_frames, __ATOMIC_RELAXED);
    if (wpos > rpos && s->hw_rate > 0 && s->frame_in > 0) {
        uint64_t pending_cf = ((wpos - rpos) * (uint64_t)s->spec.rate) / (uint64_t)s->hw_rate;
        s->rec_read_bytes += pending_cf * (uint64_t)s->frame_in;
        if (s->rec_read_bytes > s->rec_write_hwm) s->rec_write_hwm = s->rec_read_bytes;
    }
    __atomic_store_n(&slot->rpos_frames, wpos, __ATOMIC_RELEASE);
    stream_reset_record_dsp(s);
}

void rec_hub_read_pos(const struct pa_stream *s, uint64_t *out_wpos, uint64_t *out_rpos) {
    if (!s->rec_slot) {
        if (out_wpos) *out_wpos = 0;
        if (out_rpos) *out_rpos = 0;
        return;
    }
    if (out_wpos) *out_wpos = __atomic_load_n(&s->rec_slot->wpos_frames, __ATOMIC_ACQUIRE);
    if (out_rpos) *out_rpos = __atomic_load_n(&s->rec_slot->rpos_frames, __ATOMIC_RELAXED);
}

void rec_hub_advance_rpos(struct pa_stream *s, uint64_t new_rpos) {
    if (s->rec_slot) {
        __atomic_store_n(&s->rec_slot->rpos_frames, new_rpos, __ATOMIC_RELEASE);
    }
}

#ifdef PABRIDGE_HOST_TEST
AAudioStream *rec_hub_get_hw_for_test(void) {
    pthread_mutex_lock(&g_rec_hub.lock);
    AAudioStream *hw = g_rec_hub.hw;
    pthread_mutex_unlock(&g_rec_hub.lock);
    return hw;
}
#endif

void stream_ensure_started(struct pa_stream *s) {
    if (s->is_record || !s->hw || s->hw_started) return;
    int corked = __atomic_load_n(&s->corked, __ATOMIC_ACQUIRE);
    if (corked) return;
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_ACQUIRE);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    uint32_t pb_f = __atomic_load_n(&s->prebuf_frames, __ATOMIC_ACQUIRE);
    int prebuf = __atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE);
    int drain = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
    if (prebuf && avail < pb_f && !drain) return;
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
    if (was_record) {
        rec_hub_unsubscribe(s);
    } else {
        stream_set_active(s, 0);
        stream_close_hw(s);
        free(s->ring);
        s->ring = NULL;
    }
    s->in_use = 0;
    if (was_record) {
        __atomic_sub_fetch(&g_global_record_streams, 1, __ATOMIC_RELAXED);
    } else {
        __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
    }
}
