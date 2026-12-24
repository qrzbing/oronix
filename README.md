# Oronix

English | [简体中文](README_zh.md) | [Sponsor (Afdian)](https://afdian.com/a/qrzbing)

Oronix is an Android application (`today.honkai.oronix`, `arm64-v8a`) for running unmodified Linux CLI and GUI applications (Wayland and rootless X11) on non-rooted Android devices without Termux, `proot`/`ptrace`, or a virtual machine.

It combines an in-process `seccomp-bpf` + `SIGSYS` Linux runtime (`janux`), a built-in Wayland compositor with audio/gamepad/portal/Xwayland bridges, and a multi-instance Nix environment. The APK is built without Gradle (~1.20 MB release APK) and ships with no bundled third-party GPU drivers.

---

## Features

- **In-process Linux runtime (`janux`)**
  - Compiles as a freestanding, zero-libc `static-pie` binary (no `PT_INTERP`, no relocations) with an in-process ELF64 and `#!` loader.
  - Uses selective `seccomp-bpf` (`SECCOMP_RET_TRAP` / `SIGSYS`): hot-path syscalls (`read`, `write`, `mmap`, `futex`, `pipe`, `epoll`, `fork`, `pthread_create`, etc.) pass straight through to the host Linux kernel. Only path virtualization, `exec`, credential emulation, and Android sandbox compatibility syscalls are rewritten in-process.
  - Supports static CLI bind mounts (`-b`, up to 128), an **in-process dynamic mount table, virtual namespace & OverlayFS engine** (`src/jx_mount.c`, `src/jx_overlay.c`, up to 512 mounts: `mount`/`umount2`/two-stage `pivot_root`/`mount_setattr`/`unshare`/`clone(CLONE_NEW*)`, multi-lower RW/RO virtual `overlay` with atomic workdir copy-up, collision-free `<workdir>/.jx_wh/` whiteouts & zero-`lseek`-trap merged `getdents64`, plus zero-`recvfrom`-trap virtual `CLONE_NEWNET` Netlink loopback ACK and Android `SIOCGIFINDEX` fallback — enabling real `bubblewrap` (`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay` / `--unshare-all --seccomp`) and Nix `buildFHSEnv` without kernel user namespaces or root), **3-layer path resolution fast-paths** (optimistic leaf `NOFOLLOW`, ephemeral `O_PATH`+`d_path` verification, and cross-process coherent rootfs directory cache `src/jx_dir_cache.c`), virtual credentials (default `fake-root` or per-instance non-root user), user-space SysV `shm*`/`sem*`, foreign-arch ELF `binfmt` routing (`ORONIX_BINFMT_*` / Box64), virtual input device bridging (`/dev/input/event*`, `/dev/hidraw*`, `NETLINK_KOBJECT_UEVENT`), default `APPIMAGE_EXTRACT_AND_RUN=1` FUSE-less AppImage execution (overridable by the user), kernel process name (`PR_SET_NAME` + `/proc/self/task/<pid>/comm`) and in-place `/proc/<pid>/cmdline` updates across `execve` (so `fastfetch`, `ps`, `htop`, and `pgrep` see real guest names and command lines), SELinux `mprotect(PROT_EXEC)` atomic `mremap` fallback, passive Android Zygote `set_robust_list`/`get_robust_list` fallback, cross-process synthetic `/proc/net/tcp[6]` fallback on SELinux `-EACCES` (`src/jx_net_tcp.c`, enabling unmodified `lsof` / Steam IPC auth), default `PTRACE_ATTACH`/`PTRACE_SEIZE` `-EPERM` guard preventing Breakpad `SIGSYS`+`SIGSTOP` deadlocks (opt-in via `ORONIX_ALLOW_PTRACE_ATTACH=1`), and Android SELinux/Zygote workarounds.
- **Multi-instance Nix environment**
  - Bootstraps from a minimal Alpine 3.21.3 rootfs (with Nix 2.23.3), then builds a per-instance glibc runtime base from `/etc/oronix/flake/flake.nix` (`dbus`, `xwayland`, `xwayland-satellite`, `fontconfig` + Office-compatible `carlito`/`caladea`/`liberation_ttf` fonts and Android small-caps/clock fallback rejection, `glibcLocales`, `glibc.bin`, `tzdata`, `alsa-pulse-plugin`, `nix-ld` + common shared libraries, Mesa/Zink), with `en_US.UTF-8` default guest locale (falling back to `C.UTF-8` during bootstrap) and automatic Android host timezone sync.
  - Aligns guest OS identity (`/etc/os-release` as `Oronix Linux`, removing `/etc/alpine-release` and `/usr/lib/os-release`), `/usr/bin/ldd`, and `/bin/sh` atomically to the Nix glibc runtime (with automatic musl/BusyBox Stage-0 fallbacks) so editors and toolchains (VS Code, Zed, `detect-libc`, `rustup`, `uv`) detect a glibc environment instead of Alpine/musl.
  - All instances share a single `/nix` store while keeping isolated profiles (`/nix/var/nix/profiles/oronix/<id>/profile`) and GC roots (`/nix/var/nix/gcroots/oronix/<id>/`).
- **Internationalization (i18n)**
  - Ships with English and Simplified Chinese and supports in-app manual language switching (**Settings → App Language**, plus Follow System).
  - Translations live as modular per-domain JSON files in [app/i18n/](app/i18n/) (`<lang>/{_meta,<module>}.json`) and compile at build time into DEFLATE-compressed, line-indexed asset tables (~20 KB per language, zero `classes.dex` / `resources.arsc` growth). See [app/i18n/README.md](app/i18n/README.md) to contribute a new language.
- **Nix package store & app launcher**
  - Graphical package browser supporting `nixos-unstable` (pinned to a single rev, updated manually) and custom Flake/NUR sources, with a **zero-wait 6-category curated catalog** (`store/featured.json` bundled offline seed + `ETag` background refresh), **direct-by-attr probe & install** without downloading the full 100k+ index, prebuilt lightweight `store/index.json` indexes with GitHub mirror failover for built-in `Oronix Packages` & `qrzbing/nur-packages`, batch **Update All (N)** for forward upgrades, and mirror presets (NJU, CERNET, TUNA, BFSU, USTC, Official, or custom) with 3-tier domestic binary cache fallback (`primary → backup CN mirror → cache.nixos.org`) and extra substituters (Attic / Cachix).
  - Performs `nix build --dry-run` cache checks and installs with `--max-jobs 0` (zero local compilation) by default, with explicit opt-in for unfree packages or local builds, plus per-source and per-package version rollback.
  - Scans `.desktop` entries, supports home-screen shortcuts, first-run 4-card scenario quick start & official one-click presets powered by [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) (`templates/index.json` with bundled offline seed, size-tier hints, `ETag` hot-refresh, and green-light straight-through install, including **Starter Desktop (`preset-starter`)**, KDE Desktop, GPU Benchmark Demo, Blender + Krita Creative Suite, VSCodium + Zed Dev Workspace, Local Vulkan AI with `llama-cpp-vulkan`, WPS Office 365, experimental ARM64 **Windows Apps via Box64 + Wine + DXVK**, and Minimal), per-instance **Mount shared `~/.ssh`** toggle (`0700` host-private directory excluded from backup/SAF), per-instance private storage vs. shared `/nix` size breakdown & GC reclaim prompts, per-app DPI scaling / window size & virtual resolution / orientation / IME layout & auto-popup / back action / launch recipe / args / environment overrides, centralized logs with **one-tap redacted diagnostics copy/export**, and an offline `xterm.js` terminal.
- **Wayland & rootless X11 GUI**
  - Built-in pure-C Wayland compositor (`libwlbridge.so`) shared across instances. Each `xdg_toplevel` maps 1:1 to an Android multitasking window (`WaylandActivity`) supporting split-screen, freeform windows, Multi-Resume foreground focus stacking (zero false BAL notifications), secondary-display launch targeting (`setLaunchDisplayId`), desktop/XR wide default `<layout>` & ray hover fallback, recents, and per-window viewport sizing / virtual resolution (1:1 centered, aspect-fit HWC hardware upscale, and unmaximized client-chosen size — configurable per app or live-switched from the running tasks dialog), plus rootless **external display `Presentation` projection** (`WaylandPresentation` with zero-reflection DeX / Android 15–16 native desktop auto-yield + 3-state `auto`/`presentation`/`native_desktop` preference + pure-black OLED `TouchpadControllerActivity` with landscape left/right mirrorable vertical ExpressKeys rail, physical mouse `requestPointerCapture()` with 300 ms timeout fuse driving the external `ASurfaceControl` hardware cursor, **Graphics Tablet Mode** for stylus tablets via `GraphicsTabletLogic` & `ExternalStylusController` with Hybrid / Pen-Only lock keeping 2-finger zoom & pan, aspect-ratio-locked active-area framing, `100%`/`75%`/`50%` area scaling, left-handed 180° flip, and dual-source `zwp_tablet_tool_v2.set_cursor` / reticle hardware cursor, horizontal/vertical `Shift`/`Ctrl`/`Alt`/`Super`/`MMB` bar, 4-edge macOS-style floating glass icon Dock with an All Apps Start Menu launcher & dark anchored long-press menu + `Alt+Tab` cycling, silent physical-keyboard direct passthrough available on both single-screen/XR and external displays or on-demand Android CJK IME without resizing the external window, external-screen native Linux file dialogs via zero-deadlock `FileChooser` portal gating, decoupled non-Display-0 VSync & dynamic `wl_output` hot-updates, 4K→`1080p@fit` HWC auto-scaling, and seamless unplug handback to phone).
  - Implements `wl_compositor` v6 (`preferred_buffer_scale` / `preferred_buffer_transform`), `xdg_wm_base` v3 (with unified API 29+ child-`ASurfaceControl` `xdg_popup` rendering), `xdg_wm_dialog_v1` (3-state modal vs. non-modal floating tool panel Z-order), `xdg_activation_v1`, `wl_subcompositor`, bidirectional text & image clipboard (`wl_data_device_manager` / `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` + read-only `OronixClipProvider` with zero-decode PNG passthrough and 16 MiB non-blocking streaming), Linux middle-click primary selection (`zwp_primary_selection_v1` + `ext/zwlr_data_control` interop, strictly isolated from Android's clipboard and Box64-gated), Android → Linux split-screen/multi-window drag-and-drop (files, images, text) over native Wayland (`wl_data_device` v3), `zwp_text_input_manager_v3` IME (with configurable resize/overlay keyboard layout and per-app auto-popup control), `wp_fractional_scale_v1`, `wp_viewporter`, per-client `wl_output.scale` sync, `wl_touch` / `wl_pointer` (with `wl_pointer.set_cursor` hardware `ASurfaceControl` cursor layer, opt-in relative trackpad mode with physical-mm acceleration / 2-finger scroll & pinch with early scroll-to-pinch promotion & atomic `Ctrl+Wheel` fallback for non-gesture clients / tap-drag / right-click / safe 3-finger middle-click, touch-to-pointer fallback, and mouse side back/forward buttons), `zwp_relative_pointer_manager_v1` + `zwp_pointer_constraints_v1` with Android `requestPointerCapture()` (1:1 raw mouse deltas, normalized captured touchpad, `Ctrl+Alt+G` escape), `zwp_pointer_gestures_v1` v3 (Android 14+ trackpad pinch/swipe, virtual trackpad pinch, and emulated two-finger pinch for non-`wl_touch` clients), full numpad XKB (`NumLock`/`Mod2`), `zwp_tablet_manager_v2` stylus input with `zwp_tablet_tool_v2.set_cursor` & hardened palm rejection (pressure, tilt, hover distance, hover/cooldown suppression with 2-finger pinch breakout, API 33+ `FLAG_CANCELED`, barrel buttons, pen/eraser switching including standard tail button & OPPO/OnePlus Pencil double-tap, with `wl_pointer` fallback), optional zero-overhead real-time GPU/FPS HUD (disabled by default), optional collapsible floating modifier & touch/stylus MMB rail (`Ctrl`/`Shift`/`Alt`/`MMB`/`Esc`/`Undo`/`Pad` with C physical/virtual modifier dual-masks and Blender Continuous Grab support; disabled by default), configurable back navigation (dismiss popups first, then `Esc` by default, `XF86Back`, move-to-background, double-back close, or ignore), decoupled non-blocking GPU/Binder presentation, and per-display high refresh rate requests.
  - Runs rootless `Xwayland` via `xwayland-satellite` on demand, paired with an X11 Unicode/CJK input bridge (`X11ImeBridge`) and a host-side `XDND` v5 drag-and-drop bridge (`X11DndBridge`, supporting Android → X11 drops such as WPS).
  - **Aquicast multi-window & VR 1-to-N browser streaming (Experimental)** (**Settings → Aquicast (Experimental)**, off by default with zero thread/encoder/EGL overhead and 0-window idle encoder teardown): streams up to 64 tracked Linux Wayland windows (up to 4 active visible tiles with offscreen `stream_culled` occlusion residency, constant-canvas Niri 1-col / 2-col switching, dynamic browser viewport sizing up to `2560×1440` / `3.69 Mpx` or opt-in 4K for active-cooled XR via `VideoCapabilities` probing & 600 ms resize hysteresis, and 64 px CTU-aligned gutters) via lazy-`dlopen` EGL/GLES2 lock-free `wl_subsurface`/`xdg_popup` compositing into a single shared `MediaCodec` H.264/HEVC encoder (`BT.709`, 0 B-frames, strict 0-FPS idle, zero-copy `offerSharedVideo` fan-out with per-session Drop-to-Next-IDR backpressure). Supports **v1.2 1-to-N multi-browser / VR spatial window fan-out** (`"fanout"`): up to **4 concurrent browser windows** (`4003` per-`clientId` replacement / legacy single-client preemption, `4004 max_clients` cap), heterogeneous HEVC/H.264 codec intersection, MRU 4-slot visible union (`V = ⋃ V_i`) preserving `N=1` zero degradation with a `3840×2160@30fps` thermal guardrail at 4K `|V| >= 3`, per-session focus/key/Pointer Lock/IME isolation, `PortalFileChooser` (`zenity`/`kdialog`) logical parent window attachment so file dialogs open inside their parent VR window, host-coordinated browser Pointer Lock (`zwp_locked_pointer_v1` / `zwp_relative_pointer_v1` with raw `op: "rel"` deltas, coordinate-less locked buttons, `Esc` release, preemption unlock notifications, and lock preservation across seamless encoder reopens), aspect-fit letterbox input reverse-mapping for fixed-size apps, cursor jump protection across portrait↔landscape/scale transitions, per-window CJK IME routing (Wayland `zwp_text_input_v3` + `X11ImeBridge` fallback for streamed X11 apps), browser-to-Linux multi-file drag-and-drop (`POST /drop` for both Wayland and X11), and bidirectional text + raster image clipboard (`POST/GET /clip/image` + `clipboard_img`). The zero-dependency Web client (Niri scrolling Hub with per-tab `↗` pop-out / `+Win` + independent single-window `#win=auto|<id>` spatial panels with `parentWinId` modal stacks & 4/4 click-to-resume pills, `WebCodecs` over `127.0.0.1` / USB `adb forward` / HTTPS reverse proxy, automatic plain-HTTP fMP4/MSE fallback for opt-in trusted LAN / USB tethering direct access, 0-window empty state, and allowlisted GUI app launcher for running instances) is fetched on demand from [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) with protocol-major isolation (`web-v1.json`) and mandatory SHA-256 verification (zero web HTML bundled in APK), paired with a multi-window Home status/LAN-warning banner, notification kill-switch, and non-preempting external-display handoff.
- **Optional GPU acceleration (Qualcomm Adreno)**
  - Supports Vulkan 1.4 (Mesa Turnip over `/dev/kgsl-3d0`) and OpenGL 4.6 / GLES 3.2 (Zink) with zero-copy `zwp_linux_dmabuf_v1` (UBWC + async `sync_fd`, 1-slot Mailbox frame coalescing, and physical-size `VK_FILTER_LINEAR` downsample blit) rendering to `ASurfaceControl`.
  - Decoupled host/guest Turnip management: **Host Turnip (Android Bionic)** downloads from the static `oronix-packages` `drivers/drivers.json` catalog (with mandatory SHA-256 checks, JSON-driven device/SoC/OneUI variant recommendations, 3-state `auto`/`direct`/`custom` GitHub mirror support, content-hashed `0444` storage, ELF validation, `dlopen` crash circuit breaker, and local `.so`/`.zip` import); **Guest Turnip (Linux glibc)** switches atomically via external Flake (`github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>`) pinned to each instance's `opengl-driver` GC root (with one-tap Reset to Stock Mesa), with automatic fallback to `wl_shm` software rendering when unavailable or on crash.
- **Audio, virtual gamepad, portals & reliability defense**
  - Built-in PulseAudio native TCP (v21) to low-latency Android AAudio playback bridge (`libpabridge.so`, lock-free SPSC ring buffer, hardware-aware tiered latency down to 18–25 ms on MMAP `adjust_latency` streams with safe FastMixer/Bluetooth A2DP floors, native sample-rate resampling, automatic stream reopen across system audio output switches, 3-state Android `AudioFocus` policies (`standard`/`duck_only`/`ignore`), and `ACTION_AUDIO_BECOMING_NOISY` headphone-unplug 128-frame soft-ramp mute with one-tap notification restore without pausing AAudio), plus ALSA-to-PulseAudio routing for ALSA-only apps.
  - Rootless **Virtual Gamepad Bridge** (`libgpbridge.so` + `jx_vinput` + `GamepadServer`): exposes up to 16 Android physical gamepads into Linux guests via synthetic `/dev/input/event*`, `/sys/class/input`, and `NETLINK_KOBJECT_UEVENT` hotplug events, with Android 12+ (API 31) `FF_RUMBLE` haptic feedback and deadzone/layout controls under **Settings → Gamepad**.
  - On-demand `dbus-daemon` and minimal `xdg-desktop-portal` (`OpenURI` including zero-permission local home `file://` / `xdg-open` and D-Bus `UNIX_FD` `OpenFile` via `content://`, Linux-native-first `FileChooser` with in-container `zenity`/`kdialog` Wayland dialogs for pure-portal apps like Zed plus opt-in Android SAF mode with read-only copy hints, and light/dark `Settings`), paired with a zero-permission `OronixDocumentsProvider` exposing each instance's home directory to Android Files and SAF pickers (with `O_NOFOLLOW` anti-symlink escape and `.ssh` protection).
  - Built-in reliability & compute guardrails (**Settings → Background & Process Reliability** & Running Tasks dialog): live Android 12+ phantom-process monitor & `/proc` child-process counter, `rc=137` (`SIGKILL`) root-cause triage (phantom process limit vs. `lmkd` OOM vs. battery kill) with copyable API-matched ADB commands, one-tap battery optimization whitelist guidance, opt-in `PARTIAL_WAKE_LOCK` (`Keep CPU awake`, off by default), live free-RAM & API 29+ thermal health indicators, and 4-layer `VK_DRIVER_FILES` / `VK_ICD_FILENAMES` parity across login shells, `ptybridge`, `/etc/vulkan/icd.d/`, and SSH.

---

## Architecture

```text
Android UI (Instances / Store / Sources / Mirrors / Turnip / Config / Logs / Offline xterm.js)
        │  127.0.0.1 HTTP + WebSocket (random port, 128-bit token & Origin check)
        ▼
LinuxService (foregroundServiceType="specialUse")
        ├─► TermServer            (local HTTP/WS PTY bridge)
        ├─► CastServer            (experimental Aquicast v1.2: 1-to-N zero-copy VR/Niri atlas emitter + on-demand Web client)
        ├─► PulseServer           (libpabridge.so: PulseAudio TCP v21 → AAudio)
        ├─► GamepadServer         (libgpbridge.so: virtual /dev/input + uevent + FF_RUMBLE)
        ├─► PortalBridge          (per-instance dbus-daemon + xdg-desktop-portal)
        ├─► XwaylandSupervisor    (xwayland-satellite + Xwayland -glamor none -nolisten tcp)
        ├─► WaylandServer         (libwlbridge.so: shared Wayland compositor)
        │       ├─ wl_shm         → ANativeWindow / ASurfaceControl
        │       └─ linux-dmabuf   → Host Turnip GPU blit → AHardwareBuffer → ASurfaceControl
        └─► PtyBridge             (libptybridge.so: PTY/pipe + bind mounts → execv libjanux.so)
                ▼
        libjanux.so (freestanding static-pie, zero libc)
                ├─ In-process ELF64 / #! loader (forwards host AT_HWCAP/AT_HWCAP2/AT_CLKTCK)
                ├─ Selective seccomp-bpf (engine .text & hot-path syscalls pass through)
                ├─ Virtual rootfs, layered path fast-paths, static (-b) & dynamic mount tables (bwrap/buildFHSEnv), virtual credentials, SysV IPC emulation
                └─ Guest Linux userspace: Stage-0 Alpine + shared /nix + per-instance glibc runtime
```

### Repository Layout

| Path | Description |
| :--- | :--- |
| [janux/](janux/) | Self-contained, zero-Android freestanding `static-pie` Linux runtime ([README](janux/README.md)): Unity Build driver `janux.c`, headers `include/jx_*.h` (including `jx_vinput_proto.h`), modular subsystems `src/jx_*.c`, shared `janux.mk`, and standalone `Makefile` |
| [app/jni/](app/jni/) | Android native bridges organized into 5 subsystems: [wayland/](app/jni/wayland/) (modular Wayland compositor `wlbridge.c`, `wl_*.c`), [gpu/](app/jni/gpu/) (Turnip/ASurfaceControl presenter `wlgpu_*.c`, `zinkkopper.c` preload shim, `hwstub.c`), [audio/](app/jni/audio/) (PulseAudio → AAudio bridge `pabridge.c`, `pa_*.c`), [pty/](app/jni/pty/) (`ptybridge.c`), and [gamepad/](app/jni/gamepad/) (`gp_proto.h`, `gpbridge.c`) |
| [app/java/today/honkai/oronix/](app/java/today/honkai/oronix/) | Modular Android app layer (pure Java 11, no AndroidX/Compose): root Manifest/JNI/i18n anchors (`OronixApp`, `MainActivity`, `LinuxService`, `WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer`, `I18n`, …) plus 11 domain subpackages (`core/`, `distro/`, `store/`, `template/`, `gpu/`, `platform/`, `portal/`, `x11/`, `input/`, `display/`, `ui/`) |
| [app/i18n/](app/i18n/) | Modular per-language JSON translations (`en/`, `zh-CN/`, each split into `_meta.json` + 9 domain files, and contributor guide [app/i18n/README.md](app/i18n/README.md)) |
| [tools/I18nCompiler.java](tools/I18nCompiler.java) | Zero-dependency JDK 11 compiler validating translations and emitting `S.java` + compressed `assets/i18n/` tables |
| [tools/check-arch.sh](tools/check-arch.sh) | Zero-dependency static architecture boundary gate enforcing subpackage consistency, root anchors, `core/` and `store/` isolation, pure-JVM zero-Android boundaries, and zero AndroidX/legacy widgets |
| [app/assets/nix/](app/assets/nix/) | Per-instance Nix graphics base template (`flake.nix` and locked `flake.lock` for `aarch64-linux` / `x86_64-linux`), alongside offline catalog seeds `presets-index.json` and `store-featured.json` |
| [app/assets/term/](app/assets/term/) | Offline `xterm.js` 5.5.0 frontend assets |
| [app/test/](app/test/) | 15 host-side C test suites (`wl_pointer_constraints`, `wl_glock_decouple`, `wl_input_gestures`, `wl_xdg_dialog`, `wl_hud`, `wl_clipboard`, `wl_primary_selection`, `wl_cursor`, `wl_external_display`, `wl_tablet_cursor`, `wl_stream`, `wlgpu_sc`, `pabridge_latency`, `ptybridge`, `gpbridge`) and 33 pure-JVM Java unit tests under [app/test/today/honkai/oronix/](app/test/today/honkai/oronix/) mirroring the app subpackages |
| [janux/test/](janux/test/) | Modular `x86_64` / `aarch64` C regression test suite and microbenchmark (`janux/test/run.sh`) for `janux` |
| [AGENTS.md](AGENTS.md) | Concise architecture map, static boundary invariants, and contributor/AI engineering guide |
| [Makefile](Makefile) | Gradle-free build for host `janux`, tests, `arm64-v8a` native `.so` libraries, and APK packaging/signing |

---

## Benchmarks

### `janux` vs `proot` vs `native chroot`

Measured on an **OPD2413** (`SM8750P` / Android 16 / Linux `6.6.118` / `aarch64` / SELinux Enforcing) via `adb shell`, **frequency-locked** (`policy6` set to `performance` at `3.072 GHz`, pinned to a single prime core `CPU 7` via `taskset 80` with `cpuinfo_cur_freq` verified at `3072000 kHz` before and after every run, 3 interleaved warm-cache rounds, median reported). All four setups share the same Oronix Nix glibc rootfs (`gcc 16.2.0`, `git 2.56.1`, `python 3.14.10`, `coreutils 9.12`), comparing `libjanux.so` (`v0.4.5`) against Termux `proot 5.1.107.105`:

| Benchmark | `native chroot` | **`janux`** | `proot` (seccomp) | `proot` (no-seccomp) | `janux` vs `proot(seccomp)` | `janux` vs native |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `getpid` × 200k | 19.8 ms | **22.2 ms** | 22.1 ms | 4,148.5 ms | 1.00× *(vs no-sc **187×**)* | **1.12×** |
| `pipe` r/w × 100k | 46.7 ms | **49.1 ms** | 49.0 ms | 4,275.3 ms | 1.00× *(vs no-sc **87×**)* | **1.05×** |
| `access` × 20k (`/etc/os-release`) | 9.9 ms | **32.4 ms** | 323.2 ms | 537.4 ms | **10.0×** | **3.28×** |
| `open+close` × 10k (`/etc/os-release`) | 13.9 ms | **25.6 ms** | 163.4 ms | 445.3 ms | **6.38×** | **1.84×** |
| `access` deep (depth=6) × 20k | 13.9 ms | **38.1 ms** | 449.8 ms | 673.9 ms | **11.8×** | **2.74×** |
| `/nix/store` hit (depth=6) × 20k | 16.0 ms | **43.9 ms** | 734.3 ms | 950.7 ms | **16.7×** | **2.75×** |
| `true` spawn × 200 (glibc) | 96.3 ms | **151.2 ms** | 256.1 ms | 514.1 ms | **1.69×** | **1.57×** |
| `git status` (500 files) × 20 | 30.8 ms | **69.5 ms** | 399.8 ms | 494.1 ms | **5.75×** | **2.26×** |
| `gcc -O2` × 5 | 4,936.3 ms | **4,973.3 ms** | 5,435.3 ms | 5,702.9 ms | **1.09×** | **1.01×** |
| `python3` startup + import × 10 | 238.1 ms | **252.9 ms** | 428.8 ms | 563.4 ms | **1.70×** | **1.06×** |

\* Pinning to a single locked core eliminates DVFS jitter and gives `proot` optimal tracer/tracee L1/L2 cache locality (best-case lower bound for `proot`). Under normal multi-core scheduling (even on two prime cores locked at the same `3.072 GHz`, `taskset c0`), cross-core `ptrace` IPIs roughly double `proot`'s syscall latency (`janux` leads `proot(seccomp)` by **21×** on `access`, **30×** on `/nix/store` hit, and **12.6×** on `git status`).

### GPU Acceleration (Adreno 830 / Turnip + Zink)

Measured on the same **OPD2413** (`SM8750P` / Adreno 830 / Android 16 / Turnip `v27.0.0-20261215-A8xx` / Mesa `26.3.1`):

- `vkcube --wsi wayland` (UBWC + async `sync_fd`): steady `8.3 ms` frame interval (`120.0 Hz`).
- `glmark2-wayland -b terrain --size 1920x1080`: **51 FPS** (`wl_shm` readback) → **113 FPS** (linear synchronous Kopper) → **310 FPS** (UBWC + async `sync_fd`); `glmark2-es2-wayland`: **268 FPS**.
- With Mailbox frame coalescing, physical-size AHB downsampling, and virtual resolution (`Turnip v27.0.0-20261217-r2-A8xx` / `Mesa 26.3.2`, native windowed presentation on `3392×2400`): full 33-scene `glmark2-wayland` (`3393×2400`, settled `50 Hz`) jumped from **146** → **1662** (ADB); `glmark2-es2-wayland -s 800x600` in `client` (1:1) and `800×600@fit` (`3200×2400` 4× HWC `DEVICE` upscale) reached **803 / 796 FPS** on `terrain` (5.5× over fullscreen, zero HWC upscale overhead, `-27°C` peak GPU temp) and **1980** across all 33 scenes via ADB.

Desktop applications verified on this device include `kitty`, `foot`, `blender`, `vscode`, `zed`, `ghidra`, `musescore`, `wps`, `rnote`, `krita`, `osu!`, and `veloren`, along with standard CLI toolchains (`gcc`, `git`, `python`, `nodejs`, `go`, `rust`, `tmux`, `neovim`, `openssh`, `nix shell`/`nix develop`).

---

## Usage Notes

### Requirements & Downloads

- Android 10+ (`minSdk=29`, `targetSdk=35`), `arm64-v8a` (uses `ASurfaceControl` for `wl_shm`, `wl_subsurface`, and `dmabuf` GPU presentation).
- Prebuilt APKs (tagged releases and rolling `prerelease` builds, each providing a compact `release` APK and a same-signature `*-debug.apk` with unstripped symbols for bug reports) are published on [GitHub Releases](https://github.com/qrzbing/oronix/releases).

### Android 12+ Phantom Process Limit & Battery Whitelist

Android 12+ enforces a default limit of 32 background child processes (`max_phantom_processes=32`). Processes spawned under `libjanux.so` count toward this limit and may be killed with `SIGKILL` (`rc=137`) during parallel builds or multi-process workloads.

Open **Settings → Background & Process Reliability** in Oronix to inspect live phantom-process monitoring status, live/peak child process counts, and battery optimization status (with one-tap whitelist & copyable ADB commands), disable **Developer Options → Disable child process restrictions**, or run via ADB:

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

### GPU Acceleration on Qualcomm Adreno (Turnip + Zink)

Unprivileged Android apps cannot access `/dev/dri/renderD128`, but can open `/dev/kgsl-3d0`. Because stock Android Adreno Vulkan drivers often do not expose `VK_EXT_external_memory_dma_buf`, Oronix uses **dual-side Mesa Turnip** (Bionic on the host side, glibc inside Nix guests) without bundling third-party binaries in the APK:

1. Open **Settings → Host/Guest Turnip Driver** (or tap the GPU banner on Home / Instance Detail) to install **Host Turnip (Android Bionic)** from the SHA-256-verified `oronix-packages` `drivers/drivers.json` catalog (with GPU/SoC/OneUI variant recommendations, HTTP proxy, and `auto`/`direct`/`custom` GitHub mirror modes) or import local `.so` / `.zip` files.
2. Install or switch **Guest Turnip (Linux glibc)** per instance directly from `github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>` (atomically pinned to `/nix/var/nix/gcroots/oronix/<id>/opengl-driver` without rebuilding the full runtime base, with one-tap Reset to Stock Mesa).
3. Optionally enable **Settings → Performance HUD (GPU / FPS)** (off by default) to verify live `Turnip · dmabuf` presentation and FPS inside Linux windows.
4. If the host Turnip driver fails to load or crashes natively, a persistent circuit breaker automatically disables it on the next launch and falls back to `wl_shm` software rendering.

Zink (OpenGL over Vulkan) is enabled by default when a Vulkan ICD is present and can be toggled globally or per instance for troubleshooting. Non-Adreno devices silently run in `wl_shm` software mode.

Quick GPU smoke test inside a Nix instance:

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

### Standalone `janux` Build & CLI (Linux)

`janux` can be built, tested, and run directly on a standard Linux host (`x86_64` or `aarch64`) without Android SDK or JDK (see [janux/README.md](janux/README.md) for feature flags and details):

```bash
make -C janux && make -C janux test
./janux/janux [--no-fake-root] [--user <name>] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

Example:

```bash
./janux/janux -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/nix-rootfs /bin/bash -l
```

---

## Building from Source

### Prerequisites

- **Host `janux` & tests**: `gcc` (with `-static-pie` support), `readelf` (binutils), `make`. `make test` runs on `x86_64` and `aarch64` glibc hosts (and uses `javac`/`java` 11+ for the Java unit tests).
- **Android APK**:
  - JDK 21 (or JDK 11+, compiled with `--release 11`)
  - Android SDK: `build-tools` (`aapt2`, `d8`, `zipalign`, `apksigner`), `platforms/android-*/android.jar`
  - Android NDK Clang (`aarch64-linux-android29-clang`)

### Build Commands

[Makefile](Makefile) auto-detects SDK and JDK paths under `/nix/store` when present; on other Linux distributions, pass them via environment variables:

```bash
# 1. Validate & compile i18n translation tables (requires JDK 11+ only)
make i18n

# 2. Build host janux and run regression + Java unit tests
make test

# 3. Build arm64-v8a Android native binaries (build/jni/arm64-v8a/*.so)
make android-bins

# 4. Build and sign APK (output: build/oronix.apk; default BUILD_TYPE=release, pass BUILD_TYPE=debug for unstripped symbols)
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# Optional overrides:
#   BUILD_TYPE=release|debug
#   BUILD_TOOLS=... ANDROID_JAR=...
#   KEYSTORE_PROPERTIES=path/to/keystore.properties
#   (or KEYSTORE=... KEY_ALIAS=... KEYSTORE_PASS=... KEY_PASS=...)
#   If omitted, reads ./keystore.properties if present, else generates ~/.android/debug.keystore.

# 5. Install on device
adb install -r build/oronix.apk

# 6. Clean build artifacts
make clean
```

---

## Security & Compatibility Notes

Under **Settings → Compatibility & Security**, three toggles control sandbox and clipboard isolation (the first two are enabled by default and can be overridden per instance or per app; the third is disabled by default):

1. **Disable Glycin image sandbox (`GLYCIN_DISABLE_SANDBOX=i-know-the-risks`)**
   - `gdk-pixbuf2 2.44+` invokes `bwrap --unshare-all --seccomp` via `glycin` to isolate image decoders. Although `janux` now supports `bwrap --unshare-all --seccomp` in-process (for compatibility, without kernel network isolation), keeping this toggle enabled skips per-image `bwrap` startup overhead for faster GTK4/Firefox icon loading while decoders still run in a separate helper subprocess.
2. **Disable browser / Electron sandbox (`--no-sandbox`, `ELECTRON_DISABLE_SANDBOX=1`, `MOZ_DISABLE_*_SANDBOX=1`)**
   - `janux` shares the process-wide `seccomp` filter and `SIGSYS` handler with the guest, so nested browser/Electron sandboxes conflict with it and crash child processes.
   - **Security impact**: Everything remains inside Android's `untrusted_app` sandbox (no root access, no access to other apps' private data), **but if a malicious webpage or extension compromises a renderer/decoder process, it gains full access to Oronix's app data** — including all instances' rootfs, stored SSH/Git credentials, and the Wayland clipboard.
   - **Recommendation**: When this toggle is enabled, do not grant **All Files Access** (`MANAGE_EXTERNAL_STORAGE`), or restrict bind mounts (e.g., `# none` or a single working directory). Prefer a native Android browser for untrusted web browsing.
3. **CLI clipboard access (`wl-copy` / `wl-paste`) — disabled by default**
   - Controls whether the shared Wayland compositor advertises `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`. Keeping it off prevents unfocused background processes across instances from silently reading the global/Android clipboard, while leaving normal focused GUI copy/paste (`wl_data_device`) unaffected.

---

## Known Limitations

- **GPU coverage**: Hardware acceleration only supports Qualcomm Adreno (`/dev/kgsl-3d0`). Mali and other GPUs fall back to `wl_shm` CPU rendering.
- **Background survival**: `LinuxService` uses `foregroundServiceType="specialUse"`, but OEM battery optimization / Doze and `lmkd` can still kill background sessions. Exclude `today.honkai.oronix` from battery optimization (or run `adb shell dumpsys deviceidle whitelist +today.honkai.oronix`) and use **Settings → Background & Process Reliability** if long-running sessions are needed.
- **`janux` runtime**:
  - **Mounts & namespaces**: Maximum 128 static `-b` CLI bind mounts and 512 dynamic in-process mounts. Virtual namespaces cover `CLONE_NEWNS`/`CLONE_NEWUSER`/`CLONE_NEWUTS`/`CLONE_NEWIPC`/`CLONE_NEWCGROUP`, plus compatibility-only in-process `CLONE_NEWPID`/`CLONE_NEWNET` (no real kernel PID isolation, isolated network stack, veth, or `iptables`). `unshare(CLONE_NEWTIME)` and kernel filesystems (`ext4`/`fuse`/`squashfs`) return `-EPERM`.
  - **Userspace OverlayFS**: Supports up to 32 active mounts, 16 lowers per mount, and 64 merged directory streams; enforces `redirect_dir=off` (`-EXDEV` on lower/merged directory renames), does not support cross-layer hard links or device nodes, and sub-directory bind mounts of an overlay bind the resolved underlying layer.
  - **Android SELinux / Zygote boundaries**: `PTRACE_ATTACH` / `PTRACE_SEIZE` return `-EPERM` by default to prevent Breakpad `SIGSYS`+`SIGSTOP` deadlocks (`gdb <cmd>` / `strace <cmd>` work directly; attaching to an existing process via `-p` requires `ORONIX_ALLOW_PTRACE_ATTACH=1`). Passive `robust_list` fallback supports up to 4,095 active threads per process without kernel `FUTEX_OWNER_DIED` / `EOWNERDEAD` recovery on ungraceful thread death and rejects cross-process `get_robust_list`. Synthetic `/proc/net/tcp[6]` fallback activates strictly on SELinux `-EACCES` for up to 512 TCP sockets created under `janux` (`/proc/net/udp`, `/proc/net/unix`, and other restricted `/proc`/`/sys` nodes remain denied, system-wide CPU/load/IO/sensors are unavailable without root, and `hidepid` hides other UIDs). Nested guest `seccomp` filters are process-wide (not per-thread), and user-space SysV `shm*`/`sem*` has fixed table limits.
- **Wayland / X11 GUI**:
  - Guest-initiated drag-and-drop (`start_drag`, dragging out from Linux to Android or between Linux windows) is not yet supported (cancels immediately); Android → Linux split-screen/multi-window drops copy `content://` files as one-way read-only snapshots under `/run/user/0/dnd` (no live write-back), and X11 `XDND` performs drop-time delivery without hover previews. Fling inertia for touch-emulated scrolling is not supported yet.
  - Host clipboard bridges plain UTF-8 text (up to 1 MiB) and raster images (up to 16 MiB via `OronixClipProvider`), excluding rich `text/html` and file URI clips; `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` are disabled by default.
  - X11 CJK/Unicode input works when committing from the manually opened soft keyboard or a hardware keyboard via the Android IME (no auto-popup or inline preedit; uses 15 ms keymap sync plus 16 ms per-character paced delivery for multi-process XEmbed apps such as WPS Office). `xwayland-satellite` does not currently forward `_NET_WM_STATE_MODAL`.
  - `dmabuf` supports single-plane `create_immed` buffers (`XRGB8888`/`ARGB8888`/`XBGR8888`/`ABGR8888`, rejecting v1 async `create`).
  - **Aquicast (Experimental)**: disabled by default and binds `127.0.0.1` only (opt-in LAN / USB tethering direct mode uses unencrypted HTTP and should only be enabled on trusted local networks; LAN remote app launch stays disabled unless separately opted in). The Web client is downloaded on demand from [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) (protocol v1, SHA-256 verified) and cached offline in app storage. Supports up to **4 concurrent browser windows** (`4004 max_clients`) and **4 active visible atlas tiles** sharing a single hardware encoder (with MRU click-to-resume promotion for additional offscreen windows and a `3840×2160@30fps` VPU/thermal guardrail at 4K with `>= 3` visible tiles). Some fixed-size apps may ignore resize `configure` events (aspect-fitted inside their tile with reverse-mapped pointer/touch input), and audio is not streamed over the network (remains on host AAudio).
- **Audio & Portal**:
  - PulseAudio bridge supports PCM playback only (no recording, no AC3/DTS passthrough) and follows Android's system media output routing (on some stock AOSP/Pixel ROMs with wired HDMI audio displays, Android's system output switcher may not expose a built-in speaker toggle).
  - `OpenURI` supports `http`/`https`/`mailto`/`tel`, local `file://` URIs, and D-Bus `UNIX_FD` `OpenFile` inside the instance home directory via `OronixDocumentsProvider` (paths outside home, symlinks, and `.ssh` are rejected; `OpenDirectory` is not supported). `FileChooser` defaults to Linux-native dialogs (built-in toolkit choosers for GTK/Qt/Electron, plus in-container `zenity`/`kdialog` Wayland dialogs for pure-portal apps like Zed); when Android SAF mode is opted in (or neither `zenity` nor `kdialog` is installed), SAF reads use one-way snapshots (with read-only copy notice) and saves write back on close/move.
- **Nix, packaging & experimental Windows stack**:
  - Standard `bwrap` (`--bind`/`--ro-bind`/`--dev`/`--proc`/`--tmpfs`/`--symlink`/`--remount-ro`/`--overlay`/`--tmp-overlay`/`--ro-overlay`/`--unshare-net`/`--unshare-all --seccomp`) and Nix `buildFHSEnv` are supported via `janux`'s in-process dynamic mount & OverlayFS engine, and `APPIMAGE_EXTRACT_AND_RUN=1` is exported by default for Type-2 AppImages; real kernel FUSE (`/dev/fuse`, e.g., legacy Type-1 ISO AppImages or FUSE mounts) remains unsupported without root.
  - Installs run with `--max-jobs 0` (binary caches only) by default; packages missing from binary caches require explicit opt-in to build locally and large compilations are constrained by mobile RAM, thermals, and phantom-process limits. Manual indirect GC roots (e.g., `nix build -o /root/result`) are not protected across instances sharing `/nix`.
  - Experimental ARM64 **Windows Apps (`Box64 + Wine + DXVK`)** require Qualcomm Adreno with Turnip/Zink; Box64 0.4.4 omits Wayland `data_control`/`wl_data_source` wrappers, and kernel anti-cheat or certain x86_64 titles are unsupported.
- **Testing**: `janux/test/run.sh` targets `x86_64` and `aarch64` glibc hosts (pass `--suite <name>` or `--bench`, or run `make -C janux test SUITE=<name>`).

---

## Translations

Community translations are welcome! Adding a new language only requires copying `app/i18n/en/` to `app/i18n/<bcp47-tag>/` (no Java or Android Manifest changes needed) and verifying with `make i18n`. See [app/i18n/README.md](app/i18n/README.md) for instructions.

---

## Sponsor

If you find Oronix useful and would like to support ongoing development, you can sponsor the project on Afdian:

- **Afdian (爱发电)**: https://afdian.com/a/qrzbing

---

## License

Oronix is dual-licensed under **GNU GPLv3 (`GPL-3.0-only`)** and a **Commercial License**:

- **Open-Source License (`GPL-3.0-only`)**: You are free to use, modify, and redistribute Oronix under the terms of the [GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`). Any distribution or derivative work incorporating Oronix must also be licensed under `GPL-3.0-only` with full corresponding source code.
- **Commercial License**: If you want to embed, bundle, preinstall, or distribute Oronix inside closed-source / proprietary products, commercial apps, or OEM device firmware without complying with `GPL-3.0-only` source-disclosure obligations, you must obtain a commercial license. For commercial licensing inquiries, please contact the author via [GitHub (@qrzbing)](https://github.com/qrzbing) or [qrzbing/oronix](https://github.com/qrzbing/oronix).
- **Trademarks**: The **Oronix** name, logo, and branding are not granted under GPL-3.0. Modified builds or unofficial redistributions must not use the Oronix name or icon in a way that suggests official endorsement.
- **Third-Party Assets & Prior Releases**: Bundled third-party assets (such as `xterm.js` / `xterm.css`) remain under their respective licenses (MIT). Commits and releases published prior to the license transition remain available under the MIT License at their original revisions.

Contributions are welcome — please see [CONTRIBUTING.md](CONTRIBUTING.md) before submitting a pull request.
