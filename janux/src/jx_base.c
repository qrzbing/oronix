/* Included by janux/janux.c (Unity Build).
 * Freestanding libc primitives, unified decimal/proc-fd formatting, I/O helpers,
 * address interval utilities, and the 32-slot lock-free scratch buffer pool.
 */

void *memcpy(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    while (n--) *d++ = *s++;
    return dst;
}

void *memset(void *dst, int c, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    while (n--) *d++ = (uint8_t)c;
    return dst;
}

static void c_memmove(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    if (d < s) {
        while (n--) *d++ = *s++;
    } else if (d > s) {
        d += n;
        s += n;
        while (n--) *--d = *--s;
    }
}

static size_t c_strlen(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}

static int c_strcmp(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return (unsigned char)*a - (unsigned char)*b;
}

static int c_strncmp(const char *a, const char *b, size_t n) {
    for (size_t i = 0; i < n; i++) {
        if (a[i] != b[i] || !a[i]) return (unsigned char)a[i] - (unsigned char)b[i];
    }
    return 0;
}

static inline int c_memeq(const char *a, const char *b, size_t len) {
    size_t i = 0;
    while (i + 8 <= len) {
        uint64_t wa, wb;
        memcpy(&wa, a + i, 8);
        memcpy(&wb, b + i, 8);
        if (wa != wb) return 0;
        i += 8;
    }
    for (; i < len; i++) {
        if (a[i] != b[i]) return 0;
    }
    return 1;
}

static int ends_with(const char *s, const char *sfx) {
    size_t sl = c_strlen(s), fl = c_strlen(sfx);
    return sl >= fl && c_strcmp(s + sl - fl, sfx) == 0;
}

static int path_prefix_match(const char *path, const char *pfx, size_t pfx_len) {
    if (pfx_len == 0) return 0;
    if (pfx_len == 1 && pfx[0] == '/') return path[0] == '/';
    return c_strncmp(path, pfx, pfx_len) == 0 && (path[pfx_len] == '\0' || path[pfx_len] == '/');
}

static uintptr_t parse_hex(const char *s, const char **endp) {
    uintptr_t v = 0;
    while (*s) {
        char c = *s;
        if (c >= '0' && c <= '9') v = (v << 4) | (uintptr_t)(c - '0');
        else if (c >= 'a' && c <= 'f') v = (v << 4) | (uintptr_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') v = (v << 4) | (uintptr_t)(c - 'A' + 10);
        else break;
        s++;
    }
    if (endp) *endp = s;
    return v;
}

static size_t __attribute__((noinline)) fmt_u64(char *out, uint64_t v) {
    char rev[24];
    size_t ri = 0;
    if (v == 0) rev[ri++] = '0';
    while (v > 0) {
        rev[ri++] = (char)('0' + (v % 10));
        v /= 10;
    }
    for (size_t i = 0; i < ri; i++) out[i] = rev[ri - 1 - i];
    out[ri] = '\0';
    return ri;
}

/* Format "/proc/self/fd/<fd>" into out (caller buffer >= 32B); returns length without NUL. */
static size_t __attribute__((noinline)) fmt_proc_fd(char *out, int fd) {
    static const char pfx[] = "/proc/self/fd/";
    size_t plen = sizeof(pfx) - 1;
    memcpy(out, pfx, plen);
    return plen + fmt_u64(out + plen, (uint32_t)fd);
}

static void write_str(int fd, const char *s) {
    (void)sc3(__NR_write, fd, (long)s, (long)c_strlen(s));
}

static void write_num(int fd, long v) {
    char buf[32];
    size_t pos = 0;
    uint64_t mag;
    if (v < 0) {
        buf[pos++] = '-';
        mag = 0ULL - (uint64_t)v;
    } else {
        mag = (uint64_t)v;
    }
    pos += fmt_u64(buf + pos, mag);
    (void)sc3(__NR_write, fd, (long)buf, (long)pos);
}

static void die(const char *msg, long err) {
    write_str(2, "janux: ");
    write_str(2, msg);
    if (err != 0) {
        write_str(2, " (err=");
        write_num(2, err);
        write_str(2, ")");
    }
    write_str(2, "\n");
    sc1(__NR_exit_group, 127);
    __builtin_unreachable();
}

static inline uintptr_t page_down(uintptr_t v) { return v & ~(g_page_size - 1UL); }
static inline uintptr_t page_up(uintptr_t v) { return (v + g_page_size - 1UL) & ~(g_page_size - 1UL); }

static inline int ranges_overlap(uintptr_t a_lo, uintptr_t a_hi, uintptr_t b_lo, uintptr_t b_hi) {
    return b_lo < b_hi && a_lo < b_hi && a_hi > b_lo;
}

static void carve_out_range(struct addr_range *pcs, int *np, int cap, int *trunc,
                            uintptr_t plo, uintptr_t phi) {
    if (plo >= phi) return;
    int i = 0;
    while (i < *np) {
        uintptr_t lo = pcs[i].lo, hi = pcs[i].hi;
        if (hi <= plo || lo >= phi) {
            i++;
            continue;
        }
        if (plo <= lo && phi >= hi) {
            pcs[i] = pcs[--(*np)];
            continue;
        }
        if (plo <= lo) {
            pcs[i].lo = phi;
            i++;
            continue;
        }
        if (phi >= hi) {
            pcs[i].hi = plo;
            i++;
            continue;
        }
        pcs[i].hi = plo;
        if (*np < cap) {
            pcs[*np].lo = phi;
            pcs[*np].hi = hi;
            (*np)++;
        } else {
            *trunc = 1;
        }
        i++;
    }
}

static long pread_all(int fd, void *buf, size_t n, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t done = 0;
    while (done < n) {
        long r = sc4(__NR_pread64, fd, (long)(p + done), (long)(n - done), (long)(off + done));
        if (r < 0) {
            if (r == -EINTR) continue;
            return r;
        }
        if (r == 0) break;
        done += (size_t)r;
    }
    return (long)done;
}

static int __attribute__((noinline)) scratch_acquire_slow(void) {
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t old_pid = __atomic_load_n(&g_scratch_pid, __ATOMIC_ACQUIRE);
    if (pid != old_pid) {
        if (__atomic_compare_exchange_n(&g_scratch_pid, &old_pid, pid, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            /* Recover from untrapped fork(): parent sibling slots no longer exist in this child. */
            __atomic_store_n(&g_scratch_mask, 1U, __ATOMIC_RELEASE);
            return 0;
        }
        uint32_t cur = __atomic_load_n(&g_scratch_mask, __ATOMIC_RELAXED);
        for (;;) {
            uint32_t free_bits = ~cur;
            if (free_bits == 0U) return -1;
            int idx = __builtin_ctz(free_bits);
            uint32_t next = cur | (1U << (unsigned)idx);
            if (__atomic_compare_exchange_n(&g_scratch_mask, &cur, next, 1,
                                            __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                return idx;
            }
        }
    }
    return -1;
}

static inline int scratch_acquire(void) {
    if (__builtin_expect(!g_scratch_pool, 0)) return -1;
    uint32_t cur = __atomic_load_n(&g_scratch_mask, __ATOMIC_RELAXED);
    for (;;) {
        uint32_t free_bits = ~cur;
        if (__builtin_expect(free_bits == 0U, 0)) return scratch_acquire_slow();
        int idx = __builtin_ctz(free_bits);
        uint32_t next = cur | (1U << (unsigned)idx);
        if (__atomic_compare_exchange_n(&g_scratch_mask, &cur, next, 1,
                                        __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
            return idx;
        }
    }
}

static inline void scratch_release(int idx) {
    if (idx >= 0) {
        __atomic_fetch_and(&g_scratch_mask, ~(1U << (unsigned)idx), __ATOMIC_RELEASE);
    }
}

static inline void release_slot_now(int *slot_idx) {
    if (slot_idx && *slot_idx >= 0) {
        scratch_release(*slot_idx);
        *slot_idx = -1;
    }
}

static inline void scratch_reset_all(void) {
    __atomic_store_n(&g_scratch_pid, (uint32_t)sc0(__NR_getpid), __ATOMIC_RELEASE);
    __atomic_store_n(&g_scratch_mask, 0U, __ATOMIC_RELEASE);
}
