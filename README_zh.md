<p align="center"><img src="assets/icon.svg" width="88" height="88" alt="Oronix"></p>

<div align="center">

# Oronix

在未 Root 的 Android 上运行未修改的 Linux 命令行与图形应用（Wayland 与无根 X11），无需 Termux、`proot`/`ptrace` 或虚拟机。

[English](README.md) | 简体中文 | [Releases](https://github.com/Era-Nova/oronix/releases) | [文档](#文档导航) | [演示视频 (B站)](https://www.bilibili.com/video/BV1chSxzQER3)

`Android 10+ (arm64-v8a)` · `约 1.4 MB 免 Gradle APK` · `无内置 GPU 驱动` · `GPL-3.0 / 商业授权`

</div>

<p align="center">
  <a href="https://www.bilibili.com/video/BV1chSxzQER3">
    <img src="https://oronix-cdn.honkai.today/oronix/oronix_wps_dnd_840px_10fps.gif" width="760" alt="从 Oronix 启动桌面版 WPS Office 并从 Android 相册直接拖入图片">
  </a>
  <br>
  <sub>从 Oronix 启动桌面版 WPS Office，作为独立 Android 窗口分屏，并直接从系统相册拖拽图片到文档中 · <a href="https://www.bilibili.com/video/BV1chSxzQER3"><b>▶ 观看 4 分钟完整演示视频（B站）→</b></a></sub>
</p>

---

## 核心特点

- **进程内运行时（`janux`）**：`seccomp-bpf` + `SIGSYS` 热路径直通内核，免 `proot` 与虚拟机，支持 `bwrap` 与 OverlayFS。
- **原生 Wayland 与无根 X11**：每个 Linux 应用对应独立 Android 窗口，支持外接投屏、数位板模式与实验性 Aquicast VR/浏览器串流。
- **可选 GPU 硬件加速（Adreno 与实验性 Mali）**：高通 Adreno 支持双侧 Turnip，联发科天玑 / 小米玄戒 O1（Mali v6–v14）提供实验性 `PanVK-kbase` / 系统 Vulkan Mode 2A 加速，均经零拷贝 `dmabuf` 提供 Vulkan 与 Zink OpenGL 加速——客体侧支持全局默认共享与按实例独立模式、历史版本浏览、本地 `.so`/`.zip` 离线 Nix 重打包导入及缓存未命中自动回退，不支持的 GPU 自动回退 CPU。
- **多实例 Nix、托管底座、便携备份与零编译商店**：共享 `/nix`、独立 glibc 实例（`Desktop` 与轻量 `CLI` 双档托管底座）、热更新应用兼容规则、一键便携 JSON 备份/分享与 SAF/URL 同步、`--max-jobs 0`、国内镜像，以及官方与自定义第三方一键预设（入门、CLI、开发、创作、AI、Box64+Wine）。
- **完整桌面集成**：低延迟 PulseAudio ↔ AAudio（播放与可选麦克风）、软键盘虚拟修饰键与自定义快捷键/改键、可选零网络权限 KeyBridge 与 UsbBridge（`/dev/bus/usb` OTG 透传与实时 `NETLINK_KOBJECT_UEVENT` 热插拔推送，支持 `libusb`/`fastboot`/`dfu-util`/`openocd`、可选 DualSense/Switch Pro 的 SDL HID `libusb` 直通、通知栏一键「断开 USB」熔断开关，并支持免重启热插拔的 `/mnt/usb` 可移动 USB 存储自动映射）伴生插件、震动虚拟手柄、原生文件框与系统文件互通、离线 `xterm.js` 及 Android 12+ 防杀护栏。
- **约 1.4 MB 免 Gradle APK**：纯 Java 11 与 C 构建，零 AndroidX，无内置第三方 GPU 驱动。

### 界面与实机展示

<table>
  <tr>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/01_store_zh.png" width="100%" alt="Oronix Nix 软件包商店"><br>
      <sub><b>Nix 软件包商店</b> · 13.5 万+ 软件包、精选目录与国内二进制缓存免编译直装</sub>
    </td>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/02_tablet_mode_4k.jpg" width="100%" alt="外接 4K 显示器与数位板压感模式"><br>
      <sub><b>外接 4K 屏与数位板模式</b> · USB-C 投屏 + 平板纯黑数位板压感手写（Rnote）</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/03_gpu_180fps_osu.jpg" width="100%" alt="Turnip dmabuf 硬件加速 180 FPS 运行 osu!"><br>
      <sub><b>GPU 硬件加速</b> · Turnip + 零拷贝 <code>dmabuf</code> 180 FPS 流畅运行 <code>osu!</code></sub>
    </td>
    <td width="50%" align="center">
      <img src="https://oronix-cdn.honkai.today/oronix/04_vkmark_fastfetch.png" width="100%" alt="Adreno 830 上运行 fastfetch 与 vkmark 19412 分"><br>
      <sub><b>原生 Wayland 与 Vulkan</b> · Adreno 830 实机 <code>fastfetch</code> 与 <code>vkmark</code>（19,412 分）</sub>
    </td>
  </tr>
</table>

---

## 与同类方案对比

| | **Oronix** | **TAWC** | **`nix-on-droid`** | **Termux + `proot-distro`** | **Android Linux Terminal (AVF)** |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **实现机制** | `seccomp-bpf` + `SIGSYS`（`janux`，用户态 `exec`） | `seccomp-bpf` + `SIGSYS`（`tawcroot`，内核重执行） | Termux + `proot`（`ptrace`） | 原生 Bionic + `proot` | pKVM 真实 Debian 虚拟机 |
| **系统调用 / I/O** | 热路径直通；I/O 快 `proot` 6–30× | 热路径直通；路径/`exec` 慢于 `janux` | `ptrace` 路径/执行慢 | 原生快；`proot` 慢 | 客体原生；有 VM 开销 |
| **GUI 与 GPU** | 内置 Wayland/X11；Turnip + 实验性 Mali PanVK（GL 4.6 / Vk 1.4） | 内置 Smithay/X11；`libhybris` 原厂 GLES（无桌面 GL） | 外接 `Termux:X11`/VNC | 另装 `Termux:X11` | 早期显示与 `virgl` |
| **发行版与包** | 共享 `/nix` 多实例、商店与预设 | 原生 Arch ARM / Debian（`pacman`/`apt`） | 声明式 `nix-on-droid` | `pkg`/`apt`；多发行版 | Debian 手动装 Nix |
| **生态与特色** | 音频、震动手柄、压感笔、外接屏、VR 投屏、Box64+Wine | 原生 Termux 终端、内置 SSH/SFTP 穿透、整机导出 | 命令行 / SSH 优先 | `Termux:API` / `Termux:Boot` | 真实内核（`systemd`/Docker/FUSE） |
| **设备与包体** | Android 10+ (`arm64`)；约 1.4 MB | Android 10+ (`arm64`)；约 15 MB（F-Droid） | Android 7+ (`arm64`) | Android 7+；需配套应用 | Pixel / 部分 Android 15+ |

- **选 Oronix**：约 1.4 MB 开箱即用的全功能 Linux 桌面（OpenGL 4.6 / VS Code / Blender / Wine、音频、手柄/手写笔、分屏/外接屏/VR 投屏、共享 `/nix`）。
- **选 TAWC**：偏好原生 Arch/Debian（`pacman`/`apt`）、Pixel 10 PowerVR 等原厂 GLES 覆盖、原生 Termux 多标签终端、内置 SSH 穿透与 F-Droid 可复现构建。
- **选 `nix-on-droid`**：偏好 `nix-on-droid switch` 与 Home Manager 驱动的声明式命令行。
- **选 Termux**：需要零开销原生 Bionic 命令行、脚本与 `Termux:API` 系统联动。
- **选 Android Linux Terminal (AVF)**：设备支持 pKVM 且需真实内核（`systemd`、Docker、FUSE 与完整浏览器沙盒）。

[完整对比说明 →](docs/zh-CN/comparison.md) · [Oronix vs TAWC（专项深析 + 同机实测）→](docs/zh-CN/comparisons/tawc.md)

---

## 快速上手

系统要求：**Android 10+**（`arm64-v8a`）。

1. 从 [GitHub Releases](https://github.com/Era-Nova/oronix/releases) 安装最新版 APK。
2. 通过首次启动「快速开始」或一键预设创建实例（默认 `--max-jobs 0` 仅拉取二进制缓存）。
3. *（可选，Adreno 与实验性天玑/玄戒 O1）*打开 **设置 → GPU 驱动**（位于**组件、驱动与扩展**分组下，或直接点击主页实例卡片的 GPU 状态徽标）一键配置宿主与客体 Vulkan 驱动，见 [GPU 硬件加速](docs/zh-CN/gpu-acceleration.md)；可选伴生扩展（KeyBridge、UsbBridge、Aquicast Web 客户端）与组件更新统一在 **设置 → 扩展与组件** 中管理（USB OTG 透传开关与设备授权位于 **设置 → USB 设备（UsbBridge）**）。
4. *（推荐，Android 12+）*在 **设置 → 权限与后台保活 → Android 12+ 子进程限制** 解除限制，或执行 ADB：

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

---

## 性能一览

`OPD2413`（`SM8750P`，Android 16），超大核锁频 `3.072 GHz`，共享 Nix glibc rootfs（`janux` 对比 `proot` 与 `native chroot`，3 轮中位数）：

| 测试项 | `native chroot` | **`janux`** | `proot` (seccomp) | `janux` vs `proot` | `janux` vs 原生 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `/nix/store` 命中 (depth=6) × 20k | 16.0 ms | **43.9 ms** | 734.3 ms | **16.7×** *（多核 30×）* | 2.75× |
| `access` 深路径 (depth=6) × 20k | 13.9 ms | **38.1 ms** | 449.8 ms | **11.8×** *（多核 21×）* | 2.74× |
| `git status` (500 文件) × 20 | 30.8 ms | **69.5 ms** | 399.8 ms | **5.75×** *（多核 12.6×）* | 2.26× |
| `python3` 启动导入 × 10 | 238.1 ms | **252.9 ms** | 428.8 ms | **1.70×** | **1.06×** |
| `gcc -O2` × 5 | 4,936.3 ms | **4,973.3 ms** | 5,435.3 ms | **1.09×** | **1.01×** |

- **Adreno 830（Turnip+Zink）**：`vkcube` 120 Hz，`glmark2-wayland` 1080p `terrain` 51 → 310 FPS。
- **虚拟分辨率（`800×600@fit`）**：硬件放大达 `796 FPS`，GPU 峰值降温 `27°C`。
- **已验证应用**：vscode、zed、blender、krita、wps、ghidra、musescore、rnote、kitty、foot、osu!、veloren 及 CLI。

[完整基准测试与方法 →](docs/zh-CN/benchmarks.md) · [包管理器与 `linkat` 基准测试 →](docs/zh-CN/package-manager-benchmarks.md)

---

## 文档导航

| 文档 | 内容摘要 |
| :--- | :--- |
| [快速入门](docs/zh-CN/getting-started.md) | 安装、预设、Nix 商店与镜像、存储/GC、`~/.ssh`、Android 12+ 防杀 |
| [同类方案对比](docs/zh-CN/comparison.md) | Oronix 与 [TAWC](docs/zh-CN/comparisons/tawc.md)、`nix-on-droid`、Termux + `proot-distro`、AVF |
| [GPU 硬件加速](docs/zh-CN/gpu-acceleration.md) | Adreno Turnip 与实验性 Mali PanVK + Zink、可选 Chromium/Electron `vGBM`、`oronix-gpu-smoke`、Box64+Wine+DXVK |
| [桌面、输入与串流](docs/zh-CN/desktop-and-casting.md) | Wayland/X11、输入/IME/拖放、音频/手柄/Portal、投屏、数位板、Aquicast |
| [键盘、输入法与 KeyBridge](docs/zh-CN/keyboard-and-ime.md) | 软键盘虚拟修饰键快捷路由、快捷键自定义与改键、可选零网络权限 KeyBridge 伴生插件 |
| [性能基准](docs/zh-CN/benchmarks.md) | 完整 10 项 CPU 对比、Adreno 830 GPU 实测与已验证应用 |
| [包管理器基准测试](docs/zh-CN/package-manager-benchmarks.md) | `git`、`npm`、`pnpm`、`bun`、`pip`、`uv` 与 `linkat` 对比 `tawcroot`/`proot` |
| [安全与已知限制](docs/zh-CN/security-and-limitations.md) | 安全模型、`--no-sandbox` 开关、Aquicast 注意事项与已知限制 |
| [架构与目录](docs/zh-CN/architecture.md) | 架构图、子系统、Wayland 协议与仓库目录 |
| [从源码构建](docs/zh-CN/building.md) | 免 Gradle 构建、签名、独立 Linux `janux` CLI 与测试 |

**开发者文档**：[janux/README.md](janux/README.md) · [AGENTS.md](AGENTS.md) · [app/i18n/README.md](app/i18n/README.md) · [CONTRIBUTING.md](CONTRIBUTING.md)

**配套仓库**：[`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages)（底座/驱动/预设/`usb-tools`） · [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)（KeyBridge 伴生插件） · [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)（UsbBridge 伴生插件与 `oronix-usb` / `serial` / `flash` 工具套件） · [`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages)（NUR/Attic） · [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast)（网页端）

---

## 安全与限制

> [!WARNING]
> **浏览器与 Electron `--no-sandbox` 风险**：`janux` 与客体共享进程 `seccomp` 过滤器，浏览器/Electron 沙盒默认关闭。进程仍在 Android `untrusted_app` 沙盒内（无 Root 或跨应用权限），但**恶意网页或扩展攻破渲染进程后可读取 Oronix 应用数据**（各实例、SSH/Git 凭据与剪贴板）。请勿授予「全部文件访问权限」，不可信网页请使用 Android 原生浏览器。

- **GPU 覆盖范围**：硬件加速支持高通 Adreno（Turnip）及实验性 Mali v6–v14（天玑 / 玄戒 O1，`PanVK-kbase` / 系统 Vulkan Mode 2A）；玄戒 O3（Mali-G2 v15）、PowerVR、Maleoon、Xclipse 自动回退 CPU 软渲染。
- **无内核容器能力**：不支持内核 `systemd`、Docker 与 FUSE（`/dev/fuse`）；`bwrap`/OverlayFS 无内核网络或 PID 隔离。
- **后台与串流限制**：OEM 省电策略仍可能杀后台；可选局域网串流走明文 HTTP 且不含音频。

[安全、兼容性与已知限制 →](docs/zh-CN/security-and-limitations.md)

---

## 从源码构建

```bash
make i18n          # 校验并编译多语言资源
make test          # 编译宿主 janux 并运行 C / Java 测试
make android-bins  # 编译 arm64-v8a 原生库
make apk           # 打包并签名 build/oronix.apk
```

[完整构建与独立 janux 指南 →](docs/zh-CN/building.md)（可选伴生插件请前往 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 与 [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) 独立构建）

---

## 翻译

复制 `app/i18n/en/` 为 `app/i18n/<bcp47-tag>/`，运行 `make i18n` 校验，见 [多语言指南](app/i18n/README.md)。

---

## 许可证

Oronix 采用 **GNU GPLv3（`GPL-3.0-only`）与商业双授权（Dual Licensing）**：

- **开源协议（`GPL-3.0-only`）**：你可以遵循 [GNU General Public License v3.0](LICENSE)（`GPL-3.0-only`）自由使用、修改和分发本项目；任何包含或基于 Oronix 的衍生作品在分发时均须同样以 `GPL-3.0-only` 协议公开完整对应源码。
- **商业授权**：如果你希望在闭源/专有软件、商业应用、或 OEM 设备固件/预装方案中集成或分发 Oronix，且不希望承担 `GPL-3.0-only` 的开源义务，必须先获取商业授权。商务合作与商业授权请联系作者：[GitHub (@qrzbing)](https://github.com/qrzbing) 或通过 [Era-Nova/oronix](https://github.com/Era-Nova/oronix) 联系。
- **商标保留**：**Oronix** 名称、图标及品牌标识不包含在 GPL-3.0 代码授权范围内；未经授权的修改版或第三方重打包发行版不得使用 Oronix 名称或图标冒充官方版本。
- **第三方资源与历史版本**：仓库内附带的第三方前端资源（如 `xterm.js` / `xterm.css`）继续遵循其原有开源协议（MIT）；协议变更前已发布的旧版 commit 与 Release 在对应历史版本中仍适用原 MIT 协议。

欢迎社区贡献代码与翻译，提交 Pull Request 前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。
