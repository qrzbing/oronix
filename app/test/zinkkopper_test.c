/*
 * Host C unit test for zinkkopper.c:
 *   - Generalized is_android_non_drm_icd() VK_KHR_display filter for KGSL Turnip & Mali PanVK
 *   - Linux < 6.0 guest vkQueuePresentKHR -> vkQueueWaitIdle sync (marker & env overrides)
 *   - Zero wrapper overhead on Linux >= 6.0 (exact raw gdpa / qpresent pointers)
 *   - ICD reload UAF prevention & direct vk_icdGetInstanceProcAddr("vkQueuePresentKHR") path
 *   - Safe dual-LD_PRELOAD dlsym chaining (non-RTLD_NEXT downstream forwarding & RTLD_NEXT anchor)
 *
 * Tri-compiled:
 *   -DMOCK_ICD_SO        -> build/host/libmock_icd_test.so
 *   -DMOCK_DOWNSTREAM_SO -> build/host/libmock_downstream_dlsym.so
 *   default              -> build/zinkkopper_test
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    char extensionName[256];
    uint32_t specVersion;
} TestVkExtProps;

#define TEST_VK_SUBOPTIMAL_KHR        1000001003
#define TEST_VK_ERROR_OUT_OF_DATE_KHR (-1000001004)

#ifdef MOCK_ICD_SO

static const char *const k_exts[] = {
    "VK_KHR_surface",
    "VK_KHR_display",
    "VK_KHR_get_display_properties2",
    "VK_KHR_wayland_surface",
    "VK_EXT_direct_mode_display",
    "VK_EXT_acquire_drm_display",
    "VK_EXT_acquire_xlib_display",
    "VK_EXT_display_surface_counter",
};

static int32_t mock_enum_exts(const char *layer, uint32_t *pCount, TestVkExtProps *pProps) {
    (void)layer;
    uint32_t total = (uint32_t)(sizeof(k_exts) / sizeof(k_exts[0]));
    if (!pProps) {
        *pCount = total;
        return 0;
    }
    uint32_t cap = *pCount;
    uint32_t n = cap < total ? cap : total;
    for (uint32_t i = 0; i < n; i++) {
        memset(&pProps[i], 0, sizeof(pProps[i]));
        snprintf(pProps[i].extensionName, sizeof(pProps[i].extensionName), "%s", k_exts[i]);
        pProps[i].specVersion = 1;
    }
    *pCount = n;
    return n < total ? 5 : 0; /* VK_INCOMPLETE = 5 */
}

static int g_mock_seq;
static int g_mock_wait_seq;
static int g_mock_present_seq;
static int g_mock_wait_count;
static int g_mock_present_count;
static int32_t g_mock_present_rc;
static int g_mock_hide_qwi;

static int32_t mock_queue_wait_idle(void *queue) {
    (void)queue;
    g_mock_wait_seq = ++g_mock_seq;
    g_mock_wait_count++;
    return 0;
}

static int32_t mock_queue_present(void *queue, const void *info) {
    (void)queue; (void)info;
    g_mock_present_seq = ++g_mock_seq;
    g_mock_present_count++;
    return g_mock_present_rc;
}

static void *mock_gdpa(void *dev, const char *name) {
    (void)dev;
    if (!name) return NULL;
    if (strcmp(name, "vkQueueWaitIdle") == 0) {
        return g_mock_hide_qwi ? NULL : (void *)mock_queue_wait_idle;
    }
    if (strcmp(name, "vkQueuePresentKHR") == 0) return (void *)mock_queue_present;
    return NULL;
}

__attribute__((visibility("default")))
void mock_reset_present_counters(int32_t present_rc, int hide_qwi) {
    g_mock_seq = g_mock_wait_seq = g_mock_present_seq = 0;
    g_mock_wait_count = g_mock_present_count = 0;
    g_mock_present_rc = present_rc;
    g_mock_hide_qwi = hide_qwi;
}

__attribute__((visibility("default")))
void mock_get_present_counters(int *wait_cnt, int *pres_cnt, int *wait_seq, int *pres_seq) {
    *wait_cnt = g_mock_wait_count;
    *pres_cnt = g_mock_present_count;
    *wait_seq = g_mock_wait_seq;
    *pres_seq = g_mock_present_seq;
}

__attribute__((visibility("default")))
void mock_get_raw_ptrs(void **out_gdpa, void **out_qpresent) {
    if (out_gdpa) *out_gdpa = (void *)mock_gdpa;
    if (out_qpresent) *out_qpresent = (void *)mock_queue_present;
}

__attribute__((visibility("default"), noinline))
char *mock_egl_query_env(const char *name) {
    char *v = getenv(name);
    __asm__ volatile("" : "+r"(v));
    return v;
}

__attribute__((visibility("default")))
const char *eglQueryDeviceStringEXT(void *dev, int name) {
    (void)name;
    if (dev == (void *)0x101) return "EGL_MESA_device_software EGL_EXT_device_base";
    if (dev == (void *)0x102) return "EGL_EXT_device_drm EGL_EXT_device_base";
    return "";
}

__attribute__((visibility("default")))
unsigned int eglQueryDevicesEXT(int max_devs, void **devs, int *num_devs) {
    void *all[2] = { (void *)0x101, (void *)0x102 };
    if (!devs || max_devs <= 0) {
        if (num_devs) *num_devs = 2;
        return 1U;
    }
    int n = max_devs < 2 ? max_devs : 2;
    for (int i = 0; i < n; i++) devs[i] = all[i];
    if (num_devs) *num_devs = n;
    return 1U;
}

__attribute__((visibility("default")))
void *mock_egl_get_raw_qd(void) {
    return (void *)eglQueryDevicesEXT;
}

__attribute__((visibility("default")))
void *vk_icdGetInstanceProcAddr(void *inst, const char *name) {
    if (!name) return NULL;
    if (!inst && strcmp(name, "vkEnumerateInstanceExtensionProperties") == 0) {
        return (void *)mock_enum_exts;
    }
    if (inst && strcmp(name, "vkGetDeviceProcAddr") == 0) {
        return (void *)mock_gdpa;
    }
    if (inst && strcmp(name, "vkQueueWaitIdle") == 0) {
        return g_mock_hide_qwi ? NULL : (void *)mock_queue_wait_idle;
    }
    if (inst && strcmp(name, "vkQueuePresentKHR") == 0) {
        return (void *)mock_queue_present;
    }
    return NULL;
}

#elif defined(MOCK_DOWNSTREAM_SO)

#include <dlfcn.h>

static int mock_downstream_sentinel(void) {
    return 0x5A6B;
}

static void *(*g_mock_libc_dlsym)(void *, const char *);
static void *(*g_mock_next_dlsym)(void *, const char *);

__attribute__((noinline))
static void *(*resolve_real_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_mock_libc_dlsym, __ATOMIC_ACQUIRE);
    if (!fn) {
        fn = (void *(*)(void *, const char *))dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.34");
#if defined(__aarch64__)
        if (!fn) fn = (void *(*)(void *, const char *))dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.17");
#elif defined(__x86_64__)
        if (!fn) fn = (void *(*)(void *, const char *))dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.2.5");
#endif
        if (fn) __atomic_store_n(&g_mock_libc_dlsym, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

static void *(*resolve_next_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_mock_next_dlsym, __ATOMIC_ACQUIRE);
    if (!fn) {
        void *(*libc_fn)(void *, const char *) = resolve_real_dlsym();
        if (!libc_fn) return NULL;
        void *next = libc_fn(RTLD_NEXT, "dlsym");
        if (next) {
            Dl_info self_di = {0}, next_di = {0};
            if (dladdr((void *)resolve_real_dlsym, &self_di) &&
                dladdr(next, &next_di) &&
                self_di.dli_fbase == next_di.dli_fbase) {
                next = NULL;
            }
        }
        if (!next) next = (void *)libc_fn;
        fn = (void *(*)(void *, const char *))next;
        __atomic_store_n(&g_mock_next_dlsym, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

__attribute__((visibility("default")))
int mock_downstream_self_sym(void) {
    return 0x1357;
}

__attribute__((visibility("default")))
void *mock_downstream_expected_sentinel(void) {
    return (void *)mock_downstream_sentinel;
}

__attribute__((visibility("default")))
void *mock_downstream_probe_rtld_next_self(void) {
    /* Non-tautological RTLD_NEXT anchor test: mock_downstream_self_sym is defined ONLY in this
     * library. If an upstream dlsym wrapper fails to tail-call, glibc sees the upstream wrapper
     * as caller, searches AFTER the upstream wrapper, finds THIS library's mock_downstream_self_sym,
     * and returns non-NULL (causing infinite recursion in real shims). Valid tail-call returns NULL. */
    void *p = dlsym(RTLD_NEXT, "mock_downstream_self_sym");
    __asm__ volatile("" : "+r"(p));
    return p;
}

__attribute__((visibility("default")))
void *mock_downstream_probe_rtld_next_getenv(void) {
    void *p = dlsym(RTLD_NEXT, "getenv");
    __asm__ volatile("" : "+r"(p));
    return p;
}

__attribute__((noinline))
static void *mock_dlsym_intercept(void *handle, const char *symbol) {
    if (strcmp(symbol, "mock_downstream_target") == 0) {
        return (void *)mock_downstream_sentinel;
    }
    void *(*next_fn)(void *, const char *) = resolve_next_dlsym();
    return next_fn ? next_fn(handle, symbol) : NULL;
}

__attribute__((visibility("default")))
void *dlsym(void *handle, const char *symbol) {
    void *(*libc_fn)(void *, const char *) = resolve_real_dlsym();
    if (!libc_fn) return NULL;
    const char *volatile sym_chk = symbol;
    if (handle == RTLD_NEXT || !sym_chk) {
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
    return mock_dlsym_intercept(handle, symbol);
}

#else /* Test driver */

#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static int g_fake_kgsl = 0;
static int g_fake_mali = 0;
static int g_fake_dmabuf = 0;
static int g_fake_nosync = 0;
static int g_fake_render_d128 = 0;

/* Exported with -rdynamic so LD_PRELOADed libzinkkopper_host.so resolves access() here. */
int access(const char *path, int mode) {
    if (strcmp(path, "/dev/kgsl-3d0") == 0) {
        if (g_fake_kgsl) return 0;
        errno = ENOENT;
        return -1;
    }
    if (strcmp(path, "/dev/mali0") == 0) {
        if (g_fake_mali) return 0;
        errno = ENOENT;
        return -1;
    }
    if (strcmp(path, "/run/user/0/wl-dmabuf") == 0) {
        if (g_fake_dmabuf) return 0;
        errno = ENOENT;
        return -1;
    }
    if (strcmp(path, "/run/user/0/wl-dmabuf-nosync") == 0) {
        if (g_fake_nosync) return 0;
        errno = ENOENT;
        return -1;
    }
    if (strcmp(path, "/dev/dri/renderD128") == 0) {
        if (g_fake_render_d128) return 0;
        errno = ENOENT;
        return -1;
    }
    return (int)syscall(SYS_faccessat, AT_FDCWD, path, mode, 0);
}

static void copy_so(const char *src, const char *dst) {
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

static void check_icd_filter(const char *so_path, int expect_filtered) {
    void *h = dlopen(so_path, RTLD_NOW | RTLD_LOCAL);
    assert(h != NULL);
    void *(*gipa)(void *, const char *) = (void *(*)(void *, const char *))dlsym(h, "vk_icdGetInstanceProcAddr");
    assert(gipa != NULL);
    int32_t (*enum_exts)(const char *, uint32_t *, TestVkExtProps *) =
        (int32_t (*)(const char *, uint32_t *, TestVkExtProps *))gipa(NULL, "vkEnumerateInstanceExtensionProperties");
    assert(enum_exts != NULL);

    uint32_t cnt = 0;
    assert(enum_exts(NULL, &cnt, NULL) == 0);
    uint32_t expected = expect_filtered ? 2U : 8U;
    assert(cnt == expected);

    TestVkExtProps props[16];
    uint32_t got = 16;
    assert(enum_exts(NULL, &got, props) == 0);
    assert(got == expected);

    int saw_surface = 0, saw_wayland = 0, saw_display = 0;
    for (uint32_t i = 0; i < got; i++) {
        const char *n = props[i].extensionName;
        if (strcmp(n, "VK_KHR_surface") == 0) saw_surface = 1;
        if (strcmp(n, "VK_KHR_wayland_surface") == 0) saw_wayland = 1;
        if (strcmp(n, "VK_KHR_display") == 0 ||
            strcmp(n, "VK_KHR_get_display_properties2") == 0 ||
            strcmp(n, "VK_EXT_direct_mode_display") == 0 ||
            strcmp(n, "VK_EXT_acquire_drm_display") == 0 ||
            strcmp(n, "VK_EXT_acquire_xlib_display") == 0 ||
            strcmp(n, "VK_EXT_display_surface_counter") == 0) {
            saw_display = 1;
        }
    }
    assert(saw_surface == 1 && saw_wayland == 1);
    assert(saw_display == (expect_filtered ? 0 : 1));

    if (expect_filtered) {
        /* Truncation returns VK_INCOMPLETE (5) and copies cap items */
        TestVkExtProps one[1];
        uint32_t cap = 1;
        assert(enum_exts(NULL, &cap, one) == 5);
        assert(cap == 1 && strcmp(one[0].extensionName, "VK_KHR_surface") == 0);
    }

    dlclose(h);
}

struct mock_icd_handle {
    void *h;
    void *(*gipa)(void *, const char *);
    void (*reset_cnt)(int32_t, int);
    void (*get_cnt)(int *, int *, int *, int *);
    void (*get_raw)(void **, void **);
    void *raw_gdpa;
    void *raw_qpresent;
};

static struct mock_icd_handle open_mock_icd(const char *so_path) {
    struct mock_icd_handle m;
    memset(&m, 0, sizeof(m));
    m.h = dlopen(so_path, RTLD_NOW | RTLD_LOCAL);
    assert(m.h != NULL);
    m.gipa = (void *(*)(void *, const char *))dlsym(m.h, "vk_icdGetInstanceProcAddr");
    m.reset_cnt = (void (*)(int32_t, int))dlsym(m.h, "mock_reset_present_counters");
    m.get_cnt = (void (*)(int *, int *, int *, int *))dlsym(m.h, "mock_get_present_counters");
    m.get_raw = (void (*)(void **, void **))dlsym(m.h, "mock_get_raw_ptrs");
    assert(m.gipa && m.reset_cnt && m.get_cnt && m.get_raw);
    m.get_raw(&m.raw_gdpa, &m.raw_qpresent);
    assert(m.raw_gdpa != NULL && m.raw_qpresent != NULL);
    return m;
}

static void check_present_wrapped(const char *so_path) {
    struct mock_icd_handle m = open_mock_icd(so_path);

    void *(*gdpa)(void *, const char *) =
        (void *(*)(void *, const char *))m.gipa((void *)0x1, "vkGetDeviceProcAddr");
    assert(gdpa != NULL && (void *)gdpa != m.raw_gdpa);

    m.reset_cnt(0, 0);
    int32_t (*qpresent)(void *, const void *) =
        (int32_t (*)(void *, const void *))gdpa((void *)0x2, "vkQueuePresentKHR");
    assert(qpresent != NULL && (void *)qpresent != m.raw_qpresent);

    /* VK_SUCCESS (0): wait strictly before present */
    assert(qpresent((void *)0x3, (const void *)0x4) == 0);
    int wc = 0, pc = 0, ws = 0, ps = 0;
    m.get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);

    /* VK_SUBOPTIMAL_KHR passthrough */
    m.reset_cnt(TEST_VK_SUBOPTIMAL_KHR, 0);
    assert(qpresent((void *)0x3, (const void *)0x4) == TEST_VK_SUBOPTIMAL_KHR);
    m.get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);

    /* VK_ERROR_OUT_OF_DATE_KHR passthrough */
    m.reset_cnt(TEST_VK_ERROR_OUT_OF_DATE_KHR, 0);
    assert(qpresent((void *)0x3, (const void *)0x4) == TEST_VK_ERROR_OUT_OF_DATE_KHR);
    m.get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);

    /* queue == NULL skips vkQueueWaitIdle but still calls vkQueuePresentKHR */
    m.reset_cnt(TEST_VK_SUBOPTIMAL_KHR, 0);
    assert(qpresent(NULL, (const void *)0x4) == TEST_VK_SUBOPTIMAL_KHR);
    m.get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 0 && pc == 1);

    /* Missing vkQueueWaitIdle safely falls back to raw vkQueuePresentKHR pointer */
    m.reset_cnt(0, 1);
    int32_t (*qpresent_fallback)(void *, const void *) =
        (int32_t (*)(void *, const void *))gdpa((void *)0x2, "vkQueuePresentKHR");
    assert((void *)qpresent_fallback == m.raw_qpresent);

    dlclose(m.h);
}

static void check_present_unwrapped(const char *so_path) {
    struct mock_icd_handle m = open_mock_icd(so_path);

    void *(*gdpa)(void *, const char *) =
        (void *(*)(void *, const char *))m.gipa((void *)0x1, "vkGetDeviceProcAddr");
    assert((void *)gdpa == m.raw_gdpa);

    m.reset_cnt(0, 0);
    int32_t (*qpresent)(void *, const void *) =
        (int32_t (*)(void *, const void *))gdpa((void *)0x2, "vkQueuePresentKHR");
    assert((void *)qpresent == m.raw_qpresent);
    assert(qpresent((void *)0x3, (const void *)0x4) == 0);
    int wc = 0, pc = 0, ws = 0, ps = 0;
    m.get_cnt(&wc, &pc, &ws, &ps);
    assert(wc == 0 && pc == 1);

    /* Direct gipa(inst, "vkQueuePresentKHR") is also unwrapped */
    void *direct_qp = m.gipa((void *)0x1, "vkQueuePresentKHR");
    assert(direct_qp == m.raw_qpresent);

    dlclose(m.h);
}

static void run_dual_preload_checks(const char *so_freedreno, int zink_first) {
    void *(*get_expected)(void) =
        (void *(*)(void))dlsym(RTLD_DEFAULT, "mock_downstream_expected_sentinel");
    assert(get_expected != NULL);
    void *expected_sentinel = get_expected();
    assert(expected_sentinel != NULL);

    /* Verify RTLD_DEFAULT lookup chains across both shims regardless of LD_PRELOAD order */
    void *got_def = dlsym(RTLD_DEFAULT, "mock_downstream_target");
    assert(got_def == expected_sentinel);
    int (*sentinel_call)(void) = (int (*)(void))got_def;
    assert(sentinel_call() == 0x5A6B);

    /* Verify dlopen-handle lookup also chains across both shims */
    g_fake_kgsl = 1; g_fake_mali = 0; g_fake_dmabuf = 1; g_fake_nosync = 1;
    void *h = dlopen(so_freedreno, RTLD_NOW | RTLD_LOCAL);
    assert(h != NULL);
    assert(dlsym(h, "mock_downstream_target") == expected_sentinel);
    dlclose(h);

    /* Verify zinkkopper's own VK_KHR_display filter + present sync still work in both orders */
    check_icd_filter(so_freedreno, 1);
    check_present_wrapped(so_freedreno);

    /* Non-tautological RTLD_NEXT tail-call anchor test:
     * mock_downstream_self_sym is defined ONLY in libmock_downstream_dlsym.so.
     * In zinkkopper:mock_downstream order, broken tail-call in zinkkopper:dlsym would shift the
     * caller anchor from [2] back to [1] and return [2]'s own mock_downstream_self_sym != NULL. */
    void *(*probe_next_self)(void) =
        (void *(*)(void))dlsym(RTLD_DEFAULT, "mock_downstream_probe_rtld_next_self");
    assert(probe_next_self != NULL);
    assert(probe_next_self() == NULL);

    /* Verify RTLD_NEXT("getenv") from main [0] resolves to libzinkkopper_host.so:getenv
     * (same as RTLD_DEFAULT) in both orders; broken tail-call in zink_first order would skip [1]
     * and return libc:getenv instead! */
    void *main_next_ge = dlsym(RTLD_NEXT, "getenv");
    void *zink_ge = dlsym(RTLD_DEFAULT, "getenv");
    assert(main_next_ge != NULL && zink_ge != NULL);
    assert(main_next_ge == zink_ge);

    /* Verify RTLD_NEXT("getenv") from libmock_downstream_dlsym.so:
     * - When zinkkopper is [1] and mock is [2]: searches [3+], finds libc:getenv (!= zink_ge).
     * - When mock is [1] and zinkkopper is [2]: searches [2+], finds [2] zinkkopper:getenv (== zink_ge). */
    void *(*probe_next_getenv)(void) =
        (void *(*)(void))dlsym(RTLD_DEFAULT, "mock_downstream_probe_rtld_next_getenv");
    assert(probe_next_getenv != NULL);
    void *mock_next_ge = probe_next_getenv();
    assert(mock_next_ge != NULL);
    if (zink_first) {
        assert(mock_next_ge != zink_ge);
        Dl_info di = {0};
        assert(dladdr(mock_next_ge, &di) != 0 && di.dli_fname != NULL);
        assert(strstr(di.dli_fname, "zinkkopper") == NULL);
    } else {
        assert(mock_next_ge == zink_ge);
    }

    /* Verify RTLD_NEXT from main binary works cleanly */
    size_t (*next_strlen)(const char *) = (size_t (*)(const char *))dlsym(RTLD_NEXT, "strlen");
    assert(next_strlen != NULL && next_strlen("oronix") == 6);
}

int main(int argc, char **argv) {
    (void)argc;
    if (!getenv("ZINKKOPPER_TEST_PRELOADED")) {
        assert(setenv("ZINKKOPPER_TEST_PRELOADED", "1", 1) == 0);
        assert(setenv("LD_PRELOAD", "./build/host/libzinkkopper_host.so", 1) == 0);
        execv(argv[0], argv);
        perror("execv");
        return 1;
    }

    const char *dual_mode = getenv("ZINKKOPPER_TEST_DUAL");
    if (dual_mode) {
        const char *dual_so = getenv("ZINKKOPPER_TEST_DUAL_SO");
        assert(dual_so != NULL && dual_so[0] != '\0');
        run_dual_preload_checks(dual_so, strcmp(dual_mode, "1") == 0);
        return 0;
    }

    char tmp_dir[] = "/tmp/oronix-zink-test-XXXXXX";
    assert(mkdtemp(tmp_dir) != NULL);
    const char *src = "build/host/libmock_icd_test.so";
    char so_freedreno[256], so_turnip[256], so_panfrost[256], so_panvk[256], so_other[256];
    snprintf(so_freedreno, sizeof(so_freedreno), "%s/libvulkan_freedreno_test.so", tmp_dir);
    snprintf(so_turnip, sizeof(so_turnip), "%s/libturnip_test.so", tmp_dir);
    snprintf(so_panfrost, sizeof(so_panfrost), "%s/libvulkan_panfrost_test.so", tmp_dir);
    snprintf(so_panvk, sizeof(so_panvk), "%s/libpanvk_test.so", tmp_dir);
    snprintf(so_other, sizeof(so_other), "%s/libvulkan_other_test.so", tmp_dir);

    copy_so(src, so_freedreno);
    copy_so(src, so_turnip);
    copy_so(src, so_panfrost);
    copy_so(src, so_panvk);
    copy_so(src, so_other);

    /* Case 1: KGSL present, Mali absent */
    g_fake_kgsl = 1; g_fake_mali = 0;
    check_icd_filter(so_freedreno, 1);
    check_icd_filter(so_turnip, 1);
    check_icd_filter(so_panfrost, 0);
    check_icd_filter(so_panvk, 0);
    check_icd_filter(so_other, 0);

    /* Case 2: Mali present, KGSL absent */
    g_fake_kgsl = 0; g_fake_mali = 1;
    check_icd_filter(so_freedreno, 0);
    check_icd_filter(so_turnip, 0);
    check_icd_filter(so_panfrost, 1);
    check_icd_filter(so_panvk, 1);
    check_icd_filter(so_other, 0);

    /* Case 3: Both present */
    g_fake_kgsl = 1; g_fake_mali = 1;
    check_icd_filter(so_freedreno, 1);
    check_icd_filter(so_panfrost, 1);
    check_icd_filter(so_other, 0);

    /* Case 4: Neither present */
    g_fake_kgsl = 0; g_fake_mali = 0;
    check_icd_filter(so_freedreno, 0);
    check_icd_filter(so_turnip, 0);
    check_icd_filter(so_panfrost, 0);
    check_icd_filter(so_panvk, 0);
    check_icd_filter(so_other, 0);

    /* Case 5: Marker present (KGSL & Mali) -> vkQueueWaitIdle strictly before vkQueuePresentKHR */
    unsetenv("ORONIX_DISABLE_PRESENT_SYNC");
    unsetenv("ORONIX_FORCE_PRESENT_SYNC");
    g_fake_dmabuf = 1; g_fake_nosync = 1;
    g_fake_kgsl = 1; g_fake_mali = 0;
    check_present_wrapped(so_freedreno);
    g_fake_kgsl = 0; g_fake_mali = 1;
    check_present_wrapped(so_panfrost);

    /* Case 6: Marker absent (Linux >= 6.0) -> exact raw gdpa & vkQueuePresentKHR pointers */
    g_fake_kgsl = 1; g_fake_mali = 0;
    g_fake_dmabuf = 0; g_fake_nosync = 0;
    check_present_unwrapped(so_freedreno);
    g_fake_dmabuf = 1; g_fake_nosync = 0;
    check_present_unwrapped(so_freedreno);
    g_fake_dmabuf = 0; g_fake_nosync = 1;
    check_present_unwrapped(so_freedreno);

    /* Case 7: Env overrides (DISABLE wins over marker & FORCE; FORCE alone wraps without markers) */
    g_fake_kgsl = 1; g_fake_mali = 0; g_fake_dmabuf = 1; g_fake_nosync = 1;
    assert(setenv("ORONIX_DISABLE_PRESENT_SYNC", "1", 1) == 0);
    check_present_unwrapped(so_freedreno);
    assert(setenv("ORONIX_FORCE_PRESENT_SYNC", "1", 1) == 0);
    check_present_unwrapped(so_freedreno);
    unsetenv("ORONIX_DISABLE_PRESENT_SYNC");
    g_fake_dmabuf = 0; g_fake_nosync = 0;
    check_present_wrapped(so_freedreno);
    unsetenv("ORONIX_FORCE_PRESENT_SYNC");

    /* Case 8: ICD reload UAF test (distinct mappings + dlclose before invoking second ICD) */
    g_fake_kgsl = 1; g_fake_mali = 1; g_fake_dmabuf = 1; g_fake_nosync = 1;
    {
        struct mock_icd_handle m1 = open_mock_icd(so_freedreno);
        void *(*gdpa1)(void *, const char *) =
            (void *(*)(void *, const char *))m1.gipa((void *)0x1, "vkGetDeviceProcAddr");
        assert(gdpa1 != NULL);
        m1.reset_cnt(0, 0);
        int32_t (*qp1)(void *, const void *) =
            (int32_t (*)(void *, const void *))gdpa1((void *)0x2, "vkQueuePresentKHR");
        assert(qp1 != NULL && qp1((void *)0x3, (const void *)0x4) == 0);
        int wc = 0, pc = 0, ws = 0, ps = 0;
        m1.get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);

        /* Open second ICD while first is still mapped (guarantees distinct address -> p != prev_gipa),
         * then dlclose first ICD so any stale function pointer from m1 would SIGSEGV. */
        struct mock_icd_handle m2 = open_mock_icd(so_panfrost);
        dlclose(m1.h);

        void *(*gdpa2)(void *, const char *) =
            (void *(*)(void *, const char *))m2.gipa((void *)0x11, "vkGetDeviceProcAddr");
        assert(gdpa2 != NULL && (void *)gdpa2 != m2.raw_gdpa);
        m2.reset_cnt(TEST_VK_SUBOPTIMAL_KHR, 0);
        int32_t (*qp2)(void *, const void *) =
            (int32_t (*)(void *, const void *))gdpa2((void *)0x12, "vkQueuePresentKHR");
        assert(qp2 != NULL && (void *)qp2 != m2.raw_qpresent);
        assert(qp2((void *)0x13, (const void *)0x14) == TEST_VK_SUBOPTIMAL_KHR);
        m2.get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);
        dlclose(m2.h);

        /* Sequential close-then-reopen reload path */
        struct mock_icd_handle m3 = open_mock_icd(so_turnip);
        void *(*gdpa3)(void *, const char *) =
            (void *(*)(void *, const char *))m3.gipa((void *)0x21, "vkGetDeviceProcAddr");
        assert(gdpa3 != NULL);
        m3.reset_cnt(0, 0);
        int32_t (*qp3)(void *, const void *) =
            (int32_t (*)(void *, const void *))gdpa3((void *)0x22, "vkQueuePresentKHR");
        assert(qp3 != NULL && qp3((void *)0x23, (const void *)0x24) == 0);
        m3.get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);
        dlclose(m3.h);
    }

    /* Case 9: Direct gipa(inst, "vkQueuePresentKHR") path */
    {
        g_fake_kgsl = 1; g_fake_mali = 0; g_fake_dmabuf = 1; g_fake_nosync = 1;
        struct mock_icd_handle m = open_mock_icd(so_freedreno);
        m.reset_cnt(TEST_VK_SUBOPTIMAL_KHR, 0);
        int32_t (*qpresent)(void *, const void *) =
            (int32_t (*)(void *, const void *))m.gipa((void *)0x1, "vkQueuePresentKHR");
        assert(qpresent != NULL && (void *)qpresent != m.raw_qpresent);
        assert(qpresent((void *)0x3, (const void *)0x4) == TEST_VK_SUBOPTIMAL_KHR);
        int wc = 0, pc = 0, ws = 0, ps = 0;
        m.get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);

        m.reset_cnt(0, 0);
        assert(qpresent(NULL, (const void *)0x4) == 0);
        m.get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 0 && pc == 1);

        /* Direct gipa with missing vkQueueWaitIdle returns raw pointer safely */
        m.reset_cnt(0, 1);
        void *raw_fb = m.gipa((void *)0x1, "vkQueuePresentKHR");
        assert(raw_fb == m.raw_qpresent);
        dlclose(m.h);
    }

    /* Case 10: Dual-LD_PRELOAD dlsym chaining in BOTH stacking orders (A:B and B:A) */
    for (int order = 0; order < 2; order++) {
        pid_t pid = fork();
        assert(pid >= 0);
        if (pid == 0) {
            assert(setenv("ZINKKOPPER_TEST_DUAL", order == 0 ? "1" : "2", 1) == 0);
            assert(setenv("ZINKKOPPER_TEST_DUAL_SO", so_freedreno, 1) == 0);
            assert(setenv("LD_PRELOAD",
                          order == 0
                              ? "./build/host/libzinkkopper_host.so:./build/host/libmock_downstream_dlsym.so"
                              : "./build/host/libmock_downstream_dlsym.so:./build/host/libzinkkopper_host.so",
                          1) == 0);
            execv(argv[0], argv);
            perror("execv dual");
            _exit(127);
        }
        int status = 0;
        assert(waitpid(pid, &status, 0) == pid);
        assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    }

    /* Case 11: zink_active() requires /run/user/0/wl-dmabuf (EGL LIBGL_ALWAYS_SOFTWARE & hide-sw-device gating) */
    {
        char so_egl_mesa[256];
        snprintf(so_egl_mesa, sizeof(so_egl_mesa), "%s/libEGL_mesa_test.so", tmp_dir);
        copy_so(src, so_egl_mesa);

        void *h_egl = dlopen(so_egl_mesa, RTLD_NOW | RTLD_LOCAL);
        assert(h_egl != NULL);
        char *(*query_env)(const char *) = (char *(*)(const char *))dlsym(h_egl, "mock_egl_query_env");
        void *(*get_raw_qd)(void) = (void *(*)(void))dlsym(h_egl, "mock_egl_get_raw_qd");
        assert(query_env != NULL && get_raw_qd != NULL);
        void *raw_qd = get_raw_qd();
        assert(raw_qd != NULL);

        unsetenv("LIBGL_ALWAYS_SOFTWARE");
        assert(setenv("MESA_LOADER_DRIVER_OVERRIDE", "zink", 1) == 0);
        assert(setenv("WAYLAND_DISPLAY", "wayland-0", 1) == 0);
        assert(setenv("ORONIX_EGL_HIDE_SW_DEVICE", "1", 1) == 0);
        g_fake_render_d128 = 0;

        /* Marker present -> LIBGL_ALWAYS_SOFTWARE="1" for libEGL_mesa, and eglQueryDevicesEXT hides sw device */
        g_fake_dmabuf = 1;
        const char *v = query_env("LIBGL_ALWAYS_SOFTWARE");
        assert(v != NULL && strcmp(v, "1") == 0);
        /* Direct call from main binary (not libEGL_mesa) never gets synthetic "1" */
        assert(getenv("LIBGL_ALWAYS_SOFTWARE") == NULL);

        /* Prime eglQueryDeviceStringEXT cache, then resolve eglQueryDevicesEXT while active */
        assert(dlsym(h_egl, "eglQueryDeviceStringEXT") != NULL);
        unsigned int (*qd_wrapped)(int, void **, int *) =
            (unsigned int (*)(int, void **, int *))dlsym(h_egl, "eglQueryDevicesEXT");
        assert(qd_wrapped != NULL && (void *)qd_wrapped != raw_qd);
        void *devs[4] = {0};
        int ndevs = 0;
        assert(qd_wrapped(4, devs, &ndevs) == 1U && ndevs == 1 && devs[0] == (void *)0x102);

        /* Marker absent -> LIBGL_ALWAYS_SOFTWARE=NULL, wrapped qd passes through, fresh dlsym is unwrapped */
        g_fake_dmabuf = 0;
        assert(query_env("LIBGL_ALWAYS_SOFTWARE") == NULL);
        ndevs = 0;
        assert(qd_wrapped(4, devs, &ndevs) == 1U && ndevs == 2 && devs[0] == (void *)0x101);
        void *qd_unwrapped = dlsym(h_egl, "eglQueryDevicesEXT");
        assert(qd_unwrapped == raw_qd);

        /* renderD128 present, missing MESA_LOADER_DRIVER_OVERRIDE, or missing WAYLAND_DISPLAY -> inactive */
        g_fake_dmabuf = 1;
        g_fake_render_d128 = 1;
        assert(query_env("LIBGL_ALWAYS_SOFTWARE") == NULL);
        g_fake_render_d128 = 0;
        unsetenv("MESA_LOADER_DRIVER_OVERRIDE");
        assert(query_env("LIBGL_ALWAYS_SOFTWARE") == NULL);
        assert(setenv("MESA_LOADER_DRIVER_OVERRIDE", "zink", 1) == 0);
        unsetenv("WAYLAND_DISPLAY");
        assert(query_env("LIBGL_ALWAYS_SOFTWARE") == NULL);
        assert(setenv("WAYLAND_DISPLAY", "wayland-0", 1) == 0);

        /* Explicit LIBGL_ALWAYS_SOFTWARE=0 in env is preserved even when zink_active() is true */
        assert(setenv("LIBGL_ALWAYS_SOFTWARE", "0", 1) == 0);
        v = query_env("LIBGL_ALWAYS_SOFTWARE");
        assert(v != NULL && strcmp(v, "0") == 0);
        unsetenv("LIBGL_ALWAYS_SOFTWARE");
        unsetenv("MESA_LOADER_DRIVER_OVERRIDE");
        unsetenv("WAYLAND_DISPLAY");
        unsetenv("ORONIX_EGL_HIDE_SW_DEVICE");

        dlclose(h_egl);
        unlink(so_egl_mesa);
    }

    unlink(so_freedreno); unlink(so_turnip); unlink(so_panfrost);
    unlink(so_panvk); unlink(so_other);
    rmdir(tmp_dir);

    printf("zinkkopper_test: all checks passed\n");
    return 0;
}

#endif /* MOCK_ICD_SO / MOCK_DOWNSTREAM_SO */
