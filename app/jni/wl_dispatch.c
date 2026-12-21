#include "wlbridge_priv.h"

/* --- Incoming request reader --- */

struct rd {
    const uint8_t *p;
    size_t off, len;
    int ok;
};

static uint32_t rd_u32(struct rd *r) {
    if (!r->ok || r->off + 4 > r->len) { r->ok = 0; return 0; }
    uint32_t v;
    memcpy(&v, r->p + r->off, 4);
    r->off += 4;
    return v;
}
static int32_t rd_i32(struct rd *r) { return (int32_t)rd_u32(r); }
static const char *rd_str(struct rd *r) {
    uint32_t sl = rd_u32(r);
    if (!r->ok) return "";
    if (sl == 0) return "";
    size_t pad = align4(sl);
    if (r->off + pad > r->len || r->p[r->off + sl - 1] != '\0') { r->ok = 0; return ""; }
    const char *s = (const char *)(r->p + r->off);
    r->off += pad;
    return s;
}

static int pop_in_fd(struct wl_client *c) {
    if (c->in_nfds <= 0) return -1;
    int fd = c->in_fds[0];
    memmove(&c->in_fds[0], &c->in_fds[1], (size_t)(c->in_nfds - 1) * sizeof(int));
    c->in_nfds--;
    return fd;
}

void dispatch_msg(int cidx, uint32_t oid, uint16_t op, const uint8_t *payload, size_t plen) {
    struct wl_client *c = &g_clients[cidx];
    struct rd r = { payload, 0, plen, 1 };

    if (oid >= WL_SERVER_ID_START) {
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
                (void)rd_u32(&r); (void)rd_u32(&r); (void)rd_i32(&r); (void)rd_i32(&r);
            } else if (op == 1) { /* zwp_tablet_tool_v2.destroy */
                free(so->tool);
                so->tool = NULL;
                so->id = 0;
            }
            return;
        }
        if (so && so->type == OBJ_DND_OFFER) {
            if (op == 0) { /* wl_data_offer.accept(serial, mime_type?) */
                uint32_t serial = rd_u32(&r);
                const char *mime = rd_str(&r);
                if (!r.ok) return;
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
                const char *mime = rd_str(&r);
                int fd = pop_in_fd(c);
                if (!r.ok || fd < 0) { if (fd >= 0) close(fd); return; }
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
                uint32_t dnd_actions = rd_u32(&r);
                (void)rd_u32(&r);
                if (!r.ok) return;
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
        int is_dc = (so && so->type == OBJ_DC_OFFER);
        if (!so || (so->type != OBJ_DATA_OFFER && !is_dc)) {
            if (op == 1) { int fd = pop_in_fd(c); if (fd >= 0) close(fd); }
            return;
        }
        uint16_t recv_op = is_dc ? 0 : 1, dest_op = is_dc ? 1 : 2;
        if (op == recv_op) { /* receive(mime, fd) */
            const char *mime = rd_str(&r);
            int fd = pop_in_fd(c);
            if (!r.ok || fd < 0) { if (fd >= 0) close(fd); return; }
            if (so->gen != g_sel.gen) { close(fd); return; }
            if (so->is_host) {
                if (is_host_text_mime(mime) && g_host_clip && g_host_clip_len > 0) {
                    start_clip_write(fd, g_host_clip, g_host_clip_len);
                } else {
                    close(fd);
                }
            } else if (so->src_cidx >= 0 && so->src_cidx < MAX_CLIENTS) {
                struct wl_client *sc = &g_clients[so->src_cidx];
                struct wl_obj *src_o = (sc->in_use && !sc->dead) ? obj_get(sc, so->src_id) : NULL;
                if (src_o && src_o->type == OBJ_DATA_SRC && g_sel.kind == 1 &&
                    g_sel.src_cidx == so->src_cidx && g_sel.src_id == so->src_id) {
                    struct msg_buf m = {.n = 0};
                    mb_str(&m, mime);
                    wl_send_raw(sc, so->src_id, src_o->aux ? 0 : 1, m.b, m.n, fd); /* send */
                    client_flush(sc);
                }
                close(fd);
            } else {
                close(fd);
            }
        } else if (op == dest_op) { /* destroy (no delete_id for server-allocated ids) */
            so->id = 0;
        } else if (!is_dc && op == 0) { /* accept(serial, mime?) - ignore for clipboard offer */
            (void)rd_u32(&r); (void)rd_str(&r);
        } else if (!is_dc && op == 4) { /* set_actions(actions, pref) - ignore for clipboard offer */
            (void)rd_u32(&r); (void)rd_u32(&r);
        }
        return;
    }

    struct wl_obj *o = obj_get(c, oid);
    if (!o) {
        send_error(c, 1, 0, "invalid object");
        return;
    }

    switch (o->type) {
    case OBJ_DISPLAY:
        if (op == 0) { /* sync(new_id cb) */
            uint32_t cb = rd_u32(&r);
            if (r.ok && cb) send_callback_done(c, cb, next_serial());
        } else if (op == 1) { /* get_registry(new_id reg) */
            uint32_t reg = rd_u32(&r);
            if (!r.ok || !obj_set(c, reg, OBJ_REGISTRY, 1, NULL, 0)) return;
            static const struct { uint32_t id; const char *name; uint32_t ver; } globs[] = {
                { G_COMPOSITOR, "wl_compositor", 6 },
                { G_SHM,        "wl_shm", 1 },
                { G_XDG_BASE,   "xdg_wm_base", 3 },
                { G_SEAT,       "wl_seat", 5 },
                { G_OUTPUT,     "wl_output", 4 },
                { G_DECO_MGR,   "zxdg_decoration_manager_v1", 1 },
                { G_SUBCOMP,    "wl_subcompositor", 1 },
                { G_DATA_MGR,   "wl_data_device_manager", 3 },
                { G_DATA_CTRL,  "ext_data_control_manager_v1", 1 },
                { G_FRAC_SCALE, "wp_fractional_scale_manager_v1", 1 },
                { G_VIEWPORTER, "wp_viewporter", 1 },
                { G_TEXT_INPUT, "zwp_text_input_manager_v3", 1 },
                { G_ACTIVATION, "xdg_activation_v1", 1 },
                { G_TABLET_MGR, "zwp_tablet_manager_v2", 1 },
                { G_REL_PTR,    "zwp_relative_pointer_manager_v1", 1 },
                { G_PTR_CONSTR, "zwp_pointer_constraints_v1", 1 },
            };
            for (size_t i = 0; i < sizeof(globs) / sizeof(globs[0]); i++) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, globs[i].id); mb_str(&m, globs[i].name); mb_u32(&m, globs[i].ver);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
            if (wlgpu_available()) {
                struct msg_buf m = {.n = 0};
                mb_u32(&m, G_DMABUF); mb_str(&m, "zwp_linux_dmabuf_v1"); mb_u32(&m, 3);
                wl_send_raw(c, reg, 0, m.b, m.n, -1);
            }
        }
        break;

    case OBJ_REGISTRY:
        if (op == 0) { /* bind(name, iface_str, ver, new_id) */
            uint32_t name = rd_u32(&r);
            (void)rd_str(&r);
            uint32_t ver = rd_u32(&r);
            uint32_t nid = rd_u32(&r);
            if (!r.ok) return;
            uint8_t v = ver > 255 ? 255 : (uint8_t)ver;
            if (name == G_COMPOSITOR) {
                obj_set(c, nid, OBJ_COMPOSITOR, v > 6 ? 6 : v, NULL, 0);
            } else if (name == G_SHM) {
                if (obj_set(c, nid, OBJ_SHM, v, NULL, 0)) {
                    uint32_t f0 = 0, f1 = 1; /* ARGB8888, XRGB8888 */
                    wl_send_raw(c, nid, 0, &f0, 4, -1);
                    wl_send_raw(c, nid, 0, &f1, 4, -1);
                }
            } else if (name == G_XDG_BASE) {
                obj_set(c, nid, OBJ_XDG_BASE, v > 3 ? 3 : v, NULL, 0);
            } else if (name == G_SEAT) {
                if (obj_set(c, nid, OBJ_SEAT, v, NULL, 0)) {
                    uint32_t caps = 1 | 2 | 4; /* pointer | keyboard | touch */
                    wl_send_raw(c, nid, 0, &caps, 4, -1);
                    if (v >= 2) {
                        struct msg_buf m = {.n = 0};
                        mb_str(&m, "seat0");
                        wl_send_raw(c, nid, 1, m.b, m.n, -1);
                    }
                }
            } else if (name == G_OUTPUT) {
                uint8_t ov = v > 4 ? 4 : v;
                if (obj_set(c, nid, OBJ_OUTPUT, ov, NULL, 0)) send_output_info(c, nid, ov);
            } else if (name == G_DECO_MGR) {
                obj_set(c, nid, OBJ_DECO_MGR, v, NULL, 0);
            } else if (name == G_SUBCOMP) {
                obj_set(c, nid, OBJ_SUBCOMP, v, NULL, 0);
            } else if (name == G_DATA_MGR) {
                obj_set(c, nid, OBJ_DATA_MGR, v, NULL, 0);
            } else if (name == G_DATA_CTRL) {
                obj_set(c, nid, OBJ_DATA_MGR, v > 1 ? 1 : v, NULL, 1);
            } else if (name == G_DMABUF && wlgpu_available()) {
                if (obj_set(c, nid, OBJ_DMABUF, v, NULL, 0)) {
                    static const uint32_t fmts[] = { 0x34325258U, 0x34325241U, 0x34324258U, 0x34324241U };
                    int ubwc = wlgpu_has_ubwc();
                    for (size_t i = 0; i < sizeof(fmts) / sizeof(fmts[0]); i++) {
                        wl_send_raw(c, nid, 0, &fmts[i], 4, -1); /* format */
                        if (v >= 3) {
                            if (ubwc) {
                                struct msg_buf um = {.n = 0};
                                mb_u32(&um, fmts[i]);
                                mb_u32(&um, (uint32_t)(WLGPU_MOD_QCOM_COMPRESSED >> 32));
                                mb_u32(&um, (uint32_t)WLGPU_MOD_QCOM_COMPRESSED);
                                wl_send_raw(c, nid, 1, um.b, um.n, -1);
                            }
                            struct msg_buf mm = {.n = 0};
                            mb_u32(&mm, fmts[i]); mb_u32(&mm, 0); mb_u32(&mm, 0); /* LINEAR */
                            wl_send_raw(c, nid, 1, mm.b, mm.n, -1);
                        }
                    }
                }
            } else if (name == G_FRAC_SCALE) {
                obj_set(c, nid, OBJ_FRAC_SCALE_MGR, v, NULL, 0);
            } else if (name == G_VIEWPORTER) {
                obj_set(c, nid, OBJ_VIEWPORTER, v, NULL, 0);
            } else if (name == G_TEXT_INPUT) {
                obj_set(c, nid, OBJ_TEXT_INPUT_MGR, v, NULL, 0);
            } else if (name == G_ACTIVATION) {
                obj_set(c, nid, OBJ_ACTIVATION, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_TABLET_MGR) {
                obj_set(c, nid, OBJ_TABLET_MGR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_REL_PTR) {
                obj_set(c, nid, OBJ_REL_PTR_MGR, v > 1 ? 1 : v, NULL, 0);
            } else if (name == G_PTR_CONSTR) {
                obj_set(c, nid, OBJ_PTR_CONSTR, v > 1 ? 1 : v, NULL, 0);
            }
        }
        break;

    case OBJ_COMPOSITOR:
        if (op == 0) { /* create_surface */
            uint32_t sid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_surf *s = calloc(1, sizeof(*s));
            if (!s) { send_error(c, 1, 2, "oom"); return; }
            s->id = sid; s->win_idx = -1; s->popup_idx = -1; s->scale = 1;
            if (!obj_set(c, sid, OBJ_SURFACE, o->ver, s, 0)) free(s);
        } else if (op == 1) { /* create_region */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
            struct wl_region *reg = calloc(1, sizeof(*reg));
            if (!reg) { send_error(c, 1, 2, "oom"); return; }
            reg->empty = 1;
            if (!obj_set(c, rid, OBJ_REGION, 1, reg, 0)) free(reg);
        }
        break;

    case OBJ_REGION: {
        struct wl_region *reg = (struct wl_region *)o->ptr;
        if (op == 0) {
            free(reg);
            obj_del(c, oid, 1);
        } else if (op == 1 && reg) { /* add(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok && w > 0 && h > 0) {
                if (reg->empty) { reg->x = x; reg->y = y; reg->w = w; reg->h = h; reg->empty = 0; }
                else {
                    int32_t x2 = reg->x + reg->w, y2 = reg->y + reg->h;
                    if (x < reg->x) reg->x = x;
                    if (y < reg->y) reg->y = y;
                    if (x + w > x2) x2 = x + w;
                    if (y + h > y2) y2 = y + h;
                    reg->w = x2 - reg->x; reg->h = y2 - reg->y;
                }
            }
        } else if (op == 2 && reg && !reg->empty) { /* subtract(x,y,w,h) */
            int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
            if (r.ok && w > 0 && h > 0 &&
                x <= reg->x && y <= reg->y && x + w >= reg->x + reg->w && y + h >= reg->y + reg->h) {
                reg->empty = 1;
            }
        }
        break;
    }

    case OBJ_SHM:
        if (op == 0) { /* create_pool(id, fd, size) */
            uint32_t pid = rd_u32(&r);
            int32_t sz = rd_i32(&r);
            int fd = pop_in_fd(c);
            if (!r.ok || fd < 0 || sz <= 0) {
                if (fd >= 0) close(fd);
                send_error(c, oid, 1, "invalid shm pool");
                return;
            }
            uint8_t *data = mmap(NULL, (size_t)sz, PROT_READ, MAP_SHARED, fd, 0);
            if (data == MAP_FAILED) {
                close(fd);
                send_error(c, oid, 2, "mmap shm pool failed");
                return;
            }
            struct shm_pool *p = calloc(1, sizeof(*p));
            if (!p) { munmap(data, (size_t)sz); close(fd); send_error(c, 1, 2, "oom"); return; }
            p->refs = 1; p->fd = fd; p->size = (size_t)sz; p->data = data;
            if (!obj_set(c, pid, OBJ_SHM_POOL, 1, p, 0)) pool_unref(p);
        } else if (op == 1) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SHM_POOL: {
        struct shm_pool *p = (struct shm_pool *)o->ptr;
        if (op == 0) { /* create_buffer(id, off, w, h, stride, fmt) */
            uint32_t bid = rd_u32(&r);
            int32_t off = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r), st = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            if (!r.ok || (fmt != 0 && fmt != 1) || off < 0 || w <= 0 || h <= 0 ||
                (uint64_t)st < (uint64_t)w * 4 || (uint64_t)off + (uint64_t)st * (uint64_t)h > (uint64_t)p->size) {
                send_error(c, oid, 1, "invalid shm buffer");
                return;
            }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->pool = p; p->refs++;
            b->offset = (uint32_t)off; b->w = (uint32_t)w; b->h = (uint32_t)h;
            b->stride = (uint32_t)st; b->format = fmt;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
        } else if (op == 1) { /* destroy */
            pool_unref(p);
            obj_del(c, oid, 1);
        } else if (op == 2) { /* resize(size) */
            int32_t nsz = rd_i32(&r);
            if (!r.ok || nsz < (int32_t)p->size) { send_error(c, oid, 1, "invalid pool resize"); return; }
            if ((size_t)nsz > p->size) {
                uint8_t *nd = mmap(NULL, (size_t)nsz, PROT_READ, MAP_SHARED, p->fd, 0);
                if (nd == MAP_FAILED) { send_error(c, oid, 2, "remap failed"); return; }
                munmap(p->data, p->size);
                p->data = nd;
                p->size = (size_t)nsz;
            }
        }
        break;
    }

    case OBJ_BUFFER:
        if (op == 0) {
            buf_unref((struct shm_buf *)o->ptr);
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_SURFACE: {
        struct wl_surf *s = (struct wl_surf *)o->ptr;
        if (op == 0) { /* destroy */
            ptr_constraints_on_surface_destroy(c, s->id);
            if (s->win_idx >= 0) destroy_win(&g_wins[s->win_idx], 1);
            if (s->popup_idx >= 0) destroy_popup(&g_popups[s->popup_idx], 1);
            if (s->sub) {
                struct wl_sub *sub = s->sub;
                struct wl_surf *ps = surf_get(c, sub->parent_id);
                if (ps) { slist_remove(&ps->p_stack, s->id); slist_remove(&ps->c_stack, s->id); }
                sub->surf_id = 0;
                sub->parent_id = 0;
                s->sub = NULL;
                wlgpu_win_destroy(&s->sub_layer);
                if (ps) {
                    struct surf_host h;
                    if (find_surf_host(c, ps, &h)) restack_and_sync_tree(c, h.root, 0);
                }
            }
            for (int i = 0; i < s->p_stack.n; i++) {
                if (s->p_stack.ids[i] == s->id) continue;
                struct wl_surf *cs = surf_get(c, s->p_stack.ids[i]);
                if (cs && cs->sub) { cs->sub->parent_id = 0; detach_sub_tree(c, cs, 0); wlgpu_win_detach(cs->sub_layer); }
            }
            for (int i = 0; i < s->c_stack.n; i++) {
                if (s->c_stack.ids[i] == s->id) continue;
                struct wl_surf *cs = surf_get(c, s->c_stack.ids[i]);
                if (cs && cs->sub) { cs->sub->parent_id = 0; detach_sub_tree(c, cs, 0); wlgpu_win_detach(cs->sub_layer); }
            }
            if (c->focused_ptr_surf == s->id) {
                c->focused_ptr_surf = 0;
                c->ptr_pos_valid = 0;
                c->ptr_view_valid = 0;
            }
            tablet_leave_surface(c, s->id, !c->dead);
            dnd_on_surface_destroy(cidx, s->id, !c->dead);
            free(s->p_stack.ids);
            free(s->c_stack.ids);
            buf_unref(s->pending_buf);
            free(s);
            obj_del(c, oid, 1);
        } else if (op == 1) { /* attach(buf, x, y) */
            uint32_t bid = rd_u32(&r);
            (void)rd_i32(&r); (void)rd_i32(&r);
            if (!r.ok) return;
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
            uint32_t cb = rd_u32(&r);
            if (r.ok) s->pending_frame_cb = cb;
        } else if (op == 5) { /* set_input_region(region?) */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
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
                if (s->pending_frame_cb) {
                    if (sub->cached_frame_cb) send_callback_done(c, sub->cached_frame_cb, now_ms());
                    sub->cached_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                }
                sub->has_cached = 1;
                break;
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
            int geom_changed = 0;
            if (s->has_pending_geom) {
                if (s->c_gx != s->p_gx || s->c_gy != s->p_gy) geom_changed = 1;
                s->c_gx = s->p_gx; s->c_gy = s->p_gy; s->c_gw = s->p_gw; s->c_gh = s->p_gh;
                s->has_pending_geom = 0;
            }
            ptr_constraints_on_surface_commit(c, s->id);

            if (s->win_idx >= 0) {
                struct wl_win *w = &g_wins[s->win_idx];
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
                    }
                }
                int presented = 0;
                if (s->has_pending_buf) {
                    int deferred = 0;
                    if (s->pending_buf) { s->c_bw = s->pending_buf->w; s->c_bh = s->pending_buf->h; }
                    if (s->pending_buf && w->nw) {
                        if (s->pending_buf->is_dmabuf) {
                            int has_frame_cb = (s->pending_frame_cb != 0 || s->committed_frame_cb != 0);
                            if (w->mb_buf) {
                                /* Preserve original wait timestamp so continuous commits cannot starve the 50 ms fallback. */
                                uint32_t ts = w->mb_ts_ms;
                                win_mailbox_discard(c, w, 1);
                                w->mb_buf = s->pending_buf;
                                w->mb_buf->refs++;
                                w->mb_buf_id = s->pending_buf_id;
                                w->mb_sx = s->c_sx; w->mb_sy = s->c_sy;
                                w->mb_sw = s->c_sw; w->mb_sh = s->c_sh;
                                w->mb_has_frame_cb = has_frame_cb;
                                w->mb_ts_ms = ts;
                                deferred = 1;
                            } else {
                                int had_gpu = (w->gpu != NULL);
                                int32_t dx, dy, dw, dh;
                                win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                                ANativeWindow *nw = w->nw;
                                ANativeWindow_acquire(nw);
                                int done_fd = -1;
                                float hz = (float)g_disp_refresh_mhz / 1000.0f;
                                int max_busy = has_frame_cb ? 4 : 2;
                                int rc = wlgpu_present_rect_try(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                                                s->c_sx, s->c_sy, s->c_sw, s->c_sh,
                                                                s->pending_buf->gpu, max_busy, &done_fd);
                                ANativeWindow_release(nw);
                                if (rc == 1) {
                                    if (done_fd >= 0) {
                                        deferred = add_pending_rel(done_fd, cidx, s->pending_buf_id, s->pending_buf);
                                    }
                                    if (!c->dead) {
                                        presented = 1;
                                        if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                            s->stack_dirty = 1;
                                        }
                                    }
                                } else if (rc == WLGPU_PRESENT_BUSY) {
                                    w->mb_buf = s->pending_buf;
                                    w->mb_buf->refs++;
                                    w->mb_buf_id = s->pending_buf_id;
                                    w->mb_sx = s->c_sx; w->mb_sy = s->c_sy;
                                    w->mb_sw = s->c_sw; w->mb_sh = s->c_sh;
                                    w->mb_has_frame_cb = has_frame_cb;
                                    w->mb_ts_ms = now_ms();
                                    deferred = 1;
                                }
                            }
                        } else {
                            win_mailbox_discard(c, w, 1);
                            int had_gpu = (w->gpu != NULL);
                            int32_t dx, dy, dw, dh;
                            win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
                            ANativeWindow *nw = w->nw;
                            ANativeWindow_acquire(nw);
                            float hz = (float)g_disp_refresh_mhz / 1000.0f;
                            present_shm_layer(c, &w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                              s->pending_buf, s->c_sx, s->c_sy, s->c_sw, s->c_sh, 1);
                            ANativeWindow_release(nw);
                            if (!c->dead) {
                                presented = 1;
                                if (!had_gpu && w->gpu && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                                    s->stack_dirty = 1;
                                }
                            }
                        }
                    } else {
                        win_mailbox_discard(c, w, 1);
                    }
                    if (!deferred) release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL;
                    s->pending_buf_id = 0;
                    s->has_pending_buf = 0;
                }
                if (c->dead) break;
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
                if (geom_changed || (!presented && dst_changed)) restack_and_sync_tree(c, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    if (w->nw) queue_cb(CB_VSYNC, w->win_id, NULL, NULL);
                }
            } else if (s->popup_idx >= 0) {
                struct wl_popup *p = &g_popups[s->popup_idx];
                if (!p->done_sent && !p->mapped) {
                    p->mapped = 1;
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
                int presented = 0;
                if (s->has_pending_buf) {
                    if (s->pending_buf && !p->done_sent) {
                        s->c_bw = s->pending_buf->w; s->c_bh = s->pending_buf->h;
                        if (p->nw) {
                            present_popup_buf(c, cidx, p, s->pending_buf, s->pending_buf_id,
                                              s->c_sx, s->c_sy, s->c_sw, s->c_sh);
                            presented = 1;
                        } else {
                            /* Hold initial popup frame until Android PopupWindow's SurfaceView attaches */
                            popup_release_held(c, p);
                            p->held_buf = s->pending_buf;
                            p->held_buf->refs++;
                            p->held_buf_id = s->pending_buf_id;
                            p->held_sx = s->c_sx; p->held_sy = s->c_sy;
                            p->held_sw = s->c_sw; p->held_sh = s->c_sh;
                            p->has_held = 1;
                        }
                    } else {
                        release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
                    }
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                }
                commit_child_subsurfaces(c, cidx, s, 0);
                if (geom_changed || (!presented && dst_changed)) restack_and_sync_tree(c, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    if (p->nw && g_wins[p->win_idx].in_use) {
                        queue_cb(CB_VSYNC, g_wins[p->win_idx].win_id, NULL, NULL);
                    }
                }
            } else if (s->sub) {
                /* Desynchronized subsurface: apply immediately */
                if (s->has_pending_buf) {
                    present_sub_buffer(c, cidx, s, s->pending_buf, s->pending_buf_id);
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL; s->pending_buf_id = 0; s->has_pending_buf = 0;
                } else if (dst_changed) {
                    struct surf_host h;
                    if (find_surf_host(c, s, &h)) restack_and_sync_tree(c, h.root, 0);
                }
                commit_child_subsurfaces(c, cidx, s, 0);
                if (s->pending_frame_cb) {
                    if (s->committed_frame_cb) send_callback_done(c, s->committed_frame_cb, now_ms());
                    s->committed_frame_cb = s->pending_frame_cb;
                    s->pending_frame_cb = 0;
                    struct surf_host h;
                    if (find_surf_host(c, s, &h) && h.nw && h.win_id > 0) {
                        queue_cb(CB_VSYNC, h.win_id, NULL, NULL);
                    }
                }
            } else {
                /* Unassigned surface (e.g. cursor): release buffer & fire frame immediately */
                if (s->has_pending_buf) {
                    release_buf_if_live(c, s->pending_buf_id, s->pending_buf);
                    buf_unref(s->pending_buf);
                    s->pending_buf = NULL;
                    s->pending_buf_id = 0;
                    s->has_pending_buf = 0;
                }
                if (s->pending_frame_cb) {
                    send_callback_done(c, s->pending_frame_cb, now_ms());
                    s->pending_frame_cb = 0;
                }
            }
        } else if (op == 8) { /* set_buffer_scale */
            int32_t sc = rd_i32(&r);
            if (r.ok && sc > 0) { s->p_scale = sc; s->has_pending_scale = 1; }
        } else if (op == 10) { /* offset(x, y) (v5) */
            (void)rd_i32(&r); (void)rd_i32(&r);
        }
        break;
    }

    case OBJ_XDG_BASE:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_positioner */
            uint32_t pid = rd_u32(&r);
            if (!r.ok) return;
            struct xdg_pos *pos = calloc(1, sizeof(*pos));
            if (!pos) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, pid, OBJ_XDG_POS, o->ver, pos, 0)) free(pos);
        } else if (op == 2) { /* get_xdg_surface(id, surface) */
            uint32_t xid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !so || so->type != OBJ_SURFACE) {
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
                int32_t w = rd_i32(&r), h = rd_i32(&r);
                if (r.ok) {
                    if (w <= 0 || h <= 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->w = w; pos->h = h;
                }
            } else if (op == 2) { /* set_anchor_rect(x, y, w, h) */
                int32_t x = rd_i32(&r), y = rd_i32(&r), w = rd_i32(&r), h = rd_i32(&r);
                if (r.ok) {
                    if (w < 0 || h < 0) { send_error(c, oid, 0, "invalid_input"); return; }
                    pos->ax = x; pos->ay = y; pos->aw = w; pos->ah = h;
                }
            } else if (op == 3) {
                uint32_t a = rd_u32(&r); if (r.ok) pos->anchor = a;
            } else if (op == 4) {
                uint32_t g = rd_u32(&r); if (r.ok) pos->gravity = g;
            } else if (op == 5) {
                uint32_t ca = rd_u32(&r); if (r.ok) pos->constraint = ca;
            } else if (op == 6) {
                int32_t ox = rd_i32(&r), oy = rd_i32(&r);
                if (r.ok) { pos->ox = ox; pos->oy = oy; }
            } else if (op == 7) { /* set_reactive (v3) */
            } else if (op == 8) { /* set_parent_size (v3) */
                (void)rd_i32(&r); (void)rd_i32(&r);
            } else if (op == 9) { /* set_parent_configure (v3) */
                (void)rd_u32(&r);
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
            uint32_t tid = rd_u32(&r);
            if (!r.ok || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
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
            s->win_idx = wi;
            s->has_role = 1;
            obj_set(c, tid, OBJ_XDG_TOPLEVEL, o->ver, w, (uint32_t)wi);
        } else if (op == 2) { /* get_popup(id, parent?, positioner) */
            uint32_t pid = rd_u32(&r), parent_xid = rd_u32(&r), pos_id = rd_u32(&r);
            if (!r.ok || !pid || !s || s->has_role) { send_error(c, oid, 2, "already has role"); return; }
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
            s->popup_idx = pi;
            s->has_role = 1;
            obj_set(c, pid, OBJ_XDG_POPUP, o->ver, p, (uint32_t)pi);
            send_frac_scale(c, s);
        } else if (op == 3 && s) { /* set_window_geometry(x, y, w, h) */
            int32_t gx = rd_i32(&r), gy = rd_i32(&r), gw = rd_i32(&r), gh = rd_i32(&r);
            if (r.ok && gw > 0 && gh > 0) {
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
            (void)rd_u32(&r); (void)rd_u32(&r);
            if (r.ok && p && !p->done_sent) {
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
            uint32_t pos_id = rd_u32(&r), token = rd_u32(&r);
            struct wl_obj *pso = obj_get(c, pos_id);
            struct xdg_pos *pos = (pso && pso->type == OBJ_XDG_POS) ? (struct xdg_pos *)pso->ptr : NULL;
            if (!r.ok || !p || p->done_sent || !g_wins[p->win_idx].in_use) break;
            if (!pos || pos->w <= 0 || pos->h <= 0) {
                send_error(c, oid, 0, "invalid_positioner");
                return;
            }
            place_popup(p, pos);
            wl_send_raw(c, p->popup_obj_id, 2, &token, 4, -1); /* xdg_popup.repositioned */
            send_popup_configure(c, p);
            if (p->mapped) {
                queue_cb_ints(CB_POPUP_UPDATE, p->popup_id, 0, p->phys_x, p->phys_y, p->phys_w, p->phys_h);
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
            uint32_t ptid = rd_u32(&r);
            if (!r.ok || !w || !w->in_use) break;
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
            const char *t = rd_str(&r);
            if (r.ok && w && w->in_use) {
                snprintf(w->title, sizeof(w->title), "%s", t);
                if (w->mapped) queue_cb(CB_TITLE, w->win_id, w->title, NULL);
            }
        } else if (op == 3) { /* set_app_id */
            const char *a = rd_str(&r);
            if (r.ok && w && w->in_use) {
                snprintf(w->app_id, sizeof(w->app_id), "%s", a);
                if (w->mapped) queue_cb(CB_APP_ID, w->win_id, w->app_id, NULL);
            }
        }
        break;
    }

    case OBJ_DECO_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_toplevel_decoration(id, toplevel) */
            uint32_t did = rd_u32(&r), tid = rd_u32(&r);
            struct wl_obj *to = obj_get(c, tid);
            if (!r.ok || !to || to->type != OBJ_XDG_TOPLEVEL) return;
            struct wl_win *w = (struct wl_win *)to->ptr;
            if (w && w->in_use) w->deco_id = did;
            obj_set(c, did, OBJ_DECO, 1, w, tid);
        }
        break;

    case OBJ_DECO: {
        struct wl_win *w = (struct wl_win *)o->ptr;
        if (op == 0) {
            if (w && w->in_use && w->deco_id == oid) w->deco_id = 0;
            obj_del(c, oid, 1);
        } else if (op == 1 || op == 2) { /* set_mode / unset_mode -> always prefer SSD */
            if (w && w->in_use && w->configured) {
                struct msg_buf dm = {.n = 0};
                mb_u32(&dm, 2); /* server_side */
                wl_send_raw(c, oid, 0, dm.b, dm.n, -1);
                struct msg_buf sm = {.n = 0};
                mb_u32(&sm, next_serial());
                wl_send_raw(c, w->xdg_surf_id, 0, sm.b, sm.n, -1);
            }
        }
        break;
    }

    case OBJ_SEAT:
        if (op == 0) { /* get_pointer */
            uint32_t pid = rd_u32(&r);
            if (r.ok) obj_set(c, pid, OBJ_POINTER, o->ver, NULL, 0);
        } else if (op == 1) { /* get_keyboard */
            uint32_t kid = rd_u32(&r);
            if (r.ok && obj_set(c, kid, OBJ_KEYBOARD, o->ver, NULL, 0)) {
                if (g_keymap_fd >= 0) {
                    struct msg_buf km = {.n = 0};
                    mb_u32(&km, 1); /* xkb_v1 */
                    mb_u32(&km, (uint32_t)MIN_XKB_KEYMAP_SIZE);
                    wl_send_raw(c, kid, 0, km.b, km.n, g_keymap_fd);
                }
                if (o->ver >= 4) {
                    struct msg_buf rm = {.n = 0};
                    mb_i32(&rm, 25); mb_i32(&rm, 400);
                    wl_send_raw(c, kid, 5, rm.b, rm.n, -1);
                }
            }
        } else if (op == 2) { /* get_touch */
            uint32_t tid = rd_u32(&r);
            if (r.ok) obj_set(c, tid, OBJ_TOUCH, o->ver, NULL, 0);
        } else if (op == 3) {
            obj_del(c, oid, 1);
        }
        break;

    case OBJ_POINTER:
        if (op == 1) {
            ptr_on_pointer_release(c, oid);
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_KEYBOARD:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_TOUCH:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_OUTPUT:
        if (op == 0) obj_del(c, oid, 1);
        break;
    case OBJ_SUBCOMP:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_subsurface(id, surface, parent) */
            uint32_t id = rd_u32(&r), sid = rd_u32(&r), pid = rd_u32(&r);
            if (!r.ok || !id) return;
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
            sub_detach_and_free(c, sub);
            obj_del(c, oid, 1);
        } else if (sub && sub->surf_id) {
            if (op == 1) { /* set_position(x, y) */
                int32_t x = rd_i32(&r), y = rd_i32(&r);
                if (r.ok) { sub->p_x = x; sub->p_y = y; sub->has_p_pos = 1; }
            } else if (op == 2 || op == 3) { /* place_above / place_below(sibling) */
                uint32_t sib = rd_u32(&r);
                if (!r.ok) return;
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
                if (s && was && !sub_is_eff_sync(c, s) && sub->has_cached) {
                    apply_sub_cached(c, cidx, s, 0);
                }
            }
        }
        break;
    }
    case OBJ_DATA_MGR:
        if (op == 0) { /* create_data_source(id) */
            uint32_t id = rd_u32(&r);
            if (!r.ok || !id) return;
            struct wl_data_src *ds = calloc(1, sizeof(*ds));
            if (!ds) { send_error(c, 1, 2, "oom"); return; }
            if (!obj_set(c, id, OBJ_DATA_SRC, o->ver, ds, o->aux)) free(ds);
        } else if (op == 1) { /* get_data_device(id, seat) */
            uint32_t id = rd_u32(&r);
            (void)rd_u32(&r);
            if (r.ok && id && obj_set(c, id, OBJ_DATA_DEV, o->ver, NULL, o->aux)) {
                if (o->aux) send_selection_to_dev(c, id, 1);
                else if (c->focused_kb_surf) send_selection_to_client(c, 1);
            }
        } else if (op == 2 && o->aux) { /* ext_data_control_manager_v1.destroy */
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_DATA_DEV: {
        int is_dc = (o->aux != 0);
        if (!is_dc && op == 0) { /* start_drag(source?, origin, icon?, serial) - shortcut: cancel guest-initiated DnD immediately */
            uint32_t src_id = rd_u32(&r);
            (void)rd_u32(&r); (void)rd_u32(&r); (void)rd_u32(&r);
            if (r.ok && src_id) cancel_data_src(c, src_id);
        } else if ((!is_dc && op == 1) || (is_dc && op == 0)) { /* set_selection(source?[, serial]) */
            uint32_t src_id = rd_u32(&r);
            if (!is_dc) (void)rd_u32(&r);
            if (!r.ok) return;
            if (!is_dc && !c->focused_kb_surf) {
                if (src_id) cancel_data_src(c, src_id);
                break;
            }
            if (src_id == 0) {
                cancel_client_selection_source();
                clip_read_abort();
                free(g_host_clip); g_host_clip = NULL; g_host_clip_len = 0; g_host_clip_gen = 0;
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
        } else if (is_dc && op == 2) { /* set_primary_selection(source?) - shortcut: primary selection unsupported */
            uint32_t src_id = rd_u32(&r);
            if (r.ok && src_id) cancel_data_src(c, src_id);
        } else if ((!is_dc && op == 2) || (is_dc && op == 1)) {
            if (!is_dc && g_dnd.active && g_dnd.client_idx == cidx && g_dnd.data_dev_id == oid) {
                dnd_hover_cancel(0);
            }
            obj_del(c, oid, 1); /* release / destroy */
        }
        break;
    }
    case OBJ_DATA_SRC: {
        struct wl_data_src *ds = (struct wl_data_src *)o->ptr;
        if (op == 0 && ds) { /* offer(mime_type) */
            const char *mime = rd_str(&r);
            if (r.ok && mime[0] && ds->nmimes < MAX_MIMES) {
                int dup = 0;
                for (int i = 0; i < ds->nmimes; i++) if (strcmp(ds->mimes[i], mime) == 0) { dup = 1; break; }
                if (!dup) {
                    snprintf(ds->mimes[ds->nmimes++], MAX_MIME_LEN, "%s", mime);
                    if (g_sel.kind == 1 && g_sel.src_cidx == cidx && g_sel.src_id == oid &&
                        g_sel.nmimes < MAX_MIMES) {
                        snprintf(g_sel.mimes[g_sel.nmimes++], MAX_MIME_LEN, "%s", mime);
                        maybe_start_clip_sync();
                    }
                }
            }
        } else if (op == 1) { /* destroy */
            on_data_source_gone(cidx, oid);
            free(ds);
            obj_del(c, oid, 1);
        }
        break;
    }
    case OBJ_DMABUF:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* create_params */
            uint32_t pid = rd_u32(&r);
            if (!r.ok || !pid) break;
            struct dmabuf_params *dp = calloc(1, sizeof(*dp));
            if (!dp) { send_error(c, 1, 2, "oom"); return; }
            dp->fd = -1;
            if (!obj_set(c, pid, OBJ_DMABUF_PARAMS, o->ver, dp, 0)) free(dp);
        }
        break;
    case OBJ_DMABUF_PARAMS: {
        struct dmabuf_params *dp = (struct dmabuf_params *)o->ptr;
        if (op == 0) { /* destroy */
            if (dp) { if (dp->fd >= 0) close(dp->fd); free(dp); }
            obj_del(c, oid, 1);
        } else if (op == 1) { /* add(fd, plane_idx, offset, stride, mod_hi, mod_lo) */
            int fd = pop_in_fd(c);
            uint32_t plane = rd_u32(&r), off = rd_u32(&r), st = rd_u32(&r);
            uint32_t mhi = rd_u32(&r), mlo = rd_u32(&r);
            if (!r.ok || !dp || fd < 0 || plane != 0 || dp->fd >= 0) {
                if (fd >= 0) close(fd);
                if (dp) dp->bad = 1;
                break;
            }
            dp->fd = fd; dp->offset = off; dp->stride = st;
            dp->modifier = ((uint64_t)mhi << 32) | mlo;
        } else if (op == 2) { /* create (v1 async server-allocated id) - shortcut: reject, clients on v3 use create_immed */
            if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
            wl_send_raw(c, oid, 1, NULL, 0, -1); /* failed */
        } else if (op == 3) { /* create_immed(buffer_id, w, h, format, flags) */
            uint32_t bid = rd_u32(&r);
            int32_t w = rd_i32(&r), h = rd_i32(&r);
            uint32_t fmt = rd_u32(&r);
            (void)rd_u32(&r); /* flags */
            if (!r.ok || !dp || dp->bad || dp->fd < 0 || w <= 0 || h <= 0) {
                if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
                send_error(c, oid, 2, "invalid dmabuf params");
                return;
            }
            int fd = dp->fd; dp->fd = -1;
            struct wlgpu_buf *gb = wlgpu_import_dmabuf(fd, (uint32_t)w, (uint32_t)h,
                                                       dp->offset, dp->stride, fmt, dp->modifier);
            if (!gb) { send_error(c, oid, 3, "dmabuf import failed"); return; }
            struct shm_buf *b = calloc(1, sizeof(*b));
            if (!b) { wlgpu_free_dmabuf(gb); send_error(c, 1, 2, "oom"); return; }
            b->refs = 1; b->is_dmabuf = 1; b->gpu = gb; b->w = (uint32_t)w; b->h = (uint32_t)h;
            if (!obj_set(c, bid, OBJ_BUFFER, 1, b, 0)) buf_unref(b);
        }
        break;
    }
    case OBJ_FRAC_SCALE_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_fractional_scale(id, surface) */
            uint32_t fid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !fid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->frac_scale_id) { send_error(c, oid, 0, "fractional_scale_exists"); return; }
            struct wl_win *w = (s->win_idx >= 0 && g_wins[s->win_idx].in_use) ? &g_wins[s->win_idx] : NULL;
            int32_t old_eff = w ? win_eff_scale120(c, w) : 0;
            if (obj_set(c, fid, OBJ_FRAC_SCALE, 1, NULL, sid)) {
                s->frac_scale_id = fid;
                s->last_frac_scale = 0;
                send_frac_scale(c, s);
                if (w && w->configured && win_eff_scale120(c, w) != old_eff) {
                    on_win_eff_scale_changed(c, w, s);
                }
            }
        }
        break;
    case OBJ_FRAC_SCALE:
        if (op == 0) {
            struct wl_obj *so = obj_get(c, o->aux);
            if (so && so->type == OBJ_SURFACE && so->ptr) {
                struct wl_surf *s = (struct wl_surf *)so->ptr;
                if (s->frac_scale_id == oid) {
                    struct wl_win *w = (s->win_idx >= 0 && g_wins[s->win_idx].in_use) ? &g_wins[s->win_idx] : NULL;
                    int32_t old_eff = w ? win_eff_scale120(c, w) : 0;
                    s->frac_scale_id = 0;
                    s->last_frac_scale = 0;
                    if (w && w->configured && win_eff_scale120(c, w) != old_eff) {
                        on_win_eff_scale_changed(c, w, s);
                    }
                }
            }
            obj_del(c, oid, 1);
        }
        break;
    case OBJ_VIEWPORTER:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_viewport(id, surface) */
            uint32_t vid = rd_u32(&r), sid = rd_u32(&r);
            struct wl_obj *so = obj_get(c, sid);
            if (!r.ok || !vid || !so || so->type != OBJ_SURFACE || !so->ptr) return;
            struct wl_surf *s = (struct wl_surf *)so->ptr;
            if (s->viewport_id) { send_error(c, oid, 0, "viewport_exists"); return; }
            if (obj_set(c, vid, OBJ_VIEWPORT, 1, NULL, sid)) s->viewport_id = vid;
        }
        break;
    case OBJ_VIEWPORT: {
        struct wl_obj *so = obj_get(c, o->aux);
        struct wl_surf *s = (so && so->type == OBJ_SURFACE && so->ptr &&
                             ((struct wl_surf *)so->ptr)->viewport_id == oid)
                            ? (struct wl_surf *)so->ptr : NULL;
        if (op == 0) {
            if (s) {
                s->viewport_id = 0;
                s->has_pending_src = 1;
                s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
                s->has_pending_dst = 1;
                s->p_dw = s->p_dh = 0;
            }
            obj_del(c, oid, 1);
        } else if (!s) {
            send_error(c, oid, 3, "no_surface");
        } else if (op == 1) { /* set_source(fixed x, y, w, h) */
            int32_t fx = rd_i32(&r), fy = rd_i32(&r), fw = rd_i32(&r), fh = rd_i32(&r);
            if (!r.ok) return;
            if (fx == -256 && fy == -256 && fw == -256 && fh == -256) {
                s->has_pending_src = 1; s->p_sx = s->p_sy = s->p_sw = s->p_sh = 0;
            } else if (fx >= 0 && fy >= 0 && fw > 0 && fh > 0) {
                s->has_pending_src = 1;
                s->p_sx = fx >> 8; s->p_sy = fy >> 8;
                s->p_sw = (fw + 128) >> 8; s->p_sh = (fh + 128) >> 8;
                if (s->p_sw < 1) s->p_sw = 1;
                if (s->p_sh < 1) s->p_sh = 1;
            } else {
                send_error(c, oid, 0, "bad_value");
            }
        } else if (op == 2) { /* set_destination(int w, h) */
            int32_t dw = rd_i32(&r), dh = rd_i32(&r);
            if (!r.ok) return;
            if (dw == -1 && dh == -1) {
                s->has_pending_dst = 1; s->p_dw = s->p_dh = 0;
            } else if (dw > 0 && dh > 0) {
                s->has_pending_dst = 1; s->p_dw = dw; s->p_dh = dh;
            } else {
                send_error(c, oid, 0, "bad_value");
            }
        }
        break;
    }
    case OBJ_TEXT_INPUT_MGR:
        if (op == 0) {
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_text_input(id, seat) */
            uint32_t tid = rd_u32(&r);
            (void)rd_u32(&r);
            if (!r.ok || !tid) return;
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
            const char *txt = rd_str(&r);
            int32_t cur = rd_i32(&r), anc = rd_i32(&r);
            if (!r.ok) return;
            size_t len = strlen(txt);
            if (len > 4000) len = utf8_clamp((const uint8_t *)txt, len, 4000);
            free(ti->p_surr);
            ti->p_surr = len > 0 ? malloc(len) : NULL;
            if (ti->p_surr && len > 0) memcpy(ti->p_surr, txt, len);
            ti->p_surr_len = ti->p_surr ? len : 0;
            ti->p_cursor = cur; ti->p_anchor = anc;
            ti->has_p_surr = 1;
        } else if (op == 4) { /* set_text_change_cause */
            uint32_t cause = rd_u32(&r);
            if (r.ok) ti->p_cause = cause;
        } else if (op == 5) { /* set_content_type(hint, purpose) */
            uint32_t hint = rd_u32(&r), purpose = rd_u32(&r);
            if (r.ok) { ti->p_hint = hint; ti->p_purpose = purpose; ti->has_p_content = 1; }
        } else if (op == 6) { /* set_cursor_rectangle(x, y, w, h) */
            int32_t cx = rd_i32(&r), cy = rd_i32(&r), cw = rd_i32(&r), ch = rd_i32(&r);
            if (r.ok && cw >= 0 && ch >= 0) {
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
                if (re_en || !ti->enabled) ti->has_cur = 0;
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
    case OBJ_ACTIVATION:
        if (op == 0) { /* destroy */
            obj_del(c, oid, 1);
        } else if (op == 1) { /* get_activation_token(id) */
            uint32_t tid = rd_u32(&r);
            if (r.ok && tid) obj_set(c, tid, OBJ_ACTIVATION_TOKEN, 1, NULL, 0);
        } else if (op == 2) { /* activate(token, surface) */
            const char *tok = rd_str(&r);
            uint32_t sid = rd_u32(&r);
            if (!r.ok || !tok || !tok[0] || !sid) break;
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
            if (op == 0) { (void)rd_u32(&r); (void)rd_u32(&r); }      /* set_serial(serial, seat) */
            else if (op == 1) { (void)rd_str(&r); }                   /* set_app_id(app_id) */
            else if (op == 2) { (void)rd_u32(&r); }                   /* set_surface(surface) */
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

    case OBJ_TABLET_MGR:
        if (op == 0) { /* get_tablet_seat(new_id tablet_seat, object seat) */
            uint32_t tsid = rd_u32(&r);
            (void)rd_u32(&r); /* seat */
            if (r.ok && tsid && obj_set(c, tsid, OBJ_TABLET_SEAT, o->ver, NULL, 0)) {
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
            uint32_t rpid = rd_u32(&r), pid = rd_u32(&r);
            struct wl_obj *po = obj_get(c, pid);
            if (!r.ok || !rpid || !po || po->type != OBJ_POINTER) {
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
            uint32_t cid = rd_u32(&r), sid = rd_u32(&r), pid = rd_u32(&r), rid = rd_u32(&r), life = rd_u32(&r);
            if (!r.ok || !cid) return;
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
        }
        break;

    case OBJ_LOCKED_PTR:
    case OBJ_CONFINED_PTR: {
        struct wl_ptr_constraint *pc = (struct wl_ptr_constraint *)o->ptr;
        int is_lock = (o->type == OBJ_LOCKED_PTR);
        if (op == 0) { /* destroy */
            if (pc) {
                if (pc->active) ptr_constraint_deactivate(c, pc, 0, 1);
                free(pc);
            }
            obj_del(c, oid, 1);
        } else if (is_lock && op == 1 && pc) { /* set_cursor_position_hint(fixed sx, fixed sy) */
            int32_t sx = rd_i32(&r), sy = rd_i32(&r);
            if (r.ok) {
                pc->p_hint_fx = sx;
                pc->p_hint_fy = sy;
                pc->has_pending_hint = 1;
            }
        } else if (((is_lock && op == 2) || (!is_lock && op == 1)) && pc) { /* set_region(region?) */
            uint32_t rid = rd_u32(&r);
            if (!r.ok) return;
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

    default:
        break;
    }
}

