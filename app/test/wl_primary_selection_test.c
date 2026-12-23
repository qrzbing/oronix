/*
 * Host unit & integration tests for W2-2-A (zwp_primary_selection_v1):
 *   (a) c->is_box64 hides zwp_primary_selection_device_manager_v1 and rejects forced bind
 *   (b) Setting/receiving/clearing primary selection emits ZERO CB_CLIP_* callbacks and
 *       leaves g_sel / host clipboard untouched
 *   (c) Cross-client select + focus switch + receive(mime, fd) pipe transfer end-to-end
 *   (d) ext_data_control_v1 & zwlr_data_control_v1 (v2) set_primary_selection &
 *       primary_selection offer interop (and zwlr v1 gating)
 *   (e) Source destroy / client disconnect clears g_prim_sel cleanly with no dangling refs
 *   (f) Error / destroyed / stale / disabled / dead-source receive (op == 0) paths close
 *       incoming fd with zero FD leaks (verified via fcntl(F_GETFD) and /proc/self/fd)
 */
#include "wl_test_harness.h"
#include <assert.h>
#include <dirent.h>

JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(
    JNIEnv *env, jclass cls, jboolean allow);

static int g_checks = 0;
#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "FAIL at %s:%d: %s\n", __FILE__, __LINE__, #cond); abort(); } g_checks++; } while (0)

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    assert(d != NULL);
    int n = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] == '.') continue;
        n++;
    }
    closedir(d);
    return n - 1; /* exclude opendir()'s own fd */
}

/* ============================================================================
 * Mock JNI & callback recorder (for real-socket E2E suites)
 * ============================================================================ */

enum mock_kind { MOCK_STR = 1, MOCK_BYTES = 2 };
struct mock_obj {
    enum mock_kind kind;
    int owned;
    size_t len;
    void *data;
};

static struct mock_obj make_static_str(const char *s) {
    return (struct mock_obj){ .kind = MOCK_STR, .owned = 0, .len = strlen(s), .data = (void *)s };
}
static struct mock_obj make_static_bytes(const void *p, size_t n) {
    return (struct mock_obj){ .kind = MOCK_BYTES, .owned = 0, .len = n, .data = (void *)p };
}

#define MID_OPEN      ((jmethodID)1)
#define MID_CLIP_SET  ((jmethodID)8)
#define MID_CLIP_FILE ((jmethodID)19)
#define MID_OTHER     ((jmethodID)99)

static pthread_mutex_t g_cb_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cb_cv = PTHREAD_COND_INITIALIZER;
static int g_open_wids[32];
static int g_nopen_wids = 0;
static int g_clip_cb_count = 0;

static int wait_open_wid(int from_idx, int timeout_ms) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeout_ms / 1000;
    ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&g_cb_mtx);
    while (g_nopen_wids <= from_idx) {
        if (pthread_cond_timedwait(&g_cb_cv, &g_cb_mtx, &ts) == ETIMEDOUT) {
            pthread_mutex_unlock(&g_cb_mtx);
            return -1;
        }
    }
    int wid = g_open_wids[from_idx];
    pthread_mutex_unlock(&g_cb_mtx);
    return wid;
}

static int get_clip_cb_count(void) {
    pthread_mutex_lock(&g_cb_mtx);
    int n = g_clip_cb_count;
    pthread_mutex_unlock(&g_cb_mtx);
    return n;
}

static const struct JNINativeInterface_ g_mock_jni_vtable;
static JNIEnv g_mock_env = &g_mock_jni_vtable;
static const struct JNIInvokeInterface_ g_mock_vm_vtable;
static JavaVM g_mock_vm = &g_mock_vm_vtable;

static jint mock_attach(JavaVM *vm, JNIEnv **penv, void *args) { (void)vm; (void)args; *penv = &g_mock_env; return JNI_OK; }
static jint mock_detach(JavaVM *vm) { (void)vm; return JNI_OK; }
static const struct JNIInvokeInterface_ g_mock_vm_vtable = {
    .AttachCurrentThread = mock_attach,
    .DetachCurrentThread = mock_detach,
};

static jint mock_get_vm(JNIEnv *e, JavaVM **pvm) { (void)e; *pvm = &g_mock_vm; return JNI_OK; }
static jobject mock_new_gref(JNIEnv *e, jobject o) { (void)e; return o; }
static void mock_del_lref(JNIEnv *e, jobject o) {
    (void)e;
    if (!o) return;
    struct mock_obj *mo = (struct mock_obj *)o;
    if (mo->owned) { free(mo->data); free(mo); }
}
static jmethodID mock_get_smid(JNIEnv *e, jclass c, const char *name, const char *sig) {
    (void)e; (void)c; (void)sig;
    if (strcmp(name, "onWindowOpen") == 0) return MID_OPEN;
    if (strcmp(name, "onGuestClipboard") == 0) return MID_CLIP_SET;
    if (strcmp(name, "onGuestClipboardFile") == 0) return MID_CLIP_FILE;
    return MID_OTHER;
}
static jstring mock_new_str(JNIEnv *e, const char *s) {
    (void)e;
    struct mock_obj *mo = calloc(1, sizeof(*mo));
    assert(mo != NULL);
    mo->kind = MOCK_STR; mo->owned = 1;
    mo->data = strdup(s ? s : ""); assert(mo->data != NULL);
    mo->len = strlen((const char *)mo->data);
    return (jstring)mo;
}
static const char *mock_get_str(JNIEnv *e, jstring js, jboolean *isCopy) {
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    if (!js) return NULL;
    struct mock_obj *mo = (struct mock_obj *)js;
    assert(mo->kind == MOCK_STR);
    return (const char *)mo->data;
}
static void mock_rel_str(JNIEnv *e, jstring js, const char *s) { (void)e; (void)js; (void)s; }
static jbyteArray mock_new_barr(JNIEnv *e, jsize len) {
    (void)e;
    struct mock_obj *mo = calloc(1, sizeof(*mo));
    assert(mo != NULL);
    mo->kind = MOCK_BYTES; mo->owned = 1; mo->len = (size_t)len;
    mo->data = len > 0 ? calloc(1, (size_t)len) : NULL;
    return (jbyteArray)mo;
}
static void mock_set_breg(JNIEnv *e, jbyteArray arr, jsize start, jsize len, const jbyte *buf) {
    (void)e;
    struct mock_obj *mo = (struct mock_obj *)arr;
    assert(mo && mo->kind == MOCK_BYTES && (size_t)(start + len) <= mo->len);
    if (len > 0) memcpy((uint8_t *)mo->data + start, buf, (size_t)len);
}
static void mock_get_breg(JNIEnv *e, jbyteArray arr, jsize start, jsize len, jbyte *buf) {
    (void)e;
    struct mock_obj *mo = (struct mock_obj *)arr;
    assert(mo && mo->kind == MOCK_BYTES && (size_t)(start + len) <= mo->len);
    if (len > 0) memcpy(buf, (const uint8_t *)mo->data + start, (size_t)len);
}
static jsize mock_get_alen(JNIEnv *e, jarray arr) {
    (void)e;
    struct mock_obj *mo = (struct mock_obj *)arr;
    return mo ? (jsize)mo->len : 0;
}
static void mock_call_sv(JNIEnv *e, jclass c, jmethodID mid, ...) {
    (void)e; (void)c;
    va_list ap;
    va_start(ap, mid);
    if (mid == MID_OPEN) {
        int wid = va_arg(ap, int);
        pthread_mutex_lock(&g_cb_mtx);
        if (g_nopen_wids < 32) g_open_wids[g_nopen_wids++] = wid;
        pthread_cond_broadcast(&g_cb_cv);
        pthread_mutex_unlock(&g_cb_mtx);
    } else if (mid == MID_CLIP_SET || mid == MID_CLIP_FILE) {
        pthread_mutex_lock(&g_cb_mtx);
        g_clip_cb_count++;
        pthread_cond_broadcast(&g_cb_cv);
        pthread_mutex_unlock(&g_cb_mtx);
    }
    va_end(ap);
}
static jboolean mock_exc_chk(JNIEnv *e) { (void)e; return JNI_FALSE; }
static void mock_exc_desc(JNIEnv *e) { (void)e; }
static void mock_exc_clr(JNIEnv *e) { (void)e; }

static const struct JNINativeInterface_ g_mock_jni_vtable = {
    .GetJavaVM = mock_get_vm,
    .NewGlobalRef = mock_new_gref,
    .DeleteLocalRef = mock_del_lref,
    .GetStaticMethodID = mock_get_smid,
    .CallStaticVoidMethod = mock_call_sv,
    .NewStringUTF = mock_new_str,
    .GetStringUTFChars = mock_get_str,
    .ReleaseStringUTFChars = mock_rel_str,
    .NewByteArray = mock_new_barr,
    .SetByteArrayRegion = mock_set_breg,
    .GetByteArrayRegion = mock_get_breg,
    .GetArrayLength = mock_get_alen,
    .ExceptionCheck = mock_exc_chk,
    .ExceptionDescribe = mock_exc_desc,
    .ExceptionClear = mock_exc_clr,
};

/* ============================================================================
 * Real UNIX-socket Wayland client helpers
 * ============================================================================ */

struct wire_ev {
    uint32_t obj;
    uint16_t op;
    size_t plen;
    uint8_t payload[256];
    int fd;
};

struct test_cli {
    int fd;
    uint32_t next_id;
    uint8_t rbuf[65536];
    size_t rlen;
    int rfds[64];
    int nrfds;
    struct wire_ev evs[512];
    int nevs;
    uint32_t reg_id, comp_id, xdg_id, seat_id;
    uint32_t ddm_id, ddev_id;
    uint32_t pmgr_id, pdev_id;
    uint32_t ext_dc_mgr_id, ext_dc_dev_id;
    uint32_t wlr_dc_mgr_id, wlr_dc_dev_id;
    int win_id;
};

static void cli_clear_evs(struct test_cli *c) {
    for (int i = 0; i < c->nevs; i++) {
        if (c->evs[i].fd >= 0) { close(c->evs[i].fd); c->evs[i].fd = -1; }
    }
    c->nevs = 0;
}

static void cli_connect(struct test_cli *c, const char *sock_path) {
    memset(c, 0, sizeof(*c));
    c->fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(c->fd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s", sock_path);
    assert(connect(c->fd, (struct sockaddr *)&un,
                   (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(sock_path) + 1)) == 0);
    c->next_id = 2;
}

static void cli_disconnect(struct test_cli *c) {
    cli_clear_evs(c);
    for (int i = 0; i < c->nrfds; i++) close(c->rfds[i]);
    c->nrfds = 0;
    if (c->fd >= 0) { close(c->fd); c->fd = -1; }
}

static void cli_send(struct test_cli *c, uint32_t obj, uint16_t op, const struct msg_buf *m, int send_fd) {
    size_t plen = m ? m->n : 0;
    uint32_t hdr[2] = { obj, (uint32_t)(((plen + 8) << 16) | op) };
    uint8_t frame[1040];
    assert(plen + 8 <= sizeof(frame));
    memcpy(frame, hdr, 8);
    if (plen > 0) memcpy(frame + 8, m->b, plen);

    struct iovec iov = { .iov_base = frame, .iov_len = plen + 8 };
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    if (send_fd >= 0) {
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &send_fd, sizeof(int));
    }
    ssize_t w = sendmsg(c->fd, &msg, MSG_NOSIGNAL);
    assert(w == (ssize_t)(plen + 8));
}

static int cli_pop_fd(struct test_cli *c) {
    if (c->nrfds <= 0) return -1;
    int fd = c->rfds[0];
    memmove(&c->rfds[0], &c->rfds[1], (size_t)(c->nrfds - 1) * sizeof(int));
    c->nrfds--;
    return fd;
}

static int cli_pump(struct test_cli *c, int timeout_ms) {
    struct pollfd pfd = { .fd = c->fd, .events = POLLIN };
    if (poll(&pfd, 1, timeout_ms) <= 0 || !(pfd.revents & POLLIN)) return 0;

    struct iovec iov = { .iov_base = c->rbuf + c->rlen, .iov_len = sizeof(c->rbuf) - c->rlen };
    char cbuf[CMSG_SPACE(sizeof(int) * 32)];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    ssize_t n = recvmsg(c->fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
    if (n <= 0) return 0;
    c->rlen += (size_t)n;

    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
            int nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            int *fds = (int *)CMSG_DATA(cm);
            for (int i = 0; i < nf; i++) {
                assert(c->nrfds < 64);
                c->rfds[c->nrfds++] = fds[i];
            }
        }
    }

    int parsed = 0;
    size_t off = 0;
    while (c->rlen - off >= 8) {
        uint32_t hdr[2];
        memcpy(hdr, c->rbuf + off, 8);
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xffff);
        assert(sz >= 8 && (sz & 3) == 0);
        if (c->rlen - off < sz) break;
        assert(c->nevs < 512);
        struct wire_ev *ev = &c->evs[c->nevs++];
        memset(ev, 0, sizeof(*ev));
        ev->obj = hdr[0];
        ev->op = op;
        ev->plen = sz - 8;
        ev->fd = -1;
        if (ev->plen > 0) {
            assert(ev->plen <= sizeof(ev->payload));
            memcpy(ev->payload, c->rbuf + off + 8, ev->plen);
        }
        /* Attach incoming SCM_RIGHTS fd only to source.send events (op 0 for prim/dc, op 1 for wl_data_source) */
        if (c->nrfds > 0 && ev->obj > 1 && ev->obj < WL_SERVER_ID_START &&
            ((ev->op == 0 && ev->plen >= 8) || (ev->op == 1 && ev->plen >= 4))) {
            if (ev->obj != c->reg_id && ev->obj != c->seat_id && ev->obj != c->ddev_id &&
                ev->obj != c->pdev_id && ev->obj != c->ext_dc_dev_id && ev->obj != c->wlr_dc_dev_id) {
                ev->fd = cli_pop_fd(c);
            }
        }
        off += sz;
        parsed++;
    }
    if (off > 0) {
        c->rlen -= off;
        if (c->rlen > 0) memmove(c->rbuf, c->rbuf + off, c->rlen);
    }
    return parsed;
}

static void cli_roundtrip(struct test_cli *c) {
    uint32_t cb = c->next_id++;
    struct msg_buf m = {.n = 0};
    mb_u32(&m, cb);
    cli_send(c, 1, 0, &m, -1); /* wl_display.sync */
    uint64_t deadline = clip_now_ms() + 3000ULL;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == cb && c->evs[i].op == 0) return;
        }
        assert(clip_now_ms() < deadline);
        cli_pump(c, 50);
    }
}

static void cli_bind(struct test_cli *c, uint32_t name, const char *iface, uint32_t ver, uint32_t nid) {
    struct msg_buf m = {.n = 0};
    mb_u32(&m, name); mb_str(&m, iface); mb_u32(&m, ver); mb_u32(&m, nid);
    cli_send(c, c->reg_id, 0, &m, -1);
}

static const char *ev_str(const struct wire_ev *ev) {
    struct rd r = { ev->payload, 0, ev->plen, 1 };
    const char *s = rd_str(&r);
    return r.ok ? s : "";
}

static uint32_t ev_u32(const struct wire_ev *ev, size_t byte_off) {
    uint32_t v = 0;
    if (byte_off + 4 <= ev->plen) memcpy(&v, ev->payload + byte_off, 4);
    return v;
}

static void cli_setup_window(struct test_cli *c, const char *sock_path) {
    cli_connect(c, sock_path);
    c->reg_id = c->next_id++;
    struct msg_buf m = {.n = 0};
    mb_u32(&m, c->reg_id);
    cli_send(c, 1, 1, &m, -1); /* get_registry */
    cli_roundtrip(c);

    c->comp_id = c->next_id++;
    c->xdg_id  = c->next_id++;
    c->seat_id = c->next_id++;
    c->ddm_id  = c->next_id++;
    c->ddev_id = c->next_id++;
    c->pmgr_id = c->next_id++;
    c->pdev_id = c->next_id++;

    cli_bind(c, G_COMPOSITOR, "wl_compositor", 4, c->comp_id);
    cli_bind(c, G_XDG_BASE,   "xdg_wm_base", 3, c->xdg_id);
    cli_bind(c, G_SEAT,       "wl_seat", 5, c->seat_id);
    cli_bind(c, G_DATA_MGR,   "wl_data_device_manager", 3, c->ddm_id);
    cli_bind(c, G_PRIM_SEL,   "zwp_primary_selection_device_manager_v1", 1, c->pmgr_id);

    m.n = 0; mb_u32(&m, c->ddev_id); mb_u32(&m, c->seat_id);
    cli_send(c, c->ddm_id, 1, &m, -1); /* get_data_device */
    m.n = 0; mb_u32(&m, c->pdev_id); mb_u32(&m, c->seat_id);
    cli_send(c, c->pmgr_id, 1, &m, -1); /* get_device */

    uint32_t surf = c->next_id++, xsurf = c->next_id++, tl = c->next_id++;
    m.n = 0; mb_u32(&m, surf); cli_send(c, c->comp_id, 0, &m, -1);
    m.n = 0; mb_u32(&m, xsurf); mb_u32(&m, surf); cli_send(c, c->xdg_id, 2, &m, -1);
    m.n = 0; mb_u32(&m, tl); cli_send(c, xsurf, 1, &m, -1);

    pthread_mutex_lock(&g_cb_mtx);
    int idx = g_nopen_wids;
    pthread_mutex_unlock(&g_cb_mtx);

    cli_send(c, surf, 6, NULL, -1); /* commit */
    cli_roundtrip(c);

    c->win_id = wait_open_wid(idx, 3000);
    CHECK(c->win_id > 0);
}

static void switch_focus(int *cur_wid, int next_wid) {
    if (*cur_wid > 0 && *cur_wid != next_wid) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, *cur_wid, JNI_FALSE);
    }
    if (next_wid > 0) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, next_wid, JNI_TRUE);
    }
    *cur_wid = next_wid;
}

static uint32_t cli_wait_ev_u32(struct test_cli *c, uint32_t dev_id, uint16_t op,
                                char out_mimes[MAX_CLIP_MIMES][MAX_MIME_LEN], int *out_nmimes) {
    uint64_t deadline = clip_now_ms() + 3000ULL;
    int idx = -1;
    uint32_t offer_id = 0;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == dev_id && c->evs[i].op == op) {
                idx = i;
                offer_id = ev_u32(&c->evs[i], 0);
                break;
            }
        }
        if (idx >= 0) break;
        assert(clip_now_ms() < deadline);
        cli_pump(c, 50);
    }
    int nm = 0;
    if (offer_id != 0 && out_mimes) {
        for (int i = 0; i < idx; i++) {
            if (c->evs[i].obj == offer_id && c->evs[i].op == 0 && nm < MAX_CLIP_MIMES) {
                snprintf(out_mimes[nm++], MAX_MIME_LEN, "%s", ev_str(&c->evs[i]));
            }
        }
    }
    if (out_nmimes) *out_nmimes = nm;
    return offer_id;
}

static int cli_wait_send(struct test_cli *c, uint32_t src_id, uint16_t send_op, char out_mime[MAX_MIME_LEN]) {
    uint64_t deadline = clip_now_ms() + 3000ULL;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == src_id && c->evs[i].op == send_op) {
                if (out_mime) snprintf(out_mime, MAX_MIME_LEN, "%s", ev_str(&c->evs[i]));
                int fd = c->evs[i].fd;
                c->evs[i].fd = -1;
                return fd;
            }
        }
        assert(clip_now_ms() < deadline);
        cli_pump(c, 50);
    }
}

static int cli_wait_op(struct test_cli *c, uint32_t obj_id, uint16_t op) {
    uint64_t deadline = clip_now_ms() + 3000ULL;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == obj_id && c->evs[i].op == op) return 1;
        }
        if (clip_now_ms() >= deadline) return 0;
        cli_pump(c, 50);
    }
}

static size_t read_all_str(int fd, char *buf, size_t cap) {
    size_t len = 0;
    while (len + 1 < cap) {
        ssize_t n = read(fd, buf + len, cap - 1 - len);
        if (n > 0) { len += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    buf[len] = '\0';
    return len;
}

/* ============================================================================
 * Direct-dispatch unit tests (Box64 gating, FD leak audit, v1/focus guards)
 * ============================================================================ */

static void test_box64_and_registry(void) {
    wl_test_reset_server_state();
    g_allow_data_control = 0;

    /* Normal client sees zwp_primary_selection_device_manager_v1 (v1) even with data_control off */
    int peer0 = -1;
    int c0 = wl_test_setup_client(0, &peer0);
    wl_test_clear_evs();
    wl_test_dispatch_u32_1(c0, 1, 1, 2); /* get_registry(2) */
    wl_test_drain_client_out(c0, peer0);
    int saw_prim = 0, saw_ext_dc = 0, saw_wlr_dc = 0;
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 2 && g_wl_evs[i].op == 0) {
            struct rd r = { g_wl_evs[i].raw, 0, g_wl_evs[i].plen, 1 };
            uint32_t gid = rd_u32(&r);
            const char *iface = rd_str(&r);
            uint32_t ver = rd_u32(&r);
            if (gid == G_PRIM_SEL && strcmp(iface, "zwp_primary_selection_device_manager_v1") == 0 && ver == 1) saw_prim = 1;
            if (gid == G_DATA_CTRL) saw_ext_dc = 1;
            if (gid == G_WLR_DATA_CTRL) saw_wlr_dc = 1;
        }
    }
    CHECK(saw_prim == 1 && saw_ext_dc == 0 && saw_wlr_dc == 0);
    wl_test_teardown_client(c0, peer0);

    /* Box64 client: primary selection & data_control hidden even when data_control is enabled */
    g_allow_data_control = 1;
    int peer1 = -1;
    int c1 = wl_test_setup_client(1, &peer1);
    g_clients[c1].is_box64 = 1;
    wl_test_clear_evs();
    wl_test_dispatch_u32_1(c1, 1, 1, 2); /* get_registry(2) */
    wl_test_drain_client_out(c1, peer1);
    saw_prim = saw_ext_dc = saw_wlr_dc = 0;
    int saw_data_mgr = 0;
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 2 && g_wl_evs[i].op == 0) {
            uint32_t gid = g_wl_evs[i].args[0];
            if (gid == G_DATA_MGR) saw_data_mgr = 1;
            if (gid == G_PRIM_SEL) saw_prim = 1;
            if (gid == G_DATA_CTRL) saw_ext_dc = 1;
            if (gid == G_WLR_DATA_CTRL) saw_wlr_dc = 1;
        }
    }
    CHECK(saw_data_mgr == 1 && saw_prim == 0 && saw_ext_dc == 0 && saw_wlr_dc == 0);

    /* Force-binding G_PRIM_SEL from a Box64 client triggers wl_display.error and marks dead */
    wl_test_clear_evs();
    wl_test_dispatch_bind(c1, 2, G_PRIM_SEL, "zwp_primary_selection_device_manager_v1", 1, 10);
    wl_test_drain_client_out(c1, peer1);
    CHECK(wl_test_find_ev(1, 0, 0) >= 0); /* wl_display.error */
    CHECK(g_clients[c1].dead == 1);
    CHECK(obj_get(&g_clients[c1], 10) == NULL);

    wl_test_teardown_client(c1, peer1);
    g_allow_data_control = 0;
    wl_test_reset_server_state();
}

static void assert_fd_closed(int fd) {
    errno = 0;
    CHECK(fcntl(fd, F_GETFD) == -1 && errno == EBADF);
}

static void test_receive_fd_leaks_and_guards(void) {
    wl_test_reset_server_state();
    int fds_start = count_open_fds();

    int peerA = -1, peerB = -1, peerDC = -1;
    int cA = wl_test_setup_client(0, &peerA);
    int cB = wl_test_setup_client(1, &peerB);
    int cDC = wl_test_setup_client(2, &peerDC);

    /* Bind registries, seats, managers, devices */
    g_allow_data_control = 1;
    for (int i = 0; i < 3; i++) {
        wl_test_dispatch_u32_1(i, 1, 1, 2); /* get_registry(2) */
        wl_test_dispatch_bind(i, 2, G_SEAT, "wl_seat", 5, 3);
        wl_test_dispatch_bind(i, 2, G_PRIM_SEL, "zwp_primary_selection_device_manager_v1", 1, 4);
        wl_test_dispatch_u32_2(i, 4, 1, 5, 3); /* get_device(5, seat=3) */
    }
    /* Also bind wl_data_device_manager on cA for type-mismatch check */
    wl_test_dispatch_bind(cA, 2, G_DATA_MGR, "wl_data_device_manager", 3, 6);
    wl_test_dispatch_u32_1(cA, 6, 0, 7); /* create_data_source(7) */

    /* Bind ext_data_control (v1), zwlr_data_control (v2), AND zwlr_data_control (v1) on cDC */
    wl_test_dispatch_bind(cDC, 2, G_DATA_CTRL, "ext_data_control_manager_v1", 1, 20);
    wl_test_dispatch_u32_2(cDC, 20, 1, 21, 3); /* ext_dc_dev = 21 */
    wl_test_dispatch_bind(cDC, 2, G_WLR_DATA_CTRL, "zwlr_data_control_manager_v1", 1, 22);
    wl_test_dispatch_u32_2(cDC, 22, 1, 23, 3); /* wlr_dc_dev v1 = 23 */

    wl_test_drain_client_out(cA, peerA);
    wl_test_drain_client_out(cB, peerB);
    wl_test_drain_client_out(cDC, peerDC);
    wl_test_clear_evs();

    /* Unfocused cA calling set_selection(src) must cancel src and leave g_prim_sel untouched */
    wl_test_dispatch_u32_1(cA, 4, 0, 10); /* create_source(10) */
    {
        struct msg_buf m = {.n = 0}; mb_str(&m, "text/plain");
        wl_test_dispatch(cA, 10, 0, &m); /* offer */
    }
    wl_test_dispatch_u32_2(cA, 5, 0, 10, 1); /* set_selection(10, serial=1) while unfocused */
    wl_test_drain_client_out(cA, peerA);
    CHECK(wl_test_find_ev(10, 1, 0) >= 0); /* cancelled */
    CHECK(g_prim_sel.kind == 0);

    /* Focus cA and try mismatched wl_data_source(7) on zwp_primary_selection_device -> ignored */
    g_clients[cA].focused_kb_surf = 100;
    wl_test_dispatch_u32_2(cA, 5, 0, 7, 2);
    CHECK(g_prim_sel.kind == 0);

    /* zwlr_data_control v1 calling op=2 (set_primary_selection) cancels source and leaves g_prim_sel empty */
    wl_test_clear_evs();
    wl_test_dispatch_u32_1(cDC, 22, 0, 24); /* create_data_source(24) on wlr v1 */
    wl_test_dispatch_u32_1(cDC, 23, 2, 24); /* op 2 on v1 */
    wl_test_drain_client_out(cDC, peerDC);
    CHECK(wl_test_find_ev(24, 1, 0) >= 0); /* cancelled */
    CHECK(g_prim_sel.kind == 0);

    /* Now cA sets valid primary selection while focused -> cDC ext_dc (21) gets primary_selection, wlr v1 (23) does NOT */
    wl_test_clear_evs();
    wl_test_dispatch_u32_1(cA, 4, 0, 11); /* create_source(11) */
    {
        struct msg_buf m = {.n = 0}; mb_str(&m, "text/plain;charset=utf-8");
        wl_test_dispatch(cA, 11, 0, &m);
    }
    wl_test_dispatch_u32_2(cA, 5, 0, 11, 3); /* set_selection(11, 3) */
    wl_test_drain_client_out(cDC, peerDC);
    int dc_ev = wl_test_find_ev(21, 3, 0); /* ext_dc primary_selection */
    CHECK(dc_ev >= 0);
    uint32_t dc_offer = g_wl_evs[dc_ev].args[0];
    CHECK(dc_offer >= WL_SERVER_ID_START);
    CHECK(wl_test_find_ev(23, 3, 0) < 0); /* zwlr v1 MUST NOT receive primary_selection (op 3) */

    /* Deliver primary offer to cB by focusing cB */
    wl_test_clear_evs();
    g_clients[cB].focused_kb_surf = 200;
    pthread_mutex_lock(&g_lock);
    send_prim_selection_to_client(&g_clients[cB], 0);
    pthread_mutex_unlock(&g_lock);
    wl_test_drain_client_out(cB, peerB);
    int b_ev = wl_test_find_ev(5, 1, 0); /* zwp_primary_selection_device.selection */
    CHECK(b_ev >= 0);
    uint32_t b_offer = g_wl_evs[b_ev].args[0];
    CHECK(b_offer >= WL_SERVER_ID_START);

    int fds_before_errors = count_open_fds();
    struct msg_buf rm = {.n = 0};
    mb_str(&rm, "text/plain;charset=utf-8");

    /* (f1) Malformed/truncated payload with attached fd on valid OBJ_PRIM_OFFER */
    {
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        struct msg_buf bad = {.n = 0};
        mb_u32(&bad, 999); /* declared string length exceeds payload */
        wl_test_dispatch_fd(cB, b_offer, 0, &bad, p[1]);
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
    }

    /* (f2) Empty MIME string ("") with attached fd on valid OBJ_PRIM_OFFER */
    {
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        struct msg_buf empty = {.n = 0};
        mb_str(&empty, "");
        wl_test_dispatch_fd(cB, b_offer, 0, &empty, p[1]);
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
    }

    /* (f3) OBJ_DC_PRIM_OFFER receive when g_allow_data_control == 0 */
    {
        g_allow_data_control = 0;
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cDC, dc_offer, 0, &rm, p[1]);
        assert_fd_closed(p[1]);
        CHECK(g_clients[cDC].in_nfds == 0);
        close(p[0]);
        g_allow_data_control = 1;
    }

    /* (f4) receive (op == 0) on a dead source client (sc->dead = 1) */
    {
        g_clients[cA].dead = 1;
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cB, b_offer, 0, &rm, p[1]);
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
        g_clients[cA].dead = 0;
    }

    /* (f5) receive (op == 0) on a stale-generation offer (after selection cleared) */
    {
        wl_test_dispatch_u32_2(cA, 5, 0, 0, 4); /* set_selection(NULL) */
        CHECK(g_prim_sel.kind == 0);
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cB, b_offer, 0, &rm, p[1]);
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
    }

    /* (f6) Destroy OBJ_PRIM_OFFER (op == 1) and OBJ_DC_PRIM_OFFER (op == 1), then send receive (op == 0)
     *      on the now-destroyed (!so) server IDs AND on an unallocated server ID */
    wl_test_clear_evs();
    wl_test_dispatch(cB, b_offer, 1, NULL); /* destroy offer (no delete_id!) */
    wl_test_drain_client_out(cB, peerB);
    CHECK(wl_test_find_ev(1, 1, 0) < 0); /* server-allocated offer MUST NOT emit delete_id */
    wl_test_dispatch(cDC, dc_offer, 1, NULL);

    {
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cB, b_offer, 0, &rm, p[1]); /* !so, op == 0 */
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
    }
    {
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cDC, dc_offer, 0, &rm, p[1]); /* !so, op == 0 */
        assert_fd_closed(p[1]);
        CHECK(g_clients[cDC].in_nfds == 0);
        close(p[0]);
    }
    {
        int p[2]; assert(pipe2(p, O_CLOEXEC) == 0);
        wl_test_dispatch_fd(cB, WL_SERVER_ID_START + 99, 0, &rm, p[1]); /* unknown srv_obj, op == 0 */
        assert_fd_closed(p[1]);
        CHECK(g_clients[cB].in_nfds == 0);
        close(p[0]);
    }

    /* Zero FD leaks across all error/stale/destroyed receive paths */
    CHECK(count_open_fds() == fds_before_errors);

    /* Destroy client objects (manager/device/source) emit delete_id */
    wl_test_clear_evs();
    wl_test_dispatch(cA, 11, 1, NULL); /* source.destroy */
    wl_test_dispatch(cA, 5, 1, NULL);  /* device.destroy */
    wl_test_dispatch(cA, 4, 2, NULL);  /* manager.destroy */
    wl_test_drain_client_out(cA, peerA);
    CHECK(wl_test_count_ev(1, 1) == 3);

    wl_test_teardown_client(cA, peerA);
    wl_test_teardown_client(cB, peerB);
    wl_test_teardown_client(cDC, peerDC);
    g_allow_data_control = 0;
    wl_test_reset_server_state();
    CHECK(count_open_fds() == fds_start);
}

/* ============================================================================
 * Real UNIX-socket E2E tests (isolation, cross-client, data-control, disconnect)
 * ============================================================================ */

static void test_e2e_primary_selection(void) {
    int fds_base = count_open_fds();

    char tmp_root[] = "/tmp/oronix-prim-test-XXXXXX";
    assert(mkdtemp(tmp_root) != NULL);
    char sock_path[256];
    snprintf(sock_path, sizeof(sock_path), "%s/wl.sock", tmp_root);

    g_nopen_wids = 0;
    g_clip_cb_count = 0;

    struct mock_obj j_sock = make_static_str(sock_path);
    CHECK(Java_today_honkai_oronix_WaylandServer_nativeStart(
        &g_mock_env, (jclass)1, (jstring)&j_sock, 1920, 1080, 240, 150, 120, 60000, NULL) == JNI_TRUE);

    struct test_cli cA, cB, cDC;
    int cur_focus = 0;
    cli_setup_window(&cA, sock_path);
    cli_setup_window(&cB, sock_path);

    /* Focus cA */
    switch_focus(&cur_focus, cA.win_id);
    cli_roundtrip(&cA);
    cli_roundtrip(&cB);

    /* (b) Pre-populate Android host clipboard (g_sel) and verify primary selection never touches it or CB_CLIP_* */
    const char *host_clip = "android-clipboard-untouched";
    struct mock_obj j_clip = make_static_bytes(host_clip, strlen(host_clip));
    Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(&g_mock_env, (jclass)1, (jbyteArray)&j_clip);
    cli_roundtrip(&cA);
    uint32_t saved_sel_gen = g_sel.gen;
    CHECK(g_sel.kind == 2 && saved_sel_gen != 0);
    CHECK(g_host_clip_len == strlen(host_clip));

    cli_clear_evs(&cA);
    cli_clear_evs(&cB);

    /* (c) Client A sets primary selection while focused */
    uint32_t srcA = cA.next_id++;
    struct msg_buf m = {.n = 0};
    mb_u32(&m, srcA);
    cli_send(&cA, cA.pmgr_id, 0, &m, -1); /* create_source */
    m.n = 0; mb_str(&m, "text/plain;charset=utf-8"); cli_send(&cA, srcA, 0, &m, -1);
    m.n = 0; mb_str(&m, "UTF8_STRING"); cli_send(&cA, srcA, 0, &m, -1);
    m.n = 0; mb_u32(&m, srcA); mb_u32(&m, 10); cli_send(&cA, cA.pdev_id, 0, &m, -1); /* set_selection */
    cli_roundtrip(&cA);
    cli_roundtrip(&cB);

    /* Verify strict isolation: g_sel unchanged, no clip read, zero CB_CLIP_*, cA wl_data_device untouched */
    CHECK(g_sel.kind == 2 && g_sel.gen == saved_sel_gen);
    CHECK(g_host_clip_len == strlen(host_clip) && memcmp(g_host_clip, host_clip, g_host_clip_len) == 0);
    CHECK(g_clip_read.fd == -1);
    CHECK(get_clip_cb_count() == 0);
    for (int i = 0; i < cA.nevs; i++) {
        CHECK(!(cA.evs[i].obj == cA.ddev_id && cA.evs[i].op == 5)); /* no wl_data_device.selection */
    }
    /* Unfocused cB must NOT have received primary selection yet */
    for (int i = 0; i < cB.nevs; i++) {
        CHECK(!(cB.evs[i].obj == cB.pdev_id && cB.evs[i].op == 1));
    }

    /* Switch keyboard focus to cB -> cB receives primary selection offer */
    cli_clear_evs(&cA);
    cli_clear_evs(&cB);
    switch_focus(&cur_focus, cB.win_id);
    char mimes[MAX_CLIP_MIMES][MAX_MIME_LEN];
    int nmimes = 0;
    uint32_t offerB = cli_wait_ev_u32(&cB, cB.pdev_id, 1, mimes, &nmimes);
    CHECK(offerB >= WL_SERVER_ID_START);
    CHECK(nmimes == 2);
    CHECK(strcmp(mimes[0], "text/plain;charset=utf-8") == 0);
    CHECK(strcmp(mimes[1], "UTF8_STRING") == 0);

    /* cB calls zwp_primary_selection_offer_v1.receive (op 0) -> cA sends bytes over pipe */
    int pfd[2];
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "text/plain;charset=utf-8");
    cli_send(&cB, offerB, 0, &m, pfd[1]);
    close(pfd[1]);

    char send_mime[MAX_MIME_LEN];
    int sfd = cli_wait_send(&cA, srcA, 0, send_mime);
    CHECK(sfd >= 0 && strcmp(send_mime, "text/plain;charset=utf-8") == 0);
    const char *prim_payload_a = "highlighted text from client A";
    CHECK(write(sfd, prim_payload_a, strlen(prim_payload_a)) == (ssize_t)strlen(prim_payload_a));
    close(sfd);

    char rx[256];
    size_t rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == strlen(prim_payload_a) && strcmp(rx, prim_payload_a) == 0);
    CHECK(get_clip_cb_count() == 0);
    CHECK(g_sel.kind == 2 && g_sel.gen == saved_sel_gen);

    /* Verify cB's regular wl_data_device still receives untouched Android host clipboard */
    uint32_t clip_offer_b = cli_wait_ev_u32(&cB, cB.ddev_id, 5, mimes, &nmimes);
    CHECK(clip_offer_b >= WL_SERVER_ID_START && nmimes == 4);
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "text/plain;charset=utf-8");
    cli_send(&cB, clip_offer_b, 1, &m, pfd[1]); /* wl_data_offer.receive */
    close(pfd[1]);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == strlen(host_clip) && strcmp(rx, host_clip) == 0);

    /* (d) Enable data_control -> ext_data_control_v1 & zwlr_data_control_v1 (v2) primary interop */
    Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(&g_mock_env, (jclass)1, JNI_TRUE);
    cli_connect(&cDC, sock_path);
    cDC.reg_id = cDC.next_id++;
    m.n = 0; mb_u32(&m, cDC.reg_id); cli_send(&cDC, 1, 1, &m, -1);
    cli_roundtrip(&cDC);

    cDC.seat_id = cDC.next_id++;
    cDC.ext_dc_mgr_id = cDC.next_id++;
    cDC.ext_dc_dev_id = cDC.next_id++;
    cDC.wlr_dc_mgr_id = cDC.next_id++;
    cDC.wlr_dc_dev_id = cDC.next_id++;
    cli_bind(&cDC, G_SEAT, "wl_seat", 5, cDC.seat_id);
    cli_bind(&cDC, G_DATA_CTRL, "ext_data_control_manager_v1", 1, cDC.ext_dc_mgr_id);
    cli_bind(&cDC, G_WLR_DATA_CTRL, "zwlr_data_control_manager_v1", 2, cDC.wlr_dc_mgr_id);

    cli_clear_evs(&cDC);
    cli_clear_evs(&cA);
    m.n = 0; mb_u32(&m, cDC.ext_dc_dev_id); mb_u32(&m, cDC.seat_id);
    cli_send(&cDC, cDC.ext_dc_mgr_id, 1, &m, -1);
    m.n = 0; mb_u32(&m, cDC.wlr_dc_dev_id); mb_u32(&m, cDC.seat_id);
    cli_send(&cDC, cDC.wlr_dc_mgr_id, 1, &m, -1);

    /* Both data-control devices immediately receive cA's primary_selection (op 3) without focus */
    uint32_t ext_poff = cli_wait_ev_u32(&cDC, cDC.ext_dc_dev_id, 3, mimes, &nmimes);
    CHECK(ext_poff >= WL_SERVER_ID_START && nmimes == 2 && strcmp(mimes[0], "text/plain;charset=utf-8") == 0);
    uint32_t wlr_poff = cli_wait_ev_u32(&cDC, cDC.wlr_dc_dev_id, 3, mimes, &nmimes);
    CHECK(wlr_poff >= WL_SERVER_ID_START && nmimes == 2 && strcmp(mimes[1], "UTF8_STRING") == 0);

    /* Receive Wayland primary selection via ext_data_control_offer_v1.receive (op 0) */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "UTF8_STRING");
    cli_send(&cDC, ext_poff, 0, &m, pfd[1]);
    close(pfd[1]);
    sfd = cli_wait_send(&cA, srcA, 0, send_mime);
    CHECK(sfd >= 0 && strcmp(send_mime, "UTF8_STRING") == 0);
    const char *wl_to_dc = "wayland->xwayland-satellite primary";
    CHECK(write(sfd, wl_to_dc, strlen(wl_to_dc)) == (ssize_t)strlen(wl_to_dc));
    close(sfd);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == strlen(wl_to_dc) && strcmp(rx, wl_to_dc) == 0);

    /* Set primary selection from ext_data_control_device_v1.set_primary_selection (op 2) -> Wayland cB receives */
    cli_clear_evs(&cA);
    cli_clear_evs(&cB);
    cli_clear_evs(&cDC);
    uint32_t ext_psrc = cDC.next_id++;
    m.n = 0; mb_u32(&m, ext_psrc); cli_send(&cDC, cDC.ext_dc_mgr_id, 0, &m, -1);
    m.n = 0; mb_str(&m, "UTF8_STRING"); cli_send(&cDC, ext_psrc, 0, &m, -1);
    m.n = 0; mb_u32(&m, ext_psrc); cli_send(&cDC, cDC.ext_dc_dev_id, 2, &m, -1); /* set_primary_selection */

    /* Old Wayland source srcA gets cancelled (op 1) */
    CHECK(cli_wait_op(&cA, srcA, 1) == 1);
    /* Focused Wayland cB gets new primary selection offer */
    uint32_t offerB_from_ext = cli_wait_ev_u32(&cB, cB.pdev_id, 1, mimes, &nmimes);
    CHECK(offerB_from_ext >= WL_SERVER_ID_START && nmimes == 1 && strcmp(mimes[0], "UTF8_STRING") == 0);
    /* wlr_dc_dev also sees updated primary_selection (op 3) */
    uint32_t wlr_poff2 = cli_wait_ev_u32(&cDC, cDC.wlr_dc_dev_id, 3, mimes, &nmimes);
    CHECK(wlr_poff2 >= WL_SERVER_ID_START && nmimes == 1);

    /* cB receives pipe data from cDC's ext_data_control_source_v1 */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "UTF8_STRING");
    cli_send(&cB, offerB_from_ext, 0, &m, pfd[1]);
    close(pfd[1]);
    sfd = cli_wait_send(&cDC, ext_psrc, 0, send_mime);
    CHECK(sfd >= 0 && strcmp(send_mime, "UTF8_STRING") == 0);
    const char *dc_to_wl = "xwayland-satellite->wayland primary";
    CHECK(write(sfd, dc_to_wl, strlen(dc_to_wl)) == (ssize_t)strlen(dc_to_wl));
    close(sfd);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == strlen(dc_to_wl) && strcmp(rx, dc_to_wl) == 0);

    /* Set primary selection from zwlr_data_control_device_v1.set_primary_selection (op 2) -> cancels ext_psrc */
    cli_clear_evs(&cB);
    cli_clear_evs(&cDC);
    uint32_t wlr_psrc = cDC.next_id++;
    m.n = 0; mb_u32(&m, wlr_psrc); cli_send(&cDC, cDC.wlr_dc_mgr_id, 0, &m, -1);
    m.n = 0; mb_str(&m, "text/plain"); cli_send(&cDC, wlr_psrc, 0, &m, -1);
    m.n = 0; mb_u32(&m, wlr_psrc); cli_send(&cDC, cDC.wlr_dc_dev_id, 2, &m, -1);

    CHECK(cli_wait_op(&cDC, ext_psrc, 1) == 1); /* ext_psrc cancelled */
    uint32_t offerB_from_wlr = cli_wait_ev_u32(&cB, cB.pdev_id, 1, mimes, &nmimes);
    CHECK(offerB_from_wlr >= WL_SERVER_ID_START && nmimes == 1 && strcmp(mimes[0], "text/plain") == 0);

    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "text/plain");
    cli_send(&cB, offerB_from_wlr, 0, &m, pfd[1]);
    close(pfd[1]);
    sfd = cli_wait_send(&cDC, wlr_psrc, 0, send_mime);
    CHECK(sfd >= 0 && strcmp(send_mime, "text/plain") == 0);
    const char *wlr_to_wl = "zwlr->wayland primary";
    CHECK(write(sfd, wlr_to_wl, strlen(wlr_to_wl)) == (ssize_t)strlen(wlr_to_wl));
    close(sfd);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == strlen(wlr_to_wl) && strcmp(rx, wlr_to_wl) == 0);

    /* Still ZERO CB_CLIP_* callbacks and g_sel completely untouched */
    CHECK(get_clip_cb_count() == 0);
    CHECK(g_sel.kind == 2 && g_sel.gen == saved_sel_gen);

    /* (e1) Data-control source client abrupt disconnect clears g_prim_sel & sends NULL to focused cB */
    cli_clear_evs(&cB);
    cli_disconnect(&cDC);
    uint32_t null_after_dc = cli_wait_ev_u32(&cB, cB.pdev_id, 1, NULL, NULL);
    CHECK(null_after_dc == 0);
    pthread_mutex_lock(&g_lock);
    CHECK(g_prim_sel.kind == 0 && g_prim_sel.src_id == 0 && g_prim_sel.nmimes == 0);
    pthread_mutex_unlock(&g_lock);

    /* Stale offerB_from_wlr receive after cDC disconnect gets immediate EOF, no crash or hang */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "text/plain");
    cli_send(&cB, offerB_from_wlr, 0, &m, pfd[1]);
    close(pfd[1]);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == 0);

    /* (e2) Wayland source client abrupt disconnect clears g_prim_sel & sends NULL to focused cB + data-control */
    switch_focus(&cur_focus, cA.win_id);
    cli_roundtrip(&cA);
    uint32_t srcA2 = cA.next_id++;
    m.n = 0; mb_u32(&m, srcA2); cli_send(&cA, cA.pmgr_id, 0, &m, -1);
    m.n = 0; mb_str(&m, "text/plain;charset=utf-8"); cli_send(&cA, srcA2, 0, &m, -1);
    m.n = 0; mb_u32(&m, srcA2); mb_u32(&m, 20); cli_send(&cA, cA.pdev_id, 0, &m, -1);
    cli_roundtrip(&cA);

    cli_clear_evs(&cB);
    switch_focus(&cur_focus, cB.win_id);
    uint32_t offerB2 = cli_wait_ev_u32(&cB, cB.pdev_id, 1, mimes, &nmimes);
    CHECK(offerB2 >= WL_SERVER_ID_START && nmimes == 1);

    /* Abruptly disconnect cA while cB holds offerB2 */
    cli_clear_evs(&cB);
    cli_disconnect(&cA);
    uint32_t null_after_a = cli_wait_ev_u32(&cB, cB.pdev_id, 1, NULL, NULL);
    CHECK(null_after_a == 0);
    pthread_mutex_lock(&g_lock);
    CHECK(g_prim_sel.kind == 0 && g_prim_sel.src_id == 0 && g_prim_sel.nmimes == 0);
    pthread_mutex_unlock(&g_lock);

    /* Calling receive on stale offerB2 after cA disconnected gets immediate EOF */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    m.n = 0; mb_str(&m, "text/plain;charset=utf-8");
    cli_send(&cB, offerB2, 0, &m, pfd[1]);
    close(pfd[1]);
    rxn = read_all_str(pfd[0], rx, sizeof(rx));
    close(pfd[0]);
    CHECK(rxn == 0);

    /* Set primary selection on cB and verify nativeStop() resets g_prim_sel cleanly */
    uint32_t srcB = cB.next_id++;
    m.n = 0; mb_u32(&m, srcB); cli_send(&cB, cB.pmgr_id, 0, &m, -1);
    m.n = 0; mb_str(&m, "text/plain"); cli_send(&cB, srcB, 0, &m, -1);
    m.n = 0; mb_u32(&m, srcB); mb_u32(&m, 30); cli_send(&cB, cB.pdev_id, 0, &m, -1);
    cli_roundtrip(&cB);
    CHECK(g_prim_sel.kind == 1);
    CHECK(get_clip_cb_count() == 0);

    Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, (jclass)1);
    cli_disconnect(&cB);

    CHECK(g_prim_sel.kind == 0 && g_prim_sel.nmimes == 0 && g_prim_sel.src_id == 0);
    CHECK(g_sel.kind == 0 && g_sel.nmimes == 0);
    CHECK(get_clip_cb_count() == 0);
    rmdir(tmp_root);

    /* Exclude memfd g_keymap_fd created once in nativeStart if it wasn't open yet */
    int allowed_delta = (g_keymap_fd >= 0) ? 1 : 0;
    CHECK(count_open_fds() <= fds_base + allowed_delta);
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    test_box64_and_registry();
    test_receive_fd_leaks_and_guards();
    test_e2e_primary_selection();
    printf("ALL wl_primary_selection tests passed! (%d checks)\n", g_checks);
    return 0;
}
