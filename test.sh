#!/usr/bin/env bash
set -euo pipefail

ROOT="$(mktemp -d /tmp/lkernel-test.XXXXXX)"
BIND_HOST="$(mktemp -d /tmp/lkernel-bind.XXXXXX)"
BIND_SUB="$(mktemp -d /tmp/lkernel-bindsub.XXXXXX)"
BIND_LINK="${BIND_HOST}-link"
ln -s "$BIND_HOST" "$BIND_LINK"
echo "hello-from-host" > "$BIND_HOST/hi.txt"
echo "hello-from-sub" > "$BIND_SUB/sub.txt"
trap 'chmod -R u+w "$ROOT/nix" 2>/dev/null || true; rm -rf "$ROOT" "$BIND_HOST" "$BIND_SUB" "$BIND_LINK"' EXIT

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
NAME="Synthetic Oronix Test RootFS"
ID=oronix-test
EOF

# Build a guest helper binary linked against standard /lib64/ld-linux-x86-64.so.2 (NOT /nix/store)
cat > "$ROOT/tmp/guest_check.c" <<'EOF'
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <ifaddrs.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <dirent.h>
#include <spawn.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/auxv.h>
#include <sys/sem.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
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
    char **a = (char **)arg;
    if (a && a[0]) {
        execv(a[0], a);
    } else {
        char *def[] = { "/bin/guest_check", "--child", NULL };
        execv("/bin/guest_check", def);
    }
    _exit(127);
}

static volatile sig_atomic_t g_got_sigsys;
static volatile int g_last_si_code;
static volatile int g_last_si_errno;
static volatile int g_last_si_syscall;
static char g_last_trap_path[128];

static void guest_sigsys_fn(int sig, siginfo_t *info, void *uctx) {
    assert(sig == SIGSYS && info != NULL && uctx != NULL);
    g_got_sigsys++;
    g_last_si_code = info->si_code;
    g_last_si_errno = info->si_errno;
    g_last_si_syscall = info->si_syscall;
    /* Exercise re-entrant lkernel-trapped syscall inside guest SIGSYS (Chromium Trap::SigSys pattern) */
    sigset_t m;
    sigemptyset(&m);
    sigaddset(&m, SIGBUS);
    assert(syscall(SYS_rt_sigprocmask, SIG_BLOCK, &m, NULL, 8) == 0);
    if (info->si_code == 1 /* SYS_SECCOMP */) {
        ucontext_t *uc = (ucontext_t *)uctx;
        long nr = uc->uc_mcontext.gregs[REG_RAX];
        if (nr == SYS_openat) {
            const char *p = (const char *)uc->uc_mcontext.gregs[REG_RSI];
            strncpy(g_last_trap_path, p ? p : "", sizeof(g_last_trap_path) - 1);
            g_last_trap_path[sizeof(g_last_trap_path) - 1] = '\0';
            uc->uc_mcontext.gregs[REG_RAX] = 1234;
        } else if (nr == SYS_unlinkat) {
            uc->uc_mcontext.gregs[REG_RAX] = -EACCES;
        } else if (nr == SYS_mkdirat) {
            uc->uc_mcontext.gregs[REG_RAX] = -100 - (info->si_errno & 0xFF);
        }
    }
}

static int count_vmas(void) {
    FILE *mf = fopen("/proc/self/maps", "r");
    assert(mf != NULL);
    int lines = 0, ch;
    while ((ch = fgetc(mf)) != EOF) if (ch == '\n') lines++;
    fclose(mf);
    return lines;
}

static void write_file_str(const char *path, const char *s) {
    int fd = open(path, O_WRONLY);
    assert(fd >= 0);
    assert(write(fd, s, strlen(s)) == (ssize_t)strlen(s));
    close(fd);
}

static void read_proc_comm(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    assert(fd >= 0);
    ssize_t n = read(fd, buf, sz - 1);
    close(fd);
    assert(n > 0);
    while (n > 0 && buf[n - 1] == '\n') n--;
    buf[n] = '\0';
}

static void read_proc_stat_comm(const char *path, char *buf, size_t sz) {
    char raw[512];
    int fd = open(path, O_RDONLY);
    assert(fd >= 0);
    ssize_t n = read(fd, raw, sizeof(raw) - 1);
    close(fd);
    assert(n > 0);
    raw[n] = '\0';
    char *lp = strchr(raw, '(');
    char *rp = strrchr(raw, ')');
    assert(lp != NULL && rp != NULL && rp > lp);
    size_t len = (size_t)(rp - lp - 1);
    assert(len < sz);
    memcpy(buf, lp + 1, len);
    buf[len] = '\0';
}

static ssize_t read_proc_cmdline(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    assert(fd >= 0);
    ssize_t total = 0;
    while ((size_t)total < sz) {
        ssize_t n = read(fd, buf + total, sz - (size_t)total);
        if (n <= 0) break;
        total += n;
    }
    close(fd);
    return total;
}

static void assert_cmdline_exact(const char *buf, ssize_t n, const char *const *want, int nwant) {
    assert(n > 0 && buf[n - 1] == '\0');
    ssize_t pos = 0;
    for (int i = 0; i < nwant; i++) {
        size_t len = strlen(want[i]);
        assert(pos + (ssize_t)len + 1 <= n);
        assert(memcmp(buf + pos, want[i], len + 1) == 0);
        pos += (ssize_t)len + 1;
    }
    for (ssize_t i = pos; i < n; i++) assert(buf[i] == '\0');
}

static size_t high_stack_vma_bytes(void) {
    FILE *mf = fopen("/proc/self/maps", "r");
    assert(mf != NULL);
    char line[512];
    size_t last_non_v = 0;
    int skip = 0;
    while (fgets(line, sizeof(line), mf)) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        if (skip) { skip = (nl == NULL); continue; }
        skip = (nl == NULL);
        unsigned long lo = 0, hi = 0;
        assert(sscanf(line, "%lx-%lx", &lo, &hi) == 2 && hi > lo);
        char *p = line;
        for (int f = 0; f < 5 && *p; f++) {
            while (*p && *p != ' ' && *p != '\t') p++;
            while (*p == ' ' || *p == '\t') p++;
        }
        if (p[0] == '[' && p[1] == 'v') continue;
        last_non_v = (size_t)(hi - lo);
    }
    fclose(mf);
    return last_non_v;
}

int main(int argc, char **argv) {
    if (argc == 0) {
        char comm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        assert(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        assert(cn >= 0);
        for (ssize_t i = 0; i < cn; i++) assert(cmd[i] == '\0');
        return 0;
    }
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
        if (argc >= 3 && strcmp(argv[2], "--check") == 0) {
            struct stat ust;
            int ufd = open("/etc/os-release", O_RDONLY);
            assert(ufd >= 0 && fstat(ufd, &ust) == 0 && ust.st_uid == geteuid());
            close(ufd);
            assert(chroot("/") == -1 && errno == EPERM);
            /* No-op cred setters must succeed (Android Zygote seccomp traps setgid/setuid); escalation stays EPERM. */
            assert(setgid(getgid()) == 0 && setuid(getuid()) == 0);
            assert(setresgid((gid_t)-1, getgid(), (gid_t)-1) == 0 && setresuid((uid_t)-1, getuid(), (uid_t)-1) == 0);
            if (getuid() != 0) {
                assert(setgid(0) == -1 && errno == EPERM);
                assert(setuid(0) == -1 && errno == EPERM);
            }
            /* Main PIE image stays below top-down mmap/shared libraries in /proc/self/maps. */
            void *probe = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            assert(probe != MAP_FAILED && (uintptr_t)&main < (uintptr_t)probe);
            munmap(probe, 4096);
            /* Verify real chroot inside CLONE_NEWUSER resets virtual root when userns is available */
            pid_t up = fork();
            if (up == 0) {
                uid_t uid = getuid();
                gid_t gid = getgid();
                (void)mkdir("/tmp/empty_jail", 0755);
                if (unshare(CLONE_NEWUSER) == 0) {
                    /* Ubuntu 24.04 AppArmor (apparmor_restrict_unprivileged_userns=1) lets unshare()
                     * succeed but denies /proc/self/setgroups or chroot() with EACCES/EPERM. */
                    int sfd = open("/proc/self/setgroups", O_WRONLY);
                    if (sfd >= 0) {
                        assert(write(sfd, "deny", 4) == 4);
                        close(sfd);
                        char map[64];
                        snprintf(map, sizeof(map), "%u %u 1\n", (unsigned)uid, (unsigned)uid);
                        write_file_str("/proc/self/uid_map", map);
                        snprintf(map, sizeof(map), "%u %u 1\n", (unsigned)gid, (unsigned)gid);
                        write_file_str("/proc/self/gid_map", map);
                        if (chroot("/tmp/empty_jail") == 0) {
                            assert(chdir("/") == 0);
                            assert(open("/etc/os-release", O_RDONLY) == -1 && errno == ENOENT);
                            assert(open("/proc/self/status", O_RDONLY) == -1 && errno == ENOENT);
                        } else {
                            assert(errno == EPERM || errno == EACCES);
                        }
                    } else {
                        assert(errno == EACCES || errno == EPERM);
                    }
                }
                _exit(0);
            }
            int ust2 = 0;
            assert(up > 0 && waitpid(up, &ust2, 0) == up && WIFEXITED(ust2) && WEXITSTATUS(ust2) == 0);
        }
        printf("UID=%u\n", (unsigned)geteuid());
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--user-env") == 0) {
        char cwd[256] = "";
        assert(getcwd(cwd, sizeof(cwd)) != NULL);
        const char *h = getenv("HOME");
        const char *u = getenv("USER");
        const char *l = getenv("LOGNAME");
        printf("HOME=%s USER=%s LOGNAME=%s CWD=%s UID=%u\n",
               h ? h : "", u ? u : "", l ? l : "", cwd, (unsigned)geteuid());
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--post-exec-seccomp") == 0) {
        struct sigaction cur;
        assert(sigaction(SIGSYS, NULL, &cur) == 0 && cur.sa_handler == SIG_DFL);
        assert(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/should_fail", 0755) == -1 && errno == EACCES);
        assert(syscall(SYS_fchmod, -1, 0600) == -1 && errno == EPERM);
        printf("POST_EXEC_SECCOMP_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-fallback") == 0) {
        struct utsname u;
        assert(uname(&u) == 0);
        int fd = open("/proc/version", O_RDONLY);
        assert(fd >= 0);
        char vbuf[256] = {0};
        ssize_t n = read(fd, vbuf, sizeof(vbuf) - 1);
        close(fd);
        assert(n > 0 && strstr(vbuf, " version ") != NULL && strstr(vbuf, u.release) != NULL);
        assert(open("/proc/version", O_WRONLY) == -1 && errno == EACCES);
        assert(access("/proc/version", R_OK) == 0);
        assert(access("/proc/version", W_OK) == -1 && errno == EACCES);

        struct stat st;
        assert(stat("/proc/bus/pci", &st) == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 0777) == 0555 && st.st_ino != 0);
        assert(lstat("/proc/bus/pci", &st) == 0 && S_ISDIR(st.st_mode));
        struct statx stx;
        assert(statx(AT_FDCWD, "/proc/bus/pci", 0, STATX_BASIC_STATS, &stx) == 0 &&
               S_ISDIR(stx.stx_mode) && (stx.stx_mode & 0777) == 0555 && stx.stx_ino != 0);
        assert(access("/proc/bus/pci", F_OK) == 0);
        assert(access("/proc/bus/pci", R_OK) == 0);
        assert(access("/proc/bus/pci", R_OK | X_OK) == 0);
        assert(access("/proc/bus/pci", W_OK) == -1 && errno == EACCES);
        DIR *pdir = opendir("/proc/bus/pci");
        assert(pdir != NULL);
        closedir(pdir);

        assert(stat("/proc/bus/pci/devices", &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & 0777) == 0444 && st.st_ino != 0);
        assert(lstat("/proc/bus/pci/devices", &st) == 0 && S_ISREG(st.st_mode));
        assert(statx(AT_FDCWD, "/proc/bus/pci/devices", 0, STATX_BASIC_STATS, &stx) == 0 &&
               S_ISREG(stx.stx_mode) && (stx.stx_mode & 0777) == 0444 && stx.stx_ino != 0);
        assert(access("/proc/bus/pci/devices", F_OK) == 0);
        assert(access("/proc/bus/pci/devices", R_OK) == 0);
        assert(access("/proc/bus/pci/devices", W_OK) == -1 && errno == EACCES);
        fd = open("/proc/bus/pci/devices", O_RDONLY);
        assert(fd >= 0 && read(fd, vbuf, 1) == 0);
        close(fd);
        assert(stat("/proc/bus/nope", &st) == -1 && errno == EACCES);

        /* Verify /sys/bus/pci and /sys/bus/pci/devices EACCES fallback for libpci sysfs_detect/sysfs_scan */
        if (getenv("TEST_SYS_PCI") != NULL) {
            assert(stat("/sys/bus/pci", &st) == 0 && S_ISDIR(st.st_mode));
            assert(access("/sys/bus/pci", R_OK) == 0);
            assert(access("/sys/bus/pci", R_OK | X_OK) == 0);
            assert(access("/sys/bus/pci", W_OK) == -1 && errno == EACCES);
            assert(stat("/sys/bus/pci/devices", &st) == 0 && S_ISDIR(st.st_mode));
            assert(access("/sys/bus/pci/devices", R_OK) == 0);
            pdir = opendir("/sys/bus/pci/devices");
            assert(pdir != NULL);
            closedir(pdir);
        }
        printf("PROC_FALLBACK_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--auxv") == 0) {
        printf("hwcap=%lx hwcap2=%lx clktck=%lu\n",
               (unsigned long)getauxval(AT_HWCAP),
               (unsigned long)getauxval(AT_HWCAP2),
               (unsigned long)getauxval(AT_CLKTCK));
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--bad-interp") == 0) {
        /* execve on an ELF with a missing PT_INTERP must return ENOENT without killing the caller */
        unsigned char elf[160];
        memset(elf, 0, sizeof(elf));
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; elf[5] = 1; elf[6] = 1;
        elf[16] = 3; /* ET_DYN */
        elf[18] = 62; /* EM_X86_64 */
        elf[20] = 1;
        elf[32] = 64; /* e_phoff */
        elf[54] = 56; /* e_phentsize */
        elf[56] = 1;  /* e_phnum */
        elf[64] = 3;  /* PT_INTERP */
        elf[72] = 120; /* p_offset */
        const char *missing = "/lib/no-such-ld.so.1";
        elf[96] = (unsigned char)(strlen(missing) + 1); /* p_filesz */
        memcpy(elf + 120, missing, strlen(missing) + 1);
        int bf = open("/tmp/bad_interp_elf", O_WRONLY | O_CREAT | O_TRUNC, 0755);
        assert(bf >= 0 && write(bf, elf, sizeof(elf)) == (ssize_t)sizeof(elf));
        close(bf);
        char *ba[] = { "/tmp/bad_interp_elf", NULL };
        errno = 0;
        assert(execv("/tmp/bad_interp_elf", ba) == -1 && errno == ENOENT);
        printf("BAD_INTERP_ENOENT_OK\n");
        return 0;
    }

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--print-args") == 0) {
            for (int j = 1; j < argc; j++) printf("%s%s", j == 1 ? "" : "|", argv[j]);
            printf("\n");
            return 0;
        }
    }

    if (argc >= 2 && strcmp(argv[1], "--vma-count") == 0) {
        int vc = count_vmas();
        assert(vc < 100);
        char comm[32], cmd[4096];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        assert(strcmp(comm, "guest_check") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/guest_check", "--vma-count" };
        assert_cmdline_exact(cmd, cn, want, 2);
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

    if (argc >= 6 && strcmp(argv[1], "--proc-child") == 0) {
        int rfd = atoi(argv[2]);
        int gfd = atoi(argv[3]);
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "child_proc") == 0 && strcmp(scomm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { argv[0], argv[1], argv[2], argv[3], argv[4], argv[5] };
        assert_cmdline_exact(cmd, cn, want, 6);
        size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
        size_t sv = high_stack_vma_bytes();
        assert(sv > 0 && sv <= (((size_t)cn / pgsz) + 2) * pgsz);
        assert(write(rfd, "R", 1) == 1);
        char g = 0;
        assert(read(gfd, &g, 1) == 1 && g == 'G');
        close(rfd);
        close(gfd);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-hop2") == 0) {
        char comm[32];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        assert(strcmp(comm, "hop1_proc") == 0);
        char *a[] = { "/tmp/hop2_proc", "--proc-verify", "hop2_proc", "hop2arg", NULL };
        execv("/tmp/hop2_proc", a);
        _exit(127);
    }

    if (argc >= 3 && strcmp(argv[1], "--proc-verify") == 0) {
        char comm[32], tcomm[32], scomm[32], pstat[64], pscomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_comm("/proc/thread-self/comm", tcomm, sizeof(tcomm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        snprintf(pstat, sizeof(pstat), "/proc/%d/stat", (int)getpid());
        read_proc_stat_comm(pstat, pscomm, sizeof(pscomm));
        assert(strcmp(comm, argv[2]) == 0 && strcmp(tcomm, argv[2]) == 0);
        assert(strcmp(scomm, argv[2]) == 0 && strcmp(pscomm, argv[2]) == 0);
        ssize_t cn = read_proc_cmdline("/proc/thread-self/cmdline", cmd, sizeof(cmd));
        assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);
        if (getpid() == (pid_t)syscall(SYS_gettid)) {
            cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
            assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);
        }
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-script") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "myscript.sh") == 0 && strcmp(scomm, "myscript.sh") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/guest_check", "--proc-script", "/tmp/myscript.sh", "extra1" };
        assert_cmdline_exact(cmd, cn, want, 4);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-script-long") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "very_long_scrip") == 0 && strcmp(scomm, "very_long_scrip") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        assert(cn > 0 && cmd[cn - 1] == '\0');
        assert(strcmp(cmd, "/bin/guest_check") == 0);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--init-sc") == 0) {
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "init_script.sh") == 0 && strcmp(scomm, "init_script.sh") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/guest_check", "--init-sc", "/tmp/init_script.sh", "hello" };
        assert_cmdline_exact(cmd, cn, want, 4);
        printf("INIT_SCRIPT_OK\n");
        return 0;
    }

    if (argc >= 4 && strcmp(argv[1], "--proc-long-argv") == 0) {
        assert(strlen(argv[2]) == 4096 && strlen(argv[3]) == 4096);
        assert(argv[2][0] == 'A' && argv[2][4095] == 'A');
        assert(argv[3][0] == 'B' && argv[3][4095] == 'B');
        char comm[32], cmd[16384];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        assert(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        assert(cn > 0 && cn < 8192 && cmd[cn - 1] == '\0');
        assert(strcmp(cmd, "/tmp/child_proc") == 0);
        size_t off = strlen("/tmp/child_proc") + 1;
        if ((ssize_t)off < cn - 1) {
            size_t avail = (size_t)(cn - 1) - off;
            const char *a1 = "--proc-long-argv";
            size_t a1l = strlen(a1);
            if (avail <= a1l) {
                assert(memcmp(cmd + off, a1, avail) == 0);
            } else {
                assert(memcmp(cmd + off, a1, a1l + 1) == 0);
                size_t off2 = off + a1l + 1;
                for (size_t i = off2; i < (size_t)(cn - 1) && i < off2 + 4096; i++) {
                    assert(cmd[i] == 'A');
                }
            }
        }
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-long-argv0") == 0) {
        assert(strlen(argv[0]) == 8192 && argv[0][0] == 'Z' && argv[0][8191] == 'Z');
        char comm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        assert(strcmp(comm, "child_proc") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        assert(cn > 0 && cn < 8192 && cmd[cn - 1] == '\0');
        for (ssize_t i = 0; i < cn - 1; i++) assert(cmd[i] == 'Z');
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--proc-identity") == 0) {
        /* 1. Initial guest process comm, stat, cmdline */
        char comm[32], scomm[32], cmd[8192];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "guest_check") == 0 && strcmp(scomm, "guest_check") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        assert_cmdline_exact(cmd, cn, (const char *const *)argv, argc);

        /* Prepare helper links/scripts */
        (void)unlink("/tmp/child_proc");
        (void)unlink("/tmp/hop1_proc");
        (void)unlink("/tmp/hop2_proc");
        (void)unlink("/tmp/sym_guest");
        assert(symlink("/usr/bin/guest_check", "/tmp/child_proc") == 0);
        assert(symlink("/usr/bin/guest_check", "/tmp/hop1_proc") == 0);
        assert(symlink("/usr/bin/guest_check", "/tmp/hop2_proc") == 0);
        assert(symlink("/usr/bin/guest_check", "/tmp/sym_guest") == 0);

        /* 2. Post-execve child + parent inspecting /proc/<pid>/{comm,stat,cmdline} + COW check */
        int rp[2], gp[2];
        assert(pipe(rp) == 0 && pipe(gp) == 0);
        char rfd_s[16], gfd_s[16];
        snprintf(rfd_s, sizeof(rfd_s), "%d", rp[1]);
        snprintf(gfd_s, sizeof(gfd_s), "%d", gp[0]);
        pid_t cp = fork();
        if (cp == 0) {
            close(rp[0]);
            close(gp[1]);
            char *ca[] = { "/tmp/child_proc", "--proc-child", rfd_s, gfd_s, "alpha", "beta", NULL };
            execv("/tmp/child_proc", ca);
            _exit(127);
        }
        assert(cp > 0);
        close(rp[1]);
        close(gp[0]);
        char rch = 0;
        assert(read(rp[0], &rch, 1) == 1 && rch == 'R');

        char ppath[64], ccomm[32], cscomm[32], ccmd[8192];
        snprintf(ppath, sizeof(ppath), "/proc/%d/comm", (int)cp);
        read_proc_comm(ppath, ccomm, sizeof(ccomm));
        snprintf(ppath, sizeof(ppath), "/proc/%d/stat", (int)cp);
        read_proc_stat_comm(ppath, cscomm, sizeof(cscomm));
        snprintf(ppath, sizeof(ppath), "/proc/%d/cmdline", (int)cp);
        ssize_t ccn = read_proc_cmdline(ppath, ccmd, sizeof(ccmd));
        assert(strcmp(ccomm, "child_proc") == 0 && strcmp(cscomm, "child_proc") == 0);
        const char *cwant[] = { "/tmp/child_proc", "--proc-child", rfd_s, gfd_s, "alpha", "beta" };
        assert_cmdline_exact(ccmd, ccn, cwant, 6);

        /* Parent's own comm/cmdline must be unaffected (COW) */
        char pcomm2[32], pcmd2[8192];
        read_proc_comm("/proc/self/comm", pcomm2, sizeof(pcomm2));
        ssize_t pn2 = read_proc_cmdline("/proc/self/cmdline", pcmd2, sizeof(pcmd2));
        assert(strcmp(pcomm2, comm) == 0 && pn2 == cn && memcmp(pcmd2, cmd, (size_t)cn) == 0);

        assert(write(gp[1], "G", 1) == 1);
        close(rp[0]);
        close(gp[1]);
        int st = 0;
        assert(waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 3. Multi-hop execve chain (argv page survives repeated unmap_guest_memory) */
        cp = fork();
        if (cp == 0) {
            char *ha[] = { "/tmp/hop1_proc", "--proc-hop2", NULL };
            execv("/tmp/hop1_proc", ha);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 4. Symlink execution comm semantics */
        cp = fork();
        if (cp == 0) {
            char *sa[] = { "/tmp/sym_guest", "--proc-verify", "sym_guest", "symarg", NULL };
            execv("/tmp/sym_guest", sa);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 5. #! script sets comm to script basename (and 15-byte truncation for long names) */
        int sfd = open("/tmp/myscript.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
        assert(sfd >= 0);
        const char *sc1 = "#!/bin/guest_check --proc-script\n";
        assert(write(sfd, sc1, strlen(sc1)) == (ssize_t)strlen(sc1));
        close(sfd);
        cp = fork();
        if (cp == 0) {
            char *sa[] = { "/tmp/myscript.sh", "extra1", NULL };
            execv("/tmp/myscript.sh", sa);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        sfd = open("/tmp/very_long_script_name_12345.sh", O_CREAT | O_WRONLY | O_TRUNC, 0755);
        assert(sfd >= 0);
        const char *sc2 = "#!/bin/guest_check --proc-script-long\n";
        assert(write(sfd, sc2, strlen(sc2)) == (ssize_t)strlen(sc2));
        close(sfd);
        cp = fork();
        if (cp == 0) {
            char *sa[] = { "/tmp/very_long_script_name_12345.sh", NULL };
            execv("/tmp/very_long_script_name_12345.sh", sa);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 6. Failed execve (ENOENT, ENOEXEC) must leave caller's comm and cmdline untouched */
        char *fail1[] = { "/tmp/no_such_bin_xyz", "nope", NULL };
        errno = 0;
        assert(execv("/tmp/no_such_bin_xyz", fail1) == -1 && errno == ENOENT);
        char *fail2[] = { "/etc/os-release", "nope", NULL };
        errno = 0;
        assert(execv("/etc/os-release", fail2) == -1 && errno == ENOEXEC);
        read_proc_comm("/proc/self/comm", pcomm2, sizeof(pcomm2));
        read_proc_stat_comm("/proc/self/stat", cscomm, sizeof(cscomm));
        pn2 = read_proc_cmdline("/proc/self/cmdline", pcmd2, sizeof(pcmd2));
        assert(strcmp(pcomm2, comm) == 0 && strcmp(cscomm, scomm) == 0);
        assert(pn2 == cn && memcmp(pcmd2, cmd, (size_t)cn) == 0);

        /* 7. Long argv exceeding initial host argv span truncates cleanly without crashing */
        static char long_a[4097], long_b[4097], long_z[8193];
        memset(long_a, 'A', 4096); long_a[4096] = '\0';
        memset(long_b, 'B', 4096); long_b[4096] = '\0';
        memset(long_z, 'Z', 8192); long_z[8192] = '\0';
        cp = fork();
        if (cp == 0) {
            char *la[] = { "/tmp/child_proc", "--proc-long-argv", long_a, long_b, NULL };
            execv("/tmp/child_proc", la);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        cp = fork();
        if (cp == 0) {
            char *la[] = { long_z, "--proc-long-argv0", NULL };
            execv("/tmp/child_proc", la);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 8. Worker-thread execve() (tid != pid) updates leader's /proc/self/comm and /proc/<pid>/stat */
        cp = fork();
        if (cp == 0) {
            static char *wa[] = { "/tmp/child_proc", "--proc-verify", "child_proc", "from-worker", NULL };
            pthread_t ew;
            assert(pthread_create(&ew, NULL, exec_from_worker, wa) == 0);
            for (;;) pause();
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 9. Empty argv ({ NULL }, argc == 0) clears /proc/self/cmdline safely */
        cp = fork();
        if (cp == 0) {
            char *ea[] = { NULL };
            execv("/tmp/child_proc", ea);
            _exit(127);
        }
        assert(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        printf("PROC_IDENTITY_OK\n");
        return 0;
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
    assert(strstr(line, "Synthetic Oronix Test RootFS") != NULL);

    char exe[256] = {0};
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    assert(n > 0);
    assert(strcmp(exe, "/usr/bin/guest_check") == 0);
    {
        char comm[32], scomm[32], cmd[4096];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        read_proc_stat_comm("/proc/self/stat", scomm, sizeof(scomm));
        assert(strcmp(comm, "guest_check") == 0 && strcmp(scomm, "guest_check") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/guest_check" };
        assert_cmdline_exact(cmd, cn, want, 1);
    }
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
    /* Short-circuit edge cases: trailing-slash mkdir, ENOTDIR, O_CREAT via dangling symlink vs missing parent */
    assert(mkdir("/tmp/trail_dir/", 0755) == 0);
    assert(rmdir("/tmp/trail_dir") == 0);
    assert(access("/etc/os-release/sub", F_OK) == -1 && errno == ENOTDIR);
    assert(open("/tmp/no_such_parent/file", O_CREAT | O_WRONLY, 0644) == -1 && errno == ENOENT);
    int dfd = open("/tmp/dangling", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    assert(dfd >= 0);
    close(dfd);
    assert(unlink("/nonexistent-target") == 0);

    /* 3c. Immutable /nix/store cache (read-only store entry, symlink inside store, .. escape, writable entry) */
    assert(access("/nix/store/ro-pkg/share/icons/ok.txt", F_OK) == 0);
    assert(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK) == -1 && errno == ENOENT);
    assert(access("/nix/store/ro-pkg/share/icons/missing/a/b.png", F_OK) == -1 && errno == ENOENT);
    assert(access("/nix/store/ro-pkg/share/empty/first.png", F_OK) == -1 && errno == ENOENT);
    assert(access("/nix/store/ro-pkg/share/empty/second.svg", F_OK) == -1 && errno == ENOENT);
    assert(access("/nix/store/ro-pkg/share/empty/.", F_OK) == 0);
    assert(open("/nix/store/ro-pkg/share/empty/newfile", O_CREAT | O_WRONLY, 0644) == -1 && errno == EACCES);
    assert(access("/nix/store/ro-pkg/share/link_to_etc/os-release", F_OK) == 0);
    assert(access("/nix/store/ro-pkg/../../../etc/os-release", F_OK) == 0);
    assert(access("/nix/store/rw-pkg/later.txt", F_OK) == -1 && errno == ENOENT);
    int rwf = open("/nix/store/rw-pkg/later.txt", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    assert(rwf >= 0);
    close(rwf);
    assert(access("/nix/store/rw-pkg/later.txt", F_OK) == 0);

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

    /* 6c. Guest SIGSYS forwarding, nested seccomp wrapping + dry-run, execve survival, >512 VMAs */
    {
        /* NULL prog probes (Chromium SupportsSeccompSandbox) + oversized filter */
        assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, NULL) == -1 && errno == EFAULT);
        assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, NULL) == -1 && errno == EFAULT);
        struct sock_filter big[4096];
        memset(big, 0, sizeof(big));
        struct sock_fprog bigp = { .len = 4096, .filter = big };
        assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &bigp) == -1 && errno == EINVAL);

        /* sigaction(SIGSYS) save/query, non-seccomp raise(SIGSYS), SA_RESETHAND */
        struct sigaction sa, old;
        memset(&sa, 0, sizeof(sa));
        memset(&old, 0, sizeof(old));
        sa.sa_sigaction = guest_sigsys_fn;
        sa.sa_flags = SA_SIGINFO | SA_NODEFER;
        assert(sigaction(SIGSYS, &sa, &old) == 0 && old.sa_handler == SIG_DFL && !(old.sa_flags & SA_SIGINFO));
        g_got_sigsys = 0;
        assert(raise(SIGSYS) == 0 && g_got_sigsys == 1 && g_last_si_code != 1);
        assert(access("/etc/os-release", F_OK) == 0);
        sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
        assert(sigaction(SIGSYS, &sa, &old) == 0 && old.sa_sigaction == guest_sigsys_fn);
        assert(raise(SIGSYS) == 0 && g_got_sigsys == 2);
        assert(sigaction(SIGSYS, NULL, &old) == 0 && old.sa_handler == SIG_DFL);

        /* ERRNO on lkernel-trapped (openat, getcwd, readlinkat) and untrapped (fchmod); host helpers still run */
        pid_t p = fork();
        if (p == 0) {
            struct sock_filter flt[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_openat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fchmod, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_readlinkat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_getcwd, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr = { .len = sizeof(flt) / sizeof(flt[0]), .filter = flt };
            assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
            assert(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0) == -1 && errno == EACCES);
            assert(syscall(SYS_openat, AT_FDCWD, "/nonexistent-xyz", O_RDONLY, 0) == -1 && errno == EACCES);
            assert(syscall(SYS_fchmod, -1, 0600) == -1 && errno == EPERM);
            char gb[64];
            assert(syscall(SYS_getcwd, gb, sizeof(gb)) == -1 && errno == EPERM);
            /* access() on symlink triggers lkernel internal readlinkat() — must succeed via PC-allow prefix */
            assert(access("/tmp/abs_link", F_OK) == 0);
            /* Second layer via prctl(PR_SET_SECCOMP) with looser ALLOW must not weaken earlier EPERM */
            struct sock_filter flt2[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_statfs, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr2 = { .len = sizeof(flt2) / sizeof(flt2[0]), .filter = flt2 };
            assert(prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &pr2) == 0);
            struct statfs sfs;
            assert(syscall(SYS_statfs, "/", &sfs) == -1 && errno == EPERM);
            assert(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0) == -1 && errno == EACCES);
            _exit(0);
        }
        int st = 0;
        assert(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* TRAP forwarding: tagged (7), zero-tagged (0), 0xFFFF collision, newest-wins stacking, original path */
        p = fork();
        if (p == 0) {
            memset(&sa, 0, sizeof(sa));
            sa.sa_sigaction = guest_sigsys_fn;
            sa.sa_flags = SA_SIGINFO | SA_NODEFER;
            assert(sigaction(SIGSYS, &sa, NULL) == 0);
            struct sock_filter flt1[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_openat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 7),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_unlinkat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 0),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 2),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr1 = { .len = sizeof(flt1) / sizeof(flt1[0]), .filter = flt1 };
            assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr1) == 0);
            assert(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/x", 0755) == -1 && errno == 102);

            struct sock_filter flt2[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 0xFFFF),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr2 = { .len = sizeof(flt2) / sizeof(flt2[0]), .filter = flt2 };
            assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr2) == 0);

            g_last_trap_path[0] = '\0';
            assert(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0) == 1234);
            assert(g_last_si_errno == 7 && strcmp(g_last_trap_path, "/etc/os-release") == 0);
            assert(syscall(SYS_unlinkat, AT_FDCWD, "/tmp/nope", 0) == -1 && errno == EACCES);
            assert(g_last_si_errno == 0);
            /* 0xFFFF matches LKERNEL_TRAP_DATA; dry-run must still hand it to guest handler */
            assert(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/x", 0755) == -1 && errno == 355);
            assert(g_last_si_errno == 0xFFFF);
            /* SIGBUS blocked inside guest_sigsys_fn must be unblocked after rt_sigreturn */
            sigset_t cm;
            assert(sigprocmask(SIG_BLOCK, NULL, &cm) == 0 && sigismember(&cm, SIGBUS) == 0);
            _exit(0);
        }
        assert(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* Unhandled SECCOMP_RET_TRAP (SIG_DFL and SIG_IGN) must kill with SIGSYS */
        for (int ign = 0; ign < 2; ign++) {
            p = fork();
            if (p == 0) {
                memset(&sa, 0, sizeof(sa));
                sa.sa_handler = ign ? SIG_IGN : SIG_DFL;
                assert(sigaction(SIGSYS, &sa, NULL) == 0);
                struct sock_filter flt[] = {
                    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
                    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 9),
                    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
                };
                struct sock_fprog pr = { .len = sizeof(flt) / sizeof(flt[0]), .filter = flt };
                assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
                (void)syscall(SYS_mkdirat, AT_FDCWD, "/tmp/die", 0755);
                _exit(99);
            }
            assert(p > 0 && waitpid(p, &st, 0) == p && WIFSIGNALED(st) && WTERMSIG(st) == SIGSYS);
        }

        /* Guest BPF survives execve() while custom SIGSYS handler resets to SIG_DFL */
        p = fork();
        if (p == 0) {
            memset(&sa, 0, sizeof(sa));
            sa.sa_sigaction = guest_sigsys_fn;
            sa.sa_flags = SA_SIGINFO;
            assert(sigaction(SIGSYS, &sa, NULL) == 0);
            struct sock_filter flt[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fchmod, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr = { .len = sizeof(flt) / sizeof(flt[0]), .filter = flt };
            assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
            char *ea[] = { "/bin/guest_check", "--post-exec-seccomp", NULL };
            execv("/bin/guest_check", ea);
            _exit(127);
        }
        assert(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* unmap_guest_memory() handles >512 VMAs across execve() */
        p = fork();
        if (p == 0) {
            for (int i = 0; i < 600; i++) {
                void *m = mmap(NULL, 4096, (i & 1) ? PROT_READ : (PROT_READ | PROT_WRITE),
                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
                assert(m != MAP_FAILED);
            }
            assert(count_vmas() > 600);
            char *ea[] = { "/bin/guest_check", "--vma-count", NULL };
            execv("/bin/guest_check", ea);
            _exit(127);
        }
        assert(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);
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

mkdir -p "$ROOT/nix/store/ro-pkg/share/icons" "$ROOT/nix/store/ro-pkg/share/empty" "$ROOT/nix/store/rw-pkg"
echo "ok" > "$ROOT/nix/store/ro-pkg/share/icons/ok.txt"
ln -s /etc "$ROOT/nix/store/ro-pkg/share/link_to_etc"
chmod 0555 "$ROOT/nix/store/ro-pkg/share/empty" "$ROOT/nix/store/ro-pkg/share/icons" "$ROOT/nix/store/ro-pkg/share" "$ROOT/nix/store/ro-pkg"

echo "[2/3] Running glibc self-checks inside lkernel..."
./lkernel "$ROOT" /bin/guest_check

echo "[3/4] Checking --no-fake-root preserves real UID..."
OUT="$(./lkernel --no-fake-root "$ROOT" /bin/guest_check --uid --check)"
EXPECTED="UID=$(id -u)"
[ "$OUT" = "$EXPECTED" ] || { echo "Expected $EXPECTED, got $OUT"; exit 1; }

mkdir -p "$ROOT/home/alice"
UOUT="$(USER=host LOGNAME=host HOME=/host ./lkernel --no-fake-root --user alice "$ROOT" /bin/guest_check --user-env)"
UEXP="HOME=/home/alice USER=alice LOGNAME=alice CWD=/home/alice UID=$(id -u)"
[ "$UOUT" = "$UEXP" ] || { echo "Expected $UEXP, got $UOUT"; exit 1; }
for bad in ../bad root 1bad "a:b" Alice; do
    rc=0
    ./lkernel --no-fake-root --user "$bad" "$ROOT" /bin/guest_check --user-env >/dev/null 2>&1 || rc=$?
    [ "$rc" -eq 2 ] || { echo "Expected exit 2 for --user '$bad', got $rc"; exit 1; }
done

echo "[4/4] Checking -b bind mounts (symlinked host, nested bind, cwd round-trip, .. escape, 128 cap)..."
mkdir -p "$ROOT/mnt/shared/sub"
BOUT="$(./lkernel -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/guest_check --bind)"
[ "$BOUT" = "BIND_OK" ] || { echo "Expected BIND_OK, got $BOUT"; exit 1; }
[ "$(cat "$BIND_HOST/from_guest.txt")" = "guest-ok" ] || { echo "Bind write missing on host"; exit 1; }
MANY_BINDS=()
for i in $(seq 1 126); do
    MANY_BINDS+=(-b "/nonexistent-bind-$i:/mnt/extra-$i")
done
BOUT128="$(./lkernel "${MANY_BINDS[@]}" -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/guest_check --bind)"
[ "$BOUT128" = "BIND_OK" ] || { echo "Expected BIND_OK with 128 binds, got $BOUT128"; exit 1; }
rc129=0
./lkernel "${MANY_BINDS[@]}" -b "/nonexistent-bind-127:/mnt/extra-127" -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/guest_check --bind >/dev/null 2>&1 || rc129=$?
[ "$rc129" -ne 0 ] || { echo "Expected 129th bind mount to fail"; exit 1; }

echo "[5/5] Checking ORONIX_NO_SANDBOX auto --no-sandbox injection..."
mkdir -p "$ROOT/opt/fake-chr"
cp "$ROOT/usr/bin/guest_check" "$ROOT/opt/fake-chr/chromium"
cp "$ROOT/usr/bin/guest_check" "$ROOT/opt/fake-chr/chrome-sandbox"
cp "$ROOT/usr/bin/guest_check" "$ROOT/opt/fake-chr/chrome_crashpad_handler"
ln -s /nix/store/fake-dangling-icudtl "$ROOT/opt/fake-chr/icudtl.dat"
touch "$ROOT/opt/fake-chr/resources.pak" "$ROOT/opt/fake-chr/chrome_100_percent.pak"
assert_args() {
    local want="$1" got="$2" label="$3"
    [ "$got" = "$want" ] || { echo "FAIL ($label): want '$want', got '$got'"; exit 1; }
}
assert_args "--print-args|https://a" "$(env -u ORONIX_NO_SANDBOX ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args https://a)" "disabled without env"
assert_args "--no-sandbox|--print-args|https://a" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args https://a)" "injected on chromium + symlink icudtl"
assert_args "--print-args|--no-sandbox" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args --no-sandbox)" "no duplicate"
assert_args "--type=renderer|--print-args" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chromium --type=renderer --print-args)" "skip --type="
assert_args "--print-args" "$(ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=1 ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args)" "skip ELECTRON_RUN_AS_NODE"
assert_args "--no-sandbox|--print-args" "$(ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=0 ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args)" "inject when RUN_AS_NODE=0"
assert_args "--print-args" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chrome-sandbox --print-args)" "skip chrome-sandbox"
assert_args "--print-args" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chrome_crashpad_handler --print-args)" "skip crashpad_handler"
assert_args "--print-args" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /bin/guest_check --print-args)" "skip non-chromium binary"
touch "$ROOT/opt/fake-chr/libcef.so"
assert_args "--print-args" "$(ORONIX_NO_SANDBOX=1 ./lkernel "$ROOT" /opt/fake-chr/chromium --print-args)" "skip libcef.so dir"
assert_args "BAD_INTERP_ENOENT_OK" "$(./lkernel "$ROOT" /bin/guest_check --bad-interp)" "missing PT_INTERP returns ENOENT"
assert_args "$("$ROOT/usr/bin/guest_check" --auxv)" "$(./lkernel "$ROOT" /bin/guest_check --auxv)" "forwards AT_HWCAP/AT_HWCAP2/AT_CLKTCK"
assert_args "PROC_IDENTITY_OK" "$(./lkernel "$ROOT" /bin/guest_check --proc-identity arg1 arg2)" "proc identity (comm/stat/cmdline, execve, shebang, failed exec, truncation)"
assert_args "PROC_IDENTITY_OK" "$(./lkernel "${MANY_BINDS[@]}" "$ROOT" /bin/guest_check --proc-identity arg1 arg2)" "proc identity with multi-page host argv"
printf '#!/bin/guest_check --init-sc\n' > "$ROOT/tmp/init_script.sh"
chmod 0755 "$ROOT/tmp/init_script.sh"
assert_args "INIT_SCRIPT_OK" "$(./lkernel "$ROOT" /tmp/init_script.sh hello)" "initial shebang script comm and cmdline"

cat > "$ROOT/tmp/proc_eacces_wrap.c" <<'EOF'
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

static int wr(const char *p, const char *s) {
    int fd = open(p, O_WRONLY);
    if (fd < 0) return -1;
    ssize_t n = write(fd, s, strlen(s));
    close(fd);
    return n == (ssize_t)strlen(s) ? 0 : -1;
}

int main(int argc, char **argv) {
    if (argc < 4) return 2;
    uid_t uid = getuid();
    gid_t gid = getgid();
    if (unshare(CLONE_NEWUSER | CLONE_NEWNS) != 0) {
        if (errno == EPERM || errno == EACCES) { printf("SKIP\n"); return 0; }
        return 3;
    }
    char umap[64], gmap[64];
    snprintf(umap, sizeof(umap), "1000 %u 1\n", (unsigned)uid);
    snprintf(gmap, sizeof(gmap), "1000 %u 1\n", (unsigned)gid);
    if (wr("/proc/self/setgroups", "deny") != 0 || wr("/proc/self/uid_map", umap) != 0 || wr("/proc/self/gid_map", gmap) != 0) {
        printf("SKIP\n");
        return 0;
    }
    if (mount(argv[1], "/proc/version", NULL, MS_BIND, NULL) != 0 ||
        mount(argv[2], "/proc/bus", NULL, MS_BIND, NULL) != 0) {
        printf("SKIP\n");
        return 0;
    }
    if (mount(argv[2], "/sys/bus/pci", NULL, MS_BIND, NULL) == 0) {
        setenv("TEST_SYS_PCI", "1", 1);
    }
    execv(argv[3], &argv[3]);
    return 127;
}
EOF
gcc -O2 "$ROOT/tmp/proc_eacces_wrap.c" -o "$ROOT/tmp/proc_eacces_wrap"
touch "$ROOT/tmp/deny_file" && chmod 000 "$ROOT/tmp/deny_file"
mkdir -p "$ROOT/tmp/deny_dir" && chmod 000 "$ROOT/tmp/deny_dir"
POUT="$("$ROOT/tmp/proc_eacces_wrap" "$ROOT/tmp/deny_file" "$ROOT/tmp/deny_dir" ./lkernel "$ROOT" /bin/guest_check --proc-fallback)"
chmod 700 "$ROOT/tmp/deny_dir" "$ROOT/tmp/deny_file"
[ "$POUT" = "PROC_FALLBACK_OK" ] || [ "$POUT" = "SKIP" ] || { echo "FAIL (proc fallback): got '$POUT'"; exit 1; }
echo "TEST_SUITE_OK ($OUT, $BOUT, $POUT)"
