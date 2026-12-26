/* Included by janux/janux.c (Unity Build).
 * Userspace ELF64 & #! shebang loader, sibling de-threading, guest address-space teardown,
 * auxv/stack builder, and comm/cmdline stealth.
 */

struct loaded_elf {
    uintptr_t entry;
    uintptr_t load_bias;
    uintptr_t phdr_addr;
    uint16_t  phent;
    uint16_t  phnum;
    int       has_interp;
    char      interp[PATH_MAX_LEN];
};

static int pf_to_prot(uint32_t f) {
    int p = 0;
    if (f & PF_R) p |= PROT_READ;
    if (f & PF_W) p |= PROT_WRITE;
    if (f & PF_X) p |= PROT_EXEC;
    return p;
}

static int load_elf_file(int fd, struct loaded_elf *out, int is_main) {
    Elf64_Ehdr eh;
    if (pread_all(fd, &eh, sizeof(eh), 0) != (long)sizeof(eh)) return -ENOEXEC;
    if (eh.e_ident[EI_MAG0] != ELFMAG0 || eh.e_ident[EI_MAG1] != ELFMAG1 ||
        eh.e_ident[EI_MAG2] != ELFMAG2 || eh.e_ident[EI_MAG3] != ELFMAG3 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 || eh.e_machine != TARGET_ELF_MACHINE)
        return -ENOEXEC;
    if (eh.e_type != ET_EXEC && eh.e_type != ET_DYN) return -ENOEXEC;
    if (eh.e_phnum == 0 || eh.e_phnum > 64 || eh.e_phentsize != sizeof(Elf64_Phdr))
        return -ENOEXEC;

    Elf64_Phdr phdrs[64];
    size_t ph_bytes = (size_t)eh.e_phnum * sizeof(Elf64_Phdr);
    if (pread_all(fd, phdrs, ph_bytes, eh.e_phoff) != (long)ph_bytes) return -ENOEXEC;

    uintptr_t min_va = ~(uintptr_t)0;
    uintptr_t max_va = 0;
    out->has_interp = 0;
    out->phdr_addr = 0;

    uintptr_t mask = g_page_size - 1UL;
    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        if (phdrs[i].p_type == PT_LOAD) {
            if (phdrs[i].p_filesz > phdrs[i].p_memsz) return -ENOEXEC;
            if (phdrs[i].p_vaddr > ~(uintptr_t)0 - phdrs[i].p_memsz) return -ENOMEM;
            uintptr_t raw_end = phdrs[i].p_vaddr + phdrs[i].p_memsz;
            if (raw_end > ~(uintptr_t)0 - mask) return -ENOMEM;
            uintptr_t s = page_down(phdrs[i].p_vaddr);
            uintptr_t e = page_up(raw_end);
            if (eh.e_type == ET_EXEC && g_va_limit && (s >= g_va_limit || e > g_va_limit)) {
                return -ENOMEM;
            }
            if (s < min_va) min_va = s;
            if (e > max_va) max_va = e;
        } else if (phdrs[i].p_type == PT_INTERP) {
            if (phdrs[i].p_filesz == 0 || phdrs[i].p_filesz >= sizeof(out->interp)) return -ENOEXEC;
            if (pread_all(fd, out->interp, phdrs[i].p_filesz, phdrs[i].p_offset) != (long)phdrs[i].p_filesz)
                return -ENOEXEC;
            out->interp[phdrs[i].p_filesz] = '\0';
            out->has_interp = 1;
        }
    }
    if (min_va >= max_va) return -ENOEXEC;

    uintptr_t bias = 0;
    if (eh.e_type == ET_DYN) {
        size_t span = max_va - min_va;
        /* Hint a low PIE base above the 4 GiB range so the main executable precedes top-down
         * mmap/dlopen libraries in /proc/self/maps (even on 39-bit ARM64 with Chromium VA). */
        uintptr_t hint = is_main ? (uintptr_t)0x100000000ULL : 0;
        long base = sc6(__NR_mmap, (long)hint, (long)span, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (base < 0 && base > -4096) return (int)base;
        bias = (uintptr_t)base - min_va;
    }

    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr *ph = &phdrs[i];
        if (ph->p_type == PT_PHDR) {
            out->phdr_addr = bias + ph->p_vaddr;
            continue;
        }
        if (ph->p_type != PT_LOAD) continue;

        if (out->phdr_addr == 0 && eh.e_phoff >= ph->p_offset &&
            eh.e_phoff < ph->p_offset + ph->p_filesz) {
            out->phdr_addr = bias + ph->p_vaddr + (eh.e_phoff - ph->p_offset);
        }

        uintptr_t seg_start = page_down(bias + ph->p_vaddr);
        uintptr_t seg_file_end = bias + ph->p_vaddr + ph->p_filesz;
        uintptr_t seg_file_page_end = page_up(seg_file_end);
        uintptr_t seg_mem_end = page_up(bias + ph->p_vaddr + ph->p_memsz);
        if (eh.e_type == ET_EXEC && g_argv_page_lo < g_argv_page_hi &&
            seg_start < g_argv_page_hi && seg_mem_end > g_argv_page_lo) {
            g_host_argv_lo = g_host_argv_hi = g_argv_page_lo = g_argv_page_hi = 0;
        }
        uint64_t file_off = page_down(ph->p_offset);
        int final_prot = pf_to_prot(ph->p_flags);
        int need_zero_tail = (ph->p_memsz > ph->p_filesz) && (seg_file_end < seg_file_page_end);
        int offset_mismatch = ((ph->p_vaddr & mask) != (ph->p_offset & mask));

        if (seg_file_page_end > seg_start) {
            size_t flen = seg_file_page_end - seg_start;
            int map_prot = need_zero_tail ? (final_prot | PROT_WRITE) : final_prot;
            long r = -1;
            if (!offset_mismatch) {
                r = sc6(__NR_mmap, (long)seg_start, (long)flen, map_prot,
                        MAP_PRIVATE | MAP_FIXED, fd, (long)file_off);
            }
            if (offset_mismatch || (r < 0 && r > -4096)) {
                /* Fallback for 16 KiB page offset mismatch or strict SELinux denying file-backed PROT_EXEC */
                long a = sc6(__NR_mmap, (long)seg_start, (long)flen, PROT_READ | PROT_WRITE,
                             MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
                if (a < 0 && a > -4096) return (int)a;
                if (ph->p_filesz > 0) {
                    long rd = pread_all(fd, (void *)(bias + ph->p_vaddr), ph->p_filesz, ph->p_offset);
                    if (rd != (long)ph->p_filesz) return rd < 0 ? (int)rd : -ENOEXEC;
                }
                if (final_prot & PROT_EXEC) flush_icache(seg_start, seg_start + flen);
                long mp = sc3(__NR_mprotect, (long)seg_start, (long)flen, final_prot);
                if (mp < 0) return (int)mp;
                need_zero_tail = 0;
            }
            if (need_zero_tail) {
                memset((void *)seg_file_end, 0, seg_file_page_end - seg_file_end);
                if (map_prot != final_prot) {
                    if (final_prot & PROT_EXEC) flush_icache(seg_start, seg_start + flen);
                    long mp = sc3(__NR_mprotect, (long)seg_start, (long)flen, final_prot);
                    if (mp < 0) return (int)mp;
                }
            }
        }

        if (seg_mem_end > seg_file_page_end) {
            long r = sc6(__NR_mmap, (long)seg_file_page_end, (long)(seg_mem_end - seg_file_page_end),
                         final_prot, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
            if (r < 0 && r > -4096) return (int)r;
        }
    }

    out->entry = bias + eh.e_entry;
    out->load_bias = bias;
    out->phent = eh.e_phentsize;
    out->phnum = eh.e_phnum;
    return 0;
}

static int is_zombie_task(int task_dfd, const char *name) {
    char spath[32];
    size_t nl = c_strlen(name);
    if (nl + 6 > sizeof(spath)) return 0;
    memcpy(spath, name, nl);
    memcpy(spath + nl, "/stat", 6);
    int fd = (int)sc4(__NR_openat, task_dfd, (long)spath, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 1;
    char buf[256];
    long n = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    sc1(__NR_close, fd);
    if (n <= 0) return 1;
    buf[n] = '\0';
    for (long i = n - 1; i >= 0; i--) {
        if (buf[i] == ')') return (i + 2 < n && (buf[i + 2] == 'Z' || buf[i + 2] == 'X'));
    }
    return 0;
}

/* proc_task_readdir truncates via next_tid() when a sibling exits mid-scan; check exact nr_threads. */
static int proc_nr_threads(void) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/status", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    char buf[2048];
    long n = sc3(__NR_read, fd, (long)buf, sizeof(buf) - 1);
    sc1(__NR_close, fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    for (long i = 0; i + 9 < n; i++) {
        if ((i == 0 || buf[i - 1] == '\n') && c_strncmp(buf + i, "Threads:", 8) == 0) {
            long j = i + 8;
            while (j < n && (buf[j] == ' ' || buf[j] == '\t')) j++;
            int cnt = 0;
            while (j < n && buf[j] >= '0' && buf[j] <= '9') cnt = cnt * 10 + (buf[j++] - '0');
            return cnt;
        }
    }
    return 0;
}

/* Kernel execve() terminates sibling threads before replacing VM; userspace execve() must do the same.
 * SIGSYS stays unmasked everywhere (SA_NODEFER), so tgkill(SIGSYS) wakes even blocked siblings cleanly. */
static void dethread_siblings(void) {
    long pid = sc0(__NR_getpid);
    long self = sc0(__NR_gettid);
    uint64_t owner = ((uint64_t)(uint32_t)pid << 32) | (uint32_t)self;
    __atomic_store_n(&g_dethread_owner, owner, __ATOMIC_RELEASE);
    struct k_timespec ts = { 0, 1000000L };
    for (int round = 0; round < 500; round++) {
        int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
        if (dfd < 0) break;
        int alive = 0, leader_zombie = 0, send = (round == 0 || (round & 3) == 0);
        char dbuf[4096];
        for (;;) {
            long n = sc3(__NR_getdents64, dfd, (long)dbuf, sizeof(dbuf));
            if (n <= 0) break;
            for (long pos = 0; pos < n; ) {
                struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
                if (d->d_name[0] >= '1' && d->d_name[0] <= '9') {
                    long tid = 0;
                    for (const char *s = d->d_name; *s >= '0' && *s <= '9'; s++) tid = tid * 10 + (*s - '0');
                    if (tid == self) {
                        /* current thread */
                    } else if (tid == pid && is_zombie_task(dfd, d->d_name)) {
                        leader_zombie = 1;
                    } else {
                        /* Count even -ESRCH entries since a dying sibling can truncate proc_task_readdir */
                        if (send) (void)sc3(__NR_tgkill, pid, tid, SIGSYS);
                        alive++;
                    }
                }
                pos += d->d_reclen;
            }
        }
        sc1(__NR_close, dfd);
        int expect = (self == pid || !leader_zombie) ? 1 : 2;
        if (alive == 0 && proc_nr_threads() <= expect) break;
        if (round < 4) (void)sc0(__NR_sched_yield);
        else (void)sc2(__NR_nanosleep, (long)&ts, 0);
    }
}

struct unmap_maps_ctx {
    struct addr_range *to_unmap;
    int count;
    int cap;
    int truncated;
    uintptr_t arena_lo;
    uintptr_t arena_hi;
    uintptr_t scratch_lo;
    uintptr_t scratch_hi;
};

static int unmap_maps_cb(const struct jx_map_entry *e, void *ctx_ptr) {
    struct unmap_maps_ctx *ctx = (struct unmap_maps_ctx *)ctx_ptr;
    /* Keep kernel special mappings: [vdso], [vvar], [vvar_vclock], [vsyscall] */
    if (e->pathname[0] == '[' && e->pathname[1] == 'v') return 1;

    struct addr_range pcs[64];
    int np = 1;
    pcs[0].lo = e->lo;
    pcs[0].hi = e->hi;
    for (int s = 0; s < g_nhost_segs && np > 0; s++) {
        carve_out_range(pcs, &np, 64, &ctx->truncated, g_host_segs[s].lo, g_host_segs[s].hi);
    }
    if (np > 0 && ctx->arena_lo) {
        carve_out_range(pcs, &np, 64, &ctx->truncated, ctx->arena_lo, ctx->arena_hi);
    }
    if (np > 0 && ctx->scratch_lo) {
        carve_out_range(pcs, &np, 64, &ctx->truncated, ctx->scratch_lo, ctx->scratch_hi);
    }
#if JANUX_ENABLE_DIR_CACHE
    if (np > 0 && g_shared_dir_gen) {
        uintptr_t dlo = (uintptr_t)g_shared_dir_gen;
        carve_out_range(pcs, &np, 64, &ctx->truncated, dlo, dlo + g_shared_dir_gen_sz);
    }
#endif
    if (np > 0 && g_exec_stage_lo < g_exec_stage_hi) {
        carve_out_range(pcs, &np, 64, &ctx->truncated, g_exec_stage_lo, g_exec_stage_hi);
    }
    if (np > 0 && g_argv_page_lo < g_argv_page_hi) {
        carve_out_range(pcs, &np, 64, &ctx->truncated, g_argv_page_lo, g_argv_page_hi);
    }
    if (np > 0) {
        unmap_guest_memory_carve_bpf(pcs, &np, 64, &ctx->truncated);
    }
    for (int k = 0; k < np; k++) {
        if (ctx->count < ctx->cap) ctx->to_unmap[ctx->count++] = pcs[k];
        else ctx->truncated = 1;
    }
    return 1;
}

static void unmap_guest_memory(void) {
    struct addr_range to_unmap[512];
    char buf[4096];
    char line[512];
    uintptr_t arena_lo = (uintptr_t)g_host_arena;
    uintptr_t arena_hi = arena_lo + HOST_ARENA_SIZE;
    uintptr_t scratch_lo = (uintptr_t)g_scratch_pool;
    uintptr_t scratch_hi = scratch_lo ? (scratch_lo + SCRATCH_POOL_SIZE) : 0;

    for (int pass = 0; pass < 128; pass++) {
        struct unmap_maps_ctx uctx;
        uctx.to_unmap = to_unmap;
        uctx.count = 0;
        uctx.cap = 512;
        uctx.truncated = 0;
        uctx.arena_lo = arena_lo;
        uctx.arena_hi = arena_hi;
        uctx.scratch_lo = scratch_lo;
        uctx.scratch_hi = scratch_hi;

        if (jx_maps_iter(buf, sizeof(buf), line, sizeof(line), unmap_maps_cb, &uctx) < 0 && uctx.count == 0) {
            break;
        }

        int unmapped = 0;
        for (int i = 0; i < uctx.count; i++) {
            if (sc2(__NR_munmap, (long)to_unmap[i].lo, (long)(to_unmap[i].hi - to_unmap[i].lo)) == 0) {
                unmapped = 1;
            }
        }
        if (!uctx.truncated || !unmapped) break;
    }
    if (g_orig_brk) (void)sc1(__NR_brk, (long)g_orig_brk);
}

static void close_cloexec_fds(void) {
    int dfd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (dfd < 0) return;

    char dbuf[4096];
    for (;;) {
        long n = sc3(__NR_getdents64, dfd, (long)dbuf, sizeof(dbuf));
        if (n <= 0) break;
        long pos = 0;
        while (pos < n) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(dbuf + pos);
            if (d->d_name[0] >= '0' && d->d_name[0] <= '9') {
                int fd = 0;
                for (const char *s = d->d_name; *s >= '0' && *s <= '9'; s++) fd = fd * 10 + (*s - '0');
                if (fd != dfd) {
                    long fl = sc3(__NR_fcntl, fd, F_GETFD, 0);
                    if (fl >= 0 && (fl & FD_CLOEXEC)) (void)sc1(__NR_close, fd);
                }
            }
            pos += d->d_reclen;
        }
    }
    sc1(__NR_close, dfd);
}

static void reset_guest_signals(void) {
    reset_guest_sigsys();
    for (int sig = 1; sig <= 64; sig++) {
        if (sig == SIGKILL || sig == SIGSTOP || sig == SIGSYS) continue;
        struct k_sigaction old;
        if (sc4(__NR_rt_sigaction, sig, 0, (long)&old, 8) == 0) {
            if (old.sa_handler_fn != SIG_DFL && old.sa_handler_fn != SIG_IGN) {
                struct k_sigaction dfl;
                memset(&dfl, 0, sizeof(dfl));
                dfl.sa_handler_fn = SIG_DFL;
                (void)sc4(__NR_rt_sigaction, sig, (long)&dfl, 0, 8);
            }
        }
    }
}

struct exec_stage {
    char      *s_argv[MAX_EXEC_ARGS];
    char      *s_envp[MAX_EXEC_ENVS];
    uintptr_t  argv_ptrs[MAX_EXEC_ARGS];
    uintptr_t  envp_ptrs[MAX_EXEC_ENVS];
    char       strings[EXEC_STR_CAP];
};

static uintptr_t build_guest_stack(int argc, char **argv, int envc, char **envp,
                                   uintptr_t *argv_ptrs, uintptr_t *envp_ptrs,
                                   const struct loaded_elf *main_elf, uintptr_t interp_bias,
                                   const char *execfn) {
    long stk = sc6(__NR_mmap, 0, (long)GUEST_STACK_SIZE, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (stk < 0 && stk > -4096) return 0;

    uintptr_t stk_lo = (uintptr_t)stk + 4096UL;
    uintptr_t sp = (uintptr_t)stk + GUEST_STACK_SIZE;

    uint8_t rand16[16];
    if (sc3(__NR_getrandom, (long)rand16, sizeof(rand16), 0) != 16) {
        for (int i = 0; i < 16; i++) rand16[i] = (uint8_t)(0xA5 ^ (i * 17));
    }
    sp -= 16;
    uintptr_t rand_addr = sp;
    memcpy((void *)rand_addr, rand16, 16);

    size_t fn_len = c_strlen(execfn) + 1;
    if (sp < stk_lo + fn_len) { (void)sc2(__NR_munmap, stk, (long)GUEST_STACK_SIZE); return 0; }
    sp -= fn_len;
    uintptr_t execfn_addr = sp;
    memcpy((void *)execfn_addr, execfn, fn_len);

    for (int i = envc - 1; i >= 0; i--) {
        size_t l = c_strlen(envp[i]) + 1;
        if (sp < stk_lo + l) { (void)sc2(__NR_munmap, stk, (long)GUEST_STACK_SIZE); return 0; }
        sp -= l;
        memcpy((void *)sp, envp[i], l);
        envp_ptrs[i] = sp;
    }
    for (int i = argc - 1; i >= 0; i--) {
        size_t l = c_strlen(argv[i]) + 1;
        if (sp < stk_lo + l) { (void)sc2(__NR_munmap, stk, (long)GUEST_STACK_SIZE); return 0; }
        sp -= l;
        memcpy((void *)sp, argv[i], l);
        argv_ptrs[i] = sp;
    }

    uint64_t ruid = g_fake_root ? g_ruid : (uint64_t)sc0(__NR_getuid);
    uint64_t euid = g_fake_root ? g_euid : ruid;
    uint64_t rgid = g_fake_root ? g_rgid : (uint64_t)sc0(__NR_getgid);
    uint64_t egid = g_fake_root ? g_egid : rgid;

    uint64_t auxv[48];
    int ai = 0;
#define PUSH_AUX(k, v) do { auxv[ai++] = (uint64_t)(k); auxv[ai++] = (uint64_t)(v); } while (0)
    PUSH_AUX(AT_PHDR, main_elf->phdr_addr);
    PUSH_AUX(AT_PHENT, main_elf->phent);
    PUSH_AUX(AT_PHNUM, main_elf->phnum);
    PUSH_AUX(AT_PAGESZ, g_page_size);
    PUSH_AUX(AT_BASE, interp_bias);
    PUSH_AUX(AT_FLAGS, 0);
    PUSH_AUX(AT_ENTRY, main_elf->entry);
    PUSH_AUX(AT_UID, ruid);
    PUSH_AUX(AT_EUID, euid);
    PUSH_AUX(AT_GID, rgid);
    PUSH_AUX(AT_EGID, egid);
    if (g_has_hwcap) PUSH_AUX(AT_HWCAP, g_hwcap);
    if (g_has_clktck) PUSH_AUX(AT_CLKTCK, g_clktck);
    PUSH_AUX(AT_SECURE, 0);
    PUSH_AUX(AT_RANDOM, rand_addr);
    if (g_has_hwcap2) PUSH_AUX(AT_HWCAP2, g_hwcap2);
    PUSH_AUX(AT_EXECFN, execfn_addr);
    if (g_vdso_ehdr) PUSH_AUX(AT_SYSINFO_EHDR, g_vdso_ehdr);
    PUSH_AUX(AT_NULL, 0);
#undef PUSH_AUX

    size_t words = 1 + (size_t)argc + 1 + (size_t)envc + 1 + (size_t)ai;
    sp &= ~15UL;
    if ((words & 1UL) != 0) sp -= 8; /* Keep final RSP 16-byte aligned at _start */

    if (sp < stk_lo + words * sizeof(uint64_t)) {
        (void)sc2(__NR_munmap, stk, (long)GUEST_STACK_SIZE);
        return 0;
    }
    sp -= words * sizeof(uint64_t);
    uint64_t *p = (uint64_t *)sp;
    *p++ = (uint64_t)argc;
    for (int i = 0; i < argc; i++) *p++ = argv_ptrs[i];
    *p++ = 0;
    for (int i = 0; i < envc; i++) *p++ = envp_ptrs[i];
    *p++ = 0;
    for (int i = 0; i < ai; i++) *p++ = auxv[i];

    return sp;
}

static void extract_comm(const char *path, char comm[16]) {
    const char *base = path;
    for (const char *p = path; *p; p++) {
        if (*p == '/') base = p + 1;
    }
    size_t n = 0;
    while (n < 15 && base[n] != '\0') {
        comm[n] = base[n];
        n++;
    }
    comm[n] = '\0';
}

static void set_proc_comm(const char comm[16]) {
    if (!comm[0]) return;
    (void)sc5(__NR_prctl, PR_SET_NAME, (long)comm, 0, 0, 0);
    /* If a worker thread (tid != pid) execs, update the thread-group leader's comm too so
     * /proc/<pid>/comm and /proc/<pid>/stat reflect the new executable. */
    long tid = sc0(__NR_gettid);
    long pid = sc0(__NR_getpid);
    if (tid != pid && pid > 0) {
        char path[64];
        static const char pfx[] = "/proc/self/task/";
        size_t pos = sizeof(pfx) - 1;
        memcpy(path, pfx, pos);
        pos += fmt_u64(path + pos, (uint64_t)pid);
        memcpy(path + pos, "/comm", 6);
        int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)path, O_WRONLY | O_CLOEXEC, 0);
        if (fd >= 0) {
            (void)sc3(__NR_write, fd, (long)comm, (long)c_strlen(comm));
            (void)sc1(__NR_close, fd);
        }
    }
}

static void update_host_cmdline(int argc, char **argv) {
    if (g_host_argv_lo == 0 || g_host_argv_hi <= g_host_argv_lo) return;
    char *dst = (char *)g_host_argv_lo;
    size_t cap = g_host_argv_hi - g_host_argv_lo;
    size_t pos = 0;

    for (int i = 0; i < argc && pos < cap; i++) {
        const char *s = argv[i];
        if (!s) continue;
        size_t len = c_strlen(s);
        size_t rem = cap - pos;
        if (len + 1 <= rem) {
            memcpy(dst + pos, s, len + 1);
            pos += len + 1;
        } else {
            if (rem > 1) memcpy(dst + pos, s, rem - 1);
            dst[cap - 1] = '\0';
            pos = cap;
            break;
        }
    }
    if (pos < cap) memset(dst + pos, 0, cap - pos);
    dst[cap - 1] = '\0';
}

/* Pre-commit ELF validation: verify header, PT_LOAD VA reachability on host (e.g. 47-bit
 * ET_EXEC on 39-bit VA ARM64), and extract PT_INTERP before tearing down the caller VM. */
static int probe_elf_precommit(int fd, char *interp_out, size_t interp_out_sz,
                               int *has_interp_out, int *has_valid_load_out) {
    Elf64_Ehdr eh;
    if (pread_all(fd, &eh, sizeof(eh), 0) != (long)sizeof(eh) ||
        eh.e_ident[EI_MAG0] != ELFMAG0 || eh.e_ident[EI_MAG1] != ELFMAG1 ||
        eh.e_ident[EI_MAG2] != ELFMAG2 || eh.e_ident[EI_MAG3] != ELFMAG3 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 || eh.e_machine != TARGET_ELF_MACHINE ||
        (eh.e_type != ET_EXEC && eh.e_type != ET_DYN) ||
        eh.e_phnum == 0 || eh.e_phnum > 64 ||
        eh.e_phentsize != sizeof(Elf64_Phdr)) {
        return -ENOEXEC;
    }

    uintptr_t min_va = ~(uintptr_t)0;
    uintptr_t max_va = 0;
    uintptr_t mask = g_page_size - 1UL;
    int got_interp = 0;

    for (uint16_t i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr ph;
        if (pread_all(fd, &ph, sizeof(ph), (uint64_t)eh.e_phoff + (uint64_t)i * sizeof(ph)) != (long)sizeof(ph)) {
            return -ENOEXEC;
        }
        if (ph.p_type == PT_INTERP && interp_out && !got_interp) {
            if (ph.p_filesz == 0 || ph.p_filesz >= interp_out_sz ||
                pread_all(fd, interp_out, ph.p_filesz, ph.p_offset) != (long)ph.p_filesz) {
                return -ENOEXEC;
            }
            interp_out[ph.p_filesz] = '\0';
            got_interp = 1;
        } else if (ph.p_type == PT_LOAD) {
            if (ph.p_filesz > ph.p_memsz) return -ENOEXEC;
            if (ph.p_vaddr > ~(uintptr_t)0 - ph.p_memsz) return -ENOMEM;
            uintptr_t raw_end = ph.p_vaddr + ph.p_memsz;
            if (raw_end > ~(uintptr_t)0 - mask) return -ENOMEM;
            uintptr_t seg_start = page_down(ph.p_vaddr);
            uintptr_t seg_end = page_up(raw_end);
            if (seg_start < min_va) min_va = seg_start;
            if (seg_end > max_va) max_va = seg_end;
            if (eh.e_type == ET_EXEC) {
                if (g_va_limit && (seg_start >= g_va_limit || seg_end > g_va_limit)) return -ENOMEM;
                if (overlaps_host_protected(seg_start, seg_end, 0)) return -ENOMEM;
                if (overlaps_vdso(seg_start, seg_end)) return -ENOMEM;
            }
        }
    }

    if (eh.e_type == ET_EXEC && g_va_limit && eh.e_entry >= g_va_limit) return -ENOMEM;
    if (eh.e_type == ET_DYN && min_va < max_va && g_va_limit && (max_va - min_va) >= g_va_limit) {
        return -ENOMEM;
    }
    if (has_interp_out) *has_interp_out = got_interp;
    if (has_valid_load_out) *has_valid_load_out = (min_va < max_va);
    return 0;
}

static int is_glibc_interp(const char *interp) {
    if (!interp || !interp[0]) return 0;
    const char *base = interp;
    for (const char *p = interp; *p; p++) {
        if (*p == '/') base = p + 1;
    }
    static const char k_ld_linux[] = "ld-linux";
    return c_strncmp(base, k_ld_linux, sizeof(k_ld_linux) - 1) == 0;
}

static int ld_preload_has_token(const char *val, const char *tok, size_t tok_len) {
    const char *p = val;
    while (*p) {
        while (*p == ':' || *p == ' ' || *p == '\t') p++;
        if (!*p) break;
        const char *start = p;
        while (*p && *p != ':' && *p != ' ' && *p != '\t') p++;
        if ((size_t)(p - start) == tok_len && c_memeq(start, tok, tok_len)) {
            return 1;
        }
    }
    return 0;
}

static int __attribute__((noinline)) probe_guest_readable_regfile(const char *guest_path) {
    char host_buf[PATH_MAX_LEN];
    if (resolve_guest_path(AT_FDCWD, guest_path, RP_FOLLOW | RP_EXIST,
                           host_buf, sizeof(host_buf), NULL, 0) < 0) {
        return 0;
    }
    struct stat st;
    if (sc4(__NR_newfstatat, AT_FDCWD, (long)host_buf, (long)&st, 0) != 0 ||
        !S_ISREG(st.st_mode)) {
        return 0;
    }
    return sc3(__NR_faccessat, AT_FDCWD, (long)host_buf, R_OK) == 0;
}

static int vk_icd_ci_prefix(const char *s, size_t len, const char *pfx) {
    for (size_t i = 0; pfx[i]; i++) {
        if (i >= len) return 0;
        unsigned char a = (unsigned char)s[i];
        unsigned char b = (unsigned char)pfx[i];
        if (a >= 'A' && a <= 'Z') a = (unsigned char)(a - 'A' + 'a');
        if (a != b) return 0;
    }
    return 1;
}

/* True when VK_DRIVER_FILES / VK_ICD_FILENAMES contains at least one non-software ICD entry
 * (ignoring Mesa software Lavapipe / swrast JSONs so libzinkkopper.so is never preloaded for CPU Vulkan). */
static int is_hw_vk_icd_env(const char *val) {
    if (!val || val[0] == '\0') return 0;
    const char *p = val;
    while (*p) {
        const char *seg = p;
        while (*p && *p != ':') p++;
        size_t slen = (size_t)(p - seg);
        if (slen > 0) {
            const char *base = seg;
            for (size_t i = 0; i < slen; i++) {
                if (seg[i] == '/') base = seg + i + 1;
            }
            size_t blen = (size_t)((seg + slen) - base);
            if (!vk_icd_ci_prefix(base, blen, "lvp_") &&
                !vk_icd_ci_prefix(base, blen, "lvp.") &&
                !vk_icd_ci_prefix(base, blen, "swrast")) {
                return 1;
            }
        }
        if (*p == ':') p++;
    }
    return 0;
}

/* Restore LD_PRELOAD=/run/user/0/libzinkkopper.so for glibc dynamic ELFs when stripped by
 * parent runtimes (e.g. VS Code removeDangerousEnvVariables()) while Wayland + GPU env is active. */
static void maybe_restore_zink_preload(int has_interp, const char *probe_interp,
                                       struct exec_stage *es, int *envc_p, size_t *spos_p) {
    if (!has_interp || !is_glibc_interp(probe_interp)) return;

    static const char k_disable[]         = "ORONIX_DISABLE_ZINK_SHIM=1";
    static const char k_wayland_display[] = "WAYLAND_DISPLAY=";
    static const char k_mesa_override[]   = "MESA_LOADER_DRIVER_OVERRIDE=";
    static const char k_zink[]            = "zink";
    static const char k_vk_driver_files[] = "VK_DRIVER_FILES=";
    static const char k_vk_icd_files[]    = "VK_ICD_FILENAMES=";
    static const char k_ld_preload[]      = "LD_PRELOAD=";
    static const char k_zink_shim[]       = "/run/user/0/libzinkkopper.so";
    static const char k_full_preload[]    = "LD_PRELOAD=/run/user/0/libzinkkopper.so";

    const size_t wl_len   = sizeof(k_wayland_display) - 1;
    const size_t mesa_len = sizeof(k_mesa_override) - 1;
    const size_t vkdf_len = sizeof(k_vk_driver_files) - 1;
    const size_t vki_len  = sizeof(k_vk_icd_files) - 1;
    const size_t ldp_len  = sizeof(k_ld_preload) - 1;
    const size_t shim_len = sizeof(k_zink_shim) - 1;

    int envc = *envc_p;
    size_t spos = *spos_p;

    const char *wayland_display = NULL;
    const char *mesa_override = NULL;
    const char *vk_driver_files = NULL;
    const char *vk_icd_files = NULL;
    int ld_preload_count = 0;
    int ld_preload_missing = 0;

    for (int i = 0; i < envc; i++) {
        const char *e = es->s_envp[i];
        if (c_strcmp(e, k_disable) == 0) return;
        if (!wayland_display && c_strncmp(e, k_wayland_display, wl_len) == 0) {
            wayland_display = e + wl_len;
        } else if (!mesa_override && c_strncmp(e, k_mesa_override, mesa_len) == 0) {
            mesa_override = e + mesa_len;
        } else if (!vk_driver_files && c_strncmp(e, k_vk_driver_files, vkdf_len) == 0) {
            vk_driver_files = e + vkdf_len;
        } else if (!vk_icd_files && c_strncmp(e, k_vk_icd_files, vki_len) == 0) {
            vk_icd_files = e + vki_len;
        } else if (c_strncmp(e, k_ld_preload, ldp_len) == 0) {
            ld_preload_count++;
            if (!ld_preload_has_token(e + ldp_len, k_zink_shim, shim_len)) {
                ld_preload_missing = 1;
            }
        }
    }

    if (!wayland_display || wayland_display[0] == '\0') return;

    int has_gpu_env =
        (mesa_override && c_strcmp(mesa_override, k_zink) == 0) ||
        is_hw_vk_icd_env(vk_driver_files) ||
        is_hw_vk_icd_env(vk_icd_files);
    if (!has_gpu_env) return;

    /* Zero-syscall fast path: LD_PRELOAD is present and every entry already includes the shim. */
    if (ld_preload_count > 0 && !ld_preload_missing) return;

    /* Slow path: verify /run/user/0/libzinkkopper.so is a readable regular file in guest VFS. */
    if (!probe_guest_readable_regfile(k_zink_shim)) return;

    /* Fail-open envp mutation: skip silently if MAX_EXEC_ENVS or EXEC_STR_CAP has no room. */
    if (ld_preload_count == 0) {
        size_t full_sz = sizeof(k_full_preload);
        if (envc < MAX_EXEC_ENVS && spos <= EXEC_STR_CAP && EXEC_STR_CAP - spos >= full_sz) {
            memcpy(es->strings + spos, k_full_preload, full_sz);
            es->s_envp[envc++] = es->strings + spos;
            spos += full_sz;
        }
    } else {
        for (int i = 0; i < envc; i++) {
            const char *e = es->s_envp[i];
            if (c_strncmp(e, k_ld_preload, ldp_len) != 0) continue;
            const char *val = e + ldp_len;
            if (ld_preload_has_token(val, k_zink_shim, shim_len)) continue;

            if (val[0] == '\0') {
                size_t full_sz = sizeof(k_full_preload);
                if (spos <= EXEC_STR_CAP && EXEC_STR_CAP - spos >= full_sz) {
                    memcpy(es->strings + spos, k_full_preload, full_sz);
                    es->s_envp[i] = es->strings + spos;
                    spos += full_sz;
                }
            } else {
                size_t old_len = c_strlen(e);
                size_t need = old_len + 1 + shim_len + 1;
                if (old_len < EXEC_STR_CAP && need <= EXEC_STR_CAP && spos <= EXEC_STR_CAP - need) {
                    char *dst = es->strings + spos;
                    memcpy(dst, e, old_len);
                    dst[old_len] = ':';
                    memcpy(dst + old_len + 1, k_zink_shim, shim_len + 1);
                    es->s_envp[i] = dst;
                    spos += need;
                }
            }
        }
    }

    *envc_p = envc;
    *spos_p = spos;
}

static int __attribute__((noinline)) exec_procfd_is_noexec(int pfd) {
    char hbuf[PATH_MAX_LEN];
    char vbuf[PATH_MAX_LEN];
    if (get_base_vpath(pfd, vbuf, sizeof(vbuf), hbuf, sizeof(hbuf)) != 0) return 0;
    if (c_strncmp(hbuf, "/memfd:", 7) == 0 || ends_with(hbuf, " (deleted)")) return 0;
    return dmnt_is_noexec(vbuf, c_strlen(vbuf));
}

static int exec_vpath_is_noexec(const char *vpath, int is_unlinked_fd) {
    if (!dyn_mnt_active() || is_unlinked_fd || !vpath || vpath[0] == '\0') return 0;
    int pfd = -1;
    if (dmnt_parse_proc_self_fd(vpath, &pfd)) {
        return exec_procfd_is_noexec(pfd);
    }
    return dmnt_is_noexec(vpath, c_strlen(vpath));
}

/* Enforce POSIX regular-file & execute permission checks (fake-root root/non-root and --no-fake-root). */
static int exec_check_perm(const struct stat *st, const char *host_path,
                           int is_preopened, int is_unlinked_fd) {
    if (!S_ISREG(st->st_mode)) return -EACCES;
    if ((st->st_mode & 0111) == 0) return -EACCES;
    if (g_fake_root) {
        if (g_euid == 0) return 0;
        uint32_t fuid = (st->st_uid == g_real_uid) ? 0U : st->st_uid;
        uint32_t fgid = (st->st_gid == g_real_gid) ? 0U : st->st_gid;
        if (fuid == g_euid) return (st->st_mode & 0100) ? 0 : -EACCES;
        int in_grp = (fgid == g_egid);
        for (int i = 0; !in_grp && i < g_nvgroups; i++) {
            if (g_vgroups[i] == fgid) in_grp = 1;
        }
        if (in_grp) return (st->st_mode & 0010) ? 0 : -EACCES;
        return (st->st_mode & 0001) ? 0 : -EACCES;
    }
    if (!is_preopened || (!is_unlinked_fd && host_path[0] == '/' &&
                          c_strncmp(host_path, "/proc/self/fd/", 14) != 0)) {
        long ar = sc3(__NR_faccessat, AT_FDCWD, (long)host_path, X_OK);
        if (ar < 0) return (int)ar;
        return 0;
    }
    if (g_real_uid == 0) return 0;
    if (st->st_uid == g_real_uid) return (st->st_mode & 0100) ? 0 : -EACCES;
    if (st->st_gid == g_real_gid) return (st->st_mode & 0010) ? 0 : -EACCES;
    return (st->st_mode & 0001) ? 0 : -EACCES;
}

/* Stage argv/envp into dynamic mmap, handle #! shebangs & binfmt, replace guest memory, return entry+sp. */
static int exec_guest_image(int dirfd, const char *guest_path, char *const *u_argv,
                            char *const *u_envp, int exec_flags, int unmap_old, int *committed,
                            uintptr_t *out_entry, uintptr_t *out_sp) {
    if (exec_flags & ~(AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW)) return -EINVAL;

    size_t es_sz = page_up(sizeof(struct exec_stage));
    long es_map = sc6(__NR_mmap, 0, (long)es_sz, PROT_READ | PROT_WRITE,
                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (es_map < 0 && es_map > -4096) return (int)es_map;
    struct exec_stage *es = (struct exec_stage *)es_map;
    g_exec_stage_lo = (uintptr_t)es;
    g_exec_stage_hi = g_exec_stage_lo + es_sz;

    size_t spos = 0;
    int argc = 0, envc = 0;
    int rc = 0;
    int preopened_fd = -1;
    int cur_unlinked = 0;
    int fd = -1;
    int ifd = -1;

    if (u_argv) {
        while (u_argv[argc]) {
            if (argc >= MAX_EXEC_ARGS) { rc = -E2BIG; goto out; }
            size_t l = c_strlen(u_argv[argc]) + 1;
            if (spos + l > EXEC_STR_CAP) { rc = -E2BIG; goto out; }
            memcpy(es->strings + spos, u_argv[argc], l);
            es->s_argv[argc++] = es->strings + spos;
            spos += l;
        }
    }
    if (u_envp) {
        while (u_envp[envc]) {
            if (envc >= MAX_EXEC_ENVS) { rc = -E2BIG; goto out; }
            size_t l = c_strlen(u_envp[envc]) + 1;
            if (spos + l > EXEC_STR_CAP) { rc = -E2BIG; goto out; }
            memcpy(es->strings + spos, u_envp[envc], l);
            es->s_envp[envc++] = es->strings + spos;
            spos += l;
        }
    }

    char cur_vpath[PATH_MAX_LEN];
    char host_path[PATH_MAX_LEN];

    if (!guest_path) { rc = -EFAULT; goto out; }

    if ((exec_flags & AT_EMPTY_PATH) && guest_path[0] == '\0') {
        if (dirfd < 0) { rc = -EBADF; goto out; }
        struct stat fst;
        long fsr = sc4(__NR_newfstatat, dirfd, (long)"", (long)&fst, AT_EMPTY_PATH);
        if (fsr < 0) { rc = (int)fsr; goto out; }
        if (S_ISLNK(fst.st_mode)) { rc = -ELOOP; goto out; }
        if (!S_ISREG(fst.st_mode)) { rc = -EACCES; goto out; }

        long fl = sc3(__NR_fcntl, dirfd, F_GETFL, 0);
        if (fl < 0) { rc = (int)fl; goto out; }

        char fd_path[64];
        size_t pos = fmt_proc_fd(fd_path, dirfd);

        long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_path, sizeof(host_path) - 1);
        if (rl > 0) {
            host_path[rl] = '\0';
            int is_unlinked = (c_strncmp(host_path, "/memfd:", 7) == 0) ||
                              ends_with(host_path, " (deleted)");
            cur_unlinked = is_unlinked;
            if (host_path[0] == '/' && !is_unlinked &&
                __builtin_expect(dyn_mnt_active(), 0) &&
                dmnt_dfd_lookup(dirfd, host_path, cur_vpath, sizeof(cur_vpath))) {
                /* virtual path recovered from fd table (preserves mountpoint flags) */
            } else if (host_path[0] == '/' && !is_unlinked &&
                strip_rootfs_prefix(host_path, cur_vpath, sizeof(cur_vpath)) == 1) {
                /* virtual path recovered */
            } else if (host_path[0] == '/' && !is_unlinked &&
                       !dyn_mnt_active() && is_host_passthrough_nobind(host_path)) {
                memcpy(cur_vpath, host_path, (size_t)rl + 1);
            } else {
                memcpy(cur_vpath, fd_path, pos + 1);
            }
        } else {
            cur_unlinked = 1;
            memcpy(host_path, fd_path, pos + 1);
            memcpy(cur_vpath, fd_path, pos + 1);
        }

        if ((fl & O_PATH) || (fl & O_ACCMODE) == O_WRONLY) {
            preopened_fd = (int)sc4(__NR_openat, AT_FDCWD, (long)fd_path, O_RDONLY, 0);
            if (preopened_fd < 0) {
                rc = (preopened_fd == -EACCES || (fl & O_ACCMODE) == O_WRONLY) ? -EACCES : preopened_fd;
                goto out;
            }
        } else {
            preopened_fd = (int)sc1(__NR_dup, dirfd);
            if (preopened_fd < 0) { rc = preopened_fd; goto out; }
        }

        if (sc2(__NR_fstat, preopened_fd, (long)&fst) != 0 || !S_ISREG(fst.st_mode)) {
            rc = -EACCES;
            goto out;
        }
    } else {
        int rflags = (exec_flags & AT_SYMLINK_NOFOLLOW) ? RP_EXIST : (RP_FOLLOW | RP_EXIST);
        rc = resolve_guest_path(dirfd, guest_path, rflags, host_path, sizeof(host_path),
                                cur_vpath, sizeof(cur_vpath));
        if (rc < 0) goto out;
    }

    /* Capture initial guest path basename before #! / binfmt resolution to match Linux task->comm semantics. */
    char comm[16];
    comm[0] = '\0';
    if (guest_path && guest_path[0]) extract_comm(guest_path, comm);
    if (!comm[0]) extract_comm(cur_vpath, comm);

    int binfmt_hops = 0;
    for (int depth = 0; depth < 6; depth++) {
        struct stat st;
        int is_preopened = (depth == 0 && preopened_fd >= 0);
        if (is_preopened) {
            fd = preopened_fd;
            preopened_fd = -1;
            if (sc2(__NR_fstat, fd, (long)&st) != 0) { rc = -EACCES; goto out; }
            if (!S_ISREG(st.st_mode)) { rc = -EACCES; goto out; }
            if (exec_vpath_is_noexec(cur_vpath, cur_unlinked)) { rc = -EACCES; goto out; }
            rc = exec_check_perm(&st, host_path, 1, cur_unlinked);
            if (rc < 0) goto out;
        } else {
            int nofollow = (depth == 0 && (exec_flags & AT_SYMLINK_NOFOLLOW));
            long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)host_path, (long)&st,
                          nofollow ? AT_SYMLINK_NOFOLLOW : 0);
            if (sr < 0) { rc = (int)sr; goto out; }
            if (nofollow && S_ISLNK(st.st_mode)) { rc = -ELOOP; goto out; }
            if (!S_ISREG(st.st_mode)) { rc = -EACCES; goto out; }
            if (exec_vpath_is_noexec(cur_vpath, 0)) { rc = -EACCES; goto out; }
            rc = exec_check_perm(&st, host_path, 0, 0);
            if (rc < 0) goto out;
            int oflags = O_RDONLY | O_NONBLOCK | O_NOCTTY;
            if (nofollow) oflags |= O_NOFOLLOW;
            /* Opened without O_CLOEXEC so close_cloexec_fds() does not close it before load_elf_file */
            fd = (int)sc4(__NR_openat, AT_FDCWD, (long)host_path, oflags, 0);
            if (fd < 0) { rc = fd; goto out; }
            if (sc2(__NR_fstat, fd, (long)&st) != 0 || !S_ISREG(st.st_mode) || (st.st_mode & 0111) == 0) {
                rc = -EACCES;
                goto out;
            }
        }

        char hdr[256];
        long n = pread_all(fd, hdr, sizeof(hdr) - 1, 0);
        if (n < 2) { rc = -ENOEXEC; goto out; }
        hdr[n] = '\0';

        if (hdr[0] == '#' && hdr[1] == '!') {
            sc1(__NR_close, fd);
            fd = -1;
            char *p = hdr + 2;
            while (*p == ' ' || *p == '\t') p++;
            char *interp = p;
            while (*p && *p != ' ' && *p != '\t' && *p != '\n' && *p != '\r') p++;
            char *opt = NULL;
            if (*p == ' ' || *p == '\t') {
                *p++ = '\0';
                while (*p == ' ' || *p == '\t') p++;
                if (*p && *p != '\n' && *p != '\r') {
                    opt = p;
                    while (*p && *p != '\n' && *p != '\r') p++;
                    while (p > opt && (p[-1] == ' ' || p[-1] == '\t')) p--;
                    *p = '\0';
                }
            } else {
                *p = '\0';
            }
            if (!*interp) { rc = -ENOEXEC; goto out; }

            /* Build new argv: [interp, opt?, cur_vpath, old_argv[1:]...] */
            int add = opt ? 2 : 1;
            int tail_cnt = (argc > 0) ? (argc - 1) : 0;
            if (add + 1 + tail_cnt > MAX_EXEC_ARGS) { rc = -E2BIG; goto out; }
            for (int i = tail_cnt - 1; i >= 0; i--) es->s_argv[add + 1 + i] = es->s_argv[1 + i];

            size_t il = c_strlen(interp) + 1;
            size_t vl = c_strlen(cur_vpath) + 1;
            size_t ol = opt ? (c_strlen(opt) + 1) : 0;
            if (spos + il + vl + ol > EXEC_STR_CAP) { rc = -E2BIG; goto out; }

            memcpy(es->strings + spos, interp, il);
            es->s_argv[0] = es->strings + spos;
            spos += il;
            if (opt) {
                memcpy(es->strings + spos, opt, ol);
                es->s_argv[1] = es->strings + spos;
                spos += ol;
            }
            memcpy(es->strings + spos, cur_vpath, vl);
            es->s_argv[add] = es->strings + spos;
            spos += vl;
            argc = add + 1 + tail_cnt;

            rc = resolve_guest_path(AT_FDCWD, interp, RP_FOLLOW | RP_EXIST, host_path, sizeof(host_path),
                                    cur_vpath, sizeof(cur_vpath));
            if (rc < 0) goto out;
            cur_unlinked = 0;
            continue;
        }

        /* User-space binfmt for foreign x86_64 / i386 ELFs (e.g. box64 on arm64) */
        char interp_vpath[PATH_MAX_LEN];
        if (binfmt_hops < 2 &&
            binfmt_match_foreign_elf(hdr, n, envc, es->s_envp, interp_vpath, sizeof(interp_vpath))) {
            sc1(__NR_close, fd);
            fd = -1;
            binfmt_hops++;

            int tail_cnt = (argc > 0) ? (argc - 1) : 0;
            if (2 + tail_cnt > MAX_EXEC_ARGS) { rc = -E2BIG; goto out; }
            size_t il = c_strlen(interp_vpath) + 1;
            size_t vl = c_strlen(cur_vpath) + 1;
            if (spos + il + vl > EXEC_STR_CAP) { rc = -E2BIG; goto out; }

            for (int i = tail_cnt - 1; i >= 0; i--) es->s_argv[2 + i] = es->s_argv[1 + i];
            memcpy(es->strings + spos, interp_vpath, il);
            es->s_argv[0] = es->strings + spos;
            spos += il;
            memcpy(es->strings + spos, cur_vpath, vl);
            es->s_argv[1] = es->strings + spos;
            spos += vl;
            argc = 2 + tail_cnt;

            rc = resolve_guest_path(AT_FDCWD, interp_vpath, RP_FOLLOW | RP_EXIST,
                                    host_path, sizeof(host_path),
                                    cur_vpath, sizeof(cur_vpath));
            if (rc < 0) goto out;
            cur_unlinked = 0;
            continue;
        }
        break;
    }
    if (fd < 0) { rc = -ELOOP; goto out; }

    /* Validate ELF header, ET_EXEC VA bounds, and open PT_INTERP before tearing down old guest address space */
    char probe_interp[PATH_MAX_LEN];
    int has_interp = 0, has_load = 0;
    rc = probe_elf_precommit(fd, probe_interp, sizeof(probe_interp), &has_interp, &has_load);
    if (rc < 0) goto out;

    if (has_interp) {
        char interp_host[PATH_MAX_LEN];
        rc = resolve_guest_path(AT_FDCWD, probe_interp, 1, interp_host, sizeof(interp_host), NULL, 0);
        if (rc >= 0) {
            /* Opened without O_CLOEXEC so close_cloexec_fds() preserves it until load_elf_file */
            ifd = (int)sc4(__NR_openat, AT_FDCWD, (long)interp_host, O_RDONLY, 0);
            if (ifd < 0) rc = ifd;
        }
        if (rc < 0) goto out;
        int interp_load = 0;
        rc = probe_elf_precommit(ifd, NULL, 0, NULL, &interp_load);
        if (rc < 0) goto out;
        if (!interp_load) { rc = -ENOEXEC; goto out; }
    }
    if (!has_load) { rc = -ENOEXEC; goto out; }

    if (should_inject_no_sandbox(host_path, argc, es->s_argv, envc, es->s_envp)) {
        const char flag[] = "--no-sandbox";
        if (argc < MAX_EXEC_ARGS && spos + sizeof(flag) <= EXEC_STR_CAP) {
            for (int i = argc; i > 1; i--) es->s_argv[i] = es->s_argv[i - 1];
            memcpy(es->strings + spos, flag, sizeof(flag));
            es->s_argv[1] = es->strings + spos;
            spos += sizeof(flag);
            argc++;
        }
    }

    maybe_restore_zink_preload(has_interp, probe_interp, es, &envc, &spos);

    if (unmap_old) {
        if (committed) *committed = 1;
        dethread_siblings();
        __atomic_store_n(&g_mprotect_lock, 0ULL, __ATOMIC_RELEASE);
        __atomic_clear(&g_altstack_lock, __ATOMIC_RELEASE);
        scratch_reset_all();
        sysv_on_exec();
        dmnt_on_exec();
        nl_pending_reset();
        net_tcp_on_exec();
        robust_list_reset();
        nix_cache_invalidate();
        unmap_guest_memory();
        close_cloexec_fds();
        reset_guest_signals();
        reset_guest_tls();
    }

    struct loaded_elf main_elf;
    rc = load_elf_file(fd, &main_elf, 1);
    sc1(__NR_close, fd);
    fd = -1;
    if (rc < 0) goto out;

    uintptr_t entry = main_elf.entry;
    uintptr_t interp_bias = 0;

    if (ifd >= 0) {
        struct loaded_elf interp_elf;
        rc = load_elf_file(ifd, &interp_elf, 0);
        sc1(__NR_close, ifd);
        ifd = -1;
        if (rc < 0) goto out;
        entry = interp_elf.entry;
        interp_bias = interp_elf.load_bias;
    }

    size_t vlen = c_strlen(cur_vpath) + 1;
    memcpy(g_guest_exe, cur_vpath, vlen);

    int allow_ptrace = 0;
    for (int i = 0; i < envc; i++) {
        if (c_strncmp(es->s_envp[i], "ORONIX_ALLOW_PTRACE_ATTACH=", 27) == 0) {
            allow_ptrace = (es->s_envp[i][27] == '1' && es->s_envp[i][28] == '\0');
        }
    }
    __atomic_store_n(&g_allow_ptrace_attach, allow_ptrace, __ATOMIC_RELEASE);

    uintptr_t sp = build_guest_stack(argc, es->s_argv, envc, es->s_envp,
                                     es->argv_ptrs, es->envp_ptrs,
                                     &main_elf, interp_bias, g_guest_exe);
    if (!sp) { rc = -ENOMEM; goto out; }

    set_proc_comm(comm);
    update_host_cmdline(argc, es->s_argv);

    *out_entry = entry;
    *out_sp = sp;
    rc = 0;

out:
    if (preopened_fd >= 0) sc1(__NR_close, preopened_fd);
    if (fd >= 0) sc1(__NR_close, fd);
    if (ifd >= 0) sc1(__NR_close, ifd);
    g_exec_stage_lo = 0;
    g_exec_stage_hi = 0;
    (void)sc2(__NR_munmap, (long)es, (long)es_sz);
    return rc;
}
