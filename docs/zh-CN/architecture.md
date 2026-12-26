[← README](../../README_zh.md) | [English](../architecture.md) | 简体中文

# 系统架构

Oronix（包名 `today.honkai.oronix`，`arm64-v8a`，`minSdk=29`，`targetSdk=35`）使用纯 Java 11 与 C 编写并采用**免 Gradle** 构建（正式版 APK 约 1.4 MB，零 AndroidX 依赖，不内置任何第三方 GPU 驱动）。它将进程内 Linux 系统调用运行时引擎（`janux`）与面向 Wayland/X11、GPU 硬件加速、音频、输入及桌面 Portal 的 Android 原生桥接层有机结合。

---

## 整体架构概览

```text
Android UI（实例管理 / 软件商店 / 扩展与组件 / 源管理 / 镜像缓存 / GPU 驱动 / 配置编辑 / 日志 / 离线 xterm.js）
        │  127.0.0.1 HTTP + WebSocket（随机端口、128-bit Token 与 Origin 校验）
        ▼
LinuxService（foregroundServiceType="specialUse|microphone"）
        ├─► TermServer            （本地 HTTP/WS 终端桥）
        ├─► CastServer            （实验性 Aquicast v1.3：编号多工作区 + 1-to-N 零拷贝 VR/Niri 图集发射端 + 按需外置网页客户端）
        ├─► PulseServer           （libpabridge.so：PulseAudio TCP v21 ↔ AAudio 播放 + 可选麦克风采集）
        ├─► GamepadServer         （libgpbridge.so：虚拟 /dev/input + uevent + FF_RUMBLE）
        ├─► UsbServer             （可选 SOCK_SEQPACKET + SCM_RIGHTS 代理与实时 uevent 推送 ↔ 零网络 UsbBridge 伴侣 → /dev/bus/usb + /sys/bus/usb/devices + /run/user/0/usb.sock，配套 UsbStorageManager 热插拔 /mnt/usb 映射与通知栏一键断开 USB 熔断）
        ├─► PortalBridge          （按实例 dbus-daemon + xdg-desktop-portal）
        ├─► XwaylandSupervisor    （xwayland-satellite + Xwayland -glamor none -nolisten tcp）
        ├─► WaylandServer         （libwlbridge.so：多实例共享 Wayland 合成器）
        │       ├─ wl_shm         → ANativeWindow / ASurfaceControl
        │       └─ linux-dmabuf   → 宿主 Vulkan Blit（Turnip / PanVK-kbase / 系统 Vulkan Mode 2A）→ AHardwareBuffer → ASurfaceControl
        └─► PtyBridge             （libptybridge.so：PTY/管道 + 绑定挂载 → execv libjanux.so）
                ▼
        libjanux.so（freestanding static-pie，零 libc）
                ├─ 进程内 ELF64 / #! 加载器（透传宿主 AT_HWCAP/AT_HWCAP2/AT_CLKTCK）
                ├─ 选择性 seccomp-bpf（引擎 .text 与热路径 syscall 直通）
                ├─ 虚拟根、分层路径快路径、静态 (-b) 与动态挂载表（bwrap/buildFHSEnv）、虚拟凭据、用户态 SysV IPC 模拟
                └─ 客体 Linux 用户态：Stage-0 Alpine + 共享 /nix + 按实例 glibc 运行时
```

---

## 核心子系统

### 进程内 Linux 运行时（`janux`）

`janux` 通过单翻译单元 Unity Build（`janux/janux.c`）编译为零 `libc` 依赖的 freestanding `static-pie` 可执行文件（Android 端为 `libjanux.so`，Linux 宿主机为 `janux`），构建门禁严格校验其包含 **0 条 `PT_INTERP`** 与 **0 条 `R_AARCH64_*` / `R_X86_64_*` 重定位**。

核心机制：

- **进程内 ELF64 与 `#!` 加载器**：在当前进程内直接映射客体二进制文件与动态链接器，同时透传宿主机的 `AT_HWCAP`、`AT_HWCAP2` 与 `AT_CLKTCK` 辅助向量。
- **选择性 `seccomp-bpf`（`SECCOMP_RET_TRAP` / `SIGSYS`）**：BPF 过滤器直接放行来自 `janux` 自身 `.text` 区间（`[__executable_start, _etext)`）的原始系统调用以及客体高频热路径系统调用（`read`、`write`、`mmap`、`futex`、`pipe`、`epoll`、`fork`、`pthread_create` 等），使其直接进入宿主机 Linux 内核执行（并受益于 Linux 5.11+ 常量动作位图缓存）。仅路径虚拟化、`exec`、凭据模拟以及 Android 沙盒兼容类系统调用会陷入 `sigsys_handler`。
- **挂载、虚拟命名空间与用户态 OverlayFS**：
  - 支持最多 128 条静态命令行绑定挂载（`-b host[:guest[:ro|:rw]]`，对 `/run/oronix/gpu:ro` 等 `:ro` 挂载施加不可通过 `--ro-root`/`-w` 或客体 `MS_REMOUNT`/`mount_setattr` 撤销的 `DMNT_LOCK_RDONLY` 锁，并覆盖 `fchmod`/`fchown`/`fsetxattr`/`fremovexattr`/`fstatfs` 及 `/proc` 魔法符号链接隔离）、`--ro-root` / `-w` 非 Root 写保护与惰性初始化的进程内动态挂载表（最多 512 条，`src/jx_mount.c`），涵盖 `mount`、`umount2`、两阶段 `pivot_root`、`mount_setattr`、`unshare` 与 `clone(CLONE_NEW*)`。
  - 用户态 OverlayFS 引擎（`src/jx_overlay.c`）实现多层 lower 读写/只读 `overlay`、原子 workdir copy-up、无冲突 `<workdir>/.jx_wh/` whiteout 与零 `lseek` 拦截的合并 `getdents64`，并配合零 `recvfrom` 拦截的虚拟 `CLONE_NEWNET` Netlink 环回 ACK 与 Android `SIOCGIFINDEX` 回退，无需内核 user namespace 或 Root 即可运行真实 `bubblewrap`（`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay` / `--unshare-all --seccomp`）与 Nix `buildFHSEnv`。
- **三层路径解析快路径**：结合叶子节点 `NOFOLLOW` 乐观直执（`RP_DEFER_LEAF`）、无隐藏文件描述符的临时 `O_PATH` + `d_path` 校验，以及跨进程一致的根目录缓存（`src/jx_dir_cache.c`），并辅以无锁 `/nix/store` 缓存（`src/jx_nix_cache.c`）。
- **进程身份、IPC、`binfmt` 与 Android 兼容性**：
  - 虚拟凭据（默认 `fake-root` 或按实例配置的非 root 普通用户）与用户态 SysV `shm*`/`sem*` 模拟。
  - 异构 ELF 用户态 `binfmt` 路由（`ORONIX_BINFMT_*` / Box64）以及默认导出 `APPIMAGE_EXTRACT_AND_RUN=1` 的免 FUSE AppImage 支持。
  - 虚拟输入设备桥接（`/dev/input/event*`、`/dev/hidraw*`、`NETLINK_KOBJECT_UEVENT`）、虚拟 USB 设备桥接（`src/jx_vusb.c` 与 `include/jx_vusb_proto.h`：将 `/dev/bus/usb/BBB/DDD` 零字节占位文件补丁为 `S_IFCHR | 0660` 主设备号 `189` 节点，经 `SOCK_SEQPACKET` + `SCM_RIGHTS` 向 `UsbServer` 代理 `openat`，并将 `NETLINK_KOBJECT_UEVENT` 套接字升级为实时 `VUSB_OP_SUBSCRIBE_UEVENT` 流，在 `recvmsg` 上补丁 `msg_name` 与 `{0,0,0}` `SCM_CREDENTIALS` 且在断连 EOF 时平滑回退为空闲套接字，原生兼容 `libudev` 与 `libusb_hotplug`），并对 `DMA_HEAP_IOCTL_ALLOC`（`'H'` 且 `nr=0`）直接走 `SECCOMP_RET_ALLOW` 放行，使 `/dev/dma_heap/*` GPU 缓冲分配零 `SIGSYS` 陷入。
  - 跨 `execve` 更新内核进程名（`PR_SET_NAME` + `/proc/self/task/<pid>/comm`）与原地更新 `/proc/<pid>/cmdline`，使 `fastfetch`、`ps`、`htop`、`pgrep` 显示真实的客体进程名与命令行。
  - Android SELinux / Zygote 兼容回退：`mprotect(PROT_EXEC)` 原子 `mremap` 回退、被动 `set_robust_list` / `get_robust_list` 回退、SELinux `-EACCES` 下的跨进程合成 `/proc/net/tcp[6]`（`src/jx_net_tcp.c`，原生支持未修改的 `lsof` 与 Steam IPC 鉴权）、面向 Gecko（`mozilla-ipc*`）的 `/proc/self/fd/<memfd>` 只读重开定向回退（`src/jx_procfs.c`，在 Linux ≥ 5.1 上使 Firefox ≥ 155 全进程保持纯 RAM `memfd` 与内核 `F_SEAL_FUTURE_WRITE`/`VM_MAYWRITE` 保护，并在缺该特性的老 `< 5.1` 内核上自动回退 `-ENOSYS`），以及默认拒绝 `PTRACE_ATTACH` / `PTRACE_SEIZE`（返回 `-EPERM`）的防 Breakpad 死锁保护。

模块级 C 内部实现、内存布局与编译期特性开关（`JANUX_ENABLE_*`）详见 [`janux/README.md`](../../janux/README.md)。

### Stage-0 Alpine 与按实例隔离的 Nix glibc 运行时

1. **Stage-0 引导与托管 `oronix-packages` 双档位底座（`desktop` / `cli`）**：每个实例均从精简的 Alpine 3.21.3 rootfs（含 Nix 2.23.3）启动引导，随后直接拉取 `github:Era-Nova/oronix-packages#legacyPackages.<system>.bases.<profile>` 托管底座，无需在实例内生成 `flake.nix` / `local.nix`。两阶段零编译构建器（`--dry-run` 闭合白名单校验 → `nix-store -r --option max-jobs 0` → `nix build --max-jobs 1 --offline`）按档位固定输出：**`desktop`**（完整图形 `runtime`，含 `dbus`、`xwayland`、`xwayland-satellite`、`fontconfig`、Office 兼容字体、`glibcLocales`、`glibc.bin`、`tzdata`、`alsa-pulse-plugin`、`nix-ld` 及位于 `/run/current-system/sw/share/nix-ld/lib` 的 Option A WSI 共享库与 `patchelf`，供零 Nix 客体 GPU 运行时与本地 `.so`/`.zip` 导入使用；原厂 `opengl-driver`；`fonts-conf`；以及 `config-desktop`）或轻量 **`cli`**（含 `unzip`/`patchelf` 的 `runtime-cli` + `config-cli`）。托管 `config-*` 默认导出 `GSETTINGS_BACKEND=keyfile`、`GTK_A11Y=none`、首次幂等 `~/.config/user-dirs.dirs`（并在 `zz-oronix-nix.sh` 中为 v0.5.7 之前的旧实例提供 `set -eu` 安全兜底）、`xdg/menus/applications.menu`，并自动加载 `/etc/oronix/instance-env.sh`（UI 实例环境变量）与零重建 `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh`。应用兼容性配方（`compat/app-recipes.json`）外置至 `oronix-packages`，APK 内置离线副本并通过 `AppCompatStore` / `AppCompatLogic` 后台 `ETag` 热更新。
2. **语言环境与时区同步**：客体默认使用 `en_US.UTF-8`（引导阶段自动回退 `C.UTF-8`），并自动继承 Android 宿主机时区。
3. **原子化 glibc 身份对齐**：将 `/etc/os-release`（写为 `Oronix Linux` 并清理 `/etc/alpine-release` 与 `/usr/lib/os-release`）、`/usr/bin/ldd` 与 `/bin/sh` 原子对齐到 Nix glibc 运行时，同时保留 Stage-0 Alpine（`apk`）与 BusyBox 作为回退保障。这可确保 VS Code、Zed、`detect-libc`、`rustup`、`uv` 等编辑器与工具链准确识别为 glibc 环境而非 Alpine / musl。
4. **共享 `/nix`、实例级隔离与零 Nix `/run/oronix/gpu:ro`**：所有实例共享同一套宿主机 `/nix` 存储（`<filesDir>/nix` 绑定挂载为 `:/nix`）以及零 Nix 不可变客体 GPU 包库（`<filesDir>/gpu-guest` 只读绑定挂载为 `:/run/oronix/gpu:ro`，`0555`/`0444` 不可变 `packs/<packId>/` + 原子 `current` 符号链接），而每个实例拥有独立的 rootfs（`<filesDir>/instances/<id>`）、独立 `profile`（`/nix/var/nix/profiles/oronix/<id>/profile`）、独立 GC root（`/nix/var/nix/gcroots/oronix/<id>/{runtime,opengl-driver,fonts-conf,config}`）及三态 `guestGpuMode`（`default` / `pinned` + `guestGpuPackId` / `mesa`）。来自经 ECDSA P-256 签名的 [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) 官方客体驱动包直接在 Android 宿主侧安装解包，无需调用 `nix build`（运行时通过 Option A `/run/current-system/sw/share/nix-ld/lib` 解析 WSI 共享库；本地 `.so`/`.zip` 导入通过 `Elf64InspectLogic` 校验 ABI 并仅在需要时离线执行 `patchelf --page-size 65536`）。对于 `github:` Flake 软件源与托管 `oronix-packages` 底座安装/更新，`GithubFlakeFetcher` 会在 `SharedNixStore.NIX_LOCK` 外通过已配置 GitHub 镜像（`hk.gh-proxy.org`、`gh-proxy.com`）预取 archive 并导入共享 `/nix/store`（原子写入独立的 `nixpkgs-*` / `base-oronix-packages` GC root），使 `nix` 本地评估并在必要时平滑回退直连。在 **设置 → 代理与 GitHub 加速** 中配置自定义 GitHub 访问令牌后，`GuestFsSync` 会将 `extra-access-tokens = github.com=<token>` 原子写入 `0600` 权限的 `/etc/nix/oronix-access-tokens.conf`（在 `nix.local.conf` 之后经 `!include` 加载），宿主机 HTTP 仅在直连官方 GitHub HTTPS 跳转时携带 `Authorization: Bearer`（绝不发往镜像或预签名 CDN）。

### 内置 Wayland 合成器与原生桥接层

Oronix 内置零外部依赖的纯 C Wayland 合成器（`libwlbridge.so`），在多实例间共享，并采用解耦的非阻塞 GPU / Binder 呈现架构（持有 `g_lock` 期间绝不执行 GPU、Binder 或阻塞调用）。每个 `xdg_toplevel` 1:1 映射为一个独立的 Android 多任务窗口（`WaylandActivity`）或外接显示器 `WaylandPresentation` 表面，并可按需接入 Aquicast 的延迟 `dlopen` EGL/GLES2 `MediaCodec` 图集串流管线（`wlgpu_stream.c`）。

#### Wayland 协议支持

| 类别 | 支持协议与核心能力 |
| :--- | :--- |
| **表面与窗口外壳** | `wl_compositor` v6（`preferred_buffer_scale` / `preferred_buffer_transform`，以及覆盖 `wl_shm`、`dmabuf` 与同步子表面的严格单矩形 `wl_surface.set_opaque_region` 支持）、`xdg_wm_base` v3（API 29+ 统一子图层 `ASurfaceControl` 渲染 `xdg_popup`）、`xdg_wm_dialog_v1`（三态模态与非模态浮动工具面板 Z-Order 管理）、`xdg_activation_v1`、`wl_subcompositor`、`wp_fractional_scale_v1`、`wp_viewporter`、`wp_presentation` v1（64 位 `CLOCK_MONOTONIC` 高刷 VSync 同步，含 Mailbox 协同 `presented`/`discarded` 与 `O(1)` 空闲零开销快速路径）、`wl_output`（按客户端同步缩放比例并支持动态热更新） |
| **GPU** | `zwp_linux_dmabuf_v1`（单平面 `create_immed`，支持 UBWC + 异步 `sync_fd`、根窗口与 `wl_subsurface` 统一 1 槽非阻塞 Mailbox 帧合并与 `max_busy = 3` / `pick_slot` 超时隔离 + API 35+ ARR 高刷投票、Mali `auto` 优先 `SysVk` 与宿主 PanVK 锁外 `sync_file` 防护、`SysVk` 纯 GPU AFBC AHB 自检，以及经 Turnip / PanVK / 系统 Vulkan → `AHardwareBuffer` → `ASurfaceControl` 的物理尺寸 `VK_FILTER_LINEAR` 降采样 Blit） |
| **输入** | `wl_keyboard`（基于 `O_RDONLY` 已解链文件的 XKB 键位表，兼容 Linux `< 6.7` 的 `MAP_SHARED` 只读映射）、`wl_touch`、`wl_pointer`（基于 `wl_pointer.set_cursor` 的 `ASurfaceControl` 硬件光标、可选相对触控板模式、触控模拟指针回退、鼠标前进/后退侧键）、`zwp_relative_pointer_manager_v1`、`zwp_pointer_constraints_v1`（Android `requestPointerCapture()` 与 Aquicast 宿主机协同 Pointer Lock）、`zwp_pointer_gestures_v1` v3（捏合 / 滑动）、`zwp_tablet_manager_v2`（手写笔压感 / 倾斜角 / 悬停、`set_cursor`、防误触、笔身侧键 / 橡皮擦）、`zwp_text_input_manager_v3`（输入法 IME） |
| **剪贴板与选择** | `wl_data_device_manager` v3（聚焦态文本/图片剪贴板与 Android → Linux 拖放）、`zwp_primary_selection_v1`（划词中键选择，严隔 Android 系统剪贴板并对 Box64 自动隐藏）、可选 `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`（默认关闭） |

#### 配套原生与宿主桥接组件

- **`libpabridge.so`（`PulseServer`）**：PulseAudio 原生 TCP v21（256 字节 `0600` Cookie 鉴权）至低延迟 Android AAudio 的播放与可选麦克风采集（`oronix-source`）桥，具备无锁 SPSC 环形缓冲、面向并发录音流的单路共享 AAudio 采集中心、原生采样率抗混叠重采样、增量式 `peak_detect`、路由切换退避自动重开、三态 `AudioFocus` 策略、拔耳机软斜坡静音以及瞬时硬件熔断机制。
- **`libgpbridge.so`（`GamepadServer`）**：免 Root 虚拟手柄桥，可将最多 16 路 Android 实体手柄映射为 `/dev/input/event*` + `/sys/class/input` + `NETLINK_KOBJECT_UEVENT`，并支持 API 31+ `FF_RUMBLE` 震动回传（共享线协议头文件 `janux/include/jx_vinput_proto.h`）。
- **`libptybridge.so`（`PtyBridge`）**：负责在 `execv` 拉起 `libjanux.so` 前通过 PTY / 管道创建客体进程并构造 `janux` 启动参数（为非 Root 实例自动附加 `--ro-root` 与 `-w` 可写白名单，规范剥离 `:rw` 且绝不将 `/run/oronix/gpu:ro` 等 `:ro` 绑定加入 `-w`，并依据 `<rtDir>/usb-sdl-hid` 标记将 `SDL_HINT_HIDAPI_LIBUSB` 设为 `"1"`，默认保持 `"0"`），并提供详尽的 `waitpid` 退出状态汇报、`/proc` 子进程计数、基于公开 NDK `__system_property_get` 的系统属性读取，以及供 `UsbServer` 使用的 `AF_UNIX SOCK_SEQPACKET` + `SCM_RIGHTS` 与非阻塞发送原语（`listenUnixSeqpacket`、`createWakePipe`、`acceptUnixClient`、`recvUnixPacket`、`sendUnixPacketWithFd`、`sendUnixPacketNoWait`）。
- **`libzinkkopper.so`、`libvgbm.so` 与 `libhardware.so`**：两枚零 `DT_NEEDED` 客体侧垫片（`libzinkkopper.so` 负责受 `/run/user/0/wl-dmabuf` 门控的 Zink/Kopper EGL、`VK_KHR_display` 过滤及经 `/run/user/0/wl-dmabuf-nosync` 联动的 Linux `< 6.0` `vkQueuePresentKHR` 同步，并在 VS Code Extension Host 等父运行时剥离 `LD_PRELOAD` 时由 `janux` 在 glibc Wayland+GPU `execve` 期间自动补回（自动跳过纯软件 Lavapipe / `swrast` ICD）；`libvgbm.so` 负责默认关闭、按需仅向 Chromium/Electron 注入的独立虚拟 DRM/GBM `dma_heap` 合成桥，受宿主线性 dmabuf 自检 `/run/user/0/wl-dmabuf-heap` 门控）以及宿主侧 `libhardware.so` 桩库（在 Android 10 / API 29 上额外以 `RTLD_GLOBAL` 提供无版本 `call_once` → `pthread_once` 垫片以兼容 NDK API `>= 30` 构建的宿主 ICD，详见 [GPU 硬件加速](./gpu-acceleration.md)）。
- **`PortalBridge`**：按实例启动 `dbus-daemon` 与 `xdg-desktop-portal`（`OpenURI`、Linux 原生优先的 `FileChooser` 及 `Settings` v2，提供 `org.freedesktop.appearance` 与保守的宿主状态映射 `org.gnome.desktop.interface`/`a11y` 键及动态 `SettingChanged` 信号），并配套 `OronixDocumentsProvider`。
- **`XwaylandSupervisor`**：按需拉起基于 `xwayland-satellite` 的无根 `Xwayland`，配套 `X11ImeBridge`（中文 / Unicode 输入）与 `X11DndBridge`（`XDND` v5 拖放）。
- **`CastServer`**：实验性 Aquicast v1.3 Hyprland 风格编号多工作区与 1-to-N 零拷贝多浏览器 / VR 空间窗口 `MediaCodec` 串流服务，配套按需拉取的 Web 客户端（详见 [桌面、外接投屏与串流](./desktop-and-casting.md)）。
- **`Oronix KeyBridge`（`today.honkai.oronix.keybridge`，位于独立仓库 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 的可选伴生插件 APK）**：独立约 `42 KB`（Release）、零权限（无 `INTERNET`、`canRetrieveWindowContent="false"`）的纯 Java 11 无障碍伴生插件，与主包共享冻结的 4 份契约文件（`CompanionPackageVerifier`、`KeyBridgeLogic`、`KeyBridgeProtocol`、`KeyBridgeVerifier`），经紧凑 60 字节 `FLAG_ONEWAY` Binder 协议（`KeyBridgeClient` ↔ `KeyBridgeIpcService` / `KeyBridgeHub`）在不给主包引入无障碍权限的前提下抢回被 OEM 拦截的桌面快捷键（详见 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)）。
- **`Oronix UsbBridge`（`today.honkai.oronix.usbbridge`，位于独立仓库 [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) 的可选伴生插件 APK）与 `UsbStorageManager`**：独立零网络权限的纯 Java 11 USB Host（OTG）伴生插件，与主包共享冻结的 4 份契约文件（`CompanionPackageVerifier`、`UsbBridgeLogic`、`UsbBridgeProtocol`、`UsbBridgeVerifier`）并通过双向同签名校验的 Binder v1 通道（`UsbBridgeClient` ↔ `UsbBridgeIpcService` / `UsbBridgeHub`）通信。在 **设置 → USB 设备（UsbBridge）** 手动启用后（默认关闭、零线程且不唤醒伴侣），`UsbServer` + `UsbVfsManager` 按实例投影 `/dev/bus/usb/BBB/DDD`、`/sys/bus/usb/devices/<bus>-<dev>`（含原始二进制 `descriptors` 与接口子目录）、`/run/udev/data/c189:*`、`/sys/dev/char/189:*`（与 `vinput` 无冲突共存）及 `/run/user/0/usb.sock`，并经 `VUSB_OP_SUBSCRIBE_UEVENT`（单实例上限 16 个订阅者，非阻塞发送并自动驱逐失活/满载慢读者）向容器内实时广播 Linux 内核格式 `NETLINK_KOBJECT_UEVENT` `add`/`change`/`remove` 事件，使未修改的 `libusb`/`libudev` 热插拔工具（`lsusb`、`fastboot`、`dfu-util`、`openocd`、模拟器等）实时响应设备插拔与授权；同时 `LinuxService` 前台通知会展示当前活跃 USB 状态并提供一键「断开 USB」熔断按钮（`ACTION_DISABLE_USB`），点击后立即广播 `remove` uevent、清空投影的 USB 设备节点、关闭订阅者并移除 `/mnt/usb/*` 符号链接。此外提供默认关闭的可选开关「允许 SDL 通过 libusb 访问 HID（DualSense / Switch Pro）」（避免与虚拟手柄桥接冲突），开启后写入 `<rtDir>/usb-sdl-hid` 标记，使 `PtyBridge` 为新启动应用注入 `SDL_HINT_HIDAPI_LIBUSB=1`。同时，在开启「自动映射可移动 USB 存储（`/mnt/usb`）」且主应用已授予全部文件访问权限（API 30+ `MANAGE_EXTERNAL_STORAGE` / API 29 外置存储权限）时，`UsbStorageManager` + `UsbStorageLogic` 会将宿主机 `/storage` 绑定至隐藏的 `/mnt/.android-storage`，并在监听到系统媒体广播与 USB 插拔事件时将校验通过的 `/storage/<UUID>` 卷以纯符号链接原子同步到 `<no_backup>/usb-storage/<runtimeId>`（绑定至 `/mnt/usb`），无需重启运行中的实例即可在 Dolphin 等 Linux 文件管理器中实时读写 U 盘与移动硬盘。

### 统一源管理、扩展与组件中心及三级更新引擎

Oronix 将软件源与模板源（`SourcesActivity`）、主镜像与额外二进制缓存（`MirrorsActivity`）、统一宿主与客体 GPU 驱动页（`TurnipActivity` + `GpuCatalogLogic.planOneTapGpu` + `GuestGpuStore`）以及伴生扩展与核心组件更新（`ComponentsActivity` + `UpdateHubStore`）纳入统一的 **三级更新策略**（`ComponentHubLogic`）：

- **第一级（`SILENT_DATA` 静默数据）**：`compat/app-recipes.json`、经 ECDSA P-256（`k1`/`k2`）签名的 `Era-Nova/oronix-gpu` `catalog/v2/index.json` + `.sig`（配套内置离线 `app/assets/gpu/rules-seed.json` 与 `catalogSeq` 防回滚）以及 `presets-index.json` 在被动节流检查期间通过条件 HTTP `ETag` 静默更新（12 小时冷却、默认仅 Wi-Fi/不计费网络、零界面打扰）。
- **第二级（`NOTIFY_BINARY` 仅检查与提醒）**：主程序（`oronix`）、同签名伴生 APK（`keybridge`、`usbbridge`，优先单跳直读各仓 `release-meta/release-manifest.json` 并平滑回退 `updates-v1.json`）、按需下载的 `aquicast` Web 客户端、宿主/客体 GPU 驱动（`gpu_driver`）与 Nix 托管底座（`managed_base`，依据 `<rootfs>/etc/oronix/base-rev`）仅在后台拉取元数据，绝不自动下载二进制；**仅对已安装且未跳过版本的组件**在首页展示可关闭的弱提示横幅与设置标签小圆点。
- **第三级（`MANUAL_STORE` 纯手动商店）**：Nix 软件包商店保持完全由用户手动触发更新。
- **应用内强校验 APK 安装器（`CompanionApkInstaller` + `CompanionPackageVerifier`）**：伴生插件与应用自更新严格白名单校验 `https://github.com/Era-Nova/` 与 `https://raw.githubusercontent.com/Era-Nova/`（迁移期兼容旧 `qrzbing/`）地址，逐跳校验 HTTPS-only 与非回环重定向，流式常量时间比对 SHA-256 写入 `0700` 目录的 `O_NOFOLLOW` 临时文件（上限 64 MiB），在提交 `PackageInstaller.Session` 之前先通过 `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)` 拒绝多签名并校验精确 `packageName`、单调递增 `versionCode` 及与当前运行 Oronix 主程序完全一致的单一签名证书，随后以显式包名可变 `PendingIntent` 与 `RECEIVER_NOT_EXPORTED`（API 33+）唤起系统安装确认页。

#### 配套更新清单契约（`Era-Nova/oronix-packages` `catalog/updates-v1.json`）

Oronix 拉取 `https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/catalog/updates-v1.json`（首次发布前遇到 HTTP 404 会静默容错）。可直接复制到仓库使用的 `schemaVersion: 1` 模板如下：

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-26T00:00:00Z",
  "base": {
    "rev": "0123456789abcdef0123456789abcdef01234567",
    "date": "2026-12-26",
    "summary": {
      "en": "Updated managed Desktop & CLI base profiles and glibc runtime defaults",
      "zh-CN": "更新托管 Desktop / CLI 基础底座与 glibc 运行时默认配置"
    }
  },
  "packages": {
    "oronix": {
      "packageName": "today.honkai.oronix",
      "versionCode": 27,
      "versionName": "0.5.10",
      "sha256": "<64-char-lowercase-hex-sha256>",
      "sizeBytes": 1439671,
      "apkUrl": "https://github.com/Era-Nova/oronix/releases/download/v0.5.10/oronix-v0.5.10.apk",
      "releaseUrl": "https://github.com/Era-Nova/oronix/releases/tag/v0.5.10",
      "date": "2026-12-26",
      "summary": {
        "en": "Era-Nova migration & standalone KeyBridge support",
        "zh-CN": "支持 Era-Nova 组织迁移与独立 KeyBridge 仓库"
      }
    },
    "keybridge": {
      "packageName": "today.honkai.oronix.keybridge",
      "versionCode": 27,
      "versionName": "1.0.0",
      "sha256": "<64-char-lowercase-hex-sha256>",
      "sizeBytes": 41757,
      "apkUrl": "https://github.com/Era-Nova/oronix-keyboard/releases/download/v1.0.0/oronix-keybridge-v1.0.0.apk",
      "releaseUrl": "https://github.com/Era-Nova/oronix-keyboard/releases/tag/v1.0.0",
      "minHostVersionCode": 27,
      "protocolVersion": 1,
      "date": "2026-12-26",
      "summary": {
        "en": "Zero-permission accessibility shortcut companion",
        "zh-CN": "零权限无障碍快捷键伴生插件"
      }
    }
  }
}
```

> [!IMPORTANT]
> **Cachix 推送后原子发布不变量**：`Era-Nova/oronix-packages` 的 CI 必须先完成 `bases.{desktop,cli}` 全部产物构建并推送至 Cachix/Attic 二进制缓存，**随后再原子提交** `catalog/updates-v1.json` 中的 `base.rev`（并在 Release APK 资产全部上传完成后再更新 `packages.*` 条目），确保手机端 `--max-jobs 0` 客户端永不拉到未入缓存的 `base.rev` 或失效的 `apkUrl`。

### 轻量级多语言（i18n）管线

翻译文本以按业务模块拆分的 JSON 文件存放在 [`app/i18n/`](../../app/i18n/) 下（`<bcp47-tag>/{_meta,<module>}.json`）。构建期间，[`tools/I18nCompiler.java`](../../tools/I18nCompiler.java) 会以 `en/` 为基准校验所有键名与 `printf` 格式占位符，并生成 `S.java` 以及位于 `assets/i18n/` 下的 DEFLATE 压缩行索引资源表（每语种约 20 KB，不增加 `classes.dex` 与 `resources.arsc` 体积）。新增或更新语言翻译请参阅 [`app/i18n/README.md`](../../app/i18n/README.md)。

---

## 仓库目录结构

| 路径 | 说明 |
| :--- | :--- |
| [`janux/`](../../janux/) | 零 Android 依赖的独立 freestanding `static-pie` Linux 运行时（[README](../../janux/README.md)）：Unity Build 入口 `janux.c`、头文件 `include/jx_*.h`（含 `jx_vinput_proto.h` 与 `jx_vusb_proto.h`）、模块化子系统 `src/jx_*.c`、共享 `janux.mk` 与独立 `Makefile` |
| [`app/jni/`](../../app/jni/) | 按 5 个子系统组织的 Android 原生桥接：[`wayland/`](../../app/jni/wayland/)（模块化 Wayland 合成器 `wlbridge.c`、`wl_*.c`）、[`gpu/`](../../app/jni/gpu/)（多后端宿主 Vulkan / `ASurfaceControl` 呈现器 `wlgpu_*.c`、`zinkkopper.c` 与 `vgbm.c` 客体垫片、`hwstub.c`）、[`audio/`](../../app/jni/audio/)（PulseAudio → AAudio 桥 `pabridge.c`、`pa_*.c`）、[`pty/`](../../app/jni/pty/)（`ptybridge.c`）与 [`gamepad/`](../../app/jni/gamepad/)（`gpbridge.c`，共享 `janux/include/jx_vinput_proto.h`） |
| [`app/java/today/honkai/oronix/`](../../app/java/today/honkai/oronix/) | 模块化 Android 应用层（纯 Java 11，无 AndroidX / Compose）：根包 Manifest / JNI / i18n 锚点（`OronixApp`、`MainActivity`、`LinuxService`、`WaylandServer`、`PulseServer`、`PtyBridge`、`GamepadServer`、`I18n` 等）以及 13 个业务子包（`core/`、`distro/`、`store/`、`template/`、`gpu/`、`platform/`、`portal/`、`x11/`、`input/`、`display/`、`desktop/`、`usb/`、`ui/`） |
| [`wm/oronix-wm-niri/`](../../wm/oronix-wm-niri/) | 参考外部 Linux 桌面窗口管理器（`oronix-wm-niri`），经 `/run/user/0/oronix-wm.sock` 使用 `oronix-wm-v1` 协议，作为标记 `X-Oronix-Desktop-WM=true` 的普通桌面应用按需启动 |
| [`app/i18n/`](../../app/i18n/) | 按语种与业务模块拆分的 JSON 翻译文件（`en/`、`zh-CN/` 各含 `_meta.json` + 9 个模块文件，以及贡献指南 [`app/i18n/README.md`](../../app/i18n/README.md)） |
| [`tools/I18nCompiler.java`](../../tools/I18nCompiler.java) | 零依赖 JDK 11 翻译编译器，校验翻译表并生成 `S.java` 与压缩的 `assets/i18n/` 字符串表 |
| [`tools/check-arch.sh`](../../tools/check-arch.sh) | 零依赖静态架构边界门禁脚本，强制校验全部 8 项约束：子包目录一致性、根包锚点、`core/` 与 `store/` 边界隔离、纯 JVM 零 Android 依赖边界、零 AndroidX / 旧版控件约束、Manifest 与无障碍卫生门禁，以及 Agent 文档预算与存活性门禁（[`tools/check-agents.py`](../../tools/check-agents.py)） |
| [`app/assets/`](../../app/assets/) | 内置离线种子资源：[`compat/app-recipes.json`](../../app/assets/compat/app-recipes.json)（应用兼容性配方）、[`gpu/rules-seed.json`](../../app/assets/gpu/rules-seed.json)（Catalog v2 GPU 机型规则种子）、`presets-index.json`（10 套官方预设）与 `store-featured.json`（商店精选目录） |
| [`app/assets/term/`](../../app/assets/term/) | 离线 `xterm.js` 5.5.0 终端前端资源 |
| [`app/test/`](../../app/test/) | 24 套宿主机 C 桥接测试套件（`wl_pointer_constraints`、`wl_glock_decouple`、`wl_input_gestures`、`wl_xdg_dialog`、`wl_hud`、`wl_clipboard`、`wl_primary_selection`、`wl_cursor`、`wl_external_display`、`wl_tablet_cursor`、`wl_stream`、`wl_log`、`wl_opaque_region`、`wl_desktop_proto`、`wl_desktop_sink`、`wl_wm_ipc`、`wl_protocol_conformance`、`wlgpu_sc`、`wlgpu_vk_mode`、`zinkkopper`、`vgbm`、`pabridge_latency`、`ptybridge`、`gpbridge`），以及位于 [`app/test/today/honkai/oronix/`](../../app/test/today/honkai/oronix/) 下与应用子包一一对应的 48 套纯 JVM Java 单元测试 |
| [`janux/test/`](../../janux/test/) | 面向 `janux` 的模块化 `x86_64` / `aarch64` C 回归测试与微基准套件（`janux/test/run.sh`） |
| [`AGENTS.md`](../../AGENTS.md) 与 [`.agents/maps/`](../../.agents/maps/) | 精简贡献者与 AI 工程指南（`<= 16 KiB`，附 [`CLAUDE.md`](../../CLAUDE.md) 入口），按需路由至 12 份子系统领域地图，详述包边界、`PURE_JVM_FILES`、锁顺序、Nix 不变量与原生 `.so` ELF 不变量 |
| [`Makefile`](../../Makefile) | 免 Gradle 构建脚本，统一管理宿主机 `janux`、测试、`arm64-v8a` 原生 `.so` 库及主包（`build/oronix.apk`）打包签名 |

关于包级架构不变量（`PURE_JVM_FILES`、锁顺序规则与原生 ELF 校验项），请参阅 [`AGENTS.md`](../../AGENTS.md) 与 [`.agents/maps/`](../../.agents/maps/) 下的按需领域地图。构建与测试命令请参阅 [从源码构建与测试](./building.md)。
