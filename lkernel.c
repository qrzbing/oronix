#define _GNU_SOURCE
#include <stdint.h>
#include <stddef.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/ucontext.h>
#if defined(__x86_64__)
#include <asm/unistd_64.h>
#include <asm/prctl.h>
#define TARGET_ELF_MACHINE EM_X86_64
#define TARGET_AUDIT_ARCH  AUDIT_ARCH_X86_64
_Static_assert(offsetof(struct stat, st_uid) == 28 && offsetof(struct stat, st_gid) == 32,
               "x86_64 kernel struct stat layout mismatch");
#elif defined(__aarch64__)
#include <asm/unistd.h>
#define TARGET_ELF_MACHINE EM_AARCH64
#define TARGET_AUDIT_ARCH  AUDIT_ARCH_AARCH64
_Static_assert(offsetof(struct stat, st_uid) == 24 && offsetof(struct stat, st_gid) == 28,
               "aarch64 kernel struct stat layout mismatch");
#else
#error "Unsupported architecture: only x86_64 and aarch64 are supported"
#endif
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/ipc.h>
#include <linux/seccomp.h>
#include <linux/sem.h>
#include <linux/shm.h>
#include <linux/stat.h>
#include <asm/ipcbuf.h>
#include <asm/sembuf.h>
#include <asm/shmbuf.h>

#ifndef SA_RESTORER
#define SA_RESTORER 0x04000000
#endif
#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif
#ifndef AT_SYMLINK_NOFOLLOW
#define AT_SYMLINK_NOFOLLOW 0x100
#endif
#ifndef AT_REMOVEDIR
#define AT_REMOVEDIR 0x200
#endif
#ifndef CLOCK_REALTIME
#define CLOCK_REALTIME 0
#endif
#ifndef CLOCK_MONOTONIC
#define CLOCK_MONOTONIC 1
#endif
#ifndef IPC_64
#define IPC_64 0x100
#endif
#ifndef SHM_STAT_ANY
#define SHM_STAT_ANY 15
#endif
#ifndef SEM_STAT_ANY
#define SEM_STAT_ANY 20
#endif
#ifndef SHM_EXEC
#define SHM_EXEC 0100000
#endif
#ifndef SHM_DEST
#define SHM_DEST 01000
#endif
#ifndef SHM_LOCK
#define SHM_LOCK 11
#endif
#ifndef SHM_UNLOCK
#define SHM_UNLOCK 12
#endif
#ifndef SEMVMX
#define SEMVMX 32767
#endif
#ifndef SEMAEM
#define SEMAEM 32767
#endif
#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif
#ifndef __NR_rseq
#if defined(__aarch64__)
#define __NR_rseq 293
#else
#define __NR_rseq 334
#endif
#endif
#ifndef __NR_clone3
#define __NR_clone3 435
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif
#ifndef __NR_fchmodat2
#define __NR_fchmodat2 452
#endif
#ifndef __NR_io_uring_setup
#define __NR_io_uring_setup 425
#endif
#ifndef __NR_io_uring_enter
#define __NR_io_uring_enter 426
#endif
#ifndef __NR_io_uring_register
#define __NR_io_uring_register 427
#endif
#ifndef O_PATH
#define O_PATH 010000000
#endif
#ifndef SYS_seccomp
#define SYS_seccomp __NR_seccomp
#endif

#define PATH_MAX_LEN 4096
#define MAX_SYMLINKS 40
#define HOST_ARENA_SIZE (2UL * 1024UL * 1024UL)
#define ALTSTACK_SIZE (256UL * 1024UL)
#define EXECSTACK_OFFSET ALTSTACK_SIZE
#define EXECSTACK_SIZE (256UL * 1024UL)
#define STAGE_OFFSET (ALTSTACK_SIZE + EXECSTACK_SIZE)
#define STAGE_SIZE (HOST_ARENA_SIZE - STAGE_OFFSET)
#define GUEST_STACK_SIZE (8UL * 1024UL * 1024UL)

static uintptr_t g_page_size = 4096UL;

#define K_TCGETS   0x5401U
#define K_TCSETS   0x5402U
#define K_TCSETSW  0x5403U
#define K_TCSETSF  0x5404U
#define K_TCGETS2  0x802c542aU
#define K_TCSETS2  0x402c542bU
#define K_TCSETSW2 0x402c542cU
#define K_TCSETSF2 0x402c542dU
#define K_SOL_SOCKET      1
#define K_SO_PEERCRED     17
#define K_SCM_CREDENTIALS 2
#define K_AF_NETLINK      16
#define K_RTM_NEWLINK     16
#define K_RTM_GETLINK     18
#define K_RTM_NEWADDR     20
#define K_RTM_GETADDR     22
#define K_NLMSG_ERROR     2
#define K_NLMSG_DONE      3
#define K_NLM_F_REQUEST   1U
#define K_NLM_F_MULTI     2U
#define K_ARPHRD_LOOPBACK 772
#define K_IFLA_IFNAME     3
#define K_MSG_PEEK        2
#define K_MSG_TRUNC       0x20U
#define K_SIOCGIFNAME     0x8910U
#define K_SIOCGIFFLAGS    0x8913U

struct k_iovec {
    void  *iov_base;
    size_t iov_len;
};

struct k_sockaddr_nl {
    uint16_t nl_family;
    uint16_t nl_pad;
    uint32_t nl_pid;
    uint32_t nl_groups;
};

struct k_nlmsghdr {
    uint32_t nlmsg_len;
    uint16_t nlmsg_type;
    uint16_t nlmsg_flags;
    uint32_t nlmsg_seq;
    uint32_t nlmsg_pid;
};

struct k_ifinfomsg {
    uint8_t  ifi_family;
    uint8_t  ifi_pad;
    uint16_t ifi_type;
    int32_t  ifi_index;
    uint32_t ifi_flags;
    uint32_t ifi_change;
};

struct k_rtattr {
    uint16_t rta_len;
    uint16_t rta_type;
};
_Static_assert(sizeof(struct k_sockaddr_nl) == 12 && sizeof(struct k_nlmsghdr) == 16 &&
               sizeof(struct k_ifinfomsg) == 16 && sizeof(struct k_rtattr) == 4 &&
               sizeof(struct k_iovec) == 16, "netlink/iovec ABI layout mismatch");

struct k_ucred {
    int32_t  pid;
    uint32_t uid;
    uint32_t gid;
};

struct k_msghdr {
    void    *msg_name;
    uint32_t msg_namelen;
    uint32_t _pad0;
    void    *msg_iov;
    uint64_t msg_iovlen;
    void    *msg_control;
    uint64_t msg_controllen;
    uint32_t msg_flags;
    uint32_t _pad1;
};

struct k_cmsghdr {
    uint64_t cmsg_len;
    int32_t  cmsg_level;
    int32_t  cmsg_type;
};
_Static_assert(sizeof(struct k_msghdr) == 56 && sizeof(struct k_cmsghdr) == 16,
               "kernel msghdr/cmsghdr layout mismatch");

struct k_termios {
    uint32_t c_iflag, c_oflag, c_cflag, c_lflag;
    uint8_t  c_line;
    uint8_t  c_cc[19];
};

struct k_termios2 {
    uint32_t c_iflag, c_oflag, c_cflag, c_lflag;
    uint8_t  c_line;
    uint8_t  c_cc[19];
    uint32_t c_ispeed, c_ospeed;
};
_Static_assert(sizeof(struct k_termios) == 36 && sizeof(struct k_termios2) == 44,
               "termios/termios2 size mismatch");
_Static_assert(sizeof(struct ipc64_perm) == 48 && sizeof(struct shmid64_ds) == 112 &&
               sizeof(struct sembuf) == 6 && sizeof(struct flock) == 32,
               "SysV IPC/flock ABI layout mismatch");
#if defined(__aarch64__)
_Static_assert(sizeof(struct semid64_ds) == 88 && offsetof(struct semid64_ds, sem_nsems) == 64,
               "aarch64 semid64_ds layout mismatch");
#elif defined(__x86_64__)
_Static_assert(sizeof(struct semid64_ds) == 104 && offsetof(struct semid64_ds, sem_nsems) == 80,
               "x86_64 semid64_ds layout mismatch");
#endif

struct k_timespec {
    long tv_sec;
    long tv_nsec;
};

struct k_timeval {
    long tv_sec;
    long tv_usec;
};

struct k_utimbuf {
    long actime;
    long modtime;
};

struct k_sigaction {
    void (*sa_handler_fn)(int);
    unsigned long sa_flags;
    void (*sa_restorer)(void);
    uint64_t sa_mask;
};

struct linux_dirent64 {
    uint64_t d_ino;
    int64_t  d_off;
    uint16_t d_reclen;
    uint8_t  d_type;
    char     d_name[];
};

extern char __executable_start[] __attribute__((visibility("hidden")));
extern char _etext[] __attribute__((visibility("hidden")));
extern char _end[] __attribute__((visibility("hidden")));

#define MAX_BINDS 16

struct bind_mount {
    char host[PATH_MAX_LEN];
    size_t host_len;
    char guest[PATH_MAX_LEN];
    size_t guest_len;
};

static char g_rootfs[PATH_MAX_LEN];
static size_t g_rootfs_len;
static struct bind_mount g_binds[MAX_BINDS];
static int g_nbinds;
static char g_guest_exe[PATH_MAX_LEN];
static int g_fake_root = 1;
static int g_tcgets2_denied;
static int g_nl_bind_denied;
static uint32_t g_real_uid;
static uint32_t g_real_gid;
static uint32_t g_ruid, g_euid, g_suid, g_fsuid;
static uint32_t g_rgid, g_egid, g_sgid, g_fsgid;
#define MAX_VGROUPS 64
static uint32_t g_vgroups[MAX_VGROUPS] = { 0 };
static int g_nvgroups = 1;
static volatile int g_exec_lock;
static volatile uint64_t g_dethread_owner; /* (pid << 32) | caller_tid while de-threading for execve */
static uintptr_t g_host_img_lo;
static uintptr_t g_host_img_hi;
static uintptr_t g_host_text_lo;
static uintptr_t g_host_text_hi;
static uint8_t *g_host_arena;
static uintptr_t g_orig_brk;
static unsigned long g_vdso_ehdr;

/* --- Raw syscalls (execute inside host text range -> BPF allows) --- */

#if defined(__x86_64__)
static inline long sc0(long nr) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc1(long nr, long a1) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc2(long nr, long a1, long a2) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc3(long nr, long a1, long a2, long a3) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc4(long nr, long a1, long a2, long a3, long a4) {
    long ret;
    register long r10 __asm__("r10") = a4;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc5(long nr, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8 __asm__("r8") = a5;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc6(long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8 __asm__("r8") = a5;
    register long r9 __asm__("r9") = a6;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}

static inline void cpu_relax(void) { __asm__ volatile("pause" ::: "memory"); }
static inline void reset_guest_tls(void) { (void)sc2(__NR_arch_prctl, ARCH_SET_FS, 0); }
static inline void flush_icache(uintptr_t start, uintptr_t end) { (void)start; (void)end; }

#elif defined(__aarch64__)
static inline long sc0(long nr) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0");
    __asm__ volatile("svc #0" : "=r"(x0) : "r"(x8) : "memory");
    return x0;
}

static inline long sc1(long nr, long a1) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    return x0;
}

static inline long sc2(long nr, long a1, long a2) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1) : "memory");
    return x0;
}

static inline long sc3(long nr, long a1, long a2, long a3) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}

static inline long sc4(long nr, long a1, long a2, long a3, long a4) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
    return x0;
}

static inline long sc5(long nr, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory");
    return x0;
}

static inline long sc6(long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    register long x5 __asm__("x5") = a6;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return x0;
}

static inline void cpu_relax(void) { __asm__ volatile("yield" ::: "memory"); }
static inline void reset_guest_tls(void) { __asm__ volatile("msr tpidr_el0, xzr" ::: "memory"); }

static inline void flush_icache(uintptr_t start, uintptr_t end) {
    for (uintptr_t p = start & ~15UL; p < end; p += 16) {
        __asm__ volatile("dc cvau, %0" : : "r"(p) : "memory");
    }
    __asm__ volatile("dsb ish" ::: "memory");
    for (uintptr_t p = start & ~15UL; p < end; p += 16) {
        __asm__ volatile("ic ivau, %0" : : "r"(p) : "memory");
    }
    __asm__ volatile("dsb ish\nisb" ::: "memory");
}
#endif

/* --- Freestanding helpers (no libc, no TLS) --- */

void *memcpy(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    while (n--) *d++ = *s++;
    return dst;
}

void *memset(void *dst, int c, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    while (n--) *d++ = (uint8_t)c;
    return dst;
}

static void c_memmove(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    if (d < s) {
        while (n--) *d++ = *s++;
    } else if (d > s) {
        d += n; s += n;
        while (n--) *--d = *--s;
    }
}

static size_t c_strlen(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}

static int c_strcmp(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return (unsigned char)*a - (unsigned char)*b;
}

static int c_strncmp(const char *a, const char *b, size_t n) {
    for (size_t i = 0; i < n; i++) {
        if (a[i] != b[i] || !a[i]) return (unsigned char)a[i] - (unsigned char)b[i];
    }
    return 0;
}

static void write_str(int fd, const char *s) {
    (void)sc3(__NR_write, fd, (long)s, (long)c_strlen(s));
}

static void write_num(int fd, long v) {
    char buf[32];
    int i = 0;
    if (v < 0) {
        write_str(fd, "-");
        v = -v;
    }
    if (v == 0) {
        write_str(fd, "0");
        return;
    }
    while (v > 0) {
        buf[i++] = (char)('0' + (v % 10));
        v /= 10;
    }
    while (i--) (void)sc3(__NR_write, fd, (long)&buf[i], 1);
}

static void die(const char *msg, long err) {
    write_str(2, "lkernel: ");
    write_str(2, msg);
    if (err != 0) {
        write_str(2, " (err=");
        write_num(2, err);
        write_str(2, ")");
    }
    write_str(2, "\n");
    sc1(__NR_exit_group, 127);
    __builtin_unreachable();
}

static uintptr_t page_down(uintptr_t v) { return v & ~(g_page_size - 1UL); }
static uintptr_t page_up(uintptr_t v) { return (v + g_page_size - 1UL) & ~(g_page_size - 1UL); }

static long pread_all(int fd, void *buf, size_t n, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t done = 0;
    while (done < n) {
        long r = sc4(__NR_pread64, fd, (long)(p + done), (long)(n - done), (long)(off + done));
        if (r < 0) {
            if (r == -EINTR) continue;
            return r;
        }
        if (r == 0) break;
        done += (size_t)r;
    }
    return (long)done;
}

/* --- Path virtualization (virtual root + symlink loop + host /proc,/dev,/sys) --- */

static int path_prefix_match(const char *path, const char *pfx, size_t pfx_len) {
    if (pfx_len == 0) return 0;
    if (pfx_len == 1 && pfx[0] == '/') return path[0] == '/';
    return c_strncmp(path, pfx, pfx_len) == 0 && (path[pfx_len] == '\0' || path[pfx_len] == '/');
}

static int find_bind_by_guest(const char *vpath) {
    int best = -1;
    size_t best_len = 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len > best_len &&
            path_prefix_match(vpath, g_binds[i].guest, g_binds[i].guest_len)) {
            best = i;
            best_len = g_binds[i].guest_len;
        }
    }
    return best;
}

static int is_proc_self_exe(const char *vpath) {
    if (c_strncmp(vpath, "/proc/", 6) != 0) return 0;
    const char *p = vpath + 6;
    if (c_strncmp(p, "self/", 5) == 0) {
        p += 5;
    } else if (c_strncmp(p, "thread-self/", 12) == 0) {
        p += 12;
    } else {
        long pid = 0;
        if (*p < '0' || *p > '9') return 0;
        while (*p >= '0' && *p <= '9') {
            if (pid > 100000000L) return 0;
            pid = pid * 10 + (*p++ - '0');
        }
        if (*p != '/' || pid != sc0(__NR_getpid)) return 0;
        p++;
    }
    if (c_strcmp(p, "exe") == 0) return 1;
    if (c_strncmp(p, "task/", 5) == 0) {
        p += 5;
        if (*p < '0' || *p > '9') return 0;
        while (*p >= '0' && *p <= '9') p++;
        return c_strcmp(p, "/exe") == 0;
    }
    return 0;
}

static int is_host_passthrough(const char *vpath) {
    if (find_bind_by_guest(vpath) >= 0) return 0;
    if (c_strcmp(vpath, "/proc") == 0 || c_strncmp(vpath, "/proc/", 6) == 0) return 1;
    if (c_strcmp(vpath, "/sys") == 0 || c_strncmp(vpath, "/sys/", 5) == 0) return 1;
    if (c_strcmp(vpath, "/dev/shm") == 0 || c_strncmp(vpath, "/dev/shm/", 9) == 0) return 0;
    if (c_strcmp(vpath, "/dev") == 0 || c_strncmp(vpath, "/dev/", 5) == 0) return 1;
    return 0;
}

static int strip_rootfs_prefix(const char *host, char *out, size_t out_sz) {
    /* Pick the longest matching host prefix among bind mounts and rootfs */
    int best_bind = -1;
    size_t best_len = 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].host_len > best_len &&
            path_prefix_match(host, g_binds[i].host, g_binds[i].host_len)) {
            best_bind = i;
            best_len = g_binds[i].host_len;
        }
    }
    if (best_bind >= 0 && best_len >= g_rootfs_len) {
        const char *rest = host + g_binds[best_bind].host_len;
        if (*rest == '/' && g_binds[best_bind].host_len == 1) rest = host;
        size_t rlen = c_strlen(rest);
        if (g_binds[best_bind].guest_len + rlen + 1 > out_sz) return -ERANGE;
        memcpy(out, g_binds[best_bind].guest, g_binds[best_bind].guest_len);
        memcpy(out + g_binds[best_bind].guest_len, rest, rlen + 1);
        return 1;
    }
    if (path_prefix_match(host, g_rootfs, g_rootfs_len)) {
        const char *rest = (g_rootfs_len == 1) ? host : (host + g_rootfs_len);
        if (*rest == '\0') {
            if (out_sz < 2) return -ERANGE;
            out[0] = '/';
            out[1] = '\0';
            return 1;
        }
        size_t len = c_strlen(rest);
        if (len + 1 > out_sz) return -ERANGE;
        memcpy(out, rest, len + 1);
        return 1;
    }
    if (best_bind >= 0) {
        const char *rest = host + g_binds[best_bind].host_len;
        if (g_binds[best_bind].host_len == 1) rest = host;
        size_t rlen = c_strlen(rest);
        if (g_binds[best_bind].guest_len + rlen + 1 > out_sz) return -ERANGE;
        memcpy(out, g_binds[best_bind].guest, g_binds[best_bind].guest_len);
        memcpy(out + g_binds[best_bind].guest_len, rest, rlen + 1);
        return 1;
    }
    return 0;
}

static int build_host_from_vpath(const char *vpath, char *out, size_t out_sz) {
    int bi = find_bind_by_guest(vpath);
    if (bi >= 0) {
        const char *rest = vpath + g_binds[bi].guest_len;
        size_t hlen = g_binds[bi].host_len;
        size_t rlen = c_strlen(rest);
        if (hlen == 1 && g_binds[bi].host[0] == '/' && rlen > 0) {
            if (rlen + 1 > out_sz) return -ENAMETOOLONG;
            memcpy(out, rest, rlen + 1);
            return 0;
        }
        if (hlen + rlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, g_binds[bi].host, hlen);
        memcpy(out + hlen, rest, rlen + 1);
        return 0;
    }
    size_t vlen = c_strlen(vpath);
    if (is_host_passthrough(vpath)) {
        if (vlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, vpath, vlen + 1);
        return 0;
    }
    if (vlen == 1 && vpath[0] == '/') {
        if (g_rootfs_len + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, g_rootfs, g_rootfs_len + 1);
        return 0;
    }
    if (g_rootfs_len + vlen + 1 > out_sz) return -ENAMETOOLONG;
    memcpy(out, g_rootfs, g_rootfs_len);
    memcpy(out + g_rootfs_len, vpath, vlen + 1);
    return 0;
}

static int get_base_vpath(int dirfd, char *vpath, size_t vpath_sz, char *host_base, size_t host_base_sz) {
    if (dirfd == AT_FDCWD) {
        long r = sc2(__NR_getcwd, (long)host_base, (long)host_base_sz);
        if (r < 0) return (int)r;
    } else {
        char fd_path[64];
        const char *pfx = "/proc/self/fd/";
        size_t plen = c_strlen(pfx);
        memcpy(fd_path, pfx, plen);
        int tmp = dirfd;
        char rev[16];
        int ri = 0;
        if (tmp == 0) rev[ri++] = '0';
        while (tmp > 0 && ri < 15) { rev[ri++] = (char)('0' + (tmp % 10)); tmp /= 10; }
        size_t pos = plen;
        while (ri--) fd_path[pos++] = rev[ri];
        fd_path[pos] = '\0';
        long r = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_base, (long)(host_base_sz - 1));
        if (r < 0) return (int)r;
        host_base[r] = '\0';
    }
    int stripped = strip_rootfs_prefix(host_base, vpath, vpath_sz);
    if (stripped < 0) return stripped;
    if (stripped == 1) return 0;
    size_t hlen = c_strlen(host_base);
    if (hlen + 1 > vpath_sz) return -ENAMETOOLONG;
    memcpy(vpath, host_base, hlen + 1);
    return 0;
}

/*
 * Resolve (dirfd, guest_path) inside the virtual root, following symlinks in userspace
 * so absolute symlinks (e.g., /lib64/ld-linux-x86-64.so.2 -> /usr/lib/...) stay jailed.
 * Writes host path to host_out (and optionally normalized virtual path to vpath_out).
 */
static int resolve_guest_path(int dirfd, const char *guest_path, int follow_last,
                              char *host_out, size_t host_sz,
                              char *vpath_out, size_t vpath_out_sz) {
    if (!guest_path) return -EFAULT;
    if (guest_path[0] == '\0') {
        if (host_sz < 1) return -ENAMETOOLONG;
        host_out[0] = '\0';
        if (vpath_out && vpath_out_sz > 0) vpath_out[0] = '\0';
        return 0;
    }

    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    size_t rlen = c_strlen(guest_path);
    if (rlen >= sizeof(rem)) return -ENAMETOOLONG;
    memcpy(rem, guest_path, rlen + 1);

    if (rem[0] == '/') {
        vpath[0] = '/';
        vpath[1] = '\0';
    } else {
        int rc = get_base_vpath(dirfd, vpath, sizeof(vpath), host_out, host_sz);
        if (rc < 0) return rc;
    }

    size_t vlen = c_strlen(vpath);
    int symlinks = 0;
    size_t off = 0;

    while (rem[off]) {
        while (rem[off] == '/') off++;
        if (!rem[off]) break;

        size_t comp_start = off;
        while (rem[off] && rem[off] != '/') off++;
        size_t comp_len = off - comp_start;

        int trailing_slash = (rem[off] == '/');
        size_t next_off = off;
        while (rem[next_off] == '/') next_off++;
        int is_last = (rem[next_off] == '\0');

        if (comp_len == 1 && rem[comp_start] == '.') {
            continue;
        }
        if (comp_len == 2 && rem[comp_start] == '.' && rem[comp_start + 1] == '.') {
            if (vlen > 1) {
                while (vlen > 1 && vpath[vlen - 1] != '/') vlen--;
                if (vlen > 1) vlen--;
                vpath[vlen] = '\0';
            }
            continue;
        }

        size_t prev_vlen = vlen;
        if (vlen > 1) {
            if (vlen + 1 >= sizeof(vpath)) return -ENAMETOOLONG;
            vpath[vlen++] = '/';
        }
        if (vlen + comp_len >= sizeof(vpath)) return -ENAMETOOLONG;
        memcpy(vpath + vlen, rem + comp_start, comp_len);
        vlen += comp_len;
        vpath[vlen] = '\0';

        int should_follow = (!is_last) || trailing_slash || follow_last;
        int self_exe = should_follow && g_guest_exe[0] && is_proc_self_exe(vpath);
        if (self_exe || (should_follow && !is_host_passthrough(vpath))) {
            /* Reuse host_out as probe buffer and shift rem in-place to keep SIGSYS stack frame <= 16 KiB */
            char target[PATH_MAX_LEN];
            long tlen;
            if (self_exe) {
                tlen = (long)c_strlen(g_guest_exe);
                if ((size_t)tlen >= sizeof(target)) return -ENAMETOOLONG;
                memcpy(target, g_guest_exe, (size_t)tlen);
            } else {
                int rc = build_host_from_vpath(vpath, host_out, host_sz);
                if (rc < 0) return rc;
                tlen = sc4(__NR_readlinkat, AT_FDCWD, (long)host_out, (long)target, sizeof(target) - 1);
            }
            if (tlen >= 0) {
                if (++symlinks > MAX_SYMLINKS) return -ELOOP;
                target[tlen] = '\0';

                const char *tail = rem + off;
                size_t tail_len = c_strlen(tail);
                if ((size_t)tlen + tail_len + 1 >= sizeof(rem)) return -ENAMETOOLONG;

                c_memmove(rem + tlen, tail, tail_len + 1);
                memcpy(rem, target, (size_t)tlen);
                off = 0;

                if (target[0] == '/') {
                    vpath[0] = '/';
                    vpath[1] = '\0';
                    vlen = 1;
                } else {
                    vlen = prev_vlen;
                    vpath[vlen] = '\0';
                }
            }
        }
    }

    if (vpath_out) {
        if (vlen + 1 > vpath_out_sz) return -ENAMETOOLONG;
        memcpy(vpath_out, vpath, vlen + 1);
    }
    return build_host_from_vpath(vpath, host_out, host_sz);
}

/* --- Userspace SysV IPC emulation (Android Zygote seccomp blocks shm/sem) --- */
/* shortcut: fixed-size IPC tables (128 shm/sem, 64 nsems, 64 undo/set, 32 att/shm, 256 local maps); raise constants if ENOSPC is hit. */
/* shortcut: fork() does not bump shm_nattch (clone(SIGCHLD) stays untrapped); trap fork if cross-fork IPC_STAT precision is needed. */
/* shortcut: GETNCNT/GETZCNT are not decremented if a blocked waiter is SIGKILLed; store waiter PIDs if exact post-SIGKILL counts matter. */

#ifndef SEEK_SET
#define SEEK_SET 0
#endif

#define IPC_MAGIC          0x4C4B4950U
#define IPC_VERSION        1U
#define IPC_MAX_SHM        128
#define IPC_MAX_SHM_ATT    32
#define IPC_MAX_LOCAL_MAPS 256
#define IPC_MAX_SHM_SIZE   (512UL * 1024UL * 1024UL)
#define IPC_MAX_SEM        128
#define IPC_MAX_NSEMS      64
#define IPC_MAX_UNDO       64
#define IPC_MAX_SEMOPS     32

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

static size_t fmt_u64(char *out, uint64_t v) {
    char rev[24];
    size_t ri = 0;
    if (v == 0) rev[ri++] = '0';
    while (v > 0) { rev[ri++] = (char)('0' + (v % 10)); v /= 10; }
    for (size_t i = 0; i < ri; i++) out[i] = rev[ri - 1 - i];
    out[ri] = '\0';
    return ri;
}

static uint32_t ipc_cur_uid(void) { return g_fake_root ? g_euid : g_real_uid; }
static uint32_t ipc_cur_gid(void) { return g_fake_root ? g_egid : g_real_gid; }

static int64_t ipc_now_sec(void) {
    struct k_timespec ts = {0, 0};
    (void)sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&ts);
    return (int64_t)ts.tv_sec;
}

static uint64_t ipc_now_mono_ns(void) {
    struct k_timespec ts = {0, 0};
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
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || (size_t)st.st_size < need) {
        if (!create || sc2(__NR_ftruncate, fd, (long)need) < 0) {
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
    if (g == 0 || g > 0x7fffffU) g = 1U;
    st->next_gen = g;
    return g;
}

static int32_t ipc_make_id(uint32_t gen, int idx) {
    return (int32_t)((gen << 8) | (uint32_t)idx);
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

static struct ipc_shm *shm_lookup(struct ipc_state *st, int32_t id, int *out_idx) {
    if (id < 0) return NULL;
    int idx = id & 0xff;
    uint32_t gen = (uint32_t)id >> 8;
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
        if (st->shm[i].in_use == 0) { slot = i; break; }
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
    int idx = id & 0xff;
    uint32_t gen = (uint32_t)id >> 8;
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

static long __attribute__((noinline)) handle_semtimedop(int32_t id, const struct sembuf *uops,
                                                        size_t nsops, const struct k_timespec *uto,
                                                        char *pbuf) {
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
        int lfd = ipc_lock(pbuf, 0);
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

        struct k_timespec rem = { (long)(slice_ns / 1000000000ULL), (long)(slice_ns % 1000000000ULL) };
        long fr = sc6(__NR_futex, (long)seqp, FUTEX_WAIT, (long)seq, (long)&rem, 0, 0);
        if (fr == -EINTR) {
            int lfd2 = ipc_lock(pbuf, 0);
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

/* Android 11+ SELinux denies AF_NETLINK RTM_GETLINK dumps (EACCES) to hide MAC addresses,
 * causing glibc if_nameindex() to return NULL (crashing callers like WPS libkccservice.so) and
 * getifaddrs() to spin retrying if RTM_GETADDR returns an ifindex absent from RTM_GETLINK.
 * Mirror Bionic's ifaddrs approach: collect ifindexes from RTM_GETADDR + SIOCGIFNAME/SIOCGIFFLAGS
 * (no IFLA_ADDRESS / MAC) and synthesize RTM_NEWLINK + NLMSG_DONE when the kernel denies it.
 * shortcut: covers sendto(addrlen=12)+recvmsg dumps (glibc); extend to sendmsg/recvfrom if needed. */
#define NL_PENDING_MAX 8
static struct { uint64_t key; uint32_t seq; uint32_t nl_pid; } g_nl_pending[NL_PENDING_MAX];
static int g_nl_pending_cnt;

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
}

static long __attribute__((noinline)) handle_sendto_nl(long fd, const void *buf, size_t len,
                                                       long flags, const void *addr, long addrlen) {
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

static size_t nl_build_links(uint8_t *out, size_t cap, uint32_t seq, uint32_t nl_pid) {
    int32_t idxs[64];
    int nidx = 0;
    nidx = nl_add_idx(idxs, nidx, 64, 1); /* always include loopback */

    int nfd = (int)sc3(__NR_socket, K_AF_NETLINK, 3 /* SOCK_RAW */ | 02000000 /* SOCK_CLOEXEC */, 0);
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

    int sfd = (int)sc3(__NR_socket, 2 /* AF_INET */, 2 /* SOCK_DGRAM */ | 02000000 /* SOCK_CLOEXEC */, 0);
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

static long __attribute__((noinline)) try_recvmsg_nl(long fd, struct k_msghdr *msg, long flags, char *pbuf) {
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
        if (msg->msg_name && msg->msg_namelen >= 12) {
            struct k_sockaddr_nl from;
            memset(&from, 0, sizeof(from));
            from.nl_family = K_AF_NETLINK;
            memcpy(msg->msg_name, &from, sizeof(from));
            msg->msg_namelen = sizeof(from);
        }
        msg->msg_controllen = 0;
        msg->msg_flags = rem > 0 ? K_MSG_TRUNC : 0;
    }
    return (((uint32_t)flags & K_MSG_TRUNC) != 0) ? (long)total : (long)copied;
}

/* --- Userspace ELF64 loader --- */

struct loaded_elf {
    uintptr_t entry;
    uintptr_t load_bias;
    uintptr_t phdr_addr;
    uint16_t  phent;
    uint16_t  phnum;
    int       has_interp;
    char      interp[PATH_MAX_LEN];
};

static int pf_to_prot(uint32_t f) {
    int p = 0;
    if (f & PF_R) p |= PROT_READ;
    if (f & PF_W) p |= PROT_WRITE;
    if (f & PF_X) p |= PROT_EXEC;
    return p;
}

static int load_elf_file(int fd, struct loaded_elf *out) {
    Elf64_Ehdr eh;
    if (pread_all(fd, &eh, sizeof(eh), 0) != (long)sizeof(eh)) return -ENOEXEC;
    if (eh.e_ident[EI_MAG0] != ELFMAG0 || eh.e_ident[EI_MAG1] != ELFMAG1 ||
        eh.e_ident[EI_MAG2] != ELFMAG2 || eh.e_ident[EI_MAG3] != ELFMAG3 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 || eh.e_machine != TARGET_ELF_MACHINE)
        return -ENOEXEC;
    if (eh.e_type != ET_EXEC && eh.e_type != ET_DYN) return -ENOEXEC;
    if (eh.e_phnum == 0 || eh.e_phnum > 64 || eh.e_phentsize != sizeof(Elf64_Phdr))
        return -ENOEXEC;

    Elf64_Phdr phdrs[64];
    size_t ph_bytes = (size_t)eh.e_phnum * sizeof(Elf64_Phdr);
    if (pread_all(fd, phdrs, ph_bytes, eh.e_phoff) != (long)ph_bytes) return -ENOEXEC;

    uintptr_t min_va = ~(uintptr_t)0;
    uintptr_t max_va = 0;
    out->has_interp = 0;
    out->phdr_addr = 0;

    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        if (phdrs[i].p_type == PT_LOAD) {
            uintptr_t s = page_down(phdrs[i].p_vaddr);
            uintptr_t e = page_up(phdrs[i].p_vaddr + phdrs[i].p_memsz);
            if (s < min_va) min_va = s;
            if (e > max_va) max_va = e;
        } else if (phdrs[i].p_type == PT_INTERP) {
            if (phdrs[i].p_filesz == 0 || phdrs[i].p_filesz >= sizeof(out->interp)) return -ENOEXEC;
            if (pread_all(fd, out->interp, phdrs[i].p_filesz, phdrs[i].p_offset) != (long)phdrs[i].p_filesz)
                return -ENOEXEC;
            out->interp[phdrs[i].p_filesz] = '\0';
            out->has_interp = 1;
        }
    }
    if (min_va >= max_va) return -ENOEXEC;

    uintptr_t bias = 0;
    if (eh.e_type == ET_DYN) {
        size_t span = max_va - min_va;
        long base = sc6(__NR_mmap, 0, (long)span, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (base < 0 && base > -4096) return (int)base;
        bias = (uintptr_t)base - min_va;
    }

    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr *ph = &phdrs[i];
        if (ph->p_type == PT_PHDR) {
            out->phdr_addr = bias + ph->p_vaddr;
            continue;
        }
        if (ph->p_type != PT_LOAD) continue;

        if (out->phdr_addr == 0 && eh.e_phoff >= ph->p_offset &&
            eh.e_phoff < ph->p_offset + ph->p_filesz) {
            out->phdr_addr = bias + ph->p_vaddr + (eh.e_phoff - ph->p_offset);
        }

        uintptr_t seg_start = page_down(bias + ph->p_vaddr);
        uintptr_t seg_file_end = bias + ph->p_vaddr + ph->p_filesz;
        uintptr_t seg_file_page_end = page_up(seg_file_end);
        uintptr_t seg_mem_end = page_up(bias + ph->p_vaddr + ph->p_memsz);
        uint64_t file_off = page_down(ph->p_offset);
        int final_prot = pf_to_prot(ph->p_flags);
        int need_zero_tail = (ph->p_memsz > ph->p_filesz) && (seg_file_end < seg_file_page_end);

        if (seg_file_page_end > seg_start) {
            size_t flen = seg_file_page_end - seg_start;
            int map_prot = need_zero_tail ? (final_prot | PROT_WRITE) : final_prot;
            long r = sc6(__NR_mmap, (long)seg_start, (long)flen, map_prot,
                         MAP_PRIVATE | MAP_FIXED, fd, (long)file_off);
            if (r < 0 && r > -4096) {
                /* Fallback for strict SELinux policies that deny file-backed PROT_EXEC */
                long a = sc6(__NR_mmap, (long)seg_start, (long)flen, PROT_READ | PROT_WRITE,
                             MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
                if (a < 0 && a > -4096) return (int)a;
                if (ph->p_filesz > 0) {
                    long rd = pread_all(fd, (void *)(bias + ph->p_vaddr), ph->p_filesz, ph->p_offset);
                    if (rd < 0) return (int)rd;
                }
                long mp = sc3(__NR_mprotect, (long)seg_start, (long)flen, final_prot);
                if (mp < 0) return (int)mp;
                if (final_prot & PROT_EXEC) flush_icache(seg_start, seg_start + flen);
                need_zero_tail = 0;
            }
            if (need_zero_tail) {
                memset((void *)seg_file_end, 0, seg_file_page_end - seg_file_end);
                if (map_prot != final_prot) {
                    long mp = sc3(__NR_mprotect, (long)seg_start, (long)flen, final_prot);
                    if (mp < 0) return (int)mp;
                }
            }
        }

        if (seg_mem_end > seg_file_page_end) {
            long r = sc6(__NR_mmap, (long)seg_file_page_end, (long)(seg_mem_end - seg_file_page_end),
                         final_prot, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
            if (r < 0 && r > -4096) return (int)r;
        }
    }

    out->entry = bias + eh.e_entry;
    out->load_bias = bias;
    out->phent = eh.e_phentsize;
    out->phnum = eh.e_phnum;
    return 0;
}

static uintptr_t parse_hex(const char *s, const char **endp) {
    uintptr_t v = 0;
    while (*s) {
        char c = *s;
        if (c >= '0' && c <= '9') v = (v << 4) | (uintptr_t)(c - '0');
        else if (c >= 'a' && c <= 'f') v = (v << 4) | (uintptr_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') v = (v << 4) | (uintptr_t)(c - 'A' + 10);
        else break;
        s++;
    }
    if (endp) *endp = s;
    return v;
}

static int is_zombie_task(int task_dfd, const char *name) {
    char spath[32];
    size_t nl = c_strlen(name);
    if (nl + 6 > sizeof(spath)) return 0;
    memcpy(spath, name, nl);
    memcpy(spath + nl, "/stat", 6);
    int fd = (int)sc4(__NR_openat, task_dfd, (long)spath, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 1;
    char buf[256];
    long n = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    sc1(__NR_close, fd);
    if (n <= 0) return 1;
    buf[n] = '\0';
    for (long i = n - 1; i >= 0; i--) {
        if (buf[i] == ')') return (i + 2 < n && (buf[i + 2] == 'Z' || buf[i + 2] == 'X'));
    }
    return 0;
}

/* proc_task_readdir truncates via next_tid() when a sibling exits mid-scan; check exact nr_threads. */
static int proc_nr_threads(void) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/status", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    char buf[2048];
    long n = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    sc1(__NR_close, fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    for (long i = 0; i + 9 < n; i++) {
        if ((i == 0 || buf[i - 1] == '\n') && c_strncmp(buf + i, "Threads:", 8) == 0) {
            long j = i + 8;
            while (j < n && (buf[j] == ' ' || buf[j] == '\t')) j++;
            int cnt = 0;
            while (j < n && buf[j] >= '0' && buf[j] <= '9') cnt = cnt * 10 + (buf[j++] - '0');
            return cnt;
        }
    }
    return 0;
}

/* Kernel execve() terminates sibling threads before replacing VM; userspace execve() must do the same.
 * SIGSYS stays unmasked everywhere (SA_NODEFER), so tgkill(SIGSYS) wakes even blocked siblings cleanly. */
static void dethread_siblings(void) {
    long pid = sc0(__NR_getpid);
    long self = sc0(__NR_gettid);
    uint64_t owner = ((uint64_t)(uint32_t)pid << 32) | (uint32_t)self;
    __atomic_store_n(&g_dethread_owner, owner, __ATOMIC_RELEASE);
    struct k_timespec ts = { 0, 1000000L };
    for (int round = 0; round < 500; round++) {
        int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
        if (dfd < 0) break;
        int alive = 0, leader_zombie = 0, send = (round == 0 || (round & 3) == 0);
        char dbuf[4096];
        for (;;) {
            long n = sc3(__NR_getdents64, dfd, (long)dbuf, sizeof(dbuf));
            if (n <= 0) break;
            for (long pos = 0; pos < n; ) {
                struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
                if (d->d_name[0] >= '1' && d->d_name[0] <= '9') {
                    long tid = 0;
                    for (const char *s = d->d_name; *s >= '0' && *s <= '9'; s++) tid = tid * 10 + (*s - '0');
                    if (tid == self) {
                        /* current thread */
                    } else if (tid == pid && is_zombie_task(dfd, d->d_name)) {
                        leader_zombie = 1;
                    } else {
                        /* Count even -ESRCH entries since a dying sibling can truncate proc_task_readdir */
                        if (send) (void)sc3(__NR_tgkill, pid, tid, SIGSYS);
                        alive++;
                    }
                }
                pos += d->d_reclen;
            }
        }
        sc1(__NR_close, dfd);
        int expect = (self == pid || !leader_zombie) ? 1 : 2;
        if (alive == 0 && proc_nr_threads() <= expect) break;
        if (round < 4) (void)sc0(__NR_sched_yield);
        else (void)sc2(__NR_nanosleep, (long)&ts, 0);
    }
}

static void unmap_guest_memory(void) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return;

    struct { uintptr_t lo, hi; } to_unmap[512];
    int count = 0;
    char buf[4096];
    char line[512];
    size_t lpos = 0;
    uintptr_t arena_lo = (uintptr_t)g_host_arena;
    uintptr_t arena_hi = arena_lo + HOST_ARENA_SIZE;

    for (;;) {
        long n = sc3(__NR_read, fd, (long)buf, sizeof(buf));
        if (n <= 0) break;
        for (long i = 0; i < n; i++) {
            if (buf[i] == '\n') {
                line[lpos] = '\0';
                const char *p = line;
                uintptr_t lo = parse_hex(p, &p);
                if (*p == '-') {
                    uintptr_t hi = parse_hex(p + 1, &p);
                    int keep = 0;
                    if (lo < g_host_img_hi && hi > g_host_img_lo) keep = 1;
                    if (lo < arena_hi && hi > arena_lo) keep = 1;
                    /* Keep kernel special mappings: [vdso], [vvar], [vvar_vclock], [vsyscall] */
                    for (const char *q = p; *q; q++) {
                        if (q[0] == '[' && q[1] == 'v') { keep = 1; break; }
                    }
                    if (!keep && count < 512) {
                        to_unmap[count].lo = lo;
                        to_unmap[count].hi = hi;
                        count++;
                    }
                }
                lpos = 0;
            } else if (lpos + 1 < sizeof(line)) {
                line[lpos++] = buf[i];
            }
        }
    }
    sc1(__NR_close, fd);

    for (int i = 0; i < count; i++) {
        (void)sc2(__NR_munmap, (long)to_unmap[i].lo, (long)(to_unmap[i].hi - to_unmap[i].lo));
    }
    if (g_orig_brk) (void)sc1(__NR_brk, (long)g_orig_brk);
}

static void close_cloexec_fds(void) {
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return;

    char dbuf[4096];
    for (;;) {
        long n = sc3(__NR_getdents64, dfd, (long)dbuf, sizeof(dbuf));
        if (n <= 0) break;
        long pos = 0;
        while (pos < n) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
            if (d->d_name[0] >= '0' && d->d_name[0] <= '9') {
                int fd = 0;
                for (const char *s = d->d_name; *s >= '0' && *s <= '9'; s++) fd = fd * 10 + (*s - '0');
                if (fd != dfd) {
                    long fl = sc3(__NR_fcntl, fd, F_GETFD, 0);
                    if (fl >= 0 && (fl & FD_CLOEXEC)) (void)sc1(__NR_close, fd);
                }
            }
            pos += d->d_reclen;
        }
    }
    sc1(__NR_close, dfd);
}

static void reset_guest_signals(void) {
    for (int sig = 1; sig <= 64; sig++) {
        if (sig == SIGKILL || sig == SIGSTOP || sig == SIGSYS) continue;
        struct k_sigaction old;
        if (sc4(__NR_rt_sigaction, sig, 0, (long)&old, 8) == 0) {
            if (old.sa_handler_fn != SIG_DFL && old.sa_handler_fn != SIG_IGN) {
                struct k_sigaction dfl;
                memset(&dfl, 0, sizeof(dfl));
                dfl.sa_handler_fn = SIG_DFL;
                (void)sc4(__NR_rt_sigaction, sig, (long)&dfl, 0, 8);
            }
        }
    }
}

static uintptr_t build_guest_stack(int argc, char **argv, int envc, char **envp,
                                   const struct loaded_elf *main_elf, uintptr_t interp_bias,
                                   const char *execfn) {
    long stk = sc6(__NR_mmap, 0, (long)GUEST_STACK_SIZE, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (stk < 0 && stk > -4096) return 0;

    uintptr_t sp = (uintptr_t)stk + GUEST_STACK_SIZE;

    uint8_t rand16[16];
    if (sc3(__NR_getrandom, (long)rand16, sizeof(rand16), 0) != 16) {
        for (int i = 0; i < 16; i++) rand16[i] = (uint8_t)(0xA5 ^ (i * 17));
    }
    sp -= 16;
    uintptr_t rand_addr = sp;
    memcpy((void *)rand_addr, rand16, 16);

    size_t fn_len = c_strlen(execfn) + 1;
    sp -= fn_len;
    uintptr_t execfn_addr = sp;
    memcpy((void *)execfn_addr, execfn, fn_len);

    uintptr_t *argv_ptrs = (uintptr_t *)(g_host_arena + STAGE_OFFSET + STAGE_SIZE - 16384);
    uintptr_t *envp_ptrs = argv_ptrs + 1024;
    if (argc > 1020) argc = 1020;
    if (envc > 1020) envc = 1020;

    for (int i = envc - 1; i >= 0; i--) {
        size_t l = c_strlen(envp[i]) + 1;
        sp -= l;
        memcpy((void *)sp, envp[i], l);
        envp_ptrs[i] = sp;
    }
    for (int i = argc - 1; i >= 0; i--) {
        size_t l = c_strlen(argv[i]) + 1;
        sp -= l;
        memcpy((void *)sp, argv[i], l);
        argv_ptrs[i] = sp;
    }

    uint64_t ruid = g_fake_root ? g_ruid : (uint64_t)sc0(__NR_getuid);
    uint64_t euid = g_fake_root ? g_euid : ruid;
    uint64_t rgid = g_fake_root ? g_rgid : (uint64_t)sc0(__NR_getgid);
    uint64_t egid = g_fake_root ? g_egid : rgid;

    uint64_t auxv[36];
    int ai = 0;
#define PUSH_AUX(k, v) do { auxv[ai++] = (uint64_t)(k); auxv[ai++] = (uint64_t)(v); } while (0)
    PUSH_AUX(AT_PHDR, main_elf->phdr_addr);
    PUSH_AUX(AT_PHENT, main_elf->phent);
    PUSH_AUX(AT_PHNUM, main_elf->phnum);
    PUSH_AUX(AT_PAGESZ, g_page_size);
    PUSH_AUX(AT_BASE, interp_bias);
    PUSH_AUX(AT_FLAGS, 0);
    PUSH_AUX(AT_ENTRY, main_elf->entry);
    PUSH_AUX(AT_UID, ruid);
    PUSH_AUX(AT_EUID, euid);
    PUSH_AUX(AT_GID, rgid);
    PUSH_AUX(AT_EGID, egid);
    PUSH_AUX(AT_SECURE, 0);
    PUSH_AUX(AT_RANDOM, rand_addr);
    PUSH_AUX(AT_EXECFN, execfn_addr);
    if (g_vdso_ehdr) PUSH_AUX(AT_SYSINFO_EHDR, g_vdso_ehdr);
    PUSH_AUX(AT_NULL, 0);
#undef PUSH_AUX

    size_t words = 1 + (size_t)argc + 1 + (size_t)envc + 1 + (size_t)ai;
    sp &= ~15UL;
    if ((words & 1UL) != 0) sp -= 8; /* Keep final RSP 16-byte aligned at _start */

    sp -= words * sizeof(uint64_t);
    uint64_t *p = (uint64_t *)sp;
    *p++ = (uint64_t)argc;
    for (int i = 0; i < argc; i++) *p++ = argv_ptrs[i];
    *p++ = 0;
    for (int i = 0; i < envc; i++) *p++ = envp_ptrs[i];
    *p++ = 0;
    for (int i = 0; i < ai; i++) *p++ = auxv[i];

    return sp;
}

/* Stage argv/envp into g_host_arena, handle #! shebangs, replace guest memory, return entry+sp. */
static int exec_guest_image(int dirfd, const char *guest_path, char *const *u_argv,
                            char *const *u_envp, int unmap_old, int *committed,
                            uintptr_t *out_entry, uintptr_t *out_sp) {
    char *stage = (char *)(g_host_arena + STAGE_OFFSET);
    size_t stage_cap = STAGE_SIZE - 32768; /* leave tail for pointer scratch */
    size_t spos = 0;

    char *s_argv[1024];
    char *s_envp[1024];
    int argc = 0, envc = 0;

    if (u_argv) {
        while (u_argv[argc] && argc < 1016) {
            size_t l = c_strlen(u_argv[argc]) + 1;
            if (spos + l > stage_cap) return -E2BIG;
            memcpy(stage + spos, u_argv[argc], l);
            s_argv[argc++] = stage + spos;
            spos += l;
        }
    }
    if (u_envp) {
        while (u_envp[envc] && envc < 1016) {
            size_t l = c_strlen(u_envp[envc]) + 1;
            if (spos + l > stage_cap) return -E2BIG;
            memcpy(stage + spos, u_envp[envc], l);
            s_envp[envc++] = stage + spos;
            spos += l;
        }
    }

    char cur_vpath[PATH_MAX_LEN];
    char host_path[PATH_MAX_LEN];
    int rc = resolve_guest_path(dirfd, guest_path, 1, host_path, sizeof(host_path),
                                cur_vpath, sizeof(cur_vpath));
    if (rc < 0) return rc;

    int fd = -1;
    for (int depth = 0; depth < 5; depth++) {
        /* Opened without O_CLOEXEC so close_cloexec_fds() does not close it before load_elf_file */
        fd = (int)sc4(__NR_openat, AT_FDCWD, (long)host_path, O_RDONLY, 0);
        if (fd < 0) return fd;

        char hdr[256];
        long n = pread_all(fd, hdr, sizeof(hdr) - 1, 0);
        if (n < 2) { sc1(__NR_close, fd); return -ENOEXEC; }
        hdr[n] = '\0';

        if (hdr[0] == '#' && hdr[1] == '!') {
            sc1(__NR_close, fd);
            fd = -1;
            char *p = hdr + 2;
            while (*p == ' ' || *p == '\t') p++;
            char *interp = p;
            while (*p && *p != ' ' && *p != '\t' && *p != '\n' && *p != '\r') p++;
            char *opt = NULL;
            if (*p == ' ' || *p == '\t') {
                *p++ = '\0';
                while (*p == ' ' || *p == '\t') p++;
                if (*p && *p != '\n' && *p != '\r') {
                    opt = p;
                    while (*p && *p != '\n' && *p != '\r') p++;
                    while (p > opt && (p[-1] == ' ' || p[-1] == '\t')) p--;
                    *p = '\0';
                }
            } else {
                *p = '\0';
            }
            if (!*interp) return -ENOEXEC;

            /* Build new argv: [interp, opt?, cur_vpath, old_argv[1:]...] */
            int add = opt ? 2 : 1;
            int tail_cnt = (argc > 0) ? (argc - 1) : 0;
            if (add + 1 + tail_cnt >= 1020) return -E2BIG;
            for (int i = tail_cnt - 1; i >= 0; i--) s_argv[add + 1 + i] = s_argv[1 + i];

            size_t il = c_strlen(interp) + 1;
            size_t vl = c_strlen(cur_vpath) + 1;
            size_t ol = opt ? (c_strlen(opt) + 1) : 0;
            if (spos + il + vl + ol > stage_cap) return -E2BIG;

            memcpy(stage + spos, interp, il);
            s_argv[0] = stage + spos;
            spos += il;
            if (opt) {
                memcpy(stage + spos, opt, ol);
                s_argv[1] = stage + spos;
                spos += ol;
            }
            memcpy(stage + spos, cur_vpath, vl);
            s_argv[add] = stage + spos;
            spos += vl;
            argc = add + 1 + tail_cnt;

            rc = resolve_guest_path(AT_FDCWD, interp, 1, host_path, sizeof(host_path),
                                    cur_vpath, sizeof(cur_vpath));
            if (rc < 0) return rc;
            continue;
        }
        break;
    }
    if (fd < 0) return -ELOOP;

    /* Validate ELF header + interpreter before tearing down old guest address space */
    Elf64_Ehdr probe_eh;
    if (pread_all(fd, &probe_eh, sizeof(probe_eh), 0) != (long)sizeof(probe_eh) ||
        probe_eh.e_ident[EI_MAG0] != ELFMAG0 || probe_eh.e_ident[EI_MAG1] != ELFMAG1 ||
        probe_eh.e_ident[EI_MAG2] != ELFMAG2 || probe_eh.e_ident[EI_MAG3] != ELFMAG3 ||
        probe_eh.e_ident[EI_CLASS] != ELFCLASS64 || probe_eh.e_machine != TARGET_ELF_MACHINE) {
        sc1(__NR_close, fd);
        return -ENOEXEC;
    }

    if (unmap_old) {
        if (committed) *committed = 1;
        dethread_siblings();
        sysv_on_exec();
        nl_pending_reset();
        unmap_guest_memory();
        close_cloexec_fds();
        reset_guest_signals();
        reset_guest_tls();
    }

    struct loaded_elf main_elf;
    rc = load_elf_file(fd, &main_elf);
    sc1(__NR_close, fd);
    if (rc < 0) return rc;

    uintptr_t entry = main_elf.entry;
    uintptr_t interp_bias = 0;

    if (main_elf.has_interp) {
        char interp_host[PATH_MAX_LEN];
        rc = resolve_guest_path(AT_FDCWD, main_elf.interp, 1, interp_host, sizeof(interp_host),
                                NULL, 0);
        if (rc < 0) return rc;
        int ifd = (int)sc4(__NR_openat, AT_FDCWD, (long)interp_host, O_RDONLY | O_CLOEXEC, 0);
        if (ifd < 0) return ifd;
        struct loaded_elf interp_elf;
        rc = load_elf_file(ifd, &interp_elf);
        sc1(__NR_close, ifd);
        if (rc < 0) return rc;
        entry = interp_elf.entry;
        interp_bias = interp_elf.load_bias;
    }

    size_t vlen = c_strlen(cur_vpath) + 1;
    memcpy(g_guest_exe, cur_vpath, vlen);

    uintptr_t sp = build_guest_stack(argc, s_argv, envc, s_envp, &main_elf, interp_bias, g_guest_exe);
    if (!sp) return -ENOMEM;

    *out_entry = entry;
    *out_sp = sp;
    return 0;
}

static void patch_fake_stat(void *buf) {
    if (!g_fake_root || !buf) return;
    struct stat *st = (struct stat *)buf;
    if (st->st_uid == g_real_uid) st->st_uid = 0;
    if (st->st_gid == g_real_gid) st->st_gid = 0;
}

static void patch_fake_statx(void *buf) {
    if (!g_fake_root || !buf) return;
    struct statx *stx = (struct statx *)buf;
    if (stx->stx_uid == g_real_uid) stx->stx_uid = 0;
    if (stx->stx_gid == g_real_gid) stx->stx_gid = 0;
}

/* --- SIGSYS syscall dispatcher --- */

/* Android untrusted_app SELinux denies hard links (linkat -> EACCES/EPERM); fall back to copy. */
static long host_linkat_or_copy(const char *src, const char *dst, long flags) {
    long r = sc5(__NR_linkat, AT_FDCWD, (long)src, AT_FDCWD, (long)dst, flags);
    if (r == 0 || (r != -EACCES && r != -EPERM)) return r;

    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)src, (long)&st,
                  (flags & AT_SYMLINK_FOLLOW) ? 0 : AT_SYMLINK_NOFOLLOW);
    if (sr < 0) return sr;
    if (S_ISDIR(st.st_mode)) return -EPERM;

    /* Fail with EEXIST if dst already exists, matching linkat semantics */
    struct stat dst_st;
    if (sc4(__NR_newfstatat, AT_FDCWD, (long)dst, (long)&dst_st, AT_SYMLINK_NOFOLLOW) == 0) {
        return -EEXIST;
    }

    if (S_ISLNK(st.st_mode)) {
        char target[PATH_MAX_LEN];
        long tl = sc4(__NR_readlinkat, AT_FDCWD, (long)src, (long)target, sizeof(target) - 1);
        if (tl < 0) return tl;
        target[tl] = '\0';
        return sc3(__NR_symlinkat, (long)target, AT_FDCWD, (long)dst);
    }

    int in_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)src, O_RDONLY | O_CLOEXEC, 0);
    if (in_fd < 0) return in_fd;
    int out_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)dst,
                          O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, (st.st_mode & 0777) | 0600);
    if (out_fd < 0) {
        sc1(__NR_close, in_fd);
        return out_fd;
    }
    char cbuf[4096];
    long err = 0;
    for (;;) {
        long nr = sc3(__NR_read, in_fd, (long)cbuf, sizeof(cbuf));
        if (nr == 0) break;
        if (nr < 0) {
            if (nr == -EINTR) continue;
            err = nr;
            break;
        }
        long off = 0;
        while (off < nr) {
            long nw = sc3(__NR_write, out_fd, (long)(cbuf + off), nr - off);
            if (nw < 0) {
                if (nw == -EINTR) continue;
                err = nw;
                break;
            }
            off += nw;
        }
        if (err < 0) break;
    }
    sc1(__NR_close, in_fd);
    sc1(__NR_close, out_fd);
    if (err < 0) {
        sc3(__NR_unlinkat, AT_FDCWD, (long)dst, 0);
        return err;
    }
    return 0;
}

static long handle_readlinkat(int dirfd, const char *path, char *buf, size_t bufsiz,
                              char *host, char *vpath) {
    /* Linux allows readlinkat(O_PATH|O_NOFOLLOW fd, "", ...) since 2.6.39 (used by systemd-tmpfiles) */
    if (path && path[0] == '\0') {
        return sc4(__NR_readlinkat, dirfd, (long)"", (long)buf, (long)bufsiz);
    }
    int rc = resolve_guest_path(dirfd, path, 0, host, PATH_MAX_LEN, vpath, PATH_MAX_LEN);
    if (rc < 0) return rc;

    if (g_guest_exe[0] && is_proc_self_exe(vpath)) {
        size_t len = c_strlen(g_guest_exe);
        size_t n = len < bufsiz ? len : bufsiz;
        memcpy(buf, g_guest_exe, n);
        return (long)n;
    }

    long r = sc4(__NR_readlinkat, AT_FDCWD, (long)host, (long)buf, (long)bufsiz);
    if (r > 0 && c_strncmp(vpath, "/proc/", 6) == 0) {
        /* Reuse host/vpath scratch buffers to stay well inside Go's 32 KiB gsignal stack */
        size_t n = (size_t)r < PATH_MAX_LEN - 1 ? (size_t)r : PATH_MAX_LEN - 1;
        memcpy(host, buf, n);
        host[n] = '\0';
        if (strip_rootfs_prefix(host, vpath, PATH_MAX_LEN) == 1) {
            size_t sl = c_strlen(vpath);
            size_t copy = sl < bufsiz ? sl : bufsiz;
            memcpy(buf, vpath, copy);
            return (long)copy;
        }
    }
    return r;
}

static long handle_sock_unix(long nr, long fd, const struct sockaddr *addr, long addrlen, char *hpath) {
    if (nr == __NR_bind && addr && addrlen == 12 && addr->sa_family == K_AF_NETLINK) {
        long r = sc3(__NR_bind, fd, (long)addr, addrlen);
        if (r == -EACCES) {
            struct k_sockaddr_nl sa;
            memcpy(&sa, addr, sizeof(sa));
            /* Android 11+ SELinux denies anonymous netlink_route bind (Bionic skips bind and relies on sendto auto-bind) */
            if (sa.nl_pid == 0 && sa.nl_groups == 0) {
                __atomic_store_n(&g_nl_bind_denied, 1, __ATOMIC_RELEASE);
                return 0;
            }
        }
        return r;
    }
    if (addr && addrlen > (long)sizeof(sa_family_t) && addr->sa_family == AF_UNIX) {
        const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
        size_t path_cap = (size_t)addrlen - offsetof(struct sockaddr_un, sun_path);
        if (path_cap > 0 && un->sun_path[0] == '/') {
            char gpath[sizeof(un->sun_path) + 1];
            size_t n = path_cap < sizeof(un->sun_path) ? path_cap : sizeof(un->sun_path);
            memcpy(gpath, un->sun_path, n);
            gpath[n] = '\0';

            int rc = resolve_guest_path(AT_FDCWD, gpath, 0, hpath, PATH_MAX_LEN, NULL, 0);
            if (rc < 0) return rc;
            size_t hlen = c_strlen(hpath);
            struct sockaddr_un nun;
            memset(&nun, 0, sizeof(nun));
            nun.sun_family = AF_UNIX;

            if (hlen < sizeof(un->sun_path)) {
                memcpy(nun.sun_path, hpath, hlen + 1);
                return sc3(nr, fd, (long)&nun, (long)(offsetof(struct sockaddr_un, sun_path) + hlen + 1));
            }

            /* Work around AF_UNIX sun_path[108] limit via /proc/self/fd/<parent_dfd>/<basename> */
            size_t slash = hlen;
            while (slash > 0 && hpath[slash - 1] != '/') slash--;
            if (slash > 0 && slash < hlen) {
                const char *base = hpath + slash;
                size_t blen = hlen - slash;
                hpath[slash - 1] = '\0';
                int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)(slash == 1 ? "/" : hpath),
                                   O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
                if (dfd >= 0) {
                    const char *pfx = "/proc/self/fd/";
                    size_t pos = c_strlen(pfx);
                    memcpy(nun.sun_path, pfx, pos);
                    int tmp = dfd;
                    char rev[16];
                    int ri = 0;
                    if (tmp == 0) rev[ri++] = '0';
                    while (tmp > 0 && ri < 15) { rev[ri++] = (char)('0' + (tmp % 10)); tmp /= 10; }
                    while (ri--) nun.sun_path[pos++] = rev[ri];
                    nun.sun_path[pos++] = '/';
                    if (pos + blen < sizeof(nun.sun_path)) {
                        memcpy(nun.sun_path + pos, base, blen + 1);
                        long r = sc3(nr, fd, (long)&nun,
                                     (long)(offsetof(struct sockaddr_un, sun_path) + pos + blen + 1));
                        sc1(__NR_close, dfd);
                        return r;
                    }
                    sc1(__NR_close, dfd);
                }
            }
        }
    }
    return sc3(nr, fd, (long)addr, addrlen);
}

/* Translate SCM_CREDENTIALS uid/gid under fake-root so GDBus EXTERNAL auth avoids EPERM. */
static long handle_sendmsg(long fd, const struct k_msghdr *msg, long flags) {
    if (!g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred) ||
        msg->msg_controllen > 1024) {
        return sc3(__NR_sendmsg, fd, (long)msg, flags);
    }
    size_t clen = (size_t)msg->msg_controllen;
    const uint8_t *src = (const uint8_t *)msg->msg_control;
    int need = 0;
    size_t off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, src + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            need = 1;
            break;
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    if (!need) return sc3(__NR_sendmsg, fd, (long)msg, flags);

    uint8_t cbuf[1024] __attribute__((aligned(8)));
    memcpy(cbuf, src, clen);
    off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, cbuf + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            struct k_ucred cr;
            memcpy(&cr, cbuf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_euid || cr.uid == g_ruid) cr.uid = g_real_uid;
            if (cr.gid == g_egid || cr.gid == g_rgid) cr.gid = g_real_gid;
            memcpy(cbuf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    struct k_msghdr nm = *msg;
    nm.msg_control = cbuf;
    return sc3(__NR_sendmsg, fd, (long)&nm, flags);
}

static long handle_recvmsg(long fd, struct k_msghdr *msg, long flags, char *pbuf) {
    long nl_ret = try_recvmsg_nl(fd, msg, flags, pbuf);
    if (nl_ret >= 0) return nl_ret;
    long ret = sc3(__NR_recvmsg, fd, (long)msg, flags);
    if (ret < 0 || !g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
        return ret;
    }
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
            memcpy(&cr, buf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_real_uid) cr.uid = 0;
            if (cr.gid == g_real_gid) cr.gid = 0;
            memcpy(buf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    return ret;
}

static void __attribute__((noreturn)) enter_guest(uintptr_t entry, uintptr_t sp);

struct exec_on_host_args {
    int dfd;
    const char *epath;
    char *const *eargv;
    char *const *eenvp;
    int committed;
    uintptr_t entry;
    uintptr_t sp;
};

static int __attribute__((noinline)) exec_on_host_thunk(void *p) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    return exec_guest_image(a->dfd, a->epath, a->eargv, a->eenvp, 1, &a->committed, &a->entry, &a->sp);
}

static int __attribute__((noinline)) call_with_stack(uintptr_t new_sp, int (*fn)(void *), void *arg) {
    new_sp &= ~15UL;
    int ret;
#if defined(__x86_64__)
    __asm__ volatile(
        "mov %%rsp, %%rbx\n"
        "mov %1, %%rsp\n"
        "mov %3, %%rdi\n"
        "call *%2\n"
        "mov %%rbx, %%rsp\n"
        : "=a"(ret)
        : "r"(new_sp), "r"(fn), "r"(arg)
        : "rbx", "rcx", "rdx", "rsi", "rdi", "r8", "r9", "r10", "r11", "memory", "cc"
    );
#elif defined(__aarch64__)
    register uintptr_t r_sp __asm__("x9") = new_sp;
    register void *r_fn __asm__("x10") = (void *)fn;
    register void *r_arg __asm__("x0") = arg;
    __asm__ volatile(
        "mov x19, sp\n"
        "mov sp, %1\n"
        "blr %2\n"
        "mov sp, x19\n"
        : "+r"(r_arg), "+r"(r_sp), "+r"(r_fn)
        :
        : "x1", "x2", "x3", "x4", "x5", "x6", "x7", "x8",
          "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x19", "x30",
          "memory", "cc"
    );
    ret = (int)(long)r_arg;
#endif
    return ret;
}

static void __attribute__((noinline, noreturn)) finish_exec_on_host(void *p, uint64_t saved_mask) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    uintptr_t entry = a->entry, sp = a->sp;
    __atomic_store_n(&g_dethread_owner, 0, __ATOMIC_RELEASE);
    __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
    /* Restore main-thread SIGSYS altstack (clone(CLONE_VM) cleared it in worker-thread parents) */
    stack_t ss;
    ss.ss_sp = g_host_arena;
    ss.ss_flags = 0;
    ss.ss_size = ALTSTACK_SIZE;
    (void)sc2(__NR_sigaltstack, (long)&ss, 0);
    saved_mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
    (void)sc4(__NR_rt_sigprocmask, SIG_SETMASK, (long)&saved_mask, 0, 8);
    enter_guest(entry, sp);
}

static int exec_host_and_enter(void *p) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    uint64_t saved_mask = 0;
    memcpy(&saved_mask, &a->entry, sizeof(saved_mask)); /* stashed by caller before exec */
    a->entry = 0;
    int rc = exec_on_host_thunk(a);
    if (rc < 0) {
        int committed = a->committed;
        __atomic_store_n(&g_dethread_owner, 0, __ATOMIC_RELEASE);
        __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
        if (committed) sc1(__NR_exit_group, 127);
        return rc;
    }
    finish_exec_on_host(a, saved_mask);
}

static int __attribute__((noinline)) do_sigaltstack_thunk(void *p) {
    return (int)sc2(__NR_sigaltstack, (long)p, 0);
}

static long host_open_with_proc_fallback(const char *hpath, long flags, long mode) {
    long r = sc4(__NR_openat, AT_FDCWD, (long)hpath, flags, mode);
    /* Android SELinux denies /proc/self/ns (Nix saveMountNamespace throws) and /proc/bus/pci/devices (libpci exits 1 in Chromium GPU process) */
    if (r == -EACCES && (flags & O_ACCMODE) == O_RDONLY &&
        (c_strncmp(hpath, "/proc/self/ns/", 14) == 0 ||
         c_strncmp(hpath, "/proc/thread-self/ns/", 21) == 0 ||
         c_strcmp(hpath, "/proc/bus/pci/devices") == 0)) {
        r = sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
    }
    return r;
}

static long vcred_setres(int priv, uint32_t *r, uint32_t *e, uint32_t *s, uint32_t *fs,
                         uint32_t nr, uint32_t ne, uint32_t ns) {
    const uint32_t NO = (uint32_t)-1;
    if (!priv) {
        if (nr != NO && nr != *r && nr != *e && nr != *s) return -EPERM;
        if (ne != NO && ne != *r && ne != *e && ne != *s) return -EPERM;
        if (ns != NO && ns != *r && ns != *e && ns != *s) return -EPERM;
    }
    if (nr != NO) *r = nr;
    if (ne != NO) *e = ne;
    if (ns != NO) *s = ns;
    *fs = *e;
    return 0;
}

static void __attribute__((noinline)) sigsys_dispatch(int sig, siginfo_t *info, void *ucontext) {
    (void)sig;
    (void)info;
    ucontext_t *uc = (ucontext_t *)ucontext;
#if defined(__x86_64__)
    greg_t *g = uc->uc_mcontext.gregs;
    long nr = g[REG_RAX];
    long a1 = g[REG_RDI];
    long a2 = g[REG_RSI];
    long a3 = g[REG_RDX];
    long a4 = g[REG_R10];
    long a5 = g[REG_R8];
    long a6 = g[REG_R9];
    uintptr_t pc = (uintptr_t)g[REG_RIP];
#elif defined(__aarch64__)
    long nr = (long)uc->uc_mcontext.regs[8];
    long a1 = (long)uc->uc_mcontext.regs[0];
    long a2 = (long)uc->uc_mcontext.regs[1];
    long a3 = (long)uc->uc_mcontext.regs[2];
    long a4 = (long)uc->uc_mcontext.regs[3];
    long a5 = (long)uc->uc_mcontext.regs[4];
    long a6 = (long)uc->uc_mcontext.regs[5];
    uintptr_t pc = (uintptr_t)uc->uc_mcontext.pc;
#endif
    (void)a6;
    long ret = -ENOSYS;
    char p1[PATH_MAX_LEN];
    char p2[PATH_MAX_LEN];

    /* Guard against infinite recursion if Android's own Zygote seccomp traps a host syscall */
    if (pc >= g_host_text_lo && pc < g_host_text_hi) {
        write_str(2, "lkernel: host syscall blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
#if defined(__x86_64__)
        g[REG_RAX] = -ENOSYS;
#elif defined(__aarch64__)
        uc->uc_mcontext.regs[0] = (uint64_t)-ENOSYS;
#endif
        return;
    }

    switch (nr) {
    /* --- Open / Create --- */
#ifdef __NR_open
    case __NR_open: {
        int follow = !((a2 & (O_NOFOLLOW | O_CREAT)) == (O_NOFOLLOW | O_CREAT) || (a2 & O_NOFOLLOW));
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, follow, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : host_open_with_proc_fallback(p1, a2, a3);
        break;
    }
#endif
#ifdef __NR_creat
    case __NR_creat: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(__NR_openat, AT_FDCWD, (long)p1, O_CREAT | O_WRONLY | O_TRUNC, a2);
        break;
    }
#endif
    case __NR_openat: {
        int follow = !(a3 & O_NOFOLLOW);
        int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : host_open_with_proc_fallback(p1, a3, a4);
        break;
    }

    /* --- Stat / Access (always forward via modern *at syscalls allowed by Android Zygote seccomp) --- */
#ifdef __NR_stat
    case __NR_stat: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a2, 0);
        if (ret == 0) patch_fake_stat((void *)a2);
        break;
    }
#endif
#ifdef __NR_lstat
    case __NR_lstat: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a2, AT_SYMLINK_NOFOLLOW);
        if (ret == 0) patch_fake_stat((void *)a2);
        break;
    }
#endif
    case __NR_fstat:
        ret = sc2(__NR_fstat, a1, a2);
        if (ret == 0) patch_fake_stat((void *)a2);
        break;
    case __NR_newfstatat: {
        if ((a4 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0') {
            ret = sc4(__NR_newfstatat, a1, a2, a3, a4);
        } else {
            int follow = !(a4 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
            ret = rc < 0 ? rc : sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a3, a4);
        }
        if (ret == 0) patch_fake_stat((void *)a3);
        break;
    }
    case __NR_statx: {
        if ((a3 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0') {
            ret = sc5(__NR_statx, a1, a2, a3, a4, a5);
        } else {
            int follow = !(a3 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
            ret = rc < 0 ? rc : sc5(__NR_statx, AT_FDCWD, (long)p1, a3, a4, a5);
        }
        if (ret == 0) patch_fake_statx((void *)a5);
        break;
    }
#ifdef __NR_access
    case __NR_access: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_faccessat, AT_FDCWD, (long)p1, a2);
        break;
    }
#endif
    case __NR_faccessat: {
        int rc = resolve_guest_path((int)a1, (const char *)a2, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_faccessat, AT_FDCWD, (long)p1, a3);
        break;
    }
    case __NR_faccessat2: {
        int follow = !(a4 & AT_SYMLINK_NOFOLLOW);
        int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
        /* Android Zygote seccomp blocks faccessat2 (439); forward via faccessat */
        ret = rc < 0 ? rc : sc3(__NR_faccessat, AT_FDCWD, (long)p1, a3);
        break;
    }

    /* --- Readlink / Symlink / Link / Rename / Unlink / Dir --- */
#ifdef __NR_readlink
    case __NR_readlink:
        ret = handle_readlinkat(AT_FDCWD, (const char *)a1, (char *)a2, (size_t)a3, p1, p2);
        break;
#endif
    case __NR_readlinkat:
        ret = handle_readlinkat((int)a1, (const char *)a2, (char *)a3, (size_t)a4, p1, p2);
        break;
#ifdef __NR_symlink
    case __NR_symlink: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a2, 0, p2, sizeof(p2), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
        break;
    }
#endif
    case __NR_symlinkat: {
        int rc = resolve_guest_path((int)a2, (const char *)a3, 0, p2, sizeof(p2), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
        break;
    }
#ifdef __NR_link
    case __NR_link: {
        int r1 = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        int r2 = r1 < 0 ? r1 : resolve_guest_path(AT_FDCWD, (const char *)a2, 0, p2, sizeof(p2), NULL, 0);
        ret = r2 < 0 ? r2 : host_linkat_or_copy(p1, p2, 0);
        break;
    }
#endif
    case __NR_linkat: {
        int follow = (a5 & AT_SYMLINK_FOLLOW) != 0;
        int r1 = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
        int r2 = r1 < 0 ? r1 : resolve_guest_path((int)a3, (const char *)a4, 0, p2, sizeof(p2), NULL, 0);
        ret = r2 < 0 ? r2 : host_linkat_or_copy(p1, p2, a5);
        break;
    }
#ifdef __NR_rename
    case __NR_rename: {
        int r1 = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        int r2 = r1 < 0 ? r1 : resolve_guest_path(AT_FDCWD, (const char *)a2, 0, p2, sizeof(p2), NULL, 0);
        ret = r2 < 0 ? r2 : sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2, 0);
        break;
    }
#endif
#ifdef __NR_renameat
    case __NR_renameat:
#endif
    case __NR_renameat2: {
        int r1 = resolve_guest_path((int)a1, (const char *)a2, 0, p1, sizeof(p1), NULL, 0);
        int r2 = r1 < 0 ? r1 : resolve_guest_path((int)a3, (const char *)a4, 0, p2, sizeof(p2), NULL, 0);
        if (r2 < 0) ret = r2;
        else ret = sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2,
                       nr == __NR_renameat2 ? a5 : 0);
        break;
    }
#ifdef __NR_unlink
    case __NR_unlink: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, 0);
        break;
    }
#endif
    case __NR_unlinkat: {
        int rc = resolve_guest_path((int)a1, (const char *)a2, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, a3);
        break;
    }
#ifdef __NR_rmdir
    case __NR_rmdir: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, AT_REMOVEDIR);
        break;
    }
#endif
#ifdef __NR_mkdir
    case __NR_mkdir: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a2);
        break;
    }
#endif
    case __NR_mkdirat: {
        int rc = resolve_guest_path((int)a1, (const char *)a2, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a3);
        break;
    }
#ifdef __NR_mknod
    case __NR_mknod: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(__NR_mknodat, AT_FDCWD, (long)p1, a2, a3);
        break;
    }
#endif
    case __NR_mknodat: {
        int rc = resolve_guest_path((int)a1, (const char *)a2, 0, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(__NR_mknodat, AT_FDCWD, (long)p1, a3, a4);
        break;
    }

    /* --- Metadata / Cwd / Statfs / Xattr --- */
#ifdef __NR_chmod
    case __NR_chmod: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a2);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        break;
    }
#endif
    case __NR_fchmodat: {
        int rc = resolve_guest_path((int)a1, (const char *)a2, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a3);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        break;
    }
#if defined(__NR_chown) || defined(__NR_lchown)
    case __NR_chown:
    case __NR_lchown: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, nr == __NR_chown, p1, sizeof(p1), NULL, 0);
        if (rc < 0) ret = rc;
        else if (g_fake_root) {
            /* Use AT_SYMLINK_NOFOLLOW for lchown so dangling symlinks during pacman extract succeed */
            struct stat st;
            ret = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st,
                      nr == __NR_lchown ? AT_SYMLINK_NOFOLLOW : 0);
        } else {
            ret = sc5(__NR_fchownat, AT_FDCWD, (long)p1, a2, a3,
                      nr == __NR_lchown ? AT_SYMLINK_NOFOLLOW : 0);
        }
        break;
    }
#endif
    case __NR_fchownat: {
        if ((a5 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0') {
            ret = g_fake_root ? 0 : sc5(__NR_fchownat, a1, a2, a3, a4, a5);
        } else {
            int follow = !(a5 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
            if (rc < 0) ret = rc;
            else if (g_fake_root) ret = 0;
            else ret = sc5(__NR_fchownat, AT_FDCWD, (long)p1, a3, a4, a5);
        }
        break;
    }
    case __NR_fchown:
        ret = g_fake_root ? 0 : sc3(__NR_fchown, a1, a2, a3);
        break;
    case __NR_truncate: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc2(__NR_truncate, (long)p1, a2);
        break;
    }
#ifdef __NR_utime
    case __NR_utime: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        if (rc < 0) { ret = rc; break; }
        struct k_timespec ts[2];
        if (a2) {
            const struct k_utimbuf *ub = (const struct k_utimbuf *)a2;
            ts[0].tv_sec = ub->actime; ts[0].tv_nsec = 0;
            ts[1].tv_sec = ub->modtime; ts[1].tv_nsec = 0;
        }
        ret = sc4(__NR_utimensat, AT_FDCWD, (long)p1, a2 ? (long)ts : 0, 0);
        break;
    }
#endif
#if defined(__NR_utimes) || defined(__NR_futimesat)
    case __NR_utimes:
    case __NR_futimesat: {
        int dfd = (nr == __NR_utimes) ? AT_FDCWD : (int)a1;
        const char *upath = (nr == __NR_utimes) ? (const char *)a1 : (const char *)a2;
        const struct k_timeval *tv = (const struct k_timeval *)((nr == __NR_utimes) ? a2 : a3);
        int rc = resolve_guest_path(dfd, upath, 1, p1, sizeof(p1), NULL, 0);
        if (rc < 0) { ret = rc; break; }
        struct k_timespec ts[2];
        if (tv) {
            ts[0].tv_sec = tv[0].tv_sec; ts[0].tv_nsec = tv[0].tv_usec * 1000L;
            ts[1].tv_sec = tv[1].tv_sec; ts[1].tv_nsec = tv[1].tv_usec * 1000L;
        }
        ret = sc4(__NR_utimensat, AT_FDCWD, (long)p1, tv ? (long)ts : 0, 0);
        break;
    }
#endif
    case __NR_utimensat: {
        if (!a2) {
            ret = sc4(__NR_utimensat, a1, 0, a3, a4);
        } else {
            int follow = !(a4 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path((int)a1, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
            ret = rc < 0 ? rc : sc4(__NR_utimensat, AT_FDCWD, (long)p1, a3, a4);
        }
        break;
    }
    case __NR_chdir: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc1(__NR_chdir, (long)p1);
        break;
    }
    case __NR_chroot: {
        if (!g_fake_root || g_euid != 0) { ret = -EPERM; break; }
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        if (rc < 0) { ret = rc; break; }
        struct stat st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st, 0);
        if (sr < 0) { ret = sr; break; }
        if (!S_ISDIR(st.st_mode)) { ret = -ENOTDIR; break; }
        size_t nl = c_strlen(p1);
        while (nl > 1 && p1[nl - 1] == '/') nl--;
        memcpy(g_rootfs, p1, nl);
        g_rootfs[nl] = '\0';
        g_rootfs_len = nl;
        ret = 0;
        break;
    }
    case __NR_getcwd: {
        long r = sc2(__NR_getcwd, (long)p1, sizeof(p1));
        if (r < 0) {
            ret = r;
        } else {
            char vcwd[PATH_MAX_LEN];
            if (strip_rootfs_prefix(p1, vcwd, sizeof(vcwd)) != 1) {
                size_t l = c_strlen(p1);
                memcpy(vcwd, p1, l + 1);
            }
            size_t need = c_strlen(vcwd) + 1;
            if (need > (size_t)a2) ret = -ERANGE;
            else { memcpy((void *)a1, vcwd, need); ret = (long)need; }
        }
        break;
    }
    case __NR_statfs: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, 1, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc2(__NR_statfs, (long)p1, a2);
        break;
    }
    case __NR_getxattr:
    case __NR_lgetxattr: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, nr == __NR_getxattr, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc4(nr, (long)p1, a2, a3, a4);
        break;
    }
    case __NR_listxattr:
    case __NR_llistxattr: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, nr == __NR_listxattr, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(nr, (long)p1, a2, a3);
        break;
    }
    case __NR_setxattr:
    case __NR_lsetxattr: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, nr == __NR_setxattr, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc5(nr, (long)p1, a2, a3, a4, a5);
        break;
    }
    case __NR_removexattr:
    case __NR_lremovexattr: {
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a1, nr == __NR_removexattr, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc2(nr, (long)p1, a2);
        break;
    }
    case __NR_connect:
    case __NR_bind:
        ret = handle_sock_unix(nr, a1, (const struct sockaddr *)a2, a3, p1);
        break;
    case __NR_sendto:
        ret = handle_sendto_nl(a1, (const void *)a2, (size_t)a3, a4, (const void *)a5, a6);
        break;
    case __NR_sendmsg:
        ret = handle_sendmsg(a1, (const struct k_msghdr *)a2, a3);
        break;
    case __NR_recvmsg:
        ret = handle_recvmsg(a1, (struct k_msghdr *)a2, a3, p1);
        break;
    case __NR_getsockname:
        ret = sc3(__NR_getsockname, a1, a2, a3);
        if (ret == 0 && a2 && a3 && __atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE)) {
            uint32_t alen = *(uint32_t *)a3;
            if (alen >= 12) {
                struct k_sockaddr_nl sa;
                memcpy(&sa, (const void *)a2, sizeof(sa));
                if (sa.nl_family == K_AF_NETLINK && sa.nl_pid == 0) {
                    /* Match kernel's auto-bind nl_pid assigned on the first sendto() */
                    sa.nl_pid = (uint32_t)sc0(__NR_getpid);
                    memcpy((void *)a2, &sa, sizeof(sa));
                }
            }
        }
        break;
    case __NR_getsockopt:
        ret = sc5(__NR_getsockopt, a1, a2, a3, a4, a5);
        if (ret == 0 && g_fake_root && a2 == K_SOL_SOCKET && a3 == K_SO_PEERCRED &&
            a4 && a5 && *(uint32_t *)a5 >= sizeof(struct k_ucred)) {
            struct k_ucred *cr = (struct k_ucred *)a4;
            if (cr->uid == g_real_uid) cr->uid = 0;
            if (cr->gid == g_real_gid) cr->gid = 0;
        }
        break;
    case __NR_ioctl: {
        uint32_t cmd = (uint32_t)a2;
        ret = g_tcgets2_denied ? -EACCES : sc3(__NR_ioctl, a1, a2, a3);
        /* Android SELinux untrusted_app ioctl xperm allows TCGETS/TCSETS* but denies TCGETS2/TCSETS*2 (glibc 2.42+) */
        if ((ret == -EACCES || ret == -EPERM) && a3 != 0) {
            g_tcgets2_denied = 1;
            if (cmd == K_TCGETS2) {
                struct k_termios2 t2;
                memset(&t2, 0, sizeof(t2));
                ret = sc3(__NR_ioctl, a1, K_TCGETS, (long)&t2);
                if (ret == 0) {
                    t2.c_ispeed = 38400;
                    t2.c_ospeed = 38400;
                    memcpy((void *)a3, &t2, sizeof(t2));
                }
            } else if (cmd == K_TCSETS2 || cmd == K_TCSETSW2 || cmd == K_TCSETSF2) {
                uint32_t legacy = (cmd == K_TCSETS2) ? K_TCSETS :
                                  (cmd == K_TCSETSW2) ? K_TCSETSW : K_TCSETSF;
                struct k_termios tio;
                memcpy(&tio, (const void *)a3, sizeof(tio));
                if ((tio.c_cflag & 0010017U) == 0010000U) {
                    tio.c_cflag = (tio.c_cflag & ~0010017U) | 0000017U;
                }
                ret = sc3(__NR_ioctl, a1, legacy, (long)&tio);
            }
        }
        break;
    }

    /* --- Process / Exec / Signals --- */
    case __NR_execve:
    case __NR_execveat: {
        /* Always pivot exec onto g_host_arena's dedicated exec stack so fork()+execve() from
         * a worker thread (whose sigaltstack was cleared by clone(CLONE_VM)) never unmaps its own stack. */
        while (__atomic_test_and_set(&g_exec_lock, __ATOMIC_ACQUIRE)) {
            cpu_relax();
        }
        static struct exec_on_host_args ea;
        ea.dfd = (nr == __NR_execve) ? AT_FDCWD : (int)a1;
        ea.epath = (nr == __NR_execve) ? (const char *)a1 : (const char *)a2;
        ea.eargv = (nr == __NR_execve) ? (char *const *)a2 : (char *const *)a3;
        ea.eenvp = (nr == __NR_execve) ? (char *const *)a3 : (char *const *)a4;
        ea.committed = 0;
        uint64_t saved_mask = 0;
        memcpy(&saved_mask, &uc->uc_sigmask, 8);
        ea.entry = saved_mask;
        ea.sp = 0;
        uintptr_t estk = (uintptr_t)g_host_arena + EXECSTACK_OFFSET + EXECSTACK_SIZE;
        ret = call_with_stack(estk, exec_host_and_enter, &ea);
        break;
    }
#ifdef __NR_vfork
    case __NR_vfork:
        /* Avoid shared VM across userspace execve */
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        break;
#endif
    case __NR_clone: {
        /* Only trapped when CLONE_VFORK is set (e.g. glibc posix_spawn).
         * Strip CLONE_VM|CLONE_VFORK so userspace execve won't tear down parent VM or deadlock. */
        long flags = a1 & ~(long)(CLONE_VM | CLONE_VFORK);
        long r = sc5(__NR_clone, flags, 0, a3, a4, a5);
        if (r == 0 && a2 != 0) {
#if defined(__x86_64__)
            g[REG_RSP] = a2;
#elif defined(__aarch64__)
            uc->uc_mcontext.sp = (uint64_t)a2;
#endif
        }
        ret = r;
        break;
    }
    case __NR_sigaltstack: {
        /* rt_sigreturn runs restore_altstack(&uc->uc_stack), overwriting any kernel sigaltstack
         * called inside the handler — so mutate uc->uc_stack directly (just like uc->uc_sigmask).
         * Hide g_host_arena and ignore undersized stacks (<32 KiB, e.g. Nix's 22 KiB heap stack),
         * while letting Go's 32 KiB gsignal stack through cleanly. */
        _Static_assert(offsetof(ucontext_t, uc_stack) == 16 && sizeof(stack_t) == 24,
                       "ucontext_t.uc_stack layout mismatch");
        int is_host = (uc->uc_stack.ss_sp == g_host_arena);
#if defined(__x86_64__)
        uintptr_t gsp = (uintptr_t)g[REG_RSP];
#elif defined(__aarch64__)
        uintptr_t gsp = (uintptr_t)uc->uc_mcontext.sp;
#endif
        uintptr_t slo = (uintptr_t)uc->uc_stack.ss_sp;
        int guest_on_stack = (!is_host && !(uc->uc_stack.ss_flags & SS_DISABLE) &&
                              gsp > slo && gsp - slo <= uc->uc_stack.ss_size);
        stack_t old = uc->uc_stack;
        if (is_host) {
            memset(&old, 0, sizeof(old));
            old.ss_flags = SS_DISABLE;
        } else if (guest_on_stack) {
            old.ss_flags |= SS_ONSTACK;
        } else {
            old.ss_flags &= ~SS_ONSTACK;
        }
        ret = 0;
        if (a1) {
            stack_t req;
            memcpy(&req, (const void *)a1, sizeof(req));
            int bad_flags = req.ss_flags & ~(SS_DISABLE | SS_ONSTACK | (int)0x80000000U);
            if (bad_flags) {
                ret = -EINVAL;
            } else if (guest_on_stack) {
                ret = -EPERM;
            } else if (req.ss_flags & SS_DISABLE) {
                if (!is_host) {
                    stack_t dis = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
                    while (__atomic_test_and_set(&g_exec_lock, __ATOMIC_ACQUIRE)) cpu_relax();
                    ret = call_with_stack((uintptr_t)g_host_arena + EXECSTACK_OFFSET + EXECSTACK_SIZE,
                                          do_sigaltstack_thunk, &dis);
                    __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
                    if (ret == 0) uc->uc_stack = dis;
                }
            } else if (req.ss_size >= 32768) {
                req.ss_flags &= ~SS_ONSTACK;
                /* Update both kernel sas_ss (off-altstack to avoid EPERM) and uc->uc_stack (so rt_sigreturn won't revert it) */
                while (__atomic_test_and_set(&g_exec_lock, __ATOMIC_ACQUIRE)) cpu_relax();
                ret = call_with_stack((uintptr_t)g_host_arena + EXECSTACK_OFFSET + EXECSTACK_SIZE,
                                      do_sigaltstack_thunk, &req);
                __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
                if (ret == 0) uc->uc_stack = req;
            }
        }
        if (ret == 0 && a2) memcpy((void *)a2, &old, sizeof(old));
        break;
    }
    case __NR_rt_sigaction:
        if (a1 == SIGSYS) {
            if (a3) memset((void *)a3, 0, sizeof(struct k_sigaction));
            ret = 0;
        } else if (a2 && a4 == 8) {
            struct k_sigaction act;
            memcpy(&act, (const void *)a2, sizeof(act));
            act.sa_mask &= ~(1ULL << (SIGSYS - 1));
            ret = sc4(__NR_rt_sigaction, a1, (long)&act, a3, a4);
        } else {
            ret = sc4(__NR_rt_sigaction, a1, a2, a3, a4);
        }
        break;
    case __NR_rt_sigprocmask: {
        /* rt_sigreturn restores uc->uc_sigmask over current->blocked, so we MUST mutate uc->uc_sigmask
         * directly instead of calling kernel rt_sigprocmask (whose change would be discarded on return). */
        if (a4 != 8) { ret = -EINVAL; break; }
        uint64_t old_mask = 0;
        memcpy(&old_mask, &uc->uc_sigmask, 8);
        if (a3) memcpy((void *)a3, &old_mask, 8);
        if (a2) {
            uint64_t in_mask = 0;
            memcpy(&in_mask, (const void *)a2, 8);
            uint64_t new_mask = old_mask;
            if (a1 == SIG_BLOCK) new_mask = old_mask | in_mask;
            else if (a1 == SIG_UNBLOCK) new_mask = old_mask & ~in_mask;
            else if (a1 == SIG_SETMASK) new_mask = in_mask;
            else { ret = -EINVAL; break; }
            new_mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
            memcpy(&uc->uc_sigmask, &new_mask, 8);
        }
        ret = 0;
        break;
    }

    /* --- Fake root identity with virtual cred tracking (needed by sshd permanently_set_uid) --- */
    case __NR_getuid:  ret = g_fake_root ? (long)g_ruid : sc0(nr); break;
    case __NR_geteuid: ret = g_fake_root ? (long)g_euid : sc0(nr); break;
    case __NR_getgid:  ret = g_fake_root ? (long)g_rgid : sc0(nr); break;
    case __NR_getegid: ret = g_fake_root ? (long)g_egid : sc0(nr); break;
    case __NR_getresuid:
    case __NR_getresgid:
        if (g_fake_root) {
            int u = (nr == __NR_getresuid);
            if (a1) *(uint32_t *)a1 = u ? g_ruid : g_rgid;
            if (a2) *(uint32_t *)a2 = u ? g_euid : g_egid;
            if (a3) *(uint32_t *)a3 = u ? g_suid : g_sgid;
            ret = 0;
        } else {
            ret = sc3(nr, a1, a2, a3);
        }
        break;
    case __NR_setuid:
    case __NR_setgid: {
        if (!g_fake_root) { ret = sc1(nr, a1); break; }
        uint32_t v = (uint32_t)a1;
        if (v == (uint32_t)-1) { ret = -EINVAL; break; }
        int priv = (g_euid == 0);
        uint32_t *r = (nr == __NR_setuid) ? &g_ruid : &g_rgid;
        uint32_t *e = (nr == __NR_setuid) ? &g_euid : &g_egid;
        uint32_t *s = (nr == __NR_setuid) ? &g_suid : &g_sgid;
        uint32_t *fs = (nr == __NR_setuid) ? &g_fsuid : &g_fsgid;
        if (priv) { *r = *e = *s = *fs = v; ret = 0; }
        else if (v == *r || v == *s) { *e = *fs = v; ret = 0; }
        else ret = -EPERM;
        break;
    }
    case __NR_setreuid:
    case __NR_setregid: {
        if (!g_fake_root) { ret = sc2(nr, a1, a2); break; }
        const uint32_t NO = (uint32_t)-1;
        uint32_t rv = (uint32_t)a1, ev = (uint32_t)a2;
        uint32_t *r = (nr == __NR_setreuid) ? &g_ruid : &g_rgid;
        uint32_t *e = (nr == __NR_setreuid) ? &g_euid : &g_egid;
        uint32_t *s = (nr == __NR_setreuid) ? &g_suid : &g_sgid;
        uint32_t *fs = (nr == __NR_setreuid) ? &g_fsuid : &g_fsgid;
        if (g_euid != 0 && ((rv != NO && rv != *r && rv != *e) || (ev != NO && ev != *r && ev != *e && ev != *s))) {
            ret = -EPERM;
        } else {
            uint32_t old_r = *r;
            if (rv != NO) *r = rv;
            if (ev != NO) *e = ev;
            if (rv != NO || (ev != NO && ev != old_r)) *s = *e;
            *fs = *e;
            ret = 0;
        }
        break;
    }
    case __NR_setresuid:
        ret = g_fake_root
            ? vcred_setres(g_euid == 0, &g_ruid, &g_euid, &g_suid, &g_fsuid, (uint32_t)a1, (uint32_t)a2, (uint32_t)a3)
            : sc3(nr, a1, a2, a3);
        break;
    case __NR_setresgid:
        ret = g_fake_root
            ? vcred_setres(g_euid == 0, &g_rgid, &g_egid, &g_sgid, &g_fsgid, (uint32_t)a1, (uint32_t)a2, (uint32_t)a3)
            : sc3(nr, a1, a2, a3);
        break;
    case __NR_getgroups:
        if (!g_fake_root) {
            ret = sc2(nr, a1, a2);
        } else if ((int)a1 == 0) {
            ret = g_nvgroups;
        } else if ((int)a1 < 0 || (int)a1 < g_nvgroups) {
            ret = -EINVAL;
        } else {
            if (g_nvgroups > 0) memcpy((void *)a2, g_vgroups, (size_t)g_nvgroups * sizeof(uint32_t));
            ret = g_nvgroups;
        }
        break;
    case __NR_setgroups:
        if (!g_fake_root) {
            ret = sc2(nr, a1, a2);
        } else if (g_euid != 0) {
            ret = -EPERM;
        } else if ((size_t)a1 > MAX_VGROUPS) {
            ret = -EINVAL;
        } else {
            if (a1 > 0) memcpy(g_vgroups, (const void *)a2, (size_t)a1 * sizeof(uint32_t));
            g_nvgroups = (int)a1;
            ret = 0;
        }
        break;
#ifdef __NR_setfsuid
    case __NR_setfsuid:
    case __NR_setfsgid:
        if (!g_fake_root) { ret = -ENOSYS; break; }
        {
            uint32_t v = (uint32_t)a1;
            uint32_t *fs = (nr == __NR_setfsuid) ? &g_fsuid : &g_fsgid;
            uint32_t *r = (nr == __NR_setfsuid) ? &g_ruid : &g_rgid;
            uint32_t *e = (nr == __NR_setfsuid) ? &g_euid : &g_egid;
            uint32_t *s = (nr == __NR_setfsuid) ? &g_suid : &g_sgid;
            ret = (long)*fs;
            if (v != (uint32_t)-1 && (g_euid == 0 || v == *r || v == *e || v == *s || v == *fs)) *fs = v;
        }
        break;
#endif
    case __NR_shmget:
        ret = handle_shmget((int32_t)a1, (size_t)a2, (int)a3, p1);
        break;
    case __NR_shmat:
        ret = handle_shmat((int32_t)a1, (uintptr_t)a2, (int)a3, p1);
        break;
    case __NR_shmdt:
        ret = handle_shmdt((uintptr_t)a1, p1);
        break;
    case __NR_shmctl:
        ret = handle_shmctl((int32_t)a1, (int)a2, (void *)a3, p1);
        break;
    case __NR_semget:
        ret = handle_semget((int32_t)a1, (int)a2, (int)a3, p1);
        break;
    case __NR_semctl:
        ret = handle_semctl((int32_t)a1, (int)a2, (int)a3, (unsigned long)a4, p1);
        break;
    case __NR_semop:
        ret = handle_semtimedop((int32_t)a1, (const struct sembuf *)a2, (size_t)a3, NULL, p1);
        break;
    case __NR_semtimedop:
        ret = handle_semtimedop((int32_t)a1, (const struct sembuf *)a2, (size_t)a3,
                                (const struct k_timespec *)a4, p1);
        break;

    /* Harmless syscalls that Android Zygote seccomp may trap with RET_TRAP (higher priority than our RET_ERRNO) */
    case __NR_rseq:
    case __NR_clone3:
    case __NR_openat2:
    case __NR_fchmodat2:
    case __NR_io_uring_setup:
    case __NR_io_uring_enter:
    case __NR_io_uring_register:
#ifdef __NR_fanotify_init
    case __NR_fanotify_init:
#endif
#ifdef __NR_fanotify_mark
    case __NR_fanotify_mark:
#endif
#ifdef __NR_set_robust_list
    case __NR_set_robust_list:
#endif
        ret = -ENOSYS;
        break;

    /* --- Legacy syscalls trapped by Android Zygote seccomp -> modern equivalents --- */
#ifdef __NR_accept
    case __NR_accept:
        ret = sc4(__NR_accept4, a1, a2, a3, 0);
        break;
#endif
#ifdef __NR_fork
    case __NR_fork:
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        break;
#endif
#ifdef __NR_pipe
    case __NR_pipe:
        ret = sc2(__NR_pipe2, a1, 0);
        break;
#endif
#ifdef __NR_dup2
    case __NR_dup2:
        if (a1 == a2) {
            long fl = sc3(__NR_fcntl, a1, F_GETFL, 0);
            ret = fl < 0 ? fl : a2;
        } else {
            ret = sc3(__NR_dup3, a1, a2, 0);
        }
        break;
#endif
#ifdef __NR_pause
    case __NR_pause:
        ret = sc5(__NR_ppoll, 0, 0, 0, 0, 8);
        break;
#endif
#ifdef __NR_poll
    case __NR_poll: {
        struct k_timespec ts;
        const struct k_timespec *tsp = NULL;
        if ((int)a3 >= 0) {
            ts.tv_sec = (int)a3 / 1000;
            ts.tv_nsec = ((int)a3 % 1000) * 1000000L;
            tsp = &ts;
        }
        ret = sc5(__NR_ppoll, a1, a2, (long)tsp, 0, 8);
        break;
    }
#endif
#ifdef __NR_select
    case __NR_select: {
        struct k_timespec ts;
        struct k_timespec *tsp = NULL;
        struct k_timeval *tv = (struct k_timeval *)a5;
        if (tv) {
            ts.tv_sec = tv->tv_sec;
            ts.tv_nsec = tv->tv_usec * 1000L;
            tsp = &ts;
        }
        ret = sc6(__NR_pselect6, a1, a2, a3, a4, (long)tsp, 0);
        if (tv && ret >= 0) {
            tv->tv_sec = ts.tv_sec;
            tv->tv_usec = ts.tv_nsec / 1000L;
        }
        break;
    }
#endif
#ifdef __NR_epoll_create
    case __NR_epoll_create:
        ret = sc1(__NR_epoll_create1, 0);
        break;
#endif
#ifdef __NR_epoll_wait
    case __NR_epoll_wait:
        ret = sc6(__NR_epoll_pwait, a1, a2, a3, a4, 0, 8);
        break;
#endif
#ifdef __NR_inotify_init
    case __NR_inotify_init:
        ret = sc1(__NR_inotify_init1, 0);
        break;
#endif
    case __NR_inotify_add_watch: {
        int follow = !(((uint32_t)a3) & 0x02000000U); /* IN_DONT_FOLLOW */
        int rc = resolve_guest_path(AT_FDCWD, (const char *)a2, follow, p1, sizeof(p1), NULL, 0);
        ret = rc < 0 ? rc : sc3(__NR_inotify_add_watch, a1, (long)p1, a3);
        break;
    }
#ifdef __NR_eventfd
    case __NR_eventfd:
        ret = sc2(__NR_eventfd2, a1, 0);
        break;
#endif
#ifdef __NR_signalfd
    case __NR_signalfd:
        ret = sc4(__NR_signalfd4, a1, a2, a3, 0);
        break;
#endif
#ifdef __NR_getpgrp
    case __NR_getpgrp:
        ret = sc1(__NR_getpgid, 0);
        break;
#endif
#ifdef __NR_time
    case __NR_time: {
        struct k_timespec ts;
        long r = sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&ts);
        if (r < 0) ret = r;
        else {
            if (a1) *(long *)a1 = ts.tv_sec;
            ret = ts.tv_sec;
        }
        break;
    }
#endif

    default:
        /* Reached only when Android's parent Zygote seccomp trapped an unlisted syscall */
        write_str(2, "lkernel: blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
        ret = -ENOSYS;
        break;
    }

#if defined(__x86_64__)
    g[REG_RAX] = ret;
#elif defined(__aarch64__)
    uc->uc_mcontext.regs[0] = (uint64_t)ret;
#endif
}

/* Tiny wrapper so sibling threads killed during execve() exit using minimal stack space */
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext) {
    uint64_t owner = __atomic_load_n(&g_dethread_owner, __ATOMIC_ACQUIRE);
    if (__builtin_expect(owner != 0, 0)) {
        uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
        uint32_t cur_tid = (uint32_t)sc0(__NR_gettid);
        if (cur_pid == (uint32_t)(owner >> 32) && cur_tid != (uint32_t)owner) {
            uint64_t self_id = ((uint64_t)cur_pid << 32) | cur_tid;
            /* Let a sibling finish its brief IPC metadata lock before exiting */
            if (__atomic_load_n(&g_ipc_owner, __ATOMIC_ACQUIRE) == self_id) return;
            sc1(__NR_exit, 0);
        }
    }
    if (__builtin_expect(info && info->si_code != SYS_SECCOMP, 0)) return;
    sigsys_dispatch(sig, info, ucontext);
}

#if defined(__x86_64__)
/* Kernel rt_sigreturn trampoline (inside host text range -> BPF allows) */
void sigsys_restorer(void);
__asm__(
    ".text\n"
    ".globl sigsys_restorer\n"
    ".type sigsys_restorer, @function\n"
    "sigsys_restorer:\n"
    "  mov $15, %rax\n"
    "  syscall\n"
);
#endif

/* --- Selective reverse-range seccomp BPF installation --- */

static void install_seccomp_and_sigsys(void) {
    stack_t ss;
    ss.ss_sp = g_host_arena;
    ss.ss_flags = 0;
    ss.ss_size = ALTSTACK_SIZE;
    long r = sc2(__NR_sigaltstack, (long)&ss, 0);
    if (r < 0) die("sigaltstack failed", r);

    struct k_sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler_fn = (void (*)(int))(void *)sigsys_handler;
    /* Block other guest signals (e.g. Go SIGURG, GC SIGUSR1) while inside sigsys_handler; keep SIGSYS open */
    sa.sa_mask = ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
#if defined(__x86_64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTORER | SA_NODEFER;
    sa.sa_restorer = sigsys_restorer;
#elif defined(__aarch64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER;
#endif
    r = sc4(__NR_rt_sigaction, SIGSYS, (long)&sa, 0, 8);
    if (r < 0) die("rt_sigaction(SIGSYS) failed", r);

    /*
     * BPF program layout:
     *   1. Allow any syscall whose PC lies in [g_host_text_lo, g_host_text_hi) (our runtime).
     *   2. Return ENOSYS directly for rseq/clone3/openat2/fchmodat2 so libc falls back cleanly.
     *   3. Trap clone only when CLONE_VFORK is set; allow fork and pthread_create directly.
     *   4. Trap only path/exec/identity/sigaction syscalls; allow all hot syscalls directly.
     */
    static const uint32_t trapped[] = {
#ifdef __NR_open
        __NR_open,
#endif
#ifdef __NR_creat
        __NR_creat,
#endif
        __NR_openat,
#ifdef __NR_stat
        __NR_stat,
#endif
#ifdef __NR_lstat
        __NR_lstat,
#endif
        __NR_fstat, __NR_newfstatat, __NR_statx,
#ifdef __NR_access
        __NR_access,
#endif
        __NR_faccessat, __NR_faccessat2,
#ifdef __NR_readlink
        __NR_readlink,
#endif
        __NR_readlinkat,
#ifdef __NR_symlink
        __NR_symlink,
#endif
        __NR_symlinkat,
#ifdef __NR_link
        __NR_link,
#endif
        __NR_linkat,
#ifdef __NR_rename
        __NR_rename,
#endif
#ifdef __NR_renameat
        __NR_renameat,
#endif
        __NR_renameat2,
#ifdef __NR_unlink
        __NR_unlink,
#endif
        __NR_unlinkat,
#ifdef __NR_rmdir
        __NR_rmdir,
#endif
#ifdef __NR_mkdir
        __NR_mkdir,
#endif
        __NR_mkdirat,
#ifdef __NR_mknod
        __NR_mknod,
#endif
        __NR_mknodat,
#ifdef __NR_chmod
        __NR_chmod,
#endif
        __NR_fchmodat,
#ifdef __NR_chown
        __NR_chown,
#endif
#ifdef __NR_lchown
        __NR_lchown,
#endif
        __NR_fchownat, __NR_fchown,
        __NR_truncate,
#ifdef __NR_utime
        __NR_utime,
#endif
#ifdef __NR_utimes
        __NR_utimes,
#endif
#ifdef __NR_futimesat
        __NR_futimesat,
#endif
        __NR_utimensat,
        __NR_chdir, __NR_chroot, __NR_getcwd, __NR_statfs, __NR_inotify_add_watch,
        __NR_getxattr, __NR_lgetxattr, __NR_listxattr, __NR_llistxattr,
        __NR_setxattr, __NR_lsetxattr, __NR_removexattr, __NR_lremovexattr,
        __NR_connect, __NR_bind, __NR_getsockname,
        __NR_execve, __NR_execveat,
#ifdef __NR_vfork
        __NR_vfork,
#endif
        __NR_rt_sigaction, __NR_rt_sigprocmask, __NR_sigaltstack,
        __NR_getuid, __NR_geteuid, __NR_getgid, __NR_getegid,
        __NR_getresuid, __NR_getresgid,
        __NR_setuid, __NR_setgid, __NR_setreuid, __NR_setregid,
        __NR_setresuid, __NR_setresgid, __NR_getgroups, __NR_setgroups,
        __NR_shmget, __NR_shmat, __NR_shmdt, __NR_shmctl,
        __NR_semget, __NR_semop, __NR_semtimedop, __NR_semctl,
    };
    _Static_assert(sizeof(trapped) / sizeof(trapped[0]) < 180, "BPF filter buffer overflow");

    uint32_t lo_hi = (uint32_t)(g_host_text_lo >> 32);
    uint32_t lo_lo = (uint32_t)g_host_text_lo;
    uint32_t hi_hi = (uint32_t)(g_host_text_hi >> 32);
    uint32_t hi_lo = (uint32_t)g_host_text_hi;

    struct sock_filter f[256];
    int n = 0;

    /* 0: Check RIP in [g_host_text_lo, g_host_text_hi) -> ALLOW */
    if (lo_hi == hi_hi) {
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer) + 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, lo_hi, 0, 4);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_lo, 0, 2);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, hi_lo, 1, 0);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    } else {
        /* Fallback if host text crosses a 4 GiB boundary */
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer) + 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_hi, 0, 8);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, hi_hi, 7, 0);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, lo_hi, 0, 2);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_lo, 3, 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, hi_hi, 0, 2);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, hi_lo, 1, 0);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    }

    /* Check arch == TARGET_AUDIT_ARCH */
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TARGET_AUDIT_ARCH, 1, 0);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);

    /* Load syscall nr */
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr));

    /* Fast ENOSYS fallbacks in kernel (zero signal overhead):
     * - clone3/openat2/fchmodat2: glibc falls back cleanly to clone/openat/fchmodat
     * - rseq: prevents kernel rseq pointer outliving userspace execve unmap (SIGSEGV/SI_KERNEL) */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_rseq, 3, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone3, 2, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_openat2, 1, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_fchmodat2, 0, 1);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS);

    if (g_fake_root) {
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendmsg, 0, 1);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    }
    /* Always trap recvmsg for synthetic AF_NETLINK RTM_GETLINK replies (and fake-root SCM_CREDENTIALS) */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_recvmsg, 0, 1);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Trap sendto only when addrlen == sizeof(sockaddr_nl) (12) for Android RTM_GETLINK EACCES fallback */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendto, 0, 4);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5]));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12, 1, 0);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Trap clone only when CLONE_VFORK is set */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 4);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0]));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, CLONE_VFORK, 1, 0);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Trap ioctl only for TCGETS2/TCSETS*2 (glibc 2.42+ isatty/tcgetattr blocked by Android SELinux) */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 7);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1]));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCGETS2, 4, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETS2, 3, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSW2, 2, 0);
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSF2, 1, 0);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Trap getsockopt only for SOL_SOCKET/SO_PEERCRED (e.g. tmux getpeereid check) */
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getsockopt, 0, 6);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1]));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SOL_SOCKET, 0, 2);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2]));
    f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SO_PEERCRED, 1, 0);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Re-load nr not needed: falls through only when nr != __NR_clone */
    size_t tcount = sizeof(trapped) / sizeof(trapped[0]);
    for (size_t i = 0; i < tcount; i++) {
        uint8_t jt = (uint8_t)(tcount - 1 - i);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, trapped[i], jt, 0);
    }
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);

    /* Fix jt offsets: each jump should land on RET_TRAP (after RET_ALLOW) */
    int trap_idx = n - 1;
    int first_cmp = trap_idx - 1 - (int)tcount;
    for (size_t i = 0; i < tcount; i++) {
        int idx = first_cmp + (int)i;
        f[idx].jt = (uint8_t)(trap_idx - idx - 1);
    }

    r = sc5(__NR_prctl, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    if (r < 0) die("PR_SET_NO_NEW_PRIVS failed", r);

    struct sock_fprog prog = { .len = (unsigned short)n, .filter = f };
    r = sc3(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, (long)&prog);
    if (r < 0) die("seccomp install failed", r);
}

/* --- Entrypoint --- */

static void __attribute__((noreturn)) enter_guest(uintptr_t entry, uintptr_t sp) {
#if defined(__x86_64__)
    /* Place entry just below guest SP so ret pops entry while restoring 16B-aligned SP and zeroing all GPRs */
    __asm__ volatile(
        "mov %0, %%rsp\n"
        "push %1\n"
        "xor %%rax, %%rax\n"
        "xor %%rbx, %%rbx\n"
        "xor %%rcx, %%rcx\n"
        "xor %%rdx, %%rdx\n"
        "xor %%rsi, %%rsi\n"
        "xor %%rdi, %%rdi\n"
        "xor %%rbp, %%rbp\n"
        "xor %%r8, %%r8\n"
        "xor %%r9, %%r9\n"
        "xor %%r10, %%r10\n"
        "xor %%r11, %%r11\n"
        "xor %%r12, %%r12\n"
        "xor %%r13, %%r13\n"
        "xor %%r14, %%r14\n"
        "xor %%r15, %%r15\n"
        "ret\n"
        :
        : "S"(sp), "a"(entry)
        : "memory"
    );
#elif defined(__aarch64__)
    register uintptr_t x0 __asm__("x0") = entry;
    register uintptr_t x1 __asm__("x1") = sp;
    __asm__ volatile(
        "mov sp, x1\n"
        "mov x16, x0\n"
        "mov x0, #0\n"
        "mov x1, #0\n"
        "mov x2, #0\n"
        "mov x3, #0\n"
        "mov x4, #0\n"
        "mov x5, #0\n"
        "mov x6, #0\n"
        "mov x7, #0\n"
        "mov x8, #0\n"
        "mov x9, #0\n"
        "mov x10, #0\n"
        "mov x11, #0\n"
        "mov x12, #0\n"
        "mov x13, #0\n"
        "mov x14, #0\n"
        "mov x15, #0\n"
        "mov x17, #0\n"
        "mov x18, #0\n"
        "mov x19, #0\n"
        "mov x20, #0\n"
        "mov x21, #0\n"
        "mov x22, #0\n"
        "mov x23, #0\n"
        "mov x24, #0\n"
        "mov x25, #0\n"
        "mov x26, #0\n"
        "mov x27, #0\n"
        "mov x28, #0\n"
        "mov x29, #0\n"
        "mov x30, #0\n"
        "br x16\n"
        :
        : "r"(x0), "r"(x1)
        : "memory"
    );
#endif
    __builtin_unreachable();
}

static long canonicalize_path(const char *arg, int open_flags, char *out, size_t out_sz) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)arg, open_flags | O_CLOEXEC, 0);
    if (fd < 0) return fd;

    char fd_path[64];
    const char *pfx = "/proc/self/fd/";
    size_t plen = c_strlen(pfx);
    memcpy(fd_path, pfx, plen);
    int tmp = fd;
    char rev[16];
    int ri = 0;
    if (tmp == 0) rev[ri++] = '0';
    while (tmp > 0 && ri < 15) { rev[ri++] = (char)('0' + (tmp % 10)); tmp /= 10; }
    size_t pos = plen;
    while (ri--) fd_path[pos++] = rev[ri];
    fd_path[pos] = '\0';

    long r = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)out, (long)(out_sz - 1));
    sc1(__NR_close, fd);
    if (r <= 0) return r < 0 ? r : -ENOENT;
    while (r > 1 && out[r - 1] == '/') r--;
    out[r] = '\0';
    return r;
}

static void add_bind_mount(const char *spec) {
    if (g_nbinds >= MAX_BINDS) die("too many -b bind mounts (max 16)", 0);
    const char *colon = spec;
    while (*colon && *colon != ':') colon++;
    char host_raw[PATH_MAX_LEN];
    const char *guest_raw;
    if (*colon == ':') {
        size_t hl = (size_t)(colon - spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b host path", 0);
        memcpy(host_raw, spec, hl);
        host_raw[hl] = '\0';
        guest_raw = colon + 1;
    } else {
        size_t hl = c_strlen(spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b path", 0);
        memcpy(host_raw, spec, hl + 1);
        guest_raw = spec;
    }
    size_t gl = c_strlen(guest_raw);
    if (gl == 0 || guest_raw[0] != '/' || gl >= PATH_MAX_LEN) die("invalid -b guest path (must be absolute)", 0);
    while (gl > 1 && guest_raw[gl - 1] == '/') gl--;
    if (gl == 1) die("invalid -b guest path (cannot bind /)", 0);

    struct bind_mount *bm = &g_binds[g_nbinds];
    long r = canonicalize_path(host_raw, O_PATH, bm->host, sizeof(bm->host));
    if (r > 0) {
        bm->host_len = (size_t)r;
    } else {
        /* Host target may not exist or lack permission yet (e.g. /sdcard before grant); keep raw path */
        size_t hl = c_strlen(host_raw);
        while (hl > 1 && host_raw[hl - 1] == '/') hl--;
        memcpy(bm->host, host_raw, hl);
        bm->host[hl] = '\0';
        bm->host_len = hl;
    }
    memcpy(bm->guest, guest_raw, gl);
    bm->guest[gl] = '\0';
    bm->guest_len = gl;
    g_nbinds++;
}

void c_main(unsigned long *init_sp) {
    int argc = (int)init_sp[0];
    char **argv = (char **)(init_sp + 1);
    char **envp = argv + argc + 1;
    char **ep = envp;
    while (*ep) ep++;
    unsigned long *auxv = (unsigned long *)(ep + 1);
    for (size_t i = 0; auxv[i] != AT_NULL; i += 2) {
        if (auxv[i] == AT_SYSINFO_EHDR) g_vdso_ehdr = auxv[i + 1];
        if (auxv[i] == AT_PAGESZ && auxv[i + 1] >= 4096) g_page_size = auxv[i + 1];
    }

    int argi = 1;
    while (argi < argc && argv[argi][0] == '-') {
        if (c_strcmp(argv[argi], "--no-fake-root") == 0) {
            g_fake_root = 0;
            argi++;
        } else if (c_strcmp(argv[argi], "-b") == 0 && argi + 1 < argc) {
            add_bind_mount(argv[argi + 1]);
            argi += 2;
        } else if (c_strcmp(argv[argi], "--") == 0) {
            argi++;
            break;
        } else {
            break;
        }
    }
    if (argc - argi < 2) {
        write_str(2, "usage: lkernel [--no-fake-root] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]\n");
        sc1(__NR_exit_group, 2);
    }

    g_real_uid = (uint32_t)sc0(__NR_getuid);
    g_real_gid = (uint32_t)sc0(__NR_getgid);
    g_host_img_lo = page_down((uintptr_t)__executable_start);
    g_host_img_hi = page_up((uintptr_t)_end);
    g_host_text_lo = page_down((uintptr_t)__executable_start);
    g_host_text_hi = page_up((uintptr_t)_etext);
    g_orig_brk = (uintptr_t)sc1(__NR_brk, 0);

    long arena = sc6(__NR_mmap, 0, (long)HOST_ARENA_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena < 0 && arena > -4096) die("mmap host arena failed", arena);
    g_host_arena = (uint8_t *)arena;

    long rr = canonicalize_path(argv[argi], O_RDONLY | O_DIRECTORY, g_rootfs, sizeof(g_rootfs));
    if (rr <= 0) die("cannot open rootfs directory", rr);
    g_rootfs_len = (size_t)rr;
    long cr = sc1(__NR_chdir, (long)g_rootfs);
    if (cr < 0) die("chdir(rootfs) failed", cr);
    init_ipc_dir();

    /* Provide clean default guest env and strip Android/host-path variables (e.g. Zygote TMPDIR) */
    char *guest_env[1024];
    int ge = 0;
    char path_env[] = "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    char home_env[] = "HOME=/root";
    char tmp_env[]  = "TMPDIR=/tmp";
    char term_env[] = "TERM=xterm-256color";
    char user_env[] = "USER=root";
    int has_term = 0, has_user = 0;
    for (int i = 0; envp[i] && ge < 1016; i++) {
        if (c_strncmp(envp[i], "PATH=", 5) == 0) continue;
        if (c_strncmp(envp[i], "HOME=", 5) == 0) continue;
        if (c_strncmp(envp[i], "TMPDIR=", 7) == 0) continue;
        if (c_strncmp(envp[i], "TMP=", 4) == 0) continue;
        if (c_strncmp(envp[i], "TEMP=", 5) == 0) continue;
        if (c_strncmp(envp[i], "LD_", 3) == 0) continue;
        if (c_strncmp(envp[i], "NIX_", 4) == 0) continue;
        if (c_strncmp(envp[i], "ANDROID_", 8) == 0) continue;
        if (c_strncmp(envp[i], "BOOTCLASSPATH=", 14) == 0) continue;
        if (c_strncmp(envp[i], "DEX2OATBOOTCLASSPATH=", 21) == 0) continue;
        if (c_strncmp(envp[i], "SYSTEMSERVERCLASSPATH=", 22) == 0) continue;
        if (c_strncmp(envp[i], "STANDALONE_SYSTEMSERVER_JARS=", 29) == 0) continue;
        if (c_strncmp(envp[i], "TERM=", 5) == 0) has_term = 1;
        if (c_strncmp(envp[i], "USER=", 5) == 0) has_user = 1;
        guest_env[ge++] = envp[i];
    }
    guest_env[ge++] = path_env;
    guest_env[ge++] = home_env;
    guest_env[ge++] = tmp_env;
    if (!has_term) guest_env[ge++] = term_env;
    if (!has_user && g_fake_root) guest_env[ge++] = user_env;
    guest_env[ge] = NULL;

    uintptr_t entry = 0, sp = 0;
    int rc = exec_guest_image(AT_FDCWD, argv[argi + 1], &argv[argi + 1], guest_env, 0, NULL, &entry, &sp);
    if (rc < 0) die("failed to load initial guest ELF", rc);

    install_seccomp_and_sigsys();
    enter_guest(entry, sp);
}

#if defined(__x86_64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov %rsp, %rdi\n"
    "  and $-16, %rsp\n"
    "  call c_main\n"
    "  ud2\n"
);
#elif defined(__aarch64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov x0, sp\n"
    "  and sp, x0, #-16\n"
    "  bl c_main\n"
    "  brk #0\n"
);
#endif
