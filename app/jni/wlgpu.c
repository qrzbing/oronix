/*
 * Host-side Turnip Vulkan + ASurfaceControl presenter for zwp_linux_dmabuf_v1.
 * Loads libvulkan_freedreno.so directly via Android's HMI Vulkan HAL symbol (zero
 * libadrenotools hooks), imports guest dma-buf fds, blits to a 3-buffered linear
 * AHardwareBuffer on the GPU, and submits to SurfaceFlinger via ASurfaceControl.
 *
 * shortcut: supports single-plane LINEAR (0) DRM_FORMAT_{X,A}{RGB,BGR}8888, waits on
 * a per-blit VkFence before returning (so wl_buffer.release is immediately safe), and
 * requests CPU_READ_OFTEN on AHardwareBuffer so Qualcomm gralloc and stubbed-gralloc
 * Turnip both agree on LINEAR layout without private gralloc perform() calls.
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
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ArchDroidWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ArchDroidWL", __VA_ARGS__)

#define DRM_FORMAT_XRGB8888 0x34325258U
#define DRM_FORMAT_ARGB8888 0x34325241U
#define DRM_FORMAT_XBGR8888 0x34324258U
#define DRM_FORMAT_ABGR8888 0x34324241U
#define DRM_FORMAT_MOD_LINEAR 0ULL

#define GPU_SLOTS 3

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
static struct {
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
} g_sc;

static struct {
    int ready;
    void *hw_lib;
    void *vk_lib;
    void *and_lib;
    struct hwvulkan_device_t *hdev;
    VkInstance inst;
    VkPhysicalDevice pd;
    VkPhysicalDeviceMemoryProperties mp;
    VkDevice dev;
    VkQueue queue;
    VkCommandPool pool;
    VkCommandBuffer cmd;
    VkFence fence;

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
} g_vk;

struct wlgpu_buf {
    uint32_t w, h;
    int opaque;
    int poll_fd;
    VkImage img;
    VkDeviceMemory mem;
};

struct gpu_slot {
    AHardwareBuffer *ahb;
    VkImage img;
    VkDeviceMemory mem;
    uint32_t w, h;
};

struct wlgpu_win {
    ASurfaceControl *sc;
    ANativeWindow *parent_nw;
    struct gpu_slot slots[GPU_SLOTS];
    int next_slot;
};

static uint32_t find_mem_type(uint32_t bits) {
    for (uint32_t i = 0; i < g_vk.mp.memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static int load_sc_syms(void) {
    g_vk.and_lib = dlopen("libandroid.so", RTLD_NOW);
    if (!g_vk.and_lib) return 0;
#define SC_SYM(field, name) do { \
    *(void **)(&g_sc.field) = dlsym(g_vk.and_lib, name); \
    if (!g_sc.field) return 0; \
} while (0)
    SC_SYM(createFromWindow,  "ASurfaceControl_createFromWindow");
    SC_SYM(release,           "ASurfaceControl_release");
    SC_SYM(txCreate,          "ASurfaceTransaction_create");
    SC_SYM(txDelete,          "ASurfaceTransaction_delete");
    SC_SYM(txApply,           "ASurfaceTransaction_apply");
    SC_SYM(txReparent,        "ASurfaceTransaction_reparent");
    SC_SYM(txSetVisibility,   "ASurfaceTransaction_setVisibility");
    SC_SYM(txSetZOrder,       "ASurfaceTransaction_setZOrder");
    SC_SYM(txSetBuffer,       "ASurfaceTransaction_setBuffer");
    SC_SYM(txSetTransparency, "ASurfaceTransaction_setBufferTransparency");
    SC_SYM(txSetGeometry,     "ASurfaceTransaction_setGeometry");
#undef SC_SYM
    return 1;
}

int wlgpu_init(void) {
    if (g_vk.ready) return 1;
    if (!load_sc_syms()) {
        LOGI("ASurfaceControl unavailable (API < 29); dmabuf disabled");
        wlgpu_shutdown();
        return 0;
    }
    /* Preload bundled libhardware.so stub so libvulkan_freedreno.so resolves hw_get_module in app namespace */
    g_vk.hw_lib = dlopen("libhardware.so", RTLD_NOW | RTLD_LOCAL);
    g_vk.vk_lib = dlopen("libvulkan_freedreno.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_vk.vk_lib) {
        LOGI("libvulkan_freedreno.so not loaded (%s); dmabuf disabled", dlerror());
        wlgpu_shutdown();
        return 0;
    }

    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk.vk_lib, "vk_icdGetInstanceProcAddr");
    PFN_vkCreateInstance ci = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
    if (!gipa) {
        struct hw_module_t *hmi = (struct hw_module_t *)dlsym(g_vk.vk_lib, "HMI");
        if (!hmi || !hmi->methods || !hmi->methods->open ||
            hmi->methods->open(hmi, "vk0", (struct hw_device_t **)&g_vk.hdev) != 0 || !g_vk.hdev) {
            LOGW("Failed to open Turnip HAL HMI");
            wlgpu_shutdown();
            return 0;
        }
        gipa = g_vk.hdev->GetInstanceProcAddr;
        ci = g_vk.hdev->CreateInstance;
    }

    VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1 };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
    if (!ci || ci(&ici, NULL, &g_vk.inst) != VK_SUCCESS) {
        LOGW("Turnip vkCreateInstance failed");
        wlgpu_shutdown();
        return 0;
    }

    g_vk.destroyInstance = (PFN_vkDestroyInstance)gipa(g_vk.inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices epd = (PFN_vkEnumeratePhysicalDevices)gipa(g_vk.inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties gpdp = (PFN_vkGetPhysicalDeviceProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties gpdmp = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkCreateDevice cd = (PFN_vkCreateDevice)gipa(g_vk.inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)gipa(g_vk.inst, "vkGetDeviceProcAddr");

    uint32_t nd = 0;
    if (!epd || epd(g_vk.inst, &nd, NULL) != VK_SUCCESS || nd == 0) {
        LOGW("Turnip found no physical devices");
        wlgpu_shutdown();
        return 0;
    }
    uint32_t one = 1;
    epd(g_vk.inst, &one, &g_vk.pd);
    gpdmp(g_vk.pd, &g_vk.mp);

    const char *exts[] = {
        "VK_KHR_external_memory_fd",
        "VK_EXT_external_memory_dma_buf",
        "VK_EXT_image_drm_format_modifier",
        "VK_ANDROID_external_memory_android_hardware_buffer",
    };
    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0, .queueCount = 1, .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = (uint32_t)(sizeof(exts) / sizeof(exts[0])),
        .ppEnabledExtensionNames = exts,
    };
    VkResult r = cd(g_vk.pd, &dci, NULL, &g_vk.dev);
    if (r != VK_SUCCESS) {
        LOGW("Turnip vkCreateDevice failed: %d", r);
        wlgpu_shutdown();
        return 0;
    }

#define GD(field, name) do { \
    g_vk.field = (PFN_##name)gdpa(g_vk.dev, #name); \
    if (!g_vk.field) { LOGW("Missing %s", #name); wlgpu_shutdown(); return 0; } \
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

    g_vk.getDeviceQueue(g_vk.dev, 0, 0, &g_vk.queue);
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
    };
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    if (g_vk.createCommandPool(g_vk.dev, &cpci, NULL, &g_vk.pool) != VK_SUCCESS ||
        g_vk.createFence(g_vk.dev, &fci, NULL, &g_vk.fence) != VK_SUCCESS) {
        wlgpu_shutdown();
        return 0;
    }
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = g_vk.pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
    };
    if (g_vk.allocateCommandBuffers(g_vk.dev, &cbai, &g_vk.cmd) != VK_SUCCESS) {
        wlgpu_shutdown();
        return 0;
    }

    VkPhysicalDeviceProperties props;
    gpdp(g_vk.pd, &props);
    LOGI("GPU presenter ready: %s (Vulkan %u.%u.%u)", props.deviceName,
         VK_API_VERSION_MAJOR(props.apiVersion),
         VK_API_VERSION_MINOR(props.apiVersion),
         VK_API_VERSION_PATCH(props.apiVersion));
    g_vk.ready = 1;
    return 1;
}

int wlgpu_available(void) { return g_vk.ready; }

void wlgpu_shutdown(void) {
    if (g_vk.dev) {
        if (g_vk.queue && g_vk.queueWaitIdle) g_vk.queueWaitIdle(g_vk.queue);
        if (g_vk.fence && g_vk.destroyFence) g_vk.destroyFence(g_vk.dev, g_vk.fence, NULL);
        if (g_vk.pool && g_vk.destroyCommandPool) g_vk.destroyCommandPool(g_vk.dev, g_vk.pool, NULL);
        if (g_vk.destroyDevice) g_vk.destroyDevice(g_vk.dev, NULL);
    }
    if (g_vk.inst && g_vk.destroyInstance) g_vk.destroyInstance(g_vk.inst, NULL);
    if (g_vk.hdev && g_vk.hdev->common.close) g_vk.hdev->common.close(&g_vk.hdev->common);
    if (g_vk.vk_lib) dlclose(g_vk.vk_lib);
    if (g_vk.hw_lib) dlclose(g_vk.hw_lib);
    if (g_vk.and_lib) dlclose(g_vk.and_lib);
    memset(&g_vk, 0, sizeof(g_vk));
    memset(&g_sc, 0, sizeof(g_sc));
}

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier) {
    if (!g_vk.ready || fd < 0 || w == 0 || h == 0 || stride < w * 4 || modifier != DRM_FORMAT_MOD_LINEAR) {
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
    if (r != VK_SUCCESS) { LOGW("dmabuf createImage=%d", r); close(fd); return NULL; }

    VkMemoryRequirements mr;
    g_vk.getImageMemoryRequirements(g_vk.dev, img, &mr);
    VkMemoryFdPropertiesKHR fdp = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR };
    r = g_vk.getMemoryFdProps(g_vk.dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fdp);
    uint32_t mt = (r == VK_SUCCESS) ? find_mem_type(mr.memoryTypeBits & fdp.memoryTypeBits) : UINT32_MAX;
    if (mt == UINT32_MAX) {
        LOGW("dmabuf mem props failed r=%d mr=0x%x fd=0x%x", r, mr.memoryTypeBits, fdp.memoryTypeBits);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        close(fd);
        return NULL;
    }

    int poll_fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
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
        if (poll_fd >= 0) close(poll_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        close(fd); /* Vulkan only takes ownership on VK_SUCCESS */
        return NULL;
    }
    if (g_vk.bindImageMemory(g_vk.dev, img, mem, 0) != VK_SUCCESS) {
        if (poll_fd >= 0) close(poll_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        g_vk.freeMemory(g_vk.dev, mem, NULL);
        return NULL;
    }

    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    if (!b) {
        if (poll_fd >= 0) close(poll_fd);
        g_vk.destroyImage(g_vk.dev, img, NULL);
        g_vk.freeMemory(g_vk.dev, mem, NULL);
        return NULL;
    }
    b->w = w; b->h = h; b->opaque = opaque; b->poll_fd = poll_fd; b->img = img; b->mem = mem;
    return b;
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    if (!b) return;
    if (g_vk.ready) {
        if (b->img) g_vk.destroyImage(g_vk.dev, b->img, NULL);
        if (b->mem) g_vk.freeMemory(g_vk.dev, b->mem, NULL);
    }
    if (b->poll_fd >= 0) close(b->poll_fd);
    free(b);
}

static void slot_free(struct gpu_slot *s) {
    if (g_vk.ready) {
        if (s->img) g_vk.destroyImage(g_vk.dev, s->img, NULL);
        if (s->mem) g_vk.freeMemory(g_vk.dev, s->mem, NULL);
    }
    if (s->ahb) AHardwareBuffer_release(s->ahb);
    memset(s, 0, sizeof(*s));
}

static int slot_ensure(struct gpu_slot *s, uint32_t w, uint32_t h) {
    if (s->ahb && s->w == w && s->h == h) return 1;
    slot_free(s);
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
        slot_free(s);
        return 0;
    }
    uint32_t mt = find_mem_type(ap.memoryTypeBits);
    if (mt == UINT32_MAX) { slot_free(s); return 0; }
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
        slot_free(s);
        return 0;
    }
    s->w = w; s->h = h;
    return 1;
}

int wlgpu_present(struct wlgpu_win **winp, ANativeWindow *nw,
                  int32_t phys_w, int32_t phys_h, struct wlgpu_buf *b) {
    if (!g_vk.ready || !winp || !nw || !b || phys_w <= 0 || phys_h <= 0) return 0;
    if (!*winp) {
        *winp = calloc(1, sizeof(**winp));
        if (!*winp) return 0;
    }
    struct wlgpu_win *gw = *winp;
    if (gw->parent_nw != nw || !gw->sc) {
        wlgpu_win_detach(gw);
        gw->sc = g_sc.createFromWindow(nw, "archdroid-wl-gpu");
        if (!gw->sc) return 0;
        gw->parent_nw = nw;
    }

    struct gpu_slot *s = &gw->slots[gw->next_slot];
    gw->next_slot = (gw->next_slot + 1) % GPU_SLOTS;
    if (!slot_ensure(s, b->w, b->h)) return 0;

    /* Wait for any pending guest implicit write fence on the dma-buf before blitting */
    if (b->poll_fd >= 0) {
        struct pollfd pfd = { .fd = b->poll_fd, .events = POLLIN };
        (void)poll(&pfd, 1, 50);
    }

    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (g_vk.beginCommandBuffer(g_vk.cmd, &bi) != VK_SUCCESS) return 0;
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
    g_vk.cmdPipelineBarrier(g_vk.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 2, bars);
    VkImageBlit bl = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { { 0, 0, 0 }, { (int32_t)b->w, (int32_t)b->h, 1 } },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { { 0, 0, 0 }, { (int32_t)b->w, (int32_t)b->h, 1 } },
    };
    g_vk.cmdBlitImage(g_vk.cmd, b->img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      s->img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, VK_FILTER_NEAREST);
    VkImageMemoryBarrier done = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = 0, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL,
        .image = s->img, .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    g_vk.cmdPipelineBarrier(g_vk.cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &done);
    g_vk.endCommandBuffer(g_vk.cmd);

    g_vk.resetFences(g_vk.dev, 1, &g_vk.fence);
    VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &g_vk.cmd };
    if (g_vk.queueSubmit(g_vk.queue, 1, &si, g_vk.fence) != VK_SUCCESS) return 0;
    g_vk.waitForFences(g_vk.dev, 1, &g_vk.fence, VK_TRUE, 200000000ULL);

    ASurfaceTransaction *tx = g_sc.txCreate();
    ARect sr = { 0, 0, (int32_t)b->w, (int32_t)b->h };
    ARect dr = { 0, 0, phys_w, phys_h };
    g_sc.txSetBuffer(tx, gw->sc, s->ahb, -1);
    g_sc.txSetTransparency(tx, gw->sc, b->opaque ? 2 : 1);
    g_sc.txSetGeometry(tx, gw->sc, &sr, &dr, 0);
    g_sc.txSetZOrder(tx, gw->sc, 1);
    g_sc.txSetVisibility(tx, gw->sc, 1);
    g_sc.txApply(tx);
    g_sc.txDelete(tx);
    return 1;
}

void wlgpu_win_detach(struct wlgpu_win *gw) {
    if (!gw) return;
    if (gw->sc && g_sc.txCreate) {
        ASurfaceTransaction *tx = g_sc.txCreate();
        g_sc.txReparent(tx, gw->sc, NULL);
        g_sc.txApply(tx);
        g_sc.txDelete(tx);
        g_sc.release(gw->sc);
    }
    gw->sc = NULL;
    gw->parent_nw = NULL;
}

void wlgpu_win_destroy(struct wlgpu_win **winp) {
    if (!winp || !*winp) return;
    struct wlgpu_win *gw = *winp;
    wlgpu_win_detach(gw);
    for (int i = 0; i < GPU_SLOTS; i++) slot_free(&gw->slots[i]);
    free(gw);
    *winp = NULL;
}
