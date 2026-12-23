#ifndef JANUX_INTERNAL_H
#define JANUX_INTERNAL_H

/* Minimal forward declarations resolving cross-module edges in the Unity Build. */

static int find_bind_by_guest(const char *vpath);
static int strip_rootfs_prefix(const char *host, char *out, size_t out_sz);
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext);

#if JANUX_ENABLE_DYN_MOUNT
static int dmnt_has_child(const char *vpath, size_t vlen, int include_self);
static int dmnt_map_vpath(const char *vpath, size_t vlen, char *out, size_t out_sz,
                          int *is_pass_out, uint32_t *flags_out);
static int dmnt_strip_prefix(const char *host, char *out, size_t out_sz);
static int dmnt_is_ro(const char *vpath, size_t vlen);
static int dmnt_check_path_ro(const char *host, const char *vpath, size_t vlen, int check_create);
static int dmnt_dfd_lookup(int fd, const char *host_actual, char *vpath_out, size_t vpath_sz);
static int dmnt_cwd_lookup(const char *host_actual, char *vpath_out, size_t vpath_sz);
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
static inline int dmnt_check_path_ro(const char *host, const char *vpath, size_t vlen, int check_create) {
    (void)host; (void)vpath; (void)vlen; (void)check_create; return 0;
}
static inline int dmnt_dfd_lookup(int fd, const char *host_actual, char *vpath_out, size_t vpath_sz) {
    (void)fd; (void)host_actual; (void)vpath_out; (void)vpath_sz; return 0;
}
static inline int dmnt_cwd_lookup(const char *host_actual, char *vpath_out, size_t vpath_sz) {
    (void)host_actual; (void)vpath_out; (void)vpath_sz; return 0;
}
#endif

void c_main(unsigned long *init_sp);

#endif /* JANUX_INTERNAL_H */
