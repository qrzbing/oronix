/*
 * Comprehensive host C test suite for app/jni/gpu/vgbm.c (libvgbm.so).
 *
 * Groups:
 *   B1: ABI layout checks (drmPlatformBusInfo[512], drmDevice, drmVersion, ioctl codes, gbm structs)
 *   B2: Dual-LD_PRELOAD chaining with libzinkkopper_host.so in BOTH stacking orders (A:B and B:A)
 *   B3: z_guest_strdup() RTLD_DEFAULT allocator safety (custom canary malloc/free in main exe)
 *   B4: gbm_bo_* lifecycle, memfd DMA_HEAP_IOCTL_ALLOC + DMA_BUF_IOCTL_SYNC, overflow/truncated
 *       rejection, map-struct failure SYNC_END-before-munmap, and foreign pointer safety
 *   B5: open* / ioctl / fstat / stat / fstatat / dup* / fcntl / close / errno / (uint32_t)req
 *       sign-extension, zero collision with real /dev/dma_heap/system fds, and dlsym handle check
 *   B6: Layer 2 self-check inertness (non-Chromium binary, ELECTRON_RUN_AS_NODE=1 even with
 *       ORONIX_VGBM_FORCE_SELF=1, ORONIX_DISABLE_VGBM=1, chrome_crashpad_handler, real icudtl+pak)
 *   B7: Real DT_NEEDED constructor errno regression (open/stat before vgbm_ctor() runs)
 *
 * Quad-compiled:
 *   -DMOCK_GBM_SO           -> build/host/libgbm_mock.so
 *   -DMOCK_DRM_SO           -> build/host/libdrm_mock.so
 *   -DMOCK_DTNEEDED_CTOR_SO -> build/host/libmock_dtneeded_ctor.so
 *   default                 -> build/vgbm_test
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef MOCK_GBM_SO

static int g_mock_gbm_dev_obj;
static int g_mock_gbm_bo_obj;
static int g_mock_gbm_create_calls;
static int g_mock_gbm_destroy_calls;
static int g_mock_gbm_bo_width_calls;

__attribute__((visibility("default")))
void *gbm_create_device(int fd) {
    (void)fd;
    g_mock_gbm_create_calls++;
    return &g_mock_gbm_dev_obj;
}

__attribute__((visibility("default")))
void gbm_device_destroy(void *gbm) {
    if (gbm == &g_mock_gbm_dev_obj) g_mock_gbm_destroy_calls++;
}

__attribute__((visibility("default")))
const char *gbm_device_get_backend_name(void *gbm) {
    return (gbm == &g_mock_gbm_dev_obj) ? "mock_real_gbm" : NULL;
}

__attribute__((visibility("default")))
void *gbm_bo_create(void *gbm, uint32_t w, uint32_t h, uint32_t fmt, uint32_t flags) {
    (void)w; (void)h; (void)fmt; (void)flags;
    return (gbm == &g_mock_gbm_dev_obj) ? &g_mock_gbm_bo_obj : NULL;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_width(void *bo) {
    if (bo == &g_mock_gbm_bo_obj) {
        g_mock_gbm_bo_width_calls++;
        return 777U;
    }
    return 0U;
}

__attribute__((visibility("default")))
void gbm_bo_destroy(void *bo) {
    (void)bo;
}

__attribute__((visibility("default")))
void mock_gbm_get_state(void **raw_create, void **mock_dev, void **mock_bo,
                        int *create_calls, int *destroy_calls, int *bo_w_calls) {
    if (raw_create) *raw_create = (void *)gbm_create_device;
    if (mock_dev) *mock_dev = &g_mock_gbm_dev_obj;
    if (mock_bo) *mock_bo = &g_mock_gbm_bo_obj;
    if (create_calls) *create_calls = g_mock_gbm_create_calls;
    if (destroy_calls) *destroy_calls = g_mock_gbm_destroy_calls;
    if (bo_w_calls) *bo_w_calls = g_mock_gbm_bo_width_calls;
}

__attribute__((visibility("default")))
void mock_gbm_reset(void) {
    g_mock_gbm_create_calls = 0;
    g_mock_gbm_destroy_calls = 0;
    g_mock_gbm_bo_width_calls = 0;
}

#elif defined(MOCK_DRM_SO)

typedef struct {
    char fullname[512];
} MockDrmPlatformBusInfo;

typedef struct {
    char **compatible;
} MockDrmPlatformDeviceInfo;

typedef struct {
    char **nodes;
    int available_nodes;
    int bustype;
    union { void *pci; void *usb; MockDrmPlatformBusInfo *platform; void *host1x; } businfo;
    union { void *pci; void *usb; MockDrmPlatformDeviceInfo *platform; void *host1x; } deviceinfo;
} MockDrmDevice;

static int g_mock_drm_real_count;
static MockDrmDevice g_mock_real_dev;

__attribute__((visibility("default")))
void mock_drm_set_real_count(int cnt) {
    g_mock_drm_real_count = cnt;
}

__attribute__((visibility("default")))
void *mock_drm_real_dev_ptr(void) {
    return &g_mock_real_dev;
}

__attribute__((visibility("default")))
int drmGetDevices2(uint32_t flags, MockDrmDevice **devices, int max_devices) {
    (void)flags;
    if (g_mock_drm_real_count > 0) {
        if (devices && max_devices > 0) devices[0] = &g_mock_real_dev;
        return g_mock_drm_real_count;
    }
    return 0;
}

#elif defined(MOCK_DTNEEDED_CTOR_SO)

#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>

static int g_dt_ctor_ran;
static int g_dt_open_ret;
static int g_dt_open_errno;
static int g_dt_stat_ret;
static int g_dt_stat_errno;
static void *g_dt_open_addr;
static void *g_dt_stat_addr;

__attribute__((constructor))
static void mock_dtneeded_ctor(void) {
    const char *volatile bad_path = "/nonexistent-vgbm-ctor-test";
    struct stat st;
    errno = EPERM;
    g_dt_open_ret = open(bad_path, O_RDONLY);
    g_dt_open_errno = errno;
    errno = EAGAIN;
    g_dt_stat_ret = stat(bad_path, &st);
    g_dt_stat_errno = errno;
    g_dt_open_addr = (void *)open;
    g_dt_stat_addr = (void *)stat;
    g_dt_ctor_ran = 1;
}

__attribute__((visibility("default")))
void mock_dtneeded_get_results(int *ran, int *open_ret, int *open_err,
                               int *stat_ret, int *stat_err,
                               void **open_addr, void **stat_addr) {
    if (ran) *ran = g_dt_ctor_ran;
    if (open_ret) *open_ret = g_dt_open_ret;
    if (open_err) *open_err = g_dt_open_errno;
    if (stat_ret) *stat_ret = g_dt_stat_ret;
    if (stat_err) *stat_err = g_dt_stat_errno;
    if (open_addr) *open_addr = g_dt_open_addr;
    if (stat_addr) *stat_addr = g_dt_stat_addr;
}

#else /* Test driver */

#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__has_include)
#if __has_include(<xf86drm.h>)
#include <xf86drm.h>
#define HAVE_SYS_XF86DRM 1
#endif
#if __has_include(<gbm.h>)
#include <gbm.h>
#define HAVE_SYS_GBM 1
#endif
#endif

/* ---- ABI mirror structs (B1) ---- */
typedef struct {
    char fullname[512];
} TestDrmPlatformBusInfo;

typedef struct {
    char **compatible;
} TestDrmPlatformDeviceInfo;

typedef struct {
    char **nodes;
    int available_nodes;
    int bustype;
    union {
        void *pci;
        void *usb;
        TestDrmPlatformBusInfo *platform;
        void *host1x;
    } businfo;
    union {
        void *pci;
        void *usb;
        TestDrmPlatformDeviceInfo *platform;
        void *host1x;
    } deviceinfo;
} TestDrmDevice;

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
} TestDrmVersion;

struct test_drm_version_ioc {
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

struct test_drm_get_cap_ioc {
    uint64_t capability;
    uint64_t value;
};

struct test_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

struct test_dma_buf_sync {
    uint64_t flags;
};

union test_gbm_bo_handle {
    void *ptr;
    int32_t s32;
    uint32_t u32;
    int64_t s64;
    uint64_t u64;
};

struct test_gbm_import_fd_data {
    int fd;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
};

struct test_gbm_import_fd_modifier_data {
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t num_fds;
    int fds[4];
    int strides[4];
    int offsets[4];
    uint64_t modifier;
};

typedef struct {
    char extensionName[256];
    uint32_t specVersion;
} TestVkExtProps;

#define T_DRM_IOCTL_VERSION       0xC0406400UL
#define T_DRM_IOCTL_GET_CAP       0xC010640CUL
#define T_DMA_HEAP_IOCTL_ALLOC    0xC0184800UL
#define T_DMA_BUF_IOCTL_SYNC      0x40086200UL
#define T_DMA_BUF_SYNC_READ       1ULL
#define T_DMA_BUF_SYNC_WRITE      2ULL
#define T_DMA_BUF_SYNC_START      0ULL
#define T_DMA_BUF_SYNC_END        4ULL

#define T_DRM_CAP_DUMB_BUFFER         1ULL
#define T_DRM_CAP_PRIME               5ULL
#define T_DRM_CAP_TIMESTAMP_MONOTONIC 6ULL
#define T_DRM_CAP_ADDFB2_MODIFIERS    0x10ULL
#define T_DRM_CAP_SYNCOBJ             0x13ULL

#define T_DRM_MOD_LINEAR          0ULL
#define T_DRM_MOD_INVALID         0x00ffffffffffffffULL
#define T_DRM_MOD_UBWC            0x0500000000000001ULL
#define T_GBM_USE_PROTECTED       (1U << 5)
#define T_GBM_TRANSFER_READ       (1U << 0)
#define T_GBM_TRANSFER_WRITE      (1U << 1)
#define T_GBM_IMPORT_FD           0x5503U
#define T_GBM_IMPORT_FD_MODIFIER  0x5504U
#define T_DRM_FMT_ARGB8888        0x34325241U
#define T_DRM_FMT_XRGB8888        0x34325258U
#define T_DRM_FMT_ABGR16161616F   0x48344241U

/* ---- B3: Custom RTLD_DEFAULT canary malloc/free in main executable ---- */
extern void *__libc_malloc(size_t size);
extern void __libc_free(void *ptr);

#define CANARY_MAGIC_LIVE 0xCA4A8101A55A0001ULL
#define CANARY_MAGIC_DEAD 0xDEADFEED00000000ULL

static int g_canary_alloc_active = 0;
static uint8_t g_canary_arena[4096] __attribute__((aligned(16)));
static size_t g_canary_used = 0;
static int g_canary_alloc_count = 0;
static int g_canary_free_count = 0;

struct canary_hdr {
    uint64_t magic;
    uint64_t size;
};

void *malloc(size_t sz) {
    if (__atomic_load_n(&g_canary_alloc_active, __ATOMIC_ACQUIRE)) {
        size_t need = sizeof(struct canary_hdr) + ((sz + 15U) & ~15U);
        if (g_canary_used + need <= sizeof(g_canary_arena)) {
            struct canary_hdr *h = (struct canary_hdr *)(g_canary_arena + g_canary_used);
            g_canary_used += need;
            h->magic = CANARY_MAGIC_LIVE;
            h->size = sz;
            g_canary_alloc_count++;
            return (void *)(h + 1);
        }
    }
    return __libc_malloc(sz);
}

void free(void *p) {
    if (p && (uintptr_t)p >= (uintptr_t)g_canary_arena &&
        (uintptr_t)p < (uintptr_t)(g_canary_arena + sizeof(g_canary_arena))) {
        struct canary_hdr *h = ((struct canary_hdr *)p) - 1;
        assert(h->magic == CANARY_MAGIC_LIVE);
        h->magic = CANARY_MAGIC_DEAD;
        g_canary_free_count++;
        return;
    }
    __libc_free(p);
}

/* ---- Virtual environment & syscall hooks for libvgbm_host.so & libzinkkopper_host.so ---- */
static int g_mock_active = 0;
static int g_fake_dmabuf = 0;
static int g_fake_dmabuf_heap = 0;
static int g_fake_nosync = 0;
static int g_fake_kgsl = 0;
static int g_fake_mali = 0;
static int g_fake_render128 = 0;
static int g_fake_dmaheap_readable = 0;

static int g_heap_mock_fds[64];
static int g_heap_mock_n = 0;
static int g_inject_alloc_eintr = 0;
static int g_inject_sync_eintr = 0;
static int g_inject_anon_mmap_fail = 0;
static int g_sync_start_cnt = 0;
static int g_sync_end_cnt = 0;
static int g_alloc_cnt = 0;

static void mock_reset_all(void) {
    g_mock_active = 1;
    g_fake_dmabuf = 1;
    g_fake_dmabuf_heap = 1;
    g_fake_nosync = 0;
    g_fake_kgsl = 1;
    g_fake_mali = 0;
    g_fake_render128 = 0;
    g_fake_dmaheap_readable = 1;
    g_heap_mock_n = 0;
    g_inject_alloc_eintr = 0;
    g_inject_sync_eintr = 0;
    g_inject_anon_mmap_fail = 0;
    g_sync_start_cnt = 0;
    g_sync_end_cnt = 0;
    g_alloc_cnt = 0;
}

static int is_mock_heap_fd(int fd) {
    for (int i = 0; i < g_heap_mock_n; i++) {
        if (g_heap_mock_fds[i] == fd) return 1;
    }
    return 0;
}

static void add_mock_heap_fd(int fd) {
    if (g_heap_mock_n < 64) g_heap_mock_fds[g_heap_mock_n++] = fd;
}

static void del_mock_heap_fd(int fd) {
    for (int i = 0; i < g_heap_mock_n; i++) {
        if (g_heap_mock_fds[i] == fd) {
            g_heap_mock_fds[i] = g_heap_mock_fds[--g_heap_mock_n];
            return;
        }
    }
}

/* Also exported via -rdynamic for libzinkkopper_host.so in B2 dual-LD_PRELOAD tests. */
int access(const char *path, int mode) {
    if (g_mock_active) {
        if (strcmp(path, "/dev/kgsl-3d0") == 0) {
            if (g_fake_kgsl) return 0;
            errno = ENOENT; return -1;
        }
        if (strcmp(path, "/dev/mali0") == 0) {
            if (g_fake_mali) return 0;
            errno = ENOENT; return -1;
        }
        if (strcmp(path, "/run/user/0/wl-dmabuf") == 0) {
            if (g_fake_dmabuf) return 0;
            errno = ENOENT; return -1;
        }
        if (strcmp(path, "/run/user/0/wl-dmabuf-nosync") == 0) {
            if (g_fake_nosync) return 0;
            errno = ENOENT; return -1;
        }
        if (strcmp(path, "/run/user/0/wl-dmabuf-heap") == 0) {
            if (g_fake_dmabuf_heap) return 0;
            errno = ENOENT; return -1;
        }
        if (strcmp(path, "/dev/dri/renderD128") == 0) {
            if (g_fake_render128) return 0;
            errno = EACCES; return -1;
        }
        if (strcmp(path, "/dev/dma_heap/system") == 0) {
            if (g_fake_dmaheap_readable) return 0;
            errno = ENOENT; return -1;
        }
    }
    return (int)syscall(SYS_faccessat, AT_FDCWD, path, mode, 0);
}

/* Weak syscall hook called by libvgbm_host.so (-DVGBM_HOST_TEST). */
long vgbm_test_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5, int *handled) {
    (void)a5;
    if (!g_mock_active) return 0;

    if (nr == SYS_faccessat) {
        const char *path = (const char *)a1;
        if (!path) return 0;
        if (strcmp(path, "/run/user/0/wl-dmabuf") == 0) {
            *handled = 1; return g_fake_dmabuf ? 0 : -ENOENT;
        }
        if (strcmp(path, "/run/user/0/wl-dmabuf-heap") == 0) {
            *handled = 1; return g_fake_dmabuf_heap ? 0 : -ENOENT;
        }
        if (strcmp(path, "/dev/dri/renderD128") == 0) {
            *handled = 1; return g_fake_render128 ? 0 : -EACCES;
        }
        if (strcmp(path, "/dev/kgsl-3d0") == 0) {
            *handled = 1; return g_fake_kgsl ? 0 : -ENOENT;
        }
        if (strcmp(path, "/dev/mali0") == 0) {
            *handled = 1; return g_fake_mali ? 0 : -ENOENT;
        }
        if (strcmp(path, "/dev/dma_heap/system") == 0) {
            *handled = 1; return g_fake_dmaheap_readable ? 0 : -ENOENT;
        }
    } else if (nr == SYS_openat) {
        const char *path = (const char *)a1;
        if (path && strcmp(path, "/dev/dma_heap/system") == 0) {
            *handled = 1;
            if (!g_fake_dmaheap_readable) return -ENOENT;
            int fd = (int)syscall(SYS_memfd_create, "mock-dma-heap", (unsigned int)MFD_CLOEXEC);
            if (fd < 0) return -errno;
            add_mock_heap_fd(fd);
            return fd;
        }
    } else if (nr == SYS_close) {
        int fd = (int)a0;
        if (is_mock_heap_fd(fd)) del_mock_heap_fd(fd);
    } else if (nr == SYS_ioctl) {
        int fd = (int)a0;
        unsigned long req = (unsigned long)a1;
        if (req == T_DMA_HEAP_IOCTL_ALLOC && is_mock_heap_fd(fd)) {
            *handled = 1;
            if (g_inject_alloc_eintr > 0) {
                g_inject_alloc_eintr--;
                return -EINTR;
            }
            struct test_dma_heap_alloc *al = (struct test_dma_heap_alloc *)a2;
            if (!al || al->len == 0) return -EINVAL;
            unsigned int mflags = (al->fd_flags & O_CLOEXEC) ? MFD_CLOEXEC : 0U;
            int bfd = (int)syscall(SYS_memfd_create, "vgbm-dmabuf", mflags);
            if (bfd < 0) return -errno;
            if (ftruncate(bfd, (off_t)al->len) != 0) {
                int e = errno;
                syscall(SYS_close, bfd);
                return -e;
            }
            al->fd = (uint32_t)bfd;
            g_alloc_cnt++;
            return 0;
        }
        if (req == T_DMA_BUF_IOCTL_SYNC) {
            *handled = 1;
            if (g_inject_sync_eintr > 0) {
                g_inject_sync_eintr--;
                return -EINTR;
            }
            struct test_dma_buf_sync *sy = (struct test_dma_buf_sync *)a2;
            if (!sy) return -EFAULT;
            if (sy->flags & T_DMA_BUF_SYNC_END) g_sync_end_cnt++;
            else g_sync_start_cnt++;
            return 0;
        }
    } else if (nr == SYS_mmap) {
        int flags = (int)a3;
        int fd = (int)a4;
        if ((flags & MAP_ANONYMOUS) && fd == -1 && g_inject_anon_mmap_fail > 0) {
            g_inject_anon_mmap_fail--;
            *handled = 1;
            return -ENOMEM;
        }
    }
    return 0;
}

/* Exported libvgbm symbols resolved via dlsym(RTLD_DEFAULT, ...) */
typedef int (*fn_drmGetDevices2)(uint32_t, TestDrmDevice **, int);
typedef int (*fn_drmGetDevices)(TestDrmDevice **, int);
typedef int (*fn_drmGetDevice2)(int, uint32_t, TestDrmDevice **);
typedef int (*fn_drmGetDevice)(int, TestDrmDevice **);
typedef void (*fn_drmFreeDevice)(TestDrmDevice **);
typedef void (*fn_drmFreeDevices)(TestDrmDevice **, int);
typedef TestDrmVersion *(*fn_drmGetVersion)(int);
typedef void (*fn_drmFreeVersion)(TestDrmVersion *);
typedef int (*fn_drmGetNodeTypeFromFd)(int);
typedef char *(*fn_drmGetRenderDeviceNameFromFd)(int);
typedef char *(*fn_drmGetDeviceNameFromFd2)(int);
typedef char *(*fn_drmGetDeviceNameFromFd)(int);
typedef int (*fn_drmGetCap)(int, uint64_t, uint64_t *);

typedef void *(*fn_gbm_create_device)(int);
typedef void (*fn_gbm_device_destroy)(void *);
typedef int (*fn_gbm_device_get_fd)(void *);
typedef const char *(*fn_gbm_device_get_backend_name)(void *);
typedef int (*fn_gbm_device_is_format_supported)(void *, uint32_t, uint32_t);
typedef int (*fn_gbm_device_get_format_modifier_plane_count)(void *, uint32_t, uint64_t);
typedef void *(*fn_gbm_bo_create)(void *, uint32_t, uint32_t, uint32_t, uint32_t);
typedef void *(*fn_gbm_bo_create_with_modifiers)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int);
typedef void *(*fn_gbm_bo_create_with_modifiers2)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int, uint32_t);
typedef void *(*fn_gbm_bo_import)(void *, uint32_t, void *, uint32_t);
typedef void *(*fn_gbm_bo_map)(void *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t *, void **);
typedef void (*fn_gbm_bo_unmap)(void *, void *);
typedef uint32_t (*fn_gbm_bo_get_width)(void *);
typedef uint32_t (*fn_gbm_bo_get_height)(void *);
typedef uint32_t (*fn_gbm_bo_get_stride)(void *);
typedef uint32_t (*fn_gbm_bo_get_stride_for_plane)(void *, int);
typedef uint32_t (*fn_gbm_bo_get_format)(void *);
typedef uint32_t (*fn_gbm_bo_get_bpp)(void *);
typedef uint32_t (*fn_gbm_bo_get_offset)(void *, int);
typedef void *(*fn_gbm_bo_get_device)(void *);
typedef union test_gbm_bo_handle (*fn_gbm_bo_get_handle)(void *);
typedef union test_gbm_bo_handle (*fn_gbm_bo_get_handle_for_plane)(void *, int);
typedef int (*fn_gbm_bo_get_fd)(void *);
typedef int (*fn_gbm_bo_get_fd_for_plane)(void *, int);
typedef uint64_t (*fn_gbm_bo_get_modifier)(void *);
typedef int (*fn_gbm_bo_get_plane_count)(void *);
typedef int (*fn_gbm_bo_write)(void *, const void *, size_t);
typedef void (*fn_gbm_bo_set_user_data)(void *, void *, void (*)(void *, void *));
typedef void *(*fn_gbm_bo_get_user_data)(void *);
typedef void (*fn_gbm_bo_destroy)(void *);

extern int __open_2(const char *path, int flags);
extern int __openat_2(int dirfd, const char *path, int flags);
extern void mock_dtneeded_get_results(int *ran, int *open_ret, int *open_err,
                                      int *stat_ret, int *stat_err,
                                      void **open_addr, void **stat_addr);

#if defined(__aarch64__)
#define TEST_STAT_VER 0
#elif defined(__x86_64__)
#define TEST_STAT_VER 1
#else
#error "unsupported arch"
#endif

typedef int (*fn_xstat)(int, const char *, struct stat *);
typedef int (*fn_fxstat)(int, int, struct stat *);
typedef int (*fn_fxstatat)(int, int, const char *, struct stat *, int);

static void copy_file(const char *src, const char *dst) {
    int in = open(src, O_RDONLY);
    assert(in >= 0);
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    assert(out >= 0);
    char buf[8192];
    ssize_t n;
    while ((n = read(in, buf, sizeof(buf))) > 0) {
        assert(write(out, buf, (size_t)n) == n);
    }
    assert(n == 0);
    close(in);
    close(out);
}

static void touch_file(const char *path) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    assert(fd >= 0);
    close(fd);
}

/* ---- B1: ABI layout checks ---- */
static void test_b1_abi_layout(void) {
    _Static_assert(sizeof(TestDrmPlatformBusInfo) == 512, "DRM_PLATFORM_DEVICE_NAME_LEN == 512");
    _Static_assert(sizeof(TestDrmDevice) == 32, "drmDevice LP64 size");
    _Static_assert(sizeof(TestDrmVersion) == 56, "drmVersion LP64 size");
    _Static_assert(sizeof(struct test_drm_version_ioc) == 64, "drm_version ioctl size");
    _Static_assert(sizeof(struct test_drm_get_cap_ioc) == 16, "drm_get_cap ioctl size");
    _Static_assert(sizeof(struct test_dma_heap_alloc) == 24, "dma_heap_alloc size");
    _Static_assert(sizeof(struct test_dma_buf_sync) == 8, "dma_buf_sync size");
    _Static_assert(sizeof(struct test_gbm_import_fd_data) == 20, "gbm_import_fd_data size");
    _Static_assert(sizeof(struct test_gbm_import_fd_modifier_data) == 72, "gbm_import_fd_modifier_data size");

    assert((unsigned long)_IOWR('d', 0x00, struct test_drm_version_ioc) == T_DRM_IOCTL_VERSION);
    assert((unsigned long)_IOWR('d', 0x0c, struct test_drm_get_cap_ioc) == T_DRM_IOCTL_GET_CAP);
    assert((unsigned long)_IOWR('H', 0x00, struct test_dma_heap_alloc) == T_DMA_HEAP_IOCTL_ALLOC);
    assert((unsigned long)_IOW('b', 0x00, struct test_dma_buf_sync) == T_DMA_BUF_IOCTL_SYNC);

#ifdef HAVE_SYS_XF86DRM
    _Static_assert(DRM_PLATFORM_DEVICE_NAME_LEN == 512, "system xf86drm platform name len");
    _Static_assert(sizeof(drmPlatformBusInfo) == sizeof(TestDrmPlatformBusInfo), "drmPlatformBusInfo match");
    _Static_assert(sizeof(drmDevice) == sizeof(TestDrmDevice), "drmDevice match");
    _Static_assert(sizeof(drmVersion) == sizeof(TestDrmVersion), "drmVersion match");
#endif
#ifdef HAVE_SYS_GBM
    _Static_assert(sizeof(struct gbm_import_fd_data) == sizeof(struct test_gbm_import_fd_data), "gbm_import_fd_data match");
    _Static_assert(sizeof(struct gbm_import_fd_modifier_data) == sizeof(struct test_gbm_import_fd_modifier_data), "gbm_import_fd_modifier_data match");
#endif
}

/* ---- B3: z_guest_strdup RTLD_DEFAULT allocator safety ---- */
static void test_b3_guest_strdup_allocator(void) {
    mock_reset_all();
    fn_drmGetRenderDeviceNameFromFd p_render =
        (fn_drmGetRenderDeviceNameFromFd)dlsym(RTLD_DEFAULT, "drmGetRenderDeviceNameFromFd");
    fn_drmGetDeviceNameFromFd2 p_dev2 =
        (fn_drmGetDeviceNameFromFd2)dlsym(RTLD_DEFAULT, "drmGetDeviceNameFromFd2");
    fn_drmGetDeviceNameFromFd p_dev =
        (fn_drmGetDeviceNameFromFd)dlsym(RTLD_DEFAULT, "drmGetDeviceNameFromFd");
    assert(p_render && p_dev2 && p_dev);

    int vfd = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    assert(vfd >= 0);

    g_canary_used = 0;
    g_canary_alloc_count = 0;
    g_canary_free_count = 0;
    __atomic_store_n(&g_canary_alloc_active, 1, __ATOMIC_RELEASE);

    char *s1 = p_render(vfd);
    char *s2 = p_dev2(vfd);
    char *s3 = p_dev(vfd);

    __atomic_store_n(&g_canary_alloc_active, 0, __ATOMIC_RELEASE);

    assert(s1 != NULL && s2 != NULL && s3 != NULL);
    assert(g_canary_alloc_count == 3);
    assert((uintptr_t)s1 >= (uintptr_t)g_canary_arena && (uintptr_t)s1 < (uintptr_t)(g_canary_arena + sizeof(g_canary_arena)));
    assert((uintptr_t)s2 >= (uintptr_t)g_canary_arena && (uintptr_t)s2 < (uintptr_t)(g_canary_arena + sizeof(g_canary_arena)));
    assert((uintptr_t)s3 >= (uintptr_t)g_canary_arena && (uintptr_t)s3 < (uintptr_t)(g_canary_arena + sizeof(g_canary_arena)));
    assert(strcmp(s1, "/dev/dri/renderD191") == 0);
    assert(strcmp(s2, "/dev/dri/renderD191") == 0);
    assert(strcmp(s3, "/dev/dri/renderD191") == 0);

    free(s1);
    free(s2);
    free(s3);
    assert(g_canary_free_count == 3);
    close(vfd);
}

static int g_ud_destroyed = 0;
static void *g_ud_seen_bo = NULL;
static void *g_ud_seen_ptr = NULL;
static void test_bo_ud_cb(void *bo, void *data) {
    g_ud_destroyed++;
    g_ud_seen_bo = bo;
    g_ud_seen_ptr = data;
}

/* ---- B4: gbm_bo_* lifecycle, overflow/truncated rejection & foreign pointer safety ---- */
static void test_b4_gbm_lifecycle(void) {
    mock_reset_all();
    fn_gbm_create_device p_create_dev = (fn_gbm_create_device)dlsym(RTLD_DEFAULT, "gbm_create_device");
    fn_gbm_device_destroy p_destroy_dev = (fn_gbm_device_destroy)dlsym(RTLD_DEFAULT, "gbm_device_destroy");
    fn_gbm_device_get_fd p_dev_fd = (fn_gbm_device_get_fd)dlsym(RTLD_DEFAULT, "gbm_device_get_fd");
    fn_gbm_device_get_backend_name p_dev_name = (fn_gbm_device_get_backend_name)dlsym(RTLD_DEFAULT, "gbm_device_get_backend_name");
    fn_gbm_device_is_format_supported p_fmt_ok = (fn_gbm_device_is_format_supported)dlsym(RTLD_DEFAULT, "gbm_device_is_format_supported");
    fn_gbm_device_get_format_modifier_plane_count p_mod_planes = (fn_gbm_device_get_format_modifier_plane_count)dlsym(RTLD_DEFAULT, "gbm_device_get_format_modifier_plane_count");
    fn_gbm_bo_create p_bo_create = (fn_gbm_bo_create)dlsym(RTLD_DEFAULT, "gbm_bo_create");
    fn_gbm_bo_create_with_modifiers p_bo_create_mod = (fn_gbm_bo_create_with_modifiers)dlsym(RTLD_DEFAULT, "gbm_bo_create_with_modifiers");
    fn_gbm_bo_create_with_modifiers2 p_bo_create_mod2 = (fn_gbm_bo_create_with_modifiers2)dlsym(RTLD_DEFAULT, "gbm_bo_create_with_modifiers2");
    fn_gbm_bo_import p_bo_import = (fn_gbm_bo_import)dlsym(RTLD_DEFAULT, "gbm_bo_import");
    fn_gbm_bo_map p_bo_map = (fn_gbm_bo_map)dlsym(RTLD_DEFAULT, "gbm_bo_map");
    fn_gbm_bo_unmap p_bo_unmap = (fn_gbm_bo_unmap)dlsym(RTLD_DEFAULT, "gbm_bo_unmap");
    fn_gbm_bo_get_width p_bo_w = (fn_gbm_bo_get_width)dlsym(RTLD_DEFAULT, "gbm_bo_get_width");
    fn_gbm_bo_get_height p_bo_h = (fn_gbm_bo_get_height)dlsym(RTLD_DEFAULT, "gbm_bo_get_height");
    fn_gbm_bo_get_stride p_bo_stride = (fn_gbm_bo_get_stride)dlsym(RTLD_DEFAULT, "gbm_bo_get_stride");
    fn_gbm_bo_get_stride_for_plane p_bo_stride_p = (fn_gbm_bo_get_stride_for_plane)dlsym(RTLD_DEFAULT, "gbm_bo_get_stride_for_plane");
    fn_gbm_bo_get_format p_bo_fmt = (fn_gbm_bo_get_format)dlsym(RTLD_DEFAULT, "gbm_bo_get_format");
    fn_gbm_bo_get_bpp p_bo_bpp = (fn_gbm_bo_get_bpp)dlsym(RTLD_DEFAULT, "gbm_bo_get_bpp");
    fn_gbm_bo_get_offset p_bo_off = (fn_gbm_bo_get_offset)dlsym(RTLD_DEFAULT, "gbm_bo_get_offset");
    fn_gbm_bo_get_device p_bo_dev = (fn_gbm_bo_get_device)dlsym(RTLD_DEFAULT, "gbm_bo_get_device");
    fn_gbm_bo_get_handle p_bo_hdl = (fn_gbm_bo_get_handle)dlsym(RTLD_DEFAULT, "gbm_bo_get_handle");
    fn_gbm_bo_get_handle_for_plane p_bo_hdl_p = (fn_gbm_bo_get_handle_for_plane)dlsym(RTLD_DEFAULT, "gbm_bo_get_handle_for_plane");
    fn_gbm_bo_get_fd p_bo_fd = (fn_gbm_bo_get_fd)dlsym(RTLD_DEFAULT, "gbm_bo_get_fd");
    fn_gbm_bo_get_fd_for_plane p_bo_fd_p = (fn_gbm_bo_get_fd_for_plane)dlsym(RTLD_DEFAULT, "gbm_bo_get_fd_for_plane");
    fn_gbm_bo_get_modifier p_bo_mod = (fn_gbm_bo_get_modifier)dlsym(RTLD_DEFAULT, "gbm_bo_get_modifier");
    fn_gbm_bo_get_plane_count p_bo_planes = (fn_gbm_bo_get_plane_count)dlsym(RTLD_DEFAULT, "gbm_bo_get_plane_count");
    fn_gbm_bo_write p_bo_write = (fn_gbm_bo_write)dlsym(RTLD_DEFAULT, "gbm_bo_write");
    fn_gbm_bo_set_user_data p_bo_set_ud = (fn_gbm_bo_set_user_data)dlsym(RTLD_DEFAULT, "gbm_bo_set_user_data");
    fn_gbm_bo_get_user_data p_bo_get_ud = (fn_gbm_bo_get_user_data)dlsym(RTLD_DEFAULT, "gbm_bo_get_user_data");
    fn_gbm_bo_destroy p_bo_destroy = (fn_gbm_bo_destroy)dlsym(RTLD_DEFAULT, "gbm_bo_destroy");
    assert(p_create_dev && p_destroy_dev && p_bo_create && p_bo_import && p_bo_map && p_bo_unmap && p_bo_destroy);

    /* Unmapped foreign pointer safety (NO dereference, NO SIGSEGV when no real libgbm is loaded) */
    void *unmapped_ptr = (void *)(uintptr_t)0x1234ULL;
    assert(p_dev_fd(unmapped_ptr) == -1);
    assert(p_bo_w(unmapped_ptr) == 0U);
    p_bo_unmap(unmapped_ptr, unmapped_ptr);
    p_bo_destroy(unmapped_ptr);
    p_destroy_dev(unmapped_ptr);

    int vfd = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    assert(vfd >= 0);
    void *dev = p_create_dev(vfd);
    assert(dev != NULL);
    assert(p_dev_fd(dev) == vfd);
    assert(strcmp(p_dev_name(dev), "msm") == 0);
    g_fake_kgsl = 0; g_fake_mali = 1;
    assert(strcmp(p_dev_name(dev), "panfrost") == 0);
    g_fake_kgsl = 1; g_fake_mali = 0;

    assert(p_fmt_ok(dev, T_DRM_FMT_ARGB8888, 0) == 1);
    assert(p_fmt_ok(dev, T_DRM_FMT_ABGR16161616F, 0) == 1);
    assert(p_fmt_ok(dev, T_DRM_FMT_ARGB8888, T_GBM_USE_PROTECTED) == 0);
    assert(p_fmt_ok(dev, 0xDEADBEEFU, 0) == 0);
    assert(p_mod_planes(dev, T_DRM_FMT_ARGB8888, T_DRM_MOD_LINEAR) == 1);
    assert(p_mod_planes(dev, T_DRM_FMT_ARGB8888, T_DRM_MOD_INVALID) == 1);
    assert(p_mod_planes(dev, T_DRM_FMT_ARGB8888, T_DRM_MOD_UBWC) == 0);

    /* Create BO with EINTR retry on DMA_HEAP_IOCTL_ALLOC */
    g_inject_alloc_eintr = 1;
    void *bo = p_bo_create(dev, 100, 50, T_DRM_FMT_ARGB8888, 0);
    assert(bo != NULL && g_inject_alloc_eintr == 0 && g_alloc_cnt == 1);
    assert(p_bo_w(bo) == 100U && p_bo_h(bo) == 50U);
    assert(p_bo_stride(bo) == 512U && p_bo_stride_p(bo, 0) == 512U && p_bo_stride_p(bo, 1) == 0U);
    assert(p_bo_fmt(bo) == T_DRM_FMT_ARGB8888 && p_bo_bpp(bo) == 32U);
    assert(p_bo_off(bo, 0) == 0U && p_bo_dev(bo) == dev);
    assert(p_bo_hdl(bo).u32 != 0U && p_bo_hdl_p(bo, 0).u32 == p_bo_hdl(bo).u32 && p_bo_hdl_p(bo, 1).u32 == 0U);
    assert(p_bo_mod(bo) == T_DRM_MOD_LINEAR && p_bo_planes(bo) == 1);

    /* 64bpp format gets 512B pitch alignment */
    void *bo64 = p_bo_create(dev, 10, 10, T_DRM_FMT_ABGR16161616F, 0);
    assert(bo64 != NULL && p_bo_stride(bo64) == 512U && p_bo_bpp(bo64) == 64U);
    p_bo_destroy(bo64);

    /* Allocation size is aligned to runtime page size (4 KB / 16 KB safe) */
    long host_pg = sysconf(_SC_PAGESIZE);
    assert(host_pg >= 4096L);
    void *bo_small = p_bo_create(dev, 1, 1, T_DRM_FMT_ARGB8888, 0);
    assert(bo_small != NULL);
    int small_fd = p_bo_fd(bo_small);
    assert(small_fd >= 0);
    struct stat small_st;
    memset(&small_st, 0, sizeof(small_st));
    assert(fstat(small_fd, &small_st) == 0);
    assert(small_st.st_size >= (off_t)host_pg && (small_st.st_size % (off_t)host_pg) == 0);
    close(small_fd);
    p_bo_destroy(bo_small);

    /* gbm_bo_get_fd sets FD_CLOEXEC */
    int bfd = p_bo_fd(bo);
    assert(bfd >= 0 && (fcntl(bfd, F_GETFD) & FD_CLOEXEC) != 0);
    int bfd0 = p_bo_fd_p(bo, 0);
    assert(bfd0 >= 0 && (fcntl(bfd0, F_GETFD) & FD_CLOEXEC) != 0);
    close(bfd0);
    errno = 0;
    assert(p_bo_fd_p(bo, 1) == -1 && errno == EINVAL);

    /* Map/write/unmap roundtrip + DMA_BUF_IOCTL_SYNC START/END balance (with EINTR retry) */
    g_sync_start_cnt = 0; g_sync_end_cnt = 0;
    g_inject_sync_eintr = 1;
    uint32_t map_stride = 0;
    void *map_data = NULL;
    uint32_t *px = (uint32_t *)p_bo_map(bo, 4, 2, 16, 8, T_GBM_TRANSFER_READ | T_GBM_TRANSFER_WRITE,
                                        &map_stride, &map_data);
    assert(px != NULL && map_stride == 512U && map_data != NULL);
    assert(g_inject_sync_eintr == 0 && g_sync_start_cnt == 1 && g_sync_end_cnt == 0);
    px[0] = 0xAABBCCDDu;
    px[1] = 0x11223344u;
    p_bo_unmap(bo, map_data);
    assert(g_sync_start_cnt == 1 && g_sync_end_cnt == 1);

    /* Verify import (FD & FD_MODIFIER) reads back written pixels */
    struct test_gbm_import_fd_data imp_fd = {
        .fd = bfd, .width = 100, .height = 50, .stride = 512, .format = T_DRM_FMT_ARGB8888,
    };
    void *ibo1 = p_bo_import(dev, T_GBM_IMPORT_FD, &imp_fd, 0);
    assert(ibo1 != NULL);
    void *md1 = NULL; uint32_t st1 = 0;
    uint32_t *px1 = (uint32_t *)p_bo_map(ibo1, 4, 2, 16, 8, T_GBM_TRANSFER_READ, &st1, &md1);
    assert(px1 != NULL && px1[0] == 0xAABBCCDDu && px1[1] == 0x11223344u);
    p_bo_unmap(ibo1, md1);
    p_bo_destroy(ibo1);

    struct test_gbm_import_fd_modifier_data imp_mod;
    memset(&imp_mod, 0, sizeof(imp_mod));
    imp_mod.width = 100; imp_mod.height = 50; imp_mod.format = T_DRM_FMT_ARGB8888;
    imp_mod.num_fds = 1; imp_mod.fds[0] = bfd; imp_mod.strides[0] = 512; imp_mod.offsets[0] = 0;
    imp_mod.modifier = T_DRM_MOD_LINEAR;
    void *ibo2 = p_bo_import(dev, T_GBM_IMPORT_FD_MODIFIER, &imp_mod, 0);
    assert(ibo2 != NULL);
    uint32_t pattern[4] = { 0xCAFEBABEu, 0x12345678u, 0x9ABCDEF0u, 0x0F0F0F0Fu };
    assert(p_bo_write(ibo2, pattern, sizeof(pattern)) == 0);
    void *md2 = NULL; uint32_t st2 = 0;
    uint32_t *px2 = (uint32_t *)p_bo_map(bo, 0, 0, 4, 1, T_GBM_TRANSFER_READ, &st2, &md2);
    assert(px2 != NULL && memcmp(px2, pattern, sizeof(pattern)) == 0);
    p_bo_unmap(bo, md2);
    p_bo_destroy(ibo2);

    /* Reject create invalid args, protected, non-LINEAR modifiers */
    assert(p_bo_create(dev, 0, 10, T_DRM_FMT_ARGB8888, 0) == NULL && errno == EINVAL);
    assert(p_bo_create(dev, 10, 0, T_DRM_FMT_ARGB8888, 0) == NULL && errno == EINVAL);
    assert(p_bo_create(dev, 16385, 10, T_DRM_FMT_ARGB8888, 0) == NULL && errno == EINVAL);
    assert(p_bo_create(dev, 10, 16385, T_DRM_FMT_ARGB8888, 0) == NULL && errno == EINVAL);
    assert(p_bo_create(dev, 64, 64, T_DRM_FMT_ARGB8888, T_GBM_USE_PROTECTED) == NULL && errno == EINVAL);
    uint64_t bad_mod = T_DRM_MOD_UBWC;
    uint64_t ok_mods[2] = { T_DRM_MOD_UBWC, T_DRM_MOD_LINEAR };
    assert(p_bo_create_mod(dev, 64, 64, T_DRM_FMT_ARGB8888, &bad_mod, 1) == NULL && errno == EINVAL);
    assert(p_bo_create_mod2(dev, 64, 64, T_DRM_FMT_ARGB8888, NULL, 1, 0) == NULL && errno == EINVAL);
    void *bo_m = p_bo_create_mod2(dev, 64, 64, T_DRM_FMT_ARGB8888, ok_mods, 2, 0);
    assert(bo_m != NULL);
    p_bo_destroy(bo_m);

    /* Reject import: 32-bit overflow, negative stride, non-zero offset, num_fds!=1, truncated fd */
    struct test_gbm_import_fd_data imp_ovf = {
        .fd = bfd, .width = 0x40000001U, .height = 1, .stride = 256, .format = T_DRM_FMT_ARGB8888,
    };
    assert(p_bo_import(dev, T_GBM_IMPORT_FD, &imp_ovf, 0) == NULL && errno == EINVAL);

    imp_mod.strides[0] = -256;
    assert(p_bo_import(dev, T_GBM_IMPORT_FD_MODIFIER, &imp_mod, 0) == NULL && errno == EINVAL);
    imp_mod.strides[0] = 512; imp_mod.offsets[0] = 4;
    assert(p_bo_import(dev, T_GBM_IMPORT_FD_MODIFIER, &imp_mod, 0) == NULL && errno == EINVAL);
    imp_mod.offsets[0] = 0; imp_mod.num_fds = 2;
    assert(p_bo_import(dev, T_GBM_IMPORT_FD_MODIFIER, &imp_mod, 0) == NULL && errno == EINVAL);
    imp_mod.num_fds = 1; imp_mod.modifier = T_DRM_MOD_UBWC;
    assert(p_bo_import(dev, T_GBM_IMPORT_FD_MODIFIER, &imp_mod, 0) == NULL && errno == EINVAL);

    /* Truncated dmabuf rejection: 64x64 stride=256 requires 16384B, fd is only 4096B */
    int trunc_fd = (int)syscall(SYS_memfd_create, "trunc-bo", (unsigned int)MFD_CLOEXEC);
    assert(trunc_fd >= 0 && ftruncate(trunc_fd, 4096) == 0);
    struct test_gbm_import_fd_data imp_trunc = {
        .fd = trunc_fd, .width = 64, .height = 64, .stride = 256, .format = T_DRM_FMT_ARGB8888,
    };
    assert(p_bo_import(dev, T_GBM_IMPORT_FD, &imp_trunc, 0) == NULL && errno == EINVAL);
    /* Extending to exact required size 16384B succeeds */
    assert(ftruncate(trunc_fd, 16384) == 0);
    void *ibo_exact = p_bo_import(dev, T_GBM_IMPORT_FD, &imp_trunc, 0);
    assert(ibo_exact != NULL);
    p_bo_destroy(ibo_exact);
    close(trunc_fd);

    /* Reject map: 32-bit wrap x=0xFFFFFFFF width=2, OOB, width=0, NULL map_data / stride */
    uint32_t dummy_st = 0; void *dummy_md = NULL;
    assert(p_bo_map(bo, 0xFFFFFFFFU, 0, 2, 1, T_GBM_TRANSFER_READ, &dummy_st, &dummy_md) == NULL && errno == EINVAL);
    assert(p_bo_map(bo, 0, 0xFFFFFFFFU, 1, 2, T_GBM_TRANSFER_READ, &dummy_st, &dummy_md) == NULL && errno == EINVAL);
    assert(p_bo_map(bo, 90, 0, 20, 1, T_GBM_TRANSFER_READ, &dummy_st, &dummy_md) == NULL && errno == EINVAL);
    assert(p_bo_map(bo, 0, 0, 0, 1, T_GBM_TRANSFER_READ, &dummy_st, &dummy_md) == NULL && errno == EINVAL);
    assert(p_bo_map(bo, 0, 0, 1, 1, T_GBM_TRANSFER_READ, NULL, &dummy_md) == NULL && errno == EINVAL);
    assert(p_bo_map(bo, 0, 0, 1, 1, T_GBM_TRANSFER_READ, &dummy_st, NULL) == NULL && errno == EINVAL);

    /* Map-struct overflow OOM: verify DMA_BUF_SYNC_END is sent before munmap! */
    void *mds[64];
    int s0 = g_sync_start_cnt, e0 = g_sync_end_cnt;
    for (int i = 0; i < 64; i++) {
        uint32_t st = 0;
        void *p = p_bo_map(bo, 0, 0, 1, 1, T_GBM_TRANSFER_READ, &st, &mds[i]);
        assert(p != NULL && mds[i] != NULL);
    }
    assert(g_sync_start_cnt == s0 + 64 && g_sync_end_cnt == e0);
    g_inject_anon_mmap_fail = 1;
    uint32_t st_fail = 0; void *md_fail = NULL;
    assert(p_bo_map(bo, 0, 0, 1, 1, T_GBM_TRANSFER_READ, &st_fail, &md_fail) == NULL && errno == ENOMEM);
    /* START was incremented once and immediately balanced by END before munmap */
    assert(g_sync_start_cnt == s0 + 65 && g_sync_end_cnt == e0 + 1);
    for (int i = 0; i < 64; i++) p_bo_unmap(bo, mds[i]);
    assert(g_sync_start_cnt == g_sync_end_cnt);

    /* User data & destroy callback */
    int sentinel_ud = 42;
    g_ud_destroyed = 0; g_ud_seen_bo = NULL; g_ud_seen_ptr = NULL;
    p_bo_set_ud(bo, &sentinel_ud, test_bo_ud_cb);
    assert(p_bo_get_ud(bo) == &sentinel_ud);
    p_bo_destroy(bo);
    assert(g_ud_destroyed == 1 && g_ud_seen_bo == bo && g_ud_seen_ptr == &sentinel_ud);

    close(bfd);
    p_destroy_dev(dev);
    close(vfd);

    /* Foreign real libgbm_mock.so passthrough & P1-1 feature probing */
    void *gh = dlopen("./build/host/libgbm_mock.so", RTLD_NOW | RTLD_LOCAL);
    assert(gh != NULL);
    void (*mock_reset)(void) = (void (*)(void))dlsym(gh, "mock_gbm_reset");
    void (*mock_state)(void **, void **, void **, int *, int *, int *) =
        (void (*)(void **, void **, void **, int *, int *, int *))dlsym(gh, "mock_gbm_get_state");
    assert(mock_reset && mock_state);
    mock_reset();

    /* P1-1: libgbm_mock.so lacks gbm_bo_create_with_modifiers2 -> dlsym MUST return NULL */
    assert(dlsym(gh, "gbm_bo_create_with_modifiers2") == NULL);

    /* Existing symbol in libgbm_mock.so IS intercepted, and foreign dev/bo safely pass through */
    fn_gbm_create_device d_create = (fn_gbm_create_device)dlsym(gh, "gbm_create_device");
    fn_gbm_device_destroy d_destroy = (fn_gbm_device_destroy)dlsym(gh, "gbm_device_destroy");
    fn_gbm_device_get_backend_name d_name = (fn_gbm_device_get_backend_name)dlsym(gh, "gbm_device_get_backend_name");
    fn_gbm_bo_create d_bo_create = (fn_gbm_bo_create)dlsym(gh, "gbm_bo_create");
    fn_gbm_bo_get_width d_bo_w = (fn_gbm_bo_get_width)dlsym(gh, "gbm_bo_get_width");
    fn_gbm_bo_destroy d_bo_destroy = (fn_gbm_bo_destroy)dlsym(gh, "gbm_bo_destroy");
    assert(d_create && d_destroy && d_name && d_bo_create && d_bo_w && d_bo_destroy);

    void *raw_create = NULL, *m_dev = NULL, *m_bo = NULL;
    int cc = 0, dc = 0, bw = 0;
    mock_state(&raw_create, &m_dev, &m_bo, &cc, &dc, &bw);
    Dl_info di_raw = {0}, di_int = {0};
    assert(dladdr(raw_create, &di_raw) != 0 && di_raw.dli_fname && strstr(di_raw.dli_fname, "libgbm_mock") != NULL);
    assert(dladdr((void *)d_create, &di_int) != 0 && di_int.dli_fname && strstr(di_int.dli_fname, "libvgbm") != NULL);
    assert((void *)d_create != raw_create); /* intercepted by libvgbm */

    /* Non-vdrm fd passes through safely to libgbm_mock.so */
    int non_vdrm = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(non_vdrm >= 0);
    void *fdev = d_create(non_vdrm);
    assert(fdev == m_dev);
    assert(strcmp(d_name(fdev), "mock_real_gbm") == 0);
    void *fbo = d_bo_create(fdev, 32, 32, T_DRM_FMT_ARGB8888, 0);
    assert(fbo == m_bo && d_bo_w(fbo) == 777U);
    d_bo_destroy(fbo);
    d_destroy(fdev);
    close(non_vdrm);
    mock_state(NULL, NULL, NULL, &cc, &dc, &bw);
    assert(cc == 1 && dc == 1 && bw == 1);
    dlclose(gh);
}

/* ---- B5: open/openat/ioctl/fstat/stat/dup/fcntl/close/errno/(uint32_t)req & zero dma_heap collision ---- */
static void test_b5_fd_tracking_and_ioctl(void) {
    mock_reset_all();
    fn_drmGetNodeTypeFromFd p_node_type = (fn_drmGetNodeTypeFromFd)dlsym(RTLD_DEFAULT, "drmGetNodeTypeFromFd");
    fn_drmGetDevices2 p_get_devs2 = (fn_drmGetDevices2)dlsym(RTLD_DEFAULT, "drmGetDevices2");
    fn_drmGetDevices p_get_devs = (fn_drmGetDevices)dlsym(RTLD_DEFAULT, "drmGetDevices");
    fn_drmGetDevice2 p_get_dev2 = (fn_drmGetDevice2)dlsym(RTLD_DEFAULT, "drmGetDevice2");
    fn_drmFreeDevice p_free_dev = (fn_drmFreeDevice)dlsym(RTLD_DEFAULT, "drmFreeDevice");
    fn_drmFreeDevices p_free_devs = (fn_drmFreeDevices)dlsym(RTLD_DEFAULT, "drmFreeDevices");
    fn_drmGetVersion p_get_ver = (fn_drmGetVersion)dlsym(RTLD_DEFAULT, "drmGetVersion");
    fn_drmFreeVersion p_free_ver = (fn_drmFreeVersion)dlsym(RTLD_DEFAULT, "drmFreeVersion");
    fn_drmGetCap p_get_cap = (fn_drmGetCap)dlsym(RTLD_DEFAULT, "drmGetCap");
    assert(p_node_type && p_get_devs2 && p_get_devs && p_get_dev2 && p_free_dev && p_free_devs && p_get_ver && p_free_ver && p_get_cap);

    /* open / openat / __open_2 / __openat_2 preserve O_CLOEXEC and O_ACCMODE */
    int fd1 = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    int fd2 = openat(AT_FDCWD, "/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    int fd3 = __open_2("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    int fd4 = __openat_2(AT_FDCWD, "/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    int fd_ro = open("/dev/dri/renderD191", O_RDONLY | O_CLOEXEC);
    assert(fd1 >= 0 && fd2 >= 0 && fd3 >= 0 && fd4 >= 0 && fd_ro >= 0);
    assert((fcntl(fd1, F_GETFD) & FD_CLOEXEC) != 0 && (fcntl(fd1, F_GETFL) & O_ACCMODE) == O_RDWR);
    assert((fcntl(fd2, F_GETFD) & FD_CLOEXEC) != 0 && (fcntl(fd2, F_GETFL) & O_ACCMODE) == O_RDWR);
    assert((fcntl(fd3, F_GETFD) & FD_CLOEXEC) != 0 && (fcntl(fd3, F_GETFL) & O_ACCMODE) == O_RDWR);
    assert((fcntl(fd4, F_GETFD) & FD_CLOEXEC) != 0 && (fcntl(fd4, F_GETFL) & O_ACCMODE) == O_RDWR);
    assert((fcntl(fd_ro, F_GETFD) & FD_CLOEXEC) != 0 && (fcntl(fd_ro, F_GETFL) & O_ACCMODE) == O_RDONLY);
    close(fd_ro);

    /* fstat / stat / fstatat report S_IFCHR + makedev(226, 191) */
    struct stat st;
    memset(&st, 0, sizeof(st));
    assert(fstat(fd1, &st) == 0);
    assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 226U && minor(st.st_rdev) == 191U);
    memset(&st, 0, sizeof(st));
    assert(stat("/dev/dri/renderD191", &st) == 0);
    assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 226U && minor(st.st_rdev) == 191U);
    memset(&st, 0, sizeof(st));
    assert(fstatat(AT_FDCWD, "/dev/dri/renderD191", &st, 0) == 0);
    assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 226U && minor(st.st_rdev) == 191U);

    /* glibc < 2.33 __xstat/__xstat64/__fxstat/__fxstat64/__fxstatat/__fxstatat64 interceptors */
    fn_xstat p_xstat = (fn_xstat)dlsym(RTLD_DEFAULT, "__xstat");
    fn_xstat p_xstat64 = (fn_xstat)dlsym(RTLD_DEFAULT, "__xstat64");
    fn_fxstat p_fxstat = (fn_fxstat)dlsym(RTLD_DEFAULT, "__fxstat");
    fn_fxstat p_fxstat64 = (fn_fxstat)dlsym(RTLD_DEFAULT, "__fxstat64");
    fn_fxstatat p_fxstatat = (fn_fxstatat)dlsym(RTLD_DEFAULT, "__fxstatat");
    fn_fxstatat p_fxstatat64 = (fn_fxstatat)dlsym(RTLD_DEFAULT, "__fxstatat64");
    assert(p_xstat && p_xstat64 && p_fxstat && p_fxstat64 && p_fxstatat && p_fxstatat64);

    memset(&st, 0, sizeof(st));
    assert(p_xstat(TEST_STAT_VER, "/dev/dri/renderD191", &st) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_xstat64(TEST_STAT_VER, "/dev/dri/renderD191", &st) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstat(TEST_STAT_VER, fd1, &st) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstat64(TEST_STAT_VER, fd1, &st) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat(TEST_STAT_VER, AT_FDCWD, "/dev/dri/renderD191", &st, 0) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat64(TEST_STAT_VER, AT_FDCWD, "/dev/dri/renderD191", &st, 0) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat(TEST_STAT_VER, fd1, "", &st, AT_EMPTY_PATH) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat64(TEST_STAT_VER, fd1, "", &st, AT_EMPTY_PATH) == 0);
    assert(S_ISCHR(st.st_mode) && st.st_rdev == makedev(226, 191));

    /* Non-virtual path & fd passthrough + invalid version rejection on __xstat family */
    int xstat_plain = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(xstat_plain >= 0);
    struct stat null_ref;
    memset(&null_ref, 0, sizeof(null_ref));
    assert(stat("/dev/null", &null_ref) == 0);
    memset(&st, 0, sizeof(st));
    assert(p_xstat(TEST_STAT_VER, "/dev/null", &st) == 0 && st.st_rdev == null_ref.st_rdev);
    memset(&st, 0, sizeof(st));
    assert(p_xstat64(TEST_STAT_VER, "/dev/null", &st) == 0 && st.st_rdev == null_ref.st_rdev);
    memset(&st, 0, sizeof(st));
    assert(p_fxstat(TEST_STAT_VER, xstat_plain, &st) == 0 && st.st_rdev == null_ref.st_rdev);
    memset(&st, 0, sizeof(st));
    assert(p_fxstat64(TEST_STAT_VER, xstat_plain, &st) == 0 && st.st_rdev == null_ref.st_rdev);
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat(TEST_STAT_VER, AT_FDCWD, "/dev/null", &st, 0) == 0 && st.st_rdev == null_ref.st_rdev);
    memset(&st, 0, sizeof(st));
    assert(p_fxstatat64(TEST_STAT_VER, AT_FDCWD, "/dev/null", &st, 0) == 0 && st.st_rdev == null_ref.st_rdev);
    close(xstat_plain);
    errno = 0;
    assert(p_xstat(TEST_STAT_VER, "/nonexistent-vgbm-xstat-test", &st) == -1 && errno == ENOENT);
    errno = 0;
    assert(p_xstat(99, "/dev/dri/renderD191", &st) == -1 && errno == EINVAL);

    /* dup / dup2 / dup3 / fcntl(F_DUPFD_CLOEXEC) preserve tracking; dup2 from non-vdrm clears it */
    int d1 = dup(fd1);
    int d2 = fcntl(fd1, F_DUPFD_CLOEXEC, 0);
    int d3 = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(d1 >= 0 && d2 >= 0 && d3 >= 0);
    assert(dup2(fd1, d3) == d3);
    int d4 = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(d4 >= 0 && dup3(fd1, d4, O_CLOEXEC) == d4);

    int tracked[] = { fd1, fd2, fd3, fd4, d1, d2, d3, d4 };
    for (size_t i = 0; i < sizeof(tracked) / sizeof(tracked[0]); i++) {
        memset(&st, 0, sizeof(st));
        assert(fstat(tracked[i], &st) == 0);
        assert(S_ISCHR(st.st_mode) && major(st.st_rdev) == 226U && minor(st.st_rdev) == 191U);
        assert(p_node_type(tracked[i]) == 2);
    }

    /* Overwriting tracked d3 with non-vdrm fd via dup2 MUST unregister d3 */
    int plain_fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(plain_fd >= 0);
    assert(dup2(plain_fd, d3) == d3);
    assert(p_node_type(d3) == -1);
    memset(&st, 0, sizeof(st));
    assert(fstat(d3, &st) == 0 && major(st.st_rdev) != 226U);

    /* Real separate /dev/dma_heap/system fd MUST NOT collide with vdrm tracking! */
    int real_heap_fd = (int)syscall(SYS_memfd_create, "separate-dma-heap", (unsigned int)MFD_CLOEXEC);
    assert(real_heap_fd >= 0);
    assert(p_node_type(real_heap_fd) == -1);
    struct test_drm_version_ioc v_chk;
    memset(&v_chk, 0, sizeof(v_chk));
    assert(ioctl(real_heap_fd, T_DRM_IOCTL_VERSION, &v_chk) == -1);
    close(real_heap_fd);

    /* Normal & sign-extended DRM_IOCTL_VERSION on KGSL (msm 1.10) & Mali (panfrost 1.2) */
    const unsigned long ver_reqs[2] = { T_DRM_IOCTL_VERSION, 0xFFFFFFFFC0406400UL };
    for (int m = 0; m < 2; m++) {
        g_fake_kgsl = (m == 0);
        g_fake_mali = (m == 1);
        for (int r = 0; r < 2; r++) {
            char name[32] = {0}, date[32] = {0}, desc[64] = {0};
            struct test_drm_version_ioc vi;
            memset(&vi, 0, sizeof(vi));
            vi.name = name; vi.name_len = sizeof(name);
            vi.date = date; vi.date_len = sizeof(date);
            vi.desc = desc; vi.desc_len = sizeof(desc);
            assert(ioctl(fd1, ver_reqs[r], &vi) == 0);
            assert(vi.version_major == 1 && vi.version_minor == (m ? 2 : 10));
            assert(strcmp(name, m ? "panfrost" : "msm") == 0);
            assert(strcmp(date, "20240101") == 0);
            assert(strcmp(desc, "Oronix Virtual DRM") == 0);
        }
        TestDrmVersion *dv = p_get_ver(fd1);
        assert(dv != NULL && strcmp(dv->name, m ? "panfrost" : "msm") == 0);
        p_free_ver(dv);

        TestDrmDevice *devs[2] = { NULL, NULL };
        assert(p_get_devs2(0, NULL, 0) == 1);
        assert(p_get_devs2(0, devs, 2) == 1 && devs[0] != NULL);
        assert(strcmp(devs[0]->nodes[2], "/dev/dri/renderD191") == 0);
        assert(strcmp(devs[0]->businfo.platform->fullname, m ? "/soc/mali0" : "/soc/qcom,kgsl-3d0") == 0);
        assert(strcmp(devs[0]->deviceinfo.platform->compatible[0], m ? "arm,mali" : "qcom,adreno") == 0);
        p_free_devs(devs, 1);
        assert(devs[0] == NULL);
    }
    g_fake_kgsl = 1; g_fake_mali = 0;

    /* DRM_IOCTL_GET_CAP (normal & sign-extended) + drmGetCap */
    const unsigned long cap_reqs[2] = { T_DRM_IOCTL_GET_CAP, 0xFFFFFFFFC010640CUL };
    for (int r = 0; r < 2; r++) {
        struct test_drm_get_cap_ioc c;
        c.capability = T_DRM_CAP_PRIME; c.value = 0;
        assert(ioctl(fd1, cap_reqs[r], &c) == 0 && c.value == 3ULL);
        c.capability = T_DRM_CAP_DUMB_BUFFER; c.value = 99;
        assert(ioctl(fd1, cap_reqs[r], &c) == 0 && c.value == 0ULL);
        c.capability = T_DRM_CAP_TIMESTAMP_MONOTONIC; c.value = 0;
        assert(ioctl(fd1, cap_reqs[r], &c) == 0 && c.value == 1ULL);
        c.capability = T_DRM_CAP_ADDFB2_MODIFIERS; c.value = 0;
        assert(ioctl(fd1, cap_reqs[r], &c) == 0 && c.value == 1ULL);
        c.capability = T_DRM_CAP_SYNCOBJ; c.value = 99;
        assert(ioctl(fd1, cap_reqs[r], &c) == 0 && c.value == 0ULL);
        c.capability = 0x9999ULL; c.value = 0;
        errno = 0;
        assert(ioctl(fd1, cap_reqs[r], &c) == -1 && errno == EINVAL);
    }
    uint64_t cv = 0;
    assert(p_get_cap(fd1, T_DRM_CAP_PRIME, &cv) == 0 && cv == 3ULL);
    assert(p_get_cap(fd1, 0x9999ULL, &cv) == -EINVAL);

    /* NULL arg -> errno = EFAULT; unsupported DRM ioctl -> errno = ENOTTY */
    errno = 0;
    assert(ioctl(fd1, T_DRM_IOCTL_VERSION, NULL) == -1 && errno == EFAULT);
    errno = 0;
    assert(ioctl(fd1, T_DRM_IOCTL_GET_CAP, NULL) == -1 && errno == EFAULT);
    errno = 0;
    assert(ioctl(fd1, 0xC0086420UL, &cv) == -1 && errno == ENOTTY);

    /* dlsym(dlopen("libc.so.6"), "gbm_create_device") MUST NOT fabricate a symbol! */
    void *libc_h = dlopen("libc.so.6", RTLD_LAZY | RTLD_LOCAL);
    assert(libc_h != NULL);
    assert(dlsym(libc_h, "gbm_create_device") == NULL);
    assert(dlsym(libc_h, "drmGetDevices2") == NULL);
    dlclose(libc_h);

    /* drmGetDevices2 prefers real libdrm devices when real returns > 0 */
    void *dh = dlopen("./build/host/libdrm_mock.so", RTLD_NOW | RTLD_LOCAL);
    assert(dh != NULL);
    void (*set_real_cnt)(int) = (void (*)(int))dlsym(dh, "mock_drm_set_real_count");
    void *(*real_dev_ptr)(void) = (void *(*)(void))dlsym(dh, "mock_drm_real_dev_ptr");
    fn_drmGetDevices2 d_devs2 = (fn_drmGetDevices2)dlsym(dh, "drmGetDevices2");
    assert(set_real_cnt && real_dev_ptr && d_devs2);
    set_real_cnt(1);
    TestDrmDevice *dlist[1] = { NULL };
    assert(d_devs2(0, dlist, 1) == 1 && dlist[0] == real_dev_ptr());
    set_real_cnt(0);
    assert(d_devs2(0, dlist, 1) == 1 && dlist[0] != real_dev_ptr());
    p_free_dev(&dlist[0]);
    assert(dlist[0] == NULL);
    dlclose(dh);

    /* close unregisters tracking */
    int old_fd1 = fd1;
    close(fd1);
    assert(p_node_type(old_fd1) == -1);
    close(fd2); close(fd3); close(fd4); close(d1); close(d2); close(d3); close(d4); close(plain_fd);

    /* Marker gates: missing wl-dmabuf-heap or readable renderD128 disables vGBM */
    g_fake_dmabuf_heap = 0;
    errno = 0;
    assert(open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC) == -1);
    g_fake_dmabuf_heap = 1;
    g_fake_render128 = 1;
    assert(open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC) == -1);
    g_fake_render128 = 0;
    int ok_fd = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    assert(ok_fd >= 0);
    close(ok_fd);
}

/* ---- B7: Real DT_NEEDED constructor errno regression (before vgbm_ctor() runs) ---- */
static void test_b7_dtneeded_ctor_errno(void) {
    int ran = 0, open_ret = 0, open_err = 0, stat_ret = 0, stat_err = 0;
    void *open_addr = NULL, *stat_addr = NULL;
    mock_dtneeded_get_results(&ran, &open_ret, &open_err, &stat_ret, &stat_err,
                              &open_addr, &stat_addr);
    assert(ran == 1);
    assert(open_ret == -1 && open_err == ENOENT);
    assert(stat_ret == -1 && stat_err == ENOENT);
    Dl_info di_open = {0}, di_stat = {0};
    assert(open_addr && dladdr(open_addr, &di_open) != 0 &&
           di_open.dli_fname && strstr(di_open.dli_fname, "libvgbm") != NULL);
    assert(stat_addr && dladdr(stat_addr, &di_stat) != 0 &&
           di_stat.dli_fname && strstr(di_stat.dli_fname, "libvgbm") != NULL);
}

/* ---- B2 child: dual-LD_PRELOAD with libzinkkopper_host.so in both orders ---- */
static void run_b2_dual_preload_child(const char *so_freedreno) {
    mock_reset_all();
    g_fake_nosync = 1;

    /* 1. Verify libzinkkopper VK_KHR_display filter + present sync work */
    void *ih = dlopen(so_freedreno, RTLD_NOW | RTLD_LOCAL);
    assert(ih != NULL);
    void *(*gipa)(void *, const char *) = (void *(*)(void *, const char *))dlsym(ih, "vk_icdGetInstanceProcAddr");
    void (*reset_cnt)(int32_t, int) = (void (*)(int32_t, int))dlsym(ih, "mock_reset_present_counters");
    void (*get_cnt)(int *, int *, int *, int *) = (void (*)(int *, int *, int *, int *))dlsym(ih, "mock_get_present_counters");
    assert(gipa && reset_cnt && get_cnt);

    int32_t (*enum_exts)(const char *, uint32_t *, TestVkExtProps *) =
        (int32_t (*)(const char *, uint32_t *, TestVkExtProps *))gipa(NULL, "vkEnumerateInstanceExtensionProperties");
    assert(enum_exts != NULL);
    uint32_t cnt = 0;
    assert(enum_exts(NULL, &cnt, NULL) == 0 && cnt == 2U); /* VK_KHR_display filtered */

    void *(*gdpa)(void *, const char *) = (void *(*)(void *, const char *))gipa((void *)0x1, "vkGetDeviceProcAddr");
    assert(gdpa != NULL);
    reset_cnt(0, 0);
    int32_t (*qpresent)(void *, const void *) = (int32_t (*)(void *, const void *))gdpa((void *)0x2, "vkQueuePresentKHR");
    assert(qpresent != NULL && qpresent((void *)0x3, (const void *)0x4) == 0);
    int wc = 0, pc = 0, ws = 0, ps = 0;
    get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);
    dlclose(ih);

    /* 2. Verify libvgbm open/fstat/ioctl + dlsym(libgbm_mock.so) + BO lifecycle work simultaneously */
    int vfd = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    assert(vfd >= 0);
    struct stat st;
    assert(fstat(vfd, &st) == 0 && S_ISCHR(st.st_mode) && major(st.st_rdev) == 226U && minor(st.st_rdev) == 191U);

    void *gh = dlopen("./build/host/libgbm_mock.so", RTLD_NOW | RTLD_LOCAL);
    assert(gh != NULL);
    fn_gbm_create_device d_create = (fn_gbm_create_device)dlsym(gh, "gbm_create_device");
    fn_gbm_bo_create d_bo_create = (fn_gbm_bo_create)dlsym(gh, "gbm_bo_create");
    fn_gbm_bo_get_width d_bo_w = (fn_gbm_bo_get_width)dlsym(gh, "gbm_bo_get_width");
    fn_gbm_bo_destroy d_bo_destroy = (fn_gbm_bo_destroy)dlsym(gh, "gbm_bo_destroy");
    fn_gbm_device_destroy d_destroy = (fn_gbm_device_destroy)dlsym(gh, "gbm_device_destroy");
    assert(d_create && d_bo_create && d_bo_w && d_bo_destroy && d_destroy);

    void *dev = d_create(vfd);
    assert(dev != NULL);
    void *bo = d_bo_create(dev, 64, 64, T_DRM_FMT_ARGB8888, 0);
    assert(bo != NULL && d_bo_w(bo) == 64U);
    d_bo_destroy(bo);
    d_destroy(dev);
    close(vfd);
    dlclose(gh);

    /* 3. Verify RTLD_NEXT anchor preservation in both stacking orders */
    void *main_next_ge = dlsym(RTLD_NEXT, "getenv");
    void *def_ge = dlsym(RTLD_DEFAULT, "getenv");
    assert(main_next_ge != NULL && main_next_ge == def_ge);
    size_t (*next_strlen)(const char *) = (size_t (*)(const char *))dlsym(RTLD_NEXT, "strlen");
    assert(next_strlen != NULL && next_strlen("vgbm") == 4U);
}

/* ---- B6 child: verify inert vs active state based on Layer 2 process self-check ---- */
static void run_b6_inert_child(int expect_active) {
    mock_reset_all();
    int vfd = open("/dev/dri/renderD191", O_RDWR | O_CLOEXEC);
    fn_drmGetDevices2 p_devs2 = (fn_drmGetDevices2)dlsym(RTLD_DEFAULT, "drmGetDevices2");
    assert(p_devs2 != NULL);
    TestDrmDevice *devs[1] = { NULL };
    int nd = p_devs2(0, devs, 1);

    void *gh = dlopen("./build/host/libgbm_mock.so", RTLD_NOW | RTLD_LOCAL);
    assert(gh != NULL);
    void (*mock_state)(void **, void **, void **, int *, int *, int *) =
        (void (*)(void **, void **, void **, int *, int *, int *))dlsym(gh, "mock_gbm_get_state");
    void *raw_create = NULL;
    mock_state(&raw_create, NULL, NULL, NULL, NULL, NULL);
    void *sym_create = dlsym(gh, "gbm_create_device");
    Dl_info di_sym = {0};
    assert(sym_create != NULL && dladdr(sym_create, &di_sym) != 0 && di_sym.dli_fname != NULL);

    if (expect_active) {
        assert(vfd >= 0);
        assert(nd == 1 && devs[0] != NULL);
        assert(sym_create != raw_create);
        assert(strstr(di_sym.dli_fname, "libvgbm") != NULL);
        close(vfd);
    } else {
        assert(vfd == -1);
        assert(nd < 0);
        assert(sym_create == raw_create); /* completely inert passthrough! */
        assert(strstr(di_sym.dli_fname, "libgbm_mock") != NULL);
    }
    dlclose(gh);
}

static void spawn_and_expect_ok(const char *exe, const char *mode, const char *preload,
                                const char *force_self, const char *run_as_node,
                                const char *disable_vgbm, const char *extra_so) {
    pid_t pid = fork();
    assert(pid >= 0);
    if (pid == 0) {
        assert(setenv("VGBM_TEST_PRELOADED", "1", 1) == 0);
        assert(setenv("VGBM_TEST_MODE", mode, 1) == 0);
        assert(setenv("LD_PRELOAD", preload, 1) == 0);
        if (force_self) assert(setenv("ORONIX_VGBM_FORCE_SELF", force_self, 1) == 0);
        else unsetenv("ORONIX_VGBM_FORCE_SELF");
        if (run_as_node) assert(setenv("ELECTRON_RUN_AS_NODE", run_as_node, 1) == 0);
        else unsetenv("ELECTRON_RUN_AS_NODE");
        if (disable_vgbm) assert(setenv("ORONIX_DISABLE_VGBM", disable_vgbm, 1) == 0);
        else unsetenv("ORONIX_DISABLE_VGBM");
        if (extra_so) assert(setenv("VGBM_TEST_ICD_SO", extra_so, 1) == 0);
        else unsetenv("VGBM_TEST_ICD_SO");
        char *const args[] = { (char *)exe, NULL };
        execv(exe, args);
        perror("execv child");
        _exit(127);
    }
    int status = 0;
    assert(waitpid(pid, &status, 0) == pid);
    assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

int main(int argc, char **argv) {
    (void)argc;
    if (!getenv("VGBM_TEST_PRELOADED")) {
        assert(setenv("VGBM_TEST_PRELOADED", "1", 1) == 0);
        assert(setenv("ORONIX_VGBM_FORCE_SELF", "1", 1) == 0);
        assert(setenv("LD_PRELOAD", "./build/host/libvgbm_host.so", 1) == 0);
        execv(argv[0], argv);
        perror("execv");
        return 1;
    }

    const char *mode = getenv("VGBM_TEST_MODE");
    if (mode) {
        if (strcmp(mode, "dual") == 0) {
            const char *icd = getenv("VGBM_TEST_ICD_SO");
            assert(icd && icd[0]);
            run_b2_dual_preload_child(icd);
            return 0;
        }
        if (strcmp(mode, "expect_inert") == 0) {
            run_b6_inert_child(0);
            return 0;
        }
        if (strcmp(mode, "expect_active") == 0) {
            run_b6_inert_child(1);
            return 0;
        }
        fprintf(stderr, "unknown VGBM_TEST_MODE: %s\n", mode);
        return 2;
    }

    /* Run in-process test groups B1, B3, B4, B5, B7 */
    test_b7_dtneeded_ctor_errno();
    test_b1_abi_layout();
    test_b3_guest_strdup_allocator();
    test_b4_gbm_lifecycle();
    test_b5_fd_tracking_and_ioctl();

    /* Prepare temp workspace for B2 (named ICD copy) & B6 (fake Electron / crashpad dir) */
    char tmp_dir[] = "/tmp/oronix-vgbm-test-XXXXXX";
    assert(mkdtemp(tmp_dir) != NULL);
    char so_freedreno[256], fake_electron[256], fake_crashpad[256], icudtl[256], respak[256];
    snprintf(so_freedreno, sizeof(so_freedreno), "%s/libvulkan_freedreno_test.so", tmp_dir);
    snprintf(fake_electron, sizeof(fake_electron), "%s/electron", tmp_dir);
    snprintf(fake_crashpad, sizeof(fake_crashpad), "%s/chrome_crashpad_handler", tmp_dir);
    snprintf(icudtl, sizeof(icudtl), "%s/icudtl.dat", tmp_dir);
    snprintf(respak, sizeof(respak), "%s/resources.pak", tmp_dir);

    copy_file("build/host/libmock_icd_test.so", so_freedreno);
    copy_file(argv[0], fake_electron);
    copy_file(argv[0], fake_crashpad);
    touch_file(icudtl);
    touch_file(respak);

    /* B2: Dual-LD_PRELOAD chaining in BOTH orders (vgbm:zink and zink:vgbm) */
    spawn_and_expect_ok(argv[0], "dual",
                        "./build/host/libvgbm_host.so:./build/host/libzinkkopper_host.so",
                        "1", NULL, NULL, so_freedreno);
    spawn_and_expect_ok(argv[0], "dual",
                        "./build/host/libzinkkopper_host.so:./build/host/libvgbm_host.so",
                        "1", NULL, NULL, so_freedreno);

    /* B6: Layer 2 process self-check & inertness */
    /* 6a. Non-Chromium binary without ORONIX_VGBM_FORCE_SELF -> inert */
    spawn_and_expect_ok(argv[0], "expect_inert", "./build/host/libvgbm_host.so",
                        NULL, NULL, NULL, NULL);
    /* 6b. ELECTRON_RUN_AS_NODE=1 overrides even ORONIX_VGBM_FORCE_SELF=1 -> inert */
    spawn_and_expect_ok(argv[0], "expect_inert", "./build/host/libvgbm_host.so",
                        "1", "1", NULL, NULL);
    /* 6c. ORONIX_DISABLE_VGBM=1 -> inert */
    spawn_and_expect_ok(argv[0], "expect_inert", "./build/host/libvgbm_host.so",
                        "1", NULL, "1", NULL);
    /* 6d. Real Chromium/Electron layout (icudtl.dat + resources.pak) with ELECTRON_RUN_AS_NODE=0 -> active! */
    spawn_and_expect_ok(fake_electron, "expect_active", "./build/host/libvgbm_host.so",
                        NULL, "0", NULL, NULL);
    /* 6e. chrome_crashpad_handler inside Chromium dir -> inert! */
    spawn_and_expect_ok(fake_crashpad, "expect_inert", "./build/host/libvgbm_host.so",
                        NULL, NULL, NULL, NULL);

    unlink(so_freedreno);
    unlink(fake_electron);
    unlink(fake_crashpad);
    unlink(icudtl);
    unlink(respak);
    rmdir(tmp_dir);

    printf("vgbm_test: all checks passed\n");
    return 0;
}

#endif /* MOCK_GBM_SO / MOCK_DRM_SO */
