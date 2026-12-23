#define _GNU_SOURCE
#include "harness.h"

#include <pthread.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>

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
    TEST_ASSERT_ERRNO(open("/tmp/no_such_parent/file", O_CREAT | O_WRONLY, 0644), ENOENT);
    int dfd = open("/tmp/dangling", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(dfd >= 0);
    close(dfd);
    TEST_ASSERT(unlink("/nonexistent-target") == 0);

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

    printf("FS_PATH_OK\n");
    return 0;
}
