/*
 * Host integration test for Wave 1-1 Bidirectional Image Clipboard:
 * - Registry advertisement & binding of ext_data_control_manager_v1 (v1) and
 *   zwlr_data_control_manager_v1 (v2)
 * - 25-MIME offer (exceeding old MAX_MIMES=16, exercising MAX_CLIP_MIMES=64)
 * - Priority selection: text > image, browser Copy Image (text/html + image/png),
 *   raw alias preservation (image/x-ms-bmp -> image/bmp / .bmp), SVG-only non-sync
 * - Host -> Guest: 2 MiB multi-tick file streaming, mid-transfer unlink persistence,
 *   mixed text + image offers, selectionGen CAS race
 * - Guest -> Host: 1.5 MiB multi-tick file streaming, >16 MiB abort + tmp unlink,
 *   idle timeout abort + tmp unlink, preemption by host/guest, on_data_source_gone
 *   persistence (both after EOF and disconnect-before-EOF)
 * - nativeStop() cleanup and lazy s_mid_clip_file reset across restart
 */
#include "wlbridge_priv.h"
#include <assert.h>
#include <dirent.h>

/* --- Minimal wlgpu stubs --- */
struct wlgpu_win { int refs; uint32_t detach_gen; };
int wlgpu_init(const char *p) { (void)p; return 0; }
void wlgpu_shutdown(void) {}
int wlgpu_available(void) { return 0; }
int wlgpu_has_ubwc(void) { return 0; }
int wlgpu_has_sc(void) { return 0; }
int wlgpu_has_sync_fd(void) { return 0; }
const char *wlgpu_last_error(void) { return ""; }
void wlgpu_set_wake_cb(void (*cb)(void)) { (void)cb; }
struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h, uint32_t o, uint32_t s, uint32_t f, uint64_t m) {
    (void)fd; (void)w; (void)h; (void)o; (void)s; (void)f; (void)m; return NULL;
}
void wlgpu_free_dmabuf(struct wlgpu_buf *b) { (void)b; }
struct wlgpu_win *wlgpu_win_ensure(struct wlgpu_win **winp) {
    if (!winp) return NULL;
    if (!*winp) {
        *winp = calloc(1, sizeof(**winp));
        if (*winp) (*winp)->refs = 1;
    }
    return *winp;
}
void wlgpu_win_ref(struct wlgpu_win *w) { if (w) w->refs++; }
void wlgpu_win_unref(struct wlgpu_win *w) { if (w && --w->refs == 0) free(w); }
uint32_t wlgpu_win_cancel_wait(struct wlgpu_win *w) { return w ? ++w->detach_gen : 0; }
uint32_t wlgpu_win_detach_gen(const struct wlgpu_win *w) { return w ? w->detach_gen : 0; }
void wlgpu_win_set_tx_wake(struct wlgpu_win *w, int e, int wk) { (void)w; (void)e; (void)wk; }
uint32_t wlgpu_win_tx_done_seq(const struct wlgpu_win *w, uint64_t *u) { (void)w; if (u) *u = 0; return 0; }
int wlgpu_win_lock_op(struct wlgpu_win *w, uint32_t g) { return w && w->detach_gen == g; }
void wlgpu_win_unlock_op(struct wlgpu_win *w) { (void)w; }
int wlgpu_present_rect(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                       int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *fd) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)fd; return 0;
}
int wlgpu_present_rect_try(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                           int32_t z, float hz, int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int mb, int *fd) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz;
    (void)sx; (void)sy; (void)sw; (void)sh; (void)b; (void)mb; (void)fd; return 0;
}
int wlgpu_present_shm(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                      int32_t z, float hz, int opq, const uint8_t *px, uint32_t st, uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)hz; (void)opq;
    (void)px; (void)st; (void)bw; (void)bh; (void)sx; (void)sy; (void)sw; (void)sh; return 0;
}
int wlgpu_present_rgba(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, const uint32_t *px, uint32_t wp, uint32_t hp) { (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)px; (void)wp; (void)hp; return 0; }
void wlgpu_cursor_move(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh, int32_t z, int v) { (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)v; }
void wlgpu_win_set_rect(struct wlgpu_win *w, uint32_t g, ANativeWindow *n, int32_t x, int32_t y, int32_t dw, int32_t dh,
                        int32_t z, int v) {
    (void)w; (void)g; (void)n; (void)x; (void)y; (void)dw; (void)dh; (void)z; (void)v;
}
void wlgpu_win_detach(struct wlgpu_win *w) { (void)w; }
void wlgpu_win_destroy(struct wlgpu_win **w) {
    if (w && *w) {
        struct wlgpu_win *gw = *w;
        *w = NULL;
        wlgpu_win_unref(gw);
    }
}
void wlgpu_wait_idle(void) {}

/* --- JNI exports under test --- */
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeStart(
    JNIEnv *, jclass, jstring, jint, jint, jint, jint, jint, jint, jstring);
extern void Java_today_honkai_oronix_WaylandServer_nativeStop(JNIEnv *, jclass);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetFocus(JNIEnv *, jclass, jint, jboolean);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboard(JNIEnv *, jclass, jbyteArray);
extern void Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(JNIEnv *, jclass, jstring);
extern jint Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(JNIEnv *, jclass);
extern jboolean Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
    JNIEnv *, jclass, jint, jbyteArray, jobjectArray, jobjectArray);

/* --- Mock JNI objects & thread-safe callback recorder --- */
enum mock_kind { MOCK_STR = 1, MOCK_BYTES = 2, MOCK_OBJARR = 3 };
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

static struct mock_obj make_static_arr(jobject *items, size_t n) {
    return (struct mock_obj){ .kind = MOCK_OBJARR, .owned = 0, .len = n, .data = items };
}

#define MID_OPEN      ((jmethodID)1)
#define MID_CLOSE     ((jmethodID)2)
#define MID_CLIP_SET  ((jmethodID)8)
#define MID_CLIP_FILE ((jmethodID)19)
#define MID_OTHER     ((jmethodID)99)

struct cb_event {
    enum cb_kind kind;
    int i0;
    char path[256];
    char mime[128];
    uint8_t *bytes;
    size_t blen;
};

static pthread_mutex_t g_cb_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cb_cv = PTHREAD_COND_INITIALIZER;
static struct cb_event g_cb_ev[128];
static int g_ncb_ev = 0;
static int g_clip_file_mid_lookups = 0;
static int g_checks = 0;

#define CHECK(cond) do { assert(cond); g_checks++; } while (0)

static void clear_cb_log(void) {
    pthread_mutex_lock(&g_cb_mtx);
    for (int i = 0; i < g_ncb_ev; i++) free(g_cb_ev[i].bytes);
    g_ncb_ev = 0;
    pthread_mutex_unlock(&g_cb_mtx);
}

static int wait_cb(enum cb_kind kind, int from_idx, int timeout_ms, struct cb_event *out) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeout_ms / 1000;
    ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }

    pthread_mutex_lock(&g_cb_mtx);
    for (;;) {
        for (int i = from_idx; i < g_ncb_ev; i++) {
            if (g_cb_ev[i].kind == kind) {
                if (out) {
                    *out = g_cb_ev[i];
                    if (g_cb_ev[i].bytes && g_cb_ev[i].blen > 0) {
                        out->bytes = malloc(g_cb_ev[i].blen);
                        assert(out->bytes != NULL);
                        memcpy(out->bytes, g_cb_ev[i].bytes, g_cb_ev[i].blen);
                    } else {
                        out->bytes = NULL;
                    }
                }
                pthread_mutex_unlock(&g_cb_mtx);
                return i;
            }
        }
        int rc = pthread_cond_timedwait(&g_cb_cv, &g_cb_mtx, &ts);
        if (rc == ETIMEDOUT) {
            pthread_mutex_unlock(&g_cb_mtx);
            return -1;
        }
    }
}

static const struct JNINativeInterface_ g_mock_jni_vtable;
static JNIEnv g_mock_env = &g_mock_jni_vtable;
static const struct JNIInvokeInterface_ g_mock_vm_vtable;
static JavaVM g_mock_vm = &g_mock_vm_vtable;

static jint mock_attach(JavaVM *vm, JNIEnv **penv, void *args) {
    (void)vm; (void)args; *penv = &g_mock_env; return JNI_OK;
}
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
    (void)e; (void)c;
    if (strcmp(name, "onWindowOpen") == 0) return MID_OPEN;
    if (strcmp(name, "onWindowClose") == 0) return MID_CLOSE;
    if (strcmp(name, "onGuestClipboard") == 0 && strcmp(sig, "([B)V") == 0) return MID_CLIP_SET;
    if (strcmp(name, "onGuestClipboardFile") == 0 &&
        strcmp(sig, "(ILjava/lang/String;Ljava/lang/String;)V") == 0) {
        pthread_mutex_lock(&g_cb_mtx);
        g_clip_file_mid_lookups++;
        pthread_mutex_unlock(&g_cb_mtx);
        return MID_CLIP_FILE;
    }
    return MID_OTHER;
}
static jstring mock_new_str(JNIEnv *e, const char *s) {
    (void)e;
    struct mock_obj *mo = calloc(1, sizeof(*mo));
    assert(mo != NULL);
    mo->kind = MOCK_STR;
    mo->owned = 1;
    mo->data = strdup(s ? s : "");
    assert(mo->data != NULL);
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
    mo->kind = MOCK_BYTES;
    mo->owned = 1;
    mo->len = (size_t)len;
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
static jobject mock_get_oae(JNIEnv *e, jobjectArray arr, jsize idx) {
    (void)e;
    struct mock_obj *mo = (struct mock_obj *)arr;
    assert(mo && mo->kind == MOCK_OBJARR && idx >= 0 && (size_t)idx < mo->len);
    return ((jobject *)mo->data)[idx];
}
static void mock_call_sv(JNIEnv *e, jclass c, jmethodID mid, ...) {
    (void)e; (void)c;
    va_list ap;
    va_start(ap, mid);
    if (mid == MID_OPEN) {
        int wid = va_arg(ap, int);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        pthread_mutex_lock(&g_cb_mtx);
        if (g_ncb_ev < 128) {
            struct cb_event *ev = &g_cb_ev[g_ncb_ev++];
            memset(ev, 0, sizeof(*ev));
            ev->kind = CB_OPEN;
            ev->i0 = wid;
        }
        pthread_cond_broadcast(&g_cb_cv);
        pthread_mutex_unlock(&g_cb_mtx);
    } else if (mid == MID_CLIP_SET) {
        jbyteArray jb = va_arg(ap, jbyteArray);
        struct mock_obj *mo = (struct mock_obj *)jb;
        pthread_mutex_lock(&g_cb_mtx);
        if (g_ncb_ev < 128) {
            struct cb_event *ev = &g_cb_ev[g_ncb_ev++];
            memset(ev, 0, sizeof(*ev));
            ev->kind = CB_CLIP_SET;
            if (mo && mo->len > 0 && mo->data) {
                ev->bytes = malloc(mo->len);
                assert(ev->bytes != NULL);
                memcpy(ev->bytes, mo->data, mo->len);
                ev->blen = mo->len;
            }
        }
        pthread_cond_broadcast(&g_cb_cv);
        pthread_mutex_unlock(&g_cb_mtx);
    } else if (mid == MID_CLIP_FILE) {
        int gen = va_arg(ap, int);
        jstring jp = va_arg(ap, jstring);
        jstring jm = va_arg(ap, jstring);
        const char *ps = jp ? (const char *)((struct mock_obj *)jp)->data : "";
        const char *ms = jm ? (const char *)((struct mock_obj *)jm)->data : "";
        pthread_mutex_lock(&g_cb_mtx);
        if (g_ncb_ev < 128) {
            struct cb_event *ev = &g_cb_ev[g_ncb_ev++];
            memset(ev, 0, sizeof(*ev));
            ev->kind = CB_CLIP_FILE;
            ev->i0 = gen;
            snprintf(ev->path, sizeof(ev->path), "%s", ps);
            snprintf(ev->mime, sizeof(ev->mime), "%s", ms);
        }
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
    .GetObjectArrayElement = mock_get_oae,
    .ExceptionCheck = mock_exc_chk,
    .ExceptionDescribe = mock_exc_desc,
    .ExceptionClear = mock_exc_clr,
};

/* --- Real UNIX-socket Wayland wire client helper --- */
struct wire_ev {
    uint32_t obj;
    uint16_t op;
    size_t plen;
    uint8_t payload[256];
    int fd; /* -1 if none */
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
    /* Bound IDs */
    uint32_t reg_id;
    uint32_t comp_id;
    uint32_t xdg_id;
    uint32_t seat_id;
    uint32_t ddm_id;
    uint32_t ddev_id;
    uint32_t ext_dc_mgr_id;
    uint32_t ext_dc_dev_id;
    uint32_t wlr_dc_mgr_id;
    uint32_t wlr_dc_dev_id;
    int win_id;
};

static void cli_close_ev_fds(struct test_cli *c) {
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
    cli_close_ev_fds(c);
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
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr <= 0) return 0;
    if (!(pfd.revents & POLLIN)) return 0;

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
        /* Attach incoming SCM_RIGHTS fd only to events that carry an fd:
         * wl_keyboard.keymap (ignored here), wl_data_source.send (op 1 on client obj),
         * data_control_source.send (op 0 on client obj). For test simplicity, attach fd
         * when payload looks like a send(string) event or wl_keyboard.keymap! */
        if (c->nrfds > 0 && ev->obj > 1 && ev->obj < WL_SERVER_ID_START &&
            ((ev->op == 0 && ev->plen >= 8) || (ev->op == 1 && ev->plen >= 4))) {
            /* Exclude wl_registry.global (has name+str+ver) and wl_seat.name (on seat_id) */
            if (ev->obj != c->reg_id && ev->obj != c->seat_id && ev->obj != c->ddev_id &&
                ev->obj != c->ext_dc_dev_id && ev->obj != c->wlr_dc_dev_id) {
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
    mb_u32(&m, name);
    mb_str(&m, iface);
    mb_u32(&m, ver);
    mb_u32(&m, nid);
    cli_send(c, c->reg_id, 0, &m, -1);
}

/* Sets up client with compositor, xdg_wm_base, seat, wl_data_device, and a focused toplevel window. */
static void cli_setup_focused_window(struct test_cli *c, const char *sock_path) {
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

    cli_bind(c, G_COMPOSITOR, "wl_compositor", 4, c->comp_id);
    cli_bind(c, G_XDG_BASE,   "xdg_wm_base", 3, c->xdg_id);
    cli_bind(c, G_SEAT,       "wl_seat", 5, c->seat_id);
    cli_bind(c, G_DATA_MGR,   "wl_data_device_manager", 3, c->ddm_id);

    /* wl_data_device_manager.get_data_device(ddev, seat) */
    m.n = 0; mb_u32(&m, c->ddev_id); mb_u32(&m, c->seat_id);
    cli_send(c, c->ddm_id, 1, &m, -1);

    /* Create mapped toplevel surface */
    uint32_t surf = c->next_id++;
    uint32_t xsurf = c->next_id++;
    uint32_t tl = c->next_id++;
    m.n = 0; mb_u32(&m, surf); cli_send(c, c->comp_id, 0, &m, -1);
    m.n = 0; mb_u32(&m, xsurf); mb_u32(&m, surf); cli_send(c, c->xdg_id, 2, &m, -1);
    m.n = 0; mb_u32(&m, tl); cli_send(c, xsurf, 1, &m, -1);

    int cb_before;
    pthread_mutex_lock(&g_cb_mtx);
    cb_before = g_ncb_ev;
    pthread_mutex_unlock(&g_cb_mtx);

    cli_send(c, surf, 6, NULL, -1); /* wl_surface.commit */
    cli_roundtrip(c);

    struct cb_event open_ev;
    int idx = wait_cb(CB_OPEN, cb_before, 3000, &open_ev);
    CHECK(idx >= 0);
    c->win_id = open_ev.i0;

    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, c->win_id, JNI_FALSE);
    Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, c->win_id, JNI_TRUE);
    cli_roundtrip(c);
}

static uint32_t cli_create_source_and_select(struct test_cli *c, uint32_t mgr_id, uint32_t dev_id,
                                             int is_dc, const char *const *mimes, int nmimes) {
    uint32_t src_id = c->next_id++;
    struct msg_buf m = {.n = 0};
    mb_u32(&m, src_id);
    cli_send(c, mgr_id, 0, &m, -1); /* create_data_source */

    for (int i = 0; i < nmimes; i++) {
        m.n = 0; mb_str(&m, mimes[i]);
        cli_send(c, src_id, 0, &m, -1); /* offer */
    }
    m.n = 0;
    mb_u32(&m, src_id);
    if (!is_dc) mb_u32(&m, 1); /* serial for wl_data_device.set_selection */
    cli_send(c, dev_id, is_dc ? 0 : 1, &m, -1); /* set_selection */
    return src_id;
}

static const char *ev_read_str(const struct wire_ev *ev) {
    struct rd r = { ev->payload, 0, ev->plen, 1 };
    const char *s = rd_str(&r);
    return r.ok ? s : "";
}

static uint32_t ev_read_u32(const struct wire_ev *ev, size_t byte_off) {
    uint32_t v = 0;
    if (byte_off + 4 <= ev->plen) memcpy(&v, ev->payload + byte_off, 4);
    return v;
}

/* Wait for a selection event on dev_id and collect its offered MIMEs. */
static uint32_t cli_wait_selection(struct test_cli *c, uint32_t dev_id, int is_dc,
                                   char out_mimes[MAX_CLIP_MIMES][MAX_MIME_LEN], int *out_nmimes) {
    uint16_t sel_op = is_dc ? 1 : 5;
    uint64_t deadline = clip_now_ms() + 3000ULL;
    uint32_t offer_id = 0;
    int sel_idx = -1;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == dev_id && c->evs[i].op == sel_op) {
                sel_idx = i;
                offer_id = ev_read_u32(&c->evs[i], 0);
                break;
            }
        }
        if (sel_idx >= 0) break;
        assert(clip_now_ms() < deadline);
        cli_pump(c, 50);
    }
    int nm = 0;
    if (offer_id != 0) {
        for (int i = 0; i < sel_idx; i++) {
            if (c->evs[i].obj == offer_id && c->evs[i].op == 0 && nm < MAX_CLIP_MIMES) {
                snprintf(out_mimes[nm++], MAX_MIME_LEN, "%s", ev_read_str(&c->evs[i]));
            }
        }
    }
    if (out_nmimes) *out_nmimes = nm;
    return offer_id;
}

/* Wait for source send(mime, fd) event; returns fd (caller closes) and writes mime. */
static int cli_wait_send(struct test_cli *c, uint32_t src_id, int is_dc, char out_mime[MAX_MIME_LEN]) {
    uint16_t send_op = is_dc ? 0 : 1;
    uint64_t deadline = clip_now_ms() + 3000ULL;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == src_id && c->evs[i].op == send_op) {
                if (out_mime) snprintf(out_mime, MAX_MIME_LEN, "%s", ev_read_str(&c->evs[i]));
                int fd = c->evs[i].fd;
                c->evs[i].fd = -1;
                return fd;
            }
        }
        assert(clip_now_ms() < deadline);
        cli_pump(c, 50);
    }
}

static int cli_wait_cancelled(struct test_cli *c, uint32_t src_id, int is_dc) {
    uint16_t cancel_op = is_dc ? 1 : 2;
    uint64_t deadline = clip_now_ms() + 3000ULL;
    for (;;) {
        for (int i = 0; i < c->nevs; i++) {
            if (c->evs[i].obj == src_id && c->evs[i].op == cancel_op) return 1;
        }
        if (clip_now_ms() >= deadline) return 0;
        cli_pump(c, 50);
    }
}

static uint8_t *read_all_fd(int fd, size_t *out_len) {
    size_t cap = 65536, len = 0;
    uint8_t *buf = malloc(cap);
    assert(buf != NULL);
    for (;;) {
        if (len == cap) { cap *= 2; buf = realloc(buf, cap); assert(buf != NULL); }
        ssize_t n = read(fd, buf + len, cap - len);
        if (n > 0) { len += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    *out_len = len;
    return buf;
}

static uint8_t *read_all_file(const char *path, size_t *out_len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    assert(fd >= 0);
    uint8_t *buf = read_all_fd(fd, out_len);
    close(fd);
    return buf;
}

static void write_pattern_file(const char *path, const uint8_t *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, data + off, len - off);
        assert(w > 0);
        off += (size_t)w;
    }
    close(fd);
}

static void fill_png_pattern(uint8_t *buf, size_t len, uint8_t seed) {
    static const uint8_t hdr[8] = { 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A };
    assert(len >= 8);
    memcpy(buf, hdr, 8);
    for (size_t i = 8; i < len; i++) {
        buf[i] = (uint8_t)((i * 31U + seed) & 0xFFU);
    }
}

struct writer_arg {
    int fd;
    const uint8_t *data;
    size_t len;
    int saw_epipe;
};

static void *pipe_writer_thread(void *arg) {
    struct writer_arg *wa = (struct writer_arg *)arg;
    size_t off = 0;
    while (off < wa->len) {
        ssize_t w = write(wa->fd, wa->data + off, wa->len - off);
        if (w > 0) { off += (size_t)w; continue; }
        if (w < 0 && errno == EINTR) continue;
        if (w < 0 && errno == EPIPE) wa->saw_epipe = 1;
        break;
    }
    close(wa->fd);
    return NULL;
}

static int count_tmp_files(const char *dir) {
    DIR *d = opendir(dir);
    if (!d) return 0;
    int count = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strstr(de->d_name, ".tmp") != NULL) count++;
    }
    closedir(d);
    return count;
}

static void remove_dir_recursive(const char *dir) {
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        char sub[512];
        snprintf(sub, sizeof(sub), "%s/%s", dir, de->d_name);
        struct stat st;
        if (lstat(sub, &st) == 0 && S_ISDIR(st.st_mode)) {
            remove_dir_recursive(sub);
        } else {
            unlink(sub);
        }
    }
    closedir(d);
    rmdir(dir);
}

static jboolean call_set_host_rich(int expected_gen, const char *text,
                                   const char *const *mimes, const char *const *paths, int nfiles) {
    struct mock_obj text_obj;
    jbyteArray jutf8 = NULL;
    if (text) {
        text_obj = make_static_bytes(text, strlen(text));
        jutf8 = (jbyteArray)&text_obj;
    }
    struct mock_obj m_objs[MAX_HOST_CLIP_FILES];
    struct mock_obj p_objs[MAX_HOST_CLIP_FILES];
    jobject m_ptrs[MAX_HOST_CLIP_FILES];
    jobject p_ptrs[MAX_HOST_CLIP_FILES];
    for (int i = 0; i < nfiles; i++) {
        m_objs[i] = make_static_str(mimes[i]);
        p_objs[i] = make_static_str(paths[i]);
        m_ptrs[i] = (jobject)&m_objs[i];
        p_ptrs[i] = (jobject)&p_objs[i];
    }
    struct mock_obj m_arr = make_static_arr(m_ptrs, (size_t)nfiles);
    struct mock_obj p_arr = make_static_arr(p_ptrs, (size_t)nfiles);
    return Java_today_honkai_oronix_WaylandServer_nativeSetHostClipboardRich(
        &g_mock_env, (jclass)1, expected_gen, jutf8,
        nfiles > 0 ? (jobjectArray)&m_arr : NULL,
        nfiles > 0 ? (jobjectArray)&p_arr : NULL);
}

static void switch_focus(int *cur_win_id, int next_win_id) {
    if (*cur_win_id > 0 && *cur_win_id != next_win_id) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, *cur_win_id, JNI_FALSE);
    }
    if (next_win_id > 0) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(&g_mock_env, (jclass)1, next_win_id, JNI_TRUE);
    }
    *cur_win_id = next_win_id;
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);

    char tmp_root[] = "/tmp/oronix-clip-test-XXXXXX";
    assert(mkdtemp(tmp_root) != NULL);
    char sock_path[256];
    char clip_dir[256];
    snprintf(sock_path, sizeof(sock_path), "%s/wl.sock", tmp_root);
    snprintf(clip_dir, sizeof(clip_dir), "%s/clip", tmp_root);
    assert(mkdir(clip_dir, 0700) == 0);

    struct mock_obj j_sock = make_static_str(sock_path);
    struct mock_obj j_dir = make_static_str(clip_dir);
    CHECK(Java_today_honkai_oronix_WaylandServer_nativeStart(
        &g_mock_env, (jclass)1, (jstring)&j_sock, 1920, 1080, 240, 150, 240, 60000, NULL) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(&g_mock_env, (jclass)1, (jstring)&j_dir);

    /* === 1. Registry advertises both ext_data_control_manager_v1 (v1) and zwlr_data_control_manager_v1 (v2) === */
    struct test_cli c1, c2;
    int cur_focus = 0;
    cli_setup_focused_window(&c1, sock_path);
    cur_focus = c1.win_id;
    int saw_ext_dc = 0, saw_wlr_dc = 0;
    for (int i = 0; i < c1.nevs; i++) {
        if (c1.evs[i].obj == c1.reg_id && c1.evs[i].op == 0) {
            struct rd r = { c1.evs[i].payload, 0, c1.evs[i].plen, 1 };
            uint32_t gname = rd_u32(&r);
            const char *iface = rd_str(&r);
            uint32_t gver = rd_u32(&r);
            if (gname == G_DATA_CTRL && strcmp(iface, "ext_data_control_manager_v1") == 0 && gver == 1) saw_ext_dc = 1;
            if (gname == G_WLR_DATA_CTRL && strcmp(iface, "zwlr_data_control_manager_v1") == 0 && gver == 2) saw_wlr_dc = 1;
        }
    }
    CHECK(saw_ext_dc == 1);
    CHECK(saw_wlr_dc == 1);

    /* === 2. Host -> Guest 2 MiB multi-tick file streaming + mid-transfer unlink === */
    size_t len_2m = 2U * 1024U * 1024U;
    uint8_t *png_2m = malloc(len_2m);
    assert(png_2m != NULL);
    fill_png_pattern(png_2m, len_2m, 0x42);
    char host_png[256], host_jpg[256];
    snprintf(host_png, sizeof(host_png), "%s/h-1.png", clip_dir);
    snprintf(host_jpg, sizeof(host_jpg), "%s/h-1.jpg", clip_dir);
    write_pattern_file(host_png, png_2m, len_2m);
    uint8_t jpg_small[16] = { 0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0xFF, 0xD9 };
    write_pattern_file(host_jpg, jpg_small, sizeof(jpg_small));

    cli_close_ev_fds(&c1);
    const char *h_mimes2[2] = { "image/png", "image/jpeg" };
    const char *h_paths2[2] = { host_png, host_jpg };
    CHECK(call_set_host_rich(0, NULL, h_mimes2, h_paths2, 2) == JNI_TRUE);

    char got_mimes[MAX_CLIP_MIMES][MAX_MIME_LEN];
    int got_nmimes = 0;
    uint32_t offer1 = cli_wait_selection(&c1, c1.ddev_id, 0, got_mimes, &got_nmimes);
    CHECK(offer1 >= WL_SERVER_ID_START);
    CHECK(got_nmimes == 2);
    CHECK(strcmp(got_mimes[0], "image/png") == 0);
    CHECK(strcmp(got_mimes[1], "image/jpeg") == 0);

    int pfd[2];
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    struct msg_buf rm = {.n = 0};
    mb_str(&rm, "image/png");
    cli_send(&c1, offer1, 1, &rm, pfd[1]); /* wl_data_offer.receive */
    close(pfd[1]);

    /* Read first 64 KiB, then unlink host_png mid-transfer to verify open-fd streaming! */
    uint8_t *recv_2m = malloc(len_2m + 16);
    assert(recv_2m != NULL);
    size_t rx = 0;
    int unlinked = 0;
    for (;;) {
        ssize_t n = read(pfd[0], recv_2m + rx, (len_2m + 16) - rx);
        if (n > 0) {
            rx += (size_t)n;
            if (!unlinked && rx >= 65536) {
                CHECK(unlink(host_png) == 0);
                unlinked = 1;
            }
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    close(pfd[0]);
    CHECK(unlinked == 1);
    CHECK(rx == len_2m);
    CHECK(memcmp(recv_2m, png_2m, len_2m) == 0);
    free(recv_2m);

    /* === 3. Host -> Guest mixed text + image === */
    char host_png2[256];
    snprintf(host_png2, sizeof(host_png2), "%s/h-2.png", clip_dir);
    uint8_t png_small[128];
    fill_png_pattern(png_small, sizeof(png_small), 0x11);
    write_pattern_file(host_png2, png_small, sizeof(png_small));

    cli_close_ev_fds(&c1);
    const char *hm1[1] = { "image/png" };
    const char *hp1[1] = { host_png2 };
    CHECK(call_set_host_rich(0, "mixed caption", hm1, hp1, 1) == JNI_TRUE);
    uint32_t offer_mix = cli_wait_selection(&c1, c1.ddev_id, 0, got_mimes, &got_nmimes);
    CHECK(offer_mix >= WL_SERVER_ID_START);
    CHECK(got_nmimes == 5); /* image/png + 4 HOST_CLIP_MIMES */
    CHECK(strcmp(got_mimes[0], "image/png") == 0);
    CHECK(strcmp(got_mimes[1], "text/plain;charset=utf-8") == 0);

    /* Receive both image/png and text/plain;charset=utf-8 from mixed offer */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    rm.n = 0; mb_str(&rm, "image/png");
    cli_send(&c1, offer_mix, 1, &rm, pfd[1]);
    close(pfd[1]);
    size_t rx_img_len = 0;
    uint8_t *rx_img = read_all_fd(pfd[0], &rx_img_len);
    close(pfd[0]);
    CHECK(rx_img_len == sizeof(png_small) && memcmp(rx_img, png_small, sizeof(png_small)) == 0);
    free(rx_img);

    assert(pipe2(pfd, O_CLOEXEC) == 0);
    rm.n = 0; mb_str(&rm, "text/plain;charset=utf-8");
    cli_send(&c1, offer_mix, 1, &rm, pfd[1]);
    close(pfd[1]);
    size_t rx_txt_len = 0;
    uint8_t *rx_txt = read_all_fd(pfd[0], &rx_txt_len);
    close(pfd[0]);
    CHECK(rx_txt_len == strlen("mixed caption") && memcmp(rx_txt, "mixed caption", rx_txt_len) == 0);
    free(rx_txt);

    /* === 4. CAS race via nativeSelectionGen() === */
    int gen_before = Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(&g_mock_env, (jclass)1);
    CHECK(gen_before > 0);
    cli_close_ev_fds(&c1);
    const char *svg_mimes[2] = { "image/svg+xml", "text/html" };
    uint32_t svg_src = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, svg_mimes, 2);
    cli_roundtrip(&c1);
    int gen_after = Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(&g_mock_env, (jclass)1);
    CHECK(gen_after != gen_before);
    /* Stale expectedGen MUST fail CAS and preserve guest SVG selection */
    CHECK(call_set_host_rich(gen_before, NULL, hm1, hp1, 1) == JNI_FALSE);
    CHECK(Java_today_honkai_oronix_WaylandServer_nativeSelectionGen(&g_mock_env, (jclass)1) == gen_after);

    /* Verify SVG-only did NOT trigger host sync (no send event on svg_src) */
    int saw_svg_send = 0;
    for (int i = 0; i < c1.nevs; i++) {
        if (c1.evs[i].obj == svg_src && c1.evs[i].op == 1) saw_svg_send = 1;
    }
    CHECK(saw_svg_send == 0);

    /* Current expectedGen MUST succeed CAS and cancel svg_src */
    CHECK(call_set_host_rich(gen_after, NULL, hm1, hp1, 1) == JNI_TRUE);
    CHECK(cli_wait_cancelled(&c1, svg_src, 0) == 1);

    /* === 5. 25-MIME offer + Guest -> Host 1.5 MiB multi-tick streaming === */
    switch_focus(&cur_focus, 0);
    cli_setup_focused_window(&c2, sock_path);
    cur_focus = c2.win_id;
    /* Re-focus c1 so c1 can set_selection on wl_data_device */
    switch_focus(&cur_focus, c1.win_id);
    cli_roundtrip(&c1);

    char mime_bufs[25][48];
    const char *mimes25[25];
    for (int i = 0; i < 24; i++) {
        snprintf(mime_bufs[i], sizeof(mime_bufs[i]), "application/x-oronix-test-%02d", i);
        mimes25[i] = mime_bufs[i];
    }
    mimes25[24] = "image/png";

    clear_cb_log();
    cli_close_ev_fds(&c1);
    cli_close_ev_fds(&c2);
    uint32_t src25 = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, mimes25, 25);
    char send_mime[MAX_MIME_LEN];
    int send_fd = cli_wait_send(&c1, src25, 0, send_mime);
    CHECK(send_fd >= 0);
    CHECK(strcmp(send_mime, "image/png") == 0);

    size_t len_15m = 1536U * 1024U; /* 1.5 MiB = 6 * 256 KiB ticks */
    uint8_t *png_15m = malloc(len_15m);
    assert(png_15m != NULL);
    fill_png_pattern(png_15m, len_15m, 0x77);
    struct writer_arg wa15 = { .fd = send_fd, .data = png_15m, .len = len_15m, .saw_epipe = 0 };
    pthread_t wt;
    assert(pthread_create(&wt, NULL, pipe_writer_thread, &wa15) == 0);

    struct cb_event file_ev;
    CHECK(wait_cb(CB_CLIP_FILE, 0, 5000, &file_ev) >= 0);
    pthread_join(wt, NULL);
    CHECK(wa15.saw_epipe == 0);
    CHECK(strcmp(file_ev.mime, "image/png") == 0);
    CHECK(strncmp(file_ev.path, clip_dir, strlen(clip_dir)) == 0);
    CHECK(strstr(file_ev.path, "/g-") != NULL);
    CHECK(strstr(file_ev.path, ".png") != NULL);
    CHECK(count_tmp_files(clip_dir) == 0);

    size_t disk_len = 0;
    uint8_t *disk_bytes = read_all_file(file_ev.path, &disk_len);
    CHECK(disk_len == len_15m);
    CHECK(memcmp(disk_bytes, png_15m, len_15m) == 0);
    free(disk_bytes);

    /* Verify c2 receives ALL 25 MIME offers when focused! */
    switch_focus(&cur_focus, c2.win_id);
    uint32_t offer25 = cli_wait_selection(&c2, c2.ddev_id, 0, got_mimes, &got_nmimes);
    CHECK(offer25 >= WL_SERVER_ID_START);
    CHECK(got_nmimes == 25);
    CHECK(strcmp(got_mimes[24], "image/png") == 0);

    /* === 6. on_data_source_gone persistence (Case A: client destroys source AFTER sync completed) === */
    cli_close_ev_fds(&c2);
    cli_send(&c1, src25, 1, NULL, -1); /* wl_data_source.destroy */
    cli_roundtrip(&c1);
    uint32_t offer_pers = cli_wait_selection(&c2, c2.ddev_id, 0, got_mimes, &got_nmimes);
    CHECK(offer_pers >= WL_SERVER_ID_START);
    CHECK(got_nmimes == 1 && strcmp(got_mimes[0], "image/png") == 0);
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    rm.n = 0; mb_str(&rm, "image/png");
    cli_send(&c2, offer_pers, 1, &rm, pfd[1]);
    close(pfd[1]);
    size_t pers_len = 0;
    uint8_t *pers_bytes = read_all_fd(pfd[0], &pers_len);
    close(pfd[0]);
    CHECK(pers_len == len_15m && memcmp(pers_bytes, png_15m, len_15m) == 0);
    free(pers_bytes);
    free(png_15m);

    /* === 7. Priority tests: text beats image; text/html + image/png picks image; raw alias image/x-ms-bmp === */
    switch_focus(&cur_focus, c1.win_id);
    cli_roundtrip(&c1);

    /* 7a. image/png + text/plain -> syncs text (CB_CLIP_SET) */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    const char *m_txt_img[2] = { "image/png", "text/plain" };
    uint32_t src_ti = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_txt_img, 2);
    send_fd = cli_wait_send(&c1, src_ti, 0, send_mime);
    CHECK(send_fd >= 0 && strcmp(send_mime, "text/plain") == 0);
    CHECK(write(send_fd, "hello-text", 10) == 10);
    close(send_fd);
    struct cb_event txt_ev;
    CHECK(wait_cb(CB_CLIP_SET, 0, 3000, &txt_ev) >= 0);
    CHECK(txt_ev.blen == 10 && memcmp(txt_ev.bytes, "hello-text", 10) == 0);
    free(txt_ev.bytes);

    /* 7b. Browser "Copy Image": text/html + image/jpeg + image/png -> picks image/png */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    const char *m_browser[3] = { "text/html", "image/jpeg", "image/png" };
    uint32_t src_br = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_browser, 3);
    send_fd = cli_wait_send(&c1, src_br, 0, send_mime);
    CHECK(send_fd >= 0 && strcmp(send_mime, "image/png") == 0);
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);
    CHECK(strcmp(file_ev.mime, "image/png") == 0);

    /* 7c. Raw alias: image/x-ms-bmp -> send asks for "image/x-ms-bmp", CB_CLIP_FILE gets canonical "image/bmp" + .bmp */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    const char *m_bmp[1] = { "image/x-ms-bmp" };
    uint32_t src_bmp = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_bmp, 1);
    send_fd = cli_wait_send(&c1, src_bmp, 0, send_mime);
    CHECK(send_fd >= 0 && strcmp(send_mime, "image/x-ms-bmp") == 0);
    const uint8_t bmp_hdr[16] = { 'B', 'M', 16, 0, 0, 0, 0, 0, 0, 0, 14, 0, 0, 0, 0, 0 };
    CHECK(write(send_fd, bmp_hdr, sizeof(bmp_hdr)) == (ssize_t)sizeof(bmp_hdr));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);
    CHECK(strcmp(file_ev.mime, "image/bmp") == 0);
    CHECK(strstr(file_ev.path, ".bmp") != NULL);

    /* === 8. Guest -> Host >16 MiB abort + tmp unlink === */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    const char *m_png1[1] = { "image/png" };
    uint32_t src_big = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_png1, 1);
    send_fd = cli_wait_send(&c1, src_big, 0, send_mime);
    CHECK(send_fd >= 0);

    size_t len_over = (size_t)MAX_CLIP_IMG_BYTES + 512U * 1024U;
    uint8_t *big_buf = calloc(1, len_over);
    assert(big_buf != NULL);
    fill_png_pattern(big_buf, 64, 0x99);
    struct writer_arg wa_big = { .fd = send_fd, .data = big_buf, .len = len_over, .saw_epipe = 0 };
    assert(pthread_create(&wt, NULL, pipe_writer_thread, &wa_big) == 0);
    pthread_join(wt, NULL);
    free(big_buf);
    CHECK(wa_big.saw_epipe == 1);
    /* Wait briefly for server_loop to finish cleanup, ensure NO CB_CLIP_FILE and NO .tmp files */
    CHECK(wait_cb(CB_CLIP_FILE, 0, 150, NULL) < 0);
    CHECK(count_tmp_files(clip_dir) == 0);

    /* === 9. Guest -> Host idle timeout abort + tmp unlink === */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    uint32_t src_idle = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_png1, 1);
    send_fd = cli_wait_send(&c1, src_idle, 0, send_mime);
    CHECK(send_fd >= 0);
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    /* Wait until server_loop has read the initial 128 bytes into .tmp */
    uint64_t wait_dl = clip_now_ms() + 2000ULL;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        int ready = (g_clip_read.fd >= 0 && g_clip_read.len >= sizeof(png_small));
        pthread_mutex_unlock(&g_lock);
        if (ready) break;
        assert(clip_now_ms() < wait_dl);
        usleep(5000);
    }
    CHECK(count_tmp_files(clip_dir) == 1);
    /* Backdate last_rx_ms so idle timeout fires in ~40ms via real server_loop poll_ms */
    pthread_mutex_lock(&g_lock);
    g_clip_read.last_rx_ms = clip_now_ms() - (CLIP_READ_IDLE_MS - 40U);
    pthread_mutex_unlock(&g_lock);
    wake_server();

    wait_dl = clip_now_ms() + 2000ULL;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        int closed = (g_clip_read.fd < 0);
        pthread_mutex_unlock(&g_lock);
        if (closed) break;
        assert(clip_now_ms() < wait_dl);
        usleep(10000);
    }
    close(send_fd);
    CHECK(count_tmp_files(clip_dir) == 0);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 100, NULL) < 0);

    /* === 10. Preemption of in-flight guest image read by host clipboard === */
    clear_cb_log();
    cli_close_ev_fds(&c1);
    uint32_t src_pre = cli_create_source_and_select(&c1, c1.ddm_id, c1.ddev_id, 0, m_png1, 1);
    send_fd = cli_wait_send(&c1, src_pre, 0, send_mime);
    CHECK(send_fd >= 0);
    CHECK(write(send_fd, png_small, 32) == 32);
    CHECK(count_tmp_files(clip_dir) == 1);
    CHECK(call_set_host_rich(0, NULL, hm1, hp1, 1) == JNI_TRUE);
    CHECK(cli_wait_cancelled(&c1, src_pre, 0) == 1);
    close(send_fd);
    CHECK(count_tmp_files(clip_dir) == 0);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 100, NULL) < 0);

    /* === 11. Disconnect BEFORE pipe EOF promotes selection on EOF (short-lived wl-copy) === */
    switch_focus(&cur_focus, 0);
    struct test_cli c_short;
    cli_setup_focused_window(&c_short, sock_path);
    cur_focus = c_short.win_id;
    clear_cb_log();
    cli_close_ev_fds(&c2);
    uint32_t src_short = cli_create_source_and_select(&c_short, c_short.ddm_id, c_short.ddev_id, 0, m_png1, 1);
    send_fd = cli_wait_send(&c_short, src_short, 0, send_mime);
    CHECK(send_fd >= 0);
    /* Disconnect client BEFORE writing/closing pipe! */
    cli_disconnect(&c_short);
    cur_focus = 0;
    /* Give server_loop time to process disconnect (g_sel.kind drops to 0) */
    wait_dl = clip_now_ms() + 2000ULL;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        int dropped = (g_sel.kind == 0);
        pthread_mutex_unlock(&g_lock);
        if (dropped) break;
        assert(clip_now_ms() < wait_dl);
        usleep(5000);
    }
    /* Now write PNG and close pipe -> server_loop promotes g_sel.kind = 2 immediately! */
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);

    cli_close_ev_fds(&c2);
    switch_focus(&cur_focus, c2.win_id);
    uint32_t offer_short = cli_wait_selection(&c2, c2.ddev_id, 0, got_mimes, &got_nmimes);
    CHECK(offer_short >= WL_SERVER_ID_START && got_nmimes == 1 && strcmp(got_mimes[0], "image/png") == 0);
    pthread_mutex_lock(&g_lock);
    CHECK(g_sel.kind == 2 && g_sel.nmimes == 1 && strcmp(g_sel.mimes[0], "image/png") == 0);
    pthread_mutex_unlock(&g_lock);

    /* === 12. ext_data_control_manager_v1 (v1) & zwlr_data_control_manager_v1 (v2) === */
    struct test_cli c_dc;
    cli_connect(&c_dc, sock_path);
    c_dc.reg_id = c_dc.next_id++;
    struct msg_buf gm = {.n = 0};
    mb_u32(&gm, c_dc.reg_id);
    cli_send(&c_dc, 1, 1, &gm, -1);
    cli_roundtrip(&c_dc);

    c_dc.seat_id = c_dc.next_id++;
    c_dc.ext_dc_mgr_id = c_dc.next_id++;
    c_dc.ext_dc_dev_id = c_dc.next_id++;
    c_dc.wlr_dc_mgr_id = c_dc.next_id++;
    c_dc.wlr_dc_dev_id = c_dc.next_id++;
    cli_bind(&c_dc, G_SEAT, "wl_seat", 5, c_dc.seat_id);
    cli_bind(&c_dc, G_DATA_CTRL, "ext_data_control_manager_v1", 1, c_dc.ext_dc_mgr_id);
    cli_bind(&c_dc, G_WLR_DATA_CTRL, "zwlr_data_control_manager_v1", 2, c_dc.wlr_dc_mgr_id);

    /* Get BOTH data-control devices without any window/keyboard focus */
    cli_close_ev_fds(&c_dc);
    gm.n = 0; mb_u32(&gm, c_dc.ext_dc_dev_id); mb_u32(&gm, c_dc.seat_id);
    cli_send(&c_dc, c_dc.ext_dc_mgr_id, 1, &gm, -1);
    gm.n = 0; mb_u32(&gm, c_dc.wlr_dc_dev_id); mb_u32(&gm, c_dc.seat_id);
    cli_send(&c_dc, c_dc.wlr_dc_mgr_id, 1, &gm, -1);

    /* Both devices receive current host image selection immediately without focus */
    uint32_t ext_off = cli_wait_selection(&c_dc, c_dc.ext_dc_dev_id, 1, got_mimes, &got_nmimes);
    CHECK(ext_off >= WL_SERVER_ID_START && got_nmimes == 1 && strcmp(got_mimes[0], "image/png") == 0);
    uint32_t wlr_off = cli_wait_selection(&c_dc, c_dc.wlr_dc_dev_id, 1, got_mimes, &got_nmimes);
    CHECK(wlr_off >= WL_SERVER_ID_START && got_nmimes == 1 && strcmp(got_mimes[0], "image/png") == 0);

    /* Receive image bytes over zwlr_data_control_offer_v1.receive (op 0) */
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    rm.n = 0; mb_str(&rm, "image/png");
    cli_send(&c_dc, wlr_off, 0, &rm, pfd[1]);
    close(pfd[1]);
    size_t wlr_rx_len = 0;
    uint8_t *wlr_rx = read_all_fd(pfd[0], &wlr_rx_len);
    close(pfd[0]);
    CHECK(wlr_rx_len == sizeof(png_small) && memcmp(wlr_rx, png_small, sizeof(png_small)) == 0);
    free(wlr_rx);

    /* Set image selection via zwlr_data_control_device_v1.set_selection (op 0) -> triggers CB_CLIP_FILE */
    clear_cb_log();
    cli_close_ev_fds(&c_dc);
    uint32_t wlr_src = cli_create_source_and_select(&c_dc, c_dc.wlr_dc_mgr_id, c_dc.wlr_dc_dev_id, 1, m_png1, 1);
    send_fd = cli_wait_send(&c_dc, wlr_src, 1, send_mime);
    CHECK(send_fd >= 0 && strcmp(send_mime, "image/png") == 0);
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);
    CHECK(strcmp(file_ev.mime, "image/png") == 0);

    /* Set image selection via ext_data_control_device_v1.set_selection (op 0) -> triggers CB_CLIP_FILE */
    clear_cb_log();
    cli_close_ev_fds(&c_dc);
    uint32_t ext_src = cli_create_source_and_select(&c_dc, c_dc.ext_dc_mgr_id, c_dc.ext_dc_dev_id, 1, m_png1, 1);
    send_fd = cli_wait_send(&c_dc, ext_src, 1, send_mime);
    CHECK(send_fd >= 0 && strcmp(send_mime, "image/png") == 0);
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);
    CHECK(strcmp(file_ev.mime, "image/png") == 0);

    /* === 13. nativeStop() cleanup & s_mid_clip_file reset === */
    /* Start an in-flight guest image read so .tmp exists at nativeStop() time */
    cli_close_ev_fds(&c_dc);
    uint32_t src_inflight = cli_create_source_and_select(&c_dc, c_dc.wlr_dc_mgr_id, c_dc.wlr_dc_dev_id, 1, m_png1, 1);
    send_fd = cli_wait_send(&c_dc, src_inflight, 1, send_mime);
    CHECK(send_fd >= 0);
    CHECK(count_tmp_files(clip_dir) == 1);

    int lookups_before_stop = g_clip_file_mid_lookups;
    CHECK(lookups_before_stop == 1);

    Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, (jclass)1);
    close(send_fd);
    cli_disconnect(&c1);
    cli_disconnect(&c2);
    cli_disconnect(&c_dc);

    CHECK(g_nhost_clip_files == 0);
    CHECK(g_clip_dir[0] == '\0');
    CHECK(g_clip_read.fd == -1);
    CHECK(g_clip_read.out_fd == -1);
    CHECK(g_host_clip == NULL && g_host_clip_len == 0);
    CHECK(g_sel.kind == 0 && g_sel.nmimes == 0);
    CHECK(count_tmp_files(clip_dir) == 0);

    /* Restart server and verify s_mid_clip_file was cleared (re-looked up once on next CB_CLIP_FILE) */
    CHECK(Java_today_honkai_oronix_WaylandServer_nativeStart(
        &g_mock_env, (jclass)1, (jstring)&j_sock, 1920, 1080, 240, 150, 240, 60000, NULL) == JNI_TRUE);
    Java_today_honkai_oronix_WaylandServer_nativeSetClipboardDir(&g_mock_env, (jclass)1, (jstring)&j_dir);

    struct test_cli c_re;
    cli_connect(&c_re, sock_path);
    c_re.reg_id = c_re.next_id++;
    gm.n = 0; mb_u32(&gm, c_re.reg_id); cli_send(&c_re, 1, 1, &gm, -1);
    cli_roundtrip(&c_re);
    c_re.seat_id = c_re.next_id++;
    c_re.wlr_dc_mgr_id = c_re.next_id++;
    c_re.wlr_dc_dev_id = c_re.next_id++;
    cli_bind(&c_re, G_SEAT, "wl_seat", 5, c_re.seat_id);
    cli_bind(&c_re, G_WLR_DATA_CTRL, "zwlr_data_control_manager_v1", 2, c_re.wlr_dc_mgr_id);
    gm.n = 0; mb_u32(&gm, c_re.wlr_dc_dev_id); mb_u32(&gm, c_re.seat_id);
    cli_send(&c_re, c_re.wlr_dc_mgr_id, 1, &gm, -1);
    cli_roundtrip(&c_re);

    clear_cb_log();
    cli_close_ev_fds(&c_re);
    uint32_t src_re = cli_create_source_and_select(&c_re, c_re.wlr_dc_mgr_id, c_re.wlr_dc_dev_id, 1, m_png1, 1);
    send_fd = cli_wait_send(&c_re, src_re, 1, send_mime);
    CHECK(send_fd >= 0);
    CHECK(write(send_fd, png_small, sizeof(png_small)) == (ssize_t)sizeof(png_small));
    close(send_fd);
    CHECK(wait_cb(CB_CLIP_FILE, 0, 3000, &file_ev) >= 0);
    CHECK(g_clip_file_mid_lookups == lookups_before_stop + 1);

    Java_today_honkai_oronix_WaylandServer_nativeStop(&g_mock_env, (jclass)1);
    cli_disconnect(&c_re);
    clear_cb_log();
    free(png_2m);
    remove_dir_recursive(tmp_root);

    printf("ALL wl_clipboard tests passed! (%d checks)\n", g_checks);
    return 0;
}
