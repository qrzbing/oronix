#ifndef JANUX_STATE_H
#define JANUX_STATE_H

#define JANUX_TRAP_DATA 0xFFFFU
#define JANUX_RET_TRAP  (SECCOMP_RET_TRAP | JANUX_TRAP_DATA)

#define PATH_MAX_LEN     4096
#define MAX_SYMLINKS     40
#define HOST_ARENA_SIZE  (2UL * 1024UL * 1024UL)
#define ALTSTACK_SIZE    (256UL * 1024UL)
#define EXECSTACK_OFFSET ALTSTACK_SIZE
#define EXECSTACK_SIZE   (256UL * 1024UL)
#define ALTTHUNK_OFFSET  (EXECSTACK_OFFSET + EXECSTACK_SIZE)
#define ALTTHUNK_SIZE    (64UL * 1024UL)
#define STAGE_OFFSET     (ALTTHUNK_OFFSET + ALTTHUNK_SIZE)
#define STAGE_SIZE       (HOST_ARENA_SIZE - STAGE_OFFSET)
#define GUEST_STACK_SIZE (8UL * 1024UL * 1024UL)
#define MAX_EXEC_ARGS    16384
#define MAX_EXEC_ENVS    16384
#define EXEC_STR_CAP     (2UL * 1024UL * 1024UL)

#define RP_FOLLOW          1
#define RP_EXIST           2
#define RP_DEFER_LEAF      4
#define RP_CHECK_RO        8
#define RP_CHECK_RO_CREATE 16
#define RP_CHECK_RO_DIRENT 32

#define SCRATCH_SLOTS    32U
#define MAX_BINDS        128
#define MAX_RO_WRITABLES 128
#define MAX_VGROUPS      64
#define MAX_HOST_SEGS    8
#define MAX_VDSO_SEGS    4

struct scratch_slot {
    char p1[PATH_MAX_LEN];
    char p2[PATH_MAX_LEN];
    char vpath[PATH_MAX_LEN];
    char rem[PATH_MAX_LEN];
    char target[PATH_MAX_LEN];
    uint8_t nix_immut_deferred;
    uint8_t leaf_is_pass;
#if JANUX_ENABLE_DIR_CACHE
    uint32_t dc_lgen;
    uint32_t dc_pending_len;
    uint64_t dc_sgen;
#endif
};
#define SCRATCH_POOL_SIZE (SCRATCH_SLOTS * sizeof(struct scratch_slot))

struct bind_mount {
    char host[PATH_MAX_LEN];
    size_t host_len;
    char guest[PATH_MAX_LEN];
    size_t guest_len;
    uint8_t host_canon;
    uint8_t guest_depth;
    uint8_t rdonly;
};

struct addr_range {
    uintptr_t lo;
    uintptr_t hi;
};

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

struct jx_map_entry {
    uintptr_t lo;
    uintptr_t hi;
    uint64_t  file_off;
    uint64_t  inode;
    int       prot;
    int       is_private;
    int       truncated;
    const char *pathname;
};

/* Callback for jx_maps_iter(): >0 continue, 0 stop cleanly, <0 abort with error. */
typedef int (*jx_maps_cb_t)(const struct jx_map_entry *e, void *ctx);

extern char __executable_start[] __attribute__((visibility("hidden")));
extern char _etext[] __attribute__((visibility("hidden")));
extern char _end[] __attribute__((visibility("hidden")));

static uintptr_t g_page_size = 4096UL;

static char g_rootfs[PATH_MAX_LEN];
static size_t g_rootfs_len;
static int g_rootfs_canon;
static struct bind_mount g_binds[MAX_BINDS];
static int g_nbinds;
static int g_has_ro_binds = 0;
static size_t g_max_bind_guest_len;
static char g_guest_exe[PATH_MAX_LEN];
static char g_ipc_dir[PATH_MAX_LEN];
static size_t g_ipc_dir_len;
#if JANUX_ENABLE_DIR_CACHE
static uint64_t *g_shared_dir_gen;
static size_t g_shared_dir_gen_sz;
#endif

static int g_fake_root = 1;
static int g_allow_ptrace_attach;
static int g_tcgets2_denied;
static int g_nl_bind_denied;
static int g_cfr_nosys;
static int g_statx_nosys;
static int g_probing_host_syscall;
static int g_memfd_fw_support;
static int g_memfd_need_nosys;
static uint32_t g_real_uid;
static uint32_t g_real_gid;
static uint32_t g_ruid, g_euid, g_suid, g_fsuid;
static uint32_t g_rgid, g_egid, g_sgid, g_fsgid;
static uint32_t g_vgroups[MAX_VGROUPS] = { 0 };
static int g_nvgroups = 1;

static volatile int g_exec_lock;
static volatile int g_altstack_lock;
static volatile uint64_t g_mprotect_lock;  /* (pid << 32) | tid while running execmod fallback */
static volatile uint64_t g_dethread_owner; /* (pid << 32) | caller_tid while de-threading for execve */

static struct addr_range g_host_segs[MAX_HOST_SEGS];
static int g_nhost_segs;
static struct addr_range g_vdso_segs[MAX_VDSO_SEGS];
static int g_nvdso_segs;
static uintptr_t g_host_text_lo;
static uintptr_t g_host_text_hi;
static uintptr_t g_host_argv_lo;
static uintptr_t g_host_argv_hi;
static uintptr_t g_argv_page_lo;
static uintptr_t g_argv_page_hi;
static uint8_t *g_host_arena;
static struct scratch_slot *g_scratch_pool;
static uint32_t g_scratch_mask;
static uint32_t g_scratch_pid;
static uintptr_t g_exec_stage_lo;
static uintptr_t g_exec_stage_hi;
static uintptr_t g_orig_brk;
static unsigned long g_vdso_ehdr;
static unsigned long g_hwcap, g_hwcap2, g_clktck;
static int g_has_hwcap, g_has_hwcap2, g_has_clktck;
static uintptr_t g_va_limit;

#if JANUX_ENABLE_TEST_HOOKS
static int g_test_force_execmod;
#endif
#if JANUX_ENABLE_VINPUT
static int g_vinput_enabled;
#endif
#if JANUX_ENABLE_VUSB
static int g_vusb_enabled;
#endif
#if JANUX_ENABLE_DYN_MOUNT
static int g_dyn_mnt_active;
static int g_dyn_mnt_topo_dirty;
static int g_dmnt_ovl_active;
static inline int dyn_mnt_active(void) {
    return __atomic_load_n(&g_dyn_mnt_active, __ATOMIC_ACQUIRE);
}
static inline int dyn_mnt_topo_dirty(void) {
    return __atomic_load_n(&g_dyn_mnt_topo_dirty, __ATOMIC_ACQUIRE);
}
static inline int dyn_mnt_has_overlay(void) {
    return __atomic_load_n(&g_dmnt_ovl_active, __ATOMIC_ACQUIRE);
}
#else
static inline int dyn_mnt_active(void) { return 0; }
static inline int dyn_mnt_topo_dirty(void) { return 0; }
static inline int dyn_mnt_has_overlay(void) { return 0; }
#endif

#endif /* JANUX_STATE_H */
