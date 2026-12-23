# lkernel

`lkernel` is a self-contained, zero-libc, freestanding `static-pie` in-process Linux runtime for `x86_64` and `aarch64` (`arm64`). It requires no Android SDK, no JDK, no `ptrace`/`proot`, and no root privileges.

## Architecture

### Single-Translation-Unit (Unity Build) & Seccomp BPF Model

`lkernel` compiles through a single entry file ([lkernel.c](lkernel.c)) that `#include`s all headers (`include/lk_*.h`) and modules (`src/lk_*.c`) in strict acyclic topological order into ONE translation unit:

- **Zero relocations & zero `PT_INTERP`**: Built with `-ffreestanding -nostdlib -fPIE -static-pie -Wl,--no-dynamic-linker` and verified by `readelf -r` (0 `R_X86_64_*`/`R_AARCH64_*`) and `readelf -l` (0 `INTERP`).
- **Reverse-range Seccomp BPF (`[__executable_start, _etext)`)**:
  1. The host BPF program checks `arch` and `nr` first (allowing Linux 5.11+ constant-action allow-bitmap caching for hot untrapped syscalls such as `read`, `write`, `mmap`, `futex`, `pipe`, `epoll`, `fork`, `pthread_create`).
  2. Only trapped syscalls jump to the shared tail that compares `instruction_pointer` against `[g_host_text_lo, g_host_text_hi)` (derived from linker symbols `__executable_start` and `_etext`).
  3. Raw syscalls issued inside `lkernel`'s own `.text` execute directly in the host kernel; guest syscalls outside that range trap with `SECCOMP_RET_TRAP` (`SIGSYS`) into `sigsys_handler` on `lkernel`'s protected `sigaltstack` arena.
  4. Nested guest `seccomp` filters are transparently wrapped with the same host-text `ALLOW` prefix and dry-run in an in-process cBPF VM for trapped syscalls.

### Module Layout

```text
lkernel/
├── lkernel.c              # Thin Unity Build driver (strict topological #include order)
├── lkernel.mk             # Shared build flags & source lists (used by root & standalone Makefile)
├── Makefile               # Standalone zero-Android/zero-JDK build, test, bench, clean
├── include/
│   ├── lk_config.h        # Compile-time feature flag defaults (LKERNEL_ENABLE_*)
│   ├── lk_uapi.h          # Kernel UAPI constants, ABI structs, _Static_assert checks
│   ├── lk_state.h         # Core constants, structs, linker symbols, global runtime state
│   ├── lk_internal.h      # Minimal cross-module forward prototypes
│   └── lk_vinput_proto.h  # Canonical virtual evdev/hidraw wire protocol contract
├── src/
│   ├── lk_arch.c          # x86_64 / aarch64 raw syscalls, icache/TLS, stack pivot, _start
│   ├── lk_base.c          # Freestanding libc, fmt_u64/fmt_proc_fd, scratch pool
│   ├── lk_nix_cache.c     # Lock-free 2-way seqlock cache for read-only /nix/store paths
│   ├── lk_vinput.c        # Virtual /dev/input/event*, /dev/hidraw*, uevent fallback
│   ├── lk_path.c          # Virtual rootfs, -b bind mounts, symlink-jailing resolver
│   ├── lk_procfs.c        # Unified lk_maps_iter() /proc/self/maps parser & /proc,/sys fallbacks
│   ├── lk_netlink.c       # Android SELinux AF_NETLINK RTM_GETLINK synthetic fallback
│   ├── lk_cred.c          # Fake-root virtual credentials, stat/SCM_CREDENTIALS/SO_PEERCRED
│   ├── lk_sysv.c          # Userspace SysV shm*/sem* IPC emulation
│   ├── lk_seccomp.c       # Host BPF compiler, nested guest cBPF VM, SIGSYS forwarding
│   ├── lk_execmod.c       # Android SELinux mprotect(PROT_EXEC) atomic mremap fallback
│   ├── lk_binfmt.c        # Foreign ELF binfmt (e.g. box64) & Chromium --no-sandbox hook
│   ├── lk_elf.c           # In-process ELF64 & #! loader, dethread, auxv, comm/cmdline stealth
│   ├── lk_dispatch_fs.c   # Path, filesystem, metadata, socket, and ioctl dispatch handlers
│   ├── lk_dispatch.c      # Top-level SIGSYS handler & exec/signal/cred/compat dispatch
│   └── lk_main.c          # Host segment/VA discovery, CLI parsing, env hygiene, c_main
└── test/                  # Modular C regression suite & microbenchmark (run.sh)
```

## Compile-Time Feature Flags

Pass overrides via `EXTRA_CFLAGS="-D..."`:

| Flag | Default | Description |
| :--- | :---: | :--- |
| `LKERNEL_ENABLE_SYSV` | `1` | Userspace SysV `shm*`/`sem*` IPC emulation (`0` compiles stubs returning `-ENOSYS` and omits SysV BPF traps) |
| `LKERNEL_ENABLE_BINFMT` | `1` | Foreign-arch ELF binfmt (`ORONIX_BINFMT_*` / `box64`) and `ORONIX_NO_SANDBOX=1` Chromium hook |
| `LKERNEL_ENABLE_VINPUT` | `1` | Virtual `/dev/input/event*`, `/dev/hidraw*`, and `NETLINK_KOBJECT_UEVENT` subsystem |
| `LKERNEL_ENABLE_TEST_HOOKS` | `1` | Enables `ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1` test hook (disabled in Android NDK builds) |

## Standalone Build, Test & Benchmark

Requires only `gcc` (or `clang`) with `-static-pie`, `binutils` (`readelf`), and `make`:

```bash
# Build ./lkernel (with zero-reloc and zero-PT_INTERP verification)
make -C lkernel

# Build with feature flags / strict warnings
make -C lkernel clean && make -C lkernel EXTRA_CFLAGS="-DLKERNEL_ENABLE_VINPUT=0 -Werror"

# Run full regression suite (or a single suite: fs, proc, sig, sysv, execmod, android, vinput)
make -C lkernel test
make -C lkernel test SUITE=fs

# Run microbenchmark (supports --markdown / --json via BENCH_ARGS)
make -C lkernel bench
make -C lkernel bench BENCH_ARGS="--markdown"

# Clean standalone artifacts (lkernel/lkernel and lkernel/build)
make -C lkernel clean
```

## CLI Usage

```bash
./lkernel/lkernel [--no-fake-root] [--user <name>] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

Example:

```bash
./lkernel/lkernel -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/rootfs /bin/sh -l
```
