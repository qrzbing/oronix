#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/seccomp.h>
#include <poll.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__x86_64__)
#define WRAP_AUDIT_ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define WRAP_AUDIT_ARCH AUDIT_ARCH_AARCH64
#else
#error "Unsupported architecture: only x86_64 and aarch64 are supported"
#endif

#ifndef SECCOMP_SET_MODE_FILTER
#define SECCOMP_SET_MODE_FILTER 1
#endif
#ifndef SECCOMP_FILTER_FLAG_NEW_LISTENER
#define SECCOMP_FILTER_FLAG_NEW_LISTENER (1UL << 3)
#endif
#ifndef SECCOMP_RET_USER_NOTIF
#define SECCOMP_RET_USER_NOTIF 0x7fc00000U
#endif
#ifndef SECCOMP_USER_NOTIF_FLAG_CONTINUE
#define SECCOMP_USER_NOTIF_FLAG_CONTINUE (1U << 0)
#endif
#ifndef NETLINK_SOCK_DIAG
#define NETLINK_SOCK_DIAG 4
#endif
#ifndef SYS_mount_setattr
#define SYS_mount_setattr 442
#endif
#ifndef SYS_faccessat2
#define SYS_faccessat2 439
#endif
#ifndef SYS_copy_file_range
#if defined(__aarch64__)
#define SYS_copy_file_range 285
#else
#define SYS_copy_file_range 326
#endif
#endif
#ifndef SYS_statx
#if defined(__aarch64__)
#define SYS_statx 291
#else
#define SYS_statx 332
#endif
#endif
#define WRAP_SYS_pidfd_send_signal      424
#define WRAP_SYS_pidfd_open             434
#define WRAP_SYS_close_range            436
#define WRAP_SYS_pidfd_getfd            438
#define WRAP_SYS_process_madvise        440
#define WRAP_SYS_epoll_pwait2           441
#define WRAP_SYS_landlock_create_ruleset 444
#define WRAP_SYS_landlock_add_rule      445
#define WRAP_SYS_landlock_restrict_self 446
#define WRAP_SYS_memfd_secret           447
#define WRAP_SYS_futex_waitv            449
#ifndef PR_CAPBSET_DROP
#define PR_CAPBSET_DROP 24
#endif

#define WRAP_TCGETS2             0x802c542aU
#define WRAP_TCSETS2             0x402c542bU
#define WRAP_TCSETSW2            0x402c542cU
#define WRAP_TCSETSF2            0x402c542dU
#define WRAP_SIOCGIFINDEX        0x8933U
#define WRAP_F_ADD_SEALS         1033U
#define WRAP_F_SEAL_FUTURE_WRITE 0x0010U

static int wr_str(const char *p, const char *s) {
    int fd = open(p, O_WRONLY);
    if (fd < 0) return -1;
    ssize_t n = write(fd, s, strlen(s));
    close(fd);
    return n == (ssize_t)strlen(s) ? 0 : -1;
}

static int install_filter(struct sock_filter *flt, size_t len) {
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        perror("PR_SET_NO_NEW_PRIVS");
        return 3;
    }
    struct sock_fprog pr = { .len = (unsigned short)len, .filter = flt };
    if (syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) != 0) {
        perror("seccomp");
        return 4;
    }
    return 0;
}

static int run_proc_mount(int argc, char **argv) {
    if (argc < 5) return 2;
    uid_t uid = getuid();
    gid_t gid = getgid();
    if (unshare(CLONE_NEWUSER | CLONE_NEWNS) != 0) {
        if (errno == EPERM || errno == EACCES) {
            printf("SKIP\n");
            return 0;
        }
        return 3;
    }
    char umap[64], gmap[64];
    snprintf(umap, sizeof(umap), "1000 %u 1\n", (unsigned)uid);
    snprintf(gmap, sizeof(gmap), "1000 %u 1\n", (unsigned)gid);
    if (wr_str("/proc/self/setgroups", "deny") != 0 ||
        wr_str("/proc/self/uid_map", umap) != 0 ||
        wr_str("/proc/self/gid_map", gmap) != 0) {
        printf("SKIP\n");
        return 0;
    }
    if (mount(argv[2], "/proc/version", NULL, MS_BIND, NULL) != 0 ||
        mount(argv[3], "/proc/bus", NULL, MS_BIND, NULL) != 0) {
        printf("SKIP\n");
        return 0;
    }
    if (mount(argv[3], "/sys/bus/pci", NULL, MS_BIND, NULL) == 0) {
        setenv("TEST_SYS_PCI", "1", 1);
    }
    execv(argv[4], &argv[4]);
    perror("execv");
    return 127;
}

static int can_bind_deny_overflow(const char *deny_file, uid_t uid, gid_t gid) {
    /* Probe in a child process so AppArmor-restricted userns (e.g. Ubuntu 24.04 where
     * unshare(CLONE_NEWUSER) succeeds but uid_map/mount fails) never strands the parent
     * inside an unmapped user namespace (uid/gid 65534 -> lchown EINVAL). */
    pid_t p = fork();
    if (p < 0) return 0;
    if (p == 0) {
        char umap[64], gmap[64];
        snprintf(umap, sizeof(umap), "1000 %u 1\n", (unsigned)uid);
        snprintf(gmap, sizeof(gmap), "1000 %u 1\n", (unsigned)gid);
        if (unshare(CLONE_NEWUSER | CLONE_NEWNS) != 0 ||
            wr_str("/proc/self/setgroups", "deny") != 0 ||
            wr_str("/proc/self/uid_map", umap) != 0 ||
            wr_str("/proc/self/gid_map", gmap) != 0 ||
            mount(deny_file, "/proc/sys/kernel/overflowuid", NULL, MS_BIND, NULL) != 0 ||
            mount(deny_file, "/proc/sys/kernel/overflowgid", NULL, MS_BIND, NULL) != 0) {
            _exit(1);
        }
        _exit(0);
    }
    int st = 0;
    return (waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_android_sandbox(int argc, char **argv, int deny_vnetns) {
    /* Usage: --android-sandbox[-vnetns] <deny_file> <cmd...>
     * Simulates Android 10-16 untrusted_app Zygote seccomp + SELinux:
     * 1. Optionally bind-mounts a chmod-000 file over /proc/sys/kernel/overflow{u,g}id when host allows userns.
     * 2. Installs a parent seccomp filter that TRAPs host mount/umount2/pivot_root/unshare/mount_setattr/
     *    sethostname/PR_CAPBSET_DROP (so any host call from janux triggers a loud stderr error & -ENOSYS)
     *    and returns EPERM on capset.
     * 3. When deny_vnetns != 0, ALSO returns EACCES on ioctl(SIOCGIFINDEX), bind(AF_NETLINK), and
     *    sendto(AF_NETLINK) to simulate Android 11-16 SELinux unix/netlink denials. */
    if (argc < 4) return 2;
    const char *deny_file = argv[2];
    if (deny_file[0] && strcmp(deny_file, "-") != 0) {
        uid_t uid = getuid();
        gid_t gid = getgid();
        if (can_bind_deny_overflow(deny_file, uid, gid) &&
            unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0) {
            char umap[64], gmap[64];
            snprintf(umap, sizeof(umap), "1000 %u 1\n", (unsigned)uid);
            snprintf(gmap, sizeof(gmap), "1000 %u 1\n", (unsigned)gid);
            if (wr_str("/proc/self/setgroups", "deny") == 0 &&
                wr_str("/proc/self/uid_map", umap) == 0 &&
                wr_str("/proc/self/gid_map", gmap) == 0) {
                (void)mount(deny_file, "/proc/sys/kernel/overflowuid", NULL, MS_BIND, NULL);
                (void)mount(deny_file, "/proc/sys/kernel/overflowgid", NULL, MS_BIND, NULL);
            }
        }
    }

    int rc;
    if (deny_vnetns) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mount, 18, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_umount2, 17, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_pivot_root, 16, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_unshare, 15, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mount_setattr, 14, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sethostname, 13, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_capset, 13, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_CAPBSET_DROP, 9, 12),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_ioctl, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_SIOCGIFINDEX, 8, 9),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_bind, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 5, 6),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sendto, 0, 5),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 2, 3),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
    } else {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mount, 9, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_umount2, 8, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_pivot_root, 7, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_unshare, 6, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mount_setattr, 5, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sethostname, 4, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_capset, 4, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 4),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_CAPBSET_DROP, 0, 2),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
    }
    if (rc != 0) return rc;
    execv(argv[3], &argv[3]);
    perror("execv");
    return 127;
}

static int is_denied_proc_net_leaf(const char *leaf) {
    static const char *const denied[] = {
        "tcp", "tcp6", "udp", "udp6", "unix", "raw", "raw6",
        "netlink", "packet", "sockstat", "sockstat6"
    };
    for (size_t i = 0; i < sizeof(denied) / sizeof(denied[0]); i++) {
        if (strcmp(leaf, denied[i]) == 0) return 1;
    }
    return 0;
}

static int is_denied_proc_net_path(const char *path) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (strncmp(p, "net/", 4) == 0) return is_denied_proc_net_leaf(p + 4);
    if (strncmp(p, "self/", 5) == 0) {
        p += 5;
    } else if (strncmp(p, "thread-self/", 12) == 0) {
        p += 12;
    } else if (*p >= '0' && *p <= '9') {
        while (*p >= '0' && *p <= '9') p++;
        if (*p != '/') return 0;
        p++;
    } else {
        return 0;
    }
    if (strncmp(p, "net/", 4) == 0) return is_denied_proc_net_leaf(p + 4);
    return 0;
}

static int send_fd(int sock, int fd) {
    char dummy = 'F';
    struct iovec iov = { &dummy, 1 };
    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_u.buf;
    msg.msg_controllen = sizeof(cmsg_u.buf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd, sizeof(int));
    return sendmsg(sock, &msg, 0) == 1 ? 0 : -1;
}

static int recv_fd(int sock) {
    char dummy = 0;
    struct iovec iov = { &dummy, 1 };
    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_u.buf;
    msg.msg_controllen = sizeof(cmsg_u.buf);
    if (recvmsg(sock, &msg, 0) != 1) return -1;
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    if (!cm || cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS ||
        cm->cmsg_len != CMSG_LEN(sizeof(int))) {
        return -1;
    }
    int fd = -1;
    memcpy(&fd, CMSG_DATA(cm), sizeof(int));
    return fd;
}

static int read_remote_path(pid_t pid, uint64_t ptr, char *buf, size_t cap) {
    if (ptr == 0 || cap < 2) return -1;
    memset(buf, 0, cap);
    /* Read safely without crossing into an unmapped adjacent page when possible. */
    size_t page_rem = 4096U - (size_t)(ptr & 4095U);
    size_t chunk = (cap - 1 < page_rem) ? (cap - 1) : page_rem;
    if (chunk == 0) chunk = cap - 1;
    struct iovec local = { buf, chunk };
    struct iovec remote = { (void *)(uintptr_t)ptr, chunk };
    ssize_t n = process_vm_readv(pid, &local, 1, &remote, 1, 0);
    if (n <= 0) return -1;
    buf[n] = '\0';
    if (memchr(buf, '\0', (size_t)n) == NULL && (size_t)n < cap - 1) {
        size_t rem = (cap - 1) - (size_t)n;
        struct iovec l2 = { buf + n, rem };
        struct iovec r2 = { (void *)(uintptr_t)(ptr + (uint64_t)n), rem };
        ssize_t n2 = process_vm_readv(pid, &l2, 1, &r2, 1, 0);
        if (n2 > 0) buf[(size_t)n + (size_t)n2] = '\0';
    }
    return 0;
}

/* Simulates Android 10-16 Enforcing SELinux denying /proc/net/{tcp,tcp6,udp,udp6,unix,raw,raw6,
 * netlink,packet,sockstat,sockstat6} (across parent & all child processes, including real lsof)
 * AND socket(AF_NETLINK, *, NETLINK_SOCK_DIAG) with -EACCES. */
static int run_deny_proc_net_tcp(int argc, char **argv) {
    if (argc < 3) return 2;
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
        perror("socketpair");
        return 3;
    }

    pid_t child = fork();
    if (child < 0) {
        perror("fork");
        return 3;
    }
    if (child == 0) {
        close(sv[0]);
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),

            /* Deny socket(AF_NETLINK, *, NETLINK_SOCK_DIAG) with -EACCES */
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 0, 6),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_NETLINK, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, NETLINK_SOCK_DIAG, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),

            /* Route path lookups to supervisor to enforce /proc/net/<file> EACCES across all PIDs */
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_openat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_newfstatat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_statx, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_faccessat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_faccessat2, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
#ifdef SYS_open
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_open, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
#endif
#ifdef SYS_stat
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_stat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
#endif
#ifdef SYS_lstat
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_lstat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
#endif
#ifdef SYS_access
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_access, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
#endif
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) _exit(3);
        struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
        int nfd = (int)syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER,
                               SECCOMP_FILTER_FLAG_NEW_LISTENER, &pr);
        if (nfd < 0) _exit(4);
        if (send_fd(sv[1], nfd) != 0) _exit(5);
        close(nfd);
        char ack = 0;
        if (read(sv[1], &ack, 1) != 1) _exit(6);
        close(sv[1]);
        execv(argv[2], &argv[2]);
        perror("execv");
        _exit(127);
    }

    close(sv[1]);
    int nfd = recv_fd(sv[0]);
    if (nfd < 0) {
        close(sv[0]);
        int st = 0;
        (void)waitpid(child, &st, 0);
        return 5;
    }
    char ack = 'G';
    if (write(sv[0], &ack, 1) < 0) {}
    close(sv[0]);

    struct seccomp_notif req;
    struct seccomp_notif_resp resp;
    int child_reaped = 0;
    int child_st = 0;
    for (;;) {
        struct pollfd pfd = { .fd = nfd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, 100);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) {
            if (!child_reaped && waitpid(child, &child_st, WNOHANG) == child) {
                child_reaped = 1;
            }
            continue;
        }
        if (!(pfd.revents & POLLIN)) {
            if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) break;
            continue;
        }

        memset(&req, 0, sizeof(req));
        if (ioctl(nfd, SECCOMP_IOCTL_NOTIF_RECV, &req) != 0) {
            if (errno == EINTR || errno == ENOENT) continue;
            break;
        }

        int nr = req.data.nr;
        (void)nr;
        uint64_t pptr = req.data.args[1];
        int dfd = (int)req.data.args[0];
#ifdef SYS_open
        if (nr == SYS_open) { pptr = req.data.args[0]; dfd = AT_FDCWD; }
#endif
#ifdef SYS_stat
        if (nr == SYS_stat) { pptr = req.data.args[0]; dfd = AT_FDCWD; }
#endif
#ifdef SYS_lstat
        if (nr == SYS_lstat) { pptr = req.data.args[0]; dfd = AT_FDCWD; }
#endif
#ifdef SYS_access
        if (nr == SYS_access) { pptr = req.data.args[0]; dfd = AT_FDCWD; }
#endif

        int deny = 0;
        char path[128];
        if (read_remote_path((pid_t)req.pid, pptr, path, sizeof(path)) == 0) {
            if (ioctl(nfd, SECCOMP_IOCTL_NOTIF_ID_VALID, &req.id) != 0) continue;
            if (is_denied_proc_net_path(path)) {
                deny = 1;
            } else if (dfd >= 0 && path[0] != '/' && path[0] != '\0') {
                char fdlnk[64], dirp[128];
                snprintf(fdlnk, sizeof(fdlnk), "/proc/%u/fd/%d", (unsigned)req.pid, dfd);
                ssize_t dl = readlink(fdlnk, dirp, sizeof(dirp) - 1);
                if (dl > 0) {
                    dirp[dl] = '\0';
                    char full[256];
                    snprintf(full, sizeof(full), "%s/%s", dirp, path);
                    if (is_denied_proc_net_path(full)) deny = 1;
                }
            }
        }

        memset(&resp, 0, sizeof(resp));
        resp.id = req.id;
        if (deny) {
            resp.error = -EACCES;
            resp.val = 0;
            resp.flags = 0;
        } else {
            resp.error = 0;
            resp.val = 0;
            resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        }
        (void)ioctl(nfd, SECCOMP_IOCTL_NOTIF_SEND, &resp);
    }

    close(nfd);
    if (!child_reaped) {
        if (waitpid(child, &child_st, 0) == child) child_reaped = 1;
    }
    if (child_reaped) {
        if (WIFEXITED(child_st)) return WEXITSTATUS(child_st);
        if (WIFSIGNALED(child_st)) return 128 + WTERMSIG(child_st);
    }
    return 1;
}

static int is_denied_proc_fd_memfd(pid_t req_pid, const char *path) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    char pid_buf[32];
    if (strncmp(p, "self/", 5) == 0) {
        snprintf(pid_buf, sizeof(pid_buf), "%u", (unsigned)req_pid);
        p += 5;
    } else if (strncmp(p, "thread-self/", 12) == 0) {
        snprintf(pid_buf, sizeof(pid_buf), "%u", (unsigned)req_pid);
        p += 12;
    } else if (*p >= '1' && *p <= '9') {
        const char *st = p;
        while (*p >= '0' && *p <= '9') p++;
        size_t len = (size_t)(p - st);
        if (*p != '/' || len == 0 || len >= sizeof(pid_buf)) return 0;
        memcpy(pid_buf, st, len);
        pid_buf[len] = '\0';
        p++;
    } else {
        return 0;
    }
    if (strncmp(p, "fd/", 3) != 0) return 0;
    p += 3;
    if (*p < '0' || *p > '9') return 0;
    const char *fd_st = p;
    while (*p >= '0' && *p <= '9') p++;
    if (*p != '\0') return 0;
    size_t fd_len = (size_t)(p - fd_st);
    if (fd_len == 0 || fd_len > 10) return 0;

    char proc_fd[64];
    snprintf(proc_fd, sizeof(proc_fd), "/proc/%s/fd/%s", pid_buf, fd_st);
    char target[64];
    ssize_t rl = readlink(proc_fd, target, sizeof(target) - 1);
    if (rl <= 0) return 0;
    target[rl] = '\0';
    return strncmp(target, "/memfd:", 7) == 0;
}

/* Simulates Android SELinux denying open("/proc/.../fd/<memfd>") with -EACCES
 * (appdomain_tmpfs:file { open }) and/or ancient Linux 4.14 lacking F_SEAL_FUTURE_WRITE (-EINVAL). */
static int run_deny_memfd_sim(int deny_proc_fd_memfd, int deny_seal_future_write, char **cmd) {
    if (!deny_proc_fd_memfd) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fcntl, 0, 5),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_F_ADD_SEALS, 0, 3),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, WRAP_F_SEAL_FUTURE_WRITE, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EINVAL),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
        execv(cmd[0], cmd);
        perror("execv");
        return 127;
    }

    int sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
        perror("socketpair");
        return 3;
    }

    pid_t child = fork();
    if (child < 0) {
        perror("fork");
        return 3;
    }
    if (child == 0) {
        close(sv[0]);
        struct sock_filter flt[32];
        size_t n = 0;
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch));
        flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr));
        if (deny_seal_future_write) {
            flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fcntl, 0, 6);
            flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1]));
            flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_F_ADD_SEALS, 0, 2);
            flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2]));
            flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, WRAP_F_SEAL_FUTURE_WRITE, 1, 0);
            flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
            flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EINVAL);
        }
        flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_openat, 0, 1);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF);
#ifdef SYS_open
        flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_open, 0, 1);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF);
#endif
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);

        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) _exit(3);
        struct sock_fprog pr = { .len = (unsigned short)n, .filter = flt };
        int nfd = (int)syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER,
                               SECCOMP_FILTER_FLAG_NEW_LISTENER, &pr);
        if (nfd < 0) _exit(4);
        if (send_fd(sv[1], nfd) != 0) _exit(5);
        close(nfd);
        char ack = 0;
        if (read(sv[1], &ack, 1) != 1) _exit(6);
        close(sv[1]);
        execv(cmd[0], cmd);
        perror("execv");
        _exit(127);
    }

    close(sv[1]);
    int nfd = recv_fd(sv[0]);
    if (nfd < 0) {
        close(sv[0]);
        int st = 0;
        (void)waitpid(child, &st, 0);
        return 5;
    }
    char ack = 'G';
    if (write(sv[0], &ack, 1) < 0) {}
    close(sv[0]);

    struct seccomp_notif req;
    struct seccomp_notif_resp resp;
    int child_reaped = 0;
    int child_st = 0;
    for (;;) {
        struct pollfd pfd = { .fd = nfd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, 100);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) {
            if (!child_reaped && waitpid(child, &child_st, WNOHANG) == child) {
                child_reaped = 1;
            }
            continue;
        }
        if (!(pfd.revents & POLLIN)) {
            if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) break;
            continue;
        }

        memset(&req, 0, sizeof(req));
        if (ioctl(nfd, SECCOMP_IOCTL_NOTIF_RECV, &req) != 0) {
            if (errno == EINTR || errno == ENOENT) continue;
            break;
        }

        int nr = req.data.nr;
        (void)nr;
        uint64_t pptr = req.data.args[1];
        int dfd = (int)req.data.args[0];
#ifdef SYS_open
        if (nr == SYS_open) { pptr = req.data.args[0]; dfd = AT_FDCWD; }
#endif

        int deny = 0;
        char path[256];
        if (read_remote_path((pid_t)req.pid, pptr, path, sizeof(path)) == 0) {
            if (ioctl(nfd, SECCOMP_IOCTL_NOTIF_ID_VALID, &req.id) != 0) continue;
            if (is_denied_proc_fd_memfd((pid_t)req.pid, path)) {
                deny = 1;
            } else if (dfd >= 0 && path[0] != '/' && path[0] != '\0') {
                char fdlnk[64], dirp[128];
                snprintf(fdlnk, sizeof(fdlnk), "/proc/%u/fd/%d", (unsigned)req.pid, dfd);
                ssize_t dl = readlink(fdlnk, dirp, sizeof(dirp) - 1);
                if (dl > 0) {
                    dirp[dl] = '\0';
                    char full[384];
                    snprintf(full, sizeof(full), "%s/%s", dirp, path);
                    if (is_denied_proc_fd_memfd((pid_t)req.pid, full)) deny = 1;
                }
            }
        }

        memset(&resp, 0, sizeof(resp));
        resp.id = req.id;
        if (deny) {
            resp.error = -EACCES;
            resp.val = 0;
            resp.flags = 0;
        } else {
            resp.error = 0;
            resp.val = 0;
            resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        }
        (void)ioctl(nfd, SECCOMP_IOCTL_NOTIF_SEND, &resp);
    }

    close(nfd);
    if (!child_reaped) {
        if (waitpid(child, &child_st, 0) == child) child_reaped = 1;
    }
    if (child_reaped) {
        if (WIFEXITED(child_st)) return WEXITSTATUS(child_st);
        if (WIFSIGNALED(child_st)) return 128 + WTERMSIG(child_st);
    }
    return 1;
}

int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: %s <--proc-mount|--deny-linkat|--deny-tcgets2|--deny-siocgifindex-highfd|--deny-netlink-all|--deny-netlink-getlink32|--trap-robust-list|--android10-seccomp-trap|--deny-statx-enosys|--trap-unknown-nr|--deny-proc-net-tcp|--deny-proc-fd-memfd|--deny-seal-future-write|--android-sandbox|--android-sandbox-vnetns> ...\n",
                argc > 0 ? argv[0] : "wrap_android_eacces");
        return 2;
    }

    int deny_proc_fd_memfd = 0;
    int deny_seal_future_write = 0;
    int argi = 1;
    while (argi < argc) {
        if (strcmp(argv[argi], "--deny-proc-fd-memfd") == 0) {
            deny_proc_fd_memfd = 1;
            argi++;
        } else if (strcmp(argv[argi], "--deny-seal-future-write") == 0) {
            deny_seal_future_write = 1;
            argi++;
        } else {
            break;
        }
    }
    if (deny_proc_fd_memfd || deny_seal_future_write) {
        if (argi >= argc) return 2;
        return run_deny_memfd_sim(deny_proc_fd_memfd, deny_seal_future_write, &argv[argi]);
    }

    if (strcmp(argv[1], "--proc-mount") == 0) {
        return run_proc_mount(argc, argv);
    }
    if (strcmp(argv[1], "--deny-proc-net-tcp") == 0) {
        return run_deny_proc_net_tcp(argc, argv);
    }
    if (strcmp(argv[1], "--android-sandbox") == 0) {
        return run_android_sandbox(argc, argv, 0);
    }
    if (strcmp(argv[1], "--android-sandbox-vnetns") == 0) {
        return run_android_sandbox(argc, argv, 1);
    }

    if (strcmp(argv[1], "--deny-linkat") == 0 ||
        strcmp(argv[1], "--deny-linkat-cfr-enosys") == 0 ||
        strcmp(argv[1], "--deny-linkat-cfr-exdev") == 0 ||
        strcmp(argv[1], "--deny-linkat-cfr-trap") == 0 ||
        strcmp(argv[1], "--deny-linkat-cfr-eio") == 0) {
        uint32_t cfr_action = SECCOMP_RET_ALLOW;
        if (strcmp(argv[1], "--deny-linkat-cfr-enosys") == 0) {
            cfr_action = SECCOMP_RET_ERRNO | ENOSYS;
        } else if (strcmp(argv[1], "--deny-linkat-cfr-exdev") == 0) {
            cfr_action = SECCOMP_RET_ERRNO | EXDEV;
        } else if (strcmp(argv[1], "--deny-linkat-cfr-trap") == 0) {
            cfr_action = SECCOMP_RET_TRAP;
        } else if (strcmp(argv[1], "--deny-linkat-cfr-eio") == 0) {
            cfr_action = SECCOMP_RET_ERRNO | EIO;
        }
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#ifdef SYS_link
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_link, 1, 0),
#endif
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_linkat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_copy_file_range, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, cfr_action),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--deny-tcgets2") == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_ioctl, 0, 6),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_TCGETS2, 3, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_TCSETS2, 2, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_TCSETSW2, 1, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_TCSETSF2, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--deny-siocgifindex-highfd") == 0) {
        /* Denies ioctl(fd >= 50, SIOCGIFINDEX) with EACCES while allowing fd < 50 so janux's
         * temporary AF_INET retry socket succeeds through the real kernel. */
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_ioctl, 0, 5),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_SIOCGIFINDEX, 0, 3),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
            BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 50U, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--deny-netlink-all") == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_bind, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 3, 4),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sendto, 0, 3),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--deny-netlink-getlink32") == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_bind, 0, 2),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 5, 6),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sendto, 0, 5),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12U, 0, 3),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 32U, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--trap-robust-list") == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_set_robust_list, 1, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_get_robust_list, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--android10-seccomp-trap") == 0) {
        /* Simulates Android 10 (API 29, Linux 4.9) parent Zygote seccomp returning SECCOMP_RET_TRAP
         * on statx and Linux 5.x+ optional syscalls (pidfd_open, close_range, etc.). */
        static const uint32_t trapped[] = {
            SYS_statx,
            WRAP_SYS_pidfd_send_signal,
            WRAP_SYS_pidfd_open,
            WRAP_SYS_close_range,
            WRAP_SYS_pidfd_getfd,
            WRAP_SYS_process_madvise,
            WRAP_SYS_epoll_pwait2,
            WRAP_SYS_landlock_create_ruleset,
            WRAP_SYS_landlock_add_rule,
            WRAP_SYS_landlock_restrict_self,
            WRAP_SYS_memfd_secret,
            WRAP_SYS_futex_waitv,
        };
        struct sock_filter flt[32];
        size_t n = 0;
        const size_t cnt = sizeof(trapped) / sizeof(trapped[0]);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch));
        flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr));
        for (size_t i = 0; i < cnt; i++) {
            uint8_t jt = (uint8_t)(cnt - 1 - i);
            uint8_t jf = (i == cnt - 1) ? 1 : 0;
            flt[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, trapped[i], jt, jf);
        }
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
        flt[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        int rc = install_filter(flt, n);
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--deny-statx-enosys") == 0) {
        /* Simulates a Linux < 4.11 kernel (or parent SECCOMP_RET_ERRNO|ENOSYS) lacking statx(2). */
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_statx, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else if (strcmp(argv[1], "--trap-unknown-nr") == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, WRAP_AUDIT_ARCH, 1, 0),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 999U, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        int rc = install_filter(flt, sizeof(flt) / sizeof(flt[0]));
        if (rc != 0) return rc;
    } else {
        fprintf(stderr, "unknown mode: %s\n", argv[1]);
        return 2;
    }

    execv(argv[2], &argv[2]);
    perror("execv");
    return 127;
}
