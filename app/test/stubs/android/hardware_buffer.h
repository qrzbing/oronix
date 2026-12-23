/*
 * Minimal host-test stub for Android <android/hardware_buffer.h>.
 */
#ifndef ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H
#define ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H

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

void AHardwareBuffer_release(AHardwareBuffer *buffer);

#endif /* ORONIX_TEST_ANDROID_HARDWARE_BUFFER_H */
