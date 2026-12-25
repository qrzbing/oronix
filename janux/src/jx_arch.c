/* Included by janux/janux.c (Unity Build).
 * Architecture-specific raw syscalls, cache/TLS ops, stack pivot, guest entry, and _start.
 */

#if defined(__x86_64__)

static inline long sc0(long nr) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc1(long nr, long a1) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc2(long nr, long a1, long a2) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc3(long nr, long a1, long a2, long a3) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a1), "S"(a2), "d"(a3) : "rcx", "r11", "memory");
    return ret;
}

static inline long sc4(long nr, long a1, long a2, long a3, long a4) {
    long ret;
    register long r10 __asm__("r10") = a4;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10)
                     : "rcx", "r11", "memory");
    return ret;
}

static inline long sc5(long nr, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8 __asm__("r8") = a5;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8)
                     : "rcx", "r11", "memory");
    return ret;
}

static inline long sc6(long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8 __asm__("r8") = a5;
    register long r9 __asm__("r9") = a6;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}

static inline void cpu_relax(void) { __asm__ volatile("pause" ::: "memory"); }
static inline void reset_guest_tls(void) { (void)sc2(__NR_arch_prctl, ARCH_SET_FS, 0); }
static inline void flush_icache(uintptr_t start, uintptr_t end) { (void)start; (void)end; }

static inline uintptr_t uc_get_pc(const ucontext_t *uc) {
    return (uintptr_t)uc->uc_mcontext.gregs[REG_RIP];
}

static inline long uc_get_nr(const ucontext_t *uc) {
    return (long)uc->uc_mcontext.gregs[REG_RAX];
}

static inline void uc_set_ret(ucontext_t *uc, long ret) {
    uc->uc_mcontext.gregs[REG_RAX] = ret;
}

static inline uintptr_t uc_get_sp(const ucontext_t *uc) {
    return (uintptr_t)uc->uc_mcontext.gregs[REG_RSP];
}

static inline void uc_set_sp(ucontext_t *uc, uintptr_t sp) {
    uc->uc_mcontext.gregs[REG_RSP] = (greg_t)sp;
}

#elif defined(__aarch64__)

static inline long sc0(long nr) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0");
    __asm__ volatile("svc #0" : "=r"(x0) : "r"(x8) : "memory");
    return x0;
}

static inline long sc1(long nr, long a1) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    return x0;
}

static inline long sc2(long nr, long a1, long a2) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1) : "memory");
    return x0;
}

static inline long sc3(long nr, long a1, long a2, long a3) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}

static inline long sc4(long nr, long a1, long a2, long a3, long a4) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
    return x0;
}

static inline long sc5(long nr, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory");
    return x0;
}

static inline long sc6(long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a1;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    register long x5 __asm__("x5") = a6;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}

static inline void cpu_relax(void) { __asm__ volatile("yield" ::: "memory"); }
static inline void reset_guest_tls(void) { __asm__ volatile("msr tpidr_el0, xzr" ::: "memory"); }

static inline void flush_icache(uintptr_t start, uintptr_t end) {
    if (start >= end) return;
    uint64_t ctr = 0;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(ctr));
    uintptr_t dline = 4UL << ((ctr >> 16) & 0xfUL);
    uintptr_t iline = 4UL << (ctr & 0xfUL);
    if (!(ctr & (1ULL << 28))) { /* !IDC */
        for (uintptr_t p = start & ~(dline - 1UL); p < end; p += dline) {
            __asm__ volatile("dc cvau, %0" : : "r"(p) : "memory");
        }
    }
    __asm__ volatile("dsb ish" ::: "memory");
    if (!(ctr & (1ULL << 29))) { /* !DIC */
        for (uintptr_t p = start & ~(iline - 1UL); p < end; p += iline) {
            __asm__ volatile("ic ivau, %0" : : "r"(p) : "memory");
        }
        __asm__ volatile("dsb ish" ::: "memory");
    }
    __asm__ volatile("isb" ::: "memory");
}

static inline uintptr_t uc_get_pc(const ucontext_t *uc) {
    return (uintptr_t)uc->uc_mcontext.pc;
}

static inline long uc_get_nr(const ucontext_t *uc) {
    return (long)uc->uc_mcontext.regs[8];
}

static inline void uc_set_ret(ucontext_t *uc, long ret) {
    uc->uc_mcontext.regs[0] = (uint64_t)ret;
}

static inline uintptr_t uc_get_sp(const ucontext_t *uc) {
    return (uintptr_t)uc->uc_mcontext.sp;
}

static inline void uc_set_sp(ucontext_t *uc, uintptr_t sp) {
    uc->uc_mcontext.sp = (uint64_t)sp;
}

#endif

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

static void __attribute__((noreturn)) enter_guest(uintptr_t entry, uintptr_t sp) {
#if defined(__x86_64__)
    /* Place entry just below guest SP so ret pops entry while restoring 16B-aligned SP and zeroing all GPRs */
    __asm__ volatile(
        "mov %0, %%rsp\n"
        "push %1\n"
        "xor %%rax, %%rax\n"
        "xor %%rbx, %%rbx\n"
        "xor %%rcx, %%rcx\n"
        "xor %%rdx, %%rdx\n"
        "xor %%rsi, %%rsi\n"
        "xor %%rdi, %%rdi\n"
        "xor %%rbp, %%rbp\n"
        "xor %%r8, %%r8\n"
        "xor %%r9, %%r9\n"
        "xor %%r10, %%r10\n"
        "xor %%r11, %%r11\n"
        "xor %%r12, %%r12\n"
        "xor %%r13, %%r13\n"
        "xor %%r14, %%r14\n"
        "xor %%r15, %%r15\n"
        "ret\n"
        :
        : "S"(sp), "a"(entry)
        : "memory"
    );
#elif defined(__aarch64__)
    register uintptr_t x0 __asm__("x0") = entry;
    register uintptr_t x1 __asm__("x1") = sp;
    __asm__ volatile(
        "mov sp, x1\n"
        "mov x16, x0\n"
        "mov x0, #0\n"
        "mov x1, #0\n"
        "mov x2, #0\n"
        "mov x3, #0\n"
        "mov x4, #0\n"
        "mov x5, #0\n"
        "mov x6, #0\n"
        "mov x7, #0\n"
        "mov x8, #0\n"
        "mov x9, #0\n"
        "mov x10, #0\n"
        "mov x11, #0\n"
        "mov x12, #0\n"
        "mov x13, #0\n"
        "mov x14, #0\n"
        "mov x15, #0\n"
        "mov x17, #0\n"
        "mov x18, #0\n"
        "mov x19, #0\n"
        "mov x20, #0\n"
        "mov x21, #0\n"
        "mov x22, #0\n"
        "mov x23, #0\n"
        "mov x24, #0\n"
        "mov x25, #0\n"
        "mov x26, #0\n"
        "mov x27, #0\n"
        "mov x28, #0\n"
        "mov x29, #0\n"
        "mov x30, #0\n"
        "br x16\n"
        :
        : "r"(x0), "r"(x1)
        : "memory"
    );
#endif
    __builtin_unreachable();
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

__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov %rsp, %rdi\n"
    "  and $-16, %rsp\n"
    "  call c_main\n"
    "  ud2\n"
);
#elif defined(__aarch64__)
__asm__(
    ".text\n"
    ".globl _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov x0, sp\n"
    "  and sp, x0, #-16\n"
    "  bl c_main\n"
    "  brk #0\n"
);
#endif
