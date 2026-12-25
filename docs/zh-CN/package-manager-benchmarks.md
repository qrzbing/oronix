[← 性能基准](./benchmarks.md) | [← README](../../README_zh.md) | [English](../package-manager-benchmarks.md) | 简体中文

# 包管理器与 `linkat` 专项基准测试（`git`、`npm`、`pnpm`、`bun`、`pip`、`uv`）

> [!NOTE]
> **真机实测基线（2026-12-25）：** 本页全部数据实测于 **OPD2413**（`SM8750P`、Android 16 / API 36、Linux `6.6.118`、`f2fs`），双超大核锁定在 **`3.072 GHz`**（全部 `300/300` 次计时轮次校验 **0 次频率漂移**）。每一项数字均可直接通过 [`analyze.py`](../../tools/bench-pkg-managers/analyze.py) 对照仓库内原始数据 [`tools/bench-pkg-managers/results/opd2413-20261225.json`](../../tools/bench-pkg-managers/results/opd2413-20261225.json) 逐项核验。

---

## 核心结论（TL;DR）

Android 的 `untrusted_app` SELinux 策略会直接以 `-EACCES` 拒绝 `linkat(2)` 硬链接系统调用。现代包管理器（`pnpm`、`bun`、`uv`）以及 `git clone --local` 重度依赖硬链接，而各免 Root Linux 运行时采用了截然不同的应对策略：

- **`janux`（Oronix）**：在 `host_linkat_or_copy` 中回退为内核态 `copy_file_range(2)` 文件拷贝（Android `< 14` 自动降级为 `read`/`write`）。
- **`tawcroot`（TAWC）**：通过日志化符号链接与引用计数存储（`linkstore`）仿真硬链接。
- **`proot --link2symlink`**：通过 `ptrace` 将 `linkat` 重写为 `.l2s.*` 符号链接。

在 **OPD2413** 真实离线包管理器与 Git 负载上的实测结果：

- **6 大工具全线领先：** **`janux`（`copy_file_range`）** 在 `git`、`npm`、`pnpm`、`bun`、`pip`、`uv` 上全面领先 Termux `proot --link2symlink` **`1.95×–15.14×`**，领先 `tawcroot`（`dbbb002`）**`1.05×–3.00×`**（所有包管理器相对 `native chroot` 均控制在 **`1.00×–1.78×`** 以内）。
- **`copy_file_range` 优化收益（`34895d4`）：** 将 `janux` 原有的 4 KiB `read`/`write` 循环升级为内核 `copy_file_range(2)` 后，`≥ 64 KiB` 文件的微基准提速 **`1.35×–2.08×`**（1 MiB 首次链接达 **`2,310 MiB/s`**，16 MiB 二次链接达 **`2,491 MiB/s`**），无需修改任何配置即可让 `uv` 端到端提速 **`1.14×`**、`bun` 提速 **`1.08×`**。
- **为什么「直接拷贝」在真实依赖树上反而快于硬链接仿真：** `node_modules` 中超过 **75%** 的文件 `≤ 4 KiB`（**96.8%** `≤ 64 KiB`）；而在 `≤ 4 KiB` 小文件上，`janux_cfr` 单次 `linkat` 耗时比 `tawcroot` 与 `proot --link2symlink` 快 **`2.38×–4.82×`**。
- **坦诚说明磁盘空间权衡：** 由于 `janux` 采用拷贝而非共享 inode，多项目并发安装时 `pnpm`（每项目 `+115.9 MiB`）、`bun` 默认模式（`+112.9 MiB`）与 `uv`（`+86.4 MiB`）会占用比 `tawcroot` / `proot --link2symlink` 去重更高的存储空间。但对于 Bun 项目，使用 **`bun install --backend=symlink`** 可以彻底消除这一权衡——同时拿到**全场最快的安装速度（`158.8 ms`，快于 `tawcroot` `3.00×`、快于 `proot` `7.50×`）**与**与原生 `chroot` 完全一致的 `+3.0 MiB`/项目磁盘增量**。

---

## 实验环境与测试方法

### 硬件、系统与锁频配置

| 参数 | 配置 |
| :--- | :--- |
| **测试设备与芯片** | **OPD2413**（`OP615EL1`，高通 `SM8750P` / 骁龙 8 Elite） |
| **系统与内核** | Android 16（API 36），`Linux 6.6.118-android15-8-gc4127a25dcf3-ab15863337-4k #1 SMP PREEMPT aarch64` |
| **文件系统** | `/data` 位于 `f2fs`（`rw,lazytime,nosuid,nodev,noatime,inline_data,inline_dentry,extent_cache,inlinecrypt`） |
| **绑核与锁频** | `policy6` 双超大核（`CPU 6, 7`，`taskset 0xc0`），`scaling_governor=performance`，严格锁定 **`3.072 GHz`**（`3072000 kHz`）并写入 `msm_performance` 覆盖 `6:3072000 7:3072000` |
| **零漂移校验** | 每次计时前后读取 `cpuinfo_cur_freq`：**`300 / 300`** 次计时全部稳定在 `3072000 kHz`（**0 次频率漂移**） |

为何选择双超大核（`CPU 6+7`，`taskset 0xc0`）而非单核？现代包管理器（`pnpm`、`bun`、`uv`、`npm`）会拉起多线程并发工作池，而 `proot` 自身也包含独立的 tracer 与 tracee 双进程；将两颗同频超大核同锁在 `3.072 GHz` 既保留了真实并发特性，又完全消除了大小核迁移与 DVFS 调频抖动。

### 受测二进制构建与工具链版本

三套 `seccomp`/`SIGSYS` 运行时（`libjanux-base.so`、`libjanux-cfr.so`、`libtawcroot.so`）及 `linkat_eacces_wrap` 均使用同一份 **Android NDK r30** 以 `-O2` 发布态（无消毒器）编译：

| 二进制 / 运行时 | 提交 / 版本 | 大小 | SHA-256 | 说明 |
| :--- | :--- | ---: | :--- | :--- |
| `libjanux-base.so` | Oronix `797b5ba` | 234,496 B | `483dfb1a305a2dfdc97ae6937797f62040f70793be26fddb53156287b1e2c819` | 旧版 4 KiB `read`/`write` `host_linkat_or_copy` 回退 |
| `libjanux-cfr.so` | Oronix `34895d4` | 234,808 B | `26cd071403c97bd3c63e03716dcfb9badfa6f5c8c70264946c91f21d9b0bd0d0` | 内核 `copy_file_range(2)` `host_linkat_or_copy` 回退 |
| `libtawcroot.so` | TAWC `dbbb002` | 180,744 B | `68c1f4a1e252cdc9619b1647365c56a1d36311bf317ebcdd8446e935b2004f09` | 位于 `$(dirname rootfs)/tawcroot` 的 `linkstore` 硬链接仿真 |
| `proot`（Termux） | `5.1.107.105` | — | `cc40ca2e090178eee6a5a2fa59105cf394e8c83230315abc8aa2aacc56136826` | `--kill-on-exit --link2symlink`（`seccomp` 开启、不套外层 wrapper）；配套 `libtalloc 2.6.0`（`71983028...`）+ `libandroid-shmem 0.7`（`84475798...`）+ loader（`1da54355...`） |
| `linkat_eacces_wrap` | 基准包装器 | — | `b4cdf53f7f26d91c90f9a0ded5c5e23145f9ef8ad0991aec7e654ee41d22ae58` | 源码 `2d3388d2...`；规则 `AUDIT_ARCH_AARCH64` `__NR_linkat (37)` → `SECCOMP_RET_ERRNO \| EACCES (13)` |

所有运行时共享**完全一致的 Nix glibc rootfs 与存储二进制**，固定至 `nixpkgs` 提交 `39b5f66b5e5b20ccd09f8bb68dfb44126068fe94`（`/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source`）：

- **JavaScript / TypeScript：** `node v24.22.3`（`nodejs-slim`）、`npm 11.19.1`、`pnpm 12.9.0`、`bun 1.4.5`
- **Python：** `Python 3.13.18`、`pip 26.2.2`、`uv 0.13.13`
- **Git 与基础工具：** `git 2.56.1`、`bash 5.3.20(1)-release`、`GNU coreutils 9.12`、`GNU tar 1.35`、`gzip 1.15`

### 忠实还原 Android `untrusted_app` SELinux 的 `linkat → EACCES`

在 `adb shell` / `su` 下测试可以同时运行 `native_chroot` 作为原生上限参考并锁定 CPU 频率，但 **`su` 会绕过 Android `untrusted_app` 的 SELinux 限制**，导致内核直接放行 `linkat(2)`，从而无法触发 `janux` 和 `tawcroot` 在真机 App 内实际走的硬链接回退路径。

为精确还原真实应用沙盒语义，测试脚本使用仅 6 条 BPF 指令的 [`linkat_eacces_wrap.c`](../../tools/bench-pkg-managers/linkat_eacces_wrap.c) 包裹 `janux` 与 `tawcroot`，对 `aarch64` `__NR_linkat (37)` 返回 `SECCOMP_RET_ERRNO | EACCES (13)`。根据 Linux 多层 seccomp 过滤器的严格优先级：

```text
SECCOMP_RET_TRAP (0x00030000) < SECCOMP_RET_ERRNO (0x00050000) < SECCOMP_RET_TRACE (0x7ff00000) < SECCOMP_RET_ALLOW (0x7fff0000)
```

1. **在 `janux` 与 `tawcroot`（`SECCOMP_RET_TRAP`）下：** 客体发起 `linkat(2)` 时优先命中 `RET_TRAP` 进入运行时的 `SIGSYS` 处理器；当运行时从自身白名单 IP 发起宿主 `linkat(2)` 时，内层放行 `ALLOW`、外层返回 `ERRNO(-EACCES)`，从而 100% 触发与 Android App 中一致的 `host_linkat_or_copy` / `linkstore` 路径。
2. **在 `proot --link2symlink`（`SECCOMP_RET_TRACE`）下：** **绝对不能**套用 `linkat_eacces_wrap`，因为 `RET_ERRNO` 优先级高于 `RET_TRACE`，会在 `proot` 的 `ptrace` 拦截前短路返回 `-EACCES`。不包裹外层 filter 时，`proot --link2symlink` 会在 `ptrace` 入口无条件将每次 `linkat` 重写为 `.l2s.*` 符号链接，与真实 Android 运行行为完全一致。

每次开跑前，测试框架都会对全部 5 套运行时执行 `ln a b` + `cmp` + `stat` + 宿主文件系统自检：

| 运行时 | 是否包裹 `linkat_eacces_wrap` | 退出码 | 客体同 Inode | 客体 `st_nlink` | 宿主机实测文件系统行为 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `native_chroot` | 否 | `0` | 是 | `2` | 真实 `f2fs` 硬链接（`st_nlink=2`） |
| `janux_base` | **是** | `0` | 否 | `1` | `host_linkat_or_copy` 4 KiB `read`/`write` 拷贝（独立 inode，字节完全一致） |
| `janux_cfr` | **是** | `0` | 否 | `1` | `host_linkat_or_copy` `copy_file_range` 拷贝（独立 inode，字节完全一致） |
| `tawcroot` | **是** | `0` | 是 | `2` | 符号链接 `a,b -> tawcroot:link:<ino>` + `../tawcroot/link/` 底层文件与 `.cnt` 计数 |
| `proot_l2s` | 否 *（无条件重写）* | `0` | 是 | `2` | 符号链接 `a,b -> .l2s.a0001 -> .l2s.a0001.0002` |

### 离线测试样本（Fixture）规格与隔离协议

所有负载均在预热缓存后 **100% 离线执行**，消除任何网络波动干扰。每组运行时启动前都会从只读主样本 `cp -a` 拷贝一份**完全独立的隔离缓存目录**，避免 `tawcroot` 的 `linkstore` 晋升或 `proot` 的 `.l2s.*` 重命名污染其他运行时。每个测试单元均执行 **1 轮预热（Round 0）+ 5 轮正式计时（Rounds 1–5）**，并在每轮结束后校验生成文件数、符号链接数及完整性（正式轮次共 0 个损坏 Token）。

| 样本 | 清单与内容 | 包 / Wheel 数 | 安装常规文件数 | 符号链接数 | 目录总大小 | `≤ 4 KiB` | `4–64 KiB` | `≤ 64 KiB` 累计 | `64 KiB–1 MiB` | `> 1 MiB` |
| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **JS/TS（`npm`/`pnpm`/`bun`）** | [`package.json`](../../tools/bench-pkg-managers/fixtures/package.json)（13 个直接依赖：React 19、Vite 6、Vitest 3、TypeScript 5.7、Tailwind 3.4、ESLint 9、Prettier 3.5、Axios、Zod） | `npm`: 262 / `pnpm`: 260 / `bun`: 259 | 5,836 (`npm`) / 5,922 (`pnpm`) / 5,827 (`bun`) | 28 | 94.21 MiB | 4,406 *（含 14 个 0 B）*（**75.5%**） | 1,245（**21.3%**） | **96.8%** | 174（3.0%） | 11（0.19%） |
| **Python（`uv`）** | [`requirements-locked.txt`](../../tools/bench-pkg-managers/fixtures/requirements-locked.txt)（FastAPI、Uvicorn、Pydantic v2、NumPy、SQLAlchemy、HTTPX、Rich、Jinja2、PyYAML） | 27 个 wheel（wheelhouse 22.85 MiB） | 2,411 *（默认不编译 `.pyc`）* | 0 | 80.07 MiB | 1,214 *（含 80 个 0 B）*（**50.4%**） | 1,065（**44.2%**） | **94.5%** | 125（5.2%） | 7（0.29%） |
| **Python（`pip`）** | 同上 27 个锁定 wheel | 27 个 wheel | 4,044 *（默认编译 `.pyc`）* | 0 | 111.60 MiB | 1,784 *（含 80 个 0 B）*（**44.1%**） | 2,018（**49.9%**） | **94.0%** | 235（5.8%） | 7（0.17%） |
| **Git 仓库** | 确定性 3,500 文件工作树（`5` 次提交、`500` 文件 `vA ↔ vB` 差异，打包裸仓 `6.22 MiB`） | 3,500 个跟踪文件 | 3,500 | 0 | 27.10 MiB | 2,653（**75.8%**） | 769（**22.0%**） | **97.8%** | 76（2.2%） | 2（0.06%） |

**样本中体积最大的代表性单文件**（也是 `copy_file_range` 吞吐优势最集中的位置）：
- **Python（`uv`/`pip`）：** `numpy.libs/libscipy_openblas64_-48fd33d4.so`（**23.46 MiB**）、`numpy/_core/_multiarray_umath...so`（**4.77 MiB**）、`pydantic_core/_pydantic_core...so`（**4.03 MiB**）、`yaml/_yaml...so`（**2.32 MiB**）、`sqlalchemy/cyextension/collections...so`（**1.83 MiB**）——仅这 5 个二进制扩展就占了 `uv` 80.07 MiB 依赖树的 **45.5%**。
- **JS/TS：** `@esbuild/linux-arm64/bin/esbuild`（**9.13 MiB**）、`typescript/lib/typescript.js`（**8.63 MiB**）、`typescript/lib/_tsc.js`（**5.87 MiB**）、`tailwindcss/peers/index.js`（**4.30 MiB**）、`rollup.linux-arm64-gnu.node`（**1.92 MiB**）。
- **Git：** `rollup.linux-arm64-gnu.node`（**1.92 MiB**）、`@babel/parser/lib/index.js.map`（**1.43 MiB**）。

---

## 1. `host_linkat_or_copy` 微基准测试（`0 B`–`16 MiB`）

针对每档文件大小（`0 B`–`64 KiB` 各 `200` 次、`1 MiB` 为 `50` 次、`16 MiB` 为 `10` 次），微基准在 **5 轮交错运行**（另加 1 轮预热）中分别测量两个阶段：

- **首次链接（1st link，`src → dst1`）：** 缓存文件首次被硬链接（`tawcroot` 与 `proot` 必须将源文件晋升/重命名并改写两个符号链接）。
- **二次链接（2nd link，`src → dst2`）：** 对已晋升的缓存文件再次创建硬链接（`tawcroot` 仅递增 `.cnt` 并新建 1 个符号链接；`janux` 仍执行拷贝）。

| 文件大小 | 阶段 | `native_chroot` | `janux_base`（4 KiB `read`/`write`） | **`janux_cfr`（`copy_file_range`）** | `tawcroot`（`linkstore`） | `proot_l2s`（`--link2symlink`） | `cfr` vs `base` |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `0 B` | 1st link | 4.5 µs | 20.7 µs | **20.9 µs** | 89.0 µs | 111.3 µs | **0.99×** |
| `0 B` | 2nd link | 4.8 µs | 21.2 µs | **21.0 µs** | 56.7 µs | 101.8 µs | 1.01× |
| `4 KiB` | 1st link | 4.4 µs | 23.3 µs *（167 MiB/s）* | **23.4 µs *（167 MiB/s）*** | 88.4 µs | 108.9 µs | **1.00×** |
| `4 KiB` | 2nd link | 4.7 µs | 24.1 µs | **24.1 µs** | 57.5 µs | 116.1 µs | 1.00× |
| `64 KiB` | 1st link | 4.7 µs | 64.2 µs *（973 MiB/s）* | **47.6 µs *（1,313 MiB/s）*** | 90.2 µs | 106.0 µs | **1.35×** |
| `64 KiB` | 2nd link | 4.8 µs | 65.1 µs | **47.7 µs** | 57.8 µs | 99.2 µs | **1.37×** |
| `1 MiB` | 1st link | 4.2 µs | 709.3 µs *（1,410 MiB/s）* | **432.9 µs *（2,310 MiB/s）*** | 88.6 µs | 100.1 µs | **1.64×** |
| `1 MiB` | 2nd link | 3.9 µs | 720.7 µs | **443.6 µs** | 56.8 µs | 92.1 µs | **1.62×** |
| `16 MiB` | 1st link | 5.7 µs | 11,407.7 µs *（1,403 MiB/s）* | **7,189.5 µs *（2,225 MiB/s）*** | 94.5 µs | 101.3 µs | **1.59×** |
| `16 MiB` | 2nd link | 3.4 µs | 13,377.9 µs | **6,423.8 µs *（2,491 MiB/s）*** | 56.2 µs | 91.0 µs | **2.08×** |

### 性能交叉点解析

- **小文件（`≤ 64 KiB`）—— `janux_cfr` 全面领先：** 在 `0 B–4 KiB` 上，`janux_cfr` 仅需 **`20.9–24.1 µs`**，快于 `tawcroot`（`56.7–89.0 µs`）**`2.38×–4.25×`**，快于 `proot_l2s`（`101.8–116.1 µs`）**`4.66×–5.32×`**。即便放大到 `64 KiB`，`janux_cfr`（`47.6 µs`）依然在首/次链接上双杀 `tawcroot`（`1.90×` / `1.21×`）与 `proot_l2s`（`2.23×` / `2.08×`）。由于真实 `node_modules` 与 Python venv 中 **94.5%–96.8%** 的文件都在 `64 KiB` 以内，这一优势直接转化为端到端的全面胜出。
- **中大文件（`≥ 64 KiB`）—— `copy_file_range` 最高砍半拷贝耗时：** 将拷贝迁入内核态（以 16 MiB 为上限分块调用 `copy_file_range(2)`，并对 `0 B` 常规文件直接跳过数据读取）省去了成百上千次 4 KiB 用户态/内核态往返，使 `64 KiB`–`16 MiB` 提速 **`1.35×–2.08×`**，拷贝吞吐由 `~1,400 MiB/s` 跃升至 **`2,310 MiB/s`**（1 MiB 首次链接，约 `2.26 GiB/s`）与 **`2,491 MiB/s`**（16 MiB 二次链接，约 `2.43 GiB/s`）。在 Android `< 14` 等 Zygote seccomp 拦截 `__NR_copy_file_range` 的旧系统上，`janux` 的 `SIGSYS` 处理器会返回 `-ENOSYS` 并原子缓存至 `g_cfr_nosys`，随后无感回退至 `read`/`write`。
- **超大单文件（`≥ 1 MiB`）—— O(1) 硬链接仿真单次调用更快：** `tawcroot`（首链 `~89 µs` / 次链 `~57 µs`）与 `proot_l2s`（`~100 µs` / `~91 µs`）耗时与文件大小无关，单次调用交叉点位于 **`64 KiB` 与 `1 MiB` 之间**。若场景以海量 MB 级大文件硬链接为主，O(1) 仿真单次更省时，但代价是在主导真实开发树的数千个小文件上背负高昂的元数据开销（`flock`、`.cnt` 文件读写或 `ptrace` 陷入）。

---

## 2. 六大工具端到端耗时矩阵（`git`、`npm`、`pnpm`、`bun`、`pip`、`uv`）

### 稳态耗时对比（Rounds 1–5 中位数）

| 测试负载 | `native_chroot` | `janux_base` | `janux_cfr` | `janux_recommended` | `tawcroot` | `proot_l2s` | `cfr` / `base` | 最优 `janux` vs `tawcroot` | 最优 `janux` vs `proot_l2s` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `npm`（`npm ci`） | 1.13 s | 1.14 s | **1.12 s** | — | 1.21 s | 5.27 s | 1.01× | **1.08×** | **4.69×** |
| `pnpm`（`pnpm install`） | 221.7 ms | 352.9 ms | 347.0 ms | **300.1 ms**（`copy`） | 621.2 ms | 2.32 s | 1.02× | **2.07×** *（默认 1.79×）* | **7.74×** *（默认 6.69×）* |
| `bun`（`bun install`） | 114.5 ms | 180.6 ms | 167.6 ms | 205.2 ms（`copyfile`） / **158.8 ms**（`symlink`） | 475.7 ms | 1.19 s | **1.08×** | **3.00×** *（默认 2.84×）* | **7.50×** *（默认 7.11×）* |
| `uv`（`uv venv` + `uv pip install`） | 103.2 ms | 209.9 ms | **183.5 ms** | 211.9 ms（`copy`） | 276.3 ms | 750.3 ms | **1.14×** | **1.51×** | **4.09×** |
| `pip`（`venv` + `pip install`） | 3.57 s | 3.72 s | **3.74 s** | — | 3.92 s | 7.28 s | 1.00× | **1.05×** | **1.95×** |
| `git_status`（×10 `--porcelain`） | 123.5 ms | 298.3 ms | **300.6 ms** | — | 355.4 ms | 4.55 s | 0.99× | **1.18×** | **15.14×** |
| `git_checkout`（`vA→vB→vA`） | 132.0 ms | 211.1 ms | **211.5 ms** | — | 241.4 ms | 1.33 s | 1.00× | **1.14×** | **6.28×** |
| `git_clone_local` | 170.5 ms | 失败（`rc=128`） | 失败（`rc=128`） | **242.2 ms**（`--no-hardlinks`） | 273.8 ms | 678.9 ms | — | **1.13×** | **2.80×** |

<details>
<summary><b>展开查看：Rounds 1–5 最小–最大耗时区间（稳定性检验）</b></summary>

所有测试单元的 5 轮正式计时均满足 **0 次频率漂移**，波动区间高度收敛：

| 测试负载 | `native_chroot`（min–max） | `janux_cfr`（min–max） | `janux_recommended`（min–max） | `tawcroot`（min–max） | `proot_l2s`（min–max） |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `npm` | 1.09–1.14 s | 1.10–1.15 s | — | 1.18–1.23 s | 5.19–5.39 s |
| `pnpm` | 177.2–245.4 ms | 301.3–359.8 ms | 284.5–318.5 ms（`copy`） | 607.3–643.4 ms | 2.27–2.47 s |
| `bun` | 107.4–123.6 ms | 164.4–172.6 ms | 167.0–267.2 ms（`copyfile`） / 148.9–169.7 ms（`symlink`） | 474.2–483.4 ms | 1.15–1.26 s |
| `uv` | 102.9–115.5 ms | 182.0–196.7 ms | 210.0–213.8 ms（`copy`） | 264.9–315.1 ms | 730.9–803.9 ms |
| `pip` | 3.57–3.59 s | 3.72–3.78 s | — | 3.91–3.99 s | 7.21–7.29 s |
| `git_status` | 116.9–130.3 ms | 295.2–309.9 ms | — | 351.3–364.4 ms | 4.22–4.76 s |
| `git_checkout` | 128.7–147.8 ms | 210.5–222.9 ms | — | 239.6–247.7 ms | 1.15–1.57 s |
| `git_clone_local` | 166.5–184.7 ms | 失败（`rc=128`） | 240.8–248.6 ms（`--no-hardlinks`） | 272.5–276.1 ms | 668.3–1,052.0 ms |

</details>

### Round 0（冷缓存首次晋升）vs 稳态（Rounds 1–5）

采用硬链接仿真的运行时（`tawcroot` `linkstore` 与 `proot --link2symlink`）在缓存包**首次**装入项目时，需要额外承担将原始缓存文件迁移入 linkstore / `.l2s.*` 并用符号链接回填原路径的「首次晋升惩罚」：

| 测试负载 | `janux_cfr`（r0 → r1–5 中位数） | `tawcroot`（r0 → r1–5 中位数） | `proot_l2s`（r0 → r1–5 中位数） |
| :--- | ---: | ---: | ---: |
| `pnpm` | 350.4 ms → 347.0 ms（**1.01×**） | 1.15 s → 621.2 ms（**1.85×**） | 2.97 s → 2.32 s（**1.28×**） |
| `bun` | 167.1 ms → 167.6 ms（**1.00×**） | 775.9 ms → 475.7 ms（**1.63×**） | 1.68 s → 1.19 s（**1.41×**） |
| `uv`\* | 317.7 ms → 183.5 ms（**1.73×**） | 537.2 ms → 276.3 ms（**1.94×**） | 892.1 ms → 750.3 ms（**1.19×**） |

*\*关于 `uv` Round 0 的测试口径说明：* 在计时矩阵中，每组运行时都将 `py-wheels` 拷贝到了各自隔离的 `$W/caches/py-wheels` 路径，导致 `uv` 在 Round 0 需针对新的 `--find-links` 路径做一次索引/解包（所有运行时均多出约 `180 ms`，包括 `native_chroot`：`293.0 ms → 103.2 ms`）。`tawcroot` 则同时叠加了该索引开销与首次晋升开销（`537.2 ms → 276.3 ms`，`1.94×`）；Rounds 1–5 均直接命中已热解包的缓存。

在缓存结构前后完全一致的 `pnpm` 与 `bun` 上，`janux_cfr` 表现为**零冷晋升开销（`1.00×–1.01×`）**，而 `tawcroot` 在首次安装时慢 **`1.63×–1.85×`**（`pnpm` 耗时 `1.15 s`、`bun` 耗时 `775.9 ms`——这意味着面对新拉取缓存的首次安装，`janux_cfr` 比 `tawcroot` 快 **`3.27×`** 和 **`4.64×`**！）。

### 反直觉优化发现：为何 `janux_cfr` 默认模式反而快于显式 `--backend=copyfile` / `--link-mode=copy`

直觉上人们常认为：既然 `janux` 底层会回退拷贝，那把 `bun` 或 `uv` 手动切到显式拷贝模式应该更快。**实测结论恰恰相反：**

- **`bun`：** `janux_cfr` 默认模式（`167.6 ms`）比 `bun --backend=copyfile`（`205.2 ms`）**快 `1.22×`**。
- **`uv`：** `janux_cfr` 默认模式（`183.5 ms`）比 `uv --link-mode=copy`（`211.9 ms`）**快 `1.15×`**。
- **`pnpm`：** `--config.package-import-method=copy`（`300.1 ms`）则比 `janux_cfr` 默认模式（`347.0 ms`）**快 `1.16×`**。
- **`bun --backend=symlink`：** 耗时 **`158.8 ms`**——既是**速度冠军**又是**零拷贝**。

**背后的系统调用原理：**
1. 当原生编译型工具（Zig 编写的 `bun`、Rust 编写的 `uv`）在 `janux_cfr` 下直接调用 `linkat(src, dst)` 时，每个文件只触发 **1 次 `SIGSYS` 陷入**。进入处理器后，`janux` 一次性解析源/目标路径，然后全程通过宿主直通系统调用完成 `openat` + `openat` + 内核态 `copy_file_range` + `close` × 2，不再产生额外陷入。一旦显式开启 `--backend=copyfile` / `--link-mode=copy`，客体自身就会连续发出多条被拦截的系统调用（`openat(src)`、`statx`/`fstat`、`openat(dst)`、`copy_file_range`/`read`/`write`、`fchmod`/`utimensat`、`close`），使每个文件的 `SIGSYS` 路径翻译次数成倍放大。
2. **`pnpm`** 运行在 Node.js（`libuv`）上，其默认的 `package-import-method=auto` 会在 JS/libuv 层先探测 reflink 并走额外的异常处理回退链；显式设为 `copy` 可跳过探测，直达 `libuv` 精简的 `uv_fs_copyfile` 路径，因此更快（`300.1 ms`）。
3. **`bun --backend=symlink`** 对每个文件仅执行 1 次指向全局缓存的 `symlinkat`（`node_modules` 内为 `0` 个常规文件 + `5,855` 个符号链接），完全跳过文件数据拷贝。

---

## 3. 实际磁盘占用与多项目去重对比（`du -sk -c`）

在无法使用真实内核硬链接的环境下，速度之外同样需要正视磁盘占用。我们在共享同一份缓存目录的前提下，依次向 **Project 1** 和 **Project 2** 安装完全相同的依赖树，并用 `du -sk -c` 统计真实占用的 `f2fs` 磁盘块（对 `tawcroot` 同步计入 `../tawcroot` 的 linkstore 元数据）：

| 工具 | 对比组 | 仅缓存（Store） | 缓存 + 1 项目 | 缓存 + 2 项目 | +项目 1 增量 | +项目 2 增量 |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: |
| `pnpm` | `native_chroot` | 112.7 MiB | 118.8 MiB | 124.9 MiB | +6.1 MiB | +6.1 MiB |
| `pnpm` | `janux_base` / `janux_cfr` / `janux_recommended` | 112.7 MiB | 228.6 MiB | 344.6 MiB | +115.9 MiB | +115.9 MiB |
| `pnpm` | `tawcroot` *（含 `../tawcroot`）* | 112.7 MiB | 141.0 MiB | 147.1 MiB | +28.3 MiB | **+6.1 MiB** |
| `pnpm` | `proot_l2s` *（含 11,128 个 `.l2s.*` 文件）* | 112.7 MiB | 123.5 MiB | 130.2 MiB | +10.8 MiB | **+6.7 MiB** |
| `bun` | `native_chroot` | 133.8 MiB | 136.8 MiB | 139.7 MiB | +3.0 MiB | +3.0 MiB |
| `bun` | `janux_base` / `janux_cfr` / `janux_recommended` | 133.8 MiB | 246.7 MiB | 359.6 MiB | +112.9 MiB | +112.9 MiB |
| `bun` | **`janux_bun_symlink`**（`--backend=symlink`） | 133.8 MiB | **136.8 MiB** | **139.7 MiB** | **+3.0 MiB** | **+3.0 MiB** |
| `bun` | `tawcroot` *（含 `../tawcroot`）* | 133.8 MiB | 160.0 MiB | 163.0 MiB | +26.2 MiB | **+3.0 MiB** |
| `bun` | `proot_l2s` *（含 11,644 个 `.l2s.*` 文件）* | 133.8 MiB | 137.3 MiB | 140.3 MiB | +3.5 MiB | **+3.0 MiB** |
| `uv` | `native_chroot` | 86.4 MiB | 87.8 MiB | 89.2 MiB | +1.4 MiB | +1.4 MiB |
| `uv` | `janux_base` / `janux_cfr` / `janux_recommended` | 86.4 MiB | 172.7 MiB | 259.1 MiB | +86.4 MiB | +86.4 MiB |
| `uv` | `tawcroot` *（含 `../tawcroot`）* | 86.4 MiB | 97.0 MiB | 98.4 MiB | +10.6 MiB | **+1.4 MiB** |
| `uv` | `proot_l2s` *（含 4,608 个 `.l2s.*` 文件）* | 86.4 MiB | 88.0 MiB | 89.4 MiB | +1.6 MiB | **+1.4 MiB** |

*（`uv` 磁盘测试直接复用了预热好的 `--find-links` 路径，因此统计结果纯净反映 Store + venv 占用，不含重复解包副本。）*

**磁盘空间解读：**
- **多项目去重是 `tawcroot` 与 `proot --link2symlink` 的真实优势：** 到第 2 个项目时，两者的边际增量与原生 `chroot` 基本持平（`pnpm` `+6.1–6.7 MiB`、`bun` `+3.0 MiB`、`uv` `+1.4 MiB`）；不过 `tawcroot` 在第 1 个项目时会多付出一次 linkstore 元数据开销（`.cnt` 文件与符号链接块使 `pnpm` 多占 `+22.2 MiB`、`bun` 多占 `+23.2 MiB`、`uv` 多占 `+9.2 MiB`）。
- **`janux` 在 `pnpm` 与 `uv` 上以空间换速度与简洁性：** 每个 `pnpm`（`+115.9 MiB`）或 `uv`（`+86.4 MiB`）项目拥有独立文件副本，彻底规避了跨目录符号链接重写与并发引用计数竞态。
- **`bun --backend=symlink` 为 Oronix 带来鱼与熊掌兼得：** 每项目增量与原生 `chroot` 完全一致（**`+3.0 MiB`**，Store + 2 项目总计仅 `139.7 MiB`——比默认拷贝省下 **220 MiB**、甚至比 `tawcroot` 少占 **23.3 MiB**），同时速度仍领先 `tawcroot` **`3.00×`**。

---

## 4. 已验证兼容性发现与实用配置建议

以下列出测试期间在各运行时中经实证复现的全部兼容性与行为发现：

1. **`janux` —— `git clone --local` 触发 CVE-2022-39253 校验（功能限制）：**
   - **现象：** `git 2.56.1` 在 `janux_base` 与 `janux_cfr` 下执行 `git clone --local` 会以退出码 `128` 失败（`fatal: hardlink different from source at '.../pack-*.rev'`）。
   - **根因：** Git 针对 CVE-2022-39253 在 `builtin/clone.c:copy_or_link_directory()` 中增加了校验：调用 `link()` 后立即 `lstat()` 比对源/目标 packfile 的 `st_dev` 与 `st_ino` 是否一致。由于 `janux` 回退为文件拷贝产生独立 inode，Git 主动中止克隆。
   - **解决方法：** 传入 **`git clone --no-hardlinks`**（或改用 `file:///...` URL）。在 `janux_recommended` 中实测中位数 **`242.2 ms`**、100% 校验通过，快于 `tawcroot` **`1.13×`**、快于 `proot_l2s` **`2.80×`**。
2. **`tawcroot`（`dbbb002`）—— 未绑核 8 核并发下 `linkstore` 同进程多线程 TOCTOU 竞态（正确性竞态）：**
   - **现象：** 在未绑核的 8 核并发执行下，`tawcroot` 的 `linkstore` 在缓存文件首次晋升期间会触发同进程多线程 TOCTOU 竞态：
     - `bun install`（8 核未绑核）使重复传递依赖 `glob-parent`（位于 `chokidar` 与 `fast-glob` 下）中的 3–5 个文件被双重包装成悬空 linkstore 符号链接（`LICENSE`/`README.md`/`index.js -> tawcroot:link:<ino>`），但进程仍返回退出码 `0`。
     - `pnpm install`（8 核未绑核磁盘测试）在多线程并发硬链接共享 MIT `LICENSE` 哈希（`store/v11/files/29/844c...8c5`）时直接报错退出：`os error 2 (No such file or directory)`。
     - 在 2 核绑定（`taskset 0xc0`）下，`bun` 与 `pnpm` 全部 6 轮均未触发竞态（**0 个损坏 Token**）。
   - **根因：** `tawcroot` 的 `linkstore` 通过共享全局描述符 `g_lock_fd` 上的 `flock()` 加锁；Linux 的 `flock()` 仅在**跨进程**之间互斥，**无法互斥同一进程内的多个工作线程**（如 `bun` / `pnpm` 线程池）。
3. **`tawcroot`（`dbbb002`）—— `-b` 绑定挂载内的绝对符号链接（兼容细节）：**
   - **现象：** Nix 的 `nodejs-24.22.3/bin/node -> /nix/store/...-nodejs-slim-24.22.3/bin/node` 位于 `-b /nix` 绑定挂载内，在 `tawcroot` 下 `exec`/`open` 返回 `ENOENT`。
   - **处理：** 测试脚本在全部运行时上统一将 `BENCH_PATH` 直接指向真实的 `nodejs-slim-24.22.3/bin` 与 `nodejs-slim-24.22.3-npm/bin` 路径。
4. **Termux `proot 5.1.107.105` —— 参数大小写差异（方法说明）：**
   - 小写 `-l` / `--link2symlink` 才是硬链接转符号链接开关，大写 `-L` 仅用于修正 `lstat` 符号链接长度。宿主机检查已证实 `--link2symlink` 实际生效并生成了 `.l2s.*` 文件（`pnpm` 11,128 个、`bun` 11,644 个、`uv` 4,608 个）。

### 面向 Oronix 用户的推荐配置

在 Oronix 实例内直接套用以下配置即可兼顾速度与体验：

```bash
# 1. pnpm：跳过 Node/libuv 的 reflink+hardlink 探测（提速 16%：347.0 ms → 300.1 ms）
pnpm config set package-import-method copy

# 2. bun：全场最快（158.8 ms）+ 与原生一致的磁盘占用（每项目仅 +3.0 MiB）
#    （若个别构建工具不允许指向项目目录外的符号链接，直接保留 Bun 默认模式即可——
#     切勿设为 --backend=copyfile，反而更慢。）
cat >> ~/.bunfig.toml <<'EOF'
[install]
backend = "symlink"
EOF

# 3. uv：保持默认 link 模式即可！（默认 183.5 ms，快于 --link-mode=copy 的 211.9 ms）
#    除非明确想消除 uv 的回退提示，否则不要强行设置 UV_LINK_MODE=copy。

# 4. git：本地同分区克隆时绕过 CVE-2022-39253 硬链接 inode 校验
git clone --no-hardlinks /path/to/local/repo target-dir
# 或设置便捷别名：
git config --global alias.lclone "clone --no-hardlinks"
```

---

## 5. 复现基准测试

完整的自动化脚本、seccomp 包装器、锁定依赖清单、原始数据与报告分析脚本均已收录在 [`tools/bench-pkg-managers/`](../../tools/bench-pkg-managers/README.md)：

```bash
# 直接基于仓库内的 OPD2413 原始 JSON 重新生成全套 Markdown 汇总表（无需连接设备）
python3 tools/bench-pkg-managers/analyze.py \
  tools/bench-pkg-managers/results/opd2413-20261225.json

# 在已 Root 的 arm64-v8a Android 真机上通过 ADB 完整复现锁频测试
./tools/bench-pkg-managers/run-android-bench.sh \
  --bin-dir /tmp/oronix-pkgbench/bin \
  --out-dir /tmp/oronix-pkgbench/out
```

二进制编译参数、命令行选项与设备清理保护机制请参阅 [`tools/bench-pkg-managers/README.md`](../../tools/bench-pkg-managers/README.md)。同台 OPD2413 设备的单核系统调用微基准与 GPU 实测请参阅 [性能基准测试与已验证应用](./benchmarks.md) 与 [Oronix 对比 TAWC](./comparisons/tawc.md)；关于运行时硬链接边界说明请参阅 [安全模型、兼容性与已知限制](./security-and-limitations.md)。
