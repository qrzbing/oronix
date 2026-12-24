[← README](../README.md) | English | [简体中文](zh-CN/gpu-acceleration.md)

# GPU Acceleration (Qualcomm Adreno)

Oronix provides optional hardware-accelerated **Vulkan 1.4** and **OpenGL 4.6 / GLES 3.2** rendering for Qualcomm Adreno devices using dual-side Mesa Turnip and Zink — without bundling any third-party GPU driver binaries inside the ~1.3 MB APK.

---

## How Dual-Side Turnip + Zink Works

On non-rooted Android, unprivileged apps cannot open `/dev/dri/renderD128`, but on Qualcomm Adreno devices they **can** access `/dev/kgsl-3d0`. However, stock Android vendor Adreno Vulkan drivers typically omit `VK_EXT_external_memory_dma_buf`, which is required to pass GPU buffers between a Linux guest and the Android display compositor without expensive CPU readbacks.

Oronix solves this with **dual-side Mesa Turnip**:

| Layer | Driver | Role |
| :--- | :--- | :--- |
| **Android Host** | **Host Turnip (Android Bionic)** | Imports guest `dmabuf` buffers and presents them directly to Android `ASurfaceControl` (with UBWC compression and async `sync_fd` fences). |
| **Linux Guest (per instance)** | **Guest Turnip (Linux glibc)** | Provides hardware **Vulkan 1.4** inside Nix instances and drives **OpenGL 4.6 / GLES 3.2** through **Zink** (OpenGL over Vulkan). |
| **Fallback (Non-Adreno / No Driver)** | **`wl_shm` CPU rendering** | Devices with Mali, Xclipse, PowerVR, or other non-Adreno GPUs — or Adreno devices without Turnip configured — run silently in `wl_shm` software mode with no setup required. |

---

## Step-by-Step Setup

1. **Install Host Turnip (Android Bionic)**
   - Open **Settings → Host Turnip Driver (Android)** under **Graphics & Drivers** (or tap the GPU banner on the Home screen or Instance Detail page).
   - Select a build from the SHA-256-verified [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) `drivers/drivers.json` catalog. Oronix automatically recommends variants tailored to your GPU, SoC, and ROM (including OneUI-specific variants), and respects your configured HTTP proxy and `auto` / `direct` / `custom` GitHub mirror modes.
   - Alternatively, import a local Android Bionic `.so` or AdrenoTools `.zip` file (Oronix verifies the ARM64 Bionic ELF automatically).

2. **Install or Switch Guest Turnip (Linux glibc)**
   - Open **Settings → Guest Turnip Driver (Shared)** (or **Guest Turnip Driver (This Instance)** inside an individual instance) and install a variant directly from `github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>`.
   - Each instance's driver is atomically pinned to `/nix/var/nix/gcroots/oronix/<id>/opengl-driver`, so switching variants or upgrading never rebuilds your full runtime base.
   - You can revert any instance to upstream `nixpkgs` Mesa in one tap using **Reset to Stock Mesa**.

3. **Verify with the Performance HUD (Optional)**
   - Enable **Settings → Performance HUD** (off by default, zero runtime overhead when disabled) to show a touch-passthrough capsule displaying live `Turnip · dmabuf` presentation and frame rate inside Linux windows.

4. **Automatic Crash Circuit Breaker**
   - If an incompatible host Turnip driver fails to load or crashes natively, a persistent **circuit breaker** automatically disables it on the next launch and falls back to `wl_shm` software rendering so Oronix never gets stuck in a crash loop. You can switch variants or tap **Reset Circuit Breaker** in Host Turnip settings.

---

## Zink & Troubleshooting

- **Zink enabled by default**: Whenever a Vulkan ICD is present, Zink accelerates OpenGL and OpenGL ES applications over Vulkan automatically. You can toggle Zink globally (**Settings → Enable Zink (OpenGL / GLES)**) or per instance if a specific app has rendering glitches and needs software OpenGL.
- **Consistent Vulkan ICD environment**: Oronix keeps `VK_DRIVER_FILES` and `VK_ICD_FILENAMES` aligned across login shells, GUI app launches, `/etc/vulkan/icd.d/`, and SSH sessions so CLI tools, desktop apps, and remote shells all see the same driver. To point an instance at a custom local ICD JSON, use **Settings → Vulkan ICD JSON**.
- **Quick checks when GPU acceleration isn't active**:
  - **HUD shows `wl_shm`**: Verify both **Host Turnip** and **Guest Turnip** are installed and that the host circuit breaker is not tripped.
  - **App fails to render under Zink**: Temporarily disable Zink on that instance or try a different Turnip variant from the catalog.
  - **Non-Adreno GPU**: Hardware Turnip acceleration is Qualcomm Adreno only; `wl_shm` software presentation is expected on Mali and other GPUs.

---

## Quick GPU Smoke Test

Run this inside any Nix instance terminal to inspect the active Wayland EGL/Vulkan driver and benchmark 1080p OpenGL presentation:

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

You can also spin up the one-click **GPU Benchmark Demo** preset (see [Getting Started](./getting-started.md#official-one-click-presets)) for ready-made `vkcube`, `vkmark`, and `glmark2` launchers. For measured Adreno 830 (`SM8750P`) results across `vkcube` and `glmark2`, see [Benchmarks](./benchmarks.md).

---

## Experimental ARM64 Windows Apps (Box64 + Wine + DXVK)

On `arm64-v8a` Qualcomm Adreno devices with Turnip and Zink configured, you can test Windows applications via the one-click **Windows Apps (Box64 + Wine · Experimental)** preset from [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages).

- **How it works**: Combines `janux`'s foreign-architecture ELF `binfmt` routing with Box64, x86_64 Wine WoW64 (native Wayland driver), and DXVK (Direct3D over Vulkan). The first launch initializes the Wine prefix and DXVK, which may take 1–2 minutes.
- **Requirements**: Qualcomm Adreno GPU with Host & Guest Turnip and Zink enabled.
- **Known caveats**:
  - Box64 0.4.4 lacks Wayland `data_control` / `wl_data_source` wrappers, so advanced Wayland clipboard extensions are unavailable for Box64 clients.
  - Kernel-level anti-cheat systems and certain x86_64 Windows titles are unsupported.
  - See [Security & Limitations](./security-and-limitations.md) for full runtime boundaries.
