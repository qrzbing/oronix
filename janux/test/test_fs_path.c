#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <linux/stat.h>
#include <pthread.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    TEST_ASSERT(d != NULL);
    int n = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] >= '0' && de->d_name[0] <= '9') n++;
    }
    closedir(d);
    return n;
}

static void assert_reads_jailed_os_release(const char *path) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    char buf[256] = {0};
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    TEST_ASSERT(n > 0);
    TEST_ASSERT(strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
}

static void *fifo_writer_worker(void *arg) {
    const char *path = (const char *)arg;
    int fd = open(path, O_WRONLY);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT(write(fd, "Z", 1) == 1);
    close(fd);
    return NULL;
}

static void test_fifo_at(const char *path) {
    (void)unlink(path);
    TEST_ASSERT(mkfifo(path, 0600) == 0);

    /* Non-blocking writer without reader must fail with ENXIO */
    TEST_ASSERT_ERRNO(open(path, O_WRONLY | O_NONBLOCK), ENXIO);

    /* Non-blocking reader without writer must succeed immediately */
    int rnb = open(path, O_RDONLY | O_NONBLOCK);
    TEST_ASSERT(rnb >= 0);
    close(rnb);

    /* Blocking reader + writer pair must rendezvous and transfer data */
    pthread_t wt;
    TEST_ASSERT(pthread_create(&wt, NULL, fifo_writer_worker, (void *)path) == 0);
    int rfd = open(path, O_RDONLY);
    TEST_ASSERT(rfd >= 0);
    char ch = 0;
    TEST_ASSERT(read(rfd, &ch, 1) == 1 && ch == 'Z');
    close(rfd);
    TEST_ASSERT(pthread_join(wt, NULL) == 0);
    TEST_ASSERT(unlink(path) == 0);
}

static void test_leaf_symlinks_in_dir(const char *dir) {
    char valid_link[256], dangle_link[256], dir_link[256], reg_file[256];
    snprintf(valid_link, sizeof(valid_link), "%s/vlink", dir);
    snprintf(dangle_link, sizeof(dangle_link), "%s/dlink", dir);
    snprintf(dir_link, sizeof(dir_link), "%s/dirlink", dir);
    snprintf(reg_file, sizeof(reg_file), "%s/regfile", dir);

    (void)unlink(valid_link);
    (void)unlink(dangle_link);
    (void)unlink(dir_link);
    (void)unlink(reg_file);
    (void)unlink("/tmp/p1_dangle_created");

    int rf = open(reg_file, O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(rf >= 0);
    TEST_ASSERT(write(rf, "abc", 3) == 3);
    close(rf);

    TEST_ASSERT(symlink("/etc/os-release", valid_link) == 0);
    TEST_ASSERT(symlink("/tmp/p1_dangle_created", dangle_link) == 0);
    TEST_ASSERT(symlink("/etc", dir_link) == 0);

    /* stat & lstat on regular file, valid symlink, dangling symlink */
    struct stat st;
    TEST_ASSERT(stat(reg_file, &st) == 0 && S_ISREG(st.st_mode) && st.st_size == 3);
    TEST_ASSERT(stat(valid_link, &st) == 0 && S_ISREG(st.st_mode));
    TEST_ASSERT(lstat(valid_link, &st) == 0 && S_ISLNK(st.st_mode));
    TEST_ASSERT_ERRNO(stat(dangle_link, &st), ENOENT);
    TEST_ASSERT(lstat(dangle_link, &st) == 0 && S_ISLNK(st.st_mode));

    /* statx (including mask without STATX_TYPE!) */
    struct statx stx;
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, reg_file, 0, STATX_SIZE, &stx) == 0 &&
                stx.stx_size == 3 && !S_ISLNK(stx.stx_mode));
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, valid_link, 0, STATX_SIZE, &stx) == 0 &&
                S_ISREG(stx.stx_mode));
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, valid_link, AT_SYMLINK_NOFOLLOW, STATX_TYPE, &stx) == 0 &&
                S_ISLNK(stx.stx_mode));
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, dangle_link, 0, STATX_BASIC_STATS, &stx) == -1 &&
                errno == ENOENT);
    TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, dangle_link, AT_SYMLINK_NOFOLLOW, STATX_TYPE, &stx) == 0 &&
                S_ISLNK(stx.stx_mode));

    /* open(O_RDONLY) on valid symlink & dangling symlink */
    assert_reads_jailed_os_release(valid_link);
    TEST_ASSERT_ERRNO(open(dangle_link, O_RDONLY), ENOENT);

    /* open(O_CREAT | O_EXCL) on dangling symlink MUST return EEXIST without creating target */
    TEST_ASSERT_ERRNO(open(dangle_link, O_CREAT | O_EXCL | O_WRONLY, 0644), EEXIST);
    TEST_ASSERT_ERRNO(lstat("/tmp/p1_dangle_created", &st), ENOENT);

    /* open(O_CREAT) without O_EXCL on dangling symlink MUST follow and create inside rootfs */
    int df = open(dangle_link, O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(df >= 0);
    close(df);
    TEST_ASSERT(stat("/tmp/p1_dangle_created", &st) == 0 && S_ISREG(st.st_mode));
    TEST_ASSERT(unlink("/tmp/p1_dangle_created") == 0);

    /* open(O_DIRECTORY) on symlink-to-dir MUST follow; on regfile -> ENOTDIR; with O_NOFOLLOW -> ENOTDIR/ELOOP */
    int dirfd = open(dir_link, O_RDONLY | O_DIRECTORY);
    TEST_ASSERT(dirfd >= 0);
    close(dirfd);
    TEST_ASSERT_ERRNO(open(reg_file, O_RDONLY | O_DIRECTORY), ENOTDIR);
    int nfd = open(dir_link, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
    TEST_ASSERT(nfd == -1 && (errno == ELOOP || errno == ENOTDIR));

    /* open(O_PATH | O_NOFOLLOW) vs open(O_PATH) on symlink */
    int pnf = open(valid_link, O_PATH | O_NOFOLLOW);
    TEST_ASSERT(pnf >= 0);
    char lbuf[64] = {0};
    TEST_ASSERT(readlinkat(pnf, "", lbuf, sizeof(lbuf) - 1) == 15 &&
                strcmp(lbuf, "/etc/os-release") == 0);
    close(pnf);
    int pf = open(valid_link, O_PATH);
    TEST_ASSERT(pf >= 0);
    TEST_ASSERT(fstat(pf, &st) == 0 && S_ISREG(st.st_mode));
    close(pf);

    /* access(F_OK) & access(R_OK) & faccessat2 */
    TEST_ASSERT(access(reg_file, F_OK) == 0);
    TEST_ASSERT(access(valid_link, F_OK) == 0);
    TEST_ASSERT(access(valid_link, R_OK) == 0);
    TEST_ASSERT_ERRNO(access(dangle_link, F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access(dangle_link, R_OK), ENOENT);
#ifdef SYS_faccessat2
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, reg_file, F_OK, 0) == 0);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, valid_link, F_OK, 0) == 0);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, dangle_link, F_OK, 0) == -1 && errno == ENOENT);
    /* AT_SYMLINK_NOFOLLOW on dangling symlink MUST succeed for F_OK/R_OK/W_OK/X_OK */
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, dangle_link, F_OK, AT_SYMLINK_NOFOLLOW) == 0);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, dangle_link, R_OK, AT_SYMLINK_NOFOLLOW) == 0);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, dangle_link, W_OK, AT_SYMLINK_NOFOLLOW) == 0);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, dangle_link, X_OK, AT_SYMLINK_NOFOLLOW) == 0);
    /* valid_link -> /etc/os-release (0644): X_OK follows -> EACCES, NOFOLLOW checks symlink (0777) -> 0 */
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, valid_link, X_OK, 0), EACCES);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, valid_link, X_OK, AT_SYMLINK_NOFOLLOW) == 0);
    /* Invalid flags and invalid mode MUST fail EINVAL (even on F_OK fast path) */
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, reg_file, F_OK, 0x10000), EINVAL);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, reg_file, R_OK, AT_SYMLINK_FOLLOW), EINVAL);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, reg_file, 8, 0), EINVAL);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, reg_file, -1, 0), EINVAL);
    /* AT_EMPTY_PATH on open fd and invalid fd */
    {
        int rfd = open(reg_file, O_RDONLY);
        TEST_ASSERT(rfd >= 0);
        TEST_ASSERT(syscall(SYS_faccessat2, rfd, "", F_OK, AT_EMPTY_PATH) == 0);
        TEST_ASSERT(syscall(SYS_faccessat2, rfd, "", R_OK, AT_EMPTY_PATH) == 0);
        close(rfd);
        TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, -1, "", F_OK, AT_EMPTY_PATH), EBADF);
    }
#endif
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat, AT_FDCWD, reg_file, 8), EINVAL);

    TEST_ASSERT(unlink(valid_link) == 0);
    TEST_ASSERT(unlink(dangle_link) == 0);
    TEST_ASSERT(unlink(dir_link) == 0);
    TEST_ASSERT(unlink(reg_file) == 0);
}

static int run_nix_bind_checks(void) {
    char buf[64] = {0};
    /* Child bind inside /nix/store/ro-pkg must NOT be bypassed by nix_cache */
    FILE *f = fopen("/nix/store/ro-pkg/share/bound/sub.txt", "r");
    TEST_ASSERT(f && fgets(buf, sizeof(buf), f) && strncmp(buf, "hello-from-sub", 14) == 0);
    fclose(f);
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);

    /* Sibling /nix/store/ro-pkg2 without child binds still works (and uses nix_cache) */
    TEST_ASSERT(access("/nix/store/ro-pkg2/share/ok2.txt", F_OK) == 0);
    TEST_ASSERT(access("/nix/store/ro-pkg2/share/ok2.txt", F_OK) == 0);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg2/share/missing.txt", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg2/share/missing.txt", F_OK), ENOENT);

    printf("NIX_BIND_OK\n");
    return 0;
}

static int run_nofakeroot_fstat_check(void) {
    int fd = open("/etc/os-release", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    struct stat st;
    TEST_ASSERT(fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0);
    close(fd);
    printf("NOFAKEROOT_FSTAT_OK\n");
    return 0;
}

static void *thread_open_worker(void *arg) {
    int id = *(int *)arg;
    char path[64];
    snprintf(path, sizeof(path), "/tmp/thread_%d.txt", id);
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT(write(fd, "ok", 2) == 2);
    close(fd);
    return (void *)(intptr_t)(id + 100);
}

static void *blocked_recvmsg_worker(void *arg) {
    int fd = *(int *)arg;
    char buf[16];
    struct iovec iov = { buf, sizeof(buf) };
    struct msghdr mh;
    memset(&mh, 0, sizeof(mh));
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    ssize_t n = recvmsg(fd, &mh, 0);
    TEST_ASSERT(n == 1 && buf[0] == 'X');
    return NULL;
}

static int run_bind_checks(void) {
    char buf[64] = {0}, cwd[256] = {0};
    FILE *bf = fopen("/mnt/shared/hi.txt", "r");
    TEST_ASSERT(bf && fgets(buf, sizeof(buf), bf) && strncmp(buf, "hello-from-host", 15) == 0);
    fclose(bf);

    bf = fopen("/mnt/shared/sub/sub.txt", "r");
    TEST_ASSERT(bf && fgets(buf, sizeof(buf), bf) && strncmp(buf, "hello-from-sub", 14) == 0);
    fclose(bf);

    TEST_ASSERT(chdir("/mnt/shared") == 0 && getcwd(cwd, sizeof(cwd)) != NULL &&
                strcmp(cwd, "/mnt/shared") == 0);
    TEST_ASSERT(chdir("..") == 0 && getcwd(cwd, sizeof(cwd)) != NULL &&
                strcmp(cwd, "/mnt") == 0);

    bf = fopen("/mnt/shared/from_guest.txt", "w");
    TEST_ASSERT(bf && fputs("guest-ok", bf) >= 0);
    fclose(bf);

    printf("BIND_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--bind") == 0) {
        return run_bind_checks();
    }
    if (argc >= 2 && strcmp(argv[1], "--nix-bind") == 0) {
        return run_nix_bind_checks();
    }
    if (argc >= 2 && strcmp(argv[1], "--no-fake-root-fstat") == 0) {
        return run_nofakeroot_fstat_check();
    }

    /* 1. Virtual cwd + TMPDIR */
    TEST_ASSERT(geteuid() == 0 && getegid() == 0);
    const char *tmpdir = getenv("TMPDIR");
    TEST_ASSERT(tmpdir != NULL && strcmp(tmpdir, "/tmp") == 0);
    char cwd[256];
    TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, "/") == 0);
    TEST_ASSERT(chdir("/etc") == 0);
    TEST_ASSERT(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, "/etc") == 0);
    TEST_ASSERT(chdir("/") == 0);

    /* 2. Virtualized /etc/os-release + /proc/self/exe resolution */
    FILE *f = fopen("/etc/os-release", "r");
    TEST_ASSERT(f != NULL);
    char line[256] = {0};
    TEST_ASSERT(fgets(line, sizeof(line), f) != NULL);
    fclose(f);
    TEST_ASSERT(strstr(line, "Synthetic Oronix Test RootFS") != NULL);

    char exe[256] = {0};
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    TEST_ASSERT(n > 0 && strcmp(exe, "/usr/bin/test_fs_path") == 0);

    char pid_exe[64], pid_buf[256] = {0}, real_buf[4096] = {0};
    snprintf(pid_exe, sizeof(pid_exe), "/proc/%d/exe", (int)getpid());
    n = readlink(pid_exe, pid_buf, sizeof(pid_buf) - 1);
    TEST_ASSERT(n > 0 && strcmp(pid_buf, "/usr/bin/test_fs_path") == 0);
    TEST_ASSERT(realpath("/proc/self/exe", real_buf) != NULL &&
                strcmp(real_buf, "/usr/bin/test_fs_path") == 0);

    struct stat exe_st, bin_st, lex_st;
    TEST_ASSERT(stat("/proc/self/exe", &exe_st) == 0 &&
                stat("/usr/bin/test_fs_path", &bin_st) == 0);
    TEST_ASSERT(exe_st.st_ino == bin_st.st_ino && exe_st.st_dev == bin_st.st_dev);
    TEST_ASSERT(lstat("/proc/self/exe", &lex_st) == 0 && S_ISLNK(lex_st.st_mode));

    /* 3. Absolute symlink jailed inside rootfs + .. clamp + dangling lchown + fake stat uid */
    (void)unlink("/tmp/abs_link");
    TEST_ASSERT(symlink("/etc/os-release", "/tmp/abs_link") == 0);
    int fd = open("/../../../../tmp/abs_link", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    struct stat st;
    TEST_ASSERT(fstat(fd, &st) == 0 && st.st_uid == 0 && st.st_gid == 0);
    close(fd);
    TEST_ASSERT(stat("/etc/os-release", &st) == 0 && st.st_uid == 0 && st.st_gid == 0);

    (void)unlink("/tmp/dangling");
    TEST_ASSERT(symlink("/nonexistent-target", "/tmp/dangling") == 0);
    TEST_ASSERT(lchown("/tmp/dangling", 0, 0) == 0);

    /* Short-circuit edge cases: trailing-slash mkdir, ENOTDIR, O_CREAT via dangling symlink vs missing parent */
    (void)rmdir("/tmp/trail_dir");
    TEST_ASSERT(mkdir("/tmp/trail_dir/", 0755) == 0);
    TEST_ASSERT(rmdir("/tmp/trail_dir") == 0);
    TEST_ASSERT_ERRNO(access("/etc/os-release/sub", F_OK), ENOTDIR);
    /* Trailing slash on non-directory MUST fail ENOTDIR across stat/lstat/open/access/faccessat2/nix/procfd */
    TEST_ASSERT_ERRNO(stat("/etc/os-release/", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(lstat("/etc/os-release/", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(open("/etc/os-release/", O_RDONLY), ENOTDIR);
    TEST_ASSERT_ERRNO(access("/etc/os-release/", F_OK), ENOTDIR);
    TEST_ASSERT_ERRNO(stat("/etc/os-release///", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(stat("/etc/os-release/.", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(stat("/tmp/abs_link/", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(lstat("/tmp/abs_link/", &st), ENOTDIR);
    TEST_ASSERT_ERRNO(stat("/nix/store/ro-pkg/share/icons/ok.txt/", &st), ENOTDIR);
    TEST_ASSERT(stat("/nix/store/ro-pkg/share/icons/", &st) == 0 && S_ISDIR(st.st_mode));
    TEST_ASSERT(stat("/etc/", &st) == 0 && S_ISDIR(st.st_mode));
    TEST_ASSERT(stat("/etc/.", &st) == 0 && S_ISDIR(st.st_mode));
#ifdef SYS_faccessat2
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/etc/os-release/", F_OK, 0), ENOTDIR);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/etc/os-release/", F_OK, AT_SYMLINK_NOFOLLOW), ENOTDIR);
#endif
    {
        int rfd = open("/etc/os-release", O_RDONLY);
        int dfd_etc = open("/etc", O_RDONLY | O_DIRECTORY);
        TEST_ASSERT(rfd >= 0 && dfd_etc >= 0);
        char pfd_reg[64], pfd_dir[64];
        snprintf(pfd_reg, sizeof(pfd_reg), "/proc/self/fd/%d/", rfd);
        snprintf(pfd_dir, sizeof(pfd_dir), "/proc/self/fd/%d/", dfd_etc);
        TEST_ASSERT_ERRNO(stat(pfd_reg, &st), ENOTDIR);
        TEST_ASSERT(stat(pfd_dir, &st) == 0 && S_ISDIR(st.st_mode));
        close(rfd);
        close(dfd_etc);
    }
    TEST_ASSERT_ERRNO(open("/tmp/no_such_parent/file", O_CREAT | O_WRONLY, 0644), ENOENT);
    int dfd = open("/tmp/dangling", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(dfd >= 0);
    close(dfd);
    TEST_ASSERT(unlink("/nonexistent-target") == 0);

    /* 3b. linkat(AT_EMPTY_PATH): regular fd, O_PATH fd, symlink O_PATH|O_NOFOLLOW fd, dir EPERM, EBADF, EINVAL */
    {
        (void)unlink("/tmp/lat_src");
        (void)unlink("/tmp/lat_dst1");
        (void)unlink("/tmp/lat_dst2");
        (void)unlink("/tmp/lat_sym_src");
        (void)unlink("/tmp/lat_sym_dst");
        int sfd = open("/tmp/lat_src", O_CREAT | O_RDWR | O_TRUNC, 0644);
        TEST_ASSERT(sfd >= 0 && write(sfd, "empty-path-ok", 13) == 13);
        TEST_ASSERT(linkat(sfd, "", AT_FDCWD, "/tmp/lat_dst1", AT_EMPTY_PATH) == 0);
        struct stat st1, st2;
        TEST_ASSERT(fstat(sfd, &st1) == 0 && stat("/tmp/lat_dst1", &st2) == 0);
        TEST_ASSERT(st1.st_ino == st2.st_ino && st2.st_size == 13);
        TEST_ASSERT_ERRNO(linkat(sfd, "", AT_FDCWD, "/tmp/lat_dst1", AT_EMPTY_PATH), EEXIST);
        TEST_ASSERT_ERRNO(linkat(sfd, "", AT_FDCWD, "/tmp/lat_badfl", 0x9999), EINVAL);
        close(sfd);

        int pfd = open("/tmp/lat_src", O_PATH);
        TEST_ASSERT(pfd >= 0);
        TEST_ASSERT(linkat(pfd, "", AT_FDCWD, "/tmp/lat_dst2", AT_EMPTY_PATH) == 0);
        TEST_ASSERT(stat("/tmp/lat_dst2", &st2) == 0 && st2.st_ino == st1.st_ino);
        close(pfd);

        TEST_ASSERT(symlink("/etc/os-release", "/tmp/lat_sym_src") == 0);
        int symfd = open("/tmp/lat_sym_src", O_PATH | O_NOFOLLOW);
        TEST_ASSERT(symfd >= 0);
        TEST_ASSERT(linkat(symfd, "", AT_FDCWD, "/tmp/lat_sym_dst", AT_EMPTY_PATH) == 0);
        TEST_ASSERT(lstat("/tmp/lat_sym_dst", &st2) == 0 && S_ISLNK(st2.st_mode));
        close(symfd);

        int dtmp = open("/tmp", O_RDONLY | O_DIRECTORY);
        TEST_ASSERT(dtmp >= 0);
        TEST_ASSERT_ERRNO(linkat(dtmp, "", AT_FDCWD, "/tmp/lat_dir_dst", AT_EMPTY_PATH), EPERM);
        TEST_ASSERT_ERRNO(linkat(AT_FDCWD, "", AT_FDCWD, "/tmp/lat_cwd_dst", AT_EMPTY_PATH), EPERM);
        TEST_ASSERT_ERRNO(linkat(-1, "", AT_FDCWD, "/tmp/lat_badfd_dst", AT_EMPTY_PATH), EBADF);
        close(dtmp);

        TEST_ASSERT(unlink("/tmp/lat_src") == 0);
        TEST_ASSERT(unlink("/tmp/lat_dst1") == 0);
        TEST_ASSERT(unlink("/tmp/lat_dst2") == 0);
        TEST_ASSERT(unlink("/tmp/lat_sym_src") == 0);
        TEST_ASSERT(unlink("/tmp/lat_sym_dst") == 0);
    }

    /* 4. Immutable /nix/store cache (RO entry, negative cache, empty dir, symlink, .. escape, RW entry) */
    TEST_ASSERT(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/empty/first.png", F_OK), ENOENT);
    TEST_ASSERT_ERRNO(access("/nix/store/ro-pkg/share/empty/second.svg", F_OK), ENOENT);
    TEST_ASSERT(access("/nix/store/ro-pkg/share/empty/.", F_OK) == 0);
    TEST_ASSERT_ERRNO(open("/nix/store/ro-pkg/share/empty/newfile", O_CREAT | O_WRONLY, 0644), EACCES);
    TEST_ASSERT(access("/nix/store/ro-pkg/share/link_to_etc/os-release", F_OK) == 0);
    TEST_ASSERT(access("/nix/store/ro-pkg/../../../etc/os-release", F_OK) == 0);
    (void)unlink("/nix/store/rw-pkg/later.txt");
    TEST_ASSERT_ERRNO(access("/nix/store/rw-pkg/later.txt", F_OK), ENOENT);
    int rwf = open("/nix/store/rw-pkg/later.txt", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(rwf >= 0);
    close(rwf);
    TEST_ASSERT(access("/nix/store/rw-pkg/later.txt", F_OK) == 0);

    /* 5. Empty-path readlinkat on O_PATH|O_NOFOLLOW symlink fd (systemd-tmpfiles) + inotify_add_watch */
    int lfd = open("/tmp/abs_link", O_PATH | O_NOFOLLOW);
    TEST_ASSERT(lfd >= 0);
    char lbuf[64] = {0};
    TEST_ASSERT(readlinkat(lfd, "", lbuf, sizeof(lbuf) - 1) == 15 &&
                strcmp(lbuf, "/etc/os-release") == 0);
    close(lfd);
    int ifd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    TEST_ASSERT(ifd >= 0 && inotify_add_watch(ifd, "/etc/os-release", IN_MODIFY) >= 0);
    close(ifd);

    /* 6. Long AF_UNIX socket (>108B host path via /proc/self/fd/<dirfd>/<base>) + SO_PEERCRED/SCM_CREDENTIALS + chroot("/") */
    char longdir[128] = "/tmp/";
    memset(longdir + 5, 'u', 85);
    longdir[90] = '\0';
    (void)mkdir(longdir, 0755);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s/s.sock", longdir);
    (void)unlink(un.sun_path);
    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    int cli = socket(AF_UNIX, SOCK_STREAM, 0);
    TEST_ASSERT(srv >= 0 && cli >= 0);
    TEST_ASSERT(bind(srv, (struct sockaddr *)&un, sizeof(un)) == 0);
    TEST_ASSERT(listen(srv, 1) == 0);
    TEST_ASSERT(connect(cli, (struct sockaddr *)&un, sizeof(un)) == 0);
    int acc = accept(srv, NULL, NULL);
    TEST_ASSERT(acc >= 0);

    struct ucred cred = { .pid = -1, .uid = 99999, .gid = 99999 };
    socklen_t clen = sizeof(cred);
    TEST_ASSERT(getsockopt(acc, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0);
    TEST_ASSERT(cred.pid == getpid() && cred.uid == 0 && cred.gid == 0);

    int one = 1;
    TEST_ASSERT(setsockopt(acc, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
    char z = '\0';
    struct iovec siov = { .iov_base = &z, .iov_len = 1 };
    union {
        char buf[CMSG_SPACE(sizeof(struct ucred))];
        struct cmsghdr align;
    } cu;
    memset(&cu, 0, sizeof(cu));
    struct msghdr sm;
    memset(&sm, 0, sizeof(sm));
    sm.msg_iov = &siov;
    sm.msg_iovlen = 1;
    sm.msg_control = cu.buf;
    sm.msg_controllen = sizeof(cu.buf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&sm);
    TEST_ASSERT(cm != NULL);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_CREDENTIALS;
    cm->cmsg_len = CMSG_LEN(sizeof(struct ucred));
    struct ucred sc = { .pid = getpid(), .uid = 0, .gid = 0 };
    memcpy(CMSG_DATA(cm), &sc, sizeof(sc));
    TEST_ASSERT(sendmsg(cli, &sm, 0) == 1);
    memcpy(&sc, CMSG_DATA(cm), sizeof(sc));
    TEST_ASSERT(sc.uid == 0 && sc.gid == 0);

    char rz = 'x';
    struct iovec riov = { .iov_base = &rz, .iov_len = 1 };
    memset(&cu, 0, sizeof(cu));
    struct msghdr rm;
    memset(&rm, 0, sizeof(rm));
    rm.msg_iov = &riov;
    rm.msg_iovlen = 1;
    rm.msg_control = cu.buf;
    rm.msg_controllen = sizeof(cu.buf);
    TEST_ASSERT(recvmsg(acc, &rm, 0) == 1 && rz == '\0');
    int got_cred = 0;
    for (struct cmsghdr *rcm = CMSG_FIRSTHDR(&rm); rcm; rcm = CMSG_NXTHDR(&rm, rcm)) {
        if (rcm->cmsg_level == SOL_SOCKET && rcm->cmsg_type == SCM_CREDENTIALS) {
            struct ucred rc;
            memcpy(&rc, CMSG_DATA(rcm), sizeof(rc));
            TEST_ASSERT(rc.pid == getpid() && rc.uid == 0 && rc.gid == 0);
            got_cred = 1;
        }
    }
    TEST_ASSERT(got_cred == 1);
    close(acc);
    close(cli);
    close(srv);
    TEST_ASSERT(chroot("/") == 0);

    /* 7. Real pthread_create (untrapped hot clone) + concurrent trapped openat */
    pthread_t th[4];
    int ids[4] = {0, 1, 2, 3};
    for (int i = 0; i < 4; i++) {
        TEST_ASSERT(pthread_create(&th[i], NULL, thread_open_worker, &ids[i]) == 0);
    }
    for (int i = 0; i < 4; i++) {
        void *res = NULL;
        TEST_ASSERT(pthread_join(th[i], &res) == 0);
        TEST_ASSERT((intptr_t)res == i + 100);
    }

    /* 8. P1-5: 40 threads blocked in trapped recvmsg() release scratch slots before blocking */
    {
        enum { NBLK = 40 };
        int sp[NBLK][2];
        pthread_t bth[NBLK];
        for (int i = 0; i < NBLK; i++) {
            TEST_ASSERT(socketpair(AF_UNIX, SOCK_DGRAM, 0, sp[i]) == 0);
            TEST_ASSERT(pthread_create(&bth[i], NULL, blocked_recvmsg_worker, &sp[i][0]) == 0);
        }
        struct timespec wt = { 0, 20000000L };
        nanosleep(&wt, NULL);
        for (int i = 0; i < 64; i++) {
            struct stat st_b;
            TEST_ASSERT(stat("/etc/os-release", &st_b) == 0);
        }
        for (int i = 0; i < NBLK; i++) {
            char ch = 'X';
            TEST_ASSERT(write(sp[i][1], &ch, 1) == 1);
        }
        for (int i = 0; i < NBLK; i++) {
            TEST_ASSERT(pthread_join(bth[i], NULL) == 0);
            close(sp[i][0]);
            close(sp[i][1]);
        }
    }

    /* 9. P1-1 adversarial path fast-path checks */
    {
        int fds_before = count_open_fds();

        /* 9a. Symlink-in-middle jail escape tests (shallow + deep component 4 -> / + relative) */
        (void)unlink("/tmp/mid_link");
        TEST_ASSERT(symlink("/etc", "/tmp/mid_link") == 0);
        TEST_ASSERT(stat("/tmp/mid_link/os-release", &st) == 0 && S_ISREG(st.st_mode));
        TEST_ASSERT(access("/tmp/mid_link/os-release", F_OK) == 0);
        assert_reads_jailed_os_release("/tmp/mid_link/os-release");
        TEST_ASSERT(unlink("/tmp/mid_link") == 0);

        (void)mkdir("/tmp/deep_jail", 0755);
        (void)mkdir("/tmp/deep_jail/a", 0755);
        (void)mkdir("/tmp/deep_jail/a/b", 0755);
        (void)mkdir("/tmp/deep_jail/a/b/c", 0755);
        (void)unlink("/tmp/deep_jail/a/b/link_to_root");
        (void)unlink("/tmp/deep_jail/a/b/c/link_to_etc");
        (void)unlink("/tmp/deep_jail/a/b/rel_etc");
        /* Component 4 -> "/": host openat("<rootfs>/tmp/deep_jail/a/b/link_to_root/etc", O_PATH|O_NOFOLLOW)
         * succeeds on host /etc! Only d_path verification catches this and re-jails to rootfs /etc! */
        TEST_ASSERT(symlink("/", "/tmp/deep_jail/a/b/link_to_root") == 0);
        TEST_ASSERT(symlink("/etc", "/tmp/deep_jail/a/b/c/link_to_etc") == 0);
        TEST_ASSERT(symlink("../../../../etc", "/tmp/deep_jail/a/b/rel_etc") == 0);

        struct statx dj_stx;
        TEST_ASSERT(stat("/tmp/deep_jail/a/b/link_to_root/etc/os-release", &st) == 0 && S_ISREG(st.st_mode));
        TEST_ASSERT(syscall(SYS_statx, AT_FDCWD, "/tmp/deep_jail/a/b/link_to_root/etc/os-release",
                            0, STATX_BASIC_STATS, &dj_stx) == 0 && S_ISREG(dj_stx.stx_mode));
        TEST_ASSERT(access("/tmp/deep_jail/a/b/link_to_root/etc/os-release", F_OK) == 0);
        assert_reads_jailed_os_release("/tmp/deep_jail/a/b/link_to_root/etc/os-release");

        TEST_ASSERT(stat("/tmp/deep_jail/a/b/c/link_to_etc/os-release", &st) == 0 && S_ISREG(st.st_mode));
        assert_reads_jailed_os_release("/tmp/deep_jail/a/b/c/link_to_etc/os-release");

        TEST_ASSERT(stat("/tmp/deep_jail/a/b/rel_etc/os-release", &st) == 0 && S_ISREG(st.st_mode));
        assert_reads_jailed_os_release("/tmp/deep_jail/a/b/rel_etc/os-release");

        /* 9b. Leaf symlink semantics at shallow (depth 2) AND deep (depth 6) mutable paths */
        test_leaf_symlinks_in_dir("/tmp");
        (void)mkdir("/tmp/d1", 0755);
        (void)mkdir("/tmp/d1/d2", 0755);
        (void)mkdir("/tmp/d1/d2/d3", 0755);
        (void)mkdir("/tmp/d1/d2/d3/d4", 0755);
        test_leaf_symlinks_in_dir("/tmp/d1/d2/d3/d4");

        /* 9c. Cross-process invalidation: Process A warms cache, Process B replaces dir with symlink -> /etc */
        (void)mkdir("/tmp/race_dir", 0755);
        int rf = open("/tmp/race_dir/f", O_CREAT | O_WRONLY | O_TRUNC, 0644);
        TEST_ASSERT(rf >= 0);
        close(rf);
        TEST_ASSERT(stat("/tmp/race_dir/f", &st) == 0);
        TEST_ASSERT(stat("/tmp/race_dir/f", &st) == 0);

        (void)mkdir("/tmp/race_deep", 0755);
        (void)mkdir("/tmp/race_deep/a", 0755);
        (void)mkdir("/tmp/race_deep/a/b", 0755);
        (void)mkdir("/tmp/race_deep/a/b/c", 0755);
        rf = open("/tmp/race_deep/a/b/c/f", O_CREAT | O_WRONLY | O_TRUNC, 0644);
        TEST_ASSERT(rf >= 0);
        close(rf);
        TEST_ASSERT(stat("/tmp/race_deep/a/b/c/f", &st) == 0);
        TEST_ASSERT(stat("/tmp/race_deep/a/b/c/f", &st) == 0);

        pid_t child = fork();
        TEST_ASSERT(child >= 0);
        if (child == 0) {
            TEST_ASSERT(unlink("/tmp/race_dir/f") == 0);
            TEST_ASSERT(rmdir("/tmp/race_dir") == 0);
            TEST_ASSERT(symlink("/etc", "/tmp/race_dir") == 0);

            TEST_ASSERT(unlink("/tmp/race_deep/a/b/c/f") == 0);
            TEST_ASSERT(rmdir("/tmp/race_deep/a/b/c") == 0);
            TEST_ASSERT(symlink("/etc", "/tmp/race_deep/a/b/c") == 0);
            _exit(0);
        }
        int wst = 0;
        TEST_ASSERT(waitpid(child, &wst, 0) == child && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

        /* Parent MUST immediately see jailed /etc/os-release (no jail escape, no stale cache) */
        TEST_ASSERT(stat("/tmp/race_dir/os-release", &st) == 0 && S_ISREG(st.st_mode));
        assert_reads_jailed_os_release("/tmp/race_dir/os-release");
        TEST_ASSERT(stat("/tmp/race_deep/a/b/c/os-release", &st) == 0 && S_ISREG(st.st_mode));
        assert_reads_jailed_os_release("/tmp/race_deep/a/b/c/os-release");

        /* Also verify cross-process rename of symlink over directory invalidates cache */
        TEST_ASSERT(unlink("/tmp/race_dir") == 0);
        TEST_ASSERT(mkdir("/tmp/race_dir", 0755) == 0);
        rf = open("/tmp/race_dir/f", O_CREAT | O_WRONLY | O_TRUNC, 0644);
        TEST_ASSERT(rf >= 0);
        close(rf);
        TEST_ASSERT(stat("/tmp/race_dir/f", &st) == 0);
        TEST_ASSERT(stat("/tmp/race_dir/f", &st) == 0);
        (void)unlink("/tmp/race_link_src");
        TEST_ASSERT(symlink("/etc", "/tmp/race_link_src") == 0);
        child = fork();
        TEST_ASSERT(child >= 0);
        if (child == 0) {
            TEST_ASSERT(unlink("/tmp/race_dir/f") == 0);
            TEST_ASSERT(rmdir("/tmp/race_dir") == 0);
            TEST_ASSERT(rename("/tmp/race_link_src", "/tmp/race_dir") == 0);
            _exit(0);
        }
        TEST_ASSERT(waitpid(child, &wst, 0) == child && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);
        TEST_ASSERT(stat("/tmp/race_dir/os-release", &st) == 0 && S_ISREG(st.st_mode));
        assert_reads_jailed_os_release("/tmp/race_dir/os-release");

        /* 9d. FIFO open semantics (shallow and depth-6) */
        test_fifo_at("/tmp/test_p1.fifo");
        test_fifo_at("/tmp/d1/d2/d3/d4/test_p1_deep.fifo");

        /* 9e. Zero persistent hidden guest FDs */
        TEST_ASSERT(stat("/usr/share/d1/d2/d3/d4/deep.txt", &st) == 0);
        TEST_ASSERT(access("/usr/share/d1/d2/d3/d4/deep.txt", F_OK) == 0);
        TEST_ASSERT_ERRNO(stat("/usr/share/d1/d2/d3/d4/no_such_file", &st), ENOENT);
        int fds_after = count_open_fds();
        TEST_ASSERT(fds_after == fds_before);
    }

    printf("FS_PATH_OK\n");
    return 0;
}
