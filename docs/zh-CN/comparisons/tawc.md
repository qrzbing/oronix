[← 方案对比](../comparison.md) | [← README](../../../README_zh.md) | [English](../../comparisons/tawc.md) | 简体中文

# Oronix 对比 TAWC (`wmww/tawc`)

> [!NOTE]
> **核对基线（2026-12-25）**：本文基于双方公开源码实证核对——**Oronix `v0.5.6`** 对比 **TAWC `v8` 之后主线（`commit dbbb002`）**（下文运行时基准实测于 `Oronix v0.5.4`，其参与基准测试的 `janux` CPU/路径/exec/SysV 路径在 `v0.5.6` 中保持一致）。文中严格区分**正式版已落地能力（Shipping）**与**仅 Debug 实验 / 文档规划中（WIP / Plan）**的功能；两个项目都在快速迭代，具体请以最新源码与 Release 为准。

---

## 30 秒看懂核心区别

**Oronix** 和 **[TAWC](https://github.com/wmww/tawc)**（Tess's Android Wayland Compositor）是目前免 Root Android 上**最接近的同代路线**：两者都抛弃了缓慢的 `proot`（`ptrace`）与高门槛的 pKVM 虚拟机，独立选择了**「单进程 `seccomp-bpf` + `SIGSYS` 运行时 + 内置 Wayland 合成器 + 硬件加速 + XWayland + 融入 Android 多任务卡片」**。

它们的核心分叉用一句话就能概括：

- **Oronix** 追求的是**「开箱即用的轻量化全功能 Linux 桌面工作站」**：以约 **1.4 MB 免 Gradle APK** 交付共享 `/nix` 多实例生态、开源 Mesa GPU 加速（完整 OpenGL 4.6 + Vulkan 1.4）、多窗分屏/外接屏/VR 投屏、低延迟音频、震动手柄、手写笔、X11 中文输入/拖放与 Box64+Wine。
- **TAWC** 追求的是**「原汁原味的传统 Linux 发行版体验与极致的开源工程打磨」**：在约 **15 MB APK** 内整合原生 Arch ARM / Debian、借 `libhybris` 复用手机原厂 GLES 驱动（已实测跑通 Pixel 10 PowerVR）、优雅的手机单屏弹窗/启动过渡、原生 Termux 多标签终端、嵌入式 SSH/SFTP 公网穿透与 F-Droid 字节级可复现构建。

### 按你的手机和需求直接选

- **优先选 Oronix**，如果你：
  - 使用**高通骁龙（Adreno）**或**天玑/玄戒 O1（实验性 Mali v6–v14）**，需要完整 **Desktop OpenGL 4.6 / Vulkan 1.4** 来流畅运行 **VS Code / Electron、Blender、Krita、Qt/KDE、游戏或 Box64 + Wine + DXVK**；
  - 需要**音频、游戏手柄震动、压感手写笔/数位板、平板分屏多窗口、外接显示器桌面、或浏览器/VR 投屏（Aquicast）**；
  - 喜欢**一键预设、中文图形商店、自动国内镜像与按包回滚**，或多实例共享 `/nix` 省流量省空间；
  - 使用对频繁 `execve` 敏感的国产系统（如 **ColorOS 16**），或需要 X11 应用开箱中文软键盘输入与文件拖放。
- **优先选 TAWC**，如果你：
  - 更习惯**原汁原味的 Arch Linux ARM 或 Debian**（`pacman`/`apt` 标准 FHS 路径，不想碰 Nix），且希望整机一键打包迁移（`.tawc.tar.zst`）；
  - 使用 **Pixel 10（PowerVR）** 等暂无开源直通驱动的手机，想先通过手机原厂驱动跑通 **Firefox / GTK 等 GLES 硬件加速应用**；
  - 几乎只在**手机单屏**上使用、看重极简清爽的弹窗体验与原生 Termux 多标签终端，或需要**免配置内置 SSH/SFTP（含公网穿透）**远程连手机开发；
  - 看重 **F-Droid 字节级可复现构建**与极严的发行版 PGP 引导校验。

---

## 一览对比

| 维度 | **Oronix**（`v0.5.6`） | **TAWC**（`v8` / `dbbb002`） |
| :--- | :--- | :--- |
| **发行版与装软件** | Stage-0 Alpine + **共享 `/nix`** + 一键预设 + 中文商店 + 国内镜像 + 按包回滚 | 原生 **Arch ARM / Debian sid**（`pacman`/`apt`）+ 整机 Zstd 导出/导入 |
| **GPU 驱动路线** | 开源 **Mesa Turnip（Adreno）** + 实验性 **PanVK / Mode 2A（Mali v6–v14）** + Zink | 魔改 **`libhybris`** 加载手机原厂 Android 驱动（`gfxstream`/`zink` 仅 Debug，未进 Release） |
| **支持的图形 API** | **OpenGL 4.6 + Vulkan 1.4 + GLES 3.2** | **GLES 3.2 + 原厂 Vulkan（无 Desktop OpenGL）** |
| **芯片加速覆盖** | Adreno 稳定；Mali v6–v14 实验；PowerVR/Xclipse/玄戒 O3 退回 CPU | 理论覆盖全厂商 ARM64（已实测 Adreno、Mali、**Pixel 10 PowerVR**） |
| **运行时与速度** | `janux`：纯用户态 `exec` + 路径/Nix 缓存（骁龙 8 Elite 同机路径快 **1.7–6.9×**、进程/编译快 **1.1–1.3×**），支持真 `bwrap`/OverlayFS | `tawcroot`：内核重执行 `execveat`（部分国产 ROM 如 ColorOS 16 易触发杀进程）；POSIX 信号/硬链接/SysV 极严谨 |
| **多窗口与大屏** | 独立 `ASurfaceControl` 图层；**真分屏并发、外接显示器、Aquicast 多工作区 VR 投屏** | 单前景重绘（无外屏/无投屏）；**手机单屏弹窗留在父页+遮罩与零闪烁启动极佳** |
| **X11（XWayland）** | 每实例独立 Nix `xwayland-satellite`（强隔离、**支持 X11 中文 IME 与文件拖放**，无 X11 3D） | 内置魔改 Bionic `Xwayland`（**支持 X11 GLES 零拷贝**、弹窗极稳；共享 `:0`，无 X11 IME/拖放） |
| **音频 / 手柄 / 手写笔 / x86** | **全部可用**（AAudio 播放与可选麦克风、16 路震动手柄、压感笔/数位板、Box64+Wine 预设） | **当前均未实现**（音频、x86 仍在 `plans/` 规划，手柄/压感笔明确不在范围内） |
| **终端与远程连接** | 离线 `xterm.js` WebView 终端；**Aquicast 图形/VR 投屏** | **原生 Termux 多标签终端**（支持 `chsh`）；**内置 SSH/SFTP + 加密公网穿透** |
| **Android 互通** | 标准桌面 **`xdg-desktop-portal`**（点链接/文件框/暗黑模式）+ 零权限 **SAF 文件提供器** + 图文剪贴板/拖放 | **`ando` CLI 命令桥** + 可视化 `:ro` 目录绑定 + **零 Toast 延迟纯文本剪贴板** |
| **APK 体积与分发** | **~1.4 MB**，免 Gradle/无 AndroidX，全量 16 KB 对齐；GPL-3.0 / 商业双许可；中英双语 | **~15 MB**（保留符号），Gradle + Kotlin + Rust；**F-Droid 可复现构建**；成品 GPL-3.0；纯英文 |

---

## 五个最常见的实际问题拆解

### 1. 装什么系统？平时怎么装软件？

- **Oronix 走的是「省心多实例 + 防手机编译」路线**：所有实例共享一份 `/nix` 存储，新建第二个环境几乎秒开、不重复下载；默认开启 `--max-jobs 0` 防止手机端误触发漫长的源码编译，内置 10 套一键预设（入门/Niri 桌面、开发、Blender/Krita、AI、WPS、Box64+Wine 等）、图形商店、6 个国内镜像与按包回滚。缺点是少量非 Nix 打包的传统 Linux 脚本需要适应 `nix-ld` 或 `buildFHSEnv`，且目前缺少整机离线迁移包。
- **TAWC 走的是「传统标准发行版」路线**：直接装原版 Arch Linux ARM 或 Debian sid，打开终端就是熟悉的 `pacman -S` / `apt install`，标准 `/usr` 目录结构零学习成本，并对系统做了激进瘦身（剔除固件、内核模块、文档），还内置了带尾部 SHA-256 校验的 `.tawc.tar.zst` **整机导出/导入**。缺点是首次需要自己命令行配齐桌面和中文环境、多实例之间无法共享去重，且没有包级原子回滚。

### 2. 显卡加速谁更强？为什么有的桌面软件一个能跑、一个跑不了？

这是普通用户体感差异**最大**的地方——本质是**「完整桌面 OpenGL 能力」**与**「全厂商原厂芯片覆盖」**的路线取舍：

- **Oronix（开源 Mesa 驱动 + Zink）**：在客体保持纯净 Linux `glibc` 环境，用开源 **Turnip（高通 Adreno）** 或实验性 **PanVK（Mali v6–v14）** 配合 Mesa Zink 提供完整的 **OpenGL 4.6 + Vulkan 1.4 + GLES 3.2**。哪怕是原厂驱动停留在 Vulkan 1.1 的旧款骁龙手机，照样能获得现代 Vulkan 1.4。因此 **VS Code / Electron（ANGLE Vulkan）、Firefox、Blender、Krita、Qt/KDE 以及 Box64 + Wine + DXVK** 都能正常硬件加速；代价是遇到暂无开源驱动的芯片（如 Pixel 10 PowerVR、Samsung Xclipse、Mali-G2 v15）时只能自动回退 CPU 软渲染。
- **TAWC（`libhybris` 复用手机原厂驱动）**：TAWC 正式版直接在 `glibc` 进程里通过魔改 `libhybris` 调用手机自带的 Android 闭源 GLES/Vulkan 驱动。它的最大好处是**不挑 GPU 厂商**——只要手机本身有正常 Android 驱动，包括 **Pixel 10（PowerVR）** 和 **Mali-G715（120 FPS）** 都能拿到零拷贝硬件加速，甚至通过内置的 `TAWC-DRI` 补丁打通了 X11 GLES 加速。但手机原厂驱动天生**没有 Desktop OpenGL**，导致 TAWC 正式版里：
  - 依赖桌面 OpenGL 的软件（Blender、Krita、部分终端/游戏）无法硬件加速；
  - 源码 `issues/` 已确认 **Chromium GPU 进程会连续崩溃回退软渲染**、**Qt Quick 因缺少 `EGL_OPENGL_BIT` 直接报错**、旧款骁龙手机原厂驱动锁死 Vulkan 1.1；
  - `libhybris` 在 Android 14–16 上需要持续追修 Bionic TLS / linker namespace 变动。
  - *(注：TAWC 仓库里还有实验性的 `gfxstream-bridge` 与 `libhybris-zink`，但均未进入 Release APK，目前仍处于开发原型阶段。)*

### 3. 性能谁更快？为什么国产手机有时会有兼容性差异？

两个运行时都在热路径系统调用（`getpid`、`pipe`、`read`/`write` 等）上接近原生内核速度，都远远甩开了老一代 `proot`。但核心实现有一个关键差别：

- **Oronix (`janux`)** 实现了**纯进程内用户态 `exec`**（启动新 Linux 程序时不触发宿主内核 `execve`），并配有跨进程目录缓存与 `/nix/store` 不可变路径缓存。这不仅让深路径查找与进程启动更快，还带来了一个意外的现实红利——在 **ColorOS 16** 等会监控 `/data` 目录 `execve` 的国产定制 ROM 上（TAWC 已有明确 issue `#36` 被 `oplus_secure_guard` 击杀），**`janux` 天然免疫**。
- **TAWC (`tawcroot`)** 每次 `exec` 会让宿主内核重新执行一次自身（`execveat("/proc/self/exe")`），好处是把多线程终止、内存回收和 `vfork` 语义交给了内核，更简洁稳健，但在频繁起进程与深目录扫描上明显慢于 `janux`（TAWC 已在 `plans/tawcroot-userspace-exec.md` 规划改向纯用户态 `exec`，目前尚未开工）。

#### 同机公平实测对比（Android `arm64-v8a` 真机 · 锁频单大核）

为避免跨平台数据不可直比，我们在与 [性能基准](../benchmarks.md) **同一台骁龙 8 Elite 真机（OPD2413）**上，用同一份 Android NDK r30 编译出无消毒器 `-O2` 发布态 `libjanux.so`（229 KB）与 `libtawcroot.so`（177 KB），在同一份 Nix glibc rootfs 上将超大核（`CPU 7`）严格锁频在 **`3.072 GHz`**（`taskset 80`，全部 30 轮次前后校验 **0 次频率漂移**），交错跑完 5 轮中位数对拍——**同时包含 TAWC 自家未修改的 `tawcroot-perf` 与真实 Nix 开发负载**：

> **环境**：**OPD2413**（`SM8750P` 骁龙 8 Elite · Android 16 · Linux `6.6.118` · `aarch64` · SELinux Enforcing）· `policy6` 锁定 `3.072 GHz`（`taskset 80`）· `Oronix v0.5.4` vs `TAWC dbbb002` · 共享 Nix rootfs（`glibc 2.44`、`gcc 16.2.0`、`git 2.56.1`、`python 3.14.10`、`coreutils 9.12`；三者共用同一含 `/nix` 的 rootfs 目录树以确保路径解析口径完全一致）。

| 测试项（来源） | `native chroot` | **`janux` (Oronix)** | **`tawcroot` (TAWC)** | `janux` 相对 `tawcroot` |
| :--- | ---: | ---: | ---: | ---: |
| `getpid` 热路径 (`tawcroot-perf`) | 98.1 ns | **112.2 ns** | **110.8 ns** | **0.99×**（打平） |
| `pipe` r/w × 100k | 47.7 ms | **50.3 ms** | **49.1 ms** | **0.98×**（打平） |
| `readdir_entries` (`tawcroot-perf`) | 238.8 ns | **266.4 ns** | 273.5 ns | **1.03×**（打平） |
| `stat` 浅路径 (`tawcroot-perf`) | 694.3 ns | **1,873.4 ns** | 4,904.0 ns | **2.62× 更快** |
| `open_read_close` (`tawcroot-perf`) | 2,022.8 ns | **3,319.3 ns** | 6,289.0 ns | **1.89× 更快** |
| `create_write_unlink` (`tawcroot-perf`) | 19.62 µs | **21.67 µs** | 27.68 µs | **1.28× 更快** |
| `fork_exec_wait` (`tawcroot-perf`) | 287.2 µs | **509.5 µs** | 646.2 µs | **1.27× 更快** |
| `access` 浅路径 × 20k | 9.2 ms | **32.6 ms** | 57.2 ms | **1.75× 更快** |
| `access` 深路径 (depth=6) × 20k | 14.8 ms | **38.8 ms** | 120.3 ms | **3.10× 更快** |
| `/nix/store` 命中 (depth=6) × 20k | 16.7 ms | **45.0 ms** | 147.9 ms | **3.29× 更快** |
| `/nix/store` 负查找 `ENOENT` × 20k | 15.3 ms | **20.9 ms** | 143.0 ms | **6.86× 更快** |
| `true` 启动 × 200 (`coreutils 9.12`) | 105.7 ms | **168.8 ms** | 193.8 ms | **1.15× 更快** |
| `git status`（500 文件）× 20 | 31.2 ms | **71.5 ms** | 93.6 ms | **1.31× 更快** |
| `python3` 启动导入 × 10 | 171.0 ms | **182.7 ms** | 195.0 ms | **1.07× 更快** |
| `gcc -O2` 编译 × 5 (`gcc 16.2.0`) | 470.6 ms | **522.0 ms** | 583.5 ms | **1.12× 更快** |
| SysV `shm` 周期 × 500 *(Android 内核无 SysV)* | N/A (`ENOSYS`) | **16.0 ms** | 35.5 ms | **2.22× 更快** |
| SysV `sem` 增减对 × 5000 *(Android 内核无 SysV)* | N/A (`ENOSYS`) | **40.4 ms** | 162.4 ms | **4.02× 更快** |

**数据解读**：
- 两套方案在未拦截的热路径系统调用（`getpid`、`pipe`、`readdir`）上几乎打平（仅 1.03–1.14× 原生），均远胜传统 `proot`；
- 在文件系统路径解析与深树查找上，`janux` 领先 **1.7×–3.3×**，不可变 `/nix/store` 负查找快达 **6.86×**（仅 1.36× 原生）；真实 `fork+exec`、`git status`、`gcc -O2` 与 `python3` 启动上 `janux` 稳定快 **1.07×–1.31×**；
- 在 Android 内核默认裁剪掉的 SysV IPC 仿真上，`janux` 进程内共享映射比 `tawcroot` 的 `ipc_broker` 进程快 **2.2×–4.0×**——但 `tawcroot` 以这部分跨进程通信开销换来了完整的 SysV `msg*` 队列、纯内存 `/dev/shm` 与断连瞬时精确 `SEM_UNDO` 清理；
- 另据 Linux `x86_64` 主机补充微基准（见文末折叠表），`tawcroot` 在 `posix_spawn`（利用 Handoff 保留 `CLONE_VFORK`）与 `janux` 基本打平（`1.03×`），并在可写目录未命中（`nix_store_miss`）及宿主未拦 `mprotect(PROT_EXEC)` 场景下更快。

### 4. 日常当手机桌面或开发机用，谁更顺手？

两者的日常体验几乎完全**互补**：

- **Oronix 强在「完整桌面闭环与多屏扩展」**：
  - **真多窗口与大屏**：基于 `ASurfaceControl` 硬件图层，平板分屏/小窗多窗口可同时活跃渲染，支持逐窗口自定义分辨率与 DPI、独立**外接显示器投影**（手机秒变触控板/数位板）以及 **Aquicast v1.3**（将手机里的 Linux 桌面以多工作区低延迟投屏到 PC/iPad/VR 头显浏览器）；
  - **外设与媒体全齐**：自带低延迟 AAudio 播放与可选麦克风采集、软键盘虚拟修饰键快捷路由、自定义快捷键与实体改键（以及按需安装的独立零网络权限 KeyBridge 伴生插件用于抢回平板系统抢键）、16 路带双马达震动的虚拟游戏手柄、压感倾角手写笔（`zwp_tablet_v2`）、屏幕相对触控板、Pointer Lock 相对鼠标、双向图片剪贴板与文件拖放，以及开箱支持中文输入的 **X11 IME 桥**；
  - **桌面集成与中文支持**：支持 `xdg-desktop-portal`（Linux 应用点链接直接拉起手机浏览器、随系统切暗黑模式）、零权限 SAF 文件提供器、中英双语界面、应用内 Android 12+ 防杀分诊与脱敏一键报障。
- **TAWC 强在「手机单屏手感、终端与远程开发」**：
  - **手机单屏弹窗与启动体验极佳**：所有子对话框（如“打开文件”“设置”）与 X11 菜单都直接居中叠画在父窗口内并压一层半透明遮罩，不会像多 Task 弹窗那样触发切屏动画或弄脏最近任务栏；点击桌面图标瞬间即进入带应用图标的 `LaunchSplash` 占位页，首帧无缝切入、失败直接原地展示日志；
  - **内置终端与远程 SSH 体验极佳**：内嵌原生 Termux 多标签终端（Canvas 绘制、双行滑动扩展键、尊重 `chsh`），并自带零配置嵌入式 **SSH/SFTP 服务**（支持局域网排除蜂窝网、一次性三词口令/GitHub 公钥，以及端到端加密的公网中继），用电脑 `ssh` 或 VS Code Remote-SSH 直连手机非常顺滑；
  - **极简省电启停**：合成器支持按需 7 ms 冷启动、所有 GUI 关闭 1 秒后自动停机释放上下文；纯文本剪贴板采用延迟拉取，切回应用不会频繁弹出 Android 12+ 粘贴提示 Toast。

### 5. 安装包体积、分发与安全取舍

- **Oronix**：无 Gradle、无 AndroidX，纯 Java 11 + C，Release APK 仅 **~1.4 MB**，8 个 `.so` 全量 **16 KB 页对齐**（已适配 Android 15+ 16 KB 设备），不内置任何第三方 GPU 驱动或 Xwayland（另提供可选约 `50 KB` 零权限 KeyBridge 伴生插件）；采用 **GPL-3.0-only + 商业双许可**。
- **TAWC**：Gradle + Kotlin + Material3 + Rust，内置未剥离符号的 `libhybris` 与自编译 Bionic `Xwayland`，Release APK 约 **15 MB**（当前尚未完成全量 16 KB 页对齐）；已推进 **F-Droid 字节级可复现构建**，发行版引导采用极其严格的内置公钥 PGP/Minisign Fail-Closed 校验，成品 APK 受 `termux-extrakeys` 影响为 **GPL-3.0-only**。
- **共同的安全边界**：两者都运行在 Android `untrusted_app` 沙盒内（非真 VM 隔离），出于 `seccomp` 兼容原因，浏览器/Electron 嵌套沙盒均实质关闭（详见 [安全与已知限制](../security-and-limitations.md)）。

---

## 技术深水区（面向开发者，按需展开）

<details>
<summary><b>展开查看：运行时底层架构对比（<code>janux</code> vs <code>tawcroot</code>）</b></summary>

| 技术机制 | `janux` (Oronix) | `tawcroot` (TAWC) |
| :--- | :--- | :--- |
| **二进制形态** | Unity Build `-static-pie`（0 重定位，保留 ASLR） | 多 TU 非 PIE `ET_EXEC`（固定基址以支持重执行后的 2-IP BPF 白名单） |
| **`execve` 实现** | 纯进程内用户态 ELF 映射，兼容 16 KiB 段偏移错位 + Wine `execmod` 原子 `mremap` + Box64 binfmt | 内核 `execveat("/proc/self/exe")` + memfd 状态传递；16 KiB 错位返 `-EINVAL`，无 Wine `execmod` 与 Box64 |
| **阻塞系统调用与信号** | 多数阻塞调用在 `SIGSYS` handler 内同步执行 | **PC Rewind + 256 槽位无锁 Handoff Trampoline + 静态阻塞审计**，阻塞期间完全不丢 `SIGINT`/`SIGTERM` |
| **容器与嵌套安全** | **4,244 LOC 动态 Mount NS + 用户态 OverlayFS**（可运行真实 `bwrap` / `buildFHSEnv`）+ **真·用户态嵌套 `seccomp` cBPF VM** | 拒绝 `mount`/`unshare`（`-EPERM`）；guest `seccomp()` 校验后假成功 |
| **路径与硬链接** | 零常驻隐藏 FD；3 级缓存 + `/nix/store` 缓存；`..` 词法折叠；硬链接被 SELinux 拒绝时退化为整文件拷贝 | 96 槽位高位保留 dirfd；严格 `fs/namei.c` 语义（36,000 次 `openat2` Fuzz 零偏差）；原生 `:ro` 绑定；**崩溃可恢复日志化硬链接存储 `linkstore`** + 虚拟 `CAP_DAC_OVERRIDE` (`rescue.c`) |
| **IPC / `/dev/shm` / `/proc`** | 无守护进程（共享内存映射仿真 SysV `shm`/`sem`，无 `msg`）；独有跨进程真实 `/proc/net/tcp[6]` 与虚拟手柄 `jx_vinput`；支持 `--no-fake-root`/`--user` | 按需单线程 `ipc_broker` 完整支持 **SysV `msg`/`sem`/`shm` + 纯内存 `/dev/shm` + `/proc/sysvipc/*`**（断连即 `SEM_UNDO`）；重写 `/proc/self/maps`；`AF_UNIX` 零 `recvmsg`-trap `rtnetlink`；所有文件硬编码属主为 `0`（影响 PostgreSQL 等） |
| **Firefox ≥155 SELinux 兼容** | 作用域 `F_DUPFD` + 内核 `F_SEAL_FUTURE_WRITE`（零拷贝纯内存，`<5.1` 自动降级） | 未映射 memfd 迁移至 `O_TMPFILE` + mode 位模拟 Seal（真 `O_RDONLY` 但有落盘拷贝） |

</details>

<details>
<summary><b>展开查看：Wayland 合成器、XWayland 与图形渲染管线对比</b></summary>

| 技术机制 | Oronix (`libwlbridge.so` + `wlgpu_*`) | TAWC (`libcompositor.so` Rust Smithay) |
| :--- | :--- | :--- |
| **核心栈与线程模型** | ~13.4K LOC 纯 C11 零外部 Wayland/XKB 依赖；单 `poll()` 线程 + 严格无阻塞 `g_lock` 解耦 | ~13.9K LOC Rust + Forked Smithay 0.7 + `libxkbcommon` + `resvg`；`calloop` 单线程 Actor + 常驻 `activation` / `tawc-vsync` / 并行 `gl-init` |
| **上屏与合成路径** | `zwp_linux_dmabuf_v1` → Host Vulkan 1 次异步 Blit → 4-slot Linear AHB → **独立 `ASurfaceControl` 直交 HWC（0 Host GLES 合成）** | `android_wlegl` 客户端直分配原厂压缩 AHB（0 Blit）→ `AHardwareBuffer_createFromHandle` → **Smithay `GlesRenderer` 全屏 GLES2 合成** → `SurfaceView` |
| **特色协议覆盖** | 独有 `linux-dmabuf`、`relative-pointer`、`pointer-constraints`、`pointer-gestures`、`tablet-v2`、`primary-selection`、`xdg-dialog`、Host→Guest DnD *（双方均支持 `wp_presentation` v1）* | 独有 `xdg_wm_base` v6 `Suspended`、`wp_cursor_shape_v1`、`kde-server-decoration`、`xdg-output`、`android_wlegl`、`xwayland_shell_v1` *（双方均支持 `wp_presentation` v1）* |
| **XWayland 与剪贴板/IME** | 每实例独立 Nix `xwayland-satellite -glamor none` + 宿主机 `X11ImeBridge`/`X11DndBridge`；Wayland IME 批处理 `done()` + `set_cursor_rectangle`；双向图文剪贴板 | 内置 Bionic `Xwayland 24.1.11` + 11 补丁（`TAWC-DRI v0.3` X11 GLES 零拷贝）共享 `:0 -ac`；Wayland IME 具备 `setComposingRegion`/`wireCursor`/Qt 回声防护；纯文本延迟拉取 + `tty_nr` `data-control` 门控 |

</details>

<details>
<summary><b>展开查看：补充基准 —— Linux <code>x86_64</code> 主机同机对拍（<code>bench.c</code> 15 项 + <code>tawcroot-perf</code>）与复现说明</b></summary>

在 Android ARM64 真机之外，我们同样在 **AMD Ryzen 9 7940HX · Linux `6.18.67` (`x86_64`) · `gcc 16.2.0`** 下单核绑定（`taskset -c 0`）运行了无 UBSan/ASan 同机交叉验证（7 轮交错中位数，`Native` 经 `unshare -rm chroot` 在同一 rootfs 上运行；与 Android ARM64 结论高度一致，且可额外观察 `posix_spawn`、`nix_store_miss` 与未拦截 `mprotect` 的边界行为）：

| `janux/test/bench.c` 项目 (`x86_64` 宿主机) | Native (ns/op) | **`janux` (ns/op)** | **`tawcroot` (ns/op)** | `tawcroot / janux` |
| :--- | ---: | ---: | ---: | ---: |
| `getpid` | 97.1 | **116.0** | **114.7** | 0.99× |
| `pipe_rw` | 378.0 | **414.0** | **418.1** | 1.01× |
| `stat` (`/etc/os-release`) | 560.7 | **2,597.5** | 4,966.4 | **1.91×** |
| `access` (`/etc/os-release`) | 449.9 | **2,612.9** | 4,000.7 | **1.53×** |
| `open_close` | 1,361.8 | **3,445.8** | 5,704.5 | **1.66×** |
| `stat_deep` (depth=6) | 729.9 | **2,794.7** | 7,978.0 | **2.85×** |
| `access_deep` (depth=6) | 628.8 | **2,802.6** | 7,008.2 | **2.50×** |
| `open_deep` (depth=6) | 1,532.2 | **3,648.9** | 8,862.4 | **2.43×** |
| `nix_store_hit` (只读不可变) | 587.4 | **2,868.1** | 6,349.3 | **2.21×** |
| `nix_store_enoent_hit` (负查找) | 494.5 | **1,482.2** | 6,201.7 | **4.18×** |
| `nix_store_miss` (可写目录) | 439.1 | 6,286.5 | **4,956.9** | 0.79× |
| `posix_spawn_true` (glibc 动态) | 251,557.0 | **638,280.7** | 656,688.4 | **1.03×** |
| `sysv_shm_cycle` | 9,669.5 | **52,059.3** | 58,804.6 | **1.13×** |
| `sysv_sem_op_pair` | 438.1 | **10,515.2** | 24,738.1 | **2.35×** |
| `execmod_fallback` (宿主未拦 `mprotect`) | 663.7 | 2,293.9 | **736.4** | 0.32× |

- **Android ARM64 编译参数**：双方均用 Android NDK r30 `aarch64-linux-android29-clang` `-O2` 编译并 `llvm-strip`——`libjanux.so` 采用 `Makefile` 发布标志（`-DJANUX_ENABLE_TEST_HOOKS=0 -static-pie -Wl,-z,max-page-size=16384`，229 KB）；`libtawcroot.so` 采用官方 `make -C tawcroot ABI=aarch64 tawcroot`（177 KB）。
- **Linux `x86_64` 编译参数**：`janux` `-O2 -DJANUX_ENABLE_TEST_HOOKS=0 -static-pie`（225 KB）；`tawcroot` `make -C tawcroot ABI=host UBSAN= tawcroot`（226 KB）。

</details>

---

## TAWC 值得称赞的亮点

同为非 Root Android Linux 桌面生态的探索者，TAWC 在不少工程细节上做得非常出色、值得学习：

- **极其严谨的底层验证与内核语义**：`tawcroot` 的无阻塞 Handoff Trampoline、36,000 次内核 `openat2(RESOLVE_IN_ROOT)` 路径 Fuzz 对拍、逐 syscall `SIGKILL` 崩溃恢复矩阵与 29 模块真机/AVD 自动化 E2E 集成测试堪称标杆；
- **细腻的手机单屏交互**：模态子窗口同 Activity 内联居中+遮罩、`LaunchSplash` 零闪烁接管、零 Toast 延迟剪贴板与按焦点终端 `tty_nr` 放行 `data-control`；
- **非开源驱动 GPU 的务实突破**：在 Pixel 10 PowerVR 等无开源直通驱动的设备上率先跑通原厂 GLES，也为社区验证了 `untrusted_app` 下 Virtio-GPU/AHB 桥接的可行边界；
- **极客友好与开源分发典范**：原生 Termux 多标签终端、内置加密 SSH/SFTP 穿透、整机 Zstd 导出/导入、Fail-Closed 引导签名校验以及 F-Droid 字节级可复现构建。

更多同类方案横向对比，请参阅 [方案对比总览](../comparison.md)。
