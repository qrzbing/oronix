#include "wlgpu_priv.h"

#define SLOT_BUSY    (-1)
#define SLOT_ABORTED (-2)

/* Sync-file export cache: 0=unknown, 1=supported, -1=unsupported (ENOTTY/ENOSYS). Reset in wlgpu_init(). */
static int g_export_sync_state;
static int g_logged_sync_path;

void wlgpu_present_reset_sync_cache(void) {
    __atomic_store_n(&g_export_sync_state, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_sync_path, 0, __ATOMIC_RELEASE);
}

int wlgpu_present_sync_state(void) {
    return __atomic_load_n(&g_export_sync_state, __ATOMIC_ACQUIRE);
}

static void win_finish_free(struct wlgpu_win *gw) {
    pthread_cond_destroy(&gw->cond);
    pthread_mutex_destroy(&gw->lock);
    pthread_mutex_destroy(&gw->op_lock);
    free(gw);
}

static inline int win_aborted(const struct wlgpu_win *gw, uint32_t expected_gen) {
    return __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
           __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0;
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

static int try_pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int max_busy, int *out_sf_rel_fd) {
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
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

static int pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int prefer_reuse, int *out_sf_rel_fd) {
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
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

/* Caller holds gw->op_lock (and does NOT hold g_lock or gw->lock). */
static void detach_sc_op(struct wlgpu_win *gw) {
    pthread_mutex_lock(&gw->lock);
    ASurfaceControl *sc = gw->sc;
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
    }
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);

    if (sc) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(tx, sc, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        ASurfaceControl_release(sc);
    }
}

/* Caller holds gw->op_lock. Returns 1 on success, 0 on failure, WLGPU_PRESENT_ABORTED if cancelled. */
static int ensure_sc_op(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw, const char *name) {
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

static void apply_sc_geometry(ASurfaceTransaction *tx, ASurfaceControl *sc,
                              const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh) {
    /* Prefer API 31+ split APIs: deprecated setGeometry ignores destination left/top on modern SurfaceFlinger. */
    if (g_sc.txSetPosition && g_sc.txSetScale && g_sc.txSetCrop) {
        int32_t sw = sr->right - sr->left;
        int32_t sh = sr->bottom - sr->top;
        float xs = sw > 0 ? (float)dw / (float)sw : 1.0f;
        float ys = sh > 0 ? (float)dh / (float)sh : 1.0f;
        int32_t px = dx - (sr->left > 0 ? (int32_t)((float)sr->left * xs + 0.5f) : 0);
        int32_t py = dy - (sr->top > 0 ? (int32_t)((float)sr->top * ys + 0.5f) : 0);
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
static void commit_sc_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque,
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
    gw->cur_slot = slot_idx;
    gw->last_slot = slot_idx;
    gw->last_sr = *sr;
    gw->last_opaque = opaque;
    gw->visible = 1;
    gw->last_dx = dx; gw->last_dy = dy; gw->last_dw = dw; gw->last_dh = dh; gw->last_z = z_order;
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

static void release_picked_slot(struct wlgpu_win *gw, struct gpu_slot *s) {
    pthread_mutex_lock(&gw->lock);
    s->sf_busy = 0;
    pthread_cond_signal(&gw->cond);
    pthread_mutex_unlock(&gw->lock);
}

static int wlgpu_present_rect_impl(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                                   int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                   int32_t z_order, float target_hz,
                                   int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                                   struct wlgpu_buf *b, int nonblock, int max_busy,
                                   int *out_done_fd) {
    if (out_done_fd) *out_done_fd = -1;
    if (!g_vk.ready || !gw || !nw || !b || dw <= 0 || dh <= 0) return 0;

    pthread_mutex_lock(&gw->op_lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }

    int sc_rc = ensure_sc_op(gw, expected_gen, nw, "oronix-wl-gpu");
    if (sc_rc != 1) {
        pthread_mutex_unlock(&gw->op_lock);
        return sc_rc;
    }

    int sf_rel_fd = -1;
    int slot_idx = nonblock ? try_pick_slot(gw, expected_gen, max_busy, &sf_rel_fd)
                            : pick_slot(gw, expected_gen, 0, &sf_rel_fd);
    if (slot_idx == SLOT_ABORTED) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }
    if (slot_idx < 0) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_BUSY;
    }
    struct gpu_slot *s = &gw->slots[slot_idx];
    /* Ensure this slot's previous command buffer / AHB blit finished before recording again */
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    int32_t csx = 0, csy = 0, crx = (int32_t)b->w, cry = (int32_t)b->h;
    if (sw > 0 && sh > 0) {
        int32_t x0 = sx < 0 ? 0 : sx;
        int32_t y0 = sy < 0 ? 0 : sy;
        if (x0 < (int32_t)b->w && y0 < (int32_t)b->h) {
            int32_t rx = (sw > (int32_t)b->w - x0) ? (int32_t)b->w : (x0 + sw);
            int32_t ry = (sh > (int32_t)b->h - y0) ? (int32_t)b->h : (y0 + sh);
            csx = x0; csy = y0; crx = rx; cry = ry;
        }
    }
    uint32_t csw = (uint32_t)(crx - csx);
    uint32_t csh = (uint32_t)(cry - csy);
    uint32_t tw = (csw > (uint32_t)dw) ? (uint32_t)dw : csw;
    uint32_t th = (csh > (uint32_t)dh) ? (uint32_t)dh : csh;
    if (!slot_ensure(s, tw, th)) {
        close_fd_p(&sf_rel_fd);
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }

    int src_sync_fd = -1;
    int src_waited_gpu = 0;
    if (b->dmabuf_fd >= 0 && g_vk.has_sync_fd) {
        int st = __atomic_load_n(&g_export_sync_state, __ATOMIC_ACQUIRE);
        if (st >= 0) {
            struct dma_buf_export_sync_file esf = { .flags = DMA_BUF_SYNC_READ, .fd = -1 };
            if (ioctl(b->dmabuf_fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &esf) == 0) {
                if (st == 0) __atomic_store_n(&g_export_sync_state, 1, __ATOMIC_RELEASE);
                if (__atomic_exchange_n(&g_logged_sync_path, 1, __ATOMIC_ACQ_REL) == 0) {
                    LOGI("dmabuf sync path: %s",
                         esf.fd >= 0 ? "export_sync_file(fd)" : "export_sync_file(signaled)");
                }
                if (esf.fd < 0) src_waited_gpu = 1;
                else src_sync_fd = esf.fd;
            } else if (errno == ENOTTY || errno == ENOSYS) {
                __atomic_store_n(&g_export_sync_state, -1, __ATOMIC_RELEASE);
                if (__atomic_exchange_n(&g_logged_sync_path, 1, __ATOMIC_ACQ_REL) == 0) {
                    LOGI("dmabuf sync path: poll_fallback(ENOTTY)");
                }
            }
        }
    }
    if (b->dmabuf_fd >= 0 && !src_waited_gpu && src_sync_fd < 0) {
        wait_sync_fd(b->dmabuf_fd, 50);
    }
    if (sf_rel_fd >= 0 && !g_vk.has_sync_fd) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }

    if (win_aborted(gw, expected_gen)) {
        close_fd_p(&sf_rel_fd);
        close_fd_p(&src_sync_fd);
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }

    /* Short leaf Vulkan critical section (<200 us): import sync sems, record cmd, submit, export fence fd.
     * NEVER hold g_vk_lock across wait_sync_fd, vkWaitForFences, or ASurfaceTransaction_apply! */
    VkSemaphore waits[2];
    VkPipelineStageFlags stages[2];
    uint32_t nwaits = 0;

    wlgpu_vk_lock();
    if (!g_vk.ready) {
        wlgpu_vk_unlock();
        close_fd_p(&sf_rel_fd);
        close_fd_p(&src_sync_fd);
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    if (sf_rel_fd >= 0) {
        if (import_temp_sync_sem(s->wait_sf, sf_rel_fd)) {
            waits[nwaits] = s->wait_sf;
            stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
            sf_rel_fd = -1; /* Vulkan took ownership */
        } else {
            wlgpu_vk_unlock();
            wait_sync_fd(sf_rel_fd, 50);
            close_fd_p(&sf_rel_fd);
            wlgpu_vk_lock();
            if (!g_vk.ready) {
                wlgpu_vk_unlock();
                close_fd_p(&src_sync_fd);
                release_picked_slot(gw, s);
                pthread_mutex_unlock(&gw->op_lock);
                return 0;
            }
        }
    }
    if (src_sync_fd >= 0) {
        if (import_temp_sync_sem(s->wait_src, src_sync_fd)) {
            waits[nwaits] = s->wait_src;
            stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
            src_sync_fd = -1; /* Vulkan took ownership */
        } else {
            wlgpu_vk_unlock();
            close_fd_p(&src_sync_fd);
            wait_sync_fd(b->dmabuf_fd, 50);
            wlgpu_vk_lock();
            if (!g_vk.ready) {
                wlgpu_vk_unlock();
                release_picked_slot(gw, s);
                pthread_mutex_unlock(&gw->op_lock);
                return 0;
            }
        }
    }

    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (g_vk.beginCommandBuffer(s->cmd, &bi) != VK_SUCCESS) {
        wlgpu_vk_unlock();
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    VkImageMemoryBarrier bars[2] = {
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL, .dstQueueFamilyIndex = 0,
          .image = b->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
          .image = s->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
    };
    g_vk.cmdPipelineBarrier(s->cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 2, bars);
    VkImageBlit bl = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { { csx, csy, 0 }, { crx, cry, 1 } },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { { 0, 0, 0 }, { (int32_t)tw, (int32_t)th, 1 } },
    };
    VkFilter filter = ((tw != csw || th != csh) && b->linear_blit)
                      ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    g_vk.cmdBlitImage(s->cmd, b->img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      s->img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, filter);
    VkImageMemoryBarrier done = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = 0, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL,
        .image = s->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    g_vk.cmdPipelineBarrier(s->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &done);
    g_vk.endCommandBuffer(s->cmd);

    g_vk.resetFences(g_vk.dev, 1, &s->fence);
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = nwaits,
        .pWaitSemaphores = nwaits ? waits : NULL,
        .pWaitDstStageMask = nwaits ? stages : NULL,
        .commandBufferCount = 1,
        .pCommandBuffers = &s->cmd,
    };
    if (g_vk.queueSubmit(g_vk.queue, 1, &si, s->fence) != VK_SUCCESS) {
        wlgpu_vk_unlock();
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }

    int acq_fd = -1;
    int need_wait_fence = 1;
    if (g_vk.has_sync_fd) {
        VkFenceGetFdInfoKHR fgfi = {
            .sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR,
            .fence = s->fence,
            .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        if (g_vk.getFenceFd(g_vk.dev, &fgfi, &acq_fd) == VK_SUCCESS) {
            need_wait_fence = 0;
        }
    }
    wlgpu_vk_unlock();

    if (need_wait_fence) {
        g_vk.waitForFences(g_vk.dev, 1, &s->fence, VK_TRUE, 200000000ULL);
        acq_fd = -1;
    } else if (acq_fd >= 0) {
        int d_slot = fcntl(acq_fd, F_DUPFD_CLOEXEC, 0);
        int d_rel = out_done_fd ? fcntl(acq_fd, F_DUPFD_CLOEXEC, 0) : -1;
        if (d_slot >= 0 && (!out_done_fd || d_rel >= 0)) {
            s->blit_done_fd = d_slot;
            if (out_done_fd) *out_done_fd = d_rel;
        } else {
            close_fd_p(&d_slot);
            close_fd_p(&d_rel);
            wait_sync_fd(acq_fd, 200);
            close_fd_p(&acq_fd);
        }
    }

    if (win_aborted(gw, expected_gen)) {
        if (acq_fd >= 0 && (!out_done_fd || *out_done_fd < 0)) {
            wait_sync_fd(acq_fd, 200);
        }
        close_fd_p(&acq_fd);
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }

    ARect sr = { 0, 0, (int32_t)tw, (int32_t)th };
    commit_sc_slot(gw, slot_idx, acq_fd, b->opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    pthread_mutex_unlock(&gw->op_lock);
    return 1;
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float target_hz,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    return wlgpu_present_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, target_hz,
                                   sx, sy, sw, sh, b, 0, 0, out_done_fd);
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz,
                           int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int max_busy, int *out_done_fd) {
    return wlgpu_present_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, target_hz,
                                   sx, sy, sw, sh, b, 1, max_busy, out_done_fd);
}

int wlgpu_present_shm(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z_order, float target_hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!gw || !nw || !src_base || bw == 0 || bh == 0 || dw <= 0 || dh <= 0) return 0;
    int32_t cx = 0, cy = 0, rw = (int32_t)bw, rh = (int32_t)bh;
    if (sw > 0 && sh > 0 && sx < (int32_t)bw && sy < (int32_t)bh) {
        cx = sx > 0 ? sx : 0;
        cy = sy > 0 ? sy : 0;
        rw = (sx + sw < (int32_t)bw ? sx + sw : (int32_t)bw) - cx;
        rh = (sy + sh < (int32_t)bh ? sy + sh : (int32_t)bh) - cy;
        if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = (int32_t)bw; rh = (int32_t)bh; }
    }

    pthread_mutex_lock(&gw->op_lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }

    int sc_rc = ensure_sc_op(gw, expected_gen, nw, "oronix-wl-sub");
    if (sc_rc != 1) {
        pthread_mutex_unlock(&gw->op_lock);
        return sc_rc;
    }

    int sf_rel_fd = -1;
    int slot_idx = pick_slot(gw, expected_gen, 1, &sf_rel_fd);
    if (slot_idx == SLOT_ABORTED) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }
    struct gpu_slot *s = &gw->slots[slot_idx];
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (sf_rel_fd >= 0) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    if (!slot_ensure_shm(s, (uint32_t)rw, (uint32_t)rh)) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    void *bits = NULL;
    if (AHardwareBuffer_lock(s->ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &bits) != 0 || !bits) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    AHardwareBuffer_Desc ad;
    AHardwareBuffer_describe(s->ahb, &ad);
    uint32_t cw = (uint32_t)rw < ad.width ? (uint32_t)rw : ad.width;
    uint32_t ch = (uint32_t)rh < ad.height ? (uint32_t)rh : ad.height;
    const uint8_t *sp = src_base + (size_t)cy * src_stride + (size_t)cx * 4;
    uint32_t *dp = (uint32_t *)bits;
    int copied = wl_shm_copy_bgra(dp, ad.stride, sp, src_stride, cw, ch, opaque);
    AHardwareBuffer_unlock(s->ahb, NULL);
    if (!copied) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return -1;
    }
    if (win_aborted(gw, expected_gen)) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }
    ARect sr = { 0, 0, rw, rh };
    commit_sc_slot(gw, slot_idx, -1, opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    pthread_mutex_unlock(&gw->op_lock);
    return 1;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    if (!gw || !nw || !rgba || w_px == 0 || h_px == 0 || dw <= 0 || dh <= 0) return 0;

    pthread_mutex_lock(&gw->op_lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }

    int sc_rc = ensure_sc_op(gw, expected_gen, nw, "oronix-wl-cursor");
    if (sc_rc != 1) {
        pthread_mutex_unlock(&gw->op_lock);
        return sc_rc;
    }

    int sf_rel_fd = -1;
    int slot_idx = pick_slot(gw, expected_gen, 1, &sf_rel_fd);
    if (slot_idx == SLOT_ABORTED) {
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }
    struct gpu_slot *s = &gw->slots[slot_idx];
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (sf_rel_fd >= 0) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    if (!slot_ensure_shm(s, w_px, h_px)) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    void *bits = NULL;
    if (AHardwareBuffer_lock(s->ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &bits) != 0 || !bits) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return 0;
    }
    AHardwareBuffer_Desc ad;
    AHardwareBuffer_describe(s->ahb, &ad);
    uint32_t cw = w_px < ad.width ? w_px : ad.width;
    uint32_t ch = h_px < ad.height ? h_px : ad.height;
    uint32_t *dp = (uint32_t *)bits;
    for (uint32_t y = 0; y < ch; y++) {
        memcpy(dp + (size_t)y * ad.stride, rgba + (size_t)y * w_px, (size_t)cw * sizeof(uint32_t));
    }
    AHardwareBuffer_unlock(s->ahb, NULL);
    if (win_aborted(gw, expected_gen)) {
        release_picked_slot(gw, s);
        pthread_mutex_unlock(&gw->op_lock);
        return WLGPU_PRESENT_ABORTED;
    }
    ARect sr = { 0, 0, (int32_t)w_px, (int32_t)h_px };
    commit_sc_slot(gw, slot_idx, -1, 0, &sr, dx, dy, dw, dh, z_order, 0.0f);
    pthread_mutex_unlock(&gw->op_lock);
    return 1;
}

static void win_set_rect_impl(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                              int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                              int32_t z_order, int visible, const char *sc_name, int pos_only_fast) {
    if (!gw) return;
    wlgpu_sc_ext_init();
    pthread_mutex_lock(&gw->op_lock);
    if (win_aborted(gw, expected_gen)) {
        pthread_mutex_unlock(&gw->op_lock);
        return;
    }
    if (!visible || !nw || dw <= 0 || dh <= 0) {
        if (gw->sc && gw->visible) {
            ASurfaceTransaction *tx = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(tx, gw->sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(tx);
            ASurfaceTransaction_delete(tx);
            gw->visible = 0;
        }
        pthread_mutex_unlock(&gw->op_lock);
        return;
    }
    if (gw->parent_nw != nw || !gw->sc) {
        if (gw->last_slot < 0 || !gw->slots[gw->last_slot].ahb) {
            pthread_mutex_unlock(&gw->op_lock);
            return;
        }
        if (ensure_sc_op(gw, expected_gen, nw, sc_name) != 1) {
            pthread_mutex_unlock(&gw->op_lock);
            return;
        }
        int ls = gw->last_slot;
        int acq = gw->slots[ls].blit_done_fd >= 0 ? fcntl(gw->slots[ls].blit_done_fd, F_DUPFD_CLOEXEC, 0) : -1;
        if (win_aborted(gw, expected_gen)) {
            close_fd_p(&acq);
            pthread_mutex_unlock(&gw->op_lock);
            return;
        }
        pthread_mutex_lock(&gw->lock);
        gw->slots[ls].sf_busy = 1;
        gw->slots[ls].use_seq++;
        pthread_mutex_unlock(&gw->lock);
        ARect sr = gw->last_sr;
        commit_sc_slot(gw, ls, acq, gw->last_opaque, &sr, dx, dy, dw, dh, z_order, 0.0f);
        pthread_mutex_unlock(&gw->op_lock);
        return;
    }
    if (gw->visible && gw->last_dx == dx && gw->last_dy == dy &&
        gw->last_dw == dw && gw->last_dh == dh && gw->last_z == z_order) {
        pthread_mutex_unlock(&gw->op_lock);
        return;
    }
    if (pos_only_fast && gw->visible && gw->last_dw == dw && gw->last_dh == dh &&
        gw->last_z == z_order && g_sc.txSetPosition && g_sc.txSetScale && g_sc.txSetCrop) {
        int32_t sw = gw->last_sr.right - gw->last_sr.left;
        int32_t sh = gw->last_sr.bottom - gw->last_sr.top;
        float xs = sw > 0 ? (float)dw / (float)sw : 1.0f;
        float ys = sh > 0 ? (float)dh / (float)sh : 1.0f;
        int32_t px = dx - (gw->last_sr.left > 0 ? (int32_t)((float)gw->last_sr.left * xs + 0.5f) : 0);
        int32_t py = dy - (gw->last_sr.top > 0 ? (int32_t)((float)gw->last_sr.top * ys + 0.5f) : 0);
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        g_sc.txSetPosition(tx, gw->sc, px, py);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
        gw->last_dx = dx;
        gw->last_dy = dy;
        pthread_mutex_unlock(&gw->op_lock);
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
    pthread_mutex_unlock(&gw->op_lock);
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

void wlgpu_win_detach(struct wlgpu_win *gw) {
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
    detach_sc_op(gw);
    pthread_mutex_unlock(&gw->op_lock);
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    pthread_mutex_lock(&gw->op_lock);
    pthread_mutex_lock(&gw->lock);
    __atomic_store_n(&gw->destroyed, 1, __ATOMIC_RELEASE);
    __atomic_add_fetch(&gw->detach_gen, 1U, __ATOMIC_ACQ_REL);
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);
    detach_sc_op(gw);
    gw->last_slot = -1;
    for (int i = 0; i < GPU_SLOTS; i++) slot_free_all(&gw->slots[i]);
    pthread_mutex_unlock(&gw->op_lock);
    wlgpu_win_unref(gw);
}
