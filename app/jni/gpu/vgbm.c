/*
 * Independent zero-DT_NEEDED LD_PRELOAD shim providing a virtual DRM render node
 * (/dev/dri/renderD191) and virtual GBM implementation backed by /dev/dma_heap/system.
 *
 * Enables Chromium / Electron Ozone Wayland hardware gpu_compositing over ANGLE Vulkan
 * (Turnip / PanVK) -> EGL_EXT_image_dma_buf_import -> zwp_linux_dmabuf_v1 on non-rooted
 * Android where /dev/dri/renderD128 is denied by SELinux.
 *
 * Safety & architectural invariants:
 *  - Zero DT_NEEDED, zero ANDROID_REL/RELR, 16 KB PT_LOAD aligned, 0 B .data.
 *  - Zero internal symbol preemption (-Wl,-Bsymbolic-functions + static *_impl).
 *  - Safe dual-LD_PRELOAD dlsym chaining (two-pointer g_libc_dlsym / g_next_dlsym with
 *    guaranteed tail-call on RTLD_NEXT/musl/NULL) compatible with libzinkkopper.so in
 *    either stacking order.
 *  - Layer 2 process self-check in constructor: inert on musl, ORONIX_DISABLE_VGBM=1,
 *    ELECTRON_RUN_AS_NODE!=0 (VS Code Extension Host / child Node), crashpad/sandbox
 *    helpers, and any binary lacking sibling icudtl.dat + resources.pak (unless
 *    ORONIX_VGBM_FORCE_SELF=1 for tests/debug).
 *  - Explicit spinlock-tracked virtual DRM FD table (backed by /dev/null, never colliding
 *    with real /dev/dma_heap/system FDs) across open/openat/dup/fcntl/close/fstat/stat/ioctl.
 *  - Safe bounds-checked is_vgbm_dev/is_vgbm_bo/is_vgbm_map (never dereferences foreign
 *    pointers) with 64-bit arithmetic, truncated-dmabuf rejection, and EINTR retries.
 */
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>

/* ============================================================================
 * 1. Minimal freestanding ELF / dlfcn / Linux constants & types
 * ============================================================================ */

typedef struct {
    const char *dli_fname;
    void *dli_fbase;
    const char *dli_sname;
    void *dli_saddr;
} Dl_info;

typedef struct {
    uint32_t p_type, p_flags;
    uint64_t p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align;
} Elf64_Phdr;

typedef struct {
    int64_t d_tag;
    uint64_t d_val;
} Elf64_Dyn;

typedef struct {
    uint32_t st_name;
    uint8_t st_info, st_other;
    uint16_t st_shndx;
    uint64_t st_value, st_size;
} Elf64_Sym;

struct dl_phdr_info {
    uint64_t dlpi_addr;
    const char *dlpi_name;
    const Elf64_Phdr *dlpi_phdr;
    uint16_t dlpi_phnum;
};

__attribute__((weak)) extern void *dlvsym(void *handle, const char *symbol, const char *version);
__attribute__((weak)) extern int *__errno_location(void);
extern int dladdr(const void *addr, Dl_info *info);
extern int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, size_t, void *), void *data);
extern unsigned long getauxval(unsigned long type);

#ifdef VGBM_HOST_TEST
__attribute__((weak)) extern long vgbm_test_sc6(long nr, long a0, long a1, long a2,
                                                long a3, long a4, long a5, int *handled);
#endif

#define RTLD_DEFAULT ((void *)0)
#define RTLD_NEXT    ((void *)-1)
#define PROT_READ    1
#define PROT_WRITE   2
#define AT_PAGESZ    6
#define PT_DYNAMIC   2U
#define DT_NULL      0
#define DT_HASH      4
#define DT_STRTAB    5
#define DT_SYMTAB    6
#define DT_SONAME    14
#define DT_GNU_HASH  0x6ffffef5L

#define VDRM_NODE_PATH            "/dev/dri/renderD191"
#define WL_DMABUF_MARKER_PATH     "/run/user/0/wl-dmabuf"
#define WL_DMABUF_HEAP_MARKER     "/run/user/0/wl-dmabuf-heap"
#define DMA_HEAP_PATH             "/dev/dma_heap/system"
#define KGSL_PATH                 "/dev/kgsl-3d0"
#define MALI_PATH                 "/dev/mali0"
#define REAL_DRM_RENDER_PATH      "/dev/dri/renderD128"

#define Z_VDRM_RDEV               (((uint64_t)226U << 8) | 191U)
#define Z_VDRM_SYNTH_INO          0x5644524DULL

#define Z_AT_FDCWD                (-100)
#define Z_AT_SYMLINK_NOFOLLOW     0x100
#define Z_AT_EMPTY_PATH           0x1000
#define Z_O_ACCMODE               3
#define Z_O_RDONLY                0
#define Z_O_RDWR                  2
#define Z_O_CREAT                 0100
#define Z_O_NONBLOCK              04000
#define Z_O_CLOEXEC               02000000
#if defined(__aarch64__)
#define Z_O_DIRECTORY             040000
#define Z_O_TMPFILE               (020000000 | Z_O_DIRECTORY)
#else
#define Z_O_DIRECTORY             0200000
#define Z_O_TMPFILE               (020000000 | Z_O_DIRECTORY)
#endif
#define Z_NEED_OPEN_MODE(f)       (((f) & Z_O_CREAT) || (((f) & Z_O_TMPFILE) == Z_O_TMPFILE))

#define Z_F_DUPFD                 0
#define Z_F_GETFD                 1
#define Z_F_GETFL                 3
#define Z_F_GETOWN                9
#define Z_F_GETSIG                11
#define Z_F_GETLEASE              1025
#define Z_F_DUPFD_CLOEXEC         1030
#define Z_F_GETPIPE_SZ            1032
#define Z_F_GET_SEALS             1034

#define Z_MAP_SHARED              0x01
#define Z_MAP_PRIVATE             0x02
#define Z_MAP_ANONYMOUS           0x20
#define Z_S_IFMT                  0170000U
#define Z_S_IFCHR                 0020000U

#define Z_EPERM                   1
#define Z_ENOENT                  2
#define Z_EINTR                   4
#define Z_EBADF                   9
#define Z_ENOMEM                  12
#define Z_EACCES                  13
#define Z_EFAULT                  14
#define Z_EINVAL                  22
#define Z_ENOTTY                  25
#define Z_ENOSYS                  38

#define Z_DRM_IOCTL_VERSION       0xC0406400U /* _IOWR('d', 0x00, struct drm_version) */
#define Z_DRM_IOCTL_GET_CAP       0xC010640CU /* _IOWR('d', 0x0c, struct drm_get_cap) */
#define Z_DMA_HEAP_IOCTL_ALLOC    0xC0184800UL /* _IOWR('H', 0x0, struct dma_heap_allocation_data) */
#define Z_DMA_BUF_IOCTL_SYNC      0x40086200UL /* _IOW('b', 0x0, struct dma_buf_sync) */

#define Z_DMA_BUF_SYNC_READ       1ULL
#define Z_DMA_BUF_SYNC_WRITE      2ULL
#define Z_DMA_BUF_SYNC_RW         3ULL
#define Z_DMA_BUF_SYNC_START      0ULL
#define Z_DMA_BUF_SYNC_END        4ULL

struct z_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

struct z_dma_buf_sync {
    uint64_t flags;
};

struct z_drm_version_ioc {
    int version_major;
    int version_minor;
    int version_patchlevel;
    size_t name_len;
    char *name;
    size_t date_len;
    char *date;
    size_t desc_len;
    char *desc;
};

struct z_drm_get_cap_ioc {
    uint64_t capability;
    uint64_t value;
};

_Static_assert(sizeof(struct z_dma_heap_alloc) == 24, "dma_heap_allocation_data size");
_Static_assert(sizeof(struct z_dma_buf_sync) == 8, "dma_buf_sync size");
_Static_assert(sizeof(struct z_drm_version_ioc) == 64, "drm_version ioctl size");
_Static_assert(sizeof(struct z_drm_get_cap_ioc) == 16, "drm_get_cap ioctl size");

/* ============================================================================
 * 2. Architecture-specific Linux syscalls & kernel struct stat layout
 * ============================================================================ */

#if defined(__aarch64__)
#define Z_STAT_VER                0
#define Z_NR_dup                  23L
#define Z_NR_dup3                 24L
#define Z_NR_fcntl                25L
#define Z_NR_ioctl                29L
#define Z_NR_faccessat            48L
#define Z_NR_openat               56L
#define Z_NR_close                57L
#define Z_NR_readlinkat           78L
#define Z_NR_newfstatat           79L
#define Z_NR_fstat                80L
#define Z_NR_munmap               215L
#define Z_NR_mmap                 222L

struct z_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint32_t st_mode;
    uint32_t st_nlink;
    uint32_t st_uid;
    uint32_t st_gid;
    uint64_t st_rdev;
    uint64_t __pad1;
    int64_t  st_size;
    int32_t  st_blksize;
    int32_t  __pad2;
    int64_t  st_blocks;
    uint64_t _rest[7];
};
_Static_assert(sizeof(struct z_kstat) == 128, "aarch64 struct stat size");

static inline long z_raw_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
}
#elif defined(__x86_64__)
#define Z_STAT_VER                1
#define Z_NR_close                3L
#define Z_NR_fstat                5L
#define Z_NR_mmap                 9L
#define Z_NR_munmap               11L
#define Z_NR_ioctl                16L
#define Z_NR_dup                  32L
#define Z_NR_dup2                 33L
#define Z_NR_fcntl                72L
#define Z_NR_openat               257L
#define Z_NR_newfstatat           262L
#define Z_NR_readlinkat           267L
#define Z_NR_faccessat            269L
#define Z_NR_dup3                 292L

struct z_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint64_t st_nlink;
    uint32_t st_mode;
    uint32_t st_uid;
    uint32_t st_gid;
    uint32_t __pad0;
    uint64_t st_rdev;
    int64_t  st_size;
    int64_t  st_blksize;
    int64_t  st_blocks;
    uint64_t _rest[9];
};
_Static_assert(sizeof(struct z_kstat) == 144, "x86_64 struct stat size");

static inline long z_raw_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a3;
    register long r8  __asm__("r8")  = a4;
    register long r9  __asm__("r9")  = a5;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a0), "S"(a1), "d"(a2), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}
#else
#error "vgbm.c supports aarch64 and x86_64 Linux only"
#endif

static inline long z_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
#ifdef VGBM_HOST_TEST
    if (vgbm_test_sc6) {
        int handled = 0;
        long r = vgbm_test_sc6(nr, a0, a1, a2, a3, a4, a5, &handled);
        if (handled) return r;
    }
#endif
    return z_raw_sc6(nr, a0, a1, a2, a3, a4, a5);
}

static inline long z_sys_openat(int dfd, const char *p, int flags, unsigned int mode) {
    return z_sc6(Z_NR_openat, dfd, (long)p, flags, mode, 0, 0);
}
static inline long z_sys_close(int fd) {
    return z_sc6(Z_NR_close, fd, 0, 0, 0, 0, 0);
}
static inline long z_sys_ioctl(int fd, unsigned long req, void *arg) {
    return z_sc6(Z_NR_ioctl, fd, (long)req, (long)arg, 0, 0, 0);
}
static inline long z_sys_fcntl(int fd, int cmd, long arg) {
    return z_sc6(Z_NR_fcntl, fd, cmd, arg, 0, 0, 0);
}
static inline long z_sys_dup(int fd) {
    return z_sc6(Z_NR_dup, fd, 0, 0, 0, 0, 0);
}
static inline long z_sys_dup3(int oldfd, int newfd, int flags) {
    return z_sc6(Z_NR_dup3, oldfd, newfd, flags, 0, 0, 0);
}
static inline long z_sys_dup2(int oldfd, int newfd) {
#ifdef Z_NR_dup2
    return z_sc6(Z_NR_dup2, oldfd, newfd, 0, 0, 0, 0);
#else
    if (oldfd == newfd) {
        long fl = z_sys_fcntl(oldfd, Z_F_GETFL, 0);
        return fl < 0 ? fl : newfd;
    }
    return z_sys_dup3(oldfd, newfd, 0);
#endif
}
static inline long z_sys_fstat(int fd, struct z_kstat *st) {
    return z_sc6(Z_NR_fstat, fd, (long)st, 0, 0, 0, 0);
}
static inline long z_sys_newfstatat(int dfd, const char *p, struct z_kstat *st, int flags) {
    return z_sc6(Z_NR_newfstatat, dfd, (long)p, (long)st, flags, 0, 0);
}
static inline long z_sys_access(const char *p, int mode) {
    return z_sc6(Z_NR_faccessat, Z_AT_FDCWD, (long)p, mode, 0, 0, 0);
}
static inline long z_sys_readlinkat(int dfd, const char *p, char *buf, size_t cap) {
    return z_sc6(Z_NR_readlinkat, dfd, (long)p, (long)buf, (long)cap, 0, 0);
}
static inline long z_sys_mmap_raw(void *addr, size_t len, int prot, int flags, int fd, long off) {
    return z_sc6(Z_NR_mmap, (long)addr, (long)len, prot, flags, fd, off);
}
static inline long z_sys_munmap(void *addr, size_t len) {
    return z_sc6(Z_NR_munmap, (long)addr, (long)len, 0, 0, 0, 0);
}

/* ============================================================================
 * 3. String, memory, spinlock & ELF dynamic lookup helpers (zero libc deps)
 * ============================================================================ */

static int streq(const char *a, const char *b) {
    if (!a || !b) return 0;
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static int has_sub(const char *s, const char *sub) {
    if (!s || !sub) return 0;
    for (; *s; s++) {
        const char *a = s, *b = sub;
        while (*b && *a == *b) { a++; b++; }
        if (!*b) return 1;
    }
    return 0;
}

static size_t z_strlen(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}

static int ends_with(const char *s, const char *suf) {
    size_t sl = z_strlen(s), fl = z_strlen(suf);
    if (sl < fl) return 0;
    return streq(s + (sl - fl), suf);
}

static void z_copy_mem(void *dst, const void *src, size_t n) {
    typedef uint64_t __attribute__((aligned(1))) u64_u;
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    while (n >= 8U) {
        *(u64_u *)d = *(const u64_u *)s;
        d += 8;
        s += 8;
        n -= 8;
        __asm__ volatile("" : "+r"(d), "+r"(s) :: "memory");
    }
    while (n--) {
        *d++ = *s++;
        __asm__ volatile("" : "+r"(d), "+r"(s) :: "memory");
    }
}

static void z_zero_mem(void *dst, size_t n) {
    typedef uint64_t __attribute__((aligned(1))) u64_u;
    uint8_t *d = (uint8_t *)dst;
    while (n >= 8U) {
        *(u64_u *)d = 0ULL;
        d += 8;
        n -= 8;
        __asm__ volatile("" : "+r"(d) :: "memory");
    }
    while (n--) {
        *d++ = 0U;
        __asm__ volatile("" : "+r"(d) :: "memory");
    }
}

static uint64_t z_align_up(uint64_t v, uint64_t a) {
    return (v + (a - 1ULL)) & ~(a - 1ULL);
}

static inline void spin_lock(int *lk) {
    while (__atomic_exchange_n(lk, 1, __ATOMIC_ACQUIRE)) {
#if defined(__aarch64__)
        __asm__ volatile("yield" ::: "memory");
#elif defined(__x86_64__)
        __asm__ volatile("pause" ::: "memory");
#endif
    }
}

static inline void spin_unlock(int *lk) {
    __atomic_store_n(lk, 0, __ATOMIC_RELEASE);
}

static uintptr_t dyn_ptr(uint64_t base, uint64_t val) {
    if (!val) return 0;
    return (uintptr_t)(val < base ? base + val : val);
}

static uint32_t elf_hash(const char *s) {
    uint32_t h = 0, g;
    for (; *s; s++) {
        h = (h << 4) + (unsigned char)*s;
        g = h & 0xf0000000U;
        if (g) h ^= g >> 24;
        h &= ~g;
    }
    return h;
}

static uint32_t gnu_hash(const char *s) {
    uint32_t h = 5381U;
    for (; *s; s++) h = (h << 5) + h + (unsigned char)*s;
    return h;
}

static void *lookup_dyn_sym(uint64_t base, const Elf64_Dyn *dyn, const char *name) {
    const Elf64_Sym *symtab = NULL;
    const char *strtab = NULL;
    const uint32_t *sysv = NULL, *gnu = NULL;
    for (; dyn->d_tag != DT_NULL; dyn++) {
        if (dyn->d_tag == DT_SYMTAB) symtab = (const Elf64_Sym *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_HASH) sysv = (const uint32_t *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_GNU_HASH) gnu = (const uint32_t *)dyn_ptr(base, dyn->d_val);
    }
    if (!symtab || !strtab) return NULL;
    if (sysv && sysv[0] > 0 && sysv[1] > 0) {
        const uint32_t *buckets = sysv + 2, *chains = buckets + sysv[0];
        for (uint32_t i = buckets[elf_hash(name) % sysv[0]]; i && i < sysv[1]; i = chains[i]) {
            if (symtab[i].st_shndx != 0 && streq(strtab + symtab[i].st_name, name)) {
                return (void *)(uintptr_t)(base + symtab[i].st_value);
            }
        }
    } else if (gnu && gnu[0] > 0 && gnu[2] > 0) {
        const uint64_t *bloom = (const uint64_t *)(gnu + 4);
        const uint32_t *buckets = (const uint32_t *)(bloom + gnu[2]);
        const uint32_t *chains = buckets + gnu[0];
        uint32_t h = gnu_hash(name), symoff = gnu[1], i = buckets[h % gnu[0]];
        if (i < symoff) return NULL;
        for (;; i++) {
            uint32_t c = chains[i - symoff];
            if ((c | 1U) == (h | 1U) && symtab[i].st_shndx != 0 &&
                streq(strtab + symtab[i].st_name, name)) {
                return (void *)(uintptr_t)(base + symtab[i].st_value);
            }
            if (c & 1U) break;
        }
    }
    return NULL;
}

/* ============================================================================
 * 4. Libc / next-dlsym resolution, errno helper & Layer 2 self-check (.bss)
 * ============================================================================ */

static uintptr_t g_self_base;
static size_t g_page_size;
static int g_init_state; /* 0 = uninit, 1 = initializing, 2 = ready */
static int g_vgbm_inert; /* 1 = completely inert passthrough */

static void *(*g_libc_dlsym)(void *, const char *);
static void *(*g_next_dlsym)(void *, const char *);
static char *(*g_real_getenv)(const char *);
static int *(*g_real_errno_loc)(void);

static int (*g_real_open)(const char *, int, ...);
static int (*g_real_open64)(const char *, int, ...);
static int (*g_real_open_2)(const char *, int);
static int (*g_real_open64_2)(const char *, int);
static int (*g_real_openat)(int, const char *, int, ...);
static int (*g_real_openat64)(int, const char *, int, ...);
static int (*g_real_openat_2)(int, const char *, int);
static int (*g_real_openat64_2)(int, const char *, int);
static int (*g_real_ioctl)(int, unsigned long, ...);
static int (*g_real_close)(int);
static int (*g_real_dup)(int);
static int (*g_real_dup2)(int, int);
static int (*g_real_dup3)(int, int, int);
static int (*g_real_fcntl)(int, int, ...);
static int (*g_real_fcntl64)(int, int, ...);
static int (*g_real_fstat)(int, struct z_kstat *);
static int (*g_real_fstat64)(int, struct z_kstat *);
static int (*g_real_stat)(const char *, struct z_kstat *);
static int (*g_real_stat64)(const char *, struct z_kstat *);
static int (*g_real_fstatat)(int, const char *, struct z_kstat *, int);
static int (*g_real_fstatat64)(int, const char *, struct z_kstat *, int);
static int (*g_real_xstat)(int, const char *, struct z_kstat *);
static int (*g_real_xstat64)(int, const char *, struct z_kstat *);
static int (*g_real_fxstat)(int, int, struct z_kstat *);
static int (*g_real_fxstat64)(int, int, struct z_kstat *);
static int (*g_real_fxstatat)(int, int, const char *, struct z_kstat *, int);
static int (*g_real_fxstatat64)(int, int, const char *, struct z_kstat *, int);

static void set_errno(int err) {
    int *(*loc)(void) = __atomic_load_n(&g_real_errno_loc, __ATOMIC_ACQUIRE);
    if (!loc) loc = __errno_location;
    if (loc) {
        int *p = loc();
        if (p) *p = err;
    }
}

static size_t vgbm_page_size(void) {
    size_t pg = __atomic_load_n(&g_page_size, __ATOMIC_ACQUIRE);
    if (!pg) {
        pg = (size_t)getauxval(AT_PAGESZ);
        if (pg < 4096U || (pg & (pg - 1U)) != 0U) pg = 4096U;
        __atomic_store_n(&g_page_size, pg, __ATOMIC_RELEASE);
    }
    return pg;
}

struct musl_resolve_ctx {
    uint64_t self_base;
    void *dlsym_fn, *getenv_fn, *errno_fn;
    void *open_fn, *openat_fn, *ioctl_fn, *close_fn;
    void *dup_fn, *dup2_fn, *dup3_fn, *fcntl_fn;
    void *fstat_fn, *stat_fn, *fstatat_fn;
    void *fb_dlsym, *fb_getenv, *fb_errno;
    void *fb_open, *fb_openat, *fb_ioctl, *fb_close;
    void *fb_dup, *fb_dup2, *fb_dup3, *fb_fcntl;
    void *fb_fstat, *fb_stat, *fb_fstatat;
};

static int resolve_nonglibc_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    struct musl_resolve_ctx *st = (struct musl_resolve_ctx *)data;
    if (st->self_base && info->dlpi_addr == st->self_base) return 0;
    const Elf64_Dyn *dyn = NULL;
    for (uint16_t i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn *)(uintptr_t)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;
    const char *strtab = NULL, *soname = NULL;
    uint64_t soname_off = (uint64_t)-1;
    for (const Elf64_Dyn *d = dyn; d->d_tag != DT_NULL; d++) {
        if (d->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(info->dlpi_addr, d->d_val);
        else if (d->d_tag == DT_SONAME) soname_off = d->d_val;
    }
    if (strtab && soname_off != (uint64_t)-1) soname = strtab + soname_off;

    void *ds = lookup_dyn_sym(info->dlpi_addr, dyn, "dlsym");
    void *ge = lookup_dyn_sym(info->dlpi_addr, dyn, "getenv");
    void *el = lookup_dyn_sym(info->dlpi_addr, dyn, "__errno_location");
    void *op = lookup_dyn_sym(info->dlpi_addr, dyn, "open");
    void *oa = lookup_dyn_sym(info->dlpi_addr, dyn, "openat");
    void *io = lookup_dyn_sym(info->dlpi_addr, dyn, "ioctl");
    void *cl = lookup_dyn_sym(info->dlpi_addr, dyn, "close");
    void *d1 = lookup_dyn_sym(info->dlpi_addr, dyn, "dup");
    void *d2 = lookup_dyn_sym(info->dlpi_addr, dyn, "dup2");
    void *d3 = lookup_dyn_sym(info->dlpi_addr, dyn, "dup3");
    void *fc = lookup_dyn_sym(info->dlpi_addr, dyn, "fcntl");
    void *fs = lookup_dyn_sym(info->dlpi_addr, dyn, "fstat");
    void *ss = lookup_dyn_sym(info->dlpi_addr, dyn, "stat");
    void *fa = lookup_dyn_sym(info->dlpi_addr, dyn, "fstatat");

    if (has_sub(soname, "libc.musl-") || has_sub(info->dlpi_name, "ld-musl-")) {
        if (ds) st->dlsym_fn = ds;
        if (ge) st->getenv_fn = ge;
        if (el) st->errno_fn = el;
        if (op) st->open_fn = op;
        if (oa) st->openat_fn = oa;
        if (io) st->ioctl_fn = io;
        if (cl) st->close_fn = cl;
        if (d1) st->dup_fn = d1;
        if (d2) st->dup2_fn = d2;
        if (d3) st->dup3_fn = d3;
        if (fc) st->fcntl_fn = fc;
        if (fs) st->fstat_fn = fs;
        if (ss) st->stat_fn = ss;
        if (fa) st->fstatat_fn = fa;
        return (st->dlsym_fn && st->getenv_fn && st->open_fn && st->close_fn) ? 1 : 0;
    }
    if (!st->fb_dlsym && ds) st->fb_dlsym = ds;
    if (!st->fb_getenv && ge) st->fb_getenv = ge;
    if (!st->fb_errno && el) st->fb_errno = el;
    if (!st->fb_open && op) st->fb_open = op;
    if (!st->fb_openat && oa) st->fb_openat = oa;
    if (!st->fb_ioctl && io) st->fb_ioctl = io;
    if (!st->fb_close && cl) st->fb_close = cl;
    if (!st->fb_dup && d1) st->fb_dup = d1;
    if (!st->fb_dup2 && d2) st->fb_dup2 = d2;
    if (!st->fb_dup3 && d3) st->fb_dup3 = d3;
    if (!st->fb_fcntl && fc) st->fb_fcntl = fc;
    if (!st->fb_fstat && fs) st->fb_fstat = fs;
    if (!st->fb_stat && ss) st->fb_stat = ss;
    if (!st->fb_fstatat && fa) st->fb_fstatat = fa;
    return 0;
}

static void resolve_nonglibc_syms(void) {
    if (dlvsym) return;
    if (__atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE)) return;
    Dl_info self_di;
    struct musl_resolve_ctx st;
    z_zero_mem(&self_di, sizeof(self_di));
    z_zero_mem(&st, sizeof(st));
    if (dladdr((void *)resolve_nonglibc_cb, &self_di)) {
        st.self_base = (uint64_t)(uintptr_t)self_di.dli_fbase;
        __atomic_store_n(&g_self_base, (uintptr_t)self_di.dli_fbase, __ATOMIC_RELEASE);
    }
    dl_iterate_phdr(resolve_nonglibc_cb, &st);

#define PICK_MUSL(dst, type, primary, fallback) do { \
    void *_p = (primary) ? (primary) : (fallback); \
    if (_p) __atomic_store_n(&(dst), (type)_p, __ATOMIC_RELEASE); \
} while (0)
    PICK_MUSL(g_libc_dlsym, void *(*)(void *, const char *), st.dlsym_fn, st.fb_dlsym);
    PICK_MUSL(g_real_getenv, char *(*)(const char *), st.getenv_fn, st.fb_getenv);
    PICK_MUSL(g_real_errno_loc, int *(*)(void), st.errno_fn, st.fb_errno);
    PICK_MUSL(g_real_open, int (*)(const char *, int, ...), st.open_fn, st.fb_open);
    PICK_MUSL(g_real_open64, int (*)(const char *, int, ...), st.open_fn, st.fb_open);
    PICK_MUSL(g_real_openat, int (*)(int, const char *, int, ...), st.openat_fn, st.fb_openat);
    PICK_MUSL(g_real_openat64, int (*)(int, const char *, int, ...), st.openat_fn, st.fb_openat);
    PICK_MUSL(g_real_ioctl, int (*)(int, unsigned long, ...), st.ioctl_fn, st.fb_ioctl);
    PICK_MUSL(g_real_close, int (*)(int), st.close_fn, st.fb_close);
    PICK_MUSL(g_real_dup, int (*)(int), st.dup_fn, st.fb_dup);
    PICK_MUSL(g_real_dup2, int (*)(int, int), st.dup2_fn, st.fb_dup2);
    PICK_MUSL(g_real_dup3, int (*)(int, int, int), st.dup3_fn, st.fb_dup3);
    PICK_MUSL(g_real_fcntl, int (*)(int, int, ...), st.fcntl_fn, st.fb_fcntl);
    PICK_MUSL(g_real_fcntl64, int (*)(int, int, ...), st.fcntl_fn, st.fb_fcntl);
    PICK_MUSL(g_real_fstat, int (*)(int, struct z_kstat *), st.fstat_fn, st.fb_fstat);
    PICK_MUSL(g_real_fstat64, int (*)(int, struct z_kstat *), st.fstat_fn, st.fb_fstat);
    PICK_MUSL(g_real_stat, int (*)(const char *, struct z_kstat *), st.stat_fn, st.fb_stat);
    PICK_MUSL(g_real_stat64, int (*)(const char *, struct z_kstat *), st.stat_fn, st.fb_stat);
    PICK_MUSL(g_real_fstatat, int (*)(int, const char *, struct z_kstat *, int), st.fstatat_fn, st.fb_fstatat);
    PICK_MUSL(g_real_fstatat64, int (*)(int, const char *, struct z_kstat *, int), st.fstatat_fn, st.fb_fstatat);
#undef PICK_MUSL
}

__attribute__((noinline))
static void *(*resolve_libc_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = NULL;
    void *(*dvs)(void *, const char *, const char *) = dlvsym;
    if (dvs) {
        fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.34");
#if defined(__aarch64__)
        if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.17");
#elif defined(__x86_64__)
        if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.2.5");
#endif
        if (fn) __atomic_store_n(&g_libc_dlsym, fn, __ATOMIC_RELEASE);
    } else {
        resolve_nonglibc_syms();
        fn = __atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE);
    }
    return fn;
}

static void *(*get_libc_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE);
    return fn ? fn : resolve_libc_dlsym();
}

static void *(*get_next_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_next_dlsym, __ATOMIC_ACQUIRE);
    if (!fn) {
        void *(*libc_fn)(void *, const char *) = get_libc_dlsym();
        if (!libc_fn) return NULL;
        void *next = NULL;
        if (dlvsym) {
            next = libc_fn(RTLD_NEXT, "dlsym");
            if (next) {
                Dl_info self_di, next_di;
                z_zero_mem(&self_di, sizeof(self_di));
                z_zero_mem(&next_di, sizeof(next_di));
                if (dladdr((void *)resolve_libc_dlsym, &self_di) &&
                    dladdr(next, &next_di) &&
                    self_di.dli_fbase == next_di.dli_fbase) {
                    next = NULL;
                }
            }
        }
        if (!next) next = (void *)libc_fn;
        fn = (void *(*)(void *, const char *))next;
        __atomic_store_n(&g_next_dlsym, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

static int path_exists_nofollow(const char *dir, size_t dir_len, const char *name) {
    char buf[4096];
    size_t nlen = z_strlen(name);
    if (dir_len + 1U + nlen + 1U > sizeof(buf)) return 0;
    if (dir_len > 0) z_copy_mem(buf, dir, dir_len);
    buf[dir_len] = '/';
    z_copy_mem(buf + dir_len + 1U, name, nlen + 1U);
    struct z_kstat st;
    z_zero_mem(&st, sizeof(st));
    return z_sys_newfstatat(Z_AT_FDCWD, buf, &st, Z_AT_SYMLINK_NOFOLLOW) == 0;
}

static int self_check_is_chromium_process(void) {
    char exe[4096];
    long n = z_sys_readlinkat(Z_AT_FDCWD, "/proc/self/exe", exe, sizeof(exe) - 1U);
    if (n <= 0 || (size_t)n >= sizeof(exe) - 1U) return 0;
    exe[n] = '\0';

    size_t slash = (size_t)n;
    while (slash > 0 && exe[slash - 1U] != '/') slash--;
    if (slash == 0) return 0;
    const char *base = exe + slash;
    if (streq(base, "chrome_crashpad_handler") ||
        streq(base, "chrome-sandbox") ||
        streq(base, "nacl_helper") ||
        ends_with(base, "crashpad_handler")) {
        return 0;
    }

    size_t dir_len = (slash > 1U) ? (slash - 1U) : 0U;
    return path_exists_nofollow(exe, dir_len, "icudtl.dat") &&
           path_exists_nofollow(exe, dir_len, "resources.pak");
}

static int is_electron_node_env(char *(*ge)(const char *)) {
    if (!ge) return 0;
    const char *v = ge("ELECTRON_RUN_AS_NODE");
    return v != NULL && v[0] != '\0' && !streq(v, "0");
}

__attribute__((constructor))
static void vgbm_ctor(void) {
    if (__atomic_exchange_n(&g_init_state, 1, __ATOMIC_ACQ_REL) != 0) return;

    Dl_info self_di;
    z_zero_mem(&self_di, sizeof(self_di));
    if (dladdr((void *)vgbm_ctor, &self_di) && self_di.dli_fbase) {
        __atomic_store_n(&g_self_base, (uintptr_t)self_di.dli_fbase, __ATOMIC_RELEASE);
    }
    (void)vgbm_page_size();

    if (!dlvsym) {
        resolve_nonglibc_syms();
        __atomic_store_n(&g_vgbm_inert, 1, __ATOMIC_RELEASE);
        __atomic_store_n(&g_init_state, 2, __ATOMIC_RELEASE);
        return;
    }

    void *(*ds)(void *, const char *) = get_libc_dlsym();
    (void)get_next_dlsym();
    if (ds) {
#define RESOLVE_LIBC(dst, type, sym) do { \
    void *_p = ds(RTLD_NEXT, (sym)); \
    if (_p) __atomic_store_n(&(dst), (type)_p, __ATOMIC_RELEASE); \
} while (0)
        RESOLVE_LIBC(g_real_getenv, char *(*)(const char *), "getenv");
        RESOLVE_LIBC(g_real_errno_loc, int *(*)(void), "__errno_location");
        RESOLVE_LIBC(g_real_open, int (*)(const char *, int, ...), "open");
        RESOLVE_LIBC(g_real_open64, int (*)(const char *, int, ...), "open64");
        RESOLVE_LIBC(g_real_open_2, int (*)(const char *, int), "__open_2");
        RESOLVE_LIBC(g_real_open64_2, int (*)(const char *, int), "__open64_2");
        RESOLVE_LIBC(g_real_openat, int (*)(int, const char *, int, ...), "openat");
        RESOLVE_LIBC(g_real_openat64, int (*)(int, const char *, int, ...), "openat64");
        RESOLVE_LIBC(g_real_openat_2, int (*)(int, const char *, int), "__openat_2");
        RESOLVE_LIBC(g_real_openat64_2, int (*)(int, const char *, int), "__openat64_2");
        RESOLVE_LIBC(g_real_ioctl, int (*)(int, unsigned long, ...), "ioctl");
        RESOLVE_LIBC(g_real_close, int (*)(int), "close");
        RESOLVE_LIBC(g_real_dup, int (*)(int), "dup");
        RESOLVE_LIBC(g_real_dup2, int (*)(int, int), "dup2");
        RESOLVE_LIBC(g_real_dup3, int (*)(int, int, int), "dup3");
        RESOLVE_LIBC(g_real_fcntl, int (*)(int, int, ...), "fcntl");
        RESOLVE_LIBC(g_real_fcntl64, int (*)(int, int, ...), "fcntl64");
        RESOLVE_LIBC(g_real_fstat, int (*)(int, struct z_kstat *), "fstat");
        RESOLVE_LIBC(g_real_fstat64, int (*)(int, struct z_kstat *), "fstat64");
        RESOLVE_LIBC(g_real_stat, int (*)(const char *, struct z_kstat *), "stat");
        RESOLVE_LIBC(g_real_stat64, int (*)(const char *, struct z_kstat *), "stat64");
        RESOLVE_LIBC(g_real_fstatat, int (*)(int, const char *, struct z_kstat *, int), "fstatat");
        RESOLVE_LIBC(g_real_fstatat64, int (*)(int, const char *, struct z_kstat *, int), "fstatat64");
        RESOLVE_LIBC(g_real_xstat, int (*)(int, const char *, struct z_kstat *), "__xstat");
        RESOLVE_LIBC(g_real_xstat64, int (*)(int, const char *, struct z_kstat *), "__xstat64");
        RESOLVE_LIBC(g_real_fxstat, int (*)(int, int, struct z_kstat *), "__fxstat");
        RESOLVE_LIBC(g_real_fxstat64, int (*)(int, int, struct z_kstat *), "__fxstat64");
        RESOLVE_LIBC(g_real_fxstatat, int (*)(int, int, const char *, struct z_kstat *, int), "__fxstatat");
        RESOLVE_LIBC(g_real_fxstatat64, int (*)(int, int, const char *, struct z_kstat *, int), "__fxstatat64");
#undef RESOLVE_LIBC
    }

    int inert = 0;
    char *(*ge)(const char *) = __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE);
    if (!ge) {
        inert = 1;
    } else {
        const char *dis = ge("ORONIX_DISABLE_VGBM");
        if (dis && streq(dis, "1")) {
            inert = 1;
        } else if (is_electron_node_env(ge)) {
            inert = 1;
        } else {
            const char *force = ge("ORONIX_VGBM_FORCE_SELF");
            if (!(force && streq(force, "1"))) {
                if (!self_check_is_chromium_process()) inert = 1;
            }
        }
    }

    __atomic_store_n(&g_vgbm_inert, inert, __ATOMIC_RELEASE);
    __atomic_store_n(&g_init_state, 2, __ATOMIC_RELEASE);
}

static int vgbm_active(void) {
    if (!dlvsym) return 0;
    if (__atomic_load_n(&g_init_state, __ATOMIC_ACQUIRE) != 2) return 0;
    if (__atomic_load_n(&g_vgbm_inert, __ATOMIC_ACQUIRE)) return 0;

    char *(*ge)(const char *) = __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE);
    if (ge) {
        const char *dis = ge("ORONIX_DISABLE_VGBM");
        if (dis && streq(dis, "1")) return 0;
        if (is_electron_node_env(ge)) return 0;
    }
    if (z_sys_access(WL_DMABUF_MARKER_PATH, 0) != 0) return 0;
    if (z_sys_access(WL_DMABUF_HEAP_MARKER, 0) != 0) return 0;
    if (z_sys_access(REAL_DRM_RENDER_PATH, 4) == 0) return 0;
    int is_kgsl = (z_sys_access(KGSL_PATH, 0) == 0);
    int is_mali = (!is_kgsl && z_sys_access(MALI_PATH, 0) == 0);
    if (!is_kgsl && !is_mali) return 0;
    if (z_sys_access(DMA_HEAP_PATH, 4) != 0) return 0;
    return 1;
}

static int vgbm_is_mali(void) {
    return (z_sys_access(KGSL_PATH, 0) != 0) && (z_sys_access(MALI_PATH, 0) == 0);
}

/* ============================================================================
 * 5. Explicit tracked Virtual DRM render node FD table (zero dma_heap collision)
 * ============================================================================ */

#define VDRM_FD_BITS_MAX 4096
#define VDRM_FD_OVF_MAX  64

static int g_vdrm_fd_lock;
static uint64_t g_vdrm_fd_bits[VDRM_FD_BITS_MAX / 64];
static int g_vdrm_fd_ovf[VDRM_FD_OVF_MAX];
static int g_vdrm_fd_ovf_cnt;
static int g_vdrm_fd_total;

__attribute__((noinline))
static void vdrm_fd_add(int fd) {
    if (fd < 0) return;
    spin_lock(&g_vdrm_fd_lock);
    if (fd < VDRM_FD_BITS_MAX) {
        uint64_t mask = 1ULL << (fd & 63);
        if ((g_vdrm_fd_bits[fd >> 6] & mask) == 0ULL) {
            g_vdrm_fd_bits[fd >> 6] |= mask;
            __atomic_fetch_add(&g_vdrm_fd_total, 1, __ATOMIC_RELEASE);
        }
    } else {
        int found = 0;
        for (int i = 0; i < g_vdrm_fd_ovf_cnt; i++) {
            if (g_vdrm_fd_ovf[i] == fd) { found = 1; break; }
        }
        if (!found && g_vdrm_fd_ovf_cnt < VDRM_FD_OVF_MAX) {
            g_vdrm_fd_ovf[g_vdrm_fd_ovf_cnt++] = fd;
            __atomic_fetch_add(&g_vdrm_fd_total, 1, __ATOMIC_RELEASE);
        }
    }
    spin_unlock(&g_vdrm_fd_lock);
}

__attribute__((noinline))
static void vdrm_fd_del(int fd) {
    if (fd < 0 || __atomic_load_n(&g_vdrm_fd_total, __ATOMIC_ACQUIRE) == 0) return;
    spin_lock(&g_vdrm_fd_lock);
    if (fd < VDRM_FD_BITS_MAX) {
        uint64_t mask = 1ULL << (fd & 63);
        if ((g_vdrm_fd_bits[fd >> 6] & mask) != 0ULL) {
            g_vdrm_fd_bits[fd >> 6] &= ~mask;
            __atomic_fetch_sub(&g_vdrm_fd_total, 1, __ATOMIC_RELEASE);
        }
    } else {
        for (int i = 0; i < g_vdrm_fd_ovf_cnt; i++) {
            if (g_vdrm_fd_ovf[i] == fd) {
                g_vdrm_fd_ovf[i] = g_vdrm_fd_ovf[--g_vdrm_fd_ovf_cnt];
                __atomic_fetch_sub(&g_vdrm_fd_total, 1, __ATOMIC_RELEASE);
                break;
            }
        }
    }
    spin_unlock(&g_vdrm_fd_lock);
}

__attribute__((noinline))
static int is_vdrm_fd(int fd) {
    if (fd < 0 || __atomic_load_n(&g_vdrm_fd_total, __ATOMIC_ACQUIRE) == 0) return 0;
    spin_lock(&g_vdrm_fd_lock);
    int found = 0;
    if (fd < VDRM_FD_BITS_MAX) {
        found = ((g_vdrm_fd_bits[fd >> 6] & (1ULL << (fd & 63))) != 0ULL);
    } else {
        for (int i = 0; i < g_vdrm_fd_ovf_cnt; i++) {
            if (g_vdrm_fd_ovf[i] == fd) { found = 1; break; }
        }
    }
    spin_unlock(&g_vdrm_fd_lock);
    return found;
}

static int vdrm_lookup_cap(uint64_t cap, uint64_t *out) {
    switch (cap) {
        case 1ULL:    /* DRM_CAP_DUMB_BUFFER */
            *out = 0ULL;
            return 1;
        case 5ULL:    /* DRM_CAP_PRIME (IMPORT | EXPORT) */
            *out = 3ULL;
            return 1;
        case 6ULL:    /* DRM_CAP_TIMESTAMP_MONOTONIC */
            *out = 1ULL;
            return 1;
        case 0x10ULL: /* DRM_CAP_ADDFB2_MODIFIERS */
            *out = 1ULL;
            return 1;
        case 0x13ULL: /* DRM_CAP_SYNCOBJ */
            *out = 0ULL;
            return 1;
        default:
            return 0;
    }
}

/* ============================================================================
 * 6. Async-signal-safe open/openat/ioctl/close/dup/fcntl/fstat/stat implementations
 * ============================================================================ */

static int vdrm_try_open(const char *path, int flags) {
    if (!path || path[0] != '/' || path[1] != 'd') return -2;
    if (!streq(path, VDRM_NODE_PATH) || !vgbm_active()) return -2;
    int keep = flags & (Z_O_CLOEXEC | Z_O_NONBLOCK);
    int acc = flags & Z_O_ACCMODE;
    long fd;
    do {
        fd = z_sys_openat(Z_AT_FDCWD, "/dev/null", acc | keep, 0);
    } while (fd == -Z_EINTR);
    if (fd < 0 && acc != Z_O_RDONLY) {
        do {
            fd = z_sys_openat(Z_AT_FDCWD, "/dev/null", Z_O_RDONLY | keep, 0);
        } while (fd == -Z_EINTR);
    }
    if (fd < 0) {
        set_errno((int)(-fd));
        return -1;
    }
    vdrm_fd_add((int)fd);
    return (int)fd;
}

static void fill_vdrm_stat(struct z_kstat *st) {
    st->st_ino = Z_VDRM_SYNTH_INO;
    st->st_mode = Z_S_IFCHR | 0660U;
    st->st_nlink = 1U;
    st->st_rdev = Z_VDRM_RDEV;
    st->st_size = 0;
    st->st_blksize = 4096;
    st->st_blocks = 0;
}

static void copy_drm_str(char *dst, size_t *len_io, const char *src, size_t src_len) {
    size_t cap = *len_io;
    *len_io = src_len;
    if (!dst || cap == 0) return;
    size_t n = src_len < cap ? src_len : cap;
    z_copy_mem(dst, src, n);
}

static int open_common_impl(const char *path, int flags, int has_mode, unsigned int mode, int is64) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn)(const char *, int, ...) = __atomic_load_n(is64 ? &g_real_open64 : &g_real_open, __ATOMIC_ACQUIRE);
    if (!fn) fn = __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE);
    int r;
    if (fn) {
        r = has_mode ? fn(path, flags, mode) : fn(path, flags);
    } else {
        long sr = z_sys_openat(Z_AT_FDCWD, path, flags, has_mode ? mode : 0U);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (r >= 0) vdrm_fd_del(r);
    return r;
}

static int open_2_impl(const char *path, int flags, int is64) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn2)(const char *, int) = __atomic_load_n(is64 ? &g_real_open64_2 : &g_real_open_2, __ATOMIC_ACQUIRE);
    int r;
    if (fn2) {
        r = fn2(path, flags);
    } else {
        int (*fn)(const char *, int, ...) = __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE);
        if (fn) {
            r = fn(path, flags);
        } else {
            long sr = z_sys_openat(Z_AT_FDCWD, path, flags, 0U);
            if (sr < 0) { set_errno((int)(-sr)); return -1; }
            r = (int)sr;
        }
    }
    if (r >= 0) vdrm_fd_del(r);
    return r;
}

static int openat_common_impl(int dirfd, const char *path, int flags, int has_mode, unsigned int mode, int is64) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn)(int, const char *, int, ...) =
        __atomic_load_n(is64 ? &g_real_openat64 : &g_real_openat, __ATOMIC_ACQUIRE);
    if (!fn) fn = __atomic_load_n(&g_real_openat, __ATOMIC_ACQUIRE);
    int r;
    if (fn) {
        r = has_mode ? fn(dirfd, path, flags, mode) : fn(dirfd, path, flags);
    } else {
        long sr = z_sys_openat(dirfd, path, flags, has_mode ? mode : 0U);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (r >= 0) vdrm_fd_del(r);
    return r;
}

static int openat_2_impl(int dirfd, const char *path, int flags, int is64) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn2)(int, const char *, int) =
        __atomic_load_n(is64 ? &g_real_openat64_2 : &g_real_openat_2, __ATOMIC_ACQUIRE);
    int r;
    if (fn2) {
        r = fn2(dirfd, path, flags);
    } else {
        int (*fn)(int, const char *, int, ...) = __atomic_load_n(&g_real_openat, __ATOMIC_ACQUIRE);
        if (fn) {
            r = fn(dirfd, path, flags);
        } else {
            long sr = z_sys_openat(dirfd, path, flags, 0U);
            if (sr < 0) { set_errno((int)(-sr)); return -1; }
            r = (int)sr;
        }
    }
    if (r >= 0) vdrm_fd_del(r);
    return r;
}

static int ioctl_impl(int fd, unsigned long req, void *arg) {
    if (is_vdrm_fd(fd)) {
        uint32_t cmd = (uint32_t)req;
        if (cmd == Z_DRM_IOCTL_VERSION) {
            if (!arg) { set_errno(Z_EFAULT); return -1; }
            struct z_drm_version_ioc *v = (struct z_drm_version_ioc *)arg;
            int mali = vgbm_is_mali();
            v->version_major = 1;
            v->version_minor = mali ? 2 : 10;
            v->version_patchlevel = 0;
            copy_drm_str(v->name, &v->name_len, mali ? "panfrost" : "msm", mali ? 8U : 3U);
            copy_drm_str(v->date, &v->date_len, "20240101", 8U);
            copy_drm_str(v->desc, &v->desc_len, "Oronix Virtual DRM", 18U);
            return 0;
        }
        if (cmd == Z_DRM_IOCTL_GET_CAP) {
            if (!arg) { set_errno(Z_EFAULT); return -1; }
            struct z_drm_get_cap_ioc *c = (struct z_drm_get_cap_ioc *)arg;
            uint64_t val = 0ULL;
            if (!vdrm_lookup_cap(c->capability, &val)) {
                set_errno(Z_EINVAL);
                return -1;
            }
            c->value = val;
            return 0;
        }
        if (((cmd >> 8) & 0xFFU) == 0x64U) {
            set_errno(Z_ENOTTY);
            return -1;
        }
    }
    int (*real_fn)(int, unsigned long, ...) = __atomic_load_n(&g_real_ioctl, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(fd, req, arg);
    long r = z_sys_ioctl(fd, req, arg);
    if (r < 0) { set_errno((int)(-r)); return -1; }
    return (int)r;
}

static int close_impl(int fd) {
    /* Unregister BEFORE real close so another thread reusing fd cannot inherit vdrm state. */
    vdrm_fd_del(fd);
    int (*real_fn)(int) = __atomic_load_n(&g_real_close, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(fd);
    long r = z_sys_close(fd);
    if (r < 0) { set_errno((int)(-r)); return -1; }
    return (int)r;
}

static int dup_impl(int oldfd) {
    int was_vdrm = is_vdrm_fd(oldfd);
    int (*real_fn)(int) = __atomic_load_n(&g_real_dup, __ATOMIC_ACQUIRE);
    int r;
    if (real_fn) {
        r = real_fn(oldfd);
    } else {
        long sr = z_sys_dup(oldfd);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (r >= 0) {
        if (was_vdrm) vdrm_fd_add(r);
        else vdrm_fd_del(r);
    }
    return r;
}

static int dup2_impl(int oldfd, int newfd) {
    if (oldfd == newfd) {
        int (*real_fn)(int, int) = __atomic_load_n(&g_real_dup2, __ATOMIC_ACQUIRE);
        if (real_fn) return real_fn(oldfd, newfd);
        long sr = z_sys_dup2(oldfd, newfd);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        return (int)sr;
    }
    int was_vdrm = is_vdrm_fd(oldfd);
    int (*real_fn)(int, int) = __atomic_load_n(&g_real_dup2, __ATOMIC_ACQUIRE);
    int r;
    if (real_fn) {
        r = real_fn(oldfd, newfd);
    } else {
        long sr = z_sys_dup2(oldfd, newfd);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (r >= 0) {
        if (was_vdrm) vdrm_fd_add(r);
        else vdrm_fd_del(r);
    }
    return r;
}

static int dup3_impl(int oldfd, int newfd, int flags) {
    int was_vdrm = is_vdrm_fd(oldfd);
    int (*real_fn)(int, int, int) = __atomic_load_n(&g_real_dup3, __ATOMIC_ACQUIRE);
    int r;
    if (real_fn) {
        r = real_fn(oldfd, newfd, flags);
    } else {
        long sr = z_sys_dup3(oldfd, newfd, flags);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (r >= 0) {
        if (was_vdrm) vdrm_fd_add(r);
        else vdrm_fd_del(r);
    }
    return r;
}

static int fcntl_needs_arg(int cmd) {
    switch (cmd) {
        case Z_F_GETFD:
        case Z_F_GETFL:
        case Z_F_GETOWN:
        case Z_F_GETSIG:
        case Z_F_GETLEASE:
        case Z_F_GETPIPE_SZ:
        case Z_F_GET_SEALS:
            return 0;
        default:
            return 1;
    }
}

static int fcntl_impl(int fd, int cmd, int has_arg, long arg, int is64) {
    int is_dup = (cmd == Z_F_DUPFD || cmd == Z_F_DUPFD_CLOEXEC);
    int was_vdrm = is_dup ? is_vdrm_fd(fd) : 0;
    int (*real_fn)(int, int, ...) = __atomic_load_n(is64 ? &g_real_fcntl64 : &g_real_fcntl, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_fcntl, __ATOMIC_ACQUIRE);
    int r;
    if (real_fn) {
        r = has_arg ? real_fn(fd, cmd, arg) : real_fn(fd, cmd);
    } else {
        long sr = z_sys_fcntl(fd, cmd, has_arg ? arg : 0L);
        if (sr < 0) { set_errno((int)(-sr)); return -1; }
        r = (int)sr;
    }
    if (is_dup && r >= 0) {
        if (was_vdrm) vdrm_fd_add(r);
        else vdrm_fd_del(r);
    }
    return r;
}

static int fstat_impl(int fd, struct z_kstat *st, int is64) {
    if (is_vdrm_fd(fd)) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_fstat(fd, st);
        fill_vdrm_stat(st);
        return 0;
    }
    int (*real_fn)(int, struct z_kstat *) =
        __atomic_load_n(is64 ? &g_real_fstat64 : &g_real_fstat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_fstat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(fd, st);
    long sr = z_sys_fstat(fd, st);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

static int stat_impl(const char *path, struct z_kstat *st, int is64) {
    if (path && path[0] == '/' && path[1] == 'd' && streq(path, VDRM_NODE_PATH) && vgbm_active()) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_newfstatat(Z_AT_FDCWD, "/dev/null", st, 0);
        fill_vdrm_stat(st);
        return 0;
    }
    int (*real_fn)(const char *, struct z_kstat *) =
        __atomic_load_n(is64 ? &g_real_stat64 : &g_real_stat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_stat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(path, st);
    long sr = z_sys_newfstatat(Z_AT_FDCWD, path, st, 0);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

static int fstatat_impl(int dirfd, const char *path, struct z_kstat *st, int flags, int is64) {
    if (path && path[0] == '/' && path[1] == 'd' && streq(path, VDRM_NODE_PATH) && vgbm_active()) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_newfstatat(Z_AT_FDCWD, "/dev/null", st, 0);
        fill_vdrm_stat(st);
        return 0;
    }
    if (path && path[0] == '\0' && (flags & Z_AT_EMPTY_PATH) && is_vdrm_fd(dirfd)) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_fstat(dirfd, st);
        fill_vdrm_stat(st);
        return 0;
    }
    int (*real_fn)(int, const char *, struct z_kstat *, int) =
        __atomic_load_n(is64 ? &g_real_fstatat64 : &g_real_fstatat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_fstatat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(dirfd, path, st, flags);
    long sr = z_sys_newfstatat(dirfd, path, st, flags);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

static int xstat_impl(int ver, const char *path, struct z_kstat *st, int is64) {
    if (ver == Z_STAT_VER && path && path[0] == '/' && path[1] == 'd' &&
        streq(path, VDRM_NODE_PATH) && vgbm_active()) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_newfstatat(Z_AT_FDCWD, "/dev/null", st, 0);
        fill_vdrm_stat(st);
        return 0;
    }
    int (*real_fn)(int, const char *, struct z_kstat *) =
        __atomic_load_n(is64 ? &g_real_xstat64 : &g_real_xstat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_xstat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(ver, path, st);
    if (ver != Z_STAT_VER) { set_errno(Z_EINVAL); return -1; }
    long sr = z_sys_newfstatat(Z_AT_FDCWD, path, st, 0);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

static int fxstat_impl(int ver, int fd, struct z_kstat *st, int is64) {
    if (ver == Z_STAT_VER && is_vdrm_fd(fd)) {
        if (!st) { set_errno(Z_EFAULT); return -1; }
        z_zero_mem(st, sizeof(*st));
        (void)z_sys_fstat(fd, st);
        fill_vdrm_stat(st);
        return 0;
    }
    int (*real_fn)(int, int, struct z_kstat *) =
        __atomic_load_n(is64 ? &g_real_fxstat64 : &g_real_fxstat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_fxstat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(ver, fd, st);
    if (ver != Z_STAT_VER) { set_errno(Z_EINVAL); return -1; }
    long sr = z_sys_fstat(fd, st);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

static int fxstatat_impl(int ver, int dirfd, const char *path, struct z_kstat *st, int flags, int is64) {
    if (ver == Z_STAT_VER) {
        if (path && path[0] == '/' && path[1] == 'd' &&
            streq(path, VDRM_NODE_PATH) && vgbm_active()) {
            if (!st) { set_errno(Z_EFAULT); return -1; }
            z_zero_mem(st, sizeof(*st));
            (void)z_sys_newfstatat(Z_AT_FDCWD, "/dev/null", st, 0);
            fill_vdrm_stat(st);
            return 0;
        }
        if (path && path[0] == '\0' && (flags & Z_AT_EMPTY_PATH) && is_vdrm_fd(dirfd)) {
            if (!st) { set_errno(Z_EFAULT); return -1; }
            z_zero_mem(st, sizeof(*st));
            (void)z_sys_fstat(dirfd, st);
            fill_vdrm_stat(st);
            return 0;
        }
    }
    int (*real_fn)(int, int, const char *, struct z_kstat *, int) =
        __atomic_load_n(is64 ? &g_real_fxstatat64 : &g_real_fxstatat, __ATOMIC_ACQUIRE);
    if (!real_fn) real_fn = __atomic_load_n(&g_real_fxstatat, __ATOMIC_ACQUIRE);
    if (real_fn) return real_fn(ver, dirfd, path, st, flags);
    if (ver != Z_STAT_VER) { set_errno(Z_EINVAL); return -1; }
    long sr = z_sys_newfstatat(dirfd, path, st, flags);
    if (sr < 0) { set_errno((int)(-sr)); return -1; }
    return 0;
}

/* ============================================================================
 * 7. Virtual libdrm (exact upstream xf86drm.h ABI, zero .data relocations)
 * ============================================================================ */

#define Z_DRM_NODE_RENDER              2
#define Z_DRM_BUS_PLATFORM             2
#define Z_DRM_PLATFORM_DEVICE_NAME_LEN 512

typedef struct {
    char fullname[Z_DRM_PLATFORM_DEVICE_NAME_LEN];
} z_drmPlatformBusInfo;

typedef struct {
    char **compatible;
} z_drmPlatformDeviceInfo;

typedef struct {
    char **nodes;
    int available_nodes;
    int bustype;
    union {
        void *pci;
        void *usb;
        z_drmPlatformBusInfo *platform;
        void *host1x;
    } businfo;
    union {
        void *pci;
        void *usb;
        z_drmPlatformDeviceInfo *platform;
        void *host1x;
    } deviceinfo;
} z_drmDevice;

typedef struct {
    int version_major;
    int version_minor;
    int version_patchlevel;
    int name_len;
    char *name;
    int date_len;
    char *date;
    int desc_len;
    char *desc;
} z_drmVersion;

_Static_assert(sizeof(z_drmPlatformBusInfo) == 512, "drmPlatformBusInfo size == 512");
_Static_assert(sizeof(z_drmDevice) == 32, "drmDevice LP64 size");
_Static_assert(sizeof(z_drmVersion) == 56, "drmVersion LP64 size");

/* Pure .bss virtual DRM static metadata (initialized lazily under spinlock). */
static int g_vdrm_meta_lock;
static int g_vdrm_meta_ready;
static char g_vdrm_node_buf[32];
static char *g_vdrm_nodes[3];
static char g_vdrm_compat_msm_buf[16];
static char *g_vdrm_compat_msm[2];
static z_drmPlatformBusInfo g_vdrm_bus_msm;
static z_drmPlatformDeviceInfo g_vdrm_devinfo_msm;
static z_drmDevice g_vdrm_device_msm;

static char g_vdrm_compat_pan_buf[16];
static char *g_vdrm_compat_pan[2];
static z_drmPlatformBusInfo g_vdrm_bus_pan;
static z_drmPlatformDeviceInfo g_vdrm_devinfo_pan;
static z_drmDevice g_vdrm_device_pan;

static char g_vdrm_name_msm[8];
static char g_vdrm_name_pan[16];
static char g_vdrm_date_buf[16];
static char g_vdrm_desc_buf[32];
static z_drmVersion g_vdrm_version_msm;
static z_drmVersion g_vdrm_version_pan;

static void vdrm_ensure_meta(void) {
    if (__atomic_load_n(&g_vdrm_meta_ready, __ATOMIC_ACQUIRE)) return;
    spin_lock(&g_vdrm_meta_lock);
    if (!g_vdrm_meta_ready) {
        z_copy_mem(g_vdrm_node_buf, VDRM_NODE_PATH, sizeof(VDRM_NODE_PATH));
        g_vdrm_nodes[0] = NULL;
        g_vdrm_nodes[1] = NULL;
        g_vdrm_nodes[2] = g_vdrm_node_buf;

        z_copy_mem(g_vdrm_compat_msm_buf, "qcom,adreno", sizeof("qcom,adreno"));
        g_vdrm_compat_msm[0] = g_vdrm_compat_msm_buf;
        g_vdrm_compat_msm[1] = NULL;
        z_copy_mem(g_vdrm_bus_msm.fullname, "/soc/qcom,kgsl-3d0", sizeof("/soc/qcom,kgsl-3d0"));
        g_vdrm_devinfo_msm.compatible = g_vdrm_compat_msm;
        g_vdrm_device_msm.nodes = g_vdrm_nodes;
        g_vdrm_device_msm.available_nodes = (1 << Z_DRM_NODE_RENDER);
        g_vdrm_device_msm.bustype = Z_DRM_BUS_PLATFORM;
        g_vdrm_device_msm.businfo.platform = &g_vdrm_bus_msm;
        g_vdrm_device_msm.deviceinfo.platform = &g_vdrm_devinfo_msm;

        z_copy_mem(g_vdrm_compat_pan_buf, "arm,mali", sizeof("arm,mali"));
        g_vdrm_compat_pan[0] = g_vdrm_compat_pan_buf;
        g_vdrm_compat_pan[1] = NULL;
        z_copy_mem(g_vdrm_bus_pan.fullname, "/soc/mali0", sizeof("/soc/mali0"));
        g_vdrm_devinfo_pan.compatible = g_vdrm_compat_pan;
        g_vdrm_device_pan.nodes = g_vdrm_nodes;
        g_vdrm_device_pan.available_nodes = (1 << Z_DRM_NODE_RENDER);
        g_vdrm_device_pan.bustype = Z_DRM_BUS_PLATFORM;
        g_vdrm_device_pan.businfo.platform = &g_vdrm_bus_pan;
        g_vdrm_device_pan.deviceinfo.platform = &g_vdrm_devinfo_pan;

        z_copy_mem(g_vdrm_name_msm, "msm", 4U);
        z_copy_mem(g_vdrm_name_pan, "panfrost", 9U);
        z_copy_mem(g_vdrm_date_buf, "20240101", 9U);
        z_copy_mem(g_vdrm_desc_buf, "Oronix Virtual DRM", 19U);

        g_vdrm_version_msm.version_major = 1;
        g_vdrm_version_msm.version_minor = 10;
        g_vdrm_version_msm.version_patchlevel = 0;
        g_vdrm_version_msm.name_len = 3;
        g_vdrm_version_msm.name = g_vdrm_name_msm;
        g_vdrm_version_msm.date_len = 8;
        g_vdrm_version_msm.date = g_vdrm_date_buf;
        g_vdrm_version_msm.desc_len = 18;
        g_vdrm_version_msm.desc = g_vdrm_desc_buf;

        g_vdrm_version_pan.version_major = 1;
        g_vdrm_version_pan.version_minor = 2;
        g_vdrm_version_pan.version_patchlevel = 0;
        g_vdrm_version_pan.name_len = 8;
        g_vdrm_version_pan.name = g_vdrm_name_pan;
        g_vdrm_version_pan.date_len = 8;
        g_vdrm_version_pan.date = g_vdrm_date_buf;
        g_vdrm_version_pan.desc_len = 18;
        g_vdrm_version_pan.desc = g_vdrm_desc_buf;

        __atomic_store_n(&g_vdrm_meta_ready, 1, __ATOMIC_RELEASE);
    }
    spin_unlock(&g_vdrm_meta_lock);
}

static z_drmDevice *vdrm_active_device(void) {
    vdrm_ensure_meta();
    return vgbm_is_mali() ? &g_vdrm_device_pan : &g_vdrm_device_msm;
}

static z_drmVersion *vdrm_active_version(void) {
    vdrm_ensure_meta();
    return vgbm_is_mali() ? &g_vdrm_version_pan : &g_vdrm_version_msm;
}

static int is_vdrm_device_ptr(const z_drmDevice *d) {
    return d == &g_vdrm_device_msm || d == &g_vdrm_device_pan;
}

static int is_mesa_caller(void *ret_addr) {
    Dl_info di;
    z_zero_mem(&di, sizeof(di));
    if (!ret_addr || !dladdr(ret_addr, &di) || !di.dli_fname) return 0;
    return has_sub(di.dli_fname, "libEGL_mesa") ||
           has_sub(di.dli_fname, "libGLX_mesa") ||
           has_sub(di.dli_fname, "libgallium") ||
           has_sub(di.dli_fname, "libvulkan_") ||
           has_sub(di.dli_fname, "libmesa") ||
           has_sub(di.dli_fname, "libgbm") ||
           has_sub(di.dli_fname, "/dri/");
}

/* Allocate from the guest's active default allocator (PartitionAlloc/tcmalloc/glibc)
 * so the caller's free() matches the exact heap that produced this string. */
static char *z_guest_strdup(const char *s) {
    void *(*ds)(void *, const char *) = get_libc_dlsym();
    if (!ds || !s) return NULL;
    void *(*fn_malloc)(size_t) = (void *(*)(size_t))ds(RTLD_DEFAULT, "malloc");
    if (!fn_malloc) fn_malloc = (void *(*)(size_t))ds(RTLD_NEXT, "malloc");
    if (!fn_malloc) return NULL;
    size_t n = z_strlen(s);
    char *p = (char *)fn_malloc(n + 1U);
    if (!p) return NULL;
    z_copy_mem(p, s, n + 1U);
    return p;
}

__attribute__((noinline))
static void *vgbm_resolve_next(void **slot, const char *sym) {
    void *fn = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (!fn) {
        void *(*ds)(void *, const char *) = get_libc_dlsym();
        if (ds) {
            fn = ds(RTLD_NEXT, sym);
            if (fn) __atomic_store_n(slot, fn, __ATOMIC_RELEASE);
        }
    }
    return fn;
}

#define VGBM_RESOLVE_NEXT(cache, fntype, sym) ((fntype)vgbm_resolve_next(&(cache), (sym)))

/* Cached passthrough function pointers for real libdrm (void * for strict aliasing) */
static void *g_real_drmGetDevices2;
static void *g_real_drmGetDevices;
static void *g_real_drmGetDevice2;
static void *g_real_drmGetDevice;
static void *g_real_drmFreeDevice;
static void *g_real_drmFreeDevices;
static void *g_real_drmGetVersion;
static void *g_real_drmFreeVersion;
static void *g_real_drmGetNodeTypeFromFd;
static void *g_real_drmGetRenderDeviceNameFromFd;
static void *g_real_drmGetDeviceNameFromFd2;
static void *g_real_drmGetDeviceNameFromFd;
static void *g_real_drmGetCap;

static int drmGetDevices2_core(uint32_t flags, z_drmDevice **devices, int max_devices, void *caller) {
    int (*real_fn)(uint32_t, z_drmDevice **, int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDevices2, int (*)(uint32_t, z_drmDevice **, int), "drmGetDevices2");
    int r = real_fn ? real_fn(flags, devices, max_devices) : -Z_EACCES;
    if (r > 0) return r;
    if (vgbm_active() && !is_mesa_caller(caller)) {
        if (!devices || max_devices <= 0) return 1;
        devices[0] = vdrm_active_device();
        return 1;
    }
    return r;
}

static int drmGetDevices2_sym(uint32_t flags, z_drmDevice **devices, int max_devices) {
    return drmGetDevices2_core(flags, devices, max_devices, __builtin_return_address(0));
}

static int drmGetDevices_core(z_drmDevice **devices, int max_devices, void *caller) {
    int (*real_fn)(z_drmDevice **, int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDevices, int (*)(z_drmDevice **, int), "drmGetDevices");
    int r = real_fn ? real_fn(devices, max_devices) : -Z_EACCES;
    if (r > 0) return r;
    if (vgbm_active() && !is_mesa_caller(caller)) {
        if (!devices || max_devices <= 0) return 1;
        devices[0] = vdrm_active_device();
        return 1;
    }
    return r;
}

static int drmGetDevices_sym(z_drmDevice **devices, int max_devices) {
    return drmGetDevices_core(devices, max_devices, __builtin_return_address(0));
}

static int drmGetDevice2_impl(int fd, uint32_t flags, z_drmDevice **device) {
    if (is_vdrm_fd(fd)) {
        if (device) *device = vdrm_active_device();
        return 0;
    }
    int (*real_fn)(int, uint32_t, z_drmDevice **) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDevice2, int (*)(int, uint32_t, z_drmDevice **), "drmGetDevice2");
    return real_fn ? real_fn(fd, flags, device) : -Z_EINVAL;
}

static int drmGetDevice_impl(int fd, z_drmDevice **device) {
    if (is_vdrm_fd(fd)) {
        if (device) *device = vdrm_active_device();
        return 0;
    }
    int (*real_fn)(int, z_drmDevice **) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDevice, int (*)(int, z_drmDevice **), "drmGetDevice");
    return real_fn ? real_fn(fd, device) : -Z_EINVAL;
}

static void drmFreeDevice_impl(z_drmDevice **device) {
    if (!device || !*device) return;
    if (is_vdrm_device_ptr(*device)) {
        *device = NULL;
        return;
    }
    void (*real_fn)(z_drmDevice **) =
        VGBM_RESOLVE_NEXT(g_real_drmFreeDevice, void (*)(z_drmDevice **), "drmFreeDevice");
    if (real_fn) real_fn(device);
}

static void drmFreeDevices_impl(z_drmDevice **devices, int count) {
    if (!devices || count <= 0) return;
    int has_vdrm = 0;
    for (int i = 0; i < count; i++) {
        if (is_vdrm_device_ptr(devices[i])) {
            devices[i] = NULL;
            has_vdrm = 1;
        }
    }
    if (!has_vdrm) {
        void (*real_fn)(z_drmDevice **, int) =
            VGBM_RESOLVE_NEXT(g_real_drmFreeDevices, void (*)(z_drmDevice **, int), "drmFreeDevices");
        if (real_fn) {
            real_fn(devices, count);
            return;
        }
    }
    for (int i = 0; i < count; i++) {
        if (devices[i]) drmFreeDevice_impl(&devices[i]);
    }
}

static z_drmVersion *drmGetVersion_impl(int fd) {
    if (is_vdrm_fd(fd)) return vdrm_active_version();
    z_drmVersion *(*real_fn)(int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetVersion, z_drmVersion *(*)(int), "drmGetVersion");
    return real_fn ? real_fn(fd) : NULL;
}

static void drmFreeVersion_impl(z_drmVersion *v) {
    if (!v || v == &g_vdrm_version_msm || v == &g_vdrm_version_pan) return;
    void (*real_fn)(z_drmVersion *) =
        VGBM_RESOLVE_NEXT(g_real_drmFreeVersion, void (*)(z_drmVersion *), "drmFreeVersion");
    if (real_fn) real_fn(v);
}

static int drmGetNodeTypeFromFd_impl(int fd) {
    if (is_vdrm_fd(fd)) return Z_DRM_NODE_RENDER;
    int (*real_fn)(int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetNodeTypeFromFd, int (*)(int), "drmGetNodeTypeFromFd");
    return real_fn ? real_fn(fd) : -1;
}

static char *drmGetRenderDeviceNameFromFd_impl(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    char *(*real_fn)(int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetRenderDeviceNameFromFd, char *(*)(int), "drmGetRenderDeviceNameFromFd");
    return real_fn ? real_fn(fd) : NULL;
}

static char *drmGetDeviceNameFromFd2_impl(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    char *(*real_fn)(int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDeviceNameFromFd2, char *(*)(int), "drmGetDeviceNameFromFd2");
    return real_fn ? real_fn(fd) : NULL;
}

static char *drmGetDeviceNameFromFd_impl(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    char *(*real_fn)(int) =
        VGBM_RESOLVE_NEXT(g_real_drmGetDeviceNameFromFd, char *(*)(int), "drmGetDeviceNameFromFd");
    return real_fn ? real_fn(fd) : NULL;
}

static int drmGetCap_impl(int fd, uint64_t capability, uint64_t *value) {
    if (is_vdrm_fd(fd)) {
        if (!value) return -Z_EINVAL;
        uint64_t val = 0ULL;
        if (!vdrm_lookup_cap(capability, &val)) return -Z_EINVAL;
        *value = val;
        return 0;
    }
    int (*real_fn)(int, uint64_t, uint64_t *) =
        VGBM_RESOLVE_NEXT(g_real_drmGetCap, int (*)(int, uint64_t, uint64_t *), "drmGetCap");
    return real_fn ? real_fn(fd, capability, value) : -Z_EINVAL;
}

/* ============================================================================
 * 8. Virtual GBM (exact upstream Mesa gbm.h ABI, hardened validation & pools)
 * ============================================================================ */

#define VGBM_DEV_MAGIC          0x4F524F4E47424D31ULL
#define VGBM_BO_MAGIC           0x4F524F4E47424D32ULL
#define VGBM_MAP_MAGIC          0x4F524F4E47424D33ULL
#define VGBM_MAX_DEVS           16
#define VGBM_MAX_BOS            256
#define VGBM_MAX_MAPS           64
#define VGBM_MAX_DEV_OVF        64
#define VGBM_MAX_BO_OVF         512
#define VGBM_MAX_MAP_OVF        128

#define Z_DRM_MOD_LINEAR        0ULL
#define Z_DRM_MOD_INVALID       0x00ffffffffffffffULL
#define Z_GBM_USE_PROTECTED     (1U << 5)
#define Z_GBM_TRANSFER_READ     (1U << 0)
#define Z_GBM_TRANSFER_WRITE    (1U << 1)
#define Z_GBM_IMPORT_FD         0x5503U
#define Z_GBM_IMPORT_FD_MODIFIER 0x5504U

#define Z_DRM_FMT_R8            0x20203852U
#define Z_DRM_FMT_GR88          0x38385247U
#define Z_DRM_FMT_RG88          0x38384752U
#define Z_DRM_FMT_RGB565        0x36314752U
#define Z_DRM_FMT_BGR565        0x36314742U
#define Z_DRM_FMT_XRGB8888      0x34325258U
#define Z_DRM_FMT_XBGR8888      0x34324258U
#define Z_DRM_FMT_ARGB8888      0x34325241U
#define Z_DRM_FMT_ABGR8888      0x34324241U
#define Z_DRM_FMT_XRGB2101010   0x30335258U
#define Z_DRM_FMT_XBGR2101010   0x30334258U
#define Z_DRM_FMT_ARGB2101010   0x30335241U
#define Z_DRM_FMT_ABGR2101010   0x30334241U
#define Z_DRM_FMT_ABGR16161616F 0x48344241U

union z_gbm_bo_handle {
    void *ptr;
    int32_t s32;
    uint32_t u32;
    int64_t s64;
    uint64_t u64;
};

struct z_gbm_import_fd_data {
    int fd;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
};

struct z_gbm_import_fd_modifier_data {
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t num_fds;
    int fds[4];
    int strides[4];
    int offsets[4];
    uint64_t modifier;
};

_Static_assert(sizeof(union z_gbm_bo_handle) == 8, "gbm_bo_handle size");
_Static_assert(sizeof(struct z_gbm_import_fd_data) == 20, "gbm_import_fd_data size");
_Static_assert(sizeof(struct z_gbm_import_fd_modifier_data) == 72, "gbm_import_fd_modifier_data size");

struct vgbm_device {
    uint64_t magic;
    int in_use;
    int from_mmap;
    size_t mmap_len;
    int fd;
    int heap_fd;
};

struct vgbm_bo {
    uint64_t magic;
    int in_use;
    int from_mmap;
    size_t mmap_len;
    struct vgbm_device *dev;
    int fd;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    uint32_t bpp;
    uint32_t handle;
    uint64_t size;
    void *user_data;
    void (*destroy_user_data)(void *, void *);
};

struct vgbm_map {
    uint64_t magic;
    int in_use;
    int from_mmap;
    size_t mmap_len;
    void *base;
    uint64_t size;
    uint64_t sync_flags;
};

static struct vgbm_device g_vgbm_devs[VGBM_MAX_DEVS];
static struct vgbm_bo     g_vgbm_bos[VGBM_MAX_BOS];
static struct vgbm_map    g_vgbm_maps[VGBM_MAX_MAPS];

static int g_vgbm_dev_ovf_lock;
static struct vgbm_device *g_vgbm_dev_ovf[VGBM_MAX_DEV_OVF];
static int g_vgbm_dev_ovf_cnt;

static int g_vgbm_bo_ovf_lock;
static struct vgbm_bo *g_vgbm_bo_ovf[VGBM_MAX_BO_OVF];
static int g_vgbm_bo_ovf_cnt;

static int g_vgbm_map_ovf_lock;
static struct vgbm_map *g_vgbm_map_ovf[VGBM_MAX_MAP_OVF];
static int g_vgbm_map_ovf_cnt;

static uint32_t g_vgbm_next_handle;

/* Bounds + alignment + overflow-table membership checks: NEVER dereference arbitrary pointers. */
__attribute__((noinline))
static int is_vgbm_dev(const void *p) {
    if (!p) return 0;
    uintptr_t addr = (uintptr_t)p;
    uintptr_t lo = (uintptr_t)g_vgbm_devs;
    uintptr_t hi = (uintptr_t)(g_vgbm_devs + VGBM_MAX_DEVS);
    if (addr >= lo && addr < hi && ((addr - lo) % sizeof(g_vgbm_devs[0])) == 0U) {
        const struct vgbm_device *d = (const struct vgbm_device *)p;
        return __atomic_load_n(&d->in_use, __ATOMIC_ACQUIRE) != 0 &&
               __atomic_load_n(&d->magic, __ATOMIC_ACQUIRE) == VGBM_DEV_MAGIC;
    }
    if (__atomic_load_n(&g_vgbm_dev_ovf_cnt, __ATOMIC_ACQUIRE) == 0) return 0;
    spin_lock(&g_vgbm_dev_ovf_lock);
    int found = 0;
    for (int i = 0; i < VGBM_MAX_DEV_OVF; i++) {
        if (g_vgbm_dev_ovf[i] == p) {
            found = (__atomic_load_n(&g_vgbm_dev_ovf[i]->in_use, __ATOMIC_ACQUIRE) != 0 &&
                     __atomic_load_n(&g_vgbm_dev_ovf[i]->magic, __ATOMIC_ACQUIRE) == VGBM_DEV_MAGIC);
            break;
        }
    }
    spin_unlock(&g_vgbm_dev_ovf_lock);
    return found;
}

__attribute__((noinline))
static int is_vgbm_bo(const void *p) {
    if (!p) return 0;
    uintptr_t addr = (uintptr_t)p;
    uintptr_t lo = (uintptr_t)g_vgbm_bos;
    uintptr_t hi = (uintptr_t)(g_vgbm_bos + VGBM_MAX_BOS);
    if (addr >= lo && addr < hi && ((addr - lo) % sizeof(g_vgbm_bos[0])) == 0U) {
        const struct vgbm_bo *b = (const struct vgbm_bo *)p;
        return __atomic_load_n(&b->in_use, __ATOMIC_ACQUIRE) != 0 &&
               __atomic_load_n(&b->magic, __ATOMIC_ACQUIRE) == VGBM_BO_MAGIC;
    }
    if (__atomic_load_n(&g_vgbm_bo_ovf_cnt, __ATOMIC_ACQUIRE) == 0) return 0;
    spin_lock(&g_vgbm_bo_ovf_lock);
    int found = 0;
    for (int i = 0; i < VGBM_MAX_BO_OVF; i++) {
        if (g_vgbm_bo_ovf[i] == p) {
            found = (__atomic_load_n(&g_vgbm_bo_ovf[i]->in_use, __ATOMIC_ACQUIRE) != 0 &&
                     __atomic_load_n(&g_vgbm_bo_ovf[i]->magic, __ATOMIC_ACQUIRE) == VGBM_BO_MAGIC);
            break;
        }
    }
    spin_unlock(&g_vgbm_bo_ovf_lock);
    return found;
}

__attribute__((noinline))
static int is_vgbm_map(const void *p) {
    if (!p) return 0;
    uintptr_t addr = (uintptr_t)p;
    uintptr_t lo = (uintptr_t)g_vgbm_maps;
    uintptr_t hi = (uintptr_t)(g_vgbm_maps + VGBM_MAX_MAPS);
    if (addr >= lo && addr < hi && ((addr - lo) % sizeof(g_vgbm_maps[0])) == 0U) {
        const struct vgbm_map *m = (const struct vgbm_map *)p;
        return __atomic_load_n(&m->in_use, __ATOMIC_ACQUIRE) != 0 &&
               __atomic_load_n(&m->magic, __ATOMIC_ACQUIRE) == VGBM_MAP_MAGIC;
    }
    if (__atomic_load_n(&g_vgbm_map_ovf_cnt, __ATOMIC_ACQUIRE) == 0) return 0;
    spin_lock(&g_vgbm_map_ovf_lock);
    int found = 0;
    for (int i = 0; i < VGBM_MAX_MAP_OVF; i++) {
        if (g_vgbm_map_ovf[i] == p) {
            found = (__atomic_load_n(&g_vgbm_map_ovf[i]->in_use, __ATOMIC_ACQUIRE) != 0 &&
                     __atomic_load_n(&g_vgbm_map_ovf[i]->magic, __ATOMIC_ACQUIRE) == VGBM_MAP_MAGIC);
            break;
        }
    }
    spin_unlock(&g_vgbm_map_ovf_lock);
    return found;
}

static struct vgbm_device *vgbm_alloc_dev(void) {
    for (int i = 0; i < VGBM_MAX_DEVS; i++) {
        if (__atomic_exchange_n(&g_vgbm_devs[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
            g_vgbm_devs[i].from_mmap = 0;
            g_vgbm_devs[i].mmap_len = 0;
            g_vgbm_devs[i].fd = -1;
            g_vgbm_devs[i].heap_fd = -1;
            __atomic_store_n(&g_vgbm_devs[i].magic, VGBM_DEV_MAGIC, __ATOMIC_RELEASE);
            return &g_vgbm_devs[i];
        }
    }
    size_t len = (size_t)z_align_up(sizeof(struct vgbm_device), vgbm_page_size());
    long mr = z_sys_mmap_raw(NULL, len, PROT_READ | PROT_WRITE, Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
    if (mr < 0 && mr > -4096) return NULL;
    struct vgbm_device *d = (struct vgbm_device *)mr;
    d->in_use = 1;
    d->from_mmap = 1;
    d->mmap_len = len;
    d->fd = -1;
    d->heap_fd = -1;
    __atomic_store_n(&d->magic, VGBM_DEV_MAGIC, __ATOMIC_RELEASE);

    spin_lock(&g_vgbm_dev_ovf_lock);
    int slot = -1;
    for (int i = 0; i < VGBM_MAX_DEV_OVF; i++) {
        if (!g_vgbm_dev_ovf[i]) { slot = i; break; }
    }
    if (slot >= 0) {
        g_vgbm_dev_ovf[slot] = d;
        __atomic_fetch_add(&g_vgbm_dev_ovf_cnt, 1, __ATOMIC_RELEASE);
    }
    spin_unlock(&g_vgbm_dev_ovf_lock);
    if (slot < 0) {
        z_sys_munmap(d, len);
        return NULL;
    }
    return d;
}

static void vgbm_free_dev(struct vgbm_device *d) {
    if (!d) return;
    __atomic_store_n(&d->magic, 0ULL, __ATOMIC_RELEASE);
    if (d->from_mmap) {
        size_t len = d->mmap_len;
        spin_lock(&g_vgbm_dev_ovf_lock);
        for (int i = 0; i < VGBM_MAX_DEV_OVF; i++) {
            if (g_vgbm_dev_ovf[i] == d) {
                g_vgbm_dev_ovf[i] = NULL;
                __atomic_fetch_sub(&g_vgbm_dev_ovf_cnt, 1, __ATOMIC_RELEASE);
                break;
            }
        }
        spin_unlock(&g_vgbm_dev_ovf_lock);
        __atomic_store_n(&d->in_use, 0, __ATOMIC_RELEASE);
        z_sys_munmap(d, len);
    } else {
        __atomic_store_n(&d->in_use, 0, __ATOMIC_RELEASE);
    }
}

static struct vgbm_bo *vgbm_alloc_bo_slot(void) {
    for (int i = 0; i < VGBM_MAX_BOS; i++) {
        if (__atomic_exchange_n(&g_vgbm_bos[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
            g_vgbm_bos[i].from_mmap = 0;
            g_vgbm_bos[i].mmap_len = 0;
            g_vgbm_bos[i].dev = NULL;
            g_vgbm_bos[i].fd = -1;
            g_vgbm_bos[i].user_data = NULL;
            g_vgbm_bos[i].destroy_user_data = NULL;
            __atomic_store_n(&g_vgbm_bos[i].magic, VGBM_BO_MAGIC, __ATOMIC_RELEASE);
            return &g_vgbm_bos[i];
        }
    }
    size_t len = (size_t)z_align_up(sizeof(struct vgbm_bo), vgbm_page_size());
    long mr = z_sys_mmap_raw(NULL, len, PROT_READ | PROT_WRITE, Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
    if (mr < 0 && mr > -4096) return NULL;
    struct vgbm_bo *b = (struct vgbm_bo *)mr;
    b->in_use = 1;
    b->from_mmap = 1;
    b->mmap_len = len;
    b->dev = NULL;
    b->fd = -1;
    b->user_data = NULL;
    b->destroy_user_data = NULL;
    __atomic_store_n(&b->magic, VGBM_BO_MAGIC, __ATOMIC_RELEASE);

    spin_lock(&g_vgbm_bo_ovf_lock);
    int slot = -1;
    for (int i = 0; i < VGBM_MAX_BO_OVF; i++) {
        if (!g_vgbm_bo_ovf[i]) { slot = i; break; }
    }
    if (slot >= 0) {
        g_vgbm_bo_ovf[slot] = b;
        __atomic_fetch_add(&g_vgbm_bo_ovf_cnt, 1, __ATOMIC_RELEASE);
    }
    spin_unlock(&g_vgbm_bo_ovf_lock);
    if (slot < 0) {
        z_sys_munmap(b, len);
        return NULL;
    }
    return b;
}

static void vgbm_free_bo_slot(struct vgbm_bo *b) {
    if (!b) return;
    __atomic_store_n(&b->magic, 0ULL, __ATOMIC_RELEASE);
    if (b->from_mmap) {
        size_t len = b->mmap_len;
        spin_lock(&g_vgbm_bo_ovf_lock);
        for (int i = 0; i < VGBM_MAX_BO_OVF; i++) {
            if (g_vgbm_bo_ovf[i] == b) {
                g_vgbm_bo_ovf[i] = NULL;
                __atomic_fetch_sub(&g_vgbm_bo_ovf_cnt, 1, __ATOMIC_RELEASE);
                break;
            }
        }
        spin_unlock(&g_vgbm_bo_ovf_lock);
        __atomic_store_n(&b->in_use, 0, __ATOMIC_RELEASE);
        z_sys_munmap(b, len);
    } else {
        __atomic_store_n(&b->in_use, 0, __ATOMIC_RELEASE);
    }
}

static struct vgbm_map *vgbm_alloc_map_slot(void) {
    for (int i = 0; i < VGBM_MAX_MAPS; i++) {
        if (__atomic_exchange_n(&g_vgbm_maps[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
            g_vgbm_maps[i].from_mmap = 0;
            g_vgbm_maps[i].mmap_len = 0;
            g_vgbm_maps[i].base = NULL;
            g_vgbm_maps[i].size = 0;
            g_vgbm_maps[i].sync_flags = 0;
            __atomic_store_n(&g_vgbm_maps[i].magic, VGBM_MAP_MAGIC, __ATOMIC_RELEASE);
            return &g_vgbm_maps[i];
        }
    }
    size_t len = (size_t)z_align_up(sizeof(struct vgbm_map), vgbm_page_size());
    long mr = z_sys_mmap_raw(NULL, len, PROT_READ | PROT_WRITE, Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
    if (mr < 0 && mr > -4096) return NULL;
    struct vgbm_map *m = (struct vgbm_map *)mr;
    m->in_use = 1;
    m->from_mmap = 1;
    m->mmap_len = len;
    m->base = NULL;
    m->size = 0;
    m->sync_flags = 0;
    __atomic_store_n(&m->magic, VGBM_MAP_MAGIC, __ATOMIC_RELEASE);

    spin_lock(&g_vgbm_map_ovf_lock);
    int slot = -1;
    for (int i = 0; i < VGBM_MAX_MAP_OVF; i++) {
        if (!g_vgbm_map_ovf[i]) { slot = i; break; }
    }
    if (slot >= 0) {
        g_vgbm_map_ovf[slot] = m;
        __atomic_fetch_add(&g_vgbm_map_ovf_cnt, 1, __ATOMIC_RELEASE);
    }
    spin_unlock(&g_vgbm_map_ovf_lock);
    if (slot < 0) {
        z_sys_munmap(m, len);
        return NULL;
    }
    return m;
}

static void vgbm_free_map_slot(struct vgbm_map *m) {
    if (!m) return;
    __atomic_store_n(&m->magic, 0ULL, __ATOMIC_RELEASE);
    m->base = NULL;
    if (m->from_mmap) {
        size_t len = m->mmap_len;
        spin_lock(&g_vgbm_map_ovf_lock);
        for (int i = 0; i < VGBM_MAX_MAP_OVF; i++) {
            if (g_vgbm_map_ovf[i] == m) {
                g_vgbm_map_ovf[i] = NULL;
                __atomic_fetch_sub(&g_vgbm_map_ovf_cnt, 1, __ATOMIC_RELEASE);
                break;
            }
        }
        spin_unlock(&g_vgbm_map_ovf_lock);
        __atomic_store_n(&m->in_use, 0, __ATOMIC_RELEASE);
        z_sys_munmap(m, len);
    } else {
        __atomic_store_n(&m->in_use, 0, __ATOMIC_RELEASE);
    }
}

static uint32_t vgbm_canonical_fmt(uint32_t fmt) {
    if (fmt == 0U) return Z_DRM_FMT_XRGB8888; /* GBM_BO_FORMAT_XRGB8888 */
    if (fmt == 1U) return Z_DRM_FMT_ARGB8888; /* GBM_BO_FORMAT_ARGB8888 */
    return fmt;
}

static uint32_t vgbm_fmt_bpp(uint32_t fmt) {
    switch (vgbm_canonical_fmt(fmt)) {
        case Z_DRM_FMT_R8:
            return 1U;
        case Z_DRM_FMT_GR88:
        case Z_DRM_FMT_RG88:
        case Z_DRM_FMT_RGB565:
        case Z_DRM_FMT_BGR565:
            return 2U;
        case Z_DRM_FMT_XRGB8888:
        case Z_DRM_FMT_XBGR8888:
        case Z_DRM_FMT_ARGB8888:
        case Z_DRM_FMT_ABGR8888:
        case Z_DRM_FMT_XRGB2101010:
        case Z_DRM_FMT_XBGR2101010:
        case Z_DRM_FMT_ARGB2101010:
        case Z_DRM_FMT_ABGR2101010:
            return 4U;
        case Z_DRM_FMT_ABGR16161616F:
            return 8U;
        default:
            return 0U;
    }
}

static uint32_t vgbm_next_handle(void) {
    uint32_t h = __atomic_add_fetch(&g_vgbm_next_handle, 1U, __ATOMIC_RELAXED);
    if (h == 0U) h = __atomic_add_fetch(&g_vgbm_next_handle, 1U, __ATOMIC_RELAXED);
    return h;
}

static void vgbm_dmabuf_sync(int fd, uint64_t flags) {
    struct z_dma_buf_sync sy;
    sy.flags = flags;
    long r;
    do {
        r = z_sys_ioctl(fd, Z_DMA_BUF_IOCTL_SYNC, &sy);
    } while (r == -Z_EINTR);
}

static struct vgbm_bo *vgbm_create_bo_internal(struct vgbm_device *dev, uint32_t width, uint32_t height,
                                               uint32_t format, uint32_t flags) {
    if (!dev || width == 0U || height == 0U || width > 16384U || height > 16384U) {
        set_errno(Z_EINVAL);
        return NULL;
    }
    if (flags & Z_GBM_USE_PROTECTED) {
        set_errno(Z_EINVAL);
        return NULL;
    }
    uint32_t cfmt = vgbm_canonical_fmt(format);
    uint32_t bpp = vgbm_fmt_bpp(cfmt);
    if (bpp == 0U) {
        set_errno(Z_EINVAL);
        return NULL;
    }

    /* Align stride to 256B (512B for 64bpp) and height to 16 rows so Adreno Turnip's
     * fdl6 linear VkImageMemoryRequirements.size is always <= dma-buf allocation size. */
    uint64_t pitch_align = (bpp >= 8U) ? 512ULL : 256ULL;
    uint64_t stride = z_align_up((uint64_t)width * (uint64_t)bpp, pitch_align);
    uint64_t alloc_h = z_align_up((uint64_t)height, 16ULL);
    uint64_t size = z_align_up(stride * alloc_h, (uint64_t)vgbm_page_size());
    if (stride > 0x7fffffffULL || size == 0ULL || size > (256ULL * 1024ULL * 1024ULL)) {
        set_errno(Z_EINVAL);
        return NULL;
    }

    int heap_fd = dev->heap_fd;
    if (heap_fd < 0) {
        set_errno(Z_EBADF);
        return NULL;
    }
    struct z_dma_heap_alloc req;
    req.len = size;
    req.fd = 0;
    req.fd_flags = Z_O_RDWR | Z_O_CLOEXEC;
    req.heap_flags = 0;
    long r;
    do {
        r = z_sys_ioctl(heap_fd, Z_DMA_HEAP_IOCTL_ALLOC, &req);
    } while (r == -Z_EINTR);
    if (r < 0) {
        set_errno((int)(-r));
        return NULL;
    }

    struct vgbm_bo *bo = vgbm_alloc_bo_slot();
    if (!bo) {
        z_sys_close((int)req.fd);
        set_errno(Z_ENOMEM);
        return NULL;
    }
    bo->dev = dev;
    bo->fd = (int)req.fd;
    bo->width = width;
    bo->height = height;
    bo->format = cfmt;
    bo->stride = (uint32_t)stride;
    bo->bpp = bpp;
    bo->handle = vgbm_next_handle();
    bo->size = size;
    return bo;
}

/* Cached passthrough function pointers for real libgbm (void * for strict aliasing) */
static void *g_real_gbm_create_device;
static void *g_real_gbm_device_destroy;
static void *g_real_gbm_device_get_fd;
static void *g_real_gbm_device_get_backend_name;
static void *g_real_gbm_device_is_format_supported;
static void *g_real_gbm_device_get_format_modifier_plane_count;
static void *g_real_gbm_bo_create;
static void *g_real_gbm_bo_create_with_modifiers;
static void *g_real_gbm_bo_create_with_modifiers2;
static void *g_real_gbm_bo_import;
static void *g_real_gbm_bo_map;
static void *g_real_gbm_bo_unmap;
static void *g_real_gbm_bo_get_width;
static void *g_real_gbm_bo_get_height;
static void *g_real_gbm_bo_get_stride;
static void *g_real_gbm_bo_get_stride_for_plane;
static void *g_real_gbm_bo_get_format;
static void *g_real_gbm_bo_get_bpp;
static void *g_real_gbm_bo_get_offset;
static void *g_real_gbm_bo_get_device;
static void *g_real_gbm_bo_get_handle;
static void *g_real_gbm_bo_get_handle_for_plane;
static void *g_real_gbm_bo_get_fd;
static void *g_real_gbm_bo_get_fd_for_plane;
static void *g_real_gbm_bo_get_modifier;
static void *g_real_gbm_bo_get_plane_count;
static void *g_real_gbm_bo_write;
static void *g_real_gbm_bo_set_user_data;
static void *g_real_gbm_bo_get_user_data;
static void *g_real_gbm_bo_destroy;

static void *gbm_create_device_impl(int fd) {
    if (is_vdrm_fd(fd)) {
        long hfd;
        do {
            hfd = z_sys_openat(Z_AT_FDCWD, DMA_HEAP_PATH, Z_O_RDONLY | Z_O_CLOEXEC, 0);
        } while (hfd == -Z_EINTR);
        if (hfd < 0) {
            set_errno((int)(-hfd));
            return NULL;
        }
        struct vgbm_device *dev = vgbm_alloc_dev();
        if (!dev) {
            z_sys_close((int)hfd);
            set_errno(Z_ENOMEM);
            return NULL;
        }
        dev->fd = fd;
        dev->heap_fd = (int)hfd;
        return dev;
    }
    void *(*real_fn)(int) = VGBM_RESOLVE_NEXT(g_real_gbm_create_device, void *(*)(int), "gbm_create_device");
    return real_fn ? real_fn(fd) : NULL;
}

static void gbm_device_destroy_impl(void *gbm) {
    if (is_vgbm_dev(gbm)) {
        struct vgbm_device *d = (struct vgbm_device *)gbm;
        if (d->heap_fd >= 0) {
            z_sys_close(d->heap_fd);
            d->heap_fd = -1;
        }
        vgbm_free_dev(d);
        return;
    }
    void (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_device_destroy, void (*)(void *), "gbm_device_destroy");
    if (real_fn) real_fn(gbm);
}

static int gbm_device_get_fd_impl(void *gbm) {
    if (is_vgbm_dev(gbm)) return ((struct vgbm_device *)gbm)->fd;
    int (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_device_get_fd, int (*)(void *), "gbm_device_get_fd");
    return real_fn ? real_fn(gbm) : -1;
}

static const char *gbm_device_get_backend_name_impl(void *gbm) {
    if (is_vgbm_dev(gbm)) return vgbm_is_mali() ? "panfrost" : "msm";
    const char *(*real_fn)(void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_device_get_backend_name, const char *(*)(void *), "gbm_device_get_backend_name");
    return real_fn ? real_fn(gbm) : NULL;
}

static int gbm_device_is_format_supported_impl(void *gbm, uint32_t format, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        if (flags & Z_GBM_USE_PROTECTED) return 0;
        return vgbm_fmt_bpp(format) != 0U ? 1 : 0;
    }
    int (*real_fn)(void *, uint32_t, uint32_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_device_is_format_supported, int (*)(void *, uint32_t, uint32_t),
                          "gbm_device_is_format_supported");
    return real_fn ? real_fn(gbm, format, flags) : 0;
}

static int gbm_device_get_format_modifier_plane_count_impl(void *gbm, uint32_t format, uint64_t modifier) {
    if (is_vgbm_dev(gbm)) {
        if (vgbm_fmt_bpp(format) == 0U) return 0;
        return (modifier == Z_DRM_MOD_LINEAR || modifier == Z_DRM_MOD_INVALID) ? 1 : 0;
    }
    int (*real_fn)(void *, uint32_t, uint64_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_device_get_format_modifier_plane_count, int (*)(void *, uint32_t, uint64_t),
                          "gbm_device_get_format_modifier_plane_count");
    return real_fn ? real_fn(gbm, format, modifier) : 0;
}

static void *gbm_bo_create_impl(void *gbm, uint32_t width, uint32_t height, uint32_t format, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        return vgbm_create_bo_internal((struct vgbm_device *)gbm, width, height, format, flags);
    }
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, uint32_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_create, void *(*)(void *, uint32_t, uint32_t, uint32_t, uint32_t),
                          "gbm_bo_create");
    return real_fn ? real_fn(gbm, width, height, format, flags) : NULL;
}

static void *gbm_bo_create_with_modifiers2_impl(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                                const uint64_t *modifiers, const unsigned int count, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        if (count > 0U) {
            if (!modifiers) {
                set_errno(Z_EINVAL);
                return NULL;
            }
            int linear_ok = 0;
            for (unsigned int i = 0; i < count; i++) {
                if (modifiers[i] == Z_DRM_MOD_LINEAR || modifiers[i] == Z_DRM_MOD_INVALID) {
                    linear_ok = 1;
                    break;
                }
            }
            if (!linear_ok) {
                set_errno(Z_EINVAL);
                return NULL;
            }
        }
        return vgbm_create_bo_internal((struct vgbm_device *)gbm, width, height, format, flags);
    }
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int, uint32_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_create_with_modifiers2,
                          void *(*)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int, uint32_t),
                          "gbm_bo_create_with_modifiers2");
    return real_fn ? real_fn(gbm, width, height, format, modifiers, count, flags) : NULL;
}

static void *gbm_bo_create_with_modifiers_impl(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                               const uint64_t *modifiers, const unsigned int count) {
    if (is_vgbm_dev(gbm)) {
        return gbm_bo_create_with_modifiers2_impl(gbm, width, height, format, modifiers, count, 0U);
    }
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_create_with_modifiers,
                          void *(*)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int),
                          "gbm_bo_create_with_modifiers");
    return real_fn ? real_fn(gbm, width, height, format, modifiers, count) : NULL;
}

static void *gbm_bo_import_impl(void *gbm, uint32_t type, void *buffer, uint32_t usage) {
    if (is_vgbm_dev(gbm)) {
        if (!buffer || (usage & Z_GBM_USE_PROTECTED)) {
            set_errno(Z_EINVAL);
            return NULL;
        }
        int src_fd = -1;
        uint32_t w = 0, h = 0, stride = 0, fmt = 0;
        if (type == Z_GBM_IMPORT_FD) {
            const struct z_gbm_import_fd_data *d = (const struct z_gbm_import_fd_data *)buffer;
            if (d->stride == 0U || d->stride > 0x7fffffffU) {
                set_errno(Z_EINVAL);
                return NULL;
            }
            src_fd = d->fd; w = d->width; h = d->height; stride = d->stride; fmt = d->format;
        } else if (type == Z_GBM_IMPORT_FD_MODIFIER) {
            const struct z_gbm_import_fd_modifier_data *d =
                (const struct z_gbm_import_fd_modifier_data *)buffer;
            if (d->num_fds != 1U || d->offsets[0] != 0 || d->strides[0] <= 0) {
                set_errno(Z_EINVAL);
                return NULL;
            }
            if (d->modifier != Z_DRM_MOD_LINEAR && d->modifier != Z_DRM_MOD_INVALID) {
                set_errno(Z_EINVAL);
                return NULL;
            }
            src_fd = d->fds[0]; w = d->width; h = d->height;
            stride = (uint32_t)d->strides[0]; fmt = d->format;
        } else {
            set_errno(Z_EINVAL);
            return NULL;
        }

        uint32_t cfmt = vgbm_canonical_fmt(fmt);
        uint32_t bpp = vgbm_fmt_bpp(cfmt);
        if (src_fd < 0 || w == 0U || h == 0U || w > 16384U || h > 16384U || bpp == 0U) {
            set_errno(Z_EINVAL);
            return NULL;
        }
        if ((uint64_t)w * (uint64_t)bpp > (uint64_t)stride) {
            set_errno(Z_EINVAL);
            return NULL;
        }
        uint64_t min_sz = (uint64_t)stride * (uint64_t)h;
        if (min_sz == 0ULL || min_sz > (256ULL * 1024ULL * 1024ULL)) {
            set_errno(Z_EINVAL);
            return NULL;
        }

        long dup_fd = z_sys_fcntl(src_fd, Z_F_DUPFD_CLOEXEC, 0);
        if (dup_fd < 0) {
            set_errno((int)(-dup_fd));
            return NULL;
        }

        struct z_kstat st;
        z_zero_mem(&st, sizeof(st));
        long sr = z_sys_fstat((int)dup_fd, &st);
        if (sr < 0 || st.st_size < 0 || (uint64_t)st.st_size < min_sz ||
            (uint64_t)st.st_size > (256ULL * 1024ULL * 1024ULL)) {
            z_sys_close((int)dup_fd);
            set_errno(sr < 0 ? (int)(-sr) : Z_EINVAL);
            return NULL;
        }

        struct vgbm_bo *bo = vgbm_alloc_bo_slot();
        if (!bo) {
            z_sys_close((int)dup_fd);
            set_errno(Z_ENOMEM);
            return NULL;
        }
        bo->dev = (struct vgbm_device *)gbm;
        bo->fd = (int)dup_fd;
        bo->width = w;
        bo->height = h;
        bo->format = cfmt;
        bo->stride = stride;
        bo->bpp = bpp;
        bo->handle = vgbm_next_handle();
        bo->size = (uint64_t)st.st_size;
        return bo;
    }
    void *(*real_fn)(void *, uint32_t, void *, uint32_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_import, void *(*)(void *, uint32_t, void *, uint32_t), "gbm_bo_import");
    return real_fn ? real_fn(gbm, type, buffer, usage) : NULL;
}

static void *gbm_bo_map_impl(void *bo_p, uint32_t x, uint32_t y, uint32_t width, uint32_t height,
                             uint32_t flags, uint32_t *stride, void **map_data) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (!stride || !map_data || bo->fd < 0 || bo->size == 0ULL || width == 0U || height == 0U) {
            set_errno(Z_EINVAL);
            return NULL;
        }
        if ((uint64_t)x + (uint64_t)width > (uint64_t)bo->width ||
            (uint64_t)y + (uint64_t)height > (uint64_t)bo->height) {
            set_errno(Z_EINVAL);
            return NULL;
        }
        int prot = PROT_READ | ((flags & Z_GBM_TRANSFER_WRITE) ? PROT_WRITE : 0);
        long mr = z_sys_mmap_raw(NULL, (size_t)bo->size, prot, Z_MAP_SHARED, bo->fd, 0);
        if (mr < 0 && mr > -4096) {
            set_errno((int)(-mr));
            return NULL;
        }
        void *base = (void *)mr;

        uint64_t rw = ((flags & Z_GBM_TRANSFER_READ) ? Z_DMA_BUF_SYNC_READ : 0ULL) |
                      ((flags & Z_GBM_TRANSFER_WRITE) ? Z_DMA_BUF_SYNC_WRITE : 0ULL);
        if (!rw) rw = Z_DMA_BUF_SYNC_RW;
        vgbm_dmabuf_sync(bo->fd, Z_DMA_BUF_SYNC_START | rw);

        struct vgbm_map *m = vgbm_alloc_map_slot();
        if (!m) {
            /* Balance DMA_BUF_SYNC_START before unmapping so kernel sync state stays clean. */
            vgbm_dmabuf_sync(bo->fd, Z_DMA_BUF_SYNC_END | rw);
            z_sys_munmap(base, (size_t)bo->size);
            set_errno(Z_ENOMEM);
            return NULL;
        }
        m->base = base;
        m->size = bo->size;
        m->sync_flags = rw;
        *stride = bo->stride;
        *map_data = m;
        return (uint8_t *)base + (size_t)((uint64_t)y * (uint64_t)bo->stride + (uint64_t)x * (uint64_t)bo->bpp);
    }
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t *, void **) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_map,
                          void *(*)(void *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t *, void **),
                          "gbm_bo_map");
    return real_fn ? real_fn(bo_p, x, y, width, height, flags, stride, map_data) : NULL;
}

static void gbm_bo_unmap_impl(void *bo_p, void *map_data) {
    if (is_vgbm_bo(bo_p)) {
        if (!is_vgbm_map(map_data)) return;
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        struct vgbm_map *m = (struct vgbm_map *)map_data;
        if (bo->fd >= 0) vgbm_dmabuf_sync(bo->fd, Z_DMA_BUF_SYNC_END | m->sync_flags);
        if (m->base) z_sys_munmap(m->base, (size_t)m->size);
        vgbm_free_map_slot(m);
        return;
    }
    void (*real_fn)(void *, void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_unmap, void (*)(void *, void *), "gbm_bo_unmap");
    if (real_fn) real_fn(bo_p, map_data);
}

static uint32_t gbm_bo_get_width_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->width;
    uint32_t (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_width, uint32_t (*)(void *), "gbm_bo_get_width");
    return real_fn ? real_fn(bo_p) : 0U;
}

static uint32_t gbm_bo_get_height_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->height;
    uint32_t (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_height, uint32_t (*)(void *), "gbm_bo_get_height");
    return real_fn ? real_fn(bo_p) : 0U;
}

static uint32_t gbm_bo_get_stride_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->stride;
    uint32_t (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_stride, uint32_t (*)(void *), "gbm_bo_get_stride");
    return real_fn ? real_fn(bo_p) : 0U;
}

static uint32_t gbm_bo_get_stride_for_plane_impl(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) return plane == 0 ? ((struct vgbm_bo *)bo_p)->stride : 0U;
    uint32_t (*real_fn)(void *, int) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_stride_for_plane, uint32_t (*)(void *, int), "gbm_bo_get_stride_for_plane");
    return real_fn ? real_fn(bo_p, plane) : 0U;
}

static uint32_t gbm_bo_get_format_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->format;
    uint32_t (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_format, uint32_t (*)(void *), "gbm_bo_get_format");
    return real_fn ? real_fn(bo_p) : 0U;
}

static uint32_t gbm_bo_get_bpp_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->bpp * 8U;
    uint32_t (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_bpp, uint32_t (*)(void *), "gbm_bo_get_bpp");
    return real_fn ? real_fn(bo_p) : 0U;
}

static uint32_t gbm_bo_get_offset_impl(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) { (void)plane; return 0U; }
    uint32_t (*real_fn)(void *, int) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_offset, uint32_t (*)(void *, int), "gbm_bo_get_offset");
    return real_fn ? real_fn(bo_p, plane) : 0U;
}

static void *gbm_bo_get_device_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->dev;
    void *(*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_device, void *(*)(void *), "gbm_bo_get_device");
    return real_fn ? real_fn(bo_p) : NULL;
}

static union z_gbm_bo_handle gbm_bo_get_handle_impl(void *bo_p) {
    union z_gbm_bo_handle h = { .u64 = 0ULL };
    if (is_vgbm_bo(bo_p)) {
        h.u32 = ((struct vgbm_bo *)bo_p)->handle;
        return h;
    }
    union z_gbm_bo_handle (*real_fn)(void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_handle, union z_gbm_bo_handle (*)(void *), "gbm_bo_get_handle");
    return real_fn ? real_fn(bo_p) : h;
}

static union z_gbm_bo_handle gbm_bo_get_handle_for_plane_impl(void *bo_p, int plane) {
    union z_gbm_bo_handle h = { .u64 = 0ULL };
    if (is_vgbm_bo(bo_p)) {
        h.u32 = (plane == 0) ? ((struct vgbm_bo *)bo_p)->handle : 0U;
        return h;
    }
    union z_gbm_bo_handle (*real_fn)(void *, int) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_handle_for_plane, union z_gbm_bo_handle (*)(void *, int),
                          "gbm_bo_get_handle_for_plane");
    return real_fn ? real_fn(bo_p, plane) : h;
}

static int gbm_bo_get_fd_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (bo->fd < 0) { set_errno(Z_EBADF); return -1; }
        long dup_fd = z_sys_fcntl(bo->fd, Z_F_DUPFD_CLOEXEC, 0);
        if (dup_fd < 0) { set_errno((int)(-dup_fd)); return -1; }
        return (int)dup_fd;
    }
    int (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_fd, int (*)(void *), "gbm_bo_get_fd");
    return real_fn ? real_fn(bo_p) : -1;
}

static int gbm_bo_get_fd_for_plane_impl(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) {
        if (plane != 0) { set_errno(Z_EINVAL); return -1; }
        return gbm_bo_get_fd_impl(bo_p);
    }
    int (*real_fn)(void *, int) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_fd_for_plane, int (*)(void *, int), "gbm_bo_get_fd_for_plane");
    return real_fn ? real_fn(bo_p, plane) : -1;
}

static uint64_t gbm_bo_get_modifier_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return Z_DRM_MOD_LINEAR;
    uint64_t (*real_fn)(void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_modifier, uint64_t (*)(void *), "gbm_bo_get_modifier");
    return real_fn ? real_fn(bo_p) : Z_DRM_MOD_INVALID;
}

static int gbm_bo_get_plane_count_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return 1;
    int (*real_fn)(void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_plane_count, int (*)(void *), "gbm_bo_get_plane_count");
    return real_fn ? real_fn(bo_p) : 0;
}

static int gbm_bo_write_impl(void *bo_p, const void *buf, size_t count) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (!buf || count > bo->size) { set_errno(Z_EINVAL); return -1; }
        if (count == 0U) return 0;
        uint32_t st = 0;
        void *md = NULL;
        void *dst = gbm_bo_map_impl(bo_p, 0, 0, bo->width, bo->height, Z_GBM_TRANSFER_WRITE, &st, &md);
        if (!dst) return -1;
        z_copy_mem(dst, buf, count);
        gbm_bo_unmap_impl(bo_p, md);
        return 0;
    }
    int (*real_fn)(void *, const void *, size_t) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_write, int (*)(void *, const void *, size_t), "gbm_bo_write");
    return real_fn ? real_fn(bo_p, buf, count) : -1;
}

static void gbm_bo_set_user_data_impl(void *bo_p, void *data, void (*destroy_user_data)(void *, void *)) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        bo->user_data = data;
        bo->destroy_user_data = destroy_user_data;
        return;
    }
    void (*real_fn)(void *, void *, void (*)(void *, void *)) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_set_user_data, void (*)(void *, void *, void (*)(void *, void *)),
                          "gbm_bo_set_user_data");
    if (real_fn) real_fn(bo_p, data, destroy_user_data);
}

static void *gbm_bo_get_user_data_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->user_data;
    void *(*real_fn)(void *) =
        VGBM_RESOLVE_NEXT(g_real_gbm_bo_get_user_data, void *(*)(void *), "gbm_bo_get_user_data");
    return real_fn ? real_fn(bo_p) : NULL;
}

static void gbm_bo_destroy_impl(void *bo_p) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (bo->destroy_user_data) {
            void (*cb)(void *, void *) = bo->destroy_user_data;
            void *ud = bo->user_data;
            bo->destroy_user_data = NULL;
            bo->user_data = NULL;
            cb(bo_p, ud);
        }
        if (bo->fd >= 0) {
            z_sys_close(bo->fd);
            bo->fd = -1;
        }
        vgbm_free_bo_slot(bo);
        return;
    }
    void (*real_fn)(void *) = VGBM_RESOLVE_NEXT(g_real_gbm_bo_destroy, void (*)(void *), "gbm_bo_destroy");
    if (real_fn) real_fn(bo_p);
}

/* ============================================================================
 * 9. Safe dlsym interception & dual-LD_PRELOAD chaining
 * ============================================================================ */

static int is_drm_or_gbm_provider(const char *fname, int is_gbm) {
    if (!fname) return 0;
    return is_gbm ? has_sub(fname, "libgbm") : has_sub(fname, "libdrm");
}

static void *lookup_vgbm_sym(const char *sym, void ***out_cache, int *out_is_gbm) {
    if (sym[0] == 'd') {
        *out_is_gbm = 0;
        if (streq(sym, "drmGetDevices2")) { *out_cache = &g_real_drmGetDevices2; return (void *)drmGetDevices2_sym; }
        if (streq(sym, "drmGetDevices")) { *out_cache = &g_real_drmGetDevices; return (void *)drmGetDevices_sym; }
        if (streq(sym, "drmGetDevice2")) { *out_cache = &g_real_drmGetDevice2; return (void *)drmGetDevice2_impl; }
        if (streq(sym, "drmGetDevice")) { *out_cache = &g_real_drmGetDevice; return (void *)drmGetDevice_impl; }
        if (streq(sym, "drmFreeDevices")) { *out_cache = &g_real_drmFreeDevices; return (void *)drmFreeDevices_impl; }
        if (streq(sym, "drmFreeDevice")) { *out_cache = &g_real_drmFreeDevice; return (void *)drmFreeDevice_impl; }
        if (streq(sym, "drmGetVersion")) { *out_cache = &g_real_drmGetVersion; return (void *)drmGetVersion_impl; }
        if (streq(sym, "drmFreeVersion")) { *out_cache = &g_real_drmFreeVersion; return (void *)drmFreeVersion_impl; }
        if (streq(sym, "drmGetNodeTypeFromFd")) { *out_cache = &g_real_drmGetNodeTypeFromFd; return (void *)drmGetNodeTypeFromFd_impl; }
        if (streq(sym, "drmGetRenderDeviceNameFromFd")) { *out_cache = &g_real_drmGetRenderDeviceNameFromFd; return (void *)drmGetRenderDeviceNameFromFd_impl; }
        if (streq(sym, "drmGetDeviceNameFromFd2")) { *out_cache = &g_real_drmGetDeviceNameFromFd2; return (void *)drmGetDeviceNameFromFd2_impl; }
        if (streq(sym, "drmGetDeviceNameFromFd")) { *out_cache = &g_real_drmGetDeviceNameFromFd; return (void *)drmGetDeviceNameFromFd_impl; }
        if (streq(sym, "drmGetCap")) { *out_cache = &g_real_drmGetCap; return (void *)drmGetCap_impl; }
        return NULL;
    }
    if (sym[0] == 'g') {
        *out_is_gbm = 1;
        if (streq(sym, "gbm_create_device")) { *out_cache = &g_real_gbm_create_device; return (void *)gbm_create_device_impl; }
        if (streq(sym, "gbm_device_destroy")) { *out_cache = &g_real_gbm_device_destroy; return (void *)gbm_device_destroy_impl; }
        if (streq(sym, "gbm_device_get_fd")) { *out_cache = &g_real_gbm_device_get_fd; return (void *)gbm_device_get_fd_impl; }
        if (streq(sym, "gbm_device_get_backend_name")) { *out_cache = &g_real_gbm_device_get_backend_name; return (void *)gbm_device_get_backend_name_impl; }
        if (streq(sym, "gbm_device_is_format_supported")) { *out_cache = &g_real_gbm_device_is_format_supported; return (void *)gbm_device_is_format_supported_impl; }
        if (streq(sym, "gbm_device_get_format_modifier_plane_count")) { *out_cache = &g_real_gbm_device_get_format_modifier_plane_count; return (void *)gbm_device_get_format_modifier_plane_count_impl; }
        if (streq(sym, "gbm_bo_create")) { *out_cache = &g_real_gbm_bo_create; return (void *)gbm_bo_create_impl; }
        if (streq(sym, "gbm_bo_create_with_modifiers")) { *out_cache = &g_real_gbm_bo_create_with_modifiers; return (void *)gbm_bo_create_with_modifiers_impl; }
        if (streq(sym, "gbm_bo_create_with_modifiers2")) { *out_cache = &g_real_gbm_bo_create_with_modifiers2; return (void *)gbm_bo_create_with_modifiers2_impl; }
        if (streq(sym, "gbm_bo_import")) { *out_cache = &g_real_gbm_bo_import; return (void *)gbm_bo_import_impl; }
        if (streq(sym, "gbm_bo_map")) { *out_cache = &g_real_gbm_bo_map; return (void *)gbm_bo_map_impl; }
        if (streq(sym, "gbm_bo_unmap")) { *out_cache = &g_real_gbm_bo_unmap; return (void *)gbm_bo_unmap_impl; }
        if (streq(sym, "gbm_bo_get_width")) { *out_cache = &g_real_gbm_bo_get_width; return (void *)gbm_bo_get_width_impl; }
        if (streq(sym, "gbm_bo_get_height")) { *out_cache = &g_real_gbm_bo_get_height; return (void *)gbm_bo_get_height_impl; }
        if (streq(sym, "gbm_bo_get_stride")) { *out_cache = &g_real_gbm_bo_get_stride; return (void *)gbm_bo_get_stride_impl; }
        if (streq(sym, "gbm_bo_get_stride_for_plane")) { *out_cache = &g_real_gbm_bo_get_stride_for_plane; return (void *)gbm_bo_get_stride_for_plane_impl; }
        if (streq(sym, "gbm_bo_get_format")) { *out_cache = &g_real_gbm_bo_get_format; return (void *)gbm_bo_get_format_impl; }
        if (streq(sym, "gbm_bo_get_bpp")) { *out_cache = &g_real_gbm_bo_get_bpp; return (void *)gbm_bo_get_bpp_impl; }
        if (streq(sym, "gbm_bo_get_offset")) { *out_cache = &g_real_gbm_bo_get_offset; return (void *)gbm_bo_get_offset_impl; }
        if (streq(sym, "gbm_bo_get_device")) { *out_cache = &g_real_gbm_bo_get_device; return (void *)gbm_bo_get_device_impl; }
        if (streq(sym, "gbm_bo_get_handle")) { *out_cache = &g_real_gbm_bo_get_handle; return (void *)gbm_bo_get_handle_impl; }
        if (streq(sym, "gbm_bo_get_handle_for_plane")) { *out_cache = &g_real_gbm_bo_get_handle_for_plane; return (void *)gbm_bo_get_handle_for_plane_impl; }
        if (streq(sym, "gbm_bo_get_fd")) { *out_cache = &g_real_gbm_bo_get_fd; return (void *)gbm_bo_get_fd_impl; }
        if (streq(sym, "gbm_bo_get_fd_for_plane")) { *out_cache = &g_real_gbm_bo_get_fd_for_plane; return (void *)gbm_bo_get_fd_for_plane_impl; }
        if (streq(sym, "gbm_bo_get_modifier")) { *out_cache = &g_real_gbm_bo_get_modifier; return (void *)gbm_bo_get_modifier_impl; }
        if (streq(sym, "gbm_bo_get_plane_count")) { *out_cache = &g_real_gbm_bo_get_plane_count; return (void *)gbm_bo_get_plane_count_impl; }
        if (streq(sym, "gbm_bo_write")) { *out_cache = &g_real_gbm_bo_write; return (void *)gbm_bo_write_impl; }
        if (streq(sym, "gbm_bo_set_user_data")) { *out_cache = &g_real_gbm_bo_set_user_data; return (void *)gbm_bo_set_user_data_impl; }
        if (streq(sym, "gbm_bo_get_user_data")) { *out_cache = &g_real_gbm_bo_get_user_data; return (void *)gbm_bo_get_user_data_impl; }
        if (streq(sym, "gbm_bo_destroy")) { *out_cache = &g_real_gbm_bo_destroy; return (void *)gbm_bo_destroy_impl; }
    }
    return NULL;
}

__attribute__((noinline))
static void *dlsym_intercept(void *handle, const char *symbol) {
    void *(*next_fn)(void *, const char *) = get_next_dlsym();
    if (!next_fn) return NULL;
    char c0 = symbol[0];
    if ((c0 != 'd' && c0 != 'g') || !vgbm_active()) {
        return next_fn(handle, symbol);
    }
    void **cache_slot = NULL;
    int is_gbm = 0;
    void *vp = lookup_vgbm_sym(symbol, &cache_slot, &is_gbm);
    if (!vp) return next_fn(handle, symbol);

    /* Always probe the target handle first: never fabricate symbols on unrelated handles
     * (e.g. dlopen("libc.so.6")) or older libgbm builds lacking newer APIs. */
    void *real = next_fn(handle, symbol);
    if (!real) return NULL;

    Dl_info di;
    z_zero_mem(&di, sizeof(di));
    uintptr_t self_base = __atomic_load_n(&g_self_base, __ATOMIC_ACQUIRE);
    int has_di = (dladdr(real, &di) != 0);
    int is_self = (has_di && self_base != 0U && (uintptr_t)di.dli_fbase == self_base);
    int is_provider = (has_di && is_drm_or_gbm_provider(di.dli_fname, is_gbm));

    if (handle == RTLD_DEFAULT || is_self || is_provider) {
        if (cache_slot && !is_self && real != vp && is_provider) {
            __atomic_store_n(cache_slot, real, __ATOMIC_RELEASE);
        }
        return vp;
    }
    return real;
}

/* ============================================================================
 * 10. Exported ABI wrappers (thin delegates to static *_impl — zero internal PLT)
 * ============================================================================ */

__attribute__((visibility("default")))
void *dlsym(void *handle, const char *symbol) {
    void *(*libc_fn)(void *, const char *) = get_libc_dlsym();
    if (!libc_fn) return NULL;
    if (!dlvsym || handle == RTLD_NEXT || !symbol) {
#if defined(__clang__) && defined(__has_attribute)
#if __has_attribute(musttail)
        __attribute__((musttail)) return libc_fn(handle, symbol);
#else
        return libc_fn(handle, symbol);
#endif
#else
        return libc_fn(handle, symbol);
#endif
    }
    return dlsym_intercept(handle, symbol);
}

__attribute__((visibility("default")))
int open(const char *path, int flags, ...) {
    unsigned int mode = 0U;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return open_common_impl(path, flags, has_mode, mode, 0);
}

__attribute__((visibility("default")))
int open64(const char *path, int flags, ...) {
    unsigned int mode = 0U;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return open_common_impl(path, flags, has_mode, mode, 1);
}

__attribute__((visibility("default")))
int __open_2(const char *path, int flags) {
    return open_2_impl(path, flags, 0);
}

__attribute__((visibility("default")))
int __open64_2(const char *path, int flags) {
    return open_2_impl(path, flags, 1);
}

__attribute__((visibility("default")))
int openat(int dirfd, const char *path, int flags, ...) {
    unsigned int mode = 0U;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return openat_common_impl(dirfd, path, flags, has_mode, mode, 0);
}

__attribute__((visibility("default")))
int openat64(int dirfd, const char *path, int flags, ...) {
    unsigned int mode = 0U;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    return openat_common_impl(dirfd, path, flags, has_mode, mode, 1);
}

__attribute__((visibility("default")))
int __openat_2(int dirfd, const char *path, int flags) {
    return openat_2_impl(dirfd, path, flags, 0);
}

__attribute__((visibility("default")))
int __openat64_2(int dirfd, const char *path, int flags) {
    return openat_2_impl(dirfd, path, flags, 1);
}

__attribute__((visibility("default")))
int ioctl(int fd, unsigned long req, ...) {
    va_list ap;
    va_start(ap, req);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    return ioctl_impl(fd, req, arg);
}

__attribute__((visibility("default")))
int close(int fd) {
    return close_impl(fd);
}

__attribute__((visibility("default")))
int dup(int oldfd) {
    return dup_impl(oldfd);
}

__attribute__((visibility("default")))
int dup2(int oldfd, int newfd) {
    return dup2_impl(oldfd, newfd);
}

__attribute__((visibility("default")))
int dup3(int oldfd, int newfd, int flags) {
    return dup3_impl(oldfd, newfd, flags);
}

__attribute__((visibility("default")))
int fcntl(int fd, int cmd, ...) {
    long arg = 0L;
    int has_arg = fcntl_needs_arg(cmd);
    if (has_arg) {
        va_list ap;
        va_start(ap, cmd);
        arg = va_arg(ap, long);
        va_end(ap);
    }
    return fcntl_impl(fd, cmd, has_arg, arg, 0);
}

__attribute__((visibility("default")))
int fcntl64(int fd, int cmd, ...) {
    long arg = 0L;
    int has_arg = fcntl_needs_arg(cmd);
    if (has_arg) {
        va_list ap;
        va_start(ap, cmd);
        arg = va_arg(ap, long);
        va_end(ap);
    }
    return fcntl_impl(fd, cmd, has_arg, arg, 1);
}

__attribute__((visibility("default")))
int fstat(int fd, struct z_kstat *st) {
    return fstat_impl(fd, st, 0);
}

__attribute__((visibility("default")))
int fstat64(int fd, struct z_kstat *st) {
    return fstat_impl(fd, st, 1);
}

__attribute__((visibility("default")))
int stat(const char *path, struct z_kstat *st) {
    return stat_impl(path, st, 0);
}

__attribute__((visibility("default")))
int stat64(const char *path, struct z_kstat *st) {
    return stat_impl(path, st, 1);
}

__attribute__((visibility("default")))
int fstatat(int dirfd, const char *path, struct z_kstat *st, int flags) {
    return fstatat_impl(dirfd, path, st, flags, 0);
}

__attribute__((visibility("default")))
int fstatat64(int dirfd, const char *path, struct z_kstat *st, int flags) {
    return fstatat_impl(dirfd, path, st, flags, 1);
}

__attribute__((visibility("default")))
int __xstat(int ver, const char *path, struct z_kstat *st) {
    return xstat_impl(ver, path, st, 0);
}

__attribute__((visibility("default")))
int __xstat64(int ver, const char *path, struct z_kstat *st) {
    return xstat_impl(ver, path, st, 1);
}

__attribute__((visibility("default")))
int __fxstat(int ver, int fd, struct z_kstat *st) {
    return fxstat_impl(ver, fd, st, 0);
}

__attribute__((visibility("default")))
int __fxstat64(int ver, int fd, struct z_kstat *st) {
    return fxstat_impl(ver, fd, st, 1);
}

__attribute__((visibility("default")))
int __fxstatat(int ver, int dirfd, const char *path, struct z_kstat *st, int flags) {
    return fxstatat_impl(ver, dirfd, path, st, flags, 0);
}

__attribute__((visibility("default")))
int __fxstatat64(int ver, int dirfd, const char *path, struct z_kstat *st, int flags) {
    return fxstatat_impl(ver, dirfd, path, st, flags, 1);
}

__attribute__((visibility("default")))
int drmGetDevices2(uint32_t flags, z_drmDevice **devices, int max_devices) {
    return drmGetDevices2_core(flags, devices, max_devices, __builtin_return_address(0));
}

__attribute__((visibility("default")))
int drmGetDevices(z_drmDevice **devices, int max_devices) {
    return drmGetDevices_core(devices, max_devices, __builtin_return_address(0));
}

__attribute__((visibility("default")))
int drmGetDevice2(int fd, uint32_t flags, z_drmDevice **device) {
    return drmGetDevice2_impl(fd, flags, device);
}

__attribute__((visibility("default")))
int drmGetDevice(int fd, z_drmDevice **device) {
    return drmGetDevice_impl(fd, device);
}

__attribute__((visibility("default")))
void drmFreeDevice(z_drmDevice **device) {
    drmFreeDevice_impl(device);
}

__attribute__((visibility("default")))
void drmFreeDevices(z_drmDevice **devices, int count) {
    drmFreeDevices_impl(devices, count);
}

__attribute__((visibility("default")))
z_drmVersion *drmGetVersion(int fd) {
    return drmGetVersion_impl(fd);
}

__attribute__((visibility("default")))
void drmFreeVersion(z_drmVersion *v) {
    drmFreeVersion_impl(v);
}

__attribute__((visibility("default")))
int drmGetNodeTypeFromFd(int fd) {
    return drmGetNodeTypeFromFd_impl(fd);
}

__attribute__((visibility("default")))
char *drmGetRenderDeviceNameFromFd(int fd) {
    return drmGetRenderDeviceNameFromFd_impl(fd);
}

__attribute__((visibility("default")))
char *drmGetDeviceNameFromFd2(int fd) {
    return drmGetDeviceNameFromFd2_impl(fd);
}

__attribute__((visibility("default")))
char *drmGetDeviceNameFromFd(int fd) {
    return drmGetDeviceNameFromFd_impl(fd);
}

__attribute__((visibility("default")))
int drmGetCap(int fd, uint64_t capability, uint64_t *value) {
    return drmGetCap_impl(fd, capability, value);
}

__attribute__((visibility("default")))
void *gbm_create_device(int fd) {
    return gbm_create_device_impl(fd);
}

__attribute__((visibility("default")))
void gbm_device_destroy(void *gbm) {
    gbm_device_destroy_impl(gbm);
}

__attribute__((visibility("default")))
int gbm_device_get_fd(void *gbm) {
    return gbm_device_get_fd_impl(gbm);
}

__attribute__((visibility("default")))
const char *gbm_device_get_backend_name(void *gbm) {
    return gbm_device_get_backend_name_impl(gbm);
}

__attribute__((visibility("default")))
int gbm_device_is_format_supported(void *gbm, uint32_t format, uint32_t flags) {
    return gbm_device_is_format_supported_impl(gbm, format, flags);
}

__attribute__((visibility("default")))
int gbm_device_get_format_modifier_plane_count(void *gbm, uint32_t format, uint64_t modifier) {
    return gbm_device_get_format_modifier_plane_count_impl(gbm, format, modifier);
}

__attribute__((visibility("default")))
void *gbm_bo_create(void *gbm, uint32_t width, uint32_t height, uint32_t format, uint32_t flags) {
    return gbm_bo_create_impl(gbm, width, height, format, flags);
}

__attribute__((visibility("default")))
void *gbm_bo_create_with_modifiers(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                   const uint64_t *modifiers, const unsigned int count) {
    return gbm_bo_create_with_modifiers_impl(gbm, width, height, format, modifiers, count);
}

__attribute__((visibility("default")))
void *gbm_bo_create_with_modifiers2(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                    const uint64_t *modifiers, const unsigned int count, uint32_t flags) {
    return gbm_bo_create_with_modifiers2_impl(gbm, width, height, format, modifiers, count, flags);
}

__attribute__((visibility("default")))
void *gbm_bo_import(void *gbm, uint32_t type, void *buffer, uint32_t usage) {
    return gbm_bo_import_impl(gbm, type, buffer, usage);
}

__attribute__((visibility("default")))
void *gbm_bo_map(void *bo_p, uint32_t x, uint32_t y, uint32_t width, uint32_t height,
                 uint32_t flags, uint32_t *stride, void **map_data) {
    return gbm_bo_map_impl(bo_p, x, y, width, height, flags, stride, map_data);
}

__attribute__((visibility("default")))
void gbm_bo_unmap(void *bo_p, void *map_data) {
    gbm_bo_unmap_impl(bo_p, map_data);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_width(void *bo_p) {
    return gbm_bo_get_width_impl(bo_p);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_height(void *bo_p) {
    return gbm_bo_get_height_impl(bo_p);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_stride(void *bo_p) {
    return gbm_bo_get_stride_impl(bo_p);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_stride_for_plane(void *bo_p, int plane) {
    return gbm_bo_get_stride_for_plane_impl(bo_p, plane);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_format(void *bo_p) {
    return gbm_bo_get_format_impl(bo_p);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_bpp(void *bo_p) {
    return gbm_bo_get_bpp_impl(bo_p);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_offset(void *bo_p, int plane) {
    return gbm_bo_get_offset_impl(bo_p, plane);
}

__attribute__((visibility("default")))
void *gbm_bo_get_device(void *bo_p) {
    return gbm_bo_get_device_impl(bo_p);
}

__attribute__((visibility("default")))
union z_gbm_bo_handle gbm_bo_get_handle(void *bo_p) {
    return gbm_bo_get_handle_impl(bo_p);
}

__attribute__((visibility("default")))
union z_gbm_bo_handle gbm_bo_get_handle_for_plane(void *bo_p, int plane) {
    return gbm_bo_get_handle_for_plane_impl(bo_p, plane);
}

__attribute__((visibility("default")))
int gbm_bo_get_fd(void *bo_p) {
    return gbm_bo_get_fd_impl(bo_p);
}

__attribute__((visibility("default")))
int gbm_bo_get_fd_for_plane(void *bo_p, int plane) {
    return gbm_bo_get_fd_for_plane_impl(bo_p, plane);
}

__attribute__((visibility("default")))
uint64_t gbm_bo_get_modifier(void *bo_p) {
    return gbm_bo_get_modifier_impl(bo_p);
}

__attribute__((visibility("default")))
int gbm_bo_get_plane_count(void *bo_p) {
    return gbm_bo_get_plane_count_impl(bo_p);
}

__attribute__((visibility("default")))
int gbm_bo_write(void *bo_p, const void *buf, size_t count) {
    return gbm_bo_write_impl(bo_p, buf, count);
}

__attribute__((visibility("default")))
void gbm_bo_set_user_data(void *bo_p, void *data, void (*destroy_user_data)(void *, void *)) {
    gbm_bo_set_user_data_impl(bo_p, data, destroy_user_data);
}

__attribute__((visibility("default")))
void *gbm_bo_get_user_data(void *bo_p) {
    return gbm_bo_get_user_data_impl(bo_p);
}

__attribute__((visibility("default")))
void gbm_bo_destroy(void *bo_p) {
    gbm_bo_destroy_impl(bo_p);
}
