#include "pabridge_priv.h"

/* --- AAudio stream callbacks & lifecycle --- */

#define RAMP_FRAMES 32U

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
        played += in_consumed;
        __atomic_store_n(&s->playing_frames, played, __ATOMIC_RELAXED);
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
        uint64_t miss_in = (s->spec.rate == s->hw_rate || s->hw_rate == 0)
            ? (uint64_t)miss
            : (((uint64_t)miss * (uint64_t)s->spec.rate + (uint64_t)(s->hw_rate / 2U)) / (uint64_t)s->hw_rate);
        if (miss > 0 && miss_in == 0) miss_in = 1;
        __atomic_fetch_add(&s->underrun_frames, miss_in, __ATOMIC_RELAXED);
    } else {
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

static inline uint32_t u32_max(uint32_t a, uint32_t b) { return a > b ? a : b; }
static inline uint32_t u32_min(uint32_t a, uint32_t b) { return a < b ? a : b; }

static inline uint32_t sat_u32_aligned(uint64_t v, uint32_t f) {
    uint32_t cap = align_dn(UINT32_MAX, f);
    if (v >= cap) return cap;
    return align_up((uint32_t)v, f);
}

static inline uint32_t ms_to_bytes(uint64_t bps, uint32_t ms, uint32_t f) {
    uint64_t raw = (bps * (uint64_t)ms + 999ULL) / 1000ULL;
    uint32_t b = sat_u32_aligned(raw, f);
    return b < f ? f : b;
}

void stream_compute_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_tl,
                         uint32_t req_pre, uint32_t req_min, uint64_t cap_frames) {
    uint32_t f = s->frame_in ? s->frame_in : 1U;
    uint64_t bps = (uint64_t)s->spec.rate * (uint64_t)f;
    uint32_t max_aligned = align_dn(UINT32_MAX, f);
    uint64_t max_bytes64 = cap_frames * (uint64_t)f;
    uint32_t max_bytes = (max_bytes64 > max_aligned) ? max_aligned : align_dn((uint32_t)max_bytes64, f);
    if (max_bytes < f) max_bytes = f;

    uint32_t hw_r = s->hw_rate ? s->hw_rate : s->spec.rate;
    uint64_t burst_f = s->hw_burst_frames
        ? (((uint64_t)s->hw_burst_frames * (uint64_t)s->spec.rate + (uint64_t)hw_r - 1ULL) / (uint64_t)hw_r)
        : (uint64_t)(s->spec.rate / 50U);
    uint64_t hw_buf_f = s->hw_buf_frames
        ? (((uint64_t)s->hw_buf_frames * (uint64_t)s->spec.rate + (uint64_t)hw_r - 1ULL) / (uint64_t)hw_r)
        : (burst_f * 2ULL);
    uint32_t burst_b = sat_u32_aligned(burst_f * (uint64_t)f, f);
    if (burst_b < f) burst_b = f;
    uint32_t hw_buf_b = sat_u32_aligned(hw_buf_f * (uint64_t)f, f);
    if (hw_buf_b < f) hw_buf_b = f;

    /* Catmull-Rom 3-frame warmup safety pad when resampling. */
    uint32_t rs_pad = (s->spec.rate != hw_r) ? (4U * f) : 0U;

    int has_req_tl = (req_tl != 0U && req_tl != PA_INVALID_IDX);
    int has_req_min = (req_min != 0U && req_min != PA_INVALID_IDX);
    int is_low_lat = (s->hw_perf_mode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    int is_mmap = (s->hw_mmap == 1);
    int adj = (s->adjust_latency != 0);
    int early = (s->early_requests != 0);

    uint32_t max_mr_cap = align_dn(max_bytes / 4U, f);
    if (max_mr_cap < f) max_mr_cap = f;
    uint32_t three_burst = sat_u32_aligned((uint64_t)burst_b * 3ULL, f);

    uint32_t lo_mr, mr, min_tl, def_tl, tl, min_pb;
    int use_half_def_pb = 0;

    if (is_mmap && is_low_lat && adj) {
        /* Tier 1a: MMAP + LOW_LATENCY + adjust_latency */
        uint32_t base_def_tl = ms_to_bytes(bps, 60U, f);
        uint32_t eff_req_tl;
        if (!has_req_tl) {
            eff_req_tl = base_def_tl;
        } else {
            uint32_t aligned_req = align_up(req_tl, f);
            eff_req_tl = (aligned_req > hw_buf_b) ? (aligned_req - hw_buf_b) : 0U;
        }

        lo_mr = u32_max(ms_to_bytes(bps, 2U, f), burst_b);
        uint32_t hi_def_mr = u32_max(ms_to_bytes(bps, 8U, f), lo_mr);
        if (!has_req_min) {
            mr = align_up(eff_req_tl / 4U, f);
            if (mr < lo_mr) mr = lo_mr;
            if (mr > hi_def_mr) mr = hi_def_mr;
        } else {
            mr = align_up(req_min, f);
            if (mr < lo_mr) mr = lo_mr;
        }
        if (mr > max_mr_cap) mr = max_mr_cap;
        if (mr < f) mr = f;

        uint32_t mr_term = sat_u32_aligned((uint64_t)mr * 2ULL + (uint64_t)burst_b + (uint64_t)rs_pad, f);
        min_tl = u32_max(ms_to_bytes(bps, 12U, f), u32_max(three_burst, mr_term));
        if (min_tl < f * 4U) min_tl = f * 4U;
        def_tl = u32_max(base_def_tl, min_tl);

        tl = has_req_tl ? eff_req_tl : def_tl;
        min_pb = sat_u32_aligned((uint64_t)burst_b + (uint64_t)rs_pad, f);
        use_half_def_pb = 1;
    } else if (is_mmap && is_low_lat) {
        /* Tier 1b: MMAP + LOW_LATENCY + !adjust_latency */
        uint32_t ms60 = ms_to_bytes(bps, 60U, f);
        lo_mr = u32_max(ms_to_bytes(bps, 4U, f), burst_b);
        uint32_t def_mr;
        if (has_req_tl && req_tl <= ms60) {
            uint32_t hi_def_mr = u32_max(ms_to_bytes(bps, 15U, f), lo_mr);
            def_mr = align_up(req_tl / 4U, f);
            if (def_mr < lo_mr) def_mr = lo_mr;
            if (def_mr > hi_def_mr) def_mr = hi_def_mr;
        } else {
            def_mr = u32_max(ms_to_bytes(bps, 20U, f), lo_mr);
        }
        mr = has_req_min ? align_up(req_min, f) : def_mr;
        if (mr < lo_mr) mr = lo_mr;
        if (mr > max_mr_cap) mr = max_mr_cap;
        if (mr < f) mr = f;

        uint32_t mr_term = sat_u32_aligned((uint64_t)mr * 2ULL + (uint64_t)burst_b + (uint64_t)rs_pad, f);
        min_tl = u32_max(ms_to_bytes(bps, 20U, f), u32_max(three_burst, mr_term));
        if (min_tl < f * 4U) min_tl = f * 4U;
        def_tl = u32_max(ms60, min_tl);

        tl = has_req_tl ? align_up(req_tl, f) : def_tl;
        min_pb = sat_u32_aligned((uint64_t)burst_b + (uint64_t)rs_pad, f);
    } else if (is_low_lat) {
        /* Tier 2: FastMixer / API < 30 (hw_mmap != 1 && LOW_LATENCY) */
        uint32_t base_def_tl = sat_u32_aligned(bps / 12ULL, f); /* ~83 ms */
        if (adj) {
            uint32_t eff_req_tl;
            if (!has_req_tl) {
                eff_req_tl = base_def_tl;
            } else {
                uint32_t aligned_req = align_up(req_tl, f);
                eff_req_tl = (aligned_req > hw_buf_b) ? (aligned_req - hw_buf_b) : 0U;
            }
            lo_mr = u32_max(ms_to_bytes(bps, 4U, f), burst_b);
            uint32_t hi_def_mr = u32_max(ms_to_bytes(bps, 12U, f), lo_mr);
            uint32_t def_mr = align_up(eff_req_tl / 4U, f);
            if (def_mr < lo_mr) def_mr = lo_mr;
            if (def_mr > hi_def_mr) def_mr = hi_def_mr;

            mr = has_req_min ? align_up(req_min, f) : def_mr;
            if (mr < lo_mr) mr = lo_mr;
            if (mr > max_mr_cap) mr = max_mr_cap;
            if (mr < f) mr = f;

            uint32_t hw_term = sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)mr + (uint64_t)rs_pad, f);
            min_tl = u32_max(ms_to_bytes(bps, 24U, f), u32_max(three_burst, hw_term));
            if (min_tl < f * 4U) min_tl = f * 4U;
            def_tl = u32_max(base_def_tl, min_tl);

            tl = has_req_tl ? eff_req_tl : def_tl;
            min_pb = sat_u32_aligned((uint64_t)burst_b + (uint64_t)rs_pad, f);
        } else {
            lo_mr = u32_max(ms_to_bytes(bps, 5U, f), burst_b);
            uint32_t def_mr = u32_max(ms_to_bytes(bps, 20U, f), lo_mr);
            mr = has_req_min ? align_up(req_min, f) : def_mr;
            if (mr < lo_mr) mr = lo_mr;
            if (mr > max_mr_cap) mr = max_mr_cap;
            if (mr < f) mr = f;

            uint32_t hw_term = sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)mr * 2ULL + (uint64_t)rs_pad, f);
            min_tl = u32_max(ms_to_bytes(bps, 40U, f), u32_max(three_burst, hw_term));
            if (min_tl < f * 4U) min_tl = f * 4U;
            def_tl = u32_max(base_def_tl, min_tl);

            tl = has_req_tl ? align_up(req_tl, f) : def_tl;
            min_pb = sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)f * 8ULL + (uint64_t)rs_pad, f);
        }
    } else {
        /* Tier 3: Normal / Bluetooth A2DP (hw_perf_mode != LOW_LATENCY) — never subtract hw_buf_b */
        uint32_t base_def_tl = sat_u32_aligned(bps / 12ULL, f); /* ~83 ms */
        lo_mr = u32_max(ms_to_bytes(bps, 10U, f), burst_b);
        uint32_t def_mr = u32_max(ms_to_bytes(bps, 20U, f), burst_b);
        mr = has_req_min ? align_up(req_min, f) : def_mr;
        if (mr < lo_mr) mr = lo_mr;
        if (mr > max_mr_cap) mr = max_mr_cap;
        if (mr < f) mr = f;

        uint32_t hw_term = sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)mr * 2ULL + (uint64_t)rs_pad, f);
        min_tl = u32_max(ms_to_bytes(bps, 40U, f), u32_max(three_burst, hw_term));
        if (min_tl < f * 4U) min_tl = f * 4U;
        def_tl = u32_max(base_def_tl, min_tl);

        tl = has_req_tl ? align_up(req_tl, f) : def_tl;
        min_pb = sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)f * 8ULL + (uint64_t)rs_pad, f);
    }

    uint32_t max_tl = align_dn(max_bytes / 2U, f);
    if (max_tl < min_tl) max_tl = align_dn(max_bytes, f);
    if (tl < min_tl) tl = min_tl;
    if (tl > max_tl) tl = max_tl;

    if (early) {
        uint32_t third_tl = align_dn(tl / 3U, f);
        uint32_t two_burst = sat_u32_aligned((uint64_t)burst_b * 2ULL, f);
        uint32_t early_cap = u32_min(third_tl, two_burst);
        if (early_cap < lo_mr) early_cap = lo_mr;
        if (mr > early_cap) mr = early_cap;
    }

    if (mr > tl / 2U) mr = align_dn(tl / 2U, f);
    if (mr < f) mr = f;

    uint32_t max_pb = (tl > mr) ? (tl - mr) : f;
    uint32_t pb;
    if (req_pre == 0U) {
        pb = 0U;
    } else if (req_pre == PA_INVALID_IDX) {
        if (use_half_def_pb) {
            uint32_t half_tl = align_dn(tl / 2U, f);
            pb = u32_min(max_pb, half_tl);
        } else {
            pb = max_pb;
        }
        if (pb < min_pb) pb = min_pb;
    } else {
        pb = align_dn(req_pre, f);
        if (pb < min_pb) pb = min_pb;
    }
    if (pb > max_pb) pb = max_pb;

    uint32_t ml = (req_max == 0U || req_max == PA_INVALID_IDX) ? max_bytes : align_up(req_max, f);
    if (ml < tl) ml = tl;
    if (ml > max_bytes) ml = max_bytes;

    s->maxlength = ml;
    s->tlength = tl;
    s->minreq = mr;
    s->prebuf = pb;
    __atomic_store_n(&s->tlength_frames, tl / f, __ATOMIC_RELEASE);
    __atomic_store_n(&s->prebuf_frames, pb / f, __ATOMIC_RELEASE);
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

void push_frames(struct pa_stream *s, const uint8_t *src, size_t nframes) {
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
