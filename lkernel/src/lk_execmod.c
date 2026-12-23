/* Included by lkernel/lkernel.c (Unity Build).
 * Android untrusted_app SELinux file { execmod } atomic mremap fallback with
 * PROT_NONE guard pages and pipe-backed zero-SIGBUS EOF probing.
 */

static void copy_pages(void *dst, const void *src, size_t n) {
    uint64_t *d = (uint64_t *)dst;
    const uint64_t *s = (const uint64_t *)src;
    size_t words = n >> 3;
    for (size_t i = 0; i < words; i++) d[i] = s[i];
}

struct mp_vma {
    uintptr_t lo;
    uintptr_t hi;
    uintptr_t copy_end;
    int prot;
    int need_probe;
};

struct execmod_maps_ctx {
    uintptr_t start;
    uintptr_t end;
    uintptr_t covered;
    int all_readable;
    int has_file_vma;
    struct mp_vma *vmas;
    int nvmas;
    int max_vmas;
};

static int execmod_maps_cb(const struct lk_map_entry *e, void *ctx_ptr) {
    struct execmod_maps_ctx *ctx = (struct execmod_maps_ctx *)ctx_ptr;
    if (e->hi <= ctx->start) return 1;
    if (e->lo >= ctx->end) return 0;
    if (e->lo > ctx->covered) return -1; /* unmapped gap inside [start, end) */
    if (!e->is_private) return -1;       /* NEVER rewrite MAP_SHARED ('s') mappings */

    const char *p = e->pathname;
    if (c_strcmp(p, "[heap]") == 0 ||
        c_strcmp(p, "[stack]") == 0 ||
        c_strncmp(p, "[stack:", 7) == 0 ||
        c_strcmp(p, "[uprobes]") == 0 ||
        c_strncmp(p, "anon_inode:", 11) == 0 ||
        (p[0] == '[' && p[1] == 'v')) {
        return -1;
    }

    uintptr_t clo = (e->lo > ctx->start) ? e->lo : ctx->start;
    uintptr_t chi = (e->hi < ctx->end) ? e->hi : ctx->end;
    if (ctx->nvmas >= ctx->max_vmas) return -1;

    uintptr_t copy_end = chi;
    int need_probe = 0;
    if (e->inode != 0) {
        if (p[0] == '/') ctx->has_file_vma = 1;
        if (!e->truncated && p[0] == '/' && !ends_with(p, " (deleted)")) {
            struct stat st;
            if (sc4(__NR_newfstatat, AT_FDCWD, (long)p, (long)&st, 0) == 0 &&
                S_ISREG(st.st_mode) && st.st_ino == e->inode) {
                uint64_t mask = (uint64_t)(g_page_size - 1UL);
                uint64_t valid_off = 0;
                if (st.st_size > 0) {
                    uint64_t sz = (uint64_t)st.st_size;
                    valid_off = (sz > ~(uint64_t)0 - mask) ? ~(uint64_t)0 : ((sz + mask) & ~mask);
                }
                uint64_t delta = (uint64_t)(clo - e->lo);
                if (e->file_off > ~(uint64_t)0 - delta) {
                    copy_end = clo;
                } else {
                    uint64_t voff = e->file_off + delta;
                    if (voff >= valid_off) {
                        copy_end = clo;
                    } else if (valid_off - voff < (uint64_t)(chi - clo)) {
                        copy_end = clo + (uintptr_t)(valid_off - voff);
                    }
                }
            } else {
                need_probe = 1;
            }
        } else {
            need_probe = 1;
        }
    }

    if ((e->prot & PROT_READ) == 0) ctx->all_readable = 0;
    ctx->vmas[ctx->nvmas].lo = clo;
    ctx->vmas[ctx->nvmas].hi = chi;
    ctx->vmas[ctx->nvmas].copy_end = copy_end;
    ctx->vmas[ctx->nvmas].prot = e->prot;
    ctx->vmas[ctx->nvmas].need_probe = need_probe;
    ctx->nvmas++;

    if (chi > ctx->covered) ctx->covered = chi;
    return (ctx->covered == ctx->end) ? 0 : 1;
}

static int probe_page_readable(int pfd[2], uintptr_t va) {
    for (;;) {
        long w = sc3(__NR_write, pfd[1], (long)va, 1);
        if (w == 1) return 1;
        if (w == -EINTR) continue;
        if (w == -EAGAIN) {
            char drain[64];
            (void)sc3(__NR_read, pfd[0], (long)drain, sizeof(drain));
            continue;
        }
        return 0; /* -EFAULT on past-EOF page (zero SIGBUS) */
    }
}

static int probe_vma_copy_end(int pfd[2], uintptr_t lo, uintptr_t hi, uintptr_t *out_end) {
    if (lo >= hi) { *out_end = lo; return 1; }
    if (pfd[0] < 0) {
        if (sc2(__NR_pipe2, (long)pfd, O_NONBLOCK | O_CLOEXEC) < 0) return 0;
    }
    if (probe_page_readable(pfd, hi - g_page_size)) {
        *out_end = hi;
        return 1;
    }
    size_t pages = (hi - lo) / g_page_size;
    size_t l = 0, r = pages - 1;
    while (l < r) {
        size_t m = l + (r - l) / 2;
        if (probe_page_readable(pfd, lo + m * g_page_size)) l = m + 1;
        else r = m;
    }
    *out_end = lo + l * g_page_size;
    return 1;
}

static void restore_execmod_prots(const struct mp_vma *vmas, int limit) {
    for (int j = 0; j < limit; j++) {
        if ((vmas[j].prot & PROT_READ) == 0) {
            (void)sc3(__NR_mprotect, (long)vmas[j].lo, (long)(vmas[j].hi - vmas[j].lo),
                      vmas[j].prot);
        }
    }
}

/* Android untrusted_app SELinux silently denies file { execmod } (-EACCES) when CoW-dirtied
 * MAP_PRIVATE file mappings (e.g. Wine PE .text after base relocation or tail zeroing) are
 * promoted to PROT_EXEC. Promote private file-backed ranges atomically via spinlock + mremap. */
static long __attribute__((noinline)) handle_mprotect_exec(uintptr_t addr, size_t len, long prot,
                                                           char *rbuf, char *vbuf,
                                                           struct scratch_slot *sc) {
    uintptr_t mask = g_page_size - 1UL;
#if LKERNEL_ENABLE_TEST_HOOKS
    if (__builtin_expect(!g_test_force_execmod, 1)) {
        long r = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r != -EACCES || len == 0 || (prot & PROT_EXEC) == 0) return r;
    } else {
        if (len == 0 || (prot & PROT_EXEC) == 0 || (addr & mask) != 0) {
            return sc3(__NR_mprotect, (long)addr, (long)len, prot);
        }
    }
#else
    {
        long r = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r != -EACCES || len == 0 || (prot & PROT_EXEC) == 0) return r;
    }
#endif

    /* Reject PROT_GROWSDOWN / PROT_GROWSUP, unaligned addr, overflow, oversized cap, or host ranges */
    if ((prot & (0x01000000L | 0x02000000L)) != 0) return -EACCES;
    if ((addr & mask) != 0) return -EACCES;
    if (len > (~(size_t)0 - mask)) return -EACCES;
    size_t plen = (len + mask) & ~mask;
    if (plen == 0 || plen > (256UL * 1024UL * 1024UL)) return -EACCES;
    if (addr > ~(uintptr_t)0 - plen) return -EACCES;
    uintptr_t start = addr;
    uintptr_t end = start + plen;

    if (overlaps_host_protected(start, end, 1)) return -EACCES;

    uint32_t mpid = (uint32_t)sc0(__NR_getpid);
    uint32_t mtid = (uint32_t)sc0(__NR_gettid);
    uint64_t mself = ((uint64_t)mpid << 32) | (mtid ? mtid : 1U);
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_mprotect_lock, __ATOMIC_ACQUIRE);
        if (cur == 0 || (uint32_t)(cur >> 32) != mpid) {
            if (__atomic_compare_exchange_n(&g_mprotect_lock, &cur, mself, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) break;
        }
        cpu_relax();
    }

    long ret = -EACCES;
    int pfd[2] = { -1, -1 };

#if LKERNEL_ENABLE_TEST_HOOKS
    if (!g_test_force_execmod)
#endif
    {
        /* A sibling thread may have already promoted [start, end) to anonymous memory while we waited. */
        long r2 = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r2 != -EACCES) {
            ret = r2;
            goto unlock;
        }
    }

    uintptr_t vbase = ((uintptr_t)vbuf + 7UL) & ~7UL;
    struct mp_vma *vmas = (struct mp_vma *)vbase;
    int max_vmas = (int)((PATH_MAX_LEN - (vbase - (uintptr_t)vbuf)) / sizeof(struct mp_vma));

    struct execmod_maps_ctx ectx;
    ectx.start = start;
    ectx.end = end;
    ectx.covered = start;
    ectx.all_readable = 1;
    ectx.has_file_vma = 0;
    ectx.vmas = vmas;
    ectx.nvmas = 0;
    ectx.max_vmas = max_vmas;

    char fallback_line[512];
    char *line = sc ? sc->vpath : fallback_line;
    size_t line_cap = sc ? PATH_MAX_LEN : sizeof(fallback_line);
    int mrc = lk_maps_iter(rbuf, PATH_MAX_LEN, line, line_cap, execmod_maps_cb, &ectx);
    if (mrc < 0 || ectx.covered != end) goto unlock;

    if (!ectx.has_file_vma) {
#if LKERNEL_ENABLE_TEST_HOOKS
        ret = g_test_force_execmod ? sc3(__NR_mprotect, (long)addr, (long)len, prot) : -EACCES;
#else
        ret = -EACCES;
#endif
        goto unlock;
    }

    /* Surround tmp with two PROT_NONE guard pages so the kernel's vma_merge() cannot coalesce
     * tmp into an adjacent rw-p pthread stack or [heap] VMA. Otherwise selinux_file_mprotect()
     * evaluates vma_is_stack_for_current(vma) before splitting the VMA and rejects
     * mprotect(tmp, PROT_EXEC) with -EACCES (PROCESS__EXECSTACK) on worker threads. */
    size_t alloc_len = plen + 2UL * g_page_size;
    long tmp_raw = sc6(__NR_mmap, 0, (long)alloc_len, PROT_NONE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tmp_raw < 0 && tmp_raw > -4096) goto unlock;
    uintptr_t tmp = (uintptr_t)tmp_raw + g_page_size;
    long mrw = sc3(__NR_mprotect, (long)tmp, (long)plen, PROT_READ | PROT_WRITE);
    if (mrw < 0) {
        (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
        goto unlock;
    }

    int made_limit = 0;
    if (!ectx.all_readable) {
        for (int i = 0; i < ectx.nvmas; i++) {
            if ((vmas[i].prot & PROT_READ) == 0) {
                long mr = sc3(__NR_mprotect, (long)vmas[i].lo, (long)(vmas[i].hi - vmas[i].lo),
                              PROT_READ | (vmas[i].prot & PROT_WRITE));
                if (mr < 0) {
                    restore_execmod_prots(vmas, made_limit);
                    (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
                    goto unlock;
                }
            }
            made_limit = i + 1;
        }
    }

    for (int i = 0; i < ectx.nvmas; i++) {
        uintptr_t cend = vmas[i].copy_end;
        if (vmas[i].need_probe) {
            if (!probe_vma_copy_end(pfd, vmas[i].lo, vmas[i].hi, &cend)) {
                restore_execmod_prots(vmas, made_limit);
                (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
                goto unlock;
            }
        }
        if (cend > vmas[i].lo) {
            copy_pages((void *)(tmp + (vmas[i].lo - start)),
                       (const void *)vmas[i].lo, cend - vmas[i].lo);
        }
    }
    if (pfd[0] >= 0) {
        (void)sc1(__NR_close, pfd[0]);
        (void)sc1(__NR_close, pfd[1]);
        pfd[0] = pfd[1] = -1;
    }

    if (prot & PROT_READ) {
        /* Apply final prot to tmp BEFORE mremap so SELinux execmem failure aborts without touching [start, end). */
        flush_icache(tmp, tmp + plen);
        long mp = sc3(__NR_mprotect, (long)tmp, (long)plen, prot);
        if (mp < 0) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            ret = mp;
            goto unlock;
        }
        long mm = sc5(__NR_mremap, (long)tmp, (long)plen, (long)plen,
                      MREMAP_MAYMOVE | MREMAP_FIXED, (long)start);
        if (mm < 0 && mm > -4096) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            goto unlock;
        }
        /* Unmap ONLY the two guard pages; [tmp, tmp + plen) was atomically relocated to start. */
        (void)sc2(__NR_munmap, tmp_raw, (long)g_page_size);
        (void)sc2(__NR_munmap, (long)(tmp + plen), (long)g_page_size);
        flush_icache(start, end);
        ret = 0;
    } else {
        /* Execute-only (!(prot & PROT_READ)): move populated RW tmp onto start, flush icache while readable, then mprotect. */
        long mm = sc5(__NR_mremap, (long)tmp, (long)plen, (long)plen,
                      MREMAP_MAYMOVE | MREMAP_FIXED, (long)start);
        if (mm < 0 && mm > -4096) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            goto unlock;
        }
        (void)sc2(__NR_munmap, tmp_raw, (long)g_page_size);
        (void)sc2(__NR_munmap, (long)(tmp + plen), (long)g_page_size);
        flush_icache(start, end);
        ret = sc3(__NR_mprotect, (long)start, (long)plen, prot);
    }

unlock:
    if (pfd[0] >= 0) {
        (void)sc1(__NR_close, pfd[0]);
        (void)sc1(__NR_close, pfd[1]);
    }
    __atomic_store_n(&g_mprotect_lock, 0ULL, __ATOMIC_RELEASE);
    return ret;
}
