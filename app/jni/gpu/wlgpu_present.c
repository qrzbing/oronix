/*
 * Host-side dmabuf GPU blit and CPU AHB upload presentation paths.
 * Uses ASurfaceControl / 4-slot scheduler helpers from wlgpu_sc.c.
 */
#include "wlgpu_priv.h"

/* Sync-file export cache: 0=unknown, 1=supported, -1=unsupported (ENOTTY/ENOSYS). Reset in wlgpu_init_target(). */
static int g_export_sync_state;
static int g_logged_sync_path;
static int g_logged_fence_err;
static int g_logged_sem_import_err;
static int g_logged_fence_fd_err;
static int g_logged_begin_cmd_err;
static int g_logged_submit_err;
static int g_logged_slot_err;
static int g_logged_shm_slot_err;

#ifdef WLGPU_VK_HOST_TEST
int g_wlgpu_test_sem_import_warn_count;
int g_wlgpu_test_fence_fd_warn_count;
int g_wlgpu_test_begin_cmd_warn_count;
int g_wlgpu_test_submit_warn_count;
#endif

void wlgpu_present_reset_sync_cache(void) {
    __atomic_store_n(&g_export_sync_state, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_sync_path, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_fence_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_sem_import_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_fence_fd_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_begin_cmd_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_submit_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_slot_err, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_logged_shm_slot_err, 0, __ATOMIC_RELEASE);
}

void wlgpu_present_set_sync_state(int state) {
    int norm = state > 0 ? 1 : (state < 0 ? -1 : 0);
    __atomic_store_n(&g_export_sync_state, norm, __ATOMIC_RELEASE);
}

int wlgpu_present_sync_state(void) {
    return __atomic_load_n(&g_export_sync_state, __ATOMIC_ACQUIRE);
}

/* Export a read sync_file fd for b->dmabuf_fd when supported; otherwise wait on CPU. */
static void export_dmabuf_sync_fd(int dmabuf_fd, int *out_src_sync_fd) {
    *out_src_sync_fd = -1;
    if (dmabuf_fd < 0) return;

    int src_waited_gpu = 0;
#ifndef WLGPU_VK_HOST_TEST
    if (g_vk.has_sync_fd) {
        int st = __atomic_load_n(&g_export_sync_state, __ATOMIC_ACQUIRE);
        if (st >= 0) {
            struct dma_buf_export_sync_file esf = { .flags = DMA_BUF_SYNC_READ, .fd = -1 };
            if (ioctl(dmabuf_fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &esf) == 0) {
                if (st == 0) __atomic_store_n(&g_export_sync_state, 1, __ATOMIC_RELEASE);
                if (__atomic_exchange_n(&g_logged_sync_path, 1, __ATOMIC_ACQ_REL) == 0) {
                    LOGI("dmabuf sync path: %s",
                         esf.fd >= 0 ? "export_sync_file(fd)" : "export_sync_file(signaled)");
                }
                if (esf.fd < 0) src_waited_gpu = 1;
                else *out_src_sync_fd = esf.fd;
            } else if (errno == ENOTTY || errno == ENOSYS) {
                __atomic_store_n(&g_export_sync_state, -1, __ATOMIC_RELEASE);
                if (__atomic_exchange_n(&g_logged_sync_path, 1, __ATOMIC_ACQ_REL) == 0) {
                    LOGI("dmabuf sync path: poll_fallback(ENOTTY)");
                }
            }
        }
    }
#endif
    if (!src_waited_gpu && *out_src_sync_fd < 0) {
        wait_sync_fd(dmabuf_fd, 50);
    }
}

/* Short leaf Vulkan critical section (<200 us): import sync sems, record blit, submit, export fence fd.
 * NEVER hold g_vk_lock across wait_sync_fd, vkWaitForFences, or ASurfaceTransaction_apply! */
static int vk_record_and_submit_blit(struct gpu_slot *s, struct wlgpu_buf *b,
                                     int32_t csx, int32_t csy, int32_t crx, int32_t cry,
                                     uint32_t tw, uint32_t th,
                                     int *sf_rel_fd_p, int *src_sync_fd_p,
                                     int *out_acq_fd, int *out_need_wait_fence) {
    struct gpu_slot_vk *vk = s->vk;
    VkSemaphore waits[2];
    VkPipelineStageFlags stages[2];
    uint32_t nwaits = 0;

    *out_acq_fd = -1;
    *out_need_wait_fence = 1;

    /* Shield Host PanVK from upstream panvk-kbase sync_file fd leak & in-submit CPU poll:
     * wait on exported sync_file fds outside g_vk_lock and close them before locking. */
    if (__atomic_load_n(&g_vk.avoid_sync_sem_import, __ATOMIC_ACQUIRE)) {
        if (*sf_rel_fd_p >= 0) {
            wait_sync_fd(*sf_rel_fd_p, 50);
            close_fd_p(sf_rel_fd_p);
        }
        if (*src_sync_fd_p >= 0) {
            wait_sync_fd(*src_sync_fd_p, 50);
            close_fd_p(src_sync_fd_p);
        }
    }

    wlgpu_vk_lock();
    if (!g_vk.ready) {
        wlgpu_vk_unlock();
        return 0;
    }
    if (*sf_rel_fd_p >= 0) {
        VkResult imp_rc = VK_ERROR_INITIALIZATION_FAILED;
        if (!g_vk.avoid_sync_sem_import && vk->wait_sf &&
            import_temp_sync_sem(vk->wait_sf, *sf_rel_fd_p, &imp_rc)) {
            waits[nwaits] = vk->wait_sf;
            stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
            *sf_rel_fd_p = -1; /* Vulkan took ownership */
        } else {
            int avoid = g_vk.avoid_sync_sem_import;
            wlgpu_vk_unlock();
            if (!avoid && __atomic_exchange_n(&g_logged_sem_import_err, 1, __ATOMIC_ACQ_REL) == 0) {
#ifdef WLGPU_VK_HOST_TEST
                g_wlgpu_test_sem_import_warn_count++;
#endif
                LOGW("vkImportSemaphoreFdKHR(sf_rel) failed (r=%d); falling back to CPU sync_fd wait",
                     (int)imp_rc);
            }
            wait_sync_fd(*sf_rel_fd_p, 50);
            close_fd_p(sf_rel_fd_p);
            wlgpu_vk_lock();
            if (!g_vk.ready) {
                wlgpu_vk_unlock();
                return 0;
            }
        }
    }
    if (*src_sync_fd_p >= 0) {
        VkResult imp_rc = VK_ERROR_INITIALIZATION_FAILED;
        if (!g_vk.avoid_sync_sem_import && vk->wait_src &&
            import_temp_sync_sem(vk->wait_src, *src_sync_fd_p, &imp_rc)) {
            waits[nwaits] = vk->wait_src;
            stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
            *src_sync_fd_p = -1; /* Vulkan took ownership */
        } else {
            int avoid = g_vk.avoid_sync_sem_import;
            wlgpu_vk_unlock();
            if (!avoid && __atomic_exchange_n(&g_logged_sem_import_err, 1, __ATOMIC_ACQ_REL) == 0) {
#ifdef WLGPU_VK_HOST_TEST
                g_wlgpu_test_sem_import_warn_count++;
#endif
                LOGW("vkImportSemaphoreFdKHR(src_sync) failed (r=%d); falling back to CPU sync_fd wait",
                     (int)imp_rc);
            }
            wait_sync_fd(*src_sync_fd_p, 50);
            close_fd_p(src_sync_fd_p);
            wlgpu_vk_lock();
            if (!g_vk.ready) {
                wlgpu_vk_unlock();
                return 0;
            }
        }
    }

    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    VkResult brc = g_vk.beginCommandBuffer(vk->cmd, &bi);
    if (brc != VK_SUCCESS) {
        wlgpu_vk_unlock();
        if (__atomic_exchange_n(&g_logged_begin_cmd_err, 1, __ATOMIC_ACQ_REL) == 0) {
#ifdef WLGPU_VK_HOST_TEST
            g_wlgpu_test_begin_cmd_warn_count++;
#endif
            LOGW("vkBeginCommandBuffer failed: %d", (int)brc);
        }
        return 0;
    }

    VkImageMemoryBarrier bars[2] = {
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
          .oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL, .dstQueueFamilyIndex = g_vk.queue_family,
          .image = b->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
          .image = vk->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
    };
    g_vk.cmdPipelineBarrier(vk->cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 2, bars);

    VkImageBlit bl = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { { csx, csy, 0 }, { crx, cry, 1 } },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { { 0, 0, 0 }, { (int32_t)tw, (int32_t)th, 1 } },
    };
    uint32_t csw = (uint32_t)(crx - csx);
    uint32_t csh = (uint32_t)(cry - csy);
    VkFilter filter = ((tw != csw || th != csh) && b->linear_blit)
                      ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    g_vk.cmdBlitImage(vk->cmd, b->img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      vk->img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, filter);

    VkImageMemoryBarrier done = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = g_vk.queue_family, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL,
        .image = vk->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    g_vk.cmdPipelineBarrier(vk->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &done);
    g_vk.endCommandBuffer(vk->cmd);

    g_vk.resetFences(g_vk.dev, 1, &vk->fence);
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = nwaits,
        .pWaitSemaphores = nwaits ? waits : NULL,
        .pWaitDstStageMask = nwaits ? stages : NULL,
        .commandBufferCount = 1,
        .pCommandBuffers = &vk->cmd,
    };
    VkResult src = g_vk.queueSubmit(g_vk.queue, 1, &si, vk->fence);
    if (src != VK_SUCCESS) {
        wlgpu_vk_unlock();
        if (__atomic_exchange_n(&g_logged_submit_err, 1, __ATOMIC_ACQ_REL) == 0) {
#ifdef WLGPU_VK_HOST_TEST
            g_wlgpu_test_submit_warn_count++;
#endif
            LOGW("vkQueueSubmit failed: %d (nwaits=%u)", (int)src, nwaits);
        }
        return 0;
    }

    VkResult fence_fd_rc = VK_SUCCESS;
    if (g_vk.has_sync_fd) {
        VkFenceGetFdInfoKHR fgfi = {
            .sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR,
            .fence = vk->fence,
            .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        fence_fd_rc = g_vk.getFenceFd(g_vk.dev, &fgfi, out_acq_fd);
        if (fence_fd_rc == VK_SUCCESS) {
            *out_need_wait_fence = 0;
        } else {
            *out_acq_fd = -1;
        }
    }
    wlgpu_vk_unlock();
    if (fence_fd_rc != VK_SUCCESS &&
        __atomic_exchange_n(&g_logged_fence_fd_err, 1, __ATOMIC_ACQ_REL) == 0) {
#ifdef WLGPU_VK_HOST_TEST
        g_wlgpu_test_fence_fd_warn_count++;
#endif
        LOGW("vkGetFenceFdKHR failed (r=%d); falling back to vkWaitForFences", (int)fence_fd_rc);
    }
    return 1;
}

#ifdef WLGPU_VK_HOST_TEST
int wlgpu_test_record_and_submit_blit(struct gpu_slot *s, struct wlgpu_buf *b,
                                      int32_t csx, int32_t csy, int32_t crx, int32_t cry,
                                      uint32_t tw, uint32_t th,
                                      int *sf_rel_fd_p, int *src_sync_fd_p,
                                      int *out_acq_fd, int *out_need_wait_fence) {
    return vk_record_and_submit_blit(s, b, csx, csy, crx, cry, tw, th,
                                     sf_rel_fd_p, src_sync_fd_p,
                                     out_acq_fd, out_need_wait_fence);
}
#endif

static int wlgpu_present_rect_impl(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                                   int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                   int32_t z_order, float target_hz, int opaque_override,
                                   int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                                   struct wlgpu_buf *b, int nonblock, int max_busy,
                                   int *out_done_fd) {
    if (out_done_fd) *out_done_fd = -1;
    if (!g_vk.ready || !gw || !nw || !b || dw <= 0 || dh <= 0) return 0;

    struct gpu_slot *s = NULL;
    int sf_rel_fd = -1;
    int src_sync_fd = -1;
    int acq_fd = -1;
    int rc = 0;

    wlgpu_win_lock_op(gw);
    if (win_aborted(gw, expected_gen)) { rc = WLGPU_PRESENT_ABORTED; goto fail; }

    int is_stream = wlgpu_stream_is_sink_nw(nw);
    if (is_stream) {
        if (gw->sc) detach_sc_op(gw);
    } else {
        int sc_rc = ensure_sc_op(gw, expected_gen, nw, "oronix-wl-gpu");
        if (sc_rc != 1) { rc = sc_rc; goto fail; }
    }

    int slot_idx = nonblock ? try_pick_slot(gw, expected_gen, max_busy, &sf_rel_fd)
                            : pick_slot(gw, expected_gen, 0, 100, &sf_rel_fd);
    if (slot_idx == SLOT_ABORTED) { rc = WLGPU_PRESENT_ABORTED; goto fail; }
    if (slot_idx < 0) { rc = WLGPU_PRESENT_BUSY; goto fail; }

    s = &gw->slots[slot_idx];
    /* Ensure this slot's previous command buffer / AHB blit finished before recording again */
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    pthread_mutex_lock(&gw->lock);
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    pthread_mutex_unlock(&gw->lock);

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
        if (__atomic_exchange_n(&g_logged_slot_err, 1, __ATOMIC_ACQ_REL) == 0) {
            LOGW("wlgpu slot_ensure failed (%ux%u)", tw, th);
        }
        rc = 0;
        goto fail;
    }

    export_dmabuf_sync_fd(b->dmabuf_fd, &src_sync_fd);
    if (sf_rel_fd >= 0 && !g_vk.has_sync_fd) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }
    if (win_aborted(gw, expected_gen)) { rc = WLGPU_PRESENT_ABORTED; goto fail; }

    int need_wait_fence = 1;
    if (!vk_record_and_submit_blit(s, b, csx, csy, crx, cry, tw, th,
                                   &sf_rel_fd, &src_sync_fd, &acq_fd, &need_wait_fence)) {
        rc = 0;
        goto fail;
    }

    if (need_wait_fence) {
        VkResult wr = g_vk.waitForFences(g_vk.dev, 1, &s->vk->fence, VK_TRUE, 200000000ULL);
        acq_fd = -1;
        if (wr != VK_SUCCESS) {
            if (__atomic_exchange_n(&g_logged_fence_err, 1, __ATOMIC_ACQ_REL) == 0) {
                LOGW("vkWaitForFences failed: %d", (int)wr);
            }
            rc = 0;
            goto fail;
        }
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
        rc = WLGPU_PRESENT_ABORTED;
        goto fail;
    }

    int eff_opaque = (b->opaque || opaque_override) ? 1 : 0;
    ARect sr = { 0, 0, (int32_t)tw, (int32_t)th };
    if (is_stream) {
        int ok = wlgpu_stream_stage_slot(gw, slot_idx, acq_fd, eff_opaque, &sr);
        acq_fd = -1;
        wlgpu_win_unlock_op(gw);
        return ok ? 1 : 0;
    }
    commit_sc_slot(gw, slot_idx, acq_fd, eff_opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    wlgpu_win_unlock_op(gw);
    return 1;

fail:
    close_fd_p(&sf_rel_fd);
    close_fd_p(&src_sync_fd);
    close_fd_p(&acq_fd);
    if (s) release_picked_slot(gw, s);
    wlgpu_win_unlock_op(gw);
    return rc;
}

int wlgpu_present_rect(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float target_hz, int opaque_override,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    return wlgpu_present_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, target_hz,
                                   opaque_override, sx, sy, sw, sh, b, 0, 0, out_done_fd);
}

int wlgpu_present_rect_try(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz, int opaque_override,
                           int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int max_busy, int *out_done_fd) {
    return wlgpu_present_rect_impl(gw, expected_gen, nw, dx, dy, dw, dh, z_order, target_hz,
                                   opaque_override, sx, sy, sw, sh, b, 1, max_busy, out_done_fd);
}

typedef int (*cpu_ahb_copy_fn)(uint32_t *dst, uint32_t dst_stride_px,
                               uint32_t cw, uint32_t ch, const void *ctx);

static int present_cpu_ahb_impl(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                                const char *sc_name,
                                int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                int32_t z_order, float target_hz, int opaque,
                                uint32_t rw, uint32_t rh,
                                cpu_ahb_copy_fn copy_fn, const void *copy_ctx, int copy_fail_rc) {
    struct gpu_slot *s = NULL;
    int rc = 0;

    wlgpu_win_lock_op(gw);
    if (win_aborted(gw, expected_gen)) { rc = WLGPU_PRESENT_ABORTED; goto fail; }

    int is_stream = wlgpu_stream_is_sink_nw(nw);
    if (is_stream) {
        if (gw->sc) detach_sc_op(gw);
    } else {
        int sc_rc = ensure_sc_op(gw, expected_gen, nw, sc_name);
        if (sc_rc != 1) { rc = sc_rc; goto fail; }
    }

    int sf_rel_fd = -1;
    int slot_idx = pick_slot(gw, expected_gen, 1, 40, &sf_rel_fd);
    if (slot_idx == SLOT_ABORTED) { rc = WLGPU_PRESENT_ABORTED; goto fail; }

    s = &gw->slots[slot_idx];
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (sf_rel_fd >= 0) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }
    pthread_mutex_lock(&gw->lock);
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    pthread_mutex_unlock(&gw->lock);
    if (!slot_ensure_shm(s, rw, rh)) {
        if (__atomic_exchange_n(&g_logged_shm_slot_err, 1, __ATOMIC_ACQ_REL) == 0) {
            LOGW("wlgpu slot_ensure_shm failed (%ux%u)", rw, rh);
        }
        rc = 0;
        goto fail;
    }

    void *bits = NULL;
    if (AHardwareBuffer_lock(s->ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &bits) != 0 || !bits) {
        if (__atomic_exchange_n(&g_logged_shm_slot_err, 1, __ATOMIC_ACQ_REL) == 0) {
            LOGW("wlgpu AHardwareBuffer_lock failed (%ux%u)", rw, rh);
        }
        rc = 0;
        goto fail;
    }
    AHardwareBuffer_Desc ad;
    AHardwareBuffer_describe(s->ahb, &ad);
    uint32_t cw = rw < ad.width ? rw : ad.width;
    uint32_t ch = rh < ad.height ? rh : ad.height;
    int copied = copy_fn((uint32_t *)bits, ad.stride, cw, ch, copy_ctx);
    AHardwareBuffer_unlock(s->ahb, NULL);
    if (!copied) { rc = copy_fail_rc; goto fail; }
    if (win_aborted(gw, expected_gen)) { rc = WLGPU_PRESENT_ABORTED; goto fail; }

    ARect sr = { 0, 0, (int32_t)rw, (int32_t)rh };
    if (is_stream) {
        int ok = wlgpu_stream_stage_slot(gw, slot_idx, -1, opaque, &sr);
        wlgpu_win_unlock_op(gw);
        return ok ? 1 : 0;
    }
    commit_sc_slot(gw, slot_idx, -1, opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    wlgpu_win_unlock_op(gw);
    return 1;

fail:
    if (s) release_picked_slot(gw, s);
    wlgpu_win_unlock_op(gw);
    return rc;
}

struct shm_copy_ctx {
    const uint8_t *sp;
    uint32_t src_stride;
    int opaque;
};

static int copy_shm_cb(uint32_t *dst, uint32_t dst_stride_px, uint32_t cw, uint32_t ch, const void *vctx) {
    const struct shm_copy_ctx *ctx = (const struct shm_copy_ctx *)vctx;
    return wl_shm_copy_bgra(dst, dst_stride_px, ctx->sp, ctx->src_stride, cw, ch, ctx->opaque);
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
    struct shm_copy_ctx ctx = {
        .sp = src_base + (size_t)cy * src_stride + (size_t)cx * 4,
        .src_stride = src_stride,
        .opaque = opaque,
    };
    return present_cpu_ahb_impl(gw, expected_gen, nw, "oronix-wl-sub",
                                dx, dy, dw, dh, z_order, target_hz, opaque,
                                (uint32_t)rw, (uint32_t)rh, copy_shm_cb, &ctx, -1);
}

struct rgba_copy_ctx {
    const uint32_t *rgba;
    uint32_t w_px;
};

static int copy_rgba_cb(uint32_t *dst, uint32_t dst_stride_px, uint32_t cw, uint32_t ch, const void *vctx) {
    const struct rgba_copy_ctx *ctx = (const struct rgba_copy_ctx *)vctx;
    for (uint32_t y = 0; y < ch; y++) {
        memcpy(dst + (size_t)y * dst_stride_px, ctx->rgba + (size_t)y * ctx->w_px, (size_t)cw * sizeof(uint32_t));
    }
    return 1;
}

int wlgpu_present_rgba(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, const uint32_t *rgba, uint32_t w_px, uint32_t h_px) {
    if (!gw || !nw || !rgba || w_px == 0 || h_px == 0 || dw <= 0 || dh <= 0) return 0;
    struct rgba_copy_ctx ctx = { .rgba = rgba, .w_px = w_px };
    return present_cpu_ahb_impl(gw, expected_gen, nw, "oronix-wl-cursor",
                                dx, dy, dw, dh, z_order, 0.0f, 0,
                                w_px, h_px, copy_rgba_cb, &ctx, 0);
}
