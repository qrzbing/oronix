[← README](../README.md) | English | [简体中文](zh-CN/security-and-limitations.md)

# Security, Compatibility & Known Limitations

This document describes Oronix's security boundaries, configurable sandbox/clipboard toggles, Aquicast network precautions, and known runtime and platform limitations.

---

## Security Model Overview

Oronix runs entirely inside Android's standard unprivileged `untrusted_app` sandbox — it requires **no root privileges** and has **no access to other applications' private data**. Within the app, host bridges enforce defense-in-depth defaults:

- **Loopback-only local servers**:
  - `TermServer` binds `127.0.0.1` on an ephemeral port, authenticates with a 128-bit random token, rejects duplicate `Origin` headers, and validates WebSocket `Origin` (rejecting `"null"` and cross-origin requests).
  - `CastServer` (Aquicast) is **disabled by default** and binds `127.0.0.1` when enabled, using URL `#token=` authentication paired with constant-time `client_hello.auth`, strict WebSocket `Origin` validation, and `Authorization: Bearer <token>` on HTTP side-channels (`/drop`, `/clip/image`).
- **Authenticated audio bridge**: `PulseServer` authenticates PulseAudio TCP connections using a 256-byte `0600` random cookie, and keeps microphone capture (`oronix-source`) **disabled by default** (requiring both opt-in and runtime `RECORD_AUDIO` permission, with a notification status badge + one-tap **Disable Mic** kill-switch).
- **Symlink-safe file sharing & `.ssh` protection**: `OronixDocumentsProvider` and `PortalOpenUri` (`OpenFile`) enforce `S_ISREG` and `O_NOFOLLOW` checks to prevent symlink escapes and block `.ssh` exposure. Per-instance shared `~/.ssh` is stored in a `0700` host-private directory excluded from Android backup and SAF.
- **Hardened HTTP redirects & verified Flake mirror prefetching**: `HttpClient` validates every redirect hop via `MirrorLogic.validateHttpRedirect()` to block `https:// → http://` downgrades and non-loopback → loopback/unspecified SSRF redirects; host-side `GithubFlakeFetcher` enforces a 64 MiB tarball cap, canonical non-symlink containment for `<rootfs>/tmp` and unpacked `/nix/store` trees, explicit commit-SHA verification, and `narHash` pinning.
- **Scoped custom GitHub token isolation**: Optional GitHub Personal Access Tokens configured under **Settings → Proxy & GitHub Acceleration** are stored in private `oronix_secrets` preferences excluded from Android cloud backup and device transfer (`backup_rules.xml` / `data_extraction_rules.xml`), synced atomically via `O_NOFOLLOW` to `0600` `/etc/nix/oronix-access-tokens.conf` (kept separate from `nix.conf` so it is never displayed in the config editor), and attached on host HTTP requests **only** on per-hop verified direct HTTPS default-port first-party GitHub hosts (`api.github.com`, `github.com`, `codeload.github.com`, `raw.githubusercontent.com`, `gist.githubusercontent.com`) — never to public/custom mirrors, cleartext HTTP, or presigned CDN hosts (`objects.githubusercontent.com`, `release-assets.githubusercontent.com`). Diagnostics reports output only `GitHub Auth: PAT configured / none` and automatically redact Nix `(extra-)?access-tokens=` lines and literal `gh[pousr]_*` / `github_pat_*` tokens.
- **Verified in-app companion & self-update APK installer (`REQUEST_INSTALL_PACKAGES`)**: Downloads from `catalog/updates-v1.json` in **Settings → Components & Extensions** strictly enforce official `https://github.com/Era-Nova/` and `https://raw.githubusercontent.com/Era-Nova/` URL allowlists (with legacy `qrzbing/` compatibility during migration), HTTPS-only non-loopback candidate and redirect-hop validation (`MirrorLogic.validateHttpRedirect`), streaming constant-time SHA-256 verification and a 64 MiB cap into a private `0700` `O_NOFOLLOW` staging file, and pre-install archive verification (`getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)`) rejecting multi-signer APKs and asserting exact `packageName`, monotonic `versionCode` (blocking host self-downgrade), and sole-signer SHA-256 certificate equality against the running Oronix APK (`CompanionPackageVerifier`) before streaming into `PackageInstaller.Session` with an explicit-package mutable `PendingIntent`, `RECEIVER_NOT_EXPORTED` on API 33+, `abandonSession()` on failure, and guaranteed temp cleanup in `finally`.
- **Portable JSON config import & third-party template isolation**: Portable config exports strictly exclude secrets (`github_token`), GPU circuit-breaker state, `/nix` blobs, and `$HOME` personal files (and Share Mode also strips proxy settings, host bind mounts, and custom `vkIcd`). Every config import and third-party preset enforces HTTPS-only SSRF/userinfo validation on URLs, hard-blocks dangerous environment variables (`LD_PRELOAD`, `PATH`, `ORONIX_*`, etc. — also enforced on hot-updated `compat/app-recipes.json`), never overwrites existing instance rootfs, and presents a transparent security review with sensitive items (`customApps`, `extraEnv`/`extraArgs`, network/mirrors/sources, host bind mounts) expanded verbatim and **unchecked by default**. Custom third-party template sources (`<sourceId>:<rawId>` anti-shadowing IDs) are excluded from Quick Start, unconditionally disable local builds (`allowLocalBuild = false`), and never qualify for green-light auto-install.
- **Signed GPU Driver Catalog v2, immutable `/run/oronix/gpu:ro` & closed GPU env allowlist**: `TurnipRepo` + `GpuCatalogLogic` verify `Era-Nova/oronix-gpu`'s `catalog/v2/index.json` + `.sig` against pinned ECDSA P-256 keys (`k1`/`k2`) enforcing canonical Base64 and canonical ASN.1 DER signatures plus monotonic `catalogSeq` anti-rollback (with un-memoized disk ECDSA re-verification on HTTP 304 and `Accept-Encoding: identity` for `.sig`). Pack downloads strictly enforce `https://github.com/Era-Nova/oronix-gpu/releases/download/`, streaming SHA-256 verification, hardened ZIP containment (rejecting path traversal, multi-disk archives, and ZIP64 size/offset spoofing), and `Elf64InspectLogic` ABI/page-alignment validation before committing immutable `0555`/`0444` directories mounted read-only at `/run/oronix/gpu:ro`. Channel/pack quirk environment variables are filtered through a closed safe allowlist (`TU_*`, `FD_*`, `IR3_*`, `PAN_*`, `PANVK_*`, `PANFROST_*`, `RADV_*`, `MESA_VK_*`, `MESA_SHADER_*`, `ZINK_*`, `DRI_*`, and `VK_LOADER_DEBUG`, with strict shell-metacharacter-free values) — never allowing `LD_PRELOAD`, `PATH`, or `ORONIX_*`.
- **Non-root read-only rootfs (`--ro-root`) & immutable `:ro` bind containment (`DMNT_LOCK_RDONLY`)**: Non-root instances (`fakeRoot = false`, the default for new instances and desktop presets such as WPS Office) automatically spawn `janux` with `--ro-root` and an explicit writable whitelist (`-w /tmp`, `-w /var/tmp`, `-w /run/user/0`, `-w /home/<user>`, `-w /mnt`, plus non-system custom user bind mounts — never whitelisting `:ro` binds). Additionally, CLI `-b host:guest:ro` binds (such as `/run/oronix/gpu:ro`) carry `DMNT_LOCK_RDONLY`, blocking guest `MS_REMOUNT`/`mount_setattr` attempts to clear `RDONLY` (`-EPERM`), enforcing `-EROFS` across `fchmod`/`fchown`/`fsetxattr`/`fremovexattr` and `/proc/(self|thread-self|<pid>)[/task/<tid>]/(fd|cwd|root|map_files|exe)` magic symlinks, and patching `ST_RDONLY` on `statfs`/`fstatfs`. Writes to `/`, `/etc`, `/usr`, `/var` (outside `/var/tmp`), `/opt`, `/root`, shared `/nix`, and `/run/oronix/gpu` fail with `-EROFS`, preventing regular desktop apps from polluting rootfs or mutating host-managed packs while Oronix's internal package/base maintenance (`GuestCommandRunner`) and explicit fake-root instances retain write access to rootfs (while `:ro` binds remain immutable). Note that this is an in-process write-protection boundary (not a kernel-enforced security sandbox against hostile native code).
- **Scoped clipboard exposure**: `zwp_primary_selection_v1` (middle-click selection) is strictly isolated from Android's system clipboard, and global Wayland data-control protocols (`ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`) are disabled by default.
- **Zero-accessibility main APK & optional UID-isolated KeyBridge / UsbBridge companions**: The main APK declares **zero `BIND_ACCESSIBILITY_SERVICE`** and zero USB Host permissions. Users who want OS-level interception of `Super/Win` or `Alt+Tab` on OEM tablets can optionally install the separate `~42 KB` (release) `today.honkai.oronix.keybridge` companion APK ([`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)), which declares **zero permissions** (no `INTERNET`), sets `canRetrieveWindowContent="false"`, verifies mutual UID + symmetric SHA-256 signing certificates on every Binder call, enforces a companion-owned maximum-scope ceiling (defaulting to `System Shortcuts`), blocks interception on lock screens / screen-off and for 27 permanent system keys, and downgrades `All Hardware Keys` in split-screen. Likewise, users who need Android USB Host (OTG) passthrough into Linux (`libusb`, `fastboot`, `dfu-util`, `openocd`) can opt in to **Settings → USB Devices (UsbBridge)** (off by default with zero threads and zero companion wake) paired with the standalone zero-network `today.honkai.oronix.usbbridge` companion APK ([`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)), which enforces mutual exclusive-UID + single-signer SHA-256 verification before reading any Parcel byte, a companion-owned policy ceiling (`Off` / `Ask per device` / `Allow on attach`), and explicit per-device Android `UsbManager` permission grants before handing off a `usbdevfs` file descriptor.

---

## Compatibility & Security Toggles

Under **Settings → Rendering & Compatibility** (in the **Compatibility & Security** section), three toggles control nested sandbox and clipboard isolation. The first two are **enabled by default** and can be overridden per instance or per app; the third is **disabled by default**.

### 1. Disable Glycin Image Sandbox (Default: On)

- **Mechanism**: Exports `GLYCIN_DISABLE_SANDBOX=i-know-the-risks`.
- **Why it exists**: `gdk-pixbuf2 2.44+` invokes `bwrap --unshare-all --seccomp` via `glycin` to isolate image decoders. Although `janux` now supports `bwrap --unshare-all --seccomp` in-process (for compatibility, without kernel network isolation), keeping this toggle enabled skips per-image `bwrap` startup overhead for faster GTK4/Firefox icon loading while decoders still run in a separate helper subprocess.

### 2. Disable Browser / Electron Sandbox (Default: On)

- **Mechanism**: Applies `--no-sandbox`, `ELECTRON_DISABLE_SANDBOX=1`, and `MOZ_DISABLE_*_SANDBOX=1`.
- **Why it exists**: `janux` shares the process-wide `seccomp` filter and `SIGSYS` handler with the guest, so nested browser/Electron sandboxes conflict with it and crash child processes.

> [!WARNING]
> **Security impact:** Everything remains inside Android's `untrusted_app` sandbox (no root access, no access to other apps' private data), **but if a malicious webpage or extension compromises a renderer/decoder process, it gains full access to Oronix's app data** — including all instances' rootfs, stored SSH/Git credentials, and the Wayland clipboard.

**Hardening recommendations when this toggle is enabled:**

- Do **not** grant **All Files Access** (`MANAGE_EXTERNAL_STORAGE`, under **Settings → Permissions & Background**), or restrict bind mounts (e.g., `# none` or a single working directory).
- Prefer a native Android browser for untrusted web browsing.

### 3. CLI Clipboard Access (Default: Off)

- **Scope**: CLI utilities such as `wl-copy` and `wl-paste`.
- **Behavior**: Controls whether the shared Wayland compositor advertises `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`. Keeping it off prevents unfocused background processes across instances from silently reading the global/Android clipboard, while leaving normal focused GUI copy/paste (`wl_data_device`) unaffected.

---

## Aquicast Network Security

Aquicast (experimental multi-window & VR browser streaming; see [Desktop, External Display & Casting](./desktop-and-casting.md)) follows a least-privilege network posture:

- **Off by default**: Zero background threads, zero encoder or EGL overhead when disabled, and `MediaCodec`/EGL stay closed when zero windows are open.
- **Loopback by default**: Binds `127.0.0.1` only (for local browser, USB `adb forward`, or a user-managed HTTPS reverse proxy).
- **Opt-in LAN / USB tethering direct mode**: Uses **unencrypted HTTP** and should only be enabled on trusted local networks.
- **Restricted remote app launching**: LAN remote app launch stays disabled unless separately opted in. Even when allowed, remote launching is restricted to a closed `AppCatalog` allowlist of visible non-terminal GUI apps in already-running instances (with rate limiting, audit logging, and an on-device Toast).
- **On-demand verified Web client**: Zero web HTML is bundled inside the APK. The Web client is downloaded on demand from [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast) (protocol v1, mandatory SHA-256 verification) and cached offline in app storage.
- **Visibility & kill-switch**: Active casting displays a Home status / LAN warning banner and a foreground notification kill-switch that immediately stops streaming and disconnects all clients.

---

## Known Limitations

### GPU Coverage

- Hardware acceleration supports **Qualcomm Adreno** (`/dev/kgsl-3d0`, stable Turnip) and **experimental ARM Mali v6–v14 & Huawei Kirin 990 / Mali-G76 Bifrost v7** (`/dev/mali0`, MediaTek Dimensity / Xiaomi XRing O1 / Kirin 990 via signed [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) `panvk/universal` & `panvk/kirin990` + Android System Vulkan Mode 2A; `auto` mode prefers Android `SysVk` over Host PanVK on Mali, and Host PanVK avoids `vkImportSemaphoreFdKHR(SYNC_FD)` to shield the Android host from upstream `panvk-kbase` `sync_file` FD leaks, while zero-Nix `/run/oronix/gpu:ro` Guest packs require Option A WSI sentinel libraries from `bases.desktop` — update older instances via 1-tap **Update Base** in **Settings → GPU Drivers** — and open upstream Mali CSF `0xc1`/`0x88` faults such as `#73` can still affect some Vulkan/Zink workloads and can be bypassed per app with software OpenGL or by disabling Zink). Mali-G2 v15 (XRing O3), PowerVR, Huawei Maleoon, and Samsung Xclipse fall back to `wl_shm` CPU rendering. See [GPU Acceleration](./gpu-acceleration.md).
- **Linux `< 6.0` Vulkan present sync & Android 10 Host ICD compatibility**: Kernels lacking `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` (Android 10–13 / Linux 4.19–5.15) cannot attach cross-process `dma_resv` fences on KGSL/Mali dmabufs. Oronix probes support once at compositor startup (`wlgpu_init_target()`, falling back to `uname() < 6.0` when `/dev/dma_heap/system` is absent) and writes `/run/user/0/wl-dmabuf-nosync` so `libzinkkopper.so` serializes `vkQueueWaitIdle` before `vkQueuePresentKHR` (zero per-frame overhead on Linux `>= 6.0`; escape hatch `ORONIX_DISABLE_PRESENT_SYNC=1`). On Android 10 (API 29), `libhardware.so` exports an unversioned `call_once` → `pthread_once` shim (preloaded with `RTLD_GLOBAL` only on API `< 30`) so Host Vulkan ICDs compiled against NDK API `>= 30` can resolve `call_once@LIBC_R`, while Zink and Oronix-managed Guest Vulkan ICD pinning stay gated on `/run/user/0/wl-dmabuf` for clean `wl_shm`/`lavapipe` fallback when no Host GPU is active.
- **Experimental Chromium / Electron virtual DRM/GBM (`libvgbm.so`, off by default)**: Opt-in under **Settings → Rendering & Compatibility**, strictly isolated from global `LD_PRELOAD` (only injected into Electron/Chromium Wayland apps or manually via `oronix-vgbm <app>`, stripped from inherited login shells, and inert for `ELECTRON_RUN_AS_NODE=1` and non-Electron helper binaries; `janux`'s `LD_PRELOAD` restoration for stripped IDE/debugger child processes restores only `/run/user/0/libzinkkopper.so`, never `libvgbm.so`, and can be disabled per process with `ORONIX_DISABLE_ZINK_SHIM=1`). Requires host startup `dma_heap` linear dmabuf import self-test (`/run/user/0/wl-dmabuf-heap`); allocates `DRM_FORMAT_MOD_LINEAR` only (no UBWC) and cannot intercept prebuilt binaries that statically link `minigbm` (disable per app with `ORONIX_DISABLE_VGBM=1`).

### Background Survival

- `LinuxService` declares `foregroundServiceType="specialUse|microphone"` (least-privilege dynamic typing: attaching `MICROPHONE` only when microphone capture is explicitly enabled and permitted, and `SPECIAL_USE` / `NONE` otherwise), but OEM battery optimization / Doze, vendor task/resource managers (such as Honor MagicOS / Huawei EMUI `iAware` and Xiaomi HyperOS / MIUI `MiResMonitor` / `Millet`), and `lmkd` can still kill background sessions.
- Exclude `today.honkai.oronix` from battery optimization (via **Settings → Permissions & Background → Battery Optimization** or `adb shell dumpsys deviceidle whitelist +today.honkai.oronix`) and use **Settings → Permissions & Background → Android 12+ Phantom Process Limit** (**Background & Process Restrictions** on Android 10–11) for long-running sessions. On Honor MagicOS / Huawei EMUI, also switch **App Launch** to **Manual management** (Auto-launch, Secondary launch, Run in background) and swipe down to lock Oronix in Recents; on Xiaomi HyperOS / MIUI, enable **Autostart**, set Battery saver to **No restrictions**, lock Oronix in Recents, and disable **Keep CPU awake** if screen-off background work is unnecessary (to avoid triggering `MiResMonitor:wakelock`). Oronix's post-mortem monitor filters out WebView isolated-process exits (`[ISOLATED NOT NEEDED]`) and classifies Honor/Huawei `iAwareF` and Xiaomi `SwipeUpClean` / `MiResMonitor` / `PowerKeeper` / `Millet` swipe-clean, WakeLock, and background kills with targeted guidance. See [Getting Started](./getting-started.md) for Android 12+ phantom-process guidance.

### janux Runtime

- **Native `arm64-v8a` only (no `x86_64` / ARM translation)**:
  - Official Oronix APKs ship only `arm64-v8a` native binaries, and `janux` (`seccomp-bpf` + `SIGSYS` userspace `exec`) requires a native `aarch64` Linux kernel and 64-bit Android userland.
  - Running the `arm64-v8a` APK inside an `x86_64` Android emulator via binary translation (`libndk_translation` / `libhoudini`) is unsupported; Oronix inspects host kernel `uname().machine`, `SUPPORTED_64_BIT_ABIS`, and the packaged `libjanux.so` ELF64 header to display a Home warning banner and block instance provisioning early.
- **Mounts & namespaces**:
  - Maximum **128** static `-b host[:guest[:ro|:rw]]` CLI bind mounts (with immutable `DMNT_LOCK_RDONLY` on `:ro` binds), **128** `-w` writable-path overrides (with `--ro-root`), and **512** dynamic in-process mounts.
  - Virtual namespaces cover `CLONE_NEWNS`, `CLONE_NEWUSER`, `CLONE_NEWUTS`, `CLONE_NEWIPC`, and `CLONE_NEWCGROUP`, plus compatibility-only in-process `CLONE_NEWPID` and `CLONE_NEWNET` (no real kernel PID isolation, isolated network stack, `veth`, or `iptables`).
  - `unshare(CLONE_NEWTIME)` and kernel filesystems (`ext4`, `fuse`, `squashfs`) return `-EPERM`.
- **Userspace OverlayFS**:
  - Supports up to **32** active mounts, **16** lowers per mount, and **64** merged directory streams.
  - Enforces `redirect_dir=off` (`-EXDEV` on lower/merged directory renames).
  - Does not support cross-layer hard links or device nodes.
  - Sub-directory bind mounts of an overlay bind the resolved underlying layer.
- **Android SELinux / Zygote boundaries**:
  - `PTRACE_ATTACH` / `PTRACE_SEIZE` return `-EPERM` by default to prevent Breakpad `SIGSYS`+`SIGSTOP` deadlocks (`gdb <cmd>` and `strace <cmd>` work directly; attaching to an existing process via `-p` requires `ORONIX_ALLOW_PTRACE_ATTACH=1`).
  - Passive `robust_list` fallback supports up to **4,095** active threads per process without kernel `FUTEX_OWNER_DIED` / `EOWNERDEAD` recovery on ungraceful thread death, and rejects cross-process `get_robust_list`.
  - Synthetic `/proc/net/tcp[6]` fallback activates strictly on SELinux `-EACCES` for up to **512** TCP sockets created under `janux`. `/proc/net/udp`, `/proc/net/unix`, and other restricted `/proc`/`/sys` nodes remain denied; system-wide CPU/load/IO/sensors are unavailable without root; and `hidepid` hides other UIDs.
  - Android SELinux (Android 10–17) denies `open("/proc/self/fd/<memfd>", O_RDONLY)` on `appdomain_tmpfs:file` / `memfd_file`, which breaks Firefox ≥ 155 IPC shared-memory seal validation (Mozilla Bug 2045119). On kernels supporting `F_SEAL_FUTURE_WRITE` (Linux ≥ 5.1 and AOSP-backported 4.14/4.19), `janux` resolves this with a strictly scoped, zero-TOCTOU dup-first-then-validate fallback limited to own-process `"/memfd:mozilla-ipc"` (`' '`/`'-'`) descriptors and an explicit `O_RDONLY` flag allowlist, relying on Firefox's kernel-enforced `F_SEAL_FUTURE_WRITE` (which clears `VM_MAYWRITE` in `shmem_mmap()`) to keep frozen handles read-only while leaving Chromium, Wayland, and other `memfd` callers untouched (`-EACCES`); rare unpatched `< 5.1` kernels automatically fall back to returning `-ENOSYS` for `"mozilla-ipc*"` `memfd_create`. Do **not** manually export `MOZ_SHM_NO_SEALS=1` on Linux ≥ 6.3, as it suppresses `F_SEAL_FUTURE_WRITE` while `MFD_NOEXEC_SEAL` leaves sealing enabled.
  - **Hard links (`linkat` → copy fallback):** Android's `untrusted_app` SELinux policy denies `linkat(2)` with `-EACCES`. `janux` handles this in `host_linkat_or_copy` by copying the file in-kernel via `copy_file_range(2)` (automatically caching `-ENOSYS` and falling back to `read`/`write` on Android `< 14` where Zygote seccomp traps `copy_file_range`). Because the copy produces a distinct inode (`st_nlink=1`), two caveats apply:
    - `git clone --local` fails with exit `128` (`fatal: hardlink different from source`) due to Git's CVE-2022-39253 `st_ino` verification — use **`git clone --no-hardlinks`** (or `file:///...`) for local clones.
    - Hard-link-based package stores (`pnpm`, default `bun`, `uv`) copy files per project instead of deduplicating across projects. For best speed and disk efficiency: set `pnpm config set package-import-method copy`, use `bun install --backend=symlink` (fastest and native-identical `+3.0 MiB`/project disk usage, unless a tool forbids out-of-root symlinks), and **keep `uv` on its default link mode** (forcing `--link-mode=copy` or `bun --backend=copyfile` is slower because it multiplies `SIGSYS` traps). See [Package Manager & `linkat` Benchmarks](./package-manager-benchmarks.md) for measured numbers.
  - **Android 10 (API 29 / Linux 4.9) parent `seccomp` boundaries**: On kernels/ROMs where Android's parent Zygote seccomp blocks `statx(2)` (e.g. `SECCOMP_RET_TRAP` on API 29) and Linux 5.x+ optional syscalls (`pidfd_open`, `close_range`, `epoll_pwait2`, `landlock_*`, etc.), `janux` quietly probes `statx(2)` once after installing its `SIGSYS` handler to short-circuit `statx` directly to `-ENOSYS` (via both BPF `SECCOMP_RET_ERRNO` and `jx_dispatch_fs.c` for stacked parent `RET_TRAP` priority) and silences `-ENOSYS` fallbacks for those optional probe syscalls so guests fall back cleanly to `newfstatat`/POSIX without stderr spam.
  - Nested guest `seccomp` filters are process-wide (not per-thread), and user-space SysV `shm*`/`sem*` has fixed table limits.

### Wayland & X11 GUI

- **Drag-and-drop & scrolling**:
  - Guest-initiated drag-and-drop (`start_drag`, dragging out from Linux to Android or between Linux windows) is not yet supported and cancels immediately.
  - Android → Linux split-screen/multi-window drops copy `content://` files as one-way read-only snapshots under `/run/user/0/dnd` (no live write-back).
  - X11 `XDND` performs drop-time delivery without hover previews.
  - Fling inertia for touch-emulated scrolling is not supported yet.
- **Clipboard**:
  - Host clipboard bridges plain UTF-8 text (up to **1 MiB**) and raster images (up to **16 MiB** via `OronixClipProvider`), excluding rich `text/html` and file URI clips.
  - `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` are disabled by default.
- **X11 IME & modality**:
  - X11 CJK/Unicode input works when committing from the manually opened soft keyboard or a hardware keyboard via the Android IME (no auto-popup or inline preedit; uses 15 ms keymap sync plus 16 ms per-character paced delivery for multi-process XEmbed apps such as WPS Office).
  - `xwayland-satellite` does not currently forward `_NET_WM_STATE_MODAL`.
- **Physical keyboard OEM shortcut interception (zero-accessibility main APK + optional KeyBridge companion)**:
  - Oronix intentionally does **not** declare `BIND_ACCESSIBILITY_SERVICE` in the main APK so touch/everyday users never face Android 13+ sideload restricted-settings friction or OEM security alerts, and system-wide hardware keystrokes from other apps never enter the same Android UID that hosts `--no-sandbox` Linux browsers.
  - While `onKeyPreIme()` recovers chords and remapped keys otherwise swallowed by Android IMEs, OS-level `PhoneWindowManager` grabs on ROMs such as HyperOS, ColorOS, MagicOS, and OneUI (notably `Alt+Tab`, `Super/Win`, and `Alt+F4`) cannot be intercepted by regular non-root apps. You can either use **Settings → Hardware Keyboard & Shortcuts** to switch to non-intercepted host presets (such as ``Alt+` `` or `Ctrl+Alt+Tab`) and remap `Right Alt → Left Super` / `CapsLock → Esc`, or optionally install the separate zero-network **Oronix KeyBridge** companion APK (`today.honkai.oronix.keybridge`, same signing key, isolated UID, `canRetrieveWindowContent="false"`, companion-owned max-scope ceiling, lockscreen/27-key allowlist). Note that early-queued hardware keys (`Power`, firmware `Fn`, some ROMs' `Win+L`) still run ahead of Accessibility, and some banking/anti-cheat apps flag any enabled third-party accessibility service. See [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md).
- **Wayland XKB keymap under Android SELinux**:
  - Because Android SELinux denies reopening `/proc/self/fd/<memfd>` `O_RDONLY` and Linux `< 6.7` rejects `mmap(PROT_READ, MAP_SHARED)` on `F_SEAL_WRITE` + `O_RDWR` memfds (affecting `wl_seat < 7` clients such as Electron 43 and Chromium), `libwlbridge.so` delivers the shared XKB keymap via an unlinked `0400` `O_RDONLY` regular file next to the Wayland socket (falling back to a `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL` memfd when needed).
- **`dmabuf` formats**:
  - Supports single-plane `create_immed` buffers (`XRGB8888`, `ARGB8888`, `XBGR8888`, `ABGR8888`), rejecting v1 async `create`.
- **Aquicast (Experimental)**:
  - Supports up to **4 concurrent browser windows** (`4004 max_clients`) and **4 active visible atlas tiles** sharing a single hardware encoder, with MRU click-to-resume promotion for additional offscreen windows and a `3840×2160@30fps` VPU/thermal guardrail at 4K with `>= 3` visible tiles.
  - Some fixed-size apps may ignore resize `configure` events (aspect-fitted inside their tile with reverse-mapped pointer/touch input).
  - Audio is not streamed over the network (remains on host AAudio).

### Audio, USB & Portals

- **USB passthrough (`UsbBridge`, opt-in) & removable USB storage (`/mnt/usb`)**:
  - Off by default (zero threads, zero Binder wake, no `/dev/bus/usb` or `/mnt/usb` bind mounts). Raw USB passthrough requires the same-signer standalone `Oronix UsbBridge` companion APK and restarting already-running instances after toggling on.
  - Only devices explicitly authorized via Android's `UsbManager` permission dialog can be opened; once USB Bridge is enabled, authorized USB devices are reachable by processes inside instances started with USB Bridge enabled (avoid leaving sensitive hardware tokens authorized while browsing untrusted sites in `--no-sandbox` browsers). While USB Bridge is active on running instances, `LinuxService`'s foreground notification displays the live USB status and a 1-tap **Disconnect USB** kill-switch (`ACTION_DISABLE_USB`) that immediately disables USB Bridge, broadcasts `remove` uevents, wipes `/dev/bus/usb` + sysfs projections, closes uevent subscribers, and unlinks `/mnt/usb/*` symlinks.
  - Bridges userspace `usbdevfs` (`/dev/bus/usb`, `libusb`, `libudev`/`libusb_hotplug` live `NETLINK_KOBJECT_UEVENT` hotplug, `fastboot`, `dfu-util`, `openocd`, `esptool` via `libusb` or userspace serial drivers) — kernel TTY drivers (`/dev/ttyUSB*` / `/dev/ttyACM*`) and raw kernel block devices (`/dev/sd*`) are not created by Android's unprivileged `UsbManager`.
  - **SDL HID via `libusb` (`SDL_HINT_HIDAPI_LIBUSB`)**: Defaults to `"0"` (off) so SDL2/SDL3 apps do not conflict with `GamepadServer`'s virtual evdev bridge; users who need native USB HID access (e.g. DualSense / Switch Pro gyro/haptics in emulators) can opt in under **Settings → USB Devices (UsbBridge) → Allow SDL HID via libusb** (takes effect immediately for newly launched apps via `<rtDir>/usb-sdl-hid`).
  - For USB flash drives and external SSDs, enabling **Auto-Map Removable USB Storage (`/mnt/usb`)** (on by default when USB Bridge is enabled) with Android **All Files Access** projects mounted non-primary removable volumes live into `/mnt/usb` via strict `/storage/<UUID>` validation (rejecting `emulated`/`self`/`enc_emulated`/`persist` and path traversal) and atomic symlink-only synchronization backed by `/mnt/.android-storage` — no instance restart is needed when plugging or ejecting drives, and user bind overrides for `/mnt/usb` are preserved. Because All Files Access grants broad storage access, keep it disabled if running untrusted websites inside `--no-sandbox` Linux browsers.

- **PulseAudio bridge**:
  - Supports PCM playback and **opt-in microphone capture** (`oronix-source`, disabled by default; no AC3/DTS passthrough).
  - Because all running instances share one `PulseServer` and browsers/Electron default to `--no-sandbox`, enabling microphone access exposes `oronix-source` to any running instance (including background processes) until toggled off or stopped via the notification's **Disable Mic** kill-switch. AAudio input hardware is only opened while at least one Linux stream is actively capturing (uncorked), and multiple concurrent Linux recorders share a single AAudio capture hub.
  - Follows Android's system media output routing (on some stock AOSP/Pixel ROMs with wired HDMI audio displays, Android's system output switcher may not expose a built-in speaker toggle). Voice Communication HAL echo cancellation / Bluetooth HFP routing varies across OEM HALs.
- **`OpenURI` portal**:
  - Supports `http`, `https`, `mailto`, `tel`, local `file://` URIs, and D-Bus `UNIX_FD` `OpenFile` inside the instance home directory via `OronixDocumentsProvider`.
  - Paths outside home, symlinks, and `.ssh` are rejected; `OpenDirectory` is not supported.
- **`FileChooser` portal**:
  - Defaults to Linux-native dialogs (built-in toolkit choosers for GTK/Qt/Electron, plus in-container `zenity`/`kdialog` Wayland dialogs for pure-portal apps like Zed).
  - When Android SAF mode is opted in (or neither `zenity` nor `kdialog` is installed), SAF reads use one-way snapshots (with a read-only copy notice) and saves write back on close/move.

### Nix, Packaging & Experimental Windows Stack

- **Bubblewrap & AppImages**:
  - Standard `bwrap` (`--bind`, `--ro-bind`, `--dev`, `--proc`, `--tmpfs`, `--symlink`, `--remount-ro`, `--overlay`, `--tmp-overlay`, `--ro-overlay`, `--unshare-net`, `--unshare-all --seccomp`) and Nix `buildFHSEnv` are supported via `janux`'s in-process dynamic mount & OverlayFS engine, and `APPIMAGE_EXTRACT_AND_RUN=1` is exported by default for Type-2 AppImages.
  - Real kernel FUSE (`/dev/fuse`, e.g., legacy Type-1 ISO AppImages or FUSE mounts) remains unsupported without root.
- **Nix builds & GC roots**:
  - Installs run with `--max-jobs 0` (binary caches only) by default. Packages missing from binary caches require explicit opt-in to build locally, and large compilations are constrained by mobile RAM, thermals, and phantom-process limits.
  - Manual indirect GC roots (e.g., `nix build -o /root/result`) are not protected across instances sharing `/nix`.
- **Experimental Windows stack (`Box64 + Wine + DXVK`)**:
  - Requires Qualcomm Adreno with Turnip/Zink.
  - Box64 0.4.4 omits Wayland `data_control` / `wl_data_source` wrappers, and kernel anti-cheat or certain x86_64 titles are unsupported.

### Host Testing Scope

- `janux/test/run.sh` targets `x86_64` and `aarch64` glibc hosts (pass `--suite <name>` or `--bench`, or run `make -C janux test SUITE=<name>`). See [Building from Source & Testing](./building.md).
