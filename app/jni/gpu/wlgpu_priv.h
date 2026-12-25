/*
 * Host-side Turnip Vulkan + ASurfaceControl presenter internal definitions.
 * Define WLGPU_NO_VULKAN (or WLGPU_SC_HOST_TEST) before including to keep a
 * translation unit completely free of Vulkan/dma-buf header dependencies.
 */
#ifndef ORONIX_WLGPU_PRIV_H
#define ORONIX_WLGPU_PRIV_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#if !defined(WLGPU_NO_VULKAN) && !defined(WLGPU_SC_HOST_TEST)
#define VK_USE_PLATFORM_ANDROID_KHR
#endif

#include "wlgpu.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/rect.h>
#include <android/surface_control.h>
#ifndef WLGPU_SC_HOST_TEST
#include <dlfcn.h>
#endif
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#if !defined(WLGPU_NO_VULKAN) && !defined(WLGPU_SC_HOST_TEST)
#ifndef WLGPU_VK_HOST_TEST
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#endif
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#endif

#if !defined(WLGPU_SC_HOST_TEST) && !defined(WLGPU_VK_HOST_TEST)
#include "wl_log.h"
#define LOGI(...) wl_log_write(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) wl_log_write(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)
#define LOGE(...) wl_log_write(ANDROID_LOG_ERROR, "OronixWL", __VA_ARGS__)
#else
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "OronixWL", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "OronixWL", __VA_ARGS__)
#endif

#define DRM_FORMAT_XRGB8888 0x34325258U
#define DRM_FORMAT_ARGB8888 0x34325241U
#define DRM_FORMAT_XBGR8888 0x34324258U
#define DRM_FORMAT_ABGR8888 0x34324241U

#define GPU_SLOTS    4
#define SLOT_BUSY    (-1)
#define SLOT_ABORTED (-2)

/* Optional API 30/31 ASurfaceControl symbols resolved once via dlsym (core API 29 symbols linked directly). */
struct wlgpu_sc_api {
    void (*txSetCrop)(ASurfaceTransaction *, ASurfaceControl *, const ARect *);
    void (*txSetPosition)(ASurfaceTransaction *, ASurfaceControl *, int32_t, int32_t);
    void (*txSetScale)(ASurfaceTransaction *, ASurfaceControl *, float, float);
    void (*txSetBufferTransform)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*txSetFrameRate)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t);
    void (*txSetFrameRateStrategy)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t, int8_t);
};

struct gpu_slot_vk;

struct gpu_slot {
    AHardwareBuffer *ahb;
    struct gpu_slot_vk *vk;
    uint32_t ahb_gen;
    uint64_t ahb_uid;
    uint32_t w, h;
    int is_shm;
    int is_linear;
    int blit_done_fd;
    int stream_acq_fd;
    int stream_in_use;
    int sf_busy;
    int sf_rel_fd;
    uint32_t use_seq;
};

struct wlgpu_stream_meta_entry {
    int valid;
    int64_t pts_us;
    uint32_t layout_epoch;
    int64_t submit_mono_us;
};

struct wlgpu_stream_meta_ring {
    struct wlgpu_stream_meta_entry entries[WLGPU_STREAM_META_CAP];
    uint32_t write_idx;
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
    int stream_culled;        /* atomic: 1 while streamed window is occluded (stage without dirtying sink) */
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

#if !defined(WLGPU_NO_VULKAN) && !defined(WLGPU_SC_HOST_TEST)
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

struct gpu_slot_vk {
    VkImage img;
    VkDeviceMemory mem;
    VkCommandBuffer cmd;
    VkFence fence;
    VkSemaphore wait_src;
    VkSemaphore wait_sf;
};

struct wlgpu_vk_state {
    int ready;
    int driver_mode;
    int has_ubwc;
    int has_drm_mod;
    int has_sync_fd;
    int avoid_sync_sem_import;
    int ahb_need_cpu_read;
    int linear_blit_lin;
    int linear_blit_ubwc;
    int logged_ubwc;
    uint32_t queue_family;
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
#endif /* !WLGPU_NO_VULKAN && !WLGPU_SC_HOST_TEST */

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

static inline int win_aborted(const struct wlgpu_win *gw, uint32_t expected_gen) {
    return __atomic_load_n(&gw->detach_gen, __ATOMIC_ACQUIRE) != expected_gen ||
           __atomic_load_n(&gw->destroyed, __ATOMIC_ACQUIRE) != 0;
}

#pragma GCC visibility push(hidden)

/* wlgpu_sc.c (Vulkan-free ASurfaceControl + 4-slot AHB scheduler) */
extern struct wlgpu_sc_api g_sc;
extern void (*g_wake_cb)(void);
void wlgpu_sc_ext_init(void);
void wlgpu_win_lock_op(struct wlgpu_win *gw);
void wlgpu_win_unlock_op(struct wlgpu_win *gw);
int try_pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int max_busy, int *out_sf_rel_fd);
int pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int prefer_reuse, int wait_ms, int *out_sf_rel_fd);
void release_picked_slot(struct wlgpu_win *gw, struct gpu_slot *s);
void detach_sc_op(struct wlgpu_win *gw);
int ensure_sc_op(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw, const char *name);
void calc_sc_pos_scale(const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                       int32_t *out_px, int32_t *out_py, float *out_xs, float *out_ys);
void commit_sc_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque,
                    const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                    int32_t z_order, float target_hz);

/* Hook into Vulkan slot teardown & Mali SysVk AFBC->linear fallback (implemented in wlgpu_vk.c) */
void wlgpu_slot_destroy_vk(struct gpu_slot *s);
void wlgpu_force_linear_ahb(void);
int wlgpu_ahb_is_linear_forced(void);

/* Shared stream helpers in wlgpu_sc.c (unit-tested on host in wlgpu_sc_test.c) */
void wlgpu_stream_set_sink_nw(ANativeWindow *nw);
int wlgpu_stream_is_sink_nw(const ANativeWindow *nw);
int wlgpu_stream_stage_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd,
                            int opaque, const ARect *sr);
void wlgpu_stream_meta_record(struct wlgpu_stream_meta_ring *ring, int64_t pts_us,
                              uint32_t layout_epoch, int64_t submit_mono_us);
int wlgpu_stream_meta_lookup(const struct wlgpu_stream_meta_ring *ring, int64_t pts_us,
                             uint32_t *out_epoch, int64_t *out_submit_mono_us);
int wlgpu_stream_pace_poll_ms(int open, int dirty, int force_resubmit,
                              int64_t next_submit_ns, int64_t now_ns);
int64_t wlgpu_stream_pace_next_ns(int64_t prev_next_ns, int64_t now_ns, int32_t fps);
int wlgpu_stream_calc_gl_rects(int32_t canvas_w, int32_t canvas_h,
                               int32_t tile_x, int32_t tile_y, int32_t tile_w, int32_t tile_h,
                               int32_t dst_x, int32_t dst_y, int32_t dst_w, int32_t dst_h,
                               int32_t *out_sc_x, int32_t *out_sc_y, int32_t *out_sc_w, int32_t *out_sc_h,
                               int32_t *out_vp_x, int32_t *out_vp_y, int32_t *out_vp_w, int32_t *out_vp_h);

#if !defined(WLGPU_NO_VULKAN) && !defined(WLGPU_SC_HOST_TEST)
extern struct wlgpu_vk_state g_vk;

/* wlgpu_vk.c */
void wlgpu_vk_lock(void);
void wlgpu_vk_unlock(void);
int wlgpu_check_elf_page_align(const char *path, size_t page_size);
int wlgpu_classify_custom_icd_mode(const char *driver_path, const char *device_name, uint32_t vendor_id);
int wlgpu_kernel_release_is_pre6(const char *release);
int wlgpu_hwstub_dlopen_flags(int api_level);
void slot_free_ahb(struct gpu_slot *s);
int slot_ensure(struct gpu_slot *s, uint32_t w, uint32_t h);
int slot_ensure_shm(struct gpu_slot *s, uint32_t w, uint32_t h);
int import_temp_sync_sem(VkSemaphore sem, int fd, VkResult *out_res);

/* wlgpu_present.c */
void wlgpu_present_reset_sync_cache(void);
void wlgpu_present_set_sync_state(int state);
int wlgpu_present_sync_state(void);
#ifdef WLGPU_VK_HOST_TEST
extern int g_wlgpu_test_api_level;
extern const char *g_wlgpu_test_hwstub_path;
extern int g_wlgpu_test_hwstub_dlopen_count;
extern int g_wlgpu_test_hwstub_dlopen_last_flags;
extern int g_wlgpu_test_hwstub_dlclose_count;
void wlgpu_test_reset_hw_pin(void);
extern int g_wlgpu_test_sem_import_warn_count;
extern int g_wlgpu_test_fence_fd_warn_count;
int wlgpu_test_record_and_submit_blit(struct gpu_slot *s, struct wlgpu_buf *b,
                                      int32_t csx, int32_t csy, int32_t crx, int32_t cry,
                                      uint32_t tw, uint32_t th,
                                      int *sf_rel_fd_p, int *src_sync_fd_p,
                                      int *out_acq_fd, int *out_need_wait_fence);
#endif
#endif /* !WLGPU_NO_VULKAN && !WLGPU_SC_HOST_TEST */

#pragma GCC visibility pop

#endif
