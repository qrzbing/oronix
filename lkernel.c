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
#include <linux/seccomp.h>
#include <linux/stat.h>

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

static long handle_recvmsg(long fd, struct k_msghdr *msg, long flags) {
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
    case __NR_sendmsg:
        ret = handle_sendmsg(a1, (const struct k_msghdr *)a2, a3);
        break;
    case __NR_recvmsg:
        ret = handle_recvmsg(a1, (struct k_msghdr *)a2, a3);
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
    if (__builtin_expect(owner != 0, 0) &&
        (uint32_t)sc0(__NR_getpid) == (uint32_t)(owner >> 32) &&
        (uint32_t)sc0(__NR_gettid) != (uint32_t)owner) {
        sc1(__NR_exit, 0);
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
        __NR_connect, __NR_bind,
        __NR_execve, __NR_execveat,
#ifdef __NR_vfork
        __NR_vfork,
#endif
        __NR_rt_sigaction, __NR_rt_sigprocmask, __NR_sigaltstack,
        __NR_getuid, __NR_geteuid, __NR_getgid, __NR_getegid,
        __NR_getresuid, __NR_getresgid,
        __NR_setuid, __NR_setgid, __NR_setreuid, __NR_setregid,
        __NR_setresuid, __NR_setresgid, __NR_getgroups, __NR_setgroups,
    };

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
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendmsg, 1, 0);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_recvmsg, 0, 1);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    }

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
