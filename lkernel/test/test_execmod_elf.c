#define _GNU_SOURCE
#include "harness.h"

#include <pthread.h>
#include <sys/stat.h>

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

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--execmod-fallback") == 0) {
        return run_execmod_fallback();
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
