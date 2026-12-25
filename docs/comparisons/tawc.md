[← Comparison](../comparison.md) | [← README](../../README.md) | English | [简体中文](../zh-CN/comparisons/tawc.md)

# Oronix vs. TAWC (`wmww/tawc`)

> [!NOTE]
> **Verified snapshot (2026-12-25):** This comparison is audited directly against source code for **Oronix `v0.5.6`** and **TAWC post-`v8` (`commit dbbb002`)** (runtime benchmarks below were measured on `Oronix v0.5.4`, whose benchmarked `janux` CPU/path/exec/SysV paths are unchanged in `v0.5.6`). It strictly separates **shipping release features** from **debug-only / experimental / planned** work. Both projects evolve quickly — check upstream releases for the latest status.

---

## 30-Second Summary

**Oronix** and **[TAWC](https://github.com/wmww/tawc)** (Tess's Android Wayland Compositor) are the closest architectural peers on non-rooted Android today. Both move past slow `proot` (`ptrace`) and hardware-gated pKVM VMs by combining an **in-process `seccomp-bpf` + `SIGSYS` runtime**, a **built-in Wayland compositor**, **GPU hardware acceleration**, **XWayland**, and **Android Recents integration**.

Their fundamental split comes down to product focus:

- **Oronix** aims to be a **lightweight, complete Linux desktop workstation out of the box**: a **~1.4 MB Gradle-free APK** pairing a shared `/nix` multi-instance ecosystem with open-source Mesa GPU acceleration (full OpenGL 4.6 + Vulkan 1.4), true multi-window / external display / VR casting, low-latency audio, rumble gamepads, pressure stylus / tablet mode, X11 CJK IME & file DnD, and Box64 + Wine presets.
- **TAWC** aims to deliver **faithful stock Linux distributions and meticulous open-source engineering**: a **~15 MB APK** running stock Arch Linux ARM or Debian sid (`pacman`/`apt`), reusing stock Android GLES drivers via forked `libhybris` (proven on Pixel 10 PowerVR), with polished single-screen phone UX, a native Termux multi-tab terminal, built-in SSH/SFTP with encrypted relay, and F-Droid reproducible builds.

### Pick by Your Device & Workflow

- **Choose Oronix** if you:
  - Have a **Qualcomm Snapdragon (Adreno)** or supported **MediaTek Dimensity / Xiaomi XRing O1 (experimental Mali v6–v14)** device and need **full Desktop OpenGL 4.6 + Vulkan 1.4** for **VS Code / Electron, Blender, Krita, Qt/KDE apps, games, or Box64 + Wine + DXVK**;
  - Want **audio, rumble gamepads, stylus/tablet mode, split-screen multi-window rendering, external monitor projection, or browser/VR streaming (Aquicast)**;
  - Prefer **one-click presets, a graphical Package Store, mirror fallback, per-package rollback**, and zero-duplication multi-instance Nix;
  - Use an OEM ROM sensitive to repeated `execve` storms (such as **ColorOS 16**), or need out-of-the-box Android IME and drag-and-drop in X11 apps.
- **Choose TAWC** if you:
  - Prefer **stock Arch Linux ARM or Debian** (`pacman`/`apt`, standard FHS layout, no Nix) and want single-archive full-distro export/import (`.tawc.tar.zst`);
  - Use a **Pixel 10 (PowerVR)** or another ARM64 GPU without open-source direct Mesa drivers and want stock-driver **GLES acceleration** for Firefox or GTK apps;
  - Primarily use Linux on a **single phone screen** and value in-window modal dialogs, a native Termux multi-tab terminal, or **built-in SSH/SFTP (with public relay)** for remote dev;
  - Prioritize **F-Droid byte-for-byte reproducible builds** and strict fail-closed PGP/Minisign distro bootstrap verification.

---

## At a Glance

| Dimension | **Oronix** (`v0.5.6`) | **TAWC** (`v8` / `dbbb002`) |
| :--- | :--- | :--- |
| **Distro & Packages** | Stage-0 Alpine + **shared `/nix`** + 1-click presets + GUI Store + per-package rollback | Stock **Arch ARM / Debian sid** (`pacman`/`apt`) + full Zstd export/import |
| **GPU Stack (Shipping)** | Open-source **Mesa Turnip (Adreno)** + exp. **PanVK / Mode 2A (Mali v6–v14)** + Zink | Forked **`libhybris`** loading stock Android drivers (`gfxstream`/`zink` are debug-only, excluded from Release) |
| **Graphics APIs** | **OpenGL 4.6 + Vulkan 1.4 + GLES 3.2** | **GLES 3.2 + stock Vulkan (no Desktop OpenGL)** |
| **SoC GPU Reach** | Adreno stable; Mali v6–v14 exp.; PowerVR/Xclipse/XRing O3 fall back to CPU | Broad vendor reach on ARM64 (proven on Adreno, Mali, **Pixel 10 PowerVR**) |
| **Runtime & Speed** | `janux`: pure userspace `exec` + path/Nix caches (**1.7–6.9× faster** paths, **1.1–1.3×** spawn/build on Snapdragon 8 Elite); real `bwrap` + OverlayFS | `tawcroot`: kernel re-exec `execveat` (triggers ColorOS 16 kills); rock-solid POSIX signals, hardlinks & SysV IPC |
| **Windows & Screens** | Independent `ASurfaceControl` layers; **true split-screen, external display, Aquicast multi-workspace VR cast** | Single foreground render (no external display / casting); **excellent single-screen modal scrim & zero-flash launch** |
| **X11 (XWayland)** | Per-instance Nix `xwayland-satellite` (strong isolation, **X11 IME & DnD**, CPU 2D) | Bundled Bionic `Xwayland` (**zero-copy X11 GLES via `TAWC-DRI`**, solid popups; shared `:0`, no X11 IME/DnD) |
| **Audio / Gamepad / Stylus / x86** | **All shipping** (AAudio playback + opt-in mic, 16-slot rumble gamepad, `zwp_tablet_v2` + Tablet Mode, Box64+Wine preset) | **Not implemented** (audio & x86 remain in `plans/`; gamepads & tablet protocol explicitly out of scope) |
| **Terminal & Remote** | Offline `xterm.js` WebView; **Aquicast graphical/VR streaming** | **Native Termux multi-tab terminal** (`chsh` aware); **built-in SSH/SFTP + encrypted relay** |
| **Android Integration** | Standard **`xdg-desktop-portal`** (OpenURI/FileChooser/dark mode) + zero-permission **SAF Files provider** + text/image clipboard & DnD | **`ando` CLI bridge** + visual `:ro` bind UI + **zero-Toast lazy text clipboard** |
| **APK, Build & Distribution** | **~1.4 MB**, Gradle-free, zero AndroidX, full 16 KB alignment; GPL-3.0 / Commercial; EN + ZH | **~15 MB** (unstripped symbols), Gradle + Kotlin + Rust; **F-Droid reproducible builds**; GPL-3.0 APK; English-only |

---

## Five Everyday Questions, Explained Plainly

### 1. What Linux environment do I get, and how do I install software?

- **Oronix prioritizes low-friction multi-instance Nix:** All instances share a single `/nix` store, so creating a second environment takes seconds with zero duplicate downloads. Installs run with `--max-jobs 0` by default to prevent accidental on-phone C/C++ compilation, paired with 10 one-click presets (Starter + Niri Desktop, Dev, Blender+Krita, Vulkan AI, WPS, Box64+Wine), a graphical Store, mirror fallback, and per-package rollback. The trade-off is Nix's non-FHS layout (mitigated by `nix-ld` and `buildFHSEnv`) and no full-instance offline export archive yet.
- **TAWC prioritizes traditional stock distros:** You get genuine Arch Linux ARM or Debian sid with `pacman` or `apt`, standard FHS paths, aggressive NAND trimming (stripping firmware, kernel modules, docs), and production-grade `.tawc.tar.zst` full-instance export/import with trailing SHA-256 verification. The trade-off is CLI-first setup, zero cross-instance storage deduplication, and no atomic package rollback.

### 2. Which GPUs work, and why do some desktop apps run on one but not the other?

This is the single biggest day-to-day difference — a clean trade-off between **full Desktop OpenGL compatibility** and **broad stock-driver hardware coverage**:

- **Oronix (Open-source Mesa + Zink):** Guests stay pure `glibc`/Nix and run upstream **Turnip (Qualcomm Adreno)** or experimental **PanVK (Mali v6–v14)** with Mesa Zink, exposing **OpenGL 4.6, Vulkan 1.4, and GLES 3.2**. Even older Snapdragon devices whose stock Android drivers are stuck on Vulkan 1.1 get modern Vulkan 1.4. As a result, **VS Code / Electron (ANGLE Vulkan), Firefox, Blender, Krita, Qt/KDE, and Box64 + Wine + DXVK** all run hardware-accelerated. On GPUs without open-source direct drivers (Pixel 10 PowerVR, Samsung Xclipse, Mali-G2 v15), Oronix safely falls back to CPU rendering.
- **TAWC (`libhybris` reusing stock Android drivers):** TAWC's shipping release loads the phone's own Bionic Android GLES/Vulkan drivers inside `glibc` processes via a heavily patched `libhybris` fork. Its big advantage is **vendor reach**: any ARM64 phone with working Android drivers — including **Pixel 10 (PowerVR)** and **Mali-G715 (120 FPS)** — gets zero-copy GLES acceleration, plus zero-copy X11 GLES via TAWC's custom `TAWC-DRI` Xwayland patch. However, stock Android drivers **lack Desktop OpenGL**:
  - Desktop GL apps (Blender, Krita, many desktop tools/games) have no hardware GL path;
  - TAWC's own `issues/` document that **Chromium's GPU process crashes and falls back to software**, **Qt Quick fails with 0 matching EGLConfigs**, and older Snapdragon stock drivers remain locked at Vulkan 1.1;
  - Bridging `glibc` and `bionic` in one process requires ongoing maintenance against Android 14–16 Bionic TLS and linker namespace changes.
  - *(Note: TAWC also has experimental `gfxstream-bridge` and `libhybris-zink` backends in-tree, but both are excluded from Release APKs and remain WIP.)*

### 3. Which runtime is faster — and why does it matter on some OEM ROMs?

Both runtimes pass hot syscalls (`getpid`, `pipe`, `read`/`write`) straight through to the Linux kernel at near-native speed, leaving legacy `proot` far behind. Their key divergence is how they execute new processes and resolve paths:

- **Oronix (`janux`)** performs **pure in-process userspace `exec`** (zero host kernel `execve` calls after initial launch) combined with cross-process directory caching and an immutable `/nix/store` cache. Beyond speeding up deep paths and spawns, this yields a major real-world bonus: on OEM ROMs such as **ColorOS 16** whose kernel security guard kills bursts of `execve` calls from `/data` (tracked in TAWC issue `#36`), **`janux` is naturally immune**.
- **TAWC (`tawcroot`)** re-executes itself via kernel `execveat("/proc/self/exe")` on every guest `exec`. Letting the kernel handle thread teardown, memory unmapping, and `vfork` is cleaner and simpler, at the cost of slower process spawning and path lookups (TAWC plans a move to userspace `exec` in `plans/tawcroot-userspace-exec.md`, not yet started).

#### Same-Device Head-to-Head Benchmark (Android `arm64-v8a`, Locked Prime Core)

Rather than comparing numbers from different machines, we cross-compiled both runtimes as uninstrumented `-O2` `arm64-v8a` release binaries with the same Android NDK r30 (`libjanux.so` 229 KB vs. `libtawcroot.so` 177 KB) and ran them on the **exact same Snapdragon 8 Elite tablet (`OPD2413`)** used in [Benchmarks](../benchmarks.md), pinned to a single prime core (`CPU 7`, `taskset 80`) locked at **`3.072 GHz`** (**0 frequency drifts** verified across all 30 runs), median of 5 interleaved rounds — covering **TAWC's own unmodified `tawcroot-perf`** plus real Nix workloads:

> **Setup:** **OPD2413** (`SM8750P` Snapdragon 8 Elite · Android 16 · Linux `6.6.118` · `aarch64` · SELinux Enforcing) · `policy6` locked at `3.072 GHz` (`taskset 80`) · `Oronix v0.5.4` vs. `TAWC dbbb002` · identical Nix rootfs (`glibc 2.44`, `gcc 16.2.0`, `git 2.56.1`, `python 3.14.10`, `coreutils 9.12`; `/nix` placed inside the shared rootfs tree for all three so path resolution is strictly apples-to-apples).

| Workload (Source) | `native chroot` | **`janux` (Oronix)** | **`tawcroot` (TAWC)** | `janux` vs. `tawcroot` |
| :--- | ---: | ---: | ---: | ---: |
| `getpid` hot path (`tawcroot-perf`) | 98.1 ns | **112.2 ns** | **110.8 ns** | **0.99×** (tie) |
| `pipe` r/w × 100k | 47.7 ms | **50.3 ms** | **49.1 ms** | **0.98×** (tie) |
| `readdir_entries` (`tawcroot-perf`) | 238.8 ns | **266.4 ns** | 273.5 ns | **1.03×** (tie) |
| `stat` shallow (`tawcroot-perf`) | 694.3 ns | **1,873.4 ns** | 4,904.0 ns | **2.62× faster** |
| `open_read_close` (`tawcroot-perf`) | 2,022.8 ns | **3,319.3 ns** | 6,289.0 ns | **1.89× faster** |
| `create_write_unlink` (`tawcroot-perf`) | 19.62 µs | **21.67 µs** | 27.68 µs | **1.28× faster** |
| `fork_exec_wait` (`tawcroot-perf`) | 287.2 µs | **509.5 µs** | 646.2 µs | **1.27× faster** |
| `access` shallow × 20k | 9.2 ms | **32.6 ms** | 57.2 ms | **1.75× faster** |
| `access` deep (depth=6) × 20k | 14.8 ms | **38.8 ms** | 120.3 ms | **3.10× faster** |
| `/nix/store` hit (depth=6) × 20k | 16.7 ms | **45.0 ms** | 147.9 ms | **3.29× faster** |
| `/nix/store` negative `ENOENT` × 20k | 15.3 ms | **20.9 ms** | 143.0 ms | **6.86× faster** |
| `true` spawn × 200 (`coreutils 9.12`) | 105.7 ms | **168.8 ms** | 193.8 ms | **1.15× faster** |
| `git status` (500 files) × 20 | 31.2 ms | **71.5 ms** | 93.6 ms | **1.31× faster** |
| `python3` startup + import × 10 | 171.0 ms | **182.7 ms** | 195.0 ms | **1.07× faster** |
| `gcc -O2` × 5 (`gcc 16.2.0`) | 470.6 ms | **522.0 ms** | 583.5 ms | **1.12× faster** |
| SysV `shm` × 500 *(Android has no SysV)* | N/A (`ENOSYS`) | **16.0 ms** | 35.5 ms | **2.22× faster** |
| SysV `sem` op pair × 5000 *(Android has no SysV)* | N/A (`ENOSYS`) | **40.4 ms** | 162.4 ms | **4.02× faster** |

**Reading the results:**
- Both runtimes tie on untrapped syscalls (`getpid`, `pipe`, `readdir` at ~1.03–1.14× native), putting both far ahead of legacy `proot`.
- `janux` leads by **1.7×–3.3×** on path resolution and deep trees, **6.86×** on immutable `/nix/store` negative lookups (only 1.36× native), and **1.07×–1.31×** on real `fork+exec`, `git status`, `gcc -O2`, and `python3` startup.
- On SysV IPC (compiled out of Android kernels), `janux`'s in-process shared mapping beats `tawcroot`'s `ipc_broker` daemon by **2.2×–4.0×** — while `tawcroot` trades that IPC round-trip for full `msg*` queues, in-memory `/dev/shm`, and instant `SO_PEERCRED` `SEM_UNDO` recovery.
- On supplementary Linux `x86_64` host microbenchmarks (expandable below), `tawcroot` essentially ties on `posix_spawn` (`1.03×`, keeping `CLONE_VFORK` via handoff) and runs faster on writable uncached store misses and unblocked `mprotect(PROT_EXEC)` (which `janux` conditionally traps to support Android Wine `execmod` fallback).

### 4. What is daily desktop & mobile usage like?

The two apps are strikingly complementary in day-to-day polish:

- **Oronix shines as a full multi-screen workstation:**
  - **Multi-window & external screens:** Independent `ASurfaceControl` layers enable simultaneous split-screen / freeform rendering, per-window custom resolution/DPI, dedicated **external monitor projection** (with phone-as-touchpad / Graphics Tablet Mode), and **Aquicast v1.3** (low-latency multi-workspace browser/VR streaming).
  - **Complete peripherals & media:** Built-in low-latency AAudio playback & opt-in microphone capture, soft-keyboard virtual-modifier shortcuts, customizable host shortcuts & physical key remapping (plus an optional zero-network KeyBridge companion APK for OS-hijacked tablet shortcuts), 16-slot virtual rumble gamepads, pressure/tilt stylus (`zwp_tablet_v2`), screen trackpad, Pointer Lock / relative mouse, bidirectional text + image clipboard, host-to-guest file drag-and-drop, and an **X11 IME bridge** for out-of-the-box CJK soft-keyboard input in X11 apps.
  - **Desktop portals & diagnostics:** `xdg-desktop-portal` (open links in Android browser, file choosers, dark-mode sync), zero-permission Android Files provider (SAF), bilingual EN/ZH UI, in-app Android 12+ kill triage, and redacted diagnostics.
- **TAWC shines in single-screen phone ergonomics, terminal & remote SSH:**
  - **Clean single-screen dialogs & launches:** Child dialogs ("Open File", "Preferences") and X11 popups render centered inside the parent Activity over a translucent scrim — avoiding extra Android Recents cards and task-switch animations. Tapping an app icon opens a `LaunchSplash` placeholder immediately in the final Activity, handing off cleanly to the first frame (or showing crash logs inline).
  - **Native terminal & built-in SSH:** Embeds Termux's native Canvas multi-tab terminal (with dual-row extra keys and `chsh` support) plus a zero-config **embedded SSH/SFTP server** (excluding cellular interfaces, supporting 3-word one-time passwords / GitHub keys and an end-to-end encrypted public relay).
  - **Idle efficiency & quiet clipboard:** Socket-activated compositor (~7 ms cold start, auto-stops 1 s after the last GUI closes) and lazy text clipboard reads that avoid Android 12+ "pasted from clipboard" Toast spam.

### 5. APK size, distribution, and security model

- **Oronix:** Gradle-free, zero AndroidX, pure Java 11 + C, **~1.4 MB** Release APK with all 8 `.so` binaries **16 KB page-aligned** and zero bundled GPU drivers or Xwayland (plus an optional `~50 KB` zero-permission KeyBridge companion APK); dual-licensed under **GPL-3.0-only / Commercial**.
- **TAWC:** Gradle + Kotlin + Material3 + Rust, bundling unstripped `libhybris` and Bionic `Xwayland` (**~15 MB** Release APK; full 16 KB alignment still pending); ships **F-Droid byte-for-byte reproducible builds** with strict fail-closed PGP/Minisign bootstrap verification; **GPL-3.0-only** APK (due to `termux-extrakeys`).
- **Shared boundary:** Both run inside Android's `untrusted_app` sandbox (not a VM) and effectively disable nested Chromium/Electron sandboxes due to shared `seccomp` filters (see [Security & Limitations](../security-and-limitations.md)).

---

## Technical Deep Dive (Expandable)

<details>
<summary><b>Under the hood: Runtime comparison (<code>janux</code> vs. <code>tawcroot</code>)</b></summary>

| Mechanism | `janux` (Oronix) | `tawcroot` (TAWC) |
| :--- | :--- | :--- |
| **Binary format** | Unity Build `-static-pie` (0 relocs, preserves ASLR) | Multi-TU non-PIE `ET_EXEC` (fixed base for 2-IP seccomp allowlist across re-exec) |
| **`execve` path** | Pure in-process userspace ELF loader; 16 KiB misaligned segment fallback + Wine `execmod` atomic `mremap` + Box64 binfmt | Kernel `execveat("/proc/self/exe")` + memfd state handoff; rejects 16 KiB misaligned ELF (`-EINVAL`), no Wine `execmod` or Box64 |
| **Blocking syscalls & signals** | Blocking calls execute synchronously inside `SIGSYS` handler | **PC Rewind + 256-slot lock-free Handoff Trampoline + static blocking audit** — async signals (`SIGINT`/`SIGTERM`) never masked while blocked |
| **Containers & nested seccomp** | **4,244 LOC dynamic Mount NS + userspace OverlayFS** (runs real `bwrap` / `buildFHSEnv`) + **real userspace nested `seccomp` cBPF VM** | Denies `mount`/`unshare` (`-EPERM`); guest `seccomp()` validates and returns fake success |
| **Paths & hardlinks** | Zero resident hidden FDs; 3-tier path cache + `/nix/store` cache; lexical `..`; SELinux-denied hardlinks fall back to full file copy | 96 high reserved dirfds; strict `fs/namei.c` semantics (36,000 `openat2` fuzz checks); native `:ro` binds; **crash-recoverable journaled `linkstore`** + virtual `CAP_DAC_OVERRIDE` (`rescue.c`) |
| **IPC, `/dev/shm` & `/proc`** | Daemon-free (shared mmap SysV `shm`/`sem`, no `msg`); cross-process `/proc/net/tcp[6]` & virtual gamepad `jx_vinput`; `--no-fake-root`/`--user` support | On-demand `ipc_broker` implementing full **SysV `msg`/`sem`/`shm` + in-memory `/dev/shm` + `/proc/sysvipc/*`** (instant `SO_PEERCRED` `SEM_UNDO`); rewrites `/proc/self/maps`; `AF_UNIX` zero-`recvmsg`-trap `rtnetlink`; all files hardcoded uid `0` (breaks PostgreSQL) |
| **Firefox ≥155 SELinux fix** | Scoped `F_DUPFD` + kernel `F_SEAL_FUTURE_WRITE` (zero-copy in-memory, `<5.1` fallback) | Migrates unmapped memfd to `O_TMPFILE` + mode-bit seals (true `O_RDONLY`, disk copy) |

</details>

<details>
<summary><b>Under the hood: Wayland compositor, XWayland & graphics pipeline</b></summary>

| Mechanism | Oronix (`libwlbridge.so` + `wlgpu_*`) | TAWC (`libcompositor.so` Rust Smithay) |
| :--- | :--- | :--- |
| **Stack & threading** | ~13.4K LOC pure C11, zero external Wayland/XKB deps; single `poll()` loop + strict non-blocking `g_lock` decoupling | ~13.9K LOC Rust + forked Smithay 0.7 + `libxkbcommon` + `resvg`; `calloop` single-thread Actor + resident `activation` / `tawc-vsync` / parallel `gl-init` |
| **Presentation path** | `zwp_linux_dmabuf_v1` → 1 async Host Vulkan blit → 4-slot Linear AHB → **per-surface `ASurfaceControl` to HWC (0 Host GLES passes)** | `android_wlegl` client-allocated compressed AHB (0 blit) → `AHardwareBuffer_createFromHandle` → **Smithay `GlesRenderer` GLES2 pass** → `SurfaceView` |
| **Distinctive protocols** | `linux-dmabuf`, `relative-pointer`, `pointer-constraints`, `pointer-gestures`, `tablet-v2`, `primary-selection`, `xdg-dialog`, Host→Guest DnD *(both ship `wp_presentation` v1)* | `xdg_wm_base` v6 `Suspended`, `wp_cursor_shape_v1`, `kde-server-decoration`, `xdg-output`, `android_wlegl`, `xwayland_shell_v1` *(both ship `wp_presentation` v1)* |
| **XWayland, IME & clipboard** | Per-instance Nix `xwayland-satellite -glamor none` + host `X11ImeBridge`/`X11DndBridge`; Wayland IME batches `done()` + `set_cursor_rectangle`; text + image clipboard | Bundled Bionic `Xwayland 24.1.11` + 11 patches (`TAWC-DRI v0.3` zero-copy X11 GLES) on shared `:0 -ac`; Wayland IME with `setComposingRegion`/`wireCursor`/Qt echo guard; lazy text clipboard + `tty_nr` `data-control` gate |

</details>

<details>
<summary><b>Supplementary benchmark: Linux <code>x86_64</code> host (<code>bench.c</code> 15 metrics) & build flags</b></summary>

In addition to the Android ARM64 measurements above, we cross-checked both runtimes on **AMD Ryzen 9 7940HX · Linux `6.18.67` (`x86_64`) · `gcc 16.2.0`**, pinned to one core (`taskset -c 0`), uninstrumented `-O2`, median of 7 interleaved rounds (`Native` ran inside the identical rootfs via `unshare -rm chroot`). The ratios closely mirror ARM64 and additionally expose `posix_spawn`, writable-dir misses, and unblocked `mprotect(PROT_EXEC)`:

| `janux/test/bench.c` Workload (`x86_64` host) | Native (ns/op) | **`janux` (ns/op)** | **`tawcroot` (ns/op)** | `tawcroot / janux` |
| :--- | ---: | ---: | ---: | ---: |
| `getpid` | 97.1 | **116.0** | **114.7** | 0.99× |
| `pipe_rw` | 378.0 | **414.0** | **418.1** | 1.01× |
| `stat` (`/etc/os-release`) | 560.7 | **2,597.5** | 4,966.4 | **1.91×** |
| `access` (`/etc/os-release`) | 449.9 | **2,612.9** | 4,000.7 | **1.53×** |
| `open_close` | 1,361.8 | **3,445.8** | 5,704.5 | **1.66×** |
| `stat_deep` (depth=6) | 729.9 | **2,794.7** | 7,978.0 | **2.85×** |
| `access_deep` (depth=6) | 628.8 | **2,802.6** | 7,008.2 | **2.50×** |
| `open_deep` (depth=6) | 1,532.2 | **3,648.9** | 8,862.4 | **2.43×** |
| `nix_store_hit` (immutable RO) | 587.4 | **2,868.1** | 6,349.3 | **2.21×** |
| `nix_store_enoent_hit` (negative) | 494.5 | **1,482.2** | 6,201.7 | **4.18×** |
| `nix_store_miss` (writable dir) | 439.1 | 6,286.5 | **4,956.9** | 0.79× |
| `posix_spawn_true` (dynamic glibc) | 251,557.0 | **638,280.7** | 656,688.4 | **1.03×** |
| `sysv_shm_cycle` | 9,669.5 | **52,059.3** | 58,804.6 | **1.13×** |
| `sysv_sem_op_pair` | 438.1 | **10,515.2** | 24,738.1 | **2.35×** |
| `execmod_fallback` (unblocked host) | 663.7 | 2,293.9 | **736.4** | 0.32× |

- **Android ARM64 flags:** Both compiled with NDK r30 `aarch64-linux-android29-clang` `-O2` and stripped — `libjanux.so` using `Makefile` release flags (`-DJANUX_ENABLE_TEST_HOOKS=0 -static-pie -Wl,-z,max-page-size=16384`, 229 KB); `libtawcroot.so` using `make -C tawcroot ABI=aarch64 tawcroot` (177 KB).
- **Linux `x86_64` flags:** `janux` `-O2 -DJANUX_ENABLE_TEST_HOOKS=0 -static-pie` (225 KB); `tawcroot` `make -C tawcroot ABI=host UBSAN= tawcroot` (226 KB).

</details>

---

## Where TAWC Shines

TAWC is a genuinely impressive peer project, and several of its engineering choices set a high bar for the ecosystem:

- **Rigorous kernel-semantics & verification discipline:** `tawcroot`'s non-blocking signal handoff trampoline, 36,000-path differential fuzzing against kernel `openat2(RESOLVE_IN_ROOT)`, per-syscall `SIGKILL` crash-recovery tests for `linkstore`, and 29-module on-device/AVD E2E suite are outstanding.
- **Thoughtful single-screen phone UX:** Inline modal dialogs with a translucent scrim, zero-flash `LaunchSplash` handoff, zero-Toast lazy clipboard reads, and focused-terminal `tty_nr` gating for `data-control`.
- **Pragmatic non-Mesa GPU reach:** Bringing up stock GLES acceleration on Pixel 10 (PowerVR) and mapping out the Android `untrusted_app` boundaries for future Virtio-GPU/AHB bridges.
- **Developer & open-source distribution polish:** Native multi-tab Termux terminal, built-in encrypted SSH/SFTP relay, full `.tawc.tar.zst` export/import, fail-closed PGP/Minisign bootstrap checks, and F-Droid reproducible builds.

For the broader landscape (including `nix-on-droid`, Termux + `proot-distro`, and Android Linux Terminal / AVF), see [How Oronix Compares](../comparison.md).
