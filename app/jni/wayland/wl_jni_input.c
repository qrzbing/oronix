#include "wlbridge_priv.h"
#include "oronix_wm_proto.h"

/* --- JNI exports: pointer, tablet, touch, keyboard & IME input --- */

int32_t to_fixed(jfloat px, int32_t scale120) {
    double s = scale120 > 0 ? (double)scale120 : 120.0;
    return (int32_t)((double)px * 120.0 / s * 256.0);
}

int32_t to_fixed_raw(double v) {
    if (!(v == v)) return 0;
    double f = v * 256.0;
    if (f >= (double)INT32_MAX - 0.5) return INT32_MAX;
    if (f <= (double)INT32_MIN + 0.5) return INT32_MIN;
    return (int32_t)(f >= 0.0 ? f + 0.5 : f - 0.5);
}

static int32_t to_fixed_delta(double vpx, int32_t scale120) {
    if (!(vpx == vpx)) return 0;
    double s = scale120 > 0 ? (double)scale120 : 120.0;
    double f = vpx * 120.0 / s * 256.0;
    if (f > 2147483647.0) return INT32_MAX;
    if (f < -2147483647.0) return -INT32_MAX;
    return (int32_t)(f >= 0.0 ? f + 0.5 : f - 0.5);
}

void surf_local_fixed(struct wl_client *c, struct wl_win *win, int popupId,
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

static void unmap_stream_fit(const struct wl_win *win, float *x, float *y) {
    if (!win || !win->stream_active || !win->stream_fit_active ||
        win->stream_fit_w <= 0 || win->stream_fit_h <= 0 ||
        win->stream_fit_src_w <= 0 || win->stream_fit_src_h <= 0) {
        return;
    }
    double ux = ((double)(*x) - (double)win->stream_fit_x) *
                (double)win->stream_fit_src_w / (double)win->stream_fit_w;
    double uy = ((double)(*y) - (double)win->stream_fit_y) *
                (double)win->stream_fit_src_h / (double)win->stream_fit_h;
    if (!(ux == ux) || ux < 0.0) ux = 0.0;
    else if (ux > (double)win->stream_fit_src_w) ux = (double)win->stream_fit_src_w;
    if (!(uy == uy) || uy < 0.0) uy = 0.0;
    else if (uy > (double)win->stream_fit_src_h) uy = (double)win->stream_fit_src_h;
    *x = (float)ux;
    *y = (float)uy;
}

static void dispatch_pointer_locked(struct wl_win *win, int popupId, int kind,
                             uint32_t timeMs, float x, float y, int arg) {
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    uint32_t root_sid = win->surf_id;
    int hit_pi = -1;

    if (kind == 5 || kind == 6) {
        /* Captured-mode button down/up without moving or warping the pointer position. */
        if (g_cursor.enabled && g_cursor.win_id == win->win_id &&
            g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
            cursor_switch_to_pointer_locked(win, c);
        }
        if (kind == 6 && !c->focused_ptr_surf) return;
        int entered = 0;
        if (kind == 5 &&
            (!c->focused_ptr_surf || find_win_idx_for_surf(c, c->focused_ptr_surf) != wi)) {
            ensure_pointer_enter(c, win->surf_id, 0, 0);
            entered = 1;
        }
        int sent_btn = send_ptr_button(c, timeMs, (uint32_t)arg, kind == 5 ? 1U : 0U);
        if (entered || sent_btn) {
            send_pointer_frame(c);
            flush_or_wake(c);
        }
        return;
    }

    struct wl_ptr_constraint *locked = (kind == 0 || kind == 1 || kind == 2)
                                       ? ptr_active_lock_for_win(c, wi) : NULL;
    if (locked) {
        uint8_t fit_used = 0;
        if (popupId == 0 && win->stream_active && win->stream_fit_active) {
            unmap_stream_fit(win, &x, &y);
            fit_used = 1;
        }
        if (g_cursor.enabled && g_cursor.win_id == win->win_id &&
            g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
            cursor_switch_to_pointer_locked(win, c);
        }
        if (kind == 0) {
            /* Locked pointer suppresses wl_pointer.motion; fallback non-captured moves still emit relative_motion. */
            if (c->ptr_view_valid && c->ptr_view_win_id == win->win_id &&
                c->ptr_view_popup_id == popupId && c->ptr_view_fit == fit_used) {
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
            c->ptr_view_fit = fit_used;
        } else {
            if (kind == 1) {
                c->ptr_view_valid = 1;
                c->ptr_view_x = x;
                c->ptr_view_y = y;
                c->ptr_view_win_id = win->win_id;
                c->ptr_view_popup_id = popupId;
                c->ptr_view_fit = fit_used;
            }
            if (send_ptr_button(c, timeMs, (uint32_t)arg, kind == 1 ? 1U : 0U)) {
                send_pointer_frame(c);
            }
        }
        flush_or_wake(c);
        return;
    }

    float rx = x, ry = y;
    uint8_t fit_used = 0;
    if (popupId > 0) {
        struct wl_popup *p = find_popup(popupId);
        if (!p || p->win_idx != wi || !p->mapped || p->done_sent) return;
        root_sid = p->surf_id;
        hit_pi = (int)(p - g_popups);
    } else if (kind == 0 || kind == 1 || kind == 2) {
        /* Hit-test popups in raw tile space before applying root-only stream aspect-fit unmapping. */
        int pi = find_popup_at(wi, x, y);
        if (pi < 0 && c->nptr_btns > 0 && c->ptr_grab_popup_id > 0) {
            struct wl_popup *gp = find_popup(c->ptr_grab_popup_id);
            if (gp && gp->win_idx == wi && gp->mapped && !gp->done_sent) {
                pi = (int)(gp - g_popups);
            }
        }
        if (pi >= 0) {
            hit_pi = pi;
            root_sid = g_popups[pi].surf_id;
            rx = x - (float)g_popups[pi].phys_x;
            ry = y - (float)g_popups[pi].phys_y;
        } else if (win->stream_active && win->stream_fit_active) {
            unmap_stream_fit(win, &x, &y);
            rx = x;
            ry = y;
            fit_used = 1;
        }
    }
    if (kind == 4) {
        if (popupId == 0 || (win->has_saved_ptr && win->saved_ptr_surf && surf_in_root(c, win->saved_ptr_surf, root_sid))) {
            win->has_saved_ptr = 0;
            win->saved_ptr_surf = 0;
        }
        int match = (popupId == 0)
                    ? (find_win_idx_for_surf(c, c->focused_ptr_surf) == wi)
                    : surf_in_root(c, c->focused_ptr_surf, root_sid);
        if (c->focused_ptr_surf && match) {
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
        if (kind == 0 && c->ptr_view_valid && c->ptr_view_win_id == win->win_id &&
            c->ptr_view_popup_id == popupId && c->ptr_view_fit == fit_used) {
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
                win->ptr_constr_inhibited = 0;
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
        win->last_ptr_x = (popupId > 0 && hit_pi >= 0) ? (x + (float)g_popups[hit_pi].phys_x) : x;
        win->last_ptr_y = (popupId > 0 && hit_pi >= 0) ? (y + (float)g_popups[hit_pi].phys_y) : y;
        win->has_last_ptr = 1;
        if (g_cursor.enabled && g_cursor.win_id == win->win_id) {
            if (g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                cursor_switch_to_pointer_locked(win, c);
            }
            if (conf) {
                cursor_sync_from_surf_fixed(c, target, fx, fy);
            } else {
                cursor_sync_from_disp_locked(win, win->last_ptr_x, win->last_ptr_y);
            }
        }
        c->ptr_fx = fx;
        c->ptr_fy = fy;
        c->ptr_pos_valid = 1;
        c->ptr_view_valid = 1;
        c->ptr_view_x = x;
        c->ptr_view_y = y;
        c->ptr_view_win_id = win->win_id;
        c->ptr_view_popup_id = popupId;
        c->ptr_view_fit = fit_used;
        if (kind == 0) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_POINTER) continue;
                struct msg_buf m = {.n = 0};
                mb_u32(&m, timeMs); mb_i32(&m, fx); mb_i32(&m, fy);
                wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
            }
            if ((dfx != 0 || dfy != 0) &&
                !(win->stream_active && win->ptr_lock_reported && !win->stream_ptr_locked)) {
                uint64_t tus = timeMs ? ((uint64_t)timeMs * 1000ULL) : now_us();
                send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
            }
        } else {
            if (!conf && kind == 1 && c->nptr_btns == 0) {
                c->ptr_grab_popup_id = (hit_pi >= 0 && g_popups[hit_pi].in_use)
                                       ? g_popups[hit_pi].popup_id : 0;
            }
            send_ptr_button(c, timeMs, (uint32_t)arg, kind == 1 ? 1U : 0U);
            if (c->nptr_btns == 0) c->ptr_grab_popup_id = 0;
        }
        send_pointer_frame(c);
        if (!conf) ptr_constraints_maybe_activate_for_surf(c, target);
    }
    flush_or_wake(c);
}

static void logical_to_win_disp_xy(const struct wl_win *win, float local_x, float local_y,
                                   float *out_x, float *out_y) {
    int32_t s120 = (win && win->scale120 > 0)
                   ? win->scale120
                   : (g_disp_scale120 > 0 ? g_disp_scale120 : 120);
    double px = (local_x == local_x) ? ((double)local_x * (double)s120 / 120.0) : 0.0;
    double py = (local_y == local_y) ? ((double)local_y * (double)s120 / 120.0) : 0.0;
    if (win && win->disp_w > 0 && win->phys_w > 0 && win->disp_w != win->phys_w) {
        px = px * (double)win->disp_w / (double)win->phys_w;
    }
    if (win && win->disp_h > 0 && win->phys_h > 0 && win->disp_h != win->phys_h) {
        py = py * (double)win->disp_h / (double)win->phys_h;
    }
    *out_x = (float)px;
    *out_y = (float)py;
}

static int client_has_obj_locked(const struct wl_client *c, uint8_t type) {
    if (!c || !c->in_use || c->dead) return 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type == type) return 1;
    }
    return 0;
}

void wl_input_route_pointer_logical_c(int win_id, int popup_id, int orwm_kind,
                                      uint32_t time_ms, float local_x, float local_y,
                                      int32_t arg) {
    struct cursor_fast_move_snap fast_move;
    int do_fast_move = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(win_id);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            int wi = (int)(win - g_wins);
            int pid = popup_id > 0 ? popup_id : 0;
            float px = 0.0f, py = 0.0f;
            logical_to_win_disp_xy(win, local_x, local_y, &px, &py);
            switch (orwm_kind) {
            case ORWM_PTR_MOTION:
                dispatch_pointer_locked(win, pid, 0, time_ms, px, py, 0);
                break;
            case ORWM_PTR_BTN_DOWN:
                dispatch_pointer_locked(win, pid, 1, time_ms, px, py, (int)arg);
                break;
            case ORWM_PTR_BTN_UP:
                dispatch_pointer_locked(win, pid, 2, time_ms, px, py, (int)arg);
                break;
            case ORWM_PTR_SCROLL_V:
                if (local_x >= 0.0f && local_y >= 0.0f &&
                    (!c->focused_ptr_surf || find_win_idx_for_surf(c, c->focused_ptr_surf) != wi)) {
                    dispatch_pointer_locked(win, pid, 0, time_ms, px, py, 0);
                }
                dispatch_pointer_locked(win, pid, 3, time_ms, (float)arg, 0.0f, 0);
                break;
            case ORWM_PTR_SCROLL_H:
                if (local_x >= 0.0f && local_y >= 0.0f &&
                    (!c->focused_ptr_surf || find_win_idx_for_surf(c, c->focused_ptr_surf) != wi)) {
                    dispatch_pointer_locked(win, pid, 0, time_ms, px, py, 0);
                }
                dispatch_pointer_locked(win, pid, 3, time_ms, 0.0f, (float)arg, 0);
                break;
            case ORWM_PTR_LEAVE:
                dispatch_pointer_locked(win, pid, 4, time_ms, 0.0f, 0.0f, 0);
                break;
            default:
                break;
            }
            if ((orwm_kind == ORWM_PTR_MOTION || orwm_kind == ORWM_PTR_BTN_DOWN ||
                 orwm_kind == ORWM_PTR_BTN_UP) &&
                g_cursor.enabled && g_cursor.win_id == win->win_id && g_cursor.needs_move) {
                do_fast_move = cursor_prepare_fast_move_locked(win, &fast_move);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (do_fast_move) cursor_exec_fast_move_unlocked(&fast_move);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointer(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                     jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)cls;
    /* kind: 0=motion, 1=down(arg=btn), 2=up(arg=btn), 3=axis(x=v,y=h), 4=leave, 5=rel_down, 6=rel_up */
    struct cursor_fast_move_snap fast_move;
    int do_fast_move = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            dispatch_pointer_locked(win, popupId, kind, (uint32_t)timeMs, x, y, arg);
            if ((kind == 0 || kind == 1 || kind == 2) &&
                g_cursor.enabled && g_cursor.win_id == win->win_id && g_cursor.needs_move) {
                do_fast_move = cursor_prepare_fast_move_locked(win, &fast_move);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (do_fast_move) cursor_exec_fast_move_unlocked(&fast_move);
    drain_cbs(env);
}

static void stream_ensure_ptr_for_lock_locked(struct wl_client *c, struct wl_win *win,
                                              struct wl_ptr_constraint *want) {
    uint32_t target = (want && want->surf_id) ? want->surf_id : win->surf_id;
    if (!target) return;
    if (c->focused_ptr_surf != target) {
        int32_t fx = 0, fy = 0;
        int32_t lw = 0, lh = 0;
        struct wl_surf *ws = surf_get(c, target);
        if (ws && surf_log_size(ws, &lw, &lh) && lw > 0 && lh > 0) {
            fx = lw * 128;
            fy = lh * 128;
        } else if (win->phys_w > 0 && win->phys_h > 0) {
            int32_t s120 = win_eff_scale120(c, win);
            lw = phys_to_log(win->phys_w, s120);
            lh = phys_to_log(win->phys_h, s120);
            if (lw > 0 && lh > 0) {
                fx = lw * 128;
                fy = lh * 128;
            }
        }
        if (want && want->has_region) ptr_constraint_clamp_pos(c, want, &fx, &fy);
        ensure_pointer_enter(c, target, fx, fy);
        send_pointer_frame(c);
    } else if (want && want->has_region && c->ptr_pos_valid) {
        int32_t fx = c->ptr_fx, fy = c->ptr_fy;
        ptr_constraint_clamp_pos(c, want, &fx, &fy);
        if (fx != c->ptr_fx || fy != c->ptr_fy) {
            ensure_pointer_at_locked(c, target, now_ms(), fx, fy);
        }
    }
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
            int wi = (int)(win - g_wins);
            if (win->stream_active && win->stream_ptr_locked && win->focused &&
                (!c->focused_ptr_surf || find_win_idx_for_surf(c, c->focused_ptr_surf) != wi)) {
                struct wl_ptr_constraint *want = ptr_wanted_lock_for_win(c, wi);
                stream_ensure_ptr_for_lock_locked(c, win, want);
                if (want) ptr_constraint_maybe_activate(c, want);
            }
            if (c->focused_ptr_surf) {
                /* Raw logical relative counts (1:1 for captured mouse, mm-normalized for captured touchpad):
                 * never attenuate by virtual-resolution ratio or HiDPI fractional scale. */
                int32_t dfx = to_fixed_raw((double)dx);
                int32_t dfy = to_fixed_raw((double)dy);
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

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSetPointerLock(
    JNIEnv *env, jclass cls, jint winId, jboolean locked) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win || !win->in_use) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->in_use || c->dead) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    invalidate_client_ptr_view_locked(c, win->win_id);
    if (locked) {
        if (!win->stream_active || win->stream_culled) {
            pthread_mutex_unlock(&g_lock);
            return;
        }
        win->stream_ptr_locked = 1;
        win->ptr_constr_inhibited = 0;
        struct wl_ptr_constraint *want = ptr_wanted_lock_for_win(c, wi);
        if (want && want->surf_id) {
            stream_ensure_ptr_for_lock_locked(c, win, want);
            if (win->focused) {
                ptr_constraint_maybe_activate(c, want);
            }
        }
        sync_client_ptr_locks(c);
        flush_or_wake(c);
    } else {
        win->stream_ptr_locked = 0;
        ptr_locks_deactivate_win(c, wi, 1, 1);
        sync_client_ptr_locks(c);
        flush_or_wake(c);
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use && (win->ptr_locked || win->ptr_constrained)) {
        has = JNI_TRUE;
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasPointerGestures(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        has = client_has_pointer_gestures(&g_clients[win->client_idx]) ? JNI_TRUE : JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeHasPointerPinch(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean has = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        has = client_has_pointer_pinch(&g_clients[win->client_idx]) ? JNI_TRUE : JNI_FALSE;
    }
    pthread_mutex_unlock(&g_lock);
    return has;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerGesture(
    JNIEnv *env, jclass cls, jint winId, jint popupId, jint kind, jint phase,
    jint timeMs, jint fingers, jfloat x, jfloat y, jfloat dx, jfloat dy,
    jfloat scale, jfloat rotation) {
    (void)cls;
    /* kind: 1=swipe, 2=pinch, 3=hold; phase: 0=begin, 1=update, 2=end, 3=cancel */
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (phase == 0) {
                if (ptr_active_lock_for_win(c, wi) == NULL &&
                    (kind == PTR_GESTURE_SWIPE || kind == PTR_GESTURE_PINCH || kind == PTR_GESTURE_HOLD)) {
                    uint32_t target = 0;
                    int ok = 1;
                    if (x >= 0.0f && y >= 0.0f) {
                        uint32_t root_sid = win->surf_id;
                        float rx = x, ry = y;
                        if (popupId > 0) {
                            struct wl_popup *p = find_popup(popupId);
                            if (!p || p->win_idx != wi || !p->mapped || p->done_sent) {
                                ok = 0;
                            } else {
                                root_sid = p->surf_id;
                            }
                        } else {
                            int pi = find_popup_at(wi, x, y);
                            if (pi >= 0) {
                                root_sid = g_popups[pi].surf_id;
                                rx = x - (float)g_popups[pi].phys_x;
                                ry = y - (float)g_popups[pi].phys_y;
                            }
                        }
                        if (ok) {
                            int32_t eff_s120 = win_eff_scale120(c, win);
                            struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
                            int32_t fx, fy;
                            if (conf) {
                                target = conf->surf_id;
                                surf_local_fixed(c, win, popupId, target, x, y, eff_s120, &fx, &fy);
                                ptr_constraint_clamp_pos(c, conf, &fx, &fy);
                            } else {
                                float vx = win_d2v_x(win, rx), vy = win_d2v_y(win, ry);
                                float ox = 0.0f, oy = 0.0f;
                                target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
                                fx = to_fixed(vx - ox, eff_s120);
                                fy = to_fixed(vy - oy, eff_s120);
                            }
                            ensure_pointer_at_locked(c, target, (uint32_t)timeMs, fx, fy);
                        }
                    } else if (c->focused_ptr_surf) {
                        target = c->focused_ptr_surf;
                    } else {
                        target = win->surf_id;
                        ensure_pointer_enter(c, target, 0, 0);
                        send_pointer_frame(c);
                    }
                    if (ok && target) {
                        uint32_t nf = fingers > 0 ? (uint32_t)fingers : 1U;
                        ptr_gesture_begin(c, (uint8_t)kind, target, (uint32_t)timeMs, nf);
                        flush_or_wake(c);
                    }
                }
            } else if (phase == 1) {
                int32_t eff_s120 = win_eff_scale120(c, win);
                int32_t dfx = to_fixed_delta(win_d2v_x(win, dx), eff_s120);
                int32_t dfy = to_fixed_delta(win_d2v_y(win, dy), eff_s120);
                int32_t fscale = to_fixed_raw((double)scale);
                int32_t frot = to_fixed_raw((double)rotation);
                ptr_gesture_update(c, (uint8_t)kind, (uint32_t)timeMs, dfx, dfy, fscale, frot);
                flush_or_wake(c);
            } else if (phase == 2 || phase == 3) {
                ptr_gesture_end(c, (uint8_t)kind, (uint32_t)timeMs, phase == 3 ? 1 : 0);
                flush_or_wake(c);
            }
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
Java_today_honkai_oronix_WaylandServer_nativeHasActiveTextInput(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    jboolean active = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            for (uint32_t i = 1; i < c->objs_hi; i++) {
                if (c->objs[i].type != OBJ_TEXT_INPUT || !c->objs[i].ptr) continue;
                struct wl_text_input *ti = (struct wl_text_input *)c->objs[i].ptr;
                if (ti->focused_surf == win->surf_id && ti->enabled) {
                    active = JNI_TRUE;
                    break;
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    return active;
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
    float disp_x = x, disp_y = y;
    if (kind == 0 || kind == 1) {
        uint32_t root_sid = win->surf_id;
        int hit_pi = -1;
        if (popupId > 0) {
            struct wl_popup *p = find_popup(popupId);
            if (!p || p->win_idx != wi || !p->mapped || p->done_sent) return;
            root_sid = p->surf_id;
            hit_pi = (int)(p - g_popups);
            disp_x = x + (float)p->phys_x;
            disp_y = y + (float)p->phys_y;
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
    } else if (popupId > 0) {
        struct wl_popup *p = find_popup(popupId);
        if (p && p->win_idx == wi) {
            disp_x = x + (float)p->phys_x;
            disp_y = y + (float)p->phys_y;
        }
    }

    uint32_t p_u16 = (kind == 1 || kind == 2) ? to_u16_norm(pressure) : 0U;
    uint32_t d_u16 = (kind == 0) ? to_u16_norm(distance) : 0U;
    int32_t tx = deg_to_fixed(tiltXDeg);
    int32_t ty = deg_to_fixed(tiltYDeg);

    uint32_t active_tool_id = 0;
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
                uint32_t prox_ser = next_serial();
                struct msg_buf pm = {.n = 0};
                mb_u32(&pm, prox_ser);
                mb_u32(&pm, t->tablet_id);
                mb_u32(&pm, target);
                wl_send_raw(c, t->tool_id, 6, pm.b, pm.n, -1); /* zwp_tablet_tool_v2.proximity_in */
                t->focused_surf = target;
                t->prox_in_serial = prox_ser;
                t->cursor_mode = WL_CURSOR_UNSET;
                t->cursor_surf_id = 0;
                t->cursor_hx = 0;
                t->cursor_hy = 0;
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

        if (!active_tool_id) active_tool_id = t->tool_id;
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
    if (active_tool_id && (kind == 0 || kind == 1 || kind == 2 || kind == 3) &&
        g_cursor.enabled && g_cursor.win_id == win->win_id) {
        cursor_sync_from_tablet_locked(win, c, active_tool_id, disp_x, disp_y);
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
    struct cursor_fast_move_snap fast_move;
    int do_fast_move = 0;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            dispatch_tablet_locked(win, popupId, kind, toolKind, (uint32_t)timeMs,
                                   x, y, pressure, distance, tiltXDeg, tiltYDeg, (uint32_t)buttons);
            if ((kind == 0 || kind == 1 || kind == 2 || kind == 3) &&
                g_cursor.enabled && g_cursor.win_id == win->win_id && g_cursor.needs_move) {
                do_fast_move = cursor_prepare_fast_move_locked(win, &fast_move);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (do_fast_move) cursor_exec_fast_move_unlocked(&fast_move);
    drain_cbs(env);
}

static int dispatch_touch_locked(struct wl_win *win, int popupId, int kind,
                                 uint32_t timeMs, int32_t pid, float x, float y) {
    /* kind: 0=down, 1=motion, 2=up, 3=frame, 4=cancel */
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    int32_t eff_s120 = win_eff_scale120(c, win);
    uint32_t target = win->surf_id;
    float lx_px = win_d2v_x(win, x), ly_px = win_d2v_y(win, y);
    int emit = 1;
    if (kind == 0) {
        uint32_t root_sid = win->surf_id;
        int hit_pi = -1;
        float base_x = 0.0f, base_y = 0.0f;
        if (popupId > 0) {
            struct wl_popup *p = find_popup(popupId);
            if (!p || p->win_idx != wi || !p->mapped || p->done_sent) {
                return 0;
            }
            root_sid = p->surf_id;
            hit_pi = (int)(p - g_popups);
        } else {
            /* Hit-test popups in raw tile space before applying root-only stream aspect-fit unmapping. */
            int pi = find_popup_at(wi, x, y);
            if (pi >= 0) {
                hit_pi = pi;
                root_sid = g_popups[pi].surf_id;
                base_x = (float)g_popups[pi].phys_x;
                base_y = (float)g_popups[pi].phys_y;
            } else {
                unmap_stream_fit(win, &x, &y);
            }
        }
        dismiss_win_grabbed_popups(wi, hit_pi);
        raise_popup_if_occluded(hit_pi);
        float ox = 0.0f, oy = 0.0f;
        float vx = win_d2v_x(win, x - base_x), vy = win_d2v_y(win, y - base_y);
        target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
        lx_px = vx - ox;
        ly_px = vy - oy;
        int slot = -1;
        for (int i = 0; i < MAX_TOUCH_PTS; i++) {
            if (win->touches[i].active && win->touches[i].pid == pid) {
                slot = i;
                break;
            }
            if (slot < 0 && !win->touches[i].active) slot = i;
        }
        if (slot >= 0) {
            win->touches[slot] = (struct touch_pt){
                .active = 1, .pid = pid, .surf_id = target,
                .ox = win_d2v_x(win, base_x) + ox, .oy = win_d2v_y(win, base_y) + oy,
                .popup_id = popupId,
                .on_popup = (popupId > 0 || hit_pi >= 0) ? 1U : 0U,
            };
        } else {
            emit = 0;
        }
    } else if (kind == 1) {
        emit = 0;
        for (int i = 0; i < MAX_TOUCH_PTS; i++) {
            if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                if (!win->touches[i].on_popup) unmap_stream_fit(win, &x, &y);
                lx_px = win_d2v_x(win, x) - win->touches[i].ox;
                ly_px = win_d2v_y(win, y) - win->touches[i].oy;
                emit = 1;
                break;
            }
        }
    } else if (kind == 2) {
        emit = 0;
        for (int i = 0; i < MAX_TOUCH_PTS; i++) {
            if (win->touches[i].active && win->touches[i].pid == pid && win->touches[i].popup_id == popupId) {
                win->touches[i].active = 0;
                emit = 1;
            }
        }
    } else if (kind == 4) {
        emit = 0;
        for (int i = 0; i < MAX_TOUCH_PTS; i++) {
            if (win->touches[i].active) {
                emit = 1;
                break;
            }
        }
        memset(win->touches, 0, sizeof(win->touches));
    }
    if (emit) {
        uint32_t ser = (kind == 0 || kind == 2) ? next_serial() : 0;
        int32_t fx = to_fixed(lx_px, eff_s120), fy = to_fixed(ly_px, eff_s120);
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            if (c->objs[i].type != OBJ_TOUCH) continue;
            struct msg_buf m = {.n = 0};
            if (kind == 0) {
                mb_u32(&m, ser); mb_u32(&m, timeMs); mb_u32(&m, target);
                mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                wl_send_raw(c, i, 0, m.b, m.n, -1);
            } else if (kind == 1) {
                mb_u32(&m, timeMs); mb_i32(&m, pid); mb_i32(&m, fx); mb_i32(&m, fy);
                wl_send_raw(c, i, 2, m.b, m.n, -1);
            } else if (kind == 2) {
                mb_u32(&m, ser); mb_u32(&m, timeMs); mb_i32(&m, pid);
                wl_send_raw(c, i, 1, m.b, m.n, -1);
            } else if (kind == 3) {
                wl_send_raw(c, i, 3, NULL, 0, -1);
            } else if (kind == 4) {
                wl_send_raw(c, i, 4, NULL, 0, -1);
            }
        }
        flush_or_wake(c);
    }
    return emit;
}

void wl_input_route_touch_logical_c(int win_id, int popup_id, int orwm_action,
                                    uint32_t time_ms, int32_t pid,
                                    float local_x, float local_y) {
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(win_id);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            int pop = popup_id > 0 ? popup_id : 0;
            float px = 0.0f, py = 0.0f;
            logical_to_win_disp_xy(win, local_x, local_y, &px, &py);
            if (client_has_obj_locked(c, OBJ_TOUCH)) {
                if (orwm_action == ORWM_TOUCH_DOWN || orwm_action == ORWM_TOUCH_PTR_DOWN) {
                    if (dispatch_touch_locked(win, pop, 0, time_ms, pid, px, py)) {
                        (void)dispatch_touch_locked(win, pop, 3, time_ms, 0, 0.0f, 0.0f);
                    }
                } else if (orwm_action == ORWM_TOUCH_MOVE) {
                    if (dispatch_touch_locked(win, pop, 1, time_ms, pid, px, py)) {
                        (void)dispatch_touch_locked(win, pop, 3, time_ms, 0, 0.0f, 0.0f);
                    }
                } else if (orwm_action == ORWM_TOUCH_UP || orwm_action == ORWM_TOUCH_PTR_UP) {
                    if (dispatch_touch_locked(win, pop, 2, time_ms, pid, px, py)) {
                        (void)dispatch_touch_locked(win, pop, 3, time_ms, 0, 0.0f, 0.0f);
                    }
                } else if (orwm_action == ORWM_TOUCH_CANCEL) {
                    (void)dispatch_touch_locked(win, pop, 4, time_ms, 0, 0.0f, 0.0f);
                }
            } else {
                /* Pointer-only client (e.g. Xwayland/Wine): emulate primary-finger click/drag. */
                if (orwm_action == ORWM_TOUCH_DOWN) {
                    if (!win->touches[0].active) {
                        win->touches[0] = (struct touch_pt){
                            .active = 1, .pid = pid, .popup_id = pop, .ox = px, .oy = py,
                        };
                        dispatch_pointer_locked(win, pop, 0, time_ms, px, py, 0);
                        dispatch_pointer_locked(win, pop, 1, time_ms, px, py, 0x110);
                    }
                } else if (orwm_action == ORWM_TOUCH_MOVE) {
                    if (win->touches[0].active && win->touches[0].pid == pid) {
                        win->touches[0].ox = px;
                        win->touches[0].oy = py;
                        dispatch_pointer_locked(win, win->touches[0].popup_id, 0, time_ms, px, py, 0);
                    }
                } else if (orwm_action == ORWM_TOUCH_UP || orwm_action == ORWM_TOUCH_CANCEL) {
                    if (win->touches[0].active &&
                        (orwm_action == ORWM_TOUCH_CANCEL || win->touches[0].pid == pid)) {
                        dispatch_pointer_locked(win, win->touches[0].popup_id, 2, time_ms,
                                                win->touches[0].ox, win->touches[0].oy, 0x110);
                        win->touches[0].active = 0;
                    }
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeTouch(JNIEnv *env, jclass cls, jint winId, jint popupId,
                                                   jint kind, jint timeMs, jint pid, jfloat x, jfloat y) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            (void)dispatch_touch_locked(win, (int)popupId, (int)kind, (uint32_t)timeMs, (int32_t)pid, x, y);
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

struct virt_mod_entry {
    uint32_t bit;
    uint32_t left_key;
    uint32_t right_key;
};

static const struct virt_mod_entry k_virt_mods[WL_VIRT_MOD_COUNT] = {
    { WL_VIRT_MOD_CTRL,  29U,  97U  },
    { WL_VIRT_MOD_SHIFT, 42U,  54U  },
    { WL_VIRT_MOD_ALT,   56U,  100U },
    { WL_VIRT_MOD_SUPER, 125U, 126U },
};

static int virt_mod_index_for_key(uint32_t key) {
    for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) {
        if (k_virt_mods[m].left_key == key || k_virt_mods[m].right_key == key) return m;
    }
    return -1;
}

static int client_has_phys_key(const struct wl_client *c, uint32_t key) {
    for (int i = 0; i < c->nkeys_down; i++) {
        if (c->keys_down[i] == key) return 1;
    }
    return 0;
}

static int client_has_any_phys_mod(const struct wl_client *c, int m) {
    return client_has_phys_key(c, k_virt_mods[m].left_key)
        || client_has_phys_key(c, k_virt_mods[m].right_key);
}

static void send_kb_modifiers(struct wl_client *c, uint32_t ser) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf mm = {.n = 0};
        mb_u32(&mm, ser); mb_u32(&mm, c->mods_depressed); mb_u32(&mm, 0);
        mb_u32(&mm, c->mods_locked); mb_u32(&mm, 0);
        wl_send_raw(c, i, 4, mm.b, mm.n, -1);
    }
}

static void send_kb_key(struct wl_client *c, uint32_t ser, uint32_t timeMs, uint32_t key, uint32_t state) {
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_KEYBOARD) continue;
        struct msg_buf km = {.n = 0};
        mb_u32(&km, ser); mb_u32(&km, timeMs);
        mb_u32(&km, key); mb_u32(&km, state);
        wl_send_raw(c, i, 3, km.b, km.n, -1);
    }
}

static int kb_temp_ctrl_begin_locked(struct wl_win *win, struct wl_client *c,
                                     uint32_t time_ms, uint32_t *out_saved_mods) {
    if (!win || !win->in_use || !win->focused || !c || !c->in_use || c->dead) return 0;
    if ((c->mods_depressed & WL_VIRT_MOD_CTRL) != 0U) return 0;
    if (client_has_any_phys_mod(c, 0) || c->virt_wire_keys[0] != 0U) return 0;
    focus_win_keyboard(win);
    if ((c->mods_depressed & WL_VIRT_MOD_CTRL) != 0U) return 0;
    uint32_t saved = c->mods_depressed;
    if (out_saved_mods) *out_saved_mods = saved;
    send_kb_key(c, next_serial(), time_ms, 29U /* KEY_LEFTCTRL */, 1U);
    c->mods_depressed = saved | WL_VIRT_MOD_CTRL;
    send_kb_modifiers(c, next_serial());
    return 1;
}

static void kb_temp_ctrl_end_locked(struct wl_client *c, uint32_t time_ms, uint32_t saved_mods) {
    if (!c || !c->in_use || c->dead) return;
    send_kb_key(c, next_serial(), time_ms, 29U /* KEY_LEFTCTRL */, 0U);
    c->mods_depressed = saved_mods;
    send_kb_modifiers(c, next_serial());
}

void wl_input_route_key_c(int win_id, uint32_t time_ms, int evdev_key, int state,
                          int mods_depressed, int mods_locked) {
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(win_id);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            focus_win_keyboard(win);
            uint32_t ser = next_serial();
            if (mods_depressed >= 0) {
                c->phys_mods_depressed = (uint32_t)mods_depressed;
            }
            uint32_t eff = c->phys_mods_depressed | c->virt_mods_depressed;
            uint32_t new_lock = mods_locked < 0 ? c->mods_locked : (uint32_t)mods_locked;
            if (c->mods_depressed != eff || c->mods_locked != new_lock) {
                c->mods_depressed = eff;
                c->mods_locked = new_lock;
                send_kb_modifiers(c, ser);
            }
            if (evdev_key > 0) {
                int emit_key = 1;
                uint32_t key = (uint32_t)evdev_key;
                int vmi = virt_mod_index_for_key(key);
                if (state) {
                    int found = 0;
                    for (int i = 0; i < c->nkeys_down; i++) {
                        if (c->keys_down[i] == key) { found = 1; break; }
                    }
                    if (!found && c->nkeys_down < (int)(sizeof(c->keys_down) / sizeof(c->keys_down[0]))) {
                        c->keys_down[c->nkeys_down++] = key;
                    }
                    if (vmi >= 0 && c->virt_wire_keys[vmi] == key) emit_key = 0;
                } else {
                    int idx = -1;
                    for (int i = 0; i < c->nkeys_down; i++) {
                        if (c->keys_down[i] == key) { idx = i; break; }
                    }
                    if (idx < 0) {
                        emit_key = 0; /* Drop orphaned UP (e.g. key held across focus loss) */
                    } else {
                        c->keys_down[idx] = c->keys_down[--c->nkeys_down];
                        if (vmi >= 0) {
                            if (c->virt_wire_keys[vmi] == key) {
                                emit_key = 0;
                            } else if ((c->virt_keys_down & k_virt_mods[vmi].bit) != 0U &&
                                       c->virt_wire_keys[vmi] == 0U &&
                                       !client_has_any_phys_mod(c, vmi)) {
                                c->virt_wire_keys[vmi] = key;
                                emit_key = 0;
                            }
                        }
                    }
                }
                if (emit_key) {
                    send_kb_key(c, ser, time_ms, key, state ? 1U : 0U);
                }
            }
            flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeKey(JNIEnv *env, jclass cls, jint winId,
                                                 jint timeMs, jint evdevKey, jint state,
                                                 jint modsDepressed, jint modsLocked) {
    (void)cls;
    wl_input_route_key_c((int)winId, (uint32_t)timeMs, (int)evdevKey, (int)state,
                         (int)modsDepressed, (int)modsLocked);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetVirtualModifiers(JNIEnv *env, jclass cls,
                                                                 jint winId, jint virtMask) {
    (void)cls;
    uint32_t new_virt = (uint32_t)virtMask & WL_VIRT_MOD_MASK;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (!win->focused) {
                if (new_virt == 0U && c->focused_kb_surf == 0U) {
                    c->virt_mods_depressed = 0U;
                    c->virt_keys_down = 0U;
                    memset(c->virt_wire_keys, 0, sizeof(c->virt_wire_keys));
                }
            } else {
                focus_win_keyboard(win);
                uint32_t tms = now_ms();
                uint32_t old_virt = c->virt_keys_down;
                for (int m = 0; m < WL_VIRT_MOD_COUNT; m++) {
                    uint32_t bit = k_virt_mods[m].bit;
                    int was_on = (old_virt & bit) != 0U;
                    int now_on = (new_virt & bit) != 0U;
                    if (!was_on && now_on) {
                        if (!client_has_any_phys_mod(c, m) && c->virt_wire_keys[m] == 0U) {
                            c->virt_wire_keys[m] = k_virt_mods[m].left_key;
                            send_kb_key(c, next_serial(), tms, k_virt_mods[m].left_key, 1U);
                        }
                    } else if (was_on && !now_on) {
                        uint32_t vk = c->virt_wire_keys[m];
                        c->virt_wire_keys[m] = 0U;
                        if (vk != 0U && !client_has_phys_key(c, vk)) {
                            send_kb_key(c, next_serial(), tms, vk, 0U);
                        }
                    }
                }
                c->virt_mods_depressed = new_virt;
                c->virt_keys_down = new_virt;
                uint32_t eff = c->phys_mods_depressed | c->virt_mods_depressed;
                if (eff != c->mods_depressed) {
                    c->mods_depressed = eff;
                    send_kb_modifiers(c, next_serial());
                }
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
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
            int sent = 0;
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
                        if (off < clen) {
                            if (ti->has_preedit) {
                                send_ti_str(c, i, 2, NULL, 0, 1, 0, 0); /* clear active preedit */
                                ti->has_preedit = 0;
                            }
                            wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                        }
                    }
                }
                if (plen > 0) {
                    size_t pl = utf8_clamp((const uint8_t *)pbuf, plen, 4000);
                    int32_t cur = preeditCursor;
                    if (cur < 0) cur = 0;
                    if ((size_t)cur > pl) cur = (int32_t)pl;
                    cur = (int32_t)utf8_floor_boundary((const uint8_t *)pbuf, pl, (size_t)cur);
                    send_ti_str(c, i, 2, (const uint8_t *)pbuf, pl, 1, cur, cur); /* preedit_string */
                    ti->has_preedit = 1;
                } else if (ti->has_preedit) {
                    send_ti_str(c, i, 2, NULL, 0, 1, 0, 0); /* clear active preedit */
                    ti->has_preedit = 0;
                }
                wl_send_raw(c, i, 5, &ti->serial, 4, -1); /* done */
                sent = 1;
                break;
            }
            if (sent) flush_or_wake(c);
        }
    }
    pthread_mutex_unlock(&g_lock);

    if (cbuf) (*env)->ReleaseByteArrayElements(env, jCommit, cbuf, JNI_ABORT);
    if (pbuf) (*env)->ReleaseByteArrayElements(env, jPreedit, pbuf, JNI_ABORT);
}

/* --- Frozen JNI contract: soft-cursor & virtual-pointer dispatch --- */

static void cursor_hit_test_locked(struct wl_win *win, struct wl_client *c, float x, float y,
                                   uint32_t *out_target, int32_t *out_fx, int32_t *out_fy) {
    int wi = (int)(win - g_wins);
    int32_t eff_s120 = win_eff_scale120(c, win);
    struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
    if (conf) {
        uint32_t target = conf->surf_id;
        int32_t fx = 0, fy = 0;
        surf_local_fixed(c, win, 0, target, x, y, eff_s120, &fx, &fy);
        ptr_constraint_clamp_pos(c, conf, &fx, &fy);
        *out_target = target;
        *out_fx = fx;
        *out_fy = fy;
        return;
    }
    uint32_t root_sid = win->surf_id;
    float rx = x, ry = y;
    int pi = find_popup_at(wi, x, y);
    if (pi < 0 && c->nptr_btns > 0 && c->ptr_grab_popup_id > 0) {
        struct wl_popup *gp = find_popup(c->ptr_grab_popup_id);
        if (gp && gp->win_idx == wi && gp->mapped && !gp->done_sent) {
            pi = (int)(gp - g_popups);
        }
    }
    if (pi >= 0) {
        root_sid = g_popups[pi].surf_id;
        rx = x - (float)g_popups[pi].phys_x;
        ry = y - (float)g_popups[pi].phys_y;
    }
    float vx = win_d2v_x(win, rx), vy = win_d2v_y(win, ry);
    float ox = 0.0f, oy = 0.0f;
    *out_target = hit_test_root(c, root_sid, eff_s120, vx, vy, &ox, &oy);
    *out_fx = to_fixed(vx - ox, eff_s120);
    *out_fy = to_fixed(vy - oy, eff_s120);
}

static void cursor_sync_pointer_for_wheel_locked(struct wl_win *win, struct wl_client *c, uint32_t time_ms) {
    int wi = (int)(win - g_wins);
    if (ptr_active_lock_for_win(c, wi) == NULL) {
        uint32_t target = 0;
        int32_t fx = 0, fy = 0;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
        if (target) {
            ensure_pointer_at_locked(c, target, time_ms, fx, fy);
        }
    } else if (!c->focused_ptr_surf) {
        uint32_t target = 0;
        int32_t fx = 0, fy = 0;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
        if (target) {
            ensure_pointer_enter(c, target, fx, fy);
            send_pointer_frame(c);
        }
    }
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetSoftCursor(JNIEnv *env, jclass cls,
                                                           jint winId, jboolean enabled) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    if (!enabled) {
        if (g_cursor.win_id != winId) {
            pthread_mutex_unlock(&g_lock);
            return;
        }
        struct wl_win *win = find_win(winId);
        if (win && win->in_use && win->client_idx >= 0 && win->client_idx < MAX_CLIENTS) {
            cursor_release_queued_dmabuf(&g_clients[win->client_idx]);
        }
        g_cursor.enabled = 0;
        g_cursor.win_id = 0;
        g_cursor.pos_init = 0;
        g_cursor.visible = 0;
        g_cursor.needs_sync = 0;
        g_cursor.needs_move = 0;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
        g_cursor.attached_nw = NULL;
        g_cursor.uploaded_kind = 0;
        g_cursor.uploaded_cidx = -1;
        g_cursor.uploaded_surf_id = 0;
        g_cursor.uploaded_ver = 0;
        defer_destroy_gpu_win(&g_cursor.gpu);
        pthread_mutex_unlock(&g_lock);
        return;
    }

    if (g_cursor.win_id != winId) {
        struct wl_win *old_win = (g_cursor.win_id > 0) ? find_win(g_cursor.win_id) : NULL;
        if (old_win && old_win->in_use && old_win->client_idx >= 0 && old_win->client_idx < MAX_CLIENTS) {
            cursor_release_queued_dmabuf(&g_clients[old_win->client_idx]);
        }
        struct wlgpu_win *old_gw = g_cursor.gpu;
        g_cursor.enabled = 1;
        g_cursor.win_id = winId;
        g_cursor.pos_init = 0;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
        g_cursor.attached_nw = NULL;
        g_cursor.uploaded_kind = 0;
        g_cursor.uploaded_cidx = -1;
        g_cursor.uploaded_surf_id = 0;
        g_cursor.uploaded_ver = 0;
        if (old_gw) {
            wlgpu_win_ref(old_gw);
            wlgpu_win_cancel_wait(old_gw);
            pthread_mutex_unlock(&g_lock);
            wlgpu_win_detach(old_gw);
            wlgpu_win_unref(old_gw);
            pthread_mutex_lock(&g_lock);
            if (!g_cursor.enabled || g_cursor.win_id != winId) {
                pthread_mutex_unlock(&g_lock);
                drain_cbs(env);
                return;
            }
        }
    } else {
        if (g_cursor.active_src == WL_CURSOR_SRC_TABLET && g_cursor.active_tool_id) {
            struct wl_win *cur_win = find_win(winId);
            if (cur_win && cur_win->in_use && cur_win->client_idx >= 0 && cur_win->client_idx < MAX_CLIENTS) {
                struct wl_client *cur_c = &g_clients[cur_win->client_idx];
                if (cur_c->in_use) {
                    struct srv_obj *so = srv_obj_get(cur_c, g_cursor.active_tool_id);
                    if (so && so->type == OBJ_TABLET_TOOL && so->tool &&
                        so->tool->cursor_surf_id && so->tool->cursor_surf_id != cur_c->cursor_surf_id) {
                        cursor_release_surf_dmabuf(cur_c, so->tool->cursor_surf_id);
                    }
                }
            }
        }
        g_cursor.enabled = 1;
        g_cursor.win_id = winId;
        g_cursor.active_src = WL_CURSOR_SRC_POINTER;
        g_cursor.active_tool_id = 0;
    }

    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        cursor_ensure_pos_locked(win);
        if (c->in_use && !c->dead && ptr_active_lock_for_win(c, wi) == NULL) {
            uint32_t target = 0;
            int32_t fx = 0, fy = 0;
            cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
            if (target) {
                uint32_t prev = c->focused_ptr_surf;
                ensure_pointer_enter(c, target, fx, fy);
                c->ptr_fx = fx;
                c->ptr_fy = fy;
                c->ptr_pos_valid = 1;
                if (prev != target) {
                    send_pointer_frame(c);
                    ptr_constraints_maybe_activate_for_surf(c, target);
                }
                flush_or_wake(c);
            }
        }
        if (c->in_use && !c->dead) {
            cursor_sync_client_surfaces_locked(c, win, 1, 0);
            flush_or_wake(c);
        }
        g_cursor.visible = cursor_compute_visible_locked(win, c);
    } else {
        g_cursor.visible = 0;
    }
    g_cursor.needs_sync = 1;
    wake_server();
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetTabletCursorMode(JNIEnv *env, jclass cls, jint mode) {
    (void)env; (void)cls;
    int m = (mode == WL_TABLET_CURSOR_RETICLE) ? WL_TABLET_CURSOR_RETICLE : WL_TABLET_CURSOR_AUTO;
    pthread_mutex_lock(&g_lock);
    if (g_cursor.tablet_cursor_mode != m) {
        g_cursor.tablet_cursor_mode = m;
        if (g_cursor.enabled && g_cursor.win_id > 0 &&
            g_cursor.active_src == WL_CURSOR_SRC_TABLET) {
            struct wl_win *win = find_win(g_cursor.win_id);
            if (win && win->in_use) {
                struct wl_client *c = &g_clients[win->client_idx];
                if (m == WL_TABLET_CURSOR_RETICLE) {
                    struct wl_tablet_tool *t = cursor_active_tablet_tool_locked(c);
                    if (t && t->cursor_surf_id && t->cursor_surf_id != c->cursor_surf_id) {
                        cursor_release_surf_dmabuf(c, t->cursor_surf_id);
                    }
                }
                g_cursor.visible = cursor_compute_visible_locked(win, c);
                g_cursor.needs_sync = 1;
                wake_server();
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerMoveDelta(JNIEnv *env, jclass cls,
                                                              jint winId, jint timeMs,
                                                              jfloat dxLog, jfloat dyLog) {
    (void)cls;
    if (!(dxLog == dxLog) || !(dyLog == dyLog)) return;
    if (dxLog == 0.0f && dyLog == 0.0f) return;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (!win || !win->in_use) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->in_use || c->dead) {
        pthread_mutex_unlock(&g_lock);
        return;
    }

    cursor_ensure_pos_locked(win);
    if (g_cursor.enabled && g_cursor.win_id == winId &&
        g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
        cursor_switch_to_pointer_locked(win, c);
    }

    if (ptr_active_lock_for_win(c, wi) != NULL) {
        if (g_cursor.enabled && g_cursor.win_id == winId) g_cursor.visible = 0;
        int32_t dfx = to_fixed_raw((double)dxLog);
        int32_t dfy = to_fixed_raw((double)dyLog);
        if (dfx != 0 || dfy != 0) {
            uint64_t tus = timeMs ? ((uint64_t)(uint32_t)timeMs * 1000ULL) : now_us();
            send_relative_motion(c, tus, dfx, dfy, dfx, dfy);
            send_pointer_frame(c);
            flush_or_wake(c);
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
        return;
    }

    int32_t raw_dfx = to_fixed_raw((double)dxLog);
    int32_t raw_dfy = to_fixed_raw((double)dyLog);
    int32_t eff_s120 = win_eff_scale120(c, win);
    double dx_virt = (double)dxLog * (double)eff_s120 / 120.0;
    double dy_virt = (double)dyLog * (double)eff_s120 / 120.0;
    double dx_disp = (win->phys_w > 0 && win->disp_w > 0)
                     ? (dx_virt * (double)win->disp_w / (double)win->phys_w) : dx_virt;
    double dy_disp = (win->phys_h > 0 && win->disp_h > 0)
                     ? (dy_virt * (double)win->disp_h / (double)win->phys_h) : dy_virt;

    float bw, bh;
    cursor_win_disp_bounds(win, &bw, &bh);
    float max_x = bw > 1.0f ? (bw - 1.0f) : 0.0f;
    float max_y = bh > 1.0f ? (bh - 1.0f) : 0.0f;
    g_cursor.x = clamp_f32((float)((double)g_cursor.x + dx_disp), 0.0f, max_x);
    g_cursor.y = clamp_f32((float)((double)g_cursor.y + dy_disp), 0.0f, max_y);

    struct wl_ptr_constraint *conf = ptr_active_confine_for_win(c, wi);
    uint32_t target = 0;
    int32_t fx = 0, fy = 0;
    if (conf) {
        target = conf->surf_id;
        surf_local_fixed(c, win, 0, target, g_cursor.x, g_cursor.y, eff_s120, &fx, &fy);
        ptr_constraint_clamp_pos(c, conf, &fx, &fy);
        cursor_sync_from_surf_fixed(c, target, fx, fy);
    } else {
        win->last_ptr_x = g_cursor.x;
        win->last_ptr_y = g_cursor.y;
        win->has_last_ptr = 1;
        g_cursor.pos_seq++;
        cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
    }

    ensure_pointer_enter(c, target, fx, fy);
    c->ptr_fx = fx;
    c->ptr_fy = fy;
    c->ptr_pos_valid = 1;
    c->ptr_view_valid = 0;
    for (uint32_t i = 1; i < c->objs_hi; i++) {
        if (c->objs[i].type != OBJ_POINTER) continue;
        struct msg_buf m = {.n = 0};
        mb_u32(&m, (uint32_t)timeMs);
        mb_i32(&m, fx);
        mb_i32(&m, fy);
        wl_send_raw(c, i, 2, m.b, m.n, -1); /* wl_pointer.motion */
    }
    if (raw_dfx != 0 || raw_dfy != 0) {
        uint64_t tus = timeMs ? ((uint64_t)(uint32_t)timeMs * 1000ULL) : now_us();
        send_relative_motion(c, tus, raw_dfx, raw_dfy, raw_dfx, raw_dfy);
    }
    send_pointer_frame(c);
    if (!conf) ptr_constraints_maybe_activate_for_surf(c, target);
    flush_or_wake(c);

    struct cursor_fast_move_snap fast_move;
    int do_fast_move = cursor_prepare_fast_move_locked(win, &fast_move);

    pthread_mutex_unlock(&g_lock);
    if (do_fast_move) cursor_exec_fast_move_unlocked(&fast_move);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerButtonAtCursor(JNIEnv *env, jclass cls,
                                                                   jint winId, jint timeMs,
                                                                   jint button, jboolean down) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            cursor_ensure_pos_locked(win);
            if (ptr_active_lock_for_win(c, wi) != NULL) {
                dispatch_pointer_locked(win, 0, down ? 5 : 6, (uint32_t)timeMs, 0.0f, 0.0f, (int)button);
            } else {
                dispatch_pointer_locked(win, 0, down ? 1 : 2, (uint32_t)timeMs,
                                        g_cursor.x, g_cursor.y, (int)button);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerAxisAtCursor(JNIEnv *env, jclass cls,
                                                                 jint winId, jint timeMs,
                                                                 jfloat vAxisLog, jfloat hAxisLog,
                                                                 jint axisFlags) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if ((axisFlags & 3) == 2) {
                if (c->focused_ptr_surf) {
                    dispatch_pointer_locked(win, 0, 3, (uint32_t)timeMs, vAxisLog, hAxisLog, (int)axisFlags);
                }
            } else if (vAxisLog == vAxisLog && hAxisLog == hAxisLog &&
                       vAxisLog > -1e6f && vAxisLog < 1e6f &&
                       hAxisLog > -1e6f && hAxisLog < 1e6f &&
                       ((int32_t)(vAxisLog * 256.0) != 0 || (int32_t)(hAxisLog * 256.0) != 0)) {
                cursor_ensure_pos_locked(win);
                if (g_cursor.enabled && g_cursor.win_id == winId &&
                    g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                    cursor_switch_to_pointer_locked(win, c);
                }
                cursor_sync_pointer_for_wheel_locked(win, c, (uint32_t)timeMs);
                if (c->focused_ptr_surf) {
                    dispatch_pointer_locked(win, 0, 3, (uint32_t)timeMs, vAxisLog, hAxisLog, (int)axisFlags);
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerCtrlWheelAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint timeMs, jint discreteSteps) {
    (void)cls;
    int32_t steps = (int32_t)discreteSteps;
    if (steps == 0) return;
    if (steps < -4) steps = -4;
    else if (steps > 4) steps = 4;

    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            cursor_ensure_pos_locked(win);
            if (g_cursor.enabled && g_cursor.win_id == winId &&
                g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                cursor_switch_to_pointer_locked(win, c);
            }
            cursor_sync_pointer_for_wheel_locked(win, c, (uint32_t)timeMs);
            if (c->focused_ptr_surf) {
                uint32_t saved_mods = 0;
                int injected = kb_temp_ctrl_begin_locked(win, c, (uint32_t)timeMs, &saved_mods);
                int32_t vfixed = steps * 15 * 256;
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type != OBJ_POINTER) continue;
                    if (c->objs[i].ver >= 5) {
                        uint32_t src = 0U; /* wl_pointer.axis_source.wheel */
                        wl_send_raw(c, i, 6, &src, 4, -1);
                        struct msg_buf dm = {.n = 0};
                        mb_u32(&dm, 0U);
                        mb_i32(&dm, steps);
                        wl_send_raw(c, i, 8, dm.b, dm.n, -1); /* wl_pointer.axis_discrete */
                    }
                    struct msg_buf am = {.n = 0};
                    mb_u32(&am, (uint32_t)timeMs);
                    mb_u32(&am, 0U);
                    mb_i32(&am, vfixed);
                    wl_send_raw(c, i, 4, am.b, am.n, -1); /* wl_pointer.axis */
                }
                send_pointer_frame(c);
                if (injected) {
                    kb_temp_ctrl_end_locked(c, (uint32_t)timeMs, saved_mods);
                }
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativePointerGestureAtCursor(
    JNIEnv *env, jclass cls, jint winId, jint kind, jint phase,
    jint timeMs, jint fingers, jfloat dxLog, jfloat dyLog,
    jfloat scale, jfloat rotation) {
    (void)cls;
    pthread_mutex_lock(&g_lock);
    struct wl_win *win = find_win(winId);
    if (win && win->in_use) {
        int wi = (int)(win - g_wins);
        struct wl_client *c = &g_clients[win->client_idx];
        if (c->in_use && !c->dead) {
            if (phase == 0) {
                if (ptr_active_lock_for_win(c, wi) == NULL &&
                    (kind == PTR_GESTURE_SWIPE || kind == PTR_GESTURE_PINCH || kind == PTR_GESTURE_HOLD)) {
                    cursor_ensure_pos_locked(win);
                    if (g_cursor.enabled && g_cursor.win_id == winId &&
                        g_cursor.active_src != WL_CURSOR_SRC_POINTER) {
                        cursor_switch_to_pointer_locked(win, c);
                    }
                    uint32_t target = 0;
                    int32_t fx = 0, fy = 0;
                    cursor_hit_test_locked(win, c, g_cursor.x, g_cursor.y, &target, &fx, &fy);
                    if (target) {
                        ensure_pointer_at_locked(c, target, (uint32_t)timeMs, fx, fy);
                        uint32_t nf = fingers > 0 ? (uint32_t)fingers : 1U;
                        ptr_gesture_begin(c, (uint8_t)kind, target, (uint32_t)timeMs, nf);
                        flush_or_wake(c);
                    }
                }
            } else if (phase == 1) {
                int32_t dfx = to_fixed_raw((double)dxLog);
                int32_t dfy = to_fixed_raw((double)dyLog);
                int32_t fscale = to_fixed_raw((double)scale);
                int32_t frot = to_fixed_raw((double)rotation);
                ptr_gesture_update(c, (uint8_t)kind, (uint32_t)timeMs, dfx, dfy, fscale, frot);
                flush_or_wake(c);
            } else if (phase == 2 || phase == 3) {
                ptr_gesture_end(c, (uint8_t)kind, (uint32_t)timeMs, phase == 3 ? 1 : 0);
                flush_or_wake(c);
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    drain_cbs(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGetSoftCursorPos(JNIEnv *env, jclass cls,
                                                              jint winId, jfloatArray outXY) {
    (void)cls;
    jfloat xy[2] = { -1.0f, -1.0f };
    jboolean vis = JNI_FALSE;
    pthread_mutex_lock(&g_lock);
    int active = (g_cursor.enabled && g_cursor.win_id == winId && g_cursor.pos_init);
    if (active) {
        xy[0] = g_cursor.x;
        xy[1] = g_cursor.y;
        if (g_cursor.visible) vis = JNI_TRUE;
    }
    pthread_mutex_unlock(&g_lock);
    if (outXY && (*env)->GetArrayLength(env, outXY) >= 2) {
        (*env)->SetFloatArrayRegion(env, outXY, 0, 2, xy);
    }
    return vis;
}
