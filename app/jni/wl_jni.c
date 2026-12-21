#include "wlbridge_priv.h"

/* --- JNI exports --- */

static int32_t to_fixed(jfloat px, int32_t scale120) {
    double s = scale120 > 0 ? (double)scale120 : 120.0;
    return (int32_t)((double)px * 120.0 / s * 256.0);
}

static int32_t to_fixed_delta(double vpx, int32_t scale120) {
    if (!(vpx == vpx)) return 0;
    double s = scale120 > 0 ? (double)scale120 : 120.0;
    double f = vpx * 120.0 / s * 256.0;
    if (f > 2147483647.0) return INT32_MAX;
    if (f < -2147483647.0) return -INT32_MAX;
    return (int32_t)(f >= 0.0 ? f + 0.5 : f - 0.5);
}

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

static void send_ptr_button(struct wl_client *c, uint32_t timeMs, uint32_t btn, uint32_t state) {
    uint32_t ser = next_serial();
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, ser); mb_u32(&m, timeMs);
        mb_u32(&m, btn); mb_u32(&m, state);
        wl_send_raw(c, i, 3, m.b, m.n, -1); /* wl_pointer.button */
    }
}

static void surf_local_fixed(struct wl_client *c, struct wl_win *win, int popupId,
                             uint32_t surf_id, float x, float y, int32_t eff_s120,
                             int32_t *out_fx, int32_t *out_fy) {
    struct surf_host h;
    float rx = x, ry = y;
    float ox = 0.0f, oy = 0.0f;
    struct wl_surf *s = surf_get(c, surf_id);
    if (s && find_surf_host(c, s, &h)) {
        if (popupId == 0 && h.root && h.root->popup_idx >= 0) {
            struct wl_popup *p = &g_popups[h.root->popup_idx];
            rx -= (float)p->phys_x;
            ry -= (float)p->phys_y;
        }
        double sc = eff_s120 > 0 ? (double)eff_s120 : 120.0;
        ox = (float)((double)h.ox * sc / 120.0);
        oy = (float)((double)h.oy * sc / 120.0);
    }
    *out_fx = to_fixed(win_d2v_x(win, rx) - ox, eff_s120);
    *out_fy = to_fixed(win_d2v_y(win, ry) - oy, eff_s120);
}

static void dispatch_pointer_locked(struct wl_win *win, int popupId, int kind,
                                    uint32_t timeMs, float x, float y, int arg) {
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    uint32_t root_sid = win->surf_id;
    int hit_pi = -1;
    float rx = x, ry = y;

    if (kind == 5 || kind == 6) {
        /* Captured-mode button down/up without moving or warping the pointer position. */
        if (!c->focused_ptr_surf) ensure_pointer_enter(c, win->surf_id, 0, 0);
        send_ptr_button(c, timeMs, (uint32_t)arg, kind == 5 ? 1U : 0U);
        send_pointer_frame(c);
        flush_or_wake(c);
        return;
    }

    struct wl_ptr_constraint *locked = (kind == 0 || kind == 1 || kind == 2)
                                       ? ptr_active_lock_for_win(c, wi) : NULL;
    if (locked) {
        if (kind == 0) {
            /* Locked pointer suppresses wl_pointer.motion; fallback non-captured moves still emit relative_motion. */
            if (c->ptr_view_valid && c->ptr_view_win_id == win->win_id && c->ptr_view_popup_id == popupId) {
                int32_t eff_s120 = win_eff_scale120(c, win);
                int32_t dfx = to_fixed_delta(win_d2v_x(win, x - c->ptr_view_x), eff_s120);
                int32_t dfy = to_fixed_delta(win_d2v_y(win, y - c->ptr_view_y), eff_s120);
                if (dfx != 0 || dfy != 0) {
                    uint64_t tus = timeMs ? ((uint64_t)timeMs * 1000ULL) : now_us();
                    send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
                    send_pointer_frame(c);
                }
            }
            c->ptr_view_valid = 1;
            c->ptr_view_x = x;
            c->ptr_view_y = y;
            c->ptr_view_win_id = win->win_id;
            c->ptr_view_popup_id = popupId;
        } else {
            send_ptr_button(c, timeMs, (uint32_t)arg, kind == 1 ? 1U : 0U);
            send_pointer_frame(c);
        }
        flush_or_wake(c);
        return;
    }

    if (popupId > 0) {
        struct wl_popup *p = find_popup(popupId);
        if (!p || p->win_idx != wi || !p->mapped || p->done_sent) return;
        root_sid = p->surf_id;
        hit_pi = (int)(p - g_popups);
    } else if (kind == 0 || kind == 1 || kind == 2) {
        int pi = find_popup_at(wi, x, y);
        if (pi >= 0) {
            hit_pi = pi;
            root_sid = g_popups[pi].surf_id;
            rx = x - (float)g_popups[pi].phys_x;
            ry = y - (float)g_popups[pi].phys_y;
        }
    }
    if (kind == 4) {
        if (c->focused_ptr_surf && surf_in_root(c, c->focused_ptr_surf, root_sid)) {
            send_pointer_leave(c, c->focused_ptr_surf);
            c->focused_ptr_surf = 0;
        }
    } else if (kind == 3) {
        /* arg & 3: 0=wheel, 1=finger scroll, 2=finger stop (bits 2/3 = vertical/horizontal axes) */
        int mode = arg & 3;
        int32_t vx = (int32_t)(x * 256.0), vy = (int32_t)(y * 256.0);
        if (mode == 2 ? (arg & 12) == 0 : (vx == 0 && vy == 0)) return;
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_POINTER) continue;
            if (mode == 1 && c->objs[i].ver >= 5) {
                uint32_t src = 1U; /* wl_pointer.axis_source.finger */
                wl_send_raw(c, i, 6, &src, 4, -1);
            }
            if (mode != 2) {
                if (vx != 0) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 0); mb_i32(&m, vx);
                    wl_send_raw(c, i, 4, m.b, m.n, -1);
                }
                if (vy != 0) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 1); mb_i32(&m, vy);
                    wl_send_raw(c, i, 4, m.b, m.n, -1);
                }
            } else if (c->objs[i].ver >= 5) {
                if (arg & 4) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 0);
                    wl_send_raw(c, i, 7, m.b, m.n, -1); /* wl_pointer.axis_stop */
                }
                if (arg & 8) {
                    struct msg_buf m = {.n = 0};
                    mb_u32(&m, timeMs); mb_u32(&m, 1);
                    wl_send_raw(c, i, 7, m.b, m.n, -1);
                }
            }
        }
        send_pointer_frame(c);
    } else {
        int32_t eff_s120 = win_eff_scale120(c, win);
        int32_t dfx = 0, dfy = 0;
        if (kind == 0 && c->ptr_view_valid && c->ptr_view_win_id == win->win_id && c->ptr_view_popup_id == popupId) {
            dfx = to_fixed_delta(win_d2v_x(win, x - c->ptr_view_x), eff_s120);
            dfy = to_fixed_delta(win_d2v_y(win, y - c->ptr_view_y), eff_s120);
        }
        struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
        uint32_t target;
        int32_t fx, fy;
        if (conf) {
            target = conf->surf_id;
            surf_local_fixed(c, win, popupId, target, x, y, eff_s120, &fx, &fy);
            ptr_constraint_clamp_pos(c, conf, &fx, &fy);
        } else {
            if (kind == 1) {
                dismiss_win_grabbed_popups(wi, hit_pi);
                raise_popup_if_occluded(hit_pi);
            }
            float vx = win_d2v_x(win, rx), vy = win_d2v_y(win, ry);
            float ox = 0.0f, oy = 0.0f;
            target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
            fx = to_fixed(vx - ox, eff_s120);
            fy = to_fixed(vy - oy, eff_s120);
        }
        ensure_pointer_enter(c, target, fx, fy);
        c->ptr_fx = fx;
        c->ptr_fy = fy;
        c->ptr_pos_valid = 1;
        c->ptr_view_valid = 1;
        c->ptr_view_x = x;
        c->ptr_view_y = y;
        c->ptr_view_win_id = win->win_id;
        c->ptr_view_popup_id = popupId;
        if (kind == 0) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_POINTER) continue;
                struct msg_buf m = {.n = 0};
                mb_u32(&m, timeMs); mb_i32(&m, fx); mb_i32(&m, fy);
                wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
            }
            if (dfx != 0 || dfy != 0) {
                uint64_t tus = timeMs ? ((uint64_t)timeMs * 1000ULL) : now_us();
                send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
            }
        } else {
            send_ptr_button(c, timeMs, (uint32_t)arg, kind == 1 ? 1U : 0U);
        }
        send_pointer_frame(c);
        if (!conf) ptr_constraints_maybe_activate_for_surf(c, target);
    }
    flush_or_wake(c);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointer(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                               jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)cls;
    /* kind: 0=motion, 1=down(arg=btn), 2=up(arg=btn), 3=axis(x=v,y=h), 4=leave, 5=rel_down, 6=rel_up */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            dispatch_pointer_locked(win, popupId, kind, (uint32_t)timeMs, x, y, arg);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerRelative(JNIEnv *env, jclass cls, jint winId,
                                                             jfloat dx, jfloat dy, jlong timeUs) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            c->ptr_view_valid = 0;
            if (c->focused_ptr_surf) {
                int32_t eff_s120 = win_eff_scale120(c, win);
                int32_t dfx = to_fixed_delta(win_d2v_x(win, dx), eff_s120);
                int32_t dfy = to_fixed_delta(win_d2v_y(win, dy), eff_s120);
                if (dfx != 0 || dfy != 0) {
                    uint64_t tus = timeUs > 0 ? (uint64_t)timeUs : now_us();
                    send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
                    send_pointer_frame(c);
                    flush_or_wake(c);
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerUnlock(JNIEnv *env, jclass cls, jint winId) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            ptr_constraints_unlock_win(c, wi, 1, 1);
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

static jboolean client_has_obj(jint winId, uint8_t type) {
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type == type) { has = JNI_TRUE; break; }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTouch(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return client_has_obj(winId, OBJ_TOUCH);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTextInput(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return client_has_obj(winId, OBJ_TEXT_INPUT);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasTablet(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        has = client_has_tablet(&g_clients[win->client_idx]) ? JNI_TRUE : JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

static uint32_t to_u16_norm(float v) {
    if (!(v > 0.0f)) return 0U;
    if (v >= 1.0f) return 65535U;
    return (uint32_t)(v * 65535.0f + 0.5f);
}

static int32_t deg_to_fixed(float deg) {
    if (!(deg == deg)) return 0;
    if (deg < -90.0f) deg = -90.0f;
    if (deg > 90.0f) deg = 90.0f;
    return (int32_t)(deg * 256.0f);
}

static void send_tablet_buttons(struct wl_client *c, struct wl_tablet_tool *t, uint32_t new_btns) {
    uint32_t nb = new_btns & 3U;
    uint32_t diff = nb ^ t->btns;
    if (!diff) return;
    static const uint32_t codes[2] = { 0x14bU, 0x14cU }; /* BTN_STYLUS, BTN_STYLUS2 */
    for (int b = 0; b < 2; b++) {
        uint32_t bit = 1U << b;
        if (!(diff & bit)) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, next_serial());
        mb_u32(&m, codes[b]);
        mb_u32(&m, (nb & bit) ? 1U : 0U);
        wl_send_raw(c, t->tool_id, 17, m.b, m.n, -1); /* zwp_tablet_tool_v2.button */
    }
    t->btns = nb;
}

static void dispatch_tablet_locked(struct wl_win *win, int popupId, int kind, int toolKind,
                                   uint32_t timeMs, float x, float y,
                                   float pressure, float distance,
                                   float tiltXDeg, float tiltYDeg, uint32_t btnMask) {
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->srv_objs) return;

    if (kind == 4 || kind == 5) {
        /* 4=proximity_out (matching toolKind or all if <0), 5=cancel (all tools) */
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (!so->id || so->type != OBJ_TABLET_TOOL || !so->tool || !so->tool->focused_surf) continue;
            if (kind == 4 && toolKind >= 0 && so->tool->tool_kind != (uint8_t)toolKind) continue;
            tablet_tool_leave(c, so->tool, timeMs, 1);
        }
        flush_or_wake(c);
        return;
    }

    uint8_t tk = toolKind == 1 ? 1U : 0U;
    /* Leave proximity on any other active tool type (e.g. pen <-> eraser switch) */
    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &c->srv_objs[i];
        if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
            so->tool->tool_kind != tk && so->tool->focused_surf) {
            tablet_tool_leave(c, so->tool, timeMs, 1);
        }
    }

    int32_t eff_s120 = win_eff_scale120(c, win);
    uint32_t target = 0;
    float base_x = 0.0f, base_y = 0.0f, ox = 0.0f, oy = 0.0f;
    float vx = 0.0f, vy = 0.0f;
    if (kind == 0 || kind == 1) {
        uint32_t root_sid = win->surf_id;
        int hit_pi = -1;
        if (popupId > 0) {
            struct wl_popup *p = find_popup(popupId);
            if (!p || p->win_idx != wi || !p->mapped || p->done_sent) return;
            root_sid = p->surf_id;
            hit_pi = (int)(p - g_popups);
        } else {
            int pi = find_popup_at(wi, x, y);
            if (pi >= 0) {
                hit_pi = pi;
                root_sid = g_popups[pi].surf_id;
                base_x = (float)g_popups[pi].phys_x;
                base_y = (float)g_popups[pi].phys_y;
            }
        }
        if (kind == 1) {
            dismiss_win_grabbed_popups(wi, hit_pi);
            raise_popup_if_occluded(hit_pi);
        }
        vx = win_d2v_x(win, x - base_x);
        vy = win_d2v_y(win, y - base_y);
        target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
    }

    uint32_t p_u16 = (kind == 1 || kind == 2) ? to_u16_norm(pressure) : 0U;
    uint32_t d_u16 = (kind == 0) ? to_u16_norm(distance) : 0U;
    int32_t tx = deg_to_fixed(tiltXDeg);
    int32_t ty = deg_to_fixed(tiltYDeg);

    for (int i = 0; i < MAX_SRV_OBJS; i++) {
        struct srv_obj *so = &c->srv_objs[i];
        if (!so->id || so->type != OBJ_TABLET_TOOL || !so->tool) continue;
        struct wl_tablet_tool *t = so->tool;
        if (t->tool_kind != tk) continue;
        if (!t->tablet_id || !srv_obj_get(c, t->tablet_id)) continue;

        float lx_px, ly_px;
        if (kind == 0 || kind == 1) {
            if (!target) continue;
            if (kind == 0 && t->tip_down) {
                wl_send_raw(c, t->tool_id, 9, NULL, 0, -1); /* defensive up */
                t->tip_down = 0;
                t->grab_surf = 0;
            }
            if (t->focused_surf != target) {
                if (t->focused_surf) tablet_tool_leave(c, t, timeMs, 1);
                struct msg_buf pm = {.n = 0};
                mb_u32(&pm, next_serial());
                mb_u32(&pm, t->tablet_id);
                mb_u32(&pm, target);
                wl_send_raw(c, t->tool_id, 6, pm.b, pm.n, -1); /* zwp_tablet_tool_v2.proximity_in */
                t->focused_surf = target;
            }
            lx_px = vx - ox;
            ly_px = vy - oy;
        } else {
            if (!t->tip_down || !t->grab_surf) continue;
            if (!surf_get(c, t->grab_surf)) {
                tablet_tool_leave(c, t, timeMs, 1);
                continue;
            }
            lx_px = win_d2v_x(win, x) - t->grab_ox;
            ly_px = win_d2v_y(win, y) - t->grab_oy;
        }

        int32_t fx = to_fixed(lx_px, eff_s120);
        int32_t fy = to_fixed(ly_px, eff_s120);
        {
            struct msg_buf mm = {.n = 0};
            mb_i32(&mm, fx); mb_i32(&mm, fy);
            wl_send_raw(c, t->tool_id, 10, mm.b, mm.n, -1); /* zwp_tablet_tool_v2.motion */
        }
        if (kind == 1 && !t->tip_down) {
            uint32_t ser = next_serial();
            wl_send_raw(c, t->tool_id, 8, &ser, 4, -1); /* zwp_tablet_tool_v2.down */
            t->tip_down = 1;
            t->grab_surf = target;
            t->grab_ox = win_d2v_x(win, base_x) + ox;
            t->grab_oy = win_d2v_y(win, base_y) + oy;
            t->grab_popup = popupId;
        }
        wl_send_raw(c, t->tool_id, 11, &p_u16, 4, -1); /* zwp_tablet_tool_v2.pressure */
        if (kind == 0 || kind == 1) {
            wl_send_raw(c, t->tool_id, 12, &d_u16, 4, -1); /* zwp_tablet_tool_v2.distance */
        }
        {
            struct msg_buf tm = {.n = 0};
            mb_i32(&tm, tx); mb_i32(&tm, ty);
            wl_send_raw(c, t->tool_id, 13, tm.b, tm.n, -1); /* zwp_tablet_tool_v2.tilt */
        }
        send_tablet_buttons(c, t, btnMask);
        if (kind == 3) {
            wl_send_raw(c, t->tool_id, 9, NULL, 0, -1); /* zwp_tablet_tool_v2.up */
            t->tip_down = 0;
            t->grab_surf = 0;
        }
        wl_send_raw(c, t->tool_id, 18, &timeMs, 4, -1); /* zwp_tablet_tool_v2.frame */
    }
    flush_or_wake(c);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeTablet(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                    jint kind, jint toolKind, jint timeMs,
                                                    jfloat x, jfloat y, jfloat pressure, jfloat distance,
                                                    jfloat tiltXDeg, jfloat tiltYDeg, jint buttons) {
    (void)cls;
    /* kind: 0=hover, 1=down, 2=move, 3=up, 4=proximity_out, 5=cancel */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            dispatch_tablet_locked(win, popupId, kind, toolKind, (uint32_t)timeMs,
                                   x, y, pressure, distance, tiltXDeg, tiltYDeg, (uint32_t)buttons);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeTouch(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                             jint kind, jint timeMs, jint pid, jfloat x, jfloat y) {
    (void)cls;
    /* kind: 0=down, 1=motion, 2=up, 3=frame, 4=cancel */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            int32_t eff_s120 = win_eff_scale120(c, win);
            uint32_t target = win->surf_id;
            float lx_px = win_d2v_x(win, x), ly_px = win_d2v_y(win, y);
            if (kind == 0) {
                uint32_t root_sid = win->surf_id;
                int hit_pi = -1;
                float base_x = 0.0f, base_y = 0.0f;
                if (popupId > 0) {
                    struct wl_popup *p = find_popup(popupId);
                    if (!p || p->win_idx != wi || !p->mapped || p->done_sent) {
                        pthread_mutex_unlock(&g_lock);
                        return;
                    }
                    root_sid = p->surf_id;
                    hit_pi = (int)(p - g_popups);
                } else {
                    int pi = find_popup_at(wi, x, y);
                    if (pi >= 0) {
                        hit_pi = pi;
                        root_sid = g_popups[pi].surf_id;
                        base_x = (float)g_popups[pi].phys_x;
                        base_y = (float)g_popups[pi].phys_y;
                    }
                }
                dismiss_win_grabbed_popups(wi, hit_pi);
                raise_popup_if_occluded(hit_pi);
                float ox = 0.0f, oy = 0.0f;
                float vx = win_d2v_x(win, x - base_x), vy = win_d2v_y(win, y - base_y);
                target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
                lx_px = vx - ox;
                ly_px = vy - oy;
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (!win->touches[i].active || win->touches[i].pid == pid) {
                        win->touches[i] = (struct touch_pt){
                            .active = 1, .pid = pid, .surf_id = target,
                            .ox = win_d2v_x(win, base_x) + ox, .oy = win_d2v_y(win, base_y) + oy,
                            .popup_id = popupId,
                        };
                        break;
                    }
                }
            } else if (kind == 1) {
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                        lx_px = win_d2v_x(win, x) - win->touches[i].ox;
                        ly_px = win_d2v_y(win, y) - win->touches[i].oy;
                        break;
                    }
                }
            } else if (kind == 2) {
                for (int i = 0; i < MAX_TOUCH_PTS; i++) {
                    if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                        win->touches[i].active = 0;
                    }
                }
            } else if (kind == 4) {
                memset(win->touches, 0, sizeof(win->touches));
            }
            uint32_t ser = (kind == 0 || kind == 2) ? next_serial() : 0;
            int32_t fx = to_fixed(lx_px, eff_s120), fy = to_fixed(ly_px, eff_s120);
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TOUCH) continue;
                struct msg_buf m = {.n = 0};
                if (kind == 0) {
                    mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs); mb_u32(&m, target);
                    mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                    wl_send_raw(c, i, 0, m.b, m.n, -1);
                } else if (kind == 1) {
                    mb_u32(&m, (uint32_t)timeMs); mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                    wl_send_raw(c, i, 2, m.b, m.n, -1);
                } else if (kind == 2) {
                    mb_u32(&m, ser); mb_u32(&m, (uint32_t)timeMs); mb_i32(&m, pid);
                    wl_send_raw(c, i, 1, m.b, m.n, -1);
                } else if (kind == 3) {
                    wl_send_raw(c, i, 3, NULL, 0, -1);
                } else if (kind == 4) {
                    wl_send_raw(c, i, 4, NULL, 0, -1);
                }
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeKey(JNIEnv *env, jclass cls, jint winId,
                                           jint timeMs, jint evdevKey, jint state,
                                           jint modsDepressed, jint modsLocked) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            focus_win_keyboard(win);
            uint32_t ser = next_serial();
            if (c->mods_depressed != (uint32_t)modsDepressed || c->mods_locked != (uint32_t)modsLocked) {
                c->mods_depressed = (uint32_t)modsDepressed;
                c->mods_locked = (uint32_t)modsLocked;
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_KEYBOARD) continue;
                    struct msg_buf mm = {.n = 0};
                    mb_u32(&mm, ser); mb_u32(&mm, c->mods_depressed); mb_u32(&mm, 0);
                    mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
                    wl_send_raw(c, i, 4, mm.b, mm.n, -1);
                }
            }
            if (evdevKey > 0) {
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_KEYBOARD) continue;
                    struct msg_buf km = {.n = 0};
                    mb_u32(&km, ser); mb_u32(&km, (uint32_t)timeMs);
                    mb_u32(&km, (uint32_t)evdevKey); mb_u32(&km, state ? 1U : 0U);
                    wl_send_raw(c, i, 3, km.b, km.n, -1);
                }
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(JNIEnv *env, jclass cls, jbyteArray jUtf8) {
    (void)cls;
    uint8_t *cp = NULL;
    size_t len = 0;
    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            len = (size_t)n > MAX_CLIP_BYTES ? MAX_CLIP_BYTES : (size_t)n;
            cp = malloc(len);
            if (!cp) return;
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cp);
        }
    }
    pthread_mutex_lock(&g_lock);
    if (!g_running) { pthread_mutex_unlock(&g_lock); free(cp); return; }
    cancel_client_selection_source();
    clip_read_abort();
    free(g_host_clip);
    g_host_clip = cp;
    g_host_clip_len = len;
    g_sel.gen = next_serial();
    g_host_clip_gen = g_sel.gen;
    if (len > 0) {
        g_sel.kind = 2;
        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
        for (int i = 0; i < g_sel.nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[i]);
    } else {
        g_sel.kind = 0;
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeImeUpdate(JNIEnv *env, jclass cls, jint winId,
                                                 jint delBefore, jint delAfter,
                                                 jbyteArray jCommit, jbyteArray jPreedit,
                                                 jint preeditCursor) {
    (void)cls;
    jbyte *cbuf = NULL, *pbuf = NULL;
    size_t clen = 0, plen = 0;
    if (jCommit) {
        jsize n = (*env)->GetArrayLength(env, jCommit);
        if (n > 0) { cbuf = (*env)->GetByteArrayElements(env, jCommit, NULL); clen = cbuf ? (size_t)n : 0; }
    }
    if (jPreedit) {
        jsize n = (*env)->GetArrayLength(env, jPreedit);
        if (n > 0) { pbuf = (*env)->GetByteArrayElements(env, jPreedit, NULL); plen = pbuf ? (size_t)n : 0; }
    }

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
                struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
                if (ti->focused_surf != win->surf_id || !ti->enabled) continue;
                if (delBefore > 0 || delAfter > 0) {
                    struct msg_buf dm = {.n = 0};
                    mb_u32(&dm, delBefore > 0 ? (uint32_t)delBefore : 0U);
                    mb_u32(&dm, delAfter > 0 ? (uint32_t)delAfter : 0U);
                    wl_send_raw(c, i, 4, dm.b, dm.n, -1); /* delete_surrounding_text */
                }
                if (clen > 0) {
                    size_t off = 0;
                    while (off < clen) {
                        size_t chunk = utf8_clamp((const uint8_t *)cbuf + off, clen - off, 4000);
                        send_ti_str(c, i, 3, (const uint8_t *)cbuf + off, chunk, 0, 0, 0); /* commit_string */
                        off += chunk;
                        if (off < clen) wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                    }
                }
                if (plen > 0) {
                    size_t pl = utf8_clamp((const uint8_t *)pbuf, plen, 4000);
                    int32_t cur = preeditCursor;
                    if (cur < 0) cur = 0;
                    if ((size_t)cur > pl) cur = (int32_t)pl;
                    cur = (int32_t)utf8_clamp((const uint8_t *)pbuf, pl, (size_t)cur);
                    send_ti_str(c, i, 2, (const uint8_t *)pbuf, pl, 1, cur, cur); /* preedit_string */
                }
                wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                break;
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);

    if (cbuf) (*env)->ReleaseByteArrayElements(env, jCommit, cbuf, JNI_ABORT);
    if (pbuf) (*env)->ReleaseByteArrayElements(env, jPreedit, pbuf, JNI_ABORT);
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

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndEnter(JNIEnv *env, jclass cls, jint winId,
                                                      jfloat x, jfloat y, jobjectArray jMimes) {
    (void)cls;
    char mimes[MAX_MIMES][MAX_MIME_LEN];
    const char *ptrs[MAX_MIMES];
    int nmimes = 0;
    if (jMimes) {
        jsize n = (*env)->GetArrayLength(env, jMimes);
        for (jsize i = 0; i < n && nmimes < MAX_MIMES; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!js) continue;
            const char *s = (*env)->GetStringUTFChars(env, js, NULL);
            if (s && s[0]) {
                int dup = 0;
                for (int k = 0; k < nmimes; k++) {
                    if (strcmp(mimes[k], s) == 0) { dup = 1; break; }
                }
                if (!dup) {
                    snprintf(mimes[nmimes], MAX_MIME_LEN, "%s", s);
                    ptrs[nmimes] = mimes[nmimes];
                    nmimes++;
                }
            }
            if (s) (*env)->ReleaseStringUTFChars(env, js, s);
            (*env)->DeleteLocalRef(env, js);
        }
    }

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    struct wl_client *c = (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS)
                          ? &g_clients[win->client_idx] : NULL;
    uint8_t dev_ver = 0;
    uint32_t dev_id = find_client_data_dev(c, &dev_ver);
    if (!win || !c || !dev_id) {
        dnd_hover_cancel(1);
        pthread_mutex_unlock(&g_lock);
        return JNI_FALSE;
    }

    dnd_hover_cancel(1);
    int wi = (int)(win - g_wins);
    dismiss_win_grabbed_popups(wi, -1);
    if (c->focused_ptr_surf) {
        send_pointer_leave(c, c->focused_ptr_surf);
        c->focused_ptr_surf = 0;
    }

    float vx = win_d2v_x(win, x), vy = win_d2v_y(win, y);
    float ox = 0.0f, oy = 0.0f;
    int32_t eff_s120 = win_eff_scale120(c, win);
    uint32_t target = hit_test_root(c, win->surf_id, eff_s120, vx, vy, &ox, &oy);
    int32_t fx = to_fixed(vx - ox, eff_s120);
    int32_t fy = to_fixed(vy - oy, eff_s120);
    uint32_t ser = 0;
    uint32_t oid = dnd_send_offer_and_enter(c, dev_id, dev_ver, target, fx, fy,
                                            ptrs, nmimes, 0, &ser);
    if (!oid) {
        flush_or_wake(c);
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
        return JNI_FALSE;
    }
    dnd_send_motion(c, dev_id, now_ms(), fx, fy);

    g_dnd.active = 1;
    g_dnd.win_idx = wi;
    g_dnd.win_id = win->win_id;
    g_dnd.client_idx = win->client_idx;
    g_dnd.target_surf = target;
    g_dnd.data_dev_id = dev_id;
    g_dnd.data_dev_ver = dev_ver;
    g_dnd.offer_id = oid;
    g_dnd.enter_serial = ser;
    g_dnd.nmimes = nmimes;
    for (int i = 0; i < nmimes; i++) snprintf(g_dnd.mimes[i], MAX_MIME_LEN, "%s", mimes[i]);
    g_dnd.accepted = 0;
    g_dnd.rejected = 0;
    g_dnd.received_during_hover = 0;
    g_dnd.accepted_mime[0] = '\0';
    g_dnd.client_dnd_actions = 0;
    g_dnd.selected_action = (dev_ver >= 3) ? 1U : 0U;
    g_dnd.ox_px = ox;
    g_dnd.oy_px = oy;
    g_dnd.last_fx = fx;
    g_dnd.last_fy = fy;
    flush_or_wake(c);
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndMotion(JNIEnv *env, jclass cls, jint winId,
                                                       jint timeMs, jfloat x, jfloat y) {
    (void)env; (void)cls;
    jboolean accepted = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    if (g_dnd.active && g_dnd.win_id == winId) {
        struct wl_win *win = find_win(winId);
        struct wl_client *c = (win && win->in_use && win->client_idx == g_dnd.client_idx)
                              ? &g_clients[g_dnd.client_idx] : NULL;
        struct wl_obj *dev = (c && c->in_use && !c->dead) ? obj_get(c, g_dnd.data_dev_id) : NULL;
        if (!win || !c || !dev || dev->type != OBJ_DATA_DEV || dev->aux) {
            dnd_hover_cancel(0);
        } else {
            float vx = win_d2v_x(win, x), vy = win_d2v_y(win, y);
            float ox = 0.0f, oy = 0.0f;
            int32_t eff_s120 = win_eff_scale120(c, win);
            uint32_t target = hit_test_root(c, win->surf_id, eff_s120, vx, vy, &ox, &oy);
            int32_t fx = to_fixed(vx - ox, eff_s120);
            int32_t fy = to_fixed(vy - oy, eff_s120);
            if (target != g_dnd.target_surf) {
                wl_send_raw(c, g_dnd.data_dev_id, 2, NULL, 0, -1); /* wl_data_device.leave */
                const char *ptrs[MAX_MIMES];
                for (int i = 0; i < g_dnd.nmimes; i++) ptrs[i] = g_dnd.mimes[i];
                uint32_t ser = 0;
                uint32_t oid = dnd_send_offer_and_enter(c, g_dnd.data_dev_id, dev->ver,
                                                        target, fx, fy,
                                                        ptrs, g_dnd.nmimes, 0, &ser);
                if (!oid) {
                    memset(&g_dnd, 0, sizeof(g_dnd));
                } else {
                    g_dnd.target_surf = target;
                    g_dnd.data_dev_ver = dev->ver;
                    g_dnd.offer_id = oid;
                    g_dnd.enter_serial = ser;
                    g_dnd.accepted = 0;
                    g_dnd.rejected = 0;
                    g_dnd.received_during_hover = 0;
                    g_dnd.accepted_mime[0] = '\0';
                    g_dnd.client_dnd_actions = 0;
                    g_dnd.selected_action = (dev->ver >= 3) ? 1U : 0U;
                    g_dnd.ox_px = ox;
                    g_dnd.oy_px = oy;
                    g_dnd.last_fx = fx;
                    g_dnd.last_fy = fy;
                }
            } else {
                dnd_send_motion(c, g_dnd.data_dev_id, (uint32_t)timeMs, fx, fy);
                g_dnd.ox_px = ox;
                g_dnd.oy_px = oy;
                g_dnd.last_fx = fx;
                g_dnd.last_fy = fy;
            }
            accepted = (g_dnd.active && g_dnd.accepted) ? JNI_TRUE : JNI_FALSE;
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
    return accepted;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndLeave(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    if (g_dnd.active && (winId <= 0 || g_dnd.win_id == winId)) {
        dnd_hover_cancel(1);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndDrop(JNIEnv *env, jclass cls, jint winId,
                                                     jfloat x, jfloat y,
                                                     jobjectArray jMimes,
                                                     jobjectArray jPayloads,
                                                     jobjectArray jFilePaths) {
    (void)cls;
    struct wl_dnd_entry items[MAX_MIMES];
    memset(items, 0, sizeof(items));
    int nitems = 0;

    if (jMimes) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = jPayloads ? (*env)->GetArrayLength(env, jPayloads) : 0;
        jsize nf = jFilePaths ? (*env)->GetArrayLength(env, jFilePaths) : 0;
        for (jsize i = 0; i < nm && nitems < MAX_MIMES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!jm) continue;
            const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
            char mtmp[MAX_MIME_LEN];
            mtmp[0] = '\0';
            if (ms && ms[0]) snprintf(mtmp, sizeof(mtmp), "%s", ms);
            if (ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
            (*env)->DeleteLocalRef(env, jm);
            if (!mtmp[0]) continue;

            int dup = 0;
            for (int k = 0; k < nitems; k++) {
                if (strcmp(items[k].mime, mtmp) == 0) { dup = 1; break; }
            }
            if (dup) continue;

            uint8_t *data = NULL;
            size_t len = 0;
            int empty_ok = 0;
            if (jPayloads && i < np) {
                jbyteArray jp = (jbyteArray)(*env)->GetObjectArrayElement(env, jPayloads, i);
                if (jp) {
                    jsize plen = (*env)->GetArrayLength(env, jp);
                    if (plen == 0) {
                        empty_ok = 1;
                    } else if (plen > 0) {
                        size_t clen = (size_t)plen > MAX_DND_MEM_BYTES ? MAX_DND_MEM_BYTES : (size_t)plen;
                        data = malloc(clen);
                        if (data) {
                            (*env)->GetByteArrayRegion(env, jp, 0, (jsize)clen, (jbyte *)data);
                            len = clen;
                        }
                    }
                    (*env)->DeleteLocalRef(env, jp);
                }
            }

            char *fpath = NULL;
            if (!data && jFilePaths && i < nf) {
                jstring jf = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
                if (jf) {
                    const char *fs = (*env)->GetStringUTFChars(env, jf, NULL);
                    if (fs && fs[0]) fpath = strdup(fs);
                    if (fs) (*env)->ReleaseStringUTFChars(env, jf, fs);
                    (*env)->DeleteLocalRef(env, jf);
                }
            }

            if (!data && !fpath && !empty_ok) continue;
            snprintf(items[nitems].mime, MAX_MIME_LEN, "%s", mtmp);
            items[nitems].data = data;
            items[nitems].len = len;
            items[nitems].file_path = fpath;
            nitems++;
        }
    }

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    struct wl_client *c = (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS)
                          ? &g_clients[win->client_idx] : NULL;
    uint8_t dev_ver = 0;
    uint32_t dev_id = find_client_data_dev(c, &dev_ver);
    if (!win || !c || !dev_id || nitems == 0) {
        if (g_dnd.active && g_dnd.win_id == winId) dnd_hover_cancel(1);
        pthread_mutex_unlock(&g_lock);
        for (int i = 0; i < nitems; i++) { free(items[i].data); free(items[i].file_path); }
        return JNI_FALSE;
    }

    int wi = (int)(win - g_wins);
    dismiss_win_grabbed_popups(wi, -1);
    float vx = win_d2v_x(win, x), vy = win_d2v_y(win, y);
    float ox = 0.0f, oy = 0.0f;
    int32_t eff_s120 = win_eff_scale120(c, win);
    uint32_t target = hit_test_root(c, win->surf_id, eff_s120, vx, vy, &ox, &oy);
    int32_t fx = to_fixed(vx - ox, eff_s120);
    int32_t fy = to_fixed(vy - oy, eff_s120);

    int use_fast = 0;
    struct srv_obj *hover_so = NULL;
    if (g_dnd.active && !g_dnd.received_during_hover &&
        g_dnd.win_id == win->win_id && g_dnd.client_idx == win->client_idx &&
        g_dnd.target_surf == target && g_dnd.data_dev_id == dev_id) {
        hover_so = srv_obj_get(c, g_dnd.offer_id);
        if (hover_so && hover_so->type == OBJ_DND_OFFER) {
            if (g_dnd.accepted && g_dnd.accepted_mime[0]) {
                for (int i = 0; i < nitems; i++) {
                    if (strcmp(items[i].mime, g_dnd.accepted_mime) == 0) { use_fast = 1; break; }
                }
            } else if (!g_dnd.rejected && g_dnd.nmimes == nitems) {
                int all_match = 1;
                for (int i = 0; i < nitems; i++) {
                    int found = 0;
                    for (int j = 0; j < g_dnd.nmimes; j++) {
                        if (strcmp(items[i].mime, g_dnd.mimes[j]) == 0) { found = 1; break; }
                    }
                    if (!found) { all_match = 0; break; }
                }
                use_fast = all_match;
            }
        }
    }

    uint32_t dnd_gen = next_serial();
    uint32_t oid = 0;
    if (use_fast) {
        oid = g_dnd.offer_id;
        hover_so->gen = dnd_gen;
        if (fx != g_dnd.last_fx || fy != g_dnd.last_fy) {
            dnd_send_motion(c, dev_id, now_ms(), fx, fy);
        }
        if (dev_ver >= 3 && g_dnd.selected_action != 1U) {
            uint32_t act = 1U;
            wl_send_raw(c, oid, 2, &act, 4, -1); /* wl_data_offer.action(COPY) */
        }
        memset(&g_dnd, 0, sizeof(g_dnd));
    } else {
        dnd_hover_cancel(1);
        if (c->focused_ptr_surf) {
            send_pointer_leave(c, c->focused_ptr_surf);
            c->focused_ptr_surf = 0;
        }
        const char *ptrs[MAX_MIMES];
        for (int i = 0; i < nitems; i++) ptrs[i] = items[i].mime;
        oid = dnd_send_offer_and_enter(c, dev_id, dev_ver, target, fx, fy,
                                       ptrs, nitems, dnd_gen, NULL);
        if (!oid) {
            flush_or_wake(c);
            pthread_mutex_unlock(&g_lock);
            drain_cbs(env);
            for (int i = 0; i < nitems; i++) { free(items[i].data); free(items[i].file_path); }
            return JNI_FALSE;
        }
        dnd_send_motion(c, dev_id, now_ms(), fx, fy);
    }

    struct wl_dnd_drop *slot = dnd_drop_alloc();
    slot->gen = dnd_gen;
    slot->client_idx = win->client_idx;
    slot->offer_id = oid;
    slot->nentries = nitems;
    memcpy(slot->entries, items, (size_t)nitems * sizeof(items[0]));

    win->last_dnd_drop_ms = now_ms();
    win->has_dnd_drop = 1;
    wl_send_raw(c, dev_id, 4, NULL, 0, -1); /* wl_data_device.drop */
    wl_send_raw(c, dev_id, 2, NULL, 0, -1); /* wl_data_device.leave */
    flush_or_wake(c);
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
    return JNI_TRUE;
}
