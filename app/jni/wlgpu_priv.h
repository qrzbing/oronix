/*
 * Host-side Turnip Vulkan + ASurfaceControl presenter internal definitions.
 */
#ifndef ORONIX_WLGPU_PRIV_H
#define ORONIX_WLGPU_PRIV_H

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

struct wlgpu_sc_api {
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
};

struct wlgpu_vk_state {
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
};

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
    int refs;                 /* atomic general lifecycle refcount */
    pthread_mutex_t op_lock;  /* per-layer GPU/Binder serializer (never acquired under g_lock) */
    pthread_mutex_t lock;     /* leaf mutex for slot busy/rel_fd, sc/sc_gen, detach/destroy, cond */
    pthread_cond_t cond;
    uint32_t detach_gen;      /* atomic generation bumped by wlgpu_win_cancel_wait() */
    int detached;
    int destroyed;
    int want_wake;
    int ext_vsync;
    int ext_wake;
    uint32_t tx_done_seq;
    uint64_t tx_done_us;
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

static inline void close_fd_p(int *fdp) {
    if (fdp && *fdp >= 0) {
        close(*fdp);
        *fdp = -1;
    }
}

static inline int fd_is_ready(int fd) {
    if (fd < 0) return 1;
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    return poll(&pfd, 1, 0) > 0;
}

static inline void wait_sync_fd(int fd, int timeout_ms) {
    if (fd < 0) return;
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    (void)poll(&pfd, 1, timeout_ms);
}

#pragma GCC visibility push(hidden)

extern struct wlgpu_sc_api g_sc;
extern struct wlgpu_vk_state g_vk;
extern void (*g_wake_cb)(void);

/* wlgpu_vk.c */
void wlgpu_vk_lock(void);
void wlgpu_vk_unlock(void);
void slot_free_ahb(struct gpu_slot *s);
void slot_free_all(struct gpu_slot *s);
int slot_ensure(struct gpu_slot *s, uint32_t w, uint32_t h);
int slot_ensure_shm(struct gpu_slot *s, uint32_t w, uint32_t h);
int import_temp_sync_sem(VkSemaphore sem, int fd);

/* wlgpu_present.c */
void wlgpu_present_reset_sync_cache(void);
int wlgpu_present_sync_state(void);

#pragma GCC visibility pop

#endif
