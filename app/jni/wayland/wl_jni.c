#include "wlbridge_priv.h"

#ifdef WL_TEST_FAKE_SURFACE_CAST
#define wl_from_surface(env, s) ((void)(env), (ANativeWindow *)(s))
#else
#define wl_from_surface(env, s) ((s) ? ANativeWindow_fromSurface((env), (s)) : NULL)
#endif

/* --- JNI exports: server lifecycle, GPU queries, window/popup surfaces & focus --- */

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint flags = (wlgpu_available() ? 1 : 0) | (wlgpu_has_ubwc() ? 2 : 0)
               | (wlgpu_has_sync_fd() ? 4 : 0) | 8;
    pthread_mutex_unlock(&g_lock);
    return flags;
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuError(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[256];
    pthread_mutex_lock(&g_lock);
    snprintf(buf, sizeof(buf), "%s", wlgpu_last_error());
    pthread_mutex_unlock(&g_lock);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStart(JNIEnv *env, jclass cls, jstring jPath,
                                                   jint w, jint h, jint mmW, jint mmH,
                                                   jint scale, jint refreshMhz, jstring jTurnipPath) {
    pthread_mutex_lock(&g_lock);
    if (g_running) { pthread_mutex_unlock(&g_lock); return JNI_TRUE; }

    if (!g_jvm) (*env)->GetJavaVM(env, &g_jvm);
    if (!g_cls) {
        g_cls = (*env)->NewGlobalRef(env, cls);
    }
    cb_init_mids(env, g_cls);

    const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
    if (!path || strlen(path) >= sizeof(((struct sockaddr_un *)0)->sun_path)) {
        if (path) (*env)->ReleaseStringUTFChars(env, jPath, path);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }
    snprintf(g_sock_path, sizeof(g_sock_path), "%s", path);
    (*env)->ReleaseStringUTFChars(env, jPath, path);

    unlink(g_sock_path);
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (sfd < 0) { pthread_mutex_unlock(&g_lock); return JNI_FALSE; }

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, g_sock_path);
    if (bind(sfd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(g_sock_path) + 1)) != 0 ||
        listen(sfd, 16) != 0) {
        LOGW("bind/listen(%s) failed: %s", g_sock_path, strerror(errno));
        close(sfd);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }

    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) { close(sfd); unlink(g_sock_path); pthread_mutex_unlock(&g_lock); return JNI_FALSE; }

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
    const char *turnip_path = jTurnipPath ? (*env)->GetStringUTFChars(env, jTurnipPath, NULL) : NULL;
    (void)wlgpu_init(turnip_path);
    if (turnip_path) (*env)->ReleaseStringUTFChars(env, jTurnipPath, turnip_path);
    wlgpu_set_wake_cb(wake_server);
    g_running = 1;

    if (pthread_create(&g_thread, NULL, server_loop, NULL) != 0) {
        g_running = 0;
        wlgpu_set_wake_cb(NULL);
        close(sfd); close(efd); unlink(g_sock_path);
        g_listen_fd = -1;
        __atomic_store_n(&g_wake_fd, -1, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_lock);
        wlgpu_shutdown();
        return JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    __atomic_store_n(&g_hud_enabled, 0, __ATOMIC_RELEASE);
    g_allow_data_control = 0;
    if (!g_running) { pthread_mutex_unlock(&g_lock); return; }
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
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        ANativeWindow *old_nw = win->nw;
        win->nw = NULL;
        if (win->stream_active) {
            win->stream_active = 0;
            win->stream_w = win->stream_h = win->stream_fps = 0;
            win->refresh_hz = 0.0f;
        }
        win->ext_vsync_armed = 0;
        win->ext_vsync_next_us = 0;
        win->geom_gen++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        uint32_t my_seq = ++win->attach_seq;
        pthread_mutex_unlock(&g_lock);

        gw_list_detach_and_free(&det);
        ANativeWindow_release(old_nw);

        pthread_mutex_lock(&g_lock);
        win = find_win(winId);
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
        }
        win_mailbox_discard(c, win, c->in_use && !c->dead);
        if (c->in_use) collect_detach_sub_tree(c, surf_get(c, win->surf_id), &det, 0);
        cursor_collect_detach_for_nw(win->nw, win->win_id, &det);
        if (win->gpu) {
            wlgpu_win_set_tx_wake(win->gpu, 0, 0);
            gw_list_push_cancel(&det, win->gpu);
        }
        old_nw = win->nw;
        win->nw = NULL;
        if (win->stream_active) {
            win->stream_active = 0;
            win->stream_w = win->stream_h = win->stream_fps = 0;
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

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeFirstWindowId(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    jint best = 0;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].mapped) {
            if (g_wins[i].focused) { best = g_wins[i].win_id; break; }
            if (best == 0) best = g_wins[i].win_id;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return best;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachStreamSurface(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface, jint width, jint height, jint fps) {
    (void)cls;
    if (!jSurface || width <= 0 || height <= 0) return JNI_FALSE;
    int32_t target_fps = (fps >= 15 && fps <= 120) ? (int32_t)fps : 60;
    ANativeWindow *enc_nw = wl_from_surface(env, jSurface);
    if (!enc_nw) return JNI_FALSE;

    struct gw_list det;
    gw_list_init(&det);

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win) {
        pthread_mutex_unlock(&g_lock);
        ANativeWindow_release(enc_nw);
        return JNI_FALSE;
    }
    if (win->nw != NULL) {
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
        ANativeWindow *old_nw = win->nw;
        win->nw = NULL;
        win->stream_active = 0;
        win->stream_w = win->stream_h = win->stream_fps = 0;
        win->ext_vsync_armed = 0;
        win->ext_vsync_next_us = 0;
        win->geom_gen++;
        win->needs_attach_flush = 0;
        win->needs_resync = 0;
        uint32_t seq1 = ++win->attach_seq;
        pthread_mutex_unlock(&g_lock);

        gw_list_detach_and_free(&det);
        ANativeWindow_release(old_nw);

        pthread_mutex_lock(&g_lock);
        win = find_win(winId);
        if (!win || win->attach_seq != seq1) {
            pthread_mutex_unlock(&g_lock);
            ANativeWindow_release(enc_nw);
            drain_cbs(env);
            return JNI_FALSE;
        }
    }

    struct wlgpu_win *gw = wlgpu_win_ensure(&win->gpu);
    if (!gw) {
        pthread_mutex_unlock(&g_lock);
        ANativeWindow_release(enc_nw);
        drain_cbs(env);
        return JNI_FALSE;
    }
    wlgpu_win_ref(gw);
    uint32_t my_seq = ++win->attach_seq;
    pthread_mutex_unlock(&g_lock);

    /* Phase 2: lazy dlopen + EGL/GLES2 init completely outside g_lock. */
    int ok = wlgpu_win_attach_stream(gw, enc_nw, (int32_t)width, (int32_t)height, target_fps);

    pthread_mutex_lock(&g_lock);
    win = find_win(winId);
    if (!ok || !win || !win->in_use || win->attach_seq != my_seq || win->gpu != gw) {
        pthread_mutex_unlock(&g_lock);
        if (ok) wlgpu_win_detach_stream(gw);
        wlgpu_win_unref(gw);
        ANativeWindow_release(enc_nw);
        drain_cbs(env);
        return JNI_FALSE;
    }

    int scale_changed = (win->scale120 != 120);
    int geom_changed = (win->disp_w != width || win->disp_h != height ||
                        win->phys_w != width || win->phys_h != height);
    win->nw = enc_nw;
    win->stream_active = 1;
    win->stream_w = (int32_t)width;
    win->stream_h = (int32_t)height;
    win->stream_fps = target_fps;
    win->disp_w = (int32_t)width;
    win->disp_h = (int32_t)height;
    win->phys_w = (int32_t)width;
    win->phys_h = (int32_t)height;
    win->scale120 = 120;
    win->unmaximized = 0;
    win->refresh_hz = (float)target_fps;
    win->external_vsync = 1;
    win->ext_vsync_armed = 0;
    win->ext_vsync_last_us = 0;
    win->ext_vsync_next_us = 0;
    win->ext_tx_seen_seq = wlgpu_win_tx_done_seq(gw, NULL);
    wlgpu_win_set_tx_wake(gw, 1, 0);
    win->geom_gen++;

    struct wl_client *c = &g_clients[win->client_idx];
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
        send_win_configure(win);
        if (root && surf_tree_has_frame_cb(c, root, 0)) win_request_vsync_locked(win);
        if (scale_changed || geom_changed) sync_win_popups_scale(c, win, scale_changed);
        flush_or_wake(c);
        wake_server();
    } else {
        wake_server();
    }
    pthread_mutex_unlock(&g_lock);

    wlgpu_win_unref(gw);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachStreamSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    struct gw_list det;
    gw_list_init(&det);
    ANativeWindow *old_nw = NULL;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win || !win->stream_active) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    struct wl_client *c = &g_clients[win->client_idx];
    win_mailbox_discard(c, win, c->in_use && !c->dead);
    if (win->gpu) {
        wlgpu_win_set_tx_wake(win->gpu, 0, 0);
        gw_list_push_cancel(&det, win->gpu);
    }
    old_nw = win->nw;
    win->nw = NULL;
    win->stream_active = 0;
    win->stream_w = win->stream_h = win->stream_fps = 0;
    win->refresh_hz = 0.0f;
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
    pthread_mutex_unlock(&g_lock);

    /* Destroy EGL stream surface/context & clear slot busy OUTSIDE g_lock before releasing ANativeWindow. */
    gw_list_detach_and_free(&det);
    if (old_nw) ANativeWindow_release(old_nw);
    drain_cbs(env);
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSubmittedCount(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jlong cnt = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && win->gpu) {
        cnt = (jlong)wlgpu_win_stream_submitted(win->gpu);
    }
    pthread_mutex_unlock(&g_lock);
    return cnt;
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
        if (!f) win->ptr_constr_inhibited = 0;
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
                    | (1ULL << 62);
    return (jlong)packed;
}
