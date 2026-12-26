/* Included by janux/janux.c (Unity Build).
 * Cross-process coherent rootfs mutable directory non-symlink cache (Layer 3).
 * Gated by JANUX_ENABLE_DIR_CACHE; compiles down to zero-cost inline stubs when disabled.
 *
 * Security & coherence contract:
 *  - Only caches verified non-symlink directories strictly inside g_rootfs
 *    (never external -b bind mounts, never /proc, /sys, /dev, never /nix/store, never symlinks).
 *  - Keyed by (shared_gen, local_gen, vpath_hash) where *g_shared_dir_gen lives on a
 *    1-page MAP_SHARED file (<ipc_dir>/dirgen) protected from guest munmap on execve.
 *  - Every janux process bumps *g_shared_dir_gen before and after symlink/link/rename/rmdir
 *    and on chroot/mount changes via dir_cache_bump_epoch().
 *  - Gracefully disabled (g_shared_dir_gen == NULL) if MAP_SHARED init fails (e.g. RO rootfs).
 */

#if JANUX_ENABLE_DIR_CACHE

#define DIR_CACHE_BUCKETS 512U
#define DIR_CACHE_WAYS    2U
#define DIR_CACHE_KEY_MAX 228U

struct dir_cache_slot {
    uint32_t seq;
    uint32_t local_gen;
    uint64_t shared_gen;
    uint64_t hash;
    uint16_t len;
    uint16_t _pad;
    char     path[DIR_CACHE_KEY_MAX];
};
_Static_assert(sizeof(struct dir_cache_slot) == 256, "dir_cache_slot size mismatch");

static struct dir_cache_slot g_dir_cache[DIR_CACHE_BUCKETS][DIR_CACHE_WAYS];
static uint32_t g_dir_local_gen = 1;

static void dir_cache_init(void) {
    g_shared_dir_gen = NULL;
    g_shared_dir_gen_sz = 0;
    if (g_ipc_dir_len == 0 || g_ipc_dir_len + 8 >= PATH_MAX_LEN) return;

    long mr = sc3(__NR_mkdirat, AT_FDCWD, (long)g_ipc_dir, 0700);
    if (mr < 0 && mr != -EEXIST) return;

    char pbuf[PATH_MAX_LEN];
    memcpy(pbuf, g_ipc_dir, g_ipc_dir_len);
    memcpy(pbuf + g_ipc_dir_len, "/dirgen", 8);

    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)pbuf,
                      O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return;

    size_t map_sz = g_page_size;
    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISREG(st.st_mode)) {
        (void)sc1(__NR_close, fd);
        return;
    }
    if (st.st_size < 0 || (size_t)st.st_size < map_sz) {
        if (sc2(__NR_ftruncate, fd, (long)map_sz) < 0) {
            (void)sc1(__NR_close, fd);
            return;
        }
    }

    long m = sc6(__NR_mmap, 0, (long)map_sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    (void)sc1(__NR_close, fd);
    if (m < 0 && m > -4096) return;

    uint64_t *gp = (uint64_t *)m;
    uint64_t zero = 0;
    __atomic_compare_exchange_n(gp, &zero, 1ULL, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED);
    g_shared_dir_gen_sz = map_sz;
    __atomic_store_n(&g_shared_dir_gen, gp, __ATOMIC_RELEASE);
}

static inline void dir_cache_bump_epoch(void) {
    uint64_t *gp = __atomic_load_n(&g_shared_dir_gen, __ATOMIC_ACQUIRE);
    if (gp) __atomic_fetch_add(gp, 1ULL, __ATOMIC_RELEASE);
    __atomic_fetch_add(&g_dir_local_gen, 1U, __ATOMIC_RELEASE);
}

static inline int dir_cache_begin(uint64_t *sgen_out, uint32_t *lgen_out) {
    if (__builtin_expect(dyn_mnt_topo_dirty(), 0)) return 0;
    uint64_t *gp = __atomic_load_n(&g_shared_dir_gen, __ATOMIC_ACQUIRE);
    if (__builtin_expect(!gp, 0)) return 0;
    uint64_t sg = __atomic_load_n(gp, __ATOMIC_ACQUIRE);
    if (__builtin_expect(sg == 0, 0)) return 0;
    *sgen_out = sg;
    *lgen_out = __atomic_load_n(&g_dir_local_gen, __ATOMIC_ACQUIRE);
    return 1;
}

static int dir_cache_get(uint64_t sgen, uint32_t lgen, const char *path, size_t len) {
    if (len < 2 || len > DIR_CACHE_KEY_MAX) return 0;
    uint64_t h = nix_hash_final(nix_hash_step(NIX_FNV_OFFSET, path, len));
    uint32_t b = (uint32_t)(h & (DIR_CACHE_BUCKETS - 1U));
    for (uint32_t w = 0; w < DIR_CACHE_WAYS; w++) {
        const struct dir_cache_slot *s = &g_dir_cache[b][w];
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) continue;
        if (s->shared_gen != sgen || s->local_gen != lgen ||
            s->hash != h || s->len != (uint16_t)len) {
            continue;
        }
        int match = c_memeq(s->path, path, len);
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (match && v1 == v2) return 1;
    }
    return 0;
}

static void __attribute__((noinline)) dir_cache_put(uint64_t sgen, uint32_t lgen, const char *path, size_t len) {
    if (sgen == 0 || len < 2 || len > DIR_CACHE_KEY_MAX) return;
    uint64_t h = nix_hash_final(nix_hash_step(NIX_FNV_OFFSET, path, len));
    uint32_t b = (uint32_t)(h & (DIR_CACHE_BUCKETS - 1U));
    uint32_t pick = (uint32_t)((h >> 16) & (DIR_CACHE_WAYS - 1U));
    for (uint32_t w = 0; w < DIR_CACHE_WAYS; w++) {
        const struct dir_cache_slot *s = &g_dir_cache[b][w];
        uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (v & 1U) continue;
        if (s->shared_gen != sgen || s->local_gen != lgen ||
            (s->hash == h && s->len == (uint16_t)len)) {
            pick = w;
            break;
        }
    }
    struct dir_cache_slot *s = &g_dir_cache[b][pick];
    uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (v & 1U) return;
    if (!__atomic_compare_exchange_n(&s->seq, &v, v + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) return;
    s->local_gen = lgen;
    s->shared_gen = sgen;
    s->hash = h;
    s->len = (uint16_t)len;
    memcpy(s->path, path, len);
    __atomic_store_n(&s->seq, v + 2U, __ATOMIC_RELEASE);
}

static inline void dir_cache_commit_pending(struct scratch_slot *sc, long leaf_ret) {
    if (!sc || sc->dc_pending_len == 0) return;
    uint32_t plen = sc->dc_pending_len;
    sc->dc_pending_len = 0;
    if (__builtin_expect(dyn_mnt_topo_dirty(), 0)) return;
    if (leaf_ret != -ENOTDIR &&
        (leaf_ret >= 0 || leaf_ret == -ENOENT || leaf_ret == -EACCES || leaf_ret == -ELOOP)) {
        dir_cache_put(sc->dc_sgen, sc->dc_lgen, sc->vpath, (size_t)plen);
    }
}

/*
 * Scan rem (starting with '/') for a clean parent directory prefix (no '.', '..', or '//'
 * before the final '/'). Returns parent length (>= 2) or 0 if ineligible.
 */
static size_t dir_cache_scan_parent(const char *rem) {
    if (rem[0] != '/' || rem[1] == '\0' || rem[1] == '/') return 0;
    size_t i = 0;
    size_t last_slash = 0;
    while (rem[i]) {
        if (rem[i] != '/') return 0;
        if (rem[i + 1] == '\0') break; /* trailing '/' -> parent is rem[0..i) */
        if (rem[i + 1] == '/') return 0;
        size_t cs = i + 1;
        size_t j = cs;
        while (rem[j] && rem[j] != '/') j++;
        size_t cl = j - cs;
        if (rem[j] == '\0') {
            /* Final component (may be '.', '..', or leaf) -> stop before it */
            return last_slash;
        }
        /* Intermediate component must not be '.' or '..' */
        if (cl == 1 && rem[cs] == '.') return 0;
        if (cl == 2 && rem[cs] == '.' && rem[cs + 1] == '.') return 0;
        last_slash = j;
        i = j;
    }
    return last_slash;
}

#else /* !JANUX_ENABLE_DIR_CACHE */

static inline void dir_cache_init(void) {}
static inline void dir_cache_bump_epoch(void) {}
static inline void dir_cache_commit_pending(struct scratch_slot *sc, long leaf_ret) {
    (void)sc; (void)leaf_ret;
}

#endif /* JANUX_ENABLE_DIR_CACHE */
