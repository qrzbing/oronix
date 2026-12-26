#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#ifndef PTYBRIDGE_HOST_TEST
#include <jni.h>
#endif
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/api-level.h>
#include <sys/system_properties.h>
#endif

#ifndef SYS_close_range
#ifdef __NR_close_range
#define SYS_close_range __NR_close_range
#else
#define SYS_close_range 436
#endif
#endif

extern char **environ;

#define MAX_BINDS 128
#define MAX_RO_WRITABLES 128
#define RECV_MAX_FDS 16

static ssize_t recv_unix_fds(int sock_fd, uint8_t *buf, size_t len,
                             int *out_fds, int max_fds, int *out_nfds) {
    if (out_nfds) *out_nfds = 0;
    if (sock_fd < 0 || !buf || len == 0) {
        errno = EINVAL;
        return -1;
    }
    if (max_fds < 0) max_fds = 0;
    if (max_fds > RECV_MAX_FDS) max_fds = RECV_MAX_FDS;

    struct iovec iov = { .iov_base = buf, .iov_len = len };
    union {
        char buf[CMSG_SPACE(RECV_MAX_FDS * sizeof(int))];
        struct cmsghdr align;
    } ctrl;
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = ctrl.buf;
    msg.msg_controllen = sizeof(ctrl.buf);

    ssize_t n;
    do {
        n = recvmsg(sock_fd, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n < 0) return -1;

    int nfds = 0;
    int overflow = 0;
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm != NULL; cm = CMSG_NXTHDR(&msg, cm)) {
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
            size_t hdr_len = (size_t)CMSG_LEN(0);
            size_t cmsg_len = (size_t)cm->cmsg_len;
            size_t data_len = cmsg_len > hdr_len ? (cmsg_len - hdr_len) : 0;
            int cnt = (int)(data_len / sizeof(int));
            const unsigned char *p = CMSG_DATA(cm);
            for (int i = 0; i < cnt; i++) {
                int fd = -1;
                memcpy(&fd, p + (size_t)i * sizeof(int), sizeof(int));
                if (fd < 0) continue;
                if (n == 0 || !out_fds) {
                    close(fd);
                } else if (nfds < max_fds) {
                    out_fds[nfds++] = fd;
                } else {
                    close(fd);
                    overflow = 1;
                }
            }
        }
    }
    if (overflow || (msg.msg_flags & MSG_CTRUNC)) {
        for (int i = 0; i < nfds; i++) close(out_fds[i]);
        if (out_nfds) *out_nfds = 0;
        errno = EMSGSIZE;
        return -1;
    }
    if (out_nfds) *out_nfds = nfds;
    return n;
}

#define UNIX_PKT_MAX_JNI_LEN (4 * 1024 * 1024)

static int clamp_unix_timeout_ms(int timeout_ms) {
    if (timeout_ms < 100) return 100;
    if (timeout_ms > 120000) return 120000;
    return timeout_ms;
}

static int listen_unix_seqpacket(const char *socket_path) {
    if (!socket_path || socket_path[0] == '\0') return -EINVAL;
    size_t len = strlen(socket_path);
    if (len >= PATH_MAX) return -ENAMETOOLONG;
    if (socket_path[len - 1] == '/') return -EINVAL;

    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;

    if (len < sizeof(un.sun_path)) {
        (void)unlink(socket_path);
        memcpy(un.sun_path, socket_path, len + 1);
        socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
        if (bind(fd, (struct sockaddr *)&un, slen) != 0) {
            int err = errno;
            close(fd);
            return -err;
        }
        if (chmod(socket_path, 0600) != 0 || listen(fd, 32) != 0) {
            int err = errno;
            (void)unlink(socket_path);
            close(fd);
            return -err;
        }
        return fd;
    }

    const char *slash = strrchr(socket_path, '/');
    if (!slash || slash[1] == '\0') {
        close(fd);
        return -ENAMETOOLONG;
    }
    const char *base = slash + 1;
    size_t dir_len = (slash == socket_path) ? 1 : (size_t)(slash - socket_path);
    char dir[PATH_MAX];
    memcpy(dir, socket_path, dir_len);
    dir[dir_len] = '\0';

    int dfd = open(dir, O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (dfd < 0) {
        int err = errno;
        close(fd);
        return -err;
    }
    (void)unlinkat(dfd, base, 0);

    int pn = snprintf(un.sun_path, sizeof(un.sun_path), "/proc/self/fd/%d/%s", dfd, base);
    if (pn <= 0 || (size_t)pn >= sizeof(un.sun_path)) {
        close(dfd);
        close(fd);
        return -ENAMETOOLONG;
    }
    socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)pn + 1);
    if (bind(fd, (struct sockaddr *)&un, slen) != 0) {
        int err = errno;
        close(dfd);
        close(fd);
        return -err;
    }
    if (fchmodat(dfd, base, 0600, 0) != 0 || listen(fd, 32) != 0) {
        int err = errno;
        (void)unlinkat(dfd, base, 0);
        close(dfd);
        close(fd);
        return -err;
    }
    close(dfd);
    return fd;
}

static int create_wake_pipe(int out_fds[2]) {
    if (!out_fds) return -EINVAL;
    if (pipe2(out_fds, O_NONBLOCK | O_CLOEXEC) != 0) return -errno;
    return 0;
}

static int accept_unix_client(int listen_fd, int cancel_read_fd) {
    if (listen_fd < 0) return -1;
    for (;;) {
        struct pollfd pfds[2];
        pfds[0].fd = listen_fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        nfds_t nfds = 1;
        if (cancel_read_fd >= 0) {
            pfds[1].fd = cancel_read_fd;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            nfds = 2;
        }

        int pr = poll(pfds, nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (cancel_read_fd >= 0 &&
            (pfds[1].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            return -2;
        }
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            return -1;
        }
        if (pfds[0].revents & POLLIN) {
            int cfd = accept4(listen_fd, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) return cfd;
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK || errno == ECONNABORTED) {
                continue;
            }
            return -1;
        }
    }
}

static int recv_unix_packet(int client_fd, uint8_t *buf, size_t len, int timeout_ms) {
    if (client_fd < 0 || !buf || len == 0 || len > (size_t)INT_MAX) return -1;
    int tms = clamp_unix_timeout_ms(timeout_ms);
    struct timeval tv;
    tv.tv_sec = tms / 1000;
    tv.tv_usec = (tms % 1000) * 1000;
    if (setsockopt(client_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) != 0) {
        return -1;
    }

    ssize_t n;
    do {
        n = recv(client_fd, buf, len, MSG_TRUNC);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        return (errno == EAGAIN || errno == EWOULDBLOCK) ? -2 : -1;
    }
    if (n == 0) return 0;
    if ((size_t)n > len) return -2;
    return (int)n;
}

static int send_unix_packet_with_fd(int client_fd, const uint8_t *buf, size_t len,
                                    int fd_to_send, int timeout_ms) {
    if (client_fd < 0 || !buf || len == 0 || len > (size_t)INT_MAX) return -EINVAL;
    int tms = clamp_unix_timeout_ms(timeout_ms);
    struct timeval tv;
    tv.tv_sec = tms / 1000;
    tv.tv_usec = (tms % 1000) * 1000;
    if (setsockopt(client_fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) != 0) {
        return -errno;
    }

    struct iovec iov = { .iov_base = (void *)buf, .iov_len = len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } ctrl;
    if (fd_to_send >= 0) {
        memset(&ctrl, 0, sizeof(ctrl));
        msg.msg_control = ctrl.buf;
        msg.msg_controllen = sizeof(ctrl.buf);
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &fd_to_send, sizeof(int));
    }

    ssize_t n;
    do {
        n = sendmsg(client_fd, &msg, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    if (n < 0) return -errno;
    return (int)n;
}

static int send_unix_packet_nowait(int client_fd, const uint8_t *buf, size_t len) {
    if (client_fd < 0 || !buf || len == 0 || len > (size_t)INT_MAX) return -EINVAL;
    ssize_t n;
    do {
        n = send(client_fd, buf, len, MSG_DONTWAIT | MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    if (n < 0) return -errno;
    return (int)n;
}

#ifndef PTYBRIDGE_HOST_TEST
static int copy_binds(JNIEnv *env, jobjectArray jBinds, char *binds[MAX_BINDS]) {
    int nbinds = 0;
    if (!jBinds) return 0;
    jsize n = (*env)->GetArrayLength(env, jBinds);
    if (n > MAX_BINDS) n = MAX_BINDS;
    for (jsize i = 0; i < n; i++) {
        jstring jb = (jstring)(*env)->GetObjectArrayElement(env, jBinds, i);
        if (!jb) continue;
        const char *s = (*env)->GetStringUTFChars(env, jb, NULL);
        if (s) {
            if (s[0] != '\0') {
                char *dup = strdup(s);
                if (dup) binds[nbinds++] = dup;
            }
            (*env)->ReleaseStringUTFChars(env, jb, s);
        }
        (*env)->DeleteLocalRef(env, jb);
    }
    return nbinds;
}

static void free_binds(char *binds[MAX_BINDS], int nbinds) {
    for (int i = 0; i < nbinds; i++) free(binds[i]);
}
#endif /* !PTYBRIDGE_HOST_TEST */

static int g_pulse_port = 0;

static int find_runtime_dir(char *binds[MAX_BINDS], int nbinds, char out[4096], size_t *out_len) {
    const char *suf = ":/run/user/0";
    size_t slen = strlen(suf);
    for (int i = 0; i < nbinds; i++) {
        size_t blen = strlen(binds[i]);
        if (blen > slen && strcmp(binds[i] + blen - slen, suf) == 0) {
            size_t hlen = blen - slen;
            if (hlen + 32 > 4096) return 0;
            memcpy(out, binds[i], hlen);
            out[hlen] = '\0';
            if (out_len) *out_len = hlen;
            return 1;
        }
    }
    return 0;
}

static void format_pulse_server(char out[32], char *binds[MAX_BINDS], int nbinds) {
    out[0] = '\0';
    int port = __atomic_load_n(&g_pulse_port, __ATOMIC_ACQUIRE);
    if (port <= 0 || port > 65535) return;
    /* Only expose PULSE_SERVER when /run/user/0 (holding pulse-cookie) is bind-mounted. */
    char rt[4096];
    if (find_runtime_dir(binds, nbinds, rt, NULL)) {
        snprintf(out, 32, "tcp:127.0.0.1:%d", port);
    }
}

static int has_session_bus(char *binds[MAX_BINDS], int nbinds) {
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return 0;
    memcpy(path + hlen, "/bus", 5);
    struct stat st;
    return lstat(path, &st) == 0 && S_ISSOCK(st.st_mode);
}

static int has_wl_dmabuf(char *binds[MAX_BINDS], int nbinds) {
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return 0;
    memcpy(path + hlen, "/wl-dmabuf", 11);
    struct stat st;
    return lstat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static int has_usb_sdl_hid(char *binds[MAX_BINDS], int nbinds) {
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return 0;
    memcpy(path + hlen, "/usb-sdl-hid", 13);
    struct stat st;
    return lstat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static void read_xwayland_display(char out[16], char *binds[MAX_BINDS], int nbinds) {
    out[0] = '\0';
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return;
    memcpy(path + hlen, "/xwayland-display", 18);
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return;
    char buf[16];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 1) return;
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) n--;
    if (n < 2 || n > 5 || buf[0] != ':') return;
    for (ssize_t i = 1; i < n; i++) {
        if (buf[i] < '0' || buf[i] > '9') return;
    }
    memcpy(out, buf, (size_t)n);
    out[n] = '\0';
}

static void read_vk_icd(char out[1024], const char *rootfs) {
    out[0] = '\0';
    if (!rootfs || rootfs[0] != '/') return;
    char path[PATH_MAX];
    int plen = snprintf(path, sizeof(path), "%s/etc/oronix/vk-icd", rootfs);
    if (plen <= 0 || (size_t)plen >= sizeof(path)) return;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return;
    }
    char buf[1025];
    ssize_t n;
    do {
        n = read(fd, buf, sizeof(buf));
    } while (n < 0 && errno == EINTR);
    close(fd);
    if (n <= 0 || n >= (ssize_t)sizeof(buf)) return;
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) n--;
    if (n <= 0 || n >= 1024 || buf[0] != '/') return;
    for (ssize_t i = 0; i < n; i++) {
        unsigned char c = (unsigned char)buf[i];
        if (c <= 0x20 || c >= 0x7f) return;
    }
    memcpy(out, buf, (size_t)n);
    out[n] = '\0';
}

static int has_custom_vk_icd_marker(const char *rootfs) {
    if (!rootfs || rootfs[0] != '/') return 0;
    char path[PATH_MAX];
    int plen = snprintf(path, sizeof(path), "%s/etc/oronix/vk-icd-custom", rootfs);
    if (plen <= 0 || (size_t)plen >= sizeof(path)) return 0;
    struct stat st;
    return lstat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static int ascii_ci_starts_with(const char *s, size_t len, const char *pfx) {
    size_t i = 0;
    while (pfx[i] != '\0') {
        if (i >= len) return 0;
        unsigned char a = (unsigned char)s[i];
        unsigned char b = (unsigned char)pfx[i];
        if (a >= 'A' && a <= 'Z') a = (unsigned char)(a - 'A' + 'a');
        if (b >= 'A' && b <= 'Z') b = (unsigned char)(b - 'A' + 'a');
        if (a != b) return 0;
        i++;
    }
    return 1;
}

static int is_software_vk_icd(const char *spec) {
    if (!spec || spec[0] == '\0') return 0;
    const char *p = spec;
    int saw_any = 0;
    while (*p) {
        const char *seg = p;
        while (*p && *p != ':') p++;
        size_t slen = (size_t)(p - seg);
        if (slen > 0) {
            saw_any = 1;
            const char *base = seg;
            for (size_t i = 0; i < slen; i++) {
                if (seg[i] == '/') base = seg + i + 1;
            }
            size_t blen = (size_t)((seg + slen) - base);
            if (!ascii_ci_starts_with(base, blen, "lvp_") &&
                !ascii_ci_starts_with(base, blen, "lvp.") &&
                !ascii_ci_starts_with(base, blen, "swrast")) {
                return 0;
            }
        }
        if (*p == ':') p++;
    }
    return saw_any;
}

static void resolve_spawn_vk_icd(char out[1024], const char *rootfs,
                                 char *binds[MAX_BINDS], int nbinds) {
    out[0] = '\0';
    read_vk_icd(out, rootfs);
    if (out[0] == '\0') return;
    if (!has_custom_vk_icd_marker(rootfs) && !has_wl_dmabuf(binds, nbinds) && !is_software_vk_icd(out)) {
        out[0] = '\0';
    }
}

struct child_env {
    char **items;
    size_t len;
    size_t cap;
};

static void child_env_free(struct child_env *e) {
    if (!e || !e->items) return;
    for (size_t i = 0; i < e->len; i++) free(e->items[i]);
    free(e->items);
    e->items = NULL;
    e->len = 0;
    e->cap = 0;
}

static void free_child_envp(char **envp) {
    if (!envp) return;
    for (size_t i = 0; envp[i]; i++) free(envp[i]);
    free(envp);
}

static int child_env_ensure(struct child_env *e, size_t need) {
    if (need <= e->cap) return 0;
    size_t nc = e->cap ? e->cap : 32;
    while (nc < need) {
        if (nc > SIZE_MAX / 2 / sizeof(char *)) return -1;
        nc *= 2;
    }
    char **ni = realloc(e->items, nc * sizeof(char *));
    if (!ni) return -1;
    e->items = ni;
    e->cap = nc;
    return 0;
}

static int env_entry_matches(const char *entry, const char *key, size_t klen) {
    return entry && strncmp(entry, key, klen) == 0 && entry[klen] == '=';
}

static void child_env_unset(struct child_env *e, const char *key) {
    size_t klen = strlen(key);
    size_t dst = 0;
    for (size_t src = 0; src < e->len; src++) {
        if (env_entry_matches(e->items[src], key, klen)) {
            free(e->items[src]);
        } else {
            e->items[dst++] = e->items[src];
        }
    }
    e->len = dst;
    if (e->items) e->items[e->len] = NULL;
}

static int child_env_set(struct child_env *e, const char *key, const char *val, int overwrite) {
    if (!key || !val || key[0] == '\0') return -1;
    size_t klen = strlen(key);
    size_t vlen = strlen(val);
    size_t first = (size_t)-1;
    for (size_t i = 0; i < e->len; i++) {
        if (env_entry_matches(e->items[i], key, klen)) {
            if (!overwrite) return 0;
            if (first == (size_t)-1) first = i;
        }
    }
    char *kv = malloc(klen + 1 + vlen + 1);
    if (!kv) return -1;
    memcpy(kv, key, klen);
    kv[klen] = '=';
    memcpy(kv + klen + 1, val, vlen + 1);
    if (first != (size_t)-1) {
        free(e->items[first]);
        e->items[first] = kv;
        size_t dst = first + 1;
        for (size_t src = first + 1; src < e->len; src++) {
            if (env_entry_matches(e->items[src], key, klen)) {
                free(e->items[src]);
            } else {
                e->items[dst++] = e->items[src];
            }
        }
        e->len = dst;
        e->items[e->len] = NULL;
        return 0;
    }
    if (child_env_ensure(e, e->len + 2) != 0) {
        free(kv);
        return -1;
    }
    e->items[e->len++] = kv;
    e->items[e->len] = NULL;
    return 0;
}

/* Build child envp in parent BEFORE fork() so post-fork child never touches heap locks (setenv/malloc UB). */
static char **build_child_envp(const char *pulse_server, int has_bus,
                               const char *xdisplay, const char *vk_icd,
                               int has_sdl_hid_libusb) {
    struct child_env e = { NULL, 0, 0 };
    if (child_env_ensure(&e, 32) != 0) return NULL;
    e.items[0] = NULL;

    if (environ) {
        for (char **ep = environ; *ep; ep++) {
            if (child_env_ensure(&e, e.len + 2) != 0) goto oom;
            char *dup = strdup(*ep);
            if (!dup) goto oom;
            e.items[e.len++] = dup;
            e.items[e.len] = NULL;
        }
    }

    if (child_env_set(&e, "TERM", "xterm-256color", 1) != 0) goto oom;
    if (child_env_set(&e, "XDG_RUNTIME_DIR", "/run/user/0", 1) != 0) goto oom;
    if (child_env_set(&e, "WAYLAND_DISPLAY", "wayland-0", 1) != 0) goto oom;
    if (child_env_set(&e, "SDL_JOYSTICK_DISABLE_UDEV", "1", 0) != 0) goto oom;
    if (child_env_set(&e, "SDL_HINT_HIDAPI_LIBUSB", has_sdl_hid_libusb ? "1" : "0", 0) != 0) goto oom;
    if (child_env_set(&e, "APPIMAGE_EXTRACT_AND_RUN", "1", 0) != 0) goto oom;
    if (pulse_server && pulse_server[0] != '\0') {
        if (child_env_set(&e, "PULSE_SERVER", pulse_server, 1) != 0) goto oom;
        if (child_env_set(&e, "PULSE_COOKIE", "/run/user/0/pulse-cookie", 1) != 0) goto oom;
        /* Oronix only bridges PulseAudio; skip PipeWire probing in OpenAL Soft. */
        if (child_env_set(&e, "ALSOFT_DRIVERS", "pulse,null", 0) != 0) goto oom;
    }
    if (has_bus) {
        if (child_env_set(&e, "DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/0/bus", 1) != 0) goto oom;
        /* PortalBridge does not run org.a11y.Bus / at-spi-bus-launcher. */
        if (child_env_set(&e, "NO_AT_BRIDGE", "1", 0) != 0) goto oom;
        if (child_env_set(&e, "GTK_A11Y", "none", 0) != 0) goto oom;
    } else {
        child_env_unset(&e, "DBUS_SESSION_BUS_ADDRESS");
    }
    if (xdisplay && xdisplay[0] != '\0') {
        if (child_env_set(&e, "DISPLAY", xdisplay, 1) != 0) goto oom;
        /* xwayland-satellite is non-reparenting; without this OpenJDK AWT ignores WM resizes. */
        if (child_env_set(&e, "_JAVA_AWT_WM_NONREPARENTING", "1", 0) != 0) goto oom;
    } else {
        child_env_unset(&e, "DISPLAY");
    }
    if (vk_icd && vk_icd[0] != '\0') {
        if (child_env_set(&e, "VK_DRIVER_FILES", vk_icd, 1) != 0) goto oom;
        if (child_env_set(&e, "VK_ICD_FILENAMES", vk_icd, 1) != 0) goto oom;
    } else {
        child_env_unset(&e, "VK_DRIVER_FILES");
        child_env_unset(&e, "VK_ICD_FILENAMES");
    }
    return e.items;

oom:
    child_env_free(&e);
    return NULL;
}

static const char *exec_errno_label(int err) {
    switch (err) {
        case ENOEXEC: return "ENOEXEC";
        case ENOENT:  return "ENOENT";
        case EACCES:  return "EACCES";
        case ENOMEM:  return "ENOMEM";
        case E2BIG:   return "E2BIG";
        case EPERM:   return "EPERM";
        case ELOOP:   return "ELOOP";
        case EISDIR:  return "EISDIR";
        case ENOTDIR: return "ENOTDIR";
#ifdef ELIBBAD
        case ELIBBAD: return "ELIBBAD";
#endif
        default:      return NULL;
    }
}

static size_t append_str_safe(char *dst, size_t cap, size_t pos, const char *s) {
    if (!dst || !s || cap == 0 || pos >= cap) return pos;
    while (*s && pos < cap) dst[pos++] = *s++;
    return pos;
}

static size_t append_int_safe(char *dst, size_t cap, size_t pos, int val) {
    if (!dst || cap == 0 || pos >= cap) return pos;
    unsigned int u;
    if (val < 0) {
        dst[pos++] = '-';
        u = (unsigned int)(-(val + 1)) + 1U;
    } else {
        u = (unsigned int)val;
    }
    char digits[16];
    size_t n = 0;
    do {
        digits[n++] = (char)('0' + (u % 10U));
        u /= 10U;
    } while (u > 0 && n < sizeof(digits));
    while (n > 0 && pos < cap) dst[pos++] = digits[--n];
    return pos;
}

/* Async-signal-safe execve failure message formatter (zero stdio/malloc/strerror). */
static size_t format_exec_error(char *buf, size_t cap, int err) {
    if (!buf || cap == 0) return 0;
    size_t pos = 0;
    pos = append_str_safe(buf, cap, pos, "ptybridge: execve libjanux.so failed (errno=");
    pos = append_int_safe(buf, cap, pos, err);
    const char *label = exec_errno_label(err);
    if (label) {
        pos = append_str_safe(buf, cap, pos, ", ");
        pos = append_str_safe(buf, cap, pos, label);
    }
    pos = append_str_safe(buf, cap, pos, ")\n");
    return pos;
}

static int is_path_prefix(const char *path, size_t plen, const char *pfx) {
    size_t flen = strlen(pfx);
    if (plen < flen) return 0;
    if (memcmp(path, pfx, flen) != 0) return 0;
    return plen == flen || path[flen] == '/';
}

static int path_has_dot_component(const char *path, size_t plen) {
    size_t i = 0;
    while (i < plen) {
        while (i < plen && path[i] == '/') i++;
        size_t start = i;
        while (i < plen && path[i] != '/') i++;
        size_t clen = i - start;
        if (clen == 1 && path[start] == '.') return 1;
        if (clen == 2 && path[start] == '.' && path[start + 1] == '.') return 1;
    }
    return 0;
}

static int is_valid_home_user_for_w(const char *user) {
    if (!user || user[0] == '\0' || strcmp(user, "root") == 0) return 0;
    size_t len = strlen(user);
    if (len > 32) return 0;
    for (size_t i = 0; i < len; i++) {
        char c = user[i];
        int ok = (c >= 'a' && c <= 'z') || c == '_' ||
                 (i > 0 && ((c >= '0' && c <= '9') || c == '-'));
        if (!ok) return 0;
    }
    return 1;
}

/* Whitelist custom user bind mounts (e.g. /sdcard, /work) under non-root --ro-root mode
 * while keeping system, /nix, device, and already-covered base writable paths protected/deduped. */
static int should_auto_writable_bind(const char *guest, size_t glen, const char *home_path) {
    if (!guest || glen < 2 || guest[0] != '/') return 0;
    if (path_has_dot_component(guest, glen)) return 0;

    static const char *const protected_prefixes[] = {
        "/nix", "/dev", "/sys", "/proc", "/run",
        "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64", "/root"
    };
    for (size_t i = 0; i < sizeof(protected_prefixes) / sizeof(protected_prefixes[0]); i++) {
        if (is_path_prefix(guest, glen, protected_prefixes[i])) return 0;
    }

    if (is_path_prefix(guest, glen, "/tmp") ||
        is_path_prefix(guest, glen, "/var/tmp") ||
        is_path_prefix(guest, glen, "/mnt") ||
        (home_path && home_path[0] == '/' && is_path_prefix(guest, glen, home_path))) {
        return 0;
    }
    return 1;
}

static void free_child_argv(char **argv) {
    if (!argv) return;
    for (size_t i = 0; argv[i]; i++) free(argv[i]);
    free(argv);
}

static int argv_push(char ***arr, size_t *len, size_t *cap, const char *s, size_t slen) {
    if (*len + 2 > *cap) {
        size_t nc = *cap ? (*cap * 2) : 32;
        while (nc < *len + 2) {
            if (nc > SIZE_MAX / 2 / sizeof(char *)) return -1;
            nc *= 2;
        }
        char **na = realloc(*arr, nc * sizeof(char *));
        if (!na) return -1;
        *arr = na;
        *cap = nc;
    }
    char *copy = malloc(slen + 1);
    if (!copy) return -1;
    memcpy(copy, s, slen);
    copy[slen] = '\0';
    (*arr)[(*len)++] = copy;
    (*arr)[*len] = NULL;
    return 0;
}

static int argv_push_cstr(char ***arr, size_t *len, size_t *cap, const char *s) {
    return argv_push(arr, len, cap, s, strlen(s));
}

/* Build janux argv in parent BEFORE fork() so post-fork child stays purely async-signal-safe. */
static char **build_janux_argv(const char *janux, const char *rootfs, const char *shell,
                               const char *cmd, char *const *binds, int nbinds,
                               int fake_root, const char *user) {
    if (!janux || !rootfs || !shell) return NULL;
    if (nbinds < 0) nbinds = 0;
    if (nbinds > MAX_BINDS) nbinds = MAX_BINDS;

    char **argv = NULL;
    size_t len = 0, cap = 0;
    if (argv_push_cstr(&argv, &len, &cap, janux) != 0) goto oom;

    if (!fake_root) {
        if (argv_push_cstr(&argv, &len, &cap, "--no-fake-root") != 0) goto oom;
        if (user && user[0] != '\0') {
            if (argv_push_cstr(&argv, &len, &cap, "--user") != 0) goto oom;
            if (argv_push_cstr(&argv, &len, &cap, user) != 0) goto oom;
        }

        char home_path[64];
        if (is_valid_home_user_for_w(user)) {
            snprintf(home_path, sizeof(home_path), "/home/%s", user);
        } else {
            memcpy(home_path, "/root", 6);
        }

        if (argv_push_cstr(&argv, &len, &cap, "--ro-root") != 0) goto oom;

        const char *w_seen[MAX_RO_WRITABLES];
        size_t w_seen_len[MAX_RO_WRITABLES];
        int nw = 0;
        const char *base_w[] = { "/tmp", "/var/tmp", "/run/user/0", home_path, "/mnt" };
        for (size_t i = 0; i < sizeof(base_w) / sizeof(base_w[0]); i++) {
            size_t bl = strlen(base_w[i]);
            if (argv_push_cstr(&argv, &len, &cap, "-w") != 0) goto oom;
            if (argv_push(&argv, &len, &cap, base_w[i], bl) != 0) goto oom;
            if (nw < MAX_RO_WRITABLES) {
                w_seen[nw] = argv[len - 1];
                w_seen_len[nw] = bl;
                nw++;
            }
        }

        if (binds) {
            for (int i = 0; i < nbinds && nw < MAX_RO_WRITABLES; i++) {
                if (!binds[i] || binds[i][0] == '\0') continue;
                const char *colon = strchr(binds[i], ':');
                const char *guest;
                size_t glen;
                if (colon) {
                    guest = colon + 1;
                    const char *colon2 = strchr(guest, ':');
                    if (colon2) {
                        /* Only explicit :rw may be auto-whitelisted; :ro (or unknown options) MUST stay RO. */
                        if (strcmp(colon2 + 1, "rw") != 0) continue;
                        glen = (size_t)(colon2 - guest);
                    } else {
                        glen = strlen(guest);
                    }
                } else {
                    guest = binds[i];
                    glen = strlen(guest);
                }
                while (glen > 1 && guest[glen - 1] == '/') glen--;
                if (!should_auto_writable_bind(guest, glen, home_path)) continue;

                int dup = 0;
                for (int j = 0; j < nw; j++) {
                    if (w_seen_len[j] == glen && memcmp(w_seen[j], guest, glen) == 0) {
                        dup = 1;
                        break;
                    }
                }
                if (dup) continue;

                if (argv_push_cstr(&argv, &len, &cap, "-w") != 0) goto oom;
                if (argv_push(&argv, &len, &cap, guest, glen) != 0) goto oom;
                w_seen[nw] = argv[len - 1];
                w_seen_len[nw] = glen;
                nw++;
            }
        }
    }

    if (binds) {
        for (int i = 0; i < nbinds; i++) {
            if (!binds[i] || binds[i][0] == '\0') continue;
            if (argv_push_cstr(&argv, &len, &cap, "-b") != 0) goto oom;
            if (argv_push_cstr(&argv, &len, &cap, binds[i]) != 0) goto oom;
        }
    }

    if (argv_push_cstr(&argv, &len, &cap, "--") != 0) goto oom;
    if (argv_push_cstr(&argv, &len, &cap, rootfs) != 0) goto oom;
    if (argv_push_cstr(&argv, &len, &cap, shell) != 0) goto oom;
    if (cmd && cmd[0] != '\0') {
        if (argv_push_cstr(&argv, &len, &cap, "-lc") != 0) goto oom;
        if (argv_push_cstr(&argv, &len, &cap, cmd) != 0) goto oom;
    } else {
        if (argv_push_cstr(&argv, &len, &cap, "-l") != 0) goto oom;
    }
    return argv;

oom:
    free_child_argv(argv);
    return NULL;
}

#ifndef PTYBRIDGE_HOST_TEST
static int can_use_close_range(void) {
#ifdef __ANDROID__
    /* Android Zygote seccomp allowlisted close_range(2) in API 34 (Android 14);
     * invoking it directly on older Android releases triggers fatal SIGSYS. */
    return android_get_device_api_level() >= 34;
#else
    return 1;
#endif
}

static int get_close_maxfd(void) {
    int maxfd = (int)sysconf(_SC_OPEN_MAX);
    if (maxfd < 0 || maxfd > 1024) maxfd = 1024;
    return maxfd;
}

static void child_exec(const char *janux, char *const *argv, char *const *envp,
                       int maxfd, int use_close_range) {
    /* Async-signal-safe operations only: parent is a multithreaded ART process. */
    if (!use_close_range || syscall(SYS_close_range, 3U, ~0U, 0U) != 0) {
        for (int fd = 3; fd < maxfd; fd++) close(fd);
    }

    /* Unblock signals so guest does not inherit Zygote/ART blocked masks */
    sigset_t empty;
    sigemptyset(&empty);
    sigprocmask(SIG_SETMASK, &empty, NULL);

    execve(janux, argv, envp);
    {
        int err = errno;
        char emsg[128];
        size_t elen = format_exec_error(emsg, sizeof(emsg), err);
        if (elen > 0) {
            ssize_t ignored = write(2, emsg, elen);
            (void)ignored;
        }
    }
    _exit(127);
}

static jintArray make_pair(JNIEnv *env, int fd, pid_t pid) {
    jint pair[2] = { (jint)fd, (jint)pid };
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, 2, pair);
    return out;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PtyBridge_setPulsePort(JNIEnv *env, jclass cls, jint port) {
    (void)env; (void)cls;
    __atomic_store_n(&g_pulse_port, (port > 0 && port <= 65535) ? (int)port : 0, __ATOMIC_RELEASE);
}

JNIEXPORT jintArray JNICALL
Java_today_honkai_oronix_PtyBridge_spawn(JNIEnv *env, jclass cls,
                                      jstring jJanux, jstring jRootfs, jstring jShell,
                                      jstring jCmd, jobjectArray jBinds, jboolean fakeRoot,
                                      jstring jUser, jint cols, jint rows) {
    (void)cls;
    const char *janux  = (*env)->GetStringUTFChars(env, jJanux, NULL);
    const char *rootfs = (*env)->GetStringUTFChars(env, jRootfs, NULL);
    const char *shell  = (*env)->GetStringUTFChars(env, jShell, NULL);
    const char *cmd    = jCmd ? (*env)->GetStringUTFChars(env, jCmd, NULL) : NULL;
    const char *user   = jUser ? (*env)->GetStringUTFChars(env, jUser, NULL) : NULL;
    if (!janux || !rootfs || !shell) goto fail_str;

    char *binds[MAX_BINDS];
    int nbinds = copy_binds(env, jBinds, binds);

    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char slave_name[128];
    if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0 ||
        ptsname_r(master, slave_name, sizeof(slave_name)) != 0) {
        if (master >= 0) close(master);
        free_binds(binds, nbinds);
        goto fail_str;
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ioctl(master, TIOCSWINSZ, &ws);

    char pulse_srv[32];
    format_pulse_server(pulse_srv, binds, nbinds);
    int has_bus = has_session_bus(binds, nbinds);
    char xdisplay[16];
    read_xwayland_display(xdisplay, binds, nbinds);
    char vk_icd[1024];
    resolve_spawn_vk_icd(vk_icd, rootfs, binds, nbinds);
    int has_sdl_hid = has_usb_sdl_hid(binds, nbinds);
    char **child_envp = build_child_envp(pulse_srv, has_bus, xdisplay, vk_icd, has_sdl_hid);
    char **child_argv = child_envp
        ? build_janux_argv(janux, rootfs, shell, cmd, binds, nbinds, fakeRoot == JNI_TRUE, user)
        : NULL;
    if (!child_envp || !child_argv) {
        free_child_argv(child_argv);
        free_child_envp(child_envp);
        close(master);
        free_binds(binds, nbinds);
        goto fail_str;
    }
    int maxfd = get_close_maxfd();
    int use_close_range = can_use_close_range();

    pid_t pid = fork();
    if (pid == 0) {
        close(master);
        setsid();
        int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0);
        dup2(slave, 1);
        dup2(slave, 2);
        if (slave > 2) close(slave);
        child_exec(janux, child_argv, child_envp, maxfd, use_close_range);
    }

    free_child_argv(child_argv);
    free_child_envp(child_envp);
    free_binds(binds, nbinds);
    (*env)->ReleaseStringUTFChars(env, jJanux, janux);
    (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (jCmd && cmd) (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    if (jUser && user) (*env)->ReleaseStringUTFChars(env, jUser, user);

    if (pid < 0) {
        close(master);
        return NULL;
    }
    return make_pair(env, master, pid);

fail_str:
    if (janux)  (*env)->ReleaseStringUTFChars(env, jJanux, janux);
    if (rootfs)  (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    if (shell)   (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (jCmd && cmd) (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    if (jUser && user) (*env)->ReleaseStringUTFChars(env, jUser, user);
    return NULL;
}

JNIEXPORT jintArray JNICALL
Java_today_honkai_oronix_PtyBridge_spawnPipe(JNIEnv *env, jclass cls,
                                          jstring jJanux, jstring jRootfs, jstring jShell,
                                          jstring jCmd, jobjectArray jBinds, jboolean fakeRoot,
                                          jstring jUser) {
    (void)cls;
    const char *janux  = (*env)->GetStringUTFChars(env, jJanux, NULL);
    const char *rootfs = (*env)->GetStringUTFChars(env, jRootfs, NULL);
    const char *shell  = (*env)->GetStringUTFChars(env, jShell, NULL);
    const char *cmd    = (*env)->GetStringUTFChars(env, jCmd, NULL);
    const char *user   = jUser ? (*env)->GetStringUTFChars(env, jUser, NULL) : NULL;
    if (!janux || !rootfs || !shell || !cmd) goto fail_str;

    char *binds[MAX_BINDS];
    int nbinds = copy_binds(env, jBinds, binds);

    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        free_binds(binds, nbinds);
        goto fail_str;
    }

    char pulse_srv[32];
    format_pulse_server(pulse_srv, binds, nbinds);
    int has_bus = has_session_bus(binds, nbinds);
    char xdisplay[16];
    read_xwayland_display(xdisplay, binds, nbinds);
    char vk_icd[1024];
    resolve_spawn_vk_icd(vk_icd, rootfs, binds, nbinds);
    int has_sdl_hid = has_usb_sdl_hid(binds, nbinds);
    char **child_envp = build_child_envp(pulse_srv, has_bus, xdisplay, vk_icd, has_sdl_hid);
    char **child_argv = child_envp
        ? build_janux_argv(janux, rootfs, shell, cmd, binds, nbinds, fakeRoot == JNI_TRUE, user)
        : NULL;
    if (!child_envp || !child_argv) {
        free_child_argv(child_argv);
        free_child_envp(child_envp);
        close(pfd[0]);
        close(pfd[1]);
        free_binds(binds, nbinds);
        goto fail_str;
    }
    int maxfd = get_close_maxfd();
    int use_close_range = can_use_close_range();

    pid_t pid = fork();
    if (pid == 0) {
        close(pfd[0]);
        setsid();
        int dn = open("/dev/null", O_RDONLY);
        if (dn >= 0) {
            dup2(dn, 0);
            if (dn > 2) close(dn);
        }
        dup2(pfd[1], 1);
        dup2(pfd[1], 2);
        if (pfd[1] > 2) close(pfd[1]);
        child_exec(janux, child_argv, child_envp, maxfd, use_close_range);
    }

    close(pfd[1]);
    free_child_argv(child_argv);
    free_child_envp(child_envp);
    free_binds(binds, nbinds);
    (*env)->ReleaseStringUTFChars(env, jJanux, janux);
    (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    (*env)->ReleaseStringUTFChars(env, jShell, shell);
    (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    if (jUser && user) (*env)->ReleaseStringUTFChars(env, jUser, user);

    if (pid < 0) {
        close(pfd[0]);
        return NULL;
    }
    return make_pair(env, pfd[0], pid);

fail_str:
    if (janux)  (*env)->ReleaseStringUTFChars(env, jJanux, janux);
    if (rootfs)  (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    if (shell)   (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (cmd)     (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    if (jUser && user) (*env)->ReleaseStringUTFChars(env, jUser, user);
    return NULL;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PtyBridge_setWinsize(JNIEnv *env, jclass cls, jint fd, jint cols, jint rows) {
    (void)env; (void)cls;
    if (fd < 0 || cols <= 0 || rows <= 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)cols;
    ws.ws_row = (unsigned short)rows;
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_readFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf) {
    (void)cls;
    jsize len = (*env)->GetArrayLength(env, jbuf);
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return -1;
    ssize_t n;
    do {
        n = read(fd, buf, (size_t)len);
    } while (n < 0 && errno == EINTR);
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, 0);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_writeFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf, jint len) {
    (void)cls;
    if (len <= 0) return 0;
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return -1;
    ssize_t total = 0;
    while (total < len) {
        ssize_t n = write(fd, buf + total, (size_t)(len - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            total = -1;
            break;
        }
        total += n;
    }
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, JNI_ABORT);
    return (jint)total;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PtyBridge_closeFd(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_recvUnixMsg(JNIEnv *env, jclass cls, jint sockFd,
                                               jbyteArray jbuf, jint off, jint len,
                                               jintArray jOutFds, jintArray jOutNfds) {
    (void)cls;
    if (!jbuf || off < 0 || len <= 0) return -1;
    jsize blen = (*env)->GetArrayLength(env, jbuf);
    if (off > blen || len > blen - off) return -1;

    int max_fds = 0;
    int have_nfds = (jOutNfds != NULL && (*env)->GetArrayLength(env, jOutNfds) >= 1);
    if (jOutFds && have_nfds) {
        max_fds = (int)(*env)->GetArrayLength(env, jOutFds);
        if (max_fds > RECV_MAX_FDS) max_fds = RECV_MAX_FDS;
    }

    uint8_t tmp[4096];
    size_t want = (size_t)len < sizeof(tmp) ? (size_t)len : sizeof(tmp);
    int fds[RECV_MAX_FDS];
    int nfds = 0;
    ssize_t n = recv_unix_fds((int)sockFd, tmp, want, max_fds > 0 ? fds : NULL, max_fds, &nfds);
    if (n < 0) return -1;
    if (n > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, off, (jsize)n, (const jbyte *)tmp);
    }
    if (have_nfds) {
        jint jn = (jint)nfds;
        (*env)->SetIntArrayRegion(env, jOutNfds, 0, 1, &jn);
    }
    if (nfds > 0 && jOutFds) {
        jint jfds[RECV_MAX_FDS];
        for (int i = 0; i < nfds; i++) jfds[i] = (jint)fds[i];
        (*env)->SetIntArrayRegion(env, jOutFds, 0, (jsize)nfds, jfds);
    }
    if ((*env)->ExceptionCheck(env)) {
        for (int i = 0; i < nfds; i++) close(fds[i]);
        return -1;
    }
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_listenUnixSeqpacket(JNIEnv *env, jclass cls, jstring jSocketPath) {
    (void)cls;
    if (!jSocketPath) return -EINVAL;
    const char *path = (*env)->GetStringUTFChars(env, jSocketPath, NULL);
    if (!path) return -ENOMEM;
    int r = listen_unix_seqpacket(path);
    (*env)->ReleaseStringUTFChars(env, jSocketPath, path);
    return (jint)r;
}

JNIEXPORT jintArray JNICALL
Java_today_honkai_oronix_PtyBridge_createWakePipe(JNIEnv *env, jclass cls) {
    (void)cls;
    int pfd[2] = { -1, -1 };
    if (create_wake_pipe(pfd) != 0) return NULL;
    jintArray out = (*env)->NewIntArray(env, 2);
    if (!out) {
        close(pfd[0]);
        close(pfd[1]);
        return NULL;
    }
    jint pair[2] = { (jint)pfd[0], (jint)pfd[1] };
    (*env)->SetIntArrayRegion(env, out, 0, 2, pair);
    return out;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_acceptUnixClient(JNIEnv *env, jclass cls,
                                                    jint listenFd, jint cancelReadFd) {
    (void)env; (void)cls;
    return (jint)accept_unix_client((int)listenFd, (int)cancelReadFd);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_recvUnixPacket(JNIEnv *env, jclass cls, jint clientFd,
                                                  jbyteArray jbuf, jint off, jint len,
                                                  jint timeoutMs) {
    (void)cls;
    if (clientFd < 0 || !jbuf || off < 0 || len <= 0 || len > UNIX_PKT_MAX_JNI_LEN) return -1;
    jsize blen = (*env)->GetArrayLength(env, jbuf);
    if (off > blen || len > blen - off) return -1;

    uint8_t stack_buf[4096];
    uint8_t *heap_buf = NULL;
    uint8_t *dst = stack_buf;
    if ((size_t)len > sizeof(stack_buf)) {
        heap_buf = malloc((size_t)len);
        if (!heap_buf) return -1;
        dst = heap_buf;
    }

    int r = recv_unix_packet((int)clientFd, dst, (size_t)len, (int)timeoutMs);
    if (r > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, off, (jsize)r, (const jbyte *)dst);
        if ((*env)->ExceptionCheck(env)) r = -1;
    }
    free(heap_buf);
    return (jint)r;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_sendUnixPacketWithFd(JNIEnv *env, jclass cls, jint clientFd,
                                                        jbyteArray jbuf, jint off, jint len,
                                                        jint fdToSend, jint timeoutMs) {
    (void)cls;
    if (clientFd < 0 || !jbuf || off < 0 || len <= 0 || len > UNIX_PKT_MAX_JNI_LEN) return -EINVAL;
    jsize blen = (*env)->GetArrayLength(env, jbuf);
    if (off > blen || len > blen - off) return -EINVAL;

    uint8_t stack_buf[4096];
    uint8_t *heap_buf = NULL;
    uint8_t *src = stack_buf;
    if ((size_t)len > sizeof(stack_buf)) {
        heap_buf = malloc((size_t)len);
        if (!heap_buf) return -ENOMEM;
        src = heap_buf;
    }

    (*env)->GetByteArrayRegion(env, jbuf, off, len, (jbyte *)src);
    if ((*env)->ExceptionCheck(env)) {
        free(heap_buf);
        return -EINVAL;
    }

    int r = send_unix_packet_with_fd((int)clientFd, src, (size_t)len, (int)fdToSend, (int)timeoutMs);
    free(heap_buf);
    return (jint)r;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_sendUnixPacketNoWait(JNIEnv *env, jclass cls, jint clientFd,
                                                        jbyteArray jbuf, jint off, jint len) {
    (void)cls;
    if (clientFd < 0 || !jbuf || off < 0 || len <= 0 || len > UNIX_PKT_MAX_JNI_LEN) return -EINVAL;
    jsize blen = (*env)->GetArrayLength(env, jbuf);
    if (off > blen || len > blen - off) return -EINVAL;

    uint8_t stack_buf[4096];
    uint8_t *heap_buf = NULL;
    uint8_t *src = stack_buf;
    if ((size_t)len > sizeof(stack_buf)) {
        heap_buf = malloc((size_t)len);
        if (!heap_buf) return -ENOMEM;
        src = heap_buf;
    }

    (*env)->GetByteArrayRegion(env, jbuf, off, len, (jbyte *)src);
    if ((*env)->ExceptionCheck(env)) {
        free(heap_buf);
        return -EINVAL;
    }

    int r = send_unix_packet_nowait((int)clientFd, src, (size_t)len);
    free(heap_buf);
    return (jint)r;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_PtyBridge_killGroup(JNIEnv *env, jclass cls, jint pid, jboolean reap) {
    (void)env; (void)cls;
    if (pid <= 0) return;
    kill(-pid, SIGTERM);
    usleep(50000);
    kill(-pid, SIGKILL);
    if (reap == JNI_TRUE) {
        int status = 0;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    }
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_waitPid(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid(pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_PtyBridge_waitPidDetailed(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid <= 0) return (jlong)(uint32_t)-1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid(pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return (jlong)(uint32_t)-1;
    if (WIFEXITED(status)) return (jlong)(uint32_t)WEXITSTATUS(status);
    if (WIFSIGNALED(status)) {
        return (1LL << 32) | (jlong)(uint32_t)(128 + WTERMSIG(status));
    }
    return (jlong)(uint32_t)-1;
}
#endif /* !PTYBRIDGE_HOST_TEST */

struct path_prefix {
    char s[PATH_MAX];
    size_t len;
    int allow_colon;
};

static void add_one_prefix(const char *in, int allow_colon, struct path_prefix *pf, int *npf, int cap) {
    if (*npf >= cap || !in || in[0] != '/') return;
    size_t len = strlen(in);
    if (len >= PATH_MAX) return;
    while (len > 1 && in[len - 1] == '/') len--;
    if (len <= 1) return; /* never match "/" */
    for (int i = 0; i < *npf; i++) {
        if (pf[i].len == len && memcmp(pf[i].s, in, len) == 0) return;
    }
    memcpy(pf[*npf].s, in, len);
    pf[*npf].s[len] = '\0';
    pf[*npf].len = len;
    pf[*npf].allow_colon = allow_colon;
    (*npf)++;
}

static void add_prefixes(const char *raw, int allow_colon, struct path_prefix *pf, int *npf, int cap) {
    if (!raw || raw[0] != '/') return;
    char canon[PATH_MAX];
    /* Keep both canonical (/data/data under app mount isolation) and raw (/data/user/0 in argv). */
    if (realpath(raw, canon)) add_one_prefix(canon, allow_colon, pf, npf, cap);
    add_one_prefix(raw, allow_colon, pf, npf, cap);
}

static int path_matches_any(const char *s, const struct path_prefix *pf, int npf, int cmdline) {
    for (int i = 0; i < npf; i++) {
        size_t plen = pf[i].len;
        if (strncmp(s, pf[i].s, plen) != 0) continue;
        char c = s[plen];
        if (c == '\0' || c == '/') return 1;
        if (cmdline && pf[i].allow_colon && c == ':') return 1;
        if (!cmdline && strcmp(s + plen, " (deleted)") == 0) return 1;
    }
    return 0;
}

static int is_valid_sysprop_key(const char *key) {
    if (!key || key[0] == '\0') return 0;
    for (size_t i = 0; key[i] != '\0'; i++) {
        unsigned char c = (unsigned char)key[i];
        if (i >= 256 || c <= 0x20 || c >= 0x7f) return 0;
    }
    return 1;
}

#ifndef PTYBRIDGE_HOST_TEST
static int proc_is_live_uid(pid_t pid, uid_t uid, int check_uid) {
    char path[64], buf[512];
    snprintf(path, sizeof(path), "/proc/%d/stat", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    if (check_uid) {
        struct stat st;
        if (fstat(fd, &st) != 0 || st.st_uid != uid) {
            close(fd);
            return 0;
        }
    }
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    char *rp = strrchr(buf, ')');
    if (!rp) return 0;
    rp++;
    while (*rp == ' ') rp++;
    return *rp != '\0' && *rp != 'Z' && *rp != 'X' && *rp != 'x';
}

static int proc_is_live(pid_t pid) {
    return proc_is_live_uid(pid, 0, 0);
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_countLiveChildProcesses(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    pid_t self = getpid();
    uid_t uid = getuid();
    int count = 0;
    struct dirent *ent;
    while ((ent = readdir(proc)) != NULL) {
        const char *s = ent->d_name;
        if (s[0] < '1' || s[0] > '9') continue;
        char *end = NULL;
        long v = strtol(s, &end, 10);
        if (!end || *end != '\0' || v <= 1 || v > INT_MAX) continue;
        pid_t pid = (pid_t)v;
        if (pid == self) continue;
        if (proc_is_live_uid(pid, uid, 1)) count++;
    }
    closedir(proc);
    return (jint)count;
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_PtyBridge_getSystemProperty(JNIEnv *env, jclass cls, jstring jKey) {
    (void)cls;
    if (!jKey) return (*env)->NewStringUTF(env, "");
    const char *key = (*env)->GetStringUTFChars(env, jKey, NULL);
    if (!key) return (*env)->NewStringUTF(env, "");
#ifdef __ANDROID__
    char val[PROP_VALUE_MAX];
    val[0] = '\0';
    if (is_valid_sysprop_key(key)) {
        int n = __system_property_get(key, val);
        if (n <= 0) val[0] = '\0';
        else if ((size_t)n >= sizeof(val)) val[sizeof(val) - 1] = '\0';
    }
#else
    char val[1] = { '\0' };
#endif
    (*env)->ReleaseStringUTFChars(env, jKey, key);
    return (*env)->NewStringUTF(env, val);
}

/* janux overwrites initial argv in-place with guest argv (keeping only the argv page(s) across execve),
 * so match cmdline (startup/helpers), cwd, maps, and fds.
 * shortcut: a static binary on a shared bind mount that chdirs out and closes all instance fds would be missed. */
static int proc_matches_instance(pid_t pid, const struct path_prefix *pf, int npf) {
    char path[64], buf[4096];

    snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n > 0) {
            buf[n] = '\0';
            for (ssize_t i = 0; i < n; ) {
                const char *tok = buf + i;
                if (path_matches_any(tok, pf, npf, 1)) return 1;
                i += (ssize_t)strlen(tok) + 1;
            }
        }
    }

    snprintf(path, sizeof(path), "/proc/%d/cwd", (int)pid);
    ssize_t ln = readlink(path, buf, sizeof(buf) - 1);
    if (ln > 0) {
        buf[ln] = '\0';
        if (path_matches_any(buf, pf, npf, 0)) return 1;
    }

    snprintf(path, sizeof(path), "/proc/%d/maps", (int)pid);
    FILE *fp = fopen(path, "re");
    if (fp) {
        int matched = 0, skip = 0;
        while (fgets(buf, (int)sizeof(buf), fp)) {
            char *nl = strchr(buf, '\n');
            if (nl) *nl = '\0';
            if (skip) { skip = (nl == NULL); continue; }
            skip = (nl == NULL);
            char *p = buf;
            for (int f = 0; f < 5 && *p; f++) {
                while (*p && *p != ' ' && *p != '\t') p++;
                while (*p == ' ' || *p == '\t') p++;
            }
            if (*p == '/' && path_matches_any(p, pf, npf, 0)) {
                matched = 1;
                break;
            }
        }
        fclose(fp);
        if (matched) return 1;
    }

    snprintf(path, sizeof(path), "/proc/%d/fd", (int)pid);
    DIR *dir = opendir(path);
    if (dir) {
        int dfd = dirfd(dir), matched = 0;
        struct dirent *ent;
        while ((ent = readdir(dir)) != NULL) {
            if (ent->d_name[0] < '0' || ent->d_name[0] > '9') continue;
            ln = readlinkat(dfd, ent->d_name, buf, sizeof(buf) - 1);
            if (ln > 0) {
                buf[ln] = '\0';
                if (path_matches_any(buf, pf, npf, 0)) {
                    matched = 1;
                    break;
                }
            }
        }
        closedir(dir);
        if (matched) return 1;
    }
    return 0;
}

static int scan_instance_pids(pid_t self, const struct path_prefix *pf, int npf, pid_t *out, int cap) {
    DIR *proc = opendir("/proc");
    if (!proc) return 0;
    int n = 0;
    struct dirent *ent;
    while (n < cap && (ent = readdir(proc)) != NULL) {
        const char *s = ent->d_name;
        if (s[0] < '1' || s[0] > '9') continue;
        char *end = NULL;
        long v = strtol(s, &end, 10);
        if (!end || *end != '\0' || v <= 1 || v > INT_MAX) continue;
        pid_t pid = (pid_t)v;
        if (pid == self) continue;
        if (proc_is_live(pid) && proc_matches_instance(pid, pf, npf)) {
            out[n++] = pid;
        }
    }
    closedir(proc);
    return n;
}

static void record_pid(pid_t *seen, int *nseen, int cap, pid_t pid) {
    for (int i = 0; i < *nseen; i++) if (seen[i] == pid) return;
    if (*nseen < cap) seen[(*nseen)++] = pid;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_PtyBridge_killInstanceProcesses(JNIEnv *env, jclass cls,
                                                      jstring jRootfs, jstring jRtDir) {
    (void)cls;
    const char *raw_root = jRootfs ? (*env)->GetStringUTFChars(env, jRootfs, NULL) : NULL;
    const char *raw_rt = jRtDir ? (*env)->GetStringUTFChars(env, jRtDir, NULL) : NULL;
    struct path_prefix pf[4];
    int npf = 0;
    add_prefixes(raw_root, 0, pf, &npf, 4);
    add_prefixes(raw_rt, 1, pf, &npf, 4);
    if (raw_root) (*env)->ReleaseStringUTFChars(env, jRootfs, raw_root);
    if (raw_rt) (*env)->ReleaseStringUTFChars(env, jRtDir, raw_rt);
    if (npf == 0) return 0;

    pid_t self = getpid();
    pid_t pids[512], seen[512];
    int nseen = 0;
    int n = scan_instance_pids(self, pf, npf, pids, 512);
    if (n == 0) return 0;

    for (int i = 0; i < n; i++) {
        if (kill(pids[i], SIGTERM) == 0) record_pid(seen, &nseen, 512, pids[i]);
    }
    for (int step = 0; step < 10; step++) {
        int alive = 0;
        for (int i = 0; i < n; i++) {
            if (proc_is_live(pids[i])) { alive = 1; break; }
        }
        if (!alive) break;
        usleep(10000);
    }
    for (int round = 0; round < 5; round++) {
        n = scan_instance_pids(self, pf, npf, pids, 512);
        if (n == 0) break;
        for (int i = 0; i < n; i++) {
            if (kill(pids[i], SIGKILL) == 0) record_pid(seen, &nseen, 512, pids[i]);
        }
        if (round < 4) usleep(20000);
    }
    return (jint)nseen;
}
#else /* PTYBRIDGE_HOST_TEST */

void pty_test_set_pulse_port(int port) {
    __atomic_store_n(&g_pulse_port, (port > 0 && port <= 65535) ? port : 0, __ATOMIC_RELEASE);
}

void pty_test_format_pulse_server(char out[32], char **binds, int nbinds) {
    format_pulse_server(out, binds, nbinds);
}

int pty_test_has_session_bus(char **binds, int nbinds) {
    return has_session_bus(binds, nbinds);
}

int pty_test_has_wl_dmabuf(char **binds, int nbinds) {
    return has_wl_dmabuf(binds, nbinds);
}

int pty_test_has_usb_sdl_hid(char **binds, int nbinds) {
    return has_usb_sdl_hid(binds, nbinds);
}

void pty_test_read_xwayland_display(char out[16], char **binds, int nbinds) {
    read_xwayland_display(out, binds, nbinds);
}

void pty_test_read_vk_icd(char out[1024], const char *rootfs) {
    read_vk_icd(out, rootfs);
}

int pty_test_has_custom_vk_icd_marker(const char *rootfs) {
    return has_custom_vk_icd_marker(rootfs);
}

void pty_test_resolve_spawn_vk_icd(char out[1024], const char *rootfs, char **binds, int nbinds) {
    resolve_spawn_vk_icd(out, rootfs, binds, nbinds);
}

struct child_env *pty_test_env_new(void) {
    struct child_env *e = calloc(1, sizeof(*e));
    if (!e) return NULL;
    if (child_env_ensure(e, 4) != 0) {
        free(e);
        return NULL;
    }
    e->items[0] = NULL;
    return e;
}

int pty_test_env_set(struct child_env *e, const char *key, const char *val, int overwrite) {
    return child_env_set(e, key, val, overwrite);
}

void pty_test_env_unset(struct child_env *e, const char *key) {
    child_env_unset(e, key);
}

int pty_test_env_push_raw(struct child_env *e, const char *raw) {
    if (!e || !raw) return -1;
    if (child_env_ensure(e, e->len + 2) != 0) return -1;
    char *dup = strdup(raw);
    if (!dup) return -1;
    e->items[e->len++] = dup;
    e->items[e->len] = NULL;
    return 0;
}

char *const *pty_test_env_items(const struct child_env *e, size_t *out_len) {
    if (out_len) *out_len = e ? e->len : 0;
    return e ? e->items : NULL;
}

void pty_test_env_free(struct child_env *e) {
    if (!e) return;
    child_env_free(e);
    free(e);
}

char **pty_test_build_child_envp(const char *pulse_server, int has_bus,
                                 const char *xdisplay, const char *vk_icd) {
    return build_child_envp(pulse_server, has_bus, xdisplay, vk_icd, 0);
}

char **pty_test_build_child_envp_usb(const char *pulse_server, int has_bus,
                                     const char *xdisplay, const char *vk_icd,
                                     int has_sdl_hid_libusb) {
    return build_child_envp(pulse_server, has_bus, xdisplay, vk_icd, has_sdl_hid_libusb);
}

void pty_test_free_child_envp(char **envp) {
    free_child_envp(envp);
}

int pty_test_path_matches_one(const char *path, const char *prefix, int allow_colon, int cmdline) {
    struct path_prefix pf[2];
    int npf = 0;
    add_one_prefix(prefix, allow_colon, pf, &npf, 2);
    return path_matches_any(path, pf, npf, cmdline);
}

int pty_test_path_matches_pair(const char *path, const char *raw_root, const char *raw_rt, int cmdline) {
    struct path_prefix pf[4];
    int npf = 0;
    add_prefixes(raw_root, 0, pf, &npf, 4);
    add_prefixes(raw_rt, 1, pf, &npf, 4);
    return path_matches_any(path, pf, npf, cmdline);
}

ssize_t pty_test_recv_unix_fds(int sock_fd, uint8_t *buf, size_t len,
                               int *out_fds, int max_fds, int *out_nfds) {
    return recv_unix_fds(sock_fd, buf, len, out_fds, max_fds, out_nfds);
}

size_t pty_test_format_exec_error(char *buf, size_t cap, int err) {
    return format_exec_error(buf, cap, err);
}

int pty_test_is_valid_sysprop_key(const char *key) {
    return is_valid_sysprop_key(key);
}

int pty_test_listen_unix_seqpacket(const char *socket_path) {
    return listen_unix_seqpacket(socket_path);
}

int pty_test_create_wake_pipe(int out_fds[2]) {
    return create_wake_pipe(out_fds);
}

int pty_test_accept_unix_client(int listen_fd, int cancel_read_fd) {
    return accept_unix_client(listen_fd, cancel_read_fd);
}

int pty_test_recv_unix_packet(int client_fd, uint8_t *buf, size_t len, int timeout_ms) {
    return recv_unix_packet(client_fd, buf, len, timeout_ms);
}

int pty_test_send_unix_packet_with_fd(int client_fd, const uint8_t *buf, size_t len,
                                      int fd_to_send, int timeout_ms) {
    return send_unix_packet_with_fd(client_fd, buf, len, fd_to_send, timeout_ms);
}

int pty_test_send_unix_packet_nowait(int client_fd, const uint8_t *buf, size_t len) {
    return send_unix_packet_nowait(client_fd, buf, len);
}

char **pty_test_build_janux_argv(const char *janux, const char *rootfs, const char *shell,
                                 const char *cmd, char *const *binds, int nbinds,
                                 int fake_root, const char *user) {
    return build_janux_argv(janux, rootfs, shell, cmd, binds, nbinds, fake_root, user);
}

void pty_test_free_child_argv(char **argv) {
    free_child_argv(argv);
}
#endif /* !PTYBRIDGE_HOST_TEST */
