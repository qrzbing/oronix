/* Stub libhardware.so for Android app namespaces where /system/lib64/libhardware.so is private.
 * Also exports unversioned C11 call_once() forwarding to pthread_once() so Host Vulkan ICDs
 * compiled against NDK API >= 30 (importing call_once@LIBC_R) can load on Android 10 (API 29). */
#include <errno.h>
#include <pthread.h>

__attribute__((visibility("default")))
int hw_get_module(const char *id, const void **module) {
    (void)id;
    if (module) *module = 0;
    return -ENOENT;
}

/* Do NOT include <threads.h>: NDK 30 declares call_once with __RENAME(pthread_once), which would
 * rename this exported symbol away from "call_once". On Android Bionic, once_flag is ABI-identical
 * to pthread_once_t (typedef int pthread_once_t; ONCE_FLAG_INIT == PTHREAD_ONCE_INIT == 0). */
__attribute__((visibility("default")))
void call_once(pthread_once_t *flag, void (*func)(void)) {
    if (!flag || !func) return;
    (void)pthread_once(flag, func);
}
