#ifndef JANUX_INTERNAL_H
#define JANUX_INTERNAL_H

/* Minimal forward declarations resolving cross-module edges in the Unity Build. */

static int find_bind_by_guest(const char *vpath);
static int strip_rootfs_prefix(const char *host, char *out, size_t out_sz);
static long host_linkat_or_copy(const char *src, const char *dst, long flags);
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext);

#if JANUX_ENABLE_DYN_MOUNT
static int dmnt_has_child(const char *vpath, size_t vlen, int include_self);
static int dmnt_map_vpath(const char *vpath, size_t vlen, char *out, size_t out_sz,
                          int *is_pass_out, uint32_t *flags_out);
static int dmnt_strip_prefix(const char *host, char *out, size_t out_sz);
static int dmnt_is_ro(const char *vpath, size_t vlen);
static int dmnt_check_path_ro(const char *host, const char *vpath, size_t vlen, int rp_flags);
static int dmnt_dfd_lookup(int fd, const char *host_actual, char *vpath_out, size_t vpath_sz);
static int dmnt_cwd_lookup(const char *host_actual, char *vpath_out, size_t vpath_sz);
static void dmnt_init_ro_root(const char *const *writables, int nwritables);
static void dmnt_patch_statfs_ro(const char *vpath, void *buf);
static void dmnt_patch_fd_statfs_ro(int fd, void *buf, char *p1, char *p2);

static int ovl_resolve_path(int16_t ovl_id, uint32_t ovl_gen, const char *rel, size_t rel_len,
                            char *out, size_t out_sz);
static int ovl_has_upper(int16_t ovl_id);
static uint32_t ovl_slot_gen(int16_t ovl_id);
static void ovl_gc_locked(void);
static int ovl_strip_prefix_match(int16_t ovl_id, const char *host, size_t *hlen_out);
static void ovl_on_exec(void);
static void ovl_on_fork_child(void);
static long handle_mount_overlay(const char *target, unsigned long mflags,
                                 const char *data, struct scratch_slot *sc);
static int ovl_holds_lock(uint64_t self_id);
static int ovl_is_dir_buf_range(uintptr_t lo, uintptr_t hi);
#else
static inline int dmnt_has_child(const char *vpath, size_t vlen, int include_self) {
    (void)vpath; (void)vlen; (void)include_self; return 0;
}
static inline int dmnt_map_vpath(const char *vpath, size_t vlen, char *out, size_t out_sz,
                                 int *is_pass_out, uint32_t *flags_out) {
    (void)vpath; (void)vlen; (void)out; (void)out_sz; (void)is_pass_out; (void)flags_out; return -ENOSYS;
}
static inline int dmnt_strip_prefix(const char *host, char *out, size_t out_sz) {
    (void)host; (void)out; (void)out_sz; return 0;
}
static inline int dmnt_is_ro(const char *vpath, size_t vlen) {
    (void)vpath; (void)vlen; return 0;
}
static inline int dmnt_check_path_ro(const char *host, const char *vpath, size_t vlen, int rp_flags) {
    (void)host; (void)vpath; (void)vlen; (void)rp_flags; return 0;
}
static inline int dmnt_dfd_lookup(int fd, const char *host_actual, char *vpath_out, size_t vpath_sz) {
    (void)fd; (void)host_actual; (void)vpath_out; (void)vpath_sz; return 0;
}
static inline int dmnt_cwd_lookup(const char *host_actual, char *vpath_out, size_t vpath_sz) {
    (void)host_actual; (void)vpath_out; (void)vpath_sz; return 0;
}
static inline void dmnt_init_ro_root(const char *const *writables, int nwritables) {
    (void)writables; (void)nwritables;
}
static inline void dmnt_patch_statfs_ro(const char *vpath, void *buf) {
    (void)vpath; (void)buf;
}
static inline void dmnt_patch_fd_statfs_ro(int fd, void *buf, char *p1, char *p2) {
    (void)fd; (void)buf; (void)p1; (void)p2;
}
static inline int ovl_holds_lock(uint64_t self_id) { (void)self_id; return 0; }
static inline int ovl_is_dir_buf_range(uintptr_t lo, uintptr_t hi) { (void)lo; (void)hi; return 0; }
static inline void ovl_on_fork_child(void) {}
#endif

void c_main(unsigned long *init_sp);

#endif /* JANUX_INTERNAL_H */
