#include "wlbridge_priv.h"

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
JavaVM *g_jvm;
jclass g_cls;
jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
jmethodID g_mid_popup_open, g_mid_popup_close, g_mid_popup_update, g_mid_popup_raise;
jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;

int g_running;
int g_listen_fd = -1;
int g_wake_fd = -1;
pthread_t g_thread;
char g_sock_path[256];
int32_t g_disp_w = 1920, g_disp_h = 1080, g_disp_mm_w = 240, g_disp_mm_h = 150;
int32_t g_disp_scale120 = 240, g_disp_refresh_mhz = 60000;
int g_next_win_id = 1;
int g_next_popup_id = 1;
uint32_t g_popup_order = 1;
char g_act_tokens[MAX_ACT_TOKENS][32];
int g_act_tok_next;
uint32_t g_act_tok_seq;
int g_keymap_fd = -1;

struct wl_client g_clients[MAX_CLIENTS];
struct wl_win g_wins[MAX_WINS];
struct wl_popup g_popups[MAX_POPUPS];
struct java_cb g_cbs[MAX_CBS];
int g_ncbs;
struct pending_rel g_rels[MAX_PENDING_RELS];
int g_nrels;

struct wl_sel g_sel;
uint8_t *g_host_clip;
size_t g_host_clip_len;
uint32_t g_host_clip_gen;
struct clip_read g_clip_read = { .fd = -1 };
struct clip_write g_clip_writes[MAX_CLIP_WRITES];
int g_nclip_writes;
struct wl_dnd_hover g_dnd;
struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];

void wake_server(void) {
    int fd = __atomic_load_n(&g_wake_fd, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        uint64_t one = 1;
        ssize_t r = write(fd, &one, sizeof(one));
        (void)r;
    }
}

static struct java_cb *alloc_cb(enum cb_kind kind, int win_id) {
    if (g_ncbs >= MAX_CBS) return NULL;
    struct java_cb *cb = &g_cbs[g_ncbs++];
    memset(cb, 0, sizeof(*cb));
    cb->kind = kind;
    cb->win_id = win_id;
    return cb;
}

void queue_cb(enum cb_kind kind, int win_id, const char *a, const char *b) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    if (a) snprintf(cb->a, sizeof(cb->a), "%s", a);
    if (b) snprintf(cb->b, sizeof(cb->b), "%s", b);
}

void queue_cb_ints(enum cb_kind kind, int win_id, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i4) {
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) return;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2; cb->i3 = i3; cb->i4 = i4;
}

void queue_cb_bytes(enum cb_kind kind, int win_id, const uint8_t *data, size_t len,
                    int32_t i0, int32_t i1, int32_t i2) {
    uint8_t *cp = NULL;
    if (len > 0 && data) {
        cp = malloc(len);
        if (!cp) return;
        memcpy(cp, data, len);
    }
    struct java_cb *cb = alloc_cb(kind, win_id);
    if (!cb) { free(cp); return; }
    cb->bytes = cp;
    cb->blen = len;
    cb->i0 = i0; cb->i1 = i1; cb->i2 = i2;
}

static jbyteArray to_jbytes(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr && len > 0 && data) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
    return arr;
}

void drain_cbs(JNIEnv *env) {
    struct java_cb local[MAX_CBS];
    int n = 0;
    pthread_mutex_lock(&g_lock);
    n = g_ncbs;
    if (n > 0) {
        memcpy(local, g_cbs, (size_t)n * sizeof(local[0]));
        g_ncbs = 0;
    }
    pthread_mutex_unlock(&g_lock);

    for (int i = 0; i < n; i++) {
        if (!env || !g_cls) { free(local[i].bytes); continue; }
        switch (local[i].kind) {
        case CB_OPEN: {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            jstring ja = (*env)->NewStringUTF(env, local[i].b);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_open, (jint)local[i].win_id, jt, ja);
            (*env)->DeleteLocalRef(env, jt);
            (*env)->DeleteLocalRef(env, ja);
            break;
        }
        case CB_CLOSE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_close, (jint)local[i].win_id);
            break;
        case CB_TITLE: {
            jstring jt = (*env)->NewStringUTF(env, local[i].a);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_title, (jint)local[i].win_id, jt);
            (*env)->DeleteLocalRef(env, jt);
            break;
        }
        case CB_APP_ID: {
            jstring ja = (*env)->NewStringUTF(env, local[i].a);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_app_id, (jint)local[i].win_id, ja);
            (*env)->DeleteLocalRef(env, ja);
            break;
        }
        case CB_ACTIVATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_activate, (jint)local[i].win_id);
            break;
        case CB_PARENT:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_parent, (jint)local[i].win_id, (jint)local[i].i0);
            break;
        case CB_CLIENT_SIZE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_client_size, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1);
            break;
        case CB_VSYNC:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_vsync, (jint)local[i].win_id);
            break;
        case CB_POPUP_OPEN:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_open, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2,
                                         (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_POPUP_CLOSE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_close, (jint)local[i].win_id);
            break;
        case CB_POPUP_UPDATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_update, (jint)local[i].win_id,
                                         (jint)local[i].i1, (jint)local[i].i2, (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_POPUP_RAISE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_popup_raise, (jint)local[i].win_id);
            break;
        case CB_CLIP_SET: {
            jbyteArray jb = to_jbytes(env, local[i].bytes, local[i].blen);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_clip_set, jb);
            if (jb) (*env)->DeleteLocalRef(env, jb);
            break;
        }
        case CB_IME_STATE:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_state, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2,
                                         (jint)local[i].i3, (jint)local[i].i4);
            break;
        case CB_IME_SURR: {
            jbyteArray jb = to_jbytes(env, local[i].bytes, local[i].blen);
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_surr, (jint)local[i].win_id, jb,
                                         (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2);
            if (jb) (*env)->DeleteLocalRef(env, jb);
            break;
        }
        case CB_IME_CURSOR:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ime_cursor, (jint)local[i].win_id,
                                         (jint)local[i].i0, (jint)local[i].i1,
                                         (jint)local[i].i2, (jint)local[i].i3);
            break;
        case CB_PTR_LOCK:
            (*env)->CallStaticVoidMethod(env, g_cls, g_mid_ptr_lock,
                                         (jint)local[i].win_id, local[i].i0 ? JNI_TRUE : JNI_FALSE);
            break;
        }
        free(local[i].bytes);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
    }
}

/* Route wl_shm through ASurfaceControl on API 29+ so the host SurfaceView BLAST layer never
 * gets a buffer-to-display scale transform that would distort child subsurface coordinates. */
void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float hz, struct shm_buf *b,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       int allow_nw_fallback) {
    if (!c || !c->in_use || c->dead || !nw || !b || !b->pool || !b->pool->data) return;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)b->pool->size) return;
    int rc = 0;
    if (wlgpu_has_sc()) {
        rc = wlgpu_present_shm(layer, nw, dx, dy, dw, dh, z_order, hz, b->format == 1,
                               b->pool->data + b->offset, b->stride, b->w, b->h, sx, sy, sw, sh);
    } else if (allow_nw_fallback) {
        rc = blit_shm_to_window(nw, b, sx, sy, sw, sh);
    }
    if (rc < 0) {
        LOGW("SIGBUS reading wl_shm buffer (%ux%u stride=%u offset=%u pool=%zu); disconnecting client",
             b->w, b->h, b->stride, b->offset, b->pool->size);
        if (c && c->in_use && !c->dead) send_error(c, 1, 3, "truncated shm pool");
    }
}

int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf) {
    if (g_nrels < MAX_PENDING_RELS) {
        buf->refs++;
        g_rels[g_nrels++] = (struct pending_rel){ .fd = fd, .cidx = cidx, .buf_id = buf_id, .buf = buf };
        return 1;
    }
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, 200);
    close(fd);
    return 0;
}

void client_destroy(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    if (!c->in_use) return;
    dnd_on_client_destroy(cidx);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].client_idx == cidx) destroy_popup(&g_popups[i], 1);
    }
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && g_wins[i].client_idx == cidx) destroy_win(&g_wins[i], 1);
    }
    on_data_source_gone(cidx, 0);
    for (int i = 0; i < g_nrels; i++) {
        if (g_rels[i].cidx == cidx) g_rels[i].cidx = -1;
    }
    if (c->objs) {
        for (uint32_t i = 1; i < c->objs_hi; i++) {
            uint8_t t = c->objs[i].type;
            void *p = c->objs[i].ptr;
            if (t == OBJ_SHM_POOL) pool_unref((struct shm_pool *)p);
            else if (t == OBJ_BUFFER) buf_unref((struct shm_buf *)p);
            else if (t == OBJ_REGION || t == OBJ_XDG_POS || t == OBJ_DATA_SRC ||
                     t == OBJ_LOCKED_PTR || t == OBJ_CONFINED_PTR) free(p);
            else if (t == OBJ_SUBSURFACE && p) {
                struct wl_sub *sub = (struct wl_sub *)p;
                buf_unref(sub->cached_buf);
                free(sub);
            } else if (t == OBJ_TEXT_INPUT && p) {
                struct wl_text_input *ti = (struct wl_text_input *)p;
                free(ti->p_surr);
                free(ti);
            } else if (t == OBJ_SURFACE && p) {
                struct wl_surf *s = (struct wl_surf *)p;
                wlgpu_win_destroy(&s->sub_layer);
                free(s->p_stack.ids);
                free(s->c_stack.ids);
                buf_unref(s->pending_buf);
                free(s);
            } else if (t == OBJ_DMABUF_PARAMS && p) {
                struct dmabuf_params *dp = (struct dmabuf_params *)p;
                if (dp->fd >= 0) close(dp->fd);
                free(dp);
            }
        }
        free(c->objs);
    }
    if (c->srv_objs) {
        for (int i = 0; i < MAX_SRV_OBJS; i++) free(c->srv_objs[i].tool);
        free(c->srv_objs);
    }
    for (int i = 0; i < c->in_nfds; i++) close(c->in_fds[i]);
    for (int i = 0; i < c->out_nfds; i++) close(c->out_fds[i].fd);
    free(c->in_buf);
    free(c->out_buf);
    if (c->fd >= 0) close(c->fd);
    memset(c, 0, sizeof(*c));
    c->fd = -1;
}

static void client_read(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    for (;;) {
        if (c->in_cap - c->in_len < 16384) {
            if (c->in_cap >= MAX_IN_BUF) { c->dead = 1; return; }
            size_t nc = c->in_cap ? c->in_cap * 2 : 65536;
            if (nc > MAX_IN_BUF) nc = MAX_IN_BUF;
            uint8_t *nb = realloc(c->in_buf, nc);
            if (!nb) { c->dead = 1; return; }
            c->in_buf = nb;
            c->in_cap = nc;
        }
        struct iovec iov = { .iov_base = c->in_buf + c->in_len, .iov_len = c->in_cap - c->in_len };
        char cbuf[CMSG_SPACE(sizeof(int) * 32)];
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);

        ssize_t n = recvmsg(c->fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            c->dead = 1;
            return;
        }
        if (n == 0) { c->dead = 1; return; }
        c->in_len += (size_t)n;

        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                int nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                int *fds = (int *)CMSG_DATA(cm);
                for (int i = 0; i < nf; i++) {
                    if (c->in_nfds < MAX_FDS) c->in_fds[c->in_nfds++] = fds[i];
                    else { close(fds[i]); c->dead = 1; }
                }
            }
        }
    }

    size_t off = 0;
    while (!c->dead && c->in_len - off >= 8) {
        uint32_t hdr[2];
        memcpy(hdr, c->in_buf + off, 8);
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xffff);
        if (sz < 8 || (sz & 3) != 0) { c->dead = 1; break; }
        if (c->in_len - off < sz) break;
        dispatch_msg(cidx, hdr[0], op, c->in_buf + off + 8, sz - 8);
        off += sz;
    }
    if (off > 0) {
        c->in_len -= off;
        if (c->in_len > 0) memmove(c->in_buf, c->in_buf + off, c->in_len);
    }
    client_flush(c);
}

static void drain_win_mailboxes(void) {
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->mb_buf) continue;
        struct wl_client *c = &g_clients[w->client_idx];
        if (!c->in_use || c->dead) {
            win_mailbox_discard(c, w, 0);
            continue;
        }
        if (!w->nw) {
            win_mailbox_discard(c, w, 1);
            client_flush(c);
            continue;
        }
        struct wl_surf *s = surf_get(c, w->surf_id);
        int had_gpu = (w->gpu != NULL);
        int32_t dx, dy, dw, dh;
        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
        float hz = (float)g_disp_refresh_mhz / 1000.0f;
        int done_fd = -1;
        uint32_t age = (uint32_t)(now_ms() - w->mb_ts_ms);
        int max_busy = (w->mb_has_frame_cb || (s && s->committed_frame_cb != 0)) ? 4 : 2;
        ANativeWindow *nw = w->nw;
        ANativeWindow_acquire(nw);
        int rc;
        if (age >= 50U) {
            rc = wlgpu_present_rect(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                    w->mb_sx, w->mb_sy, w->mb_sw, w->mb_sh,
                                    w->mb_buf->gpu, &done_fd);
        } else {
            rc = wlgpu_present_rect_try(&w->gpu, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                        w->mb_sx, w->mb_sy, w->mb_sw, w->mb_sh,
                                        w->mb_buf->gpu, max_busy, &done_fd);
        }
        ANativeWindow_release(nw);
        if (rc == WLGPU_PRESENT_BUSY) continue;

        struct shm_buf *mb = w->mb_buf;
        uint32_t mb_id = w->mb_buf_id;
        w->mb_buf = NULL;
        w->mb_buf_id = 0;
        w->mb_sx = w->mb_sy = w->mb_sw = w->mb_sh = 0;
        w->mb_has_frame_cb = 0;
        w->mb_ts_ms = 0;

        int deferred = 0;
        if (rc == 1) {
            if (done_fd >= 0) {
                deferred = add_pending_rel(done_fd, w->client_idx, mb_id, mb);
            }
            if (!had_gpu && w->gpu && s && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                s->stack_dirty = 1;
                restack_and_sync_tree(c, s, 0);
            }
        } else if (done_fd >= 0) {
            close(done_fd);
        }
        if (!deferred) {
            release_buf_if_live(c, mb_id, mb);
            client_flush(c);
        }
        buf_unref(mb);
    }
}

void *server_loop(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) return NULL;
    LOGI("Wayland server loop started on %s (%dx%d scale=%.3f %.1fHz)",
         g_sock_path, g_disp_w, g_disp_h, (double)g_disp_scale120 / 120.0,
         (double)g_disp_refresh_mhz / 1000.0);

    for (;;) {
        struct pollfd pfds[3 + MAX_CLIENTS + MAX_PENDING_RELS + MAX_CLIP_WRITES];
        int map[MAX_CLIENTS];
        int rel_map[MAX_PENDING_RELS];
        int cw_map[MAX_CLIP_WRITES];
        int nfds = 0, ncli = 0, nr = 0, ncw = 0, cr_idx = -1;
        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        pfds[nfds++] = (struct pollfd){ .fd = g_listen_fd, .events = POLLIN };
        pfds[nfds++] = (struct pollfd){ .fd = g_wake_fd, .events = POLLIN };
        for (int i = 0; i < MAX_CLIENTS; i++) {
            if (!g_clients[i].in_use) continue;
            if (g_clients[i].dead) { client_destroy(i); continue; }
            short ev = POLLIN;
            if (g_clients[i].out_len > 0 || g_clients[i].out_nfds > 0) ev |= POLLOUT;
            map[ncli++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clients[i].fd, .events = ev };
        }
        int rel_base = nfds;
        for (int i = 0; i < g_nrels; i++) {
            rel_map[nr++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_rels[i].fd, .events = POLLIN };
        }
        if (g_clip_read.fd >= 0) {
            cr_idx = nfds;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_read.fd, .events = POLLIN };
        }
        int cw_base = nfds;
        for (int i = 0; i < g_nclip_writes; i++) {
            cw_map[ncw++] = i;
            pfds[nfds++] = (struct pollfd){ .fd = g_clip_writes[i].fd, .events = POLLOUT };
        }
        int poll_ms = -1;
        for (int i = 0; i < MAX_WINS; i++) {
            if (g_wins[i].in_use && g_wins[i].mb_buf) { poll_ms = 50; break; }
        }
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);

        int pr = poll(pfds, (nfds_t)nfds, poll_ms);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        pthread_mutex_lock(&g_lock);
        if (!g_running) { pthread_mutex_unlock(&g_lock); break; }
        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            ssize_t r = read(g_wake_fd, &tmp, sizeof(tmp));
            (void)r;
        }
        /* Reap completed async GPU blit fences in reverse order before processing new reads */
        for (int i = nr - 1; i >= 0; i--) {
            if (!(pfds[rel_base + i].revents & (POLLIN | POLLERR | POLLHUP | POLLNVAL))) continue;
            int ri = rel_map[i];
            if (ri >= g_nrels) continue;
            struct pending_rel pr_ent = g_rels[ri];
            if (pr_ent.cidx >= 0) {
                struct wl_client *rc = &g_clients[pr_ent.cidx];
                if (rc->in_use && !rc->dead && pr_ent.buf_id) {
                    struct wl_obj *bo = obj_get(rc, pr_ent.buf_id);
                    if (bo && bo->type == OBJ_BUFFER && bo->ptr == pr_ent.buf) {
                        wl_send_raw(rc, pr_ent.buf_id, 0, NULL, 0, -1); /* wl_buffer.release */
                        client_flush(rc);
                    }
                }
            }
            buf_unref(pr_ent.buf);
            close(pr_ent.fd);
            g_rels[ri] = g_rels[--g_nrels];
        }
        drain_win_mailboxes();
        if (cr_idx >= 0 && g_clip_read.fd >= 0 &&
            (pfds[cr_idx].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            int done = 0;
            for (;;) {
                if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
                if (g_clip_read.len == g_clip_read.cap) {
                    size_t nc = g_clip_read.cap ? g_clip_read.cap * 2 : 4096;
                    if (nc > MAX_CLIP_BYTES) nc = MAX_CLIP_BYTES;
                    uint8_t *nb = realloc(g_clip_read.buf, nc);
                    if (!nb) { done = 1; break; }
                    g_clip_read.buf = nb; g_clip_read.cap = nc;
                }
                ssize_t n = read(g_clip_read.fd, g_clip_read.buf + g_clip_read.len,
                                 g_clip_read.cap - g_clip_read.len);
                if (n > 0) { g_clip_read.len += (size_t)n; continue; }
                if (n < 0 && errno == EINTR) continue;
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                done = 1;
                break;
            }
            if (done || (pfds[cr_idx].revents & (POLLERR | POLLNVAL))) {
                if (!g_clip_read.aborted && g_clip_read.len > 0 && g_clip_read.buf) {
                    uint8_t *hc = malloc(g_clip_read.len);
                    if (hc) {
                        memcpy(hc, g_clip_read.buf, g_clip_read.len);
                        free(g_host_clip);
                        g_host_clip = hc;
                        g_host_clip_len = g_clip_read.len;
                        g_host_clip_gen = g_clip_read.gen;
                    }
                    if (g_sel.kind == 0 && g_host_clip && g_host_clip_len > 0) {
                        g_sel.kind = 2;
                        g_sel.gen = next_serial();
                        g_sel.nmimes = (int)(sizeof(HOST_CLIP_MIMES) / sizeof(HOST_CLIP_MIMES[0]));
                        for (int k = 0; k < g_sel.nmimes; k++) {
                            snprintf(g_sel.mimes[k], MAX_MIME_LEN, "%s", HOST_CLIP_MIMES[k]);
                        }
                        broadcast_selection_to_focused();
                    }
                    queue_cb_bytes(CB_CLIP_SET, 0, g_clip_read.buf, g_clip_read.len, 0, 0, 0);
                }
                clip_read_abort();
            }
        }
        for (int i = ncw - 1; i >= 0; i--) {
            if (!(pfds[cw_base + i].revents & (POLLOUT | POLLERR | POLLHUP | POLLNVAL))) continue;
            int wi = cw_map[i];
            if (wi >= g_nclip_writes) continue;
            struct clip_write *cw = &g_clip_writes[wi];
            int done = (pfds[cw_base + i].revents & (POLLERR | POLLHUP | POLLNVAL)) != 0;
            if (!done) done = clip_write_step(cw);
            if (done) {
                clip_write_close(cw);
                g_clip_writes[wi] = g_clip_writes[--g_nclip_writes];
            }
        }
        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (cfd < 0) break;
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (!g_clients[i].in_use) { slot = i; break; }
                if (slot < 0) { close(cfd); continue; }
                memset(&g_clients[slot], 0, sizeof(g_clients[slot]));
                g_clients[slot].in_use = 1;
                g_clients[slot].fd = cfd;
                struct ucred cred;
                socklen_t clen = sizeof(cred);
                if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0 &&
                    clen == sizeof(cred) && cred.pid > 0) {
                    g_clients[slot].pid = cred.pid;
                }
                g_clients[slot].next_srv_id = WL_SERVER_ID_START;
                obj_set(&g_clients[slot], 1, OBJ_DISPLAY, 1, NULL, 0);
            }
        }
        for (int i = 0; i < ncli; i++) {
            int ci = map[i];
            if (!g_clients[ci].in_use) continue;
            if (pfds[2 + i].revents & (POLLERR | POLLHUP | POLLNVAL)) g_clients[ci].dead = 1;
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLIN)) client_read(ci);
            if (!g_clients[ci].dead && (pfds[2 + i].revents & POLLOUT)) client_flush(&g_clients[ci]);
            if (g_clients[ci].dead) client_destroy(ci);
        }
        drain_win_mailboxes();
        pthread_mutex_unlock(&g_lock);
        drain_cbs(env);
    }

    drain_cbs(env);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("Wayland server loop stopped");
    return NULL;
}
