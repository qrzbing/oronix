/*
 * Minimal zero-DT_NEEDED LD_PRELOAD shim for Linux guests running Mesa Zink
 * on unrooted Android (where /dev/dri/renderD128 is blocked by SELinux).
 * On musl guests (where dlvsym is absent), acts as a transparent passthrough
 * by resolving dlsym/getenv directly from libc.musl via dl_iterate_phdr.
 *
 * 1. Mesa's eglInitialize() clears disp->Options.Zink after DRM init fails, dropping
 *    back to wl_shm CPU readback instead of Kopper Vulkan WSI. Returning "1" for
 *    LIBGL_ALWAYS_SOFTWARE only when queried from libEGL_mesa routes straight into
 *    the swrast+Zink (Kopper -> zwp_linux_dmabuf_v1) path without forcing a CPU GPU.
 * 2. When the main binary exports its own getenv (e.g. Firefox mozglue), it shadows
 *    LD_PRELOAD in libEGL_mesa's R_*_GLOB_DAT slot; rebind that slot before
 *    eglInitialize() while keeping the binary's getenv as the underlying lookup.
 * 3. When ORONIX_EGL_HIDE_SW_DEVICE=1 (set by the Firefox recipe, not Electron/ANGLE),
 *    hide EGL_MESA_device_software from eglQueryDevicesEXT() so Firefox skips the
 *    pbuffer-only software EGLDevice (which lacks EGL_WINDOW_BIT) and picks Wayland.
 * 4. Linux Turnip (KGSL) and PanVK (Mali kbase) still advertise VK_KHR_display (and its
 *    DRM direct-display dependents), causing wgpu-hal (Veloren, Zed, etc.) to enable it and
 *    fail vkEnumeratePhysicalDevices with VK_ERROR_INITIALIZATION_FAILED ("I can't KHR_display").
 *    Filter those extensions out at vk_icdGetInstanceProcAddr on KGSL and Mali devices.
 * 5. Chromium / Electron Ozone Wayland requires a DRM render node + GBM (dmabuf) to enable
 *    hardware gpu_compositing over ANGLE Vulkan (Turnip / PanVK) + zwp_linux_dmabuf_v1, even
 *    though /dev/dri/renderD128 is blocked by Android SELinux. When host dmabuf is active
 *    (/run/user/0/wl-dmabuf) on KGSL or Mali devices, expose a virtual render node
 *    (/dev/dri/renderD191, hidden from Mesa/Zink so Firefox stays untouched) backed by
 *    /dev/dma_heap/system (DMA_HEAP_IOCTL_ALLOC) + a lightweight virtual libgbm shim.
 */
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>

typedef struct {
    const char *dli_fname;
    void *dli_fbase;
    const char *dli_sname;
    void *dli_saddr;
} Dl_info;

typedef struct {
    uint32_t p_type, p_flags;
    uint64_t p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align;
} Elf64_Phdr;

typedef struct {
    int64_t d_tag;
    uint64_t d_val;
} Elf64_Dyn;

typedef struct {
    uint32_t st_name;
    uint8_t st_info, st_other;
    uint16_t st_shndx;
    uint64_t st_value, st_size;
} Elf64_Sym;

typedef struct {
    uint64_t r_offset, r_info;
    int64_t r_addend;
} Elf64_Rela;

typedef struct {
    char extensionName[256];
    uint32_t specVersion;
} VkExtensionProperties;

struct dl_phdr_info {
    uint64_t dlpi_addr;
    const char *dlpi_name;
    const Elf64_Phdr *dlpi_phdr;
    uint16_t dlpi_phnum;
};

__attribute__((weak)) extern void *dlvsym(void *handle, const char *symbol, const char *version);
extern int dladdr(const void *addr, Dl_info *info);
extern int dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, size_t, void *), void *data);
extern int mprotect(void *addr, size_t len, int prot);
extern unsigned long getauxval(unsigned long type);
extern int access(const char *path, int mode);

void *dlsym(void *handle, const char *symbol);
char *getenv(const char *name);

#define RTLD_DEFAULT ((void *)0)
#define RTLD_NEXT    ((void *)-1)
#define PROT_READ    1
#define PROT_WRITE   2
#define AT_PAGESZ    6
#define PT_DYNAMIC   2U
#define PT_GNU_RELRO 0x6474e552U
#define DT_NULL      0
#define DT_PLTRELSZ  2
#define DT_HASH      4
#define DT_STRTAB    5
#define DT_SYMTAB    6
#define DT_RELA      7
#define DT_RELASZ    8
#define DT_SONAME    14
#define DT_PLTREL    20
#define DT_JMPREL    23
#define DT_GNU_HASH  0x6ffffef5L
#define EGL_EXTENSIONS 0x3055
#define MAX_ICD_INST_EXTS 96U
#define VK_INCOMPLETE 5
#define VK_ERROR_INITIALIZATION_FAILED (-3)

static char *(*g_real_getenv)(const char *);
static char *(*g_def_getenv)(const char *);
static void *(*g_real_dlsym)(void *, const char *);
static int (*g_real_open)(const char *, int, ...);
static int (*g_real_openat)(int, const char *, int, ...);
static int (*g_real_ioctl)(int, unsigned long, ...);
static void *(*g_real_gpa)(const char *);
static unsigned int (*g_real_init)(void *, int *, int *);
static unsigned int (*g_real_qd)(int, void **, int *);
static const char *(*g_real_qds)(void *, int);
static void *(*g_real_icd_gipa)(void *, const char *);
static void *(*g_real_icd_gdpa)(void *, const char *);
static int32_t (*g_real_icd_qwi)(void *);
static int32_t (*g_real_icd_qpresent)(void *, const void *);
static int32_t (*g_real_icd_enum_exts)(const char *, uint32_t *, VkExtensionProperties *);
static int g_rebind_lock;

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

static int is_ptr_reloc(uint32_t rtype) {
#if defined(__aarch64__)
    return rtype == 1025U || rtype == 1026U || rtype == 257U;
#elif defined(__x86_64__)
    return rtype == 6U || rtype == 7U || rtype == 1U;
#else
    (void)rtype;
    return 0;
#endif
}

static uintptr_t dyn_ptr(uint64_t base, uint64_t val) {
    if (!val) return 0;
    return (uintptr_t)(val < base ? base + val : val);
}

static uint32_t elf_hash(const char *s) {
    uint32_t h = 0, g;
    for (; *s; s++) {
        h = (h << 4) + (unsigned char)*s;
        g = h & 0xf0000000U;
        if (g) h ^= g >> 24;
        h &= ~g;
    }
    return h;
}

static uint32_t gnu_hash(const char *s) {
    uint32_t h = 5381U;
    for (; *s; s++) h = (h << 5) + h + (unsigned char)*s;
    return h;
}

static void *lookup_dyn_sym(uint64_t base, const Elf64_Dyn *dyn, const char *name) {
    const Elf64_Sym *symtab = NULL;
    const char *strtab = NULL;
    const uint32_t *sysv = NULL, *gnu = NULL;
    for (; dyn->d_tag != DT_NULL; dyn++) {
        if (dyn->d_tag == DT_SYMTAB) symtab = (const Elf64_Sym *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_HASH) sysv = (const uint32_t *)dyn_ptr(base, dyn->d_val);
        else if (dyn->d_tag == DT_GNU_HASH) gnu = (const uint32_t *)dyn_ptr(base, dyn->d_val);
    }
    if (!symtab || !strtab) return NULL;
    if (sysv && sysv[0] > 0 && sysv[1] > 0) {
        const uint32_t *buckets = sysv + 2, *chains = buckets + sysv[0];
        for (uint32_t i = buckets[elf_hash(name) % sysv[0]]; i && i < sysv[1]; i = chains[i]) {
            if (symtab[i].st_shndx != 0 && streq(strtab + symtab[i].st_name, name)) {
                return (void *)(uintptr_t)(base + symtab[i].st_value);
            }
        }
    } else if (gnu && gnu[0] > 0 && gnu[2] > 0) {
        const uint64_t *bloom = (const uint64_t *)(gnu + 4);
        const uint32_t *buckets = (const uint32_t *)(bloom + gnu[2]);
        const uint32_t *chains = buckets + gnu[0];
        uint32_t h = gnu_hash(name), symoff = gnu[1], i = buckets[h % gnu[0]];
        if (i < symoff) return NULL;
        for (;; i++) {
            uint32_t c = chains[i - symoff];
            if ((c | 1U) == (h | 1U) && symtab[i].st_shndx != 0 && streq(strtab + symtab[i].st_name, name)) {
                return (void *)(uintptr_t)(base + symtab[i].st_value);
            }
            if (c & 1U) break;
        }
    }
    return NULL;
}

struct libc_syms {
    uint64_t self_base;
    void *dlsym_fn, *getenv_fn, *open_fn, *openat_fn, *ioctl_fn;
    void *fb_dlsym, *fb_getenv, *fb_open, *fb_openat, *fb_ioctl;
};

int open(const char *path, int flags, ...);
int openat(int dirfd, const char *path, int flags, ...);
int ioctl(int fd, unsigned long req, ...);

static int resolve_nonglibc_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    struct libc_syms *st = (struct libc_syms *)data;
    if (st->self_base && info->dlpi_addr == st->self_base) return 0;
    const Elf64_Dyn *dyn = NULL;
    for (uint16_t i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn *)(uintptr_t)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;
    const char *strtab = NULL, *soname = NULL;
    uint64_t soname_off = (uint64_t)-1;
    for (const Elf64_Dyn *d = dyn; d->d_tag != DT_NULL; d++) {
        if (d->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(info->dlpi_addr, d->d_val);
        else if (d->d_tag == DT_SONAME) soname_off = d->d_val;
    }
    if (strtab && soname_off != (uint64_t)-1) soname = strtab + soname_off;
    void *ds = lookup_dyn_sym(info->dlpi_addr, dyn, "dlsym");
    void *ge = lookup_dyn_sym(info->dlpi_addr, dyn, "getenv");
    void *op = lookup_dyn_sym(info->dlpi_addr, dyn, "open");
    void *oa = lookup_dyn_sym(info->dlpi_addr, dyn, "openat");
    void *io = lookup_dyn_sym(info->dlpi_addr, dyn, "ioctl");
    if (ds == (void *)dlsym) ds = NULL;
    if (ge == (void *)getenv) ge = NULL;
    if (op == (void *)open) op = NULL;
    if (oa == (void *)openat) oa = NULL;
    if (io == (void *)ioctl) io = NULL;
    if (has_sub(soname, "libc.musl-") || has_sub(info->dlpi_name, "ld-musl-")) {
        if (ds) st->dlsym_fn = ds;
        if (ge) st->getenv_fn = ge;
        if (op) st->open_fn = op;
        if (oa) st->openat_fn = oa;
        if (io) st->ioctl_fn = io;
        return (st->dlsym_fn && st->getenv_fn && st->open_fn && st->openat_fn && st->ioctl_fn) ? 1 : 0;
    }
    if (!st->fb_dlsym && ds) st->fb_dlsym = ds;
    if (!st->fb_getenv && ge) st->fb_getenv = ge;
    if (!st->fb_open && op) st->fb_open = op;
    if (!st->fb_openat && oa) st->fb_openat = oa;
    if (!st->fb_ioctl && io) st->fb_ioctl = io;
    return 0;
}

static void resolve_nonglibc_syms(void) {
    if (dlvsym) return;
    if (__atomic_load_n(&g_real_dlsym, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_openat, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_ioctl, __ATOMIC_ACQUIRE)) return;
    Dl_info self_di = {0};
    struct libc_syms st = {0};
    if (dladdr((void *)resolve_nonglibc_cb, &self_di)) {
        st.self_base = (uint64_t)(uintptr_t)self_di.dli_fbase;
    }
    dl_iterate_phdr(resolve_nonglibc_cb, &st);
    void *ds = st.dlsym_fn ? st.dlsym_fn : st.fb_dlsym;
    void *ge = st.getenv_fn ? st.getenv_fn : st.fb_getenv;
    void *op = st.open_fn ? st.open_fn : st.fb_open;
    void *oa = st.openat_fn ? st.openat_fn : st.fb_openat;
    void *io = st.ioctl_fn ? st.ioctl_fn : st.fb_ioctl;
    if (ds) __atomic_store_n(&g_real_dlsym, (void *(*)(void *, const char *))ds, __ATOMIC_RELEASE);
    if (ge) __atomic_store_n(&g_real_getenv, (char *(*)(const char *))ge, __ATOMIC_RELEASE);
    if (op) __atomic_store_n(&g_real_open, (int (*)(const char *, int, ...))op, __ATOMIC_RELEASE);
    if (oa) __atomic_store_n(&g_real_openat, (int (*)(int, const char *, int, ...))oa, __ATOMIC_RELEASE);
    if (io) __atomic_store_n(&g_real_ioctl, (int (*)(int, unsigned long, ...))io, __ATOMIC_RELEASE);
}

__attribute__((constructor))
static void zinkkopper_init(void) {
    /* Resolve musl symbols eagerly before getenv/dlsym can be called from other constructors. */
    resolve_nonglibc_syms();
}

static void *(*get_real_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_real_dlsym, __ATOMIC_ACQUIRE);
    if (!fn) {
        void *(*dvs)(void *, const char *, const char *) = dlvsym;
        if (dvs) {
            fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.34");
#if defined(__aarch64__)
            if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.17");
#elif defined(__x86_64__)
            if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.2.5");
#endif
            if (fn) __atomic_store_n(&g_real_dlsym, fn, __ATOMIC_RELEASE);
        } else {
            resolve_nonglibc_syms();
            fn = __atomic_load_n(&g_real_dlsym, __ATOMIC_ACQUIRE);
        }
    }
    return fn;
}

static char *(*get_real_getenv(void))(const char *) {
    char *(*fn)(const char *) = __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE);
    if (!fn) {
        if (!dlvsym) {
            resolve_nonglibc_syms();
            return __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE);
        }
        void *(*ds)(void *, const char *) = get_real_dlsym();
        if (!ds) return NULL;
        fn = (char *(*)(const char *))ds(RTLD_NEXT, "getenv");
        if (fn) __atomic_store_n(&g_real_getenv, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

static int zink_active(char *(*fn)(const char *)) {
    const char *drv = fn("MESA_LOADER_DRIVER_OVERRIDE");
    const char *wl = fn("WAYLAND_DISPLAY");
    return drv && streq(drv, "zink") && wl && wl[0] && access("/dev/dri/renderD128", 4) != 0;
}

static int hide_sw_enabled(char *(*fn)(const char *)) {
    const char *hide = fn("ORONIX_EGL_HIDE_SW_DEVICE");
    return hide && streq(hide, "1");
}

static char *egl_getenv(const char *name) {
    char *(*fn)(const char *) = __atomic_load_n(&g_def_getenv, __ATOMIC_ACQUIRE);
    if (!fn) fn = get_real_getenv();
    if (!fn) return NULL;
    if (!dlvsym) return fn(name);
    char *val = fn(name);
    if (!val && name && name[0] == 'L' && streq(name, "LIBGL_ALWAYS_SOFTWARE") && zink_active(fn)) {
        return "1";
    }
    return val;
}

struct soname_match {
    uint64_t base;
    const char *fname;
    int matched;
};

static int soname_phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    struct soname_match *m = (struct soname_match *)data;
    if (info->dlpi_addr != m->base &&
        (!info->dlpi_name || !m->fname || !streq(info->dlpi_name, m->fname))) {
        return 0;
    }
    const Elf64_Dyn *dyn = NULL;
    for (uint16_t i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn *)(uintptr_t)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;
    const char *strtab = NULL;
    uint64_t soname_off = (uint64_t)-1;
    for (; dyn->d_tag != DT_NULL; dyn++) {
        if (dyn->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(info->dlpi_addr, dyn->d_val);
        else if (dyn->d_tag == DT_SONAME) soname_off = dyn->d_val;
    }
    if (strtab && soname_off != (uint64_t)-1) {
        const char *sn = strtab + soname_off;
        if (streq(sn, "libEGL.so.1") || streq(sn, "libEGL_mesa.so.0")) m->matched = 1;
    }
    return 1;
}

static int is_sys_egl(void *p) {
    Dl_info di = {0};
    if (!p || !dladdr(p, &di)) return 0;
    if (has_sub(di.dli_fname, "libEGL_mesa") || has_sub(di.dli_fname, "libEGL.so.1")) return 1;
    /* Firefox dlopens unversioned /usr/lib/libEGL.so; check DT_SONAME to exclude ANGLE's libEGL.so */
    if (!has_sub(di.dli_fname, "libEGL")) return 0;
    struct soname_match m = {(uint64_t)(uintptr_t)di.dli_fbase, di.dli_fname, 0};
    dl_iterate_phdr(soname_phdr_cb, &m);
    return m.matched;
}

static void patch_rela(uint64_t base, const Elf64_Rela *rela, size_t sz,
                       const Elf64_Sym *symtab, const char *strtab,
                       size_t pgsz, uintptr_t relro_lo, uintptr_t relro_hi) {
    if (!rela || !symtab || !strtab || !sz) return;
    for (size_t i = 0; i < sz / sizeof(Elf64_Rela); i++) {
        uint32_t si = (uint32_t)(rela[i].r_info >> 32);
        if (!si || !is_ptr_reloc((uint32_t)rela[i].r_info)) continue;
        if (!streq(strtab + symtab[si].st_name, "getenv")) continue;
        void **slot = (void **)(uintptr_t)(base + rela[i].r_offset);
        if (__atomic_load_n(slot, __ATOMIC_ACQUIRE) == (void *)egl_getenv) continue;
        uintptr_t pg = (uintptr_t)slot & ~(pgsz - 1);
        /* glibc only mprotects complete RELRO pages; leave a partial tail page writable */
        int was_ro = relro_hi > relro_lo && pg >= (relro_lo & ~(pgsz - 1)) && pg + pgsz <= relro_hi;
        if (mprotect((void *)pg, pgsz, PROT_READ | PROT_WRITE) == 0) {
            __atomic_store_n(slot, (void *)egl_getenv, __ATOMIC_RELEASE);
            mprotect((void *)pg, pgsz, was_ro ? PROT_READ : (PROT_READ | PROT_WRITE));
        }
    }
}

static int rebind_phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size; (void)data;
    if (!info->dlpi_name || !has_sub(info->dlpi_name, "libEGL_mesa")) return 0;
    const Elf64_Dyn *dyn = NULL;
    uintptr_t relro_lo = 0, relro_hi = 0;
    for (uint16_t i = 0; i < info->dlpi_phnum; i++) {
        const Elf64_Phdr *ph = &info->dlpi_phdr[i];
        if (ph->p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn *)(uintptr_t)(info->dlpi_addr + ph->p_vaddr);
        } else if (ph->p_type == PT_GNU_RELRO) {
            relro_lo = (uintptr_t)(info->dlpi_addr + ph->p_vaddr);
            relro_hi = relro_lo + (uintptr_t)ph->p_memsz;
        }
    }
    if (!dyn) return 0;
    const Elf64_Sym *symtab = NULL;
    const char *strtab = NULL;
    const Elf64_Rela *rela = NULL, *jmprel = NULL;
    size_t relasz = 0, pltrelsz = 0;
    uint64_t pltrel = DT_RELA;
    for (; dyn->d_tag != DT_NULL; dyn++) {
        if (dyn->d_tag == DT_SYMTAB) symtab = (const Elf64_Sym *)dyn_ptr(info->dlpi_addr, dyn->d_val);
        else if (dyn->d_tag == DT_STRTAB) strtab = (const char *)dyn_ptr(info->dlpi_addr, dyn->d_val);
        else if (dyn->d_tag == DT_RELA) rela = (const Elf64_Rela *)dyn_ptr(info->dlpi_addr, dyn->d_val);
        else if (dyn->d_tag == DT_RELASZ) relasz = (size_t)dyn->d_val;
        else if (dyn->d_tag == DT_JMPREL) jmprel = (const Elf64_Rela *)dyn_ptr(info->dlpi_addr, dyn->d_val);
        else if (dyn->d_tag == DT_PLTRELSZ) pltrelsz = (size_t)dyn->d_val;
        else if (dyn->d_tag == DT_PLTREL) pltrel = dyn->d_val;
    }
    size_t pgsz = (size_t)getauxval(AT_PAGESZ);
    if (pgsz < 4096 || (pgsz & (pgsz - 1)) != 0) pgsz = 4096;
    patch_rela(info->dlpi_addr, rela, relasz, symtab, strtab, pgsz, relro_lo, relro_hi);
    if (pltrel == DT_RELA) {
        patch_rela(info->dlpi_addr, jmprel, pltrelsz, symtab, strtab, pgsz, relro_lo, relro_hi);
    }
    return 0;
}

static void *find_shadowed_getenv(void) {
    void *(*ds)(void *, const char *) = get_real_dlsym();
    if (!ds) return NULL;
    void *def = ds(RTLD_DEFAULT, "getenv");
    Dl_info self_di = {0}, def_di = {0};
    if (!def || !dladdr((void *)egl_getenv, &self_di) || !dladdr(def, &def_di) ||
        def_di.dli_fbase == self_di.dli_fbase) {
        return NULL;
    }
    return def;
}

static void rebind_mesa_egl_getenv(void) {
    char *(*fn)(const char *) = get_real_getenv();
    if (!fn || !zink_active(fn)) return;
    /* Skip touching GOT/PLT unless another object (e.g. main exe) shadowed our getenv */
    void *def = find_shadowed_getenv();
    if (!def) return;
    __atomic_store_n(&g_def_getenv, (char *(*)(const char *))def, __ATOMIC_RELEASE);
    while (__atomic_exchange_n(&g_rebind_lock, 1, __ATOMIC_ACQUIRE)) {}
    dl_iterate_phdr(rebind_phdr_cb, NULL);
    __atomic_store_n(&g_rebind_lock, 0, __ATOMIC_RELEASE);
}

static unsigned int my_egl_init(void *dpy, int *maj, int *min) {
    rebind_mesa_egl_getenv();
    unsigned int (*fn)(void *, int *, int *) = __atomic_load_n(&g_real_init, __ATOMIC_ACQUIRE);
    return fn ? fn(dpy, maj, min) : 0U;
}

static unsigned int my_egl_query_devices(int max_devs, void **devs, int *num_devs) {
    unsigned int (*fn)(int, void **, int *) = __atomic_load_n(&g_real_qd, __ATOMIC_ACQUIRE);
    if (!fn) return 0U;
    char *(*ge)(const char *) = get_real_getenv();
    if (!ge || !hide_sw_enabled(ge) || !zink_active(ge)) {
        return fn(max_devs, devs, num_devs);
    }
    const char *(*qds)(void *, int) = __atomic_load_n(&g_real_qds, __ATOMIC_ACQUIRE);
    if (!qds) {
        void *(*gpa)(const char *) = __atomic_load_n(&g_real_gpa, __ATOMIC_ACQUIRE);
        if (gpa) {
            qds = (const char *(*)(void *, int))gpa("eglQueryDeviceStringEXT");
            if (qds) __atomic_store_n(&g_real_qds, qds, __ATOMIC_RELEASE);
        }
    }
    if (!qds) return fn(max_devs, devs, num_devs);
    int total = 0;
    if (!fn(0, NULL, &total) || total <= 0) {
        if (num_devs) *num_devs = 0;
        return 1U;
    }
    void *tmp[16];
    int cap = total < 16 ? total : 16;
    if (!fn(cap, tmp, &cap)) return 0U;
    int kept = 0;
    for (int i = 0; i < cap; i++) {
        if (has_sub(qds(tmp[i], EGL_EXTENSIONS), "EGL_MESA_device_software")) continue;
        if (devs && max_devs > 0 && kept < max_devs) devs[kept] = tmp[i];
        kept++;
    }
    if (num_devs) *num_devs = (devs && max_devs > 0 && kept > max_devs) ? max_devs : kept;
    return 1U;
}

static void *my_egl_gpa(const char *name) {
    void *(*gpa)(const char *) = __atomic_load_n(&g_real_gpa, __ATOMIC_ACQUIRE);
    if (!gpa) return NULL;
    void *p = gpa(name);
    if (!p || !name || name[0] != 'e') return p;
    if (streq(name, "eglInitialize") && p != (void *)my_egl_init) {
        __atomic_store_n(&g_real_init, (unsigned int (*)(void *, int *, int *))p, __ATOMIC_RELEASE);
        return (void *)my_egl_init;
    }
    if (streq(name, "eglQueryDevicesEXT") && p != (void *)my_egl_query_devices) {
        __atomic_store_n(&g_real_qd, (unsigned int (*)(int, void **, int *))p, __ATOMIC_RELEASE);
        return (void *)my_egl_query_devices;
    }
    if (streq(name, "eglQueryDeviceStringEXT")) {
        __atomic_store_n(&g_real_qds, (const char *(*)(void *, int))p, __ATOMIC_RELEASE);
    }
    return p;
}

static int need_egl_wrap(void) {
    char *(*ge)(const char *) = get_real_getenv();
    return ge && zink_active(ge) && (hide_sw_enabled(ge) || find_shadowed_getenv() != NULL);
}

static int is_blocked_vk_ext(const char *name) {
    return streq(name, "VK_KHR_display")
        || streq(name, "VK_KHR_get_display_properties2")
        || streq(name, "VK_EXT_direct_mode_display")
        || streq(name, "VK_EXT_acquire_drm_display")
        || streq(name, "VK_EXT_acquire_xlib_display")
        || streq(name, "VK_EXT_display_surface_counter");
}

static void copy_vk_ext(VkExtensionProperties *dst, const VkExtensionProperties *src) {
    for (size_t i = 0; i < sizeof(dst->extensionName); i++) {
        char ch = src->extensionName[i];
        dst->extensionName[i] = ch;
        if (!ch) break;
    }
    dst->specVersion = src->specVersion;
}

static int32_t my_icd_enum_exts(const char *layer, uint32_t *pCount, VkExtensionProperties *pProps) {
    int32_t (*fn)(const char *, uint32_t *, VkExtensionProperties *) =
        __atomic_load_n(&g_real_icd_enum_exts, __ATOMIC_ACQUIRE);
    if (!fn) return VK_ERROR_INITIALIZATION_FAILED;
    if (layer || !pCount) return fn(layer, pCount, pProps);
    uint32_t raw_n = 0;
    int32_t r = fn(NULL, &raw_n, NULL);
    if (r < 0) return r;
    if (raw_n == 0) {
        *pCount = 0;
        return r;
    }
    if (raw_n > MAX_ICD_INST_EXTS) return fn(NULL, pCount, pProps);
    VkExtensionProperties tmp[MAX_ICD_INST_EXTS];
    uint32_t fetch = raw_n;
    r = fn(NULL, &fetch, tmp);
    if (r < 0) return r;
    uint32_t cap = pProps ? *pCount : 0;
    uint32_t kept = 0, copied = 0;
    for (uint32_t i = 0; i < fetch; i++) {
        if (is_blocked_vk_ext(tmp[i].extensionName)) continue;
        if (pProps && copied < cap) {
            copy_vk_ext(&pProps[copied], &tmp[i]);
            copied++;
        }
        kept++;
    }
    if (!pProps) {
        *pCount = kept;
        return 0;
    }
    *pCount = copied;
    return copied < kept ? VK_INCOMPLETE : 0;
}

static int vk_need_present_sync(void);

static int32_t my_icd_qpresent(void *queue, const void *pPresentInfo) {
    int32_t (*qwi)(void *) = __atomic_load_n(&g_real_icd_qwi, __ATOMIC_ACQUIRE);
    int32_t (*qp)(void *, const void *) = __atomic_load_n(&g_real_icd_qpresent, __ATOMIC_ACQUIRE);
    if (!qp) return VK_ERROR_INITIALIZATION_FAILED;
    if (qwi && queue) (void)qwi(queue);
    return qp(queue, pPresentInfo);
}

static void *my_icd_gdpa(void *dev, const char *name) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_real_icd_gdpa, __ATOMIC_ACQUIRE);
    if (!fn) return NULL;
    void *p = fn(dev, name);
    if (!p || !name || name[0] != 'v') return p;
    if (streq(name, "vkQueueWaitIdle")) {
        __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))p, __ATOMIC_RELEASE);
        return p;
    }
    if (streq(name, "vkQueuePresentKHR") && p != (void *)my_icd_qpresent && vk_need_present_sync()) {
        __atomic_store_n(&g_real_icd_qpresent, (int32_t (*)(void *, const void *))p, __ATOMIC_RELEASE);
        if (!__atomic_load_n(&g_real_icd_qwi, __ATOMIC_ACQUIRE)) {
            void *qwi = fn(dev, "vkQueueWaitIdle");
            if (qwi) __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))qwi, __ATOMIC_RELEASE);
        }
        return (void *)my_icd_qpresent;
    }
    return p;
}

static void *my_icd_gipa(void *inst, const char *name) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_real_icd_gipa, __ATOMIC_ACQUIRE);
    if (!fn) return NULL;
    void *p = fn(inst, name);
    if (!p || !name || name[0] != 'v') return p;
    if (!inst && streq(name, "vkEnumerateInstanceExtensionProperties") && p != (void *)my_icd_enum_exts) {
        __atomic_store_n(&g_real_icd_enum_exts,
            (int32_t (*)(const char *, uint32_t *, VkExtensionProperties *))p, __ATOMIC_RELEASE);
        return (void *)my_icd_enum_exts;
    }
    if (streq(name, "vkGetDeviceProcAddr") && p != (void *)my_icd_gdpa) {
        __atomic_store_n(&g_real_icd_gdpa, (void *(*)(void *, const char *))p, __ATOMIC_RELEASE);
        return (void *)my_icd_gdpa;
    }
    if (streq(name, "vkQueueWaitIdle")) {
        __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))p, __ATOMIC_RELEASE);
        return p;
    }
    if (streq(name, "vkQueuePresentKHR") && p != (void *)my_icd_qpresent && vk_need_present_sync()) {
        __atomic_store_n(&g_real_icd_qpresent, (int32_t (*)(void *, const void *))p, __ATOMIC_RELEASE);
        if (!__atomic_load_n(&g_real_icd_qwi, __ATOMIC_ACQUIRE)) {
            void *qwi = fn(inst, "vkQueueWaitIdle");
            if (qwi) __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))qwi, __ATOMIC_RELEASE);
        }
        return (void *)my_icd_qpresent;
    }
    return p;
}

static int is_android_non_drm_icd(const char *fname) {
    if (!fname) return 0;
    if ((has_sub(fname, "libvulkan_freedreno") || has_sub(fname, "turnip")) &&
        access("/dev/kgsl-3d0", 0) == 0) {
        return 1;
    }
    if ((has_sub(fname, "libvulkan_panfrost") || has_sub(fname, "panvk")) &&
        access("/dev/mali0", 0) == 0) {
        return 1;
    }
    return 0;
}

/* ============================================================================
 * Virtual DRM (/dev/dri/renderD191) + Virtual GBM (backed by /dev/dma_heap/system)
 * Enables Chromium / Electron Ozone Wayland hardware gpu_compositing over
 * ANGLE Vulkan (Turnip / PanVK) -> EGL_EXT_image_dma_buf_import -> zwp_linux_dmabuf_v1.
 * ============================================================================ */

#define VDRM_NODE_PATH        "/dev/dri/renderD191"
#define WL_DMABUF_MARKER_PATH "/run/user/0/wl-dmabuf"
#define DMA_HEAP_PATH         "/dev/dma_heap/system"
#define KGSL_PATH             "/dev/kgsl-3d0"
#define MALI_PATH             "/dev/mali0"

#define Z_DRM_IOCTL_VERSION   0xC0406400UL /* _IOWR('d', 0x00, struct drm_version) */
#define Z_DRM_IOCTL_GET_CAP   0xC010640CUL /* _IOWR('d', 0x0c, struct drm_get_cap) */

#define Z_AT_FDCWD       (-100)
#define Z_O_RDONLY       0
#define Z_O_RDWR         2
#define Z_O_CREAT        0100
#define Z_O_CLOEXEC      02000000
#if defined(__aarch64__)
#define Z_O_DIRECTORY    040000
#define Z_O_TMPFILE      (020000000 | Z_O_DIRECTORY)
#elif defined(__x86_64__)
#define Z_O_DIRECTORY    0200000
#define Z_O_TMPFILE      (020000000 | Z_O_DIRECTORY)
#else
#define Z_O_DIRECTORY    0200000
#define Z_O_TMPFILE      (020000000 | Z_O_DIRECTORY)
#endif
#define Z_NEED_OPEN_MODE(f) (((f) & Z_O_CREAT) || (((f) & Z_O_TMPFILE) == Z_O_TMPFILE))

#define Z_F_DUPFD_CLOEXEC 1030
#define Z_MAP_SHARED      0x01
#define Z_MAP_PRIVATE     0x02
#define Z_MAP_ANONYMOUS   0x20
#define Z_S_IFMT          0170000U
#define Z_S_IFCHR         0020000U

#define Z_DMA_HEAP_IOCTL_ALLOC           0xC0184800UL /* _IOWR('H', 0x0, struct z_dma_heap_alloc) */
#define Z_DMA_BUF_IOCTL_SYNC             0x40086200UL /* _IOW('b', 0x0, struct z_dma_buf_sync) */
#define Z_DMA_BUF_IOCTL_EXPORT_SYNC_FILE 0xC0086202UL /* _IOWR('b', 0x2, struct z_dma_buf_export_sync_file) */
#define Z_DMA_BUF_SYNC_READ              1ULL
#define Z_DMA_BUF_SYNC_WRITE             2ULL
#define Z_DMA_BUF_SYNC_RW                3ULL
#define Z_DMA_BUF_SYNC_START             0ULL
#define Z_DMA_BUF_SYNC_END               4ULL

struct z_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

struct z_dma_buf_sync {
    uint64_t flags;
};

struct z_dma_buf_export_sync_file {
    uint32_t flags;
    int32_t fd;
};

#if defined(__aarch64__)
#define Z_NR_ioctl        29L
#define Z_NR_fcntl        25L
#define Z_NR_faccessat    48L
#define Z_NR_openat       56L
#define Z_NR_close        57L
#define Z_NR_newfstatat   79L
#define Z_NR_fstat        80L
#define Z_NR_munmap       215L
#define Z_NR_mmap         222L

struct z_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint32_t st_mode;
    uint32_t st_nlink;
    uint32_t st_uid;
    uint32_t st_gid;
    uint64_t st_rdev;
    uint64_t __pad1;
    int64_t  st_size;
    int32_t  st_blksize;
    int32_t  __pad2;
    int64_t  st_blocks;
    uint64_t _rest[8];
};

static inline long z_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
}
#elif defined(__x86_64__)
#define Z_NR_close        3L
#define Z_NR_fstat        5L
#define Z_NR_mmap         9L
#define Z_NR_munmap       11L
#define Z_NR_ioctl        16L
#define Z_NR_fcntl        72L
#define Z_NR_openat       257L
#define Z_NR_newfstatat   262L
#define Z_NR_faccessat    269L

struct z_kstat {
    uint64_t st_dev;
    uint64_t st_ino;
    uint64_t st_nlink;
    uint32_t st_mode;
    uint32_t st_uid;
    uint32_t st_gid;
    uint32_t __pad0;
    uint64_t st_rdev;
    int64_t  st_size;
    int64_t  st_blksize;
    int64_t  st_blocks;
    uint64_t _rest[9];
};

static inline long z_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a3;
    register long r8  __asm__("r8")  = a4;
    register long r9  __asm__("r9")  = a5;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a0), "S"(a1), "d"(a2), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}
#else
struct z_kstat { uint32_t st_mode; uint64_t st_rdev; };
static inline long z_sc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    (void)nr; (void)a0; (void)a1; (void)a2; (void)a3; (void)a4; (void)a5;
    return -38;
}
#endif

static inline long z_sys_openat(int dfd, const char *p, int flags, unsigned int mode) {
    return z_sc6(Z_NR_openat, dfd, (long)p, flags, mode, 0, 0);
}
static inline long z_sys_close(int fd) {
    return z_sc6(Z_NR_close, fd, 0, 0, 0, 0, 0);
}
static inline long z_sys_ioctl(int fd, unsigned long req, void *arg) {
    return z_sc6(Z_NR_ioctl, fd, (long)req, (long)arg, 0, 0, 0);
}
static inline long z_sys_fcntl(int fd, int cmd, long arg) {
    return z_sc6(Z_NR_fcntl, fd, cmd, arg, 0, 0, 0);
}
static inline long z_sys_fstat(int fd, struct z_kstat *st) {
    return z_sc6(Z_NR_fstat, fd, (long)st, 0, 0, 0, 0);
}
static inline long z_sys_stat(const char *p, struct z_kstat *st) {
    return z_sc6(Z_NR_newfstatat, Z_AT_FDCWD, (long)p, (long)st, 0, 0, 0);
}
static inline long z_sys_access(const char *p, int mode) {
    return z_sc6(Z_NR_faccessat, Z_AT_FDCWD, (long)p, mode, 0, 0, 0);
}
static inline void *z_sys_mmap(void *addr, size_t len, int prot, int flags, int fd, long off) {
    long r = z_sc6(Z_NR_mmap, (long)addr, (long)len, prot, flags, fd, off);
    return (r < 0 && r > -4096) ? (void *)-1 : (void *)r;
}
static inline long z_sys_munmap(void *addr, size_t len) {
    return z_sc6(Z_NR_munmap, (long)addr, (long)len, 0, 0, 0, 0);
}

static uint64_t z_align_up(uint64_t v, uint64_t a) {
    return (v + (a - 1U)) & ~(a - 1U);
}

static int (*get_real_open(void))(const char *, int, ...) {
    int (*fn)(const char *, int, ...) = __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE);
    if (!fn) {
        if (!dlvsym) {
            resolve_nonglibc_syms();
            return __atomic_load_n(&g_real_open, __ATOMIC_ACQUIRE);
        }
        void *(*ds)(void *, const char *) = get_real_dlsym();
        if (!ds) return NULL;
        fn = (int (*)(const char *, int, ...))ds(RTLD_NEXT, "open");
        if (fn) __atomic_store_n(&g_real_open, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

static int (*get_real_openat(void))(int, const char *, int, ...) {
    int (*fn)(int, const char *, int, ...) = __atomic_load_n(&g_real_openat, __ATOMIC_ACQUIRE);
    if (!fn) {
        if (!dlvsym) {
            resolve_nonglibc_syms();
            return __atomic_load_n(&g_real_openat, __ATOMIC_ACQUIRE);
        }
        void *(*ds)(void *, const char *) = get_real_dlsym();
        if (!ds) return NULL;
        fn = (int (*)(int, const char *, int, ...))ds(RTLD_NEXT, "openat");
        if (fn) __atomic_store_n(&g_real_openat, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

/* Cached probe state: 0 = unprobed, 1 = disabled, 2 = enabled (adreno), 3 = enabled (mali) */
static int g_vgbm_state;
static uint64_t g_heap_rdev;
static int g_heap_rdev_valid;

/* Cached present-sync state: 0 = unprobed, 1 = disabled (Linux >= 6.0 / no dmabuf), 2 = enabled (Linux < 6.0 KGSL/Mali) */
static int g_vk_present_sync_state;

static int vk_need_present_sync(void) {
    if (!dlvsym) return 0;
    int st = __atomic_load_n(&g_vk_present_sync_state, __ATOMIC_ACQUIRE);
    if (st) return st == 2;
    char *(*ge)(const char *) = get_real_getenv();
    if (ge) {
        const char *dis = ge("ORONIX_DISABLE_PRESENT_SYNC");
        if (dis && streq(dis, "1")) {
            __atomic_store_n(&g_vk_present_sync_state, 1, __ATOMIC_RELEASE);
            return 0;
        }
        const char *force = ge("ORONIX_FORCE_PRESENT_SYNC");
        if (force && streq(force, "1")) {
            __atomic_store_n(&g_vk_present_sync_state, 2, __ATOMIC_RELEASE);
            return 1;
        }
        const char *wl = ge("WAYLAND_DISPLAY");
        if (!wl || !wl[0]) {
            __atomic_store_n(&g_vk_present_sync_state, 1, __ATOMIC_RELEASE);
            return 0;
        }
    }
    if ((z_sys_access(KGSL_PATH, 0) != 0 && z_sys_access(MALI_PATH, 0) != 0) ||
        z_sys_access(WL_DMABUF_MARKER_PATH, 0) != 0) {
        __atomic_store_n(&g_vk_present_sync_state, 1, __ATOMIC_RELEASE);
        return 0;
    }
    int heap_fd = (int)z_sys_openat(Z_AT_FDCWD, DMA_HEAP_PATH, Z_O_RDONLY | Z_O_CLOEXEC, 0);
    if (heap_fd < 0) {
        __atomic_store_n(&g_vk_present_sync_state, 1, __ATOMIC_RELEASE);
        return 0;
    }
    struct z_dma_heap_alloc alloc = {
        .len = 4096ULL,
        .fd = 0,
        .fd_flags = (uint32_t)(Z_O_RDWR | Z_O_CLOEXEC),
        .heap_flags = 0ULL,
    };
    int need = 0;
    if (z_sys_ioctl(heap_fd, Z_DMA_HEAP_IOCTL_ALLOC, &alloc) == 0 && (int)alloc.fd >= 0) {
        struct z_dma_buf_export_sync_file esf = { .flags = 1U, .fd = -1 };
        long r = z_sys_ioctl((int)alloc.fd, Z_DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &esf);
        if (r == 0 && esf.fd >= 0) z_sys_close(esf.fd);
        if (r == -25L || r == -38L) {
            need = 1;
        }
        z_sys_close((int)alloc.fd);
    }
    z_sys_close(heap_fd);
    __atomic_store_n(&g_vk_present_sync_state, need ? 2 : 1, __ATOMIC_RELEASE);
    return need;
}

static int vgbm_enabled(void) {
    if (!dlvsym) return 0;
    int st = __atomic_load_n(&g_vgbm_state, __ATOMIC_ACQUIRE);
    if (st) return st >= 2;
    char *(*ge)(const char *) = get_real_getenv();
    if (ge) {
        const char *dis = ge("ORONIX_DISABLE_VGBM");
        if (dis && streq(dis, "1")) {
            __atomic_store_n(&g_vgbm_state, 1, __ATOMIC_RELEASE);
            return 0;
        }
    }
    int is_kgsl = (z_sys_access(KGSL_PATH, 0) == 0);
    int is_mali = (!is_kgsl && z_sys_access(MALI_PATH, 0) == 0);
    struct z_kstat hst;
    int ok = (is_kgsl || is_mali) &&
             (z_sys_access(WL_DMABUF_MARKER_PATH, 0) == 0) &&
             (z_sys_access("/dev/dri/renderD128", 4) != 0) &&
             (z_sys_access(DMA_HEAP_PATH, 4) == 0) &&
             (z_sys_stat(DMA_HEAP_PATH, &hst) == 0) &&
             ((hst.st_mode & Z_S_IFMT) == Z_S_IFCHR);
    if (ok) {
        __atomic_store_n(&g_heap_rdev, hst.st_rdev, __ATOMIC_RELAXED);
        __atomic_store_n(&g_heap_rdev_valid, 1, __ATOMIC_RELEASE);
        __atomic_store_n(&g_vgbm_state, is_mali ? 3 : 2, __ATOMIC_RELEASE);
        return 1;
    }
    __atomic_store_n(&g_vgbm_state, 1, __ATOMIC_RELEASE);
    return 0;
}

static int vgbm_is_mali(void) {
    return __atomic_load_n(&g_vgbm_state, __ATOMIC_ACQUIRE) == 3;
}

static int is_vdrm_fd(int fd) {
    if (fd < 0 || !vgbm_enabled()) return 0;
    if (!__atomic_load_n(&g_heap_rdev_valid, __ATOMIC_ACQUIRE)) return 0;
    struct z_kstat st;
    if (z_sys_fstat(fd, &st) != 0) return 0;
    return ((st.st_mode & Z_S_IFMT) == Z_S_IFCHR) &&
           (st.st_rdev == __atomic_load_n(&g_heap_rdev, __ATOMIC_RELAXED));
}

/* Shield Mesa/Zink/Turnip (e.g. Firefox) from seeing /dev/dri/renderD199 so they stay on their
 * proven Kopper/KGSL paths without attempting DRM ioctls on a dma_heap fd. */
static int is_mesa_caller(void *ret_addr) {
    Dl_info di = {0};
    if (!ret_addr || !dladdr(ret_addr, &di) || !di.dli_fname) return 0;
    return has_sub(di.dli_fname, "libEGL_mesa") ||
           has_sub(di.dli_fname, "libGLX_mesa") ||
           has_sub(di.dli_fname, "libgallium") ||
           has_sub(di.dli_fname, "libvulkan_") ||
           has_sub(di.dli_fname, "libmesa") ||
           has_sub(di.dli_fname, "libgbm") ||
           has_sub(di.dli_fname, "/dri/");
}

/* ---- Virtual DRM structs (exact upstream libdrm xf86drm.h ABI) ---- */
#define Z_DRM_NODE_RENDER   2
#define Z_DRM_BUS_PLATFORM  2
#define Z_DRM_CAP_DUMB_BUF  1ULL
#define Z_DRM_CAP_PRIME     5ULL
#define Z_DRM_CAP_ADDFB2_MODS 0x10ULL

typedef struct {
    char fullname[256];
} z_drmPlatformBusInfo;

typedef struct {
    char **compatible;
} z_drmPlatformDeviceInfo;

typedef struct {
    char **nodes;
    int available_nodes;
    int bustype;
    union {
        void *pci;
        void *usb;
        z_drmPlatformBusInfo *platform;
        void *host1x;
    } businfo;
    union {
        void *pci;
        void *usb;
        z_drmPlatformDeviceInfo *platform;
        void *host1x;
    } deviceinfo;
} z_drmDevice;

typedef struct {
    int version_major;
    int version_minor;
    int version_patchlevel;
    int name_len;
    char *name;
    int date_len;
    char *date;
    int desc_len;
    char *desc;
} z_drmVersion;

static char g_vdrm_node_str[] = VDRM_NODE_PATH;
static char *g_vdrm_nodes[3] = { NULL, NULL, g_vdrm_node_str };
static char g_vdrm_compat_str[] = "qcom,adreno";
static char *g_vdrm_compat[2] = { g_vdrm_compat_str, NULL };
static z_drmPlatformBusInfo g_vdrm_bus = { "/soc/qcom,kgsl-3d0" };
static z_drmPlatformDeviceInfo g_vdrm_devinfo = { g_vdrm_compat };
static z_drmDevice g_vdrm_device = {
    .nodes = g_vdrm_nodes,
    .available_nodes = (1 << Z_DRM_NODE_RENDER),
    .bustype = Z_DRM_BUS_PLATFORM,
    .businfo = { .platform = &g_vdrm_bus },
    .deviceinfo = { .platform = &g_vdrm_devinfo },
};
static char g_vdrm_compat_pan_str[] = "arm,mali";
static char *g_vdrm_compat_pan[2] = { g_vdrm_compat_pan_str, NULL };
static z_drmPlatformBusInfo g_vdrm_bus_pan = { "/soc/mali0" };
static z_drmPlatformDeviceInfo g_vdrm_devinfo_pan = { g_vdrm_compat_pan };
static z_drmDevice g_vdrm_device_pan = {
    .nodes = g_vdrm_nodes,
    .available_nodes = (1 << Z_DRM_NODE_RENDER),
    .bustype = Z_DRM_BUS_PLATFORM,
    .businfo = { .platform = &g_vdrm_bus_pan },
    .deviceinfo = { .platform = &g_vdrm_devinfo_pan },
};

static z_drmDevice *vdrm_active_device(void) {
    return vgbm_is_mali() ? &g_vdrm_device_pan : &g_vdrm_device;
}

static int is_vdrm_device_ptr(const z_drmDevice *d) {
    return d == &g_vdrm_device || d == &g_vdrm_device_pan;
}

static char g_vdrm_name_msm[] = "msm";
static char g_vdrm_name_pan[] = "panfrost";
static char g_vdrm_date[] = "20240101";
static char g_vdrm_desc[] = "Oronix Virtual DRM";
static z_drmVersion g_vdrm_version_msm = {
    .version_major = 1,
    .version_minor = 10,
    .version_patchlevel = 0,
    .name_len = 3,
    .name = g_vdrm_name_msm,
    .date_len = 8,
    .date = g_vdrm_date,
    .desc_len = 18,
    .desc = g_vdrm_desc,
};
static z_drmVersion g_vdrm_version_pan = {
    .version_major = 1,
    .version_minor = 2,
    .version_patchlevel = 0,
    .name_len = 8,
    .name = g_vdrm_name_pan,
    .date_len = 8,
    .date = g_vdrm_date,
    .desc_len = 18,
    .desc = g_vdrm_desc,
};

static char *z_guest_strdup(const char *s) {
    void *(*ds)(void *, const char *) = get_real_dlsym();
    if (!ds || !s) return NULL;
    void *(*fn_malloc)(size_t) = (void *(*)(size_t))ds(RTLD_NEXT, "malloc");
    if (!fn_malloc) fn_malloc = (void *(*)(size_t))ds(RTLD_DEFAULT, "malloc");
    if (!fn_malloc) return NULL;
    size_t n = 0;
    while (s[n]) n++;
    char *p = (char *)fn_malloc(n + 1);
    if (!p) return NULL;
    for (size_t i = 0; i <= n; i++) p[i] = s[i];
    return p;
}

__attribute__((visibility("default")))
int drmGetDevices2(uint32_t flags, z_drmDevice **devices, int max_devices) {
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(uint32_t, z_drmDevice **, int) = ds
        ? (int (*)(uint32_t, z_drmDevice **, int))ds(RTLD_NEXT, "drmGetDevices2") : NULL;
    int r = real_fn ? real_fn(flags, devices, max_devices) : -13;
    if (r > 0) return r;
    if (vgbm_enabled() && !is_mesa_caller(__builtin_return_address(0))) {
        if (!devices || max_devices <= 0) return 1;
        devices[0] = vdrm_active_device();
        return 1;
    }
    return r;
}

__attribute__((visibility("default")))
int drmGetDevices(z_drmDevice **devices, int max_devices) {
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(z_drmDevice **, int) = ds
        ? (int (*)(z_drmDevice **, int))ds(RTLD_NEXT, "drmGetDevices") : NULL;
    int r = real_fn ? real_fn(devices, max_devices) : -13;
    if (r > 0) return r;
    if (vgbm_enabled() && !is_mesa_caller(__builtin_return_address(0))) {
        if (!devices || max_devices <= 0) return 1;
        devices[0] = vdrm_active_device();
        return 1;
    }
    return r;
}

__attribute__((visibility("default")))
int drmGetDevice2(int fd, uint32_t flags, z_drmDevice **device) {
    if (is_vdrm_fd(fd)) {
        if (device) *device = vdrm_active_device();
        return 0;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(int, uint32_t, z_drmDevice **) = ds
        ? (int (*)(int, uint32_t, z_drmDevice **))ds(RTLD_NEXT, "drmGetDevice2") : NULL;
    return real_fn ? real_fn(fd, flags, device) : -22;
}

__attribute__((visibility("default")))
int drmGetDevice(int fd, z_drmDevice **device) {
    return drmGetDevice2(fd, 0, device);
}

__attribute__((visibility("default")))
void drmFreeDevice(z_drmDevice **device) {
    if (!device || !*device) return;
    if (is_vdrm_device_ptr(*device)) {
        *device = NULL;
        return;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(z_drmDevice **) = ds
        ? (void (*)(z_drmDevice **))ds(RTLD_NEXT, "drmFreeDevice") : NULL;
    if (real_fn) real_fn(device);
}

__attribute__((visibility("default")))
void drmFreeDevices(z_drmDevice **devices, int count) {
    if (!devices || count <= 0) return;
    for (int i = 0; i < count; i++) {
        if (is_vdrm_device_ptr(devices[i])) {
            devices[i] = NULL;
        } else if (devices[i]) {
            drmFreeDevice(&devices[i]);
        }
    }
}

__attribute__((visibility("default")))
z_drmVersion *drmGetVersion(int fd) {
    if (is_vdrm_fd(fd)) return vgbm_is_mali() ? &g_vdrm_version_pan : &g_vdrm_version_msm;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    z_drmVersion *(*real_fn)(int) = ds
        ? (z_drmVersion *(*)(int))ds(RTLD_NEXT, "drmGetVersion") : NULL;
    return real_fn ? real_fn(fd) : NULL;
}

__attribute__((visibility("default")))
void drmFreeVersion(z_drmVersion *v) {
    if (!v || v == &g_vdrm_version_msm || v == &g_vdrm_version_pan) return;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(z_drmVersion *) = ds
        ? (void (*)(z_drmVersion *))ds(RTLD_NEXT, "drmFreeVersion") : NULL;
    if (real_fn) real_fn(v);
}

__attribute__((visibility("default")))
int drmGetNodeTypeFromFd(int fd) {
    if (is_vdrm_fd(fd)) return Z_DRM_NODE_RENDER;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(int) = ds ? (int (*)(int))ds(RTLD_NEXT, "drmGetNodeTypeFromFd") : NULL;
    return real_fn ? real_fn(fd) : -1;
}

__attribute__((visibility("default")))
char *drmGetRenderDeviceNameFromFd(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    void *(*ds)(void *, const char *) = get_real_dlsym();
    char *(*real_fn)(int) = ds ? (char *(*)(int))ds(RTLD_NEXT, "drmGetRenderDeviceNameFromFd") : NULL;
    return real_fn ? real_fn(fd) : NULL;
}

__attribute__((visibility("default")))
char *drmGetDeviceNameFromFd2(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    void *(*ds)(void *, const char *) = get_real_dlsym();
    char *(*real_fn)(int) = ds ? (char *(*)(int))ds(RTLD_NEXT, "drmGetDeviceNameFromFd2") : NULL;
    return real_fn ? real_fn(fd) : NULL;
}

__attribute__((visibility("default")))
char *drmGetDeviceNameFromFd(int fd) {
    if (is_vdrm_fd(fd)) return z_guest_strdup(VDRM_NODE_PATH);
    void *(*ds)(void *, const char *) = get_real_dlsym();
    char *(*real_fn)(int) = ds ? (char *(*)(int))ds(RTLD_NEXT, "drmGetDeviceNameFromFd") : NULL;
    return real_fn ? real_fn(fd) : NULL;
}

__attribute__((visibility("default")))
int drmGetCap(int fd, uint64_t capability, uint64_t *value) {
    if (is_vdrm_fd(fd)) {
        if (!value) return -22;
        if (capability == Z_DRM_CAP_PRIME) *value = 3ULL;
        else if (capability == Z_DRM_CAP_ADDFB2_MODS) *value = 1ULL;
        else if (capability == Z_DRM_CAP_DUMB_BUF) *value = 0ULL;
        else *value = 0ULL;
        return 0;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(int, uint64_t, uint64_t *) = ds
        ? (int (*)(int, uint64_t, uint64_t *))ds(RTLD_NEXT, "drmGetCap") : NULL;
    return real_fn ? real_fn(fd, capability, value) : -22;
}

/* ---- Minimal open/openat & DRM ioctl hooks for /dev/dri/renderD191 ---- */
static void z_copy_mem(void *dst, const void *src, size_t n) {
    volatile uint8_t *d = (volatile uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    for (size_t i = 0; i < n; i++) d[i] = s[i];
}

static int vdrm_try_open(const char *path, int flags) {
    if (!dlvsym || !path || path[0] != '/' || path[1] != 'd') return -2;
    if (!streq(path, VDRM_NODE_PATH) || !vgbm_enabled()) return -2;
    long fd = z_sys_openat(Z_AT_FDCWD, DMA_HEAP_PATH, Z_O_RDONLY | (flags & Z_O_CLOEXEC), 0);
    return fd >= 0 ? (int)fd : -1;
}

static int (*get_real_ioctl(void))(int, unsigned long, ...) {
    int (*fn)(int, unsigned long, ...) = __atomic_load_n(&g_real_ioctl, __ATOMIC_ACQUIRE);
    if (!fn) {
        if (!dlvsym) {
            resolve_nonglibc_syms();
            return __atomic_load_n(&g_real_ioctl, __ATOMIC_ACQUIRE);
        }
        void *(*ds)(void *, const char *) = get_real_dlsym();
        if (!ds) return NULL;
        fn = (int (*)(int, unsigned long, ...))ds(RTLD_NEXT, "ioctl");
        if (fn) __atomic_store_n(&g_real_ioctl, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

struct z_drm_version_ioc {
    int version_major;
    int version_minor;
    int version_patchlevel;
    size_t name_len;
    char *name;
    size_t date_len;
    char *date;
    size_t desc_len;
    char *desc;
};

struct z_drm_get_cap_ioc {
    uint64_t capability;
    uint64_t value;
};

static void copy_drm_str(char *dst, size_t *len_io, const char *src, size_t src_len) {
    size_t cap = *len_io;
    *len_io = src_len;
    if (!dst || cap == 0) return;
    size_t n = src_len < cap ? src_len : cap;
    z_copy_mem(dst, src, n);
}

__attribute__((visibility("default")))
int ioctl(int fd, unsigned long req, ...) {
    va_list ap;
    va_start(ap, req);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    if (dlvsym && (req == Z_DRM_IOCTL_VERSION || req == Z_DRM_IOCTL_GET_CAP) && is_vdrm_fd(fd)) {
        if (!arg) return -1;
        if (req == Z_DRM_IOCTL_VERSION) {
            struct z_drm_version_ioc *v = (struct z_drm_version_ioc *)arg;
            int mali = vgbm_is_mali();
            v->version_major = 1;
            v->version_minor = mali ? 2 : 10;
            v->version_patchlevel = 0;
            copy_drm_str(v->name, &v->name_len, mali ? g_vdrm_name_pan : g_vdrm_name_msm, mali ? 8 : 3);
            copy_drm_str(v->date, &v->date_len, g_vdrm_date, 8);
            copy_drm_str(v->desc, &v->desc_len, g_vdrm_desc, 18);
            return 0;
        }
        struct z_drm_get_cap_ioc *c = (struct z_drm_get_cap_ioc *)arg;
        if (c->capability == Z_DRM_CAP_PRIME) c->value = 3ULL;
        else if (c->capability == Z_DRM_CAP_ADDFB2_MODS) c->value = 1ULL;
        else c->value = 0ULL;
        return 0;
    }
    int (*real_fn)(int, unsigned long, ...) = get_real_ioctl();
    if (real_fn) return real_fn(fd, req, arg);
    long r = z_sys_ioctl(fd, req, arg);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int open(const char *path, int flags, ...) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    unsigned int mode = 0;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    int (*fn)(const char *, int, ...) = get_real_open();
    if (fn) return has_mode ? fn(path, flags, mode) : fn(path, flags);
    long r = z_sys_openat(Z_AT_FDCWD, path, flags, mode);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int open64(const char *path, int flags, ...) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    unsigned int mode = 0;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    int (*fn)(const char *, int, ...) = get_real_open();
    if (fn) return has_mode ? fn(path, flags, mode) : fn(path, flags);
    long r = z_sys_openat(Z_AT_FDCWD, path, flags, mode);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int __open_2(const char *path, int flags) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn)(const char *, int, ...) = get_real_open();
    if (fn) return fn(path, flags);
    long r = z_sys_openat(Z_AT_FDCWD, path, flags, 0);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int __open64_2(const char *path, int flags) {
    return __open_2(path, flags);
}

__attribute__((visibility("default")))
int openat(int dirfd, const char *path, int flags, ...) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    unsigned int mode = 0;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    int (*fn)(int, const char *, int, ...) = get_real_openat();
    if (fn) return has_mode ? fn(dirfd, path, flags, mode) : fn(dirfd, path, flags);
    long r = z_sys_openat(dirfd, path, flags, mode);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int __openat_2(int dirfd, const char *path, int flags) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    int (*fn)(int, const char *, int, ...) = get_real_openat();
    if (fn) return fn(dirfd, path, flags);
    long r = z_sys_openat(dirfd, path, flags, 0);
    return r >= 0 ? (int)r : -1;
}

__attribute__((visibility("default")))
int __openat64_2(int dirfd, const char *path, int flags) {
    return __openat_2(dirfd, path, flags);
}

__attribute__((visibility("default")))
int openat64(int dirfd, const char *path, int flags, ...) {
    int vfd = vdrm_try_open(path, flags);
    if (vfd != -2) return vfd;
    unsigned int mode = 0;
    int has_mode = Z_NEED_OPEN_MODE(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, unsigned int);
        va_end(ap);
    }
    int (*fn)(int, const char *, int, ...) = get_real_openat();
    if (fn) return has_mode ? fn(dirfd, path, flags, mode) : fn(dirfd, path, flags);
    long r = z_sys_openat(dirfd, path, flags, mode);
    return r >= 0 ? (int)r : -1;
}

/* ---- Virtual GBM (exact upstream Mesa gbm.h ABI) ---- */
#define VGBM_DEV_MAGIC    0x4F524F4E47424D31ULL
#define VGBM_BO_MAGIC     0x4F524F4E47424D32ULL
#define VGBM_MAX_DEVS     16
#define VGBM_MAX_BOS      256
#define VGBM_MAX_MAPS     64

#define Z_DRM_MOD_LINEAR  0ULL
#define Z_DRM_MOD_INVALID 0x00ffffffffffffffULL
#define Z_GBM_USE_PROTECTED (1U << 5)
#define Z_GBM_TRANSFER_READ  (1U << 0)
#define Z_GBM_TRANSFER_WRITE (1U << 1)
#define Z_GBM_IMPORT_FD          0x5503U
#define Z_GBM_IMPORT_FD_MODIFIER 0x5504U

#define Z_DRM_FMT_R8           0x20203852U
#define Z_DRM_FMT_GR88         0x38385247U
#define Z_DRM_FMT_RG88         0x38384752U
#define Z_DRM_FMT_RGB565       0x36314752U
#define Z_DRM_FMT_BGR565       0x36314742U
#define Z_DRM_FMT_XRGB8888     0x34325258U
#define Z_DRM_FMT_XBGR8888     0x34324258U
#define Z_DRM_FMT_ARGB8888     0x34325241U
#define Z_DRM_FMT_ABGR8888     0x34324241U
#define Z_DRM_FMT_XRGB2101010  0x30335258U
#define Z_DRM_FMT_XBGR2101010  0x30334258U
#define Z_DRM_FMT_ARGB2101010  0x30335241U
#define Z_DRM_FMT_ABGR2101010  0x30334241U
#define Z_DRM_FMT_ABGR16161616F 0x48344241U

union z_gbm_bo_handle {
    void *ptr;
    int32_t s32;
    uint32_t u32;
    int64_t s64;
    uint64_t u64;
};

struct z_gbm_import_fd_data {
    int fd;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
};

struct z_gbm_import_fd_modifier_data {
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t num_fds;
    int fds[4];
    int strides[4];
    int offsets[4];
    uint64_t modifier;
};

struct vgbm_device {
    uint64_t magic;
    int in_use;
    int from_mmap;
    int fd;
    int heap_fd;
};

struct vgbm_bo {
    uint64_t magic;
    int in_use;
    int from_mmap;
    struct vgbm_device *dev;
    int fd;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    uint32_t bpp;
    uint32_t handle;
    uint64_t size;
    void *user_data;
    void (*destroy_user_data)(void *, void *);
};

struct vgbm_map {
    int in_use;
    int from_mmap;
    void *base;
    uint64_t size;
    uint64_t sync_flags;
};

static struct vgbm_device g_vgbm_devs[VGBM_MAX_DEVS];
static struct vgbm_bo     g_vgbm_bos[VGBM_MAX_BOS];
static struct vgbm_map    g_vgbm_maps[VGBM_MAX_MAPS];
static uint32_t           g_vgbm_next_handle;

static int is_vgbm_dev(const void *p) {
    return p && ((const struct vgbm_device *)p)->magic == VGBM_DEV_MAGIC;
}

static int is_vgbm_bo(const void *p) {
    return p && ((const struct vgbm_bo *)p)->magic == VGBM_BO_MAGIC;
}

static uint32_t vgbm_canonical_fmt(uint32_t fmt) {
    if (fmt == 0U) return Z_DRM_FMT_XRGB8888; /* GBM_BO_FORMAT_XRGB8888 */
    if (fmt == 1U) return Z_DRM_FMT_ARGB8888; /* GBM_BO_FORMAT_ARGB8888 */
    return fmt;
}

static uint32_t vgbm_fmt_bpp(uint32_t fmt) {
    switch (vgbm_canonical_fmt(fmt)) {
        case Z_DRM_FMT_R8:
            return 1U;
        case Z_DRM_FMT_GR88:
        case Z_DRM_FMT_RG88:
        case Z_DRM_FMT_RGB565:
        case Z_DRM_FMT_BGR565:
            return 2U;
        case Z_DRM_FMT_XRGB8888:
        case Z_DRM_FMT_XBGR8888:
        case Z_DRM_FMT_ARGB8888:
        case Z_DRM_FMT_ABGR8888:
        case Z_DRM_FMT_XRGB2101010:
        case Z_DRM_FMT_XBGR2101010:
        case Z_DRM_FMT_ARGB2101010:
        case Z_DRM_FMT_ABGR2101010:
            return 4U;
        case Z_DRM_FMT_ABGR16161616F:
            return 8U;
        default:
            return 0U;
    }
}

static struct vgbm_device *vgbm_alloc_dev(void) {
    for (int i = 0; i < VGBM_MAX_DEVS; i++) {
        if (__atomic_exchange_n(&g_vgbm_devs[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
            g_vgbm_devs[i].from_mmap = 0;
            g_vgbm_devs[i].magic = VGBM_DEV_MAGIC;
            return &g_vgbm_devs[i];
        }
    }
    void *m = z_sys_mmap(NULL, 4096, PROT_READ | PROT_WRITE, Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
    if (m == (void *)-1) return NULL;
    struct vgbm_device *d = (struct vgbm_device *)m;
    d->in_use = 1;
    d->from_mmap = 1;
    d->magic = VGBM_DEV_MAGIC;
    return d;
}

static void vgbm_free_dev(struct vgbm_device *d) {
    if (!d) return;
    d->magic = 0;
    if (d->from_mmap) {
        z_sys_munmap(d, 4096);
    } else {
        __atomic_store_n(&d->in_use, 0, __ATOMIC_RELEASE);
    }
}

static struct vgbm_bo *vgbm_alloc_bo_slot(void) {
    for (int i = 0; i < VGBM_MAX_BOS; i++) {
        if (__atomic_exchange_n(&g_vgbm_bos[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
            g_vgbm_bos[i].from_mmap = 0;
            g_vgbm_bos[i].user_data = NULL;
            g_vgbm_bos[i].destroy_user_data = NULL;
            g_vgbm_bos[i].magic = VGBM_BO_MAGIC;
            return &g_vgbm_bos[i];
        }
    }
    void *m = z_sys_mmap(NULL, 4096, PROT_READ | PROT_WRITE, Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
    if (m == (void *)-1) return NULL;
    struct vgbm_bo *b = (struct vgbm_bo *)m;
    b->in_use = 1;
    b->from_mmap = 1;
    b->user_data = NULL;
    b->destroy_user_data = NULL;
    b->magic = VGBM_BO_MAGIC;
    return b;
}

static void vgbm_free_bo_slot(struct vgbm_bo *b) {
    if (!b) return;
    b->magic = 0;
    if (b->from_mmap) {
        z_sys_munmap(b, 4096);
    } else {
        __atomic_store_n(&b->in_use, 0, __ATOMIC_RELEASE);
    }
}

static uint32_t vgbm_next_handle(void) {
    uint32_t h = __atomic_add_fetch(&g_vgbm_next_handle, 1U, __ATOMIC_RELAXED);
    if (h == 0U) h = __atomic_add_fetch(&g_vgbm_next_handle, 1U, __ATOMIC_RELAXED);
    return h;
}

static struct vgbm_bo *vgbm_create_bo_internal(struct vgbm_device *dev, uint32_t width, uint32_t height,
                                               uint32_t format, uint32_t flags) {
    if (!dev || width == 0 || height == 0 || width > 16384U || height > 16384U) return NULL;
    if (flags & Z_GBM_USE_PROTECTED) return NULL;
    uint32_t cfmt = vgbm_canonical_fmt(format);
    uint32_t bpp = vgbm_fmt_bpp(cfmt);
    if (bpp == 0U) return NULL;

    /* Align stride to 256B (512B for 64bpp) and height to 16 rows so Adreno Turnip's
     * fdl6 linear VkImageMemoryRequirements.size is always <= dma-buf allocation size. */
    uint64_t pitch_align = (bpp >= 8U) ? 512ULL : 256ULL;
    uint64_t stride = z_align_up((uint64_t)width * bpp, pitch_align);
    uint64_t alloc_h = z_align_up((uint64_t)height, 16ULL);
    uint64_t size = z_align_up(stride * alloc_h, 4096ULL);
    if (stride > 0x7fffffffULL || size == 0ULL || size > (256ULL * 1024ULL * 1024ULL)) return NULL;

    int heap_fd = dev->heap_fd >= 0 ? dev->heap_fd : dev->fd;
    struct z_dma_heap_alloc req;
    req.len = size;
    req.fd = 0;
    req.fd_flags = Z_O_RDWR | Z_O_CLOEXEC;
    req.heap_flags = 0;
    if (z_sys_ioctl(heap_fd, Z_DMA_HEAP_IOCTL_ALLOC, &req) < 0) return NULL;

    struct vgbm_bo *bo = vgbm_alloc_bo_slot();
    if (!bo) {
        z_sys_close((int)req.fd);
        return NULL;
    }
    bo->dev = dev;
    bo->fd = (int)req.fd;
    bo->width = width;
    bo->height = height;
    bo->format = cfmt;
    bo->stride = (uint32_t)stride;
    bo->bpp = bpp;
    bo->handle = vgbm_next_handle();
    bo->size = size;
    return bo;
}

__attribute__((visibility("default")))
void *gbm_create_device(int fd) {
    if (is_vdrm_fd(fd)) {
        long hfd = z_sys_openat(Z_AT_FDCWD, DMA_HEAP_PATH, Z_O_RDONLY | Z_O_CLOEXEC, 0);
        if (hfd < 0) return NULL;
        struct vgbm_device *dev = vgbm_alloc_dev();
        if (!dev) {
            z_sys_close((int)hfd);
            return NULL;
        }
        dev->fd = fd;
        dev->heap_fd = (int)hfd;
        return dev;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(int) = ds ? (void *(*)(int))ds(RTLD_NEXT, "gbm_create_device") : NULL;
    return real_fn ? real_fn(fd) : NULL;
}

__attribute__((visibility("default")))
void gbm_device_destroy(void *gbm) {
    if (is_vgbm_dev(gbm)) {
        struct vgbm_device *d = (struct vgbm_device *)gbm;
        if (d->heap_fd >= 0) {
            z_sys_close(d->heap_fd);
            d->heap_fd = -1;
        }
        vgbm_free_dev(d);
        return;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(void *) = ds ? (void (*)(void *))ds(RTLD_NEXT, "gbm_device_destroy") : NULL;
    if (real_fn) real_fn(gbm);
}

__attribute__((visibility("default")))
int gbm_device_get_fd(void *gbm) {
    if (is_vgbm_dev(gbm)) return ((struct vgbm_device *)gbm)->fd;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *) = ds ? (int (*)(void *))ds(RTLD_NEXT, "gbm_device_get_fd") : NULL;
    return real_fn ? real_fn(gbm) : -1;
}

__attribute__((visibility("default")))
const char *gbm_device_get_backend_name(void *gbm) {
    if (is_vgbm_dev(gbm)) return vgbm_is_mali() ? "panfrost" : "msm";
    void *(*ds)(void *, const char *) = get_real_dlsym();
    const char *(*real_fn)(void *) = ds ? (const char *(*)(void *))ds(RTLD_NEXT, "gbm_device_get_backend_name") : NULL;
    return real_fn ? real_fn(gbm) : NULL;
}

__attribute__((visibility("default")))
int gbm_device_is_format_supported(void *gbm, uint32_t format, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        if (flags & Z_GBM_USE_PROTECTED) return 0;
        return vgbm_fmt_bpp(format) != 0U ? 1 : 0;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *, uint32_t, uint32_t) = ds
        ? (int (*)(void *, uint32_t, uint32_t))ds(RTLD_NEXT, "gbm_device_is_format_supported") : NULL;
    return real_fn ? real_fn(gbm, format, flags) : 0;
}

__attribute__((visibility("default")))
int gbm_device_get_format_modifier_plane_count(void *gbm, uint32_t format, uint64_t modifier) {
    if (is_vgbm_dev(gbm)) {
        if (vgbm_fmt_bpp(format) == 0U) return 0;
        return (modifier == Z_DRM_MOD_LINEAR || modifier == Z_DRM_MOD_INVALID) ? 1 : 0;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *, uint32_t, uint64_t) = ds
        ? (int (*)(void *, uint32_t, uint64_t))ds(RTLD_NEXT, "gbm_device_get_format_modifier_plane_count") : NULL;
    return real_fn ? real_fn(gbm, format, modifier) : 0;
}

__attribute__((visibility("default")))
void *gbm_bo_create(void *gbm, uint32_t width, uint32_t height, uint32_t format, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        return vgbm_create_bo_internal((struct vgbm_device *)gbm, width, height, format, flags);
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, uint32_t) = ds
        ? (void *(*)(void *, uint32_t, uint32_t, uint32_t, uint32_t))ds(RTLD_NEXT, "gbm_bo_create") : NULL;
    return real_fn ? real_fn(gbm, width, height, format, flags) : NULL;
}

__attribute__((visibility("default")))
void *gbm_bo_create_with_modifiers2(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                    const uint64_t *modifiers, const unsigned int count, uint32_t flags) {
    if (is_vgbm_dev(gbm)) {
        if (count > 0 && modifiers) {
            int linear_ok = 0;
            for (unsigned int i = 0; i < count; i++) {
                if (modifiers[i] == Z_DRM_MOD_LINEAR || modifiers[i] == Z_DRM_MOD_INVALID) {
                    linear_ok = 1;
                    break;
                }
            }
            if (!linear_ok) return NULL;
        }
        return vgbm_create_bo_internal((struct vgbm_device *)gbm, width, height, format, flags);
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int, uint32_t) = ds
        ? (void *(*)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int, uint32_t))
          ds(RTLD_NEXT, "gbm_bo_create_with_modifiers2") : NULL;
    return real_fn ? real_fn(gbm, width, height, format, modifiers, count, flags) : NULL;
}

__attribute__((visibility("default")))
void *gbm_bo_create_with_modifiers(void *gbm, uint32_t width, uint32_t height, uint32_t format,
                                   const uint64_t *modifiers, const unsigned int count) {
    if (is_vgbm_dev(gbm)) {
        return gbm_bo_create_with_modifiers2(gbm, width, height, format, modifiers, count, 0U);
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int) = ds
        ? (void *(*)(void *, uint32_t, uint32_t, uint32_t, const uint64_t *, unsigned int))
          ds(RTLD_NEXT, "gbm_bo_create_with_modifiers") : NULL;
    return real_fn ? real_fn(gbm, width, height, format, modifiers, count) : NULL;
}

__attribute__((visibility("default")))
void *gbm_bo_import(void *gbm, uint32_t type, void *buffer, uint32_t usage) {
    if (is_vgbm_dev(gbm)) {
        if (!buffer || (usage & Z_GBM_USE_PROTECTED)) return NULL;
        int src_fd = -1;
        uint32_t w = 0, h = 0, stride = 0, fmt = 0;
        if (type == Z_GBM_IMPORT_FD) {
            const struct z_gbm_import_fd_data *d = (const struct z_gbm_import_fd_data *)buffer;
            src_fd = d->fd; w = d->width; h = d->height; stride = d->stride; fmt = d->format;
        } else if (type == Z_GBM_IMPORT_FD_MODIFIER) {
            const struct z_gbm_import_fd_modifier_data *d =
                (const struct z_gbm_import_fd_modifier_data *)buffer;
            if (d->num_fds != 1U || d->offsets[0] != 0) return NULL;
            if (d->modifier != Z_DRM_MOD_LINEAR && d->modifier != Z_DRM_MOD_INVALID) return NULL;
            src_fd = d->fds[0]; w = d->width; h = d->height;
            stride = (uint32_t)d->strides[0]; fmt = d->format;
        } else {
            return NULL;
        }
        uint32_t cfmt = vgbm_canonical_fmt(fmt);
        uint32_t bpp = vgbm_fmt_bpp(cfmt);
        if (src_fd < 0 || w == 0 || h == 0 || bpp == 0 || stride < w * bpp) return NULL;
        long dup_fd = z_sys_fcntl(src_fd, Z_F_DUPFD_CLOEXEC, 0);
        if (dup_fd < 0) return NULL;
        struct z_kstat st;
        uint64_t sz = z_align_up((uint64_t)stride * (uint64_t)h, 4096ULL);
        if (z_sys_fstat((int)dup_fd, &st) == 0 && st.st_size > 0 && (uint64_t)st.st_size > sz) {
            sz = (uint64_t)st.st_size;
        }
        struct vgbm_bo *bo = vgbm_alloc_bo_slot();
        if (!bo) {
            z_sys_close((int)dup_fd);
            return NULL;
        }
        bo->dev = (struct vgbm_device *)gbm;
        bo->fd = (int)dup_fd;
        bo->width = w;
        bo->height = h;
        bo->format = cfmt;
        bo->stride = stride;
        bo->bpp = bpp;
        bo->handle = vgbm_next_handle();
        bo->size = sz;
        return bo;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *, uint32_t, void *, uint32_t) = ds
        ? (void *(*)(void *, uint32_t, void *, uint32_t))ds(RTLD_NEXT, "gbm_bo_import") : NULL;
    return real_fn ? real_fn(gbm, type, buffer, usage) : NULL;
}

__attribute__((visibility("default")))
void *gbm_bo_map(void *bo_p, uint32_t x, uint32_t y, uint32_t width, uint32_t height,
                 uint32_t flags, uint32_t *stride, void **map_data) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (!map_data || bo->fd < 0 || x + width > bo->width || y + height > bo->height) return NULL;
        int prot = PROT_READ | ((flags & Z_GBM_TRANSFER_WRITE) ? PROT_WRITE : 0);
        void *base = z_sys_mmap(NULL, (size_t)bo->size, prot, Z_MAP_SHARED, bo->fd, 0);
        if (base == (void *)-1) return NULL;
        uint64_t rw = ((flags & Z_GBM_TRANSFER_READ) ? Z_DMA_BUF_SYNC_READ : 0ULL) |
                      ((flags & Z_GBM_TRANSFER_WRITE) ? Z_DMA_BUF_SYNC_WRITE : 0ULL);
        if (!rw) rw = Z_DMA_BUF_SYNC_RW;
        struct z_dma_buf_sync sy = { .flags = Z_DMA_BUF_SYNC_START | rw };
        (void)z_sys_ioctl(bo->fd, Z_DMA_BUF_IOCTL_SYNC, &sy);
        struct vgbm_map *m = NULL;
        for (int i = 0; i < VGBM_MAX_MAPS; i++) {
            if (__atomic_exchange_n(&g_vgbm_maps[i].in_use, 1, __ATOMIC_ACQUIRE) == 0) {
                m = &g_vgbm_maps[i];
                m->from_mmap = 0;
                break;
            }
        }
        if (!m) {
            void *p = z_sys_mmap(NULL, 4096, PROT_READ | PROT_WRITE,
                                 Z_MAP_PRIVATE | Z_MAP_ANONYMOUS, -1, 0);
            if (p == (void *)-1) {
                z_sys_munmap(base, (size_t)bo->size);
                return NULL;
            }
            m = (struct vgbm_map *)p;
            m->in_use = 1;
            m->from_mmap = 1;
        }
        m->base = base;
        m->size = bo->size;
        m->sync_flags = rw;
        if (stride) *stride = bo->stride;
        *map_data = m;
        return (uint8_t *)base + (size_t)y * bo->stride + (size_t)x * bo->bpp;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t *, void **) = ds
        ? (void *(*)(void *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t *, void **))
          ds(RTLD_NEXT, "gbm_bo_map") : NULL;
    return real_fn ? real_fn(bo_p, x, y, width, height, flags, stride, map_data) : NULL;
}

__attribute__((visibility("default")))
void gbm_bo_unmap(void *bo_p, void *map_data) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        struct vgbm_map *m = (struct vgbm_map *)map_data;
        if (!m) return;
        struct z_dma_buf_sync sy = { .flags = Z_DMA_BUF_SYNC_END | m->sync_flags };
        if (bo->fd >= 0) (void)z_sys_ioctl(bo->fd, Z_DMA_BUF_IOCTL_SYNC, &sy);
        if (m->base) z_sys_munmap(m->base, (size_t)m->size);
        if (m->from_mmap) {
            z_sys_munmap(m, 4096);
        } else {
            m->base = NULL;
            __atomic_store_n(&m->in_use, 0, __ATOMIC_RELEASE);
        }
        return;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(void *, void *) = ds ? (void (*)(void *, void *))ds(RTLD_NEXT, "gbm_bo_unmap") : NULL;
    if (real_fn) real_fn(bo_p, map_data);
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_width(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->width;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *) = ds ? (uint32_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_width") : NULL;
    return real_fn ? real_fn(bo_p) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_height(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->height;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *) = ds ? (uint32_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_height") : NULL;
    return real_fn ? real_fn(bo_p) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_stride(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->stride;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *) = ds ? (uint32_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_stride") : NULL;
    return real_fn ? real_fn(bo_p) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_stride_for_plane(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) return plane == 0 ? ((struct vgbm_bo *)bo_p)->stride : 0U;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *, int) = ds ? (uint32_t (*)(void *, int))ds(RTLD_NEXT, "gbm_bo_get_stride_for_plane") : NULL;
    return real_fn ? real_fn(bo_p, plane) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_format(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->format;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *) = ds ? (uint32_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_format") : NULL;
    return real_fn ? real_fn(bo_p) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_bpp(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->bpp * 8U;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *) = ds ? (uint32_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_bpp") : NULL;
    return real_fn ? real_fn(bo_p) : 0U;
}

__attribute__((visibility("default")))
uint32_t gbm_bo_get_offset(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) { (void)plane; return 0U; }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint32_t (*real_fn)(void *, int) = ds ? (uint32_t (*)(void *, int))ds(RTLD_NEXT, "gbm_bo_get_offset") : NULL;
    return real_fn ? real_fn(bo_p, plane) : 0U;
}

__attribute__((visibility("default")))
void *gbm_bo_get_device(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->dev;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *) = ds ? (void *(*)(void *))ds(RTLD_NEXT, "gbm_bo_get_device") : NULL;
    return real_fn ? real_fn(bo_p) : NULL;
}

__attribute__((visibility("default")))
union z_gbm_bo_handle gbm_bo_get_handle(void *bo_p) {
    union z_gbm_bo_handle h = { .u64 = 0ULL };
    if (is_vgbm_bo(bo_p)) {
        h.u32 = ((struct vgbm_bo *)bo_p)->handle;
        return h;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    union z_gbm_bo_handle (*real_fn)(void *) = ds
        ? (union z_gbm_bo_handle (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_handle") : NULL;
    return real_fn ? real_fn(bo_p) : h;
}

__attribute__((visibility("default")))
union z_gbm_bo_handle gbm_bo_get_handle_for_plane(void *bo_p, int plane) {
    union z_gbm_bo_handle h = { .u64 = 0ULL };
    if (is_vgbm_bo(bo_p)) {
        h.u32 = (plane == 0) ? ((struct vgbm_bo *)bo_p)->handle : 0U;
        return h;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    union z_gbm_bo_handle (*real_fn)(void *, int) = ds
        ? (union z_gbm_bo_handle (*)(void *, int))ds(RTLD_NEXT, "gbm_bo_get_handle_for_plane") : NULL;
    return real_fn ? real_fn(bo_p, plane) : h;
}

__attribute__((visibility("default")))
int gbm_bo_get_fd(void *bo_p) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (bo->fd < 0) return -1;
        long dup_fd = z_sys_fcntl(bo->fd, Z_F_DUPFD_CLOEXEC, 0);
        return dup_fd >= 0 ? (int)dup_fd : -1;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *) = ds ? (int (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_fd") : NULL;
    return real_fn ? real_fn(bo_p) : -1;
}

__attribute__((visibility("default")))
int gbm_bo_get_fd_for_plane(void *bo_p, int plane) {
    if (is_vgbm_bo(bo_p)) return plane == 0 ? gbm_bo_get_fd(bo_p) : -1;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *, int) = ds ? (int (*)(void *, int))ds(RTLD_NEXT, "gbm_bo_get_fd_for_plane") : NULL;
    return real_fn ? real_fn(bo_p, plane) : -1;
}

__attribute__((visibility("default")))
uint64_t gbm_bo_get_modifier(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return Z_DRM_MOD_LINEAR;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    uint64_t (*real_fn)(void *) = ds ? (uint64_t (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_modifier") : NULL;
    return real_fn ? real_fn(bo_p) : Z_DRM_MOD_INVALID;
}

__attribute__((visibility("default")))
int gbm_bo_get_plane_count(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return 1;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *) = ds ? (int (*)(void *))ds(RTLD_NEXT, "gbm_bo_get_plane_count") : NULL;
    return real_fn ? real_fn(bo_p) : 0;
}

__attribute__((visibility("default")))
int gbm_bo_write(void *bo_p, const void *buf, size_t count) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (!buf || count > bo->size) return -1;
        uint32_t st = 0;
        void *md = NULL;
        void *dst = gbm_bo_map(bo_p, 0, 0, bo->width, bo->height, Z_GBM_TRANSFER_WRITE, &st, &md);
        if (!dst) return -1;
        z_copy_mem(dst, buf, count);
        gbm_bo_unmap(bo_p, md);
        return 0;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    int (*real_fn)(void *, const void *, size_t) = ds
        ? (int (*)(void *, const void *, size_t))ds(RTLD_NEXT, "gbm_bo_write") : NULL;
    return real_fn ? real_fn(bo_p, buf, count) : -1;
}

__attribute__((visibility("default")))
void gbm_bo_set_user_data(void *bo_p, void *data, void (*destroy_user_data)(void *, void *)) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        bo->user_data = data;
        bo->destroy_user_data = destroy_user_data;
        return;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(void *, void *, void (*)(void *, void *)) = ds
        ? (void (*)(void *, void *, void (*)(void *, void *)))ds(RTLD_NEXT, "gbm_bo_set_user_data") : NULL;
    if (real_fn) real_fn(bo_p, data, destroy_user_data);
}

__attribute__((visibility("default")))
void *gbm_bo_get_user_data(void *bo_p) {
    if (is_vgbm_bo(bo_p)) return ((struct vgbm_bo *)bo_p)->user_data;
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void *(*real_fn)(void *) = ds ? (void *(*)(void *))ds(RTLD_NEXT, "gbm_bo_get_user_data") : NULL;
    return real_fn ? real_fn(bo_p) : NULL;
}

__attribute__((visibility("default")))
void gbm_bo_destroy(void *bo_p) {
    if (is_vgbm_bo(bo_p)) {
        struct vgbm_bo *bo = (struct vgbm_bo *)bo_p;
        if (bo->destroy_user_data) {
            void (*cb)(void *, void *) = bo->destroy_user_data;
            void *ud = bo->user_data;
            bo->destroy_user_data = NULL;
            bo->user_data = NULL;
            cb(bo_p, ud);
        }
        if (bo->fd >= 0) {
            z_sys_close(bo->fd);
            bo->fd = -1;
        }
        vgbm_free_bo_slot(bo);
        return;
    }
    void *(*ds)(void *, const char *) = get_real_dlsym();
    void (*real_fn)(void *) = ds ? (void (*)(void *))ds(RTLD_NEXT, "gbm_bo_destroy") : NULL;
    if (real_fn) real_fn(bo_p);
}

static void *lookup_vgbm_sym(const char *sym) {
    if (sym[0] == 'd') {
        if (streq(sym, "drmGetDevices2")) return (void *)drmGetDevices2;
        if (streq(sym, "drmGetDevices")) return (void *)drmGetDevices;
        if (streq(sym, "drmGetDevice2")) return (void *)drmGetDevice2;
        if (streq(sym, "drmGetDevice")) return (void *)drmGetDevice;
        if (streq(sym, "drmFreeDevices")) return (void *)drmFreeDevices;
        if (streq(sym, "drmFreeDevice")) return (void *)drmFreeDevice;
        if (streq(sym, "drmGetVersion")) return (void *)drmGetVersion;
        if (streq(sym, "drmFreeVersion")) return (void *)drmFreeVersion;
        if (streq(sym, "drmGetNodeTypeFromFd")) return (void *)drmGetNodeTypeFromFd;
        if (streq(sym, "drmGetRenderDeviceNameFromFd")) return (void *)drmGetRenderDeviceNameFromFd;
        if (streq(sym, "drmGetDeviceNameFromFd2")) return (void *)drmGetDeviceNameFromFd2;
        if (streq(sym, "drmGetDeviceNameFromFd")) return (void *)drmGetDeviceNameFromFd;
        if (streq(sym, "drmGetCap")) return (void *)drmGetCap;
        return NULL;
    }
    if (sym[0] == 'g') {
        if (streq(sym, "gbm_create_device")) return (void *)gbm_create_device;
        if (streq(sym, "gbm_device_destroy")) return (void *)gbm_device_destroy;
        if (streq(sym, "gbm_device_get_fd")) return (void *)gbm_device_get_fd;
        if (streq(sym, "gbm_device_get_backend_name")) return (void *)gbm_device_get_backend_name;
        if (streq(sym, "gbm_device_is_format_supported")) return (void *)gbm_device_is_format_supported;
        if (streq(sym, "gbm_device_get_format_modifier_plane_count")) return (void *)gbm_device_get_format_modifier_plane_count;
        if (streq(sym, "gbm_bo_create")) return (void *)gbm_bo_create;
        if (streq(sym, "gbm_bo_create_with_modifiers")) return (void *)gbm_bo_create_with_modifiers;
        if (streq(sym, "gbm_bo_create_with_modifiers2")) return (void *)gbm_bo_create_with_modifiers2;
        if (streq(sym, "gbm_bo_import")) return (void *)gbm_bo_import;
        if (streq(sym, "gbm_bo_map")) return (void *)gbm_bo_map;
        if (streq(sym, "gbm_bo_unmap")) return (void *)gbm_bo_unmap;
        if (streq(sym, "gbm_bo_get_width")) return (void *)gbm_bo_get_width;
        if (streq(sym, "gbm_bo_get_height")) return (void *)gbm_bo_get_height;
        if (streq(sym, "gbm_bo_get_stride")) return (void *)gbm_bo_get_stride;
        if (streq(sym, "gbm_bo_get_stride_for_plane")) return (void *)gbm_bo_get_stride_for_plane;
        if (streq(sym, "gbm_bo_get_format")) return (void *)gbm_bo_get_format;
        if (streq(sym, "gbm_bo_get_bpp")) return (void *)gbm_bo_get_bpp;
        if (streq(sym, "gbm_bo_get_offset")) return (void *)gbm_bo_get_offset;
        if (streq(sym, "gbm_bo_get_device")) return (void *)gbm_bo_get_device;
        if (streq(sym, "gbm_bo_get_handle")) return (void *)gbm_bo_get_handle;
        if (streq(sym, "gbm_bo_get_handle_for_plane")) return (void *)gbm_bo_get_handle_for_plane;
        if (streq(sym, "gbm_bo_get_fd")) return (void *)gbm_bo_get_fd;
        if (streq(sym, "gbm_bo_get_fd_for_plane")) return (void *)gbm_bo_get_fd_for_plane;
        if (streq(sym, "gbm_bo_get_modifier")) return (void *)gbm_bo_get_modifier;
        if (streq(sym, "gbm_bo_get_plane_count")) return (void *)gbm_bo_get_plane_count;
        if (streq(sym, "gbm_bo_write")) return (void *)gbm_bo_write;
        if (streq(sym, "gbm_bo_set_user_data")) return (void *)gbm_bo_set_user_data;
        if (streq(sym, "gbm_bo_get_user_data")) return (void *)gbm_bo_get_user_data;
        if (streq(sym, "gbm_bo_destroy")) return (void *)gbm_bo_destroy;
    }
    return NULL;
}

__attribute__((visibility("default")))
void *dlsym(void *handle, const char *symbol) {
    void *(*fn)(void *, const char *) = get_real_dlsym();
    if (!fn) return NULL;
    if (!dlvsym || handle == RTLD_NEXT || !symbol) return fn(handle, symbol);
    char c0 = symbol[0];
    if (c0 == 'd' || c0 == 'g') {
        if (vgbm_enabled()) {
            void *vp = lookup_vgbm_sym(symbol);
            if (vp) return vp;
        }
        return fn(handle, symbol);
    }
    if (c0 != 'e' && c0 != 'v') return fn(handle, symbol);
    void *p = fn(handle, symbol);
    if (!p) return NULL;
    if (c0 == 'v') {
        if (streq(symbol, "vk_icdGetInstanceProcAddr") && p != (void *)my_icd_gipa) {
            Dl_info di = {0};
            if (dladdr(p, &di) && is_android_non_drm_icd(di.dli_fname)) {
                __atomic_store_n(&g_real_icd_gipa, (void *(*)(void *, const char *))p, __ATOMIC_RELEASE);
                return (void *)my_icd_gipa;
            }
        }
        return p;
    }
    if (streq(symbol, "eglGetProcAddress") && p != (void *)my_egl_gpa && need_egl_wrap() && is_sys_egl(p)) {
        __atomic_store_n(&g_real_gpa, (void *(*)(const char *))p, __ATOMIC_RELEASE);
        return (void *)my_egl_gpa;
    }
    if (streq(symbol, "eglInitialize") && p != (void *)my_egl_init && need_egl_wrap() && is_sys_egl(p)) {
        __atomic_store_n(&g_real_init, (unsigned int (*)(void *, int *, int *))p, __ATOMIC_RELEASE);
        return (void *)my_egl_init;
    }
    if (streq(symbol, "eglQueryDevicesEXT") && p != (void *)my_egl_query_devices && need_egl_wrap() && is_sys_egl(p)) {
        __atomic_store_n(&g_real_qd, (unsigned int (*)(int, void **, int *))p, __ATOMIC_RELEASE);
        return (void *)my_egl_query_devices;
    }
    if (streq(symbol, "eglQueryDeviceStringEXT") && need_egl_wrap() && is_sys_egl(p)) {
        __atomic_store_n(&g_real_qds, (const char *(*)(void *, int))p, __ATOMIC_RELEASE);
    }
    return p;
}

__attribute__((visibility("default")))
char *getenv(const char *name) {
    char *(*fn)(const char *) = get_real_getenv();
    if (!fn) return NULL;
    if (!dlvsym) return fn(name);
    char *val = fn(name);
    if (!val && name && name[0] == 'L' && streq(name, "LIBGL_ALWAYS_SOFTWARE") && zink_active(fn)) {
        Dl_info di = {0};
        if (dladdr(__builtin_return_address(0), &di) && has_sub(di.dli_fname, "libEGL_mesa")) {
            return "1";
        }
    }
    return val;
}
