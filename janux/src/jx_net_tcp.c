/* Included by janux/janux.c (Unity Build).
 * Cross-process TCP socket registry and synthetic /proc/net/tcp & /proc/net/tcp6 fallback
 * for Android 10-16 Enforcing SELinux (where /proc/net/tcp[6] and NETLINK_SOCK_DIAG return -EACCES).
 *
 * Design invariants:
 *  - Lazily maps <g_ipc_dir>/net_tcp (MAP_SHARED) on first TCP socket op or /proc/net/tcp[6] EACCES;
 *    processes that never touch TCP or /proc/net/tcp map 0 bytes.
 *  - Zero fcntl locks: cross-process atomic PID-tagged spinlock + per-slot seqlock; SIGKILL-safe
 *    (stale locks from dead/zombie PIDs are stolen and any odd-seq slots repaired), fork-safe, and
 *    integrated into dethread_siblings() via net_tcp_holds_lock().
 *  - Zero traps on read/write/recvfrom/close: closed sockets are pruned lazily during /proc/net/tcp[6]
 *    synthesis by verifying /proc/<pid>/fd/<hint_fd> -> "socket:[<ino>]" (falling back to a bounded
 *    /proc/<pid>/fd scan on dup2+close, or immediate reclamation if PID is dead/zombie).
 */

#define NET_TCP_MAGIC_VER 0x000000014E544350ULL /* version=1, magic="NTCP" */
#define NET_TCP_MAX_SLOTS 512U

struct net_tcp_slot {
    uint64_t ino;            /* socket inode from fstat(fd).st_ino (0 = empty) */
    uint32_t seq;            /* per-slot seqlock: odd = write in progress, even = consistent */
    uint32_t pid;            /* owner process PID (TGID) */
    int32_t  hint_fd;        /* last known FD in owner process */
    uint32_t uid;            /* effective guest UID (g_fake_root ? g_euid : g_real_uid) */
    uint16_t local_port;     /* host byte order */
    uint16_t rem_port;       /* host byte order */
    uint8_t  family;         /* K_AF_INET or K_AF_INET6 */
    uint8_t  state;          /* Linux TCP_* state code (0x01, 0x02, 0x07, 0x0A) */
    uint16_t _pad;
    uint8_t  local_addr[16]; /* network byte order (IPv4 in [0..3], IPv6 in [0..15]) */
    uint8_t  rem_addr[16];   /* network byte order (IPv4 in [0..3], IPv6 in [0..15]) */
};
_Static_assert(sizeof(struct net_tcp_slot) == 64, "net_tcp_slot size mismatch");

struct net_tcp_shm {
    uint64_t magic_ver;      /* NET_TCP_MAGIC_VER */
    uint64_t lock;           /* cross-process write lock: (pid << 32) | tid, 0 = unlocked */
    uint32_t next_evict;     /* round-robin eviction cursor */
    uint32_t _pad0;
    uint64_t _pad1[5];
    struct net_tcp_slot slots[NET_TCP_MAX_SLOTS];
};
_Static_assert(offsetof(struct net_tcp_shm, slots) == 64, "net_tcp_shm header size mismatch");

struct net_tcp_entry {
    uint64_t ino;
    uint32_t pid;
    int32_t  hint_fd;
    uint32_t uid;
    uint16_t local_port;
    uint16_t rem_port;
    uint8_t  family;
    uint8_t  state;
    uint8_t  local_addr[16];
    uint8_t  rem_addr[16];
};

static struct net_tcp_shm *g_net_tcp_shm;
static size_t              g_net_tcp_shm_sz;
static volatile uint64_t   g_net_tcp_init_lock; /* process-local (pid << 32) | tid */

static inline uint32_t net_tcp_cur_uid(void) {
    return g_fake_root ? g_euid : g_real_uid;
}

static inline int net_tcp_holds_lock(uint64_t self_id) {
    if (__atomic_load_n(&g_net_tcp_init_lock, __ATOMIC_ACQUIRE) == self_id) return 1;
    struct net_tcp_shm *shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    return shm != NULL && __atomic_load_n(&shm->lock, __ATOMIC_ACQUIRE) == self_id;
}

static int net_tcp_overlaps_range(uintptr_t lo, uintptr_t hi) {
    struct net_tcp_shm *shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    if (!shm) return 0;
    return ranges_overlap(lo, hi, (uintptr_t)shm, (uintptr_t)shm + g_net_tcp_shm_sz);
}

static void __attribute__((noinline)) net_tcp_on_exec(void) {
    __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
    struct net_tcp_shm *shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    size_t sz = g_net_tcp_shm_sz;
    if (shm) {
        uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
        uint64_t cur = __atomic_load_n(&shm->lock, __ATOMIC_ACQUIRE);
        if (cur != 0ULL && (uint32_t)(cur >> 32) == cur_pid) {
            __atomic_compare_exchange_n(&shm->lock, &cur, 0ULL, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED);
        }
        __atomic_store_n(&g_net_tcp_shm, NULL, __ATOMIC_RELEASE);
        g_net_tcp_shm_sz = 0;
        if (sz > 0) (void)sc2(__NR_munmap, (long)shm, (long)sz);
    }
}

static int __attribute__((noinline)) net_tcp_pid_is_dead(uint32_t pid) {
    if (pid == 0) return 1;
    long kr = sc2(__NR_kill, (long)pid, 0);
    if (kr == -ESRCH) return 1;
    if (kr != 0) return 0;

    char path[32];
    memcpy(path, "/proc/", 6);
    size_t pos = 6 + fmt_u64(path + 6, pid);
    memcpy(path + pos, "/stat", 6);
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0);
    if (fd == -ENOENT || fd == -ESRCH) return 1;
    if (fd < 0) return 0;

    char buf[256];
    long n = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    (void)sc1(__NR_close, fd);
    if (n <= 0) return 1;
    buf[n] = '\0';
    for (long i = n - 1; i >= 0; i--) {
        if (buf[i] == ')') {
            return (i + 2 < n && (buf[i + 2] == 'Z' || buf[i + 2] == 'X'));
        }
    }
    return 0;
}

static struct net_tcp_shm * __attribute__((noinline)) net_tcp_ensure_mapped(int create) {
    struct net_tcp_shm *shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    if (shm) return shm;
    if (g_ipc_dir_len == 0) return NULL;

    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    uint64_t self = ((uint64_t)pid << 32) | (tid ? tid : 1U);
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_net_tcp_init_lock, __ATOMIC_ACQUIRE);
        if (cur == 0ULL || (uint32_t)(cur >> 32) != pid) {
            if (__atomic_compare_exchange_n(&g_net_tcp_init_lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                break;
            }
        } else if (cur == self) {
            return NULL;
        }
        cpu_relax();
    }

    shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    if (shm) {
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return shm;
    }

    if (create) (void)sc3(__NR_mkdirat, AT_FDCWD, (long)g_ipc_dir, 0700);
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)g_ipc_dir,
                       O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) {
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return NULL;
    }
    int oflags = O_RDWR | O_NOFOLLOW | O_CLOEXEC | (create ? O_CREAT : 0);
    int fd = (int)sc4(__NR_openat, dfd, (long)"net_tcp", oflags, 0600);
    (void)sc1(__NR_close, dfd);
    if (fd < 0) {
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return NULL;
    }

    size_t map_sz = page_up(sizeof(struct net_tcp_shm));
    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISREG(st.st_mode)) {
        (void)sc1(__NR_close, fd);
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return NULL;
    }
    if (st.st_size < 0 || (size_t)st.st_size < map_sz) {
        if (!create || sc2(__NR_ftruncate, fd, (long)map_sz) < 0) {
            (void)sc1(__NR_close, fd);
            __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
            return NULL;
        }
    }

    long m = sc6(__NR_mmap, 0, (long)map_sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    (void)sc1(__NR_close, fd);
    if (m < 0 && m > -4096) {
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return NULL;
    }

    struct net_tcp_shm *s = (struct net_tcp_shm *)m;
    uint64_t expected = 0ULL;
    if (!__atomic_compare_exchange_n(&s->magic_ver, &expected, NET_TCP_MAGIC_VER, 0,
                                     __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE) &&
        expected != NET_TCP_MAGIC_VER) {
        (void)sc2(__NR_munmap, m, (long)map_sz);
        __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
        return NULL;
    }

    g_net_tcp_shm_sz = map_sz;
    __atomic_store_n(&g_net_tcp_shm, s, __ATOMIC_RELEASE);
    __atomic_store_n(&g_net_tcp_init_lock, 0ULL, __ATOMIC_RELEASE);
    return s;
}

static void net_tcp_repair_odd_slots_locked(struct net_tcp_shm *shm) {
    for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
        uint32_t s = __atomic_load_n(&shm->slots[i].seq, __ATOMIC_RELAXED);
        if (s & 1U) {
            shm->slots[i].ino = 0;
            __atomic_store_n(&shm->slots[i].seq, s + 1U, __ATOMIC_RELEASE);
        }
    }
}

static int __attribute__((noinline)) net_tcp_lock_acquire(struct net_tcp_shm *shm,
                                                          uint32_t cur_pid, uint32_t cur_tid) {
    uint32_t stid = cur_tid ? cur_tid : 1U;
    uint64_t self = ((uint64_t)cur_pid << 32) | stid;
    for (int attempt = 0; attempt < 2000; attempt++) {
        uint64_t cur = __atomic_load_n(&shm->lock, __ATOMIC_ACQUIRE);
        if (cur == 0ULL) {
            if (__atomic_compare_exchange_n(&shm->lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return 1;
            }
            continue;
        }
        if (attempt < 64) {
            cpu_relax();
            continue;
        }
        uint32_t hpid = (uint32_t)(cur >> 32);
        uint32_t htid = (uint32_t)(cur & 0xFFFFFFFFU);
        int dead = 0;
        if (hpid == cur_pid) {
            if (htid == stid) return 0; /* re-entrancy guard */
            dead = (sc3(__NR_tgkill, (long)cur_pid, (long)htid, 0) == -ESRCH);
        } else if (attempt >= 128 && (attempt & 31) == 0) {
            dead = net_tcp_pid_is_dead(hpid);
        }
        if (dead) {
            if (__atomic_compare_exchange_n(&shm->lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                net_tcp_repair_odd_slots_locked(shm);
                return 1;
            }
            continue;
        }
        if (attempt < 256) {
            (void)sc0(__NR_sched_yield);
        } else {
            struct k_timespec ts = { 0, 50000L }; /* 50 us */
            (void)sc2(__NR_nanosleep, (long)&ts, 0);
        }
    }
    return 0;
}

static inline void net_tcp_lock_release(struct net_tcp_shm *shm) {
    __atomic_store_n(&shm->lock, 0ULL, __ATOMIC_RELEASE);
    __asm__ volatile("" ::: "memory");
}

static void net_tcp_write_slot_locked(struct net_tcp_slot *s, const struct net_tcp_entry *e) {
    uint32_t seq = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (seq & 1U) seq++;
    __atomic_store_n(&s->seq, seq + 1U, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    s->ino = e->ino;
    s->pid = e->pid;
    s->hint_fd = e->hint_fd;
    s->uid = e->uid;
    s->local_port = e->local_port;
    s->rem_port = e->rem_port;
    s->family = e->family;
    s->state = e->state;
    s->_pad = 0;
    memcpy(s->local_addr, e->local_addr, 16);
    memcpy(s->rem_addr, e->rem_addr, 16);
    __atomic_store_n(&s->seq, seq + 2U, __ATOMIC_RELEASE);
}

static void net_tcp_clear_slot_locked(struct net_tcp_slot *s) {
    uint32_t seq = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (seq & 1U) seq++;
    __atomic_store_n(&s->seq, seq + 1U, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    s->ino = 0;
    __atomic_store_n(&s->seq, seq + 2U, __ATOMIC_RELEASE);
}

/* Returns 1 if a consistent non-empty slot was read, 0 if empty, -1 if odd-seq/contended. */
static int net_tcp_read_slot(const struct net_tcp_slot *s, struct net_tcp_slot *out) {
    for (int tries = 0; tries < 8; tries++) {
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) {
            cpu_relax();
            continue;
        }
        if (s->ino == 0) return 0;
        *out = *s;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (v1 == v2) return out->ino != 0 ? 1 : 0;
    }
    return -1;
}

static size_t net_tcp_fmt_sock_target(char out[32], uint64_t ino) {
    memcpy(out, "socket:[", 8);
    size_t pos = 8 + fmt_u64(out + 8, ino);
    out[pos++] = ']';
    out[pos] = '\0';
    return pos;
}

static int __attribute__((noinline)) net_tcp_fd_matches_target(uint32_t pid, int32_t fd,
                                                               const char *want, size_t wlen) {
    if (pid == 0 || fd < 0) return 0;
    char fpath[48];
    memcpy(fpath, "/proc/", 6);
    size_t pos = 6 + fmt_u64(fpath + 6, pid);
    memcpy(fpath + pos, "/fd/", 4);
    pos += 4;
    pos += fmt_u64(fpath + pos, (uint32_t)fd);
    fpath[pos] = '\0';

    char lbuf[48];
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fpath, (long)lbuf, sizeof(lbuf) - 1);
    return (rl == (long)wlen && c_memeq(lbuf, want, wlen));
}

/* Scan /proc/<pid>/fd (bounded) for "socket:[<ino>]". Returns matched fd >= 0, -1 if gone, -2 on transient error. */
static int __attribute__((noinline)) net_tcp_scan_proc_fd(uint32_t pid, const char *want, size_t wlen) {
    char dpath[32];
    memcpy(dpath, "/proc/", 6);
    size_t pos = 6 + fmt_u64(dpath + 6, pid);
    memcpy(dpath + pos, "/fd", 4);

    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)dpath,
                       O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd == -ENOENT || dfd == -ESRCH) return -1;
    if (dfd < 0) return -2;

    char dbuf[256];
    char lbuf[48];
    int scanned = 0;
    int found = -1;
    for (;;) {
        long n = sc3(__NR_getdents64, dfd, (long)dbuf, sizeof(dbuf));
        if (n <= 0) break;
        for (long off = 0; off < n; ) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + off);
            if (d->d_name[0] >= '0' && d->d_name[0] <= '9') {
                if (++scanned > 4096) {
                    found = -2;
                    goto done;
                }
                long rl = sc4(__NR_readlinkat, dfd, (long)d->d_name, (long)lbuf, sizeof(lbuf) - 1);
                if (rl == (long)wlen && c_memeq(lbuf, want, wlen)) {
                    int nfd = 0;
                    for (const char *s = d->d_name; *s >= '0' && *s <= '9'; s++) {
                        nfd = nfd * 10 + (*s - '0');
                    }
                    found = nfd;
                    goto done;
                }
            }
            off += d->d_reclen;
        }
    }
done:
    (void)sc1(__NR_close, dfd);
    return found;
}

static int net_tcp_verify_slot_live(uint32_t pid, int32_t hint_fd, uint64_t ino) {
    char want[32];
    size_t wlen = net_tcp_fmt_sock_target(want, ino);
    if (net_tcp_fd_matches_target(pid, hint_fd, want, wlen)) return hint_fd;
    if (net_tcp_pid_is_dead(pid)) return -1;
    int found = net_tcp_scan_proc_fd(pid, want, wlen);
    if (found == -2) return hint_fd; /* conservative on EACCES/EMFILE/cap */
    return found;
}

static int net_tcp_parse_sa(const void *sa, uint32_t salen, uint8_t *fam_out,
                            uint8_t addr_out[16], uint16_t *port_out) {
    if (!sa || salen < sizeof(sa_family_t)) return 0;
    const uint8_t *p = (const uint8_t *)sa;
    uint16_t fam = 0;
    memcpy(&fam, p, sizeof(fam));
    memset(addr_out, 0, 16);
    if (fam == K_AF_INET && salen >= sizeof(struct k_sockaddr_in)) {
        *fam_out = K_AF_INET;
        *port_out = (uint16_t)(((uint16_t)p[2] << 8) | (uint16_t)p[3]);
        memcpy(addr_out, p + 4, 4);
        return 1;
    }
    if (fam == K_AF_INET6 && salen >= sizeof(struct k_sockaddr_in6)) {
        *fam_out = K_AF_INET6;
        *port_out = (uint16_t)(((uint16_t)p[2] << 8) | (uint16_t)p[3]);
        memcpy(addr_out, p + 8, 16);
        return 1;
    }
    return 0;
}

static int net_tcp_is_stream_sock(int fd) {
    int stype = 0;
    uint32_t slen = (uint32_t)sizeof(stype);
    return sc5(__NR_getsockopt, fd, K_SOL_SOCKET, K_SO_TYPE, (long)&stype, (long)&slen) == 0 &&
           slen == sizeof(stype) && stype == K_SOCK_STREAM;
}

static void __attribute__((noinline)) net_tcp_upsert(const struct net_tcp_entry *ent) {
    struct net_tcp_shm *shm = net_tcp_ensure_mapped(1);
    if (!shm) return;

    uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
    uint32_t cur_tid = (uint32_t)sc0(__NR_gettid);
    if (!net_tcp_lock_acquire(shm, cur_pid, cur_tid)) return;

    /* If recording an ESTABLISHED loopback peer (e.g. accept4), opportunistically promote a matching
     * reverse-endpoint SYN_SENT client slot so readers see ESTABLISHED even without getsockname(). */
    if (ent->state == K_TCP_ESTABLISHED && ent->local_port != 0 && ent->rem_port != 0) {
        size_t alen = (ent->family == K_AF_INET6) ? 16U : 4U;
        for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
            struct net_tcp_slot *ps = &shm->slots[i];
            if (ps->ino != 0 && ps->ino != ent->ino && ps->state == K_TCP_SYN_SENT &&
                ps->family == ent->family &&
                ps->local_port == ent->rem_port && ps->rem_port == ent->local_port &&
                c_memeq((const char *)ps->local_addr, (const char *)ent->rem_addr, alen) &&
                c_memeq((const char *)ps->rem_addr, (const char *)ent->local_addr, alen)) {
                uint32_t s = __atomic_load_n(&ps->seq, __ATOMIC_RELAXED);
                if (s & 1U) s++;
                __atomic_store_n(&ps->seq, s + 1U, __ATOMIC_RELEASE);
                __atomic_thread_fence(__ATOMIC_SEQ_CST);
                ps->state = K_TCP_ESTABLISHED;
                __atomic_store_n(&ps->seq, s + 2U, __ATOMIC_RELEASE);
                break;
            }
        }
    }

    int empty = -1;
    for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
        uint64_t ino = shm->slots[i].ino;
        if (ino == ent->ino) {
            net_tcp_write_slot_locked(&shm->slots[i], ent);
            net_tcp_lock_release(shm);
            return;
        }
        if (ino == 0 && empty < 0) empty = (int)i;
    }
    if (empty >= 0) {
        net_tcp_write_slot_locked(&shm->slots[empty], ent);
        net_tcp_lock_release(shm);
        return;
    }

    /* Table full: copy a small batch of eviction candidates and probe outside the lock. */
    struct {
        uint64_t ino;
        uint32_t pid;
        int32_t  fd;
        uint32_t idx;
        uint32_t _pad;
    } cands[8];
    uint32_t start = __atomic_fetch_add(&shm->next_evict, 8U, __ATOMIC_RELAXED) % NET_TCP_MAX_SLOTS;
    for (uint32_t k = 0; k < 8; k++) {
        uint32_t idx = (start + k) % NET_TCP_MAX_SLOTS;
        cands[k].ino = shm->slots[idx].ino;
        cands[k].pid = shm->slots[idx].pid;
        cands[k].fd  = shm->slots[idx].hint_fd;
        cands[k].idx = idx;
    }
    net_tcp_lock_release(shm);

    int dead_k = -1;
    for (uint32_t k = 0; k < 8; k++) {
        if (cands[k].ino == 0 ||
            net_tcp_verify_slot_live(cands[k].pid, cands[k].fd, cands[k].ino) < 0) {
            dead_k = (int)k;
            break;
        }
    }

    if (!net_tcp_lock_acquire(shm, cur_pid, cur_tid)) return;
    empty = -1;
    for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
        uint64_t ino = shm->slots[i].ino;
        if (ino == ent->ino) {
            net_tcp_write_slot_locked(&shm->slots[i], ent);
            net_tcp_lock_release(shm);
            return;
        }
        if (ino == 0 && empty < 0) empty = (int)i;
    }
    uint32_t target_idx;
    if (empty >= 0) {
        target_idx = (uint32_t)empty;
    } else if (dead_k >= 0 && shm->slots[cands[dead_k].idx].ino == cands[dead_k].ino) {
        target_idx = cands[dead_k].idx;
    } else {
        target_idx = start;
    }
    net_tcp_write_slot_locked(&shm->slots[target_idx], ent);
    net_tcp_lock_release(shm);
}

static void __attribute__((noinline)) net_tcp_on_bind(int fd) {
    if (!net_tcp_is_stream_sock(fd)) return;
    uint8_t lsa[32];
    uint32_t llen = (uint32_t)sizeof(lsa);
    if (sc3(__NR_getsockname, fd, (long)lsa, (long)&llen) != 0) return;

    struct net_tcp_entry ent;
    memset(&ent, 0, sizeof(ent));
    if (!net_tcp_parse_sa(lsa, llen, &ent.family, ent.local_addr, &ent.local_port)) return;

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode) || st.st_ino == 0) return;
    ent.ino = (uint64_t)st.st_ino;
    ent.pid = (uint32_t)sc0(__NR_getpid);
    ent.hint_fd = fd;
    ent.uid = net_tcp_cur_uid();
    ent.state = K_TCP_CLOSE;
    net_tcp_upsert(&ent);
}

static void __attribute__((noinline)) net_tcp_on_listen(int fd) {
    uint8_t lsa[32];
    uint32_t llen = (uint32_t)sizeof(lsa);
    if (sc3(__NR_getsockname, fd, (long)lsa, (long)&llen) != 0) return;

    struct net_tcp_entry ent;
    memset(&ent, 0, sizeof(ent));
    if (!net_tcp_parse_sa(lsa, llen, &ent.family, ent.local_addr, &ent.local_port)) return;
    if (!net_tcp_is_stream_sock(fd)) return;

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode) || st.st_ino == 0) return;
    ent.ino = (uint64_t)st.st_ino;
    ent.pid = (uint32_t)sc0(__NR_getpid);
    ent.hint_fd = fd;
    ent.uid = net_tcp_cur_uid();
    ent.state = K_TCP_LISTEN;
    net_tcp_upsert(&ent);
}

static void __attribute__((noinline)) net_tcp_on_connect(int fd, const void *addr,
                                                         long addrlen, long conn_ret) {
    if (!net_tcp_is_stream_sock(fd)) return;
    uint8_t lsa[32];
    uint32_t llen = (uint32_t)sizeof(lsa);
    if (sc3(__NR_getsockname, fd, (long)lsa, (long)&llen) != 0) return;

    struct net_tcp_entry ent;
    memset(&ent, 0, sizeof(ent));
    if (!net_tcp_parse_sa(lsa, llen, &ent.family, ent.local_addr, &ent.local_port)) return;

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode) || st.st_ino == 0) return;

    uint8_t rsa[32];
    uint32_t rlen = (uint32_t)sizeof(rsa);
    uint8_t rfam = 0;
    if (sc3(__NR_getpeername, fd, (long)rsa, (long)&rlen) == 0 &&
        net_tcp_parse_sa(rsa, rlen, &rfam, ent.rem_addr, &ent.rem_port) &&
        rfam == ent.family) {
        ent.state = K_TCP_ESTABLISHED;
    } else if (addr && addrlen > 0 &&
               net_tcp_parse_sa(addr, (uint32_t)addrlen, &rfam, ent.rem_addr, &ent.rem_port) &&
               rfam == ent.family) {
        ent.state = (conn_ret == 0) ? K_TCP_ESTABLISHED : K_TCP_SYN_SENT;
    } else {
        return;
    }

    ent.ino = (uint64_t)st.st_ino;
    ent.pid = (uint32_t)sc0(__NR_getpid);
    ent.hint_fd = fd;
    ent.uid = net_tcp_cur_uid();
    net_tcp_upsert(&ent);
}

static void __attribute__((noinline)) net_tcp_on_accept(int new_fd) {
    uint8_t lsa[32];
    uint32_t llen = (uint32_t)sizeof(lsa);
    if (sc3(__NR_getsockname, new_fd, (long)lsa, (long)&llen) != 0) return;

    struct net_tcp_entry ent;
    memset(&ent, 0, sizeof(ent));
    if (!net_tcp_parse_sa(lsa, llen, &ent.family, ent.local_addr, &ent.local_port)) return;
    if (!net_tcp_is_stream_sock(new_fd)) return;

    struct stat st;
    if (sc2(__NR_fstat, new_fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode) || st.st_ino == 0) return;

    uint8_t rsa[32];
    uint32_t rlen = (uint32_t)sizeof(rsa);
    uint8_t rfam = 0;
    if (sc3(__NR_getpeername, new_fd, (long)rsa, (long)&rlen) == 0 &&
        net_tcp_parse_sa(rsa, rlen, &rfam, ent.rem_addr, &ent.rem_port) &&
        rfam == ent.family) {
        ent.state = K_TCP_ESTABLISHED;
    } else {
        ent.state = K_TCP_CLOSE;
    }

    ent.ino = (uint64_t)st.st_ino;
    ent.pid = (uint32_t)sc0(__NR_getpid);
    ent.hint_fd = new_fd;
    ent.uid = net_tcp_cur_uid();
    net_tcp_upsert(&ent);
}

/* Cheap refresh on getsockname/getpeername: no-op if SHM is unmapped or slot already fresh. */
static void __attribute__((noinline)) net_tcp_on_sock_query(int fd, int is_peer) {
    struct net_tcp_shm *shm = __atomic_load_n(&g_net_tcp_shm, __ATOMIC_ACQUIRE);
    if (!shm) return;
    if (!net_tcp_is_stream_sock(fd)) return;

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISSOCK(st.st_mode) || st.st_ino == 0) return;
    uint64_t ino = (uint64_t)st.st_ino;
    uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);

    struct net_tcp_slot snap;
    int found = 0;
    for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
        if (__atomic_load_n(&shm->slots[i].ino, __ATOMIC_RELAXED) == ino &&
            net_tcp_read_slot(&shm->slots[i], &snap) == 1 && snap.ino == ino) {
            found = 1;
            break;
        }
    }

    if (!found && !is_peer) return;
    if (found) {
        if (!is_peer && snap.state != K_TCP_SYN_SENT &&
            snap.pid == cur_pid && snap.hint_fd == fd) {
            return;
        }
        if (is_peer && snap.state == K_TCP_ESTABLISHED &&
            snap.pid == cur_pid && snap.hint_fd == fd && snap.rem_port != 0) {
            return;
        }
    }

    uint8_t lsa[32];
    uint32_t llen = (uint32_t)sizeof(lsa);
    if (sc3(__NR_getsockname, fd, (long)lsa, (long)&llen) != 0) return;

    struct net_tcp_entry ent;
    memset(&ent, 0, sizeof(ent));
    if (!net_tcp_parse_sa(lsa, llen, &ent.family, ent.local_addr, &ent.local_port)) return;

    uint8_t rsa[32];
    uint32_t rlen = (uint32_t)sizeof(rsa);
    uint8_t rfam = 0;
    if (is_peer || (found && snap.state == K_TCP_SYN_SENT)) {
        if (sc3(__NR_getpeername, fd, (long)rsa, (long)&rlen) == 0 &&
            net_tcp_parse_sa(rsa, rlen, &rfam, ent.rem_addr, &ent.rem_port) &&
            rfam == ent.family) {
            ent.state = K_TCP_ESTABLISHED;
        } else if (found) {
            memcpy(ent.rem_addr, snap.rem_addr, 16);
            ent.rem_port = snap.rem_port;
            ent.state = snap.state;
        } else {
            return;
        }
    } else {
        memcpy(ent.rem_addr, snap.rem_addr, 16);
        ent.rem_port = snap.rem_port;
        ent.state = snap.state;
    }

    ent.ino = ino;
    ent.pid = cur_pid;
    ent.hint_fd = fd;
    ent.uid = net_tcp_cur_uid();
    net_tcp_upsert(&ent);
}

static void net_tcp_fmt_hex(char *out, uint32_t v, int digits) {
    static const char hex[] = "0123456789ABCDEF";
    for (int i = digits - 1; i >= 0; i--) {
        out[i] = hex[v & 0xFU];
        v >>= 4;
    }
}

static size_t net_tcp_fmt_u64_pad(char *out, uint64_t v, int width) {
    char tmp[24];
    size_t len = fmt_u64(tmp, v);
    size_t pos = 0;
    while ((int)(pos + len) < width) out[pos++] = ' ';
    memcpy(out + pos, tmp, len);
    return pos + len;
}

static size_t __attribute__((noinline)) net_tcp_format_row(char *line, uint32_t sl,
                                                           const struct net_tcp_slot *s, int is_v6) {
    size_t pos = net_tcp_fmt_u64_pad(line, sl, 4);
    line[pos++] = ':';
    line[pos++] = ' ';

    int words = is_v6 ? 4 : 1;
    for (int k = 0; k < words; k++) {
        uint32_t w = 0;
        memcpy(&w, s->local_addr + k * 4, 4);
        net_tcp_fmt_hex(line + pos, w, 8);
        pos += 8;
    }
    line[pos++] = ':';
    net_tcp_fmt_hex(line + pos, s->local_port, 4);
    pos += 4;
    line[pos++] = ' ';

    for (int k = 0; k < words; k++) {
        uint32_t w = 0;
        memcpy(&w, s->rem_addr + k * 4, 4);
        net_tcp_fmt_hex(line + pos, w, 8);
        pos += 8;
    }
    line[pos++] = ':';
    net_tcp_fmt_hex(line + pos, s->rem_port, 4);
    pos += 4;
    line[pos++] = ' ';

    net_tcp_fmt_hex(line + pos, s->state, 2);
    pos += 2;

    static const char mid[] = " 00000000:00000000 00:00000000 00000000 ";
    memcpy(line + pos, mid, sizeof(mid) - 1);
    pos += sizeof(mid) - 1;

    pos += net_tcp_fmt_u64_pad(line + pos, s->uid, 5);
    static const char tmo[] = "        0 ";
    memcpy(line + pos, tmo, sizeof(tmo) - 1);
    pos += sizeof(tmo) - 1;

    pos += fmt_u64(line + pos, s->ino);

    static const char tail[] = " 1 0000000000000000 100 0 0 10 0\n";
    memcpy(line + pos, tail, sizeof(tail) - 1);
    pos += sizeof(tail) - 1;
    return pos;
}

static int __attribute__((noinline)) net_tcp_maybe_upgrade_syn(
    struct net_tcp_slot *snap, uint32_t self_pid, int live_fd, uint8_t want_fam) {
    if (snap->state != K_TCP_SYN_SENT || snap->pid != self_pid || live_fd < 0) return 0;
    uint8_t rsa[32];
    uint32_t rlen = (uint32_t)sizeof(rsa);
    uint8_t rfam = 0;
    uint8_t raddr[16];
    uint16_t rport = 0;
    if (sc3(__NR_getpeername, live_fd, (long)rsa, (long)&rlen) == 0 &&
        net_tcp_parse_sa(rsa, rlen, &rfam, raddr, &rport) &&
        rfam == want_fam) {
        snap->state = K_TCP_ESTABLISHED;
        memcpy(snap->rem_addr, raddr, 16);
        snap->rem_port = rport;
        return 1;
    }
    return 0;
}

static void __attribute__((noinline)) net_tcp_persist_slot(
    struct net_tcp_shm *shm, uint32_t idx, const struct net_tcp_slot *snap,
    uint32_t self_pid, uint32_t self_tid) {
    if (!net_tcp_lock_acquire(shm, self_pid, self_tid)) return;
    if (shm->slots[idx].ino == snap->ino && shm->slots[idx].pid == snap->pid) {
        struct net_tcp_entry upd;
        upd.ino = snap->ino;
        upd.pid = snap->pid;
        upd.hint_fd = snap->hint_fd;
        upd.uid = snap->uid;
        upd.local_port = snap->local_port;
        upd.rem_port = snap->rem_port;
        upd.family = snap->family;
        upd.state = snap->state;
        memcpy(upd.local_addr, snap->local_addr, 16);
        memcpy(upd.rem_addr, snap->rem_addr, 16);
        net_tcp_write_slot_locked(&shm->slots[idx], &upd);
    }
    net_tcp_lock_release(shm);
}

static int __attribute__((noinline)) net_tcp_read_slot_recover(
    struct net_tcp_shm *shm, uint32_t idx, struct net_tcp_slot *out,
    uint32_t self_pid, uint32_t self_tid) {
    int rr = net_tcp_read_slot(&shm->slots[idx], out);
    if (rr >= 0) return rr;
    /* Contended or SIGKILL'd writer left seq odd: yield briefly, then synchronize/repair via lock. */
    (void)sc0(__NR_sched_yield);
    rr = net_tcp_read_slot(&shm->slots[idx], out);
    if (rr >= 0) return rr;
    if (net_tcp_lock_acquire(shm, self_pid, self_tid)) {
        net_tcp_repair_odd_slots_locked(shm);
        net_tcp_lock_release(shm);
    }
    return net_tcp_read_slot(&shm->slots[idx], out) == 1 ? 1 : 0;
}

static void __attribute__((noinline)) net_tcp_emit_proc(int out_fd, int is_v6) {
    static const char hdr4[] =
        "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
    static const char hdr6[] =
        "  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
    const char *hdr = is_v6 ? hdr6 : hdr4;
    size_t hlen = is_v6 ? (sizeof(hdr6) - 1) : (sizeof(hdr4) - 1);
    (void)sc3(__NR_write, out_fd, (long)hdr, (long)hlen);

    struct net_tcp_shm *shm = net_tcp_ensure_mapped(0);
    if (!shm) return;

    uint8_t want_fam = is_v6 ? K_AF_INET6 : K_AF_INET;
    uint32_t self_pid = (uint32_t)sc0(__NR_getpid);
    uint32_t self_tid = (uint32_t)sc0(__NR_gettid);
    uint32_t sl = 0;

    for (uint32_t i = 0; i < NET_TCP_MAX_SLOTS; i++) {
        uint64_t raw_ino = __atomic_load_n(&shm->slots[i].ino, __ATOMIC_RELAXED);
        uint32_t raw_seq = __atomic_load_n(&shm->slots[i].seq, __ATOMIC_RELAXED);
        if (raw_ino == 0 && !(raw_seq & 1U)) continue;
        struct net_tcp_slot snap;
        if (net_tcp_read_slot_recover(shm, i, &snap, self_pid, self_tid) != 1) continue;
        if (snap.family != want_fam) continue;

        int live_fd = net_tcp_verify_slot_live(snap.pid, snap.hint_fd, snap.ino);
        if (live_fd < 0) {
            if (net_tcp_lock_acquire(shm, self_pid, self_tid)) {
                if (shm->slots[i].ino == snap.ino && shm->slots[i].pid == snap.pid) {
                    net_tcp_clear_slot_locked(&shm->slots[i]);
                }
                net_tcp_lock_release(shm);
            }
            continue;
        }

        int need_persist = (live_fd != snap.hint_fd);
        if (need_persist) snap.hint_fd = live_fd;
        if (net_tcp_maybe_upgrade_syn(&snap, self_pid, live_fd, want_fam)) need_persist = 1;
        if (need_persist) net_tcp_persist_slot(shm, i, &snap, self_pid, self_tid);

        char line[256];
        size_t n = net_tcp_format_row(line, sl++, &snap, is_v6);
        (void)sc3(__NR_write, out_fd, (long)line, (long)n);
    }
}
