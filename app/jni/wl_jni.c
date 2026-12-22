#include "wlbridge_priv.h"

/* --- JNI exports: server lifecycle, GPU queries, window/popup surfaces & focus --- */

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint flags = (wlgpu_available() ? 1 : 0) | (wlgpu_has_ubwc() ? 2 : 0)
               | (wlgpu_has_sync_fd() ? 4 : 0);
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
        g_mid_open         = (*env)->GetStaticMethodID(env, g_cls, "onWindowOpen",     "(ILjava/lang/String;Ljava/lang/String;)V");
        g_mid_close        = (*env)->GetStaticMethodID(env, g_cls, "onWindowClose",    "(I)V");
        g_mid_title        = (*env)->GetStaticMethodID(env, g_cls, "onWindowTitle",    "(ILjava/lang/String;)V");
        g_mid_app_id       = (*env)->GetStaticMethodID(env, g_cls, "onWindowAppId",    "(ILjava/lang/String;)V");
        g_mid_activate     = (*env)->GetStaticMethodID(env, g_cls, "onWindowActivate", "(I)V");
        g_mid_parent       = (*env)->GetStaticMethodID(env, g_cls, "onWindowParent",   "(II)V");
        g_mid_client_size  = (*env)->GetStaticMethodID(env, g_cls, "onWindowClientSize", "(III)V");
        g_mid_vsync        = (*env)->GetStaticMethodID(env, g_cls, "onRequestVsync",   "(I)V");
        g_mid_popup_open   = (*env)->GetStaticMethodID(env, g_cls, "onPopupOpen",      "(IIIIII)V");
        g_mid_popup_close  = (*env)->GetStaticMethodID(env, g_cls, "onPopupClose",     "(I)V");
        g_mid_popup_update = (*env)->GetStaticMethodID(env, g_cls, "onPopupUpdate",    "(IIIII)V");
        g_mid_popup_raise  = (*env)->GetStaticMethodID(env, g_cls, "onPopupRaise",     "(I)V");
        g_mid_clip_set     = (*env)->GetStaticMethodID(env, g_cls, "onGuestClipboard", "([B)V");
        g_mid_ime_state    = (*env)->GetStaticMethodID(env, g_cls, "onImeState",       "(IIIIII)V");
        g_mid_ime_surr     = (*env)->GetStaticMethodID(env, g_cls, "onImeSurrounding", "(I[BIII)V");
        g_mid_ime_cursor   = (*env)->GetStaticMethodID(env, g_cls, "onImeCursor",      "(IIIII)V");
        g_mid_ptr_lock     = (*env)->GetStaticMethodID(env, g_cls, "onPointerLock",    "(IZ)V");
    }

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
        wlgpu_shutdown();
        close(sfd); close(efd); unlink(g_sock_path);
        g_listen_fd = -1;
        __atomic_store_n(&g_wake_fd, -1, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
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
    memset(g_act_tokens, 0, sizeof(g_act_tokens));
    g_act_tok_next = 0;
    clip_read_abort();
    for (int i = 0; i < g_nclip_writes; i++) clip_write_close(&g_clip_writes[i]);
    g_nclip_writes = 0;
    dnd_reset_all();
    free(g_host_clip); g_host_clip = NULL; g_host_clip_len = 0; g_host_clip_gen = 0;
    memset(&g_sel, 0, sizeof(g_sel));
    wlgpu_wait_idle();
    for (int i = 0; i < g_nrels; i++) {
        buf_unref(g_rels[i].buf);
        close(g_rels[i].fd);
    }
    g_nrels = 0;
    wlgpu_set_wake_cb(NULL);
    wlgpu_shutdown();
    if (g_listen_fd >= 0) { close(g_listen_fd); g_listen_fd = -1; }
    int wfd = __atomic_exchange_n(&g_wake_fd, -1, __ATOMIC_ACQ_REL);
    if (wfd >= 0) close(wfd);
    if (g_sock_path[0]) { unlink(g_sock_path); g_sock_path[0] = '\0'; }
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    g_ncbs = 0;
    pthread_mutex_unlock(&g_lock);
    (void)env;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint dispW, jint dispH, jint virtW, jint virtH, jint scale, jint flags) {
    (void)cls;
    ANativeWindow *nw = jSurface ? ANativeWindow_fromSurface(env, jSurface) : NULL;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win) {
        pthread_mutex_unlock(&g_lock);
        if (nw) ANativeWindow_release(nw);
        return JNI_FALSE;
    }
    int nw_changed = (win->nw != nw);
    if (nw_changed) {
        struct wl_client *oc = &g_clients[win->client_idx];
        if (!nw) win_mailbox_discard(oc, win, oc->in_use && !oc->dead);
        if (oc->in_use) detach_sub_tree(oc, surf_get(oc, win->surf_id), 0);
        wlgpu_win_detach(win->gpu);
    }
    if (win->nw) ANativeWindow_release(win->nw);
    int32_t new_s120 = scale >= 120 ? scale : 120;
    int new_unmax = (flags & WIN_FLAG_UNMAXIMIZED) ? 1 : 0;
    int scale_changed = (win->scale120 != new_s120);
    int unmax_changed = (win->unmaximized != new_unmax);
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
        if (need_scale && root) send_frac_scale(c, root);
        if (!win->configured || !win->unmaximized || scale_changed || unmax_changed) {
            send_win_configure(win);
        }
        if (win->focused) focus_win_keyboard(win);
        if (nw && root) {
            flush_attached_subs(c, win->client_idx, root, 0);
            restack_and_sync_tree(c, root, need_scale);
            if (root->committed_frame_cb) queue_cb(CB_VSYNC, win->win_id, NULL, NULL);
        }
        if (scale_changed || geom_changed) {
            sync_win_popups_scale(c, win, scale_changed);
        }
        if (nw_changed && nw && win->mb_buf) wake_server();
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        /* Keep ungrabbed popups (e.g. xwayland-satellite dialogs): popup_done triggers XUnmapWindow,
         * which can leave a Qt modal dialog invisibly stuck in QDialog::exec() across backgrounding. */
        dismiss_win_grabbed_popups(wi, -1);
        if (c->in_use) ptr_constraints_deactivate_root(c, win->surf_id, !c->dead);
        win_mailbox_discard(c, win, c->in_use && !c->dead);
        if (c->in_use) detach_sub_tree(c, surf_get(c, win->surf_id), 0);
        wlgpu_win_detach(win->gpu);
        if (win->nw) {
            ANativeWindow_release(win->nw);
            win->nw = NULL;
        }
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachPopupSurface(JNIEnv *env, jclass cls, jint popupId,
                                                                jobject jSurface, jint w, jint h) {
    (void)cls;
    ANativeWindow *nw = jSurface ? ANativeWindow_fromSurface(env, jSurface) : NULL;
    pthread_mutex_lock(&g_lock);
    struct wl_popup *p = find_popup(popupId);
    if (!p || p->done_sent) {
        pthread_mutex_unlock(&g_lock);
        if (nw) ANativeWindow_release(nw);
        return JNI_FALSE;
    }
    struct wl_client *c = &g_clients[p->client_idx];
    if (p->nw != nw) {
        if (c->in_use) detach_sub_tree(c, surf_get(c, p->surf_id), 0);
        wlgpu_win_detach(p->gpu);
    }
    if (p->nw) ANativeWindow_release(p->nw);
    p->nw = nw;
    if (w > 0) p->phys_w = w;
    if (h > 0) p->phys_h = h;
    if (nw && c->in_use && !c->dead) {
        int had_held = p->has_held;
        if (had_held) {
            struct shm_buf *hb = p->held_buf;
            uint32_t hbid = p->held_buf_id;
            int32_t sx = p->held_sx, sy = p->held_sy, sw = p->held_sw, sh = p->held_sh;
            p->held_buf = NULL; p->held_buf_id = 0; p->has_held = 0;
            present_popup_buf(c, p->client_idx, p, hb, hbid, sx, sy, sw, sh);
            buf_unref(hb);
        }
        struct wl_surf *root = surf_get(c, p->surf_id);
        if (root) {
            flush_attached_subs(c, p->client_idx, root, 0);
            restack_and_sync_tree(c, root, 0);
            /* API 26-28 lacks ASurfaceControl's cached last_slot; nudge a repaint on re-attach. */
            if (!had_held && !p->gpu && root->c_bw > 0) send_popup_configure(c, p);
            if (root->committed_frame_cb && g_wins[p->win_idx].in_use) {
                queue_cb(CB_VSYNC, g_wins[p->win_idx].win_id, NULL, NULL);
            }
        }
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachPopupSurface(JNIEnv *env, jclass cls, jint popupId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_popup *p = find_popup(popupId);
    if (p) {
        struct wl_client *c = &g_clients[p->client_idx];
        if (c->in_use) detach_sub_tree(c, surf_get(c, p->surf_id), 0);
        wlgpu_win_detach(p->gpu);
        if (p->nw) { ANativeWindow_release(p->nw); p->nw = NULL; }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    int dismissed = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win) {
        dismissed = dismiss_win_grabbed_popups((int)(win - g_wins), -1);
        if (dismissed > 0) flush_or_wake(&g_clients[win->client_idx]);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return dismissed > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetFocus(JNIEnv *env, jclass cls, jint winId, jboolean focused) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        int f = focused ? 1 : 0;
        if (win->focused != f) {
            win->focused = f;
            struct wl_client *c = &g_clients[win->client_idx];
            if (c->in_use && !c->dead) {
                if (f) {
                    focus_win_keyboard(win);
                    if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, win->surf_id)) {
                        ptr_constraints_maybe_activate_for_surf(c, c->focused_ptr_surf);
                    }
                } else {
                    dismiss_win_grabbed_popups(wi, -1);
                    ptr_constraints_deactivate_root(c, win->surf_id, 1);
                    if (c->focused_kb_surf == win->surf_id) {
                        send_keyboard_leave(c, win->surf_id);
                        c->focused_kb_surf = 0;
                    }
                    tablet_leave_root(c, win->surf_id, 1);
                }
                if (win->configured) send_win_configure(win);
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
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
    if (win && win->in_use && win->nw) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            fire_tree_frames(c, surf_get(c, win->surf_id), (uint32_t)timeMs, 0);
            for (int i = 0; i < MAX_POPUPS; i++) {
                if (g_popups[i].in_use && g_popups[i].win_idx == wi && g_popups[i].nw && !g_popups[i].done_sent) {
                    fire_tree_frames(c, surf_get(c, g_popups[i].surf_id), (uint32_t)timeMs, 0);
                }
            }
            flush_or_wake(c);
        }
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
