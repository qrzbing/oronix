/*
 * Host-side Turnip Vulkan + ASurfaceControl presenter for zwp_linux_dmabuf_v1.
 * Loads libvulkan_freedreno.so directly via Android's HMI Vulkan HAL symbol (zero
 * libadrenotools hooks), imports guest dma-buf fds (LINEAR + optional Qualcomm UBWC),
 * blits to a 4-buffered linear AHardwareBuffer on the GPU using async sync_fd fences
 * (no per-frame CPU stall when supported), and submits via ASurfaceControl.
 *
 * shortcut: single-plane DRM_FORMAT_{X,A}{RGB,BGR}8888; requests CPU_READ_OFTEN on the
 * destination AHardwareBuffer so Qualcomm gralloc and stubbed-gralloc Turnip both agree
 * on linear layout without private gralloc perform() calls (guest buffers still use UBWC).
 */
#define _GNU_SOURCE
#define VK_USE_PLATFORM_ANDROID_KHR
#include "wlgpu.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/rect.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)

#define DRM_FORMAT_XRGB8888 0x34325258U
#define DRM_FORMAT_ARGB8888 0x34325241U
#define DRM_FORMAT_XBGR8888 0x34324258U
#define DRM_FORMAT_ABGR8888 0x34324241U

#define GPU_SLOTS 4

/* Minimal Android hwvulkan HAL declarations (avoids private libhardware headers) */
struct hw_module_methods_t;
struct hw_device_t {
    uint32_t tag, version;
    void *module;
    uint64_t reserved[12];
    int (*close)(struct hw_device_t *);
};
struct hw_module_t {
    uint32_t tag;
    uint16_t mod_api, hal_api;
    const char *id, *name, *author;
    struct hw_module_methods_t *methods;
    void *dso;
    uint64_t reserved[25];
};
struct hw_module_methods_t {
    int (*open)(const struct hw_module_t *, const char *, struct hw_device_t **);
};
struct hwvulkan_device_t {
    struct hw_device_t common;
    PFN_vkEnumerateInstanceExtensionProperties EnumerateInstanceExtensionProperties;
    PFN_vkCreateInstance CreateInstance;
    PFN_vkGetInstanceProcAddr GetInstanceProcAddr;
};

/* API 29+ ASurfaceControl symbols loaded dynamically to keep minSdk=26 */
typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;
typedef void (*tx_on_complete_fn)(void *, ASurfaceTransactionStats *);
static struct {
    int ready;
    void *and_lib;
    ASurfaceControl *(*createFromWindow)(ANativeWindow *, const char *);
    void (*release)(ASurfaceControl *);
    ASurfaceTransaction *(*txCreate)(void);
    void (*txDelete)(ASurfaceTransaction *);
    void (*txApply)(ASurfaceTransaction *);
    void (*txReparent)(ASurfaceTransaction *, ASurfaceControl *, ASurfaceControl *);
    void (*txSetVisibility)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*txSetZOrder)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*txSetBuffer)(ASurfaceTransaction *, ASurfaceControl *, AHardwareBuffer *, int);
    void (*txSetTransparency)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*txSetGeometry)(ASurfaceTransaction *, ASurfaceControl *, const ARect *, const ARect *, int32_t);
    void (*txSetCrop)(ASurfaceTransaction *, ASurfaceControl *, const ARect *);
    void (*txSetPosition)(ASurfaceTransaction *, ASurfaceControl *, int32_t, int32_t);
    void (*txSetScale)(ASurfaceTransaction *, ASurfaceControl *, float, float);
    void (*txSetBufferTransform)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*txSetOnComplete)(ASurfaceTransaction *, void *, tx_on_complete_fn);
    int (*statsGetPrevRelFence)(ASurfaceTransactionStats *, ASurfaceControl *);
    void (*txSetFrameRate)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t);
    void (*txSetFrameRateStrategy)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t, int8_t);
} g_sc;

static char g_vk_err[256];
static void (*g_wake_cb)(void);

static struct {
    int ready;
    int has_ubwc;
    int has_sync_fd;
    int linear_blit_lin;
    int linear_blit_ubwc;
    int logged_ubwc;
    void *hw_lib;
    void *vk_lib;
    struct hwvulkan_device_t *hdev;
    VkInstance inst;
    VkPhysicalDevice pd;
    VkPhysicalDeviceMemoryProperties mp;
    VkDevice dev;
    VkQueue queue;
    VkCommandPool pool;

    PFN_vkDestroyInstance destroyInstance;
    PFN_vkDestroyDevice destroyDevice;
    PFN_vkGetDeviceQueue getDeviceQueue;
    PFN_vkCreateImage createImage;
    PFN_vkDestroyImage destroyImage;
    PFN_vkGetImageMemoryRequirements getImageMemoryRequirements;
    PFN_vkAllocateMemory allocateMemory;
    PFN_vkFreeMemory freeMemory;
    PFN_vkBindImageMemory bindImageMemory;
    PFN_vkGetMemoryFdPropertiesKHR getMemoryFdProps;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID getAhbProps;
    PFN_vkCreateCommandPool createCommandPool;
    PFN_vkDestroyCommandPool destroyCommandPool;
    PFN_vkAllocateCommandBuffers allocateCommandBuffers;
    PFN_vkFreeCommandBuffers freeCommandBuffers;
    PFN_vkBeginCommandBuffer beginCommandBuffer;
    PFN_vkEndCommandBuffer endCommandBuffer;
    PFN_vkCmdPipelineBarrier cmdPipelineBarrier;
    PFN_vkCmdBlitImage cmdBlitImage;
    PFN_vkQueueSubmit queueSubmit;
    PFN_vkQueueWaitIdle queueWaitIdle;
    PFN_vkCreateFence createFence;
    PFN_vkDestroyFence destroyFence;
    PFN_vkResetFences resetFences;
    PFN_vkWaitForFences waitForFences;
    PFN_vkGetFenceFdKHR getFenceFd;
    PFN_vkCreateSemaphore createSemaphore;
    PFN_vkDestroySemaphore destroySemaphore;
    PFN_vkImportSemaphoreFdKHR importSemaphoreFd;
} g_vk;

struct wlgpu_buf {
    uint32_t w, h;
    int opaque;
    int linear_blit;
    int dmabuf_fd;
    VkImage img;
    VkDeviceMemory mem;
};

struct gpu_slot {
    AHardwareBuffer *ahb;
    VkImage img;
    VkDeviceMemory mem;
    uint32_t w, h;
    int is_shm;
    VkCommandBuffer cmd;
    VkFence fence;
    VkSemaphore wait_src;
    VkSemaphore wait_sf;
    int blit_done_fd;
    int sf_busy;
    int sf_rel_fd;
    uint32_t use_seq;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t lock;
    pthread_cond_t cond;
    int detached;
    int destroyed;
    int want_wake;
    ASurfaceControl *sc;
    ANativeWindow *parent_nw;
    uint32_t sc_gen;
    float applied_hz;
    struct gpu_slot slots[GPU_SLOTS];
    int cur_slot;
    int next_slot;
    int last_slot;
    ARect last_sr;
    int last_opaque;
    int visible;
    int32_t last_dx, last_dy, last_dw, last_dh, last_z;
};

struct tx_ctx {
    struct wlgpu_win *gw;
    ASurfaceControl *sc;
    uint32_t gen;
    uint32_t slot_seq;
    int prev_slot;
};

static uint32_t find_mem_type(uint32_t bits) {
    for (uint32_t i = 0; i < g_vk.mp.memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static void close_fd_p(int *fdp) {
    if (fdp && *fdp >= 0) {
        close(*fdp);
        *fdp = -1;
    }
}

static int fd_is_ready(int fd) {
    if (fd < 0) return 1;
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    return poll(&pfd, 1, 0) > 0;
}

static void wait_sync_fd(int fd, int timeout_ms) {
    if (fd < 0) return;
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, timeout_ms);
}

static int format_mod_has_features(PFN_vkGetPhysicalDeviceFormatProperties2 gfp2,
                                   VkFormat fmt, uint64_t mod, VkFormatFeatureFlags need) {
    if (!gfp2) return 0;
    VkDrmFormatModifierPropertiesEXT mods[16];
    VkDrmFormatModifierPropertiesListEXT ml = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT,
        .drmFormatModifierCount = 16,
        .pDrmFormatModifierProperties = mods,
    };
    VkFormatProperties2 fp2 = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &ml };
    gfp2(g_vk.pd, fmt, &fp2);
    for (uint32_t i = 0; i < ml.drmFormatModifierCount && i < 16; i++) {
        if (mods[i].drmFormatModifier == mod &&
            mods[i].drmFormatModifierPlaneCount == 1 &&
            (mods[i].drmFormatModifierTilingFeatures & need) == need) {
            return 1;
        }
    }
    return 0;
}

static int load_sc_syms(void) {
    if (g_sc.ready) return 1;
    g_sc.and_lib = dlopen("libandroid.so", RTLD_NOW);
    if (!g_sc.and_lib) return 0;
#define SC_SYM(field, name) do { \
    *(void **)(&g_sc.field) = dlsym(g_sc.and_lib, name); \
    if (!g_sc.field) return 0; \
} while (0)
    SC_SYM(createFromWindow,     "ASurfaceControl_createFromWindow");
    SC_SYM(release,              "ASurfaceControl_release");
    SC_SYM(txCreate,             "ASurfaceTransaction_create");
    SC_SYM(txDelete,             "ASurfaceTransaction_delete");
    SC_SYM(txApply,              "ASurfaceTransaction_apply");
    SC_SYM(txReparent,           "ASurfaceTransaction_reparent");
    SC_SYM(txSetVisibility,      "ASurfaceTransaction_setVisibility");
    SC_SYM(txSetZOrder,          "ASurfaceTransaction_setZOrder");
    SC_SYM(txSetBuffer,          "ASurfaceTransaction_setBuffer");
    SC_SYM(txSetTransparency,    "ASurfaceTransaction_setBufferTransparency");
    SC_SYM(txSetGeometry,        "ASurfaceTransaction_setGeometry");
    SC_SYM(txSetOnComplete,      "ASurfaceTransaction_setOnComplete");
    SC_SYM(statsGetPrevRelFence, "ASurfaceTransactionStats_getPreviousReleaseFenceFd");
#undef SC_SYM
    *(void **)(&g_sc.txSetCrop) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setCrop");
    *(void **)(&g_sc.txSetPosition) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setPosition");
    *(void **)(&g_sc.txSetScale) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setScale");
    *(void **)(&g_sc.txSetBufferTransform) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setBufferTransform");
    *(void **)(&g_sc.txSetFrameRate) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setFrameRate");
    *(void **)(&g_sc.txSetFrameRateStrategy) = dlsym(g_sc.and_lib, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    g_sc.ready = 1;
    return 1;
}

static void vk_shutdown_only(void) {
    if (g_vk.dev) {
        if (g_vk.queue && g_vk.queueWaitIdle) g_vk.queueWaitIdle(g_vk.queue);
        if (g_vk.pool && g_vk.destroyCommandPool) g_vk.destroyCommandPool(g_vk.dev, g_vk.pool, NULL);
        if (g_vk.destroyDevice) g_vk.destroyDevice(g_vk.dev, NULL);
    }
    if (g_vk.inst && g_vk.destroyInstance) g_vk.destroyInstance(g_vk.inst, NULL);
    if (g_vk.hdev && g_vk.hdev->common.close) g_vk.hdev->common.close(&g_vk.hdev->common);
    if (g_vk.vk_lib) dlclose(g_vk.vk_lib);
    if (g_vk.hw_lib) dlclose(g_vk.hw_lib);
    memset(&g_vk, 0, sizeof(g_vk));
}

static void set_vk_err(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_vk_err, sizeof(g_vk_err), fmt, ap);
    va_end(ap);
}

static int vk_init_driver(const char *path) {
    /* Preload bundled libhardware.so stub so host Turnip resolves hw_get_module in app namespace */
    g_vk.hw_lib = dlopen("libhardware.so", RTLD_NOW | RTLD_LOCAL);
    g_vk.vk_lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!g_vk.vk_lib) {
        const char *err = dlerror();
        LOGW("Host Turnip %s not loaded (%s)", path, err ? err : "unknown");
        set_vk_err("dlopen: %s", err ? err : "unknown");
        vk_shutdown_only();
        return 0;
    }

    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk.vk_lib, "vk_icdGetInstanceProcAddr");
    PFN_vkCreateInstance ci = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
    if (!gipa) {
        struct hw_module_t *hmi = (struct hw_module_t *)dlsym(g_vk.vk_lib, "HMI");
        if (!hmi || !hmi->methods || !hmi->methods->open ||
            hmi->methods->open(hmi, "vk0", (struct hw_device_t **)&g_vk.hdev) != 0 || !g_vk.hdev) {
            LOGW("Failed to open Turnip HAL HMI (%s)", path);
            set_vk_err("failed to open Vulkan HAL HMI");
            vk_shutdown_only();
            return 0;
        }
        gipa = g_vk.hdev->GetInstanceProcAddr;
        ci = g_vk.hdev->CreateInstance;
    }

    VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1 };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
    VkResult ir = (gipa && ci) ? ci(&ici, NULL, &g_vk.inst) : VK_ERROR_INITIALIZATION_FAILED;
    if (ir != VK_SUCCESS) {
        LOGW("Turnip vkCreateInstance failed: %d (%s)", ir, path);
        set_vk_err("vkCreateInstance failed (%d)", ir);
        vk_shutdown_only();
        return 0;
    }

    g_vk.destroyInstance = (PFN_vkDestroyInstance)gipa(g_vk.inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices epd = (PFN_vkEnumeratePhysicalDevices)gipa(g_vk.inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties gpdp = (PFN_vkGetPhysicalDeviceProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties gpdmp = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkGetPhysicalDeviceFormatProperties2 gfp2 = (PFN_vkGetPhysicalDeviceFormatProperties2)gipa(g_vk.inst, "vkGetPhysicalDeviceFormatProperties2");
    PFN_vkGetPhysicalDeviceExternalFenceProperties gefp = (PFN_vkGetPhysicalDeviceExternalFenceProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceExternalFenceProperties");
    PFN_vkGetPhysicalDeviceExternalSemaphoreProperties gesp = (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceExternalSemaphoreProperties");
    PFN_vkCreateDevice cd = (PFN_vkCreateDevice)gipa(g_vk.inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)gipa(g_vk.inst, "vkGetDeviceProcAddr");

    uint32_t nd = 0;
    if (!epd || !gpdp || !gpdmp || !cd || !gdpa || epd(g_vk.inst, &nd, NULL) != VK_SUCCESS || nd == 0) {
        LOGW("Turnip found no physical devices (%s)", path);
        set_vk_err("no compatible physical GPU device");
        vk_shutdown_only();
        return 0;
    }
    uint32_t one = 1;
    epd(g_vk.inst, &one, &g_vk.pd);
    gpdmp(g_vk.pd, &g_vk.mp);

    const VkFormatFeatureFlags ubwc_need = VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;
    g_vk.has_ubwc = format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, ubwc_need) &&
                    format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, ubwc_need);
    const VkFormatFeatureFlags lin_need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
    g_vk.linear_blit_lin = format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_LINEAR, lin_need) &&
                           format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_LINEAR, lin_need);
    g_vk.linear_blit_ubwc = g_vk.has_ubwc &&
                            format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, lin_need) &&
                            format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, lin_need);

    int want_sync = 0;
    if (gefp && gesp) {
        VkPhysicalDeviceExternalFenceInfo efi = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_FENCE_INFO,
            .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        VkExternalFenceProperties efp = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES };
        gefp(g_vk.pd, &efi, &efp);
        VkPhysicalDeviceExternalSemaphoreInfo esi = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO,
            .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        VkExternalSemaphoreProperties esp = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES };
        gesp(g_vk.pd, &esi, &esp);
        want_sync = ((efp.externalFenceFeatures & VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT) != 0) &&
                    ((esp.externalSemaphoreFeatures & VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT) != 0);
    }

    const char *exts[] = {
        "VK_KHR_external_memory_fd",
        "VK_EXT_external_memory_dma_buf",
        "VK_EXT_image_drm_format_modifier",
        "VK_ANDROID_external_memory_android_hardware_buffer",
        "VK_KHR_external_fence_fd",
        "VK_KHR_external_semaphore_fd",
    };
    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0, .queueCount = 1, .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = want_sync ? 6U : 4U,
        .ppEnabledExtensionNames = exts,
    };
    VkResult r = cd(g_vk.pd, &dci, NULL, &g_vk.dev);
    if (r != VK_SUCCESS && want_sync) {
        want_sync = 0;
        dci.enabledExtensionCount = 4U;
        r = cd(g_vk.pd, &dci, NULL, &g_vk.dev);
    }
    if (r != VK_SUCCESS) {
        LOGW("Turnip vkCreateDevice failed: %d (%s)", r, path);
        set_vk_err("vkCreateDevice failed (%d)", r);
        vk_shutdown_only();
        return 0;
    }

#define GD(field, name) do { \
    g_vk.field = (PFN_##name)gdpa(g_vk.dev, #name); \
    if (!g_vk.field) { LOGW("Missing %s", #name); set_vk_err("missing symbol %s", #name); vk_shutdown_only(); return 0; } \
} while (0)
    GD(destroyDevice, vkDestroyDevice);
    GD(getDeviceQueue, vkGetDeviceQueue);
    GD(createImage, vkCreateImage);
    GD(destroyImage, vkDestroyImage);
    GD(getImageMemoryRequirements, vkGetImageMemoryRequirements);
    GD(allocateMemory, vkAllocateMemory);
    GD(freeMemory, vkFreeMemory);
    GD(bindImageMemory, vkBindImageMemory);
    GD(getMemoryFdProps, vkGetMemoryFdPropertiesKHR);
    GD(getAhbProps, vkGetAndroidHardwareBufferPropertiesANDROID);
    GD(createCommandPool, vkCreateCommandPool);
    GD(destroyCommandPool, vkDestroyCommandPool);
    GD(allocateCommandBuffers, vkAllocateCommandBuffers);
    GD(freeCommandBuffers, vkFreeCommandBuffers);
    GD(beginCommandBuffer, vkBeginCommandBuffer);
    GD(endCommandBuffer, vkEndCommandBuffer);
    GD(cmdPipelineBarrier, vkCmdPipelineBarrier);
    GD(cmdBlitImage, vkCmdBlitImage);
    GD(queueSubmit, vkQueueSubmit);
    GD(queueWaitIdle, vkQueueWaitIdle);
    GD(createFence, vkCreateFence);
    GD(destroyFence, vkDestroyFence);
    GD(resetFences, vkResetFences);
    GD(waitForFences, vkWaitForFences);
#undef GD

    if (want_sync) {
        g_vk.getFenceFd = (PFN_vkGetFenceFdKHR)gdpa(g_vk.dev, "vkGetFenceFdKHR");
        g_vk.createSemaphore = (PFN_vkCreateSemaphore)gdpa(g_vk.dev, "vkCreateSemaphore");
        g_vk.destroySemaphore = (PFN_vkDestroySemaphore)gdpa(g_vk.dev, "vkDestroySemaphore");
        g_vk.importSemaphoreFd = (PFN_vkImportSemaphoreFdKHR)gdpa(g_vk.dev, "vkImportSemaphoreFdKHR");
        g_vk.has_sync_fd = (g_vk.getFenceFd && g_vk.createSemaphore &&
                            g_vk.destroySemaphore && g_vk.importSemaphoreFd);
    }

    g_vk.getDeviceQueue(g_vk.dev, 0, 0, &g_vk.queue);
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
    };
    if (g_vk.createCommandPool(g_vk.dev, &cpci, NULL, &g_vk.pool) != VK_SUCCESS) {
        set_vk_err("vkCreateCommandPool failed");
        vk_shutdown_only();
        return 0;
    }

    VkPhysicalDeviceProperties props;
    gpdp(g_vk.pd, &props);
    LOGI("GPU presenter ready: %s (Vulkan %u.%u.%u, ubwc=%d, sync_fd=%d, linear_blit=%d/%d)", props.deviceName,
         VK_API_VERSION_MAJOR(props.apiVersion),
         VK_API_VERSION_MINOR(props.apiVersion),
         VK_API_VERSION_PATCH(props.apiVersion),
         g_vk.has_ubwc, g_vk.has_sync_fd, g_vk.linear_blit_lin, g_vk.linear_blit_ubwc);
    g_vk.ready = 1;
    g_vk_err[0] = '\0';
    return 1;
}

int wlgpu_init(const char *driver_path) {
    if (g_vk.ready) return 1;
    g_vk_err[0] = '\0';
    if (!load_sc_syms()) {
        LOGI("ASurfaceControl unavailable (API < 29); dmabuf disabled");
        if (driver_path && driver_path[0]) set_vk_err("ASurfaceControl unavailable (API < 29)");
        wlgpu_shutdown();
        return 0;
    }
    if (!driver_path || !driver_path[0]) {
        LOGI("No host Turnip configured; dmabuf disabled");
        return 0;
    }
    return vk_init_driver(driver_path);
}

int wlgpu_has_sc(void) { return g_sc.ready; }
int wlgpu_available(void) { return g_vk.ready; }
int wlgpu_has_ubwc(void) { return g_vk.ready && g_vk.has_ubwc; }
int wlgpu_has_sync_fd(void) { return g_vk.ready && g_vk.has_sync_fd; }
const char *wlgpu_last_error(void) { return g_vk_err; }

void wlgpu_set_wake_cb(void (*cb)(void)) {
    __atomic_store_n(&g_wake_cb, cb, __ATOMIC_RELEASE);
}

void wlgpu_wait_idle(void) {
    if (g_vk.ready && g_vk.queue && g_vk.queueWaitIdle) g_vk.queueWaitIdle(g_vk.queue);
}

void wlgpu_shutdown(void) {
    vk_shutdown_only();
    if (g_sc.and_lib) dlclose(g_sc.and_lib);
    memset(&g_sc, 0, sizeof(g_sc));
}

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier) {
    int mod_ok = (modifier == WLGPU_MOD_LINEAR) ||
                 (g_vk.has_ubwc && modifier == WLGPU_MOD_QCOM_COMPRESSED);
    if (!g_vk.ready || fd < 0 || w == 0 || h == 0 || stride < w * 4 || !mod_ok) {
        if (fd >= 0) close(fd);
        return NULL;
    }
    VkFormat vk_fmt;
    int opaque = 1;
    switch (drm_format) {
        case DRM_FORMAT_XRGB8888: vk_fmt = VK_FORMAT_B8G8R8A8_UNORM; opaque = 1; break;
        case DRM_FORMAT_ARGB8888: vk_fmt = VK_FORMAT_B8G8R8A8_UNORM; opaque = 0; break;
        case DRM_FORMAT_XBGR8888: vk_fmt = VK_FORMAT_R8G8B8A8_UNORM; opaque = 1; break;
        case DRM_FORMAT_ABGR8888: vk_fmt = VK_FORMAT_R8G8B8A8_UNORM; opaque = 0; break;
        default: close(fd); return NULL;
    }

    off_t fd_sz = lseek(fd, 0, SEEK_END);
    uint64_t need = (uint64_t)offset + (uint64_t)stride * (uint64_t)h;
    if (fd_sz > 0 && (uint64_t)fd_sz < need) { close(fd); return NULL; }

    VkSubresourceLayout lay = { .offset = offset, .rowPitch = stride };
    VkImageDrmFormatModifierExplicitCreateInfoEXT modci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT,
        .drmFormatModifier = modifier, .drmFormatModifierPlaneCount = 1, .pPlaneLayouts = &lay,
    };
    VkExternalMemoryImageCreateInfo emci = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, .pNext = &modci,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &emci,
        .imageType = VK_IMAGE_TYPE_2D, .format = vk_fmt,
        .extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT,
        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImage img = VK_NULL_HANDLE;
    VkResult r = g_vk.createImage(g_vk.dev, &ici, NULL, &img);
    if (r != VK_SUCCESS) {
        LOGW("dmabuf createImage=%d (%ux%u mod=0x%llx)", r, w, h, (unsigned long long)modifier);
        close(fd);
        return NULL;
    }

    VkMemoryRequirements mr;
    g_vk.getImageMemoryRequirements(g_vk.dev, img, &mr);
    if (fd_sz > 0 && (VkDeviceSize)fd_sz < mr.size) {
        LOGW("dmabuf too small (%lld < %llu)", (long long)fd_sz, (unsigned long long)mr.size);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        close(fd);
        return NULL;
    }
    VkMemoryFdPropertiesKHR fdp = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR };
    r = g_vk.getMemoryFdProps(g_vk.dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fdp);
    uint32_t mt = (r == VK_SUCCESS) ? find_mem_type(mr.memoryTypeBits & fdp.memoryTypeBits) : UINT32_MAX;
    if (mt == UINT32_MAX) {
        LOGW("dmabuf mem props failed r=%d mr=0x%x fd=0x%x", r, mr.memoryTypeBits, fdp.memoryTypeBits);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        close(fd);
        return NULL;
    }

    int dup_fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    VkDeviceSize alloc_sz = mr.size;
    if (fd_sz > 0 && (VkDeviceSize)fd_sz > alloc_sz) alloc_sz = (VkDeviceSize)fd_sz;
    VkMemoryDedicatedAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = img };
    VkImportMemoryFdInfoKHR imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR, .pNext = &dai,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, .fd = fd,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &imp,
        .allocationSize = alloc_sz, .memoryTypeIndex = mt,
    };
    VkDeviceMemory mem = VK_NULL_HANDLE;
    r = g_vk.allocateMemory(g_vk.dev, &mai, NULL, &mem);
    if (r != VK_SUCCESS) {
        LOGW("dmabuf allocateMemory=%d (sz=%llu)", r, (unsigned long long)alloc_sz);
        if (dup_fd >= 0) close(dup_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        close(fd); /* Vulkan only takes ownership on VK_SUCCESS */
        return NULL;
    }
    if (g_vk.bindImageMemory(g_vk.dev, img, mem, 0) != VK_SUCCESS) {
        if (dup_fd >= 0) close(dup_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        g_vk.freeMemory(g_vk.dev, mem, NULL);
        return NULL;
    }

    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    if (!b) {
        if (dup_fd >= 0) close(dup_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        g_vk.freeMemory(g_vk.dev, mem, NULL);
        return NULL;
    }
    if (modifier == WLGPU_MOD_QCOM_COMPRESSED && !g_vk.logged_ubwc) {
        g_vk.logged_ubwc = 1;
        LOGI("Imported first UBWC dmabuf (%ux%u fmt=0x%x stride=%u)", w, h, drm_format, stride);
    }
    b->w = w; b->h = h; b->opaque = opaque;
    b->linear_blit = (modifier == WLGPU_MOD_QCOM_COMPRESSED) ? g_vk.linear_blit_ubwc : g_vk.linear_blit_lin;
    b->dmabuf_fd = dup_fd; b->img = img; b->mem = mem;
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    if (!b) return;
    if (g_vk.ready) {
        if (b->img) g_vk.destroyImage(g_vk.dev, b->img, NULL);
        if (b->mem) g_vk.freeMemory(g_vk.dev, b->mem, NULL);
    }
    close_fd_p(&b->dmabuf_fd);
    free(b);
}

static void slot_free_ahb(struct gpu_slot *s) {
    if (g_vk.ready) {
        if (s->img) { g_vk.destroyImage(g_vk.dev, s->img, NULL); s->img = VK_NULL_HANDLE; }
        if (s->mem) { g_vk.freeMemory(g_vk.dev, s->mem, NULL); s->mem = VK_NULL_HANDLE; }
    }
    if (s->ahb) { AHardwareBuffer_release(s->ahb); s->ahb = NULL; }
    s->w = s->h = 0;
    s->is_shm = 0;
}

static void slot_free_all(struct gpu_slot *s) {
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    close_fd_p(&s->sf_rel_fd);
    slot_free_ahb(s);
    if (g_vk.ready) {
        if (s->cmd) g_vk.freeCommandBuffers(g_vk.dev, g_vk.pool, 1, &s->cmd);
        if (s->fence) g_vk.destroyFence(g_vk.dev, s->fence, NULL);
        if (s->wait_src && g_vk.destroySemaphore) g_vk.destroySemaphore(g_vk.dev, s->wait_src, NULL);
        if (s->wait_sf && g_vk.destroySemaphore) g_vk.destroySemaphore(g_vk.dev, s->wait_sf, NULL);
    }
    memset(s, 0, sizeof(*s));
    s->blit_done_fd = -1;
    s->sf_rel_fd = -1;
}

static int slot_ensure(struct gpu_slot *s, uint32_t w, uint32_t h) {
    if (!s->cmd) {
        VkCommandBufferAllocateInfo cbai = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = g_vk.pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
        };
        if (g_vk.allocateCommandBuffers(g_vk.dev, &cbai, &s->cmd) != VK_SUCCESS) return 0;
    }
    if (!s->fence) {
        VkExportFenceCreateInfo efci = {
            .sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO,
            .handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        VkFenceCreateInfo fci = {
            .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
            .pNext = g_vk.has_sync_fd ? &efci : NULL,
        };
        if (g_vk.createFence(g_vk.dev, &fci, NULL, &s->fence) != VK_SUCCESS) return 0;
    }
    if (g_vk.has_sync_fd && !s->wait_src) {
        VkSemaphoreCreateInfo sci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
        if (g_vk.createSemaphore(g_vk.dev, &sci, NULL, &s->wait_src) != VK_SUCCESS ||
            g_vk.createSemaphore(g_vk.dev, &sci, NULL, &s->wait_sf) != VK_SUCCESS) return 0;
    }
    if (s->ahb && !s->is_shm && s->w == w && s->h == h) return 1;
    slot_free_ahb(s);
    AHardwareBuffer_Desc desc = {
        .width = w, .height = h, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
    };
    if (AHardwareBuffer_allocate(&desc, &s->ahb) != 0 || !s->ahb) return 0;

    VkExternalMemoryImageCreateInfo emci = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
    };
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &emci,
        .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkAndroidHardwareBufferPropertiesANDROID ap = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
    };
    if (g_vk.createImage(g_vk.dev, &ici, NULL, &s->img) != VK_SUCCESS ||
        g_vk.getAhbProps(g_vk.dev, s->ahb, &ap) != VK_SUCCESS) {
        slot_free_ahb(s);
        return 0;
    }
    uint32_t mt = find_mem_type(ap.memoryTypeBits);
    if (mt == UINT32_MAX) { slot_free_ahb(s); return 0; }
    VkMemoryDedicatedAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = s->img };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .pNext = &dai, .buffer = s->ahb,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &imp,
        .allocationSize = ap.allocationSize, .memoryTypeIndex = mt,
    };
    if (g_vk.allocateMemory(g_vk.dev, &mai, NULL, &s->mem) != VK_SUCCESS ||
        g_vk.bindImageMemory(g_vk.dev, s->img, s->mem, 0) != VK_SUCCESS) {
        slot_free_ahb(s);
        return 0;
    }
    s->w = w; s->h = h; s->is_shm = 0;
    return 1;
}

static int slot_ensure_shm(struct gpu_slot *s, uint32_t w, uint32_t h) {
    if (s->ahb && s->is_shm && s->w == w && s->h == h) return 1;
    slot_free_ahb(s);
    AHardwareBuffer_Desc desc = {
        .width = w, .height = h, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                 AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY,
    };
    if (AHardwareBuffer_allocate(&desc, &s->ahb) != 0 || !s->ahb) return 0;
    s->w = w; s->h = h; s->is_shm = 1;
    return 1;
}

static void win_finish_free(struct wlgpu_win *gw) {
    pthread_cond_destroy(&gw->cond);
    pthread_mutex_destroy(&gw->lock);
    free(gw);
}

/* Invoked on a SurfaceFlinger binder thread when a transaction replacing prev_slot completes. */
static void on_tx_complete(void *ctx, ASurfaceTransactionStats *stats) {
    struct tx_ctx *tc = (struct tx_ctx *)ctx;
    struct wlgpu_win *gw = tc->gw;
    int do_wake = 0;
    pthread_mutex_lock(&gw->lock);
    if (!gw->destroyed && tc->prev_slot >= 0 && tc->prev_slot < GPU_SLOTS) {
        struct gpu_slot *ps = &gw->slots[tc->prev_slot];
        if (ps->use_seq == tc->slot_seq && ps->sf_busy) {
            if (!gw->detached && gw->sc == tc->sc && gw->sc_gen == tc->gen && stats) {
                int rfd = g_sc.statsGetPrevRelFence(stats, tc->sc);
                close_fd_p(&ps->sf_rel_fd);
                ps->sf_rel_fd = rfd;
            }
            ps->sf_busy = 0;
            if (gw->want_wake) {
                gw->want_wake = 0;
                do_wake = 1;
            }
            pthread_cond_signal(&gw->cond);
        }
    }
    int rem = --gw->refs;
    pthread_mutex_unlock(&gw->lock);
    free(tc);
    if (do_wake) {
        void (*cb)(void) = __atomic_load_n(&g_wake_cb, __ATOMIC_ACQUIRE);
        if (cb) cb();
    }
    if (rem == 0) win_finish_free(gw);
}

static int scan_free_slot_locked(const struct wlgpu_win *gw, int prefer_reuse, int allow_busy_blit) {
    int max_pass = allow_busy_blit ? 3 : 2;
    for (int pass = 0; pass < max_pass; pass++) {
        for (int k = 0; k < GPU_SLOTS; k++) {
            int idx = prefer_reuse ? k : ((gw->next_slot + k) % GPU_SLOTS);
            if (gw->slots[idx].sf_busy) continue;
            if (pass < 2 && !fd_is_ready(gw->slots[idx].blit_done_fd)) continue;
            if (pass == 0 && !fd_is_ready(gw->slots[idx].sf_rel_fd)) continue;
            return idx;
        }
    }
    return -1;
}

static int try_pick_slot(struct wlgpu_win *gw, int max_busy, int *out_sf_rel_fd) {
    pthread_mutex_lock(&gw->lock);
    int busy = 0;
    for (int i = 0; i < GPU_SLOTS; i++) {
        if (gw->slots[i].sf_busy) busy++;
    }
    if (max_busy > 0 && busy >= max_busy) {
        gw->want_wake = 1;
        pthread_mutex_unlock(&gw->lock);
        return -1;
    }
    int chosen = scan_free_slot_locked(gw, 0, 0);
    if (chosen < 0) {
        gw->want_wake = 1;
        pthread_mutex_unlock(&gw->lock);
        return -1;
    }
    *out_sf_rel_fd = gw->slots[chosen].sf_rel_fd;
    gw->slots[chosen].sf_rel_fd = -1;
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

static int pick_slot(struct wlgpu_win *gw, int prefer_reuse, int *out_sf_rel_fd) {
    pthread_mutex_lock(&gw->lock);
    int chosen = scan_free_slot_locked(gw, prefer_reuse, 1);
    if (chosen < 0) {
        /* Wait up to 40 ms (> 30 Hz VSync) so 50/60 Hz callbacks aren't invalidated by premature slot stealing. */
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        ts.tv_nsec += 40000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
        while (chosen < 0) {
            int rc = pthread_cond_timedwait(&gw->cond, &gw->lock, &ts);
            chosen = scan_free_slot_locked(gw, prefer_reuse, 1);
            if (rc != 0) break;
        }
    }
    if (chosen < 0) {
        /* Fallback so a stalled/unlatched SurfaceFlinger callback can never deadlock the server */
        chosen = gw->next_slot;
        if (chosen == gw->cur_slot) chosen = (chosen + 1) % GPU_SLOTS;
    }
    *out_sf_rel_fd = gw->slots[chosen].sf_rel_fd;
    gw->slots[chosen].sf_rel_fd = -1;
    gw->slots[chosen].sf_busy = 1;
    gw->slots[chosen].use_seq++;
    gw->next_slot = (chosen + 1) % GPU_SLOTS;
    gw->want_wake = 0;
    pthread_mutex_unlock(&gw->lock);
    return chosen;
}

static struct wlgpu_win *win_alloc(void) {
    struct wlgpu_win *gw = calloc(1, sizeof(*gw));
    if (!gw) return NULL;
    gw->refs = 1;
    gw->cur_slot = -1;
    gw->last_slot = -1;
    pthread_mutex_init(&gw->lock, NULL);
    pthread_condattr_t ca;
    pthread_condattr_init(&ca);
    pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
    pthread_cond_init(&gw->cond, &ca);
    pthread_condattr_destroy(&ca);
    for (int i = 0; i < GPU_SLOTS; i++) {
        gw->slots[i].blit_done_fd = -1;
        gw->slots[i].sf_rel_fd = -1;
    }
    return gw;
}

static int import_temp_sync_sem(VkSemaphore sem, int fd) {
    VkImportSemaphoreFdInfoKHR isf = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR,
        .semaphore = sem,
        .flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT,
        .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
        .fd = fd,
    };
    return g_vk.importSemaphoreFd(g_vk.dev, &isf) == VK_SUCCESS;
}

static int ensure_sc(struct wlgpu_win *gw, ANativeWindow *nw, const char *name) {
    if (gw->parent_nw == nw && gw->sc) return 1;
    wlgpu_win_detach(gw);
    ASurfaceControl *nsc = g_sc.createFromWindow(nw, name);
    if (!nsc) return 0;
    pthread_mutex_lock(&gw->lock);
    gw->sc = nsc;
    gw->parent_nw = nw;
    gw->detached = 0;
    gw->want_wake = 0;
    gw->applied_hz = 0.0f;
    gw->cur_slot = -1;
    pthread_mutex_unlock(&gw->lock);
    return 1;
}

static void apply_sc_geometry(ASurfaceTransaction *tx, ASurfaceControl *sc,
                              const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh) {
    /* Prefer API 31+ split APIs: deprecated setGeometry ignores destination left/top on modern SurfaceFlinger. */
    if (g_sc.txSetPosition && g_sc.txSetScale && g_sc.txSetCrop) {
        int32_t sw = sr->right - sr->left;
        int32_t sh = sr->bottom - sr->top;
        float xs = sw > 0 ? (float)dw / (float)sw : 1.0f;
        float ys = sh > 0 ? (float)dh / (float)sh : 1.0f;
        int32_t px = dx - (sr->left > 0 ? (int32_t)((float)sr->left * xs + 0.5f) : 0);
        int32_t py = dy - (sr->top > 0 ? (int32_t)((float)sr->top * ys + 0.5f) : 0);
        g_sc.txSetCrop(tx, sc, sr);
        g_sc.txSetScale(tx, sc, xs, ys);
        g_sc.txSetPosition(tx, sc, px, py);
        if (g_sc.txSetBufferTransform) g_sc.txSetBufferTransform(tx, sc, 0);
    } else {
        ARect dr = { dx, dy, dx + dw, dy + dh };
        g_sc.txSetGeometry(tx, sc, sr, &dr, 0);
    }
}

static void commit_sc_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque,
                           const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz) {
    if (dw < 1) dw = 1;
    if (dh < 1) dh = 1;
    ASurfaceTransaction *tx = g_sc.txCreate();
    g_sc.txSetBuffer(tx, gw->sc, gw->slots[slot_idx].ahb, acq_fd); /* ASurfaceTransaction owns acq_fd */
    g_sc.txSetTransparency(tx, gw->sc, opaque ? 2 : 1);
    apply_sc_geometry(tx, gw->sc, sr, dx, dy, dw, dh);
    g_sc.txSetZOrder(tx, gw->sc, z_order);
    g_sc.txSetVisibility(tx, gw->sc, 1);
    if (target_hz > 0.0f && gw->applied_hz != target_hz) {
        if (g_sc.txSetFrameRateStrategy) {
            g_sc.txSetFrameRateStrategy(tx, gw->sc, target_hz, 0, 0);
        } else if (g_sc.txSetFrameRate) {
            g_sc.txSetFrameRate(tx, gw->sc, target_hz, 0);
        }
        gw->applied_hz = target_hz;
    }

    int prev = gw->cur_slot;
    gw->cur_slot = slot_idx;
    gw->last_slot = slot_idx;
    gw->last_sr = *sr;
    gw->last_opaque = opaque;
    gw->visible = 1;
    gw->last_dx = dx; gw->last_dy = dy; gw->last_dw = dw; gw->last_dh = dh; gw->last_z = z_order;
    if (prev >= 0 && prev != slot_idx) {
        struct tx_ctx *tc = malloc(sizeof(*tc));
        if (tc) {
            pthread_mutex_lock(&gw->lock);
            gw->refs++;
            tc->gw = gw;
            tc->sc = gw->sc;
            tc->gen = gw->sc_gen;
            tc->slot_seq = gw->slots[prev].use_seq;
            tc->prev_slot = prev;
            pthread_mutex_unlock(&gw->lock);
            g_sc.txSetOnComplete(tx, tc, on_tx_complete);
        } else {
            pthread_mutex_lock(&gw->lock);
            gw->slots[prev].sf_busy = 0;
            pthread_mutex_unlock(&gw->lock);
        }
    }
    g_sc.txApply(tx);
    g_sc.txDelete(tx);
}

static int wlgpu_present_rect_impl(struct wlgpu_win **winp, ANativeWindow *nw,
                                   int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                                   int32_t z_order, float target_hz,
                                   int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                                   struct wlgpu_buf *b, int nonblock, int max_busy,
                                   int *out_done_fd) {
    if (out_done_fd) *out_done_fd = -1;
    if (!g_vk.ready || !g_sc.ready || !winp || !nw || !b || dw <= 0 || dh <= 0) return 0;
    if (!*winp) {
        *winp = win_alloc();
        if (!*winp) return 0;
    }
    struct wlgpu_win *gw = *winp;
    if (!ensure_sc(gw, nw, "oronix-wl-gpu")) return 0;

    int sf_rel_fd = -1;
    int slot_idx = nonblock ? try_pick_slot(gw, max_busy, &sf_rel_fd) : pick_slot(gw, 0, &sf_rel_fd);
    if (slot_idx < 0) return WLGPU_PRESENT_BUSY;
    struct gpu_slot *s = &gw->slots[slot_idx];
    /* Ensure this slot's previous command buffer / AHB blit finished before recording again */
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    int32_t csx = 0, csy = 0, crx = (int32_t)b->w, cry = (int32_t)b->h;
    if (sw > 0 && sh > 0) {
        int32_t x0 = sx < 0 ? 0 : sx;
        int32_t y0 = sy < 0 ? 0 : sy;
        if (x0 < (int32_t)b->w && y0 < (int32_t)b->h) {
            int32_t rx = (sw > (int32_t)b->w - x0) ? (int32_t)b->w : (x0 + sw);
            int32_t ry = (sh > (int32_t)b->h - y0) ? (int32_t)b->h : (y0 + sh);
            csx = x0; csy = y0; crx = rx; cry = ry;
        }
    }
    uint32_t csw = (uint32_t)(crx - csx);
    uint32_t csh = (uint32_t)(cry - csy);
    uint32_t tw = (csw > (uint32_t)dw) ? (uint32_t)dw : csw;
    uint32_t th = (csh > (uint32_t)dh) ? (uint32_t)dh : csh;
    if (!slot_ensure(s, tw, th)) {
        close_fd_p(&sf_rel_fd);
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
        return 0;
    }

    VkSemaphore waits[2];
    VkPipelineStageFlags stages[2];
    uint32_t nwaits = 0;

    if (sf_rel_fd >= 0) {
        if (g_vk.has_sync_fd && import_temp_sync_sem(s->wait_sf, sf_rel_fd)) {
            waits[nwaits] = s->wait_sf;
            stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
            sf_rel_fd = -1; /* Vulkan took ownership */
        } else {
            wait_sync_fd(sf_rel_fd, 50);
            close_fd_p(&sf_rel_fd);
        }
    }

    int src_waited_gpu = 0;
    if (b->dmabuf_fd >= 0 && g_vk.has_sync_fd) {
        struct dma_buf_export_sync_file esf = { .flags = DMA_BUF_SYNC_READ, .fd = -1 };
        if (ioctl(b->dmabuf_fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &esf) == 0) {
            if (esf.fd < 0) {
                src_waited_gpu = 1;
            } else if (import_temp_sync_sem(s->wait_src, esf.fd)) {
                waits[nwaits] = s->wait_src;
                stages[nwaits++] = VK_PIPELINE_STAGE_TRANSFER_BIT;
                src_waited_gpu = 1;
            } else {
                close(esf.fd);
            }
        }
    }
    if (b->dmabuf_fd >= 0 && !src_waited_gpu) {
        wait_sync_fd(b->dmabuf_fd, 50);
    }

    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (g_vk.beginCommandBuffer(s->cmd, &bi) != VK_SUCCESS) {
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
        return 0;
    }
    VkImageMemoryBarrier bars[2] = {
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL, .dstQueueFamilyIndex = 0,
          .image = b->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
        { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
          .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
          .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
          .image = s->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } },
    };
    g_vk.cmdPipelineBarrier(s->cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 2, bars);
    VkImageBlit bl = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { { csx, csy, 0 }, { crx, cry, 1 } },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { { 0, 0, 0 }, { (int32_t)tw, (int32_t)th, 1 } },
    };
    VkFilter filter = ((tw != csw || th != csh) && b->linear_blit)
                      ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    g_vk.cmdBlitImage(s->cmd, b->img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      s->img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, filter);
    VkImageMemoryBarrier done = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = 0, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL,
        .image = s->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    g_vk.cmdPipelineBarrier(s->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &done);
    g_vk.endCommandBuffer(s->cmd);

    g_vk.resetFences(g_vk.dev, 1, &s->fence);
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = nwaits,
        .pWaitSemaphores = nwaits ? waits : NULL,
        .pWaitDstStageMask = nwaits ? stages : NULL,
        .commandBufferCount = 1,
        .pCommandBuffers = &s->cmd,
    };
    if (g_vk.queueSubmit(g_vk.queue, 1, &si, s->fence) != VK_SUCCESS) {
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
        return 0;
    }

    int acq_fd = -1;
    if (g_vk.has_sync_fd) {
        VkFenceGetFdInfoKHR fgfi = {
            .sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR,
            .fence = s->fence,
            .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        if (g_vk.getFenceFd(g_vk.dev, &fgfi, &acq_fd) != VK_SUCCESS) {
            g_vk.waitForFences(g_vk.dev, 1, &s->fence, VK_TRUE, 200000000ULL);
            acq_fd = -1;
        } else if (acq_fd >= 0) {
            int d_slot = fcntl(acq_fd, F_DUPFD_CLOEXEC, 0);
            int d_rel = out_done_fd ? fcntl(acq_fd, F_DUPFD_CLOEXEC, 0) : -1;
            if (d_slot >= 0 && (!out_done_fd || d_rel >= 0)) {
                s->blit_done_fd = d_slot;
                if (out_done_fd) *out_done_fd = d_rel;
            } else {
                close_fd_p(&d_slot);
                close_fd_p(&d_rel);
                wait_sync_fd(acq_fd, 200);
                close_fd_p(&acq_fd);
            }
        }
    } else {
        g_vk.waitForFences(g_vk.dev, 1, &s->fence, VK_TRUE, 200000000ULL);
    }

    ARect sr = { 0, 0, (int32_t)tw, (int32_t)th };
    commit_sc_slot(gw, slot_idx, acq_fd, b->opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    return 1;
}

int wlgpu_present_rect(struct wlgpu_win **winp, ANativeWindow *nw,
                       int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t z_order, float target_hz,
                       int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                       struct wlgpu_buf *b, int *out_done_fd) {
    return wlgpu_present_rect_impl(winp, nw, dx, dy, dw, dh, z_order, target_hz,
                                   sx, sy, sw, sh, b, 0, 0, out_done_fd);
}

int wlgpu_present_rect_try(struct wlgpu_win **winp, ANativeWindow *nw,
                           int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                           int32_t z_order, float target_hz,
                           int32_t sx, int32_t sy, int32_t sw, int32_t sh,
                           struct wlgpu_buf *b, int max_busy, int *out_done_fd) {
    return wlgpu_present_rect_impl(winp, nw, dx, dy, dw, dh, z_order, target_hz,
                                   sx, sy, sw, sh, b, 1, max_busy, out_done_fd);
}

int wlgpu_present_shm(struct wlgpu_win **winp, ANativeWindow *nw,
                      int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                      int32_t z_order, float target_hz, int opaque,
                      const uint8_t *src_base, uint32_t src_stride,
                      uint32_t bw, uint32_t bh,
                      int32_t sx, int32_t sy, int32_t sw, int32_t sh) {
    if (!g_sc.ready || !winp || !nw || !src_base || bw == 0 || bh == 0 || dw <= 0 || dh <= 0) return 0;
    int32_t cx = 0, cy = 0, rw = (int32_t)bw, rh = (int32_t)bh;
    if (sw > 0 && sh > 0 && sx < (int32_t)bw && sy < (int32_t)bh) {
        cx = sx > 0 ? sx : 0;
        cy = sy > 0 ? sy : 0;
        rw = (sx + sw < (int32_t)bw ? sx + sw : (int32_t)bw) - cx;
        rh = (sy + sh < (int32_t)bh ? sy + sh : (int32_t)bh) - cy;
        if (rw <= 0 || rh <= 0) { cx = cy = 0; rw = (int32_t)bw; rh = (int32_t)bh; }
    }
    if (!*winp) {
        *winp = win_alloc();
        if (!*winp) return 0;
    }
    struct wlgpu_win *gw = *winp;
    if (!ensure_sc(gw, nw, "oronix-wl-sub")) return 0;

    int sf_rel_fd = -1;
    int slot_idx = pick_slot(gw, 1, &sf_rel_fd);
    struct gpu_slot *s = &gw->slots[slot_idx];
    if (s->blit_done_fd >= 0) {
        wait_sync_fd(s->blit_done_fd, 200);
        close_fd_p(&s->blit_done_fd);
    }
    if (sf_rel_fd >= 0) {
        wait_sync_fd(sf_rel_fd, 50);
        close_fd_p(&sf_rel_fd);
    }
    if (gw->last_slot == slot_idx) gw->last_slot = -1;
    if (!slot_ensure_shm(s, (uint32_t)rw, (uint32_t)rh)) {
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
        return 0;
    }
    void *bits = NULL;
    if (AHardwareBuffer_lock(s->ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &bits) != 0 || !bits) {
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_mutex_unlock(&gw->lock);
        return 0;
    }
    AHardwareBuffer_Desc ad;
    AHardwareBuffer_describe(s->ahb, &ad);
    uint32_t cw = (uint32_t)rw < ad.width ? (uint32_t)rw : ad.width;
    uint32_t ch = (uint32_t)rh < ad.height ? (uint32_t)rh : ad.height;
    const uint8_t *sp = src_base + (size_t)cy * src_stride + (size_t)cx * 4;
    uint32_t *dp = (uint32_t *)bits;
    int copied = wl_shm_copy_bgra(dp, ad.stride, sp, src_stride, cw, ch, opaque);
    AHardwareBuffer_unlock(s->ahb, NULL);
    if (!copied) {
        pthread_mutex_lock(&gw->lock);
        s->sf_busy = 0;
        pthread_cond_signal(&gw->cond);
        pthread_mutex_unlock(&gw->lock);
        return -1;
    }
    ARect sr = { 0, 0, rw, rh };
    commit_sc_slot(gw, slot_idx, -1, opaque, &sr, dx, dy, dw, dh, z_order, target_hz);
    return 1;
}

void wlgpu_win_set_rect(struct wlgpu_win *gw, ANativeWindow *nw,
                        int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                        int32_t z_order, int visible) {
    if (!gw || !g_sc.ready) return;
    if (!visible || !nw || dw <= 0 || dh <= 0) {
        if (gw->sc && gw->visible) {
            ASurfaceTransaction *tx = g_sc.txCreate();
            g_sc.txSetVisibility(tx, gw->sc, 0);
            g_sc.txApply(tx);
            g_sc.txDelete(tx);
            gw->visible = 0;
        }
        return;
    }
    if (gw->parent_nw != nw || !gw->sc) {
        if (gw->last_slot < 0 || !gw->slots[gw->last_slot].ahb) return;
        if (!ensure_sc(gw, nw, "oronix-wl-sub")) return;
        int ls = gw->last_slot;
        int acq = gw->slots[ls].blit_done_fd >= 0 ? fcntl(gw->slots[ls].blit_done_fd, F_DUPFD_CLOEXEC, 0) : -1;
        pthread_mutex_lock(&gw->lock);
        gw->slots[ls].sf_busy = 1;
        gw->slots[ls].use_seq++;
        pthread_mutex_unlock(&gw->lock);
        ARect sr = gw->last_sr;
        commit_sc_slot(gw, ls, acq, gw->last_opaque, &sr, dx, dy, dw, dh, z_order, 0.0f);
        return;
    }
    if (gw->visible && gw->last_dx == dx && gw->last_dy == dy &&
        gw->last_dw == dw && gw->last_dh == dh && gw->last_z == z_order) return;
    ASurfaceTransaction *tx = g_sc.txCreate();
    apply_sc_geometry(tx, gw->sc, &gw->last_sr, dx, dy, dw, dh);
    g_sc.txSetZOrder(tx, gw->sc, z_order);
    g_sc.txSetVisibility(tx, gw->sc, 1);
    g_sc.txApply(tx);
    g_sc.txDelete(tx);
    gw->visible = 1;
    gw->last_dx = dx; gw->last_dy = dy; gw->last_dw = dw; gw->last_dh = dh; gw->last_z = z_order;
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    if (!gw) return;
    pthread_mutex_lock(&gw->lock);
    ASurfaceControl *sc = gw->sc;
    gw->sc = NULL;
    gw->parent_nw = NULL;
    gw->detached = 1;
    gw->want_wake = 0;
    gw->sc_gen++;
    gw->cur_slot = -1;
    gw->visible = 0;
    gw->applied_hz = 0.0f;
    for (int i = 0; i < GPU_SLOTS; i++) {
        gw->slots[i].sf_busy = 0;
        gw->slots[i].use_seq++;
        close_fd_p(&gw->slots[i].sf_rel_fd);
    }
    pthread_cond_broadcast(&gw->cond);
    pthread_mutex_unlock(&gw->lock);

    if (sc && g_sc.txCreate) {
        ASurfaceTransaction *tx = g_sc.txCreate();
        g_sc.txReparent(tx, sc, NULL);
        g_sc.txApply(tx);
        g_sc.txDelete(tx);
        g_sc.release(sc);
    }
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    *winp = NULL;
    wlgpu_win_detach(gw);
    pthread_mutex_lock(&gw->lock);
    gw->destroyed = 1;
    pthread_mutex_unlock(&gw->lock);
    gw->last_slot = -1;
    for (int i = 0; i < GPU_SLOTS; i++) slot_free_all(&gw->slots[i]);
    pthread_mutex_lock(&gw->lock);
    int rem = --gw->refs;
    pthread_mutex_unlock(&gw->lock);
    if (rem == 0) win_finish_free(gw);
}
