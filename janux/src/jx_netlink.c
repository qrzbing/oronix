/* Included by janux/janux.c (Unity Build).
 * Android 11+ SELinux AF_NETLINK RTM_GETLINK synthetic fallback and
 * virtual CLONE_NEWNET loopback ACK emulation (socketpair swap, zero recvfrom trap).
 *
 * Android 11+ SELinux denies AF_NETLINK RTM_GETLINK dumps (EACCES) to hide MAC addresses,
 * causing glibc if_nameindex() to return NULL (crashing callers like WPS libkccservice.so) and
 * getifaddrs() to spin retrying if RTM_GETADDR returns an ifindex absent from RTM_GETLINK.
 * Mirror Bionic's ifaddrs approach: collect ifindexes from RTM_GETADDR + SIOCGIFNAME/SIOCGIFFLAGS
 * (no IFLA_ADDRESS / MAC) and synthesize RTM_NEWLINK + NLMSG_DONE when the kernel denies it.
 *
 * In virtual CLONE_NEWNET (bwrap --unshare-net / --unshare-all), intercept NETLINK_ROUTE
 * RTM_NEWADDR / RTM_NEWLINK requests BEFORE hitting the host kernel and swap the fd onto an
 * AF_UNIX SOCK_DGRAM socketpair preloaded with the 36-byte NLMSG_ERROR ACK so recv() succeeds
 * directly in-kernel with zero __NR_recvfrom BPF trap and zero leaked FDs.
 * shortcut: covers sendto(addrlen=12)+recvmsg dumps (glibc); extend to sendmsg/recvfrom if needed.
 */

#define NL_PENDING_MAX 8

static struct {
    uint64_t key;
    uint32_t seq;
    uint32_t nl_pid;
} g_nl_pending[NL_PENDING_MAX];
static int g_nl_pending_cnt;

#if JANUX_ENABLE_DYN_MOUNT
#define NL_VACK_MAX 16

struct nl_vack_pkt {
    struct k_nlmsghdr hdr;
    int32_t           error;
    struct k_nlmsghdr req;
};
_Static_assert(sizeof(struct nl_vack_pkt) == 36, "nl_vack_pkt size mismatch");

static struct {
    uint64_t dev;
    uint64_t ino;
    uint32_t nl_pid;
    int32_t  hint_fd;
    uint32_t used;
    uint32_t _pad;
} g_nl_vack[NL_VACK_MAX];
static volatile uint64_t g_nl_vack_lock; /* (pid << 32) | (tid ? tid : 1); 0 = unlocked */
static int g_nl_vack_cnt;
static uint32_t g_nl_vack_evict;

static inline int nl_vack_holds_lock(uint64_t self_id) {
    uint64_t cur = __atomic_load_n(&g_nl_vack_lock, __ATOMIC_ACQUIRE);
    return cur != 0ULL && cur == self_id;
}

static int nl_vack_lock_acquire(uint32_t pid, uint32_t tid) {
    uint64_t self = ((uint64_t)pid << 32) | (tid ? tid : 1U);
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_nl_vack_lock, __ATOMIC_ACQUIRE);
        if (cur == 0ULL) {
            if (__atomic_compare_exchange_n(&g_nl_vack_lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return 0;
            }
        } else if ((uint32_t)(cur >> 32) != pid) {
            /* Recover stale lock inherited across untrapped multithreaded fork(). */
            if (__atomic_compare_exchange_n(&g_nl_vack_lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return 1;
            }
        }
        cpu_relax();
    }
}

static inline void nl_vack_lock_release(void) {
    __atomic_store_n(&g_nl_vack_lock, 0ULL, __ATOMIC_RELEASE);
}

static void nl_vack_recount_locked(void) {
    int cnt = 0;
    for (int i = 0; i < NL_VACK_MAX; i++) {
        if (g_nl_vack[i].used) cnt++;
    }
    __atomic_store_n(&g_nl_vack_cnt, cnt, __ATOMIC_RELEASE);
}

static int __attribute__((noinline)) nl_vack_lookup(int fd, uint32_t *nl_pid_out) {
    if (fd < 0 || __atomic_load_n(&g_nl_vack_cnt, __ATOMIC_ACQUIRE) <= 0) return 0;
    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode)) return 0;
    uint64_t dev = (uint64_t)st.st_dev;
    uint64_t ino = (uint64_t)st.st_ino;
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    if (nl_vack_lock_acquire(pid, tid)) nl_vack_recount_locked();
    int found = 0;
    uint32_t npid = 0;
    for (int i = 0; i < NL_VACK_MAX; i++) {
        if (g_nl_vack[i].used && g_nl_vack[i].dev == dev && g_nl_vack[i].ino == ino) {
            npid = g_nl_vack[i].nl_pid;
            g_nl_vack[i].hint_fd = fd;
            found = 1;
            break;
        }
    }
    nl_vack_lock_release();
    if (found && nl_pid_out) *nl_pid_out = npid;
    return found;
}

static void __attribute__((noinline)) nl_vack_put(int fd, uint64_t dev, uint64_t ino,
                                                  uint32_t nl_pid) {
    if (fd < 0) return;
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    if (nl_vack_lock_acquire(pid, tid)) nl_vack_recount_locked();
    int empty = -1;
    for (int i = 0; i < NL_VACK_MAX; i++) {
        if (g_nl_vack[i].used) {
            if (g_nl_vack[i].dev == dev && g_nl_vack[i].ino == ino) {
                g_nl_vack[i].nl_pid = nl_pid;
                g_nl_vack[i].hint_fd = fd;
                nl_vack_lock_release();
                return;
            }
        } else if (empty < 0) {
            empty = i;
        }
    }
    if (empty >= 0) {
        g_nl_vack[empty].dev = dev;
        g_nl_vack[empty].ino = ino;
        g_nl_vack[empty].nl_pid = nl_pid;
        g_nl_vack[empty].hint_fd = fd;
        g_nl_vack[empty].used = 1;
        __atomic_add_fetch(&g_nl_vack_cnt, 1, __ATOMIC_RELEASE);
        nl_vack_lock_release();
        return;
    }
    nl_vack_lock_release();

    /* Table full: probe one slot at a time outside the lock to reclaim closed/reused fds */
    for (int i = 0; i < NL_VACK_MAX; i++) {
        int hfd = -1;
        uint64_t pdev = 0, pino = 0;
        if (nl_vack_lock_acquire(pid, tid)) nl_vack_recount_locked();
        if (g_nl_vack[i].used) {
            hfd = g_nl_vack[i].hint_fd;
            pdev = g_nl_vack[i].dev;
            pino = g_nl_vack[i].ino;
        }
        nl_vack_lock_release();

        struct stat st;
        int alive = (hfd >= 0 && sc2(__NR_fstat, hfd, (long)&st) == 0 &&
                     S_ISSOCK(st.st_mode) &&
                     (uint64_t)st.st_dev == pdev &&
                     (uint64_t)st.st_ino == pino);
        if (!alive) {
            if (nl_vack_lock_acquire(pid, tid)) nl_vack_recount_locked();
            for (int j = 0; j < NL_VACK_MAX; j++) {
                if (g_nl_vack[j].used && g_nl_vack[j].dev == dev && g_nl_vack[j].ino == ino) {
                    g_nl_vack[j].nl_pid = nl_pid;
                    g_nl_vack[j].hint_fd = fd;
                    nl_vack_lock_release();
                    return;
                }
            }
            if (!g_nl_vack[i].used ||
                (g_nl_vack[i].dev == pdev && g_nl_vack[i].ino == pino)) {
                int was_used = (int)g_nl_vack[i].used;
                g_nl_vack[i].dev = dev;
                g_nl_vack[i].ino = ino;
                g_nl_vack[i].nl_pid = nl_pid;
                g_nl_vack[i].hint_fd = fd;
                g_nl_vack[i].used = 1;
                if (!was_used) __atomic_add_fetch(&g_nl_vack_cnt, 1, __ATOMIC_RELEASE);
                nl_vack_lock_release();
                return;
            }
            nl_vack_lock_release();
        }
    }

    /* All entries are live: overwrite round-robin */
    if (nl_vack_lock_acquire(pid, tid)) nl_vack_recount_locked();
    for (int j = 0; j < NL_VACK_MAX; j++) {
        if (g_nl_vack[j].used && g_nl_vack[j].dev == dev && g_nl_vack[j].ino == ino) {
            g_nl_vack[j].nl_pid = nl_pid;
            g_nl_vack[j].hint_fd = fd;
            nl_vack_lock_release();
            return;
        }
    }
    int ev = (int)(g_nl_vack_evict++ % (uint32_t)NL_VACK_MAX);
    int was_used = (int)g_nl_vack[ev].used;
    g_nl_vack[ev].dev = dev;
    g_nl_vack[ev].ino = ino;
    g_nl_vack[ev].nl_pid = nl_pid;
    g_nl_vack[ev].hint_fd = fd;
    g_nl_vack[ev].used = 1;
    if (!was_used) __atomic_add_fetch(&g_nl_vack_cnt, 1, __ATOMIC_RELEASE);
    nl_vack_lock_release();
}

static int __attribute__((noinline)) nl_try_vnetns_sendto(long fd, const void *buf, size_t len,
                                                          const void *addr, long *ret_out) {
    if (len > 0x7fffffffUL) return 0;
    struct k_sockaddr_nl dst;
    struct k_nlmsghdr nh;
    memcpy(&dst, addr, sizeof(dst));
    memcpy(&nh, buf, sizeof(nh));
    if (dst.nl_family != K_AF_NETLINK || dst.nl_pid != 0 || dst.nl_groups != 0 ||
        !(nh.nlmsg_flags & K_NLM_F_REQUEST) ||
        nh.nlmsg_len < sizeof(struct k_nlmsghdr) || nh.nlmsg_len > len ||
        (nh.nlmsg_type != K_RTM_NEWADDR && nh.nlmsg_type != K_RTM_NEWLINK)) {
        return 0;
    }

    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t local_nl_pid = 0;
    int is_vack = nl_vack_lookup((int)fd, &local_nl_pid);
    if (!is_vack) {
        struct k_sockaddr_nl local;
        uint32_t llen = sizeof(local);
        memset(&local, 0, sizeof(local));
        if (sc3(__NR_getsockname, fd, (long)&local, (long)&llen) != 0 ||
            llen < 12U || local.nl_family != K_AF_NETLINK) {
            return 0;
        }
        local_nl_pid = local.nl_pid;
        if (local_nl_pid == 0 && __atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE)) {
            local_nl_pid = pid;
        }
    }

    /* Requests without NLM_F_ACK need no reply: succeed without swapping fd or touching host netlink. */
    if (!(nh.nlmsg_flags & K_NLM_F_ACK)) {
        *ret_out = (long)len;
        return 1;
    }

    uint32_t bound_pid = local_nl_pid ? local_nl_pid : (nh.nlmsg_pid ? nh.nlmsg_pid : pid);
    uint32_t ack_pid = nh.nlmsg_pid ? nh.nlmsg_pid : bound_pid;
    long fdflags = sc3(__NR_fcntl, fd, F_GETFD, 0);
    long flflags = sc3(__NR_fcntl, fd, F_GETFL, 0);
    int cloexec = (fdflags >= 0 && (fdflags & FD_CLOEXEC)) != 0;
    int nonblock = (flflags >= 0 && (flflags & O_NONBLOCK)) != 0;

    int sv[2] = { -1, -1 };
    long sr = sc4(__NR_socketpair, AF_UNIX,
                  SOCK_DGRAM | SOCK_CLOEXEC | (nonblock ? SOCK_NONBLOCK : 0),
                  0, (long)sv);
    if (sr < 0) {
        *ret_out = sr;
        return 1;
    }

    if (is_vack) {
        uint8_t qbuf[128];
        for (int q = 0; q < 16; q++) {
            long qn = sc6(__NR_recvfrom, fd, (long)qbuf, (long)sizeof(qbuf), K_MSG_DONTWAIT, 0, 0);
            if (qn <= 0) break;
            (void)sc6(__NR_sendto, sv[1], (long)qbuf, qn, K_MSG_DONTWAIT | MSG_NOSIGNAL, 0, 0);
        }
    }

    struct nl_vack_pkt ack;
    ack.hdr.nlmsg_len = (uint32_t)sizeof(ack);
    ack.hdr.nlmsg_type = K_NLMSG_ERROR;
    ack.hdr.nlmsg_flags = K_NLM_F_CAPPED;
    ack.hdr.nlmsg_seq = nh.nlmsg_seq;
    ack.hdr.nlmsg_pid = ack_pid;
    ack.error = 0;
    ack.req = nh;
    (void)sc6(__NR_sendto, sv[1], (long)&ack, (long)sizeof(ack),
              K_MSG_DONTWAIT | MSG_NOSIGNAL, 0, 0);

    (void)sc1(__NR_close, sv[1]);
    long dr = sc3(__NR_dup3, sv[0], fd, cloexec ? O_CLOEXEC : 0);
    (void)sc1(__NR_close, sv[0]);
    if (dr < 0) {
        *ret_out = dr;
        return 1;
    }

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) == 0) {
        nl_vack_put((int)fd, (uint64_t)st.st_dev, (uint64_t)st.st_ino, bound_pid);
    }
    *ret_out = (long)len;
    return 1;
}
#else
static inline int nl_vack_holds_lock(uint64_t self_id) { (void)self_id; return 0; }
static inline int nl_vack_lookup(int fd, uint32_t *nl_pid_out) {
    (void)fd; (void)nl_pid_out; return 0;
}
#endif

static void nl_pending_put(uint32_t pid, int fd, uint32_t seq, uint32_t nl_pid) {
    if (fd < 0) return;
    uint64_t want = ((uint64_t)pid << 32) | (uint32_t)fd;
    for (int pass = 0; pass < 2; pass++) {
        for (int i = 0; i < NL_PENDING_MAX; i++) {
            uint64_t cur = __atomic_load_n(&g_nl_pending[i].key, __ATOMIC_ACQUIRE);
            int ok = (pass == 0) ? (cur == want || cur == 0) : (cur != 1 && (uint32_t)(cur >> 32) != pid);
            if (!ok) continue;
            if (__atomic_compare_exchange_n(&g_nl_pending[i].key, &cur, 1ULL, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                g_nl_pending[i].seq = seq;
                g_nl_pending[i].nl_pid = nl_pid;
                __atomic_store_n(&g_nl_pending[i].key, want, __ATOMIC_RELEASE);
                if (cur == 0) __atomic_add_fetch(&g_nl_pending_cnt, 1, __ATOMIC_RELEASE);
                return;
            }
        }
    }
}

static int nl_pending_take(uint32_t pid, int fd, int peek, uint32_t *seq, uint32_t *nl_pid) {
    if (fd < 0 || __atomic_load_n(&g_nl_pending_cnt, __ATOMIC_ACQUIRE) <= 0) return 0;
    uint64_t want = ((uint64_t)pid << 32) | (uint32_t)fd;
    for (int i = 0; i < NL_PENDING_MAX; i++) {
        uint64_t cur = __atomic_load_n(&g_nl_pending[i].key, __ATOMIC_ACQUIRE);
        if (cur != want) continue;
        if (__atomic_compare_exchange_n(&g_nl_pending[i].key, &cur, 1ULL, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            *seq = g_nl_pending[i].seq;
            *nl_pid = g_nl_pending[i].nl_pid;
            __atomic_store_n(&g_nl_pending[i].key, peek ? want : 0ULL, __ATOMIC_RELEASE);
            if (!peek) __atomic_sub_fetch(&g_nl_pending_cnt, 1, __ATOMIC_RELEASE);
            return 1;
        }
    }
    return 0;
}

static void nl_pending_reset(void) {
    memset(g_nl_pending, 0, sizeof(g_nl_pending));
    __atomic_store_n(&g_nl_pending_cnt, 0, __ATOMIC_RELEASE);
#if JANUX_ENABLE_DYN_MOUNT
    memset(g_nl_vack, 0, sizeof(g_nl_vack));
    g_nl_vack_evict = 0;
    __atomic_store_n(&g_nl_vack_cnt, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_nl_vack_lock, 0ULL, __ATOMIC_RELEASE);
#endif
}

static long __attribute__((noinline)) handle_sendto_nl(long fd, const void *buf, size_t len,
                                                       long flags, const void *addr, long addrlen) {
#if JANUX_ENABLE_DYN_MOUNT
    if (__builtin_expect(dyn_mnt_in_vnetns(), 0) &&
        buf && len >= sizeof(struct k_nlmsghdr) && addr && addrlen == 12) {
        long vret = 0;
        if (nl_try_vnetns_sendto(fd, buf, len, addr, &vret)) return vret;
    }
#endif
    long ret = sc6(__NR_sendto, fd, (long)buf, (long)len, flags, (long)addr, addrlen);
    if (ret == -EACCES && buf && len >= sizeof(struct k_nlmsghdr) && addr && addrlen == 12) {
        struct k_sockaddr_nl dst;
        struct k_nlmsghdr nh;
        memcpy(&dst, addr, sizeof(dst));
        memcpy(&nh, buf, sizeof(nh));
        if (dst.nl_family == K_AF_NETLINK && nh.nlmsg_type == K_RTM_GETLINK &&
            (nh.nlmsg_flags & K_NLM_F_REQUEST) && (nh.nlmsg_flags & 0x300U) == 0x300U) {
            struct k_sockaddr_nl local;
            uint32_t llen = sizeof(local);
            memset(&local, 0, sizeof(local));
            if (sc3(__NR_getsockname, fd, (long)&local, (long)&llen) == 0 &&
                llen >= 12 && local.nl_family == K_AF_NETLINK) {
                uint32_t pid = (uint32_t)sc0(__NR_getpid);
                uint32_t npid = local.nl_pid;
                if (npid == 0 && __atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE)) npid = pid;
                nl_pending_put(pid, (int)fd, nh.nlmsg_seq, npid);
                return (long)len;
            }
        }
    }
    return ret;
}

static int nl_add_idx(int32_t *idxs, int n, int cap, int32_t v) {
    if (v <= 0) return n;
    for (int i = 0; i < n; i++) if (idxs[i] == v) return n;
    if (n < cap) idxs[n++] = v;
    return n;
}

static size_t __attribute__((noinline)) nl_build_links(uint8_t *out, size_t cap, uint32_t seq, uint32_t nl_pid) {
    int32_t idxs[64];
    int nidx = 0;
    nidx = nl_add_idx(idxs, nidx, 64, 1); /* always include loopback */

    int nfd = (int)sc3(__NR_socket, K_AF_NETLINK, 3 /* SOCK_RAW */ | SOCK_CLOEXEC, 0);
    if (nfd >= 0) {
        struct { struct k_nlmsghdr nh; uint8_t family, pad[3]; } req;
        memset(&req, 0, sizeof(req));
        req.nh.nlmsg_len = sizeof(req);
        req.nh.nlmsg_type = K_RTM_GETADDR;
        req.nh.nlmsg_flags = K_NLM_F_REQUEST | 0x300U;
        req.nh.nlmsg_seq = 1;
        struct k_sockaddr_nl dst = { K_AF_NETLINK, 0, 0, 0 };
        if (sc6(__NR_sendto, nfd, (long)&req, (long)sizeof(req), 0, (long)&dst, (long)sizeof(dst)) > 0) {
            uint8_t rbuf[4096];
            for (int iter = 0; iter < 32; iter++) {
                long nr = sc6(__NR_recvfrom, nfd, (long)rbuf, (long)sizeof(rbuf), 0, 0, 0);
                if (nr <= 0) break;
                size_t off = 0;
                int done = 0;
                while (off + sizeof(struct k_nlmsghdr) <= (size_t)nr) {
                    struct k_nlmsghdr h;
                    memcpy(&h, rbuf + off, sizeof(h));
                    if (h.nlmsg_len < sizeof(h) || h.nlmsg_len > (size_t)nr - off) break;
                    if (h.nlmsg_type == K_RTM_NEWADDR && h.nlmsg_len >= sizeof(h) + 8) {
                        int32_t ifi = 0;
                        memcpy(&ifi, rbuf + off + sizeof(h) + 4, 4); /* ifaddrmsg.ifa_index */
                        nidx = nl_add_idx(idxs, nidx, 64, ifi);
                    } else if (h.nlmsg_type == K_NLMSG_DONE || h.nlmsg_type == K_NLMSG_ERROR) {
                        done = 1;
                        break;
                    }
                    size_t step = (h.nlmsg_len + 3U) & ~3U;
                    if (step == 0 || step > (size_t)nr - off) break;
                    off += step;
                }
                if (done) break;
            }
        }
        sc1(__NR_close, nfd);
    }

    int sfd = (int)sc3(__NR_socket, 2 /* AF_INET */, 2 /* SOCK_DGRAM */ | SOCK_CLOEXEC, 0);
    size_t pos = 0;
    for (int i = 0; i < nidx; i++) {
        char ifname[16];
        uint32_t ifflags = (idxs[i] == 1) ? 0x49U : 0U;
        ifname[0] = '\0';
        if (sfd >= 0) {
            uint8_t ifr[40];
            memset(ifr, 0, sizeof(ifr));
            memcpy(ifr + 16, &idxs[i], 4);
            if (sc3(__NR_ioctl, sfd, K_SIOCGIFNAME, (long)ifr) == 0) {
                memcpy(ifname, ifr, 15);
                ifname[15] = '\0';
                if (sc3(__NR_ioctl, sfd, K_SIOCGIFFLAGS, (long)ifr) == 0) {
                    uint16_t fl16 = 0;
                    memcpy(&fl16, ifr + 16, 2);
                    ifflags = fl16;
                }
            }
        }
        if (ifname[0] == '\0') {
            if (idxs[i] != 1) continue;
            ifname[0] = 'l'; ifname[1] = 'o'; ifname[2] = '\0';
        }
        size_t nlen = c_strlen(ifname) + 1;
        size_t rta_len = sizeof(struct k_rtattr) + nlen;
        size_t rta_pad = (rta_len + 3U) & ~3U;
        size_t msg_len = sizeof(struct k_nlmsghdr) + sizeof(struct k_ifinfomsg) + rta_pad;
        if (pos + msg_len + sizeof(struct k_nlmsghdr) + 4 > cap) break;
        memset(out + pos, 0, msg_len);
        struct k_nlmsghdr nh = { (uint32_t)msg_len, K_RTM_NEWLINK, K_NLM_F_MULTI, seq, nl_pid };
        struct k_ifinfomsg ifi = { 0, 0, (uint16_t)((ifflags & 0x8U) ? K_ARPHRD_LOOPBACK : 1),
                                   idxs[i], ifflags, 0 };
        struct k_rtattr rta = { (uint16_t)rta_len, K_IFLA_IFNAME };
        memcpy(out + pos, &nh, sizeof(nh));
        memcpy(out + pos + sizeof(nh), &ifi, sizeof(ifi));
        memcpy(out + pos + sizeof(nh) + sizeof(ifi), &rta, sizeof(rta));
        memcpy(out + pos + sizeof(nh) + sizeof(ifi) + sizeof(rta), ifname, nlen);
        pos += msg_len;
    }
    if (sfd >= 0) sc1(__NR_close, sfd);

    size_t done_len = sizeof(struct k_nlmsghdr) + 4;
    if (pos + done_len <= cap) {
        struct k_nlmsghdr nh2 = { (uint32_t)done_len, K_NLMSG_DONE, K_NLM_F_MULTI, seq, nl_pid };
        int32_t z = 0;
        memcpy(out + pos, &nh2, sizeof(nh2));
        memcpy(out + pos + sizeof(nh2), &z, 4);
        pos += done_len;
    }
    return pos;
}

static long __attribute__((noinline)) try_recvmsg_nl(long fd, struct k_msghdr *msg, long flags,
                                                     char *pbuf, int *slot_idx, int *handled) {
#if JANUX_ENABLE_DYN_MOUNT
    if (nl_vack_lookup((int)fd, NULL)) {
        uint32_t orig_namelen = (msg && msg->msg_name) ? msg->msg_namelen : 0U;
        release_slot_now(slot_idx);
        long ret = sc3(__NR_recvmsg, fd, (long)msg, flags);
        if (ret >= 0 && msg && msg->msg_name) {
            struct k_sockaddr_nl from;
            memset(&from, 0, sizeof(from));
            from.nl_family = K_AF_NETLINK;
            uint32_t copy = orig_namelen < (uint32_t)sizeof(from)
                          ? orig_namelen : (uint32_t)sizeof(from);
            if (copy > 0) memcpy(msg->msg_name, &from, copy);
            msg->msg_namelen = (uint32_t)sizeof(from);
        }
        *handled = 1;
        return ret;
    }
#else
    (void)slot_idx;
#endif
    if (__atomic_load_n(&g_nl_pending_cnt, __ATOMIC_ACQUIRE) <= 0) return -1;
    uint32_t seq = 0, nl_pid = 0;
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    int peek = ((int)flags & K_MSG_PEEK) != 0;
    if (!nl_pending_take(pid, (int)fd, peek, &seq, &nl_pid)) return -1;
    struct k_sockaddr_nl local;
    uint32_t llen = sizeof(local);
    memset(&local, 0, sizeof(local));
    if (sc3(__NR_getsockname, fd, (long)&local, (long)&llen) != 0 ||
        llen < 12 || local.nl_family != K_AF_NETLINK) {
        if (peek) (void)nl_pending_take(pid, (int)fd, 0, &seq, &nl_pid);
        return -1;
    }
    const uint8_t *src = (const uint8_t *)pbuf;
    size_t total = nl_build_links((uint8_t *)pbuf, PATH_MAX_LEN, seq, nl_pid);
    size_t rem = total, copied = 0;
    if (msg && msg->msg_iov && msg->msg_iovlen > 0) {
        const struct k_iovec *iov = (const struct k_iovec *)msg->msg_iov;
        for (uint64_t i = 0; i < msg->msg_iovlen && rem > 0; i++) {
            size_t n = iov[i].iov_len < rem ? iov[i].iov_len : rem;
            if (n > 0 && iov[i].iov_base) memcpy(iov[i].iov_base, src + copied, n);
            copied += n;
            rem -= n;
        }
    }
    if (msg) {
        if (msg->msg_name && (int32_t)msg->msg_namelen >= 0) {
            struct k_sockaddr_nl from;
            memset(&from, 0, sizeof(from));
            from.nl_family = K_AF_NETLINK;
            uint32_t copy = msg->msg_namelen < (uint32_t)sizeof(from)
                          ? msg->msg_namelen : (uint32_t)sizeof(from);
            if (copy > 0) memcpy(msg->msg_name, &from, copy);
            msg->msg_namelen = (uint32_t)sizeof(from);
        }
        msg->msg_controllen = 0;
        msg->msg_flags = rem > 0 ? K_MSG_TRUNC : 0;
    }
    *handled = 1;
    return (((uint32_t)flags & K_MSG_TRUNC) != 0) ? (long)total : (long)copied;
}
