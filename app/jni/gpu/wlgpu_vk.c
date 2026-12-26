/*
 * Host-side Vulkan + ASurfaceControl presenter for zwp_linux_dmabuf_v1.
 * Supports single-target initialization for:
 *   - Mode 1 (WLGPU_TARGET_CUSTOM_ICD): custom host Vulkan ICD (Adreno Turnip, Mali PanVK-kbase,
 *     or other third-party ICD) after dynamic sysconf(_SC_PAGESIZE) ELF PT_LOAD alignment check.
 *   - Mode 2A (WLGPU_TARGET_SYSVK): Android system libvulkan.so with VK_EXT_image_drm_format_modifier
 *     + DRM_FORMAT_MOD_LINEAR and 1x1 AHardwareBuffer import self-test.
 * Imports guest dma-buf fds (LINEAR + optional Turnip Qualcomm UBWC), blits to a 4-buffered
 * AHardwareBuffer using async sync_fd fences when supported, and submits via ASurfaceControl.
 *
 * shortcut: single-plane DRM_FORMAT_{X,A}{RGB,BGR}8888; requests CPU_READ_OFTEN on the
 * destination AHardwareBuffer for stubbed-gralloc custom ICDs (Turnip/PanVK) or SysVk fallback
 * so gralloc and stubbed ICDs agree on linear layout without private gralloc perform() calls;
 * Mode 2A SysVk probes pure GPU usage first to preserve native AFBC compression.
 */
#include "wlgpu_priv.h"
#include <ctype.h>
#include <elf.h>
#include <sys/stat.h>
#ifndef WLGPU_VK_HOST_TEST
#include <sys/utsname.h>
#ifdef __ANDROID__
#include <android/api-level.h>
#endif
#endif

#ifdef WLGPU_VK_HOST_TEST
const char *g_wlgpu_test_sysvk_path = NULL;
int g_vk_test_needs_guest_sync = 0;
int g_vk_test_dmaheap_import = 0;
int g_wlgpu_test_api_level = 30;
const char *g_wlgpu_test_hwstub_path = NULL;
int g_wlgpu_test_hwstub_dlopen_count = 0;
int g_wlgpu_test_hwstub_dlopen_last_flags = 0;
int g_wlgpu_test_hwstub_dlclose_count = 0;
int g_wlgpu_test_dmabuf_import_warn_count = 0;
#endif

static uint32_t g_dmabuf_import_warn_cnt;

static int should_log_dmabuf_import_err(void) {
    uint32_t n = __atomic_add_fetch(&g_dmabuf_import_warn_cnt, 1U, __ATOMIC_RELAXED);
    int emit = (n <= 4U) || ((n & (n - 1U)) == 0U);
#ifdef WLGPU_VK_HOST_TEST
    if (emit) __atomic_add_fetch(&g_wlgpu_test_dmabuf_import_warn_count, 1, __ATOMIC_RELAXED);
#endif
    return emit;
}

static char g_vk_err[256];
/* Leaf mutex protecting g_vk_err (never nested with g_lock or g_vk_lock). */
static pthread_mutex_t g_vk_err_lock = PTHREAD_MUTEX_INITIALIZER;

/* Atomic packed capability snapshot for lock-free reads from any thread (incl. under g_lock). */
#define WLGPU_CAP_READY            (1U << 0)
#define WLGPU_CAP_UBWC             (1U << 1)
#define WLGPU_CAP_DRM_MOD          (1U << 2)
#define WLGPU_CAP_SYNC_FD          (1U << 3)
#define WLGPU_CAP_MODE_SHIFT       4
#define WLGPU_CAP_NEEDS_GUEST_SYNC (1U << 7)
#define WLGPU_CAP_DMAHEAP_IMPORT   (1U << 8)
static uint32_t g_vk_caps;

struct wlgpu_vk_state g_vk;
static uint64_t g_next_ahb_uid;

/* Process-lifetime pin for RTLD_GLOBAL libhardware.so on Android API < 30 once a custom
 * Host ICD has actually loaded against it. Bionic does not add a DT_NEEDED parent edge
 * for symbols resolved from the global group (e.g. call_once@LIBC_R), so unmapping
 * libhardware.so after dlclose(vk_lib) could leave a dangling GOT entry if the ICD stays
 * resident (e.g. DF_1_NODELETE or TLS destructors). Remains NULL on API >= 30 and when
 * dlopen(custom_icd) fails before loading. */
static void *g_hw_global_pin;

int wlgpu_hwstub_dlopen_flags(int api_level) {
    if (api_level > 0 && api_level < 30) {
        return RTLD_NOW | RTLD_GLOBAL;
    }
    return RTLD_NOW | RTLD_LOCAL;
}

static int vk_device_api_level(void) {
#ifdef WLGPU_VK_HOST_TEST
    return g_wlgpu_test_api_level;
#elif defined(__ANDROID__)
    return android_get_device_api_level();
#else
    return 0;
#endif
}

#ifdef WLGPU_VK_HOST_TEST
void wlgpu_test_reset_hw_pin(void) {
    void *h = __atomic_exchange_n(&g_hw_global_pin, NULL, __ATOMIC_ACQ_REL);
    if (h) {
        dlclose(h);
        g_wlgpu_test_hwstub_dlclose_count++;
    }
}
#endif

/* Leaf mutex protecting Vulkan g_vk.pool / g_vk.queue / dmabuf import & free / slot Vk alloc.
 * NEVER acquire while holding g_lock; NEVER hold across AHardwareBuffer_allocate/release,
 * wait_sync_fd, vkWaitForFences, pick_slot, or ASurfaceTransaction_apply. */
static pthread_mutex_t g_vk_lock = PTHREAD_MUTEX_INITIALIZER;

void wlgpu_vk_lock(void) { pthread_mutex_lock(&g_vk_lock); }
void wlgpu_vk_unlock(void) { pthread_mutex_unlock(&g_vk_lock); }

static uint32_t find_mem_type(uint32_t bits) {
    for (uint32_t i = 0; i < g_vk.mp.memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static int format_mod_has_features(PFN_vkGetPhysicalDeviceFormatProperties2 gfp2,
                                   VkFormat fmt, uint64_t mod, VkFormatFeatureFlags need) {
    if (!gfp2) return 0;
    VkDrmFormatModifierPropertiesListEXT ml = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT,
        .drmFormatModifierCount = 0,
        .pDrmFormatModifierProperties = NULL,
    };
    VkFormatProperties2 fp2 = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &ml };
    gfp2(g_vk.pd, fmt, &fp2);
    uint32_t cnt = ml.drmFormatModifierCount;
    if (cnt == 0) return 0;
    if (cnt > 256) cnt = 256;

    VkDrmFormatModifierPropertiesEXT stack_mods[32];
    VkDrmFormatModifierPropertiesEXT *mods = stack_mods;
    if (cnt > 32) {
        mods = calloc(cnt, sizeof(*mods));
        if (!mods) return 0;
    }
    ml.drmFormatModifierCount = cnt;
    ml.pDrmFormatModifierProperties = mods;
    gfp2(g_vk.pd, fmt, &fp2);

    int ok = 0;
    uint32_t n = ml.drmFormatModifierCount < cnt ? ml.drmFormatModifierCount : cnt;
    for (uint32_t i = 0; i < n; i++) {
        if (mods[i].drmFormatModifier == mod &&
            mods[i].drmFormatModifierPlaneCount == 1 &&
            (mods[i].drmFormatModifierTilingFeatures & need) == need) {
            ok = 1;
            break;
        }
    }
    if (mods != stack_mods) free(mods);
    return ok;
}

static void vk_shutdown_only(void) {
    __atomic_store_n(&g_vk_caps, 0U, __ATOMIC_RELEASE);
    __atomic_store_n(&g_vk.ready, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_dmabuf_import_warn_cnt, 0U, __ATOMIC_RELEASE);
    if (g_vk.dev) {
        if (g_vk.queue && g_vk.queueWaitIdle) g_vk.queueWaitIdle(g_vk.queue);
        if (g_vk.pool && g_vk.destroyCommandPool) g_vk.destroyCommandPool(g_vk.dev, g_vk.pool, NULL);
        if (g_vk.destroyDevice) g_vk.destroyDevice(g_vk.dev, NULL);
    }
    if (g_vk.inst && g_vk.destroyInstance) g_vk.destroyInstance(g_vk.inst, NULL);
    if (g_vk.hdev && g_vk.hdev->common.close) g_vk.hdev->common.close(&g_vk.hdev->common);
    if (g_vk.vk_lib) dlclose(g_vk.vk_lib);
    if (g_vk.hw_lib) {
        dlclose(g_vk.hw_lib);
#ifdef WLGPU_VK_HOST_TEST
        g_wlgpu_test_hwstub_dlclose_count++;
#endif
    }
    memset(&g_vk, 0, sizeof(g_vk));
}

static void vk_shutdown_locked(void) {
    wlgpu_vk_lock();
    vk_shutdown_only();
    wlgpu_vk_unlock();
}

static void set_vk_err(const char *fmt, ...) {
    va_list ap;
    pthread_mutex_lock(&g_vk_err_lock);
    va_start(ap, fmt);
    vsnprintf(g_vk_err, sizeof(g_vk_err), fmt, ap);
    va_end(ap);
    pthread_mutex_unlock(&g_vk_err_lock);
}

static void clear_vk_err(void) {
    pthread_mutex_lock(&g_vk_err_lock);
    g_vk_err[0] = '\0';
    pthread_mutex_unlock(&g_vk_err_lock);
}

static int str_icontains(const char *hay, const char *needle) {
    if (!hay || !needle || !needle[0]) return 0;
    for (; *hay; hay++) {
        const char *a = hay, *b = needle;
        while (*a && *b && tolower((unsigned char)*a) == tolower((unsigned char)*b)) {
            a++; b++;
        }
        if (!*b) return 1;
    }
    return 0;
}

int wlgpu_classify_custom_icd_mode(const char *driver_path, const char *device_name, uint32_t vendor_id) {
    if (vendor_id == 0x5143U ||
        str_icontains(device_name, "turnip") ||
        str_icontains(device_name, "adreno") ||
        str_icontains(device_name, "freedreno")) {
        return WLGPU_MODE_TURNIP;
    }
    if (vendor_id == 0x13B5U ||
        str_icontains(device_name, "panvk") ||
        str_icontains(device_name, "panfrost") ||
        str_icontains(device_name, "mali") ||
        str_icontains(device_name, "immortalis")) {
        return WLGPU_MODE_PANVK;
    }
    const char *base = driver_path;
    if (base) {
        const char *slash = strrchr(base, '/');
        if (slash) base = slash + 1;
        if (str_icontains(base, "freedreno") || str_icontains(base, "turnip")) {
            return WLGPU_MODE_TURNIP;
        }
        if (str_icontains(base, "panfrost") || str_icontains(base, "panvk")) {
            return WLGPU_MODE_PANVK;
        }
    }
    return WLGPU_MODE_ICD_EXT;
}

static int pread_exact(int fd, void *buf, size_t len, off_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = pread(fd, p + got, len - got, off + (off_t)got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        got += (size_t)n;
    }
    return 1;
}

int wlgpu_check_elf_page_align(const char *path, size_t page_size) {
    if (!path || !path[0]) {
        set_vk_err("empty custom ICD path");
        return 0;
    }
    if (page_size < 4096 || (page_size & (page_size - 1)) != 0) {
        set_vk_err("invalid host page size (%zu)", page_size);
        return 0;
    }
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        set_vk_err("open driver failed: %s", strerror(errno));
        return 0;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < (off_t)sizeof(Elf64_Ehdr)) {
        close(fd);
        set_vk_err("driver is not a valid ELF64 file");
        return 0;
    }
    Elf64_Ehdr eh;
    if (!pread_exact(fd, &eh, sizeof(eh), 0) ||
        memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 ||
        eh.e_ident[EI_DATA] != ELFDATA2LSB ||
        eh.e_type != ET_DYN) {
        close(fd);
        set_vk_err("driver is not a 64-bit little-endian shared ELF");
        return 0;
    }
    if (eh.e_phentsize != sizeof(Elf64_Phdr) || eh.e_phnum == 0 || eh.e_phnum > 256 ||
        eh.e_phoff < sizeof(Elf64_Ehdr) ||
        eh.e_phoff > (uint64_t)st.st_size ||
        (uint64_t)eh.e_phnum * sizeof(Elf64_Phdr) > (uint64_t)st.st_size - eh.e_phoff) {
        close(fd);
        set_vk_err("driver ELF program headers invalid or truncated");
        return 0;
    }

    int load_cnt = 0;
    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr ph;
        off_t ph_off = (off_t)(eh.e_phoff + (uint64_t)i * sizeof(Elf64_Phdr));
        if (!pread_exact(fd, &ph, sizeof(ph), ph_off)) {
            close(fd);
            set_vk_err("failed reading driver ELF program headers");
            return 0;
        }
        if (ph.p_type != PT_LOAD) continue;
        load_cnt++;
        if (ph.p_align < (uint64_t)page_size || (ph.p_align & (ph.p_align - 1)) != 0) {
            close(fd);
            set_vk_err("ELF PT_LOAD p_align=%llu incompatible with %zuB page size",
                       (unsigned long long)ph.p_align, page_size);
            return 0;
        }
        if ((ph.p_vaddr % (uint64_t)page_size) != (ph.p_offset % (uint64_t)page_size)) {
            close(fd);
            set_vk_err("ELF PT_LOAD vaddr/offset misaligned for %zuB page size", page_size);
            return 0;
        }
    }
    close(fd);
    if (load_cnt == 0) {
        set_vk_err("driver ELF has no PT_LOAD segments");
        return 0;
    }
    return 1;
}

static const char *mode_label(int mode) {
    switch (mode) {
        case WLGPU_MODE_TURNIP:  return "Turnip";
        case WLGPU_MODE_PANVK:   return "PanVK";
        case WLGPU_MODE_SYSVK:   return "SysVk";
        case WLGPU_MODE_EXT_AHB: return "ExtAHB";
        case WLGPU_MODE_ICD_EXT: return "CustomICD";
        default:                 return "None";
    }
}

int wlgpu_kernel_release_is_pre6(const char *release) {
    if (!release || release[0] < '0' || release[0] > '9') return 0;
    unsigned int major = 0U;
    const char *p = release;
    while (*p >= '0' && *p <= '9') {
        if (major < 1000U) {
            major = major * 10U + (unsigned int)(*p - '0');
        }
        p++;
    }
    if (*p != '.' || p[1] < '0' || p[1] > '9') return 0;
    return major >= 1U && major < 6U;
}

#ifdef WLGPU_VK_HOST_TEST
static int vk_probe_needs_guest_present_sync(void) {
    return g_vk_test_needs_guest_sync ? 1 : 0;
}
#else
struct wlgpu_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};
#define WLGPU_DMA_HEAP_IOCTL_ALLOC _IOWR('H', 0x0, struct wlgpu_dma_heap_alloc)

static int vk_probe_needs_guest_present_sync(void) {
    const char *fallback_reason = "dma_heap unavailable";
    int heap_fd;
    do {
        heap_fd = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    } while (heap_fd < 0 && errno == EINTR);

    if (heap_fd >= 0) {
        struct wlgpu_dma_heap_alloc alloc = {
            .len = 4096ULL,
            .fd = 0U,
            .fd_flags = (uint32_t)(O_RDWR | O_CLOEXEC),
            .heap_flags = 0ULL,
        };
        int arc;
        do {
            arc = ioctl(heap_fd, WLGPU_DMA_HEAP_IOCTL_ALLOC, &alloc);
        } while (arc < 0 && errno == EINTR);

        if (arc == 0 && (int)alloc.fd >= 0) {
            int buf_fd = (int)alloc.fd;
            struct dma_buf_export_sync_file esf = {
                .flags = DMA_BUF_SYNC_READ,
                .fd = -1,
            };
            int rc;
            do {
                rc = ioctl(buf_fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &esf);
            } while (rc < 0 && errno == EINTR);
            int saved_errno = errno;
            if (rc == 0) {
                if (esf.fd >= 0) close(esf.fd);
                close(buf_fd);
                close(heap_fd);
                wlgpu_present_set_sync_state(1);
                LOGI("dmabuf sync startup probe: export_sync_file supported");
                return 0;
            }
            close(buf_fd);
            close(heap_fd);
            if (saved_errno == ENOTTY || saved_errno == ENOSYS ||
                saved_errno == EACCES || saved_errno == EPERM) {
                wlgpu_present_set_sync_state(-1);
                LOGI("dmabuf sync startup probe: unsupported (errno=%d); guest present sync enabled",
                     saved_errno);
                return 1;
            }
            fallback_reason = "export_sync_file inconclusive";
        } else {
            close(heap_fd);
        }
    }

    struct utsname uts;
    memset(&uts, 0, sizeof(uts));
    if (uname(&uts) == 0 && wlgpu_kernel_release_is_pre6(uts.release)) {
        LOGI("dmabuf sync startup probe: %s, kernel=%s (<6.0); guest present sync enabled",
             fallback_reason, uts.release);
        return 1;
    }
    return 0;
}
#endif

static struct wlgpu_buf *vk_import_dmabuf_internal(int fd, uint32_t w, uint32_t h,
                                                   uint32_t offset, uint32_t stride,
                                                   uint32_t drm_format, uint64_t modifier,
                                                   uint32_t caps, int require_ready);
static void vk_free_dmabuf_internal(struct wlgpu_buf *b, int require_ready);

#ifdef WLGPU_VK_HOST_TEST
static int vk_self_test_dmaheap_linear_import(int driver_mode) {
    (void)driver_mode;
    return g_vk_test_dmaheap_import ? 1 : 0;
}
#else
static int vk_self_test_dmaheap_linear_import(int driver_mode) {
    int heap_fd;
    do {
        heap_fd = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    } while (heap_fd < 0 && errno == EINTR);
    if (heap_fd < 0) {
        clear_vk_err();
        LOGI("Host Vulkan %s: dma_heap linear dmabuf self-test skipped/unsupported (vGBM gated off)",
             mode_label(driver_mode));
        return 0;
    }

    struct wlgpu_dma_heap_alloc alloc = {
        .len = 16384ULL,
        .fd = 0U,
        .fd_flags = (uint32_t)(O_RDWR | O_CLOEXEC),
        .heap_flags = 0ULL,
    };
    int arc;
    do {
        arc = ioctl(heap_fd, WLGPU_DMA_HEAP_IOCTL_ALLOC, &alloc);
    } while (arc < 0 && errno == EINTR);
    close(heap_fd);

    if (arc != 0 || (int)alloc.fd < 0) {
        clear_vk_err();
        LOGI("Host Vulkan %s: dma_heap linear dmabuf self-test skipped/unsupported (vGBM gated off)",
             mode_label(driver_mode));
        return 0;
    }

    int buf_fd = (int)alloc.fd;
    struct wlgpu_buf *b = vk_import_dmabuf_internal(
        buf_fd, 64U, 64U, 0U, 256U, DRM_FORMAT_ARGB8888, WLGPU_MOD_LINEAR, 0U, 0);
    if (!b) {
        clear_vk_err();
        LOGI("Host Vulkan %s: dma_heap linear dmabuf self-test skipped/unsupported (vGBM gated off)",
             mode_label(driver_mode));
        return 0;
    }
    vk_free_dmabuf_internal(b, 0);
    LOGI("Host Vulkan %s: dma_heap linear dmabuf self-test passed (64x64 stride=256)",
         mode_label(driver_mode));
    return 1;
}
#endif

static uint64_t wlgpu_ahb_gpu_usage(int need_cpu_read) {
    uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                     AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
    if (need_cpu_read) usage |= AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
    return usage;
}

static int vk_self_test_ahb_import_with_usage(uint64_t usage) {
    AHardwareBuffer *ahb = NULL;
    AHardwareBuffer_Desc desc = {
        .width = 1, .height = 1, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = usage,
    };
    if (AHardwareBuffer_allocate(&desc, &ahb) != 0 || !ahb) {
        set_vk_err("1x1 AHB self-test allocate failed");
        return 0;
    }

    VkExternalMemoryImageCreateInfo emci = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
    };
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &emci,
        .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { 1, 1, 1 }, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkAndroidHardwareBufferPropertiesANDROID ap = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
    };

    VkImage img = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    int ok = 0;

    VkResult r = g_vk.createImage(g_vk.dev, &ici, NULL, &img);
    if (r != VK_SUCCESS) {
        set_vk_err("1x1 AHB self-test createImage failed (%d)", (int)r);
        goto out;
    }
    r = g_vk.getAhbProps(g_vk.dev, ahb, &ap);
    if (r != VK_SUCCESS) {
        set_vk_err("1x1 AHB self-test getAhbProps failed (%d)", (int)r);
        goto out;
    }
    uint32_t mt = find_mem_type(ap.memoryTypeBits);
    if (mt == UINT32_MAX) {
        set_vk_err("1x1 AHB self-test no memory type (0x%x)", ap.memoryTypeBits);
        goto out;
    }
    VkMemoryDedicatedAllocateInfo dai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
        .image = img,
    };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
        .pNext = &dai,
        .buffer = ahb,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = &imp,
        .allocationSize = ap.allocationSize,
        .memoryTypeIndex = mt,
    };
    r = g_vk.allocateMemory(g_vk.dev, &mai, NULL, &mem);
    if (r != VK_SUCCESS) {
        set_vk_err("1x1 AHB self-test allocateMemory failed (%d)", (int)r);
        goto out;
    }
    r = g_vk.bindImageMemory(g_vk.dev, img, mem, 0);
    if (r != VK_SUCCESS) {
        set_vk_err("1x1 AHB self-test bindImageMemory failed (%d)", (int)r);
        goto out;
    }
    ok = 1;

out:
    if (img) g_vk.destroyImage(g_vk.dev, img, NULL);
    if (mem) g_vk.freeMemory(g_vk.dev, mem, NULL);
    AHardwareBuffer_release(ahb);
    return ok;
}

static int vk_self_test_ahb_import(void) {
    if (g_vk.driver_mode == WLGPU_MODE_SYSVK) {
        if (vk_self_test_ahb_import_with_usage(wlgpu_ahb_gpu_usage(0))) {
            g_vk.ahb_need_cpu_read = 0;
            return 1;
        }
        char err_copy[256];
        wlgpu_copy_last_error(err_copy, sizeof(err_copy));
        LOGW("SysVk 1x1 GPU-only AHB self-test failed (%s); falling back to CPU_READ_OFTEN", err_copy);
    }
    if (vk_self_test_ahb_import_with_usage(wlgpu_ahb_gpu_usage(1))) {
        g_vk.ahb_need_cpu_read = 1;
        return 1;
    }
    return 0;
}

static VkPhysicalDevice select_physical_device(PFN_vkGetPhysicalDeviceProperties gpdp,
                                               const VkPhysicalDevice *pds, uint32_t nd,
                                               VkPhysicalDeviceProperties *out_props) {
    VkPhysicalDevice best = pds[0];
    gpdp(pds[0], out_props);
    int best_rank = (out_props->deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
                     out_props->deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) ? 2 :
                    (out_props->deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU ? 0 : 1);
    for (uint32_t i = 1; i < nd; i++) {
        VkPhysicalDeviceProperties p;
        memset(&p, 0, sizeof(p));
        gpdp(pds[i], &p);
        int rank = (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
                    p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) ? 2 :
                   (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU ? 0 : 1);
        if (rank > best_rank) {
            best = pds[i];
            *out_props = p;
            best_rank = rank;
        }
    }
    return best;
}

static int find_graphics_queue_family(PFN_vkGetPhysicalDeviceQueueFamilyProperties gqfp,
                                      VkPhysicalDevice pd, uint32_t *out_family) {
    if (!gqfp) {
        *out_family = 0;
        return 1;
    }
    uint32_t qcnt = 0;
    gqfp(pd, &qcnt, NULL);
    if (qcnt == 0) return 0;
    if (qcnt > 64) qcnt = 64;
    VkQueueFamilyProperties stack_q[16];
    VkQueueFamilyProperties *qs = qcnt <= 16 ? stack_q : calloc(qcnt, sizeof(*qs));
    if (!qs) return 0;
    gqfp(pd, &qcnt, qs);
    int found = 0;
    for (uint32_t i = 0; i < qcnt; i++) {
        if (qs[i].queueCount > 0 && (qs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0) {
            *out_family = i;
            found = 1;
            break;
        }
    }
    if (qs != stack_q) free(qs);
    return found;
}

static int vk_init_driver(const char *path, int target_mode) {
    int is_sysvk = (target_mode == WLGPU_TARGET_SYSVK);
    PFN_vkGetInstanceProcAddr gipa = NULL;
    PFN_vkCreateInstance ci = NULL;

    if (is_sysvk) {
        /* Never preload bundled libhardware.so stub when loading Android's system Vulkan loader. */
#ifdef WLGPU_VK_HOST_TEST
        if (g_wlgpu_test_sysvk_path && g_wlgpu_test_sysvk_path[0]) {
            g_vk.vk_lib = dlopen(g_wlgpu_test_sysvk_path, RTLD_NOW | RTLD_LOCAL);
        }
#else
        g_vk.vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        if (!g_vk.vk_lib) {
            g_vk.vk_lib = dlopen("/system/lib64/libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        }
#endif
        if (!g_vk.vk_lib) {
            const char *err = dlerror();
            LOGW("System libvulkan.so not loaded (%s)", err ? err : "unknown");
            set_vk_err("dlopen libvulkan.so: %s", err ? err : "unknown");
            vk_shutdown_locked();
            return 0;
        }
        gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk.vk_lib, "vkGetInstanceProcAddr");
        if (!gipa) {
            LOGW("System libvulkan.so missing vkGetInstanceProcAddr");
            set_vk_err("system Vulkan missing vkGetInstanceProcAddr");
            vk_shutdown_locked();
            return 0;
        }
        PFN_vkEnumerateInstanceVersion eiv =
            (PFN_vkEnumerateInstanceVersion)gipa(NULL, "vkEnumerateInstanceVersion");
        uint32_t inst_api = VK_API_VERSION_1_0;
        if (!eiv || eiv(&inst_api) != VK_SUCCESS || inst_api < VK_API_VERSION_1_1) {
            LOGW("System Vulkan API version < 1.1 (0x%x)", inst_api);
            set_vk_err("system Vulkan API < 1.1");
            vk_shutdown_locked();
            return 0;
        }
        ci = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
    } else {
        long pgsz = sysconf(_SC_PAGESIZE);
        if (!wlgpu_check_elf_page_align(path, pgsz > 0 ? (size_t)pgsz : 0)) {
            char err_copy[256];
            wlgpu_copy_last_error(err_copy, sizeof(err_copy));
            LOGW("Custom host ICD rejected by ELF alignment check (%s): %s",
                 path ? path : "(null)", err_copy);
            return 0;
        }
        int hw_flags = wlgpu_hwstub_dlopen_flags(vk_device_api_level());
        int hw_global = (hw_flags & RTLD_GLOBAL) != 0;
        const char *hw_path = "libhardware.so";
#ifdef WLGPU_VK_HOST_TEST
        if (g_wlgpu_test_hwstub_path && g_wlgpu_test_hwstub_path[0]) {
            hw_path = g_wlgpu_test_hwstub_path;
        }
#endif
        /* Preload bundled libhardware.so stub so custom host ICD resolves hw_get_module
         * in app namespace (and call_once@LIBC_R via RTLD_GLOBAL on Android API < 30). */
        if (!hw_global || !__atomic_load_n(&g_hw_global_pin, __ATOMIC_ACQUIRE)) {
            g_vk.hw_lib = dlopen(hw_path, hw_flags);
#ifdef WLGPU_VK_HOST_TEST
            g_wlgpu_test_hwstub_dlopen_count++;
            g_wlgpu_test_hwstub_dlopen_last_flags = hw_flags;
#endif
            if (!g_vk.hw_lib) {
                const char *hw_err = dlerror();
#ifdef __ANDROID__
                LOGW("Bundled libhardware.so stub not preloaded (%s)", hw_err ? hw_err : "unknown");
#else
                (void)hw_err;
#endif
            }
        }
        g_vk.vk_lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
        if (!g_vk.vk_lib) {
            const char *err = dlerror();
            LOGW("Host Vulkan ICD %s not loaded (%s)", path, err ? err : "unknown");
            set_vk_err("dlopen: %s", err ? err : "unknown");
            vk_shutdown_locked();
            return 0;
        }
        if (hw_global && g_vk.hw_lib) {
            void *expected = NULL;
            if (__atomic_compare_exchange_n(&g_hw_global_pin, &expected, g_vk.hw_lib,
                                            0, __ATOMIC_RELEASE, __ATOMIC_RELAXED)) {
                g_vk.hw_lib = NULL;
            }
        }

        gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk.vk_lib, "vk_icdGetInstanceProcAddr");
        ci = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
        if (!gipa) {
            struct hw_module_t *hmi = (struct hw_module_t *)dlsym(g_vk.vk_lib, "HMI");
            if (!hmi || !hmi->methods || !hmi->methods->open ||
                hmi->methods->open(hmi, "vk0", (struct hw_device_t **)&g_vk.hdev) != 0 || !g_vk.hdev) {
                LOGW("Failed to open Vulkan HAL HMI (%s)", path);
                set_vk_err("failed to open Vulkan HAL HMI");
                vk_shutdown_locked();
                return 0;
            }
            gipa = g_vk.hdev->GetInstanceProcAddr;
            ci = g_vk.hdev->CreateInstance;
        }
    }

    VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1 };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &ai };
    VkResult ir = (gipa && ci) ? ci(&ici, NULL, &g_vk.inst) : VK_ERROR_INITIALIZATION_FAILED;
    if (ir != VK_SUCCESS) {
        LOGW("Host Vulkan vkCreateInstance failed: %d (%s)", ir, is_sysvk ? "libvulkan.so" : path);
        set_vk_err("vkCreateInstance failed (%d)", ir);
        vk_shutdown_locked();
        return 0;
    }

    g_vk.destroyInstance = (PFN_vkDestroyInstance)gipa(g_vk.inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices epd = (PFN_vkEnumeratePhysicalDevices)gipa(g_vk.inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties gpdp = (PFN_vkGetPhysicalDeviceProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties gpdmp = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkGetPhysicalDeviceQueueFamilyProperties gqfp =
        (PFN_vkGetPhysicalDeviceQueueFamilyProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceQueueFamilyProperties");
    PFN_vkEnumerateDeviceExtensionProperties edep =
        (PFN_vkEnumerateDeviceExtensionProperties)gipa(g_vk.inst, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceFormatProperties2 gfp2 = (PFN_vkGetPhysicalDeviceFormatProperties2)gipa(g_vk.inst, "vkGetPhysicalDeviceFormatProperties2");
    PFN_vkGetPhysicalDeviceExternalFenceProperties gefp = (PFN_vkGetPhysicalDeviceExternalFenceProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceExternalFenceProperties");
    PFN_vkGetPhysicalDeviceExternalSemaphoreProperties gesp = (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)gipa(g_vk.inst, "vkGetPhysicalDeviceExternalSemaphoreProperties");
    PFN_vkCreateDevice cd = (PFN_vkCreateDevice)gipa(g_vk.inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)gipa(g_vk.inst, "vkGetDeviceProcAddr");

    uint32_t nd = 0;
    if (!epd || !gpdp || !gpdmp || !cd || !gdpa || epd(g_vk.inst, &nd, NULL) != VK_SUCCESS || nd == 0) {
        LOGW("Host Vulkan found no physical devices (%s)", is_sysvk ? "libvulkan.so" : path);
        set_vk_err("no compatible physical GPU device");
        vk_shutdown_locked();
        return 0;
    }
    VkPhysicalDevice pds[8];
    uint32_t fetch_nd = nd < 8 ? nd : 8;
    VkResult er = epd(g_vk.inst, &fetch_nd, pds);
    if ((er != VK_SUCCESS && er != VK_INCOMPLETE) || fetch_nd == 0) {
        set_vk_err("vkEnumeratePhysicalDevices failed (%d)", (int)er);
        vk_shutdown_locked();
        return 0;
    }

    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    g_vk.pd = select_physical_device(gpdp, pds, fetch_nd, &props);
    if (is_sysvk && props.apiVersion < VK_API_VERSION_1_1) {
        set_vk_err("system Vulkan device API < 1.1");
        vk_shutdown_locked();
        return 0;
    }
    if (!find_graphics_queue_family(gqfp, g_vk.pd, &g_vk.queue_family)) {
        set_vk_err("no Vulkan graphics queue family");
        vk_shutdown_locked();
        return 0;
    }
    gpdmp(g_vk.pd, &g_vk.mp);

    int driver_mode = is_sysvk ? WLGPU_MODE_SYSVK
                               : wlgpu_classify_custom_icd_mode(path, props.deviceName, props.vendorID);
    g_vk.driver_mode = driver_mode;
    /* Upstream panvk-kbase leaks a sync_file fd + waiter and CPU-polls inside vkQueueSubmit
     * on vkImportSemaphoreFdKHR(SYNC_FD); shield Host PanVK by waiting outside g_vk_lock instead. */
    g_vk.avoid_sync_sem_import = (driver_mode == WLGPU_MODE_PANVK) ? 1 : 0;
    g_vk.ahb_need_cpu_read = 1;

    int has_mem_fd = 0, has_dmabuf = 0, has_drm_mod = 0, has_ahb = 0;
    int has_fence_fd = 0, has_sem_fd = 0, has_img_fmt_list = 0, has_queue_foreign = 0;
    if (edep) {
        uint32_t ecnt = 0;
        if (edep(g_vk.pd, NULL, &ecnt, NULL) == VK_SUCCESS && ecnt > 0) {
            if (ecnt > 2048) ecnt = 2048;
            VkExtensionProperties *dexts = calloc(ecnt, sizeof(*dexts));
            if (dexts) {
                uint32_t fetched = ecnt;
                VkResult xr = edep(g_vk.pd, NULL, &fetched, dexts);
                if (xr == VK_SUCCESS || xr == VK_INCOMPLETE) {
                    if (fetched > ecnt) fetched = ecnt;
                    for (uint32_t i = 0; i < fetched; i++) {
                        const char *n = dexts[i].extensionName;
                        if (strcmp(n, "VK_KHR_external_memory_fd") == 0) has_mem_fd = 1;
                        else if (strcmp(n, "VK_EXT_external_memory_dma_buf") == 0) has_dmabuf = 1;
                        else if (strcmp(n, "VK_EXT_image_drm_format_modifier") == 0) has_drm_mod = 1;
                        else if (strcmp(n, "VK_ANDROID_external_memory_android_hardware_buffer") == 0) has_ahb = 1;
                        else if (strcmp(n, "VK_KHR_external_fence_fd") == 0) has_fence_fd = 1;
                        else if (strcmp(n, "VK_KHR_external_semaphore_fd") == 0) has_sem_fd = 1;
                        else if (strcmp(n, "VK_KHR_image_format_list") == 0) has_img_fmt_list = 1;
                        else if (strcmp(n, "VK_EXT_queue_family_foreign") == 0) has_queue_foreign = 1;
                    }
                }
                free(dexts);
            }
        }
        if (!has_mem_fd || !has_dmabuf || !has_drm_mod || !has_ahb) {
            LOGW("Host Vulkan %s missing required extensions (mem_fd=%d dmabuf=%d drm_mod=%d ahb=%d)",
                 mode_label(driver_mode), has_mem_fd, has_dmabuf, has_drm_mod, has_ahb);
            set_vk_err("missing Vulkan ext (mem_fd=%d dmabuf=%d drm_mod=%d ahb=%d)",
                       has_mem_fd, has_dmabuf, has_drm_mod, has_ahb);
            vk_shutdown_locked();
            return 0;
        }
    } else if (is_sysvk) {
        set_vk_err("system Vulkan missing vkEnumerateDeviceExtensionProperties");
        vk_shutdown_locked();
        return 0;
    } else {
        /* Custom ICD without edep: rely on vkCreateDevice validating extensions */
        has_fence_fd = 1;
        has_sem_fd = 1;
    }

    const VkFormatFeatureFlags src_need = VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;
    int lin_mod_ok = format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_LINEAR, src_need) &&
                     format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_LINEAR, src_need);
    if (is_sysvk && !lin_mod_ok) {
        LOGW("System Vulkan lacks DRM_FORMAT_MOD_LINEAR blit/transfer support");
        set_vk_err("DRM_FORMAT_MOD_LINEAR unsupported");
        vk_shutdown_locked();
        return 0;
    }
    g_vk.has_drm_mod = 1;

    if (driver_mode == WLGPU_MODE_TURNIP) {
        g_vk.has_ubwc = format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, src_need) &&
                        format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, src_need);
    } else {
        g_vk.has_ubwc = 0;
    }
    const VkFormatFeatureFlags lin_need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
    g_vk.linear_blit_lin = format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_LINEAR, lin_need) &&
                           format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_LINEAR, lin_need);
    g_vk.linear_blit_ubwc = g_vk.has_ubwc &&
                            format_mod_has_features(gfp2, VK_FORMAT_B8G8R8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, lin_need) &&
                            format_mod_has_features(gfp2, VK_FORMAT_R8G8B8A8_UNORM, WLGPU_MOD_QCOM_COMPRESSED, lin_need);

    int want_sync = 0;
    if (has_fence_fd && has_sem_fd && gefp && gesp) {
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

    const char *exts[8];
    uint32_t base_cnt = 0;
    exts[base_cnt++] = "VK_KHR_external_memory_fd";
    exts[base_cnt++] = "VK_EXT_external_memory_dma_buf";
    exts[base_cnt++] = "VK_EXT_image_drm_format_modifier";
    exts[base_cnt++] = "VK_ANDROID_external_memory_android_hardware_buffer";
    if (has_img_fmt_list) exts[base_cnt++] = "VK_KHR_image_format_list";
    if (has_queue_foreign) exts[base_cnt++] = "VK_EXT_queue_family_foreign";
    uint32_t total_cnt = base_cnt;
    if (want_sync) {
        exts[total_cnt++] = "VK_KHR_external_fence_fd";
        exts[total_cnt++] = "VK_KHR_external_semaphore_fd";
    }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = g_vk.queue_family, .queueCount = 1, .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = total_cnt,
        .ppEnabledExtensionNames = exts,
    };
    VkResult r = cd(g_vk.pd, &dci, NULL, &g_vk.dev);
    if (r != VK_SUCCESS && want_sync) {
        want_sync = 0;
        dci.enabledExtensionCount = base_cnt;
        r = cd(g_vk.pd, &dci, NULL, &g_vk.dev);
    }
    if (r != VK_SUCCESS) {
        LOGW("Host Vulkan %s vkCreateDevice failed: %d", mode_label(driver_mode), r);
        set_vk_err("vkCreateDevice failed (%d)", r);
        vk_shutdown_locked();
        return 0;
    }

#define GD(field, name) do { \
    g_vk.field = (PFN_##name)gdpa(g_vk.dev, #name); \
    if (!g_vk.field) { LOGW("Missing %s", #name); set_vk_err("missing symbol %s", #name); vk_shutdown_locked(); return 0; } \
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

    g_vk.getDeviceQueue(g_vk.dev, g_vk.queue_family, 0, &g_vk.queue);
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = g_vk.queue_family,
    };
    if (g_vk.createCommandPool(g_vk.dev, &cpci, NULL, &g_vk.pool) != VK_SUCCESS) {
        set_vk_err("vkCreateCommandPool failed");
        vk_shutdown_locked();
        return 0;
    }

    if (!vk_self_test_ahb_import()) {
        char err_copy[256];
        wlgpu_copy_last_error(err_copy, sizeof(err_copy));
        LOGW("Host Vulkan %s failed 1x1 AHB self-test: %s", mode_label(driver_mode), err_copy);
        vk_shutdown_locked();
        return 0;
    }

    int needs_guest_sync = vk_probe_needs_guest_present_sync();
    int has_dmaheap_import = vk_self_test_dmaheap_linear_import(driver_mode);

    LOGI("GPU presenter ready [%s]: %s (Vulkan %u.%u.%u, qfam=%u, ubwc=%d, drm_mod=%d, sync_fd=%d, avoid_sem_imp=%d, ahb_cpu_read=%d, guest_sync=%d, dmaheap_import=%d, linear_blit=%d/%d)",
         mode_label(driver_mode), props.deviceName,
         VK_API_VERSION_MAJOR(props.apiVersion),
         VK_API_VERSION_MINOR(props.apiVersion),
         VK_API_VERSION_PATCH(props.apiVersion),
         g_vk.queue_family, g_vk.has_ubwc, g_vk.has_drm_mod, g_vk.has_sync_fd,
         g_vk.avoid_sync_sem_import, g_vk.ahb_need_cpu_read,
         needs_guest_sync, has_dmaheap_import, g_vk.linear_blit_lin, g_vk.linear_blit_ubwc);
    uint32_t caps = WLGPU_CAP_READY
                  | (g_vk.has_ubwc ? WLGPU_CAP_UBWC : 0U)
                  | (g_vk.has_drm_mod ? WLGPU_CAP_DRM_MOD : 0U)
                  | (g_vk.has_sync_fd ? WLGPU_CAP_SYNC_FD : 0U)
                  | (((uint32_t)driver_mode & 7U) << WLGPU_CAP_MODE_SHIFT)
                  | (needs_guest_sync ? WLGPU_CAP_NEEDS_GUEST_SYNC : 0U)
                  | (has_dmaheap_import ? WLGPU_CAP_DMAHEAP_IMPORT : 0U);
    clear_vk_err();
    __atomic_store_n(&g_vk.ready, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&g_vk_caps, caps, __ATOMIC_RELEASE);
    return 1;
}

int wlgpu_init_target(const char *driver_path, int target_mode) {
    wlgpu_sc_ext_init();
    if (wlgpu_available()) {
        wlgpu_shutdown();
    }
    wlgpu_present_reset_sync_cache();
    __atomic_store_n(&g_dmabuf_import_warn_cnt, 0U, __ATOMIC_RELEASE);
    if (target_mode == WLGPU_TARGET_CUSTOM_ICD) {
        if (!driver_path || !driver_path[0]) {
            LOGI("No custom host Vulkan ICD configured; dmabuf disabled");
            return 0;
        }
        clear_vk_err();
        return vk_init_driver(driver_path, WLGPU_TARGET_CUSTOM_ICD);
    }
    if (target_mode == WLGPU_TARGET_SYSVK) {
        clear_vk_err();
        return vk_init_driver(NULL, WLGPU_TARGET_SYSVK);
    }
    set_vk_err("invalid GPU target mode (%d)", target_mode);
    return 0;
}

int wlgpu_init(const char *driver_path) {
    wlgpu_sc_ext_init();
    if (wlgpu_available()) return 1;
    return wlgpu_init_target(driver_path, WLGPU_TARGET_CUSTOM_ICD);
}

int wlgpu_available(void) {
    return (__atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE) & WLGPU_CAP_READY) != 0U;
}
int wlgpu_driver_mode(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return (c & WLGPU_CAP_READY) ? (int)((c >> WLGPU_CAP_MODE_SHIFT) & 7U) : WLGPU_MODE_NONE;
}
int wlgpu_has_ubwc(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return (c & (WLGPU_CAP_READY | WLGPU_CAP_UBWC)) == (WLGPU_CAP_READY | WLGPU_CAP_UBWC);
}
int wlgpu_has_drm_mod(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return (c & (WLGPU_CAP_READY | WLGPU_CAP_DRM_MOD)) == (WLGPU_CAP_READY | WLGPU_CAP_DRM_MOD);
}
int wlgpu_has_afbc(void) { return 0; }
int wlgpu_has_sync_fd(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    if ((c & (WLGPU_CAP_READY | WLGPU_CAP_SYNC_FD)) != (WLGPU_CAP_READY | WLGPU_CAP_SYNC_FD)) return 0;
    int st = wlgpu_present_sync_state();
    return WLGPU_SYNC_FD_CAP
         | (st > 0 ? WLGPU_SYNC_EXPORT_OK : (st < 0 ? WLGPU_SYNC_POLL_FALLBK : 0));
}
int wlgpu_needs_guest_present_sync(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return (c & (WLGPU_CAP_READY | WLGPU_CAP_NEEDS_GUEST_SYNC))
        == (WLGPU_CAP_READY | WLGPU_CAP_NEEDS_GUEST_SYNC);
}
int wlgpu_has_dmaheap_import(void) {
    uint32_t c = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return (c & (WLGPU_CAP_READY | WLGPU_CAP_DMAHEAP_IMPORT))
        == (WLGPU_CAP_READY | WLGPU_CAP_DMAHEAP_IMPORT);
}
const char *wlgpu_last_error(void) { return g_vk_err; }
void wlgpu_copy_last_error(char *out, size_t cap) {
    if (!out || cap == 0) return;
    pthread_mutex_lock(&g_vk_err_lock);
    snprintf(out, cap, "%s", g_vk_err);
    pthread_mutex_unlock(&g_vk_err_lock);
}

void wlgpu_wait_idle(void) {
    wlgpu_vk_lock();
    if (g_vk.ready && g_vk.queue && g_vk.queueWaitIdle) g_vk.queueWaitIdle(g_vk.queue);
    wlgpu_vk_unlock();
}

void wlgpu_shutdown(void) {
    wlgpu_vk_lock();
    vk_shutdown_only();
    wlgpu_vk_unlock();
    clear_vk_err();
}

static struct wlgpu_buf *vk_import_dmabuf_internal(int fd, uint32_t w, uint32_t h,
                                                   uint32_t offset, uint32_t stride,
                                                   uint32_t drm_format, uint64_t modifier,
                                                   uint32_t caps, int require_ready) {
    int mod_ok = (modifier == WLGPU_MOD_LINEAR) ||
                 ((caps & WLGPU_CAP_UBWC) && modifier == WLGPU_MOD_QCOM_COMPRESSED);
    if ((require_ready && !(caps & WLGPU_CAP_READY)) ||
        fd < 0 || w == 0 || h == 0 || (uint64_t)stride < (uint64_t)w * 4ULL || !mod_ok) {
        if (require_ready && should_log_dmabuf_import_err()) {
            LOGW("dmabuf import rejected (ready=%d fd=%d %ux%u stride=%u fmt=0x%x mod=0x%llx mod_ok=%d)",
                 (caps & WLGPU_CAP_READY) ? 1 : 0, fd, w, h, stride, drm_format,
                 (unsigned long long)modifier, mod_ok);
        }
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
        default:
            if (require_ready && should_log_dmabuf_import_err()) {
                LOGW("dmabuf import unsupported fmt=0x%x (%ux%u mod=0x%llx)",
                     drm_format, w, h, (unsigned long long)modifier);
            }
            close(fd);
            return NULL;
    }

    off_t fd_sz = lseek(fd, 0, SEEK_END);
    uint64_t need = (uint64_t)offset + (uint64_t)stride * (uint64_t)h;
    if (fd_sz > 0 && (uint64_t)fd_sz < need) {
        if (require_ready && should_log_dmabuf_import_err()) {
            LOGW("dmabuf fd too small (%lld < %llu, %ux%u off=%u stride=%u)",
                 (long long)fd_sz, (unsigned long long)need, w, h, offset, stride);
        }
        close(fd);
        return NULL;
    }

    int dup_fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);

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
    VkDeviceMemory mem = VK_NULL_HANDLE;
    int linear_blit = 0;
    int log_ubwc = 0;

    wlgpu_vk_lock();
    if (!g_vk.dev || (require_ready && !g_vk.ready)) {
        wlgpu_vk_unlock();
        if (require_ready && should_log_dmabuf_import_err()) {
            LOGW("dmabuf import aborted: Vulkan device not ready");
        }
        if (dup_fd >= 0) close(dup_fd);
        close(fd);
        return NULL;
    }
    VkResult r = g_vk.createImage(g_vk.dev, &ici, NULL, &img);
    if (r != VK_SUCCESS) {
        wlgpu_vk_unlock();
        LOGW("dmabuf createImage=%d (%ux%u mod=0x%llx)", r, w, h, (unsigned long long)modifier);
        if (dup_fd >= 0) close(dup_fd);
        close(fd);
        return NULL;
    }

    VkMemoryRequirements mr;
    g_vk.getImageMemoryRequirements(g_vk.dev, img, &mr);
    if (fd_sz > 0 && (VkDeviceSize)fd_sz < mr.size) {
        g_vk.destroyImage(g_vk.dev, img, NULL);
        wlgpu_vk_unlock();
        LOGW("dmabuf too small (%lld < %llu)", (long long)fd_sz, (unsigned long long)mr.size);
        if (dup_fd >= 0) close(dup_fd);
        close(fd);
        return NULL;
    }
    VkMemoryFdPropertiesKHR fdp = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR };
    r = g_vk.getMemoryFdProps(g_vk.dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fdp);
    uint32_t mt = (r == VK_SUCCESS) ? find_mem_type(mr.memoryTypeBits & fdp.memoryTypeBits) : UINT32_MAX;
    if (mt == UINT32_MAX) {
        g_vk.destroyImage(g_vk.dev, img, NULL);
        wlgpu_vk_unlock();
        LOGW("dmabuf mem props failed r=%d mr=0x%x fd=0x%x", r, mr.memoryTypeBits, fdp.memoryTypeBits);
        if (dup_fd >= 0) close(dup_fd);
        close(fd);
        return NULL;
    }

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
    r = g_vk.allocateMemory(g_vk.dev, &mai, NULL, &mem);
    if (r != VK_SUCCESS) {
        g_vk.destroyImage(g_vk.dev, img, NULL);
        wlgpu_vk_unlock();
        LOGW("dmabuf allocateMemory=%d (sz=%llu)", r, (unsigned long long)alloc_sz);
        if (dup_fd >= 0) close(dup_fd);
        close(fd); /* Vulkan only takes ownership on VK_SUCCESS */
        return NULL;
    }
    VkResult br = g_vk.bindImageMemory(g_vk.dev, img, mem, 0);
    if (br != VK_SUCCESS) {
        g_vk.destroyImage(g_vk.dev, img, NULL);
        g_vk.freeMemory(g_vk.dev, mem, NULL);
        wlgpu_vk_unlock();
        if (require_ready && should_log_dmabuf_import_err()) {
            LOGW("dmabuf bindImageMemory=%d (%ux%u fmt=0x%x mod=0x%llx)",
                 (int)br, w, h, drm_format, (unsigned long long)modifier);
        }
        if (dup_fd >= 0) close(dup_fd);
        return NULL;
    }
    if (modifier == WLGPU_MOD_QCOM_COMPRESSED && !g_vk.logged_ubwc) {
        g_vk.logged_ubwc = 1;
        log_ubwc = 1;
    }
    linear_blit = (modifier == WLGPU_MOD_QCOM_COMPRESSED) ? g_vk.linear_blit_ubwc : g_vk.linear_blit_lin;
    wlgpu_vk_unlock();

    struct wlgpu_buf *b = calloc(1, sizeof(*b));
    if (!b) {
        wlgpu_vk_lock();
        if (g_vk.dev && (!require_ready || g_vk.ready)) {
            g_vk.destroyImage(g_vk.dev, img, NULL);
            g_vk.freeMemory(g_vk.dev, mem, NULL);
        }
        wlgpu_vk_unlock();
        if (dup_fd >= 0) close(dup_fd);
        return NULL;
    }
    if (log_ubwc) {
        LOGI("Imported first UBWC dmabuf (%ux%u fmt=0x%x stride=%u)", w, h, drm_format, stride);
    }
    b->w = w; b->h = h; b->opaque = opaque;
    b->linear_blit = linear_blit;
    b->dmabuf_fd = dup_fd; b->img = img; b->mem = mem;
    return b;
}

struct wlgpu_buf *wlgpu_import_dmabuf(int fd, uint32_t w, uint32_t h,
                                      uint32_t offset, uint32_t stride,
                                      uint32_t drm_format, uint64_t modifier) {
    uint32_t caps = __atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE);
    return vk_import_dmabuf_internal(fd, w, h, offset, stride, drm_format, modifier, caps, 1);
}

static void vk_free_dmabuf_internal(struct wlgpu_buf *b, int require_ready) {
    if (!b) return;
    if (b->img || b->mem) {
        wlgpu_vk_lock();
        if (g_vk.dev && (!require_ready || g_vk.ready)) {
            if (b->img) g_vk.destroyImage(g_vk.dev, b->img, NULL);
            if (b->mem) g_vk.freeMemory(g_vk.dev, b->mem, NULL);
        }
        wlgpu_vk_unlock();
    }
    close_fd_p(&b->dmabuf_fd);
    free(b);
}

void wlgpu_free_dmabuf(struct wlgpu_buf *b) {
    vk_free_dmabuf_internal(b, 1);
}

void slot_free_ahb(struct gpu_slot *s) {
    struct gpu_slot_vk *vk = s->vk;
    VkImage img = vk ? vk->img : VK_NULL_HANDLE;
    VkDeviceMemory mem = vk ? vk->mem : VK_NULL_HANDLE;
    if (vk) {
        vk->img = VK_NULL_HANDLE;
        vk->mem = VK_NULL_HANDLE;
    }
    if (img || mem) {
        wlgpu_vk_lock();
        if (g_vk.ready) {
            if (img) g_vk.destroyImage(g_vk.dev, img, NULL);
            if (mem) g_vk.freeMemory(g_vk.dev, mem, NULL);
        }
        wlgpu_vk_unlock();
    }
    if (s->ahb) { AHardwareBuffer_release(s->ahb); s->ahb = NULL; }
    s->ahb_gen++;
    s->ahb_uid = 0;
    s->w = s->h = 0;
    s->is_shm = 0;
    s->is_linear = 0;
}

void wlgpu_force_linear_ahb(void) {
    int prev = __atomic_exchange_n(&g_vk.ahb_need_cpu_read, 1, __ATOMIC_ACQ_REL);
    if (!prev) {
        LOGW("wlgpu_vk: forcing linear AHB (CPU_READ_RARELY) for SysVk/Mali EGL compatibility");
    }
}

int wlgpu_ahb_is_linear_forced(void) {
    return __atomic_load_n(&g_vk.ahb_need_cpu_read, __ATOMIC_ACQUIRE) ? 1 : 0;
}

void wlgpu_slot_destroy_vk(struct gpu_slot *s) {
    struct gpu_slot_vk *vk = s->vk;
    if (!vk) return;
    s->vk = NULL;
    if (vk->img || vk->mem || vk->cmd || vk->fence || vk->wait_src || vk->wait_sf) {
        wlgpu_vk_lock();
        if (g_vk.ready) {
            if (vk->img) g_vk.destroyImage(g_vk.dev, vk->img, NULL);
            if (vk->mem) g_vk.freeMemory(g_vk.dev, vk->mem, NULL);
            if (vk->cmd) g_vk.freeCommandBuffers(g_vk.dev, g_vk.pool, 1, &vk->cmd);
            if (vk->fence) g_vk.destroyFence(g_vk.dev, vk->fence, NULL);
            if (vk->wait_src && g_vk.destroySemaphore) g_vk.destroySemaphore(g_vk.dev, vk->wait_src, NULL);
            if (vk->wait_sf && g_vk.destroySemaphore) g_vk.destroySemaphore(g_vk.dev, vk->wait_sf, NULL);
        }
        wlgpu_vk_unlock();
    }
    free(vk);
}

int slot_ensure(struct gpu_slot *s, uint32_t w, uint32_t h) {
    if (!s->vk) {
        s->vk = calloc(1, sizeof(*s->vk));
        if (!s->vk) return 0;
    }
    struct gpu_slot_vk *vk = s->vk;
    int want_sync_sem = (__atomic_load_n(&g_vk_caps, __ATOMIC_ACQUIRE) & WLGPU_CAP_SYNC_FD) != 0U &&
                        !__atomic_load_n(&g_vk.avoid_sync_sem_import, __ATOMIC_ACQUIRE);
    if (!vk->cmd || !vk->fence || (want_sync_sem && (!vk->wait_src || !vk->wait_sf))) {
        wlgpu_vk_lock();
        if (!g_vk.ready) { wlgpu_vk_unlock(); return 0; }
        if (!vk->cmd) {
            VkCommandBufferAllocateInfo cbai = {
                .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                .commandPool = g_vk.pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
            };
            if (g_vk.allocateCommandBuffers(g_vk.dev, &cbai, &vk->cmd) != VK_SUCCESS) {
                wlgpu_vk_unlock();
                return 0;
            }
        }
        if (!vk->fence) {
            VkExportFenceCreateInfo efci = {
                .sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO,
                .handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
            };
            VkFenceCreateInfo fci = {
                .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
                .pNext = g_vk.has_sync_fd ? &efci : NULL,
            };
            if (g_vk.createFence(g_vk.dev, &fci, NULL, &vk->fence) != VK_SUCCESS) {
                wlgpu_vk_unlock();
                return 0;
            }
        }
        if (g_vk.has_sync_fd && !g_vk.avoid_sync_sem_import) {
            VkSemaphoreCreateInfo sci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
            if (!vk->wait_src && g_vk.createSemaphore(g_vk.dev, &sci, NULL, &vk->wait_src) != VK_SUCCESS) {
                wlgpu_vk_unlock();
                return 0;
            }
            if (!vk->wait_sf && g_vk.createSemaphore(g_vk.dev, &sci, NULL, &vk->wait_sf) != VK_SUCCESS) {
                wlgpu_vk_unlock();
                return 0;
            }
        }
        wlgpu_vk_unlock();
    }
    int need_cpu_read = __atomic_load_n(&g_vk.ahb_need_cpu_read, __ATOMIC_ACQUIRE);
    if (s->ahb && !s->is_shm && s->w == w && s->h == h && (!need_cpu_read || s->is_linear)) return 1;
    slot_free_ahb(s);
    AHardwareBuffer_Desc desc = {
        .width = w, .height = h, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = wlgpu_ahb_gpu_usage(need_cpu_read),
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

    wlgpu_vk_lock();
    if (!g_vk.ready ||
        g_vk.createImage(g_vk.dev, &ici, NULL, &vk->img) != VK_SUCCESS ||
        g_vk.getAhbProps(g_vk.dev, s->ahb, &ap) != VK_SUCCESS) {
        if (g_vk.ready && vk->img) { g_vk.destroyImage(g_vk.dev, vk->img, NULL); vk->img = VK_NULL_HANDLE; }
        wlgpu_vk_unlock();
        slot_free_ahb(s);
        return 0;
    }
    uint32_t mt = find_mem_type(ap.memoryTypeBits);
    if (mt == UINT32_MAX) {
        g_vk.destroyImage(g_vk.dev, vk->img, NULL);
        vk->img = VK_NULL_HANDLE;
        wlgpu_vk_unlock();
        slot_free_ahb(s);
        return 0;
    }
    VkMemoryDedicatedAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = vk->img };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .pNext = &dai, .buffer = s->ahb,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &imp,
        .allocationSize = ap.allocationSize, .memoryTypeIndex = mt,
    };
    if (g_vk.allocateMemory(g_vk.dev, &mai, NULL, &vk->mem) != VK_SUCCESS ||
        g_vk.bindImageMemory(g_vk.dev, vk->img, vk->mem, 0) != VK_SUCCESS) {
        if (vk->img) { g_vk.destroyImage(g_vk.dev, vk->img, NULL); vk->img = VK_NULL_HANDLE; }
        if (vk->mem) { g_vk.freeMemory(g_vk.dev, vk->mem, NULL); vk->mem = VK_NULL_HANDLE; }
        wlgpu_vk_unlock();
        slot_free_ahb(s);
        return 0;
    }
    wlgpu_vk_unlock();
    s->ahb_gen++;
    s->ahb_uid = __atomic_add_fetch(&g_next_ahb_uid, 1ULL, __ATOMIC_RELAXED);
    s->w = w; s->h = h; s->is_shm = 0; s->is_linear = need_cpu_read ? 1 : 0;
    return 1;
}

int slot_ensure_shm(struct gpu_slot *s, uint32_t w, uint32_t h) {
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
    s->ahb_gen++;
    s->ahb_uid = __atomic_add_fetch(&g_next_ahb_uid, 1ULL, __ATOMIC_RELAXED);
    s->w = w; s->h = h; s->is_shm = 1; s->is_linear = 1;
    return 1;
}

int import_temp_sync_sem(VkSemaphore sem, int fd, VkResult *out_res) {
    if (!sem || !g_vk.importSemaphoreFd) {
        if (out_res) *out_res = VK_ERROR_INITIALIZATION_FAILED;
        return 0;
    }
    VkImportSemaphoreFdInfoKHR isf = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR,
        .semaphore = sem,
        .flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT,
        .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
        .fd = fd,
    };
    VkResult r = g_vk.importSemaphoreFd(g_vk.dev, &isf);
    if (out_res) *out_res = r;
    return r == VK_SUCCESS;
}
