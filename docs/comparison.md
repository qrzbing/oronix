[← README](../README.md) | English | [简体中文](zh-CN/comparison.md)

# How Oronix Compares

There are several mature ways to run Linux and Nix on non-rooted Android devices, each built on a different execution model with distinct strengths and boundaries. This page offers an objective engineering overview of **Oronix**, **[TAWC](./comparisons/tawc.md)**, **`nix-on-droid`**, **Termux + `proot-distro`**, and **Android Linux Terminal (AVF)** to help you pick the right tool for your workflow.

> [!TIP]
> **Dedicated deep dives:** For closely related peer projects, we maintain standalone head-to-head breakdowns (including same-host benchmarks):
> - **[Oronix vs. TAWC (`wmww/tawc`) →](./comparisons/tawc.md)** — next-gen `seccomp-bpf` + `SIGSYS` + built-in Wayland peers.

---

## Architecture & Trade-Offs at a Glance

| Dimension | Oronix | [TAWC](./comparisons/tawc.md) | `nix-on-droid` | Termux + `proot-distro` | Android Linux Terminal (AVF) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Mechanism** | In-process `seccomp-bpf` + `SIGSYS` runtime (`janux`, pure userspace `exec`) running glibc Nix guests directly on the Android kernel | In-process `seccomp-bpf` + `SIGSYS` runtime (`tawcroot`, kernel re-exec) running stock Arch ARM / Debian guests | Termux-app fork + static `proot` (`ptrace`) + Nix bootstrap | Native Android Bionic packages directly on host kernel; `proot-distro` layers glibc Linux rootfs via `proot` (`ptrace`) | Full `pKVM` / `crosvm` Debian virtual machine running its own guest Linux kernel |
| **Syscall & I/O overhead** | Hot-path syscalls pass straight through; **6–17× faster single-core** and **12–30× faster multi-core** than `proot` ([Benchmarks](./benchmarks.md)); on Snapdragon 8 Elite, **1.7–6.9× faster** on paths and **1.1–1.3× faster** on spawns/builds than `tawcroot` | Hot-path syscalls near-native; slower on paths and `fork+exec` than `janux` due to kernel re-exec; strong POSIX signal & hardlink semantics | `proot` (`ptrace`) traps path and `exec` syscalls across process boundaries, adding significant stat/open overhead on deep `/nix/store` trees | Native Termux CLI has **zero** interception overhead; `proot-distro` incurs `proot` (`ptrace`) syscall overhead | Native syscall speed inside the guest kernel; incurs VM boot time, virtualized disk/network I/O, and dedicated VM RAM reservation |
| **GUI & Windowing** | Built-in pure-C Wayland compositor (`ASurfaceControl`) + per-instance rootless `Xwayland`; true multi-window split-screen, external monitor projection, and experimental Aquicast VR/browser streaming | Built-in Rust Smithay compositor + bundled Bionic `Xwayland` (`TAWC-DRI`); polished single-screen modal dialogs & zero-flash launches; no split-screen concurrency, external display, or casting | CLI/SSH-focused by default; GUI requires an external server app (such as `Termux:X11` or VNC) | CLI-first; GUI via external `Termux:X11` (typically a single canvas / desktop environment) or VNC | Built-in terminal; graphical Linux app support is newer and varies by Android release and device |
| **GPU acceleration** | Open-source Mesa Turnip (Adreno) & experimental `PanVK-kbase` / System Vulkan Mode 2A (Mali v6–v14) + Zink over `dmabuf` (**Vulkan 1.4, OpenGL 4.6 / GLES 3.2**); silent CPU fallback elsewhere; no bundled drivers | Forked `libhybris` loading stock Android drivers (**GLES 3.2 + stock Vulkan, no Desktop GL**); reaches Pixel 10 PowerVR & Mali 120 FPS; `gfxstream`/`zink` remain experimental debug-only | CPU rendering by default; hardware acceleration requires manual community configuration | Community Turnip/Zink/VirGL setups available (strongest on Adreno paired with `Termux:X11`) | Paravirtualized GPU (`virtio-gpu` / gfxstream) where supported by the device's AVF stack; otherwise software rendering |
| **Distro / Nix & Multi-instance** | Built-in multi-instance Nix with shared `/nix` store, isolated per-instance profiles/GC roots, graphical Store, curated catalog, and 1-click presets | Stock Arch ARM / Debian sid (`pacman`/`apt`) with aggressive trimming and `.tawc.tar.zst` full export/import; no cross-instance deduplication | First-class declarative `nix-on-droid switch`, Home Manager integration, and atomic generation rollbacks in a single NixOS-like environment | Native `pkg`/`apt` in Termux; multiple isolated traditional distros (Debian, Arch, Ubuntu, etc.) via `proot-distro` | Standard Debian `apt` inside the VM (Nix can be installed manually inside the guest) |
| **Media, Peripherals & Remote** | Low-latency AAudio (playback + opt-in mic), soft-keyboard & customizable shortcuts, key remapping + optional zero-network KeyBridge, 16-slot rumble gamepads, `zwp_tablet_v2` stylus, X11 IME/DnD, `xdg-desktop-portal`, SAF Files, Box64+Wine preset, Aquicast streaming | Native multi-tab Termux terminal, built-in SSH/SFTP server with encrypted relay, `ando` CLI; audio, gamepads, stylus, and x86 translation not yet implemented | CLI / SSH focus | Deep Android automation via `Termux:API` and `Termux:Boot` | Built-in terminal; hardware passthrough varies by Android release |
| **Kernel features & Sandbox boundary** | Android `untrusted_app` sandbox; userspace `bwrap`/`buildFHSEnv` + OverlayFS; **no `systemd`, Docker, or kernel FUSE**; browser sandboxes disabled ([Security](./security-and-limitations.md)) | Android `untrusted_app` sandbox; no `bwrap`/`mount`, `systemd`, Docker, or kernel FUSE; browser sandboxes effectively disabled | Android app sandbox; no `systemd`, Docker, or kernel FUSE | Android app sandbox; no `systemd`, Docker, or kernel FUSE | True hypervisor isolation with a real separate Linux kernel — supports **`systemd`, Docker/Podman, real kernel FUSE, and intact browser sandboxes** |
| **APK size & Device compatibility** | **~1.4 MB** Gradle-free APK; Android 10+ (`arm64-v8a`), full 16 KB alignment; GPU accel on Adreno & exp. Mali v6–v14 | **~15 MB** Gradle/Rust APK (F-Droid reproducible builds); Android 10+ (`arm64-v8a`); broad ARM64 GLES GPU reach | Termux-based APK distributed via F-Droid & GitHub; broad Android compatibility without pKVM | F-Droid & GitHub APK plus optional companion apps; widest Android device support | System feature on Android 15/16+ devices with unlocked **pKVM** (mainly Pixel 8/9/10 & select MediaTek; unavailable on most Snapdragon phones) |

---

## Deep Dive by Alternative

### Oronix vs. TAWC (`wmww/tawc`)

**TAWC** is Oronix's closest peer: both replace `proot` with an in-process `seccomp-bpf` + `SIGSYS` runtime and embed a native Wayland compositor + XWayland. They diverge sharply on product priorities: **Oronix** focuses on a ~1.4 MB, all-in-one desktop workstation (shared `/nix` Store & presets, open-source Turnip/PanVK + Zink Desktop OpenGL 4.6 / Vulkan 1.4, true multi-window / external display / VR casting, audio, rumble gamepads, stylus, X11 IME/DnD, Box64+Wine, and pure userspace `exec` immune to ColorOS 16 kills), whereas **TAWC** focuses on stock Arch/Debian (`pacman`/`apt`), broad vendor GLES reach via `libhybris` (including Pixel 10 PowerVR, at the cost of no Desktop GL), polished single-screen modal dialogs, a native Termux multi-tab terminal, built-in SSH/SFTP with encrypted relay, and F-Droid reproducible builds.

For the full 5-question plain-English breakdown, expandable technical internals, and **same-device Snapdragon 8 Elite (`OPD2413`) Android ARM64 + Linux `x86_64` benchmarks** (`janux` vs. `tawcroot`), see **[Oronix vs. TAWC →](./comparisons/tawc.md)**.

### Oronix vs. `nix-on-droid`

**`nix-on-droid`** is built on a Termux-app fork combined with static `proot` (`ptrace`) and a Nix bootstrap. Its standout strength is its **first-class declarative NixOS-like workflow**: you manage your entire environment with `nix-on-droid switch`, wire in Home Manager modules, roll back generations atomically from the CLI, and receive updates directly through F-Droid. If you primarily want a declarative CLI/SSH/development shell managed via dotfiles, `nix-on-droid` is hard to beat.

**Oronix** targets a different sweet spot: **fast rootless Linux GUI + CLI** on everyday Android devices:

- Executes guest binaries through in-process `janux` (`seccomp-bpf` + `SIGSYS`) instead of `proot`, eliminating cross-process `ptrace` round-trips for **6–17× faster single-core** and **12–30× faster multi-core** filesystem and `/nix/store` performance (see [Benchmarks](./benchmarks.md)).
- Integrates a per-window Wayland compositor, Turnip/PanVK + Zink `dmabuf` GPU acceleration, shared `/nix` multi-instance isolation, and a graphical Package Store with one-click presets.

### Oronix vs. Termux & `proot-distro`

**Termux** compiles its own native Android Bionic package repository and executes directly on the host kernel with **zero syscall interception**. For pure CLI utilities, shell scripting, SSH servers, and tight Android OS automation (`Termux:API`, `Termux:Boot`, `Termux:Widget`), native Termux has the lowest possible overhead and the largest ecosystem of Android-specific integrations. When you need standard glibc Linux distributions (Debian, Ubuntu, Arch, Fedora), `proot-distro` layers them on top via `proot` (`ptrace`), and external `Termux:X11` renders a Linux desktop inside a single canvas.

**Oronix** complements or replaces the `proot-distro` + `Termux:X11` stack when your focus is running **unmodified glibc Linux GUI apps and Nix environments**:
- Replaces `proot`'s `ptrace` bottleneck with in-process `janux`.
- Replaces a single full-screen X11 canvas with a built-in rootless Wayland compositor that maps every Linux window 1:1 to Android multitasking (split-screen, freeform, external monitors, Graphics Tablet mode, and optional browser/VR streaming).
- Deduplicates package storage automatically across multiple isolated instances via a shared `/nix` store.

### Oronix vs. Android Linux Terminal (AVF)

**Android's Linux Terminal** runs an official Debian virtual machine on top of the **Android Virtualization Framework (AVF)** using `pKVM` and `crosvm`. Because it boots a real, independent Linux kernel, it unlocks capabilities no userspace runtime on Android can match: full **`systemd`**, **Docker / Podman containers**, **real kernel FUSE**, strong VM isolation from the host, and **unmodified browser sandboxes**.

The trade-offs are hardware availability and resource overhead:
- **Device support**: AVF requires Android 15/16+ with an unlocked `pKVM` hypervisor, which is currently limited primarily to Pixel 8/9/10 and select MediaTek devices — **most Qualcomm Snapdragon phones and tablets do not expose unlocked pKVM**.
- **Overhead & integration**: Running a full VM reserves dedicated guest RAM and incurs boot time and virtualized I/O overhead.

**Oronix** runs on ordinary non-rooted **Android 10+ `arm64-v8a`** devices (including Snapdragon phones, tablets, and XR headsets) in a **~1.4 MB APK**, sharing host memory directly with instant app startup and Turnip/PanVK + Zink hardware acceleration. In exchange, Oronix operates inside Android's `untrusted_app` sandbox without `systemd`, Docker, or kernel FUSE, and disables nested browser/Electron sandboxes for compatibility (see [Security & Limitations](./security-and-limitations.md)).

---

## When to Choose What

- **Choose Oronix** when you want a fast, full-featured multi-window Linux desktop & CLI with shared-store Nix, Desktop OpenGL 4.6 / Vulkan 1.4 GPU acceleration (Adreno & exp. Mali v6–v14), audio, peripherals, external display, or VR casting on ordinary Android 10+ devices without root or a VM.
- **Choose [TAWC](./comparisons/tawc.md)** when you prefer stock Arch/Debian (`pacman`/`apt`), stock-driver GLES acceleration on GPUs like Pixel 10 PowerVR, single-screen phone ergonomics, a native Termux multi-tab terminal, built-in SSH/SFTP relay, and F-Droid reproducible builds.
- **Choose `nix-on-droid`** when you want a declarative NixOS-style CLI and SSH environment powered by `nix-on-droid switch`, Home Manager, atomic generation rollbacks, and F-Droid distribution.
- **Choose Termux (+ `proot-distro`)** when you want zero-overhead native Android CLI packages, deep Android automation (`Termux:API` / `Termux:Boot`), or traditional non-Nix distributions paired with `Termux:X11`.
- **Choose Android Linux Terminal (AVF)** when your device has unlocked pKVM (e.g., Pixel 8/9/10) and you need a real separate Linux kernel for `systemd`, Docker/Podman, kernel FUSE, or full VM sandbox isolation.
