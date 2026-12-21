# Changelog

All notable changes to Oronix are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag.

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
