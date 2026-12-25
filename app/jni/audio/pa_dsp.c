/*
 * Lock-free SPSC audio consumer DSP (gain, anti-click ramps, Catmull-Rom
 * resampler), table-driven buffer-attribute tier sizing, and sample conversion.
 */
#include "pabridge_priv.h"

#define RAMP_FRAMES 32U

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

static inline float eval_catmull_rom(const float hist[4][PA_MAX_PLAYBACK_CH], uint8_t ch, float t) {
    float y0 = hist[0][ch], y1 = hist[1][ch];
    float y2 = hist[2][ch], y3 = hist[3][ch];
    float c0 = y1;
    float c1 = 0.5f * (y2 - y0);
    float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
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

static inline int32_t load_host_gain_q16(void) {
    int32_t g = __atomic_load_n(&g_host_gain_q16, __ATOMIC_ACQUIRE);
    if (g < 0) return 0;
    if (g > 65536) return 65536;
    return g;
}

void sync_host_gain_silent(struct pa_stream *s) {
    int32_t target = load_host_gain_q16();
    s->host_gain_cur_q16 = target;
    s->host_gain_start_q16 = target;
    s->host_gain_target_q16 = target;
    s->host_gain_ramp_pos = HOST_GAIN_RAMP_FRAMES;
    s->host_gain_inited = 1;
}

/* Click-free 128-frame linear ramp for host AudioFocus / noisy-mute gain, orthogonal to guest sink gain. */
static void apply_host_gain_ramp(struct pa_stream *s, uint8_t *dst, size_t nframes) {
    if (nframes == 0) return;
    int32_t target = load_host_gain_q16();
    if (!s->host_gain_inited) {
        sync_host_gain_silent(s);
    } else if (target != s->host_gain_target_q16) {
        s->host_gain_start_q16 = s->host_gain_cur_q16;
        s->host_gain_target_q16 = target;
        s->host_gain_ramp_pos = (target == s->host_gain_cur_q16) ? HOST_GAIN_RAMP_FRAMES : 0U;
    }

    uint8_t nch = s->spec.ch;
    size_t i = 0;
    if (s->host_gain_cur_q16 != target) {
        int32_t start = s->host_gain_start_q16;
        int64_t diff = (int64_t)target - (int64_t)start;
        uint32_t pos = s->host_gain_ramp_pos;
        if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
            int16_t *p = (int16_t *)dst;
            for (; i < nframes && pos < HOST_GAIN_RAMP_FRAMES; i++, pos++) {
                int32_t hg = start + (int32_t)((diff * (int64_t)(pos + 1U)) / (int64_t)HOST_GAIN_RAMP_FRAMES);
                for (uint8_t ch = 0; ch < nch; ch++) {
                    p[i * nch + ch] = (int16_t)(((int64_t)p[i * nch + ch] * hg) >> 16);
                }
                s->host_gain_cur_q16 = hg;
            }
        } else {
            float *p = (float *)dst;
            for (; i < nframes && pos < HOST_GAIN_RAMP_FRAMES; i++, pos++) {
                int32_t hg = start + (int32_t)((diff * (int64_t)(pos + 1U)) / (int64_t)HOST_GAIN_RAMP_FRAMES);
                float fg = (float)hg * (1.0f / 65536.0f);
                for (uint8_t ch = 0; ch < nch; ch++) p[i * nch + ch] *= fg;
                s->host_gain_cur_q16 = hg;
            }
        }
        s->host_gain_ramp_pos = pos;
        if (pos >= HOST_GAIN_RAMP_FRAMES) s->host_gain_cur_q16 = target;
    }

    size_t rem = nframes - i;
    if (rem == 0 || target == 65536) return;
    if (target == 0) {
        memset(dst + i * s->frame_out, 0, rem * s->frame_out);
        return;
    }
    size_t rem_samples = rem * nch;
    if (s->out_fmt == AAUDIO_FORMAT_PCM_I16) {
        int16_t *p = (int16_t *)(dst + i * s->frame_out);
        for (size_t k = 0; k < rem_samples; k++) {
            p[k] = (int16_t)(((int64_t)p[k] * target) >> 16);
        }
    } else {
        float *p = (float *)(dst + i * s->frame_out);
        float fg = (float)target * (1.0f / 65536.0f);
        for (size_t k = 0; k < rem_samples; k++) p[k] *= fg;
    }
}

aaudio_data_callback_result_t aaudio_data_cb(AAudioStream *hw, void *ud,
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
        sync_host_gain_silent(s);
    }

    if (__atomic_load_n(&s->corked, __ATOMIC_ACQUIRE) || !s->ring) {
        write_fade_out_silence(s, dst, want);
        sync_host_gain_silent(s);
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
            sync_host_gain_silent(s);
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
                    outp[ch] = f32_to_i16(eval_catmull_rom(s->rs_hist, ch, t) * fgain);
                }
            } else {
                float *outp = (float *)(dst + out_done * s->frame_out);
                for (uint8_t ch = 0; ch < nch; ch++) {
                    outp[ch] = clamp_f32(eval_catmull_rom(s->rs_hist, ch, t) * fgain);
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
        apply_host_gain_ramp(s, dst, out_done);
        save_last_out(s, dst + (out_done - 1) * s->frame_out);
    } else {
        sync_host_gain_silent(s);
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

/* --- Table-driven hardware-aware buffer attribute sizing --- */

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

enum {
    PA_MR_QUARTER_EFF = 0,
    PA_MR_FIXED_OR_QUARTER_60,
    PA_MR_FIXED,
};

struct pa_tier_cfg {
    uint8_t base_def_tl_ms;  /* >0 -> ms_to_bytes(ms); 0 -> bps / 12 (~83 ms) */
    uint8_t sub_hw_buf;      /* subtract hw_buf_b from req_tl for adjust_latency */
    uint8_t lo_mr_ms;        /* minreq lower floor in ms */
    uint8_t mr_mode;         /* PA_MR_* default minreq strategy */
    uint8_t hi_def_mr_ms;    /* upper cap for quarter-based default minreq */
    uint8_t def_mr_ms;       /* fixed default minreq in ms */
    uint8_t min_tl_ms;       /* minimum tlength floor in ms */
    uint8_t tl_use_hw_buf;   /* 0: burst_b + mr*mult + rs_pad; 1: hw_buf_b + mr*mult + rs_pad */
    uint8_t tl_mr_mult;      /* multiplier for mr in min_tl term (1 or 2) */
    uint8_t pb_use_hw_buf;   /* 0: burst_b + rs_pad; 1: hw_buf_b + f*8 + rs_pad */
    uint8_t use_half_def_pb; /* 1: default prebuf = min(max_pb, tl/2); 0: max_pb */
};

static const struct pa_tier_cfg k_tier_cfgs[5] = {
    /* 0: Tier 1a - MMAP + LOW_LATENCY + adjust_latency */
    { 60, 1,  2, PA_MR_QUARTER_EFF,          8,  0, 12, 0, 2, 0, 1 },
    /* 1: Tier 1b - MMAP + LOW_LATENCY + !adjust_latency */
    { 60, 0,  4, PA_MR_FIXED_OR_QUARTER_60, 15, 20, 20, 0, 2, 0, 0 },
    /* 2: Tier 2a - FastMixer / API < 30 + LOW_LATENCY + adjust_latency */
    {  0, 1,  4, PA_MR_QUARTER_EFF,         12,  0, 24, 1, 1, 0, 0 },
    /* 3: Tier 2b - FastMixer / API < 30 + LOW_LATENCY + !adjust_latency */
    {  0, 0,  5, PA_MR_FIXED,                0, 20, 40, 1, 2, 1, 0 },
    /* 4: Tier 3  - Normal / Bluetooth A2DP (!LOW_LATENCY) */
    {  0, 0, 10, PA_MR_FIXED,                0, 20, 40, 1, 2, 1, 0 },
};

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
    int tier_idx = is_low_lat ? ((is_mmap ? 0 : 2) + (adj ? 0 : 1)) : 4;
    const struct pa_tier_cfg *tc = &k_tier_cfgs[tier_idx];

    uint32_t max_mr_cap = align_dn(max_bytes / 4U, f);
    if (max_mr_cap < f) max_mr_cap = f;
    uint32_t three_burst = sat_u32_aligned((uint64_t)burst_b * 3ULL, f);
    uint32_t base_def_tl = tc->base_def_tl_ms ? ms_to_bytes(bps, tc->base_def_tl_ms, f)
                                              : sat_u32_aligned(bps / 12ULL, f);
    uint32_t aligned_req_tl = has_req_tl ? align_up(req_tl, f) : 0U;
    uint32_t eff_req_tl = !has_req_tl ? base_def_tl
        : (tc->sub_hw_buf ? ((aligned_req_tl > hw_buf_b) ? (aligned_req_tl - hw_buf_b) : 0U)
                          : aligned_req_tl);

    uint32_t lo_mr = u32_max(ms_to_bytes(bps, tc->lo_mr_ms, f), burst_b);
    uint32_t def_mr;
    if (tc->mr_mode == PA_MR_QUARTER_EFF) {
        uint32_t hi_def_mr = u32_max(ms_to_bytes(bps, tc->hi_def_mr_ms, f), lo_mr);
        def_mr = align_up(eff_req_tl / 4U, f);
        if (def_mr < lo_mr) def_mr = lo_mr;
        if (def_mr > hi_def_mr) def_mr = hi_def_mr;
    } else if (tc->mr_mode == PA_MR_FIXED_OR_QUARTER_60 && has_req_tl && req_tl <= base_def_tl) {
        uint32_t hi_def_mr = u32_max(ms_to_bytes(bps, tc->hi_def_mr_ms, f), lo_mr);
        def_mr = align_up(req_tl / 4U, f);
        if (def_mr < lo_mr) def_mr = lo_mr;
        if (def_mr > hi_def_mr) def_mr = hi_def_mr;
    } else {
        def_mr = u32_max(ms_to_bytes(bps, tc->def_mr_ms, f), lo_mr);
    }

    uint32_t mr = has_req_min ? align_up(req_min, f) : def_mr;
    if (mr < lo_mr) mr = lo_mr;
    if (mr > max_mr_cap) mr = max_mr_cap;
    if (mr < f) mr = f;

    uint64_t tl_base = tc->tl_use_hw_buf ? (uint64_t)hw_buf_b : (uint64_t)burst_b;
    uint32_t extra_term = sat_u32_aligned(tl_base + (uint64_t)mr * (uint64_t)tc->tl_mr_mult + (uint64_t)rs_pad, f);
    uint32_t min_tl = u32_max(ms_to_bytes(bps, tc->min_tl_ms, f), u32_max(three_burst, extra_term));
    if (min_tl < f * 4U) min_tl = f * 4U;
    uint32_t def_tl = u32_max(base_def_tl, min_tl);
    uint32_t tl = has_req_tl ? eff_req_tl : def_tl;
    uint32_t min_pb = tc->pb_use_hw_buf
        ? sat_u32_aligned((uint64_t)hw_buf_b + (uint64_t)f * 8ULL + (uint64_t)rs_pad, f)
        : sat_u32_aligned((uint64_t)burst_b + (uint64_t)rs_pad, f);

    uint32_t max_tl = align_dn(max_bytes / 2U, f);
    if (max_tl < min_tl) max_tl = align_dn(max_bytes, f);
    if (tl < min_tl) tl = min_tl;
    if (tl > max_tl) tl = max_tl;

    if (s->early_requests != 0) {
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
        pb = tc->use_half_def_pb ? u32_min(max_pb, align_dn(tl / 2U, f)) : max_pb;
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

/* --- Producer sample conversion & SPSC ring push --- */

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

/* --- Record buffer sizing, DSP reset (LPF/peak), and consumer pull/resample --- */

static inline float approx_tan_pi_fnorm(float f_norm) {
    /* 4-term Taylor sin/cos ratio accurate to < 0.002% on f_norm in (0, 0.44], zero libm dependency. */
    float w = 3.14159265f * f_norm;
    float w2 = w * w;
    float sw = w * (1.0f - w2 * ((1.0f / 6.0f) - w2 * ((1.0f / 120.0f) - w2 * (1.0f / 5040.0f))));
    float cw = 1.0f - w2 * (0.5f - w2 * ((1.0f / 24.0f) - w2 * ((1.0f / 720.0f) - w2 * (1.0f / 40320.0f))));
    if (cw < 0.01f) cw = 0.01f;
    return sw / cw;
}

void stream_reset_record_dsp(struct pa_stream *s) {
    if (s->hw_rate > 0 && s->spec.rate > 0) {
        s->rs_step = (((uint64_t)s->hw_rate << 32) + (s->spec.rate / 2U)) / s->spec.rate;
    } else {
        s->rs_step = 1ULL << 32;
    }
    s->rs_frac = 0;
    s->rs_primed = 0;
    memset(s->rs_hist, 0, sizeof(s->rs_hist));
    memset(s->peak_acc, 0, sizeof(s->peak_acc));
    s->peak_rem_hw = 0;

    memset(s->lpf_z1, 0, sizeof(s->lpf_z1));
    memset(s->lpf_z2, 0, sizeof(s->lpf_z2));
    s->lpf_primed = 0;
    if (!s->peak_detect && s->hw_rate > s->spec.rate && s->spec.rate > 0) {
        float f_norm = 0.42f * (float)s->spec.rate / (float)s->hw_rate;
        if (f_norm < 0.001f) f_norm = 0.001f;
        else if (f_norm > 0.44f) f_norm = 0.44f;
        float k = approx_tan_pi_fnorm(f_norm);
        float k2 = k * k;
        float norm = 1.0f / (1.0f + 1.41421356f * k + k2);
        s->lpf_b0 = k2 * norm;
        s->lpf_b1 = 2.0f * s->lpf_b0;
        s->lpf_b2 = s->lpf_b0;
        s->lpf_a1 = 2.0f * (k2 - 1.0f) * norm;
        s->lpf_a2 = (1.0f - 1.41421356f * k + k2) * norm;
        s->lpf_enabled = 1;
    } else {
        s->lpf_enabled = 0;
    }
}

void stream_compute_record_attr(struct pa_stream *s, uint32_t req_max, uint32_t req_frag,
                                uint64_t cap_frames) {
    uint32_t f = s->frame_in ? s->frame_in : 1U;
    uint64_t bps = (uint64_t)s->spec.rate * (uint64_t)f;
    uint32_t hw_r = s->hw_rate ? s->hw_rate : (s->spec.rate ? s->spec.rate : DEFAULT_RATE);
    uint64_t client_cap_f = (cap_frames * (uint64_t)s->spec.rate) / (uint64_t)hw_r;
    if (client_cap_f < 64ULL) client_cap_f = 64ULL;
    uint32_t max_aligned = align_dn(UINT32_MAX, f);
    uint64_t max_bytes64 = client_cap_f * (uint64_t)f;
    uint32_t max_bytes = (max_bytes64 > max_aligned) ? max_aligned : align_dn((uint32_t)max_bytes64, f);
    if (max_bytes < f * 4U) max_bytes = f * 4U;

    uint32_t def_frag = ms_to_bytes(bps, 20U, f);
    if (def_frag < f) def_frag = f;
    uint32_t frag = (req_frag != 0U && req_frag != PA_INVALID_IDX) ? align_up(req_frag, f) : def_frag;
    uint32_t max_frag = align_dn(max_bytes / 2U, f);
    if (max_frag < f) max_frag = f;
    if (frag < f) frag = f;
    if (frag > max_frag) frag = max_frag;
    if (frag > 65536U) frag = align_dn(65536U, f);
    if (frag < f) frag = f;

    uint32_t ml = (req_max == 0U || req_max == PA_INVALID_IDX) ? max_bytes : align_up(req_max, f);
    if (ml < frag) ml = frag;
    if (ml > max_bytes) ml = max_bytes;

    s->maxlength = ml;
    s->fragsize = frag;
}

static inline void read_rec_ring_frame_f32(const struct pa_stream *s, uint64_t frame_idx, float *out) {
    uint64_t idx = frame_idx & (s->ring_cap_frames - 1);
    float hw_s[2] = { 0.0f, 0.0f };
    if (s->hw_fmt == AAUDIO_FORMAT_PCM_FLOAT) {
        const float *p = (const float *)(s->ring + idx * s->hw_frame_bytes);
        for (uint32_t c = 0; c < s->hw_ch && c < 2U; c++) hw_s[c] = clamp_f32(p[c]);
    } else {
        const int16_t *p = (const int16_t *)(s->ring + idx * s->hw_frame_bytes);
        for (uint32_t c = 0; c < s->hw_ch && c < 2U; c++) hw_s[c] = (float)p[c] * (1.0f / 32768.0f);
    }
    uint8_t nch = s->spec.ch;
    if (s->hw_ch == 1U) {
        for (uint8_t c = 0; c < nch; c++) out[c] = (c < 2U) ? hw_s[0] : 0.0f;
    } else {
        if (nch == 1U) {
            out[0] = 0.5f * (hw_s[0] + hw_s[1]);
        } else {
            out[0] = hw_s[0];
            out[1] = hw_s[1];
            for (uint8_t c = 2U; c < nch; c++) out[c] = 0.0f;
        }
    }
}

static inline void read_rec_ring_frame_filtered(struct pa_stream *s, uint64_t frame_idx, float *out) {
    read_rec_ring_frame_f32(s, frame_idx, out);
    if (!s->lpf_enabled) return;
    uint8_t nch = s->spec.ch;
    if (!s->lpf_primed) {
        /* Prime Direct-Form-II-Transposed state at exact DC steady-state to avoid startup thump. */
        float c1 = 1.0f - s->lpf_b0;
        float c2 = s->lpf_b2 - s->lpf_a2;
        for (uint8_t c = 0; c < nch; c++) {
            s->lpf_z1[c] = c1 * out[c];
            s->lpf_z2[c] = c2 * out[c];
        }
        s->lpf_primed = 1;
        return;
    }
    for (uint8_t c = 0; c < nch; c++) {
        float x = out[c];
        float y = s->lpf_b0 * x + s->lpf_z1[c];
        s->lpf_z1[c] = s->lpf_b1 * x - s->lpf_a1 * y + s->lpf_z2[c];
        s->lpf_z2[c] = s->lpf_b2 * x - s->lpf_a2 * y;
        out[c] = y;
    }
}

static inline void write_rec_frame_f32(uint8_t fmt, uint8_t nch, uint8_t *dst,
                                       const float *in, float fgain) {
    switch (fmt) {
    case FMT_S16LE: {
        for (uint8_t c = 0; c < nch; c++) {
            int16_t v = f32_to_i16(in[c] * fgain);
            memcpy(dst + c * 2, &v, 2);
        }
        break;
    }
    case FMT_S16BE: {
        for (uint8_t c = 0; c < nch; c++) {
            uint16_t u = (uint16_t)f32_to_i16(in[c] * fgain);
            dst[c * 2] = (uint8_t)(u >> 8);
            dst[c * 2 + 1] = (uint8_t)(u & 0xFFU);
        }
        break;
    }
    case FMT_U8: {
        for (uint8_t c = 0; c < nch; c++) {
            int32_t v = (int32_t)f32_to_i16(in[c] * fgain);
            int32_t u = (v + 32768) >> 8;
            if (u > 255) u = 255;
            else if (u < 0) u = 0;
            dst[c] = (uint8_t)u;
        }
        break;
    }
    case FMT_F32LE: {
        for (uint8_t c = 0; c < nch; c++) {
            float fv = clamp_f32(in[c] * fgain);
            memcpy(dst + c * 4, &fv, 4);
        }
        break;
    }
    case FMT_F32BE: {
        for (uint8_t c = 0; c < nch; c++) {
            float fv = clamp_f32(in[c] * fgain);
            uint32_t u;
            memcpy(&u, &fv, 4);
            wr_be32(dst + c * 4, u);
        }
        break;
    }
    case FMT_S32LE: {
        for (uint8_t c = 0; c < nch; c++) {
            float fv = clamp_f32(in[c] * fgain);
            double dv = (double)fv * 2147483647.0;
            if (dv > 2147483647.0) dv = 2147483647.0;
            else if (dv < -2147483648.0) dv = -2147483648.0;
            int32_t iv = (int32_t)dv;
            memcpy(dst + c * 4, &iv, 4);
        }
        break;
    }
    case FMT_S24LE: {
        for (uint8_t c = 0; c < nch; c++) {
            float fv = clamp_f32(in[c] * fgain);
            int32_t iv = (int32_t)(fv * 8388607.0f + (fv >= 0.0f ? 0.5f : -0.5f));
            if (iv > 8388607) iv = 8388607;
            else if (iv < -8388608) iv = -8388608;
            uint32_t uv = (uint32_t)iv;
            dst[c * 3 + 0] = (uint8_t)(uv & 0xFFU);
            dst[c * 3 + 1] = (uint8_t)((uv >> 8) & 0xFFU);
            dst[c * 3 + 2] = (uint8_t)((uv >> 16) & 0xFFU);
        }
        break;
    }
    case FMT_S24_32LE: {
        for (uint8_t c = 0; c < nch; c++) {
            float fv = clamp_f32(in[c] * fgain);
            int32_t iv = (int32_t)(fv * 8388607.0f + (fv >= 0.0f ? 0.5f : -0.5f));
            if (iv > 8388607) iv = 8388607;
            else if (iv < -8388608) iv = -8388608;
            uint32_t uv = (uint32_t)iv & 0x00FFFFFFU;
            memcpy(dst + c * 4, &uv, 4);
        }
        break;
    }
    default:
        break;
    }
}

size_t pull_record_frames(struct pa_stream *s, uint8_t *dst, size_t max_out_frames) {
    if (!s->ring || s->ring_cap_frames == 0 || max_out_frames == 0) return 0;
    uint64_t wpos = 0, rpos = 0;
    rec_hub_read_pos(s, &wpos, &rpos);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    if (avail == 0) return 0;

    uint64_t sst = __atomic_load_n(&g_source_state, __ATOMIC_ACQUIRE);
    int32_t g = vol_to_q16(PA_VOL_STATE_VOL(sst), PA_VOL_STATE_MUTED(sst));
    uint64_t in_consumed = 0;
    size_t out_done = 0;

    if (s->peak_detect) {
        float fgain = (float)g * (1.0f / 65536.0f);
        uint8_t nch = s->spec.ch;
        float tmp[PA_MAX_PLAYBACK_CH];
        if (s->hw_rate > s->spec.rate) {
            /* Incremental block peak accumulation: consumes available ring frames immediately
             * so arbitrarily low rates (even 1 Hz @ 192 kHz) never deadlock or overflow. */
            while (out_done < max_out_frames && in_consumed < avail) {
                if (s->peak_rem_hw == 0) {
                    uint64_t step_acc = s->rs_frac + s->rs_step;
                    uint64_t need = step_acc >> 32;
                    if (need == 0) need = 1;
                    s->rs_frac = step_acc & 0xFFFFFFFFULL;
                    s->peak_rem_hw = need;
                    memset(s->peak_acc, 0, sizeof(s->peak_acc));
                }
                uint64_t take = avail - in_consumed;
                if (take > s->peak_rem_hw) take = s->peak_rem_hw;
                for (uint64_t k = 0; k < take; k++) {
                    read_rec_ring_frame_f32(s, rpos + in_consumed, tmp);
                    in_consumed++;
                    for (uint8_t c = 0; c < nch; c++) {
                        float a = tmp[c] >= 0.0f ? tmp[c] : -tmp[c];
                        if (a > s->peak_acc[c]) s->peak_acc[c] = a;
                    }
                }
                s->peak_rem_hw -= take;
                if (s->peak_rem_hw == 0) {
                    write_rec_frame_f32(s->spec.fmt, nch, dst + out_done * s->frame_in, s->peak_acc, fgain);
                    out_done++;
                }
            }
        } else if (s->hw_rate == s->spec.rate) {
            uint64_t pop = avail < max_out_frames ? avail : max_out_frames;
            for (uint64_t i = 0; i < pop; i++) {
                read_rec_ring_frame_f32(s, rpos + i, tmp);
                for (uint8_t c = 0; c < nch; c++) tmp[c] = tmp[c] >= 0.0f ? tmp[c] : -tmp[c];
                write_rec_frame_f32(s->spec.fmt, nch, dst + i * s->frame_in, tmp, fgain);
            }
            in_consumed = pop;
            out_done = (size_t)pop;
        } else {
            /* Upsampling peak_detect (e.g., 8/16 kHz BT SCO HW -> 48 kHz meter): rectified sample-hold. */
            while (out_done < max_out_frames) {
                if (!s->rs_primed) {
                    if (avail - in_consumed < 1) break;
                    read_rec_ring_frame_f32(s, rpos + in_consumed, s->peak_acc);
                    for (uint8_t c = 0; c < nch; c++) {
                        if (s->peak_acc[c] < 0.0f) s->peak_acc[c] = -s->peak_acc[c];
                    }
                    in_consumed++;
                    s->rs_primed = 1;
                    s->rs_frac = 0;
                }
                uint64_t adv = s->rs_frac >> 32;
                if (adv > 0) {
                    if (avail - in_consumed < adv) break;
                    in_consumed += adv - 1;
                    read_rec_ring_frame_f32(s, rpos + in_consumed, s->peak_acc);
                    for (uint8_t c = 0; c < nch; c++) {
                        if (s->peak_acc[c] < 0.0f) s->peak_acc[c] = -s->peak_acc[c];
                    }
                    in_consumed++;
                    s->rs_frac &= 0xFFFFFFFFULL;
                }
                write_rec_frame_f32(s->spec.fmt, nch, dst + out_done * s->frame_in, s->peak_acc, fgain);
                s->rs_frac += s->rs_step;
                out_done++;
            }
        }
    } else if (s->hw_rate == s->spec.rate &&
               s->hw_ch == s->spec.ch && s->hw_fmt == AAUDIO_FORMAT_PCM_I16 && s->spec.fmt == FMT_S16LE) {
        uint64_t pop = avail < max_out_frames ? avail : max_out_frames;
        uint64_t mask = s->ring_cap_frames - 1;
        uint64_t copied = 0;
        while (copied < pop) {
            uint64_t idx = (rpos + copied) & mask;
            uint64_t chunk = s->ring_cap_frames - idx;
            if (chunk > pop - copied) chunk = pop - copied;
            copy_gain_i16((int16_t *)(dst + copied * s->frame_in),
                          (const int16_t *)(s->ring + idx * s->hw_frame_bytes),
                          (size_t)(chunk * s->spec.ch), g);
            copied += chunk;
        }
        in_consumed = pop;
        out_done = (size_t)pop;
    } else if (s->hw_rate == s->spec.rate) {
        float fgain = (float)g * (1.0f / 65536.0f);
        uint64_t pop = avail < max_out_frames ? avail : max_out_frames;
        float tmp[PA_MAX_PLAYBACK_CH];
        for (uint64_t i = 0; i < pop; i++) {
            read_rec_ring_frame_f32(s, rpos + i, tmp);
            write_rec_frame_f32(s->spec.fmt, s->spec.ch, dst + i * s->frame_in, tmp, fgain);
        }
        in_consumed = pop;
        out_done = (size_t)pop;
    } else {
        float fgain = (float)g * (1.0f / 65536.0f);
        uint8_t nch = s->spec.ch;
        float out_f[PA_MAX_PLAYBACK_CH];
        float tmp[PA_MAX_PLAYBACK_CH];
        while (out_done < max_out_frames) {
            if (!s->rs_primed) {
                if (avail - in_consumed < 3) break;
                read_rec_ring_frame_filtered(s, rpos + in_consumed, s->rs_hist[1]);
                memcpy(s->rs_hist[0], s->rs_hist[1], nch * sizeof(float));
                read_rec_ring_frame_filtered(s, rpos + in_consumed + 1, s->rs_hist[2]);
                read_rec_ring_frame_filtered(s, rpos + in_consumed + 2, s->rs_hist[3]);
                in_consumed += 3;
                s->rs_primed = 1;
                s->rs_frac = 0;
            }
            uint64_t adv = s->rs_frac >> 32;
            if (adv > 0) {
                if (avail - in_consumed < adv) break;
                if (adv >= 4ULL) {
                    /* Advance LPF through intermediate samples without redundant rs_hist shifts. */
                    uint64_t skip = adv - 4ULL;
                    if (s->lpf_enabled) {
                        for (uint64_t k = 0; k < skip; k++) {
                            read_rec_ring_frame_filtered(s, rpos + in_consumed + k, tmp);
                        }
                    }
                    in_consumed += skip;
                    for (int h = 0; h < 4; h++) {
                        read_rec_ring_frame_filtered(s, rpos + in_consumed, s->rs_hist[h]);
                        in_consumed++;
                    }
                } else {
                    for (uint64_t k = 0; k < adv; k++) {
                        memcpy(s->rs_hist[0], s->rs_hist[1], nch * sizeof(float));
                        memcpy(s->rs_hist[1], s->rs_hist[2], nch * sizeof(float));
                        memcpy(s->rs_hist[2], s->rs_hist[3], nch * sizeof(float));
                        read_rec_ring_frame_filtered(s, rpos + in_consumed, s->rs_hist[3]);
                        in_consumed++;
                    }
                }
                s->rs_frac &= 0xFFFFFFFFULL;
            }
            float t = (float)s->rs_frac * (1.0f / 4294967296.0f);
            for (uint8_t c = 0; c < nch; c++) {
                out_f[c] = eval_catmull_rom(s->rs_hist, c, t);
            }
            write_rec_frame_f32(s->spec.fmt, nch, dst + out_done * s->frame_in, out_f, fgain);
            s->rs_frac += s->rs_step;
            out_done++;
        }
    }

    if (in_consumed > 0) {
        rec_hub_advance_rpos(s, rpos + in_consumed);
    }
    return out_done;
}
