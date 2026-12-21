# Changelog

All notable changes to Oronix are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag.

## Unreleased

### 中文
- 新增轻量级多语言架构（构建期编译 DEFLATE 压缩行索引资产，每语种约 20 KB），内置英文与简体中文，支持应用内手动切换语言与社区单文件 PR 贡献
- 默认客体语言环境 `LANG` 切换为 `en_US.UTF-8`（默认底座已内置 `glibcLocales`，Stage-0 引导期自动回退 `C.UTF-8`）
- 首次启动默认镜像源按应用语言自动选择（中文默认清华 TUNA，非中文默认官方上游），并修复多处依赖中文文案的分支判断
- 绑定挂载上限由 16 条提升至 128 条（UI 预留 5 条系统挂载，支持最多 123 条用户挂载），并改为系统挂载优先合并，修复用户挂载过多时挤掉 `/nix`、Wayland、音频与 Zink 挂载的问题

### English
- Added lightweight i18n architecture (build-time compiled, DEFLATE-compressed line-indexed assets, ~20 KB per language) with English and Simplified Chinese, in-app manual language switching, and single-file JSON community PR support
- Switched default guest `LANG` to `en_US.UTF-8` (`glibcLocales` already included in the default base, with automatic `C.UTF-8` fallback during Stage-0 bootstrap)
- Selected default Nix mirror by active locale on fresh install (Tsinghua TUNA for Chinese, Official Upstream otherwise) and replaced hardcoded Chinese string checks in core logic
- Raised `-b` bind mount limit from 16 to 128 (reserving 5 slots for system mounts, up to 123 user mounts in UI) and prioritized system binds ahead of user binds so `/nix`, Wayland, PulseAudio, and Zink mounts cannot be crowded out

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
