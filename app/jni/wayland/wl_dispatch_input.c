#include "wlbridge_priv.h"

void dispatch_srv_obj(int cidx, struct wl_client *c, uint32_t oid, uint16_t op, struct rd *r) {
    struct srv_obj *so = srv_obj_get(c, oid);
    if (so && so->type == OBJ_TABLET) {
        if (op == 0) { /* zwp_tablet_v2.destroy */
            for (int i = 0; i < MAX_SRV_OBJS; i++) {
                if (c->srv_objs[i].id && c->srv_objs[i].type == OBJ_TABLET_TOOL &&
                    c->srv_objs[i].tool && c->srv_objs[i].tool->tablet_id == oid) {
                    c->srv_objs[i].tool->tablet_id = 0;
                }
            }
            so->id = 0;
        }
        return;
    }
    if (so && so->type == OBJ_TABLET_TOOL) {
        if (op == 0) { /* zwp_tablet_tool_v2.set_cursor(serial, surface?, hx, hy) */
            uint32_t serial = rd_u32(r);
            uint32_t sid = rd_u32(r);
            int32_t hx = rd_i32(r);
            int32_t hy = rd_i32(r);
            if (!r->ok) return;
            struct wl_tablet_tool *t = so->tool;
            cursor_set_surface_locked(c, oid, t != NULL && t->focused_surf != 0,
                                      t ? t->prox_in_serial : 0U,
                                      serial, sid, hx, hy,
                                      t ? &t->cursor_surf_id : NULL,
                                      t ? &t->cursor_hx : NULL,
                                      t ? &t->cursor_hy : NULL,
                                      t ? &t->cursor_mode : NULL);
        } else if (op == 1) { /* zwp_tablet_tool_v2.destroy */
            uint32_t old_csid = so->tool ? so->tool->cursor_surf_id : 0;
            free(so->tool);
            so->tool = NULL;
            so->id = 0;
            if (old_csid) cursor_release_surf_dmabuf_if_unused(c, old_csid);
            cursor_on_tablet_tool_gone(c, oid);
        }
        return;
    }
    if (so && so->type == OBJ_DND_OFFER) {
        if (op == 0) { /* wl_data_offer.accept(serial, mime_type?) */
            uint32_t serial = rd_u32(r);
            const char *mime = rd_str(r);
            if (!r->ok) return;
            (void)serial;
            if (g_dnd.active && g_dnd.client_idx == cidx && g_dnd.offer_id == oid) {
                if (mime[0]) {
                    g_dnd.accepted = 1;
                    g_dnd.rejected = 0;
                    snprintf(g_dnd.accepted_mime, sizeof(g_dnd.accepted_mime), "%s", mime);
                } else {
                    g_dnd.accepted = 0;
                    g_dnd.rejected = 1;
                    g_dnd.accepted_mime[0] = '\0';
                }
            }
        } else if (op == 1) { /* wl_data_offer.receive(mime_type, fd) */
            const char *mime = rd_str(r);
            int fd = pop_in_fd(c);
            if (!r->ok || fd < 0) { if (fd >= 0) close(fd); return; }
            struct wl_dnd_drop *d = dnd_drop_find(cidx, oid, so->gen);
            if (!d) {
                /* Clients like Qt6 cache an empty hover-time receive() for the offer's lifetime; force a fresh offer on drop. */
                if (g_dnd.active && g_dnd.client_idx == cidx && g_dnd.offer_id == oid) {
                    g_dnd.received_during_hover = 1;
                }
                close(fd);
                return;
            }
            const struct wl_dnd_entry *e = NULL;
            for (int i = 0; i < d->nentries; i++) {
                if (strcmp(d->entries[i].mime, mime) == 0) { e = &d->entries[i]; break; }
            }
            if (!e) {
                close(fd);
            } else if (e->data) {
                start_clip_write(fd, e->data, e->len);
            } else if (e->file_path) {
                start_clip_write_file(fd, e->file_path);
            } else {
                close(fd);
            }
        } else if (op == 2) { /* wl_data_offer.destroy */
            if (g_dnd.active && g_dnd.client_idx == cidx && g_dnd.offer_id == oid) {
                g_dnd.offer_id = 0;
                g_dnd.accepted = 0;
                g_dnd.accepted_mime[0] = '\0';
            }
            dnd_drop_release(cidx, oid, so->gen);
            memset(so, 0, sizeof(*so));
        } else if (op == 3) { /* wl_data_offer.finish (v3) */
            struct wl_dnd_drop *d = dnd_drop_find(cidx, oid, so->gen);
            if (d) d->finished = 1;
        } else if (op == 4) { /* wl_data_offer.set_actions(dnd_actions, preferred_action) (v3) */
            uint32_t dnd_actions = rd_u32(r);
            (void)rd_u32(r);
            if (!r->ok) return;
            uint32_t chosen = (dnd_actions & 1U) ? 1U : 0U; /* COPY or NONE, never MOVE */
            if (g_dnd.active && g_dnd.client_idx == cidx && g_dnd.offer_id == oid) {
                g_dnd.client_dnd_actions = dnd_actions;
                g_dnd.selected_action = chosen;
            }
            if (so->ver >= 3) {
                wl_send_raw(c, oid, 2, &chosen, 4, -1); /* wl_data_offer.action */
                client_flush(c);
            }
        }
        return;
    }
    int is_dc_offer = (so && (so->type == OBJ_DC_OFFER || so->type == OBJ_DC_PRIM_OFFER));
    int is_prim = (so && (so->type == OBJ_PRIM_OFFER || so->type == OBJ_DC_PRIM_OFFER));
    if (!so || (so->type != OBJ_DATA_OFFER && !is_dc_offer && !is_prim)) {
        if (op == 0 || op == 1) { int fd = pop_in_fd(c); if (fd >= 0) close(fd); }
        return;
    }
    int is_wl_offer = (so->type == OBJ_DATA_OFFER);
    uint16_t recv_op = is_wl_offer ? 1 : 0, dest_op = is_wl_offer ? 2 : 1;
    if (op == recv_op) { /* receive(mime, fd) */
        const char *mime = rd_str(r);
        int fd = pop_in_fd(c);
        if (!r->ok || !mime[0] || fd < 0) { if (fd >= 0) close(fd); return; }
        if (is_dc_offer && !g_allow_data_control) { close(fd); return; }
        const struct wl_sel *sel = is_prim ? &g_prim_sel : &g_sel;
        if (so->gen != sel->gen) { close(fd); return; }
        if (!is_prim && so->is_host) {
            const char *fpath = find_host_clip_file(mime);
            if (fpath) {
                start_clip_write_file(fd, fpath);
            } else if (is_host_text_mime(mime) && g_host_clip && g_host_clip_len > 0) {
                start_clip_write(fd, g_host_clip, g_host_clip_len);
            } else {
                close(fd);
            }
        } else if (so->src_cidx >= 0 && so->src_cidx < MAX_CLIENTS) {
            struct wl_client *sc = &g_clients[so->src_cidx];
            struct wl_obj *src_o = (sc->in_use && !sc->dead && !sc->is_box64) ? obj_get(sc, so->src_id) : NULL;
            int src_ok = src_o && sel->kind == 1 &&
                         sel->src_cidx == so->src_cidx && sel->src_id == so->src_id &&
                         (is_prim
                          ? (src_o->type == OBJ_PRIM_SRC || (src_o->type == OBJ_DATA_SRC && src_o->aux != 0))
                          : (src_o->type == OBJ_DATA_SRC));
            if (src_ok) {
                uint16_t send_op = (is_prim || src_o->aux) ? 0 : 1;
                struct msg_buf m = {.n = 0};
                mb_str(&m, mime);
                if (m.n > 0) {
                    wl_send_raw(sc, so->src_id, send_op, m.b, m.n, fd); /* send */
                    flush_or_wake(sc);
                }
            }
            close(fd);
        } else {
            close(fd);
        }
    } else if (op == dest_op) { /* destroy (no delete_id for server-allocated ids) */
        memset(so, 0, sizeof(*so));
    } else if (is_wl_offer && op == 0) { /* accept(serial, mime?) - ignore for clipboard offer */
        (void)rd_u32(r); (void)rd_str(r);
    } else if (is_wl_offer && op == 4) { /* set_actions(actions, pref) - ignore for clipboard offer */
        (void)rd_u32(r); (void)rd_u32(r);
    }
}

static void set_primary_selection(int cidx, struct wl_client *c, uint32_t src_id, uint32_t expected_aux) {
    if (src_id == 0) {
        cancel_prim_selection_source();
        memset(&g_prim_sel, 0, sizeof(g_prim_sel));
        g_prim_sel.gen = next_serial();
        broadcast_prim_selection_to_focused();
        return;
    }
    struct wl_obj *so = obj_get(c, src_id);
    int ok = so && (expected_aux == 0
                    ? (so->type == OBJ_PRIM_SRC)
                    : (so->type == OBJ_DATA_SRC && so->aux == expected_aux));
    struct wl_data_src *ds = ok ? (struct wl_data_src *)so->ptr : NULL;
    if (!ds) return;
    if (g_prim_sel.kind == 1 && !(g_prim_sel.src_cidx == cidx && g_prim_sel.src_id == src_id)) {
        cancel_prim_selection_source();
    }
    g_prim_sel.kind = 1;
    g_prim_sel.gen = next_serial();
    g_prim_sel.src_cidx = cidx;
    g_prim_sel.src_id = src_id;
    g_prim_sel.nmimes = ds->nmimes;
    for (int i = 0; i < ds->nmimes; i++) snprintf(g_prim_sel.mimes[i], MAX_MIME_LEN, "%s", ds->mimes[i]);
    g_prim_sel.sync_started = 0;
    broadcast_prim_selection_to_focused();
}

void dispatch_data_device(int cidx, struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_DATA_MGR:
        if (op == 0) { /* create_data_source(id) */
            uint32_t id = rd_u32(r);
            if (!r->ok || !id) return;
            struct wl_data_src *ds = calloc(1, sizeof(*ds));
            if (!ds) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, id, OBJ_DATA_SRC, o->ver, ds, o->aux)) free(ds);
        } else if (op == 1) { /* get_data_device(id, seat) */
            uint32_t id = rd_u32(r);
            (void)rd_u32(r);
            uint32_t aux = o->aux;
            uint8_t ver = o->ver;
            if (r->ok && id && obj_set(c, id, OBJ_DATA_DEV, ver, NULL, aux)) {
                if (aux) {
                    if (g_allow_data_control) {
                        send_selection_to_dev(c, id, 1);
                        if (dc_supports_prim(obj_get(c, id))) send_prim_selection_to_dev(c, id, 1);
                    } else {
                        wl_send_raw(c, id, 2, NULL, 0, -1); /* finished */
                    }
                } else if (c->focused_kb_surf) {
                    send_selection_to_client(c, 1);
                }
            }
        } else if (op == 2 && o->aux) { /* ext_data_control_manager_v1.destroy */
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_DATA_DEV: {
        int is_dc = (o->aux != 0);
        if (!is_dc && op == 0) { /* start_drag(source?, origin, icon?, serial) - shortcut: cancel guest-initiated DnD immediately */
            uint32_t src_id = rd_u32(r);
            (void)rd_u32(r); (void)rd_u32(r); (void)rd_u32(r);
            if (r->ok && src_id) cancel_data_src(c, src_id);
        } else if ((!is_dc && op == 1) || (is_dc && op == 0)) { /* set_selection(source?[, serial]) */
            uint32_t src_id = rd_u32(r);
            if (!is_dc) (void)rd_u32(r);
            if (!r->ok) return;
            if ((is_dc && !g_allow_data_control) || (!is_dc && !c->focused_kb_surf)) {
                if (src_id) cancel_data_src(c, src_id);
                break;
            }
            if (src_id == 0) {
                cancel_client_selection_source();
                clip_read_abort();
                free(g_host_clip); g_host_clip = NULL; g_host_clip_len = 0; g_host_clip_gen = 0;
                clear_host_clip_files();
                memset(&g_sel, 0, sizeof(g_sel));
                g_sel.gen = next_serial();
                broadcast_selection_to_focused();
                break;
            }
            struct wl_obj *so = obj_get(c, src_id);
            struct wl_data_src *ds = (so && so->type == OBJ_DATA_SRC && so->aux == o->aux)
                                     ? (struct wl_data_src *)so->ptr : NULL;
            if (!ds) break;
            if (g_sel.kind == 1 && !(g_sel.src_cidx == cidx && g_sel.src_id == src_id)) {
                cancel_client_selection_source();
            }
            clip_read_abort();
            g_sel.kind = 1;
            g_sel.gen = next_serial();
            g_sel.src_cidx = cidx;
            g_sel.src_id = src_id;
            g_sel.nmimes = ds->nmimes;
            for (int i = 0; i < ds->nmimes; i++) snprintf(g_sel.mimes[i], MAX_MIME_LEN, "%s", ds->mimes[i]);
            g_sel.sync_started = 0;
            maybe_start_clip_sync();
            broadcast_selection_to_focused();
        } else if (is_dc && op == 2) { /* set_primary_selection(source?) */
            uint32_t src_id = rd_u32(r);
            if (!r->ok) return;
            if (!g_allow_data_control || (o->aux == 2 && o->ver < 2)) {
                if (src_id) cancel_data_src(c, src_id);
                break;
            }
            set_primary_selection(cidx, c, src_id, o->aux);
        } else if ((!is_dc && op == 2) || (is_dc && op == 1)) {
            if (!is_dc && g_dnd.active && g_dnd.client_idx == cidx && g_dnd.data_dev_id == oid) {
                dnd_hover_cancel(0);
            }
            obj_del(c, oid, 1); /* release / destroy */
        }
        break;
    }
    case OBJ_DATA_SRC:
    case OBJ_PRIM_SRC: {
        struct wl_data_src *ds = (struct wl_data_src *)o->ptr;
        int is_prim_src = (o->type == OBJ_PRIM_SRC);
        if (op == 0 && ds) { /* offer(mime_type) */
            const char *mime = rd_str(r);
            if (r->ok && mime[0] && ds->nmimes < MAX_CLIP_MIMES) {
                int dup = 0;
                for (int i = 0; i < ds->nmimes; i++) if (strcmp(ds->mimes[i], mime) == 0) { dup = 1; break; }
                if (!dup) {
                    snprintf(ds->mimes[ds->nmimes++], MAX_MIME_LEN, "%s", mime);
                    if (!is_prim_src && g_sel.kind == 1 && g_sel.src_cidx == cidx && g_sel.src_id == oid &&
                        g_sel.nmimes < MAX_CLIP_MIMES) {
                        snprintf(g_sel.mimes[g_sel.nmimes++], MAX_MIME_LEN, "%s", mime);
                        maybe_start_clip_sync();
                    }
                    if ((is_prim_src || o->aux != 0) && g_prim_sel.kind == 1 && g_prim_sel.src_cidx == cidx &&
                        g_prim_sel.src_id == oid && g_prim_sel.nmimes < MAX_CLIP_MIMES) {
                        snprintf(g_prim_sel.mimes[g_prim_sel.nmimes++], MAX_MIME_LEN, "%s", mime);
                    }
                }
            }
        } else if (op == 1) { /* destroy */
            if (!is_prim_src) on_data_source_gone(cidx, oid);
            if (is_prim_src || o->aux != 0) on_prim_source_gone(cidx, oid);
            free(ds);
            obj_del(c, oid, 1);
        }
        break;
    }
    case OBJ_PRIM_MGR:
        if (op == 0) { /* create_source(id) */
            uint32_t id = rd_u32(r);
            if (!r->ok || !id) return;
            struct wl_data_src *ds = calloc(1, sizeof(*ds));
            if (!ds) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, id, OBJ_PRIM_SRC, o->ver, ds, 0)) free(ds);
        } else if (op == 1) { /* get_device(id, seat) */
            uint32_t id = rd_u32(r);
            (void)rd_u32(r);
            if (r->ok && id && obj_set(c, id, OBJ_PRIM_DEV, o->ver, NULL, 0)) {
                if (c->focused_kb_surf && send_prim_selection_to_dev(c, id, 0)) {
                    c->last_prim_sel_gen = g_prim_sel.gen;
                    c->prim_sel_sent_focused = 1;
                }
            }
        } else if (op == 2) { /* destroy */
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_PRIM_DEV:
        if (op == 0) { /* set_selection(source?, serial) */
            uint32_t src_id = rd_u32(r);
            (void)rd_u32(r);
            if (!r->ok) return;
            if (!c->focused_kb_surf) {
                if (src_id) cancel_prim_src(c, src_id);
                break;
            }
            set_primary_selection(cidx, c, src_id, 0);
        } else if (op == 1) { /* destroy */
            obj_del(c, oid, 1);
        }
        break;
    default:
        break;
    }
}

void dispatch_text_input(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_TEXT_INPUT_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_text_input(id, seat) */
            uint32_t tid = rd_u32(r);
            (void)rd_u32(r);
            if (!r->ok || !tid) return;
            struct wl_text_input *ti = calloc(1, sizeof(*ti));
            if (!ti) { send_error(c, 1, 2, "oom"); return; }
            ti->id = tid;
            if (!obj_set(c, tid, OBJ_TEXT_INPUT, o->ver, ti, 0)) { free(ti); return; }
            if (c->focused_kb_surf) {
                ti->focused_surf = c->focused_kb_surf;
                wl_send_raw(c, tid, 0, &c->focused_kb_surf, 4, -1); /* enter */
            }
        }
        break;
    case OBJ_TEXT_INPUT: {
        struct wl_text_input *ti = (struct wl_text_input *)o->ptr;
        if (op == 0) { /* destroy */
            if (ti) {
                if (ti->enabled && ti->focused_surf) {
                    int wi = find_win_idx_for_surf(c, ti->focused_surf);
                    if (wi >= 0 && g_wins[wi].in_use) {
                        queue_cb_ints(CB_IME_STATE, g_wins[wi].win_id, 0, 0, 0, 0, 0);
                    }
                }
                free(ti->p_surr);
                free(ti);
            }
            obj_del(c, oid, 1);
        } else if (!ti) {
            break;
        } else if (op == 1) { /* enable */
            ti->p_state = 1;
            ti->has_p_content = 1; ti->p_hint = 0; ti->p_purpose = 0;
            ti->has_p_surr = 0; free(ti->p_surr); ti->p_surr = NULL; ti->p_surr_len = 0;
            ti->p_cause = 0; ti->has_p_cur = 0;
        } else if (op == 2) { /* disable */
            ti->p_state = -1;
        } else if (op == 3) { /* set_surrounding_text(text, cursor, anchor) */
            const char *txt = rd_str(r);
            int32_t cur = rd_i32(r), anc = rd_i32(r);
            if (!r->ok) return;
            size_t len = strlen(txt);
            if (len > 4000) len = utf8_clamp((const uint8_t *)txt, len, 4000);
            free(ti->p_surr);
            ti->p_surr = len > 0 ? malloc(len) : NULL;
            if (ti->p_surr && len > 0) memcpy(ti->p_surr, txt, len);
            ti->p_surr_len = ti->p_surr ? len : 0;
            ti->p_cursor = cur; ti->p_anchor = anc;
            ti->has_p_surr = 1;
        } else if (op == 4) { /* set_text_change_cause */
            uint32_t cause = rd_u32(r);
            if (r->ok) ti->p_cause = cause;
        } else if (op == 5) { /* set_content_type(hint, purpose) */
            uint32_t hint = rd_u32(r), purpose = rd_u32(r);
            if (r->ok) { ti->p_hint = hint; ti->p_purpose = purpose; ti->has_p_content = 1; }
        } else if (op == 6) { /* set_cursor_rectangle(x, y, w, h) */
            int32_t cx = rd_i32(r), cy = rd_i32(r), cw = rd_i32(r), ch = rd_i32(r);
            if (r->ok && cw >= 0 && ch >= 0) {
                ti->p_cx = cx; ti->p_cy = cy; ti->p_cw = cw; ti->p_ch = ch; ti->has_p_cur = 1;
            }
        } else if (op == 7) { /* commit */
            /* serial counts every commit issued on this zwp_text_input_v3 object */
            ti->serial++;
            if (ti->focused_surf) {
                int was = ti->enabled;
                int re_en = 0;
                if (ti->p_state == 1) {
                    ti->enabled = 1; re_en = 1;
                    ti->hint = 0; ti->purpose = 0;
                } else if (ti->p_state == -1) {
                    ti->enabled = 0;
                }
                if (re_en || !ti->enabled) {
                    ti->has_cur = 0;
                    ti->has_preedit = 0;
                }
                if (ti->enabled && ti->has_p_content) {
                    ti->hint = ti->p_hint; ti->purpose = ti->p_purpose;
                }
                int wi = find_win_idx_for_surf(c, ti->focused_surf);
                int wid = (wi >= 0 && g_wins[wi].in_use) ? g_wins[wi].win_id : 0;
                if (wid > 0) {
                    if (re_en) {
                        int32_t st = (was ? 2 : 1) | (ti->has_p_surr ? 4 : 0);
                        int32_t cw = ti->has_p_cur ? ti->p_cw : -1;
                        int32_t ch = ti->has_p_cur ? ti->p_ch : -1;
                        queue_cb_ints(CB_IME_STATE, wid, st, (int32_t)ti->hint, (int32_t)ti->purpose, cw, ch);
                    } else if (was && !ti->enabled) {
                        queue_cb_ints(CB_IME_STATE, wid, 0, 0, 0, 0, 0);
                    }
                    if (ti->enabled && ti->has_p_surr) {
                        queue_cb_bytes(CB_IME_SURR, wid, ti->p_surr, ti->p_surr_len,
                                       ti->p_cursor, ti->p_anchor, (int32_t)ti->p_cause);
                    }
                    if (ti->enabled && ti->has_p_cur && (ti->p_cw > 0 || ti->p_ch > 0)) {
                        struct surf_host h;
                        if (find_surf_host(c, surf_get(c, ti->focused_surf), &h) && h.root && h.root->win_idx >= 0) {
                            int32_t px = win_v2d_x(h.win, log_to_phys(h.ox + ti->p_cx, h.s120));
                            int32_t py = win_v2d_y(h.win, log_to_phys(h.oy + ti->p_cy, h.s120));
                            int32_t pw = ti->p_cw > 0 ? win_v2d_x(h.win, log_to_phys(ti->p_cw, h.s120)) : 0;
                            int32_t ph = ti->p_ch > 0 ? win_v2d_y(h.win, log_to_phys(ti->p_ch, h.s120)) : 0;
                            if (!ti->has_cur || px != ti->cx || py != ti->cy || pw != ti->cw || ph != ti->ch) {
                                ti->cx = px; ti->cy = py; ti->cw = pw; ti->ch = ph; ti->has_cur = 1;
                                queue_cb_ints(CB_IME_CURSOR, wid, px, py, pw, ph, 0);
                            }
                        }
                    }
                }
            }
            ti->p_state = 0; ti->has_p_content = 0; ti->has_p_surr = 0; ti->p_cause = 0; ti->has_p_cur = 0;
            free(ti->p_surr); ti->p_surr = NULL; ti->p_surr_len = 0;
        }
        break;
    }
    default:
        break;
    }
}

void dispatch_activation(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_ACTIVATION:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_activation_token(id) */
            uint32_t tid = rd_u32(r);
            if (r->ok && tid) obj_set(c, tid, OBJ_ACTIVATION_TOKEN, 1, NULL, 0);
        } else if (op == 2) { /* activate(token, surface) */
            const char *tok = rd_str(r);
            uint32_t sid = rd_u32(r);
            if (!r->ok || !tok || !tok[0] || !sid) break;
            int matched = -1;
            for (int i = 0; i < MAX_ACT_TOKENS; i++) {
                if (g_act_tokens[i][0] && strcmp(g_act_tokens[i], tok) == 0) {
                    matched = i;
                    break;
                }
            }
            if (matched < 0) break;
            g_act_tokens[matched][0] = '\0';
            int wi = find_win_idx_for_surf(c, sid);
            if (wi >= 0 && g_wins[wi].in_use && g_wins[wi].mapped && !g_wins[wi].focused) {
                queue_cb(CB_ACTIVATE, g_wins[wi].win_id, NULL, NULL);
            }
        }
        break;

    case OBJ_ACTIVATION_TOKEN:
        if (op == 4) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op <= 3) {
            if (o->aux) { send_error(c, oid, 0, "token already used"); return; }
            if (op == 0) { (void)rd_u32(r); (void)rd_u32(r); }      /* set_serial(serial, seat) */
            else if (op == 1) { (void)rd_str(r); }                   /* set_app_id(app_id) */
            else if (op == 2) { (void)rd_u32(r); }                   /* set_surface(surface) */
            else if (op == 3) {                                       /* commit */
                o->aux = 1;
                /* shortcut: issues tokens without requiring a focused requesting surface because
                 * ShortcutLaunchActivity holds focus during single-instance relaunches; Java still
                 * requires a foreground Oronix Activity before raising any window. */
                char *slot = g_act_tokens[g_act_tok_next];
                g_act_tok_next = (g_act_tok_next + 1) % MAX_ACT_TOKENS;
                snprintf(slot, sizeof(g_act_tokens[0]), "oronix-%x-%x", ++g_act_tok_seq, arc4random());
                struct msg_buf m = {.n = 0};
                mb_str(&m, slot);
                wl_send_raw(c, oid, 0, m.b, m.n, -1); /* done */
            }
        }
        break;
    default:
        break;
    }
}

void dispatch_input_ext(struct wl_client *c, uint32_t oid, struct wl_obj *o, uint16_t op, struct rd *r) {
    switch (o->type) {
    case OBJ_TABLET_MGR:
        if (op == 0) { /* get_tablet_seat(new_id tablet_seat, object seat) */
            uint32_t tsid = rd_u32(r);
            (void)rd_u32(r); /* seat */
            if (r->ok && tsid && obj_set(c, tsid, OBJ_TABLET_SEAT, o->ver, NULL, 0)) {
                tablet_seat_announce(c, tsid);
            }
        } else if (op == 1) { /* destroy */
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_TABLET_SEAT:
        if (op == 0) { /* destroy (created tablets/tools stay valid until client destroys them) */
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_REL_PTR_MGR:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_relative_pointer(id, pointer) */
            uint32_t rpid = rd_u32(r), pid = rd_u32(r);
            struct wl_obj *po = obj_get(c, pid);
            if (!r->ok || !rpid || !po || po->type != OBJ_POINTER) {
                send_error(c, 1, 0, "invalid pointer for relative_pointer");
                return;
            }
            obj_set(c, rpid, OBJ_REL_PTR, 1, NULL, pid);
        }
        break;

    case OBJ_REL_PTR:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_PTR_CONSTR:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1 || op == 2) { /* lock_pointer / confine_pointer(id, surface, pointer, region?, lifetime) */
            uint32_t cid = rd_u32(r), sid = rd_u32(r), pid = rd_u32(r), rid = rd_u32(r), life = rd_u32(r);
            if (!r->ok || !cid) return;
            struct wl_surf *s = surf_get(c, sid);
            struct wl_obj *po = obj_get(c, pid);
            if (!s || !po || po->type != OBJ_POINTER) {
                send_error(c, 1, 0, "invalid surface or pointer");
                return;
            }
            if (life != PTR_LIFETIME_ONESHOT && life != PTR_LIFETIME_PERSISTENT) {
                send_error(c, 1, 1, "invalid lifetime");
                return;
            }
            struct wl_region reg_copy;
            int has_reg = 0;
            if (rid != 0) {
                struct wl_obj *ro = obj_get(c, rid);
                if (!ro || ro->type != OBJ_REGION || !ro->ptr) {
                    send_error(c, 1, 0, "invalid region");
                    return;
                }
                reg_copy = *(struct wl_region *)ro->ptr;
                has_reg = 1;
            }
            if (ptr_constraint_find_for_surf(c, sid)) {
                send_error(c, oid, 1, "already_constrained");
                return;
            }
            struct wl_ptr_constraint *pc = calloc(1, sizeof(*pc));
            if (!pc) { send_error(c, 1, 2, "oom"); return; }
            pc->id = cid;
            pc->surf_id = sid;
            pc->ptr_id = pid;
            pc->kind = (op == 1) ? PTR_CONSTR_LOCK : PTR_CONSTR_CONFINE;
            pc->lifetime = (uint8_t)life;
            pc->has_region = has_reg;
            if (has_reg) pc->region = reg_copy;
            uint8_t ot = (op == 1) ? OBJ_LOCKED_PTR : OBJ_CONFINED_PTR;
            if (!obj_set(c, cid, ot, 1, pc, sid)) { free(pc); return; }
            ptr_constraint_maybe_activate(c, pc);
            if (pc->kind == PTR_CONSTR_LOCK) {
                sync_client_ptr_locks(c);
            }
        }
        break;

    case OBJ_LOCKED_PTR:
    case OBJ_CONFINED_PTR: {
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)o->ptr;
        int is_lock = (o->type == OBJ_LOCKED_PTR);
        if (op == 0) { /* destroy */
            if (pc) {
                pc->defunct = 1;
                if (pc->active) ptr_constraint_deactivate(c, pc, 0, 1);
                free(pc);
            }
            obj_del(c, oid, 1);
            if (is_lock) sync_client_ptr_locks(c);
        } else if (is_lock && op == 1 && pc) { /* set_cursor_position_hint(fixed sx, fixed sy) */
            int32_t sx = rd_i32(r), sy = rd_i32(r);
            if (r->ok) {
                pc->p_hint_fx = sx;
                pc->p_hint_fy = sy;
                pc->has_pending_hint = 1;
            }
        } else if (((is_lock && op == 2) || (!is_lock && op == 1)) && pc) { /* set_region(region?) */
            uint32_t rid = rd_u32(r);
            if (!r->ok) return;
            if (rid == 0) {
                pc->p_has_region = 0;
                pc->has_pending_region = 1;
            } else {
                struct wl_obj *ro = obj_get(c, rid);
                if (!ro || ro->type != OBJ_REGION || !ro->ptr) {
                    send_error(c, 1, 0, "invalid region");
                    return;
                }
                pc->p_region = *(struct wl_region *)ro->ptr;
                pc->p_has_region = 1;
                pc->has_pending_region = 1;
            }
        }
        break;
    }

    case OBJ_PTR_GESTURE_MGR:
        if (op == 0 || op == 1 || op == 3) { /* get_swipe_gesture / get_pinch_gesture / get_hold_gesture(id, pointer) */
            if (op == 3 && o->ver < 3) {
                send_error(c, 1, 1, "get_hold_gesture requires v3");
                return;
            }
            uint32_t gid = rd_u32(r), pid = rd_u32(r);
            struct wl_obj *po = obj_get(c, pid);
            if (!r->ok || !gid || !po || po->type != OBJ_POINTER) {
                send_error(c, 1, 0, "invalid pointer for pointer_gesture");
                return;
            }
            uint8_t ot = (op == 0) ? OBJ_PTR_GESTURE_SWIPE
                       : (op == 1) ? OBJ_PTR_GESTURE_PINCH
                       : OBJ_PTR_GESTURE_HOLD;
            obj_set(c, gid, ot, o->ver, NULL, pid);
        } else if (op == 2) { /* release (v2+) */
            if (o->ver < 2) {
                send_error(c, 1, 1, "release requires v2");
                return;
            }
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_PTR_GESTURE_SWIPE:
    case OBJ_PTR_GESTURE_PINCH:
    case OBJ_PTR_GESTURE_HOLD:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        }
        break;

    default:
        break;
    }
}
