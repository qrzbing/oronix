#include "wlbridge_priv.h"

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
         | (wlgpu_has_afbc() ? (1 << 8) : 0);
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuError(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[256];
    wlgpu_copy_last_error(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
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
        int kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        if (kfd < 0) kfd = (int)syscall(__NR_memfd_create, "wl-xkb", MFD_CLOEXEC);
        if (kfd >= 0) {
            size_t len = MIN_XKB_KEYMAP_SIZE;
            if (write(kfd, MIN_XKB_KEYMAP, len) == (ssize_t)len) {
                lseek(kfd, 0, SEEK_SET);
                (void)fcntl(kfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
                char pfd[32];
                snprintf(pfd, sizeof(pfd), "/proc/self/fd/%d", kfd);
                int ro = open(pfd, O_RDONLY | O_CLOEXEC);
                if (ro >= 0) { close(kfd); kfd = ro; }
                g_keymap_fd = kfd;
            } else {
                close(kfd);
            }
        }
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
    drain_deferred_gpu_work();
    wlgpu_desk_flush_shutdown();
    pthread_mutex_lock(&g_stream_ctl_lock);
    wlgpu_stream_sink_close();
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
    pthread_mutex_unlock(&g_lifecycle_lock);
    (void)env;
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
        if (!nw) win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, win->surf_id), &det, 0);
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, p->surf_id), &det, 0);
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
        if (win->deco_gpu) {
            gw_list_push_cancel(&det, win->deco_gpu);
        }
        cursor_pix_unref(win->deco_pix);
        win->deco_pix = NULL;
        win->deco_dirty = 0;
        win->desk_active = 0;
        win->desk_floating = 0;
        win->desk_hidden = 0;
        win->desk_x = 0;
        win->desk_y = 0;
        win->desk_z_base = 0;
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
    if (win->desk_active) {
        if (win->deco_gpu) defer_detach_gpu_win(win->deco_gpu);
        cursor_pix_unref(win->deco_pix);
        win->deco_pix = NULL;
        win->deco_dirty = 0;
        win->desk_active = 0;
        win->desk_floating = 0;
        win->desk_hidden = 0;
        win->desk_x = 0;
        win->desk_y = 0;
        win->desk_z_base = 0;
        geom_changed = 1;
    }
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
            if (c->in_use) collect_detach_sub_tree(c, surf_get(c, p->surf_id), &det, 0);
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
        if (c->in_use) collect_detach_sub_tree(c, surf_get(c, win->surf_id), &det, 0);
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        sync_win_stream_culled_locked(win, 0);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        if (win->deco_gpu) {
            gw_list_push_cancel(&det, win->deco_gpu);
        }
        cursor_pix_unref(win->deco_pix);
        win->deco_pix = NULL;
        win->deco_dirty = 0;
        win->desk_active = 0;
        win->desk_floating = 0;
        win->desk_hidden = 0;
        win->desk_x = 0;
        win->desk_y = 0;
        win->desk_z_base = 0;
        old_nw = win->nw;
        win->nw = NULL;
        if (win->stream_active) {
            int was_culled = win->stream_culled;
            win->stream_active = 0;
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
    if (c->in_use) collect_detach_sub_tree(c, surf_get(c, win->surf_id), det, 0);
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
        if (c->in_use) collect_detach_sub_tree(c, surf_get(c, p->surf_id), det, 0);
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
    if (win->deco_gpu) {
        gw_list_push_cancel(det, win->deco_gpu);
    }
    cursor_pix_unref(win->deco_pix);
    win->deco_pix = NULL;
    win->deco_dirty = 0;
    win->desk_active = 0;
    win->desk_floating = 0;
    win->desk_hidden = 0;
    win->desk_x = 0;
    win->desk_y = 0;
    win->desk_z_base = 0;
    if (win->nw && *n_old_nws < max_nws) {
        old_nws[(*n_old_nws)++] = win->nw;
    }
    win->nw = NULL;
    win->stream_active = 0;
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
    if (win->stream_saved_valid) {
        win->disp_w = win->stream_saved_disp_w;
        win->disp_h = win->stream_saved_disp_h;
        win->phys_w = win->stream_saved_phys_w;
        win->phys_h = win->stream_saved_phys_h;
        win->scale120 = win->stream_saved_scale120;
        win->unmaximized = win->stream_saved_unmaximized;
        win->refresh_hz = win->stream_saved_refresh_hz;
        win->stream_saved_valid = 0;
    } else {
        win->refresh_hz = 0.0f;
    }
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

/* Caller holds g_stream_ctl_lock (and NOT g_lock). */
static void stream_sink_close_ctl_locked(JNIEnv *env, int notify_restore) {
    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nws[MAX_WINS];
    int n_old_nws = 0;

    pthread_mutex_lock(&g_lock);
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
    wlgpu_stream_sink_close();
    if (env) drain_cbs(env);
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
    stream_sink_close_ctl_locked(env, 0);
    int ok = wlgpu_stream_sink_open(enc_nw, (int32_t)width, (int32_t)height, target_fps);
    ANativeWindow_release(enc_nw);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkClose(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_stream_ctl_lock);
    stream_sink_close_ctl_locked(env, 1);
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSetLayout(
    JNIEnv *env, jclass cls, jint layoutEpoch,
    jintArray jWinIds, jintArray jTileRects, jintArray jLogicalSizes, jintArray jScales120) {
    (void)cls;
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
        if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, win->surf_id), &det, 0);
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, p->surf_id), &det, 0);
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
            if (entering || was_culled) {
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

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachDesktopWindow(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint deskX, jint deskY, jint dispW, jint dispH, jint scale, jint zRank, jint flags) {
    (void)cls;
    int hidden = (flags & WIN_FLAG_HIDDEN) ? 1 : 0;
    int floating = (flags & WIN_FLAG_FLOATING) ? 1 : 0;
    ANativeWindow *nw = hidden ? NULL : wl_from_surface(env, jSurface);
    int32_t z_base = DESK_WIN_Z_BASE + (zRank > 0 ? zRank : 0) * DESK_WIN_Z_STRIDE;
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
        int wi = (int)(win - g_wins);
        struct wl_client *oc = &g_clients[win->client_idx];
        if (!nw) win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, win->surf_id), &det, 0);
        for (int i = 0; i < MAX_POPUPS; i++) {
            struct wl_popup *p = &g_popups[i];
            if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
            if (oc->in_use) collect_detach_sub_tree(oc, surf_get(oc, p->surf_id), &det, 0);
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
        if (win->deco_gpu) {
            gw_list_push_cancel(&det, win->deco_gpu);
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
        win->external_vsync = 0;
        win->geom_gen++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        uint32_t my_seq = ++win->attach_seq;
        win->attach_pending++;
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
    ANativeWindow *dup_nw = (!nw_changed && nw != NULL) ? nw : NULL;

    int32_t new_s120 = scale >= 120 ? scale : 120;
    int32_t prev_dx = win->desk_x, prev_dy = win->desk_y;
    int prev_active = win->desk_active;
    int prev_hidden = win->desk_hidden;
    int prev_floating = win->desk_floating;
    int32_t prev_z = win->desk_z_base;
    int scale_changed = (win->scale120 != new_s120);
    int size_changed = 0;
    if (dispW > 0 && dispH > 0) {
        if (win->disp_w != dispW || win->disp_h != dispH ||
            win->phys_w != dispW || win->phys_h != dispH) {
            size_changed = 1;
        }
        win->disp_w = dispW;
        win->disp_h = dispH;
        win->phys_w = dispW;
        win->phys_h = dispH;
    }

    win->nw = nw;
    win->desk_active = 1;
    win->desk_hidden = hidden || (nw == NULL);
    win->desk_floating = floating;
    win->desk_x = deskX;
    win->desk_y = deskY;
    win->desk_z_base = z_base;
    win->scale120 = new_s120;
    win->unmaximized = 0;
    win->external_vsync = 0;
    win->stream_culled = 0;
    win->stream_fit_active = 0;
    win->stream_ptr_locked = 0;
    sync_win_stream_culled_locked(win, 0);

    int pos_or_z_changed = (!prev_active || prev_hidden != win->desk_hidden ||
                            prev_dx != deskX || prev_dy != deskY || prev_z != z_base);
    int float_changed = (!prev_active || prev_floating != floating);
    if (nw_changed || size_changed || scale_changed || pos_or_z_changed || float_changed) {
        win->geom_gen++;
    }
    if (win->deco_pix && !win->desk_hidden) {
        if (deskX != prev_dx || deskY != prev_dy) {
            win->deco_x += (deskX - prev_dx);
            win->deco_y += (deskY - prev_dy);
        }
        if (nw_changed || prev_hidden) {
            win->deco_dirty = 1;
        } else if (pos_or_z_changed && win->deco_dirty == 0) {
            win->deco_dirty = 2;
        }
    } else if (win->desk_hidden && win->deco_gpu) {
        win->deco_dirty = 3;
    }

    struct wl_client *c = &g_clients[win->client_idx];
    if (nw_changed || scale_changed || size_changed || pos_or_z_changed) {
        invalidate_client_ptr_view_locked(c, win->win_id);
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
        if (!win->desk_hidden && (!win->configured || size_changed || scale_changed || float_changed)) {
            send_win_configure(win);
        }
        if (!win->desk_hidden && win->focused) focus_win_keyboard(win);
        if (nw && !win->desk_hidden && root) {
            if (nw_changed || prev_hidden) win->needs_attach_flush = 1;
            if (nw_changed || prev_hidden || size_changed || scale_changed || pos_or_z_changed) {
                win->needs_resync = 1;
            }
            if (surf_tree_has_frame_cb(c, root, 0)) win_request_vsync_locked(win);
        }
        if (nw && !win->desk_hidden) {
            int wi = (int)(win - g_wins);
            for (int i = 0; i < MAX_POPUPS; i++) {
                struct wl_popup *p = &g_popups[i];
                if (!p->in_use || p->win_idx != wi || p->done_sent) continue;
                if (nw_changed || prev_hidden) p->needs_attach_flush = 1;
                p->needs_resync = 1;
                struct wl_surf *ps = surf_get(c, p->surf_id);
                if (ps && surf_tree_has_frame_cb(c, ps, 0)) win_request_vsync_locked(win);
            }
        }
        cursor_sync_client_surfaces_locked(c, win, need_scale, nw != NULL && !win->desk_hidden);
        if (scale_changed || size_changed) {
            sync_win_popups_scale(c, win, scale_changed);
        }
        cursor_on_win_geom_change(win, nw_changed, scale_changed, size_changed || pos_or_z_changed);
        flush_or_wake(c);
        if (nw || win->deco_dirty != 0) wake_server();
    } else if (nw && !win->desk_hidden) {
        win->needs_attach_flush = 1;
        win->needs_resync = 1;
        cursor_on_win_geom_change(win, nw_changed, scale_changed, size_changed || pos_or_z_changed);
        wake_server();
    }
    pthread_mutex_unlock(&g_lock);
    if (dup_nw) ANativeWindow_release(dup_nw);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetDesktopDeco(
    JNIEnv *env, jclass cls, jint winId, jbyteArray jRgba, jint w, jint h, jint dx, jint dy) {
    (void)cls;
    struct cursor_pix *pix = NULL;
    if (jRgba && w > 0 && h > 0 && w <= 8192 && h <= 8192) {
        size_t need = (size_t)w * (size_t)h * 4U;
        jsize len = (*env)->GetArrayLength(env, jRgba);
        if (len >= 0 && (size_t)len >= need) {
            pix = cursor_pix_alloc((uint32_t)w, (uint32_t)h);
            if (pix) {
                (*env)->GetByteArrayRegion(env, jRgba, 0, (jsize)need, (jbyte *)pix->rgba);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                    cursor_pix_unref(pix);
                    pix = NULL;
                }
            }
        }
    }

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        cursor_pix_unref(win->deco_pix);
        win->deco_pix = pix;
        pix = NULL;
        if (win->deco_pix) {
            win->deco_x = dx;
            win->deco_y = dy;
            win->deco_w = w;
            win->deco_h = h;
            win->deco_dirty = 1;
        } else {
            win->deco_x = win->deco_y = win->deco_w = win->deco_h = 0;
            if (win->deco_gpu) win->deco_dirty = 3;
            else win->deco_dirty = 0;
        }
        wake_server();
    }
    pthread_mutex_unlock(&g_lock);
    if (pix) cursor_pix_unref(pix);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(JNIEnv *env, jclass cls, jint timeMs) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (w->in_use && w->desk_active && !w->desk_hidden && w->nw && !w->external_vsync) {
            fire_win_vsync_locked(w, (uint32_t)timeMs);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStepDesktopDamageFlush(
    JNIEnv *env, jclass cls, jobject jSurface, jint w, jint h, jint minFrames) {
    (void)cls;
    ANativeWindow *nw = jSurface ? wl_from_surface(env, jSurface) : NULL;
    int more = wlgpu_desk_flush_step(nw, (int32_t)w, (int32_t)h, (int)minFrames);
    if (nw) ANativeWindow_release(nw);
    return more ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeVsync(JNIEnv *env, jclass cls, jint winId, jint timeMs) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->nw && !win->external_vsync) {
        fire_win_vsync_locked(win, (uint32_t)timeMs);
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
