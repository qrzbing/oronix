#include "pabridge_priv.h"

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

void stream_close_hw(struct pa_stream *s) {
    if (!s->hw) return;
    AAudioStream *hw = s->hw;
    s->hw = NULL;
    s->hw_started = 0;
    AAudioStream_close(hw);
}

int stream_open_hw(struct pa_stream *s) {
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

void stream_compute_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_tl,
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
