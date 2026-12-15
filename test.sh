#!/usr/bin/env bash
set -euo pipefail

ROOT="$(mktemp -d /tmp/lkernel-test.XXXXXX)"
BIND_HOST="$(mktemp -d /tmp/lkernel-bind.XXXXXX)"
BIND_SUB="$(mktemp -d /tmp/lkernel-bindsub.XXXXXX)"
BIND_LINK="${BIND_HOST}-link"
ln -s "$BIND_HOST" "$BIND_LINK"
echo "hello-from-host" > "$BIND_HOST/hi.txt"
echo "hello-from-sub" > "$BIND_SUB/sub.txt"
trap 'rm -rf "$ROOT" "$BIND_HOST" "$BIND_SUB" "$BIND_LINK"' EXIT

echo "[1/3] Building synthetic FHS/Arch-style glibc rootfs (with absolute symlinks)..."
mkdir -p "$ROOT/usr/bin" "$ROOT/usr/lib" "$ROOT/etc" "$ROOT/tmp" "$ROOT/dev/shm"
ln -s /usr/bin "$ROOT/bin"
ln -s /usr/lib "$ROOT/lib"
ln -s /usr/lib "$ROOT/lib64"

# Copy host glibc + dynamic linker into virtual /usr/lib so guest sees standard Arch/FHS paths
LD_HOST="$(ldd /bin/sh | awk '/ld-linux-x86-64\.so\.2/ {print $1; exit}')"
LIBC_HOST="$(ldd /bin/sh | awk '/libc\.so\.6/ {print $3; exit}')"
cp -L "$LD_HOST" "$ROOT/usr/lib/ld-linux-x86-64.so.2"
cp -L "$LIBC_HOST" "$ROOT/usr/lib/libc.so.6"

cat > "$ROOT/etc/os-release" <<'EOF'
NAME="Synthetic ArchDroid Test RootFS"
ID=archdroid-test
EOF

# Build a guest helper binary linked against standard /lib64/ld-linux-x86-64.so.2 (NOT /nix/store)
cat > "$ROOT/tmp/guest_check.c" <<'EOF'
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/sem.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

static void *worker(void *arg) {
    int id = *(int *)arg;
    char path[64];
    snprintf(path, sizeof(path), "/tmp/thread_%d.txt", id);
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0644);
    assert(fd >= 0);
    assert(write(fd, "ok", 2) == 2);
    close(fd);
    return (void *)(long)(id + 100);
}

static void *spawn_worker(void *arg) {
    (void)arg;
    pid_t cp = fork();
    if (cp == 0) {
        char *a[] = { "/bin/guest_check", "--child", NULL };
        execv("/bin/guest_check", a);
        _exit(127);
    }
    int st2 = 0;
    assert(cp > 0 && waitpid(cp, &st2, 0) == cp);
    assert(WIFEXITED(st2) && WEXITSTATUS(st2) == 42);
    return (void *)1L;
}

static void *sleep_worker(void *arg) {
    (void)arg;
    for (;;) pause();
}

static void *exec_from_worker(void *arg) {
    (void)arg;
    char *a[] = { "/bin/guest_check", "--child", NULL };
    execv("/bin/guest_check", a);
    _exit(127);
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--bind") == 0) {
        char buf[64] = {0}, cwd[256] = {0};
        FILE *bf = fopen("/mnt/shared/hi.txt", "r");
        assert(bf && fgets(buf, sizeof(buf), bf) && strncmp(buf, "hello-from-host", 15) == 0);
        fclose(bf);
        bf = fopen("/mnt/shared/sub/sub.txt", "r");
        assert(bf && fgets(buf, sizeof(buf), bf) && strncmp(buf, "hello-from-sub", 14) == 0);
        fclose(bf);
        assert(chdir("/mnt/shared") == 0 && getcwd(cwd, sizeof(cwd)) && strcmp(cwd, "/mnt/shared") == 0);
        assert(chdir("..") == 0 && getcwd(cwd, sizeof(cwd)) && strcmp(cwd, "/mnt") == 0);
        bf = fopen("/mnt/shared/from_guest.txt", "w");
        assert(bf && fputs("guest-ok", bf) >= 0);
        fclose(bf);
        printf("BIND_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--uid") == 0) {
        printf("UID=%u\n", (unsigned)geteuid());
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--child") == 0) {
        char exe[256] = {0};
        ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
        assert(n > 0);
        assert(strcmp(exe, "/usr/bin/guest_check") == 0);
        printf("CHILD_OK:%s\n", exe);
        return 42;
    }

    /* 1. Fake root + virtual cwd */
    assert(geteuid() == 0);
    assert(getegid() == 0);
    char cwd[256];
    assert(getcwd(cwd, sizeof(cwd)) != NULL);
    assert(strcmp(cwd, "/") == 0);
    assert(chdir("/etc") == 0);
    assert(getcwd(cwd, sizeof(cwd)) != NULL);
    assert(strcmp(cwd, "/etc") == 0);
    assert(chdir("/") == 0);

    /* 2. Virtualized /etc/os-release + absolute symlink resolution + /proc/self/exe */
    FILE *f = fopen("/etc/os-release", "r");
    assert(f != NULL);
    char line[256] = {0};
    assert(fgets(line, sizeof(line), f) != NULL);
    fclose(f);
    assert(strstr(line, "Synthetic ArchDroid Test RootFS") != NULL);

    char exe[256] = {0};
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    assert(n > 0);
    assert(strcmp(exe, "/usr/bin/guest_check") == 0);
    char pid_exe[64], pid_buf[256] = {0}, real_buf[4096] = {0};
    snprintf(pid_exe, sizeof(pid_exe), "/proc/%d/exe", (int)getpid());
    n = readlink(pid_exe, pid_buf, sizeof(pid_buf) - 1);
    assert(n > 0 && strcmp(pid_buf, "/usr/bin/guest_check") == 0);
    assert(realpath("/proc/self/exe", real_buf) != NULL && strcmp(real_buf, "/usr/bin/guest_check") == 0);
    struct stat exe_st, bin_st, lex_st;
    assert(stat("/proc/self/exe", &exe_st) == 0 && stat("/usr/bin/guest_check", &bin_st) == 0);
    assert(exe_st.st_ino == bin_st.st_ino && exe_st.st_dev == bin_st.st_dev);
    assert(lstat("/proc/self/exe", &lex_st) == 0 && S_ISLNK(lex_st.st_mode));

    /* 3. Absolute symlink jailed inside rootfs + .. clamp + dangling lchown + fake stat uid */
    assert(symlink("/etc/os-release", "/tmp/abs_link") == 0);
    int fd = open("/../../../../tmp/abs_link", O_RDONLY);
    assert(fd >= 0);
    struct stat st;
    assert(fstat(fd, &st) == 0 && st.st_uid == 0 && st.st_gid == 0);
    close(fd);
    assert(stat("/etc/os-release", &st) == 0 && st.st_uid == 0 && st.st_gid == 0);
    assert(symlink("/nonexistent-target", "/tmp/dangling") == 0);
    assert(lchown("/tmp/dangling", 0, 0) == 0);

    /* 3a. Empty-path readlinkat on O_PATH|O_NOFOLLOW symlink fd (systemd-tmpfiles) + inotify_add_watch */
    int lfd = open("/tmp/abs_link", O_PATH | O_NOFOLLOW);
    assert(lfd >= 0);
    char lbuf[64] = {0};
    assert(readlinkat(lfd, "", lbuf, sizeof(lbuf) - 1) == 15 && strcmp(lbuf, "/etc/os-release") == 0);
    close(lfd);
    int ifd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    assert(ifd >= 0 && inotify_add_watch(ifd, "/etc/os-release", IN_MODIFY) >= 0);
    close(ifd);

    /* 3b. Long AF_UNIX socket (>108B host path via /proc/self/fd/<dirfd>/<base>) + chroot("/") */
    char longdir[128] = "/tmp/";
    memset(longdir + 5, 'u', 85);
    longdir[90] = '\0';
    assert(mkdir(longdir, 0755) == 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s/s.sock", longdir);
    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    int cli = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(srv >= 0 && cli >= 0);
    assert(bind(srv, (struct sockaddr *)&un, sizeof(un)) == 0);
    assert(listen(srv, 1) == 0);
    assert(connect(cli, (struct sockaddr *)&un, sizeof(un)) == 0);
    int acc = accept(srv, NULL, NULL);
    assert(acc >= 0);
    struct ucred cred = { .pid = -1, .uid = 99999, .gid = 99999 };
    socklen_t clen = sizeof(cred);
    assert(getsockopt(acc, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0);
    assert(cred.pid == getpid() && cred.uid == 0 && cred.gid == 0);
    int one = 1;
    assert(setsockopt(acc, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
    char z = '\0';
    struct iovec siov = { .iov_base = &z, .iov_len = 1 };
    union { char buf[CMSG_SPACE(sizeof(struct ucred))]; struct cmsghdr align; } cu;
    memset(&cu, 0, sizeof(cu));
    struct msghdr sm = { .msg_iov = &siov, .msg_iovlen = 1, .msg_control = cu.buf, .msg_controllen = sizeof(cu.buf) };
    struct cmsghdr *cm = CMSG_FIRSTHDR(&sm);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_CREDENTIALS;
    cm->cmsg_len = CMSG_LEN(sizeof(struct ucred));
    struct ucred sc = { .pid = getpid(), .uid = 0, .gid = 0 };
    memcpy(CMSG_DATA(cm), &sc, sizeof(sc));
    assert(sendmsg(cli, &sm, 0) == 1);
    memcpy(&sc, CMSG_DATA(cm), sizeof(sc));
    assert(sc.uid == 0 && sc.gid == 0);
    char rz = 'x';
    struct iovec riov = { .iov_base = &rz, .iov_len = 1 };
    memset(&cu, 0, sizeof(cu));
    struct msghdr rm = { .msg_iov = &riov, .msg_iovlen = 1, .msg_control = cu.buf, .msg_controllen = sizeof(cu.buf) };
    assert(recvmsg(acc, &rm, 0) == 1 && rz == '\0');
    int got_cred = 0;
    for (struct cmsghdr *rcm = CMSG_FIRSTHDR(&rm); rcm; rcm = CMSG_NXTHDR(&rm, rcm)) {
        if (rcm->cmsg_level == SOL_SOCKET && rcm->cmsg_type == SCM_CREDENTIALS) {
            struct ucred rc;
            memcpy(&rc, CMSG_DATA(rcm), sizeof(rc));
            assert(rc.pid == getpid() && rc.uid == 0 && rc.gid == 0);
            got_cred = 1;
        }
    }
    assert(got_cred == 1);
    close(acc); close(cli); close(srv);
    assert(chroot("/") == 0);

    /* 3b2. Virtual supplementary groups + permanent privilege drop (sshd permanently_set_uid) */
    gid_t grps[8] = {0};
    assert(getgroups(8, grps) == 1 && grps[0] == 0);
    pid_t cpid = fork();
    if (cpid == 0) {
        gid_t g1 = 65534;
        assert(setgroups(1, &g1) == 0);
        assert(setresgid(65534, 65534, 65534) == 0);
        assert(setresuid(65534, 65534, 65534) == 0);
        assert(getuid() == 65534 && geteuid() == 65534 && getgid() == 65534 && getegid() == 65534);
        assert(setgid(0) == -1 && errno == EPERM);
        assert(setegid(0) == -1 && errno == EPERM);
        assert(setuid(0) == -1 && errno == EPERM);
        assert(seteuid(0) == -1 && errno == EPERM);
        assert(setgroups(0, NULL) == -1 && errno == EPERM);
        assert(chroot("/") == -1 && errno == EPERM);
        _exit(0);
    }
    int cst = 0;
    assert(cpid > 0 && waitpid(cpid, &cst, 0) == cpid && WIFEXITED(cst) && WEXITSTATUS(cst) == 0);

    /* 3c. rt_sigprocmask must persist across SIGSYS/rt_sigreturn, while never blocking SIGSYS */
    sigset_t sset, sold;
    sigemptyset(&sset);
    sigaddset(&sset, SIGTTOU);
    sigaddset(&sset, SIGSYS);
    assert(sigprocmask(SIG_BLOCK, &sset, NULL) == 0);
    sigemptyset(&sold);
    assert(sigprocmask(SIG_BLOCK, NULL, &sold) == 0);
    assert(sigismember(&sold, SIGTTOU) == 1);
    assert(sigismember(&sold, SIGSYS) == 0);
    assert(sigprocmask(SIG_UNBLOCK, &sset, NULL) == 0);
    assert(sigprocmask(SIG_BLOCK, NULL, &sold) == 0);
    assert(sigismember(&sold, SIGTTOU) == 0);

    /* 3d. Guest undersized sigaltstack (<32 KiB) is ignored (Nix safety), >=32 KiB persists via uc_stack (Go) */
    void *fake_stk = mmap(NULL, 16384, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(fake_stk != MAP_FAILED);
    stack_t nss = { .ss_sp = fake_stk, .ss_flags = 0, .ss_size = 16384 }, oss = {0};
    assert(sigaltstack(&nss, &oss) == 0 && (oss.ss_flags & SS_DISABLE));
    assert(munmap(fake_stk, 16384) == 0);
    assert(access("/etc/os-release", F_OK) == 0);
    void *big_stk = mmap(NULL, 32768, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(big_stk != MAP_FAILED);
    stack_t bss = { .ss_sp = big_stk, .ss_flags = 0, .ss_size = 32768 };
    assert(sigaltstack(&bss, NULL) == 0);
    assert(sigaltstack(NULL, &oss) == 0 && oss.ss_sp == big_stk && oss.ss_size == 32768 && !(oss.ss_flags & SS_DISABLE));
    stack_t dss = { .ss_flags = SS_DISABLE };
    assert(sigaltstack(&dss, NULL) == 0);
    assert(munmap(big_stk, 32768) == 0);
    assert(strcmp(getenv("TMPDIR"), "/tmp") == 0);

    /* 4. posix_spawn (uses clone(CLONE_VM|CLONE_VFORK) in glibc!) + execve */
    char *cargv[] = { "/bin/guest_check", "--child", NULL };
    pid_t pid = -1;
    assert(posix_spawn(&pid, "/bin/guest_check", NULL, NULL, cargv, environ) == 0);
    int status = 0;
    assert(waitpid(pid, &status, 0) == pid);
    assert(WIFEXITED(status) && WEXITSTATUS(status) == 42);

    /* 4b. fork()+execve() from inside a worker pthread (regression for rustc/go altstack reset) */
    pthread_t sp_th;
    void *sp_res = NULL;
    assert(pthread_create(&sp_th, NULL, spawn_worker, NULL) == 0);
    assert(pthread_join(sp_th, &sp_res) == 0 && (long)sp_res == 1L);

    /* 4c. Multithreaded execve() without fork() (main thread & worker thread; Node process.execve / nix shell) */
    for (int iter = 0; iter < 5; iter++) for (int mode = 0; mode < 2; mode++) {
        pid_t mp = fork();
        if (mp == 0) {
            pthread_t sl[6];
            for (int i = 0; i < 6; i++) assert(pthread_create(&sl[i], NULL, sleep_worker, NULL) == 0);
            if (mode == 0) {
                char *a[] = { "/bin/guest_check", "--child", NULL };
                execv("/bin/guest_check", a);
                _exit(127);
            } else {
                pthread_t ew;
                assert(pthread_create(&ew, NULL, exec_from_worker, NULL) == 0);
                for (;;) pause();
            }
        }
        int mst = 0;
        assert(mp > 0 && waitpid(mp, &mst, 0) == mp && WIFEXITED(mst) && WEXITSTATUS(mst) == 42);
    }

    /* 5. Real pthread_create (untrapped hot clone!) + concurrent trapped openat */
    pthread_t th[4];
    int ids[4] = {0, 1, 2, 3};
    for (int i = 0; i < 4; i++) assert(pthread_create(&th[i], NULL, worker, &ids[i]) == 0);
    for (int i = 0; i < 4; i++) {
        void *res = NULL;
        assert(pthread_join(th[i], &res) == 0);
        assert((long)res == i + 100);
    }

    /* 6. Shebang script execution */
    int sfd = open("/tmp/run_shebang", O_CREAT | O_WRONLY | O_TRUNC, 0755);
    assert(sfd >= 0);
    const char *script = "#!/bin/guest_check --child\n";
    assert(write(sfd, script, strlen(script)) == (ssize_t)strlen(script));
    close(sfd);
    char *sargv[] = { "/tmp/run_shebang", NULL };
    assert(posix_spawn(&pid, "/tmp/run_shebang", NULL, NULL, sargv, environ) == 0);
    assert(waitpid(pid, &status, 0) == pid);
    assert(WIFEXITED(status) && WEXITSTATUS(status) == 42);

    /* 6b. SysV IPC (shm/sem) cross-process sharing, SHM_DEST attach, SEM_UNDO on SIGKILL, EIDRM */
    {
        key_t sk = 0x123456;
        assert(shmget(sk, 4096, 0600) == -1 && errno == ENOENT);
        int shmid = shmget(sk, 100, IPC_CREAT | IPC_EXCL | 0600);
        assert(shmid >= 0);
        assert(shmget(sk, 100, IPC_CREAT | IPC_EXCL | 0600) == -1 && errno == EEXIST);
        assert(shmget(sk, 0, 0600) == shmid);
        char *sm = shmat(shmid, NULL, 0);
        assert(sm != (void *)-1);
        strcpy(sm, "sysv-ok");
        struct shmid_ds sds;
        assert(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_segsz == 100 && sds.shm_nattch == 1);
        /* Mark IPC_RMID while attached; another process must still be able to shmat (XShm pattern) */
        assert(shmctl(shmid, IPC_RMID, NULL) == 0);
        assert(shmget(sk, 0, 0600) == -1 && errno == ENOENT);
        pid_t sp = fork();
        if (sp == 0) {
            char *cm = shmat(shmid, NULL, SHM_RDONLY);
            assert(cm != (void *)-1 && strcmp(cm, "sysv-ok") == 0);
            struct shmid_ds cds;
            assert(shmctl(shmid, IPC_STAT, &cds) == 0 && cds.shm_nattch == 2);
            assert(shmdt(cm) == 0);
            _exit(0);
        }
        int sst = 0;
        assert(sp > 0 && waitpid(sp, &sst, 0) == sp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);
        assert(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);
        /* Attach in child and execve() to verify sysv_on_exec detaches accounting */
        pid_t ep = fork();
        if (ep == 0) {
            char *em = shmat(shmid, NULL, 0);
            assert(em != (void *)-1);
            char *a[] = { "/bin/guest_check", "--uid", NULL };
            execv("/bin/guest_check", a);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &sst, 0) == ep && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);
        assert(shmctl(shmid, IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);
        assert(shmdt(sm) == 0);
        assert(shmctl(shmid, IPC_STAT, &sds) == -1 && errno == EINVAL);

        int semid = semget(IPC_PRIVATE, 2, IPC_CREAT | 0600);
        assert(semid >= 0);
        unsigned short initv[2] = { 1, 0 }, gotv[2] = { 0, 0 };
        union { int val; struct semid_ds *buf; unsigned short *array; } su;
        su.array = initv;
        assert(semctl(semid, 0, SETALL, su) == 0);
        su.array = gotv;
        assert(semctl(semid, 0, GETALL, su) == 0 && gotv[0] == 1 && gotv[1] == 0);
        struct semid_ds semds;
        su.buf = &semds;
        assert(semctl(semid, 0, IPC_STAT, su) == 0 && semds.sem_nsems == 2);

        struct sembuf dec_nowait = { 1, -1, IPC_NOWAIT };
        assert(semop(semid, &dec_nowait, 1) == -1 && errno == EAGAIN);
        struct sembuf dec_wait = { 1, -1, 0 };
        struct timespec short_to = { 0, 30000000L };
        assert(semtimedop(semid, &dec_wait, 1, &short_to) == -1 && errno == EAGAIN);

        /* Cross-process wake via semop */
        pid_t wp = fork();
        if (wp == 0) {
            struct timespec sl = { 0, 20000000L };
            nanosleep(&sl, NULL);
            struct sembuf inc = { 1, 1, 0 };
            assert(semop(semid, &inc, 1) == 0);
            _exit(0);
        }
        assert(wp > 0 && semop(semid, &dec_wait, 1) == 0);
        assert(waitpid(wp, &sst, 0) == wp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);

        /* SEM_UNDO recovery after SIGKILL */
        pid_t kp = fork();
        if (kp == 0) {
            struct sembuf lock_undo = { 0, -1, SEM_UNDO };
            struct sembuf ready = { 1, 1, 0 };
            assert(semop(semid, &lock_undo, 1) == 0);
            assert(semop(semid, &ready, 1) == 0);
            for (;;) pause();
        }
        assert(kp > 0 && semop(semid, &dec_wait, 1) == 0);
        assert(semctl(semid, 0, GETVAL) == 0);
        assert(kill(kp, SIGKILL) == 0);
        assert(waitpid(kp, &sst, 0) == kp);
        struct sembuf lock0 = { 0, -1, 0 };
        struct timespec undo_to = { 1, 0 };
        assert(semtimedop(semid, &lock0, 1, &undo_to) == 0);

        /* IPC_RMID wakes blocked waiter with EIDRM */
        pid_t rp = fork();
        if (rp == 0) {
            struct sembuf w0 = { 0, -1, 0 };
            int rc = semop(semid, &w0, 1);
            _exit((rc == -1 && errno == EIDRM) ? 0 : 1);
        }
        struct timespec sl2 = { 0, 25000000L };
        nanosleep(&sl2, NULL);
        assert(semctl(semid, 0, IPC_RMID) == 0);
        assert(rp > 0 && waitpid(rp, &sst, 0) == rp && WIFEXITED(sst) && WEXITSTATUS(sst) == 0);

        struct if_nameindex *ni = if_nameindex();
        assert(ni != NULL);
        if_freenameindex(ni);
        struct ifaddrs *ifa = NULL;
        assert(getifaddrs(&ifa) == 0);
        if (ifa) freeifaddrs(ifa);
    }

    /* 7. Syscall micro-benchmark: untrapped hot path (getpid) vs trapped path (access) */
    struct timespec t0, t1, t2;
    const int N = 100000;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    for (int i = 0; i < N; i++) (void)getpid();
    clock_gettime(CLOCK_MONOTONIC, &t1);
    for (int i = 0; i < 10000; i++) (void)access("/etc/os-release", F_OK);
    clock_gettime(CLOCK_MONOTONIC, &t2);

    double ns_hot = ((t1.tv_sec - t0.tv_sec) * 1e9 + (t1.tv_nsec - t0.tv_nsec)) / N;
    double ns_trap = ((t2.tv_sec - t1.tv_sec) * 1e9 + (t2.tv_nsec - t1.tv_nsec)) / 10000.0;
    printf("ALL_CHECKS_PASSED hot_getpid=%.1fns trapped_access=%.1fns\n", ns_hot, ns_trap);
    return 0;
}
EOF

gcc -O2 -Wl,--dynamic-linker=/lib64/ld-linux-x86-64.so.2 -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib \
    "$ROOT/tmp/guest_check.c" -o "$ROOT/usr/bin/guest_check"

echo "[2/3] Running glibc self-checks inside lkernel..."
./lkernel "$ROOT" /bin/guest_check

echo "[3/4] Checking --no-fake-root preserves real UID..."
OUT="$(./lkernel --no-fake-root "$ROOT" /bin/guest_check --uid)"
EXPECTED="UID=$(id -u)"
[ "$OUT" = "$EXPECTED" ] || { echo "Expected $EXPECTED, got $OUT"; exit 1; }

echo "[4/4] Checking -b bind mounts (symlinked host, nested bind, cwd round-trip, .. escape)..."
mkdir -p "$ROOT/mnt/shared/sub"
BOUT="$(./lkernel -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/guest_check --bind)"
[ "$BOUT" = "BIND_OK" ] || { echo "Expected BIND_OK, got $BOUT"; exit 1; }
[ "$(cat "$BIND_HOST/from_guest.txt")" = "guest-ok" ] || { echo "Bind write missing on host"; exit 1; }
echo "TEST_SUITE_OK ($OUT, $BOUT)"
