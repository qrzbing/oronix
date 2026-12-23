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
#include <linux/utsname.h>
#include <asm/ipcbuf.h>
#include <asm/sembuf.h>
#include <asm/shmbuf.h>

#ifndef LKERNEL_ENABLE_VINPUT
#define LKERNEL_ENABLE_VINPUT 1
#endif
#ifndef LKERNEL_ENABLE_TEST_HOOKS
#define LKERNEL_ENABLE_TEST_HOOKS 1
#endif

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
#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#else
#define __NR_memfd_create 319
#endif
#endif
#ifndef K_MFD_CLOEXEC
#define K_MFD_CLOEXEC 1U
#endif
#ifndef CLOCK_BOOTTIME
#define CLOCK_BOOTTIME 7
#endif
#ifndef O_PATH
#define O_PATH 010000000
#endif
#ifndef R_OK
#define R_OK 4
#endif
#ifndef X_OK
#define X_OK 1
#endif
#ifndef SYS_seccomp
#define SYS_seccomp __NR_seccomp
#endif
#ifndef SECCOMP_RET_ACTION_FULL
#define SECCOMP_RET_ACTION_FULL 0xffff0000U
#endif
#ifndef SECCOMP_RET_KILL_PROCESS
#define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif
#ifndef SECCOMP_RET_KILL_THREAD
#define SECCOMP_RET_KILL_THREAD 0x00000000U
#endif
#ifndef SECCOMP_RET_USER_NOTIF
#define SECCOMP_RET_USER_NOTIF 0x7fc00000U
#endif
#ifndef SECCOMP_RET_LOG
#define SECCOMP_RET_LOG 0x7ffc0000U
#endif
#ifndef SECCOMP_FILTER_FLAG_TSYNC
#define SECCOMP_FILTER_FLAG_TSYNC (1UL << 0)
#endif
#ifndef BPF_MAXINSNS
#define BPF_MAXINSNS 4096
#endif
#ifndef BPF_MOD
#define BPF_MOD 0x90
#endif
#ifndef BPF_XOR
#define BPF_XOR 0xa0
#endif
#ifndef SA_RESETHAND
#define SA_RESETHAND 0x80000000UL
#endif
#ifndef PR_SET_NAME
#define PR_SET_NAME 15
#endif
#ifndef PR_SET_SECCOMP
#define PR_SET_SECCOMP 22
#endif
#ifndef PR_SET_SYSCALL_USER_DISPATCH
#define PR_SET_SYSCALL_USER_DISPATCH 59
#endif
#ifndef SECCOMP_MODE_FILTER
#define SECCOMP_MODE_FILTER 2
#endif
#ifndef SOCK_SEQPACKET
#define SOCK_SEQPACKET 5
#endif
#ifndef SOCK_NONBLOCK
#define SOCK_NONBLOCK 04000
#endif
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 02000000
#endif
#ifndef MREMAP_MAYMOVE
#define MREMAP_MAYMOVE 1
#endif
#ifndef MREMAP_FIXED
#define MREMAP_FIXED 2
#endif
#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0x4000
#endif
#ifndef SO_RCVTIMEO
#define SO_RCVTIMEO 20
#endif
#ifndef SO_SNDTIMEO
#define SO_SNDTIMEO 21
#endif
#define LKERNEL_TRAP_DATA 0xFFFFU
#define LKERNEL_RET_TRAP  (SECCOMP_RET_TRAP | LKERNEL_TRAP_DATA)
_Static_assert(offsetof(siginfo_t, si_errno) == 4 && offsetof(siginfo_t, si_code) == 8,
               "siginfo_t layout mismatch");

#define PATH_MAX_LEN 4096
#define MAX_SYMLINKS 40
#define HOST_ARENA_SIZE (2UL * 1024UL * 1024UL)
#define ALTSTACK_SIZE (256UL * 1024UL)
#define EXECSTACK_OFFSET ALTSTACK_SIZE
#define EXECSTACK_SIZE (256UL * 1024UL)
#define ALTTHUNK_OFFSET (EXECSTACK_OFFSET + EXECSTACK_SIZE)
#define ALTTHUNK_SIZE (64UL * 1024UL)
#define STAGE_OFFSET (ALTTHUNK_OFFSET + ALTTHUNK_SIZE)
#define STAGE_SIZE (HOST_ARENA_SIZE - STAGE_OFFSET)
#define GUEST_STACK_SIZE (8UL * 1024UL * 1024UL)
#define MAX_EXEC_ARGS 16384
#define MAX_EXEC_ENVS 16384
#define EXEC_STR_CAP  (2UL * 1024UL * 1024UL)

#define SCRATCH_SLOTS 32U
struct scratch_slot {
    char p1[PATH_MAX_LEN];
    char p2[PATH_MAX_LEN];
    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    char target[PATH_MAX_LEN];
};
#define SCRATCH_POOL_SIZE (SCRATCH_SLOTS * sizeof(struct scratch_slot))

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
#define K_AF_NETLINK             16
#define K_NETLINK_KOBJECT_UEVENT 15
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

#define MAX_BINDS 128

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
static size_t g_max_bind_guest_len;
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
#define MAX_HOST_SEGS 8
#define MAX_VDSO_SEGS 4
struct addr_range {
    uintptr_t lo;
    uintptr_t hi;
};

static volatile int g_exec_lock;
static volatile int g_altstack_lock;
static volatile uint64_t g_mprotect_lock; /* (pid << 32) | tid while running execmod fallback */
static volatile uint64_t g_dethread_owner; /* (pid << 32) | caller_tid while de-threading for execve */
static struct addr_range g_host_segs[MAX_HOST_SEGS];
static int g_nhost_segs;
static struct addr_range g_vdso_segs[MAX_VDSO_SEGS];
static int g_nvdso_segs;
static uintptr_t g_host_text_lo;
static uintptr_t g_host_text_hi;
static uintptr_t g_host_argv_lo;
static uintptr_t g_host_argv_hi;
static uintptr_t g_argv_page_lo;
static uintptr_t g_argv_page_hi;
static uint8_t *g_host_arena;
static struct scratch_slot *g_scratch_pool;
static uint32_t g_scratch_mask;
static uint32_t g_scratch_pid;
static uintptr_t g_exec_stage_lo;
static uintptr_t g_exec_stage_hi;
static uintptr_t g_orig_brk;
static unsigned long g_vdso_ehdr;
static unsigned long g_hwcap, g_hwcap2, g_clktck;
static int g_has_hwcap, g_has_hwcap2, g_has_clktck;
static uintptr_t g_va_limit;
#if LKERNEL_ENABLE_TEST_HOOKS
static int g_test_force_execmod;
#endif
#if LKERNEL_ENABLE_VINPUT
static int g_vinput_enabled;
#endif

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
    if (start >= end) return;
    uint64_t ctr = 0;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(ctr));
    uintptr_t dline = 4UL << ((ctr >> 16) & 0xfUL);
    uintptr_t iline = 4UL << (ctr & 0xfUL);
    if (!(ctr & (1ULL << 28))) { /* !IDC */
        for (uintptr_t p = start & ~(dline - 1UL); p < end; p += dline) {
            __asm__ volatile("dc cvau, %0" : : "r"(p) : "memory");
        }
    }
    __asm__ volatile("dsb ish" ::: "memory");
    if (!(ctr & (1ULL << 29))) { /* !DIC */
        for (uintptr_t p = start & ~(iline - 1UL); p < end; p += iline) {
            __asm__ volatile("ic ivau, %0" : : "r"(p) : "memory");
        }
        __asm__ volatile("dsb ish" ::: "memory");
    }
    __asm__ volatile("isb" ::: "memory");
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

static int __attribute__((noinline)) scratch_acquire_slow(void) {
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t old_pid = __atomic_load_n(&g_scratch_pid, __ATOMIC_ACQUIRE);
    if (pid != old_pid) {
        if (__atomic_compare_exchange_n(&g_scratch_pid, &old_pid, pid, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            /* Recover from untrapped fork(): parent sibling slots no longer exist in this child. */
            __atomic_store_n(&g_scratch_mask, 1U, __ATOMIC_RELEASE);
            return 0;
        }
        uint32_t cur = __atomic_load_n(&g_scratch_mask, __ATOMIC_RELAXED);
        for (;;) {
            uint32_t free_bits = ~cur;
            if (free_bits == 0U) return -1;
            int idx = __builtin_ctz(free_bits);
            uint32_t next = cur | (1U << (unsigned)idx);
            if (__atomic_compare_exchange_n(&g_scratch_mask, &cur, next, 1,
                                            __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                return idx;
            }
        }
    }
    return -1;
}

static inline int scratch_acquire(void) {
    if (__builtin_expect(!g_scratch_pool, 0)) return -1;
    uint32_t cur = __atomic_load_n(&g_scratch_mask, __ATOMIC_RELAXED);
    for (;;) {
        uint32_t free_bits = ~cur;
        if (__builtin_expect(free_bits == 0U, 0)) return scratch_acquire_slow();
        int idx = __builtin_ctz(free_bits);
        uint32_t next = cur | (1U << (unsigned)idx);
        if (__atomic_compare_exchange_n(&g_scratch_mask, &cur, next, 1,
                                        __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
            return idx;
        }
    }
}

static inline void scratch_release(int idx) {
    if (idx >= 0) {
        __atomic_fetch_and(&g_scratch_mask, ~(1U << (unsigned)idx), __ATOMIC_RELEASE);
    }
}

static inline void release_slot_now(int *slot_idx) {
    if (slot_idx && *slot_idx >= 0) {
        scratch_release(*slot_idx);
        *slot_idx = -1;
    }
}

static inline void scratch_reset_all(void) {
    __atomic_store_n(&g_scratch_pid, (uint32_t)sc0(__NR_getpid), __ATOMIC_RELEASE);
    __atomic_store_n(&g_scratch_mask, 0U, __ATOMIC_RELEASE);
}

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

#define RP_FOLLOW 1
#define RP_EXIST  2

/* Lock-free seqlock cache for finalized (read-only) /nix/store/<entry>/... paths.
 * Avoids O(depth^2) per-component readlinkat + SELinux avc_lookup storms (e.g. Qt QIconLoader).
 * Invalidated on any in-process mutating path syscall, chroot, or execve; lives in .bss (0B on disk). */
#define NIX_CACHE_BUCKETS 2048U
#define NIX_CACHE_WAYS    2U
#define NIX_CACHE_KEY_MAX 236U
#define NIX_FNV_OFFSET    14695981039346656037ULL
#define NIX_FNV_PRIME     1099511628211ULL
enum { NC_EMPTY = 0, NC_NONLINK = 1, NC_ENOENT = 2, NC_IMMUT_ROOT = 3, NC_EMPTY_DIR = 4, NC_NONEMPTY_DIR = 5 };

struct nix_cache_slot {
    uint32_t seq;
    uint32_t gen;
    uint64_t hash;
    uint16_t len;
    uint8_t  kind;
    uint8_t  _pad;
    char     path[NIX_CACHE_KEY_MAX];
};
_Static_assert(sizeof(struct nix_cache_slot) == 256, "nix_cache_slot size mismatch");

static struct nix_cache_slot g_nix_cache[NIX_CACHE_BUCKETS][NIX_CACHE_WAYS];
static uint32_t g_nix_cache_gen = 1;
static uint32_t g_nix_store_ok_gen;
static char g_nix_host[PATH_MAX_LEN];
static size_t g_nix_host_len;

static inline uint64_t nix_hash_step(uint64_t h, const char *s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        h ^= (uint8_t)s[i];
        h *= NIX_FNV_PRIME;
    }
    return h;
}

static inline uint64_t nix_hash_final(uint64_t h) {
    return h ? h : 1ULL;
}

static inline void nix_cache_invalidate(void) {
    if (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_RELAXED)) {
        __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
    }
}

static inline void nix_cache_invalidate_path(const char *host_path) {
    if (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) && g_nix_host_len > 0 &&
        (path_prefix_match(host_path, g_nix_host, g_nix_host_len) ||
         path_prefix_match(g_nix_host, host_path, c_strlen(host_path)))) {
        __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
    }
}

static uint8_t nix_cache_get_h(uint32_t gen, const char *path, size_t len, uint64_t raw_h) {
    if (len == 0 || len > NIX_CACHE_KEY_MAX) return NC_EMPTY;
    uint64_t h = nix_hash_final(raw_h);
    uint32_t b = (uint32_t)(h & (NIX_CACHE_BUCKETS - 1U));
    for (uint32_t w = 0; w < NIX_CACHE_WAYS; w++) {
        const struct nix_cache_slot *s = &g_nix_cache[b][w];
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) continue;
        if (s->gen != gen || s->hash != h || s->len != (uint16_t)len) continue;
        size_t i = 0;
        int match = 1;
        while (i + 8 <= len) {
            uint64_t a, b8;
            memcpy(&a, s->path + i, 8);
            memcpy(&b8, path + i, 8);
            if (a != b8) { match = 0; break; }
            i += 8;
        }
        if (match) {
            for (; i < len; i++) {
                if (s->path[i] != path[i]) { match = 0; break; }
            }
        }
        uint8_t kind = s->kind;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (match && v1 == v2) return kind;
    }
    return NC_EMPTY;
}

static void nix_cache_put_h(uint32_t gen, const char *path, size_t len, uint64_t raw_h, uint8_t kind) {
    if (len == 0 || len > NIX_CACHE_KEY_MAX) return;
    uint64_t h = nix_hash_final(raw_h);
    uint32_t b = (uint32_t)(h & (NIX_CACHE_BUCKETS - 1U));
    uint32_t pick = (uint32_t)((h >> 16) & (NIX_CACHE_WAYS - 1U));
    for (uint32_t w = 0; w < NIX_CACHE_WAYS; w++) {
        const struct nix_cache_slot *s = &g_nix_cache[b][w];
        uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (v & 1U) continue;
        if (s->gen != gen || (s->hash == h && s->len == (uint16_t)len)) { pick = w; break; }
    }
    struct nix_cache_slot *s = &g_nix_cache[b][pick];
    uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (v & 1U) return;
    if (!__atomic_compare_exchange_n(&s->seq, &v, v + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) return;
    s->gen = gen;
    s->hash = h;
    s->len = (uint16_t)len;
    s->kind = kind;
    memcpy(s->path, path, len);
    __atomic_store_n(&s->seq, v + 2U, __ATOMIC_RELEASE);
}

/* Out-of-line so struct stat / dirent buffer stay off resolve_guest_path's SIGSYS stack frame. */
static int __attribute__((noinline)) is_readonly_dir_host(const char *host_path) {
    struct stat st;
    long r = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st, AT_SYMLINK_NOFOLLOW);
    return r == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 0222) == 0;
}

static int __attribute__((noinline)) is_empty_readonly_dir_host(const char *host_path) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)host_path,
                      O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    struct stat st;
    int empty = 0;
    if (sc2(__NR_fstat, fd, (long)&st) == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 0222) == 0) {
        char dbuf[512];
        empty = 1;
        for (;;) {
            long n = sc3(__NR_getdents64, fd, (long)dbuf, (long)sizeof(dbuf));
            if (n == 0) break;
            if (n < 0) { empty = 0; break; }
            long pos = 0;
            while (pos < n) {
                struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
                if (d->d_reclen == 0) { empty = 0; break; }
                const char *nm = d->d_name;
                if (!(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                    empty = 0;
                    break;
                }
                pos += d->d_reclen;
            }
            if (!empty) break;
        }
    }
    (void)sc1(__NR_close, fd);
    return empty;
}

/* Returns -1 if s has any ".." component, else count of non-"." components clamped to 2. */
static int tail_child_depth(const char *s) {
    int depth = 0;
    while (*s) {
        while (*s == '/') s++;
        if (!*s) break;
        const char *st = s;
        while (*s && *s != '/') s++;
        size_t cl = (size_t)(s - st);
        if (cl == 2 && st[0] == '.' && st[1] == '.') return -1;
        if (!(cl == 1 && st[0] == '.') && depth < 2) depth++;
    }
    return depth;
}

static int has_child_bind(const char *vpath, size_t vlen) {
    if (g_nbinds == 0 || vlen >= g_max_bind_guest_len) return 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len > vlen && path_prefix_match(g_binds[i].guest, vpath, vlen)) {
            return 1;
        }
    }
    return 0;
}

static int tail_has_dotdot(const char *s) {
    while (*s) {
        while (*s == '/') s++;
        if (s[0] == '.' && s[1] == '.' && (s[2] == '\0' || s[2] == '/')) return 1;
        while (*s && *s != '/') s++;
    }
    return 0;
}

static int is_host_passthrough_nobind(const char *vpath) {
    if (vpath[0] != '/') return 0;
    if (vpath[1] == 'p' && (c_strcmp(vpath, "/proc") == 0 || c_strncmp(vpath, "/proc/", 6) == 0)) return 1;
    if (vpath[1] == 's' && (c_strcmp(vpath, "/sys") == 0 || c_strncmp(vpath, "/sys/", 5) == 0)) return 1;
    if (vpath[1] == 'd') {
        if (c_strcmp(vpath, "/dev/shm") == 0 || c_strncmp(vpath, "/dev/shm/", 9) == 0) return 0;
        if (c_strcmp(vpath, "/dev") == 0 || c_strncmp(vpath, "/dev/", 5) == 0) return 1;
    }
    return 0;
}

#if LKERNEL_ENABLE_VINPUT
static int is_vinput_sys_dev_char_entry(const char *s) {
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
    if (maj == 13U && min >= 64U && min < 80U) return 1;
    if (maj == 240U && min < 16U) return 1;
    return 0;
}
#endif

static int map_vpath_to_host(const char *vpath, size_t vlen, char *out, size_t out_sz, int *is_pass_out) {
    int bi = find_bind_by_guest(vpath);
#if LKERNEL_ENABLE_VINPUT
    if (g_vinput_enabled && bi >= 0 && g_binds[bi].guest_len == 13 &&
        c_strcmp(g_binds[bi].guest, "/sys/dev/char") == 0 &&
        vlen > 14 && vpath[13] == '/' &&
        !is_vinput_sys_dev_char_entry(vpath + 14)) {
        /* Let non-gamepad /sys/dev/char/<maj>:<min> (DRM, PTY, etc.) fall back to host passthrough */
        bi = -1;
    }
#endif
    if (bi >= 0) {
        if (is_pass_out) *is_pass_out = 0;
        const char *rest = vpath + g_binds[bi].guest_len;
        size_t hlen = g_binds[bi].host_len;
        size_t rlen = vlen - g_binds[bi].guest_len;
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
    if (is_host_passthrough_nobind(vpath)) {
        if (is_pass_out) *is_pass_out = 1;
        if (vlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, vpath, vlen + 1);
        return 0;
    }
    if (is_pass_out) *is_pass_out = 0;
    if (g_rootfs_len == 1 && g_rootfs[0] == '/') {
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

static int __attribute__((noinline)) get_base_vpath(int dirfd, char *vpath, size_t vpath_sz, char *host_base, size_t host_base_sz) {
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
 * flags: RP_FOLLOW (follow final symlink), RP_EXIST (target must exist; fast-fail ENOENT).
 * Writes host path to host_out (and optionally normalized virtual path to vpath_out).
 */
static int __attribute__((noinline)) resolve_guest_path_bufs(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    char *vpath, char *rem, char *target) {
    if (!guest_path) return -EFAULT;
    if (guest_path[0] == '\0') {
        if (host_sz < 1) return -ENAMETOOLONG;
        host_out[0] = '\0';
        if (vpath_out && vpath_out_sz > 0) vpath_out[0] = '\0';
        return 0;
    }

    int follow_last = (flags & RP_FOLLOW) != 0;
    int must_exist = (flags & RP_EXIST) != 0;

    size_t rlen = c_strlen(guest_path);
    if (rlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
    memcpy(rem, guest_path, rlen + 1);

    uint32_t cur_gen = __atomic_load_n(&g_nix_cache_gen, __ATOMIC_ACQUIRE);
    int nix_ok = (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) == cur_gen);
    size_t immut_root_len = 0;
    uint64_t vhash = NIX_FNV_OFFSET;

    if (rem[0] == '/') {
        vpath[0] = '/';
        vpath[1] = '\0';
    } else {
        int rc = get_base_vpath(dirfd, vpath, PATH_MAX_LEN, host_out, host_sz);
        if (rc < 0) return rc;
        if (nix_ok && c_strncmp(vpath, "/nix/store/", 11) == 0 && vpath[11] != '\0') {
            size_t eend = 11;
            while (vpath[eend] && vpath[eend] != '/') eend++;
            uint64_t rh = nix_hash_step(NIX_FNV_OFFSET, vpath, eend);
            if (nix_cache_get_h(cur_gen, vpath, eend, rh) == NC_IMMUT_ROOT) {
                immut_root_len = eend;
                vhash = nix_hash_step(rh, vpath + eend, c_strlen(vpath + eend));
            }
        }
    }

    size_t vlen = c_strlen(vpath);
    int symlinks = 0;
    int nix_dir_seen = 0;
    int host_valid = 0;
    uint8_t parent_ck = NC_EMPTY;
    size_t off = 0;

    while (rem[off]) {
        /* Fast skip verified /nix/store/<readonly-entry> root (3 components, 0 syscalls) */
        if (vlen == 1 && off == 0 && nix_ok && c_strncmp(rem, "/nix/store/", 11) == 0 &&
            rem[11] != '\0' && rem[11] != '/') {
            size_t eend = 11;
            while (rem[eend] && rem[eend] != '/') eend++;
            size_t elen = eend - 11;
            if (!((elen == 1 && rem[11] == '.') || (elen == 2 && rem[11] == '.' && rem[12] == '.'))) {
                uint64_t rh = nix_hash_step(NIX_FNV_OFFSET, rem, eend);
                if (nix_cache_get_h(cur_gen, rem, eend, rh) == NC_IMMUT_ROOT) {
                    memcpy(vpath, rem, eend);
                    vpath[eend] = '\0';
                    vlen = eend;
                    off = eend;
                    immut_root_len = eend;
                    vhash = rh;
                    parent_ck = NC_IMMUT_ROOT;
                    host_valid = 0;
                    continue;
                }
            }
        }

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
                host_valid = 0;
                parent_ck = NC_EMPTY;
                if (immut_root_len) {
                    if (vlen < immut_root_len) immut_root_len = 0;
                    else vhash = nix_hash_step(NIX_FNV_OFFSET, vpath, vlen);
                }
            }
            continue;
        }

        size_t prev_vlen = vlen;
        uint64_t prev_vhash = vhash;
        if (vlen > 1) {
            if (vlen + 1 >= PATH_MAX_LEN) return -ENAMETOOLONG;
            vpath[vlen++] = '/';
        }
        if (vlen + comp_len >= PATH_MAX_LEN) return -ENAMETOOLONG;
        memcpy(vpath + vlen, rem + comp_start, comp_len);
        vlen += comp_len;
        vpath[vlen] = '\0';
        host_valid = 0;
        if (immut_root_len) vhash = nix_hash_step(vhash, vpath + prev_vlen, vlen - prev_vlen);

        int should_follow = (!is_last) || trailing_slash || follow_last;
        if (!should_follow) continue;

        int self_exe = g_guest_exe[0] && is_proc_self_exe(vpath);
        if (!self_exe && immut_root_len) {
            uint8_t ck = nix_cache_get_h(cur_gen, vpath, vlen, vhash);
            if (ck == NC_NONLINK || ck == NC_NONEMPTY_DIR) {
                parent_ck = ck;
                continue;
            }
            if (ck == NC_EMPTY_DIR) {
                if (!is_last) {
                    int td = tail_child_depth(rem + off);
                    if (td >= 2 || (td == 1 && must_exist)) return -ENOENT;
                }
                parent_ck = ck;
                continue;
            }
            if (ck == NC_ENOENT) {
                if (!tail_has_dotdot(rem + off) && (!is_last || must_exist)) return -ENOENT;
                continue;
            }
        }

        long tlen;
        if (self_exe) {
            tlen = (long)c_strlen(g_guest_exe);
            if ((size_t)tlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
            memcpy(target, g_guest_exe, (size_t)tlen);
        } else {
            int is_pass = 0;
            int rc = map_vpath_to_host(vpath, vlen, host_out, host_sz, &is_pass);
            if (rc < 0) return rc;
            host_valid = 1;
            if (is_pass) continue;
            tlen = sc4(__NR_readlinkat, AT_FDCWD, (long)host_out, (long)target, PATH_MAX_LEN - 1);
        }

        if (tlen >= 0) {
            if (++symlinks > MAX_SYMLINKS) return -ELOOP;
            target[tlen] = '\0';

            const char *tail = rem + off;
            size_t tail_len = c_strlen(tail);
            if ((size_t)tlen + tail_len + 1 >= PATH_MAX_LEN) return -ENAMETOOLONG;

            c_memmove(rem + tlen, tail, tail_len + 1);
            memcpy(rem, target, (size_t)tlen);
            off = 0;
            host_valid = 0;
            immut_root_len = 0;
            parent_ck = NC_EMPTY;
            nix_dir_seen = 0;

            if (target[0] == '/') {
                vpath[0] = '/';
                vpath[1] = '\0';
                vlen = 1;
            } else {
                vlen = prev_vlen;
                vpath[vlen] = '\0';
            }
        } else if (tlen == -EINVAL) {
            if (immut_root_len) {
                if (!is_last) {
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_NONLINK);
                    parent_ck = NC_NONLINK;
                }
            } else if (!nix_ok) {
                if (vlen == 4 && c_strcmp(vpath, "/nix") == 0) {
                    nix_dir_seen = 1;
                } else if (vlen == 10 && nix_dir_seen && c_strcmp(vpath, "/nix/store") == 0 &&
                           !has_child_bind("/nix", 4) && !has_child_bind("/nix/store", 10)) {
                    size_t hl = c_strlen(host_out);
                    if (hl > 0 && hl < sizeof(g_nix_host)) {
                        memcpy(g_nix_host, host_out, hl + 1);
                        g_nix_host_len = hl;
                        __atomic_store_n(&g_nix_store_ok_gen, cur_gen, __ATOMIC_RELEASE);
                        nix_ok = 1;
                    }
                }
            } else if (vlen > 11 && c_strncmp(vpath, "/nix/store/", 11) == 0) {
                int has_sub = 0;
                for (size_t k = 11; k < vlen; k++) {
                    if (vpath[k] == '/') { has_sub = 1; break; }
                }
                if (!has_sub && is_readonly_dir_host(host_out)) {
                    vhash = nix_hash_step(NIX_FNV_OFFSET, vpath, vlen);
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_IMMUT_ROOT);
                    immut_root_len = vlen;
                    parent_ck = NC_IMMUT_ROOT;
                }
            }
        } else if (tlen == -ENOENT || tlen == -ENOTDIR) {
            if (immut_root_len && tlen == -ENOENT) {
                int parent_empty = 0;
                if (parent_ck == NC_NONLINK && prev_vlen > immut_root_len) {
                    size_t hlen = c_strlen(host_out);
                    size_t ctail = vlen - prev_vlen;
                    if (hlen > ctail && host_out[hlen - ctail] == '/') {
                        host_out[hlen - ctail] = '\0';
                        parent_empty = is_empty_readonly_dir_host(host_out);
                        host_out[hlen - ctail] = '/';
                        nix_cache_put_h(cur_gen, vpath, prev_vlen, prev_vhash,
                                        parent_empty ? NC_EMPTY_DIR : NC_NONEMPTY_DIR);
                    }
                }
                if (!parent_empty) nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_ENOENT);
            }
            if (!has_child_bind(vpath, vlen) && !tail_has_dotdot(rem + off)) {
                if (!is_last || tlen == -ENOTDIR || must_exist) return (int)tlen;
            }
        }
    }

    if (vpath_out) {
        if (vlen + 1 > vpath_out_sz) return -ENAMETOOLONG;
        memcpy(vpath_out, vpath, vlen + 1);
    }
    return host_valid ? 0 : map_vpath_to_host(vpath, vlen, host_out, host_sz, NULL);
}

static int __attribute__((noinline)) resolve_guest_path_stack_fallback(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz) {
    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    char target[PATH_MAX_LEN];
    return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                   vpath_out, vpath_out_sz, vpath, rem, target);
}

static int __attribute__((noinline)) resolve_guest_path_slot(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    struct scratch_slot *sc) {
    if (sc) {
        return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                       vpath_out, vpath_out_sz,
                                       sc->vpath, sc->rem, sc->target);
    }
    int idx = scratch_acquire();
    if (__builtin_expect(idx >= 0, 1)) {
        struct scratch_slot *s = &g_scratch_pool[idx];
        int rc = resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                         vpath_out, vpath_out_sz,
                                         s->vpath, s->rem, s->target);
        scratch_release(idx);
        return rc;
    }
    return resolve_guest_path_stack_fallback(dirfd, guest_path, flags, host_out, host_sz,
                                             vpath_out, vpath_out_sz);
}

static int resolve_guest_path(int dirfd, const char *guest_path, int flags,
                              char *host_out, size_t host_sz,
                              char *vpath_out, size_t vpath_out_sz) {
    return resolve_guest_path_slot(dirfd, guest_path, flags, host_out, host_sz,
                                   vpath_out, vpath_out_sz, NULL);
}

/* Emit SECCOMP_RET_ALLOW when PC lies in [g_host_text_lo, g_host_text_hi); falls through otherwise. */
static int emit_pc_allow(struct sock_filter *f, int n) {
    uint32_t lo_hi = (uint32_t)(g_host_text_lo >> 32);
    uint32_t lo_lo = (uint32_t)g_host_text_lo;
    uint32_t hi_hi = (uint32_t)(g_host_text_hi >> 32);
    uint32_t hi_lo = (uint32_t)g_host_text_hi;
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
    return n;
}

static void emit_nr_bsearch(struct sock_filter *f, int fcap, int *np, const uint32_t *a,
                            int lo, int hi, int *af, int *naf, int af_cap,
                            int *tf, int *ntf, int tf_cap) {
    if (lo >= hi) return;
    if (hi - lo <= 3) {
        for (int i = lo; i < hi; i++) {
            if (*ntf >= tf_cap) die("BPF trap_jt overflow", *ntf);
            if (*np >= fcap) die("BPF filter overflow", *np);
            tf[(*ntf)++] = *np;
            f[(*np)++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, a[i], 0, 0);
        }
        if (*naf >= af_cap) die("BPF allow_jf overflow", *naf);
        af[(*naf)++] = *np - 1;
        return;
    }
    int mid = lo + (hi - lo) / 2;
    if (*ntf >= tf_cap) die("BPF trap_jt overflow", *ntf);
    if (*np + 2 > fcap) die("BPF filter overflow", *np);
    tf[(*ntf)++] = *np;
    f[(*np)++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, a[mid], 0, 0);
    int jgt = (*np)++;
    emit_nr_bsearch(f, fcap, np, a, lo, mid, af, naf, af_cap, tf, ntf, tf_cap);
    int right = *np;
    int jgt_off = right - jgt - 1;
    if (jgt_off < 0 || jgt_off > 255) die("BPF branch overflow", jgt_off);
    f[jgt] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, a[mid],
                                          (uint8_t)jgt_off, 0);
    emit_nr_bsearch(f, fcap, np, a, mid + 1, hi, af, naf, af_cap, tf, ntf, tf_cap);
}

static void nl_pending_reset(void);
static int is_guest_bpf_range(uintptr_t lo, uintptr_t hi);
static void reset_guest_sigsys(void);

static inline int ranges_overlap(uintptr_t a_lo, uintptr_t a_hi, uintptr_t b_lo, uintptr_t b_hi) {
    return b_lo < b_hi && a_lo < b_hi && a_hi > b_lo;
}

static int overlaps_host_protected(uintptr_t lo, uintptr_t hi, int include_argv) {
    for (int i = 0; i < g_nhost_segs; i++) {
        if (ranges_overlap(lo, hi, g_host_segs[i].lo, g_host_segs[i].hi)) return 1;
    }
    if (g_host_arena &&
        ranges_overlap(lo, hi, (uintptr_t)g_host_arena, (uintptr_t)g_host_arena + HOST_ARENA_SIZE)) {
        return 1;
    }
    if (g_scratch_pool &&
        ranges_overlap(lo, hi, (uintptr_t)g_scratch_pool, (uintptr_t)g_scratch_pool + SCRATCH_POOL_SIZE)) {
        return 1;
    }
    if (ranges_overlap(lo, hi, g_exec_stage_lo, g_exec_stage_hi)) return 1;
    if (include_argv && ranges_overlap(lo, hi, g_argv_page_lo, g_argv_page_hi)) return 1;
    if (is_guest_bpf_range(lo, hi)) return 1;
    return 0;
}

static int overlaps_vdso(uintptr_t lo, uintptr_t hi) {
    for (int i = 0; i < g_nvdso_segs; i++) {
        if (ranges_overlap(lo, hi, g_vdso_segs[i].lo, g_vdso_segs[i].hi)) return 1;
    }
    return 0;
}

#include "lkernel_sysv.c"
#include "lkernel_elf.c"
#if LKERNEL_ENABLE_VINPUT
#include "lkernel_vinput.c"
#endif
#include "lkernel_dispatch.c"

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
    /* Block async guest signals (e.g. Go SIGURG, GC SIGUSR1) while inside sigsys_handler;
     * keep SIGSYS, SIGSEGV, SIGBUS unblocked so Box64 protectDB / Wine PAGE_GUARD handlers can run. */
    sa.sa_mask = ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)) |
                   (1ULL << (SIGSEGV - 1)) | (1ULL << (SIGBUS - 1)));
#if defined(__x86_64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTORER | SA_NODEFER;
    sa.sa_restorer = sigsys_restorer;
#elif defined(__aarch64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER;
#endif
    r = sc4(__NR_rt_sigaction, SIGSYS, (long)&sa, 0, 8);
    if (r < 0) die("rt_sigaction(SIGSYS) failed", r);

    /*
     * BPF layout: check arch and nr BEFORE instruction_pointer so Linux 5.11+ caches
     * untrapped hot syscalls in its constant-action allow bitmap. Only trapped hits
     * jump to the shared tail that exempts [g_host_text_lo, g_host_text_hi).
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
        __NR_newfstatat, __NR_statx, __NR_fstat,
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
        __NR_fchownat,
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
        __NR_connect, __NR_bind, __NR_getsockname, __NR_getpeername, __NR_recvmsg,
        __NR_execve, __NR_execveat,
#ifdef __NR_vfork
        __NR_vfork,
#endif
        __NR_rt_sigaction, __NR_rt_sigprocmask, __NR_rt_sigsuspend, __NR_sigaltstack,
        __NR_shmget, __NR_shmat, __NR_shmdt, __NR_shmctl,
        __NR_semget, __NR_semop, __NR_semtimedop, __NR_semctl,
        /* Trap cold cred setters even without --fake-root so Android Zygote seccomp cannot reject no-op setgid(getgid()). */
        __NR_setuid, __NR_setgid, __NR_setreuid, __NR_setregid,
        __NR_setresuid, __NR_setresgid, __NR_setgroups,
    };
    static const uint32_t fake_root_trapped[] = {
        __NR_fchown, __NR_sendmsg,
        __NR_getuid, __NR_geteuid, __NR_getgid, __NR_getegid,
        __NR_getresuid, __NR_getresgid, __NR_getgroups,
    };

    uint32_t list[128];
    const int list_cap = (int)(sizeof(list) / sizeof(list[0]));
    int lcnt = 0;
    for (size_t i = 0; i < sizeof(trapped) / sizeof(trapped[0]); i++) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = trapped[i];
    }
    if (g_fake_root) {
        for (size_t i = 0; i < sizeof(fake_root_trapped) / sizeof(fake_root_trapped[0]); i++) {
            if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
            list[lcnt++] = fake_root_trapped[i];
        }
    }
#if LKERNEL_ENABLE_VINPUT
    if (g_vinput_enabled) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_getsockopt;
    }
#endif
    for (int i = 1; i < lcnt; i++) {
        uint32_t v = list[i];
        int j = i - 1;
        while (j >= 0 && list[j] > v) { list[j + 1] = list[j]; j--; }
        list[j + 1] = v;
    }

    struct sock_filter f[384];
    const int fcap = (int)(sizeof(f) / sizeof(f[0]));
    int trap_jt[128], n_tjt = 0;
    const int tjt_cap = (int)(sizeof(trap_jt) / sizeof(trap_jt[0]));
    int trap_ja[16], n_tja = 0;
    const int tja_cap = (int)(sizeof(trap_ja) / sizeof(trap_ja[0]));
    int allow_jf[128], n_ajf = 0;
    const int ajf_cap = (int)(sizeof(allow_jf) / sizeof(allow_jf[0]));
    int n = 0;

#define BPF_EMIT(...) do { \
    if (n >= fcap) die("BPF filter overflow", n); \
    f[n++] = (struct sock_filter)__VA_ARGS__; \
} while (0)
#define BPF_EMIT_TRAP_JA() do { \
    if (n >= fcap) die("BPF filter overflow", n); \
    if (n_tja >= tja_cap) die("BPF trap_ja overflow", n_tja); \
    trap_ja[n_tja++] = n++; \
} while (0)

    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TARGET_AUDIT_ARCH, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)));

    /* Fast ENOSYS fallbacks in kernel (lkernel never issues these 4 syscalls) */
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_rseq, 3, 0));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone3, 2, 0));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_openat2, 1, 0));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_fchmodat2, 0, 1));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS));

    /* Conditional traps: only load args when nr matches, then return ALLOW or jump to PC tail */
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_mprotect, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendto, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, CLONE_VFORK, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

#if LKERNEL_ENABLE_VINPUT
    if (g_vinput_enabled) {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 10));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCGETS2, 7, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETS2, 6, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSW2, 5, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSF2, 4, 0));
        BPF_EMIT(BPF_STMT(BPF_ALU | BPF_AND | BPF_K, 0x0000FF00U));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x00004500U, 2, 0)); /* 'E' << 8 */
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x00004800U, 1, 0)); /* 'H' << 8 */
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();

        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 0, 6));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_AF_NETLINK, 0, 2));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_NETLINK_KOBJECT_UEVENT, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    } else
#endif
    {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 7));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCGETS2, 4, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETS2, 3, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSW2, 2, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSF2, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    }

#if LKERNEL_ENABLE_VINPUT
    if (!g_vinput_enabled && g_fake_root)
#else
    if (g_fake_root)
#endif
    {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getsockopt, 0, 6));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SOL_SOCKET, 0, 2));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SO_PEERCRED, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    }

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_seccomp, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SECCOMP_SET_MODE_FILTER, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl, 0, 8));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SYSCALL_USER_DISPATCH, 0, 1));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EINVAL));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SECCOMP, 0, 2));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SECCOMP_MODE_FILTER, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

#undef BPF_EMIT_TRAP_JA
#undef BPF_EMIT

    if (lcnt > 0) emit_nr_bsearch(f, fcap, &n, list, 0, lcnt, allow_jf, &n_ajf, ajf_cap, trap_jt, &n_tjt, tjt_cap);
    if (n + 12 > fcap) die("BPF filter overflow", n);

    int allow_idx = n;
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    int trap_idx = n;
    n = emit_pc_allow(f, n);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, LKERNEL_RET_TRAP);

    for (int i = 0; i < n_tja; i++) {
        int idx = trap_ja[i];
        if (trap_idx <= idx) die("BPF trap_ja offset underflow", trap_idx - idx - 1);
        f[idx] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JA, (uint32_t)(trap_idx - idx - 1), 0, 0);
    }
    for (int i = 0; i < n_tjt; i++) {
        int off = trap_idx - trap_jt[i] - 1;
        if (off < 0 || off > 255) die("BPF trap offset overflow", off);
        f[trap_jt[i]].jt = (uint8_t)off;
    }
    for (int i = 0; i < n_ajf; i++) {
        int off = allow_idx - allow_jf[i] - 1;
        if (off < 0 || off > 255) die("BPF allow offset overflow", off);
        f[allow_jf[i]].jf = (uint8_t)off;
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
    if (g_nbinds >= MAX_BINDS) die("too many -b bind mounts (max 128)", 0);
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
    if (gl > g_max_bind_guest_len) g_max_bind_guest_len = gl;
    g_nbinds++;
}

static int is_valid_guest_user(const char *s) {
    if (!s || !s[0] || c_strcmp(s, "root") == 0) return 0;
    for (size_t n = 0; s[n]; n++) {
        char c = s[n];
        int ok = (c >= 'a' && c <= 'z') || c == '_' ||
                 (n > 0 && ((c >= '0' && c <= '9') || c == '-'));
        if (!ok || n >= 32) return 0;
    }
    return 1;
}

static void record_host_segs(unsigned long at_phdr, unsigned long at_phnum, unsigned long at_phent) {
    g_nhost_segs = 0;
    if (at_phdr && at_phnum > 0 && at_phnum <= 64 && at_phent == sizeof(Elf64_Phdr)) {
        const Elf64_Phdr *phdrs = (const Elf64_Phdr *)(uintptr_t)at_phdr;
        uintptr_t bias = 0;
        int has_bias = 0;
        for (unsigned long i = 0; i < at_phnum; i++) {
            if (phdrs[i].p_type == PT_PHDR) {
                bias = (uintptr_t)at_phdr - phdrs[i].p_vaddr;
                has_bias = 1;
                break;
            }
        }
        if (!has_bias) {
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type == PT_LOAD) {
                    bias = (uintptr_t)__executable_start - phdrs[i].p_vaddr;
                    has_bias = 1;
                    break;
                }
            }
        }
        if (has_bias) {
            int overflow = 0;
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type != PT_LOAD || phdrs[i].p_memsz == 0) continue;
                uintptr_t lo = page_down(bias + phdrs[i].p_vaddr);
                uintptr_t hi = page_up(bias + phdrs[i].p_vaddr + phdrs[i].p_memsz);
                if (hi <= lo) continue;
                if (g_nhost_segs >= MAX_HOST_SEGS) { overflow = 1; break; }
                g_host_segs[g_nhost_segs].lo = lo;
                g_host_segs[g_nhost_segs].hi = hi;
                g_nhost_segs++;
            }
            if (overflow) g_nhost_segs = 0;
        }
    }
    if (g_nhost_segs == 0) {
        g_host_segs[0].lo = page_down((uintptr_t)__executable_start);
        g_host_segs[0].hi = page_up((uintptr_t)_end);
        g_nhost_segs = 1;
    }
}

static uintptr_t detect_va_limit(uintptr_t init_sp) {
    uintptr_t max_hi = init_sp;
    g_nvdso_segs = 0;
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (fd >= 0) {
        char buf[512];
        char line[256];
        size_t lpos = 0;
        int trunc = 0;
        for (;;) {
            long n = sc3(__NR_read, fd, (long)buf, sizeof(buf));
            if (n < 0) {
                if (n == -EINTR) continue;
                break;
            }
            if (n == 0) break;
            for (long i = 0; i < n; i++) {
                if (buf[i] == '\n') {
                    line[lpos] = '\0';
                    const char *p = line;
                    uintptr_t lo = parse_hex(p, &p);
                    if (*p == '-') {
                        uintptr_t hi = parse_hex(p + 1, &p);
                        if (hi > lo && *p == ' ') {
                            /* Ignore kernel-half special VMAs such as x86_64 [vsyscall] */
                            if (hi < (1ULL << 57) && hi > max_hi) max_hi = hi;
                            const char *q = p;
                            for (int col = 0; col < 4; col++) {
                                while (*q == ' ' || *q == '\t') q++;
                                while (*q && *q != ' ' && *q != '\t') q++;
                            }
                            while (*q == ' ' || *q == '\t') q++;
                            if (q[0] == '[' && q[1] == 'v' && g_nvdso_segs < MAX_VDSO_SEGS) {
                                g_vdso_segs[g_nvdso_segs].lo = lo;
                                g_vdso_segs[g_nvdso_segs].hi = hi;
                                g_nvdso_segs++;
                            }
                        }
                    }
                    lpos = 0;
                    trunc = 0;
                } else if (!trunc) {
                    if (lpos + 1 < sizeof(line)) line[lpos++] = buf[i];
                    else trunc = 1;
                }
            }
        }
        sc1(__NR_close, fd);
    }
    if (g_nvdso_segs == 0 && g_vdso_ehdr) {
        uintptr_t vlo = page_down((uintptr_t)g_vdso_ehdr);
        g_vdso_segs[0].lo = vlo;
        g_vdso_segs[0].hi = vlo + 2UL * g_page_size;
        g_nvdso_segs = 1;
    }

    uintptr_t lim = 1ULL << 39;
    while (lim < max_hi && lim < (1ULL << 56)) lim <<= 1;
    while (lim < (1ULL << 56)) {
        long p = sc6(__NR_mmap, (long)lim, (long)g_page_size, PROT_NONE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p < 0 && p > -4096) break;
        uintptr_t got = (uintptr_t)p;
        (void)sc2(__NR_munmap, p, (long)g_page_size);
        if (got < lim) break;
        lim <<= 1;
    }
#if defined(__x86_64__)
    if (lim > g_page_size) lim -= g_page_size;
#endif
    return lim;
}

void c_main(unsigned long *init_sp) {
    int argc = (int)init_sp[0];
    char **argv = (char **)(init_sp + 1);
    char **envp = argv + argc + 1;
    char **ep = envp;
    while (*ep) ep++;
    unsigned long *auxv = (unsigned long *)(ep + 1);
    unsigned long at_phdr = 0, at_phnum = 0, at_phent = 0;
    for (size_t i = 0; auxv[i] != AT_NULL; i += 2) {
        if (auxv[i] == AT_SYSINFO_EHDR) g_vdso_ehdr = auxv[i + 1];
        if (auxv[i] == AT_PAGESZ && auxv[i + 1] >= 4096) g_page_size = auxv[i + 1];
        if (auxv[i] == AT_HWCAP) { g_hwcap = auxv[i + 1]; g_has_hwcap = 1; }
        if (auxv[i] == AT_HWCAP2) { g_hwcap2 = auxv[i + 1]; g_has_hwcap2 = 1; }
        if (auxv[i] == AT_CLKTCK) { g_clktck = auxv[i + 1]; g_has_clktck = 1; }
        if (auxv[i] == AT_PHDR) at_phdr = auxv[i + 1];
        if (auxv[i] == AT_PHNUM) at_phnum = auxv[i + 1];
        if (auxv[i] == AT_PHENT) at_phent = auxv[i + 1];
    }

    const char *guest_user = NULL;
    int argi = 1;
    while (argi < argc && argv[argi][0] == '-') {
        if (c_strcmp(argv[argi], "--no-fake-root") == 0) {
            g_fake_root = 0;
            argi++;
        } else if (c_strcmp(argv[argi], "--user") == 0 && argi + 1 < argc) {
            guest_user = argv[argi + 1];
            if (!is_valid_guest_user(guest_user)) {
                write_str(2, "lkernel: invalid --user\n");
                sc1(__NR_exit_group, 2);
            }
            argi += 2;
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
        write_str(2, "usage: lkernel [--no-fake-root] [--user <name>] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]\n");
        sc1(__NR_exit_group, 2);
    }

    g_real_uid = (uint32_t)sc0(__NR_getuid);
    g_real_gid = (uint32_t)sc0(__NR_getgid);
    if (!g_fake_root) {
        g_ruid = g_euid = g_suid = g_fsuid = g_real_uid;
        g_rgid = g_egid = g_sgid = g_fsgid = g_real_gid;
    }
    record_host_segs(at_phdr, at_phnum, at_phent);
    g_host_text_lo = page_down((uintptr_t)__executable_start);
    g_host_text_hi = page_up((uintptr_t)_etext);
    g_orig_brk = (uintptr_t)sc1(__NR_brk, 0);
    g_va_limit = detect_va_limit((uintptr_t)init_sp);
    if (argc > 0 && argv[0]) {
        uintptr_t lo = (uintptr_t)argv[0];
        uintptr_t cur = lo;
        int ok = 1;
        for (int i = 0; i < argc; i++) {
            if (!argv[i] || (uintptr_t)argv[i] != cur) {
                ok = 0;
                break;
            }
            size_t l = c_strlen(argv[i]) + 1;
            if (cur > ~(uintptr_t)0 - l) {
                ok = 0;
                break;
            }
            cur += l;
        }
        if (ok && cur > lo) {
            uintptr_t plo = page_down(lo);
            uintptr_t phi = page_up(cur);
            if (phi > plo) {
                g_host_argv_lo = lo;
                g_host_argv_hi = cur;
                g_argv_page_lo = plo;
                g_argv_page_hi = phi;
            }
        }
    }

    long arena = sc6(__NR_mmap, 0, (long)HOST_ARENA_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena < 0 && arena > -4096) die("mmap host arena failed", arena);
    g_host_arena = (uint8_t *)arena;

    long spool = sc6(__NR_mmap, 0, (long)SCRATCH_POOL_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (spool < 0 && spool > -4096) die("mmap scratch pool failed", spool);
    g_scratch_pool = (struct scratch_slot *)spool;
    g_scratch_pid = (uint32_t)sc0(__NR_getpid);

    long rr = canonicalize_path(argv[argi], O_RDONLY | O_DIRECTORY, g_rootfs, sizeof(g_rootfs));
    if (rr <= 0) die("cannot open rootfs directory", rr);
    g_rootfs_len = (size_t)rr;
    long cr = sc1(__NR_chdir, (long)g_rootfs);
    if (cr < 0) die("chdir(rootfs) failed", cr);
    init_ipc_dir();
#if LKERNEL_ENABLE_VINPUT
    vinput_init();
#endif

    /* Provide clean default guest env and strip Android/host-path variables (e.g. Zygote TMPDIR) */
    size_t env_map_sz = page_up((size_t)(MAX_EXEC_ENVS + 1) * sizeof(char *));
    long env_map = sc6(__NR_mmap, 0, (long)env_map_sz, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (env_map < 0 && env_map > -4096) die("mmap guest env failed", env_map);
    char **guest_env = (char **)env_map;
    int ge = 0;
    char path_env[] = "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    char home_env[64];
    char tmp_env[]  = "TMPDIR=/tmp";
    char term_env[] = "TERM=xterm-256color";
    char user_env[64];
    char logname_env[64];
    if (guest_user) {
        size_t ul = c_strlen(guest_user);
        memcpy(home_env, "HOME=/home/", 11);
        memcpy(home_env + 11, guest_user, ul + 1);
        memcpy(user_env, "USER=", 5);
        memcpy(user_env + 5, guest_user, ul + 1);
        memcpy(logname_env, "LOGNAME=", 8);
        memcpy(logname_env + 8, guest_user, ul + 1);
        char host_home[PATH_MAX_LEN];
        if (resolve_guest_path(AT_FDCWD, home_env + 5, 1, host_home, sizeof(host_home), NULL, 0) == 0) {
            (void)sc1(__NR_chdir, (long)host_home);
        }
    } else {
        memcpy(home_env, "HOME=/root", 11);
        memcpy(user_env, "USER=root", 10);
    }
    int has_term = 0, has_user = 0;
    for (int i = 0; envp[i]; i++) {
#if LKERNEL_ENABLE_TEST_HOOKS
        if (c_strcmp(envp[i], "ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1") == 0) g_test_force_execmod = 1;
#endif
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
        if (guest_user && (c_strncmp(envp[i], "USER=", 5) == 0 || c_strncmp(envp[i], "LOGNAME=", 8) == 0)) continue;
        if (c_strncmp(envp[i], "TERM=", 5) == 0) has_term = 1;
        if (c_strncmp(envp[i], "USER=", 5) == 0) has_user = 1;
        if (ge >= MAX_EXEC_ENVS - 8) die("initial environment too large", -E2BIG);
        guest_env[ge++] = envp[i];
    }
    guest_env[ge++] = path_env;
    guest_env[ge++] = home_env;
    guest_env[ge++] = tmp_env;
    if (!has_term) guest_env[ge++] = term_env;
    if (guest_user) {
        guest_env[ge++] = user_env;
        guest_env[ge++] = logname_env;
    } else if (!has_user && g_fake_root) {
        guest_env[ge++] = user_env;
    }
    guest_env[ge] = NULL;

    uintptr_t entry = 0, sp = 0;
    int rc = exec_guest_image(AT_FDCWD, argv[argi + 1], &argv[argi + 1], guest_env, 0, 0, NULL, &entry, &sp);
    (void)sc2(__NR_munmap, env_map, (long)env_map_sz);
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
