[← README](../../README_zh.md) | [English](../comparison.md) | 简体中文

# 方案对比：Oronix 与主流 Android Linux 方案

在未 Root 的 Android 设备上运行 Linux 与 Nix 已有多种成熟路线，各自采用不同的执行模型，优势与边界也各不相同。本页从工程角度客观对比 **Oronix**、**[TAWC](./comparisons/tawc.md)**、**`nix-on-droid`**、**Termux + `proot-distro`** 与 **Android Linux Terminal (AVF)**，帮助你按实际工作流选出最合适的工具。

> [!TIP]
> **同类深度专项对比**：针对同代或高频被问及的竞品，我们单独维护可直接分享的一对一深度对比页（含同机实测数据）：
> - **[Oronix 对比 TAWC (`wmww/tawc`) →](./comparisons/tawc.md)** — 同属 `seccomp-bpf` + `SIGSYS` + 内置 Wayland 的直接同代路线。

---

## 架构与取舍一览

| 维度 | Oronix | [TAWC](./comparisons/tawc.md) | `nix-on-droid` | Termux + `proot-distro` | Android Linux Terminal (AVF) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **底层机制** | 进程内 `seccomp-bpf` + `SIGSYS` 运行时（`janux`，纯用户态 `exec`），直接在 Android 内核上运行 glibc Nix 客体 | 进程内 `seccomp-bpf` + `SIGSYS` 运行时（`tawcroot`，内核重执行），运行原生 Arch ARM / Debian 客体 | Termux 应用分支 + 静态 `proot`（`ptrace`）+ Nix 引导环境 | 原生 Android Bionic 软件包直接跑在宿主内核上；`proot-distro` 通过 `proot`（`ptrace`）叠加 glibc Linux 根文件系统 | 完整的 `pKVM` / `crosvm` Debian 虚拟机，运行独立的客体 Linux 内核 |
| **系统调用与 I/O 开销** | 热路径直通；文件系统与 `/nix/store` 操作上**单核比 `proot` 快 6–17 倍，多核快 12–30 倍**（[性能实测](./benchmarks.md)）；同台骁龙 8 Elite 上路径操作比 `tawcroot` 快 **1.7–6.9 倍**、进程/构建快 **1.1–1.3 倍** | 热路径接近原生；因内核自重执行，路径与 `fork+exec` 慢于 `janux`；POSIX 信号与硬链接语义极严谨 | `proot`（`ptrace`）跨进程拦截路径与 `exec` 类系统调用，在深层 `/nix/store` 目录树上 `stat`/`open` 开销显著 | 原生 Termux 命令行具备**零**拦截开销；`proot-distro` 需承担 `proot`（`ptrace`）系统调用开销 | 客体内核内接近原生系统调用速度；但存在虚拟机启动耗时、虚拟化磁盘/网络 I/O 开销以及独立的虚拟机内存预留 |
| **图形界面与窗口管理** | 内置纯 C Wayland 合成器（`ASurfaceControl`）+ 每实例独立无根 `Xwayland`；支持真分屏多窗、外接显示器投影与实验性 Aquicast 浏览器/VR 串流 | 内置 Rust Smithay 合成器 + 内置 Bionic `Xwayland`（`TAWC-DRI`）；手机单屏弹窗遮罩与零闪烁启动极佳；无分屏并发、无外屏/投屏 | 默认侧重命令行与 SSH；图形界面需搭配外部显示服务应用（如 `Termux:X11` 或 VNC） | 命令行优先；图形界面需借助外部 `Termux:X11`（通常为单一画布 / 完整桌面环境）或 VNC | 内置终端；Linux 图形应用支持起步较晚，具体体验因 Android 版本与设备而异 |
| **GPU 硬件加速** | 开源 Mesa Turnip（高通 Adreno）与实验性 `PanVK-kbase` / 系统 Vulkan Mode 2A（Mali v6–v14）+ Zink（**Vulkan 1.4、OpenGL 4.6 / GLES 3.2**）；其余自动回退 CPU；零内置驱动 | 魔改 `libhybris` 加载手机原厂驱动（**GLES 3.2 + 原厂 Vulkan，无桌面 OpenGL**）；覆盖 Pixel 10 PowerVR 与 Mali 120 FPS；`gfxstream`/`zink` 仅 Debug 实验 | 默认 CPU 软渲染；硬件加速需自行参考社区方案手动配置 | 社区提供 Turnip/Zink/VirGL 配置方案（在 Adreno 上配合 `Termux:X11` 体验最佳） | 设备 AVF 栈支持时可启用半虚拟化 GPU（`virtio-gpu` / gfxstream），否则回退软件渲染 |
| **发行版 / Nix 与多实例** | 内置多实例 Nix：全局共享 `/nix` 存储、按实例隔离 profile 与 GC root，配套中文图形商店、精选目录与一键预设 | 原生 Arch ARM / Debian sid（`pacman`/`apt`），激进瘦身并支持 `.tawc.tar.zst` 整机导出/导入；多实例无去重 | 一流的声明式 `nix-on-droid switch`、Home Manager 集成，以及单环境内的原子代次（generation）回滚 | Termux 原生使用 `pkg`/`apt`；通过 `proot-distro` 可并存多个传统发行版（Debian、Arch、Ubuntu 等） | 虚拟机内使用标准 Debian `apt`（可在客体系统内手动安装 Nix） |
| **音频、外设与远程** | 低延迟 AAudio（播放与可选麦克风）、软键盘虚拟修饰键与自定义快捷键/改键 + 可选零网络 KeyBridge、16 路震动手柄、`zwp_tablet_v2` 压感笔、X11 中文 IME/拖放、`xdg-desktop-portal`、SAF 文件、Box64+Wine 预设、Aquicast 投屏 | 原生 Termux 多标签终端、内置加密 SSH/SFTP 穿透、`ando` CLI；音频、手柄、压感笔与 x86 转译均未实现 | 命令行 / SSH 优先 | 通过 `Termux:API`、`Termux:Boot` 深度联动 Android 系统 | 内置终端；外设透传随 Android 版本而异 |
| **内核特性与沙盒边界** | Android `untrusted_app` 沙盒；用户态支持 `bwrap`/`buildFHSEnv` 与 OverlayFS；**无 `systemd`、Docker 或内核 FUSE**；关闭浏览器嵌套沙盒（[安全说明](./security-and-limitations.md)） | Android `untrusted_app` 沙盒；不支持 `bwrap`/`mount`、`systemd`、Docker 或内核 FUSE；浏览器嵌套沙盒实质关闭 | Android 应用沙盒；不支持 `systemd`、Docker 或内核 FUSE | Android 应用沙盒；不支持 `systemd`、Docker 或内核 FUSE | 具备真正的虚拟机隔离与独立 Linux 内核——原生支持 **`systemd`、Docker/Podman、真实内核 FUSE 与完整浏览器沙盒** |
| **APK 体积与设备兼容** | 正式版 **约 1.4 MB** 免 Gradle APK；Android 10+（`arm64-v8a`），全量 16 KB 对齐；GPU 加速支持 Adreno 与实验性 Mali v6–v14 | **约 15 MB** Gradle/Rust APK（F-Droid 字节级可复现）；Android 10+（`arm64-v8a`）；ARM64 原厂 GLES 覆盖面广 | 基于 Termux 的 APK，通过 F-Droid 与 GitHub 分发；设备覆盖面广 | F-Droid 与 GitHub 分发主包及可选配套应用；Android 设备兼容性最广 | Android 15/16+ 系统级功能，要求已解锁 **pKVM**（主要限于 Pixel 8/9/10 与部分联发科机型，绝大多数骁龙不可用） |

---

## 逐项深度对比

### Oronix 对比 TAWC (`wmww/tawc`)

**TAWC** 是目前与 Oronix 最接近的同代路线：两者都用进程内 `seccomp-bpf` + `SIGSYS` 替代了 `proot`，并内置原生 Wayland 合成器与 XWayland。但双方在产品重心上分化鲜明：**Oronix** 以约 1.4 MB 极简体量交付全场景桌面工作站（共享 `/nix` 与一键预设商店、开源 Turnip/PanVK + Zink 完整 OpenGL 4.6 / Vulkan 1.4、真分屏/外接屏/VR 投屏、音频/震动手柄/压感笔、X11 中文 IME 与拖放、Box64+Wine，以及天然免疫 ColorOS 16 击杀的纯用户态 `exec`）；**TAWC** 则专注原生 Arch/Debian（`pacman`/`apt`）、借 `libhybris` 覆盖包括 Pixel 10 PowerVR 在内的全厂商原厂 GLES 驱动（代价是无桌面 GL）、精致的手机单屏弹窗遮罩与零闪烁启动、原生 Termux 多标签终端、内置加密 SSH/SFTP 穿透与 F-Droid 可复现构建。

完整 5 大日常问题拆解、可折叠底层技术对比以及**骁龙 8 Elite (`OPD2413`) 真机锁频 + Linux `x86_64` 双平台同机实测数据**（`janux` vs `tawcroot`），请直接查阅独立专项页：**[Oronix 对比 TAWC →](./comparisons/tawc.md)**。

### Oronix 对比 `nix-on-droid`

**`nix-on-droid`** 基于 Termux 应用分支，结合静态 `proot`（`ptrace`）与 Nix 引导环境构建。它最突出的优势在于**一流的类 NixOS 声明式体验**：你可以通过 `nix-on-droid switch` 管理整套系统配置，无缝接入 Home Manager 模块，在命令行原子回滚历史代次，并直接通过 F-Droid 获取更新。如果你的核心诉求是用 dotfiles 声明式维护一套 CLI / SSH / 开发 Shell 环境，`nix-on-droid` 依然是极佳选择。

**Oronix** 瞄准的是另一类需求：**在普通 Android 设备上高速运行免 Root Linux 图形与命令行应用**：

- 以进程内 `janux`（`seccomp-bpf` + `SIGSYS`）取代 `proot`，消除了跨进程 `ptrace` 往返开销，在文件系统与 `/nix/store` 操作上实现**单核 6–17 倍、多核 12–30 倍**的速度领先（详见 [性能实测](./benchmarks.md)）。
- 原生整合了按窗口隔离的 Wayland 合成器、Turnip/PanVK + Zink `dmabuf` 硬件加速、共享 `/nix` 多实例管理，以及自带一键预设的图形化软件包商店。

### Oronix 对比 Termux 与 `proot-distro`

**Termux** 维护着专为 Android Bionic 编译的原生软件仓库，直接在宿主内核上运行，**没有任何系统调用拦截开销**。对于纯命令行工具、Shell 脚本、SSH 服务以及深度 Android 自动化（`Termux:API`、`Termux:Boot`、`Termux:Widget`），原生 Termux 拥有最低的运行开销和最成熟的 Android 生态。若需要运行标准 glibc 发行版（Debian、Ubuntu、Arch、Fedora），则由 `proot-distro` 借助 `proot`（`ptrace`）挂载根文件系统，并配合外部 `Termux:X11` 在单一画布中显示 Linux 桌面。

当你主要面向**未修改的 glibc Linux 图形应用与 Nix 环境**时，**Oronix** 可以很好地补充或替代 `proot-distro` + `Termux:X11` 组合：

- 以进程内 `janux` 替代 `proot` 的 `ptrace` 性能瓶颈。
- 以内置无根 Wayland 合成器替代单一全屏 X11 画布，将每个 Linux 窗口 1:1 映射到 Android 原生多任务体系（支持分屏、浮窗、外接显示器、数位板模式及可选浏览器/VR 串流）。
- 通过全局共享 `/nix` 存储，在多个隔离实例之间自动对软件依赖去重。

### Oronix 对比 Android Linux Terminal (AVF)

**Android Linux Terminal** 基于 **Android 虚拟化框架（AVF）**，通过 `pKVM` 与 `crosvm` 运行官方 Debian 虚拟机。由于启动了真正独立的 Linux 内核，它解锁了任何 Android 用户态运行时都无法替代的能力：完整的 **`systemd`**、**Docker / Podman 容器**、**真实内核 FUSE**、强虚拟机宿主机隔离以及**未修改的浏览器沙盒**。

与之相对的代价在于硬件门槛与资源开销：

- **设备覆盖**：AVF 需要 Android 15/16+ 且硬件已解锁 `pKVM` 虚拟化监控程序，目前主要限于 Pixel 8/9/10 及少数联发科设备——**绝大多数高通骁龙手机与平板并未开放未锁定 pKVM**。
- **开销与集成度**：运行完整虚拟机需要独占预留客体内存，并伴随开机耗时与虚拟化 I/O 损耗。

**Oronix** 仅凭 **约 1.4 MB 的 APK** 即可跑在普通未 Root 的 **Android 10+ `arm64-v8a`** 设备上（包括各类骁龙手机、平板与 XR 头显），直接与宿主共享内存、应用即点即开，并支持 Turnip/PanVK + Zink 硬件加速。作为取舍，Oronix 运行在 Android `untrusted_app` 沙盒内，不提供 `systemd`、Docker 或内核 FUSE，且出于兼容需要会关闭浏览器/Electron 嵌套沙盒（详见 [安全与已知限制](./security-and-limitations.md)）。

---

## 如何选择

- **选择 Oronix**：如果你希望在普通未 Root 的 Android 10+ 手机、平板或 XR 头显上，免虚拟机流畅运行完整桌面 OpenGL 4.6 / Vulkan 1.4 图形与命令行应用，并享有共享 `/nix` 多实例、音频/手柄/压感笔、外接屏或 VR 投屏。
- **选择 [TAWC](./comparisons/tawc.md)**：如果你偏好原生 Arch/Debian（`pacman`/`apt`）、需要在 Pixel 10 PowerVR 等机型上通过原厂驱动跑通 GLES 应用、喜欢手机单屏精致弹窗与原生 Termux 多标签终端，或刚需内置加密 SSH/SFTP 穿透与 F-Droid 可复现构建。
- **选择 `nix-on-droid`**：如果你偏好以 `nix-on-droid switch`、Home Manager、原子代次回滚和 F-Droid 分发为核心的类 NixOS 声明式 CLI 与 SSH 环境。
- **选择 Termux（+ `proot-distro`）**：如果你需要零开销的原生 Android 命令行软件、深度系统自动化（`Termux:API` / `Termux:Boot`），或习惯结合 `Termux:X11` 使用传统非 Nix 发行版。
- **选择 Android Linux Terminal (AVF)**：如果你的设备具备已解锁的 pKVM（如 Pixel 8/9/10），且刚需独立 Linux 内核来运行 `systemd`、Docker/Podman、内核 FUSE 或需要完整的虚拟机沙盒隔离。
