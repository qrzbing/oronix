[← README](../../README_zh.md) | [English](../benchmarks.md) | 简体中文

# 性能基准测试与已验证应用

本文档记录 Oronix 在真机上的 CPU / 系统调用微基准测试、高通 Adreno Turnip + Zink GPU 硬件加速实测数据，以及已验证可正常运行的应用与工具链。

---

## janux vs proot vs native chroot

### 测试环境与方法

| 参数 | 配置 |
| :--- | :--- |
| **测试设备与系统** | **OPD2413**（`SM8750P`、Android 16、Linux `6.6.118`、`aarch64`、SELinux Enforcing），通过 `adb shell` 运行 |
| **CPU 与锁频设置** | `policy6` 设为 `performance` 并锁定在 `3.072 GHz`，通过 `taskset 80` 严格绑定至单颗超大核（`CPU 7`）；每轮测试前后均校验 `cpuinfo_cur_freq` 恒为 `3072000 kHz` |
| **测试方法** | 热页缓存（warm-cache）下交错运行 3 轮，取中位数 |
| **共享 Rootfs** | 四组配置共享同一份 Oronix Nix glibc rootfs（`gcc 16.2.0`、`git 2.56.1`、`python 3.14.10`、`coreutils 9.12`） |
| **运行时版本** | `libjanux.so`（`v0.4.5`）对比 Termux `proot 5.1.107.105` |

### 实测结果（单颗锁频超大核，`taskset 80`）

| 测试项 | `native chroot` | **`janux`** | `proot` (seccomp) | `proot` (no-seccomp) | `janux` vs `proot(seccomp)` | `janux` vs 原生 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `getpid` × 200k | 19.8 ms | **22.2 ms** | 22.1 ms | 4,148.5 ms | 1.00× *(vs no-sc **187×**)* | **1.12×** |
| `pipe` r/w × 100k | 46.7 ms | **49.1 ms** | 49.0 ms | 4,275.3 ms | 1.00× *(vs no-sc **87×**)* | **1.05×** |
| `access` × 20k (`/etc/os-release`) | 9.9 ms | **32.4 ms** | 323.2 ms | 537.4 ms | **10.0×** | **3.28×** |
| `open+close` × 10k (`/etc/os-release`) | 13.9 ms | **25.6 ms** | 163.4 ms | 445.3 ms | **6.38×** | **1.84×** |
| `access` 深路径（depth=6）× 20k | 13.9 ms | **38.1 ms** | 449.8 ms | 673.9 ms | **11.8×** | **2.74×** |
| `/nix/store` 路径命中（depth=6）× 20k | 16.0 ms | **43.9 ms** | 734.3 ms | 950.7 ms | **16.7×** | **2.75×** |
| `true` 启动 × 200 (glibc) | 96.3 ms | **151.2 ms** | 256.1 ms | 514.1 ms | **1.69×** | **1.57×** |
| `git status`（500 文件）× 20 | 30.8 ms | **69.5 ms** | 399.8 ms | 494.1 ms | **5.75×** | **2.26×** |
| `gcc -O2` × 5 | 4,936.3 ms | **4,973.3 ms** | 5,435.3 ms | 5,702.9 ms | **1.09×** | **1.01×** |
| `python3` 启动导入 × 10 | 238.1 ms | **252.9 ms** | 428.8 ms | 563.4 ms | **1.70×** | **1.06×** |

> [!NOTE]
> **多核调度下的影响：** 绑定单颗锁频核心可消除 DVFS 调频抖动，同时让 `proot` 的 tracer 与 tracee 同核共享 L1/L2 缓存（即 `proot` 的理论最佳下界）。在常规多核调度下（即便仅在同锁 `3.072 GHz` 的双超大核 `taskset c0` 上），跨核 `ptrace` 核间中断（IPI）会使 `proot` 的系统调用延迟大约翻倍，`janux` 对 `proot(seccomp)` 的领先优势进一步扩大至：`access` **21×**、`/nix/store` 命中 **30×**、`git status` **12.6×**。

关于 `janux` 与 `tawcroot`（同台 **OPD2413** 锁频 `3.072 GHz` 真机 ARM64 实测对比）、`proot`、Termux 及虚拟机方案的架构差异，请参阅 [Oronix 对比 TAWC](./comparisons/tawc.md)、[方案对比](./comparison.md) 与 [系统架构](./architecture.md)。

---

## 包管理器与 `linkat` 专项基准测试（`git`、`npm`、`pnpm`、`bun`、`pip`、`uv`）

在同台 **OPD2413**（`SM8750P`、Android 16 / API 36、`f2fs`）双超大核锁定 `3.072 GHz`（`taskset 0xc0`，全部 `300/300` 次计时 **0 次频率漂移**）并忠实还原 Android `untrusted_app` SELinux `linkat → EACCES` 的条件下实测（`janux` 与 `tawcroot` 经 `linkat_eacces_wrap` 拦截；Termux `proot 5.1.107.105` 直接运行 `--link2symlink`）：

- **端到端全线领先：** 启用 `copy_file_range(2)` 后，`janux` 在 `npm`、`pnpm`、`bun`、`uv`、`pip` 与 `git` 6 大工具上领先 Termux `proot --link2symlink` **`1.95×–15.14×`**，领先 `tawcroot`（`dbbb002`）**`1.05×–3.00×`**。
- **`copy_file_range` 优化收益：** `host_linkat_or_copy` 在 `≥ 64 KiB` 文件上提速 **`1.35×–2.08×`**（吞吐达 `2,310–2,491 MiB/s`），带动 `uv` 端到端提速 **`1.14×`**（`209.9 → 183.5 ms`）、`bun` 提速 **`1.08×`**（`180.6 → 167.6 ms`）。
- **磁盘空间与配置权衡：** 拷贝回退在 `pnpm`/`uv` 上以多项目磁盘空间换取了小文件速度，而 `bun install --backend=symlink` 可兼得全场最快（`158.8 ms`）与原生一致的 `+3.0 MiB`/项目磁盘增量；`pnpm config set package-import-method copy` 可将 `pnpm` 降至 `300.1 ms`，`git clone --no-hardlinks` 可绕过 Git 的 CVE-2022-39253 硬链接 inode 校验（`242.2 ms`）。

完整实测矩阵、方法论、多项目磁盘去重数据与可复现脚本请参阅 [包管理器与 `linkat` 专项基准测试](./package-manager-benchmarks.md)。

---

## GPU 硬件加速（Adreno 830 / Turnip + Zink）

以下数据同样实测于 **OPD2413**（`SM8750P` / Adreno 830 / Android 16）。驱动安装与呈现模式配置请参阅 [GPU 硬件加速](./gpu-acceleration.md)。

### 渲染管线演进（`Turnip v27.0.0-20261215-A8xx` / `Mesa 26.3.1`）

| 测试负载 | 呈现路径 | 实测结果 |
| :--- | :--- | :--- |
| `vkcube --wsi wayland` | UBWC + 异步 `sync_fd` | 稳态 **`8.3 ms`** 帧间隔（**`120.0 Hz`**） |
| `glmark2-wayland -b terrain --size 1920x1080` | `wl_shm` CPU 读回 | **51 FPS** |
| `glmark2-wayland -b terrain --size 1920x1080` | 线性同步 Kopper | **113 FPS** |
| `glmark2-wayland -b terrain --size 1920x1080` | UBWC + 异步 `sync_fd` | **310 FPS** |
| `glmark2-es2-wayland`（`terrain`，`1920x1080`） | UBWC + 异步 `sync_fd` | **268 FPS** |

### Mailbox 帧合并与虚拟分辨率（`Turnip v27.0.0-20261217-r2-A8xx` / `Mesa 26.3.2`）

在 `3392×2400` 原生窗口上屏下，启用 Mailbox 帧合并、物理尺寸 AHB 降采样 Blit 与虚拟分辨率后的实测表现：

- **完整 33 场景 `glmark2-wayland`**（`3393×2400`，静置 `50 Hz`）：得分由 **146 → 1662**（通过 ADB 实测）。
- **`glmark2-es2-wayland -s 800x600`** 对比 `client`（1:1 居中）与 `800×600@fit`（`3200×2400`，4× HWC `DEVICE` 硬件放大铺满）：
  - `terrain` 场景：**803 / 796 FPS**（较全屏提升 5.5×，HWC 硬件放大零性能损耗，GPU 峰值温度 **`-27°C`**）。
  - 完整 33 场景得分：**1980**（通过 ADB 实测）。

---

## 已验证应用与工具链

在参考设备 **OPD2413** 上已验证正常运行的应用与工具链：

| 类别 | 已验证应用 / 工具链 |
| :--- | :--- |
| **桌面图形应用（12）** | `kitty`、`foot`、`blender`、`vscode`、`zed`、`ghidra`、`musescore`、`wps`、`rnote`、`krita`、`osu!`、`veloren` |
| **命令行与开发工具链（10）** | `gcc`、`git`、`python`、`nodejs`、`go`、`rust`、`tmux`、`neovim`、`openssh`、`nix shell` / `nix develop` |

---

## 复现基准测试

### `janux` 微基准测试（Linux 宿主机）

在 `x86_64` 或 `aarch64` glibc Linux 宿主机上运行（仅需 `gcc`、`readelf` 与 `make`，无需 Android SDK 或 JDK）：

```bash
# 编译并运行独立的 janux 回归测试套件
make -C janux test

# 直接运行微基准测试（支持 --markdown 与 --json 输出）
make -C janux bench
make -C janux bench BENCH_ARGS="--markdown"

# 或在编译 janux 后直接调用测试脚本
./janux/test/run.sh --bench
```

编译期特性开关与基准选项详见 [`janux/README.md`](../../janux/README.md)，完整测试命令请参阅 [从源码构建与测试](./building.md)。

### GPU 快速验证（Nix 实例内）

如需在高通 Adreno 设备上验证 `Turnip · dmabuf` 硬件呈现并测试 OpenGL/Vulkan 吞吐量，请参阅 [GPU 快速冒烟测试与一键诊断上报](./gpu-acceleration.md#gpu-快速冒烟测试与一键诊断上报)。
