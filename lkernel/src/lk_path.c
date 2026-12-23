/* Included by lkernel/lkernel.c (Unity Build).
 * Virtual root, bind mounts (-b), symlink-jailing path resolver, and host/guest path mapping.
 */

static int find_bind_by_guest(const char *vpath) {
    int best = -1;
    size_t best_len = 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len > best_len &&
            path_prefix_match(vpath, g_binds[i].guest, g_binds[i].guest_len)) {
            best = i;
            best_len = g_binds[i].guest_len;
        }
    }
    return best;
}

static int is_proc_self_exe(const char *vpath) {
    if (c_strncmp(vpath, "/proc/", 6) != 0) return 0;
    const char *p = vpath + 6;
    if (c_strncmp(p, "self/", 5) == 0) {
        p += 5;
    } else if (c_strncmp(p, "thread-self/", 12) == 0) {
        p += 12;
    } else {
        long pid = 0;
        if (*p < '0' || *p > '9') return 0;
        while (*p >= '0' && *p <= '9') {
            if (pid > 100000000L) return 0;
            pid = pid * 10 + (*p++ - '0');
        }
        if (*p != '/' || pid != sc0(__NR_getpid)) return 0;
        p++;
    }
    if (c_strcmp(p, "exe") == 0) return 1;
    if (c_strncmp(p, "task/", 5) == 0) {
        p += 5;
        if (*p < '0' || *p > '9') return 0;
        while (*p >= '0' && *p <= '9') p++;
        return c_strcmp(p, "/exe") == 0;
    }
    return 0;
}

/* Returns -1 if s has any ".." component, else count of non-"." components clamped to 2. */
static int tail_child_depth(const char *s) {
    int depth = 0;
    while (*s) {
        while (*s == '/') s++;
        if (!*s) break;
        const char *st = s;
        while (*s && *s != '/') s++;
        size_t cl = (size_t)(s - st);
        if (cl == 2 && st[0] == '.' && st[1] == '.') return -1;
        if (!(cl == 1 && st[0] == '.') && depth < 2) depth++;
    }
    return depth;
}

static int has_child_bind(const char *vpath, size_t vlen) {
    if (g_nbinds == 0 || vlen >= g_max_bind_guest_len) return 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len > vlen && path_prefix_match(g_binds[i].guest, vpath, vlen)) {
            return 1;
        }
    }
    return 0;
}

static int tail_has_dotdot(const char *s) {
    while (*s) {
        while (*s == '/') s++;
        if (s[0] == '.' && s[1] == '.' && (s[2] == '\0' || s[2] == '/')) return 1;
        while (*s && *s != '/') s++;
    }
    return 0;
}

static int is_host_passthrough_nobind(const char *vpath) {
    if (vpath[0] != '/') return 0;
    if (vpath[1] == 'p' && (c_strcmp(vpath, "/proc") == 0 || c_strncmp(vpath, "/proc/", 6) == 0)) return 1;
    if (vpath[1] == 's' && (c_strcmp(vpath, "/sys") == 0 || c_strncmp(vpath, "/sys/", 5) == 0)) return 1;
    if (vpath[1] == 'd') {
        if (c_strcmp(vpath, "/dev/shm") == 0 || c_strncmp(vpath, "/dev/shm/", 9) == 0) return 0;
        if (c_strcmp(vpath, "/dev") == 0 || c_strncmp(vpath, "/dev/", 5) == 0) return 1;
    }
    return 0;
}

static int map_vpath_to_host(const char *vpath, size_t vlen, char *out, size_t out_sz, int *is_pass_out) {
    int bi = find_bind_by_guest(vpath);
    if (vinput_is_enabled() && bi >= 0 && g_binds[bi].guest_len == 13 &&
        c_strcmp(g_binds[bi].guest, "/sys/dev/char") == 0 &&
        vlen > 14 && vpath[13] == '/' &&
        !vinput_is_sys_dev_char_entry(vpath + 14)) {
        /* Let non-gamepad /sys/dev/char/<maj>:<min> (DRM, PTY, etc.) fall back to host passthrough */
        bi = -1;
    }
    if (bi >= 0) {
        if (is_pass_out) *is_pass_out = 0;
        const char *rest = vpath + g_binds[bi].guest_len;
        size_t hlen = g_binds[bi].host_len;
        size_t rlen = vlen - g_binds[bi].guest_len;
        if (hlen == 1 && g_binds[bi].host[0] == '/' && rlen > 0) {
            if (rlen + 1 > out_sz) return -ENAMETOOLONG;
            memcpy(out, rest, rlen + 1);
            return 0;
        }
        if (hlen + rlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, g_binds[bi].host, hlen);
        memcpy(out + hlen, rest, rlen + 1);
        return 0;
    }
    if (is_host_passthrough_nobind(vpath)) {
        if (is_pass_out) *is_pass_out = 1;
        if (vlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, vpath, vlen + 1);
        return 0;
    }
    if (is_pass_out) *is_pass_out = 0;
    if (g_rootfs_len == 1 && g_rootfs[0] == '/') {
        if (vlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, vpath, vlen + 1);
        return 0;
    }
    if (vlen == 1 && vpath[0] == '/') {
        if (g_rootfs_len + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, g_rootfs, g_rootfs_len + 1);
        return 0;
    }
    if (g_rootfs_len + vlen + 1 > out_sz) return -ENAMETOOLONG;
    memcpy(out, g_rootfs, g_rootfs_len);
    memcpy(out + g_rootfs_len, vpath, vlen + 1);
    return 0;
}

static int strip_rootfs_prefix(const char *host, char *out, size_t out_sz) {
    /* Pick the longest matching host prefix among bind mounts and rootfs */
    int best_bind = -1;
    size_t best_len = 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].host_len > best_len &&
            path_prefix_match(host, g_binds[i].host, g_binds[i].host_len)) {
            best_bind = i;
            best_len = g_binds[i].host_len;
        }
    }
    if (best_bind >= 0 && best_len >= g_rootfs_len) {
        const char *rest = host + g_binds[best_bind].host_len;
        if (*rest == '/' && g_binds[best_bind].host_len == 1) rest = host;
        size_t rlen = c_strlen(rest);
        if (g_binds[best_bind].guest_len + rlen + 1 > out_sz) return -ERANGE;
        memcpy(out, g_binds[best_bind].guest, g_binds[best_bind].guest_len);
        memcpy(out + g_binds[best_bind].guest_len, rest, rlen + 1);
        return 1;
    }
    if (path_prefix_match(host, g_rootfs, g_rootfs_len)) {
        const char *rest = (g_rootfs_len == 1) ? host : (host + g_rootfs_len);
        if (*rest == '\0') {
            if (out_sz < 2) return -ERANGE;
            out[0] = '/';
            out[1] = '\0';
            return 1;
        }
        size_t len = c_strlen(rest);
        if (len + 1 > out_sz) return -ERANGE;
        memcpy(out, rest, len + 1);
        return 1;
    }
    if (best_bind >= 0) {
        const char *rest = host + g_binds[best_bind].host_len;
        if (g_binds[best_bind].host_len == 1) rest = host;
        size_t rlen = c_strlen(rest);
        if (g_binds[best_bind].guest_len + rlen + 1 > out_sz) return -ERANGE;
        memcpy(out, g_binds[best_bind].guest, g_binds[best_bind].guest_len);
        memcpy(out + g_binds[best_bind].guest_len, rest, rlen + 1);
        return 1;
    }
    return 0;
}

static int __attribute__((noinline)) get_base_vpath(int dirfd, char *vpath, size_t vpath_sz,
                                                    char *host_base, size_t host_base_sz) {
    if (dirfd == AT_FDCWD) {
        long r = sc2(__NR_getcwd, (long)host_base, (long)host_base_sz);
        if (r < 0) return (int)r;
    } else {
        if (dirfd < 0) return -EBADF;
        char fd_path[64];
        fmt_proc_fd(fd_path, dirfd);
        long r = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_base, (long)(host_base_sz - 1));
        if (r < 0) return (int)r;
        host_base[r] = '\0';
    }
    int stripped = strip_rootfs_prefix(host_base, vpath, vpath_sz);
    if (stripped < 0) return stripped;
    if (stripped == 1) return 0;
    size_t hlen = c_strlen(host_base);
    if (hlen + 1 > vpath_sz) return -ENAMETOOLONG;
    memcpy(vpath, host_base, hlen + 1);
    return 0;
}

/*
 * Resolve (dirfd, guest_path) inside the virtual root, following symlinks in userspace
 * so absolute symlinks (e.g., /lib64/ld-linux-x86-64.so.2 -> /usr/lib/...) stay jailed.
 * flags: RP_FOLLOW (follow final symlink), RP_EXIST (target must exist; fast-fail ENOENT).
 * Writes host path to host_out (and optionally normalized virtual path to vpath_out).
 */
static int __attribute__((noinline)) resolve_guest_path_bufs(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    char *vpath, char *rem, char *target) {
    if (!guest_path) return -EFAULT;
    if (guest_path[0] == '\0') {
        if (host_sz < 1) return -ENAMETOOLONG;
        host_out[0] = '\0';
        if (vpath_out && vpath_out_sz > 0) vpath_out[0] = '\0';
        return 0;
    }

    int follow_last = (flags & RP_FOLLOW) != 0;
    int must_exist = (flags & RP_EXIST) != 0;

    size_t rlen = c_strlen(guest_path);
    if (rlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
    memcpy(rem, guest_path, rlen + 1);

    uint32_t cur_gen = __atomic_load_n(&g_nix_cache_gen, __ATOMIC_ACQUIRE);
    int nix_ok = (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) == cur_gen);
    size_t immut_root_len = 0;
    uint64_t vhash = NIX_FNV_OFFSET;

    if (rem[0] == '/') {
        vpath[0] = '/';
        vpath[1] = '\0';
    } else {
        int rc = get_base_vpath(dirfd, vpath, PATH_MAX_LEN, host_out, host_sz);
        if (rc < 0) return rc;
        if (nix_ok && c_strncmp(vpath, "/nix/store/", 11) == 0 && vpath[11] != '\0') {
            size_t eend = 11;
            while (vpath[eend] && vpath[eend] != '/') eend++;
            uint64_t rh = nix_hash_step(NIX_FNV_OFFSET, vpath, eend);
            if (nix_cache_get_h(cur_gen, vpath, eend, rh) == NC_IMMUT_ROOT) {
                immut_root_len = eend;
                vhash = nix_hash_step(rh, vpath + eend, c_strlen(vpath + eend));
            }
        }
    }

    size_t vlen = c_strlen(vpath);
    int symlinks = 0;
    int nix_dir_seen = 0;
    int host_valid = 0;
    uint8_t parent_ck = NC_EMPTY;
    size_t off = 0;

    while (rem[off]) {
        /* Fast skip verified /nix/store/<readonly-entry> root (3 components, 0 syscalls) */
        if (vlen == 1 && off == 0 && nix_ok && c_strncmp(rem, "/nix/store/", 11) == 0 &&
            rem[11] != '\0' && rem[11] != '/') {
            size_t eend = 11;
            while (rem[eend] && rem[eend] != '/') eend++;
            size_t elen = eend - 11;
            if (!((elen == 1 && rem[11] == '.') || (elen == 2 && rem[11] == '.' && rem[12] == '.'))) {
                uint64_t rh = nix_hash_step(NIX_FNV_OFFSET, rem, eend);
                if (nix_cache_get_h(cur_gen, rem, eend, rh) == NC_IMMUT_ROOT) {
                    memcpy(vpath, rem, eend);
                    vpath[eend] = '\0';
                    vlen = eend;
                    off = eend;
                    immut_root_len = eend;
                    vhash = rh;
                    parent_ck = NC_IMMUT_ROOT;
                    host_valid = 0;
                    continue;
                }
            }
        }

        while (rem[off] == '/') off++;
        if (!rem[off]) break;

        size_t comp_start = off;
        while (rem[off] && rem[off] != '/') off++;
        size_t comp_len = off - comp_start;

        int trailing_slash = (rem[off] == '/');
        size_t next_off = off;
        while (rem[next_off] == '/') next_off++;
        int is_last = (rem[next_off] == '\0');

        if (comp_len == 1 && rem[comp_start] == '.') {
            continue;
        }
        if (comp_len == 2 && rem[comp_start] == '.' && rem[comp_start + 1] == '.') {
            if (vlen > 1) {
                while (vlen > 1 && vpath[vlen - 1] != '/') vlen--;
                if (vlen > 1) vlen--;
                vpath[vlen] = '\0';
                host_valid = 0;
                parent_ck = NC_EMPTY;
                if (immut_root_len) {
                    if (vlen < immut_root_len) immut_root_len = 0;
                    else vhash = nix_hash_step(NIX_FNV_OFFSET, vpath, vlen);
                }
            }
            continue;
        }

        size_t prev_vlen = vlen;
        uint64_t prev_vhash = vhash;
        if (vlen > 1) {
            if (vlen + 1 >= PATH_MAX_LEN) return -ENAMETOOLONG;
            vpath[vlen++] = '/';
        }
        if (vlen + comp_len >= PATH_MAX_LEN) return -ENAMETOOLONG;
        memcpy(vpath + vlen, rem + comp_start, comp_len);
        vlen += comp_len;
        vpath[vlen] = '\0';
        host_valid = 0;
        if (immut_root_len) vhash = nix_hash_step(vhash, vpath + prev_vlen, vlen - prev_vlen);

        int should_follow = (!is_last) || trailing_slash || follow_last;
        if (!should_follow) continue;

        int self_exe = g_guest_exe[0] && is_proc_self_exe(vpath);
        if (!self_exe && immut_root_len) {
            uint8_t ck = nix_cache_get_h(cur_gen, vpath, vlen, vhash);
            if (ck == NC_NONLINK || ck == NC_NONEMPTY_DIR) {
                parent_ck = ck;
                continue;
            }
            if (ck == NC_EMPTY_DIR) {
                if (!is_last) {
                    int td = tail_child_depth(rem + off);
                    if (td >= 2 || (td == 1 && must_exist)) return -ENOENT;
                }
                parent_ck = ck;
                continue;
            }
            if (ck == NC_ENOENT) {
                if (!tail_has_dotdot(rem + off) && (!is_last || must_exist)) return -ENOENT;
                continue;
            }
        }

        long tlen;
        if (self_exe) {
            tlen = (long)c_strlen(g_guest_exe);
            if ((size_t)tlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
            memcpy(target, g_guest_exe, (size_t)tlen);
        } else {
            int is_pass = 0;
            int rc = map_vpath_to_host(vpath, vlen, host_out, host_sz, &is_pass);
            if (rc < 0) return rc;
            host_valid = 1;
            if (is_pass) continue;
            tlen = sc4(__NR_readlinkat, AT_FDCWD, (long)host_out, (long)target, PATH_MAX_LEN - 1);
        }

        if (tlen >= 0) {
            if (++symlinks > MAX_SYMLINKS) return -ELOOP;
            target[tlen] = '\0';

            const char *tail = rem + off;
            size_t tail_len = c_strlen(tail);
            if ((size_t)tlen + tail_len + 1 >= PATH_MAX_LEN) return -ENAMETOOLONG;

            c_memmove(rem + tlen, tail, tail_len + 1);
            memcpy(rem, target, (size_t)tlen);
            off = 0;
            host_valid = 0;
            immut_root_len = 0;
            parent_ck = NC_EMPTY;
            nix_dir_seen = 0;

            if (target[0] == '/') {
                vpath[0] = '/';
                vpath[1] = '\0';
                vlen = 1;
            } else {
                vlen = prev_vlen;
                vpath[vlen] = '\0';
            }
        } else if (tlen == -EINVAL) {
            if (immut_root_len) {
                if (!is_last) {
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_NONLINK);
                    parent_ck = NC_NONLINK;
                }
            } else if (!nix_ok) {
                if (vlen == 4 && c_strcmp(vpath, "/nix") == 0) {
                    nix_dir_seen = 1;
                } else if (vlen == 10 && nix_dir_seen && c_strcmp(vpath, "/nix/store") == 0 &&
                           !has_child_bind("/nix", 4) && !has_child_bind("/nix/store", 10)) {
                    size_t hl = c_strlen(host_out);
                    if (hl > 0 && hl < sizeof(g_nix_host)) {
                        memcpy(g_nix_host, host_out, hl + 1);
                        g_nix_host_len = hl;
                        __atomic_store_n(&g_nix_store_ok_gen, cur_gen, __ATOMIC_RELEASE);
                        nix_ok = 1;
                    }
                }
            } else if (vlen > 11 && c_strncmp(vpath, "/nix/store/", 11) == 0) {
                int has_sub = 0;
                for (size_t k = 11; k < vlen; k++) {
                    if (vpath[k] == '/') { has_sub = 1; break; }
                }
                if (!has_sub && is_readonly_dir_host(host_out)) {
                    vhash = nix_hash_step(NIX_FNV_OFFSET, vpath, vlen);
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_IMMUT_ROOT);
                    immut_root_len = vlen;
                    parent_ck = NC_IMMUT_ROOT;
                }
            }
        } else if (tlen == -ENOENT || tlen == -ENOTDIR) {
            if (immut_root_len && tlen == -ENOENT) {
                int parent_empty = 0;
                if (parent_ck == NC_NONLINK && prev_vlen > immut_root_len) {
                    size_t hlen = c_strlen(host_out);
                    size_t ctail = vlen - prev_vlen;
                    if (hlen > ctail && host_out[hlen - ctail] == '/') {
                        host_out[hlen - ctail] = '\0';
                        parent_empty = is_empty_readonly_dir_host(host_out);
                        host_out[hlen - ctail] = '/';
                        nix_cache_put_h(cur_gen, vpath, prev_vlen, prev_vhash,
                                        parent_empty ? NC_EMPTY_DIR : NC_NONEMPTY_DIR);
                    }
                }
                if (!parent_empty) nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_ENOENT);
            }
            if (!has_child_bind(vpath, vlen) && !tail_has_dotdot(rem + off)) {
                if (!is_last || tlen == -ENOTDIR || must_exist) return (int)tlen;
            }
        }
    }

    if (vpath_out) {
        if (vlen + 1 > vpath_out_sz) return -ENAMETOOLONG;
        memcpy(vpath_out, vpath, vlen + 1);
    }
    return host_valid ? 0 : map_vpath_to_host(vpath, vlen, host_out, host_sz, NULL);
}

static int __attribute__((noinline)) resolve_guest_path_stack_fallback(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz) {
    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    char target[PATH_MAX_LEN];
    return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                   vpath_out, vpath_out_sz, vpath, rem, target);
}

static int __attribute__((noinline)) resolve_guest_path_slot(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    struct scratch_slot *sc) {
    if (sc) {
        return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                       vpath_out, vpath_out_sz,
                                       sc->vpath, sc->rem, sc->target);
    }
    int idx = scratch_acquire();
    if (__builtin_expect(idx >= 0, 1)) {
        struct scratch_slot *s = &g_scratch_pool[idx];
        int rc = resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                         vpath_out, vpath_out_sz,
                                         s->vpath, s->rem, s->target);
        scratch_release(idx);
        return rc;
    }
    return resolve_guest_path_stack_fallback(dirfd, guest_path, flags, host_out, host_sz,
                                             vpath_out, vpath_out_sz);
}

static int resolve_guest_path(int dirfd, const char *guest_path, int flags,
                              char *host_out, size_t host_sz,
                              char *vpath_out, size_t vpath_out_sz) {
    return resolve_guest_path_slot(dirfd, guest_path, flags, host_out, host_sz,
                                   vpath_out, vpath_out_sz, NULL);
}

static long canonicalize_path(const char *arg, int open_flags, char *out, size_t out_sz) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)arg, open_flags | O_CLOEXEC, 0);
    if (fd < 0) return fd;

    char fd_path[64];
    fmt_proc_fd(fd_path, fd);

    long r = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)out, (long)(out_sz - 1));
    sc1(__NR_close, fd);
    if (r <= 0) return r < 0 ? r : -ENOENT;
    while (r > 1 && out[r - 1] == '/') r--;
    out[r] = '\0';
    return r;
}

static void add_bind_mount(const char *spec) {
    if (g_nbinds >= MAX_BINDS) die("too many -b bind mounts (max 128)", 0);
    const char *colon = spec;
    while (*colon && *colon != ':') colon++;
    char host_raw[PATH_MAX_LEN];
    const char *guest_raw;
    if (*colon == ':') {
        size_t hl = (size_t)(colon - spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b host path", 0);
        memcpy(host_raw, spec, hl);
        host_raw[hl] = '\0';
        guest_raw = colon + 1;
    } else {
        size_t hl = c_strlen(spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b path", 0);
        memcpy(host_raw, spec, hl + 1);
        guest_raw = spec;
    }
    size_t gl = c_strlen(guest_raw);
    if (gl == 0 || guest_raw[0] != '/' || gl >= PATH_MAX_LEN) die("invalid -b guest path (must be absolute)", 0);
    while (gl > 1 && guest_raw[gl - 1] == '/') gl--;
    if (gl == 1) die("invalid -b guest path (cannot bind /)", 0);

    struct bind_mount *bm = &g_binds[g_nbinds];
    long r = canonicalize_path(host_raw, O_PATH, bm->host, sizeof(bm->host));
    if (r > 0) {
        bm->host_len = (size_t)r;
    } else {
        /* Host target may not exist or lack permission yet (e.g. /sdcard before grant); keep raw path */
        size_t hl = c_strlen(host_raw);
        while (hl > 1 && host_raw[hl - 1] == '/') hl--;
        memcpy(bm->host, host_raw, hl);
        bm->host[hl] = '\0';
        bm->host_len = hl;
    }
    memcpy(bm->guest, guest_raw, gl);
    bm->guest[gl] = '\0';
    bm->guest_len = gl;
    if (gl > g_max_bind_guest_len) g_max_bind_guest_len = gl;
    g_nbinds++;
}
