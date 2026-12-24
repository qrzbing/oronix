[← README](../README.md) | English | [简体中文](zh-CN/comparison.md)

# How Oronix Compares

There are several mature ways to run Linux and Nix on non-rooted Android devices, each built on a different execution model with distinct strengths and boundaries. This page offers an objective engineering comparison of **Oronix**, **`nix-on-droid`**, **Termux + `proot-distro`**, and **Android Linux Terminal (AVF)** to help you pick the right tool for your workflow.

---

## Architecture & Trade-Offs at a Glance

| Dimension | Oronix | `nix-on-droid` | Termux + `proot-distro` | Android Linux Terminal (AVF) |
| :--- | :--- | :--- | :--- | :--- |
| **Mechanism** | In-process `seccomp-bpf` + `SIGSYS` runtime (`janux`) running glibc Nix guests directly on the Android kernel (no `ptrace`, no VM) | Termux-app fork + static `proot` (`ptrace`) + Nix bootstrap | Native Android Bionic packages directly on host kernel; `proot-distro` layers glibc Linux rootfs via `proot` (`ptrace`) | Full `pKVM` / `crosvm` Debian virtual machine running its own guest Linux kernel |
| **Syscall & I/O overhead** | Hot-path syscalls pass straight through to the host kernel; **6–17× faster single-core** and **12–30× faster multi-core** than `proot` on filesystem & `/nix/store` ops ([Benchmarks](./benchmarks.md)) | `proot` (`ptrace`) traps path and `exec` syscalls across process boundaries, adding significant stat/open overhead on deep `/nix/store` trees | Native Termux CLI has **zero** interception overhead; `proot-distro` incurs `proot` (`ptrace`) syscall overhead | Native syscall speed inside the guest kernel; incurs VM boot time, virtualized disk/network I/O, and dedicated VM RAM reservation |
| **GUI & Windowing** | Built-in pure-C Wayland compositor + on-demand rootless `Xwayland`; each Linux window maps 1:1 to an Android multitasking window, plus external display projection and experimental Aquicast browser/VR streaming | CLI/SSH-focused by default; GUI requires an external server app (such as `Termux:X11` or VNC) | CLI-first; GUI via external `Termux:X11` (typically a single canvas / desktop environment) or VNC | Built-in terminal; graphical Linux app support is newer and varies by Android release and device |
| **GPU acceleration** | Dual-side Mesa Turnip + Zink with zero-copy `dmabuf` on Qualcomm Adreno (Vulkan 1.4, OpenGL 4.6 / GLES 3.2); silent `wl_shm` CPU fallback elsewhere; no drivers bundled in APK | CPU rendering by default; hardware acceleration requires manual community configuration | Community Turnip/Zink/VirGL setups available (strongest on Adreno paired with `Termux:X11`) | Paravirtualized GPU (`virtio-gpu` / gfxstream) where supported by the device's AVF stack; otherwise software rendering |
| **Nix & Multi-instance** | Built-in multi-instance Nix with shared `/nix` store, isolated per-instance profiles/GC roots, graphical Store, curated catalog, and one-click presets | First-class declarative `nix-on-droid switch`, Home Manager integration, and atomic generation rollbacks in a single NixOS-like environment | Native `pkg`/`apt` in Termux; multiple isolated traditional distros (Debian, Arch, Ubuntu, etc.) via `proot-distro` | Standard Debian `apt` inside the VM (Nix can be installed manually inside the guest) |
| **Kernel features & Sandbox boundary** | Runs inside Android's `untrusted_app` sandbox. Supports `bwrap`/`buildFHSEnv` in userspace, but **no `systemd`, Docker/Podman, or kernel FUSE**, and disables nested browser sandboxes ([Security & Limitations](./security-and-limitations.md)) | Runs inside Android's app sandbox; no `systemd`, Docker, or kernel FUSE | Runs inside Android's app sandbox; no `systemd`, Docker, or kernel FUSE; deep Android integration via `Termux:API` and `Termux:Boot` | True hypervisor isolation with a real separate Linux kernel — supports **`systemd`, Docker/Podman, real kernel FUSE, and intact browser sandboxes** |
| **APK size & Device compatibility** | **~1.3 MB** release APK; Android 10+ (`arm64-v8a`), works on ordinary Snapdragon, MediaTek, and Exynos devices (GPU acceleration on Adreno) | Termux-based APK distributed via F-Droid & GitHub; broad Android compatibility without pKVM | F-Droid & GitHub APK plus optional companion apps (`Termux:X11`, `Termux:API`, `Termux:Boot`); widest Android device support | System feature on Android 15/16+ devices with unlocked **pKVM** (primarily Pixel 8/9/10 and select MediaTek devices; unavailable on most Snapdragon phones) |

---

## Deep Dive by Alternative

### Oronix vs. `nix-on-droid`

**`nix-on-droid`** is built on a Termux-app fork combined with static `proot` (`ptrace`) and a Nix bootstrap. Its standout strength is its **first-class declarative NixOS-like workflow**: you manage your entire environment with `nix-on-droid switch`, wire in Home Manager modules, roll back generations atomically from the CLI, and receive updates directly through F-Droid. If you primarily want a declarative CLI/SSH/development shell managed via dotfiles, `nix-on-droid` is hard to beat.

**Oronix** targets a different sweet spot: **fast rootless Linux GUI + CLI** on everyday Android devices:

- Executes guest binaries through in-process `janux` (`seccomp-bpf` + `SIGSYS`) instead of `proot`, eliminating cross-process `ptrace` round-trips for **6–17× faster single-core** and **12–30× faster multi-core** filesystem and `/nix/store` performance (see [Benchmarks](./benchmarks.md)).
- Integrates a per-window Wayland compositor, Adreno Turnip+Zink `dmabuf` GPU acceleration, shared `/nix` multi-instance isolation, and a graphical Package Store with one-click presets.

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

**Oronix** runs on ordinary non-rooted **Android 10+ `arm64-v8a`** devices (including Snapdragon phones, tablets, and XR headsets) in a **~1.3 MB APK**, sharing host memory directly with instant app startup and Adreno Turnip+Zink hardware acceleration. In exchange, Oronix operates inside Android's `untrusted_app` sandbox without `systemd`, Docker, or kernel FUSE, and disables nested browser/Electron sandboxes for compatibility (see [Security & Limitations](./security-and-limitations.md)).

---

## When to Choose What

- **Choose Oronix** when you want fast, multi-window Linux GUI and CLI apps with Nix, shared-store multi-instance isolation, and Adreno GPU acceleration on ordinary Android 10+ phones, tablets, or XR headsets (especially Snapdragon devices) without root or a VM.
- **Choose `nix-on-droid`** when you want a declarative NixOS-style CLI and SSH environment powered by `nix-on-droid switch`, Home Manager, atomic generation rollbacks, and F-Droid distribution.
- **Choose Termux (+ `proot-distro`)** when you want zero-overhead native Android CLI packages, deep Android automation (`Termux:API` / `Termux:Boot`), or traditional non-Nix distributions paired with `Termux:X11`.
- **Choose Android Linux Terminal (AVF)** when your device has unlocked pKVM (e.g., Pixel 8/9/10) and you need a real separate Linux kernel for `systemd`, Docker/Podman, kernel FUSE, or full VM sandbox isolation.
