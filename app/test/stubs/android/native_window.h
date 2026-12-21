#ifndef ORONIX_TEST_ANDROID_NATIVE_WINDOW_H
#define ORONIX_TEST_ANDROID_NATIVE_WINDOW_H
#include <stdint.h>

typedef struct ANativeWindow { int dummy; } ANativeWindow;
typedef struct ANativeWindow_Buffer {
    int32_t width, height, stride, format;
    void *bits;
} ANativeWindow_Buffer;

#define AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM 1

static inline void ANativeWindow_acquire(ANativeWindow *w) { (void)w; }
static inline void ANativeWindow_release(ANativeWindow *w) { (void)w; }
static inline int32_t ANativeWindow_getWidth(ANativeWindow *w) { (void)w; return 0; }
static inline int32_t ANativeWindow_getHeight(ANativeWindow *w) { (void)w; return 0; }
static inline int32_t ANativeWindow_getFormat(ANativeWindow *w) { (void)w; return 0; }
static inline int32_t ANativeWindow_setBuffersGeometry(ANativeWindow *w, int32_t a, int32_t b, int32_t f) {
    (void)w; (void)a; (void)b; (void)f; return -1;
}
static inline int32_t ANativeWindow_lock(ANativeWindow *w, ANativeWindow_Buffer *b, void *r) {
    (void)w; (void)b; (void)r; return -1;
}
static inline int32_t ANativeWindow_unlockAndPost(ANativeWindow *w) { (void)w; return 0; }
#endif
