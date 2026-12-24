/*
 * Vulkan-free ASurfaceControl lifecycle, 4-slot AHB scheduler, transaction
 * completion callback, and geometry/visibility management.
 * Compiles standalone on Linux host with -DWLGPU_SC_HOST_TEST (zero Vulkan deps).
 */
#define WLGPU_NO_VULKAN
#include "wlgpu_priv.h"

struct wlgpu_sc_api g_sc;
void (*g_wake_cb)(void);
static ANativeWindow *g_stream_sink_nw;

/* Desktop ClientTarget flush state (dedicated leaf lock, never nested with g_lock or op_lock). */
static pthread_mutex_t g_desk_flush_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_desk_flush_nw;
static int g_desk_flush_rem;
static int g_desk_flush_vis;
static ASurfaceControl *g_desk_flush_sc;
static ANativeWindow *g_desk_flush_sc_nw;
static AHardwareBuffer *g_desk_flush_ahbs[2];
static int g_desk_flush_toggle;

static inline void desk_flush_mark_dirty(ANativeWindow *nw) {
    if (nw && __atomic_load_n(&g_desk_flush_nw, __ATOMIC_ACQUIRE) == nw) {
        __atomic_store_n(&g_desk_flush_rem, 5, __ATOMIC_RELEASE);
    }
}

void wlgpu_stream_set_sink_nw(ANativeWindow *nw) {
    __atomic_store_n(&g_stream_sink_nw, nw, __ATOMIC_RELEASE);
}

int wlgpu_stream_is_sink_nw(const ANativeWindow *nw) {
    if (!nw) return 0;
    return __atomic_load_n(&g_stream_sink_nw, __ATOMIC_ACQUIRE) == nw;
}

void wlgpu_set_wake_cb(void (*cb)(void)) {
    __atomic_store_n(&g_wake_cb, cb, __ATOMIC_RELEASE);
}

#ifndef WLGPU_SC_HOST_TEST
static pthread_once_t g_sc_ext_once = PTHREAD_ONCE_INIT;

static void load_sc_ext_syms(void) {
    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_NOLOAD);
    if (!lib) lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) lib = RTLD_DEFAULT;
    *(void **)(&g_sc.scAcquire) = dlsym(lib, "ASurfaceControl_acquire");
    *(void **)(&g_sc.txSetCrop) = dlsym(lib, "ASurfaceTransaction_setCrop");
    *(void **)(&g_sc.txSetPosition) = dlsym(lib, "ASurfaceTransaction_setPosition");
    *(void **)(&g_sc.txSetScale) = dlsym(lib, "ASurfaceTransaction_setScale");
    *(void **)(&g_sc.txSetBufferTransform) = dlsym(lib, "ASurfaceTransaction_setBufferTransform");
    *(void **)(&g_sc.txSetFrameRate) = dlsym(lib, "ASurfaceTransaction_setFrameRate");
    *(void **)(&g_sc.txSetFrameRateStrategy) = dlsym(lib, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
}

void wlgpu_sc_ext_init(void) {
    pthread_once(&g_sc_ext_once, load_sc_ext_syms);
}
#else
void wlgpu_sc_ext_init(void) {}
#endif

static void win_finish_free(struct wlgpu_win *gw) {
    pthread_cond_destroy(&gw->cond);
    pthread_mutex_destroy(&gw->lock);
    pthread_mutex_destroy(&gw->op_lock);
    free(gw);
}

struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (*winp) return *winp;
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    if (!gw) return NULL;
    gw->refs = 1;
    gw->cur_slot = -1;
    gw->last_slot = -1;
    pthread_mutex_init(&gw->op_lock, NULL);
    pthread_mutex_init(&gw->lock, NULL);
    pthread_condattr_t ca;
    pthread_condattr_init(&ca);
    pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
    pthread_cond_init(&gw->cond, &ca);
    pthread_condattr_destroy(&ca);
    for (int i = 0; i < GPU_SLOTS; i++) {
        gw->slots[i].blit_done_fd = -1;
        gw->slots[i].stream_acq_fd = -1;
        gw->slots[i].sf_rel_fd = -1;
    }
    *winp = gw;
    return gw;
}

void wlgpu_win_ref(struct wlgpu_win *gw) {
    if (gw) __atomic_fetch_add(&gw->refs, 1, __ATOMIC_RELAXED);
}

void wlgpu_win_unref(struct wlgpu_win *gw) {
    if (!gw) return;
    if (__atomic_sub_fetch(&gw->refs, 1, __ATOMIC_ACQ_REL) == 0) {
        win_finish_free(gw);
    }
}

void wlgpu_win_lock_op(struct wlgpu_win *gw) {
    pthread_mutex_lock(&gw->op_lock);
}

void wlgpu_win_unlock_op(struct wlgpu_win *gw) {
    pthread_mutex_unlock(&gw->op_lock);
}

/* Leaf operation (safe under g_lock): bump detach_gen and wake any pick_slot waiter. */
uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *gw) {
    if (!gw) return 0;
    pthread_mutex_lock(&gw->lock);
    uint32_t gen = __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);
    return gen;
}

uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *gw) {
    return gw ? __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) : 0U;
}

void wlgpu_win_set_tx_wake(struct wlgpu_win *gw, int ext_vsync, int wake) {
    if (!gw) return;
    pthread_mutex_lock(&gw->lock);
    gw->ext_vsync = ext_vsync ? 1 : 0;
    gw->ext_wake = (ext_vsync && wake) ? 1 : 0;
    pthread_mutex_unlock(&gw->lock);
}

void wlgpu_win_set_stream_culled(struct wlgpu_win *gw, int culled) {
    if (!gw) return;
    __atomic_store_n(&gw->stream_culled, culled ? 1 : 0, __ATOMIC_RELEASE);
}

uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *gw, uint64_t *out_us) {
    if (!gw) {
        if (out_us) *out_us = 0;
        return 0U;
    }
    struct wlgpu_win *w = (struct wlgpu_win *)gw;
    pthread_mutex_lock(&w->lock);
    uint32_t seq = w->tx_done_seq;
    if (out_us) *out_us = w->tx_done_us;
    pthread_mutex_unlock(&w->lock);
    return seq;
}

/* Invoked on a SurfaceFlinger binder thread when a transaction completes.
 * Lock order: ONLY leaf gw->lock, then wake_server() after unlock. */
static void on_tx_complete(void *ctx, ASurfaceTransactionStats *stats) {
    struct tx_ctx *tc = (struct tx_ctx *)ctx;
    struct wlgpu_win *gw = tc->gw;
    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    if (!gw->destroyed) {
        int same_sc = (!gw->detached && gw->sc == tc->sc && gw->sc_gen == tc->gen);
        if (tc->prev_slot >= 0 && tc->prev_slot < GPU_SLOTS) {
            struct gpu_slot *ps = &gw->slots[tc->prev_slot];
            if (ps->use_seq == tc->slot_seq && ps->sf_busy) {
                if (same_sc && stats) {
                    int rfd = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, tc->sc);
                    close_fd_p(&ps->sf_rel_fd);
                    ps->sf_rel_fd = rfd;
                }
                ps->sf_busy = 0;
                if (gw->want_wake) {
                    gw->want_wake = 0;
                    do_wake = 1;
                }
                pthread_cond_signal(&gw->cond);
            }
        }
        if (same_sc) {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            gw->tx_done_us = (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
            gw->tx_done_seq++;
            if (gw->ext_wake) {
                gw->ext_wake = 0;
                do_wake = 1;
            }
        }
    }
    pthread_mutex_unlock(&gw->lock);
    free(tc);
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
    wlgpu_win_unref(gw);
}

static int scan_free_slot_locked(const struct wlgpu_win *gw, int prefer_reuse, int allow_busy_blit) {
    int max_pass = allow_busy_blit ? 3 : 2;
    for (int pass = 0; pass < max_pass; pass++) {
        for (int k = 0; k < GPU_SLOTS; k++) {
            int idx = prefer_reuse ? k : ((gw->next_slot + k) % GPU_SLOTS);
            if (gw->slots[idx].sf_busy) continue;
            if (pass < 2 && !fd_is_ready(gw->slots[idx].blit_done_fd)) continue;
            if (pass == 0 && !fd_is_ready(gw->slots[idx].sf_rel_fd)) continue;
            return idx;
        }
    }
    return -1;
}

int try_pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int max_busy, int *out_sf_rel_fd) {
    pthread_mutex_lock(&gw->lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->lock);
        return SLOT_ABORTED;
    }
    int busy = 0;
    for (int i = 0; i < GPU_SLOTS; i++) {
        if (gw->slots[i].sf_busy) busy++;
    }
    if (max_busy > 0 && busy >= max_busy) {
        gw->want_wake = 1;
        pthread_mutex_unlock(&gw->lock);
        return SLOT_BUSY;
    }
    int chosen = scan_free_slot_locked(gw, 0, 0);
    if (chosen < 0) {
        gw->want_wake = 1;
        pthread_mutex_unlock(&gw->lock);
        return SLOT_BUSY;
    }
    *out_sf_rel_fd = gw->slots[chosen].sf_rel_fd;
    gw->slots[chosen].sf_rel_fd = -1;
    close_fd_p(&gw->slots[chosen].stream_acq_fd);
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

int pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int prefer_reuse, int *out_sf_rel_fd) {
    pthread_mutex_lock(&gw->lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->lock);
        return SLOT_ABORTED;
    }
    int chosen = scan_free_slot_locked(gw, prefer_reuse, 1);
    if (chosen < 0) {
        /* Wait up to 40 ms (> 30 Hz VSync) so 50/60 Hz callbacks aren't invalidated by premature slot stealing. */
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        ts.tv_nsec += 40000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        while (chosen < 0 && !win_aborted(gw, expected_gen)) {
            int rc = pthread_cond_timedwait(&gw->cond, &gw->lock, &ts);
            if (win_aborted(gw, expected_gen)) break;
            chosen = scan_free_slot_locked(gw, prefer_reuse, 1);
            if (rc != 0) break;
        }
    }
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->lock);
        return SLOT_ABORTED;
    }
    if (chosen < 0) {
        /* Fallback so a stalled/unlatched SurfaceFlinger callback can never deadlock the server */
        chosen = gw->next_slot;
        if (chosen == gw->cur_slot) chosen = (chosen + 1) % GPU_SLOTS;
    }
    *out_sf_rel_fd = gw->slots[chosen].sf_rel_fd;
    gw->slots[chosen].sf_rel_fd = -1;
    close_fd_p(&gw->slots[chosen].stream_acq_fd);
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

void release_picked_slot(struct wlgpu_win *gw, struct gpu_slot *s) {
    pthread_mutex_lock(&gw->lock);
    s->sf_busy = 0;
    pthread_cond_signal(&gw->cond);
    pthread_mutex_unlock(&gw->lock);
}

/* Caller holds gw->op_lock (and does NOT hold g_lock or gw->lock). */
void detach_sc_op(struct wlgpu_win *gw) {
    pthread_mutex_lock(&gw->lock);
    ASurfaceControl *sc = gw->sc;
    ANativeWindow *prev_nw = gw->parent_nw;
    int was_vis = gw->visible;
    gw->sc = NULL;
    gw->parent_nw = NULL;
    gw->detached = 1;
    gw->want_wake = 0;
    gw->ext_wake = 0;
    gw->sc_gen++;
    gw->cur_slot = -1;
    gw->visible = 0;
    gw->applied_hz = 0.0f;
    for (int i = 0; i < GPU_SLOTS; i++) {
        gw->slots[i].sf_busy = 0;
        gw->slots[i].use_seq++;
        close_fd_p(&gw->slots[i].sf_rel_fd);
        close_fd_p(&gw->slots[i].stream_acq_fd);
    }
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);

    if (sc) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(tx, sc, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        ASurfaceControl_release(sc);
        if (was_vis) desk_flush_mark_dirty(prev_nw);
    }
}

/* Caller holds gw->op_lock. Returns 1 on success, 0 on failure, WLGPU_PRESENT_ABORTED if cancelled. */
int ensure_sc_op(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw, const char *name) {
    wlgpu_sc_ext_init();
    if (win_aborted(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    if (gw->parent_nw == nw && gw->sc) return 1;
    detach_sc_op(gw);
    if (win_aborted(gw, expected_gen)) return WLGPU_PRESENT_ABORTED;
    ASurfaceControl *nsc = ASurfaceControl_createFromWindow(nw, name);
    if (!nsc) return 0;
    if (win_aborted(gw, expected_gen)) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(tx, nsc, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        ASurfaceControl_release(nsc);
        return WLGPU_PRESENT_ABORTED;
    }
    pthread_mutex_lock(&gw->lock);
    gw->sc = nsc;
    gw->parent_nw = nw;
    gw->detached = 0;
    gw->want_wake = 0;
    gw->applied_hz = 0.0f;
    gw->cur_slot = -1;
    pthread_mutex_unlock(&gw->lock);
    return 1;
}

void wlgpu_stream_calc_aspect_fit(int32_t src_w, int32_t src_h,
                                  int32_t dst_w, int32_t dst_h,
                                  int32_t *out_x, int32_t *out_y,
                                  int32_t *out_w, int32_t *out_h) {
    if (src_w <= 0 || src_h <= 0 || dst_w <= 0 || dst_h <= 0) {
        if (out_x) *out_x = 0;
        if (out_y) *out_y = 0;
        if (out_w) *out_w = dst_w > 0 ? dst_w : 0;
        if (out_h) *out_h = dst_h > 0 ? dst_h : 0;
        return;
    }
    int64_t lhs = (int64_t)src_w * (int64_t)dst_h;
    int64_t rhs = (int64_t)dst_w * (int64_t)src_h;
    int32_t vw, vh;
    if (lhs >= rhs) {
        vw = dst_w;
        vh = (int32_t)(((int64_t)dst_w * (int64_t)src_h + src_w / 2) / src_w);
    } else {
        vh = dst_h;
        vw = (int32_t)(((int64_t)dst_h * (int64_t)src_w + src_h / 2) / src_h);
    }
    if (vw < 1) vw = 1;
    if (vh < 1) vh = 1;
    if (vw > dst_w) vw = dst_w;
    if (vh > dst_h) vh = dst_h;
    if (out_x) *out_x = (dst_w - vw) / 2;
    if (out_y) *out_y = (dst_h - vh) / 2;
    if (out_w) *out_w = vw;
    if (out_h) *out_h = vh;
}

/* Caller holds gw->op_lock (never g_lock). Takes ownership of acq_fd (closes/stores). */
int wlgpu_stream_stage_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd,
                            int opaque, const ARect *sr) {
    if (!gw || slot_idx < 0 || slot_idx >= GPU_SLOTS || !sr) {
        close_fd_p(&acq_fd);
        if (gw && slot_idx >= 0 && slot_idx < GPU_SLOTS) {
            release_picked_slot(gw, &gw->slots[slot_idx]);
        }
        return 0;
    }
    struct gpu_slot *s = &gw->slots[slot_idx];
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t now_us_val = (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;

    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    close_fd_p(&s->stream_acq_fd);
    s->stream_acq_fd = acq_fd;
    s->sf_busy = 0;
    gw->cur_slot = slot_idx;
    gw->last_slot = slot_idx;
    gw->last_sr = *sr;
    gw->last_opaque = opaque;
    gw->detached = 0;
    if (!gw->destroyed) {
        gw->tx_done_us = now_us_val;
        gw->tx_done_seq++;
        if (gw->want_wake) { gw->want_wake = 0; do_wake = 1; }
        if (gw->ext_wake) { gw->ext_wake = 0; do_wake = 1; }
    }
    pthread_cond_signal(&gw->cond);
    pthread_mutex_unlock(&gw->lock);

    if (!__atomic_load_n(&gw->stream_culled, __ATOMIC_ACQUIRE)) {
        wlgpu_stream_sink_mark_dirty();
    }
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
    return 1;
}

void wlgpu_stream_meta_record(struct wlgpu_stream_meta_ring *ring, int64_t pts_us,
                              uint32_t layout_epoch, int64_t submit_mono_us) {
    if (!ring) return;
    uint32_t idx = ring->write_idx % WLGPU_STREAM_META_CAP;
    ring->entries[idx] = (struct wlgpu_stream_meta_entry){
        .valid = 1,
        .pts_us = pts_us,
        .layout_epoch = layout_epoch,
        .submit_mono_us = submit_mono_us,
    };
    ring->write_idx++;
}

int wlgpu_stream_meta_lookup(const struct wlgpu_stream_meta_ring *ring, int64_t pts_us,
                             uint32_t *out_epoch, int64_t *out_submit_mono_us) {
    if (!ring) return 0;
    /* Pass 1: exact match (most recent first) */
    for (uint32_t k = 0; k < WLGPU_STREAM_META_CAP; k++) {
        uint32_t idx = (ring->write_idx - 1U - k) % WLGPU_STREAM_META_CAP;
        const struct wlgpu_stream_meta_entry *e = &ring->entries[idx];
        if (e->valid && e->pts_us == pts_us) {
            if (out_epoch) *out_epoch = e->layout_epoch;
            if (out_submit_mono_us) *out_submit_mono_us = e->submit_mono_us;
            return 1;
        }
    }
    /* Pass 2: nearest match within <= 16 us tolerance (most recent wins ties) */
    int found = 0;
    uint64_t best_diff = 17ULL;
    uint32_t best_epoch = 0;
    int64_t best_mono = 0;
    for (uint32_t k = 0; k < WLGPU_STREAM_META_CAP; k++) {
        uint32_t idx = (ring->write_idx - 1U - k) % WLGPU_STREAM_META_CAP;
        const struct wlgpu_stream_meta_entry *e = &ring->entries[idx];
        if (!e->valid) continue;
        uint64_t diff = (e->pts_us >= pts_us)
                        ? ((uint64_t)e->pts_us - (uint64_t)pts_us)
                        : ((uint64_t)pts_us - (uint64_t)e->pts_us);
        if (diff <= 16ULL && diff < best_diff) {
            best_diff = diff;
            best_epoch = e->layout_epoch;
            best_mono = e->submit_mono_us;
            found = 1;
        }
    }
    if (found) {
        if (out_epoch) *out_epoch = best_epoch;
        if (out_submit_mono_us) *out_submit_mono_us = best_mono;
        return 1;
    }
    return 0;
}

int wlgpu_stream_pace_poll_ms(int open, int dirty, int force_resubmit,
                              int64_t next_submit_ns, int64_t now_ns) {
    if (!open || (!dirty && !force_resubmit)) return -1;
    if (next_submit_ns <= 0 || now_ns >= next_submit_ns) return 0;
    int64_t rem_ns = next_submit_ns - now_ns;
    int64_t ms = (rem_ns + 999999LL) / 1000000LL;
    if (ms < 1LL) ms = 1LL;
    if (ms > (int64_t)INT32_MAX) ms = (int64_t)INT32_MAX;
    return (int)ms;
}

int64_t wlgpu_stream_pace_next_ns(int64_t prev_next_ns, int64_t now_ns, int32_t fps) {
    int32_t eff_fps = (fps >= 15 && fps <= 120) ? fps : 60;
    int64_t period_ns = 1000000000LL / (int64_t)eff_fps;
    if (prev_next_ns > 0 && now_ns >= prev_next_ns && (now_ns - prev_next_ns) < period_ns) {
        return prev_next_ns + period_ns;
    }
    return now_ns + period_ns;
}

int wlgpu_stream_calc_gl_rects(int32_t canvas_w, int32_t canvas_h,
                               int32_t tile_x, int32_t tile_y, int32_t tile_w, int32_t tile_h,
                               int32_t dst_x, int32_t dst_y, int32_t dst_w, int32_t dst_h,
                               int32_t *out_sc_x, int32_t *out_sc_y, int32_t *out_sc_w, int32_t *out_sc_h,
                               int32_t *out_vp_x, int32_t *out_vp_y, int32_t *out_vp_w, int32_t *out_vp_h) {
    if (canvas_w <= 0 || canvas_h <= 0 || tile_w <= 0 || tile_h <= 0 || dst_w <= 0 || dst_h <= 0) {
        return 0;
    }
    int32_t sx = tile_x;
    int32_t sy = canvas_h - (tile_y + tile_h);
    int32_t sw = tile_w;
    int32_t sh = tile_h;
    if (sx < 0) { sw += sx; sx = 0; }
    if (sy < 0) { sh += sy; sy = 0; }
    if (sx + sw > canvas_w) sw = canvas_w - sx;
    if (sy + sh > canvas_h) sh = canvas_h - sy;
    if (sw <= 0 || sh <= 0) return 0;

    if (out_sc_x) *out_sc_x = sx;
    if (out_sc_y) *out_sc_y = sy;
    if (out_sc_w) *out_sc_w = sw;
    if (out_sc_h) *out_sc_h = sh;
    if (out_vp_x) *out_vp_x = dst_x;
    if (out_vp_y) *out_vp_y = canvas_h - (dst_y + dst_h);
    if (out_vp_w) *out_vp_w = dst_w;
    if (out_vp_h) *out_vp_h = dst_h;
    return 1;
}

void calc_sc_pos_scale(const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t *out_px, int32_t *out_py, float *out_xs, float *out_ys) {
    int32_t sw = sr->right - sr->left;
    int32_t sh = sr->bottom - sr->top;
    float xs = sw > 0 ? (float)dw / (float)sw : 1.0f;
    float ys = sh > 0 ? (float)dh / (float)sh : 1.0f;
    int32_t px = dx - (sr->left > 0 ? (int32_t)((float)sr->left * xs + 0.5f) : 0);
    int32_t py = dy - (sr->top > 0 ? (int32_t)((float)sr->top * ys + 0.5f) : 0);
    if (out_px) *out_px = px;
    if (out_py) *out_py = py;
    if (out_xs) *out_xs = xs;
    if (out_ys) *out_ys = ys;
}

static void apply_sc_geometry(ASurfaceTransaction *tx, ASurfaceControl *sc,
                              const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh) {
    /* Prefer API 31+ split APIs: deprecated setGeometry ignores destination left/top on modern SurfaceFlinger. */
    if (g_sc.txSetPosition && g_sc.txSetScale && g_sc.txSetCrop) {
        int32_t px, py;
        float xs, ys;
        calc_sc_pos_scale(sr, dx, dy, dw, dh, &px, &py, &xs, &ys);
        g_sc.txSetCrop(tx, sc, sr);
        g_sc.txSetScale(tx, sc, xs, ys);
        g_sc.txSetPosition(tx, sc, px, py);
        if (g_sc.txSetBufferTransform) g_sc.txSetBufferTransform(tx, sc, 0);
    } else {
        ARect dr = { dx, dy, dx + dw, dy + dh };
        ASurfaceTransaction_setGeometry(tx, sc, sr, &dr, 0);
    }
}

/* Caller holds gw->op_lock. */
void commit_sc_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque,
                    const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                    int32_t z_order, float target_hz) {
    if (dw < 1) dw = 1;
    if (dh < 1) dh = 1;
    ASurfaceTransaction *tx = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(tx, gw->sc, gw->slots[slot_idx].ahb, acq_fd); /* ASurfaceTransaction owns acq_fd */
    ASurfaceTransaction_setBufferTransparency(tx, gw->sc,
        opaque ? ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE : ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
    apply_sc_geometry(tx, gw->sc, sr, dx, dy, dw, dh);
    ASurfaceTransaction_setZOrder(tx, gw->sc, z_order);
    ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    if (target_hz > 0.0f && gw->applied_hz != target_hz) {
        if (g_sc.txSetFrameRateStrategy) {
            g_sc.txSetFrameRateStrategy(tx, gw->sc, target_hz, 0, 0);
        } else if (g_sc.txSetFrameRate) {
            g_sc.txSetFrameRate(tx, gw->sc, target_hz, 0);
        }
        gw->applied_hz = target_hz;
    }

    int prev = gw->cur_slot;
    int geom_changed = (!gw->visible || gw->last_dx != dx || gw->last_dy != dy ||
                        gw->last_dw != dw || gw->last_dh != dh || gw->last_z != z_order);
    ANativeWindow *pnw = gw->parent_nw;
    pthread_mutex_lock(&gw->lock);
    gw->cur_slot = slot_idx;
    gw->last_slot = slot_idx;
    gw->last_sr = *sr;
    gw->last_opaque = opaque;
    pthread_mutex_unlock(&gw->lock);
    gw->visible = 1;
    gw->last_dx = dx; gw->last_dy = dy; gw->last_dw = dw; gw->last_dh = dh; gw->last_z = z_order;
    if (geom_changed) desk_flush_mark_dirty(pnw);
    int has_prev = (prev >= 0 && prev != slot_idx);
    int want_tx_cb = has_prev;
    if (!want_tx_cb) {
        pthread_mutex_lock(&gw->lock);
        want_tx_cb = (gw->ext_vsync != 0);
        pthread_mutex_unlock(&gw->lock);
    }
    if (want_tx_cb) {
        struct tx_ctx *tc = malloc(sizeof(*tc));
        if (tc) {
            wlgpu_win_ref(gw);
            pthread_mutex_lock(&gw->lock);
            tc->gw = gw;
            tc->sc = gw->sc;
            tc->gen = gw->sc_gen;
            tc->slot_seq = has_prev ? gw->slots[prev].use_seq : 0U;
            tc->prev_slot = has_prev ? prev : -1;
            pthread_mutex_unlock(&gw->lock);
            ASurfaceTransaction_setOnComplete(tx, tc, on_tx_complete);
        } else if (has_prev) {
            pthread_mutex_lock(&gw->lock);
            gw->slots[prev].sf_busy = 0;
            pthread_mutex_unlock(&gw->lock);
        }
    } else if (has_prev) {
        pthread_mutex_lock(&gw->lock);
        gw->slots[prev].sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
    }
    ASurfaceTransaction_apply(tx);
    ASurfaceTransaction_delete(tx);
}

static void win_set_rect_impl(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                              int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                              int32_t z_order, int visible, const char *sc_name, int pos_only_fast) {
    if (!gw) return;
    wlgpu_sc_ext_init();
    wlgpu_win_lock_op(gw);
    if (win_aborted(gw, expected_gen) || wlgpu_stream_is_sink_nw(nw)) {
        wlgpu_win_unlock_op(gw);
        return;
    }
    if (!visible || !nw || dw <= 0 || dh <= 0) {
        if (gw->sc && gw->visible) {
            ANativeWindow *pnw = gw->parent_nw;
            ASurfaceTransaction *tx = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
            gw->visible = 0;
            desk_flush_mark_dirty(pnw);
        }
        wlgpu_win_unlock_op(gw);
        return;
    }
    if (gw->parent_nw != nw || !gw->sc) {
        if (gw->last_slot < 0 || !gw->slots[gw->last_slot].ahb) {
            wlgpu_win_unlock_op(gw);
            return;
        }
        if (ensure_sc_op(gw, expected_gen, nw, sc_name) != 1) {
            wlgpu_win_unlock_op(gw);
            return;
        }
        int ls = gw->last_slot;
        int acq = gw->slots[ls].blit_done_fd >= 0 ? fcntl(gw->slots[ls].blit_done_fd, F_DUPFD_CLOEXEC, 0) : -1;
        if (win_aborted(gw, expected_gen)) {
            close_fd_p(&acq);
            wlgpu_win_unlock_op(gw);
            return;
        }
        pthread_mutex_lock(&gw->lock);
        gw->slots[ls].sf_busy = 1;
        gw->slots[ls].use_seq++;
        pthread_mutex_unlock(&gw->lock);
        ARect sr = gw->last_sr;
        commit_sc_slot(gw, ls, acq, gw->last_opaque, &sr, dx, dy, dw, dh, z_order, 0.0f);
        wlgpu_win_unlock_op(gw);
        return;
    }
    if (gw->visible && gw->last_dx == dx && gw->last_dy == dy &&
        gw->last_dw == dw && gw->last_dh == dh && gw->last_z == z_order) {
        wlgpu_win_unlock_op(gw);
        return;
    }
    if (pos_only_fast && gw->visible && gw->last_dw == dw && gw->last_dh == dh &&
        gw->last_z == z_order && g_sc.txSetPosition && g_sc.txSetScale && g_sc.txSetCrop) {
        int32_t px, py;
        calc_sc_pos_scale(&gw->last_sr, dx, dy, dw, dh, &px, &py, NULL, NULL);
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        g_sc.txSetPosition(tx, gw->sc, px, py);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        gw->last_dx = dx;
        gw->last_dy = dy;
        wlgpu_win_unlock_op(gw);
        return;
    }
    ASurfaceTransaction *tx = ASurfaceTransaction_create();
    apply_sc_geometry(tx, gw->sc, &gw->last_sr, dx, dy, dw, dh);
    ASurfaceTransaction_setZOrder(tx, gw->sc, z_order);
    ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    ASurfaceTransaction_apply(tx);
    ASurfaceTransaction_delete(tx);
    gw->visible = 1;
    gw->last_dx = dx; gw->last_dy = dy; gw->last_dw = dw; gw->last_dh = dh; gw->last_z = z_order;
    desk_flush_mark_dirty(gw->parent_nw);
    wlgpu_win_unlock_op(gw);
}

void wlgpu_cursor_move(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, int visible) {
    win_set_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, visible, "oronix-wl-cursor", 1);
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z_order, int visible) {
    win_set_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, visible, "oronix-wl-sub", 0);
}

void wlgpu_batch_set_rect(const struct wlgpu_rect_item *items, int count) {
    if (!items || count <= 0) return;
    wlgpu_sc_ext_init();
    if (count == 1 || !g_sc.scAcquire) {
        for (int i = 0; i < count; i++) {
            wlgpu_win_set_rect(items[i].gw, items[i].expected_gen, items[i].nw,
                               items[i].dx, items[i].dy, items[i].dw, items[i].dh,
                               items[i].z_order, items[i].visible);
        }
        return;
    }
    ASurfaceTransaction *tx = NULL;
    ASurfaceControl *held_scs[256];
    int n_held = 0;
    int tx_dirty = 0;

    for (int i = 0; i < count; i++) {
        const struct wlgpu_rect_item *it = &items[i];
        struct wlgpu_win *gw = it->gw;
        if (!gw) continue;

        wlgpu_win_lock_op(gw);
        if (win_aborted(gw, it->expected_gen) || wlgpu_stream_is_sink_nw(it->nw)) {
            wlgpu_win_unlock_op(gw);
            continue;
        }
        if (!it->visible || !it->nw || it->dw <= 0 || it->dh <= 0) {
            if (gw->sc && gw->visible) {
                if (!tx) tx = ASurfaceTransaction_create();
                if (tx && n_held < 256) {
                    g_sc.scAcquire(gw->sc);
                    held_scs[n_held++] = gw->sc;
                    ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
                    gw->visible = 0;
                    desk_flush_mark_dirty(gw->parent_nw);
                    tx_dirty = 1;
                }
            }
            wlgpu_win_unlock_op(gw);
            continue;
        }
        if (gw->parent_nw != it->nw || !gw->sc) {
            wlgpu_win_unlock_op(gw);
            wlgpu_win_set_rect(gw, it->expected_gen, it->nw,
                               it->dx, it->dy, it->dw, it->dh, it->z_order, it->visible);
            continue;
        }
        if (gw->visible && gw->last_dx == it->dx && gw->last_dy == it->dy &&
            gw->last_dw == it->dw && gw->last_dh == it->dh && gw->last_z == it->z_order) {
            wlgpu_win_unlock_op(gw);
            continue;
        }
        if (!tx) tx = ASurfaceTransaction_create();
        if (tx && n_held < 256) {
            g_sc.scAcquire(gw->sc);
            held_scs[n_held++] = gw->sc;
            apply_sc_geometry(tx, gw->sc, &gw->last_sr, it->dx, it->dy, it->dw, it->dh);
            ASurfaceTransaction_setZOrder(tx, gw->sc, it->z_order);
            ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
            gw->visible = 1;
            gw->last_dx = it->dx; gw->last_dy = it->dy;
            gw->last_dw = it->dw; gw->last_dh = it->dh;
            gw->last_z = it->z_order;
            desk_flush_mark_dirty(gw->parent_nw);
            tx_dirty = 1;
        }
        wlgpu_win_unlock_op(gw);
    }

    if (tx) {
        if (tx_dirty) ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
    }
    for (int i = 0; i < n_held; i++) {
        ASurfaceControl_release(held_scs[i]);
    }
}

#ifndef WLGPU_SC_HOST_TEST
static int desk_flush_ensure_ahbs_locked(void) {
    for (int i = 0; i < 2; i++) {
        if (g_desk_flush_ahbs[i]) continue;
        AHardwareBuffer_Desc desc = {
            .width = 16,
            .height = 16,
            .layers = 1,
            .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
            .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        };
        AHardwareBuffer *ahb = NULL;
        if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) return 0;
        AHardwareBuffer_Desc actual;
        memset(&actual, 0, sizeof(actual));
        AHardwareBuffer_describe(ahb, &actual);
        void *ptr = NULL;
        if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &ptr) == 0 && ptr) {
            uint32_t stride = actual.stride >= 16 ? actual.stride : 16;
            memset(ptr, 0, (size_t)stride * 16U * 4U);
            AHardwareBuffer_unlock(ahb, NULL);
        }
        g_desk_flush_ahbs[i] = ahb;
    }
    return 1;
}
#endif

static void desk_flush_detach_sc_locked(void) {
    if (g_desk_flush_sc) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(tx, g_desk_flush_sc, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        ASurfaceControl_release(g_desk_flush_sc);
        g_desk_flush_sc = NULL;
    }
    g_desk_flush_sc_nw = NULL;
    __atomic_store_n(&g_desk_flush_vis, 0, __ATOMIC_RELEASE);
}

int wlgpu_desk_flush_step(ANativeWindow *nw, int32_t w, int32_t h, int min_frames) {
#ifdef WLGPU_SC_HOST_TEST
    (void)nw; (void)w; (void)h; (void)min_frames;
    return 0;
#else
    /* Fast lock-free path when steady-state idle (0 transactions, 0 overhead). */
    if (nw && w > 0 && h > 0 && min_frames <= 0 &&
        __atomic_load_n(&g_desk_flush_nw, __ATOMIC_ACQUIRE) == nw &&
        __atomic_load_n(&g_desk_flush_rem, __ATOMIC_ACQUIRE) <= 0 &&
        __atomic_load_n(&g_desk_flush_vis, __ATOMIC_ACQUIRE) == 0) {
        return 0;
    }

    wlgpu_sc_ext_init();
    pthread_mutex_lock(&g_desk_flush_lock);
    if (!nw || w <= 0 || h <= 0) {
        __atomic_store_n(&g_desk_flush_nw, NULL, __ATOMIC_RELEASE);
        __atomic_store_n(&g_desk_flush_rem, 0, __ATOMIC_RELEASE);
        desk_flush_detach_sc_locked();
        pthread_mutex_unlock(&g_desk_flush_lock);
        return 0;
    }

    __atomic_store_n(&g_desk_flush_nw, nw, __ATOMIC_RELEASE);
    int rem = __atomic_load_n(&g_desk_flush_rem, __ATOMIC_ACQUIRE);
    if (min_frames > rem) rem = min_frames;
    if (rem <= 0) {
        if (g_desk_flush_sc && __atomic_load_n(&g_desk_flush_vis, __ATOMIC_ACQUIRE)) {
            ASurfaceTransaction *tx = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(tx, g_desk_flush_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
            __atomic_store_n(&g_desk_flush_vis, 0, __ATOMIC_RELEASE);
        }
        pthread_mutex_unlock(&g_desk_flush_lock);
        return 0;
    }

    int next_rem = rem - 1;
    __atomic_store_n(&g_desk_flush_rem, next_rem, __ATOMIC_RELEASE);

    if (next_rem <= 0) {
        if (g_desk_flush_sc && __atomic_load_n(&g_desk_flush_vis, __ATOMIC_ACQUIRE)) {
            ASurfaceTransaction *tx = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(tx, g_desk_flush_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
            __atomic_store_n(&g_desk_flush_vis, 0, __ATOMIC_RELEASE);
        }
        pthread_mutex_unlock(&g_desk_flush_lock);
        return 0;
    }

    if (!desk_flush_ensure_ahbs_locked()) {
        __atomic_store_n(&g_desk_flush_rem, 0, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_desk_flush_lock);
        return 0;
    }
    if (g_desk_flush_sc_nw != nw || !g_desk_flush_sc) {
        desk_flush_detach_sc_locked();
        g_desk_flush_sc = ASurfaceControl_createFromWindow(nw, "oronix-wl-flush");
        if (!g_desk_flush_sc) {
            __atomic_store_n(&g_desk_flush_rem, 0, __ATOMIC_RELEASE);
            pthread_mutex_unlock(&g_desk_flush_lock);
            return 0;
        }
        g_desk_flush_sc_nw = nw;
    }

    g_desk_flush_toggle ^= 1;
    ARect sr = { 0, 0, 16, 16 };
    ASurfaceTransaction *tx = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(tx, g_desk_flush_sc, g_desk_flush_ahbs[g_desk_flush_toggle], -1);
    ASurfaceTransaction_setBufferTransparency(tx, g_desk_flush_sc, ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
    apply_sc_geometry(tx, g_desk_flush_sc, &sr, 0, 0, w, h);
    ASurfaceTransaction_setZOrder(tx, g_desk_flush_sc, 999999);
    ASurfaceTransaction_setVisibility(tx, g_desk_flush_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    ASurfaceTransaction_apply(tx);
    ASurfaceTransaction_delete(tx);
    __atomic_store_n(&g_desk_flush_vis, 1, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_desk_flush_lock);
    return 1;
#endif
}

void wlgpu_desk_flush_shutdown(void) {
    pthread_mutex_lock(&g_desk_flush_lock);
    __atomic_store_n(&g_desk_flush_nw, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_desk_flush_rem, 0, __ATOMIC_RELEASE);
    desk_flush_detach_sc_locked();
    for (int i = 0; i < 2; i++) {
        if (g_desk_flush_ahbs[i]) {
            AHardwareBuffer_release(g_desk_flush_ahbs[i]);
            g_desk_flush_ahbs[i] = NULL;
        }
    }
    pthread_mutex_unlock(&g_desk_flush_lock);
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    wlgpu_win_lock_op(gw);
    detach_sc_op(gw);
    wlgpu_win_unlock_op(gw);
}

static void slot_destroy(struct gpu_slot *s) {
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    close_fd_p(&s->stream_acq_fd);
    close_fd_p(&s->sf_rel_fd);
    wlgpu_slot_destroy_vk(s);
    if (s->ahb) {
        AHardwareBuffer_release(s->ahb);
        s->ahb = NULL;
    }
    memset(s, 0, sizeof(*s));
    s->blit_done_fd = -1;
    s->stream_acq_fd = -1;
    s->sf_rel_fd = -1;
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    wlgpu_win_lock_op(gw);
    pthread_mutex_lock(&gw->lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    gw->last_slot = -1;
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);
    detach_sc_op(gw);
    for (int i = 0; i < GPU_SLOTS; i++) slot_destroy(&gw->slots[i]);
    wlgpu_win_unlock_op(gw);
    wlgpu_win_unref(gw);
}
