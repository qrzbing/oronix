[← README](../README.md) | English | [简体中文](zh-CN/gpu-acceleration.md)

# GPU Acceleration (Qualcomm Adreno & Experimental Mali)

Oronix provides optional hardware-accelerated **Vulkan** and **OpenGL 4.6 / GLES 3.2 (Zink)** rendering without bundling any third-party GPU driver binaries inside the ~1.4 MB APK:

- **Qualcomm Adreno 6xx / 7xx / 8xx (Stable)**: Dual-side Mesa **Turnip** (`/dev/kgsl-3d0`) with UBWC compression and async `sync_fd` fences.
- **ARM Mali v6–v14 & Huawei Kirin 990 (Experimental)**: Guest **`PanVK-kbase`** (`/dev/mali0` + `/dev/dma_heap/system`) paired with Android **System Vulkan Mode 2A** (`Auto` default) or optional Host **PanVK-kbase**.
- **Unsupported GPUs (Automatic `wl_shm` CPU Fallback)**: Explicitly intercepted by device rules so incompatible drivers are never recommended.

> For the complete, auto-generated **GPU / SoC compatibility matrix, channel selection guide, unsupported GPU list, and known driver faults**, see [`Era-Nova/oronix-gpu/docs/COMPATIBILITY.md`](https://github.com/Era-Nova/oronix-gpu/blob/main/docs/COMPATIBILITY.md) (single source of truth compiled directly into Oronix's signed Catalog v2 and offline `rules-seed.json`).

---

## How Dual-Side Vulkan + Zink Works

On non-rooted Android, unprivileged apps cannot open `/dev/dri/renderD128`, so Oronix coordinates an Android host Vulkan presenter with an isolated Linux glibc Vulkan ICD:

| Layer | Driver | Role |
| :--- | :--- | :--- |
| **Android Host** | **Host Turnip / PanVK (Android Bionic)** or **System Vulkan (Mode 2A)** | Imports guest `dmabuf` buffers and presents them directly to Android `ASurfaceControl` (Turnip uses UBWC + async `sync_fd`; on Android 10 / API 29, `libhardware.so` also exports an unversioned `call_once` → `pthread_once` shim preloaded via `RTLD_GLOBAL` so Host ICDs built against NDK API `>= 30` can load cleanly; System Vulkan Mode 2A probes pure-GPU AFBC AHBs with automatic `CPU_READ_OFTEN` fallback + async `sync_fd`; Host PanVK uses `DRM_FORMAT_MOD_LINEAR` with lock-free `sync_file` wait shielding to avoid upstream `panvk-kbase` host FD leaks; all backends run 1×1 AHB self-tests, startup `EXPORT_SYNC_FILE` & 64×64 linear `dma_heap` import probes, and dynamic `sysconf(_SC_PAGESIZE)` 4 KB / 16 KB ELF alignment pre-checks). |
| **Linux Guest (zero-Nix `/run/oronix/gpu:ro`, Global Default or per-instance)** | **Guest Turnip** (`libvulkan_freedreno.so`) or **Guest PanVK-kbase** (`libvulkan_panfrost.so`) + **`libzinkkopper.so`** / opt-in **`libvgbm.so`** | Provides hardware Vulkan inside Nix instances and drives **OpenGL / GLES** through **Zink** (`libzinkkopper.so` handles Zink/Kopper EGL, `VK_KHR_display` filtering, and Linux `< 6.0` present sync via `/run/user/0/wl-dmabuf-nosync`; opt-in `libvgbm.so` adds isolated Chromium/Electron `dmabuf` compositing when `/run/user/0/wl-dmabuf-heap` is present). Driver packs live in an immutable Android-hosted store (`<filesDir>/gpu-guest/packs/<packId>/`, `0555`/`0444` permissions + atomic `current` symlink) bind-mounted read-only at **`/run/oronix/gpu:ro`** (`janux` `DMNT_LOCK_RDONLY`) — zero Nix evaluation, zero Cachix wait, and zero `SIGBUS` during updates. Runtime WSI dependencies (`libdrm.so.2`, `libwayland-client.so.0`, `libxcb-dri3.so.0`, `libX11-xcb.so.1`, `libxshmfence.so.1`) come from the instance base's Option A `/run/current-system/sw/share/nix-ld/lib`, and pack quirk env vars pass through a closed safe allowlist. Zink, `PANVK_KBASE_DRI3=1`, and Oronix-managed Guest Vulkan ICD pinning are gated dynamically on `/run/user/0/wl-dmabuf` so instances with an unavailable Host backend degrade cleanly to `wl_shm` (`llvmpipe`/`lavapipe`) instead of black-screening or hiding software adapters, while explicit user custom `vkIcd` overrides stay exported. |
| **Fallback** | **`wl_shm` CPU rendering** | Unsupported GPUs or instances without drivers configured run silently in `wl_shm` software mode with no setup required. |

---

## Step-by-Step Setup

1. **Open Unified GPU Drivers & One-Tap Setup**
   - Open **Settings → GPU Drivers** (under **Components, Drivers & Extensions** — or jump directly in one tap via the clickable GPU status badges such as `wl_shm · No Host` / `wl_shm · No Guest` / `wl_shm · Driver error` on Home cards and the Instance Detail hero, or from **Components & Extensions**).
   - **Recommended One-Tap Setup / Sync Update** (top card): Automatically plans the device-recommended Host build (respecting `Host GPU Mode` and Mali `SysVk`-first rules) together with the shared **Global Default Guest** driver (covering all `Follow Global Default` desktop instances at once without per-instance rebuilds, offering zero-build migration of outdated/mismatched `Pinned` instances to `Follow Global Default`, skipping custom `vkIcd` instances, respecting custom local drivers, and keeping `CLI` / `Stock Mesa` instances opt-in) in a single confirmation checklist.

2. **Host GPU Driver Section (Android Bionic / System Vulkan · Signed Catalog v2)**
   - **Host GPU Mode**: `Auto` (default — Adreno uses installed Host Turnip first; supported Mali devices — including Kirin 990 — try Android **System Vulkan Mode 2A** first for OEM async sync and AFBC AHBs, falling back to an installed Host PanVK ICD if System Vulkan fails or trips), `System Vulkan`, `Custom ICD`, or `Off (wl_shm)`.
   - Expand **Browse Host Driver Versions** to pick any channel or historical release from the ECDSA P-256 (`k1`/`k2`) signed [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) `catalog/v2/index.json` + `.sig` registry (with monotonic `catalogSeq` anti-rollback, streaming SHA-256 + hardened ZIP verification, bundled offline `rules-seed.json` device matcher, and `Turnip`, `PanVK-Universal`, and `PanVK-Kirin990` channels), or tap **Import Custom Driver** for a local Android Bionic `.so` / AdrenoTools `.zip` file (`Elf64InspectLogic` validates ARM64 Bionic ELF headers, `PT_LOAD` page alignment, and automatically detects if you picked a Linux glibc Guest binary and offers a 1-tap redirect to the Guest importer).

3. **Guest GPU Drivers Section (Linux glibc · Zero-Nix `/run/oronix/gpu:ro`, Option A WSI Check & Local Import)**
   - **Zero-Nix Immutable Pack Store & 3-State Per-Instance Mode**: Install or update a single **Global Default Guest** pack from [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) in seconds directly on Android (`<filesDir>/gpu-guest/packs/<packId>/`, atomically linked to `current` and bind-mounted read-only at `/run/oronix/gpu:ro` without touching `nix build` or Cachix). Every `Desktop` instance shares it automatically in **`Follow Global Default`** mode (`CLI` instances default to **`Stock Mesa`** and can opt in anytime). Open an instance row (or **Instance Settings (`⚙`) → GPU Driver**) to switch between **`Follow Global Default`**, **`Pinned`** (an instance-specific `packId` from any channel, historical release, or local import), or **`Stock Mesa`** (upstream `nixpkgs` Mesa).
   - **Option A Base WSI Library Check**: Because zero-Nix Guest packs resolve their `DT_NEEDED` WSI libraries from the instance's `/run/current-system/sw/share/nix-ld/lib` (`libdrm.so.2`, `libwayland-client.so.0`, `libxcb-dri3.so.0`, `libX11-xcb.so.1`, `libxshmfence.so.1`), Oronix checks these 5 sentinel libraries automatically. If an older instance predates Option A WSI support, **Settings → GPU Drivers** surfaces a banner with a 1-tap **Update Base** action (served via Cachix binary cache) while keeping legacy Nix `opengl-driver` fallback intact until updated.
   - **Symmetric Channel Browser & Zero-Nix Local `.so`/`.zip` Import**: Expand **Browse Guest Driver Versions** to pick any channel (such as `turnip/standard`, `turnip/a8xx`, `turnip/710-720-test`, `panvk/universal`, `panvk/kirin990`) or historical release, or tap **Import Local Guest Driver** for a local Linux glibc `.so` or `.zip` (`Elf64InspectLogic` verifies Linux glibc ABI — offering a 1-tap redirect to Host import if you selected an Android Bionic `.so` — and runs `patchelf --page-size 65536` offline inside an available instance only when RUNPATH or page-alignment normalization is required, with zero Nix evaluation).
   - **Device Recommendation & Mismatch Guards**: Catalog v2 ranks your device's recommended channel first (for example `turnip/710-720-test` on Adreno 720 or `panvk/kirin990` on Kirin 990 Mali-G76), highlights Host/Guest compatibility, warns before installing a mismatched family/channel, and surfaces a one-tap repair banner on the Instance Detail / GPU screens and in diagnostics reports if Host and Guest diverge.

4. **Verify with the Performance HUD (Optional)**
   - Enable **Settings → Performance HUD** (under **Components, Drivers & Extensions**, off by default, zero runtime overhead when disabled) to show a touch-passthrough capsule displaying live `Turnip` / `PanVK` / `Vulkan` (`dmabuf`) presentation and frame rate inside Linux windows.

5. **Independent Crash Circuit Breakers**
   - Custom Host ICDs (`host_turnip_*`) and Android System Vulkan (`host_sysvk_*`) maintain **separate** persistent circuit breakers. If either fails to load or crashes natively, only that backend is automatically disabled on the next launch and Oronix falls back safely without a crash loop. You can switch variants or tap **Reset Circuit Breaker** inside **Settings → GPU Drivers**.

---

## Zink & Troubleshooting

- **Zink enabled by default**: Whenever a Vulkan ICD is present, Zink accelerates OpenGL and OpenGL ES applications over Vulkan automatically. You can toggle Zink globally (**Settings → Rendering & Compatibility → Enable Zink (OpenGL / GLES)**) or per instance in **Instance Settings (`⚙`)** if a specific app has rendering glitches and needs software OpenGL.
- **Linux `< 6.0` Vulkan present sync**: On kernels lacking `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` (such as Android 10–13 / Linux 4.19–5.15), the host probes support once at compositor startup and writes `/run/user/0/wl-dmabuf-nosync` so `libzinkkopper.so` synchronizes `vkQueueWaitIdle` before `vkQueuePresentKHR` to prevent out-of-order/rolled-back frames under heavy GPU load (zero per-frame overhead on Linux `>= 6.0`; override via `ORONIX_DISABLE_PRESENT_SYNC=1` / `ORONIX_FORCE_PRESENT_SYNC=1`).
- **Automatic `libzinkkopper.so` restoration for IDE / debugger child processes (`janux`)**: Runtimes such as VS Code's Extension Host (`removeDangerousEnvVariables()`) strip `LD_PRELOAD` while preserving `WAYLAND_DISPLAY`, `MESA_LOADER_DRIVER_OVERRIDE=zink`, and `VK_DRIVER_FILES`, which otherwise causes debug-launched Flutter/OpenGL/Vulkan apps to drop out of Kopper `dmabuf` into `wl_shm` (or black-screen under Impeller). When executing a glibc dynamic ELF (`ld-linux*`) with Wayland + Zink or hardware Vulkan ICD environment variables active (ignoring software-only Lavapipe/`swrast` ICDs) and `/run/user/0/libzinkkopper.so` readable in the guest VFS, `janux` automatically restores `/run/user/0/libzinkkopper.so` in `LD_PRELOAD` (zero-syscall fast path when already present; opt out via `ORONIX_DISABLE_ZINK_SHIM=1`; never injects `libvgbm.so` or touches musl/static binaries).
- **Experimental Chromium / Electron HW Compositing (vGBM, off by default)**: Enable **Settings → Rendering & Compatibility → Chromium / Electron HW Compositing (Experimental)** to inject the isolated `libvgbm.so` virtual DRM/GBM (`dma_heap`) shim exclusively into Electron/Chromium Wayland apps (also available manually in terminals via `oronix-vgbm <app>`) when the host's linear `dma_heap` dmabuf import self-test (`/run/user/0/wl-dmabuf-heap`) passes, unlocking zero-copy `ANGLE Vulkan + zwp_linux_dmabuf_v1` compositing without polluting non-Electron processes (per-app override via `ORONIX_DISABLE_VGBM=1` / `ORONIX_ENABLE_VGBM=1`).
- **Consistent Vulkan ICD environment**: Oronix keeps `VK_DRIVER_FILES` and `VK_ICD_FILENAMES` aligned across login shells and GUI app launches when Host `dmabuf` is active (`/run/user/0/wl-dmabuf`), writing ungated `/etc/vulkan/icd.d/00-oronix-*.json`, `/etc/environment`, and `/etc/ssh/sshd_config.d/90-oronix.conf` entries **only** for explicit user custom `vkIcd` overrides (and cleaning stale managed entries so devices without an active Host backend never leak hardware ICDs into software fallback). When no hardware Guest driver is installed or an instance uses **Stock Mesa**, Oronix pins `lvp_icd.aarch64.json` automatically (bypassing broken DRM-only Mesa ICDs such as `powervr_mesa` even when `wl-dmabuf` is absent) while keeping software Lavapipe strictly isolated from Zink, `libzinkkopper.so`, Electron ANGLE-Vulkan, and `vGBM`; X11 launch paths also append `lvp_icd.aarch64.json` (`xwayland-satellite -glamor none` lacks DRI3). To force a custom local ICD JSON (including headless Vulkan compute without `wl-dmabuf`), configure **Settings → Rendering & Compatibility → Vulkan ICD JSON** (or **Instance Settings (`⚙`)**).
- **Quick checks when GPU acceleration isn't active**:
  - **HUD shows `wl_shm`**: Verify the Host backend (Turnip / PanVK / System Vulkan) and Guest driver are active, confirm neither circuit breaker is tripped, and make sure `ORONIX_DISABLE_ZINK_SHIM=1` is not set (on older Oronix releases before `janux` auto-restoration, VS Code `settings.json` needed `"dart.env": { "LD_PRELOAD": "/run/user/0/libzinkkopper.so" }` for Flutter CodeLens/F5 launches). On Mali devices, `/dev/mali0` and `/dev/dma_heap/system` must be accessible by the app sandbox.
  - **App fails to render or crashes under Vulkan / Zink**: Verify that Host and Guest drivers match the device-recommended channel shown in **Settings → GPU Drivers**, or temporarily disable Zink on that instance.
  - **Driver-specific faults & version fixes (e.g. Mali CSF `0x88` / `0xc1`, PanVK `sync_file` FD leak)**: Maintained in [`Era-Nova/oronix-gpu/docs/COMPATIBILITY.md`](https://github.com/Era-Nova/oronix-gpu/blob/main/docs/COMPATIBILITY.md#4-known-driver-faults--diagnostic-rules-rulesfaultsjson) (single source of truth in `rules/faults.json` and online `catalog/v2/index.json`).
  - **Unsupported GPU**: Stay on `wl_shm` software rendering by default (see the unsupported GPU table in [`COMPATIBILITY.md`](https://github.com/Era-Nova/oronix-gpu/blob/main/docs/COMPATIBILITY.md#3-unsupported-gpus-automatic-wl_shm-cpu-fallback)).

---

## Quick GPU Smoke Test & One-Click Diagnostics

Inside an instance with `gpu-tools` (or the **GPU Benchmark Demo** preset), run the 7-step timeout-guarded smoke test:

```bash
oronix-gpu-smoke --report
```

Or run a manual Wayland EGL/OpenGL check in any Nix instance terminal:

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

To share hardware/probe telemetry (including read-only `/dev/*` node checks and System Vulkan capabilities) when testing new Mali/SoC devices, open **Logs & Diagnostics → Upload** (one-click redacted upload to `https://oronix-doctor.honkai.today/diag`, returning a short `OX-XXXXXX` code) or **Export** a local `.txt` report. For measured Adreno 830 (`SM8750P`) results across `vkcube` and `glmark2`, see [Benchmarks](./benchmarks.md).

---

## Contributing New GPU Drivers

Driver builds, device matching rules, and Catalog v2 signing live in the dedicated [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) repository:

- **Oronix Driver Spec v1 packs**: Each release archive contains `oronix-driver.json` metadata plus validated `host/libvulkan_*.so` (Android Bionic) and/or `guest/lib/libvulkan_*.so` (Linux glibc, `RUNPATH=/run/current-system/sw/share/nix-ld/lib:$ORIGIN/lib`, `>= 16 KB` `PT_LOAD` alignment).
- **CI ABI gate & ECDSA signing**: Pull requests run automated ELF64 ABI/symbol-version/page-alignment verification and device-rule checks; releases are signed with Era-Nova's ECDSA P-256 key (`catalog/v2/index.json` + `.sig`) and become immediately available to Oronix clients without rebuilding the APK or Nix store.

---

## Experimental ARM64 Windows Apps (Box64 + Wine + DXVK)

On `arm64-v8a` Qualcomm Adreno devices with Turnip and Zink configured, you can test Windows applications via the one-click **Windows Apps (Box64 + Wine · Experimental)** preset from [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages).

- **How it works**: Combines `janux`'s foreign-architecture ELF `binfmt` routing with Box64, x86_64 Wine WoW64 (native Wayland driver), and DXVK (Direct3D over Vulkan). The first launch initializes the Wine prefix and DXVK, which may take 1–2 minutes.
- **Requirements**: Qualcomm Adreno GPU with Host & Guest Turnip and Zink enabled.
- **Known caveats**:
  - Box64 0.4.4 lacks Wayland `data_control` / `wl_data_source` wrappers, so advanced Wayland clipboard extensions are unavailable for Box64 clients.
  - Kernel-level anti-cheat systems and certain x86_64 Windows titles are unsupported.
  - See [Security & Limitations](./security-and-limitations.md) for full runtime boundaries.
