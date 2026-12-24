# Oronix

[English](README.md) | 简体中文 | [爱发电赞助](https://afdian.com/a/qrzbing)

Oronix 是一个 Android 应用（包名 `today.honkai.oronix`，`arm64-v8a`），用于在未 Root 的普通 Android 设备上直接运行未修改的 Linux 命令行程序与图形应用（原生 Wayland 与无根 X11），无需 Termux、`proot`/`ptrace` 或虚拟机。

它由进程内 `seccomp-bpf` + `SIGSYS` 运行时引擎（`janux`）、内置 Wayland 合成器及音频/手柄/Portal/Xwayland 桥接层、以及多实例 Nix 环境组成。项目采用免 Gradle 构建，正式版 APK 体积约 1.20 MB，不包含任何预编译第三方 GPU 驱动。

---

## 主要特性

- **进程内 Linux 运行时（`janux`）**
  - 编译为零 `libc` 依赖的 freestanding `static-pie` 可执行文件（无 `PT_INTERP`、无重定位），内置用户态 ELF64 与 `#!` 加载器。
  - 采用选择性 `seccomp-bpf`（`SECCOMP_RET_TRAP` / `SIGSYS`）：引擎自身代码段与高频热路径系统调用（`read`、`write`、`mmap`、`futex`、`pipe`、`epoll`、`fork`、`pthread_create` 等）直接交由宿主机内核执行；仅在进程内拦截并改写路径虚拟化、`exec`、凭据模拟与 Android 沙盒兼容类系统调用。
  - 支持静态命令行 `-b` 绑定挂载（最多 128 条）、**进程内动态挂载表、虚拟命名空间与用户态 OverlayFS 引擎**（`src/jx_mount.c`、`src/jx_overlay.c`，最多 512 条动态挂载，支持 `mount`/`umount2`/两阶段 `pivot_root`/`mount_setattr`/`unshare`/`clone(CLONE_NEW*)`、多层读写/只读虚拟 `overlay`（原子 copy-up、无污染 `<workdir>/.jx_wh/` whiteout 与零 `lseek` 拦截合并 `getdents64`）及零 `recvfrom` 拦截的虚拟 `CLONE_NEWNET` Netlink 环回 ACK 与 Android `SIOCGIFINDEX` 回退，免 Root、免内核 userns 跑通真实 `bubblewrap` (`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay` / `--unshare-all --seccomp`) 与 Nix `buildFHSEnv`）、**三层路径解析快路径**（叶子 `NOFOLLOW` 乐观直执、深路径临时 `O_PATH`+`d_path` 校验与跨进程一致根目录缓存 `src/jx_dir_cache.c`）、虚拟凭据（默认 `fake-root`，也可按实例切换普通非 root 用户）、用户态 SysV `shm*`/`sem*` 模拟、异构 ELF 用户态 `binfmt` 路由（`ORONIX_BINFMT_*` / Box64）、虚拟输入设备桥接（`/dev/input/event*`、`/dev/hidraw*`、`NETLINK_KOBJECT_UEVENT`）、默认导出 `APPIMAGE_EXTRACT_AND_RUN=1` 免 FUSE 运行 AppImage（支持用户覆盖）、跨 `execve` 更新内核进程名（`PR_SET_NAME` + `/proc/self/task/<pid>/comm`）与原地更新 `/proc/<pid>/cmdline`（使 `fastfetch`、`ps`、`htop`、`pgrep` 显示真实客体进程名与命令行）、SELinux `mprotect(PROT_EXEC)` 原子 `mremap` 回退、Android Zygote `set_robust_list`/`get_robust_list` 被动兜底、Android SELinux `-EACCES` 跨进程合成 `/proc/net/tcp[6]` 回退（`src/jx_net_tcp.c`，原生支持真 `lsof` 与 Steam IPC 鉴权）、默认拒绝 `PTRACE_ATTACH`/`PTRACE_SEIZE` 防 Breakpad `SIGSYS`+`SIGSTOP` 冻结（支持 `ORONIX_ALLOW_PTRACE_ATTACH=1` 按需放行）以及 Android SELinux/Zygote 兼容回退。
- **多实例 Nix 环境**
  - 以最小 Alpine 3.21.3（含 Nix 2.23.3）作为 Stage-0 引导，再按实例通过 `/etc/oronix/flake/flake.nix` 构建 glibc 图形运行底座（`dbus`、`xwayland`、`xwayland-satellite`、`fontconfig` 及轻量 Office 兼容字体 `carlito`/`caladea`/`liberation_ttf` 与 Android 特殊字体回退过滤、`glibcLocales`、`glibc.bin`、`tzdata`、`alsa-pulse-plugin`、`nix-ld` 及常用基础库、Mesa/Zink），默认客体语言环境为 `en_US.UTF-8`（引导阶段自动回退 `C.UTF-8`）并自动同步 Android 宿主时区。
  - 保留 Stage-0 Alpine/`apk` 的同时，原子对齐客体 OS 身份（将 `/etc/os-release` 写为 `Oronix Linux` 并清理 `/etc/alpine-release`、`/usr/lib/os-release`）、`/usr/bin/ldd` 与 `/bin/sh` 至 Nix glibc 运行时（缺失时自动回退至 musl/BusyBox 救生艇），避免 VS Code、Zed、`detect-libc`、`rustup`、`uv` 等工具误判为 Alpine/musl。
  - 多个实例共享同一套 `/nix` 存储，同时按实例隔离 `profile`（`/nix/var/nix/profiles/oronix/<id>/profile`）与直接 GC root（`/nix/var/nix/gcroots/oronix/<id>/`）。
- **多语言支持（i18n）**
  - 内置英文与简体中文，支持在 **设置 → 应用语言** 手动切换或跟随系统。
  - 翻译源按 `<语种>/{_meta,<模块>}.json` 模块化保存在 [app/i18n/](app/i18n/)，构建期编译为 DEFLATE 压缩行索引资产（每语种仅约 20 KB，不增加 `classes.dex` 与 `resources.arsc` 体积）；欢迎通过 PR 贡献新语言，详见 [app/i18n/README.md](app/i18n/README.md)。
- **图形化 Nix 软件商店与应用启动器**
  - 内置软件商店支持 `nixos-unstable`（单 `rev` 锁定，按需手动更新）与自定义 Flake/NUR 源，提供**零等待 6 分类精选目录**（`store/featured.json` 离线种子 + `ETag` 后台热更）、**免拉全量索引按属性直探直装**、内置 `Oronix Packages` 与 `qrzbing/nur-packages` 的预生成轻量 `store/index.json`（含 GitHub 镜像故障转移）、已安装页**批量「全部更新 (N)」**，以及内置镜像源预设（NJU / CERNET / TUNA / BFSU / USTC / 官方上游及自定义）的**国内三级二进制缓存降级**（`主镜像 → 互备国内镜像 → cache.nixos.org`）与额外缓存（Attic / Cachix）。
  - 安装前执行 `nix build --dry-run` 缓存检查，默认以 `--max-jobs 0` 零编译装卸，支持显式放行 `unfree` 与本地构建确认，以及软件源与单包历史版本回滚。
  - 自动扫描 `.desktop` 应用，支持固定到桌面快捷方式、首跑 4 卡开箱引导与由 [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) 驱动的官方一键预设目录（`templates/index.json` 内置离线种子、体量分级、`ETag` 热更新与绿灯直通安装，含 **桌面入门套件 Starter (`preset-starter`)**、KDE 桌面、GPU 性能基准演示、Blender + Krita 创意套件、VSCodium + Zed 开发工作站、本地 Vulkan AI `llama-cpp-vulkan`、WPS Office 365、实验性 ARM64 **Windows 应用栈 Box64 + Wine + DXVK** 及极简默认）、逐实例「挂载共享 `~/.ssh`」开关（`0700` 宿主机私有目录，排除云备份与 SAF 暴露）、分实例私有空间与共享 `/nix` 明细统计及一键 GC 回收引导、按应用定制 DPI 缩放 / 窗口大小与虚拟分辨率 / 屏幕方向 / 软键盘布局与自动弹出 / 返回键行为 / 启动配方 / 参数与环境变量、集中日志与**一键脱敏诊断报告复制/导出**以及离线 `xterm.js` 终端。
- **原生 Wayland 与无根 X11 GUI**
  - 内置零第三方依赖的纯 C Wayland 合成器（`libwlbridge.so`，多实例共享），将每个 `xdg_toplevel` 1:1 映射为独立 Android 多任务窗口（`WaylandActivity`），支持系统分屏、浮窗、Multi-Resume 活跃前台焦点栈（消除多窗关闭误触发 BAL 通知）、副屏定向启动（`setLaunchDisplayId`）、桌面/XR 宽屏默认 `<layout>` 与非鼠标射线 Hover 兜底、最近任务，以及每窗口视口尺寸与虚拟分辨率模式（固定分辨率 1:1 居中、虚拟分辨率等比 HWC 硬件铺满与无最大化客户端自定尺寸，支持应用设置持久化或在运行中任务弹窗内实时切换）；同时支持免 Root **外接显示器 `Presentation` 单窗投屏闭环**（`WaylandPresentation` 支持零反射 DeX / Android 15–16 原生桌面模式自动退让与三态 `auto`/`presentation`/`native_desktop` 偏好 + 纯黑 OLED `TouchpadControllerActivity`：支持横屏左侧默认且可左右镜像切换的竖向 ExpressKeys 修饰条、外接鼠标自动 `requestPointerCapture()` 及 300 ms 捕获超时熔断驱动外屏 `ASurfaceControl` 硬件光标、面向手写笔平板的**数位板模式**（`GraphicsTabletLogic` + `ExternalStylusController`，支持智能混合 / 纯数位板锁定且保留双指缩放平移、等比有效区边框与 `100%`/`75%`/`50%` 缩放、左手 180° 翻转及 `zwp_tablet_tool_v2.set_cursor` 双源硬件光标与十字准星）、横/竖向 `Shift`/`Ctrl`/`Alt`/`Super`/`MMB` 栏、四边可选 macOS 风格悬浮图标 Dock 与「应用」全部应用启动菜单/暗色长按菜单及 `Alt+Tab` 轮切、外接实体键盘零干扰直通（现同时开放单屏/桌面/XR 场景）或按需唤起手机端中文软键盘且不挤压外屏画面、投屏时自动切回外屏原生 Linux 文件对话框的零死锁 Portal 门控、外屏独立 VSync 脱钩与单 `wl_output` 热更新、4K 默认 `1080p@fit` HWC 硬件拉伸及拔线无缝回迁手机）。
  - 支持 `wl_compositor` v6（`preferred_buffer_scale` / `preferred_buffer_transform`）、`xdg_wm_base` v3（API 29+ 统一子图层 `ASurfaceControl` 渲染 `xdg_popup`）、`xdg_wm_dialog_v1`（三态模态与非模态浮动工具面板 Z-Order 管理）、`xdg_activation_v1`、`wl_subcompositor`、双向文本与图片剪贴板（`wl_data_device_manager` / `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` + 独立只读 `OronixClipProvider`，PNG 零解码直通与 16 MiB 非阻塞流式同步）、Linux 划词中键粘贴（`zwp_primary_selection_v1` + `ext/zwlr_data_control` 互通，严隔 Android 系统剪贴板并对 Box64 自动隐藏）、Android → Linux 分屏/多窗口拖放（文件、图片、文本，原生 Wayland `wl_data_device` v3）、`zwp_text_input_manager_v3` 中文输入法（支持全局/单应用软键盘压缩窗口或悬浮覆盖模式及按应用关闭自动弹出）、`wp_fractional_scale_v1`、`wp_viewporter`、按客户端动态同步 `wl_output.scale`、`wl_touch` / `wl_pointer`（支持 `wl_pointer.set_cursor` `ASurfaceControl` 硬件图层光标、可选单机相对触控板模式及物理毫米速度加速/双指滚动与早期捏合升级/无手势客户端原子 `Ctrl+滚轮` 回退/双击拖拽/右键与安全三指中键、无 `wl_touch` 客户端模拟指针与鼠标前进/后退侧键）、`zwp_relative_pointer_manager_v1` + `zwp_pointer_constraints_v1` 与 Android `requestPointerCapture()` 指针捕获（1:1 原始鼠标增量、捕获态触控板归一化、`Ctrl+Alt+G` 强制逃生）、`zwp_pointer_gestures_v1` v3（Android 14+ 触控板捏合/滑动、虚拟触控板捏合缩放与无 `wl_touch` 客户端双指模拟捏合）、完整小键盘 XKB（`NumLock`/`Mod2` 同步）、`zwp_tablet_manager_v2` 手写笔输入与 `zwp_tablet_tool_v2.set_cursor` + 多指针防误触（压感、倾斜角、悬停距离、悬停/冷却抑制与双指破窗、API 33+ `FLAG_CANCELED`、侧键与笔/橡皮切换，支持标准尾键及 OPPO/一加手写笔笔身双击，对未绑定客户端自动回退 `wl_pointer`）、可选零开销实时 GPU/FPS 性能浮窗（默认关闭）、可选可折叠悬浮修饰键与触控/手写笔中键条（`Ctrl`/`Shift`/`Alt`/`MMB`/`Esc`/`撤销`/`触控`，C 侧物理/虚拟双掩码并兼容 Blender Continuous Grab，默认关闭）、可配置窗口返回行为（优先关闭弹出菜单，默认发 `Esc`，支持 `XF86Back` / 退回后台 / 双击关闭 / 忽略）、解耦非阻塞 GPU/Binder 呈现及按显示设备高刷请求。
  - 按需自动拉起 `xwayland-satellite` + 无根 `Xwayland`，并提供 X11 Unicode/中文输入桥（`X11ImeBridge`）与宿主机侧 `XDND` v5 拖放桥（`X11DndBridge`，支持从 Android 拖放到 WPS 等 X11 应用）。
  - **Aquicast 多窗与 VR 1-to-N 浏览器串流（实验性）**（**设置 → Aquicast 多窗串流（实验性）**，默认关闭零线程/零编码器/零 EGL 开销，0 窗空闲自动关闭编码器）：通过按需 `dlopen` 的 EGL/GLES2 无锁 `wl_subsurface`/`xdg_popup` 拍平管线与单路共享 `MediaCodec` H.264/HEVC（`BT.709`、0 B 帧、空闲 0 FPS、零拷贝 `offerSharedVideo` 扇出与每会话独立 Drop-to-Next-IDR 背压队列），支持最多 64 窗跟踪（4 路可见槽 + 离屏 `stream_culled` 静默驻留、Niri 1 列 / 2 列恒定画布零闪烁切换、基于 `VideoCapabilities` 探测与 600 ms 拖拽迟滞的动态浏览器视口分辨率适配——默认上限 `2560×1440` / 369 万像素，主动散热 XR 可选 4K，64 px CTU 对齐黑边隔离），并支持 **v1.2 1-to-N 多浏览器 / VR 空间窗口扇出（`"fanout"`）**：最多 **4 个并发浏览器窗口**（同 `clientId` 以 `4003` 独立替换、旧无 `clientId` 兼容单端抢占、满 4 槽返回 `4004 max_clients`）、多端异构 HEVC/H.264 交集降级、按 `lastInteractSeq` 的 MRU 4 槽可见并集（`N=1` 零退化，4K 且 `|V|>=3` 强制 `3840×2160@30fps` VPU/热墙护栏）、每会话焦点/按键/Pointer Lock/IME 隔离、`PortalFileChooser`（`zenity`/`kdialog`）逻辑父窗吸附（文件框自动弹在对应 VR 独立父窗内）、主机协同浏览器 Pointer Lock 相对鼠标捕获（`zwp_locked_pointer_v1` / `zwp_relative_pointer_v1` 原始 `op: "rel"` 增量、无坐标锁定按键、`Esc` 解锁、抢占通知旧端释放与无缝编码器重开保锁）、固定尺寸窗口等比居中反算输入、竖横屏/缩放切换防光标跳变、逐窗中文 IME 路由（Wayland `zwp_text_input_v3` + 串流 X11 窗口 `X11ImeBridge` 回退）、浏览器拖放多文件入 Linux 窗口（`POST /drop`，同时支持 Wayland 与 X11）以及双向文本/光栅图片剪贴板（`POST/GET /clip/image` + `clipboard_img`）。零依赖网页客户端（Niri 滚动列 Hub 含单标签 `↗` 一键弹窗 / `+Win` + 独立单窗 `#win=auto|<id>` 空间面板含 `parentWinId` 子窗栈与 4/4 点击恢复胶囊；`127.0.0.1`/USB `adb forward`/HTTPS 反代走 WebCodecs，显式开启可信局域网/USB 网络共享明文 HTTP 自动降级纯 TS 单帧 fMP4/MSE；含 0 窗空态与已运行实例白名单 GUI 应用启动器）由独立仓 [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) 按协议大版本（`web-v1.json`）+ SHA-256 校验按需拉取离线缓存（APK 内零内置网页），配套首页多窗口计数与局域网安全警戒横幅、通知栏一键熔断及外接投屏防抢占/自动恢复机制。
- **可选 GPU 硬件加速（高通 Adreno）**
  - 支持基于 `/dev/kgsl-3d0` 的 Vulkan 1.4（Mesa Turnip）与 OpenGL 4.6 / GLES 3.2（Zink），通过 `zwp_linux_dmabuf_v1`（UBWC + 异步 `sync_fd`、1 槽 Mailbox 帧合并与按物理目标尺寸 `VK_FILTER_LINEAR` 降采样 Blit）零拷贝呈现至 `ASurfaceControl`。
  - 宿主 / 客体双侧解耦 Turnip 管理：**Host Turnip（Android Bionic）** 基于静态 `oronix-packages` `drivers/drivers.json` 清单下载安装（强制 SHA-256 校验、JSON 驱动 GPU/SoC/OneUI 变体推荐、三态 `auto`/`direct`/`custom` GitHub 镜像、只读 `0444` 内容哈希存储、ELF 校验、`dlopen` 崩溃熔断器与本地 `.so`/`.zip` 导入）；**Guest Turnip（Linux glibc）** 直接通过外部 Flake（`github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>`）原子切换各实例的 `opengl-driver` GC root（支持一键回退上游 Mesa）；未配置、非 Adreno 设备或加载异常时自动回退至 `wl_shm` 软渲染。
- **音频、虚拟手柄、桌面 Portal 与可靠性防线**
  - 内置 PulseAudio 原生 TCP（v21）到低延迟 Android AAudio 的音频播放桥（`libpabridge.so`，无锁 SPSC 环形缓冲、按硬件路径分级低延迟：MMAP `adjust_latency` 流低至 18–25 ms 并保护 FastMixer/蓝牙 A2DP 稳定不爆音、原生采样率重采样、跟随 Android 系统媒体输出路由自动无缝重开、三态 `AudioFocus` 策略 `standard`/`duck_only`/`ignore` 及 `ACTION_AUDIO_BECOMING_NOISY` 拔耳机 128 帧软斜坡防社死静音与通知一键恢复，全程不断 AAudio 流），同时自动配置 ALSA → PulseAudio 路由以兼容纯 ALSA 应用。
  - 内置免 Root **虚拟手柄桥接子系统**（`libgpbridge.so` + `jx_vinput` + `GamepadServer`）：最多将 16 路 Android 实体手柄通过合成 `/dev/input/event*`、`/sys/class/input` 与 `NETLINK_KOBJECT_UEVENT` 热插拔事件映射至 Linux 客体，支持 Android 12+（API 31）`FF_RUMBLE` 震动回传及 **设置 → 游戏手柄** 死区与键位布局配置。
  - 按实例按需启动 `dbus-daemon` 与精简 `xdg-desktop-portal`（`OpenURI` 含零权限家目录本地 `file://` / `xdg-open` 与基于 D-Bus `UNIX_FD` 的 `OpenFile` 经 `content://` 直开；默认 Linux 原生优先的 `FileChooser`——GTK/Qt/Electron 走自带框，Zed 等纯 Portal 应用按序调用容器内 `zenity`/`kdialog` 原生 Wayland 对话框，并保留可选 Android SAF 模式与只读副本提示；深浅色 `Settings`），并配套零权限 `OronixDocumentsProvider` 将各实例家目录接入 Android 系统「文件」与 SAF 选取器（内置 `O_NOFOLLOW` 符号链接逃逸防御与 `.ssh` 隔离）。
  - 内置后台可靠性与长时算力护栏（**设置 → 后台防杀与进程限制** 及运行中任务弹窗）：实时检测 Android 12+ 幽灵进程监控与 `/proc` 子进程计数，提供 `rc=137`（`SIGKILL`）智能归因诊断（区分幽灵进程限制、内存不足 `lmkd` 与后台省电查杀，附按 API 匹配的 ADB 命令一键复制）、电池优化白名单一键引导、默认关闭的可选 `PARTIAL_WAKE_LOCK`（「保持 CPU 唤醒」）、实时可用内存与 API 29+ 温控状态条，以及覆盖登录 Shell、`ptybridge`、`/etc/vulkan/icd.d/` 与 SSH 的 4 层 `VK_DRIVER_FILES` / `VK_ICD_FILENAMES` 同步。

---

## 架构概览

```text
Android UI（实例管理 / 软件商店 / 软件源 / 镜像源 / Turnip / 配置编辑 / 日志 / 离线 xterm.js）
        │  127.0.0.1 HTTP + WebSocket（随机端口、128-bit token 与 Origin 校验）
        ▼
LinuxService（foregroundServiceType="specialUse"）
        ├─► TermServer            （本地 HTTP/WS 终端桥）
        ├─► CastServer            （实验性 Aquicast v1.2：1-to-N 零拷贝 VR/Niri 图集发射端 + 按需外置网页客户端）
        ├─► PulseServer           （libpabridge.so：PulseAudio TCP v21 → AAudio）
        ├─► GamepadServer         （libgpbridge.so：虚拟 /dev/input + uevent + FF_RUMBLE）
        ├─► PortalBridge          （按实例 dbus-daemon + xdg-desktop-portal）
        ├─► XwaylandSupervisor    （xwayland-satellite + Xwayland -glamor none -nolisten tcp）
        ├─► WaylandServer         （libwlbridge.so：多实例共享 Wayland 合成器）
        │       ├─ wl_shm         → ANativeWindow / ASurfaceControl
        │       └─ linux-dmabuf   → 宿主 Turnip GPU blit → AHardwareBuffer → ASurfaceControl
        └─► PtyBridge             （libptybridge.so：PTY/管道 + 绑定挂载 → execv libjanux.so）
                ▼
        libjanux.so（freestanding static-pie，零 libc）
                ├─ 进程内 ELF64 / #! 加载器（透传宿主 AT_HWCAP/AT_HWCAP2/AT_CLKTCK）
                ├─ 选择性 seccomp-bpf（引擎 .text 与热路径 syscall 直通）
                ├─ 虚拟根、三层路径快路径、静态 (-b) 与动态挂载表（bwrap/buildFHSEnv）、虚拟凭据、用户态 SysV IPC 模拟
                └─ 客体 Linux 用户态：Stage-0 Alpine + 共享 /nix + 实例 glibc 图形底座
```

### 目录结构

| 路径 | 说明 |
| :--- | :--- |
| [janux/](janux/) | 零 Android/JDK 依赖的独立 freestanding `static-pie` 运行时（[README](janux/README.md)）：单翻译单元入口 `janux.c`、头文件 `include/jx_*.h`（含 `jx_vinput_proto.h`）、模块化子系统 `src/jx_*.c`、共享 `janux.mk` 与独立 `Makefile` |
| [app/jni/](app/jni/) | 按 5 个子系统组织的 Android 原生桥接：[wayland/](app/jni/wayland/)（模块化 Wayland 合成器 `wlbridge.c`、`wl_*.c`）、[gpu/](app/jni/gpu/)（Turnip/ASurfaceControl 呈现器 `wlgpu_*.c`、`zinkkopper.c` 预加载垫片与 `hwstub.c`）、[audio/](app/jni/audio/)（PulseAudio → AAudio 桥 `pabridge.c`、`pa_*.c`）、[pty/](app/jni/pty/)（`ptybridge.c`）与 [gamepad/](app/jni/gamepad/)（`gp_proto.h`、`gpbridge.c`） |
| [app/java/today/honkai/oronix/](app/java/today/honkai/oronix/) | 模块化 Android 应用层（纯 Java 11，无 AndroidX/Compose）：根包 Manifest/JNI/i18n 锚点（`OronixApp`、`MainActivity`、`LinuxService`、`WaylandServer`、`PulseServer`、`PtyBridge`、`GamepadServer`、`I18n` 等）与 11 个业务子包（`core/`、`distro/`、`store/`、`template/`、`gpu/`、`platform/`、`portal/`、`x11/`、`input/`、`display/`、`ui/`） |
| [app/i18n/](app/i18n/) | 按语种与业务模块拆分的 JSON 翻译文件（`en/`、`zh-CN/` 各含 `_meta.json` + 9 个模块文件，及贡献指南 [app/i18n/README.md](app/i18n/README.md)） |
| [tools/I18nCompiler.java](tools/I18nCompiler.java) | 零依赖 JDK 11 翻译编译器，校验格式并生成 `S.java` 与压缩的 `assets/i18n/` 字符串表 |
| [tools/check-arch.sh](tools/check-arch.sh) | 零依赖静态架构边界门禁脚本：校验子包目录一致性、根包锚点、`core/` 与 `store/` 边界隔离、纯 JVM 零 Android 依赖边界以及零 AndroidX/旧控件约束 |
| [app/assets/nix/](app/assets/nix/) | 每实例 Nix 图形底座模板（`flake.nix` 与锁定 `flake.lock`，支持 `aarch64-linux` / `x86_64-linux`），同级含离线目录种子 `presets-index.json` 与 `store-featured.json` |
| [app/assets/term/](app/assets/term/) | 离线 `xterm.js` 5.5.0 终端前端资源 |
| [app/test/](app/test/) | 15 套宿主机原生 C 单元测试（`wl_pointer_constraints`、`wl_glock_decouple`、`wl_input_gestures`、`wl_xdg_dialog`、`wl_hud`、`wl_clipboard`、`wl_primary_selection`、`wl_cursor`、`wl_external_display`、`wl_tablet_cursor`、`wl_stream`、`wlgpu_sc`、`pabridge_latency`、`ptybridge`、`gpbridge`）与位于 [app/test/today/honkai/oronix/](app/test/today/honkai/oronix/) 下与业务子包一一对应的 33 套纯 JVM Java 单元测试 |
| [janux/test/](janux/test/) | 模块化双架构（`x86_64` / `aarch64`）`janux` C 回归测试与微基准套件（`janux/test/run.sh`） |
| [AGENTS.md](AGENTS.md) | 精炼架构地图、静态边界不变量与贡献者 / AI 开发指南 |
| [Makefile](Makefile) | 免 Gradle 构建脚本：宿主 `janux`、测试、`arm64-v8a` 原生 `.so` 与 APK 打包签名 |

---

## 性能实测

### `janux` vs `proot` vs `native chroot`

测试设备：**OPD2413**（`SM8750P` / Android 16 / Linux `6.6.118` / `aarch64` / SELinux Enforcing），通过 `adb shell` **锁频实测**（`policy6` 设为 `performance` 并锁定 `3.072 GHz`，`taskset 80` 严格绑定单颗超大核 `CPU 7`，每轮前后校验 `cpuinfo_cur_freq` 恒为 `3072000 kHz` 零降频；热页缓存后 3 轮交错运行取中位数）。四组共享同一份 Oronix Nix glibc rootfs（`gcc 16.2.0`、`git 2.56.1`、`python 3.14.10`、`coreutils 9.12`），对比 `libjanux.so`（`v0.4.5`）与 Termux `proot 5.1.107.105`：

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

\* 单核锁频可消除调频抖动，同时让 `proot` 的 tracer/tracee 同核共享 L1/L2 缓存（即 `proot` 的理论最佳下界）。在常规多核调度下（即便在同锁 `3.072 GHz` 的双超大核 `taskset c0` 上），跨核 `ptrace` 核间中断会让 `proot` 系统调用延迟翻倍，`janux` 领先 `proot(seccomp)` 进一步扩大至 `access` **21×**、`/nix/store` 命中 **30×**、`git status` **12.6×**。

### GPU 硬件加速（Adreno 830 / Turnip + Zink）

同机实测（**OPD2413** / Adreno 830 / Android 16 / Turnip `v27.0.0-20261215-A8xx` / Mesa `26.3.1`）：

- `vkcube --wsi wayland`（UBWC + 异步 `sync_fd`）：稳态帧间隔 `8.3 ms`（`120.0 Hz`）。
- `glmark2-wayland -b terrain --size 1920x1080`：**51 FPS**（`wl_shm` 读回）→ **113 FPS**（线性同步 Kopper）→ **310 FPS**（UBWC + 异步 `sync_fd`）；`glmark2-es2-wayland`：**268 FPS**。
- 引入 Mailbox 帧合并、物理尺寸降采样 Blit 与虚拟分辨率后（Turnip `v27.0.0-20261217-r2-A8xx` / Mesa `26.3.2`，`3392×2400` 原生窗口上屏）：静置 `50 Hz` 下完整 33 场景 `glmark2-wayland`（`3393×2400`）由 **146** 提升至 **1662**（ADB）；`glmark2-es2-wayland -s 800x600` 在 `client`（1:1 居中）与 `800×600@fit`（`3200×2400` 4× HWC `DEVICE` 硬件铺满）下 `terrain` 达 **803 / 796 FPS**（较全屏提升 5.5×、HWC 硬件放大零性能损耗、GPU 峰值温度降 27°C），ADB 完整 33 场景得分 **1980**。

该设备上已验证的桌面应用包括 `kitty`、`foot`、`blender`、`vscode`、`zed`、`ghidra`、`musescore`、`wps`、`rnote`、`krita`、`osu!`、`veloren`，以及常见开发工具链（`gcc`、`git`、`python`、`nodejs`、`go`、`rust`、`tmux`、`neovim`、`openssh`、`nix shell`/`nix develop`）。

---

## 使用说明

### 系统要求与下载

- Android 10 及以上（`minSdk=29`，`targetSdk=35`），`arm64-v8a`（全路径使用 `ASurfaceControl` 进行 `wl_shm`、`wl_subsurface` 与 `dmabuf` GPU 图层呈现）。
- 预构建 APK（正式版本与滚动 `prerelease` 构建，均同步提供精简 `release` 包与同签名未剥离符号的 `*-debug.apk` 便于排查问题）可在 [GitHub Releases](https://github.com/qrzbing/oronix/releases) 获取。

### Android 12+ 子进程限制与电池白名单

Android 12+ 默认限制后台子进程数为 32（`max_phantom_processes=32`），`libjanux.so` 派生的子进程会计入其中，并发编译或多进程场景下可能被 `SIGKILL`（`rc=137`）。

可在 Oronix 内打开 **设置 → 后台防杀与进程限制** 查看实时幽灵监控状态、当前/峰值子进程数与电池优化白名单状态（支持一键授权与复制匹配 API 的 ADB 命令），在系统**开发者选项 → 停用子进程限制**中关闭，或通过 ADB 执行：

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

### 高通 Adreno GPU 加速（Turnip + Zink）

普通 Android 应用无法访问 `/dev/dri/renderD128`，但可直接读写 `/dev/kgsl-3d0`。由于系统自带的 Adreno Vulkan 驱动通常未暴露 `VK_EXT_external_memory_dma_buf`，Oronix 采用**双侧 Mesa Turnip** 方案（宿主侧 Bionic + 客体侧 glibc），且不在 APK 中内置第三方驱动：

1. 打开 **设置 → 宿主/客体 Turnip 驱动**（或点击主页/实例详情页 GPU 横幅），从强制 SHA-256 校验的 `oronix-packages` `drivers/drivers.json` 清单安装 **Host Turnip（Android Bionic）**（支持按 GPU/SoC/OneUI 推荐变体、HTTP 代理与 `auto`/`direct`/`custom` 三态 GitHub 镜像），或导入本地 `.so` / `.zip` 文件。
2. 按实例直接从 `github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>` 安装或切换 **Guest Turnip（Linux glibc）**（原子写入 `/nix/var/nix/gcroots/oronix/<id>/opengl-driver`，无需重跑完整运行时底座，并支持一键回退上游 Mesa）。
3. 如需直观确认硬件加速与帧率，可在 **设置 → 性能浮窗 (GPU / FPS)**（默认关闭）开启实时浮窗。
4. 宿主 Turnip 加载带有持久化熔断保护：若初始化失败或原生崩溃，下次启动自动停用并回退到 `wl_shm` 软渲染。

检测到 Vulkan ICD 后默认启用 Zink（OpenGL over Vulkan），可在全局或实例设置中关闭以排查兼容问题。非 Adreno 设备会自动使用 `wl_shm` 软渲染。

Nix 实例内快速验证 GPU：

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

### 独立构建与 CLI 用法（Linux 宿主机）

`janux` 可在常规 `x86_64` / `aarch64` Linux 上零 Android/JDK 依赖单独编译、测试与运行（编译特性开关详见 [janux/README.md](janux/README.md)）：

```bash
make -C janux && make -C janux test
./janux/janux [--no-fake-root] [--user <name>] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

示例：

```bash
./janux/janux -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/nix-rootfs /bin/bash -l
```

---

## 从源码构建

### 环境要求

- **仅构建/测试宿主 `janux`**：`gcc`（支持 `-static-pie`）、`readelf`（binutils）、`make`；`make test` 支持 `x86_64` 与 `aarch64` glibc 宿主机（存在 `javac`/`java` 11+ 时同时运行 Java 单测）。
- **构建 Android APK**：
  - JDK 21（或 JDK 11+，编译目标 `--release 11`）
  - Android SDK：`build-tools`（`aapt2`、`d8`、`zipalign`、`apksigner`）、`platforms/android-*/android.jar`
  - Android NDK Clang（`aarch64-linux-android29-clang`）

### 构建命令

[Makefile](Makefile) 会优先自动探测 `/nix/store` 下的 SDK 与 JDK；在非 Nix Linux 上通过环境变量显式指定即可：

```bash
# 1. 校验并编译多语言资源表（仅需 JDK 11+）
make i18n

# 2. 编译宿主 janux 并运行回归测试与 Java 单测
make test

# 3. 仅编译 arm64-v8a Android 原生二进制（build/jni/arm64-v8a/*.so）
make android-bins

# 4. 打包并签名 APK（产物：build/oronix.apk；默认 BUILD_TYPE=release，传 BUILD_TYPE=debug 保留未剥离符号）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# 可选覆写参数：
#   BUILD_TYPE=release|debug
#   BUILD_TOOLS=... ANDROID_JAR=...
#   KEYSTORE_PROPERTIES=path/to/keystore.properties
#   （或 KEYSTORE=... KEY_ALIAS=... KEYSTORE_PASS=... KEY_PASS=...）
#   未指定时优先读取根目录 keystore.properties，否则自动生成 ~/.android/debug.keystore

# 5. 安装到设备
adb install -r build/oronix.apk

# 6. 清理构建产物
make clean
```

---

## 安全与兼容性说明

在 **设置 → 兼容性与安全** 中提供三个独立开关（前两项默认开启且支持按实例或按单个应用关闭/覆盖，第三项默认关闭）：

1. **禁用 Glycin 图片沙盒（`GLYCIN_DISABLE_SANDBOX=i-know-the-risks`）**
   - `gdk-pixbuf2 2.44+` 通过 `glycin` 调用 `bwrap --unshare-all --seccomp` 隔离图片解码器；虽然 `janux` 现已兼容进程内 `bwrap --unshare-all --seccomp`（无内核级网络隔离），默认保持开启可跳过每张图片的 `bwrap` 启动开销以加快 GTK4/Firefox 图标加载，解码器仍在独立子进程中运行。
2. **禁用浏览器 / Electron 内置沙盒（`--no-sandbox`、`ELECTRON_DISABLE_SANDBOX=1`、`MOZ_DISABLE_*_SANDBOX=1`）**
   - `janux` 与客体共享进程级 `seccomp` 过滤器与唯一 `SIGSYS` 处理器，浏览器/Electron 的嵌套沙盒会与其冲突并导致子进程崩溃。
   - **安全影响**：所有进程仍受外层 Android `untrusted_app` 沙盒约束（无法获取 Root 或读取其他应用私有数据），但**关闭应用内沙盒后，一旦恶意网页或扩展攻破渲染/解码进程，攻击者将拥有整个 `today.honkai.oronix` 应用的数据权限**（包括所有实例的 rootfs、SSH/Git 凭据与 Wayland 剪贴板）。
   - **建议**：开启该开关时，不要授予「全部文件访问权限」（`MANAGE_EXTERNAL_STORAGE`），或收紧实例的绑定挂载（如填 `# none` 或仅挂载单个工作目录）；日常浏览不可信网页请优先使用 Android 原生浏览器。
3. **命令行剪贴板访问（`wl-copy` / `wl-paste`）——默认关闭**
   - 控制共享 Wayland 合成器是否广播 `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`。保持关闭可防止无焦点后台进程跨实例静默读取全局与 Android 剪贴板，同时不影响常规图形应用聚焦后的复制粘贴（`wl_data_device`）。

---

## 已知限制

- **GPU 覆盖**：硬件加速目前仅支持高通 Adreno（`/dev/kgsl-3d0`）；Mali 等其他 GPU 自动回退为 `wl_shm` CPU 软渲染。
- **后台保活**：`LinuxService` 已使用 `foregroundServiceType="specialUse"`，但 OEM 电池优化 / Doze 与 `lmkd` 仍可能在后台终止会话；长期后台运行建议将 `today.honkai.oronix` 加入电池优化白名单（或执行 `adb shell dumpsys deviceidle whitelist +today.honkai.oronix`），并结合 **设置 → 后台防杀与进程限制** 排查。
- **`janux` 运行时**：
  - **挂载与命名空间**：静态 `-b` 绑定挂载上限为 128 条，进程内动态挂载表上限 512 条；虚拟命名空间支持 `CLONE_NEWNS`/`CLONE_NEWUSER`/`CLONE_NEWUTS`/`CLONE_NEWIPC`/`CLONE_NEWCGROUP`，以及仅兼容模拟的 `CLONE_NEWPID`/`CLONE_NEWNET`（不提供内核级 PID 隔离、独立网络栈、虚拟网卡或 `iptables`）；`unshare(CLONE_NEWTIME)` 与内核文件系统（`ext4`/`fuse`/`squashfs`）诚实返回 `-EPERM`。
  - **用户态 OverlayFS**：最多支持 32 个活跃挂载、每挂载最多 16 层 lower 与 64 路并发合并目录流；强制 `redirect_dir=off`（跨层重命名 lower/合并目录返回 `-EXDEV`），不支持跨层硬链接与设备节点，且对 overlay 子目录做 bind mount 会绑定到解析后的底层目录。
  - **Android SELinux / Zygote 边界**：为防止 Breakpad `SIGSYS`+`SIGSTOP` 冻死进程，`PTRACE_ATTACH` / `PTRACE_SEIZE` 默认返回 `-EPERM`（直接启动 `gdb <cmd>` / `strace <cmd>` 可用；对已有进程附加 `-p` 需显式导出 `ORONIX_ALLOW_PTRACE_ATTACH=1`）；被动 `robust_list` 兜底每进程最多追踪 4,095 活跃线程，因 Zygote 阻断内核注册，线程异常崩溃/`SIGKILL` 时不会触发内核 `FUTEX_OWNER_DIED` / `EOWNERDEAD` 恢复且不支持跨进程 `get_robust_list`；合成 `/proc/net/tcp[6]` 仅在 SELinux 返回 `-EACCES` 时启用，最多追踪 512 个经 `janux` 建立的 TCP 套接字（`/proc/net/udp`、`/proc/net/unix` 及其他受限 `/proc`/`/sys` 节点仍受 SELinux 拒绝，免 Root 下无法读取整机 CPU/负载/I/O 与传感器，且 `hidepid` 仅可见同 UID 进程）；嵌套客体 `seccomp` 过滤器为进程级共享（不支持按线程差异化过滤），用户态 SysV `shm*`/`sem*` 具有固定容量上限。
- **Wayland / X11 GUI**：
  - 暂不支持客体发起的拖放（`start_drag`，即从 Linux 拖出到 Android 或在 Linux 窗口间拖放，当前会立即取消）；从 Android 分屏/多窗口拖入的 `content://` 文件以一次性只读快照落在 `/run/user/0/dnd`（无实时写回），X11 `XDND` 仅在松手落点原子投递（无悬停预览）。暂不支持触控模拟滚轮惯性。
  - 宿主剪贴板支持双向纯 UTF-8 文本（上限 1 MiB）与光栅图片（经 `OronixClipProvider`，上限 16 MiB），不支持富文本 `text/html` 或文件 URI 剪贴板；`ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` 默认关闭。
  - X11 中文/Unicode 输入通过手动弹出软键盘或外接实体键盘配合系统输入法提交时生效（无自动弹出与行内 preedit，采用 15 ms 键位表同步 + 16 ms 逐字节流以兼容 WPS Office 等多进程 XEmbed 应用）。`xwayland-satellite` 当前不透传 `_NET_WM_STATE_MODAL`。
  - `dmabuf` 仅支持单平面 `create_immed` 缓冲（`XRGB8888`/`ARGB8888`/`XBGR8888`/`ABGR8888`，拒绝 v1 异步 `create`）。
  - **Aquicast 多窗串流（实验性）**：默认关闭且仅绑定 `127.0.0.1`（显式开启局域网/USB 共享直连时为明文 HTTP，仅限可信本地网络使用；局域网远程启动应用默认关闭需单独授权）；Web 客户端按需从 [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) 拉取（协议 v1、SHA-256 校验）并离线缓存在应用私有目录；支持最多 **4 个并发浏览器窗口**（满槽返回 `4004 max_clients`）与 **4 个活跃可见图集槽**共享单路硬件编码器（其余窗口离屏驻留、点击即按 MRU 晋升；4K 且 `|V|>=3` 强制 `3840×2160@30fps` 温控护栏）；部分忽略缩放 `configure` 的固定尺寸程序会在 tile 内等比居中显示并自动反算指针/触控坐标，暂不经网络传输音频（保留在宿主机 AAudio）。
- **音频与 Portal**：
  - PulseAudio 桥仅支持 PCM 播放（不支持录音，不支持 AC3/DTS 直通），输出路由直接跟随 Android 系统媒体输出（在部分原生 AOSP/Pixel ROM 外接带音频 EDID 的有线 HDMI 显示器时，系统媒体输出面板可能不提供切回本机扬声器的选项）。
  - `OpenURI` 支持 `http`/`https`/`mailto`/`tel`、实例家目录内的本地 `file://` 以及基于 D-Bus `UNIX_FD` 传递的 `OpenFile`（经 `OronixDocumentsProvider` 转 `content://`，家目录外、符号链接与 `.ssh` 路径均被拒绝；暂不支持 `OpenDirectory`）。`FileChooser` 默认走 Linux 原生文件框（GTK/Qt/Electron 用自带框，Zed 等纯 Portal 应用按序调用容器内 `zenity`/`kdialog`）；显式切回 Android SAF 模式或容器未安装两者时，打开 SAF 文件为一次性只读快照（附只读副本提示），保存文件在关闭/移动时写回。
- **Nix、打包与实验性 Windows 应用栈**：
  - 标准 `bwrap`（`--bind`/`--ro-bind`/`--dev`/`--proc`/`--tmpfs`/`--symlink`/`--remount-ro`/`--overlay`/`--tmp-overlay`/`--ro-overlay`/`--unshare-net`/`--unshare-all --seccomp`）与 Nix `buildFHSEnv` 现已通过 `janux` 进程内动态挂载表与用户态 OverlayFS 引擎支持，且默认导出 `APPIMAGE_EXTRACT_AND_RUN=1` 兼容 Type-2 AppImage；真实内核 FUSE（`/dev/fuse`，如旧版 Type-1 ISO AppImage 或 FUSE 挂载）在免 Root 下仍不可用。
  - 默认以 `--max-jobs 0` 仅拉取二进制缓存；缓存未命中的包需用户手动确认放行本地编译，大型编译受移动端内存、温控与幽灵进程限制。在终端手动产生的外部间接 GC root（如 `nix build -o /root/result`）无法在共享 `/nix` 的多实例间受保护。
  - 实验性 ARM64 **Windows 应用栈（Box64 + Wine + DXVK）** 依赖高通 Adreno + Turnip/Zink；Box64 0.4.4 缺失 Wayland `data_control`/`wl_data_source` 包装，内核级反作弊及部分 x86_64 程序暂不可用。
- **测试覆盖**：`janux/test/run.sh` 支持 `x86_64` 与 `aarch64` glibc 宿主机（传入 `--suite <name>` 或 `--bench`，或执行 `make -C janux test SUITE=<name>`）。

---

## 翻译贡献

欢迎社区贡献更多语言翻译！新增语言只需复制 `app/i18n/en/` 为 `app/i18n/<bcp47-tag>/`（无需修改任何 Java 代码或 Manifest），运行 `make i18n` 校验通过即可。详见 [app/i18n/README.md](app/i18n/README.md)。

---

## 赞助支持

如果 Oronix 对你有帮助，欢迎通过爱发电赞助支持后续开发：

- **爱发电**：https://afdian.com/a/qrzbing

---

## 许可证

Oronix 采用 **GNU GPLv3（`GPL-3.0-only`）与商业双授权（Dual Licensing）**：

- **开源协议（`GPL-3.0-only`）**：你可以遵循 [GNU General Public License v3.0](LICENSE)（`GPL-3.0-only`）自由使用、修改和分发本项目；任何包含或基于 Oronix 的衍生作品在分发时均须同样以 `GPL-3.0-only` 协议公开完整对应源码。
- **商业授权**：如果你希望在闭源/专有软件、商业应用、或 OEM 设备固件/预装方案中集成或分发 Oronix，且不希望承担 `GPL-3.0-only` 的开源义务，必须先获取商业授权。商务合作与商业授权请联系作者：[GitHub (@qrzbing)](https://github.com/qrzbing) 或通过 [qrzbing/oronix](https://github.com/qrzbing/oronix) 联系。
- **商标保留**：**Oronix** 名称、图标及品牌标识不包含在 GPL-3.0 代码授权范围内；未经授权的修改版或第三方重打包发行版不得使用 Oronix 名称或图标冒充官方版本。
- **第三方资源与历史版本**：仓库内附带的第三方前端资源（如 `xterm.js` / `xterm.css`）继续遵循其原有开源协议（MIT）；协议变更前已发布的旧版 commit 与 Release 在对应历史版本中仍适用原 MIT 协议。

欢迎社区贡献代码与翻译，提交 Pull Request 前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。
