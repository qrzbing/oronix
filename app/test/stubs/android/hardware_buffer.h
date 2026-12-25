/*
 * Minimal host-test stub for Android <android/hardware_buffer.h>.
 */
#ifndef ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H
#define ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H

#include <android/rect.h>
#include <stdint.h>

typedef struct AHardwareBuffer AHardwareBuffer;

typedef struct AHardwareBuffer_Desc {
    uint32_t width;
    uint32_t height;
    uint32_t layers;
    uint32_t format;
    uint64_t usage;
    uint32_t stride;
    uint32_t rfu0;
    uint64_t rfu1;
} AHardwareBuffer_Desc;

#define AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN      (1ULL << 1)
#define AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN     (1ULL << 5)
#define AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE   (1ULL << 8)
#define AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT    (1ULL << 9)
#define AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY    (1ULL << 11)

int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **outBuffer);
void AHardwareBuffer_release(AHardwareBuffer *buffer);
int AHardwareBuffer_lock(AHardwareBuffer *buffer, uint64_t usage, int32_t fence,
                         const ARect *rect, void **outVirtualAddress);
int AHardwareBuffer_unlock(AHardwareBuffer *buffer, int32_t *fence);
void AHardwareBuffer_describe(const AHardwareBuffer *buffer, AHardwareBuffer_Desc *outDesc);

#endif /* ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H */
