[← README](../README.md) | English | [简体中文](zh-CN/benchmarks.md)

# Benchmarks & Verified Applications

This page records real-device CPU/syscall microbenchmarks, Adreno Turnip + Zink GPU benchmarks, and applications verified on Oronix.

---

## janux vs proot vs native chroot

### Test Setup & Methodology

| Parameter | Value |
| :--- | :--- |
| **Device & OS** | **OPD2413** (`SM8750P`, Android 16, Linux `6.6.118`, `aarch64`, SELinux Enforcing) via `adb shell` |
| **CPU & Frequency Lock** | `policy6` set to `performance` at `3.072 GHz`, pinned to a single prime core (`CPU 7`) via `taskset 80`; `cpuinfo_cur_freq` verified at `3072000 kHz` before and after every run |
| **Measurement Protocol** | 3 interleaved warm-cache rounds; median reported |
| **Shared Rootfs** | Identical Oronix Nix glibc rootfs (`gcc 16.2.0`, `git 2.56.1`, `python 3.14.10`, `coreutils 9.12`) across all four configurations |
| **Runtime Versions** | `libjanux.so` (`v0.4.5`) vs. Termux `proot 5.1.107.105` |

### Results (Single Locked Prime Core, `taskset 80`)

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

> [!NOTE]
> **Multi-core scheduling impact:** Pinning to a single locked core eliminates DVFS jitter and gives `proot` optimal tracer/tracee L1/L2 cache locality (a best-case lower bound for `proot`). Under normal multi-core scheduling (even across just two prime cores locked at the same `3.072 GHz` via `taskset c0`), cross-core `ptrace` IPIs roughly double `proot`'s syscall latency: `janux` leads `proot(seccomp)` by **21×** on `access`, **30×** on `/nix/store` hit, and **12.6×** on `git status`.

For an architectural comparison and same-device **OPD2413** locked-core ARM64 benchmark of `janux` vs. `tawcroot` (TAWC), plus `proot`, Termux, and VM approaches, see [Oronix vs. TAWC](./comparisons/tawc.md), [Comparison](./comparison.md), and [System Architecture](./architecture.md).

---

## Package Manager & `linkat` Benchmarks (`git`, `npm`, `pnpm`, `bun`, `pip`, `uv`)

Measured on the same **OPD2413** (`SM8750P`, Android 16 / API 36, `f2fs`) with dual prime cores locked at `3.072 GHz` (`taskset 0xc0`, `300/300` runs with **0 frequency drifts**) under realistic Android `untrusted_app` SELinux `linkat → EACCES` enforcement (`linkat_eacces_wrap` on `janux`/`tawcroot`; unwrapped `--link2symlink` on Termux `proot 5.1.107.105`):

- **End-to-end speedups:** With `copy_file_range(2)` in `host_linkat_or_copy`, `janux` beats Termux `proot --link2symlink` by **`1.95×–15.14×`** and beats `tawcroot` (`dbbb002`) by **`1.05×–3.00×`** across all 6 tools (`npm`, `pnpm`, `bun`, `uv`, `pip`, and `git`).
- **`copy_file_range` impact:** Speeds up `host_linkat_or_copy` by **`1.35×–2.08×`** on `≥ 64 KiB` files (up to `2,310–2,491 MiB/s`), accelerating `uv` by **`1.14×`** (`209.9 → 183.5 ms`) and `bun` by **`1.08×`** (`180.6 → 167.6 ms`).
- **Disk & tuning trade-offs:** Copying trades multi-project deduplication for small-file speed on `pnpm`/`uv`, while `bun install --backend=symlink` delivers both the fastest install (`158.8 ms`) and native-identical `+3.0 MiB`/project disk usage; `pnpm config set package-import-method copy` trims `pnpm` to `300.1 ms`, and `git clone --no-hardlinks` avoids Git's CVE-2022-39253 hardlink-inode check (`242.2 ms`).

See the full report, methodology, disk deduplication tables, and reproducible harness in [Package Manager & `linkat` Benchmarks](./package-manager-benchmarks.md).

---

## GPU Acceleration (Adreno 830 / Turnip + Zink)

Measured on the same **OPD2413** (`SM8750P` / Adreno 830 / Android 16). See [GPU Acceleration](./gpu-acceleration.md) for driver setup and presentation modes.

### Pipeline Progression (`Turnip v27.0.0-20261215-A8xx` / `Mesa 26.3.1`)

| Workload | Presentation Path | Result |
| :--- | :--- | :--- |
| `vkcube --wsi wayland` | UBWC + async `sync_fd` | Steady **`8.3 ms`** frame interval (**`120.0 Hz`**) |
| `glmark2-wayland -b terrain --size 1920x1080` | `wl_shm` CPU readback | **51 FPS** |
| `glmark2-wayland -b terrain --size 1920x1080` | Linear synchronous Kopper | **113 FPS** |
| `glmark2-wayland -b terrain --size 1920x1080` | UBWC + async `sync_fd` | **310 FPS** |
| `glmark2-es2-wayland` (`terrain`, `1920x1080`) | UBWC + async `sync_fd` | **268 FPS** |

### Mailbox Coalescing & Virtual Resolution (`Turnip v27.0.0-20261217-r2-A8xx` / `Mesa 26.3.2`)

Measured with Mailbox frame coalescing, physical-size AHB downsampling, and virtual resolution in native windowed presentation on `3392×2400`:

- **Full 33-scene `glmark2-wayland`** (`3393×2400`, settled `50 Hz`): score jumped from **146 → 1662** (via ADB).
- **`glmark2-es2-wayland -s 800x600`** comparing `client` (1:1) vs. `800×600@fit` (`3200×2400`, 4× HWC `DEVICE` hardware upscale):
  - `terrain` scene: **803 / 796 FPS** (5.5× over fullscreen, zero HWC upscale overhead, **`-27°C`** peak GPU temperature).
  - Full 33-scene score: **1980** (via ADB).

---

## Verified Applications & Toolchains

Verified running on the reference **OPD2413** device:

| Category | Verified Applications / Toolchains |
| :--- | :--- |
| **Desktop GUI (12)** | `kitty`, `foot`, `blender`, `vscode`, `zed`, `ghidra`, `musescore`, `wps`, `rnote`, `krita`, `osu!`, `veloren` |
| **CLI & Toolchains (10)** | `gcc`, `git`, `python`, `nodejs`, `go`, `rust`, `tmux`, `neovim`, `openssh`, `nix shell` / `nix develop` |

---

## Reproducing Benchmarks

### `janux` Microbenchmark (Linux Host)

On an `x86_64` or `aarch64` glibc Linux host (requires only `gcc`, `readelf`, and `make` — no Android SDK or JDK):

```bash
# Build and run the standalone janux regression suite
make -C janux test

# Run the microbenchmark directly (supports --markdown and --json)
make -C janux bench
make -C janux bench BENCH_ARGS="--markdown"

# Or invoke the runner script directly after building janux
./janux/test/run.sh --bench
```

See [`janux/README.md`](../janux/README.md) for compile-time feature flags and benchmark options, and [Building from Source & Testing](./building.md) for full test commands.

### GPU Smoke Test (Inside a Nix Instance)

To verify `Turnip · dmabuf` presentation and benchmark OpenGL/Vulkan throughput on a Qualcomm Adreno device, follow [Quick GPU Smoke Test & One-Click Diagnostics](./gpu-acceleration.md#quick-gpu-smoke-test--one-click-diagnostics).
