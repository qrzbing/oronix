<!-- owns: app/jni/gpu/, app/java/today/honkai/oronix/gpu/, app/assets/gpu/ -->
<!-- tests: make test-jni && make test-java -->

# GPU Drivers, Vulkan Host Presenter & Guest Shims

Multi-backend Host Vulkan presenter (Turnip / PanVK-kbase / System Vulkan Mode 2A), zero-Nix immutable Guest GPU store (`/run/oronix/gpu:ro`), signed `Era-Nova/oronix-gpu` Catalog v2, and guest preload shims (`libzinkkopper.so`, `libvgbm.so`, `libhardware.so`).

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/jni/gpu/wlgpu.h`, `app/jni/gpu/wlgpu_priv.h` | Public/internal Host Vulkan + `ASurfaceControl` presenter API, backend modes & slot structs |
| `app/jni/gpu/wlgpu_vk.c`, `app/jni/gpu/wlgpu_probe.c` | Turnip/PanVK/SysVk init, sync-export & `dma_heap` self-tests; read-only System Vulkan probe |
| `app/jni/gpu/wlgpu_sc.c`, `app/jni/gpu/wlgpu_present.c`, `app/jni/gpu/wlgpu_stream.c` | `ASurfaceControl` slot pool, dmabuf/SHM/RGBA blit-present & lazy-`dlopen` EGL/GLES2 atlas sink |
| `app/jni/gpu/zinkkopper.c`, `app/jni/gpu/vgbm.c`, `app/jni/gpu/hwstub.c` | Guest `libzinkkopper.so` preload shim, opt-in `libvgbm.so` DRM/GBM shim & `libhardware.so` stub |
| `app/java/today/honkai/oronix/gpu/GpuCatalogLogic.java`, `app/java/today/honkai/oronix/gpu/Elf64InspectLogic.java`, `app/java/today/honkai/oronix/gpu/TurnipLogic.java` | Pure-JVM ECDSA P-256 Catalog v2 verifier/planner, ELF64 ABI inspector & host-mode/badge policy |
| `app/java/today/honkai/oronix/gpu/TurnipActivity.java`, `app/java/today/honkai/oronix/gpu/TurnipRepo.java`, `app/java/today/honkai/oronix/gpu/TurnipStore.java` | Unified Host + Guest GPU Drivers UI, signed catalog cache/downloader & Host storage/circuit breakers |
| `app/java/today/honkai/oronix/gpu/GuestGpuStore.java`, `app/java/today/honkai/oronix/gpu/GpuDeviceProbe.java` | Zero-Nix immutable `/run/oronix/gpu:ro` store, WSI sentinel check, local import & fast device probe |
| `app/assets/gpu/rules-seed.json` | Offline bundled `Era-Nova/oronix-gpu` Catalog v2 device-matching rules seed (`make sync-assets`) |
| `app/test/wlgpu_sc_test.c`, `app/test/wlgpu_vk_mode_test.c`, `app/test/zinkkopper_test.c`, `app/test/vgbm_test.c` | Host C tests for slot pool, Vulkan modes/hwstub, `libzinkkopper.so` & `libvgbm.so` |

## 2. Runtime Flow & Contracts

```text
Guest Vulkan/Zink -> /run/oronix/gpu:ro (+ Option A WSI libs in /run/current-system/sw/share/nix-ld/lib)
  └─► linux-dmabuf (+ optional libzinkkopper.so / libvgbm.so)
        └─► wlgpu_vk.c (Turnip | PanVK | SysVk Mode 2A) -> AHardwareBuffer -> ASurfaceControl
```

### Host Backends & Mali `Auto` Precedence

- Single-target C init (`WLGPU_TARGET_CUSTOM_ICD` vs `WLGPU_TARGET_SYSVK`) never falls back silently across modes; Java orchestrates fallback and circuit breakers across `TURNIP`, `PANVK`, `SYSVK`, and `ICD_EXT`.
- **Mali `Auto` precedence**: `TurnipLogic.shouldPreferSysVkBeforeCustomHost()` tries System Vulkan Mode 2A (`SysVk`) **before** a custom Host PanVK/Mali ICD (falling back to PanVK on failure/trip); Adreno Turnip stays Custom-first.
- `TurnipActivity` plans unified Host + Global Default Guest updates via `GpuCatalogLogic.planOneTapGpu` (Turnip, PanVK universal, PanVK Kirin 990) and reads local state off-thread via `TurnipRepo.peekCachedCatalogV2()` + `GpuDeviceProbe.probeMatchFast()`.

### Signed `Era-Nova/oronix-gpu` Catalog v2 & Zero-Nix Guest Store

- Signed `catalog/v2/index.json` + identity-encoded `.sig` are verified against pinned ECDSA P-256 `k1`/`k2` (canonical Base64/ASN.1 DER + `catalogSeq` anti-rollback).
- Official packs enforce `https://github.com/Era-Nova/oronix-gpu/releases/download/`, streaming SHA-256, `<=128 MiB` / `<=32` entries, hardened ZIP containment, and `Elf64InspectLogic` ABI checks.
- Packs extract directly on Android into immutable `<filesDir>/gpu-guest/packs/<packId>/` (`0555`/`0444`, atomic `current` symlink) and bind-mount at `/run/oronix/gpu:ro` (`DMNT_LOCK_RDONLY`, zero `nix build`).
- Local `.so`/`.zip` import inspects ABI via `Elf64InspectLogic` (1-tap Host<->Guest redirect) and normalizes RUNPATH + 64 KB alignment via `patchelf --page-size 65536`.

### Option A WSI Sentinels & Per-Instance `guestGpuMode`

- Guest packs resolve runtime deps from `/run/current-system/sw/share/nix-ld/lib`: `libdrm.so.2`, `libwayland-client.so.0`, `libxcb-dri3.so.0`, `libX11-xcb.so.1`, `libxshmfence.so.1`.
- `GuestGpuStore.checkInstanceWsiLibs` probes these sentinels; missing libs surface a 1-tap `Update Base` banner in `TurnipActivity`.
- Per-instance 3-state `guestGpuMode`: `default` / `pinned` / `mesa` (+ `guestGpuPackId`; `desktop` defaults to `default`, `cli` defaults to `mesa`; legacy Nix `opengl-driver` kept only when WSI sentinels are absent).

### `wl-dmabuf` Fallback & Safe `guestEnv`

- `GuestConfigLogic.buildGpuProfile()` filters pack `guestEnv` via `SAFE_GPU_ENV_PREFIXES` (`TU_`, `FD_`, `IR3_`, `PAN_`, `PANVK_`, `PANFROST_`, `RADV_`, `MESA_VK_`, `MESA_SHADER_`, `ZINK_`, `DRI_`) and `VK_LOADER_DEBUG`.
- `GuestFsSync.syncGuestGpu()` writes ungated `/etc/vulkan/icd.d/00-oronix-*.json`, `/etc/environment`, and `/etc/ssh/sshd_config.d/90-oronix.conf` only for explicit user `customIcd`, cleaning stale managed entries.

### Lavapipe (`lvp_icd`) & X11 Fallback

- `ptybridge.c` and `zinkkopper.c` gate Zink (`MESA_LOADER_DRIVER_OVERRIDE`/`GALLIUM_DRIVER`), `PANVK_KBASE_DRI3`, and managed hw ICD pinning on `/run/user/0/wl-dmabuf` (`MISSING_HOST`/`HOST_FAILED`/`off` degrades to `wl_shm`/`llvmpipe`/`lavapipe`).
- With no active hw Guest driver, `Instance.resolveEffectiveVkIcd()` falls back to `GuestConfigLogic.LVP_VK_ICD` (`lvp_icd.aarch64.json`) — bypassing broken DRM-only stock Mesa ICDs (e.g. `powervr_mesa`).
- `DesktopEntryLogic.buildLaunchScript()` also appends `LVP_VK_ICD` on X11 paths (`xwayland-satellite -glamor none` lacks DRI3).

## 3. Hard Invariants

### Lock Ordering & Isolation

- `GuestGpuStore.GUEST_GPU_LOCK`, `TurnipStore.HOST_TURNIP_LOCK`, and `TurnipStore.HOST_SYSVK_LOCK` must **NEVER** nest inside `SharedNixStore.NIX_LOCK`.
- `WaylandServer.class -> TurnipStore.HOST_SYSVK_LOCK` must stay acyclic.
- `wlgpu_probe_system_vulkan()` is read-only (zero `g_vk` mutation, never takes `g_lock`) and always runs off UI thread via `TurnipStore.probeSystemVulkanGuarded()`.
- `TurnipStore`/`GuestGpuStore` append sanitized `AppLogStore.CAT_EVENT` (`"gpu"`) entries **outside** locks (omitting raw user paths); `gpu/` never imports `store/`.

### Software ICD Blocking & Zero Bundled Drivers

- `GuestConfigLogic.isSoftwareVkIcdSpec()` / `buildHwVkIcdCheckSnippet()`, `DesktopEntryLogic`, `ptybridge.c`, and `janux/src/jx_elf.c` strictly block software Lavapipe (`lvp_*`/`lvp.*`) / `swrast*` ICDs from activating Zink, `libzinkkopper.so`, Electron `--use-gl=angle --use-angle=vulkan`, or `libvgbm.so`.
- Zero third-party GPU `.so` drivers may be bundled inside the Oronix APK.
- `GpuCatalogLogic` ranks recommended channels first and checks Host/Guest family/channel divergence without false positives on custom imports, stock Mesa, `off`/`system` host modes, or unsupported GPUs.

### Guest Preload Shims (`libzinkkopper.so` & `libvgbm.so`)

- **`libzinkkopper.so`**: global 2-symbol (`dlsym`/`getenv`), **0 `DT_NEEDED`**, **0 Android/RELR relocs**, 0 B `.data`, 16 KB aligned; `zink_active()` gated on `/run/user/0/wl-dmabuf`; filters `VK_KHR_display`.
- Syncs Linux `< 6.0` `vkQueuePresentKHR` via host-probed `/run/user/0/wl-dmabuf-nosync`, and chains dual-`LD_PRELOAD` `dlsym` via `RTLD_NEXT` tail calls.
- **`libvgbm.so`**: opt-in Chromium/Electron virtual DRM/GBM shim, `-Wl,-Bsymbolic-functions`, **0 `DT_NEEDED`**, **0 Android/RELR relocs**, 0 B `.data`, **0 internal `JUMP_SLOT`/`GLOB_DAT`**, 16 KB aligned.
- Guards `ELECTRON_RUN_AS_NODE=1` & sibling resources inert, uses an explicit virtual FD table, and gates on host `WLGPU_CAP_DMAHEAP_IMPORT` -> `/run/user/0/wl-dmabuf-heap`.

### Host Hardware Stub (`libhardware.so`)

- `app/jni/gpu/hwstub.c` exports unversioned global `FUNC` symbols `hw_get_module` and C11 `call_once` (forwarding to `pthread_once` without `<threads.h>` so NDK 30 `__RENAME` never renames it), **0 `VERDEF`**, 16 KB aligned.

## 4. Why & Footguns

### Host Vulkan Backend Quirks

- **PanVK `avoid_sync_sem_import = 1`**: `app/jni/gpu/wlgpu_vk.c` & `app/jni/gpu/wlgpu_present.c` set `avoid_sync_sem_import = 1` on `WLGPU_MODE_PANVK`, waiting/closing `sf_rel_fd` & `src_sync_fd` **outside `g_vk_lock`** to prevent upstream `panvk-kbase` `sync_file` FD leaks and in-submit CPU stalls.
- **SysVk AFBC & barrier**: on `WLGPU_MODE_SYSVK`, probe pure-GPU AFBC AHBs (omitting `AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN` with fallback) and set `dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT` on external queue acquire barriers (`bars[0]`).

### `libhardware.so` Preload & UI Routing Traps

- **`libhardware.so` API `< 30` `call_once@LIBC_R` preload**: load `RTLD_NOW | RTLD_GLOBAL` **only** on Android API `< 30` with post-load `g_hw_global_pin` for custom Host ICDs importing `call_once@LIBC_R`; use `RTLD_LOCAL` on API `>= 30`; **never** preload for `SysVk`.
- Never emit unvalidated `guestEnv` keys (`LD_PRELOAD`/`PATH`/`ORONIX_*`) and never globally auto-restore `libvgbm.so`.
- Route clickable Home/Detail GPU badges via pure-JVM `TurnipLogic.gpuBadgeClickTarget()` / `isGpuStateActionNeeded()`.

## 5. Verification

```bash
# Native GPU C tests (slot pool, Vulkan modes + hwstub, zinkkopper, vgbm)
make test-jni
make build/wlgpu_vk_mode_test && ./build/wlgpu_vk_mode_test
make build/zinkkopper_test && ./build/zinkkopper_test
make build/vgbm_test && ./build/vgbm_test

# Pure-JVM GPU tests + architecture boundary gate
make test-java

# Android .so binary checks (0 DT_NEEDED, 0 RELR, 0 internal JUMP_SLOT, 0 VERDEF, 16KB)
make android-bins
```

### Pure-JVM Suites & Asset Sync

- Pure-JVM tests: `app/test/today/honkai/oronix/gpu/Elf64InspectLogicTest.java`, `app/test/today/honkai/oronix/gpu/GpuCatalogLogicTest.java`, `app/test/today/honkai/oronix/gpu/TurnipLogicTest.java`.
- `make sync-assets` syncs `../oronix-gpu/catalog/v2/rules-seed.json` into `app/assets/gpu/rules-seed.json` when `ORONIX_GPU_DIR` is present. See also `docs/gpu-acceleration.md`.
