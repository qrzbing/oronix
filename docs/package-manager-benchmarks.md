[← Benchmarks](./benchmarks.md) | [← README](../README.md) | English | [简体中文](zh-CN/package-manager-benchmarks.md)

# Package Manager & `linkat` Benchmarks (`git`, `npm`, `pnpm`, `bun`, `pip`, `uv`)

> [!NOTE]
> **Verified on real hardware (2026-12-25):** All measurements on this page were recorded on **OPD2413** (`SM8750P`, Android 16 / API 36, Linux `6.6.118`, `f2fs`) with dual prime cores locked at **`3.072 GHz`** (`300/300` timed runs verified with **0 frequency drifts**). Every number can be cross-checked directly against the raw dataset [`tools/bench-pkg-managers/results/opd2413-20261225.json`](../tools/bench-pkg-managers/results/opd2413-20261225.json) via [`analyze.py`](../tools/bench-pkg-managers/analyze.py).

---

## TL;DR

Android's `untrusted_app` SELinux policy denies the `linkat(2)` hard-link syscall with `-EACCES`. Modern package managers (`pnpm`, `bun`, `uv`) and `git clone --local` rely heavily on hard links, so rootless Linux runtimes handle that denial in very different ways:

- **`janux` (Oronix)** falls back to an in-kernel file copy via `copy_file_range(2)` inside `host_linkat_or_copy` (with automatic `read`/`write` fallback on Android `< 14`).
- **`tawcroot` (TAWC)** emulates hard links via a journaled symlink + refcount store (`linkstore`).
- **`proot --link2symlink`** emulates hard links via `ptrace`-rewritten `.l2s.*` symlinks.

On real offline package-manager and Git workloads on **OPD2413**:

- **Fastest across all 6 tools:** **`janux` (`copy_file_range`)** beats Termux `proot --link2symlink` by **`1.95×–15.14×`** and beats `tawcroot` (`dbbb002`) by **`1.05×–3.00×`** across `git`, `npm`, `pnpm`, `bun`, `pip`, and `uv` (staying within **`1.00×–1.78×`** of `native chroot` on every package manager).
- **Impact of `copy_file_range` (`34895d4`):** Replacing `janux`'s legacy 4 KiB `read`/`write` loop with kernel `copy_file_range(2)` speeds up `host_linkat_or_copy` by **`1.35×–2.08×`** on files `≥ 64 KiB` (up to **`2,310 MiB/s`** on 1 MiB 1st-link and **`2,491 MiB/s`** on 16 MiB 2nd-link), delivering **`1.14×`** faster `uv` installs and **`1.08×`** faster `bun` installs with zero configuration changes.
- **Why copy beats link-emulation on real trees:** Over **75%** of `node_modules` files (and **96.8%** `≤ 64 KiB`) are small files (`≤ 4 KiB`), where `janux_cfr` is **`2.38×–4.82×`** faster per `linkat` call than `tawcroot` and `proot --link2symlink`.
- **Honest disk trade-off:** Because `janux` copies instead of sharing inodes, multi-project `pnpm` (`+115.9 MiB`/project), `bun` default (`+112.9 MiB`/project), and `uv` (`+86.4 MiB`/project) use more storage than `tawcroot` or `proot --link2symlink` deduplication. For Bun projects, **`bun install --backend=symlink`** eliminates that trade-off completely — achieving both the **fastest install (`158.8 ms`, `3.00×` faster than `tawcroot`, `7.50×` faster than `proot`)** and **native-identical `+3.0 MiB`/project disk usage**.

---

## Experimental Methodology

### Hardware, OS & Frequency Locking

| Parameter | Configuration |
| :--- | :--- |
| **Device & SoC** | **OPD2413** (`OP615EL1`, Qualcomm `SM8750P` / Snapdragon 8 Elite) |
| **OS & Kernel** | Android 16 (API 36), `Linux 6.6.118-android15-8-gc4127a25dcf3-ab15863337-4k #1 SMP PREEMPT aarch64` |
| **Filesystem** | `/data` on `f2fs` (`rw,lazytime,nosuid,nodev,noatime,inline_data,inline_dentry,extent_cache,inlinecrypt`) |
| **CPU Pinning & Clock Lock** | `policy6` dual prime cores (`CPU 6, 7`, `taskset 0xc0`), `scaling_governor=performance`, locked at **`3.072 GHz`** (`3072000 kHz`) with `msm_performance` override `6:3072000 7:3072000` |
| **Drift Verification** | `cpuinfo_cur_freq` checked immediately before and after every timed run: **`300 / 300`** runs locked at `3072000 kHz` (**0 frequency drifts**) |

Why dual prime cores (`CPU 6+7`, `taskset 0xc0`) instead of a single core? Real package managers (`pnpm`, `bun`, `uv`, `npm`) spawn parallel worker threads, and `proot` runs a separate tracer process alongside its tracee; locking both prime cores at the exact same `3.072 GHz` preserves realistic concurrency without big.LITTLE core migration or DVFS jitter.

### Exact Tested Binaries & Toolchain Versions

All three `seccomp`/`SIGSYS` binaries (`libjanux-base.so`, `libjanux-cfr.so`, `libtawcroot.so`) and `linkat_eacces_wrap` were compiled with the same **Android NDK r30** at `-O2` (uninstrumented release builds):

| Binary / Runtime | Revision / Version | Size | SHA-256 | Notes |
| :--- | :--- | ---: | :--- | :--- |
| `libjanux-base.so` | Oronix `797b5ba` | 234,496 B | `483dfb1a305a2dfdc97ae6937797f62040f70793be26fddb53156287b1e2c819` | Legacy 4 KiB `read`/`write` `host_linkat_or_copy` fallback |
| `libjanux-cfr.so` | Oronix `34895d4` | 234,808 B | `26cd071403c97bd3c63e03716dcfb9badfa6f5c8c70264946c91f21d9b0bd0d0` | Kernel `copy_file_range(2)` `host_linkat_or_copy` fallback |
| `libtawcroot.so` | TAWC `dbbb002` | 180,744 B | `68c1f4a1e252cdc9619b1647365c56a1d36311bf317ebcdd8446e935b2004f09` | `linkstore` hardlink emulation at `$(dirname rootfs)/tawcroot` |
| `proot` (Termux) | `5.1.107.105` | — | `cc40ca2e090178eee6a5a2fa59105cf394e8c83230315abc8aa2aacc56136826` | `--kill-on-exit --link2symlink` (`seccomp` ON, unwrapped); with `libtalloc 2.6.0` (`71983028...`) + `libandroid-shmem 0.7` (`84475798...`) + loader (`1da54355...`) |
| `linkat_eacces_wrap` | Harness helper | — | `b4cdf53f7f26d91c90f9a0ded5c5e23145f9ef8ad0991aec7e654ee41d22ae58` | Source `2d3388d2...`; `AUDIT_ARCH_AARCH64` `__NR_linkat (37)` → `SECCOMP_RET_ERRNO \| EACCES (13)` |

All runtimes executed the **exact same Nix glibc rootfs and store binaries** pinned to `nixpkgs` commit `39b5f66b5e5b20ccd09f8bb68dfb44126068fe94` (`/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source`):

- **JavaScript / TypeScript:** `node v24.22.3` (`nodejs-slim`), `npm 11.19.1`, `pnpm 12.9.0`, `bun 1.4.5`
- **Python:** `Python 3.13.18`, `pip 26.2.2`, `uv 0.13.13`
- **Git & Core Utilities:** `git 2.56.1`, `bash 5.3.20(1)-release`, `GNU coreutils 9.12`, `GNU tar 1.35`, `gzip 1.15`

### Faithfully Simulating Android `untrusted_app` SELinux `linkat → EACCES`

Running benchmarks from an `adb shell` / `su` context allows native `chroot` as an upper-bound baseline and enables deterministic CPU frequency locking — **but `su` bypasses Android's `untrusted_app` SELinux policy**, so raw kernel `linkat(2)` would falsely succeed under `janux` and `tawcroot` without triggering their hard-link fallback paths.

To reproduce real `untrusted_app` behavior faithfully, we wrap `janux` and `tawcroot` with [`linkat_eacces_wrap.c`](../tools/bench-pkg-managers/linkat_eacces_wrap.c), a 6-instruction `seccomp-bpf` filter that denies `aarch64` `__NR_linkat (37)` with `SECCOMP_RET_ERRNO | EACCES (13)`. Because Linux evaluates stacked seccomp filters by strict action precedence:

```text
SECCOMP_RET_TRAP (0x00030000) < SECCOMP_RET_ERRNO (0x00050000) < SECCOMP_RET_TRACE (0x7ff00000) < SECCOMP_RET_ALLOW (0x7fff0000)
```

1. **Under `janux` and `tawcroot` (`SECCOMP_RET_TRAP`):** A guest's `linkat(2)` triggers `RET_TRAP` first and enters the runtime's `SIGSYS` handler. When the runtime executes its own host `linkat(2)` (from its allowlisted syscall IP), the inner filter returns `ALLOW` and the outer wrapper returns `ERRNO(-EACCES)` — exercising the exact same `host_linkat_or_copy` / `linkstore` code path as inside an Android app.
2. **Under `proot --link2symlink` (`SECCOMP_RET_TRACE`):** `proot` **must NOT** be wrapped with `linkat_eacces_wrap`, because `RET_ERRNO` outranks `RET_TRACE` and would return `-EACCES` before `proot`'s `ptrace` tracer can intercept `linkat`. Running unwrapped `proot --link2symlink` unconditionally rewrites every guest `linkat` into `.l2s.*` symlinks on `ptrace`-enter, matching its real Android behavior.

Before every benchmark run, the harness validates all five runtimes with an automated `ln a b` + `cmp` + `stat` + host-filesystem self-test:

| Runtime | `linkat_eacces_wrap` | Exit Code | Guest Same Inode | Guest `st_nlink` | Verified Host Filesystem Behavior |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `native_chroot` | No | `0` | Yes | `2` | Real `f2fs` hard link (`st_nlink=2`) |
| `janux_base` | **Yes** | `0` | No | `1` | `host_linkat_or_copy` 4 KiB `read`/`write` copy (distinct inode, identical bytes) |
| `janux_cfr` | **Yes** | `0` | No | `1` | `host_linkat_or_copy` `copy_file_range` copy (distinct inode, identical bytes) |
| `tawcroot` | **Yes** | `0` | Yes | `2` | Symlinks `a,b -> tawcroot:link:<ino>` + backing inode & `.cnt` in `../tawcroot/link/` |
| `proot_l2s` | No *(unconditional rewrite)* | `0` | Yes | `2` | Symlinks `a,b -> .l2s.a0001 -> .l2s.a0001.0002` |

### Offline Fixture Specifications & Isolation Protocol

All workloads run **100% offline** from pre-warmed caches so zero network variance enters the timing. Each runtime receives its own freshly copied isolated cache directory (`cp -a` from the master fixture) before its group runs, preventing `tawcroot`'s `linkstore` promotions or `proot`'s `.l2s.*` renames from mutating another runtime's store. Every cell runs **1 warm-up round (Round 0) + 5 measured rounds (Rounds 1–5)**; output file counts, symlink counts, and token integrity are verified after every run (0 corrupt tokens across all measured runs).

| Fixture | Manifest / Scope | Packages / Wheels | Installed Regular Files | Symlinks | Tree Size | `≤ 4 KiB` | `4–64 KiB` | `≤ 64 KiB` (cum.) | `64 KiB–1 MiB` | `> 1 MiB` |
| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **JS/TS (`npm`/`pnpm`/`bun`)** | [`package.json`](../tools/bench-pkg-managers/fixtures/package.json) (13 direct deps: React 19, Vite 6, Vitest 3, TypeScript 5.7, Tailwind 3.4, ESLint 9, Prettier 3.5, Axios, Zod) | `npm`: 262 / `pnpm`: 260 / `bun`: 259 | 5,836 (`npm`) / 5,922 (`pnpm`) / 5,827 (`bun`) | 28 | 94.21 MiB | 4,406 *(14 are 0 B)* (**75.5%**) | 1,245 (**21.3%**) | **96.8%** | 174 (3.0%) | 11 (0.19%) |
| **Python (`uv`)** | [`requirements-locked.txt`](../tools/bench-pkg-managers/fixtures/requirements-locked.txt) (FastAPI, Uvicorn, Pydantic v2, NumPy, SQLAlchemy, HTTPX, Rich, Jinja2, PyYAML) | 27 wheels (22.85 MiB wheelhouse) | 2,411 *(no `.pyc`)* | 0 | 80.07 MiB | 1,214 *(80 are 0 B)* (**50.4%**) | 1,065 (**44.2%**) | **94.5%** | 125 (5.2%) | 7 (0.29%) |
| **Python (`pip`)** | Same 27 pinned wheels | 27 wheels | 4,044 *(compiles `.pyc`)* | 0 | 111.60 MiB | 1,784 *(80 are 0 B)* (**44.1%**) | 2,018 (**49.9%**) | **94.0%** | 235 (5.8%) | 7 (0.17%) |
| **Git repo** | Deterministic 3,500-file working tree (`5` commits, `500`-file diff `vA ↔ vB`, packed bare repo `6.22 MiB`) | 3,500 tracked files | 3,500 | 0 | 27.10 MiB | 2,653 (**75.8%**) | 769 (**22.0%**) | **97.8%** | 76 (2.2%) | 2 (0.06%) |

**Largest individual files in the fixtures** (where `copy_file_range` yields its biggest copy-throughput gain):
- **Python (`uv`/`pip`):** `numpy.libs/libscipy_openblas64_-48fd33d4.so` (**23.46 MiB**), `numpy/_core/_multiarray_umath...so` (**4.77 MiB**), `pydantic_core/_pydantic_core...so` (**4.03 MiB**), `yaml/_yaml...so` (**2.32 MiB**), `sqlalchemy/cyextension/collections...so` (**1.83 MiB**) — these top 5 compiled extensions alone account for **45.5%** of `uv`'s 80.07 MiB tree.
- **JS/TS:** `@esbuild/linux-arm64/bin/esbuild` (**9.13 MiB**), `typescript/lib/typescript.js` (**8.63 MiB**), `typescript/lib/_tsc.js` (**5.87 MiB**), `tailwindcss/peers/index.js` (**4.30 MiB**), `rollup.linux-arm64-gnu.node` (**1.92 MiB**).
- **Git:** `rollup.linux-arm64-gnu.node` (**1.92 MiB**), `@babel/parser/lib/index.js.map` (**1.43 MiB**).

---

## 1. `host_linkat_or_copy` Microbenchmark (`0 B`–`16 MiB`)

For each file size (`200` ops for `0 B`–`64 KiB`, `50` ops for `1 MiB`, `10` ops for `16 MiB`), the microbenchmark creates `N` source files and measures two phases across **5 interleaved rounds** (after 1 warm-up round):

- **1st link (`src → dst1`):** First time a cache file is hard-linked (`tawcroot` and `proot` must promote/rename the source file and rewrite two symlinks).
- **2nd link (`src → dst2`):** Linking an already-promoted file into a second project (`tawcroot` increments `.cnt` and creates one symlink; `janux` copies again).

| File Size | Phase | `native_chroot` | `janux_base` (4 KiB `read`/`write`) | **`janux_cfr` (`copy_file_range`)** | `tawcroot` (`linkstore`) | `proot_l2s` (`--link2symlink`) | `cfr` vs `base` |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `0 B` | 1st link | 4.5 µs | 20.7 µs | **20.9 µs** | 89.0 µs | 111.3 µs | **0.99×** |
| `0 B` | 2nd link | 4.8 µs | 21.2 µs | **21.0 µs** | 56.7 µs | 101.8 µs | 1.01× |
| `4 KiB` | 1st link | 4.4 µs | 23.3 µs *(167 MiB/s)* | **23.4 µs *(167 MiB/s)*** | 88.4 µs | 108.9 µs | **1.00×** |
| `4 KiB` | 2nd link | 4.7 µs | 24.1 µs | **24.1 µs** | 57.5 µs | 116.1 µs | 1.00× |
| `64 KiB` | 1st link | 4.7 µs | 64.2 µs *(973 MiB/s)* | **47.6 µs *(1,313 MiB/s)*** | 90.2 µs | 106.0 µs | **1.35×** |
| `64 KiB` | 2nd link | 4.8 µs | 65.1 µs | **47.7 µs** | 57.8 µs | 99.2 µs | **1.37×** |
| `1 MiB` | 1st link | 4.2 µs | 709.3 µs *(1,410 MiB/s)* | **432.9 µs *(2,310 MiB/s)*** | 88.6 µs | 100.1 µs | **1.64×** |
| `1 MiB` | 2nd link | 3.9 µs | 720.7 µs | **443.6 µs** | 56.8 µs | 92.1 µs | **1.62×** |
| `16 MiB` | 1st link | 5.7 µs | 11,407.7 µs *(1,403 MiB/s)* | **7,189.5 µs *(2,225 MiB/s)*** | 94.5 µs | 101.3 µs | **1.59×** |
| `16 MiB` | 2nd link | 3.4 µs | 13,377.9 µs | **6,423.8 µs *(2,491 MiB/s)*** | 56.2 µs | 91.0 µs | **2.08×** |

### Understanding the Crossover

- **Small files (`≤ 64 KiB`) — `janux_cfr` dominates:** On `0 B–4 KiB` files, `janux_cfr` takes only **`20.9–24.1 µs`**, beating `tawcroot` by **`2.38×–4.25×`** (`56.7–89.0 µs`) and `proot_l2s` by **`4.66×–5.32×`** (`101.8–116.1 µs`). Even at `64 KiB`, `janux_cfr` (`47.6 µs`) still beats both `tawcroot` (`1.90×` 1st-link / `1.21×` 2nd-link) and `proot_l2s` (`2.23×` / `2.08×`). Because **94.5%–96.8%** of all files in `node_modules` and Python venvs are `≤ 64 KiB`, this small-file advantage directly drives `janux`'s end-to-end lead.
- **Medium & large files (`≥ 64 KiB`) — `copy_file_range` cuts copy time by up to half:** Moving the data copy inside the kernel (`copy_file_range(2)` in bounded 16 MiB chunks, skipping data syscalls altogether for `0 B` files) avoids thousands of 4 KiB user↔kernel `read`/`write` round-trips, speeding up `64 KiB`–`16 MiB` by **`1.35×–2.08×`** and pushing throughput from `~1,400 MiB/s` up to **`2,310 MiB/s`** (1 MiB 1st-link, `~2.26 GiB/s`) and **`2,491 MiB/s`** (16 MiB 2nd-link, `~2.43 GiB/s`). On Android `< 14` where Zygote's seccomp filter traps `__NR_copy_file_range`, `janux`'s `SIGSYS` handler returns `-ENOSYS`, caches unavailability atomically in `g_cfr_nosys`, and falls back seamlessly to `read`/`write`.
- **Large individual files (`≥ 1 MiB`) — O(1) link emulators win per-call:** `tawcroot` (`~89 µs` 1st-link / `~57 µs` 2nd-link) and `proot_l2s` (`~100 µs` / `~91 µs`) have O(1) latency independent of file size, so the per-call crossover sits between **`64 KiB` and `1 MiB`**. When a workload links mostly multi-megabyte files rather than typical package trees, O(1) symlink emulation is faster per call — at the expense of higher fixed metadata cost (`flock`, `.cnt` file I/O, or `ptrace` traps) on every small file.

---

## 2. End-to-End 6-Tool Wall-Clock Matrix (`git`, `npm`, `pnpm`, `bun`, `pip`, `uv`)

### Steady-State Results (Median of Rounds 1–5)

| Workload | `native_chroot` | `janux_base` | `janux_cfr` | `janux_recommended` | `tawcroot` | `proot_l2s` | `cfr` / `base` | Best `janux` vs `tawcroot` | Best `janux` vs `proot_l2s` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `npm` (`npm ci`) | 1.13 s | 1.14 s | **1.12 s** | — | 1.21 s | 5.27 s | 1.01× | **1.08×** | **4.69×** |
| `pnpm` (`pnpm install`) | 221.7 ms | 352.9 ms | 347.0 ms | **300.1 ms** (`copy`) | 621.2 ms | 2.32 s | 1.02× | **2.07×** *(1.79× def.)* | **7.74×** *(6.69× def.)* |
| `bun` (`bun install`) | 114.5 ms | 180.6 ms | 167.6 ms | 205.2 ms (`copyfile`) / **158.8 ms** (`symlink`) | 475.7 ms | 1.19 s | **1.08×** | **3.00×** *(2.84× def.)* | **7.50×** *(7.11× def.)* |
| `uv` (`uv venv` + `uv pip install`) | 103.2 ms | 209.9 ms | **183.5 ms** | 211.9 ms (`copy`) | 276.3 ms | 750.3 ms | **1.14×** | **1.51×** | **4.09×** |
| `pip` (`venv` + `pip install`) | 3.57 s | 3.72 s | **3.74 s** | — | 3.92 s | 7.28 s | 1.00× | **1.05×** | **1.95×** |
| `git_status` (×10 `--porcelain`) | 123.5 ms | 298.3 ms | **300.6 ms** | — | 355.4 ms | 4.55 s | 0.99× | **1.18×** | **15.14×** |
| `git_checkout` (`vA→vB→vA`) | 132.0 ms | 211.1 ms | **211.5 ms** | — | 241.4 ms | 1.33 s | 1.00× | **1.14×** | **6.28×** |
| `git_clone_local` | 170.5 ms | FAIL (`rc=128`) | FAIL (`rc=128`) | **242.2 ms** (`--no-hardlinks`) | 273.8 ms | 678.9 ms | — | **1.13×** | **2.80×** |

<details>
<summary><b>Expand: Min–Max spread across Rounds 1–5 (stability check)</b></summary>

All 5 measured rounds per cell ran with **0 frequency drifts** and tight variance:

| Workload | `native_chroot` (min–max) | `janux_cfr` (min–max) | `janux_recommended` (min–max) | `tawcroot` (min–max) | `proot_l2s` (min–max) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `npm` | 1.09–1.14 s | 1.10–1.15 s | — | 1.18–1.23 s | 5.19–5.39 s |
| `pnpm` | 177.2–245.4 ms | 301.3–359.8 ms | 284.5–318.5 ms (`copy`) | 607.3–643.4 ms | 2.27–2.47 s |
| `bun` | 107.4–123.6 ms | 164.4–172.6 ms | 167.0–267.2 ms (`copyfile`) / 148.9–169.7 ms (`symlink`) | 474.2–483.4 ms | 1.15–1.26 s |
| `uv` | 102.9–115.5 ms | 182.0–196.7 ms | 210.0–213.8 ms (`copy`) | 264.9–315.1 ms | 730.9–803.9 ms |
| `pip` | 3.57–3.59 s | 3.72–3.78 s | — | 3.91–3.99 s | 7.21–7.29 s |
| `git_status` | 116.9–130.3 ms | 295.2–309.9 ms | — | 351.3–364.4 ms | 4.22–4.76 s |
| `git_checkout` | 128.7–147.8 ms | 210.5–222.9 ms | — | 239.6–247.7 ms | 1.15–1.57 s |
| `git_clone_local` | 166.5–184.7 ms | FAIL (`rc=128`) | 240.8–248.6 ms (`--no-hardlinks`) | 272.5–276.1 ms | 668.3–1,052.0 ms |

</details>

### Round 0 (Cold Cache Promotion) vs. Steady-State (Rounds 1–5)

Emulated hard-link stores (`tawcroot` `linkstore` and `proot --link2symlink`) pay an extra **first-time promotion penalty** the very first time each newly downloaded package enters a project, because the runtime must relocate the cache file into its linkstore / `.l2s.*` backing name and replace the original store path with a symlink:

| Workload | `janux_cfr` (r0 → r1–5 median) | `tawcroot` (r0 → r1–5 median) | `proot_l2s` (r0 → r1–5 median) |
| :--- | ---: | ---: | ---: |
| `pnpm` | 350.4 ms → 347.0 ms (**1.01×**) | 1.15 s → 621.2 ms (**1.85×**) | 2.97 s → 2.32 s (**1.28×**) |
| `bun` | 167.1 ms → 167.6 ms (**1.00×**) | 775.9 ms → 475.7 ms (**1.63×**) | 1.68 s → 1.19 s (**1.41×**) |
| `uv`\* | 317.7 ms → 183.5 ms (**1.73×**) | 537.2 ms → 276.3 ms (**1.94×**) | 892.1 ms → 750.3 ms (**1.19×**) |

*\*Methodology note on `uv` Round 0:* In the timing matrix, each runtime copied `py-wheels` into its own isolated `$W/caches/py-wheels` path, causing `uv` Round 0 to re-index/unpack once for that `--find-links` path (`~180 ms` extra across **all** runtimes, including `native_chroot`: `293.0 ms → 103.2 ms`). `tawcroot` pays **both** that re-indexing cost and first-promotion overhead (`537.2 ms → 276.3 ms`, `1.94×`). Rounds 1–5 hit the warm unpacked archive directly.

On `pnpm` and `bun` — where the store format is identical in Round 0 and Rounds 1–5 — `janux_cfr` has **zero cold-promotion penalty (`1.00×–1.01×`)**, whereas `tawcroot` is **`1.63×–1.85×` slower on first install** (`1.15 s` on `pnpm` and `775.9 ms` on `bun`, making `janux_cfr` **`3.27×`** and **`4.64×`** faster than `tawcroot` on fresh caches!).

### Non-Obvious Finding: Why `janux_cfr` Default Beats Explicit `--backend=copyfile` / `--link-mode=copy`

One might assume that switching `bun` or `uv` from hard-link mode to explicit copy mode avoids wasted `linkat` fallback work under `janux`. **The measurements prove the opposite:**

- **`bun`:** `janux_cfr` default (`167.6 ms`) is **`1.22×` faster** than `bun --backend=copyfile` (`205.2 ms`).
- **`uv`:** `janux_cfr` default (`183.5 ms`) is **`1.15×` faster** than `uv --link-mode=copy` (`211.9 ms`).
- **`pnpm`:** `--config.package-import-method=copy` (`300.1 ms`) **is `1.16×` faster** than `janux_cfr` default (`347.0 ms`).
- **`bun --backend=symlink`:** **`158.8 ms`** — both the **fastest** option and **zero-copy**.

**Why?**
1. When native compiled tools (`bun` in Zig, `uv` in Rust) issue `linkat(src, dst)` under `janux_cfr`, the guest incurs only **1 `SIGSYS` trap per file**. Inside that single trap, `janux` resolves both paths once and runs `openat` + `openat` + kernel `copy_file_range` + `close` × 2 directly via raw host syscalls (zero extra `SIGSYS` traps). In explicit copy mode (`--backend=copyfile` / `--link-mode=copy`), the guest itself issues multiple trapped syscalls (`openat(src)`, `statx`/`fstat`, `openat(dst)`, `copy_file_range`/`read`/`write`, `fchmod`/`utimensat`, `close`), multiplying `SIGSYS` path-translation traps per file.
2. **`pnpm`** runs on Node.js (`libuv`), where `package-import-method=auto` probes reflinks and performs extra JS/libuv error-handling retries per file; setting `package-import-method=copy` bypasses that probing and goes straight to `libuv`'s streamlined `uv_fs_copyfile` path (`300.1 ms`).
3. **`bun --backend=symlink`** issues a single `symlinkat` per file pointing into Bun's global cache (`0` regular files + `5,855` symlinks in `node_modules`), skipping all file data copying entirely.

---

## 3. Actual Disk Usage & Multi-Project Deduplication (`du -sk -c`)

Speed is only half the story when a package manager cannot use real hard links. To measure real storage cost fairly, we installed the exact same fixture into **Project 1** and **Project 2** sharing one store, measuring actual allocated `f2fs` blocks (`du -sk -c`, including `../tawcroot` linkstore metadata for `tawcroot`):

| Tool | Group | Store Only | Store + 1 Proj | Store + 2 Projs | +Proj 1 Δ | +Proj 2 Δ |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: |
| `pnpm` | `native_chroot` | 112.7 MiB | 118.8 MiB | 124.9 MiB | +6.1 MiB | +6.1 MiB |
| `pnpm` | `janux_base` / `janux_cfr` / `janux_recommended` | 112.7 MiB | 228.6 MiB | 344.6 MiB | +115.9 MiB | +115.9 MiB |
| `pnpm` | `tawcroot` *(incl. `../tawcroot`)* | 112.7 MiB | 141.0 MiB | 147.1 MiB | +28.3 MiB | **+6.1 MiB** |
| `pnpm` | `proot_l2s` *(11,128 `.l2s.*` files)* | 112.7 MiB | 123.5 MiB | 130.2 MiB | +10.8 MiB | **+6.7 MiB** |
| `bun` | `native_chroot` | 133.8 MiB | 136.8 MiB | 139.7 MiB | +3.0 MiB | +3.0 MiB |
| `bun` | `janux_base` / `janux_cfr` / `janux_recommended` | 133.8 MiB | 246.7 MiB | 359.6 MiB | +112.9 MiB | +112.9 MiB |
| `bun` | **`janux_bun_symlink`** (`--backend=symlink`) | 133.8 MiB | **136.8 MiB** | **139.7 MiB** | **+3.0 MiB** | **+3.0 MiB** |
| `bun` | `tawcroot` *(incl. `../tawcroot`)* | 133.8 MiB | 160.0 MiB | 163.0 MiB | +26.2 MiB | **+3.0 MiB** |
| `bun` | `proot_l2s` *(11,644 `.l2s.*` files)* | 133.8 MiB | 137.3 MiB | 140.3 MiB | +3.5 MiB | **+3.0 MiB** |
| `uv` | `native_chroot` | 86.4 MiB | 87.8 MiB | 89.2 MiB | +1.4 MiB | +1.4 MiB |
| `uv` | `janux_base` / `janux_cfr` / `janux_recommended` | 86.4 MiB | 172.7 MiB | 259.1 MiB | +86.4 MiB | +86.4 MiB |
| `uv` | `tawcroot` *(incl. `../tawcroot`)* | 86.4 MiB | 97.0 MiB | 98.4 MiB | +10.6 MiB | **+1.4 MiB** |
| `uv` | `proot_l2s` *(4,608 `.l2s.*` files)* | 86.4 MiB | 88.0 MiB | 89.4 MiB | +1.6 MiB | **+1.4 MiB** |

*(For `uv` disk measurements, the pre-warmed `--find-links` path was reused directly so counts reflect pure store + venv blocks without a duplicate wheel archive.)*

**Key disk takeaways:**
- **Multi-project deduplication is a genuine win for `tawcroot` and `proot --link2symlink`:** On Project 2, both match `native_chroot`'s marginal cost (`+6.1–6.7 MiB` for `pnpm`, `+3.0 MiB` for `bun`, `+1.4 MiB` for `uv`), though `tawcroot` pays a one-time linkstore metadata overhead on Project 1 (`+22.2 MiB` extra on `pnpm`, `+23.2 MiB` on `bun`, `+9.2 MiB` on `uv` for `.cnt` files and symlink blocks).
- **`janux` trades disk for speed and simplicity on `pnpm` and `uv`:** Each `pnpm` (`+115.9 MiB`) or `uv` (`+86.4 MiB`) project gets independent file copies, avoiding cross-directory symlink indirection and lock/refcount races.
- **`bun --backend=symlink` gives Oronix users the best of both worlds:** Identical **`+3.0 MiB`** per project (`139.7 MiB` total for Store + 2 Projects — **220 MiB saved** vs. default copy and **23.3 MiB smaller** than `tawcroot`) while running **`3.00×` faster** than `tawcroot`.

---

## 4. Verified Compatibility Findings & Practical Recommendations

During testing we documented every behavioral anomaly observed across all runtimes:

1. **`janux` — `git clone --local` CVE-2022-39253 check (`functional_limitation`):**
   - **Observed:** `git 2.56.1` `git clone --local` fails with exit `128` (`fatal: hardlink different from source at '.../pack-*.rev'`) under `janux_base` and `janux_cfr`.
   - **Root cause:** Git's CVE-2022-39253 hardening in `builtin/clone.c:copy_or_link_directory()` calls `lstat()` after `link()` and verifies that `st_dev`/`st_ino` match the source packfile. Because `janux` falls back to copying (producing a distinct inode), Git aborts.
   - **Workaround:** Pass **`git clone --no-hardlinks`** (or clone via `file:///...`). Tested in `janux_recommended`: **`242.2 ms`** median, 100% verified, **`1.13×`** faster than `tawcroot` and **`2.80×`** faster than `proot_l2s`.
2. **`tawcroot` (`dbbb002`) — Unpinned 8-core `linkstore` multithreaded TOCTOU race (`correctness_race`):**
   - **Observed:** Under unpinned 8-core execution (before locking to 2 cores), `tawcroot`'s `linkstore` exhibited a same-process multithreaded TOCTOU race during first-time promotion of shared cache files:
     - `bun install` (8 cores unpinned) left 3–5 files in duplicated transitive dependency `glob-parent` (under `chokidar` and `fast-glob`) as double-wrapped linkstore tokens — guest-visible dangling symlinks `LICENSE`/`README.md`/`index.js -> tawcroot:link:<ino>` — while still exiting `0`.
     - `pnpm install` (8 cores unpinned during disk testing) aborted with `os error 2 (No such file or directory)` when concurrent worker threads raced to hard-link shared MIT `LICENSE` hash `store/v11/files/29/844c...8c5`.
     - Under 2-core pinned execution (`taskset 0xc0`), both `bun` and `pnpm` completed all 6 rounds cleanly with **0 corrupt tokens**.
   - **Root cause:** `tawcroot`'s `linkstore` synchronizes via a process-shared `flock()` on `g_lock_fd`, which serializes *separate processes* on Linux but does **not** mutually exclude *sibling threads within the same process* (such as `bun` or `pnpm` worker pools).
3. **`tawcroot` (`dbbb002`) — Absolute symlinks inside `-b` bind mounts (`compatibility_quirk`):**
   - **Observed:** Nix's `nodejs-24.22.3/bin/node -> /nix/store/...-nodejs-slim-24.22.3/bin/node` (an absolute symlink inside `-b /nix`) returned `ENOENT` on `exec`/`open` under `tawcroot`.
   - **Handling:** The harness pointed `BENCH_PATH` directly to the real `nodejs-slim-24.22.3/bin` and `nodejs-slim-24.22.3-npm/bin` store directories identically across all runtimes.
4. **Termux `proot 5.1.107.105` — Flag casing (`methodology_note`):**
   - Lowercase `-l` / `--link2symlink` enables hardlink-to-symlink emulation, whereas uppercase `-L` corrects `lstat` symlink size. Host inspection confirmed `--link2symlink` actively produced `.l2s.*` files (`11,128` in `pnpm` store, `11,644` in `bun` cache, `4,608` in `uv` cache).

### Recommended Oronix User Configuration

Copy-paste settings to get the fastest, cleanest experience inside Oronix instances:

```bash
# 1. pnpm: bypass Node/libuv reflink+hardlink probing (+16% faster: 347.0 ms → 300.1 ms)
pnpm config set package-import-method copy

# 2. bun: fastest (158.8 ms) + native-identical disk usage (+3.0 MiB/project)
#    (If a specific tool/bundler rejects symlinks outside the project root, simply omit
#     --backend=symlink and keep Bun's default — DO NOT set --backend=copyfile, which is slower.)
cat >> ~/.bunfig.toml <<'EOF'
[install]
backend = "symlink"
EOF

# 3. uv: keep the default link mode! (183.5 ms default vs 211.9 ms with --link-mode=copy)
#    Do NOT force UV_LINK_MODE=copy unless you explicitly want to suppress uv's fallback warning.

# 4. git: avoid CVE-2022-39253 hardlink-inode check when cloning local repos on the same filesystem
git clone --no-hardlinks /path/to/local/repo target-dir
# Or define a convenient alias:
git config --global alias.lclone "clone --no-hardlinks"
```

---

## 5. Reproducing the Benchmark

The complete harness, seccomp wrapper, pinned manifests, raw dataset, and Markdown report generator live under [`tools/bench-pkg-managers/`](../tools/bench-pkg-managers/README.md):

```bash
# Re-generate all summary tables directly from the committed OPD2413 JSON dataset (no device needed)
python3 tools/bench-pkg-managers/analyze.py \
  tools/bench-pkg-managers/results/opd2413-20261225.json

# Re-run the full locked-core suite on a rooted arm64-v8a Android device via ADB
./tools/bench-pkg-managers/run-android-bench.sh \
  --bin-dir /tmp/oronix-pkgbench/bin \
  --out-dir /tmp/oronix-pkgbench/out
```

See [`tools/bench-pkg-managers/README.md`](../tools/bench-pkg-managers/README.md) for binary build steps, options, and safety traps. For single-core syscall microbenchmarks and GPU results on the same OPD2413 device, see [Benchmarks & Verified Applications](./benchmarks.md) and [Oronix vs. TAWC](./comparisons/tawc.md); for runtime hard-link constraints, see [Security, Compatibility & Known Limitations](./security-and-limitations.md).
