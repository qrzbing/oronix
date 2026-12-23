/*
 * Pure-C virtual gamepad evdev daemon & JNI bridge (libgpbridge.so).
 *
 * Completely decoupled from wlbridge. Runs a single worker thread over poll()
 * multiplexing:
 *   - eventfd wakeup driven by a mutex-guarded FIFO command ring (UI thread
 *     never blocks on socket I/O for input events or focus/rumble-stop calls)
 *   - per-instance ctl SOCK_SEQPACKET listen sockets (<vinputDir>/ctl)
 *   - per-instance per-slot e<N> SOCK_SEQPACKET listen sockets (<vinputDir>/e<N>)
 *   - all connected client data & control SOCK_SEQPACKET sockets (non-blocking)
 *
 * Implements the frozen wire contract in lkernel/include/lk_vinput_proto.h, full Linux sysfs /
 * udev / inotify node lifecycle, EVIOC* RPC handling, strict write(EV_FF) -> ctl
 * linearizability per client cookie, multi-instance focus isolation, Neutralize,
 * POLLHUP auto-ungrab & rumble stop, and anti-stuck-rumble watchdog.
 *
 * Compile with -DGPBRIDGE_HOST_TEST for native Linux x86_64 host unit tests.
 */
#define _GNU_SOURCE
#include "lk_vinput_proto.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifdef GPBRIDGE_HOST_TEST
#define LOGI(...) ((void)0)
#define LOGW(...) ((void)0)
#define GP_API
typedef void *gp_jni_env_t;
#else
#include <android/log.h>
#include <jni.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OronixGP", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "OronixGP", __VA_ARGS__)
#define GP_API static
typedef JNIEnv *gp_jni_env_t;
#endif

/* ---- Capacity & protocol sizing constants ---- */
#define GP_MAX_INSTANCES       8
#define GP_MAX_DATA_CLIENTS    128
#define GP_MAX_CTL_CLIENTS     64
#define GP_CMD_RING_CAP        2048
#define GP_CMD_CTRL_RESERVE    128
#define GP_MAX_FRAME_EVENTS     32
#define GP_DEFAULT_WATCHDOG_MS  5000ULL
#define GP_MAX_DATA_RX_PER_POLL 64
#define GP_MAX_CTL_RX_PER_POLL  64
#define GP_MAX_LINEARIZE_RX     256

#define GP_EV_BYTES            8U   /* covers 0..GP_EV_MAX (0x1f), LP64 long-aligned */
#define GP_KEY_BYTES           96U  /* covers 0..GP_KEY_MAX (0x2ff), 12 * 8B */
#define GP_ABS_BYTES           8U   /* covers 0..GP_ABS_MAX (0x3f), 1 * 8B */
#define GP_FF_BYTES            16U  /* covers 0..GP_FF_MAX (0x7f), 2 * 8B */
#define GP_PROP_BYTES          8U
#define GP_ABS_COUNT           (GP_ABS_MAX + 1U)

#define GP_CAPS_RUMBLE         1

/* ---- Data structures ---- */

struct gp_ff_slot {
    int      in_use;
    int      playing;
    int      owner_inst_idx;
    uint64_t owner_cookie;
    uint16_t strong_mag;
    uint16_t weak_mag;
    uint16_t replay_length;
    uint16_t replay_delay;
    uint64_t started_ms;
    uint64_t last_touch_ms;
    uint64_t expire_ms;
};

struct gp_device {
    int                     active;
    int32_t                 android_dev_id;
    int32_t                 caps;
    int32_t                 flat_x;
    int32_t                 flat_y;
    char                    name[128];
    char                    phys[64];
    char                    uniq[64];
    uint8_t                 evbit[GP_EV_BYTES];
    uint8_t                 keybit[GP_KEY_BYTES];
    uint8_t                 absbit[GP_ABS_BYTES];
    uint8_t                 ffbit[GP_FF_BYTES];
    struct gp_input_absinfo absinfo[GP_ABS_COUNT];
    struct gp_ff_slot       effects[GP_MAX_EFFECTS];
    int                     active_rumble_playing;
    uint16_t                active_strong;
    uint16_t                active_weak;
};

struct gp_data_client {
    int      active;
    int      fd;
    int      inst_idx;
    int      slot;
    int      writable;
    int      has_cookie;
    uint64_t cookie;
    int      clock_id;
    int      dropped;
    int      grabbing;
    int      revoked;
};

struct gp_ctl_client {
    int active;
    int fd;
    int inst_idx;
};

struct gp_instance {
    int     active;
    char    inst_id[64];
    char    vinput_dir[256];
    int     ctl_listen_fd;
    int     slot_listen_fd[GP_MAX_DEVICES];
    struct gp_data_client *grab_client[GP_MAX_DEVICES];
    uint16_t ff_gain[GP_MAX_DEVICES];
    uint8_t key_state[GP_MAX_DEVICES][GP_KEY_BYTES];
    int32_t abs_val[GP_MAX_DEVICES][GP_ABS_COUNT];
};

enum gp_cmd_type {
    CMD_REGISTER_INST = 1,
    CMD_UNREGISTER_INST,
    CMD_SET_FOCUS,
    CMD_ADD_DEV,
    CMD_REMOVE_DEV,
    CMD_SEND_BUTTON,
    CMD_SEND_AXIS,
    CMD_SEND_SYNC,
    CMD_SEND_FRAME,
    CMD_NEUTRALIZE_SLOT,
    CMD_STOP_ALL_RUMBLE,
    CMD_SYNC_BARRIER,
#ifdef GPBRIDGE_HOST_TEST
    CMD_TEST_PAUSE,
#endif
};

struct gp_sync_waiter {
    pthread_mutex_t mu;
    pthread_cond_t  cv;
    int             done;
    int             result;
};

struct gp_frame_ev {
    uint16_t type;
    uint16_t code;
    int32_t  value;
};

struct gp_cmd {
    enum gp_cmd_type       type;
    struct gp_sync_waiter *waiter;
    int32_t                slot;
    int32_t                iarg1;
    int32_t                iarg2;
    int32_t                iarg3;
    int32_t                iarg4;
    char                   str1[64];
    char                   str2[256];
    int32_t                frame_count;
    struct gp_frame_ev     frame[GP_MAX_FRAME_EVENTS];
};

/* ---- Global daemon state ---- */

static pthread_mutex_t g_life_lock = PTHREAD_MUTEX_INITIALIZER;
static int             g_running = 0;
static int             g_worker_started = 0;
static int             g_wake_efd = -1;
static pthread_t       g_worker_th;

static pthread_mutex_t g_q_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_q_space_cv = PTHREAD_COND_INITIALIZER;
static struct gp_cmd   g_cmd_ring[GP_CMD_RING_CAP];
static uint32_t        g_q_head = 0;
static uint32_t        g_q_tail = 0;
static uint32_t        g_q_count = 0;
static int             g_input_ring_overflow = 0;

/* Worker-thread-owned state (never mutated directly from UI thread while running) */
static struct gp_device      g_slots[GP_MAX_DEVICES];
static struct gp_instance    g_insts[GP_MAX_INSTANCES];
static struct gp_data_client g_data_clients[GP_MAX_DATA_CLIENTS];
static struct gp_ctl_client  g_ctl_clients[GP_MAX_CTL_CLIENTS];
static char                  g_focused_inst_id[64];
static uint64_t              g_watchdog_ms = GP_DEFAULT_WATCHDOG_MS;

#ifdef GPBRIDGE_HOST_TEST
typedef void (*gp_rumble_cb_t)(int slot, int strong_mag, int weak_mag, int duration_ms, void *ud);
static pthread_mutex_t g_cb_lock = PTHREAD_MUTEX_INITIALIZER;
static gp_rumble_cb_t  g_rumble_cb = NULL;
static void           *g_rumble_ud = NULL;
static pthread_mutex_t g_pause_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_pause_cv = PTHREAD_COND_INITIALIZER;
static int             g_pause_req = 0;
static int             g_worker_paused = 0;

void gp_test_set_rumble_cb(gp_rumble_cb_t cb, void *ud) {
    pthread_mutex_lock(&g_cb_lock);
    g_rumble_cb = cb;
    g_rumble_ud = ud;
    pthread_mutex_unlock(&g_cb_lock);
}

void gp_test_set_watchdog_ms(uint64_t ms) {
    __atomic_store_n(&g_watchdog_ms, ms > 0 ? ms : GP_DEFAULT_WATCHDOG_MS, __ATOMIC_RELEASE);
}
#else
static JavaVM   *g_jvm = NULL;
static jclass    g_cls = NULL;
static jmethodID g_mid_rumble = NULL;
#endif

/* ---- Time & bit helpers ---- */

static uint64_t gp_now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) == 0) {
        uint64_t ms = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
        return ms ? ms : 1ULL;
    }
    return 1ULL;
}

static void gp_fill_timestamp(struct gp_input_event *ev, int clock_id) {
    struct timespec ts;
    if (clock_gettime(clock_id, &ts) != 0) {
        clock_gettime(CLOCK_MONOTONIC, &ts);
    }
    ev->tv_sec = (int64_t)ts.tv_sec;
    ev->tv_usec = (int64_t)(ts.tv_nsec / 1000L);
}

static void wake_worker(void) {
    int efd = __atomic_load_n(&g_wake_efd, __ATOMIC_ACQUIRE);
    if (efd < 0) return;
    uint64_t one = 1;
    ssize_t r;
    do {
        r = write(efd, &one, sizeof(one));
    } while (r < 0 && errno == EINTR);
}

static inline void set_bit(uint8_t *bits, size_t max_bytes, uint32_t bit) {
    size_t idx = (size_t)(bit >> 3U);
    if (idx < max_bytes) {
        bits[idx] |= (uint8_t)(1U << (bit & 7U));
    }
}

static inline void clear_bit(uint8_t *bits, size_t max_bytes, uint32_t bit) {
    size_t idx = (size_t)(bit >> 3U);
    if (idx < max_bytes) {
        bits[idx] &= (uint8_t)~(1U << (bit & 7U));
    }
}

static inline int test_bit(const uint8_t *bits, size_t max_bytes, uint32_t bit) {
    size_t idx = (size_t)(bit >> 3U);
    if (idx >= max_bytes) return 0;
    return (bits[idx] & (uint8_t)(1U << (bit & 7U))) != 0;
}

static uint16_t apply_ff_gain(uint16_t mag, uint16_t gain) {
    if (mag == 0 || gain == 0) return 0;
    uint32_t scaled = ((uint32_t)mag * (uint32_t)gain + 32767U) / 65535U;
    if (scaled == 0) scaled = 1;
    if (scaled > 65535U) scaled = 65535U;
    return (uint16_t)scaled;
}

/* Formats a little-endian bitmap byte array in exact Linux sysfs LP64 hex format. */
static void format_sysfs_bitmap(const uint8_t *bits, size_t nbytes, char *out, size_t out_sz) {
    size_t nwords = nbytes / 8U;
    if (nwords == 0 || out_sz < 4) {
        if (out_sz >= 2) { out[0] = '0'; out[1] = '\0'; }
        return;
    }
    uint64_t words[16];
    if (nwords > 16) nwords = 16;
    int highest = -1;
    for (size_t w = 0; w < nwords; w++) {
        uint64_t v = 0;
        for (size_t b = 0; b < 8U; b++) {
            v |= ((uint64_t)bits[w * 8U + b]) << (b * 8U);
        }
        words[w] = v;
        if (v != 0) highest = (int)w;
    }
    if (highest < 0) {
        snprintf(out, out_sz, "0");
        return;
    }
    size_t pos = 0;
    for (int w = highest; w >= 0; w--) {
        int n;
        if (w == highest) {
            n = snprintf(out + pos, out_sz - pos, "%llx", (unsigned long long)words[w]);
        } else {
            n = snprintf(out + pos, out_sz - pos, " %llx", (unsigned long long)words[w]);
        }
        if (n < 0 || (size_t)n >= out_sz - pos) break;
        pos += (size_t)n;
    }
}

/* ---- Safe path & filesystem helpers ---- */

static int join_path2(char *dst, size_t sz, const char *a, const char *b) {
    size_t la = strlen(a);
    size_t lb = strlen(b);
    if (la + 1 + lb + 1 > sz) return -1;
    memcpy(dst, a, la);
    dst[la] = '/';
    memcpy(dst + la + 1, b, lb + 1);
    return 0;
}

static int join_path3(char *dst, size_t sz, const char *a, const char *b, const char *c) {
    size_t la = strlen(a), lb = strlen(b), lc = strlen(c);
    if (la + 1 + lb + 1 + lc + 1 > sz) return -1;
    memcpy(dst, a, la);
    dst[la] = '/';
    memcpy(dst + la + 1, b, lb);
    dst[la + 1 + lb] = '/';
    memcpy(dst + la + 1 + lb + 1, c, lc + 1);
    return 0;
}

static int ensure_dir(const char *path, mode_t mode) {
    if (mkdir(path, mode) == 0) return 0;
    if (errno == EEXIST) {
        struct stat st;
        if (stat(path, &st) == 0 && S_ISDIR(st.st_mode)) return 0;
    }
    return -1;
}

static int write_text_file(const char *path, const char *content, mode_t mode) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (fd < 0) return -1;
    size_t len = strlen(content);
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, content + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return -1;
        }
        off += (size_t)n;
    }
    close(fd);
    return 0;
}

static int create_symlink_force(const char *target, const char *linkpath) {
    unlink(linkpath);
    return symlink(target, linkpath);
}

static int bind_seqpacket_socket(const char *sock_path, int backlog) {
    struct sockaddr_un un;
    size_t plen = strlen(sock_path);
    if (plen == 0 || plen >= sizeof(un.sun_path)) {
        LOGW("socket path too long: %s", sock_path);
        return -1;
    }
    unlink(sock_path);
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    memcpy(un.sun_path, sock_path, plen + 1);
    socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + plen + 1);
    if (bind(fd, (struct sockaddr *)&un, slen) != 0 || listen(fd, backlog) != 0) {
        LOGW("bind/listen(%s) failed: %s", sock_path, strerror(errno));
        close(fd);
        unlink(sock_path);
        return -1;
    }
    chmod(sock_path, 0660);
    return fd;
}

static void sanitize_device_name(const char *raw, char *out, size_t out_sz) {
    if (!raw || !raw[0]) {
        snprintf(out, out_sz, "Oronix Virtual Gamepad");
        return;
    }
    size_t j = 0;
    for (size_t i = 0; raw[i] != '\0' && j + 1 < out_sz; i++) {
        unsigned char ch = (unsigned char)raw[i];
        if (ch == '\r' || ch == '\n' || ch == '"') {
            out[j++] = ' ';
        } else if (ch >= 0x20U) {
            out[j++] = (char)ch;
        }
    }
    out[j] = '\0';
    if (j == 0) {
        snprintf(out, out_sz, "Oronix Virtual Gamepad");
    }
}

/* ---- Rumble emission & anti-stuck-rumble engine ---- */

static void emit_rumble_upcall(int slot, int strong_mag, int weak_mag, int duration_ms, gp_jni_env_t env) {
#ifdef GPBRIDGE_HOST_TEST
    (void)env;
    pthread_mutex_lock(&g_cb_lock);
    gp_rumble_cb_t cb = g_rumble_cb;
    void *ud = g_rumble_ud;
    pthread_mutex_unlock(&g_cb_lock);
    if (cb) {
        cb(slot, strong_mag, weak_mag, duration_ms, ud);
    }
#else
    if (!env || !g_cls || !g_mid_rumble) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_mid_rumble,
                                 (jint)slot, (jint)strong_mag, (jint)weak_mag, (jint)duration_ms);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
#endif
}

static int find_focused_instance_idx(void) {
    if (!g_focused_inst_id[0]) return -1;
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (g_insts[i].active && strcmp(g_insts[i].inst_id, g_focused_inst_id) == 0) {
            return i;
        }
    }
    return -1;
}

static void recompute_slot_rumble(int slot, int force_emit, gp_jni_env_t env) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_device *dev = &g_slots[slot];
    if (!dev->active) {
        if (dev->active_rumble_playing) {
            dev->active_rumble_playing = 0;
            dev->active_strong = 0;
            dev->active_weak = 0;
            emit_rumble_upcall(slot, 0, 0, 0, env);
        }
        return;
    }

    int focused_idx = find_focused_instance_idx();
    uint64_t now = gp_now_ms();
    uint64_t wd_ms = __atomic_load_n(&g_watchdog_ms, __ATOMIC_ACQUIRE);
    uint16_t max_strong = 0;
    uint16_t max_weak = 0;
    uint64_t max_rem_ms = 0;
    int any_playing = 0;

    if (focused_idx >= 0 && (dev->caps & GP_CAPS_RUMBLE)) {
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            struct gp_ff_slot *ef = &dev->effects[i];
            if (!ef->in_use || !ef->playing) continue;
            if (ef->owner_inst_idx != focused_idx) continue;
            if (now >= ef->expire_ms) {
                ef->playing = 0;
                continue;
            }
            any_playing = 1;
            if (ef->strong_mag > max_strong) max_strong = ef->strong_mag;
            if (ef->weak_mag > max_weak) max_weak = ef->weak_mag;
            uint64_t rem = ef->expire_ms - now;
            if (rem > wd_ms) rem = wd_ms;
            if (rem > max_rem_ms) max_rem_ms = rem;
        }
    }

    uint16_t inst_gain = (focused_idx >= 0) ? g_insts[focused_idx].ff_gain[slot] : 0xFFFFU;
    uint16_t out_strong = any_playing ? apply_ff_gain(max_strong, inst_gain) : 0;
    uint16_t out_weak = any_playing ? apply_ff_gain(max_weak, inst_gain) : 0;

    if (!any_playing || (out_strong == 0 && out_weak == 0)) {
        if (dev->active_rumble_playing) {
            dev->active_rumble_playing = 0;
            dev->active_strong = 0;
            dev->active_weak = 0;
            emit_rumble_upcall(slot, 0, 0, 0, env);
        }
        return;
    }

    if (force_emit || !dev->active_rumble_playing ||
        dev->active_strong != out_strong || dev->active_weak != out_weak) {
        dev->active_rumble_playing = 1;
        dev->active_strong = out_strong;
        dev->active_weak = out_weak;
        int dur = (max_rem_ms == 0) ? 1 : (int)max_rem_ms;
        emit_rumble_upcall(slot, (int)out_strong, (int)out_weak, dur, env);
    }
}

static void stop_instance_rumble(int inst_idx, gp_jni_env_t env) {
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        struct gp_device *dev = &g_slots[s];
        if (!dev->active) continue;
        int changed = 0;
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            if (dev->effects[i].in_use && dev->effects[i].playing &&
                dev->effects[i].owner_inst_idx == inst_idx) {
                dev->effects[i].playing = 0;
                changed = 1;
            }
        }
        if (changed || dev->active_rumble_playing) {
            recompute_slot_rumble(s, 0, env);
        }
    }
}

static void erase_instance_effects(int inst_idx, gp_jni_env_t env) {
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        struct gp_device *dev = &g_slots[s];
        if (!dev->active) continue;
        int changed = 0;
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            if (dev->effects[i].in_use && dev->effects[i].owner_inst_idx == inst_idx) {
                memset(&dev->effects[i], 0, sizeof(dev->effects[i]));
                changed = 1;
            }
        }
        if (changed) {
            recompute_slot_rumble(s, 0, env);
        }
    }
}

/* ---- Data client management & SOCK_SEQPACKET delivery ---- */

static void cleanup_data_client(struct gp_data_client *c, gp_jni_env_t env) {
    if (!c || !c->active) return;
    int inst_idx = c->inst_idx;
    int slot = c->slot;
    uint64_t cookie = c->cookie;
    int was_writable = c->writable;

    if (inst_idx >= 0 && inst_idx < GP_MAX_INSTANCES &&
        slot >= 0 && slot < GP_MAX_DEVICES &&
        g_insts[inst_idx].grab_client[slot] == c) {
        g_insts[inst_idx].grab_client[slot] = NULL;
    }

    if (c->fd >= 0) {
        close(c->fd);
        c->fd = -1;
    }
    c->active = 0;
    c->grabbing = 0;
    c->writable = 0;

    int changed = 0;
    if (was_writable &&
        inst_idx >= 0 && inst_idx < GP_MAX_INSTANCES && g_insts[inst_idx].active &&
        slot >= 0 && slot < GP_MAX_DEVICES) {
        int has_other_writable = 0;
        for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
            if (g_data_clients[i].active &&
                g_data_clients[i].inst_idx == inst_idx &&
                g_data_clients[i].slot == slot &&
                g_data_clients[i].writable) {
                has_other_writable = 1;
                break;
            }
        }
        if (!has_other_writable && g_insts[inst_idx].ff_gain[slot] != 0xFFFFU) {
            g_insts[inst_idx].ff_gain[slot] = 0xFFFFU;
            changed = 1;
        }
    }

    if (slot >= 0 && slot < GP_MAX_DEVICES && g_slots[slot].active) {
        struct gp_device *dev = &g_slots[slot];
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            if (dev->effects[i].in_use &&
                dev->effects[i].owner_inst_idx == inst_idx &&
                dev->effects[i].owner_cookie == cookie) {
                memset(&dev->effects[i], 0, sizeof(dev->effects[i]));
                changed = 1;
            }
        }
        if (changed) {
            recompute_slot_rumble(slot, 0, env);
        }
    }
}

static int parse_client_abstract_addr(const struct sockaddr_un *peer, socklen_t peer_len,
                                      uint64_t *cookie_out, int *writable_out, int *has_cookie_out) {
    *cookie_out = 0;
    *writable_out = 0;
    *has_cookie_out = 0;

    size_t hdr = offsetof(struct sockaddr_un, sun_path);
    if ((size_t)peer_len <= hdr + 1 + GP_ADDR_PREFIX_LEN) return 0;
    if (peer->sun_family != AF_UNIX || peer->sun_path[0] != '\0') return 0;

    size_t slen = (size_t)peer_len - hdr - 1;
    if (slen > GP_ADDR_MAX_LEN) slen = GP_ADDR_MAX_LEN;
    char buf[GP_ADDR_MAX_LEN + 1];
    memcpy(buf, peer->sun_path + 1, slen);
    buf[slen] = '\0';
    while (slen > 0 && buf[slen - 1] == '\0') slen--;

    if (strncmp(buf, GP_ADDR_PREFIX, GP_ADDR_PREFIX_LEN) != 0) return 0;
    const char *p = buf + GP_ADDR_PREFIX_LEN;
    if (*p != 'e' && *p != 'h') return 0;
    p++;
    if (!isdigit((unsigned char)*p)) return 0;
    while (isdigit((unsigned char)*p)) p++;
    int writable = 0;
    if (*p == 'w') {
        writable = 1;
    } else if (*p == 'r') {
        writable = 0;
    } else {
        return 0;
    }
    p++;
    if (*p != ':') return 0;
    p++;

    uint64_t cookie = 0;
    int digits = 0;
    while (*p) {
        unsigned int d;
        if (*p >= '0' && *p <= '9') d = (unsigned int)(*p - '0');
        else if (*p >= 'a' && *p <= 'f') d = (unsigned int)(*p - 'a' + 10);
        else if (*p >= 'A' && *p <= 'F') d = (unsigned int)(*p - 'A' + 10);
        else return 0;
        cookie = (cookie << 4) | d;
        digits++;
        p++;
    }
    if (digits == 0 || digits > 16) return 0;
    *cookie_out = cookie;
    *writable_out = writable;
    *has_cookie_out = 1;
    return 1;
}

static void accept_pending_slot_clients(int inst_idx, int slot) {
    if (inst_idx < 0 || inst_idx >= GP_MAX_INSTANCES ||
        slot < 0 || slot >= GP_MAX_DEVICES) return;
    int lfd = g_insts[inst_idx].slot_listen_fd[slot];
    if (lfd < 0) return;

    for (;;) {
        struct sockaddr_un peer;
        socklen_t peer_len = sizeof(peer);
        memset(&peer, 0, sizeof(peer));
        int cfd = accept4(lfd, (struct sockaddr *)&peer, &peer_len, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            break;
        }
        struct gp_data_client *c = NULL;
        for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
            if (!g_data_clients[i].active) {
                c = &g_data_clients[i];
                break;
            }
        }
        if (!c) {
            close(cfd);
            continue;
        }
        memset(c, 0, sizeof(*c));
        c->active = 1;
        c->fd = cfd;
        c->inst_idx = inst_idx;
        c->slot = slot;
        c->clock_id = CLOCK_REALTIME;
        parse_client_abstract_addr(&peer, peer_len, &c->cookie, &c->writable, &c->has_cookie);
    }
}

static struct gp_data_client *find_data_client_by_cookie(int inst_idx, int slot, uint64_t cookie) {
    if (cookie == 0) return NULL;
    for (int pass = 0; pass < 2; pass++) {
        for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
            struct gp_data_client *c = &g_data_clients[i];
            if (c->active && c->inst_idx == inst_idx && c->slot == slot &&
                c->has_cookie && c->cookie == cookie) {
                return c;
            }
        }
        if (pass == 0) {
            accept_pending_slot_clients(inst_idx, slot);
        }
    }
    return NULL;
}

static void send_event_to_client(struct gp_data_client *c, uint16_t type, uint16_t code,
                                 int32_t value, gp_jni_env_t env) {
    if (!c || !c->active || c->fd < 0) return;

    struct gp_input_event ev;
    if (c->dropped) {
        gp_fill_timestamp(&ev, c->clock_id);
        ev.type = GP_EV_SYN;
        ev.code = GP_SYN_DROPPED;
        ev.value = 0;
        ssize_t r = send(c->fd, &ev, sizeof(ev), MSG_NOSIGNAL | MSG_DONTWAIT);
        if (r == (ssize_t)sizeof(ev)) {
            c->dropped = 0;
        } else if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
            return;
        } else {
            cleanup_data_client(c, env);
            return;
        }
    }

    gp_fill_timestamp(&ev, c->clock_id);
    ev.type = type;
    ev.code = code;
    ev.value = value;
    ssize_t n = send(c->fd, &ev, sizeof(ev), MSG_NOSIGNAL | MSG_DONTWAIT);
    if (n == (ssize_t)sizeof(ev)) {
        return;
    }
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        c->dropped = 1;
        return;
    }
    if (n < 0 && errno == EINTR) {
        c->dropped = 1;
        return;
    }
    cleanup_data_client(c, env);
}

static void broadcast_event_to_instance(int inst_idx, int slot, uint16_t type, uint16_t code,
                                        int32_t value, gp_jni_env_t env) {
    if (inst_idx < 0 || inst_idx >= GP_MAX_INSTANCES ||
        slot < 0 || slot >= GP_MAX_DEVICES) return;
    if (!g_insts[inst_idx].active || !g_slots[slot].active) return;

    struct gp_data_client *grab = g_insts[inst_idx].grab_client[slot];
    if (grab && grab->active) {
        send_event_to_client(grab, type, code, value, env);
        return;
    }
    for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
        struct gp_data_client *c = &g_data_clients[i];
        if (c->active && c->inst_idx == inst_idx && c->slot == slot) {
            send_event_to_client(c, type, code, value, env);
        }
    }
}

static void mark_all_focused_clients_dropped(void) {
    int fi = find_focused_instance_idx();
    if (fi < 0) return;
    for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
        struct gp_data_client *c = &g_data_clients[i];
        if (c->active && c->inst_idx == fi) {
            c->dropped = 1;
        }
    }
}

/* ---- Neutralize (anti-stuck keys/axes + stop rumble) ---- */

static void neutralize_instance_slot(int inst_idx, int slot, gp_jni_env_t env) {
    if (inst_idx < 0 || inst_idx >= GP_MAX_INSTANCES ||
        slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_instance *inst = &g_insts[inst_idx];
    if (!inst->active || !g_slots[slot].active) return;

    int emitted = 0;
    for (uint32_t code = 0; code <= GP_KEY_MAX; code++) {
        if (test_bit(inst->key_state[slot], GP_KEY_BYTES, code)) {
            clear_bit(inst->key_state[slot], GP_KEY_BYTES, code);
            broadcast_event_to_instance(inst_idx, slot, GP_EV_KEY, (uint16_t)code, 0, env);
            emitted = 1;
        }
    }
    for (uint32_t axis = 0; axis < GP_ABS_COUNT; axis++) {
        if (inst->abs_val[slot][axis] != 0) {
            inst->abs_val[slot][axis] = 0;
            broadcast_event_to_instance(inst_idx, slot, GP_EV_ABS, (uint16_t)axis, 0, env);
            emitted = 1;
        }
    }
    if (emitted) {
        broadcast_event_to_instance(inst_idx, slot, GP_EV_SYN, GP_SYN_REPORT, 0, env);
    }
}

static void neutralize_instance_all(int inst_idx, gp_jni_env_t env) {
    if (inst_idx < 0 || inst_idx >= GP_MAX_INSTANCES || !g_insts[inst_idx].active) return;
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (g_slots[s].active) {
            neutralize_instance_slot(inst_idx, s, env);
        }
    }
    stop_instance_rumble(inst_idx, env);
}

/* ---- Client data socket RX: write(EV_FF) ---- */

static void apply_ff_event(struct gp_data_client *c, const struct gp_input_event *ev, gp_jni_env_t env) {
    if (!c->writable) return;
    if (ev->type != GP_EV_FF) return;
    int slot = c->slot;
    if (slot < 0 || slot >= GP_MAX_DEVICES || !g_slots[slot].active) return;
    struct gp_device *dev = &g_slots[slot];
    if (!(dev->caps & GP_CAPS_RUMBLE)) return;

    if (ev->code == GP_FF_GAIN) {
        int32_t v = ev->value;
        if (v < 0) v = 0;
        if (v > 0xFFFF) v = 0xFFFF;
        if (c->inst_idx >= 0 && c->inst_idx < GP_MAX_INSTANCES && g_insts[c->inst_idx].active) {
            g_insts[c->inst_idx].ff_gain[slot] = (uint16_t)v;
            recompute_slot_rumble(slot, 0, env);
        }
        return;
    }

    if (ev->code >= GP_MAX_EFFECTS) return;
    struct gp_ff_slot *ef = &dev->effects[ev->code];
    if (!ef->in_use) return;
    if (ef->owner_inst_idx != c->inst_idx || ef->owner_cookie != c->cookie) return;

    if (ev->value > 0) {
        uint64_t now = gp_now_ms();
        uint64_t wd_ms = __atomic_load_n(&g_watchdog_ms, __ATOMIC_ACQUIRE);
        ef->playing = 1;
        ef->started_ms = now;
        ef->last_touch_ms = now;
        if (ef->replay_length > 0 && (uint64_t)ef->replay_length < wd_ms) {
            ef->expire_ms = now + (uint64_t)ef->replay_length;
        } else {
            ef->expire_ms = now + wd_ms;
        }
        recompute_slot_rumble(slot, 1, env);
    } else {
        ef->playing = 0;
        recompute_slot_rumble(slot, 0, env);
    }
}

/* Drains up to max_packets pending write(EV_FF) packets from c->fd.
 * When disconnect_on_flood is set (used by handle_ctl_rpc's linearizing pre-drain),
 * exceeding max_packets disconnects the abusive flooding peer. */
static void drain_client_data_rx(struct gp_data_client *c, int max_packets,
                                 int disconnect_on_flood, gp_jni_env_t env) {
    if (!c || !c->active || c->fd < 0) return;
    uint8_t buf[sizeof(struct gp_input_event) * 16];
    int drained = 0;
    int eintr_retries = 0;
    while (drained < max_packets) {
        ssize_t n = recv(c->fd, buf, sizeof(buf), MSG_DONTWAIT);
        if (n > 0) {
            drained++;
            eintr_retries = 0;
            size_t count = (size_t)n / sizeof(struct gp_input_event);
            for (size_t i = 0; i < count; i++) {
                struct gp_input_event ev;
                memcpy(&ev, buf + i * sizeof(struct gp_input_event), sizeof(ev));
                apply_ff_event(c, &ev, env);
            }
            continue;
        }
        if (n == 0) {
            cleanup_data_client(c, env);
            return;
        }
        if (errno == EAGAIN || errno == EWOULDBLOCK) return;
        if (errno == EINTR) {
            if (++eintr_retries < 8) continue;
            return;
        }
        cleanup_data_client(c, env);
        return;
    }
    if (disconnect_on_flood && c->active && c->fd >= 0) {
        uint8_t probe[1];
        ssize_t r;
        do {
            r = recv(c->fd, probe, sizeof(probe), MSG_DONTWAIT | MSG_PEEK);
        } while (r < 0 && errno == EINTR);
        if (r > 0) {
            LOGW("Disconnecting flooding data client (slot=%d, drained>=%d)", c->slot, drained);
            cleanup_data_client(c, env);
        } else if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) {
            cleanup_data_client(c, env);
        }
    }
}

/* ---- Filesystem / sysfs / udev / socket lifecycle per (instance, slot) ---- */

static void build_device_caps_and_abs(struct gp_device *dev, int slot) {
    memset(dev->evbit, 0, sizeof(dev->evbit));
    memset(dev->keybit, 0, sizeof(dev->keybit));
    memset(dev->absbit, 0, sizeof(dev->absbit));
    memset(dev->ffbit, 0, sizeof(dev->ffbit));
    memset(dev->absinfo, 0, sizeof(dev->absinfo));

    snprintf(dev->phys, sizeof(dev->phys), "oronix/vinput%d", slot);
    snprintf(dev->uniq, sizeof(dev->uniq), "oronix-gp-%d", slot);

    /* EV bits */
    set_bit(dev->evbit, GP_EV_BYTES, GP_EV_SYN);
    set_bit(dev->evbit, GP_EV_BYTES, GP_EV_KEY);
    set_bit(dev->evbit, GP_EV_BYTES, GP_EV_ABS);
    if (dev->caps & GP_CAPS_RUMBLE) {
        set_bit(dev->evbit, GP_EV_BYTES, GP_EV_FF);
        set_bit(dev->ffbit, GP_FF_BYTES, GP_FF_RUMBLE);
        set_bit(dev->ffbit, GP_FF_BYTES, GP_FF_GAIN);
    }

    /* Standard 13 gamepad buttons (D-Pad is unified into ABS_HAT0X/ABS_HAT0Y) */
    static const uint32_t kButtons[] = {
        GP_BTN_SOUTH, GP_BTN_EAST, GP_BTN_NORTH, GP_BTN_WEST,
        GP_BTN_TL, GP_BTN_TR, GP_BTN_TL2, GP_BTN_TR2,
        GP_BTN_SELECT, GP_BTN_START, GP_BTN_MODE,
        GP_BTN_THUMBL, GP_BTN_THUMBR,
    };
    for (size_t i = 0; i < sizeof(kButtons) / sizeof(kButtons[0]); i++) {
        set_bit(dev->keybit, GP_KEY_BYTES, kButtons[i]);
    }

    /* Standard 8 gamepad axes */
    static const uint32_t kAxes[] = {
        GP_ABS_X, GP_ABS_Y, GP_ABS_Z,
        GP_ABS_RX, GP_ABS_RY, GP_ABS_RZ,
        GP_ABS_HAT0X, GP_ABS_HAT0Y,
    };
    for (size_t i = 0; i < sizeof(kAxes) / sizeof(kAxes[0]); i++) {
        set_bit(dev->absbit, GP_ABS_BYTES, kAxes[i]);
    }

    int32_t fx = dev->flat_x > 0 ? dev->flat_x : 0;
    int32_t fy = dev->flat_y > 0 ? dev->flat_y : 0;
    if (fx > 32767) fx = 32767;
    if (fy > 32767) fy = 32767;

    dev->absinfo[GP_ABS_X]     = (struct gp_input_absinfo){ 0, -32768, 32767, 16, fx, 0 };
    dev->absinfo[GP_ABS_Y]     = (struct gp_input_absinfo){ 0, -32768, 32767, 16, fy, 0 };
    dev->absinfo[GP_ABS_RX]    = (struct gp_input_absinfo){ 0, -32768, 32767, 16, fx, 0 };
    dev->absinfo[GP_ABS_RY]    = (struct gp_input_absinfo){ 0, -32768, 32767, 16, fy, 0 };
    dev->absinfo[GP_ABS_Z]     = (struct gp_input_absinfo){ 0, 0, 1023, 0, 0, 0 };
    dev->absinfo[GP_ABS_RZ]    = (struct gp_input_absinfo){ 0, 0, 1023, 0, 0, 0 };
    dev->absinfo[GP_ABS_HAT0X] = (struct gp_input_absinfo){ 0, -1, 1, 0, 0, 0 };
    dev->absinfo[GP_ABS_HAT0Y] = (struct gp_input_absinfo){ 0, -1, 1, 0, 0, 0 };
}

static void unmaterialize_slot_in_instance(int inst_idx, int slot, gp_jni_env_t env) {
    struct gp_instance *inst = &g_insts[inst_idx];
    if (!inst->active || slot < 0 || slot >= GP_MAX_DEVICES) return;

    char path[512];
    char namebuf[64];
    char dir_in[384];
    char dir_id[448];
    char dir_cap[448];
    char dir_ev[448];
    unsigned int minor = GP_EVDEV_MINOR_BASE + (unsigned int)slot;

    /* 1. FIRST unlink dev/event<N> so guest inotify sees IN_DELETE immediately! */
    snprintf(namebuf, sizeof(namebuf), "event%d", slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "dev", namebuf) == 0) {
        unlink(path);
    }

    /* 2. Close connected data clients and listening socket e<N> */
    for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
        if (g_data_clients[i].active &&
            g_data_clients[i].inst_idx == inst_idx &&
            g_data_clients[i].slot == slot) {
            cleanup_data_client(&g_data_clients[i], env);
        }
    }
    inst->grab_client[slot] = NULL;
    inst->ff_gain[slot] = 0xFFFFU;
    memset(inst->key_state[slot], 0, GP_KEY_BYTES);
    memset(inst->abs_val[slot], 0, sizeof(inst->abs_val[slot]));

    if (inst->slot_listen_fd[slot] >= 0) {
        close(inst->slot_listen_fd[slot]);
        inst->slot_listen_fd[slot] = -1;
    }
    snprintf(namebuf, sizeof(namebuf), "e%d", slot);
    if (join_path2(path, sizeof(path), inst->vinput_dir, namebuf) == 0) {
        unlink(path);
    }

    /* 3. Remove udev-data and sysfs symlinks/files/dirs */
    snprintf(namebuf, sizeof(namebuf), "c%u:%u", GP_EVDEV_MAJOR, minor);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "udev-data", namebuf) == 0) unlink(path);

    snprintf(namebuf, sizeof(namebuf), "%u:%u", GP_EVDEV_MAJOR, minor);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-dev-char", namebuf) == 0) unlink(path);

    snprintf(namebuf, sizeof(namebuf), "event%d", slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-class-input", namebuf) == 0) unlink(path);
    snprintf(namebuf, sizeof(namebuf), "input%d", slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-class-input", namebuf) == 0) unlink(path);

    if (join_path3(dir_in, sizeof(dir_in), inst->vinput_dir, "sys-dev-input", namebuf) == 0) {
        snprintf(namebuf, sizeof(namebuf), "event%d", slot);
        if (join_path2(dir_ev, sizeof(dir_ev), dir_in, namebuf) == 0) {
            if (join_path2(path, sizeof(path), dir_ev, "uevent") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_ev, "dev") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_ev, "device") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_ev, "subsystem") == 0) unlink(path);
            rmdir(dir_ev);
        }
        if (join_path2(dir_id, sizeof(dir_id), dir_in, "id") == 0) {
            if (join_path2(path, sizeof(path), dir_id, "bustype") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_id, "vendor") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_id, "product") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_id, "version") == 0) unlink(path);
            rmdir(dir_id);
        }
        if (join_path2(dir_cap, sizeof(dir_cap), dir_in, "capabilities") == 0) {
            if (join_path2(path, sizeof(path), dir_cap, "ev") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_cap, "key") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_cap, "abs") == 0) unlink(path);
            if (join_path2(path, sizeof(path), dir_cap, "ff") == 0) unlink(path);
            rmdir(dir_cap);
        }
        if (join_path2(path, sizeof(path), dir_in, "name") == 0) unlink(path);
        if (join_path2(path, sizeof(path), dir_in, "phys") == 0) unlink(path);
        if (join_path2(path, sizeof(path), dir_in, "uniq") == 0) unlink(path);
        if (join_path2(path, sizeof(path), dir_in, "uevent") == 0) unlink(path);
        if (join_path2(path, sizeof(path), dir_in, "subsystem") == 0) unlink(path);
        rmdir(dir_in);
    }
}

static int materialize_slot_in_instance(int inst_idx, int slot, gp_jni_env_t env) {
    struct gp_instance *inst = &g_insts[inst_idx];
    struct gp_device *dev = &g_slots[slot];
    if (!inst->active || !dev->active) return -1;

    char path[512];
    char dir_in[384];
    char dir_id[448];
    char dir_cap[448];
    char dir_ev[448];
    char namebuf[64];
    char target[128];
    char ev_hex[64], key_hex[256], abs_hex[64], ff_hex[64];
    char content[768];
    unsigned int minor = GP_EVDEV_MINOR_BASE + (unsigned int)slot;

    format_sysfs_bitmap(dev->evbit, GP_EV_BYTES, ev_hex, sizeof(ev_hex));
    format_sysfs_bitmap(dev->keybit, GP_KEY_BYTES, key_hex, sizeof(key_hex));
    format_sysfs_bitmap(dev->absbit, GP_ABS_BYTES, abs_hex, sizeof(abs_hex));
    format_sysfs_bitmap(dev->ffbit, GP_FF_BYTES, ff_hex, sizeof(ff_hex));

    /* 1. Build sys-dev-input/input<N> tree */
    snprintf(namebuf, sizeof(namebuf), "input%d", slot);
    if (join_path3(dir_in, sizeof(dir_in), inst->vinput_dir, "sys-dev-input", namebuf) != 0) goto fail;
    if (ensure_dir(dir_in, 0755) != 0) goto fail;

    if (join_path2(dir_id, sizeof(dir_id), dir_in, "id") != 0 || ensure_dir(dir_id, 0755) != 0) goto fail;
    if (join_path2(dir_cap, sizeof(dir_cap), dir_in, "capabilities") != 0 || ensure_dir(dir_cap, 0755) != 0) goto fail;
    snprintf(namebuf, sizeof(namebuf), "event%d", slot);
    if (join_path2(dir_ev, sizeof(dir_ev), dir_in, namebuf) != 0 || ensure_dir(dir_ev, 0755) != 0) goto fail;

    snprintf(content, sizeof(content), "%s\n", dev->name);
    if (join_path2(path, sizeof(path), dir_in, "name") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%s\n", dev->phys);
    if (join_path2(path, sizeof(path), dir_in, "phys") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%s\n", dev->uniq);
    if (join_path2(path, sizeof(path), dir_in, "uniq") != 0 || write_text_file(path, content, 0644) != 0) goto fail;

    snprintf(content, sizeof(content),
             "PRODUCT=%x/%x/%x/%x\nNAME=\"%s\"\nPHYS=\"%s\"\nPROP=0\nEV=%s\nKEY=%s\nABS=%s\nFF=%s\n",
             GP_BUS_VIRTUAL, GP_VIRTUAL_VENDOR, GP_VIRTUAL_PRODUCT, GP_VIRTUAL_VERSION,
             dev->name, dev->phys, ev_hex, key_hex, abs_hex, ff_hex);
    if (join_path2(path, sizeof(path), dir_in, "uevent") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    if (join_path2(path, sizeof(path), dir_in, "subsystem") != 0 ||
        create_symlink_force("../../../../class/input", path) != 0) goto fail;

    /* id/bustype, vendor, product, version */
    snprintf(content, sizeof(content), "%04x\n", GP_BUS_VIRTUAL);
    if (join_path2(path, sizeof(path), dir_id, "bustype") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%04x\n", GP_VIRTUAL_VENDOR);
    if (join_path2(path, sizeof(path), dir_id, "vendor") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%04x\n", GP_VIRTUAL_PRODUCT);
    if (join_path2(path, sizeof(path), dir_id, "product") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%04x\n", GP_VIRTUAL_VERSION);
    if (join_path2(path, sizeof(path), dir_id, "version") != 0 || write_text_file(path, content, 0644) != 0) goto fail;

    /* capabilities/ev, key, abs, ff */
    snprintf(content, sizeof(content), "%s\n", ev_hex);
    if (join_path2(path, sizeof(path), dir_cap, "ev") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%s\n", key_hex);
    if (join_path2(path, sizeof(path), dir_cap, "key") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%s\n", abs_hex);
    if (join_path2(path, sizeof(path), dir_cap, "abs") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%s\n", ff_hex);
    if (join_path2(path, sizeof(path), dir_cap, "ff") != 0 || write_text_file(path, content, 0644) != 0) goto fail;

    /* input<N>/event<N>/{uevent,dev,device,subsystem} */
    snprintf(content, sizeof(content), "MAJOR=%u\nMINOR=%u\nDEVNAME=input/event%d\n",
             GP_EVDEV_MAJOR, minor, slot);
    if (join_path2(path, sizeof(path), dir_ev, "uevent") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    snprintf(content, sizeof(content), "%u:%u\n", GP_EVDEV_MAJOR, minor);
    if (join_path2(path, sizeof(path), dir_ev, "dev") != 0 || write_text_file(path, content, 0644) != 0) goto fail;
    if (join_path2(path, sizeof(path), dir_ev, "device") != 0 || create_symlink_force("..", path) != 0) goto fail;
    if (join_path2(path, sizeof(path), dir_ev, "subsystem") != 0 ||
        create_symlink_force("../../../../../class/input", path) != 0) goto fail;

    /* 2. sys-class-input/ & sys-dev-char/ symlinks */
    snprintf(namebuf, sizeof(namebuf), "input%d", slot);
    snprintf(target, sizeof(target), "../../devices/virtual/input/input%d", slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-class-input", namebuf) != 0 ||
        create_symlink_force(target, path) != 0) goto fail;

    snprintf(namebuf, sizeof(namebuf), "event%d", slot);
    snprintf(target, sizeof(target), "../../devices/virtual/input/input%d/event%d", slot, slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-class-input", namebuf) != 0 ||
        create_symlink_force(target, path) != 0) goto fail;

    snprintf(namebuf, sizeof(namebuf), "%u:%u", GP_EVDEV_MAJOR, minor);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "sys-dev-char", namebuf) != 0 ||
        create_symlink_force(target, path) != 0) goto fail;

    /* 3. udev-data/c13:<64+N> */
    snprintf(namebuf, sizeof(namebuf), "c%u:%u", GP_EVDEV_MAJOR, minor);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "udev-data", namebuf) != 0 ||
        write_text_file(path, "E:ID_INPUT=1\nE:ID_INPUT_JOYSTICK=1\n", 0644) != 0) goto fail;

    /* 4. Bind data socket <vinputDir>/e<N> */
    if (inst->slot_listen_fd[slot] >= 0) {
        close(inst->slot_listen_fd[slot]);
        inst->slot_listen_fd[slot] = -1;
    }
    snprintf(namebuf, sizeof(namebuf), "e%d", slot);
    if (join_path2(path, sizeof(path), inst->vinput_dir, namebuf) != 0) goto fail;
    int sfd = bind_seqpacket_socket(path, 16);
    if (sfd < 0) goto fail;
    inst->slot_listen_fd[slot] = sfd;

    /* 5. LAST: create <vinputDir>/dev/event<N> so inotify IN_CREATE fires after everything is ready! */
    snprintf(namebuf, sizeof(namebuf), "event%d", slot);
    if (join_path3(path, sizeof(path), inst->vinput_dir, "dev", namebuf) != 0) goto fail;
    int dfd = open(path, O_CREAT | O_WRONLY | O_TRUNC | O_CLOEXEC, 0660);
    if (dfd < 0) goto fail;
    close(dfd);
    return 0;

fail:
    unmaterialize_slot_in_instance(inst_idx, slot, env);
    return -1;
}

/* ---- Control RPC (EVIOC*) handler ---- */

static uint32_t copy_str_to_resp(const char *str, uint8_t *out, uint32_t out_cap) {
    if (out_cap == 0) return 0;
    uint32_t slen = (uint32_t)strlen(str) + 1U;
    if (slen <= out_cap) {
        memcpy(out, str, slen);
        return slen;
    }
    memcpy(out, str, out_cap - 1U);
    out[out_cap - 1U] = '\0';
    return out_cap;
}

static uint32_t copy_bits_to_resp(const uint8_t *bits, uint32_t bit_bytes, uint8_t *out, uint32_t out_cap) {
    uint32_t n = bit_bytes < out_cap ? bit_bytes : out_cap;
    if (n > 0) memcpy(out, bits, n);
    return n;
}

static void send_ctl_reply(int fd, const void *buf, size_t len) {
    ssize_t r;
    do {
        r = send(fd, buf, len, MSG_NOSIGNAL | MSG_DONTWAIT);
    } while (r < 0 && errno == EINTR);
}

static void handle_ctl_rpc(struct gp_ctl_client *cc, const uint8_t *rx, size_t rx_len, gp_jni_env_t env) {
    uint8_t tx[sizeof(struct gp_ctl_resp) + GP_MAX_IOCTL_PAYLOAD];
    struct gp_ctl_resp resp;
    memset(&resp, 0, sizeof(resp));
    resp.magic = GP_CTL_MAGIC;
    resp.ret = -EINVAL;
    resp.out_len = 0;

    if (rx_len < sizeof(struct gp_ctl_req)) {
        memcpy(tx, &resp, sizeof(resp));
        send_ctl_reply(cc->fd, tx, sizeof(resp));
        return;
    }

    struct gp_ctl_req req;
    memcpy(&req, rx, sizeof(req));
    const uint8_t *in_data = rx + sizeof(struct gp_ctl_req);
    uint8_t *out_data = tx + sizeof(struct gp_ctl_resp);

    if (req.magic != GP_CTL_MAGIC || req.version != GP_PROTO_VER ||
        req.in_len > GP_MAX_IOCTL_PAYLOAD ||
        rx_len < sizeof(struct gp_ctl_req) + req.in_len) {
        resp.ret = -EINVAL;
        goto send_reply;
    }

    uint32_t out_cap = req.out_cap;
    if (out_cap > GP_MAX_IOCTL_PAYLOAD) out_cap = GP_MAX_IOCTL_PAYLOAD;

    int inst_idx = cc->inst_idx;
    if (inst_idx < 0 || inst_idx >= GP_MAX_INSTANCES || !g_insts[inst_idx].active) {
        resp.ret = -ENODEV;
        goto send_reply;
    }
    if (req.kind != GP_KIND_EVDEV) {
        resp.ret = -ENOTTY;
        goto send_reply;
    }
    if (req.dev_idx >= GP_MAX_DEVICES || !g_slots[req.dev_idx].active) {
        resp.ret = -ENODEV;
        goto send_reply;
    }

    int slot = (int)req.dev_idx;
    struct gp_device *dev = &g_slots[slot];
    struct gp_instance *inst = &g_insts[inst_idx];

    /* STRICT LINEARIZABILITY: drain pending write(EV_FF) on matching data socket FIRST! */
    struct gp_data_client *dc = find_data_client_by_cookie(inst_idx, slot, req.cookie);
    if (dc) {
        drain_client_data_rx(dc, GP_MAX_LINEARIZE_RX, 1, env);
        if (!dc->active) dc = NULL;
    }
    /* Reject revoked/closed/unknown FD cookies on all ioctls. */
    if (req.cookie != 0 && !dc) {
        resp.ret = -ENODEV;
        goto send_reply;
    }

    uint32_t cmd = req.cmd;
    uint32_t ioc_type = GP_IOC_TYPE(cmd);
    uint32_t ioc_nr = GP_IOC_NR(cmd);
    uint32_t ioc_dir = GP_IOC_DIR(cmd);

    if (ioc_type != (uint32_t)'E') {
        resp.ret = -ENOTTY;
        goto send_reply;
    }

    /* Fixed-command evdev ioctls */
    if (cmd == GP_EVIOCGVERSION) {
        if (out_cap < 4U) { resp.ret = -EINVAL; goto send_reply; }
        int32_t ver = (int32_t)GP_EV_VERSION;
        memcpy(out_data, &ver, 4U);
        resp.ret = 0;
        resp.out_len = 4U;
        goto send_reply;
    }
    if (cmd == GP_EVIOCGID) {
        if (out_cap < sizeof(struct gp_input_id)) { resp.ret = -EINVAL; goto send_reply; }
        struct gp_input_id id = {
            GP_BUS_VIRTUAL, GP_VIRTUAL_VENDOR, GP_VIRTUAL_PRODUCT, GP_VIRTUAL_VERSION
        };
        memcpy(out_data, &id, sizeof(id));
        resp.ret = 0;
        resp.out_len = (uint32_t)sizeof(id);
        goto send_reply;
    }
    if (cmd == GP_EVIOCGEFFECTS) {
        if (out_cap < 4U) { resp.ret = -EINVAL; goto send_reply; }
        int32_t neff = (dev->caps & GP_CAPS_RUMBLE) ? GP_MAX_EFFECTS : 0;
        memcpy(out_data, &neff, 4U);
        resp.ret = 0;
        resp.out_len = 4U;
        goto send_reply;
    }
    if (cmd == GP_EVIOCSCLOCKID) {
        if (!dc) { resp.ret = -ENODEV; goto send_reply; }
        if (req.in_len < 4U) { resp.ret = -EINVAL; goto send_reply; }
        int32_t clkid = 0;
        memcpy(&clkid, in_data, 4U);
        if (clkid != CLOCK_REALTIME && clkid != CLOCK_MONOTONIC && clkid != CLOCK_BOOTTIME) {
            resp.ret = -EINVAL;
            goto send_reply;
        }
        dc->clock_id = clkid;
        resp.ret = 0;
        goto send_reply;
    }
    if (cmd == GP_EVIOCGRAB) {
        if (!dc) { resp.ret = -ENODEV; goto send_reply; }
        if (req.raw_arg != 0) {
            if (inst->grab_client[slot] != NULL) {
                resp.ret = -EBUSY;
            } else {
                inst->grab_client[slot] = dc;
                dc->grabbing = 1;
                resp.ret = 0;
            }
        } else {
            if (inst->grab_client[slot] != dc) {
                resp.ret = -EINVAL;
            } else {
                inst->grab_client[slot] = NULL;
                dc->grabbing = 0;
                resp.ret = 0;
            }
        }
        goto send_reply;
    }
    if (cmd == GP_EVIOCREVOKE) {
        if (!dc) { resp.ret = -ENODEV; goto send_reply; }
        if (req.raw_arg != 0) { resp.ret = -EINVAL; goto send_reply; }
        dc->revoked = 1;
        cleanup_data_client(dc, env);
        resp.ret = 0;
        goto send_reply;
    }
    if (cmd == GP_EVIOCSFF) {
        if (!dc) { resp.ret = -ENODEV; goto send_reply; }
        if (!(req.flags & GP_REQ_F_WRITABLE) || !dc->writable) { resp.ret = -EACCES; goto send_reply; }
        if (!(dev->caps & GP_CAPS_RUMBLE)) { resp.ret = -ENOSYS; goto send_reply; }
        if (req.in_len < sizeof(struct gp_ff_effect) || out_cap < sizeof(struct gp_ff_effect)) {
            resp.ret = -EINVAL;
            goto send_reply;
        }
        struct gp_ff_effect eff;
        memcpy(&eff, in_data, sizeof(eff));
        if (eff.type != GP_FF_RUMBLE) {
            resp.ret = -EINVAL;
            goto send_reply;
        }
        int eid = (int)eff.id;
        if (eid == -1) {
            for (int i = 0; i < GP_MAX_EFFECTS; i++) {
                if (!dev->effects[i].in_use) { eid = i; break; }
            }
            if (eid < 0) { resp.ret = -ENOSPC; goto send_reply; }
            struct gp_ff_slot *ef = &dev->effects[eid];
            memset(ef, 0, sizeof(*ef));
            ef->in_use = 1;
            ef->playing = 0;
            ef->owner_inst_idx = inst_idx;
            ef->owner_cookie = req.cookie;
            ef->strong_mag = eff.u.rumble.strong_magnitude;
            ef->weak_mag = eff.u.rumble.weak_magnitude;
            ef->replay_length = eff.replay_length;
            ef->replay_delay = eff.replay_delay;
            eff.id = (int16_t)eid;
        } else if (eid >= 0 && eid < GP_MAX_EFFECTS) {
            struct gp_ff_slot *ef = &dev->effects[eid];
            if (!ef->in_use) { resp.ret = -EINVAL; goto send_reply; }
            if (ef->owner_inst_idx != inst_idx || ef->owner_cookie != req.cookie) {
                resp.ret = -EACCES;
                goto send_reply;
            }
            ef->strong_mag = eff.u.rumble.strong_magnitude;
            ef->weak_mag = eff.u.rumble.weak_magnitude;
            ef->replay_length = eff.replay_length;
            ef->replay_delay = eff.replay_delay;
            if (ef->playing) {
                uint64_t now = gp_now_ms();
                uint64_t wd_ms = __atomic_load_n(&g_watchdog_ms, __ATOMIC_ACQUIRE);
                ef->last_touch_ms = now;
                if (ef->replay_length > 0 && (uint64_t)ef->replay_length < wd_ms) {
                    ef->expire_ms = now + (uint64_t)ef->replay_length;
                } else {
                    ef->expire_ms = now + wd_ms;
                }
                recompute_slot_rumble(slot, 1, env);
            }
        } else {
            resp.ret = -EINVAL;
            goto send_reply;
        }
        memcpy(out_data, &eff, sizeof(eff));
        resp.ret = 0;
        resp.out_len = (uint32_t)sizeof(eff);
        goto send_reply;
    }
    if (cmd == GP_EVIOCRMFF) {
        if (!dc) { resp.ret = -ENODEV; goto send_reply; }
        if (!(req.flags & GP_REQ_F_WRITABLE) || !dc->writable) { resp.ret = -EACCES; goto send_reply; }
        if (!(dev->caps & GP_CAPS_RUMBLE)) { resp.ret = -ENOSYS; goto send_reply; }
        int32_t eid = (int32_t)req.raw_arg;
        if (eid < 0 || eid >= GP_MAX_EFFECTS) { resp.ret = -EINVAL; goto send_reply; }
        struct gp_ff_slot *ef = &dev->effects[eid];
        if (!ef->in_use) { resp.ret = -EINVAL; goto send_reply; }
        if (ef->owner_inst_idx != inst_idx || ef->owner_cookie != req.cookie) {
            resp.ret = -EACCES;
            goto send_reply;
        }
        int was_playing = ef->playing;
        memset(ef, 0, sizeof(*ef));
        if (was_playing) {
            recompute_slot_rumble(slot, 0, env);
        }
        resp.ret = 0;
        goto send_reply;
    }

    /* Variable-length / nr-indexed evdev ioctls */
    if (ioc_dir == GP_IOC_READ) {
        if (ioc_nr == GP_EVIOC_NR_GNAME) {
            uint32_t n = copy_str_to_resp(dev->name, out_data, out_cap);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr == GP_EVIOC_NR_GPHYS) {
            uint32_t n = copy_str_to_resp(dev->phys, out_data, out_cap);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr == GP_EVIOC_NR_GUNIQ) {
            uint32_t n = copy_str_to_resp(dev->uniq, out_data, out_cap);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr == GP_EVIOC_NR_GPROP) {
            uint32_t n = out_cap < GP_PROP_BYTES ? out_cap : GP_PROP_BYTES;
            memset(out_data, 0, n);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr == GP_EVIOC_NR_GKEY) {
            uint32_t n = copy_bits_to_resp(inst->key_state[slot], GP_KEY_BYTES, out_data, out_cap);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr == GP_EVIOC_NR_GLED || ioc_nr == GP_EVIOC_NR_GSND || ioc_nr == GP_EVIOC_NR_GSW) {
            uint32_t n = out_cap < 8U ? out_cap : 8U;
            memset(out_data, 0, n);
            resp.ret = (int32_t)n;
            resp.out_len = n;
            goto send_reply;
        }
        if (ioc_nr >= GP_EVIOC_NR_GBIT_MIN && ioc_nr <= GP_EVIOC_NR_GBIT_MAX) {
            uint32_t ev = ioc_nr - GP_EVIOC_NR_GBIT_MIN;
            if (ev == 0U) {
                uint32_t n = copy_bits_to_resp(dev->evbit, GP_EV_BYTES, out_data, out_cap);
                resp.ret = (int32_t)n;
                resp.out_len = n;
            } else if (ev == GP_EV_KEY) {
                uint32_t n = copy_bits_to_resp(dev->keybit, GP_KEY_BYTES, out_data, out_cap);
                resp.ret = (int32_t)n;
                resp.out_len = n;
            } else if (ev == GP_EV_ABS) {
                uint32_t n = copy_bits_to_resp(dev->absbit, GP_ABS_BYTES, out_data, out_cap);
                resp.ret = (int32_t)n;
                resp.out_len = n;
            } else if (ev == GP_EV_FF) {
                uint32_t n = copy_bits_to_resp(dev->ffbit, GP_FF_BYTES, out_data, out_cap);
                resp.ret = (int32_t)n;
                resp.out_len = n;
            } else if (ev == 0x02U /* EV_REL */ || ev == 0x04U /* EV_MSC */ ||
                       ev == 0x05U /* EV_SW */  || ev == 0x11U /* EV_LED */ ||
                       ev == 0x12U /* EV_SND */) {
                uint32_t n = out_cap < 8U ? out_cap : 8U;
                memset(out_data, 0, n);
                resp.ret = (int32_t)n;
                resp.out_len = n;
            } else {
                resp.ret = -EINVAL;
            }
            goto send_reply;
        }
        if (ioc_nr >= GP_EVIOC_NR_GABS_MIN && ioc_nr <= GP_EVIOC_NR_GABS_MAX) {
            uint32_t axis = ioc_nr - GP_EVIOC_NR_GABS_MIN;
            if (axis > GP_ABS_MAX || out_cap < sizeof(struct gp_input_absinfo)) {
                resp.ret = -EINVAL;
                goto send_reply;
            }
            struct gp_input_absinfo info = dev->absinfo[axis];
            info.value = inst->abs_val[slot][axis];
            memcpy(out_data, &info, sizeof(info));
            resp.ret = 0;
            resp.out_len = (uint32_t)sizeof(info);
            goto send_reply;
        }
    }

    resp.ret = -ENOTTY;

send_reply:
    memcpy(tx, &resp, sizeof(resp));
    send_ctl_reply(cc->fd, tx, sizeof(resp) + resp.out_len);
}

/* ---- Worker command execution ---- */

static int exec_register_instance(const char *inst_id, const char *vinput_dir, gp_jni_env_t env) {
    if (!inst_id || !inst_id[0] || !vinput_dir || !vinput_dir[0]) return 0;

    /* If already registered with same inst_id, clean up previous registration first */
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (g_insts[i].active && strcmp(g_insts[i].inst_id, inst_id) == 0) {
            for (int s = 0; s < GP_MAX_DEVICES; s++) {
                unmaterialize_slot_in_instance(i, s, env);
            }
            for (int c = 0; c < GP_MAX_CTL_CLIENTS; c++) {
                if (g_ctl_clients[c].active && g_ctl_clients[c].inst_idx == i) {
                    close(g_ctl_clients[c].fd);
                    g_ctl_clients[c].active = 0;
                }
            }
            if (g_insts[i].ctl_listen_fd >= 0) {
                close(g_insts[i].ctl_listen_fd);
                g_insts[i].ctl_listen_fd = -1;
            }
            char cpath[512];
            if (join_path2(cpath, sizeof(cpath), g_insts[i].vinput_dir, "ctl") == 0) unlink(cpath);
            erase_instance_effects(i, env);
            g_insts[i].active = 0;
        }
    }

    int idx = -1;
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (!g_insts[i].active) { idx = i; break; }
    }
    if (idx < 0) return 0;

    char path[512];
    if (ensure_dir(vinput_dir, 0755) != 0) return 0;
    static const char *kSubdirs[] = {
        "dev", "sys-class-input", "sys-dev-input", "sys-dev-char", "udev-data"
    };
    for (size_t k = 0; k < sizeof(kSubdirs) / sizeof(kSubdirs[0]); k++) {
        if (join_path2(path, sizeof(path), vinput_dir, kSubdirs[k]) != 0 ||
            ensure_dir(path, 0755) != 0) {
            return 0;
        }
    }

    if (join_path2(path, sizeof(path), vinput_dir, "ctl") != 0) return 0;
    int ctl_fd = bind_seqpacket_socket(path, 32);
    if (ctl_fd < 0) return 0;

    struct gp_instance *inst = &g_insts[idx];
    memset(inst, 0, sizeof(*inst));
    inst->active = 1;
    snprintf(inst->inst_id, sizeof(inst->inst_id), "%s", inst_id);
    snprintf(inst->vinput_dir, sizeof(inst->vinput_dir), "%s", vinput_dir);
    inst->ctl_listen_fd = ctl_fd;
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        inst->slot_listen_fd[s] = -1;
        inst->ff_gain[s] = 0xFFFFU;
    }

    /* Materialize all currently-added device slots */
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (g_slots[s].active) {
            if (materialize_slot_in_instance(idx, s, env) != 0) {
                LOGW("Failed to materialize slot %d for instance %s", s, inst_id);
            }
        }
    }
    LOGI("Registered vinput instance '%s' at %s", inst_id, vinput_dir);
    return 1;
}

static void exec_unregister_instance(const char *inst_id, gp_jni_env_t env) {
    if (!inst_id || !inst_id[0]) return;
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (!g_insts[i].active || strcmp(g_insts[i].inst_id, inst_id) != 0) continue;
        for (int s = 0; s < GP_MAX_DEVICES; s++) {
            unmaterialize_slot_in_instance(i, s, env);
        }
        for (int c = 0; c < GP_MAX_CTL_CLIENTS; c++) {
            if (g_ctl_clients[c].active && g_ctl_clients[c].inst_idx == i) {
                close(g_ctl_clients[c].fd);
                g_ctl_clients[c].fd = -1;
                g_ctl_clients[c].active = 0;
            }
        }
        if (g_insts[i].ctl_listen_fd >= 0) {
            close(g_insts[i].ctl_listen_fd);
            g_insts[i].ctl_listen_fd = -1;
        }
        char cpath[512];
        if (join_path2(cpath, sizeof(cpath), g_insts[i].vinput_dir, "ctl") == 0) {
            unlink(cpath);
        }
        erase_instance_effects(i, env);
        if (strcmp(g_focused_inst_id, inst_id) == 0) {
            g_focused_inst_id[0] = '\0';
        }
        g_insts[i].active = 0;
        LOGI("Unregistered vinput instance '%s'", inst_id);
    }
}

static void exec_set_focus(const char *inst_id, gp_jni_env_t env) {
    const char *next = inst_id ? inst_id : "";
    if (strcmp(g_focused_inst_id, next) == 0) return;

    int prev_idx = find_focused_instance_idx();
    snprintf(g_focused_inst_id, sizeof(g_focused_inst_id), "%s", next);
    if (prev_idx >= 0) {
        neutralize_instance_all(prev_idx, env);
    }
    /* Ensure any active rumbles on slots are recomputed for the new focus */
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (g_slots[s].active) {
            recompute_slot_rumble(s, 0, env);
        }
    }
}

static int exec_add_device(int32_t android_dev_id, const char *name,
                           int32_t caps, int32_t flat_x, int32_t flat_y, gp_jni_env_t env) {
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (g_slots[s].active && g_slots[s].android_dev_id == android_dev_id) {
            return s;
        }
    }
    int slot = -1;
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (!g_slots[s].active) { slot = s; break; }
    }
    if (slot < 0) return -1;

    struct gp_device *dev = &g_slots[slot];
    memset(dev, 0, sizeof(*dev));
    dev->active = 1;
    dev->android_dev_id = android_dev_id;
    dev->caps = caps;
    dev->flat_x = flat_x;
    dev->flat_y = flat_y;
    sanitize_device_name(name, dev->name, sizeof(dev->name));
    build_device_caps_and_abs(dev, slot);

    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (g_insts[i].active) {
            g_insts[i].ff_gain[slot] = 0xFFFFU;
            if (materialize_slot_in_instance(i, slot, env) != 0) {
                LOGW("Failed to materialize slot %d in instance %s", slot, g_insts[i].inst_id);
            }
        }
    }
    LOGI("Added virtual gamepad slot %d (androidDevId=%d, name='%s', caps=0x%x)",
         slot, android_dev_id, dev->name, caps);
    return slot;
}

static void exec_remove_device(int32_t slot, gp_jni_env_t env) {
    if (slot < 0 || slot >= GP_MAX_DEVICES || !g_slots[slot].active) return;
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (g_insts[i].active) {
            unmaterialize_slot_in_instance(i, slot, env);
        }
    }
    int was_rumbling = g_slots[slot].active_rumble_playing;
    memset(&g_slots[slot], 0, sizeof(g_slots[slot]));
    if (was_rumbling) {
        emit_rumble_upcall(slot, 0, 0, 0, env);
    }
    LOGI("Removed virtual gamepad slot %d", slot);
}

static void exec_single_input_event(int inst_idx, int slot, uint16_t type, uint16_t code,
                                    int32_t value, gp_jni_env_t env) {
    if (inst_idx < 0 || slot < 0 || slot >= GP_MAX_DEVICES || !g_slots[slot].active) return;
    struct gp_instance *inst = &g_insts[inst_idx];
    if (type == GP_EV_KEY) {
        if (code <= GP_KEY_MAX) {
            if (value) set_bit(inst->key_state[slot], GP_KEY_BYTES, code);
            else       clear_bit(inst->key_state[slot], GP_KEY_BYTES, code);
        }
        broadcast_event_to_instance(inst_idx, slot, GP_EV_KEY, code, value, env);
    } else if (type == GP_EV_ABS) {
        if (code < GP_ABS_COUNT) {
            inst->abs_val[slot][code] = value;
        }
        broadcast_event_to_instance(inst_idx, slot, GP_EV_ABS, code, value, env);
    } else if (type == GP_EV_SYN) {
        broadcast_event_to_instance(inst_idx, slot, GP_EV_SYN, code, value, env);
    }
}

static void exec_command(struct gp_cmd *cmd, gp_jni_env_t env) {
    int res = 0;
    switch (cmd->type) {
        case CMD_REGISTER_INST:
            res = exec_register_instance(cmd->str1, cmd->str2, env);
            break;
        case CMD_UNREGISTER_INST:
            exec_unregister_instance(cmd->str1, env);
            break;
        case CMD_SET_FOCUS:
            exec_set_focus(cmd->str1, env);
            break;
        case CMD_ADD_DEV:
            res = exec_add_device(cmd->iarg1, cmd->str2, cmd->iarg2, cmd->iarg3, cmd->iarg4, env);
            break;
        case CMD_REMOVE_DEV:
            exec_remove_device(cmd->slot, env);
            break;
        case CMD_SEND_BUTTON: {
            int fi = find_focused_instance_idx();
            if (fi >= 0) {
                exec_single_input_event(fi, cmd->slot, GP_EV_KEY, (uint16_t)cmd->iarg1, cmd->iarg2, env);
            }
            break;
        }
        case CMD_SEND_AXIS: {
            int fi = find_focused_instance_idx();
            if (fi >= 0) {
                exec_single_input_event(fi, cmd->slot, GP_EV_ABS, (uint16_t)cmd->iarg1, cmd->iarg2, env);
            }
            break;
        }
        case CMD_SEND_SYNC: {
            int fi = find_focused_instance_idx();
            if (fi >= 0) {
                exec_single_input_event(fi, cmd->slot, GP_EV_SYN, GP_SYN_REPORT, 0, env);
            }
            break;
        }
        case CMD_SEND_FRAME: {
            int fi = find_focused_instance_idx();
            if (fi >= 0) {
                for (int i = 0; i < cmd->frame_count; i++) {
                    exec_single_input_event(fi, cmd->slot, cmd->frame[i].type,
                                            cmd->frame[i].code, cmd->frame[i].value, env);
                }
            }
            break;
        }
        case CMD_NEUTRALIZE_SLOT: {
            int s = cmd->slot;
            if (s >= 0 && s < GP_MAX_DEVICES && g_slots[s].active) {
                for (int i = 0; i < GP_MAX_INSTANCES; i++) {
                    if (g_insts[i].active) neutralize_instance_slot(i, s, env);
                }
                for (int e = 0; e < GP_MAX_EFFECTS; e++) {
                    g_slots[s].effects[e].playing = 0;
                }
                recompute_slot_rumble(s, 0, env);
            }
            break;
        }
        case CMD_STOP_ALL_RUMBLE:
            for (int s = 0; s < GP_MAX_DEVICES; s++) {
                if (!g_slots[s].active) continue;
                for (int e = 0; e < GP_MAX_EFFECTS; e++) {
                    g_slots[s].effects[e].playing = 0;
                }
                recompute_slot_rumble(s, 0, env);
            }
            break;
        case CMD_SYNC_BARRIER:
            res = 1;
            break;
#ifdef GPBRIDGE_HOST_TEST
        case CMD_TEST_PAUSE:
            pthread_mutex_lock(&g_pause_lock);
            g_worker_paused = 1;
            pthread_cond_broadcast(&g_pause_cv);
            while (g_pause_req && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
                pthread_cond_wait(&g_pause_cv, &g_pause_lock);
            }
            g_worker_paused = 0;
            pthread_cond_broadcast(&g_pause_cv);
            pthread_mutex_unlock(&g_pause_lock);
            break;
#endif
    }

    if (cmd->waiter) {
        pthread_mutex_lock(&cmd->waiter->mu);
        cmd->waiter->result = res;
        cmd->waiter->done = 1;
        pthread_cond_signal(&cmd->waiter->cv);
        pthread_mutex_unlock(&cmd->waiter->mu);
    }
}

static void drain_cmd_ring(gp_jni_env_t env) {
    for (;;) {
        struct gp_cmd cmd;
        int overflowed = 0;
        pthread_mutex_lock(&g_q_lock);
        if (g_input_ring_overflow) {
            overflowed = 1;
            g_input_ring_overflow = 0;
        }
        if (g_q_count == 0) {
            pthread_mutex_unlock(&g_q_lock);
            if (overflowed) mark_all_focused_clients_dropped();
            break;
        }
        cmd = g_cmd_ring[g_q_head];
        g_q_head = (g_q_head + 1U) % GP_CMD_RING_CAP;
        g_q_count--;
        pthread_cond_signal(&g_q_space_cv);
        pthread_mutex_unlock(&g_q_lock);

        if (overflowed) mark_all_focused_clients_dropped();
        exec_command(&cmd, env);
        if (cmd.waiter
#ifdef GPBRIDGE_HOST_TEST
            || cmd.type == CMD_TEST_PAUSE
#endif
        ) {
            int more;
            pthread_mutex_lock(&g_q_lock);
            more = (g_q_count > 0 || g_input_ring_overflow);
            pthread_mutex_unlock(&g_q_lock);
            if (more) wake_worker();
            break;
        }
    }
}

/* ---- Watchdog timeout calculation & sweep ---- */

static int compute_poll_timeout_ms(void) {
    uint64_t now = gp_now_ms();
    uint64_t earliest = 0;
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        struct gp_device *dev = &g_slots[s];
        if (!dev->active) continue;
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            struct gp_ff_slot *ef = &dev->effects[i];
            if (!ef->in_use || !ef->playing) continue;
            if (earliest == 0 || ef->expire_ms < earliest) {
                earliest = ef->expire_ms;
            }
        }
    }
    if (earliest == 0) return -1;
    if (earliest <= now) return 0;
    uint64_t rem = earliest - now;
    if (rem > 60000ULL) rem = 60000ULL;
    return (int)rem;
}

static void sweep_rumble_watchdog(gp_jni_env_t env) {
    uint64_t now = gp_now_ms();
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        struct gp_device *dev = &g_slots[s];
        if (!dev->active) continue;
        int expired = 0;
        for (int i = 0; i < GP_MAX_EFFECTS; i++) {
            struct gp_ff_slot *ef = &dev->effects[i];
            if (ef->in_use && ef->playing && now >= ef->expire_ms) {
                ef->playing = 0;
                expired = 1;
            }
        }
        if (expired) {
            recompute_slot_rumble(s, 0, env);
        }
    }
}

/* ---- Worker poll() loop ---- */

enum gp_poll_kind {
    PK_WAKE = 0,
    PK_CTL_LISTEN,
    PK_SLOT_LISTEN,
    PK_DATA_CLIENT,
    PK_CTL_CLIENT,
};

struct gp_poll_tag {
    enum gp_poll_kind kind;
    int idx;
    int subidx;
};

static void accept_pending_ctl_clients(int inst_idx) {
    int lfd = g_insts[inst_idx].ctl_listen_fd;
    if (lfd < 0) return;
    for (;;) {
        int cfd = accept4(lfd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            break;
        }
        struct gp_ctl_client *cc = NULL;
        for (int i = 0; i < GP_MAX_CTL_CLIENTS; i++) {
            if (!g_ctl_clients[i].active) { cc = &g_ctl_clients[i]; break; }
        }
        if (!cc) {
            close(cfd);
            continue;
        }
        cc->active = 1;
        cc->fd = cfd;
        cc->inst_idx = inst_idx;
    }
}

static void *worker_thread_main(void *arg) {
    (void)arg;
    gp_jni_env_t env = NULL;
#ifndef GPBRIDGE_HOST_TEST
    int attached = 0;
    if (g_jvm && (*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
        attached = 1;
    }
#endif
    LOGI("Gamepad bridge worker started");

    static const int kMaxPfds = 1 + GP_MAX_INSTANCES + GP_MAX_INSTANCES * GP_MAX_DEVICES
                                + GP_MAX_DATA_CLIENTS + GP_MAX_CTL_CLIENTS;
    struct pollfd pfds[1 + GP_MAX_INSTANCES + GP_MAX_INSTANCES * GP_MAX_DEVICES
                       + GP_MAX_DATA_CLIENTS + GP_MAX_CTL_CLIENTS];
    struct gp_poll_tag tags[1 + GP_MAX_INSTANCES + GP_MAX_INSTANCES * GP_MAX_DEVICES
                            + GP_MAX_DATA_CLIENTS + GP_MAX_CTL_CLIENTS];
    uint8_t ctl_rx[sizeof(struct gp_ctl_req) + GP_MAX_IOCTL_PAYLOAD];

    while (__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        int nfds = 0;
        pfds[nfds].fd = g_wake_efd;
        pfds[nfds].events = POLLIN;
        pfds[nfds].revents = 0;
        tags[nfds++] = (struct gp_poll_tag){ PK_WAKE, 0, 0 };

        for (int i = 0; i < GP_MAX_INSTANCES && nfds < kMaxPfds; i++) {
            if (!g_insts[i].active) continue;
            if (g_insts[i].ctl_listen_fd >= 0) {
                pfds[nfds].fd = g_insts[i].ctl_listen_fd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                tags[nfds++] = (struct gp_poll_tag){ PK_CTL_LISTEN, i, 0 };
            }
            for (int s = 0; s < GP_MAX_DEVICES && nfds < kMaxPfds; s++) {
                if (g_insts[i].slot_listen_fd[s] >= 0) {
                    pfds[nfds].fd = g_insts[i].slot_listen_fd[s];
                    pfds[nfds].events = POLLIN;
                    pfds[nfds].revents = 0;
                    tags[nfds++] = (struct gp_poll_tag){ PK_SLOT_LISTEN, i, s };
                }
            }
        }
        for (int i = 0; i < GP_MAX_DATA_CLIENTS && nfds < kMaxPfds; i++) {
            if (!g_data_clients[i].active || g_data_clients[i].fd < 0) continue;
            pfds[nfds].fd = g_data_clients[i].fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            tags[nfds++] = (struct gp_poll_tag){ PK_DATA_CLIENT, i, 0 };
        }
        for (int i = 0; i < GP_MAX_CTL_CLIENTS && nfds < kMaxPfds; i++) {
            if (!g_ctl_clients[i].active || g_ctl_clients[i].fd < 0) continue;
            pfds[nfds].fd = g_ctl_clients[i].fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            tags[nfds++] = (struct gp_poll_tag){ PK_CTL_CLIENT, i, 0 };
        }

        int timeout_ms = compute_poll_timeout_ms();
        int pr = poll(pfds, (nfds_t)nfds, timeout_ms);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        /* Pass 1: accept pending slot data clients BEFORE draining input commands or ctl RPCs
         * so newly-connected clients never miss concurrent events and connect-write-ioctl is linearized. */
        if (pr > 0) {
            for (int k = 1; k < nfds; k++) {
                if (tags[k].kind == PK_SLOT_LISTEN && (pfds[k].revents & POLLIN)) {
                    accept_pending_slot_clients(tags[k].idx, tags[k].subidx);
                }
            }
        }

        /* Pass 2: wake eventfd & queued commands */
        if (pr > 0 && (pfds[0].revents & POLLIN)) {
            uint64_t tmp;
            for (;;) {
                ssize_t r = read(g_wake_efd, &tmp, sizeof(tmp));
                if (r > 0) continue;
                if (r < 0 && errno == EINTR) continue;
                break;
            }
        }
        drain_cmd_ring(env);
        if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) break;

        if (pr > 0) {
            /* Pass 3: data client RX (write(EV_FF)) & POLLHUP/POLLERR cleanup */
            for (int k = 1; k < nfds; k++) {
                if (tags[k].kind != PK_DATA_CLIENT || pfds[k].revents == 0) continue;
                struct gp_data_client *c = &g_data_clients[tags[k].idx];
                if (!c->active) continue;
                if (pfds[k].revents & POLLIN) {
                    drain_client_data_rx(c, GP_MAX_DATA_RX_PER_POLL, 0, env);
                }
                if (c->active && (pfds[k].revents & (POLLHUP | POLLERR | POLLNVAL))) {
                    cleanup_data_client(c, env);
                }
            }

            /* Pass 4: ctl client RPCs (each also drains matching cookie data RX first) */
            for (int k = 1; k < nfds; k++) {
                if (tags[k].kind != PK_CTL_CLIENT || pfds[k].revents == 0) continue;
                struct gp_ctl_client *cc = &g_ctl_clients[tags[k].idx];
                if (!cc->active) continue;
                if (pfds[k].revents & POLLIN) {
                    for (int iter = 0; iter < GP_MAX_CTL_RX_PER_POLL && cc->active; iter++) {
                        ssize_t n = recv(cc->fd, ctl_rx, sizeof(ctl_rx), MSG_DONTWAIT);
                        if (n > 0) {
                            handle_ctl_rpc(cc, ctl_rx, (size_t)n, env);
                            continue;
                        }
                        if (n == 0) {
                            close(cc->fd);
                            cc->fd = -1;
                            cc->active = 0;
                            break;
                        }
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        if (errno == EINTR) continue;
                        close(cc->fd);
                        cc->fd = -1;
                        cc->active = 0;
                        break;
                    }
                }
                if (cc->active && (pfds[k].revents & (POLLHUP | POLLERR | POLLNVAL))) {
                    close(cc->fd);
                    cc->fd = -1;
                    cc->active = 0;
                }
            }

            /* Pass 5: accept new ctl connections */
            for (int k = 1; k < nfds; k++) {
                if (tags[k].kind == PK_CTL_LISTEN && (pfds[k].revents & POLLIN)) {
                    accept_pending_ctl_clients(tags[k].idx);
                }
            }
        }

        /* Pass 6: anti-stuck-rumble watchdog sweep */
        sweep_rumble_watchdog(env);
    }

    /* Clear g_running BEFORE cleanup & waiter drain (covers abnormal poll() < 0 exit). */
    __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);

    /* Clean shutdown: stop all active rumbles, unlink dev/event<N> & sysfs/sockets, wake waiters */
    for (int i = 0; i < GP_MAX_INSTANCES; i++) {
        if (g_insts[i].active) {
            char id_copy[64];
            snprintf(id_copy, sizeof(id_copy), "%s", g_insts[i].inst_id);
            exec_unregister_instance(id_copy, env);
        }
    }
    for (int s = 0; s < GP_MAX_DEVICES; s++) {
        if (g_slots[s].active) {
            int was_rumbling = g_slots[s].active_rumble_playing;
            memset(&g_slots[s], 0, sizeof(g_slots[s]));
            if (was_rumbling) {
                emit_rumble_upcall(s, 0, 0, 0, env);
            }
        }
    }
    for (int i = 0; i < GP_MAX_DATA_CLIENTS; i++) {
        if (g_data_clients[i].active) cleanup_data_client(&g_data_clients[i], env);
    }
    for (int i = 0; i < GP_MAX_CTL_CLIENTS; i++) {
        if (g_ctl_clients[i].active) {
            if (g_ctl_clients[i].fd >= 0) close(g_ctl_clients[i].fd);
            g_ctl_clients[i].fd = -1;
            g_ctl_clients[i].active = 0;
        }
    }
    g_focused_inst_id[0] = '\0';

    /* Unblock any queued sync waiters on shutdown, preserving each waiter's fail_result. */
    pthread_mutex_lock(&g_q_lock);
    while (g_q_count > 0) {
        struct gp_sync_waiter *w = g_cmd_ring[g_q_head].waiter;
        g_q_head = (g_q_head + 1U) % GP_CMD_RING_CAP;
        g_q_count--;
        if (w) {
            pthread_mutex_lock(&w->mu);
            w->done = 1;
            pthread_cond_signal(&w->cv);
            pthread_mutex_unlock(&w->mu);
        }
    }
    pthread_cond_broadcast(&g_q_space_cv);
    pthread_mutex_unlock(&g_q_lock);

#ifndef GPBRIDGE_HOST_TEST
    if (attached && g_jvm) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
#endif
    LOGI("Gamepad bridge worker stopped");
    return NULL;
}

/* ---- Queue push helpers ---- */

static int enqueue_async(const struct gp_cmd *cmd, int is_input_event) {
    if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) return 0;
    pthread_mutex_lock(&g_q_lock);
    if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        pthread_mutex_unlock(&g_q_lock);
        return 0;
    }
    uint32_t limit = is_input_event ? (GP_CMD_RING_CAP - GP_CMD_CTRL_RESERVE) : GP_CMD_RING_CAP;
    if (g_q_count >= limit) {
        if (is_input_event) g_input_ring_overflow = 1;
        pthread_mutex_unlock(&g_q_lock);
        wake_worker();
        return 0;
    }
    g_cmd_ring[g_q_tail] = *cmd;
    g_cmd_ring[g_q_tail].waiter = NULL;
    g_q_tail = (g_q_tail + 1U) % GP_CMD_RING_CAP;
    g_q_count++;
    pthread_mutex_unlock(&g_q_lock);
    wake_worker();
    return 1;
}

static int enqueue_sync(struct gp_cmd *cmd, int fail_result) {
    if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) return fail_result;
    struct gp_sync_waiter w;
    pthread_mutex_init(&w.mu, NULL);
    pthread_cond_init(&w.cv, NULL);
    w.done = 0;
    w.result = fail_result;
    cmd->waiter = &w;

    pthread_mutex_lock(&g_q_lock);
    while (g_q_count >= GP_CMD_RING_CAP && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        pthread_cond_wait(&g_q_space_cv, &g_q_lock);
    }
    if (!__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        pthread_mutex_unlock(&g_q_lock);
        pthread_cond_destroy(&w.cv);
        pthread_mutex_destroy(&w.mu);
        return fail_result;
    }
    g_cmd_ring[g_q_tail] = *cmd;
    g_q_tail = (g_q_tail + 1U) % GP_CMD_RING_CAP;
    g_q_count++;
    pthread_mutex_unlock(&g_q_lock);
    wake_worker();

    pthread_mutex_lock(&w.mu);
    while (!w.done) {
        pthread_cond_wait(&w.cv, &w.mu);
    }
    int res = w.result;
    pthread_mutex_unlock(&w.mu);

    pthread_cond_destroy(&w.cv);
    pthread_mutex_destroy(&w.mu);
    return res;
}

/* ---- Core C API (shared by JNI entrypoints & GPBRIDGE_HOST_TEST) ---- */

GP_API int gp_start(void) {
    pthread_mutex_lock(&g_life_lock);
    if (g_worker_started) {
        if (__atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
            pthread_mutex_unlock(&g_life_lock);
            return 1;
        }
        /* Reap worker after an abnormal poll() exit before restarting. */
        pthread_join(g_worker_th, NULL);
        g_worker_started = 0;
        int old_efd = __atomic_exchange_n(&g_wake_efd, -1, __ATOMIC_ACQ_REL);
        if (old_efd >= 0) close(old_efd);
    }
    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) {
        pthread_mutex_unlock(&g_life_lock);
        return 0;
    }

    pthread_mutex_lock(&g_q_lock);
    g_q_head = 0;
    g_q_tail = 0;
    g_q_count = 0;
    g_input_ring_overflow = 0;
    pthread_mutex_unlock(&g_q_lock);

    memset(g_slots, 0, sizeof(g_slots));
    memset(g_insts, 0, sizeof(g_insts));
    memset(g_data_clients, 0, sizeof(g_data_clients));
    memset(g_ctl_clients, 0, sizeof(g_ctl_clients));
    g_focused_inst_id[0] = '\0';
#ifdef GPBRIDGE_HOST_TEST
    pthread_mutex_lock(&g_pause_lock);
    g_pause_req = 0;
    g_worker_paused = 0;
    pthread_mutex_unlock(&g_pause_lock);
#endif

    __atomic_store_n(&g_wake_efd, efd, __ATOMIC_RELEASE);
    __atomic_store_n(&g_running, 1, __ATOMIC_RELEASE);
    if (pthread_create(&g_worker_th, NULL, worker_thread_main, NULL) != 0) {
        __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
        __atomic_store_n(&g_wake_efd, -1, __ATOMIC_RELEASE);
        close(efd);
        pthread_mutex_unlock(&g_life_lock);
        return 0;
    }
    g_worker_started = 1;
    pthread_mutex_unlock(&g_life_lock);
    return 1;
}

GP_API void gp_stop(void) {
    pthread_mutex_lock(&g_life_lock);
    if (!g_worker_started) {
        pthread_mutex_unlock(&g_life_lock);
        return;
    }
    __atomic_store_n(&g_running, 0, __ATOMIC_RELEASE);
#ifdef GPBRIDGE_HOST_TEST
    pthread_mutex_lock(&g_pause_lock);
    g_pause_req = 0;
    pthread_cond_broadcast(&g_pause_cv);
    pthread_mutex_unlock(&g_pause_lock);
#endif
    pthread_mutex_lock(&g_q_lock);
    pthread_cond_broadcast(&g_q_space_cv);
    pthread_mutex_unlock(&g_q_lock);
    wake_worker();
    pthread_join(g_worker_th, NULL);
    g_worker_started = 0;
    int efd = __atomic_exchange_n(&g_wake_efd, -1, __ATOMIC_ACQ_REL);
    if (efd >= 0) close(efd);
    pthread_mutex_unlock(&g_life_lock);
}

GP_API int gp_register_instance(const char *inst_id, const char *vinput_dir) {
    if (!inst_id || !inst_id[0] || !vinput_dir || !vinput_dir[0]) return 0;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_REGISTER_INST;
    snprintf(cmd.str1, sizeof(cmd.str1), "%s", inst_id);
    snprintf(cmd.str2, sizeof(cmd.str2), "%s", vinput_dir);
    return enqueue_sync(&cmd, 0);
}

GP_API void gp_unregister_instance(const char *inst_id) {
    if (!inst_id || !inst_id[0]) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_UNREGISTER_INST;
    snprintf(cmd.str1, sizeof(cmd.str1), "%s", inst_id);
    (void)enqueue_sync(&cmd, 0);
}

GP_API void gp_set_focused_instance(const char *inst_id) {
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SET_FOCUS;
    if (inst_id && inst_id[0]) {
        snprintf(cmd.str1, sizeof(cmd.str1), "%s", inst_id);
    }
    (void)enqueue_async(&cmd, 0);
}

GP_API int gp_add_device(int32_t android_dev_id, const char *name,
                         int32_t caps, int32_t flat_x, int32_t flat_y) {
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_ADD_DEV;
    cmd.iarg1 = android_dev_id;
    cmd.iarg2 = caps;
    cmd.iarg3 = flat_x;
    cmd.iarg4 = flat_y;
    if (name && name[0]) {
        snprintf(cmd.str2, sizeof(cmd.str2), "%s", name);
    }
    return enqueue_sync(&cmd, -1);
}

GP_API void gp_remove_device(int32_t slot) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_REMOVE_DEV;
    cmd.slot = slot;
    (void)enqueue_sync(&cmd, 0);
}

GP_API void gp_send_button(int32_t slot, int32_t linux_code, int32_t value) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SEND_BUTTON;
    cmd.slot = slot;
    cmd.iarg1 = linux_code;
    cmd.iarg2 = value ? 1 : 0;
    (void)enqueue_async(&cmd, 1);
}

GP_API void gp_send_axis(int32_t slot, int32_t linux_abs_code, int32_t value) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SEND_AXIS;
    cmd.slot = slot;
    cmd.iarg1 = linux_abs_code;
    cmd.iarg2 = value;
    (void)enqueue_async(&cmd, 1);
}

GP_API void gp_send_sync(int32_t slot) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SEND_SYNC;
    cmd.slot = slot;
    (void)enqueue_async(&cmd, 1);
}

GP_API void gp_send_frame(int32_t slot, const int32_t *types, const int32_t *codes,
                          const int32_t *values, int32_t count) {
    if (slot < 0 || slot >= GP_MAX_DEVICES || !types || !codes || !values || count <= 0) return;
    int32_t off = 0;
    while (off < count) {
        int32_t chunk = count - off;
        if (chunk > GP_MAX_FRAME_EVENTS) chunk = GP_MAX_FRAME_EVENTS;
        struct gp_cmd cmd;
        memset(&cmd, 0, sizeof(cmd));
        cmd.type = CMD_SEND_FRAME;
        cmd.slot = slot;
        cmd.frame_count = chunk;
        for (int32_t i = 0; i < chunk; i++) {
            cmd.frame[i].type = (uint16_t)types[off + i];
            cmd.frame[i].code = (uint16_t)codes[off + i];
            cmd.frame[i].value = values[off + i];
        }
        (void)enqueue_async(&cmd, 1);
        off += chunk;
    }
}

GP_API void gp_neutralize_slot(int32_t slot) {
    if (slot < 0 || slot >= GP_MAX_DEVICES) return;
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_NEUTRALIZE_SLOT;
    cmd.slot = slot;
    (void)enqueue_async(&cmd, 0);
}

GP_API void gp_stop_all_rumble(void) {
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_STOP_ALL_RUMBLE;
    (void)enqueue_async(&cmd, 0);
}

#ifdef GPBRIDGE_HOST_TEST
void gp_test_sync(void) {
    /* Two consecutive barriers ensure one full poll() + Pass 3..6 cycle completes. */
    for (int i = 0; i < 2; i++) {
        struct gp_cmd cmd;
        memset(&cmd, 0, sizeof(cmd));
        cmd.type = CMD_SYNC_BARRIER;
        (void)enqueue_sync(&cmd, 0);
    }
}

void gp_test_pause(void) {
    pthread_mutex_lock(&g_pause_lock);
    g_pause_req = 1;
    pthread_mutex_unlock(&g_pause_lock);
    struct gp_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_TEST_PAUSE;
    if (!enqueue_async(&cmd, 0)) {
        pthread_mutex_lock(&g_pause_lock);
        g_pause_req = 0;
        pthread_mutex_unlock(&g_pause_lock);
        return;
    }
    pthread_mutex_lock(&g_pause_lock);
    while (!g_worker_paused && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        pthread_cond_wait(&g_pause_cv, &g_pause_lock);
    }
    pthread_mutex_unlock(&g_pause_lock);
}

void gp_test_resume(void) {
    pthread_mutex_lock(&g_pause_lock);
    g_pause_req = 0;
    pthread_cond_broadcast(&g_pause_cv);
    while (g_worker_paused && __atomic_load_n(&g_running, __ATOMIC_ACQUIRE)) {
        pthread_cond_wait(&g_pause_cv, &g_pause_lock);
    }
    pthread_mutex_unlock(&g_pause_lock);
}
#endif

/* ---- Frozen JNI exports on today.honkai.oronix.GamepadServer ---- */
#ifndef GPBRIDGE_HOST_TEST

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_GamepadServer_nativeStart(JNIEnv *env, jclass cls) {
    pthread_mutex_lock(&g_life_lock);
    if (!g_jvm) {
        (*env)->GetJavaVM(env, &g_jvm);
    }
    if (!g_cls && cls) {
        g_cls = (*env)->NewGlobalRef(env, cls);
        if (g_cls) {
            g_mid_rumble = (*env)->GetStaticMethodID(env, g_cls, "onNativeRumble", "(IIII)V");
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                g_mid_rumble = NULL;
            }
        }
    }
    pthread_mutex_unlock(&g_life_lock);
    return gp_start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeStop(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    gp_stop();
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_GamepadServer_nativeRegisterInstance(JNIEnv *env, jclass cls,
                                                              jstring instId, jstring vinputDir) {
    (void)cls;
    if (!instId || !vinputDir) return JNI_FALSE;
    const char *id = (*env)->GetStringUTFChars(env, instId, NULL);
    const char *dir = (*env)->GetStringUTFChars(env, vinputDir, NULL);
    int ok = 0;
    if (id && dir) {
        ok = gp_register_instance(id, dir);
    }
    if (id) (*env)->ReleaseStringUTFChars(env, instId, id);
    if (dir) (*env)->ReleaseStringUTFChars(env, vinputDir, dir);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeUnregisterInstance(JNIEnv *env, jclass cls,
                                                                jstring instId) {
    (void)cls;
    if (!instId) return;
    const char *id = (*env)->GetStringUTFChars(env, instId, NULL);
    if (id) {
        gp_unregister_instance(id);
        (*env)->ReleaseStringUTFChars(env, instId, id);
    }
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeSetFocusedInstance(JNIEnv *env, jclass cls,
                                                                jstring instId) {
    (void)cls;
    if (!instId) {
        gp_set_focused_instance("");
        return;
    }
    const char *id = (*env)->GetStringUTFChars(env, instId, NULL);
    if (id) {
        gp_set_focused_instance(id);
        (*env)->ReleaseStringUTFChars(env, instId, id);
    }
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_GamepadServer_nativeAddDevice(JNIEnv *env, jclass cls,
                                                       jint androidDevId, jstring name,
                                                       jint caps, jint flatX, jint flatY) {
    (void)cls;
    const char *cname = name ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
    int slot = gp_add_device((int32_t)androidDevId, cname, (int32_t)caps, (int32_t)flatX, (int32_t)flatY);
    if (cname) (*env)->ReleaseStringUTFChars(env, name, cname);
    return (jint)slot;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeRemoveDevice(JNIEnv *env, jclass cls, jint slot) {
    (void)env;
    (void)cls;
    gp_remove_device((int32_t)slot);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeSendButton(JNIEnv *env, jclass cls,
                                                        jint slot, jint linuxCode, jint value) {
    (void)env;
    (void)cls;
    gp_send_button((int32_t)slot, (int32_t)linuxCode, (int32_t)value);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeSendAxis(JNIEnv *env, jclass cls,
                                                      jint slot, jint linuxAbsCode, jint value) {
    (void)env;
    (void)cls;
    gp_send_axis((int32_t)slot, (int32_t)linuxAbsCode, (int32_t)value);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeSendSync(JNIEnv *env, jclass cls, jint slot) {
    (void)env;
    (void)cls;
    gp_send_sync((int32_t)slot);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeSendFrame(JNIEnv *env, jclass cls, jint slot,
                                                       jintArray types, jintArray codes,
                                                       jintArray values, jint count) {
    (void)cls;
    if (!types || !codes || !values || count <= 0) return;
    jsize len_t = (*env)->GetArrayLength(env, types);
    jsize len_c = (*env)->GetArrayLength(env, codes);
    jsize len_v = (*env)->GetArrayLength(env, values);
    int32_t n = (int32_t)count;
    if (n > (int32_t)len_t) n = (int32_t)len_t;
    if (n > (int32_t)len_c) n = (int32_t)len_c;
    if (n > (int32_t)len_v) n = (int32_t)len_v;
    if (n <= 0) return;

    jint buf_t[GP_MAX_FRAME_EVENTS];
    jint buf_c[GP_MAX_FRAME_EVENTS];
    jint buf_v[GP_MAX_FRAME_EVENTS];
    int32_t off = 0;
    while (off < n) {
        int32_t chunk = n - off;
        if (chunk > GP_MAX_FRAME_EVENTS) chunk = GP_MAX_FRAME_EVENTS;
        (*env)->GetIntArrayRegion(env, types, (jsize)off, (jsize)chunk, buf_t);
        (*env)->GetIntArrayRegion(env, codes, (jsize)off, (jsize)chunk, buf_c);
        (*env)->GetIntArrayRegion(env, values, (jsize)off, (jsize)chunk, buf_v);
        gp_send_frame((int32_t)slot, (const int32_t *)buf_t, (const int32_t *)buf_c,
                      (const int32_t *)buf_v, chunk);
        off += chunk;
    }
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeNeutralizeSlot(JNIEnv *env, jclass cls, jint slot) {
    (void)env;
    (void)cls;
    gp_neutralize_slot((int32_t)slot);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_GamepadServer_nativeStopAllRumble(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    gp_stop_all_rumble();
}

#endif /* !GPBRIDGE_HOST_TEST */
