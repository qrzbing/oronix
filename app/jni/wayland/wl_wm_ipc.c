/*
 * Host-side C binary IPC server for Oronix External Desktop WM v1 (oronix-wm-v1).
 *
 * Lock hierarchy (strictly acyclic):
 *   g_ipc.ctl_lock (start/stop only; never acquired by wl-wm-ipc or under g_lock/g_stream_ctl_lock)
 *   L6 pure leaf locks: g_ipc.hit_lock, g_ipc.out_lock (never held across syscalls, g_lock, or GPU calls)
 */
#include "wlbridge_priv.h"
#include "wl_wm_ipc.h"
#include <sys/prctl.h>

#define WM_IPC_IN_CAP     (128U * 1024U)
#define WM_IPC_OUT_CAP    (256U * 1024U)
#define WM_IPC_MAX_IN_FDS 16
#define WM_IPC_SEND_CHUNK 16384U

struct wm_overlay_slot {
    void    *ptr;
    size_t   byte_size;
    uint32_t width;
    uint32_t height;
    uint32_t stride_bytes;
};

struct wm_ipc_state {
    pthread_mutex_t ctl_lock;
    int running;
    int stop_req;
    pthread_t thread;
    int listen_fd;
    int wake_fd;
    int64_t owner_token;
    char sock_path[sizeof(((struct sockaddr_un *)0)->sun_path)];
    struct wl_wm_ipc_cbs cbs;

    /* Lock-free atomic status */
    int connected;
    int wants_vsync;

    /* Leaf lock: hit-test rects & fast-path touch/pointer tracking */
    pthread_mutex_t hit_lock;
    struct orwm_hit_rect hit_rects[ORWM_MAX_HIT_RECTS];
    uint32_t hit_count;
    uint32_t fast_touch_win_id;
    uint32_t fast_touch_ptr_id;
    struct orwm_hit_rect fast_touch_rect;
    uint32_t fast_ptr_win_id;
    uint32_t fast_ptr_buttons;
    struct orwm_hit_rect fast_ptr_rect;
    uint32_t last_hover_win_id;
    uint32_t wm_ptr_grab;

    /* Leaf lock: bounded non-blocking H2C output ring & cached output snapshot */
    pthread_mutex_t out_lock;
    struct orwm_h2c_hello cached_hello;
    uint8_t *out_buf;
    size_t out_cap;
    size_t out_head;
    size_t out_used;
    int out_overflow;
    int out_client_fd;

    /* Owned exclusively by wl-wm-ipc thread */
    int client_fd;
    int client_hello_ok;
    uint32_t last_focused_win_id;
    uint8_t *in_buf;
    size_t in_cap;
    size_t in_len;
    int in_fds[WM_IPC_MAX_IN_FDS];
    int in_nfds;
    struct wm_overlay_slot overlays[ORWM_MAX_OVERLAYS];
};

static struct wm_ipc_state g_ipc = {
    .ctl_lock      = PTHREAD_MUTEX_INITIALIZER,
    .hit_lock      = PTHREAD_MUTEX_INITIALIZER,
    .out_lock      = PTHREAD_MUTEX_INITIALIZER,
    .listen_fd     = -1,
    .wake_fd       = -1,
    .out_client_fd = -1,
    .client_fd     = -1,
};

static inline int wm_f32_finite(float x) {
    uint32_t u = 0;
    memcpy(&u, &x, sizeof(u));
    return (u & 0x7F800000U) != 0x7F800000U;
}

static void ipc_wake(void) {
    int fd = __atomic_load_n(&g_ipc.wake_fd, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        uint64_t one = 1ULL;
        ssize_t r = write(fd, &one, sizeof(one));
        (void)r;
    }
}

static void ring_push_locked(const void *src, size_t len) {
    if (len == 0) return;
    size_t tail = (g_ipc.out_head + g_ipc.out_used) % g_ipc.out_cap;
    size_t first = g_ipc.out_cap - tail;
    if (first > len) first = len;
    memcpy(g_ipc.out_buf + tail, src, first);
    if (len > first) {
        memcpy(g_ipc.out_buf, (const uint8_t *)src + first, len - first);
    }
    g_ipc.out_used += len;
}

static void ipc_enqueue_parts(uint16_t type, uint16_t flags,
                              const void *p0, size_t n0,
                              const void *p1, size_t n1,
                              const void *p2, size_t n2) {
    size_t plen = n0 + n1 + n2;
    if (plen > ORWM_MAX_PAYLOAD) return;
    struct orwm_hdr hdr = {
        .type  = type,
        .flags = flags,
        .len   = (uint32_t)plen,
    };
    size_t total = sizeof(hdr) + plen;
    int do_wake = 0;

    pthread_mutex_lock(&g_ipc.out_lock);
    if (g_ipc.out_client_fd >= 0 && g_ipc.out_buf && !g_ipc.out_overflow) {
        if (g_ipc.out_used + total > g_ipc.out_cap) {
            g_ipc.out_overflow = 1;
            do_wake = 1;
        } else {
            if (g_ipc.out_used == 0) do_wake = 1;
            ring_push_locked(&hdr, sizeof(hdr));
            if (n0 > 0) ring_push_locked(p0, n0);
            if (n1 > 0) ring_push_locked(p1, n1);
            if (n2 > 0) ring_push_locked(p2, n2);
        }
    }
    pthread_mutex_unlock(&g_ipc.out_lock);

    if (do_wake) ipc_wake();
}

static void ipc_unmap_overlay_slot(uint32_t idx) {
    if (idx >= ORWM_MAX_OVERLAYS) return;
    if (g_ipc.overlays[idx].ptr) {
        munmap(g_ipc.overlays[idx].ptr, g_ipc.overlays[idx].byte_size);
        memset(&g_ipc.overlays[idx], 0, sizeof(g_ipc.overlays[idx]));
    }
}

static void ipc_free_all_overlays(void) {
    for (uint32_t i = 0; i < ORWM_MAX_OVERLAYS; i++) {
        ipc_unmap_overlay_slot(i);
    }
    wl_desktop_free_overlay_c(g_ipc.owner_token, 0);
}

static void ipc_reset_hit_state(void) {
    uint32_t cancel_win = 0, cancel_ptr = 0;
    pthread_mutex_lock(&g_ipc.hit_lock);
    cancel_win = g_ipc.fast_touch_win_id;
    cancel_ptr = g_ipc.fast_touch_ptr_id;
    g_ipc.hit_count = 0;
    g_ipc.fast_touch_win_id = 0;
    g_ipc.fast_touch_ptr_id = 0;
    memset(&g_ipc.fast_touch_rect, 0, sizeof(g_ipc.fast_touch_rect));
    g_ipc.fast_ptr_win_id = 0;
    g_ipc.fast_ptr_buttons = 0;
    memset(&g_ipc.fast_ptr_rect, 0, sizeof(g_ipc.fast_ptr_rect));
    g_ipc.last_hover_win_id = 0;
    g_ipc.wm_ptr_grab = 0;
    pthread_mutex_unlock(&g_ipc.hit_lock);

    if (cancel_win > 0U) {
        wl_input_route_touch_logical_c((int)cancel_win, 0, ORWM_TOUCH_CANCEL,
                                       now_ms(), (int32_t)cancel_ptr, 0.0f, 0.0f);
    }
}

static void ipc_close_in_fds(void) {
    for (int i = 0; i < g_ipc.in_nfds; i++) {
        if (g_ipc.in_fds[i] >= 0) close(g_ipc.in_fds[i]);
    }
    g_ipc.in_nfds = 0;
}

static int ipc_pop_in_fd(void) {
    if (g_ipc.in_nfds <= 0) return -1;
    int fd = g_ipc.in_fds[0];
    if (g_ipc.in_nfds > 1) {
        memmove(&g_ipc.in_fds[0], &g_ipc.in_fds[1],
                (size_t)(g_ipc.in_nfds - 1) * sizeof(int));
    }
    g_ipc.in_nfds--;
    return fd;
}

static void ipc_disconnect_client(void) {
    if (g_ipc.client_fd < 0) return;
    int was_hello = g_ipc.client_hello_ok;

    pthread_mutex_lock(&g_ipc.out_lock);
    g_ipc.out_client_fd = -1;
    g_ipc.out_head = 0;
    g_ipc.out_used = 0;
    g_ipc.out_overflow = 0;
    pthread_mutex_unlock(&g_ipc.out_lock);

    __atomic_store_n(&g_ipc.connected, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.wants_vsync, 0, __ATOMIC_RELEASE);

    close(g_ipc.client_fd);
    g_ipc.client_fd = -1;
    g_ipc.client_hello_ok = 0;
    g_ipc.last_focused_win_id = 0;
    g_ipc.in_len = 0;
    ipc_close_in_fds();
    ipc_free_all_overlays();
    ipc_reset_hit_state();

    if (was_hello && g_ipc.cbs.on_client_state) {
        g_ipc.cbs.on_client_state(0, "");
    }
}

/* Flush H2C output ring via non-blocking send(MSG_NOSIGNAL). Returns 0 ok, -1 disconnect. */
static int ipc_flush_out(void) {
    if (g_ipc.client_fd < 0) return 0;
    uint8_t chunk[WM_IPC_SEND_CHUNK];
    for (;;) {
        size_t ncopy = 0;
        int overflow = 0;
        pthread_mutex_lock(&g_ipc.out_lock);
        overflow = g_ipc.out_overflow;
        if (!overflow && g_ipc.out_used > 0) {
            ncopy = g_ipc.out_used < sizeof(chunk) ? g_ipc.out_used : sizeof(chunk);
            size_t first = g_ipc.out_cap - g_ipc.out_head;
            if (first > ncopy) first = ncopy;
            memcpy(chunk, g_ipc.out_buf + g_ipc.out_head, first);
            if (ncopy > first) {
                memcpy(chunk + first, g_ipc.out_buf, ncopy - first);
            }
        }
        pthread_mutex_unlock(&g_ipc.out_lock);

        if (overflow) {
            LOGW("wl-wm-ipc: H2C output ring overflow; disconnecting wedged WM");
            return -1;
        }
        if (ncopy == 0) return 0;

        ssize_t s;
        do {
            s = send(g_ipc.client_fd, chunk, ncopy, MSG_DONTWAIT | MSG_NOSIGNAL);
        } while (s < 0 && errno == EINTR);

        if (s < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
            return -1;
        }
        if (s == 0) return -1;

        pthread_mutex_lock(&g_ipc.out_lock);
        g_ipc.out_head = (g_ipc.out_head + (size_t)s) % g_ipc.out_cap;
        g_ipc.out_used -= (size_t)s;
        pthread_mutex_unlock(&g_ipc.out_lock);

        if ((size_t)s < ncopy) return 0;
    }
}

static void ipc_accept_client(void) {
    for (;;) {
        int cfd = accept4(g_ipc.listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (g_ipc.client_fd >= 0) {
            ipc_disconnect_client();
        }
        g_ipc.client_fd = cfd;
        g_ipc.client_hello_ok = 0;
        g_ipc.last_focused_win_id = 0;
        g_ipc.in_len = 0;
        ipc_close_in_fds();
        ipc_reset_hit_state();

        struct orwm_h2c_hello hello;
        struct orwm_hdr hdr = {
            .type  = ORWM_H2C_HELLO,
            .flags = 0,
            .len   = (uint32_t)sizeof(hello),
        };
        pthread_mutex_lock(&g_ipc.out_lock);
        g_ipc.out_client_fd = cfd;
        g_ipc.out_head = 0;
        g_ipc.out_used = 0;
        g_ipc.out_overflow = 0;
        hello = g_ipc.cached_hello;
        hello.magic = ORWM_MAGIC;
        hello.proto_ver = ORWM_PROTO_VER;
        ring_push_locked(&hdr, sizeof(hdr));
        ring_push_locked(&hello, sizeof(hello));
        pthread_mutex_unlock(&g_ipc.out_lock);

        if (ipc_flush_out() < 0) {
            ipc_disconnect_client();
        }
    }
}

static int ipc_handle_frame(uint16_t type, uint16_t flags, const uint8_t *body, uint32_t len) {
    (void)flags;
    if (type == ORWM_C2H_HELLO) {
        if (len != sizeof(struct orwm_c2h_hello) || g_ipc.client_hello_ok) return 0;
        struct orwm_c2h_hello h;
        memcpy(&h, body, sizeof(h));
        if (h.magic != ORWM_MAGIC || h.proto_ver != ORWM_PROTO_VER) return 0;
        char name[ORWM_MAX_NAME];
        memcpy(name, h.name, ORWM_MAX_NAME);
        name[ORWM_MAX_NAME - 1] = '\0';
        g_ipc.client_hello_ok = 1;
        __atomic_store_n(&g_ipc.connected, 1, __ATOMIC_RELEASE);
        if (g_ipc.cbs.on_client_state) {
            g_ipc.cbs.on_client_state(1, name);
        }
        return 1;
    }

    if (!g_ipc.client_hello_ok) return 0;

    switch (type) {
    case ORWM_C2H_SUBMIT_SCENE: {
        if (len < sizeof(struct orwm_c2h_scene_hdr)) return 0;
        struct orwm_c2h_scene_hdr sh;
        memcpy(&sh, body, sizeof(sh));
        if (sh.layer_count > ORWM_MAX_LAYERS) return 0;
        if (len != sizeof(sh) + (size_t)sh.layer_count * sizeof(struct orwm_layer)) return 0;

        int32_t ints[ORWM_MAX_LAYERS * WLGPU_SCENE_INT_STRIDE];
        float   floats[ORWM_MAX_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
        const uint8_t *lp = body + sizeof(sh);
        for (uint32_t k = 0; k < sh.layer_count; k++) {
            struct orwm_layer L;
            memcpy(&L, lp + (size_t)k * sizeof(L), sizeof(L));
            memcpy(ints + (size_t)k * WLGPU_SCENE_INT_STRIDE, L.i, sizeof(L.i));
            memcpy(floats + (size_t)k * WLGPU_SCENE_FLOAT_STRIDE, L.f, sizeof(L.f));
        }

        (void)wl_desktop_submit_scene_c(g_ipc.owner_token, ints, floats,
                                        (int)sh.layer_count, sh.clear_argb, sh.layout_epoch);
        __atomic_store_n(&g_ipc.wants_vsync,
                         (sh.flags & ORWM_SCENE_WANTS_VSYNC) ? 1 : 0, __ATOMIC_RELEASE);
        if (sh.focused_win_id != g_ipc.last_focused_win_id) {
            g_ipc.last_focused_win_id = sh.focused_win_id;
            if (g_ipc.cbs.on_focused_win_changed) {
                g_ipc.cbs.on_focused_win_changed((int)sh.focused_win_id);
            }
        }
        return 1;
    }

    case ORWM_C2H_CONFIGURE_WINS: {
        if (len < sizeof(struct orwm_c2h_cfg_hdr)) return 0;
        struct orwm_c2h_cfg_hdr ch;
        memcpy(&ch, body, sizeof(ch));
        if (ch.count > ORWM_MAX_WINS) return 0;
        if (len != sizeof(ch) + (size_t)ch.count * sizeof(struct orwm_win_cfg)) return 0;

        int32_t  win_ids[ORWM_MAX_WINS];
        int32_t  log_sizes[ORWM_MAX_WINS * 2];
        int32_t  scales120[ORWM_MAX_WINS];
        uint32_t wm_flags[ORWM_MAX_WINS];
        int32_t  culled[ORWM_MAX_WINS];
        const uint8_t *cp = body + sizeof(ch);
        for (uint32_t k = 0; k < ch.count; k++) {
            struct orwm_win_cfg wc;
            memcpy(&wc, cp + (size_t)k * sizeof(wc), sizeof(wc));
            win_ids[k] = (int32_t)wc.win_id;
            log_sizes[2U * k + 0U] = wc.log_w;
            log_sizes[2U * k + 1U] = wc.log_h;
            scales120[k] = wc.scale120;
            wm_flags[k] = wc.wm_flags;
            culled[k] = wc.culled ? 1 : 0;
        }
        pthread_mutex_lock(&g_ipc.out_lock);
        uint32_t ref_mhz = g_ipc.cached_hello.refresh_mhz;
        pthread_mutex_unlock(&g_ipc.out_lock);
        float hz = ref_mhz > 0U ? ((float)ref_mhz / 1000.0f) : 0.0f;

        (void)wl_desktop_set_windows_c(g_ipc.owner_token, win_ids, log_sizes,
                                       scales120, wm_flags, culled, (int)ch.count, hz);
        return 1;
    }

    case ORWM_C2H_SET_HIT_RECTS: {
        if (len < sizeof(struct orwm_c2h_hit_hdr)) return 0;
        struct orwm_c2h_hit_hdr hh;
        memcpy(&hh, body, sizeof(hh));
        if (hh.count > ORWM_MAX_HIT_RECTS) return 0;
        if (len != sizeof(hh) + (size_t)hh.count * sizeof(struct orwm_hit_rect)) return 0;

        pthread_mutex_lock(&g_ipc.hit_lock);
        if (hh.count > 0U) {
            memcpy(g_ipc.hit_rects, body + sizeof(hh),
                   (size_t)hh.count * sizeof(struct orwm_hit_rect));
        }
        g_ipc.hit_count = hh.count;
        pthread_mutex_unlock(&g_ipc.hit_lock);
        return 1;
    }

    case ORWM_C2H_WIN_ACTION: {
        if (len != sizeof(struct orwm_c2h_win_action)) return 0;
        struct orwm_c2h_win_action wa;
        memcpy(&wa, body, sizeof(wa));
        if (wa.action < ORWM_WIN_ACT_CLOSE || wa.action > ORWM_WIN_ACT_HIDE_IME) return 0;
        if (g_ipc.cbs.on_win_action) {
            g_ipc.cbs.on_win_action((int)wa.win_id, (int)wa.action);
        }
        return 1;
    }

    case ORWM_C2H_ROUTE_TOUCH: {
        if (len != sizeof(struct orwm_c2h_route_touch)) return 0;
        struct orwm_c2h_route_touch rt;
        memcpy(&rt, body, sizeof(rt));
        if (rt.kind > ORWM_TOUCH_PTR_UP) return 0;
        wl_input_route_touch_logical_c((int)rt.win_id, (int)rt.popup_id, (int)rt.kind,
                                       rt.time_ms, (int32_t)rt.pointer_id,
                                       rt.local_x, rt.local_y);
        return 1;
    }

    case ORWM_C2H_ROUTE_POINTER: {
        if (len != sizeof(struct orwm_c2h_route_pointer)) return 0;
        struct orwm_c2h_route_pointer rp;
        memcpy(&rp, body, sizeof(rp));
        if (rp.kind > ORWM_PTR_LEAVE) return 0;
        wl_input_route_pointer_logical_c((int)rp.win_id, (int)rp.popup_id, (int)rp.kind,
                                         rp.time_ms, rp.local_x, rp.local_y, rp.arg);
        return 1;
    }

    case ORWM_C2H_ROUTE_KEY: {
        if (len != sizeof(struct orwm_c2h_route_key)) return 0;
        struct orwm_c2h_route_key rk;
        memcpy(&rk, body, sizeof(rk));
        wl_input_route_key_c((int)rk.win_id, rk.time_ms, (int)rk.evdev_key,
                             rk.state ? 1 : 0, (int)rk.mods_depressed, (int)rk.mods_locked);
        return 1;
    }

    case ORWM_C2H_HOST_ACTION: {
        if (len != sizeof(struct orwm_c2h_host_action)) return 0;
        struct orwm_c2h_host_action ha;
        memcpy(&ha, body, sizeof(ha));
        if (ha.action < ORWM_HOST_ACT_OPEN_LAUNCHER ||
            ha.action > ORWM_HOST_ACT_HAPTIC_LONG_PRESS) {
            return 0;
        }
        if (g_ipc.cbs.on_host_action) {
            g_ipc.cbs.on_host_action((int)ha.action, ha.arg);
        }
        return 1;
    }

    case ORWM_C2H_OVERLAY_ATTACH: {
        if (len != sizeof(struct orwm_c2h_overlay_attach)) return 0;
        int fd = ipc_pop_in_fd();
        if (fd < 0) return 0;
        struct orwm_c2h_overlay_attach oa;
        memcpy(&oa, body, sizeof(oa));
        /* 1..ORWM_MAX_OVERLAYS matches wlgpu_desktop_* (0 = free-all). */
        struct stat st;
        int valid = (oa.tex_id >= 1U && oa.tex_id <= ORWM_MAX_OVERLAYS &&
                     oa.width > 0U && oa.width <= WLGPU_OVERLAY_MAX_DIM_PX &&
                     oa.height > 0U && oa.height <= WLGPU_OVERLAY_MAX_DIM_PX &&
                     oa.stride_bytes <= (uint32_t)INT32_MAX &&
                     (uint64_t)oa.stride_bytes >= (uint64_t)oa.width * 4ULL &&
                     oa.byte_size > 0U && oa.byte_size <= WLGPU_OVERLAY_SINGLE_BYTES_CAP &&
                     (uint64_t)(oa.height - 1U) * (uint64_t)oa.stride_bytes +
                         (uint64_t)oa.width * 4ULL <= (uint64_t)oa.byte_size &&
                     fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
                     st.st_size >= (off_t)oa.byte_size);
        if (!valid) {
            close(fd);
            return 0;
        }
        void *ptr = mmap(NULL, (size_t)oa.byte_size, PROT_READ, MAP_SHARED, fd, 0);
        close(fd);
        if (ptr == MAP_FAILED) return 0;

        uint32_t idx = oa.tex_id - 1U;
        ipc_unmap_overlay_slot(idx);
        g_ipc.overlays[idx] = (struct wm_overlay_slot){
            .ptr          = ptr,
            .byte_size    = (size_t)oa.byte_size,
            .width        = oa.width,
            .height       = oa.height,
            .stride_bytes = oa.stride_bytes,
        };
        return 1;
    }

    case ORWM_C2H_OVERLAY_COMMIT: {
        if (len != sizeof(struct orwm_c2h_overlay_commit)) return 0;
        struct orwm_c2h_overlay_commit oc;
        memcpy(&oc, body, sizeof(oc));
        if (oc.tex_id < 1U || oc.tex_id > ORWM_MAX_OVERLAYS) return 0;
        struct wm_overlay_slot *slot = &g_ipc.overlays[oc.tex_id - 1U];
        if (!slot->ptr) return 0;

        size_t byte_off = 0;
        if (!(oc.dirty_x == 0U && oc.dirty_y == 0U && oc.dirty_w == 0U && oc.dirty_h == 0U)) {
            if (oc.dirty_w == 0U || oc.dirty_h == 0U ||
                (uint64_t)oc.dirty_x + (uint64_t)oc.dirty_w > (uint64_t)slot->width ||
                (uint64_t)oc.dirty_y + (uint64_t)oc.dirty_h > (uint64_t)slot->height) {
                return 0;
            }
            byte_off = (size_t)oc.dirty_y * (size_t)slot->stride_bytes + (size_t)oc.dirty_x * 4U;
        }
        (void)wl_desktop_upload_overlay_c(g_ipc.owner_token, (int32_t)oc.tex_id,
                                          (int32_t)slot->width, (int32_t)slot->height,
                                          (int32_t)oc.dirty_x, (int32_t)oc.dirty_y,
                                          (int32_t)oc.dirty_w, (int32_t)oc.dirty_h,
                                          (const uint8_t *)slot->ptr, slot->byte_size,
                                          byte_off, (int32_t)slot->stride_bytes);
        return 1;
    }

    case ORWM_C2H_OVERLAY_FREE: {
        if (len != sizeof(struct orwm_c2h_overlay_free)) return 0;
        struct orwm_c2h_overlay_free of;
        memcpy(&of, body, sizeof(of));
        if (of.tex_id > ORWM_MAX_OVERLAYS) return 0;
        if (of.tex_id == 0U) {
            ipc_free_all_overlays();
        } else {
            ipc_unmap_overlay_slot(of.tex_id - 1U);
            wl_desktop_free_overlay_c(g_ipc.owner_token, (int32_t)of.tex_id);
        }
        return 1;
    }

    default:
        return 0;
    }
}

/* Read & dispatch C2H messages. Returns 0 ok, -1 disconnect. */
static int ipc_read_client(void) {
    for (;;) {
        int eof = 0;
        for (;;) {
            if (g_ipc.in_cap - g_ipc.in_len < 4096U) break;
            struct iovec iov = {
                .iov_base = g_ipc.in_buf + g_ipc.in_len,
                .iov_len  = g_ipc.in_cap - g_ipc.in_len,
            };
            char cbuf[CMSG_SPACE(sizeof(int) * WM_IPC_MAX_IN_FDS)];
            struct msghdr msg;
            memset(&msg, 0, sizeof(msg));
            msg.msg_iov = &iov;
            msg.msg_iovlen = 1;
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);

            ssize_t n = recvmsg(g_ipc.client_fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                return -1;
            }
            if (n == 0) {
                eof = 1;
                break;
            }
            g_ipc.in_len += (size_t)n;

            int fd_err = (msg.msg_flags & MSG_CTRUNC) ? 1 : 0;
            for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                    int nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                    int *fds = (int *)CMSG_DATA(cm);
                    for (int i = 0; i < nf; i++) {
                        if (!fd_err && g_ipc.in_nfds < WM_IPC_MAX_IN_FDS) {
                            g_ipc.in_fds[g_ipc.in_nfds++] = fds[i];
                        } else {
                            close(fds[i]);
                            fd_err = 1;
                        }
                    }
                }
            }
            if (fd_err) return -1;
        }

        size_t off = 0;
        while (g_ipc.in_len - off >= sizeof(struct orwm_hdr)) {
            struct orwm_hdr hdr;
            memcpy(&hdr, g_ipc.in_buf + off, sizeof(hdr));
            if (hdr.len > ORWM_MAX_PAYLOAD) return -1;
            size_t frame_sz = sizeof(hdr) + (size_t)hdr.len;
            if (g_ipc.in_len - off < frame_sz) break;
            if (!ipc_handle_frame(hdr.type, hdr.flags,
                                  g_ipc.in_buf + off + sizeof(hdr), hdr.len)) {
                return -1;
            }
            off += frame_sz;
        }
        if (off > 0) {
            g_ipc.in_len -= off;
            if (g_ipc.in_len > 0) {
                memmove(g_ipc.in_buf, g_ipc.in_buf + off, g_ipc.in_len);
            }
        }
        if (eof) return -1;
        if (off == 0) break;
    }
    return 0;
}

static void *wm_ipc_loop(void *arg) {
    (void)arg;
    prctl(PR_SET_NAME, "wl-wm-ipc", 0, 0, 0);

    for (;;) {
        if (__atomic_load_n(&g_ipc.stop_req, __ATOMIC_ACQUIRE)) break;

        if (g_ipc.client_fd >= 0 && ipc_flush_out() < 0) {
            ipc_disconnect_client();
        }

        struct pollfd pfds[3];
        int nfds = 0;
        pfds[nfds++] = (struct pollfd){ .fd = g_ipc.listen_fd, .events = POLLIN };
        pfds[nfds++] = (struct pollfd){ .fd = g_ipc.wake_fd,   .events = POLLIN };
        int cli_idx = -1;
        if (g_ipc.client_fd >= 0) {
            pthread_mutex_lock(&g_ipc.out_lock);
            int want_out = (g_ipc.out_used > 0 || g_ipc.out_overflow);
            pthread_mutex_unlock(&g_ipc.out_lock);
            cli_idx = nfds++;
            pfds[cli_idx] = (struct pollfd){
                .fd = g_ipc.client_fd,
                .events = (short)(POLLIN | (want_out ? POLLOUT : 0)),
            };
        }

        int pr = poll(pfds, (nfds_t)nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (__atomic_load_n(&g_ipc.stop_req, __ATOMIC_ACQUIRE)) break;

        if (pfds[1].revents & POLLIN) {
            uint64_t tmp = 0;
            ssize_t r = read(g_ipc.wake_fd, &tmp, sizeof(tmp));
            (void)r;
        }

        if (cli_idx >= 0 && g_ipc.client_fd >= 0) {
            short re = pfds[cli_idx].revents;
            int dead = 0;
            if (re & POLLIN) {
                if (ipc_read_client() < 0) dead = 1;
            }
            if (!dead && (re & (POLLERR | POLLHUP | POLLNVAL))) {
                dead = 1;
            }
            if (!dead) {
                if (ipc_flush_out() < 0) dead = 1;
            }
            if (dead) {
                ipc_disconnect_client();
            }
        }

        if (pfds[0].revents & POLLIN) {
            ipc_accept_client();
        }
    }

    ipc_disconnect_client();
    return NULL;
}

static void wl_wm_ipc_stop_locked(void) {
    if (!g_ipc.running) return;
    __atomic_store_n(&g_ipc.stop_req, 1, __ATOMIC_RELEASE);
    ipc_wake();
    pthread_join(g_ipc.thread, NULL);

    g_ipc.running = 0;
    __atomic_store_n(&g_ipc.stop_req, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.connected, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.wants_vsync, 0, __ATOMIC_RELEASE);

    if (g_ipc.listen_fd >= 0) {
        close(g_ipc.listen_fd);
        g_ipc.listen_fd = -1;
    }
    int wfd = __atomic_exchange_n(&g_ipc.wake_fd, -1, __ATOMIC_ACQ_REL);
    if (wfd >= 0) close(wfd);
    if (g_ipc.sock_path[0]) {
        unlink(g_ipc.sock_path);
        g_ipc.sock_path[0] = '\0';
    }

    pthread_mutex_lock(&g_ipc.out_lock);
    free(g_ipc.out_buf);
    g_ipc.out_buf = NULL;
    g_ipc.out_cap = 0;
    g_ipc.out_head = 0;
    g_ipc.out_used = 0;
    g_ipc.out_overflow = 0;
    g_ipc.out_client_fd = -1;
    pthread_mutex_unlock(&g_ipc.out_lock);

    free(g_ipc.in_buf);
    g_ipc.in_buf = NULL;
    g_ipc.in_cap = 0;
    g_ipc.in_len = 0;
    g_ipc.owner_token = 0;
    memset(&g_ipc.cbs, 0, sizeof(g_ipc.cbs));
}

int wl_wm_ipc_start(uint64_t owner_token, const char *sock_path,
                    const struct orwm_h2c_hello *initial_hello,
                    const struct wl_wm_ipc_cbs *cbs) {
    if (!sock_path || !sock_path[0]) return 0;
    size_t plen = strlen(sock_path);
    if (plen >= sizeof(g_ipc.sock_path)) return 0;

    pthread_mutex_lock(&g_ipc.ctl_lock);
    wl_wm_ipc_stop_locked();

    uint8_t *ibuf = malloc(WM_IPC_IN_CAP);
    uint8_t *obuf = malloc(WM_IPC_OUT_CAP);
    if (!ibuf || !obuf) {
        free(ibuf);
        free(obuf);
        pthread_mutex_unlock(&g_ipc.ctl_lock);
        return 0;
    }

    unlink(sock_path);
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (sfd < 0) {
        free(ibuf);
        free(obuf);
        pthread_mutex_unlock(&g_ipc.ctl_lock);
        return 0;
    }

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    memcpy(un.sun_path, sock_path, plen + 1);
    socklen_t ulen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + plen + 1);
    if (bind(sfd, (struct sockaddr *)&un, ulen) != 0 ||
        chmod(sock_path, 0600) != 0 ||
        listen(sfd, 4) != 0) {
        LOGW("wl-wm-ipc: bind/chmod/listen(%s) failed: %s", sock_path, strerror(errno));
        close(sfd);
        unlink(sock_path);
        free(ibuf);
        free(obuf);
        pthread_mutex_unlock(&g_ipc.ctl_lock);
        return 0;
    }

    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) {
        close(sfd);
        unlink(sock_path);
        free(ibuf);
        free(obuf);
        pthread_mutex_unlock(&g_ipc.ctl_lock);
        return 0;
    }

    g_ipc.owner_token = (int64_t)owner_token;
    memcpy(g_ipc.sock_path, sock_path, plen + 1);
    if (cbs) g_ipc.cbs = *cbs;
    else memset(&g_ipc.cbs, 0, sizeof(g_ipc.cbs));
    g_ipc.listen_fd = sfd;
    __atomic_store_n(&g_ipc.wake_fd, efd, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.stop_req, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.connected, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ipc.wants_vsync, 0, __ATOMIC_RELEASE);
    g_ipc.client_fd = -1;
    g_ipc.client_hello_ok = 0;
    g_ipc.last_focused_win_id = 0;
    g_ipc.in_buf = ibuf;
    g_ipc.in_cap = WM_IPC_IN_CAP;
    g_ipc.in_len = 0;
    g_ipc.in_nfds = 0;
    memset(g_ipc.overlays, 0, sizeof(g_ipc.overlays));

    pthread_mutex_lock(&g_ipc.out_lock);
    if (initial_hello) {
        g_ipc.cached_hello = *initial_hello;
    } else {
        memset(&g_ipc.cached_hello, 0, sizeof(g_ipc.cached_hello));
    }
    g_ipc.cached_hello.magic = ORWM_MAGIC;
    g_ipc.cached_hello.proto_ver = ORWM_PROTO_VER;
    g_ipc.out_buf = obuf;
    g_ipc.out_cap = WM_IPC_OUT_CAP;
    g_ipc.out_head = 0;
    g_ipc.out_used = 0;
    g_ipc.out_overflow = 0;
    g_ipc.out_client_fd = -1;
    pthread_mutex_unlock(&g_ipc.out_lock);

    ipc_reset_hit_state();

    if (pthread_create(&g_ipc.thread, NULL, wm_ipc_loop, NULL) != 0) {
        close(sfd);
        close(efd);
        unlink(g_ipc.sock_path);
        g_ipc.sock_path[0] = '\0';
        g_ipc.listen_fd = -1;
        __atomic_store_n(&g_ipc.wake_fd, -1, __ATOMIC_RELEASE);
        pthread_mutex_lock(&g_ipc.out_lock);
        g_ipc.out_buf = NULL;
        g_ipc.out_cap = 0;
        pthread_mutex_unlock(&g_ipc.out_lock);
        free(ibuf);
        free(obuf);
        g_ipc.in_buf = NULL;
        g_ipc.in_cap = 0;
        pthread_mutex_unlock(&g_ipc.ctl_lock);
        return 0;
    }

    g_ipc.running = 1;
    pthread_mutex_unlock(&g_ipc.ctl_lock);
    return 1;
}

void wl_wm_ipc_stop(void) {
    pthread_mutex_lock(&g_ipc.ctl_lock);
    wl_wm_ipc_stop_locked();
    pthread_mutex_unlock(&g_ipc.ctl_lock);
}

int wl_wm_ipc_is_connected(void) {
    return __atomic_load_n(&g_ipc.connected, __ATOMIC_ACQUIRE);
}

int wl_wm_ipc_wants_vsync(void) {
    return __atomic_load_n(&g_ipc.wants_vsync, __ATOMIC_ACQUIRE);
}

int wl_wm_ipc_get_hit_rect(uint32_t win_id, struct orwm_hit_rect *out) {
    if (win_id == 0U || !out) return 0;
    int found = 0;
    pthread_mutex_lock(&g_ipc.hit_lock);
    for (uint32_t i = 0; i < g_ipc.hit_count; i++) {
        const struct orwm_hit_rect *r = &g_ipc.hit_rects[i];
        if (r->win_id == win_id &&
            wm_f32_finite(r->dst_x) && wm_f32_finite(r->dst_y) &&
            wm_f32_finite(r->dst_w) && wm_f32_finite(r->dst_h) &&
            r->dst_w > 0.0f && r->dst_h > 0.0f) {
            *out = *r;
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_ipc.hit_lock);
    return found;
}

/* --- Hit-rect helpers & zero-roundtrip C input fast-path --- */

static int hit_rect_contains(const struct orwm_hit_rect *r, float x, float y) {
    if (!r || !wm_f32_finite(x) || !wm_f32_finite(y)) return 0;
    if (!wm_f32_finite(r->dst_x) || !wm_f32_finite(r->dst_y) ||
        !wm_f32_finite(r->dst_w) || !wm_f32_finite(r->dst_h)) {
        return 0;
    }
    if (!(r->dst_w > 0.0f) || !(r->dst_h > 0.0f) || r->log_w <= 0 || r->log_h <= 0) {
        return 0;
    }
    return x >= r->dst_x && x < (r->dst_x + r->dst_w) &&
           y >= r->dst_y && y < (r->dst_y + r->dst_h);
}

static void hit_rect_map_local(const struct orwm_hit_rect *r, float x, float y,
                               float *out_lx, float *out_ly) {
    float lx = 0.0f, ly = 0.0f;
    if (r && r->dst_w > 0.0f && r->dst_h > 0.0f && r->log_w > 0 && r->log_h > 0 &&
        wm_f32_finite(x) && wm_f32_finite(y)) {
        lx = (x - r->dst_x) * (float)r->log_w / r->dst_w;
        ly = (y - r->dst_y) * (float)r->log_h / r->dst_h;
    }
    *out_lx = lx;
    *out_ly = ly;
}

static const struct orwm_hit_rect *hit_find_topmost_locked(float x, float y) {
    for (uint32_t i = 0; i < g_ipc.hit_count; i++) {
        if (hit_rect_contains(&g_ipc.hit_rects[i], x, y)) {
            return &g_ipc.hit_rects[i];
        }
    }
    return NULL;
}

static void hit_refresh_rect_locked(uint32_t win_id, struct orwm_hit_rect *inout) {
    for (uint32_t i = 0; i < g_ipc.hit_count; i++) {
        if (g_ipc.hit_rects[i].win_id == win_id &&
            g_ipc.hit_rects[i].dst_w > 0.0f && g_ipc.hit_rects[i].dst_h > 0.0f &&
            g_ipc.hit_rects[i].log_w > 0 && g_ipc.hit_rects[i].log_h > 0) {
            *inout = g_ipc.hit_rects[i];
            return;
        }
    }
}

int wl_wm_ipc_dispatch_touch(uint32_t action, uint32_t time_ms, uint32_t active_id,
                             uint32_t count, const struct orwm_touch_pt *pts) {
    if (count > ORWM_MAX_TOUCH) count = ORWM_MAX_TOUCH;
    if (count > 0U && !pts) return 0;

    uint32_t route_win = 0, route_ptr = 0;
    int route_action = -1;
    float lx = 0.0f, ly = 0.0f;
    uint32_t cancel_win = 0, cancel_ptr = 0;

    pthread_mutex_lock(&g_ipc.hit_lock);
    if (g_ipc.fast_touch_win_id > 0U) {
        uint32_t fwin = g_ipc.fast_touch_win_id;
        uint32_t fptr = g_ipc.fast_touch_ptr_id;
        hit_refresh_rect_locked(fwin, &g_ipc.fast_touch_rect);
        struct orwm_hit_rect r = g_ipc.fast_touch_rect;

        if (count >= 2U) {
            /* Multi-touch escalates to WM (e.g. 2/3-finger gesture): cancel client touch first. */
            g_ipc.fast_touch_win_id = 0;
            g_ipc.fast_touch_ptr_id = 0;
            cancel_win = fwin;
            cancel_ptr = fptr;
        } else if (action == ORWM_TOUCH_MOVE && count == 1U) {
            hit_rect_map_local(&r, pts[0].x, pts[0].y, &lx, &ly);
            route_win = fwin;
            route_ptr = pts[0].id;
            route_action = ORWM_TOUCH_MOVE;
        } else if (action == ORWM_TOUCH_UP || action == ORWM_TOUCH_CANCEL ||
                   action == ORWM_TOUCH_PTR_UP) {
            if (count >= 1U) hit_rect_map_local(&r, pts[0].x, pts[0].y, &lx, &ly);
            g_ipc.fast_touch_win_id = 0;
            g_ipc.fast_touch_ptr_id = 0;
            route_win = fwin;
            route_ptr = count >= 1U ? pts[0].id : fptr;
            route_action = (action == ORWM_TOUCH_CANCEL) ? ORWM_TOUCH_CANCEL : ORWM_TOUCH_UP;
        } else {
            g_ipc.fast_touch_win_id = 0;
            g_ipc.fast_touch_ptr_id = 0;
            cancel_win = fwin;
            cancel_ptr = fptr;
        }
    } else if (action == ORWM_TOUCH_DOWN && count == 1U) {
        const struct orwm_hit_rect *r = hit_find_topmost_locked(pts[0].x, pts[0].y);
        uint32_t need = ORWM_HIT_PASSTHROUGH_TOUCH | ORWM_HIT_FOCUSED;
        if (r && r->win_id > 0U && (r->flags & need) == need) {
            g_ipc.fast_touch_win_id = r->win_id;
            g_ipc.fast_touch_ptr_id = pts[0].id;
            g_ipc.fast_touch_rect = *r;
            hit_rect_map_local(r, pts[0].x, pts[0].y, &lx, &ly);
            route_win = r->win_id;
            route_ptr = pts[0].id;
            route_action = ORWM_TOUCH_DOWN;
        }
    }
    pthread_mutex_unlock(&g_ipc.hit_lock);

    if (route_win > 0U && route_action >= 0) {
        wl_input_route_touch_logical_c((int)route_win, 0, route_action,
                                       time_ms, (int32_t)route_ptr, lx, ly);
        return 1;
    }
    if (cancel_win > 0U) {
        wl_input_route_touch_logical_c((int)cancel_win, 0, ORWM_TOUCH_CANCEL,
                                       time_ms, (int32_t)cancel_ptr, 0.0f, 0.0f);
    }

    struct orwm_h2c_touch hdr = {
        .action    = action,
        .time_ms   = time_ms,
        .active_id = active_id,
        .count     = count,
    };
    ipc_enqueue_parts(ORWM_H2C_TOUCH, 0,
                      &hdr, sizeof(hdr),
                      pts, (size_t)count * sizeof(struct orwm_touch_pt),
                      NULL, 0);
    return 0;
}

int wl_wm_ipc_dispatch_pointer(uint32_t kind, uint32_t time_ms, float x, float y, int32_t arg) {
    uint32_t route_win = 0, leave_win = 0;
    float lx = 0.0f, ly = 0.0f;
    int fast = 0;

    pthread_mutex_lock(&g_ipc.hit_lock);
    if (kind == ORWM_PTR_BTN_DOWN) {
        const struct orwm_hit_rect *r = g_ipc.wm_ptr_grab == 0U ? hit_find_topmost_locked(x, y) : NULL;
        uint32_t need = ORWM_HIT_PASSTHROUGH_POINTER | ORWM_HIT_FOCUSED;
        if (r && r->win_id > 0U && (r->flags & need) == need) {
            g_ipc.fast_ptr_win_id = r->win_id;
            g_ipc.fast_ptr_buttons++;
            g_ipc.fast_ptr_rect = *r;
            g_ipc.last_hover_win_id = r->win_id;
            hit_rect_map_local(r, x, y, &lx, &ly);
            route_win = r->win_id;
            fast = 1;
        } else {
            g_ipc.wm_ptr_grab++;
        }
    } else if (kind == ORWM_PTR_BTN_UP) {
        if (g_ipc.wm_ptr_grab > 0U) {
            g_ipc.wm_ptr_grab--;
        } else if (g_ipc.fast_ptr_buttons > 0U && g_ipc.fast_ptr_win_id > 0U) {
            uint32_t fwin = g_ipc.fast_ptr_win_id;
            hit_refresh_rect_locked(fwin, &g_ipc.fast_ptr_rect);
            hit_rect_map_local(&g_ipc.fast_ptr_rect, x, y, &lx, &ly);
            g_ipc.fast_ptr_buttons--;
            if (g_ipc.fast_ptr_buttons == 0U) g_ipc.fast_ptr_win_id = 0;
            route_win = fwin;
            fast = 1;
        } else {
            const struct orwm_hit_rect *r = hit_find_topmost_locked(x, y);
            uint32_t need = ORWM_HIT_PASSTHROUGH_POINTER | ORWM_HIT_FOCUSED;
            if (r && r->win_id > 0U && (r->flags & need) == need) {
                hit_rect_map_local(r, x, y, &lx, &ly);
                route_win = r->win_id;
                fast = 1;
            }
        }
    } else if (kind == ORWM_PTR_MOTION) {
        if (g_ipc.wm_ptr_grab == 0U) {
            if (g_ipc.fast_ptr_buttons > 0U && g_ipc.fast_ptr_win_id > 0U) {
                uint32_t fwin = g_ipc.fast_ptr_win_id;
                hit_refresh_rect_locked(fwin, &g_ipc.fast_ptr_rect);
                hit_rect_map_local(&g_ipc.fast_ptr_rect, x, y, &lx, &ly);
                route_win = fwin;
                fast = 1;
            } else {
                const struct orwm_hit_rect *r = hit_find_topmost_locked(x, y);
                if (r && r->win_id > 0U && (r->flags & ORWM_HIT_PASSTHROUGH_POINTER) != 0U) {
                    if (g_ipc.last_hover_win_id > 0U && g_ipc.last_hover_win_id != r->win_id) {
                        leave_win = g_ipc.last_hover_win_id;
                    }
                    g_ipc.last_hover_win_id = r->win_id;
                    hit_rect_map_local(r, x, y, &lx, &ly);
                    route_win = r->win_id;
                    fast = 1;
                } else if (g_ipc.last_hover_win_id > 0U) {
                    leave_win = g_ipc.last_hover_win_id;
                    g_ipc.last_hover_win_id = 0;
                }
            }
        }
    } else if (kind == ORWM_PTR_SCROLL_V || kind == ORWM_PTR_SCROLL_H) {
        if (g_ipc.wm_ptr_grab == 0U) {
            const struct orwm_hit_rect *r = hit_find_topmost_locked(x, y);
            if (r && r->win_id > 0U && (r->flags & ORWM_HIT_PASSTHROUGH_POINTER) != 0U) {
                hit_rect_map_local(r, x, y, &lx, &ly);
                route_win = r->win_id;
                fast = 1;
            }
        }
    } else if (kind == ORWM_PTR_LEAVE) {
        if (g_ipc.last_hover_win_id > 0U) {
            leave_win = g_ipc.last_hover_win_id;
            g_ipc.last_hover_win_id = 0;
        }
    }
    pthread_mutex_unlock(&g_ipc.hit_lock);

    if (leave_win > 0U) {
        wl_input_route_pointer_logical_c((int)leave_win, 0, ORWM_PTR_LEAVE,
                                         time_ms, 0.0f, 0.0f, 0);
    }
    if (fast && route_win > 0U) {
        wl_input_route_pointer_logical_c((int)route_win, 0, (int)kind,
                                         time_ms, lx, ly, arg);
        return 1;
    }

    struct orwm_h2c_pointer msg = {
        .kind    = kind,
        .time_ms = time_ms,
        .x       = x,
        .y       = y,
        .arg     = arg,
    };
    ipc_enqueue_parts(ORWM_H2C_POINTER, 0, &msg, sizeof(msg), NULL, 0, NULL, 0);
    return 0;
}

/* --- Non-blocking H2C event emitters --- */

void wl_wm_ipc_send_output(const struct orwm_h2c_output *out) {
    if (!out) return;
    pthread_mutex_lock(&g_ipc.out_lock);
    g_ipc.cached_hello.canvas_w    = out->canvas_w;
    g_ipc.cached_hello.canvas_h    = out->canvas_h;
    g_ipc.cached_hello.density_dpi = out->density_dpi;
    g_ipc.cached_hello.refresh_mhz = out->refresh_mhz;
    g_ipc.cached_hello.safe_l      = out->safe_l;
    g_ipc.cached_hello.safe_t      = out->safe_t;
    g_ipc.cached_hello.safe_r      = out->safe_r;
    g_ipc.cached_hello.safe_b      = out->safe_b;
    g_ipc.cached_hello.ime_bottom  = out->ime_bottom;
    g_ipc.cached_hello.flags       = out->flags;
    pthread_mutex_unlock(&g_ipc.out_lock);

    ipc_enqueue_parts(ORWM_H2C_OUTPUT, 0, out, sizeof(*out), NULL, 0, NULL, 0);
}

void wl_wm_ipc_send_win_meta(int is_update, uint32_t win_id, uint32_t parent_id,
                             int32_t client_w, int32_t client_h, uint32_t flags,
                             const char *title, const char *app_id) {
    size_t tlen = title ? strlen(title) : 0U;
    size_t alen = app_id ? strlen(app_id) : 0U;
    if (tlen > 1024U) tlen = 1024U;
    if (alen > 512U) alen = 512U;

    struct orwm_h2c_win_meta meta = {
        .win_id     = win_id,
        .parent_id  = parent_id,
        .client_w   = client_w,
        .client_h   = client_h,
        .flags      = flags,
        .title_len  = (uint16_t)tlen,
        .app_id_len = (uint16_t)alen,
    };
    ipc_enqueue_parts(is_update ? ORWM_H2C_WIN_UPDATE : ORWM_H2C_WIN_OPEN, 0,
                      &meta, sizeof(meta), title, tlen, app_id, alen);
}

void wl_wm_ipc_send_win_close(uint32_t win_id) {
    struct orwm_h2c_win_close msg = { .win_id = win_id };
    ipc_enqueue_parts(ORWM_H2C_WIN_CLOSE, 0, &msg, sizeof(msg), NULL, 0, NULL, 0);
}

void wl_wm_ipc_send_win_req(uint32_t win_id, uint32_t req_kind, uint32_t arg0, uint32_t arg1) {
    struct orwm_h2c_win_req msg = {
        .win_id   = win_id,
        .req_kind = req_kind,
        .arg0     = arg0,
        .arg1     = arg1,
    };
    ipc_enqueue_parts(ORWM_H2C_WIN_REQ, 0, &msg, sizeof(msg), NULL, 0, NULL, 0);
}

void wl_wm_ipc_send_vsync(uint64_t now_ns) {
    if (!__atomic_load_n(&g_ipc.wants_vsync, __ATOMIC_ACQUIRE)) return;
    struct orwm_h2c_vsync msg = {
        .now_lo = (uint32_t)(now_ns & 0xFFFFFFFFULL),
        .now_hi = (uint32_t)(now_ns >> 32),
    };
    ipc_enqueue_parts(ORWM_H2C_VSYNC, 0, &msg, sizeof(msg), NULL, 0, NULL, 0);
}

void wl_wm_ipc_send_key(uint32_t time_ms, uint32_t evdev_key, uint32_t state,
                        uint32_t mods_depressed, uint32_t mods_locked) {
    struct orwm_h2c_key msg = {
        .time_ms        = time_ms,
        .evdev_key      = evdev_key,
        .state          = state,
        .mods_depressed = mods_depressed,
        .mods_locked    = mods_locked,
    };
    ipc_enqueue_parts(ORWM_H2C_KEY, 0, &msg, sizeof(msg), NULL, 0, NULL, 0);
}

void wl_wm_ipc_send_back(void) {
    ipc_enqueue_parts(ORWM_H2C_BACK, 0, NULL, 0, NULL, 0, NULL, 0);
}
