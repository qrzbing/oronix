#ifndef LKERNEL_TEST_HARNESS_H
#define LKERNEL_TEST_HARNESS_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#if defined(__x86_64__)
#define TEST_ELF_MACHINE 62 /* EM_X86_64 */
#define TEST_AUDIT_ARCH  AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define TEST_ELF_MACHINE 183 /* EM_AARCH64 */
#define TEST_AUDIT_ARCH  AUDIT_ARCH_AARCH64
#else
#error "Unsupported architecture: only x86_64 and aarch64 are supported"
#endif

#ifndef SECCOMP_SET_MODE_FILTER
#define SECCOMP_SET_MODE_FILTER 1
#endif
#ifndef SECCOMP_FILTER_FLAG_TSYNC
#define SECCOMP_FILTER_FLAG_TSYNC (1UL << 0)
#endif
#ifndef PR_SET_SYSCALL_USER_DISPATCH
#define PR_SET_SYSCALL_USER_DISPATCH 59
#endif

#define TEST_ASSERT(cond) do {                                                        \
    if (!(cond)) {                                                                    \
        int _saved_err = errno;                                                       \
        fprintf(stderr, "ASSERT FAILED: %s:%d: %s (errno=%d: %s)\n",                  \
                __FILE__, __LINE__, #cond, _saved_err, strerror(_saved_err));         \
        fflush(stderr);                                                               \
        abort();                                                                      \
    }                                                                                 \
} while (0)

#define TEST_ASSERT_ERRNO(expr, expected_errno) do {                                  \
    errno = 0;                                                                        \
    long _rc = (long)(expr);                                                          \
    int _got_err = errno;                                                             \
    if (_rc != -1 || _got_err != (expected_errno)) {                                  \
        fprintf(stderr, "ASSERT_ERRNO FAILED: %s:%d: %s -> rc=%ld errno=%d (want -1, %d)\n", \
                __FILE__, __LINE__, #expr, _rc, _got_err, (int)(expected_errno));     \
        fflush(stderr);                                                               \
        abort();                                                                      \
    }                                                                                 \
} while (0)

static inline int64_t test_now_ns(void) {
    struct timespec ts;
    TEST_ASSERT(clock_gettime(CLOCK_MONOTONIC, &ts) == 0);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static inline int64_t test_now_ms(void) {
    return test_now_ns() / 1000000LL;
}

static inline void write_file_str(const char *path, const char *s) {
    int fd = open(path, O_WRONLY);
    TEST_ASSERT(fd >= 0);
    size_t len = strlen(s);
    TEST_ASSERT(write(fd, s, len) == (ssize_t)len);
    close(fd);
}

static inline int count_vmas(void) {
    FILE *mf = fopen("/proc/self/maps", "r");
    TEST_ASSERT(mf != NULL);
    int lines = 0, ch;
    while ((ch = fgetc(mf)) != EOF) {
        if (ch == '\n') lines++;
    }
    fclose(mf);
    return lines;
}

static inline void read_proc_comm(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    ssize_t n = read(fd, buf, sz - 1);
    close(fd);
    TEST_ASSERT(n > 0);
    while (n > 0 && buf[n - 1] == '\n') n--;
    buf[n] = '\0';
}

static inline void read_proc_stat_comm(const char *path, char *buf, size_t sz) {
    char raw[512];
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    ssize_t n = read(fd, raw, sizeof(raw) - 1);
    close(fd);
    TEST_ASSERT(n > 0);
    raw[n] = '\0';
    char *lp = strchr(raw, '(');
    char *rp = strrchr(raw, ')');
    TEST_ASSERT(lp != NULL && rp != NULL && rp > lp);
    size_t len = (size_t)(rp - lp - 1);
    TEST_ASSERT(len < sz);
    memcpy(buf, lp + 1, len);
    buf[len] = '\0';
}

static inline ssize_t read_proc_cmdline(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    ssize_t total = 0;
    while ((size_t)total < sz) {
        ssize_t n = read(fd, buf + total, sz - (size_t)total);
        if (n <= 0) break;
        total += n;
    }
    close(fd);
    return total;
}

static inline void assert_cmdline_exact(const char *buf, ssize_t n,
                                        const char *const *want, int nwant) {
    TEST_ASSERT(n > 0 && buf[n - 1] == '\0');
    ssize_t pos = 0;
    for (int i = 0; i < nwant; i++) {
        size_t len = strlen(want[i]);
        TEST_ASSERT(pos + (ssize_t)len + 1 <= n);
        TEST_ASSERT(memcmp(buf + pos, want[i], len + 1) == 0);
        pos += (ssize_t)len + 1;
    }
    for (ssize_t i = pos; i < n; i++) TEST_ASSERT(buf[i] == '\0');
}

static inline size_t high_stack_vma_bytes(void) {
    FILE *mf = fopen("/proc/self/maps", "r");
    TEST_ASSERT(mf != NULL);
    char line[512];
    size_t last_non_v = 0;
    int skip = 0;
    while (fgets(line, sizeof(line), mf)) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        if (skip) {
            skip = (nl == NULL);
            continue;
        }
        skip = (nl == NULL);
        unsigned long lo = 0, hi = 0;
        TEST_ASSERT(sscanf(line, "%lx-%lx", &lo, &hi) == 2 && hi > lo);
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

static inline int find_vma_info(uintptr_t addr, char perms_out[5], char path_out[256]) {
    FILE *mf = fopen("/proc/self/maps", "r");
    TEST_ASSERT(mf != NULL);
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

static inline void write_ret_imm32_code(unsigned char *dst, uint32_t val) {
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

static inline int call_ret_imm32(const void *code) {
    union {
        const void *ptr;
        int (*fn)(void);
    } u;
    u.ptr = code;
    return u.fn();
}

static inline uintptr_t detect_host_va_bound(size_t pgsz) {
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

static inline void write_synth_et_exec(const char *path, uint64_t vaddr,
                                       uint64_t memsz, uint64_t entry) {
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
    TEST_ASSERT(fd >= 0 && write(fd, elf, sizeof(elf)) == (ssize_t)sizeof(elf));
    close(fd);
}

static inline void write_synth_bad_interp_elf(const char *path, const char *missing_interp) {
    unsigned char elf[192];
    memset(elf, 0, sizeof(elf));
    elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
    elf[4] = 2; elf[5] = 1; elf[6] = 1;
    uint16_t e_type = 3; /* ET_DYN */
    uint16_t e_machine = TEST_ELF_MACHINE;
    uint32_t e_ver = 1;
    uint64_t e_phoff = 64;
    uint16_t e_ehsize = 64, e_phentsize = 56, e_phnum = 1;
    memcpy(elf + 16, &e_type, 2);
    memcpy(elf + 18, &e_machine, 2);
    memcpy(elf + 20, &e_ver, 4);
    memcpy(elf + 32, &e_phoff, 8);
    memcpy(elf + 52, &e_ehsize, 2);
    memcpy(elf + 54, &e_phentsize, 2);
    memcpy(elf + 56, &e_phnum, 2);
    uint32_t p_type = 3; /* PT_INTERP */
    uint64_t p_off = 120;
    size_t mlen = strlen(missing_interp) + 1;
    TEST_ASSERT(p_off + mlen <= sizeof(elf));
    uint64_t p_filesz = mlen;
    memcpy(elf + 64 + 0, &p_type, 4);
    memcpy(elf + 64 + 8, &p_off, 8);
    memcpy(elf + 64 + 32, &p_filesz, 8);
    memcpy(elf + 120, missing_interp, mlen);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    TEST_ASSERT(fd >= 0 && write(fd, elf, sizeof(elf)) == (ssize_t)sizeof(elf));
    close(fd);
}

static inline void write_synth_foreign_elf(const char *path, uint8_t elf_class, uint16_t e_machine) {
    unsigned char b[64];
    memset(b, 0, sizeof(b));
    b[0] = 0x7f; b[1] = 'E'; b[2] = 'L'; b[3] = 'F';
    b[4] = elf_class; /* 1=ELFCLASS32, 2=ELFCLASS64 */
    b[5] = 1;         /* ELFDATA2LSB */
    b[6] = 1;         /* EV_CURRENT */
    uint16_t e_type = 2; /* ET_EXEC */
    uint32_t e_ver = 1;
    uint16_t e_ehsize = (elf_class == 1) ? 52 : 64;
    memcpy(b + 16, &e_type, 2);
    memcpy(b + 18, &e_machine, 2);
    memcpy(b + 20, &e_ver, 4);
    memcpy(b + (elf_class == 1 ? 40 : 52), &e_ehsize, 2);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    TEST_ASSERT(fd >= 0 && write(fd, b, e_ehsize) == (ssize_t)e_ehsize);
    close(fd);
}

#endif /* LKERNEL_TEST_HARNESS_H */
