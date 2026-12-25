/*
 * Minimal pure-C PulseAudio native protocol (v21) TCP server -> Android AAudio (API 26+).
 *
 * Binds 127.0.0.1:0 (ephemeral loopback port) and requires a 256-byte random cookie
 * (PULSE_COOKIE=/run/user/0/pulse-cookie, 0600 inside Oronix's 0700 cache dir) so other
 * local Android apps cannot inject audio. Using TCP avoids AF_UNIX SCM_CREDENTIALS
 * UID mismatch under janux fake-root and disables SHM/memfd/srbchannel transport.
 *
 * Playback + opt-in microphone capture via AAudio (PCM-only, mono scalar volume gain).
 */
#include "pabridge_priv.h"

static pthread_mutex_t g_srv_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_running = 0;
static int g_listen_fd = -1;
static int g_accept_efd = -1;
static int g_port = 0;
static pthread_t g_accept_th;
static char g_cookie_path[512];
uint8_t g_cookie[PA_COOKIE_LEN];
static struct pa_client g_clients[MAX_CLIENTS];
uint64_t g_sink_state = PA_VOL_STATE_PACK(PA_VOL_NORM, 0);
int32_t g_sink_gain_q16 = 65536;
uint64_t g_source_state = PA_VOL_STATE_PACK(PA_VOL_NORM, 0);
int32_t g_host_gain_q16 = 65536;
uint64_t g_mic_state = 0;
uint64_t g_mic_preset_state = PA_MIC_PRESET_VOICE_COMM;
int g_global_streams = 0;
int g_global_record_streams = 0;
int g_active_record_streams = 0;
static uint32_t g_next_client_id = 1;
uint32_t g_server_cookie = 0;

static pthread_mutex_t g_active_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_active_streams = 0;
static int g_notified_active = 0;
static int g_notify_in_flight = 0;
static pthread_mutex_t g_active_rec_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_notified_rec_active = 0;
static int g_rec_notify_in_flight = 0;
static JavaVM *g_jvm = NULL;
static jclass g_cls = NULL;
static jmethodID g_mid_active_streams = NULL;
static jmethodID g_mid_active_record_streams = NULL;

static void pa_jni_notify_bool(jmethodID mid, int active) {
#ifdef PABRIDGE_HOST_TEST
    (void)mid; (void)active;
#else
    JavaVM *jvm = __atomic_load_n(&g_jvm, __ATOMIC_ACQUIRE);
    jclass cls = __atomic_load_n(&g_cls, __ATOMIC_ACQUIRE);
    if (!jvm || !cls || !mid) return;

    JNIEnv *env = NULL;
    int need_detach = 0;
    jint gr = (*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6);
    if (gr == JNI_EDETACHED) {
        if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK || !env) return;
        need_detach = 1;
    } else if (gr != JNI_OK || !env) {
        return;
    }

    (*env)->CallStaticVoidMethod(env, cls, mid, active ? JNI_TRUE : JNI_FALSE);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (need_detach) (*jvm)->DetachCurrentThread(jvm);
#endif
}

/* Serializes 0 <-> 1 active playback stream notifications to Java without holding any lock across JNI. */
void pa_active_streams_delta(int delta) {
    pthread_mutex_lock(&g_active_lock);
    g_active_streams += delta;
    if (g_active_streams < 0) g_active_streams = 0;
    if (g_notify_in_flight) {
        pthread_mutex_unlock(&g_active_lock);
        return;
    }
    for (;;) {
        int want = g_active_streams > 0 ? 1 : 0;
        if (want == g_notified_active) {
            g_notify_in_flight = 0;
            pthread_mutex_unlock(&g_active_lock);
            return;
        }
        g_notified_active = want;
        g_notify_in_flight = 1;
        pthread_mutex_unlock(&g_active_lock);

        pa_jni_notify_bool(__atomic_load_n(&g_mid_active_streams, __ATOMIC_ACQUIRE), want);

        pthread_mutex_lock(&g_active_lock);
    }
}

/* Serializes 0 <-> 1 active record stream notifications to Java without holding any lock across JNI. */
void pa_active_record_streams_delta(int delta) {
    pthread_mutex_lock(&g_active_rec_lock);
    int cur = __atomic_load_n(&g_active_record_streams, __ATOMIC_RELAXED) + delta;
    if (cur < 0) cur = 0;
    __atomic_store_n(&g_active_record_streams, cur, __ATOMIC_RELEASE);
    if (g_rec_notify_in_flight) {
        pthread_mutex_unlock(&g_active_rec_lock);
        return;
    }
    for (;;) {
        int want = __atomic_load_n(&g_active_record_streams, __ATOMIC_RELAXED) > 0 ? 1 : 0;
        if (want == g_notified_rec_active) {
            g_rec_notify_in_flight = 0;
            pthread_mutex_unlock(&g_active_rec_lock);
            return;
        }
        g_notified_rec_active = want;
        g_rec_notify_in_flight = 1;
        pthread_mutex_unlock(&g_active_rec_lock);

        pa_jni_notify_bool(__atomic_load_n(&g_mid_active_record_streams, __ATOMIC_ACQUIRE), want);

        pthread_mutex_lock(&g_active_rec_lock);
    }
}

void wake_fd(int efd) {
    if (efd < 0) return;
    uint64_t one = 1;
    ssize_t r = write(efd, &one, sizeof(one));
    (void)r;
}

void wake_all_clients(void) {
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (g_clients[i].in_use && g_clients[i].efd >= 0) {
            wake_fd(g_clients[i].efd);
        }
    }
    pthread_mutex_unlock(&g_srv_lock);
}

uint64_t now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) == 0) {
        uint64_t ms = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
        return ms ? ms : 1ULL;
    }
    struct timeval tv;
    gettimeofday(&tv, NULL);
    uint64_t ms = (uint64_t)tv.tv_sec * 1000ULL + (uint64_t)tv.tv_usec / 1000ULL;
    return ms ? ms : 1ULL;
}

static void *client_thread(void *arg) {
    struct pa_client *c = (struct pa_client *)arg;
    uint64_t deadline = now_ms() + AUTH_TIMEOUT_MS;
    int alive = 1;

    while (alive && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE) &&
           !__atomic_load_n(&c->closing, __ATOMIC_ACQUIRE)) {
        struct pollfd pfds[2] = {
            { .fd = c->fd, .events = POLLIN | (c->out_len > c->out_off ? POLLOUT : 0) },
            { .fd = c->efd, .events = POLLIN },
        };
        int timeout;
        if (c->authorized) {
            timeout = 500;
            uint64_t now = 0;
            int has_rec = 0;
            for (int i = 0; i < MAX_CLIENT_STREAMS; i++) {
                struct pa_stream *s = &c->streams[i];
                if (!s->in_use) continue;
                if (s->is_record && s->rec_slot) has_rec = 1;
                if (s->next_reopen_ms == 0) continue;
                if (now == 0) now = now_ms();
                int rem = (s->next_reopen_ms > now)
                    ? (int)((s->next_reopen_ms - now > 500ULL) ? 500ULL : (s->next_reopen_ms - now))
                    : 0;
                if (rem < timeout) timeout = rem;
            }
            if (has_rec) {
                uint64_t hub_reopen = rec_hub_next_reopen_ms();
                if (hub_reopen > 0) {
                    if (now == 0) now = now_ms();
                    int rem = (hub_reopen > now)
                        ? (int)((hub_reopen - now > 500ULL) ? 500ULL : (hub_reopen - now))
                        : 0;
                    if (rem < timeout) timeout = rem;
                }
            }
        } else {
            uint64_t now = now_ms();
            uint64_t rem = (deadline > now) ? (deadline - now) : 0ULL;
            if (rem > (uint64_t)AUTH_TIMEOUT_MS) rem = (uint64_t)AUTH_TIMEOUT_MS;
            timeout = (int)rem;
        }
        int pr = poll(pfds, 2, timeout);
        if (pr < 0) { if (errno == EINTR) continue; break; }
        if (!c->authorized && now_ms() >= deadline) break;

        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            while (read(c->efd, &tmp, sizeof(tmp)) > 0) {}
        }
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) break;

        if (pfds[0].revents & POLLOUT) {
            while (c->out_len > c->out_off) {
                ssize_t n = send(c->fd, c->out_buf + c->out_off, c->out_len - c->out_off,
                                 MSG_NOSIGNAL | MSG_DONTWAIT);
                if (n > 0) { c->out_off += (size_t)n; continue; }
                if (n < 0 && errno == EINTR) continue;
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
                alive = 0; break;
            }
            if (c->out_off == c->out_len) c->out_off = c->out_len = 0;
        }

        if (alive && (pfds[0].revents & POLLIN)) {
            for (;;) {
                if (c->hdr_got < PA_DESC_BYTES) {
                    ssize_t n = recv(c->fd, c->hdr + c->hdr_got, PA_DESC_BYTES - c->hdr_got, MSG_DONTWAIT);
                    if (n == 0) { alive = 0; break; }
                    if (n < 0) { if (errno == EAGAIN || errno == EWOULDBLOCK) break; alive = 0; break; }
                    c->hdr_got += (uint32_t)n;
                    if (c->hdr_got < PA_DESC_BYTES) break;
                    c->in_len = rd_be32(c->hdr + 0);
                    c->in_chan = rd_be32(c->hdr + 4);
                    c->in_off = (int64_t)(((uint64_t)rd_be32(c->hdr + 8) << 32) | rd_be32(c->hdr + 12));
                    c->in_flags = rd_be32(c->hdr + 16);
                    c->in_got = 0;
                    if (c->in_len > MAX_FRAME_LEN) { alive = 0; break; }
                    if (c->in_len > c->in_cap) {
                        uint8_t *nb = realloc(c->in_buf, c->in_len);
                        if (!nb) { alive = 0; break; }
                        c->in_buf = nb; c->in_cap = c->in_len;
                    }
                }
                if (c->in_got < c->in_len) {
                    ssize_t n = recv(c->fd, c->in_buf + c->in_got, c->in_len - c->in_got, MSG_DONTWAIT);
                    if (n == 0) { alive = 0; break; }
                    if (n < 0) { if (errno == EAGAIN || errno == EWOULDBLOCK) break; alive = 0; break; }
                    c->in_got += (uint32_t)n;
                    if (c->in_got < c->in_len) break;
                }
                int rc = (c->in_chan == PA_CHAN_CTRL) ? handle_cmd(c) : handle_pcm(c);
                c->hdr_got = 0;
                if (c->in_cap > 262144U) { free(c->in_buf); c->in_buf = NULL; c->in_cap = 0; }
                if (rc != 0) { alive = 0; break; }
            }
        }
        if (alive && c->authorized && service_streams(c) != 0) alive = 0;
    }

    for (int i = 0; i < MAX_CLIENT_STREAMS; i++) stream_destroy(&c->streams[i]);
    free(c->in_buf); c->in_buf = NULL; c->in_cap = 0;
    free(c->out_buf); c->out_buf = NULL; c->out_cap = 0;
    free(c->rec_tx_buf); c->rec_tx_buf = NULL; c->rec_tx_cap = 0;

    pthread_mutex_lock(&g_srv_lock);
    int fd = c->fd, efd = c->efd;
    c->fd = -1; c->efd = -1;
    c->in_use = 0;
    c->joinable = 1;
    pthread_mutex_unlock(&g_srv_lock);
    if (fd >= 0) close(fd);
    if (efd >= 0) close(efd);
    return NULL;
}

static void reap_finished_clients(void) {
    pthread_t to_join[MAX_CLIENTS];
    int nj = 0;
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (!g_clients[i].in_use && g_clients[i].joinable) {
            to_join[nj++] = g_clients[i].th;
            g_clients[i].joinable = 0;
        }
    }
    pthread_mutex_unlock(&g_srv_lock);
    for (int i = 0; i < nj; i++) pthread_join(to_join[i], NULL);
}

static void *accept_thread(void *arg) {
    (void)arg;
    while (__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        struct pollfd pfds[2] = {
            { .fd = g_listen_fd, .events = POLLIN },
            { .fd = g_accept_efd, .events = POLLIN },
        };
        int pr = poll(pfds, 2, -1);
        if (pr < 0) { if (errno == EINTR) continue; break; }
        if (pfds[1].revents & POLLIN) {
            uint64_t tmp;
            while (read(g_accept_efd, &tmp, sizeof(tmp)) > 0) {}
            if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) break;
        }
        if (!(pfds[0].revents & POLLIN)) continue;

        reap_finished_clients();
        int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) continue;
        int one = 1;
        setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (efd < 0) { close(cfd); continue; }

        pthread_mutex_lock(&g_srv_lock);
        struct pa_client *slot = NULL;
        if (g_running) {
            for (int i = 0; i < MAX_CLIENTS; i++) {
                if (!g_clients[i].in_use && !g_clients[i].joinable) { slot = &g_clients[i]; break; }
            }
        }
        if (slot) {
            memset(slot, 0, sizeof(*slot));
            __atomic_store_n(&slot->closing, 0, __ATOMIC_RELEASE);
            slot->in_use = 1;
            slot->idx = g_next_client_id++;
            slot->fd = cfd;
            slot->efd = efd;
            slot->seen_mic_state = __atomic_load_n(&g_mic_state, __ATOMIC_ACQUIRE);
            if (pthread_create(&slot->th, NULL, client_thread, slot) != 0) {
                slot->in_use = 0;
                slot->fd = slot->efd = -1;
                slot = NULL;
            }
        }
        pthread_mutex_unlock(&g_srv_lock);
        if (!slot) { close(efd); close(cfd); }
    }
    return NULL;
}

static int init_cookie(const char *path) {
    int ufd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (ufd < 0) return -1;
    size_t got = 0;
    while (got < sizeof(g_cookie)) {
        ssize_t n = read(ufd, g_cookie + got, sizeof(g_cookie) - got);
        if (n <= 0) { if (errno == EINTR) continue; close(ufd); return -1; }
        got += (size_t)n;
    }
    close(ufd);
    memcpy(&g_server_cookie, g_cookie, 4);

    unlink(path);
    int cfd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (cfd < 0) return -1;
    fchmod(cfd, 0600);
    size_t put = 0;
    while (put < sizeof(g_cookie)) {
        ssize_t n = write(cfd, g_cookie + put, sizeof(g_cookie) - put);
        if (n <= 0) { if (errno == EINTR) continue; close(cfd); unlink(path); return -1; }
        put += (size_t)n;
    }
    close(cfd);
    return 0;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PulseServer_nativeStart(JNIEnv *env, jclass cls, jstring jCookiePath) {
    if (!jCookiePath) return 0;
    const char *path = (*env)->GetStringUTFChars(env, jCookiePath, NULL);
    if (!path) return 0;

    pthread_mutex_lock(&g_srv_lock);
    if (!g_jvm) {
        JavaVM *jvm = NULL;
        if ((*env)->GetJavaVM(env, &jvm) == JNI_OK && jvm) {
            __atomic_store_n(&g_jvm, jvm, __ATOMIC_RELEASE);
        }
    }
    if (!g_cls && cls) {
        jclass gref = (jclass)(*env)->NewGlobalRef(env, cls);
        if (gref) __atomic_store_n(&g_cls, gref, __ATOMIC_RELEASE);
    }
    if (g_cls && !g_mid_active_streams) {
        jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "onNativeActiveStreamsChanged", "(Z)V");
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (mid) __atomic_store_n(&g_mid_active_streams, mid, __ATOMIC_RELEASE);
    }
    if (g_cls && !g_mid_active_record_streams) {
        jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "onNativeActiveRecordStreamsChanged", "(Z)V");
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (mid) __atomic_store_n(&g_mid_active_record_streams, mid, __ATOMIC_RELEASE);
    }
    if (g_running) {
        int p = g_port;
        pthread_mutex_unlock(&g_srv_lock);
        (*env)->ReleaseStringUTFChars(env, jCookiePath, path);
        return p;
    }
    size_t plen = strlen(path);
    if (plen == 0 || plen >= sizeof(g_cookie_path) || init_cookie(path) != 0) {
        pthread_mutex_unlock(&g_srv_lock);
        (*env)->ReleaseStringUTFChars(env, jCookiePath, path);
        return 0;
    }
    memcpy(g_cookie_path, path, plen + 1);
    (*env)->ReleaseStringUTFChars(env, jCookiePath, path);

    int lfd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = 0;
    socklen_t slen = sizeof(sa);
    int one = 1;
    if (lfd < 0 || efd < 0 ||
        setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0 ||
        bind(lfd, (struct sockaddr *)&sa, sizeof(sa)) != 0 ||
        listen(lfd, 16) != 0 ||
        getsockname(lfd, (struct sockaddr *)&sa, &slen) != 0) {
        if (lfd >= 0) close(lfd);
        if (efd >= 0) close(efd);
        unlink(g_cookie_path);
        pthread_mutex_unlock(&g_srv_lock);
        return 0;
    }

    g_listen_fd = lfd;
    g_accept_efd = efd;
    g_port = (int)ntohs(sa.sin_port);
    __atomic_store_n(&g_sink_state, PA_VOL_STATE_PACK(PA_VOL_NORM, 0), __ATOMIC_RELEASE);
    __atomic_store_n(&g_sink_gain_q16, 65536, __ATOMIC_RELEASE);
    __atomic_store_n(&g_source_state, PA_VOL_STATE_PACK(PA_VOL_NORM, 0), __ATOMIC_RELEASE);
    __atomic_store_n(&g_host_gain_q16, 65536, __ATOMIC_RELEASE);
    __atomic_store_n(&g_global_streams, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_global_record_streams, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_active_record_streams, 0, __ATOMIC_RELEASE);
    pthread_mutex_lock(&g_active_lock);
    g_active_streams = 0;
    g_notified_active = 0;
    g_notify_in_flight = 0;
    pthread_mutex_unlock(&g_active_lock);
    pthread_mutex_lock(&g_active_rec_lock);
    g_notified_rec_active = 0;
    g_rec_notify_in_flight = 0;
    pthread_mutex_unlock(&g_active_rec_lock);
    rec_hub_reset();
    __atomic_store_n(&g_running, 1, __ATOMIC_RELEASE);
    if (pthread_create(&g_accept_th, NULL, accept_thread, NULL) != 0) {
        __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
        close(lfd); close(efd);
        g_listen_fd = g_accept_efd = -1; g_port = 0;
        unlink(g_cookie_path);
        pthread_mutex_unlock(&g_srv_lock);
        return 0;
    }
    int port = g_port;
    pthread_mutex_unlock(&g_srv_lock);
    LOGI("PulseAudio TCP bridge listening on 127.0.0.1:%d (proto v%u)", port, PA_PROTO_VER);
    return port;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PulseServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_srv_lock);
    if (!g_running) { pthread_mutex_unlock(&g_srv_lock); return; }
    __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
    wake_fd(g_accept_efd);
    pthread_t ath = g_accept_th;
    pthread_mutex_unlock(&g_srv_lock);

    pthread_join(ath, NULL);

    pthread_t to_join[MAX_CLIENTS];
    int nj = 0;
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (g_clients[i].in_use || g_clients[i].joinable) {
            __atomic_store_n(&g_clients[i].closing, 1, __ATOMIC_RELEASE);
            if (g_clients[i].fd >= 0) shutdown(g_clients[i].fd, SHUT_RDWR);
            wake_fd(g_clients[i].efd);
            to_join[nj++] = g_clients[i].th;
            g_clients[i].joinable = 0;
        }
    }
    int lfd = g_listen_fd, efd = g_accept_efd;
    g_listen_fd = g_accept_efd = -1;
    g_port = 0;
    pthread_mutex_unlock(&g_srv_lock);

    for (int i = 0; i < nj; i++) pthread_join(to_join[i], NULL);
    pthread_mutex_lock(&g_srv_lock);
    for (int i = 0; i < MAX_CLIENTS; i++) g_clients[i].joinable = 0;
    if (g_cookie_path[0]) { unlink(g_cookie_path); g_cookie_path[0] = '\0'; }
    pthread_mutex_unlock(&g_srv_lock);
    if (lfd >= 0) close(lfd);
    if (efd >= 0) close(efd);
    LOGI("PulseAudio TCP bridge stopped");
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PulseServer_nativeSetHostGain(JNIEnv *env, jclass cls, jfloat gain) {
    (void)env; (void)cls;
    float g = gain;
    if (!(g == g) || g < 0.0f) g = 0.0f;
    else if (g > 1.0f) g = 1.0f;
    int32_t q16 = (int32_t)(g * 65536.0f + 0.5f);
    if (q16 < 0) q16 = 0;
    else if (q16 > 65536) q16 = 65536;
    __atomic_store_n(&g_host_gain_q16, q16, __ATOMIC_RELEASE);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PulseServer_nativeSetMicEnabled(JNIEnv *env, jclass cls, jboolean enabled) {
    (void)env; (void)cls;
    int want = enabled ? 1 : 0;
    if (pa_mic_state_set_enabled(want)) {
        wake_all_clients();
        LOGI("PulseAudio microphone capture %s", want ? "enabled" : "disabled");
    }
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PulseServer_nativeSetMicPreset(JNIEnv *env, jclass cls, jint preset) {
    (void)env; (void)cls;
    int p = (int)preset;
    if (p < PA_MIC_PRESET_VOICE_COMM || p > PA_MIC_PRESET_UNPROCESSED) {
        p = PA_MIC_PRESET_VOICE_COMM;
    }
    if (pa_mic_preset_set(p)) {
        wake_all_clients();
        LOGI("PulseAudio microphone input preset set to %d", p);
    }
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_PulseServer_nativeHasActiveRecordStreams(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return __atomic_load_n(&g_active_record_streams, __ATOMIC_ACQUIRE) > 0 ? JNI_TRUE : JNI_FALSE;
}
