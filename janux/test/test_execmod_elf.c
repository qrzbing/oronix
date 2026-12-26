#if defined(DUMMY_ZINK_DSO)

static int g_zink_ctor_val = 0;

__attribute__((constructor))
static void dummy_zink_init(void) {
    g_zink_ctor_val = 0x5A1C;
}

int jx_dummy_zink_get_ctor(void) {
    return g_zink_ctor_val;
}

int jx_dummy_preload_first(void) {
    return 2;
}

#elif defined(DUMMY_OTHER_DSO)

static int g_other_ctor_val = 0;

__attribute__((constructor))
static void dummy_other_init(void) {
    g_other_ctor_val = 0x07AE;
}

int jx_dummy_other_get_ctor(void) {
    return g_other_ctor_val;
}

int jx_dummy_preload_first(void) {
    return 1;
}

#elif defined(STATIC_ENV_PROBE)

#include <stddef.h>
#include <stdint.h>
#if defined(__x86_64__)
#include <asm/unistd_64.h>
#elif defined(__aarch64__)
#include <asm/unistd.h>
#else
#error "Unsupported architecture"
#endif

static inline long p_sc1(long nr, long a1) {
#if defined(__x86_64__)
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1) : "rcx", "r11", "memory");
    return ret;
#elif defined(__aarch64__)
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    return x0;
#endif
}

static inline long p_sc3(long nr, long a1, long a2, long a3) {
#if defined(__x86_64__)
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3) : "rcx", "r11", "memory");
    return ret;
#elif defined(__aarch64__)
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
#endif
}

static void p_write_str(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    (void)p_sc3(__NR_write, 1, (long)s, (long)n);
}

static int p_starts_with_ld_preload(const char *s) {
    static const char k_pfx[] = "LD_PRELOAD=";
    for (size_t i = 0; i < sizeof(k_pfx) - 1; i++) {
        if (s[i] != k_pfx[i]) return 0;
    }
    return 1;
}

void static_probe_main(unsigned long *sp) __attribute__((used));
void static_probe_main(unsigned long *sp) {
    unsigned long argc = sp[0];
    char **envp = (char **)(sp + 1 + argc + 1);
    int found = 0;
    for (unsigned long i = 0; envp[i]; i++) {
        if (p_starts_with_ld_preload(envp[i])) {
            if (!found) p_write_str("LD_PRELOAD=");
            else p_write_str(";");
            p_write_str(envp[i] + 11);
            found = 1;
        }
    }
    if (!found) {
        p_write_str("LD_PRELOAD=<unset>");
    }
    p_write_str("\n");
    (void)p_sc1(__NR_exit_group, 0);
    __builtin_unreachable();
}

#if defined(__x86_64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov %rsp, %rdi\n"
    "  and $-16, %rsp\n"
    "  call static_probe_main\n"
    "  ud2\n"
);
#elif defined(__aarch64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov x0, sp\n"
    "  and sp, x0, #-16\n"
    "  bl static_probe_main\n"
    "  brk #0\n"
);
#endif

#else /* main test binary */

#define _GNU_SOURCE
#include "harness.h"

#include <pthread.h>
#include <sys/stat.h>
#include <sys/wait.h>

extern __attribute__((weak)) int jx_dummy_zink_get_ctor(void);
extern __attribute__((weak)) int jx_dummy_other_get_ctor(void);
extern __attribute__((weak)) int jx_dummy_preload_first(void);

struct execmod_mt_ctx {
    pthread_barrier_t bar;
    unsigned char *base;
    size_t len;
};

static void *execmod_mprotect_worker(void *arg) {
    struct execmod_mt_ctx *ctx = (struct execmod_mt_ctx *)arg;
    pthread_barrier_wait(&ctx->bar);
    TEST_ASSERT(mprotect(ctx->base, ctx->len, PROT_READ | PROT_EXEC) == 0);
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

static int run_execmod_fallback(void) {
    size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
    char perms[5], path[256];

    /* 1. CoW-dirtied MAP_PRIVATE file sub-range promoted via anonymous-copy fallback (non-aligned len) */
    int fd = open("/tmp/execmod_priv.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    unsigned char *fill = malloc(pgsz * 3);
    TEST_ASSERT(fill != NULL);
    memset(fill, 0xCC, pgsz * 3);
    TEST_ASSERT(write(fd, fill, pgsz * 3) == (ssize_t)(pgsz * 3));
    free(fill);

    unsigned char *base = mmap(NULL, pgsz * 3, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
    TEST_ASSERT(base != MAP_FAILED);
    close(fd);

    base[0] = 0x55;
    base[pgsz * 2] = 0xAA;
    write_ret_imm32_code(base + pgsz, 42);
    uint64_t sentinel = 0xDEADBEEFCAFEBABEULL;
    memcpy(base + pgsz + pgsz - 8, &sentinel, 8);

    TEST_ASSERT(find_vma_info((uintptr_t)(base + pgsz), perms, path));
    TEST_ASSERT(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);

    TEST_ASSERT(mprotect(base + pgsz, 17, PROT_READ | PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(base + pgsz) == 42);
    uint64_t got_sentinel = 0;
    memcpy(&got_sentinel, base + pgsz + pgsz - 8, 8);
    TEST_ASSERT(got_sentinel == sentinel);
    TEST_ASSERT(base[0] == 0x55 && base[pgsz * 2] == 0xAA);

    /* Page 1 must now be anonymous r-xp; pages 0 and 2 remain file-backed rw-p */
    TEST_ASSERT(find_vma_info((uintptr_t)(base + pgsz), perms, path));
    TEST_ASSERT(strcmp(perms, "r-xp") == 0 && path[0] == '\0');
    TEST_ASSERT(find_vma_info((uintptr_t)base, perms, path));
    TEST_ASSERT(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);
    TEST_ASSERT(find_vma_info((uintptr_t)(base + pgsz * 2), perms, path));
    TEST_ASSERT(strcmp(perms, "rw-p") == 0 && strstr(path, "execmod_priv.bin") != NULL);
    TEST_ASSERT(munmap(base, pgsz * 3) == 0);

    /* 2. Multi-VMA with PROT_NONE sub-VMA + readable CoW-dirtied sub-VMA promoted together */
    fd = open("/tmp/execmod_none.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)(pgsz * 2)) == 0);
    unsigned char *mp2 = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
    TEST_ASSERT(mp2 != MAP_FAILED);
    close(fd);
    write_ret_imm32_code(mp2, 11);
    write_ret_imm32_code(mp2 + pgsz, 22);
    TEST_ASSERT(mprotect(mp2 + pgsz, pgsz, PROT_NONE) == 0);
    TEST_ASSERT(find_vma_info((uintptr_t)(mp2 + pgsz), perms, path));
    TEST_ASSERT(strcmp(perms, "---p") == 0 && strstr(path, "execmod_none.bin") != NULL);
    TEST_ASSERT(mprotect(mp2, pgsz * 2, PROT_READ | PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(mp2) == 11);
    TEST_ASSERT(call_ret_imm32(mp2 + pgsz) == 22);
    TEST_ASSERT(find_vma_info((uintptr_t)mp2, perms, path) &&
                strcmp(perms, "r-xp") == 0 && path[0] == '\0');
    TEST_ASSERT(find_vma_info((uintptr_t)(mp2 + pgsz), perms, path) &&
                strcmp(perms, "r-xp") == 0 && path[0] == '\0');
    TEST_ASSERT(munmap(mp2, pgsz * 2) == 0);

    /* 3. MAP_SHARED file mapping MUST NOT be rewritten (returns -EACCES) */
    fd = open("/tmp/execmod_shared.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);
    unsigned char *sh = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    TEST_ASSERT(sh != MAP_FAILED);
    close(fd);
    write_ret_imm32_code(sh, 99);
    TEST_ASSERT_ERRNO(mprotect(sh, pgsz, PROT_READ | PROT_EXEC), EACCES);
    TEST_ASSERT(find_vma_info((uintptr_t)sh, perms, path));
    TEST_ASSERT(strcmp(perms, "rw-s") == 0 && strstr(path, "execmod_shared.bin") != NULL);
    TEST_ASSERT(munmap(sh, pgsz) == 0);

    /* 4. [heap] (sbrk) MUST NOT be rewritten (returns -EACCES) */
    void *hb0 = sbrk(0);
    TEST_ASSERT(hb0 != (void *)-1);
    uintptr_t haddr = ((uintptr_t)hb0 + pgsz - 1) & ~(pgsz - 1);
    size_t hgrow = (haddr - (uintptr_t)hb0) + pgsz * 2;
    TEST_ASSERT(sbrk((intptr_t)hgrow) != (void *)-1);
    unsigned char *hp = (unsigned char *)haddr;
    write_ret_imm32_code(hp, 55);
    TEST_ASSERT(find_vma_info((uintptr_t)hp, perms, path) && strcmp(path, "[heap]") == 0);
    TEST_ASSERT_ERRNO(mprotect(hp, pgsz, PROT_READ | PROT_EXEC), EACCES);
    TEST_ASSERT(find_vma_info((uintptr_t)hp, perms, path));
    TEST_ASSERT(strcmp(perms, "rw-p") == 0 && strcmp(path, "[heap]") == 0);

    /* 5. Normal anonymous mapping (execmem) still succeeds cleanly */
    unsigned char *anon = mmap(NULL, pgsz, PROT_READ | PROT_WRITE,
                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(anon != MAP_FAILED);
    write_ret_imm32_code(anon, 77);
    TEST_ASSERT(mprotect(anon, pgsz, PROT_READ | PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(anon) == 77);
    TEST_ASSERT(munmap(anon, pgsz) == 0);

    /* 6. Atomic mremap under concurrent readers + concurrent overlapping mprotect threads */
    for (int iter = 0; iter < 16; iter++) {
        char mpath[64];
        snprintf(mpath, sizeof(mpath), "/tmp/execmod_mt_%d.bin", iter);
        fd = open(mpath, O_RDWR | O_CREAT | O_TRUNC, 0644);
        TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)(pgsz * 2)) == 0);
        unsigned char *mb = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        TEST_ASSERT(mb != MAP_FAILED);
        close(fd);
        uint64_t pat = 0xA55A123456789AB0ULL ^ (uint64_t)iter;
        size_t nwords = pgsz / sizeof(uint64_t);
        uint64_t *w0 = (uint64_t *)(void *)mb;
        for (size_t i = 0; i < nwords; i++) w0[i] = pat;
        write_ret_imm32_code(mb + pgsz, (uint32_t)(300 + iter));

        struct execmod_reader_ctx rctx = {
            .page = (volatile uint64_t *)(void *)mb,
            .nwords = nwords,
            .expected = pat,
            .stop = 0,
            .saw_bad = 0,
        };
        pthread_t rth[2];
        for (int i = 0; i < 2; i++) {
            TEST_ASSERT(pthread_create(&rth[i], NULL, execmod_reader_worker, &rctx) == 0);
        }

        struct execmod_mt_ctx mctx;
        TEST_ASSERT(pthread_barrier_init(&mctx.bar, NULL, 4) == 0);
        mctx.base = mb;
        mctx.len = pgsz * 2;
        pthread_t mth[4];
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(pthread_create(&mth[i], NULL, execmod_mprotect_worker, &mctx) == 0);
        }
        for (int i = 0; i < 4; i++) TEST_ASSERT(pthread_join(mth[i], NULL) == 0);
        pthread_barrier_destroy(&mctx.bar);

        __atomic_store_n(&rctx.stop, 1, __ATOMIC_RELEASE);
        for (int i = 0; i < 2; i++) TEST_ASSERT(pthread_join(rth[i], NULL) == 0);
        TEST_ASSERT(rctx.saw_bad == 0);
        TEST_ASSERT(call_ret_imm32(mb + pgsz) == 300 + iter);
        TEST_ASSERT(find_vma_info((uintptr_t)mb, perms, path) &&
                    strcmp(perms, "r-xp") == 0 && path[0] == '\0');
        TEST_ASSERT(munmap(mb, pgsz * 2) == 0);
        unlink(mpath);
    }

    /* 7. Past-EOF MAP_PRIVATE file mapping (Wine VirtualSize > SizeOfRawData) never faults SIGBUS */
    for (int del = 0; del < 2; del++) {
        const char *epath = del ? "/tmp/execmod_eof_del.bin" : "/tmp/execmod_eof.bin";
        fd = open(epath, O_RDWR | O_CREAT | O_TRUNC, 0644);
        TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);
        unsigned char *eb = mmap(NULL, pgsz * 3, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        TEST_ASSERT(eb != MAP_FAILED);
        close(fd);
        if (del) TEST_ASSERT(unlink(epath) == 0);
        write_ret_imm32_code(eb, del ? 67 : 66);
        TEST_ASSERT(mprotect(eb, pgsz * 3, PROT_READ | PROT_EXEC) == 0);
        TEST_ASSERT(call_ret_imm32(eb) == (del ? 67 : 66));
        /* Past-EOF tail pages must be safely zero-filled anonymous memory (zero SIGBUS) */
        TEST_ASSERT(eb[pgsz] == 0 && eb[pgsz * 2] == 0 && eb[pgsz * 3 - 1] == 0);
        TEST_ASSERT(find_vma_info((uintptr_t)eb, perms, path) &&
                    strcmp(perms, "r-xp") == 0 && path[0] == '\0');
        TEST_ASSERT(munmap(eb, pgsz * 3) == 0);
        if (!del) unlink(epath);
    }

    /* 8. Execute-only (PROT_EXEC without PROT_READ) fallback */
    fd = open("/tmp/execmod_xo.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)pgsz) == 0);
    unsigned char *xo = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
    TEST_ASSERT(xo != MAP_FAILED);
    close(fd);
    write_ret_imm32_code(xo, 51);
    TEST_ASSERT(mprotect(xo, pgsz, PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(xo) == 51);
    TEST_ASSERT(find_vma_info((uintptr_t)xo, perms, path) &&
                strcmp(perms, "--xp") == 0 && path[0] == '\0');
    TEST_ASSERT(munmap(xo, pgsz) == 0);
    unlink("/tmp/execmod_xo.bin");

    /* 9. Worker-thread execmod promotion must not leak PROT_NONE guard pages */
    {
        int none_before = 0, none_after = 0;
        FILE *mf = fopen("/proc/self/maps", "r");
        TEST_ASSERT(mf != NULL);
        char mline[512];
        while (fgets(mline, sizeof(mline), mf)) {
            unsigned long lo = 0, hi = 0;
            char mp[8] = {0};
            if (sscanf(mline, "%lx-%lx %4s", &lo, &hi, mp) == 3 &&
                strcmp(mp, "---p") == 0 && hi - lo == pgsz) {
                none_before++;
            }
        }
        fclose(mf);

        for (int iter = 0; iter < 8; iter++) {
            fd = open("/tmp/execmod_guard.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
            TEST_ASSERT(fd >= 0 && ftruncate(fd, (off_t)(pgsz * 2)) == 0);
            unsigned char *gb = mmap(NULL, pgsz * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
            TEST_ASSERT(gb != MAP_FAILED);
            close(fd);
            write_ret_imm32_code(gb, (uint32_t)(80 + iter));
            struct execmod_mt_ctx gctx;
            TEST_ASSERT(pthread_barrier_init(&gctx.bar, NULL, 1) == 0);
            gctx.base = gb;
            gctx.len = pgsz * 2;
            pthread_t gth;
            TEST_ASSERT(pthread_create(&gth, NULL, execmod_mprotect_worker, &gctx) == 0);
            TEST_ASSERT(pthread_join(gth, NULL) == 0);
            pthread_barrier_destroy(&gctx.bar);
            TEST_ASSERT(call_ret_imm32(gb) == 80 + iter);
            TEST_ASSERT(munmap(gb, pgsz * 2) == 0);
            unlink("/tmp/execmod_guard.bin");
        }

        mf = fopen("/proc/self/maps", "r");
        TEST_ASSERT(mf != NULL);
        while (fgets(mline, sizeof(mline), mf)) {
            unsigned long lo = 0, hi = 0;
            char mp[8] = {0};
            if (sscanf(mline, "%lx-%lx %4s", &lo, &hi, mp) == 3 &&
                strcmp(mp, "---p") == 0 && hi - lo == pgsz) {
                none_after++;
            }
        }
        fclose(mf);
        TEST_ASSERT(none_after <= none_before + 1);
    }

    printf("EXECMOD_FALLBACK_OK\n");
    return 0;
}

static int run_zink_child(void) {
    char joined[1024];
    size_t pos = 0;
    int found = 0;
    for (char **ep = environ; ep && *ep; ep++) {
        if (strncmp(*ep, "LD_PRELOAD=", 11) == 0) {
            const char *val = *ep + 11;
            size_t vl = strlen(val);
            if (found && pos + 1 < sizeof(joined)) joined[pos++] = ';';
            if (pos + vl < sizeof(joined)) {
                memcpy(joined + pos, val, vl);
                pos += vl;
            }
            found = 1;
        }
    }
    joined[pos] = '\0';

    int (*fn_zink)(void) = jx_dummy_zink_get_ctor;
    int (*fn_other)(void) = jx_dummy_other_get_ctor;
    int (*fn_first)(void) = jx_dummy_preload_first;
    int zink_v = fn_zink ? fn_zink() : 0;
    int other_v = fn_other ? fn_other() : 0;
    int first_v = fn_first ? fn_first() : 0;

    printf("PRELOAD=%s|ZINK=0x%x|OTHER=0x%x|FIRST=%d\n",
           found ? joined : "<unset>", zink_v, other_v, first_v);
    return 0;
}

static void exec_capture(const char *path, char *const argv[], char *const envp[],
                         char *out, size_t out_sz) {
    int p_out[2], p_err[2];
    TEST_ASSERT(pipe(p_out) == 0);
    TEST_ASSERT(pipe(p_err) == 0);
    pid_t pid = fork();
    TEST_ASSERT(pid >= 0);
    if (pid == 0) {
        close(p_out[0]);
        close(p_err[0]);
        dup2(p_out[1], STDOUT_FILENO);
        dup2(p_err[1], STDERR_FILENO);
        close(p_out[1]);
        close(p_err[1]);
        execve(path, argv, envp);
        _exit(127);
    }
    close(p_out[1]);
    close(p_err[1]);

    size_t opos = 0;
    for (;;) {
        ssize_t n = read(p_out[0], out + opos, out_sz - 1 - opos);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        opos += (size_t)n;
        if (opos >= out_sz - 1) break;
    }
    out[opos] = '\0';
    close(p_out[0]);

    char errbuf[512];
    size_t epos = 0;
    for (;;) {
        ssize_t n = read(p_err[0], errbuf + epos, sizeof(errbuf) - 1 - epos);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        epos += (size_t)n;
        if (epos >= sizeof(errbuf) - 1) break;
    }
    errbuf[epos] = '\0';
    close(p_err[0]);

    int st = 0;
    TEST_ASSERT(waitpid(pid, &st, 0) == pid);
    if (!WIFEXITED(st) || WEXITSTATUS(st) != 0 || epos != 0) {
        fprintf(stderr, "exec_capture failed for %s: st=0x%x stderr='%s' stdout='%s'\n",
                path, st, errbuf, out);
    }
    TEST_ASSERT(WIFEXITED(st) && WEXITSTATUS(st) == 0);
    TEST_ASSERT(epos == 0);
    while (opos > 0 && (out[opos - 1] == '\n' || out[opos - 1] == '\r')) {
        out[--opos] = '\0';
    }
}

static void assert_exec_eq(const char *label, const char *path,
                           char *const argv[], char *const envp[], const char *want) {
    char got[1024];
    exec_capture(path, argv, envp, got, sizeof(got));
    if (strcmp(got, want) != 0) {
        fprintf(stderr, "ZINK_PRELOAD FAIL (%s): want '%s', got '%s'\n", label, want, got);
        TEST_ASSERT(0);
    }
}

static int run_zink_preload_tests(int check_unreadable) {
    char *child_argv[] = { "/bin/test_execmod_elf", "--zink-child", NULL };
    char *musl_argv[]  = { "/bin/test_execmod_elf_musl", "--zink-child", NULL };
    char *stat_argv[]  = { "/bin/static_env_probe", NULL };

    const char *want_zink_only =
        "PRELOAD=/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x0|FIRST=2";
    const char *want_other_then_zink =
        "PRELOAD=/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1";
    const char *want_unset =
        "PRELOAD=<unset>|ZINK=0x0|OTHER=0x0|FIRST=0";

    if (check_unreadable) {
        /* Case H3: unreadable shim (mode 000 on non-root host) must not be injected */
        char *env_a[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("H3-unreadable", "/bin/test_execmod_elf", child_argv, env_a, want_unset);
        printf("ZINK_PRELOAD_UNREADABLE_OK\n");
        return 0;
    }

    /* Case A: LD_PRELOAD stripped + WAYLAND_DISPLAY + MESA_LOADER_DRIVER_OVERRIDE=zink */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("A-zink-stripped", "/bin/test_execmod_elf", child_argv, env, want_zink_only);
    }

    /* Case B1: LD_PRELOAD stripped + WAYLAND_DISPLAY + VK_DRIVER_FILES (Zink off) */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_DRIVER_FILES=/some/icd.json",
            NULL
        };
        assert_exec_eq("B1-vk-driver-files", "/bin/test_execmod_elf", child_argv, env, want_zink_only);
    }

    /* Case B2: LD_PRELOAD stripped + WAYLAND_DISPLAY + VK_ICD_FILENAMES (Zink off) */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_ICD_FILENAMES=/some/icd.json",
            NULL
        };
        assert_exec_eq("B2-vk-icd-filenames", "/bin/test_execmod_elf", child_argv, env, want_zink_only);
    }

    /* Case B3: Software-only Lavapipe / swrast Vulkan ICD -> NOT injected */
    {
        char *env_lvp[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_DRIVER_FILES=/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json",
            NULL
        };
        assert_exec_eq("B3-vk-lvp-only", "/bin/test_execmod_elf", child_argv, env_lvp, want_unset);

        char *env_sw[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_ICD_FILENAMES=/run/opengl-driver/share/vulkan/icd.d/LVP_icd.json:/usr/share/vulkan/icd.d/swrast_icd.json",
            NULL
        };
        assert_exec_eq("B4-vk-swrast-colon", "/bin/test_execmod_elf", child_argv, env_sw, want_unset);

        /* Mixed hardware + Lavapipe ICD -> still injected */
        char *env_mix[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_DRIVER_FILES=/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json:/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json",
            NULL
        };
        assert_exec_eq("B5-vk-mixed-hw-lvp", "/bin/test_execmod_elf", child_argv, env_mix, want_zink_only);
    }

    /* Case C: LD_PRELOAD="" (empty) -> replaced with /run/user/0/libzinkkopper.so */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=",
            NULL
        };
        assert_exec_eq("C-empty-preload", "/bin/test_execmod_elf", child_argv, env, want_zink_only);
    }

    /* Case D: LD_PRELOAD=/run/user/0/libother_dummy.so -> appended, preserving order */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libother_dummy.so",
            NULL
        };
        assert_exec_eq("D-append-order", "/bin/test_execmod_elf", child_argv, env, want_other_then_zink);
    }

    /* Case E1: LD_PRELOAD already exact /run/user/0/libzinkkopper.so -> not duplicated */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libzinkkopper.so",
            NULL
        };
        assert_exec_eq("E1-already-exact", "/bin/test_execmod_elf", child_argv, env, want_zink_only);
    }

    /* Case E2: LD_PRELOAD already colon-delimited -> not duplicated */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so",
            NULL
        };
        assert_exec_eq("E2-already-colon", "/bin/test_execmod_elf", child_argv, env, want_other_then_zink);
    }

    /* Case E3: LD_PRELOAD already space-delimited -> not duplicated */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libother_dummy.so /run/user/0/libzinkkopper.so",
            NULL
        };
        assert_exec_eq("E3-already-space", "/bin/test_execmod_elf", child_argv, env,
                       "PRELOAD=/run/user/0/libother_dummy.so /run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1");
    }

    /* Case E4: repeated LD_PRELOAD entries (first has shim, second lacks it) -> only second patched */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libzinkkopper.so",
            "LD_PRELOAD=/run/user/0/libother_dummy.so",
            NULL
        };
        assert_exec_eq("E4-repeated-ld-preload", "/bin/test_execmod_elf", child_argv, env,
                       "PRELOAD=/run/user/0/libzinkkopper.so;/run/user/0/libother_dummy.so:/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x7ae|FIRST=1");
    }

    /* Case F1: ORONIX_DISABLE_ZINK_SHIM=1 -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "VK_DRIVER_FILES=/some/icd.json",
            "ORONIX_DISABLE_ZINK_SHIM=1",
            NULL
        };
        assert_exec_eq("F1-disable-hatch", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case F2: ORONIX_DISABLE_ZINK_SHIM=1 with existing LD_PRELOAD -> untouched */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "LD_PRELOAD=/run/user/0/libother_dummy.so",
            "ORONIX_DISABLE_ZINK_SHIM=1",
            NULL
        };
        assert_exec_eq("F2-disable-preserves-other", "/bin/test_execmod_elf", child_argv, env,
                       "PRELOAD=/run/user/0/libother_dummy.so|ZINK=0x0|OTHER=0x7ae|FIRST=1");
    }

    /* Case G1: Missing WAYLAND_DISPLAY -> not injected */
    {
        char *env[] = {
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "VK_DRIVER_FILES=/some/icd.json",
            NULL
        };
        assert_exec_eq("G1-no-wayland", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case G2: Empty WAYLAND_DISPLAY -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("G2-empty-wayland", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case G3: MESA_LOADER_DRIVER_OVERRIDE=swrast and no VK_* -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=swrast",
            NULL
        };
        assert_exec_eq("G3-swrast-no-vk", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case G4: WAYLAND_DISPLAY with empty VK_DRIVER_FILES and VK_ICD_FILENAMES -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "VK_DRIVER_FILES=",
            "VK_ICD_FILENAMES=",
            NULL
        };
        assert_exec_eq("G4-empty-vk", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case G5: Repeated WAYLAND_DISPLAY= (empty first) then WAYLAND_DISPLAY=wayland-0 -> first wins */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=",
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("G5-repeated-wayland-empty-first", "/bin/test_execmod_elf", child_argv, env, want_unset);
    }

    /* Case I: Static binary (has_interp == 0) -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("I-static-elf", "/bin/static_env_probe", stat_argv, env, "LD_PRELOAD=<unset>");
    }

    /* Case J: Non-glibc dynamic linker basename (ld-musl-*) -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        assert_exec_eq("J-musl-interp", "/bin/test_execmod_elf_musl", musl_argv, env, want_unset);
    }

    /* Case H1 & H2: Absent shim & non-regular-file (directory) shim -> not injected */
    {
        char *env[] = {
            "WAYLAND_DISPLAY=wayland-0",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            NULL
        };
        TEST_ASSERT(rename("/run/user/0/libzinkkopper.so", "/run/user/0/libzinkkopper.so.bak") == 0);
        assert_exec_eq("H1-absent-shim", "/bin/test_execmod_elf", child_argv, env, want_unset);
        TEST_ASSERT(mkdir("/run/user/0/libzinkkopper.so", 0755) == 0);
        assert_exec_eq("H2-dir-shim", "/bin/test_execmod_elf", child_argv, env, want_unset);
        TEST_ASSERT(rmdir("/run/user/0/libzinkkopper.so") == 0);
        TEST_ASSERT(rename("/run/user/0/libzinkkopper.so.bak", "/run/user/0/libzinkkopper.so") == 0);
    }

    printf("ZINK_PRELOAD_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--execmod-fallback") == 0) {
        return run_execmod_fallback();
    }
    if (argc >= 2 && strcmp(argv[1], "--zink-child") == 0) {
        return run_zink_child();
    }
    if (argc >= 2 && strcmp(argv[1], "--zink-preload") == 0) {
        return run_zink_preload_tests(0);
    }
    if (argc >= 2 && strcmp(argv[1], "--zink-preload-unreadable") == 0) {
        return run_zink_preload_tests(1);
    }

    size_t pgsz = (size_t)sysconf(_SC_PAGESIZE);
    char perms[5], mpath[256];

    /* 1. Normal anonymous RW -> RX */
    unsigned char *jit = mmap(NULL, pgsz, PROT_READ | PROT_WRITE,
                              MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(jit != MAP_FAILED);
    write_ret_imm32_code(jit, 123);
    TEST_ASSERT(mprotect(jit, pgsz, PROT_READ | PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(jit) == 123);
    TEST_ASSERT(mprotect(jit, pgsz, PROT_READ) == 0);
    TEST_ASSERT(munmap(jit, pgsz) == 0);

    /* 2. Normal CoW file RW -> RX takes fast path without unnecessary rewrite on permissive host */
    int pfd = open("/tmp/norm_exec_priv.bin", O_RDWR | O_CREAT | O_TRUNC, 0644);
    TEST_ASSERT(pfd >= 0 && ftruncate(pfd, (off_t)pgsz) == 0);
    unsigned char *fp = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE, pfd, 0);
    TEST_ASSERT(fp != MAP_FAILED);
    close(pfd);
    write_ret_imm32_code(fp, 88);
    TEST_ASSERT(mprotect(fp, pgsz, PROT_READ | PROT_EXEC) == 0);
    TEST_ASSERT(call_ret_imm32(fp) == 88);
    TEST_ASSERT(find_vma_info((uintptr_t)fp, perms, mpath));
    TEST_ASSERT(strcmp(perms, "r-xp") == 0 && strstr(mpath, "norm_exec_priv.bin") != NULL);
    TEST_ASSERT(munmap(fp, pgsz) == 0);

    /* 3. Pre-commit ET_EXEC VA bounds check returns -ENOMEM without killing caller */
    write_synth_et_exec("/tmp/high_va_exec", 0x7d7d000000000000ULL, 4096, 0x7d7d000000000000ULL);
    char *ha[] = { "/tmp/high_va_exec", NULL };
    TEST_ASSERT_ERRNO(execv("/tmp/high_va_exec", ha), ENOMEM);

    /* 4. Adaptive tight host VA boundary check (39-bit / 47-bit / 48-bit / 52-bit kernels) */
    uintptr_t va_bound = detect_host_va_bound(pgsz);
    if (va_bound != 0) {
        write_synth_et_exec("/tmp/va_bound_exec", (uint64_t)va_bound, pgsz, (uint64_t)va_bound);
        char *bab[] = { "/tmp/va_bound_exec", NULL };
        TEST_ASSERT_ERRNO(execv("/tmp/va_bound_exec", bab), ENOMEM);
    }

    /* 5. Wrap-around p_vaddr + p_memsz also returns -ENOMEM pre-commit */
    write_synth_et_exec("/tmp/wrap_va_exec", 0xfffffffffffff000ULL, 0x2000ULL, 0xfffffffffffff000ULL);
    char *wa[] = { "/tmp/wrap_va_exec", NULL };
    TEST_ASSERT_ERRNO(execv("/tmp/wrap_va_exec", wa), ENOMEM);

    /* 6. Missing PT_INTERP ELF returns -ENOENT without killing caller */
    write_synth_bad_interp_elf("/tmp/bad_interp_elf", "/lib/no-such-ld.so.1");
    char *ba[] = { "/tmp/bad_interp_elf", NULL };
    TEST_ASSERT_ERRNO(execv("/tmp/bad_interp_elf", ba), ENOENT);

    /* Caller process VM remains intact after failed execve */
    struct stat alive_st;
    TEST_ASSERT(stat("/etc/os-release", &alive_st) == 0);

    printf("EXECMOD_ELF_OK\n");
    return 0;
}

#endif /* main test binary */
