/*
 * Minimal host-test stub for Android <android/surface_control.h>.
 * Used when compiling wlgpu_sc_test on Linux hosts via -Iapp/test/stubs.
 */
#ifndef ORONIX_TEST_ANDROID_SURFACE_CONTROL_H
#define ORONIX_TEST_ANDROID_SURFACE_CONTROL_H

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <android/rect.h>
#include <stdint.h>

typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;

typedef void (*ASurfaceTransaction_OnComplete)(void *context, ASurfaceTransactionStats *stats);

enum {
    ASURFACE_TRANSACTION_TRANSPARENCY_TRANSPARENT = 0,
    ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT = 1,
    ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE = 2,
};

enum {
    ASURFACE_TRANSACTION_VISIBILITY_HIDE = 0,
    ASURFACE_TRANSACTION_VISIBILITY_SHOW = 1,
};

ASurfaceControl *ASurfaceControl_createFromWindow(ANativeWindow *parent, const char *debug_name);
void ASurfaceControl_release(ASurfaceControl *surface_control);

ASurfaceTransaction *ASurfaceTransaction_create(void);
void ASurfaceTransaction_delete(ASurfaceTransaction *transaction);
void ASurfaceTransaction_apply(ASurfaceTransaction *transaction);
void ASurfaceTransaction_reparent(ASurfaceTransaction *transaction,
                                  ASurfaceControl *surface_control,
                                  ASurfaceControl *new_parent);
void ASurfaceTransaction_setVisibility(ASurfaceTransaction *transaction,
                                       ASurfaceControl *surface_control,
                                       int8_t visibility);
void ASurfaceTransaction_setZOrder(ASurfaceTransaction *transaction,
                                   ASurfaceControl *surface_control,
                                   int32_t z_order);
void ASurfaceTransaction_setBuffer(ASurfaceTransaction *transaction,
                                   ASurfaceControl *surface_control,
                                   AHardwareBuffer *buffer,
                                   int acquire_fence_fd);
void ASurfaceTransaction_setGeometry(ASurfaceTransaction *transaction,
                                     ASurfaceControl *surface_control,
                                     const ARect *source,
                                     const ARect *destination,
                                     int32_t transform);
void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction *transaction,
                                               ASurfaceControl *surface_control,
                                               int8_t transparency);
void ASurfaceTransaction_setOnComplete(ASurfaceTransaction *transaction,
                                       void *context,
                                       ASurfaceTransaction_OnComplete func);
int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats *stats,
                                                       ASurfaceControl *surface_control);

#endif /* ORONIX_TEST_ANDROID_SURFACE_CONTROL_H */
