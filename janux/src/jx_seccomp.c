/* Included by janux/janux.c (Unity Build).
 * Selective reverse-range host seccomp-bpf compiler, nested guest cBPF VM,
 * guest SIGSYS forwarding, and protected host memory-range checks.
 */

/* Emit SECCOMP_RET_ALLOW when PC lies in [g_host_text_lo, g_host_text_hi); falls through otherwise. */
static int emit_pc_allow(struct sock_filter *f, int n) {
    uint32_t lo_hi = (uint32_t)(g_host_text_lo >> 32);
    uint32_t lo_lo = (uint32_t)g_host_text_lo;
    uint32_t hi_hi = (uint32_t)(g_host_text_hi >> 32);
    uint32_t hi_lo = (uint32_t)g_host_text_hi;
    if (lo_hi == hi_hi) {
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer) + 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, lo_hi, 0, 4);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_lo, 0, 2);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, hi_lo, 1, 0);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    } else {
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer) + 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_hi, 0, 8);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, hi_hi, 7, 0);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, lo_hi, 0, 2);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, lo_lo, 3, 4);
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, hi_hi, 0, 2);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                              offsetof(struct seccomp_data, instruction_pointer));
        f[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, hi_lo, 1, 0);
        f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    }
    return n;
}

static void emit_nr_bsearch(struct sock_filter *f, int fcap, int *np, const uint32_t *a,
                            int lo, int hi, int *af, int *naf, int af_cap,
                            int *tf, int *ntf, int tf_cap) {
    if (lo >= hi) return;
    if (hi - lo <= 3) {
        for (int i = lo; i < hi; i++) {
            if (*ntf >= tf_cap) die("BPF trap_jt overflow", *ntf);
            if (*np >= fcap) die("BPF filter overflow", *np);
            tf[(*ntf)++] = *np;
            f[(*np)++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, a[i], 0, 0);
        }
        if (*naf >= af_cap) die("BPF allow_jf overflow", *naf);
        af[(*naf)++] = *np - 1;
        return;
    }
    int mid = lo + (hi - lo) / 2;
    if (*ntf >= tf_cap) die("BPF trap_jt overflow", *ntf);
    if (*np + 2 > fcap) die("BPF filter overflow", *np);
    tf[(*ntf)++] = *np;
    f[(*np)++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, a[mid], 0, 0);
    int jgt = (*np)++;
    emit_nr_bsearch(f, fcap, np, a, lo, mid, af, naf, af_cap, tf, ntf, tf_cap);
    int right = *np;
    int jgt_off = right - jgt - 1;
    if (jgt_off < 0 || jgt_off > 255) die("BPF branch overflow", jgt_off);
    f[jgt] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, a[mid],
                                          (uint8_t)jgt_off, 0);
    emit_nr_bsearch(f, fcap, np, a, mid + 1, hi, af, naf, af_cap, tf, ntf, tf_cap);
}

struct guest_bpf {
    struct guest_bpf *prev;
    size_t map_sz;
    uint16_t len;
    uint16_t _pad[3];
    struct sock_filter insns[];
};

static struct k_sigaction g_guest_sigsys;
static volatile int g_sigsys_lock;
/* shortcut: process-wide filter list (no TLS in freestanding janux); single-threaded sandbox init
   and TSYNC are exact, while per-thread non-TSYNC filters also apply to dry-runs of janux-trapped
   syscalls in sibling threads until per-tid tracking is added. */
static struct guest_bpf *g_guest_bpf;
static volatile int g_bpf_lock;

static void reset_guest_sigsys(void) {
    __atomic_clear(&g_sigsys_lock, __ATOMIC_RELEASE);
    __atomic_clear(&g_bpf_lock, __ATOMIC_RELEASE);
    if (g_guest_sigsys.sa_handler_fn != SIG_IGN) {
        memset(&g_guest_sigsys, 0, sizeof(g_guest_sigsys));
    }
}

static int is_guest_bpf_range(uintptr_t lo, uintptr_t hi) {
    for (struct guest_bpf *gb = __atomic_load_n(&g_guest_bpf, __ATOMIC_ACQUIRE); gb; gb = gb->prev) {
        uintptr_t glo = (uintptr_t)gb;
        if (lo < glo + gb->map_sz && hi > glo) return 1;
    }
    return 0;
}

static void unmap_guest_memory_carve_bpf(struct addr_range *pcs, int *np, int cap, int *trunc) {
    for (struct guest_bpf *gb = __atomic_load_n(&g_guest_bpf, __ATOMIC_ACQUIRE); gb && *np > 0; gb = gb->prev) {
        uintptr_t glo = (uintptr_t)gb;
        carve_out_range(pcs, np, cap, trunc, glo, glo + gb->map_sz);
    }
}

static int overlaps_host_protected(uintptr_t lo, uintptr_t hi, int include_argv) {
    for (int i = 0; i < g_nhost_segs; i++) {
        if (ranges_overlap(lo, hi, g_host_segs[i].lo, g_host_segs[i].hi)) return 1;
    }
    if (g_host_arena &&
        ranges_overlap(lo, hi, (uintptr_t)g_host_arena, (uintptr_t)g_host_arena + HOST_ARENA_SIZE)) {
        return 1;
    }
    if (g_scratch_pool &&
        ranges_overlap(lo, hi, (uintptr_t)g_scratch_pool, (uintptr_t)g_scratch_pool + SCRATCH_POOL_SIZE)) {
        return 1;
    }
#if JANUX_ENABLE_DIR_CACHE
    if (g_shared_dir_gen &&
        ranges_overlap(lo, hi, (uintptr_t)g_shared_dir_gen,
                       (uintptr_t)g_shared_dir_gen + g_shared_dir_gen_sz)) {
        return 1;
    }
#endif
    if (ranges_overlap(lo, hi, g_exec_stage_lo, g_exec_stage_hi)) return 1;
    if (include_argv && ranges_overlap(lo, hi, g_argv_page_lo, g_argv_page_hi)) return 1;
    if (net_tcp_overlaps_range(lo, hi)) return 1;
    if (is_guest_bpf_range(lo, hi)) return 1;
    if (ovl_is_dir_buf_range(lo, hi)) return 1;
    return 0;
}

static int overlaps_vdso(uintptr_t lo, uintptr_t hi) {
    for (int i = 0; i < g_nvdso_segs; i++) {
        if (ranges_overlap(lo, hi, g_vdso_segs[i].lo, g_vdso_segs[i].hi)) return 1;
    }
    return 0;
}

static void __attribute__((noreturn)) terminate_sigsys(int whole_process) {
    if (!whole_process) {
        sc1(__NR_exit, 128 + SIGSYS);
        __builtin_unreachable();
    }
    struct k_sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler_fn = SIG_DFL;
    (void)sc4(__NR_rt_sigaction, SIGSYS, (long)&dfl, 0, 8);
    (void)sc3(__NR_tgkill, sc0(__NR_getpid), sc0(__NR_gettid), SIGSYS);
    sc1(__NR_exit_group, 128 + SIGSYS);
    __builtin_unreachable();
}

static void __attribute__((noinline)) deliver_guest_sigsys(int sig, siginfo_t *info, void *ucontext, int forced) {
    while (__atomic_test_and_set(&g_sigsys_lock, __ATOMIC_ACQUIRE)) cpu_relax();
    struct k_sigaction act = g_guest_sigsys;
    if ((act.sa_flags & SA_RESETHAND) && act.sa_handler_fn != SIG_DFL && act.sa_handler_fn != SIG_IGN) {
        memset(&g_guest_sigsys, 0, sizeof(g_guest_sigsys));
    }
    __atomic_clear(&g_sigsys_lock, __ATOMIC_RELEASE);

    if (act.sa_handler_fn == SIG_IGN && !forced) return;
    if (act.sa_handler_fn == SIG_DFL || act.sa_handler_fn == SIG_IGN) terminate_sigsys(1);

    ucontext_t *uc = (ucontext_t *)ucontext;
    uint64_t gmask = 0;
    if (uc) memcpy(&gmask, &uc->uc_sigmask, 8);
    gmask |= act.sa_mask;
    gmask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
    (void)sc4(__NR_rt_sigprocmask, SIG_SETMASK, (long)&gmask, 0, 8);

    if (act.sa_flags & SA_SIGINFO) {
        void (*fn)(int, siginfo_t *, void *) = (void (*)(int, siginfo_t *, void *))(void *)act.sa_handler_fn;
        fn(sig, info, ucontext);
    } else {
        act.sa_handler_fn(sig);
    }
}

static uint32_t eval_cbpf(const struct sock_filter *insns, uint16_t len, const struct seccomp_data *sd) {
    uint32_t A = 0, X = 0, M[16];
    memset(M, 0, sizeof(M));
    const uint8_t *raw = (const uint8_t *)sd;
    for (uint32_t pc = 0; pc < len; ) {
        const struct sock_filter *in = &insns[pc++];
        uint32_t k = in->k;
        uint16_t code = in->code;
        switch (BPF_CLASS(code)) {
        case BPF_LD:
            if (code == (BPF_LD | BPF_W | BPF_ABS)) {
                if (k + 4U > sizeof(*sd) || (k & 3U)) return SECCOMP_RET_KILL_PROCESS;
                memcpy(&A, raw + k, 4);
            } else if (code == (BPF_LD | BPF_W | BPF_LEN)) {
                A = (uint32_t)sizeof(*sd);
            } else if (code == (BPF_LD | BPF_IMM)) {
                A = k;
            } else if (code == (BPF_LD | BPF_MEM)) {
                A = M[k & 15U];
            } else {
                return SECCOMP_RET_KILL_PROCESS;
            }
            break;
        case BPF_LDX:
            if (code == (BPF_LDX | BPF_W | BPF_LEN)) X = (uint32_t)sizeof(*sd);
            else if (code == (BPF_LDX | BPF_IMM)) X = k;
            else if (code == (BPF_LDX | BPF_MEM)) X = M[k & 15U];
            else return SECCOMP_RET_KILL_PROCESS;
            break;
        case BPF_ST:  M[k & 15U] = A; break;
        case BPF_STX: M[k & 15U] = X; break;
        case BPF_ALU: {
            uint32_t rhs = (BPF_SRC(code) == BPF_X) ? X : k;
            switch (BPF_OP(code)) {
            case BPF_ADD: A += rhs; break;
            case BPF_SUB: A -= rhs; break;
            case BPF_MUL: A *= rhs; break;
            case BPF_DIV: if (rhs == 0) return SECCOMP_RET_KILL_THREAD; A /= rhs; break;
            case BPF_MOD: if (rhs == 0) return SECCOMP_RET_KILL_THREAD; A %= rhs; break;
            case BPF_OR:  A |= rhs; break;
            case BPF_AND: A &= rhs; break;
            case BPF_XOR: A ^= rhs; break;
            case BPF_LSH: A = (rhs >= 32U) ? 0U : (A << rhs); break;
            case BPF_RSH: A = (rhs >= 32U) ? 0U : (A >> rhs); break;
            case BPF_NEG: A = 0U - A; break;
            default: return SECCOMP_RET_KILL_PROCESS;
            }
            break;
        }
        case BPF_JMP: {
            if (BPF_OP(code) == BPF_JA) {
                if (k >= (uint32_t)len - pc) return SECCOMP_RET_KILL_PROCESS;
                pc += k;
                break;
            }
            uint32_t rhs = (BPF_SRC(code) == BPF_X) ? X : k;
            int cond = 0;
            switch (BPF_OP(code)) {
            case BPF_JEQ:  cond = (A == rhs); break;
            case BPF_JGT:  cond = (A > rhs); break;
            case BPF_JGE:  cond = (A >= rhs); break;
            case BPF_JSET: cond = ((A & rhs) != 0); break;
            default: return SECCOMP_RET_KILL_PROCESS;
            }
            pc += cond ? in->jt : in->jf;
            break;
        }
        case BPF_RET:
            return (BPF_RVAL(code) == BPF_A) ? A : k;
        case BPF_MISC:
            if (code == (BPF_MISC | BPF_TAX)) X = A;
            else if (code == (BPF_MISC | BPF_TXA)) A = X;
            else return SECCOMP_RET_KILL_PROCESS;
            break;
        default:
            return SECCOMP_RET_KILL_PROCESS;
        }
    }
    return SECCOMP_RET_KILL_PROCESS;
}

static uint32_t seccomp_action_prio(uint32_t ret) {
    switch (ret & SECCOMP_RET_ACTION_FULL) {
    case SECCOMP_RET_KILL_PROCESS: return 0;
    case SECCOMP_RET_KILL_THREAD:  return 1;
    case SECCOMP_RET_TRAP:         return 2;
    case SECCOMP_RET_ERRNO:        return 3;
    case SECCOMP_RET_USER_NOTIF:   return 4;
    case SECCOMP_RET_TRACE:        return 5;
    case SECCOMP_RET_LOG:          return 6;
    case SECCOMP_RET_ALLOW:        return 7;
    default:                       return 0;
    }
}

static int __attribute__((noinline)) check_guest_bpf_trap(int sig, siginfo_t *info, ucontext_t *uc) {
    struct guest_bpf *head = __atomic_load_n(&g_guest_bpf, __ATOMIC_ACQUIRE);
    if (!head) return 0;
    struct seccomp_data sd;
#if defined(__x86_64__)
    const greg_t *g = uc->uc_mcontext.gregs;
    sd.nr = (int)g[REG_RAX];
    sd.instruction_pointer = (uint64_t)g[REG_RIP];
    sd.args[0] = (uint64_t)g[REG_RDI]; sd.args[1] = (uint64_t)g[REG_RSI];
    sd.args[2] = (uint64_t)g[REG_RDX]; sd.args[3] = (uint64_t)g[REG_R10];
    sd.args[4] = (uint64_t)g[REG_R8];  sd.args[5] = (uint64_t)g[REG_R9];
#elif defined(__aarch64__)
    sd.nr = (int)uc->uc_mcontext.regs[8];
    sd.instruction_pointer = (uint64_t)uc->uc_mcontext.pc;
    for (int i = 0; i < 6; i++) sd.args[i] = (uint64_t)uc->uc_mcontext.regs[i];
#endif
    sd.arch = TARGET_AUDIT_ARCH;

    uint32_t best = SECCOMP_RET_ALLOW, best_prio = 7;
    for (const struct guest_bpf *gb = head; gb; gb = gb->prev) {
        uint32_t cur = eval_cbpf(gb->insns, gb->len, &sd);
        uint32_t cp = seccomp_action_prio(cur);
        if (cp < best_prio) { best_prio = cp; best = cur; }
    }

    switch (best & SECCOMP_RET_ACTION_FULL) {
    case SECCOMP_RET_ALLOW:
    case SECCOMP_RET_LOG:
    case SECCOMP_RET_TRACE:
    case SECCOMP_RET_USER_NOTIF:
        return 0;
    case SECCOMP_RET_ERRNO: {
        uint32_t err = best & SECCOMP_RET_DATA;
        if (err > 4095U) err = 4095U;
        uc_set_ret(uc, -(long)err);
        return 1;
    }
    case SECCOMP_RET_TRAP:
        if (info) {
            info->si_code = SYS_SECCOMP;
            info->si_errno = (int)(best & SECCOMP_RET_DATA);
        }
        deliver_guest_sigsys(sig, info, uc, 1);
        return 1;
    case SECCOMP_RET_KILL_THREAD:
        terminate_sigsys(0);
    default:
        terminate_sigsys(1);
    }
}

static long __attribute__((noinline)) handle_install_guest_bpf(int is_prctl, unsigned long flags,
                                                               const struct sock_fprog *uprog) {
    if (!uprog) {
        return is_prctl
            ? sc5(__NR_prctl, PR_SET_SECCOMP, SECCOMP_MODE_FILTER, 0, 0, 0)
            : sc3(SYS_seccomp, SECCOMP_SET_MODE_FILTER, (long)flags, 0);
    }
    struct sock_fprog prog;
    memcpy(&prog, uprog, sizeof(prog));
    if (prog.len == 0 || prog.len > BPF_MAXINSNS) return -EINVAL;
    if (!prog.filter) return -EFAULT;

    struct sock_filter prefix[12];
    int plen = emit_pc_allow(prefix, 0);
    if ((int)prog.len > BPF_MAXINSNS - plen) return -EINVAL;

    size_t orig_bytes = (size_t)prog.len * sizeof(struct sock_filter);
    size_t wrap_sz = page_up(((size_t)plen + (size_t)prog.len) * sizeof(struct sock_filter));
    size_t save_sz = page_up(sizeof(struct guest_bpf) + orig_bytes);

    long wm = sc6(__NR_mmap, 0, (long)wrap_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (wm < 0 && wm > -4096) return wm;
    long sm = sc6(__NR_mmap, 0, (long)save_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (sm < 0 && sm > -4096) {
        (void)sc2(__NR_munmap, wm, (long)wrap_sz);
        return sm;
    }

    struct sock_filter *wbuf = (struct sock_filter *)wm;
    struct guest_bpf *gb = (struct guest_bpf *)sm;
    /* Prepend host-text ALLOW at offset 0 so all relative jumps in the guest BPF stay unchanged. */
    memcpy(wbuf, prefix, (size_t)plen * sizeof(struct sock_filter));
    memcpy(wbuf + plen, prog.filter, orig_bytes);
    memcpy(gb->insns, prog.filter, orig_bytes);
    gb->map_sz = save_sz;
    gb->len = prog.len;

    struct sock_fprog wprog = { .len = (unsigned short)(plen + prog.len), .filter = wbuf };
    while (__atomic_test_and_set(&g_bpf_lock, __ATOMIC_ACQUIRE)) cpu_relax();
    gb->prev = g_guest_bpf;
    long r = is_prctl
        ? sc5(__NR_prctl, PR_SET_SECCOMP, SECCOMP_MODE_FILTER, (long)&wprog, 0, 0)
        : sc3(SYS_seccomp, SECCOMP_SET_MODE_FILTER, (long)flags, (long)&wprog);
    int ok = (r == 0) || (!is_prctl && (flags & (1UL << 3)) /* SECCOMP_FILTER_FLAG_NEW_LISTENER */ && r > 0);
    if (ok) {
        (void)sc3(__NR_mprotect, sm, (long)save_sz, PROT_READ);
        __atomic_store_n(&g_guest_bpf, gb, __ATOMIC_RELEASE);
    }
    __atomic_clear(&g_bpf_lock, __ATOMIC_RELEASE);

    (void)sc2(__NR_munmap, wm, (long)wrap_sz);
    if (!ok) (void)sc2(__NR_munmap, sm, (long)save_sz);
    return r;
}

static void install_seccomp_and_sigsys(void) {
    stack_t ss;
    ss.ss_sp = g_host_arena;
    ss.ss_flags = 0;
    ss.ss_size = ALTSTACK_SIZE;
    long r = sc2(__NR_sigaltstack, (long)&ss, 0);
    if (r < 0) die("sigaltstack failed", r);

    struct k_sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler_fn = (void (*)(int))(void *)sigsys_handler;
    /* Block async guest signals (e.g. Go SIGURG, GC SIGUSR1) while inside sigsys_handler;
     * keep SIGSYS, SIGSEGV, SIGBUS unblocked so Box64 protectDB / Wine PAGE_GUARD handlers can run. */
    sa.sa_mask = ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)) |
                   (1ULL << (SIGSEGV - 1)) | (1ULL << (SIGBUS - 1)));
#if defined(__x86_64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTORER | SA_NODEFER;
    sa.sa_restorer = sigsys_restorer;
#elif defined(__aarch64__)
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER;
#endif
    r = sc4(__NR_rt_sigaction, SIGSYS, (long)&sa, 0, 8);
    if (r < 0) die("rt_sigaction(SIGSYS) failed", r);

    /* Probe host statx(2) AFTER SIGSYS handler + altstack are installed:
     * Android 10 (API 29, Linux 4.9) lacks statx AND its parent Zygote seccomp blocks
     * statx with SECCOMP_RET_TRAP (SIGSYS). Running the probe under g_probing_host_syscall
     * lets our handler return -ENOSYS quietly instead of terminating janux or polluting stderr. */
    {
        struct statx stx;
        memset(&stx, 0, sizeof(stx));
        __atomic_store_n(&g_probing_host_syscall, 1, __ATOMIC_RELEASE);
        long sr = sc5(__NR_statx, AT_FDCWD, (long)".", 0, 0, (long)&stx);
        __atomic_store_n(&g_probing_host_syscall, 0, __ATOMIC_RELEASE);
        if (sr == -ENOSYS) g_statx_nosys = 1;
    }

    /*
     * BPF layout: check arch and nr BEFORE instruction_pointer so Linux 5.11+ caches
     * untrapped hot syscalls in its constant-action allow bitmap. Only trapped hits
     * jump to the shared tail that exempts [g_host_text_lo, g_host_text_hi).
     */
    static const uint32_t trapped[] = {
#ifdef __NR_open
        __NR_open,
#endif
#ifdef __NR_creat
        __NR_creat,
#endif
        __NR_openat,
#ifdef __NR_stat
        __NR_stat,
#endif
#ifdef __NR_lstat
        __NR_lstat,
#endif
        __NR_newfstatat,
#ifdef __NR_access
        __NR_access,
#endif
        __NR_faccessat, __NR_faccessat2,
#ifdef __NR_readlink
        __NR_readlink,
#endif
        __NR_readlinkat,
#ifdef __NR_symlink
        __NR_symlink,
#endif
        __NR_symlinkat,
#ifdef __NR_link
        __NR_link,
#endif
        __NR_linkat,
#ifdef __NR_rename
        __NR_rename,
#endif
#ifdef __NR_renameat
        __NR_renameat,
#endif
        __NR_renameat2,
#ifdef __NR_unlink
        __NR_unlink,
#endif
        __NR_unlinkat,
#ifdef __NR_rmdir
        __NR_rmdir,
#endif
#ifdef __NR_mkdir
        __NR_mkdir,
#endif
        __NR_mkdirat,
#ifdef __NR_mknod
        __NR_mknod,
#endif
        __NR_mknodat,
#ifdef __NR_chmod
        __NR_chmod,
#endif
        __NR_fchmodat,
#ifdef __NR_chown
        __NR_chown,
#endif
#ifdef __NR_lchown
        __NR_lchown,
#endif
        __NR_fchownat,
        __NR_truncate,
#ifdef __NR_utime
        __NR_utime,
#endif
#ifdef __NR_utimes
        __NR_utimes,
#endif
#ifdef __NR_futimesat
        __NR_futimesat,
#endif
        __NR_utimensat,
        __NR_chdir, __NR_chroot, __NR_getcwd, __NR_statfs, __NR_inotify_add_watch,
        __NR_getxattr, __NR_lgetxattr, __NR_listxattr, __NR_llistxattr,
        __NR_setxattr, __NR_lsetxattr, __NR_removexattr, __NR_lremovexattr,
        __NR_connect, __NR_bind, __NR_listen, __NR_accept4,
#ifdef __NR_accept
        __NR_accept,
#endif
        __NR_getsockname, __NR_getpeername, __NR_recvmsg,
        __NR_execve, __NR_execveat,
#ifdef __NR_vfork
        __NR_vfork,
#endif
        __NR_rt_sigaction, __NR_rt_sigprocmask, __NR_rt_sigsuspend, __NR_sigaltstack,
#if JANUX_ENABLE_SYSV
        __NR_shmget, __NR_shmat, __NR_shmdt, __NR_shmctl,
        __NR_semget, __NR_semop, __NR_semtimedop, __NR_semctl,
#endif
#if JANUX_ENABLE_DYN_MOUNT
        __NR_mount, __NR_umount2, __NR_pivot_root, __NR_unshare,
        __NR_mount_setattr, __NR_capset, __NR_sethostname,
        __NR_getdents64,
        __NR_dup, __NR_dup3,
#ifdef __NR_dup2
        __NR_dup2,
#endif
#endif
        /* Trap cold cred setters even without --fake-root so Android Zygote seccomp cannot reject no-op setgid(getgid()). */
        __NR_setuid, __NR_setgid, __NR_setreuid, __NR_setregid,
        __NR_setresuid, __NR_setresgid, __NR_setgroups,
#ifdef __NR_setfsuid
        __NR_setfsuid,
#endif
#ifdef __NR_setfsgid
        __NR_setfsgid,
#endif
    };
    static const uint32_t fake_root_trapped[] = {
        __NR_fchown, __NR_sendmsg,
        __NR_getuid, __NR_geteuid, __NR_getgid, __NR_getegid,
        __NR_getresuid, __NR_getresgid, __NR_getgroups,
    };

    uint32_t list[128];
    const int list_cap = (int)(sizeof(list) / sizeof(list[0]));
    int lcnt = 0;
    for (size_t i = 0; i < sizeof(trapped) / sizeof(trapped[0]); i++) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = trapped[i];
    }
    if (!g_statx_nosys) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_statx;
    }
    int ro_guard = g_has_ro_binds;
#if JANUX_ENABLE_DYN_MOUNT
    ro_guard = 1;
#endif
    if (g_fake_root) {
        for (size_t i = 0; i < sizeof(fake_root_trapped) / sizeof(fake_root_trapped[0]); i++) {
            if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
            list[lcnt++] = fake_root_trapped[i];
        }
    } else if (ro_guard) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_fchown;
    }
    if (ro_guard) {
        static const uint32_t ro_fd_trapped[] = {
            __NR_fchmod, __NR_fsetxattr, __NR_fremovexattr,
        };
        for (size_t i = 0; i < sizeof(ro_fd_trapped) / sizeof(ro_fd_trapped[0]); i++) {
            if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
            list[lcnt++] = ro_fd_trapped[i];
        }
    }
    if (g_fake_root || vinput_is_enabled() || vusb_is_enabled()) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_fstat;
    }
    if (vdev_has_sys_dev_char_filter() || ro_guard) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_fstatfs;
    }
    if (vinput_is_enabled()) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_getsockopt;
    }
    if (g_memfd_need_nosys) {
        if (lcnt >= list_cap) die("BPF syscall list overflow", lcnt);
        list[lcnt++] = __NR_memfd_create;
    }
    for (int i = 1; i < lcnt; i++) {
        uint32_t v = list[i];
        int j = i - 1;
        while (j >= 0 && list[j] > v) { list[j + 1] = list[j]; j--; }
        list[j + 1] = v;
    }

    struct sock_filter f[384];
    const int fcap = (int)(sizeof(f) / sizeof(f[0]));
    int trap_jt[128], n_tjt = 0;
    const int tjt_cap = (int)(sizeof(trap_jt) / sizeof(trap_jt[0]));
    int trap_ja[16], n_tja = 0;
    const int tja_cap = (int)(sizeof(trap_ja) / sizeof(trap_ja[0]));
    int allow_jf[128], n_ajf = 0;
    const int ajf_cap = (int)(sizeof(allow_jf) / sizeof(allow_jf[0]));
    int n = 0;

#define BPF_EMIT(...) do { \
    if (n >= fcap) die("BPF filter overflow", n); \
    f[n++] = (struct sock_filter)__VA_ARGS__; \
} while (0)
#define BPF_EMIT_TRAP_JA() do { \
    if (n >= fcap) die("BPF filter overflow", n); \
    if (n_tja >= tja_cap) die("BPF trap_ja overflow", n_tja); \
    trap_ja[n_tja++] = n++; \
} while (0)

    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TARGET_AUDIT_ARCH, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)));

    /* Fast ENOSYS fallbacks in kernel (janux never issues these after startup) */
    uint32_t fast_enosys[5] = {
        __NR_rseq, __NR_clone3, __NR_openat2, __NR_fchmodat2, 0
    };
    int n_fast_enosys = 4;
    if (g_statx_nosys) fast_enosys[n_fast_enosys++] = __NR_statx;
    for (int i = 0; i < n_fast_enosys; i++) {
        uint8_t jt = (uint8_t)(n_fast_enosys - 1 - i);
        uint8_t jf = (i == n_fast_enosys - 1) ? 1 : 0;
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, fast_enosys[i], jt, jf));
    }
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS));

    /* Conditional traps: only load args when nr matches, then return ALLOW or jump to PC tail */
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_mprotect, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendto, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[5])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 12, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
#if JANUX_ENABLE_DYN_MOUNT
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K,
                      (uint32_t)(CLONE_VFORK | CLONE_NEWNS | CLONE_NEWUSER | CLONE_NEWPID |
                                 CLONE_NEWUTS | CLONE_NEWIPC | CLONE_NEWNET | CLONE_NEWCGROUP), 1, 0));
#else
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, CLONE_VFORK, 1, 0));
#endif
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    if (vinput_is_enabled()) {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 13));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCGETS2, 10, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETS2, 9, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSW2, 8, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSF2, 7, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SIOCGIFINDEX, 6, 0));
        BPF_EMIT(BPF_STMT(BPF_ALU | BPF_AND | BPF_K, 0x0000FFFFU));
        /* Exempt 'H' nr=0 (DMA_HEAP_IOCTL_ALLOC = 0xc0184800); Linux hidraw ioctls start at nr=0x01. */
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x00004800U, 3, 0));
        BPF_EMIT(BPF_STMT(BPF_ALU | BPF_AND | BPF_K, 0x0000FF00U));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x00004500U, 2, 0)); /* 'E' << 8 */
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x00004800U, 1, 0)); /* 'H' << 8, nr != 0 */
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    } else {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 8));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCGETS2, 5, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETS2, 4, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSW2, 3, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_TCSETSF2, 2, 0));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SIOCGIFINDEX, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    }

    if (vdev_uevent_enabled()) {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 0, 6));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_AF_NETLINK, 0, 2));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_NETLINK_KOBJECT_UEVENT, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    }

    if (!vinput_is_enabled() && g_fake_root) {
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getsockopt, 0, 6));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SOL_SOCKET, 0, 2));
        BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
        BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_SO_PEERCRED, 1, 0));
        BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
        BPF_EMIT_TRAP_JA();
    }

    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_seccomp, 0, 4));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SECCOMP_SET_MODE_FILTER, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

    /* Reject PTRACE_ATTACH/SEIZE by default to avoid Breakpad SIGSYS+SIGSTOP freeze; keep TRACEME untrapped. */
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ptrace, 0, 5));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_PTRACE_ATTACH, 2, 0));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, K_PTRACE_SEIZE, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();

#if JANUX_ENABLE_DYN_MOUNT
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl, 0, 9));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SYSCALL_USER_DISPATCH, 0, 1));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EINVAL));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_CAPBSET_DROP, 4, 0));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SECCOMP, 0, 2));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SECCOMP_MODE_FILTER, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();
#else
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl, 0, 8));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SYSCALL_USER_DISPATCH, 0, 1));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EINVAL));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SECCOMP, 0, 2));
    BPF_EMIT(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
    BPF_EMIT(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SECCOMP_MODE_FILTER, 1, 0));
    BPF_EMIT(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    BPF_EMIT_TRAP_JA();
#endif

#undef BPF_EMIT_TRAP_JA
#undef BPF_EMIT

    if (lcnt > 0) emit_nr_bsearch(f, fcap, &n, list, 0, lcnt, allow_jf, &n_ajf, ajf_cap, trap_jt, &n_tjt, tjt_cap);
    if (n + 12 > fcap) die("BPF filter overflow", n);

    int allow_idx = n;
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    int trap_idx = n;
    n = emit_pc_allow(f, n);
    f[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, JANUX_RET_TRAP);

    for (int i = 0; i < n_tja; i++) {
        int idx = trap_ja[i];
        if (trap_idx <= idx) die("BPF trap_ja offset underflow", trap_idx - idx - 1);
        f[idx] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JA, (uint32_t)(trap_idx - idx - 1), 0, 0);
    }
    for (int i = 0; i < n_tjt; i++) {
        int off = trap_idx - trap_jt[i] - 1;
        if (off < 0 || off > 255) die("BPF trap offset overflow", off);
        f[trap_jt[i]].jt = (uint8_t)off;
    }
    for (int i = 0; i < n_ajf; i++) {
        int off = allow_idx - allow_jf[i] - 1;
        if (off < 0 || off > 255) die("BPF allow offset overflow", off);
        f[allow_jf[i]].jf = (uint8_t)off;
    }

    r = sc5(__NR_prctl, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    if (r < 0) die("PR_SET_NO_NEW_PRIVS failed", r);

    struct sock_fprog prog = { .len = (unsigned short)n, .filter = f };
    r = sc3(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, (long)&prog);
    if (r < 0) die("seccomp install failed", r);
}
