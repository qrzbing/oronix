/*
 * lkernel — Freestanding, zero-libc, zero-relocation static-pie Linux runtime.
 *
 * Single Translation Unit (Unity Build):
 *   All engine headers and modules are compiled into one translation unit so the
 *   linker places every raw host syscall instruction strictly inside a contiguous
 *   [__executable_start, _etext) text range exempted by our seccomp-bpf filter,
 *   while guaranteeing zero dynamic relocations and zero PT_INTERP.
 *
 * Modules below are included in strict bottom-up acyclic topological order.
 */

/* --- Core configuration, kernel UAPI, global state, and minimal prototypes --- */
#include "include/lk_config.h"
#include "include/lk_uapi.h"
#include "include/lk_state.h"
#include "include/lk_internal.h"

/* --- Layer 0: Architecture primitives & freestanding libc / scratch pool --- */
#include "src/lk_arch.c"
#include "src/lk_base.c"

/* --- Layer 1: Path cache, virtual input, virtual root & bind mounts --- */
#include "src/lk_nix_cache.c"
#include "src/lk_vinput.c"
#include "src/lk_path.c"

/* --- Layer 2: /proc & /sys streaming/fallbacks, netlink, credentials, SysV IPC --- */
#include "src/lk_procfs.c"
#include "src/lk_netlink.c"
#include "src/lk_cred.c"
#include "src/lk_sysv.c"

/* --- Layer 3: Seccomp BPF / nested guest cBPF VM & SELinux execmod fallback --- */
#include "src/lk_seccomp.c"
#include "src/lk_execmod.c"

/* --- Layer 4: Binfmt / Chromium hook & in-process ELF64 / #! loader --- */
#include "src/lk_binfmt.c"
#include "src/lk_elf.c"

/* --- Layer 5: SIGSYS syscall dispatcher & CLI entrypoint --- */
#include "src/lk_dispatch_fs.c"
#include "src/lk_dispatch.c"
#include "src/lk_main.c"
