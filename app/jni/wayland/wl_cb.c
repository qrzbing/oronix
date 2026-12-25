/*
 * Wayland -> Java JNI callback queue, upfront jmethodID table, and batched drain.
 */
#include "wlbridge_priv.h"

jmethodID g_mid_open, g_mid_close, g_mid_title, g_mid_app_id, g_mid_activate, g_mid_parent, g_mid_vsync, g_mid_client_size;
jmethodID g_mid_popup_open, g_mid_popup_close;
jmethodID g_mid_clip_set, g_mid_ime_state, g_mid_ime_surr, g_mid_ime_cursor, g_mid_ptr_lock;
jmethodID g_mid_modal, g_mid_clip_file, g_mid_wm_req;

struct java_cb g_cbs[MAX_CBS];
int g_ncbs;

struct cb_mid_entry {
    jmethodID *slot;
    const char *name;
    const char *sig;
};

static const struct cb_mid_entry k_cb_mids[] = {
    { &g_mid_open,        "onWindowOpen",         "(ILjava/lang/String;Ljava/lang/String;)V" },
    { &g_mid_close,       "onWindowClose",        "(I)V" },
    { &g_mid_title,       "onWindowTitle",        "(ILjava/lang/String;)V" },
    { &g_mid_app_id,      "onWindowAppId",        "(ILjava/lang/String;)V" },
    { &g_mid_activate,    "onWindowActivate",     "(I)V" },
    { &g_mid_parent,      "onWindowParent",       "(II)V" },
    { &g_mid_client_size, "onWindowClientSize",   "(III)V" },
    { &g_mid_vsync,       "onRequestVsync",       "(I)V" },
    { &g_mid_popup_open,  "onPopupOpen",          "(IIIIII)V" },
    { &g_mid_popup_close, "onPopupClose",         "(I)V" },
    { &g_mid_clip_set,    "onGuestClipboard",     "([B)V" },
    { &g_mid_ime_state,   "onImeState",           "(IIIIII)V" },
    { &g_mid_ime_surr,    "onImeSurrounding",     "(I[BIII)V" },
    { &g_mid_ime_cursor,  "onImeCursor",          "(IIIII)V" },
    { &g_mid_ptr_lock,    "onPointerLock",        "(IZ)V" },
    { &g_mid_modal,       "onWindowModal",        "(II)V" },
    { &g_mid_clip_file,   "onGuestClipboardFile", "(ILjava/lang/String;Ljava/lang/String;)V" },
    { &g_mid_wm_req,      "onWindowWmRequest",    "(IIII)V" },
};

void cb_init_mids(JNIEnv *env, jclass cls) {
    if (!env || !cls || !(*env)->GetStaticMethodID) return;
    for (size_t i = 0; i < sizeof(k_cb_mids) / sizeof(k_cb_mids[0]); i++) {
        jmethodID mid = (*env)->GetStaticMethodID(env, cls, k_cb_mids[i].name, k_cb_mids[i].sig);
        __atomic_store_n(k_cb_mids[i].slot, mid, __ATOMIC_RELEASE);
    }
}

void cb_reset_on_stop(void) {
    for (int i = 0; i < g_ncbs; i++) free(g_cbs[i].bytes);
    g_ncbs = 0;
    for (size_t i = 0; i < sizeof(k_cb_mids) / sizeof(k_cb_mids[0]); i++) {
        __atomic_store_n(k_cb_mids[i].slot, NULL, __ATOMIC_RELEASE);
    }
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

static jmethodID resolve_mid_fallback(JNIEnv *env, jmethodID *slot, const char *name, const char *sig) {
    jmethodID mid = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (!mid && (*env)->GetStaticMethodID) {
        mid = (*env)->GetStaticMethodID(env, g_cls, name, sig);
        if (mid) __atomic_store_n(slot, mid, __ATOMIC_RELEASE);
    }
    return mid;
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
                jmethodID mid = resolve_mid_fallback(env, &g_mid_modal, "onWindowModal", "(II)V");
                if (mid) {
                    (*env)->CallStaticVoidMethod(env, g_cls, mid,
                                                 (jint)local[i].win_id, (jint)local[i].i0);
                }
                break;
            }
            case CB_CLIP_FILE: {
                jmethodID mid = resolve_mid_fallback(env, &g_mid_clip_file, "onGuestClipboardFile",
                                                     "(ILjava/lang/String;Ljava/lang/String;)V");
                if (mid) {
                    jstring jp = (*env)->NewStringUTF(env, local[i].a);
                    jstring jm = (*env)->NewStringUTF(env, local[i].b);
                    (*env)->CallStaticVoidMethod(env, g_cls, mid, (jint)local[i].win_id, jp, jm);
                    if (jp) (*env)->DeleteLocalRef(env, jp);
                    if (jm) (*env)->DeleteLocalRef(env, jm);
                }
                break;
            }
            case CB_WM_REQ: {
                jmethodID mid = resolve_mid_fallback(env, &g_mid_wm_req, "onWindowWmRequest", "(IIII)V");
                if (mid) {
                    (*env)->CallStaticVoidMethod(env, g_cls, mid, (jint)local[i].win_id,
                                                 (jint)local[i].i0, (jint)local[i].i1, (jint)local[i].i2);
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
