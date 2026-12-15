/*
 * Minimal zero-DT_NEEDED LD_PRELOAD shim for glibc/musl Linux guests running Mesa Zink
 * on unrooted Android (where /dev/dri/renderD128 is blocked by SELinux).
 *
 * Mesa's eglInitialize() clears disp->Options.Zink after DRM init fails, dropping back
 * to wl_shm CPU readback instead of Kopper Vulkan WSI. Returning "1" for
 * LIBGL_ALWAYS_SOFTWARE only when queried from libEGL_mesa routes straight into the
 * swrast+Zink (Kopper -> zwp_linux_dmabuf_v1) path without forcing Zink onto a CPU GPU.
 */
#include <stddef.h>

typedef struct {
    const char *dli_fname;
    void *dli_fbase;
    const char *dli_sname;
    void *dli_saddr;
} Dl_info;

extern void *dlsym(void *handle, const char *symbol);
extern int dladdr(const void *addr, Dl_info *info);
extern int access(const char *path, int mode);
#define RTLD_NEXT ((void *)-1)

static int streq(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static int has_sub(const char *s, const char *sub) {
    if (!s) return 0;
    for (; *s; s++) {
        const char *a = s, *b = sub;
        while (*b && *a == *b) { a++; b++; }
        if (!*b) return 1;
    }
    return 0;
}

__attribute__((visibility("default")))
char *getenv(const char *name) {
    static char *(*real_getenv)(const char *);
    char *(*fn)(const char *) = __atomic_load_n(&real_getenv, __ATOMIC_ACQUIRE);
    if (!fn) {
        fn = (char *(*)(const char *))dlsym(RTLD_NEXT, "getenv");
        if (!fn) return NULL;
        __atomic_store_n(&real_getenv, fn, __ATOMIC_RELEASE);
    }
    char *val = fn(name);
    if (!val && name && name[0] == 'L' && streq(name, "LIBGL_ALWAYS_SOFTWARE")) {
        const char *drv = fn("MESA_LOADER_DRIVER_OVERRIDE");
        const char *wl = fn("WAYLAND_DISPLAY");
        if (drv && streq(drv, "zink") && wl && wl[0] && access("/dev/dri/renderD128", 4) != 0) {
            Dl_info di = {0};
            if (dladdr(__builtin_return_address(0), &di) && has_sub(di.dli_fname, "libEGL_mesa")) {
                return "1";
            }
        }
    }
    return val;
}
