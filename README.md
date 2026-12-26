<p align="center"><img src="assets/icon.svg" width="88" height="88" alt="Oronix"></p>

<div align="center">

# Oronix

Run unmodified Linux CLI and GUI apps (Wayland & rootless X11) on non-rooted Android without Termux, `proot`/`ptrace`, or a VM.

English | [简体中文](README_zh.md) | [Releases](https://github.com/Era-Nova/oronix/releases) | [Docs](#documentation) | [Demo Video (Bilibili)](https://www.bilibili.com/video/BV1chSxzQER3)

`Android 10+ (arm64-v8a)` · `~1.4 MB Gradle-free APK` · `No bundled GPU drivers` · `GPL-3.0 / Commercial`

</div>

<p align="center">
  <a href="https://www.bilibili.com/video/BV1chSxzQER3">
    <img src="https://oronix-cdn.honkai.today/oronix/oronix_wps_dnd_840px_10fps.gif" width="760" alt="Launch desktop WPS Office from Oronix and drag images from Android Gallery">
  </a>
  <br>
  <sub>Launch desktop WPS Office directly from Oronix, split-screen as a native Android window, and drag &amp; drop images from Android Gallery · <a href="https://www.bilibili.com/video/BV1chSxzQER3"><b>▶ Watch the full 4-min demo on Bilibili →</b></a></sub>
</p>

---

## Why Oronix?

- **Fast in-process runtime (`janux`)**: Selective `seccomp-bpf` + `SIGSYS` runs hot syscalls natively without `proot` or a VM, with `bwrap` and OverlayFS.
- **Native Wayland & rootless X11**: Each app is an Android window, with external display, Graphics Tablet Mode, and experimental Aquicast VR/browser streaming.
- **Optional GPU acceleration (Adreno & experimental Mali)**: Dual-side Turnip (Qualcomm Adreno) and experimental `PanVK-kbase` / System Vulkan Mode 2A (Mali v6–v14, e.g. MediaTek Dimensity & Xiaomi XRing O1) for Vulkan 1.4 & Zink OpenGL 4.6 over zero-copy `dmabuf` — with shared Global Default or per-instance Guest drivers, historical versions, local `.so`/`.zip` offline Nix repack import, and automatic CPU fallback elsewhere.
- **Multi-instance Nix, managed bases, portable backup & zero-compile Store**: Shared `/nix`, isolated glibc roots (`Desktop` & lightweight `CLI` managed bases from `oronix-packages`), hot-updatable app compat rules, one-tap portable JSON backup/share & SAF/URL sync, `--max-jobs 0`, mirrors, and 1-click official + custom presets (Starter, CLI, Dev, Creative, Vulkan AI, Box64+Wine).
- **Full desktop integration**: Low-latency PulseAudio ↔ AAudio (playback + opt-in mic), soft-keyboard & customizable shortcuts, key remapping, optional zero-network KeyBridge & UsbBridge (`/dev/bus/usb` OTG passthrough with live `NETLINK_KOBJECT_UEVENT` hotplug for `libusb`/`fastboot`/`dfu-util`/`openocd`, opt-in SDL HID `libusb` passthrough for DualSense/Switch Pro, 1-tap notification **Disconnect USB** kill-switch, plus live hot-plug `/mnt/usb` removable USB storage mapping) companion APKs, rumble gamepads, native file dialogs + Android Files, offline `xterm.js`, and Android 12+ guardrails.
- **Tiny ~1.4 MB Gradle-free APK**: Pure Java 11 and C, zero AndroidX, and zero bundled third-party GPU drivers.

### Screenshots

<table>
  <tr>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/01_store_en.png" width="100%" alt="Oronix Nix Package Store"><br>
      <sub><b>Nix Package Store</b> · 135k+ packages, curated catalog &amp; zero-compile binary caches</sub>
    </td>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/02_tablet_mode_4k.jpg" width="100%" alt="External 4K display and Graphics Tablet Mode"><br>
      <sub><b>External Display &amp; Tablet Mode</b> · 4K Rnote with stylus pressure over USB-C</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/03_gpu_180fps_osu.jpg" width="100%" alt="osu! running at 180 FPS via Turnip dmabuf"><br>
      <sub><b>Hardware GPU Acceleration</b> · <code>osu!</code> at 180 FPS via Turnip + zero-copy <code>dmabuf</code></sub>
    </td>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/04_vkmark_fastfetch.png" width="100%" alt="fastfetch and vkmark 19412 on Adreno 830"><br>
      <sub><b>Native Wayland &amp; Vulkan</b> · <code>fastfetch</code> &amp; <code>vkmark</code> (19,412) on Adreno 830</sub>
    </td>
  </tr>
</table>

---

## How It Compares

| | **Oronix** | **TAWC** | **`nix-on-droid`** | **Termux + `proot-distro`** | **Android Linux Terminal (AVF)** |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Mechanism** | `seccomp-bpf` + `SIGSYS` (`janux`, userspace `exec`) | `seccomp-bpf` + `SIGSYS` (`tawcroot`, kernel re-exec) | Termux + `proot` (`ptrace`) | Native Bionic + `proot` | Debian VM on pKVM |
| **Syscall / I/O** | Native hot path; 6–30× vs `proot` | Native hot path; slower `exec`/paths vs `janux` | `ptrace` path/exec overhead | Zero overhead native; `proot` slow | Native guest; VM RAM/boot |
| **GUI & GPU** | Built-in Wayland/X11; Turnip + exp. Mali PanVK (GL 4.6 / Vk 1.4) | Built-in Smithay/X11; `libhybris` stock GLES (no Desktop GL) | External `Termux:X11` / VNC | Separate `Termux:X11` | Early display / `virgl` |
| **Distro / Nix** | Shared `/nix` instances, Store, presets | Stock Arch ARM / Debian (`pacman`/`apt`) | Declarative `nix-on-droid` | `pkg`/`apt`; `proot` distros | Manual Nix in Debian |
| **Extras / Media** | Audio, rumble gamepad, stylus, external screen, VR cast, Box64+Wine | Native Termux terminal, built-in SSH/SFTP relay, Zstd export | CLI / SSH focus | `Termux:API` / `Termux:Boot` | Real kernel (`systemd`/Docker/FUSE) |
| **Device & APK** | Android 10+ (`arm64-v8a`); ~1.4 MB | Android 10+ (`arm64-v8a`); ~15 MB (F-Droid) | Android 7+ (`arm64-v8a`) | Android 7+; multi-app | Pixel / select Android 15+ |

- **Choose Oronix** for a fast, all-in-one Linux desktop (OpenGL 4.6 / VS Code / Blender / Wine, audio, peripherals, multi-screen / VR cast, shared `/nix`) in a ~1.4 MB APK.
- **Choose TAWC** for stock Arch/Debian (`pacman`/`apt`), stock-driver GLES on GPUs like Pixel 10 PowerVR, native Termux tabs, built-in SSH relay, and F-Droid reproducible builds.
- **Choose `nix-on-droid`** for a declarative CLI setup via `nix-on-droid switch` and Home Manager.
- **Choose Termux** for zero-overhead native Bionic CLI tools, scripting, and `Termux:API`.
- **Choose Android Linux Terminal (AVF)** on pKVM devices for a real kernel with `systemd`, Docker, FUSE, and intact browser sandboxes.

[Detailed comparison →](docs/comparison.md) · [Oronix vs. TAWC (in-depth + benchmarks) →](docs/comparisons/tawc.md)

---

## Quick Start

Requires **Android 10+** (`arm64-v8a`).

1. Install the APK from [GitHub Releases](https://github.com/Era-Nova/oronix/releases).
2. Create an instance from the first-run **Quick Start** cards or a one-click preset (`--max-jobs 0` binary caches by default).
3. *(Optional, Adreno & experimental Mali v6–v14)* Open **Settings → GPU Drivers** (under **Components, Drivers & Extensions**, or tap a GPU status badge on a Home card) for one-tap Host & Guest Vulkan setup — see [GPU Acceleration](docs/gpu-acceleration.md). Manage optional companion extensions (KeyBridge, UsbBridge, Aquicast Web Client) and updates in **Settings → Components & Extensions** (and configure USB OTG passthrough under **Settings → USB Devices (UsbBridge)**).
4. *(Recommended, Android 12+)* Lift child-process limits under **Settings → Permissions & Background → Android 12+ Phantom Process Limit** or via ADB:

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

---

## Performance at a Glance

`OPD2413` (`SM8750P`, Android 16), prime core locked at `3.072 GHz`, shared Nix glibc rootfs (`janux` vs `proot` and `native chroot`, 3-round median):

| Workload | `native chroot` | **`janux`** | `proot` (seccomp) | `janux` vs `proot` | `janux` vs native |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `/nix/store` hit (depth=6) × 20k | 16.0 ms | **43.9 ms** | 734.3 ms | **16.7×** *(30× multi-core)* | 2.75× |
| `access` deep (depth=6) × 20k | 13.9 ms | **38.1 ms** | 449.8 ms | **11.8×** *(21× multi-core)* | 2.74× |
| `git status` (500 files) × 20 | 30.8 ms | **69.5 ms** | 399.8 ms | **5.75×** *(12.6× multi-core)* | 2.26× |
| `python3` startup + import × 10 | 238.1 ms | **252.9 ms** | 428.8 ms | **1.70×** | **1.06×** |
| `gcc -O2` × 5 | 4,936.3 ms | **4,973.3 ms** | 5,435.3 ms | **1.09×** | **1.01×** |

- **Adreno 830 GPU (Turnip + Zink)**: `vkcube` holds steady `120 Hz`; `glmark2-wayland` 1080p `terrain` jumps `51 → 310 FPS`.
- **Virtual resolution (`800×600@fit`)**: `796 FPS` on `terrain` via hardware upscaling, `-27°C` peak GPU temp.
- **Verified apps**: `vscode`, `zed`, `blender`, `krita`, `wps`, `ghidra`, `musescore`, `rnote`, `kitty`, `foot`, `osu!`, `veloren`, and CLI toolchains.

[Full benchmarks & methodology →](docs/benchmarks.md) · [Package manager & `linkat` benchmarks →](docs/package-manager-benchmarks.md)

---

## Documentation

| Guide | Covers |
| :--- | :--- |
| [Getting Started](docs/getting-started.md) | Install, presets, Nix store & mirrors, storage/GC, `~/.ssh`, Android 12+ reliability |
| [Comparison](docs/comparison.md) | Oronix vs [TAWC](docs/comparisons/tawc.md), `nix-on-droid`, Termux + `proot-distro`, AVF |
| [GPU Acceleration](docs/gpu-acceleration.md) | Adreno Turnip & experimental Mali PanVK + Zink, opt-in Chromium/Electron `vGBM`, `oronix-gpu-smoke`, Box64+Wine+DXVK |
| [Desktop & Casting](docs/desktop-and-casting.md) | Wayland/X11, input/IME/DnD, audio/gamepad/portals, external display, Tablet Mode, Aquicast |
| [Keyboard, IME & KeyBridge](docs/keyboard-and-ime.md) | Soft-keyboard modifier shortcuts, customizable shortcuts & remaps, optional zero-network KeyBridge companion APK |
| [Benchmarks](docs/benchmarks.md) | Full 10-row CPU table, Adreno 830 GPU results, verified apps |
| [Package Manager Benchmarks](docs/package-manager-benchmarks.md) | `git`, `npm`, `pnpm`, `bun`, `pip`, `uv` & `linkat` vs `tawcroot`/`proot` |
| [Security & Limitations](docs/security-and-limitations.md) | Security model, `--no-sandbox` toggles, Aquicast caveats, Known Limitations |
| [Architecture](docs/architecture.md) | Diagram, subsystems, Wayland protocols, repo layout |
| [Building from Source](docs/building.md) | Gradle-free APK build, signing, standalone Linux `janux` CLI, tests |

**Developer docs**: [janux/README.md](janux/README.md) · [AGENTS.md](AGENTS.md) · [app/i18n/README.md](app/i18n/README.md) · [CONTRIBUTING.md](CONTRIBUTING.md)

**Companion repos**: [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages) (bases / GPU / presets / `usb-tools`) · [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) (KeyBridge companion APK) · [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) (UsbBridge companion APK & `oronix-usb` / `serial` / `flash` CLIs) · [`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages) (NUR/Attic) · [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast) (Web client)

---

## Security & Limitations

> [!WARNING]
> **Browser & Electron `--no-sandbox` risk**: `janux` shares the process `seccomp` filter with guests, so browser/Electron sandboxes are off by default. Everything stays in Android's `untrusted_app` sandbox (no root or other apps' data), **but a compromised page or extension can read Oronix app data** (instances, SSH/Git keys, clipboard). Avoid All Files Access and use a native Android browser for untrusted sites.

- **GPU coverage**: Hardware acceleration supports Qualcomm Adreno (Turnip) and experimental Mali v6–v14 (`PanVK-kbase` / System Vulkan Mode 2A); Mali-G2 v15 (XRing O3), PowerVR, Maleoon, and Xclipse fall back to CPU rendering.
- **No kernel containers**: No kernel `systemd`, Docker, or FUSE (`/dev/fuse`); `bwrap`/OverlayFS lack kernel net/PID isolation.
- **Background & Aquicast**: OEM battery killers can stop sessions; opt-in LAN streaming uses plain HTTP without audio.

[Security, Compatibility & Known Limitations →](docs/security-and-limitations.md)

---

## Building from Source

```bash
make i18n          # Validate & compile i18n tables
make test          # Build host janux & run C + Java tests
make android-bins  # Build arm64-v8a native libraries
make apk           # Package & sign build/oronix.apk
```

[Full build & standalone janux guide →](docs/building.md) (for optional companion APKs, see [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) and [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge))

---

## Translations

Copy `app/i18n/en/` to `app/i18n/<bcp47-tag>/` and run `make i18n` — see [app/i18n/README.md](app/i18n/README.md).

---

## License

Oronix is dual-licensed under **GNU GPLv3 (`GPL-3.0-only`)** and a **Commercial License**:

- **Open-Source License (`GPL-3.0-only`)**: You are free to use, modify, and redistribute Oronix under the terms of the [GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`). Any distribution or derivative work incorporating Oronix must also be licensed under `GPL-3.0-only` with full corresponding source code.
- **Commercial License**: If you want to embed, bundle, preinstall, or distribute Oronix inside closed-source / proprietary products, commercial apps, or OEM device firmware without complying with `GPL-3.0-only` source-disclosure obligations, you must obtain a commercial license. For commercial licensing inquiries, please contact the author via [GitHub (@qrzbing)](https://github.com/qrzbing) or [Era-Nova/oronix](https://github.com/Era-Nova/oronix).
- **Trademarks**: The **Oronix** name, logo, and branding are not granted under GPL-3.0. Modified builds or unofficial redistributions must not use the Oronix name or icon in a way that suggests official endorsement.
- **Third-Party Assets & Prior Releases**: Bundled third-party assets (such as `xterm.js` / `xterm.css`) remain under their respective licenses (MIT). Commits and releases published prior to the license transition remain available under the MIT License at their original revisions.

Contributions are welcome — please see [CONTRIBUTING.md](CONTRIBUTING.md) before submitting a pull request.
