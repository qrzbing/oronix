/*
 * Wayland compositor presentation orchestration: deferred GPU cleanup queues,
 * gw_list detach batching, unified SHM/dmabuf unlock-present-relock paths,
 * pending fence release tracking, mailbox drain, and pending surface ops.
 */
#include "wlbridge_priv.h"

struct pending_rel g_rels[MAX_PENDING_RELS];
int g_nrels;

/* Deferred GPU cleanup queues populated under g_lock and drained outside g_lock by server_loop / nativeStop. */
static struct wlgpu_buf **g_dead_gpu_bufs;
static int g_ndead_gpu_bufs, g_dead_gpu_bufs_cap;
static struct wlgpu_win **g_dead_gpu_wins;
static int g_ndead_gpu_wins, g_dead_gpu_wins_cap;
static struct wlgpu_win **g_dead_detach_wins;
static int g_ndead_detach_wins, g_dead_detach_wins_cap;

void defer_free_gpu_buf(struct wlgpu_buf *gb) {
    if (!gb) return;
    if (g_ndead_gpu_bufs >= g_dead_gpu_bufs_cap) {
        int nc = g_dead_gpu_bufs_cap ? (g_dead_gpu_bufs_cap * 2) : 32;
        struct wlgpu_buf **na = realloc(g_dead_gpu_bufs, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred dmabuf free"); return; }
        g_dead_gpu_bufs = na;
        g_dead_gpu_bufs_cap = nc;
    }
    g_dead_gpu_bufs[g_ndead_gpu_bufs++] = gb;
    wake_server();
}

void defer_destroy_gpu_win(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    if (g_ndead_gpu_wins >= g_dead_gpu_wins_cap) {
        int nc = g_dead_gpu_wins_cap ? (g_dead_gpu_wins_cap * 2) : 32;
        struct wlgpu_win **na = realloc(g_dead_gpu_wins, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred wlgpu_win destroy"); return; }
        g_dead_gpu_wins = na;
        g_dead_gpu_wins_cap = nc;
    }
    g_dead_gpu_wins[g_ndead_gpu_wins++] = gw;
    wake_server();
}

void defer_detach_gpu_win(struct wlgpu_win *gw) {
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    for (int i = 0; i < g_ndead_detach_wins; i++) {
        if (g_dead_detach_wins[i] == gw) return;
    }
    if (g_ndead_detach_wins >= g_dead_detach_wins_cap) {
        int nc = g_dead_detach_wins_cap ? (g_dead_detach_wins_cap * 2) : 32;
        struct wlgpu_win **na = realloc(g_dead_detach_wins, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred wlgpu_win detach"); return; }
        g_dead_detach_wins = na;
        g_dead_detach_wins_cap = nc;
    }
    wlgpu_win_ref(gw);
    g_dead_detach_wins[g_ndead_detach_wins++] = gw;
    wake_server();
}

void drain_deferred_gpu_work(void) {
    struct wlgpu_win **det = NULL, **des = NULL;
    struct wlgpu_buf **bufs = NULL;
    int ndet = 0, ndes = 0, nbufs = 0;

    pthread_mutex_lock(&g_lock);
    if (g_ndead_detach_wins > 0) {
        det = g_dead_detach_wins; ndet = g_ndead_detach_wins;
        g_dead_detach_wins = NULL; g_ndead_detach_wins = 0; g_dead_detach_wins_cap = 0;
    }
    if (g_ndead_gpu_wins > 0) {
        des = g_dead_gpu_wins; ndes = g_ndead_gpu_wins;
        g_dead_gpu_wins = NULL; g_ndead_gpu_wins = 0; g_dead_gpu_wins_cap = 0;
    }
    if (g_ndead_gpu_bufs > 0) {
        bufs = g_dead_gpu_bufs; nbufs = g_ndead_gpu_bufs;
        g_dead_gpu_bufs = NULL; g_ndead_gpu_bufs = 0; g_dead_gpu_bufs_cap = 0;
    }
    pthread_mutex_unlock(&g_lock);

    for (int i = 0; i < ndet; i++) {
        wlgpu_win_detach(det[i]);
        wlgpu_win_unref(det[i]);
    }
    free(det);

    for (int i = 0; i < ndes; i++) {
        struct wlgpu_win *gw = des[i];
        wlgpu_win_destroy(&gw);
    }
    free(des);

    for (int i = 0; i < nbufs; i++) {
        wlgpu_free_dmabuf(bufs[i]);
    }
    free(bufs);
}

void gw_list_init(struct gw_list *l) {
    l->items = l->inline_buf;
    l->n = 0;
    l->cap = (int)(sizeof(l->inline_buf) / sizeof(l->inline_buf[0]));
}

void gw_list_push_cancel(struct gw_list *l, struct wlgpu_win *gw) {
    if (!gw) return;
    if (!l) {
        defer_detach_gpu_win(gw);
        return;
    }
    for (int i = 0; i < l->n; i++) {
        if (l->items[i] == gw) return;
    }
    if (l->n >= l->cap) {
        int nc = l->cap * 2;
        struct wlgpu_win **ni;
        if (l->items == l->inline_buf) {
            ni = malloc((size_t)nc * sizeof(*ni));
            if (!ni) { defer_detach_gpu_win(gw); return; }
            memcpy(ni, l->inline_buf, (size_t)l->n * sizeof(*ni));
        } else {
            ni = realloc(l->items, (size_t)nc * sizeof(*ni));
            if (!ni) { defer_detach_gpu_win(gw); return; }
        }
        l->items = ni;
        l->cap = nc;
    }
    wlgpu_win_ref(gw);
    wlgpu_win_cancel_wait(gw);
    l->items[l->n++] = gw;
}

void gw_list_detach_and_free(struct gw_list *l) {
    if (!l) return;
    for (int i = 0; i < l->n; i++) {
        wlgpu_win_detach(l->items[i]);
        wlgpu_win_unref(l->items[i]);
    }
    if (l->items && l->items != l->inline_buf) free(l->items);
    l->items = l->inline_buf;
    l->n = 0;
    l->cap = (int)(sizeof(l->inline_buf) / sizeof(l->inline_buf[0]));
}

/* Sound full-surface opaque check in surface-local (logical) coordinates.
 * Returns 1 ONLY when c_opaque_reg is a provably exact single rectangle covering [0, lw) x [0, lh). */
int surf_is_fully_opaque(const struct wl_surf *s) {
    if (!s || s->c_opaque_reg.empty || !s->c_opaque_reg.exact_rect) return 0;
    int64_t lw = 0, lh = 0;
    if (s->c_dw > 0 && s->c_dh > 0) {
        lw = s->c_dw;
        lh = s->c_dh;
    } else {
        int64_t sc = s->scale > 0 ? (int64_t)s->scale : 1;
        if (s->c_sw > 0 && s->c_sh > 0) {
            lw = ((int64_t)s->c_sw + sc - 1) / sc;
            lh = ((int64_t)s->c_sh + sc - 1) / sc;
        } else if (s->c_bw > 0 && s->c_bh > 0) {
            lw = ((int64_t)s->c_bw + sc - 1) / sc;
            lh = ((int64_t)s->c_bh + sc - 1) / sc;
        } else {
            return 0;
        }
    }
    if (lw <= 0 || lh <= 0) return 0;
    return s->c_opaque_reg.x <= 0 &&
           s->c_opaque_reg.y <= 0 &&
           s->c_opaque_reg.x + s->c_opaque_reg.w >= lw &&
           s->c_opaque_reg.y + s->c_opaque_reg.h >= lh;
}

/* Route wl_shm through ASurfaceControl so the host SurfaceView BLAST layer never
 * gets a buffer-to-display scale transform that would distort child subsurface coordinates.
 * Caller holds g_lock on entry; unlocks g_lock across the SHM copy/present and relocks before returning. */
int present_shm_opaque_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                                int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                int32_t z_order, float hz, struct shm_buf *b,
                                int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                                int surf_opaque) {
    if (!c || !c->in_use || c->dead || !layer || !nw || !b || !b->pool || !b->pool->map || !b->pool->map->data) {
        return 0;
    }
    struct shm_map *map = b->pool->map;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)map->size) return 0;

    struct wlgpu_win *gw = wlgpu_win_ensure(layer);
    if (!gw) return 0;
    wlgpu_win_ref(gw);
    uint32_t snap_gen = wlgpu_win_detach_gen(gw);
    ANativeWindow_acquire(nw);
    shm_map_ref(map);
    uint32_t offset = b->offset, stride = b->stride, bw = b->w, bh = b->h;
    int opaque = (b->format == 1) || (surf_opaque != 0);
    size_t map_size = map->size;

    pthread_mutex_unlock(&g_lock);
    int rc = wlgpu_present_shm(gw, snap_gen, nw, dx, dy, dw, dh, z_order, hz, opaque,
                               map->data + offset, stride, bw, bh, sx, sy, sw, sh);
    shm_map_unref(map);
    ANativeWindow_release(nw);
    wlgpu_win_unref(gw);
    pthread_mutex_lock(&g_lock);

    if (rc == -1) {
        LOGW("SIGBUS reading wl_shm buffer (%ux%u stride=%u offset=%u pool=%zu); disconnecting client",
             bw, bh, stride, offset, map_size);
        if (c->in_use && !c->dead) send_error(c, 1, 3, "truncated shm pool");
    }
    return rc;
}

int present_shm_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                         int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                         int32_t z_order, float hz, struct shm_buf *b,
                         int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    return present_shm_opaque_unlocked(c, layer, nw, dx, dy, dw, dh, z_order, hz, b,
                                       sx, sy, sw, sh, 0);
}

void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float hz, struct shm_buf *b,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)present_shm_unlocked(c, layer, nw, dx, dy, dw, dh, z_order, hz, b,
                               sx, sy, sw, sh);
}

int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf) {
    if (g_nrels < MAX_PENDING_RELS) {
        buf->refs++;
        g_rels[g_nrels++] = (struct pending_rel){ .fd = fd, .cidx = cidx, .buf_id = buf_id, .buf = buf };
        return 1;
    }
    pthread_mutex_unlock(&g_lock);
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, 200);
    close(fd);
    pthread_mutex_lock(&g_lock);
    return 0;
}

/* Unified unlock -> wlgpu_present_rect* -> relock -> add_pending_rel/release_buf_if_live helper
 * shared across window commits, mailbox drains, subsurfaces, popups, and hardware cursors.
 * Caller holds g_lock and a ref on req->buf (caller still calls buf_unref). */
int present_dmabuf_unlocked(struct dmabuf_present_req *req) {
    if (!req) return 0;
    req->out_gw = NULL;
    req->out_snap_gen = 0;
    req->out_released = 0;
    if (!req->c || !req->layer || !req->nw || !req->buf) return 0;

    struct wlgpu_win *gw = wlgpu_win_ensure(req->layer);
    if (!gw) {
        if (req->c->in_use && !req->c->dead) {
            release_buf_if_live(req->c, req->buf_id, req->buf);
            if (req->flush_on_release) client_flush(req->c);
        }
        req->out_released = 1;
        return 0;
    }
    if (req->ext_vsync) wlgpu_win_set_tx_wake(gw, 1, req->ext_vsync_armed);
    wlgpu_win_set_stream_culled(gw, req->stream_culled);
    wlgpu_win_ref(gw);
    uint32_t snap_gen = wlgpu_win_detach_gen(gw);
    ANativeWindow *nw = req->nw;
    ANativeWindow_acquire(nw);
    struct wlgpu_buf *gbuf = req->buf->gpu;

    int nonblock = req->nonblock;
    int max_busy = req->max_busy;
    int32_t dx = req->dx, dy = req->dy, dw = req->dw, dh = req->dh, z = req->z_order;
    float hz = req->hz;
    int opaque_override = req->opaque_override ? 1 : 0;
    int32_t sx = req->sx, sy = req->sy, sw = req->sw, sh = req->sh;

    pthread_mutex_unlock(&g_lock);
    int done_fd = -1;
    int rc = nonblock
        ? wlgpu_present_rect_try(gw, snap_gen, nw, dx, dy, dw, dh, z, hz, opaque_override,
                                 sx, sy, sw, sh, gbuf, max_busy, &done_fd)
        : wlgpu_present_rect(gw, snap_gen, nw, dx, dy, dw, dh, z, hz, opaque_override,
                             sx, sy, sw, sh, gbuf, &done_fd);
    ANativeWindow_release(nw);
    wlgpu_win_unref(gw);
    pthread_mutex_lock(&g_lock);

    req->out_gw = gw;
    req->out_snap_gen = snap_gen;

    if (rc == WLGPU_PRESENT_BUSY && req->skip_release_on_busy) {
        if (done_fd >= 0) close(done_fd);
        return rc;
    }

    struct wl_client *c = &g_clients[req->cidx];
    int live = (c->in_use && !c->dead);
    if (live && req->live_win_idx >= 0) {
        struct wl_win *lw = &g_wins[req->live_win_idx];
        live = (lw->in_use && lw->win_id == req->live_id);
    }
    if (live && req->live_popup_idx >= 0) {
        struct wl_popup *lp = &g_popups[req->live_popup_idx];
        live = (lp->in_use && lp->popup_id == req->live_id && !lp->done_sent);
    }

    int deferred = 0;
    if (done_fd >= 0) {
        deferred = add_pending_rel(done_fd, live ? req->cidx : -1, req->buf_id, req->buf);
    }
    c = &g_clients[req->cidx];
    if (!deferred && c->in_use && !c->dead) {
        release_buf_if_live(c, req->buf_id, req->buf);
        if (req->flush_on_release) client_flush(c);
    }
    req->out_released = 1;
    return rc;
}

static void drain_win_mailboxes(void) {
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->mb_buf) continue;
        int cidx = w->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            win_mailbox_discard(c, w, 0);
            continue;
        }
        if (!w->nw) {
            win_mailbox_discard(c, w, 1);
            client_flush(c);
            continue;
        }
        int snap_win_id = w->win_id;
        uint32_t snap_surf_id = w->surf_id;
        uint32_t snap_geom = w->geom_gen;
        uint32_t snap_attach_seq = w->attach_seq;
        struct wl_surf *s = surf_get(c, w->surf_id);
        int had_gpu = (w->gpu != NULL);
        int32_t dx, dy, dw, dh;
        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
        float hz = win_target_refresh_hz(w);
        uint32_t ts_ms = w->mb_ts_ms;
        uint32_t age = (uint32_t)(now_ms() - ts_ms);

        /* Pop mailbox entry under g_lock so concurrent nativeDetachSurface cannot double-release it. */
        struct shm_buf *mb = w->mb_buf;
        uint32_t mb_id = w->mb_buf_id;
        int32_t sx = w->mb_sx, sy = w->mb_sy, sw = w->mb_sw, sh = w->mb_sh;
        uint32_t mb_pfb[MAX_PRES_FBS];
        int mb_pn = 0;
        pres_take_list(mb_pfb, &mb_pn, w->mb_pres_fb, &w->mb_pres_n);
        w->mb_buf = NULL;
        w->mb_buf_id = 0;
        w->mb_sx = w->mb_sy = w->mb_sw = w->mb_sh = 0;
        w->mb_ts_ms = 0;

        int surf_opaque = surf_is_fully_opaque(s);
        int eff_opaque = (buf_format_is_opaque(mb) || surf_opaque) ? 1 : 0;

        struct dmabuf_present_req req = {
            .c = c, .cidx = cidx, .layer = &w->gpu, .nw = w->nw,
            .buf = mb, .buf_id = mb_id,
            .dx = dx, .dy = dy, .dw = dw, .dh = dh,
            .z_order = DMABUF_BASE_Z, .hz = hz,
            .opaque_override = surf_opaque,
            .sx = sx, .sy = sy, .sw = sw, .sh = sh,
            .nonblock = (age < 500U), .max_busy = 3,
            .ext_vsync = w->external_vsync, .ext_vsync_armed = w->ext_vsync_armed,
            .stream_culled = (w->stream_active && w->stream_culled) ? 1 : 0,
            .flush_on_release = 1, .skip_release_on_busy = 1,
            .live_win_idx = i, .live_popup_idx = -1, .live_id = snap_win_id,
        };
        int rc = present_dmabuf_unlocked(&req);

        w = &g_wins[i];
        c = &g_clients[cidx];
        int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_win_id);
        int same_attach = (win_live && w->attach_seq == snap_attach_seq);
        if (rc == WLGPU_PRESENT_BUSY) {
            if (win_live && w->nw && same_attach && !w->mb_buf) {
                w->mb_buf = mb;
                w->mb_buf_id = mb_id;
                w->mb_sx = sx; w->mb_sy = sy; w->mb_sw = sw; w->mb_sh = sh;
                w->mb_ts_ms = ts_ms;
                if (mb_pn > 0) {
                    if (win_can_present_vsync(w)) {
                        pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, mb_pfb, &mb_pn);
                    } else {
                        pres_discard_list(c, mb_pfb, &mb_pn);
                        client_flush(c);
                    }
                }
                continue;
            }
            pres_discard_list(c, mb_pfb, &mb_pn);
            if (c->in_use && !c->dead) {
                release_buf_if_live(c, mb_id, mb);
                client_flush(c);
            }
            buf_unref(mb);
            continue;
        }

        if (rc == 1 && win_live && same_attach) {
            win_log_first_frame_locked(w, mb, eff_opaque);
            wl_hud_record_frame(w, 0, WL_HUD_MODE_DMABUF);
            if (w->stream_active && w->stream_is_desktop && !w->stream_culled) {
                queue_cb_desktop_vsync_locked();
            }
            s = surf_get(c, snap_surf_id);
            if (s && win_can_present_vsync(w)) {
                int prev_pres = s->c_pres_n;
                if (mb_pn > 0) {
                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, mb_pfb, &mb_pn);
                } else {
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                }
                if (s->c_pres_n > 0) win_request_vsync_locked(w);
                if (prev_pres > 0) client_flush(c);
            } else {
                int had_pres = (mb_pn > 0) || (s && s->c_pres_n > 0);
                if (s) pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                pres_discard_list(c, mb_pfb, &mb_pn);
                if (had_pres && c->in_use && !c->dead) client_flush(c);
            }
            if (!had_gpu && w->gpu && s && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                s->stack_dirty = 1;
                w->needs_resync = 1;
            }
            if (w->geom_gen != snap_geom) {
                w->needs_resync = 1;
            }
        } else {
            int had_mb_pres = (mb_pn > 0);
            pres_discard_list(c, mb_pfb, &mb_pn);
            if (had_mb_pres && c->in_use && !c->dead) client_flush(c);
            if ((rc == 1 || rc == WLGPU_PRESENT_ABORTED) && win_live && w->geom_gen != snap_geom && w->nw) {
                w->needs_resync = 1;
            }
        }
        buf_unref(mb);
    }
}

void drain_pending_surface_ops(void) {
    /* 1. Flush popup attach held buffers / subsurfaces & geometry resyncs off UI thread. */
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->done_sent) continue;
        if (!p->needs_attach_flush && !p->needs_resync) continue;
        int cidx = p->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
            continue;
        }
        int snap_pid = p->popup_id;
        if (p->needs_attach_flush) {
            p->needs_attach_flush = 0;
            if (popup_host_nw(p) && p->has_held) {
                struct shm_buf *hb = p->held_buf;
                uint32_t hbid = p->held_buf_id;
                int32_t sx = p->held_sx, sy = p->held_sy, sw = p->held_sw, sh = p->held_sh;
                uint32_t held_pfb[MAX_PRES_FBS];
                int held_pn = 0;
                pres_take_list(held_pfb, &held_pn, p->held_pres_fb, &p->held_pres_n);
                uint32_t snap_psid = p->surf_id;
                int snap_pwi = p->win_idx;
                struct wl_win *pw = (snap_pwi >= 0 && snap_pwi < MAX_WINS && g_wins[snap_pwi].in_use)
                                    ? &g_wins[snap_pwi] : NULL;
                int snap_pwid = pw ? pw->win_id : 0;
                uint32_t snap_attach_seq = pw ? pw->attach_seq : 0;
                p->held_buf = NULL; p->held_buf_id = 0; p->has_held = 0;
                int rc = present_popup_buf(c, cidx, p, hb, hbid, sx, sy, sw, sh);
                buf_unref(hb);
                p = &g_popups[i];
                int live = (c->in_use && !c->dead && p->in_use && p->popup_id == snap_pid && !p->done_sent);
                struct wl_surf *ps = live ? surf_get(c, snap_psid) : NULL;
                struct wl_win *pw2 = (live && p->win_idx == snap_pwi &&
                                      snap_pwi >= 0 && snap_pwi < MAX_WINS &&
                                      g_wins[snap_pwi].in_use && g_wins[snap_pwi].win_id == snap_pwid)
                                     ? &g_wins[snap_pwi] : NULL;
                int same_attach = (pw2 && pw2->attach_seq == snap_attach_seq);
                if (rc == 1 && live && ps && popup_host_nw(p) && same_attach && win_can_present_vsync(pw2)) {
                    if (held_pn > 0) {
                        pres_move_list(c, ps->c_pres_fb, &ps->c_pres_n, held_pfb, &held_pn);
                    } else {
                        pres_discard_list(c, ps->c_pres_fb, &ps->c_pres_n);
                    }
                    if (ps->c_pres_n > 0) {
                        win_request_vsync_locked(pw2);
                    }
                } else {
                    pres_discard_list(c, held_pfb, &held_pn);
                    if (c->in_use && !c->dead) client_flush(c);
                }
                if (!live) continue;
            }
            if (popup_host_nw(p)) {
                struct wl_surf *root = surf_get(c, p->surf_id);
                if (root) flush_attached_subs(c, cidx, root, 0);
                p = &g_popups[i];
                if (!c->in_use || c->dead || !p->in_use || p->popup_id != snap_pid || p->done_sent) continue;
            }
            client_flush(c);
        }
        if (p->needs_resync) {
            p->needs_resync = 0;
            struct wl_surf *root = surf_get(c, p->surf_id);
            if (root) restack_and_sync_tree(c, root, 0);
        }
    }

    /* 2. Flush window attach subsurfaces & geometry resyncs off UI thread. */
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use) continue;
        if (!w->needs_attach_flush && !w->needs_resync) continue;
        int cidx = w->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            w->needs_attach_flush = 0;
            w->needs_resync = 0;
            continue;
        }
        int snap_wid = w->win_id;
        if (w->needs_attach_flush) {
            w->needs_attach_flush = 0;
            if (w->nw) {
                struct wl_surf *root = surf_get(c, w->surf_id);
                if (root) flush_attached_subs(c, cidx, root, 0);
                w = &g_wins[i];
                if (!c->in_use || c->dead || !w->in_use || w->win_id != snap_wid) continue;
                client_flush(c);
            }
        }
        if (w->needs_resync) {
            w->needs_resync = 0;
            struct wl_surf *root = surf_get(c, w->surf_id);
            if (root) restack_and_sync_tree(c, root, 0);
        }
    }

    /* 3. Drain coalesced window and subsurface dmabuf mailboxes. */
    drain_win_mailboxes();
    drain_sub_mailboxes();

    /* 4. Sync/move hardware cursor ASurfaceControl layer off UI thread. */
    drain_soft_cursor();
}

int has_immediate_work_locked(void) {
    if (g_ndead_detach_wins > 0 || g_ndead_gpu_wins > 0 || g_ndead_gpu_bufs > 0) return 1;
    if (g_cursor.needs_sync || g_cursor.needs_move) return 1;
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && (g_wins[i].needs_attach_flush || g_wins[i].needs_resync)) return 1;
    }
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && !g_popups[i].done_sent &&
            (g_popups[i].needs_attach_flush || g_popups[i].needs_resync)) return 1;
    }
    return 0;
}

void present_reset_on_stop(void) {
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    g_nsub_mbs = 0;
}

/* Phase 1 (caller holds g_lock, <50 us): collect visible layers for up to 4 active streamed
 * windows in exact Z-order (root + collect_stack_dfs subsurfaces + mapped popups) and ref each gw. */
static void collect_stream_layers_locked(struct wlgpu_stream_layer *layers, int *nlayers, int cap) {
    int win_idxs[WLGPU_STREAM_MAX_WINS];
    int nwins = 0;
    for (int i = 0; i < MAX_WINS && nwins < WLGPU_STREAM_MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].stream_active && !g_wins[i].stream_is_desktop &&
            !g_wins[i].stream_culled && g_wins[i].nw &&
            g_wins[i].stream_tile_w > 0 && g_wins[i].stream_tile_h > 0) {
            win_idxs[nwins++] = i;
        }
    }
    for (int i = 0; i < nwins; i++) {
        for (int j = i + 1; j < nwins; j++) {
            if (g_wins[win_idxs[j]].stream_slot < g_wins[win_idxs[i]].stream_slot) {
                int tmp = win_idxs[i];
                win_idxs[i] = win_idxs[j];
                win_idxs[j] = tmp;
            }
        }
    }

    for (int k = 0; k < nwins && *nlayers < cap; k++) {
        int wi = win_idxs[k];
        struct wl_win *w = &g_wins[wi];
        struct wl_client *c = &g_clients[w->client_idx];
        if (!c->in_use || c->dead) continue;
        struct wl_surf *root = surf_get(c, w->surf_id);
        if (!root) continue;

        int win_first_layer = *nlayers;
        int32_t rdx = 0, rdy = 0, rdw = 0, rdh = 0;
        win_root_disp_rect(c, w, root, &rdx, &rdy, &rdw, &rdh);
        int prev_fit = w->stream_fit_active;
        int32_t prev_fx = w->stream_fit_x, prev_fy = w->stream_fit_y;
        int32_t prev_fw = w->stream_fit_w, prev_fh = w->stream_fit_h;
        int32_t prev_sw = w->stream_fit_src_w, prev_sh = w->stream_fit_src_h;
        int32_t s120 = win_eff_scale120(c, w);
        int32_t eff_w = (root->c_gw > 0) ? win_v2d_x(w, log_to_phys(root->c_gw, s120)) : rdw;
        int32_t eff_h = (root->c_gh > 0) ? win_v2d_y(w, log_to_phys(root->c_gh, s120)) : rdh;
        if (!w->stream_is_desktop &&
            (eff_w > w->stream_tile_w || eff_h > w->stream_tile_h) && rdw > 0 && rdh > 0 &&
            root->c_stack.n == 0) {
            /* Stubborn fixed-size app (e.g. glmark2/games ignoring configure): aspect-fit inside tile. */
            int32_t orig_w = rdw, orig_h = rdh;
            if ((int64_t)rdw * w->stream_tile_h >= (int64_t)rdh * w->stream_tile_w) {
                rdh = (int32_t)(((int64_t)rdh * w->stream_tile_w) / rdw);
                rdw = w->stream_tile_w;
            } else {
                rdw = (int32_t)(((int64_t)rdw * w->stream_tile_h) / rdh);
                rdh = w->stream_tile_h;
            }
            if (rdw < 1) rdw = 1;
            if (rdh < 1) rdh = 1;
            rdx = (w->stream_tile_w - rdw) / 2;
            rdy = (w->stream_tile_h - rdh) / 2;
            w->stream_fit_active = 1;
            w->stream_fit_x = rdx;
            w->stream_fit_y = rdy;
            w->stream_fit_w = rdw;
            w->stream_fit_h = rdh;
            w->stream_fit_src_w = orig_w;
            w->stream_fit_src_h = orig_h;
        } else {
            w->stream_fit_active = 0;
        }
        if (w->stream_fit_active != prev_fit ||
            (w->stream_fit_active &&
             (w->stream_fit_x != prev_fx || w->stream_fit_y != prev_fy ||
              w->stream_fit_w != prev_fw || w->stream_fit_h != prev_fh ||
              w->stream_fit_src_w != prev_sw || w->stream_fit_src_h != prev_sh))) {
            invalidate_client_ptr_view_locked(c, w->win_id);
        }
        collect_stream_surf_tree_locked(c, root, w, w->gpu, 0, 0, rdx, rdy, rdw, rdh,
                                        0, win_first_layer, layers, nlayers, cap);

        /* Collect mapped in-window popups sorted by ascending Z-order (p->order). */
        int plist[MAX_POPUPS];
        int np = 0;
        for (int pi = 0; pi < MAX_POPUPS; pi++) {
            struct wl_popup *p = &g_popups[pi];
            if (p->in_use && p->win_idx == wi && p->mapped && !p->done_sent) {
                plist[np++] = pi;
            }
        }
        for (int i = 0; i < np; i++) {
            for (int j = i + 1; j < np; j++) {
                if (g_popups[plist[j]].order < g_popups[plist[i]].order) {
                    int tmp = plist[i];
                    plist[i] = plist[j];
                    plist[j] = tmp;
                }
            }
        }
        for (int i = 0; i < np && *nlayers < cap; i++) {
            struct wl_popup *p = &g_popups[plist[i]];
            struct wl_surf *ps = surf_get(c, p->surf_id);
            if (!ps) continue;
            int32_t pdx = 0, pdy = 0, pdw = 0, pdh = 0;
            popup_root_disp_rect(w, p, ps, s120, &pdx, &pdy, &pdw, &pdh);
            collect_stream_surf_tree_locked(c, ps, w, p->gpu, p->phys_x, p->phys_y,
                                            pdx, pdy, pdw, pdh,
                                            1, win_first_layer, layers, nlayers, cap);
        }
    }
}

/* Two-phase lock-free stream composite (caller MUST NOT hold g_lock). */
int wl_stream_maybe_composite_at(int64_t now_ns) {
    uint32_t epoch = 0;
    int was_forced = 0;
    if (!wlgpu_stream_sink_take_due(now_ns, &epoch, &was_forced)) return 0;

    struct wlgpu_stream_layer layers[WLGPU_STREAM_MAX_LAYERS];
    int nlayers = 0;
    pthread_mutex_lock(&g_lock);
    collect_stream_layers_locked(layers, &nlayers, WLGPU_STREAM_MAX_LAYERS);
    pthread_mutex_unlock(&g_lock);

    int rc = wlgpu_stream_sink_composite(layers, nlayers, epoch, was_forced, now_ns);
    for (int i = 0; i < nlayers; i++) {
        wlgpu_win_unref(layers[i].gw);
    }
    return rc;
}

int wl_stream_maybe_composite(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t now_ns = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    return wl_stream_maybe_composite_at(now_ns);
}

static inline int f32_is_finite(float x) {
    uint32_t u = 0;
    memcpy(&u, &x, sizeof(u));
    return (u & 0x7F800000U) != 0x7F800000U;
}

static inline float f32_clean(float x, float def) {
    return f32_is_finite(x) ? x : def;
}

static inline int32_t f32_to_i32_round(float x) {
    if (!f32_is_finite(x)) return 0;
    if (x >= 2147483520.0f) return INT32_MAX;
    if (x <= -2147483520.0f) return INT32_MIN;
    return (int32_t)(x >= 0.0f ? (x + 0.5f) : (x - 0.5f));
}

/* Phase 1 Desktop scene decoder (called by wl-comp outside ctx->op_lock; acquires L3 g_lock briefly).
 * Decodes DesktopFrameOut 8i/16f commands, syncs w->desk_x/y/w/h, expands subsurfaces & popups,
 * and refs each emitted wlgpu_win*. */
int wl_desktop_expand_scene_cb(const int32_t *ints, const float *floats, int ncmds,
                               struct wlgpu_comp_layer *out_layers, int cap,
                               int32_t canvas_w, int32_t canvas_h, void *user) {
    (void)user;
    if (!ints || !floats || !out_layers || ncmds <= 0 || cap <= 0) return 0;
    if (ncmds > WLGPU_SCENE_MAX_INPUT_LAYERS) ncmds = WLGPU_SCENE_MAX_INPUT_LAYERS;

    int order[WLGPU_SCENE_MAX_INPUT_LAYERS];
    for (int i = 0; i < ncmds; i++) order[i] = i;
    /* Stable insertion sort by zOrder ascending */
    for (int i = 1; i < ncmds; i++) {
        int key = order[i];
        int32_t kz = ints[key * WLGPU_SCENE_INT_STRIDE + WLGPU_SCENE_I_Z_ORDER];
        int j = i - 1;
        while (j >= 0 && ints[order[j] * WLGPU_SCENE_INT_STRIDE + WLGPU_SCENE_I_Z_ORDER] > kz) {
            order[j + 1] = order[j];
            j--;
        }
        order[j + 1] = key;
    }

    int n = 0;
    pthread_mutex_lock(&g_lock);
    for (int k = 0; k < ncmds && n < cap; k++) {
        int idx = order[k];
        const int32_t *iv = ints + idx * WLGPU_SCENE_INT_STRIDE;
        const float *fv = floats + idx * WLGPU_SCENE_FLOAT_STRIDE;
        int32_t type = iv[WLGPU_SCENE_I_TYPE];
        uint32_t sflags = (uint32_t)iv[WLGPU_SCENE_I_FLAGS];

        float dst_x = fv[WLGPU_SCENE_F_DST_X];
        float dst_y = fv[WLGPU_SCENE_F_DST_Y];
        float dst_w = fv[WLGPU_SCENE_F_DST_W];
        float dst_h = fv[WLGPU_SCENE_F_DST_H];
        float alpha = fv[WLGPU_SCENE_F_ALPHA];
        if (!f32_is_finite(dst_x) || !f32_is_finite(dst_y) ||
            !f32_is_finite(dst_w) || !f32_is_finite(dst_h) || !f32_is_finite(alpha)) {
            continue;
        }
        if (alpha < 0.0f) alpha = 0.0f;
        if (alpha > 1.0f) alpha = 1.0f;
        if (alpha <= 0.0005f) continue;

        if (type != WLGPU_SCENE_TYPE_WAYLAND_POPUP && (!(dst_w > 0.0f) || !(dst_h > 0.0f))) {
            continue;
        }

        float radius = f32_clean(fv[WLGPU_SCENE_F_CORNER_RADIUS], 0.0f);
        if (radius < 0.0f) radius = 0.0f;
        float bw_or_sp = f32_clean(fv[WLGPU_SCENE_F_BORDER_WIDTH], 0.0f);
        float blur = f32_clean(fv[WLGPU_SCENE_F_SHADOW_BLUR], 0.0f);
        if (blur < 0.0f) blur = 0.0f;

        uint16_t lflags = 0;
        if (sflags & WLGPU_SCENE_FLAG_OPAQUE)         lflags |= WLGPU_LAYER_FLAG_FORCE_OPAQUE;
        if (sflags & WLGPU_SCENE_FLAG_CLIP_ROUNDED)   lflags |= WLGPU_LAYER_FLAG_CLIP_ROUNDED;
        if (sflags & WLGPU_SCENE_FLAG_FILTER_NEAREST) lflags |= WLGPU_LAYER_FLAG_NEAREST;
        if (sflags & WLGPU_SCENE_FLAG_PREMULTIPLIED)  lflags |= WLGPU_LAYER_FLAG_PREMULT_SRC;
        if (sflags & WLGPU_SCENE_FLAG_GRAD_HORIZ)     lflags |= WLGPU_LAYER_FLAG_GRAD_HORIZ;
        if (sflags & WLGPU_SCENE_FLAG_SHADOW_HOLLOW)  lflags |= WLGPU_LAYER_FLAG_SHADOW_HOLLOW;
        if (sflags & WLGPU_SCENE_FLAG_CSD_CROP)       lflags |= WLGPU_LAYER_FLAG_CSD_CROP;

        int32_t cx = 0, cy = 0, cw = 0, ch = 0;
        if (sflags & WLGPU_SCENE_FLAG_CLIP_RECT) {
            float fcx = fv[WLGPU_SCENE_F_CLIP_X], fcy = fv[WLGPU_SCENE_F_CLIP_Y];
            float fcw = fv[WLGPU_SCENE_F_CLIP_W], fch = fv[WLGPU_SCENE_F_CLIP_H];
            if (f32_is_finite(fcx) && f32_is_finite(fcy) &&
                f32_is_finite(fcw) && f32_is_finite(fch) && fcw > 0.0f && fch > 0.0f) {
                cx = f32_to_i32_round(fcx);
                cy = f32_to_i32_round(fcy);
                cw = f32_to_i32_round(fcw);
                ch = f32_to_i32_round(fch);
                if (cw > 0 && ch > 0) lflags |= WLGPU_LAYER_FLAG_CLIP_RECT;
            }
        }

        float u0 = 0.0f, v0 = 0.0f, u1 = 1.0f, v1 = 1.0f;
        if (sflags & WLGPU_SCENE_FLAG_UV_CROP) {
            float fu0 = fv[WLGPU_SCENE_F_UV_L], fv0 = fv[WLGPU_SCENE_F_UV_T];
            float fu1 = fv[WLGPU_SCENE_F_UV_R], fv1 = fv[WLGPU_SCENE_F_UV_B];
            if (f32_is_finite(fu0) && f32_is_finite(fv0) &&
                f32_is_finite(fu1) && f32_is_finite(fv1) &&
                fu1 > fu0 && fv1 > fv0) {
                u0 = fu0; v0 = fv0; u1 = fu1; v1 = fv1;
                lflags |= WLGPU_LAYER_FLAG_UV_CROP;
            }
        }

        struct wlgpu_comp_layer tmpl;
        memset(&tmpl, 0, sizeof(tmpl));
        tmpl.flags = lflags;
        tmpl.dst_x = dst_x;
        tmpl.dst_y = dst_y;
        tmpl.dst_w = dst_w;
        tmpl.dst_h = dst_h;
        tmpl.clip_x = cx;
        tmpl.clip_y = cy;
        tmpl.clip_w = cw;
        tmpl.clip_h = ch;
        tmpl.uv_u0 = u0;
        tmpl.uv_v0 = v0;
        tmpl.uv_u1 = u1;
        tmpl.uv_v1 = v1;
        tmpl.alpha = alpha;
        tmpl.corner_radius = radius;
        tmpl.color0 = (uint32_t)iv[WLGPU_SCENE_I_COLOR0_ARGB];
        tmpl.color1 = (uint32_t)iv[WLGPU_SCENE_I_COLOR1_ARGB];
        tmpl.border_color = (uint32_t)iv[WLGPU_SCENE_I_BORDER_ARGB];
        tmpl.border_width = bw_or_sp > 0.0f ? bw_or_sp : 0.0f;
        tmpl.shadow_spread = bw_or_sp;
        tmpl.shadow_blur = blur;

        switch (type) {
        case WLGPU_SCENE_TYPE_SOLID_RECT:
            tmpl.kind = WLGPU_LAYER_SOLID_RECT;
            tmpl.opaque = ((sflags & WLGPU_SCENE_FLAG_OPAQUE) && alpha >= 0.999f &&
                           radius <= 0.0f && tmpl.border_width <= 0.0f) ? 1 : 0;
            out_layers[n++] = tmpl;
            break;

        case WLGPU_SCENE_TYPE_SHADOW_RECT:
            tmpl.kind = WLGPU_LAYER_SHADOW;
            tmpl.opaque = 0;
            out_layers[n++] = tmpl;
            break;

        case WLGPU_SCENE_TYPE_OVERLAY_TEXTURE: {
            int32_t tid = iv[WLGPU_SCENE_I_TARGET_ID];
            if (tid < 1 || tid > WLGPU_OVERLAY_MAX_SLOTS) break;
            tmpl.kind = WLGPU_LAYER_OVERLAY_TEX;
            tmpl.tex_id = (uint32_t)tid;
            tmpl.opaque = ((sflags & WLGPU_SCENE_FLAG_OPAQUE) && alpha >= 0.999f &&
                           radius <= 0.0f) ? 1 : 0;
            out_layers[n++] = tmpl;
            break;
        }

        case WLGPU_SCENE_TYPE_WAYLAND_WINDOW: {
            struct wl_win *w = find_win(iv[WLGPU_SCENE_I_TARGET_ID]);
            if (!w || !w->in_use || !w->stream_active || !w->stream_is_desktop || w->stream_culled) {
                break;
            }
            /* Sync canvas geometry for cross-parent place_popup() bounds. */
            w->desk_x = f32_to_i32_round(dst_x);
            w->desk_y = f32_to_i32_round(dst_y);
            w->desk_w = canvas_w;
            w->desk_h = canvas_h;

            struct wl_client *c = &g_clients[w->client_idx];
            if (!c->in_use || c->dead) break;
            struct wl_surf *root = surf_get(c, w->surf_id);
            if (!root) break;

            collect_desktop_win_layers_locked(c, root, w, w->gpu, &tmpl,
                                              canvas_w, canvas_h, out_layers, &n, cap);
            if ((sflags & WLGPU_SCENE_FLAG_INCLUDE_POPUPS) && n < cap) {
                int32_t s120 = win_eff_scale120(c, w);
                float ref_w = 0.0f, ref_h = 0.0f;
                if (root->c_gw > 0 && root->c_gh > 0) {
                    ref_w = (float)win_v2d_x(w, log_to_phys(root->c_gw, s120));
                    ref_h = (float)win_v2d_y(w, log_to_phys(root->c_gh, s120));
                } else if (w->phys_w > 0 && w->phys_h > 0) {
                    ref_w = (float)(w->disp_w > 0 ? w->disp_w : w->phys_w);
                    ref_h = (float)(w->disp_h > 0 ? w->disp_h : w->phys_h);
                }
                float sx = (ref_w > 0.5f) ? (dst_w / ref_w) : 1.0f;
                float sy = (ref_h > 0.5f) ? (dst_h / ref_h) : 1.0f;
                collect_desktop_popups_locked(c, w, 0, dst_x, dst_y, sx, sy, &tmpl,
                                              canvas_w, canvas_h, out_layers, &n, cap);
            }
            break;
        }

        case WLGPU_SCENE_TYPE_WAYLAND_POPUP: {
            struct wl_win *w = find_win(iv[WLGPU_SCENE_I_TARGET_ID]);
            if (!w || !w->in_use || !w->stream_active || !w->stream_is_desktop || w->stream_culled) {
                break;
            }
            struct wl_client *c = &g_clients[w->client_idx];
            if (!c->in_use || c->dead) break;
            float sx = dst_w > 0.0f ? dst_w : 1.0f;
            float sy = dst_h > 0.0f ? dst_h : 1.0f;
            collect_desktop_popups_locked(c, w, iv[WLGPU_SCENE_I_SUB_TARGET],
                                          dst_x, dst_y, sx, sy, &tmpl,
                                          canvas_w, canvas_h, out_layers, &n, cap);
            break;
        }

        default:
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return n;
}
