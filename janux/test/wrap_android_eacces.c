#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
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

#define WRAP_TCGETS2  0x802c542aU
#define WRAP_TCSETS2  0x402c542bU
#define WRAP_TCSETSW2 0x402c542cU
#define WRAP_TCSETSF2 0x402c542dU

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

int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: %s <--proc-mount|--deny-linkat|--deny-tcgets2|--deny-netlink-all|--deny-netlink-getlink32|--trap-robust-list> ...\n",
                argc > 0 ? argv[0] : "wrap_android_eacces");
        return 2;
    }

    if (strcmp(argv[1], "--proc-mount") == 0) {
        return run_proc_mount(argc, argv);
    }

    if (strcmp(argv[1], "--deny-linkat") == 0) {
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
    } else {
        fprintf(stderr, "unknown mode: %s\n", argv[1]);
        return 2;
    }

    execv(argv[2], &argv[2]);
    perror("execv");
    return 127;
}
