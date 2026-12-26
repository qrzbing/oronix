[← README](../../README_zh.md) | [English](../getting-started.md) | 简体中文

# Oronix 快速上手

Oronix 让你无需 Termux、`proot` 或虚拟机，就能在未 Root 的 Android 设备上直接运行未修改的 Linux 命令行与图形应用（原生 Wayland 与无根 X11）——核心由进程内 Linux 运行时（`janux`）与多实例共享的 Nix 环境驱动。

---

## 系统要求与下载

- **支持设备**：Android 10 及以上（`minSdk=29`，`targetSdk=35`），原生 **`arm64-v8a`** 架构（软件与硬件加速 Linux 窗口均基于 Android `ASurfaceControl` 呈现；暂不支持 `x86_64` 设备及基于 ARM 转译层的 `x86_64` 模拟器）。
- **获取安装包**：预构建 APK 发布于 [GitHub Releases](https://github.com/Era-Nova/oronix/releases)，包含正式版本（`vX.Y.Z`）与 RC 预发布版本（`vX.Y.Z-rcN`）：
  - **`oronix-v*.apk`（正式版，约 1.4 MB）**：精简、已剥离调试符号的正式版，适合日常使用。安装包内不附带任何第三方 GPU 驱动，且主包零无障碍权限。
  - **`oronix-v*-debug.apk`**：同签名版本，保留未剥离的原生调试符号，便于排查崩溃与提交问题反馈（可直接覆盖安装在正式版之上，不丢失数据）。
  - **`oronix-keybridge-v*.apk` *（可选，Release 约 42 KB）* 及 `-debug.apk`**：由独立仓库 [`Era-Nova/oronix-keyboard` Releases](https://github.com/Era-Nova/oronix-keyboard/releases) 单独发布（也可在 **设置 → 扩展与组件** 一键下载安装）、与主包同密钥签名的零权限（无 `INTERNET`）无障碍伴生插件，用于在平板外接实体键盘时抢回被系统拦截的 `Super/Win`、`Alt+Tab`、`Alt+F4` 等快捷键——详见 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)。
- **应用语言**：Oronix 内置**英文**与**简体中文**。随时可在 **设置 → 应用语言** 中切换（`English`、`简体中文` 或 `跟随系统`）——此设置仅更改 Android 应用界面，不会影响 Linux 容器内的语言环境（`LANG`）。欢迎社区贡献更多语言翻译，详见 [app/i18n/README.md](../../app/i18n/README.md)。

---

## 首次启动快速引导与官方预设

首次打开 Oronix 时，主界面会呈现「**快速开始**」**4 张场景卡片**，一键即可拉起开箱即用的 Linux 工作环境；你也可以打开**官方预设**目录挑选精选组合，或从**极简默认**空白实例开始自由定制。

安装软件包后，Oronix 会自动扫描 `.desktop` 桌面条目并在实例内生成可启动的应用卡片；你还可以将任意 Linux 应用固定到 Android 桌面作为快捷方式（若桌面拦截了快捷方式创建，可在 **设置 → 权限与后台保活 → 快捷方式权限设置** 中开启权限）。主页实例卡片与实例详情页顶部还提供可点击的 GPU 状态徽标（如 `wl_shm · 缺 Host`、`wl_shm · 缺 Guest`），点按即可直达宿主或客体 GPU 驱动配置；全局**设置**页顶部内置常驻「**搜索设置项**」栏，支持跨全部 7 个分组及深层子设置的中英文实时检索。

### 官方一键预设

官方预设由 [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages) 维护。Oronix 内置离线目录种子并附带**体量分级提示**（`轻量`、`中等`、`大型`），后台通过 HTTP `ETag` 自动刷新目录，并优先直通二进制缓存完成安装。你可以基于预设新建实例，也可以将其增量应用到已有实例而绝不卸载现有软件；依赖软件包的应用快捷方式与覆盖项会在软件安装成功后才写入，即使预检失败或取消安装也不会残留无法启动的损坏入口。

| 预设 | 体量 | 包含内容 |
| :--- | :--- | :--- |
| **桌面入门套件（`preset-starter`）** | 轻量 | 全开源入门套件：Niri 桌面（`oronix-wm-niri`）、Kitty GPU 终端、PDF Arranger、GNOME 文本编辑器、`zenity` 原生 Linux 文件对话框、`htop`/`fastfetch`、Oronix 系统体检，以及一键 `vkcube` Vulkan 测试入口（默认开启 Zink）。 |
| **Niri 卷轴桌面工作台（`preset-niri`）** | 轻量 | 轻量横向卷轴 Linux 桌面工作台：Niri 桌面（`oronix-wm-niri`）、Foot 原生 Wayland 终端、`zenity` 文件对话框与 `wl-clipboard`（默认开启 Zink）。 |
| **KDE 文件管理完整套件**（KDE 桌面） | 中等 | Dolphin 文件管理器、`kdialog` 原生 Linux 文件对话框、默认 MIME 应用关联、缩略图/KIO 扩展插件与 Breeze 图标。 |
| **GPU 性能基准演示** | 轻量 | `vkmark`、`glmark2`、`mesa-demos`、`vulkan-tools` 与 Oronix 系统体检（默认开启 Zink），附带 Vulkan/EGL 信息检测与 1080p 基准测试一键启动入口。 |
| **Blender + Krita 创意套件** | 大型 | Blender、Krita 与 Breeze 图标（默认开启 Zink），并为手写笔与触控工作流预设横屏与手动唤起软键盘。 |
| **VSCodium + Zed 开发工作站** | 大型 | VSCodium、Zed 编辑器、Git、`ripgrep`、`fd`、`foot` 终端与 `zenity` 原生文件对话框，预设非特权用户 `dev`、Zink 加速与浏览器/Electron 沙盒兼容。 |
| **本地 Vulkan AI（`llama-cpp-vulkan`）** | 中等 | `llama.cpp`（Vulkan 后端）、`vulkan-tools` 与 `curl`（默认开启 Zink），附带一键 Vulkan AI 设备检测与 Llama.cpp WebUI 启动入口。 |
| **WPS Office 办公套件**（WPS Office 365） | 大型 | WPS Office 365（来自内置 `qrzbing/nur-packages`，需确认启用非自由软件 `unfree`）与度量兼容 Office 字体（Carlito、Caladea、Liberation、DejaVu），预设非特权用户 `office` 与沙盒兼容。 |
| **Windows 应用 (Box64 + Wine · 实验性)** | 大型 | 仅限 ARM64 的预设，包含 Box64、x86_64 Wine WoW64（Wayland 驱动）、DXVK、非特权用户 `wine`、Zink/Turnip 加速及 `.exe` / `winecfg` / 资源管理器 / DXVK 辅助工具。需配合高通 Adreno GPU 与 Turnip/Zink 使用（详见 [GPU 硬件加速](./gpu-acceleration.md#实验性-arm64-windows-应用box64--wine--dxvk)）。 |
| **CLI 工作区（`preset-cli`）** | 轻量 | 基于 **`CLI` 托管底座**（无 Xwayland / 字体 / Mesa 图形开销）的轻量终端环境，包含 Git、`ripgrep`、`fd`、`jq`、`curl`、`htop`、`tmux` 与 `neovim`。 |
| **极简默认** | 轻量 | 纯净的 Nix 运行底座（`Desktop` 或 `CLI`），不含额外软件——按需从软件包商店或终端自行安装。 |

> [!TIP]
> **自定义第三方预设源**：可在 **设置 → 软件源与模板源**（亦可直接从**预设与模板**顶栏按钮进入）中统一管理 Nix Flake 软件源以及最多 16 个 HTTPS / `github:owner/repo` 社区 `templates/index.json` 预设源。第三方预设与官方预设严格隔离：不会进入首页快速开始、无条件禁用本机编译（`--max-jobs 0`）、自动拦截高危环境变量，且每次应用前都会弹出**审查第三方预设**对话框（自定义启动入口与环境变量/参数默认不勾选）。

---

## Android 12+ 幽灵进程限制与后台保活

从 **Android 12** 起，系统全局强制限制后台子进程总数不得超过 32 个（`max_phantom_processes=32`）。Oronix 内派生的 Linux 进程也会计入该限额，因此在并发编译、运行多进程应用（浏览器、IDE、编译器）或多开实例时，会话可能会被系统直接以 `SIGKILL`（`rc=137`）终止。

### 内置后台防杀面板与异常诊断

打开 **设置 → 权限与后台保活 → Android 12+ 子进程限制**（Android 10–11 上显示为**后台防杀与进程限制**；可通过 **设置 → 连接状态** 查看运行中任务，或直接通过设置顶部的「**搜索设置项**」快速跳转），即可使用内置的保活与排查工具：

- **幽灵进程监控状态**：按 AOSP 优先级（`Settings.Global` ADB 覆盖 → Android 14+ 开发者选项 `persist.sys.fflag.override.settings_enable_monitor_phantom_procs` → 默认生效）实时检测 Android 的 32 进程限制当前是否处于生效状态。
- **实时与峰值子进程计数**：实时追踪当前运行及近期峰值的 Linux 子进程数量（限制生效时对照 32 上限并按阈值变色；限制已关闭或 Android 10–11 上仅显示中性纯计数）。
- **`rc=137` 根因智能诊断**：当会话因退出码 `137` 异常中止时，Oronix 会自动过滤 WebView 隔离进程退出记录，判断原因属于 32 进程幽灵限制、内存不足（`lmkd` OOM）还是厂商后台省电查杀（含荣耀 MagicOS / 华为 EMUI `iAware` 识别），并给出针对性保活指引与匹配当前系统 API 版本、可一键复制的 **ADB 修复命令**。
- **一键电池优化白名单**：通过 **设置 → 权限与后台保活 → 电池优化白名单**（或防杀面板内入口）直达系统设置，将 Oronix 的电池优化策略设为**无限制**。
- **保持 CPU 唤醒（`PARTIAL_WAKE_LOCK`）**：可选开关（默认关闭），息屏后持续保持 CPU 活跃，适合长时间 AI 推理或编译任务。
- **设备健康状态**：实时显示**可用内存**与 **Android 10+ 温控状态**，便于提前发现内存压力或过热降频。

### 推荐修复步骤

1. **关闭幽灵进程限制（Android 12L / 13+ 本机操作）**：
   - 解锁**开发者选项**（在系统「设置 → 关于手机」中连续点击*版本号* 7 次），然后开启**停用子进程限制**。
2. **通过 ADB 关闭幽灵进程限制（适用于所有 Android 12+ 设备，包括 Android 12 / API 31）**：
   ```bash
   adb shell "settings put global settings_enable_monitor_phantom_procs false"
   ```
3. **将 Oronix 排除出 Doze 与电池优化**：
   - 点击 **设置 → 权限与后台保活 → 电池优化白名单**（或 **Android 12+ 子进程限制** 中的电池白名单入口），或通过 ADB 执行：
     ```bash
     adb shell dumpsys deviceidle whitelist +today.honkai.oronix
     ```
   - 在后台查杀较激进的国产 ROM（HyperOS/MIUI、ColorOS、OriginOS）上，长时后台运行时建议一并开启后台自启动，并将耗电管理设为*无限制* / *完全允许后台行为*。

---

## 实例管理、Nix 软件包商店与镜像源

### 共享 `/nix` 存储与客体环境

- **共享存储，实例隔离**：所有 Nix 实例共享宿主机上的同一份 `/nix` 存储，公共依赖只需下载一次；同时每个实例各自维护独立的 `profile`（`/nix/var/nix/profiles/oronix/<id>/profile`）与 GC root（`/nix/var/nix/gcroots/oronix/<id>/`）。删除或重置某个实例不会破坏其他实例。
- **托管式 glibc 运行底座（`Desktop` 与 `CLI`）**：新实例由精简的 Alpine 3.21.3 + Nix 2.23.3 Stage-0 环境引导，直接从 `Era-Nova/oronix-packages` 拉取托管底座——可选 **`Desktop`**（完整 Wayland/X11 图形运行时、字体、`alsa-pulse`、`nix-ld`）或轻量 **`CLI`**（纯终端 glibc 底座，免去图形/Mesa/字体体积）。默认客体语言环境为 `en_US.UTF-8`（可在 **设置 → 语言环境 (LANG)** 调整；引导阶段自动回退 `C.UTF-8`），自动同步 Android 宿主时区，并默认启用 `GSETTINGS_BACKEND=keyfile`（无需 `dconf-service` 即可持久化 GTK 设置）、`GTK_A11Y=none` 与首次幂等初始化 `~/.config/user-dirs.dirs`。客体系统标识（`/etc/os-release`）、`/usr/bin/ldd` 与 `/bin/sh` 均对齐至 Nix glibc 运行时，确保 VS Code、Zed、`rustup`、`uv` 与 `detect-libc` 等工具正确识别为 glibc 而非 Alpine/musl。
- **运行用户**：默认以伪 root（`fake-root`，`/root`）运行，也可按实例创建非特权普通用户（`/home/<用户名>`，推荐用于桌面应用与开发工具）。
- **AppImage 支持**：默认导出 `APPIMAGE_EXTRACT_AND_RUN=1`，无需内核 FUSE 即可直接运行 Type-2 AppImage（可在 Shell、实例环境变量或单应用环境变量中覆盖）。

### 实例自定义、零重建脚本与热更新应用兼容规则

定制实例与应用运行行为无需手写 Nix 配置：

- **实例环境变量**：点击实例详情页右上角 `⚙` 打开统一的分类即时保存页 **实例设置（`⚙`）→ 实例环境变量**，按行填写 `KEY=VALUE` 或使用 `!KEY` / `unset KEY` 取消继承默认变量（自动同步至 `/etc/oronix/instance-env.sh`，同时对终端与图形应用生效）。
- **单应用覆写与热更新兼容规则**：在任意应用的 **编辑显示与启动设置** 中可自定义窗口模式、缩放、启动参数与单应用环境变量（同样支持 `!KEY` / `unset KEY`）。Firefox、Electron/Chromium、VS Code、Zed、X11 与 Wine 等默认兼容性配方已外置至 `compat/app-recipes.json`（APK 内置离线副本，并从 `Era-Nova/oronix-packages` 经 `ETag` 自动热更新）。
- **零重建用户脚本（`~/.config/oronix/profile.sh`）**：打开 **实例设置（`⚙`）→ 编辑配置文件**，首项即可编辑 `~/.config/oronix/profile.sh`，用于编写常用别名、`PATH` 调整或自定义导出——每次新开终端或启动应用时即时生效，无需重建 Nix 环境。
- **随时更新托管底座与默认配置**：在 **实例设置（`⚙`）→ 更新底座与默认配置** 可通过已配置 GitHub 镜像一键拉取最新 `oronix-packages` 底座与默认配置，不会清空实例也不会覆盖你的设置；你也可以随时在 **实例设置（`⚙`）** 中切换 **`CLI`** 与 **`Desktop`** 底座档位。

### 一键备份、分享与同步（便携 JSON）

Oronix 使用统一、轻量且可读的便携 JSON 格式（`schemaVersion: 1`）完成换机迁移、配置分享与多端同步：

- **整机换机备份（设置 → 备份、恢复与同步 → 导出完整配置备份）**：导出显示、输入、音频、快捷键、网络/镜像、自定义 Nix 与模板源、GPU 偏好，以及全部实例配置、便携 `guestGpuMode`（`pinned` 自动归一化为 `default`，`mesa` 原样保留）与已安装软件包清单；严格排除敏感密钥（`github_token`）、GPU 熔断状态、`/nix` 缓存二进制与个人 `$HOME` 文件。
- **单实例配置分享（实例设置（`⚙`）→ 导出实例配置（分享））**：以兼容预设的 JSON 格式导出该实例的底座档位、常规设置（含便携 `guestGpuMode`）、已安装软件包、自定义启动入口与应用覆写，并自动剥离代理配置、宿主目录挂载、自定义 `vkIcd` 与密钥。
- **从文件或链接 / GitHub 导入**：支持选择本地文件（SAF）或输入 HTTPS、GitHub Raw/Blob、Gist 及 `github:owner/repo/path` 链接（自动走 GitHub 镜像回退）。每次导入前均会弹出**分类透明安全预览**，所有敏感项（自定义启动入口、环境变量/参数、网络/镜像与软件源、宿主目录挂载）逐条明文展示且**默认不勾选**，高危环境变量（`LD_PRELOAD`、`PATH`、`ORONIX_*` 等）强制拦截，且绝不覆盖已有实例的 rootfs。
- **一键同步目标**：在 **设置 → 备份、恢复与同步** 中可记住一个同步目录中的 SAF 文件（如 Syncthing、Nextcloud 或网盘，支持一键**推送备份**与**拉取并导入**），或记住一个 HTTPS / GitHub 链接（支持一键**拉取并导入**）。

### 图形化软件包商店与镜像源

- **软件源**：支持内置 **`nixos-unstable`** 频道（锁定单一 revision，仅在你手动刷新时更新），也支持添加自定义 Flake 与 NUR 仓库。
- **零等待精选目录**：打开商店即呈现 **6 分类精选目录**（*推荐*、*浏览与办公*、*开发*、*创作与媒体*、*终端与工具*、*Oronix 特色*），基于内置离线种子并通过后台 `ETag` 自动保持更新。
- **按属性直探直装**：无需等待下载 10 万+ 条完整 `nixpkgs` 索引，直接输入已知软件包属性名即可检测二进制缓存并安装。
- **预生成轻量索引与 GitHub Flake 镜像预取**：内置的 **Oronix Packages** 与 **[`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages)** 自带预生成轻量索引并支持 GitHub 镜像自动故障转移；同时，`github:` Flake 软件源刷新与客体 GPU 驱动 Flake 安装会优先通过已配置 GitHub 镜像在宿主机预取 archive 并导入共享 `/nix/store` 后本地评估（失败时自动回退至放宽为 15 秒 / 30 秒超时的直连拉取）。
- **自定义 GitHub 访问令牌（避免 API 速率限制）**：若在共享 IP、代理或频繁执行 `nix flake` 时触发 GitHub 匿名 60 次/小时限流（HTTP 403/429），可前往 **设置 → 代理与 GitHub 加速 → GitHub 访问令牌**（位于**网络、镜像与源**分组）填入无写权限的公开只读 Personal Access Token（经典 PAT 无需勾选任何 scope，细粒度 PAT 仅选 Public Repositories 即可），将限额提升至 **5,000 次/小时**。令牌会以 `0600` 权限同步写入各实例的 `/etc/nix/oronix-access-tokens.conf` 供 Nix 使用，宿主机仅在直连官方 GitHub HTTPS 域名时携带（绝不发往第三方镜像），并支持点击「**验证令牌与剩余配额**」实时查看额度。
- **批量更新与历史回滚**：在**已安装**页点击**全部更新 (N)**，即可一次性正向升级已装软件包。支持按软件源或按单个软件包回滚历史版本，遇到更新异常可快速还原。
- **文件冲突裁决与优先级共存**：如果新安装的软件包与已有包提供了同名文件（例如 `dart` 与 `flutter` 均包含 `bin/dart`），商店会直接指出具体冲突文件与已有包，并支持一键按优先级让两者共存（优先新包或保留旧包，离线即时重试无需重下），或直接卸载冲突包；已设定的优先级会在后续单包/批量更新与回滚时自动保留。
- **主镜像源与二进制缓存**：在 **设置 → 主镜像源与二进制缓存** 中选择内置镜像预设（**南京大学 NJU**、**校园网联合 CERNET**、**清华 TUNA**、**北外 BFSU**、**中科大 USTC**、**官方上游** `cache.nixos.org` 或自定义镜像地址），默认提供**国内三级二进制缓存自动降级**（`主镜像 → 互备国内镜像 → cache.nixos.org`），并支持添加额外二进制缓存（**Attic** / **Cachix**）。
- **默认零编译安装**：安装软件包前会先通过 `nix build --dry-run` 探测缓存可用性，默认强制 `--max-jobs 0`（仅走二进制缓存，防止在手机上误触发耗时的本地 C/C++ 编译）。非自由软件（`unfree`）与本地构建均需显式确认放行。

### 扩展、核心组件与更新中心

打开 **设置 → 扩展与组件**（位于**组件、驱动与扩展**分组），可在一处统一管理可选官方扩展（**Oronix KeyBridge**、**Oronix UsbBridge**、**Aquicast Web 客户端**）以及核心组件（**GPU 驱动**、多实例**客体基础环境**、**应用兼容规则**与 **Oronix 主程序**自更新）：

- **三级更新策略**（**设置 → 更新设置**）：轻量规则与目录表（`app-recipes.json`、`drivers.json`、`presets-index.json`）按 12 小时冷却（默认仅 Wi-Fi）经 HTTP `ETag` 后台静默刷新；二进制组件（主程序、伴生插件、Aquicast Web、GPU 驱动、托管底座）仅被动检查元数据、绝不自动下载，仅对**已安装**组件显示可关闭首页弱提醒（并支持按版本**跳过**）；Nix 软件包商店始终保持手动更新。
- **应用内强校验 APK 安装器**：安装或升级官方伴生 APK 与 Oronix 主程序时，会强制校验官方 `Era-Nova`（及迁移期旧 `qrzbing`）HTTPS 地址、流式 SHA-256、精确包名、单调递增 `versionCode` 以及与当前运行 Oronix 主包完全一致的单一签名证书，全部通过后才交由 Android 系统安装器确认。

### 存储管理、SSH、终端与诊断报告

- **存储统计与垃圾回收 (GC)**：在 **设置 → 存储与缓存**（及各实例内）分别查看每个实例的私有空间占用与共享 `/nix` 总占用；卸载软件包或删除实例后会自动提示执行垃圾回收（`nix-collect-garbage -d`）以回收空间。
- **共享 SSH 密钥**：按实例开启**挂载共享 `~/.ssh`** 开关后，选中的实例可共享同一份宿主机私有 SSH 密钥目录。该目录已排除在 Android 云备份与系统「文件」/ SAF 共享之外。
- **离线内置终端**：内置 `xterm.js` 终端完全经本地回环离线运行，随时提供快捷的 Shell 访问，可与原生 Linux 终端模拟器（`kitty`、`foot` 等）互补使用。
- **集中日志与脱敏诊断报告**：在 **设置 → 查看全部日志** 中统一查看应用、Wayland（在屏蔽 `logcat` 的 OEM ROM 上内置 `OronixWL` 进程内原生日志环自动兜底）、音频与运行时日志；支持**一键复制 / 导出（`.txt`）/ 上报（`OX-XXXXXX`）脱敏诊断报告**（含运行时 ABI 与 GPU 变体告警），提交 Issue 前会自动抹除密码、令牌、代理地址与用户名等敏感信息。

---

## 配套仓库

为了让主安装包保持精简（约 1.4 MB），Oronix 将可选预设、GPU 驱动、扩展软件源与 Aquicast 网页前端拆分在以下配套仓库中按需获取：

| 仓库 | 用途 |
| :--- | :--- |
| [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) | 经 ECDSA P-256（`k1`/`k2`）签名的独立 GPU 驱动目录（`catalog/v2/index.json` + `.sig`、`rules-seed.json`）与 Oronix Driver Spec v1 驱动包（高通 Turnip、ARM Mali 通用 PanVK、华为麒麟 990 Mali-G76 `panvk/kirin990`），服务零 Nix `/run/oronix/gpu:ro` 客体包与 Android 宿主 ICD。 |
| [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages) | 托管式 `desktop`/`cli` 运行底座（`legacyPackages.<system>.bases.*`，在 `nix-ld/lib` 中提供 Option A WSI 共享库并预置 `patchelf`）、外置 `compat/app-recipes.json` 兼容配方、旧版统一更新清单 `catalog/updates-v1.json`（含 `base.rev`）、预编译 `wm-niri`（`oronix-wm-niri`）与 `usb-tools`（`oronix-usb` / `oronix-usb-serial` / `oronix-usb-flash`）、官方一键实例预设（含 `preset-niri` 与 `preset-cli`）、精选商店目录，以及零编译 Oronix 胶水包。 |
| [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) | 独立零网络、零权限 **Oronix KeyBridge** 伴生插件 APK（`today.honkai.oronix.keybridge`，Release 约 42 KB），经 Binder IPC v1 抢回被 OEM 拦截的实体键盘快捷键。 |
| [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) | 独立零网络、零权限 **Oronix UsbBridge** 伴生插件 APK（`today.honkai.oronix.usbbridge`，Release 约 42 KB）与零依赖 C11 Linux CLI 套件（`oronix-usb`、`oronix-usb-serial`、`oronix-usb-flash`），提供 USB OTG 原生透传（`/dev/bus/usb` + 实时 `NETLINK_KOBJECT_UEVENT` 热插拔），并配合主包 `/mnt/usb` 免重启可移动存储映射。 |
| [`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages) | 内置 NUR Flake 软件源（含 WPS Office 365），附带预生成轻量索引与二进制缓存。 |
| [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast) | Aquicast v1 协议规范，以及按需下载、强制 SHA-256 校验的多窗口与 VR 浏览器串流 Web 客户端。 |

---

## 下一步

- **使用高通 Adreno 或受支持的 Mali 设备？** 请查阅 [GPU 硬件加速（Adreno 与实验性 Mali）](./gpu-acceleration.md)，解锁硬件 Vulkan 1.4 与 OpenGL 4.6 / GLES 3.2。
- **探索窗口管理、手写笔、外接显示器与 VR 串流**：请参阅 [桌面窗口、外接显示器与 Aquicast 串流](./desktop-and-casting.md)。
- **配置快捷键、软键盘虚拟修饰键或安装 KeyBridge 伴生插件**：请参阅 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)。
- **了解安全权衡与运行边界**：请阅读 [安全与已知限制](./security-and-limitations.md)。
- **对比 `nix-on-droid`、Termux 与 AVF**：请阅读 [方案对比](./comparison.md)。
- **想在 Linux 上独立运行 `janux` 或了解内部设计？** 请查阅 [janux/README.md](../../janux/README.md)、[系统架构](./architecture.md) 与 [AGENTS.md](../../AGENTS.md)。
