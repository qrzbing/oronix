#ifndef JANUX_UAPI_H
#define JANUX_UAPI_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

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
#include <asm/statfs.h>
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

#ifndef SEEK_SET
#define SEEK_SET 0
#endif
#ifndef SEEK_CUR
#define SEEK_CUR 1
#endif
#ifndef DT_UNKNOWN
#define DT_UNKNOWN 0
#endif
#ifndef DT_DIR
#define DT_DIR 4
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
#ifndef CLOCK_BOOTTIME
#define CLOCK_BOOTTIME 7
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
#ifndef __NR_pidfd_send_signal
#define __NR_pidfd_send_signal 424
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
#ifndef __NR_pidfd_open
#define __NR_pidfd_open 434
#endif
#ifndef __NR_clone3
#define __NR_clone3 435
#endif
#ifndef __NR_close_range
#define __NR_close_range 436
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_pidfd_getfd
#define __NR_pidfd_getfd 438
#endif
#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif
#ifndef __NR_process_madvise
#define __NR_process_madvise 440
#endif
#ifndef __NR_epoll_pwait2
#define __NR_epoll_pwait2 441
#endif
#ifndef __NR_mount_setattr
#define __NR_mount_setattr 442
#endif
#ifndef __NR_landlock_create_ruleset
#define __NR_landlock_create_ruleset 444
#endif
#ifndef __NR_landlock_add_rule
#define __NR_landlock_add_rule 445
#endif
#ifndef __NR_landlock_restrict_self
#define __NR_landlock_restrict_self 446
#endif
#ifndef __NR_memfd_secret
#define __NR_memfd_secret 447
#endif
#ifndef __NR_futex_waitv
#define __NR_futex_waitv 449
#endif
#ifndef __NR_fchmodat2
#define __NR_fchmodat2 452
#endif
#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#else
#define __NR_memfd_create 319
#endif
#endif
#ifndef __NR_copy_file_range
#if defined(__aarch64__)
#define __NR_copy_file_range 285
#else
#define __NR_copy_file_range 326
#endif
#endif
#ifndef __NR_set_robust_list
#if defined(__aarch64__)
#define __NR_set_robust_list 99
#else
#define __NR_set_robust_list 273
#endif
#endif
#ifndef __NR_get_robust_list
#if defined(__aarch64__)
#define __NR_get_robust_list 100
#else
#define __NR_get_robust_list 274
#endif
#endif
#ifndef __NR_ptrace
#if defined(__aarch64__)
#define __NR_ptrace 117
#else
#define __NR_ptrace 101
#endif
#endif

#ifndef K_MFD_CLOEXEC
#define K_MFD_CLOEXEC         1U
#endif
#ifndef K_MFD_ALLOW_SEALING
#define K_MFD_ALLOW_SEALING   2U
#endif
#ifndef F_SETFD
#define F_SETFD               2
#endif
#ifndef K_F_DUPFD
#define K_F_DUPFD             0
#endif
#ifndef K_F_DUPFD_CLOEXEC
#define K_F_DUPFD_CLOEXEC     1030
#endif
#ifndef K_F_ADD_SEALS
#define K_F_ADD_SEALS         1033
#endif
#ifndef K_F_GET_SEALS
#define K_F_GET_SEALS         1034
#endif
#ifndef K_F_SEAL_SEAL
#define K_F_SEAL_SEAL         0x0001
#endif
#ifndef K_F_SEAL_SHRINK
#define K_F_SEAL_SHRINK       0x0002
#endif
#ifndef K_F_SEAL_GROW
#define K_F_SEAL_GROW         0x0004
#endif
#ifndef K_F_SEAL_WRITE
#define K_F_SEAL_WRITE        0x0008
#endif
#ifndef K_F_SEAL_FUTURE_WRITE
#define K_F_SEAL_FUTURE_WRITE 0x0010
#endif
#ifndef O_PATH
#define O_PATH 010000000
#endif
#ifndef F_OK
#define F_OK 0
#endif
#ifndef R_OK
#define R_OK 4
#endif
#ifndef W_OK
#define W_OK 2
#endif
#ifndef X_OK
#define X_OK 1
#endif
#ifndef AT_RECURSIVE
#define AT_RECURSIVE 0x8000
#endif
#ifndef CLONE_NEWTIME
#define CLONE_NEWTIME 0x00000080
#endif
#ifndef CLONE_NEWNS
#define CLONE_NEWNS 0x00020000
#endif
#ifndef CLONE_NEWCGROUP
#define CLONE_NEWCGROUP 0x02000000
#endif
#ifndef CLONE_NEWUTS
#define CLONE_NEWUTS 0x04000000
#endif
#ifndef CLONE_NEWIPC
#define CLONE_NEWIPC 0x08000000
#endif
#ifndef CLONE_NEWUSER
#define CLONE_NEWUSER 0x10000000
#endif
#ifndef CLONE_NEWPID
#define CLONE_NEWPID 0x20000000
#endif
#ifndef CLONE_NEWNET
#define CLONE_NEWNET 0x40000000
#endif
#ifndef PR_CAPBSET_READ
#define PR_CAPBSET_READ 23
#endif
#ifndef PR_CAPBSET_DROP
#define PR_CAPBSET_DROP 24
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

#define K_TCGETS                 0x5401U
#define K_TCSETS                 0x5402U
#define K_TCSETSW                0x5403U
#define K_TCSETSF                0x5404U
#define K_TCGETS2                0x802c542aU
#define K_TCSETS2                0x402c542bU
#define K_TCSETSW2               0x402c542cU
#define K_TCSETSF2               0x402c542dU
#define K_SOL_SOCKET             1
#define K_SO_TYPE                3
#define K_SO_PEERCRED            17
#define K_SCM_RIGHTS             1
#define K_SCM_CREDENTIALS        2
#define K_AF_INET                2
#define K_AF_INET6               10
#define K_AF_NETLINK             16
#define K_SOCK_STREAM            1
#define K_TCP_ESTABLISHED        1
#define K_TCP_SYN_SENT           2
#define K_TCP_CLOSE              7
#define K_TCP_LISTEN             10
#define K_NETLINK_KOBJECT_UEVENT 15
#define K_RTM_NEWLINK            16
#define K_RTM_GETLINK            18
#define K_RTM_NEWADDR            20
#define K_RTM_GETADDR            22
#define K_NLMSG_ERROR            2
#define K_NLMSG_DONE             3
#define K_NLM_F_REQUEST          1U
#define K_NLM_F_MULTI            2U
#define K_NLM_F_ACK              4U
#define K_NLM_F_CAPPED           0x100U
#define K_ARPHRD_LOOPBACK        772
#define K_IFLA_IFNAME            3
#define K_MSG_PEEK               2
#define K_MSG_CTRUNC             0x08U
#define K_MSG_TRUNC              0x20U
#define K_MSG_DONTWAIT           0x40U
#define K_MSG_CMSG_CLOEXEC       0x40000000L
#define K_SYSFS_MAGIC            0x62656572L
#define K_ST_RDONLY              0x0001UL
#define K_ST_VALID               0x0020UL
#define K_SIOCGIFNAME            0x8910U
#define K_SIOCGIFFLAGS           0x8913U
#define K_SIOCGIFINDEX           0x8933U
#define K_PTRACE_ATTACH          16
#define K_PTRACE_SEIZE           0x4206

#define K_MS_RDONLY              1UL
#define K_MS_NOSUID              2UL
#define K_MS_NODEV               4UL
#define K_MS_NOEXEC              8UL
#define K_MS_REMOUNT             32UL
#define K_MS_BIND                4096UL
#define K_MS_MOVE                8192UL
#define K_MS_REC                 16384UL
#define K_MS_SILENT              32768UL
#define K_MS_UNBINDABLE          (1UL << 17)
#define K_MS_PRIVATE             (1UL << 18)
#define K_MS_SLAVE               (1UL << 19)
#define K_MS_SHARED              (1UL << 20)
#define K_MS_MGC_MSK             0xffff0000UL
#define K_MS_MGC_VAL             0xc0ed0000UL
#define K_MNT_FORCE              1
#define K_MNT_DETACH             2
#define K_MNT_EXPIRE             4
#define K_UMOUNT_NOFOLLOW        8

#define K_MOUNT_ATTR_RDONLY      0x00000001ULL
#define K_MOUNT_ATTR_NOSUID      0x00000002ULL
#define K_MOUNT_ATTR_NODEV       0x00000004ULL
#define K_MOUNT_ATTR_NOEXEC      0x00000008ULL
#define K_MOUNT_ATTR_IDMAP       0x00100000ULL

#define K_RENAME_NOREPLACE       (1U << 0)
#define K_RENAME_EXCHANGE        (1U << 1)
#define K_RENAME_WHITEOUT        (1U << 2)

#define K_LINUX_CAPABILITY_VERSION_1 0x19980330U
#define K_LINUX_CAPABILITY_VERSION_2 0x20071026U
#define K_LINUX_CAPABILITY_VERSION_3 0x20080522U

struct k_mount_attr {
    uint64_t attr_set;
    uint64_t attr_clr;
    uint64_t propagation;
    uint64_t userns_fd;
};

struct k_cap_user_header {
    uint32_t version;
    int32_t  pid;
};

struct k_cap_user_data {
    uint32_t effective;
    uint32_t permitted;
    uint32_t inheritable;
};

struct k_iovec {
    void  *iov_base;
    size_t iov_len;
};

struct k_sockaddr_in {
    uint16_t sin_family;
    uint16_t sin_port;
    uint8_t  sin_addr[4];
    uint8_t  sin_zero[8];
};

struct k_sockaddr_in6 {
    uint16_t sin6_family;
    uint16_t sin6_port;
    uint32_t sin6_flowinfo;
    uint8_t  sin6_addr[16];
    uint32_t sin6_scope_id;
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

struct k_statfs {
    long f_type;
    long f_bsize;
    long f_blocks;
    long f_bfree;
    long f_bavail;
    long f_files;
    long f_ffree;
    int  f_fsid[2];
    long f_namelen;
    long f_frsize;
    long f_flags;
    long f_spare[4];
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

_Static_assert(offsetof(siginfo_t, si_errno) == 4 && offsetof(siginfo_t, si_code) == 8,
               "siginfo_t layout mismatch");
_Static_assert(offsetof(ucontext_t, uc_stack) == 16 && sizeof(stack_t) == 24,
               "ucontext_t.uc_stack layout mismatch");
_Static_assert(sizeof(struct k_sockaddr_in) == 16 && sizeof(struct k_sockaddr_in6) == 28,
               "sockaddr_in/in6 ABI layout mismatch");
_Static_assert(sizeof(struct k_sockaddr_nl) == 12 && sizeof(struct k_nlmsghdr) == 16 &&
               sizeof(struct k_ifinfomsg) == 16 && sizeof(struct k_rtattr) == 4 &&
               sizeof(struct k_iovec) == 16, "netlink/iovec ABI layout mismatch");
_Static_assert(sizeof(struct k_msghdr) == 56 && sizeof(struct k_cmsghdr) == 16,
               "kernel msghdr/cmsghdr layout mismatch");
_Static_assert(sizeof(struct k_termios) == 36 && sizeof(struct k_termios2) == 44,
               "termios/termios2 size mismatch");
_Static_assert(sizeof(struct ipc64_perm) == 48 && sizeof(struct shmid64_ds) == 112 &&
               sizeof(struct sembuf) == 6 && sizeof(struct flock) == 32,
               "SysV IPC/flock ABI layout mismatch");
_Static_assert(sizeof(struct robust_list_head) == 24 &&
               offsetof(struct robust_list_head, list) == 0 &&
               offsetof(struct robust_list_head, futex_offset) == 8 &&
               offsetof(struct robust_list_head, list_op_pending) == 16,
               "struct robust_list_head ABI layout mismatch");
_Static_assert(sizeof(struct k_mount_attr) == 32 &&
               sizeof(struct k_cap_user_header) == 8 &&
               sizeof(struct k_cap_user_data) == 12 &&
               sizeof(struct k_statfs) == 120 &&
               offsetof(struct k_statfs, f_flags) == 80,
               "mount_setattr/cap/statfs ABI layout mismatch");
_Static_assert(offsetof(struct statfs, f_flags) == 80 &&
               sizeof(((struct statfs *)0)->f_flags) == sizeof(long),
               "struct statfs.f_flags ABI layout mismatch");
#if defined(__aarch64__)
_Static_assert(sizeof(struct semid64_ds) == 88 && offsetof(struct semid64_ds, sem_nsems) == 64,
               "aarch64 semid64_ds layout mismatch");
#elif defined(__x86_64__)
_Static_assert(sizeof(struct semid64_ds) == 104 && offsetof(struct semid64_ds, sem_nsems) == 80,
               "x86_64 semid64_ds layout mismatch");
#endif

#endif /* JANUX_UAPI_H */
