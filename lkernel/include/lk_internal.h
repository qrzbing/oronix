#ifndef ORONIX_LK_INTERNAL_H
#define ORONIX_LK_INTERNAL_H

/* Minimal forward declarations resolving cross-module edges in the Unity Build. */

static int find_bind_by_guest(const char *vpath);
static int strip_rootfs_prefix(const char *host, char *out, size_t out_sz);
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext);

void c_main(unsigned long *init_sp);

#endif /* ORONIX_LK_INTERNAL_H */
