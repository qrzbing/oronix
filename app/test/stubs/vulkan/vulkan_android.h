/*
 * Minimal host-test stub for <vulkan/vulkan_android.h>.
 */
#ifndef ORONIX_TEST_VULKAN_ANDROID_H
#define ORONIX_TEST_VULKAN_ANDROID_H

#include <android/hardware_buffer.h>
#include <vulkan/vulkan.h>

#define VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID 0x00000400U
#define VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID       1000129001
#define VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID      1000129003

typedef struct VkAndroidHardwareBufferPropertiesANDROID {
    VkStructureType sType;
    void *pNext;
    VkDeviceSize allocationSize;
    uint32_t memoryTypeBits;
} VkAndroidHardwareBufferPropertiesANDROID;

typedef struct VkImportAndroidHardwareBufferInfoANDROID {
    VkStructureType sType;
    const void *pNext;
    struct AHardwareBuffer *buffer;
} VkImportAndroidHardwareBufferInfoANDROID;

typedef VkResult (*PFN_vkGetAndroidHardwareBufferPropertiesANDROID)(
    VkDevice, const struct AHardwareBuffer *, VkAndroidHardwareBufferPropertiesANDROID *);

#endif /* ORONIX_TEST_VULKAN_ANDROID_H */
