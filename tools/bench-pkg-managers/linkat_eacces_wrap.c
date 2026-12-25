/*
 * linkat_eacces_wrap.c — Minimal seccomp-bpf wrapper that denies aarch64
 * linkat(2) (__NR_linkat == 37) with -EACCES, reproducing Android
 * untrusted_app SELinux hardlink denial for rootless Linux benchmarks.
 *
 * Seccomp priority note:
 *   SECCOMP_RET_TRAP  (0x00030000) <
 *   SECCOMP_RET_ERRNO (0x00050000) <
 *   SECCOMP_RET_TRACE (0x7ff00000) <
 *   SECCOMP_RET_ALLOW (0x7fff0000)
 *
 * - Under janux / tawcroot (SECCOMP_RET_TRAP): guest linkat traps first into
 *   the runtime SIGSYS handler; the runtime's own host linkat then hits
 *   ALLOW & ERRNO = ERRNO(-EACCES), triggering the runtime's hardlink
 *   fallback just as on Android untrusted_app SELinux.
 * - Under proot -L (SECCOMP_RET_TRACE): DO NOT wrap proot with this helper,
 *   because RET_ERRNO outranks RET_TRACE and would short-circuit proot's
 *   ptrace interception. Run proot -L directly (it unconditionally rewrites
 *   linkat to symlinkat on ptrace-enter) or under real untrusted_app SELinux.
 *
 * Usage:
 *   linkat_eacces_wrap [--] <cmd> [args...]
 */

#define _GNU_SOURCE
#include <errno.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

#ifdef __aarch64__
_Static_assert(__NR_linkat == 37, "expected aarch64 __NR_linkat == 37");
#endif

int main(int argc, char **argv)
{
	int argi = 1;
	if (argc >= 2 && strcmp(argv[1], "--") == 0)
		argi = 2;
	if (argi >= argc) {
		fprintf(stderr, "usage: %s [--] <cmd> [args...]\n",
			argc > 0 && argv[0] ? argv[0] : "linkat_eacces_wrap");
		return 2;
	}

	struct sock_filter filter[] = {
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
			 (unsigned int)offsetof(struct seccomp_data, arch)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 0, 3),
		BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
			 (unsigned int)offsetof(struct seccomp_data, nr)),
		BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 37 /* __NR_linkat */, 0, 1),
		BPF_STMT(BPF_RET | BPF_K,
			 SECCOMP_RET_ERRNO | (EACCES & SECCOMP_RET_DATA)),
		BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
	};

	struct sock_fprog prog = {
		.len = (unsigned short)(sizeof(filter) / sizeof(filter[0])),
		.filter = filter,
	};

	if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
		perror("linkat_eacces_wrap: prctl(PR_SET_NO_NEW_PRIVS)");
		return 126;
	}
	if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog) != 0) {
		perror("linkat_eacces_wrap: seccomp(SECCOMP_SET_MODE_FILTER)");
		return 126;
	}

	execvp(argv[argi], &argv[argi]);
	fprintf(stderr, "linkat_eacces_wrap: execvp(%s): %s\n",
		argv[argi], strerror(errno));
	return (errno == ENOENT) ? 127 : 126;
}
