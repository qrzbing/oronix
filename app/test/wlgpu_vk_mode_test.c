/*
 * Host C unit test for Phase M1 Host GPU modes (wlgpu_vk.c + wlgpu_probe.c):
 *   - Frozen CONTRACT_M1 WLGPU_MODE_* (0..5) & WLGPU_TARGET_* (1..2) enums
 *   - Dynamic sysconf(_SC_PAGESIZE) ELF PT_LOAD p_align fail-closed validation (4KB vs 16KB)
 *   - Mode 1 (WLGPU_TARGET_CUSTOM_ICD): Turnip / PanVK / ICD_EXT classification, UBWC vs LINEAR,
 *     non-zero graphics queue family selection, 1x1 AHB import self-test fail-closed & zero leaks
 *   - Mode 2A (WLGPU_TARGET_SYSVK): Android loader vkGetInstanceProcAddr (no HMI/icd), 4 core exts +
 *     DRM_FORMAT_MOD_LINEAR mandatory (no Mode 2B), optional sync_fd fallback, 1x1 AHB self-test
 *   - wlgpu_probe_system_vulkan(): zero g_vk mutation, sanitized single-line output, clean teardown
 *
 * Dual-compiled: -DMOCK_VK_SO builds build/host/libmock_vk_test.so; normal build links against
 * real wlgpu_vk.o + wlgpu_probe.o with -rdynamic so the mock .so shares g_mock_vk_cfg.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

struct mock_vk_cfg {
    /* Behavior knobs */
    uint32_t inst_api_version;
    uint32_t dev_api_version;
    uint32_t driver_version;
    uint32_t vendor_id;
    VkPhysicalDeviceType dev_type;
    char device_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE];
    int graphics_qfam;          /* 0 or 1 (if 1, family 0 is compute-only) */
    int has_mem_fd;
    int has_dmabuf;
    int has_drm_mod;
    int has_ahb;
    int has_fence_fd;
    int has_sem_fd;
    int has_queue_foreign;
    int has_ubwc_mod;
    int has_linear_mod;
    int sync_exportable;
    int sync_importable;
    int ahb_get_props_rc;
    int ahb_alloc_rc;
    int reject_gpu_only_ahb;    /* fail getAhbProps when last_ahb_usage lacks CPU_READ_OFTEN */
    int import_sem_rc;          /* VkResult returned by vkImportSemaphoreFdKHR */
    int get_fence_fd_rc;        /* VkResult returned by vkGetFenceFdKHR */
    int begin_cb_rc;            /* VkResult returned by vkBeginCommandBuffer */
    int queue_submit_rc;        /* VkResult returned by vkQueueSubmit */
    int bind_img_mem_rc;        /* VkResult returned by vkBindImageMemory */
    int fail_create_inst;

    /* Telemetry counters */
    int used_loader_gipa;
    int used_icd_gipa;
    int selected_qfam;
    int enabled_queue_foreign;
    int live_inst;
    int live_dev;
    int live_pool;
    int live_img;
    int live_mem;
    int live_fence;
    int live_sem;
    int ahb_test_calls;
    uint64_t last_ahb_usage;
    int import_sem_calls;
    int get_fence_fd_calls;
    int queue_submit_calls;
    uint32_t last_wait_sem_count;
    VkImageMemoryBarrier last_bar0;
    VkImageMemoryBarrier last_bar1;
    int last_bar_count;
};

#ifdef MOCK_VK_SO

#include <unistd.h>

extern struct mock_vk_cfg g_mock_vk_cfg;

static int g_dummy_inst_obj;
static int g_dummy_pd_obj;
static int g_dummy_dev_obj;
static int g_dummy_queue_obj;
static int g_dummy_pool_obj;
static int g_dummy_cmd_obj;
static int g_dummy_img_obj;
static int g_dummy_mem_obj;
static int g_dummy_fence_obj;
static int g_dummy_sem_obj;

static VkResult m_enum_inst_ver(uint32_t *ver) {
    *ver = g_mock_vk_cfg.inst_api_version;
    return VK_SUCCESS;
}

static VkResult m_create_inst(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *ac, VkInstance *out) {
    (void)ci; (void)ac;
    if (g_mock_vk_cfg.fail_create_inst) return VK_ERROR_INCOMPATIBLE_DRIVER;
    g_mock_vk_cfg.live_inst++;
    *out = (VkInstance)&g_dummy_inst_obj;
    return VK_SUCCESS;
}

static void m_destroy_inst(VkInstance inst, const VkAllocationCallbacks *ac) {
    (void)ac;
    if (inst) g_mock_vk_cfg.live_inst--;
}

static VkResult m_enum_pds(VkInstance inst, uint32_t *cnt, VkPhysicalDevice *pds) {
    (void)inst;
    if (!pds) { *cnt = 1; return VK_SUCCESS; }
    if (*cnt >= 1) { pds[0] = (VkPhysicalDevice)&g_dummy_pd_obj; *cnt = 1; }
    return VK_SUCCESS;
}

static void m_get_pd_props(VkPhysicalDevice pd, VkPhysicalDeviceProperties *props) {
    (void)pd;
    memset(props, 0, sizeof(*props));
    props->apiVersion = g_mock_vk_cfg.dev_api_version;
    props->driverVersion = g_mock_vk_cfg.driver_version;
    props->vendorID = g_mock_vk_cfg.vendor_id;
    props->deviceType = g_mock_vk_cfg.dev_type;
    snprintf(props->deviceName, sizeof(props->deviceName), "%s", g_mock_vk_cfg.device_name);
}

static void m_get_pd_mem_props(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *mp) {
    (void)pd;
    memset(mp, 0, sizeof(*mp));
    mp->memoryTypeCount = 2;
    mp->memoryHeapCount = 1;
}

static void m_get_pd_qfam_props(VkPhysicalDevice pd, uint32_t *cnt, VkQueueFamilyProperties *qs) {
    (void)pd;
    uint32_t n = g_mock_vk_cfg.graphics_qfam == 1 ? 2U : 1U;
    if (!qs) { *cnt = n; return; }
    if (*cnt > n) *cnt = n;
    for (uint32_t i = 0; i < *cnt; i++) {
        memset(&qs[i], 0, sizeof(qs[i]));
        qs[i].queueCount = 1;
        if ((int)i == g_mock_vk_cfg.graphics_qfam) {
            qs[i].queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        } else {
            qs[i].queueFlags = VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        }
    }
}

static VkResult m_enum_dev_exts(VkPhysicalDevice pd, const char *layer, uint32_t *cnt, VkExtensionProperties *out) {
    (void)pd; (void)layer;
    const char *names[8];
    uint32_t n = 0;
    if (g_mock_vk_cfg.has_mem_fd)   names[n++] = "VK_KHR_external_memory_fd";
    if (g_mock_vk_cfg.has_dmabuf)   names[n++] = "VK_EXT_external_memory_dma_buf";
    if (g_mock_vk_cfg.has_drm_mod)  names[n++] = "VK_EXT_image_drm_format_modifier";
    if (g_mock_vk_cfg.has_ahb)      names[n++] = "VK_ANDROID_external_memory_android_hardware_buffer";
    if (g_mock_vk_cfg.has_fence_fd)      names[n++] = "VK_KHR_external_fence_fd";
    if (g_mock_vk_cfg.has_sem_fd)        names[n++] = "VK_KHR_external_semaphore_fd";
    if (g_mock_vk_cfg.has_queue_foreign) names[n++] = "VK_EXT_queue_family_foreign";
    if (!out) { *cnt = n; return VK_SUCCESS; }
    uint32_t c = *cnt < n ? *cnt : n;
    for (uint32_t i = 0; i < c; i++) {
        memset(&out[i], 0, sizeof(out[i]));
        snprintf(out[i].extensionName, sizeof(out[i].extensionName), "%s", names[i]);
        out[i].specVersion = 1;
    }
    *cnt = c;
    return c < n ? VK_INCOMPLETE : VK_SUCCESS;
}

static void m_get_fmt_props2(VkPhysicalDevice pd, VkFormat fmt, VkFormatProperties2 *fp2) {
    (void)pd; (void)fmt;
    VkDrmFormatModifierPropertiesListEXT *ml = (VkDrmFormatModifierPropertiesListEXT *)fp2->pNext;
    if (!ml || ml->sType != VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT) return;
    VkDrmFormatModifierPropertiesEXT list[2];
    uint32_t n = 0;
    if (g_mock_vk_cfg.has_linear_mod) {
        list[n].drmFormatModifier = 0ULL;
        list[n].drmFormatModifierPlaneCount = 1;
        list[n].drmFormatModifierTilingFeatures =
            VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT |
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
        n++;
    }
    if (g_mock_vk_cfg.has_ubwc_mod) {
        list[n].drmFormatModifier = 0x0500000000000001ULL;
        list[n].drmFormatModifierPlaneCount = 1;
        list[n].drmFormatModifierTilingFeatures =
            VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT |
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
        n++;
    }
    if (!ml->pDrmFormatModifierProperties) {
        ml->drmFormatModifierCount = n;
        return;
    }
    uint32_t c = ml->drmFormatModifierCount < n ? ml->drmFormatModifierCount : n;
    for (uint32_t i = 0; i < c; i++) ml->pDrmFormatModifierProperties[i] = list[i];
    ml->drmFormatModifierCount = c;
}

static void m_get_ext_fence_props(VkPhysicalDevice pd, const VkPhysicalDeviceExternalFenceInfo *info,
                                  VkExternalFenceProperties *props) {
    (void)pd; (void)info;
    memset(props, 0, sizeof(*props));
    props->sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES;
    if (g_mock_vk_cfg.sync_exportable) {
        props->externalFenceFeatures = VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT;
    }
}

static void m_get_ext_sem_props(VkPhysicalDevice pd, const VkPhysicalDeviceExternalSemaphoreInfo *info,
                                VkExternalSemaphoreProperties *props) {
    (void)pd; (void)info;
    memset(props, 0, sizeof(*props));
    props->sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES;
    if (g_mock_vk_cfg.sync_importable) {
        props->externalSemaphoreFeatures = VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT;
    }
}

static VkResult m_create_dev(VkPhysicalDevice pd, const VkDeviceCreateInfo *dci,
                             const VkAllocationCallbacks *ac, VkDevice *out) {
    (void)pd; (void)ac;
    if (dci && dci->queueCreateInfoCount > 0 && dci->pQueueCreateInfos) {
        g_mock_vk_cfg.selected_qfam = (int)dci->pQueueCreateInfos[0].queueFamilyIndex;
    }
    g_mock_vk_cfg.enabled_queue_foreign = 0;
    if (dci && dci->ppEnabledExtensionNames) {
        for (uint32_t i = 0; i < dci->enabledExtensionCount; i++) {
            if (dci->ppEnabledExtensionNames[i] &&
                strcmp(dci->ppEnabledExtensionNames[i], "VK_EXT_queue_family_foreign") == 0) {
                g_mock_vk_cfg.enabled_queue_foreign = 1;
            }
        }
    }
    g_mock_vk_cfg.live_dev++;
    *out = (VkDevice)&g_dummy_dev_obj;
    return VK_SUCCESS;
}

static void m_destroy_dev(VkDevice dev, const VkAllocationCallbacks *ac) {
    (void)ac;
    if (dev) g_mock_vk_cfg.live_dev--;
}

static void m_get_dev_queue(VkDevice dev, uint32_t qf, uint32_t qi, VkQueue *out) {
    (void)dev; (void)qf; (void)qi;
    *out = (VkQueue)&g_dummy_queue_obj;
}

static VkResult m_create_img(VkDevice dev, const VkImageCreateInfo *ci, const VkAllocationCallbacks *ac, VkImage *out) {
    (void)dev; (void)ci; (void)ac;
    g_mock_vk_cfg.live_img++;
    *out = (VkImage)&g_dummy_img_obj;
    return VK_SUCCESS;
}

static void m_destroy_img(VkDevice dev, VkImage img, const VkAllocationCallbacks *ac) {
    (void)dev; (void)ac;
    if (img) g_mock_vk_cfg.live_img--;
}

static void m_get_img_mr(VkDevice dev, VkImage img, VkMemoryRequirements *mr) {
    (void)dev; (void)img;
    mr->size = 4096; mr->alignment = 4096; mr->memoryTypeBits = 1;
}

static VkResult m_alloc_mem(VkDevice dev, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *ac, VkDeviceMemory *out) {
    (void)dev; (void)ai; (void)ac;
    if (g_mock_vk_cfg.ahb_alloc_rc != VK_SUCCESS) return (VkResult)g_mock_vk_cfg.ahb_alloc_rc;
    g_mock_vk_cfg.live_mem++;
    *out = (VkDeviceMemory)&g_dummy_mem_obj;
    return VK_SUCCESS;
}

static void m_free_mem(VkDevice dev, VkDeviceMemory mem, const VkAllocationCallbacks *ac) {
    (void)dev; (void)ac;
    if (mem) g_mock_vk_cfg.live_mem--;
}

static VkResult m_bind_img_mem(VkDevice dev, VkImage img, VkDeviceMemory mem, VkDeviceSize off) {
    (void)dev; (void)img; (void)mem; (void)off;
    return (VkResult)g_mock_vk_cfg.bind_img_mem_rc;
}

static VkResult m_get_mem_fd_props(VkDevice dev, VkExternalMemoryHandleTypeFlags ht, int fd, VkMemoryFdPropertiesKHR *p) {
    (void)dev; (void)ht; (void)fd;
    p->memoryTypeBits = 1;
    return VK_SUCCESS;
}

static VkResult m_get_ahb_props(VkDevice dev, const struct AHardwareBuffer *ahb, VkAndroidHardwareBufferPropertiesANDROID *p) {
    (void)dev; (void)ahb;
    g_mock_vk_cfg.ahb_test_calls++;
    if (g_mock_vk_cfg.reject_gpu_only_ahb &&
        (g_mock_vk_cfg.last_ahb_usage & AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN) == 0ULL) {
        return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    }
    if (g_mock_vk_cfg.ahb_get_props_rc != VK_SUCCESS) return (VkResult)g_mock_vk_cfg.ahb_get_props_rc;
    p->allocationSize = 4096;
    p->memoryTypeBits = 1;
    return VK_SUCCESS;
}

static VkResult m_create_pool(VkDevice dev, const VkCommandPoolCreateInfo *ci, const VkAllocationCallbacks *ac, VkCommandPool *out) {
    (void)dev; (void)ci; (void)ac;
    g_mock_vk_cfg.live_pool++;
    *out = (VkCommandPool)&g_dummy_pool_obj;
    return VK_SUCCESS;
}

static void m_destroy_pool(VkDevice dev, VkCommandPool pool, const VkAllocationCallbacks *ac) {
    (void)dev; (void)ac;
    if (pool) g_mock_vk_cfg.live_pool--;
}

static VkResult m_alloc_cbs(VkDevice dev, const VkCommandBufferAllocateInfo *ai, VkCommandBuffer *out) {
    (void)dev;
    if (ai && out) {
        for (uint32_t i = 0; i < ai->commandBufferCount; i++) out[i] = (VkCommandBuffer)&g_dummy_cmd_obj;
    }
    return VK_SUCCESS;
}

static void m_free_cbs(VkDevice dev, VkCommandPool pool, uint32_t cnt, const VkCommandBuffer *cbs) {
    (void)dev; (void)pool; (void)cnt; (void)cbs;
}

static VkResult m_begin_cb(VkCommandBuffer cb, const VkCommandBufferBeginInfo *bi) {
    (void)cb; (void)bi;
    return (VkResult)g_mock_vk_cfg.begin_cb_rc;
}

static VkResult m_end_cb(VkCommandBuffer cb) {
    (void)cb;
    return VK_SUCCESS;
}

static void m_cmd_pipeline_barrier(VkCommandBuffer cb, VkPipelineStageFlags src, VkPipelineStageFlags dst,
                                   VkDependencyFlags dep, uint32_t mc, const void *mb,
                                   uint32_t bc, const void *bb, uint32_t ic, const VkImageMemoryBarrier *ib) {
    (void)cb; (void)src; (void)dst; (void)dep; (void)mc; (void)mb; (void)bc; (void)bb;
    if (ic == 2 && ib) {
        g_mock_vk_cfg.last_bar0 = ib[0];
        g_mock_vk_cfg.last_bar1 = ib[1];
        g_mock_vk_cfg.last_bar_count = 2;
    }
}

static void m_cmd_blit_img(VkCommandBuffer cb, VkImage s, VkImageLayout sl, VkImage d, VkImageLayout dl,
                           uint32_t rc, const VkImageBlit *r, VkFilter f) {
    (void)cb; (void)s; (void)sl; (void)d; (void)dl; (void)rc; (void)r; (void)f;
}

static VkResult m_queue_submit(VkQueue q, uint32_t sc, const VkSubmitInfo *si, VkFence fence) {
    (void)q; (void)fence;
    __atomic_add_fetch(&g_mock_vk_cfg.queue_submit_calls, 1, __ATOMIC_RELEASE);
    if (sc > 0 && si) {
        g_mock_vk_cfg.last_wait_sem_count = si[0].waitSemaphoreCount;
    }
    return (VkResult)g_mock_vk_cfg.queue_submit_rc;
}

static VkResult m_queue_wait_idle(VkQueue q) { (void)q; return VK_SUCCESS; }

static VkResult m_create_fence(VkDevice dev, const VkFenceCreateInfo *ci, const VkAllocationCallbacks *ac, VkFence *out) {
    (void)dev; (void)ci; (void)ac;
    g_mock_vk_cfg.live_fence++;
    *out = (VkFence)&g_dummy_fence_obj;
    return VK_SUCCESS;
}

static void m_destroy_fence(VkDevice dev, VkFence fence, const VkAllocationCallbacks *ac) {
    (void)dev; (void)ac;
    if (fence) g_mock_vk_cfg.live_fence--;
}

static VkResult m_reset_fences(VkDevice dev, uint32_t cnt, const VkFence *fences) {
    (void)dev; (void)cnt; (void)fences;
    return VK_SUCCESS;
}

static VkResult m_wait_fences(VkDevice dev, uint32_t cnt, const VkFence *fences, VkBool32 all, uint64_t to) {
    (void)dev; (void)cnt; (void)fences; (void)all; (void)to;
    return VK_SUCCESS;
}

static VkResult m_get_fence_fd(VkDevice dev, const VkFenceGetFdInfoKHR *info, int *out_fd) {
    (void)dev; (void)info;
    g_mock_vk_cfg.get_fence_fd_calls++;
    if (g_mock_vk_cfg.get_fence_fd_rc != VK_SUCCESS) {
        if (out_fd) *out_fd = 99999; /* clobber to verify caller resets to -1 on error */
        return (VkResult)g_mock_vk_cfg.get_fence_fd_rc;
    }
    if (out_fd) *out_fd = -1;
    return VK_SUCCESS;
}

static VkResult m_create_sem(VkDevice dev, const VkSemaphoreCreateInfo *ci, const VkAllocationCallbacks *ac, VkSemaphore *out) {
    (void)dev; (void)ci; (void)ac;
    g_mock_vk_cfg.live_sem++;
    *out = (VkSemaphore)&g_dummy_sem_obj;
    return VK_SUCCESS;
}

static void m_destroy_sem(VkDevice dev, VkSemaphore sem, const VkAllocationCallbacks *ac) {
    (void)dev; (void)ac;
    if (sem) g_mock_vk_cfg.live_sem--;
}

static VkResult m_import_sem_fd(VkDevice dev, const VkImportSemaphoreFdInfoKHR *info) {
    (void)dev;
    g_mock_vk_cfg.import_sem_calls++;
    if (g_mock_vk_cfg.import_sem_rc != VK_SUCCESS) {
        return (VkResult)g_mock_vk_cfg.import_sem_rc;
    }
    if (info && info->fd >= 0) close(info->fd); /* Vulkan takes fd ownership on VK_SUCCESS */
    return VK_SUCCESS;
}

static PFN_vkVoidFunction m_gdpa(VkDevice dev, const char *name) {
    (void)dev;
    if (strcmp(name, "vkDestroyDevice") == 0) return (PFN_vkVoidFunction)m_destroy_dev;
    if (strcmp(name, "vkGetDeviceQueue") == 0) return (PFN_vkVoidFunction)m_get_dev_queue;
    if (strcmp(name, "vkCreateImage") == 0) return (PFN_vkVoidFunction)m_create_img;
    if (strcmp(name, "vkDestroyImage") == 0) return (PFN_vkVoidFunction)m_destroy_img;
    if (strcmp(name, "vkGetImageMemoryRequirements") == 0) return (PFN_vkVoidFunction)m_get_img_mr;
    if (strcmp(name, "vkAllocateMemory") == 0) return (PFN_vkVoidFunction)m_alloc_mem;
    if (strcmp(name, "vkFreeMemory") == 0) return (PFN_vkVoidFunction)m_free_mem;
    if (strcmp(name, "vkBindImageMemory") == 0) return (PFN_vkVoidFunction)m_bind_img_mem;
    if (strcmp(name, "vkGetMemoryFdPropertiesKHR") == 0) return (PFN_vkVoidFunction)m_get_mem_fd_props;
    if (strcmp(name, "vkGetAndroidHardwareBufferPropertiesANDROID") == 0) return (PFN_vkVoidFunction)m_get_ahb_props;
    if (strcmp(name, "vkCreateCommandPool") == 0) return (PFN_vkVoidFunction)m_create_pool;
    if (strcmp(name, "vkDestroyCommandPool") == 0) return (PFN_vkVoidFunction)m_destroy_pool;
    if (strcmp(name, "vkAllocateCommandBuffers") == 0) return (PFN_vkVoidFunction)m_alloc_cbs;
    if (strcmp(name, "vkFreeCommandBuffers") == 0) return (PFN_vkVoidFunction)m_free_cbs;
    if (strcmp(name, "vkBeginCommandBuffer") == 0) return (PFN_vkVoidFunction)m_begin_cb;
    if (strcmp(name, "vkEndCommandBuffer") == 0) return (PFN_vkVoidFunction)m_end_cb;
    if (strcmp(name, "vkCmdPipelineBarrier") == 0) return (PFN_vkVoidFunction)m_cmd_pipeline_barrier;
    if (strcmp(name, "vkCmdBlitImage") == 0) return (PFN_vkVoidFunction)m_cmd_blit_img;
    if (strcmp(name, "vkQueueSubmit") == 0) return (PFN_vkVoidFunction)m_queue_submit;
    if (strcmp(name, "vkQueueWaitIdle") == 0) return (PFN_vkVoidFunction)m_queue_wait_idle;
    if (strcmp(name, "vkCreateFence") == 0) return (PFN_vkVoidFunction)m_create_fence;
    if (strcmp(name, "vkDestroyFence") == 0) return (PFN_vkVoidFunction)m_destroy_fence;
    if (strcmp(name, "vkResetFences") == 0) return (PFN_vkVoidFunction)m_reset_fences;
    if (strcmp(name, "vkWaitForFences") == 0) return (PFN_vkVoidFunction)m_wait_fences;
    if (strcmp(name, "vkGetFenceFdKHR") == 0) return (PFN_vkVoidFunction)m_get_fence_fd;
    if (strcmp(name, "vkCreateSemaphore") == 0) return (PFN_vkVoidFunction)m_create_sem;
    if (strcmp(name, "vkDestroySemaphore") == 0) return (PFN_vkVoidFunction)m_destroy_sem;
    if (strcmp(name, "vkImportSemaphoreFdKHR") == 0) return (PFN_vkVoidFunction)m_import_sem_fd;
    return NULL;
}

static PFN_vkVoidFunction m_gipa_common(VkInstance inst, const char *name) {
    (void)inst;
    if (strcmp(name, "vkEnumerateInstanceVersion") == 0) return (PFN_vkVoidFunction)m_enum_inst_ver;
    if (strcmp(name, "vkCreateInstance") == 0) return (PFN_vkVoidFunction)m_create_inst;
    if (strcmp(name, "vkDestroyInstance") == 0) return (PFN_vkVoidFunction)m_destroy_inst;
    if (strcmp(name, "vkEnumeratePhysicalDevices") == 0) return (PFN_vkVoidFunction)m_enum_pds;
    if (strcmp(name, "vkGetPhysicalDeviceProperties") == 0) return (PFN_vkVoidFunction)m_get_pd_props;
    if (strcmp(name, "vkGetPhysicalDeviceMemoryProperties") == 0) return (PFN_vkVoidFunction)m_get_pd_mem_props;
    if (strcmp(name, "vkGetPhysicalDeviceQueueFamilyProperties") == 0) return (PFN_vkVoidFunction)m_get_pd_qfam_props;
    if (strcmp(name, "vkEnumerateDeviceExtensionProperties") == 0) return (PFN_vkVoidFunction)m_enum_dev_exts;
    if (strcmp(name, "vkGetPhysicalDeviceFormatProperties2") == 0) return (PFN_vkVoidFunction)m_get_fmt_props2;
    if (strcmp(name, "vkGetPhysicalDeviceExternalFenceProperties") == 0) return (PFN_vkVoidFunction)m_get_ext_fence_props;
    if (strcmp(name, "vkGetPhysicalDeviceExternalSemaphoreProperties") == 0) return (PFN_vkVoidFunction)m_get_ext_sem_props;
    if (strcmp(name, "vkCreateDevice") == 0) return (PFN_vkVoidFunction)m_create_dev;
    if (strcmp(name, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)m_gdpa;
    return NULL;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vkGetInstanceProcAddr(VkInstance inst, const char *name) {
    g_mock_vk_cfg.used_loader_gipa++;
    return m_gipa_common(inst, name);
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vk_icdGetInstanceProcAddr(VkInstance inst, const char *name) {
    g_mock_vk_cfg.used_icd_gipa++;
    return m_gipa_common(inst, name);
}

#else /* Test driver */

#include "wlgpu_priv.h"
#include <assert.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

extern const char *g_wlgpu_test_sysvk_path;
extern int g_vk_test_needs_guest_sync;
extern int g_vk_test_dmaheap_import;
extern int g_wlgpu_test_dmabuf_import_warn_count;
extern int g_wlgpu_test_begin_cmd_warn_count;
extern int g_wlgpu_test_submit_warn_count;

struct mock_vk_cfg g_mock_vk_cfg;
static int g_live_ahbs = 0;

/* Stubs required by wlgpu_vk.c and wlgpu_present.c on host */
struct AHardwareBuffer { AHardwareBuffer_Desc desc; };
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **outBuffer) {
    if (!desc || !outBuffer) return -1;
    AHardwareBuffer *b = calloc(1, sizeof(*b));
    assert(b != NULL);
    b->desc = *desc;
    g_mock_vk_cfg.last_ahb_usage = desc->usage;
    g_live_ahbs++;
    *outBuffer = b;
    return 0;
}
void AHardwareBuffer_release(AHardwareBuffer *buffer) {
    if (buffer) {
        g_live_ahbs--;
        free(buffer);
    }
}
int AHardwareBuffer_lock(AHardwareBuffer *buffer, uint64_t usage, int32_t fence,
                         const ARect *rect, void **outVirtualAddress) {
    (void)buffer; (void)usage; (void)fence; (void)rect; (void)outVirtualAddress;
    return -1;
}
int AHardwareBuffer_unlock(AHardwareBuffer *buffer, int32_t *fence) {
    (void)buffer; (void)fence;
    return 0;
}
void AHardwareBuffer_describe(const AHardwareBuffer *buffer, AHardwareBuffer_Desc *outDesc) {
    if (buffer && outDesc) *outDesc = buffer->desc;
}
static int g_test_present_enabled = 0;
static int g_test_present_stream = 0;
static int g_test_commit_count = 0;
static int g_test_last_commit_opaque = -1;
static int g_test_stage_count = 0;
static int g_test_last_stage_opaque = -1;

void wlgpu_sc_ext_init(void) {}
void wlgpu_win_lock_op(struct wlgpu_win *gw) { (void)gw; }
void wlgpu_win_unlock_op(struct wlgpu_win *gw) { (void)gw; }
int wlgpu_stream_is_sink_nw(const ANativeWindow *nw) { (void)nw; return g_test_present_stream; }
void detach_sc_op(struct wlgpu_win *gw) { (void)gw; }
int ensure_sc_op(struct wlgpu_win *gw, uint32_t expected_gen, ANativeWindow *nw, const char *name) {
    (void)gw; (void)expected_gen; (void)nw; (void)name;
    return g_test_present_enabled ? 1 : 0;
}
int try_pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int max_busy, int *out_sf_rel_fd) {
    (void)gw; (void)expected_gen; (void)max_busy;
    if (out_sf_rel_fd) *out_sf_rel_fd = -1;
    return g_test_present_enabled ? 0 : SLOT_BUSY;
}
int pick_slot(struct wlgpu_win *gw, uint32_t expected_gen, int prefer_reuse, int wait_ms, int *out_sf_rel_fd) {
    (void)gw; (void)expected_gen; (void)prefer_reuse; (void)wait_ms;
    if (out_sf_rel_fd) *out_sf_rel_fd = -1;
    return g_test_present_enabled ? 0 : SLOT_ABORTED;
}
void release_picked_slot(struct wlgpu_win *gw, struct gpu_slot *s) { (void)gw; (void)s; }
int wlgpu_stream_stage_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque, const ARect *sr) {
    (void)gw; (void)slot_idx; (void)sr;
    if (acq_fd >= 0) close(acq_fd);
    g_test_stage_count++;
    g_test_last_stage_opaque = opaque;
    return g_test_present_enabled ? 1 : 0;
}
void commit_sc_slot(struct wlgpu_win *gw, int slot_idx, int acq_fd, int opaque,
                    const ARect *sr, int32_t dx, int32_t dy, int32_t dw, int32_t dh,
                    int32_t z_order, float target_hz) {
    (void)gw; (void)slot_idx; (void)sr;
    (void)dx; (void)dy; (void)dw; (void)dh; (void)z_order; (void)target_hz;
    if (acq_fd >= 0) close(acq_fd);
    g_test_commit_count++;
    g_test_last_commit_opaque = opaque;
}
int wl_shm_copy_bgra(uint32_t *dst_base, uint32_t dst_stride_px,
                     const uint8_t *src_base, uint32_t src_stride,
                     uint32_t w, uint32_t h, int opaque) {
    (void)dst_base; (void)dst_stride_px; (void)src_base; (void)src_stride;
    (void)w; (void)h; (void)opaque;
    return 0;
}

static void reset_cfg(const char *name, uint32_t vendor_id) {
    memset(&g_mock_vk_cfg, 0, sizeof(g_mock_vk_cfg));
    g_mock_vk_cfg.inst_api_version = VK_MAKE_API_VERSION(0, 1, 3, 296);
    g_mock_vk_cfg.dev_api_version = VK_MAKE_API_VERSION(0, 1, 3, 296);
    g_mock_vk_cfg.driver_version = 0x01234567U;
    g_mock_vk_cfg.vendor_id = vendor_id;
    g_mock_vk_cfg.dev_type = VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
    snprintf(g_mock_vk_cfg.device_name, sizeof(g_mock_vk_cfg.device_name), "%s", name);
    g_mock_vk_cfg.has_mem_fd = 1;
    g_mock_vk_cfg.has_dmabuf = 1;
    g_mock_vk_cfg.has_drm_mod = 1;
    g_mock_vk_cfg.has_ahb = 1;
    g_mock_vk_cfg.has_fence_fd = 1;
    g_mock_vk_cfg.has_sem_fd = 1;
    g_mock_vk_cfg.has_queue_foreign = 1;
    g_mock_vk_cfg.has_linear_mod = 1;
    g_mock_vk_cfg.sync_exportable = 1;
    g_mock_vk_cfg.sync_importable = 1;
    g_mock_vk_cfg.selected_qfam = -1;
}

static void assert_zero_leaks(void) {
    assert(g_mock_vk_cfg.live_inst == 0);
    assert(g_mock_vk_cfg.live_dev == 0);
    assert(g_mock_vk_cfg.live_pool == 0);
    assert(g_mock_vk_cfg.live_img == 0);
    assert(g_mock_vk_cfg.live_mem == 0);
    assert(g_mock_vk_cfg.live_fence == 0);
    assert(g_mock_vk_cfg.live_sem == 0);
    assert(g_live_ahbs == 0);
}

struct lock_free_wait_ctx {
    int wake_wfd;
    int lock_free_proved;
};

static void *lock_free_wait_thread(void *arg) {
    struct lock_free_wait_ctx *ctx = (struct lock_free_wait_ctx *)arg;
    struct timespec ts = { .tv_sec = 0, .tv_nsec = 15000000L }; /* 15 ms (< 50 ms wait_sync_fd timeout) */
    nanosleep(&ts, NULL);
    /* Acquire g_vk_lock while main thread is blocked in wait_sync_fd; queue_submit_calls MUST still be 0. */
    wlgpu_vk_lock();
    int submits = __atomic_load_n(&g_mock_vk_cfg.queue_submit_calls, __ATOMIC_ACQUIRE);
    wlgpu_vk_unlock();
    if (submits == 0) {
        __atomic_store_n(&ctx->lock_free_proved, 1, __ATOMIC_RELEASE);
    }
    char b = 1;
    (void)write(ctx->wake_wfd, &b, 1);
    return NULL;
}

static int make_signaled_pipe_rfd(int *out_wfd) {
    int pfd[2];
    assert(pipe(pfd) == 0);
    char b = 1;
    assert(write(pfd[1], &b, 1) == 1);
    if (out_wfd) *out_wfd = pfd[1];
    else close(pfd[1]);
    return pfd[0];
}

static void write_synthetic_elf(const char *path, int num_loads, uint64_t p_align,
                                uint64_t p_offset, uint64_t p_vaddr) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    assert(fd >= 0);
    Elf64_Ehdr eh;
    memset(&eh, 0, sizeof(eh));
    memcpy(eh.e_ident, ELFMAG, SELFMAG);
    eh.e_ident[EI_CLASS] = ELFCLASS64;
    eh.e_ident[EI_DATA] = ELFDATA2LSB;
    eh.e_ident[EI_VERSION] = EV_CURRENT;
    eh.e_type = ET_DYN;
    eh.e_machine = EM_AARCH64;
    eh.e_version = EV_CURRENT;
    eh.e_phoff = sizeof(Elf64_Ehdr);
    eh.e_ehsize = sizeof(Elf64_Ehdr);
    eh.e_phentsize = sizeof(Elf64_Phdr);
    eh.e_phnum = (uint16_t)(num_loads > 0 ? num_loads : 1);
    assert(write(fd, &eh, sizeof(eh)) == (ssize_t)sizeof(eh));

    for (int i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr ph;
        memset(&ph, 0, sizeof(ph));
        ph.p_type = (num_loads > 0) ? PT_LOAD : PT_NOTE;
        ph.p_flags = PF_R;
        ph.p_offset = p_offset;
        ph.p_vaddr = p_vaddr;
        ph.p_filesz = 64;
        ph.p_memsz = 64;
        ph.p_align = p_align;
        assert(write(fd, &ph, sizeof(ph)) == (ssize_t)sizeof(ph));
    }
    close(fd);
}

struct hwstub_once_mt_ctx {
    void (*fn_call_once)(pthread_once_t *, void (*)(void));
    pthread_once_t *flag;
    void (*cb)(void);
    pthread_mutex_t mu;
    pthread_cond_t cv;
    int ready;
    int go;
    int nthreads;
};

static int g_hwstub_once_seq_calls = 0;
static int g_hwstub_once_mt_calls = 0;
static int g_hwstub_once_alt_calls = 0;

static void hwstub_once_seq_cb(void) {
    __atomic_add_fetch(&g_hwstub_once_seq_calls, 1, __ATOMIC_RELAXED);
}

static void hwstub_once_mt_cb(void) {
    __atomic_add_fetch(&g_hwstub_once_mt_calls, 1, __ATOMIC_RELAXED);
}

static void hwstub_once_alt_cb(void) {
    __atomic_add_fetch(&g_hwstub_once_alt_calls, 1, __ATOMIC_RELAXED);
}

static void *hwstub_once_worker(void *arg) {
    struct hwstub_once_mt_ctx *ctx = (struct hwstub_once_mt_ctx *)arg;
    pthread_mutex_lock(&ctx->mu);
    ctx->ready++;
    if (ctx->ready == ctx->nthreads) {
        ctx->go = 1;
        pthread_cond_broadcast(&ctx->cv);
    } else {
        while (!ctx->go) {
            pthread_cond_wait(&ctx->cv, &ctx->mu);
        }
    }
    pthread_mutex_unlock(&ctx->mu);
    for (int i = 0; i < 64; i++) {
        ctx->fn_call_once(ctx->flag, ctx->cb);
    }
    return NULL;
}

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

int main(void) {
    /* 1. Frozen CONTRACT_M1 enum constants */
    assert(WLGPU_MODE_NONE == 0);
    assert(WLGPU_MODE_TURNIP == 1);
    assert(WLGPU_MODE_PANVK == 2);
    assert(WLGPU_MODE_SYSVK == 3);
    assert(WLGPU_MODE_EXT_AHB == 4);
    assert(WLGPU_MODE_ICD_EXT == 5);
    assert(WLGPU_TARGET_CUSTOM_ICD == 1);
    assert(WLGPU_TARGET_SYSVK == 2);

    /* 2. Dynamic ELF PT_LOAD p_align fail-closed validation */
    char tmp_dir[] = "/tmp/oronix-vkmode-test-XXXXXX";
    assert(mkdtemp(tmp_dir) != NULL);
    char elf4k[256], elf16k[256], elf2k[256], elf_mis[256], elf_np2[256], elf_noload[256], non_elf[256];
    snprintf(elf4k, sizeof(elf4k), "%s/align4k.so", tmp_dir);
    snprintf(elf16k, sizeof(elf16k), "%s/align16k.so", tmp_dir);
    snprintf(elf2k, sizeof(elf2k), "%s/align2k.so", tmp_dir);
    snprintf(elf_mis, sizeof(elf_mis), "%s/misalign.so", tmp_dir);
    snprintf(elf_np2, sizeof(elf_np2), "%s/nonpow2.so", tmp_dir);
    snprintf(elf_noload, sizeof(elf_noload), "%s/noload.so", tmp_dir);
    snprintf(non_elf, sizeof(non_elf), "%s/notelf.so", tmp_dir);

    write_synthetic_elf(elf4k, 2, 4096, 0x1000, 0x1000);
    write_synthetic_elf(elf16k, 2, 16384, 0x4000, 0x4000);
    write_synthetic_elf(elf2k, 1, 2048, 0, 0);
    write_synthetic_elf(elf_mis, 1, 16384, 0x1000, 0x2000);
    write_synthetic_elf(elf_np2, 1, 12288, 0, 0);
    write_synthetic_elf(elf_noload, 0, 16384, 0, 0);
    {
        int fd = open(non_elf, O_WRONLY | O_CREAT | O_TRUNC, 0644);
        assert(fd >= 0 && write(fd, "not-an-elf-binary", 17) == 17);
        close(fd);
    }

    assert(wlgpu_check_elf_page_align(elf4k, 4096) == 1);
    assert(wlgpu_check_elf_page_align(elf4k, 16384) == 0);
    assert(strstr(wlgpu_last_error(), "p_align=4096") != NULL);
    assert(wlgpu_check_elf_page_align(elf16k, 4096) == 1);
    assert(wlgpu_check_elf_page_align(elf16k, 16384) == 1);
    assert(wlgpu_check_elf_page_align(elf_mis, 16384) == 0);
    assert(wlgpu_check_elf_page_align(elf_np2, 4096) == 0);
    assert(wlgpu_check_elf_page_align(elf_noload, 4096) == 0);
    assert(wlgpu_check_elf_page_align(non_elf, 4096) == 0);
    assert(wlgpu_check_elf_page_align("/nonexistent/oronix-driver.so", 4096) == 0);
    /* P2-2: O_NOFOLLOW rejects symlinks even when pointing to a valid 16KB ELF */
    char elf_link[256];
    snprintf(elf_link, sizeof(elf_link), "%s/symlink.so", tmp_dir);
    assert(symlink(elf16k, elf_link) == 0);
    assert(wlgpu_check_elf_page_align(elf_link, 16384) == 0);
    unlink(elf_link);

    /* Fail-closed before dlopen via wlgpu_init_target */
    assert(wlgpu_init_target(elf2k, WLGPU_TARGET_CUSTOM_ICD) == 0);
    assert(wlgpu_available() == 0 && wlgpu_driver_mode() == WLGPU_MODE_NONE);
    {
        char err_buf[256];
        wlgpu_copy_last_error(err_buf, sizeof(err_buf));
        assert(err_buf[0] != '\0');
    }

    /* Prepare named copies of mock Vulkan .so */
    const char *mock_src = "build/host/libmock_vk_test.so";
    char turnip_so[256], panvk_so[256], custom_so[256];
    snprintf(turnip_so, sizeof(turnip_so), "%s/libvulkan_freedreno.so", tmp_dir);
    snprintf(panvk_so, sizeof(panvk_so), "%s/libvulkan_panfrost.so", tmp_dir);
    snprintf(custom_so, sizeof(custom_so), "%s/libvulkan_custom.so", tmp_dir);
    copy_file(mock_src, turnip_so);
    copy_file(mock_src, panvk_so);
    copy_file(mock_src, custom_so);
    g_wlgpu_test_sysvk_path = mock_src;

    /* 3. Mode 1: Turnip (UBWC + sync_fd) */
    reset_cfg("Turnip Adreno (TM) 750", 0x5143U);
    g_mock_vk_cfg.has_ubwc_mod = 1;
    assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_TURNIP);
    assert(wlgpu_has_ubwc() == 1);
    assert(wlgpu_has_drm_mod() == 1);
    assert(wlgpu_has_afbc() == 0);
    assert(wlgpu_has_sync_fd() != 0);
    assert(g_mock_vk_cfg.used_icd_gipa > 0 && g_mock_vk_cfg.used_loader_gipa == 0);
    assert(g_mock_vk_cfg.ahb_test_calls == 1);
    assert(g_live_ahbs == 0);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* 4. Mode 1: PanVK (non-zero graphics queue family, LINEAR only, no UBWC) */
    reset_cfg("Mali-G1-Ultra", 0x13B5U);
    g_mock_vk_cfg.graphics_qfam = 1;
    g_mock_vk_cfg.has_ubwc_mod = 1; /* Even if advertised, non-Turnip must stay LINEAR */
    assert(wlgpu_init_target(panvk_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_PANVK);
    assert(wlgpu_has_ubwc() == 0);
    assert(wlgpu_has_drm_mod() == 1);
    assert(wlgpu_has_afbc() == 0);
    assert(g_mock_vk_cfg.selected_qfam == 1);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* 5. Mode 1: Filename fallback & ICD_EXT classification */
    reset_cfg("Generic Mock GPU", 0U);
    assert(wlgpu_init_target(panvk_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_PANVK);
    wlgpu_shutdown();
    assert_zero_leaks();

    reset_cfg("ThirdParty GPU", 0x1010U);
    assert(wlgpu_init_target(custom_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_ICD_EXT);
    assert(wlgpu_has_ubwc() == 0);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* 6. Mode 1: 1x1 AHB self-test failure (-1000072003) -> fail-closed, NO silent Mode 2A fallback */
    reset_cfg("Mali-G615 MC6", 0x13B5U);
    g_mock_vk_cfg.ahb_get_props_rc = VK_ERROR_INVALID_EXTERNAL_HANDLE;
    assert(wlgpu_init_target(panvk_so, WLGPU_TARGET_CUSTOM_ICD) == 0);
    assert(wlgpu_available() == 0 && wlgpu_driver_mode() == WLGPU_MODE_NONE);
    assert(strstr(wlgpu_last_error(), "AHB") != NULL);
    assert(g_mock_vk_cfg.used_loader_gipa == 0);
    assert_zero_leaks();

    /* 7. Mode 2A (WLGPU_TARGET_SYSVK): Loader vkGetInstanceProcAddr, non-zero qfam, LINEAR + AHB OK */
    reset_cfg("Mali-G1-Ultra", 0x13B5U);
    g_mock_vk_cfg.graphics_qfam = 1;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_SYSVK);
    assert(wlgpu_has_ubwc() == 0);
    assert(wlgpu_has_drm_mod() == 1);
    assert(wlgpu_has_afbc() == 0);
    assert(g_mock_vk_cfg.used_loader_gipa > 0 && g_mock_vk_cfg.used_icd_gipa == 0);
    assert(g_mock_vk_cfg.selected_qfam == 1);
    assert(g_mock_vk_cfg.enabled_queue_foreign == 1);
    assert(g_mock_vk_cfg.ahb_test_calls == 1);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* Mode 2A also succeeds when VK_EXT_queue_family_foreign is not advertised */
    reset_cfg("Mali-G1-Ultra", 0x13B5U);
    g_mock_vk_cfg.has_queue_foreign = 0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
    assert(g_mock_vk_cfg.enabled_queue_foreign == 0);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* 8. Mode 2A fail-closed checks: missing drm_mod (no Mode 2B), missing dmabuf, missing LINEAR, AHB fail, API < 1.1 */
    reset_cfg("Mali-G715", 0x13B5U);
    g_mock_vk_cfg.has_drm_mod = 0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 0);
    assert(wlgpu_available() == 0 && strstr(wlgpu_last_error(), "drm_mod=0") != NULL);
    assert_zero_leaks();

    reset_cfg("Mali-G715", 0x13B5U);
    g_mock_vk_cfg.has_dmabuf = 0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 0);
    assert(wlgpu_available() == 0 && strstr(wlgpu_last_error(), "dmabuf=0") != NULL);
    assert_zero_leaks();

    reset_cfg("Mali-G715", 0x13B5U);
    g_mock_vk_cfg.has_linear_mod = 0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 0);
    assert(wlgpu_available() == 0 && strstr(wlgpu_last_error(), "LINEAR") != NULL);
    assert_zero_leaks();

    reset_cfg("Mali-G715", 0x13B5U);
    g_mock_vk_cfg.ahb_alloc_rc = VK_ERROR_INVALID_EXTERNAL_HANDLE;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 0);
    assert(wlgpu_available() == 0 && strstr(wlgpu_last_error(), "AHB") != NULL);
    assert_zero_leaks();

    reset_cfg("OldVulkan10", 0x13B5U);
    g_mock_vk_cfg.inst_api_version = VK_API_VERSION_1_0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 0);
    assert(wlgpu_available() == 0 && strstr(wlgpu_last_error(), "1.1") != NULL);
    assert_zero_leaks();

    /* 9. Mode 2A without optional sync_fd extensions succeeds with has_sync_fd() == 0 */
    reset_cfg("Mali-JM", 0x13B5U);
    g_mock_vk_cfg.has_fence_fd = 0;
    g_mock_vk_cfg.has_sem_fd = 0;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
    assert(wlgpu_driver_mode() == WLGPU_MODE_SYSVK);
    assert(wlgpu_has_sync_fd() == 0);
    wlgpu_shutdown();
    assert_zero_leaks();

    /* 10. Backward-compatible wlgpu_init() & invalid target_mode */
    assert(wlgpu_init(NULL) == 0 && wlgpu_available() == 0);
    assert(wlgpu_init_target(NULL, 99) == 0 && wlgpu_last_error()[0] != '\0');
    reset_cfg("Turnip Adreno 750", 0x5143U);
    assert(wlgpu_init(turnip_so) == 1 && wlgpu_driver_mode() == WLGPU_MODE_TURNIP);

    /* 11. wlgpu_probe_system_vulkan(): zero g_vk mutation, sanitized single-line output, clean teardown */
    {
        char pbuf[512];
        snprintf(g_mock_vk_cfg.device_name, sizeof(g_mock_vk_cfg.device_name), "Mali-G1-Ultra\n\t=bad|gpu");
        g_mock_vk_cfg.driver_version = 0x2a00b;
        g_mock_vk_cfg.has_fence_fd = 1;
        g_mock_vk_cfg.has_sem_fd = 1;
        g_mock_vk_cfg.sync_exportable = 1;
        g_mock_vk_cfg.sync_importable = 1;
        int inst_before = g_mock_vk_cfg.live_inst;
        assert(wlgpu_probe_system_vulkan(pbuf, sizeof(pbuf)) == 1);
        assert(strchr(pbuf, '\n') == NULL && strchr(pbuf, '\r') == NULL && strchr(pbuf, '\t') == NULL);
        assert(strstr(pbuf, "dev=Mali-G1-Ultra -bad-gpu ") != NULL);
        assert(strstr(pbuf, "api=1.3.296 ") != NULL);
        assert(strstr(pbuf, "drv=0x2a00b ") != NULL);
        assert(strstr(pbuf, "mem_fd=1 dmabuf=1 drm_mod=1 ahb=1 fence_fd=1 sem_fd=1 sync_fd=1 lin_mod=1") != NULL);
        /* g_vk state untouched & temporary VkInstance destroyed */
        assert(wlgpu_available() == 1 && wlgpu_driver_mode() == WLGPU_MODE_TURNIP);
        assert(g_mock_vk_cfg.live_inst == inst_before);

        /* Probe with missing drm_mod/sync_fd */
        g_mock_vk_cfg.has_drm_mod = 0;
        g_mock_vk_cfg.sync_exportable = 0;
        assert(wlgpu_probe_system_vulkan(pbuf, sizeof(pbuf)) == 1);
        assert(strstr(pbuf, "drm_mod=0") != NULL && strstr(pbuf, "sync_fd=0") != NULL && strstr(pbuf, "lin_mod=0") != NULL);
        assert(g_mock_vk_cfg.live_inst == inst_before);

        /* Probe error path */
        g_wlgpu_test_sysvk_path = "/nonexistent/libvulkan.so";
        assert(wlgpu_probe_system_vulkan(pbuf, sizeof(pbuf)) == 0);
        assert(strcmp(pbuf, "err=dlopen_failed") == 0);
        g_wlgpu_test_sysvk_path = mock_src;
    }

    wlgpu_shutdown();
    assert_zero_leaks();

    /* 12. Linux < 6.0 kernel release parser & wlgpu_needs_guest_present_sync() capability flag */
    assert(wlgpu_kernel_release_is_pre6("1.0") == 1);
    assert(wlgpu_kernel_release_is_pre6("4.14.186") == 1);
    assert(wlgpu_kernel_release_is_pre6("4.19.157") == 1);
    assert(wlgpu_kernel_release_is_pre6("5.4.210-android11") == 1);
    assert(wlgpu_kernel_release_is_pre6("5.10.198-android12-9-00001-g123456") == 1);
    assert(wlgpu_kernel_release_is_pre6("5.15.148-android13") == 1);
    assert(wlgpu_kernel_release_is_pre6("6.0") == 0);
    assert(wlgpu_kernel_release_is_pre6("6.0.0") == 0);
    assert(wlgpu_kernel_release_is_pre6("6.1.75-android14") == 0);
    assert(wlgpu_kernel_release_is_pre6("6.6.30") == 0);
    assert(wlgpu_kernel_release_is_pre6("10.0.1") == 0);
    assert(wlgpu_kernel_release_is_pre6(NULL) == 0);
    assert(wlgpu_kernel_release_is_pre6("") == 0);
    assert(wlgpu_kernel_release_is_pre6(" 5.10") == 0);
    assert(wlgpu_kernel_release_is_pre6("5a") == 0);
    assert(wlgpu_kernel_release_is_pre6("6a") == 0);
    assert(wlgpu_kernel_release_is_pre6("invalid") == 0);
    assert(wlgpu_kernel_release_is_pre6("-5.10") == 0);
    assert(wlgpu_kernel_release_is_pre6("5") == 0);
    assert(wlgpu_kernel_release_is_pre6("5.") == 0);
    assert(wlgpu_kernel_release_is_pre6("5.abc") == 0);
    assert(wlgpu_kernel_release_is_pre6("0.9.0") == 0);
    assert(wlgpu_kernel_release_is_pre6("99999999999999999999.1") == 0);

    assert(wlgpu_needs_guest_present_sync() == 0);
    reset_cfg("Turnip Adreno 750", 0x5143U);
    g_vk_test_needs_guest_sync = 0;
    assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_needs_guest_present_sync() == 0);
    wlgpu_present_set_sync_state(1);
    assert(wlgpu_has_sync_fd() == (WLGPU_SYNC_FD_CAP | WLGPU_SYNC_EXPORT_OK));
    wlgpu_present_set_sync_state(-1);
    assert(wlgpu_has_sync_fd() == (WLGPU_SYNC_FD_CAP | WLGPU_SYNC_POLL_FALLBK));
    wlgpu_shutdown();
    assert(wlgpu_needs_guest_present_sync() == 0);

    g_vk_test_needs_guest_sync = 1;
    assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_needs_guest_present_sync() == 1);
    wlgpu_shutdown();
    assert(wlgpu_needs_guest_present_sync() == 0);

    reset_cfg("Mali-G1-Ultra", 0x13B5U);
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
    assert(wlgpu_needs_guest_present_sync() == 1);
    wlgpu_shutdown();
    assert(wlgpu_needs_guest_present_sync() == 0);
    g_vk_test_needs_guest_sync = 0;
    assert_zero_leaks();

    /* 13. Non-fatal dma_heap linear dmabuf import capability flag (WLGPU_CAP_DMAHEAP_IMPORT) */
    assert(wlgpu_has_dmaheap_import() == 0);
    reset_cfg("Turnip Adreno 750", 0x5143U);
    g_vk_test_dmaheap_import = 0;
    assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_has_dmaheap_import() == 0);
    wlgpu_shutdown();
    assert(wlgpu_has_dmaheap_import() == 0);

    g_vk_test_dmaheap_import = 1;
    assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_has_dmaheap_import() == 1);
    wlgpu_shutdown();
    assert(wlgpu_has_dmaheap_import() == 0);

    reset_cfg("Mali-G1-Ultra", 0x13B5U);
    g_vk_test_dmaheap_import = 1;
    assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
    assert(wlgpu_available() == 1);
    assert(wlgpu_has_dmaheap_import() == 1);
    wlgpu_shutdown();
    assert(wlgpu_has_dmaheap_import() == 0);
    g_vk_test_dmaheap_import = 0;
    assert_zero_leaks();

    /* 14. Phase A: AHB AFBC (ahb_need_cpu_read) & avoid_sync_sem_import across SysVk/Turnip/PanVK */
    {
        const uint64_t gpu_only_usage =
            AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
        const uint64_t cpu_read_usage = gpu_only_usage | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;

        /* 13a. SysVk pure GPU AHB self-test passes -> ahb_need_cpu_read=0, AFBC enabled */
        reset_cfg("Mali-G925-Immortalis MC16", 0x13B5U);
        assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
        assert(g_vk.avoid_sync_sem_import == 0);
        assert(g_vk.ahb_need_cpu_read == 0);
        assert(g_mock_vk_cfg.ahb_test_calls == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == gpu_only_usage);
        struct gpu_slot slot;
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 128, 64) == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == gpu_only_usage);
        assert(slot.vk != NULL && slot.vk->wait_src != VK_NULL_HANDLE && slot.vk->wait_sf != VK_NULL_HANDLE);
        assert(g_mock_vk_cfg.live_sem == 2 && g_mock_vk_cfg.live_fence == 1);
        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 13b. SysVk pure GPU AHB self-test fails -> safe fallback to CPU_READ_OFTEN */
        reset_cfg("Mali-G925-Immortalis MC16", 0x13B5U);
        g_mock_vk_cfg.reject_gpu_only_ahb = 1;
        assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
        assert(g_vk.avoid_sync_sem_import == 0);
        assert(g_vk.ahb_need_cpu_read == 1);
        assert(g_mock_vk_cfg.ahb_test_calls == 2);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 128, 64) == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 13c. Turnip stays ahb_need_cpu_read=1, avoid_sync_sem_import=0 */
        reset_cfg("Turnip Adreno (TM) 750", 0x5143U);
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_vk.avoid_sync_sem_import == 0);
        assert(g_vk.ahb_need_cpu_read == 1);
        assert(g_mock_vk_cfg.ahb_test_calls == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        assert(g_mock_vk_cfg.live_sem == 2);
        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 13d. PanVK sets avoid_sync_sem_import=1, ahb_need_cpu_read=1, allocates 0 unused sync sems */
        reset_cfg("Mali-G925-Immortalis MC16", 0x13B5U);
        assert(wlgpu_init_target(panvk_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_vk.avoid_sync_sem_import == 1);
        assert(g_vk.ahb_need_cpu_read == 1);
        assert(g_mock_vk_cfg.ahb_test_calls == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);
        assert(g_mock_vk_cfg.last_ahb_usage == cpu_read_usage);
        assert(slot.vk != NULL && slot.vk->wait_src == VK_NULL_HANDLE && slot.vk->wait_sf == VK_NULL_HANDLE);
        assert(g_mock_vk_cfg.live_sem == 0 && g_mock_vk_cfg.live_fence == 1);
        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();
    }

    /* 14. Phase A: PanVK sync_file FD-leak shield, lock-free wait, acquire barrier fix, & one-shot warnings */
    {
        /* 14a. PanVK shield: waits outside g_vk_lock, closes both fds, 0 importSemaphoreFd calls, barrier fix */
        reset_cfg("Mali-G925-Immortalis MC16", 0x13B5U);
        g_mock_vk_cfg.graphics_qfam = 1;
        g_wlgpu_test_sem_import_warn_count = 0;
        g_wlgpu_test_fence_fd_warn_count = 0;
        assert(wlgpu_init_target(panvk_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        struct gpu_slot slot;
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);
        struct wlgpu_buf buf;
        memset(&buf, 0, sizeof(buf));
        buf.w = 64; buf.h = 64; buf.dmabuf_fd = -1;
        buf.img = (VkImage)(uintptr_t)0x1234U;

        int sf_fd = make_signaled_pipe_rfd(NULL);
        int src_fd = make_signaled_pipe_rfd(NULL);
        int orig_sf_fd = sf_fd, orig_src_fd = src_fd;
        int acq_fd = 99, need_wait = 1;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(sf_fd == -1 && src_fd == -1);
        assert(fcntl(orig_sf_fd, F_GETFD) == -1 && errno == EBADF);
        assert(fcntl(orig_src_fd, F_GETFD) == -1 && errno == EBADF);
        assert(g_mock_vk_cfg.import_sem_calls == 0);
        assert(g_mock_vk_cfg.last_wait_sem_count == 0);
        assert(g_mock_vk_cfg.queue_submit_calls == 1);
        assert(g_mock_vk_cfg.get_fence_fd_calls == 1);
        assert(need_wait == 0 && acq_fd == -1);
        assert(g_wlgpu_test_sem_import_warn_count == 0 && g_wlgpu_test_fence_fd_warn_count == 0);
        /* External queue acquire barrier must specify VK_ACCESS_TRANSFER_READ_BIT */
        assert(g_mock_vk_cfg.last_bar_count == 2);
        assert(g_mock_vk_cfg.last_bar0.srcQueueFamilyIndex == VK_QUEUE_FAMILY_EXTERNAL);
        assert(g_mock_vk_cfg.last_bar0.dstQueueFamilyIndex == 1U);
        assert(g_mock_vk_cfg.last_bar0.dstAccessMask == VK_ACCESS_TRANSFER_READ_BIT);
        assert(g_mock_vk_cfg.last_bar1.dstAccessMask == VK_ACCESS_TRANSFER_WRITE_BIT);

        /* 14b. PanVK lock-free wait proof: g_vk_lock is NOT held while polling src_sync_fd */
        g_mock_vk_cfg.queue_submit_calls = 0;
        int pfd[2];
        assert(pipe(pfd) == 0);
        int unsig_sf = -1;
        int unsig_src = pfd[0];
        int orig_unsig_src = unsig_src;
        struct lock_free_wait_ctx lctx = { .wake_wfd = pfd[1], .lock_free_proved = 0 };
        pthread_t th;
        assert(pthread_create(&th, NULL, lock_free_wait_thread, &lctx) == 0);
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &unsig_sf, &unsig_src, &acq_fd, &need_wait) == 1);
        assert(pthread_join(th, NULL) == 0);
        close(pfd[1]);
        assert(lctx.lock_free_proved == 1);
        assert(unsig_src == -1 && fcntl(orig_unsig_src, F_GETFD) == -1 && errno == EBADF);
        assert(g_mock_vk_cfg.import_sem_calls == 0);
        assert(g_mock_vk_cfg.queue_submit_calls == 1);

        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 14c. SysVk async import_temp_sync_sem path + one-shot import & fence-fd failure warnings */
        reset_cfg("Mali-G925-Immortalis MC16", 0x13B5U);
        g_wlgpu_test_sem_import_warn_count = 0;
        g_wlgpu_test_fence_fd_warn_count = 0;
        assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);

        /* Normal async path imports both sync_file fds */
        sf_fd = make_signaled_pipe_rfd(NULL);
        src_fd = make_signaled_pipe_rfd(NULL);
        orig_sf_fd = sf_fd; orig_src_fd = src_fd;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(sf_fd == -1 && src_fd == -1);
        assert(fcntl(orig_sf_fd, F_GETFD) == -1 && errno == EBADF);
        assert(fcntl(orig_src_fd, F_GETFD) == -1 && errno == EBADF);
        assert(g_mock_vk_cfg.import_sem_calls == 2);
        assert(g_mock_vk_cfg.last_wait_sem_count == 2);
        assert(g_mock_vk_cfg.last_bar0.dstAccessMask == VK_ACCESS_TRANSFER_READ_BIT);
        assert(need_wait == 0 && g_wlgpu_test_sem_import_warn_count == 0 && g_wlgpu_test_fence_fd_warn_count == 0);

        /* Unexpected vkImportSemaphoreFdKHR failure: CPU fallback closes fds + one-shot warning */
        g_mock_vk_cfg.import_sem_rc = VK_ERROR_INVALID_EXTERNAL_HANDLE;
        sf_fd = make_signaled_pipe_rfd(NULL);
        src_fd = make_signaled_pipe_rfd(NULL);
        orig_sf_fd = sf_fd; orig_src_fd = src_fd;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(sf_fd == -1 && src_fd == -1);
        assert(fcntl(orig_sf_fd, F_GETFD) == -1 && errno == EBADF);
        assert(fcntl(orig_src_fd, F_GETFD) == -1 && errno == EBADF);
        assert(g_mock_vk_cfg.last_wait_sem_count == 0);
        assert(g_wlgpu_test_sem_import_warn_count == 1);

        /* Second failure must stay one-shot (no log spam) */
        src_fd = make_signaled_pipe_rfd(NULL);
        orig_src_fd = src_fd;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(src_fd == -1 && fcntl(orig_src_fd, F_GETFD) == -1 && errno == EBADF);
        assert(g_wlgpu_test_sem_import_warn_count == 1);

        /* Unexpected vkGetFenceFdKHR failure: resets acq_fd=-1, sets need_wait=1, one-shot warning */
        g_mock_vk_cfg.import_sem_rc = VK_SUCCESS;
        g_mock_vk_cfg.get_fence_fd_rc = VK_ERROR_DEVICE_LOST;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(need_wait == 1 && acq_fd == -1);
        assert(g_wlgpu_test_fence_fd_warn_count == 1);
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(g_wlgpu_test_fence_fd_warn_count == 1);

        /* Resetting sync cache re-arms both one-shot warnings */
        wlgpu_present_reset_sync_cache();
        g_mock_vk_cfg.import_sem_rc = VK_ERROR_INVALID_EXTERNAL_HANDLE;
        src_fd = make_signaled_pipe_rfd(NULL);
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(g_wlgpu_test_sem_import_warn_count == 2 && g_wlgpu_test_fence_fd_warn_count == 2);

        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 14d. Turnip keeps normal async vkImportSemaphoreFdKHR path + acquire barrier fix */
        reset_cfg("Turnip Adreno (TM) 750", 0x5143U);
        g_wlgpu_test_sem_import_warn_count = 0;
        g_wlgpu_test_fence_fd_warn_count = 0;
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);
        sf_fd = make_signaled_pipe_rfd(NULL);
        src_fd = make_signaled_pipe_rfd(NULL);
        orig_sf_fd = sf_fd; orig_src_fd = src_fd;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 1);
        assert(sf_fd == -1 && src_fd == -1);
        assert(fcntl(orig_sf_fd, F_GETFD) == -1 && errno == EBADF);
        assert(fcntl(orig_src_fd, F_GETFD) == -1 && errno == EBADF);
        assert(g_mock_vk_cfg.import_sem_calls == 2);
        assert(g_mock_vk_cfg.last_wait_sem_count == 2);
        assert(g_mock_vk_cfg.last_bar0.dstAccessMask == VK_ACCESS_TRANSFER_READ_BIT);
        assert(need_wait == 0 && g_wlgpu_test_sem_import_warn_count == 0 && g_wlgpu_test_fence_fd_warn_count == 0);
        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* 14e. Rate-limited dmabuf import & one-shot beginCommandBuffer/queueSubmit LOGW diagnostics */
        reset_cfg("Turnip Adreno (TM) 750", 0x5143U);
        g_wlgpu_test_dmabuf_import_warn_count = 0;
        g_wlgpu_test_begin_cmd_warn_count = 0;
        g_wlgpu_test_submit_warn_count = 0;
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);

        /* 1..4 logged, 5..7 suppressed, 8 logged */
        for (int i = 0; i < 8; i++) {
            int dfd = make_signaled_pipe_rfd(NULL);
            assert(wlgpu_import_dmabuf(dfd, 64, 64, 0, 256, 0x12345678U /* bad fmt */, WLGPU_MOD_LINEAR) == NULL);
        }
        assert(g_wlgpu_test_dmabuf_import_warn_count == 5);

        /* bindImageMemory failure also triggers rate-limited warning & closes/frees cleanly */
        g_wlgpu_test_dmabuf_import_warn_count = 0;
        wlgpu_shutdown();
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        g_mock_vk_cfg.bind_img_mem_rc = VK_ERROR_INITIALIZATION_FAILED;
        {
            int dfd = make_signaled_pipe_rfd(NULL);
            assert(wlgpu_import_dmabuf(dfd, 64, 64, 0, 256, DRM_FORMAT_ARGB8888, WLGPU_MOD_LINEAR) == NULL);
            assert(g_wlgpu_test_dmabuf_import_warn_count == 1);
        }
        g_mock_vk_cfg.bind_img_mem_rc = VK_SUCCESS;

        /* beginCommandBuffer and queueSubmit failures emit one-shot warnings & re-arm on reset */
        memset(&slot, 0, sizeof(slot));
        assert(slot_ensure(&slot, 64, 64) == 1);
        g_mock_vk_cfg.begin_cb_rc = VK_ERROR_INITIALIZATION_FAILED;
        sf_fd = -1; src_fd = -1; acq_fd = -1; need_wait = 1;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 0);
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 0);
        assert(g_wlgpu_test_begin_cmd_warn_count == 1);

        g_mock_vk_cfg.begin_cb_rc = VK_SUCCESS;
        g_mock_vk_cfg.queue_submit_rc = VK_ERROR_DEVICE_LOST;
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 0);
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 0);
        assert(g_wlgpu_test_submit_warn_count == 1);

        wlgpu_present_reset_sync_cache();
        assert(wlgpu_test_record_and_submit_blit(&slot, &buf, 0, 0, 64, 64, 64, 64,
                                                 &sf_fd, &src_fd, &acq_fd, &need_wait) == 0);
        assert(g_wlgpu_test_submit_warn_count == 2);
        g_mock_vk_cfg.queue_submit_rc = VK_SUCCESS;

        /* 14f. Real wlgpu_present_rect[_try] opaque_override reaches commit_sc_slot & stream stage without mutating buf->opaque */
        {
            struct wlgpu_win gw;
            memset(&gw, 0, sizeof(gw));
            pthread_mutex_init(&gw.lock, NULL);
            gw.cur_slot = -1;
            gw.last_slot = -1;
            for (int i = 0; i < GPU_SLOTS; i++) {
                gw.slots[i].blit_done_fd = -1;
                gw.slots[i].stream_acq_fd = -1;
                gw.slots[i].sf_rel_fd = -1;
            }
            ANativeWindow dummy_nw = { 1 };
            buf.opaque = 0;
            g_test_present_enabled = 1;
            g_test_present_stream = 0;
            g_test_commit_count = 0;
            g_test_stage_count = 0;
            g_test_last_commit_opaque = -1;
            g_test_last_stage_opaque = -1;

            int done_fd = -1;
            assert(wlgpu_present_rect(&gw, 0, &dummy_nw, 0, 0, 64, 64, 1000, 60.0f, 0,
                                      0, 0, 0, 0, &buf, &done_fd) == 1);
            assert(g_test_commit_count == 1 && g_test_last_commit_opaque == 0 && buf.opaque == 0);

            assert(wlgpu_present_rect_try(&gw, 0, &dummy_nw, 0, 0, 64, 64, 1000, 60.0f, 1,
                                          0, 0, 0, 0, &buf, 3, &done_fd) == 1);
            assert(g_test_commit_count == 2 && g_test_last_commit_opaque == 1 && buf.opaque == 0);

            /* Stream sink path also receives eff_opaque without mutating buf.opaque */
            g_test_present_stream = 1;
            assert(wlgpu_present_rect_try(&gw, 0, &dummy_nw, 0, 0, 64, 64, 1000, 60.0f, 1,
                                          0, 0, 0, 0, &buf, 3, &done_fd) == 1);
            assert(g_test_stage_count == 1 && g_test_last_stage_opaque == 1 && buf.opaque == 0);

            /* Inherently opaque buffer stays opaque even when opaque_override=0 */
            buf.opaque = 1;
            assert(wlgpu_present_rect(&gw, 0, &dummy_nw, 0, 0, 64, 64, 1000, 60.0f, 0,
                                      0, 0, 0, 0, &buf, &done_fd) == 1);
            assert(g_test_stage_count == 2 && g_test_last_stage_opaque == 1);

            buf.opaque = 0;
            g_test_present_stream = 0;
            g_test_present_enabled = 0;
            for (int i = 0; i < GPU_SLOTS; i++) {
                slot_free_ahb(&gw.slots[i]);
                wlgpu_slot_destroy_vk(&gw.slots[i]);
            }
            pthread_mutex_destroy(&gw.lock);
        }

        slot_free_ahb(&slot);
        wlgpu_slot_destroy_vk(&slot);
        wlgpu_shutdown();
        assert_zero_leaks();
    }

    /* 15. Android 10 (API 29) hwstub call_once shim & API-gated RTLD_GLOBAL preload policy */
    {
        /* 15a. Policy helper: API < 30 -> RTLD_NOW|RTLD_GLOBAL; API >= 30 or <= 0 -> RTLD_NOW|RTLD_LOCAL */
        assert(wlgpu_hwstub_dlopen_flags(28) == (RTLD_NOW | RTLD_GLOBAL));
        assert(wlgpu_hwstub_dlopen_flags(29) == (RTLD_NOW | RTLD_GLOBAL));
        assert(wlgpu_hwstub_dlopen_flags(30) == (RTLD_NOW | RTLD_LOCAL));
        assert(wlgpu_hwstub_dlopen_flags(31) == (RTLD_NOW | RTLD_LOCAL));
        assert(wlgpu_hwstub_dlopen_flags(35) == (RTLD_NOW | RTLD_LOCAL));
        assert(wlgpu_hwstub_dlopen_flags(0) == (RTLD_NOW | RTLD_LOCAL));
        assert(wlgpu_hwstub_dlopen_flags(-1) == (RTLD_NOW | RTLD_LOCAL));

        /* 15b. Direct hwstub.c symbol tests (hw_get_module + single/multi-threaded call_once) */
        const char *hwstub_so = "build/host/libhardware_host.so";
        void *hw = dlopen(hwstub_so, RTLD_NOW | RTLD_LOCAL);
        assert(hw != NULL);
        int (*fn_hw_get_module)(const char *, const void **) =
            (int (*)(const char *, const void **))dlsym(hw, "hw_get_module");
        void (*fn_call_once)(pthread_once_t *, void (*)(void)) =
            (void (*)(pthread_once_t *, void (*)(void)))dlsym(hw, "call_once");
        assert(fn_hw_get_module != NULL);
        assert(fn_call_once != NULL);

        const void *mod = (const void *)(uintptr_t)0xdeadbeefU;
        assert(fn_hw_get_module("gralloc", &mod) == -ENOENT);
        assert(mod == NULL);
        assert(fn_hw_get_module("gralloc", NULL) == -ENOENT);

        g_hwstub_once_seq_calls = 0;
        pthread_once_t seq_flag = PTHREAD_ONCE_INIT;
        fn_call_once(NULL, hwstub_once_seq_cb);
        fn_call_once(&seq_flag, NULL);
        assert(g_hwstub_once_seq_calls == 0);
        for (int i = 0; i < 8; i++) {
            fn_call_once(&seq_flag, hwstub_once_seq_cb);
        }
        assert(g_hwstub_once_seq_calls == 1);

        g_hwstub_once_mt_calls = 0;
        pthread_once_t mt_flag = PTHREAD_ONCE_INIT;
        struct hwstub_once_mt_ctx mctx = {
            .fn_call_once = fn_call_once,
            .flag = &mt_flag,
            .cb = hwstub_once_mt_cb,
            .mu = PTHREAD_MUTEX_INITIALIZER,
            .cv = PTHREAD_COND_INITIALIZER,
            .ready = 0,
            .go = 0,
            .nthreads = 8,
        };
        pthread_t ths[8];
        for (int i = 0; i < 8; i++) {
            assert(pthread_create(&ths[i], NULL, hwstub_once_worker, &mctx) == 0);
        }
        for (int i = 0; i < 8; i++) {
            assert(pthread_join(ths[i], NULL) == 0);
        }
        assert(g_hwstub_once_mt_calls == 1);

        g_hwstub_once_alt_calls = 0;
        pthread_once_t alt_flag = PTHREAD_ONCE_INIT;
        fn_call_once(&alt_flag, hwstub_once_alt_cb);
        fn_call_once(&alt_flag, hwstub_once_alt_cb);
        assert(g_hwstub_once_alt_calls == 1);
        assert(dlclose(hw) == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") == NULL);

        /* 15c. End-to-end wlgpu_vk.c preload/teardown/reload lifecycle across SysVk, API 30, and API 29 */
        g_wlgpu_test_hwstub_path = hwstub_so;

        /* SysVk & probe NEVER preload libhardware.so, even on API 29 */
        g_wlgpu_test_api_level = 29;
        g_wlgpu_test_hwstub_dlopen_count = 0;
        g_wlgpu_test_hwstub_dlopen_last_flags = 0;
        g_wlgpu_test_hwstub_dlclose_count = 0;
        reset_cfg("Mali-G1-Ultra", 0x13B5U);
        assert(wlgpu_init_target(NULL, WLGPU_TARGET_SYSVK) == 1);
        {
            char pbuf[256];
            assert(wlgpu_probe_system_vulkan(pbuf, sizeof(pbuf)) == 1);
        }
        assert(g_wlgpu_test_hwstub_dlopen_count == 0);
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") == NULL);
        wlgpu_shutdown();
        assert_zero_leaks();

        /* API >= 30 Custom ICD: RTLD_LOCAL, symmetric dlopen/dlclose across reload */
        g_wlgpu_test_api_level = 30;
        g_wlgpu_test_hwstub_dlopen_count = 0;
        g_wlgpu_test_hwstub_dlopen_last_flags = 0;
        g_wlgpu_test_hwstub_dlclose_count = 0;
        reset_cfg("Turnip Adreno (TM) 750", 0x5143U);
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_wlgpu_test_hwstub_dlopen_count == 1);
        assert(g_wlgpu_test_hwstub_dlopen_last_flags == (RTLD_NOW | RTLD_LOCAL));
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") == NULL);
        wlgpu_shutdown();
        assert(g_wlgpu_test_hwstub_dlclose_count == 1);
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_wlgpu_test_hwstub_dlopen_count == 2);
        wlgpu_shutdown();
        assert(g_wlgpu_test_hwstub_dlclose_count == 2);
        assert_zero_leaks();

        /* API 29 Custom ICD dlopen failure: RTLD_GLOBAL attempted, cleanly unloaded on failure */
        g_wlgpu_test_api_level = 29;
        g_wlgpu_test_hwstub_dlopen_count = 0;
        g_wlgpu_test_hwstub_dlopen_last_flags = 0;
        g_wlgpu_test_hwstub_dlclose_count = 0;
        assert(wlgpu_init_target(elf16k, WLGPU_TARGET_CUSTOM_ICD) == 0);
        assert(g_wlgpu_test_hwstub_dlopen_count == 1);
        assert(g_wlgpu_test_hwstub_dlopen_last_flags == (RTLD_NOW | RTLD_GLOBAL));
        assert(g_wlgpu_test_hwstub_dlclose_count == 1);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") == NULL);

        /* API 29 Custom ICD success: RTLD_GLOBAL exposes symbols, stays pinned across shutdown/reload */
        g_wlgpu_test_hwstub_dlopen_count = 0;
        g_wlgpu_test_hwstub_dlopen_last_flags = 0;
        g_wlgpu_test_hwstub_dlclose_count = 0;
        reset_cfg("Turnip Adreno (TM) 650", 0x5143U);
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_wlgpu_test_hwstub_dlopen_count == 1);
        assert(g_wlgpu_test_hwstub_dlopen_last_flags == (RTLD_NOW | RTLD_GLOBAL));
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") != NULL);
        wlgpu_shutdown();
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") != NULL);
        /* Re-init after shutdown reuses the global pin without extra dlopen churn */
        assert(wlgpu_init_target(turnip_so, WLGPU_TARGET_CUSTOM_ICD) == 1);
        assert(g_wlgpu_test_hwstub_dlopen_count == 1);
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert(dlsym(RTLD_DEFAULT, "hw_get_module") != NULL);
        wlgpu_shutdown();
        assert(g_wlgpu_test_hwstub_dlclose_count == 0);
        assert_zero_leaks();

        /* Release test pin & verify reset is idempotent (note: glibc marks a DSO nodelete
         * once the main executable resolves a symbol from it via dlsym(RTLD_DEFAULT), so we
         * verify handle release via dlclose_count rather than asserting glibc unmaps it). */
        wlgpu_test_reset_hw_pin();
        assert(g_wlgpu_test_hwstub_dlclose_count == 1);
        wlgpu_test_reset_hw_pin();
        assert(g_wlgpu_test_hwstub_dlclose_count == 1);
        g_wlgpu_test_hwstub_path = NULL;
        g_wlgpu_test_api_level = 30;
    }

    unlink(elf4k); unlink(elf16k); unlink(elf2k); unlink(elf_mis);
    unlink(elf_np2); unlink(elf_noload); unlink(non_elf);
    unlink(turnip_so); unlink(panvk_so); unlink(custom_so);
    rmdir(tmp_dir);

    printf("wlgpu_vk_mode_test: all checks passed\n");
    return 0;
}

#endif /* MOCK_VK_SO */
