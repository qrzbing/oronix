/* Included by lkernel.c (single TU for -static-pie zero-relocation BPF layout). */

/* --- Userspace ELF64 loader --- */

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

static void unmap_guest_memory_carve_bpf(struct addr_range *pcs, int *np, int cap, int *trunc);

static void unmap_guest_memory(void) {
    struct addr_range to_unmap[512];
    char buf[4096];
    char line[512];
    uintptr_t arena_lo = (uintptr_t)g_host_arena;
    uintptr_t arena_hi = arena_lo + HOST_ARENA_SIZE;
    uintptr_t scratch_lo = (uintptr_t)g_scratch_pool;
    uintptr_t scratch_hi = scratch_lo ? (scratch_lo + SCRATCH_POOL_SIZE) : 0;

    for (int pass = 0; pass < 128; pass++) {
        int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
        if (fd < 0) break;
        int count = 0, truncated = 0;
        size_t lpos = 0;

        for (;;) {
            long n = sc3(__NR_read, fd, (long)buf, sizeof(buf));
            if (n <= 0) break;
            for (long i = 0; i < n; i++) {
                if (buf[i] == '\n') {
                    line[lpos] = '\0';
                    const char *p = line;
                    uintptr_t lo = parse_hex(p, &p);
                    if (*p == '-') {
                        uintptr_t hi = parse_hex(p + 1, &p);
                        if (hi > lo && *p == ' ') {
                            /* Advance past perms, offset, dev, inode columns to pathname */
                            const char *q = p;
                            for (int col = 0; col < 4; col++) {
                                while (*q == ' ' || *q == '\t') q++;
                                while (*q && *q != ' ' && *q != '\t') q++;
                            }
                            while (*q == ' ' || *q == '\t') q++;
                            /* Keep kernel special mappings: [vdso], [vvar], [vvar_vclock], [vsyscall] */
                            if (!(q[0] == '[' && q[1] == 'v')) {
                                struct addr_range pcs[64];
                                int np = 1;
                                pcs[0].lo = lo;
                                pcs[0].hi = hi;
                                for (int s = 0; s < g_nhost_segs && np > 0; s++) {
                                    carve_out_range(pcs, &np, 64, &truncated, g_host_segs[s].lo, g_host_segs[s].hi);
                                }
                                if (np > 0 && arena_lo) {
                                    carve_out_range(pcs, &np, 64, &truncated, arena_lo, arena_hi);
                                }
                                if (np > 0 && scratch_lo) {
                                    carve_out_range(pcs, &np, 64, &truncated, scratch_lo, scratch_hi);
                                }
                                if (np > 0 && g_exec_stage_lo < g_exec_stage_hi) {
                                    carve_out_range(pcs, &np, 64, &truncated, g_exec_stage_lo, g_exec_stage_hi);
                                }
                                if (np > 0 && g_argv_page_lo < g_argv_page_hi) {
                                    carve_out_range(pcs, &np, 64, &truncated, g_argv_page_lo, g_argv_page_hi);
                                }
                                if (np > 0) {
                                    unmap_guest_memory_carve_bpf(pcs, &np, 64, &truncated);
                                }
                                for (int k = 0; k < np; k++) {
                                    if (count < 512) {
                                        to_unmap[count++] = pcs[k];
                                    } else {
                                        truncated = 1;
                                    }
                                }
                            }
                        }
                    }
                    lpos = 0;
                } else if (lpos + 1 < sizeof(line)) {
                    line[lpos++] = buf[i];
                }
            }
        }
        sc1(__NR_close, fd);

        int unmapped = 0;
        for (int i = 0; i < count; i++) {
            if (sc2(__NR_munmap, (long)to_unmap[i].lo, (long)(to_unmap[i].hi - to_unmap[i].lo)) == 0)
                unmapped = 1;
        }
        if (!truncated || !unmapped) break;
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

static int has_entry_nofollow(int dfd, const char *name) {
    struct stat st;
    return sc4(__NR_newfstatat, dfd, (long)name, (long)&st, AT_SYMLINK_NOFOLLOW) == 0;
}

static int ends_with(const char *s, const char *sfx) {
    size_t sl = c_strlen(s), fl = c_strlen(sfx);
    return sl >= fl && c_strcmp(s + sl - fl, sfx) == 0;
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
        const char *pfx = "/proc/self/task/";
        size_t pos = c_strlen(pfx);
        memcpy(path, pfx, pos);
        char rev[24];
        int ri = 0;
        long tmp = pid;
        while (tmp > 0 && ri < (int)sizeof(rev)) {
            rev[ri++] = (char)('0' + (tmp % 10));
            tmp /= 10;
        }
        while (ri--) path[pos++] = rev[ri];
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
        const char *pfx = "/proc/self/fd/";
        size_t plen = c_strlen(pfx);
        memcpy(fd_path, pfx, plen);
        size_t pos = plen + fmt_u64(fd_path + plen, (uint32_t)dirfd);
        fd_path[pos] = '\0';

        long rl = sc4(__NR_readlinkat, AT_FDCWD, (long)fd_path, (long)host_path, sizeof(host_path) - 1);
        if (rl > 0) {
            host_path[rl] = '\0';
            int is_unlinked = (c_strncmp(host_path, "/memfd:", 7) == 0) ||
                              ends_with(host_path, " (deleted)");
            if (host_path[0] == '/' && !is_unlinked &&
                strip_rootfs_prefix(host_path, cur_vpath, sizeof(cur_vpath)) == 1) {
                /* virtual path recovered */
            } else if (host_path[0] == '/' && !is_unlinked &&
                       is_host_passthrough_nobind(host_path)) {
                memcpy(cur_vpath, host_path, (size_t)rl + 1);
            } else {
                memcpy(cur_vpath, fd_path, pos + 1);
            }
        } else {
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
        if (depth == 0 && preopened_fd >= 0) {
            fd = preopened_fd;
            preopened_fd = -1;
        } else {
            int oflags = O_RDONLY;
            if (depth == 0 && (exec_flags & AT_SYMLINK_NOFOLLOW)) oflags |= O_NOFOLLOW;
            /* Opened without O_CLOEXEC so close_cloexec_fds() does not close it before load_elf_file */
            fd = (int)sc4(__NR_openat, AT_FDCWD, (long)host_path, oflags, 0);
            if (fd < 0) { rc = fd; goto out; }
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
            continue;
        }

        /* User-space binfmt for foreign x86_64 / i386 ELFs (e.g. box64 on arm64) */
        if (n >= (long)sizeof(Elf32_Ehdr) &&
            (unsigned char)hdr[EI_MAG0] == ELFMAG0 && hdr[EI_MAG1] == ELFMAG1 &&
            hdr[EI_MAG2] == ELFMAG2 && hdr[EI_MAG3] == ELFMAG3 &&
            (unsigned char)hdr[EI_DATA] == ELFDATA2LSB) {
            uint16_t e_type = 0, e_machine = 0;
            memcpy(&e_type, hdr + 16, 2);
            memcpy(&e_machine, hdr + 18, 2);
            uint8_t e_class = (uint8_t)hdr[EI_CLASS];
            int is_x86_64 = (e_machine == EM_X86_64 && e_class == ELFCLASS64);
            int is_i386   = (e_machine == EM_386 && e_class == ELFCLASS32);
            if (e_machine != TARGET_ELF_MACHINE && (is_x86_64 || is_i386) &&
                (e_type == ET_EXEC || e_type == ET_DYN) && binfmt_hops < 2) {
                char interp_vpath[PATH_MAX_LEN];
                if (find_binfmt_interp(e_machine, envc, es->s_envp, interp_vpath, sizeof(interp_vpath))) {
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
                    continue;
                }
            }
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

    if (unmap_old) {
        if (committed) *committed = 1;
        dethread_siblings();
        __atomic_store_n(&g_mprotect_lock, 0ULL, __ATOMIC_RELEASE);
        __atomic_clear(&g_altstack_lock, __ATOMIC_RELEASE);
        scratch_reset_all();
        sysv_on_exec();
        nl_pending_reset();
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

static void patch_fake_stat(void *buf) {
    if (!g_fake_root || !buf) return;
    struct stat *st = (struct stat *)buf;
    if (st->st_uid == g_real_uid) st->st_uid = 0;
    if (st->st_gid == g_real_gid) st->st_gid = 0;
}

static void patch_fake_statx(void *buf) {
    if (!g_fake_root || !buf) return;
    struct statx *stx = (struct statx *)buf;
    if (stx->stx_uid == g_real_uid) stx->stx_uid = 0;
    if (stx->stx_gid == g_real_gid) stx->stx_gid = 0;
}

