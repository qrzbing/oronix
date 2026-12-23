/*
 * Android AAudio stream lifecycle, output device routing table, MMAP probe,
 * and post-start actual-route verification.
 */
#include "pabridge_priv.h"

/* --- Output device routing & snapshot table --- */

struct pa_route_slot {
    const struct pa_stream *stream;
    int32_t req_dev;
    int32_t actual_dev;
    uint32_t route_gen;
    uint8_t fell_back;
    uint8_t reopen_pending;
};

/* Disjoint leaf mutex (never nested with g_srv_lock, never held across syscalls or in aaudio_data_cb). */
static pthread_mutex_t g_route_lock = PTHREAD_MUTEX_INITIALIZER;
static struct pa_route_slot g_route_slots[MAX_GLOBAL_STREAMS];
static int32_t g_output_device_id = AAUDIO_UNSPECIFIED;
static uint32_t g_route_gen = 0;

int pa_audio_set_output_device_id(int32_t id) {
    id = id > 0 ? id : AAUDIO_UNSPECIFIED;
    int32_t prev = __atomic_exchange_n(&g_output_device_id, id, __ATOMIC_ACQ_REL);
    if (prev == id) return 0;
    __atomic_fetch_add(&g_route_gen, 1U, __ATOMIC_ACQ_REL);
    return 1;
}

int32_t pa_audio_get_output_device_id(void) {
    return __atomic_load_n(&g_output_device_id, __ATOMIC_ACQUIRE);
}

uint32_t pa_audio_get_route_gen(void) {
    return __atomic_load_n(&g_route_gen, __ATOMIC_ACQUIRE);
}

static void route_table_set(const struct pa_stream *s, int32_t req_dev, int32_t actual_dev,
                            uint32_t route_gen, uint8_t fell_back, uint8_t reopen_pending) {
    pthread_mutex_lock(&g_route_lock);
    int free_idx = -1;
    for (int i = 0; i < MAX_GLOBAL_STREAMS; i++) {
        if (g_route_slots[i].stream == s) {
            g_route_slots[i].req_dev = req_dev;
            g_route_slots[i].actual_dev = actual_dev;
            g_route_slots[i].route_gen = route_gen;
            g_route_slots[i].fell_back = fell_back ? 1U : 0U;
            g_route_slots[i].reopen_pending = reopen_pending ? 1U : 0U;
            pthread_mutex_unlock(&g_route_lock);
            return;
        }
        if (!g_route_slots[i].stream && free_idx < 0) free_idx = i;
    }
    if (free_idx >= 0) {
        g_route_slots[free_idx].stream = s;
        g_route_slots[free_idx].req_dev = req_dev;
        g_route_slots[free_idx].actual_dev = actual_dev;
        g_route_slots[free_idx].route_gen = route_gen;
        g_route_slots[free_idx].fell_back = fell_back ? 1U : 0U;
        g_route_slots[free_idx].reopen_pending = reopen_pending ? 1U : 0U;
    }
    pthread_mutex_unlock(&g_route_lock);
}

static void route_table_clear(const struct pa_stream *s) {
    pthread_mutex_lock(&g_route_lock);
    for (int i = 0; i < MAX_GLOBAL_STREAMS; i++) {
        if (g_route_slots[i].stream == s) {
            memset(&g_route_slots[i], 0, sizeof(g_route_slots[i]));
            break;
        }
    }
    pthread_mutex_unlock(&g_route_lock);
}

uint64_t pa_audio_get_route_snapshot(void) {
    uint32_t active = 0;
    uint32_t mismatch = 0;
    uint32_t fallback = 0;
    uint32_t flags = 0;
    int32_t first_actual = 0;
    int32_t preferred_actual = 0;
    int has_preferred = 0;

    pthread_mutex_lock(&g_route_lock);
    uint32_t cur_gen = __atomic_load_n(&g_route_gen, __ATOMIC_ACQUIRE);
    for (int i = 0; i < MAX_GLOBAL_STREAMS; i++) {
        const struct pa_route_slot *sl = &g_route_slots[i];
        if (!sl->stream) continue;
        active++;
        int is_fallback = (sl->fell_back != 0);
        int is_mismatch = (!is_fallback && sl->req_dev > 0 && sl->actual_dev > 0 && sl->actual_dev != sl->req_dev);
        if (is_mismatch) mismatch++;
        if (is_fallback) fallback++;
        if (sl->route_gen != cur_gen || sl->reopen_pending != 0) {
            flags |= PA_ROUTE_FLAG_REOPEN_PENDING;
        }
        if (sl->actual_dev > 0) {
            if (first_actual == 0) {
                first_actual = sl->actual_dev;
            } else if (sl->actual_dev != first_actual) {
                flags |= PA_ROUTE_FLAG_MIXED_ACTUAL;
            }
            if (!has_preferred && (is_mismatch || is_fallback)) {
                preferred_actual = sl->actual_dev;
                has_preferred = 1;
            }
        }
    }
    pthread_mutex_unlock(&g_route_lock);

    uint32_t actual_out = (uint32_t)(has_preferred ? preferred_actual : first_actual);
    if (active > 255U) active = 255U;
    if (mismatch > 255U) mismatch = 255U;
    if (fallback > 255U) fallback = 255U;

    return (uint64_t)actual_out
        | ((uint64_t)active << 32)
        | ((uint64_t)mismatch << 40)
        | ((uint64_t)fallback << 48)
        | ((uint64_t)(flags & 0xFFU) << 56);
}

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
    route_table_clear(s);
    s->hw_started = 0;
    s->hw_started_at_ms = 0;
    if (!s->hw) return;
    AAudioStream *hw = s->hw;
    s->hw = NULL;
    AAudioStream_close(hw);
    /* Discard any stale error callback queued on the closed stream before reopen/backoff. */
    __atomic_store_n(&s->need_reopen, 0, __ATOMIC_RELEASE);
}

void stream_mark_reopen_pending(struct pa_stream *s) {
    route_table_set(s, s->hw_req_device_id, 0, s->hw_route_gen, s->hw_fell_back, 1U);
}

static AAudioStream *try_open_once(struct pa_stream *s, int32_t dev_id,
                                   aaudio_performance_mode_t perf_mode,
                                   int32_t req_rate, aaudio_result_t *out_res) {
    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK || !b) {
        if (out_res) *out_res = (r != AAUDIO_OK) ? r : AAUDIO_ERROR_INTERNAL;
        return NULL;
    }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setDeviceId(b, dev_id);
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

int stream_open_hw_ex(struct pa_stream *s, int allow_explicit) {
    /* Capture route_gen BEFORE target_dev so a concurrent JNI update can never be lost. */
    uint32_t route_gen = __atomic_load_n(&g_route_gen, __ATOMIC_ACQUIRE);
    int32_t target_dev = __atomic_load_n(&g_output_device_id, __ATOMIC_ACQUIRE);
    int32_t req_dev = allow_explicit ? target_dev : AAUDIO_UNSPECIFIED;
    uint8_t fell_back = (!allow_explicit && target_dev > 0) ? 1U : 0U;

    AAudioStream *hw = NULL;
    int32_t actual_dev = AAUDIO_UNSPECIFIED;
    aaudio_result_t r = AAUDIO_ERROR_INTERNAL;

    if (req_dev == AAUDIO_UNSPECIFIED) {
        /* Auto (or backoff fallback): prefer LOW_LATENCY at native rate, fall back to NONE at spec rate. */
        hw = try_open_once(s, AAUDIO_UNSPECIFIED, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, &r);
        if (!hw) {
            hw = try_open_once(s, AAUDIO_UNSPECIFIED, AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)s->spec.rate, &r);
        }
        if (hw) {
            actual_dev = AAudioStream_getDeviceId(hw);
            if (actual_dev < 0) actual_dev = 0;
        }
    } else {
        /* Explicit target device:
         * Attempt 0: LOW_LATENCY at native rate; reject if MMAP/FastMixer ignored setDeviceId. */
        hw = try_open_once(s, req_dev, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, &r);
        if (hw) {
            actual_dev = AAudioStream_getDeviceId(hw);
            if (actual_dev < 0) actual_dev = 0;
            if (actual_dev > 0 && actual_dev != req_dev) {
                LOGW("AAudio LOW_LATENCY ignored deviceId=%d (got %d) on si=%u; retrying NONE",
                     req_dev, actual_dev, s->si_idx);
                AAudioStream_close(hw);
                hw = NULL;
                actual_dev = AAUDIO_UNSPECIFIED;
            }
        }
        /* Attempt 1: NONE at native sample rate (HDMI/USB DACs often reject 44.1 kHz). */
        if (!hw) {
            hw = try_open_once(s, req_dev, AAUDIO_PERFORMANCE_MODE_NONE, 0, &r);
            if (hw) {
                actual_dev = AAudioStream_getDeviceId(hw);
                if (actual_dev < 0) actual_dev = 0;
            }
        }
        /* Attempt 1b: NONE at requested stream sample rate. */
        if (!hw) {
            hw = try_open_once(s, req_dev, AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)s->spec.rate, &r);
            if (hw) {
                actual_dev = AAudioStream_getDeviceId(hw);
                if (actual_dev < 0) actual_dev = 0;
            }
        }
        /* Attempt 2: All explicit attempts failed (e.g. unplug race) -> fall back to System Default. */
        if (!hw) {
            fell_back = 1U;
            LOGW("AAudio explicit deviceId=%d open failed (%d: %s) on si=%u; falling back to default",
                 req_dev, (int)r, AAudio_convertResultToText(r), s->si_idx);
            hw = try_open_once(s, AAUDIO_UNSPECIFIED, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0, &r);
            if (!hw) {
                hw = try_open_once(s, AAUDIO_UNSPECIFIED, AAUDIO_PERFORMANCE_MODE_NONE, 0, &r);
            }
            if (!hw) {
                hw = try_open_once(s, AAUDIO_UNSPECIFIED, AAUDIO_PERFORMANCE_MODE_NONE, (int32_t)s->spec.rate, &r);
            }
            if (hw) {
                actual_dev = AAudioStream_getDeviceId(hw);
                if (actual_dev < 0) actual_dev = 0;
            }
        }
    }

    if (!hw) {
        LOGW("AAudio openStream failed: %d (%s) rate=%u ch=%u fmt=%d req_dev=%d",
             (int)r, AAudio_convertResultToText(r), s->spec.rate, s->spec.ch, (int)s->out_fmt, req_dev);
        return -1;
    }
    if (target_dev > 0 && actual_dev > 0 && actual_dev != target_dev && !fell_back) {
        LOGW("AAudio explicit deviceId=%d overridden by OS/HAL (actual=%d) on si=%u; continuing playback",
             target_dev, actual_dev, s->si_idx);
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

    uint32_t cap_tail = s->hw_rate / 10; /* cap extra drain flush silence at 100 ms */
    s->drain_tail_frames = (s->hw_buf_frames < cap_tail) ? s->hw_buf_frames : cap_tail;
    s->hw = hw;
    s->hw_started = 0;
    s->hw_route_gen = route_gen;
    s->hw_req_device_id = target_dev;
    s->hw_actual_device_id = actual_dev;
    s->hw_fell_back = fell_back;
    s->hw_verified_post_start = 0;
    s->hw_opened_at_ms = now_ms();
    s->hw_started_at_ms = 0;
    s->next_reopen_ms = 0;
    route_table_set(s, s->hw_req_device_id, s->hw_actual_device_id,
                    s->hw_route_gen, s->hw_fell_back, 0);
    return 0;
}

int stream_open_hw(struct pa_stream *s) {
    return stream_open_hw_ex(s, 1);
}

void stream_refresh_actual_device(struct pa_stream *s, int mark_verified) {
    if (!s || !s->hw) return;
    int32_t live_id = AAudioStream_getDeviceId(s->hw);
    if (live_id < 0) live_id = 0;

    if (live_id > 0 && live_id != s->hw_actual_device_id) {
        int32_t prev = s->hw_actual_device_id;
        s->hw_actual_device_id = live_id;
        route_table_set(s, s->hw_req_device_id, s->hw_actual_device_id,
                        s->hw_route_gen, s->hw_fell_back, 0);
        if (s->hw_req_device_id > 0 && live_id != s->hw_req_device_id && !s->hw_fell_back) {
            LOGW("Stream si=%u post-start route mismatch: req_dev=%d actual_dev=%d (was %d)",
                 s->si_idx, s->hw_req_device_id, live_id, prev);
        } else {
            LOGI("Stream si=%u post-start routed device updated: %d -> %d (req=%d)",
                 s->si_idx, prev, live_id, s->hw_req_device_id);
        }
    }

    if (mark_verified) {
        uint64_t now = now_ms();
        uint64_t ref_ms = s->hw_started_at_ms ? s->hw_started_at_ms : s->hw_opened_at_ms;
        uint64_t elapsed = (now >= ref_ms) ? (now - ref_ms) : 0ULL;
        if (live_id > 0 || elapsed >= 250ULL) {
            s->hw_verified_post_start = 1U;
        }
    }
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
        s->hw_started_at_ms = now_ms();
        stream_refresh_actual_device(s, 0);
    } else {
        __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
        if (s->client) wake_fd(s->client->efd);
    }
}

void stream_destroy(struct pa_stream *s) {
    if (!s->in_use) return;
    stream_close_hw(s);
    free(s->ring);
    s->ring = NULL;
    s->in_use = 0;
    __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
}
