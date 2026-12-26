#include "wlbridge_priv.h"

void dispatch_surface(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    struct wl_surf *s = (struct wl_surf *)o->ptr;
    if (op == 0) { /* destroy */
        ptr_constraints_on_surface_destroy(c, s->id);
        if (s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
        if (s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
        uint32_t restack_parent_id = 0;
        if (s->sub) {
            struct wl_sub *sub = s->sub;
            struct wl_surf *ps = surf_get(c, sub->parent_id);
            if (ps) {
                slist_remove(&ps->p_stack, s->id);
                slist_remove(&ps->c_stack, s->id);
                restack_parent_id = ps->id;
            }
            sub_mailbox_discard(c, sub, !c->dead);
            pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
            frame_cb_delete_list(c, sub->cached_frame_cbs, &sub->cached_frame_cb_n);
            sub->surf_id = 0;
            sub->parent_id = 0;
            s->sub = NULL;
            defer_destroy_gpu_win(&s->sub_layer);
        }
        for (int i = 0; i < s->p_stack.n; i++) {
            if (s->p_stack.ids[i] == s->id) continue;
            struct wl_surf *cs = surf_get(c, s->p_stack.ids[i]);
            if (cs && cs->sub) {
                cs->sub->parent_id = 0;
                sub_mailbox_discard(c, cs->sub, !c->dead);
                pres_discard_tree(c, cs, 0, 0);
                detach_sub_tree(c, cs, 0);
                defer_detach_gpu_win(cs->sub_layer);
            }
        }
        for (int i = 0; i < s->c_stack.n; i++) {
            if (s->c_stack.ids[i] == s->id) continue;
            struct wl_surf *cs = surf_get(c, s->c_stack.ids[i]);
            if (cs && cs->sub) {
                cs->sub->parent_id = 0;
                sub_mailbox_discard(c, cs->sub, !c->dead);
                pres_discard_tree(c, cs, 0, 0);
                detach_sub_tree(c, cs, 0);
                defer_detach_gpu_win(cs->sub_layer);
            }
        }
        if (c->focused_ptr_surf == s->id) {
            c->focused_ptr_surf = 0;
            c->ptr_pos_valid = 0;
            c->ptr_view_valid = 0;
        }
        tablet_leave_surface(c, s->id, !c->dead);
        dnd_on_surface_destroy(cidx, s->id, !c->dead);
        cursor_on_surface_destroy(c, s);
        pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
        frame_cb_delete_list(c, s->pending_frame_cbs, &s->pending_frame_cb_n);
        frame_cb_delete_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n);
        free(s->p_stack.ids);
        free(s->c_stack.ids);
        buf_unref(s->pending_buf);
        free(s);
        obj_del(c, oid, 1);
        if (restack_parent_id) {
            struct wl_surf *ps = surf_get(c, restack_parent_id);
            if (ps) {
                struct surf_host h;
                if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
            }
        }
    } else if (op == 1) { /* attach(buf, x, y) */
        uint32_t bid = rd_u32(r);
        int32_t ax = rd_i32(r), ay = rd_i32(r);
        if (!r->ok) return;
        if (o->ver < 5) {
            s->p_off_x = ax;
            s->p_off_y = ay;
        } else if (ax != 0 || ay != 0) {
            s->p_off_x += ax;
            s->p_off_y += ay;
        }
        buf_unref(s->pending_buf);
        s->pending_buf = NULL;
        s->pending_buf_id = 0;
        s->has_pending_buf = 1;
        if (bid != 0) {
            struct wl_obj *bo = obj_get(c, bid);
            if (bo && bo->type == OBJ_BUFFER && bo->ptr) {
                s->pending_buf = (struct shm_buf *)bo->ptr;
                s->pending_buf->refs++;
                s->pending_buf_id = bid;
            }
        }
    } else if (op == 3) { /* frame(cb) */
        uint32_t cb = rd_u32(r);
        if (r->ok && cb) frame_cb_push(c, s->pending_frame_cbs, &s->pending_frame_cb_n, cb);
    } else if (op == 4) { /* set_opaque_region(region?) */
        uint32_t rid = rd_u32(r);
        if (!r->ok) return;
        s->has_pending_opaque = 1;
        if (rid == 0) {
            memset(&s->p_opaque_reg, 0, sizeof(s->p_opaque_reg));
            s->p_opaque_reg.empty = 1;
        } else {
            struct wl_obj *ro = obj_get(c, rid);
            if (ro && ro->type == OBJ_REGION && ro->ptr) {
                s->p_opaque_reg = *(struct wl_region *)ro->ptr;
            } else {
                memset(&s->p_opaque_reg, 0, sizeof(s->p_opaque_reg));
                s->p_opaque_reg.empty = 1;
            }
        }
    } else if (op == 5) { /* set_input_region(region?) */
        uint32_t rid = rd_u32(r);
        if (!r->ok) return;
        s->has_pending_input = 1;
        if (rid == 0) {
            s->p_input_empty = 0;
        } else {
            struct wl_obj *ro = obj_get(c, rid);
            s->p_input_empty = (ro && ro->type == OBJ_REGION && ro->ptr &&
                                ((struct wl_region *)ro->ptr)->empty) ? 1 : 0;
        }
    } else if (op == 6) { /* commit */
        if (s->sub && sub_is_eff_sync(c, s)) {
            struct wl_sub *sub = s->sub;
            if (s->has_pending_src) {
                sub->ch_sx = s->p_sx; sub->ch_sy = s->p_sy; sub->ch_sw = s->p_sw; sub->ch_sh = s->p_sh;
                sub->has_cached_src = 1; s->has_pending_src = 0;
            }
            if (s->has_pending_dst) {
                sub->ch_dw = s->p_dw; sub->ch_dh = s->p_dh;
                sub->has_cached_dst = 1; s->has_pending_dst = 0;
            }
            if (s->has_pending_scale) {
                sub->ch_scale = s->p_scale; sub->has_cached_scale = 1; s->has_pending_scale = 0;
            }
            if (s->has_pending_input) {
                sub->ch_input_empty = s->p_input_empty; sub->has_cached_input = 1; s->has_pending_input = 0;
            }
            if (s->has_pending_opaque) {
                sub->ch_opaque_reg = s->p_opaque_reg; sub->has_cached_opaque = 1; s->has_pending_opaque = 0;
            }
            int had_buf = s->has_pending_buf;
            struct shm_buf *pbuf = s->pending_buf;
            if (s->has_pending_buf) {
                if (sub->has_cached_buf) {
                    release_buf_if_live(c, sub->cached_buf_id, sub->cached_buf);
                    buf_unref(sub->cached_buf);
                }
                sub->cached_buf = s->pending_buf;
                sub->cached_buf_id = s->pending_buf_id;
                sub->has_cached_buf = 1;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
            }
            if (s->pending_frame_cb_n > 0) {
                frame_cb_append_list(c, sub->cached_frame_cbs, &sub->cached_frame_cb_n,
                                     s->pending_frame_cbs, &s->pending_frame_cb_n);
            }
            if (had_buf) {
                if (pbuf == NULL) {
                    pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
                    pres_discard_list(c, s->p_pres_fb, &s->p_pres_n);
                } else if (s->p_pres_n > 0) {
                    pres_move_list(c, sub->cached_pres_fb, &sub->cached_pres_n, s->p_pres_fb, &s->p_pres_n);
                } else {
                    pres_discard_list(c, sub->cached_pres_fb, &sub->cached_pres_n);
                }
            } else if (s->p_pres_n > 0) {
                pres_move_list(c, sub->cached_pres_fb, &sub->cached_pres_n, s->p_pres_fb, &s->p_pres_n);
            }
            sub->has_cached = 1;
            sub->has_sync_cached = 1;
            return;
        }

        if (s->has_pending_src) {
            s->c_sx = s->p_sx; s->c_sy = s->p_sy; s->c_sw = s->p_sw; s->c_sh = s->p_sh;
            s->has_pending_src = 0;
        }
        int dst_changed = 0;
        if (s->has_pending_dst) {
            s->c_dw = s->p_dw; s->c_dh = s->p_dh; s->has_pending_dst = 0; dst_changed = 1;
        }
        if (s->has_pending_scale) {
            s->scale = s->p_scale; s->has_pending_scale = 0; dst_changed = 1;
        }
        if (s->has_pending_input) {
            s->c_input_empty = s->p_input_empty; s->has_pending_input = 0;
        }
        if (s->has_pending_opaque) {
            s->c_opaque_reg = s->p_opaque_reg; s->has_pending_opaque = 0;
        }
        int32_t off_x = s->p_off_x, off_y = s->p_off_y;
        s->p_off_x = 0; s->p_off_y = 0;
        int geom_changed = 0;
        if (s->has_pending_geom) {
            if (s->c_gx != s->p_gx || s->c_gy != s->p_gy) geom_changed = 1;
            s->c_gx = s->p_gx; s->c_gy = s->p_gy; s->c_gw = s->p_gw; s->c_gh = s->p_gh;
            s->has_pending_geom = 0;
        }
        ptr_constraints_on_surface_commit(c, s->id);

        if (s->win_idx >= 0) {
            int snap_wi = s->win_idx;
            uint32_t snap_sid = s->id;
            struct wl_win *w = &g_wins[snap_wi];
            int snap_wid = w->win_id;
            if (!w->mapped) {
                w->mapped = 1;
                if (w->nw && w->phys_w > 0 && w->phys_h > 0) {
                    if (!w->configured) send_frac_scale(c, s);
                    send_win_configure(w);
                } else {
                    queue_cb(CB_OPEN, w->win_id, w->title[0] ? w->title : "Linux", w->app_id);
                    if (w->parent_win_id > 0) {
                        queue_cb_ints(CB_PARENT, w->win_id, w->parent_win_id, 0, 0, 0, 0);
                    }
                    queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
                    if (w->deco_bound) {
                        queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                                      (int32_t)w->deco_client_req, (int32_t)win_negotiate_deco_mode(w), 0, 0);
                    }
                    if (w->min_w > 0 || w->min_h > 0 || w->max_w > 0 || w->max_h > 0) {
                        queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                                      w->min_w, w->min_h, w->max_w, w->max_h, 0);
                    }
                }
            }
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int presented = 0;
            int need_pres_vsync = 0;
            if (s->has_pending_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL;
                s->pending_buf_id = 0;
                s->has_pending_buf = 0;

                int deferred = 0;
                if (pbuf) { s->c_bw = pbuf->w; s->c_bh = pbuf->h; }
                else { s->c_bw = s->c_bh = 0; }
                if (pbuf && w->nw) {
                    if (pbuf->is_dmabuf) {
                        if (w->mb_buf) {
                            /* 1-slot Mailbox coalescing hot path: 100% inside g_lock, zero unlock overhead. */
                            uint32_t ts = w->mb_ts_ms;
                            win_mailbox_discard(c, w, 1);
                            w->mb_buf = pbuf;
                            w->mb_buf->refs++;
                            w->mb_buf_id = pbuf_id;
                            w->mb_sx = s->c_sx; w->mb_sy = s->c_sy;
                            w->mb_sw = s->c_sw; w->mb_sh = s->c_sh;
                            w->mb_ts_ms = ts;
                            if (pn > 0) {
                                if (win_can_present_vsync(w)) {
                                    pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                }
                            }
                            deferred = 1;
                        } else {
                            int had_gpu = (w->gpu != NULL);
                            uint32_t snap_geom = w->geom_gen;
                            uint32_t snap_attach_seq = w->attach_seq;
                            int32_t dx, dy, dw, dh;
                            win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                            int32_t sx = s->c_sx, sy = s->c_sy, sw = s->c_sw, sh = s->c_sh;
                            int surf_opaque = surf_is_fully_opaque(s);
                            int eff_opaque = (buf_format_is_opaque(pbuf) || surf_opaque) ? 1 : 0;
                            /* Allow 3 busy slots (1 on-screen cur_slot + 2 pipelined tx) out of GPU_SLOTS=4
                             * for both paced and uncapped commits, matching wl_subsurface.c and avoiding
                             * post-composition on_tx_complete bubbles at 120/144 Hz. */
                            struct dmabuf_present_req req = {
                                .c = c, .cidx = cidx, .layer = &w->gpu, .nw = w->nw,
                                .buf = pbuf, .buf_id = pbuf_id,
                                .dx = dx, .dy = dy, .dw = dw, .dh = dh,
                                .z_order = DMABUF_BASE_Z, .hz = win_target_refresh_hz(w),
                                .opaque_override = surf_opaque,
                                .sx = sx, .sy = sy, .sw = sw, .sh = sh,
                                .nonblock = 1, .max_busy = 3,
                                .ext_vsync = w->external_vsync, .ext_vsync_armed = w->ext_vsync_armed,
                                .stream_culled = (w->stream_active && w->stream_culled) ? 1 : 0,
                                .flush_on_release = 0, .skip_release_on_busy = 1,
                                .live_win_idx = snap_wi, .live_popup_idx = -1, .live_id = snap_wid,
                            };
                            int rc = present_dmabuf_unlocked(&req);
                            deferred = req.out_released;

                            w = &g_wins[snap_wi];
                            int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_wid);
                            int same_attach = (win_live && w->attach_seq == snap_attach_seq);
                            if (rc == 1) {
                                s = win_live ? surf_get(c, snap_sid) : NULL;
                                if (win_live && s && w->nw && same_attach) {
                                    win_log_first_frame_locked(w, pbuf, eff_opaque);
                                    wl_hud_record_frame(w, 0, WL_HUD_MODE_DMABUF);
                                    presented = 1;
                                    if (win_can_present_vsync(w)) {
                                        if (pn > 0) {
                                            pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                        } else {
                                            pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                        }
                                        if (s->c_pres_n > 0) need_pres_vsync = 1;
                                    } else {
                                        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                        pres_discard_list(c, pfb, &pn);
                                    }
                                    if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                        s->stack_dirty = 1;
                                    }
                                    if (w->geom_gen != snap_geom) {
                                        w->needs_resync = 1;
                                    }
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                    if (win_live && w->geom_gen != snap_geom && w->nw) {
                                        w->needs_resync = 1;
                                    }
                                }
                            } else if (rc == WLGPU_PRESENT_BUSY) {
                                if (win_live && w->nw && same_attach) {
                                    win_mailbox_discard(c, w, 1);
                                    w->mb_buf = pbuf;
                                    w->mb_buf->refs++;
                                    w->mb_buf_id = pbuf_id;
                                    w->mb_sx = sx; w->mb_sy = sy;
                                    w->mb_sw = sw; w->mb_sh = sh;
                                    w->mb_ts_ms = now_ms();
                                    if (pn > 0) {
                                        if (win_can_present_vsync(w)) {
                                            pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                                        } else {
                                            pres_discard_list(c, pfb, &pn);
                                        }
                                    }
                                    deferred = 1;
                                } else {
                                    pres_discard_list(c, pfb, &pn);
                                }
                            } else {
                                pres_discard_list(c, pfb, &pn);
                                if (rc == WLGPU_PRESENT_ABORTED && win_live && w->geom_gen != snap_geom && w->nw) {
                                    w->needs_resync = 1;
                                }
                            }
                        }
                    } else {
                        win_mailbox_discard(c, w, 1);
                        int had_gpu = (w->gpu != NULL);
                        uint32_t snap_geom = w->geom_gen;
                        uint32_t snap_attach_seq = w->attach_seq;
                        int32_t dx, dy, dw, dh;
                        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                        float hz = win_target_refresh_hz(w);
                        if (w->external_vsync) {
                            struct wlgpu_win *gw = wlgpu_win_ensure(&w->gpu);
                            if (gw) {
                                wlgpu_win_set_tx_wake(gw, 1, w->ext_vsync_armed);
                                wlgpu_win_set_stream_culled(gw, w->stream_active && w->stream_culled);
                            }
                        }
                        int surf_opaque = surf_is_fully_opaque(s);
                        int eff_opaque = (buf_format_is_opaque(pbuf) || surf_opaque) ? 1 : 0;
                        int rc = present_shm_opaque_unlocked(c, &w->gpu, w->nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                                             pbuf, s->c_sx, s->c_sy, s->c_sw, s->c_sh, surf_opaque);
                        w = &g_wins[snap_wi];
                        int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_wid);
                        int same_attach = (win_live && w->attach_seq == snap_attach_seq);
                        s = win_live ? surf_get(c, snap_sid) : NULL;
                        if (rc == 1 && win_live && s && w->nw && same_attach) {
                            win_log_first_frame_locked(w, pbuf, eff_opaque);
                            wl_hud_record_frame(w, 0, WL_HUD_MODE_SC_SHM);
                            presented = 1;
                            if (win_can_present_vsync(w)) {
                                if (pn > 0) {
                                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                }
                                if (s->c_pres_n > 0) need_pres_vsync = 1;
                            } else {
                                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                pres_discard_list(c, pfb, &pn);
                            }
                            if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                s->stack_dirty = 1;
                            }
                            if (w->geom_gen != snap_geom) {
                                w->needs_resync = 1;
                            }
                        } else {
                            pres_discard_list(c, pfb, &pn);
                            if ((rc == 1 || rc == WLGPU_PRESENT_ABORTED) && win_live && w->geom_gen != snap_geom && w->nw) {
                                w->needs_resync = 1;
                            }
                        }
                    }
                } else {
                    win_mailbox_discard(c, w, 1);
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    pres_discard_list(c, pfb, &pn);
                }
                if (!deferred && c->in_use && !c->dead) release_buf_if_live(c, pbuf_id, pbuf);
                buf_unref(pbuf);
            } else if (pn > 0) {
                if (win_can_present_vsync(w) && s->c_bw > 0 && s->c_bh > 0) {
                    if (w->mb_buf) {
                        pres_move_list(c, w->mb_pres_fb, &w->mb_pres_n, pfb, &pn);
                    } else {
                        pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                        need_pres_vsync = 1;
                    }
                } else {
                    pres_discard_list(c, pfb, &pn);
                }
            }
            if (!c->in_use || c->dead) return;
            w = &g_wins[snap_wi];
            if (!w->in_use || w->win_id != snap_wid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            {
                int32_t clw = 0, clh = 0;
                if (s->c_gw > 0 && s->c_gh > 0) {
                    clw = s->c_gw; clh = s->c_gh;
                } else {
                    surf_log_size(s, &clw, &clh);
                }
                if (clw > 0 && clh > 0) {
                    int32_t eff_s120 = win_eff_scale120(c, w);
                    int32_t cw = log_to_phys(clw, eff_s120);
                    int32_t ch = log_to_phys(clh, eff_s120);
                    if (cw > 0 && ch > 0 && (cw != w->last_client_w || ch != w->last_client_h)) {
                        w->last_client_w = cw;
                        w->last_client_h = ch;
                        queue_cb_ints(CB_CLIENT_SIZE, w->win_id, cw, ch, 0, 0, 0);
                    }
                }
            }
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            w = &g_wins[snap_wi];
            if (!w->in_use || w->win_id != snap_wid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if (geom_changed || (!presented && dst_changed)) {
                restack_and_sync_tree(c, s, 0);
                if (!c->in_use || c->dead) return;
                w = &g_wins[snap_wi];
                if (!w->in_use || w->win_id != snap_wid) return;
                s = surf_get(c, snap_sid);
                if (!s) return;
            }
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (s->pending_frame_cb_n > 0) {
                frame_cb_append_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n,
                                     s->pending_frame_cbs, &s->pending_frame_cb_n);
                need_vsync = 1;
            }
            if (need_vsync && w->nw) win_request_vsync_locked(w);
            if (presented && w->stream_active && w->stream_is_desktop && !w->stream_culled) {
                queue_cb_desktop_vsync_locked();
            }
        } else if (s->popup_idx >= 0) {
            int snap_pi = s->popup_idx;
            uint32_t snap_sid = s->id;
            struct wl_popup *p = &g_popups[snap_pi];
            int snap_pid = p->popup_id;
            if (!p->done_sent && !p->mapped) {
                p->mapped = 1;
                sync_win_popup_z_orders(p->win_idx);
                for (uint32_t i = 1; i < c->objs_hi; i++) {
                    if (c->objs[i].type == OBJ_OUTPUT) wl_send_raw(c, s->id, 0, &i, 4, -1);
                }
                send_frac_scale(c, s);
                send_popup_configure(c, p);
                int wid = g_wins[p->win_idx].in_use ? g_wins[p->win_idx].win_id : 0;
                if (wid > 0) {
                    queue_cb_ints(CB_POPUP_OPEN, p->popup_id, wid,
                                  p->phys_x, p->phys_y, p->phys_w, p->phys_h);
                }
            }
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int presented = 0;
            int need_pres_vsync = 0;
            if (s->has_pending_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                if (pbuf && !p->done_sent) {
                    s->c_bw = pbuf->w; s->c_bh = pbuf->h;
                    if (popup_host_nw(p)) {
                        popup_release_held(c, p);
                        int snap_pwi = p->win_idx;
                        struct wl_win *pw = (snap_pwi >= 0 && snap_pwi < MAX_WINS && g_wins[snap_pwi].in_use)
                                            ? &g_wins[snap_pwi] : NULL;
                        int snap_pwid = pw ? pw->win_id : 0;
                        uint32_t snap_attach_seq = pw ? pw->attach_seq : 0;
                        int rc = present_popup_buf(c, cidx, p, pbuf, pbuf_id,
                                                   s->c_sx, s->c_sy, s->c_sw, s->c_sh);
                        p = &g_popups[snap_pi];
                        int live = (c->in_use && !c->dead && p->in_use &&
                                    p->popup_id == snap_pid && !p->done_sent);
                        s = live ? surf_get(c, snap_sid) : NULL;
                        struct wl_win *pw2 = (live && p->win_idx == snap_pwi &&
                                              snap_pwi >= 0 && snap_pwi < MAX_WINS &&
                                              g_wins[snap_pwi].in_use && g_wins[snap_pwi].win_id == snap_pwid)
                                             ? &g_wins[snap_pwi] : NULL;
                        int same_attach = (pw2 && pw2->attach_seq == snap_attach_seq);
                        if (rc == 1 && live && s && popup_host_nw(p) && same_attach) {
                            presented = 1;
                            if (win_can_present_vsync(pw2)) {
                                if (pn > 0) {
                                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                                } else {
                                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                }
                                if (s->c_pres_n > 0) need_pres_vsync = 1;
                            } else {
                                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                                pres_discard_list(c, pfb, &pn);
                            }
                        } else {
                            pres_discard_list(c, pfb, &pn);
                        }
                    } else {
                        /* Hold initial popup frame until parent window ANativeWindow attaches */
                        popup_release_held(c, p);
                        pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                        p->held_buf = pbuf;
                        p->held_buf->refs++;
                        p->held_buf_id = pbuf_id;
                        p->held_sx = s->c_sx; p->held_sy = s->c_sy;
                        p->held_sw = s->c_sw; p->held_sh = s->c_sh;
                        p->has_held = 1;
                        if (pn > 0) pres_move_list(c, p->held_pres_fb, &p->held_pres_n, pfb, &pn);
                    }
                } else {
                    if (!pbuf) { s->c_bw = s->c_bh = 0; }
                    popup_release_held(c, p);
                    pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                    pres_discard_list(c, pfb, &pn);
                    release_buf_if_live(c, pbuf_id, pbuf);
                }
                buf_unref(pbuf);
            } else if (p->done_sent) {
                pres_discard_list(c, s->c_pres_fb, &s->c_pres_n);
                pres_discard_list(c, pfb, &pn);
            } else if (pn > 0) {
                struct wl_win *pw = (p->win_idx >= 0 && p->win_idx < MAX_WINS && g_wins[p->win_idx].in_use)
                                    ? &g_wins[p->win_idx] : NULL;
                int host_culled = (pw && pw->stream_active && pw->stream_culled);
                if (!p->done_sent && p->mapped && p->has_held && !host_culled) {
                    pres_move_list(c, p->held_pres_fb, &p->held_pres_n, pfb, &pn);
                } else if (!p->done_sent && p->mapped && popup_host_nw(p) &&
                           win_can_present_vsync(pw) && s->c_bw > 0 && s->c_bh > 0) {
                    pres_move_list(c, s->c_pres_fb, &s->c_pres_n, pfb, &pn);
                    need_pres_vsync = 1;
                } else {
                    pres_discard_list(c, pfb, &pn);
                }
            }
            if (!c->in_use || c->dead) return;
            p = &g_popups[snap_pi];
            if (!p->in_use || p->popup_id != snap_pid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            p = &g_popups[snap_pi];
            if (!p->in_use || p->popup_id != snap_pid) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            if (geom_changed || (!presented && dst_changed)) {
                restack_and_sync_tree(c, s, 0);
                if (!c->in_use || c->dead) return;
                p = &g_popups[snap_pi];
                if (!p->in_use || p->popup_id != snap_pid) return;
                s = surf_get(c, snap_sid);
                if (!s) return;
            }
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (s->pending_frame_cb_n > 0) {
                frame_cb_append_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n,
                                     s->pending_frame_cbs, &s->pending_frame_cb_n);
                need_vsync = 1;
            }
            if (need_vsync && !p->done_sent && popup_host_nw(p) && g_wins[p->win_idx].in_use) {
                win_request_vsync_locked(&g_wins[p->win_idx]);
            }
            if (presented && !p->done_sent && p->win_idx >= 0 && p->win_idx < MAX_WINS &&
                g_wins[p->win_idx].in_use && g_wins[p->win_idx].stream_active &&
                g_wins[p->win_idx].stream_is_desktop && !g_wins[p->win_idx].stream_culled) {
                queue_cb_desktop_vsync_locked();
            }
        } else if (s->sub) {
            /* Desynchronized subsurface: apply immediately */
            uint32_t snap_sid = s->id;
            uint32_t pfb[MAX_PRES_FBS];
            int pn = 0;
            pres_take_list(pfb, &pn, s->p_pres_fb, &s->p_pres_n);
            int had_buf = s->has_pending_buf;
            enum sub_pres_rc prc = SUB_PRES_FAILED;
            if (had_buf) {
                struct shm_buf *pbuf = s->pending_buf;
                uint32_t pbuf_id = s->pending_buf_id;
                s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                prc = present_sub_buffer(c, cidx, s, pbuf, pbuf_id);
                buf_unref(pbuf);
            } else if (dst_changed) {
                struct surf_host h;
                if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
            }
            if (!c->in_use || c->dead) {
                pres_discard_list(c, pfb, &pn);
                return;
            }
            s = surf_get(c, snap_sid);
            if (!s) {
                pres_discard_list(c, pfb, &pn);
                return;
            }
            int need_pres_vsync = 0;
            sub_finish_pres_commit(c, s, had_buf, prc, pfb, &pn, &need_pres_vsync);
            commit_child_subsurfaces(c, cidx, s, 0);
            if (!c->in_use || c->dead) return;
            s = surf_get(c, snap_sid);
            if (!s) return;
            int need_vsync = (need_pres_vsync && s->c_pres_n > 0) ? 1 : 0;
            if (s->pending_frame_cb_n > 0) {
                frame_cb_append_list(c, s->committed_frame_cbs, &s->committed_frame_cb_n,
                                     s->pending_frame_cbs, &s->pending_frame_cb_n);
                need_vsync = 1;
            }
            if (need_vsync) {
                struct surf_host h;
                if (find_surf_host(c, s, &h) && h.nw && h.win && h.win->in_use) {
                    win_request_vsync_locked(h.win);
                }
            }
        } else {
            /* Cursor surface (Pattern A) or unassigned surface (Pattern B staging before set_cursor) */
            cursor_commit_surface(cidx, c, s, off_x, off_y, dst_changed);
        }
    } else if (op == 8) { /* set_buffer_scale */
        int32_t sc = rd_i32(r);
        if (!r->ok) return;
        if (sc <= 0) {
            send_error(c, oid, WL_SURFACE_ERROR_INVALID_SCALE, "invalid buffer scale");
            return;
        }
        s->p_scale = sc;
        s->has_pending_scale = 1;
    } else if (op == 10) { /* offset(x, y) (v5) */
        int32_t ox = rd_i32(r), oy = rd_i32(r);
        if (r->ok) { s->p_off_x = ox; s->p_off_y = oy; }
    }
}

static int win_has_active_interactive_input(struct wl_client *c, const struct wl_win *w) {
    if (!c || !c->in_use || !w || !w->in_use) return 0;
    if (c->nptr_btns > 0) return 1;
    for (int i = 0; i < MAX_TOUCH_PTS; i++) {
        if (w->touches[i].active) return 1;
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) {
            struct srv_obj *so = &c->srv_objs[i];
            if (so->id && so->type == OBJ_TABLET_TOOL && so->tool &&
                (so->tool->tip_down || so->tool->btns != 0)) {
                return 1;
            }
        }
    }
    return 0;
}

void dispatch_xdg(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_XDG_BASE:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_positioner */
            uint32_t pid = rd_u32(r);
            if (!r->ok) return;
            struct xdg_pos *pos = calloc(1, sizeof(*pos));
            if (!pos) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, pid, OBJ_XDG_POS, o->ver, pos, 0)) free(pos);
        } else if (op == 2) { /* get_xdg_surface(id, surface) */
            uint32_t xid = rd_u32(r), sid = rd_u32(r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r->ok || !so || so->type != OBJ_SURFACE) {
                send_error(c, oid, 0, "invalid surface for xdg_surface");
                return;
            }
            obj_set(c, xid, OBJ_XDG_SURFACE, o->ver, so->ptr, sid);
        }
        break;

    case OBJ_XDG_POS: {
        struct xdg_pos *pos = (struct xdg_pos *)o->ptr;
        if (op == 0) {
            free(pos);
            obj_del(c, oid, 1);
        } else if (pos) {
            if (op == 1) { /* set_size(w, h) */
                int32_t w = rd_i32(r), h = rd_i32(r);
                if (r->ok) {
                    if (w <= 0 || h <= 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->w = w; pos->h = h;
                }
            } else if (op == 2) { /* set_anchor_rect(x, y, w, h) */
                int32_t x = rd_i32(r), y = rd_i32(r), w = rd_i32(r), h = rd_i32(r);
                if (r->ok) {
                    if (w < 0 || h < 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->ax = x; pos->ay = y; pos->aw = w; pos->ah = h;
                }
            } else if (op == 3) {
                uint32_t a = rd_u32(r); if (r->ok) pos->anchor = a;
            } else if (op == 4) {
                uint32_t g = rd_u32(r); if (r->ok) pos->gravity = g;
            } else if (op == 5) {
                uint32_t ca = rd_u32(r); if (r->ok) pos->constraint = ca;
            } else if (op == 6) {
                int32_t ox = rd_i32(r), oy = rd_i32(r);
                if (r->ok) { pos->ox = ox; pos->oy = oy; }
            } else if (op == 7) { /* set_reactive (v3) */
            } else if (op == 8) { /* set_parent_size (v3) */
                (void)rd_i32(r); (void)rd_i32(r);
            } else if (op == 9) { /* set_parent_configure (v3) */
                (void)rd_u32(r);
            }
        }
        break;
    }

    case OBJ_XDG_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            if (s && s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
            if (s && s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel(id) */
            uint32_t tid = rd_u32(r);
            if (!r->ok || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
            int wi = -1;
            for (int i = 0; i < MAX_WINS; i++) if (!g_wins[i].in_use) { wi = i; break; }
            if (wi < 0) { send_error(c, 1, 2, "too many windows"); return; }
            struct wl_win *w = &g_wins[wi];
            memset(w, 0, sizeof(*w));
            w->in_use = 1;
            w->win_id = g_next_win_id++;
            w->client_idx = cidx;
            w->surf_id = s->id;
            w->xdg_surf_id = oid;
            w->toplevel_id = tid;
            w->scale120 = g_disp_scale120;
            w->focused = 1;
            cursor_surf_clear_staging(c, s);
            s->win_idx = wi;
            s->has_role = 1;
            obj_set(c, tid, OBJ_XDG_TOPLEVEL, o->ver, w, (uint32_t)wi);
        } else if (op == 2) { /* get_popup(id, parent?, positioner) */
            uint32_t pid = rd_u32(r), parent_xid = rd_u32(r), pos_id = rd_u32(r);
            if (!r->ok || !pid || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
            struct wl_obj *pxo = parent_xid ? obj_get(c, parent_xid) : NULL;
            struct wl_obj *pso = obj_get(c, pos_id);
            struct wl_surf *ps = (pxo && pxo->type == OBJ_XDG_SURFACE) ? (struct wl_surf *)pxo->ptr : NULL;
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            int wi = -1, ppi = -1;
            if (ps) {
                if (ps->win_idx >= 0 && g_wins[ps->win_idx].in_use) {
                    wi = ps->win_idx;
                } else if (ps->popup_idx >= 0 && g_popups[ps->popup_idx].in_use && !g_popups[ps->popup_idx].done_sent) {
                    ppi = ps->popup_idx;
                    wi = g_popups[ppi].win_idx;
                }
            }
            int pi = -1;
            if (wi >= 0 && pos && pos->w > 0 && pos->h > 0) {
                for (int i = 0; i < MAX_POPUPS; i++) if (!g_popups[i].in_use) { pi = i; break; }
            }
            if (pi < 0) {
                obj_set(c, pid, OBJ_XDG_POPUP, o->ver, NULL, MAX_POPUPS);
                wl_send_raw(c, pid, 1, NULL, 0, -1); /* xdg_popup.popup_done */
                break;
            }
            struct wl_popup *p = &g_popups[pi];
            memset(p, 0, sizeof(*p));
            p->in_use = 1;
            p->popup_id = g_next_popup_id++;
            p->client_idx = cidx;
            p->win_idx = wi;
            p->parent_popup_idx = ppi;
            p->surf_id = s->id;
            p->xdg_surf_id = oid;
            p->popup_obj_id = pid;
            p->order = g_popup_order++;
            place_popup(p, pos);
            cursor_surf_clear_staging(c, s);
            s->popup_idx = pi;
            s->has_role = 1;
            obj_set(c, pid, OBJ_XDG_POPUP, o->ver, p, (uint32_t)pi);
            send_frac_scale(c, s);
        } else if (op == 3 && s) { /* set_window_geometry(x, y, w, h) */
            int32_t gx = rd_i32(r), gy = rd_i32(r), gw = rd_i32(r), gh = rd_i32(r);
            if (r->ok && gw > 0 && gh > 0) {
                s->p_gx = gx; s->p_gy = gy; s->p_gw = gw; s->p_gh = gh; s->has_pending_geom = 1;
            }
        }
        break;
    }

    case OBJ_XDG_POPUP: {
        uint32_t pi = o->aux;
        struct wl_popup *p = (pi < MAX_POPUPS && g_popups[pi].in_use &&
                              g_popups[pi].client_idx == cidx && g_popups[pi].popup_obj_id == oid)
                             ? &g_popups[pi] : NULL;
        if (op == 0) { /* destroy */
            if (p) destroy_popup(p, 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* grab(seat, serial) */
            (void)rd_u32(r); (void)rd_u32(r);
            if (r->ok && p && !p->done_sent) {
                struct wl_win *w = &g_wins[p->win_idx];
                int recent_dnd = w->has_dnd_drop && w->nw != NULL &&
                                 (uint32_t)(now_ms() - w->last_dnd_drop_ms) < 2000U;
                if (w->in_use && (w->focused || recent_dnd)) {
                    p->grabbed = 1;
                } else {
                    dismiss_popup_tree((int)pi);
                }
            }
        } else if (op == 2) { /* reposition(positioner, token) (v3) */
            uint32_t pos_id = rd_u32(r), token = rd_u32(r);
            struct wl_obj *pso = obj_get(c, pos_id);
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            if (!r->ok || !p || p->done_sent || !g_wins[p->win_idx].in_use) break;
            if (!pos || pos->w <= 0 || pos->h <= 0) {
                send_error(c, oid, 0, "invalid_positioner");
                return;
            }
            place_popup(p, pos);
            wl_send_raw(c, p->popup_obj_id, 2, &token, 4, -1); /* xdg_popup.repositioned */
            send_popup_configure(c, p);
            if (p->mapped) {
                p->geom_gen++;
                p->needs_resync = 1;
                wake_server();
            }
        }
        break;
    }

    case OBJ_XDG_TOPLEVEL: {
        struct wl_win *w = (struct wl_win *)o->ptr;
        if (op == 0) { /* destroy */
            destroy_win(w, 1);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* set_parent(parent?) */
            uint32_t ptid = rd_u32(r);
            if (!r->ok || !w || !w->in_use) break;
            int new_pid = 0;
            if (ptid) {
                struct wl_obj *po = obj_get(c, ptid);
                struct wl_win *pw = (po && po->type == OBJ_XDG_TOPLEVEL) ? (struct wl_win *)po->ptr : NULL;
                if (!pw || !pw->in_use) {
                    send_error(c, 1, 0, "invalid parent toplevel");
                    return;
                }
                int cycle = 0;
                for (int d = 0, cur = pw->win_id; d < MAX_WINS && cur > 0; d++) {
                    if (cur == w->win_id) { cycle = 1; break; }
                    struct wl_win *cw = find_win(cur);
                    cur = cw ? cw->parent_win_id : 0;
                }
                if (cycle) {
                    LOGW("Ignoring cyclic xdg_toplevel.set_parent win=%d parent=%d", w->win_id, pw->win_id);
                    break;
                }
                new_pid = pw->win_id;
            }
            if (w->parent_win_id != new_pid) {
                w->parent_win_id = new_pid;
                if (w->mapped) queue_cb_ints(CB_PARENT, w->win_id, new_pid, 0, 0, 0, 0);
            }
        } else if (op == 2) { /* set_title */
            const char *t = rd_str(r);
            if (r->ok && w && w->in_use) {
                snprintf(w->title, sizeof(w->title), "%s", t);
                if (w->mapped) queue_cb(CB_TITLE, w->win_id, w->title, NULL);
            }
        } else if (op == 3) { /* set_app_id */
            const char *a = rd_str(r);
            if (r->ok && w && w->in_use) {
                snprintf(w->app_id, sizeof(w->app_id), "%s", a);
                if (w->mapped) queue_cb(CB_APP_ID, w->win_id, w->app_id, NULL);
            }
        } else if (op == 4) { /* show_window_menu(seat, serial, x, y) */
            (void)rd_u32(r); (void)rd_u32(r);
            int32_t lx = rd_i32(r), ly = rd_i32(r);
            if (r->ok && w && w->in_use && w->mapped && w->focused) {
                struct wl_surf *rs = surf_get(c, w->surf_id);
                int32_t rel_lx = lx - (rs ? rs->c_gx : 0);
                int32_t rel_ly = ly - (rs ? rs->c_gy : 0);
                int32_t s120 = win_eff_scale120(c, w);
                int32_t px = win_v2d_x(w, log_to_phys(rel_lx, s120));
                int32_t py = win_v2d_y(w, log_to_phys(rel_ly, s120));
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_SHOW_MENU, px, py, 0, 0);
            }
        } else if (op == 5) { /* move(seat, serial) */
            (void)rd_u32(r);
            uint32_t serial = rd_u32(r);
            if (r->ok && w && w->in_use && w->mapped && w->focused &&
                win_has_active_interactive_input(c, w)) {
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_MOVE,
                              0, (int32_t)serial, 0, 0);
            }
        } else if (op == 6) { /* resize(seat, serial, edges) */
            (void)rd_u32(r);
            uint32_t serial = rd_u32(r);
            uint32_t edges = rd_u32(r);
            if (r->ok && w && w->in_use && w->mapped && w->focused &&
                win_has_active_interactive_input(c, w)) {
                if (edges != 0 && (edges & ~0xFU) == 0 &&
                    (edges & 3U) != 3U && (edges & 12U) != 12U) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id, WL_TOPLEVEL_REQ_RESIZE,
                                  (int32_t)edges, (int32_t)serial, 0, 0);
                }
            }
        } else if (op == 7) { /* set_max_size(w, h) */
            int32_t mw = rd_i32(r), mh = rd_i32(r);
            if (r->ok && w && w->in_use) {
                if (mw < 0) mw = 0;
                if (mh < 0) mh = 0;
                if (w->max_w != mw || w->max_h != mh) {
                    w->max_w = mw;
                    w->max_h = mh;
                    if (w->mapped) {
                        queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                                      w->min_w, w->min_h, w->max_w, w->max_h, 0);
                    }
                }
            }
        } else if (op == 8) { /* set_min_size(w, h) */
            int32_t mw = rd_i32(r), mh = rd_i32(r);
            if (r->ok && w && w->in_use) {
                if (mw < 0) mw = 0;
                if (mh < 0) mh = 0;
                if (w->min_w != mw || w->min_h != mh) {
                    w->min_w = mw;
                    w->min_h = mh;
                    if (w->mapped) {
                        queue_cb_ints(CB_TOPLEVEL_LIMITS, w->win_id,
                                      w->min_w, w->min_h, w->max_w, w->max_h, 0);
                    }
                }
            }
        } else if (op == 9) { /* set_maximized */
            if (w && w->in_use) {
                if (w->mapped && w->stream_is_desktop) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_SET_MAXIMIZED, 0, 0, 0, 0);
                }
                if (w->configured) send_win_configure(w);
            }
        } else if (op == 10) { /* unset_maximized */
            if (w && w->in_use) {
                if (w->mapped && w->stream_is_desktop) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_UNSET_MAXIMIZED, 0, 0, 0, 0);
                }
                if (w->configured) send_win_configure(w);
            }
        } else if (op == 11) { /* set_fullscreen(output?) */
            (void)rd_u32(r);
            if (r->ok && w && w->in_use) {
                if (w->mapped && w->stream_is_desktop) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_SET_FULLSCREEN, 0, 0, 0, 0);
                }
                if (w->configured) send_win_configure(w);
            }
        } else if (op == 12) { /* unset_fullscreen */
            if (w && w->in_use) {
                if (w->mapped && w->stream_is_desktop) {
                    queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                                  WL_TOPLEVEL_REQ_UNSET_FULLSCREEN, 0, 0, 0, 0);
                }
                if (w->configured) send_win_configure(w);
            }
        } else if (op == 13) { /* set_minimized */
            if (w && w->in_use && w->mapped && w->stream_is_desktop) {
                queue_cb_ints(CB_TOPLEVEL_REQ, w->win_id,
                              WL_TOPLEVEL_REQ_SET_MINIMIZED, 0, 0, 0, 0);
            }
        }
        break;
    }

    case OBJ_XDG_DIALOG_MGR:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_xdg_dialog(new_id id, object toplevel) */
            uint32_t did = rd_u32(r), tid = rd_u32(r);
            if (!r->ok || !did) return;
            struct wl_obj *to = obj_get(c, tid);
            struct wl_win *w = (to && to->type == OBJ_XDG_TOPLEVEL) ? (struct wl_win *)to->ptr : NULL;
            if (!w || !w->in_use || w->client_idx != cidx || w->toplevel_id != tid) {
                send_error(c, 1, 0, "invalid toplevel for xdg_dialog_v1");
                return;
            }
            if (w->dialog_id != 0) {
                send_error(c, oid, 0, "already_used");
                return;
            }
            /* Store monotonic win_id in aux (never raw struct wl_win *) to prevent slot-reuse UAF/aliasing. */
            if (!obj_set(c, did, OBJ_XDG_DIALOG, 1, NULL, (uint32_t)w->win_id)) return;
            int prev_modal = win_effective_modal(c, w);
            w->dialog_id = did;
            w->dialog_modal = 0;
            int new_modal = win_effective_modal(c, w);
            if (w->mapped && new_modal != prev_modal) {
                queue_cb_ints(CB_MODAL, w->win_id, new_modal, 0, 0, 0, 0);
            }
        }
        break;

    case OBJ_XDG_DIALOG: {
        struct wl_win *w = find_win((int)o->aux);
        if (w && (w->client_idx != cidx || w->dialog_id != oid)) w = NULL;
        if (op == 0) { /* destroy */
            if (w) {
                w->dialog_id = 0;
                w->dialog_modal = 0;
                if (w->mapped) {
                    queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
                }
            }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* set_modal */
            if (w) {
                w->dialog_modal = 1;
                if (w->mapped) {
                    queue_cb_ints(CB_MODAL, w->win_id, WL_MODAL_EXPLICIT_TRUE, 0, 0, 0, 0);
                }
            }
        } else if (op == 2) { /* unset_modal */
            if (w) {
                w->dialog_modal = 0;
                if (w->mapped) {
                    queue_cb_ints(CB_MODAL, w->win_id, win_effective_modal(c, w), 0, 0, 0, 0);
                }
            }
        }
        break;
    }

    case OBJ_DECO_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel_decoration(id, toplevel) */
            uint32_t did = rd_u32(r), tid = rd_u32(r);
            if (!r->ok || !did) return;
            struct wl_obj *to = obj_get(c, tid);
            struct wl_win *w = (to && to->type == OBJ_XDG_TOPLEVEL) ? (struct wl_win *)to->ptr : NULL;
            if (!w || !w->in_use || w->client_idx != cidx || w->toplevel_id != tid) {
                send_error(c, 1, 0, "invalid toplevel for decoration");
                return;
            }
            if (w->deco_id != 0) {
                send_error(c, oid, 1, "already_constructed");
                return;
            }
            /* Store monotonic win_id in aux (never raw struct wl_win *) to prevent slot-reuse UAF/aliasing. */
            if (!obj_set(c, did, OBJ_DECO, 1, NULL, (uint32_t)w->win_id)) return;
            w->deco_id = did;
            w->deco_bound = 1;
            w->deco_client_req = WL_DECO_MODE_UNSET;
            uint8_t mode = win_negotiate_deco_mode(w);
            if (w->configured) {
                struct msg_buf dm = {.n = 0};
                mb_u32(&dm, (uint32_t)mode);
                wl_send_raw(c, did, 0, dm.b, dm.n, -1); /* zxdg_toplevel_decoration_v1.configure */
                w->deco_mode_sent = mode;
                struct msg_buf sm = {.n = 0};
                mb_u32(&sm, next_serial());
                wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1); /* xdg_surface.configure */
            }
            if (w->mapped) {
                queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                              (int32_t)w->deco_client_req, (int32_t)mode, 0, 0);
            }
        }
        break;

    case OBJ_DECO: {
        struct wl_win *w = find_win((int)o->aux);
        if (w && (w->client_idx != cidx || w->deco_id != oid)) w = NULL;
        if (op == 0) { /* destroy */
            if (w) {
                w->deco_id = 0;
                w->deco_bound = 0;
                w->deco_client_req = WL_DECO_MODE_UNSET;
                w->deco_mode_sent = WL_DECO_MODE_UNSET;
                if (w->mapped) {
                    queue_cb_ints(CB_DECO_MODE, w->win_id, 0,
                                  WL_DECO_MODE_UNSET, WL_DECO_MODE_UNSET, 0, 0);
                }
            }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* set_mode(mode) */
            uint32_t req = rd_u32(r);
            if (!r->ok) return;
            if (req != WL_DECO_MODE_CLIENT && req != WL_DECO_MODE_SERVER) {
                send_error(c, 1, 0, "invalid decoration mode");
                return;
            }
            if (w) {
                w->deco_client_req = (uint8_t)req;
                uint8_t mode = win_negotiate_deco_mode(w);
                if (w->configured) {
                    struct msg_buf dm = {.n = 0};
                    mb_u32(&dm, (uint32_t)mode);
                    wl_send_raw(c, oid, 0, dm.b, dm.n, -1);
                    w->deco_mode_sent = mode;
                    struct msg_buf sm = {.n = 0};
                    mb_u32(&sm, next_serial());
                    wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1);
                }
                if (w->mapped) {
                    queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                                  (int32_t)w->deco_client_req, (int32_t)mode, 0, 0);
                }
            }
        } else if (op == 2) { /* unset_mode */
            if (w) {
                w->deco_client_req = WL_DECO_MODE_UNSET;
                uint8_t mode = win_negotiate_deco_mode(w);
                if (w->configured) {
                    struct msg_buf dm = {.n = 0};
                    mb_u32(&dm, (uint32_t)mode);
                    wl_send_raw(c, oid, 0, dm.b, dm.n, -1);
                    w->deco_mode_sent = mode;
                    struct msg_buf sm = {.n = 0};
                    mb_u32(&sm, next_serial());
                    wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1);
                }
                if (w->mapped) {
                    queue_cb_ints(CB_DECO_MODE, w->win_id, 1,
                                  WL_DECO_MODE_UNSET, (int32_t)mode, 0, 0);
                }
            }
        }
        break;
    }

    default:
        break;
    }
}

void dispatch_subcomp(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_SUBCOMP:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_subsurface(id, surface, parent) */
            uint32_t id = rd_u32(r), sid = rd_u32(r), pid = rd_u32(r);
            if (!r->ok || !id) return;
            struct wl_surf *s = surf_get(c, sid);
            struct wl_surf *ps = surf_get(c, pid);
            if (!s || s->has_role || sid == pid) { send_error(c, oid, 0, "bad_surface"); return; }
            if (!ps) { send_error(c, oid, 1, "bad_parent"); return; }
            /* Reject cycles where parent is already a descendant of surface */
            struct wl_surf *anc = ps;
            for (int d = 0; d < MAX_SUB_DEPTH && anc && anc->sub; d++) {
                if (anc->sub->parent_id == sid) { send_error(c, oid, 0, "bad_surface"); return; }
                anc = surf_get(c, anc->sub->parent_id);
            }
            struct wl_sub *sub = calloc(1, sizeof(*sub));
            if (!sub) { send_error(c, 1, 2, "oom"); return; }
            sub->id = id; sub->surf_id = sid; sub->parent_id = pid; sub->sync = 1;
            if (ps->p_stack.n == 0) {
                if (!slist_insert(&ps->p_stack, 0, pid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            }
            if (!slist_insert(&ps->p_stack, ps->p_stack.n, sid)) { free(sub); send_error(c, 1, 2, "oom"); return; }
            ps->stack_dirty = 1;
            cursor_surf_clear_staging(c, s);
            s->sub = sub;
            s->has_role = 1;
            if (!obj_set(c, id, OBJ_SUBSURFACE, 1, sub, sid)) {
                sub_detach_and_free(c, sub);
                return;
            }
            send_frac_scale(c, s);
        }
        break;
    case OBJ_SUBSURFACE: {
        struct wl_sub *sub = (struct wl_sub *)o->ptr;
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
            sub_detach_and_free(c, sub);
        } else if (sub && sub->surf_id) {
            if (op == 1) { /* set_position(x, y) */
                int32_t x = rd_i32(r), y = rd_i32(r);
                if (r->ok) { sub->p_x = x; sub->p_y = y; sub->has_p_pos = 1; }
            } else if (op == 2 || op == 3) { /* place_above / place_below(sibling) */
                uint32_t sib = rd_u32(r);
                if (!r->ok) return;
                struct wl_surf *ps = surf_get(c, sub->parent_id);
                if (!ps) break;
                int si = slist_find(&ps->p_stack, sib);
                int ci = slist_find(&ps->p_stack, sub->surf_id);
                if (si < 0 || ci < 0) { send_error(c, oid, 0, "bad_surface"); return; }
                if (sib != sub->surf_id) {
                    slist_remove(&ps->p_stack, sub->surf_id);
                    si = slist_find(&ps->p_stack, sib);
                    slist_insert(&ps->p_stack, op == 2 ? si + 1 : si, sub->surf_id);
                    ps->stack_dirty = 1;
                }
            } else if (op == 4) { /* set_sync */
                sub->sync = 1;
            } else if (op == 5) { /* set_desync */
                struct wl_surf *s = surf_get(c, sub->surf_id);
                int was = s ? sub_is_eff_sync(c, s) : 0;
                sub->sync = 0;
                if (s && was && !sub_is_eff_sync(c, s)) {
                    uint32_t snap_sid = s->id;
                    if (sub->has_cached) {
                        apply_sub_cached(c, cidx, s, 0);
                        if (!c->in_use || c->dead) return;
                        s = surf_get(c, snap_sid);
                    }
                    if (s) flush_desync_child_caches(c, cidx, s, 0);
                }
            }
        }
        break;
    }
    default:
        break;
    }
}
