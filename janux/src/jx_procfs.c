/* Included by janux/janux.c (Unity Build).
 * Unified streaming /proc/self/maps parser and Android SELinux /proc & /sys synthetic fallbacks.
 */

static int jx_parse_maps_line(const char *line, int truncated, struct jx_map_entry *out) {
    const char *p = line;
    uintptr_t lo = parse_hex(p, &p);
    if (*p != '-') return 0;
    uintptr_t hi = parse_hex(p + 1, &p);
    if (hi <= lo || *p != ' ') return 0;

    p++; /* perms column */
    if (!p[0] || !p[1] || !p[2] || !p[3]) return 0;
    int prot = 0;
    if (p[0] == 'r') prot |= PROT_READ;
    if (p[1] == 'w') prot |= PROT_WRITE;
    if (p[2] == 'x') prot |= PROT_EXEC;
    int is_private = (p[3] == 'p');
    p += 4;

    /* File offset (hex), then skip dev column */
    while (*p == ' ' || *p == '\t') p++;
    uint64_t file_off = (uint64_t)parse_hex(p, &p);
    while (*p == ' ' || *p == '\t') p++;
    while (*p && *p != ' ' && *p != '\t') p++;

    /* Inode column (decimal) */
    while (*p == ' ' || *p == '\t') p++;
    uint64_t inode = 0;
    while (*p >= '0' && *p <= '9') {
        inode = inode * 10ULL + (uint64_t)(*p - '0');
        p++;
    }

    /* Optional pathname column */
    while (*p == ' ' || *p == '\t') p++;

    out->lo = lo;
    out->hi = hi;
    out->file_off = file_off;
    out->inode = inode;
    out->prot = prot;
    out->is_private = is_private;
    out->truncated = truncated;
    out->pathname = p;
    return 1;
}

/*
 * Stream /proc/self/maps using caller-supplied read & line buffers (keeps SIGSYS frames small).
 * Returns 0 on EOF or callback returning 0; returns negative errno/error on open/read/parse failure
 * or when callback returns a negative status.
 */
static int __attribute__((noinline)) jx_maps_iter(char *rbuf, size_t rbuf_sz,
                                                  char *line, size_t line_sz,
                                                  jx_maps_cb_t cb, void *ctx) {
    if (!rbuf || rbuf_sz == 0 || !line || line_sz < 2 || !cb) return -EINVAL;
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return fd;

    size_t lpos = 0;
    int trunc = 0;
    int status = 0;

    for (;;) {
        long n = sc3(__NR_read, fd, (long)rbuf, (long)rbuf_sz);
        if (n < 0) {
            if (n == -EINTR) continue;
            status = (int)n;
            break;
        }
        if (n == 0) {
            if (lpos > 0) {
                line[lpos] = '\0';
                struct jx_map_entry ent;
                if (!jx_parse_maps_line(line, trunc, &ent)) {
                    status = -EIO;
                } else {
                    int cr = cb(&ent, ctx);
                    if (cr < 0) status = cr;
                }
            }
            break;
        }
        int stop = 0;
        for (long i = 0; i < n; i++) {
            char c = rbuf[i];
            if (c == '\n') {
                line[lpos] = '\0';
                struct jx_map_entry ent;
                if (!jx_parse_maps_line(line, trunc, &ent)) {
                    status = -EIO;
                    stop = 1;
                    break;
                }
                int cr = cb(&ent, ctx);
                lpos = 0;
                trunc = 0;
                if (cr <= 0) {
                    if (cr < 0) status = cr;
                    stop = 1;
                    break;
                }
            } else if (!trunc) {
                if (lpos + 1 < line_sz) line[lpos++] = c;
                else trunc = 1;
            }
        }
        if (stop) break;
    }

    (void)sc1(__NR_close, fd);
    return status;
}

struct proc_buf {
    int fd;
    char b[512];
    int n;
};

static void pb_flush(struct proc_buf *p) {
    if (p->n > 0) {
        (void)sc3(__NR_write, p->fd, (long)p->b, p->n);
        p->n = 0;
    }
}

static void pb_str(struct proc_buf *p, const char *s) {
    while (*s) {
        if (p->n == (int)sizeof(p->b)) pb_flush(p);
        p->b[p->n++] = *s++;
    }
}

static void __attribute__((noinline)) pb_u64(struct proc_buf *p, unsigned long long v) {
    char d[24];
    fmt_u64(d, (uint64_t)v);
    pb_str(p, d);
}

static int proc_cpu_count(void) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/sys/devices/system/cpu/present", O_RDONLY | O_CLOEXEC, 0);
    if (fd >= 0) {
        char b[64];
        long n = sc3(__NR_read, fd, (long)b, sizeof(b) - 1);
        (void)sc1(__NR_close, fd);
        if (n > 0) {
            int total = 0;
            long i = 0;
            while (i < n) {
                while (i < n && (b[i] == ' ' || b[i] == ',' || b[i] == '\n')) i++;
                if (i >= n || b[i] < '0' || b[i] > '9') break;
                int a = 0;
                while (i < n && b[i] >= '0' && b[i] <= '9') {
                    a = a * 10 + (b[i++] - '0');
                    if (a > 1024) a = 1024;
                }
                int z = a;
                if (i < n && b[i] == '-') {
                    i++;
                    z = 0;
                    while (i < n && b[i] >= '0' && b[i] <= '9') {
                        z = z * 10 + (b[i++] - '0');
                        if (z > 1024) z = 1024;
                    }
                }
                if (z >= a) total += (z - a + 1);
            }
            if (total >= 1) return total > 256 ? 256 : total;
        }
    }
    unsigned long mask[8];
    memset(mask, 0, sizeof(mask));
    long r = sc3(__NR_sched_getaffinity, 0, sizeof(mask), (long)mask);
    if (r > 0) {
        int total = 0;
        for (long i = 0; i < r && i < (long)sizeof(mask); i++) {
            unsigned char v = ((unsigned char *)mask)[i];
            while (v) { total += v & 1; v >>= 1; }
        }
        if (total >= 1) return total > 256 ? 256 : total;
    }
    return 1;
}

static struct k_timespec proc_boottime(void) {
    struct k_timespec ts = { 1, 0 };
    if (sc2(__NR_clock_gettime, CLOCK_BOOTTIME, (long)&ts) < 0) {
        (void)sc2(__NR_clock_gettime, CLOCK_MONOTONIC, (long)&ts);
    }
    if (ts.tv_sec < 0) ts.tv_sec = 0;
    if (ts.tv_nsec < 0 || ts.tv_nsec >= 1000000000L) ts.tv_nsec = 0;
    return ts;
}

static int synth_proc_kind(const char *hpath) {
    if (c_strncmp(hpath, "/proc/", 6) != 0) return 0;
    const char *p = hpath + 6;
    if (c_strcmp(p, "stat") == 0) return 1;
    if (c_strcmp(p, "uptime") == 0) return 2;
    if (c_strcmp(p, "loadavg") == 0) return 3;
    if (c_strcmp(p, "vmstat") == 0) return 4;
    if (c_strcmp(p, "net/dev") == 0) return 5;
    if (c_strcmp(p, "version") == 0) return 6;
    if (c_strcmp(p, "bus/pci/devices") == 0) return 7;
    if (c_strcmp(p, "diskstats") == 0) return 8;
    if (c_strcmp(p, "sys/kernel/overflowuid") == 0) return 9;
    if (c_strcmp(p, "sys/kernel/overflowgid") == 0) return 10;
    if (c_strcmp(p, "net/tcp") == 0) return 11;
    if (c_strcmp(p, "net/tcp6") == 0) return 12;
    const char *q = p;
    if (c_strncmp(q, "self/", 5) == 0) {
        q += 5;
    } else if (c_strncmp(q, "thread-self/", 12) == 0) {
        q += 12;
    } else if (*q >= '0' && *q <= '9') {
        while (*q >= '0' && *q <= '9') q++;
        if (*q != '/') return 0;
        q++;
    } else {
        return 0;
    }
    if (c_strcmp(q, "net/tcp") == 0) return 11;
    if (c_strcmp(q, "net/tcp6") == 0) return 12;
    return 0;
}

/* Match /proc/(self|thread-self|<pid>)/ns (returns 1) or .../ns/<type> (returns 2). */
static int synth_proc_ns_kind(const char *hpath) {
    if (c_strncmp(hpath, "/proc/", 6) != 0) return 0;
    const char *p = hpath + 6;
    if (c_strncmp(p, "self/", 5) == 0) {
        p += 5;
    } else if (c_strncmp(p, "thread-self/", 12) == 0) {
        p += 12;
    } else if (*p >= '0' && *p <= '9') {
        while (*p >= '0' && *p <= '9') p++;
        if (*p != '/') return 0;
        p++;
    } else {
        return 0;
    }
    if (c_strcmp(p, "ns") == 0) return 1;
    if (c_strncmp(p, "ns/", 3) == 0 && p[3] != '\0') return 2;
    return 0;
}

/* shortcut: triggered only on -EACCES (e.g. Android SELinux untrusted_app); fills /proc/stat idle ticks
   from CLOCK_BOOTTIME (USER_HZ=100) since real system-wide CPU jiffies are unavailable without root. */
static long __attribute__((noinline)) synth_proc_fd(const char *hpath, long flags) {
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return -EACCES;
    if (kind == 7 || kind == 8) {
        return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
    }

    int fd = (int)sc2(__NR_memfd_create, (long)"oronix-proc", (flags & O_CLOEXEC) ? K_MFD_CLOEXEC : 0);
    if (fd < 0) return -EACCES;
    struct proc_buf pb;
    pb.fd = fd;
    pb.n = 0;
    if (kind == 1) {
        struct k_timespec bt = proc_boottime(), rt = { 0, 0 };
        (void)sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&rt);
        unsigned long long btime = (rt.tv_sec > bt.tv_sec) ? (unsigned long long)(rt.tv_sec - bt.tv_sec) : 0ULL;
        unsigned long long idle = (unsigned long long)bt.tv_sec * 100ULL + (unsigned long long)(bt.tv_nsec / 10000000L);
        if (idle < 100ULL) idle = 100ULL;
        int ncpu = proc_cpu_count();
        pb_str(&pb, "cpu  0 0 0 "); pb_u64(&pb, idle * (unsigned long long)ncpu); pb_str(&pb, " 0 0 0 0 0 0\n");
        for (int i = 0; i < ncpu; i++) {
            pb_str(&pb, "cpu"); pb_u64(&pb, (unsigned long long)i);
            pb_str(&pb, " 0 0 0 "); pb_u64(&pb, idle); pb_str(&pb, " 0 0 0 0 0 0\n");
        }
        pb_str(&pb, "intr 0\nctxt 0\nbtime "); pb_u64(&pb, btime);
        pb_str(&pb, "\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n");
    } else if (kind == 2) {
        struct k_timespec bt = proc_boottime();
        unsigned long long sec = (unsigned long long)bt.tv_sec;
        unsigned long long cs = (unsigned long long)(bt.tv_nsec / 10000000L);
        unsigned long long tot = (sec * 100ULL + cs) * (unsigned long long)proc_cpu_count();
        pb_u64(&pb, sec); pb_str(&pb, cs < 10 ? ".0" : "."); pb_u64(&pb, cs);
        pb_str(&pb, " ");
        pb_u64(&pb, tot / 100ULL); pb_str(&pb, (tot % 100ULL) < 10 ? ".0" : "."); pb_u64(&pb, tot % 100ULL);
        pb_str(&pb, "\n");
    } else if (kind == 3) {
        pb_str(&pb, "0.00 0.00 0.00 1/1 1\n");
    } else if (kind == 4) {
        pb_str(&pb, "nr_free_pages 0\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\n");
    } else if (kind == 5) {
        pb_str(&pb, "Inter-|   Receive                                                |  Transmit\n"
                    " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n");
    } else if (kind == 6) {
        struct new_utsname u;
        memset(&u, 0, sizeof(u));
        if (sc1(__NR_uname, (long)&u) == 0 && u.sysname[0] && u.release[0]) {
            u.sysname[sizeof(u.sysname) - 1] = '\0';
            u.release[sizeof(u.release) - 1] = '\0';
            u.version[sizeof(u.version) - 1] = '\0';
            pb_str(&pb, u.sysname); pb_str(&pb, " version "); pb_str(&pb, u.release);
            pb_str(&pb, " (oronix@android) "); pb_str(&pb, u.version[0] ? u.version : "#1 SMP");
            pb_str(&pb, "\n");
        } else {
            pb_str(&pb, "Linux version 6.6.0 (oronix@android) #1 SMP\n");
        }
    } else if (kind == 9 || kind == 10) {
        pb_str(&pb, "65534\n");
    } else if (kind == 11 || kind == 12) {
        net_tcp_emit_proc(fd, kind == 12);
    }
    pb_flush(&pb);
    (void)sc3(__NR_lseek, fd, 0, 0);
    return fd;
}

static long open_empty_sys_dir(long flags) {
    int rfd = (int)sc4(__NR_openat, AT_FDCWD, (long)g_rootfs, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (rfd < 0) return -EACCES;
    long dflags = (flags & (O_CLOEXEC | O_NONBLOCK)) | O_RDONLY | O_DIRECTORY;
    long fd = sc4(__NR_openat, rfd, (long)"sys", dflags, 0);
    if (fd == -ENOENT) {
        (void)sc3(__NR_mkdirat, rfd, (long)"sys", 0755);
        fd = sc4(__NR_openat, rfd, (long)"sys", dflags, 0);
    }
    (void)sc1(__NR_close, rfd);
    return fd >= 0 ? fd : -EACCES;
}

static int synth_pci_dir_kind(const char *hpath) {
    if (c_strcmp(hpath, "/sys/bus/pci") == 0) return 1;
    if (c_strcmp(hpath, "/sys/bus/pci/devices") == 0) return 2;
    if (c_strcmp(hpath, "/proc/bus/pci") == 0) return 3;
    return 0;
}

static long __attribute__((noinline)) host_stat_fallback(const char *hpath, long ret, void *buf) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT))) {
        if (!buf) return -EFAULT;
        struct stat *st = (struct stat *)buf;
        memset(st, 0, sizeof(*st));
        st->st_ino = 0xF0000100UL + (unsigned long)pdir;
        st->st_nlink = 2;
        st->st_mode = S_IFDIR | 0555;
        st->st_blksize = 4096;
        return 0;
    }
    if (ret == -EACCES) {
        int nsk = synth_proc_ns_kind(hpath);
        if (nsk > 0) {
            if (!buf) return -EFAULT;
            struct stat *st = (struct stat *)buf;
            memset(st, 0, sizeof(*st));
            st->st_ino = 0xF0000200UL + (unsigned long)nsk;
            st->st_nlink = (nsk == 1) ? 2 : 1;
            st->st_mode = (nsk == 1) ? (S_IFDIR | 0555) : (S_IFREG | 0444);
            st->st_blksize = 4096;
            return 0;
        }
    }
    if (ret == -EACCES && c_strncmp(hpath, "/sys/", 5) == 0) return -ENOENT;
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return ret;
    if (ret != -EACCES && !(kind == 7 && ret == -ENOENT)) return ret;
    if (!buf) return -EFAULT;
    struct stat *st = (struct stat *)buf;
    memset(st, 0, sizeof(*st));
    st->st_ino = 0xF0000000UL + (unsigned long)kind;
    st->st_nlink = 1;
    st->st_mode = S_IFREG | 0444;
    st->st_blksize = 1024;
    return 0;
}

static long __attribute__((noinline)) host_statx_fallback(const char *hpath, long ret, void *buf) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT))) {
        if (!buf) return -EFAULT;
        struct statx *stx = (struct statx *)buf;
        memset(stx, 0, sizeof(*stx));
        stx->stx_mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
                        STATX_INO | STATX_SIZE | STATX_BLOCKS;
        stx->stx_blksize = 4096;
        stx->stx_nlink = 2;
        stx->stx_mode = S_IFDIR | 0555;
        stx->stx_ino = 0xF0000100ULL + (unsigned long long)pdir;
        return 0;
    }
    if (ret == -EACCES) {
        int nsk = synth_proc_ns_kind(hpath);
        if (nsk > 0) {
            if (!buf) return -EFAULT;
            struct statx *stx = (struct statx *)buf;
            memset(stx, 0, sizeof(*stx));
            stx->stx_mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
                            STATX_INO | STATX_SIZE | STATX_BLOCKS;
            stx->stx_blksize = 4096;
            stx->stx_nlink = (nsk == 1) ? 2 : 1;
            stx->stx_mode = (nsk == 1) ? (S_IFDIR | 0555) : (S_IFREG | 0444);
            stx->stx_ino = 0xF0000200ULL + (unsigned long long)nsk;
            return 0;
        }
    }
    if (ret == -EACCES && c_strncmp(hpath, "/sys/", 5) == 0) return -ENOENT;
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return ret;
    if (ret != -EACCES && !(kind == 7 && ret == -ENOENT)) return ret;
    if (!buf) return -EFAULT;
    struct statx *stx = (struct statx *)buf;
    memset(stx, 0, sizeof(*stx));
    stx->stx_mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
                    STATX_INO | STATX_SIZE | STATX_BLOCKS;
    stx->stx_blksize = 1024;
    stx->stx_nlink = 1;
    stx->stx_mode = S_IFREG | 0444;
    stx->stx_ino = 0xF0000000ULL + (unsigned long long)kind;
    return 0;
}

static inline long host_access_fallback(const char *hpath, long mode, long ret) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT)) &&
        (mode & ~((long)(R_OK | X_OK))) == 0) {
        return 0;
    }
    int kind = synth_proc_kind(hpath);
    if (kind > 0 && (ret == -EACCES || (kind == 7 && ret == -ENOENT)) &&
        (mode & ~((long)R_OK)) == 0) {
        return 0;
    }
    return ret;
}

/* Strip "/proc/(self|thread-self|<getpid()>[|<gettid()>])/" prefix; returns tail or NULL. */
static const char *proc_strip_self_prefix(const char *p, int allow_tid) {
    if (!p || c_strncmp(p, "/proc/", 6) != 0) return NULL;
    p += 6;
    if (c_strncmp(p, "self/", 5) == 0) return p + 5;
    if (c_strncmp(p, "thread-self/", 12) == 0) return p + 12;
    if (*p < '1' || *p > '9') return NULL;
    long id = 0;
    while (*p >= '0' && *p <= '9') {
        if (id > 100000000L) return NULL;
        id = id * 10L + (*p++ - '0');
    }
    if (*p != '/') return NULL;
    if (id != sc0(__NR_getpid) && (!allow_tid || id != sc0(__NR_gettid))) return NULL;
    return p + 1;
}

static int proc_parse_self_fd(const char *path, int *fd_out, int allow_tid) {
    const char *t = proc_strip_self_prefix(path, allow_tid);
    if (!t || c_strncmp(t, "fd/", 3) != 0) return 0;
    t += 3;
    if (*t < '0' || *t > '9') return 0;
    if (*t == '0' && t[1] != '\0') return 0;
    long fd = 0;
    while (*t >= '0' && *t <= '9') {
        long d = *t++ - '0';
        if (fd > (2147483647L - d) / 10L) return 0;
        fd = fd * 10L + d;
    }
    if (*t != '\0') return 0;
    *fd_out = (int)fd;
    return 1;
}

/* Android SELinux untrusted_app denies open("/proc/self/fd/<memfd>", O_RDONLY) on appdomain_tmpfs
 * with -EACCES. For Firefox >= 155 IPC memfds ("mozilla-ipc" / "mozilla-ipc-test") when host
 * F_SEAL_FUTURE_WRITE is supported, dup-first-then-validate satisfies DupReadOnly() without TOCTOU.
 * Do NOT combine with MOZ_SHM_NO_SEALS=1: on Linux >= 6.3 MFD_NOEXEC_SEAL leaves F_SEAL_SEAL clear
 * while skipping F_SEAL_FUTURE_WRITE. */
static long __attribute__((noinline)) memfd_dup_readonly_fallback(const char *hpath, long flags) {
    if ((flags & O_ACCMODE) != O_RDONLY) return -EACCES;
    /* Strict allowlist: O_NONBLOCK is a benign no-op on shmem and never mutates pfd's shared file. */
    long allowed = (long)(O_ACCMODE | O_CLOEXEC | O_NONBLOCK);
#ifdef O_LARGEFILE
    allowed |= (long)O_LARGEFILE;
#endif
    if (flags & ~allowed) return -EACCES;

    int pfd = -1;
    if (!proc_parse_self_fd(hpath, &pfd, 1)) return -EACCES;
    if (sc3(__NR_fcntl, pfd, K_F_GET_SEALS, 0) < 0) return -EACCES;

    long dfd = sc3(__NR_fcntl, pfd, (flags & O_CLOEXEC) ? K_F_DUPFD_CLOEXEC : K_F_DUPFD, 0);
    if (dfd < 0) return -EACCES;

    char linkpath[40];
    char target[64];
    fmt_proc_fd(linkpath, (int)dfd);
    long n = sc4(__NR_readlinkat, AT_FDCWD, (long)linkpath, (long)target, (long)(sizeof(target) - 1));
    if (n < 19 || n >= (long)sizeof(target)) {
        (void)sc1(__NR_close, dfd);
        return -EACCES;
    }
    target[n] = '\0';
    if (c_strncmp(target, "/memfd:mozilla-ipc", 18) != 0 ||
        (target[18] != ' ' && target[18] != '-')) {
        (void)sc1(__NR_close, dfd);
        return -EACCES;
    }

    long seals = sc3(__NR_fcntl, dfd, K_F_GET_SEALS, 0);
    if (seals < 0 ||
        ((seals & K_F_SEAL_SEAL) != 0 &&
         (seals & (K_F_SEAL_WRITE | K_F_SEAL_FUTURE_WRITE)) == 0) ||
        ((seals & (K_F_SEAL_WRITE | K_F_SEAL_FUTURE_WRITE)) == 0 && !g_memfd_fw_support)) {
        (void)sc1(__NR_close, dfd);
        return -EACCES;
    }
    return dfd;
}

static long __attribute__((noinline)) host_open_with_proc_fallback(const char *hpath, long flags, long mode) {
    long r = sc4(__NR_openat, AT_FDCWD, (long)hpath, flags, mode);
    if ((flags & O_ACCMODE) != O_RDONLY) return r;
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (r == -EACCES || (pdir == 3 && r == -ENOENT))) {
        return open_empty_sys_dir(flags);
    }
    if (r == -ENOENT && !(flags & O_DIRECTORY) && synth_proc_kind(hpath) == 7) {
        return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
    }
    if (r == -EACCES) {
        if (flags & O_DIRECTORY) {
            /* Android SELinux denies listing /sys dirs (e.g. btop scanning /sys/devices); return empty rootfs/sys. */
            if (c_strcmp(hpath, "/sys") == 0 || c_strncmp(hpath, "/sys/", 5) == 0) {
                return open_empty_sys_dir(flags);
            }
            return r;
        }
        /* Android SELinux denies /proc/<pid>/ns (bwrap, Nix saveMountNamespace), /proc/version (LibreOffice),
           /proc/bus/pci[/devices] (libpci), /proc/diskstats, /proc/sys/kernel/overflow{u,g}id (bwrap),
           and /proc/{stat,uptime,loadavg,vmstat,net/dev} (htop/btop). */
        int nsk = synth_proc_ns_kind(hpath);
        if (nsk == 1) {
            return sc4(__NR_openat, AT_FDCWD, (long)g_rootfs,
                       (flags & (O_CLOEXEC | O_PATH)) | O_RDONLY | O_DIRECTORY, 0);
        }
        if (nsk == 2) {
            return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null",
                       (flags & (O_CLOEXEC | O_PATH)) | O_RDONLY, 0);
        }
        long mfd = memfd_dup_readonly_fallback(hpath, flags);
        if (mfd >= 0) return mfd;
        return synth_proc_fd(hpath, flags);
    }
    return r;
}
