/* Included by janux/janux.c (Unity Build).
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
    if (__builtin_expect(dyn_mnt_active(), 0)) return dmnt_has_child(vpath, vlen, 0);
    if (g_nbinds == 0 || vlen >= g_max_bind_guest_len) return 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len > vlen && path_prefix_match(g_binds[i].guest, vpath, vlen)) {
            return 1;
        }
    }
    return 0;
}

static int nix_entry_has_bind(const char *vpath, size_t eend) {
    if (__builtin_expect(dyn_mnt_active(), 0)) return dmnt_has_child(vpath, eend, 1);
    if (g_nbinds == 0 || eend > g_max_bind_guest_len) return 0;
    for (int i = 0; i < g_nbinds; i++) {
        if (g_binds[i].guest_len >= eend && path_prefix_match(g_binds[i].guest, vpath, eend)) {
            return 1;
        }
    }
    return 0;
}

static inline int is_virtual_fs_path(const char *vpath) {
    if (vpath[0] != '/') return 0;
    if (vpath[1] == 'p' && path_prefix_match(vpath, "/proc", 5)) return 1;
    if (vpath[1] == 's' && path_prefix_match(vpath, "/sys", 4)) return 1;
    if (vpath[1] == 'd' && path_prefix_match(vpath, "/dev", 4)) return 1;
    return 0;
}

static inline int is_nix_store_path(const char *vpath) {
    if (vpath[0] != '/' || vpath[1] != 'n') return 0;
    return c_strcmp(vpath, "/nix") == 0 || path_prefix_match(vpath, "/nix/store", 10);
}

static inline int build_rootfs_host_path(const char *vpath, size_t vlen, char *out, size_t out_sz) {
    if (g_rootfs_len == 1 && g_rootfs[0] == '/') {
        if (vlen + 1 > out_sz) return -ENAMETOOLONG;
        memcpy(out, vpath, vlen);
        out[vlen] = '\0';
        return (int)vlen;
    }
    if (g_rootfs_len + vlen + 1 > out_sz) return -ENAMETOOLONG;
    memcpy(out, g_rootfs, g_rootfs_len);
    memcpy(out + g_rootfs_len, vpath, vlen);
    out[g_rootfs_len + vlen] = '\0';
    return (int)(g_rootfs_len + vlen);
}

/* Cold path: record leaf ENOENT (and empty readonly parent dir) when RP_DEFER_LEAF skips readlinkat. */
static void __attribute__((noinline)) nix_cache_note_enoent(char *host_path) {
    uint32_t cur_gen = __atomic_load_n(&g_nix_cache_gen, __ATOMIC_ACQUIRE);
    if (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) != cur_gen) return;
    if (g_nix_host_len <= 1 || !path_prefix_match(host_path, g_nix_host, g_nix_host_len)) return;

    const char *rest = host_path + g_nix_host_len;
    if (rest[0] != '/' || rest[1] == '\0') return;
    size_t rlen = c_strlen(rest);
    if (10 + rlen > NIX_CACHE_KEY_MAX) return;

    char vp[NIX_CACHE_KEY_MAX + 1];
    memcpy(vp, "/nix/store", 10);
    memcpy(vp + 10, rest, rlen + 1);
    size_t vlen = 10 + rlen;

    size_t eend = 11;
    while (eend < vlen && vp[eend] != '/') eend++;
    if (eend >= vlen || nix_entry_has_bind(vp, eend)) return;

    uint64_t rh = nix_hash_step(NIX_FNV_OFFSET, vp, eend);
    if (nix_cache_get_h(cur_gen, vp, eend, rh) != NC_IMMUT_ROOT) return;

    size_t prev_vlen = vlen;
    while (prev_vlen > eend && vp[prev_vlen - 1] != '/') prev_vlen--;
    if (prev_vlen <= eend) return;
    prev_vlen--;

    uint64_t prev_vhash = nix_hash_step(rh, vp + eend, prev_vlen - eend);
    uint64_t vhash = nix_hash_step(prev_vhash, vp + prev_vlen, vlen - prev_vlen);
    int parent_empty = 0;
    if (prev_vlen > eend && nix_cache_get_h(cur_gen, vp, prev_vlen, prev_vhash) == NC_NONLINK) {
        size_t hlen = g_nix_host_len + rlen;
        size_t ctail = vlen - prev_vlen;
        if (hlen > ctail && host_path[hlen - ctail] == '/') {
            host_path[hlen - ctail] = '\0';
            parent_empty = is_empty_readonly_dir_host(host_path);
            host_path[hlen - ctail] = '/';
            nix_cache_put_h(cur_gen, vp, prev_vlen, prev_vhash,
                            parent_empty ? NC_EMPTY_DIR : NC_NONEMPTY_DIR);
        }
    }
    if (!parent_empty) nix_cache_put_h(cur_gen, vp, vlen, vhash, NC_ENOENT);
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
    if (__builtin_expect(dyn_mnt_active(), 0)) {
        return dmnt_map_vpath(vpath, vlen, out, out_sz, is_pass_out, NULL);
    }
    int bi = find_bind_by_guest(vpath);
    if (vdev_has_sys_dev_char_filter() && bi >= 0 && g_binds[bi].guest_len == 13 &&
        c_strcmp(g_binds[bi].guest, "/sys/dev/char") == 0 &&
        vlen > 14 && vpath[13] == '/' &&
        !vdev_is_sys_dev_char_entry(vpath + 14)) {
        /* Let non-virtual /sys/dev/char/<maj>:<min> (DRM, PTY, etc.) fall back to host passthrough */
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
    if (__builtin_expect(dyn_mnt_active(), 0)) return dmnt_strip_prefix(host, out, out_sz);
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
        if (__builtin_expect(dyn_mnt_active(), 0) &&
            dmnt_cwd_lookup(host_base, vpath, vpath_sz)) {
            return 0;
        }
    } else {
        if (dirfd < 0) return -EBADF;
        char fd_path[64];
        fmt_proc_fd(fd_path, dirfd);
        long r = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_base, (long)(host_base_sz - 1));
        if (r < 0) return (int)r;
        host_base[r] = '\0';
        if (__builtin_expect(dyn_mnt_active(), 0) &&
            dmnt_dfd_lookup(dirfd, host_base, vpath, vpath_sz)) {
            return 0;
        }
    }
    int stripped = strip_rootfs_prefix(host_base, vpath, vpath_sz);
    if (stripped < 0) return stripped;
    if (stripped == 1) return 0;
    size_t hlen = c_strlen(host_base);
    if (hlen + 1 > vpath_sz) return -ENAMETOOLONG;
    memcpy(vpath, host_base, hlen + 1);
    return 0;
}

static int static_bind_is_ro(const char *vpath) {
    if (__builtin_expect(!g_has_ro_binds, 1)) return 0;
    if (!vpath || vpath[0] == '\0') return 0;
    int bi = find_bind_by_guest(vpath);
    if (bi < 0) return 0;
    if (vdev_has_sys_dev_char_filter() && g_binds[bi].guest_len == 13 &&
        c_strcmp(g_binds[bi].guest, "/sys/dev/char") == 0 &&
        vpath[13] == '/' && vpath[14] != '\0' &&
        !vdev_is_sys_dev_char_entry(vpath + 14)) {
        return 0;
    }
    return g_binds[bi].rdonly != 0;
}

static inline int vpath_is_ro(const char *vpath, size_t vlen) {
    if (__builtin_expect(dyn_mnt_active(), 0)) return dmnt_is_ro(vpath, vlen);
    return static_bind_is_ro(vpath);
}

static int static_host_bind_is_ro(const char *host) {
    if (__builtin_expect(!g_has_ro_binds, 1)) return 0;
    if (!host || host[0] != '/') return 0;
    int best_ro = 0;
    size_t best_len = 0;
    for (int i = 0; i < g_nbinds; i++) {
        size_t hl = g_binds[i].host_len;
        if (hl == 0 || (hl == 1 && g_binds[i].host[0] == '/')) continue;
        if (hl >= best_len && path_prefix_match(host, g_binds[i].host, hl)) {
            if (hl > best_len) {
                best_len = hl;
                best_ro = g_binds[i].rdonly != 0;
            } else if (g_binds[i].rdonly) {
                best_ro = 1;
            }
        }
    }
    return best_ro;
}

static inline int host_path_is_ro(const char *host, size_t hlen) {
    if (__builtin_expect(dyn_mnt_active(), 0)) return dmnt_host_is_ro(host, hlen);
    return static_host_bind_is_ro(host);
}

static int proc_parse_u31(const char **pp, long *out) {
    const char *t = *pp;
    if (*t < '0' || *t > '9') return 0;
    if (*t == '0' && t[1] >= '0' && t[1] <= '9') return 0;
    long v = 0;
    while (*t >= '0' && *t <= '9') {
        long d = *t++ - '0';
        if (v > (2147483647L - d) / 10L) return 0;
        v = v * 10L + d;
    }
    *pp = t;
    *out = v;
    return 1;
}

static int proc_append_rel_norm(char *buf, size_t buf_sz, size_t *len_io, const char *rel, int *had_dotdot) {
    size_t len = *len_io;
    const char *p = rel;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *cs = p;
        while (*p && *p != '/') p++;
        size_t cl = (size_t)(p - cs);
        if (cl == 1 && cs[0] == '.') continue;
        if (cl == 2 && cs[0] == '.' && cs[1] == '.') {
            if (had_dotdot) *had_dotdot = 1;
            if (len > 1) {
                while (len > 1 && buf[len - 1] != '/') len--;
                if (len > 1) len--;
                buf[len] = '\0';
            }
            continue;
        }
        if (len > 1) {
            if (len + 1 >= buf_sz) return -1;
            buf[len++] = '/';
        }
        if (len + cl >= buf_sz) return -1;
        memcpy(buf + len, cs, cl);
        len += cl;
        buf[len] = '\0';
    }
    *len_io = len;
    return 0;
}

/* Cold path: catch writes via /proc/(self|thread-self|<pid>)[/task/<tid>]/(fd/<N>|cwd|root|map_files/<e>|exe)[/<rel>]
 * targeting a read-only bind or mount, including host-relative '..' escapes and host symlinks. */
static int __attribute__((noinline)) proc_fd_vpath_is_ro(const char *vpath) {
    if (!vpath || c_strncmp(vpath, "/proc/", 6) != 0) return 0;
    const char *t = vpath + 6;
    int is_self = 0;
    long cur_pid = 0, cur_tid = 0;

    if (c_strncmp(t, "self/", 5) == 0) {
        is_self = 1;
        t += 5;
    } else if (c_strncmp(t, "thread-self/", 12) == 0) {
        is_self = 1;
        t += 12;
    } else {
        long pid = 0;
        if (!proc_parse_u31(&t, &pid) || pid <= 0 || *t != '/') return 0;
        t++;
        cur_pid = sc0(__NR_getpid);
        cur_tid = sc0(__NR_gettid);
        if (pid == cur_pid || pid == cur_tid) is_self = 1;
    }

    if (c_strncmp(t, "task/", 5) == 0) {
        t += 5;
        long tid = 0;
        if (!proc_parse_u31(&t, &tid) || tid <= 0 || *t != '/') return 0;
        t++;
        if (is_self) {
            if (cur_tid == 0) cur_tid = sc0(__NR_gettid);
            if (tid != cur_tid) is_self = 0;
        }
    }

    enum { PM_NONE = 0, PM_FD, PM_CWD, PM_ROOT, PM_READLINK_ONLY } kind = PM_NONE;
    long fd = -1;
    const char *entry_end = NULL;

    if (c_strncmp(t, "fd/", 3) == 0) {
        t += 3;
        if (!proc_parse_u31(&t, &fd) || (*t != '\0' && *t != '/')) return 0;
        entry_end = t;
        kind = PM_FD;
    } else if (c_strncmp(t, "cwd", 3) == 0 && (t[3] == '\0' || t[3] == '/')) {
        t += 3;
        entry_end = t;
        kind = PM_CWD;
    } else if (c_strncmp(t, "root", 4) == 0 && (t[4] == '\0' || t[4] == '/')) {
        t += 4;
        entry_end = t;
        kind = PM_ROOT;
    } else if (c_strncmp(t, "map_files/", 10) == 0) {
        t += 10;
        if (*t == '\0' || *t == '/') return 0;
        while (*t && *t != '/') t++;
        entry_end = t;
        kind = PM_READLINK_ONLY;
    } else if (c_strcmp(t, "exe") == 0) {
        t += 3;
        entry_end = t;
        kind = PM_READLINK_ONLY;
    } else {
        return 0;
    }

    char host_base[PATH_MAX_LEN];
    char fd_vp[PATH_MAX_LEN];
    host_base[0] = '\0';
    fd_vp[0] = '\0';
    int check_host_directly = 0;

    if (kind == PM_ROOT) {
        host_base[0] = '/';
        host_base[1] = '\0';
        fd_vp[0] = '/';
        fd_vp[1] = '\0';
        check_host_directly = 1;
    } else if (is_self && (kind == PM_FD || kind == PM_CWD)) {
        int dirfd = (kind == PM_CWD) ? AT_FDCWD : (int)fd;
        if (get_base_vpath(dirfd, fd_vp, sizeof(fd_vp), host_base, sizeof(host_base)) < 0) return 0;
    } else {
        size_t plen = (size_t)(entry_end - vpath);
        if (plen == 0 || plen >= 256) return 0;
        char proc_link[256];
        memcpy(proc_link, vpath, plen);
        proc_link[plen] = '\0';
        long r = sc4(__NR_readlinkat, AT_FDCWD, (long)proc_link, (long)host_base, (long)(sizeof(host_base) - 1));
        if (r <= 0) return 0;
        host_base[r] = '\0';
        if (host_base[0] != '/') return 0;
        int stripped = strip_rootfs_prefix(host_base, fd_vp, sizeof(fd_vp));
        if (stripped < 0) return 0;
        if (stripped == 0) {
            memcpy(fd_vp, host_base, (size_t)r + 1);
        }
        check_host_directly = 1;
    }

    size_t flen = c_strlen(fd_vp);
    if (flen == 0 || fd_vp[0] != '/') return 0;
    int base_is_ro = vpath_is_ro(fd_vp, flen);
    if (base_is_ro) check_host_directly = 1;

    int had_dotdot = 0;
    if (*t == '/') {
        if (proc_append_rel_norm(fd_vp, sizeof(fd_vp), &flen, t, &had_dotdot) < 0) return 0;
    }
    if (vpath_is_ro(fd_vp, flen)) return 1;

    /* Also resolve host_base + rel directly to block '..' escapes above bind roots,
     * host-passthrough writes beneath virtual child mounts, /proc/<pid>/root/<host>, and host symlinks. */
    if (host_base[0] == '/') {
        size_t hlen = c_strlen(host_base);
        if (*t == '/') {
            if (proc_append_rel_norm(host_base, sizeof(host_base), &hlen, t, &had_dotdot) < 0) return 0;
        }
        if ((check_host_directly || had_dotdot) && host_path_is_ro(host_base, hlen)) {
            return 1;
        }
        /* Bounded host symlink chase (reusing fd_vp as link target scratch) to block RW->host-RO symlinks. */
        for (int hops = 0; hops < 8; hops++) {
            long lr = sc4(__NR_readlinkat, AT_FDCWD, (long)host_base, (long)fd_vp, (long)(sizeof(fd_vp) - 1));
            if (lr <= 0) break;
            fd_vp[lr] = '\0';
            if (fd_vp[0] == '/') {
                size_t nl = 1;
                host_base[0] = '/';
                host_base[1] = '\0';
                if (proc_append_rel_norm(host_base, sizeof(host_base), &nl, fd_vp, NULL) < 0) break;
                hlen = nl;
            } else {
                while (hlen > 1 && host_base[hlen - 1] != '/') hlen--;
                if (hlen > 1) hlen--;
                host_base[hlen] = '\0';
                if (proc_append_rel_norm(host_base, sizeof(host_base), &hlen, fd_vp, NULL) < 0) break;
            }
            if (host_path_is_ro(host_base, hlen)) return 1;
        }
    }
    return 0;
}

static inline int vpath_or_procfd_is_ro(const char *vpath, size_t vlen) {
    if (vpath_is_ro(vpath, vlen)) return 1;
    if (__builtin_expect(vlen >= 10 && vpath[0] == '/' && vpath[1] == 'p' &&
                         c_strncmp(vpath, "/proc/", 6) == 0, 0)) {
        return proc_fd_vpath_is_ro(vpath);
    }
    return 0;
}

/* Enforce read-only mounts (static -b ...:ro and dynamic DMNT_RDONLY) on mutating open/openat
 * while matching Linux EEXIST, O_NOFOLLOW ELOOP, and char/blk/fifo/sock device rules.
 * When deferred != 0 (RP_DEFER_LEAF), returns -ELOOP on leaf symlinks so caller falls back to full RP_FOLLOW. */
static long __attribute__((noinline)) check_open_ro(const char *host, const char *vpath,
                                                    long flags, int deferred) {
    if (flags & O_PATH) return 0;
    if (!vpath || vpath[0] == '\0') return 0;
    int acc = (int)(flags & O_ACCMODE);
    int want_write = (acc != O_RDONLY) || ((flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0);
    if (!want_write) return 0;
    if (!vpath_or_procfd_is_ro(vpath, c_strlen(vpath))) return 0;

    int excl_creat = (flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL);
    int nofollow = deferred || ((flags & O_NOFOLLOW) != 0) || excl_creat;
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host, (long)&st,
                  nofollow ? AT_SYMLINK_NOFOLLOW : 0);
    if (sr == 0) {
        if (deferred && S_ISLNK(st.st_mode)) return -ELOOP;
        if (excl_creat) return -EEXIST;
        if ((flags & O_NOFOLLOW) && S_ISLNK(st.st_mode)) return -ELOOP;
        if (acc == O_RDONLY && !(flags & (O_TRUNC | O_APPEND))) return 0;
        if (S_ISCHR(st.st_mode) || S_ISBLK(st.st_mode) ||
            S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode) ||
            vdev_is_char_placeholder(vpath, &st)) {
            return 0;
        }
        return -EROFS;
    }
    return (flags & O_CREAT) ? -EROFS : sr;
}

/* Enforce read-only mounts on path creation/mutation (called from resolve_guest_path_bufs). */
static int __attribute__((noinline)) check_path_ro(const char *host, const char *vpath,
                                                   size_t vlen, int rp_flags) {
    if (vlen == 0) return 0;
    if (vpath_or_procfd_is_ro(vpath, vlen)) {
        if (rp_flags & RP_CHECK_RO_CREATE) {
            struct stat st;
            if (sc4(__NR_newfstatat, AT_FDCWD, (long)host, (long)&st, AT_SYMLINK_NOFOLLOW) == 0) {
                return -EEXIST;
            }
        }
        return -EROFS;
    }
    if ((rp_flags & RP_CHECK_RO_DIRENT) && vlen > 1) {
        if (dyn_mnt_active()) {
            int parent_ro = 0;
            if (dmnt_is_exact_mount_and_parent_ro(vpath, vlen, &parent_ro)) {
                return parent_ro ? -EROFS : -EBUSY;
            }
        } else if (g_has_ro_binds) {
            int bi = find_bind_by_guest(vpath);
            if (bi >= 0 && g_binds[bi].guest_len == vlen) {
                size_t slash = vlen;
                while (slash > 0 && vpath[slash - 1] != '/') slash--;
                size_t plen = (slash <= 1) ? 1 : (slash - 1);
                int pbest = -1;
                size_t pbest_len = 0;
                for (int i = 0; i < g_nbinds; i++) {
                    size_t gl = g_binds[i].guest_len;
                    if (gl <= plen && gl > pbest_len &&
                        (gl == plen ? c_memeq(g_binds[i].guest, vpath, plen)
                                    : (c_memeq(g_binds[i].guest, vpath, gl) && vpath[gl] == '/'))) {
                        pbest = i;
                        pbest_len = gl;
                    }
                }
                if (pbest >= 0 && g_binds[pbest].rdonly) return -EROFS;
            }
        }
    }
    return 0;
}

/* Enforce read-only mounts on access(W_OK), exempting char/blk/fifo/sock devices like Linux inode_permission. */
static long __attribute__((noinline)) check_access_w_ro(const char *host, const char *vpath,
                                                        int nofollow) {
    if (!vpath || vpath[0] == '\0') return 0;
    if (!vpath_or_procfd_is_ro(vpath, c_strlen(vpath))) return 0;
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host, (long)&st,
                  nofollow ? AT_SYMLINK_NOFOLLOW : 0);
    if (sr < 0) return sr;
    if (S_ISCHR(st.st_mode) || S_ISBLK(st.st_mode) ||
        S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode) ||
        vdev_is_char_placeholder(vpath, &st)) {
        return 0;
    }
    return -EROFS;
}

/* Cold path: enforce POSIX ENOTDIR when a resolved path ended with a trailing slash on a non-directory. */
static int __attribute__((noinline)) check_trailing_slash_dir(const char *host_path,
                                                              int is_pass, int flags) {
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st,
                  is_pass ? 0 : AT_SYMLINK_NOFOLLOW);
    if (sr == 0) {
        if (S_ISDIR(st.st_mode)) return 0;
        if (flags & RP_CHECK_RO_CREATE) return 0;
        return -ENOTDIR;
    }
    if (sr == -ENOENT) return (flags & RP_EXIST) ? -ENOENT : 0;
    return 0;
}

/*
 * Resolve (dirfd, guest_path) inside the virtual root, following symlinks in userspace
 * so absolute symlinks (e.g., /lib64/ld-linux-x86-64.so.2 -> /usr/lib/...) stay jailed.
 * flags: RP_FOLLOW (follow final symlink), RP_EXIST (target must exist; fast-fail ENOENT),
 *        RP_DEFER_LEAF (skip final readlinkat so caller can execute with NOFOLLOW optimistically).
 * Writes host path to host_out (and optionally normalized virtual path to vpath_out).
 */
static int __attribute__((noinline)) resolve_guest_path_bufs(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    char *vpath, char *rem, char *target,
    struct scratch_slot *sc) {
    if (sc) sc->leaf_is_pass = 0;
    if (!guest_path) return -EFAULT;
    if (guest_path[0] == '\0') {
        if (host_sz < 1) return -ENAMETOOLONG;
        host_out[0] = '\0';
        if (vpath_out && vpath_out_sz > 0) vpath_out[0] = '\0';
        return 0;
    }

    int follow_last = (flags & RP_FOLLOW) != 0;
    int must_exist = (flags & RP_EXIST) != 0;
    int defer_leaf = (flags & RP_DEFER_LEAF) != 0;

    size_t rlen = c_strlen(guest_path);
    if (rlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
    memcpy(rem, guest_path, rlen + 1);

    uint32_t cur_gen = __atomic_load_n(&g_nix_cache_gen, __ATOMIC_ACQUIRE);
    int nix_ok = (__atomic_load_n(&g_nix_store_ok_gen, __ATOMIC_ACQUIRE) == cur_gen);
    size_t immut_root_len = 0;
    uint64_t vhash = NIX_FNV_OFFSET;
    if (sc) sc->nix_immut_deferred = 0;
#if JANUX_ENABLE_DIR_CACHE
    uint64_t dc_sgen = 0;
    uint32_t dc_lgen = 0;
    int dc_active = dir_cache_begin(&dc_sgen, &dc_lgen);
    int dc_clean = (dc_active && rem[0] == '/');
    size_t dc_pending_len = 0;
    if (sc) sc->dc_pending_len = 0;
#endif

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
            if (!nix_entry_has_bind(vpath, eend) &&
                nix_cache_get_h(cur_gen, vpath, eend, rh) == NC_IMMUT_ROOT) {
                immut_root_len = eend;
                vhash = nix_hash_step(rh, vpath + eend, c_strlen(vpath + eend));
            }
        }
    }

    size_t vlen = c_strlen(vpath);
    int symlinks = 0;
    int nix_dir_seen = 0;
    int host_valid = 0;
    int host_is_pass = 0;
    int had_trailing_slash = 0;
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
                if (!nix_entry_has_bind(rem, eend) &&
                    nix_cache_get_h(cur_gen, rem, eend, rh) == NC_IMMUT_ROOT) {
                    memcpy(vpath, rem, eend);
                    vpath[eend] = '\0';
                    vlen = eend;
                    off = eend;
                    immut_root_len = eend;
                    vhash = rh;
                    parent_ck = NC_IMMUT_ROOT;
                    host_valid = 0;
#if JANUX_ENABLE_DIR_CACHE
                    dc_clean = 0;
                    dc_pending_len = 0;
#endif
                    continue;
                }
            }
        }
#if JANUX_ENABLE_DIR_CACHE
        /* Fast skip verified rootfs non-symlink parent directory (0 syscalls) */
        if (vlen == 1 && off == 0 && dc_clean && !is_virtual_fs_path(rem) && !is_nix_store_path(rem)) {
            size_t dpend = dir_cache_scan_parent(rem);
            if (dpend >= 2 && dpend <= DIR_CACHE_KEY_MAX &&
                dir_cache_get(dc_sgen, dc_lgen, rem, dpend)) {
                memcpy(vpath, rem, dpend);
                vpath[dpend] = '\0';
                vlen = dpend;
                off = dpend;
                host_valid = 0;
                dc_pending_len = 0;
                continue;
            }
        }
#endif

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
            if (trailing_slash) had_trailing_slash = 1;
            continue;
        }
        if (comp_len == 2 && rem[comp_start] == '.' && rem[comp_start + 1] == '.') {
            had_trailing_slash = trailing_slash;
#if JANUX_ENABLE_DIR_CACHE
            dc_clean = 0;
            dc_pending_len = 0;
#endif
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
        had_trailing_slash = trailing_slash;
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

        /* Layer 1: defer leaf symlink check to caller's NOFOLLOW syscall */
        if (defer_leaf && is_last && !trailing_slash && !self_exe) {
            int is_pass = 0;
            int rc = map_vpath_to_host(vpath, vlen, host_out, host_sz, &is_pass);
            if (rc < 0) return rc;
            host_valid = 1;
            host_is_pass = is_pass;
            if (sc && immut_root_len) sc->nix_immut_deferred = 1;
#if JANUX_ENABLE_DIR_CACHE
            if (sc && dc_clean && dc_pending_len > 0 && !is_pass &&
                find_bind_by_guest(vpath) < 0 && !is_virtual_fs_path(vpath) &&
                !is_nix_store_path(vpath)) {
                sc->dc_sgen = dc_sgen;
                sc->dc_lgen = dc_lgen;
                sc->dc_pending_len = (uint32_t)dc_pending_len;
            }
#endif
            break;
        }

#if JANUX_ENABLE_DIR_CACHE
        if (!self_exe && !is_last && dc_clean) {
            if (is_virtual_fs_path(vpath) || is_nix_store_path(vpath) || find_bind_by_guest(vpath) >= 0) {
                dc_clean = 0;
                dc_pending_len = 0;
            } else if (vlen <= DIR_CACHE_KEY_MAX && dir_cache_get(dc_sgen, dc_lgen, vpath, vlen)) {
                dc_pending_len = 0;
                continue;
            }
        }
#endif

        long tlen;
        if (self_exe) {
#if JANUX_ENABLE_DIR_CACHE
            dc_clean = 0;
            dc_pending_len = 0;
#endif
            tlen = (long)c_strlen(g_guest_exe);
            if ((size_t)tlen >= PATH_MAX_LEN) return -ENAMETOOLONG;
            memcpy(target, g_guest_exe, (size_t)tlen);
        } else {
            int is_pass = 0;
            int rc = map_vpath_to_host(vpath, vlen, host_out, host_sz, &is_pass);
            if (rc < 0) return rc;
            host_valid = 1;
            host_is_pass = is_pass;
            if (is_pass) {
#if JANUX_ENABLE_DIR_CACHE
                dc_clean = 0;
                dc_pending_len = 0;
#endif
                continue;
            }
            tlen = sc4(__NR_readlinkat, AT_FDCWD, (long)host_out, (long)target, PATH_MAX_LEN - 1);
        }

        if (tlen >= 0) {
#if JANUX_ENABLE_DIR_CACHE
            if (dc_clean && dc_pending_len > 0) {
                dir_cache_put(dc_sgen, dc_lgen, vpath, dc_pending_len);
            }
            dc_clean = 0;
            dc_pending_len = 0;
#endif
            if (++symlinks > MAX_SYMLINKS) return -ELOOP;
            target[tlen] = '\0';

            const char *tail = rem + off;
            size_t tail_len = c_strlen(tail);
            if ((size_t)tlen + tail_len + 1 >= PATH_MAX_LEN) return -ENAMETOOLONG;

            c_memmove(rem + tlen, tail, tail_len + 1);
            memcpy(rem, target, (size_t)tlen);
            off = 0;
            host_valid = 0;
            had_trailing_slash = 0;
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
#if JANUX_ENABLE_DIR_CACHE
            if (dc_clean) {
                if (dc_pending_len > 0) {
                    dir_cache_put(dc_sgen, dc_lgen, vpath, dc_pending_len);
                    dc_pending_len = 0;
                }
                if (!is_last && vlen <= DIR_CACHE_KEY_MAX) {
                    dc_pending_len = vlen;
                }
            }
#endif
            if (immut_root_len) {
                if (!is_last) {
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_NONLINK);
                    parent_ck = NC_NONLINK;
                }
            } else if (!nix_ok) {
                if (vlen == 4 && c_strcmp(vpath, "/nix") == 0) {
                    nix_dir_seen = 1;
                } else if (vlen == 10 && nix_dir_seen && c_strcmp(vpath, "/nix/store") == 0) {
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
                if (!has_sub && !nix_entry_has_bind(vpath, vlen) && is_readonly_dir_host(host_out)) {
                    vhash = nix_hash_step(NIX_FNV_OFFSET, vpath, vlen);
                    nix_cache_put_h(cur_gen, vpath, vlen, vhash, NC_IMMUT_ROOT);
                    immut_root_len = vlen;
                    parent_ck = NC_IMMUT_ROOT;
                }
            }
        } else if (tlen == -ENOENT || tlen == -ENOTDIR) {
#if JANUX_ENABLE_DIR_CACHE
            if (tlen == -ENOENT && dc_clean && dc_pending_len > 0) {
                dir_cache_put(dc_sgen, dc_lgen, vpath, dc_pending_len);
                dc_pending_len = 0;
            } else if (tlen == -ENOTDIR) {
                dc_clean = 0;
                dc_pending_len = 0;
            }
#endif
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
#if JANUX_ENABLE_DIR_CACHE
        else {
            dc_pending_len = 0;
        }
#endif
    }

    if (vpath_out) {
        if (vlen + 1 > vpath_out_sz) return -ENAMETOOLONG;
        memcpy(vpath_out, vpath, vlen + 1);
    }
    if (!host_valid) {
        int map_rc = map_vpath_to_host(vpath, vlen, host_out, host_sz, &host_is_pass);
        if (map_rc < 0) return map_rc;
    }
    if (sc) sc->leaf_is_pass = (uint8_t)host_is_pass;
    if (__builtin_expect(had_trailing_slash && vlen > 1, 0)) {
        int trc = check_trailing_slash_dir(host_out, host_is_pass, flags);
        if (trc < 0) return trc;
    }
    if (__builtin_expect((flags & (RP_CHECK_RO | RP_CHECK_RO_CREATE | RP_CHECK_RO_DIRENT)) &&
                         (dyn_mnt_active() || g_has_ro_binds), 0)) {
        return check_path_ro(host_out, vpath, vlen, flags);
    }
    return 0;
}

static int __attribute__((noinline)) resolve_guest_path_stack_fallback(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz) {
    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    char target[PATH_MAX_LEN];
    return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                   vpath_out, vpath_out_sz, vpath, rem, target, NULL);
}

static int __attribute__((noinline)) resolve_guest_path_slot(
    int dirfd, const char *guest_path, int flags,
    char *host_out, size_t host_sz,
    char *vpath_out, size_t vpath_out_sz,
    struct scratch_slot *sc) {
    if (sc) {
        return resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                       vpath_out, vpath_out_sz,
                                       sc->vpath, sc->rem, sc->target, sc);
    }
    int idx = scratch_acquire();
    if (__builtin_expect(idx >= 0, 1)) {
        struct scratch_slot *s = &g_scratch_pool[idx];
        int rc = resolve_guest_path_bufs(dirfd, guest_path, flags, host_out, host_sz,
                                         vpath_out, vpath_out_sz,
                                         s->vpath, s->rem, s->target, NULL);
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

/*
 * Single-pass normalization of a clean absolute guest path (no '.', '..', or trailing '/').
 * Returns component depth (>= 1) on clean path, or 0 if ineligible.
 */
static int scan_clean_abs_vpath(const char *guest_path, char *out, size_t *len_out, size_t *last_slash_out) {
    if (!guest_path || guest_path[0] != '/') return 0;
    size_t i = 0, o = 0, last_slash = 0;
    int depth = 0;
    while (guest_path[i]) {
        while (guest_path[i] == '/') i++;
        if (!guest_path[i]) return 0; /* root "/" or trailing slash */
        size_t cs = i;
        while (guest_path[i] && guest_path[i] != '/') i++;
        size_t cl = i - cs;
        if (cl == 1 && guest_path[cs] == '.') return 0;
        if (cl == 2 && guest_path[cs] == '.' && guest_path[cs + 1] == '.') return 0;
        if (o + 1 + cl >= PATH_MAX_LEN) return 0;
        last_slash = o;
        out[o++] = '/';
        memcpy(out + o, guest_path + cs, cl);
        o += cl;
        depth++;
    }
    if (depth == 0) return 0;
    out[o] = '\0';
    *len_out = o;
    *last_slash_out = last_slash;
    return depth;
}

enum {
    FAST_NONE          = 0,
    FAST_DIR_CACHE_HIT = 1, /* op_dfd = AT_FDCWD, op_path = p1 (full host path) */
    FAST_OPATH_ANCHOR  = 2, /* op_dfd = pfd (>= 0), op_path = leaf (in sc->vpath), caller MUST close(pfd) */
};

/*
 * Fast parent resolution for optimistic NOFOLLOW leaf syscalls:
 *  - Tier 1 (Layer 3, when enabled): cross-process coherent rootfs dir cache -> 0 syscalls here (1 total).
 *  - Tier 2 (Layer 2): ephemeral O_PATH parent anchor + d_path exact-match verify for depth >= 4 ->
 *    proves 0 intermediate symlinks in O(1) syscalls, executes leaf relative to pfd, zero persistent FDs.
 */
static int __attribute__((noinline)) fast_prepare_leaf_op(
    const char *guest_path, char *p1, struct scratch_slot *sc,
    int *op_dirfd_out, const char **op_path_out) {
    size_t vlen = 0, last_slash = 0;
    int depth = scan_clean_abs_vpath(guest_path, sc->vpath, &vlen, &last_slash);
#if JANUX_ENABLE_DIR_CACHE
    if (depth < 2 || last_slash == 0 || last_slash >= PATH_MAX_LEN) return FAST_NONE;
#else
    if (depth < 4 || last_slash == 0 || last_slash >= PATH_MAX_LEN) return FAST_NONE;
#endif
    if (is_virtual_fs_path(sc->vpath) || is_nix_store_path(sc->vpath)) return FAST_NONE;

    int bi = find_bind_by_guest(sc->vpath);

#if JANUX_ENABLE_DIR_CACHE
    uint64_t dc_sgen = 0;
    uint32_t dc_lgen = 0;
    int dc_active = (bi < 0) && dir_cache_begin(&dc_sgen, &dc_lgen);
    if (dc_active && last_slash <= DIR_CACHE_KEY_MAX &&
        dir_cache_get(dc_sgen, dc_lgen, sc->vpath, last_slash)) {
        if (build_rootfs_host_path(sc->vpath, vlen, p1, PATH_MAX_LEN) >= 0) {
            *op_dirfd_out = AT_FDCWD;
            *op_path_out = p1;
            return FAST_DIR_CACHE_HIT;
        }
        return FAST_NONE;
    }

    if (depth < 4) return FAST_NONE;
#endif

    size_t hplen = 0;
    if (bi < 0) {
        if (!g_rootfs_canon) return FAST_NONE;
        int r = build_rootfs_host_path(sc->vpath, last_slash, p1, PATH_MAX_LEN);
        if (r < 0) return FAST_NONE;
        hplen = (size_t)r;
    } else {
        const struct bind_mount *bm = &g_binds[bi];
        if (!bm->host_canon || bm->guest_depth != 1 || bm->guest_len > last_slash) return FAST_NONE;
        size_t rlen = last_slash - bm->guest_len;
        if (bm->host_len == 1 && bm->host[0] == '/') {
            if (rlen == 0) {
                p1[0] = '/';
                p1[1] = '\0';
                hplen = 1;
            } else {
                if (rlen + 1 > PATH_MAX_LEN) return FAST_NONE;
                memcpy(p1, sc->vpath + bm->guest_len, rlen);
                p1[rlen] = '\0';
                hplen = rlen;
            }
        } else {
            if (bm->host_len + rlen + 1 > PATH_MAX_LEN) return FAST_NONE;
            memcpy(p1, bm->host, bm->host_len);
            memcpy(p1 + bm->host_len, sc->vpath + bm->guest_len, rlen);
            hplen = bm->host_len + rlen;
            p1[hplen] = '\0';
        }
    }

    int pfd = (int)sc4(__NR_openat, AT_FDCWD, (long)p1,
                       O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (pfd < 0) return FAST_NONE;

    char fd_path[32];
    fmt_proc_fd(fd_path, pfd);
    long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)sc->target, PATH_MAX_LEN - 1);
    if (rl != (long)hplen || !c_memeq(sc->target, p1, hplen)) {
        (void)sc1(__NR_close, pfd);
        return FAST_NONE;
    }

#if JANUX_ENABLE_DIR_CACHE
    if (dc_active && last_slash <= DIR_CACHE_KEY_MAX) {
        dir_cache_put(dc_sgen, dc_lgen, sc->vpath, last_slash);
    }
#endif

    *op_dirfd_out = pfd;
    *op_path_out = sc->vpath + last_slash + 1;
    return FAST_OPATH_ANCHOR;
}

static inline int try_fast_prepare_leaf_op(const char *guest_path, char *p1, struct scratch_slot *sc,
                                           int *op_dirfd_out, const char **op_path_out) {
    if (__builtin_expect(dyn_mnt_topo_dirty(), 0)) return FAST_NONE;
    if (!sc || !guest_path || guest_path[0] != '/' ||
        is_virtual_fs_path(guest_path) || is_nix_store_path(guest_path)) {
        return FAST_NONE;
    }
    return fast_prepare_leaf_op(guest_path, p1, sc, op_dirfd_out, op_path_out);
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
    size_t gl;
    uint8_t rdonly = 0;
    if (*colon == ':') {
        size_t hl = (size_t)(colon - spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b host path", 0);
        memcpy(host_raw, spec, hl);
        host_raw[hl] = '\0';
        guest_raw = colon + 1;
        const char *colon2 = guest_raw;
        while (*colon2 && *colon2 != ':') colon2++;
        gl = (size_t)(colon2 - guest_raw);
        if (*colon2 == ':') {
            const char *opt = colon2 + 1;
            if (c_strcmp(opt, "ro") == 0) {
                rdonly = 1;
            } else if (c_strcmp(opt, "rw") == 0) {
                rdonly = 0;
            } else {
                die("invalid -b mount option (expected :ro or :rw)", 0);
            }
        }
    } else {
        size_t hl = c_strlen(spec);
        if (hl == 0 || hl >= sizeof(host_raw)) die("invalid -b path", 0);
        memcpy(host_raw, spec, hl + 1);
        guest_raw = spec;
        gl = hl;
    }
    if (gl == 0 || guest_raw[0] != '/' || gl >= PATH_MAX_LEN) die("invalid -b guest path (must be absolute)", 0);
    while (gl > 1 && guest_raw[gl - 1] == '/') gl--;
    if (gl == 1) die("invalid -b guest path (cannot bind /)", 0);

    struct bind_mount *bm = &g_binds[g_nbinds];
    long r = canonicalize_path(host_raw, O_PATH, bm->host, sizeof(bm->host));
    if (r > 0) {
        bm->host_len = (size_t)r;
        bm->host_canon = 1;
    } else {
        /* Host target may not exist or lack permission yet (e.g. /sdcard before grant); keep raw path */
        size_t hl = c_strlen(host_raw);
        while (hl > 1 && host_raw[hl - 1] == '/') hl--;
        memcpy(bm->host, host_raw, hl);
        bm->host[hl] = '\0';
        bm->host_len = hl;
        bm->host_canon = 0;
    }
    memcpy(bm->guest, guest_raw, gl);
    bm->guest[gl] = '\0';
    bm->guest_len = gl;
    uint8_t gdepth = 0;
    for (size_t i = 0; i < gl; i++) {
        if (bm->guest[i] == '/' && gdepth < 255) gdepth++;
    }
    bm->guest_depth = gdepth;
    bm->rdonly = rdonly;
    if (rdonly) g_has_ro_binds = 1;
    if (gl > g_max_bind_guest_len) g_max_bind_guest_len = gl;
    g_nbinds++;
}

static void init_ipc_dir(void) {
    g_ipc_dir[0] = '\0';
    g_ipc_dir_len = 0;
    int bi = find_bind_by_guest("/run/user/0");
    if (bi >= 0 && c_strcmp(g_binds[bi].guest, "/run/user/0") == 0) {
        size_t hl = g_binds[bi].host_len;
        if (hl + 7 < sizeof(g_ipc_dir)) {
            memcpy(g_ipc_dir, g_binds[bi].host, hl);
            memcpy(g_ipc_dir + hl, "/.sysv", 7);
            g_ipc_dir_len = hl + 6;
            return;
        }
    }
    const char *base = (g_rootfs_len == 1 && g_rootfs[0] == '/') ? "" : g_rootfs;
    size_t bl = c_strlen(base);
    const char *suf = "/dev/shm/.sysv";
    if (bl + 9 < PATH_MAX_LEN) {
        char probe[PATH_MAX_LEN];
        struct stat st;
        memcpy(probe, base, bl);
        memcpy(probe + bl, "/dev/shm", 9);
        if (sc4(__NR_newfstatat, AT_FDCWD, (long)probe, (long)&st, 0) != 0 || !S_ISDIR(st.st_mode)) {
            suf = "/tmp/.janux-sysv";
        }
    }
    size_t sl = c_strlen(suf);
    if (bl + sl + 1 < sizeof(g_ipc_dir)) {
        memcpy(g_ipc_dir, base, bl);
        memcpy(g_ipc_dir + bl, suf, sl + 1);
        g_ipc_dir_len = bl + sl;
    }
}
