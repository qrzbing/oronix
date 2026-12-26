#include "wlbridge_priv.h"
#include "wl_wm_ipc.h"

#ifdef WL_TEST_FAKE_SURFACE_CAST
#define wl_from_surface(env, s) ((void)(env), (ANativeWindow *)(s))
#else
#define wl_from_surface(env, s) ((s) ? ANativeWindow_fromSurface((env), (s)) : NULL)
#endif

/* Serializes compositor lifecycle (nativeInitGpu / nativeStart / nativeStop).
 * Never acquired under g_lock, g_stream_ctl_lock, or from server_loop. */
static pthread_mutex_t g_lifecycle_lock = PTHREAD_MUTEX_INITIALIZER;
/* Serializes stream sink open/close/layout control calls (never acquired under g_lock or by server_loop). */
static pthread_mutex_t g_stream_ctl_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_sink_owner_seq = 0;
static int64_t g_sink_active_token = 0;
static int g_sink_active_mode = -1;
static ANativeWindow *g_desk_cursor_parent_nw = NULL;
static jobject g_desk_cursor_parent_gref = NULL;

static void wl_retire_jobject_cb(void *ref) {
    if (ref) wl_retire_jobject((jobject)ref);
}

static int stream_sink_close_ctl_locked(JNIEnv *env, int notify_restore, int max_wait_ms);

static int wl_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        off += (size_t)n;
    }
    return 1;
}

int wl_create_keymap_fd_ex(const char *sock_path, int allow_proc_reopen) {
    size_t len = MIN_XKB_KEYMAP_SIZE;
    /* Prefer an unlinked O_RDONLY regular file next to the socket: Android SELinux denies
     * reopening /proc/self/fd/<memfd> O_RDONLY, leaving a memfd O_RDWR; adding F_SEAL_WRITE
     * on an O_RDWR memfd makes Linux < 6.7 kernels (without e8e17ee90eaf) reject
     * mmap(PROT_READ, MAP_SHARED) with EPERM, breaking wl_seat <7 clients (Electron 43 SEGV
     * on modifiers, Chromium XKB error). */
    if (sock_path && sock_path[0]) {
        char kpath[300];
        int pn = snprintf(kpath, sizeof(kpath), "%s.xkb", sock_path);
        if (pn > 0 && (size_t)pn < sizeof(kpath)) {
            unlink(kpath);
            int wfd = open(kpath, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
            if (wfd >= 0) {
                int rfd = -1;
                if (wl_write_all(wfd, MIN_XKB_KEYMAP, len)) {
                    (void)fchmod(wfd, 0400);
                    rfd = open(kpath, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
                    if (rfd >= 0) {
                        struct stat wst, rst;
                        if (fstat(wfd, &wst) != 0 || fstat(rfd, &rst) != 0 ||
                            !S_ISREG(rst.st_mode) ||
                            wst.st_dev != rst.st_dev || wst.st_ino != rst.st_ino ||
                            (size_t)rst.st_size != len) {
                            close(rfd);
                            rfd = -1;
                        }
                    }
                }
                unlink(kpath);
                close(wfd);
                if (rfd >= 0) return rfd;
            }
        }
    }

    int kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (kfd < 0) kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC);
    if (kfd >= 0) {
        if (wl_write_all(kfd, MIN_XKB_KEYMAP, len)) {
            lseek(kfd, 0, SEEK_SET);
            int ro = -1;
            if (allow_proc_reopen) {
                char pfd[32];
                snprintf(pfd, sizeof(pfd), "/proc/self/fd/%d", kfd);
                ro = open(pfd, O_RDONLY | O_CLOEXEC);
            }
            if (ro >= 0) {
                (void)fcntl(kfd, F_ADD_SEALS,
                            F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
                close(kfd);
                kfd = ro;
            } else {
                /* Keep F_SEAL_WRITE off while fd is O_RDWR so MAP_SHARED+PROT_READ works on
                 * Linux < 6.7; prefer F_SEAL_FUTURE_WRITE (Linux 5.1+) to block writes and
                 * writable mmaps while permitting read-only MAP_SHARED. */
                if (fcntl(kfd, F_ADD_SEALS,
                          F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_FUTURE_WRITE | F_SEAL_SEAL) != 0) {
                    (void)fcntl(kfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
                }
            }
            return kfd;
        }
        close(kfd);
    }
    return -1;
}

static void set_sub_tree_stream_culled_locked(struct wl_client *c, struct wl_surf *s, int culled, int depth) {
    if (!c || !s || depth >= MAX_SUB_DEPTH) return;
    for (int i = 0; i < s->c_stack.n; i++) {
        uint32_t cid = s->c_stack.ids[i];
        if (cid == s->id) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub_layer) wlgpu_win_set_stream_culled(cs->sub_layer, culled);
            set_sub_tree_stream_culled_locked(c, cs, culled, depth + 1);
        }
    }
    for (int i = 0; i < s->p_stack.n; i++) {
        uint32_t cid = s->p_stack.ids[i];
        if (cid == s->id || slist_find(&s->c_stack, cid) >= 0) continue;
        struct wl_surf *cs = surf_get(c, cid);
        if (cs) {
            if (cs->sub_layer) wlgpu_win_set_stream_culled(cs->sub_layer, culled);
            set_sub_tree_stream_culled_locked(c, cs, culled, depth + 1);
        }
    }
}

static void sync_win_stream_culled_locked(struct wl_win *win, int culled) {
    if (!win || !win->in_use) return;
    if (win->gpu) wlgpu_win_set_stream_culled(win->gpu, culled);
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (c->in_use) set_sub_tree_stream_culled_locked(c, surf_get(c, win->surf_id), culled, 0);
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
        if (p->gpu) wlgpu_win_set_stream_culled(p->gpu, culled);
        if (c->in_use) set_sub_tree_stream_culled_locked(c, surf_get(c, p->surf_id), culled, 0);
    }
}

/* --- JNI exports: server lifecycle, GPU queries, window/popup surfaces & focus --- */

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (wlgpu_available() ? 1 : 0)
         | (wlgpu_has_ubwc() ? 2 : 0)
         | (wlgpu_has_sync_fd() ? 4 : 0)
         | 8
         | ((wlgpu_driver_mode() & 7) << 4)
         | (wlgpu_has_drm_mod() ? (1 << 7) : 0)
         | (wlgpu_has_afbc() ? (1 << 8) : 0)
         | (wlgpu_needs_guest_present_sync() ? (1 << 9) : 0)
         | (wlgpu_has_dmaheap_import() ? (1 << 10) : 0);
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuError(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[256];
    wlgpu_copy_last_error(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(JNIEnv *env, jclass cls, jint maxLines) {
    (void)cls;
    if (maxLines <= 0) return (*env)->NewStringUTF(env, "");
    int n = (int)maxLines;
    if (n > WL_LOG_RING_CAP) n = WL_LOG_RING_CAP;
    size_t cap = (size_t)n * WL_LOG_LINE_MAX + 1U;
    char *buf = (char *)malloc(cap);
    if (!buf) return (*env)->NewStringUTF(env, "");
    (void)wl_log_format_recent(buf, cap, n);
    jstring ret = (*env)->NewStringUTF(env, buf);
    free(buf);
    return ret;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeInitGpu(JNIEnv *env, jclass cls,
                                                     jstring jDriverPath, jint targetMode) {
    (void)cls;
    char path_buf[1024];
    const char *path = NULL;
    if (jDriverPath) {
        const char *utf = (*env)->GetStringUTFChars(env, jDriverPath, NULL);
        if (!utf) return JNI_FALSE;
        size_t len = strlen(utf);
        if (len >= sizeof(path_buf)) {
            (*env)->ReleaseStringUTFChars(env, jDriverPath, utf);
            return JNI_FALSE;
        }
        memcpy(path_buf, utf, len + 1);
        (*env)->ReleaseStringUTFChars(env, jDriverPath, utf);
        path = path_buf;
    }

    pthread_mutex_lock(&g_lifecycle_lock);
    pthread_mutex_lock(&g_lock);
    int running = g_running;
    pthread_mutex_unlock(&g_lock);
    if (running) {
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    if (wlgpu_available()) {
        wlgpu_shutdown();
    }
    int ok = wlgpu_init_target(path, (int)targetMode);
    pthread_mutex_unlock(&g_lifecycle_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeProbeSystemVulkan(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[512];
    buf[0] = '\0';
    (void)wlgpu_probe_system_vulkan(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStart(JNIEnv *env, jclass cls, jstring jPath,
                                                   jint w, jint h, jint mmW, jint mmH,
                                                   jint scale, jint refreshMhz, jstring jTurnipPath) {
    char sock_buf[sizeof(((struct sockaddr_un *)0)->sun_path)];
    int sock_ok = 0;
    if (jPath) {
        const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
        if (path) {
            size_t plen = strlen(path);
            if (plen > 0 && plen < sizeof(sock_buf)) {
                memcpy(sock_buf, path, plen + 1);
                sock_ok = 1;
            }
            (*env)->ReleaseStringUTFChars(env, jPath, path);
        }
    }

    char legacy_buf[1024];
    const char *legacy_path = NULL;
    int legacy_too_long = 0;
    if (jTurnipPath) {
        const char *utf = (*env)->GetStringUTFChars(env, jTurnipPath, NULL);
        if (utf) {
            size_t len = strlen(utf);
            if (len < sizeof(legacy_buf)) {
                memcpy(legacy_buf, utf, len + 1);
                legacy_path = legacy_buf;
            } else {
                legacy_too_long = 1;
            }
            (*env)->ReleaseStringUTFChars(env, jTurnipPath, utf);
        }
    }

    pthread_mutex_lock(&g_lifecycle_lock);
    pthread_mutex_lock(&g_lock);
    if (g_running) {
        pthread_mutex_unlock(&g_lock);
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_TRUE;
    }
    pthread_mutex_unlock(&g_lock);

    if (!sock_ok || legacy_too_long) {
        if (wlgpu_available()) wlgpu_shutdown();
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    /* GPU initialization runs OUTSIDE g_lock; reuse existing backend when legacyTurnipPath == NULL. */
    if (legacy_path != NULL) {
        if (wlgpu_available()) wlgpu_shutdown();
        (void)wlgpu_init(legacy_path);
    } else if (!wlgpu_available()) {
        (void)wlgpu_init(NULL);
    }

    pthread_mutex_lock(&g_lock);
    if (!g_jvm) (*env)->GetJavaVM(env, &g_jvm);
    if (!g_cls) {
        g_cls = (*env)->NewGlobalRef(env, cls);
    }
    cb_init_mids(env, g_cls);

    snprintf(g_sock_path, sizeof(g_sock_path), "%s", sock_buf);

    unlink(g_sock_path);
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (sfd < 0) {
        g_sock_path[0] = '\0';
        pthread_mutex_unlock(&g_lock);
        wlgpu_shutdown();
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, g_sock_path);
    if (bind(sfd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(g_sock_path) + 1)) != 0 ||
        listen(sfd, 16) != 0) {
        LOGW("bind/listen(%s) failed: %s", g_sock_path, strerror(errno));
        close(sfd);
        g_sock_path[0] = '\0';
        pthread_mutex_unlock(&g_lock);
        wlgpu_shutdown();
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) {
        close(sfd);
        unlink(g_sock_path);
        g_sock_path[0] = '\0';
        pthread_mutex_unlock(&g_lock);
        wlgpu_shutdown();
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    if (g_keymap_fd < 0) {
        g_keymap_fd = wl_create_keymap_fd_ex(g_sock_path, 1);
    }

    g_disp_w = w > 0 ? w : 1920;
    g_disp_h = h > 0 ? h : 1080;
    g_disp_mm_w = mmW > 0 ? mmW : 240;
    g_disp_mm_h = mmH > 0 ? mmH : 150;
    g_disp_scale120 = scale >= 120 ? scale : 120;
    g_disp_refresh_mhz = refreshMhz > 0 ? refreshMhz : 60000;
    g_listen_fd = sfd;
    __atomic_store_n(&g_wake_fd, efd, __ATOMIC_RELEASE);
    wlgpu_set_wake_cb(wake_server);
    g_running = 1;

    if (pthread_create(&g_thread, NULL, server_loop, NULL) != 0) {
        g_running = 0;
        wlgpu_set_wake_cb(NULL);
        close(sfd); close(efd); unlink(g_sock_path);
        g_sock_path[0] = '\0';
        g_listen_fd = -1;
        __atomic_store_n(&g_wake_fd, -1, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_lock);
        wlgpu_shutdown();
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    pthread_mutex_unlock(&g_lifecycle_lock);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_lifecycle_lock);
    pthread_mutex_lock(&g_lock);
    __atomic_store_n(&g_hud_enabled, 0, __ATOMIC_RELEASE);
    g_allow_data_control = 0;
    if (!g_running) {
        pthread_mutex_unlock(&g_lock);
        pthread_mutex_unlock(&g_lifecycle_lock);
        return;
    }
    g_running = 0;
    wake_server();
    pthread_t th = g_thread;
    pthread_mutex_unlock(&g_lock);

    pthread_join(th, NULL);

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) client_destroy(i);
    for (int i = 0; i < MAX_POPUPS; i++) destroy_popup(&g_popups[i], 0);
    for (int i = 0; i < MAX_WINS; i++) destroy_win(&g_wins[i], 0);
    cursor_reset_on_stop();
    memset(g_act_tokens, 0, sizeof(g_act_tokens));
    g_act_tok_next = 0;
    data_reset_on_stop();
    present_reset_on_stop();
    pthread_mutex_unlock(&g_lock);

    /* Drain deferred GPU detaches/destroys/dmabuf frees OUTSIDE g_lock before wlgpu_shutdown. */
    wl_wm_ipc_stop();
    drain_deferred_gpu_work();
    pthread_mutex_lock(&g_stream_ctl_lock);
    (void)stream_sink_close_ctl_locked(env, 0, -1);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    wlgpu_wait_idle();
    wlgpu_set_wake_cb(NULL);
    wlgpu_shutdown();

    pthread_mutex_lock(&g_lock);
    if (g_listen_fd >= 0) { close(g_listen_fd); g_listen_fd = -1; }
    int wfd = __atomic_exchange_n(&g_wake_fd, -1, __ATOMIC_ACQ_REL);
    if (wfd >= 0) close(wfd);
    if (g_sock_path[0]) { unlink(g_sock_path); g_sock_path[0] = '\0'; }
    cb_reset_on_stop();
    pthread_mutex_unlock(&g_lock);
    wl_drain_retired_jobjects(env);
    pthread_mutex_unlock(&g_lifecycle_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint dispW, jint dispH, jint virtW, jint virtH, jint scale, jint flags) {
    (void)cls;
    ANativeWindow *nw = wl_from_surface(env, jSurface);
    struct gw_list det;
    gw_list_init(&det);

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win) {
        pthread_mutex_unlock(&g_lock);
        if (nw) ANativeWindow_release(nw);
        return JNI_FALSE;
    }
    int nw_changed = (win->nw != nw);
    if (nw_changed && win->nw != NULL) {
        /* Phase 1: detach old layers OUTSIDE g_lock before installing the new ANativeWindow. */
        int wi = (int)(win - g_wins);
        struct wl_client *oc = &g_clients[win->client_idx];
        win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) {
            struct wl_surf *root = surf_get(oc, win->surf_id);
            if (root) pres_discard_tree(oc, root, 0, 0);
            collect_detach_sub_tree(oc, root, &det, 0);
        }
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) {
                struct wl_surf *ps = surf_get(oc, p->surf_id);
                if (ps) pres_discard_tree(oc, ps, 0, 0);
                if ((!nw || !p->has_held) && p->held_pres_n > 0) {
                    pres_discard_list(oc, p->held_pres_fb, &p->held_pres_n);
                }
                collect_detach_sub_tree(oc, ps, &det, 0);
            }
            if (p->gpu) gw_list_push_cancel(&det, p->gpu);
            p->geom_gen++;
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
        }
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        sync_win_stream_culled_locked(win, 0);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        ANativeWindow *old_nw = win->nw;
        win->nw = NULL;
        int was_stream = win->stream_active;
        if (win->stream_active) {
            int was_culled = win->stream_culled;
            win->stream_active = 0;
            win->stream_culled = 0;
            win->stream_fit_active = 0;
            win->stream_ptr_locked = 0;
            win->stream_slot = 0;
            win->stream_tile_x = win->stream_tile_y = win->stream_tile_w = win->stream_tile_h = 0;
            win->stream_saved_valid = 0;
            win->refresh_hz = 0.0f;
            if (!was_culled && wlgpu_stream_sink_request_resubmit()) wake_server();
        } else {
            win->stream_culled = 0;
            win->stream_fit_active = 0;
        }
        if (was_stream && oc->in_use) {
            invalidate_client_ptr_view_locked(oc, win->win_id);
            ptr_locks_deactivate_win(oc, wi, !oc->dead, 0);
            sync_client_ptr_locks(oc);
        }
        win->ext_vsync_armed = 0;
        win->ext_vsync_next_us = 0;
        win->geom_gen++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        uint32_t my_seq = ++win->attach_seq;
        win->attach_pending++;
        if (nw && (flags & WIN_FLAG_EXTERNAL_VSYNC)) win->external_vsync = 1;
        if (oc->in_use && !oc->dead) flush_or_wake(oc);
        pthread_mutex_unlock(&g_lock);

        gw_list_detach_and_free(&det);
        ANativeWindow_release(old_nw);

        pthread_mutex_lock(&g_lock);
        win = find_win(winId);
        if (win && win->attach_pending > 0) win->attach_pending--;
        if (!win || win->attach_seq != my_seq) {
            pthread_mutex_unlock(&g_lock);
            if (nw) ANativeWindow_release(nw);
            drain_cbs(env);
            return win ? JNI_TRUE : JNI_FALSE;
        }
    } else if (nw_changed) {
        win->attach_seq++;
    }

    int32_t new_s120 = scale >= 120 ? scale : 120;
    int new_unmax = (flags & WIN_FLAG_UNMAXIMIZED) ? 1 : 0;
    int new_ext = (nw && (flags & WIN_FLAG_EXTERNAL_VSYNC)) ? 1 : 0;
    int scale_changed = (win->scale120 != new_s120);
    int unmax_changed = (win->unmaximized != new_unmax);
    int ext_changed = (win->external_vsync != new_ext);
    int geom_changed = 0;
    win->nw = nw;
    if (dispW > 0 && dispH > 0) {
        int32_t new_pw = (virtW > 0 && virtH > 0) ? virtW : dispW;
        int32_t new_ph = (virtW > 0 && virtH > 0) ? virtH : dispH;
        if (win->disp_w != dispW || win->disp_h != dispH ||
            win->phys_w != new_pw || win->phys_h != new_ph) {
            geom_changed = 1;
        }
        win->disp_w = dispW;
        win->disp_h = dispH;
        win->phys_w = new_pw;
        win->phys_h = new_ph;
    }
    win->scale120 = new_s120;
    win->unmaximized = new_unmax;
    win->external_vsync = new_ext;
    win->stream_culled = 0;
    win->stream_fit_active = 0;
    int had_stale_stream_lock = (win->stream_ptr_locked || win->ptr_lock_reported != win->ptr_locked);
    win->stream_ptr_locked = 0;
    sync_win_stream_culled_locked(win, 0);
    if (nw_changed || ext_changed) {
        win->ext_vsync_armed = 0;
        win->ext_vsync_last_us = 0;
        win->ext_vsync_next_us = 0;
        win->ext_tx_seen_seq = win->gpu ? wlgpu_win_tx_done_seq(win->gpu, NULL) : 0U;
    }
    if (win->gpu) {
        wlgpu_win_set_tx_wake(win->gpu, win->external_vsync, win->ext_vsync_armed);
    }
    win->geom_gen++;

    struct wl_client *c = &g_clients[win->client_idx];
    if (nw_changed || scale_changed || geom_changed) {
        invalidate_client_ptr_view_locked(c, win->win_id);
    }
    if (had_stale_stream_lock && c->in_use) {
        ptr_locks_deactivate_win(c, (int)(win - g_wins), !c->dead, 0);
        sync_client_ptr_locks(c);
    }
    if (c->in_use && !c->dead) {
        sync_client_output_scale(c);
        int need_scale = (scale_changed || !win->configured);
        if (!win->configured) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == OBJ_OUTPUT) {
                    wl_send_raw(c, win->surf_id, 0, &i, 4, -1); /* wl_surface.enter */
                }
            }
        }
        struct wl_surf *root = surf_get(c, win->surf_id);
        if (need_scale && root) {
            send_frac_scale(c, root);
            send_tree_frac_scale(c, root, 0);
        }
        if (!win->configured || !win->unmaximized || scale_changed || unmax_changed) {
            send_win_configure(win);
        }
        if (win->focused) focus_win_keyboard(win);
        if (nw && root) {
            /* Defer flush_attached_subs / restack_and_sync_tree to server_loop (off UI thread). */
            win->needs_attach_flush = 1;
            win->needs_resync = 1;
            if (surf_tree_has_frame_cb(c, root, 0)) win_request_vsync_locked(win);
        }
        if (nw) {
            int wi = (int)(win - g_wins);
            for (int i = 0; i < MAX_POPUPS; i++) {
                struct wl_popup *p = &g_popups[i];
                if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                p->needs_attach_flush = 1;
                p->needs_resync = 1;
                struct wl_surf *ps = surf_get(c, p->surf_id);
                if (ps && surf_tree_has_frame_cb(c, ps, 0)) win_request_vsync_locked(win);
            }
        }
        cursor_sync_client_surfaces_locked(c, win, need_scale, nw != NULL);
        if (scale_changed || geom_changed) {
            sync_win_popups_scale(c, win, scale_changed);
        }
        cursor_on_win_geom_change(win, nw_changed, scale_changed, geom_changed);
        flush_or_wake(c);
        if (nw) wake_server();
    } else if (nw) {
        win->needs_attach_flush = 1;
        win->needs_resync = 1;
        int wi = (int)(win - g_wins);
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            p->needs_attach_flush = 1;
            p->needs_resync = 1;
        }
        cursor_on_win_geom_change(win, nw_changed, scale_changed, geom_changed);
        wake_server();
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

static jboolean detach_surface_impl(JNIEnv *env, jint winId, ANativeWindow *expected_nw, int require_match) {
    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nw = NULL;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (require_match && (!win || win->nw != expected_nw)) {
        pthread_mutex_unlock(&g_lock);
        if (expected_nw) ANativeWindow_release(expected_nw);
        return JNI_FALSE;
    }
    int detached = (win != NULL);
    if (win) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        /* Keep ungrabbed popups (e.g. xwayland-satellite dialogs): popup_done triggers XUnmapWindow,
         * which can leave a Qt modal dialog invisibly stuck in QDialog::exec() across backgrounding. */
        dismiss_win_grabbed_popups_collect(wi, -1, &det);
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (c->in_use) {
                struct wl_surf *ps = surf_get(c, p->surf_id);
                if (ps) pres_discard_tree(c, ps, 0, 0);
                if (p->held_pres_n > 0) pres_discard_list(c, p->held_pres_fb, &p->held_pres_n);
                collect_detach_sub_tree(c, ps, &det, 0);
            }
            if (p->gpu) gw_list_push_cancel(&det, p->gpu);
            p->geom_gen++;
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
        }
        win->has_saved_ptr = 0;
        win->saved_ptr_surf = 0;
        if (c->in_use) {
            cancel_win_touches(c, win);
            ptr_gesture_cancel_for_root(c, win->surf_id, now_ms());
            ptr_constraints_deactivate_root(c, win->surf_id, !c->dead);
            tablet_leave_root(c, win->surf_id, !c->dead);
            if (c->focused_ptr_surf &&
                (surf_in_root(c, c->focused_ptr_surf, win->surf_id) ||
                 find_win_idx_for_surf(c, c->focused_ptr_surf) == wi)) {
                if (!c->dead) send_pointer_leave(c, c->focused_ptr_surf);
                else release_client_ptr_buttons(c, now_ms());
                c->focused_ptr_surf = 0;
            }
            invalidate_client_ptr_view_locked(c, win->win_id);
        }
        win_mailbox_discard(c, win, c->in_use && !c->dead);
        if (c->in_use) {
            struct wl_surf *root = surf_get(c, win->surf_id);
            if (root) pres_discard_tree(c, root, 0, 0);
            collect_detach_sub_tree(c, root, &det, 0);
        }
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        sync_win_stream_culled_locked(win, 0);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        old_nw = win->nw;
        win->nw = NULL;
        if (win->stream_active) {
            int was_culled = win->stream_culled;
            win->stream_active = 0;
            win->stream_is_desktop = 0;
            win->wm_states = 0;
            win->desk_x = win->desk_y = win->desk_w = win->desk_h = 0;
            win->stream_culled = 0;
            win->stream_slot = 0;
            win->stream_tile_x = win->stream_tile_y = win->stream_tile_w = win->stream_tile_h = 0;
            win->stream_saved_valid = 0;
            win->refresh_hz = 0.0f;
            if (!was_culled && wlgpu_stream_sink_request_resubmit()) wake_server();
        } else {
            win->stream_culled = 0;
        }
        win->stream_fit_active = 0;
        win->stream_ptr_locked = 0;
        if (c->in_use) sync_client_ptr_locks(c);
        win->external_vsync = 0;
        win->ext_vsync_armed = 0;
        win->ext_vsync_last_us = 0;
        win->ext_vsync_next_us = 0;
        win->ext_tx_seen_seq = 0;
        win->geom_gen++;
        win->attach_seq++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);

    /* Detach every layer OUTSIDE g_lock under its own op_lock BEFORE releasing ANativeWindow. */
    gw_list_detach_and_free(&det);
    if (old_nw) ANativeWindow_release(old_nw);
    if (expected_nw) ANativeWindow_release(expected_nw);
    drain_cbs(env);
    return detached ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    (void)detach_surface_impl(env, winId, NULL, 0);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
    JNIEnv *env, jclass cls, jint winId, jobject expectedSurface) {
    (void)cls;
    ANativeWindow *expected_nw = wl_from_surface(env, expectedSurface);
    if (!expected_nw) return JNI_FALSE;
    return detach_surface_impl(env, winId, expected_nw, 1);
}

/* Caller holds g_lock. Detaches a streamed window's layers into det & restores pre-stream state. */
static void detach_stream_win_locked(struct wl_win *win, struct gw_list *det,
                                     ANativeWindow **old_nws, int *n_old_nws, int max_nws,
                                     int notify_restore) {
    if (!win || !win->in_use || !win->stream_active) return;
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    win_mailbox_discard(c, win, c->in_use && !c->dead);
    if (c->in_use) {
        struct wl_surf *root = surf_get(c, win->surf_id);
        if (root) pres_discard_tree(c, root, 0, 0);
        collect_detach_sub_tree(c, root, det, 0);
    }
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
        if (c->in_use) {
            struct wl_surf *ps = surf_get(c, p->surf_id);
            if (ps) pres_discard_tree(c, ps, 0, 0);
            if (p->held_pres_n > 0) pres_discard_list(c, p->held_pres_fb, &p->held_pres_n);
            collect_detach_sub_tree(c, ps, det, 0);
        }
        if (p->gpu) gw_list_push_cancel(det, p->gpu);
        p->geom_gen++;
        p->needs_attach_flush = 0;
        p->needs_resync = 0;
    }
    sync_win_stream_culled_locked(win, 0);
    if (win->gpu) {
        wlgpu_win_set_tx_wake(win->gpu, 0, 0);
        gw_list_push_cancel(det, win->gpu);
    }
    if (win->nw && *n_old_nws < max_nws) {
        old_nws[(*n_old_nws)++] = win->nw;
    }
    win->nw = NULL;
    win->stream_active = 0;
    win->stream_is_desktop = 0;
    win->wm_states = 0;
    win->desk_x = win->desk_y = win->desk_w = win->desk_h = 0;
    win->stream_culled = 0;
    win->stream_fit_active = 0;
    win->stream_slot = 0;
    win->stream_tile_x = win->stream_tile_y = win->stream_tile_w = win->stream_tile_h = 0;
    invalidate_client_ptr_view_locked(c, win->win_id);
    if (notify_restore) {
        win->stream_ptr_locked = 0;
        if (c->in_use) {
            ptr_locks_deactivate_win(c, wi, !c->dead, 0);
            sync_client_ptr_locks(c);
        }
    }
    if (win->stream_saved_valid && win->stream_saved_phys_w > 0 && win->stream_saved_phys_h > 0) {
        win->disp_w = win->stream_saved_disp_w;
        win->disp_h = win->stream_saved_disp_h;
        win->phys_w = win->stream_saved_phys_w;
        win->phys_h = win->stream_saved_phys_h;
        win->scale120 = win->stream_saved_scale120 > 0 ? win->stream_saved_scale120 : g_disp_scale120;
        win->unmaximized = win->stream_saved_unmaximized;
        win->refresh_hz = win->stream_saved_refresh_hz;
    } else {
        /* Window was born inside Stream/Desktop (saved size was 0x0):
         * restore rootless display defaults so it never remains stuck at 0x0 on exit. */
        win->disp_w = g_disp_w > 0 ? g_disp_w : 1920;
        win->disp_h = g_disp_h > 0 ? g_disp_h : 1080;
        win->phys_w = win->disp_w;
        win->phys_h = win->disp_h;
        win->scale120 = g_disp_scale120 > 0 ? g_disp_scale120 : 120;
        win->unmaximized = 0;
        win->refresh_hz = 0.0f;
    }
    win->stream_saved_valid = 0;
    win->external_vsync = 0;
    win->ext_vsync_armed = 0;
    win->ext_vsync_last_us = 0;
    win->ext_vsync_next_us = 0;
    win->ext_tx_seen_seq = 0;
    win->geom_gen++;
    win->attach_seq++;
    win->needs_attach_flush = 0;
    win->needs_resync = 0;

    if (notify_restore && c->in_use && !c->dead) {
        sync_client_output_scale(c);
        struct wl_surf *root = surf_get(c, win->surf_id);
        if (root) {
            send_frac_scale(c, root);
            send_tree_frac_scale(c, root, 0);
        }
        if (win->configured && win->phys_w > 0 && win->phys_h > 0) {
            send_win_configure(win);
        }
        sync_win_popups_scale(c, win, 1);
        flush_or_wake(c);
    } else if (c->in_use && !c->dead) {
        flush_or_wake(c);
    }
}

/* Caller holds g_stream_ctl_lock (and NOT g_lock).
 * Returns 1 if sink closed synchronously, 0 if bounded wait timed out and handed off to wl-sink-reaper. */
static int stream_sink_close_ctl_locked(JNIEnv *env, int notify_restore, int max_wait_ms) {
    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nws[MAX_WINS];
    int n_old_nws = 0;

    g_sink_active_token = 0;
    g_sink_active_mode = -1;
    ANativeWindow *old_cur_nw = g_desk_cursor_parent_nw;
    g_desk_cursor_parent_nw = NULL;
    jobject old_cur_gref = g_desk_cursor_parent_gref;
    g_desk_cursor_parent_gref = NULL;

    pthread_mutex_lock(&g_lock);
    cb_desktop_vsync_ack_locked();
    for (int i = 0; i < MAX_WINS; i++) {
        if (!g_wins[i].in_use) continue;
        if (g_wins[i].stream_active) {
            detach_stream_win_locked(&g_wins[i], &det, old_nws, &n_old_nws, MAX_WINS, notify_restore);
        } else if (notify_restore &&
                   (g_wins[i].stream_ptr_locked || g_wins[i].ptr_lock_reported != g_wins[i].ptr_locked)) {
            struct wl_client *oc = &g_clients[g_wins[i].client_idx];
            g_wins[i].stream_ptr_locked = 0;
            if (oc->in_use) {
                ptr_locks_deactivate_win(oc, i, !oc->dead, 0);
                sync_client_ptr_locks(oc);
                if (!oc->dead) flush_or_wake(oc);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);

    gw_list_detach_and_free(&det);
    for (int i = 0; i < n_old_nws; i++) {
        ANativeWindow_release(old_nws[i]);
    }
    cursor_desktop_detach();
    if (old_cur_nw) ANativeWindow_release(old_cur_nw);
    if (old_cur_gref) {
        if (env && (*env)->DeleteGlobalRef) (*env)->DeleteGlobalRef(env, old_cur_gref);
        else wl_retire_jobject(old_cur_gref);
    }

    void *sync_href = NULL;
    int joined = wlgpu_stream_sink_close_bounded(max_wait_ms, &sync_href);
    if (joined && sync_href) {
        if (env && (*env)->DeleteGlobalRef) (*env)->DeleteGlobalRef(env, (jobject)sync_href);
        else wl_retire_jobject((jobject)sync_href);
    }
    if (env) drain_cbs(env);
    return joined;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpen(
    JNIEnv *env, jclass cls, jobject encSurface, jint width, jint height, jint fps) {
    (void)cls;
    if (!encSurface || width <= 0 || height <= 0) return JNI_FALSE;
    int32_t target_fps = (fps >= 15 && fps <= 120) ? (int32_t)fps : 60;
    ANativeWindow *enc_nw = wl_from_surface(env, encSurface);
    if (!enc_nw) return JNI_FALSE;

    pthread_mutex_lock(&g_stream_ctl_lock);
    (void)stream_sink_close_ctl_locked(env, 0, -1);
    jobject enc_gref = (env && (*env)->NewGlobalRef) ? (*env)->NewGlobalRef(env, encSurface) : NULL;
    int ok = wlgpu_stream_sink_open_ex(enc_nw, (int32_t)width, (int32_t)height, target_fps,
                                       WLGPU_SINK_MODE_ATLAS, (void *)enc_gref, wl_retire_jobject_cb,
                                       NULL, NULL);
    ANativeWindow_release(enc_nw);
    if (ok) {
        g_sink_active_token = ++g_sink_owner_seq;
        g_sink_active_mode = WLGPU_SINK_MODE_ATLAS;
    } else if (enc_gref) {
        if (env && (*env)->DeleteGlobalRef) (*env)->DeleteGlobalRef(env, enc_gref);
        else wl_retire_jobject(enc_gref);
    }
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_stream_ctl_lock);
    (void)stream_sink_close_ctl_locked(env, 1, -1);
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

static jboolean stream_set_layout_impl(
    JNIEnv *env, int require_token, int64_t owner_token, jint layoutEpoch,
    jintArray jWinIds, jintArray jTileRects, jintArray jLogicalSizes, jintArray jScales120) {
    jsize n = jWinIds ? (*env)->GetArrayLength(env, jWinIds) : 0;
    if (n < 0 || n > MAX_WINS) return JNI_FALSE;

    jint win_ids[MAX_WINS];
    jint tile_rects[MAX_WINS * 4];
    jint log_sizes[MAX_WINS * 2];
    jint scales120[MAX_WINS];
    if (n > 0) {
        if (!jTileRects || !jLogicalSizes || !jScales120) return JNI_FALSE;
        if ((*env)->GetArrayLength(env, jTileRects) < 4 * n ||
            (*env)->GetArrayLength(env, jLogicalSizes) < 2 * n ||
            (*env)->GetArrayLength(env, jScales120) < n) {
            return JNI_FALSE;
        }
        (*env)->GetIntArrayRegion(env, jWinIds, 0, n, win_ids);
        (*env)->GetIntArrayRegion(env, jTileRects, 0, 4 * n, tile_rects);
        (*env)->GetIntArrayRegion(env, jLogicalSizes, 0, 2 * n, log_sizes);
        (*env)->GetIntArrayRegion(env, jScales120, 0, n, scales120);
        int visible_cnt = 0;
        for (jsize k = 0; k < n; k++) {
            int32_t tw = (int32_t)tile_rects[4 * k + 2];
            int32_t th = (int32_t)tile_rects[4 * k + 3];
            if (log_sizes[2 * k + 0] <= 0 || log_sizes[2 * k + 1] <= 0) {
                return JNI_FALSE;
            }
            if (tw < 0 || th < 0 || ((tw == 0) != (th == 0))) {
                return JNI_FALSE;
            }
            if (tw > 0 && th > 0) {
                visible_cnt++;
                if (visible_cnt > WLGPU_STREAM_MAX_WINS) {
                    return JNI_FALSE;
                }
            }
        }
    }

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (require_token && (owner_token <= 0 || g_sink_active_token != owner_token ||
                          g_sink_active_mode != WLGPU_SINK_MODE_ATLAS)) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    ANativeWindow *enc_nw = NULL;
    int32_t sink_w = 0, sink_h = 0, sink_fps = 60;
    if (!wlgpu_stream_sink_info(&enc_nw, &sink_w, &sink_h, &sink_fps) || !enc_nw) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }

    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nws[MAX_WINS];
    int n_old_nws = 0;

    /* Phase A: detach windows leaving stream + local ASurfaceControls of windows entering stream. */
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use) continue;
        int keep = 0;
        for (jsize k = 0; k < n; k++) {
            if (win_ids[k] == w->win_id) { keep = 1; break; }
        }
        if (w->stream_active) {
            if (!keep) {
                detach_stream_win_locked(w, &det, old_nws, &n_old_nws, MAX_WINS, 1);
            }
        } else if (!keep && (w->stream_ptr_locked || w->ptr_lock_reported != w->ptr_locked)) {
            struct wl_client *oc = &g_clients[w->client_idx];
            w->stream_ptr_locked = 0;
            if (oc->in_use) {
                ptr_locks_deactivate_win(oc, i, !oc->dead, 0);
                sync_client_ptr_locks(oc);
                if (!oc->dead) flush_or_wake(oc);
            }
        }
    }
    for (jsize k = 0; k < n; k++) {
        struct wl_win *win = find_win((int)win_ids[k]);
        if (!win || !win->in_use || win->stream_active || !win->nw ||
            win->external_vsync || win->attach_pending > 0) continue;
        int wi = (int)(win - g_wins);
        struct wl_client *oc = &g_clients[win->client_idx];
        win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) {
            struct wl_surf *root = surf_get(oc, win->surf_id);
            if (root) pres_discard_tree(oc, root, 0, 0);
            collect_detach_sub_tree(oc, root, &det, 0);
        }
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) {
                struct wl_surf *ps = surf_get(oc, p->surf_id);
                if (ps) pres_discard_tree(oc, ps, 0, 0);
                if (p->held_pres_n > 0) pres_discard_list(oc, p->held_pres_fb, &p->held_pres_n);
                collect_detach_sub_tree(oc, ps, &det, 0);
            }
            if (p->gpu) gw_list_push_cancel(&det, p->gpu);
            p->geom_gen++;
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
        }
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        if (n_old_nws < MAX_WINS) old_nws[n_old_nws++] = win->nw;
        win->nw = NULL;
        win->ext_vsync_armed = 0;
        win->ext_vsync_next_us = 0;
        win->geom_gen++;
        win->attach_seq++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        if (oc->in_use && !oc->dead) flush_or_wake(oc);
    }
    pthread_mutex_unlock(&g_lock);

    if (det.n > 0 || n_old_nws > 0) {
        gw_list_detach_and_free(&det);
        for (int i = 0; i < n_old_nws; i++) {
            ANativeWindow_release(old_nws[i]);
        }
    }

    /* Phase B: attach entering windows & update tile/size/scale for staying windows. */
    pthread_mutex_lock(&g_lock);
    for (jsize k = 0; k < n; k++) {
        int dup = 0;
        for (jsize j = 0; j < k; j++) {
            if (win_ids[j] == win_ids[k]) { dup = 1; break; }
        }
        if (dup) continue;

        struct wl_win *win = find_win((int)win_ids[k]);
        if (!win || !win->in_use) continue;
        if (!win->stream_active && (win->nw != NULL || win->external_vsync || win->attach_pending > 0)) {
            continue; /* concurrent attach or active external display won */
        }

        int32_t tx = (int32_t)tile_rects[4 * k + 0];
        int32_t ty = (int32_t)tile_rects[4 * k + 1];
        int32_t tw = (int32_t)tile_rects[4 * k + 2];
        int32_t th = (int32_t)tile_rects[4 * k + 3];
        int32_t lw = (int32_t)log_sizes[2 * k + 0];
        int32_t lh = (int32_t)log_sizes[2 * k + 1];
        int32_t s120 = scales120[k] > 0 ? (int32_t)scales120[k] : 120;
        int now_culled = (tw == 0 && th == 0);
        int was_culled = (win->stream_active && win->stream_culled);

        int32_t pw = log_to_phys(lw, s120);
        int32_t ph = log_to_phys(lh, s120);
        if (pw < 1) pw = 1;
        if (ph < 1) ph = 1;
        if (!now_culled) {
            if (pw > tw) pw = tw;
            if (ph > th) ph = th;
        }

        int entering = !win->stream_active;
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (entering) {
            win->stream_saved_disp_w = win->disp_w;
            win->stream_saved_disp_h = win->disp_h;
            win->stream_saved_phys_w = win->phys_w;
            win->stream_saved_phys_h = win->phys_h;
            win->stream_saved_scale120 = win->scale120;
            win->stream_saved_unmaximized = win->unmaximized;
            win->stream_saved_refresh_hz = win->refresh_hz;
            win->stream_saved_valid = 1;

            ANativeWindow_acquire(enc_nw);
            win->nw = enc_nw;
            (void)wlgpu_win_ensure(&win->gpu);
            win->stream_active = 1;
            win->stream_fit_active = 0;
            win->external_vsync = 1;
            win->stream_culled = now_culled;
            sync_win_stream_culled_locked(win, now_culled);
            win->ext_vsync_armed = 0;
            win->ext_vsync_last_us = 0;
            win->ext_vsync_next_us = 0;
            win->ext_tx_seen_seq = win->gpu ? wlgpu_win_tx_done_seq(win->gpu, NULL) : 0U;
            if (win->gpu) wlgpu_win_set_tx_wake(win->gpu, 1, 0);
            win->attach_seq++;
            win->needs_attach_flush = 1;
            win->needs_resync = 0;
            for (int pi = 0; pi < MAX_POPUPS; pi++) {
                struct wl_popup *p = &g_popups[pi];
                if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                p->needs_attach_flush = 1;
                p->needs_resync = 0;
            }
            if (!win->stream_ptr_locked && c->in_use) {
                ptr_locks_deactivate_win(c, wi, !c->dead, 0);
                if (win->ptr_lock_reported && ptr_wanted_lock_for_win(c, wi) != NULL) {
                    win->ptr_lock_reported = 0;
                }
            }
            if (c->in_use) {
                sync_client_ptr_locks(c);
            }
        }

        if (now_culled) {
            win->stream_slot = (int)k;
            win->stream_tile_x = 0;
            win->stream_tile_y = 0;
            win->stream_tile_w = 0;
            win->stream_tile_h = 0;
            win->stream_culled = 1;
            win->stream_fit_active = 0;
            win->stream_ptr_locked = 0;
            win->refresh_hz = (float)sink_fps;
            sync_win_stream_culled_locked(win, 1);
            win_mailbox_discard(c, win, c->in_use && !c->dead);
            if (c->in_use) {
                struct wl_surf *root = surf_get(c, win->surf_id);
                if (root) pres_discard_tree(c, root, 0, 0);
                for (int pi = 0; pi < MAX_POPUPS; pi++) {
                    struct wl_popup *p = &g_popups[pi];
                    if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                    struct wl_surf *ps = surf_get(c, p->surf_id);
                    if (ps) pres_discard_tree(c, ps, 0, 0);
                    if (p->held_pres_n > 0) pres_discard_list(c, p->held_pres_fb, &p->held_pres_n);
                }
            }
            if (win->gpu) wlgpu_win_set_tx_wake(win->gpu, 1, 0);
            win->ext_vsync_armed = 0;
            win->ext_vsync_next_us = 0;
            invalidate_client_ptr_view_locked(c, win->win_id);
            if (c->in_use) {
                ptr_locks_deactivate_win(c, wi, !c->dead, 0);
                sync_client_ptr_locks(c);
            }

            if (!win->configured) {
                win->disp_w = pw;
                win->disp_h = ph;
                win->phys_w = pw;
                win->phys_h = ph;
                win->scale120 = s120;
                win->unmaximized = 0;
                win->geom_gen++;
                if (c->in_use && !c->dead) {
                    sync_client_output_scale(c);
                    for (uint32_t oi = 1; oi < c->objs_hi; oi++) {
                        if (c->objs[oi].type == OBJ_OUTPUT) {
                            wl_send_raw(c, win->surf_id, 0, &oi, 4, -1); /* wl_surface.enter */
                        }
                    }
                    struct wl_surf *root = surf_get(c, win->surf_id);
                    if (root) {
                        send_frac_scale(c, root);
                        send_tree_frac_scale(c, root, 0);
                    }
                    send_win_configure(win);
                }
            }
            if (c->in_use && !c->dead) flush_or_wake(c);
            continue;
        }

        win->stream_culled = 0;
        sync_win_stream_culled_locked(win, 0);
        if (was_culled) {
            win->ext_tx_seen_seq = win->gpu ? wlgpu_win_tx_done_seq(win->gpu, NULL) : 0U;
        }

        int scale_changed = (win->scale120 != s120);
        int geom_changed = (win->disp_w != pw || win->disp_h != ph ||
                            win->phys_w != pw || win->phys_h != ph);
        int unmax_changed = (win->unmaximized != 0);

        win->stream_slot = (int)k;
        win->stream_tile_x = tx;
        win->stream_tile_y = ty;
        win->stream_tile_w = tw;
        win->stream_tile_h = th;
        win->refresh_hz = (float)sink_fps;

        if (entering || was_culled || scale_changed || geom_changed || unmax_changed || !win->configured) {
            invalidate_client_ptr_view_locked(c, win->win_id);
        }
        if (entering || scale_changed || geom_changed || unmax_changed || !win->configured) {
            win->disp_w = pw;
            win->disp_h = ph;
            win->phys_w = pw;
            win->phys_h = ph;
            win->scale120 = s120;
            win->unmaximized = 0;
            win->geom_gen++;
        }

        if (c->in_use && !c->dead) {
            int need_scale = (entering || scale_changed || !win->configured);
            if (scale_changed || entering) sync_client_output_scale(c);
            if (!win->configured) {
                for (uint32_t oi = 1; oi < c->objs_hi; oi++) {
                    if (c->objs[oi].type == OBJ_OUTPUT) {
                        wl_send_raw(c, win->surf_id, 0, &oi, 4, -1); /* wl_surface.enter */
                    }
                }
            }
            struct wl_surf *root = surf_get(c, win->surf_id);
            if (need_scale && root) {
                send_frac_scale(c, root);
                send_tree_frac_scale(c, root, 0);
            }
            if (!win->configured || geom_changed || scale_changed || unmax_changed) {
                send_win_configure(win);
            }
            if (entering || was_culled || geom_changed || scale_changed) {
                if (root && surf_tree_has_frame_cb(c, root, 0)) win_request_vsync_locked(win);
                int wi = (int)(win - g_wins);
                for (int pi = 0; pi < MAX_POPUPS; pi++) {
                    struct wl_popup *p = &g_popups[pi];
                    if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                    struct wl_surf *ps = surf_get(c, p->surf_id);
                    if (ps && surf_tree_has_frame_cb(c, ps, 0)) win_request_vsync_locked(win);
                }
            }
            if (scale_changed || geom_changed) {
                sync_win_popups_scale(c, win, need_scale);
            }
            flush_or_wake(c);
        }
        if (was_culled) {
            (void)wlgpu_stream_sink_request_resubmit();
        }
    }

    wlgpu_stream_sink_set_layout_epoch((uint32_t)layoutEpoch);
    wake_server();
    pthread_mutex_unlock(&g_lock);

    pthread_mutex_unlock(&g_stream_ctl_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
    JNIEnv *env, jclass cls, jint layoutEpoch,
    jintArray jWinIds, jintArray jTileRects, jintArray jLogicalSizes, jintArray jScales120) {
    (void)cls;
    return stream_set_layout_impl(env, 0, 0, layoutEpoch, jWinIds, jTileRects, jLogicalSizes, jScales120);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLast(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (wlgpu_stream_sink_request_resubmit()) {
        wake_server();
    }
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)wlgpu_stream_sink_submitted_count();
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMeta(
    JNIEnv *env, jclass cls, jlong ptsUs, jlongArray jOutMeta) {
    (void)cls;
    if (!jOutMeta || (*env)->GetArrayLength(env, jOutMeta) < 2) return JNI_FALSE;
    uint32_t epoch = 0;
    int64_t submit_mono_us = 0;
    if (!wlgpu_stream_sink_lookup_meta((int64_t)ptsUs, &epoch, &submit_mono_us)) {
        return JNI_FALSE;
    }
    jlong out[2] = { (jlong)epoch, (jlong)submit_mono_us };
    (*env)->SetLongArrayRegion(env, jOutMeta, 0, 2, out);
    return JNI_TRUE;
}

/* --- Tokenized sink arbitration & Desktop SPI v1 JNI exports (14 frozen entries) --- */

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
    JNIEnv *env, jclass cls, jobject encSurface, jobject cursorParentSurface,
    jint width, jint height, jint fps, jint mode, jlong replaceToken) {
    (void)cls;
    if (!encSurface || width <= 0 || height <= 0 || replaceToken < 0) return (jlong)0;
    if (mode != WLGPU_SINK_MODE_ATLAS && mode != WLGPU_SINK_MODE_DESKTOP) return (jlong)0;
    int32_t target_fps = (fps >= 15 && fps <= 240) ? (int32_t)fps : 60;

    ANativeWindow *enc_nw = wl_from_surface(env, encSurface);
    if (!enc_nw) return (jlong)0;
    ANativeWindow *cur_nw = cursorParentSurface ? wl_from_surface(env, cursorParentSurface) : NULL;

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (replaceToken == 0) {
        if (g_sink_active_token != 0) {
            pthread_mutex_unlock(&g_stream_ctl_lock);
            ANativeWindow_release(enc_nw);
            if (cur_nw) ANativeWindow_release(cur_nw);
            return (jlong)0;
        }
    } else {
        if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)replaceToken) {
            pthread_mutex_unlock(&g_stream_ctl_lock);
            ANativeWindow_release(enc_nw);
            if (cur_nw) ANativeWindow_release(cur_nw);
            return (jlong)0;
        }
        (void)stream_sink_close_ctl_locked(env, 0, 150);
    }

    jobject enc_gref = (env && (*env)->NewGlobalRef) ? (*env)->NewGlobalRef(env, encSurface) : NULL;
    jobject cur_gref = (cur_nw && cursorParentSurface && env && (*env)->NewGlobalRef)
                       ? (*env)->NewGlobalRef(env, cursorParentSurface) : NULL;

    wlgpu_desktop_expand_fn exp_fn = (mode == WLGPU_SINK_MODE_DESKTOP) ? wl_desktop_expand_scene_cb : NULL;
    int ok = wlgpu_stream_sink_open_ex(enc_nw, (int32_t)width, (int32_t)height, target_fps,
                                       (int)mode, (void *)enc_gref, wl_retire_jobject_cb,
                                       exp_fn, NULL);
    ANativeWindow_release(enc_nw);
    if (!ok) {
        if (enc_gref) {
            if (env && (*env)->DeleteGlobalRef) (*env)->DeleteGlobalRef(env, enc_gref);
            else wl_retire_jobject(enc_gref);
        }
        if (cur_gref) {
            if (env && (*env)->DeleteGlobalRef) (*env)->DeleteGlobalRef(env, cur_gref);
            else wl_retire_jobject(cur_gref);
        }
        if (cur_nw) ANativeWindow_release(cur_nw);
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return (jlong)0;
    }

    int64_t tok = ++g_sink_owner_seq;
    g_sink_active_token = tok;
    g_sink_active_mode = (int)mode;
    g_desk_cursor_parent_nw = cur_nw;
    g_desk_cursor_parent_gref = cur_gref;
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return (jlong)tok;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
    JNIEnv *env, jclass cls, jlong ownerToken, jboolean notifyRestore, jint maxWaitMs) {
    (void)cls;
    if (ownerToken <= 0) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    int joined = stream_sink_close_ctl_locked(env, notifyRestore ? 1 : 0, (int)maxWaitMs);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return joined ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayoutToken(
    JNIEnv *env, jclass cls, jlong ownerToken, jint layoutEpoch,
    jintArray jWinIds, jintArray jTileRects, jintArray jLogicalSizes, jintArray jScales120) {
    (void)cls;
    return stream_set_layout_impl(env, 1, (int64_t)ownerToken, layoutEpoch,
                                  jWinIds, jTileRects, jLogicalSizes, jScales120);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamResubmitLastToken(
    JNIEnv *env, jclass cls, jlong ownerToken) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    int ok = wlgpu_stream_sink_request_resubmit();
    pthread_mutex_unlock(&g_stream_ctl_lock);
    if (ok) wake_server();
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCountToken(
    JNIEnv *env, jclass cls, jlong ownerToken) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return (jlong)0;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return (jlong)0;
    }
    uint64_t c = wlgpu_stream_sink_submitted_count();
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return (jlong)c;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamLookupMetaToken(
    JNIEnv *env, jclass cls, jlong ownerToken, jlong ptsUs, jlongArray jOutMeta) {
    (void)cls;
    if (ownerToken <= 0 || !jOutMeta || (*env)->GetArrayLength(env, jOutMeta) < 2) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    uint32_t epoch = 0;
    int64_t submit_mono_us = 0;
    int hit = wlgpu_stream_sink_lookup_meta((int64_t)ptsUs, &epoch, &submit_mono_us);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    if (!hit) return JNI_FALSE;
    jlong out[2] = { (jlong)epoch, (jlong)submit_mono_us };
    (*env)->SetLongArrayRegion(env, jOutMeta, 0, 2, out);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
    JNIEnv *env, jclass cls, jlong ownerToken, jint width, jint height) {
    (void)env; (void)cls;
    if (ownerToken <= 0 || width <= 0 || height <= 0) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    int ok = wlgpu_desktop_resize_sink((int32_t)width, (int32_t)height);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(
    JNIEnv *env, jclass cls, jlong ownerToken, jboolean paused) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token != 0 && g_sink_active_token == (int64_t)ownerToken &&
        g_sink_active_mode == WLGPU_SINK_MODE_DESKTOP) {
        wlgpu_desktop_set_paused(paused ? 1 : 0);
    }
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

int wl_desktop_set_windows_c(int64_t owner_token,
                             const int32_t *win_ids, const int32_t *log_sizes,
                             const int32_t *scales120, const uint32_t *wm_flags,
                             const int32_t *culled_arr, int count, float refresh_hz) {
    if (owner_token <= 0 || count < 0 || count > WLGPU_DESKTOP_MAX_WINS) return 0;
    if (count > 0 && (!win_ids || !log_sizes || !scales120 || !wm_flags || !culled_arr)) return 0;

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    ANativeWindow *enc_nw = NULL;
    int32_t sink_w = 0, sink_h = 0, sink_fps = 60;
    if (!wlgpu_stream_sink_info(&enc_nw, &sink_w, &sink_h, &sink_fps) || !enc_nw) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    float eff_hz = (refresh_hz >= 24.0f && refresh_hz <= 480.0f) ? refresh_hz : (float)sink_fps;

    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nws[MAX_WINS];
    int n_old_nws = 0;

    /* Phase A: detach windows leaving desktop + local ASurfaceControls of windows entering desktop. */
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use) continue;
        int keep = 0;
        for (int k = 0; k < count; k++) {
            if (win_ids[k] == w->win_id) { keep = 1; break; }
        }
        if (w->stream_active && w->stream_is_desktop && !keep) {
            detach_stream_win_locked(w, &det, old_nws, &n_old_nws, MAX_WINS, 1);
        }
    }
    for (int k = 0; k < count; k++) {
        struct wl_win *win = find_win((int)win_ids[k]);
        if (!win || !win->in_use || win->stream_active || !win->nw ||
            win->external_vsync || win->attach_pending > 0) continue;
        int wi = (int)(win - g_wins);
        struct wl_client *oc = &g_clients[win->client_idx];
        win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) {
            struct wl_surf *root = surf_get(oc, win->surf_id);
            if (root) pres_discard_tree(oc, root, 0, 0);
            collect_detach_sub_tree(oc, root, &det, 0);
        }
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) {
                struct wl_surf *ps = surf_get(oc, p->surf_id);
                if (ps) pres_discard_tree(oc, ps, 0, 0);
                if (p->held_pres_n > 0) pres_discard_list(oc, p->held_pres_fb, &p->held_pres_n);
                collect_detach_sub_tree(oc, ps, &det, 0);
            }
            if (p->gpu) gw_list_push_cancel(&det, p->gpu);
            p->geom_gen++;
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
        }
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        if (n_old_nws < MAX_WINS) old_nws[n_old_nws++] = win->nw;
        win->nw = NULL;
        win->ext_vsync_armed = 0;
        win->ext_vsync_next_us = 0;
        win->geom_gen++;
        win->attach_seq++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        if (oc->in_use && !oc->dead) flush_or_wake(oc);
    }
    pthread_mutex_unlock(&g_lock);

    if (det.n > 0 || n_old_nws > 0) {
        gw_list_detach_and_free(&det);
        for (int i = 0; i < n_old_nws; i++) ANativeWindow_release(old_nws[i]);
    }

    /* Phase B: attach entering windows & apply Desktop geometry/state/deco configure. */
    pthread_mutex_lock(&g_lock);
    for (int k = 0; k < count; k++) {
        int dup = 0;
        for (int j = 0; j < k; j++) {
            if (win_ids[j] == win_ids[k]) { dup = 1; break; }
        }
        if (dup) continue;

        struct wl_win *win = find_win((int)win_ids[k]);
        if (!win || !win->in_use) continue;
        if (!win->stream_active && (win->nw != NULL || win->external_vsync || win->attach_pending > 0)) {
            continue;
        }

        int32_t s120 = scales120[k] > 0 ? scales120[k]
                                        : (g_disp_scale120 > 0 ? g_disp_scale120 : 120);
        int32_t lw = log_sizes[2 * k + 0];
        int32_t lh = log_sizes[2 * k + 1];
        if (lw <= 0) lw = phys_to_log(sink_w > 0 ? sink_w : g_disp_w, s120);
        if (lh <= 0) lh = phys_to_log(sink_h > 0 ? sink_h : g_disp_h, s120);
        int32_t pw = log_to_phys(lw, s120); if (pw < 1) pw = 1;
        int32_t ph = log_to_phys(lh, s120); if (ph < 1) ph = 1;

        uint32_t new_wm = wm_flags[k];
        int now_culled = (culled_arr[k] != 0 || (new_wm & WL_DESK_STATE_CULLED) != 0) ? 1 : 0;
        int was_culled = (win->stream_active && win->stream_culled);
        int entering = !win->stream_active;
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];

        if (entering) {
            win->stream_saved_disp_w = win->disp_w;
            win->stream_saved_disp_h = win->disp_h;
            win->stream_saved_phys_w = win->phys_w;
            win->stream_saved_phys_h = win->phys_h;
            win->stream_saved_scale120 = win->scale120;
            win->stream_saved_unmaximized = win->unmaximized;
            win->stream_saved_refresh_hz = win->refresh_hz;
            win->stream_saved_valid = 1;

            ANativeWindow_acquire(enc_nw);
            win->nw = enc_nw;
            (void)wlgpu_win_ensure(&win->gpu);
            win->stream_active = 1;
            win->stream_is_desktop = 1;
            win->stream_fit_active = 0;
            win->external_vsync = 0;
            win->stream_culled = now_culled;
            sync_win_stream_culled_locked(win, now_culled);
            win->desk_w = sink_w;
            win->desk_h = sink_h;
            win->ext_vsync_armed = 0;
            win->ext_vsync_last_us = 0;
            win->ext_vsync_next_us = 0;
            win->ext_tx_seen_seq = 0;
            win->attach_seq++;
            win->needs_attach_flush = 1;
            win->needs_resync = 0;
            for (int pi = 0; pi < MAX_POPUPS; pi++) {
                struct wl_popup *p = &g_popups[pi];
                if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                p->needs_attach_flush = 1;
                p->needs_resync = 0;
            }
            if (c->in_use) sync_client_ptr_locks(c);
        }

        win->stream_slot = k;
        win->refresh_hz = eff_hz;
        win->desk_w = sink_w;
        win->desk_h = sink_h;

        if (now_culled) {
            win->stream_culled = 1;
            win->wm_states = new_wm;
            sync_win_stream_culled_locked(win, 1);
            win_mailbox_discard(c, win, c->in_use && !c->dead);
            if (c->in_use) {
                struct wl_surf *root = surf_get(c, win->surf_id);
                if (root) pres_discard_tree(c, root, 0, 0);
                for (int pi = 0; pi < MAX_POPUPS; pi++) {
                    struct wl_popup *p = &g_popups[pi];
                    if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                    struct wl_surf *ps = surf_get(c, p->surf_id);
                    if (ps) pres_discard_tree(c, ps, 0, 0);
                    if (p->held_pres_n > 0) pres_discard_list(c, p->held_pres_fb, &p->held_pres_n);
                }
            }
            invalidate_client_ptr_view_locked(c, win->win_id);
            if (!win->configured) {
                win->disp_w = pw; win->disp_h = ph;
                win->phys_w = pw; win->phys_h = ph;
                win->scale120 = s120;
                win->unmaximized = (new_wm & WL_DESK_STATE_MAXIMIZED) ? 0 : 1;
                win->geom_gen++;
                if (c->in_use && !c->dead) {
                    sync_client_output_scale(c);
                    for (uint32_t oi = 1; oi < c->objs_hi; oi++) {
                        if (c->objs[oi].type == OBJ_OUTPUT) {
                            wl_send_raw(c, win->surf_id, 0, &oi, 4, -1);
                        }
                    }
                    struct wl_surf *root = surf_get(c, win->surf_id);
                    if (root) {
                        send_frac_scale(c, root);
                        send_tree_frac_scale(c, root, 0);
                    }
                    send_win_configure(win);
                }
            }
            if (c->in_use && !c->dead) flush_or_wake(c);
            continue;
        }

        win->stream_culled = 0;
        sync_win_stream_culled_locked(win, 0);

        int scale_changed = (win->scale120 != s120);
        int geom_changed = (win->disp_w != pw || win->disp_h != ph ||
                            win->phys_w != pw || win->phys_h != ph);
        int wm_changed = (win->wm_states != new_wm);
        int deco_changed = (win->deco_id != 0 && win->deco_mode_sent != win_negotiate_deco_mode(win));
        int new_unmax = (new_wm & WL_DESK_STATE_MAXIMIZED) ? 0 : 1;

        if (entering || was_culled || scale_changed || geom_changed || !win->configured) {
            invalidate_client_ptr_view_locked(c, win->win_id);
        }
        win->wm_states = new_wm;
        if (entering || scale_changed || geom_changed || win->unmaximized != new_unmax || !win->configured) {
            win->disp_w = pw; win->disp_h = ph;
            win->phys_w = pw; win->phys_h = ph;
            win->scale120 = s120;
            win->unmaximized = new_unmax;
            win->geom_gen++;
        }

        if (c->in_use && !c->dead) {
            int need_scale = (entering || scale_changed || !win->configured);
            if (scale_changed || entering) sync_client_output_scale(c);
            if (!win->configured) {
                for (uint32_t oi = 1; oi < c->objs_hi; oi++) {
                    if (c->objs[oi].type == OBJ_OUTPUT) {
                        wl_send_raw(c, win->surf_id, 0, &oi, 4, -1);
                    }
                }
            }
            struct wl_surf *root = surf_get(c, win->surf_id);
            if (need_scale && root) {
                send_frac_scale(c, root);
                send_tree_frac_scale(c, root, 0);
            }
            if (!win->configured || geom_changed || scale_changed || wm_changed || deco_changed) {
                send_win_configure(win);
            }
            if (entering || was_culled || geom_changed || scale_changed) {
                if (root && surf_tree_has_frame_cb(c, root, 0)) win_request_vsync_locked(win);
                for (int pi = 0; pi < MAX_POPUPS; pi++) {
                    struct wl_popup *p = &g_popups[pi];
                    if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                    struct wl_surf *ps = surf_get(c, p->surf_id);
                    if (ps && surf_tree_has_frame_cb(c, ps, 0)) win_request_vsync_locked(win);
                }
            }
            if (scale_changed || geom_changed) {
                sync_win_popups_scale(c, win, need_scale);
            }
            flush_or_wake(c);
        }
    }
    wake_server();
    pthread_mutex_unlock(&g_lock);

    pthread_mutex_unlock(&g_stream_ctl_lock);
    return 1;
}

int wl_desktop_submit_scene_c(int64_t owner_token,
                              const int32_t *ints, const float *floats,
                              int layer_count, uint32_t clear_argb, uint32_t layout_epoch) {
    if (owner_token <= 0 || layer_count < 0 || layer_count > WLGPU_SCENE_MAX_INPUT_LAYERS) {
        return 0;
    }
    if (layer_count > 0 && (!ints || !floats)) return 0;

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    int ok = wlgpu_desktop_submit_scene(ints, floats, layer_count, clear_argb, layout_epoch);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok;
}

int wl_desktop_upload_overlay_c(int64_t owner_token, int32_t tex_id,
                                int32_t width, int32_t height,
                                int32_t dirty_x, int32_t dirty_y,
                                int32_t dirty_w, int32_t dirty_h,
                                const uint8_t *rgba_base, size_t buf_cap,
                                size_t byte_offset, int32_t stride_bytes) {
    if (owner_token <= 0 || !rgba_base || buf_cap == 0 || stride_bytes <= 0) return 0;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    int ok = wlgpu_desktop_upload_overlay(tex_id, width, height,
                                          dirty_x, dirty_y, dirty_w, dirty_h,
                                          rgba_base, buf_cap, byte_offset, stride_bytes);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok;
}

void wl_desktop_free_overlay_c(int64_t owner_token, int32_t tex_id) {
    if (owner_token <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token != 0 && g_sink_active_token == owner_token &&
        g_sink_active_mode == WLGPU_SINK_MODE_DESKTOP) {
        wlgpu_desktop_free_overlay(tex_id);
    }
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
    JNIEnv *env, jclass cls, jlong ownerToken,
    jintArray jWinIds, jintArray jLogicalSizes, jintArray jScales120,
    jintArray jWmStateFlags, jintArray jCulled, jint count, jfloat refreshHz) {
    (void)cls;
    if (ownerToken <= 0 || count < 0 || count > WLGPU_DESKTOP_MAX_WINS) return;

    jint win_ids[WLGPU_DESKTOP_MAX_WINS];
    jint log_sizes[WLGPU_DESKTOP_MAX_WINS * 2];
    jint scales120[WLGPU_DESKTOP_MAX_WINS];
    jint wm_flags[WLGPU_DESKTOP_MAX_WINS];
    jint culled_arr[WLGPU_DESKTOP_MAX_WINS];
    if (count > 0) {
        if (!jWinIds || !jLogicalSizes || !jScales120 || !jWmStateFlags || !jCulled) return;
        if ((*env)->GetArrayLength(env, jWinIds) < count ||
            (*env)->GetArrayLength(env, jLogicalSizes) < 2 * count ||
            (*env)->GetArrayLength(env, jScales120) < count ||
            (*env)->GetArrayLength(env, jWmStateFlags) < count ||
            (*env)->GetArrayLength(env, jCulled) < count) {
            return;
        }
        (*env)->GetIntArrayRegion(env, jWinIds, 0, count, win_ids);
        (*env)->GetIntArrayRegion(env, jLogicalSizes, 0, 2 * count, log_sizes);
        (*env)->GetIntArrayRegion(env, jScales120, 0, count, scales120);
        (*env)->GetIntArrayRegion(env, jWmStateFlags, 0, count, wm_flags);
        (*env)->GetIntArrayRegion(env, jCulled, 0, count, culled_arr);
    }

    (void)wl_desktop_set_windows_c((int64_t)ownerToken,
                                   (const int32_t *)win_ids, (const int32_t *)log_sizes,
                                   (const int32_t *)scales120, (const uint32_t *)wm_flags,
                                   (const int32_t *)culled_arr, (int)count, (float)refreshHz);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
    JNIEnv *env, jclass cls, jlong ownerToken,
    jintArray jIntData, jfloatArray jFloatData,
    jint layerCount, jint clearColorArgb, jint layoutEpoch) {
    (void)cls;
    if (ownerToken <= 0 || layerCount < 0 || layerCount > WLGPU_SCENE_MAX_INPUT_LAYERS) {
        return JNI_FALSE;
    }

    int32_t ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    if (layerCount > 0) {
        jsize need_i = (jsize)layerCount * WLGPU_SCENE_INT_STRIDE;
        jsize need_f = (jsize)layerCount * WLGPU_SCENE_FLOAT_STRIDE;
        if (!jIntData || !jFloatData ||
            (*env)->GetArrayLength(env, jIntData) < need_i ||
            (*env)->GetArrayLength(env, jFloatData) < need_f) {
            return JNI_FALSE;
        }
        (*env)->GetIntArrayRegion(env, jIntData, 0, need_i, (jint *)ints);
        (*env)->GetFloatArrayRegion(env, jFloatData, 0, need_f, (jfloat *)floats);
    }

    return wl_desktop_submit_scene_c((int64_t)ownerToken, ints, floats, (int)layerCount,
                                     (uint32_t)clearColorArgb, (uint32_t)layoutEpoch)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
    JNIEnv *env, jclass cls, jlong ownerToken, jint texId, jint width, jint height,
    jint dirtyX, jint dirtyY, jint dirtyW, jint dirtyH,
    jobject rgbaDirectBuf, jint byteOffset, jint strideBytes) {
    (void)cls;
    if (ownerToken <= 0 || !rgbaDirectBuf || byteOffset < 0 || strideBytes <= 0) {
        return JNI_FALSE;
    }
    void *ptr = (*env)->GetDirectBufferAddress(env, rgbaDirectBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuf);
    if (!ptr || cap <= 0) return JNI_FALSE;

    return wl_desktop_upload_overlay_c((int64_t)ownerToken, (int32_t)texId,
                                       (int32_t)width, (int32_t)height,
                                       (int32_t)dirtyX, (int32_t)dirtyY,
                                       (int32_t)dirtyW, (int32_t)dirtyH,
                                       (const uint8_t *)ptr, (size_t)cap,
                                       (size_t)byteOffset, (int32_t)strideBytes)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(
    JNIEnv *env, jclass cls, jlong ownerToken, jint texId) {
    (void)env; (void)cls;
    wl_desktop_free_overlay_c((int64_t)ownerToken, (int32_t)texId);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(
    JNIEnv *env, jclass cls, jlong ownerToken, jlong frameTimeNanos) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return;
    }
    /* When an external WM is idle (not animating), re-composite its cached scene on VSync
     * whenever any Wayland window/subsurface/popup updated its staged AHB or layer tree. */
    if (!wl_wm_ipc_wants_vsync()) {
        (void)wlgpu_desktop_recomposite_if_dirty();
    }
    pthread_mutex_lock(&g_lock);
    cb_desktop_vsync_ack_locked();
    uint64_t pres_ns = frameTimeNanos > 0 ? (uint64_t)frameTimeNanos : now_ns();
    uint32_t time_ms = (uint32_t)(pres_ns / 1000000ULL);
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (w->in_use && w->stream_active && w->stream_is_desktop && !w->stream_culled && w->nw) {
            fire_win_vsync_locked(w, time_ms, pres_ns, 0x1U);
        }
    }
    pthread_mutex_unlock(&g_lock);
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
    JNIEnv *env, jclass cls, jlong ownerToken, jint targetWinId,
    jfloat canvasXPx, jfloat canvasYPx, jint cursorShape, jboolean visible) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;

    ANativeWindow *cur_nw = NULL;
    int32_t cw = 0, ch = 0;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return;
    }
    if (g_desk_cursor_parent_nw) {
        cur_nw = g_desk_cursor_parent_nw;
        ANativeWindow_acquire(cur_nw);
    }
    (void)wlgpu_stream_sink_info(NULL, &cw, &ch, NULL);
    pthread_mutex_unlock(&g_stream_ctl_lock);

    cursor_desktop_update(cur_nw, (int)targetWinId, (float)canvasXPx, (float)canvasYPx,
                          (int)cursorShape, visible ? 1 : 0, cw, ch);
    if (cur_nw) ANativeWindow_release(cur_nw);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
    JNIEnv *env, jclass cls, jint w, jint h, jint mmW, jint mmH,
    jint scale120, jint refreshMhz) {
    (void)env; (void)cls;
    if (w <= 0 || h <= 0) return;
    int32_t nw = (int32_t)w;
    int32_t nh = (int32_t)h;
    int32_t nmmw = mmW > 0 ? (int32_t)mmW : 240;
    int32_t nmmh = mmH > 0 ? (int32_t)mmH : 150;
    int32_t ns120 = scale120 >= 120 ? (int32_t)scale120 : 120;
    int32_t nref = refreshMhz > 0 ? (int32_t)refreshMhz : 60000;

    pthread_mutex_lock(&g_lock);
    if (nw == g_disp_w && nh == g_disp_h &&
        nmmw == g_disp_mm_w && nmmh == g_disp_mm_h &&
        ns120 == g_disp_scale120 && nref == g_disp_refresh_mhz) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    int scale_changed = (g_disp_scale120 != ns120);
    g_disp_w = nw;
    g_disp_h = nh;
    g_disp_mm_w = nmmw;
    g_disp_mm_h = nmmh;
    g_disp_scale120 = ns120;
    g_disp_refresh_mhz = nref;
    broadcast_output_info_locked(scale_changed);
    pthread_mutex_unlock(&g_lock);
}

/* A grabbing (xdg_popup.grab) popup is modal: a press outside it dismisses it instead of reaching
 * the window. Ungrabbed popups (tooltips, GTK text-selection handles) leave the window interactive.
 * winId <= 0 asks about any window. */
JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasGrabbedPopups(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean found = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = winId > 0 ? find_win(winId) : NULL;
    if (winId <= 0 || win) {
        int wi = win ? (int)(win - g_wins) : -1;
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->done_sent || !p->grabbed) continue;
            if (wi >= 0 && p->win_idx != wi) continue;
            found = JNI_TRUE;
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return found;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    struct gw_list det;
    gw_list_init(&det);
    int dismissed = 0;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        dismissed = dismiss_win_grabbed_popups_collect((int)(win - g_wins), -1, &det);
        if (dismissed > 0) flush_or_wake(&g_clients[win->client_idx]);
    }
    pthread_mutex_unlock(&g_lock);

    gw_list_detach_and_free(&det);
    drain_cbs(env);
    return dismissed > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetFocus(JNIEnv *env, jclass cls, jint winId, jboolean focused) {
    (void)cls;
    struct gw_list det;
    gw_list_init(&det);

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        int f = focused ? 1 : 0;
        if (!f) {
            win->ptr_constr_inhibited = 0;
            win->stream_ptr_locked = 0;
        }
        if (win->focused != f) {
            win->focused = f;
            if (win->stream_is_desktop) {
                if (f) win->wm_states |= WL_DESK_STATE_ACTIVATED;
                else   win->wm_states &= ~WL_DESK_STATE_ACTIVATED;
            }
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead) {
                if (f) {
                    focus_win_keyboard(win);
                    if (!c->focused_ptr_surf && win->has_saved_ptr &&
                        win->saved_ptr_surf && surf_get(c, win->saved_ptr_surf) &&
                        surf_in_root(c, win->saved_ptr_surf, win->surf_id)) {
                        uint32_t sid = win->saved_ptr_surf;
                        int32_t fx = win->saved_ptr_fx;
                        int32_t fy = win->saved_ptr_fy;
                        win->has_saved_ptr = 0;
                        win->saved_ptr_surf = 0;
                        ensure_pointer_enter(c, sid, fx, fy);
                        send_pointer_frame(c);
                    } else {
                        win->has_saved_ptr = 0;
                        win->saved_ptr_surf = 0;
                    }
                    if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, win->surf_id)) {
                        ptr_constraints_maybe_activate_for_surf(c, c->focused_ptr_surf);
                    }
                } else {
                    dismiss_win_grabbed_popups_collect(wi, -1, &det);
                    cancel_win_touches(c, win);
                    ptr_gesture_cancel_for_root(c, win->surf_id, now_ms());
                    ptr_constraints_deactivate_root(c, win->surf_id, 1);
                    if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, win->surf_id)) {
                        win->saved_ptr_surf = c->focused_ptr_surf;
                        win->saved_ptr_fx = c->ptr_pos_valid ? c->ptr_fx : 0;
                        win->saved_ptr_fy = c->ptr_pos_valid ? c->ptr_fy : 0;
                        win->has_saved_ptr = 1;
                        send_pointer_leave(c, c->focused_ptr_surf);
                        c->focused_ptr_surf = 0;
                    } else if (c->focused_ptr_surf && find_win_idx_for_surf(c, c->focused_ptr_surf) == wi) {
                        send_pointer_leave(c, c->focused_ptr_surf);
                        c->focused_ptr_surf = 0;
                    }
                    if (c->focused_kb_surf == win->surf_id) {
                        send_keyboard_leave(c, win->surf_id);
                        c->focused_kb_surf = 0;
                    }
                    tablet_leave_root(c, win->surf_id, 1);
                }
                if (win->configured) send_win_configure(win);
                flush_or_wake(c);
            }
            cursor_on_win_focus_change(win);
        } else if (f) {
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead && c->focused_kb_surf != win->surf_id) {
                focus_win_keyboard(win);
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);

    gw_list_detach_and_free(&det);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(JNIEnv *env, jclass cls,
                                                                  jint winId, jfloat refreshHz) {
    (void)env; (void)cls;
    float hz = (refreshHz >= 24.0f && refreshHz <= 480.0f) ? (float)refreshHz : 0.0f;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        win->refresh_hz = hz;
        if (win->external_vsync && win->ext_vsync_armed) {
            uint64_t limit = now_us() + win_vsync_period_us(win);
            if (win->ext_vsync_next_us == 0 || win->ext_vsync_next_us > limit) {
                win->ext_vsync_next_us = limit;
            }
            wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeRequestClose(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            wl_send_raw(c, win->toplevel_id, 1, NULL, 0, -1); /* xdg_toplevel.close */
            client_flush(c);
            if (c->out_len > 0 || c->out_nfds > 0 || c->dead) wake_server();
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeVsync(JNIEnv *env, jclass cls, jint winId, jlong frameTimeNanos) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->nw && !win->external_vsync) {
        uint64_t pres_ns = frameTimeNanos > 0 ? (uint64_t)frameTimeNanos : now_ns();
        uint32_t time_ms = (uint32_t)(pres_ns / 1000000ULL);
        fire_win_vsync_locked(win, time_ms, pres_ns, 0x1U);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeClientPid(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jint pid = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) pid = (jint)c->pid;
    }
    pthread_mutex_unlock(&g_lock);
    return pid;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(JNIEnv *env, jclass cls, jboolean allow) {
    (void)env; (void)cls;
    wl_server_set_allow_data_control(allow ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(JNIEnv *env, jclass cls, jboolean enabled) {
    (void)env; (void)cls;
    int on = enabled ? 1 : 0;
    int prev = __atomic_exchange_n(&g_hud_enabled, on, __ATOMIC_ACQ_REL);
    if (prev == 0 && on == 1) {
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_WINS; i++) {
            if (g_wins[i].in_use) {
                __atomic_store_n(&g_wins[i].hud_mode_flags, 0U, __ATOMIC_RELAXED);
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    if (pthread_mutex_trylock(&g_lock) != 0) return (jlong)-1;
    struct wl_win *w = find_win(winId);
    if (!w) {
        pthread_mutex_unlock(&g_lock);
        return (jlong)0;
    }
    uint32_t top_f = __atomic_load_n(&w->hud_top_frames, __ATOMIC_RELAXED) & 0xFFFFFFU;
    uint32_t sub_f = __atomic_load_n(&w->hud_sub_frames, __ATOMIC_RELAXED) & 0xFFFFFFU;
    uint32_t mflags = __atomic_load_n(&w->hud_mode_flags, __ATOMIC_RELAXED);
    uint32_t top_mode = mflags & 3U;
    uint32_t sub_mode = (mflags >> WL_HUD_SUB_MODE_SHIFT) & 3U;
    int gpu_avail = wlgpu_available() != 0;
    int ubwc = wlgpu_has_ubwc() != 0;
    int sync = wlgpu_has_sync_fd();
    int drv_mode = wlgpu_driver_mode() & 7;
    pthread_mutex_unlock(&g_lock);

    uint64_t packed = (uint64_t)top_f
                    | ((uint64_t)sub_f << 24)
                    | ((uint64_t)top_mode << 48)
                    | ((uint64_t)sub_mode << 50)
                    | (gpu_avail ? (1ULL << 52) : 0ULL)
                    | (ubwc ? (1ULL << 53) : 0ULL)
                    | ((sync & WLGPU_SYNC_FD_CAP) ? (1ULL << 54) : 0ULL)
                    | ((sync & WLGPU_SYNC_EXPORT_OK) ? (1ULL << 55) : 0ULL)
                    | ((sync & WLGPU_SYNC_POLL_FALLBK) ? (1ULL << 56) : 0ULL)
                    | (1ULL << 57) /* WL_HUD_FLAG_HAS_SC: guaranteed on API 29+ */
                    | (sub_mode != 0U ? (1ULL << 58) : 0ULL)
                    | ((uint64_t)drv_mode << 59)
                    | (1ULL << 62);
    return (jlong)packed;
}

/* --- External Desktop WM v1 (oronix-wm-v1) thin JNI bindings --- */

static void jni_wm_on_client_state(int connected, const char *name) {
    pthread_mutex_lock(&g_lock);
    queue_cb(CB_WM_CLIENT_STATE, connected ? 1 : 0, name ? name : "", NULL);
    wake_server();
    pthread_mutex_unlock(&g_lock);
}

static void jni_wm_on_focused_win(int win_id) {
    pthread_mutex_lock(&g_lock);
    queue_cb(CB_WM_FOCUSED_WIN, win_id, NULL, NULL);
    wake_server();
    pthread_mutex_unlock(&g_lock);
}

static void jni_wm_on_win_action(int win_id, int action) {
    pthread_mutex_lock(&g_lock);
    queue_cb_ints(CB_WM_WIN_ACTION, win_id, (int32_t)action, 0, 0, 0, 0);
    wake_server();
    pthread_mutex_unlock(&g_lock);
}

static void jni_wm_on_host_action(int action, uint32_t arg) {
    pthread_mutex_lock(&g_lock);
    queue_cb_ints(CB_WM_HOST_ACTION, action, (int32_t)arg, 0, 0, 0, 0);
    wake_server();
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcStart(
    JNIEnv *env, jclass cls, jlong ownerToken, jstring jSockPath,
    jint canvasW, jint canvasH, jint densityDpi, jint refreshMhz,
    jint safeL, jint safeT, jint safeR, jint safeB, jint imeBottom, jint flags) {
    (void)cls;
    if (ownerToken <= 0 || !jSockPath) return JNI_FALSE;
    char sock_buf[sizeof(((struct sockaddr_un *)0)->sun_path)];
    const char *utf = (*env)->GetStringUTFChars(env, jSockPath, NULL);
    if (!utf) return JNI_FALSE;
    size_t plen = strlen(utf);
    if (plen == 0 || plen >= sizeof(sock_buf)) {
        (*env)->ReleaseStringUTFChars(env, jSockPath, utf);
        return JNI_FALSE;
    }
    memcpy(sock_buf, utf, plen + 1);
    (*env)->ReleaseStringUTFChars(env, jSockPath, utf);

    struct orwm_h2c_hello hello = {
        .magic       = ORWM_MAGIC,
        .proto_ver   = ORWM_PROTO_VER,
        .canvas_w    = canvasW > 0 ? (uint32_t)canvasW : 0U,
        .canvas_h    = canvasH > 0 ? (uint32_t)canvasH : 0U,
        .density_dpi = densityDpi > 0 ? (uint32_t)densityDpi : 160U,
        .refresh_mhz = refreshMhz > 0 ? (uint32_t)refreshMhz : 60000U,
        .safe_l      = safeL > 0 ? (uint32_t)safeL : 0U,
        .safe_t      = safeT > 0 ? (uint32_t)safeT : 0U,
        .safe_r      = safeR > 0 ? (uint32_t)safeR : 0U,
        .safe_b      = safeB > 0 ? (uint32_t)safeB : 0U,
        .ime_bottom  = imeBottom > 0 ? (uint32_t)imeBottom : 0U,
        .flags       = (uint32_t)flags,
    };
    struct wl_wm_ipc_cbs cbs = {
        .on_client_state        = jni_wm_on_client_state,
        .on_focused_win_changed = jni_wm_on_focused_win,
        .on_win_action          = jni_wm_on_win_action,
        .on_host_action         = jni_wm_on_host_action,
    };
    return wl_wm_ipc_start((uint64_t)ownerToken, sock_buf, &hello, &cbs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    wl_wm_ipc_stop();
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcIsConnected(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return wl_wm_ipc_is_connected() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcWantsVsync(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return wl_wm_ipc_wants_vsync() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcGetWindowTransform(
    JNIEnv *env, jclass cls, jint winId, jfloatArray jOut4) {
    (void)cls;
    if (winId <= 0 || !jOut4 || (*env)->GetArrayLength(env, jOut4) < 4) return JNI_FALSE;
    struct orwm_hit_rect r;
    if (!wl_wm_ipc_get_hit_rect((uint32_t)winId, &r)) return JNI_FALSE;
    int32_t phys_w = 0, phys_h = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *w = find_win((int)winId);
    if (w && w->in_use) {
        phys_w = w->phys_w;
        phys_h = w->phys_h;
    }
    pthread_mutex_unlock(&g_lock);
    float sx = (phys_w > 0) ? (r.dst_w / (float)phys_w) : 1.0f;
    float sy = (phys_h > 0) ? (r.dst_h / (float)phys_h) : 1.0f;
    jfloat out[4] = { r.dst_x, r.dst_y, sx, sy };
    (*env)->SetFloatArrayRegion(env, jOut4, 0, 4, out);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendOutput(
    JNIEnv *env, jclass cls,
    jint canvasW, jint canvasH, jint densityDpi, jint refreshMhz,
    jint safeL, jint safeT, jint safeR, jint safeB, jint imeBottom, jint flags) {
    (void)env; (void)cls;
    struct orwm_h2c_output out = {
        .canvas_w    = canvasW > 0 ? (uint32_t)canvasW : 0U,
        .canvas_h    = canvasH > 0 ? (uint32_t)canvasH : 0U,
        .density_dpi = densityDpi > 0 ? (uint32_t)densityDpi : 160U,
        .refresh_mhz = refreshMhz > 0 ? (uint32_t)refreshMhz : 60000U,
        .safe_l      = safeL > 0 ? (uint32_t)safeL : 0U,
        .safe_t      = safeT > 0 ? (uint32_t)safeT : 0U,
        .safe_r      = safeR > 0 ? (uint32_t)safeR : 0U,
        .safe_b      = safeB > 0 ? (uint32_t)safeB : 0U,
        .ime_bottom  = imeBottom > 0 ? (uint32_t)imeBottom : 0U,
        .flags       = (uint32_t)flags,
    };
    wl_wm_ipc_send_output(&out);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
    JNIEnv *env, jclass cls, jboolean isUpdate, jint winId, jint parentId,
    jint clientW, jint clientH, jint flags, jstring jTitle, jstring jAppId) {
    (void)cls;
    const char *title = jTitle ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
    const char *app_id = jAppId ? (*env)->GetStringUTFChars(env, jAppId, NULL) : NULL;
    wl_wm_ipc_send_win_meta(isUpdate ? 1 : 0, (uint32_t)winId, (uint32_t)parentId,
                            (int32_t)clientW, (int32_t)clientH, (uint32_t)flags,
                            title ? title : "", app_id ? app_id : "");
    if (title) (*env)->ReleaseStringUTFChars(env, jTitle, title);
    if (app_id) (*env)->ReleaseStringUTFChars(env, jAppId, app_id);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinClose(
    JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    wl_wm_ipc_send_win_close((uint32_t)winId);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinReq(
    JNIEnv *env, jclass cls, jint winId, jint reqKind, jint arg0, jint arg1) {
    (void)env; (void)cls;
    wl_wm_ipc_send_win_req((uint32_t)winId, (uint32_t)reqKind, (uint32_t)arg0, (uint32_t)arg1);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendVsync(
    JNIEnv *env, jclass cls, jlong nowNs) {
    (void)env; (void)cls;
    wl_wm_ipc_send_vsync((uint64_t)nowNs);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendKey(
    JNIEnv *env, jclass cls, jint timeMs, jint evdevKey, jint state,
    jint modsDepressed, jint modsLocked) {
    (void)env; (void)cls;
    wl_wm_ipc_send_key((uint32_t)timeMs, (uint32_t)evdevKey, (uint32_t)state,
                       (uint32_t)modsDepressed, (uint32_t)modsLocked);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendBack(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    wl_wm_ipc_send_back();
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchTouch(
    JNIEnv *env, jclass cls, jint action, jint timeMs, jint activeId, jint count,
    jintArray jPointerIds, jfloatArray jXs, jfloatArray jYs) {
    (void)cls;
    if (count < 0) return JNI_FALSE;
    if (count > (jint)ORWM_MAX_TOUCH) count = (jint)ORWM_MAX_TOUCH;
    struct orwm_touch_pt pts[ORWM_MAX_TOUCH];
    if (count > 0) {
        if (!jPointerIds || !jXs || !jYs ||
            (*env)->GetArrayLength(env, jPointerIds) < count ||
            (*env)->GetArrayLength(env, jXs) < count ||
            (*env)->GetArrayLength(env, jYs) < count) {
            return JNI_FALSE;
        }
        jint ids[ORWM_MAX_TOUCH];
        jfloat xs[ORWM_MAX_TOUCH], ys[ORWM_MAX_TOUCH];
        (*env)->GetIntArrayRegion(env, jPointerIds, 0, count, ids);
        (*env)->GetFloatArrayRegion(env, jXs, 0, count, xs);
        (*env)->GetFloatArrayRegion(env, jYs, 0, count, ys);
        for (jint i = 0; i < count; i++) {
            pts[i].id = (uint32_t)ids[i];
            pts[i].x = xs[i];
            pts[i].y = ys[i];
        }
    }
    return wl_wm_ipc_dispatch_touch((uint32_t)action, (uint32_t)timeMs,
                                    (uint32_t)activeId, (uint32_t)count, pts)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchPointer(
    JNIEnv *env, jclass cls, jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)env; (void)cls;
    return wl_wm_ipc_dispatch_pointer((uint32_t)kind, (uint32_t)timeMs,
                                      (float)x, (float)y, (int32_t)arg)
           ? JNI_TRUE : JNI_FALSE;
}
