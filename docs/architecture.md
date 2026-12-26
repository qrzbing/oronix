[← README](../README.md) | English | [简体中文](zh-CN/architecture.md)

# System Architecture

Oronix (`today.honkai.oronix`, `arm64-v8a`, `minSdk=29`, `targetSdk=35`) is built in pure Java 11 and C **without Gradle** (~1.4 MB release APK, zero AndroidX, zero bundled third-party GPU drivers). It pairs an in-process Linux syscall runtime (`janux`) with native Android bridges for Wayland/X11, GPU acceleration, audio, input, and desktop portals.

---

## High-Level Overview

```text
Android UI (Instances / Store / Components & Extensions / Sources / Mirrors / GPU Drivers / Config / Logs / Offline xterm.js)
        │  127.0.0.1 HTTP + WebSocket (random port, 128-bit token & Origin check)
        ▼
LinuxService (foregroundServiceType="specialUse|microphone")
        ├─► TermServer            (local HTTP/WS PTY bridge)
        ├─► CastServer            (experimental Aquicast v1.3: numbered multi-workspaces + 1-to-N zero-copy VR/Niri atlas emitter + on-demand Web client)
        ├─► PulseServer           (libpabridge.so: PulseAudio TCP v21 ↔ AAudio playback + opt-in mic capture)
        ├─► GamepadServer         (libgpbridge.so: virtual /dev/input + uevent + FF_RUMBLE)
        ├─► UsbServer             (opt-in SOCK_SEQPACKET + SCM_RIGHTS broker & live uevent push ↔ zero-network UsbBridge companion → /dev/bus/usb + /sys/bus/usb/devices + /run/user/0/usb.sock, paired with UsbStorageManager hot-plug /mnt/usb mapping & 1-tap Disconnect USB kill-switch)
        ├─► PortalBridge          (per-instance dbus-daemon + xdg-desktop-portal)
        ├─► XwaylandSupervisor    (xwayland-satellite + Xwayland -glamor none -nolisten tcp)
        ├─► WaylandServer         (libwlbridge.so: shared Wayland compositor)
        │       ├─ wl_shm         → ANativeWindow / ASurfaceControl
        │       └─ linux-dmabuf   → Host Vulkan blit (Turnip / PanVK-kbase / System Vulkan Mode 2A) → AHardwareBuffer → ASurfaceControl
        └─► PtyBridge             (libptybridge.so: PTY/pipe + bind mounts → execv libjanux.so)
                ▼
        libjanux.so (freestanding static-pie, zero libc)
                ├─ In-process ELF64 / #! loader (forwards host AT_HWCAP/AT_HWCAP2/AT_CLKTCK)
                ├─ Selective seccomp-bpf (engine .text & hot-path syscalls pass through)
                ├─ Virtual rootfs, layered path fast-paths, static (-b) & dynamic mount tables (bwrap/buildFHSEnv), virtual credentials, SysV IPC emulation
                └─ Guest Linux userspace: Stage-0 Alpine + shared /nix + per-instance glibc runtime
```

---

## Core Subsystems

### In-Process Linux Runtime (`janux`)

`janux` compiles as a freestanding, zero-libc `static-pie` binary (`libjanux.so` on Android, `janux` on Linux hosts) via a single-translation-unit Unity Build (`janux/janux.c`) verified to contain **zero `PT_INTERP`** and **zero `R_AARCH64_*` / `R_X86_64_*` relocations**.

Key mechanisms:

- **In-process ELF64 & `#!` loader**: Maps guest binaries and dynamic linkers directly inside the process while forwarding host `AT_HWCAP`, `AT_HWCAP2`, and `AT_CLKTCK` auxiliary vectors.
- **Selective `seccomp-bpf` (`SECCOMP_RET_TRAP` / `SIGSYS`)**: The BPF filter lets raw syscalls from `janux`'s own `.text` range (`[__executable_start, _etext)`) and hot-path guest syscalls (`read`, `write`, `mmap`, `futex`, `pipe`, `epoll`, `fork`, `pthread_create`, etc.) execute directly in the host Linux kernel (benefiting from Linux 5.11+ constant-action allow-bitmap caching). Only path virtualization, `exec`, credential emulation, and Android sandbox compatibility syscalls trap into `sigsys_handler`.
- **Mounts, virtual namespaces & userspace OverlayFS**:
  - Supports up to 128 static CLI bind mounts (`-b host[:guest[:ro|:rw]]`, with immutable `DMNT_LOCK_RDONLY` on `:ro` binds such as `/run/oronix/gpu:ro` that neither `--ro-root`/`-w` nor guest `MS_REMOUNT`/`mount_setattr` can clear, enforced across `fchmod`/`fchown`/`fsetxattr`/`fremovexattr`/`fstatfs` and `/proc` magic symlinks) plus `--ro-root` / `-w` non-root write protection and a lazy in-process dynamic mount table (up to 512 mounts, `src/jx_mount.c`) covering `mount`, `umount2`, two-stage `pivot_root`, `mount_setattr`, `unshare`, and `clone(CLONE_NEW*)`.
  - Userspace OverlayFS (`src/jx_overlay.c`) implements multi-lower RW/RO `overlay` with atomic workdir copy-up, collision-free `<workdir>/.jx_wh/` whiteouts, and zero-`lseek`-trap merged `getdents64`, paired with zero-`recvfrom`-trap virtual `CLONE_NEWNET` Netlink loopback ACK and Android `SIOCGIFINDEX` fallback — enabling real `bubblewrap` (`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay` / `--unshare-all --seccomp`) and Nix `buildFHSEnv` without kernel user namespaces or root.
- **3-layer path resolution fast-paths**: Combines optimistic leaf `NOFOLLOW` execution (`RP_DEFER_LEAF`), ephemeral `O_PATH` + `d_path` verification (zero hidden FDs), and a cross-process coherent rootfs directory cache (`src/jx_dir_cache.c`), alongside a lock-free `/nix/store` cache (`src/jx_nix_cache.c`).
- **Process identity, IPC, binfmt & Android compatibility**:
  - Virtual credentials (default `fake-root` or per-instance non-root user) and userspace SysV `shm*`/`sem*` emulation.
  - Foreign-arch ELF `binfmt` routing (`ORONIX_BINFMT_*` / Box64) and default `APPIMAGE_EXTRACT_AND_RUN=1` FUSE-less AppImage support.
  - Virtual input bridging (`/dev/input/event*`, `/dev/hidraw*`, `NETLINK_KOBJECT_UEVENT`), virtual USB device bridging (`src/jx_vusb.c` + `include/jx_vusb_proto.h`: patches `/dev/bus/usb/BBB/DDD` 0-byte placeholders into `S_IFCHR | 0660` major `189` nodes, brokers `openat` via `SOCK_SEQPACKET` + `SCM_RIGHTS` with `UsbServer`, and upgrades `NETLINK_KOBJECT_UEVENT` sockets to live `VUSB_OP_SUBSCRIBE_UEVENT` streams patching `recvmsg` `msg_name` + `SCM_CREDENTIALS` `{0,0,0}` with graceful EOF-to-idle fallback for `libudev` / `libusb_hotplug`), and direct `SECCOMP_RET_ALLOW` pass-through for `DMA_HEAP_IOCTL_ALLOC` (`'H'` `nr=0`) so `/dev/dma_heap/*` GPU buffer allocations incur zero `SIGSYS` traps.
  - Kernel process name (`PR_SET_NAME` + `/proc/self/task/<pid>/comm`) and in-place `/proc/<pid>/cmdline` updates across `execve` so `fastfetch`, `ps`, `htop`, and `pgrep` display real guest names and command lines.
  - Android SELinux/Zygote workarounds: `mprotect(PROT_EXEC)` atomic `mremap` fallback, passive `set_robust_list`/`get_robust_list` fallback, cross-process synthetic `/proc/net/tcp[6]` on SELinux `-EACCES` (`src/jx_net_tcp.c`, enabling unmodified `lsof` and Steam IPC auth), scoped Gecko (`mozilla-ipc*`) `/proc/self/fd/<memfd>` `O_RDONLY` reopen fallback (`src/jx_procfs.c`, keeping Firefox ≥ 155 on RAM-backed sealed `memfd` with kernel `F_SEAL_FUTURE_WRITE`/`VM_MAYWRITE` enforcement on Linux ≥ 5.1, plus automatic `-ENOSYS` fallback on unpatched `< 5.1` kernels), and a default `PTRACE_ATTACH`/`PTRACE_SEIZE` `-EPERM` guard against Breakpad deadlocks.

For module-level C internals, memory layouts, and compile-time feature flags (`JANUX_ENABLE_*`), see [`janux/README.md`](../janux/README.md).

### Stage-0 Alpine & Per-Instance Nix glibc Runtime

1. **Stage-0 bootstrap & managed `oronix-packages` base profiles (`desktop` / `cli`)**: Each instance bootstraps from a minimal Alpine 3.21.3 rootfs (with Nix 2.23.3), then builds its managed base directly from `github:Era-Nova/oronix-packages#legacyPackages.<system>.bases.<profile>` without generating per-instance `flake.nix` / `local.nix` files. A two-phase zero-compile builder (`--dry-run` allowlist check → `nix-store -r --option max-jobs 0` → `nix build --max-jobs 1 --offline`) pins the outputs for either **`desktop`** (`runtime` with `dbus`, `xwayland`, `xwayland-satellite`, `fontconfig`, Office-compatible fonts, `glibcLocales`, `glibc.bin`, `tzdata`, `alsa-pulse-plugin`, `nix-ld` + Option A WSI shared libraries in `/run/current-system/sw/share/nix-ld/lib` + `patchelf` for zero-Nix Guest GPU runtime & local `.so`/`.zip` imports; stock `opengl-driver`; `fonts-conf`; and `config-desktop`) or lightweight **`cli`** (`runtime-cli` incl. `unzip`/`patchelf` + `config-cli`). The managed `config-*` output exports `GSETTINGS_BACKEND=keyfile`, `GTK_A11Y=none`, idempotent first-run `~/.config/user-dirs.dirs` (with a `set -eu`-safe fallback in `zz-oronix-nix.sh` for pre-v0.5.7 instances), `xdg/menus/applications.menu`, and automatically sources `/etc/oronix/instance-env.sh` (UI instance `extraEnv`) plus zero-rebuild `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh`. Per-app compatibility recipes (`compat/app-recipes.json`) are externalized in `oronix-packages` with a bundled APK seed and background `ETag` refresh (`AppCompatStore` / `AppCompatLogic`).
2. **Locale & timezone sync**: Guests default to `en_US.UTF-8` (falling back to `C.UTF-8` during bootstrap) and automatically inherit the Android host timezone.
3. **Atomic glibc identity alignment**: `/etc/os-release` (`Oronix Linux`, removing `/etc/alpine-release` and `/usr/lib/os-release`), `/usr/bin/ldd`, and `/bin/sh` are atomically aligned to the Nix glibc runtime while preserving Stage-0 Alpine (`apk`) and BusyBox fallbacks. This ensures editors and toolchains such as VS Code, Zed, `detect-libc`, `rustup`, and `uv` detect a glibc environment instead of Alpine/musl.
4. **Shared `/nix` with per-instance isolation & zero-Nix `/run/oronix/gpu:ro`**: All instances share a single host `/nix` store (`<filesDir>/nix` bind-mounted as `:/nix`) and the zero-Nix immutable Guest GPU pack store (`<filesDir>/gpu-guest` bind-mounted read-only as `:/run/oronix/gpu:ro`, `0555`/`0444` immutable `packs/<packId>/` + atomic `current` symlink), while each instance maintains an isolated rootfs (`<filesDir>/instances/<id>`), profile (`/nix/var/nix/profiles/oronix/<id>/profile`), per-instance GC roots (`/nix/var/nix/gcroots/oronix/<id>/{runtime,opengl-driver,fonts-conf,config}`), and 3-state `guestGpuMode` (`default` / `pinned` + `guestGpuPackId` / `mesa`). Official Guest GPU packs from ECDSA P-256 signed [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) install directly on Android without invoking `nix build` (resolving runtime WSI libraries via Option A `/run/current-system/sw/share/nix-ld/lib`, while local `.so`/`.zip` imports validate ABI via `Elf64InspectLogic` and run `patchelf --page-size 65536` offline only when needed). For `github:` Flake sources and managed `oronix-packages` base installs/updates, `GithubFlakeFetcher` prefetches archive tarballs outside `SharedNixStore.NIX_LOCK` via configured GitHub mirrors (`hk.gh-proxy.org`, `gh-proxy.com`) into shared `/nix/store` (pinning dedicated `nixpkgs-*` / `base-oronix-packages` GC roots atomically) so `nix` evaluates locally with clean direct-fetch fallback. When a custom GitHub Personal Access Token is configured under **Settings → Proxy & GitHub Acceleration**, `GuestFsSync` atomically syncs `extra-access-tokens = github.com=<token>` to `0600` `/etc/nix/oronix-access-tokens.conf` (included via `!include` after `nix.local.conf`), while host HTTP requests attach `Authorization: Bearer` strictly on direct first-party GitHub HTTPS hops (never on mirrors or presigned CDNs).

### Built-In Wayland Compositor & Native Bridges

Oronix ships a zero-dependency pure-C Wayland compositor (`libwlbridge.so`) shared across instances, with decoupled non-blocking GPU/Binder presentation (`g_lock` is never held across GPU, Binder, or blocking calls). Each `xdg_toplevel` maps 1:1 to an Android multitasking window (`WaylandActivity`) or external `WaylandPresentation` surface, and can optionally stream into Aquicast's lazy-`dlopen` EGL/GLES2 `MediaCodec` atlas (`wlgpu_stream.c`).

#### Wayland Protocol Support

| Category | Protocols & Key Capabilities |
| :--- | :--- |
| **Surface & Shell** | `wl_compositor` v6 (`preferred_buffer_scale` / `preferred_buffer_transform`, sound single-rect `wl_surface.set_opaque_region` across `wl_shm`, `dmabuf`, and synchronous subsurfaces), `xdg_wm_base` v3 (unified API 29+ child-`ASurfaceControl` `xdg_popup`), `xdg_wm_dialog_v1` (3-state modal vs. non-modal floating tool panel Z-order), `xdg_activation_v1`, `wl_subcompositor`, `wp_fractional_scale_v1`, `wp_viewporter`, `wp_presentation` v1 (64-bit `CLOCK_MONOTONIC` high-refresh VSync pacing with Mailbox-coordinated `presented`/`discarded` and O(1) idle fast-path), `wl_output` (per-client scale sync & dynamic hot-updates) |
| **GPU** | `zwp_linux_dmabuf_v1` (single-plane `create_immed` with UBWC + async `sync_fd`, unified root + `wl_subsurface` 1-slot non-blocking Mailbox coalescing with `max_busy = 3` and isolated `pick_slot` waits + API 35+ ARR high-refresh voting, Mali `auto` `SysVk`-first selection & Host PanVK lock-free `sync_file` shield, `SysVk` pure-GPU AFBC AHB probe, and physical-size `VK_FILTER_LINEAR` downsample blit via Turnip/PanVK/System Vulkan → `AHardwareBuffer` → `ASurfaceControl`) |
| **Input** | `wl_keyboard` (`O_RDONLY` unlinked XKB keymap for Linux `< 6.7` `MAP_SHARED` compatibility), `wl_touch`, `wl_pointer` (hardware `ASurfaceControl` cursor via `wl_pointer.set_cursor`, opt-in relative trackpad mode, touch-to-pointer fallback, mouse side buttons), `zwp_relative_pointer_manager_v1`, `zwp_pointer_constraints_v1` (Android `requestPointerCapture()` and Aquicast host-coordinated Pointer Lock), `zwp_pointer_gestures_v1` v3 (pinch/swipe), `zwp_tablet_manager_v2` (stylus pressure/tilt/hover, `set_cursor`, palm rejection, barrel/eraser), `zwp_text_input_manager_v3` (IME) |
| **Clipboard & Selection** | `wl_data_device_manager` v3 (focused text/image clipboard & Android → Linux drag-and-drop), `zwp_primary_selection_v1` (middle-click primary selection, isolated from Android clipboard & Box64-gated), opt-in `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` (disabled by default) |

#### Companion Native & Host Bridges

- **`libpabridge.so` (`PulseServer`)**: PulseAudio native TCP v21 (authenticated via 256-byte `0600` cookie) to low-latency Android AAudio playback and opt-in microphone capture (`oronix-source`) bridge with lock-free SPSC ring buffers, a single shared AAudio capture hub fanning out to concurrent recorders, native sample-rate anti-aliased resampling, incremental `peak_detect`, automatic route-change backoff reopen, 3-state `AudioFocus` policies, headphone-unplug soft-ramp muting, and instant kill-switch teardown.
- **`libgpbridge.so` (`GamepadServer`)**: Rootless virtual gamepad bridge exposing up to 16 Android physical controllers as `/dev/input/event*` + `/sys/class/input` + `NETLINK_KOBJECT_UEVENT` with API 31+ `FF_RUMBLE` haptics (sharing wire contract `janux/include/jx_vinput_proto.h`).
- **`libptybridge.so` (`PtyBridge`)**: Spawns guest processes over PTYs/pipes with pre-fork `janux` argv/envp construction (automatically adding `--ro-root` + `-w` whitelists for non-root instances while stripping `:rw` cleanly and never whitelisting `:ro` binds such as `/run/oronix/gpu:ro`, and propagating `<rtDir>/usb-sdl-hid` → `SDL_HINT_HIDAPI_LIBUSB=1`, defaulting to `"0"`), detailed `waitpid` exit reporting, `/proc` child-process counting, NDK `__system_property_get` lookups, and `AF_UNIX SOCK_SEQPACKET` + `SCM_RIGHTS` + non-blocking `sendUnixPacketNoWait` helpers (`listenUnixSeqpacket`, `createWakePipe`, `acceptUnixClient`, `recvUnixPacket`, `sendUnixPacketWithFd`, `sendUnixPacketNoWait`) used by `UsbServer` before `execv` into `libjanux.so`.
- **`libzinkkopper.so`, `libvgbm.so` & `libhardware.so`**: Zero-`DT_NEEDED` guest-side shims (`libzinkkopper.so` for `/run/user/0/wl-dmabuf`-gated Zink/Kopper EGL, `VK_KHR_display` filtering, and Linux `< 6.0` `vkQueuePresentKHR` sync via `/run/user/0/wl-dmabuf-nosync`, automatically restored by `janux` on glibc Wayland+GPU `execve` when stripped by parent runtimes such as VS Code's Extension Host (skipping software-only Lavapipe/`swrast` ICDs); `libvgbm.so` for isolated opt-in Chromium/Electron virtual DRM/GBM over `/dev/dma_heap/system` gated on host linear dmabuf import self-test `/run/user/0/wl-dmabuf-heap`) plus the host-side `libhardware.so` stub (also exporting an unversioned `call_once` → `pthread_once` shim preloaded via `RTLD_GLOBAL` on Android 10 / API 29 for NDK API `>= 30` custom Host ICDs; see [GPU Acceleration](./gpu-acceleration.md)).
- **`PortalBridge`**: Per-instance `dbus-daemon` and `xdg-desktop-portal` (`OpenURI`, Linux-native-first `FileChooser`, and `Settings` v2 serving `org.freedesktop.appearance` + conservative host-backed `org.gnome.desktop.interface`/`a11y` keys with live `SettingChanged` signals) paired with `OronixDocumentsProvider`.
- **`XwaylandSupervisor`**: On-demand rootless `Xwayland` via `xwayland-satellite`, paired with `X11ImeBridge` (CJK/Unicode input) and `X11DndBridge` (`XDND` v5 drops).
- **`CastServer`**: Experimental Aquicast v1.3 Hyprland-style numbered multi-workspace & 1-to-N zero-copy multi-browser / VR spatial window streaming over `MediaCodec` with an on-demand Web client (see [Desktop, External Display & Casting](./desktop-and-casting.md)).
- **`Oronix KeyBridge` (`today.honkai.oronix.keybridge`, optional standalone companion APK in [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard))**: Separate `~42 KB` (release), zero-permission (`0` `INTERNET`, `canRetrieveWindowContent="false"`), pure-Java 11 accessibility companion sharing the frozen 4-file contract (`CompanionPackageVerifier`, `KeyBridgeLogic`, `KeyBridgeProtocol`, `KeyBridgeVerifier`) with Oronix over a compact 60-byte `FLAG_ONEWAY` Binder protocol (`KeyBridgeClient` ↔ `KeyBridgeIpcService` / `KeyBridgeHub`) to reclaim OEM-hijacked desktop shortcuts without adding Accessibility permissions to the main APK (see [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md)).
- **`Oronix UsbBridge` (`today.honkai.oronix.usbbridge`, optional standalone companion APK in [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)) & `UsbStorageManager`**: Separate zero-network, pure-Java 11 USB Host (OTG) companion sharing the frozen 4-file contract (`CompanionPackageVerifier`, `UsbBridgeLogic`, `UsbBridgeProtocol`, `UsbBridgeVerifier`) over a verified Binder v1 IPC channel (`UsbBridgeClient` ↔ `UsbBridgeIpcService` / `UsbBridgeHub`). When opted in under **Settings → USB Devices (UsbBridge)** (off by default with zero threads and zero companion wake), `UsbServer` + `UsbVfsManager` project `/dev/bus/usb/BBB/DDD`, `/sys/bus/usb/devices/<bus>-<dev>` (including raw binary `descriptors` and interface subdirs), `/run/udev/data/c189:*`, `/sys/dev/char/189:*` (coexisting cleanly with `vinput`), and `/run/user/0/usb.sock`, push live kernel-format `NETLINK_KOBJECT_UEVENT` `add`/`change`/`remove` datagrams (`VUSB_OP_SUBSCRIBE_UEVENT`, capped at 16 subscribers/instance, non-blocking sends evicting stalled readers) so unmodified `libusb` / `libudev` hotplug apps (`lsusb`, `fastboot`, `dfu-util`, `openocd`, emulators) react immediately to attach/detach/permission events, and expose an active status badge + 1-tap **Disconnect USB** kill-switch (`ACTION_DISABLE_USB`) in `LinuxService`'s foreground notification that immediately revokes active USB VFS projections, emits `remove` uevents, closes uevent subscribers, and unlinks `/mnt/usb/*` symlinks. An opt-in **Allow SDL HID via libusb (DualSense / Switch Pro)** switch (default OFF to avoid colliding with `GamepadServer`) writes `<rtDir>/usb-sdl-hid` so `PtyBridge` injects `SDL_HINT_HIDAPI_LIBUSB=1` for newly launched apps. Alongside raw USB passthrough, when **Auto-Map Removable USB Storage (`/mnt/usb`)** is enabled and Oronix holds All Files Access (API 30+ `MANAGE_EXTERNAL_STORAGE` / API 29 external storage), `UsbStorageManager` + `UsbStorageLogic` bind host `/storage` at hidden `/mnt/.android-storage` and dynamically project atomic, symlink-only entries under `<no_backup>/usb-storage/<runtimeId>` bound to `/mnt/usb` on Android media broadcasts and USB attach/detach events — allowing Dolphin and Linux file managers to browse removable USB flash drives and SSDs live without restarting running instances.

### Unified Sources, Components Hub & 3-Tier Update Engine

Oronix consolidates package/template sources (`SourcesActivity`), primary mirrors & extra binary caches (`MirrorsActivity`), unified Host+Guest GPU driver management (`TurnipActivity` + `GpuCatalogLogic.planOneTapGpu` + `GuestGpuStore`), and extension/core component updates (`ComponentsActivity` + `UpdateHubStore`) under a strict **3-tier update policy** (`ComponentHubLogic`):

- **Tier 1 (`SILENT_DATA`)**: `compat/app-recipes.json`, ECDSA P-256 (`k1`/`k2`) signed `Era-Nova/oronix-gpu` `catalog/v2/index.json` + `.sig` (with bundled `app/assets/gpu/rules-seed.json` offline matcher and `catalogSeq` anti-rollback), and `presets-index.json` refresh silently via conditional HTTP `ETag` during throttled background checks (12h cooldown, Wi-Fi/unmetered by default, zero UI nags).
- **Tier 2 (`NOTIFY_BINARY`)**: Host app (`oronix`), same-signature companion APKs (`keybridge`, `usbbridge`, reading decentralized single-hop `release-meta/release-manifest.json` with graceful `updates-v1.json` fallback), on-demand `aquicast` Web bundle, Host/Guest GPU drivers (`gpu_driver`), and Nix `managed_base` (`<rootfs>/etc/oronix/base-rev`) check metadata passively without ever auto-downloading binaries. Weak, dismissible update notices appear **only** for already-installed, unskipped components.
- **Tier 3 (`MANUAL_STORE`)**: Nix Package Store updates remain strictly user-initiated.
- **Verified in-app APK installation (`CompanionApkInstaller` + `CompanionPackageVerifier`)**: Companion and self-update installs validate URLs against `https://github.com/Era-Nova/` / `https://raw.githubusercontent.com/Era-Nova/` (with legacy `qrzbing/` compatibility during migration), enforce HTTPS-only non-loopback redirect hops, stream-verify constant-time SHA-256 into an `O_NOFOLLOW` `0700` staging file (64 MiB cap), pre-verify `packageName`, monotonic `versionCode`, and sole-signer SHA-256 certificate equality against the running Oronix APK via `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)`, and commit through Android `PackageInstaller.Session` with explicit-package mutable `PendingIntent` and `RECEIVER_NOT_EXPORTED` on API 33+.

#### Companion Update Manifest Contract (`Era-Nova/oronix-packages` `catalog/updates-v1.json`)

Oronix fetches `https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/catalog/updates-v1.json` (tolerating HTTP 404 gracefully until first published). Copy-ready `schemaVersion: 1` template:

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-26T00:00:00Z",
  "base": {
    "rev": "0123456789abcdef0123456789abcdef01234567",
    "date": "2026-12-26",
    "summary": {
      "en": "Updated managed Desktop & CLI base profiles and glibc runtime defaults",
      "zh-CN": "更新托管 Desktop / CLI 基础底座与 glibc 运行时默认配置"
    }
  },
  "packages": {
    "oronix": {
      "packageName": "today.honkai.oronix",
      "versionCode": 27,
      "versionName": "0.5.10",
      "sha256": "<64-char-lowercase-hex-sha256>",
      "sizeBytes": 1439671,
      "apkUrl": "https://github.com/Era-Nova/oronix/releases/download/v0.5.10/oronix-v0.5.10.apk",
      "releaseUrl": "https://github.com/Era-Nova/oronix/releases/tag/v0.5.10",
      "date": "2026-12-26",
      "summary": {
        "en": "Era-Nova migration & standalone KeyBridge support",
        "zh-CN": "支持 Era-Nova 组织迁移与独立 KeyBridge 仓库"
      }
    },
    "keybridge": {
      "packageName": "today.honkai.oronix.keybridge",
      "versionCode": 27,
      "versionName": "1.0.0",
      "sha256": "<64-char-lowercase-hex-sha256>",
      "sizeBytes": 41757,
      "apkUrl": "https://github.com/Era-Nova/oronix-keyboard/releases/download/v1.0.0/oronix-keybridge-v1.0.0.apk",
      "releaseUrl": "https://github.com/Era-Nova/oronix-keyboard/releases/tag/v1.0.0",
      "minHostVersionCode": 27,
      "protocolVersion": 1,
      "date": "2026-12-26",
      "summary": {
        "en": "Zero-permission accessibility shortcut companion",
        "zh-CN": "零权限无障碍快捷键伴生插件"
      }
    }
  }
}
```

> [!IMPORTANT]
> **Post-Cachix atomic CI publishing invariant**: CI in `Era-Nova/oronix-packages` must build and push all `bases.{desktop,cli}` outputs to Cachix/Attic **before** updating `base.rev` in `catalog/updates-v1.json` (and publish release APKs before bumping `packages.*` entries), ensuring mobile clients running `--max-jobs 0` never observe an uncached `base.rev` or broken `apkUrl`.

### Lightweight i18n Pipeline

Translations live as modular per-domain JSON files under [`app/i18n/`](../app/i18n/) (`<bcp47-tag>/{_meta,<module>}.json`). At build time, [`tools/I18nCompiler.java`](../tools/I18nCompiler.java) validates keys and `printf` format specifiers against `en/` and emits `S.java` plus DEFLATE-compressed, line-indexed asset tables under `assets/i18n/` (~20 KB per language, zero `classes.dex` or `resources.arsc` growth). See [`app/i18n/README.md`](../app/i18n/README.md) to add or update a language.

---

## Repository Layout

| Path | Description |
| :--- | :--- |
| [`janux/`](../janux/) | Self-contained, zero-Android freestanding `static-pie` Linux runtime ([README](../janux/README.md)): Unity Build driver `janux.c`, headers `include/jx_*.h` (including `jx_vinput_proto.h` & `jx_vusb_proto.h`), modular subsystems `src/jx_*.c`, shared `janux.mk`, and standalone `Makefile` |
| [`app/jni/`](../app/jni/) | Android native bridges organized into 5 subsystems: [`wayland/`](../app/jni/wayland/) (modular Wayland compositor `wlbridge.c`, `wl_*.c`), [`gpu/`](../app/jni/gpu/) (multi-backend Host Vulkan/`ASurfaceControl` presenter `wlgpu_*.c`, `zinkkopper.c` & `vgbm.c` guest shims, `hwstub.c`), [`audio/`](../app/jni/audio/) (PulseAudio → AAudio bridge `pabridge.c`, `pa_*.c`), [`pty/`](../app/jni/pty/) (`ptybridge.c`), and [`gamepad/`](../app/jni/gamepad/) (`gpbridge.c`, sharing `janux/include/jx_vinput_proto.h`) |
| [`app/java/today/honkai/oronix/`](../app/java/today/honkai/oronix/) | Modular Android app layer (pure Java 11, no AndroidX/Compose): root Manifest/JNI/i18n anchors (`OronixApp`, `MainActivity`, `LinuxService`, `WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer`, `I18n`, …) plus 13 domain subpackages (`core/`, `distro/`, `store/`, `template/`, `gpu/`, `platform/`, `portal/`, `x11/`, `input/`, `display/`, `desktop/`, `usb/`, `ui/`) |
| [`wm/oronix-wm-niri/`](../wm/oronix-wm-niri/) | Reference external Linux desktop WM (`oronix-wm-niri`) speaking `oronix-wm-v1` over `/run/user/0/oronix-wm.sock`, launched as an `X-Oronix-Desktop-WM=true` desktop app inside any instance |
| [`app/i18n/`](../app/i18n/) | Modular per-language JSON translations (`en/`, `zh-CN/`, each split into `_meta.json` + 9 domain files, and contributor guide [`app/i18n/README.md`](../app/i18n/README.md)) |
| [`tools/I18nCompiler.java`](../tools/I18nCompiler.java) | Zero-dependency JDK 11 compiler validating translations and emitting `S.java` + compressed `assets/i18n/` tables |
| [`tools/check-arch.sh`](../tools/check-arch.sh) | Zero-dependency static architecture boundary gate enforcing all 8 checks: subpackage consistency, root anchors, `core/` and `store/` isolation, pure-JVM zero-Android boundaries, zero AndroidX/legacy widgets, manifest/accessibility hygiene, and agent-doc budgets/liveness ([`tools/check-agents.py`](../tools/check-agents.py)) |
| [`app/assets/`](../app/assets/) | Bundled offline seeds: [`compat/app-recipes.json`](../app/assets/compat/app-recipes.json) (app compatibility rules), [`gpu/rules-seed.json`](../app/assets/gpu/rules-seed.json) (Catalog v2 GPU device-matching rules), `presets-index.json` (10 official presets), and `store-featured.json` (curated Store catalog) |
| [`app/assets/term/`](../app/assets/term/) | Offline `xterm.js` 5.5.0 frontend assets |
| [`app/test/`](../app/test/) | 24 host-side C test suites (`wl_pointer_constraints`, `wl_glock_decouple`, `wl_input_gestures`, `wl_xdg_dialog`, `wl_hud`, `wl_clipboard`, `wl_primary_selection`, `wl_cursor`, `wl_external_display`, `wl_tablet_cursor`, `wl_stream`, `wl_log`, `wl_opaque_region`, `wl_desktop_proto`, `wl_desktop_sink`, `wl_wm_ipc`, `wl_protocol_conformance`, `wlgpu_sc`, `wlgpu_vk_mode`, `zinkkopper`, `vgbm`, `pabridge_latency`, `ptybridge`, `gpbridge`) and 48 pure-JVM Java unit tests under [`app/test/today/honkai/oronix/`](../app/test/today/honkai/oronix/) mirroring the app subpackages |
| [`janux/test/`](../janux/test/) | Modular `x86_64` / `aarch64` C regression test suite and microbenchmark (`janux/test/run.sh`) for `janux` |
| [`AGENTS.md`](../AGENTS.md) & [`.agents/maps/`](../.agents/maps/) | Concise contributor & AI guide (`<= 16 KiB`, plus [`CLAUDE.md`](../CLAUDE.md) pointer) routing on demand to 12 subsystem domain maps covering package boundaries, `PURE_JVM_FILES`, lock ordering, Nix invariants, and native `.so` ELF invariants |
| [`Makefile`](../Makefile) | Gradle-free build for host `janux`, tests, `arm64-v8a` native `.so` libraries, and main APK (`build/oronix.apk`) packaging/signing |

For package-level architectural invariants (`PURE_JVM_FILES`, lock-ordering rules, and native ELF verification checks), see [`AGENTS.md`](../AGENTS.md) and its on-demand domain maps under [`.agents/maps/`](../.agents/maps/). For build and test instructions, see [Building from Source & Testing](./building.md).
