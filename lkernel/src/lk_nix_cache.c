/* Included by lkernel/lkernel.c (Unity Build).
 * Lock-free 2-way Seqlock cache for finalized (read-only) /nix/store/<entry>/... paths.
 * Avoids O(depth^2) per-component readlinkat + SELinux avc_lookup storms (e.g. Qt QIconLoader).
 * Invalidated on any in-process mutating path syscall, chroot, or execve; lives in .bss (0B on disk).
 */

#define NIX_CACHE_BUCKETS 2048U
#define NIX_CACHE_WAYS    2U
#define NIX_CACHE_KEY_MAX 236U
#define NIX_FNV_OFFSET    14695981039346656037ULL
#define NIX_FNV_PRIME     1099511628211ULL

enum {
    NC_EMPTY        = 0,
    NC_NONLINK      = 1,
    NC_ENOENT       = 2,
    NC_IMMUT_ROOT   = 3,
    NC_EMPTY_DIR    = 4,
    NC_NONEMPTY_DIR = 5,
};

struct nix_cache_slot {
    uint32_t seq;
    uint32_t gen;
    uint64_t hash;
    uint16_t len;
    uint8_t  kind;
    uint8_t  _pad;
    char     path[NIX_CACHE_KEY_MAX];
};
_Static_assert(sizeof(struct nix_cache_slot) == 256, "nix_cache_slot size mismatch");

static struct nix_cache_slot g_nix_cache[NIX_CACHE_BUCKETS][NIX_CACHE_WAYS];
static uint32_t g_nix_cache_gen = 1;
static uint32_t g_nix_store_ok_gen;
static char g_nix_host[PATH_MAX_LEN];
static size_t g_nix_host_len;

static inline uint64_t nix_hash_step(uint64_t h, const char *s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        h ^= (uint8_t)s[i];
        h *= NIX_FNV_PRIME;
    }
    return h;
}

static inline uint64_t nix_hash_final(uint64_t h) {
    return h ? h : 1ULL;
}

static inline void nix_cache_invalidate(void) {
    if (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_RELAXED)) {
        __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
    }
}

static inline void nix_cache_reset_root(void) {
    __atomic_store_n(&g_nix_store_ok_gen, 0U, __ATOMIC_RELEASE);
    __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
}

static inline void nix_cache_invalidate_path(const char *host_path) {
    if (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) && g_nix_host_len > 0 &&
        (path_prefix_match(host_path, g_nix_host, g_nix_host_len) ||
         path_prefix_match(g_nix_host, host_path, c_strlen(host_path)))) {
        __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
    }
}

static uint8_t nix_cache_get_h(uint32_t gen, const char *path, size_t len, uint64_t raw_h) {
    if (len == 0 || len > NIX_CACHE_KEY_MAX) return NC_EMPTY;
    uint64_t h = nix_hash_final(raw_h);
    uint32_t b = (uint32_t)(h & (NIX_CACHE_BUCKETS - 1U));
    for (uint32_t w = 0; w < NIX_CACHE_WAYS; w++) {
        const struct nix_cache_slot *s = &g_nix_cache[b][w];
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) continue;
        if (s->gen != gen || s->hash != h || s->len != (uint16_t)len) continue;
        size_t i = 0;
        int match = 1;
        while (i + 8 <= len) {
            uint64_t a, b8;
            memcpy(&a, s->path + i, 8);
            memcpy(&b8, path + i, 8);
            if (a != b8) { match = 0; break; }
            i += 8;
        }
        if (match) {
            for (; i < len; i++) {
                if (s->path[i] != path[i]) { match = 0; break; }
            }
        }
        uint8_t kind = s->kind;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        uint32_t v2 = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (match && v1 == v2) return kind;
    }
    return NC_EMPTY;
}

static void nix_cache_put_h(uint32_t gen, const char *path, size_t len, uint64_t raw_h, uint8_t kind) {
    if (len == 0 || len > NIX_CACHE_KEY_MAX) return;
    uint64_t h = nix_hash_final(raw_h);
    uint32_t b = (uint32_t)(h & (NIX_CACHE_BUCKETS - 1U));
    uint32_t pick = (uint32_t)((h >> 16) & (NIX_CACHE_WAYS - 1U));
    for (uint32_t w = 0; w < NIX_CACHE_WAYS; w++) {
        const struct nix_cache_slot *s = &g_nix_cache[b][w];
        uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
        if (v & 1U) continue;
        if (s->gen != gen || (s->hash == h && s->len == (uint16_t)len)) { pick = w; break; }
    }
    struct nix_cache_slot *s = &g_nix_cache[b][pick];
    uint32_t v = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
    if (v & 1U) return;
    if (!__atomic_compare_exchange_n(&s->seq, &v, v + 1U, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) return;
    s->gen = gen;
    s->hash = h;
    s->len = (uint16_t)len;
    s->kind = kind;
    memcpy(s->path, path, len);
    __atomic_store_n(&s->seq, v + 2U, __ATOMIC_RELEASE);
}

/* Out-of-line so struct stat / dirent buffer stay off resolve_guest_path's SIGSYS stack frame. */
static int __attribute__((noinline)) is_readonly_dir_host(const char *host_path) {
    struct stat st;
    long r = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st, AT_SYMLINK_NOFOLLOW);
    return r == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 0222) == 0;
}

static int __attribute__((noinline)) is_empty_readonly_dir_host(const char *host_path) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)host_path,
                      O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    struct stat st;
    int empty = 0;
    if (sc2(__NR_fstat, fd, (long)&st) == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 0222) == 0) {
        char dbuf[512];
        empty = 1;
        for (;;) {
            long n = sc3(__NR_getdents64, fd, (long)dbuf, (long)sizeof(dbuf));
            if (n == 0) break;
            if (n < 0) { empty = 0; break; }
            long pos = 0;
            while (pos < n) {
                struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
                if (d->d_reclen == 0) { empty = 0; break; }
                const char *nm = d->d_name;
                if (!(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                    empty = 0;
                    break;
                }
                pos += d->d_reclen;
            }
            if (!empty) break;
        }
    }
    (void)sc1(__NR_close, fd);
    return empty;
}
