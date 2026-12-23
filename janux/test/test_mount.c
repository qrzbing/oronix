#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <linux/stat.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>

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

        /* Honest rejection of CLONE_NEWNET and unsupported filesystems */
        TEST_ASSERT_ERRNO(unshare(CLONE_NEWNET), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_clone, CLONE_NEWNET | SIGCHLD, 0, NULL, NULL, 0), EPERM);
        TEST_ASSERT_ERRNO(mount("none", "/tmp", "overlay", 0, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount("/dev/null", "/tmp", "ext4", 0, NULL), EPERM);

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

    test_userns_and_caps();
    test_binds_tmpfs_ro_and_rec();
    test_two_stage_pivot_and_exec();
    test_nix_cache_invalidation_on_submount();
    test_chroot_dynamic_compat();
    test_stacked_gc_and_reap();
    test_overflow_id_fallback();
    test_ro_symlinks_and_excl();
    test_dir_cache_dyn_isolation();
    test_mt_seqlock_stress();

    printf("MOUNT_UNIT_OK\n");
    return 0;
}
