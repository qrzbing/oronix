/* Included by lkernel/lkernel.c (Unity Build).
 * Userspace SysV shm* / sem* IPC emulation (Android Zygote seccomp blocks shm/sem).
 * Gated by LKERNEL_ENABLE_SYSV; returns -ENOSYS stubs when disabled.
 */

#if LKERNEL_ENABLE_SYSV

/* shortcut: fixed-size IPC tables (1024 shm, 128 sem, 64 nsems, 64 undo/set, 32 att/shm, 1024 local maps); raise constants if ENOSPC is hit. */
/* shortcut: fork() does not bump shm_nattch (clone(SIGCHLD) stays untrapped); trap fork if cross-fork IPC_STAT precision is needed. */
/* shortcut: GETNCNT/GETZCNT are not decremented if a blocked waiter is SIGKILLed; store waiter PIDs if exact post-SIGKILL counts matter. */

#define IPC_MAGIC          0x4C4B4950U
#define IPC_VERSION        2U
#define IPC_MAX_SHM        1024
#define IPC_MAX_SHM_ATT    32
#define IPC_MAX_LOCAL_MAPS 1024
#define IPC_MAX_SHM_SIZE   (512UL * 1024UL * 1024UL)
#define IPC_MAX_SEM        128
#define IPC_MAX_NSEMS      64
#define IPC_MAX_UNDO       64
#define IPC_MAX_SEMOPS     32
#define IPC_ID_SHIFT       12U
#define IPC_ID_SLOT_MASK   0xFFFU
#define IPC_MAX_GEN        0x7FFFFU /* keeps (int32_t)(gen << 12) > 0 */

struct ipc_shm_att {
    int32_t  pid;
    uint32_t cnt;
};

struct ipc_shm {
    uint32_t in_use; /* 0=free, 1=live, 2=SHM_DEST awaiting nattch==0 */
    uint32_t gen;
    int32_t  key;
    uint16_t mode;
    uint16_t _pad;
    uint32_t uid, gid, cuid, cgid;
    uint64_t size;
    int64_t  atime, dtime, ctime;
    int32_t  cpid, lpid;
    uint32_t extra_att;
    uint32_t _pad2;
    struct ipc_shm_att att[IPC_MAX_SHM_ATT];
};

struct ipc_sem_undo {
    int32_t pid;
    int16_t sem_num;
    int16_t adj;
};

struct ipc_sem {
    uint32_t in_use;
    uint32_t gen;
    uint32_t seq; /* futex wait/wake word */
    int32_t  key;
    uint16_t nsems;
    uint16_t mode;
    uint32_t uid, gid, cuid, cgid;
    int64_t  otime, ctime;
    uint16_t val[IPC_MAX_NSEMS];
    uint16_t ncnt[IPC_MAX_NSEMS];
    uint16_t zcnt[IPC_MAX_NSEMS];
    int32_t  pid[IPC_MAX_NSEMS];
    struct ipc_sem_undo undo[IPC_MAX_UNDO];
};

struct ipc_state {
    uint32_t magic;
    uint32_t version;
    uint32_t next_gen;
    uint32_t _pad;
    struct ipc_shm shm[IPC_MAX_SHM];
    struct ipc_sem sem[IPC_MAX_SEM];
};

static char g_ipc_dir[PATH_MAX_LEN];
static size_t g_ipc_dir_len;
static struct ipc_state *g_ipc_state;
static volatile uint64_t g_ipc_owner; /* (pid << 32) | tid while holding ipc fcntl lock */
static struct { uintptr_t addr; size_t len; int32_t id; } g_shm_maps[IPC_MAX_LOCAL_MAPS];

static inline int sysv_holds_lock(uint64_t self_id) {
    return __atomic_load_n(&g_ipc_owner, __ATOMIC_ACQUIRE) == self_id;
}

static uint32_t ipc_cur_uid(void) { return g_fake_root ? g_euid : g_real_uid; }
static uint32_t ipc_cur_gid(void) { return g_fake_root ? g_egid : g_real_gid; }

static int64_t ipc_now_sec(void) {
    struct k_timespec ts = { 0, 0 };
    (void)sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&ts);
    return (int64_t)ts.tv_sec;
}

static uint64_t ipc_now_mono_ns(void) {
    struct k_timespec ts = { 0, 0 };
    (void)sc2(__NR_clock_gettime, CLOCK_MONOTONIC, (long)&ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void init_ipc_dir(void) {
    int bi = find_bind_by_guest("/run/user/0");
    if (bi >= 0 && c_strcmp(g_binds[bi].guest, "/run/user/0") == 0) {
        size_t hl = g_binds[bi].host_len;
        if (hl + 7 < sizeof(g_ipc_dir)) {
            memcpy(g_ipc_dir, g_binds[bi].host, hl);
            memcpy(g_ipc_dir + hl, "/.sysv", 7);
            g_ipc_dir_len = hl + 6;
            return;
        }
    }
    const char *base = (g_rootfs_len == 1 && g_rootfs[0] == '/') ? "" : g_rootfs;
    size_t bl = c_strlen(base);
    const char *suf = "/dev/shm/.sysv";
    if (bl + 9 < PATH_MAX_LEN) {
        char probe[PATH_MAX_LEN];
        struct stat st;
        memcpy(probe, base, bl);
        memcpy(probe + bl, "/dev/shm", 9);
        if (sc4(__NR_newfstatat, AT_FDCWD, (long)probe, (long)&st, 0) != 0 || !S_ISDIR(st.st_mode)) {
            suf = "/tmp/.lkernel-sysv";
        }
    }
    size_t sl = c_strlen(suf);
    if (bl + sl + 1 < sizeof(g_ipc_dir)) {
        memcpy(g_ipc_dir, base, bl);
        memcpy(g_ipc_dir + bl, suf, sl + 1);
        g_ipc_dir_len = bl + sl;
    }
}

static int ipc_path(char *out, const char *name) {
    size_t nl = c_strlen(name);
    if (g_ipc_dir_len == 0 || g_ipc_dir_len + 1 + nl + 1 > PATH_MAX_LEN) return -ENAMETOOLONG;
    memcpy(out, g_ipc_dir, g_ipc_dir_len);
    out[g_ipc_dir_len] = '/';
    memcpy(out + g_ipc_dir_len + 1, name, nl + 1);
    return 0;
}

static int ipc_shm_path(char *out, int32_t id) {
    char name[24];
    name[0] = 's';
    fmt_u64(name + 1, (uint32_t)id);
    return ipc_path(out, name);
}

static void ipc_unlock(int lock_fd) {
    sc1(__NR_close, lock_fd);
    __atomic_store_n(&g_ipc_owner, 0, __ATOMIC_RELEASE);
}

static int ipc_map_state(char *pbuf, int create) {
    if (ipc_path(pbuf, "state") < 0) return -ENAMETOOLONG;
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)pbuf,
                      (create ? (O_CREAT | O_RDWR) : O_RDWR) | O_CLOEXEC, 0600);
    if (fd < 0) return fd;
    size_t need = page_up(sizeof(struct ipc_state));
    struct stat st;
    int reset = 0;
    if (sc2(__NR_fstat, fd, (long)&st) != 0) {
        sc1(__NR_close, fd);
        return -EIO;
    }
    if (st.st_size < 0 || (size_t)st.st_size < need) {
        if (!create) {
            sc1(__NR_close, fd);
            return -ENOENT;
        }
        if (sc2(__NR_ftruncate, fd, (long)need) < 0) {
            sc1(__NR_close, fd);
            return -EIO;
        }
        reset = 1;
    }
    long m = sc6(__NR_mmap, 0, (long)need, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    sc1(__NR_close, fd);
    if (m < 0 && m > -4096) return (int)m;
    struct ipc_state *s = (struct ipc_state *)m;
    if (reset || s->magic != IPC_MAGIC || s->version != IPC_VERSION) {
        memset(s, 0, sizeof(*s));
        s->magic = IPC_MAGIC;
        s->version = IPC_VERSION;
        s->next_gen = 1;
    }
    __atomic_store_n(&g_ipc_state, s, __ATOMIC_RELEASE);
    return 0;
}

/* Uses fcntl F_SETLKW (not inherited across fork, released on SIGKILL) plus g_ipc_owner for intra-process exclusion. */
static int ipc_lock(char *pbuf, int create) {
    if (g_ipc_dir_len == 0) return -ENOSYS;
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    uint64_t self = ((uint64_t)pid << 32) | tid;
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_ipc_owner, __ATOMIC_ACQUIRE);
        if (cur == 0 || (uint32_t)(cur >> 32) != pid) {
            if (__atomic_compare_exchange_n(&g_ipc_owner, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) break;
        }
        cpu_relax();
    }
    if (ipc_path(pbuf, "lock") < 0) {
        __atomic_store_n(&g_ipc_owner, 0, __ATOMIC_RELEASE);
        return -ENAMETOOLONG;
    }
    if (create) (void)sc3(__NR_mkdirat, AT_FDCWD, (long)g_ipc_dir, 0700);
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)pbuf,
                      (create ? (O_CREAT | O_RDWR) : O_RDWR) | O_CLOEXEC, 0600);
    if (fd < 0) {
        __atomic_store_n(&g_ipc_owner, 0, __ATOMIC_RELEASE);
        return fd;
    }
    struct flock fl;
    memset(&fl, 0, sizeof(fl));
    fl.l_type = F_WRLCK;
    fl.l_whence = SEEK_SET;
    long r;
    do {
        r = sc3(__NR_fcntl, fd, F_SETLKW, (long)&fl);
    } while (r == -EINTR);
    if (r < 0) {
        ipc_unlock(fd);
        return (int)r;
    }
    if (!__atomic_load_n(&g_ipc_state, __ATOMIC_ACQUIRE)) {
        int mrc = ipc_map_state(pbuf, create);
        if (mrc < 0) {
            ipc_unlock(fd);
            return mrc;
        }
    }
    return fd;
}

static uint32_t ipc_next_gen(struct ipc_state *st) {
    uint32_t g = st->next_gen + 1U;
    if (g == 0 || g > IPC_MAX_GEN) g = 1U;
    st->next_gen = g;
    return g;
}

static int32_t ipc_make_id(uint32_t gen, int idx) {
    return (int32_t)((gen << IPC_ID_SHIFT) | ((uint32_t)idx & IPC_ID_SLOT_MASK));
}

static int ipc_id_slot(int32_t id) {
    return (int)((uint32_t)id & IPC_ID_SLOT_MASK);
}

static uint32_t ipc_id_gen(int32_t id) {
    return (uint32_t)id >> IPC_ID_SHIFT;
}

static int pid_is_dead(int32_t pid, int32_t self_pid) {
    if (pid <= 0) return 1;
    if (pid == self_pid) return 0;
    if (sc2(__NR_kill, pid, 0) == -ESRCH) return 1;
    char sp[40];
    memcpy(sp, "/proc/", 6);
    size_t n = 6 + fmt_u64(sp + 6, (uint32_t)pid);
    memcpy(sp + n, "/stat", 6);
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)sp, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return fd == -ENOENT;
    char buf[256];
    long r = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    sc1(__NR_close, fd);
    if (r <= 0) return r == 0;
    for (long i = r - 1; i >= 0; i--) {
        if (buf[i] == ')') return i + 2 < r && (buf[i + 2] == 'Z' || buf[i + 2] == 'X');
    }
    return 0;
}

static int ipc_pid_alive(int32_t pid, int32_t self_pid) {
    return !pid_is_dead(pid, self_pid);
}

static struct ipc_shm *shm_lookup(struct ipc_state *st, int32_t id, int *out_idx) {
    if (id < 0) return NULL;
    int idx = ipc_id_slot(id);
    uint32_t gen = ipc_id_gen(id);
    if (idx >= IPC_MAX_SHM || gen == 0) return NULL;
    struct ipc_shm *s = &st->shm[idx];
    if (s->in_use == 0 || s->gen != gen) return NULL;
    if (out_idx) *out_idx = idx;
    return s;
}

static uint32_t shm_prune_and_count(struct ipc_shm *s, int32_t self_pid) {
    uint32_t total = s->extra_att;
    for (int i = 0; i < IPC_MAX_SHM_ATT; i++) {
        if (s->att[i].pid <= 0 || s->att[i].cnt == 0) continue;
        if (pid_is_dead(s->att[i].pid, self_pid)) {
            s->att[i].pid = 0;
            s->att[i].cnt = 0;
        } else {
            total += s->att[i].cnt;
        }
    }
    return total;
}

static void shm_maybe_reap(struct ipc_shm *s, int idx, int32_t self_pid, char *pbuf) {
    if (s->in_use == 2 && shm_prune_and_count(s, self_pid) == 0) {
        if (ipc_shm_path(pbuf, ipc_make_id(s->gen, idx)) == 0) {
            (void)sc3(__NR_unlinkat, AT_FDCWD, (long)pbuf, 0);
        }
        s->in_use = 0;
    }
}

static void ipc_fill_perm(struct ipc64_perm *p, int32_t key, uint32_t uid, uint32_t gid,
                          uint32_t cuid, uint32_t cgid, uint16_t mode, uint32_t gen) {
    memset(p, 0, sizeof(*p));
    p->key = key;
    p->uid = uid;
    p->gid = gid;
    p->cuid = cuid;
    p->cgid = cgid;
    p->mode = mode;
    p->seq = (unsigned short)(gen & 0xffffU);
}

static long __attribute__((noinline)) handle_shmget(int32_t key, size_t size, int flg, char *pbuf) {
    int want_create = (key == IPC_PRIVATE) || ((flg & IPC_CREAT) != 0);
    int lfd = ipc_lock(pbuf, want_create);
    if (lfd < 0) return lfd == -ENOENT ? -ENOENT : lfd;
    struct ipc_state *st = g_ipc_state;
    int32_t pid = (int32_t)sc0(__NR_getpid);
    long ret = -ENOENT;

    for (int i = 0; i < IPC_MAX_SHM; i++) shm_maybe_reap(&st->shm[i], i, pid, pbuf);

    if (key != IPC_PRIVATE) {
        for (int i = 0; i < IPC_MAX_SHM; i++) {
            struct ipc_shm *s = &st->shm[i];
            if (s->in_use == 1 && s->key == key) {
                if ((flg & (IPC_CREAT | IPC_EXCL)) == (IPC_CREAT | IPC_EXCL)) ret = -EEXIST;
                else if (size > s->size) ret = -EINVAL;
                else ret = ipc_make_id(s->gen, i);
                ipc_unlock(lfd);
                return ret;
            }
        }
        if (!(flg & IPC_CREAT)) { ipc_unlock(lfd); return -ENOENT; }
    }

    if (size == 0 || size > IPC_MAX_SHM_SIZE) { ipc_unlock(lfd); return -EINVAL; }
    int slot = -1;
    for (int i = 0; i < IPC_MAX_SHM; i++) {
        if (st->shm[i].in_use == 0) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        int32_t alive_cache[64];
        int nalive = 0;
        alive_cache[nalive++] = pid;
        for (int i = 0; i < IPC_MAX_SHM; i++) {
            struct ipc_shm *s = &st->shm[i];
            /* Conservative orphan reclamation: only when table is full, IPC_PRIVATE with dead creator and zero live attaches */
            if (s->in_use == 1 && s->key == IPC_PRIVATE && s->cpid > 0) {
                int known_alive = 0;
                for (int c = 0; c < nalive; c++) {
                    if (alive_cache[c] == s->cpid) { known_alive = 1; break; }
                }
                if (known_alive) continue;
                if (ipc_pid_alive(s->cpid, pid)) {
                    if (nalive < 64) alive_cache[nalive++] = s->cpid;
                } else if (shm_prune_and_count(s, pid) == 0) {
                    if (ipc_shm_path(pbuf, ipc_make_id(s->gen, i)) == 0) {
                        (void)sc3(__NR_unlinkat, AT_FDCWD, (long)pbuf, 0);
                    }
                    s->in_use = 0;
                    if (slot < 0) slot = i;
                }
            }
        }
    }
    if (slot < 0) { ipc_unlock(lfd); return -ENOSPC; }

    uint32_t gen = ipc_next_gen(st);
    int32_t id = ipc_make_id(gen, slot);
    if (ipc_shm_path(pbuf, id) < 0) { ipc_unlock(lfd); return -ENAMETOOLONG; }
    (void)sc3(__NR_unlinkat, AT_FDCWD, (long)pbuf, 0);
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)pbuf, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    if (fd < 0) { ipc_unlock(lfd); return fd; }
    long tr = sc2(__NR_ftruncate, fd, (long)page_up(size));
    sc1(__NR_close, fd);
    if (tr < 0) {
        (void)sc3(__NR_unlinkat, AT_FDCWD, (long)pbuf, 0);
        ipc_unlock(lfd);
        return tr;
    }

    struct ipc_shm *s = &st->shm[slot];
    memset(s, 0, sizeof(*s));
    s->in_use = 1;
    s->gen = gen;
    s->key = key;
    s->mode = (uint16_t)(flg & 0777);
    s->uid = s->cuid = ipc_cur_uid();
    s->gid = s->cgid = ipc_cur_gid();
    s->size = (uint64_t)size;
    s->ctime = ipc_now_sec();
    s->cpid = pid;
    ipc_unlock(lfd);
    return id;
}

static long __attribute__((noinline)) handle_shmat(int32_t id, uintptr_t req, int flg, char *pbuf) {
    if ((flg & SHM_REMAP) && req == 0) return -EINVAL;
    if (req != 0 && (req & (g_page_size - 1UL)) != 0) {
        if (flg & SHM_RND) req = page_down(req);
        else return -EINVAL;
    }
    int lfd = ipc_lock(pbuf, 0);
    if (lfd < 0) return lfd == -ENOENT ? -EINVAL : lfd;
    struct ipc_state *st = g_ipc_state;
    int32_t pid = (int32_t)sc0(__NR_getpid);
    int idx = -1;
    struct ipc_shm *s = shm_lookup(st, id, &idx);
    if (!s) { ipc_unlock(lfd); return -EINVAL; }
    shm_maybe_reap(s, idx, pid, pbuf);
    if (s->in_use == 0) { ipc_unlock(lfd); return -EIDRM; }

    int mslot = -1;
    for (int i = 0; i < IPC_MAX_LOCAL_MAPS; i++) {
        if (g_shm_maps[i].len == 0) { mslot = i; break; }
    }
    if (mslot < 0) { ipc_unlock(lfd); return -ENOMEM; }

    if (ipc_shm_path(pbuf, id) < 0) { ipc_unlock(lfd); return -ENAMETOOLONG; }
    int ro = (flg & SHM_RDONLY) != 0;
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)pbuf, (ro ? O_RDONLY : O_RDWR) | O_CLOEXEC, 0);
    if (fd < 0) { ipc_unlock(lfd); return fd == -ENOENT ? -EIDRM : fd; }

    size_t mlen = page_up((size_t)s->size);
    int prot = ro ? PROT_READ : (PROT_READ | PROT_WRITE);
    if (flg & SHM_EXEC) prot |= PROT_EXEC;
    int mflags = MAP_SHARED | ((flg & SHM_REMAP) ? MAP_FIXED : 0);
    long addr = sc6(__NR_mmap, (long)req, (long)mlen, prot, mflags, fd, 0);
    sc1(__NR_close, fd);
    if (addr < 0 && addr > -4096) { ipc_unlock(lfd); return addr; }

    g_shm_maps[mslot].addr = (uintptr_t)addr;
    g_shm_maps[mslot].len = mlen;
    g_shm_maps[mslot].id = id;

    int free_a = -1, found_a = -1;
    for (int i = 0; i < IPC_MAX_SHM_ATT; i++) {
        if (s->att[i].pid == pid && s->att[i].cnt > 0) { found_a = i; break; }
        if (s->att[i].cnt == 0 && free_a < 0) free_a = i;
    }
    if (found_a >= 0) {
        s->att[found_a].cnt++;
    } else {
        if (free_a < 0) {
            (void)shm_prune_and_count(s, pid);
            for (int i = 0; i < IPC_MAX_SHM_ATT; i++) {
                if (s->att[i].cnt == 0) { free_a = i; break; }
            }
        }
        if (free_a >= 0) { s->att[free_a].pid = pid; s->att[free_a].cnt = 1; }
        else s->extra_att++;
    }
    s->atime = ipc_now_sec();
    s->lpid = pid;
    ipc_unlock(lfd);
    return addr;
}

static long __attribute__((noinline)) handle_shmdt(uintptr_t addr, char *pbuf) {
    if (addr == 0 || !__atomic_load_n(&g_ipc_state, __ATOMIC_ACQUIRE)) return -EINVAL;
    int lfd = ipc_lock(pbuf, 0);
    if (lfd < 0) return -EINVAL;
    int mslot = -1;
    for (int i = 0; i < IPC_MAX_LOCAL_MAPS; i++) {
        if (g_shm_maps[i].len != 0 && g_shm_maps[i].addr == addr) { mslot = i; break; }
    }
    if (mslot < 0) { ipc_unlock(lfd); return -EINVAL; }
    size_t mlen = g_shm_maps[mslot].len;
    int32_t id = g_shm_maps[mslot].id;
    g_shm_maps[mslot].addr = 0;
    g_shm_maps[mslot].len = 0;
    g_shm_maps[mslot].id = 0;
    (void)sc2(__NR_munmap, (long)addr, (long)mlen);

    int32_t pid = (int32_t)sc0(__NR_getpid);
    int idx = -1;
    struct ipc_shm *s = shm_lookup(g_ipc_state, id, &idx);
    if (s) {
        int dec = 0;
        for (int i = 0; i < IPC_MAX_SHM_ATT; i++) {
            if (s->att[i].pid == pid && s->att[i].cnt > 0) {
                if (--s->att[i].cnt == 0) s->att[i].pid = 0;
                dec = 1;
                break;
            }
        }
        if (!dec && s->extra_att > 0) s->extra_att--;
        s->dtime = ipc_now_sec();
        s->lpid = pid;
        shm_maybe_reap(s, idx, pid, pbuf);
    }
    ipc_unlock(lfd);
    return 0;
}

static long __attribute__((noinline)) handle_shmctl(int32_t id, int cmd, void *buf, char *pbuf) {
    cmd &= ~IPC_64;
    int is_info = (cmd == IPC_INFO || cmd == SHM_INFO);
    int lfd = ipc_lock(pbuf, is_info);
    if (lfd < 0) return lfd == -ENOENT ? -EINVAL : lfd;
    struct ipc_state *st = g_ipc_state;
    int32_t pid = (int32_t)sc0(__NR_getpid);
    long ret = -EINVAL;

    if (cmd == IPC_INFO) {
        if (!buf) { ipc_unlock(lfd); return -EFAULT; }
        struct shminfo64 info;
        memset(&info, 0, sizeof(info));
        info.shmmax = IPC_MAX_SHM_SIZE;
        info.shmmin = 1;
        info.shmmni = IPC_MAX_SHM;
        info.shmseg = IPC_MAX_LOCAL_MAPS;
        info.shmall = (IPC_MAX_SHM_SIZE / g_page_size) * 4UL;
        memcpy(buf, &info, sizeof(info));
        int hi = 0;
        for (int i = 0; i < IPC_MAX_SHM; i++) if (st->shm[i].in_use) hi = i;
        ipc_unlock(lfd);
        return hi;
    }
    if (cmd == SHM_INFO) {
        if (!buf) { ipc_unlock(lfd); return -EFAULT; }
        struct shm_info info;
        memset(&info, 0, sizeof(info));
        int hi = 0;
        for (int i = 0; i < IPC_MAX_SHM; i++) {
            shm_maybe_reap(&st->shm[i], i, pid, pbuf);
            if (st->shm[i].in_use) {
                info.used_ids++;
                info.shm_tot += page_up((size_t)st->shm[i].size) / g_page_size;
                info.shm_rss += page_up((size_t)st->shm[i].size) / g_page_size;
                hi = i;
            }
        }
        memcpy(buf, &info, sizeof(info));
        ipc_unlock(lfd);
        return hi;
    }

    int idx = -1;
    struct ipc_shm *s = NULL;
    if (cmd == SHM_STAT || cmd == SHM_STAT_ANY) {
        if (id >= 0 && id < IPC_MAX_SHM && st->shm[id].in_use != 0) {
            idx = id;
            s = &st->shm[id];
        }
    } else {
        s = shm_lookup(st, id, &idx);
    }
    if (!s) { ipc_unlock(lfd); return -EINVAL; }
    if (cmd != IPC_RMID) {
        shm_maybe_reap(s, idx, pid, pbuf);
        if (s->in_use == 0) { ipc_unlock(lfd); return -EINVAL; }
    }

    if (cmd == IPC_RMID) {
        s->in_use = 2;
        s->ctime = ipc_now_sec();
        shm_maybe_reap(s, idx, pid, pbuf);
        ret = 0;
    } else if (cmd == IPC_STAT || cmd == SHM_STAT || cmd == SHM_STAT_ANY) {
        if (!buf) ret = -EFAULT;
        else {
            struct shmid64_ds ds;
            memset(&ds, 0, sizeof(ds));
            uint16_t mode = s->mode | (s->in_use == 2 ? (uint16_t)SHM_DEST : 0);
            ipc_fill_perm(&ds.shm_perm, s->key, s->uid, s->gid, s->cuid, s->cgid, mode, s->gen);
            ds.shm_segsz = (size_t)s->size;
            ds.shm_atime = (long)s->atime;
            ds.shm_dtime = (long)s->dtime;
            ds.shm_ctime = (long)s->ctime;
            ds.shm_cpid = s->cpid;
            ds.shm_lpid = s->lpid;
            ds.shm_nattch = shm_prune_and_count(s, pid);
            memcpy(buf, &ds, sizeof(ds));
            ret = (cmd == IPC_STAT) ? 0 : ipc_make_id(s->gen, idx);
        }
    } else if (cmd == IPC_SET) {
        if (!buf) ret = -EFAULT;
        else {
            struct shmid64_ds ds;
            memcpy(&ds, buf, sizeof(ds));
            s->uid = ds.shm_perm.uid;
            s->gid = ds.shm_perm.gid;
            s->mode = (uint16_t)(ds.shm_perm.mode & 0777);
            s->ctime = ipc_now_sec();
            ret = 0;
        }
    } else if (cmd == SHM_LOCK || cmd == SHM_UNLOCK) {
        ret = 0;
    }
    ipc_unlock(lfd);
    return ret;
}

static struct ipc_sem *sem_lookup(struct ipc_state *st, int32_t id, int *out_idx) {
    if (id < 0) return NULL;
    int idx = ipc_id_slot(id);
    uint32_t gen = ipc_id_gen(id);
    if (idx >= IPC_MAX_SEM || gen == 0) return NULL;
    struct ipc_sem *s = &st->sem[idx];
    if (s->in_use == 0 || s->gen != gen) return NULL;
    if (out_idx) *out_idx = idx;
    return s;
}

static int sem_prune_undo(struct ipc_sem *s, int32_t self_pid) {
    int changed = 0;
    for (int i = 0; i < IPC_MAX_UNDO; i++) {
        int32_t upid = s->undo[i].pid;
        if (upid <= 0) continue;
        if (pid_is_dead(upid, self_pid)) {
            int n = s->undo[i].sem_num;
            if (n >= 0 && n < (int)s->nsems) {
                int32_t nv = (int32_t)s->val[n] + (int32_t)s->undo[i].adj;
                if (nv < 0) nv = 0;
                if (nv > SEMVMX) nv = SEMVMX;
                if ((uint16_t)nv != s->val[n]) {
                    s->val[n] = (uint16_t)nv;
                    changed = 1;
                }
            }
            s->undo[i].pid = 0;
            s->undo[i].sem_num = 0;
            s->undo[i].adj = 0;
        }
    }
    if (changed) __atomic_add_fetch(&s->seq, 1U, __ATOMIC_RELEASE);
    return changed;
}

static long __attribute__((noinline)) handle_semget(int32_t key, int nsems, int flg, char *pbuf) {
    if (nsems < 0 || nsems > IPC_MAX_NSEMS) return -EINVAL;
    int want_create = (key == IPC_PRIVATE) || ((flg & IPC_CREAT) != 0);
    int lfd = ipc_lock(pbuf, want_create);
    if (lfd < 0) return lfd == -ENOENT ? -ENOENT : lfd;
    struct ipc_state *st = g_ipc_state;

    if (key != IPC_PRIVATE) {
        for (int i = 0; i < IPC_MAX_SEM; i++) {
            struct ipc_sem *s = &st->sem[i];
            if (s->in_use && s->key == key) {
                long ret;
                if ((flg & (IPC_CREAT | IPC_EXCL)) == (IPC_CREAT | IPC_EXCL)) ret = -EEXIST;
                else if (nsems > (int)s->nsems) ret = -EINVAL;
                else ret = ipc_make_id(s->gen, i);
                ipc_unlock(lfd);
                return ret;
            }
        }
        if (!(flg & IPC_CREAT)) { ipc_unlock(lfd); return -ENOENT; }
    }

    if (nsems <= 0) { ipc_unlock(lfd); return -EINVAL; }
    int slot = -1;
    for (int i = 0; i < IPC_MAX_SEM; i++) {
        if (!st->sem[i].in_use) { slot = i; break; }
    }
    if (slot < 0) { ipc_unlock(lfd); return -ENOSPC; }

    struct ipc_sem *s = &st->sem[slot];
    uint32_t next_seq = __atomic_load_n(&s->seq, __ATOMIC_RELAXED) + 1U;
    memset(s, 0, sizeof(*s));
    s->in_use = 1;
    s->gen = ipc_next_gen(st);
    __atomic_store_n(&s->seq, next_seq, __ATOMIC_RELEASE);
    s->key = key;
    s->nsems = (uint16_t)nsems;
    s->mode = (uint16_t)(flg & 0777);
    s->uid = s->cuid = ipc_cur_uid();
    s->gid = s->cgid = ipc_cur_gid();
    s->ctime = ipc_now_sec();
    int32_t id = ipc_make_id(s->gen, slot);
    ipc_unlock(lfd);
    return id;
}

static long __attribute__((noinline)) handle_semctl(int32_t id, int semnum, int cmd, unsigned long arg, char *pbuf) {
    cmd &= ~IPC_64;
    int is_info = (cmd == IPC_INFO || cmd == SEM_INFO);
    int lfd = ipc_lock(pbuf, is_info);
    if (lfd < 0) return lfd == -ENOENT ? -EINVAL : lfd;
    struct ipc_state *st = g_ipc_state;
    int32_t pid = (int32_t)sc0(__NR_getpid);
    uint32_t *wake = NULL;
    long ret = -EINVAL;

    if (is_info) {
        if (!arg) { ipc_unlock(lfd); return -EFAULT; }
        struct seminfo info;
        memset(&info, 0, sizeof(info));
        info.semmni = IPC_MAX_SEM;
        info.semmsl = IPC_MAX_NSEMS;
        info.semmns = IPC_MAX_SEM * IPC_MAX_NSEMS;
        info.semopm = IPC_MAX_SEMOPS;
        info.semvmx = SEMVMX;
        info.semaem = (cmd == SEM_INFO) ? 0 : SEMAEM;
        info.semmnu = IPC_MAX_SEM * IPC_MAX_UNDO;
        info.semume = IPC_MAX_UNDO;
        int hi = 0;
        for (int i = 0; i < IPC_MAX_SEM; i++) {
            if (st->sem[i].in_use) {
                info.semusz++;
                if (cmd == SEM_INFO) info.semaem += st->sem[i].nsems;
                hi = i;
            }
        }
        memcpy((void *)arg, &info, sizeof(info));
        ipc_unlock(lfd);
        return hi;
    }

    int idx = -1;
    struct ipc_sem *s = NULL;
    if (cmd == SEM_STAT || cmd == SEM_STAT_ANY) {
        if (id >= 0 && id < IPC_MAX_SEM && st->sem[id].in_use) {
            idx = id;
            s = &st->sem[id];
        }
    } else {
        s = sem_lookup(st, id, &idx);
    }
    if (!s) { ipc_unlock(lfd); return -EINVAL; }

    if (sem_prune_undo(s, pid)) wake = &s->seq;

    if (cmd == IPC_RMID) {
        s->in_use = 0;
        s->gen++;
        __atomic_add_fetch(&s->seq, 1U, __ATOMIC_RELEASE);
        wake = &s->seq;
        ret = 0;
    } else if (cmd == IPC_STAT || cmd == SEM_STAT || cmd == SEM_STAT_ANY) {
        if (!arg) ret = -EFAULT;
        else {
            struct semid64_ds ds;
            memset(&ds, 0, sizeof(ds));
            ipc_fill_perm(&ds.sem_perm, s->key, s->uid, s->gid, s->cuid, s->cgid, s->mode, s->gen);
            ds.sem_otime = (long)s->otime;
            ds.sem_ctime = (long)s->ctime;
            ds.sem_nsems = s->nsems;
            memcpy((void *)arg, &ds, sizeof(ds));
            ret = (cmd == IPC_STAT) ? 0 : ipc_make_id(s->gen, idx);
        }
    } else if (cmd == IPC_SET) {
        if (!arg) ret = -EFAULT;
        else {
            struct semid64_ds ds;
            memcpy(&ds, (const void *)arg, sizeof(ds));
            s->uid = ds.sem_perm.uid;
            s->gid = ds.sem_perm.gid;
            s->mode = (uint16_t)(ds.sem_perm.mode & 0777);
            s->ctime = ipc_now_sec();
            ret = 0;
        }
    } else if (cmd == GETALL) {
        if (!arg) ret = -EFAULT;
        else {
            memcpy((void *)arg, s->val, (size_t)s->nsems * sizeof(uint16_t));
            ret = 0;
        }
    } else if (cmd == SETALL) {
        if (!arg) ret = -EFAULT;
        else {
            uint16_t tmp[IPC_MAX_NSEMS];
            memcpy(tmp, (const void *)arg, (size_t)s->nsems * sizeof(uint16_t));
            int ok = 1;
            for (uint16_t i = 0; i < s->nsems; i++) {
                if (tmp[i] > SEMVMX) { ok = 0; break; }
            }
            if (!ok) {
                ret = -ERANGE;
            } else {
                memcpy(s->val, tmp, (size_t)s->nsems * sizeof(uint16_t));
                for (uint16_t i = 0; i < s->nsems; i++) s->pid[i] = pid;
                memset(s->undo, 0, sizeof(s->undo));
                s->ctime = ipc_now_sec();
                __atomic_add_fetch(&s->seq, 1U, __ATOMIC_RELEASE);
                wake = &s->seq;
                ret = 0;
            }
        }
    } else if (semnum >= 0 && semnum < (int)s->nsems) {
        if (cmd == GETVAL) ret = s->val[semnum];
        else if (cmd == GETPID) ret = s->pid[semnum];
        else if (cmd == GETNCNT) ret = s->ncnt[semnum];
        else if (cmd == GETZCNT) ret = s->zcnt[semnum];
        else if (cmd == SETVAL) {
            int v = (int)arg;
            if (v < 0 || v > SEMVMX) {
                ret = -ERANGE;
            } else {
                s->val[semnum] = (uint16_t)v;
                s->pid[semnum] = pid;
                for (int i = 0; i < IPC_MAX_UNDO; i++) {
                    if (s->undo[i].pid > 0 && s->undo[i].sem_num == semnum) s->undo[i].pid = 0;
                }
                s->ctime = ipc_now_sec();
                __atomic_add_fetch(&s->seq, 1U, __ATOMIC_RELEASE);
                wake = &s->seq;
                ret = 0;
            }
        }
    }
    ipc_unlock(lfd);
    if (wake) (void)sc6(__NR_futex, (long)wake, FUTEX_WAKE, 0x7fffffff, 0, 0, 0);
    return ret;
}

static int __attribute__((noinline)) ipc_lock_stack(int create) {
    char tmp_pbuf[PATH_MAX_LEN];
    return ipc_lock(tmp_pbuf, create);
}

static long __attribute__((noinline)) handle_semtimedop(int32_t id, const struct sembuf *uops,
                                                        size_t nsops, const struct k_timespec *uto,
                                                        char *pbuf, int *slot_idx) {
    if (nsops == 0) return -EINVAL;
    if (nsops > IPC_MAX_SEMOPS) return -E2BIG;
    if (!uops) return -EFAULT;
    struct sembuf ops[IPC_MAX_SEMOPS];
    memcpy(ops, uops, nsops * sizeof(struct sembuf));

    int has_dl = 0;
    uint64_t dl_ns = 0;
    if (uto) {
        struct k_timespec to;
        memcpy(&to, uto, sizeof(to));
        if (to.tv_sec < 0 || to.tv_nsec < 0 || to.tv_nsec >= 1000000000L) return -EINVAL;
        if (to.tv_sec < 86400L * 365 * 100) {
            has_dl = 1;
            dl_ns = ipc_now_mono_ns() + (uint64_t)to.tv_sec * 1000000000ULL + (uint64_t)to.tv_nsec;
        }
    }

    int32_t pid = (int32_t)sc0(__NR_getpid);
    int first = 1;
    int wait_idx = -1, wait_num = 0, wait_neg = 0;
    uint32_t wait_gen = 0;

    for (;;) {
        if (!pbuf && slot_idx) {
            int ns = scratch_acquire();
            if (ns >= 0) {
                *slot_idx = ns;
                pbuf = g_scratch_pool[ns].p1;
            }
        }
        int lfd = pbuf ? ipc_lock(pbuf, 0) : ipc_lock_stack(0);
        if (lfd < 0) return first ? -EINVAL : -EIDRM;
        struct ipc_state *st = g_ipc_state;
        if (wait_idx >= 0) {
            struct ipc_sem *ws = &st->sem[wait_idx];
            if (ws->in_use && ws->gen == wait_gen) {
                if (wait_neg && ws->ncnt[wait_num] > 0) ws->ncnt[wait_num]--;
                if (!wait_neg && ws->zcnt[wait_num] > 0) ws->zcnt[wait_num]--;
            }
            wait_idx = -1;
        }

        int idx = -1;
        struct ipc_sem *s = sem_lookup(st, id, &idx);
        if (!s) {
            ipc_unlock(lfd);
            return first ? -EINVAL : -EIDRM;
        }
        first = 0;

        int need_wake = sem_prune_undo(s, pid);
        int32_t tmp[IPC_MAX_NSEMS];
        int32_t udelta[IPC_MAX_NSEMS];
        uint8_t touched[IPC_MAX_NSEMS];
        for (uint16_t i = 0; i < s->nsems; i++) {
            tmp[i] = s->val[i];
            udelta[i] = 0;
            touched[i] = 0;
        }

        long err = 0;
        for (size_t i = 0; i < nsops; i++) {
            if (ops[i].sem_num >= s->nsems) { err = -EFBIG; break; }
        }
        int block = 0, blk_num = 0, blk_neg = 0, has_undo = 0;
        for (size_t i = 0; err == 0 && i < nsops; i++) {
            uint16_t n = ops[i].sem_num;
            int32_t op = ops[i].sem_op;
            if (op < 0) {
                if (tmp[n] + op < 0) {
                    if (ops[i].sem_flg & IPC_NOWAIT) err = -EAGAIN;
                    else { block = 1; blk_num = n; blk_neg = 1; }
                    break;
                }
                tmp[n] += op;
                touched[n] = 1;
            } else if (op == 0) {
                if (tmp[n] != 0) {
                    if (ops[i].sem_flg & IPC_NOWAIT) err = -EAGAIN;
                    else { block = 1; blk_num = n; blk_neg = 0; }
                    break;
                }
            } else {
                if (tmp[n] + op > SEMVMX) { err = -ERANGE; break; }
                tmp[n] += op;
                touched[n] = 1;
            }
            if ((ops[i].sem_flg & SEM_UNDO) && op != 0) {
                udelta[n] -= op;
                has_undo = 1;
            }
        }

        if (err == 0 && !block && has_undo) {
            int need_slots = 0, free_slots = 0;
            for (int i = 0; i < IPC_MAX_UNDO; i++) if (s->undo[i].pid <= 0) free_slots++;
            for (uint16_t n = 0; n < s->nsems; n++) {
                if (udelta[n] == 0) continue;
                int32_t cur_adj = 0;
                int found = 0;
                for (int i = 0; i < IPC_MAX_UNDO; i++) {
                    if (s->undo[i].pid == pid && s->undo[i].sem_num == (int16_t)n) {
                        cur_adj = s->undo[i].adj;
                        found = 1;
                        break;
                    }
                }
                int32_t na = cur_adj + udelta[n];
                if (na < -SEMVMX || na > SEMVMX) { err = -ERANGE; break; }
                if (!found && na != 0) need_slots++;
            }
            if (err == 0 && need_slots > free_slots) err = -ENOSPC;
        }

        uint32_t *seqp = &s->seq;
        if (err == 0 && !block) {
            if (has_undo) {
                for (uint16_t n = 0; n < s->nsems; n++) {
                    if (udelta[n] == 0) continue;
                    int pos = -1, free_p = -1;
                    for (int i = 0; i < IPC_MAX_UNDO; i++) {
                        if (s->undo[i].pid == pid && s->undo[i].sem_num == (int16_t)n) { pos = i; break; }
                        if (s->undo[i].pid <= 0 && free_p < 0) free_p = i;
                    }
                    int32_t na = (pos >= 0 ? s->undo[pos].adj : 0) + udelta[n];
                    if (na == 0) {
                        if (pos >= 0) s->undo[pos].pid = 0;
                    } else {
                        int dst = pos >= 0 ? pos : free_p;
                        s->undo[dst].pid = pid;
                        s->undo[dst].sem_num = (int16_t)n;
                        s->undo[dst].adj = (int16_t)na;
                    }
                }
            }
            int changed = 0;
            for (uint16_t n = 0; n < s->nsems; n++) {
                if (touched[n]) {
                    if ((uint16_t)tmp[n] != s->val[n]) changed = 1;
                    s->val[n] = (uint16_t)tmp[n];
                    s->pid[n] = pid;
                }
            }
            s->otime = ipc_now_sec();
            if (changed) {
                __atomic_add_fetch(seqp, 1U, __ATOMIC_RELEASE);
                need_wake = 1;
            }
            ipc_unlock(lfd);
            if (need_wake) (void)sc6(__NR_futex, (long)seqp, FUTEX_WAKE, 0x7fffffff, 0, 0, 0);
            return 0;
        }

        if (err != 0) {
            ipc_unlock(lfd);
            if (need_wake) (void)sc6(__NR_futex, (long)seqp, FUTEX_WAKE, 0x7fffffff, 0, 0, 0);
            return err;
        }

        /* Cap each futex sleep to 100 ms so a SIGKILLed holder's SEM_UNDO is pruned promptly */
        uint64_t slice_ns = 100000000ULL;
        if (has_dl) {
            uint64_t now_ns = ipc_now_mono_ns();
            if (now_ns >= dl_ns) {
                ipc_unlock(lfd);
                if (need_wake) (void)sc6(__NR_futex, (long)seqp, FUTEX_WAKE, 0x7fffffff, 0, 0, 0);
                return -EAGAIN;
            }
            if (dl_ns - now_ns < slice_ns) slice_ns = dl_ns - now_ns;
        }
        uint32_t seq = __atomic_load_n(seqp, __ATOMIC_ACQUIRE);
        if (blk_neg) s->ncnt[blk_num]++; else s->zcnt[blk_num]++;
        wait_idx = idx; wait_num = blk_num; wait_neg = blk_neg; wait_gen = s->gen;
        ipc_unlock(lfd);
        if (need_wake) (void)sc6(__NR_futex, (long)seqp, FUTEX_WAKE, 0x7fffffff, 0, 0, 0);

        if (slot_idx && *slot_idx >= 0) {
            release_slot_now(slot_idx);
            pbuf = NULL;
        }
        struct k_timespec rem = { (long)(slice_ns / 1000000000ULL), (long)(slice_ns % 1000000000ULL) };
        long fr = sc6(__NR_futex, (long)seqp, FUTEX_WAIT, (long)seq, (long)&rem, 0, 0);
        if (fr == -EINTR) {
            if (!pbuf && slot_idx) {
                int ns = scratch_acquire();
                if (ns >= 0) {
                    *slot_idx = ns;
                    pbuf = g_scratch_pool[ns].p1;
                }
            }
            int lfd2 = pbuf ? ipc_lock(pbuf, 0) : ipc_lock_stack(0);
            if (lfd2 >= 0) {
                struct ipc_sem *ws = &g_ipc_state->sem[wait_idx];
                if (ws->in_use && ws->gen == wait_gen) {
                    if (wait_neg && ws->ncnt[wait_num] > 0) ws->ncnt[wait_num]--;
                    if (!wait_neg && ws->zcnt[wait_num] > 0) ws->zcnt[wait_num]--;
                }
                ipc_unlock(lfd2);
            }
            return -EINTR;
        }
    }
}

static void __attribute__((noinline)) sysv_on_exec(void) {
    /* Detach shm accounting (unmap_guest_memory drops VMAs next); keep SEM_UNDO per POSIX execve semantics */
    if (__atomic_load_n(&g_ipc_state, __ATOMIC_ACQUIRE)) {
        char pbuf[PATH_MAX_LEN];
        int lfd = ipc_lock(pbuf, 0);
        if (lfd >= 0) {
            int32_t pid = (int32_t)sc0(__NR_getpid);
            for (int i = 0; i < IPC_MAX_SHM; i++) {
                struct ipc_shm *s = &g_ipc_state->shm[i];
                if (s->in_use == 0) continue;
                int removed = 0;
                for (int j = 0; j < IPC_MAX_SHM_ATT; j++) {
                    if (s->att[j].pid == pid && s->att[j].cnt > 0) {
                        s->att[j].pid = 0;
                        s->att[j].cnt = 0;
                        removed = 1;
                    }
                }
                if (removed) {
                    s->dtime = ipc_now_sec();
                    s->lpid = pid;
                    shm_maybe_reap(s, i, pid, pbuf);
                }
            }
            ipc_unlock(lfd);
        }
        __atomic_store_n(&g_ipc_state, NULL, __ATOMIC_RELEASE);
    }
    memset(g_shm_maps, 0, sizeof(g_shm_maps));
}

#else /* !LKERNEL_ENABLE_SYSV */

static inline int sysv_holds_lock(uint64_t self_id) { (void)self_id; return 0; }
static inline void init_ipc_dir(void) {}
static inline void sysv_on_exec(void) {}
static inline long handle_shmget(int32_t key, size_t size, int flg, char *pbuf) {
    (void)key; (void)size; (void)flg; (void)pbuf; return -ENOSYS;
}
static inline long handle_shmat(int32_t id, uintptr_t req, int flg, char *pbuf) {
    (void)id; (void)req; (void)flg; (void)pbuf; return -ENOSYS;
}
static inline long handle_shmdt(uintptr_t addr, char *pbuf) {
    (void)addr; (void)pbuf; return -ENOSYS;
}
static inline long handle_shmctl(int32_t id, int cmd, void *buf, char *pbuf) {
    (void)id; (void)cmd; (void)buf; (void)pbuf; return -ENOSYS;
}
static inline long handle_semget(int32_t key, int nsems, int flg, char *pbuf) {
    (void)key; (void)nsems; (void)flg; (void)pbuf; return -ENOSYS;
}
static inline long handle_semctl(int32_t id, int semnum, int cmd, unsigned long arg, char *pbuf) {
    (void)id; (void)semnum; (void)cmd; (void)arg; (void)pbuf; return -ENOSYS;
}
static inline long handle_semtimedop(int32_t id, const struct sembuf *uops, size_t nsops,
                                     const struct k_timespec *uto, char *pbuf, int *slot_idx) {
    (void)id; (void)uops; (void)nsops; (void)uto; (void)pbuf; (void)slot_idx; return -ENOSYS;
}

#endif /* LKERNEL_ENABLE_SYSV */
