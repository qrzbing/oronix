#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <sched.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <linux/mount.h>

static void assert_file_content(const char *path, const char *want) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    char buf[256] = {0};
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    TEST_ASSERT(n == (ssize_t)strlen(want) && strcmp(buf, want) == 0);
}

static void check_ro_and_nested_rw(int is_dyn) {
    struct stat st;
    struct timespec ts[2] = { { 1700000000L, 0 }, { 1700000000L, 0 } };

    /* --- 1. Read-only access & metadata inspection MUST succeed --- */
    assert_file_content("/run/test-ro/hello.txt", "ro-payload-12345\n");
    assert_file_content("/run/test-ro/subdir/nested.txt", "nested-ro\n");
    assert_file_content("/ro1/a/b/c/d/deep.txt", "deep-ro\n");

    TEST_ASSERT(stat("/run/test-ro/hello.txt", &st) == 0 && S_ISREG(st.st_mode));
    TEST_ASSERT(lstat("/run/test-ro/link_to_hello", &st) == 0 && S_ISLNK(st.st_mode));
    TEST_ASSERT(stat("/run/test-ro/link_to_hello", &st) == 0 && S_ISREG(st.st_mode));

    char rlink[128] = {0};
    ssize_t rln = readlink("/run/test-ro/link_to_hello", rlink, sizeof(rlink) - 1);
    TEST_ASSERT(rln == 9 && strcmp(rlink, "hello.txt") == 0);

    int opath_fd = open("/run/test-ro/hello.txt", O_PATH);
    TEST_ASSERT(opath_fd >= 0);
    TEST_ASSERT(fstat(opath_fd, &st) == 0 && S_ISREG(st.st_mode));
    close(opath_fd);

    int ro_dfd = open("/run/test-ro", O_RDONLY | O_DIRECTORY);
    TEST_ASSERT(ro_dfd >= 0);
    int sub_dfd = open("/run/test-ro/subdir", O_RDONLY | O_DIRECTORY);
    TEST_ASSERT(sub_dfd >= 0);

    DIR *dir = opendir("/run/test-ro");
    TEST_ASSERT(dir != NULL);
    int saw_hello = 0, saw_subdir = 0, saw_exec = 0;
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (strcmp(de->d_name, "hello.txt") == 0) saw_hello = 1;
        if (strcmp(de->d_name, "subdir") == 0) saw_subdir = 1;
        if (strcmp(de->d_name, "exec.bin") == 0) saw_exec = 1;
    }
    closedir(dir);
    TEST_ASSERT(saw_hello && saw_subdir && saw_exec);

    /* O_RDONLY + mmap(PROT_READ | PROT_EXEC) MUST succeed */
    int efd = open("/run/test-ro/exec.bin", O_RDONLY);
    TEST_ASSERT(efd >= 0);
    void *emap = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, efd, 0);
    TEST_ASSERT(emap != MAP_FAILED);
    TEST_ASSERT(memcmp(emap, "EXEC", 4) == 0);
    TEST_ASSERT(munmap(emap, 4096) == 0);
    close(efd);

    /* O_RDONLY | O_CREAT on existing RO file succeeds (matches Linux VFS) */
    int rdcreat = open("/run/test-ro/hello.txt", O_RDONLY | O_CREAT, 0644);
    TEST_ASSERT(rdcreat >= 0);
    close(rdcreat);

    TEST_ASSERT(access("/run/test-ro/hello.txt", F_OK) == 0);
    TEST_ASSERT(access("/run/test-ro/hello.txt", R_OK) == 0);

    /* statfs / statvfs report ST_RDONLY on :ro bind */
    struct statfs sfs;
    memset(&sfs, 0, sizeof(sfs));
    TEST_ASSERT(statfs("/run/test-ro", &sfs) == 0);
    TEST_ASSERT((sfs.f_flags & ST_RDONLY) != 0);
    struct statvfs svfs;
    memset(&svfs, 0, sizeof(svfs));
    TEST_ASSERT(statvfs("/run/test-ro/hello.txt", &svfs) == 0);
    TEST_ASSERT((svfs.f_flag & ST_RDONLY) != 0);

    /* --- 2. Mutating open / creat flags MUST fail with EROFS (or Linux precedence errnos) --- */
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_RDWR), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY | O_APPEND), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY | O_TRUNC), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_RDONLY | O_TRUNC), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_RDONLY | O_APPEND), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY | O_NOFOLLOW), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/new.txt", O_RDWR | O_CREAT | O_TRUNC, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/new.txt", O_RDONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(open("/run/test-ro/new.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EROFS);
    TEST_ASSERT_ERRNO(creat("/run/test-ro/creat_fail.txt", 0644), EROFS);

    /* O_CREAT|O_EXCL precedence on existing file / dangling symlink -> EEXIST; non-O_CREAT missing -> ENOENT */
    TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
    TEST_ASSERT_ERRNO(open("/run/test-ro/dangle_ro", O_WRONLY | O_CREAT | O_EXCL, 0644), EEXIST);
    TEST_ASSERT_ERRNO(open("/run/test-ro/nonexistent", O_WRONLY), ENOENT);
    TEST_ASSERT_ERRNO(open("/run/test-ro/no_parent/new.txt", O_WRONLY | O_CREAT, 0644), ENOENT);

    /* Deep path (depth >= 4 on depth-1 bind) must NOT bypass :ro via fast_prepare_leaf_op */
    TEST_ASSERT_ERRNO(open("/ro1/a/b/c/d/deep.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/ro1/a/b/c/d/deep.txt", O_RDWR | O_TRUNC), EROFS);
    TEST_ASSERT_ERRNO(open("/ro1/a/b/c/d/new_deep.txt", O_WRONLY | O_CREAT, 0644), EROFS);

    /* --- 3. dirfd-relative and cwd-relative mutations MUST fail with EROFS --- */
    TEST_ASSERT_ERRNO(openat(ro_dfd, "hello.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(openat(ro_dfd, "hello.txt", O_RDWR), EROFS);
    TEST_ASSERT_ERRNO(openat(ro_dfd, "new_at.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(openat(sub_dfd, "nested.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(openat(sub_dfd, "new_sub.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(unlinkat(ro_dfd, "hello.txt", 0), EROFS);
    TEST_ASSERT_ERRNO(unlinkat(ro_dfd, "subdir", AT_REMOVEDIR), EROFS);
    TEST_ASSERT_ERRNO(mkdirat(ro_dfd, "newdir_at", 0755), EROFS);
    TEST_ASSERT_ERRNO(mknodat(ro_dfd, "fifo_at", S_IFIFO | 0644, 0), EROFS);
    TEST_ASSERT_ERRNO(symlinkat("/etc/os-release", ro_dfd, "sym_at"), EROFS);
    TEST_ASSERT_ERRNO(linkat(ro_dfd, "hello.txt", ro_dfd, "lnk_at", 0), EROFS);
    TEST_ASSERT_ERRNO(fchmodat(ro_dfd, "hello.txt", 0600, 0), EROFS);
    TEST_ASSERT_ERRNO(fchownat(ro_dfd, "hello.txt", 0, 0, 0), EROFS);
    TEST_ASSERT_ERRNO(utimensat(ro_dfd, "hello.txt", ts, 0), EROFS);
    TEST_ASSERT_ERRNO(faccessat(ro_dfd, "hello.txt", W_OK, 0), EROFS);
    TEST_ASSERT_ERRNO(faccessat(ro_dfd, "missing_at", W_OK, 0), ENOENT);

    TEST_ASSERT(chdir("/run/test-ro") == 0);
    TEST_ASSERT_ERRNO(open("hello.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("cwd_new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(unlink("hello.txt"), EROFS);
    TEST_ASSERT_ERRNO(mkdir("cwd_dir", 0755), EROFS);
    TEST_ASSERT(chdir("/") == 0);

    /* --- 4. Direct path & metadata mutating syscalls MUST fail with EROFS --- */
    int rw_src = open("/tmp/ro_test_src.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(rw_src >= 0 && write(rw_src, "src", 3) == 3);
    close(rw_src);

    TEST_ASSERT_ERRNO(unlink("/run/test-ro/hello.txt"), EROFS);
    TEST_ASSERT_ERRNO(rmdir("/run/test-ro/subdir"), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/run/test-ro/newdir", 0755), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/run/test-ro/subdir", 0755), EEXIST);
    TEST_ASSERT_ERRNO(mknod("/run/test-ro/fifo", S_IFIFO | 0644, 0), EROFS);
    TEST_ASSERT_ERRNO(symlink("/etc/os-release", "/run/test-ro/new_sym"), EROFS);
    TEST_ASSERT_ERRNO(link("/run/test-ro/hello.txt", "/run/test-ro/new_lnk"), EROFS);
    TEST_ASSERT_ERRNO(link("/tmp/ro_test_src.txt", "/run/test-ro/lnk_in"), EROFS);
    /* Cross-mount hardlink from RO bind into RW dir must fail EXDEV (never share host inode!) */
    TEST_ASSERT_ERRNO(link("/run/test-ro/hello.txt", "/tmp/ro_hardlink_escape"), EXDEV);
    TEST_ASSERT_ERRNO(linkat(ro_dfd, "hello.txt", AT_FDCWD, "/tmp/ro_hardlink_escape", 0), EXDEV);
    TEST_ASSERT_ERRNO(link("/run/test-ro/missing", "/tmp/ro_hardlink_escape"), ENOENT);

    TEST_ASSERT_ERRNO(rename("/run/test-ro/hello.txt", "/tmp/ro_moved_out"), EROFS);
    TEST_ASSERT_ERRNO(rename("/tmp/ro_test_src.txt", "/run/test-ro/moved_in"), EROFS);
    TEST_ASSERT_ERRNO(renameat(ro_dfd, "hello.txt", AT_FDCWD, "/tmp/ro_moved_out"), EROFS);
    TEST_ASSERT_ERRNO(renameat(AT_FDCWD, "/tmp/ro_test_src.txt", ro_dfd, "moved_in"), EROFS);
    TEST_ASSERT_ERRNO(syscall(SYS_renameat2, AT_FDCWD, "/tmp/ro_test_src.txt",
                              AT_FDCWD, "/run/test-ro/hello.txt", 0), EROFS);

    TEST_ASSERT_ERRNO(truncate("/run/test-ro/hello.txt", 0), EROFS);
    TEST_ASSERT_ERRNO(chmod("/run/test-ro/hello.txt", 0600), EROFS);
    TEST_ASSERT_ERRNO(chown("/run/test-ro/hello.txt", 0, 0), EROFS);
    TEST_ASSERT_ERRNO(lchown("/run/test-ro/link_to_hello", 0, 0), EROFS);
    TEST_ASSERT_ERRNO(utimensat(AT_FDCWD, "/run/test-ro/hello.txt", ts, 0), EROFS);

    TEST_ASSERT_ERRNO(setxattr("/run/test-ro/hello.txt", "user.jx", "v", 1, 0), EROFS);
    TEST_ASSERT_ERRNO(lsetxattr("/run/test-ro/hello.txt", "user.jx", "v", 1, 0), EROFS);
    TEST_ASSERT_ERRNO(removexattr("/run/test-ro/hello.txt", "user.jx"), EROFS);
    TEST_ASSERT_ERRNO(lremovexattr("/run/test-ro/hello.txt", "user.jx"), EROFS);

    TEST_ASSERT_ERRNO(access("/run/test-ro/hello.txt", W_OK), EROFS);
    TEST_ASSERT_ERRNO(access("/run/test-ro/hello.txt", R_OK | W_OK), EROFS);
    TEST_ASSERT_ERRNO(access("/run/test-ro/nonexistent", W_OK), ENOENT);
#ifdef SYS_faccessat2
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/run/test-ro/hello.txt", W_OK, 0), EROFS);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/run/test-ro/nonexistent", W_OK, 0), ENOENT);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/run/test-ro/nonexistent", W_OK, AT_SYMLINK_NOFOLLOW), ENOENT);
    TEST_ASSERT(syscall(SYS_faccessat2, AT_FDCWD, "/run/test-ro/dangle_ro", F_OK, AT_SYMLINK_NOFOLLOW) == 0);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, AT_FDCWD, "/run/test-ro/dangle_ro", W_OK, AT_SYMLINK_NOFOLLOW), EROFS);
#endif

    /* AF_UNIX bind on RO bind MUST fail EROFS (both abs and cwd-relative) */
    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
    TEST_ASSERT(sfd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, "/run/test-ro/bad.sock");
    TEST_ASSERT_ERRNO(bind(sfd, (struct sockaddr *)&un, sizeof(un)), EROFS);
    TEST_ASSERT(chdir("/run/test-ro") == 0);
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    strcpy(un.sun_path, "rel_bad.sock");
    TEST_ASSERT_ERRNO(bind(sfd, (struct sockaddr *)&un, sizeof(un)), EROFS);
    TEST_ASSERT(chdir("/") == 0);
    close(sfd);

    /* --- 5. fd-based & /proc magic symlink bypass prevention --- */
    int ro_fd = open("/run/test-ro/hello.txt", O_RDONLY);
    TEST_ASSERT(ro_fd >= 0);
    struct statfs fsfs;
    memset(&fsfs, 0, sizeof(fsfs));
    TEST_ASSERT(fstatfs(ro_fd, &fsfs) == 0);
    TEST_ASSERT((fsfs.f_flags & ST_RDONLY) != 0);
    TEST_ASSERT_ERRNO(fchmod(ro_fd, 0600), EROFS);
    TEST_ASSERT_ERRNO(fchmod(ro_dfd, 0700), EROFS);
    TEST_ASSERT_ERRNO(fchown(ro_fd, 0, 0), EROFS);
    TEST_ASSERT_ERRNO(fsetxattr(ro_fd, "user.jx", "v", 1, 0), EROFS);
    TEST_ASSERT_ERRNO(fremovexattr(ro_fd, "user.jx"), EROFS);
    TEST_ASSERT_ERRNO(futimens(ro_fd, ts), EROFS);
    TEST_ASSERT_ERRNO(syscall(SYS_utimensat, ro_fd, (const char *)NULL, ts, 0), EROFS);
    TEST_ASSERT_ERRNO(fchownat(ro_fd, "", 0, 0, AT_EMPTY_PATH), EROFS);
#ifdef SYS_faccessat2
    TEST_ASSERT(syscall(SYS_faccessat2, ro_fd, "", R_OK, AT_EMPTY_PATH) == 0);
    TEST_ASSERT_ERRNO(syscall(SYS_faccessat2, ro_fd, "", W_OK, AT_EMPTY_PATH), EROFS);
#endif
    /* linkat(AT_EMPTY_PATH) MUST NOT escape RO bind into RW dir (EXDEV) or create links inside RO bind (EROFS) */
    TEST_ASSERT_ERRNO(linkat(ro_fd, "", AT_FDCWD, "/tmp/ro_empty_escape", AT_EMPTY_PATH), EXDEV);
    TEST_ASSERT_ERRNO(linkat(ro_fd, "", ro_dfd, "empty_in_ro", AT_EMPTY_PATH), EROFS);
    {
        int rw_fd = open("/tmp/ro_test_src.txt", O_RDONLY);
        TEST_ASSERT(rw_fd >= 0);
        TEST_ASSERT_ERRNO(linkat(rw_fd, "", ro_dfd, "rw_empty_in_ro", AT_EMPTY_PATH), EROFS);
        close(rw_fd);
    }

    char pfd_path[128], pdir_path[256];
    snprintf(pfd_path, sizeof(pfd_path), "/proc/self/fd/%d", ro_fd);
    int re_rd = open(pfd_path, O_RDONLY);
    TEST_ASSERT(re_rd >= 0);
    close(re_rd);
    TEST_ASSERT_ERRNO(open(pfd_path, O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open(pfd_path, O_RDWR), EROFS);
    snprintf(pdir_path, sizeof(pdir_path), "/proc/self/fd/%d/via_procfd.txt", ro_dfd);
    TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY | O_CREAT, 0644), EROFS);
    snprintf(pdir_path, sizeof(pdir_path), "/proc/self/fd/%d/hello.txt", ro_dfd);
    TEST_ASSERT_ERRNO(unlink(pdir_path), EROFS);
    /* Host-passthrough write into RO mount's rw/ mountpoint dir via /proc/self/fd/<ro_dfd>/rw/ must fail EROFS */
    snprintf(pdir_path, sizeof(pdir_path), "/proc/self/fd/%d/rw/pwn_under_mount.txt", ro_dfd);
    TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY | O_CREAT, 0644), EROFS);

    /* /proc/self/task/<tid>/fd/<N> & /proc/self/cwd & /proc/self/task/<tid>/cwd bypass prevention */
    long tid = syscall(SYS_gettid);
    snprintf(pfd_path, sizeof(pfd_path), "/proc/self/task/%ld/fd/%d", tid, ro_fd);
    TEST_ASSERT_ERRNO(open(pfd_path, O_WRONLY), EROFS);
    snprintf(pfd_path, sizeof(pfd_path), "/proc/%d/task/%ld/fd/%d", (int)getpid(), tid, ro_fd);
    TEST_ASSERT_ERRNO(open(pfd_path, O_WRONLY), EROFS);

    TEST_ASSERT(chdir("/run/test-ro") == 0);
    TEST_ASSERT_ERRNO(open("/proc/self/cwd/hello.txt", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/proc/self/cwd/via_cwd.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(unlink("/proc/self/cwd/hello.txt"), EROFS);
    TEST_ASSERT_ERRNO(mkdir("/proc/self/cwd/pwn_cwd_dir", 0755), EROFS);
    TEST_ASSERT_ERRNO(open("/proc/self/cwd/rw/pwn_cwd_mount.txt", O_WRONLY | O_CREAT, 0644), EROFS);
    snprintf(pdir_path, sizeof(pdir_path), "/proc/self/task/%ld/cwd/hello.txt", tid);
    TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY), EROFS);
    /* Nested writable bind via /proc/self/cwd MUST still succeed */
    TEST_ASSERT(chdir("/run/test-ro/rw") == 0);
    int rw_cwd_fd = open("/proc/self/cwd/via_nested_cwd.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(rw_cwd_fd >= 0 && write(rw_cwd_fd, "ok", 2) == 2);
    close(rw_cwd_fd);
    TEST_ASSERT(unlink("/run/test-ro/rw/via_nested_cwd.txt") == 0);
    TEST_ASSERT(chdir("/") == 0);

    /* Lexical '..' on /proc/self/fd/<ro_dfd>/.. resolves to /proc/self/fd/ (cannot traverse host parent),
     * while /proc/self/root/<host_ro> is explicitly intercepted as EROFS. */
    const char *host_ro = getenv("TEST_RO_HOST_PATH");
    if (host_ro && host_ro[0] == '/') {
        const char *base = strrchr(host_ro, '/');
        if (base && base[1] != '\0') {
            snprintf(pdir_path, sizeof(pdir_path), "/proc/self/fd/%d/../%s/hello.txt", ro_dfd, base + 1);
            TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY), ENOENT);
        }
        snprintf(pdir_path, sizeof(pdir_path), "/proc/self/root%s/hello.txt", host_ro);
        TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(unlink(pdir_path), EROFS);
        snprintf(pdir_path, sizeof(pdir_path), "/proc/self/root%s/pwn_root.txt", host_ro);
        TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY | O_CREAT, 0644), EROFS);
    }

    /* Sibling/child PID /proc/<child>/fd/<N> & /proc/<child>/cwd bypass prevention */
    int p_ready[2], p_done[2];
    TEST_ASSERT(pipe(p_ready) == 0 && pipe(p_done) == 0);
    pid_t ch = fork();
    TEST_ASSERT(ch >= 0);
    if (ch == 0) {
        close(p_ready[0]);
        close(p_done[1]);
        if (chdir("/run/test-ro") != 0) _exit(91);
        int cfd = open("/run/test-ro/hello.txt", O_RDONLY);
        if (cfd < 0) _exit(92);
        if (write(p_ready[1], &cfd, sizeof(cfd)) != (ssize_t)sizeof(cfd)) _exit(93);
        char c = 0;
        if (read(p_done[0], &c, 1) < 0) _exit(94);
        close(cfd);
        _exit(0);
    }
    close(p_ready[1]);
    close(p_done[0]);
    int child_fd = -1;
    TEST_ASSERT(read(p_ready[0], &child_fd, sizeof(child_fd)) == (ssize_t)sizeof(child_fd) && child_fd >= 0);
    close(p_ready[0]);
    snprintf(pdir_path, sizeof(pdir_path), "/proc/%d/fd/%d", (int)ch, child_fd);
    TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY), EROFS);
    snprintf(pdir_path, sizeof(pdir_path), "/proc/%d/cwd/hello.txt", (int)ch);
    TEST_ASSERT_ERRNO(open(pdir_path, O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(unlink(pdir_path), EROFS);
    char go = 1;
    TEST_ASSERT(write(p_done[1], &go, 1) == 1);
    close(p_done[1]);
    int wst = 0;
    TEST_ASSERT(waitpid(ch, &wst, 0) == ch && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

    close(ro_fd);

    /* --- 6. Symlink crossings between RW and RO mounts --- */
    (void)unlink("/tmp/ro_sym_target.txt");
    (void)unlink("/tmp/ro_sym_created.txt");
    (void)unlink("/tmp/rw_link_to_ro");
    (void)unlink("/tmp/rw_link_to_ro_new");
    int tf = open("/tmp/ro_sym_target.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(tf >= 0 && write(tf, "orig", 4) == 4);
    close(tf);

    /* Symlink on RO -> RW target MUST allow writing target, while unlink on RO fails EROFS */
    int wvia = open("/run/test-ro/link_to_rw", O_WRONLY | O_TRUNC);
    TEST_ASSERT(wvia >= 0 && write(wvia, "from-ro-sym", 11) == 11);
    close(wvia);
    assert_file_content("/tmp/ro_sym_target.txt", "from-ro-sym");
    TEST_ASSERT(access("/run/test-ro/link_to_rw", W_OK) == 0);
    TEST_ASSERT_ERRNO(unlink("/run/test-ro/link_to_rw"), EROFS);

    /* Dangling symlink on RO -> RW target with O_CREAT MUST create RW target */
    int cvia = open("/run/test-ro/link_to_rw_new", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(cvia >= 0 && write(cvia, "created-rw", 10) == 10);
    close(cvia);
    assert_file_content("/tmp/ro_sym_created.txt", "created-rw");
    TEST_ASSERT(unlink("/tmp/ro_sym_created.txt") == 0);

    /* Symlink on RW -> RO target MUST fail EROFS on write/chmod/truncate/access(W_OK), but unlink(symlink) succeeds */
    TEST_ASSERT(symlink("/run/test-ro/hello.txt", "/tmp/rw_link_to_ro") == 0);
    TEST_ASSERT(symlink("/run/test-ro/blocked_via_sym.txt", "/tmp/rw_link_to_ro_new") == 0);
    assert_file_content("/tmp/rw_link_to_ro", "ro-payload-12345\n");
    TEST_ASSERT_ERRNO(open("/tmp/rw_link_to_ro", O_WRONLY), EROFS);
    TEST_ASSERT_ERRNO(open("/tmp/rw_link_to_ro_new", O_WRONLY | O_CREAT, 0644), EROFS);
    TEST_ASSERT_ERRNO(chmod("/tmp/rw_link_to_ro", 0600), EROFS);
    TEST_ASSERT_ERRNO(truncate("/tmp/rw_link_to_ro", 0), EROFS);
    TEST_ASSERT_ERRNO(access("/tmp/rw_link_to_ro", W_OK), EROFS);
    TEST_ASSERT(unlink("/tmp/rw_link_to_ro") == 0);
    TEST_ASSERT(unlink("/tmp/rw_link_to_ro_new") == 0);

    /* --- 7. Nested writable bind /run/test-ro/rw MUST remain writable --- */
    assert_file_content("/run/test-ro/rw/rw_init.txt", "rw-initial\n");
    TEST_ASSERT(access("/run/test-ro/rw/rw_init.txt", W_OK) == 0);

    int nwf = open("/run/test-ro/rw/from_nested_rw.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(nwf >= 0);
    const char *msg = is_dyn ? "nested-rw-dyn\n" : "nested-rw-static\n";
    TEST_ASSERT(write(nwf, msg, strlen(msg)) == (ssize_t)strlen(msg));
    close(nwf);
    assert_file_content("/run/test-ro/rw/from_nested_rw.txt", msg);

    /* dirfd-relative into nested writable bind from RO parent dirfd MUST succeed */
    int via_ro = openat(ro_dfd, "rw/via_ro_dfd.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(via_ro >= 0 && write(via_ro, "ok", 2) == 2);
    close(via_ro);
    TEST_ASSERT(chmod("/run/test-ro/rw/via_ro_dfd.txt", 0600) == 0);
    TEST_ASSERT(truncate("/run/test-ro/rw/via_ro_dfd.txt", 1) == 0);
    TEST_ASSERT(rename("/run/test-ro/rw/via_ro_dfd.txt", "/run/test-ro/rw/renamed.txt") == 0);
    TEST_ASSERT(unlink("/run/test-ro/rw/renamed.txt") == 0);

    /* /run/test-ro/hello.txt MUST still be completely untouched */
    assert_file_content("/run/test-ro/hello.txt", "ro-payload-12345\n");

    close(sub_dfd);
    close(ro_dfd);
    TEST_ASSERT(unlink("/tmp/ro_test_src.txt") == 0);
    TEST_ASSERT(unlink("/tmp/ro_sym_target.txt") == 0);
}

static void check_mountinfo_has(const char *needle) {
    int fd = open("/proc/self/mountinfo", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    char buf[16384];
    ssize_t total = 0;
    while (total < (ssize_t)sizeof(buf) - 1) {
        ssize_t n = read(fd, buf + total, sizeof(buf) - 1 - (size_t)total);
        if (n <= 0) break;
        total += n;
    }
    close(fd);
    buf[total] = '\0';
    TEST_ASSERT(strstr(buf, needle) != NULL);
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--explicit-rw") == 0) {
        int fd = open("/run/test-rw/explicit_rw.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        TEST_ASSERT(fd >= 0 && write(fd, "rw-ok", 5) == 5);
        close(fd);
        printf("EXPLICIT_RW_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--ro-root-combo") == 0) {
        /* Combined --ro-root + -w <rw_dir> + -b <ro_host>:/run/test-ro:ro regression:
         * verify root is RO, -w /tmp and -w /run are RW, while CLI :ro binds (/run/test-ro, /ro1)
         * stay DMNT_RDONLY | DMNT_LOCK_RDONLY even when parent/exact/subpath -w flags are passed. */
        struct statfs sfs;
        TEST_ASSERT(statfs("/", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
        TEST_ASSERT(statfs("/etc", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
        TEST_ASSERT(statfs("/tmp", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
        TEST_ASSERT(statfs("/run", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);
        TEST_ASSERT(statfs("/run/test-ro", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
        TEST_ASSERT(statfs("/ro1", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) != 0);
        TEST_ASSERT(statfs("/run/test-ro/rw", &sfs) == 0 && (sfs.f_flags & ST_RDONLY) == 0);

        TEST_ASSERT_ERRNO(open("/etc/ro_root_combo.txt", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(open("/run/test-ro/subdir/combo_sub.txt", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(rmdir("/tmp"), EROFS);
        TEST_ASSERT_ERRNO(rmdir("/run/test-ro/rw"), EROFS);

        /* Writable /run (whitelisted via -w /run) MUST allow creating sibling files alongside :ro /run/test-ro */
        int run_fd = open("/run/combo_run_rw.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        TEST_ASSERT(run_fd >= 0 && write(run_fd, "run-rw-ok", 9) == 9);
        close(run_fd);
        TEST_ASSERT(unlink("/run/combo_run_rw.txt") == 0);

        check_mountinfo_has(" / / ro ");
        check_mountinfo_has(" /tmp rw ");
        check_mountinfo_has(" /run rw ");
        check_mountinfo_has(" /run/test-ro ro ");
        check_mountinfo_has(" /run/test-ro/rw rw ");

        /* Full RO + nested RW matrix MUST pass under --ro-root */
        check_ro_and_nested_rw(1);

        /* CLI :ro bind MUST stay locked against MS_REMOUNT and mount_setattr even under --ro-root */
        TEST_ASSERT_ERRNO(mount(NULL, "/run/test-ro", NULL, MS_REMOUNT | MS_BIND, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount(NULL, "/ro1", NULL, MS_REMOUNT | MS_BIND, NULL), EPERM);
#ifdef SYS_mount_setattr
        struct mount_attr ma;
        memset(&ma, 0, sizeof(ma));
        ma.attr_clr = MOUNT_ATTR_RDONLY;
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/run/test-ro", 0, &ma, sizeof(ma)), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/run", AT_RECURSIVE, &ma, sizeof(ma)), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/", AT_RECURSIVE, &ma, sizeof(ma)), EPERM);
#endif
        TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY), EROFS);

        printf("RO_ROOT_COMBO_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--dyn-ns") == 0) {
        /* Transition from static mode into dynamic mount namespace */
        TEST_ASSERT(unshare(CLONE_NEWNS) == 0);

        /* Verify /proc/self/mountinfo reflects seeded :ro and :rw CLI binds */
        check_mountinfo_has(" /run/test-ro ro ");
        check_mountinfo_has(" /run/test-ro/rw rw ");

        /* Verify RO & nested RW enforcement remains intact in dynamic mode */
        check_ro_and_nested_rw(1);

        /* Verify dynamic bind of a :ro mount inherits DMNT_RDONLY and DMNT_LOCK_RDONLY */
        TEST_ASSERT(mkdir("/tmp/dyn_rebind_ro", 0755) == 0 || errno == EEXIST);
        TEST_ASSERT(mount("/run/test-ro", "/tmp/dyn_rebind_ro", NULL, MS_BIND, NULL) == 0);
        assert_file_content("/tmp/dyn_rebind_ro/hello.txt", "ro-payload-12345\n");
        TEST_ASSERT_ERRNO(open("/tmp/dyn_rebind_ro/hello.txt", O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/dyn_rebind_ro/new.txt", O_WRONLY | O_CREAT, 0644), EROFS);
        TEST_ASSERT_ERRNO(unlink("/tmp/dyn_rebind_ro/hello.txt"), EROFS);

        /* Verify MS_REMOUNT and mount_setattr CANNOT clear RDONLY on locked CLI :ro mounts or their rebinds */
        TEST_ASSERT_ERRNO(mount(NULL, "/run/test-ro", NULL, MS_REMOUNT | MS_BIND, NULL), EPERM);
        TEST_ASSERT_ERRNO(mount(NULL, "/tmp/dyn_rebind_ro", NULL, MS_REMOUNT | MS_BIND, NULL), EPERM);
        /* Remounting while keeping MS_RDONLY (e.g. adding MS_NOEXEC) MUST succeed */
        TEST_ASSERT(mount(NULL, "/tmp/dyn_rebind_ro", NULL, MS_REMOUNT | MS_BIND | MS_RDONLY | MS_NOEXEC, NULL) == 0);
#ifdef SYS_mount_setattr
        struct mount_attr ma;
        memset(&ma, 0, sizeof(ma));
        ma.attr_clr = MOUNT_ATTR_RDONLY;
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/run/test-ro", 0, &ma, sizeof(ma)), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/tmp/dyn_rebind_ro", 0, &ma, sizeof(ma)), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_mount_setattr, AT_FDCWD, "/", AT_RECURSIVE, &ma, sizeof(ma)), EPERM);
#endif
        TEST_ASSERT_ERRNO(open("/run/test-ro/hello.txt", O_WRONLY), EROFS);
        TEST_ASSERT_ERRNO(open("/tmp/dyn_rebind_ro/hello.txt", O_WRONLY), EROFS);

        printf("RO_BIND_DYN_OK\n");
        return 0;
    }

    check_ro_and_nested_rw(0);
    printf("RO_BIND_STATIC_OK\n");
    return 0;
}
