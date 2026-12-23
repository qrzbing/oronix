#!/usr/bin/env bash
set -euo pipefail

CC="${CC:-gcc}"
ARCH="$(uname -m)"
ROOT="$(mktemp -d /tmp/lkernel-test.XXXXXX)"
BIND_HOST="$(mktemp -d /tmp/lkernel-bind.XXXXXX)"
BIND_SUB="$(mktemp -d /tmp/lkernel-bindsub.XXXXXX)"
VINPUT_DIR="$(mktemp -d /tmp/lkernel-vinput.XXXXXX)"
VINPUT_SRV_PID=""
BIND_LINK="${BIND_HOST}-link"
ln -s "$BIND_HOST" "$BIND_LINK"
echo "hello-from-host" > "$BIND_HOST/hi.txt"
echo "hello-from-sub" > "$BIND_SUB/sub.txt"
trap '[ -n "$VINPUT_SRV_PID" ] && kill "$VINPUT_SRV_PID" 2>/dev/null || true; chmod -R u+w "$ROOT/nix" 2>/dev/null || true; rm -rf "$ROOT" "$BIND_HOST" "$BIND_SUB" "$BIND_LINK" "$VINPUT_DIR"' EXIT

echo "[1/3] Building synthetic FHS/Arch-style glibc rootfs (with absolute symlinks)..."
mkdir -p "$ROOT/usr/bin" "$ROOT/usr/lib" "$ROOT/etc" "$ROOT/tmp" "$ROOT/dev/shm"
ln -s /usr/bin "$ROOT/bin"
ln -s /usr/lib "$ROOT/lib"
ln -s /usr/lib "$ROOT/lib64"

# Copy host glibc + dynamic linker into virtual /usr/lib so guest sees standard Arch/FHS paths
LD_HOST="$(readelf -l /bin/sh | sed -n 's/.*\[Requesting program interpreter: \(.*\)\].*/\1/p' | head -n 1)"
LD_NAME="$(basename "$LD_HOST")"
LIBC_HOST="$(ldd /bin/sh | awk '/libc\.so\.6/ {print $3; exit}')"
[ -n "$LD_HOST" ] && [ -r "$LD_HOST" ] || { echo "ERROR: cannot detect dynamic linker from /bin/sh"; exit 1; }
[ -n "$LIBC_HOST" ] && [ -r "$LIBC_HOST" ] || { echo "ERROR: cannot detect libc.so.6 from /bin/sh"; exit 1; }
cp -L "$LD_HOST" "$ROOT/usr/lib/$LD_NAME"
cp -L "$LIBC_HOST" "$ROOT/usr/lib/libc.so.6"
GUEST_LD="/lib64/$LD_NAME"

cat > "$ROOT/etc/os-release" <<'EOF'
NAME="Synthetic Oronix Test RootFS"
ID=oronix-test
EOF

# Build a guest helper binary linked against standard /lib64/<ld-linux> (NOT /nix/store)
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
static volatile sig_atomic_t g_sigsuspend_ok;
static void *g_protectdb_page;
static volatile sig_atomic_t g_protectdb_faults;

static void sigsuspend_usr1_fn(int sig) {
    (void)sig;
    struct stat st;
    if (stat("/etc/os-release", &st) == 0) {
        int fd = open("/etc/os-release", O_RDONLY);
        if (fd >= 0) {
            close(fd);
            g_sigsuspend_ok = 1;
        }
    }
}

static void protectdb_segv_fn(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    (void)uctx;
    uintptr_t addr = (uintptr_t)(info ? info->si_addr : NULL);
    uintptr_t base = (uintptr_t)g_protectdb_page;
    if (base && addr >= base && addr < base + 4096) {
        if (mprotect(g_protectdb_page, 4096, PROT_READ | PROT_WRITE) == 0) {
            g_protectdb_faults++;
            return;
        }
    }
    _exit(99);
}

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
#if defined(__x86_64__)
        long nr = uc->uc_mcontext.gregs[REG_RAX];
        const char *openat_path = (const char *)uc->uc_mcontext.gregs[REG_RSI];
#elif defined(__aarch64__)
        long nr = (long)uc->uc_mcontext.regs[8];
        const char *openat_path = (const char *)uc->uc_mcontext.regs[1];
#else
#error "Unsupported architecture"
#endif
        long ret_val = 0;
        int set_ret = 0;
        if (nr == SYS_openat) {
            strncpy(g_last_trap_path, openat_path ? openat_path : "", sizeof(g_last_trap_path) - 1);
            g_last_trap_path[sizeof(g_last_trap_path) - 1] = '\0';
            ret_val = 1234;
            set_ret = 1;
        } else if (nr == SYS_unlinkat) {
            ret_val = -EACCES;
            set_ret = 1;
        } else if (nr == SYS_mkdirat) {
            ret_val = -100 - (info->si_errno & 0xFF);
            set_ret = 1;
        }
        if (set_ret) {
#if defined(__x86_64__)
            uc->uc_mcontext.gregs[REG_RAX] = ret_val;
#elif defined(__aarch64__)
            uc->uc_mcontext.regs[0] = (uint64_t)ret_val;
#endif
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

static int find_vma_info(uintptr_t addr, char perms_out[5], char path_out[256]) {
    FILE *mf = fopen("/proc/self/maps", "r");
    assert(mf != NULL);
    char line[1024];
    int found = 0;
    while (fgets(line, sizeof(line), mf)) {
        unsigned long lo = 0, hi = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %4s", &lo, &hi, perms) != 3) continue;
        if (addr >= lo && addr < hi) {
            memcpy(perms_out, perms, 5);
            char *p = line;
            for (int f = 0; f < 5 && *p; f++) {
                while (*p && *p != ' ' && *p != '\t' && *p != '\n') p++;
                while (*p == ' ' || *p == '\t') p++;
            }
            size_t len = 0;
            while (p[len] && p[len] != '\n' && len + 1 < 256) {
                path_out[len] = p[len];
                len++;
            }
            path_out[len] = '\0';
            found = 1;
            break;
        }
    }
    fclose(mf);
    return found;
}

#if defined(__x86_64__)
#define TEST_ELF_MACHINE 62  /* EM_X86_64 */
#elif defined(__aarch64__)
#define TEST_ELF_MACHINE 183 /* EM_AARCH64 */
#else
#error "Unsupported architecture"
#endif

static void write_ret_imm32_code(unsigned char *dst, uint32_t val) {
#if defined(__x86_64__)
    /* x86_64: mov $val, %eax; ret */
    dst[0] = 0xb8;
    memcpy(dst + 1, &val, 4);
    dst[5] = 0xc3;
#elif defined(__aarch64__)
    /* aarch64: movz w0, #(val & 0xffff); movk w0, #(val >> 16), lsl #16; ret */
    uint32_t insns[3] = {
        0x52800000U | ((val & 0xffffU) << 5),
        0x72a00000U | (((val >> 16) & 0xffffU) << 5),
        0xd65f03c0U,
    };
    memcpy(dst, insns, sizeof(insns));
    __builtin___clear_cache((char *)dst, (char *)(dst + sizeof(insns)));
#else
#error "Unsupported architecture"
#endif
}

static uintptr_t detect_host_va_bound(size_t pgsz) {
    uintptr_t max_hi = 0;
    FILE *mf = fopen("/proc/self/maps", "r");
    if (mf) {
        char line[512];
        while (fgets(line, sizeof(line), mf)) {
            unsigned long lo = 0, hi = 0;
            if (sscanf(line, "%lx-%lx", &lo, &hi) == 2 && hi > lo) {
                if ((uintptr_t)hi < (1ULL << 57) && (uintptr_t)hi > max_hi) {
                    max_hi = (uintptr_t)hi;
                }
            }
        }
        fclose(mf);
    }
    uintptr_t lim = 1ULL << 39;
    while (lim < max_hi && lim < (1ULL << 56)) lim <<= 1;
    while (lim < (1ULL << 56)) {
        void *p = mmap((void *)lim, pgsz, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) return lim;
        int below = ((uintptr_t)p < lim);
        munmap(p, pgsz);
        if (below) return lim;
        lim <<= 1;
    }
    return 0;
}

static void write_synth_et_exec(const char *path, uint64_t vaddr, uint64_t memsz, uint64_t entry) {
    unsigned char elf[192];
    memset(elf, 0, sizeof(elf));
    elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
    elf[4] = 2; elf[5] = 1; elf[6] = 1;
    uint16_t e_type = 2; /* ET_EXEC */
    uint16_t e_machine = TEST_ELF_MACHINE;
    uint32_t e_ver = 1;
    uint64_t e_phoff = 64;
    uint16_t e_ehsize = 64, e_phentsize = 56, e_phnum = 1;
    memcpy(elf + 16, &e_type, 2);
    memcpy(elf + 18, &e_machine, 2);
    memcpy(elf + 20, &e_ver, 4);
    memcpy(elf + 24, &entry, 8);
    memcpy(elf + 32, &e_phoff, 8);
    memcpy(elf + 52, &e_ehsize, 2);
    memcpy(elf + 54, &e_phentsize, 2);
    memcpy(elf + 56, &e_phnum, 2);
    uint32_t p_type = 1;  /* PT_LOAD */
    uint32_t p_flags = 5; /* PF_R | PF_X */
    uint64_t p_off = 0, p_filesz = sizeof(elf), p_align = 4096;
    memcpy(elf + 64 + 0, &p_type, 4);
    memcpy(elf + 64 + 4, &p_flags, 4);
    memcpy(elf + 64 + 8, &p_off, 8);
    memcpy(elf + 64 + 16, &vaddr, 8);
    memcpy(elf + 64 + 24, &vaddr, 8);
    memcpy(elf + 64 + 32, &p_filesz, 8);
    memcpy(elf + 64 + 40, &memsz, 8);
    memcpy(elf + 64 + 48, &p_align, 8);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    assert(fd >= 0 && write(fd, elf, sizeof(elf)) == (ssize_t)sizeof(elf));
    close(fd);
}

struct execmod_mt_ctx {
    pthread_barrier_t bar;
    unsigned char *base;
    size_t len;
};

static void *execmod_mprotect_worker(void *arg) {
    struct execmod_mt_ctx *ctx = (struct execmod_mt_ctx *)arg;
    pthread_barrier_wait(&ctx->bar);
    assert(mprotect(ctx->base, ctx->len, PROT_READ | PROT_EXEC) == 0);
    return NULL;
}

struct execmod_reader_ctx {
    volatile uint64_t *page;
    size_t nwords;
    uint64_t expected;
    volatile int stop;
    volatile int saw_bad;
};

static void *execmod_reader_worker(void *arg) {
    struct execmod_reader_ctx *r = (struct execmod_reader_ctx *)arg;
    while (!__atomic_load_n(&r->stop, __ATOMIC_ACQUIRE)) {
        for (size_t i = 0; i < r->nwords; i++) {
            uint64_t v = r->page[i];
            if (v != r->expected) {
                __atomic_store_n(&r->saw_bad, 1, __ATOMIC_RELEASE);
                return NULL;
            }
        }
    }
    return NULL;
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
    assert(n == 1 && buf[0] == 'X');
    return NULL;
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

    if (argc >= 2 && strcmp(argv[1], "--vinput-bpf-bypass") == 0) {
        /* When vinput is disabled, BPF must NOT trap 'E'/'H' ioctls or NETLINK_KOBJECT_UEVENT sockets.
         * Install a 32 KiB sigaltstack filled with sentinel 0xAA: any SIGSYS trap writes a signal frame
         * into it, while SECCOMP_RET_ALLOW leaves every byte intact. */
        int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        assert(reg_fd >= 0);
        unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        assert(astk != MAP_FAILED);
        stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
        assert(sigaltstack(&nss, NULL) == 0);

        memset(astk, 0xAA, 32768);
        int ver = 0;
        errno = 0;
        assert(syscall(SYS_ioctl, reg_fd, 0x80044501U /* EVIOCGVERSION ('E') */, &ver) == -1 && errno == ENOTTY);
        errno = 0;
        assert(syscall(SYS_ioctl, reg_fd, 0x80044801U /* HIDIOCGRDESCSIZE ('H') */, &ver) == -1 && errno == ENOTTY);
        long ufd = syscall(SYS_socket, AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15 /* NETLINK_KOBJECT_UEVENT */);
        if (ufd >= 0) (void)syscall(SYS_close, ufd);

        size_t touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (astk[i] != 0xAA) touched++;
        }
        assert(touched == 0);

        /* Positive control: a genuinely trapped syscall MUST write a SIGSYS frame onto astk */
        assert(syscall(SYS_faccessat, AT_FDCWD, "/etc/os-release", F_OK) == 0);
        for (size_t i = 0; i < 32768; i++) {
            if (astk[i] != 0xAA) touched++;
        }
        assert(touched > 0);

        stack_t dss = { .ss_flags = SS_DISABLE };
        assert(sigaltstack(&dss, NULL) == 0);
        assert(munmap(astk, 32768) == 0);
        close(reg_fd);
        printf("VINPUT_BPF_BYPASS_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--bad-interp") == 0) {
        /* execve on an ELF with a missing PT_INTERP must return ENOENT without killing the caller */
        unsigned char elf[160];
        memset(elf, 0, sizeof(elf));
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; elf[5] = 1; elf[6] = 1;
        elf[16] = 3; /* ET_DYN */
        uint16_t em = TEST_ELF_MACHINE;
        memcpy(elf + 18, &em, 2);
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

    if (argc >= 2 && strcmp(argv[1], "--execmod-fallback") == 0) {
        size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
        char perms[5], path[256];

        /* 1. CoW-dirtied MAP_PRIVATE file sub-range promoted via anonymous-copy fallback (non-aligned len) */
        int fd = open("/tmp/execmod_priv.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
        assert(fd >= 0);
        unsigned char *fill = malloc(pgsz * 3);
        assert(fill != NULL);
        memset(fill, 0xCC, pgsz * 3);
        assert(write(fd, fill, pgsz * 3) == (ssize_t)(pgsz * 3));
        free(fill);

        unsigned char *base = mmap(NULL, pgsz * 3, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        assert(base != MAP_FAILED);
        close(fd);

        base[0] = 0x55;
        base[pgsz * 2] = 0xAA;
        write_ret_imm32_code(base + pgsz, 42);
        uint64_t sentinel = 0xDEADBEEFCAFEBABEULL;
        memcpy(base + pgsz + pgsz - 8, &sentinel, 8);

        assert(find_vma_info((uintptr_t)(base + pgsz), perms, path));
        assert(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);

        assert(mprotect(base + pgsz, 17, PROT_READ | PROT_EXEC) == 0);
        int (*fn1)(void) = (int (*)(void))(base + pgsz);
        assert(fn1() == 42);
        uint64_t got_sentinel = 0;
        memcpy(&got_sentinel, base + pgsz + pgsz - 8, 8);
        assert(got_sentinel == sentinel);
        assert(base[0] == 0x55 && base[pgsz * 2] == 0xAA);

        /* Page 1 must now be anonymous r-xp; pages 0 and 2 remain file-backed rw-p */
        assert(find_vma_info((uintptr_t)(base + pgsz), perms, path));
        assert(strcmp(perms, "r-xp") == 0 && path[0] == '\0');
        assert(find_vma_info((uintptr_t)base, perms, path));
        assert(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);
        assert(find_vma_info((uintptr_t)(base + pgsz * 2), perms, path));
        assert(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);
        assert(munmap(base, pgsz * 3) == 0);

        /* 2. Multi-VMA with PROT_NONE sub-VMA + readable CoW-dirtied sub-VMA promoted together */
        fd = open("/tmp/execmod_none.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
        assert(fd >= 0);
        assert(ftruncate(fd, (off_t)(pgsz * 2)) == 0);
        unsigned char *mp2 = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        assert(mp2 != MAP_FAILED);
        close(fd);
        write_ret_imm32_code(mp2, 11);
        write_ret_imm32_code(mp2 + pgsz, 22);
        assert(mprotect(mp2 + pgsz, pgsz, PROT_NONE) == 0);
        assert(find_vma_info((uintptr_t)(mp2 + pgsz), perms, path));
        assert(strcmp(perms, "---p") == 0 && strstr(path, "execmod_none.bin") != NULL);
        assert(mprotect(mp2, pgsz * 2, PROT_READ | PROT_EXEC) == 0);
        assert(((int (*)(void))mp2)() == 11);
        assert(((int (*)(void))(mp2 + pgsz))() == 22);
        assert(find_vma_info((uintptr_t)mp2, perms, path) && strcmp(perms, "r-xp") == 0 && path[0] == '\0');
        assert(find_vma_info((uintptr_t)(mp2 + pgsz), perms, path) && strcmp(perms, "r-xp") == 0 && path[0] == '\0');
        assert(munmap(mp2, pgsz * 2) == 0);

        /* 3. MAP_SHARED file mapping MUST NOT be rewritten (returns -EACCES) */
        fd = open("/tmp/execmod_shared.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
        assert(fd >= 0);
        assert(ftruncate(fd, (off_t)pgsz) == 0);
        unsigned char *sh = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        assert(sh != MAP_FAILED);
        close(fd);
        write_ret_imm32_code(sh, 99);
        errno = 0;
        assert(mprotect(sh, pgsz, PROT_READ | PROT_EXEC) == -1 && errno == EACCES);
        assert(find_vma_info((uintptr_t)sh, perms, path));
        assert(strcmp(perms, "rw-s") == 0 && strstr(path, "execmod_shared.bin") != NULL);
        assert(munmap(sh, pgsz) == 0);

        /* 4. [heap] (sbrk) MUST NOT be rewritten (returns -EACCES) */
        void *hb0 = sbrk(0);
        assert(hb0 != (void *)-1);
        uintptr_t haddr = ((uintptr_t)hb0 + pgsz - 1) & ~(pgsz - 1);
        size_t hgrow = (haddr - (uintptr_t)hb0) + pgsz * 2;
        assert(sbrk((intptr_t)hgrow) != (void *)-1);
        unsigned char *hp = (unsigned char *)haddr;
        write_ret_imm32_code(hp, 55);
        assert(find_vma_info((uintptr_t)hp, perms, path) && strcmp(path, "[heap]") == 0);
        errno = 0;
        assert(mprotect(hp, pgsz, PROT_READ | PROT_EXEC) == -1 && errno == EACCES);
        assert(find_vma_info((uintptr_t)hp, perms, path));
        assert(strcmp(perms, "rw-p") == 0 && strcmp(path, "[heap]") == 0);

        /* 5. Normal anonymous mapping (execmem) still succeeds cleanly */
        unsigned char *anon = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        assert(anon != MAP_FAILED);
        write_ret_imm32_code(anon, 77);
        assert(mprotect(anon, pgsz, PROT_READ | PROT_EXEC) == 0);
        assert(((int (*)(void))anon)() == 77);
        assert(munmap(anon, pgsz) == 0);

        /* 6. Atomic mremap under concurrent readers + concurrent overlapping mprotect threads */
        for (int iter = 0; iter < 16; iter++) {
            char mpath[64];
            snprintf(mpath, sizeof(mpath), "/tmp/execmod_mt_%d.bin", iter);
            fd = open(mpath, O_RDWR | O_CREAT | O_TRUNC, 0644);
            assert(fd >= 0 && ftruncate(fd, (off_t)(pgsz * 2)) == 0);
            unsigned char *mb = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
            assert(mb != MAP_FAILED);
            close(fd);
            uint64_t pat = 0xA55A123456789AB0ULL ^ (uint64_t)iter;
            size_t nwords = pgsz / sizeof(uint64_t);
            uint64_t *w0 = (uint64_t *)mb;
            for (size_t i = 0; i < nwords; i++) w0[i] = pat;
            write_ret_imm32_code(mb + pgsz, (uint32_t)(300 + iter));

            struct execmod_reader_ctx rctx = {
                .page = (volatile uint64_t *)mb,
                .nwords = nwords,
                .expected = pat,
                .stop = 0,
                .saw_bad = 0,
            };
            pthread_t rth[2];
            for (int i = 0; i < 2; i++) assert(pthread_create(&rth[i], NULL, execmod_reader_worker, &rctx) == 0);

            struct execmod_mt_ctx mctx;
            assert(pthread_barrier_init(&mctx.bar, NULL, 4) == 0);
            mctx.base = mb;
            mctx.len = pgsz * 2;
            pthread_t mth[4];
            for (int i = 0; i < 4; i++) assert(pthread_create(&mth[i], NULL, execmod_mprotect_worker, &mctx) == 0);
            for (int i = 0; i < 4; i++) assert(pthread_join(mth[i], NULL) == 0);
            pthread_barrier_destroy(&mctx.bar);

            __atomic_store_n(&rctx.stop, 1, __ATOMIC_RELEASE);
            for (int i = 0; i < 2; i++) assert(pthread_join(rth[i], NULL) == 0);
            assert(rctx.saw_bad == 0);
            assert(((int (*)(void))(mb + pgsz))() == 300 + iter);
            assert(find_vma_info((uintptr_t)mb, perms, path) && strcmp(perms, "r-xp") == 0 && path[0] == '\0');
            assert(munmap(mb, pgsz * 2) == 0);
            unlink(mpath);
        }

        /* 7. Past-EOF MAP_PRIVATE file mapping (Wine VirtualSize > SizeOfRawData) never faults SIGBUS */
        for (int del = 0; del < 2; del++) {
            const char *epath = del ? "/tmp/execmod_eof_del.bin" : "/tmp/execmod_eof.bin";
            fd = open(epath, O_RDWR | O_CREAT | O_TRUNC, 0644);
            assert(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);
            unsigned char *eb = mmap(NULL, pgsz * 3, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
            assert(eb != MAP_FAILED);
            close(fd);
            if (del) assert(unlink(epath) == 0);
            write_ret_imm32_code(eb, del ? 67 : 66);
            assert(mprotect(eb, pgsz * 3, PROT_READ | PROT_EXEC) == 0);
            assert(((int (*)(void))eb)() == (del ? 67 : 66));
            /* Past-EOF tail pages must be safely zero-filled anonymous memory (zero SIGBUS) */
            assert(eb[pgsz] == 0 && eb[pgsz * 2] == 0 && eb[pgsz * 3 - 1] == 0);
            assert(find_vma_info((uintptr_t)eb, perms, path) && strcmp(perms, "r-xp") == 0 && path[0] == '\0');
            assert(munmap(eb, pgsz * 3) == 0);
            if (!del) unlink(epath);
        }

        /* 8. Execute-only (PROT_EXEC without PROT_READ) fallback */
        fd = open("/tmp/execmod_xo.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
        assert(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);
        unsigned char *xo = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        assert(xo != MAP_FAILED);
        close(fd);
        write_ret_imm32_code(xo, 51);
        assert(mprotect(xo, pgsz, PROT_EXEC) == 0);
        assert(((int (*)(void))xo)() == 51);
        assert(find_vma_info((uintptr_t)xo, perms, path) && strcmp(perms, "--xp") == 0 && path[0] == '\0');
        assert(munmap(xo, pgsz) == 0);
        unlink("/tmp/execmod_xo.bin");

        /* 9. Worker-thread execmod promotion must not leak PROT_NONE guard pages */
        {
            int none_before = 0, none_after = 0;
            FILE *mf = fopen("/proc/self/maps", "r");
            assert(mf != NULL);
            char mline[512];
            while (fgets(mline, sizeof(mline), mf)) {
                unsigned long lo = 0, hi = 0;
                char mp[8] = {0};
                if (sscanf(mline, "%lx-%lx %4s", &lo, &hi, mp) == 3 &&
                    strcmp(mp, "---p") == 0 && hi - lo == pgsz) none_before++;
            }
            fclose(mf);

            for (int iter = 0; iter < 8; iter++) {
                fd = open("/tmp/execmod_guard.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
                assert(fd >= 0 && ftruncate(fd, (off_t)(pgsz * 2)) == 0);
                unsigned char *gb = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
                assert(gb != MAP_FAILED);
                close(fd);
                write_ret_imm32_code(gb, 80 + iter);
                struct execmod_mt_ctx gctx;
                assert(pthread_barrier_init(&gctx.bar, NULL, 1) == 0);
                gctx.base = gb;
                gctx.len = pgsz * 2;
                pthread_t gth;
                assert(pthread_create(&gth, NULL, execmod_mprotect_worker, &gctx) == 0);
                assert(pthread_join(gth, NULL) == 0);
                pthread_barrier_destroy(&gctx.bar);
                assert(((int (*)(void))gb)() == 80 + iter);
                assert(munmap(gb, pgsz * 2) == 0);
                unlink("/tmp/execmod_guard.bin");
            }

            mf = fopen("/proc/self/maps", "r");
            assert(mf != NULL);
            while (fgets(mline, sizeof(mline), mf)) {
                unsigned long lo = 0, hi = 0;
                char mp[8] = {0};
                if (sscanf(mline, "%lx-%lx %4s", &lo, &hi, mp) == 3 &&
                    strcmp(mp, "---p") == 0 && hi - lo == pgsz) none_after++;
            }
            fclose(mf);
            assert(none_after <= none_before + 1);
        }

        printf("EXECMOD_FALLBACK_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--sysv-v1-upgrade") == 0) {
        /* Non-creating IPC syscalls on undersized v1 .sysv/state must return ENOENT/EINVAL, never EIO */
        errno = 0;
        assert(shmget(0x13572468, 4096, 0) == -1 && errno == ENOENT);
        struct shmid_ds ds;
        errno = 0;
        assert(shmctl(4096, IPC_STAT, &ds) == -1 && errno == EINVAL);
        /* Creating syscall upgrades .sysv/state cleanly to v2 */
        int sid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
        assert(sid >= 0);
        assert(shmctl(sid, IPC_RMID, NULL) == 0);
        printf("SYSV_V1_UPGRADE_OK\n");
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

    if (argc >= 2 && strcmp(argv[1], "--execveat-memfd") == 0) {
        assert(strcmp(argv[0], "memfd_guest") == 0);
        return 43;
    }

    if (argc >= 2 && strcmp(argv[1], "--big-args") == 0) {
        assert(argc == 2002);
        for (int i = 0; i < 2000; i++) {
            char exp[32];
            snprintf(exp, sizeof(exp), "a%d", i);
            assert(strcmp(argv[2 + i], exp) == 0);
            char ek[32], ev[32];
            snprintf(ek, sizeof(ek), "BIGE_%d", i);
            snprintf(ev, sizeof(ev), "val_%d", i);
            const char *got = getenv(ek);
            assert(got != NULL && strcmp(got, ev) == 0);
        }
        return 0;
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

    /* 6d. Part A Box64/Wine stability hardening checks */
    {
        /* A1. PR_SET_SYSCALL_USER_DISPATCH (59) rejected directly in BPF with -EINVAL */
        errno = 0;
        assert(prctl(59, 1, 0, 0, 0) == -1 && errno == EINVAL);
        errno = 0;
        assert(prctl(59, 0, 0, 0, 0) == -1 && errno == EINVAL);

        /* A3a. Box64 protectDB / Wine PAGE_GUARD: SIGSEGV inside SIGSYS runs guest handler */
        void *pg = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        assert(pg != MAP_FAILED);
        strcpy((char *)pg, "/etc/os-release");
        g_protectdb_page = pg;
        g_protectdb_faults = 0;
        struct sigaction segv_sa, segv_old;
        memset(&segv_sa, 0, sizeof(segv_sa));
        segv_sa.sa_sigaction = protectdb_segv_fn;
        segv_sa.sa_flags = SA_SIGINFO;
        assert(sigaction(SIGSEGV, &segv_sa, &segv_old) == 0);
        assert(mprotect(pg, 4096, PROT_NONE) == 0);
        assert(access((const char *)pg, F_OK) == 0);
        assert(g_protectdb_faults == 1);
        assert(sigaction(SIGSEGV, &segv_old, NULL) == 0);
        g_protectdb_page = NULL;
        assert(munmap(pg, 4096) == 0);

        /* A3b. rt_sigsuspend with sigfillset + signal handler issuing trapped stat/openat */
        struct sigaction u1_sa, u1_old;
        memset(&u1_sa, 0, sizeof(u1_sa));
        u1_sa.sa_handler = sigsuspend_usr1_fn;
        sigfillset(&u1_sa.sa_mask);
        assert(sigaction(SIGUSR1, &u1_sa, &u1_old) == 0);
        sigset_t blk, prev_blk;
        sigemptyset(&blk);
        sigaddset(&blk, SIGUSR1);
        assert(sigprocmask(SIG_BLOCK, &blk, &prev_blk) == 0);
        g_sigsuspend_ok = 0;
        pid_t parent_pid = getpid();
        pid_t sp = fork();
        if (sp == 0) {
            struct timespec sl = { 0, 20000000L };
            nanosleep(&sl, NULL);
            kill(parent_pid, SIGUSR1);
            _exit(0);
        }
        assert(sp > 0);
        sigset_t sus_mask;
        sigfillset(&sus_mask);
        sigdelset(&sus_mask, SIGUSR1);
        errno = 0;
        assert(sigsuspend(&sus_mask) == -1 && errno == EINTR);
        assert(g_sigsuspend_ok == 1);
        int st = 0;
        assert(waitpid(sp, &st, 0) == sp && WIFEXITED(st) && WEXITSTATUS(st) == 0);
        assert(sigprocmask(SIG_SETMASK, &prev_blk, NULL) == 0);
        assert(sigaction(SIGUSR1, &u1_old, NULL) == 0);

        /* A5. execveat(AT_EMPTY_PATH) (memfd + O_PATH) and AT_SYMLINK_NOFOLLOW (-ELOOP) */
        (void)unlink("/tmp/execat_sym");
        assert(symlink("/usr/bin/guest_check", "/tmp/execat_sym") == 0);
        char *ea_sym[] = { "/tmp/execat_sym", "--child", NULL };
        errno = 0;
        assert(syscall(SYS_execveat, AT_FDCWD, "/tmp/execat_sym", ea_sym, environ, AT_SYMLINK_NOFOLLOW) == -1 && errno == ELOOP);
        errno = 0;
        assert(syscall(SYS_execveat, -1, "", ea_sym, environ, AT_EMPTY_PATH) == -1 && errno == EBADF);

        /* Non-symlink succeeds with AT_SYMLINK_NOFOLLOW */
        pid_t ep = fork();
        if (ep == 0) {
            char *ea_ok[] = { "/usr/bin/guest_check", "--child", NULL };
            syscall(SYS_execveat, AT_FDCWD, "/usr/bin/guest_check", ea_ok, environ, AT_SYMLINK_NOFOLLOW);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

        /* execveat(AT_EMPTY_PATH) with memfd_create */
        ep = fork();
        if (ep == 0) {
            int mfd = (int)syscall(SYS_memfd_create, "exec_test", 1U /* MFD_CLOEXEC */);
            assert(mfd >= 0);
            int src = open("/usr/bin/guest_check", O_RDONLY);
            assert(src >= 0);
            char cbuf[8192];
            ssize_t nr;
            while ((nr = read(src, cbuf, sizeof(cbuf))) > 0) {
                ssize_t off = 0;
                while (off < nr) {
                    ssize_t nw = write(mfd, cbuf + off, (size_t)(nr - off));
                    assert(nw > 0);
                    off += nw;
                }
            }
            close(src);
            char *ma[] = { "memfd_guest", "--execveat-memfd", NULL };
            syscall(SYS_execveat, mfd, "", ma, environ, AT_EMPTY_PATH);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 43);

        /* execveat(AT_EMPTY_PATH) with O_PATH fd */
        ep = fork();
        if (ep == 0) {
            int pfd = open("/usr/bin/guest_check", O_PATH | O_CLOEXEC);
            assert(pfd >= 0);
            char *pa[] = { "/usr/bin/guest_check", "--child", NULL };
            syscall(SYS_execveat, pfd, "", pa, environ, AT_EMPTY_PATH);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

        /* execveat(AT_EMPTY_PATH) on O_PATH FIFO must fail -EACCES immediately (no hang!),
         * NULL path -> -EFAULT, O_PATH|O_NOFOLLOW symlink -> -ELOOP, unlinked script -> succeeds */
        (void)unlink("/tmp/execat_fifo");
        assert(mkfifo("/tmp/execat_fifo", 0600) == 0);
        int fifo_fd = open("/tmp/execat_fifo", O_PATH | O_CLOEXEC);
        assert(fifo_fd >= 0);
        errno = 0;
        assert(syscall(SYS_execveat, fifo_fd, "", ea_sym, environ, AT_EMPTY_PATH) == -1 && errno == EACCES);
        close(fifo_fd);
        unlink("/tmp/execat_fifo");

        int sym_opath = open("/tmp/execat_sym", O_PATH | O_NOFOLLOW | O_CLOEXEC);
        assert(sym_opath >= 0);
        errno = 0;
        assert(syscall(SYS_execveat, sym_opath, "", ea_sym, environ, AT_EMPTY_PATH) == -1 && errno == ELOOP);
        close(sym_opath);

        int reg_opath = open("/usr/bin/guest_check", O_PATH | O_CLOEXEC);
        assert(reg_opath >= 0);
        errno = 0;
        assert(syscall(SYS_execveat, reg_opath, NULL, ea_sym, environ, AT_EMPTY_PATH) == -1 && errno == EFAULT);
        close(reg_opath);

        ep = fork();
        if (ep == 0) {
            int sfd = open("/tmp/unlinked_exec_script.sh", O_RDWR | O_CREAT | O_TRUNC, 0755);
            assert(sfd >= 0);
            const char *sc_txt = "#!/bin/guest_check --child\n";
            assert(write(sfd, sc_txt, strlen(sc_txt)) == (ssize_t)strlen(sc_txt));
            assert(unlink("/tmp/unlinked_exec_script.sh") == 0);
            char *ua[] = { "unlinked_sc", NULL };
            syscall(SYS_execveat, sfd, "", ua, environ, AT_EMPTY_PATH);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 42);

        /* P1-5: 40 threads blocked in trapped recvmsg() must release scratch slots before blocking */
        {
            enum { NBLK = 40 };
            int sp[NBLK][2];
            pthread_t bth[NBLK];
            for (int i = 0; i < NBLK; i++) {
                assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, sp[i]) == 0);
                assert(pthread_create(&bth[i], NULL, blocked_recvmsg_worker, &sp[i][0]) == 0);
            }
            struct timespec wt = { 0, 20000000L };
            nanosleep(&wt, NULL);
            for (int i = 0; i < 64; i++) {
                struct stat st_b;
                assert(stat("/etc/os-release", &st_b) == 0);
            }
            for (int i = 0; i < NBLK; i++) {
                char ch = 'X';
                assert(write(sp[i][1], &ch, 1) == 1);
            }
            for (int i = 0; i < NBLK; i++) {
                assert(pthread_join(bth[i], NULL) == 0);
                close(sp[i][0]);
                close(sp[i][1]);
            }
        }

        /* A6. argv/envp with 2,000 arguments + 2,000 env vars (no silent truncation) & E2BIG above 16384 */
        ep = fork();
        if (ep == 0) {
            char **bargv = malloc(2003 * sizeof(char *));
            char **benvp = malloc(2002 * sizeof(char *));
            assert(bargv && benvp);
            bargv[0] = "/bin/guest_check";
            bargv[1] = "--big-args";
            for (int i = 0; i < 2000; i++) {
                bargv[2 + i] = malloc(16);
                snprintf(bargv[2 + i], 16, "a%d", i);
                benvp[i] = malloc(32);
                snprintf(benvp[i], 32, "BIGE_%d=val_%d", i, i);
            }
            bargv[2002] = NULL;
            benvp[2000] = "PATH=/usr/bin";
            benvp[2001] = NULL;
            execve("/bin/guest_check", bargv, benvp);
            _exit(127);
        }
        assert(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);
        {
            char **too_many = malloc(16387 * sizeof(char *));
            assert(too_many != NULL);
            too_many[0] = "/bin/guest_check";
            for (int i = 1; i <= 16385; i++) too_many[i] = "x";
            too_many[16386] = NULL;
            errno = 0;
            assert(execve("/bin/guest_check", too_many, environ) == -1 && errno == E2BIG);
            free(too_many);
        }

        /* A7. SysV SHM: >150 segments simultaneously + dead-creator IPC_PRIVATE orphan reclamation */
        {
            int ids[160];
            void *ptrs[160];
            for (int i = 0; i < 160; i++) {
                ids[i] = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
                assert(ids[i] >= 0);
                ptrs[i] = shmat(ids[i], NULL, 0);
                assert(ptrs[i] != (void *)-1);
                ((int *)ptrs[i])[0] = i + 1000;
            }
            for (int i = 0; i < 160; i++) {
                assert(((int *)ptrs[i])[0] == i + 1000);
                assert(shmdt(ptrs[i]) == 0);
                assert(shmctl(ids[i], IPC_RMID, NULL) == 0);
            }

            /* Dead-creator IPC_PRIVATE orphan reclamation (while keeping named & live-attached segments) */
            int pfd[2];
            assert(pipe(pfd) == 0);
            pid_t op = fork();
            if (op == 0) {
                close(pfd[0]);
                int out_ids[7]; /* 5 unattached IPC_PRIVATE + 1 to-be-attached IPC_PRIVATE + 1 named */
                for (int i = 0; i < 6; i++) {
                    out_ids[i] = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
                    assert(out_ids[i] >= 0);
                }
                out_ids[6] = shmget(0x55AA1234, 4096, IPC_CREAT | IPC_EXCL | 0600);
                assert(out_ids[6] >= 0);
                assert(write(pfd[1], out_ids, sizeof(out_ids)) == (ssize_t)sizeof(out_ids));
                close(pfd[1]);
                /* Wait for parent to attach out_ids[5] before exiting? No, parent attaches after reading?
                 * Wait: attach before we die vs before reclamation: parent reads pipe before we exit! */
                _exit(0);
            }
            assert(op > 0);
            close(pfd[1]);
            int oids[7] = {0};
            assert(read(pfd[0], oids, sizeof(oids)) == (ssize_t)sizeof(oids));
            close(pfd[0]);
            assert(waitpid(op, &st, 0) == op && WIFEXITED(st) && WEXITSTATUS(st) == 0);

            /* Attach oids[5] BEFORE triggering reclamation so it has nattch==1 */
            void *held = shmat(oids[5], NULL, 0);
            assert(held != (void *)-1);

            /* P1-8: When free slots exist, shmget MUST NOT eagerly destroy unattached IPC_PRIVATE segments */
            int probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            assert(probe >= 0);
            assert(shmctl(probe, IPC_RMID, NULL) == 0);
            struct shmid_ds sds;
            for (int i = 0; i < 5; i++) {
                assert(shmctl(oids[i], IPC_STAT, &sds) == 0);
            }

            /* Fill remaining slots up to IPC_MAX_SHM (1024), then trigger full-table orphan reclamation */
            int fillers[1024];
            int nfill = 0;
            for (int i = 0; i < 1017; i++) {
                int fid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
                assert(fid >= 0);
                fillers[nfill++] = fid;
            }
            /* Table is now full (7 from child + 1017 live fillers = 1024); next shmget must reclaim oids[0..4] */
            probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            assert(probe >= 0);
            fillers[nfill++] = probe;

            for (int i = 0; i < 5; i++) {
                errno = 0;
                assert(shmctl(oids[i], IPC_STAT, &sds) == -1 && errno == EINVAL);
            }
            /* Attached IPC_PRIVATE (oids[5]) and named segment (oids[6]) must NOT be reclaimed! */
            assert(shmctl(oids[5], IPC_STAT, &sds) == 0 && sds.shm_nattch == 1);
            assert(shmctl(oids[6], IPC_STAT, &sds) == 0);

            /* Detach oids[5], fill the 4 remaining free slots, then next shmget reclaims oids[5] while named oids[6] survives */
            assert(shmdt(held) == 0);
            for (int i = 0; i < 4; i++) {
                int fid = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
                assert(fid >= 0);
                fillers[nfill++] = fid;
            }
            probe = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
            assert(probe >= 0);
            fillers[nfill++] = probe;
            errno = 0;
            assert(shmctl(oids[5], IPC_STAT, &sds) == -1 && errno == EINVAL);
            assert(shmctl(oids[6], IPC_STAT, &sds) == 0);

            for (int i = 0; i < nfill; i++) assert(shmctl(fillers[i], IPC_RMID, NULL) == 0);
            assert(shmctl(oids[6], IPC_RMID, NULL) == 0);
        }
        /* A8. Normal mprotect(PROT_READ|PROT_EXEC) (anon + CoW file fast path) + pre-commit ET_EXEC VA check */
        {
            size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
            char perms[5], mpath[256];

            /* Normal anonymous RW -> RX */
            unsigned char *jit = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            assert(jit != MAP_FAILED);
            write_ret_imm32_code(jit, 123);
            assert(mprotect(jit, pgsz, PROT_READ | PROT_EXEC) == 0);
            assert(((int (*)(void))jit)() == 123);
            assert(mprotect(jit, pgsz, PROT_READ) == 0);
            assert(munmap(jit, pgsz) == 0);

            /* Normal CoW file RW -> RX takes fast path without unnecessary rewrite on permissive host */
            int pfd = open("/tmp/norm_exec_priv.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
            assert(pfd >= 0 && ftruncate(pfd, (off_t)pgsz) == 0);
            unsigned char *fp = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, pfd, 0);
            assert(fp != MAP_FAILED);
            close(pfd);
            write_ret_imm32_code(fp, 88);
            assert(mprotect(fp, pgsz, PROT_READ | PROT_EXEC) == 0);
            assert(((int (*)(void))fp)() == 88);
            assert(find_vma_info((uintptr_t)fp, perms, mpath));
            assert(strcmp(perms, "r-xp") == 0 && strstr(mpath, "norm_exec_priv.bin") != NULL);
            assert(munmap(fp, pgsz) == 0);

            /* Pre-commit ET_EXEC VA bounds check returns -ENOMEM without killing caller */
            write_synth_et_exec("/tmp/high_va_exec", 0x7d7d000000000000ULL, 4096, 0x7d7d000000000000ULL);
            char *ha[] = { "/tmp/high_va_exec", NULL };
            errno = 0;
            assert(execv("/tmp/high_va_exec", ha) == -1 && errno == ENOMEM);

            /* Adaptive tight host VA boundary check (39-bit / 47-bit / 48-bit / 52-bit kernels) */
            uintptr_t va_bound = detect_host_va_bound(pgsz);
            if (va_bound != 0) {
                write_synth_et_exec("/tmp/va_bound_exec", (uint64_t)va_bound, pgsz, (uint64_t)va_bound);
                char *bab[] = { "/tmp/va_bound_exec", NULL };
                errno = 0;
                assert(execv("/tmp/va_bound_exec", bab) == -1 && errno == ENOMEM);
            }

            /* Wrap-around p_vaddr + p_memsz also returns -ENOMEM pre-commit */
            write_synth_et_exec("/tmp/wrap_va_exec", 0xfffffffffffff000ULL, 0x2000ULL, 0xfffffffffffff000ULL);
            char *wa[] = { "/tmp/wrap_va_exec", NULL };
            errno = 0;
            assert(execv("/tmp/wrap_va_exec", wa) == -1 && errno == ENOMEM);

            /* Caller process VM remains intact after failed execve */
            struct stat alive_st;
            assert(stat("/etc/os-release", &alive_st) == 0);
        }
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

"$CC" -O2 -Wl,--dynamic-linker="$GUEST_LD" -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib \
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
assert_args "VINPUT_BPF_BYPASS_OK" "$(./lkernel "$ROOT" /bin/guest_check --vinput-bpf-bypass)" "vinput disabled bypasses BPF for E/H ioctl and uevent socket"
LKERNEL_NOVINPUT_ARCH_FLAGS=()
if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
    LKERNEL_NOVINPUT_ARCH_FLAGS=(-mno-outline-atomics -mbranch-protection=none)
fi
"$CC" -O2 -Wall -Wextra -Werror -DLKERNEL_ENABLE_VINPUT=0 -fvisibility=hidden -ffreestanding -nostdlib \
    -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE "${LKERNEL_NOVINPUT_ARCH_FLAGS[@]}" \
    -static-pie -Wl,--no-dynamic-linker -o "$ROOT/tmp/lkernel_novinput" lkernel.c
if readelf -r "$ROOT/tmp/lkernel_novinput" | grep -qE 'R_(X86_64|AARCH64)_'; then
    echo "FAIL: relocations in LKERNEL_ENABLE_VINPUT=0 build"; exit 1
fi
if readelf -l "$ROOT/tmp/lkernel_novinput" | grep -q 'INTERP'; then
    echo "FAIL: PT_INTERP in LKERNEL_ENABLE_VINPUT=0 build"; exit 1
fi
assert_args "VINPUT_BPF_BYPASS_OK" "$("$ROOT/tmp/lkernel_novinput" "$ROOT" /bin/guest_check --vinput-bpf-bypass)" "LKERNEL_ENABLE_VINPUT=0 build bypasses BPF and runs cleanly"
assert_args "EXECMOD_FALLBACK_OK" "$(ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1 ./lkernel "$ROOT" /bin/guest_check --execmod-fallback)" "SELinux execmod mprotect fallback (atomic mremap, concurrent threads, past-EOF, execute-only, PROT_NONE, reject shared/heap)"
mkdir -p "$ROOT/dev/shm/.sysv"
dd if=/dev/zero of="$ROOT/dev/shm/.sysv/state" bs=4096 count=1 status=none
assert_args "SYSV_V1_UPGRADE_OK" "$(./lkernel "$ROOT" /bin/guest_check --sysv-v1-upgrade)" "SysV .sysv/state v1->v2 upgrade returns ENOENT/EINVAL (not EIO)"
HOST_AUXV="$("$LD_HOST" --library-path "$ROOT/usr/lib" "$ROOT/usr/bin/guest_check" --auxv)"
[ -n "$HOST_AUXV" ] || { echo "FAIL: failed to read host auxv via $LD_HOST"; exit 1; }
assert_args "$HOST_AUXV" "$(./lkernel "$ROOT" /bin/guest_check --auxv)" "forwards AT_HWCAP/AT_HWCAP2/AT_CLKTCK"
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
"$CC" -O2 "$ROOT/tmp/proc_eacces_wrap.c" -o "$ROOT/tmp/proc_eacces_wrap"
touch "$ROOT/tmp/deny_file" && chmod 000 "$ROOT/tmp/deny_file"
mkdir -p "$ROOT/tmp/deny_dir" && chmod 000 "$ROOT/tmp/deny_dir"
POUT="$("$ROOT/tmp/proc_eacces_wrap" "$ROOT/tmp/deny_file" "$ROOT/tmp/deny_dir" ./lkernel "$ROOT" /bin/guest_check --proc-fallback)"
chmod 700 "$ROOT/tmp/deny_dir" "$ROOT/tmp/deny_file"
[ "$POUT" = "PROC_FALLBACK_OK" ] || [ "$POUT" = "SKIP" ] || { echo "FAIL (proc fallback): got '$POUT'"; exit 1; }

echo "[6/7] Checking user-space binfmt (EM_386 -> /bin/echo, disable, loop guard, fallback)..."
cat > "$ROOT/tmp/guest_echo.c" <<'EOF'
#include <stdio.h>
int main(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        printf("%s%s", i == 1 ? "" : " ", argv[i]);
    }
    printf("\n");
    return 0;
}
EOF
"$CC" -O2 -Wl,--dynamic-linker="$GUEST_LD" -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib \
    "$ROOT/tmp/guest_echo.c" -o "$ROOT/usr/bin/echo"

# Generate synthetic foreign ELFs with pure C (zero python3 dependency)
cat > "$ROOT/tmp/mk_foreign_elf.c" <<'EOF'
#include <stdint.h>
#include <stdio.h>
#include <string.h>
static int emit_elf(const char *path, uint8_t cls, uint16_t mach) {
    uint8_t b[64];
    memset(b, 0, sizeof(b));
    b[0] = 0x7f; b[1] = 'E'; b[2] = 'L'; b[3] = 'F';
    b[4] = cls; b[5] = 1; b[6] = 1;
    uint16_t ty = 2; uint32_t ver = 1; uint16_t eh = (cls == 1) ? 52 : 64;
    memcpy(b + 16, &ty, 2); memcpy(b + 18, &mach, 2); memcpy(b + 20, &ver, 4);
    memcpy(b + (cls == 1 ? 40 : 52), &eh, 2);
    FILE *f = fopen(path, "wb");
    if (!f) return 1;
    size_t n = fwrite(b, 1, eh, f);
    fclose(f);
    return n != eh;
}
int main(int argc, char **argv) {
    if (argc < 3) return 2;
    return emit_elf(argv[1], 1 /* ELFCLASS32 */, 3 /* EM_386 */) ||
           emit_elf(argv[2], 2 /* ELFCLASS64 */, 62 /* EM_X86_64 */);
}
EOF
"$CC" -O2 "$ROOT/tmp/mk_foreign_elf.c" -o "$ROOT/tmp/mk_foreign_elf"
"$ROOT/tmp/mk_foreign_elf" "$ROOT/tmp/fake_i386" "$ROOT/tmp/fake_x86_64"
chmod 0755 "$ROOT/tmp/fake_i386" "$ROOT/tmp/fake_x86_64"

assert_args "/tmp/fake_i386 foo bar" \
    "$(ORONIX_BINFMT_I386=/bin/echo ./lkernel "$ROOT" /tmp/fake_i386 foo bar)" \
    "binfmt EM_386 via ORONIX_BINFMT_I386"
assert_args "/tmp/fake_i386 baz" \
    "$(env -u ORONIX_BINFMT_I386 ORONIX_BINFMT_X86_64=/bin/echo ./lkernel "$ROOT" /tmp/fake_i386 baz)" \
    "binfmt EM_386 fallback to ORONIX_BINFMT_X86_64"
assert_args "/tmp/fake_i386 stale" \
    "$(ORONIX_BINFMT_I386=/nonexistent/box64 ORONIX_BINFMT_X86_64=/bin/echo ./lkernel "$ROOT" /tmp/fake_i386 stale)" \
    "binfmt EM_386 stale override falls back cleanly"
rc_rel=0
ORONIX_BINFMT_I386=bin/echo env -u ORONIX_BINFMT_X86_64 ./lkernel "$ROOT" /tmp/fake_i386 rel >/dev/null 2>&1 || rc_rel=$?
[ "$rc_rel" -ne 0 ] || { echo "FAIL: relative ORONIX_BINFMT_I386 should be rejected"; exit 1; }
rc_dis=0
ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_I386=/bin/echo ./lkernel "$ROOT" /tmp/fake_i386 foo >/dev/null 2>&1 || rc_dis=$?
[ "$rc_dis" -ne 0 ] || { echo "FAIL: ORONIX_BINFMT_DISABLE=1 should reject EM_386"; exit 1; }
rc_loop=0
ORONIX_BINFMT_I386=/tmp/fake_i386 ./lkernel "$ROOT" /tmp/fake_i386 foo >/dev/null 2>&1 || rc_loop=$?
[ "$rc_loop" -ne 0 ] || { echo "FAIL: self-referencing binfmt must fail without infinite loop"; exit 1; }
if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
    assert_args "/tmp/fake_x86_64 x64arg" \
        "$(ORONIX_BINFMT_X86_64=/bin/echo ./lkernel "$ROOT" /tmp/fake_x86_64 x64arg)" \
        "binfmt EM_X86_64 on aarch64 via ORONIX_BINFMT_X86_64"
    rc_x64_dis=0
    ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_X86_64=/bin/echo ./lkernel "$ROOT" /tmp/fake_x86_64 x64arg >/dev/null 2>&1 || rc_x64_dis=$?
    [ "$rc_x64_dis" -ne 0 ] || { echo "FAIL: ORONIX_BINFMT_DISABLE=1 should reject EM_X86_64 on aarch64"; exit 1; }
    rc_x64_loop=0
    ORONIX_BINFMT_X86_64=/tmp/fake_x86_64 ./lkernel "$ROOT" /tmp/fake_x86_64 x64arg >/dev/null 2>&1 || rc_x64_loop=$?
    [ "$rc_x64_loop" -ne 0 ] || { echo "FAIL: self-referencing EM_X86_64 binfmt must fail without loop"; exit 1; }
fi

echo "[7/7] Checking virtual input subsystem (10-point suite under fake-root & --no-fake-root)..."
cat > "$ROOT/tmp/vinput_mock_srv.c" <<'EOF'
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include "gp_proto.h"

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int make_listener(const char *dir, const char *name) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s/%s", dir, name);
    unlink(un.sun_path);
    if (bind(fd, (struct sockaddr *)&un, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1)) != 0) {
        close(fd);
        return -1;
    }
    if (listen(fd, 64) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void touch_file(const char *path, const char *content) {
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0660);
    if (fd >= 0) {
        if (content) {
            ssize_t wr = write(fd, content, strlen(content));
            (void)wr;
        }
        close(fd);
    }
}

static void set_bit(uint8_t *buf, size_t len, uint32_t bit) {
    if (bit / 8 < len) buf[bit / 8] |= (uint8_t)(1U << (bit & 7U));
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    signal(SIGPIPE, SIG_IGN);
    const char *dir = argv[1];
    char devdir[256], pbuf[320];
    snprintf(devdir, sizeof(devdir), "%s/dev", dir);
    mkdir(devdir, 0755);
    snprintf(pbuf, sizeof(pbuf), "%s/event0", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event1", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event2", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir); unlink(pbuf);
    snprintf(pbuf, sizeof(pbuf), "%s/regular.txt", devdir); touch_file(pbuf, "plain\n");

    int l_e0  = make_listener(dir, "e0");
    int l_e1  = make_listener(dir, "e1");
    int l_e2  = make_listener(dir, "e2");
    int l_ctl = make_listener(dir, "ctl");
    if (l_e0 < 0 || l_e1 < 0 || l_e2 < 0 || l_ctl < 0) return 3;

    snprintf(pbuf, sizeof(pbuf), "%s/ready", dir);
    touch_file(pbuf, "1");

    int e0_fds[64], ne0 = 0;
    int e1_fds[64], ne1 = 0;
    int e2_fds[64], ne2 = 0;
    int e1_disconnected = 0;
    struct { int fd; int64_t expire; } hung[32];
    int nhung = 0;

    for (;;) {
        struct pollfd pfds[4 + 64 + 64 + 64];
        int np = 0;
        pfds[np++] = (struct pollfd){ l_e0, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_e1, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_e2, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_ctl, POLLIN, 0 };
        for (int i = 0; i < ne0; i++) pfds[np++] = (struct pollfd){ e0_fds[i], POLLIN, 0 };
        for (int i = 0; i < ne1; i++) pfds[np++] = (struct pollfd){ e1_fds[i], POLLIN, 0 };
        for (int i = 0; i < ne2; i++) pfds[np++] = (struct pollfd){ e2_fds[i], POLLIN, 0 };

        int pr = poll(pfds, (nfds_t)np, 50);
        int64_t tnow = now_ms();
        for (int i = 0; i < nhung; ) {
            if (tnow >= hung[i].expire) {
                close(hung[i].fd);
                hung[i] = hung[--nhung];
            } else {
                i++;
            }
        }
        if (pr <= 0) continue;

        /* Accept e0 */
        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e0, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                /* Verify peer abstract address prefix */
                struct sockaddr_un pun;
                socklen_t plen = sizeof(pun);
                if (getpeername(c, (struct sockaddr *)&pun, &plen) != 0 ||
                    plen < 10 || pun.sun_family != AF_UNIX ||
                    pun.sun_path[0] != '\0' || memcmp(pun.sun_path + 1, "oxvd:e0", 7) != 0) {
                    close(c);
                    continue;
                }
                struct gp_input_event ev1 = { 123, 456, GP_EV_KEY, GP_BTN_SOUTH, 1 };
                (void)send(c, &ev1, sizeof(ev1), MSG_NOSIGNAL);
                struct gp_input_event batch[3] = {
                    { 123, 457, GP_EV_ABS, GP_ABS_X, 1234 },
                    { 123, 457, GP_EV_ABS, GP_ABS_Y, -5678 },
                    { 123, 457, GP_EV_SYN, GP_SYN_REPORT, 0 },
                };
                (void)send(c, batch, sizeof(batch), MSG_NOSIGNAL);
                if (ne0 < 64) e0_fds[ne0++] = c; else close(c);
            }
        }
        /* Accept e1 */
        if (pfds[1].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e1, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                if (e1_disconnected) { close(c); continue; }
                if (ne1 < 64) e1_fds[ne1++] = c; else close(c);
            }
        }
        /* Accept e2 */
        if (pfds[2].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e2, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                if (ne2 < 64) e2_fds[ne2++] = c; else close(c);
            }
        }
        /* Accept ctl */
        if (pfds[3].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_ctl, NULL, NULL, SOCK_CLOEXEC);
                if (c < 0) break;
                uint8_t rbuf[sizeof(struct gp_ctl_req) + GP_MAX_IOCTL_PAYLOAD];
                ssize_t nr = recv(c, rbuf, sizeof(rbuf), 0);
                if (nr < (ssize_t)sizeof(struct gp_ctl_req)) { close(c); continue; }
                struct gp_ctl_req req;
                memcpy(&req, rbuf, sizeof(req));
                if (req.magic != GP_CTL_MAGIC || req.version != GP_PROTO_VER) { close(c); continue; }

                if (req.dev_idx == 2) {
                    /* Hung device: intentionally do not reply so client hits 500ms timeout */
                    if (nhung < 32) { hung[nhung].fd = c; hung[nhung].expire = now_ms() + 1500; nhung++; }
                    else close(c);
                    continue;
                }

                struct gp_ctl_resp resp;
                memset(&resp, 0, sizeof(resp));
                resp.magic = GP_CTL_MAGIC;
                uint8_t out[GP_MAX_IOCTL_PAYLOAD];
                memset(out, 0, sizeof(out));
                uint32_t out_len = 0;

                if (req.dev_idx == 1 && e1_disconnected) {
                    resp.ret = -ENODEV;
                } else if (req.cmd == GP_EVIOCGVERSION) {
                    int32_t v = (int32_t)GP_EV_VERSION;
                    memcpy(out, &v, 4);
                    out_len = 4;
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCGID) {
                    struct gp_input_id id = { GP_BUS_VIRTUAL, GP_VIRTUAL_VENDOR, GP_VIRTUAL_PRODUCT, GP_VIRTUAL_VERSION };
                    memcpy(out, &id, sizeof(id));
                    out_len = sizeof(id);
                    resp.ret = 0;
                } else if (GP_IOC_NR(req.cmd) == GP_EVIOC_NR_GNAME) {
                    const char *nm = "Oronix Virtual Gamepad";
                    uint32_t n = (uint32_t)(strlen(nm) + 1);
                    if (n > req.out_cap) n = req.out_cap;
                    memcpy(out, nm, n);
                    out_len = n;
                    resp.ret = (int32_t)n;
                } else if (GP_IOC_NR(req.cmd) >= GP_EVIOC_NR_GBIT_MIN && GP_IOC_NR(req.cmd) <= GP_EVIOC_NR_GBIT_MAX) {
                    uint32_t ev = GP_IOC_NR(req.cmd) - GP_EVIOC_NR_GBIT_MIN;
                    uint32_t n = req.out_cap;
                    if (n > GP_MAX_IOCTL_PAYLOAD) n = GP_MAX_IOCTL_PAYLOAD;
                    if (ev == 0) {
                        set_bit(out, n, GP_EV_SYN); set_bit(out, n, GP_EV_KEY);
                        set_bit(out, n, GP_EV_ABS); set_bit(out, n, GP_EV_FF);
                    } else if (ev == GP_EV_KEY) {
                        set_bit(out, n, GP_BTN_SOUTH); set_bit(out, n, GP_BTN_START);
                    } else if (ev == GP_EV_ABS) {
                        set_bit(out, n, GP_ABS_X); set_bit(out, n, GP_ABS_Y);
                    } else if (ev == GP_EV_FF) {
                        set_bit(out, n, GP_FF_RUMBLE);
                    }
                    out_len = n;
                    resp.ret = (int32_t)n;
                } else if (GP_IOC_NR(req.cmd) >= GP_EVIOC_NR_GABS_MIN && GP_IOC_NR(req.cmd) <= GP_EVIOC_NR_GABS_MAX) {
                    struct gp_input_absinfo ai = { 0, -32768, 32767, 0, 128, 0 };
                    memcpy(out, &ai, sizeof(ai));
                    out_len = sizeof(ai);
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCGEFFECTS) {
                    int32_t effs = GP_MAX_EFFECTS;
                    memcpy(out, &effs, 4);
                    out_len = 4;
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCSFF) {
                    if (!(req.flags & GP_REQ_F_WRITABLE)) {
                        resp.ret = -EACCES;
                    } else if (req.in_len != sizeof(struct gp_ff_effect) || (size_t)nr < sizeof(req) + sizeof(struct gp_ff_effect)) {
                        resp.ret = -EINVAL;
                    } else {
                        struct gp_ff_effect eff;
                        memcpy(&eff, rbuf + sizeof(req), sizeof(eff));
                        if (eff.id == -1) eff.id = 3;
                        memcpy(out, &eff, sizeof(eff));
                        out_len = sizeof(eff);
                        resp.ret = 0;
                    }
                } else if (req.cmd == GP_EVIOCRMFF) {
                    if (!(req.flags & GP_REQ_F_WRITABLE)) resp.ret = -EACCES;
                    else if (req.in_len == 0 && req.out_cap == 0 && req.raw_arg == 3) resp.ret = 0;
                    else resp.ret = -EINVAL;
                } else if (req.cmd == GP_EVIOCGRAB) {
                    if (req.in_len != 0 || req.out_cap != 0) {
                        resp.ret = -EINVAL;
                    } else {
                        if (req.raw_arg == 99) {
                            snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir);
                            touch_file(pbuf, NULL);
                        } else if (req.raw_arg == 98) {
                            snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir);
                            unlink(pbuf);
                        }
                        resp.ret = 0;
                    }
                } else if (req.cmd == GP_EVIOCREVOKE) {
                    if (req.dev_idx == 1) {
                        for (int i = 0; i < ne1; i++) close(e1_fds[i]);
                        ne1 = 0;
                        e1_disconnected = 1;
                    }
                    resp.ret = 0;
                } else {
                    resp.ret = -ENOTTY;
                }

                resp.out_len = out_len;
                struct iovec iov[2] = { { &resp, sizeof(resp) }, { out, out_len } };
                struct msghdr mh;
                memset(&mh, 0, sizeof(mh));
                mh.msg_iov = iov;
                mh.msg_iovlen = out_len > 0 ? 2 : 1;
                (void)sendmsg(c, &mh, MSG_NOSIGNAL);
                close(c);
            }
        }

        /* Handle incoming EV_FF writes on e0 */
        int base = 4;
        for (int i = 0; i < ne0; ) {
            if (pfds[base + i].revents & (POLLIN | POLLHUP | POLLERR)) {
                struct gp_input_event ev;
                ssize_t nr = recv(e0_fds[i], &ev, sizeof(ev), 0);
                if (nr <= 0) {
                    close(e0_fds[i]);
                    e0_fds[i] = e0_fds[--ne0];
                    pfds[base + i] = pfds[base + ne0];
                    continue;
                }
                if (nr == (ssize_t)sizeof(ev) && ev.type == GP_EV_FF && ev.code == 3 && ev.value == 1) {
                    struct gp_input_event ack = { 999, 111, GP_EV_KEY, GP_BTN_START, 1 };
                    (void)send(e0_fds[i], &ack, sizeof(ack), MSG_NOSIGNAL);
                }
            }
            i++;
        }
    }
    return 0;
}
EOF
"$CC" -O2 -Wall -Wextra -Iapp/jni "$ROOT/tmp/vinput_mock_srv.c" -o "$ROOT/tmp/vinput_mock_srv"

cat > "$ROOT/tmp/vinput_guest_test.c" <<'EOF'
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/seccomp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "gp_proto.h"

static int g_alt_fd = -1;
static volatile sig_atomic_t g_alt_ok = 0;

static void altstack_usr1_fn(int sig) {
    (void)sig;
    struct stat st;
    int ver = 0;
    if (stat("/dev/input/event0", &st) == 0 && S_ISCHR(st.st_mode) &&
        fstat(g_alt_fd, &st) == 0 && S_ISCHR(st.st_mode) &&
        ioctl(g_alt_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION) {
        g_alt_ok = 1;
    }
}

static void *mt_ioctl_worker(void *arg) {
    int fd = *(int *)arg;
    for (int i = 0; i < 50; i++) {
        struct stat st;
        assert(fstat(fd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
        int ver = 0;
        assert(ioctl(fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
        struct gp_input_id id;
        memset(&id, 0, sizeof(id));
        assert(ioctl(fd, GP_EVIOCGID, &id) == 0 && id.vendor == GP_VIRTUAL_VENDOR);
        char name[64] = {0};
        long n = ioctl(fd, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(name)), name);
        assert(n > 0 && strcmp(name, "Oronix Virtual Gamepad") == 0);
    }
    return NULL;
}

static void *mt_exec_hammer(void *arg) {
    int fd = *(int *)arg;
    for (;;) {
        int ver = 0;
        (void)ioctl(fd, GP_EVIOCGVERSION, &ver);
    }
    return NULL;
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--uevent-only") == 0) {
        /* Verify virtual idle NETLINK_KOBJECT_UEVENT fallback when kernel denies socket(AF_NETLINK, *, 15) */
        int ufd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, 15 /* NETLINK_KOBJECT_UEVENT */);
        assert(ufd >= 0);
        int fdfl = fcntl(ufd, F_GETFD);
        assert(fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
        int fl = fcntl(ufd, F_GETFL);
        assert(fl >= 0 && (fl & O_NONBLOCK) != 0);

        /* libudev udev_monitor_new_from_netlink() sequence: SO_PASSCRED, SO_ATTACH_FILTER, bind, getsockname */
        int one = 1;
        assert(setsockopt(ufd, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
        struct sock_filter uflt[] = {
            BPF_STMT(BPF_RET | BPF_K, 0xFFFFFFFFU),
        };
        struct sock_fprog upr = { .len = 1, .filter = uflt };
        assert(setsockopt(ufd, SOL_SOCKET, SO_ATTACH_FILTER, &upr, sizeof(upr)) == 0);

        struct sockaddr_nl snl;
        memset(&snl, 0, sizeof(snl));
        snl.nl_family = AF_NETLINK;
        snl.nl_pid = 0;
        snl.nl_groups = 2;
        assert(bind(ufd, (struct sockaddr *)&snl, sizeof(snl)) == 0);

        struct sockaddr_nl gnl;
        memset(&gnl, 0xCC, sizeof(gnl));
        socklen_t gnl_len = sizeof(gnl);
        assert(getsockname(ufd, (struct sockaddr *)&gnl, &gnl_len) == 0);
        assert(gnl_len == sizeof(gnl));
        assert(gnl.nl_family == AF_NETLINK && gnl.nl_pid == (uint32_t)getpid() && gnl.nl_groups == 2);

        /* poll() must sleep cleanly without busy-looping (no POLLIN, no POLLHUP, no POLLERR) */
        struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
        assert(poll(&pfd, 1, 30) == 0 && pfd.revents == 0);

        /* Non-blocking recvmsg returns -EAGAIN */
        char rbuf[64];
        struct iovec riov = { rbuf, sizeof(rbuf) };
        struct msghdr rmsg;
        memset(&rmsg, 0, sizeof(rmsg));
        rmsg.msg_iov = &riov;
        rmsg.msg_iovlen = 1;
        errno = 0;
        assert(recvmsg(ufd, &rmsg, MSG_DONTWAIT) == -1 && (errno == EAGAIN || errno == EWOULDBLOCK));

        /* Identity survives dup() and fork() statelessly */
        int dufd = dup(ufd);
        assert(dufd >= 0);
        gnl_len = sizeof(gnl);
        memset(&gnl, 0, sizeof(gnl));
        assert(getsockname(dufd, (struct sockaddr *)&gnl, &gnl_len) == 0);
        assert(gnl.nl_family == AF_NETLINK && gnl.nl_pid == (uint32_t)getpid() && gnl.nl_groups == 2);
        close(dufd);

        pid_t up = fork();
        if (up == 0) {
            struct sockaddr_nl cnl;
            socklen_t clen = sizeof(cnl);
            memset(&cnl, 0, sizeof(cnl));
            assert(getsockname(ufd, (struct sockaddr *)&cnl, &clen) == 0);
            assert(cnl.nl_family == AF_NETLINK && cnl.nl_pid == (uint32_t)getpid() && cnl.nl_groups == 2);
            _exit(0);
        }
        int wst = 0;
        assert(up > 0 && waitpid(up, &wst, 0) == up && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

        /* Normal NETLINK_ROUTE and AF_UNIX sockets remain unaffected */
        int rnl = socket(AF_NETLINK, SOCK_DGRAM | SOCK_CLOEXEC, NETLINK_ROUTE);
        assert(rnl >= 0);
        close(rnl);
        int us = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        assert(us >= 0);
        close(us);

        close(ufd);
        printf("UEVENT_FALLBACK_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--uevent-denied-no-vinput") == 0) {
        errno = 0;
        assert(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15) == -1 && errno == EACCES);
        printf("UEVENT_DENIED_OK\n");
        return 0;
    }

    if (argc >= 4 && strcmp(argv[1], "--post-exec") == 0) {
        int keep_fd = atoi(argv[2]);
        int closed_fd = atoi(argv[3]);
        struct stat st;
        assert(fstat(keep_fd, &st) == 0 && S_ISCHR(st.st_mode));
        assert(major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
        int ver = 0;
        assert(ioctl(keep_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
        errno = 0;
        assert(fstat(closed_fd, &st) == -1 && errno == EBADF);
        return 0;
    }

    /* 1. stat/lstat/fstat/newfstatat(AT_EMPTY_PATH)/statx S_IFCHR (13, 64), symlink stays S_ISLNK, regular file & socket untouched */
    struct stat st;
    assert(stat("/dev/input/event0", &st) == 0);
    assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64 && st.st_size == 0);
    assert(lstat("/dev/input/event0", &st) == 0);
    assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    struct statx stx;
    assert(statx(AT_FDCWD, "/dev/input/event0", 0, STATX_BASIC_STATS, &stx) == 0);
    assert(S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);

    (void)unlink("/tmp/ev0_symlink");
    assert(symlink("/dev/input/event0", "/tmp/ev0_symlink") == 0);
    assert(lstat("/tmp/ev0_symlink", &st) == 0 && S_ISLNK(st.st_mode));
    assert(stat("/tmp/ev0_symlink", &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);

    assert(stat("/dev/input/regular.txt", &st) == 0 && S_ISREG(st.st_mode));
    int reg_sock = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    assert(reg_sock >= 0);
    assert(fstat(reg_sock, &st) == 0 && S_ISSOCK(st.st_mode));
    close(reg_sock);

    errno = 0;
    assert(open("/dev/input/event9", O_RDONLY) == -1 && errno == ENOENT);

    int fd0 = open("/dev/input/event0", O_RDWR | O_NONBLOCK);
    assert(fd0 >= 0);
    assert(fstat(fd0, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    assert(fstatat(fd0, "", &st, AT_EMPTY_PATH) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    assert(statx(fd0, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx) == 0);
    assert(S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);
    /* Virtual FD must not leak socket identity via getsockname/getpeername/getsockopt or clobber buffers */
    struct sockaddr_un gsn;
    memset(&gsn, 0x5A, sizeof(gsn));
    socklen_t gsn_len = sizeof(gsn);
    errno = 0;
    assert(getsockname(fd0, (struct sockaddr *)&gsn, &gsn_len) == -1 && errno == ENOTSOCK);
    assert(gsn_len == sizeof(gsn));
    for (size_t i = 0; i < sizeof(gsn); i++) assert(((unsigned char *)&gsn)[i] == 0x5A);
    errno = 0;
    assert(getsockname(fd0, NULL, NULL) == -1 && errno == ENOTSOCK);

    struct sockaddr_un gpn;
    memset(&gpn, 0x6B, sizeof(gpn));
    socklen_t gpn_len = sizeof(gpn);
    errno = 0;
    assert(getpeername(fd0, (struct sockaddr *)&gpn, &gpn_len) == -1 && errno == ENOTSOCK);
    assert(gpn_len == sizeof(gpn));
    for (size_t i = 0; i < sizeof(gpn); i++) assert(((unsigned char *)&gpn)[i] == 0x6B);

    int stype = 0x12345678;
    socklen_t stype_len = sizeof(stype);
    errno = 0;
    assert(getsockopt(fd0, SOL_SOCKET, SO_TYPE, &stype, &stype_len) == -1 && errno == ENOTSOCK);
    assert(stype == 0x12345678);
    struct ucred ucr;
    socklen_t ucr_len = sizeof(ucr);
    errno = 0;
    assert(getsockopt(fd0, SOL_SOCKET, SO_PEERCRED, &ucr, &ucr_len) == -1 && errno == ENOTSOCK);

    /* O_CREAT | O_EXCL on existing virtual input device must return -EEXIST */
    errno = 0;
    assert(open("/dev/input/event0", O_RDWR | O_CREAT | O_EXCL, 0600) == -1 && errno == EEXIST);

    /* O_PATH open on virtual input device must still stat as S_IFCHR (13, 64) */
    int opfd = open("/dev/input/event0", O_PATH | O_CLOEXEC);
    assert(opfd >= 0);
    assert(fstat(opfd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    assert(fstatat(opfd, "", &st, AT_EMPTY_PATH) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    assert(statx(opfd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx) == 0 &&
           S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);
    close(opfd);

    /* /sys/dev/char bind must serve virtual 13:64 while falling back to host passthrough for non-gamepad 1:3 (/dev/null) */
    {
        char lnk[256];
        ssize_t ll = readlink("/sys/dev/char/13:64", lnk, sizeof(lnk) - 1);
        assert(ll > 0);
        lnk[ll] = '\0';
        assert(strcmp(lnk, "../../devices/virtual/input/input0/event0") == 0);

        ll = readlink("/sys/dev/char/1:3", lnk, sizeof(lnk) - 1);
        assert(ll > 0);
        lnk[ll] = '\0';
        assert(strstr(lnk, "null") != NULL);
        assert(stat("/sys/dev/char/1:3/uevent", &st) == 0 && S_ISREG(st.st_mode));
    }

    /* 2. read() single 24B event & batch buffer + epoll_pwait wakeup + write(EV_FF) direct delivery */
    int epfd = epoll_create1(EPOLL_CLOEXEC);
    assert(epfd >= 0);
    struct epoll_event eev = { .events = EPOLLIN, .data.fd = fd0 };
    assert(epoll_ctl(epfd, EPOLL_CTL_ADD, fd0, &eev) == 0);
    struct epoll_event out_ev;
    assert(epoll_pwait(epfd, &out_ev, 1, 1000, NULL) == 1 && out_ev.data.fd == fd0);

    struct gp_input_event ev1;
    assert(read(fd0, &ev1, sizeof(ev1)) == (ssize_t)sizeof(ev1));
    assert(ev1.type == GP_EV_KEY && ev1.code == GP_BTN_SOUTH && ev1.value == 1);

    struct gp_input_event batch[8];
    assert(read(fd0, batch, sizeof(batch)) == (ssize_t)(3 * sizeof(struct gp_input_event)));
    assert(batch[0].type == GP_EV_ABS && batch[0].code == GP_ABS_X && batch[0].value == 1234);
    assert(batch[1].type == GP_EV_ABS && batch[1].code == GP_ABS_Y && batch[1].value == -5678);
    assert(batch[2].type == GP_EV_SYN && batch[2].code == GP_SYN_REPORT && batch[2].value == 0);

    struct gp_input_event ff_play = { 0, 0, GP_EV_FF, 3, 1 };
    assert(write(fd0, &ff_play, sizeof(ff_play)) == (ssize_t)sizeof(ff_play));
    assert(epoll_pwait(epfd, &out_ev, 1, 1000, NULL) == 1);
    struct gp_input_event ack;
    assert(read(fd0, &ack, sizeof(ack)) == (ssize_t)sizeof(ack));
    assert(ack.type == GP_EV_KEY && ack.code == GP_BTN_START && ack.value == 1);
    close(epfd);

    /* 3. All evdev ioctls + EVIOCSFF writeback + value args + invalid pointer -EFAULT */
    int ver = 0;
    assert(ioctl(fd0, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    struct gp_input_id id;
    memset(&id, 0, sizeof(id));
    assert(ioctl(fd0, GP_EVIOCGID, &id) == 0);
    assert(id.bustype == GP_BUS_VIRTUAL && id.vendor == GP_VIRTUAL_VENDOR &&
           id.product == GP_VIRTUAL_PRODUCT && id.version == GP_VIRTUAL_VERSION);

    char gname[64] = {0};
    long gnr = ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(gname)), gname);
    assert(gnr == (long)(strlen("Oronix Virtual Gamepad") + 1));
    assert(strcmp(gname, "Oronix Virtual Gamepad") == 0);

    uint8_t evbits[8] = {0};
    long gbr = ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + 0, sizeof(evbits)), evbits);
    assert(gbr == (long)sizeof(evbits));
    assert((evbits[0] & (1U << GP_EV_KEY)) && (evbits[0] & (1U << GP_EV_ABS)));
    uint8_t keybits[96] = {0};
    assert(ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + GP_EV_KEY, sizeof(keybits)), keybits) == (long)sizeof(keybits));
    assert((keybits[GP_BTN_SOUTH / 8] & (1U << (GP_BTN_SOUTH & 7))) != 0);

    struct gp_input_absinfo ai;
    memset(&ai, 0, sizeof(ai));
    assert(ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_X, sizeof(ai)), &ai) == 0);
    assert(ai.minimum == -32768 && ai.maximum == 32767 && ai.flat == 128);

    int neff = 0;
    assert(ioctl(fd0, GP_EVIOCGEFFECTS, &neff) == 0 && neff == GP_MAX_EFFECTS);

    struct gp_ff_effect eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 200;
    eff.u.rumble.strong_magnitude = 0x8000;
    assert(ioctl(fd0, GP_EVIOCSFF, &eff) == 0 && eff.id == 3);
    assert(ioctl(fd0, GP_EVIOCRMFF, (void *)(uintptr_t)3) == 0);
    assert(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)1) == 0);
    assert(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)0) == 0);

    /* Read-only open rejects EVIOCSFF with EACCES */
    int fd0_ro = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    assert(fd0_ro >= 0);
    errno = 0;
    assert(ioctl(fd0_ro, GP_EVIOCSFF, &eff) == -1 && errno == EACCES);
    close(fd0_ro);

    /* Invalid pointer must return -EFAULT without SIGSEGV */
    errno = 0;
    assert(ioctl(fd0, GP_EVIOCGVERSION, NULL) == -1 && errno == EFAULT);
    errno = 0;
    assert(ioctl(fd0, GP_EVIOCGVERSION, (void *)0x1) == -1 && errno == EFAULT);
    errno = 0;
    assert(ioctl(fd0, GP_EVIOCSFF, (void *)0x1) == -1 && errno == EFAULT);

    /* 4. dup / fork / execve (non-O_CLOEXEC) / SCM_RIGHTS + close & FD reuse hygiene */
    int d_fd = dup(fd0);
    assert(d_fd >= 0);
    assert(fstat(d_fd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    ver = 0;
    assert(ioctl(d_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    close(d_fd);
    int reused = open("/etc/os-release", O_RDONLY);
    assert(reused == d_fd);
    assert(fstat(reused, &st) == 0 && S_ISREG(st.st_mode));
    close(reused);

    pid_t fp = fork();
    if (fp == 0) {
        assert(fstat(fd0, &st) == 0 && S_ISCHR(st.st_mode));
        int cver = 0;
        assert(ioctl(fd0, GP_EVIOCGVERSION, &cver) == 0 && cver == (int)GP_EV_VERSION);
        _exit(0);
    }
    int st_w = 0;
    assert(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    /* execve inherits non-O_CLOEXEC fd0, closes O_CLOEXEC fd_ce */
    int fd_ce = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    assert(fd_ce >= 0);
    fp = fork();
    if (fp == 0) {
        char s1[16], s2[16];
        snprintf(s1, sizeof(s1), "%d", fd0);
        snprintf(s2, sizeof(s2), "%d", fd_ce);
        char *ea[] = { "/bin/vinput_guest_test", "--post-exec", s1, s2, NULL };
        execv("/bin/vinput_guest_test", ea);
        _exit(127);
    }
    assert(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);
    close(fd_ce);

    /* SCM_RIGHTS transfer preserves virtual FD identity */
    int spair[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, spair) == 0);
    char dummy = 'A';
    struct iovec siov = { &dummy, 1 };
    union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr smsg = { .msg_iov = &siov, .msg_iovlen = 1, .msg_control = cmsg_u.buf, .msg_controllen = sizeof(cmsg_u.buf) };
    struct cmsghdr *cm = CMSG_FIRSTHDR(&smsg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd0, sizeof(int));
    assert(sendmsg(spair[0], &smsg, 0) == 1);

    char rdummy = 0;
    struct iovec riov = { &rdummy, 1 };
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr rmsg = { .msg_iov = &riov, .msg_iovlen = 1, .msg_control = cmsg_u.buf, .msg_controllen = sizeof(cmsg_u.buf) };
    assert(recvmsg(spair[1], &rmsg, 0) == 1 && rdummy == 'A');
    cm = CMSG_FIRSTHDR(&rmsg);
    assert(cm && cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS);
    int rfd = -1;
    memcpy(&rfd, CMSG_DATA(cm), sizeof(int));
    assert(rfd >= 0);
    assert(fstat(rfd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    ver = 0;
    assert(ioctl(rfd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    close(rfd);
    close(spair[0]);
    close(spair[1]);

    /* 5. g_tcgets2_denied isolation: non-virtual FD 'E' ioctl returns ENOTTY (not EACCES) after TCGETS2 */
    int reg_fd = open("/etc/os-release", O_RDONLY);
    assert(reg_fd >= 0);
    char t2buf[64];
    (void)ioctl(reg_fd, 0x802c542aU /* TCGETS2 */, t2buf);
    errno = 0;
    assert(ioctl(reg_fd, GP_EVIOCGVERSION, &ver) == -1 && errno == ENOTTY);
    close(reg_fd);

    /* 6. Hotplug inotify IN_CREATE / IN_DELETE + post-disconnect ioctl -> ENODEV while fstat stays S_IFCHR */
    int ifd = inotify_init1(IN_CLOEXEC);
    assert(ifd >= 0);
    assert(inotify_add_watch(ifd, "/dev/input", IN_CREATE | IN_DELETE) >= 0);
    assert(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)99) == 0);
    char ibuf[512];
    ssize_t in = read(ifd, ibuf, sizeof(ibuf));
    assert(in >= (ssize_t)sizeof(struct inotify_event));
    struct inotify_event *ie = (struct inotify_event *)ibuf;
    assert((ie->mask & IN_CREATE) && strcmp(ie->name, "event3") == 0);
    assert(stat("/dev/input/event3", &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 67);

    assert(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)98) == 0);
    in = read(ifd, ibuf, sizeof(ibuf));
    assert(in >= (ssize_t)sizeof(struct inotify_event));
    ie = (struct inotify_event *)ibuf;
    assert((ie->mask & IN_DELETE) && strcmp(ie->name, "event3") == 0);
    errno = 0;
    assert(stat("/dev/input/event3", &st) == -1 && errno == ENOENT);
    close(ifd);

    int fd1 = open("/dev/input/event1", O_RDWR | O_NONBLOCK);
    assert(fd1 >= 0);
    assert(ioctl(fd1, GP_EVIOCGVERSION, &ver) == 0);
    assert(ioctl(fd1, GP_EVIOCREVOKE, (void *)(uintptr_t)0) == 0);
    errno = 0;
    assert(ioctl(fd1, GP_EVIOCGVERSION, &ver) == -1 && errno == ENODEV);
    assert(fstat(fd1, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 65);
    close(fd1);

    /* 7. 32 KiB sigaltstack + multi-thread concurrent ioctl + multithreaded execve + hung-server timeout (~500ms) */
    void *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(astk != MAP_FAILED);
    stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
    assert(sigaltstack(&nss, NULL) == 0);
    g_alt_fd = fd0;
    g_alt_ok = 0;
    struct sigaction asa, aold;
    memset(&asa, 0, sizeof(asa));
    asa.sa_handler = altstack_usr1_fn;
    asa.sa_flags = SA_ONSTACK;
    assert(sigaction(SIGUSR1, &asa, &aold) == 0);
    assert(raise(SIGUSR1) == 0 && g_alt_ok == 1);
    assert(sigaction(SIGUSR1, &aold, NULL) == 0);
    stack_t dss = { .ss_flags = SS_DISABLE };
    assert(sigaltstack(&dss, NULL) == 0);
    assert(munmap(astk, 32768) == 0);

    pthread_t th[8];
    for (int i = 0; i < 8; i++) assert(pthread_create(&th[i], NULL, mt_ioctl_worker, &fd0) == 0);
    for (int i = 0; i < 8; i++) assert(pthread_join(th[i], NULL) == 0);

    /* Multithreaded execve while worker threads hammer vinput ioctl */
    int fd_ce2 = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    assert(fd_ce2 >= 0);
    fp = fork();
    if (fp == 0) {
        pthread_t hth[4];
        for (int i = 0; i < 4; i++) assert(pthread_create(&hth[i], NULL, mt_exec_hammer, &fd0) == 0);
        char s1[16], s2[16];
        snprintf(s1, sizeof(s1), "%d", fd0);
        snprintf(s2, sizeof(s2), "%d", fd_ce2);
        char *ea[] = { "/bin/vinput_guest_test", "--post-exec", s1, s2, NULL };
        execv("/bin/vinput_guest_test", ea);
        _exit(127);
    }
    assert(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);
    close(fd_ce2);

    /* Hung-server timeout returns error within ~500ms */
    int fd2 = open("/dev/input/event2", O_RDONLY | O_NONBLOCK);
    assert(fd2 >= 0);
    int64_t t0 = now_ms();
    errno = 0;
    int hr = ioctl(fd2, GP_EVIOCGVERSION, &ver);
    int64_t dt = now_ms() - t0;
    assert(hr == -1 && (errno == ETIMEDOUT || errno == ENODEV));
    assert(dt >= 400 && dt < 1500);
    close(fd2);

    /* 8. Nested guest seccomp filter blocking socket/connect/sendmsg/recvmsg still permits virtual openat/ioctl */
    fp = fork();
    if (fp == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 3, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_connect, 2, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sendmsg, 1, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_recvmsg, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr = { .len = sizeof(flt) / sizeof(flt[0]), .filter = flt };
        assert(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
        errno = 0;
        assert(socket(AF_UNIX, SOCK_STREAM, 0) == -1 && errno == EPERM);
        int sfd = open("/dev/input/event0", O_RDWR | O_NONBLOCK);
        assert(sfd >= 0);
        int sver = 0;
        assert(ioctl(sfd, GP_EVIOCGVERSION, &sver) == 0 && sver == (int)GP_EV_VERSION);
        assert(fstat(sfd, &st) == 0 && S_ISCHR(st.st_mode));
        close(sfd);
        _exit(0);
    }
    assert(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    close(fd0);
    printf("VINPUT_ALL_OK\n");
    return 0;
}
EOF
"$CC" -O2 -Wall -Wextra -Iapp/jni -Wl,--dynamic-linker="$GUEST_LD" -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib \
    "$ROOT/tmp/vinput_guest_test.c" -o "$ROOT/usr/bin/vinput_guest_test"

cat > "$ROOT/tmp/uevent_eacces_wrap.c" <<'EOF'
#define _GNU_SOURCE
#include <errno.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) { perror("no_new_privs"); return 3; }
    struct sock_filter flt[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 0, 5),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_NETLINK, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 15 /* NETLINK_KOBJECT_UEVENT */, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
    if (syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) != 0) { perror("seccomp"); return 4; }
    execv(argv[1], &argv[1]);
    perror("execv");
    return 127;
}
EOF
"$CC" -O2 -Wall -Wextra "$ROOT/tmp/uevent_eacces_wrap.c" -o "$ROOT/tmp/uevent_eacces_wrap"

run_vinput_suite() {
    local mode="$1"
    shift
    rm -rf "$VINPUT_DIR"
    mkdir -p "$VINPUT_DIR/dev" "$VINPUT_DIR/sys-dev-char"
    ln -s "../../devices/virtual/input/input0/event0" "$VINPUT_DIR/sys-dev-char/13:64"
    "$ROOT/tmp/vinput_mock_srv" "$VINPUT_DIR" &
    VINPUT_SRV_PID=$!
    for _ in $(seq 1 100); do
        [ -f "$VINPUT_DIR/ready" ] && break
        sleep 0.01
    done
    [ -f "$VINPUT_DIR/ready" ] || { echo "FAIL: vinput mock server did not become ready ($mode)"; exit 1; }
    local vout uout
    vout="$(./lkernel "$@" -b "$VINPUT_DIR/dev:/dev/input" -b "$VINPUT_DIR/sys-dev-char:/sys/dev/char" "$ROOT" /bin/vinput_guest_test)"
    uout="$("$ROOT/tmp/uevent_eacces_wrap" ./lkernel "$@" -b "$VINPUT_DIR/dev:/dev/input" "$ROOT" /bin/vinput_guest_test --uevent-only)"
    kill "$VINPUT_SRV_PID" 2>/dev/null || true
    wait "$VINPUT_SRV_PID" 2>/dev/null || true
    VINPUT_SRV_PID=""
    [ "$vout" = "VINPUT_ALL_OK" ] || { echo "FAIL (vinput $mode): got '$vout'"; exit 1; }
    [ "$uout" = "UEVENT_FALLBACK_OK" ] || { echo "FAIL (uevent $mode): got '$uout'"; exit 1; }
}

run_vinput_suite "fake-root"
run_vinput_suite "no-fake-root" --no-fake-root
assert_args "UEVENT_DENIED_OK" "$("$ROOT/tmp/uevent_eacces_wrap" ./lkernel "$ROOT" /bin/vinput_guest_test --uevent-denied-no-vinput)" "uevent stays EACCES when vinput disabled"
assert_args "UEVENT_DENIED_OK" "$("$ROOT/tmp/uevent_eacces_wrap" ./lkernel -b "$BIND_HOST:/dev/input" "$ROOT" /bin/vinput_guest_test --uevent-denied-no-vinput)" "non-/dev bind without ctl does not falsely enable vinput"
echo "TEST_SUITE_OK ($OUT, $BOUT, $POUT, VINPUT_OK, UEVENT_OK)"
