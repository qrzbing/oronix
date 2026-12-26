<!-- owns: janux/, app/jni/pty/ -->
<!-- tests: make test-janux && make test-jni -->

# Janux Runtime & PTY Bridge

Freestanding, zero-libc `static-pie` Linux syscall runtime (`libjanux.so`) paired with the Android JNI spawn/IPC bridge (`libptybridge.so`).

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `janux/janux.c`, `janux/janux.mk`, `janux/Makefile` | Unity Build driver (`#include`-ing all layers in topological order) & build rules |
| `janux/include/` | `jx_config.h`, `jx_uapi.h`, `jx_state.h`, `jx_internal.h`; frozen `jx_vinput_proto.h`, `jx_vusb_proto.h` |
| `janux/src/jx_arch.c`, `janux/src/jx_base.c` | Layer 0: arch raw syscall primitives, freestanding string/mem helpers & scratch pool |
| `janux/src/jx_path.c`, `janux/src/jx_nix_cache.c`, `janux/src/jx_dir_cache.c` | Layer 1: virtual root/bind translation, `/nix` cache & directory entry cache |
| `janux/src/jx_vinput.c`, `janux/src/jx_vusb.c` | Layer 1: guest `/dev/input/event*` + `/dev/hidraw*` & `/dev/bus/usb` interceptors |
| `janux/src/jx_mount.c`, `janux/src/jx_overlay.c`, `janux/src/jx_procfs.c` | Layer 2: dynamic mounts, `DMNT_LOCK_RDONLY`, overlayfs & `/proc`/`/sys` emulation |
| `janux/src/jx_net_tcp.c`, `janux/src/jx_netlink.c`, `janux/src/jx_cred.c` | Layer 2: TCP registry, netlink uevent bridge & fake-root/credential emulation |
| `janux/src/jx_sysv.c`, `janux/src/jx_robust.c` | Layer 2: SysV IPC emulation & futex `robust_list` handling |
| `janux/src/jx_seccomp.c`, `janux/src/jx_execmod.c` | Layer 3: selective seccomp-bpf, nested guest cBPF VM & SELinux `execmod` fallback |
| `janux/src/jx_binfmt.c`, `janux/src/jx_elf.c` | Layer 4: binfmt/Chromium hooks, ELF64/`#!` loader & `maybe_restore_zink_preload()` |
| `janux/src/jx_dispatch_fs.c`, `janux/src/jx_dispatch.c`, `janux/src/jx_main.c` | Layer 5: `SIGSYS` syscall dispatcher (`fs` + core) & CLI entrypoint |
| `app/jni/pty/ptybridge.c`, `app/java/today/honkai/oronix/PtyBridge.java` | Root JNI anchor & `libptybridge.so`: PTY/pipe spawn, `--ro-root`/`-w`, `waitpid`, sysprop & `SCM_RIGHTS` |
| `janux/test/run.sh`, `app/test/ptybridge_test.c` | 10-suite x86_64/arm64 `janux` regression harness (+ `bench.c`) & host `ptybridge` tests |

## 2. Runtime Flow & Contracts

```text
PtyBridge.java -> libptybridge.so (pre-fork argv/envp + --ro-root/-w + PTY/pipes)
  └─► execv(libjanux.so) -> sigaltstack + SIGSYS + selective seccomp-bpf
        └─► jx_elf.c (ELF64 / #! loader) -> Stage-0 Alpine + shared /nix + per-instance glibc
```

### PTY Spawn & Environment Synthesis (`app/jni/pty/ptybridge.c`)

- Pre-fork builds `janux` argv/envp (`MAX_BINDS = 128`, `RESERVED_SYSTEM_BINDS = 24`, `MAX_USER_BINDS = 104`, `MAX_RO_WRITABLES = 128`).
- For `!fakeRoot` instances, auto-emits `--ro-root` + `-w` writable overrides; strips `:rw` cleanly and never emits `-w` for `:ro` binds.
- Writes an async-signal-safe `execve` errno diagnostic to stderr before `_exit(127)` on child exec failure.
- Defaults `GTK_A11Y=none` (`overwrite=0`), reads `<rtDir>/usb-sdl-hid` -> `SDL_HINT_HIDAPI_LIBUSB=1`, and gates GPU env on `/run/user/0/wl-dmabuf`.

### Host Helpers & Runtime ABI Contract

- `libptybridge.so` provides detailed `waitpid`, `/proc` child-process counting, and NDK `__system_property_get` (phantom-process monitor flag).
- Exports Unix `SOCK_SEQPACKET` + `SCM_RIGHTS` (`MSG_CMSG_CLOEXEC`, `RECV_MAX_FDS = 16`, overflow-FD cleanup) and `sendUnixPacketNoWait` for `UsbServer`.
- `MirrorLogic.evaluateRuntimeAbi` + `InstanceProvisioner.runtimeAbiStatus` cross-check `Os.uname().machine`, `Build.SUPPORTED_64_BIT_ABIS`, and `libjanux.so` ELF64 `e_machine` to enforce native `arm64-v8a` only (blocking x86_64 / ARM-translated emulators before provisioning).

## 3. Hard Invariants

### ELF & Unity Build Invariants

- **Single Translation Unit**: all `janux/src/` modules compile via `janux/janux.c` so every raw host syscall lies inside `[__executable_start, _etext)`.
- **Zero relocations & zero interpreter**: `libjanux.so` and host `build/janux` MUST have **0 `R_AARCH64_*` / `R_X86_64_*` relocs** and **0 `PT_INTERP`**.
- **16 KB page alignment**: both `libjanux.so` and `libptybridge.so` link with `-Wl,-z,max-page-size=16384`.
- **Root JNI anchor**: `app/java/today/honkai/oronix/PtyBridge.java` stays pinned in `today.honkai.oronix` (`tools/check-arch.sh` Gate 2).

### Read-Only Bind Containment (`-b host:guest:ro` / `DMNT_LOCK_RDONLY`)

- CLI `:ro` binds (`janux/src/jx_mount.c`, `janux/src/jx_path.c`, `janux/src/jx_dispatch_fs.c`, `janux/src/jx_seccomp.c`) set `DMNT_LOCK_RDONLY`.
- Neither `--ro-root`/`-w` nor guest `MS_REMOUNT` / `mount_setattr` can clear `RDONLY` (always returns `-EPERM`).
- Enforces `-EROFS` on `fchmod`, `fchown`, `fsetxattr`, `fremovexattr` (including `--no-fake-root`) and patches `ST_RDONLY` on `statfs` / `fstatfs`.
- Enforces RO containment across `/proc/(self|thread-self|<pid>)[/task/<tid>]/(fd|cwd|root|map_files|exe)` magic symlinks.
- `janux/src/jx_seccomp.c` traps `setfsuid`/`setfsgid`, `janux/src/jx_elf.c` enforces `!S_ISREG`, `DMNT_NOEXEC`, and `X_OK` across `execve`/`execveat`/`#!`/`binfmt`, and `janux/src/jx_dispatch_fs.c` validates `faccessat2`/`linkat` flags (incl. `AT_SYMLINK_NOFOLLOW`, `AT_EMPTY_PATH` with `:ro`/OverlayFS/SELinux fallback) while `janux/src/jx_path.c` enforces cold-path trailing-slash `-ENOTDIR`.

### Seccomp Fast-Paths & Wire Headers

- **`DMA_HEAP_IOCTL_ALLOC` (`0xc0184800`) exemption**: `janux/src/jx_seccomp.c` routes `'H'` `nr == 0` straight to `SECCOMP_RET_ALLOW`.
- `/dev/dma_heap/*` BO allocations incur zero `SIGSYS` traps while Linux `hidraw` ioctls (`nr = 0x01..0x0d`) stay intercepted.
- Keep `janux/include/jx_vinput_proto.h` and `janux/include/jx_vusb_proto.h` freestanding (`<stdint.h>`/`<stddef.h>` only, zero static pointers).

### `LD_PRELOAD` Restoration (`maybe_restore_zink_preload()`)

- `janux/src/jx_elf.c` restores `/run/user/0/libzinkkopper.so` in `LD_PRELOAD` for glibc dynamic ELFs (`ld-linux*`) when stripped by parent runtimes (e.g. VS Code Extension Host).
- Activates only when `WAYLAND_DISPLAY` + Zink or non-software hardware Vulkan ICD env is active; ignores software-only `lvp_*`/`lvp.*`/`swrast*` ICDs.
- Uses a zero-syscall fast path when already present, honors `ORONIX_DISABLE_ZINK_SHIM=1` (used by `XwaylandSupervisor`), and **never** restores `libvgbm.so`.

## 4. Why & Footguns

### Firefox >= 155 `DupReadOnly()` & `MOZ_SHM_NO_SEALS=1` Trap

- Android SELinux denies `open("/proc/self/fd/<memfd>", O_RDONLY)` (`-EACCES`, Bug 2045119).
- `janux/src/jx_procfs.c` resolves this via a zero-TOCTOU dup-first-then-validate `F_DUPFD[_CLOEXEC]` fallback: strict `O_RDONLY` allowlist, own-process `"/memfd:mozilla-ipc"` `' '`/`'-'`, and `F_SEAL_FUTURE_WRITE` check.
- Falls back cleanly on Linux `< 5.1` (`-ENOSYS` handled in `janux/src/jx_main.c`, `janux/src/jx_seccomp.c`, `janux/src/jx_dispatch.c`).
- **NEVER export `MOZ_SHM_NO_SEALS=1`** alongside it: on Linux `>= 6.3`, `MFD_NOEXEC_SEAL` clears `F_SEAL_SEAL`, causing Firefox `Freeze()` to skip `F_SEAL_FUTURE_WRITE` on the dup'd fd.

### Android 10 (Linux 4.9) `statx(2)` & Optional 5.x+ Syscalls

- `install_seccomp_and_sigsys()` probes host `statx(2)` quietly **after** installing `sigaltstack` + `rt_sigaction(SIGSYS)` under `g_probing_host_syscall`.
- On `-ENOSYS`, `g_statx_nosys` moves `__NR_statx` to fast BPF `SECCOMP_RET_ERRNO | ENOSYS` and short-circuits `case __NR_statx:` in `janux/src/jx_dispatch_fs.c`.
- This covers stacked parent `SECCOMP_RET_TRAP` > `SECCOMP_RET_ERRNO` priority without invoking host `statx` or spamming stderr.
- `janux/src/jx_dispatch.c` returns silent `-ENOSYS` for optional 5.x+ syscalls: `pidfd_open`, `close_range`, `pidfd_send_signal`, `pidfd_getfd`, `process_madvise`, `epoll_pwait2`, `landlock_*`, `memfd_secret`, `futex_waitv`.

### Ubuntu CI `_FORTIFY_SOURCE=3` & ARM64 glibc Test Traps

- `janux/test/run.sh` builds tests with `-O2 -Wall -Wextra -Werror`; Ubuntu CI triggers strictness that default NixOS GCC misses:
- **Never** write `(void)read/write/chdir/ftruncate/chown/getcwd(...)` — GCC ignores `(void)` for `warn_unused_result` under `_FORTIFY_SOURCE` and fails `-Werror=unused-result`. Always check the return value.
- **Never** pass literal `NULL` to `__nonnull` glibc wrappers (`utimensat(fd, NULL, ts, 0)` fails `-Werror=nonnull` on Ubuntu ARM64 glibc); use `futimens(fd, ts)` or `syscall(SYS_utimensat, fd, (const char *)NULL, ts, 0)`.
- On CI failures, inspect **both** x86_64 (`build`/`release`) and ARM64 (`test-janux-arm64`) workflow logs before fixing.

## 5. Verification

```bash
# Full host janux build (asserts 0 relocs & 0 PT_INTERP) + all 10 suites
make test-janux

# Single suite: fs | proc | sig | sysv | execmod | android | vinput | vusb | mount | robind
make -C janux test SUITE=robind
make bench-janux

# Host ptybridge tests (included in make test-jni)
make build/ptybridge_test && ./build/ptybridge_test

# Local Ubuntu CI _FORTIFY_SOURCE=3 smoke-check for touched janux/test/*.c
cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror \
  -Ijanux/test janux/test/t_ro_bind.c -o /tmp/check && rm -f /tmp/check
```

### Suite & Binary Gate Coverage

- Guest/host suites in `janux/test/`: `test_fs_path.c`, `test_mount.c`, `t_ro_bind.c`, `test_proc_cred.c`, `test_sig_seccomp.c`.
- Additional suites: `test_sysv.c`, `test_execmod_elf.c`, `test_android_sim.c`, `t_vusb.c`, `janux/test/test_vinput/vinput_guest_test.c`.
- `make android-bins` enforces 0 `R_AARCH64_*` relocations, 0 `PT_INTERP`, and 16 KB ELF alignment on `libjanux.so` and `libptybridge.so`.
