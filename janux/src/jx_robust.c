/* Included by janux/janux.c (Unity Build).
 * Passive Android Zygote seccomp fallback for set_robust_list / get_robust_list.
 *
 * Native Linux keeps both syscalls in the kernel constant-action allow bitmap
 * (zero SIGSYS overhead, zero .bss pages touched). Under Android Zygote
 * SECCOMP_RET_TRAP (data=0), janux stores per-TID guest robust_list_head pointers
 * in a process-private .bss hash table.
 *
 * NEVER invoke sc*(__NR_set_robust_list) or sc*(__NR_get_robust_list) from host
 * text: parent Zygote seccomp does not exempt janux's .text range.
 */

#define ROBUST_TBL_CAP   4096U
#define ROBUST_TBL_MASK  (ROBUST_TBL_CAP - 1U)
#define ROBUST_REAP_BASE 2048U

struct robust_entry {
    uint32_t  tid;   /* 0 = empty slot */
    uint32_t  _pad;
    uintptr_t head;  /* non-zero guest struct robust_list_head * */
};
_Static_assert(sizeof(struct robust_entry) == 16, "robust_entry size mismatch");
_Static_assert((ROBUST_TBL_CAP & (ROBUST_TBL_CAP - 1U)) == 0, "ROBUST_TBL_CAP must be power of 2");

static struct robust_entry g_robust_tbl[ROBUST_TBL_CAP]; /* 64 KiB .bss */
static volatile uint64_t   g_robust_lock;                /* (pid << 32) | (tid ? tid : 1) */
static uint32_t            g_robust_pid;                 /* 0 = clean .bss / post-reset */
static uint32_t            g_robust_count;
static uint32_t            g_robust_reap_at;

static inline uint32_t robust_hash(uint32_t tid) {
    tid ^= tid >> 16;
    tid *= 0x85ebca6bU;
    tid ^= tid >> 13;
    tid *= 0xc2b2ae35U;
    tid ^= tid >> 16;
    return tid & ROBUST_TBL_MASK;
}

static void robust_lock_acquire(uint32_t cur_pid, uint32_t cur_tid) {
    uint64_t self = ((uint64_t)cur_pid << 32) | (cur_tid ? cur_tid : 1U);
    for (;;) {
        uint64_t cur = __atomic_load_n(&g_robust_lock, __ATOMIC_ACQUIRE);
        if (cur == 0 || (uint32_t)(cur >> 32) != cur_pid) {
            if (__atomic_compare_exchange_n(&g_robust_lock, &cur, self, 0,
                                            __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
                return;
            }
        }
        cpu_relax();
    }
}

static void robust_lock_release(void) {
    __atomic_store_n(&g_robust_lock, 0ULL, __ATOMIC_RELEASE);
    /* Prevent compiler hoisting subsequent guest-memory accesses before unlock. */
    __asm__ volatile("" ::: "memory");
}

/* Must be called with g_robust_lock held.
 * Detects untrapped fork() (PID change) and wipes stale or torn parent state. */
static void robust_ensure_pid(uint32_t cur_pid) {
    uint32_t prev_pid = __atomic_load_n(&g_robust_pid, __ATOMIC_RELAXED);
    if (__builtin_expect(prev_pid == cur_pid, 1)) return;
    if (prev_pid != 0) {
        memset(g_robust_tbl, 0, sizeof(g_robust_tbl));
    }
    g_robust_count = 0;
    g_robust_reap_at = ROBUST_REAP_BASE;
    /* Publish non-zero PID with full barrier so table writes cannot reorder before it on ARM64. */
    __atomic_store_n(&g_robust_pid, cur_pid, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
}

/* Lockless reset for single-threaded post-dethread execve() and trapped fork/vfork children.
 * Touches zero g_robust_tbl .bss pages when fallback was never triggered (g_robust_pid == 0). */
static void robust_list_reset(void) {
    if (__atomic_load_n(&g_robust_pid, __ATOMIC_ACQUIRE) != 0) {
        memset(g_robust_tbl, 0, sizeof(g_robust_tbl));
        __atomic_store_n(&g_robust_pid, 0U, __ATOMIC_RELEASE);
    }
    g_robust_count = 0;
    g_robust_reap_at = 0;
    __atomic_store_n(&g_robust_lock, 0ULL, __ATOMIC_RELEASE);
}

/* Knuth Algorithm R backward-shift deletion (zero tombstones). Must hold g_robust_lock. */
static void robust_delete_at(uint32_t idx) {
    uint32_t gap = idx;
    uint32_t cur = (gap + 1U) & ROBUST_TBL_MASK;
    while (g_robust_tbl[cur].tid != 0) {
        uint32_t home = robust_hash(g_robust_tbl[cur].tid);
        if (((gap - home) & ROBUST_TBL_MASK) < ((cur - home) & ROBUST_TBL_MASK)) {
            g_robust_tbl[gap] = g_robust_tbl[cur];
            gap = cur;
        }
        cur = (cur + 1U) & ROBUST_TBL_MASK;
    }
    g_robust_tbl[gap].tid = 0;
    g_robust_tbl[gap].head = 0;
    g_robust_count--;
}

/* Sweep dead sibling TIDs via tgkill(pid, tid, 0) == -ESRCH. Must hold g_robust_lock. */
static void robust_reap_dead(uint32_t cur_pid, uint32_t self_tid) {
    for (uint32_t i = 0; i < ROBUST_TBL_CAP; ) {
        uint32_t tid = g_robust_tbl[i].tid;
        if (tid != 0 && tid != self_tid &&
            sc3(__NR_tgkill, (long)cur_pid, (long)tid, 0) == -ESRCH) {
            robust_delete_at(i);
            continue;
        }
        i++;
    }
    uint32_t next = g_robust_count + (ROBUST_TBL_CAP / 4U);
    if (next < ROBUST_REAP_BASE) next = ROBUST_REAP_BASE;
    if (next >= ROBUST_TBL_CAP) next = ROBUST_TBL_CAP - 1U;
    g_robust_reap_at = next;
}

static long __attribute__((noinline)) handle_set_robust_list(uintptr_t head, size_t len) {
    if (len != sizeof(struct robust_list_head)) return -EINVAL;

    uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
    uint32_t cur_tid = (uint32_t)sc0(__NR_gettid);

    robust_lock_acquire(cur_pid, cur_tid);
    robust_ensure_pid(cur_pid);

    uint32_t idx = robust_hash(cur_tid);
    while (g_robust_tbl[idx].tid != 0 && g_robust_tbl[idx].tid != cur_tid) {
        idx = (idx + 1U) & ROBUST_TBL_MASK;
    }

    long ret = 0;
    if (head == 0) {
        if (g_robust_tbl[idx].tid == cur_tid) {
            robust_delete_at(idx);
        }
    } else if (g_robust_tbl[idx].tid == cur_tid) {
        g_robust_tbl[idx].head = head;
    } else {
        if (g_robust_count >= g_robust_reap_at || g_robust_count >= ROBUST_TBL_CAP - 1U) {
            robust_reap_dead(cur_pid, cur_tid);
            idx = robust_hash(cur_tid);
            while (g_robust_tbl[idx].tid != 0 && g_robust_tbl[idx].tid != cur_tid) {
                idx = (idx + 1U) & ROBUST_TBL_MASK;
            }
        }
        if (g_robust_count >= ROBUST_TBL_CAP - 1U) {
            ret = -ENOMEM;
        } else {
            g_robust_tbl[idx].tid = cur_tid;
            g_robust_tbl[idx].head = head;
            g_robust_count++;
        }
    }

    robust_lock_release();
    return ret;
}

static long __attribute__((noinline)) handle_get_robust_list(int pid, uintptr_t head_ptr_u,
                                                             uintptr_t len_ptr_u) {
    if (pid < 0) return -ESRCH;

    uint32_t cur_pid = (uint32_t)sc0(__NR_getpid);
    uint32_t cur_tid = (uint32_t)sc0(__NR_gettid);
    uint32_t target_tid;

    if (pid == 0 || (uint32_t)pid == cur_tid) {
        target_tid = cur_tid;
    } else {
        long r = sc3(__NR_tgkill, (long)cur_pid, (long)pid, 0);
        if (r == 0) {
            target_tid = (uint32_t)pid;
        } else {
            long kr = sc2(__NR_kill, (long)pid, 0);
            return (kr == -ESRCH) ? -ESRCH : -EPERM;
        }
    }

    if (head_ptr_u == 0 || len_ptr_u == 0) return -EFAULT;

    robust_lock_acquire(cur_pid, cur_tid);
    robust_ensure_pid(cur_pid);

    uintptr_t head = 0;
    uint32_t idx = robust_hash(target_tid);
    while (g_robust_tbl[idx].tid != 0) {
        if (g_robust_tbl[idx].tid == target_tid) {
            head = g_robust_tbl[idx].head;
            break;
        }
        idx = (idx + 1U) & ROBUST_TBL_MASK;
    }

    robust_lock_release();

    /* Touch guest memory only after unlock so SIGSEGV / Wine PAGE_GUARD / Box64 protectDB cannot deadlock. */
    size_t len_val = sizeof(struct robust_list_head);
    memcpy((void *)len_ptr_u, &len_val, sizeof(len_val));
    memcpy((void *)head_ptr_u, &head, sizeof(head));
    return 0;
}
