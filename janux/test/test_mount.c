#define _GNU_SOURCE
#include "harness.h"

#include <arpa/inet.h>
#include <dirent.h>
#include <ifaddrs.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/seccomp.h>
#include <linux/stat.h>
#include <net/if.h>
#include <netinet/in.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>

#if defined(__x86_64__)
#define TEST_AUDIT_ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define TEST_AUDIT_ARCH AUDIT_ARCH_AARCH64
#else
#error "Unsupported architecture"
#endif

#ifndef CLONE_NEWTIME
#define CLONE_NEWTIME 0x00000080
#endif
#ifndef NLM_F_CAPPED
#define NLM_F_CAPPED 0x100
#endif

#ifndef __NR_mount_setattr
#define __NR_mount_setattr 442
#endif
#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif
#ifndef AT_RECURSIVE
#define AT_RECURSIVE 0x8000
#endif
#ifndef MOUNT_ATTR_RDONLY
#define MOUNT_ATTR_RDONLY 0x00000001ULL
#endif
#ifndef MOUNT_ATTR_NOSUID
#define MOUNT_ATTR_NOSUID 0x00000002ULL
#endif
#ifndef MOUNT_ATTR_NODEV
#define MOUNT_ATTR_NODEV 0x00000004ULL
#endif
#ifndef MOUNT_ATTR_NOEXEC
#define MOUNT_ATTR_NOEXEC 0x00000008ULL
#endif
#ifndef CLONE_NEWCGROUP
#define CLONE_NEWCGROUP 0x02000000
#endif
#ifndef PR_CAPBSET_DROP
#define PR_CAPBSET_DROP 24
#endif

struct test_mount_attr {
    uint64_t attr_set;
    uint64_t attr_clr;
    uint64_t propagation;
    uint64_t userns_fd;
};

struct test_cap_hdr {
    uint32_t version;
    int32_t  pid;
};

struct test_cap_data {
    uint32_t effective;
    uint32_t permitted;
    uint32_t inheritable;
};

static void read_file_str(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    ssize_t n = read(fd, buf, sz - 1);
    close(fd);
    TEST_ASSERT(n >= 0);
    buf[n] = '\0';
}

static void create_file_str(const char *path, const char *s) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    size_t len = strlen(s);
    TEST_ASSERT(write(fd, s, len) == (ssize_t)len);
    close(fd);
}

static int run_post_exec_check(void) {
    char buf[128] = {0};
    read_file_str("/dyn_tmp/marker.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "survives-execve") == 0);
    read_file_str("/dyn_ro/secret.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "ro-data") == 0);
    TEST_ASSERT_ERRNO(open("/dyn_ro/secret.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(unlink("/dyn_ro/secret.txt"), EROFS);
    read_file_str("/dyn_ro/rw_child/ok.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "child-rw") == 0);
    create_file_str("/dyn_ro/rw_child/after_exec.txt", "still-rw");
    return 77;
}

static int run_bwrap_basic_check(void) {
    char buf[256] = {0};
    read_file_str("/etc/os-release", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);

    /* /etc is --ro-bind -> mutating ops must return EROFS */
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/etc/new_file", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(unlink("/etc/os-release"), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/etc/new_dir", 0755), EROFS);
    TEST_ASSERT_ERRNO(access("/etc/os-release", W_OK), EROFS);

    /* /tmp is --tmpfs -> writable */
    create_file_str("/tmp/bw.txt", "tmpfs-ok");
    read_file_str("/tmp/bw.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "tmpfs-ok") == 0);

    /* /dev is --dev -> /dev/null is char device and writable, /dev/stdin symlink works */
    struct stat st;
    TEST_ASSERT(stat("/dev/null", &st) == 0 && S_ISCHR(st.st_mode));
    int nfd = open("/dev/null", O_WRONLY);
    TEST_ASSERT(nfd >= 0 && write(nfd, "x", 1) == 1);
    close(nfd);
    TEST_ASSERT(lstat("/dev/stdin", &st) == 0 && S_ISLNK(st.st_mode));

    /* /proc is --proc -> /proc/self/stat readable */
    int pfd = open("/proc/self/stat", O_RDONLY);
    TEST_ASSERT(pfd >= 0);
    close(pfd);

    /* /lib64 symlink exists */
    TEST_ASSERT(lstat("/lib64", &st) == 0 && S_ISLNK(st.st_mode));

    printf("BWRAP_BASIC_OK\n");
    return 0;
}

static int run_bwrap_fhs_check(void) {
    char buf[256] = {0};

    /* Verify /nix/store/ro-pkg/etc/ld.so.conf resolves through tmpfs + symlink to /etc/ld.so.conf */
    read_file_str("/nix/store/ro-pkg/etc/ld.so.conf", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "/usr/lib") != NULL);

    /* Verify /nix/store/ro-pkg/etc/rpc single-file --ro-bind inside tmpfs */
    read_file_str("/nix/store/ro-pkg/etc/rpc", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "portmapper") != NULL);

    /* Verify --remount-ro /nix/store/ro-pkg/etc enforces EROFS */
    TEST_ASSERT_ERRNO(open("/nix/store/ro-pkg/etc/blocked", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(unlink("/nix/store/ro-pkg/etc/ld.so.conf"), EROFS);
    TEST_ASSERT_ERRNO(open("/nix/store/ro-pkg/etc/rpc", O_WRONLY), EROFS);

    /* Verify /etc is writable tmpfs while --ro-bind /etc/os-release inside it is RO */
    create_file_str("/etc/ld.so.cache", "cache-bytes");
    read_file_str("/nix/store/ro-pkg/etc/ld.so.cache", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "cache-bytes") == 0);
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_WRONLY), EROFS);

    /* Verify /dev/null works via --dev-bind /dev /dev */
    int nfd = open("/dev/null", O_WRONLY);
    TEST_ASSERT(nfd >= 0 && write(nfd, "z", 1) == 1);
    close(nfd);

    /* Verify sibling /nix/store/ro-pkg2 (without child mounts) still resolves & caches cleanly */
    read_file_str("/nix/store/ro-pkg2/share/ok2.txt", buf, sizeof(buf));
    TEST_ASSERT(strncmp(buf, "ok2", 3) == 0);
    TEST_ASSERT(access("/nix/store/ro-pkg2/share/ok2.txt", F_OK) == 0);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg2/share/no_such.txt", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg2/share/no_such.txt", F_OK), ENOENT);

    printf("BWRAP_FHS_OK\n");
    return 0;
}

static int run_bwrap_jail_check(void) {
    /* Running inside bwrap --tmpfs /etc --tmpfs /tmp: /etc must be empty tmpfs, NOT host or outer rootfs /etc */
    struct stat st;
    struct statx stx;
    TEST_ASSERT_ERRNO(stat("/etc/os-release", &st), ENOENT);
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_RDONLY), ENOENT);

    /* Adversarial symlink escape attempts: mid-path, leaf, and deep component-4 */
    TEST_ASSERT(symlink("/etc", "/tmp/esc_dir") == 0);
    TEST_ASSERT(symlink("/etc/os-release", "/tmp/esc_file") == 0);
    TEST_ASSERT(mkdir("/tmp/j1", 0755) == 0);
    TEST_ASSERT(mkdir("/tmp/j1/j2", 0755) == 0);
    TEST_ASSERT(mkdir("/tmp/j1/j2/j3", 0755) == 0);
    TEST_ASSERT(symlink("/etc", "/tmp/j1/j2/j3/esc") == 0);

    TEST_ASSERT_ERRNO(stat("/tmp/esc_dir/os-release", &st), ENOENT);
    TEST_ASSERT_ERRNO(access("/tmp/esc_dir/os-release", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(open("/tmp/esc_dir/os-release", O_RDONLY), ENOENT);
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, "/tmp/esc_dir/os-release", 0, STATX_BASIC_STATS, &stx) == -1 &&
                errno == ENOENT);

    TEST_ASSERT_ERRNO(stat("/tmp/esc_file", &st), ENOENT);
    TEST_ASSERT_ERRNO(access("/tmp/esc_file", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(open("/tmp/esc_file", O_RDONLY), ENOENT);

    TEST_ASSERT_ERRNO(stat("/tmp/j1/j2/j3/esc/os-release", &st), ENOENT);
    TEST_ASSERT_ERRNO(open("/tmp/j1/j2/j3/esc/os-release", O_RDONLY), ENOENT);

    /* Confirm the symlinks DO resolve into bwrap's own tmpfs /etc */
    create_file_str("/etc/inside.txt", "jailed-tmpfs");
    char buf[64] = {0};
    read_file_str("/tmp/esc_dir/inside.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "jailed-tmpfs") == 0);
    read_file_str("/tmp/j1/j2/j3/esc/inside.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "jailed-tmpfs") == 0);

    printf("BWRAP_JAIL_OK\n");
    return 0;
}

static int run_vinput_dyn_check(void) {
    /* Verify vinput /dev/input and selective /sys/dev/char survive --dev-bind /dev /dev --ro-bind /sys /sys */
    struct stat st;
    TEST_ASSERT(stat("/dev/input/event0", &st) == 0 && S_ISCHR(st.st_mode));
    TEST_ASSERT(lstat("/sys/dev/char/13:64", &st) == 0 && S_ISLNK(st.st_mode));
    char target[256] = {0};
    ssize_t n = readlink("/sys/dev/char/13:64", target, sizeof(target) - 1);
    TEST_ASSERT(n > 0 && strstr(target, "event0") != NULL);
    /* Non-gamepad /sys/dev/char/1:3 (mem/null) must fall through to host /sys */
    TEST_ASSERT(stat("/sys/dev/char/1:3", &st) == 0);
    /* /sys was --ro-bind -> EROFS on mutation */
    TEST_ASSERT_ERRNO(mkdir("/sys/nope", 0755), EROFS);
    printf("VINPUT_DYN_OK\n");
    return 0;
}

static void test_userns_and_caps(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS | CLONE_NEWUTS | CLONE_NEWIPC | CLONE_NEWCGROUP) == 0);

        /* uid_map / gid_map / setgroups via absolute path and via proc dirfd */
        write_file_str("/proc/self/setgroups", "deny\n");
        write_file_str("/proc/self/uid_map", "0 1000 1\n");
        write_file_str("/proc/self/gid_map", "0 1000 1\n");

        int pfd = open("/proc", O_RDONLY | O_PATH);
        TEST_ASSERT(pfd >= 0);
        int sfd = openat(pfd, "self", O_RDONLY | O_PATH);
        TEST_ASSERT(sfd >= 0);
        int ufd = openat(sfd, "uid_map", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(ufd >= 0 && write(ufd, "0 1000 1\n", 9) == 9);
        close(ufd);
        close(sfd);
        close(pfd);

        /* PR_CAPBSET_DROP & capset inside virtual userns */
        TEST_ASSERT(prctl(PR_CAPBSET_DROP, 0, 0, 0, 0) == 0);
        TEST_ASSERT(prctl(PR_CAPBSET_DROP, 21, 0, 0, 0) == 0);
        TEST_ASSERT_ERRNO(prctl(PR_CAPBSET_DROP, 999, 0, 0, 0), EINVAL);

        struct test_cap_hdr hdr = { .version = 0x20080522U, .pid = 0 };
        struct test_cap_data dat[2] = { {0, 0, 0}, {0, 0, 0} };
        TEST_ASSERT(syscall(SYS_capset, &hdr, dat) == 0);

        /* sethostname inside CLONE_NEWUTS */
        TEST_ASSERT(sethostname("janux-uts", 9) == 0);

        /* Virtual CLONE_NEWNET succeeds in unshare() and clone() */
        TEST_ASSERT(unshare(CLONE_NEWNET) == 0);
        pid_t net_c = (pid_t)syscall(SYS_clone, CLONE_NEWNET | SIGCHLD, 0, NULL, NULL, 0);
        if (net_c == 0) _exit(0);
        int nst = 0;
        TEST_ASSERT(net_c > 0 && waitpid(net_c, &nst, 0) == net_c && WIFEXITED(nst) && WEXITSTATUS(nst) == 0);

        /* Honest rejection of CLONE_NEWTIME, invalid overlay options, and unsupported kernel filesystems */
        TEST_ASSERT_ERRNO(unshare(CLONE_NEWTIME), EPERM);
        TEST_ASSERT_ERRNO(mount("none", "/tmp", "overlay", 0, NULL), EINVAL);
        TEST_ASSERT_ERRNO(mount("/dev/null", "/tmp", "ext4", 0, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount("none", "/tmp", "fuse", 0, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount("/dev/null", "/tmp", "squashfs", 0, NULL), EPERM);

        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static void test_binds_tmpfs_ro_and_rec(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);

        /* tmpfs with mode= */
        TEST_ASSERT(mkdir("/tmp/m_tmp1", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/m_tmp1", "tmpfs", MS_NOSUID | MS_NODEV, "size=16m,mode=1777") == 0);
        struct stat st;
        TEST_ASSERT(stat("/tmp/m_tmp1", &st) == 0 && (st.st_mode & 07777) == 01777);

        /* Directory bind + child mount + MS_BIND|MS_REC cloning */
        TEST_ASSERT(mkdir("/tmp/m_tmp1/src", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/m_tmp1/src/child", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/m_tmp1/child_backing", 0755) == 0);
        create_file_str("/tmp/m_tmp1/src/root.txt", "root-val");
        create_file_str("/tmp/m_tmp1/child_backing/sub.txt", "child-val");
        TEST_ASSERT(mount("/tmp/m_tmp1/child_backing", "/tmp/m_tmp1/src/child", NULL, MS_BIND, NULL) == 0);

        TEST_ASSERT(mkdir("/tmp/m_tmp1/dst_rec", 0755) == 0);
        TEST_ASSERT(mount("/tmp/m_tmp1/src", "/tmp/m_tmp1/dst_rec", NULL, MS_BIND | MS_REC, NULL) == 0);
        char buf[64] = {0};
        read_file_str("/tmp/m_tmp1/dst_rec/root.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "root-val") == 0);
        read_file_str("/tmp/m_tmp1/dst_rec/child/sub.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "child-val") == 0);

        /* Single-file bind mount */
        create_file_str("/tmp/m_tmp1/file_src.txt", "single-file-content");
        create_file_str("/tmp/m_tmp1/file_dst.txt", "placeholder");
        TEST_ASSERT(mount("/tmp/m_tmp1/file_src.txt", "/tmp/m_tmp1/file_dst.txt", NULL, MS_BIND, NULL) == 0);
        read_file_str("/tmp/m_tmp1/file_dst.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "single-file-content") == 0);

        /* mount_setattr(MOUNT_ATTR_RDONLY) + writable child mount inside RO parent */
        int dfd = open("/tmp/m_tmp1/dst_rec", O_RDONLY | O_PATH | O_CLOEXEC);
        TEST_ASSERT(dfd >= 0);
        struct test_mount_attr attr = { .attr_set = MOUNT_ATTR_RDONLY, .attr_clr = 0, .propagation = 0, .userns_fd = 0 };
        /* Non-recursive: makes dst_rec RO while keeping dst_rec/child RW! */
        TEST_ASSERT(syscall(__NR_mount_setattr, dfd, "", AT_EMPTY_PATH, &attr, sizeof(attr)) == 0);
        close(dfd);

        TEST_ASSERT_ERRNO(open("/tmp/m_tmp1/dst_rec/root.txt", O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/m_tmp1/dst_rec/new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(creat("/tmp/m_tmp1/dst_rec/c.txt", 0644), EROFS);
        TEST_ASSERT_ERRNO(unlink("/tmp/m_tmp1/dst_rec/root.txt"), EROFS);
        TEST_ASSERT_ERRNO(mkdir("/tmp/m_tmp1/dst_rec/newdir", 0755), EROFS);
        /* Existing dir under RO mount must return EEXIST (needed by bwrap mounting tmpfs inside --ro-bind) */
        TEST_ASSERT_ERRNO(mkdir("/tmp/m_tmp1/dst_rec/child", 0755), EEXIST);
        TEST_ASSERT_ERRNO(symlink("/etc", "/tmp/m_tmp1/dst_rec/sym"), EROFS);
        TEST_ASSERT_ERRNO(link("/tmp/m_tmp1/dst_rec/root.txt", "/tmp/m_tmp1/dst_rec/lnk"), EROFS);
        TEST_ASSERT_ERRNO(rename("/tmp/m_tmp1/dst_rec/root.txt", "/tmp/m_tmp1/moved"), EROFS);
        TEST_ASSERT_ERRNO(chmod("/tmp/m_tmp1/dst_rec/root.txt", 0600), EROFS);
        TEST_ASSERT_ERRNO(truncate("/tmp/m_tmp1/dst_rec/root.txt", 0), EROFS);
        TEST_ASSERT_ERRNO(access("/tmp/m_tmp1/dst_rec/root.txt", W_OK), EROFS);

        /* Writable child inside RO parent must succeed */
        create_file_str("/tmp/m_tmp1/dst_rec/child/w.txt", "rw-ok");
        read_file_str("/tmp/m_tmp1/dst_rec/child/w.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "rw-ok") == 0);

        /* Now recursive mount_setattr makes dst_rec/child RO too */
        dfd = open("/tmp/m_tmp1/dst_rec", O_RDONLY | O_PATH | O_CLOEXEC);
        TEST_ASSERT(dfd >= 0);
        TEST_ASSERT(syscall(__NR_mount_setattr, dfd, "", AT_EMPTY_PATH | AT_RECURSIVE, &attr, sizeof(attr)) == 0);
        close(dfd);
        TEST_ASSERT_ERRNO(open("/tmp/m_tmp1/dst_rec/child/w.txt", O_WRONLY), EROFS);

        /* MS_REMOUNT | MS_BIND | MS_RDONLY on file_dst.txt */
        TEST_ASSERT(mount(NULL, "/tmp/m_tmp1/file_dst.txt", NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL) == 0);
        TEST_ASSERT_ERRNO(open("/tmp/m_tmp1/file_dst.txt", O_WRONLY), EROFS);

        /* Synthetic /proc/self/mountinfo reflects dynamic mounts and ro flag */
        char mi[4096] = {0};
        read_file_str("/proc/self/mountinfo", mi, sizeof(mi));
        TEST_ASSERT(strstr(mi, " /tmp/m_tmp1 ") != NULL);
        TEST_ASSERT(strstr(mi, " /tmp/m_tmp1/dst_rec ro") != NULL);

        /* DMNT_NOEXEC enforcement on MS_BIND|MS_NOEXEC, execveat(AT_EMPTY_PATH), #! interpreter, MS_REMOUNT, mount_setattr */
        TEST_ASSERT(mkdir("/tmp/m_tmp1/nx_src", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/m_tmp1/nx_mnt", 0755) == 0);
        {
            int bsrc = open("/bin/test_mount", O_RDONLY);
            int bdst = open("/tmp/m_tmp1/nx_src/bin_nx", O_CREAT | O_WRONLY | O_TRUNC, 0755);
            TEST_ASSERT(bsrc >= 0 && bdst >= 0);
            char xbuf[8192];
            ssize_t xnr;
            while ((xnr = read(bsrc, xbuf, sizeof(xbuf))) > 0) {
                ssize_t xoff = 0;
                while (xoff < xnr) {
                    ssize_t xnw = write(bdst, xbuf + xoff, (size_t)(xnr - xoff));
                    TEST_ASSERT(xnw > 0);
                    xoff += xnw;
                }
            }
            TEST_ASSERT(xnr == 0);
            close(bsrc);
            close(bdst);
        }
        TEST_ASSERT(mount("/tmp/m_tmp1/nx_src", "/tmp/m_tmp1/nx_mnt", NULL, MS_BIND | MS_NOEXEC, NULL) == 0);
        {
            char *nxa[] = { "/tmp/m_tmp1/nx_mnt/bin_nx", "--ovl-exec-check", "/tmp/m_tmp1/nx_mnt/bin_nx", NULL };
            TEST_ASSERT_ERRNO(execv("/tmp/m_tmp1/nx_mnt/bin_nx", nxa), EACCES);
            int nxfd = open("/tmp/m_tmp1/nx_mnt/bin_nx", O_RDONLY);
            TEST_ASSERT(nxfd >= 0);
            TEST_ASSERT_ERRNO(syscall(SYS_execveat, nxfd, "", nxa, environ, AT_EMPTY_PATH), EACCES);
            close(nxfd);

            /* #! script on exec mount pointing to interpreter on noexec mount -> EACCES */
            int scfd = open("/tmp/m_tmp1/call_nx_interp.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
            TEST_ASSERT(scfd >= 0);
            const char *nxsc = "#!/tmp/m_tmp1/nx_mnt/bin_nx --ovl-exec-check\n";
            TEST_ASSERT(write(scfd, nxsc, strlen(nxsc)) == (ssize_t)strlen(nxsc));
            close(scfd);
            char *sca[] = { "/tmp/m_tmp1/call_nx_interp.sh", NULL };
            TEST_ASSERT_ERRNO(execv("/tmp/m_tmp1/call_nx_interp.sh", sca), EACCES);

            /* Remount clearing MS_NOEXEC allows execve to succeed */
            TEST_ASSERT(mount(NULL, "/tmp/m_tmp1/nx_mnt", NULL, MS_REMOUNT | MS_BIND, NULL) == 0);
            pid_t nxp = fork();
            if (nxp == 0) {
                execv("/tmp/m_tmp1/nx_mnt/bin_nx", nxa);
                _exit(127);
            }
            int nxst = 0;
            TEST_ASSERT(nxp > 0 && waitpid(nxp, &nxst, 0) == nxp && WIFEXITED(nxst) && WEXITSTATUS(nxst) == 0);

            /* Re-applying MOUNT_ATTR_NOEXEC via mount_setattr blocks execve with EACCES again */
            int nxdfd = open("/tmp/m_tmp1/nx_mnt", O_RDONLY | O_PATH | O_CLOEXEC);
            TEST_ASSERT(nxdfd >= 0);
            struct test_mount_attr nx_attr = { .attr_set = MOUNT_ATTR_NOEXEC, .attr_clr = 0, .propagation = 0, .userns_fd = 0 };
            TEST_ASSERT(syscall(__NR_mount_setattr, nxdfd, "", AT_EMPTY_PATH, &nx_attr, sizeof(nx_attr)) == 0);
            close(nxdfd);
            TEST_ASSERT_ERRNO(execv("/tmp/m_tmp1/nx_mnt/bin_nx", nxa), EACCES);
            TEST_ASSERT(umount2("/tmp/m_tmp1/nx_mnt", 0) == 0);
        }

        /* Non-detach umount2 must fail EBUSY when child mount exists; MNT_DETACH succeeds */
        TEST_ASSERT_ERRNO(umount2("/tmp/m_tmp1/dst_rec", 0), EBUSY);
        TEST_ASSERT(umount2("/tmp/m_tmp1/dst_rec", MNT_DETACH) == 0);
        TEST_ASSERT(umount2("/tmp/m_tmp1/file_dst.txt", 0) == 0);
        /* After unmount, original placeholder file is visible again */
        read_file_str("/tmp/m_tmp1/file_dst.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "placeholder") == 0);

        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    /* Parent must NOT see child's dynamic mounts (fork CoW isolation) */
    TEST_ASSERT_ERRNO(open("/tmp/m_tmp1/src/root.txt", O_RDONLY), ENOENT);
}

static void test_two_stage_pivot_and_exec(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mount(NULL, "/", NULL, MS_REC | MS_SILENT | MS_SLAVE, NULL) == 0);
        TEST_ASSERT(mount("tmpfs", "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755") == 0);
        TEST_ASSERT(chdir("/tmp") == 0);
        TEST_ASSERT(mkdir("newroot", 0755) == 0);
        TEST_ASSERT(mount("newroot", "newroot", NULL, MS_BIND | MS_REC, NULL) == 0);
        TEST_ASSERT(mkdir("oldroot", 0755) == 0);

        /* Stage 1 pivot_root("/tmp", "oldroot") */
        TEST_ASSERT(syscall(SYS_pivot_root, "/tmp", "oldroot") == 0);
        TEST_ASSERT(chdir("/") == 0);

        /* Verify /oldroot has original rootfs + /proc */
        TEST_ASSERT(mkdir("proc", 0755) == 0);
        TEST_ASSERT(mount("oldroot/proc", "proc", NULL, MS_BIND | MS_REC, NULL) == 0);

        /* Bind /usr, /bin, /lib64, /etc into /newroot */
        TEST_ASSERT(mkdir("/newroot/usr", 0755) == 0);
        TEST_ASSERT(mount("/oldroot/usr", "/newroot/usr", NULL, MS_BIND | MS_REC, NULL) == 0);
        TEST_ASSERT(symlink("/usr/bin", "/newroot/bin") == 0);
        TEST_ASSERT(symlink("/usr/lib", "/newroot/lib64") == 0);
        TEST_ASSERT(mkdir("/newroot/etc", 0755) == 0);
        TEST_ASSERT(mount("/oldroot/etc", "/newroot/etc", NULL, MS_BIND | MS_REC, NULL) == 0);

        /* Create dynamic RW tmpfs + RO dir + RW child inside RO dir for post-exec check */
        TEST_ASSERT(mkdir("/newroot/dyn_tmp", 0755) == 0);
        TEST_ASSERT(mount("tmpfs", "/newroot/dyn_tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755") == 0);
        create_file_str("/newroot/dyn_tmp/marker.txt", "survives-execve");

        TEST_ASSERT(mkdir("/newroot/dyn_ro", 0755) == 0);
        TEST_ASSERT(mount("tmpfs", "/newroot/dyn_ro", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/newroot/dyn_ro/secret.txt", "ro-data");
        TEST_ASSERT(mkdir("/newroot/dyn_ro/rw_child", 0755) == 0);
        TEST_ASSERT(mount("tmpfs", "/newroot/dyn_ro/rw_child", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/newroot/dyn_ro/rw_child/ok.txt", "child-rw");
        int rofd = open("/newroot/dyn_ro", O_RDONLY | O_PATH | O_CLOEXEC);
        TEST_ASSERT(rofd >= 0);
        struct test_mount_attr attr = { .attr_set = MOUNT_ATTR_RDONLY, .attr_clr = 0, .propagation = 0, .userns_fd = 0 };
        TEST_ASSERT(syscall(__NR_mount_setattr, rofd, "", AT_EMPTY_PATH, &attr, sizeof(attr)) == 0);
        close(rofd);

        /* Detach oldroot + Stage 2 pivot_root(".", ".") + fchdir + umount2(".", MNT_DETACH) */
        TEST_ASSERT(mount("oldroot", "oldroot", NULL, MS_REC | MS_PRIVATE, NULL) == 0);
        TEST_ASSERT(umount2("oldroot", MNT_DETACH) == 0);
        int old_root_fd = open("/", O_RDONLY | O_DIRECTORY);
        TEST_ASSERT(old_root_fd >= 0);
        TEST_ASSERT(chdir("/newroot") == 0);
        TEST_ASSERT(syscall(SYS_pivot_root, ".", ".") == 0);
        TEST_ASSERT(fchdir(old_root_fd) == 0);
        TEST_ASSERT(umount2(".", MNT_DETACH) == 0);
        close(old_root_fd);
        TEST_ASSERT(chdir("/") == 0);

        /* Verify /oldroot is gone and new / works */
        char cwd[128] = {0};
        TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, "/") == 0);
        TEST_ASSERT_ERRNO(open("/oldroot/etc/os-release", O_RDONLY), ENOENT);

        /* execve must preserve dynamic mount table */
        char *ea[] = { "/bin/test_mount", "--post-exec", NULL };
        execv("/bin/test_mount", ea);
        _exit(127);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 77);
}

static void test_nix_cache_invalidation_on_submount(void) {
    /* Prime NC_IMMUT_ROOT for /nix/store/ro-pkg BEFORE entering dynamic mount mode */
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);

    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        /* Mount tmpfs inside already-cached /nix/store/ro-pkg/share/empty (simulating ${glibc}/etc) */
        TEST_ASSERT(mount("tmpfs", "/nix/store/ro-pkg/share/empty", "tmpfs", 0, "mode=0755") == 0);
        TEST_ASSERT(symlink("/etc/os-release", "/nix/store/ro-pkg/share/empty/ld.so.conf") == 0);
        TEST_ASSERT(mount(NULL, "/nix/store/ro-pkg/share/empty", NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL) == 0);

        char buf[256] = {0};
        read_file_str("/nix/store/ro-pkg/share/empty/ld.so.conf", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
        TEST_ASSERT_ERRNO(open("/nix/store/ro-pkg/share/empty/fail", O_WRONLY | O_CREAT, 0644), EROFS);
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static void test_chroot_dynamic_compat(void) {
    /* Static chroot("/") compatibility before entering dynamic mount mode */
    if (geteuid() == 0) {
        TEST_ASSERT(chroot("/") == 0);
    }

    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/ch_root", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/ch_root", "tmpfs", 0, "mode=0755") == 0);
        TEST_ASSERT(mkdir("/tmp/ch_root/etc", 0755) == 0);
        TEST_ASSERT(mount("/etc", "/tmp/ch_root/etc", NULL, MS_BIND, NULL) == 0);
        if (geteuid() == 0) {
            TEST_ASSERT(chroot("/tmp/ch_root") == 0);
            TEST_ASSERT(chdir("/") == 0);
            char buf[256] = {0};
            read_file_str("/etc/os-release", buf, sizeof(buf));
            TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
            TEST_ASSERT(chroot("/") == 0);
        } else {
            TEST_ASSERT_ERRNO(chroot("/tmp/ch_root"), EPERM);
        }
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static void test_stacked_gc_and_reap(void) {
    /* 1. Stacked mounts on identical guest path (newest wins; umount2 pops only top) + 300-cycle arena GC */
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/stack_pt", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/stack_pt", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/tmp/stack_pt/layer", "layer-A");
        TEST_ASSERT(mount("tmpfs", "/tmp/stack_pt", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/tmp/stack_pt/layer", "layer-B");

        char buf[32] = {0};
        read_file_str("/tmp/stack_pt/layer", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "layer-B") == 0);

        TEST_ASSERT(umount2("/tmp/stack_pt", 0) == 0);
        read_file_str("/tmp/stack_pt/layer", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "layer-A") == 0);

        TEST_ASSERT(umount2("/tmp/stack_pt", 0) == 0);

        /* 300 mount/umount cycles verify arena GC prevents ENOSPC */
        TEST_ASSERT(mkdir("/tmp/gc_src", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mkdir("/tmp/gc_dst", 0755) == 0 || errno == EEXIST);
        for (int i = 0; i < 300; i++) {
            TEST_ASSERT(mount("/tmp/gc_src", "/tmp/gc_dst", NULL, MS_BIND, NULL) == 0);
            TEST_ASSERT(umount2("/tmp/gc_dst", 0) == 0);
        }
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 2. Stale-PID tmpfs backing directory reaping */
    pid_t dead_pid = fork();
    if (dead_pid == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/reap_pt", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/reap_pt", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/tmp/reap_pt/stale.txt", "bye");
        _exit(0);
    }
    TEST_ASSERT(dead_pid > 0 && waitpid(dead_pid, &st, 0) == dead_pid && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    char dead_dir[128];
    snprintf(dead_dir, sizeof(dead_dir), "/dev/shm/.sysv/mnt/%d-1", (int)dead_pid);
    struct stat dst;
    int had_dir = (stat(dead_dir, &dst) == 0);

    pid_t reaper = fork();
    if (reaper == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/reap_pt", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/reap_pt", "tmpfs", 0, "mode=0755") == 0);
        _exit(0);
    }
    TEST_ASSERT(reaper > 0 && waitpid(reaper, &st, 0) == reaper && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    if (had_dir) {
        TEST_ASSERT_ERRNO(stat(dead_dir, &dst), ENOENT);
    }
}

static void test_overflow_id_fallback(void) {
    char ubuf[32] = {0}, gbuf[32] = {0};
    read_file_str("/proc/sys/kernel/overflowuid", ubuf, sizeof(ubuf));
    read_file_str("/proc/sys/kernel/overflowgid", gbuf, sizeof(gbuf));
    TEST_ASSERT(atoi(ubuf) == 65534 && atoi(gbuf) == 65534);
}

/* Red-team Test A: RP_DEFER_LEAF + DMNT_RDONLY symlink crossings, O_CREAT|O_EXCL precedence, RO char dev */
static void test_ro_symlinks_and_excl(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/rt_ro", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mkdir("/tmp/rt_rw", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/rt_ro", "tmpfs", 0, "mode=0755") == 0);
        TEST_ASSERT(mount("tmpfs", "/tmp/rt_rw", "tmpfs", 0, "mode=0755") == 0);

        create_file_str("/tmp/rt_ro/reg.txt", "ro-orig");
        create_file_str("/tmp/rt_rw/target.txt", "rw-orig");
        TEST_ASSERT(symlink("/tmp/rt_rw/target.txt", "/tmp/rt_ro/link_to_rw") == 0);
        TEST_ASSERT(symlink("/tmp/rt_rw/created_via_ro.txt", "/tmp/rt_ro/link_to_rw_new") == 0);
        TEST_ASSERT(symlink("/tmp/rt_ro/does_not_exist", "/tmp/rt_ro/dangle_ro") == 0);
        TEST_ASSERT(symlink("/tmp/rt_ro/reg.txt", "/tmp/rt_rw/link_to_ro") == 0);
        TEST_ASSERT(symlink("/tmp/rt_ro/blocked_new.txt", "/tmp/rt_rw/link_to_ro_new") == 0);

        /* Single-file bind /dev/null inside /tmp/rt_ro before remounting RO */
        create_file_str("/tmp/rt_ro/devnull", "");
        TEST_ASSERT(mount("/dev/null", "/tmp/rt_ro/devnull", NULL, MS_BIND, NULL) == 0);

        /* Remount /tmp/rt_ro (and its child /tmp/rt_ro/devnull) read-only */
        int rofd = open("/tmp/rt_ro", O_RDONLY | O_PATH | O_CLOEXEC);
        TEST_ASSERT(rofd >= 0);
        struct test_mount_attr attr = { .attr_set = MOUNT_ATTR_RDONLY, .attr_clr = 0, .propagation = 0, .userns_fd = 0 };
        TEST_ASSERT(syscall(__NR_mount_setattr, rofd, "", AT_EMPTY_PATH | AT_RECURSIVE, &attr, sizeof(attr)) == 0);
        close(rofd);

        /* 1. Symlink on RO mount -> RW target MUST be writable! */
        int fd = open("/tmp/rt_ro/link_to_rw", O_WRONLY | O_TRUNC);
        TEST_ASSERT(fd >= 0 && write(fd, "updated-ok", 10) == 10);
        close(fd);
        char buf[64] = {0};
        read_file_str("/tmp/rt_rw/target.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "updated-ok") == 0);
        TEST_ASSERT(access("/tmp/rt_ro/link_to_rw", W_OK) == 0);

        /* 2. Dangling symlink on RO mount -> RW target with O_CREAT MUST create target on RW mount! */
        fd = open("/tmp/rt_ro/link_to_rw_new", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        TEST_ASSERT(fd >= 0 && write(fd, "created-ok", 10) == 10);
        close(fd);
        read_file_str("/tmp/rt_rw/created_via_ro.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "created-ok") == 0);

        /* 3. Symlink on RW mount -> RO target MUST fail with EROFS! */
        TEST_ASSERT_ERRNO(open("/tmp/rt_rw/link_to_ro", O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/rt_rw/link_to_ro_new", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(access("/tmp/rt_rw/link_to_ro", W_OK), EROFS);

        /* 4. O_CREAT|O_EXCL precedence on RO mount: existing file/dangling symlink -> EEXIST, missing -> EROFS */
        TEST_ASSERT_ERRNO(open("/tmp/rt_ro/reg.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        TEST_ASSERT_ERRNO(open("/tmp/rt_ro/dangle_ro", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        TEST_ASSERT_ERRNO(open("/tmp/rt_ro/brand_new.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EROFS);

        /* 5. O_RDONLY|O_CREAT on existing RO file succeeds; O_RDONLY|O_TRUNC and missing O_CREAT fail EROFS */
        fd = open("/tmp/rt_ro/reg.txt", O_RDONLY | O_CREAT, 0644);
        TEST_ASSERT(fd >= 0);
        close(fd);
        TEST_ASSERT_ERRNO(open("/tmp/rt_ro/reg.txt", O_RDONLY | O_TRUNC), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/rt_ro/brand_new.txt", O_RDONLY | O_CREAT, 0644), EROFS);

        /* 6. Char device (/dev/null) on RO mount allows open(O_WRONLY) and access(W_OK) */
        fd = open("/tmp/rt_ro/devnull", O_WRONLY);
        TEST_ASSERT(fd >= 0 && write(fd, "x", 1) == 1);
        close(fd);
        TEST_ASSERT(access("/tmp/rt_ro/devnull", W_OK) == 0);

        /* 7. Regression for dmnt_strip_prefix OOB read on DMNT_FILE with long host path vs short host cwd */
        TEST_ASSERT(mkdir("/tmp/rt_rw/longdir_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", 0755) == 0);
        create_file_str("/tmp/rt_rw/longdir_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/long_bind_file.txt", "hi");
        create_file_str("/tmp/rt_rw/short_target", "");
        TEST_ASSERT(mount("/tmp/rt_rw/longdir_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/long_bind_file.txt",
                          "/tmp/rt_rw/short_target", NULL, MS_BIND, NULL) == 0);
        TEST_ASSERT(chdir("/") == 0);
        char cwd[128] = {0};
        TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, "/") == 0);

        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

/* Red-team Test B & C: Layer 3 dir_cache isolation in dynamic child + cross-boundary invalidation to static parent */
static void test_dir_cache_dyn_isolation(void) {
    struct stat st;
    struct statx stx;
    char buf[256] = {0};

    /* Prime Layer 3 dir_cache in parent on /etc/os-release and deep /usr/share/d1/d2/d3/d4/deep.txt */
    for (int i = 0; i < 3; i++) {
        TEST_ASSERT(stat("/etc/os-release", &st) == 0);
        TEST_ASSERT(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st) == 0);
        read_file_str("/etc/os-release", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
    }

    /* Fork child -> unshare + tmpfs over /etc and deep dir -> must NOT see parent's cached rootfs files */
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mount("tmpfs", "/etc", "tmpfs", 0, "mode=0755") == 0);
        TEST_ASSERT(mount("tmpfs", "/usr/share/d1/d2/d3/d4", "tmpfs", 0, "mode=0755") == 0);

        TEST_ASSERT_ERRNO(stat("/etc/os-release", &st), ENOENT);
        TEST_ASSERT_ERRNO(access("/etc/os-release", F_OK), ENOENT);
        TEST_ASSERT_ERRNO(open("/etc/os-release", O_RDONLY), ENOENT);
        TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, "/etc/os-release", 0, STATX_BASIC_STATS, &stx) == -1 &&
                    errno == ENOENT);

        TEST_ASSERT_ERRNO(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st), ENOENT);
        TEST_ASSERT_ERRNO(access("/usr/share/d1/d2/d3/d4/deep.txt", F_OK), ENOENT);
        TEST_ASSERT_ERRNO(open("/usr/share/d1/d2/d3/d4/deep.txt", O_RDONLY), ENOENT);

        create_file_str("/etc/child_only.txt", "child-tmpfs");
        read_file_str("/etc/child_only.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "child-tmpfs") == 0);
        _exit(0);
    }
    int st_w = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st_w, 0) == p && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    /* Parent must still see original /etc/os-release and deep.txt, and NOT child_only.txt */
    read_file_str("/etc/os-release", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
    read_file_str("/usr/share/d1/d2/d3/d4/deep.txt", buf, sizeof(buf));
    TEST_ASSERT(strncmp(buf, "deep-ok", 7) == 0);
    TEST_ASSERT_ERRNO(stat("/etc/child_only.txt", &st), ENOENT);

    /* Cross-boundary invalidation: static parent warms dir_cache on /tmp/dyn_inv_dir,
     * dynamic-mode child replaces it with symlink -> /etc, static parent must stay jailed! */
    (void)unlink("/tmp/dyn_inv_dir");
    (void)unlink("/tmp/dyn_inv_dir/f");
    (void)rmdir("/tmp/dyn_inv_dir");
    TEST_ASSERT(mkdir("/tmp/dyn_inv_dir", 0755) == 0);
    create_file_str("/tmp/dyn_inv_dir/f", "plain");
    TEST_ASSERT(stat("/tmp/dyn_inv_dir/f", &st) == 0);
    TEST_ASSERT(stat("/tmp/dyn_inv_dir/f", &st) == 0);

    p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(unlink("/tmp/dyn_inv_dir/f") == 0);
        TEST_ASSERT(rmdir("/tmp/dyn_inv_dir") == 0);
        TEST_ASSERT(symlink("/etc", "/tmp/dyn_inv_dir") == 0);
        _exit(0);
    }
    TEST_ASSERT(p > 0 && waitpid(p, &st_w, 0) == p && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    TEST_ASSERT(stat("/tmp/dyn_inv_dir/os-release", &st) == 0 && S_ISREG(st.st_mode));
    read_file_str("/tmp/dyn_inv_dir/os-release", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
    TEST_ASSERT(unlink("/tmp/dyn_inv_dir") == 0);
}

/* Red-team Test F: Multithreaded seqlock reader/writer stress + self-bind MS_REC dedup */
static volatile int g_mt_stop;

static void *mt_seqlock_reader(void *arg) {
    (void)arg;
    struct stat st;
    char cwd[128];
    int iters = 0;
    while (!__atomic_load_n(&g_mt_stop, __ATOMIC_ACQUIRE) && iters < 4000) {
        int r = stat("/tmp/mt_target/f", &st);
        if (r == 0) {
            TEST_ASSERT(S_ISREG(st.st_mode));
        } else {
            TEST_ASSERT(errno == ENOENT);
        }
        int fd = open("/etc/os-release", O_RDONLY);
        TEST_ASSERT(fd >= 0);
        close(fd);
        TEST_ASSERT(access("/etc/os-release", F_OK) == 0);
        TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL);
        iters++;
    }
    return NULL;
}

static void test_mt_seqlock_stress(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/mt_src", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mkdir("/tmp/mt_target", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/mt_src", "tmpfs", 0, "mode=0755") == 0);
        create_file_str("/tmp/mt_src/f", "mt-ok");

        /* Self-bind MS_BIND|MS_REC with child mounts must NOT exponentially duplicate entries */
        TEST_ASSERT(mkdir("/tmp/mt_self", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/mt_self", "tmpfs", 0, "mode=0755") == 0);
        TEST_ASSERT(mkdir("/tmp/mt_self/sub", 0755) == 0);
        TEST_ASSERT(mount("tmpfs", "/tmp/mt_self/sub", "tmpfs", 0, "mode=0755") == 0);
        for (int i = 0; i < 20; i++) {
            TEST_ASSERT(mount("/tmp/mt_self", "/tmp/mt_self", NULL, MS_BIND | MS_REC, NULL) == 0);
            TEST_ASSERT(mount("/", "/", NULL, MS_BIND | MS_REC, NULL) == 0);
        }

        __atomic_store_n(&g_mt_stop, 0, __ATOMIC_RELEASE);
        pthread_t th[4];
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(pthread_create(&th[i], NULL, mt_seqlock_reader, NULL) == 0);
        }
        for (int i = 0; i < 150; i++) {
            TEST_ASSERT(mount("/tmp/mt_src", "/tmp/mt_target", NULL, MS_BIND, NULL) == 0);
            TEST_ASSERT(mount(NULL, "/tmp/mt_target", NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL) == 0);
            TEST_ASSERT(umount2("/tmp/mt_target", 0) == 0);
        }
        __atomic_store_n(&g_mt_stop, 1, __ATOMIC_RELEASE);
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(pthread_join(th[i], NULL) == 0);
        }
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    TEST_ASSERT(d != NULL);
    int dfd = dirfd(d);
    int cnt = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        if (atoi(de->d_name) == dfd) continue;
        cnt++;
    }
    closedir(d);
    return cnt;
}

static void fill_rtm_newaddr_req(uint8_t *buf, size_t *len_out, uint32_t seq, uint32_t nl_pid) {
    struct nlmsghdr nh;
    memset(buf, 0, 40);
    memset(&nh, 0, sizeof(nh));
    nh.nlmsg_len = 40;
    nh.nlmsg_type = RTM_NEWADDR;
    nh.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL;
    nh.nlmsg_seq = seq;
    nh.nlmsg_pid = nl_pid;
    memcpy(buf, &nh, sizeof(nh));
    *len_out = 40;
}

static void fill_rtm_newlink_req(uint8_t *buf, size_t *len_out, uint32_t seq, uint32_t nl_pid) {
    struct nlmsghdr nh;
    memset(buf, 0, 32);
    memset(&nh, 0, sizeof(nh));
    nh.nlmsg_len = 32;
    nh.nlmsg_type = RTM_NEWLINK;
    nh.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    nh.nlmsg_seq = seq;
    nh.nlmsg_pid = nl_pid;
    memcpy(buf, &nh, sizeof(nh));
    *len_out = 32;
}

static void assert_nl_ack_exact(const uint8_t *ack_buf, ssize_t nr, const uint8_t *req_buf,
                                uint32_t expect_seq, uint32_t expect_pid) {
    TEST_ASSERT(nr == 36);
    struct nlmsghdr hdr, echoed, orig;
    int32_t err = -1;
    memcpy(&hdr, ack_buf, sizeof(hdr));
    memcpy(&err, ack_buf + 16, sizeof(err));
    memcpy(&echoed, ack_buf + 20, sizeof(echoed));
    memcpy(&orig, req_buf, sizeof(orig));
    TEST_ASSERT(hdr.nlmsg_len == 36);
    TEST_ASSERT(hdr.nlmsg_type == NLMSG_ERROR);
    TEST_ASSERT(hdr.nlmsg_flags == NLM_F_CAPPED);
    TEST_ASSERT(hdr.nlmsg_seq == expect_seq);
    TEST_ASSERT(hdr.nlmsg_pid == expect_pid);
    TEST_ASSERT(err == 0);
    TEST_ASSERT(memcmp(&echoed, &orig, sizeof(orig)) == 0);
}

static void test_vnetns_netlink_and_zero_trap(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNET) == 0);

        /* Non-socket SIOCGIFINDEX must still return ENOTTY */
        int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(reg_fd >= 0);
        struct ifreq ifr;
        memset(&ifr, 0, sizeof(ifr));
        strcpy(ifr.ifr_name, "lo");
        TEST_ASSERT_ERRNO(ioctl(reg_fd, SIOCGIFINDEX, &ifr), ENOTTY);
        close(reg_fd);
        TEST_ASSERT(if_nametoindex("lo") == 1);

        int fds_base = count_open_fds();
        uint32_t my_pid = (uint32_t)getpid();

        /* 1. Sequential RTM_NEWADDR + RTM_NEWLINK + zero-trap recv/recvfrom verification */
        int nl_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
        TEST_ASSERT(nl_fd >= 0);
        struct sockaddr_nl sa;
        memset(&sa, 0, sizeof(sa));
        sa.nl_family = AF_NETLINK;
        sa.nl_pid = my_pid;
        TEST_ASSERT(bind(nl_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);

        struct sockaddr_nl dst;
        memset(&dst, 0, sizeof(dst));
        dst.nl_family = AF_NETLINK;

        unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(astk != MAP_FAILED);
        stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
        TEST_ASSERT(sigaltstack(&nss, NULL) == 0);

        uint8_t req1[40], req2[32], rbuf[256];
        size_t req1_len = 0, req2_len = 0;
        fill_rtm_newaddr_req(req1, &req1_len, 10, my_pid);
        TEST_ASSERT(sendto(nl_fd, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);

        /* Preserve FD_CLOEXEC and blocking mode across socketpair swap */
        TEST_ASSERT((fcntl(nl_fd, F_GETFD) & FD_CLOEXEC) != 0);
        TEST_ASSERT((fcntl(nl_fd, F_GETFL) & O_NONBLOCK) == 0);

        /* getsockname on swapped vack fd must still report AF_NETLINK and nl_pid */
        struct sockaddr_nl gsa;
        memset(&gsa, 0xCC, sizeof(gsa));
        socklen_t gslen = sizeof(gsa);
        TEST_ASSERT(getsockname(nl_fd, (struct sockaddr *)&gsa, &gslen) == 0);
        TEST_ASSERT(gslen == sizeof(gsa) && gsa.nl_family == AF_NETLINK && gsa.nl_pid == my_pid);

        /* recv() / __NR_recvfrom on swapped vack fd MUST NOT trigger SIGSYS (0 bytes touched in astk) */
        memset(astk, 0xAA, 32768);
        ssize_t nr = recv(nl_fd, rbuf, sizeof(rbuf), 0);
        size_t touched = 0;
        for (size_t i = 0; i < 32768; i++) if (astk[i] != 0xAA) touched++;
        TEST_ASSERT(touched == 0);
        assert_nl_ack_exact(rbuf, nr, req1, 10, my_pid);

        /* Second sequential request with nlmsg_pid=0 -> inherits saved local_nl_pid/getpid() */
        fill_rtm_newlink_req(req2, &req2_len, 11, 0);
        TEST_ASSERT(sendto(nl_fd, req2, req2_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req2_len);
        memset(astk, 0xAA, 32768);
        nr = recv(nl_fd, rbuf, sizeof(rbuf), 0);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) if (astk[i] != 0xAA) touched++;
        TEST_ASSERT(touched == 0);
        assert_nl_ack_exact(rbuf, nr, req2, 11, my_pid);

        /* Also verify plain AF_UNIX recvfrom is never trapped by janux BPF */
        int sp[2];
        TEST_ASSERT(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, sp) == 0);
        TEST_ASSERT(send(sp[1], "abcd", 4, 0) == 4);
        char pbuf[16] = {0};
        memset(astk, 0xAA, 32768);
        TEST_ASSERT(recvfrom(sp[0], pbuf, sizeof(pbuf), 0, NULL, NULL) == 4);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) if (astk[i] != 0xAA) touched++;
        TEST_ASSERT(touched == 0 && memcmp(pbuf, "abcd", 4) == 0);
        close(sp[0]);
        close(sp[1]);

        /* Positive control: genuinely trapped syscall writes a SIGSYS frame onto astk */
        TEST_ASSERT(syscall(SYS_faccessat, AT_FDCWD, "/etc/os-release", F_OK) == 0);
        for (size_t i = 0; i < 32768; i++) if (astk[i] != 0xAA) touched++;
        TEST_ASSERT(touched > 0);

        stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
        TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
        TEST_ASSERT(munmap(astk, 32768) == 0);

        /* 2. Pipelined sendto+sendto+recv+recvmsg(msg_name) + opposite O_CLOEXEC/O_NONBLOCK flags */
        int nl_fd2 = socket(AF_NETLINK, SOCK_RAW | SOCK_NONBLOCK, NETLINK_ROUTE);
        TEST_ASSERT(nl_fd2 >= 0);
        TEST_ASSERT((fcntl(nl_fd2, F_GETFD) & FD_CLOEXEC) == 0);
        TEST_ASSERT((fcntl(nl_fd2, F_GETFL) & O_NONBLOCK) != 0);

        fill_rtm_newaddr_req(req1, &req1_len, 101, my_pid);
        fill_rtm_newlink_req(req2, &req2_len, 102, my_pid);
        TEST_ASSERT(sendto(nl_fd2, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);
        TEST_ASSERT(sendto(nl_fd2, req2, req2_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req2_len);

        TEST_ASSERT((fcntl(nl_fd2, F_GETFD) & FD_CLOEXEC) == 0);
        TEST_ASSERT((fcntl(nl_fd2, F_GETFL) & O_NONBLOCK) != 0);
        TEST_ASSERT(count_open_fds() == fds_base + 2);

        /* Drain first pipelined ACK via recv() */
        nr = recv(nl_fd2, rbuf, sizeof(rbuf), 0);
        assert_nl_ack_exact(rbuf, nr, req1, 101, my_pid);

        /* Drain second pipelined ACK via recvmsg() and verify msg_name patched to AF_NETLINK */
        struct sockaddr_nl from;
        memset(&from, 0xCC, sizeof(from));
        struct iovec iov = { rbuf, sizeof(rbuf) };
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_name = &from;
        mh.msg_namelen = sizeof(from);
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        nr = recvmsg(nl_fd2, &mh, 0);
        assert_nl_ack_exact(rbuf, nr, req2, 102, my_pid);
        TEST_ASSERT(mh.msg_namelen == sizeof(from) && from.nl_family == AF_NETLINK &&
                    from.nl_pid == 0 && from.nl_groups == 0);

        /* Empty non-blocking vack fd must return EAGAIN (never hang or double-invoke recvmsg) */
        mh.msg_namelen = sizeof(from);
        TEST_ASSERT_ERRNO(recvmsg(nl_fd2, &mh, MSG_DONTWAIT), EAGAIN);
        TEST_ASSERT_ERRNO(recv(nl_fd2, rbuf, sizeof(rbuf), MSG_DONTWAIT), EAGAIN);

        /* 3. close(fd) + fd reuse: st_dev/st_ino must prevent false vack match on reused fd */
        int reuse1 = nl_fd;
        close(nl_fd);
        int tmp_inet = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        TEST_ASSERT(tmp_inet >= 0);
        if (tmp_inet != reuse1) {
            TEST_ASSERT(dup2(tmp_inet, reuse1) == reuse1);
            close(tmp_inet);
        }
        struct sockaddr_in sin;
        memset(&sin, 0, sizeof(sin));
        sin.sin_family = AF_INET;
        sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        TEST_ASSERT(bind(reuse1, (struct sockaddr *)&sin, sizeof(sin)) == 0);
        struct sockaddr_storage ss;
        memset(&ss, 0xCC, sizeof(ss));
        socklen_t sslen = sizeof(ss);
        TEST_ASSERT(getsockname(reuse1, (struct sockaddr *)&ss, &sslen) == 0);
        TEST_ASSERT(ss.ss_family == AF_INET);
        close(reuse1);

        int reuse2 = nl_fd2;
        close(nl_fd2);
        int usp[2];
        TEST_ASSERT(socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, usp) == 0);
        if (usp[1] == reuse2) {
            int tmp = usp[0];
            usp[0] = usp[1];
            usp[1] = tmp;
        } else if (usp[0] != reuse2) {
            TEST_ASSERT(dup2(usp[0], reuse2) == reuse2);
            close(usp[0]);
            usp[0] = reuse2;
        }
        TEST_ASSERT(send(usp[1], "ping", 4, 0) == 4);
        memset(&from, 0xCC, sizeof(from));
        memset(&mh, 0, sizeof(mh));
        iov.iov_base = rbuf;
        iov.iov_len = sizeof(rbuf);
        mh.msg_name = &from;
        mh.msg_namelen = sizeof(from);
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        TEST_ASSERT(recvmsg(usp[0], &mh, 0) == 4);
        TEST_ASSERT(mh.msg_namelen == 0); /* unnamed AF_UNIX must NOT be patched to AF_NETLINK */
        close(usp[0]);
        close(usp[1]);

        /* 4. Zero leaked FDs */
        TEST_ASSERT(count_open_fds() == fds_base);

        /* 5. clone(CLONE_NEWNET | SIGCHLD) activates vnetns in child without touching parent */
        pid_t c = (pid_t)syscall(SYS_clone, CLONE_NEWNET | SIGCHLD, 0, NULL, NULL, 0);
        if (c == 0) {
            int cfd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
            TEST_ASSERT(cfd >= 0);
            uint32_t cpid = (uint32_t)getpid();
            fill_rtm_newaddr_req(req1, &req1_len, 7, cpid);
            TEST_ASSERT(sendto(cfd, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);
            nr = recv(cfd, rbuf, sizeof(rbuf), 0);
            assert_nl_ack_exact(rbuf, nr, req1, 7, cpid);
            close(cfd);
            _exit(0);
        }
        int cst = 0;
        TEST_ASSERT(c > 0 && waitpid(c, &cst, 0) == c && WIFEXITED(cst) && WEXITSTATUS(cst) == 0);

        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_vnetns_post_exec_check(void) {
    /* Post-execve from multithreaded vack hammer: vnetns survives exec, lock/table cleanly reset */
    TEST_ASSERT(if_nametoindex("lo") == 1);
    struct if_nameindex *ni = if_nameindex();
    TEST_ASSERT(ni != NULL);
    int found_lo = 0;
    for (size_t i = 0; ni[i].if_index != 0 || ni[i].if_name != NULL; i++) {
        if (ni[i].if_index == 1 && ni[i].if_name && strcmp(ni[i].if_name, "lo") == 0) {
            found_lo = 1;
        }
    }
    if_freenameindex(ni);
    TEST_ASSERT(found_lo == 1);

    struct ifaddrs *ifa = NULL;
    TEST_ASSERT(getifaddrs(&ifa) == 0);
    if (ifa) freeifaddrs(ifa);
    return 0;
}

struct vack_hammer_ctx {
    int shared_fd;
    uint32_t expect_pid;
    uint8_t expect_req[40];
    volatile int ready;
    volatile int stop;
};

static void *vack_hammer_worker(void *arg) {
    struct vack_hammer_ctx *ctx = (struct vack_hammer_ctx *)arg;
    struct sockaddr_nl dst;
    memset(&dst, 0, sizeof(dst));
    dst.nl_family = AF_NETLINK;

    __atomic_fetch_add(&ctx->ready, 1, __ATOMIC_RELEASE);
    int iter = 0;
    while (!__atomic_load_n(&ctx->stop, __ATOMIC_ACQUIRE)) {
        /* 1. Concurrent getsockname on shared vack fd must NEVER suffer transient miss */
        struct sockaddr_nl gsa;
        memset(&gsa, 0xCC, sizeof(gsa));
        socklen_t gslen = sizeof(gsa);
        TEST_ASSERT(getsockname(ctx->shared_fd, (struct sockaddr *)&gsa, &gslen) == 0);
        TEST_ASSERT(gslen == sizeof(gsa) && gsa.nl_family == AF_NETLINK &&
                    gsa.nl_pid == ctx->expect_pid);

        /* 2. Concurrent recvmsg(MSG_PEEK) on shared vack fd must NEVER miss AF_NETLINK msg_name */
        uint8_t rbuf[64];
        struct sockaddr_nl from;
        memset(&from, 0xCC, sizeof(from));
        struct iovec iov = { rbuf, sizeof(rbuf) };
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_name = &from;
        mh.msg_namelen = sizeof(from);
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        ssize_t nr = recvmsg(ctx->shared_fd, &mh, MSG_PEEK);
        assert_nl_ack_exact(rbuf, nr, ctx->expect_req, 555, ctx->expect_pid);
        TEST_ASSERT(mh.msg_namelen == sizeof(from) && from.nl_family == AF_NETLINK);

        /* 3. Churn per-thread vack sockets to exercise nl_vack_put / slot reclamation concurrently */
        if ((iter & 7) == 0) {
            int tfd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
            TEST_ASSERT(tfd >= 0);
            uint8_t req[40];
            size_t rlen = 0;
            fill_rtm_newaddr_req(req, &rlen, (uint32_t)(1000 + iter), ctx->expect_pid);
            TEST_ASSERT(sendto(tfd, req, rlen, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)rlen);
            nr = recv(tfd, rbuf, sizeof(rbuf), 0);
            assert_nl_ack_exact(rbuf, nr, req, (uint32_t)(1000 + iter), ctx->expect_pid);
            close(tfd);
        }
        iter++;
    }
    return NULL;
}

static void test_vnetns_concurrency_and_edges(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNET) == 0);
        uint32_t my_pid = (uint32_t)getpid();
        struct sockaddr_nl dst;
        memset(&dst, 0, sizeof(dst));
        dst.nl_family = AF_NETLINK;

        /* 1. Request without NLM_F_ACK succeeds without swapping fd (RTM_GETLINK still works on same fd) */
        int noack_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, NETLINK_ROUTE);
        TEST_ASSERT(noack_fd >= 0);
        uint8_t noack_req[40];
        size_t noack_len = 0;
        fill_rtm_newaddr_req(noack_req, &noack_len, 42, my_pid);
        struct nlmsghdr nh_mod;
        memcpy(&nh_mod, noack_req, sizeof(nh_mod));
        nh_mod.nlmsg_flags = NLM_F_REQUEST | NLM_F_CREATE | NLM_F_EXCL; /* no NLM_F_ACK */
        memcpy(noack_req, &nh_mod, sizeof(nh_mod));
        TEST_ASSERT(sendto(noack_fd, noack_req, noack_len, 0,
                           (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)noack_len);
        uint8_t tmpbuf[64];
        TEST_ASSERT_ERRNO(recv(noack_fd, tmpbuf, sizeof(tmpbuf), MSG_DONTWAIT), EAGAIN);
        /* Verify socket remained a real AF_NETLINK socket via getsockname */
        struct sockaddr_nl nsa;
        socklen_t nslen = sizeof(nsa);
        memset(&nsa, 0, sizeof(nsa));
        TEST_ASSERT(getsockname(noack_fd, (struct sockaddr *)&nsa, &nslen) == 0 &&
                    nsa.nl_family == AF_NETLINK);
        close(noack_fd);

        /* 2. getsockname & recvmsg POSIX truncation / NULL / negative / MSG_PEEK edge cases on vack fd */
        int nl_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
        TEST_ASSERT(nl_fd >= 0);
        struct sockaddr_nl sa;
        memset(&sa, 0, sizeof(sa));
        sa.nl_family = AF_NETLINK;
        sa.nl_pid = my_pid;
        TEST_ASSERT(bind(nl_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);

        uint8_t req1[40], rbuf[128];
        size_t req1_len = 0;
        fill_rtm_newaddr_req(req1, &req1_len, 77, my_pid);
        TEST_ASSERT(sendto(nl_fd, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);

        struct sockaddr_nl gsa;
        socklen_t gslen = sizeof(gsa);
        TEST_ASSERT_ERRNO(getsockname(nl_fd, NULL, NULL), EFAULT);
        TEST_ASSERT_ERRNO(getsockname(nl_fd, (struct sockaddr *)&gsa, NULL), EFAULT);
        TEST_ASSERT_ERRNO(getsockname(nl_fd, NULL, &gslen), EFAULT);
        socklen_t neglen = (socklen_t)-1;
        TEST_ASSERT_ERRNO(getsockname(nl_fd, (struct sockaddr *)&gsa, &neglen), EINVAL);
        neglen = (socklen_t)-1;
        TEST_ASSERT_ERRNO(getsockname(nl_fd, NULL, &neglen), EINVAL);
        socklen_t zlen = 0;
        TEST_ASSERT(getsockname(nl_fd, NULL, &zlen) == 0 && zlen == sizeof(gsa));

        uint8_t trunc_buf[16];
        memset(trunc_buf, 0xDD, sizeof(trunc_buf));
        socklen_t slen = 4;
        TEST_ASSERT(getsockname(nl_fd, (struct sockaddr *)trunc_buf, &slen) == 0);
        TEST_ASSERT(slen == sizeof(struct sockaddr_nl));
        uint16_t fam = 0;
        memcpy(&fam, trunc_buf, sizeof(fam));
        TEST_ASSERT(fam == AF_NETLINK);
        for (size_t i = 4; i < sizeof(trunc_buf); i++) TEST_ASSERT(trunc_buf[i] == 0xDD);

        /* recvmsg(NULL) -> EFAULT */
        TEST_ASSERT_ERRNO(recvmsg(nl_fd, NULL, 0), EFAULT);

        /* recvmsg(MSG_PEEK) with msg_namelen = 4 -> truncates to 4B, sets msg_namelen = 12, preserves packet */
        memset(trunc_buf, 0xEE, sizeof(trunc_buf));
        struct iovec iov = { rbuf, sizeof(rbuf) };
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_name = trunc_buf;
        mh.msg_namelen = 4;
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        ssize_t nr = recvmsg(nl_fd, &mh, MSG_PEEK);
        assert_nl_ack_exact(rbuf, nr, req1, 77, my_pid);
        TEST_ASSERT(mh.msg_namelen == sizeof(struct sockaddr_nl));
        memcpy(&fam, trunc_buf, sizeof(fam));
        TEST_ASSERT(fam == AF_NETLINK);
        for (size_t i = 4; i < sizeof(trunc_buf); i++) TEST_ASSERT(trunc_buf[i] == 0xEE);

        /* recvmsg(MSG_PEEK) with msg_name != NULL and msg_namelen = 0 -> sets msg_namelen = 12 */
        memset(trunc_buf, 0xEE, sizeof(trunc_buf));
        mh.msg_name = trunc_buf;
        mh.msg_namelen = 0;
        nr = recvmsg(nl_fd, &mh, MSG_PEEK);
        assert_nl_ack_exact(rbuf, nr, req1, 77, my_pid);
        TEST_ASSERT(mh.msg_namelen == sizeof(struct sockaddr_nl));
        for (size_t i = 0; i < sizeof(trunc_buf); i++) TEST_ASSERT(trunc_buf[i] == 0xEE);

        /* recvmsg with msg_name == NULL consumes packet cleanly */
        mh.msg_name = NULL;
        mh.msg_namelen = 0;
        nr = recvmsg(nl_fd, &mh, 0);
        assert_nl_ack_exact(rbuf, nr, req1, 77, my_pid);

        /* 3. dup / dup2 / dup3 / fcntl(F_DUPFD_CLOEXEC) preserve vack identity even after closing original */
        fill_rtm_newaddr_req(req1, &req1_len, 88, my_pid);
        TEST_ASSERT(sendto(nl_fd, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);
        int d1 = dup(nl_fd);
        TEST_ASSERT(d1 >= 0);
        int d2 = fcntl(nl_fd, F_DUPFD_CLOEXEC, 0);
        TEST_ASSERT(d2 >= 0);
        close(nl_fd);

        gslen = sizeof(gsa);
        memset(&gsa, 0, sizeof(gsa));
        TEST_ASSERT(getsockname(d1, (struct sockaddr *)&gsa, &gslen) == 0 &&
                    gsa.nl_family == AF_NETLINK && gsa.nl_pid == my_pid);
        gslen = sizeof(gsa);
        memset(&gsa, 0, sizeof(gsa));
        TEST_ASSERT(getsockname(d2, (struct sockaddr *)&gsa, &gslen) == 0 &&
                    gsa.nl_family == AF_NETLINK && gsa.nl_pid == my_pid);

        struct sockaddr_nl from;
        memset(&from, 0xCC, sizeof(from));
        mh.msg_name = &from;
        mh.msg_namelen = sizeof(from);
        nr = recvmsg(d2, &mh, 0);
        assert_nl_ack_exact(rbuf, nr, req1, 88, my_pid);
        TEST_ASSERT(mh.msg_namelen == sizeof(from) && from.nl_family == AF_NETLINK);

        /* Second sendto on duplicated fd d1 also works cleanly */
        uint8_t req2[32];
        size_t req2_len = 0;
        fill_rtm_newlink_req(req2, &req2_len, 89, 0);
        TEST_ASSERT(sendto(d1, req2, req2_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req2_len);
        nr = recv(d1, rbuf, sizeof(rbuf), 0);
        assert_nl_ack_exact(rbuf, nr, req2, 89, my_pid);
        close(d1);
        close(d2);

        /* 4. SIOCGIFINDEX edge cases: arg == NULL and non-NUL-terminated 16-byte ifr_name */
        int ufd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        TEST_ASSERT(ufd >= 0);
        TEST_ASSERT_ERRNO(ioctl(ufd, SIOCGIFINDEX, NULL), EFAULT);
        struct ifreq ifr;
        memset(&ifr, 0, sizeof(ifr));
        memset(ifr.ifr_name, 'a', sizeof(ifr.ifr_name)); /* 16 bytes, no NUL */
        TEST_ASSERT_ERRNO(ioctl(ufd, SIOCGIFINDEX, &ifr), ENODEV);
        close(ufd);

        int rfd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(rfd >= 0);
        TEST_ASSERT_ERRNO(ioctl(rfd, SIOCGIFINDEX, NULL), ENOTTY);
        close(rfd);

        /* 5. Churn >24 sequential vack sockets to verify table reclamation past NL_VACK_MAX */
        for (int i = 0; i < 24; i++) {
            int cfd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
            TEST_ASSERT(cfd >= 0);
            fill_rtm_newaddr_req(req1, &req1_len, (uint32_t)(200 + i), my_pid);
            TEST_ASSERT(sendto(cfd, req1, req1_len, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)req1_len);
            gslen = sizeof(gsa);
            memset(&gsa, 0, sizeof(gsa));
            TEST_ASSERT(getsockname(cfd, (struct sockaddr *)&gsa, &gslen) == 0 &&
                        gsa.nl_family == AF_NETLINK && gsa.nl_pid == my_pid);
            nr = recv(cfd, rbuf, sizeof(rbuf), 0);
            assert_nl_ack_exact(rbuf, nr, req1, (uint32_t)(200 + i), my_pid);
            close(cfd);
        }

        /* 6. Multithreaded concurrent vack hammer + untrapped fork() lock-theft recovery */
        int shared_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
        TEST_ASSERT(shared_fd >= 0);
        TEST_ASSERT(bind(shared_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);
        struct vack_hammer_ctx hctx;
        memset(&hctx, 0, sizeof(hctx));
        hctx.shared_fd = shared_fd;
        hctx.expect_pid = my_pid;
        size_t sreq_len = 0;
        fill_rtm_newaddr_req(hctx.expect_req, &sreq_len, 555, my_pid);
        TEST_ASSERT(sendto(shared_fd, hctx.expect_req, sreq_len, 0,
                           (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)sreq_len);

        pthread_t th[4];
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(pthread_create(&th[i], NULL, vack_hammer_worker, &hctx) == 0);
        }
        while (__atomic_load_n(&hctx.ready, __ATOMIC_ACQUIRE) < 4) sched_yield();

        for (int f = 0; f < 10; f++) {
            pid_t fc = fork();
            if (fc == 0) {
                struct sockaddr_nl csa;
                socklen_t clen = sizeof(csa);
                memset(&csa, 0xCC, sizeof(csa));
                if (getsockname(shared_fd, (struct sockaddr *)&csa, &clen) != 0 ||
                    clen != sizeof(csa) || csa.nl_family != AF_NETLINK || csa.nl_pid != my_pid) {
                    _exit(31);
                }
                uint8_t cbuf[64];
                struct sockaddr_nl cfrom;
                memset(&cfrom, 0xCC, sizeof(cfrom));
                struct iovec ciov = { cbuf, sizeof(cbuf) };
                struct msghdr cmh;
                memset(&cmh, 0, sizeof(cmh));
                cmh.msg_name = &cfrom;
                cmh.msg_namelen = sizeof(cfrom);
                cmh.msg_iov = &ciov;
                cmh.msg_iovlen = 1;
                ssize_t cnr = recvmsg(shared_fd, &cmh, MSG_PEEK);
                if (cnr != 36 || cmh.msg_namelen != sizeof(cfrom) || cfrom.nl_family != AF_NETLINK) {
                    _exit(32);
                }
                _exit(0);
            }
            int fst = 0;
            TEST_ASSERT(fc > 0 && waitpid(fc, &fst, 0) == fc && WIFEXITED(fst) && WEXITSTATUS(fst) == 0);
        }
        __atomic_store_n(&hctx.stop, 1, __ATOMIC_RELEASE);
        for (int i = 0; i < 4; i++) TEST_ASSERT(pthread_join(th[i], NULL) == 0);

        /* 7. Multithreaded execve() while siblings hammer vack table */
        pid_t ec = fork();
        if (ec == 0) {
            hctx.ready = 0;
            hctx.stop = 0;
            pthread_t eth[4];
            for (int i = 0; i < 4; i++) {
                TEST_ASSERT(pthread_create(&eth[i], NULL, vack_hammer_worker, &hctx) == 0);
            }
            while (__atomic_load_n(&hctx.ready, __ATOMIC_ACQUIRE) < 4) sched_yield();
            char *eargv[] = { "/bin/test_mount", "--vnetns-post-exec", NULL };
            execv("/bin/test_mount", eargv);
            _exit(99);
        }
        int est = 0;
        TEST_ASSERT(ec > 0 && waitpid(ec, &est, 0) == ec && WIFEXITED(est) && WEXITSTATUS(est) == 0);

        close(shared_fd);
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_bwrap_vnetns_net_check(int android_deny_all_sendto) {
    /* Verify if_nametoindex("lo"), if_nameindex(), and (when host RTM_GETADDR is permitted)
     * getifaddrs() all work inside real bwrap --unshare-all. */
    TEST_ASSERT(if_nametoindex("lo") == 1);

    struct if_nameindex *ni = if_nameindex();
    TEST_ASSERT(ni != NULL);
    int found_lo = 0;
    for (size_t i = 0; ni[i].if_index != 0 || ni[i].if_name != NULL; i++) {
        if (ni[i].if_index == 1 && ni[i].if_name && strcmp(ni[i].if_name, "lo") == 0) {
            found_lo = 1;
        }
    }
    if_freenameindex(ni);
    TEST_ASSERT(found_lo == 1);

    if (!android_deny_all_sendto) {
        struct ifaddrs *ifa = NULL;
        TEST_ASSERT(getifaddrs(&ifa) == 0);
        int found_ifa_lo = 0;
        for (struct ifaddrs *it = ifa; it != NULL; it = it->ifa_next) {
            if (it->ifa_name && strcmp(it->ifa_name, "lo") == 0) {
                found_ifa_lo = 1;
            }
        }
        if (ifa) freeifaddrs(ifa);
        TEST_ASSERT(found_ifa_lo == 1);
    }

    printf("%s\n", android_deny_all_sendto ? "BWRAP_VNETNS_NET_ANDROID_OK" : "BWRAP_VNETNS_NET_OK");
    return 0;
}

static int run_siocgifindex_retry_check(void) {
    /* Exercised under wrap_android_eacces --deny-siocgifindex-highfd (fd >= 50 -> EACCES). */
    int ufd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(ufd >= 0);
    TEST_ASSERT(dup2(ufd, 50) == 50);
    if (ufd != 50) close(ufd);

    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "lo");
    TEST_ASSERT(ioctl(50, SIOCGIFINDEX, &ifr) == 0);
    TEST_ASSERT(ifr.ifr_ifindex == 1);

    /* Nonexistent iface on denied AF_UNIX fd must retry on AF_INET and return ENODEV (not EACCES) */
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "no_such_dev99");
    TEST_ASSERT_ERRNO(ioctl(50, SIOCGIFINDEX, &ifr), ENODEV);
    close(50);

    /* Non-socket regular file (fd < 50) must still return ENOTTY */
    int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(reg_fd >= 0 && reg_fd < 50);
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "lo");
    TEST_ASSERT_ERRNO(ioctl(reg_fd, SIOCGIFINDEX, &ifr), ENOTTY);
    close(reg_fd);

    printf("SIOCGIFINDEX_RETRY_OK\n");
    return 0;
}

static int run_vnetns_android_unit_check(void) {
    /* Exercised under wrap_android_eacces --android-sandbox-vnetns where SIOCGIFINDEX,
     * bind(AF_NETLINK), and sendto(AF_NETLINK) ALL return -EACCES from host kernel. */
    TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNET) == 0);

    /* Even when both AF_UNIX and AF_INET SIOCGIFINDEX return EACCES, "lo" resolves to 1 on sockets */
    TEST_ASSERT(if_nametoindex("lo") == 1);
    int ufd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(ufd >= 0);
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "no_such_dev99");
    TEST_ASSERT_ERRNO(ioctl(ufd, SIOCGIFINDEX, &ifr), EACCES);
    memset(ifr.ifr_name, 'l', sizeof(ifr.ifr_name)); /* non-NUL-terminated 16B must NOT match "lo" */
    TEST_ASSERT_ERRNO(ioctl(ufd, SIOCGIFINDEX, &ifr), EACCES);
    TEST_ASSERT_ERRNO(ioctl(ufd, SIOCGIFINDEX, NULL), EACCES);
    close(ufd);

    /* Non-socket regular file and closed fd must NEVER falsely succeed with lo -> 1 on EACCES */
    int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(reg_fd >= 0);
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "lo");
    TEST_ASSERT_ERRNO(ioctl(reg_fd, SIOCGIFINDEX, &ifr), EACCES);
    close(reg_fd);
    TEST_ASSERT_ERRNO(ioctl(999, SIOCGIFINDEX, &ifr), EACCES);

    /* if_nameindex() still succeeds inside vnetns under Android SELinux netlink denial */
    struct if_nameindex *ni = if_nameindex();
    TEST_ASSERT(ni != NULL);
    int found_lo = 0;
    for (size_t i = 0; ni[i].if_index != 0 || ni[i].if_name != NULL; i++) {
        if (ni[i].if_index == 1 && ni[i].if_name && strcmp(ni[i].if_name, "lo") == 0) {
            found_lo = 1;
        }
    }
    if_freenameindex(ni);
    TEST_ASSERT(found_lo == 1);

    int nl_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    TEST_ASSERT(nl_fd >= 0);

    /* nl_groups != 0 MUST still return EACCES even in vnetns */
    struct sockaddr_nl bad;
    memset(&bad, 0, sizeof(bad));
    bad.nl_family = AF_NETLINK;
    bad.nl_pid = (uint32_t)getpid();
    bad.nl_groups = 1;
    TEST_ASSERT_ERRNO(bind(nl_fd, (struct sockaddr *)&bad, sizeof(bad)), EACCES);

    /* nl_pid = getpid(), nl_groups = 0 MUST succeed in vnetns */
    struct sockaddr_nl sa;
    memset(&sa, 0, sizeof(sa));
    sa.nl_family = AF_NETLINK;
    sa.nl_pid = (uint32_t)getpid();
    TEST_ASSERT(bind(nl_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);

    /* Both RTM_NEWADDR and RTM_NEWLINK succeed via virtual ACK without hitting host netlink */
    struct sockaddr_nl dst;
    memset(&dst, 0, sizeof(dst));
    dst.nl_family = AF_NETLINK;
    uint8_t req1[40], req2[32], rbuf[128];
    size_t l1 = 0, l2 = 0;
    uint32_t pid = (uint32_t)getpid();
    fill_rtm_newaddr_req(req1, &l1, 0, pid);
    fill_rtm_newlink_req(req2, &l2, 1, pid);
    TEST_ASSERT(sendto(nl_fd, req1, l1, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)l1);
    ssize_t nr = recv(nl_fd, rbuf, sizeof(rbuf), 0);
    assert_nl_ack_exact(rbuf, nr, req1, 0, pid);
    TEST_ASSERT(sendto(nl_fd, req2, l2, 0, (struct sockaddr *)&dst, sizeof(dst)) == (ssize_t)l2);
    nr = recv(nl_fd, rbuf, sizeof(rbuf), 0);
    assert_nl_ack_exact(rbuf, nr, req2, 1, pid);
    close(nl_fd);

    printf("VNETNS_ANDROID_UNIT_OK\n");
    return 0;
}

static int run_emit_seccomp(const char *path) {
    /* Glycin-style cBPF filter: reject untrapped SYS_ptrace (EPERM) and janux-trapped
     * SYS_sethostname / SYS_mount (distinct ENOPKG to prove guest BPF VM ran post-exec). */
    struct sock_filter flt[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TEST_AUDIT_ARCH, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_ptrace, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sethostname, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mount, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOPKG),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT(write(fd, flt, sizeof(flt)) == (ssize_t)sizeof(flt));
    close(fd);
    return 0;
}

static int run_bwrap_seccomp_check(void) {
    /* Running inside bwrap --unshare-all --seccomp <fd>: verify sandbox mounts AND seccomp filter */
    char buf[256] = {0};
    read_file_str("/etc/os-release", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_WRONLY), EROFS);
    create_file_str("/tmp/sc.txt", "seccomp-ok");
    read_file_str("/tmp/sc.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "seccomp-ok") == 0);

    /* Untrapped syscall blocked by kernel-wrapped guest seccomp filter */
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, 0, 0, 0, 0), EPERM);
    /* Trapped syscalls blocked by janux's in-process cBPF VM with distinct ENOPKG */
    TEST_ASSERT_ERRNO(sethostname("blocked", 7), ENOPKG);
    TEST_ASSERT_ERRNO(mount("tmpfs", "/tmp", "tmpfs", 0, NULL), ENOPKG);

    printf("BWRAP_SECCOMP_OK\n");
    return 0;
}

static int dir_has_entry(const char *path, const char *want, int *total_out, int *dup_out) {
    DIR *d = opendir(path);
    TEST_ASSERT(d != NULL);
    char seen[64][64];
    int nseen = 0, found = 0, dups = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        for (int i = 0; i < nseen; i++) {
            if (strcmp(seen[i], de->d_name) == 0) dups++;
        }
        if (nseen < 64 && strlen(de->d_name) < 64) {
            strcpy(seen[nseen++], de->d_name);
        }
        if (strcmp(de->d_name, want) == 0) found++;
    }
    closedir(d);
    if (total_out) *total_out = nseen;
    if (dup_out) *dup_out = dups;
    return found;
}

static void assert_upper_clean_rec(const char *dir) {
    DIR *d = opendir(dir);
    TEST_ASSERT(d != NULL);
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        TEST_ASSERT(strncmp(de->d_name, ".wh", 3) != 0);
        TEST_ASSERT(strncmp(de->d_name, ".jx_", 4) != 0);
        char sub[512];
        snprintf(sub, sizeof(sub), "%s/%s", dir, de->d_name);
        struct stat st;
        TEST_ASSERT(lstat(sub, &st) == 0);
        if (S_ISDIR(st.st_mode)) assert_upper_clean_rec(sub);
    }
    closedir(d);
}

static void test_overlay_unit(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/ovl_u", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755") == 0);

        TEST_ASSERT(mkdir("/tmp/ovl_u/lo1", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo2", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo3", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/up", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/wk", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/up/sub_wk", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt_ro", 0755) == 0);
        create_file_str("/tmp/ovl_u/not_a_dir", "file");

        /* A. Option validation & unsupported fstypes */
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0, NULL), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0, ""), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0, "userxattr"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,upperdir=/tmp/ovl_u/up"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,workdir=/tmp/ovl_u/wk"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,upperdir=/tmp/ovl_u/up,workdir=/tmp/ovl_u/up"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,upperdir=/tmp/ovl_u/up,workdir=/tmp/ovl_u/up/sub_wk"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,upperdir=/tmp/ovl_u/lo1,workdir=/tmp/ovl_u/wk"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,upperdir=/tmp/ovl_u/up,workdir=/tmp/ovl_u/lo1"), EINVAL);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/no_such"), ENOENT);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/not_a_dir"), ENOTDIR);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/not_a_dir", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1"), ENOTDIR);
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0,
                                "lowerdir=/tmp/ovl_u/lo1,bogus_opt=1"), EINVAL);
        TEST_ASSERT_ERRNO(mount("/dev/null", "/tmp/ovl_u/mnt", "ext4", 0, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount("none", "/tmp/ovl_u/mnt", "fuse", 0, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount("/dev/null", "/tmp/ovl_u/mnt", "squashfs", 0, NULL), EPERM);

        /* Too many lowers (> 16) -> EINVAL */
        char many_lo[1024] = "lowerdir=";
        for (int i = 0; i < 17; i++) {
            if (i > 0) strcat(many_lo, ":");
            strcat(many_lo, "/tmp/ovl_u/lo1");
        }
        TEST_ASSERT_ERRNO(mount("overlay", "/tmp/ovl_u/mnt", "overlay", 0, many_lo), EINVAL);
        TEST_ASSERT(rmdir("/tmp/ovl_u/up/sub_wk") == 0);

        /* B. Backslash-escaped comma/colon in lowerdir + mountinfo */
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo:a,b", 0755) == 0);
        create_file_str("/tmp/ovl_u/lo:a,b/esc.txt", "escaped-ok");
        TEST_ASSERT(mount("overlay", "/tmp/ovl_u/mnt_ro", "overlay", MS_NOSUID | MS_NODEV,
                          "lowerdir=/tmp/ovl_u/lo\\:a\\,b,userxattr") == 0);
        char buf[512] = {0};
        read_file_str("/tmp/ovl_u/mnt_ro/esc.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "escaped-ok") == 0);
        char mi[4096] = {0};
        read_file_str("/proc/self/mountinfo", mi, sizeof(mi));
        TEST_ASSERT(strstr(mi, "/tmp/ovl_u/mnt_ro ") != NULL);
        TEST_ASSERT(strstr(mi, " - overlay overlay ro") != NULL);
        TEST_ASSERT(umount2("/tmp/ovl_u/mnt_ro", 0) == 0);

        /* C. Populate 3 lowers + mount RW overlay */
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo1/sub", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo2/sub", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo3/sub", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo1/lodir", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo2/shadow_nd", 0755) == 0);
        create_file_str("/tmp/ovl_u/lo1/shared.txt", "from-lo1");
        create_file_str("/tmp/ovl_u/lo1/only1.txt", "1");
        create_file_str("/tmp/ovl_u/lo1/sub/deep.txt", "deep-lo1");
        create_file_str("/tmp/ovl_u/lo1/sub/a.txt", "a1");
        create_file_str("/tmp/ovl_u/lo1/lodir/inside.txt", "lo-dir");
        create_file_str("/tmp/ovl_u/lo1/shadow_nd", "file-wins");
        TEST_ASSERT(symlink("/etc/os-release", "/tmp/ovl_u/lo1/sym_abs") == 0);
        TEST_ASSERT(symlink("../../../../../../etc/os-release", "/tmp/ovl_u/lo1/sym_esc") == 0);

        create_file_str("/tmp/ovl_u/lo2/shared.txt", "from-lo2");
        create_file_str("/tmp/ovl_u/lo2/only2.txt", "2");
        create_file_str("/tmp/ovl_u/lo2/sub/a.txt", "a2");
        create_file_str("/tmp/ovl_u/lo2/sub/b.txt", "b2");
        create_file_str("/tmp/ovl_u/lo2/shadow_nd/hidden.txt", "nope");

        create_file_str("/tmp/ovl_u/lo3/only3.txt", "33");
        create_file_str("/tmp/ovl_u/lo3/sub/c.txt", "c3");

        TEST_ASSERT(mount("overlay", "/tmp/ovl_u/mnt", "overlay", MS_NOSUID | MS_NODEV,
                          "upperdir=/tmp/ovl_u/up,workdir=/tmp/ovl_u/wk,"
                          "lowerdir=/tmp/ovl_u/lo1:/tmp/ovl_u/lo2:/tmp/ovl_u/lo3,userxattr") == 0);

        memset(mi, 0, sizeof(mi));
        read_file_str("/proc/self/mountinfo", mi, sizeof(mi));
        TEST_ASSERT(strstr(mi, "/tmp/ovl_u/mnt ") != NULL);
        TEST_ASSERT(strstr(mi, " - overlay overlay rw") != NULL);

        /* Precedence & non-dir lower shadowing */
        read_file_str("/tmp/ovl_u/mnt/shared.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "from-lo1") == 0);
        read_file_str("/tmp/ovl_u/mnt/only2.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "2") == 0);
        read_file_str("/tmp/ovl_u/mnt/only3.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "33") == 0);
        read_file_str("/tmp/ovl_u/mnt/sub/a.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "a1") == 0);
        read_file_str("/tmp/ovl_u/mnt/sub/b.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "b2") == 0);
        read_file_str("/tmp/ovl_u/mnt/sub/c.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "c3") == 0);
        struct stat st;
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/shadow_nd/hidden.txt", &st), ENOTDIR);

        /* Merged readdir deduplication + rewinddir + dup + small-buffer getdents64 + openat/fchdir */
        int tot = 0, dups = 0;
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "deep.txt", &tot, &dups) == 1);
        TEST_ASSERT(dups == 0 && tot == 6); /* ., .., deep.txt, a.txt, b.txt, c.txt */
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "a.txt", NULL, NULL) == 1);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "b.txt", NULL, NULL) == 1);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "c.txt", NULL, NULL) == 1);

        int sub_dfd = open("/tmp/ovl_u/mnt/sub", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        TEST_ASSERT(sub_dfd >= 0);
        /* Tiny getdents64 buffer must return EINVAL */
        char tiny[8];
        TEST_ASSERT_ERRNO(syscall(SYS_getdents64, sub_dfd, tiny, sizeof(tiny)), EINVAL);
        /* dup() + fdopendir + rewinddir() */
        int dup_dfd = dup(sub_dfd);
        TEST_ASSERT(dup_dfd >= 0);
        DIR *dd = fdopendir(dup_dfd);
        TEST_ASSERT(dd != NULL);
        int cnt1 = 0;
        while (readdir(dd) != NULL) cnt1++;
        TEST_ASSERT(cnt1 == 6);
        /* Create new file in upper then rewinddir() -> must see 7 entries! */
        int nf = openat(sub_dfd, "new_up.txt", O_WRONLY | O_CREAT | O_EXCL, 0644);
        TEST_ASSERT(nf >= 0 && write(nf, "up", 2) == 2);
        close(nf);
        rewinddir(dd);
        int cnt2 = 0, saw_new = 0;
        struct dirent *de;
        while ((de = readdir(dd)) != NULL) {
            cnt2++;
            if (strcmp(de->d_name, "new_up.txt") == 0) saw_new = 1;
        }
        closedir(dd);
        TEST_ASSERT(cnt2 == 7 && saw_new == 1);

        /* openat(lower-backed dirfd, upper file) and fchdir(dirfd) + getcwd() */
        int rf = openat(sub_dfd, "new_up.txt", O_RDONLY);
        TEST_ASSERT(rf >= 0);
        memset(buf, 0, sizeof(buf));
        TEST_ASSERT(read(rf, buf, sizeof(buf) - 1) == 2 && strcmp(buf, "up") == 0);
        close(rf);

        TEST_ASSERT(fchdir(sub_dfd) == 0);
        char cwdbuf[256] = {0};
        TEST_ASSERT(getcwd(cwdbuf, sizeof(cwdbuf)) != NULL);
        TEST_ASSERT(strcmp(cwdbuf, "/tmp/ovl_u/mnt/sub") == 0);
        read_file_str("b.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "b2") == 0);
        read_file_str("new_up.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "up") == 0);
        TEST_ASSERT(chdir("/") == 0);
        close(sub_dfd);

        /* D. Copy-up on write & metadata mutations (without mutating lowers!) */
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt/only2.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        int afd = open("/tmp/ovl_u/mnt/only2.txt", O_WRONLY | O_APPEND);
        TEST_ASSERT(afd >= 0 && write(afd, "-app", 4) == 4);
        close(afd);
        read_file_str("/tmp/ovl_u/mnt/only2.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "2-app") == 0);
        read_file_str("/tmp/ovl_u/lo2/only2.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "2") == 0);

        int tfd = open("/tmp/ovl_u/mnt/shared.txt", O_WRONLY | O_TRUNC);
        TEST_ASSERT(tfd >= 0 && write(tfd, "trunc", 5) == 5);
        close(tfd);
        read_file_str("/tmp/ovl_u/mnt/shared.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "trunc") == 0);
        read_file_str("/tmp/ovl_u/lo1/shared.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "from-lo1") == 0);

        int rwfd = open("/tmp/ovl_u/mnt/only3.txt", O_RDWR);
        TEST_ASSERT(rwfd >= 0);
        memset(buf, 0, sizeof(buf));
        TEST_ASSERT(read(rwfd, buf, 2) == 2 && strcmp(buf, "33") == 0);
        TEST_ASSERT(lseek(rwfd, 0, SEEK_SET) == 0 && write(rwfd, "9", 1) == 1);
        close(rwfd);
        read_file_str("/tmp/ovl_u/mnt/only3.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "93") == 0);
        read_file_str("/tmp/ovl_u/lo3/only3.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "33") == 0);

        TEST_ASSERT(chmod("/tmp/ovl_u/mnt/sub/b.txt", 0751) == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/sub/b.txt", &st) == 0 && (st.st_mode & 0777) == 0751);
        TEST_ASSERT(stat("/tmp/ovl_u/lo2/sub/b.txt", &st) == 0 && (st.st_mode & 0777) != 0751);

        TEST_ASSERT(truncate("/tmp/ovl_u/mnt/sub/c.txt", 1) == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/sub/c.txt", &st) == 0 && st.st_size == 1);
        TEST_ASSERT(stat("/tmp/ovl_u/lo3/sub/c.txt", &st) == 0 && st.st_size == 2);

        struct timespec uts[2] = { { 1234567, 0 }, { 1234567, 0 } };
        TEST_ASSERT(utimensat(AT_FDCWD, "/tmp/ovl_u/mnt/sub/a.txt", uts, 0) == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/sub/a.txt", &st) == 0 && st.st_mtime == 1234567);
        TEST_ASSERT(stat("/tmp/ovl_u/lo1/sub/a.txt", &st) == 0 && st.st_mtime != 1234567);

        TEST_ASSERT(link("/tmp/ovl_u/mnt/only1.txt", "/tmp/ovl_u/mnt/linked1.txt") == 0);
        read_file_str("/tmp/ovl_u/mnt/linked1.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "1") == 0);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/linked1.txt") == 0);

        /* E. Whiteout on unlink, re-create, rmdir non-empty check, rmdir -> mkdir opaque */
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/only2.txt") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/only2.txt", &st), ENOENT);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt/only2.txt", O_RDONLY), ENOENT);
        TEST_ASSERT_ERRNO(access("/tmp/ovl_u/mnt/only2.txt", F_OK), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt", "only2.txt", NULL, NULL) == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/lo2/only2.txt", &st) == 0); /* lower intact */
        TEST_ASSERT_ERRNO(unlink("/tmp/ovl_u/mnt/only2.txt"), ENOENT);
        TEST_ASSERT_ERRNO(unlink("/tmp/ovl_u/mnt/sub"), EISDIR);

        /* Re-create whited-out file */
        create_file_str("/tmp/ovl_u/mnt/only2.txt", "reborn");
        read_file_str("/tmp/ovl_u/mnt/only2.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "reborn") == 0);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt", "only2.txt", NULL, NULL) == 1);

        /* Collision-free whiteout: guest creating w_only1.txt works without colliding */
        create_file_str("/tmp/ovl_u/mnt/w_only1.txt", "literal-w");
        read_file_str("/tmp/ovl_u/mnt/w_only1.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "literal-w") == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/only1.txt", &st) == 0);

        /* rmdir non-empty (lower still has files!) -> ENOTEMPTY */
        TEST_ASSERT_ERRNO(rmdir("/tmp/ovl_u/mnt/sub"), ENOTEMPTY);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/sub/deep.txt") == 0);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/sub/a.txt") == 0);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/sub/b.txt") == 0);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/sub/c.txt") == 0);
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/sub/new_up.txt") == 0);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "deep.txt", &tot, &dups) == 0 && tot == 2);
        TEST_ASSERT(rmdir("/tmp/ovl_u/mnt/sub") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/sub", &st), ENOENT);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/sub/deep.txt", &st), ENOENT);

        /* mkdir same dir -> OPAQUE (old lower children stay hidden!) */
        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt/sub", 0755) == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/sub/deep.txt", &st), ENOENT);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/sub/b.txt", &st), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "deep.txt", &tot, &dups) == 0 && tot == 2);
        create_file_str("/tmp/ovl_u/mnt/sub/fresh.txt", "opaque-new");
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt/sub", "fresh.txt", &tot, &dups) == 1 && tot == 3);

        /* F. Rename: file (leaves whiteout + RENAME_NOREPLACE), upper-only dir, lower dir -> EXDEV */
        TEST_ASSERT_ERRNO(syscall(SYS_renameat2, AT_FDCWD, "/tmp/ovl_u/mnt/only1.txt",
                                  AT_FDCWD, "/tmp/ovl_u/mnt/only3.txt", 1 /* RENAME_NOREPLACE */), EEXIST);
        TEST_ASSERT(rename("/tmp/ovl_u/mnt/only1.txt", "/tmp/ovl_u/mnt/renamed1.txt") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/only1.txt", &st), ENOENT);
        read_file_str("/tmp/ovl_u/mnt/renamed1.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "1") == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/lo1/only1.txt", &st) == 0);

        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt/updir", 0755) == 0);
        create_file_str("/tmp/ovl_u/mnt/updir/u.txt", "upper-only");
        TEST_ASSERT(rename("/tmp/ovl_u/mnt/updir", "/tmp/ovl_u/mnt/updir2") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/updir", &st), ENOENT);
        read_file_str("/tmp/ovl_u/mnt/updir2/u.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "upper-only") == 0);

        TEST_ASSERT_ERRNO(rename("/tmp/ovl_u/mnt/lodir", "/tmp/ovl_u/mnt/lodir2"), EXDEV);

        /* G. Symlinks in lower & upper stay jailed inside virtual root; follow-symlink copy-up */
        read_file_str("/tmp/ovl_u/mnt/sym_abs", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
        read_file_str("/tmp/ovl_u/mnt/sym_esc", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt/sym_abs", O_WRONLY | O_NOFOLLOW), ELOOP);
        TEST_ASSERT(symlink("/etc/os-release", "/tmp/ovl_u/mnt/sym_up") == 0);
        read_file_str("/tmp/ovl_u/mnt/sym_up", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);

        create_file_str("/tmp/ovl_u/lo2/sym_tgt.txt", "lo-tgt");
        TEST_ASSERT(symlink("/tmp/ovl_u/mnt/sym_tgt.txt", "/tmp/ovl_u/lo1/sym_to_tgt") == 0);
        int sfd = open("/tmp/ovl_u/mnt/sym_to_tgt", O_WRONLY | O_APPEND);
        TEST_ASSERT(sfd >= 0 && write(sfd, "+mod", 4) == 4);
        close(sfd);
        read_file_str("/tmp/ovl_u/mnt/sym_tgt.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "lo-tgt+mod") == 0);
        read_file_str("/tmp/ovl_u/lo2/sym_tgt.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "lo-tgt") == 0);

        /* Dangling symlink O_CREAT creates target; O_CREAT|O_EXCL returns EEXIST */
        TEST_ASSERT(symlink("/tmp/ovl_u/mnt/dangling_dst.txt", "/tmp/ovl_u/lo1/sym_dang") == 0);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt/sym_dang", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        int dfd = open("/tmp/ovl_u/mnt/sym_dang", O_WRONLY | O_CREAT, 0644);
        TEST_ASSERT(dfd >= 0 && write(dfd, "created-via-dang", 16) == 16);
        close(dfd);
        read_file_str("/tmp/ovl_u/mnt/dangling_dst.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "created-via-dang") == 0);

        /* Type replacement: lower file -> unlink -> mkdir -> rmdir stays hidden; lower dir -> rmdir -> reg file */
        create_file_str("/tmp/ovl_u/lo1/morph_f", "orig-reg");
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/morph_f") == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt/morph_f", 0755) == 0);
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/morph_f", &st) == 0 && S_ISDIR(st.st_mode));
        TEST_ASSERT(rmdir("/tmp/ovl_u/mnt/morph_f") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/morph_f", &st), ENOENT);

        TEST_ASSERT(mkdir("/tmp/ovl_u/lo2/morph_d", 0755) == 0);
        create_file_str("/tmp/ovl_u/lo2/morph_d/child.txt", "c");
        TEST_ASSERT(unlink("/tmp/ovl_u/mnt/morph_d/child.txt") == 0);
        TEST_ASSERT(rmdir("/tmp/ovl_u/mnt/morph_d") == 0);
        create_file_str("/tmp/ovl_u/mnt/morph_d", "now-a-file");
        TEST_ASSERT(stat("/tmp/ovl_u/mnt/morph_d", &st) == 0 && S_ISREG(st.st_mode));
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_u/mnt/morph_d/child.txt", &st), ENOTDIR);

        /* RENAME_EXCHANGE on two lower files copies both up without mutating lowers */
        create_file_str("/tmp/ovl_u/lo1/ex_a.txt", "AAA");
        create_file_str("/tmp/ovl_u/lo2/ex_b.txt", "BBB");
        TEST_ASSERT(syscall(SYS_renameat2, AT_FDCWD, "/tmp/ovl_u/mnt/ex_a.txt",
                            AT_FDCWD, "/tmp/ovl_u/mnt/ex_b.txt", 2 /* RENAME_EXCHANGE */) == 0);
        read_file_str("/tmp/ovl_u/mnt/ex_a.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "BBB") == 0);
        read_file_str("/tmp/ovl_u/mnt/ex_b.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "AAA") == 0);
        read_file_str("/tmp/ovl_u/lo1/ex_a.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "AAA") == 0);
        read_file_str("/tmp/ovl_u/lo2/ex_b.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "BBB") == 0);

        /* Large directory (> 600 merged entries) exercises htab + dir buffer growth & pagination */
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo1/big", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_u/lo2/big", 0755) == 0);
        for (int i = 0; i < 400; i++) {
            char pbuf[128];
            snprintf(pbuf, sizeof(pbuf), "/tmp/ovl_u/lo1/big/f_%04d", i);
            create_file_str(pbuf, "1");
            snprintf(pbuf, sizeof(pbuf), "/tmp/ovl_u/lo2/big/f_%04d", i + 250);
            create_file_str(pbuf, "2");
        }
        /* Delete 10 entries across the overlap range */
        for (int i = 245; i < 255; i++) {
            char pbuf[128];
            snprintf(pbuf, sizeof(pbuf), "/tmp/ovl_u/mnt/big/f_%04d", i);
            TEST_ASSERT(unlink(pbuf) == 0);
        }
        /* Expected unique entries: ., .. + 0..649 (650) - 10 deleted = 642 */
        DIR *bd = opendir("/tmp/ovl_u/mnt/big");
        TEST_ASSERT(bd != NULL);
        int big_cnt = 0;
        while ((de = readdir(bd)) != NULL) big_cnt++;
        closedir(bd);
        TEST_ASSERT(big_cnt == 642);

        /* Closed dirfd reuse aliasing guard: reused fd for /etc must NOT serve stale overlay entries */
        int alias_fd = open("/tmp/ovl_u/mnt/sub", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        TEST_ASSERT(alias_fd >= 0);
        char gbuf[256];
        TEST_ASSERT(syscall(SYS_getdents64, alias_fd, gbuf, sizeof(gbuf)) > 0);
        close(alias_fd);
        int etc_fd = open("/etc", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        TEST_ASSERT(etc_fd >= 0);
        DIR *ed = fdopendir(etc_fd);
        TEST_ASSERT(ed != NULL);
        int saw_osrel = 0, saw_fresh = 0;
        while ((de = readdir(ed)) != NULL) {
            if (strcmp(de->d_name, "os-release") == 0) saw_osrel = 1;
            if (strcmp(de->d_name, "fresh.txt") == 0) saw_fresh = 1;
        }
        closedir(ed);
        TEST_ASSERT(saw_osrel == 1 && saw_fresh == 0);

        /* MS_BIND clone + MS_REMOUNT RO/RW + umount refcount survival */
        TEST_ASSERT(mkdir("/tmp/ovl_u/mnt_bind", 0755) == 0);
        TEST_ASSERT(mount("/tmp/ovl_u/mnt", "/tmp/ovl_u/mnt_bind", NULL, MS_BIND, NULL) == 0);
        TEST_ASSERT(mount(NULL, "/tmp/ovl_u/mnt", NULL, MS_REMOUNT | MS_RDONLY, NULL) == 0);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt/ro_test", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT(mount(NULL, "/tmp/ovl_u/mnt", NULL, MS_REMOUNT, NULL) == 0);
        create_file_str("/tmp/ovl_u/mnt/rw_again", "ok");
        read_file_str("/tmp/ovl_u/mnt_bind/rw_again", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "ok") == 0);

        /* H. Clean upperdir invariant: ZERO .wh* or .jx_* files anywhere in upperdir! */
        assert_upper_clean_rec("/tmp/ovl_u/up");

        /* I. Read-only overlay (no upperdir) */
        TEST_ASSERT(mount("overlay", "/tmp/ovl_u/mnt_ro", "overlay", MS_NOSUID | MS_NODEV,
                          "lowerdir=/tmp/ovl_u/lo1:/tmp/ovl_u/lo2,userxattr") == 0);
        read_file_str("/tmp/ovl_u/mnt_ro/shared.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "from-lo1") == 0);
        read_file_str("/tmp/ovl_u/mnt_ro/only2.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "2") == 0);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_u/mnt_ro", "only2.txt", NULL, &dups) == 1 && dups == 0);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt_ro/only2.txt", O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt_ro/new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/ovl_u/mnt_ro/only2.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        TEST_ASSERT_ERRNO(mkdir("/tmp/ovl_u/mnt_ro/nd", 0755), EROFS);
        TEST_ASSERT_ERRNO(unlink("/tmp/ovl_u/mnt_ro/only2.txt"), EROFS);
        TEST_ASSERT_ERRNO(chmod("/tmp/ovl_u/mnt_ro/only2.txt", 0600), EROFS);
        TEST_ASSERT_ERRNO(truncate("/tmp/ovl_u/mnt_ro/only2.txt", 0), EROFS);
        TEST_ASSERT_ERRNO(rename("/tmp/ovl_u/mnt_ro/only2.txt", "/tmp/ovl_u/mnt_ro/x"), EROFS);
        TEST_ASSERT_ERRNO(symlink("/etc", "/tmp/ovl_u/mnt_ro/s"), EROFS);
        TEST_ASSERT_ERRNO(access("/tmp/ovl_u/mnt_ro/only2.txt", W_OK), EROFS);
        TEST_ASSERT_ERRNO(mount(NULL, "/tmp/ovl_u/mnt_ro", NULL, MS_REMOUNT, NULL), EROFS);

        /* Clean unmount: unmounting mnt keeps mnt_bind alive until mnt_bind is also unmounted */
        TEST_ASSERT(umount2("/tmp/ovl_u/mnt_ro", 0) == 0);
        TEST_ASSERT(umount2("/tmp/ovl_u/mnt", 0) == 0);
        read_file_str("/tmp/ovl_u/mnt_bind/rw_again", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "ok") == 0);
        TEST_ASSERT(umount2("/tmp/ovl_u/mnt_bind", 0) == 0);
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_bwrap_tmp_overlay_check(void) {
    char buf[256] = {0};
    read_file_str("/mnt/shared.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "lo1-wins") == 0);
    read_file_str("/mnt/only1.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo1") == 0);
    read_file_str("/mnt/only2.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo2") == 0);

    int dups = 0;
    TEST_ASSERT(dir_has_entry("/mnt", "shared.txt", NULL, &dups) == 1 && dups == 0);
    TEST_ASSERT(dir_has_entry("/mnt", "only1.txt", NULL, NULL) == 1);
    TEST_ASSERT(dir_has_entry("/mnt", "only2.txt", NULL, NULL) == 1);

    /* Copy-up write + create + unlink whiteout + rmdir/mkdir opaque */
    int fd = open("/mnt/only2.txt", O_WRONLY | O_APPEND);
    TEST_ASSERT(fd >= 0 && write(fd, "+up", 3) == 3);
    close(fd);
    read_file_str("/mnt/only2.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo2+up") == 0);

    create_file_str("/mnt/created.txt", "tmp-ovl");
    TEST_ASSERT(unlink("/mnt/only1.txt") == 0);
    struct stat st;
    TEST_ASSERT_ERRNO(stat("/mnt/only1.txt", &st), ENOENT);
    TEST_ASSERT(dir_has_entry("/mnt", "only1.txt", NULL, NULL) == 0);

    TEST_ASSERT_ERRNO(rmdir("/mnt/sub"), ENOTEMPTY);
    TEST_ASSERT(unlink("/mnt/sub/old.txt") == 0);
    TEST_ASSERT(rmdir("/mnt/sub") == 0);
    TEST_ASSERT(mkdir("/mnt/sub", 0755) == 0);
    TEST_ASSERT_ERRNO(stat("/mnt/sub/old.txt", &st), ENOENT);
    create_file_str("/mnt/sub/new.txt", "ok");
    TEST_ASSERT(dir_has_entry("/mnt/sub", "old.txt", NULL, NULL) == 0);
    TEST_ASSERT(dir_has_entry("/mnt/sub", "new.txt", NULL, NULL) == 1);

    TEST_ASSERT_ERRNO(rename("/mnt/lodir", "/mnt/lodir2"), EXDEV);

    char mi[4096] = {0};
    read_file_str("/proc/self/mountinfo", mi, sizeof(mi));
    TEST_ASSERT(strstr(mi, " /mnt ") != NULL && strstr(mi, " - overlay overlay rw") != NULL);

    printf("BWRAP_TMP_OVERLAY_OK\n");
    return 0;
}

static int run_bwrap_rw_overlay_check(void) {
    char buf[256] = {0};
    read_file_str("/mnt/shared.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "lo1-wins") == 0);
    read_file_str("/mnt/only2.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo2") == 0);

    create_file_str("/mnt/from_bwrap.txt", "persisted-in-upper");
    int fd = open("/mnt/shared.txt", O_WRONLY | O_TRUNC);
    TEST_ASSERT(fd >= 0 && write(fd, "edited-shared", 13) == 13);
    close(fd);
    TEST_ASSERT(unlink("/mnt/only1.txt") == 0);
    struct stat st;
    TEST_ASSERT_ERRNO(stat("/mnt/only1.txt", &st), ENOENT);

    TEST_ASSERT(unlink("/mnt/sub/old.txt") == 0);
    TEST_ASSERT(rmdir("/mnt/sub") == 0);
    TEST_ASSERT(mkdir("/mnt/sub", 0755) == 0);
    create_file_str("/mnt/sub/after.txt", "after-opq");
    TEST_ASSERT_ERRNO(stat("/mnt/sub/old.txt", &st), ENOENT);

    printf("BWRAP_RW_OVERLAY_OK\n");
    return 0;
}

static int run_bwrap_ro_overlay_check(void) {
    char buf[256] = {0};
    read_file_str("/mnt/shared.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "lo1-wins") == 0);
    read_file_str("/mnt/only1.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo1") == 0);
    read_file_str("/mnt/only2.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "from-lo2") == 0);
    int dups = 0;
    TEST_ASSERT(dir_has_entry("/mnt", "only2.txt", NULL, &dups) == 1 && dups == 0);

    TEST_ASSERT_ERRNO(open("/mnt/only2.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/mnt/new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/mnt/nd", 0755), EROFS);
    TEST_ASSERT_ERRNO(unlink("/mnt/only1.txt"), EROFS);
    TEST_ASSERT_ERRNO(chmod("/mnt/only1.txt", 0600), EROFS);
    TEST_ASSERT_ERRNO(access("/mnt/only1.txt", W_OK), EROFS);

    char mi[4096] = {0};
    read_file_str("/proc/self/mountinfo", mi, sizeof(mi));
    TEST_ASSERT(strstr(mi, " /mnt ") != NULL && strstr(mi, " - overlay overlay ro") != NULL);

    printf("BWRAP_RO_OVERLAY_OK\n");
    return 0;
}

static int run_ovl_exec_check(const char *expect_exe) {
    char exe[256] = {0};
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    TEST_ASSERT(n > 0 && strcmp(exe, expect_exe) == 0);
    return 0;
}

static int run_ovl_post_unmount_exec(void) {
    /* Mount a fresh overlay after execve() from a process that unmounted its last overlay
     * while g_ovl_dirs held allocated buffers -> proves ovl_on_exec() left zero dangling pointers. */
    TEST_ASSERT(mkdir("/tmp/ovl_pe", 0755) == 0 || errno == EEXIST);
    TEST_ASSERT(mount("tmpfs", "/tmp/ovl_pe", "tmpfs", 0, "mode=0755") == 0);
    TEST_ASSERT(mkdir("/tmp/ovl_pe/lo", 0755) == 0);
    TEST_ASSERT(mkdir("/tmp/ovl_pe/up", 0755) == 0);
    TEST_ASSERT(mkdir("/tmp/ovl_pe/wk", 0755) == 0);
    TEST_ASSERT(mkdir("/tmp/ovl_pe/mnt", 0755) == 0);
    create_file_str("/tmp/ovl_pe/lo/a.txt", "post-exec-ovl");
    TEST_ASSERT(mount("overlay", "/tmp/ovl_pe/mnt", "overlay", 0,
                      "lowerdir=/tmp/ovl_pe/lo,upperdir=/tmp/ovl_pe/up,workdir=/tmp/ovl_pe/wk") == 0);
    TEST_ASSERT(dir_has_entry("/tmp/ovl_pe/mnt", "a.txt", NULL, NULL) == 1);
    TEST_ASSERT(umount2("/tmp/ovl_pe/mnt", 0) == 0);
    return 0;
}

static void copy_file_bin(const char *src, const char *dst) {
    int ifd = open(src, O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(ifd >= 0);
    int ofd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0755);
    TEST_ASSERT(ofd >= 0);
    char buf[8192];
    for (;;) {
        ssize_t n = read(ifd, buf, sizeof(buf));
        TEST_ASSERT(n >= 0);
        if (n == 0) break;
        ssize_t off = 0;
        while (off < n) {
            ssize_t w = write(ofd, buf + off, (size_t)(n - off));
            TEST_ASSERT(w > 0);
            off += w;
        }
    }
    close(ifd);
    close(ofd);
}

struct ovl_mt_dethread_ctx {
    volatile int ready;
    volatile int stop;
};

static void *ovl_dethread_worker(void *arg) {
    struct ovl_mt_dethread_ctx *ctx = (struct ovl_mt_dethread_ctx *)arg;
    __atomic_fetch_add(&ctx->ready, 1, __ATOMIC_RELEASE);
    while (!__atomic_load_n(&ctx->stop, __ATOMIC_ACQUIRE)) {
        DIR *d = opendir("/tmp/ovl_dt/mnt");
        if (d) {
            while (readdir(d) != NULL) {}
            closedir(d);
        }
        int fd = open("/tmp/ovl_dt/mnt/f.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            if (write(fd, "x", 1) < 0) {}
            close(fd);
        }
        (void)unlink("/tmp/ovl_dt/mnt/f.txt");
    }
    return NULL;
}

/* Red-team OverlayFS hardening regressions: symlink jail across multi-lower/pre-populated upper,
 * whiteout non-resurrection on failed O_CREAT, O_RDONLY|O_TRUNC, O_RDONLY dir open + 64B streaming,
 * same-path/opaque-dir/cross-bind rename, overlay execve (lower & copied-up), atomic multi-proc copy-up,
 * post-unmount execve dir-buffer hygiene, and concurrent unmount+dethread execve. */
static void test_overlay_redteam_edges(void) {
    pid_t p = fork();
    if (p == 0) {
        TEST_ASSERT(unshare(CLONE_NEWUSER | CLONE_NEWNS) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("tmpfs", "/tmp/ovl_rt", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755") == 0);

        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo2", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/up", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/wk", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/mnt", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/mnt2", 0755) == 0);

        /* 1. Multi-lower symlink jail escape & dir-over-file fixtures */
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/esc_dir", 0755) == 0);
        TEST_ASSERT(symlink("/etc", "/tmp/ovl_rt/lo2/esc_dir") == 0);

        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/nest", 0755) == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/nest/d", 0755) == 0);
        TEST_ASSERT(symlink("/etc", "/tmp/ovl_rt/lo2/nest") == 0);

        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/dir_over_reg", 0755) == 0);
        create_file_str("/tmp/ovl_rt/lo2/dir_over_reg", "regular-in-lo2");

        /* Pre-populated upper dir over lower symlink (no opaque marker!) */
        TEST_ASSERT(mkdir("/tmp/ovl_rt/up/pre_dir", 0755) == 0);
        TEST_ASSERT(symlink("/etc", "/tmp/ovl_rt/lo1/pre_dir") == 0);

        /* Lower dir to be replaced by upper symlink; lower symlink to be replaced by upper dir */
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/sym_over_dir", 0755) == 0);
        create_file_str("/tmp/ovl_rt/lo1/sym_over_dir/secret.txt", "lo-secret");
        TEST_ASSERT(symlink("/etc", "/tmp/ovl_rt/lo1/dir_over_sym") == 0);

        /* Dangling symlinks, whiteout resurrection, O_RDONLY|O_TRUNC, rename, symlink metadata, exec */
        TEST_ASSERT(symlink("/tmp/ovl_rt/mnt/never_exists", "/tmp/ovl_rt/lo1/dang_unlink") == 0);
        TEST_ASSERT(symlink("/tmp/ovl_rt/mnt/created_by_dang", "/tmp/ovl_rt/lo1/dang_creat") == 0);
        create_file_str("/tmp/ovl_rt/lo1/ghost.txt", "do-not-resurrect");
        create_file_str("/tmp/ovl_rt/lo1/ro_trunc.txt", "keep-in-lower");
        create_file_str("/tmp/ovl_rt/lo1/same.txt", "same-data");
        create_file_str("/tmp/ovl_rt/lo1/ov_dst.txt", "old-lower-dst");
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/wh_dir", 0755) == 0);
        create_file_str("/tmp/ovl_rt/lo1/wh_dir/old_hidden.txt", "must-stay-hidden");
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo1/sub", 0755) == 0);
        create_file_str("/tmp/ovl_rt/lo1/sub/f1.txt", "1");
        TEST_ASSERT(mkdir("/tmp/ovl_rt/lo2/sub", 0755) == 0);
        create_file_str("/tmp/ovl_rt/lo2/sub/f2.txt", "2");
        TEST_ASSERT(symlink("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/lo1/lo_sym") == 0);
        copy_file_bin("/bin/test_mount", "/tmp/ovl_rt/lo1/bin_lo");
        copy_file_bin("/bin/test_mount", "/tmp/ovl_rt/lo1/bin_up");
        /* 64 KiB file for multi-process atomic copy-up race test */
        {
            int bfd = open("/tmp/ovl_rt/lo1/race64k.bin", O_WRONLY | O_CREAT | O_TRUNC, 0644);
            TEST_ASSERT(bfd >= 0);
            char blk[4096];
            memset(blk, 'Z', sizeof(blk));
            for (int i = 0; i < 16; i++) TEST_ASSERT(write(bfd, blk, sizeof(blk)) == (ssize_t)sizeof(blk));
            close(bfd);
        }

        TEST_ASSERT(mount("overlay", "/tmp/ovl_rt/mnt", "overlay", MS_NOSUID | MS_NODEV,
                          "lowerdir=/tmp/ovl_rt/lo1:/tmp/ovl_rt/lo2,"
                          "upperdir=/tmp/ovl_rt/up,workdir=/tmp/ovl_rt/wk,userxattr") == 0);

        struct stat st;
        char buf[256] = {0};
        int tot = 0, dups = 0;

        /* Verify ZERO host jail escape & ZERO spurious ENOTDIR on multi-lower dir-over-symlink/file */
        TEST_ASSERT_ERRNO(open("/tmp/ovl_rt/mnt/esc_dir/passwd", O_RDONLY), ENOENT);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/esc_dir/os-release", &st), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_rt/mnt/esc_dir", "passwd", &tot, &dups) == 0 && tot == 2 && dups == 0);
        TEST_ASSERT(rmdir("/tmp/ovl_rt/mnt/esc_dir") == 0);

        TEST_ASSERT_ERRNO(open("/tmp/ovl_rt/mnt/nest/d/passwd", O_RDONLY), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_rt/mnt/nest/d", "passwd", &tot, &dups) == 0 && tot == 2 && dups == 0);

        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/dir_over_reg/missing", &st), ENOENT);
        create_file_str("/tmp/ovl_rt/mnt/dir_over_reg/new.txt", "created-in-dir");
        read_file_str("/tmp/ovl_rt/mnt/dir_over_reg/new.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "created-in-dir") == 0);

        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/pre_dir/os-release", &st), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_rt/mnt/pre_dir", "os-release", &tot, &dups) == 0 && tot == 2 && dups == 0);

        /* Upper symlink shadowing lower dir, and upper dir shadowing lower symlink */
        TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/sym_over_dir/secret.txt") == 0);
        TEST_ASSERT(rmdir("/tmp/ovl_rt/mnt/sym_over_dir") == 0);
        TEST_ASSERT(symlink("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/mnt/sym_over_dir") == 0);
        read_file_str("/tmp/ovl_rt/mnt/sym_over_dir", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "same-data") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/sym_over_dir/secret.txt", &st), ENOTDIR);

        TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/dir_over_sym") == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/mnt/dir_over_sym", 0755) == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/dir_over_sym/os-release", &st), ENOENT);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_rt/mnt/dir_over_sym", "os-release", &tot, &dups) == 0 && tot == 2);

        /* Dangling symlink unlink + O_CREAT / O_CREAT|O_EXCL */
        TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/dang_unlink") == 0);
        TEST_ASSERT_ERRNO(lstat("/tmp/ovl_rt/mnt/dang_unlink", &st), ENOENT);
        TEST_ASSERT(lstat("/tmp/ovl_rt/lo1/dang_unlink", &st) == 0 && S_ISLNK(st.st_mode));
        TEST_ASSERT_ERRNO(open("/tmp/ovl_rt/mnt/dang_creat", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
        int dc = open("/tmp/ovl_rt/mnt/dang_creat", O_WRONLY | O_CREAT, 0644);
        TEST_ASSERT(dc >= 0 && write(dc, "via-dang", 8) == 8);
        close(dc);
        read_file_str("/tmp/ovl_rt/mnt/created_by_dang", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "via-dang") == 0);

        /* Whiteout non-resurrection on failing open(O_CREAT|O_DIRECTORY) -> then O_CREAT|O_EXCL succeeds */
        TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/ghost.txt") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/ghost.txt", &st), ENOENT);
        int bad_oc = open("/tmp/ovl_rt/mnt/ghost.txt", O_WRONLY | O_CREAT | O_DIRECTORY, 0644);
        TEST_ASSERT(bad_oc < 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/ghost.txt", &st), ENOENT);
        int good_oc = open("/tmp/ovl_rt/mnt/ghost.txt", O_WRONLY | O_CREAT | O_EXCL, 0644);
        TEST_ASSERT(good_oc >= 0 && write(good_oc, "reborn-ok", 9) == 9);
        close(good_oc);
        read_file_str("/tmp/ovl_rt/mnt/ghost.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "reborn-ok") == 0);

        /* O_RDONLY | O_TRUNC copies up truncated 0-byte file without mutating lower */
        int rtfd = open("/tmp/ovl_rt/mnt/ro_trunc.txt", O_RDONLY | O_TRUNC);
        TEST_ASSERT(rtfd >= 0);
        close(rtfd);
        TEST_ASSERT(stat("/tmp/ovl_rt/mnt/ro_trunc.txt", &st) == 0 && st.st_size == 0);
        read_file_str("/tmp/ovl_rt/lo1/ro_trunc.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "keep-in-lower") == 0);

        /* openat(dir, O_RDONLY) WITHOUT O_DIRECTORY + 64B multi-call getdents64 + dup2/dup3 + fchdir + getcwd */
        create_file_str("/tmp/ovl_rt/mnt/sub/f3.txt", "3");
        int dfd = openat(AT_FDCWD, "/tmp/ovl_rt/mnt/sub", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(dfd >= 0);
        int d2 = dup2(dfd, 48);
        TEST_ASSERT(d2 == 48);
        int d3 = dup3(d2, 49, O_CLOEXEC);
        TEST_ASSERT(d3 == 49);
        int seen_f1 = 0, seen_f2 = 0, seen_f3 = 0, total_ents = 0, calls = 0;
        for (;;) {
            char small[64];
            long nr = syscall(SYS_getdents64, d3, small, sizeof(small));
            TEST_ASSERT(nr >= 0);
            if (nr == 0) break;
            calls++;
            for (long off = 0; off < nr; ) {
                struct { uint64_t ino; int64_t doff; uint16_t reclen; uint8_t type; char name[]; } *de =
                    (void *)(small + off);
                total_ents++;
                if (strcmp(de->name, "f1.txt") == 0) seen_f1++;
                if (strcmp(de->name, "f2.txt") == 0) seen_f2++;
                if (strcmp(de->name, "f3.txt") == 0) seen_f3++;
                off += de->reclen;
            }
        }
        TEST_ASSERT(calls >= 2 && total_ents == 5 && seen_f1 == 1 && seen_f2 == 1 && seen_f3 == 1);
        TEST_ASSERT(fchdir(d2) == 0);
        char cwd[256] = {0};
        TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, "/tmp/ovl_rt/mnt/sub") == 0);
        int rf = openat(d2, "f2.txt", O_RDONLY);
        TEST_ASSERT(rf >= 0);
        memset(buf, 0, sizeof(buf));
        TEST_ASSERT(read(rf, buf, sizeof(buf) - 1) == 1 && buf[0] == '2');
        close(rf);
        TEST_ASSERT(chdir("/") == 0);
        close(d3);
        close(d2);
        close(dfd);

        /* Rename edge cases: same-path, overwrite lower, upper-only dir over whited-out lower dir, cross-bind EXDEV */
        TEST_ASSERT(rename("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/mnt/same.txt") == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_renameat2, AT_FDCWD, "/tmp/ovl_rt/mnt/same.txt",
                                  AT_FDCWD, "/tmp/ovl_rt/mnt/same.txt", 1 /* RENAME_NOREPLACE */), EEXIST);
        create_file_str("/tmp/ovl_rt/mnt/ov_src.txt", "new-over-lower");
        TEST_ASSERT(rename("/tmp/ovl_rt/mnt/ov_src.txt", "/tmp/ovl_rt/mnt/ov_dst.txt") == 0);
        read_file_str("/tmp/ovl_rt/mnt/ov_dst.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "new-over-lower") == 0);
        read_file_str("/tmp/ovl_rt/lo1/ov_dst.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "old-lower-dst") == 0);

        TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/wh_dir/old_hidden.txt") == 0);
        TEST_ASSERT(rmdir("/tmp/ovl_rt/mnt/wh_dir") == 0);
        TEST_ASSERT(mkdir("/tmp/ovl_rt/mnt/up_src_dir", 0755) == 0);
        create_file_str("/tmp/ovl_rt/mnt/up_src_dir/fresh.txt", "from-up");
        TEST_ASSERT(rename("/tmp/ovl_rt/mnt/up_src_dir", "/tmp/ovl_rt/mnt/wh_dir") == 0);
        TEST_ASSERT_ERRNO(stat("/tmp/ovl_rt/mnt/wh_dir/old_hidden.txt", &st), ENOENT);
        read_file_str("/tmp/ovl_rt/mnt/wh_dir/fresh.txt", buf, sizeof(buf));
        TEST_ASSERT(strcmp(buf, "from-up") == 0);
        TEST_ASSERT(dir_has_entry("/tmp/ovl_rt/mnt/wh_dir", "old_hidden.txt", &tot, &dups) == 0 && tot == 3);

        TEST_ASSERT(mount("/tmp/ovl_rt/mnt", "/tmp/ovl_rt/mnt2", NULL, MS_BIND, NULL) == 0);
        TEST_ASSERT_ERRNO(rename("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/mnt2/same_x.txt"), EXDEV);
        TEST_ASSERT_ERRNO(link("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/mnt2/same_l.txt"), EXDEV);
        TEST_ASSERT_ERRNO(rename("/tmp/ovl_rt/mnt/same.txt", "/tmp/ovl_rt/outside.txt"), EXDEV);
        {
            /* OverlayFS linkat(AT_EMPTY_PATH): intra-overlay succeeds (copies up lower), cross-mount -> EXDEV */
            int ov_fd = open("/tmp/ovl_rt/mnt/same.txt", O_RDONLY);
            TEST_ASSERT(ov_fd >= 0);
            TEST_ASSERT(linkat(ov_fd, "", AT_FDCWD, "/tmp/ovl_rt/mnt/same_empty_lnk.txt", AT_EMPTY_PATH) == 0);
            TEST_ASSERT(stat("/tmp/ovl_rt/mnt/same_empty_lnk.txt", &st) == 0 && S_ISREG(st.st_mode));
            TEST_ASSERT_ERRNO(linkat(ov_fd, "", AT_FDCWD, "/tmp/ovl_rt/outside_empty_lnk.txt", AT_EMPTY_PATH), EXDEV);
            close(ov_fd);
            TEST_ASSERT(unlink("/tmp/ovl_rt/mnt/same_empty_lnk.txt") == 0);
        }
        TEST_ASSERT(umount2("/tmp/ovl_rt/mnt2", 0) == 0);

        /* utimensat(AT_SYMLINK_NOFOLLOW) and lchown on lower symlink copy up without mutating lower */
        struct stat lst_before;
        TEST_ASSERT(lstat("/tmp/ovl_rt/lo1/lo_sym", &lst_before) == 0);
        struct timespec sts[2] = { { 1111111, 0 }, { 1111111, 0 } };
        TEST_ASSERT(utimensat(AT_FDCWD, "/tmp/ovl_rt/mnt/lo_sym", sts, AT_SYMLINK_NOFOLLOW) == 0);
        TEST_ASSERT(lstat("/tmp/ovl_rt/mnt/lo_sym", &st) == 0 && S_ISLNK(st.st_mode) && st.st_mtime == 1111111);
        TEST_ASSERT(lstat("/tmp/ovl_rt/lo1/lo_sym", &st) == 0 && st.st_mtime == lst_before.st_mtime);
        TEST_ASSERT(lchown("/tmp/ovl_rt/mnt/lo_sym", getuid(), getgid()) == 0);

        /* execve() of lower-only binary AND copied-up upper binary inside overlay */
        pid_t ex1 = fork();
        if (ex1 == 0) {
            char *ea[] = { "/tmp/ovl_rt/mnt/bin_lo", "--ovl-exec-check", "/tmp/ovl_rt/mnt/bin_lo", NULL };
            execv("/tmp/ovl_rt/mnt/bin_lo", ea);
            _exit(127);
        }
        int est = 0;
        TEST_ASSERT(ex1 > 0 && waitpid(ex1, &est, 0) == ex1 && WIFEXITED(est) && WEXITSTATUS(est) == 0);

        TEST_ASSERT(chmod("/tmp/ovl_rt/mnt/bin_up", 0755) == 0); /* forces copy-up to upper */
        TEST_ASSERT(stat("/tmp/ovl_rt/up/bin_up", &st) == 0);
        pid_t ex2 = fork();
        if (ex2 == 0) {
            char *ea[] = { "/tmp/ovl_rt/mnt/bin_up", "--ovl-exec-check", "/tmp/ovl_rt/mnt/bin_up", NULL };
            execv("/tmp/ovl_rt/mnt/bin_up", ea);
            _exit(127);
        }
        TEST_ASSERT(ex2 > 0 && waitpid(ex2, &est, 0) == ex2 && WIFEXITED(est) && WEXITSTATUS(est) == 0);

        /* Multi-process concurrent copy-up race on 64 KiB lower file (atomic workdir staging) */
        pid_t kids[4];
        for (int i = 0; i < 4; i++) {
            kids[i] = fork();
            if (kids[i] == 0) {
                int rfd = open("/tmp/ovl_rt/mnt/race64k.bin", O_WRONLY | O_APPEND);
                if (rfd < 0) _exit(40 + i);
                if (write(rfd, "A", 1) != 1) _exit(50 + i);
                close(rfd);
                _exit(0);
            }
            TEST_ASSERT(kids[i] > 0);
        }
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(waitpid(kids[i], &est, 0) == kids[i] && WIFEXITED(est) && WEXITSTATUS(est) == 0);
        }
        TEST_ASSERT(stat("/tmp/ovl_rt/mnt/race64k.bin", &st) == 0 && st.st_size == 65536 + 4);
        TEST_ASSERT(stat("/tmp/ovl_rt/lo1/race64k.bin", &st) == 0 && st.st_size == 65536);

        assert_upper_clean_rec("/tmp/ovl_rt/up");

        /* Post-unmount execve() with allocated g_ovl_dirs[i].buf still present -> zero dangling munmap */
        pid_t pu = fork();
        if (pu == 0) {
            int keep_dfd = open("/tmp/ovl_rt/mnt/sub", O_RDONLY);
            TEST_ASSERT(keep_dfd >= 0);
            char gbuf[256];
            TEST_ASSERT(syscall(SYS_getdents64, keep_dfd, gbuf, sizeof(gbuf)) > 0);
            TEST_ASSERT(umount2("/tmp/ovl_rt/mnt", 0) == 0);
            char *ea[] = { "/bin/test_mount", "--ovl-post-unmount-exec", NULL };
            execv("/bin/test_mount", ea);
            _exit(127);
        }
        TEST_ASSERT(pu > 0 && waitpid(pu, &est, 0) == pu && WIFEXITED(est) && WEXITSTATUS(est) == 0);

        TEST_ASSERT(umount2("/tmp/ovl_rt/mnt", 0) == 0);

        /* Multithreaded unmount + dethread_siblings() execve (ovl_holds_lock() safety) */
        pid_t dt = fork();
        if (dt == 0) {
            TEST_ASSERT(mkdir("/tmp/ovl_dt", 0755) == 0 || errno == EEXIST);
            TEST_ASSERT(mount("tmpfs", "/tmp/ovl_dt", "tmpfs", 0, "mode=0755") == 0);
            TEST_ASSERT(mkdir("/tmp/ovl_dt/lo", 0755) == 0);
            TEST_ASSERT(mkdir("/tmp/ovl_dt/up", 0755) == 0);
            TEST_ASSERT(mkdir("/tmp/ovl_dt/wk", 0755) == 0);
            TEST_ASSERT(mkdir("/tmp/ovl_dt/mnt", 0755) == 0);
            create_file_str("/tmp/ovl_dt/lo/a.txt", "a");
            TEST_ASSERT(mount("overlay", "/tmp/ovl_dt/mnt", "overlay", 0,
                              "lowerdir=/tmp/ovl_dt/lo,upperdir=/tmp/ovl_dt/up,workdir=/tmp/ovl_dt/wk") == 0);
            struct ovl_mt_dethread_ctx dctx = { 0, 0 };
            pthread_t th[3];
            for (int i = 0; i < 3; i++) TEST_ASSERT(pthread_create(&th[i], NULL, ovl_dethread_worker, &dctx) == 0);
            while (__atomic_load_n(&dctx.ready, __ATOMIC_ACQUIRE) < 3) sched_yield();
            struct timespec ts = { 0, 5000000L };
            nanosleep(&ts, NULL);
            TEST_ASSERT(umount2("/tmp/ovl_dt/mnt", MNT_DETACH) == 0);
            char *ea[] = { "/bin/test_mount", "--ovl-post-unmount-exec", NULL };
            execv("/bin/test_mount", ea);
            _exit(127);
        }
        TEST_ASSERT(dt > 0 && waitpid(dt, &est, 0) == dt && WIFEXITED(est) && WEXITSTATUS(est) == 0);

        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_bwrap_overlay_steam_combo(void) {
    /* Combined end-to-end inside real bwrap --unshare-all --tmp-overlay under --deny-proc-net-tcp:
     * verify OverlayFS + synthetic /proc/net/tcp + Breakpad PTRACE_ATTACH/SEIZE guard coexist cleanly. */
    char buf[256] = {0};
    read_file_str("/mnt/shared.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "lo1-wins") == 0);
    create_file_str("/mnt/combo_up.txt", "combo-ok");
    TEST_ASSERT(unlink("/mnt/only1.txt") == 0);
    struct stat st;
    TEST_ASSERT_ERRNO(stat("/mnt/only1.txt", &st), ENOENT);

    /* Breakpad ptrace guard active inside overlay container */
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), EPERM);

    /* Synthetic /proc/net/tcp active under --deny-proc-net-tcp inside bwrap --unshare-all --tmp-overlay */
    TEST_ASSERT_ERRNO(open("/proc/net/udp", O_RDONLY | O_CLOEXEC), EACCES);
    int srv = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(srv >= 0);
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    TEST_ASSERT(bind(srv, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    TEST_ASSERT(listen(srv, 4) == 0);
    socklen_t slen = sizeof(sa);
    TEST_ASSERT(getsockname(srv, (struct sockaddr *)&sa, &slen) == 0);
    uint16_t port = ntohs(sa.sin_port);
    int cli = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(cli >= 0 && connect(cli, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    int acc = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
    TEST_ASSERT(acc >= 0);

    char tbuf[32768] = {0};
    read_file_str("/proc/net/tcp", tbuf, sizeof(tbuf));
    char want[32];
    snprintf(want, sizeof(want), "0100007F:%04X", (unsigned)port);
    TEST_ASSERT(strstr(tbuf, want) != NULL);

    close(acc);
    close(cli);
    close(srv);
    printf("BWRAP_OVERLAY_STEAM_COMBO_OK\n");
    return 0;
}

/* Verify --ro-root + -w <guest_path> write protection, ST_RDONLY statfs/fstatfs,
 * mountpoint dirent guards, symlink escapes, child/subpath binds, and virtual char devices. */
static int run_ro_root_check(int with_vinput) {
    char buf[16384];
    struct stat st;
    struct statfs sfs;
    struct statvfs svfs;

    /* 1. Writable scratch setup */
    create_file_str("/tmp/rw_src.txt", "hello-rw");
    read_file_str("/tmp/rw_src.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "hello-rw") == 0);

    /* 2. All mutating syscalls on RO root / system / /nix / /run / RO bind paths MUST fail EROFS */
    TEST_ASSERT_ERRNO(open("/wps_junk.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/etc/os-release", O_RDWR), EROFS);
    TEST_ASSERT_ERRNO(creat("/etc/wps_creat.txt", 0644), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/wps_dir", 0755), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/etc/wps_dir", 0755), EROFS);
    TEST_ASSERT_ERRNO(unlink("/etc/os-release"), EROFS);
    TEST_ASSERT_ERRNO(rmdir("/etc"), EROFS);
    TEST_ASSERT_ERRNO(rename("/etc/os-release", "/tmp/stolen"), EROFS);
    TEST_ASSERT_ERRNO(rename("/tmp/rw_src.txt", "/etc/injected"), EROFS);
    TEST_ASSERT_ERRNO(symlink("/tmp", "/wps_sym"), EROFS);
    TEST_ASSERT_ERRNO(link("/tmp/rw_src.txt", "/wps_hard"), EROFS);
    TEST_ASSERT_ERRNO(chmod("/etc/os-release", 0644), EROFS);
    TEST_ASSERT_ERRNO(truncate("/etc/os-release", 0), EROFS);
    TEST_ASSERT_ERRNO(access("/etc/os-release", W_OK), EROFS);
    TEST_ASSERT_ERRNO(access("/", W_OK), EROFS);
    TEST_ASSERT_ERRNO(open("/run/opengl-driver-junk", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/ro_nix_bind/junk", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/work/src/junk", O_WRONLY | O_CREAT, 0644), EROFS);

    /* AF_UNIX bind() on RO mount MUST fail EROFS; bind() on writable /run/user/0 MUST succeed */
    int ufd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(ufd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, "/wps_ro.sock");
    TEST_ASSERT_ERRNO(bind(ufd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1)), EROFS);
    strcpy(un.sun_path, "/run/user/0/rw_ok.sock");
    (void)unlink(un.sun_path);
    TEST_ASSERT(bind(ufd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1)) == 0);
    close(ufd);
    TEST_ASSERT(unlink("/run/user/0/rw_ok.sock") == 0);

    /* 3. Existing RO ancestor mkdir() MUST return EEXIST (required by QDir::mkpath / mkdir -p) */
    TEST_ASSERT_ERRNO(mkdir("/home", 0755), EEXIST);
    TEST_ASSERT_ERRNO(mkdir("/etc", 0755), EEXIST);
    TEST_ASSERT_ERRNO(mkdir("/var", 0755), EEXIST);

    /* 4. Writable mountpoints cannot be rmdir'd/renamed off RO parent (EROFS) or RW parent (EBUSY) */
    TEST_ASSERT_ERRNO(rmdir("/tmp"), EROFS);
    TEST_ASSERT_ERRNO(rmdir("/home/alice"), EROFS);
    TEST_ASSERT_ERRNO(rename("/home/alice", "/tmp/moved_alice"), EROFS);
    TEST_ASSERT_ERRNO(rename("/tmp/rw_src.txt", "/home/alice"), EROFS);
    TEST_ASSERT_ERRNO(rmdir("/home/alice/.ssh"), EBUSY);
    TEST_ASSERT_ERRNO(rename("/home/alice/.ssh", "/home/alice/ssh_moved"), EBUSY);
    TEST_ASSERT(chmod("/tmp", 01777) == 0);

    /* 5. statfs / fstatfs / statvfs / fstatvfs expose ST_RDONLY on RO mounts and clear it on RW mounts */
    TEST_ASSERT(statfs("/", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT(statfs("/etc", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT(statfs("/ro_nix_bind", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT(statfs("/work/src", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT(statvfs("/", &svfs) == 0 && (svfs.f_flag & ST_RDONLY) != 0);
    TEST_ASSERT(statvfs("/etc", &svfs) == 0 && (svfs.f_flag & ST_RDONLY) != 0);

    int rofd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(rofd >= 0);
    TEST_ASSERT(fstatfs(rofd, &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT(fstatvfs(rofd, &svfs) == 0 && (svfs.f_flag & ST_RDONLY) != 0);
    close(rofd);

    TEST_ASSERT(statfs("/tmp", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statfs("/home/alice", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statfs("/home/alice/.ssh", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statfs("/mnt/shared", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statfs("/run/user/0", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statfs("/work/out", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(statvfs("/tmp", &svfs) == 0 && (svfs.f_flag & ST_RDONLY) == 0);

    int rwfd = open("/tmp/rw_src.txt", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(rwfd >= 0);
    TEST_ASSERT(fstatfs(rwfd, &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
    TEST_ASSERT(fstatvfs(rwfd, &svfs) == 0 && (svfs.f_flag & ST_RDONLY) == 0);
    close(rwfd);

    /* 6. /proc/self/mountinfo shows RO root, RW -w mounts, and RO non-whitelisted bind */
    memset(buf, 0, sizeof(buf));
    read_file_str("/proc/self/mountinfo", buf, sizeof(buf));
    TEST_ASSERT(strstr(buf, " / / ro ") != NULL);
    TEST_ASSERT(strstr(buf, " /tmp rw ") != NULL);
    TEST_ASSERT(strstr(buf, " /home/alice rw ") != NULL);
    TEST_ASSERT(strstr(buf, " /ro_nix_bind ro ") != NULL);

    /* 7. Writable paths, child binds inside -w, subpath -w inside RO bind, symlink -w, /dev/shm & /dev/null */
    create_file_str("/var/tmp/vt_ok.txt", "vt-ok");
    create_file_str("/dev/shm/shm_ok.txt", "shm-ok");
    create_file_str("/run/user/0/rt_ok.txt", "rt-ok");
    create_file_str("/home/alice/note.txt", "home-ok");
    create_file_str("/home/alice/.ssh/id_test", "ssh-ok");
    create_file_str("/mnt/shared/doc.txt", "mnt-ok");
    create_file_str("/work/out/sub_ok.txt", "sub-ok");
    create_file_str("/var/wlink/sym_w.txt", "sym-w-ok");
    read_file_str("/tmp/wlink_target/sym_w.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "sym-w-ok") == 0);

    int dn = open("/dev/null", O_WRONLY | O_CLOEXEC);
    TEST_ASSERT(dn >= 0 && write(dn, "x", 1) == 1);
    close(dn);

    /* 8. Symlink escape from RW -> RO blocked; symlink from RO -> RW writable */
    TEST_ASSERT_ERRNO(open("/tmp/esc_etc", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(access("/tmp/esc_etc", W_OK), EROFS);
    int lfd = open("/etc/link_to_tmp", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    TEST_ASSERT(lfd >= 0 && write(lfd, "via-etc", 7) == 7);
    close(lfd);
    read_file_str("/tmp/via_etc_ok.txt", buf, sizeof(buf));
    TEST_ASSERT(strcmp(buf, "via-etc") == 0);

    /* 9. Repeated reads/stats stay healthy on Layer 1-3 fast paths */
    for (int i = 0; i < 4; i++) {
        TEST_ASSERT(stat("/etc/os-release", &st) == 0 && S_ISREG(st.st_mode));
        TEST_ASSERT(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st) == 0 && S_ISREG(st.st_mode));
        read_file_str("/etc/os-release", buf, sizeof(buf));
        TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
    }

    /* 10. Virtual char-device placeholder under RO /dev/input allows O_RDWR + access(W_OK) while blocking junk */
    if (with_vinput) {
        TEST_ASSERT(access("/dev/input/event0", W_OK) == 0);
        int efd = open("/dev/input/event0", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(efd >= 0);
        close(efd);
        TEST_ASSERT_ERRNO(open("/dev/input/junk", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(unlink("/dev/input/event0"), EROFS);
    }

    /* Cleanup temp files */
    (void)unlink("/tmp/rw_src.txt");
    (void)unlink("/var/tmp/vt_ok.txt");
    (void)unlink("/dev/shm/shm_ok.txt");
    (void)unlink("/run/user/0/rt_ok.txt");
    (void)unlink("/home/alice/note.txt");
    (void)unlink("/tmp/via_etc_ok.txt");
    (void)unlink("/tmp/wlink_target/sym_w.txt");

    printf("RO_ROOT_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--post-exec") == 0) {
        return run_post_exec_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-basic") == 0) {
        return run_bwrap_basic_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-fhs") == 0) {
        return run_bwrap_fhs_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-jail") == 0) {
        return run_bwrap_jail_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--vinput-dyn") == 0) {
        return run_vinput_dyn_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--overflow-check") == 0) {
        test_overflow_id_fallback();
        printf("OVERFLOW_ID_OK\n");
        return 0;
    }
    if (argc >= 2 && strcmp(argv[1], "--siocgifindex-retry") == 0) {
        return run_siocgifindex_retry_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--vnetns-android-unit") == 0) {
        return run_vnetns_android_unit_check();
    }
    if (argc >= 3 && strcmp(argv[1], "--emit-seccomp") == 0) {
        return run_emit_seccomp(argv[2]);
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-seccomp") == 0) {
        return run_bwrap_seccomp_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--vnetns-post-exec") == 0) {
        return run_vnetns_post_exec_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-vnetns-net") == 0) {
        return run_bwrap_vnetns_net_check(0);
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-vnetns-net-android") == 0) {
        return run_bwrap_vnetns_net_check(1);
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-tmp-overlay") == 0) {
        return run_bwrap_tmp_overlay_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-rw-overlay") == 0) {
        return run_bwrap_rw_overlay_check();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-ro-overlay") == 0) {
        return run_bwrap_ro_overlay_check();
    }
    if (argc >= 3 && strcmp(argv[1], "--ovl-exec-check") == 0) {
        return run_ovl_exec_check(argv[2]);
    }
    if (argc >= 2 && strcmp(argv[1], "--ovl-post-unmount-exec") == 0) {
        return run_ovl_post_unmount_exec();
    }
    if (argc >= 2 && strcmp(argv[1], "--bwrap-overlay-steam-combo") == 0) {
        return run_bwrap_overlay_steam_combo();
    }
    if (argc >= 2 && strcmp(argv[1], "--ro-root-check") == 0) {
        int with_vinput = (argc >= 3 && strcmp(argv[2], "--with-vinput") == 0);
        return run_ro_root_check(with_vinput);
    }

    test_userns_and_caps();
    test_vnetns_netlink_and_zero_trap();
    test_vnetns_concurrency_and_edges();
    test_binds_tmpfs_ro_and_rec();
    test_two_stage_pivot_and_exec();
    test_nix_cache_invalidation_on_submount();
    test_chroot_dynamic_compat();
    test_stacked_gc_and_reap();
    test_overflow_id_fallback();
    test_ro_symlinks_and_excl();
    test_dir_cache_dyn_isolation();
    test_mt_seqlock_stress();
    test_overlay_unit();
    test_overlay_redteam_edges();

    printf("MOUNT_UNIT_OK\n");
    return 0;
}
