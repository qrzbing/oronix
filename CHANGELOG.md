# Changelog

All notable changes to Oronix are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag.

## Unreleased

### 中文
- 对齐客体 glibc 指纹（同时保留 Stage-0 Alpine 与 `apk`）：原子写入 `/etc/os-release`（`ID=oronix` / `Oronix Linux`）并移除 `/etc/alpine-release` 与 `/usr/lib/os-release`，在 `flake.nix` 底座中加入 `glibc.bin`（`ldd`、`getconf` 等，旧实例可自动提示刷新底座），并在底座就绪时将 `/usr/bin/ldd` 与 `/bin/sh` 原子软链至 Nix 运行时（缺失时自动回退至 musl/BusyBox），解决 VS Code、Zed、`detect-libc`、`rustup`、`uv` 误判为 Alpine/musl 的问题
- `lkernel` 初始加载与用户态 `execve` 时更新内核进程名（`prctl(PR_SET_NAME)` 及非主线程 `execve` 同步写 `/proc/self/task/<pid>/comm`），并保留初始 `argv` 所在页原地覆写 `/proc/<pid>/cmdline`，修复 `fastfetch`（Shell/Terminal）及 `ps`/`htop`/`pgrep` 显示 `liblkernel.so` 的问题

### English
- Aligned guest glibc fingerprint while keeping Stage-0 Alpine/`apk` intact: atomically write `/etc/os-release` (`ID=oronix` / `Oronix Linux`) and remove `/etc/alpine-release` and `/usr/lib/os-release`, add `glibc.bin` (`ldd`, `getconf`, etc.) to `flake.nix` `runtime` (with automatic template refresh prompting for existing instances), and atomically link `/usr/bin/ldd` and `/bin/sh` to the Nix runtime with musl/BusyBox fallbacks, preventing VS Code, Zed, `detect-libc`, `rustup`, and `uv` from misdetecting Alpine/musl
- Updated `lkernel` to set kernel process names (`prctl(PR_SET_NAME)` plus `/proc/self/task/<pid>/comm` for worker-thread `execve`) and overwrite `/proc/<pid>/cmdline` in-place while retaining only the initial `argv` page(s) across `execve`, fixing `fastfetch` Shell/Terminal and `ps`/`htop`/`pgrep` reporting `liblkernel.so`

## v0.3.1 (2026-12-22)

### 中文
- 新增轻量级多语言架构（构建期编译 DEFLATE 压缩行索引资产，每语种约 20 KB），内置英文与简体中文，支持应用内手动切换语言与社区单文件 PR 贡献
- 默认客体语言环境 `LANG` 切换为 `en_US.UTF-8`（默认底座已内置 `glibcLocales`，Stage-0 引导期自动回退 `C.UTF-8`）
- 首次启动默认镜像源按应用语言自动选择（中文默认清华 TUNA，非中文默认官方上游），并修复多处依赖中文文案的分支判断
- 绑定挂载上限由 16 条提升至 128 条（UI 预留 5 条系统挂载，支持最多 123 条用户挂载），并改为系统挂载优先合并，修复用户挂载过多时挤掉 `/nix`、Wayland、音频与 Zink 挂载的问题
- Wayland GPU 呈现器新增 1 槽 Mailbox 帧合并与 `pick_slot` / `on_tx_complete` 同步修复，解除低刷新率与无帧回调渲染下的缓冲池阻塞，并大幅降低无效 Blit
- Wayland 合成器升级至 `wl_compositor` v6（支持 `preferred_buffer_scale` / `preferred_buffer_transform`），`dmabuf` 呈现按目标物理尺寸分配 AHB 并启用 `VK_FILTER_LINEAR` 降采样，同时修正非分数缩放客户端的超采与坐标对齐
- 新增每窗口视口尺寸与虚拟分辨率模式（全屏、固定分辨率 1:1 居中、虚拟分辨率等比 HWC 硬件铺满、`client` / `client@fit` 客户端自定尺寸），支持应用设置持久化、模板导入导出、运行中任务弹窗一键实时切换及按客户端动态同步 `wl_output.scale`

### English
- Added lightweight i18n architecture (build-time compiled, DEFLATE-compressed line-indexed assets, ~20 KB per language) with English and Simplified Chinese, in-app manual language switching, and single-file JSON community PR support
- Switched default guest `LANG` to `en_US.UTF-8` (`glibcLocales` already included in the default base, with automatic `C.UTF-8` fallback during Stage-0 bootstrap)
- Selected default Nix mirror by active locale on fresh install (Tsinghua TUNA for Chinese, Official Upstream otherwise) and replaced hardcoded Chinese string checks in core logic
- Raised `-b` bind mount limit from 16 to 128 (reserving 5 slots for system mounts, up to 123 user mounts in UI) and prioritized system binds ahead of user binds so `/nix`, Wayland, PulseAudio, and Zink mounts cannot be crowded out
- Added 1-slot Mailbox frame coalescing and fixed `pick_slot` / `on_tx_complete` slot pacing in the Wayland GPU presenter, unblocking uncapped / low-refresh rendering without wasted blits
- Upgraded the Wayland compositor to `wl_compositor` v6 (`preferred_buffer_scale` / `preferred_buffer_transform`), capped `dmabuf` AHB allocations to physical target size with `VK_FILTER_LINEAR` downsampling, and fixed non-fractional client oversampling and coordinate alignment
- Added per-window viewport sizing and hardware-scaled virtual resolution modes (fullscreen, 1:1 centered, aspect-fit HWC upscale, and unmaximized `client` / `client@fit`), with per-app & template persistence, live switching in the running tasks dialog, and per-client `wl_output.scale` synchronization

## v0.3.0 (2026-12-21)

### 中文
- 新增分屏场景下从 Android 向 Linux 窗口拖拽传文件（支持 Wayland 与 X11）
- 新增内置 SSH 密钥库（纯 Java 生成 Ed25519/RSA、安全同步到容器）与声明式安装模板
- 重构设置子页面与新建实例向导，新增运行中任务快速切换、关于与赞助页面
- 修复 Dolphin/XDG 默认应用、终端退出递归崩溃、Nix 镜像预拉取及多项安全边界问题
- APK 改为仅打包 `arm64-v8a`，减小安装包体积

### English
- Added split-screen Android-to-Linux drag-and-drop file transfer (Wayland & X11)
- Added built-in SSH key vault (pure-Java Ed25519/RSA generation & guest sync) and declarative install templates
- Redesigned settings sub-pages and create-instance wizard; added running tasks switcher, About, and Sponsor pages
- Fixed Dolphin/XDG default apps, terminal exit recursion crash, Nix mirror prefetch, and multiple security/UI issues
- Packaged `arm64-v8a` only to reduce APK size
