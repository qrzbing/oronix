/*
 * Wayland compositor core event loop, client socket I/O, and VSync pacing.
 */
#include "wlbridge_priv.h"

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
JavaVM *g_jvm;
jclass g_cls;

int g_running;
int g_hud_enabled = 0;
int g_allow_data_control = 0;
int g_listen_fd = -1;
int g_wake_fd = -1;
pthread_t g_thread;
char g_sock_path[256];
int32_t g_disp_w = 1920, g_disp_h = 1080, g_disp_mm_w = 240, g_disp_mm_h = 150;
int32_t g_disp_scale120 = 240, g_disp_refresh_mhz = 60000;
int g_next_win_id = 1;
int g_next_popup_id = 1;
uint32_t g_popup_order = 1;
char g_act_tokens[MAX_ACT_TOKENS][32];
int g_act_tok_next;
uint32_t g_act_tok_seq;
int g_keymap_fd = -1;

struct wl_client g_clients[MAX_CLIENTS];
struct wl_win g_wins[MAX_WINS];
struct wl_popup g_popups[MAX_POPUPS];

static uint8_t detect_box64_pid(pid_t pid) {
    if (pid <= 0) return 0;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[1024];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    const char *base = strrchr(buf, '/');
    base = base ? base + 1 : buf;
    return (strcmp(base, "box64") == 0 || strcmp(base, "oronix-box64") == 0) ? 1 : 0;
}

void wake_server(void) {
    int fd = __atomic_load_n(&g_wake_fd, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        uint64_t one = 1;
        ssize_t r = write(fd, &one, sizeof(one));
        (void)r;
    }
}

void wl_server_set_allow_data_control(int allow) {
    int on = allow ? 1 : 0;
    pthread_mutex_lock(&g_lock);
    int prev = g_allow_data_control;
    g_allow_data_control = on;
    if (g_running && prev != on) {
        for (int i = 0; i < MAX_CLIENTS; i++) {
            struct wl_client *c = &g_clients[i];
            if (!c->in_use || c->dead || c->is_box64) continue;
            int dirty = 0;
            for (uint32_t j = 1; j < c->objs_hi; j++) {
                if (c->objs[j].type == OBJ_REGISTRY) {
                    if (on) {
                        struct msg_buf m1 = {.n = 0};
                        mb_u32(&m1, G_DATA_CTRL);
                        mb_str(&m1, "ext_data_control_manager_v1");
                        mb_u32(&m1, 1);
                        wl_send_raw(c, j, 0, m1.b, m1.n, -1); /* wl_registry.global */
                        struct msg_buf m2 = {.n = 0};
                        mb_u32(&m2, G_WLR_DATA_CTRL);
                        mb_str(&m2, "zwlr_data_control_manager_v1");
                        mb_u32(&m2, 2);
                        wl_send_raw(c, j, 0, m2.b, m2.n, -1); /* wl_registry.global */
                    } else {
                        uint32_t g1 = G_DATA_CTRL;
                        uint32_t g2 = G_WLR_DATA_CTRL;
                        wl_send_raw(c, j, 1, &g1, 4, -1); /* wl_registry.global_remove */
                        wl_send_raw(c, j, 1, &g2, 4, -1); /* wl_registry.global_remove */
                    }
                    dirty = 1;
                } else if (!on && c->objs[j].type == OBJ_DATA_DEV && c->objs[j].aux) {
                    wl_send_raw(c, j, 2, NULL, 0, -1); /* data_control_device.finished */
                    dirty = 1;
                }
            }
            if (dirty) flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

void win_request_vsync_locked(struct wl_win *w) {
    if (!win_can_present_vsync(w)) return;
    if (w->stream_active && w->stream_is_desktop) {
        queue_cb_desktop_vsync_locked();
        return;
    }
    if (!w->external_vsync) {
        queue_cb(CB_VSYNC, w->win_id, NULL, NULL);
        return;
    }
    if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 1);
    if (!w->ext_vsync_armed) {
        uint64_t now = now_us();
        uint64_t period = win_vsync_period_us(w);
        w->ext_vsync_armed = 1;
        if (w->ext_vsync_last_us > 0 && w->ext_vsync_last_us + period > now) {
            w->ext_vsync_next_us = w->ext_vsync_last_us + period;
        } else if (w->ext_vsync_last_us > 0 && now >= w->ext_vsync_last_us) {
            uint64_t k = (now - w->ext_vsync_last_us) / period + 1ULL;
            w->ext_vsync_next_us = w->ext_vsync_last_us + k * period;
        } else {
            w->ext_vsync_next_us = now + period;
        }
    }
    wake_server();
}

void fire_win_vsync_locked(struct wl_win *win, uint32_t time_ms,
                           uint64_t pres_ns, uint32_t pres_flags) {
    if (!win_can_present_vsync(win)) return;
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->in_use || c->dead) return;
    struct wl_pres_info pi;
    const struct wl_pres_info *pip = NULL;
    if (c->pres_fb_inflight > 0) {
        uint32_t out_id = c->primary_output_id;
        struct wl_obj *oo = out_id ? obj_get(c, out_id) : NULL;
        if (!oo || oo->type != OBJ_OUTPUT) {
            out_id = 0;
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_OUTPUT) { out_id = i; break; }
            }
            c->primary_output_id = out_id;
        }
        pi = (struct wl_pres_info){
            .output_id = out_id,
            .sec = pres_ns / 1000000000ULL,
            .nsec = (uint32_t)(pres_ns % 1000000000ULL),
            .refresh_ns = win_vsync_period_ns(win),
            .seq = 0ULL,
            .flags = pres_flags,
        };
        pip = &pi;
    }
    fire_tree_frames(c, surf_get(c, win->surf_id), time_ms, pip, 0);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].win_idx == wi &&
            popup_host_nw(&g_popups[i]) && !g_popups[i].done_sent) {
            fire_tree_frames(c, surf_get(c, g_popups[i].surf_id), time_ms, pip, 0);
        }
    }
    cursor_fire_vsync_frames_locked(c, win, time_ms);
    flush_or_wake(c);
}

void drain_external_vsyncs_locked(uint64_t now) {
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->external_vsync) continue;
        if (!w->nw || (w->stream_active && w->stream_culled)) {
            if (w->ext_vsync_armed) {
                w->ext_vsync_armed = 0;
                w->ext_vsync_next_us = 0;
                if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 0);
            }
            if (w->gpu) w->ext_tx_seen_seq = wlgpu_win_tx_done_seq(w->gpu, NULL);
            continue;
        }
        if (!w->ext_vsync_armed) {
            if (w->gpu) w->ext_tx_seen_seq = wlgpu_win_tx_done_seq(w->gpu, NULL);
            continue;
        }
        uint64_t period = win_vsync_period_us(w);
        int fire = 0;
        int from_latch = 0;
        uint64_t fire_us = now;
        if (w->gpu) {
            uint64_t tx_us = 0;
            uint32_t seq = wlgpu_win_tx_done_seq(w->gpu, &tx_us);
            if (seq != w->ext_tx_seen_seq) {
                w->ext_tx_seen_seq = seq;
                uint64_t latch_us = tx_us > 0 ? tx_us : now;
                uint64_t elapsed = (w->ext_vsync_last_us > 0 && latch_us >= w->ext_vsync_last_us)
                                   ? (latch_us - w->ext_vsync_last_us) : 0ULL;
                uint64_t min_interval = (period * 5ULL) / 8ULL;
                if (w->ext_vsync_last_us == 0 || elapsed >= min_interval) {
                    fire = 1;
                    from_latch = 1;
                    fire_us = latch_us;
                } else {
                    wlgpu_win_set_tx_wake(w->gpu, 1, 1);
                }
            }
        }
        uint64_t next_us = w->ext_vsync_next_us;
        if (!fire && next_us > 0 && now + 500ULL >= next_us) {
            fire = 1;
            fire_us = now;
        }
        if (fire) {
            w->ext_vsync_armed = 0;
            w->ext_vsync_next_us = 0;
            w->ext_vsync_last_us = from_latch ? fire_us : ((now >= next_us) ? now : next_us);
            if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 0);
            fire_win_vsync_locked(w, (uint32_t)(fire_us / 1000ULL), fire_us * 1000ULL,
                                  (w->stream_active && !w->stream_is_desktop) ? 0U : 0x1U);
        }
    }
}

int ext_vsync_poll_timeout_locked(uint64_t now) {
    int min_ms = -1;
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->external_vsync || !w->nw ||
            (w->stream_active && w->stream_culled) || !w->ext_vsync_armed) continue;
        if (w->gpu) {
            uint64_t tx_us = 0;
            uint32_t seq = wlgpu_win_tx_done_seq(w->gpu, &tx_us);
            if (seq != w->ext_tx_seen_seq) return 0;
        }
        if (w->ext_vsync_next_us == 0 || now + 500ULL >= w->ext_vsync_next_us) return 0;
        uint64_t rem_us = w->ext_vsync_next_us - now;
        uint64_t ms = (rem_us + 500ULL) / 1000ULL;
        if (ms < 1ULL) ms = 1ULL;
        int ims = (ms > (uint64_t)INT32_MAX) ? INT32_MAX : (int)ms;
        if (min_ms < 0 || ims < min_ms) min_ms = ims;
    }
    return min_ms;
}

void client_destroy(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    if (!c->in_use) return;
    dnd_on_client_destroy(cidx);
    cursor_on_client_destroy(cidx);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].client_idx == cidx) destroy_popup(&g_popups[i], 1);
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx) destroy_win(&g_wins[i], 1);
    }
    c->dead = 1;
    on_data_source_gone(cidx, 0);
    on_prim_source_gone(cidx, 0);
    for (int i = 0; i < g_nrels; i++) {
        if (g_rels[i].cidx == cidx) g_rels[i].cidx = -1;
    }
    if (c->objs) {
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            uint8_t t = c->objs[i].type;
            void *p = c->objs[i].ptr;
            if (t == OBJ_SHM_POOL) pool_unref((struct shm_pool *)p);
            else if (t == OBJ_BUFFER) buf_unref((struct shm_buf *)p);
            else if (t == OBJ_REGION || t == OBJ_XDG_POS || t == OBJ_DATA_SRC || t == OBJ_PRIM_SRC ||
                     t == OBJ_LOCKED_PTR || t == OBJ_CONFINED_PTR) free(p);
            else if (t == OBJ_SUBSURFACE && p) {
                struct wl_sub *sub = (struct wl_sub *)p;
                sub_mailbox_discard(c, sub, 0);
                buf_unref(sub->cached_buf);
                free(sub);
            } else if (t == OBJ_TEXT_INPUT && p) {
                struct wl_text_input *ti = (struct wl_text_input *)p;
                free(ti->p_surr);
                free(ti);
            } else if (t == OBJ_SURFACE && p) {
                struct wl_surf *s = (struct wl_surf *)p;
                defer_destroy_gpu_win(&s->sub_layer);
                cursor_pix_unref(s->cursor_pix);
                buf_unref(s->cursor_dmabuf);
                free(s->p_stack.ids);
                free(s->c_stack.ids);
                buf_unref(s->pending_buf);
                free(s);
            } else if (t == OBJ_DMABUF_PARAMS && p) {
                struct dmabuf_params *dp = (struct dmabuf_params *)p;
                if (dp->fd >= 0) close(dp->fd);
                free(dp);
            }
        }
        free(c->objs);
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) free(c->srv_objs[i].tool);
        free(c->srv_objs);
    }
    for (int i = 0; i < c->in_nfds; i++) close(c->in_fds[i]);
    for (int i = 0; i < c->out_nfds; i++) close(c->out_fds[i].fd);
    free(c->in_buf);
    free(c->out_buf);
    if (c->fd >= 0) close(c->fd);
    memset(c, 0, sizeof(*c));
    c->fd = -1;
}

static void client_read(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    for (;;) {
        if (c->in_cap - c->in_len < 16384) {
            if (c->in_cap >= MAX_IN_BUF) { c->dead = 1; return; }
            size_t nc = c->in_cap ? c->in_cap * 2 : 65536;
            if (nc > MAX_IN_BUF) nc = MAX_IN_BUF;
            uint8_t *nb = realloc(c->in_buf, nc);
            if (!nb) { c->dead = 1; return; }
            c->in_buf = nb;
            c->in_cap = nc;
        }
        struct iovec iov = { .iov_base = c->in_buf + c->in_len, .iov_len = c->in_cap - c->in_len };
        char cbuf[CMSG_SPACE(sizeof(int) * 32)];
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);

        ssize_t n = recvmsg(c->fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            c->dead = 1;
            return;
        }
        if (n == 0) { c->dead = 1; return; }
        c->in_len += (size_t)n;

        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                int nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                int *fds = (int *)CMSG_DATA(cm);
                for (int i = 0; i < nf; i++) {
                    if (c->in_nfds < MAX_FDS) c->in_fds[c->in_nfds++] = fds[i];
                    else { close(fds[i]); c->dead = 1; }
                }
            }
        }
    }

    size_t off = 0;
    while (!c->dead && c->in_len - off >= 8) {
        uint32_t hdr[2];
        memcpy(hdr, c->in_buf + off, 8);
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xffff);
        if (sz < 8 || (sz & 3) != 0) { c->dead = 1; break; }
        if (c->in_len - off < sz) break;
        dispatch_msg(cidx, hdr[0], op, c->in_buf + off + 8, sz - 8);
        off += sz;
    }
    if (off > 0) {
        c->in_len -= off;
        if (c->in_len > 0) memmove(c->in_buf, c->in_buf + off, c->in_len);
    }
    client_flush(c);
}

void *server_loop(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) return NULL;
    LOGI("Wayland server loop started on %s (%dx%d scale=%.3f %.1fHz)",
         g_sock_path, g_disp_w, g_disp_h, (double)g_disp_scale120 / 120.0,
         (double)g_disp_refresh_mhz / 1000.0);

    for (;;) {
        struct pollfd pfds[3 + MAX_CLIENTS + MAX_PENDING_RELS + MAX_CLIP_WRITES];
        int map[MAX_CLIENTS];
        int rel_map[MAX_PENDING_RELS];
        int cw_map[MAX_CLIP_WRITES];
        int nfds = 0, ncli = 0, nr = 0, ncw = 0, cr_idx = -1;
        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        pfds[nfds++] = (struct pollfd){ .fd = g_listen_fd, .events = POLLIN };
        pfds[nfds++] = (struct pollfd){ .fd = g_wake_fd, .events = POLLIN };
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (!g_clients[i].in_use) continue;
            if (g_clients[i].dead) { client_destroy(i); continue; }
            short ev = POLLIN;
            if (g_clients[i].out_len > 0 || g_clients[i].out_nfds > 0) ev |= POLLOUT;
            map[ncli++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clients[i].fd, .events = ev };
        }
        int rel_base = nfds;
        for (int i = 0; i < g_nrels; i++) {
            rel_map[nr++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_rels[i].fd, .events = POLLIN };
        }
        if (g_clip_read.fd >= 0) {
            cr_idx = nfds;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_read.fd, .events = POLLIN };
        }
        int cw_base = nfds;
        for (int i = 0; i < g_nclip_writes; i++) {
            cw_map[ncw++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_writes[i].fd, .events = POLLOUT };
        }
        int poll_ms = -1;
        if (has_immediate_work_locked()) {
            poll_ms = 0;
        } else {
            if (g_nsub_mbs > 0) {
                poll_ms = 50;
            } else {
                for (int i = 0; i < MAX_WINS; i++) {
                    if (g_wins[i].in_use && g_wins[i].mb_buf) { poll_ms = 50; break; }
                }
            }
            int ext_ms = ext_vsync_poll_timeout_locked(now_us());
            if (ext_ms >= 0 && (poll_ms < 0 || ext_ms < poll_ms)) poll_ms = ext_ms;
            struct timespec sts;
            clock_gettime(CLOCK_MONOTONIC, &sts);
            int64_t snow_ns = (int64_t)sts.tv_sec * 1000000000LL + (int64_t)sts.tv_nsec;
            int stream_ms = wlgpu_stream_sink_poll_timeout_ms(snow_ns);
            if (stream_ms >= 0 && (poll_ms < 0 || stream_ms < poll_ms)) poll_ms = stream_ms;
            if (g_clip_read.fd >= 0) {
                uint64_t now = clip_now_ms();
                uint64_t idle_elapsed = (now >= g_clip_read.last_rx_ms) ? (now - g_clip_read.last_rx_ms) : 0;
                uint64_t total_elapsed = (now >= g_clip_read.start_ms) ? (now - g_clip_read.start_ms) : 0;
                uint64_t rem_idle = (idle_elapsed < CLIP_READ_IDLE_MS) ? (CLIP_READ_IDLE_MS - idle_elapsed) : 0;
                uint64_t rem_total = (total_elapsed < CLIP_READ_TOTAL_MS) ? (CLIP_READ_TOTAL_MS - total_elapsed) : 0;
                uint64_t rem = rem_idle < rem_total ? rem_idle : rem_total;
                int clip_ms = (rem > (uint64_t)INT32_MAX) ? INT32_MAX : (int)rem;
                if (poll_ms < 0 || clip_ms < poll_ms) poll_ms = clip_ms;
            }
        }
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        drain_cbs(env);

        int pr = poll(pfds, (nfds_t)nfds, poll_ms);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            ssize_t r = read(g_wake_fd, &tmp, sizeof(tmp));
            (void)r;
        }
        /* Reap completed async GPU blit fences in reverse order before processing new reads */
        for (int i = nr - 1; i >= 0; i--) {
            if (!(pfds[rel_base + i].revents & (POLLIN | POLLERR | POLLHUP | POLLNVAL))) continue;
            int ri = rel_map[i];
            if (ri >= g_nrels) continue;
            struct pending_rel pr_ent = g_rels[ri];
            if (pr_ent.cidx >= 0) {
                struct wl_client *rc = &g_clients[pr_ent.cidx];
                if (rc->in_use && !rc->dead && pr_ent.buf_id) {
                    struct wl_obj *bo = obj_get(rc, pr_ent.buf_id);
                    if (bo && bo->type == OBJ_BUFFER && bo->ptr == pr_ent.buf) {
                        wl_send_raw(rc, pr_ent.buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
                        client_flush(rc);
                    }
                }
            }
            buf_unref(pr_ent.buf);
            close(pr_ent.fd);
            g_rels[ri] = g_rels[--g_nrels];
        }
        drain_pending_surface_ops();
        drain_external_vsyncs_locked(now_us());
        if (cr_idx >= 0 && g_clip_read.fd >= 0 &&
            (pfds[cr_idx].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            handle_clip_read_ready(pfds[cr_idx].revents);
        }
        if (g_clip_read.fd >= 0) {
            uint64_t now = clip_now_ms();
            if ((now >= g_clip_read.last_rx_ms && now - g_clip_read.last_rx_ms >= CLIP_READ_IDLE_MS) ||
                (now >= g_clip_read.start_ms && now - g_clip_read.start_ms >= CLIP_READ_TOTAL_MS)) {
                LOGW("Clipboard read timed out (is_file=%d len=%zu)", g_clip_read.is_file, g_clip_read.len);
                clip_read_abort();
            }
        }
        for (int i = ncw - 1; i >= 0; i--) {
            if (!(pfds[cw_base + i].revents & (POLLOUT | POLLERR | POLLHUP | POLLNVAL))) continue;
            int wi = cw_map[i];
            if (wi >= g_nclip_writes) continue;
            struct clip_write *cw = &g_clip_writes[wi];
            int done = (pfds[cw_base + i].revents & (POLLERR | POLLHUP | POLLNVAL)) != 0;
            if (!done) done = clip_write_step(cw);
            if (done) {
                clip_write_close(cw);
                g_clip_writes[wi] = g_clip_writes[--g_nclip_writes];
            }
        }
        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (cfd < 0) break;
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (!g_clients[i].in_use) { slot = i; break; }
                if (slot < 0) { close(cfd); continue; }
                memset(&g_clients[slot], 0, sizeof(g_clients[slot]));
                g_clients[slot].in_use = 1;
                g_clients[slot].fd = cfd;
                struct ucred cred;
                socklen_t clen = sizeof(cred);
                if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0 &&
                    clen == sizeof(cred) && cred.pid > 0) {
                    g_clients[slot].pid = cred.pid;
                    g_clients[slot].is_box64 = detect_box64_pid(cred.pid);
                }
                g_clients[slot].next_srv_id = WL_SERVER_ID_START;
                obj_set(&g_clients[slot], 1, OBJ_DISPLAY, 1, NULL, 0);
            }
        }
        for (int i = 0; i < ncli; i++) {
            int ci = map[i];
            if (!g_clients[ci].in_use) continue;
            if (pfds[2 + i].revents & (POLLERR | POLLHUP | POLLNVAL)) g_clients[ci].dead = 1;
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLIN)) client_read(ci);
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLOUT)) client_flush(&g_clients[ci]);
            if (g_clients[ci].dead) client_destroy(ci);
        }
        drain_pending_surface_ops();
        drain_external_vsyncs_locked(now_us());
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        wl_stream_maybe_composite();
        drain_cbs(env);
    }

    drain_deferred_gpu_work();
    drain_cbs(env);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("Wayland server loop stopped");
    return NULL;
}
