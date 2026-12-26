/*
 * janux — Freestanding, zero-libc, zero-relocation static-pie Linux runtime.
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
#include "include/jx_config.h"
#include "include/jx_uapi.h"
#include "include/jx_state.h"
#include "include/jx_internal.h"

/* --- Layer 0: Architecture primitives & freestanding libc / scratch pool --- */
#include "src/jx_arch.c"
#include "src/jx_base.c"

/* --- Layer 1: Path cache, virtual input/USB, virtual root & bind mounts --- */
#include "src/jx_nix_cache.c"
#include "src/jx_dir_cache.c"
#include "src/jx_vinput.c"
#include "src/jx_vusb.c"
#include "src/jx_path.c"

/* --- Layer 2: TCP registry, /proc & /sys streaming/fallbacks, dynamic mounts, overlayfs, netlink, credentials, SysV IPC, robust_list --- */
#include "src/jx_net_tcp.c"
#include "src/jx_procfs.c"
#include "src/jx_mount.c"
#include "src/jx_overlay.c"
#include "src/jx_netlink.c"
#include "src/jx_cred.c"
#include "src/jx_sysv.c"
#include "src/jx_robust.c"

/* --- Layer 3: Seccomp BPF / nested guest cBPF VM & SELinux execmod fallback --- */
#include "src/jx_seccomp.c"
#include "src/jx_execmod.c"

/* --- Layer 4: Binfmt / Chromium hook & in-process ELF64 / #! loader --- */
#include "src/jx_binfmt.c"
#include "src/jx_elf.c"

/* --- Layer 5: SIGSYS syscall dispatcher & CLI entrypoint --- */
#include "src/jx_dispatch_fs.c"
#include "src/jx_dispatch.c"
#include "src/jx_main.c"
