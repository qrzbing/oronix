/* Included by janux/janux.c (Unity Build).
 * Transparent virtual /dev/bus/usb/BBB/DDD open-FD broker (via SCM_RIGHTS) and
 * shared virtual-device helpers (/sys/dev/char selective filter & idle NETLINK_KOBJECT_UEVENT).
 * Gated by JANUX_ENABLE_VUSB; compiles down to zero-cost inline stubs when disabled.
 */

#if JANUX_ENABLE_VUSB

#include "jx_vusb_proto.h"

static char g_vusb_dir[PATH_MAX_LEN];
static size_t g_vusb_dir_len;

static inline int vusb_is_enabled(void) { return g_vusb_enabled; }
static inline void vusb_disable(void) { g_vusb_enabled = 0; }

static void vusb_init(void) {
    g_vusb_enabled = 0;
    g_vusb_dir[0] = '\0';
    g_vusb_dir_len = 0;

    int bi = find_bind_by_guest("/dev/bus/usb");
    if (bi < 0 || c_strcmp(g_binds[bi].guest, "/dev/bus/usb") != 0) return;

    const char *h = g_binds[bi].host;
    size_t hl = g_binds[bi].host_len;
    if (hl == 0) return;

    size_t dir_len = 0;
    if (hl > 4 && c_strcmp(h + hl - 4, "/dev") == 0) {
        dir_len = hl - 4;
    } else {
        /* Only accept non-/dev suffix when <parent>/ctl exists (prevents -b /dev/bus/usb:/dev/bus/usb false activation). */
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

    if (dir_len == 0 || dir_len + 16 >= sizeof(g_vusb_dir)) return;
    memcpy(g_vusb_dir, h, dir_len);
    g_vusb_dir[dir_len] = '\0';
    g_vusb_dir_len = dir_len;
    g_vusb_enabled = 1;
}

static inline uint64_t vusb_makedev(uint32_t maj, uint32_t min) {
    return (((uint64_t)(maj & 0x00000FFFU)) << 8)  |
           (((uint64_t)(maj & 0xFFFFF000U)) << 32) |
           (((uint64_t)(min & 0x000000FFU)))       |
           (((uint64_t)(min & 0xFFFFFF00U)) << 12);
}

static int vusb_parse_3digit(const char *s, uint16_t max_val, uint16_t *out) {
    if (s[0] < '0' || s[0] > '9' ||
        s[1] < '0' || s[1] > '9' ||
        s[2] < '0' || s[2] > '9') {
        return 0;
    }
    uint32_t v = (uint32_t)(s[0] - '0') * 100U +
                 (uint32_t)(s[1] - '0') * 10U +
                 (uint32_t)(s[2] - '0');
    if (v < 1U || v > (uint32_t)max_val) return 0;
    *out = (uint16_t)v;
    return 1;
}

static int vusb_match_vpath(const char *vpath, uint16_t *bus_out, uint16_t *dev_out) {
    if (!vpath || c_strncmp(vpath, "/dev/bus/usb/", 13) != 0) return 0;
    const char *p = vpath + 13;
    uint16_t bus = 0, dev = 0;
    if (!vusb_parse_3digit(p, VUSB_MAX_BUS, &bus)) return 0;
    if (p[3] != '/') return 0;
    if (!vusb_parse_3digit(p + 4, VUSB_MAX_DEV, &dev)) return 0;
    if (p[7] != '\0') return 0;
    if (bus_out) *bus_out = bus;
    if (dev_out) *dev_out = dev;
    return 1;
}

static int vusb_is_sys_dev_char_entry(const char *s) {
    /* Match USB character nodes 189:0..189:16255 up to '\0' or '/' (reject leading zeros). */
    if (!s || s[0] != '1' || s[1] != '8' || s[2] != '9' || s[3] != ':') return 0;
    const char *p = s + 4;
    if (*p < '0' || *p > '9') return 0;
    if (*p == '0' && p[1] >= '0' && p[1] <= '9') return 0;
    uint32_t min = 0;
    while (*p >= '0' && *p <= '9') {
        min = min * 10U + (uint32_t)(*p++ - '0');
        if (min >= VUSB_MAX_MINOR) return 0;
    }
    if (*p != '\0' && *p != '/') return 0;
    return 1;
}

static void vusb_apply_stat_patch(struct stat *st, uint16_t bus, uint16_t dev) {
    uint32_t min = vusb_dev_minor(bus, dev);
    st->st_mode = (mode_t)(S_IFCHR | 0660);
    st->st_rdev = (dev_t)vusb_makedev(VUSB_USB_MAJOR, min);
    st->st_size = 0;
    st->st_blocks = 0;
}

static void vusb_apply_statx_patch(struct statx *stx, uint16_t bus, uint16_t dev) {
    uint32_t min = vusb_dev_minor(bus, dev);
    stx->stx_mode = (uint16_t)(S_IFCHR | 0660);
    stx->stx_rdev_major = VUSB_USB_MAJOR;
    stx->stx_rdev_minor = min;
    stx->stx_size = 0;
    stx->stx_blocks = 0;
    stx->stx_mask |= STATX_TYPE | STATX_MODE | STATX_SIZE;
}

static void __attribute__((noinline)) vusb_patch_vpath_stat(const char *vpath, struct stat *st) {
    if (!g_vusb_enabled || !st || !S_ISREG(st->st_mode) || st->st_size != 0) return;
    uint16_t bus = 0, dev = 0;
    if (vusb_match_vpath(vpath, &bus, &dev)) {
        vusb_apply_stat_patch(st, bus, dev);
    }
}

static void __attribute__((noinline)) vusb_patch_vpath_statx(const char *vpath, struct statx *stx) {
    if (!g_vusb_enabled || !stx || !S_ISREG(stx->stx_mode) || stx->stx_size != 0) return;
    uint16_t bus = 0, dev = 0;
    if (vusb_match_vpath(vpath, &bus, &dev)) {
        vusb_apply_statx_patch(stx, bus, dev);
    }
}

static int __attribute__((noinline)) vusb_identify_opath_fd(int fd, char *p1, char *p2,
                                                            uint16_t *bus_out, uint16_t *dev_out) {
    if (!g_vusb_enabled || fd < 0 || !p1 || !p2) return 0;
    char fd_path[64];
    fmt_proc_fd(fd_path, fd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)p1, PATH_MAX_LEN - 1);
    if (rl <= 0) return 0;
    p1[rl] = '\0';
    if (strip_rootfs_prefix(p1, p2, PATH_MAX_LEN) != 1) return 0;
    return vusb_match_vpath(p2, bus_out, dev_out);
}

static void __attribute__((noinline)) vusb_patch_fd_stat(int fd, struct stat *st, char *p1, char *p2) {
    if (!g_vusb_enabled || !st || !S_ISREG(st->st_mode) || st->st_size != 0) return;
    uint16_t bus = 0, dev = 0;
    if (vusb_identify_opath_fd(fd, p1, p2, &bus, &dev)) {
        vusb_apply_stat_patch(st, bus, dev);
    }
}

static void __attribute__((noinline)) vusb_patch_fd_statx(int fd, struct statx *stx, char *p1, char *p2) {
    if (!g_vusb_enabled || !stx || !S_ISREG(stx->stx_mode) || stx->stx_size != 0) return;
    uint16_t bus = 0, dev = 0;
    if (vusb_identify_opath_fd(fd, p1, p2, &bus, &dev)) {
        vusb_apply_statx_patch(stx, bus, dev);
    }
}

static long __attribute__((noinline)) vusb_connect_unix(int sfd, const char *name) {
    size_t nlen = c_strlen(name);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;

    int is_root = (g_vusb_dir_len == 1 && g_vusb_dir[0] == '/');
    size_t total = is_root ? (1 + nlen) : (g_vusb_dir_len + 1 + nlen);

    if (total < sizeof(un.sun_path)) {
        if (is_root) {
            un.sun_path[0] = '/';
            memcpy(un.sun_path + 1, name, nlen + 1);
        } else {
            memcpy(un.sun_path, g_vusb_dir, g_vusb_dir_len);
            un.sun_path[g_vusb_dir_len] = '/';
            memcpy(un.sun_path + g_vusb_dir_len + 1, name, nlen + 1);
        }
        long r;
        do {
            r = sc3(__NR_connect, sfd, (long)&un,
                    (long)(offsetof(struct sockaddr_un, sun_path) + total + 1));
        } while (r == -EINTR);
        return r;
    }

    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)g_vusb_dir, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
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

static long __attribute__((noinline)) vusb_open_device(const char *host_path, uint16_t bus,
                                                       uint16_t dev, long flags,
                                                       int *slot_idx, int *handled) {
    *handled = 1;
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st, AT_SYMLINK_NOFOLLOW);
    if (sr < 0) return sr; /* e.g. -ENOENT if placeholder missing */
    if (!S_ISREG(st.st_mode) || st.st_size != 0) {
        /* Real character device, directory, symlink, or non-empty regular file: fall through */
        *handled = 0;
        return 0;
    }
    if ((flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) return -EEXIST;

    /* Scratch buffers (host_path/vpath) are no longer needed; release before blocking IPC. */
    release_slot_now(slot_idx);

    int cfd = (int)sc3(__NR_socket, AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (cfd < 0) return cfd;

    struct k_timeval tv;
    tv.tv_sec = VUSB_CTL_TIMEOUT_MS / 1000L;
    tv.tv_usec = (VUSB_CTL_TIMEOUT_MS % 1000L) * 1000L;
    (void)sc5(__NR_setsockopt, cfd, K_SOL_SOCKET, SO_RCVTIMEO, (long)&tv, sizeof(tv));
    (void)sc5(__NR_setsockopt, cfd, K_SOL_SOCKET, SO_SNDTIMEO, (long)&tv, sizeof(tv));

    if (vusb_connect_unix(cfd, "ctl") < 0) {
        (void)sc1(__NR_close, cfd);
        return -ENODEV;
    }

    struct vusb_ctl_req req;
    memset(&req, 0, sizeof(req));
    req.magic   = VUSB_CTL_MAGIC;
    req.version = VUSB_PROTO_VER;
    req.op      = VUSB_OP_OPEN;
    req.bus     = bus;
    req.dev     = dev;
    req.flags   = (uint32_t)flags;

    struct k_iovec iov;
    struct k_msghdr msg;
    memset(&msg, 0, sizeof(msg));
    iov.iov_base   = &req;
    iov.iov_len    = sizeof(req);
    msg.msg_iov    = &iov;
    msg.msg_iovlen = 1;

    long wr;
    do {
        wr = sc3(__NR_sendmsg, cfd, (long)&msg, MSG_NOSIGNAL);
    } while (wr == -EINTR);
    if (wr != (long)sizeof(req)) {
        (void)sc1(__NR_close, cfd);
        return (wr == -EAGAIN || wr == -EWOULDBLOCK) ? -ETIMEDOUT : -ENODEV;
    }

    struct vusb_ctl_resp resp;
    memset(&resp, 0, sizeof(resp));
    uint8_t cbuf[128] __attribute__((aligned(8)));
    memset(cbuf, 0, sizeof(cbuf));

    memset(&msg, 0, sizeof(msg));
    iov.iov_base       = &resp;
    iov.iov_len        = sizeof(resp);
    msg.msg_iov        = &iov;
    msg.msg_iovlen     = 1;
    msg.msg_control    = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    long rr;
    do {
        rr = sc3(__NR_recvmsg, cfd, (long)&msg, K_MSG_CMSG_CLOEXEC);
    } while (rr == -EINTR);
    (void)sc1(__NR_close, cfd);

    if (rr < 0) {
        return (rr == -EAGAIN || rr == -EWOULDBLOCK) ? -ETIMEDOUT : -ENODEV;
    }

    int usb_fd = -1;
    int fd_count = 0;
    if (msg.msg_control && msg.msg_controllen >= sizeof(struct k_cmsghdr)) {
        size_t clen = (size_t)msg.msg_controllen;
        if (clen > sizeof(cbuf)) clen = sizeof(cbuf);
        size_t off = 0;
        while (off + sizeof(struct k_cmsghdr) <= clen) {
            struct k_cmsghdr ch;
            memcpy(&ch, cbuf + off, sizeof(ch));
            if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
            if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_RIGHTS) {
                size_t data_len = (size_t)ch.cmsg_len - sizeof(struct k_cmsghdr);
                size_t nfds = data_len / sizeof(int);
                const uint8_t *dp = cbuf + off + sizeof(struct k_cmsghdr);
                for (size_t i = 0; i < nfds; i++) {
                    int rfd = -1;
                    memcpy(&rfd, dp + i * sizeof(int), sizeof(int));
                    if (rfd < 0) continue;
                    fd_count++;
                    if (fd_count == 1) {
                        usb_fd = rfd;
                    } else {
                        (void)sc1(__NR_close, rfd);
                    }
                }
            }
            size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
            if (step == 0 || step > clen - off) break;
            off += step;
        }
    }

    if ((msg.msg_flags & (K_MSG_TRUNC | K_MSG_CTRUNC)) ||
        (size_t)rr < sizeof(resp) || fd_count > 1) {
        if (usb_fd >= 0) (void)sc1(__NR_close, usb_fd);
        return -EIO;
    }
    if (resp.magic != VUSB_CTL_MAGIC || resp.version != VUSB_PROTO_VER) {
        if (usb_fd >= 0) (void)sc1(__NR_close, usb_fd);
        return -EIO;
    }
    if (resp.err != 0) {
        if (usb_fd >= 0) (void)sc1(__NR_close, usb_fd);
        return (resp.err < 0 && resp.err >= -4095) ? (long)resp.err : -EIO;
    }
    if (!(resp.flags & VUSB_RESP_F_HAS_FD) || usb_fd < 0) {
        if (usb_fd >= 0) (void)sc1(__NR_close, usb_fd);
        return -EIO;
    }

    if (!(flags & O_CLOEXEC)) {
        (void)sc3(__NR_fcntl, usb_fd, F_SETFD, 0);
    }
    if (flags & O_NONBLOCK) {
        long fl = sc3(__NR_fcntl, usb_fd, F_GETFL, 0);
        if (fl >= 0) (void)sc3(__NR_fcntl, usb_fd, F_SETFL, fl | O_NONBLOCK);
    }
    return usb_fd;
}

static int __attribute__((noinline)) vusb_try_open(const char *host_path, const char *vpath,
                                                   long flags, int *slot_idx, long *ret_out) {
    uint16_t bus = 0, dev = 0;
    if (!vusb_match_vpath(vpath, &bus, &dev)) return 0;
    int handled = 0;
    long r = vusb_open_device(host_path, bus, dev, flags, slot_idx, &handled);
    if (!handled) return 0;
    *ret_out = r;
    return 1;
}

#else /* !JANUX_ENABLE_VUSB */

static inline int vusb_is_enabled(void) { return 0; }
static inline void vusb_disable(void) {}
static inline int vusb_is_sys_dev_char_entry(const char *s) { (void)s; return 0; }
static inline void vusb_init(void) {}
static inline void vusb_patch_vpath_stat(const char *vpath, struct stat *st) {
    (void)vpath; (void)st;
}
static inline void vusb_patch_vpath_statx(const char *vpath, struct statx *stx) {
    (void)vpath; (void)stx;
}
static inline void vusb_patch_fd_stat(int fd, struct stat *st, char *p1, char *p2) {
    (void)fd; (void)st; (void)p1; (void)p2;
}
static inline void vusb_patch_fd_statx(int fd, struct statx *stx, char *p1, char *p2) {
    (void)fd; (void)stx; (void)p1; (void)p2;
}
static inline int vusb_try_open(const char *host_path, const char *vpath,
                                long flags, int *slot_idx, long *ret_out) {
    (void)host_path; (void)vpath; (void)flags; (void)slot_idx; (void)ret_out; return 0;
}

#endif /* JANUX_ENABLE_VUSB */

/* --- Shared virtual-device helpers (/sys/dev/char selective filter & idle NETLINK_KOBJECT_UEVENT) --- */

static inline int vdev_has_sys_dev_char_filter(void) {
    return vinput_is_enabled() || vusb_is_enabled();
}

static inline int vdev_is_sys_dev_char_entry(const char *s) {
    return (vinput_is_enabled() && vinput_is_sys_dev_char_entry(s)) ||
           (vusb_is_enabled() && vusb_is_sys_dev_char_entry(s));
}

/* Treat 0-byte regular-file virtual char-device placeholders (/dev/input/event*, /dev/hidraw*,
 * /dev/bus/usb/BBB/DDD) like S_ISCHR for RO mount open/access checks so O_RDWR device I/O works
 * while creating or unlinking files in those directories stays blocked with -EROFS. */
static inline int vdev_is_char_placeholder(const char *vpath, const struct stat *st) {
    if (!vpath || !st || !S_ISREG(st->st_mode) || st->st_size != 0) return 0;
#if JANUX_ENABLE_VINPUT
    if (vinput_is_enabled()) {
        uint8_t kind = 0, idx = 0;
        if (vinput_match_vpath(vpath, &kind, &idx)) return 1;
    }
#endif
#if JANUX_ENABLE_VUSB
    if (vusb_is_enabled() && vusb_match_vpath(vpath, NULL, NULL)) return 1;
#endif
    return 0;
}

#if JANUX_ENABLE_VINPUT || JANUX_ENABLE_VUSB

#define VDEV_UEVENT_PREFIX     "oxue:"
#define VDEV_UEVENT_PREFIX_LEN 5U

static uint32_t g_uevent_seq;

static inline int vdev_uevent_enabled(void) {
    return vinput_is_enabled() || vusb_is_enabled();
}

/* systemd >=256 libudev verifies fstatfs(dirfd).f_type == SYSFS_MAGIC on /sys/devices/...;
 * spoof SYSFS_MAGIC for virtual /sys bind mounts when vinput or vusb is active. */
static void __attribute__((noinline)) vdev_patch_sysfs_statfs(const char *vpath, void *buf) {
    if (!vdev_has_sys_dev_char_filter() || !vpath || !buf) return;
    if (vpath[0] == '/' && vpath[1] == 's' && vpath[2] == 'y' && vpath[3] == 's' &&
        (vpath[4] == '/' || vpath[4] == '\0')) {
        long magic = K_SYSFS_MAGIC;
        memcpy(buf, &magic, sizeof(magic));
    }
}

static void __attribute__((noinline)) vdev_patch_fd_statfs(int fd, void *buf, char *p1, char *p2) {
    if (!vdev_has_sys_dev_char_filter() || fd < 0 || !buf || !p1 || !p2) return;
    char fd_path[64];
    fmt_proc_fd(fd_path, fd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)p1, PATH_MAX_LEN - 1);
    if (rl <= 0) return;
    p1[rl] = '\0';
    if (strip_rootfs_prefix(p1, p2, PATH_MAX_LEN) != 1) return;
    vdev_patch_sysfs_statfs(p2, buf);
}

static int vdev_parse_uevent_addr(const struct sockaddr_un *un, uint32_t alen) {
    if (!un || alen < offsetof(struct sockaddr_un, sun_path) + 1U + VDEV_UEVENT_PREFIX_LEN + 3U ||
        alen > sizeof(struct sockaddr_un) || un->sun_family != AF_UNIX) {
        return 0;
    }
    const char *p = un->sun_path;
    size_t len = (size_t)alen - offsetof(struct sockaddr_un, sun_path);
    if (p[0] != '\0' || c_strncmp(p + 1, VDEV_UEVENT_PREFIX, VDEV_UEVENT_PREFIX_LEN) != 0) {
        return 0;
    }
    size_t pos = 1U + VDEV_UEVENT_PREFIX_LEN;
    if (pos >= len || p[pos] < '0' || p[pos] > '9') return 0;
    while (pos < len && p[pos] >= '0' && p[pos] <= '9') pos++;
    if (pos >= len || p[pos] != ':') return 0;
    pos++;
    if (pos >= len || p[pos] < '0' || p[pos] > '9') return 0;
    while (pos < len && p[pos] >= '0' && p[pos] <= '9') pos++;
    return pos == len;
}

static int __attribute__((noinline)) vdev_is_uevent_fd(int fd) {
    if (!vdev_uevent_enabled() || fd < 0) return 0;
    struct sockaddr_un un;
    uint32_t alen = sizeof(un);
    if (sc3(__NR_getsockname, fd, (long)&un, (long)&alen) != 0) return 0;
    return vdev_parse_uevent_addr(&un, alen);
}

static int __attribute__((noinline)) vdev_classify_fd(int fd) {
    if (!vdev_uevent_enabled() || fd < 0) return VINPUT_FD_NONE;
    struct sockaddr_un un;
    uint32_t alen = sizeof(un);
    if (sc3(__NR_getsockname, fd, (long)&un, (long)&alen) != 0) return VINPUT_FD_NONE;
#if JANUX_ENABLE_VINPUT
    if (vinput_is_enabled() && vinput_parse_addr(&un, alen, NULL, NULL, NULL, NULL)) {
        return VINPUT_FD_DEV;
    }
#endif
    if (vdev_parse_uevent_addr(&un, alen)) return VINPUT_FD_UEVENT;
    return VINPUT_FD_NONE;
}

static int vdev_bind_uevent_addr(int sfd) {
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    struct sockaddr_un local;
    long br = -EADDRINUSE;
    for (int attempt = 0; attempt < 64; attempt++) {
        uint32_t seq = __atomic_add_fetch(&g_uevent_seq, 1U, __ATOMIC_RELAXED);
        memset(&local, 0, sizeof(local));
        local.sun_family = AF_UNIX;
        size_t pos = 0;
        local.sun_path[pos++] = '\0';
        memcpy(local.sun_path + pos, VDEV_UEVENT_PREFIX, VDEV_UEVENT_PREFIX_LEN);
        pos += VDEV_UEVENT_PREFIX_LEN;
        pos += fmt_u64(local.sun_path + pos, pid);
        local.sun_path[pos++] = ':';
        pos += fmt_u64(local.sun_path + pos, seq);
        uint32_t alen = (uint32_t)(offsetof(struct sockaddr_un, sun_path) + pos);
        br = sc3(__NR_bind, sfd, (long)&local, (long)alen);
        if (br == 0 || br != -EADDRINUSE) break;
    }
    return br == 0 ? 0 : -1;
}

static long __attribute__((noinline)) vdev_open_idle_uevent_socket(long type) {
    long stype = (long)SOCK_DGRAM | (type & (long)(SOCK_NONBLOCK | SOCK_CLOEXEC));
    int sfd = (int)sc3(__NR_socket, AF_UNIX, stype, 0);
    if (sfd < 0) return -EACCES;
    if (vdev_bind_uevent_addr(sfd) != 0) {
        (void)sc1(__NR_close, sfd);
        return -EACCES;
    }
    return sfd;
}

/* AF_UNIX substitute for Android-denied NETLINK_KOBJECT_UEVENT sockets.
 * Bound to abstract "\0oxue:<pid>:<seq>" for stateless identification across dup/fork/execve.
 * When vusb is active, subscribes over SOCK_SEQPACKET to <g_vusb_dir>/ctl for live kernel
 * uevent datagrams; gracefully falls back to an idle SOCK_DGRAM socket if ctl is unavailable. */
static long __attribute__((noinline)) vdev_open_uevent_socket(long type) {
    int base_type = (int)(type & 0xFFL);
    if (base_type != SOCK_DGRAM && base_type != SOCK_RAW) return -EACCES;

#if JANUX_ENABLE_VUSB
    if (vusb_is_enabled()) {
        int sfd = (int)sc3(__NR_socket, AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
        if (sfd >= 0) {
            if (vdev_bind_uevent_addr(sfd) == 0) {
                struct k_timeval tv;
                tv.tv_sec = 1L;
                tv.tv_usec = 500000L;
                (void)sc5(__NR_setsockopt, sfd, K_SOL_SOCKET, SO_RCVTIMEO, (long)&tv, sizeof(tv));
                (void)sc5(__NR_setsockopt, sfd, K_SOL_SOCKET, SO_SNDTIMEO, (long)&tv, sizeof(tv));

                if (vusb_connect_unix(sfd, "ctl") == 0) {
                    struct vusb_ctl_req req;
                    memset(&req, 0, sizeof(req));
                    req.magic   = VUSB_CTL_MAGIC;
                    req.version = VUSB_PROTO_VER;
                    req.op      = VUSB_OP_SUBSCRIBE_UEVENT;

                    struct k_iovec iov;
                    struct k_msghdr msg;
                    memset(&msg, 0, sizeof(msg));
                    iov.iov_base   = &req;
                    iov.iov_len    = sizeof(req);
                    msg.msg_iov    = &iov;
                    msg.msg_iovlen = 1;

                    long wr;
                    do {
                        wr = sc3(__NR_sendmsg, sfd, (long)&msg, MSG_NOSIGNAL);
                    } while (wr == -EINTR);

                    if (wr == (long)sizeof(req)) {
                        struct vusb_ctl_resp resp;
                        memset(&resp, 0, sizeof(resp));
                        memset(&msg, 0, sizeof(msg));
                        iov.iov_base   = &resp;
                        iov.iov_len    = sizeof(resp);
                        msg.msg_iov    = &iov;
                        msg.msg_iovlen = 1;

                        long rr;
                        do {
                            rr = sc3(__NR_recvmsg, sfd, (long)&msg, K_MSG_CMSG_CLOEXEC);
                        } while (rr == -EINTR);

                        if (rr == (long)sizeof(resp) &&
                            !(msg.msg_flags & (K_MSG_TRUNC | K_MSG_CTRUNC)) &&
                            resp.magic == VUSB_CTL_MAGIC &&
                            resp.version == VUSB_PROTO_VER &&
                            resp.err == 0) {
                            tv.tv_sec = 0;
                            tv.tv_usec = 0;
                            (void)sc5(__NR_setsockopt, sfd, K_SOL_SOCKET, SO_RCVTIMEO, (long)&tv, sizeof(tv));
                            (void)sc5(__NR_setsockopt, sfd, K_SOL_SOCKET, SO_SNDTIMEO, (long)&tv, sizeof(tv));
                            if (!(type & SOCK_CLOEXEC)) {
                                (void)sc3(__NR_fcntl, sfd, F_SETFD, 0);
                            }
                            if (type & SOCK_NONBLOCK) {
                                long fl = sc3(__NR_fcntl, sfd, F_GETFL, 0);
                                if (fl >= 0) (void)sc3(__NR_fcntl, sfd, F_SETFL, fl | O_NONBLOCK);
                            }
                            return sfd;
                        }
                    }
                }
            }
            (void)sc1(__NR_close, sfd);
        }
    }
#endif

    return vdev_open_idle_uevent_socket(type);
}

static void __attribute__((noinline)) vdev_patch_uevent_recvmsg(struct k_msghdr *msg,
                                                                uint32_t orig_namelen) {
    if (!msg) return;
    if (msg->msg_name && orig_namelen >= (uint32_t)sizeof(struct k_sockaddr_nl)) {
        struct k_sockaddr_nl from;
        memset(&from, 0, sizeof(from));
        from.nl_family = K_AF_NETLINK;
        from.nl_pid = 0;     /* kernel origin */
        from.nl_groups = 1U; /* NETLINK_KOBJECT_UEVENT KERNEL multicast group */
        memcpy(msg->msg_name, &from, sizeof(from));
        msg->msg_namelen = (uint32_t)sizeof(from);
    }
    if (msg->msg_control && msg->msg_controllen >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
        size_t clen = (size_t)msg->msg_controllen;
        uint8_t *buf = (uint8_t *)msg->msg_control;
        size_t off = 0;
        while (off + sizeof(struct k_cmsghdr) <= clen) {
            struct k_cmsghdr ch;
            memcpy(&ch, buf + off, sizeof(ch));
            if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
            if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
                ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
                struct k_ucred cr;
                cr.pid = 0;
                cr.uid = 0;
                cr.gid = 0;
                memcpy(buf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
            }
            size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
            if (step == 0 || step > clen - off) break;
            off += step;
        }
    }
}

/* When UsbServer closes a subscriber (e.g. kill-switch disconnect), convert the EOF'd
 * SOCK_SEQPACKET fd into a quiet idle SOCK_DGRAM uevent fd so poll/recvmsg loops never spin. */
static long __attribute__((noinline)) vdev_handle_uevent_eof(int fd, struct k_msghdr *msg, long flags) {
    long fdfl = sc3(__NR_fcntl, fd, F_GETFD, 0);
    long fl = sc3(__NR_fcntl, fd, F_GETFL, 0);
    int cloexec = (fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
    int nonblock = (fl >= 0 && (fl & O_NONBLOCK) != 0);
    long idle = vdev_open_idle_uevent_socket(
        (long)SOCK_DGRAM | (nonblock ? (long)SOCK_NONBLOCK : 0L) | (long)SOCK_CLOEXEC);
    if (idle < 0) return 0;
    long dr = sc3(__NR_dup3, idle, fd, cloexec ? O_CLOEXEC : 0);
    (void)sc1(__NR_close, idle);
    if (dr < 0) return 0;
    if (nonblock || ((flags & K_MSG_DONTWAIT) != 0)) {
        return -EAGAIN;
    }
    return sc3(__NR_recvmsg, fd, (long)msg, flags);
}

#else /* !JANUX_ENABLE_VINPUT && !JANUX_ENABLE_VUSB */

static inline int vdev_uevent_enabled(void) { return 0; }
static inline void vdev_patch_sysfs_statfs(const char *vpath, void *buf) { (void)vpath; (void)buf; }
static inline void vdev_patch_fd_statfs(int fd, void *buf, char *p1, char *p2) {
    (void)fd; (void)buf; (void)p1; (void)p2;
}
static inline int vdev_is_uevent_fd(int fd) { (void)fd; return 0; }
static inline int vdev_classify_fd(int fd) { (void)fd; return VINPUT_FD_NONE; }
static inline long vdev_open_uevent_socket(long type) { (void)type; return -EACCES; }
static inline void vdev_patch_uevent_recvmsg(struct k_msghdr *msg, uint32_t orig_namelen) {
    (void)msg; (void)orig_namelen;
}
static inline long vdev_handle_uevent_eof(int fd, struct k_msghdr *msg, long flags) {
    (void)fd; (void)msg; (void)flags; return 0;
}

#endif /* JANUX_ENABLE_VINPUT || JANUX_ENABLE_VUSB */
