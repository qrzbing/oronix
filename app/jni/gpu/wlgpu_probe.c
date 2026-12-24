/*
 * Zero-side-effect read-only probe of Android's system Vulkan loader (libvulkan.so).
 * Never mutates g_vk, never acquires g_lock or g_vk_lock, and never preloads libhardware.so.
 * Keep libwlbridge.so at 0 static DT_NEEDED dependencies on libvulkan/libEGL/libGLESv2.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#define VK_USE_PLATFORM_ANDROID_KHR

#include "wlgpu.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#ifdef WLGPU_VK_HOST_TEST
extern const char *g_wlgpu_test_sysvk_path;
#endif

static void sanitize_device_name(const char *src, char *dst, size_t cap) {
    if (!dst || cap == 0) return;
    if (!src) {
        snprintf(dst, cap, "unknown");
        return;
    }
    size_t out = 0;
    size_t max_len = cap - 1;
    if (max_len > 96) max_len = 96;
    int prev_space = 1;
    for (size_t i = 0; src[i] != '\0' && out < max_len; i++) {
        unsigned char c = (unsigned char)src[i];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            if (!prev_space) {
                dst[out++] = ' ';
                prev_space = 1;
            }
            continue;
        }
        if (c < 0x20 || c > 0x7e) {
            dst[out++] = '_';
            prev_space = 0;
            continue;
        }
        if (c == '=' || c == '|') c = '-';
        dst[out++] = (char)c;
        prev_space = 0;
    }
    while (out > 0 && dst[out - 1] == ' ') out--;
    if (out == 0) {
        snprintf(dst, cap, "unknown");
    } else {
        dst[out] = '\0';
    }
}

static int probe_linear_mod_format(PFN_vkGetPhysicalDeviceFormatProperties2 gfp2,
                                   VkPhysicalDevice pd, VkFormat fmt) {
    if (!gfp2) return 0;
    VkDrmFormatModifierPropertiesListEXT ml = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT,
        .drmFormatModifierCount = 0,
        .pDrmFormatModifierProperties = NULL,
    };
    VkFormatProperties2 fp2 = {
        .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2,
        .pNext = &ml,
    };
    gfp2(pd, fmt, &fp2);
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
    gfp2(pd, fmt, &fp2);

    const VkFormatFeatureFlags need = VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;
    int ok = 0;
    uint32_t n = ml.drmFormatModifierCount < cnt ? ml.drmFormatModifierCount : cnt;
    for (uint32_t i = 0; i < n; i++) {
        if (mods[i].drmFormatModifier == WLGPU_MOD_LINEAR &&
            mods[i].drmFormatModifierPlaneCount == 1 &&
            (mods[i].drmFormatModifierTilingFeatures & need) == need) {
            ok = 1;
            break;
        }
    }
    if (mods != stack_mods) free(mods);
    return ok;
}

static VkPhysicalDevice pick_preferred_pd(PFN_vkGetPhysicalDeviceProperties gpdp,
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

int wlgpu_probe_system_vulkan(char *out_buf, size_t out_cap) {
    if (!out_buf || out_cap == 0) return 0;
    out_buf[0] = '\0';

    void *vk_lib = NULL;
#ifdef WLGPU_VK_HOST_TEST
    if (g_wlgpu_test_sysvk_path && g_wlgpu_test_sysvk_path[0]) {
        vk_lib = dlopen(g_wlgpu_test_sysvk_path, RTLD_NOW | RTLD_LOCAL);
    }
#else
    vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!vk_lib) {
        vk_lib = dlopen("/system/lib64/libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    }
#endif
    if (!vk_lib) {
        snprintf(out_buf, out_cap, "err=dlopen_failed");
        return 0;
    }

    VkInstance inst = VK_NULL_HANDLE;
    PFN_vkDestroyInstance destroyInstance = NULL;
    int rc = 0;

    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(vk_lib, "vkGetInstanceProcAddr");
    if (!gipa) {
        snprintf(out_buf, out_cap, "err=no_gipa");
        goto cleanup;
    }

    PFN_vkEnumerateInstanceVersion eiv =
        (PFN_vkEnumerateInstanceVersion)gipa(NULL, "vkEnumerateInstanceVersion");
    uint32_t inst_api = VK_API_VERSION_1_0;
    if (eiv && eiv(&inst_api) != VK_SUCCESS) {
        inst_api = VK_API_VERSION_1_0;
    }
    uint32_t req_api = (inst_api >= VK_API_VERSION_1_1) ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;

    PFN_vkCreateInstance ci = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
    if (!ci) {
        snprintf(out_buf, out_cap, "err=no_create_instance");
        goto cleanup;
    }

    VkApplicationInfo ai = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .apiVersion = req_api,
    };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &ai,
    };
    VkResult ir = ci(&ici, NULL, &inst);
    if (ir != VK_SUCCESS || !inst) {
        snprintf(out_buf, out_cap, "err=create_instance(%d)", (int)ir);
        goto cleanup;
    }

    destroyInstance = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices epd =
        (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties gpdp =
        (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    PFN_vkEnumerateDeviceExtensionProperties edep =
        (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
    if (!epd || !gpdp || !edep) {
        snprintf(out_buf, out_cap, "err=missing_instance_syms");
        goto cleanup;
    }

    uint32_t nd = 0;
    if (epd(inst, &nd, NULL) != VK_SUCCESS || nd == 0) {
        snprintf(out_buf, out_cap, "err=no_physical_device");
        goto cleanup;
    }
    VkPhysicalDevice pds[8];
    uint32_t fetch_nd = nd < 8 ? nd : 8;
    VkResult er = epd(inst, &fetch_nd, pds);
    if ((er != VK_SUCCESS && er != VK_INCOMPLETE) || fetch_nd == 0) {
        snprintf(out_buf, out_cap, "err=enum_pd_failed(%d)", (int)er);
        goto cleanup;
    }

    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    VkPhysicalDevice pd = pick_preferred_pd(gpdp, pds, fetch_nd, &props);

    int has_mem_fd = 0, has_dmabuf = 0, has_drm_mod = 0, has_ahb = 0;
    int has_fence_fd = 0, has_sem_fd = 0;

    uint32_t ecnt = 0;
    if (edep(pd, NULL, &ecnt, NULL) == VK_SUCCESS && ecnt > 0) {
        if (ecnt > 2048) ecnt = 2048;
        VkExtensionProperties *exts = calloc(ecnt, sizeof(*exts));
        if (exts) {
            uint32_t fetched = ecnt;
            VkResult xr = edep(pd, NULL, &fetched, exts);
            if (xr == VK_SUCCESS || xr == VK_INCOMPLETE) {
                if (fetched > ecnt) fetched = ecnt;
                for (uint32_t i = 0; i < fetched; i++) {
                    const char *n = exts[i].extensionName;
                    if (strcmp(n, "VK_KHR_external_memory_fd") == 0) has_mem_fd = 1;
                    else if (strcmp(n, "VK_EXT_external_memory_dma_buf") == 0) has_dmabuf = 1;
                    else if (strcmp(n, "VK_EXT_image_drm_format_modifier") == 0) has_drm_mod = 1;
                    else if (strcmp(n, "VK_ANDROID_external_memory_android_hardware_buffer") == 0) has_ahb = 1;
                    else if (strcmp(n, "VK_KHR_external_fence_fd") == 0) has_fence_fd = 1;
                    else if (strcmp(n, "VK_KHR_external_semaphore_fd") == 0) has_sem_fd = 1;
                }
            }
            free(exts);
        }
    }

    int has_sync_fd = 0;
    int has_lin_mod = 0;
    if (req_api >= VK_API_VERSION_1_1 && props.apiVersion >= VK_API_VERSION_1_1) {
        if (has_drm_mod) {
            PFN_vkGetPhysicalDeviceFormatProperties2 gfp2 =
                (PFN_vkGetPhysicalDeviceFormatProperties2)gipa(inst, "vkGetPhysicalDeviceFormatProperties2");
            has_lin_mod = probe_linear_mod_format(gfp2, pd, VK_FORMAT_B8G8R8A8_UNORM) &&
                          probe_linear_mod_format(gfp2, pd, VK_FORMAT_R8G8B8A8_UNORM);
        }
        if (has_fence_fd && has_sem_fd) {
            PFN_vkGetPhysicalDeviceExternalFenceProperties gefp =
                (PFN_vkGetPhysicalDeviceExternalFenceProperties)gipa(inst, "vkGetPhysicalDeviceExternalFenceProperties");
            PFN_vkGetPhysicalDeviceExternalSemaphoreProperties gesp =
                (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)gipa(inst, "vkGetPhysicalDeviceExternalSemaphoreProperties");
            if (gefp && gesp) {
                VkPhysicalDeviceExternalFenceInfo efi = {
                    .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_FENCE_INFO,
                    .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT,
                };
                VkExternalFenceProperties efp = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES };
                gefp(pd, &efi, &efp);
                VkPhysicalDeviceExternalSemaphoreInfo esi = {
                    .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO,
                    .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
                };
                VkExternalSemaphoreProperties esp = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES };
                gesp(pd, &esi, &esp);
                has_sync_fd = ((efp.externalFenceFeatures & VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT) != 0) &&
                              ((esp.externalSemaphoreFeatures & VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT) != 0);
            }
        }
    }

    char dev_name[100];
    sanitize_device_name(props.deviceName, dev_name, sizeof(dev_name));
    snprintf(out_buf, out_cap,
             "dev=%s api=%u.%u.%u drv=0x%x mem_fd=%d dmabuf=%d drm_mod=%d ahb=%d fence_fd=%d sem_fd=%d sync_fd=%d lin_mod=%d",
             dev_name,
             VK_API_VERSION_MAJOR(props.apiVersion),
             VK_API_VERSION_MINOR(props.apiVersion),
             VK_API_VERSION_PATCH(props.apiVersion),
             (unsigned)props.driverVersion,
             has_mem_fd, has_dmabuf, has_drm_mod, has_ahb,
             has_fence_fd, has_sem_fd, has_sync_fd, has_lin_mod);
    rc = 1;

cleanup:
    if (inst && destroyInstance) destroyInstance(inst, NULL);
    if (vk_lib) dlclose(vk_lib);
    return rc;
}
