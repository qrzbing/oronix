/* Included by janux/janux.c (Unity Build) right after src/jx_mount.c.
 * Userspace virtual OverlayFS engine (multi-lower, RW/RO, collision-free workdir whiteouts,
 * lazy zero-copy reads, copy-up on write, and merged getdents64 with zero lseek trap).
 * Gated by JANUX_ENABLE_DYN_MOUNT; compiles to zero-cost inline stubs when disabled.
 *
 * Zero-cost gating: when g_dmnt_ovl_active == 0 (static mode and non-overlay bwrap),
 * all path, open, mutation, and getdents64 handlers bypass this module via a single atomic load.
 */

#if JANUX_ENABLE_DYN_MOUNT

#define DMNT_MAX_OVERLAYS   32
#define DMNT_OVL_MAX_LOWERS 16
#define OVL_DIR_SLOTS       64

struct ovl_slot {
    uint32_t seq;
    uint32_t gen;
    uint8_t  in_use;
    uint8_t  has_upper;
    uint8_t  nlowers;
    uint8_t  _pad;
    uint16_t upper_len;
    uint16_t work_len;
    uint16_t lower_len[DMNT_OVL_MAX_LOWERS];
    char     upper[PATH_MAX_LEN];
    char     work[PATH_MAX_LEN];
    char     lowers[DMNT_OVL_MAX_LOWERS][PATH_MAX_LEN];
};

struct ovl_loc {
    int16_t  ovl_id;
    uint32_t ovl_gen;
    uint32_t mnt_flags;
    size_t   mnt_len;
    size_t   rel_off;
    size_t   rel_len;
};

struct ovl_dir_slot {
    uint8_t   in_use;
    int       fd;
    uint64_t  st_dev;
    uint64_t  st_ino;
    int16_t   ovl_id;
    uint32_t  ovl_gen;
    uint16_t  rel_len;
    char      rel[PATH_MAX_LEN];
    uint8_t  *buf;
    size_t    buf_cap;
    size_t    buf_len;
    size_t    cursor;
    uint64_t  last_use;
};

/* All tables live in .bss (0 bytes on disk; demand-paged only when an overlay is mounted). */
static struct ovl_slot     g_ovl_table[DMNT_MAX_OVERLAYS];
static struct ovl_slot     g_ovl_stage; /* guarded by dmnt_write_lock() */
static uint32_t            g_ovl_gen_seq;
static uint32_t            g_ovl_copyup_seq;
static volatile uint64_t   g_ovl_lock;
static volatile uint64_t   g_ovl_dir_lock;
static struct ovl_dir_slot g_ovl_dirs[OVL_DIR_SLOTS];
static uint64_t            g_ovl_dir_tick;
static int                 g_ovl_dir_used;

/* --- Fork-safe PID-tagged spinlocks --- */

static void ovl_lock_acquire(volatile uint64_t *lk) {
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    uint32_t tid = (uint32_t)sc0(__NR_gettid);
    uint64_t me = ((uint64_t)pid << 32) | (uint64_t)tid;
    for (;;) {
        uint64_t cur = __atomic_load_n(lk, __ATOMIC_ACQUIRE);
        if (cur == 0ULL) {
            if (__atomic_compare_exchange_n(lk, &cur, me, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return;
            }
        } else if ((uint32_t)(cur >> 32) != pid) {
            if (__atomic_compare_exchange_n(lk, &cur, me, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return;
            }
        }
        cpu_relax();
    }
}

static inline void ovl_lock_release(volatile uint64_t *lk) {
    __atomic_store_n(lk, 0ULL, __ATOMIC_RELEASE);
}

static int ovl_holds_lock(uint64_t self_id) {
    /* Always check lock owners even if another thread concurrently unmounted the last overlay. */
    return __atomic_load_n(&g_ovl_lock, __ATOMIC_ACQUIRE) == self_id ||
           __atomic_load_n(&g_ovl_dir_lock, __ATOMIC_ACQUIRE) == self_id;
}

static void ovl_on_fork_child(void) {
    __atomic_store_n(&g_ovl_lock, 0ULL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ovl_dir_lock, 0ULL, __ATOMIC_RELEASE);
}

/* Acquire a secondary scratch slot from g_scratch_pool so overlay ops keep stack < 512B. */
static int ovl_scratch_acquire(void) {
    for (int tries = 0; tries < 64; tries++) {
        int idx = scratch_acquire();
        if (idx >= 0) return idx;
        (void)sc0(__NR_sched_yield);
    }
    return -1;
}

/* --- Overlay slot metadata, GC, and prefix matching --- */

static uint32_t ovl_slot_gen(int16_t ovl_id) {
    if (ovl_id < 0 || ovl_id >= DMNT_MAX_OVERLAYS) return 0U;
    return __atomic_load_n(&g_ovl_table[ovl_id].gen, __ATOMIC_ACQUIRE);
}

static int ovl_has_upper(int16_t ovl_id) {
    if (ovl_id < 0 || ovl_id >= DMNT_MAX_OVERLAYS) return 0;
    const struct ovl_slot *s = &g_ovl_table[ovl_id];
    return s->in_use && s->has_upper;
}

/* Called under dmnt_write_lock() inside dmnt_seq_begin()/dmnt_seq_end(). */
static void ovl_gc_locked(void) {
    uint32_t used_mask = 0U;
    if ((g_dmnt.root_flags & DMNT_OVERLAY) &&
        g_dmnt.root_ovl_id >= 0 && g_dmnt.root_ovl_id < DMNT_MAX_OVERLAYS) {
        used_mask |= (1U << (unsigned)g_dmnt.root_ovl_id);
    }
    for (int i = 0; i < g_dmnt.count; i++) {
        const struct dmnt_entry *m = &g_dmnt.mounts[i];
        if ((m->flags & DMNT_OVERLAY) &&
            m->ovl_id >= 0 && m->ovl_id < DMNT_MAX_OVERLAYS) {
            used_mask |= (1U << (unsigned)m->ovl_id);
        }
    }
    for (int id = 0; id < DMNT_MAX_OVERLAYS; id++) {
        if (g_ovl_table[id].in_use && !(used_mask & (1U << (unsigned)id))) {
            struct ovl_slot *s = &g_ovl_table[id];
            uint32_t seq = __atomic_load_n(&s->seq, __ATOMIC_RELAXED);
            __atomic_store_n(&s->seq, seq + 1U, __ATOMIC_RELEASE);
            s->in_use = 0;
            s->gen = 0;
            s->has_upper = 0;
            s->nlowers = 0;
            __atomic_store_n(&s->seq, seq + 2U, __ATOMIC_RELEASE);
        }
    }
    __atomic_store_n(&g_dmnt_ovl_active, used_mask != 0U ? 1 : 0, __ATOMIC_RELEASE);
}

/* Called under g_dmnt.seq read critical section in dmnt_strip_prefix(). */
static int ovl_strip_prefix_match(int16_t ovl_id, const char *host, size_t *hlen_out) {
    if (ovl_id < 0 || ovl_id >= DMNT_MAX_OVERLAYS) return 0;
    const struct ovl_slot *s = &g_ovl_table[ovl_id];
    if (!s->in_use) return 0;
    size_t best = 0;
    if (s->has_upper && (size_t)s->upper_len > best &&
        path_prefix_match(host, s->upper, (size_t)s->upper_len)) {
        best = (size_t)s->upper_len;
    }
    for (uint8_t k = 0; k < s->nlowers; k++) {
        size_t ll = (size_t)s->lower_len[k];
        if (ll > best && path_prefix_match(host, s->lowers[k], ll)) {
            best = ll;
        }
    }
    if (best > 0) {
        *hlen_out = best;
        return 1;
    }
    return 0;
}

/* Lock-free snapshot of an overlay mount's metadata for a normalized vpath. */
static int ovl_find_mount(const char *vpath, size_t vlen, struct ovl_loc *loc) {
    if (!__builtin_expect(dyn_mnt_has_overlay(), 0)) return 0;
    if (!vpath || vlen == 0) return 0;
    for (;;) {
        uint32_t s1 = dmnt_read_begin();
        int bi = dmnt_find_best_internal(vpath, vlen);
        int found = 0;
        struct ovl_loc tmp;
        memset(&tmp, 0, sizeof(tmp));
        tmp.ovl_id = -1;

        if (bi >= 0) {
            const struct dmnt_entry *m = &g_dmnt.mounts[bi];
            if ((m->flags & DMNT_OVERLAY) && m->ovl_id >= 0 && m->ovl_id < DMNT_MAX_OVERLAYS) {
                size_t glen = (size_t)m->guest_len;
                tmp.ovl_id = m->ovl_id;
                tmp.ovl_gen = g_ovl_table[m->ovl_id].gen;
                tmp.mnt_flags = m->flags;
                tmp.mnt_len = glen;
                if (glen == 1 && g_dmnt.arena[m->guest_off] == '/') {
                    tmp.rel_off = (vpath[0] == '/') ? 1 : 0;
                } else {
                    tmp.rel_off = (vlen > glen && vpath[glen] == '/') ? (glen + 1) : vlen;
                }
                tmp.rel_len = vlen - tmp.rel_off;
                found = (tmp.ovl_gen != 0U);
            }
        } else if ((g_dmnt.root_flags & DMNT_OVERLAY) &&
                   g_dmnt.root_ovl_id >= 0 && g_dmnt.root_ovl_id < DMNT_MAX_OVERLAYS) {
            tmp.ovl_id = g_dmnt.root_ovl_id;
            tmp.ovl_gen = g_ovl_table[tmp.ovl_id].gen;
            tmp.mnt_flags = g_dmnt.root_flags;
            tmp.mnt_len = 1;
            tmp.rel_off = (vpath[0] == '/') ? 1 : 0;
            tmp.rel_len = vlen - tmp.rel_off;
            found = (tmp.ovl_gen != 0U);
        }

        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (s1 == __atomic_load_n(&g_dmnt.seq, __ATOMIC_RELAXED)) {
            if (found && loc) *loc = tmp;
            return found;
        }
    }
}

static int ovl_slot_meta(int16_t ovl_id, uint32_t ovl_gen, int *has_upper_out, int *nlowers_out) {
    if (ovl_id < 0 || ovl_id >= DMNT_MAX_OVERLAYS || ovl_gen == 0U) return -ESTALE;
    const struct ovl_slot *s = &g_ovl_table[ovl_id];
    for (int tries = 0; tries < 8; tries++) {
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) { cpu_relax(); continue; }
        int ok = (s->in_use && s->gen == ovl_gen);
        int hu = s->has_upper;
        int nl = s->nlowers;
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (v1 == __atomic_load_n(&s->seq, __ATOMIC_RELAXED)) {
            if (!ok) return -ESTALE;
            if (has_upper_out) *has_upper_out = hu;
            if (nlowers_out) *nlowers_out = nl;
            return 0;
        }
    }
    return -ESTALE;
}

/* Join layer root (0=upper, -1=work, 1..N=lowers[layer-1]) with optional rel into out.
 * Returns length written (>= 0), or -ENOENT / -ESTALE / -ENAMETOOLONG. */
static int ovl_join_layer(int16_t ovl_id, uint32_t ovl_gen, int layer,
                          const char *rel, size_t rel_len, char *out, size_t out_sz) {
    if (ovl_id < 0 || ovl_id >= DMNT_MAX_OVERLAYS || ovl_gen == 0U) return -ESTALE;
    const struct ovl_slot *s = &g_ovl_table[ovl_id];
    for (int tries = 0; tries < 8; tries++) {
        uint32_t v1 = __atomic_load_n(&s->seq, __ATOMIC_ACQUIRE);
        if (v1 & 1U) { cpu_relax(); continue; }
        int rc = 0;
        if (!s->in_use || s->gen != ovl_gen) {
            rc = -ESTALE;
        } else {
            const char *base = NULL;
            size_t blen = 0;
            if (layer == 0) {
                if (!s->has_upper) rc = -ENOENT;
                else { base = s->upper; blen = (size_t)s->upper_len; }
            } else if (layer == -1) {
                if (!s->has_upper) rc = -ENOENT;
                else { base = s->work; blen = (size_t)s->work_len; }
            } else if (layer >= 1 && layer - 1 < (int)s->nlowers) {
                base = s->lowers[layer - 1];
                blen = (size_t)s->lower_len[layer - 1];
            } else {
                rc = -ENOENT;
            }
            if (rc == 0) {
                if (rel_len == 0) {
                    if (blen + 1 > out_sz) rc = -ENAMETOOLONG;
                    else { memcpy(out, base, blen); out[blen] = '\0'; rc = (int)blen; }
                } else if (blen == 1 && base[0] == '/') {
                    if (1 + rel_len + 1 > out_sz) rc = -ENAMETOOLONG;
                    else { out[0] = '/'; memcpy(out + 1, rel, rel_len); out[1 + rel_len] = '\0'; rc = (int)(1 + rel_len); }
                } else {
                    if (blen + 1 + rel_len + 1 > out_sz) rc = -ENAMETOOLONG;
                    else {
                        memcpy(out, base, blen);
                        out[blen] = '/';
                        memcpy(out + blen + 1, rel, rel_len);
                        out[blen + 1 + rel_len] = '\0';
                        rc = (int)(blen + 1 + rel_len);
                    }
                }
            }
        }
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (v1 == __atomic_load_n(&s->seq, __ATOMIC_RELAXED)) return rc;
    }
    return -ESTALE;
}

/* --- Collision-free whiteout & opaque storage (<workdir>/.jx_wh/d_.../w_..., o_...) --- */

static int ovl_fmt_wh(int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
                      char kind, char *out, size_t out_sz) {
    int blen = ovl_join_layer(ovl_id, ovl_gen, -1, ".jx_wh", 6, out, out_sz);
    if (blen < 0) return blen;
    size_t pos = (size_t)blen;
    if (rel_len == 0) {
        if (kind == 'd') return (int)pos;
        if (kind == 'o') {
            if (pos + 4 > out_sz) return -ENAMETOOLONG;
            memcpy(out + pos, "/o_", 4);
            return (int)(pos + 3);
        }
        return -EINVAL;
    }
    size_t off = 0;
    while (off < rel_len) {
        size_t cs = off;
        while (off < rel_len && rel[off] != '/') off++;
        size_t cl = off - cs;
        int is_last = (off >= rel_len);
        if (!is_last) off++; /* skip '/' */
        if (cl == 0 || cl > 253) return -ENAMETOOLONG;
        if (pos + 3 + cl + 1 > out_sz) return -ENAMETOOLONG;
        out[pos++] = '/';
        out[pos++] = is_last ? kind : 'd';
        out[pos++] = '_';
        memcpy(out + pos, rel + cs, cl);
        pos += cl;
    }
    out[pos] = '\0';
    return (int)pos;
}

static int ovl_ensure_wh_parents(int16_t ovl_id, uint32_t ovl_gen,
                                 const char *rel, size_t rel_len, char *buf, size_t buf_sz) {
    int blen = ovl_join_layer(ovl_id, ovl_gen, -1, ".jx_wh", 6, buf, buf_sz);
    if (blen < 0) return blen;
    long mr = sc3(__NR_mkdirat, AT_FDCWD, (long)buf, 0700);
    if (mr < 0 && mr != -EEXIST) return (int)mr;

    size_t pos = (size_t)blen;
    size_t off = 0;
    while (off < rel_len) {
        size_t cs = off;
        while (off < rel_len && rel[off] != '/') off++;
        size_t cl = off - cs;
        if (off >= rel_len) break; /* leaf component: stop before it */
        off++; /* skip '/' */
        if (cl == 0 || cl > 253) return -ENAMETOOLONG;
        if (pos + 3 + cl + 1 > buf_sz) return -ENAMETOOLONG;
        buf[pos++] = '/';
        buf[pos++] = 'd';
        buf[pos++] = '_';
        memcpy(buf + pos, rel + cs, cl);
        pos += cl;
        buf[pos] = '\0';
        mr = sc3(__NR_mkdirat, AT_FDCWD, (long)buf, 0700);
        if (mr < 0 && mr != -EEXIST) return (int)mr;
    }
    return 0;
}

static int ovl_wh_exists_path(const char *path) {
    struct stat st;
    return sc4(__NR_newfstatat, AT_FDCWD, (long)path, (long)&st, AT_SYMLINK_NOFOLLOW) == 0;
}

static int ovl_set_wh_marker(int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
                             char kind, char *buf, size_t buf_sz) {
    int rc = ovl_ensure_wh_parents(ovl_id, ovl_gen, rel, rel_len, buf, buf_sz);
    if (rc < 0) return rc;
    int fl = ovl_fmt_wh(ovl_id, ovl_gen, rel, rel_len, kind, buf, buf_sz);
    if (fl < 0) return fl;
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)buf,
                      O_WRONLY | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return fd;
    (void)sc1(__NR_close, fd);
    return 0;
}

static void ovl_clear_wh_marker(int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
                                char kind, char *buf, size_t buf_sz) {
    if (ovl_fmt_wh(ovl_id, ovl_gen, rel, rel_len, kind, buf, buf_sz) >= 0) {
        (void)sc3(__NR_unlinkat, AT_FDCWD, (long)buf, 0);
    }
}

static void ovl_rm_wh_subtree(int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
                              char *buf, size_t buf_sz) {
    if (rel_len == 0) return;
    if (ovl_fmt_wh(ovl_id, ovl_gen, rel, rel_len, 'd', buf, buf_sz) >= 0) {
        dmnt_rm_rf_at(AT_FDCWD, buf, 0);
    }
}

/* Check if lower layers are hidden for `rel`:
 *  - check_leaf_wh: treat whiteout on `rel` itself as blocking;
 *  - check_self_opaque: treat opaque marker on `rel` itself as blocking.
 * Always checks root opaque `o_` and strict-ancestor `w_`, `o_`, and upper non-dir shadowing.
 * Returns 1 if blocked, 0 if lower is visible, <0 on error. */
static int __attribute__((noinline)) ovl_lower_blocked_at(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    int check_leaf_wh, int check_self_opaque, char *wbuf, char *ubuf) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(ovl_id, ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;
    if (!has_upper) return 0;

    int wpos_i = ovl_join_layer(ovl_id, ovl_gen, -1, ".jx_wh", 6, wbuf, PATH_MAX_LEN);
    if (wpos_i < 0) return wpos_i;
    size_t wpos = (size_t)wpos_i;
    int wh_alive = ovl_wh_exists_path(wbuf);

    if (wh_alive && (rel_len > 0 || check_self_opaque)) {
        if (wpos + 4 <= PATH_MAX_LEN) {
            memcpy(wbuf + wpos, "/o_", 4);
            if (ovl_wh_exists_path(wbuf)) return 1;
            wbuf[wpos] = '\0';
        }
    }
    if (rel_len == 0) return 0;

    int upos_i = ovl_join_layer(ovl_id, ovl_gen, 0, "", 0, ubuf, PATH_MAX_LEN);
    if (upos_i < 0) return upos_i;
    size_t upos = (size_t)upos_i;
    int up_alive = 1;

    size_t off = 0;
    while (off < rel_len) {
        size_t cs = off;
        while (off < rel_len && rel[off] != '/') off++;
        size_t cl = off - cs;
        int is_last = (off >= rel_len);
        if (!is_last) off++;

        if (wh_alive) {
            if (cl == 0 || cl > 253 || wpos + 3 + cl + 1 > PATH_MAX_LEN) {
                wh_alive = 0;
            } else {
                if (!is_last || check_leaf_wh) {
                    wbuf[wpos] = '/'; wbuf[wpos + 1] = 'w'; wbuf[wpos + 2] = '_';
                    memcpy(wbuf + wpos + 3, rel + cs, cl);
                    wbuf[wpos + 3 + cl] = '\0';
                    if (ovl_wh_exists_path(wbuf)) return 1;
                }
                if (!is_last || check_self_opaque) {
                    wbuf[wpos] = '/'; wbuf[wpos + 1] = 'o'; wbuf[wpos + 2] = '_';
                    memcpy(wbuf + wpos + 3, rel + cs, cl);
                    wbuf[wpos + 3 + cl] = '\0';
                    if (ovl_wh_exists_path(wbuf)) return 1;
                }
                if (!is_last) {
                    wbuf[wpos] = '/'; wbuf[wpos + 1] = 'd'; wbuf[wpos + 2] = '_';
                    memcpy(wbuf + wpos + 3, rel + cs, cl);
                    wpos += 3 + cl;
                    wbuf[wpos] = '\0';
                    if (!ovl_wh_exists_path(wbuf)) wh_alive = 0;
                }
            }
        }

        if (!is_last && up_alive) {
            int need_slash = !(upos == 1 && ubuf[0] == '/');
            if (upos + (size_t)need_slash + cl + 1 > PATH_MAX_LEN) {
                up_alive = 0;
            } else {
                if (need_slash) ubuf[upos++] = '/';
                memcpy(ubuf + upos, rel + cs, cl);
                upos += cl;
                ubuf[upos] = '\0';
                struct stat st;
                long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)ubuf, (long)&st, AT_SYMLINK_NOFOLLOW);
                if (sr == 0) {
                    if (!S_ISDIR(st.st_mode)) return 1;
                } else {
                    up_alive = 0;
                }
            }
        }

        if (!wh_alive && (!up_alive || is_last)) break;
    }
    return 0;
}

/* --- Symlink-jail-safe layer traversal helpers --- */

/* Stat `rel` inside `layer` (0=upper, 1..N=lower[layer-1]) without following symlinks at ANY
 * intermediate component (preventing host jail escape via symlinks in shadowed lower layers).
 * Returns:
 *   1 if leaf exists (writes lstat to *st_out if non-NULL, full host path to path_buf)
 *   0 if missing (-ENOENT) at leaf or an intermediate component
 *  -ENOTDIR if an intermediate component is a non-dir or symlink (sets *bad_depth_out to
 *           1-based component depth and *bad_is_lnk_out to 1 if symlink)
 *  other <0 on hard error.
 * Always updates *dir_depth_out to the count of leading ancestor components proven to be S_ISDIR. */
static int __attribute__((noinline)) ovl_layer_stat_rel(
    int16_t ovl_id, uint32_t ovl_gen, int layer,
    const char *rel, size_t rel_len,
    char *path_buf, size_t path_buf_sz,
    struct stat *st_out, int *dir_depth_out, int *bad_depth_out, int *bad_is_lnk_out) {
    if (dir_depth_out) *dir_depth_out = 0;
    if (bad_depth_out) *bad_depth_out = 0;
    if (bad_is_lnk_out) *bad_is_lnk_out = 0;

    int has_slash = 0;
    for (size_t i = 0; i < rel_len; i++) {
        if (rel[i] == '/') { has_slash = 1; break; }
    }
    if (!has_slash) {
        int plen = ovl_join_layer(ovl_id, ovl_gen, layer, rel, rel_len, path_buf, path_buf_sz);
        if (plen < 0) return plen;
        struct stat st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)path_buf, (long)&st, AT_SYMLINK_NOFOLLOW);
        if (sr == 0) {
            if (st_out) *st_out = st;
            return 1;
        }
        return (sr == -ENOENT) ? 0 : (int)sr;
    }

    int blen = ovl_join_layer(ovl_id, ovl_gen, layer, "", 0, path_buf, path_buf_sz);
    if (blen < 0) return blen;
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)path_buf, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return (dfd == -ENOENT) ? 0 : dfd;

    char comp[256];
    size_t off = 0;
    int depth = 0;
    while (off < rel_len) {
        size_t cs = off;
        while (off < rel_len && rel[off] != '/') off++;
        size_t cl = off - cs;
        int is_last = (off >= rel_len);
        if (!is_last) off++;
        if (cl == 0 || cl >= sizeof(comp)) {
            (void)sc1(__NR_close, dfd);
            return -ENAMETOOLONG;
        }
        memcpy(comp, rel + cs, cl);
        comp[cl] = '\0';

        if (!is_last) {
            depth++;
            int nfd = (int)sc4(__NR_openat, dfd, (long)comp,
                               O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
            if (nfd >= 0) {
                (void)sc1(__NR_close, dfd);
                dfd = nfd;
                if (dir_depth_out) *dir_depth_out = depth;
                continue;
            }
            if (nfd == -ENOTDIR || nfd == -ELOOP) {
                int is_lnk = (nfd == -ELOOP);
                struct stat ast;
                if (sc4(__NR_newfstatat, dfd, (long)comp, (long)&ast, AT_SYMLINK_NOFOLLOW) == 0 &&
                    S_ISLNK(ast.st_mode)) {
                    is_lnk = 1;
                }
                (void)sc1(__NR_close, dfd);
                if (bad_depth_out) *bad_depth_out = depth;
                if (bad_is_lnk_out) *bad_is_lnk_out = is_lnk;
                return -ENOTDIR;
            }
            (void)sc1(__NR_close, dfd);
            return (nfd == -ENOENT) ? 0 : nfd;
        } else {
            struct stat st;
            long sr = sc4(__NR_newfstatat, dfd, (long)comp, (long)&st, AT_SYMLINK_NOFOLLOW);
            (void)sc1(__NR_close, dfd);
            if (sr == 0) {
                int plen = ovl_join_layer(ovl_id, ovl_gen, layer, rel, rel_len, path_buf, path_buf_sz);
                if (plen < 0) return plen;
                if (st_out) *st_out = st;
                return 1;
            }
            return (sr == -ENOENT) ? 0 : (int)sr;
        }
    }
    (void)sc1(__NR_close, dfd);
    return 0;
}

/* Open directory `rel` inside `layer` without following symlinks at any component. */
static int __attribute__((noinline)) ovl_layer_open_dir_rel(
    int16_t ovl_id, uint32_t ovl_gen, int layer,
    const char *rel, size_t rel_len, char *path_buf, size_t path_buf_sz) {
    if (rel_len == 0) {
        int blen = ovl_join_layer(ovl_id, ovl_gen, layer, "", 0, path_buf, path_buf_sz);
        if (blen < 0) return blen;
        int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)path_buf,
                          O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
        return (fd == -ELOOP) ? -ENOTDIR : fd;
    }
    int has_slash = 0;
    for (size_t i = 0; i < rel_len; i++) {
        if (rel[i] == '/') { has_slash = 1; break; }
    }
    if (!has_slash) {
        int plen = ovl_join_layer(ovl_id, ovl_gen, layer, rel, rel_len, path_buf, path_buf_sz);
        if (plen < 0) return plen;
        int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)path_buf,
                          O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
        return (fd == -ELOOP) ? -ENOTDIR : fd;
    }
    int blen = ovl_join_layer(ovl_id, ovl_gen, layer, "", 0, path_buf, path_buf_sz);
    if (blen < 0) return blen;
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)path_buf, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return dfd;

    char comp[256];
    size_t off = 0;
    while (off < rel_len) {
        size_t cs = off;
        while (off < rel_len && rel[off] != '/') off++;
        size_t cl = off - cs;
        int is_last = (off >= rel_len);
        if (!is_last) off++;
        if (cl == 0 || cl >= sizeof(comp)) {
            (void)sc1(__NR_close, dfd);
            return -ENAMETOOLONG;
        }
        memcpy(comp, rel + cs, cl);
        comp[cl] = '\0';
        int ofl = is_last
            ? (O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
            : (O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        int nfd = (int)sc4(__NR_openat, dfd, (long)comp, ofl, 0);
        (void)sc1(__NR_close, dfd);
        if (nfd < 0) return (nfd == -ELOOP) ? -ENOTDIR : nfd;
        dfd = nfd;
    }
    return dfd;
}

/* --- Path resolution & merged lookup --- */

/* Resolve overlay relative path to host path (used by dmnt_map_vpath). */
static int __attribute__((noinline)) ovl_resolve_path(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    char *out, size_t out_sz) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(ovl_id, ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;

    if (rel_len == 0) {
        int l = ovl_join_layer(ovl_id, ovl_gen, has_upper ? 0 : 1, "", 0, out, out_sz);
        return l < 0 ? l : 0;
    }

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    int ret = 0;
    int max_dir_depth = 0;

    if (has_upper) {
        int ddepth = 0, bdepth = 0, blink = 0;
        int sr = ovl_layer_stat_rel(ovl_id, ovl_gen, 0, rel, rel_len, os->p1, PATH_MAX_LEN,
                                    NULL, &ddepth, &bdepth, &blink);
        if (ddepth > max_dir_depth) max_dir_depth = ddepth;
        if (sr == 1) {
            size_t ulen = c_strlen(os->p1);
            if (ulen + 1 > out_sz) ret = -ENAMETOOLONG;
            else memcpy(out, os->p1, ulen + 1);
            goto out;
        }
        if (sr == -ENOTDIR) {
            ret = blink ? -ENOENT : -ENOTDIR;
            goto out;
        }
        if (sr < 0) { ret = sr; goto out; }
        int blk = ovl_lower_blocked_at(ovl_id, ovl_gen, rel, rel_len, 1, 0, os->p2, os->vpath);
        if (blk < 0) { ret = blk; goto out; }
        if (blk == 1) {
            int ulen = ovl_join_layer(ovl_id, ovl_gen, 0, rel, rel_len, out, out_sz);
            if (ulen < 0) ret = ulen;
            goto out;
        }
    }

    for (int k = 0; k < nlowers; k++) {
        int ddepth = 0, bdepth = 0, blink = 0;
        int sr = ovl_layer_stat_rel(ovl_id, ovl_gen, k + 1, rel, rel_len, os->p2, PATH_MAX_LEN,
                                    NULL, &ddepth, &bdepth, &blink);
        if (ddepth > max_dir_depth) max_dir_depth = ddepth;
        if (sr == 1) {
            size_t llen = c_strlen(os->p2);
            if (llen + 1 > out_sz) ret = -ENAMETOOLONG;
            else memcpy(out, os->p2, llen + 1);
            goto out;
        }
        if (sr == -ENOTDIR) {
            if (bdepth <= max_dir_depth) break; /* non-dir shadowed by higher dir; stop deeper lowers */
            ret = blink ? -ENOENT : -ENOTDIR;
            goto out;
        }
        if (sr < 0) { ret = sr; goto out; }
    }

    if (has_upper) {
        int ulen = ovl_join_layer(ovl_id, ovl_gen, 0, rel, rel_len, out, out_sz);
        if (ulen < 0) ret = ulen;
    } else {
        int llen = ovl_join_layer(ovl_id, ovl_gen, 1, rel, rel_len, out, out_sz);
        if (llen < 0) ret = llen;
    }

out:
    scratch_release(sidx);
    return ret;
}

/* Lookup `rel` in merged view using caller-provided scratch buffers (t1, t2, t3).
 * Sets *layer_out: 0=upper, 1..N=lower[layer-1], -1=missing/whited-out.
 * Writes winning host path to host_out (if non-NULL) and lstat info to st_out (if non-NULL). */
static int __attribute__((noinline)) ovl_lookup_merged_bufs(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    int *layer_out, struct stat *st_out, char *host_out, size_t host_sz,
    char *t1, char *t2, char *t3) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(ovl_id, ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;
    *layer_out = -1;
    int max_dir_depth = 0;

    if (has_upper) {
        struct stat st;
        int ddepth = 0, bdepth = 0, blink = 0;
        int sr = ovl_layer_stat_rel(ovl_id, ovl_gen, 0, rel, rel_len, t1, PATH_MAX_LEN,
                                    &st, &ddepth, &bdepth, &blink);
        if (ddepth > max_dir_depth) max_dir_depth = ddepth;
        if (sr == 1) {
            *layer_out = 0;
            if (st_out) *st_out = st;
            if (host_out) {
                size_t ulen = c_strlen(t1);
                if (ulen + 1 > host_sz) return -ENAMETOOLONG;
                memcpy(host_out, t1, ulen + 1);
            }
            return 0;
        }
        if (sr == -ENOTDIR) return blink ? 0 : -ENOTDIR;
        if (sr < 0) return sr;
        int blk = ovl_lower_blocked_at(ovl_id, ovl_gen, rel, rel_len, 1, 0, t2, t3);
        if (blk < 0) return blk;
        if (blk == 1) return 0;
    }

    for (int k = 0; k < nlowers; k++) {
        struct stat st;
        int ddepth = 0, bdepth = 0, blink = 0;
        int sr = ovl_layer_stat_rel(ovl_id, ovl_gen, k + 1, rel, rel_len, t2, PATH_MAX_LEN,
                                    &st, &ddepth, &bdepth, &blink);
        if (ddepth > max_dir_depth) max_dir_depth = ddepth;
        if (sr == 1) {
            *layer_out = k + 1;
            if (st_out) *st_out = st;
            if (host_out) {
                size_t llen = c_strlen(t2);
                if (llen + 1 > host_sz) return -ENAMETOOLONG;
                memcpy(host_out, t2, llen + 1);
            }
            return 0;
        }
        if (sr == -ENOTDIR) {
            if (bdepth <= max_dir_depth) return 0;
            return blink ? 0 : -ENOTDIR;
        }
        if (sr < 0) return sr;
    }
    return 0;
}

/* Check if any non-opaque lower layer has an entry at `rel` (ignoring leaf whiteout `w_<leaf>`).
 * Returns 1 if found (setting *layer_out to 1..N and *st_out if non-NULL), 0 if none, <0 on error. */
static int __attribute__((noinline)) ovl_lower_has_entry_bufs(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    int *layer_out, struct stat *st_out, char *t1, char *t2) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(ovl_id, ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;
    int blk = ovl_lower_blocked_at(ovl_id, ovl_gen, rel, rel_len, 0, 0, t1, t2);
    if (blk < 0) return blk;
    if (blk == 1) return 0;
    for (int k = 0; k < nlowers; k++) {
        struct stat st;
        int sr = ovl_layer_stat_rel(ovl_id, ovl_gen, k + 1, rel, rel_len, t1, PATH_MAX_LEN,
                                    &st, NULL, NULL, NULL);
        if (sr == 1) {
            if (layer_out) *layer_out = k + 1;
            if (st_out) *st_out = st;
            return 1;
        }
        if (sr == -ENOTDIR) return 0;
        if (sr < 0) return sr;
    }
    return 0;
}

/* --- Copy-up & parent directory materialization --- */

/* Verify all strict ancestor dirs of `rel` exist as dirs in merged view and create missing
 * parent dirs in `upper` matching lower mode. Uses t1, t2, t3. */
static int __attribute__((noinline)) ovl_ensure_upper_parents_bufs(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    char *t1, char *t2, char *t3) {
    if (rel_len == 0) return 0;
    size_t off = 0;
    while (off < rel_len) {
        while (off < rel_len && rel[off] != '/') off++;
        if (off >= rel_len) break; /* leaf: stop */
        size_t plen = off;
        off++; /* skip '/' */

        int ulen = ovl_join_layer(ovl_id, ovl_gen, 0, rel, plen, t1, PATH_MAX_LEN);
        if (ulen < 0) return ulen;
        struct stat st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)t1, (long)&st, AT_SYMLINK_NOFOLLOW);
        if (sr == 0) {
            if (!S_ISDIR(st.st_mode)) return -ENOTDIR;
            continue;
        }
        if (sr != -ENOENT) return (int)sr;

        int layer = -1;
        struct stat lst;
        int lrc = ovl_lookup_merged_bufs(ovl_id, ovl_gen, rel, plen, &layer, &lst, NULL, 0, t1, t2, t3);
        if (lrc < 0) return lrc;
        if (layer < 0) return -ENOENT;
        if (!S_ISDIR(lst.st_mode)) return -ENOTDIR;

        ulen = ovl_join_layer(ovl_id, ovl_gen, 0, rel, plen, t1, PATH_MAX_LEN);
        if (ulen < 0) return ulen;
        uint32_t mode = (uint32_t)(lst.st_mode & 0777U);
        if (g_fake_root && g_euid == 0) mode |= 0700U;
        long mr = sc3(__NR_mkdirat, AT_FDCWD, (long)t1, (long)mode);
        if (mr < 0 && mr != -EEXIST) return (int)mr;
        if (mr == 0) {
            struct k_timespec ts[2];
            ts[0].tv_sec = lst.st_atim.tv_sec; ts[0].tv_nsec = lst.st_atim.tv_nsec;
            ts[1].tv_sec = lst.st_mtim.tv_sec; ts[1].tv_nsec = lst.st_mtim.tv_nsec;
            (void)sc4(__NR_utimensat, AT_FDCWD, (long)t1, (long)ts, AT_SYMLINK_NOFOLLOW);
        }
    }
    return 0;
}

/* Copy lower entry at `rel` up to `upper/<rel>`. Caller must hold g_ovl_lock.
 * Uses os->p1, os->p2, os->vpath, os->rem, os->target. */
static int __attribute__((noinline)) ovl_copy_up_locked(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    int skip_data, struct scratch_slot *os) {
    int layer = -1;
    struct stat st;
    int rc = ovl_lookup_merged_bufs(ovl_id, ovl_gen, rel, rel_len, &layer, &st,
                                    os->target, PATH_MAX_LEN, os->p1, os->p2, os->vpath);
    if (rc < 0) return rc;
    if (layer < 0) return -ENOENT;
    if (layer == 0) return 0; /* already in upper */

    rc = ovl_ensure_upper_parents_bufs(ovl_id, ovl_gen, rel, rel_len, os->p1, os->p2, os->vpath);
    if (rc < 0) return rc;

    int ulen = ovl_join_layer(ovl_id, ovl_gen, 0, rel, rel_len, os->p1, PATH_MAX_LEN);
    if (ulen < 0) return ulen;
    /* os->target holds lower host path; os->p1 holds upper host path. */

    struct k_timespec ts[2];
    ts[0].tv_sec = st.st_atim.tv_sec; ts[0].tv_nsec = st.st_atim.tv_nsec;
    ts[1].tv_sec = st.st_mtim.tv_sec; ts[1].tv_nsec = st.st_mtim.tv_nsec;

    if (S_ISDIR(st.st_mode)) {
        uint32_t mode = (uint32_t)(st.st_mode & 07777U);
        if (g_fake_root && g_euid == 0) mode |= 0700U;
        long mr = sc3(__NR_mkdirat, AT_FDCWD, (long)os->p1, (long)mode);
        if (mr < 0 && mr != -EEXIST) return (int)mr;
        (void)sc4(__NR_utimensat, AT_FDCWD, (long)os->p1, (long)ts, AT_SYMLINK_NOFOLLOW);
        return 0;
    }

    if (S_ISLNK(st.st_mode)) {
        long tl = sc4(__NR_readlinkat, AT_FDCWD, (long)os->target, (long)os->rem, PATH_MAX_LEN - 1);
        if (tl < 0) return (int)tl;
        os->rem[tl] = '\0';
        long sr = sc3(__NR_symlinkat, (long)os->rem, AT_FDCWD, (long)os->p1);
        if (sr < 0) return (sr == -EEXIST) ? 0 : (int)sr;
        (void)sc4(__NR_utimensat, AT_FDCWD, (long)os->p1, (long)ts, AT_SYMLINK_NOFOLLOW);
        return 0;
    }

    if (!S_ISREG(st.st_mode)) {
        /* Special files (chr/blk/fifo/sock) stay on lower layer (unprivileged Android has no mknod). */
        return 0;
    }

    int in_fd = -1;
    if (!skip_data) {
        in_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)os->target,
                         O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
        if (in_fd < 0) return in_fd;
    }

    /* Stage regular-file copy-up in workdir and publish atomically via renameat2(RENAME_NOREPLACE)
     * so concurrent processes never observe a half-copied file or race with -EEXIST. */
    uint32_t create_mode = (uint32_t)((st.st_mode & 0777U) | 0600U);
    int use_stage = 0;
    int out_fd = -1;
    int wblen = ovl_join_layer(ovl_id, ovl_gen, -1, ".jx_cu", 6, os->p2, PATH_MAX_LEN);
    if (wblen > 0 && (size_t)wblen + 48 < PATH_MAX_LEN) {
        size_t pos = (size_t)wblen;
        os->p2[pos++] = '_';
        pos += fmt_u64(os->p2 + pos, (uint32_t)sc0(__NR_getpid));
        os->p2[pos++] = '_';
        pos += fmt_u64(os->p2 + pos, (uint32_t)sc0(__NR_gettid));
        os->p2[pos++] = '_';
        pos += fmt_u64(os->p2 + pos, __atomic_add_fetch(&g_ovl_copyup_seq, 1U, __ATOMIC_RELAXED));
        out_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)os->p2,
                          O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, (long)create_mode);
        if (out_fd >= 0) use_stage = 1;
    }
    if (!use_stage) {
        out_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)os->p1,
                          O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, (long)create_mode);
        if (out_fd < 0) {
            if (in_fd >= 0) (void)sc1(__NR_close, in_fd);
            return (out_fd == -EEXIST) ? 0 : out_fd;
        }
    }

    long err = 0;
    if (!skip_data) {
        /* Copy using os->rem (4096 B) to keep SIGSYS stack frame tiny. */
        for (;;) {
            long nr = sc3(__NR_read, in_fd, (long)os->rem, PATH_MAX_LEN);
            if (nr == 0) break;
            if (nr < 0) {
                if (nr == -EINTR) continue;
                err = nr;
                break;
            }
            long woff = 0;
            while (woff < nr) {
                long nw = sc3(__NR_write, out_fd, (long)(os->rem + woff), nr - woff);
                if (nw < 0) {
                    if (nw == -EINTR) continue;
                    err = nw;
                    break;
                }
                woff += nw;
            }
            if (err < 0) break;
        }
    }

    if (err == 0) {
        (void)sc2(__NR_fchmod, out_fd, (long)(st.st_mode & 07777U));
        (void)sc4(__NR_utimensat, out_fd, 0, (long)ts, 0);
    }
    if (in_fd >= 0) (void)sc1(__NR_close, in_fd);
    (void)sc1(__NR_close, out_fd);
    if (err < 0) {
        (void)sc3(__NR_unlinkat, AT_FDCWD, (long)(use_stage ? os->p2 : os->p1), 0);
        return (int)err;
    }
    if (use_stage) {
        long rr = sc5(__NR_renameat2, AT_FDCWD, (long)os->p2, AT_FDCWD, (long)os->p1, K_RENAME_NOREPLACE);
        if (rr == -EINVAL || rr == -ENOSYS || rr == -EOPNOTSUPP) {
            struct stat ust;
            if (sc4(__NR_newfstatat, AT_FDCWD, (long)os->p1, (long)&ust, AT_SYMLINK_NOFOLLOW) == 0) {
                rr = -EEXIST;
            } else {
                rr = sc5(__NR_renameat2, AT_FDCWD, (long)os->p2, AT_FDCWD, (long)os->p1, 0);
            }
        }
        if (rr < 0) {
            (void)sc3(__NR_unlinkat, AT_FDCWD, (long)os->p2, 0);
            if (rr == -EEXIST) return 0; /* sibling process completed copy-up first */
            if (rr == -EXDEV) {
                /* Workdir on a different host FS than upperdir: fall back to direct copy-up into upper. */
                int ifd2 = skip_data ? -1 : (int)sc4(__NR_openat, AT_FDCWD, (long)os->target,
                                                     O_RDONLY | O_NOFOLLOW | O_CLOEXEC, 0);
                if (!skip_data && ifd2 < 0) return ifd2;
                int ofd2 = (int)sc4(__NR_openat, AT_FDCWD, (long)os->p1,
                                    O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, (long)create_mode);
                if (ofd2 < 0) {
                    if (ifd2 >= 0) (void)sc1(__NR_close, ifd2);
                    return (ofd2 == -EEXIST) ? 0 : ofd2;
                }
                long err2 = 0;
                if (!skip_data) {
                    for (;;) {
                        long nr = sc3(__NR_read, ifd2, (long)os->rem, PATH_MAX_LEN);
                        if (nr == 0) break;
                        if (nr < 0) { if (nr == -EINTR) continue; err2 = nr; break; }
                        long woff = 0;
                        while (woff < nr) {
                            long nw = sc3(__NR_write, ofd2, (long)(os->rem + woff), nr - woff);
                            if (nw < 0) { if (nw == -EINTR) continue; err2 = nw; break; }
                            woff += nw;
                        }
                        if (err2 < 0) break;
                    }
                }
                if (err2 == 0) {
                    (void)sc2(__NR_fchmod, ofd2, (long)(st.st_mode & 07777U));
                    (void)sc4(__NR_utimensat, ofd2, 0, (long)ts, 0);
                }
                if (ifd2 >= 0) (void)sc1(__NR_close, ifd2);
                (void)sc1(__NR_close, ofd2);
                if (err2 < 0) {
                    (void)sc3(__NR_unlinkat, AT_FDCWD, (long)os->p1, 0);
                    return (int)err2;
                }
                return 0;
            }
            return (int)rr;
        }
    }
    return 0;
}

/* --- Merged directory emptiness check (for rmdir and dir-overwriting rename) --- */

static int __attribute__((noinline)) ovl_dir_is_empty_bufs(
    int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
    struct scratch_slot *os) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(ovl_id, ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;

    /* 1. Check upper directory (any entry besides "." / ".." means non-empty). */
    if (has_upper) {
        int ufd = ovl_layer_open_dir_rel(ovl_id, ovl_gen, 0, rel, rel_len, os->p1, PATH_MAX_LEN);
        if (ufd >= 0) {
            int non_empty = 0;
            for (;;) {
                long n = sc3(__NR_getdents64, ufd, (long)os->rem, PATH_MAX_LEN);
                if (n <= 0) break;
                for (long pos = 0; pos < n; ) {
                    struct linux_dirent64 *d = (struct linux_dirent64 *)(os->rem + pos);
                    if (d->d_reclen == 0) break;
                    const char *nm = d->d_name;
                    if (!(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                        non_empty = 1;
                        break;
                    }
                    pos += d->d_reclen;
                }
                if (non_empty) break;
            }
            (void)sc1(__NR_close, ufd);
            if (non_empty) return 0; /* not empty */
        }
    }

    /* 2. If opaque/blocked, lower layers are hidden -> empty! */
    int blk = ovl_lower_blocked_at(ovl_id, ovl_gen, rel, rel_len, 1, 1, os->p1, os->p2);
    if (blk < 0) return blk;
    if (blk == 1) return 1;

    /* 3. Open whiteout container dir for `rel` once (if it exists) for O(1) fstatat whiteout checks. */
    int wh_dfd = -1;
    if (has_upper && ovl_fmt_wh(ovl_id, ovl_gen, rel, rel_len, 'd', os->p2, PATH_MAX_LEN) >= 0) {
        wh_dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)os->p2,
                          O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    }

    int empty = 1;
    for (int k = 0; k < nlowers && empty; k++) {
        int lfd = ovl_layer_open_dir_rel(ovl_id, ovl_gen, k + 1, rel, rel_len, os->p1, PATH_MAX_LEN);
        if (lfd < 0) {
            if (lfd == -ENOTDIR) break; /* non-dir/symlink shadows deeper lowers */
            continue;
        }
        for (;;) {
            long n = sc3(__NR_getdents64, lfd, (long)os->rem, PATH_MAX_LEN);
            if (n <= 0) break;
            for (long pos = 0; pos < n; ) {
                struct linux_dirent64 *d = (struct linux_dirent64 *)(os->rem + pos);
                if (d->d_reclen == 0) break;
                const char *nm = d->d_name;
                if (!(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                    int whited = 0;
                    if (wh_dfd >= 0) {
                        size_t nl = c_strlen(nm);
                        if (nl <= 253) {
                            os->vpath[0] = 'w'; os->vpath[1] = '_';
                            memcpy(os->vpath + 2, nm, nl + 1);
                            struct stat wst;
                            if (sc4(__NR_newfstatat, wh_dfd, (long)os->vpath, (long)&wst, AT_SYMLINK_NOFOLLOW) == 0) {
                                whited = 1;
                            }
                        }
                    }
                    if (!whited) {
                        empty = 0;
                        break;
                    }
                }
                pos += d->d_reclen;
            }
            if (!empty) break;
        }
        (void)sc1(__NR_close, lfd);
    }
    if (wh_dfd >= 0) (void)sc1(__NR_close, wh_dfd);
    return empty;
}

/* --- Mount option parser & mount("overlay", ...) handler --- */

static int ovl_unescape_copy(const char *src, size_t srclen, char *dst, size_t dst_sz) {
    size_t o = 0;
    for (size_t i = 0; i < srclen; i++) {
        char c = src[i];
        if (c == '\\' && i + 1 < srclen) c = src[++i];
        if (o + 1 >= dst_sz) return -ENAMETOOLONG;
        dst[o++] = c;
    }
    if (o == 0) return -EINVAL;
    dst[o] = '\0';
    return (int)o;
}

static int ovl_paths_overlap(const char *a, size_t alen, const char *b, size_t blen) {
    return path_prefix_match(a, b, blen) || path_prefix_match(b, a, alen);
}

static int ovl_is_known_opt(const char *tok, size_t tlen) {
    if ((tlen == 9  && c_strncmp(tok, "userxattr", 9) == 0) ||
        (tlen == 11 && c_strncmp(tok, "nouserxattr", 11) == 0) ||
        (tlen == 8  && c_strncmp(tok, "volatile", 8) == 0) ||
        (tlen == 19 && c_strncmp(tok, "default_permissions", 19) == 0)) {
        return 1;
    }
    if ((tlen >= 6  && c_strncmp(tok, "index=", 6) == 0) ||
        (tlen >= 13 && c_strncmp(tok, "redirect_dir=", 13) == 0) ||
        (tlen >= 9  && c_strncmp(tok, "metacopy=", 9) == 0) ||
        (tlen >= 5  && c_strncmp(tok, "xino=", 5) == 0) ||
        (tlen >= 11 && c_strncmp(tok, "nfs_export=", 11) == 0) ||
        (tlen >= 5  && c_strncmp(tok, "uuid=", 5) == 0) ||
        (tlen >= 7  && c_strncmp(tok, "verity=", 7) == 0)) {
        return 1;
    }
    return 0;
}

static int ovl_resolve_layer_dir_locked(const char *raw_path, int check_rw,
                                        char *canon_out, size_t canon_sz,
                                        uint16_t *len_out, struct scratch_slot *sc) {
    int rc = dmnt_resolve_path_arg(AT_FDCWD, raw_path, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf2, PATH_MAX_LEN, g_dmnt_wbuf3, PATH_MAX_LEN, sc);
    if (rc < 0) return rc;
    if (check_rw && dmnt_is_ro(g_dmnt_wbuf3, c_strlen(g_dmnt_wbuf3))) return -EROFS;
    long cr = canonicalize_path(g_dmnt_wbuf2, O_PATH | O_DIRECTORY, canon_out, canon_sz);
    if (cr < 0) return (int)cr;
    if (cr >= PATH_MAX_LEN) return -ENAMETOOLONG;
    *len_out = (uint16_t)cr;
    return 0;
}

static long __attribute__((noinline)) handle_mount_overlay(
    const char *target, unsigned long mflags, const char *data, struct scratch_slot *sc) {
    if (!data || data[0] == '\0') return -EINVAL;

    dmnt_write_lock();

    /* 1. Validate mountpoint target -> keep dst_vpath in g_dmnt_wbuf4. */
    int rc = dmnt_resolve_path_arg(AT_FDCWD, target, RP_FOLLOW | RP_EXIST,
                                   g_dmnt_wbuf1, PATH_MAX_LEN, g_dmnt_wbuf4, PATH_MAX_LEN, sc);
    if (rc < 0) { dmnt_write_unlock(); return rc; }

    struct stat dst_st;
    long dr = sc4(__NR_newfstatat, AT_FDCWD, (long)g_dmnt_wbuf1, (long)&dst_st, 0);
    if (dr < 0) { dmnt_write_unlock(); return dr; }
    if (!S_ISDIR(dst_st.st_mode)) { dmnt_write_unlock(); return -ENOTDIR; }

    /* 2. Parse comma-separated overlayfs options into writer-locked g_ovl_stage. */
    memset(&g_ovl_stage, 0, sizeof(g_ovl_stage));
    int has_upper = 0, has_work = 0, has_lower = 0;
    int ro_flag = (mflags & K_MS_RDONLY) != 0;

    const char *p = data;
    while (*p) {
        const char *tok = p;
        while (*p && *p != ',') {
            if (*p == '\\' && p[1] != '\0') p += 2;
            else p++;
        }
        size_t tlen = (size_t)(p - tok);
        if (*p == ',') p++;
        if (tlen == 0) continue;

        if (tlen >= 9 && c_strncmp(tok, "lowerdir=", 9) == 0) {
            if (has_lower) { dmnt_write_unlock(); return -EINVAL; }
            has_lower = 1;
            const char *val = tok + 9;
            const char *vend = tok + tlen;
            if (val >= vend) { dmnt_write_unlock(); return -EINVAL; }
            const char *q = val;
            for (;;) {
                const char *seg = q;
                while (q < vend && *q != ':') {
                    if (*q == '\\' && q + 1 < vend) q += 2;
                    else q++;
                }
                size_t slen = (size_t)(q - seg);
                if (slen == 0) { dmnt_write_unlock(); return -EINVAL; }
                if (g_ovl_stage.nlowers >= DMNT_OVL_MAX_LOWERS) {
                    dmnt_write_unlock();
                    return -EINVAL;
                }
                int ulen = ovl_unescape_copy(seg, slen, g_dmnt_wbuf1, PATH_MAX_LEN);
                if (ulen < 0) { dmnt_write_unlock(); return ulen; }
                uint8_t idx = g_ovl_stage.nlowers;
                rc = ovl_resolve_layer_dir_locked(g_dmnt_wbuf1, 0,
                                                  g_ovl_stage.lowers[idx], PATH_MAX_LEN,
                                                  &g_ovl_stage.lower_len[idx], sc);
                if (rc < 0) { dmnt_write_unlock(); return rc; }
                g_ovl_stage.nlowers++;
                if (q >= vend) break;
                q++; /* skip ':' */
                if (q >= vend) { dmnt_write_unlock(); return -EINVAL; }
            }
        } else if (tlen >= 9 && c_strncmp(tok, "upperdir=", 9) == 0) {
            if (has_upper) { dmnt_write_unlock(); return -EINVAL; }
            int ulen = ovl_unescape_copy(tok + 9, tlen - 9, g_dmnt_wbuf1, PATH_MAX_LEN);
            if (ulen < 0) { dmnt_write_unlock(); return ulen; }
            rc = ovl_resolve_layer_dir_locked(g_dmnt_wbuf1, !ro_flag,
                                              g_ovl_stage.upper, PATH_MAX_LEN,
                                              &g_ovl_stage.upper_len, sc);
            if (rc < 0) { dmnt_write_unlock(); return rc; }
            has_upper = 1;
        } else if (tlen >= 8 && c_strncmp(tok, "workdir=", 8) == 0) {
            if (has_work) { dmnt_write_unlock(); return -EINVAL; }
            int ulen = ovl_unescape_copy(tok + 8, tlen - 8, g_dmnt_wbuf1, PATH_MAX_LEN);
            if (ulen < 0) { dmnt_write_unlock(); return ulen; }
            rc = ovl_resolve_layer_dir_locked(g_dmnt_wbuf1, !ro_flag,
                                              g_ovl_stage.work, PATH_MAX_LEN,
                                              &g_ovl_stage.work_len, sc);
            if (rc < 0) { dmnt_write_unlock(); return rc; }
            has_work = 1;
        } else if (ovl_is_known_opt(tok, tlen)) {
            /* accepted standard overlayfs mount option */
        } else {
            dmnt_write_unlock();
            return -EINVAL;
        }
    }

    /* 3. Validate required layers and non-overlapping constraints (matches Linux overlayfs). */
    if (g_ovl_stage.nlowers == 0) { dmnt_write_unlock(); return -EINVAL; }
    if (has_upper != has_work) { dmnt_write_unlock(); return -EINVAL; }
    if (has_upper) {
        if (ovl_paths_overlap(g_ovl_stage.upper, g_ovl_stage.upper_len,
                              g_ovl_stage.work, g_ovl_stage.work_len)) {
            dmnt_write_unlock();
            return -EINVAL;
        }
        for (uint8_t k = 0; k < g_ovl_stage.nlowers; k++) {
            if (ovl_paths_overlap(g_ovl_stage.upper, g_ovl_stage.upper_len,
                                  g_ovl_stage.lowers[k], g_ovl_stage.lower_len[k]) ||
                ovl_paths_overlap(g_ovl_stage.work, g_ovl_stage.work_len,
                                  g_ovl_stage.lowers[k], g_ovl_stage.lower_len[k])) {
                dmnt_write_unlock();
                return -EINVAL;
            }
        }
    }

    /* 4. Allocate an overlay slot and publish atomically under dmnt_seq. */
    int16_t ovl_id = -1;
    for (int i = 0; i < DMNT_MAX_OVERLAYS; i++) {
        if (!g_ovl_table[i].in_use) { ovl_id = (int16_t)i; break; }
    }
    if (ovl_id < 0) { dmnt_write_unlock(); return -ENOSPC; }

    uint32_t fl = dmnt_mflags_to_bits(mflags) | DMNT_OVERLAY;
    if (!has_upper) fl |= DMNT_RDONLY;
    const char *mhost = has_upper ? g_ovl_stage.upper : g_ovl_stage.lowers[0];
    size_t mhlen = has_upper ? (size_t)g_ovl_stage.upper_len : (size_t)g_ovl_stage.lower_len[0];
    size_t dvlen = c_strlen(g_dmnt_wbuf4);

    dmnt_seq_begin();
    struct ovl_slot *dst = &g_ovl_table[ovl_id];
    uint32_t sseq = __atomic_load_n(&dst->seq, __ATOMIC_RELAXED);
    __atomic_store_n(&dst->seq, sseq + 1U, __ATOMIC_RELEASE);
    g_ovl_gen_seq++;
    if (g_ovl_gen_seq == 0U) g_ovl_gen_seq = 1U;
    dst->gen = g_ovl_gen_seq;
    dst->in_use = 1;
    dst->has_upper = (uint8_t)has_upper;
    dst->nlowers = g_ovl_stage.nlowers;
    dst->upper_len = g_ovl_stage.upper_len;
    dst->work_len = g_ovl_stage.work_len;
    if (has_upper) {
        memcpy(dst->upper, g_ovl_stage.upper, (size_t)g_ovl_stage.upper_len + 1);
        memcpy(dst->work, g_ovl_stage.work, (size_t)g_ovl_stage.work_len + 1);
    } else {
        dst->upper[0] = '\0';
        dst->work[0] = '\0';
    }
    for (uint8_t k = 0; k < g_ovl_stage.nlowers; k++) {
        dst->lower_len[k] = g_ovl_stage.lower_len[k];
        memcpy(dst->lowers[k], g_ovl_stage.lowers[k], (size_t)g_ovl_stage.lower_len[k] + 1);
    }
    __atomic_store_n(&dst->seq, sseq + 2U, __ATOMIC_RELEASE);

    long ret = 0;
    if (dvlen == 1 && g_dmnt_wbuf4[0] == '/') {
        memcpy(g_dmnt.root, mhost, mhlen + 1);
        g_dmnt.root_len = mhlen;
        g_dmnt.root_flags = fl;
        g_dmnt.root_ovl_id = ovl_id;
        memcpy(g_rootfs, mhost, mhlen + 1);
        g_rootfs_len = mhlen;
    } else {
        ret = dmnt_append_locked(mhost, mhlen, g_dmnt_wbuf4, dvlen, fl, ovl_id);
        if (ret < 0) {
            uint32_t s2 = __atomic_load_n(&dst->seq, __ATOMIC_RELAXED);
            __atomic_store_n(&dst->seq, s2 + 1U, __ATOMIC_RELEASE);
            dst->in_use = 0;
            dst->gen = 0;
            __atomic_store_n(&dst->seq, s2 + 2U, __ATOMIC_RELEASE);
        }
    }
    ovl_gc_locked();
    if (ret == 0) __atomic_store_n(&g_dyn_mnt_topo_dirty, 1, __ATOMIC_RELEASE);
    dmnt_seq_end();
    if (ret == 0) dmnt_invalidate_caches();
    dmnt_write_unlock();
    return ret;
}

/* --- Syscall mutation hooks (called only when dyn_mnt_has_overlay() != 0) --- */

/* Prepare (or execute on O_CREAT creation) mutating open/openat on a fully-resolved overlay vpath.
 * Sets *opened_fd_out >= 0 when this helper directly created & opened the file under g_ovl_lock
 * (guaranteeing whiteouts are cleared ONLY after openat succeeds, with zero ghost window).
 * Otherwise sets *opened_fd_out = -1 and updates host_buf to upper/<rel> after any copy-up. */
static long __attribute__((noinline)) ovl_prepare_open(
    const char *vpath, long flags, long mode, char *host_buf, size_t host_sz, int *opened_fd_out) {
    if (opened_fd_out) *opened_fd_out = -1;
    if (flags & O_PATH) return 0;
    int acc = (int)(flags & O_ACCMODE);
    int want_write = (acc != O_RDONLY) || ((flags & (O_CREAT | O_TRUNC)) != 0);
    if (!want_write) return 0;

    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return 0;
    if (loc.mnt_flags & DMNT_RDONLY) return -EROFS;

    const char *rel = vpath + loc.rel_off;
    size_t rel_len = loc.rel_len;
    if (rel_len == 0) return 0; /* opening mount root itself */

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int layer = -1;
    struct stat st;
    int rc = ovl_lookup_merged_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                    &layer, &st, os->target, PATH_MAX_LEN,
                                    os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }

    int excl_creat = (flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL);
    if (layer >= 0) {
        if (excl_creat) { ret = -EEXIST; goto out; }
        /* O_RDONLY | O_CREAT (without O_TRUNC) on an existing file does not mutate -> zero-copy! */
        if (acc == O_RDONLY && !(flags & O_TRUNC)) goto out;
        /* Opening a symlink with O_NOFOLLOW must fail without spurious copy-up. */
        if (S_ISLNK(st.st_mode)) {
            if (flags & O_NOFOLLOW) ret = -ELOOP;
            goto out;
        }
        /* Opening a directory or special file for write: let host return EISDIR or open device directly. */
        if (S_ISDIR(st.st_mode) || S_ISCHR(st.st_mode) || S_ISBLK(st.st_mode) ||
            S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode)) {
            goto out;
        }
        if (layer > 0) {
            /* Respect DAC on non-root before copying up a read-only lower file. */
            if ((!g_fake_root || g_euid != 0) &&
                sc3(__NR_faccessat, AT_FDCWD, (long)os->target, W_OK) == -EACCES) {
                ret = -EACCES;
                goto out;
            }
            int skip_data = (flags & O_TRUNC) != 0;
            rc = ovl_copy_up_locked(loc.ovl_id, loc.ovl_gen, rel, rel_len, skip_data, os);
            if (rc < 0) { ret = rc; goto out; }
        }
        int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, host_buf, host_sz);
        if (ulen < 0) ret = ulen;
    } else {
        if (!(flags & O_CREAT)) { ret = -ENOENT; goto out; }
        rc = ovl_ensure_upper_parents_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                           os->p1, os->p2, os->vpath);
        if (rc < 0) { ret = rc; goto out; }
        int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, host_buf, host_sz);
        if (ulen < 0) { ret = ulen; goto out; }
        long fd = sc4(__NR_openat, AT_FDCWD, (long)host_buf, flags, mode);
        if (fd < 0) { ret = fd; goto out; }
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(loc.ovl_id, loc.ovl_gen, rel, rel_len, os->p1, PATH_MAX_LEN);
        if (opened_fd_out) *opened_fd_out = (int)fd;
        else (void)sc1(__NR_close, fd);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

/* Prepare metadata mutation (chmod/chown/truncate/utimensat/setxattr/removexattr) on existing path. */
static long __attribute__((noinline)) ovl_prepare_mutate_existing(
    const char *vpath, int skip_data, char *host_buf, size_t host_sz) {
    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return 0;
    if (loc.mnt_flags & DMNT_RDONLY) return -EROFS;
    const char *rel = vpath + loc.rel_off;
    size_t rel_len = loc.rel_len;
    if (rel_len == 0) return 0;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int layer = -1;
    struct stat st;
    int rc = ovl_lookup_merged_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                    &layer, &st, NULL, 0, os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (layer < 0) { ret = -ENOENT; goto out; }
    if (layer > 0) {
        rc = ovl_copy_up_locked(loc.ovl_id, loc.ovl_gen, rel, rel_len, skip_data, os);
        if (rc < 0) { ret = rc; goto out; }
    }
    int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, host_buf, host_sz);
    if (ulen < 0) ret = ulen;

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

static long __attribute__((noinline)) ovl_handle_mkdir(const char *vpath, long mode) {
    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return 1; /* not in overlay */
    if (loc.mnt_flags & DMNT_RDONLY) return -EROFS;
    const char *rel = vpath + loc.rel_off;
    size_t rel_len = loc.rel_len;
    if (rel_len == 0) return -EEXIST;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int layer = -1;
    int rc = ovl_lookup_merged_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                    &layer, NULL, NULL, 0, os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (layer >= 0) { ret = -EEXIST; goto out; }

    rc = ovl_ensure_upper_parents_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                       os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }

    int had_wh = (ovl_fmt_wh(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN) >= 0) &&
                 ovl_wh_exists_path(os->p1);
    int has_lower = ovl_lower_has_entry_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                             NULL, NULL, os->p1, os->p2);
    if (has_lower < 0) { ret = has_lower; goto out; }

    int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, os->target, PATH_MAX_LEN);
    if (ulen < 0) { ret = ulen; goto out; }

    /* Set opaque marker BEFORE mkdirat so concurrent readers never see lower children. */
    int need_opq = (had_wh || has_lower > 0);
    if (need_opq) {
        int orc = ovl_set_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'o', os->p1, PATH_MAX_LEN);
        if (orc < 0) { ret = orc; goto out; }
    }
    ret = sc3(__NR_mkdirat, AT_FDCWD, (long)os->target, mode);
    if (ret == 0) {
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(loc.ovl_id, loc.ovl_gen, rel, rel_len, os->p1, PATH_MAX_LEN);
    } else if (need_opq) {
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'o', os->p1, PATH_MAX_LEN);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

static long __attribute__((noinline)) ovl_handle_unlink(const char *vpath, int remove_dir) {
    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return 1; /* not in overlay */
    if (loc.mnt_flags & DMNT_RDONLY) return -EROFS;
    const char *rel = vpath + loc.rel_off;
    size_t rel_len = loc.rel_len;
    if (rel_len == 0) return remove_dir ? -EBUSY : -EISDIR;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int layer = -1;
    struct stat st;
    int rc = ovl_lookup_merged_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                    &layer, &st, os->target, PATH_MAX_LEN,
                                    os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (layer < 0) { ret = -ENOENT; goto out; }

    if (remove_dir) {
        if (!S_ISDIR(st.st_mode)) { ret = -ENOTDIR; goto out; }
        int empty = ovl_dir_is_empty_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len, os);
        if (empty < 0) { ret = empty; goto out; }
        if (!empty) { ret = -ENOTEMPTY; goto out; }
    } else {
        if (S_ISDIR(st.st_mode)) { ret = -EISDIR; goto out; }
    }

    int has_lower = ovl_lower_has_entry_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                             NULL, NULL, os->p1, os->p2);
    if (has_lower < 0) { ret = has_lower; goto out; }

    /* Set whiteout BEFORE unlinking upper so concurrent readers never observe lower resurrecting. */
    int set_wh = 0;
    if (has_lower > 0) {
        int wrc = ovl_set_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
        if (wrc < 0) { ret = wrc; goto out; }
        set_wh = 1;
    }

    if (layer == 0) {
        int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, os->target, PATH_MAX_LEN);
        if (ulen < 0) {
            if (set_wh) ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
            ret = ulen;
            goto out;
        }
        ret = sc3(__NR_unlinkat, AT_FDCWD, (long)os->target, remove_dir ? AT_REMOVEDIR : 0);
        if (ret < 0) {
            if (set_wh) ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
            goto out;
        }
    }

    if (remove_dir) {
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(loc.ovl_id, loc.ovl_gen, rel, rel_len, os->p1, PATH_MAX_LEN);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

static long __attribute__((noinline)) ovl_handle_create_node(
    const char *vpath, int is_symlink, const char *sym_target, long mode, long dev) {
    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return 1; /* not in overlay */
    if (loc.mnt_flags & DMNT_RDONLY) return -EROFS;
    const char *rel = vpath + loc.rel_off;
    size_t rel_len = loc.rel_len;
    if (rel_len == 0) return -EEXIST;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int layer = -1;
    int rc = ovl_lookup_merged_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                    &layer, NULL, NULL, 0, os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (layer >= 0) { ret = -EEXIST; goto out; }

    rc = ovl_ensure_upper_parents_bufs(loc.ovl_id, loc.ovl_gen, rel, rel_len,
                                       os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }

    int ulen = ovl_join_layer(loc.ovl_id, loc.ovl_gen, 0, rel, rel_len, os->target, PATH_MAX_LEN);
    if (ulen < 0) { ret = ulen; goto out; }

    if (is_symlink) {
        ret = sc3(__NR_symlinkat, (long)sym_target, AT_FDCWD, (long)os->target);
    } else {
        ret = sc4(__NR_mknodat, AT_FDCWD, (long)os->target, mode, dev);
    }
    if (ret == 0) {
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_clear_wh_marker(loc.ovl_id, loc.ovl_gen, rel, rel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(loc.ovl_id, loc.ovl_gen, rel, rel_len, os->p1, PATH_MAX_LEN);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

/* Execute link/linkat inside an overlay under g_ovl_lock, clearing whiteouts ONLY on success.
 * Returns 1 if neither path is in an overlay, 0 on success, <0 on error. */
static long __attribute__((noinline)) ovl_handle_link(
    const char *src_vpath, const char *dst_vpath, long flags,
    char *src_host, size_t src_host_sz, char *dst_host, size_t dst_host_sz) {
    struct ovl_loc sloc, dloc;
    int in_src = ovl_find_mount(src_vpath, c_strlen(src_vpath), &sloc);
    int in_dst = ovl_find_mount(dst_vpath, c_strlen(dst_vpath), &dloc);
    if (!in_src && !in_dst) return 1;
    if (in_src != in_dst || sloc.ovl_id != dloc.ovl_id ||
        sloc.mnt_len != dloc.mnt_len || !c_memeq(src_vpath, dst_vpath, sloc.mnt_len)) {
        return -EXDEV;
    }
    if (dloc.mnt_flags & DMNT_RDONLY) return -EROFS;

    const char *srel = src_vpath + sloc.rel_off;
    size_t srel_len = sloc.rel_len;
    const char *drel = dst_vpath + dloc.rel_off;
    size_t drel_len = dloc.rel_len;
    if (srel_len == 0) return -EPERM;
    if (drel_len == 0) return -EEXIST;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int slayer = -1, dlayer = -1;
    struct stat sst;
    int rc = ovl_lookup_merged_bufs(sloc.ovl_id, sloc.ovl_gen, srel, srel_len,
                                    &slayer, &sst, NULL, 0, os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (slayer < 0) { ret = -ENOENT; goto out; }
    if (S_ISDIR(sst.st_mode)) { ret = -EPERM; goto out; }

    rc = ovl_lookup_merged_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                &dlayer, NULL, NULL, 0, os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }
    if (dlayer >= 0) { ret = -EEXIST; goto out; }

    rc = ovl_ensure_upper_parents_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                       os->p1, os->p2, os->vpath);
    if (rc < 0) { ret = rc; goto out; }

    if (slayer > 0) {
        if (!S_ISREG(sst.st_mode) && !S_ISLNK(sst.st_mode)) { ret = -EXDEV; goto out; }
        rc = ovl_copy_up_locked(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 0, os);
        if (rc < 0) { ret = rc; goto out; }
    }

    int sl = ovl_join_layer(sloc.ovl_id, sloc.ovl_gen, 0, srel, srel_len, src_host, src_host_sz);
    int dl = sl < 0 ? sl : ovl_join_layer(dloc.ovl_id, dloc.ovl_gen, 0, drel, drel_len, dst_host, dst_host_sz);
    if (dl < 0) { ret = dl; goto out; }

    ret = host_linkat_or_copy(src_host, dst_host, flags);
    if (ret == 0) {
        ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, os->p1, PATH_MAX_LEN);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

static long __attribute__((noinline)) ovl_handle_rename(
    const char *src_vpath, const char *dst_vpath, unsigned long flags) {
    struct ovl_loc sloc, dloc;
    int in_src = ovl_find_mount(src_vpath, c_strlen(src_vpath), &sloc);
    int in_dst = ovl_find_mount(dst_vpath, c_strlen(dst_vpath), &dloc);
    if (!in_src && !in_dst) return 1; /* neither in overlay */
    if (in_src != in_dst || sloc.ovl_id != dloc.ovl_id ||
        sloc.mnt_len != dloc.mnt_len || !c_memeq(src_vpath, dst_vpath, sloc.mnt_len)) {
        return -EXDEV;
    }
    if (dloc.mnt_flags & DMNT_RDONLY) return -EROFS;

    if (flags & ~(unsigned long)(K_RENAME_NOREPLACE | K_RENAME_EXCHANGE)) return -EINVAL;
    if ((flags & K_RENAME_NOREPLACE) && (flags & K_RENAME_EXCHANGE)) return -EINVAL;

    const char *srel = src_vpath + sloc.rel_off;
    size_t srel_len = sloc.rel_len;
    const char *drel = dst_vpath + dloc.rel_off;
    size_t drel_len = dloc.rel_len;
    if (srel_len == 0 || drel_len == 0) return -EBUSY;

    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    long ret = 0;

    ovl_lock_acquire(&g_ovl_lock);
    int slayer = -1, dlayer = -1;
    mode_t smode = 0, dmode = 0;
    {
        struct stat st_tmp;
        int rc = ovl_lookup_merged_bufs(sloc.ovl_id, sloc.ovl_gen, srel, srel_len,
                                        &slayer, &st_tmp, NULL, 0, os->p1, os->p2, os->vpath);
        if (rc < 0) { ret = rc; goto out; }
        if (slayer < 0) { ret = -ENOENT; goto out; }
        smode = st_tmp.st_mode;

        rc = ovl_lookup_merged_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                    &dlayer, &st_tmp, NULL, 0, os->p1, os->p2, os->vpath);
        if (rc < 0) { ret = rc; goto out; }
        if (dlayer >= 0) dmode = st_tmp.st_mode;
    }

    if ((flags & K_RENAME_NOREPLACE) && dlayer >= 0) { ret = -EEXIST; goto out; }
    if (srel_len == drel_len && c_memeq(srel, drel, srel_len)) { ret = 0; goto out; }

    if (flags & K_RENAME_EXCHANGE) {
        if (dlayer < 0) { ret = -ENOENT; goto out; }
        if (S_ISDIR(smode) || S_ISDIR(dmode)) {
            /* Conservative: reject directory RENAME_EXCHANGE cleanly with -EXDEV. */
            ret = -EXDEV;
            goto out;
        }
        if (slayer > 0) {
            if (!S_ISREG(smode) && !S_ISLNK(smode)) { ret = -EXDEV; goto out; }
            int rc = ovl_copy_up_locked(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 0, os);
            if (rc < 0) { ret = rc; goto out; }
        }
        if (dlayer > 0) {
            if (!S_ISREG(dmode) && !S_ISLNK(dmode)) { ret = -EXDEV; goto out; }
            int rc = ovl_copy_up_locked(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 0, os);
            if (rc < 0) { ret = rc; goto out; }
        }
        int sl = ovl_join_layer(sloc.ovl_id, sloc.ovl_gen, 0, srel, srel_len, os->p1, PATH_MAX_LEN);
        int dl = sl < 0 ? sl : ovl_join_layer(dloc.ovl_id, dloc.ovl_gen, 0, drel, drel_len, os->p2, PATH_MAX_LEN);
        if (dl < 0) { ret = dl; goto out; }
        ret = sc5(__NR_renameat2, AT_FDCWD, (long)os->p1, AT_FDCWD, (long)os->p2, K_RENAME_EXCHANGE);
        goto out;
    }

    int src_is_dir = S_ISDIR(smode);
    if (dlayer >= 0) {
        int dst_is_dir = S_ISDIR(dmode);
        if (src_is_dir && !dst_is_dir) { ret = -ENOTDIR; goto out; }
        if (!src_is_dir && dst_is_dir) { ret = -EISDIR; goto out; }
        if (src_is_dir && dst_is_dir) {
            int empty = ovl_dir_is_empty_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, os);
            if (empty < 0) { ret = empty; goto out; }
            if (!empty) { ret = -ENOTEMPTY; goto out; }
        }
    }
    if (src_is_dir && drel_len > srel_len &&
        c_memeq(drel, srel, srel_len) && drel[srel_len] == '/') {
        ret = -EINVAL;
        goto out;
    }

    int src_has_lower = ovl_lower_has_entry_bufs(sloc.ovl_id, sloc.ovl_gen, srel, srel_len,
                                                 NULL, NULL, os->p1, os->p2);
    if (src_has_lower < 0) { ret = src_has_lower; goto out; }

    if (src_is_dir) {
        /* Exact Linux overlayfs redirect_dir=off semantics: lower/merged dir rename returns -EXDEV. */
        if (src_has_lower > 0) { ret = -EXDEV; goto out; }

        int rc = ovl_ensure_upper_parents_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                               os->p1, os->p2, os->vpath);
        if (rc < 0) { ret = rc; goto out; }

        int dst_has_lower = ovl_lower_has_entry_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                                     NULL, NULL, os->p1, os->p2);
        if (dst_has_lower < 0) { ret = dst_has_lower; goto out; }

        int src_was_opaque = (ovl_fmt_wh(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'o', os->p1, PATH_MAX_LEN) >= 0) &&
                             ovl_wh_exists_path(os->p1);
        int dst_had_opaque = (ovl_fmt_wh(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN) >= 0) &&
                             ovl_wh_exists_path(os->p1);
        int need_dst_opq = (dst_has_lower > 0 || src_was_opaque);
        int set_dst_opq = 0;
        if (need_dst_opq && !dst_had_opaque) {
            int orc = ovl_set_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
            if (orc < 0) { ret = orc; goto out; }
            set_dst_opq = 1;
        }

        int sl = ovl_join_layer(sloc.ovl_id, sloc.ovl_gen, 0, srel, srel_len, os->p1, PATH_MAX_LEN);
        int dl = sl < 0 ? sl : ovl_join_layer(dloc.ovl_id, dloc.ovl_gen, 0, drel, drel_len, os->p2, PATH_MAX_LEN);
        if (dl < 0) {
            if (set_dst_opq) ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
            ret = dl;
            goto out;
        }

        ret = sc5(__NR_renameat2, AT_FDCWD, (long)os->p1, AT_FDCWD, (long)os->p2, 0);
        if (ret < 0) {
            if (set_dst_opq) ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
            goto out;
        }

        ovl_clear_wh_marker(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, os->p1, PATH_MAX_LEN);

        /* Move any child whiteout subtree d_<src> -> d_<dst>. */
        if (ovl_fmt_wh(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'd', os->p1, PATH_MAX_LEN) >= 0 &&
            ovl_wh_exists_path(os->p1)) {
            if (ovl_ensure_wh_parents(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, os->p2, PATH_MAX_LEN) == 0 &&
                ovl_fmt_wh(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'd', os->p2, PATH_MAX_LEN) >= 0) {
                (void)sc5(__NR_renameat2, AT_FDCWD, (long)os->p1, AT_FDCWD, (long)os->p2, 0);
            }
        }
        if (!need_dst_opq) {
            ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
        }
    } else {
        /* Regular file / symlink rename. Validate dst parents before copying up src. */
        int rc = ovl_ensure_upper_parents_bufs(dloc.ovl_id, dloc.ovl_gen, drel, drel_len,
                                               os->p1, os->p2, os->vpath);
        if (rc < 0) { ret = rc; goto out; }

        if (slayer > 0) {
            if (!S_ISREG(smode) && !S_ISLNK(smode)) { ret = -EXDEV; goto out; }
            rc = ovl_copy_up_locked(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 0, os);
            if (rc < 0) { ret = rc; goto out; }
        }

        int set_src_wh = 0;
        if (src_has_lower > 0) {
            int wrc = ovl_set_wh_marker(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'w', os->p1, PATH_MAX_LEN);
            if (wrc < 0) { ret = wrc; goto out; }
            set_src_wh = 1;
        }

        int sl = ovl_join_layer(sloc.ovl_id, sloc.ovl_gen, 0, srel, srel_len, os->p1, PATH_MAX_LEN);
        int dl = sl < 0 ? sl : ovl_join_layer(dloc.ovl_id, dloc.ovl_gen, 0, drel, drel_len, os->p2, PATH_MAX_LEN);
        if (dl < 0) {
            if (set_src_wh) ovl_clear_wh_marker(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'w', os->p1, PATH_MAX_LEN);
            ret = dl;
            goto out;
        }

        ret = sc5(__NR_renameat2, AT_FDCWD, (long)os->p1, AT_FDCWD, (long)os->p2, 0);
        if (ret < 0) {
            if (set_src_wh) ovl_clear_wh_marker(sloc.ovl_id, sloc.ovl_gen, srel, srel_len, 'w', os->p1, PATH_MAX_LEN);
            goto out;
        }

        ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'w', os->p1, PATH_MAX_LEN);
        ovl_clear_wh_marker(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, 'o', os->p1, PATH_MAX_LEN);
        ovl_rm_wh_subtree(dloc.ovl_id, dloc.ovl_gen, drel, drel_len, os->p1, PATH_MAX_LEN);
    }

out:
    ovl_lock_release(&g_ovl_lock);
    scratch_release(sidx);
    return ret;
}

/* --- Merged directory listing (__NR_getdents64) with zero lseek trap --- */

static void ovl_dir_free_buf(struct ovl_dir_slot *s) {
    uint8_t *b = s->buf;
    size_t cap = s->buf_cap;
    /* Clear buf before munmap so lockless range checks and untrapped fork() never see a dangling VMA. */
    __atomic_store_n(&s->buf, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(&s->buf_cap, 0, __ATOMIC_RELEASE);
    s->buf_len = 0;
    s->cursor = 0;
    if (b && cap > 0) {
        (void)sc2(__NR_munmap, (long)b, (long)cap);
    }
}

static int ovl_is_dir_buf_range(uintptr_t lo, uintptr_t hi) {
    /* Gate on g_ovl_dir_used (not dyn_mnt_has_overlay) so live buffers stay protected after unmount. */
    if (!__atomic_load_n(&g_ovl_dir_used, __ATOMIC_ACQUIRE)) return 0;
    for (int i = 0; i < OVL_DIR_SLOTS; i++) {
        uint8_t *b = __atomic_load_n(&g_ovl_dirs[i].buf, __ATOMIC_ACQUIRE);
        if (!b) continue;
        size_t cap = __atomic_load_n(&g_ovl_dirs[i].buf_cap, __ATOMIC_ACQUIRE);
        if (cap > 0 && ranges_overlap(lo, hi, (uintptr_t)b, (uintptr_t)b + cap)) {
            return 1;
        }
    }
    return 0;
}

static void ovl_on_exec(void) {
    __atomic_store_n(&g_ovl_lock, 0ULL, __ATOMIC_RELEASE);
    __atomic_store_n(&g_ovl_dir_lock, 0ULL, __ATOMIC_RELEASE);
    if (!__atomic_load_n(&g_ovl_dir_used, __ATOMIC_ACQUIRE)) return;
    int any_live = 0;
    for (int i = 0; i < OVL_DIR_SLOTS; i++) {
        struct ovl_dir_slot *s = &g_ovl_dirs[i];
        if (!s->in_use && !s->buf) continue;
        ovl_dir_free_buf(s);
        if (!s->in_use) continue;
        long fl = sc3(__NR_fcntl, s->fd, F_GETFD, 0);
        struct stat st;
        if (fl < 0 || (fl & FD_CLOEXEC) ||
            ovl_slot_gen(s->ovl_id) != s->ovl_gen ||
            sc2(__NR_fstat, s->fd, (long)&st) != 0 ||
            (uint64_t)st.st_dev != s->st_dev || (uint64_t)st.st_ino != s->st_ino) {
            s->in_use = 0;
        } else {
            any_live = 1;
        }
    }
    if (!any_live) __atomic_store_n(&g_ovl_dir_used, 0, __ATOMIC_RELEASE);
}

static void __attribute__((noinline)) ovl_on_open_fd(int fd, const char *vpath) {
    if (fd < 0 || !vpath || vpath[0] == '\0') return;
    struct ovl_loc loc;
    if (!ovl_find_mount(vpath, c_strlen(vpath), &loc)) return;

    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISDIR(st.st_mode)) return;

    ovl_lock_acquire(&g_ovl_dir_lock);
    int slot = -1;
    int dead = -1;
    int lru = 0;
    uint64_t min_use = ~(uint64_t)0;

    for (int i = 0; i < OVL_DIR_SLOTS; i++) {
        struct ovl_dir_slot *s = &g_ovl_dirs[i];
        if (s->in_use && s->fd == fd) { slot = i; break; }
        if (!s->in_use) { if (slot < 0) slot = i; continue; }
        if (dead < 0) {
            struct stat cur_st;
            if (sc2(__NR_fstat, s->fd, (long)&cur_st) != 0 ||
                (uint64_t)cur_st.st_dev != s->st_dev || (uint64_t)cur_st.st_ino != s->st_ino) {
                dead = i;
            }
        }
        if (s->last_use < min_use) { min_use = s->last_use; lru = i; }
    }
    if (slot < 0) slot = (dead >= 0) ? dead : lru;

    struct ovl_dir_slot *s = &g_ovl_dirs[slot];
    __atomic_store_n(&s->in_use, 0, __ATOMIC_RELEASE);
    ovl_dir_free_buf(s);
    s->fd = fd;
    s->st_dev = (uint64_t)st.st_dev;
    s->st_ino = (uint64_t)st.st_ino;
    s->ovl_id = loc.ovl_id;
    s->ovl_gen = loc.ovl_gen;
    s->rel_len = (uint16_t)loc.rel_len;
    if (loc.rel_len > 0) memcpy(s->rel, vpath + loc.rel_off, loc.rel_len);
    s->rel[loc.rel_len] = '\0';
    s->last_use = ++g_ovl_dir_tick;
    __atomic_store_n(&g_ovl_dir_used, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&s->in_use, 1, __ATOMIC_RELEASE);
    ovl_lock_release(&g_ovl_dir_lock);
}

static void __attribute__((noinline)) ovl_dir_dup(int oldfd, int newfd) {
    if (!__builtin_expect(dyn_mnt_has_overlay(), 0)) return;
    if (newfd < 0 || oldfd == newfd) return;

    ovl_lock_acquire(&g_ovl_dir_lock);
    int src_idx = -1, dst_idx = -1, free_idx = -1, lru = 0;
    uint64_t min_use = ~(uint64_t)0;

    for (int i = 0; i < OVL_DIR_SLOTS; i++) {
        struct ovl_dir_slot *s = &g_ovl_dirs[i];
        if (!s->in_use) { if (free_idx < 0) free_idx = i; continue; }
        if (s->fd == oldfd) src_idx = i;
        if (s->fd == newfd) dst_idx = i;
        if (s->last_use < min_use) { min_use = s->last_use; lru = i; }
    }

    if (dst_idx >= 0) {
        __atomic_store_n(&g_ovl_dirs[dst_idx].in_use, 0, __ATOMIC_RELEASE);
        ovl_dir_free_buf(&g_ovl_dirs[dst_idx]);
    }
    if (src_idx >= 0) {
        struct ovl_dir_slot *src = &g_ovl_dirs[src_idx];
        struct stat st;
        if (sc2(__NR_fstat, newfd, (long)&st) == 0 &&
            (uint64_t)st.st_dev == src->st_dev && (uint64_t)st.st_ino == src->st_ino) {
            int pick = (dst_idx >= 0) ? dst_idx : ((free_idx >= 0) ? free_idx : lru);
            if (pick != src_idx) {
                struct ovl_dir_slot *dst = &g_ovl_dirs[pick];
                __atomic_store_n(&dst->in_use, 0, __ATOMIC_RELEASE);
                ovl_dir_free_buf(dst);
                dst->fd = newfd;
                dst->st_dev = src->st_dev;
                dst->st_ino = src->st_ino;
                dst->ovl_id = src->ovl_id;
                dst->ovl_gen = src->ovl_gen;
                dst->rel_len = src->rel_len;
                memcpy(dst->rel, src->rel, (size_t)src->rel_len + 1);
                dst->last_use = ++g_ovl_dir_tick;
                if (src->buf && src->buf_len > 0) {
                    long m = sc6(__NR_mmap, 0, (long)src->buf_cap, PROT_READ | PROT_WRITE,
                                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
                    if (!(m < 0 && m > -4096)) {
                        memcpy((void *)m, src->buf, src->buf_len);
                        dst->buf_len = src->buf_len;
                        dst->cursor = src->cursor;
                        __atomic_store_n(&dst->buf_cap, src->buf_cap, __ATOMIC_RELEASE);
                        __atomic_store_n(&dst->buf, (uint8_t *)m, __ATOMIC_RELEASE);
                    }
                }
                __atomic_store_n(&g_ovl_dir_used, 1, __ATOMIC_RELEASE);
                __atomic_store_n(&dst->in_use, 1, __ATOMIC_RELEASE);
            }
        }
    }
    ovl_lock_release(&g_ovl_dir_lock);
}

struct ovl_dir_builder {
    uint8_t  *buf;
    size_t    buf_cap;
    size_t    buf_len;
    uint32_t *htab;
    size_t    htab_cap;
    size_t    nentries;
};

static uint64_t ovl_name_hash(const char *s, size_t n) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < n; i++) {
        h ^= (uint8_t)s[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static int ovl_dir_builder_grow_htab(struct ovl_dir_builder *b) {
    size_t new_cap = b->htab_cap ? (b->htab_cap * 2UL) : 1024UL;
    size_t new_bytes = page_up(new_cap * sizeof(uint32_t));
    long m = sc6(__NR_mmap, 0, (long)new_bytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m < 0 && m > -4096) return (int)m;
    uint32_t *nt = (uint32_t *)m;
    size_t mask = new_cap - 1UL;
    if (b->htab) {
        for (size_t i = 0; i < b->htab_cap; i++) {
            uint32_t v = b->htab[i];
            if (v == 0U) continue;
            const struct linux_dirent64 *d = (const struct linux_dirent64 *)(b->buf + (size_t)(v - 1U));
            size_t slot = (size_t)ovl_name_hash(d->d_name, c_strlen(d->d_name)) & mask;
            while (nt[slot] != 0U) slot = (slot + 1UL) & mask;
            nt[slot] = v;
        }
        (void)sc2(__NR_munmap, (long)b->htab, (long)page_up(b->htab_cap * sizeof(uint32_t)));
    }
    b->htab = nt;
    b->htab_cap = new_cap;
    return 0;
}

static int ovl_dir_builder_add(struct ovl_dir_builder *b, uint64_t d_ino, uint8_t d_type,
                               const char *name, size_t nlen) {
    if ((b->nentries + 1UL) * 2UL > b->htab_cap) {
        int rc = ovl_dir_builder_grow_htab(b);
        if (rc < 0) return rc;
    }
    size_t mask = b->htab_cap - 1UL;
    size_t slot = (size_t)ovl_name_hash(name, nlen) & mask;
    while (b->htab[slot] != 0U) {
        const struct linux_dirent64 *ex =
            (const struct linux_dirent64 *)(b->buf + (size_t)(b->htab[slot] - 1U));
        if (c_strncmp(ex->d_name, name, nlen) == 0 && ex->d_name[nlen] == '\0') {
            return 0; /* duplicate shadowed by higher layer */
        }
        slot = (slot + 1UL) & mask;
    }

    size_t reclen = (offsetof(struct linux_dirent64, d_name) + nlen + 1UL + 7UL) & ~7UL;
    if (b->buf_len + reclen > 0x7fffffffUL) return -ENOMEM;
    if (b->buf_len + reclen > b->buf_cap) {
        size_t new_cap = b->buf_cap ? (b->buf_cap * 2UL) : page_up(16384UL);
        while (new_cap < b->buf_len + reclen) new_cap *= 2UL;
        long m = sc6(__NR_mmap, 0, (long)new_cap, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (m < 0 && m > -4096) return (int)m;
        if (b->buf) {
            if (b->buf_len > 0) memcpy((void *)m, b->buf, b->buf_len);
            (void)sc2(__NR_munmap, (long)b->buf, (long)b->buf_cap);
        }
        b->buf = (uint8_t *)m;
        b->buf_cap = new_cap;
    }

    size_t off = b->buf_len;
    memset(b->buf + off, 0, reclen);
    struct linux_dirent64 *rec = (struct linux_dirent64 *)(b->buf + off);
    rec->d_ino = d_ino;
    rec->d_off = (int64_t)(b->nentries + 1UL);
    rec->d_reclen = (uint16_t)reclen;
    rec->d_type = d_type;
    memcpy(rec->d_name, name, nlen + 1UL);

    b->htab[slot] = (uint32_t)(off + 1UL);
    b->buf_len += reclen;
    b->nentries++;
    return 0;
}

static int __attribute__((noinline)) ovl_build_dir_stream(
    struct ovl_dir_slot *s, struct scratch_slot *os) {
    int has_upper = 0, nlowers = 0;
    int rc = ovl_slot_meta(s->ovl_id, s->ovl_gen, &has_upper, &nlowers);
    if (rc < 0) return rc;

    struct ovl_dir_builder b;
    memset(&b, 0, sizeof(b));

    rc = ovl_dir_builder_add(&b, s->st_ino ? s->st_ino : 1ULL, DT_DIR, ".", 1);
    if (rc == 0) rc = ovl_dir_builder_add(&b, s->st_ino ? s->st_ino : 2ULL, DT_DIR, "..", 2);
    if (rc < 0) goto fail;

    /* 1. Emit entries from upper layer first (highest priority, never filtered by whiteouts). */
    if (has_upper) {
        int ufd = ovl_layer_open_dir_rel(s->ovl_id, s->ovl_gen, 0, s->rel, s->rel_len, os->p1, PATH_MAX_LEN);
        if (ufd >= 0) {
            for (;;) {
                long n = sc3(__NR_getdents64, ufd, (long)os->rem, PATH_MAX_LEN);
                if (n <= 0) break;
                for (long pos = 0; pos < n; ) {
                    struct linux_dirent64 *d = (struct linux_dirent64 *)(os->rem + pos);
                    if (d->d_reclen == 0) break;
                    size_t nl = c_strlen(d->d_name);
                    rc = ovl_dir_builder_add(&b, d->d_ino, d->d_type, d->d_name, nl);
                    if (rc < 0) { (void)sc1(__NR_close, ufd); goto fail; }
                    pos += d->d_reclen;
                }
            }
            (void)sc1(__NR_close, ufd);
        }
    }

    /* 2. Emit entries from lower[0..nlowers-1] unless this directory (or an ancestor) is opaque. */
    int blk = ovl_lower_blocked_at(s->ovl_id, s->ovl_gen, s->rel, s->rel_len, 1, 1, os->p1, os->p2);
    if (blk < 0) { rc = blk; goto fail; }
    if (blk == 0) {
        int wh_dfd = -1;
        if (has_upper &&
            ovl_fmt_wh(s->ovl_id, s->ovl_gen, s->rel, s->rel_len, 'd', os->p2, PATH_MAX_LEN) >= 0) {
            wh_dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)os->p2,
                              O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
        }
        for (int k = 0; k < nlowers; k++) {
            int lfd = ovl_layer_open_dir_rel(s->ovl_id, s->ovl_gen, k + 1, s->rel, s->rel_len,
                                             os->p1, PATH_MAX_LEN);
            if (lfd < 0) {
                if (lfd == -ENOTDIR) break; /* non-dir/symlink shadows deeper lowers */
                continue;
            }
            for (;;) {
                long n = sc3(__NR_getdents64, lfd, (long)os->rem, PATH_MAX_LEN);
                if (n <= 0) break;
                for (long pos = 0; pos < n; ) {
                    struct linux_dirent64 *d = (struct linux_dirent64 *)(os->rem + pos);
                    if (d->d_reclen == 0) break;
                    const char *nm = d->d_name;
                    size_t nl = c_strlen(nm);
                    int whited = 0;
                    if (wh_dfd >= 0 && nl <= 253 &&
                        !(nm[0] == '.' && (nm[1] == '\0' || (nm[1] == '.' && nm[2] == '\0')))) {
                        os->vpath[0] = 'w'; os->vpath[1] = '_';
                        memcpy(os->vpath + 2, nm, nl + 1);
                        struct stat wst;
                        if (sc4(__NR_newfstatat, wh_dfd, (long)os->vpath, (long)&wst, AT_SYMLINK_NOFOLLOW) == 0) {
                            whited = 1;
                        }
                    }
                    if (!whited) {
                        rc = ovl_dir_builder_add(&b, d->d_ino, d->d_type, nm, nl);
                        if (rc < 0) {
                            (void)sc1(__NR_close, lfd);
                            if (wh_dfd >= 0) (void)sc1(__NR_close, wh_dfd);
                            goto fail;
                        }
                    }
                    pos += d->d_reclen;
                }
            }
            (void)sc1(__NR_close, lfd);
        }
        if (wh_dfd >= 0) (void)sc1(__NR_close, wh_dfd);
    }

    if (b.htab) {
        (void)sc2(__NR_munmap, (long)b.htab, (long)page_up(b.htab_cap * sizeof(uint32_t)));
    }
    ovl_dir_free_buf(s);
    s->buf_len = b.buf_len;
    s->cursor = 0;
    __atomic_store_n(&s->buf_cap, b.buf_cap, __ATOMIC_RELEASE);
    __atomic_store_n(&s->buf, b.buf, __ATOMIC_RELEASE);
    return 0;

fail:
    if (b.htab) (void)sc2(__NR_munmap, (long)b.htab, (long)page_up(b.htab_cap * sizeof(uint32_t)));
    if (b.buf) (void)sc2(__NR_munmap, (long)b.buf, (long)b.buf_cap);
    return rc;
}

static long __attribute__((noinline)) ovl_handle_getdents64(int fd, void *dirp, size_t count) {
    if (fd < 0) return -EBADF;
    ovl_lock_acquire(&g_ovl_dir_lock);
    int idx = -1;
    for (int i = 0; i < OVL_DIR_SLOTS; i++) {
        if (g_ovl_dirs[i].in_use && g_ovl_dirs[i].fd == fd) { idx = i; break; }
    }
    if (idx < 0) {
        ovl_lock_release(&g_ovl_dir_lock);
        return sc3(__NR_getdents64, fd, (long)dirp, (long)count);
    }

    struct ovl_dir_slot *s = &g_ovl_dirs[idx];
    struct stat st;
    if (sc2(__NR_fstat, fd, (long)&st) != 0 ||
        (uint64_t)st.st_dev != s->st_dev || (uint64_t)st.st_ino != s->st_ino ||
        ovl_slot_gen(s->ovl_id) != s->ovl_gen) {
        /* Stale or reused fd (or unmounted overlay): evict and forward natively. */
        ovl_dir_free_buf(s);
        s->in_use = 0;
        ovl_lock_release(&g_ovl_dir_lock);
        return sc3(__NR_getdents64, fd, (long)dirp, (long)count);
    }
    if (!dirp && count > 0) {
        ovl_lock_release(&g_ovl_dir_lock);
        return -EFAULT;
    }

    s->last_use = ++g_ovl_dir_tick;
    long cur_pos = sc3(__NR_lseek, fd, 0, SEEK_CUR);
    if (cur_pos == 0 || !s->buf) {
        int sidx = ovl_scratch_acquire();
        if (sidx < 0) {
            ovl_lock_release(&g_ovl_dir_lock);
            return -ENOMEM;
        }
        struct scratch_slot *os = &g_scratch_pool[sidx];
        int brc = ovl_build_dir_stream(s, os);
        if (brc < 0) {
            scratch_release(sidx);
            ovl_lock_release(&g_ovl_dir_lock);
            return brc;
        }
        /* Advance kernel f_pos off 0 so subsequent calls know rewinddir() has NOT been called. */
        if (cur_pos == 0) {
            (void)sc3(__NR_getdents64, fd, (long)os->rem, PATH_MAX_LEN);
        }
        scratch_release(sidx);
    }

    if (s->cursor >= s->buf_len) {
        ovl_lock_release(&g_ovl_dir_lock);
        return 0;
    }
    const struct linux_dirent64 *first = (const struct linux_dirent64 *)(s->buf + s->cursor);
    if (first->d_reclen == 0 || (size_t)first->d_reclen > count) {
        ovl_lock_release(&g_ovl_dir_lock);
        return -EINVAL;
    }

    size_t written = 0;
    while (s->cursor < s->buf_len) {
        const struct linux_dirent64 *rec = (const struct linux_dirent64 *)(s->buf + s->cursor);
        if (rec->d_reclen == 0 || written + (size_t)rec->d_reclen > count) break;
        memcpy((uint8_t *)dirp + written, rec, (size_t)rec->d_reclen);
        written += (size_t)rec->d_reclen;
        s->cursor += (size_t)rec->d_reclen;
    }
    ovl_lock_release(&g_ovl_dir_lock);
    return (long)written;
}

#else /* !JANUX_ENABLE_DYN_MOUNT */

static inline long ovl_prepare_open(const char *v, long f, long m, char *h, size_t sz, int *fd_out) {
    (void)v; (void)f; (void)m; (void)h; (void)sz; if (fd_out) *fd_out = -1; return 0;
}
static inline long ovl_prepare_mutate_existing(const char *v, int sd, char *h, size_t sz) {
    (void)v; (void)sd; (void)h; (void)sz; return 0;
}
static inline long ovl_handle_mkdir(const char *v, long m) { (void)v; (void)m; return 1; }
static inline long ovl_handle_unlink(const char *v, int rd) { (void)v; (void)rd; return 1; }
static inline long ovl_handle_create_node(const char *v, int s, const char *t, long m, long d) {
    (void)v; (void)s; (void)t; (void)m; (void)d; return 1;
}
static inline long ovl_handle_link(const char *sv, const char *dv, long f, char *sh, size_t ssz, char *dh, size_t dsz) {
    (void)sv; (void)dv; (void)f; (void)sh; (void)ssz; (void)dh; (void)dsz; return 1;
}
static inline long ovl_handle_rename(const char *sv, const char *dv, unsigned long f) {
    (void)sv; (void)dv; (void)f; return 1;
}
static inline void ovl_on_open_fd(int fd, const char *v) { (void)fd; (void)v; }
static inline void ovl_dir_dup(int o, int n) { (void)o; (void)n; }
static inline long ovl_handle_getdents64(int fd, void *d, size_t c) {
    return sc3(__NR_getdents64, fd, (long)d, (long)c);
}

#endif /* JANUX_ENABLE_DYN_MOUNT */
