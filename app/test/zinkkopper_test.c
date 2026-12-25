/*
 * Host C unit test for zinkkopper.c generalized is_android_non_drm_icd() VK_KHR_display filter.
 * Covers both (libvulkan_freedreno|turnip) + /dev/kgsl-3d0 AND (libvulkan_panfrost|panvk) + /dev/mali0
 * against the real compiled build/host/libzinkkopper_host.so via LD_PRELOAD self-re-exec and
 * a strong access() override exported with -rdynamic.
 *
 * Dual-compiled: -DMOCK_ICD_SO builds build/host/libmock_icd_test.so.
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
    return 0;
}

static void *mock_gdpa(void *dev, const char *name) {
    (void)dev;
    if (!name) return NULL;
    if (strcmp(name, "vkQueueWaitIdle") == 0) return (void *)mock_queue_wait_idle;
    if (strcmp(name, "vkQueuePresentKHR") == 0) return (void *)mock_queue_present;
    return NULL;
}

__attribute__((visibility("default")))
void mock_reset_present_counters(void) {
    g_mock_seq = g_mock_wait_seq = g_mock_present_seq = 0;
    g_mock_wait_count = g_mock_present_count = 0;
}

__attribute__((visibility("default")))
void mock_get_present_counters(int *wait_cnt, int *pres_cnt, int *wait_seq, int *pres_seq) {
    *wait_cnt = g_mock_wait_count;
    *pres_cnt = g_mock_present_count;
    *wait_seq = g_mock_wait_seq;
    *pres_seq = g_mock_present_seq;
}

__attribute__((visibility("default")))
void *vk_icdGetInstanceProcAddr(void *inst, const char *name) {
    if (!inst && name && strcmp(name, "vkEnumerateInstanceExtensionProperties") == 0) {
        return (void *)mock_enum_exts;
    }
    if (name && strcmp(name, "vkGetDeviceProcAddr") == 0) {
        return (void *)mock_gdpa;
    }
    if (name && strcmp(name, "vkQueueWaitIdle") == 0) {
        return (void *)mock_queue_wait_idle;
    }
    if (name && strcmp(name, "vkQueuePresentKHR") == 0) {
        return (void *)mock_queue_present;
    }
    return NULL;
}

#else /* Test driver */

#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/syscall.h>
#include <unistd.h>

static int g_fake_kgsl = 0;
static int g_fake_mali = 0;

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

int main(int argc, char **argv) {
    (void)argc;
    if (!getenv("ZINKKOPPER_TEST_PRELOADED")) {
        assert(setenv("ZINKKOPPER_TEST_PRELOADED", "1", 1) == 0);
        assert(setenv("LD_PRELOAD", "./build/host/libzinkkopper_host.so", 1) == 0);
        execv(argv[0], argv);
        perror("execv");
        return 1;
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

    /* Case 5: Present sync wrapper waits on queue strictly before vkQueuePresentKHR when forced */
    if (!getenv("ZINKKOPPER_TEST_PRESENT_PHASE")) {
        g_fake_kgsl = 1; g_fake_mali = 0;
        assert(setenv("ORONIX_FORCE_PRESENT_SYNC", "1", 1) == 0);
        void *h = dlopen(so_freedreno, RTLD_NOW | RTLD_LOCAL);
        assert(h != NULL);
        void *(*gipa)(void *, const char *) = (void *(*)(void *, const char *))dlsym(h, "vk_icdGetInstanceProcAddr");
        void (*reset_cnt)(void) = (void (*)(void))dlsym(h, "mock_reset_present_counters");
        void (*get_cnt)(int *, int *, int *, int *) =
            (void (*)(int *, int *, int *, int *))dlsym(h, "mock_get_present_counters");
        assert(gipa && reset_cnt && get_cnt);
        void *(*gdpa)(void *, const char *) = (void *(*)(void *, const char *))gipa((void *)0x1, "vkGetDeviceProcAddr");
        assert(gdpa != NULL);
        int32_t (*qpresent)(void *, const void *) =
            (int32_t (*)(void *, const void *))gdpa((void *)0x2, "vkQueuePresentKHR");
        assert(qpresent != NULL);
        reset_cnt();
        assert(qpresent((void *)0x3, (const void *)0x4) == 0);
        int wc = 0, pc = 0, ws = 0, ps = 0;
        get_cnt(&wc, &pc, &ws, &ps);
        assert(wc == 1 && pc == 1 && ws > 0 && ws < ps);
        dlclose(h);
    }

    unlink(so_freedreno); unlink(so_turnip); unlink(so_panfrost);
    unlink(so_panvk); unlink(so_other);
    rmdir(tmp_dir);

    printf("zinkkopper_test: all checks passed\n");
    return 0;
}

#endif /* MOCK_ICD_SO */
