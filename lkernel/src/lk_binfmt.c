/* Included by lkernel/lkernel.c (Unity Build).
 * Heterogeneous ELF binfmt (e.g. box64 on arm64) and Chromium/Electron --no-sandbox hook.
 * Gated by LKERNEL_ENABLE_BINFMT; compiles down to zero-cost inline stubs when disabled.
 */

#if LKERNEL_ENABLE_BINFMT

static int has_entry_nofollow(int dfd, const char *name) {
    struct stat st;
    return sc4(__NR_newfstatat, dfd, (long)name, (long)&st, AT_SYMLINK_NOFOLLOW) == 0;
}

/* Match AppCatalog's Chromium/Electron directory markers so terminal/wrapper launches need no whitelist. */
static int should_inject_no_sandbox(char *host_path, int argc, char **argv, int envc, char **envp) {
    int enabled = 0;
    for (int i = 0; i < envc; i++) {
        if (c_strcmp(envp[i], "ORONIX_NO_SANDBOX=1") == 0) enabled = 1;
        else if (c_strncmp(envp[i], "ELECTRON_RUN_AS_NODE=", 21) == 0 &&
                 envp[i][21] != '\0' && c_strcmp(envp[i] + 21, "0") != 0) return 0;
    }
    if (!enabled || argc <= 0 || argc >= MAX_EXEC_ARGS) return 0;

    size_t hlen = c_strlen(host_path), slash = hlen;
    while (slash > 0 && host_path[slash - 1] != '/') slash--;
    const char *base = host_path + slash;
    if (c_strcmp(base, "chrome-sandbox") == 0 || ends_with(base, "crashpad_handler")) return 0;

    for (int i = 1; i < argc; i++) {
        if (c_strcmp(argv[i], "--") == 0) break;
        if (c_strcmp(argv[i], "--no-sandbox") == 0 || c_strncmp(argv[i], "--type=", 7) == 0) return 0;
    }

    char saved = '\0';
    const char *dir = "/";
    if (slash > 1) {
        saved = host_path[slash - 1];
        host_path[slash - 1] = '\0';
        dir = host_path;
    }
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)dir, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (slash > 1) host_path[slash - 1] = saved;
    if (dfd < 0) return 0;

    int hit = has_entry_nofollow(dfd, "icudtl.dat")
        && has_entry_nofollow(dfd, "resources.pak")
        && has_entry_nofollow(dfd, "chrome_100_percent.pak")
        && !has_entry_nofollow(dfd, "libcef.so");
    sc1(__NR_close, dfd);
    return hit;
}

static const char *exec_env_get(int envc, char **envp, const char *key, size_t klen) {
    for (int i = 0; i < envc; i++) {
        if (c_strncmp(envp[i], key, klen) == 0 && envp[i][klen] == '=') {
            return envp[i] + klen + 1;
        }
    }
    return NULL;
}

static int binfmt_probe_path(const char *cand, char *out_vpath, size_t out_sz) {
    size_t cl = c_strlen(cand);
    if (cl == 0 || cl + 1 > out_sz) return 0;
    char probe_host[PATH_MAX_LEN];
    if (resolve_guest_path(AT_FDCWD, cand, RP_FOLLOW | RP_EXIST,
                           probe_host, sizeof(probe_host), NULL, 0) < 0) {
        return 0;
    }
    struct stat st;
    if (sc4(__NR_newfstatat, AT_FDCWD, (long)probe_host, (long)&st, 0) != 0 || !S_ISREG(st.st_mode)) {
        return 0;
    }
    if (sc3(__NR_faccessat, AT_FDCWD, (long)probe_host, X_OK) != 0) return 0;
    memcpy(out_vpath, cand, cl + 1);
    return 1;
}

static int find_binfmt_interp(uint16_t e_machine, int envc, char **envp, char *out_vpath, size_t out_sz) {
    const char *dis = exec_env_get(envc, envp, "ORONIX_BINFMT_DISABLE", 21);
    if (dis && c_strcmp(dis, "1") == 0) return 0;

    const char *ov = NULL;
    if (e_machine == EM_X86_64) {
        ov = exec_env_get(envc, envp, "ORONIX_BINFMT_X86_64", 20);
    } else if (e_machine == EM_386) {
        ov = exec_env_get(envc, envp, "ORONIX_BINFMT_I386", 18);
        if (ov && ov[0] == '/' && binfmt_probe_path(ov, out_vpath, out_sz)) return 1;
        ov = exec_env_get(envc, envp, "ORONIX_BINFMT_X86_64", 20);
    }
    if (ov && ov[0] == '/' && binfmt_probe_path(ov, out_vpath, out_sz)) {
        return 1;
    }

#if TARGET_ELF_MACHINE == EM_AARCH64
    const char *path_env = exec_env_get(envc, envp, "PATH", 4);
    if (path_env && path_env[0]) {
        char cand[PATH_MAX_LEN];
        const char *p = path_env;
        while (*p) {
            const char *start = p;
            while (*p && *p != ':') p++;
            size_t dlen = (size_t)(p - start);
            if (*p == ':') p++;
            if (dlen == 0) continue;
            while (dlen > 1 && start[dlen - 1] == '/') dlen--;
            int need_slash = !(dlen == 1 && start[0] == '/');
            if (dlen + (size_t)need_slash + 6 < sizeof(cand)) {
                memcpy(cand, start, dlen);
                size_t pos = dlen;
                if (need_slash) cand[pos++] = '/';
                memcpy(cand + pos, "box64", 6);
                if (binfmt_probe_path(cand, out_vpath, out_sz)) return 1;
            }
        }
    }
    if (binfmt_probe_path("/usr/local/bin/box64", out_vpath, out_sz)) return 1;
    if (binfmt_probe_path("/usr/bin/box64", out_vpath, out_sz)) return 1;
    if (binfmt_probe_path("/root/.nix-profile/bin/box64", out_vpath, out_sz)) return 1;
    if (binfmt_probe_path("/run/current-system/sw/bin/box64", out_vpath, out_sz)) return 1;
#endif
    return 0;
}

static int binfmt_match_foreign_elf(const char *hdr, long n, int envc, char **envp,
                                    char *interp_vpath, size_t interp_sz) {
    if (n < (long)sizeof(Elf32_Ehdr) ||
        (unsigned char)hdr[EI_MAG0] != ELFMAG0 || hdr[EI_MAG1] != ELFMAG1 ||
        hdr[EI_MAG2] != ELFMAG2 || hdr[EI_MAG3] != ELFMAG3 ||
        (unsigned char)hdr[EI_DATA] != ELFDATA2LSB) {
        return 0;
    }
    uint16_t e_type = 0, e_machine = 0;
    memcpy(&e_type, hdr + 16, 2);
    memcpy(&e_machine, hdr + 18, 2);
    uint8_t e_class = (uint8_t)hdr[EI_CLASS];
    int is_x86_64 = (e_machine == EM_X86_64 && e_class == ELFCLASS64);
    int is_i386   = (e_machine == EM_386 && e_class == ELFCLASS32);
    if (e_machine == TARGET_ELF_MACHINE || !(is_x86_64 || is_i386) ||
        (e_type != ET_EXEC && e_type != ET_DYN)) {
        return 0;
    }
    return find_binfmt_interp(e_machine, envc, envp, interp_vpath, interp_sz);
}

#else /* !LKERNEL_ENABLE_BINFMT */

static inline int should_inject_no_sandbox(char *host_path, int argc, char **argv,
                                           int envc, char **envp) {
    (void)host_path; (void)argc; (void)argv; (void)envc; (void)envp;
    return 0;
}

static inline int binfmt_match_foreign_elf(const char *hdr, long n, int envc, char **envp,
                                           char *interp_vpath, size_t interp_sz) {
    (void)hdr; (void)n; (void)envc; (void)envp; (void)interp_vpath; (void)interp_sz;
    return 0;
}

#endif /* LKERNEL_ENABLE_BINFMT */
