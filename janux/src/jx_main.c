/* Included by janux/janux.c (Unity Build).
 * Host segment discovery, VA limit detection, CLI argument parsing, environment hygiene, and c_main.
 */

static int is_valid_guest_user(const char *s) {
    if (!s || !s[0] || c_strcmp(s, "root") == 0) return 0;
    for (size_t n = 0; s[n]; n++) {
        char c = s[n];
        int ok = (c >= 'a' && c <= 'z') || c == '_' ||
                 (n > 0 && ((c >= '0' && c <= '9') || c == '-'));
        if (!ok || n >= 32) return 0;
    }
    return 1;
}

static int is_valid_ro_writable(const char *s) {
    if (!s || s[0] != '/') return 0;
    size_t len = c_strlen(s);
    if (len >= PATH_MAX_LEN) return 0;
    while (len > 1 && s[len - 1] == '/') len--;
    if (len < 2) return 0; /* reject "/" */
    size_t i = 0;
    while (i < len) {
        while (i < len && s[i] == '/') i++;
        size_t start = i;
        while (i < len && s[i] != '/') i++;
        size_t clen = i - start;
        if (clen == 1 && s[start] == '.') return 0;
        if (clen == 2 && s[start] == '.' && s[start + 1] == '.') return 0;
    }
    return 1;
}

static void record_host_segs(unsigned long at_phdr, unsigned long at_phnum, unsigned long at_phent) {
    g_nhost_segs = 0;
    if (at_phdr && at_phnum > 0 && at_phnum <= 64 && at_phent == sizeof(Elf64_Phdr)) {
        const Elf64_Phdr *phdrs = (const Elf64_Phdr *)(uintptr_t)at_phdr;
        uintptr_t bias = 0;
        int has_bias = 0;
        for (unsigned long i = 0; i < at_phnum; i++) {
            if (phdrs[i].p_type == PT_PHDR) {
                bias = (uintptr_t)at_phdr - phdrs[i].p_vaddr;
                has_bias = 1;
                break;
            }
        }
        if (!has_bias) {
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type == PT_LOAD) {
                    bias = (uintptr_t)__executable_start - phdrs[i].p_vaddr;
                    has_bias = 1;
                    break;
                }
            }
        }
        if (has_bias) {
            int overflow = 0;
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type != PT_LOAD || phdrs[i].p_memsz == 0) continue;
                uintptr_t lo = page_down(bias + phdrs[i].p_vaddr);
                uintptr_t hi = page_up(bias + phdrs[i].p_vaddr + phdrs[i].p_memsz);
                if (hi <= lo) continue;
                if (g_nhost_segs >= MAX_HOST_SEGS) { overflow = 1; break; }
                g_host_segs[g_nhost_segs].lo = lo;
                g_host_segs[g_nhost_segs].hi = hi;
                g_nhost_segs++;
            }
            if (overflow) g_nhost_segs = 0;
        }
    }
    if (g_nhost_segs == 0) {
        g_host_segs[0].lo = page_down((uintptr_t)__executable_start);
        g_host_segs[0].hi = page_up((uintptr_t)_end);
        g_nhost_segs = 1;
    }
}

struct va_maps_ctx {
    uintptr_t max_hi;
};

static int detect_va_maps_cb(const struct jx_map_entry *e, void *ctx_ptr) {
    struct va_maps_ctx *ctx = (struct va_maps_ctx *)ctx_ptr;
    /* Ignore kernel-half special VMAs such as x86_64 [vsyscall] */
    if (e->hi < (1ULL << 57) && e->hi > ctx->max_hi) ctx->max_hi = e->hi;
    if (e->pathname[0] == '[' && e->pathname[1] == 'v' && g_nvdso_segs < MAX_VDSO_SEGS) {
        g_vdso_segs[g_nvdso_segs].lo = e->lo;
        g_vdso_segs[g_nvdso_segs].hi = e->hi;
        g_nvdso_segs++;
    }
    return 1;
}

static uintptr_t detect_va_limit(uintptr_t init_sp) {
    struct va_maps_ctx vctx = { .max_hi = init_sp };
    g_nvdso_segs = 0;
    char buf[512];
    char line[256];
    (void)jx_maps_iter(buf, sizeof(buf), line, sizeof(line), detect_va_maps_cb, &vctx);

    if (g_nvdso_segs == 0 && g_vdso_ehdr) {
        uintptr_t vlo = page_down((uintptr_t)g_vdso_ehdr);
        g_vdso_segs[0].lo = vlo;
        g_vdso_segs[0].hi = vlo + 2UL * g_page_size;
        g_nvdso_segs = 1;
    }

    uintptr_t lim = 1ULL << 39;
    while (lim < vctx.max_hi && lim < (1ULL << 56)) lim <<= 1;
    while (lim < (1ULL << 56)) {
        long p = sc6(__NR_mmap, (long)lim, (long)g_page_size, PROT_NONE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p < 0 && p > -4096) break;
        uintptr_t got = (uintptr_t)p;
        (void)sc2(__NR_munmap, p, (long)g_page_size);
        if (got < lim) break;
        lim <<= 1;
    }
#if defined(__x86_64__)
    if (lim > g_page_size) lim -= g_page_size;
#endif
    return lim;
}

static void probe_memfd_caps(void) {
    int fd = (int)sc2(__NR_memfd_create, (long)"jx-probe", K_MFD_CLOEXEC | K_MFD_ALLOW_SEALING);
    if (fd < 0) return;
    char p[40];
    fmt_proc_fd(p, fd);
    long ro = sc4(__NR_openat, AT_FDCWD, (long)p, O_RDONLY | O_CLOEXEC, 0);
    if (ro >= 0) (void)sc1(__NR_close, ro);
    long fw = sc3(__NR_fcntl, fd, K_F_ADD_SEALS, K_F_SEAL_FUTURE_WRITE);
    if (fw == 0) g_memfd_fw_support = 1;
    if (ro == -EACCES && fw < 0) g_memfd_need_nosys = 1;
    (void)sc1(__NR_close, fd);
}

void c_main(unsigned long *init_sp) {
    int argc = (int)init_sp[0];
    char **argv = (char **)(init_sp + 1);
    char **envp = argv + argc + 1;
    char **ep = envp;
    while (*ep) ep++;
    unsigned long *auxv = (unsigned long *)(ep + 1);
    unsigned long at_phdr = 0, at_phnum = 0, at_phent = 0;
    for (size_t i = 0; auxv[i] != AT_NULL; i += 2) {
        if (auxv[i] == AT_SYSINFO_EHDR) g_vdso_ehdr = auxv[i + 1];
        if (auxv[i] == AT_PAGESZ && auxv[i + 1] >= 4096) g_page_size = auxv[i + 1];
        if (auxv[i] == AT_HWCAP) { g_hwcap = auxv[i + 1]; g_has_hwcap = 1; }
        if (auxv[i] == AT_HWCAP2) { g_hwcap2 = auxv[i + 1]; g_has_hwcap2 = 1; }
        if (auxv[i] == AT_CLKTCK) { g_clktck = auxv[i + 1]; g_has_clktck = 1; }
        if (auxv[i] == AT_PHDR) at_phdr = auxv[i + 1];
        if (auxv[i] == AT_PHNUM) at_phnum = auxv[i + 1];
        if (auxv[i] == AT_PHENT) at_phent = auxv[i + 1];
    }

    const char *guest_user = NULL;
    int ro_root = 0;
    const char *ro_writables[MAX_RO_WRITABLES];
    int n_ro_writables = 0;
    int argi = 1;
    while (argi < argc && argv[argi][0] == '-') {
        if (c_strcmp(argv[argi], "--no-fake-root") == 0) {
            g_fake_root = 0;
            argi++;
        } else if (c_strcmp(argv[argi], "--ro-root") == 0) {
            ro_root = 1;
            argi++;
        } else if (c_strcmp(argv[argi], "-w") == 0) {
            if (argi + 1 >= argc || !is_valid_ro_writable(argv[argi + 1])) {
                write_str(2, "janux: invalid -w guest path\n");
                sc1(__NR_exit_group, 2);
            }
            if (n_ro_writables >= MAX_RO_WRITABLES) {
                die("too many -w writable paths (max 128)", 0);
            }
            ro_writables[n_ro_writables++] = argv[argi + 1];
            argi += 2;
        } else if (c_strcmp(argv[argi], "--user") == 0 && argi + 1 < argc) {
            guest_user = argv[argi + 1];
            if (!is_valid_guest_user(guest_user)) {
                write_str(2, "janux: invalid --user\n");
                sc1(__NR_exit_group, 2);
            }
            argi += 2;
        } else if (c_strcmp(argv[argi], "-b") == 0 && argi + 1 < argc) {
            add_bind_mount(argv[argi + 1]);
            argi += 2;
        } else if (c_strcmp(argv[argi], "--") == 0) {
            argi++;
            break;
        } else {
            break;
        }
    }
#if !JANUX_ENABLE_DYN_MOUNT
    if (ro_root || n_ro_writables > 0) {
        write_str(2, "janux: --ro-root/-w requires JANUX_ENABLE_DYN_MOUNT=1\n");
        sc1(__NR_exit_group, 2);
    }
#endif
    if (argc - argi < 2) {
        write_str(2, "usage: janux [--no-fake-root] [--user <name>] [--ro-root] [-w <guest_path>]... [-b host[:guest[:ro|:rw]]]... <rootfs_dir> <guest_cmd> [args...]\n");
        sc1(__NR_exit_group, 2);
    }

    g_real_uid = (uint32_t)sc0(__NR_getuid);
    g_real_gid = (uint32_t)sc0(__NR_getgid);
    if (!g_fake_root) {
        g_ruid = g_euid = g_suid = g_fsuid = g_real_uid;
        g_rgid = g_egid = g_sgid = g_fsgid = g_real_gid;
    }
    record_host_segs(at_phdr, at_phnum, at_phent);
    g_host_text_lo = page_down((uintptr_t)__executable_start);
    g_host_text_hi = page_up((uintptr_t)_etext);
    g_orig_brk = (uintptr_t)sc1(__NR_brk, 0);
    g_va_limit = detect_va_limit((uintptr_t)init_sp);
    if (argc > 0 && argv[0]) {
        uintptr_t lo = (uintptr_t)argv[0];
        uintptr_t cur = lo;
        int ok = 1;
        for (int i = 0; i < argc; i++) {
            if (!argv[i] || (uintptr_t)argv[i] != cur) {
                ok = 0;
                break;
            }
            size_t l = c_strlen(argv[i]) + 1;
            if (cur > ~(uintptr_t)0 - l) {
                ok = 0;
                break;
            }
            cur += l;
        }
        if (ok && cur > lo) {
            uintptr_t plo = page_down(lo);
            uintptr_t phi = page_up(cur);
            if (phi > plo) {
                g_host_argv_lo = lo;
                g_host_argv_hi = cur;
                g_argv_page_lo = plo;
                g_argv_page_hi = phi;
            }
        }
    }

    long arena = sc6(__NR_mmap, 0, (long)HOST_ARENA_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena < 0 && arena > -4096) die("mmap host arena failed", arena);
    g_host_arena = (uint8_t *)arena;

    long spool = sc6(__NR_mmap, 0, (long)SCRATCH_POOL_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (spool < 0 && spool > -4096) die("mmap scratch pool failed", spool);
    g_scratch_pool = (struct scratch_slot *)spool;
    g_scratch_pid = (uint32_t)sc0(__NR_getpid);

    long rr = canonicalize_path(argv[argi], O_RDONLY | O_DIRECTORY, g_rootfs, sizeof(g_rootfs));
    if (rr <= 0) die("cannot open rootfs directory", rr);
    g_rootfs_len = (size_t)rr;
    g_rootfs_canon = 1;
    long cr = sc1(__NR_chdir, (long)g_rootfs);
    if (cr < 0) die("chdir(rootfs) failed", cr);
    init_ipc_dir();
    dir_cache_init();
    vinput_init();
    vusb_init();
    if (ro_root) dmnt_init_ro_root(ro_writables, n_ro_writables);

    /* Provide clean default guest env and strip Android/host-path variables (e.g. Zygote TMPDIR) */
    size_t env_map_sz = page_up((size_t)(MAX_EXEC_ENVS + 1) * sizeof(char *));
    long env_map = sc6(__NR_mmap, 0, (long)env_map_sz, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (env_map < 0 && env_map > -4096) die("mmap guest env failed", env_map);
    char **guest_env = (char **)env_map;
    int ge = 0;
    char path_env[] = "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    char home_env[64];
    char tmp_env[]  = "TMPDIR=/tmp";
    char term_env[] = "TERM=xterm-256color";
    char user_env[64];
    char logname_env[64];
    if (guest_user) {
        size_t ul = c_strlen(guest_user);
        memcpy(home_env, "HOME=/home/", 11);
        memcpy(home_env + 11, guest_user, ul + 1);
        memcpy(user_env, "USER=", 5);
        memcpy(user_env + 5, guest_user, ul + 1);
        memcpy(logname_env, "LOGNAME=", 8);
        memcpy(logname_env + 8, guest_user, ul + 1);
        char host_home[PATH_MAX_LEN];
        if (resolve_guest_path(AT_FDCWD, home_env + 5, 1, host_home, sizeof(host_home), NULL, 0) == 0) {
            (void)sc1(__NR_chdir, (long)host_home);
        }
    } else {
        memcpy(home_env, "HOME=/root", 11);
        memcpy(user_env, "USER=root", 10);
    }
    int has_term = 0, has_user = 0;
    for (int i = 0; envp[i]; i++) {
#if JANUX_ENABLE_TEST_HOOKS
        if (c_strcmp(envp[i], "ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1") == 0) g_test_force_execmod = 1;
#endif
        if (c_strncmp(envp[i], "ORONIX_ALLOW_PTRACE_ATTACH=", 27) == 0) {
            int allow = (envp[i][27] == '1' && envp[i][28] == '\0');
            __atomic_store_n(&g_allow_ptrace_attach, allow, __ATOMIC_RELEASE);
        }
        if (c_strncmp(envp[i], "PATH=", 5) == 0) continue;
        if (c_strncmp(envp[i], "HOME=", 5) == 0) continue;
        if (c_strncmp(envp[i], "TMPDIR=", 7) == 0) continue;
        if (c_strncmp(envp[i], "TMP=", 4) == 0) continue;
        if (c_strncmp(envp[i], "TEMP=", 5) == 0) continue;
        if (c_strncmp(envp[i], "LD_", 3) == 0) continue;
        if (c_strncmp(envp[i], "NIX_", 4) == 0) continue;
        if (c_strncmp(envp[i], "ANDROID_", 8) == 0) continue;
        if (c_strncmp(envp[i], "BOOTCLASSPATH=", 14) == 0) continue;
        if (c_strncmp(envp[i], "DEX2OATBOOTCLASSPATH=", 21) == 0) continue;
        if (c_strncmp(envp[i], "SYSTEMSERVERCLASSPATH=", 22) == 0) continue;
        if (c_strncmp(envp[i], "STANDALONE_SYSTEMSERVER_JARS=", 29) == 0) continue;
        if (guest_user && (c_strncmp(envp[i], "USER=", 5) == 0 || c_strncmp(envp[i], "LOGNAME=", 8) == 0)) continue;
        if (c_strncmp(envp[i], "TERM=", 5) == 0) has_term = 1;
        if (c_strncmp(envp[i], "USER=", 5) == 0) has_user = 1;
        if (ge >= MAX_EXEC_ENVS - 8) die("initial environment too large", -E2BIG);
        guest_env[ge++] = envp[i];
    }
    guest_env[ge++] = path_env;
    guest_env[ge++] = home_env;
    guest_env[ge++] = tmp_env;
    if (!has_term) guest_env[ge++] = term_env;
    if (guest_user) {
        guest_env[ge++] = user_env;
        guest_env[ge++] = logname_env;
    } else if (!has_user && g_fake_root) {
        guest_env[ge++] = user_env;
    }
    guest_env[ge] = NULL;

    uintptr_t entry = 0, sp = 0;
    int rc = exec_guest_image(AT_FDCWD, argv[argi + 1], &argv[argi + 1], guest_env, 0, 0, NULL, &entry, &sp);
    (void)sc2(__NR_munmap, env_map, (long)env_map_sz);
    if (rc < 0) die("failed to load initial guest ELF", rc);

    probe_memfd_caps();
    install_seccomp_and_sigsys();
    enter_guest(entry, sp);
}
