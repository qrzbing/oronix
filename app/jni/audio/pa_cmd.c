#include "pabridge_priv.h"

/* --- Command dispatch --- */

static int stream_maybe_request(struct pa_client *c, struct pa_stream *s) {
    if (!s->in_use) return 0;
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail_f = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t avail_bytes = avail_f * s->frame_in + s->partial_in;
    int64_t need = (int64_t)s->tlength - (int64_t)avail_bytes - s->in_flight_req;
    int64_t room = (int64_t)s->maxlength - (int64_t)avail_bytes - s->in_flight_req;
    if (need > room) need = room;
    int prebuf = __atomic_load_n(&s->prebuffering, __ATOMIC_ACQUIRE);
    int drain = __atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE);
    int64_t thresh = prebuf ? (int64_t)s->frame_in : (int64_t)s->minreq;
    uint32_t req = 0;
    if (need >= thresh && !drain) {
        req = (uint32_t)need;
        s->in_flight_req += req;
    }
    if (!req) return 0;
    struct pa_wr w;
    tw_init(&w, CMD_REQUEST, PA_INVALID_IDX);
    tw_u32(&w, s->channel);
    tw_u32(&w, req);
    return client_send(c, &w);
}

static int sink_name_ok(const char *name) {
    return !name || strcmp(name, SINK_NAME) == 0 || strcmp(name, "0") == 0 ||
        strcmp(name, "@DEFAULT_SINK@") == 0;
}

static int source_name_ok(const char *name) {
    return !name || strcmp(name, SOURCE_NAME) == 0 || strcmp(name, "0") == 0 ||
        strcmp(name, "@DEFAULT_SOURCE@") == 0;
}

static int parse_format_list(struct pa_rd *r, struct pa_spec *ss, uint8_t *out_n_formats) {
    uint8_t n_formats = tr_u8(r);
    int got_pcm = 0;
    for (uint8_t fi = 0; fi < n_formats && r->ok; fi++) {
        if (!tr_tag(r, 'f')) break;
        uint8_t enc = tr_u8(r);
        if (!tr_tag(r, 'P')) break;
        struct pa_spec fss = { FMT_S16LE, 2, DEFAULT_RATE };
        int fmt_ok = (enc == 0 || enc == 1); /* ANY or PCM */
        while (r->ok) {
            const char *k = tr_str(r);
            if (!k) break;
            (void)tr_u32(r);
            uint32_t vlen = 0;
            const uint8_t *vd = tr_arb(r, &vlen);
            if (!r->ok || !vd || vlen == 0 || !fmt_ok || got_pcm) continue;
            size_t sl = strnlen((const char *)vd, vlen);
            if (strcmp(k, "format.sample_format") == 0) {
                if (!parse_fmt_name((const char *)vd, sl, &fss.fmt)) fmt_ok = 0;
            } else if (strcmp(k, "format.rate") == 0) {
                char nb[16]; size_t cn = sl < 15 ? sl : 15; memcpy(nb, vd, cn); nb[cn] = '\0';
                unsigned long rv = strtoul(nb, NULL, 10);
                if (rv >= 8000 && rv <= 192000) fss.rate = (uint32_t)rv;
            } else if (strcmp(k, "format.channels") == 0) {
                char nb[16]; size_t cn = sl < 15 ? sl : 15; memcpy(nb, vd, cn); nb[cn] = '\0';
                unsigned long cv2 = strtoul(nb, NULL, 10);
                if (cv2 >= 1 && cv2 <= PA_MAX_PLAYBACK_CH) fss.ch = (uint8_t)cv2;
            }
        }
        if (fmt_ok && !got_pcm) { *ss = fss; got_pcm = 1; }
    }
    if (out_n_formats) *out_n_formats = n_formats;
    return got_pcm;
}

static void fill_source_info(struct pa_client *c, struct pa_wr *w) {
    struct pa_cmap cm = { .ch = 1, .map = { 0 } }; /* MONO */
    uint64_t sst = __atomic_load_n(&g_source_state, __ATOMIC_ACQUIRE);
    uint32_t sv = PA_VOL_STATE_VOL(sst);
    int sm = PA_VOL_STATE_MUTED(sst);
    struct pa_cvol cv = { .ch = 1, .val = { sv } };
    int running = __atomic_load_n(&g_active_record_streams, __ATOMIC_ACQUIRE) > 0;
    tw_u32(w, 0);
    tw_str(w, SOURCE_NAME);
    tw_str(w, "Android Microphone");
    tw_spec(w, FMT_S16LE, 1, DEFAULT_RATE);
    tw_cmap(w, &cm);
    tw_u32(w, PA_INVALID_IDX);
    tw_cvol(w, &cv);
    tw_bool(w, sm);
    tw_u32(w, PA_INVALID_IDX);
    tw_str(w, NULL);
    tw_u64(w, 'U', 20000ULL);
    tw_str(w, "module-aaudio-source.c");
    tw_u32(w, PA_SOURCE_LATENCY | PA_SOURCE_HARDWARE |
              PA_SOURCE_DECIBEL_VOLUME | PA_SOURCE_DYNAMIC_LATENCY);
    if (c->ver >= 13) {
        tw_source_proplist(w);
        tw_u64(w, 'U', 20000ULL);
    }
    if (c->ver >= 15) {
        tw_vol(w, PA_VOL_NORM);
        tw_u32(w, running ? 0U : 1U); /* RUNNING / IDLE */
        tw_u32(w, 65537U);
        tw_u32(w, PA_INVALID_IDX);
    }
    if (c->ver >= 16) {
        tw_u32(w, 0);
        tw_str(w, NULL);
    }
    /* Note: source formats list was introduced in protocol v22 (server speaks v21). */
}

static void fill_source_output_info(struct pa_client *c, struct pa_wr *w, struct pa_stream *s) {
    uint64_t wpos = 0, rpos = 0;
    rec_hub_read_pos(s, &wpos, &rpos);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t buf_us = s->hw_rate ? avail * 1000000ULL / s->hw_rate : 0;
    uint64_t hw_us = s->rec_slot ? rec_hub_hw_latency_us() : 0ULL;
    int corked = __atomic_load_n(&s->corked, __ATOMIC_RELAXED);
    const char *rs_method = s->peak_detect
        ? "peaks"
        : ((s->hw_rate && s->hw_rate != s->spec.rate) ? "catmull-rom" : "copy");
    tw_u32(w, s->si_idx);
    tw_str(w, "oronix-record-stream");
    tw_u32(w, PA_INVALID_IDX);
    tw_u32(w, c->idx);
    tw_u32(w, 0);
    tw_spec(w, s->spec.fmt, s->spec.ch, s->spec.rate);
    tw_cmap(w, &s->cmap);
    tw_u64(w, 'U', buf_us);
    tw_u64(w, 'U', hw_us);
    tw_str(w, rs_method);
    tw_str(w, "protocol-native.c");
    if (c->ver >= 13) tw_empty_proplist(w);
    if (c->ver >= 19) tw_bool(w, corked);
    /* Note: source_output volume/mute/format were introduced in protocol v22 (server speaks v21). */
}

static void fill_sink_info(struct pa_client *c, struct pa_wr *w) {
    struct pa_cmap cm = { .ch = 2, .map = { 1, 2 } }; /* FRONT_LEFT, FRONT_RIGHT */
    uint64_t sst = __atomic_load_n(&g_sink_state, __ATOMIC_ACQUIRE);
    uint32_t sv = PA_VOL_STATE_VOL(sst);
    int sm = PA_VOL_STATE_MUTED(sst);
    struct pa_cvol cv = { .ch = 2, .val = { sv, sv } };
    int running = __atomic_load_n(&g_global_streams, __ATOMIC_RELAXED) > 0;
    tw_u32(w, 0);
    tw_str(w, SINK_NAME);
    tw_str(w, "Android AAudio");
    tw_spec(w, FMT_S16LE, 2, DEFAULT_RATE);
    tw_cmap(w, &cm);
    tw_u32(w, PA_INVALID_IDX);
    tw_cvol(w, &cv);
    tw_bool(w, sm);
    tw_u32(w, PA_INVALID_IDX);
    tw_str(w, NULL);
    tw_u64(w, 'U', 30000ULL);
    tw_str(w, "module-aaudio-sink.c");
    tw_u32(w, 0x0002U | 0x0080U); /* PA_SINK_LATENCY | PA_SINK_DYNAMIC_LATENCY */
    if (c->ver >= 13) {
        tw_empty_proplist(w);
        tw_u64(w, 'U', 30000ULL);
    }
    if (c->ver >= 15) {
        tw_vol(w, PA_VOL_NORM);
        tw_u32(w, running ? 0U : 1U); /* RUNNING / IDLE */
        tw_u32(w, 65537U);
        tw_u32(w, PA_INVALID_IDX);
    }
    if (c->ver >= 16) {
        tw_u32(w, 0);
        tw_str(w, NULL);
    }
    if (c->ver >= 21) {
        tw_u8(w, 1);
        tw_pcm_format_info(w, NULL); /* any PCM */
    }
}

static void fill_sink_input_info(struct pa_client *c, struct pa_wr *w, struct pa_stream *s) {
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    uint64_t avail = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t buf_us = s->spec.rate ? avail * 1000000ULL / s->spec.rate : 0;
    uint64_t hw_us = __atomic_load_n(&s->hw_latency_us, __ATOMIC_RELAXED);
    int muted = s->muted;
    int corked = __atomic_load_n(&s->corked, __ATOMIC_RELAXED);
    tw_u32(w, s->si_idx);
    tw_str(w, "oronix-stream");
    tw_u32(w, PA_INVALID_IDX);
    tw_u32(w, c->idx);
    tw_u32(w, 0);
    tw_spec(w, s->spec.fmt, s->spec.ch, s->spec.rate);
    tw_cmap(w, &s->cmap);
    tw_cvol(w, &s->cvol);
    tw_u64(w, 'U', buf_us);
    tw_u64(w, 'U', hw_us);
    tw_str(w, "copy");
    tw_str(w, "protocol-native.c");
    if (c->ver >= 11) tw_bool(w, muted);
    if (c->ver >= 13) tw_empty_proplist(w);
    if (c->ver >= 19) tw_bool(w, corked);
    if (c->ver >= 20) { tw_bool(w, 1); tw_bool(w, 1); }
    if (c->ver >= 21) tw_pcm_format_info(w, &s->spec);
}

static struct pa_stream *find_chan(struct pa_client *c, uint32_t ch) {
    if (ch >= MAX_CLIENT_STREAMS || !c->streams[ch].in_use || c->streams[ch].is_record) return NULL;
    return &c->streams[ch];
}

static struct pa_stream *find_rec_chan(struct pa_client *c, uint32_t ch) {
    if (ch >= MAX_CLIENT_STREAMS || !c->streams[ch].in_use || !c->streams[ch].is_record) return NULL;
    return &c->streams[ch];
}

static struct pa_stream *find_si(struct pa_client *c, uint32_t si) {
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        if (c->streams[i].in_use && !c->streams[i].is_record && c->streams[i].si_idx == si) {
            return &c->streams[i];
        }
    }
    return NULL;
}

static struct pa_stream *find_so(struct pa_client *c, uint32_t so) {
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        if (c->streams[i].in_use && c->streams[i].is_record && c->streams[i].si_idx == so) {
            return &c->streams[i];
        }
    }
    return NULL;
}

static int cmd_create_playback_stream(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    struct pa_spec ss = {0};
    struct pa_cmap cm = {0};
    struct pa_cvol cv = {0};
    if (c->ver < 13) (void)tr_str(r);
    tr_spec(r, &ss);
    tr_cmap(r, &cm);
    uint32_t sink_idx = tr_u32(r);
    const char *sink_name = tr_str(r);
    uint32_t req_max = tr_u32(r);
    int corked = tr_bool(r);
    uint32_t req_tl = tr_u32(r);
    uint32_t req_pre = tr_u32(r);
    uint32_t req_min = tr_u32(r);
    (void)tr_u32(r); /* syncid */
    tr_cvol(r, &cv);
    int fix_fmt = 0, fix_rate = 0, fix_ch = 0, muted = 0, vol_set = 1;
    int adjust_latency = 0, early_requests = 0;
    if (c->ver >= 12) {
        (void)tr_bool(r); (void)tr_bool(r); /* no_remap, no_remix */
        fix_fmt = tr_bool(r); fix_rate = tr_bool(r); fix_ch = tr_bool(r);
        (void)tr_bool(r); (void)tr_bool(r); /* no_move, variable_rate */
    }
    if (c->ver >= 13) {
        muted = tr_bool(r);
        adjust_latency = tr_bool(r);
        tr_skip_proplist(r);
    }
    if (c->ver >= 14) {
        vol_set = tr_bool(r);
        early_requests = tr_bool(r);
    }
    if (c->ver >= 15) {
        (void)tr_bool(r); (void)tr_bool(r); (void)tr_bool(r);
    }
    if (c->ver >= 17) (void)tr_bool(r); /* relative_volume */
    if (c->ver >= 18) (void)tr_bool(r); /* passthrough */
    uint8_t n_formats = 0;
    int got_pcm = 0;
    if (c->ver >= 21) {
        got_pcm = parse_format_list(r, &ss, &n_formats);
    }
    if (!r->ok) return -1;
    if (n_formats > 0 && !got_pcm) return send_err(c, tag, ERR_NOTSUPPORTED);
    if ((sink_idx != 0 && sink_idx != PA_INVALID_IDX) || !sink_name_ok(sink_name)) {
        return send_err(c, tag, ERR_NOENTITY);
    }
    if (fix_fmt) ss.fmt = FMT_S16LE;
    if (fix_rate) ss.rate = DEFAULT_RATE;
    if (fix_ch) { ss.ch = 2; cm.ch = 2; cm.map[0] = 1; cm.map[1] = 2; }
    aaudio_format_t out_fmt;
    uint32_t out_bps = 0;
    uint32_t in_bps = fmt_info(ss.fmt, &out_fmt, &out_bps);
    if (!in_bps || ss.ch == 0 || ss.ch > PA_MAX_PLAYBACK_CH || ss.rate < 8000 || ss.rate > 192000) {
        return send_err(c, tag, ERR_NOTSUPPORTED);
    }
    if (cm.ch != ss.ch) {
        cm.ch = ss.ch;
        if (ss.ch == 1) cm.map[0] = 0;
        else for (uint8_t i = 0; i < ss.ch; i++) cm.map[i] = (uint8_t)(i + 1);
    }
    int slot = -1;
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        if (!c->streams[i].in_use) { slot = i; break; }
    }
    if (slot < 0 || __atomic_add_fetch(&g_global_streams, 1, __ATOMIC_RELAXED) > MAX_GLOBAL_STREAMS) {
        if (slot >= 0) __atomic_sub_fetch(&g_global_streams, 1, __ATOMIC_RELAXED);
        return send_err(c, tag, ERR_BUSY);
    }

    struct pa_stream *s = &c->streams[slot];
    memset(s, 0, sizeof(*s));
    s->in_use = 1;
    s->channel = (uint32_t)slot;
    s->si_idx = c->idx * 16U + (uint32_t)slot;
    s->client = c;
    s->spec = ss;
    s->cmap = cm;
    if (vol_set && cv.ch == ss.ch) {
        s->cvol = cv;
    } else {
        s->cvol.ch = ss.ch;
        for (uint8_t i = 0; i < ss.ch; i++) s->cvol.val[i] = PA_VOL_NORM;
    }
    s->muted = muted;
    s->gain_q16 = vol_to_q16(cvol_avg(&s->cvol), muted);
    s->out_fmt = out_fmt;
    s->in_bps = in_bps;
    s->out_bps = out_bps;
    s->frame_in = ss.ch * in_bps;
    s->frame_out = ss.ch * out_bps;

    uint64_t half_sec = (uint64_t)ss.rate * s->frame_in / 2;
    uint64_t want_bytes = (req_max != 0 && req_max != PA_INVALID_IDX) ? req_max : half_sec;
    if (want_bytes < half_sec) want_bytes = half_sec;
    if (req_tl != 0 && req_tl != PA_INVALID_IDX && (uint64_t)req_tl * 2 > want_bytes) want_bytes = (uint64_t)req_tl * 2;
    if (want_bytes < 65536) want_bytes = 65536;
    uint64_t max_in = (uint64_t)MAX_RING_BYTES * s->frame_in / s->frame_out;
    if (want_bytes > max_in) want_bytes = max_in;
    uint64_t cap_f = next_pow2(want_bytes / s->frame_in);
    while (cap_f * s->frame_out > MAX_RING_BYTES && cap_f > 256) cap_f >>= 1;
    s->ring_cap_frames = cap_f;
    s->ring = calloc((size_t)cap_f, s->frame_out);
    if (!s->ring) { stream_destroy(s); return send_err(c, tag, ERR_INTERNAL); }

    s->req_max = req_max;
    s->req_tl = req_tl;
    s->req_pre = req_pre;
    s->req_min = req_min;
    s->adjust_latency = adjust_latency ? 1 : 0;
    s->early_requests = early_requests ? 1 : 0;

    /* Open AAudio before computing buffer attrs so tlength/prebuf respect actual burst & HW FIFO. */
    if (stream_open_hw(s) != 0) {
        stream_destroy(s);
        return send_err(c, tag, ERR_INTERNAL);
    }
    stream_compute_attr(s, s->req_max, s->req_tl, s->req_pre, s->req_min, cap_f);
    __atomic_store_n(&s->corked, corked, __ATOMIC_RELEASE);
    __atomic_store_n(&s->prebuffering, s->prebuf_frames > 0 ? 1 : 0, __ATOMIC_RELEASE);
    s->in_flight_req = s->tlength;
    if (!corked) stream_set_active(s, 1);
    stream_ensure_started(s);

    uint64_t sink_cfg_us = s->hw_rate ? (uint64_t)s->hw_buf_frames * 1000000ULL / s->hw_rate : 30000ULL;
    LOGI("Opened playback stream si=%u ch=%u fmt=%u rate=%u->%u perf=%d mmap=%d adj=%d early=%d burst=%u hwbuf=%u tl=%u mr=%u pb=%u corked=%d",
         s->si_idx, ss.ch, ss.fmt, ss.rate, s->hw_rate, s->hw_perf_mode, s->hw_mmap,
         s->adjust_latency, s->early_requests,
         s->hw_burst_frames, s->hw_buf_frames, s->tlength, s->minreq, s->prebuf, corked);

    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u32(&w, s->channel);
    tw_u32(&w, s->si_idx);
    tw_u32(&w, s->tlength); /* initial requested bytes */
    if (c->ver >= 9) {
        tw_u32(&w, s->maxlength);
        tw_u32(&w, s->tlength);
        tw_u32(&w, s->prebuf);
        tw_u32(&w, s->minreq);
    }
    if (c->ver >= 12) {
        tw_spec(&w, ss.fmt, ss.ch, ss.rate);
        tw_cmap(&w, &cm);
        tw_u32(&w, 0);
        tw_str(&w, SINK_NAME);
        tw_bool(&w, 0);
    }
    if (c->ver >= 13) tw_u64(&w, 'U', sink_cfg_us);
    if (c->ver >= 21) tw_pcm_format_info(&w, &ss);
    return client_send(c, &w);
}

static int cmd_flush_playback_stream(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    uint32_t ch = tr_u32(r);
    if (!r->ok) return -1;
    struct pa_stream *s = find_chan(c, ch);
    if (!s) return send_err(c, tag, ERR_NOENTITY);
    int hw_quiesced = 1;
    if (s->hw) {
        aaudio_stream_state_t st = AAUDIO_STREAM_STATE_UNKNOWN;
        if (s->hw_started) {
            AAudioStream_requestPause(s->hw);
            AAudioStream_waitForStateChange(s->hw, AAUDIO_STREAM_STATE_PAUSING, &st, 40000000LL);
            s->hw_started = 0;
        }
        AAudioStream_requestFlush(s->hw);
        AAudioStream_waitForStateChange(s->hw, AAUDIO_STREAM_STATE_FLUSHING, &st, 40000000LL);
        st = AAudioStream_getState(s->hw);
        hw_quiesced = (st == AAUDIO_STREAM_STATE_OPEN || st == AAUDIO_STREAM_STATE_PAUSED ||
                       st == AAUDIO_STREAM_STATE_FLUSHED || st == AAUDIO_STREAM_STATE_STOPPED);
    }
    uint32_t dtag = 0;
    int had_drain = 0;
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    __atomic_store_n(&s->flush_to_frames, wpos, __ATOMIC_RELEASE);
    __atomic_fetch_add(&s->flush_gen, 1, __ATOMIC_RELEASE);
    if (hw_quiesced) {
        __atomic_store_n(&s->rpos_frames, wpos, __ATOMIC_RELEASE);
        s->rs_primed = 0;
        s->rs_frac = 0;
        s->need_fade_in = 1;
        memset(s->last_out, 0, sizeof(s->last_out));
    }
    s->partial_in = 0;
    __atomic_store_n(&s->prebuffering, s->prebuf_frames > 0 ? 1 : 0, __ATOMIC_RELEASE);
    __atomic_store_n(&s->underrun_frames, 0, __ATOMIC_RELAXED);
    if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
        had_drain = 1; dtag = s->drain_tag;
        __atomic_store_n(&s->drain_pending, 0, __ATOMIC_RELEASE);
        __atomic_store_n(&s->drain_done, 0, __ATOMIC_RELEASE);
    }
    if (had_drain && send_ack(c, dtag) != 0) return -1;
    if (send_ack(c, tag) != 0) return -1;
    stream_ensure_started(s);
    return stream_maybe_request(c, s);
}

static int cmd_get_playback_latency(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    uint32_t ch = tr_u32(r);
    uint32_t tv_s = 0, tv_u = 0;
    tr_tv(r, &tv_s, &tv_u);
    if (!r->ok) return -1;
    struct pa_stream *s = find_chan(c, ch);
    if (!s) return send_err(c, tag, ERR_NOENTITY);
    struct timeval now; gettimeofday(&now, NULL);
    uint64_t sink_us = __atomic_load_n(&s->hw_latency_us, __ATOMIC_RELAXED);
    uint64_t ur_f = __atomic_load_n(&s->underrun_frames, __ATOMIC_RELAXED);
    uint64_t pf_f = __atomic_load_n(&s->playing_frames, __ATOMIC_RELAXED);
    int playing = (!__atomic_load_n(&s->corked, __ATOMIC_RELAXED)
                   && !__atomic_load_n(&s->prebuffering, __ATOMIC_RELAXED)
                   && ur_f == 0 && s->hw_started);
    uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
    uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
    int64_t wi = (int64_t)(wpos * s->frame_in + s->partial_in);
    int64_t ri = (int64_t)(rpos * s->frame_in);
    uint64_t ur = ur_f * s->frame_in;
    uint64_t pf = playing ? pf_f * s->frame_in : 0;
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u64(&w, 'U', sink_us);
    tw_u64(&w, 'U', 0);
    tw_bool(&w, playing);
    tw_tv(&w, tv_s, tv_u);
    tw_tv(&w, (uint32_t)now.tv_sec, (uint32_t)now.tv_usec);
    tw_u64(&w, 'r', (uint64_t)wi);
    tw_u64(&w, 'r', (uint64_t)ri);
    if (c->ver >= 13) {
        tw_u64(&w, 'R', ur);
        tw_u64(&w, 'R', pf);
    }
    return client_send(c, &w);
}

static int cmd_set_buffer_attr(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    uint32_t ch = tr_u32(r);
    uint32_t ml = tr_u32(r), tl = tr_u32(r), pb = tr_u32(r), mr = tr_u32(r);
    int adjust_latency = 0, early_requests = 0;
    if (c->ver >= 13) adjust_latency = tr_bool(r);
    if (c->ver >= 14) early_requests = tr_bool(r);
    if (!r->ok) return -1;
    struct pa_stream *s = find_chan(c, ch);
    if (!s) return send_err(c, tag, ERR_NOENTITY);
    s->req_max = ml;
    s->req_tl = tl;
    s->req_pre = pb;
    s->req_min = mr;
    if (c->ver >= 13) s->adjust_latency = adjust_latency ? 1 : 0;
    if (c->ver >= 14) s->early_requests = early_requests ? 1 : 0;
    stream_compute_attr(s, s->req_max, s->req_tl, s->req_pre, s->req_min, s->ring_cap_frames);
    if (s->prebuf_frames == 0) {
        __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
        stream_ensure_started(s);
    }
    uint64_t sink_cfg_us = s->hw_rate ? (uint64_t)s->hw_buf_frames * 1000000ULL / s->hw_rate : 30000ULL;
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u32(&w, s->maxlength);
    tw_u32(&w, s->tlength);
    tw_u32(&w, s->prebuf);
    tw_u32(&w, s->minreq);
    if (c->ver >= 13) tw_u64(&w, 'U', sink_cfg_us);
    if (client_send(c, &w) != 0) return -1;
    return stream_maybe_request(c, s);
}

static int cmd_create_record_stream(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    struct pa_spec ss = {0};
    struct pa_cmap cm = {0};
    if (c->ver < 13) (void)tr_str(r);
    tr_spec(r, &ss);
    tr_cmap(r, &cm);
    uint32_t source_idx = tr_u32(r);
    const char *source_name = tr_str(r);
    uint32_t req_max = tr_u32(r);
    int corked = tr_bool(r);
    uint32_t req_frag = tr_u32(r);
    int fix_fmt = 0, fix_rate = 0, fix_ch = 0;
    int peak_detect = 0, adjust_latency = 0, early_requests = 0;
    uint32_t direct_on_input = PA_INVALID_IDX;
    if (c->ver >= 12) {
        (void)tr_bool(r); (void)tr_bool(r); /* no_remap, no_remix */
        fix_fmt = tr_bool(r); fix_rate = tr_bool(r); fix_ch = tr_bool(r);
        (void)tr_bool(r); (void)tr_bool(r); /* no_move, variable_rate */
    }
    if (c->ver >= 13) {
        peak_detect = tr_bool(r);
        adjust_latency = tr_bool(r);
        tr_skip_proplist(r);
        direct_on_input = tr_u32(r);
    }
    if (c->ver >= 14) {
        early_requests = tr_bool(r);
    }
    if (c->ver >= 15) {
        (void)tr_bool(r); (void)tr_bool(r); /* dont_inhibit_auto_suspend, fail_on_suspend */
    }
    /* Note: record stream formats/volume/mute were introduced in protocol v22 (server speaks v21). */
    if (!r->ok) return -1;
    uint64_t mst = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
    if (!PA_MIC_STATE_ENABLED(mst)) {
        return send_err(c, tag, ERR_NOENTITY);
    }
    if (direct_on_input != PA_INVALID_IDX) {
        return send_err(c, tag, ERR_NOTSUPPORTED);
    }
    if ((source_idx != 0 && source_idx != PA_INVALID_IDX) || !source_name_ok(source_name)) {
        return send_err(c, tag, ERR_NOENTITY);
    }
    if (fix_fmt) ss.fmt = FMT_S16LE;
    if (fix_rate) ss.rate = DEFAULT_RATE;
    if (fix_ch) { ss.ch = 1; cm.ch = 1; cm.map[0] = 0; }
    aaudio_format_t out_fmt;
    uint32_t out_bps = 0;
    uint32_t in_bps = fmt_info(ss.fmt, &out_fmt, &out_bps);
    uint32_t min_rate = peak_detect ? 1U : 8000U;
    if (!in_bps || ss.ch == 0 || ss.ch > PA_MAX_PLAYBACK_CH || ss.rate < min_rate || ss.rate > 192000) {
        return send_err(c, tag, ERR_NOTSUPPORTED);
    }
    if (cm.ch != ss.ch) {
        cm.ch = ss.ch;
        if (ss.ch == 1) cm.map[0] = 0;
        else for (uint8_t i = 0; i < ss.ch; i++) cm.map[i] = (uint8_t)(i + 1);
    }

    int slot = -1;
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        if (!c->streams[i].in_use) { slot = i; break; }
    }
    if (slot < 0 || __atomic_add_fetch(&g_global_record_streams, 1, __ATOMIC_RELAXED) > MAX_GLOBAL_RECORD_STREAMS) {
        if (slot >= 0) __atomic_sub_fetch(&g_global_record_streams, 1, __ATOMIC_RELAXED);
        return send_err(c, tag, ERR_BUSY);
    }

    struct pa_stream *s = &c->streams[slot];
    memset(s, 0, sizeof(*s));
    s->in_use = 1;
    s->is_record = 1;
    s->peak_detect = peak_detect ? 1 : 0;
    s->opened_mic_epoch = PA_MIC_STATE_EPOCH(mst);
    s->channel = (uint32_t)slot;
    s->si_idx = c->idx * 16U + (uint32_t)slot;
    s->client = c;
    s->spec = ss;
    s->cmap = cm;
    s->out_fmt = out_fmt;
    s->in_bps = in_bps;
    s->out_bps = out_bps;
    s->frame_in = ss.ch * in_bps;
    s->frame_out = ss.ch * out_bps;
    s->req_max = req_max;
    s->req_frag = req_frag;
    s->adjust_latency = adjust_latency ? 1 : 0;
    s->early_requests = early_requests ? 1 : 0;
    __atomic_store_n(&s->corked, corked, __ATOMIC_RELEASE);

    if (!corked) {
        if (rec_hub_subscribe(s) != 0) {
            stream_destroy(s);
            return send_err(c, tag, ERR_INTERNAL);
        }
        /* Re-verify mic kill-switch after blocking AAudio openStream IPC (prevents TOCTOU race). */
        uint64_t mst2 = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
        if (!PA_MIC_STATE_ENABLED(mst2) || PA_MIC_STATE_EPOCH(mst2) != s->opened_mic_epoch) {
            stream_destroy(s);
            return send_err(c, tag, ERR_NOENTITY);
        }
    } else {
        /* Corked record stream stays dormant without touching mic hardware until uncorked. */
        uint32_t nom_rate = DEFAULT_RATE, nom_burst = DEFAULT_RATE / 50U;
        rec_hub_get_nominal_hw(&nom_rate, &nom_burst);
        s->hw_rate = nom_rate;
        s->hw_burst_frames = nom_burst;
        uint64_t nom_cap = next_pow2((uint64_t)nom_rate / 2ULL);
        stream_reset_record_dsp(s);
        stream_compute_record_attr(s, s->req_max, s->req_frag, nom_cap);
    }

    uint64_t source_cfg_us = s->hw_rate ? (uint64_t)s->hw_burst_frames * 1000000ULL / s->hw_rate : 20000ULL;
    LOGI("Opened record stream so=%u ch=%u(hw=%u) fmt=%u rate=%u(hw=%u) perf=%d frag=%u max=%u corked=%d peak=%d",
         s->si_idx, ss.ch, s->hw_ch, ss.fmt, ss.rate, s->hw_rate, s->hw_perf_mode,
         s->fragsize, s->maxlength, corked, s->peak_detect);

    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u32(&w, s->channel);
    tw_u32(&w, s->si_idx);
    if (c->ver >= 9) {
        tw_u32(&w, s->maxlength);
        tw_u32(&w, s->fragsize);
    }
    if (c->ver >= 12) {
        tw_spec(&w, ss.fmt, ss.ch, ss.rate);
        tw_cmap(&w, &cm);
        tw_u32(&w, 0);
        tw_str(&w, SOURCE_NAME);
        tw_bool(&w, 0);
    }
    if (c->ver >= 13) tw_u64(&w, 'U', source_cfg_us);
    return client_send(c, &w);
}

static int cmd_get_record_latency(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    uint32_t ch = tr_u32(r);
    uint32_t tv_s = 0, tv_u = 0;
    tr_tv(r, &tv_s, &tv_u);
    if (!r->ok) return -1;
    struct pa_stream *s = find_rec_chan(c, ch);
    if (!s) return send_err(c, tag, ERR_NOENTITY);
    struct timeval now; gettimeofday(&now, NULL);
    uint64_t source_us = s->rec_slot ? rec_hub_hw_latency_us() : 0ULL;
    int playing = (!__atomic_load_n(&s->corked, __ATOMIC_RELAXED) &&
                   s->rec_slot != NULL && rec_hub_hw_running());
    uint64_t wpos = 0, rpos = 0;
    rec_hub_read_pos(s, &wpos, &rpos);
    uint64_t pending_hw = (wpos > rpos) ? (wpos - rpos) : 0;
    uint64_t pending_client_f = s->hw_rate ? (pending_hw * (uint64_t)s->spec.rate) / (uint64_t)s->hw_rate : pending_hw;
    uint64_t ri_u = s->rec_read_bytes;
    uint64_t wi_u = ri_u + pending_client_f * (uint64_t)s->frame_in;
    if (wi_u < s->rec_write_hwm) wi_u = s->rec_write_hwm;
    else s->rec_write_hwm = wi_u;
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u64(&w, 'U', 0);
    tw_u64(&w, 'U', source_us);
    tw_bool(&w, playing);
    tw_tv(&w, tv_s, tv_u);
    tw_tv(&w, (uint32_t)now.tv_sec, (uint32_t)now.tv_usec);
    tw_u64(&w, 'r', wi_u);
    tw_u64(&w, 'r', ri_u);
    return client_send(c, &w);
}

static int cmd_set_record_buffer_attr(struct pa_client *c, uint32_t tag, struct pa_rd *r) {
    uint32_t ch = tr_u32(r);
    uint32_t ml = tr_u32(r);
    uint32_t frag = tr_u32(r);
    int adjust_latency = 0, early_requests = 0;
    if (c->ver >= 13) adjust_latency = tr_bool(r);
    if (c->ver >= 14) early_requests = tr_bool(r);
    if (!r->ok) return -1;
    struct pa_stream *s = find_rec_chan(c, ch);
    if (!s) return send_err(c, tag, ERR_NOENTITY);
    s->req_max = ml;
    s->req_frag = frag;
    if (c->ver >= 13) s->adjust_latency = adjust_latency ? 1 : 0;
    if (c->ver >= 14) s->early_requests = early_requests ? 1 : 0;
    uint64_t cap = s->ring_cap_frames ? s->ring_cap_frames : next_pow2((uint64_t)(s->hw_rate ? s->hw_rate : DEFAULT_RATE) / 2ULL);
    stream_compute_record_attr(s, s->req_max, s->req_frag, cap);
    rec_hub_update_slot_wake(s);
    uint64_t source_cfg_us = s->hw_rate ? (uint64_t)s->hw_burst_frames * 1000000ULL / s->hw_rate : 20000ULL;
    struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
    tw_u32(&w, s->maxlength);
    tw_u32(&w, s->fragsize);
    if (c->ver >= 13) tw_u64(&w, 'U', source_cfg_us);
    return client_send(c, &w);
}

int handle_cmd(struct pa_client *c) {
    struct pa_rd r = { c->in_buf, c->in_len, 0, 1 };
    uint32_t cmd = tr_u32(&r);
    uint32_t tag = tr_u32(&r);
    if (!r.ok) return -1;

    if (cmd == CMD_AUTH) {
        uint32_t raw_ver = tr_u32(&r);
        uint32_t clen = 0;
        const uint8_t *ck = tr_arb(&r, &clen);
        if (!r.ok || clen != PA_COOKIE_LEN) return -1;
        uint32_t ver = raw_ver & PA_VER_MASK;
        if (ver < 8) return send_err(c, tag, ERR_VERSION);
        uint8_t diff = 0;
        for (int i = 0; i < PA_COOKIE_LEN; i++) diff |= ck[i] ^ g_cookie[i];
        if (diff != 0) {
            LOGW("Rejected client with invalid PulseAudio cookie");
            send_err(c, tag, ERR_ACCESS);
            return -1;
        }
        c->ver = ver < PA_PROTO_VER ? ver : PA_PROTO_VER;
        c->authorized = 1;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, PA_PROTO_VER); /* no SHM (0x80000000) or memfd (0x40000000) flags */
        return client_send(c, &w);
    }

    if (!c->authorized) return send_err(c, tag, ERR_ACCESS);

    switch (cmd) {
    case CMD_SET_CLIENT_NAME: {
        if (c->ver < 13) (void)tr_str(&r); else tr_skip_proplist(&r);
        if (!r.ok) return -1;
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        if (c->ver >= 13) tw_u32(&w, c->idx);
        return client_send(c, &w);
    }
    case CMD_GET_SERVER_INFO: {
        struct pa_cmap cm = { .ch = 2, .map = { 1, 2 } };
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_str(&w, "pulseaudio");
        tw_str(&w, "17.0.0-oronix");
        tw_str(&w, "root");
        tw_str(&w, "localhost");
        tw_spec(&w, FMT_S16LE, 2, DEFAULT_RATE);
        tw_str(&w, SINK_NAME);
        tw_str(&w, PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ? SOURCE_NAME : NULL);
        tw_u32(&w, g_server_cookie);
        if (c->ver >= 15) tw_cmap(&w, &cm);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INFO: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_info(c, &w);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_info(c, &w);
        return client_send(c, &w);
    }
    case CMD_LOOKUP_SINK: {
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if (!sink_name_ok(name)) return send_err(c, tag, ERR_NOENTITY);
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, 0);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INPUT_INFO: {
        uint32_t si = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_sink_input_info(c, &w, s);
        return client_send(c, &w);
    }
    case CMD_GET_SINK_INPUT_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
            if (c->streams[i].in_use && !c->streams[i].is_record) {
                fill_sink_input_info(c, &w, &c->streams[i]);
            }
        }
        return client_send(c, &w);
    }
    case CMD_GET_SOURCE_OUTPUT_INFO: {
        uint32_t so = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_so(c, so);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_source_output_info(c, &w, s);
        return client_send(c, &w);
    }
    case CMD_GET_SOURCE_OUTPUT_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
            if (c->streams[i].in_use && c->streams[i].is_record) {
                fill_source_output_info(c, &w, &c->streams[i]);
            }
        }
        return client_send(c, &w);
    }
    case CMD_STAT: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        for (int i = 0; i < 5; i++) tw_u32(&w, 0);
        return client_send(c, &w);
    }
    case CMD_LOOKUP_SOURCE: {
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if (!name) return send_err(c, tag, ERR_INVALID);
        if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) || !source_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        tw_u32(&w, 0);
        return client_send(c, &w);
    }
    case CMD_GET_SOURCE_INFO: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ||
            (idx != 0 && idx != PA_INVALID_IDX) || !source_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        fill_source_info(c, &w);
        return client_send(c, &w);
    }
    case CMD_GET_SOURCE_INFO_LIST: {
        struct pa_wr w; tw_init(&w, CMD_REPLY, tag);
        if (PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE))) {
            fill_source_info(c, &w);
        }
        return client_send(c, &w);
    }
    case CMD_SUBSCRIBE: {
        uint32_t mask = tr_u32(&r);
        if (!r.ok) return -1;
        uint32_t prev_mask = c->sub_mask;
        c->sub_mask = mask;
        if (prev_mask == 0U && mask != 0U) {
            c->seen_mic_state = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
        }
        return send_ack(c, tag);
    }
    case CMD_SET_SOURCE_VOLUME: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        struct pa_cvol cv; tr_cvol(&r, &cv);
        if (!r.ok) return -1;
        if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ||
            (idx != 0 && idx != PA_INVALID_IDX) || !source_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        pa_source_set_vol(cvol_avg(&cv));
        pa_mic_state_bump_vgen();
        wake_all_clients();
        return send_ack(c, tag);
    }
    case CMD_SET_SOURCE_MUTE: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        int m = tr_bool(&r);
        if (!r.ok) return -1;
        if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ||
            (idx != 0 && idx != PA_INVALID_IDX) || !source_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        pa_source_set_mute(m);
        pa_mic_state_bump_vgen();
        wake_all_clients();
        return send_ack(c, tag);
    }
    case CMD_SET_DEFAULT_SOURCE: {
        const char *name = tr_str(&r);
        if (!r.ok) return -1;
        if (!PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ||
            !source_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        return send_ack(c, tag);
    }
    case CMD_MOVE_SOURCE_OUTPUT: {
        uint32_t so = tr_u32(&r);
        uint32_t dest_idx = tr_u32(&r);
        const char *dest_name = tr_str(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_so(c, so);
        if (!s || !PA_MIC_STATE_ENABLED(__atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE)) ||
            (dest_idx != 0 && dest_idx != PA_INVALID_IDX) || !source_name_ok(dest_name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        return send_ack(c, tag);
    }
    case CMD_GET_MODULE_INFO_LIST:
    case CMD_GET_CLIENT_INFO_LIST:
    case CMD_GET_SAMPLE_INFO_LIST:
    case CMD_GET_CARD_INFO_LIST:
    case CMD_SET_DEFAULT_SINK:
    case CMD_SET_PLAYBACK_STREAM_NAME:
    case CMD_SET_RECORD_STREAM_NAME:
    case CMD_UPDATE_PLAYBACK_STREAM_PROPLIST:
    case CMD_UPDATE_RECORD_STREAM_PROPLIST:
    case CMD_UPDATE_CLIENT_PROPLIST:
    case CMD_REMOVE_PLAYBACK_STREAM_PROPLIST:
    case CMD_REMOVE_RECORD_STREAM_PROPLIST:
    case CMD_REMOVE_CLIENT_PROPLIST:
    case CMD_SET_SINK_PORT:
    case CMD_SET_SOURCE_PORT:
        return send_ack(c, tag);
    case CMD_SET_SINK_VOLUME: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        struct pa_cvol cv; tr_cvol(&r, &cv);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        pa_sink_set_vol(cvol_avg(&cv));
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_MUTE: {
        uint32_t idx = tr_u32(&r);
        const char *name = tr_str(&r);
        int m = tr_bool(&r);
        if (!r.ok) return -1;
        if ((idx != 0 && idx != PA_INVALID_IDX) || !sink_name_ok(name)) {
            return send_err(c, tag, ERR_NOENTITY);
        }
        pa_sink_set_mute(m);
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_INPUT_VOLUME: {
        uint32_t si = tr_u32(&r);
        struct pa_cvol cv; tr_cvol(&r, &cv);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        s->cvol = cv;
        __atomic_store_n(&s->gain_q16, vol_to_q16(cvol_avg(&cv), s->muted), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_SET_SINK_INPUT_MUTE: {
        uint32_t si = tr_u32(&r);
        int m = tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_si(c, si);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        s->muted = m;
        __atomic_store_n(&s->gain_q16, vol_to_q16(cvol_avg(&s->cvol), m), __ATOMIC_RELAXED);
        return send_ack(c, tag);
    }
    case CMD_CREATE_PLAYBACK_STREAM:
        return cmd_create_playback_stream(c, tag, &r);
    case CMD_DELETE_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        stream_destroy(s);
        return send_ack(c, tag);
    }
    case CMD_CORK_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        int cork = tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        __atomic_store_n(&s->corked, cork, __ATOMIC_RELEASE);
        if (cork) __atomic_store_n(&s->underrun_frames, 0, __ATOMIC_RELAXED);
        if (cork && s->hw && s->hw_started) {
            AAudioStream_requestPause(s->hw);
            s->hw_started = 0;
        }
        if (cork) {
            stream_set_active(s, 0);
        } else {
            stream_set_active(s, 1);
            stream_ensure_started(s);
        }
        return send_ack(c, tag);
    }
    case CMD_FLUSH_PLAYBACK_STREAM:
        return cmd_flush_playback_stream(c, tag, &r);
    case CMD_TRIGGER_PLAYBACK_STREAM:
    case CMD_PREBUF_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        if (cmd == CMD_TRIGGER_PLAYBACK_STREAM) {
            __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
            stream_ensure_started(s);
        } else if (s->prebuf_frames > 0) {
            __atomic_store_n(&s->prebuffering, 1, __ATOMIC_RELEASE);
        }
        return send_ack(c, tag);
    }
    case CMD_DRAIN_PLAYBACK_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        int immediate = 0, busy = 0;
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
            busy = 1;
        } else if (!s->hw || (__atomic_load_n(&s->corked, __ATOMIC_ACQUIRE) && wpos <= rpos)) {
            immediate = 1;
        } else {
            s->drain_tag = tag;
            __atomic_store_n(&s->drain_done, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->drain_silence_frames, 0, __ATOMIC_RELAXED);
            __atomic_store_n(&s->prebuffering, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&s->drain_pending, 1, __ATOMIC_RELEASE);
        }
        if (busy) return send_err(c, tag, ERR_BUSY);
        if (immediate) return send_ack(c, tag);
        stream_ensure_started(s);
        return 0;
    }
    case CMD_GET_PLAYBACK_LATENCY:
        return cmd_get_playback_latency(c, tag, &r);
    case CMD_SET_PLAYBACK_STREAM_BUFFER_ATTR:
        return cmd_set_buffer_attr(c, tag, &r);
    case CMD_UPDATE_PLAYBACK_STREAM_SAMPLE_RATE: {
        uint32_t ch = tr_u32(&r);
        uint32_t rate = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        if (rate < 8000 || rate > 192000) return send_err(c, tag, ERR_INVALID);
        if (rate != s->spec.rate) {
            s->spec.rate = rate;
            if (!s->hw && s->next_reopen_ms > 0) {
                /* Preserve error-backoff schedule; upcoming reopen uses new rate. */
                stream_compute_attr(s, s->req_max, s->req_tl, s->req_pre, s->req_min, s->ring_cap_frames);
            } else {
                uint64_t now = now_ms();
                if (s->hw && now > s->hw_opened_at_ms && (now - s->hw_opened_at_ms) > 2000ULL) {
                    s->consec_err_reopens = 0;
                }
                stream_close_hw(s);
                if (stream_open_hw(s) != 0) {
                    __atomic_store_n(&s->need_reopen, 1, __ATOMIC_RELEASE);
                    wake_fd(c->efd);
                    return send_err(c, tag, ERR_INTERNAL);
                }
                stream_compute_attr(s, s->req_max, s->req_tl, s->req_pre, s->req_min, s->ring_cap_frames);
                stream_ensure_started(s);
            }
        }
        return send_ack(c, tag);
    }
    case CMD_CREATE_RECORD_STREAM:
        return cmd_create_record_stream(c, tag, &r);
    case CMD_DELETE_RECORD_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_rec_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        stream_destroy(s);
        return send_ack(c, tag);
    }
    case CMD_CORK_RECORD_STREAM: {
        uint32_t ch = tr_u32(&r);
        int cork = tr_bool(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_rec_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        if (cork) {
            __atomic_store_n(&s->corked, 1, __ATOMIC_RELEASE);
            /* Unsubscribe from hub cleanly (releases AAudio hardware if last stream;
             * avoids Android 10-14 requestStop->requestStart OEM hangs & 40 ms stalls). */
            rec_hub_unsubscribe(s);
        } else {
            uint64_t mst = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
            if (!PA_MIC_STATE_ENABLED(mst) || PA_MIC_STATE_EPOCH(mst) != s->opened_mic_epoch) {
                return send_err(c, tag, ERR_NOENTITY);
            }
            __atomic_store_n(&s->corked, 0, __ATOMIC_RELEASE);
            if (rec_hub_subscribe(s) != 0) {
                __atomic_store_n(&s->corked, 1, __ATOMIC_RELEASE);
                return send_err(c, tag, ERR_INTERNAL);
            }
        }
        return send_ack(c, tag);
    }
    case CMD_FLUSH_RECORD_STREAM: {
        uint32_t ch = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_rec_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        rec_hub_flush_stream(s);
        return send_ack(c, tag);
    }
    case CMD_GET_RECORD_LATENCY:
        return cmd_get_record_latency(c, tag, &r);
    case CMD_SET_RECORD_STREAM_BUFFER_ATTR:
        return cmd_set_record_buffer_attr(c, tag, &r);
    case CMD_UPDATE_RECORD_STREAM_SAMPLE_RATE: {
        uint32_t ch = tr_u32(&r);
        uint32_t rate = tr_u32(&r);
        if (!r.ok) return -1;
        struct pa_stream *s = find_rec_chan(c, ch);
        if (!s) return send_err(c, tag, ERR_NOENTITY);
        uint32_t min_rate = s->peak_detect ? 1U : 8000U;
        if (rate < min_rate || rate > 192000) return send_err(c, tag, ERR_INVALID);
        if (rate != s->spec.rate) {
            s->spec.rate = rate;
            stream_reset_record_dsp(s);
            uint64_t cap = s->ring_cap_frames ? s->ring_cap_frames : next_pow2((uint64_t)(s->hw_rate ? s->hw_rate : DEFAULT_RATE) / 2ULL);
            stream_compute_record_attr(s, s->req_max, s->req_frag, cap);
            rec_hub_update_slot_wake(s);
        }
        return send_ack(c, tag);
    }
    case CMD_EXIT:
        return send_err(c, tag, ERR_ACCESS);
    default:
        return send_err(c, tag, ERR_NOTSUPPORTED);
    }
}

int handle_pcm(struct pa_client *c) {
    if (!c->authorized || (c->in_flags & PA_FLAG_SHMMASK)) return -1;
    struct pa_stream *s = find_chan(c, c->in_chan);
    if (!s) return 0;

    uint32_t seek = c->in_flags & PA_FLAG_SEEKMASK;
    s->in_flight_req -= (int64_t)c->in_len;
    if (seek == 0 && c->in_off != 0) s->in_flight_req -= c->in_off;
    if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE)) {
        __atomic_store_n(&s->drain_silence_frames, 0, __ATOMIC_RELAXED);
    }

    if (seek == 0 && c->in_off > 0) {
        size_t pad = (size_t)c->in_off / s->frame_in;
        if (pad > 0) push_frames(s, NULL, pad);
    } else if ((seek == 0 && c->in_off < 0) || seek == 1 || seek == 2) {
        uint64_t wpos = __atomic_load_n(&s->wpos_frames, __ATOMIC_RELAXED);
        uint64_t rpos = __atomic_load_n(&s->rpos_frames, __ATOMIC_ACQUIRE);
        int64_t cur_w = (int64_t)wpos * s->frame_in;
        int64_t margin_f = s->hw_burst_frames
            ? (int64_t)((uint64_t)s->hw_burst_frames * s->spec.rate / (s->hw_rate ? s->hw_rate : s->spec.rate) * 2ULL)
            : 0;
        int64_t safe_r = (int64_t)(rpos + (uint64_t)margin_f) * s->frame_in;
        int64_t cur_r = (int64_t)rpos * s->frame_in;
        int64_t tgt = (seek == 0) ? cur_w + c->in_off : (seek == 2 ? cur_r + c->in_off : c->in_off);
        if (tgt < safe_r) tgt = safe_r;
        if (tgt < cur_w) {
            __atomic_store_n(&s->wpos_frames, (uint64_t)(tgt / s->frame_in), __ATOMIC_RELEASE);
            s->partial_in = 0;
        }
    }

    const uint8_t *p = c->in_buf;
    size_t rem = c->in_len;
    if (s->partial_in > 0 && s->frame_in <= sizeof(s->partial_buf)) {
        size_t need = s->frame_in - s->partial_in;
        size_t take = rem < need ? rem : need;
        memcpy(s->partial_buf + s->partial_in, p, take);
        s->partial_in += (uint32_t)take;
        p += take; rem -= take;
        if (s->partial_in == s->frame_in) {
            push_frames(s, s->partial_buf, 1);
            s->partial_in = 0;
        }
    }
    size_t nf = rem / s->frame_in;
    if (nf > 0) {
        push_frames(s, p, nf);
        p += nf * s->frame_in;
        rem -= nf * s->frame_in;
    }
    if (rem > 0 && rem < sizeof(s->partial_buf)) {
        memcpy(s->partial_buf, p, rem);
        s->partial_in = (uint32_t)rem;
    }

    stream_ensure_started(s);
    return stream_maybe_request(c, s);
}

static int kill_playback_stream(struct pa_client *c, struct pa_stream *s) {
    uint32_t ch = s->channel;
    stream_destroy(s);
    struct pa_wr w;
    tw_init(&w, CMD_PLAYBACK_STREAM_KILLED, PA_INVALID_IDX);
    tw_u32(&w, ch);
    return client_send(c, &w);
}

static int kill_record_stream(struct pa_client *c, struct pa_stream *s) {
    uint32_t ch = s->channel;
    stream_destroy(s);
    struct pa_wr w;
    tw_init(&w, CMD_RECORD_STREAM_KILLED, PA_INVALID_IDX);
    tw_u32(&w, ch);
    return client_send(c, &w);
}

static int send_sub_event(struct pa_client *c, uint32_t evt, uint32_t idx) {
    struct pa_wr w;
    tw_init(&w, CMD_SUBSCRIBE_EVENT, PA_INVALID_IDX);
    tw_u32(&w, evt);
    tw_u32(&w, idx);
    return client_send(c, &w);
}

static int record_drain_to_client(struct pa_client *c, struct pa_stream *s) {
    if (__atomic_load_n(&s->corked, __ATOMIC_ACQUIRE) || !s->rec_slot || !s->ring ||
        s->frame_in == 0 || s->fragsize == 0) {
        return 0;
    }
    size_t frag_frames = s->fragsize / s->frame_in;
    if (frag_frames == 0) frag_frames = 1;
    size_t frag_bytes = frag_frames * s->frame_in;
    if (frag_bytes > c->rec_tx_cap) {
        uint8_t *nb = realloc(c->rec_tx_buf, frag_bytes);
        if (!nb) return -1;
        c->rec_tx_buf = nb;
        c->rec_tx_cap = frag_bytes;
    }

    int drained = 0;
    for (; drained < 4; drained++) {
        /* Keep 16 KB headroom in out_buf for control replies. */
        if (client_out_free(c) < PA_DESC_BYTES + frag_bytes + 16384U) break;
        uint64_t wpos = 0, rpos = 0;
        rec_hub_read_pos(s, &wpos, &rpos);
        uint64_t avail_hw = (wpos > rpos) ? (wpos - rpos) : 0;
        if (avail_hw == 0) break;
        uint64_t min_hw;
        if (s->peak_detect && s->hw_rate > s->spec.rate) {
            /* For incremental peak_detect, also drain whenever >= 1/4 ring accumulated so low rates
             * (e.g., 1 Hz @ 48/192 kHz) advance rpos smoothly without ring overflow. */
            uint64_t frag_hw = ((uint64_t)frag_frames * (uint64_t)s->hw_rate + (uint64_t)s->spec.rate - 1ULL) /
                               (uint64_t)s->spec.rate;
            uint64_t cap_q = s->ring_cap_frames / 4ULL;
            if (cap_q < 1ULL) cap_q = 1ULL;
            min_hw = frag_hw < cap_q ? frag_hw : cap_q;
            if (s->peak_rem_hw > 0 && s->peak_rem_hw < min_hw) min_hw = s->peak_rem_hw;
        } else if (s->hw_rate == s->spec.rate && !s->peak_detect) {
            min_hw = (uint64_t)frag_frames;
        } else {
            min_hw = ((uint64_t)frag_frames * (uint64_t)s->hw_rate + (uint64_t)s->spec.rate - 1ULL) /
                     (uint64_t)s->spec.rate + (s->peak_detect ? 0ULL : 4ULL);
            if (min_hw > s->ring_cap_frames / 2ULL) min_hw = s->ring_cap_frames / 2ULL;
        }
        if (avail_hw < min_hw) break;

        size_t got = pull_record_frames(s, c->rec_tx_buf, frag_frames);
        if (got == 0) break;
        size_t nbytes = got * s->frame_in;
        if (client_send_raw(c, s->channel, c->rec_tx_buf, nbytes) != 0) return -1;
        s->rec_sent_bytes += nbytes;
        s->rec_read_bytes += nbytes;
        if (s->rec_read_bytes > s->rec_write_hwm) s->rec_write_hwm = s->rec_read_bytes;
    }
    if (drained == 4) wake_fd(c->efd);
    return 0;
}

int service_streams(struct pa_client *c) {
    uint64_t mst = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
    int mic_on = PA_MIC_STATE_ENABLED(mst);
    uint32_t mic_epoch = PA_MIC_STATE_EPOCH(mst);

    /* Kill invalidated record streams FIRST (before emitting PA_SUB_EVT_SOURCE|REMOVE)
     * so hardware capture stops immediately and upstream unlink order is preserved. */
    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        struct pa_stream *s = &c->streams[i];
        if (!s->in_use || !s->is_record) continue;
        if (!mic_on || s->opened_mic_epoch != mic_epoch) {
            LOGI("Killing record stream so=%u (microphone disabled or toggled)", s->si_idx);
            if (kill_record_stream(c, s) != 0) return -1;
        }
    }

    if (mst != c->seen_mic_state) {
        uint32_t prev_ep = PA_MIC_STATE_EPOCH(c->seen_mic_state);
        int prev_on = PA_MIC_STATE_ENABLED(c->seen_mic_state);
        c->seen_mic_state = mst;
        if (mic_epoch != prev_ep) {
            if (prev_on && mic_on) {
                /* Rapid 1 -> 0 -> 1 toggle: emit REMOVE + NEW so subscribers resync cleanly. */
                if (c->sub_mask & PA_SUB_MASK_SOURCE) {
                    if (send_sub_event(c, PA_SUB_EVT_SOURCE | PA_SUB_EVT_REMOVE, 0) != 0) return -1;
                }
                if (c->sub_mask & PA_SUB_MASK_SERVER) {
                    if (send_sub_event(c, PA_SUB_EVT_SERVER | PA_SUB_EVT_CHANGE, PA_INVALID_IDX) != 0) return -1;
                }
                if (c->sub_mask & PA_SUB_MASK_SOURCE) {
                    if (send_sub_event(c, PA_SUB_EVT_SOURCE | PA_SUB_EVT_NEW, 0) != 0) return -1;
                }
                if (c->sub_mask & PA_SUB_MASK_SERVER) {
                    if (send_sub_event(c, PA_SUB_EVT_SERVER | PA_SUB_EVT_CHANGE, PA_INVALID_IDX) != 0) return -1;
                }
            } else if (mic_on != prev_on) {
                if (c->sub_mask & PA_SUB_MASK_SOURCE) {
                    uint32_t op = mic_on ? PA_SUB_EVT_NEW : PA_SUB_EVT_REMOVE;
                    if (send_sub_event(c, PA_SUB_EVT_SOURCE | op, 0) != 0) return -1;
                }
                if (c->sub_mask & PA_SUB_MASK_SERVER) {
                    if (send_sub_event(c, PA_SUB_EVT_SERVER | PA_SUB_EVT_CHANGE, PA_INVALID_IDX) != 0) return -1;
                }
            }
        } else if (mic_on && (c->sub_mask & PA_SUB_MASK_SOURCE)) {
            if (send_sub_event(c, PA_SUB_EVT_SOURCE | PA_SUB_EVT_CHANGE, 0) != 0) return -1;
        }
    }

    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
        struct pa_stream *s = &c->streams[i];
        if (!s->in_use) continue;

        if (s->is_record) {
            uint64_t now = now_ms();
            if (rec_hub_service_stream(s, now) != 0) {
                if (kill_record_stream(c, s) != 0) return -1;
                continue;
            }
            if (record_drain_to_client(c, s) != 0) return -1;
            continue;
        }

        uint64_t now = now_ms();
        int err_reopen = __atomic_exchange_n(&s->need_reopen, 0, __ATOMIC_ACQ_REL);

        if (err_reopen || (s->next_reopen_ms > 0 && now >= s->next_reopen_ms)) {
            if (err_reopen) {
                if (s->hw && now > s->hw_opened_at_ms && (now - s->hw_opened_at_ms) > 2000ULL) {
                    s->consec_err_reopens = 0;
                }
                s->consec_err_reopens++;
                if (s->consec_err_reopens >= 6U) {
                    LOGW("Killing stream si=%u after %u consecutive AAudio errors",
                         s->si_idx, s->consec_err_reopens);
                    if (kill_playback_stream(c, s) != 0) return -1;
                    continue;
                }
                static const uint64_t backoff_ms[6] = { 0ULL, 0ULL, 0ULL, 50ULL, 150ULL, 400ULL };
                uint64_t backoff = backoff_ms[s->consec_err_reopens];
                if (backoff > 0ULL) {
                    stream_close_hw(s);
                    s->next_reopen_ms = now + backoff;
                    continue;
                }
            }
            s->next_reopen_ms = 0;
            stream_close_hw(s);
            if (stream_open_hw(s) == 0) {
                stream_compute_attr(s, s->req_max, s->req_tl, s->req_pre, s->req_min, s->ring_cap_frames);
                stream_ensure_started(s);
            } else {
                if (kill_playback_stream(c, s) != 0) return -1;
                continue;
            }
        }

        int started = __atomic_exchange_n(&s->notify_started, 0, __ATOMIC_ACQ_REL);
        int uflow = __atomic_exchange_n(&s->notify_underflow, 0, __ATOMIC_ACQ_REL);
        int ddone = 0;
        uint32_t dtag = 0;
        if (__atomic_load_n(&s->drain_pending, __ATOMIC_ACQUIRE) &&
            __atomic_exchange_n(&s->drain_done, 0, __ATOMIC_ACQ_REL)) {
            ddone = 1; dtag = s->drain_tag;
            __atomic_store_n(&s->drain_pending, 0, __ATOMIC_RELEASE);
        }

        if (uflow) {
            uint64_t t = now_ms();
            if (t - s->last_underrun_log_ms >= 5000ULL) {
                s->last_underrun_log_ms = t;
                int32_t xruns = s->hw ? AAudioStream_getXRunCount(s->hw) : -1;
                LOGW("Stream si=%u underrun_cbs=%llu hw_xruns=%d",
                     s->si_idx,
                     (unsigned long long)__atomic_load_n(&s->total_underrun_cbs, __ATOMIC_RELAXED),
                     xruns);
            }
        }
        if (started) {
            struct pa_wr w; tw_init(&w, CMD_STARTED, PA_INVALID_IDX); tw_u32(&w, s->channel);
            if (client_send(c, &w) != 0) return -1;
        }
        if (uflow) {
            struct pa_wr w; tw_init(&w, CMD_UNDERFLOW, PA_INVALID_IDX); tw_u32(&w, s->channel);
            if (client_send(c, &w) != 0) return -1;
        }
        if (ddone && send_ack(c, dtag) != 0) return -1;
        if (stream_maybe_request(c, s) != 0) return -1;
    }
    return 0;
}
