/* Included by janux/janux.c (Unity Build).
 * Top-level SIGSYS handler and syscall dispatch routing (execve, clone, signals,
 * credentials, SysV IPC, and Android Zygote legacy-syscall compatibility).
 */

static int __attribute__((noinline)) exec_on_host_thunk(void *p) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    return exec_guest_image(a->dfd, a->epath, a->eargv, a->eenvp, a->flags, 1,
                            &a->committed, &a->entry, &a->sp);
}

static void __attribute__((noinline, noreturn)) finish_exec_on_host(void *p, uint64_t saved_mask) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    uintptr_t entry = a->entry, sp = a->sp;
    __atomic_store_n(&g_dethread_owner, 0, __ATOMIC_RELEASE);
    __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
    /* Restore main-thread SIGSYS altstack (clone(CLONE_VM) cleared it in worker-thread parents) */
    stack_t ss;
    ss.ss_sp = g_host_arena;
    ss.ss_flags = 0;
    ss.ss_size = ALTSTACK_SIZE;
    (void)sc2(__NR_sigaltstack, (long)&ss, 0);
    saved_mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
    (void)sc4(__NR_rt_sigprocmask, SIG_SETMASK, (long)&saved_mask, 0, 8);
    enter_guest(entry, sp);
}

static int exec_host_and_enter(void *p) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    uint64_t saved_mask = a->saved_mask;
    a->entry = 0;
    int rc = exec_on_host_thunk(a);
    if (rc < 0) {
        int committed = a->committed;
        __atomic_store_n(&g_dethread_owner, 0, __ATOMIC_RELEASE);
        __atomic_clear(&g_exec_lock, __ATOMIC_RELEASE);
        if (committed) sc1(__NR_exit_group, 127);
        return rc;
    }
    finish_exec_on_host(a, saved_mask);
}

static int __attribute__((noinline)) do_sigaltstack_thunk(void *p) {
    return (int)sc2(__NR_sigaltstack, (long)p, 0);
}

static long __attribute__((noinline)) handle_exec_syscall(long nr, long a1, long a2, long a3,
                                                          long a4, long a5, const ucontext_t *uc,
                                                          int *slot_idx) {
    release_slot_now(slot_idx);
    /* Always pivot exec onto g_host_arena's dedicated exec stack so fork()+execve() from
     * a worker thread (whose sigaltstack was cleared by clone(CLONE_VM)) never unmaps its own stack. */
    while (__atomic_test_and_set(&g_exec_lock, __ATOMIC_ACQUIRE)) {
        cpu_relax();
    }
    static struct exec_on_host_args ea;
    ea.dfd = (nr == __NR_execve) ? AT_FDCWD : (int)a1;
    ea.flags = (nr == __NR_execve) ? 0 : (int)a5;
    ea.epath = (nr == __NR_execve) ? (const char *)a1 : (const char *)a2;
    ea.eargv = (nr == __NR_execve) ? (char *const *)a2 : (char *const *)a3;
    ea.eenvp = (nr == __NR_execve) ? (char *const *)a3 : (char *const *)a4;
    ea.committed = 0;
    ea.saved_mask = 0;
    memcpy(&ea.saved_mask, &uc->uc_sigmask, 8);
    ea.entry = 0;
    ea.sp = 0;
    uintptr_t estk = (uintptr_t)g_host_arena + EXECSTACK_OFFSET + EXECSTACK_SIZE;
    return call_with_stack(estk, exec_host_and_enter, &ea);
}

static long __attribute__((noinline)) handle_sigaltstack_syscall(long a1, long a2, ucontext_t *uc) {
    /* rt_sigreturn runs restore_altstack(&uc->uc_stack), overwriting any kernel sigaltstack
     * called inside the handler — so mutate uc->uc_stack directly (just like uc->uc_sigmask).
     * Hide g_host_arena and ignore undersized stacks (<32 KiB, e.g. Nix's 22 KiB heap stack),
     * while letting Go's 32 KiB gsignal stack through cleanly. */
    int is_host = (uc->uc_stack.ss_sp == g_host_arena);
    uintptr_t gsp = uc_get_sp(uc);
    uintptr_t slo = (uintptr_t)uc->uc_stack.ss_sp;
    int guest_on_stack = (!is_host && !(uc->uc_stack.ss_flags & SS_DISABLE) &&
                          gsp > slo && gsp - slo <= uc->uc_stack.ss_size);
    stack_t old = uc->uc_stack;
    if (is_host) {
        memset(&old, 0, sizeof(old));
        old.ss_flags = SS_DISABLE;
    } else if (guest_on_stack) {
        old.ss_flags |= SS_ONSTACK;
    } else {
        old.ss_flags &= ~SS_ONSTACK;
    }
    long ret = 0;
    if (a1) {
        stack_t req;
        memcpy(&req, (const void *)a1, sizeof(req));
        int bad_flags = req.ss_flags & ~(SS_DISABLE | SS_ONSTACK | (int)0x80000000U);
        if (bad_flags) {
            ret = -EINVAL;
        } else if (guest_on_stack) {
            ret = -EPERM;
        } else if (req.ss_flags & SS_DISABLE) {
            if (!is_host) {
                stack_t dis = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
                while (__atomic_test_and_set(&g_altstack_lock, __ATOMIC_ACQUIRE)) cpu_relax();
                ret = call_with_stack((uintptr_t)g_host_arena + ALTTHUNK_OFFSET + ALTTHUNK_SIZE,
                                      do_sigaltstack_thunk, &dis);
                __atomic_clear(&g_altstack_lock, __ATOMIC_RELEASE);
                if (ret == 0) uc->uc_stack = dis;
            }
        } else if (req.ss_size >= 32768) {
            req.ss_flags &= ~SS_ONSTACK;
            /* Update both kernel sas_ss (off-altstack to avoid EPERM) and uc->uc_stack (so rt_sigreturn won't revert it) */
            while (__atomic_test_and_set(&g_altstack_lock, __ATOMIC_ACQUIRE)) cpu_relax();
            ret = call_with_stack((uintptr_t)g_host_arena + ALTTHUNK_OFFSET + ALTTHUNK_SIZE,
                                  do_sigaltstack_thunk, &req);
            __atomic_clear(&g_altstack_lock, __ATOMIC_RELEASE);
            if (ret == 0) uc->uc_stack = req;
        }
    }
    if (ret == 0 && a2) memcpy((void *)a2, &old, sizeof(old));
    return ret;
}

static long __attribute__((noinline)) handle_rt_sigaction_syscall(long a1, long a2, long a3, long a4) {
    if (a1 == SIGSYS) {
        if (a4 != 8) return -EINVAL;
        while (__atomic_test_and_set(&g_sigsys_lock, __ATOMIC_ACQUIRE)) cpu_relax();
        struct k_sigaction old = g_guest_sigsys;
        if (a2) memcpy(&g_guest_sigsys, (const void *)a2, sizeof(g_guest_sigsys));
        __atomic_clear(&g_sigsys_lock, __ATOMIC_RELEASE);
        if (a3) memcpy((void *)a3, &old, sizeof(old));
        return 0;
    }
    if (a2 && a4 == 8) {
        struct k_sigaction act;
        memcpy(&act, (const void *)a2, sizeof(act));
        act.sa_mask &= ~(1ULL << (SIGSYS - 1));
        return sc4(__NR_rt_sigaction, a1, (long)&act, a3, a4);
    }
    return sc4(__NR_rt_sigaction, a1, a2, a3, a4);
}

static long handle_rt_sigprocmask_syscall(long a1, long a2, long a3, long a4, ucontext_t *uc) {
    /* rt_sigreturn restores uc->uc_sigmask over current->blocked, so we MUST mutate uc->uc_sigmask
     * directly instead of calling kernel rt_sigprocmask (whose change would be discarded on return). */
    if (a4 != 8) return -EINVAL;
    uint64_t old_mask = 0;
    memcpy(&old_mask, &uc->uc_sigmask, 8);
    if (a3) memcpy((void *)a3, &old_mask, 8);
    if (a2) {
        uint64_t in_mask = 0;
        memcpy(&in_mask, (const void *)a2, 8);
        uint64_t new_mask = old_mask;
        if (a1 == SIG_BLOCK) new_mask = old_mask | in_mask;
        else if (a1 == SIG_UNBLOCK) new_mask = old_mask & ~in_mask;
        else if (a1 == SIG_SETMASK) new_mask = in_mask;
        else return -EINVAL;
        new_mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
        memcpy(&uc->uc_sigmask, &new_mask, 8);
    }
    return 0;
}

static int is_mozilla_ipc_memfd_name(const char *name) {
    if (!name) return 0;
    if (c_strncmp(name, "mozilla-ipc", 11) != 0) return 0;
    return name[11] == '\0' || name[11] == '-';
}

static void __attribute__((noinline)) sigsys_dispatch_body(int sig, siginfo_t *info, void *ucontext,
                                                           char *p1, char *p2, struct scratch_slot *sc,
                                                           int *slot_idx) {
    (void)sig;
    (void)info;
    ucontext_t *uc = (ucontext_t *)ucontext;
#if defined(__x86_64__)
    greg_t *g = uc->uc_mcontext.gregs;
    long nr = g[REG_RAX];
    long a1 = g[REG_RDI];
    long a2 = g[REG_RSI];
    long a3 = g[REG_RDX];
    long a4 = g[REG_R10];
    long a5 = g[REG_R8];
    long a6 = g[REG_R9];
    uintptr_t pc = (uintptr_t)g[REG_RIP];
#elif defined(__aarch64__)
    long nr = (long)uc->uc_mcontext.regs[8];
    long a1 = (long)uc->uc_mcontext.regs[0];
    long a2 = (long)uc->uc_mcontext.regs[1];
    long a3 = (long)uc->uc_mcontext.regs[2];
    long a4 = (long)uc->uc_mcontext.regs[3];
    long a5 = (long)uc->uc_mcontext.regs[4];
    long a6 = (long)uc->uc_mcontext.regs[5];
    uintptr_t pc = (uintptr_t)uc->uc_mcontext.pc;
#endif
    long ret = -ENOSYS;

    /* Guard against infinite recursion if Android's own Zygote seccomp traps a host syscall */
    if (pc >= g_host_text_lo && pc < g_host_text_hi) {
        write_str(2, "janux: host syscall blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
        uc_set_ret(uc, -ENOSYS);
        return;
    }

    if (dispatch_fs_syscall(nr, a1, a2, a3, a4, a5, a6, p1, p2, sc, slot_idx, &ret)) {
        uc_set_ret(uc, ret);
        return;
    }

    switch (nr) {
    /* --- Memory protection (Android SELinux execmod fallback) --- */
    case __NR_mprotect:
        ret = handle_mprotect_exec((uintptr_t)a1, (size_t)a2, a3, p1, p2, sc);
        break;

    /* --- Process / Exec / Signals --- */
    case __NR_execve:
    case __NR_execveat:
        ret = handle_exec_syscall(nr, a1, a2, a3, a4, a5, uc, slot_idx);
        break;
#ifdef __NR_vfork
    case __NR_vfork:
        /* Avoid shared VM across userspace execve */
        release_slot_now(slot_idx);
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        if (ret == 0) {
            scratch_reset_all();
            robust_list_reset();
            ovl_on_fork_child();
        }
        break;
#endif
    case __NR_clone: {
        /* Trapped on CLONE_VFORK and (when JANUX_ENABLE_DYN_MOUNT) CLONE_NEW* namespace flags.
         * Strip CLONE_VM|CLONE_VFORK (for userspace execve safety) and supported virtual ns bits. */
        unsigned long uflags = (unsigned long)a1;
        if (uflags & (unsigned long)DMNT_VNS_CLONE_UNSUPPORTED) {
            ret = -EPERM;
            break;
        }
        uint32_t ns_flags = (uint32_t)(uflags & (unsigned long)DMNT_VNS_SUPPORTED);
        release_slot_now(slot_idx);
        unsigned long real_flags = uflags & ~(unsigned long)DMNT_VNS_SUPPORTED;
        if (real_flags & (unsigned long)CLONE_VFORK) {
            real_flags &= ~(unsigned long)(CLONE_VM | CLONE_VFORK);
        }
        long r = sc5(__NR_clone, (long)real_flags, 0, a3, a4, a5);
        if (r == 0) {
            scratch_reset_all();
            robust_list_reset();
            dmnt_on_clone_child(ns_flags);
            if (a2 != 0) uc_set_sp(uc, (uintptr_t)a2);
        }
        ret = r;
        break;
    }
    case __NR_mount:
        ret = handle_mount_syscall((const char *)a1, (const char *)a2, (const char *)a3,
                                   (unsigned long)a4, (const void *)a5, sc);
        break;
    case __NR_umount2:
        ret = handle_umount2_syscall((const char *)a1, (int)a2, sc);
        break;
    case __NR_pivot_root:
        ret = handle_pivot_root_syscall((const char *)a1, (const char *)a2, sc);
        break;
    case __NR_unshare:
        ret = handle_unshare_syscall((unsigned long)a1);
        break;
    case __NR_mount_setattr:
        ret = handle_mount_setattr_syscall((int)a1, (const char *)a2, (unsigned int)a3,
                                           (const struct k_mount_attr *)a4, (size_t)a5, sc);
        break;
    case __NR_capset:
        ret = handle_capset_syscall(a1, a2);
        break;
    case __NR_sethostname:
        ret = handle_sethostname_syscall((const char *)a1, a2);
        break;
    case __NR_dup:
        ret = sc1(__NR_dup, a1);
        if (ret >= 0 && __builtin_expect(dyn_mnt_active(), 0)) {
            dmnt_dfd_dup((int)a1, (int)ret);
            ovl_dir_dup((int)a1, (int)ret);
        }
        break;
    case __NR_dup3:
        ret = sc3(__NR_dup3, a1, a2, a3);
        if (ret >= 0 && __builtin_expect(dyn_mnt_active(), 0)) {
            dmnt_dfd_dup((int)a1, (int)ret);
            ovl_dir_dup((int)a1, (int)ret);
        }
        break;
    case __NR_sigaltstack:
        ret = handle_sigaltstack_syscall(a1, a2, uc);
        break;
    case SYS_seccomp:
        ret = (a1 == SECCOMP_SET_MODE_FILTER)
            ? handle_install_guest_bpf(0, (unsigned long)a2, (const struct sock_fprog *)a3)
            : sc3(SYS_seccomp, a1, a2, a3);
        break;
    case __NR_ptrace:
        if ((a1 == K_PTRACE_ATTACH || a1 == K_PTRACE_SEIZE) &&
            !__atomic_load_n(&g_allow_ptrace_attach, __ATOMIC_ACQUIRE)) {
            ret = -EPERM;
        } else {
            ret = sc4(__NR_ptrace, a1, a2, a3, a4);
        }
        break;
    case __NR_prctl:
        if (a1 == PR_SET_SECCOMP && a2 == SECCOMP_MODE_FILTER) {
            ret = handle_install_guest_bpf(1, 0, (const struct sock_fprog *)a3);
        } else if (a1 == PR_CAPBSET_DROP) {
            ret = handle_prctl_capbset_drop(a2);
        } else {
            ret = sc5(__NR_prctl, a1, a2, a3, a4, a5);
        }
        break;
    case __NR_rt_sigaction:
        ret = handle_rt_sigaction_syscall(a1, a2, a3, a4);
        break;
    case __NR_rt_sigprocmask:
        ret = handle_rt_sigprocmask_syscall(a1, a2, a3, a4, uc);
        break;
    case __NR_rt_sigsuspend:
        release_slot_now(slot_idx);
        if (!a1 || a2 != 8) {
            ret = sc2(__NR_rt_sigsuspend, a1, a2);
        } else {
            uint64_t mask = 0;
            memcpy(&mask, (const void *)a1, 8);
            mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
            ret = sc2(__NR_rt_sigsuspend, (long)&mask, 8);
        }
        break;

    /* --- Fake root identity with virtual cred tracking (needed by sshd permanently_set_uid) --- */
    case __NR_getuid:  ret = g_fake_root ? (long)g_ruid : sc0(nr); break;
    case __NR_geteuid: ret = g_fake_root ? (long)g_euid : sc0(nr); break;
    case __NR_getgid:  ret = g_fake_root ? (long)g_rgid : sc0(nr); break;
    case __NR_getegid: ret = g_fake_root ? (long)g_egid : sc0(nr); break;
    case __NR_getresuid:
    case __NR_getresgid:
        if (g_fake_root) {
            int u = (nr == __NR_getresuid);
            if (a1) *(uint32_t *)a1 = u ? g_ruid : g_rgid;
            if (a2) *(uint32_t *)a2 = u ? g_euid : g_egid;
            if (a3) *(uint32_t *)a3 = u ? g_suid : g_sgid;
            ret = 0;
        } else {
            ret = sc3(nr, a1, a2, a3);
        }
        break;
    case __NR_setuid:
    case __NR_setgid:
        ret = vcred_set_id(nr == __NR_setuid, (uint32_t)a1);
        break;
    case __NR_setreuid:
    case __NR_setregid:
        ret = vcred_setre_id(nr == __NR_setreuid, (uint32_t)a1, (uint32_t)a2);
        break;
    case __NR_setresuid:
        ret = vcred_setres(g_fake_root && g_euid == 0, &g_ruid, &g_euid, &g_suid, &g_fsuid,
                           (uint32_t)a1, (uint32_t)a2, (uint32_t)a3);
        break;
    case __NR_setresgid:
        ret = vcred_setres(g_fake_root && g_euid == 0, &g_rgid, &g_egid, &g_sgid, &g_fsgid,
                           (uint32_t)a1, (uint32_t)a2, (uint32_t)a3);
        break;
    case __NR_getgroups:
        ret = vcred_getgroups(a1, a2);
        break;
    case __NR_setgroups:
        ret = vcred_setgroups(a1, a2);
        break;
#if defined(__NR_setfsuid) || defined(__NR_setfsgid)
#ifdef __NR_setfsuid
    case __NR_setfsuid:
#endif
#ifdef __NR_setfsgid
    case __NR_setfsgid:
#endif
        ret = vcred_setfs_id(nr == __NR_setfsuid, (uint32_t)a1);
        break;
#endif

    /* --- SysV IPC --- */
    case __NR_shmget:
        ret = handle_shmget((int32_t)a1, (size_t)a2, (int)a3, p1);
        break;
    case __NR_shmat:
        ret = handle_shmat((int32_t)a1, (uintptr_t)a2, (int)a3, p1);
        break;
    case __NR_shmdt:
        ret = handle_shmdt((uintptr_t)a1, p1);
        break;
    case __NR_shmctl:
        ret = handle_shmctl((int32_t)a1, (int)a2, (void *)a3, p1);
        break;
    case __NR_semget:
        ret = handle_semget((int32_t)a1, (int)a2, (int)a3, p1);
        break;
    case __NR_semctl:
        ret = handle_semctl((int32_t)a1, (int)a2, (int)a3, (unsigned long)a4, p1);
        break;
    case __NR_semop:
        ret = handle_semtimedop((int32_t)a1, (const struct sembuf *)a2, (size_t)a3, NULL, p1, slot_idx);
        break;
    case __NR_semtimedop:
        ret = handle_semtimedop((int32_t)a1, (const struct sembuf *)a2, (size_t)a3,
                                (const struct k_timespec *)a4, p1, slot_idx);
        break;

    case __NR_memfd_create:
        if (g_memfd_need_nosys && is_mozilla_ipc_memfd_name((const char *)a1)) {
            ret = -ENOSYS;
        } else {
            ret = sc2(__NR_memfd_create, a1, a2);
        }
        break;

    /* Harmless optional/modern syscalls that Android Zygote seccomp may trap with RET_TRAP
     * (higher priority than our RET_ERRNO); guests expect silent -ENOSYS fallback. */
    case __NR_rseq:
    case __NR_clone3:
    case __NR_openat2:
    case __NR_fchmodat2:
    case __NR_pidfd_send_signal:
    case __NR_pidfd_open:
    case __NR_close_range:
    case __NR_pidfd_getfd:
    case __NR_process_madvise:
    case __NR_epoll_pwait2:
    case __NR_landlock_create_ruleset:
    case __NR_landlock_add_rule:
    case __NR_landlock_restrict_self:
    case __NR_memfd_secret:
    case __NR_futex_waitv:
    case __NR_io_uring_setup:
    case __NR_io_uring_enter:
    case __NR_io_uring_register:
#ifdef __NR_fanotify_init
    case __NR_fanotify_init:
#endif
#ifdef __NR_fanotify_mark
    case __NR_fanotify_mark:
#endif
        ret = -ENOSYS;
        break;

    /* --- Futex robust list (passive fallback when trapped by Android Zygote seccomp) --- */
    case __NR_set_robust_list:
        ret = handle_set_robust_list((uintptr_t)a1, (size_t)a2);
        break;
    case __NR_get_robust_list:
        ret = handle_get_robust_list((int)a1, (uintptr_t)a2, (uintptr_t)a3);
        break;

    /* --- Legacy syscalls trapped by Android Zygote seccomp -> modern equivalents --- */
#ifdef __NR_accept
    case __NR_accept:
        release_slot_now(slot_idx);
        ret = sc4(__NR_accept4, a1, a2, a3, 0);
        if (ret >= 0) net_tcp_on_accept((int)ret);
        break;
#endif
#ifdef __NR_fork
    case __NR_fork:
        release_slot_now(slot_idx);
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        if (ret == 0) {
            scratch_reset_all();
            robust_list_reset();
            ovl_on_fork_child();
        }
        break;
#endif
#ifdef __NR_pipe
    case __NR_pipe:
        ret = sc2(__NR_pipe2, a1, 0);
        break;
#endif
#ifdef __NR_dup2
    case __NR_dup2:
        if (a1 == a2) {
            long fl = sc3(__NR_fcntl, a1, F_GETFL, 0);
            ret = fl < 0 ? fl : a2;
        } else {
            ret = sc3(__NR_dup3, a1, a2, 0);
            if (ret >= 0 && __builtin_expect(dyn_mnt_active(), 0)) {
                dmnt_dfd_dup((int)a1, (int)ret);
                ovl_dir_dup((int)a1, (int)ret);
            }
        }
        break;
#endif
#ifdef __NR_pause
    case __NR_pause:
        release_slot_now(slot_idx);
        ret = sc5(__NR_ppoll, 0, 0, 0, 0, 8);
        break;
#endif
#ifdef __NR_poll
    case __NR_poll: {
        release_slot_now(slot_idx);
        struct k_timespec ts;
        const struct k_timespec *tsp = NULL;
        if ((int)a3 >= 0) {
            ts.tv_sec = (int)a3 / 1000;
            ts.tv_nsec = ((int)a3 % 1000) * 1000000L;
            tsp = &ts;
        }
        ret = sc5(__NR_ppoll, a1, a2, (long)tsp, 0, 8);
        break;
    }
#endif
#ifdef __NR_select
    case __NR_select: {
        release_slot_now(slot_idx);
        struct k_timespec ts;
        struct k_timespec *tsp = NULL;
        struct k_timeval *tv = (struct k_timeval *)a5;
        if (tv) {
            ts.tv_sec = tv->tv_sec;
            ts.tv_nsec = tv->tv_usec * 1000L;
            tsp = &ts;
        }
        ret = sc6(__NR_pselect6, a1, a2, a3, a4, (long)tsp, 0);
        if (tv && ret >= 0) {
            tv->tv_sec = ts.tv_sec;
            tv->tv_usec = ts.tv_nsec / 1000L;
        }
        break;
    }
#endif
#ifdef __NR_epoll_create
    case __NR_epoll_create:
        ret = sc1(__NR_epoll_create1, 0);
        break;
#endif
#ifdef __NR_epoll_wait
    case __NR_epoll_wait:
        release_slot_now(slot_idx);
        ret = sc6(__NR_epoll_pwait, a1, a2, a3, a4, 0, 8);
        break;
#endif
#ifdef __NR_inotify_init
    case __NR_inotify_init:
        ret = sc1(__NR_inotify_init1, 0);
        break;
#endif
#ifdef __NR_eventfd
    case __NR_eventfd:
        ret = sc2(__NR_eventfd2, a1, 0);
        break;
#endif
#ifdef __NR_signalfd
    case __NR_signalfd:
        ret = sc4(__NR_signalfd4, a1, a2, a3, 0);
        break;
#endif
#ifdef __NR_getpgrp
    case __NR_getpgrp:
        ret = sc1(__NR_getpgid, 0);
        break;
#endif
#ifdef __NR_time
    case __NR_time: {
        struct k_timespec ts;
        long r = sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&ts);
        if (r < 0) ret = r;
        else {
            if (a1) *(long *)a1 = ts.tv_sec;
            ret = ts.tv_sec;
        }
        break;
    }
#endif

    default:
        /* Reached only when Android's parent Zygote seccomp trapped an unlisted syscall */
        write_str(2, "janux: blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
        ret = -ENOSYS;
        break;
    }

    uc_set_ret(uc, ret);
}

static void __attribute__((noinline)) sigsys_dispatch_fallback(int sig, siginfo_t *info, void *ucontext) {
    char p1[PATH_MAX_LEN];
    char p2[PATH_MAX_LEN];
    int slot = -1;
    sigsys_dispatch_body(sig, info, ucontext, p1, p2, NULL, &slot);
}

static void __attribute__((noinline)) sigsys_dispatch(int sig, siginfo_t *info, void *ucontext) {
    int slot = scratch_acquire();
    if (__builtin_expect(slot >= 0, 1)) {
        struct scratch_slot *sc = &g_scratch_pool[slot];
        sigsys_dispatch_body(sig, info, ucontext, sc->p1, sc->p2, sc, &slot);
        if (slot >= 0) scratch_release(slot);
    } else {
        sigsys_dispatch_fallback(sig, info, ucontext);
    }
}

/* Tiny wrapper so sibling threads killed during execve() exit using minimal stack space */
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext) {
    uint64_t owner = __atomic_load_n(&g_dethread_owner, __ATOMIC_ACQUIRE);
    if (__builtin_expect(owner != 0, 0)) {
        uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
        uint32_t cur_tid = (uint32_t)sc0(__NR_gettid);
        if (cur_pid == (uint32_t)(owner >> 32) && cur_tid != (uint32_t)owner) {
            uint64_t self_id = ((uint64_t)cur_pid << 32) | cur_tid;
            /* Let a sibling finish its brief IPC, mount, overlay, netlink vack, or net_tcp lock before exiting */
            if (sysv_holds_lock(self_id) || dmnt_holds_lock(self_id) ||
                ovl_holds_lock(self_id) || nl_vack_holds_lock(self_id) ||
                net_tcp_holds_lock(self_id)) return;
            sc1(__NR_exit, 0);
        }
    }
    if (__builtin_expect(info && info->si_code != SYS_SECCOMP, 0)) {
        deliver_guest_sigsys(sig, info, ucontext, 0);
        return;
    }
    if (ucontext) {
        uintptr_t pc = uc_get_pc((const ucontext_t *)ucontext);
        if (__builtin_expect(pc < g_host_text_lo || pc >= g_host_text_hi, 1)) {
            int tag = info ? info->si_errno : 0;
            if (__builtin_expect(tag != 0 && tag != (int)JANUX_TRAP_DATA, 0)) {
                deliver_guest_sigsys(sig, info, ucontext, 1);
                return;
            }
            if (__builtin_expect(__atomic_load_n(&g_guest_bpf, __ATOMIC_ACQUIRE) != NULL, 0)) {
                if (check_guest_bpf_trap(sig, info, (ucontext_t *)ucontext)) return;
            }
        } else if (uc_get_nr((const ucontext_t *)ucontext) == __NR_copy_file_range ||
                   uc_get_nr((const ucontext_t *)ucontext) == __NR_faccessat2 ||
                   __atomic_load_n(&g_probing_host_syscall, __ATOMIC_ACQUIRE)) {
            /* Silently return -ENOSYS for copy_file_range (trapped on Android <14 Zygote),
             * faccessat2 (Android <12 Zygote), and startup host-syscall probes (e.g. statx). */
            uc_set_ret((ucontext_t *)ucontext, -ENOSYS);
            return;
        }
    }
    sigsys_dispatch(sig, info, ucontext);
}
