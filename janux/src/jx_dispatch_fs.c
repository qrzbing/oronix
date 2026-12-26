/* Included by janux/janux.c (Unity Build).
 * Path, filesystem, metadata, socket, and ioctl syscall dispatch sub-handlers.
 */

#ifndef AT_EACCESS
#define AT_EACCESS 0x200
#endif

static int g_faccessat2_nosys;

static long __attribute__((noinline)) host_copy_fd_rw(int in_fd, int out_fd) {
    char cbuf[4096];
    for (;;) {
        long nr = sc3(__NR_read, in_fd, (long)cbuf, sizeof(cbuf));
        if (nr == 0) return 0;
        if (nr < 0) {
            if (nr == -EINTR) continue;
            return nr;
        }
        long off = 0;
        while (off < nr) {
            long nw = sc3(__NR_write, out_fd, (long)(cbuf + off), nr - off);
            if (nw < 0) {
                if (nw == -EINTR) continue;
                return nw;
            }
            if (nw == 0) return -EIO;
            off += nw;
        }
    }
}

static long __attribute__((noinline)) host_copy_fd_pread(int in_fd, int out_fd) {
    char cbuf[4096];
    uint64_t foff = 0;
    for (;;) {
        long nr = sc4(__NR_pread64, in_fd, (long)cbuf, sizeof(cbuf), (long)foff);
        if (nr == 0) return 0;
        if (nr < 0) {
            if (nr == -EINTR) continue;
            return nr;
        }
        foff += (uint64_t)nr;
        long off = 0;
        while (off < nr) {
            long nw = sc3(__NR_write, out_fd, (long)(cbuf + off), nr - off);
            if (nw < 0) {
                if (nw == -EINTR) continue;
                return nw;
            }
            if (nw == 0) return -EIO;
            off += nw;
        }
    }
}

static long __attribute__((noinline)) host_copy_reg_fds(int in_fd, int out_fd, const struct stat *st) {
    if (S_ISREG(st->st_mode) && st->st_size == 0) return 0;
    int fallback_rw = __atomic_load_n(&g_cfr_nosys, __ATOMIC_ACQUIRE);
    if (!fallback_rw) {
        /* Kernel-side copy avoids 4 KiB user/kernel round-trips (bounded 16 MiB chunks). */
        for (;;) {
            long nr = sc6(__NR_copy_file_range, in_fd, 0, out_fd, 0, (1L << 24), 0);
            if (nr == 0) return 0;
            if (nr > 0) continue;
            if (nr == -EINTR) continue;
            if (nr == -ENOSYS) {
                __atomic_store_n(&g_cfr_nosys, 1, __ATOMIC_RELEASE);
                fallback_rw = 1;
                break;
            }
            if (nr == -EXDEV || nr == -EINVAL || nr == -EOPNOTSUPP ||
                nr == -EPERM || nr == -EACCES || nr == -EBADF) {
                fallback_rw = 1;
                break;
            }
            return nr;
        }
    }
    return host_copy_fd_rw(in_fd, out_fd);
}

/* Android untrusted_app SELinux denies hard links (linkat -> EACCES/EPERM); fall back to copy. */
static long __attribute__((noinline)) host_linkat_or_copy(const char *src, const char *dst, long flags) {
    long r = sc5(__NR_linkat, AT_FDCWD, (long)src, AT_FDCWD, (long)dst, flags);
    if (r == 0 || (r != -EACCES && r != -EPERM)) return r;

    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)src, (long)&st,
                  (flags & AT_SYMLINK_FOLLOW) ? 0 : AT_SYMLINK_NOFOLLOW);
    if (sr < 0) return sr;
    if (S_ISDIR(st.st_mode)) return -EPERM;

    /* Fail with EEXIST if dst already exists, matching linkat semantics */
    struct stat dst_st;
    if (sc4(__NR_newfstatat, AT_FDCWD, (long)dst, (long)&dst_st, AT_SYMLINK_NOFOLLOW) == 0) {
        return -EEXIST;
    }

    if (S_ISLNK(st.st_mode)) {
        char target[PATH_MAX_LEN];
        long tl = sc4(__NR_readlinkat, AT_FDCWD, (long)src, (long)target, sizeof(target) - 1);
        if (tl < 0) return tl;
        target[tl] = '\0';
        return sc3(__NR_symlinkat, (long)target, AT_FDCWD, (long)dst);
    }

    int in_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)src, O_RDONLY | O_CLOEXEC, 0);
    if (in_fd < 0) return in_fd;
    int out_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)dst,
                          O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, (st.st_mode & 0777) | 0600);
    if (out_fd < 0) {
        sc1(__NR_close, in_fd);
        return out_fd;
    }

    long err = host_copy_reg_fds(in_fd, out_fd, &st);
    sc1(__NR_close, in_fd);
    sc1(__NR_close, out_fd);
    if (err < 0) {
        sc3(__NR_unlinkat, AT_FDCWD, (long)dst, 0);
        return err;
    }
    return 0;
}

/* FD-based linkat(olddfd, "", AT_FDCWD, dst, AT_EMPTY_PATH) with <6.10 /proc/self/fd and SELinux copy fallbacks. */
static long __attribute__((noinline)) host_linkat_fd_or_copy(int olddfd, const char *dst,
                                                             long flags, const struct stat *st) {
    long r = sc5(__NR_linkat, olddfd, (long)"", AT_FDCWD, (long)dst, flags);
    if (r == -ENOENT && olddfd >= 0) {
        char fdp[64];
        fmt_proc_fd(fdp, olddfd);
        r = sc5(__NR_linkat, AT_FDCWD, (long)fdp, AT_FDCWD, (long)dst, AT_SYMLINK_FOLLOW);
    }
    if (r == 0 || (r != -EACCES && r != -EPERM)) return r;

    if (S_ISDIR(st->st_mode)) return -EPERM;

    struct stat dst_st;
    if (sc4(__NR_newfstatat, AT_FDCWD, (long)dst, (long)&dst_st, AT_SYMLINK_NOFOLLOW) == 0) {
        return -EEXIST;
    }

    if (S_ISLNK(st->st_mode)) {
        char target[PATH_MAX_LEN];
        long tl = sc4(__NR_readlinkat, olddfd, (long)"", (long)target, sizeof(target) - 1);
        if (tl < 0) return tl;
        target[tl] = '\0';
        return sc3(__NR_symlinkat, (long)target, AT_FDCWD, (long)dst);
    }

    if (olddfd < 0) return -EBADF;
    char fdp[64];
    fmt_proc_fd(fdp, olddfd);
    int in_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)fdp, O_RDONLY | O_CLOEXEC, 0);
    int use_pread = 0;
    if (in_fd < 0) {
        long fl = sc3(__NR_fcntl, olddfd, F_GETFL, 0);
        if (fl >= 0 && !(fl & O_PATH) && (fl & O_ACCMODE) != O_WRONLY) {
            use_pread = 1;
        } else {
            return in_fd;
        }
    }

    int out_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)dst,
                          O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, (st->st_mode & 0777) | 0600);
    if (out_fd < 0) {
        if (in_fd >= 0) sc1(__NR_close, in_fd);
        return out_fd;
    }

    long err = use_pread ? host_copy_fd_pread(olddfd, out_fd) : host_copy_reg_fds(in_fd, out_fd, st);
    if (in_fd >= 0) sc1(__NR_close, in_fd);
    sc1(__NR_close, out_fd);
    if (err < 0) {
        sc3(__NR_unlinkat, AT_FDCWD, (long)dst, 0);
        return err;
    }
    return 0;
}

static long __attribute__((noinline)) handle_readlinkat(int dirfd, const char *path, char *buf, size_t bufsiz,
                                                        char *host, char *vpath, struct scratch_slot *sc) {
    /* Linux allows readlinkat(O_PATH|O_NOFOLLOW fd, "", ...) since 2.6.39 (used by systemd-tmpfiles) */
    if (path && path[0] == '\0') {
        return sc4(__NR_readlinkat, dirfd, (long)"", (long)buf, (long)bufsiz);
    }
    int rc = resolve_guest_path_slot(dirfd, path, 0, host, PATH_MAX_LEN, vpath, PATH_MAX_LEN, sc);
    if (rc < 0) return rc;

    if (g_guest_exe[0] && is_proc_self_exe(vpath)) {
        size_t len = c_strlen(g_guest_exe);
        size_t n = len < bufsiz ? len : bufsiz;
        memcpy(buf, g_guest_exe, n);
        return (long)n;
    }

    long r = sc4(__NR_readlinkat, AT_FDCWD, (long)host, (long)buf, (long)bufsiz);
    if (r > 0 && (c_strncmp(vpath, "/proc/", 6) == 0 || c_strncmp(host, "/proc/", 6) == 0)) {
        int pfd = -1;
        int is_pfd = __builtin_expect(dyn_mnt_active(), 0) &&
                     (dmnt_parse_proc_self_fd(vpath, &pfd) || dmnt_parse_proc_self_fd(host, &pfd));
        /* Reuse host/vpath scratch buffers to stay well inside Go's 32 KiB gsignal stack */
        size_t n = (size_t)r < PATH_MAX_LEN - 1 ? (size_t)r : PATH_MAX_LEN - 1;
        memcpy(host, buf, n);
        host[n] = '\0';
        if (is_pfd && dmnt_dfd_lookup(pfd, host, vpath, PATH_MAX_LEN)) {
            size_t sl = c_strlen(vpath);
            size_t copy = sl < bufsiz ? sl : bufsiz;
            memcpy(buf, vpath, copy);
            return (long)copy;
        }
        if (strip_rootfs_prefix(host, vpath, PATH_MAX_LEN) == 1) {
            size_t sl = c_strlen(vpath);
            size_t copy = sl < bufsiz ? sl : bufsiz;
            memcpy(buf, vpath, copy);
            return (long)copy;
        }
    }
    return r;
}

static long __attribute__((noinline)) handle_sock_unix(long nr, long fd, const struct sockaddr *addr,
                                                       long addrlen, char *hpath, struct scratch_slot *sc,
                                                       int *slot_idx) {
    if (nr == __NR_bind && addr && addrlen == 12 && addr->sa_family == K_AF_NETLINK) {
        long r = sc3(__NR_bind, fd, (long)addr, addrlen);
        if (r == -EACCES) {
            struct k_sockaddr_nl sa;
            memcpy(&sa, addr, sizeof(sa));
            /* Android 11+ SELinux denies netlink_route bind (Bionic skips bind and relies on sendto auto-bind);
             * in virtual CLONE_NEWNET, bwrap binds NETLINK_ROUTE with nl_pid=getpid(), nl_groups=0. */
            if (sa.nl_groups == 0 &&
                (sa.nl_pid == 0 || (dyn_mnt_in_vnetns() && sa.nl_pid == (uint32_t)sc0(__NR_getpid)))) {
                __atomic_store_n(&g_nl_bind_denied, 1, __ATOMIC_RELEASE);
                return 0;
            }
        }
        return r;
    }
    if (addr && addrlen > (long)sizeof(sa_family_t) && addr->sa_family == AF_UNIX) {
        const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
        size_t path_cap = (size_t)addrlen - offsetof(struct sockaddr_un, sun_path);
        if (path_cap > 0 && un->sun_path[0] != '\0') {
            int is_abs = (un->sun_path[0] == '/');
            int check_ro = (nr == __NR_bind) &&
                           (dyn_mnt_active() || __builtin_expect(g_has_ro_binds, 0));
            if (is_abs || check_ro) {
                char gpath[sizeof(un->sun_path) + 1];
                size_t n = path_cap < sizeof(un->sun_path) ? path_cap : sizeof(un->sun_path);
                memcpy(gpath, un->sun_path, n);
                gpath[n] = '\0';

                int rc = resolve_guest_path_slot(AT_FDCWD, gpath, check_ro ? RP_CHECK_RO : 0,
                                                 hpath, PATH_MAX_LEN, NULL, 0, sc);
                if (rc < 0) return rc;
                if (is_abs) {
                    size_t hlen = c_strlen(hpath);
                    struct sockaddr_un nun;
                    memset(&nun, 0, sizeof(nun));
                    nun.sun_family = AF_UNIX;

                    if (hlen < sizeof(un->sun_path)) {
                        memcpy(nun.sun_path, hpath, hlen + 1);
                        if (nr == __NR_connect) release_slot_now(slot_idx);
                        return sc3(nr, fd, (long)&nun, (long)(offsetof(struct sockaddr_un, sun_path) + hlen + 1));
                    }

                    /* Work around AF_UNIX sun_path[108] limit via /proc/self/fd/<parent_dfd>/<basename> */
                    size_t slash = hlen;
                    while (slash > 0 && hpath[slash - 1] != '/') slash--;
                    if (slash > 0 && slash < hlen) {
                        const char *base = hpath + slash;
                        size_t blen = hlen - slash;
                        hpath[slash - 1] = '\0';
                        int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)(slash == 1 ? "/" : hpath),
                                           O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
                        if (dfd >= 0) {
                            size_t pos = fmt_proc_fd(nun.sun_path, dfd);
                            nun.sun_path[pos++] = '/';
                            if (pos + blen < sizeof(nun.sun_path)) {
                                memcpy(nun.sun_path + pos, base, blen + 1);
                                if (nr == __NR_connect) release_slot_now(slot_idx);
                                long r = sc3(nr, fd, (long)&nun,
                                             (long)(offsetof(struct sockaddr_un, sun_path) + pos + blen + 1));
                                sc1(__NR_close, dfd);
                                return r;
                            }
                            sc1(__NR_close, dfd);
                        }
                    }
                }
            }
        }
    }
    if (nr == __NR_connect) release_slot_now(slot_idx);
    long r = sc3(nr, fd, (long)addr, addrlen);
    if ((r == 0 || (nr == __NR_connect && r == -EINPROGRESS)) &&
        addr && addrlen >= (long)sizeof(sa_family_t)) {
        uint16_t fam = 0;
        memcpy(&fam, addr, sizeof(fam));
        if (fam == K_AF_INET || fam == K_AF_INET6) {
            if (nr == __NR_bind) net_tcp_on_bind((int)fd);
            else net_tcp_on_connect((int)fd, addr, addrlen, r);
        }
    }
    return r;
}

static long __attribute__((noinline)) handle_open_syscall(int dirfd, const char *path, long flags, long mode,
                                                          char *p1, char *p2, struct scratch_slot *sc,
                                                          int *slot_idx) {
    long ret = 0;
    int dyn_on = dyn_mnt_active();
    int ovl_on = dyn_mnt_has_overlay();
    int vuser_on = dyn_mnt_in_vuserns();
    if (__builtin_expect(dirfd >= 0 && (dyn_on || vuser_on), 0)) {
        if (dmnt_try_open_proc_dirfd(dirfd, path, flags, mode, p1, p2, &ret)) return ret;
    }

    int excl_creat = (flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL);
    int follow = !(flags & O_NOFOLLOW) && !excl_creat;
    int want_write = !(flags & O_PATH) &&
                     (((flags & O_ACCMODE) != O_RDONLY) || ((flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0));
    int check_ro = want_write && (dyn_on || __builtin_expect(g_has_ro_binds, 0));
    int need_vp = vinput_is_enabled() || vusb_is_enabled() || dyn_on || vuser_on ||
                  __builtin_expect(check_ro, 0);

    if (follow && !(flags & O_PATH) && !__builtin_expect(ovl_on && want_write, 0)) {
        int op_dfd = AT_FDCWD;
        const char *op_path = NULL;
        int fast = __builtin_expect(check_ro, 0)
                 ? FAST_NONE
                 : try_fast_prepare_leaf_op(path, p1, sc, &op_dfd, &op_path);
        if (fast != FAST_NONE) {
            ret = sc4(__NR_openat, op_dfd, (long)op_path, flags | O_NOFOLLOW, mode);
            if (fast == FAST_OPATH_ANCHOR) (void)sc1(__NR_close, op_dfd);
            if (ret >= 0) {
                if (flags & O_CREAT) nix_cache_invalidate_path(p1);
                return ret;
            }
            if (ret != -ELOOP && !((flags & O_DIRECTORY) && ret == -ENOTDIR)) {
                return ret;
            }
            /* Leaf is a symlink -> fall through to full RP_FOLLOW */
        } else {
            int rflags = RP_FOLLOW | RP_DEFER_LEAF | ((flags & O_CREAT) ? 0 : RP_EXIST);
            int rc = resolve_guest_path_slot(dirfd, path, rflags, p1, PATH_MAX_LEN,
                                             need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
            if (rc < 0) return rc;
            int leaf_pass = (sc && sc->leaf_is_pass);
            int ro_defer_symlink = 0;
            if (__builtin_expect(dyn_on || vuser_on, 0)) {
                if (dmnt_try_open_resolved_special(p2, flags, &ret)) return ret;
            }
            if (__builtin_expect(check_ro, 0)) {
                long ro = check_open_ro(p1, p2, flags, leaf_pass ? 0 : 1);
                if (ro == -ELOOP) {
                    ro_defer_symlink = 1;
                } else if (ro < 0) {
                    return ro;
                }
            }
            if (!ro_defer_symlink) {
                if (vinput_is_enabled() && !(flags & O_DIRECTORY) && vinput_try_open(p1, p2, flags, &ret)) {
                    return ret;
                }
                if (vusb_is_enabled() && !(flags & O_DIRECTORY) && vusb_try_open(p1, p2, flags, slot_idx, &ret)) {
                    return ret;
                }
                ret = host_open_with_proc_fallback(p1, leaf_pass ? flags : (flags | O_NOFOLLOW), mode);
                dir_cache_commit_pending(sc, ret);
                if (ret >= 0) {
                    if (__builtin_expect(dyn_on, 0)) dmnt_record_open_fd((int)ret, p1, p2);
                    if (__builtin_expect(ovl_on, 0)) ovl_on_open_fd((int)ret, p2);
                    if (flags & O_CREAT) nix_cache_invalidate_path(p1);
                    return ret;
                }
                if (leaf_pass || (ret != -ELOOP && !((flags & O_DIRECTORY) && ret == -ENOTDIR))) {
                    if (ret == -ENOENT && !(flags & O_CREAT) && sc && sc->nix_immut_deferred) {
                        nix_cache_note_enoent(p1);
                    }
                    return ret;
                }
            }
            /* Leaf is a symlink -> fall through to full RP_FOLLOW */
        }
    }

    int rflags = (follow ? RP_FOLLOW : 0) | ((flags & O_CREAT) ? 0 : RP_EXIST);
    int rc = resolve_guest_path_slot(dirfd, path, rflags, p1, PATH_MAX_LEN,
                                     need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
    if (rc < 0) return rc;
    int ovl_opened_fd = -1;
    if (__builtin_expect(dyn_on || vuser_on, 0)) {
        if (dmnt_try_open_resolved_special(p2, flags, &ret)) return ret;
    }
    if (__builtin_expect(check_ro, 0)) {
        long ro = check_open_ro(p1, p2, flags, 0);
        if (ro < 0) return ro;
    }
    if (__builtin_expect(ovl_on && want_write, 0)) {
        long ov = ovl_prepare_open(p2, flags, mode, p1, PATH_MAX_LEN, &ovl_opened_fd);
        if (ov < 0) return ov;
    }
    if (ovl_opened_fd >= 0) {
        ret = ovl_opened_fd;
    } else {
        if (vinput_is_enabled() && !(flags & (O_PATH | O_DIRECTORY)) && vinput_try_open(p1, p2, flags, &ret)) {
            return ret;
        }
        if (vusb_is_enabled() && !(flags & (O_PATH | O_DIRECTORY)) && vusb_try_open(p1, p2, flags, slot_idx, &ret)) {
            return ret;
        }
        ret = host_open_with_proc_fallback(p1, flags, mode);
    }
    if (ret >= 0) {
        if (__builtin_expect(dyn_on, 0)) dmnt_record_open_fd((int)ret, p1, p2);
        if (__builtin_expect(ovl_on, 0) && !(flags & O_PATH)) ovl_on_open_fd((int)ret, p2);
        if (flags & O_CREAT) nix_cache_invalidate_path(p1);
    }
    return ret;
}

static long __attribute__((noinline)) handle_newfstatat_syscall(int dirfd, const char *path, void *buf, long flags,
                                                                char *p1, char *p2, struct scratch_slot *sc) {
    int by_fd = (flags & AT_EMPTY_PATH) && path && path[0] == '\0';
    int need_vp = vinput_is_enabled() || vusb_is_enabled();
    long ret;
    if (by_fd) {
        ret = sc4(__NR_newfstatat, dirfd, (long)path, (long)buf, flags);
    } else if (!(flags & AT_SYMLINK_NOFOLLOW)) {
        int op_dfd = AT_FDCWD;
        const char *op_path = NULL;
        int fast = try_fast_prepare_leaf_op(path, p1, sc, &op_dfd, &op_path);
        if (fast != FAST_NONE) {
            ret = sc4(__NR_newfstatat, op_dfd, (long)op_path, (long)buf, flags | AT_SYMLINK_NOFOLLOW);
            if (fast == FAST_OPATH_ANCHOR) (void)sc1(__NR_close, op_dfd);
            if (ret == 0 && !S_ISLNK(((struct stat *)buf)->st_mode)) {
                patch_fake_stat(buf);
                return 0;
            }
            if (ret < 0 && ret != -EFAULT) {
                return ret;
            }
            int rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                             need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
            ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)buf, flags), buf);
        } else {
            int rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST | RP_DEFER_LEAF,
                                             p1, PATH_MAX_LEN,
                                             need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
            if (rc < 0) {
                ret = rc;
            } else {
                ret = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)buf, flags | AT_SYMLINK_NOFOLLOW);
                dir_cache_commit_pending(sc, ret);
                if ((ret == 0 && S_ISLNK(((struct stat *)buf)->st_mode)) || ret == -EFAULT) {
                    rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                                 need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
                    ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)buf, flags), buf);
                } else if (ret < 0) {
                    if (ret == -ENOENT && sc && sc->nix_immut_deferred) nix_cache_note_enoent(p1);
                    ret = host_stat_fallback(p1, ret, buf);
                }
            }
        }
    } else {
        int rc = resolve_guest_path_slot(dirfd, path, RP_EXIST, p1, PATH_MAX_LEN,
                                         need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
        ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)buf, flags), buf);
    }
    if (ret == 0) {
        patch_fake_stat(buf);
        if (need_vp && buf) {
            struct stat *fst = (struct stat *)buf;
            if (by_fd) {
                if (vinput_is_enabled() &&
                    (S_ISSOCK(fst->st_mode) || (S_ISREG(fst->st_mode) && fst->st_size == 0))) {
                    vinput_patch_fd_stat(dirfd, fst, p1, p2);
                }
                if (vusb_is_enabled() && S_ISREG(fst->st_mode) && fst->st_size == 0) {
                    vusb_patch_fd_stat(dirfd, fst, p1, p2);
                }
            } else if (S_ISREG(fst->st_mode)) {
                if (vinput_is_enabled()) vinput_patch_vpath_stat(p2, fst);
                if (vusb_is_enabled() && S_ISREG(fst->st_mode) && fst->st_size == 0) {
                    vusb_patch_vpath_stat(p2, fst);
                }
            }
        }
    }
    return ret;
}

static long __attribute__((noinline)) handle_statx_syscall(int dirfd, const char *path, long flags, long mask,
                                                           void *buf, char *p1, char *p2, struct scratch_slot *sc) {
    int by_fd = (flags & AT_EMPTY_PATH) && path && path[0] == '\0';
    int need_vp = vinput_is_enabled() || vusb_is_enabled();
    long ret;
    if (by_fd) {
        ret = sc5(__NR_statx, dirfd, (long)path, flags, mask, (long)buf);
    } else if (!(flags & AT_SYMLINK_NOFOLLOW)) {
        int op_dfd = AT_FDCWD;
        const char *op_path = NULL;
        int fast = try_fast_prepare_leaf_op(path, p1, sc, &op_dfd, &op_path);
        if (fast != FAST_NONE) {
            ret = sc5(__NR_statx, op_dfd, (long)op_path, flags | AT_SYMLINK_NOFOLLOW, mask | STATX_TYPE, (long)buf);
            if (fast == FAST_OPATH_ANCHOR) (void)sc1(__NR_close, op_dfd);
            if (ret == 0 && (((struct statx *)buf)->stx_mask & STATX_TYPE) &&
                !S_ISLNK(((struct statx *)buf)->stx_mode)) {
                patch_fake_statx(buf);
                return 0;
            }
            if (ret < 0 && ret != -EFAULT) {
                return ret;
            }
            int rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                             need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
            ret = rc < 0 ? rc : host_statx_fallback(p1, sc5(__NR_statx, AT_FDCWD, (long)p1, flags, mask, (long)buf), buf);
        } else {
            int rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST | RP_DEFER_LEAF,
                                             p1, PATH_MAX_LEN,
                                             need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
            if (rc < 0) {
                ret = rc;
            } else {
                ret = sc5(__NR_statx, AT_FDCWD, (long)p1, flags | AT_SYMLINK_NOFOLLOW, mask | STATX_TYPE, (long)buf);
                dir_cache_commit_pending(sc, ret);
                if ((ret == 0 && (!(((struct statx *)buf)->stx_mask & STATX_TYPE) ||
                                  S_ISLNK(((struct statx *)buf)->stx_mode))) || ret == -EFAULT) {
                    rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                                 need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
                    ret = rc < 0 ? rc : host_statx_fallback(p1, sc5(__NR_statx, AT_FDCWD, (long)p1, flags, mask, (long)buf), buf);
                } else if (ret < 0) {
                    if (ret == -ENOENT && sc && sc->nix_immut_deferred) nix_cache_note_enoent(p1);
                    ret = host_statx_fallback(p1, ret, buf);
                }
            }
        }
    } else {
        int rc = resolve_guest_path_slot(dirfd, path, RP_EXIST, p1, PATH_MAX_LEN,
                                         need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
        ret = rc < 0 ? rc : host_statx_fallback(p1, sc5(__NR_statx, AT_FDCWD, (long)p1, flags, mask, (long)buf), buf);
    }
    if (ret == 0) {
        patch_fake_statx(buf);
        if (need_vp && buf) {
            struct statx *fstx = (struct statx *)buf;
            if (by_fd) {
                if (vinput_is_enabled() &&
                    (S_ISSOCK(fstx->stx_mode) || (S_ISREG(fstx->stx_mode) && fstx->stx_size == 0))) {
                    vinput_patch_fd_statx(dirfd, fstx, p1, p2);
                }
                if (vusb_is_enabled() && S_ISREG(fstx->stx_mode) && fstx->stx_size == 0) {
                    vusb_patch_fd_statx(dirfd, fstx, p1, p2);
                }
            } else if (S_ISREG(fstx->stx_mode)) {
                if (vinput_is_enabled()) vinput_patch_vpath_statx(p2, fstx);
                if (vusb_is_enabled() && S_ISREG(fstx->stx_mode) && fstx->stx_size == 0) {
                    vusb_patch_vpath_statx(p2, fstx);
                }
            }
        }
    }
    return ret;
}

static long __attribute__((noinline)) host_faccessat_compat(int dirfd, const char *hpath,
                                                            long mode, long flags, int by_fd) {
    long hflags = by_fd ? flags : (flags & ~(long)AT_EMPTY_PATH);
    if (hflags == 0) {
        return sc3(__NR_faccessat, dirfd, (long)hpath, mode);
    }
    if (!__atomic_load_n(&g_faccessat2_nosys, __ATOMIC_ACQUIRE)) {
        long r = sc4(__NR_faccessat2, dirfd, (long)hpath, mode, hflags);
        if (r == -ENOSYS) {
            __atomic_store_n(&g_faccessat2_nosys, 1, __ATOMIC_RELEASE);
        } else if (!(by_fd && r == -EINVAL)) {
            return r;
        }
    }
    /* Fallback for Linux <5.8 / Android <12 Zygote seccomp (-ENOSYS) or Linux <6.3 AT_EMPTY_PATH (-EINVAL). */
    if (by_fd) {
        struct stat st;
        long sr = sc4(__NR_newfstatat, dirfd, (long)"", (long)&st, AT_EMPTY_PATH);
        if (sr < 0) return sr;
        if (mode == F_OK || S_ISLNK(st.st_mode)) return 0;
        if (dirfd == AT_FDCWD) {
            return sc3(__NR_faccessat, AT_FDCWD, (long)".", mode);
        }
        char fdp[64];
        fmt_proc_fd(fdp, dirfd);
        return sc3(__NR_faccessat, AT_FDCWD, (long)fdp, mode);
    }
    if (hflags & AT_SYMLINK_NOFOLLOW) {
        struct stat st;
        long sr = sc4(__NR_newfstatat, dirfd, (long)hpath, (long)&st, AT_SYMLINK_NOFOLLOW);
        if (sr < 0) return sr;
        if (S_ISLNK(st.st_mode)) return 0;
    }
    return sc3(__NR_faccessat, dirfd, (long)hpath, mode);
}

static long __attribute__((noinline)) handle_access_syscall(int dirfd, const char *path, long mode, long flags,
                                                            char *p1, char *p2, struct scratch_slot *sc) {
    if ((flags & ~(long)(AT_EACCESS | AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) != 0 ||
        (mode & ~(long)(R_OK | W_OK | X_OK)) != 0) {
        return -EINVAL;
    }
    int by_fd = (flags & AT_EMPTY_PATH) && path && path[0] == '\0';
    int check_ro = (mode & W_OK) && (dyn_mnt_active() || __builtin_expect(g_has_ro_binds, 0));
    if (by_fd) {
        if (__builtin_expect(check_ro, 0) &&
            get_base_vpath(dirfd, p2, PATH_MAX_LEN, p1, PATH_MAX_LEN) == 0 &&
            vpath_or_procfd_is_ro(p2, c_strlen(p2))) {
            struct stat st;
            long sr = sc4(__NR_newfstatat, dirfd, (long)"", (long)&st, AT_EMPTY_PATH);
            if (sr < 0) return sr;
            if (!S_ISCHR(st.st_mode) && !S_ISBLK(st.st_mode) &&
                !S_ISFIFO(st.st_mode) && !S_ISSOCK(st.st_mode) &&
                !vdev_is_char_placeholder(p2, &st)) {
                return -EROFS;
            }
        }
        return host_faccessat_compat(dirfd, "", mode, flags, 1);
    }
    if (mode == F_OK && !(flags & AT_SYMLINK_NOFOLLOW)) {
        int op_dfd = AT_FDCWD;
        const char *op_path = NULL;
        int fast = try_fast_prepare_leaf_op(path, p1, sc, &op_dfd, &op_path);
        if (fast != FAST_NONE) {
            struct stat st;
            long sr = sc4(__NR_newfstatat, op_dfd, (long)op_path, (long)&st, AT_SYMLINK_NOFOLLOW);
            if (fast == FAST_OPATH_ANCHOR) (void)sc1(__NR_close, op_dfd);
            if (sr == 0 && !S_ISLNK(st.st_mode)) return 0;
            if (sr < 0 && sr != -EACCES) return sr;
        } else {
            int rc = resolve_guest_path_slot(dirfd, path, RP_FOLLOW | RP_EXIST | RP_DEFER_LEAF,
                                             p1, PATH_MAX_LEN, NULL, 0, sc);
            if (rc < 0) return rc;
            struct stat st;
            long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st, AT_SYMLINK_NOFOLLOW);
            dir_cache_commit_pending(sc, sr);
            if (sr == 0 && !S_ISLNK(st.st_mode)) return 0;
            if (sr < 0 && sr != -EACCES) {
                if (sr == -ENOENT && sc && sc->nix_immut_deferred) nix_cache_note_enoent(p1);
                return host_access_fallback(p1, mode, sr);
            }
        }
    }
    int nofollow = (flags & AT_SYMLINK_NOFOLLOW) != 0;
    int rflags = (!nofollow ? RP_FOLLOW : 0) | RP_EXIST;
    int rc = resolve_guest_path_slot(dirfd, path, rflags, p1, PATH_MAX_LEN,
                                     check_ro ? p2 : NULL, check_ro ? PATH_MAX_LEN : 0, sc);
    if (rc < 0) return rc;
    if (__builtin_expect(check_ro, 0)) {
        long ro = check_access_w_ro(p1, p2, nofollow);
        if (ro < 0) return ro;
    }
    return host_access_fallback(p1, mode, host_faccessat_compat(AT_FDCWD, p1, mode, flags, 0));
}

static long __attribute__((noinline)) handle_chroot_syscall(const char *path, char *p1, char *p2,
                                                            struct scratch_slot *sc) {
    if (g_fake_root && g_euid != 0) return -EPERM;
    int dyn_on = dyn_mnt_active();
    int rc = resolve_guest_path_slot(AT_FDCWD, path, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                     dyn_on ? p2 : NULL, dyn_on ? PATH_MAX_LEN : 0, sc);
    if (rc < 0) return rc;
    if (!g_fake_root) {
        /* Forward real chroot (e.g. CAP_SYS_CHROOT inside CLONE_NEWUSER); kernel owns the new root. */
        long ret = sc1(__NR_chroot, (long)p1);
        if (ret == 0) {
            if (dyn_on) dmnt_reset_all();
            g_rootfs[0] = '/';
            g_rootfs[1] = '\0';
            g_rootfs_len = 1;
            g_rootfs_canon = 1;
            g_nbinds = 0;
            g_has_ro_binds = 0;
            g_max_bind_guest_len = 0;
            vinput_disable();
            vusb_disable();
            nix_cache_reset_root();
            dir_cache_bump_epoch();
        }
        return ret;
    }
    struct stat st;
    long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st, 0);
    if (sr < 0) return sr;
    if (!S_ISDIR(st.st_mode)) return -ENOTDIR;
    if (dyn_on) return dmnt_handle_chroot(p1, p2);
    long cr = canonicalize_path(p1, O_PATH | O_DIRECTORY, g_rootfs, sizeof(g_rootfs));
    if (cr > 0) {
        g_rootfs_len = (size_t)cr;
        g_rootfs_canon = 1;
    } else {
        size_t nl = c_strlen(p1);
        while (nl > 1 && p1[nl - 1] == '/') nl--;
        memcpy(g_rootfs, p1, nl);
        g_rootfs[nl] = '\0';
        g_rootfs_len = nl;
        g_rootfs_canon = 0;
    }
    nix_cache_reset_root();
    dir_cache_bump_epoch();
    return 0;
}

static long __attribute__((noinline)) handle_getsockname_syscall(long fd, long addr, long addrlen) {
    if (vdev_uevent_enabled()) {
        int vkind = vdev_classify_fd((int)fd);
        if (vkind == VINPUT_FD_DEV) return -ENOTSOCK;
        if (vkind == VINPUT_FD_UEVENT) {
            if (!addr || !addrlen) return -EFAULT;
            int32_t ulen = 0;
            memcpy(&ulen, (const void *)addrlen, sizeof(ulen));
            if (ulen < 0) return -EINVAL;
            struct k_sockaddr_nl sa;
            memset(&sa, 0, sizeof(sa));
            sa.nl_family = K_AF_NETLINK;
            sa.nl_pid = (uint32_t)sc0(__NR_getpid);
            sa.nl_groups = 2U;
            uint32_t copy = ((uint32_t)ulen < (uint32_t)sizeof(sa)) ? (uint32_t)ulen : (uint32_t)sizeof(sa);
            if (copy > 0) memcpy((void *)addr, &sa, copy);
            uint32_t out_len = (uint32_t)sizeof(sa);
            memcpy((void *)addrlen, &out_len, sizeof(out_len));
            return 0;
        }
    }
    uint32_t vack_npid = 0;
    if (nl_vack_lookup((int)fd, &vack_npid)) {
        if (!addrlen) return -EFAULT;
        int32_t ulen = 0;
        memcpy(&ulen, (const void *)addrlen, sizeof(ulen));
        if (ulen < 0) return -EINVAL;
        if (ulen > 0 && !addr) return -EFAULT;
        struct k_sockaddr_nl sa;
        memset(&sa, 0, sizeof(sa));
        sa.nl_family = K_AF_NETLINK;
        sa.nl_pid = vack_npid;
        uint32_t copy = ((uint32_t)ulen < (uint32_t)sizeof(sa)) ? (uint32_t)ulen : (uint32_t)sizeof(sa);
        if (copy > 0) memcpy((void *)addr, &sa, copy);
        uint32_t out_len = (uint32_t)sizeof(sa);
        memcpy((void *)addrlen, &out_len, sizeof(out_len));
        return 0;
    }
    long ret = sc3(__NR_getsockname, fd, addr, addrlen);
    if (ret == 0 && addr && addrlen) {
        uint32_t alen = 0;
        memcpy(&alen, (const void *)addrlen, sizeof(alen));
        if (alen >= sizeof(sa_family_t)) {
            uint16_t fam = 0;
            memcpy(&fam, (const void *)addr, sizeof(fam));
            if (fam == K_AF_INET || fam == K_AF_INET6) {
                net_tcp_on_sock_query((int)fd, 0);
            } else if (__atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE) &&
                       alen >= 12 && fam == K_AF_NETLINK) {
                struct k_sockaddr_nl sa;
                memcpy(&sa, (const void *)addr, sizeof(sa));
                if (sa.nl_pid == 0) {
                    /* Match kernel's auto-bind nl_pid assigned on the first sendto() */
                    sa.nl_pid = (uint32_t)sc0(__NR_getpid);
                    memcpy((void *)addr, &sa, sizeof(sa));
                }
            }
        }
    }
    return ret;
}

static long __attribute__((noinline)) handle_getsockopt_syscall(long fd, long level, long optname,
                                                                long optval, long optlen) {
    if (vinput_is_enabled() && vinput_identify_fd((int)fd, NULL, NULL, NULL, NULL)) {
        return -ENOTSOCK;
    }
    long ret = sc5(__NR_getsockopt, fd, level, optname, optval, optlen);
    if (ret == 0) patch_peercred(level, optname, (void *)optval, (const void *)optlen);
    return ret;
}

static long __attribute__((noinline)) handle_ioctl_syscall(long fd, long req, long arg, int *slot_idx) {
    uint32_t cmd = (uint32_t)req;
    if (vinput_is_enabled() && vinput_is_ioctl_cmd(cmd)) {
        release_slot_now(slot_idx);
        long vret = 0;
        if (vinput_try_ioctl((int)fd, cmd, (unsigned long)arg, &vret)) return vret;
        return sc3(__NR_ioctl, fd, req, arg);
    }

    if (cmd == K_SIOCGIFINDEX) {
        if (vinput_is_enabled() && vinput_identify_fd((int)fd, NULL, NULL, NULL, NULL)) {
            return -ENOTTY;
        }
        long ret = sc3(__NR_ioctl, fd, req, arg);
        /* Android 10-16 SELinux unpriv_unix_sock_ioctls denies SIOCGIFINDEX on AF_UNIX SOCK_DGRAM
         * (used by glibc if_nametoindex("lo") in bwrap loopback_setup), while AF_INET UDP allows it. */
        if (ret == -EACCES && arg != 0) {
            struct stat st;
            if (sc2(__NR_fstat, fd, (long)&st) == 0 && S_ISSOCK(st.st_mode)) {
                int sfd = (int)sc3(__NR_socket, 2 /* AF_INET */, 2 /* SOCK_DGRAM */ | SOCK_CLOEXEC, 0);
                if (sfd >= 0) {
                    ret = sc3(__NR_ioctl, sfd, req, arg);
                    (void)sc1(__NR_close, sfd);
                }
                if (ret == -EACCES || ret == -EPERM) {
                    char ifname[16];
                    memcpy(ifname, (const void *)arg, sizeof(ifname));
                    if (ifname[0] == 'l' && ifname[1] == 'o' && ifname[2] == '\0') {
                        int32_t idx = 1;
                        memcpy((char *)arg + 16, &idx, sizeof(idx));
                        return 0;
                    }
                }
            }
        }
        return ret;
    }

    int is_tc2 = (cmd == K_TCGETS2 || cmd == K_TCSETS2 ||
                  cmd == K_TCSETSW2 || cmd == K_TCSETSF2);
    long ret;
    if (is_tc2 && arg != 0 && __atomic_load_n(&g_tcgets2_denied, __ATOMIC_ACQUIRE)) {
        ret = -EACCES;
    } else {
        ret = sc3(__NR_ioctl, fd, req, arg);
    }
    /* Android SELinux untrusted_app ioctl xperm allows TCGETS/TCSETS* but denies TCGETS2/TCSETS*2 (glibc 2.42+) */
    if (is_tc2 && (ret == -EACCES || ret == -EPERM) && arg != 0) {
        __atomic_store_n(&g_tcgets2_denied, 1, __ATOMIC_RELEASE);
        if (cmd == K_TCGETS2) {
            struct k_termios2 t2;
            memset(&t2, 0, sizeof(t2));
            ret = sc3(__NR_ioctl, fd, K_TCGETS, (long)&t2);
            if (ret == 0) {
                t2.c_ispeed = 38400;
                t2.c_ospeed = 38400;
                memcpy((void *)arg, &t2, sizeof(t2));
            }
        } else {
            uint32_t legacy = (cmd == K_TCSETS2) ? K_TCSETS :
                              (cmd == K_TCSETSW2) ? K_TCSETSW : K_TCSETSF;
            struct k_termios tio;
            memcpy(&tio, (const void *)arg, sizeof(tio));
            if ((tio.c_cflag & 0010017U) == 0010000U) {
                tio.c_cflag = (tio.c_cflag & ~0010017U) | 0000017U;
            }
            ret = sc3(__NR_ioctl, fd, legacy, (long)&tio);
        }
    }
    return ret;
}

static int __attribute__((noinline)) fd_is_ro(int fd, char *p1, char *p2) {
    if (fd < 0) return 0;
    if (get_base_vpath(fd, p2, PATH_MAX_LEN, p1, PATH_MAX_LEN) < 0) return 0;
    return vpath_is_ro(p2, c_strlen(p2));
}

static inline void patch_statfs_rdonly(void *buf) {
    uint64_t fl = 0;
    memcpy(&fl, (const char *)buf + offsetof(struct k_statfs, f_flags), sizeof(fl));
    fl |= (uint64_t)(K_ST_RDONLY | K_ST_VALID);
    memcpy((char *)buf + offsetof(struct k_statfs, f_flags), &fl, sizeof(fl));
}

#if JANUX_ENABLE_DYN_MOUNT
static long __attribute__((noinline)) handle_ovl_link_syscall(
    int olddfd, const char *oldpath, int newdfd, const char *newpath,
    long flags, char *p1, char *p2, struct scratch_slot *sc) {
    if ((flags & ~(long)(AT_SYMLINK_FOLLOW | AT_EMPTY_PATH)) != 0) return -EINVAL;
    int by_fd = (flags & AT_EMPTY_PATH) && oldpath && oldpath[0] == '\0';
    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    int follow = (flags & AT_SYMLINK_FOLLOW) != 0;
    struct stat old_st;
    int is_unlinked = 0;
    int r1 = 0;
    if (by_fd) {
        long sr = sc4(__NR_newfstatat, olddfd, (long)"", (long)&old_st, AT_EMPTY_PATH);
        if (sr < 0) { scratch_release(sidx); return sr; }
        if (get_base_vpath(olddfd, os->p1, PATH_MAX_LEN, p1, PATH_MAX_LEN) == 0) {
            is_unlinked = (c_strncmp(p1, "/memfd:", 7) == 0) || ends_with(p1, " (deleted)");
        } else {
            os->p1[0] = '\0';
            p1[0] = '\0';
            is_unlinked = 1;
        }
    } else {
        r1 = resolve_guest_path_slot(olddfd, oldpath, follow ? RP_FOLLOW : 0,
                                     p1, PATH_MAX_LEN, os->p1, PATH_MAX_LEN, sc);
    }
    int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(newdfd, newpath, RP_CHECK_RO_CREATE,
                                                   p2, PATH_MAX_LEN, os->p2, PATH_MAX_LEN, sc);
    if (r2 < 0) { scratch_release(sidx); return r2; }

    int old_ro = os->p1[0] ? vpath_or_procfd_is_ro(os->p1, c_strlen(os->p1)) : 0;
    long ov = 1;
    if (!by_fd || (!is_unlinked && os->p1[0] != '\0')) {
        long ov_flags = by_fd ? 0 : (flags & ~(long)AT_EMPTY_PATH);
        if (sc) {
            memcpy(sc->vpath, os->p1, c_strlen(os->p1) + 1);
            memcpy(sc->rem, os->p2, c_strlen(os->p2) + 1);
            scratch_release(sidx);
            ov = ovl_handle_link(sc->vpath, sc->rem, ov_flags, p1, PATH_MAX_LEN, p2, PATH_MAX_LEN);
        } else {
            ov = ovl_handle_link(os->p1, os->p2, ov_flags, p1, PATH_MAX_LEN, p2, PATH_MAX_LEN);
            scratch_release(sidx);
        }
    } else {
        struct ovl_loc dloc;
        int dst_in_ovl = ovl_find_mount(os->p2, c_strlen(os->p2), &dloc);
        scratch_release(sidx);
        if (dst_in_ovl) return -EXDEV;
    }
    if (ov != 1) {
        if (ov == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        return ov;
    }
    if (by_fd && S_ISDIR(old_st.st_mode)) return -EPERM;
    if (old_ro) {
        if (by_fd) return -EXDEV;
        struct stat st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st,
                      follow ? 0 : AT_SYMLINK_NOFOLLOW);
        return sr < 0 ? sr : -EXDEV;
    }
    dir_cache_bump_epoch();
    long ret = by_fd ? host_linkat_fd_or_copy(olddfd, p2, flags, &old_st)
                     : host_linkat_or_copy(p1, p2, flags & ~(long)AT_EMPTY_PATH);
    if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
    return ret;
}

static long __attribute__((noinline)) handle_ovl_rename_syscall(
    int olddfd, const char *oldpath, int newdfd, const char *newpath,
    unsigned long flags, char *p1, char *p2, struct scratch_slot *sc) {
    int sidx = ovl_scratch_acquire();
    if (sidx < 0) return -ENOMEM;
    struct scratch_slot *os = &g_scratch_pool[sidx];
    int r1 = resolve_guest_path_slot(olddfd, oldpath, RP_CHECK_RO | RP_CHECK_RO_DIRENT,
                                     p1, PATH_MAX_LEN, os->p1, PATH_MAX_LEN, sc);
    int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(newdfd, newpath, RP_CHECK_RO | RP_CHECK_RO_DIRENT,
                                                   p2, PATH_MAX_LEN, os->p2, PATH_MAX_LEN, sc);
    if (r2 < 0) { scratch_release(sidx); return r2; }

    long ov = 1;
    if (sc) {
        memcpy(sc->vpath, os->p1, c_strlen(os->p1) + 1);
        memcpy(sc->rem, os->p2, c_strlen(os->p2) + 1);
        scratch_release(sidx);
        ov = ovl_handle_rename(sc->vpath, sc->rem, flags);
    } else {
        ov = ovl_handle_rename(os->p1, os->p2, flags);
        scratch_release(sidx);
    }
    if (ov != 1) {
        if (ov == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
        return ov;
    }
    dir_cache_bump_epoch();
    long ret = sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2, (long)flags);
    if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
    return ret;
}
#endif

static inline int dispatch_fs_syscall(long nr, long a1, long a2, long a3, long a4, long a5, long a6,
                                      char *p1, char *p2, struct scratch_slot *sc,
                                      int *slot_idx, long *ret_out) {
    long ret = -ENOSYS;

    switch (nr) {
    /* --- Open / Create --- */
#ifdef __NR_open
    case __NR_open:
        ret = handle_open_syscall(AT_FDCWD, (const char *)a1, a2, a3, p1, p2, sc, slot_idx);
        break;
#endif
#ifdef __NR_creat
    case __NR_creat:
        ret = handle_open_syscall(AT_FDCWD, (const char *)a1, O_CREAT | O_WRONLY | O_TRUNC, a2, p1, p2, sc, slot_idx);
        break;
#endif
    case __NR_openat:
        ret = handle_open_syscall((int)a1, (const char *)a2, a3, a4, p1, p2, sc, slot_idx);
        break;
#if JANUX_ENABLE_DYN_MOUNT
    case __NR_getdents64:
        if (!__builtin_expect(dyn_mnt_has_overlay(), 0)) {
            ret = sc3(__NR_getdents64, a1, a2, a3);
        } else {
            ret = ovl_handle_getdents64((int)a1, (void *)a2, (size_t)a3);
        }
        break;
#endif

    /* --- Stat / Access (always forward via modern *at syscalls allowed by Android Zygote seccomp) --- */
#ifdef __NR_stat
    case __NR_stat:
        ret = handle_newfstatat_syscall(AT_FDCWD, (const char *)a1, (void *)a2, 0, p1, p2, sc);
        break;
#endif
#ifdef __NR_lstat
    case __NR_lstat:
        ret = handle_newfstatat_syscall(AT_FDCWD, (const char *)a1, (void *)a2, AT_SYMLINK_NOFOLLOW, p1, p2, sc);
        break;
#endif
    case __NR_fstat:
        ret = sc2(__NR_fstat, a1, a2);
        if (ret == 0) {
            patch_fake_stat((void *)a2);
            if ((vinput_is_enabled() || vusb_is_enabled()) && a2) {
                struct stat *fst = (struct stat *)a2;
                if (vinput_is_enabled() &&
                    (S_ISSOCK(fst->st_mode) || (S_ISREG(fst->st_mode) && fst->st_size == 0))) {
                    vinput_patch_fd_stat((int)a1, fst, p1, p2);
                }
                if (vusb_is_enabled() && S_ISREG(fst->st_mode) && fst->st_size == 0) {
                    vusb_patch_fd_stat((int)a1, fst, p1, p2);
                }
            }
        }
        break;
    case __NR_newfstatat:
        ret = handle_newfstatat_syscall((int)a1, (const char *)a2, (void *)a3, a4, p1, p2, sc);
        break;
    case __NR_statx:
        /* When host/parent seccomp lacks statx (e.g. Android 10 API 29 parent RET_TRAP outranking
         * our BPF RET_ERRNO), return -ENOSYS immediately without invoking host statx. */
        ret = g_statx_nosys
            ? -ENOSYS
            : handle_statx_syscall((int)a1, (const char *)a2, a3, a4, (void *)a5, p1, p2, sc);
        break;
#ifdef __NR_access
    case __NR_access:
        ret = handle_access_syscall(AT_FDCWD, (const char *)a1, a2, 0, p1, p2, sc);
        break;
#endif
    case __NR_faccessat:
        ret = handle_access_syscall((int)a1, (const char *)a2, a3, 0, p1, p2, sc);
        break;
    case __NR_faccessat2:
        ret = handle_access_syscall((int)a1, (const char *)a2, a3, a4, p1, p2, sc);
        break;

    /* --- Readlink / Symlink / Link / Rename / Unlink / Dir --- */
#ifdef __NR_readlink
    case __NR_readlink:
        ret = handle_readlinkat(AT_FDCWD, (const char *)a1, (char *)a2, (size_t)a3, p1, p2, sc);
        break;
#endif
    case __NR_readlinkat:
        ret = handle_readlinkat((int)a1, (const char *)a2, (char *)a3, (size_t)a4, p1, p2, sc);
        break;
#ifdef __NR_symlink
    case __NR_symlink: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a2, RP_CHECK_RO_CREATE, p2, PATH_MAX_LEN,
                                         ovl_on ? p1 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) &&
                   (ret = ovl_handle_create_node(p1, 1, (const char *)a1, 0, 0)) != 1) {
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        } else {
            dir_cache_bump_epoch();
            ret = sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#endif
    case __NR_symlinkat: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot((int)a2, (const char *)a3, RP_CHECK_RO_CREATE, p2, PATH_MAX_LEN,
                                         ovl_on ? p1 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) &&
                   (ret = ovl_handle_create_node(p1, 1, (const char *)a1, 0, 0)) != 1) {
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        } else {
            dir_cache_bump_epoch();
            ret = sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#ifdef __NR_link
    case __NR_link: {
#if JANUX_ENABLE_DYN_MOUNT
        if (__builtin_expect(dyn_mnt_has_overlay(), 0)) {
            ret = handle_ovl_link_syscall(AT_FDCWD, (const char *)a1, AT_FDCWD, (const char *)a2, 0, p1, p2, sc);
            break;
        }
#endif
        int check_ro = dyn_mnt_active() || __builtin_expect(g_has_ro_binds, 0);
        int r1 = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN,
                                         check_ro ? p2 : NULL, check_ro ? PATH_MAX_LEN : 0, sc);
        int old_ro = (r1 >= 0 && __builtin_expect(check_ro, 0)) ? vpath_or_procfd_is_ro(p2, c_strlen(p2)) : 0;
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(AT_FDCWD, (const char *)a2, RP_CHECK_RO_CREATE, p2, PATH_MAX_LEN, NULL, 0, sc);
        if (r2 < 0) {
            ret = r2;
        } else if (__builtin_expect(old_ro, 0)) {
            struct stat st;
            long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st, AT_SYMLINK_NOFOLLOW);
            ret = sr < 0 ? sr : -EXDEV;
        } else {
            dir_cache_bump_epoch();
            ret = host_linkat_or_copy(p1, p2, 0);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#endif
    case __NR_linkat: {
        if ((a5 & ~(long)(AT_SYMLINK_FOLLOW | AT_EMPTY_PATH)) != 0) {
            ret = -EINVAL;
            break;
        }
#if JANUX_ENABLE_DYN_MOUNT
        if (__builtin_expect(dyn_mnt_has_overlay(), 0)) {
            ret = handle_ovl_link_syscall((int)a1, (const char *)a2, (int)a3, (const char *)a4, a5, p1, p2, sc);
            break;
        }
#endif
        int by_fd = (a5 & AT_EMPTY_PATH) && (const char *)a2 != NULL && ((const char *)a2)[0] == '\0';
        int follow = (a5 & AT_SYMLINK_FOLLOW) != 0;
        int check_ro = dyn_mnt_active() || __builtin_expect(g_has_ro_binds, 0);
        if (by_fd) {
            struct stat old_st;
            long sr = sc4(__NR_newfstatat, (int)a1, (long)"", (long)&old_st, AT_EMPTY_PATH);
            if (sr < 0) {
                ret = sr;
                break;
            }
            int old_ro = 0;
            if (__builtin_expect(check_ro, 0) &&
                get_base_vpath((int)a1, p2, PATH_MAX_LEN, p1, PATH_MAX_LEN) == 0) {
                old_ro = vpath_or_procfd_is_ro(p2, c_strlen(p2));
            }
            int r2 = resolve_guest_path_slot((int)a3, (const char *)a4, RP_CHECK_RO_CREATE,
                                             p2, PATH_MAX_LEN, NULL, 0, sc);
            if (r2 < 0) {
                ret = r2;
            } else if (S_ISDIR(old_st.st_mode)) {
                ret = -EPERM;
            } else if (__builtin_expect(old_ro, 0)) {
                ret = -EXDEV;
            } else {
                dir_cache_bump_epoch();
                ret = host_linkat_fd_or_copy((int)a1, p2, a5, &old_st);
                if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
            }
            break;
        }
        int r1 = resolve_guest_path_slot((int)a1, (const char *)a2, follow ? RP_FOLLOW : 0, p1, PATH_MAX_LEN,
                                         check_ro ? p2 : NULL, check_ro ? PATH_MAX_LEN : 0, sc);
        int old_ro = (r1 >= 0 && __builtin_expect(check_ro, 0)) ? vpath_or_procfd_is_ro(p2, c_strlen(p2)) : 0;
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot((int)a3, (const char *)a4, RP_CHECK_RO_CREATE, p2, PATH_MAX_LEN, NULL, 0, sc);
        if (r2 < 0) {
            ret = r2;
        } else if (__builtin_expect(old_ro, 0)) {
            struct stat st;
            long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st,
                          follow ? 0 : AT_SYMLINK_NOFOLLOW);
            ret = sr < 0 ? sr : -EXDEV;
        } else {
            dir_cache_bump_epoch();
            ret = host_linkat_or_copy(p1, p2, a5 & ~(long)AT_EMPTY_PATH);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#ifdef __NR_rename
    case __NR_rename: {
#if JANUX_ENABLE_DYN_MOUNT
        if (__builtin_expect(dyn_mnt_has_overlay(), 0)) {
            ret = handle_ovl_rename_syscall(AT_FDCWD, (const char *)a1, AT_FDCWD, (const char *)a2, 0, p1, p2, sc);
            break;
        }
#endif
        int r1 = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(AT_FDCWD, (const char *)a2, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p2, PATH_MAX_LEN, NULL, 0, sc);
        if (r2 < 0) {
            ret = r2;
        } else {
            dir_cache_bump_epoch();
            ret = sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2, 0);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#endif
#ifdef __NR_renameat
    case __NR_renameat:
#endif
    case __NR_renameat2: {
#if JANUX_ENABLE_DYN_MOUNT
        if (__builtin_expect(dyn_mnt_has_overlay(), 0)) {
            ret = handle_ovl_rename_syscall((int)a1, (const char *)a2, (int)a3, (const char *)a4,
                                            nr == __NR_renameat2 ? (unsigned long)a5 : 0UL, p1, p2, sc);
            break;
        }
#endif
        int r1 = resolve_guest_path_slot((int)a1, (const char *)a2, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot((int)a3, (const char *)a4, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p2, PATH_MAX_LEN, NULL, 0, sc);
        if (r2 < 0) {
            ret = r2;
        } else {
            dir_cache_bump_epoch();
            ret = sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2,
                      nr == __NR_renameat2 ? a5 : 0);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
        }
        break;
    }
#ifdef __NR_unlink
    case __NR_unlink: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_unlink(p2, 0)) != 1) {
            if (ret == 0) nix_cache_invalidate_path(p1);
        } else {
            ret = sc3(__NR_unlinkat, AT_FDCWD, (long)p1, 0);
            if (ret == 0) nix_cache_invalidate_path(p1);
        }
        break;
    }
#endif
    case __NR_unlinkat: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) &&
                   (ret = ovl_handle_unlink(p2, (a3 & AT_REMOVEDIR) != 0)) != 1) {
            if (ret == 0) {
                if (a3 & AT_REMOVEDIR) dir_cache_bump_epoch();
                nix_cache_invalidate_path(p1);
            }
        } else {
            if (a3 & AT_REMOVEDIR) dir_cache_bump_epoch();
            ret = sc3(__NR_unlinkat, AT_FDCWD, (long)p1, a3);
            if (ret == 0) {
                if (a3 & AT_REMOVEDIR) dir_cache_bump_epoch();
                nix_cache_invalidate_path(p1);
            }
        }
        break;
    }
#ifdef __NR_rmdir
    case __NR_rmdir: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_CHECK_RO | RP_CHECK_RO_DIRENT, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_unlink(p2, 1)) != 1) {
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); }
        } else {
            dir_cache_bump_epoch();
            ret = sc3(__NR_unlinkat, AT_FDCWD, (long)p1, AT_REMOVEDIR);
            if (ret == 0) { dir_cache_bump_epoch(); nix_cache_invalidate_path(p1); }
        }
        break;
    }
#endif
#ifdef __NR_mkdir
    case __NR_mkdir: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_CHECK_RO_CREATE, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_mkdir(p2, a2)) != 1) {
            if (ret == 0) nix_cache_invalidate_path(p1);
        } else {
            ret = sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a2);
            if (ret == 0) nix_cache_invalidate_path(p1);
        }
        break;
    }
#endif
    case __NR_mkdirat: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_CHECK_RO_CREATE, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_mkdir(p2, a3)) != 1) {
            if (ret == 0) nix_cache_invalidate_path(p1);
        } else {
            ret = sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a3);
            if (ret == 0) nix_cache_invalidate_path(p1);
        }
        break;
    }
#ifdef __NR_mknod
    case __NR_mknod: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_CHECK_RO_CREATE, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_create_node(p2, 0, NULL, a2, a3)) != 1) {
            if (ret == 0) nix_cache_invalidate_path(p1);
        } else {
            ret = sc4(__NR_mknodat, AT_FDCWD, (long)p1, a2, a3);
            if (ret == 0) nix_cache_invalidate_path(p1);
        }
        break;
    }
#endif
    case __NR_mknodat: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_CHECK_RO_CREATE, p1, PATH_MAX_LEN,
                                         ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (__builtin_expect(ovl_on, 0) && (ret = ovl_handle_create_node(p2, 0, NULL, a3, a4)) != 1) {
            if (ret == 0) nix_cache_invalidate_path(p1);
        } else {
            ret = sc4(__NR_mknodat, AT_FDCWD, (long)p1, a3, a4);
            if (ret == 0) nix_cache_invalidate_path(p1);
        }
        break;
    }

    /* --- Metadata / Cwd / Statfs / Xattr / Inotify --- */
#ifdef __NR_chmod
    case __NR_chmod: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a2);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_fchmodat: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_FOLLOW | RP_EXIST | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a3);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
    case __NR_fchmod:
        if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
            fd_is_ro((int)a1, p1, p2)) {
            ret = -EROFS;
        } else {
            ret = sc2(__NR_fchmod, a1, a2);
        }
        break;
#if defined(__NR_chown) || defined(__NR_lchown)
    case __NR_chown:
    case __NR_lchown: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1,
                                         (nr == __NR_chown ? RP_FOLLOW : 0) | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        if (rc < 0) ret = rc;
        else if (g_fake_root) {
            /* Use AT_SYMLINK_NOFOLLOW for lchown so dangling symlinks during pacman extract succeed */
            struct stat st;
            ret = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st,
                      nr == __NR_lchown ? AT_SYMLINK_NOFOLLOW : 0);
        } else {
            ret = sc5(__NR_fchownat, AT_FDCWD, (long)p1, a2, a3,
                      nr == __NR_lchown ? AT_SYMLINK_NOFOLLOW : 0);
        }
        break;
    }
#endif
    case __NR_fchownat: {
        if ((a5 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0') {
            if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
                fd_is_ro((int)a1, p1, p2)) {
                ret = -EROFS;
            } else {
                ret = g_fake_root ? 0 : sc5(__NR_fchownat, a1, a2, a3, a4, a5);
            }
        } else {
            int ovl_on = dyn_mnt_has_overlay();
            int follow = !(a5 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2,
                                             (follow ? RP_FOLLOW : 0) | RP_CHECK_RO,
                                             p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
            if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
            if (rc < 0) ret = rc;
            else if (g_fake_root) ret = 0;
            else ret = sc5(__NR_fchownat, AT_FDCWD, (long)p1, a3, a4, a5);
        }
        break;
    }
    case __NR_fchown:
        if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
            fd_is_ro((int)a1, p1, p2)) {
            ret = -EROFS;
        } else {
            ret = g_fake_root ? 0 : sc3(__NR_fchown, a1, a2, a3);
        }
        break;
    case __NR_truncate: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) {
            rc = (int)ovl_prepare_mutate_existing(p2, a2 == 0, p1, PATH_MAX_LEN);
        }
        ret = rc < 0 ? rc : sc2(__NR_truncate, (long)p1, a2);
        break;
    }
#ifdef __NR_utime
    case __NR_utime: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        if (rc < 0) { ret = rc; break; }
        struct k_timespec ts[2];
        if (a2) {
            const struct k_utimbuf *ub = (const struct k_utimbuf *)a2;
            ts[0].tv_sec = ub->actime; ts[0].tv_nsec = 0;
            ts[1].tv_sec = ub->modtime; ts[1].tv_nsec = 0;
        }
        ret = sc4(__NR_utimensat, AT_FDCWD, (long)p1, a2 ? (long)ts : 0, 0);
        break;
    }
#endif
#if defined(__NR_utimes) || defined(__NR_futimesat)
    case __NR_utimes:
    case __NR_futimesat: {
        int ovl_on = dyn_mnt_has_overlay();
        int dfd = (nr == __NR_utimes) ? AT_FDCWD : (int)a1;
        const char *upath = (nr == __NR_utimes) ? (const char *)a1 : (const char *)a2;
        const struct k_timeval *tv = (const struct k_timeval *)((nr == __NR_utimes) ? a2 : a3);
        int rc = resolve_guest_path_slot(dfd, upath, RP_FOLLOW | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        if (rc < 0) { ret = rc; break; }
        struct k_timespec ts[2];
        if (tv) {
            ts[0].tv_sec = tv[0].tv_sec; ts[0].tv_nsec = tv[0].tv_usec * 1000L;
            ts[1].tv_sec = tv[1].tv_sec; ts[1].tv_nsec = tv[1].tv_usec * 1000L;
        }
        ret = sc4(__NR_utimensat, AT_FDCWD, (long)p1, tv ? (long)ts : 0, 0);
        break;
    }
#endif
    case __NR_utimensat: {
        if (!a2) {
            if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
                fd_is_ro((int)a1, p1, p2)) {
                ret = -EROFS;
            } else {
                ret = sc4(__NR_utimensat, a1, 0, a3, a4);
            }
        } else {
            int ovl_on = dyn_mnt_has_overlay();
            int follow = !(a4 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2,
                                             (follow ? RP_FOLLOW : 0) | RP_CHECK_RO,
                                             p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
            if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
            ret = rc < 0 ? rc : sc4(__NR_utimensat, AT_FDCWD, (long)p1, a3, a4);
        }
        break;
    }
    case __NR_chdir: {
        int dyn_on = dyn_mnt_active();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW, p1, PATH_MAX_LEN,
                                         dyn_on ? p2 : NULL, dyn_on ? PATH_MAX_LEN : 0, sc);
        ret = rc < 0 ? rc : sc1(__NR_chdir, (long)p1);
        if (ret == 0 && __builtin_expect(dyn_on, 0)) dmnt_cwd_set(p1, p2);
        break;
    }
    case __NR_chroot:
        ret = handle_chroot_syscall((const char *)a1, p1, p2, sc);
        break;
    case __NR_getcwd: {
        long r = sc2(__NR_getcwd, (long)p1, PATH_MAX_LEN);
        if (r < 0) {
            ret = r;
        } else {
            int resolved = 0;
            if (__builtin_expect(dyn_mnt_active(), 0)) {
                resolved = dmnt_cwd_lookup(p1, p2, PATH_MAX_LEN);
            }
            if (!resolved && strip_rootfs_prefix(p1, p2, PATH_MAX_LEN) != 1) {
                size_t l = c_strlen(p1);
                memcpy(p2, p1, l + 1);
            }
            size_t need = c_strlen(p2) + 1;
            if (need > (size_t)a2) ret = -ERANGE;
            else { memcpy((void *)a1, p2, need); ret = (long)need; }
        }
        break;
    }
    case __NR_statfs: {
        int check_ro = dyn_mnt_active() || __builtin_expect(g_has_ro_binds, 0);
        int need_vp = vdev_has_sys_dev_char_filter() || check_ro;
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW, p1, PATH_MAX_LEN,
                                         need_vp ? p2 : NULL, need_vp ? PATH_MAX_LEN : 0, sc);
        ret = rc < 0 ? rc : sc2(__NR_statfs, (long)p1, a2);
        if (ret == 0 && a2) {
            if (vdev_has_sys_dev_char_filter()) vdev_patch_sysfs_statfs(p2, (void *)a2);
            if (__builtin_expect(check_ro, 0) && vpath_or_procfd_is_ro(p2, c_strlen(p2))) {
                patch_statfs_rdonly((void *)a2);
            }
        }
        break;
    }
    case __NR_fstatfs:
        ret = sc2(__NR_fstatfs, a1, a2);
        if (ret == 0 && a2) {
            if (vdev_has_sys_dev_char_filter()) {
                vdev_patch_fd_statfs((int)a1, (void *)a2, p1, p2);
            }
            if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
                fd_is_ro((int)a1, p1, p2)) {
                patch_statfs_rdonly((void *)a2);
            }
        }
        break;
    case __NR_getxattr:
    case __NR_lgetxattr: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, nr == __NR_getxattr, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc4(nr, (long)p1, a2, a3, a4);
        break;
    }
    case __NR_listxattr:
    case __NR_llistxattr: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, nr == __NR_listxattr, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(nr, (long)p1, a2, a3);
        break;
    }
    case __NR_setxattr:
    case __NR_lsetxattr: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1,
                                         (nr == __NR_setxattr ? RP_FOLLOW : 0) | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        ret = rc < 0 ? rc : sc5(nr, (long)p1, a2, a3, a4, a5);
        break;
    }
    case __NR_removexattr:
    case __NR_lremovexattr: {
        int ovl_on = dyn_mnt_has_overlay();
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1,
                                         (nr == __NR_removexattr ? RP_FOLLOW : 0) | RP_CHECK_RO,
                                         p1, PATH_MAX_LEN, ovl_on ? p2 : NULL, ovl_on ? PATH_MAX_LEN : 0, sc);
        if (rc >= 0 && __builtin_expect(ovl_on, 0)) rc = (int)ovl_prepare_mutate_existing(p2, 0, p1, PATH_MAX_LEN);
        ret = rc < 0 ? rc : sc2(nr, (long)p1, a2);
        break;
    }
    case __NR_fsetxattr:
        if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
            fd_is_ro((int)a1, p1, p2)) {
            ret = -EROFS;
        } else {
            ret = sc5(__NR_fsetxattr, a1, a2, a3, a4, a5);
        }
        break;
    case __NR_fremovexattr:
        if (__builtin_expect((dyn_mnt_active() || g_has_ro_binds) && (int)a1 >= 0, 0) &&
            fd_is_ro((int)a1, p1, p2)) {
            ret = -EROFS;
        } else {
            ret = sc2(__NR_fremovexattr, a1, a2);
        }
        break;
    case __NR_inotify_add_watch: {
        int follow = !(((uint32_t)a3) & 0x02000000U); /* IN_DONT_FOLLOW */
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a2, follow, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_inotify_add_watch, a1, (long)p1, a3);
        break;
    }

    /* --- Sockets & Ioctl --- */
    case __NR_socket:
        if (vusb_is_enabled() && a1 == K_AF_NETLINK && a3 == K_NETLINK_KOBJECT_UEVENT &&
            ((int)(a2 & 0xFFL) == SOCK_DGRAM || (int)(a2 & 0xFFL) == SOCK_RAW)) {
            release_slot_now(slot_idx);
            ret = vdev_open_uevent_socket(a2);
            break;
        }
        ret = sc3(__NR_socket, a1, a2, a3);
        if (vdev_uevent_enabled() && (ret == -EACCES || ret == -EPERM) &&
            a1 == K_AF_NETLINK && a3 == K_NETLINK_KOBJECT_UEVENT) {
            release_slot_now(slot_idx);
            ret = vdev_open_uevent_socket(a2);
        }
        break;
    case __NR_connect:
        ret = handle_sock_unix(nr, a1, (const struct sockaddr *)a2, a3, p1, sc, slot_idx);
        break;
    case __NR_bind:
        if (vdev_uevent_enabled() && vdev_is_uevent_fd((int)a1)) {
            if (!a2) {
                ret = -EFAULT;
            } else if (a3 < (long)sizeof(struct k_sockaddr_nl)) {
                ret = -EINVAL;
            } else {
                struct k_sockaddr_nl sa;
                memcpy(&sa, (const void *)a2, sizeof(sa));
                ret = (sa.nl_family == K_AF_NETLINK) ? 0 : -EINVAL;
            }
            break;
        }
        ret = handle_sock_unix(nr, a1, (const struct sockaddr *)a2, a3, p1, sc, slot_idx);
        break;
    case __NR_listen:
        ret = sc2(__NR_listen, a1, a2);
        if (ret == 0) net_tcp_on_listen((int)a1);
        break;
    case __NR_accept4:
        release_slot_now(slot_idx);
        ret = sc4(__NR_accept4, a1, a2, a3, a4);
        if (ret >= 0) net_tcp_on_accept((int)ret);
        break;
    case __NR_sendto:
        ret = handle_sendto_nl(a1, (const void *)a2, (size_t)a3, a4, (const void *)a5, a6);
        break;
    case __NR_sendmsg:
        ret = handle_sendmsg(a1, (const struct k_msghdr *)a2, a3);
        break;
    case __NR_recvmsg:
        ret = handle_recvmsg(a1, (struct k_msghdr *)a2, a3, p1, slot_idx);
        break;
    case __NR_getsockname:
        ret = handle_getsockname_syscall(a1, a2, a3);
        break;
    case __NR_getpeername:
        if (vinput_is_enabled() && vinput_identify_fd((int)a1, NULL, NULL, NULL, NULL)) {
            ret = -ENOTSOCK;
            break;
        }
        ret = sc3(__NR_getpeername, a1, a2, a3);
        if (ret == 0 && a2 && a3) {
            uint32_t alen = 0;
            memcpy(&alen, (const void *)a3, sizeof(alen));
            if (alen >= sizeof(sa_family_t)) {
                uint16_t fam = 0;
                memcpy(&fam, (const void *)a2, sizeof(fam));
                if (fam == K_AF_INET || fam == K_AF_INET6) {
                    net_tcp_on_sock_query((int)a1, 1);
                }
            }
        }
        break;
    case __NR_getsockopt:
        ret = handle_getsockopt_syscall(a1, a2, a3, a4, a5);
        break;
    case __NR_ioctl:
        ret = handle_ioctl_syscall(a1, a2, a3, slot_idx);
        break;

    default:
        return 0;
    }

    *ret_out = ret;
    return 1;
}
