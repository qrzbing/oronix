/* Included by janux/janux.c (Unity Build).
 * In-process dynamic mount table & virtual mount/user/UTS/IPC/cgroup/PID/net namespace engine.
 * Gated by JANUX_ENABLE_DYN_MOUNT; compiles to zero-cost inline stubs when disabled.
 *
 * Zero-cost static mode: until a process invokes clone(CLONE_NEW*), unshare(CLONE_NEW*),
 * mount(), or pivot_root(), g_dyn_mnt_active == 0 and static path resolution is untouched.
 * Never issues host mount/umount2/pivot_root/unshare/mount_setattr/PR_CAPBSET_DROP syscalls
 * so Android 10-16 Zygote seccomp and SELinux never block sandbox setup (bwrap / buildFHSEnv).
 */

#if JANUX_ENABLE_DYN_MOUNT

#define DMNT_MAX_MOUNTS   512
#define DMNT_ARENA_SIZE   (256U * 1024U)
#define DMNT_DFD_SLOTS    256
#define DMNT_DFD_PATH_MAX 1024

#define DMNT_RDONLY          (1U << 0)
#define DMNT_PASSTHROUGH     (1U << 1)
#define DMNT_TMPFS           (1U << 2)
#define DMNT_FILE            (1U << 3)
#define DMNT_VDEV_SYS_CHAR   (1U << 4)
#define DMNT_NOSUID          (1U << 5)
#define DMNT_NODEV           (1U << 6)
#define DMNT_NOEXEC          (1U << 7)
#define DMNT_FS_PROC         (1U << 8)
#define DMNT_FS_DEVPTS       (1U << 9)
#define DMNT_FS_SYSFS        (1U << 10)
#define DMNT_OVERLAY         (1U << 11)
#define DMNT_LOCK_RDONLY     (1U << 12)

#define DMNT_VNS_SUPPORTED         ((uint32_t)(CLONE_NEWNS | CLONE_NEWUSER | CLONE_NEWPID | \
                                               CLONE_NEWUTS | CLONE_NEWIPC | CLONE_NEWCGROUP | \
                                               CLONE_NEWNET))
#define DMNT_VNS_CLONE_UNSUPPORTED 0U
#define DMNT_VNS_UNSUPPORTED       ((uint32_t)CLONE_NEWTIME)

struct dmnt_entry {
    uint32_t host_off;
    uint32_t guest_off;
    uint16_t host_len;
    uint16_t guest_len;
    uint32_t flags;
    int16_t  ovl_id;
    uint16_t _pad;
};

struct dmnt_table {
    volatile uint64_t lock; /* (pid << 32) | tid; 0 = unlocked */
    uint32_t seq;           /* seqlock: even = stable, odd = writer active */
    int      count;
    size_t   max_guest_len;
    uint32_t arena_used;
    uint32_t root_flags;
    int16_t  root_ovl_id;
    uint16_t _rpad;
    char     root[PATH_MAX_LEN];
    size_t   root_len;
    int      has_detached_oldroot;
    char     detached_oldroot[PATH_MAX_LEN];
    size_t   detached_oldroot_len;
    struct dmnt_entry mounts[DMNT_MAX_MOUNTS];
    char     arena[DMNT_ARENA_SIZE];
};

struct dmnt_dfd_slot {
    uint32_t seq;
    uint32_t epoch;
    uint16_t host_len;
    uint16_t vpath_len;
    char     host[DMNT_DFD_PATH_MAX];
    char     vpath[DMNT_DFD_PATH_MAX];
};

struct dmnt_cwd_slot {
    uint32_t seq;
    uint32_t epoch;
    uint16_t host_len;
    uint16_t vpath_len;
    char     host[PATH_MAX_LEN];
    char     vpath[PATH_MAX_LEN];
};

/* All tables live in .bss (0 bytes on disk; demand-paged only when dynamic mounts are used). */
static struct dmnt_table    g_dmnt;
static char                 g_dmnt_gc_arena[DMNT_ARENA_SIZE];
static struct dmnt_entry    g_dmnt_gc_mounts[DMNT_MAX_MOUNTS];
static struct dmnt_dfd_slot g_dfd_cache[DMNT_DFD_SLOTS];
static struct dmnt_cwd_slot g_cwd_cache;
static uint32_t             g_dfd_epoch = 1;
static uint32_t             g_cwd_epoch = 1;

/* Writer-locked scratch buffers (keeps SIGSYS stack frames tiny for Go's 32 KiB gsignal stack). */
static char g_dmnt_wbuf1[PATH_MAX_LEN];
static char g_dmnt_wbuf2[PATH_MAX_LEN];
static char g_dmnt_wbuf3[PATH_MAX_LEN];
static char g_dmnt_wbuf4[PATH_MAX_LEN];

static uint32_t g_vns_mask;
static int      g_in_vuserns;
static uint32_t g_dmnt_tmpfs_seq;
static uint32_t g_dmnt_reaped_pid;
static char     g_vhostname[65];

static inline void dmnt_invalidate_caches(void) {
    nix_cache_reset_root();
    dir_cache_bump_epoch();
}

static inline int dyn_mnt_in_vuserns(void) {
    return __atomic_load_n(&g_in_vuserns, __ATOMIC_ACQUIRE);
}

static inline uint32_t dyn_mnt_vns_mask(void) {
    return __atomic_load_n(&g_vns_mask, __ATOMIC_ACQUIRE);
}

static inline int dyn_mnt_in_vnetns(void) {
    return (dyn_mnt_vns_mask() & (uint32_t)CLONE_NEWNET) != 0;
}

/* --- Fork-safe PID-tagged writer lock & lock-free seqlock --- */

static void dmnt_write_lock(void) {
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    uint64_t me = ((uint64_t)pid << 32) | (uint64_t)tid;
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_dmnt.lock, __ATOMIC_ACQUIRE);
        if (cur == 0ULL) {
            if (__atomic_compare_exchange_n(&g_dmnt.lock, &cur, me, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return;
            }
        } else if ((uint32_t)(cur >> 32) != pid) {
            /* Recover stale lock inherited across untrapped fork() from a multi-threaded parent. */
            if (__atomic_compare_exchange_n(&g_dmnt.lock, &cur, me, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                uint32_t s = __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED);
                if (s & 1U) __atomic_store_n(&g_dmnt.seq, s + 1U, __ATOMIC_RELEASE);
                return;
            }
        }
        cpu_relax();
    }
}

static inline int dmnt_holds_lock(uint64_t self_id) {
    return __atomic_load_n(&g_dmnt.lock, __ATOMIC_ACQUIRE) == self_id;
}

static void dmnt_write_unlock(void) {
    __atomic_store_n(&g_dmnt.lock, 0ULL, __ATOMIC_RELEASE);
}

static inline void dmnt_seq_begin(void) {
    uint32_t s = __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED);
    __atomic_store_n(&g_dmnt.seq, s + 1U, __ATOMIC_RELEASE);
}

static inline void dmnt_seq_end(void) {
    uint32_t s = __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED);
    __atomic_store_n(&g_dmnt.seq, s + 1U, __ATOMIC_RELEASE);
}

static uint32_t dmnt_read_begin(void) {
    uint32_t spins = 0;
    for (;;) {
        uint32_t s = __atomic_load_n(&g_dmnt.seq, __ATOMIC_ACQUIRE);
        if (!(s & 1U)) return s;
        if (++spins > 100000U) {
            uint64_t owner = __atomic_load_n(&g_dmnt.lock, __ATOMIC_ACQUIRE);
            uint32_t pid = (uint32_t)sc0(__NR_getpid);
            if (owner != 0ULL && (uint32_t)(owner >> 32) != pid) {
                dmnt_write_lock();
                dmnt_write_unlock();
            } else {
                (void)sc0(__NR_sched_yield);
            }
            spins = 0;
        }
        cpu_relax();
    }
}

/* --- Per-fd and cwd vpath caches (validated against live host readlink/getcwd; no close() trap) --- */

static void dmnt_dfd_set(int fd, const char *host, const char *vpath) {
    if (fd < 0 || fd >= DMNT_DFD_SLOTS || !host || !vpath) return;
    uint32_t ep = __atomic_load_n(&g_dfd_epoch, __ATOMIC_ACQUIRE);
    size_t hlen = c_strlen(host);
    size_t vlen = c_strlen(vpath);
    struct dmnt_dfd_slot *s = &g_dfd_cache[fd];
    uint32_t seq = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (seq & 1U) return;
    if (!__atomic_compare_exchange_n(&s->seq, &seq, seq + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        return;
    }
    if (hlen > 0 && hlen < DMNT_DFD_PATH_MAX && vlen > 0 && vlen < DMNT_DFD_PATH_MAX) {
        s->epoch = ep;
        s->host_len = (uint16_t)hlen;
        s->vpath_len = (uint16_t)vlen;
        memcpy(s->host, host, hlen + 1);
        memcpy(s->vpath, vpath, vlen + 1);
    } else {
        s->epoch = 0;
        s->host_len = 0;
        s->vpath_len = 0;
    }
    __atomic_store_n(&s->seq, seq + 2U, __ATOMIC_RELEASE);
}

static void dmnt_record_open_fd(int fd, char *p1, const char *p2) {
    if (c_strncmp(p1, "/proc/", 6) == 0) {
        char fdp[40];
        fmt_proc_fd(fdp, fd);
        long nr = sc4(__NR_readlinkat, AT_FDCWD, (long)fdp, (long)p1, PATH_MAX_LEN - 1);
        if (nr > 0) p1[nr] = '\0';
    }
    dmnt_dfd_set(fd, p1, p2);
}

static int dmnt_dfd_lookup(int fd, const char *host_actual, char *vpath_out, size_t vpath_sz) {
    if (fd < 0 || fd >= DMNT_DFD_SLOTS || !host_actual || !vpath_out || vpath_sz == 0) return 0;
    size_t alen = c_strlen(host_actual);
    if (alen == 0 || alen >= DMNT_DFD_PATH_MAX) return 0;
    uint32_t ep = __atomic_load_n(&g_dfd_epoch, __ATOMIC_ACQUIRE);
    const struct dmnt_dfd_slot *s = &g_dfd_cache[fd];
    for (int tries = 0; tries < 4; tries++) {
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) { cpu_relax(); continue; }
        uint32_t sep = s->epoch;
        uint16_t hl = s->host_len;
        uint16_t vl = s->vpath_len;
        int ok = 0;
        if (sep == ep && hl == (uint16_t)alen && vl > 0 && (size_t)vl + 1 <= vpath_sz &&
            c_strncmp(s->host, host_actual, alen) == 0) {
            memcpy(vpath_out, s->vpath, (size_t)vl + 1);
            ok = 1;
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (v1 == v2) return ok;
    }
    return 0;
}

static void dmnt_dfd_dup(int oldfd, int newfd) {
    if (newfd < 0 || newfd >= DMNT_DFD_SLOTS || oldfd == newfd) return;
    if (oldfd < 0 || oldfd >= DMNT_DFD_SLOTS) {
        dmnt_dfd_set(newfd, "", "");
        return;
    }
    uint32_t ep = __atomic_load_n(&g_dfd_epoch, __ATOMIC_ACQUIRE);
    const struct dmnt_dfd_slot *src = &g_dfd_cache[oldfd];
    struct dmnt_dfd_slot *dst = &g_dfd_cache[newfd];
    uint32_t dseq = __atomic_load_n(&dst->seq, __ATOMIC_RELAXED);
    if (dseq & 1U) return;
    if (!__atomic_compare_exchange_n(&dst->seq, &dseq, dseq + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        return;
    }
    int copied = 0;
    for (int tries = 0; tries < 4; tries++) {
        uint32_t s1 = __atomic_load_n(&src->seq, __ATOMIC_ACQUIRE);
        if (s1 & 1U) { cpu_relax(); continue; }
        uint32_t sep = src->epoch;
        uint16_t hl = src->host_len;
        uint16_t vl = src->vpath_len;
        if (sep == ep && hl > 0 && hl < DMNT_DFD_PATH_MAX && vl > 0 && vl < DMNT_DFD_PATH_MAX) {
            memcpy(dst->host, src->host, (size_t)hl + 1);
            memcpy(dst->vpath, src->vpath, (size_t)vl + 1);
            dst->epoch = ep;
            dst->host_len = hl;
            dst->vpath_len = vl;
            copied = 1;
        } else {
            dst->epoch = 0;
            dst->host_len = 0;
            dst->vpath_len = 0;
            copied = 1;
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&src->seq, __ATOMIC_RELAXED)) break;
        copied = 0;
    }
    if (!copied) {
        dst->epoch = 0;
        dst->host_len = 0;
        dst->vpath_len = 0;
    }
    __atomic_store_n(&dst->seq, dseq + 2U, __ATOMIC_RELEASE);
}

static inline void dmnt_dfd_clear_all(void) {
    uint32_t next = __atomic_add_fetch(&g_dfd_epoch, 1U, __ATOMIC_RELEASE);
    if (__builtin_expect(next == 0U, 0)) __atomic_add_fetch(&g_dfd_epoch, 1U, __ATOMIC_RELEASE);
}

static void dmnt_cwd_set(const char *host, const char *vpath) {
    if (!host || !vpath) return;
    uint32_t ep = __atomic_load_n(&g_cwd_epoch, __ATOMIC_ACQUIRE);
    size_t hlen = c_strlen(host);
    size_t vlen = c_strlen(vpath);
    struct dmnt_cwd_slot *c = &g_cwd_cache;
    uint32_t seq = __atomic_load_n(&c->seq, __ATOMIC_RELAXED);
    if (seq & 1U) return;
    if (!__atomic_compare_exchange_n(&c->seq, &seq, seq + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        return;
    }
    if (hlen > 0 && hlen < PATH_MAX_LEN && vlen > 0 && vlen < PATH_MAX_LEN) {
        c->epoch = ep;
        c->host_len = (uint16_t)hlen;
        c->vpath_len = (uint16_t)vlen;
        memcpy(c->host, host, hlen + 1);
        memcpy(c->vpath, vpath, vlen + 1);
    } else {
        c->epoch = 0;
        c->host_len = 0;
        c->vpath_len = 0;
    }
    __atomic_store_n(&c->seq, seq + 2U, __ATOMIC_RELEASE);
}

static int dmnt_cwd_lookup(const char *host_actual, char *vpath_out, size_t vpath_sz) {
    if (!host_actual || !vpath_out || vpath_sz == 0) return 0;
    size_t alen = c_strlen(host_actual);
    if (alen == 0 || alen >= PATH_MAX_LEN) return 0;
    uint32_t ep = __atomic_load_n(&g_cwd_epoch, __ATOMIC_ACQUIRE);
    const struct dmnt_cwd_slot *c = &g_cwd_cache;
    for (int tries = 0; tries < 4; tries++) {
        uint32_t v1 = __atomic_load_n(&c->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) { cpu_relax(); continue; }
        uint32_t cep = c->epoch;
        uint16_t hl = c->host_len;
        uint16_t vl = c->vpath_len;
        int ok = 0;
        if (cep == ep && hl == (uint16_t)alen && vl > 0 && (size_t)vl + 1 <= vpath_sz &&
            c_strncmp(c->host, host_actual, alen) == 0) {
            memcpy(vpath_out, c->vpath, (size_t)vl + 1);
            ok = 1;
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&c->seq, __ATOMIC_RELAXED);
        if (v1 == v2) return ok;
    }
    return 0;
}

static inline void dmnt_cwd_clear(void) {
    uint32_t next = __atomic_add_fetch(&g_cwd_epoch, 1U, __ATOMIC_RELEASE);
    if (__builtin_expect(next == 0U, 0)) __atomic_add_fetch(&g_cwd_epoch, 1U, __ATOMIC_RELEASE);
}

/* --- Mount table arena management (writer-locked, inside dmnt_seq_begin/end) --- */

static void dmnt_compact_locked(void) {
    uint32_t used = 0;
    size_t max_gl = 0;
    for (int i = 0; i < g_dmnt.count; i++) {
        struct dmnt_entry *m = &g_dmnt.mounts[i];
        uint32_t nh = used;
        memcpy(g_dmnt_gc_arena + nh, g_dmnt.arena + m->host_off, (size_t)m->host_len + 1);
        used += (uint32_t)m->host_len + 1U;
        uint32_t ng = used;
        memcpy(g_dmnt_gc_arena + ng, g_dmnt.arena + m->guest_off, (size_t)m->guest_len + 1);
        used += (uint32_t)m->guest_len + 1U;
        m->host_off = nh;
        m->guest_off = ng;
        if ((size_t)m->guest_len > max_gl) max_gl = (size_t)m->guest_len;
    }
    if (used > 0) memcpy(g_dmnt.arena, g_dmnt_gc_arena, used);
    g_dmnt.arena_used = used;
    g_dmnt.max_guest_len = max_gl;
}

static int dmnt_append_locked(const char *host, size_t hlen, const char *guest, size_t glen,
                              uint32_t flags, int16_t ovl_id) {
    if (g_dmnt.count >= DMNT_MAX_MOUNTS) return -ENOSPC;
    while (hlen > 1 && host[hlen - 1] == '/') hlen--;
    while (glen > 1 && guest[glen - 1] == '/') glen--;
    if (hlen == 0 || glen == 0 || hlen >= PATH_MAX_LEN || glen >= PATH_MAX_LEN) return -ENAMETOOLONG;

    uint32_t need = (uint32_t)(hlen + 1 + glen + 1);
    if (need > DMNT_ARENA_SIZE - g_dmnt.arena_used) {
        dmnt_compact_locked();
        if (need > DMNT_ARENA_SIZE - g_dmnt.arena_used) return -ENOSPC;
    }

    uint32_t hoff = g_dmnt.arena_used;
    memcpy(g_dmnt.arena + hoff, host, hlen);
    g_dmnt.arena[hoff + hlen] = '\0';
    g_dmnt.arena_used += (uint32_t)hlen + 1U;

    uint32_t goff = g_dmnt.arena_used;
    memcpy(g_dmnt.arena + goff, guest, glen);
    g_dmnt.arena[goff + glen] = '\0';
    g_dmnt.arena_used += (uint32_t)glen + 1U;

    struct dmnt_entry *m = &g_dmnt.mounts[g_dmnt.count++];
    m->host_off = hoff;
    m->guest_off = goff;
    m->host_len = (uint16_t)hlen;
    m->guest_len = (uint16_t)glen;
    m->flags = flags;
    m->ovl_id = ovl_id;
    m->_pad = 0;
    if (glen > g_dmnt.max_guest_len) g_dmnt.max_guest_len = glen;
    return 0;
}

/* Populate dynamic mount table from static rootfs + CLI -b binds (caller holds write lock & seqlock). */
static void dmnt_activate_locked(uint32_t init_flags) {
    g_dmnt.count = 0;
    g_dmnt.max_guest_len = 0;
    g_dmnt.arena_used = 0;
    g_dmnt.root_flags = init_flags;
    g_dmnt.root_ovl_id = -1;
    g_dmnt.has_detached_oldroot = 0;
    memcpy(g_dmnt.root, g_rootfs, g_rootfs_len + 1);
    g_dmnt.root_len = g_rootfs_len;

    (void)dmnt_append_locked("/proc", 5, "/proc", 5, DMNT_PASSTHROUGH | DMNT_FS_PROC, -1);
    (void)dmnt_append_locked("/sys",  4, "/sys",  4, DMNT_PASSTHROUGH | DMNT_FS_SYSFS, -1);
    (void)dmnt_append_locked("/dev",  4, "/dev",  4, DMNT_PASSTHROUGH, -1);

    int has_cli_shm = 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len == 8 && c_strcmp(g_binds[i].guest, "/dev/shm") == 0) {
            has_cli_shm = 1;
            break;
        }
    }
    if (!has_cli_shm) {
        size_t shmlen = 0;
        if (g_rootfs_len == 1 && g_rootfs[0] == '/') {
            memcpy(g_dmnt_wbuf1, "/dev/shm", 9);
            shmlen = 8;
        } else if (g_rootfs_len + 9 < PATH_MAX_LEN) {
            memcpy(g_dmnt_wbuf1, g_rootfs, g_rootfs_len);
            memcpy(g_dmnt_wbuf1 + g_rootfs_len, "/dev/shm", 9);
            shmlen = g_rootfs_len + 8;
        }
        if (shmlen > 0) {
            (void)dmnt_append_locked(g_dmnt_wbuf1, shmlen, "/dev/shm", 8, 0, -1);
        }
    }

    for (int i = 0; i < g_nbinds; i++) {
        uint32_t fl = init_flags;
        if (g_binds[i].rdonly) {
            fl |= DMNT_RDONLY | DMNT_LOCK_RDONLY;
        } else if (g_binds[i].guest_len == 8 && c_strcmp(g_binds[i].guest, "/dev/shm") == 0) {
            fl &= ~DMNT_RDONLY;
        }
        if (vdev_has_sys_dev_char_filter() && g_binds[i].guest_len == 13 &&
            c_strcmp(g_binds[i].guest, "/sys/dev/char") == 0) {
            fl |= DMNT_VDEV_SYS_CHAR;
        }
        (void)dmnt_append_locked(g_binds[i].host, g_binds[i].host_len,
                                 g_binds[i].guest, g_binds[i].guest_len, fl, -1);
    }
}

/* Lazy promotion from static rootfs + CLI -b binds into the dynamic mount table. */
static void __attribute__((noinline)) dmnt_activate(void) {
    if (__atomic_load_n(&g_dyn_mnt_active, __ATOMIC_ACQUIRE)) return;
    dmnt_write_lock();
    if (!__atomic_load_n(&g_dyn_mnt_active, __ATOMIC_RELAXED)) {
        dmnt_seq_begin();
        dmnt_activate_locked(0U);
        dmnt_seq_end();
        __atomic_store_n(&g_dyn_mnt_active, 1, __ATOMIC_RELEASE);
        dmnt_invalidate_caches();
    }
    dmnt_write_unlock();
}

/* --- Lock-free seqlock readers --- */

static int dmnt_find_best_internal(const char *vpath, size_t vlen) {
    int best = -1;
    size_t best_len = 0;
    for (int i = 0; i < g_dmnt.count; i++) {
        const struct dmnt_entry *m = &g_dmnt.mounts[i];
        size_t gl = (size_t)m->guest_len;
        if (gl >= best_len && path_prefix_match(vpath, g_dmnt.arena + m->guest_off, gl)) {
            if ((m->flags & DMNT_VDEV_SYS_CHAR) && vdev_has_sys_dev_char_filter() &&
                vlen > gl + 1 && vpath[gl] == '/' &&
                !vdev_is_sys_dev_char_entry(vpath + gl + 1)) {
                /* Let non-virtual /sys/dev/char entries fall through to enclosing /sys passthrough */
                continue;
            }
            best = i;
            best_len = gl;
        }
    }
    return best;
}

static int dmnt_map_vpath(const char *vpath, size_t vlen, char *out, size_t out_sz,
                          int *is_pass_out, uint32_t *flags_out) {
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int bi = dmnt_find_best_internal(vpath, vlen);
        int rc = 0;
        int is_pass = 0;
        uint32_t fl = 0;
        int16_t ovl_id = -1;
        uint32_t ovl_gen = 0;
        size_t ovl_rel_off = 0;
        size_t ovl_rel_len = 0;

        if (bi >= 0) {
            const struct dmnt_entry *m = &g_dmnt.mounts[bi];
            fl = m->flags;
            if (__builtin_expect((fl & DMNT_OVERLAY) != 0 && m->ovl_id >= 0, 0)) {
                size_t glen = (size_t)m->guest_len;
                ovl_id = m->ovl_id;
                ovl_gen = ovl_slot_gen(ovl_id);
                if (glen == 1 && g_dmnt.arena[m->guest_off] == '/') {
                    ovl_rel_off = (vlen > 0 && vpath[0] == '/') ? 1 : 0;
                } else {
                    ovl_rel_off = (vlen > glen && vpath[glen] == '/') ? (glen + 1) : vlen;
                }
                ovl_rel_len = vlen - ovl_rel_off;
            } else {
                const char *mh = g_dmnt.arena + m->host_off;
                size_t hlen = (size_t)m->host_len;
                size_t glen = (size_t)m->guest_len;
                const char *rest = (glen == 1 && g_dmnt.arena[m->guest_off] == '/') ? vpath : (vpath + glen);
                size_t rlen = (glen == 1 && g_dmnt.arena[m->guest_off] == '/') ? vlen : (vlen - glen);
                is_pass = (fl & DMNT_PASSTHROUGH) != 0;

                if (hlen == 1 && mh[0] == '/' && rlen > 0) {
                    if (rlen + 1 > out_sz) rc = -ENAMETOOLONG;
                    else memcpy(out, rest, rlen + 1);
                } else if (hlen + rlen + 1 > out_sz) {
                    rc = -ENAMETOOLONG;
                } else {
                    memcpy(out, mh, hlen);
                    memcpy(out + hlen, rest, rlen + 1);
                }
            }
        } else {
            fl = g_dmnt.root_flags;
            if (__builtin_expect((fl & DMNT_OVERLAY) != 0 && g_dmnt.root_ovl_id >= 0, 0)) {
                ovl_id = g_dmnt.root_ovl_id;
                ovl_gen = ovl_slot_gen(ovl_id);
                ovl_rel_off = (vlen > 0 && vpath[0] == '/') ? 1 : 0;
                ovl_rel_len = vlen - ovl_rel_off;
            } else {
                is_pass = 0;
                size_t rlen = g_dmnt.root_len;
                if (rlen == 1 && g_dmnt.root[0] == '/') {
                    if (vlen + 1 > out_sz) rc = -ENAMETOOLONG;
                    else memcpy(out, vpath, vlen + 1);
                } else if (vlen == 1 && vpath[0] == '/') {
                    if (rlen + 1 > out_sz) rc = -ENAMETOOLONG;
                    else memcpy(out, g_dmnt.root, rlen + 1);
                } else if (rlen + vlen + 1 > out_sz) {
                    rc = -ENAMETOOLONG;
                } else {
                    memcpy(out, g_dmnt.root, rlen);
                    memcpy(out + rlen, vpath, vlen + 1);
                }
            }
        }

        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            if (is_pass_out) *is_pass_out = is_pass;
            if (flags_out) *flags_out = fl;
            if (__builtin_expect(ovl_id >= 0, 0)) {
                return ovl_resolve_path(ovl_id, ovl_gen, vpath + ovl_rel_off, ovl_rel_len, out, out_sz);
            }
            return rc;
        }
    }
}

static int dmnt_has_child(const char *vpath, size_t vlen, int include_self) {
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int found = 0;
        if (g_dmnt.count > 0 && (include_self ? (vlen <= g_dmnt.max_guest_len) : (vlen < g_dmnt.max_guest_len))) {
            for (int i = 0; i < g_dmnt.count; i++) {
                const struct dmnt_entry *m = &g_dmnt.mounts[i];
                size_t gl = (size_t)m->guest_len;
                if ((include_self ? (gl >= vlen) : (gl > vlen)) &&
                    path_prefix_match(g_dmnt.arena + m->guest_off, vpath, vlen)) {
                    found = 1;
                    break;
                }
            }
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) return found;
    }
}

static int dmnt_is_ro(const char *vpath, size_t vlen) {
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int bi = dmnt_find_best_internal(vpath, vlen);
        uint32_t fl = (bi >= 0) ? g_dmnt.mounts[bi].flags : g_dmnt.root_flags;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            return (fl & DMNT_RDONLY) != 0;
        }
    }
}

static int dmnt_is_noexec(const char *vpath, size_t vlen) {
    if (!dyn_mnt_active() || !vpath || vlen == 0) return 0;
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int bi = dmnt_find_best_internal(vpath, vlen);
        uint32_t fl = (bi >= 0) ? g_dmnt.mounts[bi].flags : g_dmnt.root_flags;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            return (fl & DMNT_NOEXEC) != 0;
        }
    }
}

static int dmnt_host_is_ro(const char *host, size_t hlen) {
    if (!host || hlen == 0) return 0;
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int best_ro = 0;
        size_t best_len = 0;
        for (int i = 0; i < g_dmnt.count; i++) {
            const struct dmnt_entry *m = &g_dmnt.mounts[i];
            if (m->flags & (DMNT_OVERLAY | DMNT_PASSTHROUGH)) continue;
            const char *mh = g_dmnt.arena + m->host_off;
            size_t ml = (size_t)m->host_len;
            if (ml == 0 || (ml == 1 && mh[0] == '/')) continue;
            if (ml >= best_len && path_prefix_match(host, mh, ml)) {
                if (ml > best_len) {
                    best_len = ml;
                    best_ro = (m->flags & DMNT_RDONLY) != 0;
                } else if (m->flags & DMNT_RDONLY) {
                    best_ro = 1;
                }
            }
        }
        if (best_len == 0 && (g_dmnt.root_flags & DMNT_RDONLY) &&
            !(g_dmnt.root_flags & DMNT_OVERLAY) &&
            g_dmnt.root_len > 0 && path_prefix_match(host, g_dmnt.root, g_dmnt.root_len)) {
            best_ro = 1;
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            return best_ro;
        }
    }
}

/* Check whether vpath (vlen > 1) is an exact mountpoint and whether its enclosing parent mount is RO. */
static int dmnt_is_exact_mount_and_parent_ro(const char *vpath, size_t vlen, int *parent_ro_out) {
    size_t slash = vlen;
    while (slash > 0 && vpath[slash - 1] != '/') slash--;
    size_t plen = (slash <= 1) ? 1 : (slash - 1);

    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int exact = 0;
        int pbest = -1;
        size_t pbest_len = 0;
        for (int i = 0; i < g_dmnt.count; i++) {
            const struct dmnt_entry *m = &g_dmnt.mounts[i];
            const char *mg = g_dmnt.arena + m->guest_off;
            size_t gl = (size_t)m->guest_len;
            if (gl == vlen && c_memeq(mg, vpath, vlen)) {
                exact = 1;
            } else if (gl <= plen && gl >= pbest_len) {
                int match = (gl == 1 && mg[0] == '/') ||
                            (gl == plen ? c_memeq(mg, vpath, plen)
                                        : (c_memeq(mg, vpath, gl) && vpath[gl] == '/'));
                if (match) {
                    pbest = i;
                    pbest_len = gl;
                }
            }
        }
        uint32_t pfl = (pbest >= 0) ? g_dmnt.mounts[pbest].flags : g_dmnt.root_flags;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            if (parent_ro_out) *parent_ro_out = (pfl & DMNT_RDONLY) != 0;
            return exact;
        }
    }
}

/* Startup initializer for --ro-root + repeatable -w <guest_path> (single-threaded, pre-seccomp).
 * Preserves g_dyn_mnt_topo_dirty == 0 so Layer 1-3 read fast paths remain active, and never
 * clears DMNT_RDONLY on CLI :ro mounts locked with DMNT_LOCK_RDONLY. */
static void __attribute__((noinline)) dmnt_init_ro_root(const char *const *writables, int nwritables) {
    dmnt_write_lock();
    dmnt_seq_begin();
    dmnt_activate_locked(DMNT_RDONLY);
    dmnt_seq_end();
    __atomic_store_n(&g_dyn_mnt_active, 1, __ATOMIC_RELEASE);
    dmnt_write_unlock();

    for (int i = 0; i < nwritables; i++) {
        const char *w = writables[i];
        if (!w || w[0] != '/') continue;
        size_t wl = c_strlen(w);
        while (wl > 1 && w[wl - 1] == '/') wl--;
        if (wl <= 1 || wl >= PATH_MAX_LEN) continue;
        memcpy(g_dmnt_wbuf1, w, wl);
        g_dmnt_wbuf1[wl] = '\0';

        const char *eff_vpath = g_dmnt_wbuf1;
        const char *eff_host = NULL;
        int rc = resolve_guest_path(AT_FDCWD, g_dmnt_wbuf1, RP_FOLLOW,
                                    g_dmnt_wbuf2, PATH_MAX_LEN,
                                    g_dmnt_wbuf3, PATH_MAX_LEN);
        if (rc == 0 && g_dmnt_wbuf3[0] == '/' && g_dmnt_wbuf2[0] == '/') {
            eff_vpath = g_dmnt_wbuf3;
            eff_host = g_dmnt_wbuf2;
        } else {
            if (dmnt_map_vpath(g_dmnt_wbuf1, wl, g_dmnt_wbuf2, PATH_MAX_LEN, NULL, NULL) < 0) continue;
            eff_host = g_dmnt_wbuf2;
        }

        size_t evlen = c_strlen(eff_vpath);
        while (evlen > 1 && eff_vpath[evlen - 1] == '/') evlen--;
        /* Never allow a symlink resolving to "/" to disable --ro-root. */
        if (evlen <= 1 || evlen >= PATH_MAX_LEN) continue;
        if (eff_vpath == g_dmnt_wbuf3) g_dmnt_wbuf3[evlen] = '\0';

        size_t ehlen = c_strlen(eff_host);
        while (ehlen > 1 && eff_host[ehlen - 1] == '/') ehlen--;
        if (ehlen == 0 || ehlen >= PATH_MAX_LEN) continue;

        dmnt_write_lock();
        dmnt_seq_begin();
        int exact_found = 0;
        for (int j = 0; j < g_dmnt.count; j++) {
            struct dmnt_entry *m = &g_dmnt.mounts[j];
            const char *mg = g_dmnt.arena + m->guest_off;
            size_t mgl = (size_t)m->guest_len;
            if (mgl == evlen && c_memeq(mg, eff_vpath, evlen)) {
                if (!(m->flags & DMNT_LOCK_RDONLY)) {
                    m->flags &= ~DMNT_RDONLY;
                }
                exact_found = 1;
            } else if (mgl > evlen && path_prefix_match(mg, eff_vpath, evlen)) {
                if (!(m->flags & DMNT_LOCK_RDONLY)) {
                    m->flags &= ~DMNT_RDONLY;
                }
            }
        }
        int arc = 0;
        if (!exact_found) {
            int bi = dmnt_find_best_internal(eff_vpath, evlen);
            uint32_t fl = (bi >= 0) ? g_dmnt.mounts[bi].flags : g_dmnt.root_flags;
            if (!(fl & DMNT_LOCK_RDONLY)) {
                fl &= ~(DMNT_RDONLY | DMNT_FILE | DMNT_VDEV_SYS_CHAR | DMNT_OVERLAY);
                arc = dmnt_append_locked(eff_host, ehlen, eff_vpath, evlen, fl, -1);
            }
        }
        dmnt_seq_end();
        dmnt_write_unlock();
        if (arc < 0) die("ro-root mount table full", arc);
    }

    dmnt_invalidate_caches();
}

static int dmnt_strip_prefix(const char *host, char *out, size_t out_sz) {
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int best_bind = -1;
        size_t best_len = 0;
        int best_is_oldroot = 1;
        int best_host_is_slash = 0;

        for (int i = 0; i < g_dmnt.count; i++) {
            const struct dmnt_entry *m = &g_dmnt.mounts[i];
            size_t hl = 0;
            int host_is_slash = 0;
            if (__builtin_expect((m->flags & DMNT_OVERLAY) != 0 && m->ovl_id >= 0, 0)) {
                if (!ovl_strip_prefix_match(m->ovl_id, host, &hl)) continue;
                host_is_slash = (hl == 1 && host[0] == '/');
            } else {
                const char *mh = g_dmnt.arena + m->host_off;
                hl = (size_t)m->host_len;
                if (!path_prefix_match(host, mh, hl)) continue;
                if ((m->flags & DMNT_FILE) && host[hl] != '\0') continue;
                host_is_slash = (hl == 1 && mh[0] == '/');
            }
            const char *mg = g_dmnt.arena + m->guest_off;
            int is_old = path_prefix_match(mg, "/oldroot", 8);
            if (hl > best_len ||
                (hl == best_len && (best_is_oldroot > is_old || best_is_oldroot == is_old))) {
                best_bind = i;
                best_len = hl;
                best_is_oldroot = is_old;
                best_host_is_slash = host_is_slash;
            }
        }

        int rc = 0;
        size_t root_match_len = 0;
        int root_matches = 0;
        if (__builtin_expect((g_dmnt.root_flags & DMNT_OVERLAY) != 0 && g_dmnt.root_ovl_id >= 0, 0)) {
            root_matches = ovl_strip_prefix_match(g_dmnt.root_ovl_id, host, &root_match_len);
        } else if (path_prefix_match(host, g_dmnt.root, g_dmnt.root_len)) {
            root_matches = 1;
            root_match_len = g_dmnt.root_len;
        }
        if (best_bind >= 0 && (!root_matches || best_len > root_match_len ||
                               (best_len == root_match_len && !best_is_oldroot))) {
            const struct dmnt_entry *m = &g_dmnt.mounts[best_bind];
            const char *mg = g_dmnt.arena + m->guest_off;
            const char *rest = best_host_is_slash ? (host[1] == '\0' ? "" : host) : (host + best_len);
            size_t rlen = c_strlen(rest);
            if ((size_t)m->guest_len == 1 && mg[0] == '/' && rlen > 0) {
                if (rlen + 1 > out_sz) rc = -ERANGE;
                else { memcpy(out, rest, rlen + 1); rc = 1; }
            } else if ((size_t)m->guest_len + rlen + 1 > out_sz) {
                rc = -ERANGE;
            } else {
                memcpy(out, mg, m->guest_len);
                memcpy(out + m->guest_len, rest, rlen + 1);
                rc = 1;
            }
        } else if (root_matches) {
            const char *rest = (root_match_len == 1) ? host : (host + root_match_len);
            if (*rest == '\0') {
                if (out_sz < 2) rc = -ERANGE;
                else { out[0] = '/'; out[1] = '\0'; rc = 1; }
            } else {
                size_t len = c_strlen(rest);
                if (len + 1 > out_sz) rc = -ERANGE;
                else { memcpy(out, rest, len + 1); rc = 1; }
            }
        }

        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) return rc;
    }
}

/* --- /proc/self/fd/<N>, /proc/self/{uid_map,gid_map,setgroups}, /proc/self/mountinfo --- */

/* Strip "/proc/(self|thread-self|<my_pid>)/" prefix; returns pointer to tail or NULL. */
static inline const char *dmnt_strip_proc_self_prefix(const char *p) {
    return proc_strip_self_prefix(p, 0);
}

static inline int dmnt_parse_proc_self_fd(const char *path, int *fd_out) {
    return proc_parse_self_fd(path, fd_out, 0);
}

static int dmnt_is_idmap_path(const char *path) {
    const char *t = dmnt_strip_proc_self_prefix(path);
    if (!t) return 0;
    if (c_strncmp(t, "task/", 5) == 0) {
        t += 5;
        if (*t < '0' || *t > '9') return 0;
        while (*t >= '0' && *t <= '9') t++;
        if (*t != '/') return 0;
        t++;
    }
    return c_strcmp(t, "uid_map") == 0 ||
           c_strcmp(t, "gid_map") == 0 ||
           c_strcmp(t, "setgroups") == 0;
}

static int dmnt_is_mountinfo_path(const char *path) {
    const char *t = dmnt_strip_proc_self_prefix(path);
    if (!t) return 0;
    return c_strcmp(t, "mountinfo") == 0;
}

static long dmnt_open_idmap_memfd(long flags) {
    return sc2(__NR_memfd_create, (long)"jx-idmap", (flags & O_CLOEXEC) ? K_MFD_CLOEXEC : 0);
}

static void dmnt_pb_mnt_opts(struct proc_buf *pb, uint32_t fl) {
    pb_str(pb, (fl & DMNT_RDONLY) ? "ro" : "rw");
    if (fl & DMNT_NOSUID) pb_str(pb, ",nosuid");
    if (fl & DMNT_NODEV)  pb_str(pb, ",nodev");
    if (fl & DMNT_NOEXEC) pb_str(pb, ",noexec");
}

static void dmnt_pb_escaped(struct proc_buf *pb, const char *s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        char c = s[i];
        if (c == ' ') pb_str(pb, "\\040");
        else if (c == '\t') pb_str(pb, "\\011");
        else if (c == '\n') pb_str(pb, "\\012");
        else if (c == '\\') pb_str(pb, "\\134");
        else {
            char one[2] = { c, '\0' };
            pb_str(pb, one);
        }
    }
}

static long __attribute__((noinline)) dmnt_synth_mountinfo_fd(long flags) {
    int fd = (int)sc2(__NR_memfd_create, (long)"jx-mountinfo",
                      (flags & O_CLOEXEC) ? K_MFD_CLOEXEC : 0);
    if (fd < 0) return fd;

    struct proc_buf pb;
    pb.fd = fd;
    pb.n = 0;

    /* Snapshot mount entries under writer lock? No: take a quick read lockless copy?
     * Holding dmnt_write_lock briefly avoids partial lines while keeping mountinfo exact. */
    dmnt_write_lock();
    pb_str(&pb, "1 1 0:1 / / ");
    dmnt_pb_mnt_opts(&pb, g_dmnt.root_flags);
    pb_str(&pb, (g_dmnt.root_flags & DMNT_OVERLAY) ? " - overlay overlay " : " - tmpfs rootfs ");
    pb_str(&pb, (g_dmnt.root_flags & DMNT_RDONLY) ? "ro\n" : "rw\n");

    for (int i = 0; i < g_dmnt.count; i++) {
        const struct dmnt_entry *m = &g_dmnt.mounts[i];
        const char *mg = g_dmnt.arena + m->guest_off;
        unsigned long long mid = (unsigned long long)(i + 2);
        pb_u64(&pb, mid);
        pb_str(&pb, " 1 0:");
        pb_u64(&pb, mid);
        pb_str(&pb, " / ");
        dmnt_pb_escaped(&pb, mg, (size_t)m->guest_len);
        pb_str(&pb, " ");
        dmnt_pb_mnt_opts(&pb, m->flags);
        const char *fst = "none";
        const char *src = "janux";
        if (m->flags & DMNT_OVERLAY)        { fst = "overlay"; src = "overlay"; }
        else if (m->flags & DMNT_TMPFS)     { fst = "tmpfs";   src = "tmpfs"; }
        else if (m->flags & DMNT_FS_PROC)   { fst = "proc";    src = "proc"; }
        else if (m->flags & DMNT_FS_DEVPTS) { fst = "devpts";  src = "devpts"; }
        else if (m->flags & DMNT_FS_SYSFS)  { fst = "sysfs";   src = "sysfs"; }
        pb_str(&pb, " - ");
        pb_str(&pb, fst);
        pb_str(&pb, " ");
        pb_str(&pb, src);
        pb_str(&pb, (m->flags & DMNT_RDONLY) ? " ro\n" : " rw\n");
    }
    dmnt_write_unlock();

    pb_flush(&pb);
    (void)sc3(__NR_lseek, fd, 0, SEEK_SET);
    return fd;
}

/* Check openat(proc_fd, rel) where proc_fd is a real host /proc fd kept across pivot_root
 * (e.g. bwrap writing self/uid_map even when --proc /proc was NOT mounted in the container). */
static int __attribute__((noinline)) dmnt_try_open_proc_dirfd(
    int dirfd, const char *path, long flags, long mode,
    char *p1, char *p2, long *ret_out) {
    if (dirfd < 0 || !path || path[0] == '\0' || path[0] == '/') return 0;
    if (!dyn_mnt_active() && !dyn_mnt_in_vuserns()) return 0;

    char fd_path[40];
    fmt_proc_fd(fd_path, dirfd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)p1, PATH_MAX_LEN - 1);
    if (rl <= 0) return 0;
    p1[rl] = '\0';
    if (!path_prefix_match(p1, "/proc", 5)) return 0;

    size_t plen = (size_t)rl;
    size_t rlen = c_strlen(path);
    if (plen + 1 + rlen >= PATH_MAX_LEN) return 0;
    if (tail_has_dotdot(path)) return 0;

    memcpy(p2, p1, plen);
    p2[plen] = '/';
    memcpy(p2 + plen + 1, path, rlen + 1);

    if (is_proc_self_exe(p2)) return 0;

    if (dyn_mnt_in_vuserns() && ((flags & O_ACCMODE) != O_RDONLY) && dmnt_is_idmap_path(p2)) {
        *ret_out = dmnt_open_idmap_memfd(flags);
        return 1;
    }
    if (dyn_mnt_active() && ((flags & O_ACCMODE) == O_RDONLY) && dmnt_is_mountinfo_path(p2)) {
        *ret_out = dmnt_synth_mountinfo_fd(flags);
        return 1;
    }
    if (dyn_mnt_active()) {
        long ro = check_open_ro(p2, p2, flags, 0);
        if (ro < 0) {
            *ret_out = ro;
            return 1;
        }
        long r = host_open_with_proc_fallback(p2, flags, mode);
        if (r >= 0 && r < DMNT_DFD_SLOTS) {
            char fd_p[40];
            fmt_proc_fd(fd_p, (int)r);
            long nr = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_p, (long)p1, PATH_MAX_LEN - 1);
            if (nr > 0) {
                p1[nr] = '\0';
                dmnt_dfd_set((int)r, p1, p2);
            }
        }
        *ret_out = r;
        return 1;
    }
    return 0;
}

static int __attribute__((noinline)) dmnt_try_open_resolved_special(
    const char *vpath, long flags, long *ret_out) {
    if (dyn_mnt_in_vuserns() && ((flags & O_ACCMODE) != O_RDONLY) && dmnt_is_idmap_path(vpath)) {
        *ret_out = dmnt_open_idmap_memfd(flags);
        return 1;
    }
    if (dyn_mnt_active() && ((flags & O_ACCMODE) == O_RDONLY) && dmnt_is_mountinfo_path(vpath)) {
        *ret_out = dmnt_synth_mountinfo_fd(flags);
        return 1;
    }
    return 0;
}


/* --- Tmpfs backing directory creation & stale-PID reaping --- */

static void __attribute__((noinline)) dmnt_rm_rf_at(int dfd, const char *name, int depth) {
    if (depth > 12) return;
    long ur = sc3(__NR_unlinkat, dfd, (long)name, 0);
    if (ur == 0 || ur == -ENOENT) return;
    if (ur != -EISDIR && ur != -EPERM && ur != -EACCES) return;

    int sub = (int)sc4(__NR_openat, dfd, (long)name,
                       O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (sub < 0) {
        if (sub == -EACCES) {
            (void)sc3(__NR_fchmodat, dfd, (long)name, 0700);
            sub = (int)sc4(__NR_openat, dfd, (long)name,
                           O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
        }
        if (sub < 0) return;
    }

    char dbuf[256];
    for (;;) {
        long n = sc3(__NR_getdents64, sub, (long)dbuf, (long)sizeof(dbuf));
        if (n <= 0) break;
        long pos = 0;
        while (pos < n) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
            if (d->d_reclen == 0) break;
            const char *nm = d->d_name;
            if (!(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                dmnt_rm_rf_at(sub, nm, depth + 1);
            }
            pos += d->d_reclen;
        }
    }
    (void)sc1(__NR_close, sub);
    if (sc3(__NR_unlinkat, dfd, (long)name, AT_REMOVEDIR) == -EACCES) {
        (void)sc3(__NR_fchmodat, dfd, (long)name, 0700);
        (void)sc3(__NR_unlinkat, dfd, (long)name, AT_REMOVEDIR);
    }
}

static void __attribute__((noinline)) dmnt_reap_stale_tmpfs(const char *mnt_base, uint32_t cur_pid) {
    if (__atomic_load_n(&g_dmnt_reaped_pid, __ATOMIC_ACQUIRE) == cur_pid) return;
    __atomic_store_n(&g_dmnt_reaped_pid, cur_pid, __ATOMIC_RELEASE);

    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)mnt_base,
                       O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (dfd < 0) return;

    char dbuf[256];
    for (;;) {
        long n = sc3(__NR_getdents64, dfd, (long)dbuf, (long)sizeof(dbuf));
        if (n <= 0) break;
        long pos = 0;
        while (pos < n) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
            if (d->d_reclen == 0) break;
            const char *nm = d->d_name;
            if (nm[0] >= '1' && nm[0] <= '9') {
                long owner = 0;
                const char *p = nm;
                while (*p >= '0' && *p <= '9') {
                    if (owner > 100000000L) { owner = 0; break; }
                    owner = owner * 10L + (*p++ - '0');
                }
                if (owner > 0 && *p == '-' && (uint32_t)owner != cur_pid) {
                    if (sc2(__NR_kill, owner, 0) == -ESRCH) {
                        dmnt_rm_rf_at(dfd, nm, 0);
                    }
                }
            }
            pos += d->d_reclen;
        }
    }
    (void)sc1(__NR_close, dfd);
}

static uint32_t dmnt_parse_tmpfs_mode(const char *data) {
    uint32_t mode = 0755U;
    if (!data) return mode;
    const char *p = data;
    while (*p) {
        if (c_strncmp(p, "mode=", 5) == 0) {
            p += 5;
            if (*p >= '0' && *p <= '7') {
                uint32_t v = 0;
                while (*p >= '0' && *p <= '7') {
                    v = (v << 3) | (uint32_t)(*p++ - '0');
                }
                if (*p == '\0' || *p == ',') mode = v & 07777U;
            }
        }
        while (*p && *p != ',') p++;
        if (*p == ',') p++;
    }
    return mode;
}

static long __attribute__((noinline)) dmnt_create_tmpfs_dir(char *out, size_t out_sz, uint32_t mode) {
    if (g_ipc_dir_len == 0 || g_ipc_dir_len + 48 >= out_sz) return -ENAMETOOLONG;
    (void)sc3(__NR_mkdirat, AT_FDCWD, (long)g_ipc_dir, 0700);

    memcpy(out, g_ipc_dir, g_ipc_dir_len);
    memcpy(out + g_ipc_dir_len, "/mnt", 5);
    size_t blen = g_ipc_dir_len + 4;
    long mr = sc3(__NR_mkdirat, AT_FDCWD, (long)out, 0700);
    if (mr < 0 && mr != -EEXIST) return mr;

    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    dmnt_reap_stale_tmpfs(out, pid);

    for (int attempt = 0; attempt < 64; attempt++) {
        uint32_t seq = __atomic_add_fetch(&g_dmnt_tmpfs_seq, 1U, __ATOMIC_RELAXED);
        size_t pos = blen;
        out[pos++] = '/';
        pos += fmt_u64(out + pos, pid);
        out[pos++] = '-';
        pos += fmt_u64(out + pos, seq);
        long r = sc3(__NR_mkdirat, AT_FDCWD, (long)out, (long)(mode & 07777U));
        if (r == 0) {
            (void)sc3(__NR_fchmodat, AT_FDCWD, (long)out, (long)(mode & 07777U));
            return (long)pos;
        }
        if (r != -EEXIST) return r;
    }
    return -ENOSPC;
}

/* --- Resolution helpers for mount/umount2/pivot_root/mount_setattr --- */

static int __attribute__((noinline)) dmnt_resolve_fd_host_vpath(
    int fd, char *host_out, size_t host_sz, char *vpath_out, size_t vpath_sz) {
    if (fd < 0) return -EBADF;
    char fd_path[40];
    fmt_proc_fd(fd_path, fd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_out, (long)(host_sz - 1));
    if (rl <= 0) return rl < 0 ? (int)rl : -ENOENT;
    host_out[rl] = '\0';

    if (dmnt_dfd_lookup(fd, host_out, vpath_out, vpath_sz)) return 0;
    int st = strip_rootfs_prefix(host_out, vpath_out, vpath_sz);
    if (st < 0) return st;
    if (st == 1) return 0;
    if ((size_t)rl + 1 > vpath_sz) return -ENAMETOOLONG;
    memcpy(vpath_out, host_out, (size_t)rl + 1);
    return 0;
}

static int __attribute__((noinline)) dmnt_resolve_path_arg(
    int dirfd, const char *path, int rflags,
    char *host_out, size_t host_sz, char *vpath_out, size_t vpath_sz,
    struct scratch_slot *sc) {
    if (!path) return -EFAULT;
    int pfd = -1;
    if (dmnt_parse_proc_self_fd(path, &pfd)) {
        return dmnt_resolve_fd_host_vpath(pfd, host_out, host_sz, vpath_out, vpath_sz);
    }
    return resolve_guest_path_slot(dirfd, path, rflags, host_out, host_sz, vpath_out, vpath_sz, sc);
}

static uint32_t dmnt_mflags_to_bits(unsigned long mflags) {
    uint32_t fl = 0;
    if (mflags & K_MS_RDONLY) fl |= DMNT_RDONLY;
    if (mflags & K_MS_NOSUID) fl |= DMNT_NOSUID;
    if (mflags & K_MS_NODEV)  fl |= DMNT_NODEV;
    if (mflags & K_MS_NOEXEC) fl |= DMNT_NOEXEC;
    return fl;
}

static uint32_t dmnt_attr_to_bits(uint64_t a) {
    uint32_t fl = 0;
    if (a & K_MOUNT_ATTR_RDONLY) fl |= DMNT_RDONLY;
    if (a & K_MOUNT_ATTR_NOSUID) fl |= DMNT_NOSUID;
    if (a & K_MOUNT_ATTR_NODEV)  fl |= DMNT_NODEV;
    if (a & K_MOUNT_ATTR_NOEXEC) fl |= DMNT_NOEXEC;
    return fl;
}

/* --- Syscall handlers: mount, umount2, pivot_root, mount_setattr, unshare, clone, capset, prctl, sethostname --- */

static long __attribute__((noinline)) handle_mount_syscall(
    const char *source, const char *target, const char *fstype,
    unsigned long mflags, const void *data, struct scratch_slot *sc) {
    if (!target) return -EFAULT;
    if ((mflags & K_MS_MGC_MSK) == K_MS_MGC_VAL) mflags &= ~K_MS_MGC_MSK;

    dmnt_activate();

    /* 1. Propagation-only changes (MS_SLAVE / MS_PRIVATE / MS_SHARED / MS_UNBINDABLE) -> no-op */
    unsigned long prop_mask = K_MS_SHARED | K_MS_PRIVATE | K_MS_SLAVE | K_MS_UNBINDABLE;
    unsigned long op_mask = K_MS_BIND | K_MS_REMOUNT | K_MS_MOVE;
    if ((mflags & prop_mask) && !(mflags & op_mask)) {
        /* Verify target path resolves (e.g. "/" or "oldroot") */
        dmnt_write_lock();
        int rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                       g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
        dmnt_write_unlock();
        return rc < 0 ? rc : 0;
    }

    /* 2. Remount (MS_REMOUNT [| MS_BIND]) */
    if (mflags & K_MS_REMOUNT) {
        dmnt_write_lock();
        int rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                       g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
        if (rc < 0) { dmnt_write_unlock(); return rc; }

        size_t tvlen = c_strlen(g_dmnt_wbuf2);
        uint32_t new_bits = dmnt_mflags_to_bits(mflags);
        uint32_t mut_mask = DMNT_RDONLY | DMNT_NOSUID | DMNT_NODEV | DMNT_NOEXEC;
        long remount_rc = 0;

        dmnt_seq_begin();
        if (tvlen == 1 && g_dmnt_wbuf2[0] == '/') {
            if ((g_dmnt.root_flags & DMNT_LOCK_RDONLY) && !(new_bits & DMNT_RDONLY)) {
                remount_rc = -EPERM;
            } else if ((g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0 &&
                !ovl_has_upper(g_dmnt.root_ovl_id) && !(new_bits & DMNT_RDONLY)) {
                remount_rc = -EROFS;
            } else {
                g_dmnt.root_flags = (g_dmnt.root_flags & ~mut_mask) | new_bits;
            }
        } else {
            int idx = -1;
            for (int i = g_dmnt.count - 1; i >= 0; i--) {
                if ((size_t)g_dmnt.mounts[i].guest_len == tvlen &&
                    c_strcmp(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2) == 0) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) idx = dmnt_find_best_internal(g_dmnt_wbuf2, tvlen);
            if (idx >= 0) {
                if ((g_dmnt.mounts[idx].flags & DMNT_LOCK_RDONLY) && !(new_bits & DMNT_RDONLY)) {
                    remount_rc = -EPERM;
                } else if ((g_dmnt.mounts[idx].flags & DMNT_OVERLAY) && g_dmnt.mounts[idx].ovl_id >= 0 &&
                    !ovl_has_upper(g_dmnt.mounts[idx].ovl_id) && !(new_bits & DMNT_RDONLY)) {
                    remount_rc = -EROFS;
                } else {
                    g_dmnt.mounts[idx].flags = (g_dmnt.mounts[idx].flags & ~mut_mask) | new_bits;
                }
            } else {
                if ((g_dmnt.root_flags & DMNT_LOCK_RDONLY) && !(new_bits & DMNT_RDONLY)) {
                    remount_rc = -EPERM;
                } else if ((g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0 &&
                    !ovl_has_upper(g_dmnt.root_ovl_id) && !(new_bits & DMNT_RDONLY)) {
                    remount_rc = -EROFS;
                } else {
                    g_dmnt.root_flags = (g_dmnt.root_flags & ~mut_mask) | new_bits;
                }
            }
        }
        dmnt_seq_end();
        if (remount_rc == 0) dmnt_invalidate_caches();
        dmnt_write_unlock();
        return remount_rc;
    }

    /* 3. Bind mount (MS_BIND [| MS_REC]) */
    if (mflags & K_MS_BIND) {
        if (!source) return -EFAULT;
        dmnt_write_lock();
        /* wbuf1 = src_host, wbuf2 = src_vpath, wbuf3 = dst_host, wbuf4 = dst_vpath */
        int rc = dmnt_resolve_path_arg(AT_FDCWD, source, RP_FOLLOW | RP_EXIST,
                                       g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
        if (rc < 0) { dmnt_write_unlock(); return rc; }

        struct stat src_st, dst_st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf1, (long)&src_st, 0);
        if (sr < 0) { dmnt_write_unlock(); return sr; }

        rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf3, PATH_MAX_LEN, g_dmnt_wbuf4, PATH_MAX_LEN, sc);
        if (rc < 0) { dmnt_write_unlock(); return rc; }

        long dr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf3, (long)&dst_st, 0);
        if (dr < 0) { dmnt_write_unlock(); return dr; }

        if (S_ISDIR(src_st.st_mode) != S_ISDIR(dst_st.st_mode)) {
            dmnt_write_unlock();
            return -ENOTDIR;
        }

        size_t shlen = c_strlen(g_dmnt_wbuf1);
        size_t svlen = c_strlen(g_dmnt_wbuf2);
        size_t dvlen = c_strlen(g_dmnt_wbuf4);

        dmnt_seq_begin();
        int sbi = dmnt_find_best_internal(g_dmnt_wbuf2, svlen);
        uint32_t inherit = (sbi >= 0) ? g_dmnt.mounts[sbi].flags : g_dmnt.root_flags;
        uint32_t base_fl = inherit & (DMNT_RDONLY | DMNT_LOCK_RDONLY | DMNT_PASSTHROUGH | DMNT_VDEV_SYS_CHAR |
                                      DMNT_NOSUID | DMNT_NODEV | DMNT_NOEXEC |
                                      DMNT_FS_PROC | DMNT_FS_DEVPTS | DMNT_FS_SYSFS);
        int16_t bind_ovl = -1;
        if (sbi >= 0 && (g_dmnt.mounts[sbi].flags & DMNT_OVERLAY) &&
            g_dmnt.mounts[sbi].ovl_id >= 0 && (size_t)g_dmnt.mounts[sbi].guest_len == svlen) {
            bind_ovl = g_dmnt.mounts[sbi].ovl_id;
            base_fl |= DMNT_OVERLAY;
        } else if (sbi < 0 && svlen == 1 && g_dmnt_wbuf2[0] == '/' &&
                   (g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0) {
            bind_ovl = g_dmnt.root_ovl_id;
            base_fl |= DMNT_OVERLAY;
        }
        if (!S_ISDIR(src_st.st_mode)) base_fl |= DMNT_FILE;
        base_fl |= dmnt_mflags_to_bits(mflags);

        int orig_count = g_dmnt.count;
        long ret = 0;
        if (dvlen == 1 && g_dmnt_wbuf4[0] == '/') {
            /* Binding onto "/": update root directly */
            memcpy(g_dmnt.root, g_dmnt_wbuf1, shlen + 1);
            g_dmnt.root_len = shlen;
            g_dmnt.root_flags = base_fl;
            g_dmnt.root_ovl_id = bind_ovl;
            memcpy(g_rootfs, g_dmnt_wbuf1, shlen + 1);
            g_rootfs_len = shlen;
        } else {
            ret = dmnt_append_locked(g_dmnt_wbuf1, shlen, g_dmnt_wbuf4, dvlen, base_fl, bind_ovl);
        }

        /* Recursive bind (MS_REC): clone strict child mounts under src_vpath onto dst_vpath/<rel>.
         * Skip redundant child cloning on self-bind (mount(X, X, MS_BIND|MS_REC)) to avoid duplicating mounts. */
        int is_self_bind = (svlen == dvlen && c_strcmp(g_dmnt_wbuf2, g_dmnt_wbuf4) == 0);
        if (ret == 0 && (mflags & K_MS_REC) && S_ISDIR(src_st.st_mode) && !is_self_bind) {
            for (int i = 0; i < orig_count; i++) {
                struct dmnt_entry cm = g_dmnt.mounts[i];
                size_t cgl = (size_t)cm.guest_len;
                if (cgl <= svlen) continue;
                if (!path_prefix_match(g_dmnt.arena + cm.guest_off, g_dmnt_wbuf2, svlen)) continue;

                const char *rel = (svlen == 1 && g_dmnt_wbuf2[0] == '/')
                                  ? (g_dmnt.arena + cm.guest_off)
                                  : (g_dmnt.arena + cm.guest_off + svlen);
                size_t rlen = c_strlen(rel);
                size_t ngl = 0;
                if (dvlen == 1 && g_dmnt_wbuf4[0] == '/') {
                    if (rlen >= PATH_MAX_LEN) continue;
                    memcpy(g_dmnt_wbuf3, rel, rlen + 1);
                    ngl = rlen;
                } else {
                    if (dvlen + rlen >= PATH_MAX_LEN) continue;
                    memcpy(g_dmnt_wbuf3, g_dmnt_wbuf4, dvlen);
                    memcpy(g_dmnt_wbuf3 + dvlen, rel, rlen + 1);
                    ngl = dvlen + rlen;
                }
                /* Copy child host out before dmnt_append_locked potentially compacts arena */
                char chost_len_ok = ((size_t)cm.host_len < PATH_MAX_LEN);
                if (!chost_len_ok) continue;
                /* Reuse wbuf1? No, wbuf1 held src_host which is no longer needed here. */
                memcpy(g_dmnt_wbuf1, g_dmnt.arena + cm.host_off, (size_t)cm.host_len + 1);
                ret = dmnt_append_locked(g_dmnt_wbuf1, (size_t)cm.host_len, g_dmnt_wbuf3, ngl, cm.flags, cm.ovl_id);
                if (ret < 0) break;
            }
        }

        ovl_gc_locked();
        if (ret == 0) __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
        dmnt_seq_end();
        dmnt_invalidate_caches();
        dmnt_write_unlock();
        return ret;
    }

    /* 4. Move mount (MS_MOVE) */
    if (mflags & K_MS_MOVE) {
        if (!source) return -EFAULT;
        dmnt_write_lock();
        int rc = dmnt_resolve_path_arg(AT_FDCWD, source, RP_FOLLOW | RP_EXIST,
                                       g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
        if (rc < 0) { dmnt_write_unlock(); return rc; }
        rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf3, PATH_MAX_LEN, g_dmnt_wbuf4, PATH_MAX_LEN, sc);
        if (rc < 0) { dmnt_write_unlock(); return rc; }

        size_t svlen = c_strlen(g_dmnt_wbuf2);
        size_t dvlen = c_strlen(g_dmnt_wbuf4);
        int found = 0;
        dmnt_seq_begin();
        int orig_n = g_dmnt.count;
        uint32_t orig_used = g_dmnt.arena_used;
        memcpy(g_dmnt_gc_mounts, g_dmnt.mounts, (size_t)orig_n * sizeof(struct dmnt_entry));
        if (orig_used > 0) memcpy(g_dmnt_gc_arena, g_dmnt.arena, orig_used);

        g_dmnt.count = 0;
        g_dmnt.max_guest_len = 0;
        g_dmnt.arena_used = 0;
        for (int i = 0; i < orig_n; i++) {
            const struct dmnt_entry *m = &g_dmnt_gc_mounts[i];
            const char *mh = g_dmnt_gc_arena + m->host_off;
            const char *mg = g_dmnt_gc_arena + m->guest_off;
            if (path_prefix_match(mg, g_dmnt_wbuf2, svlen)) {
                found = 1;
                const char *rel = (svlen == 1) ? mg : (mg + svlen);
                size_t rlen = c_strlen(rel);
                size_t ngl = (dvlen == 1 && rlen > 0) ? rlen : (dvlen + rlen);
                if (ngl < PATH_MAX_LEN) {
                    if (dvlen == 1 && rlen == 0) {
                        size_t mhl = (size_t)m->host_len;
                        memcpy(g_dmnt.root, mh, mhl + 1);
                        g_dmnt.root_len = mhl;
                        g_dmnt.root_flags = m->flags & ~DMNT_FILE;
                        g_dmnt.root_ovl_id = m->ovl_id;
                        memcpy(g_rootfs, mh, mhl + 1);
                        g_rootfs_len = mhl;
                        g_rootfs_canon = 0;
                    } else {
                        if (dvlen == 1 && rlen > 0) {
                            memcpy(g_dmnt_wbuf1, rel, rlen + 1);
                        } else {
                            memcpy(g_dmnt_wbuf1, g_dmnt_wbuf4, dvlen);
                            memcpy(g_dmnt_wbuf1 + dvlen, rel, rlen + 1);
                        }
                        (void)dmnt_append_locked(mh, (size_t)m->host_len, g_dmnt_wbuf1, ngl, m->flags, m->ovl_id);
                    }
                }
            } else {
                (void)dmnt_append_locked(mh, (size_t)m->host_len, mg, (size_t)m->guest_len, m->flags, m->ovl_id);
            }
        }
        ovl_gc_locked();
        if (found) __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
        dmnt_seq_end();
        dmnt_dfd_clear_all();
        dmnt_cwd_clear();
        dmnt_invalidate_caches();
        dmnt_write_unlock();
        return found ? 0 : -EINVAL;
    }

    /* 5. Filesystem mount (tmpfs, proc, devpts, sysfs, overlay; reject unsupported fstypes honestly with -EPERM) */
    if (!fstype) return -EINVAL;
    if (c_strcmp(fstype, "overlay") == 0) {
        return handle_mount_overlay(target, mflags, (const char *)data, sc);
    }
    int fs_kind = 0;
    if (c_strcmp(fstype, "tmpfs") == 0)       fs_kind = 1;
    else if (c_strcmp(fstype, "proc") == 0)   fs_kind = 2;
    else if (c_strcmp(fstype, "devpts") == 0) fs_kind = 3;
    else if (c_strcmp(fstype, "sysfs") == 0)  fs_kind = 4;
    else return -EPERM;

    dmnt_write_lock();
    int rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    struct stat dst_st;
    long dr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf1, (long)&dst_st, 0);
    if (dr < 0) { dmnt_write_unlock(); return dr; }
    if (!S_ISDIR(dst_st.st_mode)) { dmnt_write_unlock(); return -ENOTDIR; }

    size_t dvlen = c_strlen(g_dmnt_wbuf2);
    uint32_t fl = dmnt_mflags_to_bits(mflags);
    const char *mhost = NULL;
    size_t mhlen = 0;

    if (fs_kind == 1) {
        uint32_t mode = dmnt_parse_tmpfs_mode((const char *)data);
        long bl = dmnt_create_tmpfs_dir(g_dmnt_wbuf3, PATH_MAX_LEN, mode);
        if (bl < 0) { dmnt_write_unlock(); return bl; }
        mhost = g_dmnt_wbuf3;
        mhlen = (size_t)bl;
        fl |= DMNT_TMPFS;
    } else if (fs_kind == 2) {
        mhost = "/proc"; mhlen = 5;
        fl |= DMNT_PASSTHROUGH | DMNT_FS_PROC;
    } else if (fs_kind == 3) {
        mhost = "/dev/pts"; mhlen = 8;
        fl |= DMNT_PASSTHROUGH | DMNT_FS_DEVPTS;
    } else {
        mhost = "/sys"; mhlen = 4;
        fl |= DMNT_PASSTHROUGH | DMNT_FS_SYSFS;
    }

    dmnt_seq_begin();
    long ret;
    if (dvlen == 1 && g_dmnt_wbuf2[0] == '/') {
        memcpy(g_dmnt.root, mhost, mhlen + 1);
        g_dmnt.root_len = mhlen;
        g_dmnt.root_flags = fl;
        g_dmnt.root_ovl_id = -1;
        memcpy(g_rootfs, mhost, mhlen + 1);
        g_rootfs_len = mhlen;
        ovl_gc_locked();
        ret = 0;
    } else {
        ret = dmnt_append_locked(mhost, mhlen, g_dmnt_wbuf2, dvlen, fl, -1);
    }
    if (ret == 0) __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
    dmnt_seq_end();
    if (ret < 0 && fs_kind == 1) {
        (void)sc3(__NR_unlinkat, AT_FDCWD, (long)g_dmnt_wbuf3, AT_REMOVEDIR);
    }
    if (ret == 0) dmnt_invalidate_caches();
    dmnt_write_unlock();
    return ret;
}

static long __attribute__((noinline)) handle_umount2_syscall(const char *target, int flags,
                                                             struct scratch_slot *sc) {
    if (!target) return -EFAULT;
    if (flags & ~(K_MNT_FORCE | K_MNT_DETACH | K_MNT_EXPIRE | K_UMOUNT_NOFOLLOW)) return -EINVAL;
    if (!dyn_mnt_active()) return -EINVAL;

    dmnt_write_lock();

    /* Detect Linux pivot_root(".", ".") + fchdir(oldroot_fd) + umount2(".", MNT_DETACH) idiom */
    if (g_dmnt.has_detached_oldroot &&
        (c_strcmp(target, ".") == 0 || c_strcmp(target, "./") == 0)) {
        long gr = sc2(__NR_getcwd, (long)g_dmnt_wbuf1, PATH_MAX_LEN);
        if (gr > 0 && c_strcmp(g_dmnt_wbuf1, g_dmnt.detached_oldroot) == 0) {
            g_dmnt.has_detached_oldroot = 0;
            g_dmnt.detached_oldroot[0] = '\0';
            g_dmnt.detached_oldroot_len = 0;
            dmnt_write_unlock();
            return 0;
        }
    }

    int rflags = ((flags & K_UMOUNT_NOFOLLOW) ? 0 : RP_FOLLOW) | RP_EXIST;
    int rc = dmnt_resolve_path_arg(AT_FDCWD, target, rflags,
                                   g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    size_t tvlen = c_strlen(g_dmnt_wbuf2);
    if (tvlen == 1 && g_dmnt_wbuf2[0] == '/') {
        if (g_dmnt.has_detached_oldroot) {
            g_dmnt.has_detached_oldroot = 0;
            g_dmnt.detached_oldroot[0] = '\0';
            g_dmnt.detached_oldroot_len = 0;
            dmnt_write_unlock();
            return 0;
        }
        dmnt_write_unlock();
        return -EBUSY;
    }

    /* Find top stacked mount at exact target_vpath */
    int top_idx = -1;
    for (int i = g_dmnt.count - 1; i >= 0; i--) {
        if ((size_t)g_dmnt.mounts[i].guest_len == tvlen &&
            c_strcmp(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2) == 0) {
            top_idx = i;
            break;
        }
    }
    if (top_idx < 0) {
        dmnt_write_unlock();
        return -EINVAL;
    }

    int detach = (flags & K_MNT_DETACH) != 0;
    if (!detach) {
        for (int i = 0; i < g_dmnt.count; i++) {
            if ((size_t)g_dmnt.mounts[i].guest_len > tvlen &&
                path_prefix_match(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2, tvlen)) {
                dmnt_write_unlock();
                return -EBUSY;
            }
        }
    }

    dmnt_seq_begin();
    int out_n = 0;
    for (int i = 0; i < g_dmnt.count; i++) {
        if (i == top_idx) continue;
        if (detach && (size_t)g_dmnt.mounts[i].guest_len > tvlen &&
            path_prefix_match(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2, tvlen)) {
            continue;
        }
        g_dmnt.mounts[out_n++] = g_dmnt.mounts[i];
    }
    g_dmnt.count = out_n;
    dmnt_compact_locked();
    ovl_gc_locked();
    __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
    dmnt_seq_end();
    dmnt_dfd_clear_all();
    dmnt_cwd_clear();
    dmnt_invalidate_caches();
    dmnt_write_unlock();
    return 0;
}

static long __attribute__((noinline)) handle_pivot_root_syscall(
    const char *new_root, const char *put_old, struct scratch_slot *sc) {
    if (!new_root || !put_old) return -EFAULT;
    dmnt_activate();

    dmnt_write_lock();
    /* wbuf1 = new_host, wbuf2 = new_vpath, wbuf3 = old_host, wbuf4 = old_vpath */
    int rc = dmnt_resolve_path_arg(AT_FDCWD, new_root, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    struct stat nst, ost;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf1, (long)&nst, 0);
    if (sr < 0) { dmnt_write_unlock(); return sr; }
    if (!S_ISDIR(nst.st_mode)) { dmnt_write_unlock(); return -ENOTDIR; }

    rc = dmnt_resolve_path_arg(AT_FDCWD, put_old, RP_FOLLOW | RP_EXIST,
                               g_dmnt_wbuf3, PATH_MAX_LEN, g_dmnt_wbuf4, PATH_MAX_LEN, sc);
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    sr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf3, (long)&ost, 0);
    if (sr < 0) { dmnt_write_unlock(); return sr; }
    if (!S_ISDIR(ost.st_mode)) { dmnt_write_unlock(); return -ENOTDIR; }

    size_t nhlen = c_strlen(g_dmnt_wbuf1);
    size_t nvlen = c_strlen(g_dmnt_wbuf2);
    size_t ovlen = c_strlen(g_dmnt_wbuf4);

    if (!path_prefix_match(g_dmnt_wbuf4, g_dmnt_wbuf2, nvlen)) {
        dmnt_write_unlock();
        return -EINVAL;
    }

    int is_stacked = (nvlen == ovlen && c_strcmp(g_dmnt_wbuf2, g_dmnt_wbuf4) == 0);

    dmnt_seq_begin();

    /* Determine flags and overlay id for the new root */
    int nbi = dmnt_find_best_internal(g_dmnt_wbuf2, nvlen);
    uint32_t new_root_flags = (nbi >= 0) ? g_dmnt.mounts[nbi].flags : g_dmnt.root_flags;
    int16_t new_root_ovl = -1;
    if (nbi >= 0 && (g_dmnt.mounts[nbi].flags & DMNT_OVERLAY) &&
        g_dmnt.mounts[nbi].ovl_id >= 0 && (size_t)g_dmnt.mounts[nbi].guest_len == nvlen) {
        new_root_ovl = g_dmnt.mounts[nbi].ovl_id;
    } else if (nbi < 0 && nvlen == 1 && g_dmnt_wbuf2[0] == '/' &&
               (g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0) {
        new_root_ovl = g_dmnt.root_ovl_id;
    } else {
        new_root_flags &= ~DMNT_OVERLAY;
    }

    /* Snapshot current mounts into GC staging buffers so we can rebuild cleanly */
    int old_count = g_dmnt.count;
    uint32_t old_used = g_dmnt.arena_used;
    memcpy(g_dmnt_gc_mounts, g_dmnt.mounts, (size_t)old_count * sizeof(struct dmnt_entry));
    if (old_used > 0) memcpy(g_dmnt_gc_arena, g_dmnt.arena, old_used);

    /* Save old root path into wbuf3 (old_host is no longer needed) */
    size_t prev_rlen = g_dmnt.root_len;
    uint32_t prev_rflags = g_dmnt.root_flags;
    int16_t prev_rovl = g_dmnt.root_ovl_id;
    memcpy(g_dmnt_wbuf3, g_dmnt.root, prev_rlen + 1);

    /* Reset active mount table to new root */
    g_dmnt.count = 0;
    g_dmnt.max_guest_len = 0;
    g_dmnt.arena_used = 0;
    memcpy(g_dmnt.root, g_dmnt_wbuf1, nhlen + 1);
    g_dmnt.root_len = nhlen;
    g_dmnt.root_flags = new_root_flags & ~DMNT_FILE;
    g_dmnt.root_ovl_id = new_root_ovl;
    memcpy(g_rootfs, g_dmnt_wbuf1, nhlen + 1);
    g_rootfs_len = nhlen;

    if (is_stacked) {
        /* pivot_root(".", "."): remember detached-pending oldroot; keep only mounts strictly under new_vpath/ */
        memcpy(g_dmnt.detached_oldroot, g_dmnt_wbuf3, prev_rlen + 1);
        g_dmnt.detached_oldroot_len = prev_rlen;
        g_dmnt.has_detached_oldroot = 1;

        for (int i = 0; i < old_count; i++) {
            const struct dmnt_entry *m = &g_dmnt_gc_mounts[i];
            const char *mg = g_dmnt_gc_arena + m->guest_off;
            const char *mh = g_dmnt_gc_arena + m->host_off;
            if ((size_t)m->guest_len > nvlen && path_prefix_match(mg, g_dmnt_wbuf2, nvlen)) {
                const char *stripped = (nvlen == 1) ? mg : (mg + nvlen);
                (void)dmnt_append_locked(mh, (size_t)m->host_len, stripped, c_strlen(stripped), m->flags, m->ovl_id);
            }
        }
    } else {
        /* Classic pivot_root(new_root, put_old): move old root to put_old_rel = old_vpath - new_vpath */
        const char *put_old_rel = (nvlen == 1) ? g_dmnt_wbuf4 : (g_dmnt_wbuf4 + nvlen);
        size_t por_len = c_strlen(put_old_rel);
        g_dmnt.has_detached_oldroot = 0;

        /* 1. Old root "/" becomes mounted at put_old_rel (e.g. "/oldroot") */
        (void)dmnt_append_locked(g_dmnt_wbuf3, prev_rlen, put_old_rel, por_len, prev_rflags, prev_rovl);

        /* 2. Reparent all prior mounts */
        for (int i = 0; i < old_count; i++) {
            const struct dmnt_entry *m = &g_dmnt_gc_mounts[i];
            const char *mg = g_dmnt_gc_arena + m->guest_off;
            const char *mh = g_dmnt_gc_arena + m->host_off;
            if ((size_t)m->guest_len == nvlen && c_strcmp(mg, g_dmnt_wbuf2) == 0) {
                /* new_root itself is now g_dmnt.root */
                continue;
            }
            if ((size_t)m->guest_len > nvlen && path_prefix_match(mg, g_dmnt_wbuf2, nvlen)) {
                /* Child mount inside new_root (e.g. /tmp/newroot -> /newroot) */
                const char *stripped = (nvlen == 1) ? mg : (mg + nvlen);
                (void)dmnt_append_locked(mh, (size_t)m->host_len, stripped, c_strlen(stripped), m->flags, m->ovl_id);
            } else {
                /* Mount on old root (e.g. /proc -> /oldroot/proc, /nix -> /oldroot/nix) */
                size_t new_gl = por_len + (size_t)m->guest_len;
                if (new_gl >= PATH_MAX_LEN) continue;
                /* Use wbuf1 safely (new_host already copied to g_dmnt.root) */
                memcpy(g_dmnt_wbuf1, put_old_rel, por_len);
                memcpy(g_dmnt_wbuf1 + por_len, mg, (size_t)m->guest_len + 1);
                (void)dmnt_append_locked(mh, (size_t)m->host_len, g_dmnt_wbuf1, new_gl, m->flags, m->ovl_id);
            }
        }
    }

    ovl_gc_locked();
    __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
    dmnt_seq_end();
    dmnt_dfd_clear_all();
    dmnt_cwd_clear();
    dmnt_invalidate_caches();
    dmnt_write_unlock();
    return 0;
}

static long __attribute__((noinline)) handle_mount_setattr_syscall(
    int dfd, const char *path, unsigned int flags,
    const struct k_mount_attr *uattr, size_t size, struct scratch_slot *sc) {
    if (!uattr) return -EFAULT;
    if (size < sizeof(struct k_mount_attr)) return -EINVAL;

    struct k_mount_attr attr;
    memcpy(&attr, uattr, sizeof(attr));
    if (attr.attr_set & K_MOUNT_ATTR_IDMAP) return -EPERM;

    dmnt_activate();
    dmnt_write_lock();

    int rc;
    if ((flags & AT_EMPTY_PATH) && (!path || path[0] == '\0')) {
        rc = dmnt_resolve_fd_host_vpath(dfd, g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN);
    } else {
        int rflags = ((flags & AT_SYMLINK_NOFOLLOW) ? 0 : RP_FOLLOW) | RP_EXIST;
        rc = dmnt_resolve_path_arg(dfd, path, rflags,
                                   g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf2, PATH_MAX_LEN, sc);
    }
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    uint32_t set_bits = dmnt_attr_to_bits(attr.attr_set);
    uint32_t clr_bits = dmnt_attr_to_bits(attr.attr_clr);
    int recursive = (flags & AT_RECURSIVE) != 0;
    size_t tvlen = c_strlen(g_dmnt_wbuf2);

    dmnt_seq_begin();
    int clearing_ro = (clr_bits & DMNT_RDONLY) && !(set_bits & DMNT_RDONLY);
    if (tvlen == 1 && g_dmnt_wbuf2[0] == '/') {
        if (clearing_ro) {
            int locked = (g_dmnt.root_flags & DMNT_LOCK_RDONLY) != 0;
            if (!locked && recursive) {
                for (int i = 0; i < g_dmnt.count; i++) {
                    if (g_dmnt.mounts[i].flags & DMNT_LOCK_RDONLY) { locked = 1; break; }
                }
            }
            if (locked) {
                dmnt_seq_end();
                dmnt_write_unlock();
                return -EPERM;
            }
        }
        g_dmnt.root_flags = (g_dmnt.root_flags & ~clr_bits) | set_bits;
        if ((g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0 && !ovl_has_upper(g_dmnt.root_ovl_id)) {
            g_dmnt.root_flags |= DMNT_RDONLY;
        }
        if (recursive) {
            for (int i = 0; i < g_dmnt.count; i++) {
                g_dmnt.mounts[i].flags = (g_dmnt.mounts[i].flags & ~clr_bits) | set_bits;
                if ((g_dmnt.mounts[i].flags & DMNT_OVERLAY) && g_dmnt.mounts[i].ovl_id >= 0 &&
                    !ovl_has_upper(g_dmnt.mounts[i].ovl_id)) {
                    g_dmnt.mounts[i].flags |= DMNT_RDONLY;
                }
            }
        }
    } else {
        int exact_idx = -1;
        for (int i = g_dmnt.count - 1; i >= 0; i--) {
            if ((size_t)g_dmnt.mounts[i].guest_len == tvlen &&
                c_strcmp(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2) == 0) {
                exact_idx = i;
                break;
            }
        }
        int target_idx = (exact_idx >= 0) ? exact_idx : dmnt_find_best_internal(g_dmnt_wbuf2, tvlen);
        if (clearing_ro) {
            uint32_t tfl = (target_idx >= 0) ? g_dmnt.mounts[target_idx].flags : g_dmnt.root_flags;
            int locked = (tfl & DMNT_LOCK_RDONLY) != 0;
            if (!locked && recursive) {
                for (int i = 0; i < g_dmnt.count; i++) {
                    if ((size_t)g_dmnt.mounts[i].guest_len > tvlen &&
                        path_prefix_match(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2, tvlen) &&
                        (g_dmnt.mounts[i].flags & DMNT_LOCK_RDONLY)) {
                        locked = 1;
                        break;
                    }
                }
            }
            if (locked) {
                dmnt_seq_end();
                dmnt_write_unlock();
                return -EPERM;
            }
        }
        if (target_idx >= 0) {
            g_dmnt.mounts[target_idx].flags = (g_dmnt.mounts[target_idx].flags & ~clr_bits) | set_bits;
            if ((g_dmnt.mounts[target_idx].flags & DMNT_OVERLAY) && g_dmnt.mounts[target_idx].ovl_id >= 0 &&
                !ovl_has_upper(g_dmnt.mounts[target_idx].ovl_id)) {
                g_dmnt.mounts[target_idx].flags |= DMNT_RDONLY;
            }
        } else {
            g_dmnt.root_flags = (g_dmnt.root_flags & ~clr_bits) | set_bits;
            if ((g_dmnt.root_flags & DMNT_OVERLAY) && g_dmnt.root_ovl_id >= 0 && !ovl_has_upper(g_dmnt.root_ovl_id)) {
                g_dmnt.root_flags |= DMNT_RDONLY;
            }
        }
        if (recursive) {
            for (int i = 0; i < g_dmnt.count; i++) {
                if ((size_t)g_dmnt.mounts[i].guest_len > tvlen &&
                    path_prefix_match(g_dmnt.arena + g_dmnt.mounts[i].guest_off, g_dmnt_wbuf2, tvlen)) {
                    g_dmnt.mounts[i].flags = (g_dmnt.mounts[i].flags & ~clr_bits) | set_bits;
                    if ((g_dmnt.mounts[i].flags & DMNT_OVERLAY) && g_dmnt.mounts[i].ovl_id >= 0 &&
                        !ovl_has_upper(g_dmnt.mounts[i].ovl_id)) {
                        g_dmnt.mounts[i].flags |= DMNT_RDONLY;
                    }
                }
            }
        }
    }
    dmnt_seq_end();
    dmnt_invalidate_caches();
    dmnt_write_unlock();
    return 0;
}

static void dmnt_on_clone_child(uint32_t ns_flags) {
    __atomic_store_n(&g_dmnt.lock, 0ULL, __ATOMIC_RELEASE);
    ovl_on_fork_child();
    if (ns_flags == 0U) return;
    __atomic_fetch_or(&g_vns_mask, ns_flags, __ATOMIC_RELEASE);
    if (ns_flags & (uint32_t)CLONE_NEWUSER) {
        __atomic_store_n(&g_in_vuserns, 1, __ATOMIC_RELEASE);
    }
    if (ns_flags & (uint32_t)CLONE_NEWNS) {
        dmnt_activate();
    }
}

static long __attribute__((noinline)) handle_unshare_syscall(unsigned long flags) {
    if (flags & (unsigned long)DMNT_VNS_UNSUPPORTED) return -EPERM;
    unsigned long allowed = (unsigned long)DMNT_VNS_SUPPORTED |
                            (unsigned long)(CLONE_FS | CLONE_FILES | CLONE_SYSVSEM);
    if (flags & ~allowed) return -EINVAL;

    uint32_t ns_flags = (uint32_t)(flags & (unsigned long)DMNT_VNS_SUPPORTED);
    if (ns_flags != 0U) {
        __atomic_fetch_or(&g_vns_mask, ns_flags, __ATOMIC_RELEASE);
        if (ns_flags & (uint32_t)CLONE_NEWUSER) {
            __atomic_store_n(&g_in_vuserns, 1, __ATOMIC_RELEASE);
        }
        if (ns_flags & (uint32_t)CLONE_NEWNS) {
            dmnt_activate();
        }
    }
    return 0;
}

static long __attribute__((noinline)) handle_capset_syscall(long hdrp, long datap) {
    if (!hdrp) return -EFAULT;
    struct k_cap_user_header hdr;
    memcpy(&hdr, (const void *)hdrp, sizeof(hdr));
    int nwords = 0;
    if (hdr.version == K_LINUX_CAPABILITY_VERSION_1) nwords = 1;
    else if (hdr.version == K_LINUX_CAPABILITY_VERSION_2 ||
             hdr.version == K_LINUX_CAPABILITY_VERSION_3) nwords = 2;
    else {
        hdr.version = K_LINUX_CAPABILITY_VERSION_3;
        memcpy((void *)hdrp, &hdr, sizeof(hdr));
        return -EINVAL;
    }
    if (!datap) return -EFAULT;

    if (dyn_mnt_in_vuserns() || (dyn_mnt_vns_mask() & (uint32_t)CLONE_NEWNS) ||
        (g_fake_root && g_euid == 0)) {
        if (hdr.pid != 0 && (long)hdr.pid != sc0(__NR_getpid)) return -EPERM;
        return 0;
    }

    int all_zero = 1;
    const struct k_cap_user_data *d = (const struct k_cap_user_data *)datap;
    for (int i = 0; i < nwords; i++) {
        struct k_cap_user_data w;
        memcpy(&w, &d[i], sizeof(w));
        if (w.effective || w.permitted || w.inheritable) { all_zero = 0; break; }
    }
    if (all_zero && g_real_uid != 0 && (hdr.pid == 0 || (long)hdr.pid == sc0(__NR_getpid))) {
        /* Dropping all capabilities to zero is a safe no-op for unprivileged processes (avoids host capset). */
        return 0;
    }

    long r = sc2(__NR_capset, hdrp, datap);
    if (r == -EPERM && all_zero && (hdr.pid == 0 || (long)hdr.pid == sc0(__NR_getpid))) {
        return 0;
    }
    return r;
}

static long __attribute__((noinline)) handle_prctl_capbset_drop(long cap) {
    if (cap < 0 || cap > 63) return -EINVAL;
    if (dyn_mnt_in_vuserns() || (dyn_mnt_vns_mask() & (uint32_t)CLONE_NEWNS) ||
        (g_fake_root && g_euid == 0)) {
        return 0;
    }
    /* Avoid issuing host PR_CAPBSET_DROP when unprivileged (Android Zygote seccomp may TRAP it). */
    if (g_real_uid != 0) return -EPERM;
    return sc5(__NR_prctl, PR_CAPBSET_DROP, cap, 0, 0, 0);
}

static long __attribute__((noinline)) handle_sethostname_syscall(const char *name, long len) {
    if (len < 0 || len > 64) return -EINVAL;
    if (!name && len > 0) return -EFAULT;
    if ((dyn_mnt_vns_mask() & (uint32_t)CLONE_NEWUTS) || (g_fake_root && g_euid == 0)) {
        if (len > 0) memcpy(g_vhostname, name, (size_t)len);
        g_vhostname[len] = '\0';
        return 0;
    }
    return -EPERM;
}

static void dmnt_on_exec(void) {
    __atomic_store_n(&g_dmnt.lock, 0ULL, __ATOMIC_RELEASE);
    uint32_t s = __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED);
    if (s & 1U) __atomic_store_n(&g_dmnt.seq, s + 1U, __ATOMIC_RELEASE);
    ovl_on_exec();
    if (dyn_mnt_active()) {
        dmnt_dfd_clear_all();
    }
}

static long __attribute__((noinline)) dmnt_handle_chroot(const char *host_p1, const char *vpath_p2) {
    size_t nl = c_strlen(host_p1);
    while (nl > 1 && host_p1[nl - 1] == '/') nl--;
    size_t vl = c_strlen(vpath_p2);
    while (vl > 1 && vpath_p2[vl - 1] == '/') vl--;

    if (vl == 1 && vpath_p2[0] == '/') return 0;

    dmnt_write_lock();
    dmnt_seq_begin();
    int old_count = g_dmnt.count;
    uint32_t old_used = g_dmnt.arena_used;
    memcpy(g_dmnt_gc_mounts, g_dmnt.mounts, (size_t)old_count * sizeof(struct dmnt_entry));
    if (old_used > 0) memcpy(g_dmnt_gc_arena, g_dmnt.arena, old_used);

    int bi = dmnt_find_best_internal(vpath_p2, vl);
    uint32_t new_rflags = (bi >= 0) ? g_dmnt.mounts[bi].flags : g_dmnt.root_flags;
    int16_t new_rovl = -1;
    if (bi >= 0 && (g_dmnt.mounts[bi].flags & DMNT_OVERLAY) &&
        g_dmnt.mounts[bi].ovl_id >= 0 && (size_t)g_dmnt.mounts[bi].guest_len == vl) {
        new_rovl = g_dmnt.mounts[bi].ovl_id;
    } else {
        new_rflags &= ~DMNT_OVERLAY;
    }

    g_dmnt.count = 0;
    g_dmnt.max_guest_len = 0;
    g_dmnt.arena_used = 0;
    memcpy(g_dmnt.root, host_p1, nl);
    g_dmnt.root[nl] = '\0';
    g_dmnt.root_len = nl;
    g_dmnt.root_flags = new_rflags & ~DMNT_FILE;
    g_dmnt.root_ovl_id = new_rovl;
    memcpy(g_rootfs, host_p1, nl);
    g_rootfs[nl] = '\0';
    g_rootfs_len = nl;
    g_rootfs_canon = 0;

    for (int i = 0; i < old_count; i++) {
        const struct dmnt_entry *m = &g_dmnt_gc_mounts[i];
        const char *mg = g_dmnt_gc_arena + m->guest_off;
        const char *mh = g_dmnt_gc_arena + m->host_off;
        if ((size_t)m->guest_len > vl && path_prefix_match(mg, vpath_p2, vl)) {
            const char *stripped = mg + vl;
            (void)dmnt_append_locked(mh, (size_t)m->host_len, stripped, c_strlen(stripped), m->flags, m->ovl_id);
        }
    }

    ovl_gc_locked();
    __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
    dmnt_seq_end();
    dmnt_dfd_clear_all();
    dmnt_cwd_clear();
    dmnt_invalidate_caches();
    dmnt_write_unlock();
    return 0;
}

static void dmnt_reset_all(void) {
    dmnt_write_lock();
    dmnt_seq_begin();
    g_dmnt.count = 0;
    g_dmnt.max_guest_len = 0;
    g_dmnt.arena_used = 0;
    g_dmnt.has_detached_oldroot = 0;
    g_dmnt.root_flags = 0;
    g_dmnt.root_ovl_id = -1;
    ovl_gc_locked();
    dmnt_seq_end();
    __atomic_store_n(&g_dyn_mnt_active, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_dyn_mnt_topo_dirty, 0, __ATOMIC_RELEASE);
    dmnt_dfd_clear_all();
    dmnt_cwd_clear();
    dmnt_invalidate_caches();
    dmnt_write_unlock();
}

#else /* !JANUX_ENABLE_DYN_MOUNT */

#define DMNT_VNS_SUPPORTED         0U
#define DMNT_VNS_CLONE_UNSUPPORTED 0U
#define DMNT_VNS_UNSUPPORTED       0U

static inline int dyn_mnt_in_vuserns(void) { return 0; }
static inline uint32_t dyn_mnt_vns_mask(void) { return 0U; }
static inline int dyn_mnt_in_vnetns(void) { return 0; }
static inline int dmnt_holds_lock(uint64_t self_id) { (void)self_id; return 0; }
static inline int dmnt_is_noexec(const char *v, size_t vl) { (void)v; (void)vl; return 0; }
static inline void dmnt_dfd_set(int fd, const char *h, const char *v) { (void)fd; (void)h; (void)v; }
static inline void dmnt_record_open_fd(int fd, char *p1, const char *p2) { (void)fd; (void)p1; (void)p2; }
static inline void dmnt_dfd_dup(int oldfd, int newfd) { (void)oldfd; (void)newfd; }
static inline void dmnt_cwd_set(const char *h, const char *v) { (void)h; (void)v; }
static inline int dmnt_parse_proc_self_fd(const char *p, int *fd_out) { (void)p; (void)fd_out; return 0; }
static inline int dmnt_try_open_proc_dirfd(int d, const char *p, long f, long m, char *p1, char *p2, long *r) {
    (void)d; (void)p; (void)f; (void)m; (void)p1; (void)p2; (void)r; return 0;
}
static inline int dmnt_try_open_resolved_special(const char *v, long f, long *r) {
    (void)v; (void)f; (void)r; return 0;
}
static inline long handle_mount_syscall(const char *s, const char *t, const char *fs,
                                        unsigned long mf, const void *d, struct scratch_slot *sc) {
    (void)s; (void)t; (void)fs; (void)mf; (void)d; (void)sc; return -EPERM;
}
static inline long handle_umount2_syscall(const char *t, int f, struct scratch_slot *sc) {
    (void)t; (void)f; (void)sc; return -EPERM;
}
static inline long handle_pivot_root_syscall(const char *n, const char *o, struct scratch_slot *sc) {
    (void)n; (void)o; (void)sc; return -EPERM;
}
static inline long handle_mount_setattr_syscall(int d, const char *p, unsigned int f,
                                                const struct k_mount_attr *a, size_t sz,
                                                struct scratch_slot *sc) {
    (void)d; (void)p; (void)f; (void)a; (void)sz; (void)sc; return -EPERM;
}
static inline void dmnt_on_clone_child(uint32_t ns) { (void)ns; }
static inline long handle_unshare_syscall(unsigned long f) { (void)f; return -EPERM; }
static inline long handle_capset_syscall(long h, long d) { return sc2(__NR_capset, h, d); }
static inline long handle_prctl_capbset_drop(long c) { return sc5(__NR_prctl, PR_CAPBSET_DROP, c, 0, 0, 0); }
static inline long handle_sethostname_syscall(const char *n, long l) { (void)n; (void)l; return -EPERM; }
static inline void dmnt_on_exec(void) {}
static inline long dmnt_handle_chroot(const char *h, const char *v) { (void)h; (void)v; return 0; }
static inline void dmnt_reset_all(void) {}

#endif /* JANUX_ENABLE_DYN_MOUNT */
