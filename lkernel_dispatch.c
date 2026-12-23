/* Included by lkernel.c (single TU for -static-pie zero-relocation BPF layout). */

/* --- AF_NETLINK RTM_GETLINK fallback --- */

/* Android 11+ SELinux denies AF_NETLINK RTM_GETLINK dumps (EACCES) to hide MAC addresses,
 * causing glibc if_nameindex() to return NULL (crashing callers like WPS libkccservice.so) and
 * getifaddrs() to spin retrying if RTM_GETADDR returns an ifindex absent from RTM_GETLINK.
 * Mirror Bionic's ifaddrs approach: collect ifindexes from RTM_GETADDR + SIOCGIFNAME/SIOCGIFFLAGS
 * (no IFLA_ADDRESS / MAC) and synthesize RTM_NEWLINK + NLMSG_DONE when the kernel denies it.
 * shortcut: covers sendto(addrlen=12)+recvmsg dumps (glibc); extend to sendmsg/recvfrom if needed. */
#define NL_PENDING_MAX 8
static struct { uint64_t key; uint32_t seq; uint32_t nl_pid; } g_nl_pending[NL_PENDING_MAX];
static int g_nl_pending_cnt;

static void nl_pending_put(uint32_t pid, int fd, uint32_t seq, uint32_t nl_pid) {
    if (fd < 0) return;
    uint64_t want = ((uint64_t)pid << 32) | (uint32_t)fd;
    for (int pass = 0; pass < 2; pass++) {
        for (int i = 0; i < NL_PENDING_MAX; i++) {
            uint64_t cur = __atomic_load_n(&g_nl_pending[i].key, __ATOMIC_ACQUIRE);
            int ok = (pass == 0) ? (cur == want || cur == 0) : (cur != 1 && (uint32_t)(cur >> 32) != pid);
            if (!ok) continue;
            if (__atomic_compare_exchange_n(&g_nl_pending[i].key, &cur, 1ULL, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                g_nl_pending[i].seq = seq;
                g_nl_pending[i].nl_pid = nl_pid;
                __atomic_store_n(&g_nl_pending[i].key, want, __ATOMIC_RELEASE);
                if (cur == 0) __atomic_add_fetch(&g_nl_pending_cnt, 1, __ATOMIC_RELEASE);
                return;
            }
        }
    }
}

static int nl_pending_take(uint32_t pid, int fd, int peek, uint32_t *seq, uint32_t *nl_pid) {
    if (fd < 0 || __atomic_load_n(&g_nl_pending_cnt, __ATOMIC_ACQUIRE) <= 0) return 0;
    uint64_t want = ((uint64_t)pid << 32) | (uint32_t)fd;
    for (int i = 0; i < NL_PENDING_MAX; i++) {
        uint64_t cur = __atomic_load_n(&g_nl_pending[i].key, __ATOMIC_ACQUIRE);
        if (cur != want) continue;
        if (__atomic_compare_exchange_n(&g_nl_pending[i].key, &cur, 1ULL, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
            *seq = g_nl_pending[i].seq;
            *nl_pid = g_nl_pending[i].nl_pid;
            __atomic_store_n(&g_nl_pending[i].key, peek ? want : 0ULL, __ATOMIC_RELEASE);
            if (!peek) __atomic_sub_fetch(&g_nl_pending_cnt, 1, __ATOMIC_RELEASE);
            return 1;
        }
    }
    return 0;
}

static void nl_pending_reset(void) {
    memset(g_nl_pending, 0, sizeof(g_nl_pending));
    __atomic_store_n(&g_nl_pending_cnt, 0, __ATOMIC_RELEASE);
}

static long __attribute__((noinline)) handle_sendto_nl(long fd, const void *buf, size_t len,
                                                       long flags, const void *addr, long addrlen) {
    long ret = sc6(__NR_sendto, fd, (long)buf, (long)len, flags, (long)addr, addrlen);
    if (ret == -EACCES && buf && len >= sizeof(struct k_nlmsghdr) && addr && addrlen == 12) {
        struct k_sockaddr_nl dst;
        struct k_nlmsghdr nh;
        memcpy(&dst, addr, sizeof(dst));
        memcpy(&nh, buf, sizeof(nh));
        if (dst.nl_family == K_AF_NETLINK && nh.nlmsg_type == K_RTM_GETLINK &&
            (nh.nlmsg_flags & K_NLM_F_REQUEST) && (nh.nlmsg_flags & 0x300U) == 0x300U) {
            struct k_sockaddr_nl local;
            uint32_t llen = sizeof(local);
            memset(&local, 0, sizeof(local));
            if (sc3(__NR_getsockname, fd, (long)&local, (long)&llen) == 0 &&
                llen >= 12 && local.nl_family == K_AF_NETLINK) {
                uint32_t pid = (uint32_t)sc0(__NR_getpid);
                uint32_t npid = local.nl_pid;
                if (npid == 0 && __atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE)) npid = pid;
                nl_pending_put(pid, (int)fd, nh.nlmsg_seq, npid);
                return (long)len;
            }
        }
    }
    return ret;
}

static int nl_add_idx(int32_t *idxs, int n, int cap, int32_t v) {
    if (v <= 0) return n;
    for (int i = 0; i < n; i++) if (idxs[i] == v) return n;
    if (n < cap) idxs[n++] = v;
    return n;
}

static size_t __attribute__((noinline)) nl_build_links(uint8_t *out, size_t cap, uint32_t seq, uint32_t nl_pid) {
    int32_t idxs[64];
    int nidx = 0;
    nidx = nl_add_idx(idxs, nidx, 64, 1); /* always include loopback */

    int nfd = (int)sc3(__NR_socket, K_AF_NETLINK, 3 /* SOCK_RAW */ | 02000000 /* SOCK_CLOEXEC */, 0);
    if (nfd >= 0) {
        struct { struct k_nlmsghdr nh; uint8_t family, pad[3]; } req;
        memset(&req, 0, sizeof(req));
        req.nh.nlmsg_len = sizeof(req);
        req.nh.nlmsg_type = K_RTM_GETADDR;
        req.nh.nlmsg_flags = K_NLM_F_REQUEST | 0x300U;
        req.nh.nlmsg_seq = 1;
        struct k_sockaddr_nl dst = { K_AF_NETLINK, 0, 0, 0 };
        if (sc6(__NR_sendto, nfd, (long)&req, (long)sizeof(req), 0, (long)&dst, (long)sizeof(dst)) > 0) {
            uint8_t rbuf[4096];
            for (int iter = 0; iter < 32; iter++) {
                long nr = sc6(__NR_recvfrom, nfd, (long)rbuf, (long)sizeof(rbuf), 0, 0, 0);
                if (nr <= 0) break;
                size_t off = 0;
                int done = 0;
                while (off + sizeof(struct k_nlmsghdr) <= (size_t)nr) {
                    struct k_nlmsghdr h;
                    memcpy(&h, rbuf + off, sizeof(h));
                    if (h.nlmsg_len < sizeof(h) || h.nlmsg_len > (size_t)nr - off) break;
                    if (h.nlmsg_type == K_RTM_NEWADDR && h.nlmsg_len >= sizeof(h) + 8) {
                        int32_t ifi = 0;
                        memcpy(&ifi, rbuf + off + sizeof(h) + 4, 4); /* ifaddrmsg.ifa_index */
                        nidx = nl_add_idx(idxs, nidx, 64, ifi);
                    } else if (h.nlmsg_type == K_NLMSG_DONE || h.nlmsg_type == K_NLMSG_ERROR) {
                        done = 1;
                        break;
                    }
                    size_t step = (h.nlmsg_len + 3U) & ~3U;
                    if (step == 0 || step > (size_t)nr - off) break;
                    off += step;
                }
                if (done) break;
            }
        }
        sc1(__NR_close, nfd);
    }

    int sfd = (int)sc3(__NR_socket, 2 /* AF_INET */, 2 /* SOCK_DGRAM */ | 02000000 /* SOCK_CLOEXEC */, 0);
    size_t pos = 0;
    for (int i = 0; i < nidx; i++) {
        char ifname[16];
        uint32_t ifflags = (idxs[i] == 1) ? 0x49U : 0U;
        ifname[0] = '\0';
        if (sfd >= 0) {
            uint8_t ifr[40];
            memset(ifr, 0, sizeof(ifr));
            memcpy(ifr + 16, &idxs[i], 4);
            if (sc3(__NR_ioctl, sfd, K_SIOCGIFNAME, (long)ifr) == 0) {
                memcpy(ifname, ifr, 15);
                ifname[15] = '\0';
                if (sc3(__NR_ioctl, sfd, K_SIOCGIFFLAGS, (long)ifr) == 0) {
                    uint16_t fl16 = 0;
                    memcpy(&fl16, ifr + 16, 2);
                    ifflags = fl16;
                }
            }
        }
        if (ifname[0] == '\0') {
            if (idxs[i] != 1) continue;
            ifname[0] = 'l'; ifname[1] = 'o'; ifname[2] = '\0';
        }
        size_t nlen = c_strlen(ifname) + 1;
        size_t rta_len = sizeof(struct k_rtattr) + nlen;
        size_t rta_pad = (rta_len + 3U) & ~3U;
        size_t msg_len = sizeof(struct k_nlmsghdr) + sizeof(struct k_ifinfomsg) + rta_pad;
        if (pos + msg_len + sizeof(struct k_nlmsghdr) + 4 > cap) break;
        memset(out + pos, 0, msg_len);
        struct k_nlmsghdr nh = { (uint32_t)msg_len, K_RTM_NEWLINK, K_NLM_F_MULTI, seq, nl_pid };
        struct k_ifinfomsg ifi = { 0, 0, (uint16_t)((ifflags & 0x8U) ? K_ARPHRD_LOOPBACK : 1),
                                   idxs[i], ifflags, 0 };
        struct k_rtattr rta = { (uint16_t)rta_len, K_IFLA_IFNAME };
        memcpy(out + pos, &nh, sizeof(nh));
        memcpy(out + pos + sizeof(nh), &ifi, sizeof(ifi));
        memcpy(out + pos + sizeof(nh) + sizeof(ifi), &rta, sizeof(rta));
        memcpy(out + pos + sizeof(nh) + sizeof(ifi) + sizeof(rta), ifname, nlen);
        pos += msg_len;
    }
    if (sfd >= 0) sc1(__NR_close, sfd);

    size_t done_len = sizeof(struct k_nlmsghdr) + 4;
    if (pos + done_len <= cap) {
        struct k_nlmsghdr nh2 = { (uint32_t)done_len, K_NLMSG_DONE, K_NLM_F_MULTI, seq, nl_pid };
        int32_t z = 0;
        memcpy(out + pos, &nh2, sizeof(nh2));
        memcpy(out + pos + sizeof(nh2), &z, 4);
        pos += done_len;
    }
    return pos;
}

static long __attribute__((noinline)) try_recvmsg_nl(long fd, struct k_msghdr *msg, long flags, char *pbuf) {
    if (__atomic_load_n(&g_nl_pending_cnt, __ATOMIC_ACQUIRE) <= 0) return -1;
    uint32_t seq = 0, nl_pid = 0;
    uint32_t pid = (uint32_t)sc0(__NR_getpid);
    int peek = ((int)flags & K_MSG_PEEK) != 0;
    if (!nl_pending_take(pid, (int)fd, peek, &seq, &nl_pid)) return -1;
    struct k_sockaddr_nl local;
    uint32_t llen = sizeof(local);
    memset(&local, 0, sizeof(local));
    if (sc3(__NR_getsockname, fd, (long)&local, (long)&llen) != 0 ||
        llen < 12 || local.nl_family != K_AF_NETLINK) {
        if (peek) (void)nl_pending_take(pid, (int)fd, 0, &seq, &nl_pid);
        return -1;
    }
    const uint8_t *src = (const uint8_t *)pbuf;
    size_t total = nl_build_links((uint8_t *)pbuf, PATH_MAX_LEN, seq, nl_pid);
    size_t rem = total, copied = 0;
    if (msg && msg->msg_iov && msg->msg_iovlen > 0) {
        const struct k_iovec *iov = (const struct k_iovec *)msg->msg_iov;
        for (uint64_t i = 0; i < msg->msg_iovlen && rem > 0; i++) {
            size_t n = iov[i].iov_len < rem ? iov[i].iov_len : rem;
            if (n > 0 && iov[i].iov_base) memcpy(iov[i].iov_base, src + copied, n);
            copied += n;
            rem -= n;
        }
    }
    if (msg) {
        if (msg->msg_name && msg->msg_namelen >= 12) {
            struct k_sockaddr_nl from;
            memset(&from, 0, sizeof(from));
            from.nl_family = K_AF_NETLINK;
            memcpy(msg->msg_name, &from, sizeof(from));
            msg->msg_namelen = sizeof(from);
        }
        msg->msg_controllen = 0;
        msg->msg_flags = rem > 0 ? K_MSG_TRUNC : 0;
    }
    return (((uint32_t)flags & K_MSG_TRUNC) != 0) ? (long)total : (long)copied;
}

/* --- Guest SIGSYS forwarding and nested seccomp BPF --- */

struct guest_bpf {
    struct guest_bpf *prev;
    size_t map_sz;
    uint16_t len;
    uint16_t _pad[3];
    struct sock_filter insns[];
};

static struct k_sigaction g_guest_sigsys;
static volatile int g_sigsys_lock;
/* shortcut: process-wide filter list (no TLS in freestanding lkernel); single-threaded sandbox init
   and TSYNC are exact, while per-thread non-TSYNC filters also apply to dry-runs of lkernel-trapped
   syscalls in sibling threads until per-tid tracking is added. */
static struct guest_bpf *g_guest_bpf;
static volatile int g_bpf_lock;

static inline uintptr_t uc_get_pc(const ucontext_t *uc) {
#if defined(__x86_64__)
    return (uintptr_t)uc->uc_mcontext.gregs[REG_RIP];
#elif defined(__aarch64__)
    return (uintptr_t)uc->uc_mcontext.pc;
#endif
}

static inline void uc_set_ret(ucontext_t *uc, long ret) {
#if defined(__x86_64__)
    uc->uc_mcontext.gregs[REG_RAX] = ret;
#elif defined(__aarch64__)
    uc->uc_mcontext.regs[0] = (uint64_t)ret;
#endif
}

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

/* --- SIGSYS syscall dispatcher --- */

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
    char cbuf[4096];
    long err = 0;
    for (;;) {
        long nr = sc3(__NR_read, in_fd, (long)cbuf, sizeof(cbuf));
        if (nr == 0) break;
        if (nr < 0) {
            if (nr == -EINTR) continue;
            err = nr;
            break;
        }
        long off = 0;
        while (off < nr) {
            long nw = sc3(__NR_write, out_fd, (long)(cbuf + off), nr - off);
            if (nw < 0) {
                if (nw == -EINTR) continue;
                err = nw;
                break;
            }
            off += nw;
        }
        if (err < 0) break;
    }
    sc1(__NR_close, in_fd);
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
    if (r > 0 && c_strncmp(vpath, "/proc/", 6) == 0) {
        /* Reuse host/vpath scratch buffers to stay well inside Go's 32 KiB gsignal stack */
        size_t n = (size_t)r < PATH_MAX_LEN - 1 ? (size_t)r : PATH_MAX_LEN - 1;
        memcpy(host, buf, n);
        host[n] = '\0';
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
            /* Android 11+ SELinux denies anonymous netlink_route bind (Bionic skips bind and relies on sendto auto-bind) */
            if (sa.nl_pid == 0 && sa.nl_groups == 0) {
                __atomic_store_n(&g_nl_bind_denied, 1, __ATOMIC_RELEASE);
                return 0;
            }
        }
        return r;
    }
    if (addr && addrlen > (long)sizeof(sa_family_t) && addr->sa_family == AF_UNIX) {
        const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
        size_t path_cap = (size_t)addrlen - offsetof(struct sockaddr_un, sun_path);
        if (path_cap > 0 && un->sun_path[0] == '/') {
            char gpath[sizeof(un->sun_path) + 1];
            size_t n = path_cap < sizeof(un->sun_path) ? path_cap : sizeof(un->sun_path);
            memcpy(gpath, un->sun_path, n);
            gpath[n] = '\0';

            int rc = resolve_guest_path_slot(AT_FDCWD, gpath, 0, hpath, PATH_MAX_LEN, NULL, 0, sc);
            if (rc < 0) return rc;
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
                    const char *pfx = "/proc/self/fd/";
                    size_t pos = c_strlen(pfx);
                    memcpy(nun.sun_path, pfx, pos);
                    int tmp = dfd;
                    char rev[16];
                    int ri = 0;
                    if (tmp == 0) rev[ri++] = '0';
                    while (tmp > 0 && ri < 15) { rev[ri++] = (char)('0' + (tmp % 10)); tmp /= 10; }
                    while (ri--) nun.sun_path[pos++] = rev[ri];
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
    if (nr == __NR_connect) release_slot_now(slot_idx);
    return sc3(nr, fd, (long)addr, addrlen);
}

/* Translate SCM_CREDENTIALS uid/gid under fake-root so GDBus EXTERNAL auth avoids EPERM. */
static long __attribute__((noinline)) handle_sendmsg(long fd, const struct k_msghdr *msg, long flags) {
    if (!g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred) ||
        msg->msg_controllen > 1024) {
        return sc3(__NR_sendmsg, fd, (long)msg, flags);
    }
    size_t clen = (size_t)msg->msg_controllen;
    const uint8_t *src = (const uint8_t *)msg->msg_control;
    int need = 0;
    size_t off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, src + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            need = 1;
            break;
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    if (!need) return sc3(__NR_sendmsg, fd, (long)msg, flags);

    uint8_t cbuf[1024] __attribute__((aligned(8)));
    memcpy(cbuf, src, clen);
    off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, cbuf + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            struct k_ucred cr;
            memcpy(&cr, cbuf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_euid || cr.uid == g_ruid) cr.uid = g_real_uid;
            if (cr.gid == g_egid || cr.gid == g_rgid) cr.gid = g_real_gid;
            memcpy(cbuf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    struct k_msghdr nm = *msg;
    nm.msg_control = cbuf;
    return sc3(__NR_sendmsg, fd, (long)&nm, flags);
}

static long __attribute__((noinline)) handle_recvmsg(long fd, struct k_msghdr *msg, long flags,
                                                     char *pbuf, int *slot_idx) {
    long nl_ret = try_recvmsg_nl(fd, msg, flags, pbuf);
    if (nl_ret >= 0) return nl_ret;
    release_slot_now(slot_idx);
    long ret = sc3(__NR_recvmsg, fd, (long)msg, flags);
    if (ret < 0 || !g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
        return ret;
    }
    size_t clen = (size_t)msg->msg_controllen;
    uint8_t *buf = (uint8_t *)msg->msg_control;
    size_t off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, buf + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            struct k_ucred cr;
            memcpy(&cr, buf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_real_uid) cr.uid = 0;
            if (cr.gid == g_real_gid) cr.gid = 0;
            memcpy(buf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    return ret;
}

static void __attribute__((noreturn)) enter_guest(uintptr_t entry, uintptr_t sp);

struct exec_on_host_args {
    int dfd;
    int flags;
    const char *epath;
    char *const *eargv;
    char *const *eenvp;
    int committed;
    uint64_t saved_mask;
    uintptr_t entry;
    uintptr_t sp;
};

static int __attribute__((noinline)) exec_on_host_thunk(void *p) {
    struct exec_on_host_args *a = (struct exec_on_host_args *)p;
    return exec_guest_image(a->dfd, a->epath, a->eargv, a->eenvp, a->flags, 1, &a->committed, &a->entry, &a->sp);
}

static int __attribute__((noinline)) call_with_stack(uintptr_t new_sp, int (*fn)(void *), void *arg) {
    new_sp &= ~15UL;
    int ret;
#if defined(__x86_64__)
    __asm__ volatile(
        "mov %%rsp, %%rbx\n"
        "mov %1, %%rsp\n"
        "mov %3, %%rdi\n"
        "call *%2\n"
        "mov %%rbx, %%rsp\n"
        : "=a"(ret)
        : "r"(new_sp), "r"(fn), "r"(arg)
        : "rbx", "rcx", "rdx", "rsi", "rdi", "r8", "r9", "r10", "r11", "memory", "cc"
    );
#elif defined(__aarch64__)
    register uintptr_t r_sp __asm__("x9") = new_sp;
    register void *r_fn __asm__("x10") = (void *)fn;
    register void *r_arg __asm__("x0") = arg;
    __asm__ volatile(
        "mov x19, sp\n"
        "mov sp, %1\n"
        "blr %2\n"
        "mov sp, x19\n"
        : "+r"(r_arg), "+r"(r_sp), "+r"(r_fn)
        :
        : "x1", "x2", "x3", "x4", "x5", "x6", "x7", "x8",
          "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x19", "x30",
          "memory", "cc"
    );
    ret = (int)(long)r_arg;
#endif
    return ret;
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

struct proc_buf { int fd; char b[512]; int n; };

static void pb_flush(struct proc_buf *p) {
    if (p->n > 0) {
        (void)sc3(__NR_write, p->fd, (long)p->b, p->n);
        p->n = 0;
    }
}

static void pb_str(struct proc_buf *p, const char *s) {
    while (*s) {
        if (p->n == (int)sizeof(p->b)) pb_flush(p);
        p->b[p->n++] = *s++;
    }
}

static void pb_u64(struct proc_buf *p, unsigned long long v) {
    char d[24];
    int i = 0;
    do { d[i++] = (char)('0' + (v % 10)); v /= 10; } while (v);
    while (i > 0) {
        if (p->n == (int)sizeof(p->b)) pb_flush(p);
        p->b[p->n++] = d[--i];
    }
}

static int proc_cpu_count(void) {
    int fd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/sys/devices/system/cpu/present", O_RDONLY | O_CLOEXEC, 0);
    if (fd >= 0) {
        char b[64];
        long n = sc3(__NR_read, fd, (long)b, sizeof(b) - 1);
        (void)sc1(__NR_close, fd);
        if (n > 0) {
            int total = 0;
            long i = 0;
            while (i < n) {
                while (i < n && (b[i] == ' ' || b[i] == ',' || b[i] == '\n')) i++;
                if (i >= n || b[i] < '0' || b[i] > '9') break;
                int a = 0;
                while (i < n && b[i] >= '0' && b[i] <= '9') { a = a * 10 + (b[i++] - '0'); if (a > 1024) a = 1024; }
                int z = a;
                if (i < n && b[i] == '-') {
                    i++; z = 0;
                    while (i < n && b[i] >= '0' && b[i] <= '9') { z = z * 10 + (b[i++] - '0'); if (z > 1024) z = 1024; }
                }
                if (z >= a) total += (z - a + 1);
            }
            if (total >= 1) return total > 256 ? 256 : total;
        }
    }
    unsigned long mask[8];
    memset(mask, 0, sizeof(mask));
    long r = sc3(__NR_sched_getaffinity, 0, sizeof(mask), (long)mask);
    if (r > 0) {
        int total = 0;
        for (long i = 0; i < r && i < (long)sizeof(mask); i++) {
            unsigned char v = ((unsigned char *)mask)[i];
            while (v) { total += v & 1; v >>= 1; }
        }
        if (total >= 1) return total > 256 ? 256 : total;
    }
    return 1;
}

static struct k_timespec proc_boottime(void) {
    struct k_timespec ts = { 1, 0 };
    if (sc2(__NR_clock_gettime, CLOCK_BOOTTIME, (long)&ts) < 0) {
        (void)sc2(__NR_clock_gettime, CLOCK_MONOTONIC, (long)&ts);
    }
    if (ts.tv_sec < 0) ts.tv_sec = 0;
    if (ts.tv_nsec < 0 || ts.tv_nsec >= 1000000000L) ts.tv_nsec = 0;
    return ts;
}

static int synth_proc_kind(const char *hpath) {
    if (c_strncmp(hpath, "/proc/", 6) != 0) return 0;
    const char *p = hpath + 6;
    if (c_strcmp(p, "stat") == 0) return 1;
    if (c_strcmp(p, "uptime") == 0) return 2;
    if (c_strcmp(p, "loadavg") == 0) return 3;
    if (c_strcmp(p, "vmstat") == 0) return 4;
    if (c_strcmp(p, "net/dev") == 0) return 5;
    if (c_strcmp(p, "version") == 0) return 6;
    if (c_strcmp(p, "bus/pci/devices") == 0) return 7;
    if (c_strcmp(p, "diskstats") == 0) return 8;
    return 0;
}

/* shortcut: triggered only on -EACCES (e.g. Android SELinux untrusted_app); fills /proc/stat idle ticks
   from CLOCK_BOOTTIME (USER_HZ=100) since real system-wide CPU jiffies are unavailable without root. */
static long __attribute__((noinline)) synth_proc_fd(const char *hpath, long flags) {
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return -EACCES;
    if (kind >= 7) {
        return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
    }

    int fd = (int)sc2(__NR_memfd_create, (long)"oronix-proc", (flags & O_CLOEXEC) ? K_MFD_CLOEXEC : 0);
    if (fd < 0) return -EACCES;
    struct proc_buf pb;
    pb.fd = fd;
    pb.n = 0;
    if (kind == 1) {
        struct k_timespec bt = proc_boottime(), rt = { 0, 0 };
        (void)sc2(__NR_clock_gettime, CLOCK_REALTIME, (long)&rt);
        unsigned long long btime = (rt.tv_sec > bt.tv_sec) ? (unsigned long long)(rt.tv_sec - bt.tv_sec) : 0ULL;
        unsigned long long idle = (unsigned long long)bt.tv_sec * 100ULL + (unsigned long long)(bt.tv_nsec / 10000000L);
        if (idle < 100ULL) idle = 100ULL;
        int ncpu = proc_cpu_count();
        pb_str(&pb, "cpu  0 0 0 "); pb_u64(&pb, idle * (unsigned long long)ncpu); pb_str(&pb, " 0 0 0 0 0 0\n");
        for (int i = 0; i < ncpu; i++) {
            pb_str(&pb, "cpu"); pb_u64(&pb, (unsigned long long)i);
            pb_str(&pb, " 0 0 0 "); pb_u64(&pb, idle); pb_str(&pb, " 0 0 0 0 0 0\n");
        }
        pb_str(&pb, "intr 0\nctxt 0\nbtime "); pb_u64(&pb, btime);
        pb_str(&pb, "\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n");
    } else if (kind == 2) {
        struct k_timespec bt = proc_boottime();
        unsigned long long sec = (unsigned long long)bt.tv_sec;
        unsigned long long cs = (unsigned long long)(bt.tv_nsec / 10000000L);
        unsigned long long tot = (sec * 100ULL + cs) * (unsigned long long)proc_cpu_count();
        pb_u64(&pb, sec); pb_str(&pb, cs < 10 ? ".0" : "."); pb_u64(&pb, cs);
        pb_str(&pb, " ");
        pb_u64(&pb, tot / 100ULL); pb_str(&pb, (tot % 100ULL) < 10 ? ".0" : "."); pb_u64(&pb, tot % 100ULL);
        pb_str(&pb, "\n");
    } else if (kind == 3) {
        pb_str(&pb, "0.00 0.00 0.00 1/1 1\n");
    } else if (kind == 4) {
        pb_str(&pb, "nr_free_pages 0\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\n");
    } else if (kind == 5) {
        pb_str(&pb, "Inter-|   Receive                                                |  Transmit\n"
                    " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n");
    } else if (kind == 6) {
        struct new_utsname u;
        memset(&u, 0, sizeof(u));
        if (sc1(__NR_uname, (long)&u) == 0 && u.sysname[0] && u.release[0]) {
            u.sysname[sizeof(u.sysname) - 1] = '\0';
            u.release[sizeof(u.release) - 1] = '\0';
            u.version[sizeof(u.version) - 1] = '\0';
            pb_str(&pb, u.sysname); pb_str(&pb, " version "); pb_str(&pb, u.release);
            pb_str(&pb, " (oronix@android) "); pb_str(&pb, u.version[0] ? u.version : "#1 SMP");
            pb_str(&pb, "\n");
        } else {
            pb_str(&pb, "Linux version 6.6.0 (oronix@android) #1 SMP\n");
        }
    }
    pb_flush(&pb);
    (void)sc3(__NR_lseek, fd, 0, 0);
    return fd;
}

static long open_empty_sys_dir(long flags) {
    int rfd = (int)sc4(__NR_openat, AT_FDCWD, (long)g_rootfs, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (rfd < 0) return -EACCES;
    long dflags = (flags & (O_CLOEXEC | O_NONBLOCK)) | O_RDONLY | O_DIRECTORY;
    long fd = sc4(__NR_openat, rfd, (long)"sys", dflags, 0);
    if (fd == -ENOENT) {
        (void)sc3(__NR_mkdirat, rfd, (long)"sys", 0755);
        fd = sc4(__NR_openat, rfd, (long)"sys", dflags, 0);
    }
    (void)sc1(__NR_close, rfd);
    return fd >= 0 ? fd : -EACCES;
}

static int synth_pci_dir_kind(const char *hpath) {
    if (c_strcmp(hpath, "/sys/bus/pci") == 0) return 1;
    if (c_strcmp(hpath, "/sys/bus/pci/devices") == 0) return 2;
    if (c_strcmp(hpath, "/proc/bus/pci") == 0) return 3;
    return 0;
}

static long __attribute__((noinline)) host_stat_fallback(const char *hpath, long ret, void *buf) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT))) {
        if (!buf) return -EFAULT;
        struct stat *st = (struct stat *)buf;
        memset(st, 0, sizeof(*st));
        st->st_ino = 0xF0000100UL + (unsigned long)pdir;
        st->st_nlink = 2;
        st->st_mode = S_IFDIR | 0555;
        st->st_blksize = 4096;
        return 0;
    }
    if (ret == -EACCES && c_strncmp(hpath, "/sys/", 5) == 0) return -ENOENT;
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return ret;
    if (ret != -EACCES && !(kind == 7 && ret == -ENOENT)) return ret;
    if (!buf) return -EFAULT;
    struct stat *st = (struct stat *)buf;
    memset(st, 0, sizeof(*st));
    st->st_ino = 0xF0000000UL + (unsigned long)kind;
    st->st_nlink = 1;
    st->st_mode = S_IFREG | 0444;
    st->st_blksize = 1024;
    return 0;
}

static long __attribute__((noinline)) host_statx_fallback(const char *hpath, long ret, void *buf) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT))) {
        if (!buf) return -EFAULT;
        struct statx *stx = (struct statx *)buf;
        memset(stx, 0, sizeof(*stx));
        stx->stx_mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
                        STATX_INO | STATX_SIZE | STATX_BLOCKS;
        stx->stx_blksize = 4096;
        stx->stx_nlink = 2;
        stx->stx_mode = S_IFDIR | 0555;
        stx->stx_ino = 0xF0000100ULL + (unsigned long long)pdir;
        return 0;
    }
    if (ret == -EACCES && c_strncmp(hpath, "/sys/", 5) == 0) return -ENOENT;
    int kind = synth_proc_kind(hpath);
    if (kind == 0) return ret;
    if (ret != -EACCES && !(kind == 7 && ret == -ENOENT)) return ret;
    if (!buf) return -EFAULT;
    struct statx *stx = (struct statx *)buf;
    memset(stx, 0, sizeof(*stx));
    stx->stx_mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
                    STATX_INO | STATX_SIZE | STATX_BLOCKS;
    stx->stx_blksize = 1024;
    stx->stx_nlink = 1;
    stx->stx_mode = S_IFREG | 0444;
    stx->stx_ino = 0xF0000000ULL + (unsigned long long)kind;
    return 0;
}

static inline long host_access_fallback(const char *hpath, long mode, long ret) {
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (ret == -EACCES || (pdir == 3 && ret == -ENOENT)) &&
        (mode & ~((long)(R_OK | X_OK))) == 0) {
        return 0;
    }
    int kind = synth_proc_kind(hpath);
    if (kind > 0 && (ret == -EACCES || (kind == 7 && ret == -ENOENT)) &&
        (mode & ~((long)R_OK)) == 0) {
        return 0;
    }
    return ret;
}

static long __attribute__((noinline)) host_open_with_proc_fallback(const char *hpath, long flags, long mode) {
    long r = sc4(__NR_openat, AT_FDCWD, (long)hpath, flags, mode);
    if ((flags & O_ACCMODE) != O_RDONLY) return r;
    int pdir = synth_pci_dir_kind(hpath);
    if (pdir > 0 && (r == -EACCES || (pdir == 3 && r == -ENOENT))) {
        return open_empty_sys_dir(flags);
    }
    if (r == -ENOENT && !(flags & O_DIRECTORY) && synth_proc_kind(hpath) == 7) {
        return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
    }
    if (r == -EACCES) {
        if (flags & O_DIRECTORY) {
            /* Android SELinux denies listing /sys dirs (e.g. btop scanning /sys/devices); return empty rootfs/sys. */
            if (c_strcmp(hpath, "/sys") == 0 || c_strncmp(hpath, "/sys/", 5) == 0) {
                return open_empty_sys_dir(flags);
            }
            return r;
        }
        /* Android SELinux denies /proc/self/ns (Nix saveMountNamespace), /proc/version (LibreOffice),
           /proc/bus/pci[/devices] (libpci), /proc/diskstats, and /proc/{stat,uptime,loadavg,vmstat,net/dev} (htop/btop). */
        if (c_strncmp(hpath, "/proc/self/ns/", 14) == 0 ||
            c_strncmp(hpath, "/proc/thread-self/ns/", 21) == 0) {
            return sc4(__NR_openat, AT_FDCWD, (long)"/dev/null", (flags & O_CLOEXEC) | O_RDONLY, 0);
        }
        return synth_proc_fd(hpath, flags);
    }
    return r;
}

static long vcred_setres(int priv, uint32_t *r, uint32_t *e, uint32_t *s, uint32_t *fs,
                         uint32_t nr, uint32_t ne, uint32_t ns) {
    const uint32_t NO = (uint32_t)-1;
    if (!priv) {
        if (nr != NO && nr != *r && nr != *e && nr != *s) return -EPERM;
        if (ne != NO && ne != *r && ne != *e && ne != *s) return -EPERM;
        if (ns != NO && ns != *r && ns != *e && ns != *s) return -EPERM;
    }
    if (nr != NO) *r = nr;
    if (ne != NO) *e = ne;
    if (ns != NO) *s = ns;
    *fs = *e;
    return 0;
}

static void copy_pages(void *dst, const void *src, size_t n) {
    uint64_t *d = (uint64_t *)dst;
    const uint64_t *s = (const uint64_t *)src;
    size_t words = n >> 3;
    for (size_t i = 0; i < words; i++) d[i] = s[i];
}

struct mp_vma {
    uintptr_t lo;
    uintptr_t hi;
    uintptr_t copy_end;
    int prot;
    int need_probe;
};

static int parse_maps_line_execmod(const char *line, int line_trunc, uintptr_t start, uintptr_t end,
                                   uintptr_t *covered, int *all_readable, int *has_file_vma,
                                   struct mp_vma *vmas, int *nvmas, int max_vmas, int *past_end) {
    const char *p = line;
    uintptr_t lo = parse_hex(p, &p);
    if (*p != '-') return 0;
    uintptr_t hi = parse_hex(p + 1, &p);
    if (hi <= lo || *p != ' ') return 0;
    if (hi <= start) return 1;
    if (lo >= end) { *past_end = 1; return 1; }
    if (lo > *covered) return 0; /* unmapped gap inside [start, end) */

    p++; /* skip space before perms */
    if (!p[0] || !p[1] || !p[2] || !p[3]) return 0;
    int vprot = 0;
    if (p[0] == 'r') vprot |= PROT_READ;
    if (p[1] == 'w') vprot |= PROT_WRITE;
    if (p[2] == 'x') vprot |= PROT_EXEC;
    if (p[3] != 'p') return 0; /* NEVER rewrite MAP_SHARED ('s') mappings */
    p += 4;

    /* Parse file offset (hex), then skip dev column */
    while (*p == ' ' || *p == '\t') p++;
    uint64_t file_off = (uint64_t)parse_hex(p, &p);
    while (*p == ' ' || *p == '\t') p++;
    while (*p && *p != ' ' && *p != '\t') p++;

    /* Parse inode column */
    while (*p == ' ' || *p == '\t') p++;
    uint64_t inode = 0;
    while (*p >= '0' && *p <= '9') {
        inode = inode * 10ULL + (uint64_t)(*p - '0');
        p++;
    }

    /* Optional pathname column */
    while (*p == ' ' || *p == '\t') p++;
    if (c_strcmp(p, "[heap]") == 0 ||
        c_strcmp(p, "[stack]") == 0 ||
        c_strncmp(p, "[stack:", 7) == 0 ||
        c_strcmp(p, "[uprobes]") == 0 ||
        c_strncmp(p, "anon_inode:", 11) == 0 ||
        (p[0] == '[' && p[1] == 'v')) {
        return 0;
    }

    uintptr_t clo = (lo > start) ? lo : start;
    uintptr_t chi = (hi < end) ? hi : end;
    if (*nvmas >= max_vmas) return 0;

    uintptr_t copy_end = chi;
    int need_probe = 0;
    if (inode != 0) {
        if (p[0] == '/') *has_file_vma = 1;
        if (!line_trunc && p[0] == '/' && !ends_with(p, " (deleted)")) {
            struct stat st;
            if (sc4(__NR_newfstatat, AT_FDCWD, (long)p, (long)&st, 0) == 0 &&
                S_ISREG(st.st_mode) && st.st_ino == inode) {
                uint64_t mask = (uint64_t)(g_page_size - 1UL);
                uint64_t valid_off = 0;
                if (st.st_size > 0) {
                    uint64_t sz = (uint64_t)st.st_size;
                    valid_off = (sz > ~(uint64_t)0 - mask) ? ~(uint64_t)0 : ((sz + mask) & ~mask);
                }
                uint64_t delta = (uint64_t)(clo - lo);
                if (file_off > ~(uint64_t)0 - delta) {
                    copy_end = clo;
                } else {
                    uint64_t voff = file_off + delta;
                    if (voff >= valid_off) {
                        copy_end = clo;
                    } else if (valid_off - voff < (uint64_t)(chi - clo)) {
                        copy_end = clo + (uintptr_t)(valid_off - voff);
                    }
                }
            } else {
                need_probe = 1;
            }
        } else {
            need_probe = 1;
        }
    }

    if ((vprot & PROT_READ) == 0) *all_readable = 0;
    vmas[*nvmas].lo = clo;
    vmas[*nvmas].hi = chi;
    vmas[*nvmas].copy_end = copy_end;
    vmas[*nvmas].prot = vprot;
    vmas[*nvmas].need_probe = need_probe;
    (*nvmas)++;

    if (chi > *covered) *covered = chi;
    if (*covered == end) *past_end = 1;
    return 1;
}

static int probe_page_readable(int pfd[2], uintptr_t va) {
    for (;;) {
        long w = sc3(__NR_write, pfd[1], (long)va, 1);
        if (w == 1) return 1;
        if (w == -EINTR) continue;
        if (w == -EAGAIN) {
            char drain[64];
            (void)sc3(__NR_read, pfd[0], (long)drain, sizeof(drain));
            continue;
        }
        return 0; /* -EFAULT on past-EOF page (zero SIGBUS) */
    }
}

static int probe_vma_copy_end(int pfd[2], uintptr_t lo, uintptr_t hi, uintptr_t *out_end) {
    if (lo >= hi) { *out_end = lo; return 1; }
    if (pfd[0] < 0) {
        if (sc2(__NR_pipe2, (long)pfd, O_NONBLOCK | O_CLOEXEC) < 0) return 0;
    }
    if (probe_page_readable(pfd, hi - g_page_size)) {
        *out_end = hi;
        return 1;
    }
    size_t pages = (hi - lo) / g_page_size;
    size_t l = 0, r = pages - 1;
    while (l < r) {
        size_t m = l + (r - l) / 2;
        if (probe_page_readable(pfd, lo + m * g_page_size)) l = m + 1;
        else r = m;
    }
    *out_end = lo + l * g_page_size;
    return 1;
}

static void restore_execmod_prots(const struct mp_vma *vmas, int limit) {
    for (int j = 0; j < limit; j++) {
        if ((vmas[j].prot & PROT_READ) == 0) {
            (void)sc3(__NR_mprotect, (long)vmas[j].lo, (long)(vmas[j].hi - vmas[j].lo),
                      vmas[j].prot);
        }
    }
}

/* Android untrusted_app SELinux silently denies file { execmod } (-EACCES) when CoW-dirtied
 * MAP_PRIVATE file mappings (e.g. Wine PE .text after base relocation or tail zeroing) are
 * promoted to PROT_EXEC. Promote private file-backed ranges atomically via spinlock + mremap. */
static long __attribute__((noinline)) handle_mprotect_exec(uintptr_t addr, size_t len, long prot,
                                                           char *rbuf, char *vbuf,
                                                           struct scratch_slot *sc) {
    uintptr_t mask = g_page_size - 1UL;
#if LKERNEL_ENABLE_TEST_HOOKS
    if (__builtin_expect(!g_test_force_execmod, 1)) {
        long r = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r != -EACCES || len == 0 || (prot & PROT_EXEC) == 0) return r;
    } else {
        if (len == 0 || (prot & PROT_EXEC) == 0 || (addr & mask) != 0) {
            return sc3(__NR_mprotect, (long)addr, (long)len, prot);
        }
    }
#else
    {
        long r = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r != -EACCES || len == 0 || (prot & PROT_EXEC) == 0) return r;
    }
#endif

    /* Reject PROT_GROWSDOWN / PROT_GROWSUP, unaligned addr, overflow, oversized cap, or host ranges */
    if ((prot & (0x01000000L | 0x02000000L)) != 0) return -EACCES;
    if ((addr & mask) != 0) return -EACCES;
    if (len > (~(size_t)0 - mask)) return -EACCES;
    size_t plen = (len + mask) & ~mask;
    if (plen == 0 || plen > (256UL * 1024UL * 1024UL)) return -EACCES;
    if (addr > ~(uintptr_t)0 - plen) return -EACCES;
    uintptr_t start = addr;
    uintptr_t end = start + plen;

    if (overlaps_host_protected(start, end, 1)) return -EACCES;

    uint32_t mpid = (uint32_t)sc0(__NR_getpid);
    uint32_t mtid = (uint32_t)sc0(__NR_gettid);
    uint64_t mself = ((uint64_t)mpid << 32) | (mtid ? mtid : 1U);
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_mprotect_lock, __ATOMIC_ACQUIRE);
        if (cur == 0 || (uint32_t)(cur >> 32) != mpid) {
            if (__atomic_compare_exchange_n(&g_mprotect_lock, &cur, mself, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) break;
        }
        cpu_relax();
    }

    long ret = -EACCES;
    int pfd[2] = { -1, -1 };

#if LKERNEL_ENABLE_TEST_HOOKS
    if (!g_test_force_execmod)
#endif
    {
        /* A sibling thread may have already promoted [start, end) to anonymous memory while we waited. */
        long r2 = sc3(__NR_mprotect, (long)addr, (long)len, prot);
        if (r2 != -EACCES) {
            ret = r2;
            goto unlock;
        }
    }

    int mfd = (int)sc4(__NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (mfd < 0) goto unlock;

    uintptr_t vbase = ((uintptr_t)vbuf + 7UL) & ~7UL;
    struct mp_vma *vmas = (struct mp_vma *)vbase;
    int max_vmas = (int)((PATH_MAX_LEN - (vbase - (uintptr_t)vbuf)) / sizeof(struct mp_vma));
    int nvmas = 0;

    char fallback_line[512];
    char *line = sc ? sc->vpath : fallback_line;
    size_t line_cap = sc ? PATH_MAX_LEN : sizeof(fallback_line);
    size_t lpos = 0;
    int trunc = 0;
    int ok = 1, past_end = 0;
    int all_readable = 1, has_file_vma = 0;
    uintptr_t covered = start;

    for (;;) {
        long n = sc3(__NR_read, mfd, (long)rbuf, PATH_MAX_LEN);
        if (n < 0) {
            if (n == -EINTR) continue;
            ok = 0;
            break;
        }
        if (n == 0) break;
        for (long i = 0; i < n; i++) {
            char c = rbuf[i];
            if (c == '\n') {
                line[lpos] = '\0';
                if (!parse_maps_line_execmod(line, trunc, start, end, &covered, &all_readable,
                                             &has_file_vma, vmas, &nvmas, max_vmas, &past_end)) {
                    ok = 0;
                    break;
                }
                lpos = 0;
                trunc = 0;
                if (past_end) break;
            } else if (!trunc) {
                if (lpos + 1 < line_cap) line[lpos++] = c;
                else trunc = 1;
            }
        }
        if (!ok || past_end) break;
    }
    if (ok && !past_end && lpos > 0) {
        line[lpos] = '\0';
        if (!parse_maps_line_execmod(line, trunc, start, end, &covered, &all_readable,
                                     &has_file_vma, vmas, &nvmas, max_vmas, &past_end)) {
            ok = 0;
        }
    }
    sc1(__NR_close, mfd);

    if (!ok || covered != end) goto unlock;
    if (!has_file_vma) {
#if LKERNEL_ENABLE_TEST_HOOKS
        ret = g_test_force_execmod ? sc3(__NR_mprotect, (long)addr, (long)len, prot) : -EACCES;
#else
        ret = -EACCES;
#endif
        goto unlock;
    }

    /* Surround tmp with two PROT_NONE guard pages so the kernel's vma_merge() cannot coalesce
     * tmp into an adjacent rw-p pthread stack or [heap] VMA. Otherwise selinux_file_mprotect()
     * evaluates vma_is_stack_for_current(vma) before splitting the VMA and rejects
     * mprotect(tmp, PROT_EXEC) with -EACCES (PROCESS__EXECSTACK) on worker threads. */
    size_t alloc_len = plen + 2UL * g_page_size;
    long tmp_raw = sc6(__NR_mmap, 0, (long)alloc_len, PROT_NONE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tmp_raw < 0 && tmp_raw > -4096) goto unlock;
    uintptr_t tmp = (uintptr_t)tmp_raw + g_page_size;
    long mrw = sc3(__NR_mprotect, (long)tmp, (long)plen, PROT_READ | PROT_WRITE);
    if (mrw < 0) {
        (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
        goto unlock;
    }

    int made_limit = 0;
    if (!all_readable) {
        for (int i = 0; i < nvmas; i++) {
            if ((vmas[i].prot & PROT_READ) == 0) {
                long mr = sc3(__NR_mprotect, (long)vmas[i].lo, (long)(vmas[i].hi - vmas[i].lo),
                              PROT_READ | (vmas[i].prot & PROT_WRITE));
                if (mr < 0) {
                    restore_execmod_prots(vmas, made_limit);
                    (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
                    goto unlock;
                }
            }
            made_limit = i + 1;
        }
    }

    for (int i = 0; i < nvmas; i++) {
        uintptr_t cend = vmas[i].copy_end;
        if (vmas[i].need_probe) {
            if (!probe_vma_copy_end(pfd, vmas[i].lo, vmas[i].hi, &cend)) {
                restore_execmod_prots(vmas, made_limit);
                (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
                goto unlock;
            }
        }
        if (cend > vmas[i].lo) {
            copy_pages((void *)(tmp + (vmas[i].lo - start)),
                       (const void *)vmas[i].lo, cend - vmas[i].lo);
        }
    }
    if (pfd[0] >= 0) {
        (void)sc1(__NR_close, pfd[0]);
        (void)sc1(__NR_close, pfd[1]);
        pfd[0] = pfd[1] = -1;
    }

    if (prot & PROT_READ) {
        /* Apply final prot to tmp BEFORE mremap so SELinux execmem failure aborts without touching [start, end). */
        flush_icache(tmp, tmp + plen);
        long mp = sc3(__NR_mprotect, (long)tmp, (long)plen, prot);
        if (mp < 0) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            ret = mp;
            goto unlock;
        }
        long mm = sc5(__NR_mremap, (long)tmp, (long)plen, (long)plen,
                      MREMAP_MAYMOVE | MREMAP_FIXED, (long)start);
        if (mm < 0 && mm > -4096) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            goto unlock;
        }
        /* Unmap ONLY the two guard pages; [tmp, tmp + plen) was atomically relocated to start. */
        (void)sc2(__NR_munmap, tmp_raw, (long)g_page_size);
        (void)sc2(__NR_munmap, (long)(tmp + plen), (long)g_page_size);
        flush_icache(start, end);
        ret = 0;
    } else {
        /* Execute-only (!(prot & PROT_READ)): move populated RW tmp onto start, flush icache while readable, then mprotect. */
        long mm = sc5(__NR_mremap, (long)tmp, (long)plen, (long)plen,
                      MREMAP_MAYMOVE | MREMAP_FIXED, (long)start);
        if (mm < 0 && mm > -4096) {
            restore_execmod_prots(vmas, made_limit);
            (void)sc2(__NR_munmap, tmp_raw, (long)alloc_len);
            goto unlock;
        }
        (void)sc2(__NR_munmap, tmp_raw, (long)g_page_size);
        (void)sc2(__NR_munmap, (long)(tmp + plen), (long)g_page_size);
        flush_icache(start, end);
        ret = sc3(__NR_mprotect, (long)start, (long)plen, prot);
    }

unlock:
    if (pfd[0] >= 0) {
        (void)sc1(__NR_close, pfd[0]);
        (void)sc1(__NR_close, pfd[1]);
    }
    __atomic_store_n(&g_mprotect_lock, 0ULL, __ATOMIC_RELEASE);
    return ret;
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
    (void)a6;
    long ret = -ENOSYS;

    /* Guard against infinite recursion if Android's own Zygote seccomp traps a host syscall */
    if (pc >= g_host_text_lo && pc < g_host_text_hi) {
        write_str(2, "lkernel: host syscall blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
#if defined(__x86_64__)
        g[REG_RAX] = -ENOSYS;
#elif defined(__aarch64__)
        uc->uc_mcontext.regs[0] = (uint64_t)-ENOSYS;
#endif
        return;
    }

    switch (nr) {
    /* --- Open / Create --- */
#ifdef __NR_open
    case __NR_open: {
        int follow = !((a2 & (O_NOFOLLOW | O_CREAT)) == (O_NOFOLLOW | O_CREAT) || (a2 & O_NOFOLLOW));
        int rflags = (follow ? RP_FOLLOW : 0) | ((a2 & O_CREAT) ? 0 : RP_EXIST);
#if LKERNEL_ENABLE_VINPUT
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, rflags, p1, PATH_MAX_LEN,
                                         g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (g_vinput_enabled && !(a2 & (O_PATH | O_DIRECTORY)) &&
                   vinput_try_open(p1, p2, a2, &ret)) {
            /* handled by virtual input */
        } else {
            ret = host_open_with_proc_fallback(p1, a2, a3);
            if ((a2 & O_CREAT) && ret >= 0) nix_cache_invalidate_path(p1);
        }
#else
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, rflags, p1, PATH_MAX_LEN, NULL, 0, sc);
        if (rc < 0) {
            ret = rc;
        } else {
            ret = host_open_with_proc_fallback(p1, a2, a3);
            if ((a2 & O_CREAT) && ret >= 0) nix_cache_invalidate_path(p1);
        }
#endif
        break;
    }
#endif
#ifdef __NR_creat
    case __NR_creat: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc4(__NR_openat, AT_FDCWD, (long)p1, O_CREAT | O_WRONLY | O_TRUNC, a2);
        if (ret >= 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_openat: {
        int follow = !(a3 & O_NOFOLLOW);
        int rflags = (follow ? RP_FOLLOW : 0) | ((a3 & O_CREAT) ? 0 : RP_EXIST);
#if LKERNEL_ENABLE_VINPUT
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN,
                                         g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
        if (rc < 0) {
            ret = rc;
        } else if (g_vinput_enabled && !(a3 & (O_PATH | O_DIRECTORY)) &&
                   vinput_try_open(p1, p2, a3, &ret)) {
            /* handled by virtual input */
        } else {
            ret = host_open_with_proc_fallback(p1, a3, a4);
            if ((a3 & O_CREAT) && ret >= 0) nix_cache_invalidate_path(p1);
        }
#else
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN, NULL, 0, sc);
        if (rc < 0) {
            ret = rc;
        } else {
            ret = host_open_with_proc_fallback(p1, a3, a4);
            if ((a3 & O_CREAT) && ret >= 0) nix_cache_invalidate_path(p1);
        }
#endif
        break;
    }

    /* --- Stat / Access (always forward via modern *at syscalls allowed by Android Zygote seccomp) --- */
#ifdef __NR_stat
    case __NR_stat: {
#if LKERNEL_ENABLE_VINPUT
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN,
                                         g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
#else
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
#endif
        ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a2, 0), (void *)a2);
        if (ret == 0) {
            patch_fake_stat((void *)a2);
#if LKERNEL_ENABLE_VINPUT
            if (g_vinput_enabled && a2 && S_ISREG(((struct stat *)a2)->st_mode)) {
                vinput_patch_vpath_stat(p2, (struct stat *)a2);
            }
#endif
        }
        break;
    }
#endif
#ifdef __NR_lstat
    case __NR_lstat: {
#if LKERNEL_ENABLE_VINPUT
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_EXIST, p1, PATH_MAX_LEN,
                                         g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
#else
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
#endif
        ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a2, AT_SYMLINK_NOFOLLOW), (void *)a2);
        if (ret == 0) {
            patch_fake_stat((void *)a2);
#if LKERNEL_ENABLE_VINPUT
            if (g_vinput_enabled && a2 && S_ISREG(((struct stat *)a2)->st_mode)) {
                vinput_patch_vpath_stat(p2, (struct stat *)a2);
            }
#endif
        }
        break;
    }
#endif
    case __NR_fstat:
        ret = sc2(__NR_fstat, a1, a2);
        if (ret == 0) {
            patch_fake_stat((void *)a2);
#if LKERNEL_ENABLE_VINPUT
            if (g_vinput_enabled && a2) {
                struct stat *fst = (struct stat *)a2;
                if (S_ISSOCK(fst->st_mode) || (S_ISREG(fst->st_mode) && fst->st_size == 0)) {
                    vinput_patch_fd_stat((int)a1, fst, p1, p2);
                }
            }
#endif
        }
        break;
    case __NR_newfstatat: {
        int by_fd = (a4 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0';
        if (by_fd) {
            ret = sc4(__NR_newfstatat, a1, a2, a3, a4);
        } else {
            int rflags = (!(a4 & AT_SYMLINK_NOFOLLOW) ? RP_FOLLOW : 0) | RP_EXIST;
#if LKERNEL_ENABLE_VINPUT
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN,
                                             g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
#else
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN, NULL, 0, sc);
#endif
            ret = rc < 0 ? rc : host_stat_fallback(p1, sc4(__NR_newfstatat, AT_FDCWD, (long)p1, a3, a4), (void *)a3);
        }
        if (ret == 0) {
            patch_fake_stat((void *)a3);
#if LKERNEL_ENABLE_VINPUT
            if (g_vinput_enabled && a3) {
                struct stat *fst = (struct stat *)a3;
                if (by_fd) {
                    if (S_ISSOCK(fst->st_mode) || (S_ISREG(fst->st_mode) && fst->st_size == 0)) {
                        vinput_patch_fd_stat((int)a1, fst, p1, p2);
                    }
                } else if (S_ISREG(fst->st_mode)) {
                    vinput_patch_vpath_stat(p2, fst);
                }
            }
#endif
        }
        break;
    }
    case __NR_statx: {
        int by_fd = (a3 & AT_EMPTY_PATH) && a2 && ((const char *)a2)[0] == '\0';
        if (by_fd) {
            ret = sc5(__NR_statx, a1, a2, a3, a4, a5);
        } else {
            int rflags = (!(a3 & AT_SYMLINK_NOFOLLOW) ? RP_FOLLOW : 0) | RP_EXIST;
#if LKERNEL_ENABLE_VINPUT
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN,
                                             g_vinput_enabled ? p2 : NULL, g_vinput_enabled ? PATH_MAX_LEN : 0, sc);
#else
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN, NULL, 0, sc);
#endif
            ret = rc < 0 ? rc : host_statx_fallback(p1, sc5(__NR_statx, AT_FDCWD, (long)p1, a3, a4, a5), (void *)a5);
        }
        if (ret == 0) {
            patch_fake_statx((void *)a5);
#if LKERNEL_ENABLE_VINPUT
            if (g_vinput_enabled && a5) {
                struct statx *fstx = (struct statx *)a5;
                if (by_fd) {
                    if (S_ISSOCK(fstx->stx_mode) || (S_ISREG(fstx->stx_mode) && fstx->stx_size == 0)) {
                        vinput_patch_fd_statx((int)a1, fstx, p1, p2);
                    }
                } else if (S_ISREG(fstx->stx_mode)) {
                    vinput_patch_vpath_statx(p2, fstx);
                }
            }
#endif
        }
        break;
    }
#ifdef __NR_access
    case __NR_access: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : host_access_fallback(p1, a2, sc3(__NR_faccessat, AT_FDCWD, (long)p1, a2));
        break;
    }
#endif
    case __NR_faccessat: {
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : host_access_fallback(p1, a3, sc3(__NR_faccessat, AT_FDCWD, (long)p1, a3));
        break;
    }
    case __NR_faccessat2: {
        int rflags = (!(a4 & AT_SYMLINK_NOFOLLOW) ? RP_FOLLOW : 0) | RP_EXIST;
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, rflags, p1, PATH_MAX_LEN, NULL, 0, sc);
        /* Android Zygote seccomp blocks faccessat2 (439); forward via faccessat */
        ret = rc < 0 ? rc : host_access_fallback(p1, a3, sc3(__NR_faccessat, AT_FDCWD, (long)p1, a3));
        break;
    }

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
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a2, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
        if (ret == 0) nix_cache_invalidate_path(p2);
        break;
    }
#endif
    case __NR_symlinkat: {
        int rc = resolve_guest_path_slot((int)a2, (const char *)a3, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_symlinkat, a1, AT_FDCWD, (long)p2);
        if (ret == 0) nix_cache_invalidate_path(p2);
        break;
    }
#ifdef __NR_link
    case __NR_link: {
        int r1 = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(AT_FDCWD, (const char *)a2, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        ret = r2 < 0 ? r2 : host_linkat_or_copy(p1, p2, 0);
        if (ret == 0) nix_cache_invalidate_path(p2);
        break;
    }
#endif
    case __NR_linkat: {
        int follow = (a5 & AT_SYMLINK_FOLLOW) != 0;
        int r1 = resolve_guest_path_slot((int)a1, (const char *)a2, follow ? RP_FOLLOW : 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot((int)a3, (const char *)a4, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        ret = r2 < 0 ? r2 : host_linkat_or_copy(p1, p2, a5);
        if (ret == 0) nix_cache_invalidate_path(p2);
        break;
    }
#ifdef __NR_rename
    case __NR_rename: {
        int r1 = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot(AT_FDCWD, (const char *)a2, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        ret = r2 < 0 ? r2 : sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2, 0);
        if (ret == 0) { nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
        break;
    }
#endif
#ifdef __NR_renameat
    case __NR_renameat:
#endif
    case __NR_renameat2: {
        int r1 = resolve_guest_path_slot((int)a1, (const char *)a2, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        int r2 = r1 < 0 ? r1 : resolve_guest_path_slot((int)a3, (const char *)a4, 0, p2, PATH_MAX_LEN, NULL, 0, sc);
        if (r2 < 0) ret = r2;
        else ret = sc5(__NR_renameat2, AT_FDCWD, (long)p1, AT_FDCWD, (long)p2,
                       nr == __NR_renameat2 ? a5 : 0);
        if (ret == 0) { nix_cache_invalidate_path(p1); nix_cache_invalidate_path(p2); }
        break;
    }
#ifdef __NR_unlink
    case __NR_unlink: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, 0);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_unlinkat: {
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, a3);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#ifdef __NR_rmdir
    case __NR_rmdir: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_unlinkat, AT_FDCWD, (long)p1, AT_REMOVEDIR);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
#ifdef __NR_mkdir
    case __NR_mkdir: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a2);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_mkdirat: {
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_mkdirat, AT_FDCWD, (long)p1, a3);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#ifdef __NR_mknod
    case __NR_mknod: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc4(__NR_mknodat, AT_FDCWD, (long)p1, a2, a3);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_mknodat: {
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, 0, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc4(__NR_mknodat, AT_FDCWD, (long)p1, a3, a4);
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }

    /* --- Metadata / Cwd / Statfs / Xattr --- */
#ifdef __NR_chmod
    case __NR_chmod: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a2);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#endif
    case __NR_fchmodat: {
        int rc = resolve_guest_path_slot((int)a1, (const char *)a2, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_fchmodat, AT_FDCWD, (long)p1, a3);
        if (ret == -EACCES && g_fake_root && c_strncmp(p1, "/dev/pts/", 9) == 0) ret = 0;
        if (ret == 0) nix_cache_invalidate_path(p1);
        break;
    }
#if defined(__NR_chown) || defined(__NR_lchown)
    case __NR_chown:
    case __NR_lchown: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, nr == __NR_chown, p1, PATH_MAX_LEN, NULL, 0, sc);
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
            ret = g_fake_root ? 0 : sc5(__NR_fchownat, a1, a2, a3, a4, a5);
        } else {
            int follow = !(a5 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, follow, p1, PATH_MAX_LEN, NULL, 0, sc);
            if (rc < 0) ret = rc;
            else if (g_fake_root) ret = 0;
            else ret = sc5(__NR_fchownat, AT_FDCWD, (long)p1, a3, a4, a5);
        }
        break;
    }
    case __NR_fchown:
        ret = g_fake_root ? 0 : sc3(__NR_fchown, a1, a2, a3);
        break;
    case __NR_truncate: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 1, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc2(__NR_truncate, (long)p1, a2);
        break;
    }
#ifdef __NR_utime
    case __NR_utime: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 1, p1, PATH_MAX_LEN, NULL, 0, sc);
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
        int dfd = (nr == __NR_utimes) ? AT_FDCWD : (int)a1;
        const char *upath = (nr == __NR_utimes) ? (const char *)a1 : (const char *)a2;
        const struct k_timeval *tv = (const struct k_timeval *)((nr == __NR_utimes) ? a2 : a3);
        int rc = resolve_guest_path_slot(dfd, upath, 1, p1, PATH_MAX_LEN, NULL, 0, sc);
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
            ret = sc4(__NR_utimensat, a1, 0, a3, a4);
        } else {
            int follow = !(a4 & AT_SYMLINK_NOFOLLOW);
            int rc = resolve_guest_path_slot((int)a1, (const char *)a2, follow, p1, PATH_MAX_LEN, NULL, 0, sc);
            ret = rc < 0 ? rc : sc4(__NR_utimensat, AT_FDCWD, (long)p1, a3, a4);
        }
        break;
    }
    case __NR_chdir: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 1, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc1(__NR_chdir, (long)p1);
        break;
    }
    case __NR_chroot: {
        if (g_fake_root && g_euid != 0) { ret = -EPERM; break; }
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, RP_FOLLOW | RP_EXIST, p1, PATH_MAX_LEN, NULL, 0, sc);
        if (rc < 0) { ret = rc; break; }
        if (!g_fake_root) {
            /* Forward real chroot (e.g. CAP_SYS_CHROOT inside CLONE_NEWUSER); kernel owns the new root. */
            ret = sc1(__NR_chroot, (long)p1);
            if (ret == 0) {
                g_rootfs[0] = '/';
                g_rootfs[1] = '\0';
                g_rootfs_len = 1;
                g_nbinds = 0;
                g_max_bind_guest_len = 0;
#if LKERNEL_ENABLE_VINPUT
                g_vinput_enabled = 0;
#endif
                __atomic_store_n(&g_nix_store_ok_gen, 0U, __ATOMIC_RELEASE);
                __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
            }
            break;
        }
        struct stat st;
        long sr = sc4(__NR_newfstatat, AT_FDCWD, (long)p1, (long)&st, 0);
        if (sr < 0) { ret = sr; break; }
        if (!S_ISDIR(st.st_mode)) { ret = -ENOTDIR; break; }
        size_t nl = c_strlen(p1);
        while (nl > 1 && p1[nl - 1] == '/') nl--;
        memcpy(g_rootfs, p1, nl);
        g_rootfs[nl] = '\0';
        g_rootfs_len = nl;
        __atomic_store_n(&g_nix_store_ok_gen, 0U, __ATOMIC_RELEASE);
        __atomic_add_fetch(&g_nix_cache_gen, 1U, __ATOMIC_RELEASE);
        ret = 0;
        break;
    }
    case __NR_getcwd: {
        long r = sc2(__NR_getcwd, (long)p1, PATH_MAX_LEN);
        if (r < 0) {
            ret = r;
        } else {
            if (strip_rootfs_prefix(p1, p2, PATH_MAX_LEN) != 1) {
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
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, 1, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc2(__NR_statfs, (long)p1, a2);
        break;
    }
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
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, nr == __NR_setxattr, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc5(nr, (long)p1, a2, a3, a4, a5);
        break;
    }
    case __NR_removexattr:
    case __NR_lremovexattr: {
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a1, nr == __NR_removexattr, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc2(nr, (long)p1, a2);
        break;
    }
    case __NR_socket:
        ret = sc3(__NR_socket, a1, a2, a3);
#if LKERNEL_ENABLE_VINPUT
        if (g_vinput_enabled && (ret == -EACCES || ret == -EPERM) &&
            a1 == K_AF_NETLINK && a3 == K_NETLINK_KOBJECT_UEVENT) {
            ret = vinput_open_uevent_socket(a2);
        }
#endif
        break;
    case __NR_connect:
        ret = handle_sock_unix(nr, a1, (const struct sockaddr *)a2, a3, p1, sc, slot_idx);
        break;
    case __NR_bind:
#if LKERNEL_ENABLE_VINPUT
        if (g_vinput_enabled && vinput_is_uevent_fd((int)a1)) {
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
#endif
        ret = handle_sock_unix(nr, a1, (const struct sockaddr *)a2, a3, p1, sc, slot_idx);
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
    case __NR_getsockname: {
#if LKERNEL_ENABLE_VINPUT
        if (g_vinput_enabled) {
            int vkind = vinput_classify_fd((int)a1);
            if (vkind == VINPUT_FD_DEV) {
                ret = -ENOTSOCK;
                break;
            }
            if (vkind == VINPUT_FD_UEVENT) {
                if (!a2 || !a3) { ret = -EFAULT; break; }
                int32_t ulen = 0;
                memcpy(&ulen, (const void *)a3, sizeof(ulen));
                if (ulen < 0) { ret = -EINVAL; break; }
                struct k_sockaddr_nl sa;
                memset(&sa, 0, sizeof(sa));
                sa.nl_family = K_AF_NETLINK;
                sa.nl_pid = (uint32_t)sc0(__NR_getpid);
                sa.nl_groups = 2U;
                uint32_t copy = ((uint32_t)ulen < (uint32_t)sizeof(sa)) ? (uint32_t)ulen : (uint32_t)sizeof(sa);
                if (copy > 0) memcpy((void *)a2, &sa, copy);
                uint32_t out_len = (uint32_t)sizeof(sa);
                memcpy((void *)a3, &out_len, sizeof(out_len));
                ret = 0;
                break;
            }
        }
#endif
        ret = sc3(__NR_getsockname, a1, a2, a3);
        if (ret == 0 && a2 && a3) {
            uint32_t alen = *(uint32_t *)a3;
            if (__atomic_load_n(&g_nl_bind_denied, __ATOMIC_ACQUIRE) && alen >= 12) {
                struct k_sockaddr_nl sa;
                memcpy(&sa, (const void *)a2, sizeof(sa));
                if (sa.nl_family == K_AF_NETLINK && sa.nl_pid == 0) {
                    /* Match kernel's auto-bind nl_pid assigned on the first sendto() */
                    sa.nl_pid = (uint32_t)sc0(__NR_getpid);
                    memcpy((void *)a2, &sa, sizeof(sa));
                }
            }
        }
        break;
    }
    case __NR_getpeername:
#if LKERNEL_ENABLE_VINPUT
        if (g_vinput_enabled && vinput_identify_fd((int)a1, NULL, NULL, NULL, NULL)) {
            ret = -ENOTSOCK;
            break;
        }
#endif
        ret = sc3(__NR_getpeername, a1, a2, a3);
        break;
    case __NR_getsockopt:
#if LKERNEL_ENABLE_VINPUT
        if (g_vinput_enabled && vinput_identify_fd((int)a1, NULL, NULL, NULL, NULL)) {
            ret = -ENOTSOCK;
            break;
        }
#endif
        ret = sc5(__NR_getsockopt, a1, a2, a3, a4, a5);
        if (ret == 0 && g_fake_root && a2 == K_SOL_SOCKET && a3 == K_SO_PEERCRED &&
            a4 && a5 && *(uint32_t *)a5 >= sizeof(struct k_ucred)) {
            struct k_ucred *cr = (struct k_ucred *)a4;
            if (cr->uid == g_real_uid) cr->uid = 0;
            if (cr->gid == g_real_gid) cr->gid = 0;
        }
        break;
    case __NR_ioctl: {
        uint32_t cmd = (uint32_t)a2;
#if LKERNEL_ENABLE_VINPUT
        uint32_t ioc_type = GP_IOC_TYPE(cmd);
        if (ioc_type == (uint32_t)'E' || ioc_type == (uint32_t)'H') {
            release_slot_now(slot_idx);
            if (g_vinput_enabled && vinput_try_ioctl((int)a1, cmd, (unsigned long)a3, &ret)) {
                break;
            }
            ret = sc3(__NR_ioctl, a1, a2, a3);
            break;
        }
#endif
        int is_tc2 = (cmd == K_TCGETS2 || cmd == K_TCSETS2 ||
                      cmd == K_TCSETSW2 || cmd == K_TCSETSF2);
        if (is_tc2 && a3 != 0 && __atomic_load_n(&g_tcgets2_denied, __ATOMIC_ACQUIRE)) {
            ret = -EACCES;
        } else {
            ret = sc3(__NR_ioctl, a1, a2, a3);
        }
        /* Android SELinux untrusted_app ioctl xperm allows TCGETS/TCSETS* but denies TCGETS2/TCSETS*2 (glibc 2.42+) */
        if (is_tc2 && (ret == -EACCES || ret == -EPERM) && a3 != 0) {
            __atomic_store_n(&g_tcgets2_denied, 1, __ATOMIC_RELEASE);
            if (cmd == K_TCGETS2) {
                struct k_termios2 t2;
                memset(&t2, 0, sizeof(t2));
                ret = sc3(__NR_ioctl, a1, K_TCGETS, (long)&t2);
                if (ret == 0) {
                    t2.c_ispeed = 38400;
                    t2.c_ospeed = 38400;
                    memcpy((void *)a3, &t2, sizeof(t2));
                }
            } else {
                uint32_t legacy = (cmd == K_TCSETS2) ? K_TCSETS :
                                  (cmd == K_TCSETSW2) ? K_TCSETSW : K_TCSETSF;
                struct k_termios tio;
                memcpy(&tio, (const void *)a3, sizeof(tio));
                if ((tio.c_cflag & 0010017U) == 0010000U) {
                    tio.c_cflag = (tio.c_cflag & ~0010017U) | 0000017U;
                }
                ret = sc3(__NR_ioctl, a1, legacy, (long)&tio);
            }
        }
        break;
    }

    /* --- Memory protection (Android SELinux execmod fallback) --- */
    case __NR_mprotect:
        ret = handle_mprotect_exec((uintptr_t)a1, (size_t)a2, a3, p1, p2, sc);
        break;

    /* --- Process / Exec / Signals --- */
    case __NR_execve:
    case __NR_execveat: {
        if (*slot_idx >= 0) {
            scratch_release(*slot_idx);
            *slot_idx = -1;
        }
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
        ret = call_with_stack(estk, exec_host_and_enter, &ea);
        break;
    }
#ifdef __NR_vfork
    case __NR_vfork:
        /* Avoid shared VM across userspace execve */
        release_slot_now(slot_idx);
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        if (ret == 0) scratch_reset_all();
        break;
#endif
    case __NR_clone: {
        /* Only trapped when CLONE_VFORK is set (e.g. glibc posix_spawn).
         * Strip CLONE_VM|CLONE_VFORK so userspace execve won't tear down parent VM or deadlock. */
        release_slot_now(slot_idx);
        long flags = a1 & ~(long)(CLONE_VM | CLONE_VFORK);
        long r = sc5(__NR_clone, flags, 0, a3, a4, a5);
        if (r == 0) {
            scratch_reset_all();
            if (a2 != 0) {
#if defined(__x86_64__)
                g[REG_RSP] = a2;
#elif defined(__aarch64__)
                uc->uc_mcontext.sp = (uint64_t)a2;
#endif
            }
        }
        ret = r;
        break;
    }
    case __NR_sigaltstack: {
        /* rt_sigreturn runs restore_altstack(&uc->uc_stack), overwriting any kernel sigaltstack
         * called inside the handler — so mutate uc->uc_stack directly (just like uc->uc_sigmask).
         * Hide g_host_arena and ignore undersized stacks (<32 KiB, e.g. Nix's 22 KiB heap stack),
         * while letting Go's 32 KiB gsignal stack through cleanly. */
        _Static_assert(offsetof(ucontext_t, uc_stack) == 16 && sizeof(stack_t) == 24,
                       "ucontext_t.uc_stack layout mismatch");
        int is_host = (uc->uc_stack.ss_sp == g_host_arena);
#if defined(__x86_64__)
        uintptr_t gsp = (uintptr_t)g[REG_RSP];
#elif defined(__aarch64__)
        uintptr_t gsp = (uintptr_t)uc->uc_mcontext.sp;
#endif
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
        ret = 0;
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
        break;
    }
    case SYS_seccomp:
        ret = (a1 == SECCOMP_SET_MODE_FILTER)
            ? handle_install_guest_bpf(0, (unsigned long)a2, (const struct sock_fprog *)a3)
            : sc3(SYS_seccomp, a1, a2, a3);
        break;
    case __NR_prctl:
        ret = (a1 == PR_SET_SECCOMP && a2 == SECCOMP_MODE_FILTER)
            ? handle_install_guest_bpf(1, 0, (const struct sock_fprog *)a3)
            : sc5(__NR_prctl, a1, a2, a3, a4, a5);
        break;
    case __NR_rt_sigaction:
        if (a1 == SIGSYS) {
            if (a4 != 8) { ret = -EINVAL; break; }
            while (__atomic_test_and_set(&g_sigsys_lock, __ATOMIC_ACQUIRE)) cpu_relax();
            struct k_sigaction old = g_guest_sigsys;
            if (a2) memcpy(&g_guest_sigsys, (const void *)a2, sizeof(g_guest_sigsys));
            __atomic_clear(&g_sigsys_lock, __ATOMIC_RELEASE);
            if (a3) memcpy((void *)a3, &old, sizeof(old));
            ret = 0;
        } else if (a2 && a4 == 8) {
            struct k_sigaction act;
            memcpy(&act, (const void *)a2, sizeof(act));
            act.sa_mask &= ~(1ULL << (SIGSYS - 1));
            ret = sc4(__NR_rt_sigaction, a1, (long)&act, a3, a4);
        } else {
            ret = sc4(__NR_rt_sigaction, a1, a2, a3, a4);
        }
        break;
    case __NR_rt_sigprocmask: {
        /* rt_sigreturn restores uc->uc_sigmask over current->blocked, so we MUST mutate uc->uc_sigmask
         * directly instead of calling kernel rt_sigprocmask (whose change would be discarded on return). */
        if (a4 != 8) { ret = -EINVAL; break; }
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
            else { ret = -EINVAL; break; }
            new_mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
            memcpy(&uc->uc_sigmask, &new_mask, 8);
        }
        ret = 0;
        break;
    }
    case __NR_rt_sigsuspend: {
        if (*slot_idx >= 0) {
            scratch_release(*slot_idx);
            *slot_idx = -1;
        }
        if (!a1 || a2 != 8) {
            ret = sc2(__NR_rt_sigsuspend, a1, a2);
        } else {
            uint64_t mask = 0;
            memcpy(&mask, (const void *)a1, 8);
            mask &= ~((1ULL << (SIGKILL - 1)) | (1ULL << (SIGSTOP - 1)) | (1ULL << (SIGSYS - 1)));
            ret = sc2(__NR_rt_sigsuspend, (long)&mask, 8);
        }
        break;
    }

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
    case __NR_setgid: {
        uint32_t v = (uint32_t)a1;
        if (v == (uint32_t)-1) { ret = -EINVAL; break; }
        int priv = g_fake_root && (g_euid == 0);
        uint32_t *r = (nr == __NR_setuid) ? &g_ruid : &g_rgid;
        uint32_t *e = (nr == __NR_setuid) ? &g_euid : &g_egid;
        uint32_t *s = (nr == __NR_setuid) ? &g_suid : &g_sgid;
        uint32_t *fs = (nr == __NR_setuid) ? &g_fsuid : &g_fsgid;
        if (priv) { *r = *e = *s = *fs = v; ret = 0; }
        else if (v == *r || v == *s) { *e = *fs = v; ret = 0; }
        else ret = -EPERM;
        break;
    }
    case __NR_setreuid:
    case __NR_setregid: {
        const uint32_t NO = (uint32_t)-1;
        uint32_t rv = (uint32_t)a1, ev = (uint32_t)a2;
        uint32_t *r = (nr == __NR_setreuid) ? &g_ruid : &g_rgid;
        uint32_t *e = (nr == __NR_setreuid) ? &g_euid : &g_egid;
        uint32_t *s = (nr == __NR_setreuid) ? &g_suid : &g_sgid;
        uint32_t *fs = (nr == __NR_setreuid) ? &g_fsuid : &g_fsgid;
        int priv = g_fake_root && (g_euid == 0);
        if (!priv && ((rv != NO && rv != *r && rv != *e) || (ev != NO && ev != *r && ev != *e && ev != *s))) {
            ret = -EPERM;
        } else {
            uint32_t old_r = *r;
            if (rv != NO) *r = rv;
            if (ev != NO) *e = ev;
            if (rv != NO || (ev != NO && ev != old_r)) *s = *e;
            *fs = *e;
            ret = 0;
        }
        break;
    }
    case __NR_setresuid:
        ret = vcred_setres(g_fake_root && g_euid == 0, &g_ruid, &g_euid, &g_suid, &g_fsuid,
                           (uint32_t)a1, (uint32_t)a2, (uint32_t)a3);
        break;
    case __NR_setresgid:
        ret = vcred_setres(g_fake_root && g_euid == 0, &g_rgid, &g_egid, &g_sgid, &g_fsgid,
                           (uint32_t)a1, (uint32_t)a2, (uint32_t)a3);
        break;
    case __NR_getgroups:
        if (!g_fake_root) {
            ret = sc2(nr, a1, a2);
        } else if ((int)a1 == 0) {
            ret = g_nvgroups;
        } else if ((int)a1 < 0 || (int)a1 < g_nvgroups) {
            ret = -EINVAL;
        } else {
            if (g_nvgroups > 0) memcpy((void *)a2, g_vgroups, (size_t)g_nvgroups * sizeof(uint32_t));
            ret = g_nvgroups;
        }
        break;
    case __NR_setgroups:
        if (!g_fake_root || g_euid != 0) {
            ret = -EPERM;
        } else if ((size_t)a1 > MAX_VGROUPS) {
            ret = -EINVAL;
        } else {
            if (a1 > 0) memcpy(g_vgroups, (const void *)a2, (size_t)a1 * sizeof(uint32_t));
            g_nvgroups = (int)a1;
            ret = 0;
        }
        break;
#ifdef __NR_setfsuid
    case __NR_setfsuid:
    case __NR_setfsgid:
        {
            uint32_t v = (uint32_t)a1;
            uint32_t *fs = (nr == __NR_setfsuid) ? &g_fsuid : &g_fsgid;
            uint32_t *r = (nr == __NR_setfsuid) ? &g_ruid : &g_rgid;
            uint32_t *e = (nr == __NR_setfsuid) ? &g_euid : &g_egid;
            uint32_t *s = (nr == __NR_setfsuid) ? &g_suid : &g_sgid;
            int priv = g_fake_root && (g_euid == 0);
            ret = (long)*fs;
            if (v != (uint32_t)-1 && (priv || v == *r || v == *e || v == *s || v == *fs)) *fs = v;
        }
        break;
#endif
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

    /* Harmless syscalls that Android Zygote seccomp may trap with RET_TRAP (higher priority than our RET_ERRNO) */
    case __NR_rseq:
    case __NR_clone3:
    case __NR_openat2:
    case __NR_fchmodat2:
    case __NR_io_uring_setup:
    case __NR_io_uring_enter:
    case __NR_io_uring_register:
#ifdef __NR_fanotify_init
    case __NR_fanotify_init:
#endif
#ifdef __NR_fanotify_mark
    case __NR_fanotify_mark:
#endif
#ifdef __NR_set_robust_list
    case __NR_set_robust_list:
#endif
        ret = -ENOSYS;
        break;

    /* --- Legacy syscalls trapped by Android Zygote seccomp -> modern equivalents --- */
#ifdef __NR_accept
    case __NR_accept:
        release_slot_now(slot_idx);
        ret = sc4(__NR_accept4, a1, a2, a3, 0);
        break;
#endif
#ifdef __NR_fork
    case __NR_fork:
        release_slot_now(slot_idx);
        ret = sc5(__NR_clone, SIGCHLD, 0, 0, 0, 0);
        if (ret == 0) scratch_reset_all();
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
    case __NR_inotify_add_watch: {
        int follow = !(((uint32_t)a3) & 0x02000000U); /* IN_DONT_FOLLOW */
        int rc = resolve_guest_path_slot(AT_FDCWD, (const char *)a2, follow, p1, PATH_MAX_LEN, NULL, 0, sc);
        ret = rc < 0 ? rc : sc3(__NR_inotify_add_watch, a1, (long)p1, a3);
        break;
    }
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
        write_str(2, "lkernel: blocked by parent seccomp nr=");
        write_num(2, nr);
        write_str(2, "\n");
        ret = -ENOSYS;
        break;
    }

#if defined(__x86_64__)
    g[REG_RAX] = ret;
#elif defined(__aarch64__)
    uc->uc_mcontext.regs[0] = (uint64_t)ret;
#endif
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
            /* Let a sibling finish its brief IPC metadata lock before exiting */
            if (__atomic_load_n(&g_ipc_owner, __ATOMIC_ACQUIRE) == self_id) return;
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
            if (__builtin_expect(tag != 0 && tag != (int)LKERNEL_TRAP_DATA, 0)) {
                deliver_guest_sigsys(sig, info, ucontext, 1);
                return;
            }
            if (__builtin_expect(__atomic_load_n(&g_guest_bpf, __ATOMIC_ACQUIRE) != NULL, 0)) {
                if (check_guest_bpf_trap(sig, info, (ucontext_t *)ucontext)) return;
            }
        }
    }
    sigsys_dispatch(sig, info, ucontext);
}

#if defined(__x86_64__)
/* Kernel rt_sigreturn trampoline (inside host text range -> BPF allows) */
void sigsys_restorer(void);
__asm__(
    ".text\n"
    ".globl sigsys_restorer\n"
    ".type sigsys_restorer, @function\n"
    "sigsys_restorer:\n"
    "  mov $15, %rax\n"
    "  syscall\n"
);
#endif

