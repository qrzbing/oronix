# Oronix Package Manager & `linkat` Benchmark Harness

Reproducible host-driven Android `arm64-v8a` benchmark suite comparing **Oronix (`janux`)** (pre- and post-`copy_file_range`), **`native chroot`**, **`tawcroot` (`linkstore`)**, and **Termux `proot --link2symlink`** across `git`, `npm`, `pnpm`, `bun`, `pip`, and `uv` under realistic Android `untrusted_app` SELinux `linkat → EACCES` enforcement.

For the full analysis and results, see:
- English report: [`docs/package-manager-benchmarks.md`](../../docs/package-manager-benchmarks.md)
- 简体中文报告: [`docs/zh-CN/package-manager-benchmarks.md`](../../docs/zh-CN/package-manager-benchmarks.md)

---

## Directory Layout

| Path | Purpose |
| :--- | :--- |
| [`run-android-bench.sh`](./run-android-bench.sh) | End-to-end ADB benchmark driver (pushes binaries, clones isolated Stage-0 rootfs, runs 5-runtime `linkat` self-test, warms offline caches, locks dual prime cores, runs microbenchmark + 6-tool timing matrix + multi-project disk matrix, pulls NDJSON, cleans up & restores CPU governor via traps). |
| [`linkat_eacces_wrap.c`](./linkat_eacces_wrap.c) | Minimal 6-instruction `aarch64` `seccomp-bpf` wrapper denying `__NR_linkat (37)` with `SECCOMP_RET_ERRNO \| EACCES (13)` to reproduce Android `untrusted_app` SELinux hard-link denial for `janux` and `tawcroot` (intentionally **not** applied to `proot --link2symlink` due to `RET_ERRNO < RET_TRACE` priority). |
| [`analyze.py`](./analyze.py) | Standalone Python 3 analyzer that prints Markdown tables (microbenchmark, wall-clock matrix, Round 0 vs steady-state, disk deduplication, anomalies) from a benchmark JSON file. |
| [`fixtures/package.json`](./fixtures/package.json) | Pinned 13-dependency JS/TS manifest (~260 resolved packages, ~5,836–5,922 files, 94.21 MiB). |
| [`fixtures/requirements-locked.txt`](./fixtures/requirements-locked.txt) | Pinned 27-wheel Python manifest (FastAPI, Pydantic v2, NumPy/OpenBLAS, SQLAlchemy, HTTPX, Rich; 2,411 files / 80.07 MiB in `uv`, 4,044 files / 111.60 MiB in `pip`). |
| [`results/opd2413-20261225.json`](./results/opd2413-20261225.json) | Complete raw & summarized dataset recorded on OPD2413 (`SM8750P`, Android 16 / API 36, `3.072 GHz` locked, 300/300 runs with 0 frequency drifts). |

---

## Re-Analyzing Existing Results (No Device Required)

```bash
python3 tools/bench-pkg-managers/analyze.py \
  tools/bench-pkg-managers/results/opd2413-20261225.json
```

---

## Reproducing on a Rooted Android `arm64-v8a` Device

### Prerequisites

1. **Host tools:** `adb`, `python3`, and Android NDK (`aarch64-linux-android29-clang`) if building binaries from source.
2. **Target device:** Rooted `arm64-v8a` Android device (`adb shell su -c id`) with an existing Oronix Nix instance under `/data/data/today.honkai.oronix/files/` (the script clones only the Stage-0 skeleton into `/data/local/tmp/oronix-pkgbench` and never mutates the live instance).
3. **Prepared `--bin-dir`** (default `/tmp/oronix-pkgbench/bin`) containing:
   - `libjanux-base.so` (pre-`copy_file_range`, e.g. commit `797b5ba`, built via `make android-bins`)
   - `libjanux-cfr.so` (with `copy_file_range`, e.g. commit `34895d4` or later, built via `make android-bins`)
   - `libtawcroot.so` (e.g. `wmww/tawc` commit `dbbb002`, built via `make -C tawcroot ABI=aarch64 tawcroot`)
   - `linkat_eacces_wrap` (cross-compiled from [`linkat_eacces_wrap.c`](./linkat_eacces_wrap.c)):
     ```bash
     aarch64-linux-android29-clang -O2 -static -Wall -Wextra \
       -o /tmp/oronix-pkgbench/bin/linkat_eacces_wrap \
       tools/bench-pkg-managers/linkat_eacces_wrap.c
     ```
   - `proot-termux/` (Termux `proot 5.1.107.105` bundle containing `bin/proot`, `lib/libtalloc.so*`, `lib/libandroid-shmem.so`, `libexec/proot/loader`, `libexec/proot/loader32`).

### Running the Suite

```bash
./tools/bench-pkg-managers/run-android-bench.sh \
  --bin-dir /tmp/oronix-pkgbench/bin \
  --out-dir /tmp/oronix-pkgbench/out \
  --policy policy6 \
  --freq-khz 3072000 \
  --taskset-mask c0
```

Useful options (see `./tools/bench-pkg-managers/run-android-bench.sh --help`):
- `--policy`, `--freq-khz`, `--taskset-mask`: Adjust cpufreq policy, locked frequency, and CPU affinity mask for your SoC.
- `--npm-registry`, `--pypi-index`: Override mirror URLs used once during offline fixture warm-up.
- `--keep-remote`: Keep `/data/local/tmp/oronix-pkgbench` on the device after pulling raw NDJSON outputs (`microbench_linkat.ndjson`, `matrix_timings.ndjson`, `disk_usage.ndjson`).

### Safety Guarantees

- Never modifies `/data/data/today.honkai.oronix/files/instances/nix`.
- Fetches Nix tools with `--max-jobs 0 --no-link` and restores original app UID/GID and SELinux labels on any newly fetched store entries and Nix DB.
- Uses `EXIT`/`INT`/`TERM` traps to unmount all `chroot` bind mounts and restore the original cpufreq governor, min/max frequencies, and `msm_performance` parameters.
