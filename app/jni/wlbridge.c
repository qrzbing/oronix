#include "wlbridge_priv.h"

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
JavaVM *g_jvm;
jclass g_cls;
jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
jmethodID g_mid_popup_open, g_mid_popup_close, g_mid_popup_update, g_mid_popup_raise;
jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;
static jmethodID s_mid_modal;
static jmethodID s_mid_clip_file;

int g_running;
int g_hud_enabled = 0;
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
char g_clip_dir[256];
struct wl_host_clip_file g_host_clip_files[MAX_HOST_CLIP_FILES];
int g_nhost_clip_files;
uint8_t *g_host_clip;
size_t g_host_clip_len;
uint32_t g_host_clip_gen;
struct clip_read g_clip_read = { .fd = -1, .out_fd = -1 };
struct clip_write g_clip_writes[MAX_CLIP_WRITES];
int g_nclip_writes;
struct wl_dnd_hover g_dnd;
struct wl_dnd_drop g_dnd_drops[MAX_DND_DROPS];

/* Deferred GPU cleanup queues populated under g_lock and drained outside g_lock by server_loop / nativeStop. */
static struct wlgpu_buf **g_dead_gpu_bufs;
static int g_ndead_gpu_bufs, g_dead_gpu_bufs_cap;
static struct wlgpu_win **g_dead_gpu_wins;
static int g_ndead_gpu_wins, g_dead_gpu_wins_cap;
static struct wlgpu_win **g_dead_detach_wins;
static int g_ndead_detach_wins, g_dead_detach_wins_cap;

static uint8_t detect_box64_pid(pid_t pid) {
    if (pid <= 0) return 0;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[1024];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    const char *base = strrchr(buf, '/');
    base = base ? base + 1 : buf;
    return (strcmp(base, "box64") == 0 || strcmp(base, "oronix-box64") == 0) ? 1 : 0;
}

void wake_server(void) {
    int fd = __atomic_load_n(&g_wake_fd, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        uint64_t one = 1;
        ssize_t r = write(fd, &one, sizeof(one));
        (void)r;
    }
}

void win_request_vsync_locked(struct wl_win *w) {
    if (!w || !w->in_use || !w->nw) return;
    if (!w->external_vsync) {
        queue_cb(CB_VSYNC, w->win_id, NULL, NULL);
        return;
    }
    if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 1);
    if (!w->ext_vsync_armed) {
        uint64_t now = now_us();
        uint64_t period = win_vsync_period_us(w);
        w->ext_vsync_armed = 1;
        if (w->ext_vsync_last_us > 0 && w->ext_vsync_last_us + period > now) {
            w->ext_vsync_next_us = w->ext_vsync_last_us + period;
        } else if (w->ext_vsync_last_us > 0 && now >= w->ext_vsync_last_us) {
            uint64_t k = (now - w->ext_vsync_last_us) / period + 1ULL;
            w->ext_vsync_next_us = w->ext_vsync_last_us + k * period;
        } else {
            w->ext_vsync_next_us = now + period;
        }
    }
    wake_server();
}

void fire_win_vsync_locked(struct wl_win *win, uint32_t time_ms) {
    if (!win || !win->in_use || !win->nw) return;
    int wi = (int)(win - g_wins);
    struct wl_client *c = &g_clients[win->client_idx];
    if (!c->in_use || c->dead) return;
    fire_tree_frames(c, surf_get(c, win->surf_id), time_ms, 0);
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && g_popups[i].win_idx == wi &&
            popup_host_nw(&g_popups[i]) && !g_popups[i].done_sent) {
            fire_tree_frames(c, surf_get(c, g_popups[i].surf_id), time_ms, 0);
        }
    }
    cursor_fire_vsync_frames_locked(c, win, time_ms);
    flush_or_wake(c);
}

void drain_external_vsyncs_locked(uint64_t now) {
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->external_vsync) continue;
        if (!w->nw) {
            if (w->ext_vsync_armed) {
                w->ext_vsync_armed = 0;
                w->ext_vsync_next_us = 0;
                if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 0);
            }
            continue;
        }
        if (!w->ext_vsync_armed) {
            if (w->gpu) w->ext_tx_seen_seq = wlgpu_win_tx_done_seq(w->gpu, NULL);
            continue;
        }
        uint64_t period = win_vsync_period_us(w);
        int fire = 0;
        int from_latch = 0;
        uint64_t fire_us = now;
        if (w->gpu) {
            uint64_t tx_us = 0;
            uint32_t seq = wlgpu_win_tx_done_seq(w->gpu, &tx_us);
            if (seq != w->ext_tx_seen_seq) {
                w->ext_tx_seen_seq = seq;
                uint64_t latch_us = tx_us > 0 ? tx_us : now;
                uint64_t elapsed = (w->ext_vsync_last_us > 0 && latch_us >= w->ext_vsync_last_us)
                                   ? (latch_us - w->ext_vsync_last_us) : 0ULL;
                uint64_t min_interval = (period * 5ULL) / 8ULL;
                if (w->ext_vsync_last_us == 0 || elapsed >= min_interval) {
                    fire = 1;
                    from_latch = 1;
                    fire_us = latch_us;
                } else {
                    wlgpu_win_set_tx_wake(w->gpu, 1, 1);
                }
            }
        }
        uint64_t next_us = w->ext_vsync_next_us;
        if (!fire && next_us > 0 && now + 500ULL >= next_us) {
            fire = 1;
            fire_us = now;
        }
        if (fire) {
            w->ext_vsync_armed = 0;
            w->ext_vsync_next_us = 0;
            w->ext_vsync_last_us = from_latch ? fire_us : ((now >= next_us) ? now : next_us);
            if (w->gpu) wlgpu_win_set_tx_wake(w->gpu, 1, 0);
            fire_win_vsync_locked(w, (uint32_t)(fire_us / 1000ULL));
        }
    }
}

int ext_vsync_poll_timeout_locked(uint64_t now) {
    int min_ms = -1;
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use || !w->external_vsync || !w->nw || !w->ext_vsync_armed) continue;
        if (w->gpu) {
            uint64_t tx_us = 0;
            uint32_t seq = wlgpu_win_tx_done_seq(w->gpu, &tx_us);
            if (seq != w->ext_tx_seen_seq) return 0;
        }
        if (w->ext_vsync_next_us == 0 || now + 500ULL >= w->ext_vsync_next_us) return 0;
        uint64_t rem_us = w->ext_vsync_next_us - now;
        uint64_t ms = (rem_us + 500ULL) / 1000ULL;
        if (ms < 1ULL) ms = 1ULL;
        int ims = (ms > (uint64_t)INT32_MAX) ? INT32_MAX : (int)ms;
        if (min_ms < 0 || ims < min_ms) min_ms = ims;
    }
    return min_ms;
}

void wl_clear_clip_file_mid(void) {
    __atomic_store_n(&s_mid_clip_file, NULL, __ATOMIC_RELEASE);
}

void defer_free_gpu_buf(struct wlgpu_buf *gb) {
    if (!gb) return;
    if (g_ndead_gpu_bufs >= g_dead_gpu_bufs_cap) {
        int nc = g_dead_gpu_bufs_cap ? (g_dead_gpu_bufs_cap * 2) : 32;
        struct wlgpu_buf **na = realloc(g_dead_gpu_bufs, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred dmabuf free"); return; }
        g_dead_gpu_bufs = na;
        g_dead_gpu_bufs_cap = nc;
    }
    g_dead_gpu_bufs[g_ndead_gpu_bufs++] = gb;
    wake_server();
}

void defer_destroy_gpu_win(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_cancel_wait(gw);
    if (g_ndead_gpu_wins >= g_dead_gpu_wins_cap) {
        int nc = g_dead_gpu_wins_cap ? (g_dead_gpu_wins_cap * 2) : 32;
        struct wlgpu_win **na = realloc(g_dead_gpu_wins, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred wlgpu_win destroy"); return; }
        g_dead_gpu_wins = na;
        g_dead_gpu_wins_cap = nc;
    }
    g_dead_gpu_wins[g_ndead_gpu_wins++] = gw;
    wake_server();
}

void defer_detach_gpu_win(struct wlgpu_win *gw) {
    if (!gw) return;
    wlgpu_win_cancel_wait(gw);
    for (int i = 0; i < g_ndead_detach_wins; i++) {
        if (g_dead_detach_wins[i] == gw) return;
    }
    if (g_ndead_detach_wins >= g_dead_detach_wins_cap) {
        int nc = g_dead_detach_wins_cap ? (g_dead_detach_wins_cap * 2) : 32;
        struct wlgpu_win **na = realloc(g_dead_detach_wins, (size_t)nc * sizeof(*na));
        if (!na) { LOGW("OOM queueing deferred wlgpu_win detach"); return; }
        g_dead_detach_wins = na;
        g_dead_detach_wins_cap = nc;
    }
    wlgpu_win_ref(gw);
    g_dead_detach_wins[g_ndead_detach_wins++] = gw;
    wake_server();
}

void drain_deferred_gpu_work(void) {
    struct wlgpu_win **det = NULL, **des = NULL;
    struct wlgpu_buf **bufs = NULL;
    int ndet = 0, ndes = 0, nbufs = 0;

    pthread_mutex_lock(&g_lock);
    if (g_ndead_detach_wins > 0) {
        det = g_dead_detach_wins; ndet = g_ndead_detach_wins;
        g_dead_detach_wins = NULL; g_ndead_detach_wins = 0; g_dead_detach_wins_cap = 0;
    }
    if (g_ndead_gpu_wins > 0) {
        des = g_dead_gpu_wins; ndes = g_ndead_gpu_wins;
        g_dead_gpu_wins = NULL; g_ndead_gpu_wins = 0; g_dead_gpu_wins_cap = 0;
    }
    if (g_ndead_gpu_bufs > 0) {
        bufs = g_dead_gpu_bufs; nbufs = g_ndead_gpu_bufs;
        g_dead_gpu_bufs = NULL; g_ndead_gpu_bufs = 0; g_dead_gpu_bufs_cap = 0;
    }
    pthread_mutex_unlock(&g_lock);

    for (int i = 0; i < ndet; i++) {
        wlgpu_win_detach(det[i]);
        wlgpu_win_unref(det[i]);
    }
    free(det);

    for (int i = 0; i < ndes; i++) {
        struct wlgpu_win *gw = des[i];
        wlgpu_win_destroy(&gw);
    }
    free(des);

    for (int i = 0; i < nbufs; i++) {
        wlgpu_free_dmabuf(bufs[i]);
    }
    free(bufs);
}

void gw_list_init(struct gw_list *l) {
    l->items = l->inline_buf;
    l->n = 0;
    l->cap = (int)(sizeof(l->inline_buf) / sizeof(l->inline_buf[0]));
}

void gw_list_push_cancel(struct gw_list *l, struct wlgpu_win *gw) {
    if (!gw) return;
    if (!l) {
        defer_detach_gpu_win(gw);
        return;
    }
    for (int i = 0; i < l->n; i++) {
        if (l->items[i] == gw) return;
    }
    if (l->n >= l->cap) {
        int nc = l->cap * 2;
        struct wlgpu_win **ni;
        if (l->items == l->inline_buf) {
            ni = malloc((size_t)nc * sizeof(*ni));
            if (!ni) { defer_detach_gpu_win(gw); return; }
            memcpy(ni, l->inline_buf, (size_t)l->n * sizeof(*ni));
        } else {
            ni = realloc(l->items, (size_t)nc * sizeof(*ni));
            if (!ni) { defer_detach_gpu_win(gw); return; }
        }
        l->items = ni;
        l->cap = nc;
    }
    wlgpu_win_ref(gw);
    wlgpu_win_cancel_wait(gw);
    l->items[l->n++] = gw;
}

void gw_list_detach_and_free(struct gw_list *l) {
    if (!l) return;
    for (int i = 0; i < l->n; i++) {
        wlgpu_win_detach(l->items[i]);
        wlgpu_win_unref(l->items[i]);
    }
    if (l->items && l->items != l->inline_buf) free(l->items);
    l->items = l->inline_buf;
    l->n = 0;
    l->cap = (int)(sizeof(l->inline_buf) / sizeof(l->inline_buf[0]));
}

static struct java_cb *alloc_cb(enum cb_kind kind, int win_id) {
    if (g_ncbs >= MAX_CBS) {
        LOGW("java_cb queue full (%d); dropping cb kind=%d win=%d", MAX_CBS, (int)kind, win_id);
        return NULL;
    }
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
    struct java_cb inline_buf[16];
    const int inline_cap = (int)(sizeof(inline_buf) / sizeof(inline_buf[0]));
    int more = 1;

    while (more) {
        struct java_cb *local = inline_buf;
        int heap_alloc = 0;
        int n = 0;
        more = 0;

        pthread_mutex_lock(&g_lock);
        n = g_ncbs;
        if (n > 0) {
            if (n > inline_cap) {
                struct java_cb *tmp = malloc((size_t)n * sizeof(*tmp));
                if (tmp) {
                    local = tmp;
                    heap_alloc = 1;
                } else {
                    n = inline_cap;
                    more = 1;
                }
            }
            memcpy(local, g_cbs, (size_t)n * sizeof(local[0]));
            if (n < g_ncbs) {
                memmove(g_cbs, g_cbs + n, (size_t)(g_ncbs - n) * sizeof(g_cbs[0]));
                g_ncbs -= n;
            } else {
                g_ncbs = 0;
            }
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
            case CB_MODAL: {
                jmethodID mid = __atomic_load_n(&s_mid_modal, __ATOMIC_ACQUIRE);
                if (!mid && (*env)->GetStaticMethodID) {
                    mid = (*env)->GetStaticMethodID(env, g_cls, "onWindowModal", "(II)V");
                    if (mid) __atomic_store_n(&s_mid_modal, mid, __ATOMIC_RELEASE);
                }
                if (mid) {
                    (*env)->CallStaticVoidMethod(env, g_cls, mid,
                                                 (jint)local[i].win_id, (jint)local[i].i0);
                }
                break;
            }
            case CB_CLIP_FILE: {
                jmethodID mid = __atomic_load_n(&s_mid_clip_file, __ATOMIC_ACQUIRE);
                if (!mid && (*env)->GetStaticMethodID) {
                    mid = (*env)->GetStaticMethodID(env, g_cls, "onGuestClipboardFile",
                                                    "(ILjava/lang/String;Ljava/lang/String;)V");
                    if (mid) __atomic_store_n(&s_mid_clip_file, mid, __ATOMIC_RELEASE);
                }
                if (mid) {
                    jstring jp = (*env)->NewStringUTF(env, local[i].a);
                    jstring jm = (*env)->NewStringUTF(env, local[i].b);
                    (*env)->CallStaticVoidMethod(env, g_cls, mid, (jint)local[i].win_id, jp, jm);
                    if (jp) (*env)->DeleteLocalRef(env, jp);
                    if (jm) (*env)->DeleteLocalRef(env, jm);
                }
                break;
            }
            }
            free(local[i].bytes);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
            }
        }
        if (heap_alloc) free(local);
    }
}

/* Route wl_shm through ASurfaceControl on API 29+ so the host SurfaceView BLAST layer never
 * gets a buffer-to-display scale transform that would distort child subsurface coordinates.
 * Caller holds g_lock on entry; unlocks g_lock across the SHM copy/present and relocks before returning. */
int present_shm_unlocked(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                         int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                         int32_t z_order, float hz, struct shm_buf *b,
                         int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                         int allow_nw_fallback) {
    if (!c || !c->in_use || c->dead || !layer || !nw || !b || !b->pool || !b->pool->map || !b->pool->map->data) {
        return 0;
    }
    struct shm_map *map = b->pool->map;
    if ((uint64_t)b->offset + (uint64_t)b->stride * (uint64_t)b->h > (uint64_t)map->size) return 0;
    int use_sc = wlgpu_has_sc();
    if (!use_sc && !allow_nw_fallback) return 0;

    struct wlgpu_win *gw = wlgpu_win_ensure(layer);
    if (!gw) return 0;
    wlgpu_win_ref(gw);
    uint32_t snap_gen = wlgpu_win_detach_gen(gw);
    ANativeWindow_acquire(nw);
    shm_map_ref(map);
    uint32_t offset = b->offset, stride = b->stride, bw = b->w, bh = b->h;
    int opaque = (b->format == 1);
    size_t map_size = map->size;

    pthread_mutex_unlock(&g_lock);
    int rc;
    if (use_sc) {
        rc = wlgpu_present_shm(gw, snap_gen, nw, dx, dy, dw, dh, z_order, hz, opaque,
                               map->data + offset, stride, bw, bh, sx, sy, sw, sh);
    } else {
        rc = blit_shm_to_window(gw, snap_gen, nw, map->data + offset, stride,
                                bw, bh, opaque, sx, sy, sw, sh);
    }
    shm_map_unref(map);
    ANativeWindow_release(nw);
    wlgpu_win_unref(gw);
    pthread_mutex_lock(&g_lock);

    if (rc == -1) {
        LOGW("SIGBUS reading wl_shm buffer (%ux%u stride=%u offset=%u pool=%zu); disconnecting client",
             bw, bh, stride, offset, map_size);
        if (c->in_use && !c->dead) send_error(c, 1, 3, "truncated shm pool");
    }
    return rc;
}

void present_shm_layer(struct wl_client *c, struct wlgpu_win **layer, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float hz, struct shm_buf *b,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       int allow_nw_fallback) {
    (void)present_shm_unlocked(c, layer, nw, dx, dy, dw, dh, z_order, hz, b,
                               sx, sy, sw, sh, allow_nw_fallback);
}

int add_pending_rel(int fd, int cidx, uint32_t buf_id, struct shm_buf *buf) {
    if (g_nrels < MAX_PENDING_RELS) {
        buf->refs++;
        g_rels[g_nrels++] = (struct pending_rel){ .fd = fd, .cidx = cidx, .buf_id = buf_id, .buf = buf };
        return 1;
    }
    pthread_mutex_unlock(&g_lock);
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, 200);
    close(fd);
    pthread_mutex_lock(&g_lock);
    return 0;
}

void client_destroy(int cidx) {
    struct wl_client *c = &g_clients[cidx];
    if (!c->in_use) return;
    dnd_on_client_destroy(cidx);
    cursor_on_client_destroy(cidx);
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
                defer_destroy_gpu_win(&s->sub_layer);
                cursor_pix_unref(s->cursor_pix);
                buf_unref(s->cursor_dmabuf);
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
        int cidx = w->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            win_mailbox_discard(c, w, 0);
            continue;
        }
        if (!w->nw) {
            win_mailbox_discard(c, w, 1);
            client_flush(c);
            continue;
        }
        int snap_win_id = w->win_id;
        uint32_t snap_surf_id = w->surf_id;
        uint32_t snap_geom = w->geom_gen;
        struct wl_surf *s = surf_get(c, w->surf_id);
        int had_gpu = (w->gpu != NULL);
        struct wlgpu_win *gw = wlgpu_win_ensure(&w->gpu);
        if (!gw) {
            win_mailbox_discard(c, w, 1);
            client_flush(c);
            continue;
        }
        if (w->external_vsync) wlgpu_win_set_tx_wake(gw, 1, w->ext_vsync_armed);
        wlgpu_win_ref(gw);
        uint32_t snap_gen = wlgpu_win_detach_gen(gw);
        int32_t dx, dy, dw, dh;
        win_root_disp_rect(c, w, s, &dx, &dy, &dw, &dh);
        float hz = win_target_refresh_hz(w);
        uint32_t ts_ms = w->mb_ts_ms;
        uint32_t age = (uint32_t)(now_ms() - ts_ms);
        int has_fcb = w->mb_has_frame_cb;
        int max_busy = (has_fcb || (s && s->committed_frame_cb != 0)) ? 4 : 2;
        ANativeWindow *nw = w->nw;
        ANativeWindow_acquire(nw);

        /* Pop mailbox entry under g_lock so concurrent nativeDetachSurface cannot double-release it. */
        struct shm_buf *mb = w->mb_buf;
        uint32_t mb_id = w->mb_buf_id;
        int32_t sx = w->mb_sx, sy = w->mb_sy, sw = w->mb_sw, sh = w->mb_sh;
        w->mb_buf = NULL;
        w->mb_buf_id = 0;
        w->mb_sx = w->mb_sy = w->mb_sw = w->mb_sh = 0;
        w->mb_has_frame_cb = 0;
        w->mb_ts_ms = 0;
        struct wlgpu_buf *gbuf = mb->gpu;

        pthread_mutex_unlock(&g_lock);
        int done_fd = -1;
        int rc;
        if (age >= 50U) {
            rc = wlgpu_present_rect(gw, snap_gen, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                    sx, sy, sw, sh, gbuf, &done_fd);
        } else {
            rc = wlgpu_present_rect_try(gw, snap_gen, nw, dx, dy, dw, dh, DMABUF_BASE_Z, hz,
                                        sx, sy, sw, sh, gbuf, max_busy, &done_fd);
        }
        ANativeWindow_release(nw);
        wlgpu_win_unref(gw);
        pthread_mutex_lock(&g_lock);

        w = &g_wins[i];
        c = &g_clients[cidx];
        int win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_win_id);
        if (rc == WLGPU_PRESENT_BUSY) {
            if (done_fd >= 0) close(done_fd);
            if (win_live && w->nw && !w->mb_buf) {
                w->mb_buf = mb;
                w->mb_buf_id = mb_id;
                w->mb_sx = sx; w->mb_sy = sy; w->mb_sw = sw; w->mb_sh = sh;
                w->mb_has_frame_cb = has_fcb;
                w->mb_ts_ms = ts_ms;
                continue;
            }
            if (c->in_use && !c->dead) {
                release_buf_if_live(c, mb_id, mb);
                client_flush(c);
            }
            buf_unref(mb);
            continue;
        }

        int deferred = 0;
        if (rc == 1) {
            if (done_fd >= 0) {
                deferred = add_pending_rel(done_fd, win_live ? cidx : -1, mb_id, mb);
            }
            win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_win_id);
            if (win_live) {
                wl_hud_record_frame(w, 0, WL_HUD_MODE_DMABUF);
                s = surf_get(c, snap_surf_id);
                if (!had_gpu && w->gpu && s && (s->c_stack.n > 0 || s->p_stack.n > 0)) {
                    s->stack_dirty = 1;
                    w->needs_resync = 1;
                }
                if (w->geom_gen != snap_geom) {
                    w->needs_resync = 1;
                }
            }
        } else {
            if (done_fd >= 0) {
                deferred = add_pending_rel(done_fd, win_live ? cidx : -1, mb_id, mb);
            }
            win_live = (c->in_use && !c->dead && w->in_use && w->win_id == snap_win_id);
            if (rc == WLGPU_PRESENT_ABORTED && win_live && w->geom_gen != snap_geom && w->nw) {
                w->needs_resync = 1;
            }
        }
        if (!deferred && c->in_use && !c->dead) {
            release_buf_if_live(c, mb_id, mb);
            client_flush(c);
        }
        buf_unref(mb);
    }
}

void drain_pending_surface_ops(void) {
    /* 1. Flush popup attach held buffers / subsurfaces & geometry resyncs off UI thread. */
    for (int i = 0; i < MAX_POPUPS; i++) {
        struct wl_popup *p = &g_popups[i];
        if (!p->in_use || p->done_sent) continue;
        if (!p->needs_attach_flush && !p->needs_resync) continue;
        int cidx = p->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            p->needs_attach_flush = 0;
            p->needs_resync = 0;
            continue;
        }
        int snap_pid = p->popup_id;
        if (p->needs_attach_flush) {
            p->needs_attach_flush = 0;
            if (popup_host_nw(p) && p->has_held) {
                struct shm_buf *hb = p->held_buf;
                uint32_t hbid = p->held_buf_id;
                int32_t sx = p->held_sx, sy = p->held_sy, sw = p->held_sw, sh = p->held_sh;
                p->held_buf = NULL; p->held_buf_id = 0; p->has_held = 0;
                present_popup_buf(c, cidx, p, hb, hbid, sx, sy, sw, sh);
                buf_unref(hb);
                p = &g_popups[i];
                if (!c->in_use || c->dead || !p->in_use || p->popup_id != snap_pid || p->done_sent) continue;
            }
            if (popup_host_nw(p)) {
                struct wl_surf *root = surf_get(c, p->surf_id);
                if (root) flush_attached_subs(c, cidx, root, 0);
                p = &g_popups[i];
                if (!c->in_use || c->dead || !p->in_use || p->popup_id != snap_pid || p->done_sent) continue;
            }
            client_flush(c);
        }
        if (p->needs_resync) {
            p->needs_resync = 0;
            struct wl_surf *root = surf_get(c, p->surf_id);
            if (root) restack_and_sync_tree(c, root, 0);
        }
    }

    /* 2. Flush window attach subsurfaces & geometry resyncs off UI thread. */
    for (int i = 0; i < MAX_WINS; i++) {
        struct wl_win *w = &g_wins[i];
        if (!w->in_use) continue;
        if (!w->needs_attach_flush && !w->needs_resync) continue;
        int cidx = w->client_idx;
        struct wl_client *c = &g_clients[cidx];
        if (!c->in_use || c->dead) {
            w->needs_attach_flush = 0;
            w->needs_resync = 0;
            continue;
        }
        int snap_wid = w->win_id;
        if (w->needs_attach_flush) {
            w->needs_attach_flush = 0;
            if (w->nw) {
                struct wl_surf *root = surf_get(c, w->surf_id);
                if (root) flush_attached_subs(c, cidx, root, 0);
                w = &g_wins[i];
                if (!c->in_use || c->dead || !w->in_use || w->win_id != snap_wid) continue;
                client_flush(c);
            }
        }
        if (w->needs_resync) {
            w->needs_resync = 0;
            struct wl_surf *root = surf_get(c, w->surf_id);
            if (root) restack_and_sync_tree(c, root, 0);
        }
    }

    /* 3. Drain coalesced window dmabuf mailboxes. */
    drain_win_mailboxes();

    /* 4. Sync/move hardware cursor ASurfaceControl layer off UI thread. */
    drain_soft_cursor();
}

static int has_immediate_work_locked(void) {
    if (g_ndead_detach_wins > 0 || g_ndead_gpu_wins > 0 || g_ndead_gpu_bufs > 0) return 1;
    if (g_cursor.needs_sync || g_cursor.needs_move) return 1;
    for (int i = 0; i < MAX_WINS; i++) {
        if (g_wins[i].in_use && (g_wins[i].needs_attach_flush || g_wins[i].needs_resync)) return 1;
    }
    for (int i = 0; i < MAX_POPUPS; i++) {
        if (g_popups[i].in_use && !g_popups[i].done_sent &&
            (g_popups[i].needs_attach_flush || g_popups[i].needs_resync)) return 1;
    }
    return 0;
}

static void handle_clip_read_ready(short revents) {
    uint8_t tmp[16384];
    size_t tick_bytes = 0;
    int done = 0;
    while (tick_bytes < CLIP_READ_BUDGET) {
        size_t want = sizeof(tmp);
        if (want > CLIP_READ_BUDGET - tick_bytes) want = CLIP_READ_BUDGET - tick_bytes;
        if (!g_clip_read.is_file) {
            if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
            size_t rem_text = MAX_CLIP_BYTES - g_clip_read.len;
            if (want > rem_text) want = rem_text;
        }
        ssize_t n = read(g_clip_read.fd, tmp, want);
        if (n > 0) {
            g_clip_read.last_rx_ms = clip_now_ms();
            tick_bytes += (size_t)n;
            if (g_clip_read.is_file) {
                if (g_clip_read.len + (size_t)n > MAX_CLIP_IMG_BYTES) {
                    g_clip_read.aborted = 1;
                    done = 1;
                    break;
                }
                size_t woff = 0;
                while (woff < (size_t)n) {
                    ssize_t w = write(g_clip_read.out_fd, tmp + woff, (size_t)n - woff);
                    if (w > 0) { woff += (size_t)w; continue; }
                    if (w < 0 && errno == EINTR) continue;
                    g_clip_read.aborted = 1;
                    done = 1;
                    break;
                }
                if (done) break;
                g_clip_read.len += (size_t)n;
            } else {
                if (g_clip_read.len + (size_t)n > g_clip_read.cap) {
                    size_t nc = g_clip_read.cap ? g_clip_read.cap : 4096;
                    while (nc < g_clip_read.len + (size_t)n) nc *= 2;
                    if (nc > MAX_CLIP_BYTES) nc = MAX_CLIP_BYTES;
                    uint8_t *nb = realloc(g_clip_read.buf, nc);
                    if (!nb) { g_clip_read.aborted = 1; done = 1; break; }
                    g_clip_read.buf = nb;
                    g_clip_read.cap = nc;
                }
                memcpy(g_clip_read.buf + g_clip_read.len, tmp, (size_t)n);
                g_clip_read.len += (size_t)n;
                if (g_clip_read.len >= MAX_CLIP_BYTES) { done = 1; break; }
            }
            continue;
        }
        if (n == 0) { done = 1; break; }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        g_clip_read.aborted = 1;
        done = 1;
        break;
    }

    if (!done && (revents & (POLLERR | POLLNVAL))) {
        g_clip_read.aborted = 1;
        done = 1;
    }
    if (!done) return;

    if (g_clip_read.is_file) {
        if (g_clip_read.out_fd >= 0) {
            int cr = close(g_clip_read.out_fd);
            g_clip_read.out_fd = -1;
            if (cr != 0) g_clip_read.aborted = 1;
        }
        if (!g_clip_read.aborted && g_clip_read.len > 0 &&
            g_clip_read.tmp_path[0] && g_clip_read.final_path[0]) {
            if (rename(g_clip_read.tmp_path, g_clip_read.final_path) == 0) {
                g_clip_read.tmp_path[0] = '\0';
                uint32_t cb_gen = g_clip_read.gen;
                char cb_path[256];
                char cb_mime[MAX_MIME_LEN];
                memcpy(cb_path, g_clip_read.final_path, sizeof(cb_path));
                memcpy(cb_mime, g_clip_read.mime, sizeof(cb_mime));

                free(g_host_clip);
                g_host_clip = NULL;
                g_host_clip_len = 0;
                clear_host_clip_files();
                memcpy(g_host_clip_files[0].mime, cb_mime, sizeof(g_host_clip_files[0].mime));
                memcpy(g_host_clip_files[0].path, cb_path, sizeof(g_host_clip_files[0].path));
                g_nhost_clip_files = 1;
                g_host_clip_gen = cb_gen;

                if (g_sel.kind == 0) {
                    g_sel.kind = 2;
                    g_sel.gen = next_serial();
                    g_host_clip_gen = g_sel.gen;
                    populate_host_sel_mimes();
                    broadcast_selection_to_focused();
                }
                queue_cb(CB_CLIP_FILE, (int)cb_gen, cb_path, cb_mime);
            }
        }
    } else if (!g_clip_read.aborted && g_clip_read.len > 0 && g_clip_read.buf) {
        uint8_t *hc = malloc(g_clip_read.len);
        if (hc) {
            memcpy(hc, g_clip_read.buf, g_clip_read.len);
            free(g_host_clip);
            g_host_clip = hc;
            g_host_clip_len = g_clip_read.len;
            clear_host_clip_files();
            g_host_clip_gen = g_clip_read.gen;
        }
        if (g_sel.kind == 0 && g_host_clip && g_host_clip_len > 0) {
            g_sel.kind = 2;
            g_sel.gen = next_serial();
            g_host_clip_gen = g_sel.gen;
            populate_host_sel_mimes();
            broadcast_selection_to_focused();
        }
        queue_cb_bytes(CB_CLIP_SET, 0, g_clip_read.buf, g_clip_read.len, 0, 0, 0);
    }
    clip_read_abort();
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
        if (has_immediate_work_locked()) {
            poll_ms = 0;
        } else {
            for (int i = 0; i < MAX_WINS; i++) {
                if (g_wins[i].in_use && g_wins[i].mb_buf) { poll_ms = 50; break; }
            }
            int ext_ms = ext_vsync_poll_timeout_locked(now_us());
            if (ext_ms >= 0 && (poll_ms < 0 || ext_ms < poll_ms)) poll_ms = ext_ms;
            if (g_clip_read.fd >= 0) {
                uint64_t now = clip_now_ms();
                uint64_t idle_elapsed = (now >= g_clip_read.last_rx_ms) ? (now - g_clip_read.last_rx_ms) : 0;
                uint64_t total_elapsed = (now >= g_clip_read.start_ms) ? (now - g_clip_read.start_ms) : 0;
                uint64_t rem_idle = (idle_elapsed < CLIP_READ_IDLE_MS) ? (CLIP_READ_IDLE_MS - idle_elapsed) : 0;
                uint64_t rem_total = (total_elapsed < CLIP_READ_TOTAL_MS) ? (CLIP_READ_TOTAL_MS - total_elapsed) : 0;
                uint64_t rem = rem_idle < rem_total ? rem_idle : rem_total;
                int clip_ms = (rem > (uint64_t)INT32_MAX) ? INT32_MAX : (int)rem;
                if (poll_ms < 0 || clip_ms < poll_ms) poll_ms = clip_ms;
            }
        }
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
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
        drain_pending_surface_ops();
        drain_external_vsyncs_locked(now_us());
        if (cr_idx >= 0 && g_clip_read.fd >= 0 &&
            (pfds[cr_idx].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            handle_clip_read_ready(pfds[cr_idx].revents);
        }
        if (g_clip_read.fd >= 0) {
            uint64_t now = clip_now_ms();
            if ((now >= g_clip_read.last_rx_ms && now - g_clip_read.last_rx_ms >= CLIP_READ_IDLE_MS) ||
                (now >= g_clip_read.start_ms && now - g_clip_read.start_ms >= CLIP_READ_TOTAL_MS)) {
                LOGW("Clipboard read timed out (is_file=%d len=%zu)", g_clip_read.is_file, g_clip_read.len);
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
                    g_clients[slot].is_box64 = detect_box64_pid(cred.pid);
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
        drain_pending_surface_ops();
        drain_external_vsyncs_locked(now_us());
        pthread_mutex_unlock(&g_lock);
        drain_deferred_gpu_work();
        drain_cbs(env);
    }

    drain_deferred_gpu_work();
    drain_cbs(env);
    (*g_jvm)->DetachCurrentThread(g_jvm);
    LOGI("Wayland server loop stopped");
    return NULL;
}
