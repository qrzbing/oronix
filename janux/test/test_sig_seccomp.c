#define _GNU_SOURCE
#include "harness.h"

#include <linux/filter.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <ucontext.h>

#ifndef PTRACE_SEIZE
#define PTRACE_SEIZE 0x4206
#endif
#ifndef CLONE_UNTRACED
#define CLONE_UNTRACED 0x00800000
#endif

static volatile sig_atomic_t g_got_sigsys;
static volatile int g_last_si_code;
static volatile int g_last_si_errno;
static volatile int g_last_si_syscall;
static char g_last_trap_path[128];
static volatile sig_atomic_t g_sigsuspend_ok;
static void *g_protectdb_page;
static volatile sig_atomic_t g_protectdb_faults;

static void *sleep_worker(void *arg) {
    (void)arg;
    for (;;) pause();
    return NULL;
}

static void *exec_from_worker(void *arg) {
    (void)arg;
    char *def[] = { "/bin/test_sig_seccomp", "--child", NULL };
    execv("/bin/test_sig_seccomp", def);
    _exit(127);
}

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
    TEST_ASSERT(sig == SIGSYS && info != NULL && uctx != NULL);
    g_got_sigsys++;
    g_last_si_code = info->si_code;
    g_last_si_errno = info->si_errno;
    g_last_si_syscall = info->si_syscall;
    /* Exercise re-entrant janux-trapped syscall inside guest SIGSYS (Chromium Trap::SigSys pattern) */
    sigset_t m;
    sigemptyset(&m);
    sigaddset(&m, SIGBUS);
    TEST_ASSERT(syscall(SYS_rt_sigprocmask, SIG_BLOCK, &m, NULL, 8) == 0);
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
            const char *src = openat_path ? openat_path : "";
            size_t len = strnlen(src, sizeof(g_last_trap_path) - 1);
            memcpy(g_last_trap_path, src, len);
            g_last_trap_path[len] = '\0';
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

static int run_vinput_bpf_bypass(void) {
    /* When vinput is disabled, BPF must NOT trap 'E'/'H' ioctls or NETLINK_KOBJECT_UEVENT sockets.
     * Install a 32 KiB sigaltstack filled with sentinel 0xAA: any SIGSYS trap writes a signal frame
     * into it, while SECCOMP_RET_ALLOW leaves every byte intact. */
    int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(reg_fd >= 0);
    unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(astk != MAP_FAILED);
    stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
    TEST_ASSERT(sigaltstack(&nss, NULL) == 0);

    memset(astk, 0xAA, 32768);
    int ver = 0;
    unsigned char dma_req[24] = {0};
    TEST_ASSERT_ERRNO(syscall(SYS_ioctl, reg_fd, 0x80044501U /* EVIOCGVERSION ('E') */, &ver), ENOTTY);
    TEST_ASSERT_ERRNO(syscall(SYS_ioctl, reg_fd, 0x80044801U /* HIDIOCGRDESCSIZE ('H') */, &ver), ENOTTY);
    TEST_ASSERT_ERRNO(syscall(SYS_ioctl, reg_fd, 0xc0184800U /* DMA_HEAP_IOCTL_ALLOC ('H' nr=0) */, dma_req), ENOTTY);
    long ufd = syscall(SYS_socket, AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15 /* NETLINK_KOBJECT_UEVENT */);
    if (ufd >= 0) (void)syscall(SYS_close, ufd);

    size_t touched = 0;
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched == 0);

    /* Positive control: a genuinely trapped syscall MUST write a SIGSYS frame onto astk */
    TEST_ASSERT(syscall(SYS_faccessat, AT_FDCWD, "/etc/os-release", F_OK) == 0);
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched > 0);

    stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
    TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
    TEST_ASSERT(munmap(astk, 32768) == 0);
    close(reg_fd);
    printf("VINPUT_BPF_BYPASS_OK\n");
    return 0;
}

struct breakpad_ctx {
    volatile int ready;
    volatile int stop;
    volatile pid_t main_tid;
    volatile pid_t worker_tid;
};

static void *breakpad_sigprocmask_worker(void *arg) {
    struct breakpad_ctx *ctx = (struct breakpad_ctx *)arg;
    __atomic_store_n(&ctx->worker_tid, (pid_t)syscall(SYS_gettid), __ATOMIC_RELEASE);
    __atomic_store_n(&ctx->ready, 1, __ATOMIC_RELEASE);
    sigset_t oldset;
    while (!__atomic_load_n(&ctx->stop, __ATOMIC_ACQUIRE)) {
        (void)syscall(SYS_rt_sigprocmask, SIG_BLOCK, NULL, &oldset, 8);
    }
    return NULL;
}

static int breakpad_dumper_child(void *arg) {
    struct breakpad_ctx *ctx = (struct breakpad_ctx *)arg;
    errno = 0;
    if (syscall(SYS_ptrace, PTRACE_ATTACH, (long)ctx->main_tid, 0, 0) != -1 || errno != EPERM) {
        _exit(31);
    }
    errno = 0;
    if (syscall(SYS_ptrace, PTRACE_ATTACH, (long)ctx->worker_tid, 0, 0) != -1 || errno != EPERM) {
        _exit(32);
    }
    errno = 0;
    if (syscall(SYS_ptrace, PTRACE_SEIZE, (long)ctx->worker_tid, 0, 0) != -1 || errno != EPERM) {
        _exit(33);
    }
    _exit(0);
}

static void verify_ptrace_attach_allowed(void) {
    /* Non-existent PID: janux forwarding to host kernel yields ESRCH (not janux's default EPERM). */
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), ESRCH);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), ESRCH);

    /* Real PTRACE_ATTACH + PTRACE_DETACH on our own child process (permitted under Yama scope 0/1). */
    int pfd[2];
    TEST_ASSERT(pipe(pfd) == 0);
    pid_t ch = fork();
    if (ch == 0) {
        close(pfd[1]);
        char c = 0;
        if (read(pfd[0], &c, 1) < 0) {}
        close(pfd[0]);
        _exit(0);
    }
    TEST_ASSERT(ch > 0);
    close(pfd[0]);
    long pr = syscall(SYS_ptrace, PTRACE_ATTACH, (long)ch, 0, 0);
    if (pr == 0) {
        int st = 0;
        /* Properly consume the SIGSTOP queued by PTRACE_ATTACH (forwarding any prior SIGSYS stop
         * just like gdb/strace do when ORONIX_ALLOW_PTRACE_ATTACH=1 is enabled). */
        for (;;) {
            TEST_ASSERT(waitpid(ch, &st, __WALL) == ch && WIFSTOPPED(st));
            int sig = WSTOPSIG(st);
            if (sig == SIGSTOP) break;
            TEST_ASSERT(syscall(SYS_ptrace, PTRACE_CONT, (long)ch, 0, (long)sig) == 0);
        }
        TEST_ASSERT(syscall(SYS_ptrace, PTRACE_DETACH, (long)ch, 0, 0) == 0);
    } else {
        /* If host container blocks ptrace globally (e.g. CAP_SYS_PTRACE/seccomp), ESRCH test above still proved passthrough. */
        TEST_ASSERT(errno == EPERM);
    }
    close(pfd[1]);
    int st = 0;
    TEST_ASSERT(waitpid(ch, &st, 0) == ch && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static int run_ptrace_allow_mode(int is_dynamic) {
    verify_ptrace_attach_allowed();
    if (is_dynamic) {
        /* Verify failed execve does NOT clear g_allow_ptrace_attach */
        char *bad[] = { "/nonexistent-ptrace-bin", NULL };
        TEST_ASSERT_ERRNO(execv("/nonexistent-ptrace-bin", bad), ENOENT);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), ESRCH);

        /* execve without ORONIX_ALLOW_PTRACE_ATTACH=1 must reset guard back to default EPERM */
        TEST_ASSERT(unsetenv("ORONIX_ALLOW_PTRACE_ATTACH") == 0);
        char *ea[] = { "/bin/test_sig_seccomp", "--ptrace-denied-after-unset", NULL };
        execv("/bin/test_sig_seccomp", ea);
        _exit(127);
    }
    printf("PTRACE_ALLOW_OK\n");
    return 0;
}

static void run_breakpad_ptrace_tests(void) {
    /* 1. Default: PTRACE_ATTACH and PTRACE_SEIZE return -EPERM; 64-bit spoofed upper bits forward to kernel (never -EPERM) */
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, (long)getpid(), 0, 0), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, (long)getpid(), 0, 0), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, (long)(0x100000000ULL | (unsigned long)PTRACE_ATTACH), 99999999L, 0, 0), ESRCH);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, (long)(0x100000000ULL | (unsigned long)PTRACE_SEIZE), 99999999L, 0, 0), ESRCH);

    /* 1b. Pre-commit failed execve with ORONIX_ALLOW_PTRACE_ATTACH=1 must NOT enable attach in caller */
    {
        char *bad_argv[] = { "/nonexistent-ptrace-enable", NULL };
        char *bad_envp[] = { "ORONIX_ALLOW_PTRACE_ATTACH=1", NULL };
        TEST_ASSERT_ERRNO(execve("/nonexistent-ptrace-enable", bad_argv, bad_envp), ENOENT);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), EPERM);
    }

    /* 2. Exact Breakpad crashhandler.so pattern: clone(CLONE_FS|CLONE_FILES|CLONE_UNTRACED)
     * attempting PTRACE_ATTACH while parent thread hammers trapped rt_sigprocmask -> zero freeze. */
    void *cstk = mmap(NULL, 65536, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(cstk != MAP_FAILED);
    struct breakpad_ctx bctx;
    memset(&bctx, 0, sizeof(bctx));
    bctx.main_tid = (pid_t)syscall(SYS_gettid);
    pthread_t bth;
    TEST_ASSERT(pthread_create(&bth, NULL, breakpad_sigprocmask_worker, &bctx) == 0);
    while (!__atomic_load_n(&bctx.ready, __ATOMIC_ACQUIRE)) sched_yield();

    for (int round = 0; round < 5; round++) {
        pid_t dp = clone(breakpad_dumper_child, (char *)cstk + 65536,
                         CLONE_FS | CLONE_FILES | CLONE_UNTRACED | SIGCHLD, &bctx);
        TEST_ASSERT(dp > 0);
        int dst = 0;
        TEST_ASSERT(waitpid(dp, &dst, __WALL) == dp && WIFEXITED(dst) && WEXITSTATUS(dst) == 0);
    }
    __atomic_store_n(&bctx.stop, 1, __ATOMIC_RELEASE);
    TEST_ASSERT(pthread_join(bth, NULL) == 0);
    TEST_ASSERT(munmap(cstk, 65536) == 0);

    /* 3. PTRACE_TRACEME still works AND triggers 0 SIGSYS traps (0xAA sigaltstack canary),
     * while PTRACE_ATTACH/SEIZE DO trap (positive control). */
    pid_t tp = fork();
    if (tp == 0) {
        unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(astk != MAP_FAILED);
        stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
        TEST_ASSERT(sigaltstack(&nss, NULL) == 0);

        /* Positive control (untraced): PTRACE_ATTACH and PTRACE_SEIZE MUST trap via SIGSYS -> EPERM */
        memset(astk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), EPERM);
        size_t touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (astk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        memset(astk, 0xAA, 32768);
        touched = 0;
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), EPERM);
        for (size_t i = 0; i < 32768; i++) {
            if (astk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        /* Negative control: PTRACE_TRACEME and PTRACE_PEEKDATA must NOT trap (0 bytes touched) */
        memset(astk, 0xAA, 32768);
        TEST_ASSERT(syscall(SYS_ptrace, PTRACE_TRACEME, 0, 0, 0) == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_PEEKDATA, -1L, 0, 0), ESRCH);

        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (astk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched == 0);

        /* Hand control to parent tracer via SIGSTOP; parent resumes with PTRACE_CONT */
        TEST_ASSERT(raise(SIGSTOP) == 0);
        _exit(77);
    }
    TEST_ASSERT(tp > 0);
    int tst = 0;
    TEST_ASSERT(waitpid(tp, &tst, 0) == tp && WIFSTOPPED(tst) && WSTOPSIG(tst) == SIGSTOP);
    /* 64-bit spoofed upper bits on a live stopped tracee reach arch_ptrace() and return -EIO (never -EPERM) */
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, (long)(0x100000000ULL | (unsigned long)PTRACE_ATTACH), (long)tp, 0, 0), EIO);
    TEST_ASSERT_ERRNO(syscall(SYS_ptrace, (long)(0x100000000ULL | (unsigned long)PTRACE_SEIZE), (long)tp, 0, 0), EIO);
    TEST_ASSERT(syscall(SYS_ptrace, PTRACE_CONT, (long)tp, 0, 0) == 0);
    TEST_ASSERT(waitpid(tp, &tst, 0) == tp && WIFEXITED(tst) && WEXITSTATUS(tst) == 77);

    /* 4. Dynamic opt-in via ORONIX_ALLOW_PTRACE_ATTACH=1 across execve, then reset on unset */
    pid_t dp = fork();
    if (dp == 0) {
        TEST_ASSERT(setenv("ORONIX_ALLOW_PTRACE_ATTACH", "1", 1) == 0);
        char *ea[] = { "/bin/test_sig_seccomp", "--ptrace-allow-dynamic", NULL };
        execv("/bin/test_sig_seccomp", ea);
        _exit(127);
    }
    int dst = 0;
    TEST_ASSERT(dp > 0 && waitpid(dp, &dst, 0) == dp && WIFEXITED(dst) && WEXITSTATUS(dst) == 0);
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--vinput-bpf-bypass") == 0) {
        return run_vinput_bpf_bypass();
    }
    if (argc >= 2 && strcmp(argv[1], "--ptrace-allow") == 0) {
        return run_ptrace_allow_mode(0);
    }
    if (argc >= 2 && strcmp(argv[1], "--ptrace-allow-dynamic") == 0) {
        return run_ptrace_allow_mode(1);
    }
    if (argc >= 2 && strcmp(argv[1], "--ptrace-denied-after-unset") == 0) {
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_ATTACH, 99999999L, 0, 0), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_ptrace, PTRACE_SEIZE, 99999999L, 0, 0), EPERM);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--child") == 0) {
        char exe[256] = {0};
        ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
        TEST_ASSERT(n > 0 && strcmp(exe, "/usr/bin/test_sig_seccomp") == 0);
        return 42;
    }

    if (argc >= 2 && strcmp(argv[1], "--post-exec-seccomp") == 0) {
        struct sigaction cur;
        TEST_ASSERT(sigaction(SIGSYS, NULL, &cur) == 0 && cur.sa_handler == SIG_DFL);
        TEST_ASSERT_ERRNO(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/should_fail", 0755), EACCES);
        TEST_ASSERT_ERRNO(syscall(SYS_fchmod, -1, 0600), EPERM);
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--vma-count") == 0) {
        int vc = count_vmas();
        TEST_ASSERT(vc < 100);
        char comm[32], cmd[4096];
        read_proc_comm("/proc/self/comm", comm, sizeof(comm));
        /* Linux TASK_COMM_LEN truncates 16-char basename "test_sig_seccomp" to 15 chars */
        TEST_ASSERT(strcmp(comm, "test_sig_seccom") == 0);
        ssize_t cn = read_proc_cmdline("/proc/self/cmdline", cmd, sizeof(cmd));
        const char *want[] = { "/bin/test_sig_seccomp", "--vma-count" };
        assert_cmdline_exact(cmd, cn, want, 2);
        return 0;
    }

    /* 1. rt_sigprocmask persists across SIGSYS/rt_sigreturn, while never blocking SIGSYS */
    sigset_t sset, sold;
    sigemptyset(&sset);
    sigaddset(&sset, SIGTTOU);
    sigaddset(&sset, SIGSYS);
    TEST_ASSERT(sigprocmask(SIG_BLOCK, &sset, NULL) == 0);
    sigemptyset(&sold);
    TEST_ASSERT(sigprocmask(SIG_BLOCK, NULL, &sold) == 0);
    TEST_ASSERT(sigismember(&sold, SIGTTOU) == 1);
    TEST_ASSERT(sigismember(&sold, SIGSYS) == 0);
    TEST_ASSERT(sigprocmask(SIG_UNBLOCK, &sset, NULL) == 0);
    TEST_ASSERT(sigprocmask(SIG_BLOCK, NULL, &sold) == 0);
    TEST_ASSERT(sigismember(&sold, SIGTTOU) == 0);

    /* 2. Guest undersized sigaltstack (<32 KiB) is ignored (Nix safety), >=32 KiB persists via uc_stack (Go) */
    void *fake_stk = mmap(NULL, 16384, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(fake_stk != MAP_FAILED);
    stack_t nss = { .ss_sp = fake_stk, .ss_flags = 0, .ss_size = 16384 }, oss = {0};
    TEST_ASSERT(sigaltstack(&nss, &oss) == 0 && (oss.ss_flags & SS_DISABLE));
    TEST_ASSERT(munmap(fake_stk, 16384) == 0);
    TEST_ASSERT(access("/etc/os-release", F_OK) == 0);

    void *big_stk = mmap(NULL, 32768, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(big_stk != MAP_FAILED);
    stack_t bss = { .ss_sp = big_stk, .ss_flags = 0, .ss_size = 32768 };
    TEST_ASSERT(sigaltstack(&bss, NULL) == 0);
    TEST_ASSERT(sigaltstack(NULL, &oss) == 0 && oss.ss_sp == big_stk &&
                oss.ss_size == 32768 && !(oss.ss_flags & SS_DISABLE));
    stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
    TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
    TEST_ASSERT(munmap(big_stk, 32768) == 0);

    /* 3. Multithreaded execve() without fork() (main thread & worker thread) */
    for (int iter = 0; iter < 5; iter++) {
        for (int mode = 0; mode < 2; mode++) {
            pid_t mp = fork();
            if (mp == 0) {
                pthread_t sl[6];
                for (int i = 0; i < 6; i++) {
                    TEST_ASSERT(pthread_create(&sl[i], NULL, sleep_worker, NULL) == 0);
                }
                if (mode == 0) {
                    char *a[] = { "/bin/test_sig_seccomp", "--child", NULL };
                    execv("/bin/test_sig_seccomp", a);
                    _exit(127);
                } else {
                    pthread_t ew;
                    TEST_ASSERT(pthread_create(&ew, NULL, exec_from_worker, NULL) == 0);
                    for (;;) pause();
                }
            }
            int mst = 0;
            TEST_ASSERT(mp > 0 && waitpid(mp, &mst, 0) == mp &&
                        WIFEXITED(mst) && WEXITSTATUS(mst) == 42);
        }
    }

    /* 4. Guest SIGSYS forwarding, nested seccomp wrapping + dry-run, execve survival, >512 VMAs */
    (void)unlink("/tmp/sig_abs_link");
    TEST_ASSERT(symlink("/etc/os-release", "/tmp/sig_abs_link") == 0);

    TEST_ASSERT_ERRNO(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, NULL), EFAULT);
    TEST_ASSERT_ERRNO(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, NULL), EFAULT);
    struct sock_filter big[4096];
    memset(big, 0, sizeof(big));
    struct sock_fprog bigp = { .len = 4096, .filter = big };
    TEST_ASSERT_ERRNO(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &bigp), EINVAL);

    /* sigaction(SIGSYS) save/query, non-seccomp raise(SIGSYS), SA_RESETHAND */
    struct sigaction sa, old;
    memset(&sa, 0, sizeof(sa));
    memset(&old, 0, sizeof(old));
    sa.sa_sigaction = guest_sigsys_fn;
    sa.sa_flags = SA_SIGINFO | SA_NODEFER;
    TEST_ASSERT(sigaction(SIGSYS, &sa, &old) == 0 && old.sa_handler == SIG_DFL &&
                !(old.sa_flags & SA_SIGINFO));
    g_got_sigsys = 0;
    TEST_ASSERT(raise(SIGSYS) == 0 && g_got_sigsys == 1 && g_last_si_code != 1);
    TEST_ASSERT(access("/etc/os-release", F_OK) == 0);
    sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
    TEST_ASSERT(sigaction(SIGSYS, &sa, &old) == 0 && old.sa_sigaction == guest_sigsys_fn);
    TEST_ASSERT(raise(SIGSYS) == 0 && g_got_sigsys == 2);
    TEST_ASSERT(sigaction(SIGSYS, NULL, &old) == 0 && old.sa_handler == SIG_DFL);

    /* ERRNO on janux-trapped (openat, getcwd, readlinkat) and untrapped (fchmod); host helpers still run */
    int st = 0;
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
        struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0), EACCES);
        TEST_ASSERT_ERRNO(syscall(SYS_openat, AT_FDCWD, "/nonexistent-xyz", O_RDONLY, 0), EACCES);
        TEST_ASSERT_ERRNO(syscall(SYS_fchmod, -1, 0600), EPERM);
        char gb[64];
        TEST_ASSERT_ERRNO(syscall(SYS_getcwd, gb, sizeof(gb)), EPERM);
        /* access() on symlink triggers janux internal readlinkat() — must succeed via PC-allow prefix */
        TEST_ASSERT(access("/tmp/sig_abs_link", F_OK) == 0);
        /* Second layer via prctl(PR_SET_SECCOMP) with looser ALLOW must not weaken earlier EPERM */
        struct sock_filter flt2[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_statfs, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr2 = { .len = (unsigned short)(sizeof(flt2) / sizeof(flt2[0])), .filter = flt2 };
        TEST_ASSERT(prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &pr2) == 0);
        struct statfs sfs;
        TEST_ASSERT_ERRNO(syscall(SYS_statfs, "/", &sfs), EPERM);
        TEST_ASSERT_ERRNO(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0), EACCES);
        _exit(0);
    }
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* TRAP forwarding: tagged (7), zero-tagged (0), 0xFFFF collision, newest-wins stacking, original path */
    p = fork();
    if (p == 0) {
        memset(&sa, 0, sizeof(sa));
        sa.sa_sigaction = guest_sigsys_fn;
        sa.sa_flags = SA_SIGINFO | SA_NODEFER;
        TEST_ASSERT(sigaction(SIGSYS, &sa, NULL) == 0);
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
        struct sock_fprog pr1 = { .len = (unsigned short)(sizeof(flt1) / sizeof(flt1[0])), .filter = flt1 };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr1) == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/x", 0755), 102);

        struct sock_filter flt2[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 0xFFFF),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr2 = { .len = (unsigned short)(sizeof(flt2) / sizeof(flt2[0])), .filter = flt2 };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr2) == 0);

        g_last_trap_path[0] = '\0';
        TEST_ASSERT(syscall(SYS_openat, AT_FDCWD, "/etc/os-release", O_RDONLY, 0) == 1234);
        TEST_ASSERT(g_last_si_errno == 7 && strcmp(g_last_trap_path, "/etc/os-release") == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_unlinkat, AT_FDCWD, "/tmp/nope", 0), EACCES);
        TEST_ASSERT(g_last_si_errno == 0);
        /* 0xFFFF matches JANUX_TRAP_DATA; dry-run must still hand it to guest handler */
        TEST_ASSERT_ERRNO(syscall(SYS_mkdirat, AT_FDCWD, "/tmp/x", 0755), 355);
        TEST_ASSERT(g_last_si_errno == 0xFFFF);
        /* SIGBUS blocked inside guest_sigsys_fn must be unblocked after rt_sigreturn */
        sigset_t cm;
        TEST_ASSERT(sigprocmask(SIG_BLOCK, NULL, &cm) == 0 && sigismember(&cm, SIGBUS) == 0);
        _exit(0);
    }
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* Unhandled SECCOMP_RET_TRAP (SIG_DFL and SIG_IGN) must kill with SIGSYS */
    for (int ign = 0; ign < 2; ign++) {
        p = fork();
        if (p == 0) {
            memset(&sa, 0, sizeof(sa));
            sa.sa_handler = ign ? SIG_IGN : SIG_DFL;
            TEST_ASSERT(sigaction(SIGSYS, &sa, NULL) == 0);
            struct sock_filter flt[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 9),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
            TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
            (void)syscall(SYS_mkdirat, AT_FDCWD, "/tmp/die", 0755);
            _exit(99);
        }
        TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFSIGNALED(st) && WTERMSIG(st) == SIGSYS);
    }

    /* Guest BPF survives execve() while custom SIGSYS handler resets to SIG_DFL */
    p = fork();
    if (p == 0) {
        memset(&sa, 0, sizeof(sa));
        sa.sa_sigaction = guest_sigsys_fn;
        sa.sa_flags = SA_SIGINFO;
        TEST_ASSERT(sigaction(SIGSYS, &sa, NULL) == 0);
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_mkdirat, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fchmod, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
        char *ea[] = { "/bin/test_sig_seccomp", "--post-exec-seccomp", NULL };
        execv("/bin/test_sig_seccomp", ea);
        _exit(127);
    }
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* unmap_guest_memory() handles >512 VMAs across execve() */
    p = fork();
    if (p == 0) {
        for (int i = 0; i < 600; i++) {
            void *m = mmap(NULL, 4096, (i & 1) ? PROT_READ : (PROT_READ | PROT_WRITE),
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            TEST_ASSERT(m != MAP_FAILED);
        }
        TEST_ASSERT(count_vmas() > 600);
        char *ea[] = { "/bin/test_sig_seccomp", "--vma-count", NULL };
        execv("/bin/test_sig_seccomp", ea);
        _exit(127);
    }
    TEST_ASSERT(p > 0 && waitpid(p, &st, 0) == p && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 5. PR_SET_SYSCALL_USER_DISPATCH (59) rejected directly in BPF with -EINVAL */
    TEST_ASSERT_ERRNO(prctl(PR_SET_SYSCALL_USER_DISPATCH, 1, 0, 0, 0), EINVAL);
    TEST_ASSERT_ERRNO(prctl(PR_SET_SYSCALL_USER_DISPATCH, 0, 0, 0, 0), EINVAL);

    /* 6. Box64 protectDB / Wine PAGE_GUARD: SIGSEGV inside SIGSYS runs guest handler */
    {
        void *pg = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(pg != MAP_FAILED);
        strcpy((char *)pg, "/etc/os-release");
        g_protectdb_page = pg;
        g_protectdb_faults = 0;
        struct sigaction segv_sa, segv_old;
        memset(&segv_sa, 0, sizeof(segv_sa));
        segv_sa.sa_sigaction = protectdb_segv_fn;
        segv_sa.sa_flags = SA_SIGINFO;
        TEST_ASSERT(sigaction(SIGSEGV, &segv_sa, &segv_old) == 0);
        TEST_ASSERT(mprotect(pg, 4096, PROT_NONE) == 0);
        TEST_ASSERT(access((const char *)pg, F_OK) == 0);
        TEST_ASSERT(g_protectdb_faults == 1);
        TEST_ASSERT(sigaction(SIGSEGV, &segv_old, NULL) == 0);
        g_protectdb_page = NULL;
        TEST_ASSERT(munmap(pg, 4096) == 0);
    }

    /* 7. rt_sigsuspend with sigfillset + signal handler issuing trapped stat/openat */
    {
        struct sigaction u1_sa, u1_old;
        memset(&u1_sa, 0, sizeof(u1_sa));
        u1_sa.sa_handler = sigsuspend_usr1_fn;
        sigfillset(&u1_sa.sa_mask);
        TEST_ASSERT(sigaction(SIGUSR1, &u1_sa, &u1_old) == 0);
        sigset_t blk, prev_blk;
        sigemptyset(&blk);
        sigaddset(&blk, SIGUSR1);
        TEST_ASSERT(sigprocmask(SIG_BLOCK, &blk, &prev_blk) == 0);
        g_sigsuspend_ok = 0;
        pid_t parent_pid = getpid();
        pid_t sp = fork();
        if (sp == 0) {
            struct timespec sl = { 0, 20000000L };
            nanosleep(&sl, NULL);
            TEST_ASSERT(kill(parent_pid, SIGUSR1) == 0);
            _exit(0);
        }
        TEST_ASSERT(sp > 0);
        sigset_t sus_mask;
        sigfillset(&sus_mask);
        sigdelset(&sus_mask, SIGUSR1);
        TEST_ASSERT_ERRNO(sigsuspend(&sus_mask), EINTR);
        TEST_ASSERT(g_sigsuspend_ok == 1);
        TEST_ASSERT(waitpid(sp, &st, 0) == sp && WIFEXITED(st) && WEXITSTATUS(st) == 0);
        TEST_ASSERT(sigprocmask(SIG_SETMASK, &prev_blk, NULL) == 0);
        TEST_ASSERT(sigaction(SIGUSR1, &u1_old, NULL) == 0);
    }

    /* 8. Breakpad PTRACE_ATTACH/SEIZE SIGSYS-deadlock guard + PTRACE_TRACEME + dynamic env opt-in */
    run_breakpad_ptrace_tests();

    printf("SIG_SECCOMP_OK\n");
    return 0;
}
