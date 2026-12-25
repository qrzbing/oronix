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
    int ahb_test_calls;
};

#ifdef MOCK_VK_SO

extern struct mock_vk_cfg g_mock_vk_cfg;

static int g_dummy_inst_obj;
static int g_dummy_pd_obj;
static int g_dummy_dev_obj;
static int g_dummy_queue_obj;
static int g_dummy_pool_obj;
static int g_dummy_img_obj;
static int g_dummy_mem_obj;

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
    return VK_SUCCESS;
}

static VkResult m_get_mem_fd_props(VkDevice dev, VkExternalMemoryHandleTypeFlags ht, int fd, VkMemoryFdPropertiesKHR *p) {
    (void)dev; (void)ht; (void)fd;
    p->memoryTypeBits = 1;
    return VK_SUCCESS;
}

static VkResult m_get_ahb_props(VkDevice dev, const struct AHardwareBuffer *ahb, VkAndroidHardwareBufferPropertiesANDROID *p) {
    (void)dev; (void)ahb;
    g_mock_vk_cfg.ahb_test_calls++;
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

static VkResult m_noop_ok(void) { return VK_SUCCESS; }
static void m_noop_void(void) {}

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
    if (strcmp(name, "vkAllocateCommandBuffers") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkFreeCommandBuffers") == 0) return (PFN_vkVoidFunction)m_noop_void;
    if (strcmp(name, "vkBeginCommandBuffer") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkEndCommandBuffer") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkCmdPipelineBarrier") == 0) return (PFN_vkVoidFunction)m_noop_void;
    if (strcmp(name, "vkCmdBlitImage") == 0) return (PFN_vkVoidFunction)m_noop_void;
    if (strcmp(name, "vkQueueSubmit") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkQueueWaitIdle") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkCreateFence") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkDestroyFence") == 0) return (PFN_vkVoidFunction)m_noop_void;
    if (strcmp(name, "vkResetFences") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkWaitForFences") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkGetFenceFdKHR") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkCreateSemaphore") == 0) return (PFN_vkVoidFunction)m_noop_ok;
    if (strcmp(name, "vkDestroySemaphore") == 0) return (PFN_vkVoidFunction)m_noop_void;
    if (strcmp(name, "vkImportSemaphoreFdKHR") == 0) return (PFN_vkVoidFunction)m_noop_ok;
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

struct mock_vk_cfg g_mock_vk_cfg;
static int g_live_ahbs = 0;
static int g_test_sync_state = 1;

/* Stubs required by wlgpu_vk.c on host */
struct AHardwareBuffer { int dummy; };
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **outBuffer) {
    if (!desc || !outBuffer) return -1;
    AHardwareBuffer *b = calloc(1, sizeof(*b));
    assert(b != NULL);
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
void wlgpu_sc_ext_init(void) {}
void wlgpu_present_reset_sync_cache(void) { g_test_sync_state = 0; }
void wlgpu_present_set_sync_state(int state) { g_test_sync_state = state; }
int wlgpu_present_sync_state(void) { return g_test_sync_state; }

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
    assert(g_live_ahbs == 0);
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

    unlink(elf4k); unlink(elf16k); unlink(elf2k); unlink(elf_mis);
    unlink(elf_np2); unlink(elf_noload); unlink(non_elf);
    unlink(turnip_so); unlink(panvk_so); unlink(custom_so);
    rmdir(tmp_dir);

    printf("wlgpu_vk_mode_test: all checks passed\n");
    return 0;
}

#endif /* MOCK_VK_SO */
