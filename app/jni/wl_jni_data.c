#include "wlbridge_priv.h"

/* --- JNI exports: host clipboard & drag-and-drop --- */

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
    clear_host_clip_files();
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
Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(JNIEnv *env, jclass cls, jstring jDir) {
    (void)cls;
    char dir[256];
    dir[0] = '\0';
    if (jDir) {
        const char *s = (*env)->GetStringUTFChars(env, jDir, NULL);
        if (s) {
            size_t slen = strlen(s);
            if (slen > 0 && slen < sizeof(dir)) {
                memcpy(dir, s, slen + 1);
            }
            (*env)->ReleaseStringUTFChars(env, jDir, s);
        }
    }
    size_t n = strlen(dir);
    while (n > 1 && dir[n - 1] == '/') dir[--n] = '\0';
    pthread_mutex_lock(&g_lock);
    memcpy(g_clip_dir, dir, sizeof(g_clip_dir));
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint gen = (jint)g_sel.gen;
    pthread_mutex_unlock(&g_lock);
    return gen;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
    JNIEnv *env, jclass cls, jint expectedGen, jbyteArray jUtf8,
    jobjectArray jMimes, jobjectArray jFilePaths) {
    (void)cls;
    uint8_t *cp = NULL;
    size_t len = 0;
    if (jUtf8) {
        jsize n = (*env)->GetArrayLength(env, jUtf8);
        if (n > 0) {
            len = (size_t)n > MAX_CLIP_BYTES ? MAX_CLIP_BYTES : (size_t)n;
            cp = malloc(len);
            if (!cp) return JNI_FALSE;
            (*env)->GetByteArrayRegion(env, jUtf8, 0, (jsize)len, (jbyte *)cp);
        }
    }

    struct wl_host_clip_file files[MAX_HOST_CLIP_FILES];
    memset(files, 0, sizeof(files));
    int nfiles = 0;
    if (jMimes && jFilePaths) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = (*env)->GetArrayLength(env, jFilePaths);
        jsize count = nm < np ? nm : np;
        for (jsize i = 0; i < count && nfiles < MAX_HOST_CLIP_FILES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            jstring jp = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
            if (jm && jp) {
                const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
                const char *ps = (*env)->GetStringUTFChars(env, jp, NULL);
                if (ms && ms[0] && ps && ps[0] &&
                    strlen(ms) < MAX_MIME_LEN && strlen(ps) < sizeof(files[0].path)) {
                    int dup = 0;
                    for (int k = 0; k < nfiles; k++) {
                        if (strcmp(files[k].mime, ms) == 0) { dup = 1; break; }
                    }
                    if (!dup) {
                        snprintf(files[nfiles].mime, MAX_MIME_LEN, "%s", ms);
                        snprintf(files[nfiles].path, sizeof(files[nfiles].path), "%s", ps);
                        nfiles++;
                    }
                }
                if (ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
                if (ps) (*env)->ReleaseStringUTFChars(env, jp, ps);
            }
            if (jm) (*env)->DeleteLocalRef(env, jm);
            if (jp) (*env)->DeleteLocalRef(env, jp);
        }
    }

    pthread_mutex_lock(&g_lock);
    if (!g_running || (expectedGen != 0 && (uint32_t)expectedGen != g_sel.gen)) {
        pthread_mutex_unlock(&g_lock);
        free(cp);
        return JNI_FALSE;
    }
    cancel_client_selection_source();
    clip_read_abort();
    free(g_host_clip);
    g_host_clip = cp;
    g_host_clip_len = len;
    clear_host_clip_files();
    for (int i = 0; i < nfiles; i++) {
        g_host_clip_files[i] = files[i];
    }
    g_nhost_clip_files = nfiles;
    g_sel.gen = next_serial();
    g_host_clip_gen = g_sel.gen;
    if (nfiles > 0 || len > 0) {
        g_sel.kind = 2;
        populate_host_sel_mimes();
    } else {
        g_sel.kind = 0;
        g_sel.nmimes = 0;
    }
    broadcast_selection_to_focused();
    pthread_mutex_unlock(&g_lock);
    return JNI_TRUE;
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
