/* Included by janux/janux.c (Unity Build).
 * Virtual /dev/input/event*, /dev/hidraw*, and NETLINK_KOBJECT_UEVENT subsystem.
 * Gated by JANUX_ENABLE_VINPUT; compiles down to zero-cost inline stubs when disabled.
 */

enum {
    VINPUT_FD_NONE   = 0,
    VINPUT_FD_DEV    = 1,
    VINPUT_FD_UEVENT = 2,
};

#if JANUX_ENABLE_VINPUT

#include "jx_vinput_proto.h"

#define VINPUT_UEVENT_PREFIX     "oxue:"
#define VINPUT_UEVENT_PREFIX_LEN 5U

static char g_vinput_dir[PATH_MAX_LEN];
static size_t g_vinput_dir_len;
static uint32_t g_vinput_seq;
static uint32_t g_uevent_seq;

static inline int vinput_is_enabled(void) { return g_vinput_enabled; }
static inline void vinput_disable(void) { g_vinput_enabled = 0; }

static inline int vinput_is_ioctl_cmd(uint32_t cmd) {
    uint32_t t = GP_IOC_TYPE(cmd);
    return t == (uint32_t)'E' || (t == (uint32_t)'H' && GP_IOC_NR(cmd) != 0U);
}

static int vinput_is_sys_dev_char_entry(const char *s) {
    /* Match virtual gamepad char nodes 13:64..79 (evdev) and 240:0..15 (hidraw) up to '\0' or '/' */
    uint32_t maj = 0, min = 0;
    const char *p = s;
    if (*p < '0' || *p > '9') return 0;
    if (*p == '0' && p[1] >= '0' && p[1] <= '9') return 0;
    while (*p >= '0' && *p <= '9') {
        maj = maj * 10U + (uint32_t)(*p++ - '0');
        if (maj > 1000U) return 0;
    }
    if (*p != ':') return 0;
    p++;
    if (*p < '0' || *p > '9') return 0;
    if (*p == '0' && p[1] >= '0' && p[1] <= '9') return 0;
    while (*p >= '0' && *p <= '9') {
        min = min * 10U + (uint32_t)(*p++ - '0');
        if (min > 1000U) return 0;
    }
    if (*p != '\0' && *p != '/') return 0;
    if (maj == GP_EVDEV_MAJOR && min >= GP_EVDEV_MINOR_BASE && min < GP_EVDEV_MINOR_BASE + GP_MAX_DEVICES) return 1;
    if (maj == GP_HIDRAW_MAJOR && min < GP_MAX_DEVICES) return 1;
    return 0;
}

static void vinput_init(void) {
    g_vinput_enabled = 0;
    g_vinput_dir[0] = '\0';
    g_vinput_dir_len = 0;

    int bi = find_bind_by_guest("/dev/input");
    if (bi < 0 || c_strcmp(g_binds[bi].guest, "/dev/input") != 0) return;

    const char *h = g_binds[bi].host;
    size_t hl = g_binds[bi].host_len;
    if (hl == 0) return;

    size_t dir_len = 0;
    if (hl > 4 && c_strcmp(h + hl - 4, "/dev") == 0) {
        dir_len = hl - 4;
    } else {
        /* Only accept non-/dev suffix when <parent>/ctl exists (prevents -b /dev/input:/dev/input false activation). */
        size_t slash = hl;
        while (slash > 0 && h[slash - 1] != '/') slash--;
        if (slash <= 1) return;
        dir_len = slash - 1;
        if (dir_len + 5 >= PATH_MAX_LEN) return;
        char ctl_path[PATH_MAX_LEN];
        memcpy(ctl_path, h, dir_len);
        memcpy(ctl_path + dir_len, "/ctl", 5);
        struct stat st;
        if (sc4(__NR_newfstatat, AT_FDCWD, (long)ctl_path, (long)&st, AT_SYMLINK_NOFOLLOW) != 0) {
            return;
        }
    }

    if (dir_len == 0 || dir_len + 16 >= sizeof(g_vinput_dir)) return;
    memcpy(g_vinput_dir, h, dir_len);
    g_vinput_dir[dir_len] = '\0';
    g_vinput_dir_len = dir_len;
    g_vinput_enabled = 1;
}

static inline uint64_t vinput_makedev(uint32_t maj, uint32_t min) {
    return (((uint64_t)(maj & 0x00000FFFU)) << 8)  |
           (((uint64_t)(maj & 0xFFFFF000U)) << 32) |
           (((uint64_t)(min & 0x000000FFU)))       |
           (((uint64_t)(min & 0xFFFFFF00U)) << 12);
}

static inline void vinput_dev_numbers(uint8_t kind, uint8_t idx, uint32_t *maj_out, uint32_t *min_out) {
    if (kind == GP_KIND_HIDRAW) {
        *maj_out = GP_HIDRAW_MAJOR;
        *min_out = GP_HIDRAW_MINOR_BASE + (uint32_t)idx;
    } else {
        *maj_out = GP_EVDEV_MAJOR;
        *min_out = GP_EVDEV_MINOR_BASE + (uint32_t)idx;
    }
}

static int vinput_parse_idx_exact(const char *s, uint8_t *idx_out) {
    if (!s || s[0] < '0' || s[0] > '9') return 0;
    if (s[0] == '0' && s[1] != '\0') return 0;
    uint32_t v = 0;
    for (const char *p = s; *p; p++) {
        if (*p < '0' || *p > '9') return 0;
        v = v * 10U + (uint32_t)(*p - '0');
        if (v >= GP_MAX_DEVICES) return 0;
    }
    *idx_out = (uint8_t)v;
    return 1;
}

static int vinput_match_vpath(const char *vpath, uint8_t *kind_out, uint8_t *idx_out) {
    if (!vpath) return 0;
    if (c_strncmp(vpath, "/dev/input/event", 16) == 0) {
        if (!vinput_parse_idx_exact(vpath + 16, idx_out)) return 0;
        *kind_out = GP_KIND_EVDEV;
        return 1;
    }
    if (c_strncmp(vpath, "/dev/hidraw", 11) == 0) {
        if (!vinput_parse_idx_exact(vpath + 11, idx_out)) return 0;
        *kind_out = GP_KIND_HIDRAW;
        return 1;
    }
    return 0;
}

static uint32_t vinput_format_addr(struct sockaddr_un *un, uint8_t kind, uint8_t idx,
                                   int writable, uint64_t cookie) {
    memset(un, 0, sizeof(*un));
    un->sun_family = AF_UNIX;
    char *p = un->sun_path;
    size_t pos = 0;
    p[pos++] = '\0';
    memcpy(p + pos, GP_ADDR_PREFIX, GP_ADDR_PREFIX_LEN);
    pos += GP_ADDR_PREFIX_LEN;
    p[pos++] = (kind == GP_KIND_HIDRAW) ? 'h' : 'e';
    pos += fmt_u64(p + pos, idx);
    p[pos++] = writable ? 'w' : 'r';
    p[pos++] = ':';
    for (int i = 15; i >= 0; i--) {
        unsigned d = (unsigned)((cookie >> (i * 4)) & 0xFU);
        p[pos++] = (char)(d < 10U ? ('0' + d) : ('a' + d - 10U));
    }
    return (uint32_t)(offsetof(struct sockaddr_un, sun_path) + pos);
}

static int vinput_parse_addr(const struct sockaddr_un *un, uint32_t alen,
                             uint8_t *kind_out, uint8_t *idx_out,
                             int *writable_out, uint64_t *cookie_out) {
    if (!un || alen < offsetof(struct sockaddr_un, sun_path) + 26U ||
        alen > sizeof(struct sockaddr_un) || un->sun_family != AF_UNIX) {
        return 0;
    }
    const char *p = un->sun_path;
    size_t len = (size_t)alen - offsetof(struct sockaddr_un, sun_path);
    if (p[0] != '\0' || c_strncmp(p + 1, GP_ADDR_PREFIX, GP_ADDR_PREFIX_LEN) != 0) return 0;

    size_t pos = 1 + GP_ADDR_PREFIX_LEN;
    uint8_t kind = 0;
    if (p[pos] == 'e') kind = GP_KIND_EVDEV;
    else if (p[pos] == 'h') kind = GP_KIND_HIDRAW;
    else return 0;
    pos++;

    if (pos >= len || p[pos] < '0' || p[pos] > '9') return 0;
    uint32_t idx = 0;
    size_t dstart = pos;
    while (pos < len && p[pos] >= '0' && p[pos] <= '9') {
        idx = idx * 10U + (uint32_t)(p[pos] - '0');
        pos++;
        if (idx >= GP_MAX_DEVICES) return 0;
    }
    if (pos - dstart > 1 && p[dstart] == '0') return 0;

    if (pos + 18 != len) return 0; /* <r|w> + ':' + 16 hex */
    int writable = 0;
    if (p[pos] == 'w') writable = 1;
    else if (p[pos] == 'r') writable = 0;
    else return 0;
    pos++;

    if (p[pos] != ':') return 0;
    pos++;

    uint64_t cookie = 0;
    for (int i = 0; i < 16; i++) {
        char c = p[pos + (size_t)i];
        uint64_t d;
        if (c >= '0' && c <= '9') d = (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') d = (uint64_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') d = (uint64_t)(c - 'A' + 10);
        else return 0;
        cookie = (cookie << 4) | d;
    }

    if (kind_out) *kind_out = kind;
    if (idx_out) *idx_out = (uint8_t)idx;
    if (writable_out) *writable_out = writable;
    if (cookie_out) *cookie_out = cookie;
    return 1;
}

static int vinput_parse_uevent_addr(const struct sockaddr_un *un, uint32_t alen) {
    if (!un || alen < offsetof(struct sockaddr_un, sun_path) + 1U + VINPUT_UEVENT_PREFIX_LEN + 3U ||
        alen > sizeof(struct sockaddr_un) || un->sun_family != AF_UNIX) {
        return 0;
    }
    const char *p = un->sun_path;
    size_t len = (size_t)alen - offsetof(struct sockaddr_un, sun_path);
    if (p[0] != '\0' || c_strncmp(p + 1, VINPUT_UEVENT_PREFIX, VINPUT_UEVENT_PREFIX_LEN) != 0) {
        return 0;
    }
    size_t pos = 1U + VINPUT_UEVENT_PREFIX_LEN;
    if (pos >= len || p[pos] < '0' || p[pos] > '9') return 0;
    while (pos < len && p[pos] >= '0' && p[pos] <= '9') pos++;
    if (pos >= len || p[pos] != ':') return 0;
    pos++;
    if (pos >= len || p[pos] < '0' || p[pos] > '9') return 0;
    while (pos < len && p[pos] >= '0' && p[pos] <= '9') pos++;
    return pos == len;
}

static int __attribute__((noinline)) vinput_identify_fd(int fd, uint8_t *kind_out, uint8_t *idx_out,
                                                        int *writable_out, uint64_t *cookie_out) {
    if (!g_vinput_enabled || fd < 0) return 0;
    struct sockaddr_un un;
    uint32_t alen = sizeof(un);
    if (sc3(__NR_getsockname, fd, (long)&un, (long)&alen) != 0) return 0;
    return vinput_parse_addr(&un, alen, kind_out, idx_out, writable_out, cookie_out);
}

static int __attribute__((noinline)) vinput_is_uevent_fd(int fd) {
    if (!g_vinput_enabled || fd < 0) return 0;
    struct sockaddr_un un;
    uint32_t alen = sizeof(un);
    if (sc3(__NR_getsockname, fd, (long)&un, (long)&alen) != 0) return 0;
    return vinput_parse_uevent_addr(&un, alen);
}

static int __attribute__((noinline)) vinput_classify_fd(int fd) {
    if (!g_vinput_enabled || fd < 0) return VINPUT_FD_NONE;
    struct sockaddr_un un;
    uint32_t alen = sizeof(un);
    if (sc3(__NR_getsockname, fd, (long)&un, (long)&alen) != 0) return VINPUT_FD_NONE;
    if (vinput_parse_addr(&un, alen, NULL, NULL, NULL, NULL)) return VINPUT_FD_DEV;
    if (vinput_parse_uevent_addr(&un, alen)) return VINPUT_FD_UEVENT;
    return VINPUT_FD_NONE;
}

/* Idle AF_UNIX SOCK_DGRAM substitute for Android-denied NETLINK_KOBJECT_UEVENT sockets.
 * Bound to abstract "\0oxue:<pid>:<seq>" for stateless identification across dup/fork/execve. */
static long __attribute__((noinline)) vinput_open_uevent_socket(long type) {
    int base_type = (int)(type & 0xFFL);
    if (base_type != SOCK_DGRAM && base_type != SOCK_RAW) return -EACCES;
    long stype = (long)SOCK_DGRAM | (type & (long)(SOCK_NONBLOCK | SOCK_CLOEXEC));
    int sfd = (int)sc3(__NR_socket, AF_UNIX, stype, 0);
    if (sfd < 0) return -EACCES;

    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    struct sockaddr_un local;
    long br = -EADDRINUSE;
    for (int attempt = 0; attempt < 64; attempt++) {
        uint32_t seq = __atomic_add_fetch(&g_uevent_seq, 1U, __ATOMIC_RELAXED);
        memset(&local, 0, sizeof(local));
        local.sun_family = AF_UNIX;
        size_t pos = 0;
        local.sun_path[pos++] = '\0';
        memcpy(local.sun_path + pos, VINPUT_UEVENT_PREFIX, VINPUT_UEVENT_PREFIX_LEN);
        pos += VINPUT_UEVENT_PREFIX_LEN;
        pos += fmt_u64(local.sun_path + pos, pid);
        local.sun_path[pos++] = ':';
        pos += fmt_u64(local.sun_path + pos, seq);
        uint32_t alen = (uint32_t)(offsetof(struct sockaddr_un, sun_path) + pos);
        br = sc3(__NR_bind, sfd, (long)&local, (long)alen);
        if (br == 0 || br != -EADDRINUSE) break;
    }
    if (br < 0) {
        sc1(__NR_close, sfd);
        return -EACCES;
    }
    return sfd;
}

static long __attribute__((noinline)) vinput_connect_unix(int sfd, const char *name) {
    size_t nlen = c_strlen(name);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;

    int is_root = (g_vinput_dir_len == 1 && g_vinput_dir[0] == '/');
    size_t total = is_root ? (1 + nlen) : (g_vinput_dir_len + 1 + nlen);

    if (total < sizeof(un.sun_path)) {
        if (is_root) {
            un.sun_path[0] = '/';
            memcpy(un.sun_path + 1, name, nlen + 1);
        } else {
            memcpy(un.sun_path, g_vinput_dir, g_vinput_dir_len);
            un.sun_path[g_vinput_dir_len] = '/';
            memcpy(un.sun_path + g_vinput_dir_len + 1, name, nlen + 1);
        }
        long r;
        do {
            r = sc3(__NR_connect, sfd, (long)&un,
                    (long)(offsetof(struct sockaddr_un, sun_path) + total + 1));
        } while (r == -EINTR);
        return r;
    }

    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)g_vinput_dir, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return dfd;
    size_t pos = fmt_proc_fd(un.sun_path, dfd);
    un.sun_path[pos++] = '/';
    if (pos + nlen >= sizeof(un.sun_path)) {
        sc1(__NR_close, dfd);
        return -ENAMETOOLONG;
    }
    memcpy(un.sun_path + pos, name, nlen + 1);
    long r;
    do {
        r = sc3(__NR_connect, sfd, (long)&un,
                (long)(offsetof(struct sockaddr_un, sun_path) + pos + nlen + 1));
    } while (r == -EINTR);
    sc1(__NR_close, dfd);
    return r;
}

static void vinput_apply_stat_patch(struct stat *st, uint8_t kind, uint8_t idx) {
    uint32_t maj = 0, min = 0;
    vinput_dev_numbers(kind, idx, &maj, &min);
    st->st_mode = (mode_t)(S_IFCHR | 0660);
    st->st_rdev = (dev_t)vinput_makedev(maj, min);
    st->st_size = 0;
    st->st_blocks = 0;
}

static void vinput_apply_statx_patch(struct statx *stx, uint8_t kind, uint8_t idx) {
    uint32_t maj = 0, min = 0;
    vinput_dev_numbers(kind, idx, &maj, &min);
    stx->stx_mode = (uint16_t)(S_IFCHR | 0660);
    stx->stx_rdev_major = maj;
    stx->stx_rdev_minor = min;
    stx->stx_size = 0;
    stx->stx_blocks = 0;
    stx->stx_mask |= STATX_TYPE | STATX_MODE | STATX_SIZE;
}

static void __attribute__((noinline)) vinput_patch_vpath_stat(const char *vpath, struct stat *st) {
    uint8_t kind = 0, idx = 0;
    if (vinput_match_vpath(vpath, &kind, &idx)) {
        vinput_apply_stat_patch(st, kind, idx);
    }
}

static void __attribute__((noinline)) vinput_patch_vpath_statx(const char *vpath, struct statx *stx) {
    uint8_t kind = 0, idx = 0;
    if (vinput_match_vpath(vpath, &kind, &idx)) {
        vinput_apply_statx_patch(stx, kind, idx);
    }
}

static int __attribute__((noinline)) vinput_identify_opath_fd(int fd, char *p1, char *p2,
                                                              uint8_t *kind_out, uint8_t *idx_out) {
    if (!g_vinput_enabled || fd < 0 || !p1 || !p2) return 0;
    char fd_path[64];
    fmt_proc_fd(fd_path, fd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)p1, PATH_MAX_LEN - 1);
    if (rl <= 0) return 0;
    p1[rl] = '\0';
    if (strip_rootfs_prefix(p1, p2, PATH_MAX_LEN) != 1) return 0;
    return vinput_match_vpath(p2, kind_out, idx_out);
}

static void __attribute__((noinline)) vinput_patch_fd_stat(int fd, struct stat *st, char *p1, char *p2) {
    uint8_t kind = 0, idx = 0;
    if (S_ISSOCK(st->st_mode)) {
        if (vinput_identify_fd(fd, &kind, &idx, NULL, NULL)) {
            vinput_apply_stat_patch(st, kind, idx);
        }
    } else if (S_ISREG(st->st_mode) && st->st_size == 0) {
        if (vinput_identify_opath_fd(fd, p1, p2, &kind, &idx)) {
            vinput_apply_stat_patch(st, kind, idx);
        }
    }
}

static void __attribute__((noinline)) vinput_patch_fd_statx(int fd, struct statx *stx, char *p1, char *p2) {
    uint8_t kind = 0, idx = 0;
    if (S_ISSOCK(stx->stx_mode)) {
        if (vinput_identify_fd(fd, &kind, &idx, NULL, NULL)) {
            vinput_apply_statx_patch(stx, kind, idx);
        }
    } else if (S_ISREG(stx->stx_mode) && stx->stx_size == 0) {
        if (vinput_identify_opath_fd(fd, p1, p2, &kind, &idx)) {
            vinput_apply_statx_patch(stx, kind, idx);
        }
    }
}

static long __attribute__((noinline)) vinput_open_device(const char *host_path, uint8_t kind,
                                                         uint8_t idx, long flags, int *handled) {
    *handled = 1;
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st, AT_SYMLINK_NOFOLLOW);
    if (sr < 0) return sr; /* e.g. -ENOENT if placeholder missing */
    if (!S_ISREG(st.st_mode)) {
        /* Real character device, directory, or symlink: fall through to normal host openat */
        *handled = 0;
        return 0;
    }
    if ((flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) return -EEXIST;

    int stype = SOCK_SEQPACKET | ((flags & O_CLOEXEC) ? SOCK_CLOEXEC : 0);
    int sfd = (int)sc3(__NR_socket, AF_UNIX, stype, 0);
    if (sfd < 0) return sfd;

    int writable = ((flags & O_ACCMODE) != O_RDONLY);
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    struct sockaddr_un local;
    long br = -EADDRINUSE;
    for (int attempt = 0; attempt < 64; attempt++) {
        uint32_t seq = __atomic_add_fetch(&g_vinput_seq, 1U, __ATOMIC_RELAXED);
        uint64_t cookie = ((uint64_t)pid << 32) | (uint64_t)seq;
        uint32_t alen = vinput_format_addr(&local, kind, idx, writable, cookie);
        br = sc3(__NR_bind, sfd, (long)&local, (long)alen);
        if (br == 0 || br != -EADDRINUSE) break;
    }
    if (br < 0) {
        sc1(__NR_close, sfd);
        return br;
    }

    char sname[8];
    sname[0] = (kind == GP_KIND_HIDRAW) ? 'h' : 'e';
    fmt_u64(sname + 1, idx);

    long cr = vinput_connect_unix(sfd, sname);
    if (cr < 0) {
        sc1(__NR_close, sfd);
        return -ENODEV;
    }

    if (flags & O_NONBLOCK) {
        long fl = sc3(__NR_fcntl, sfd, F_GETFL, 0);
        if (fl >= 0) (void)sc3(__NR_fcntl, sfd, F_SETFL, fl | O_NONBLOCK);
    }
    return sfd;
}

static int __attribute__((noinline)) vinput_try_open(const char *host_path, const char *vpath,
                                                     long flags, long *ret_out) {
    uint8_t kind = 0, idx = 0;
    if (!vinput_match_vpath(vpath, &kind, &idx)) return 0;
    int handled = 0;
    long r = vinput_open_device(host_path, kind, idx, flags, &handled);
    if (!handled) return 0;
    *ret_out = r;
    return 1;
}

static int __attribute__((noinline)) vinput_try_ioctl(int fd, uint32_t cmd, unsigned long arg,
                                                      long *ret_out) {
    uint8_t kind = 0, idx = 0;
    int writable = 0;
    uint64_t cookie = 0;
    if (!vinput_identify_fd(fd, &kind, &idx, &writable, &cookie)) return 0;

    uint32_t ioc_type = GP_IOC_TYPE(cmd);
    if ((kind == GP_KIND_EVDEV && ioc_type != (uint32_t)'E') ||
        (kind == GP_KIND_HIDRAW && (ioc_type != (uint32_t)'H' || GP_IOC_NR(cmd) == 0U))) {
        *ret_out = -ENOTTY;
        return 1;
    }

    uint32_t in_len = 0, out_cap = 0;
    enum gp_ioctl_mode mode = gp_classify_ioctl(cmd, &in_len, &out_cap);
    if ((in_len > 0U || out_cap > 0U) && arg == 0) {
        *ret_out = -EFAULT;
        return 1;
    }

    int cfd = (int)sc3(__NR_socket, AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (cfd < 0) {
        *ret_out = -ENODEV;
        return 1;
    }

    struct k_timeval tv;
    tv.tv_sec = GP_CTL_TIMEOUT_MS / 1000L;
    tv.tv_usec = (GP_CTL_TIMEOUT_MS % 1000L) * 1000L;
    (void)sc5(__NR_setsockopt, cfd, K_SOL_SOCKET, SO_RCVTIMEO, (long)&tv, sizeof(tv));
    (void)sc5(__NR_setsockopt, cfd, K_SOL_SOCKET, SO_SNDTIMEO, (long)&tv, sizeof(tv));

    if (vinput_connect_unix(cfd, "ctl") < 0) {
        sc1(__NR_close, cfd);
        *ret_out = -ENODEV;
        return 1;
    }

    struct gp_ctl_req req;
    memset(&req, 0, sizeof(req));
    req.magic   = GP_CTL_MAGIC;
    req.version = GP_PROTO_VER;
    req.kind    = kind;
    req.dev_idx = idx;
    req.cookie  = cookie;
    req.cmd     = cmd;
    req.in_len  = in_len;
    req.out_cap = out_cap;
    req.flags   = writable ? GP_REQ_F_WRITABLE : 0U;
    req.raw_arg = (mode == GP_IOCTL_VALUE) ? (uint64_t)arg : 0ULL;

    struct k_iovec iov[2];
    struct k_msghdr msg;
    memset(&msg, 0, sizeof(msg));
    iov[0].iov_base = &req;
    iov[0].iov_len  = sizeof(req);
    msg.msg_iov     = iov;
    msg.msg_iovlen  = 1;
    if (in_len > 0U) {
        iov[1].iov_base = (void *)arg;
        iov[1].iov_len  = in_len;
        msg.msg_iovlen  = 2;
    }

    long sr;
    do {
        sr = sc3(__NR_sendmsg, cfd, (long)&msg, MSG_NOSIGNAL);
    } while (sr == -EINTR);
    if (sr < 0) {
        sc1(__NR_close, cfd);
        *ret_out = (sr == -EFAULT) ? -EFAULT : -ENODEV;
        return 1;
    }
    if ((size_t)sr != sizeof(req) + (size_t)in_len) {
        sc1(__NR_close, cfd);
        *ret_out = -ENODEV;
        return 1;
    }

    struct gp_ctl_resp resp;
    memset(&resp, 0, sizeof(resp));
    memset(&msg, 0, sizeof(msg));
    iov[0].iov_base = &resp;
    iov[0].iov_len  = sizeof(resp);
    msg.msg_iov     = iov;
    msg.msg_iovlen  = 1;
    if (out_cap > 0U) {
        iov[1].iov_base = (void *)arg;
        iov[1].iov_len  = out_cap;
        msg.msg_iovlen  = 2;
    }

    long rr;
    do {
        rr = sc3(__NR_recvmsg, cfd, (long)&msg, 0);
    } while (rr == -EINTR);
    sc1(__NR_close, cfd);

    if (rr < 0) {
        if (rr == -EFAULT) *ret_out = -EFAULT;
        else if (rr == -EAGAIN || rr == -EWOULDBLOCK) *ret_out = -ETIMEDOUT;
        else *ret_out = -ENODEV;
        return 1;
    }
    if ((size_t)rr < sizeof(resp) || resp.magic != GP_CTL_MAGIC) {
        *ret_out = -ENODEV;
        return 1;
    }
    if ((msg.msg_flags & K_MSG_TRUNC) || (size_t)rr < sizeof(resp) + (size_t)resp.out_len) {
        *ret_out = -EIO;
        return 1;
    }
    *ret_out = (long)resp.ret;
    return 1;
}

#else /* !JANUX_ENABLE_VINPUT */

static inline int vinput_is_enabled(void) { return 0; }
static inline void vinput_disable(void) {}
static inline int vinput_is_ioctl_cmd(uint32_t cmd) { (void)cmd; return 0; }
static inline int vinput_is_sys_dev_char_entry(const char *s) { (void)s; return 0; }
static inline void vinput_init(void) {}
static inline int vinput_identify_fd(int fd, uint8_t *k, uint8_t *i, int *w, uint64_t *c) {
    (void)fd; (void)k; (void)i; (void)w; (void)c; return 0;
}
static inline int vinput_is_uevent_fd(int fd) { (void)fd; return 0; }
static inline int vinput_classify_fd(int fd) { (void)fd; return VINPUT_FD_NONE; }
static inline long vinput_open_uevent_socket(long type) { (void)type; return -EACCES; }
static inline void vinput_patch_vpath_stat(const char *vpath, struct stat *st) {
    (void)vpath; (void)st;
}
static inline void vinput_patch_vpath_statx(const char *vpath, struct statx *stx) {
    (void)vpath; (void)stx;
}
static inline void vinput_patch_fd_stat(int fd, struct stat *st, char *p1, char *p2) {
    (void)fd; (void)st; (void)p1; (void)p2;
}
static inline void vinput_patch_fd_statx(int fd, struct statx *stx, char *p1, char *p2) {
    (void)fd; (void)stx; (void)p1; (void)p2;
}
static inline int vinput_try_open(const char *host_path, const char *vpath, long flags, long *ret_out) {
    (void)host_path; (void)vpath; (void)flags; (void)ret_out; return 0;
}
static inline int vinput_try_ioctl(int fd, uint32_t cmd, unsigned long arg, long *ret_out) {
    (void)fd; (void)cmd; (void)arg; (void)ret_out; return 0;
}

#endif /* JANUX_ENABLE_VINPUT */
