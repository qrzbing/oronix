/*
 * Minimal zero-DT_NEEDED LD_PRELOAD shim for Linux guests running Mesa Zink
 * on unrooted Android (where /dev/dri/renderD128 is blocked by SELinux).
 * On musl guests (where dlvsym is absent), acts as a transparent passthrough
 * by resolving dlsym/getenv directly from libc.musl via dl_iterate_phdr.
 *
 * 1. Mesa's eglInitialize() clears disp->Options.Zink after DRM init fails, dropping
 *    back to wl_shm CPU readback instead of Kopper Vulkan WSI. Returning "1" for
 *    LIBGL_ALWAYS_SOFTWARE only when queried from libEGL_mesa while /run/user/0/wl-dmabuf
 *    is present routes straight into the swrast+Zink (Kopper -> zwp_linux_dmabuf_v1) path
 *    without forcing a CPU GPU or breaking software fallback when Host GPU is unavailable.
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
 * 5. On Linux < 6.0 Android kernels (lacking DMA_BUF_IOCTL_EXPORT_SYNC_FILE), the host signals
 *    /run/user/0/wl-dmabuf-nosync alongside /run/user/0/wl-dmabuf. Wrap vkQueuePresentKHR to
 *    call vkQueueWaitIdle before present so implicit sync races do not tear/corrupt frames,
 *    with zero per-frame wrapper overhead on Linux >= 6.0. Non-RTLD_NEXT dlsym lookups chain
 *    through g_next_dlsym for safe dual-LD_PRELOAD stacking.
 */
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
static void *(*g_libc_dlsym)(void *, const char *);
static void *(*g_next_dlsym)(void *, const char *);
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
static int g_icd_lock;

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
    void *dlsym_fn, *getenv_fn, *fb_dlsym, *fb_getenv;
};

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
    if (ds == (void *)dlsym) ds = NULL;
    if (ge == (void *)getenv) ge = NULL;
    if (has_sub(soname, "libc.musl-") || has_sub(info->dlpi_name, "ld-musl-")) {
        if (ds) st->dlsym_fn = ds;
        if (ge) st->getenv_fn = ge;
        return (st->dlsym_fn && st->getenv_fn) ? 1 : 0;
    }
    if (!st->fb_dlsym && ds) st->fb_dlsym = ds;
    if (!st->fb_getenv && ge) st->fb_getenv = ge;
    return 0;
}

static void resolve_nonglibc_syms(void) {
    if (dlvsym) return;
    if (__atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE) &&
        __atomic_load_n(&g_real_getenv, __ATOMIC_ACQUIRE)) return;
    Dl_info self_di = {0};
    struct libc_syms st = {0};
    if (dladdr((void *)resolve_nonglibc_cb, &self_di)) {
        st.self_base = (uint64_t)(uintptr_t)self_di.dli_fbase;
    }
    dl_iterate_phdr(resolve_nonglibc_cb, &st);
    void *ds = st.dlsym_fn ? st.dlsym_fn : st.fb_dlsym;
    void *ge = st.getenv_fn ? st.getenv_fn : st.fb_getenv;
    if (ds) __atomic_store_n(&g_libc_dlsym, (void *(*)(void *, const char *))ds, __ATOMIC_RELEASE);
    if (ge) __atomic_store_n(&g_real_getenv, (char *(*)(const char *))ge, __ATOMIC_RELEASE);
}

__attribute__((constructor))
static void zinkkopper_init(void) {
    /* Resolve musl symbols eagerly before getenv/dlsym can be called from other constructors. */
    resolve_nonglibc_syms();
}

__attribute__((noinline))
static void *(*resolve_libc_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = NULL;
    void *(*dvs)(void *, const char *, const char *) = dlvsym;
    if (dvs) {
        fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.34");
#if defined(__aarch64__)
        if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.17");
#elif defined(__x86_64__)
        if (!fn) fn = (void *(*)(void *, const char *))dvs(RTLD_NEXT, "dlsym", "GLIBC_2.2.5");
#endif
        if (fn) __atomic_store_n(&g_libc_dlsym, fn, __ATOMIC_RELEASE);
    } else {
        resolve_nonglibc_syms();
        fn = __atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE);
    }
    return fn;
}

static void *(*get_libc_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_libc_dlsym, __ATOMIC_ACQUIRE);
    return fn ? fn : resolve_libc_dlsym();
}

static void *(*get_next_dlsym(void))(void *, const char *) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_next_dlsym, __ATOMIC_ACQUIRE);
    if (!fn) {
        void *(*libc_fn)(void *, const char *) = get_libc_dlsym();
        if (!libc_fn) return NULL;
        void *next = NULL;
        if (dlvsym) {
            next = libc_fn(RTLD_NEXT, "dlsym");
            if (next) {
                Dl_info self_di = {0}, next_di = {0};
                if (dladdr((void *)resolve_libc_dlsym, &self_di) &&
                    dladdr(next, &next_di) &&
                    self_di.dli_fbase == next_di.dli_fbase) {
                    next = NULL;
                }
            }
        }
        if (!next) next = (void *)libc_fn;
        fn = (void *(*)(void *, const char *))next;
        __atomic_store_n(&g_next_dlsym, fn, __ATOMIC_RELEASE);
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
        void *(*ds)(void *, const char *) = get_libc_dlsym();
        if (!ds) return NULL;
        fn = (char *(*)(const char *))ds(RTLD_NEXT, "getenv");
        if (fn) __atomic_store_n(&g_real_getenv, fn, __ATOMIC_RELEASE);
    }
    return fn;
}

static int zink_active(char *(*fn)(const char *)) {
    const char *drv = fn("MESA_LOADER_DRIVER_OVERRIDE");
    const char *wl = fn("WAYLAND_DISPLAY");
    return drv && streq(drv, "zink") && wl && wl[0] &&
           access("/run/user/0/wl-dmabuf", 0) == 0 &&
           access("/dev/dri/renderD128", 4) != 0;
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
    void *(*ds)(void *, const char *) = get_libc_dlsym();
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

static int vk_need_present_sync(void) {
    char *(*ge)(const char *) = get_real_getenv();
    if (ge) {
        const char *dis = ge("ORONIX_DISABLE_PRESENT_SYNC");
        if (dis && streq(dis, "1")) return 0;
        const char *force = ge("ORONIX_FORCE_PRESENT_SYNC");
        if (force && streq(force, "1")) return 1;
    }
    return access("/run/user/0/wl-dmabuf", 0) == 0 &&
           access("/run/user/0/wl-dmabuf-nosync", 0) == 0;
}

static int32_t my_icd_qpresent(void *queue, const void *pPresentInfo) {
    int32_t (*qp)(void *, const void *) = __atomic_load_n(&g_real_icd_qpresent, __ATOMIC_ACQUIRE);
    int32_t (*qwi)(void *) = __atomic_load_n(&g_real_icd_qwi, __ATOMIC_ACQUIRE);
    if (!qp) return VK_ERROR_INITIALIZATION_FAILED;
    if (queue && qwi) (void)qwi(queue);
    return qp(queue, pPresentInfo);
}

static void *my_icd_gdpa(void *dev, const char *name) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_real_icd_gdpa, __ATOMIC_ACQUIRE);
    if (!fn) return NULL;
    void *p = fn(dev, name);
    if (p && name && name[0] == 'v' &&
        streq(name, "vkQueuePresentKHR") && p != (void *)my_icd_qpresent &&
        vk_need_present_sync()) {
        void *qwi = fn(dev, "vkQueueWaitIdle");
        if (!qwi) return p;
        __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))qwi, __ATOMIC_RELEASE);
        __atomic_store_n(&g_real_icd_qpresent, (int32_t (*)(void *, const void *))p, __ATOMIC_RELEASE);
        return (void *)my_icd_qpresent;
    }
    return p;
}

static void *my_icd_gipa(void *inst, const char *name) {
    void *(*fn)(void *, const char *) = __atomic_load_n(&g_real_icd_gipa, __ATOMIC_ACQUIRE);
    if (!fn) return NULL;
    void *p = fn(inst, name);
    if (!p || !name || name[0] != 'v') return p;
    if (!inst) {
        if (streq(name, "vkEnumerateInstanceExtensionProperties") && p != (void *)my_icd_enum_exts) {
            __atomic_store_n(&g_real_icd_enum_exts,
                (int32_t (*)(const char *, uint32_t *, VkExtensionProperties *))p, __ATOMIC_RELEASE);
            return (void *)my_icd_enum_exts;
        }
        return p;
    }
    if (streq(name, "vkGetDeviceProcAddr") && p != (void *)my_icd_gdpa && vk_need_present_sync()) {
        __atomic_store_n(&g_real_icd_gdpa, (void *(*)(void *, const char *))p, __ATOMIC_RELEASE);
        return (void *)my_icd_gdpa;
    }
    if (streq(name, "vkQueuePresentKHR") && p != (void *)my_icd_qpresent && vk_need_present_sync()) {
        void *qwi = fn(inst, "vkQueueWaitIdle");
        if (!qwi) return p;
        __atomic_store_n(&g_real_icd_qwi, (int32_t (*)(void *))qwi, __ATOMIC_RELEASE);
        __atomic_store_n(&g_real_icd_qpresent, (int32_t (*)(void *, const void *))p, __ATOMIC_RELEASE);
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

__attribute__((noinline))
static void *dlsym_intercept(void *handle, const char *symbol) {
    void *(*fn)(void *, const char *) = get_next_dlsym();
    if (!fn) return NULL;
    if (symbol[0] != 'e' && symbol[0] != 'v') return fn(handle, symbol);
    void *p = fn(handle, symbol);
    if (!p) return NULL;
    if (symbol[0] == 'v') {
        if (streq(symbol, "vk_icdGetInstanceProcAddr") && p != (void *)my_icd_gipa) {
            Dl_info di = {0};
            if (dladdr(p, &di) && is_android_non_drm_icd(di.dli_fname)) {
                while (__atomic_exchange_n(&g_icd_lock, 1, __ATOMIC_ACQUIRE)) {}
                void *(*prev)(void *, const char *) = __atomic_load_n(&g_real_icd_gipa, __ATOMIC_ACQUIRE);
                if (prev != (void *(*)(void *, const char *))p) {
                    if (prev != NULL) {
                        __atomic_store_n(&g_real_icd_enum_exts, NULL, __ATOMIC_RELEASE);
                        __atomic_store_n(&g_real_icd_gdpa, NULL, __ATOMIC_RELEASE);
                        __atomic_store_n(&g_real_icd_qpresent, NULL, __ATOMIC_RELEASE);
                        __atomic_store_n(&g_real_icd_qwi, NULL, __ATOMIC_RELEASE);
                    }
                    __atomic_store_n(&g_real_icd_gipa, (void *(*)(void *, const char *))p, __ATOMIC_RELEASE);
                }
                __atomic_store_n(&g_icd_lock, 0, __ATOMIC_RELEASE);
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
void *dlsym(void *handle, const char *symbol) {
    void *(*libc_fn)(void *, const char *) = get_libc_dlsym();
    if (!libc_fn) return NULL;
    if (!dlvsym || handle == RTLD_NEXT || !symbol) {
#if defined(__clang__) && defined(__has_attribute)
#if __has_attribute(musttail)
        __attribute__((musttail)) return libc_fn(handle, symbol);
#else
        return libc_fn(handle, symbol);
#endif
#else
        return libc_fn(handle, symbol);
#endif
    }
    return dlsym_intercept(handle, symbol);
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
