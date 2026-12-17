# Oronix

在普通未 Root 的 Android 设备上直接运行未修改的 Linux 用户态程序、原生 Wayland 图形应用与可选无根 X11 应用（支持 `arm64-v8a` / `x86_64`）：

- **免 Root、免 Termux、免 `proot`/`ptrace`、免虚拟机**，直接复用宿主机 Linux 内核。
- **多实例 Nix 图形应用启动器与软件商店**：以冻结的 Alpine 3.21 为 Stage-0 引导，多个实例共享同一套 `/nix` 存储、按实例隔离 `profile` / 直接 GC root 与独立 `flake.nix`；内置图形运行底座（`dbus`、`xwayland`、`xwayland-satellite`、`fontconfig`、`glibcLocales`、`nix-ld` 与常用基础库、Mesa/Zink 与支持在线下载及 SAF `.so`/`.zip` 导入的双侧 Turnip）、图形化 Nix 软件商店（`nixos-unstable` 单 `rev` 锁定、自定义 Flake/NUR 源、流式索引搜索、`*-fhs` 提示与普通版跳转、缓存校验与默认零编译装卸）、镜像源与额外二进制缓存（Attic / Cachix）管理（支持 `nix.conf` / `nix.local.conf` / `flake.nix` 文本编辑）与 GZIP 校验的引导缓存；自动扫描实例内 `.desktop` 与 Nix profile 应用（含共享 `/nix` 软链解析与 PNG/SVG 图标缓存），支持**固定到桌面**、防 Android 14+ BAL 冷启动过渡页、单实例重复启动唤起已有窗口、按应用缩放与启动参数/环境变量定制，以及集中日志查看（应用 / Wayland / 事件）与独立离线终端。
- **零 `libc` 单翻译单元引擎**：[lkernel.c](lkernel.c) 通过 `#include` 汇总 [lkernel_sysv.c](lkernel_sysv.c)、[lkernel_elf.c](lkernel_elf.c)、[lkernel_dispatch.c](lkernel_dispatch.c)（合计约 4,389 行），编译为零 `libc` 依赖的 freestanding `static-pie`（无重定位、无 `PT_INTERP`），无需外部 tracer 进程。
- **无根 Wayland / Xwayland GUI + 音频 + Portal + GPU 硬件加速**：
  - 内置零第三方依赖的纯 C Wayland 合成器（多实例共享，支持 `wl_shm` 未 seal 缓冲 `SIGBUS` 防护），将每个 `xdg_toplevel` 1:1 映射为独立 Android 多任务 `WaylandActivity`（遵循系统分屏/浮窗/最近任务并同步应用图标）；支持 `xdg_wm_base` v3（`xdg_popup` 重定位、非抢焦 `PopupWindow`，切后台保留未 grab 对话框且点击遮挡弹窗可置顶，Android 13+ 为 grabbed 弹窗动态注册 `OnBackInvokedCallback`）、`xdg_activation_v1`、`wl_subcompositor`（子 `ASurfaceControl`）、`wl_data_device_manager` 与 `ext_data_control_manager_v1`（双向剪贴板）、`zwp_text_input_manager_v3`（中文 IME / 软键盘自动避让）、`wp_fractional_scale_v1`、`wp_viewporter`、原生 `wl_touch` 与无 `wl_touch` 客户端的触控转指针模拟、120/144 Hz 高刷请求。
  - **内置无根 Xwayland 与 X11 中文输入桥**：图形运行底座自动安装 `xwayland-satellite` 与 `Xwayland`，启动实例时自动拉起（`-glamor none -nolisten tcp`）并注入 `DISPLAY`（同时设置 `_JAVA_AWT_WM_NONREPARENTING=1`）；宿主侧 [X11ImeBridge.java](app/java/today/honkai/oronix/X11ImeBridge.java) 通过 Xwayland Unix socket 动态映射空闲非修饰 keycode 为 Unicode keysym（附带 `XkbNewKeyboardNotify` 与 `XTEST` 按键注入），使 WPS / Ghidra 等 X11 应用也可在手动弹出软键盘时输入中文与 Unicode 文本。
  - **免 Root GPU 加速**：高通 Adreno KGSL **Mesa Turnip（Vulkan 1.4）+ Zink（OpenGL 4.6 / GLES 3.2）** 零拷贝渲染（`zwp_linux_dmabuf_v1` + UBWC + 异步 `sync_fd` + `ASurfaceControl`）。
  - **音频与桌面 Portal**：内置 PulseAudio 原生 TCP（v21）→ AAudio 播放桥（[pabridge.c](app/jni/pabridge.c)），以及按实例按需启动的 `dbus-daemon` + 极简 `xdg-desktop-portal`（`OpenURI` / `FileChooser` / `Settings` 浅深色跟随，[PortalBridge.java](app/java/today/honkai/oronix/PortalBridge.java)）。
- **超轻量双架构 APK**：免 Gradle 构建（纯 Java 11 + `aapt2` 原生矢量图标，零 AndroidX/Compose 依赖）；`arm64-v8a` 固定打包 ~5.5 KB `libhardware.so` 占位，支持运行时动态下载/导入宿主 Turnip（可选通过 `TURNIP_ANDROID_SO` 预置内置兜底；未配置时静默降级为纯 `wl_shm` + `ASurfaceControl`）。

> 说明：Android 应用包名为 **`today.honkai.oronix`**（显示名 **`Oronix`**，当前仓库目录名为 `wmdroid`）。此前旧包名 `today.honkai.lgd` / `dev.archdroid` 的数据目录相互独立，不会自动覆盖。当前仅展示与创建 Nix 实例，原有 `instances.json` 中的非 Nix 条目及磁盘 rootfs 会保留不动；旧版 `files/distros/nix/nix` 会在启动时自动无损迁移至共享目录 `files/nix`。

---

## 架构

```text
MainActivity / InstanceDetailActivity / StoreActivity / SourcesActivity / MirrorsActivity / TurnipActivity / ConfigEditorActivity / ShortcutLaunchActivity / TerminalActivity (离线 xterm.js 5.5.0)
        │  http://127.0.0.1:<随机端口> + WebSocket (随机 128-bit token)
        ▼
LinuxService (specialUse 前台服务)
        ├─► TermServer (本地 HTTP/RFC 6455 WS 桥)
        ├─► PulseServer / libpabridge.so (PulseAudio TCP v21 ──► AAudio 播放)
        ├─► PortalBridge (按需 dbus-daemon + xdg-desktop-portal: OpenURI/FileChooser/Settings)
        ├─► XwaylandSession (按需 xwayland-satellite + Xwayland -glamor none -nolisten tcp)
        ├─► WaylandServer / libwlbridge.so (无根 Wayland 服务端，多实例共享)
        │       ├─ wl_shm (含 SIGBUS 防护) ──► ANativeWindow (WaylandActivity 独立任务卡)
        │       └─ zwp_linux_dmabuf_v1 (LINEAR/UBWC + 异步 sync_fd)
        │            └─ 宿主 Turnip (HMI) GPU blit ──► AHB ──► ASurfaceControl
        └─► JNI (libptybridge.so) + PTY/管道 + -b <files>/nix:/nix + -b <cache>/rt/<id>:/run/user/0 (+ wayland-0/pulse-cookie)
        ▼
liblkernel.so (static-pie，无 libc，随 APK extractNativeLibs 解包为可执行文件)
  ├─ 用户态 ELF64 加载器：映射主程序（PIE 4 GiB 低地址 hint）与 PT_INTERP、解析 #! shebang、同进程替换镜像，并透传宿主 `AT_HWCAP` / `AT_HWCAP2` / `AT_CLKTCK`（供 .NET / OpenSSL / glibc IFUNC 等读取 CPU 特性）
  ├─ 2 MiB 宿主保留区 (g_host_arena)：256 KiB SIGSYS altstack + 256 KiB EXECSTACK + 1.5 MiB staging
  ├─ 反向 PC 区间 seccomp-bpf (SECCOMP_RET_TRAP → SIGSYS)
  │    ├─ 引擎自身 .text 区间内发出的 syscall 全部直通
  │    ├─ 热路径 syscall (read/write/mmap/futex/getpid/pipe/epoll/fork/pthread_create 等) 全部直通
  │    ├─ 内核态快速 ENOSYS：rseq / clone3 / openat2 / fchmodat2（由 libc 自动回退）
  │    ├─ 参数级精准过滤：clone(CLONE_VFORK)、ioctl(TCGETS2/TCSETS*2)、getsockopt(SOL_SOCKET, SO_PEERCRED)
  │    └─ 仅拦截路径、exec、身份凭据与信号配置类 syscall，在进程内 altstack 上改写并重放
  ├─ 虚拟根与绑定挂载：符号链接环检测 (上限 40)、-b host[:guest] (最多 16 条)、
  │    /proc /sys /dev 透传（/dev/shm 落在 rootfs 内）、AF_UNIX sun_path[108] 超长路径经 /proc/self/fd 绕过
  ├─ 虚拟凭据 (默认 fake-root=0，可用 --no-fake-root 关闭)：跟踪 r/e/s/fs UID/GID 与附加组、
  │    更新 auxv AT_*ID、SO_PEERCRED 伪装为 0；非 root 下仍在进程内按 POSIX 校验凭据设置 syscall，避免撞 Zygote seccomp
  └─ Android 沙盒兼容：多线程 execve 清理同组线程 (dethread_siblings)、TCGETS2 → TCGETS 回退、
       linkat 被拒回退复制、/proc/self/ns 遇 EACCES 回退 /dev/null、/dev/pts/* chmod 遇 EACCES 返回 0、
       Zygote seccomp 拦截转发 (accept → accept4、x86_64 pause → ppoll，静默 io_uring / fanotify)、
       用户态 SysV shm*/sem* 模拟 (lkernel_sysv.c)、AF_NETLINK RTM_GETLINK 经 RTM_GETADDR 回退
```

### 目录结构

| 路径 | 职责 |
| :--- | :--- |
| [lkernel.c](lkernel.c) | 核心路径虚拟化、原始 syscall、freestanding helpers、选择性 `seccomp-bpf` 与入口（单 TU `#include` 以下三个 `lkernel_*.c`，支持 Linux 独立运行与 Android `liblkernel.so`） |
| [lkernel_sysv.c](lkernel_sysv.c) | 用户态 SysV `shm*` / `sem*` IPC 模拟（由 `lkernel.c` 引入） |
| [lkernel_elf.c](lkernel_elf.c) | 用户态 ELF64 与 `#!` shebang 加载器（由 `lkernel.c` 引入） |
| [lkernel_dispatch.c](lkernel_dispatch.c) | `AF_NETLINK` `RTM_GETLINK` 回退与 `SIGSYS` syscall 分发器（由 `lkernel.c` 引入） |
| [Makefile](Makefile) | 免 Gradle 构建：宿主 `lkernel`、`test`（`test.sh` + Java 宿主机单测）、双架构 `android-bins`（含 16 KiB 页对齐与零重定位校验）、`apk` 打包签名 |
| [test.sh](test.sh) | `x86_64` 宿主机 glibc 回归测试（路径/符号链接、`SO_PEERCRED`、虚拟凭据降权、SysV IPC、多线程直 `execv`、`-b` 挂载、微基准） |
| [app/AndroidManifest.xml](app/AndroidManifest.xml) | 清单（`minSdk=26`、`targetSdk=35`、`extractNativeLibs="true"`、`specialUse` 前台服务） |
| [app/jni/ptybridge.c](app/jni/ptybridge.c) | JNI PTY/管道桥：创建伪终端或管道、`setsid`、关闭多余 FD、清空 Zygote 信号掩码、注入 `XDG_RUNTIME_DIR`/`WAYLAND_DISPLAY`/`PULSE_SERVER`（附默认 `ALSOFT_DRIVERS=pulse,null`）/`DBUS_SESSION_BUS_ADDRESS`（附默认 `NO_AT_BRIDGE=1`）/`DISPLAY`/`_JAVA_AWT_WM_NONREPARENTING` 并 `execv(liblkernel.so, ...)` |
| [app/jni/pabridge.c](app/jni/pabridge.c) | PulseAudio 原生 TCP（v21）到 Android AAudio 音频播放桥 |
| [app/jni/wlbridge_priv.h](app/jni/wlbridge_priv.h) / [wlbridge.c](app/jni/wlbridge.c) | Wayland 服务端公共结构体、全局状态、事件循环、SHM/wire 辅助（含 `wl_shm` `SIGBUS` 防护）与最小密封 XKB keymap |
| [app/jni/wl_shell.c](app/jni/wl_shell.c) / [wl_seat.c](app/jni/wl_seat.c) / [wl_dispatch.c](app/jni/wl_dispatch.c) / [wl_jni.c](app/jni/wl_jni.c) | 窗口/popup/subsurface 布局、剪贴板/`text-input-v3`/键鼠焦点、协议分发与 JNI 导出（支持 `wl_compositor` v4、`wl_shm`、`xdg_wm_base` v3、`xdg_activation_v1` v1、`wl_subcompositor` v1、`wl_data_device_manager` v3、`ext_data_control_manager_v1` v1、`zwp_text_input_manager_v3` v1、`wl_seat` v5、`wl_output` v4、`zxdg_decoration_manager_v1` v1、`zwp_linux_dmabuf_v1` v3、`wp_fractional_scale_v1` v1、`wp_viewporter` v1） |
| [app/jni/wlgpu.h](app/jni/wlgpu.h) / [wlgpu.c](app/jni/wlgpu.c) | 宿主 GPU 与 `ASurfaceControl` 图层呈现器：无 Turnip 时亦可在 API 29+ 上将 `wl_shm` 与 `wl_subsurface` 通过池化 `AHardwareBuffer` 直出 `ASurfaceControl`；`wlgpu_init` 优先加载运行时导入的宿主 Turnip（失败回退 APK 内置 `libvulkan_freedreno.so`），导入 `dma-buf`（`LINEAR` / 高通 `UBWC`），通过 4 缓冲 `AHardwareBuffer` 与异步 `sync_fd` 零 CPU 等待呈现 |
| [app/jni/hwstub.c](app/jni/hwstub.c) | 极简 `libhardware.so` 占位（`hw_get_module` 返回 `-ENOENT`），`arm64-v8a` 固定打包（约 5.5 KB），使内置或运行时导入的宿主 Turnip 均可在 `untrusted_app` 命名空间直接 `dlopen` |
| [app/jni/zinkkopper.c](app/jni/zinkkopper.c) | ~13–14 KB 零 `DT_NEEDED` `LD_PRELOAD` 垫片（按需绑定至 `/run/user/0/libzinkkopper.so`）：在 `glibc` 客体无 `/dev/dri/renderD128` 且 `libEGL_mesa` 调用 `eglInitialize` 时返回 `LIBGL_ALWAYS_SOFTWARE=1`，避免 Mesa 清除 `Options.Zink` 回退到 `wl_shm` 读回；在 `musl` 客体（弱符号 `dlvsym == NULL`）通过 `dl_iterate_phdr` 透明透传 `dlsym`/`getenv`，可安全全局导出 |
| [app/java/today/honkai/oronix/](app/java/today/honkai/oronix/) | Android 应用层：`MainActivity`、`InstanceDetailActivity`、`StoreActivity` / `SourcesActivity` / `NixStoreRepo` / `NixStoreLogic`（图形化 Nix 软件商店与独立软件源管理页：单 `rev` 锁定、统一自定义 Flake 源与可选关联全局额外二进制缓存、`brotli -dc` / HTTP JSON 流式索引裁剪与 `nix search --json` 去重、缓存校验、`--max-jobs 0` 默认零编译装卸、`unfree` 与本地构建白名单及 GC）、`MirrorsActivity` / `MirrorLogic`（镜像源、额外二进制缓存、`flake.nix` 模板状态、双侧 Turnip ELF 校验与发布包分类）、`TurnipActivity`（宿主/客体 Turnip 在线下载更新、`.so`/`.zip` 导入与熔断管理）、`ConfigEditorActivity`、`ShortcutLaunchActivity`（防 BAL 冷启动与桌面快捷方式入口，支持单实例唤起已有窗口、失败日志滚动定位末尾，仅接受 `instanceId` + `appKey`）、`TerminalActivity`、`LogActivity`、`LinuxService`（多实例 `specialUse` 前台服务与 `XwaylandSession`）、`WaylandServer` / `WaylandActivity` / `X11ImeBridge`（Xwayland X11 Unicode/中文输入桥）、`PulseServer`、`PortalBridge` / `PortalActivity` / `DbusCodec`、`Instance` / `InstanceStore`、`Distro`、`AppCatalog` / `DesktopLogic`、`AppLogStore`、`PtyBridge`、`UiKit`、`TermServer`、`TarGzExtractor` |
| [app/res/](app/res/) | 免 Gradle 原生资源：自适应启动图标、矢量图标与浅色/深色主题样式 |
| [app/test/](app/test/) | 宿主机纯 Java 自测：[DesktopLogicTest.java](app/test/DesktopLogicTest.java)（`.desktop` 解析、软链防越界/防环、启动脚本/窗口匹配、X11 keysym 与 wire 报文编码）、[DbusCodecTest.java](app/test/DbusCodecTest.java)（D-Bus 编解码）、[MirrorLogicTest.java](app/test/MirrorLogicTest.java)（Nix 镜像优先级与频道 URL、`nix.conf`、额外二进制缓存、D-Bus 去自引用、GZIP 魔数、共享 `/nix` 路径映射、底座安装命令、`flake.nix` 模板状态判定与客体 Turnip ELF 校验）、[NixStoreLogicTest.java](app/test/NixStoreLogicTest.java)（单 `rev` 锁定与 `narHash` 编码、流式 `packages.json`/NUR/`nix search` 裁剪与结构化 `meta.platforms` 匹配、TSV 5 级搜索、`dry-run` 与命令构建、自定义源与 `sources`/`manifest`/`installed` JSON 往返与合并） |
| [app/assets/nix/](app/assets/nix/) | 每实例 Nix 图形底座模板（`flake.nix` 与锁定 `nixos-unstable` `39b5f66b` 的 `flake.lock`，支持 `aarch64-linux` / `x86_64-linux`） |
| [app/assets/term/](app/assets/term/) | 离线终端前端资源（`@xterm/xterm` 5.5.0、`addon-fit`、`index.html`） |

---

## 运行环境与共享 Nix 存储

Oronix 采用**三层结构**，避免在 Android 上维护完整 Linux 发行版，同时解决 `musl` / `glibc` 驱动隔离问题：

| 层级 | 载体 | 职责 |
| :--- | :--- | :--- |
| **1. 宿主壳（APK / Bionic）** | Java + JNI + `liblkernel.so` | syscall 拦截、Wayland 合成器、宿主 GPU 呈现、音频、Portal、Xwayland 生命周期、启动期包装、配置/商店与实例管理 UI |
| **2. 冻结底座（Stage-0 + 图形运行时）** | Alpine 3.21.3（~3.6 MB）+ 实例 `/etc/oronix/flake/` | Alpine 仅提供 `sh`/证书/`nix`（2.23.3）/`bash`/`git`/`coreutils`/`xz`/`tar`/`brotli`；`glibc` 侧桌面与图形胶水（`bashInteractive`、`dbus`、`xwayland`、`xwayland-satellite`、`fontconfig`、`glibcLocales`、`xdg-utils`、`gsettings-desktop-schemas`、图标主题、`nix-ld` 与常用基础库、`mesa` + 可选 Turnip、`fonts.conf`）由 Oronix 通过 `nix build --max-jobs 1` 自动安装并独立于用户 profile；就绪后自动将 `/lib/ld-linux-aarch64.so.1`（或 `/lib64/ld-linux-x86-64.so.2`）链至 `nix-ld` 并导出 `NIX_LD`/`NIX_LD_LIBRARY_PATH`（附 `/run/current-system/sw/share/nix-ld` 兜底，供 IDE 扩展等未 patch 二进制使用；旧实例重建底座前继续回退直链 glibc `ld.so`） |
| **3. 应用层（Nix Store）** | 共享 `/nix` + 每实例 `profile` | 仅存放用户安装的软件；新建实例默认复制同一份 `flake.lock`（共享同一 `nixpkgs` `rev` 闭包），同时允许按实例单独修改 `/etc/oronix/flake/flake.nix` 并在实例菜单点击「更新/修复图形底座」 |

- **共享存储与防误删隔离**：所有 Nix 实例将宿主 `files/nix` 绑定至 `:/nix`（并由 `NIX_LOCK` 串行保护迁移、底座安装与 GC）。各实例的 `profile` 与直接 GC root 直接放在共享 `/nix` 内（不经过各实例 `/root` 的间接软链，防止跨实例 GC 误删）：
  - 应用 profile：`/nix/var/nix/profiles/oronix/<id>/profile`（实例内 `/root/.nix-profile` 指向此处）
  - 底座 GC root：`/nix/var/nix/gcroots/oronix/<id>/{runtime,opengl-driver,fonts-conf}`（实例内 `/root/.local/state/oronix/*` 指向此处）
  - 删除/重置实例时自动移除对应 `oronix/<id>` 目录；在 **设置 → 默认配置 → 共享 Nix 存储** 中可按需统计 `/nix` 占用大小或统一执行 `nix-collect-garbage -d`。
- **镜像源、额外二进制缓存与配置**：在 **设置 → 默认配置 → 镜像源**（以及各实例 **实例设置**）中可切换 5 个内置国内镜像（NJU / CERNET / TUNA / BFSU / USTC）、官方上游或自定义镜像，并可在同页添加/启停/编辑 **额外二进制缓存（Attic / Cachix）**（自动写入 `extra-substituters` 与 `extra-trusted-public-keys`，位于末尾 `!include /etc/nix/nix.local.conf` 之前）；自动生成 `/etc/nix/nix.conf`（所选镜像 `?priority=10`、`cache.nixos.org?priority=40`、`stalled-download-timeout = 20`、`download-attempts = 3`、`narinfo-cache-negative-ttl = 60`）；下载请求默认发送非浏览器 `User-Agent: Oronix/0.2.0` 与 `Accept: */*`（可自定义），引导包缓存校验 GZIP 魔数。启动/同步时还会自动生成去自引用的 `/etc/dbus-1/session.conf`、回退 `/etc/fonts/oronix-fonts.conf` 与 `/etc/profile.d/zz-oronix-nix.sh`。默认绑定挂载为 `/storage/emulated/0:/mnt/sdcard` 与 `/system/fonts:/usr/share/fonts/android`。

> 已在 OPD2413（`SM8750P` / Android 16 / `untrusted_app`）真机验证：双 Nix 实例同时运行（`DISPLAY=:0` / `:1`，`wl=true pa=true portal=true xwl=true`）、共享同一份 `mesa-26.3.2` store path、各自 `profile` 与 GC root 隔离；`kitty`、`vscode`、`zed`、`ghidra`、`musescore`、`wps` 等桌面应用及 `gcc`/`git`/`python`/`nodejs`/`go`/`rust`/`tmux`/`neovim`/`openssh` 与 Nix flake/`nix shell`/`nix develop` 均已验证。

---

## 同机三方性能对比

测试环境：**OPD2413**（`SM8750P` / Android 16 / SDK 36 / Linux `6.6.118` / `aarch64` / SELinux Enforcing），四组共享同一份 `archarm` rootfs，对比 Termux `proot 5.1.107.105`（`seccomp` 开启与关闭）。数据采集于 `adb shell` 单次未锁频运行（基于提交 `514acc9` 实测的历史 `lkernel` 引擎基线）。

| 测试项 | `native chroot` | **`lkernel`** | Termux `proot` (seccomp) | Termux `proot` (no-seccomp) | `lkernel` vs `proot(seccomp)` | `lkernel` vs 原生 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `getpid` × 200k | 36.4 ms | **38.0 ms** | 45.8 ms | 35,798.7 ms | **1.2×**（比无 seccomp 快 942×） | 1.04× |
| `pipe` r/w × 100k | 51.5 ms | **42.4 ms** | 52.9 ms | 37,236.7 ms | **1.2×**（比无 seccomp 快 878×） | 0.82×\* |
| `access` 路径 × 20k | 13.0 ms | **112.3 ms** | 3,092.2 ms | 4,738.7 ms | **27.5×** | 8.6× |
| `open+close` × 10k | 16.0 ms | **73.9 ms** | 1,610.1 ms | 4,587.1 ms | **21.8×** | 4.6× |
| `/bin/true` 启动 × 200 | 410.6 ms | **613.7 ms** | 1,139.2 ms | 3,090.4 ms | **1.86×** | 1.49× |
| `git status`（500 文件）× 20 | 212.9 ms | **304.5 ms** | 3,850.1 ms | 3,477.8 ms | **12.6×** | 1.43× |
| `gcc -O2` × 5 | 4,450.5 ms | **4,536.2 ms** | 6,318.0 ms | 8,663.0 ms | **1.39×** | **1.02×** |
| `python3` 启动导入 × 10 | 406.8 ms | **371.1 ms** | 1,471.7 ms | 3,555.7 ms | **3.97×** | 0.91×\* |

\* 略快于 `native chroot` 属于单次未锁频场景下移动 SoC 睿频与页缓存波动。

---

## 免 Gradle 构建与安装

### 环境要求

- **仅构建/测试宿主 `lkernel`**：`gcc`（支持 `-static-pie`）、`readelf`（binutils）、`make`；`make test` 当前要求 `x86_64` glibc 宿主机。
- **构建双架构 Android APK**：
  - JDK（`Makefile` 默认搜索 `/nix/store/*-openjdk-21*`，编译目标 `--release 11`）
  - Android SDK：`ndk-bundle`（含 `aarch64-linux-android26-clang`、`x86_64-linux-android26-clang`）、`build-tools`（`d8`、`aapt2`、`zipalign`、`apksigner`）、`platforms/android-*/android.jar`

### 构建命令

[Makefile](Makefile) 默认尝试自动探测 `/nix/store` 下的 SDK 与 JDK；在非 Nix Linux 上通过环境变量显式指定即可：

```bash
# 1. 编译宿主 lkernel 并运行回归测试（x86_64 glibc）
make test

# 2. 仅编译双架构 Android 原生二进制（build/jni/{arm64-v8a,x86_64}/*.so）
make android-bins

# 3. 打包并签名双架构 APK（产出 build/oronix.apk，首次会自动生成 ~/.android/debug.keystore）
#    可选传入 TURNIP_ANDROID_SO=/path/to/libvulkan_freedreno.so 预置内置宿主 Turnip（不传约 1.1 MB，可在应用内下载或导入）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
# 可选覆写：BUILD_TOOLS=... ANDROID_JAR=... KEYSTORE=... TURNIP_ANDROID_SO=...

# 4. 安装到设备
adb install -r build/oronix.apk

# 5. 清理产物
make clean
```

### 独立 CLI 用法

```bash
./lkernel [--no-fake-root] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

示例：

```bash
./lkernel -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/nix-rootfs /bin/bash -l
```

### Android 12+ 子进程（幽灵进程）限制

Android 12+ 默认开启幽灵进程监控（`max_phantom_processes=32`），`liblkernel.so` 派生的子进程会计入其中；并发编译或多开守护进程时可能被 `SIGKILL`。可在系统**开发者选项**中开启**停用子进程限制**，或通过 ADB 执行：

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

---

## Linux GUI（Wayland + Turnip + Zink）

启动会话后，`LinuxService` 会自动拉起内置无根 Wayland 服务端并注入 `XDG_RUNTIME_DIR=/run/user/0`、`WAYLAND_DISPLAY=wayland-0`；无需桌面环境即可直接运行原生 Wayland 软件（如 `foot`、`vkcube`、`glmark2-wayland` 等）。每个顶层窗口对应一个独立 Android 任务卡，可直接参与系统最近任务、分屏与浮窗。

- **输入与交互**：手指/触控默认走原生 `wl_touch`，对未绑定 `wl_touch` 的客户端（如 Zed/GPUI）自动模拟 `wl_pointer`（单击/长按右键/双击拖动/滑屏滚轮）；鼠标/触控板走 `wl_pointer`，键盘内置只读密封的最小 US XKB keymap；Wayland 客户端支持 `zwp_text_input_v3`（中文 IME 自动弹出/隐藏、软键盘避让、`delete_surrounding_text` 字节换算；默认已挂载系统 `/system/fonts` 并写入 `fonts.conf`，`sans-serif`/`serif`/`monospace` 强绑定避免 `zh_CN` 误选韩文或非等宽字体，也可按需安装 `noto-fonts-cjk-sans` 等字体）；Xwayland 客户端可在手动弹出软键盘时经 [X11ImeBridge.java](app/java/today/honkai/oronix/X11ImeBridge.java) 提交中文/Unicode 文本；支持 `wl_data_device_manager` 与 `ext_data_control_manager_v1` 双向剪贴板（宿主仅桥接纯 UTF-8 文本，客体间支持任意 MIME）、非抢焦 `xdg_popup`（grabbed 菜单支持返回键/Android 13+ 手势返回与点外关闭；未 grab 对话框切后台保留、点击被遮挡弹窗可置顶）以及 `wl_subcompositor`（子 `ASurfaceControl`，含 `sync`/`desync`、`place_above`/`place_below` 与 `wp_viewporter` 缩放）。
- **显示**：通过 `wp_fractional_scale_v1` + `wp_viewporter` 下发精确 `density × 120` 缩放因子，自动向窗口/Surface 请求当前分辨率下的最高刷新率（OPD2413 实测由 60 Hz 切至 120.0 Hz，ColorOS 16 将普通应用渲染上限钳制在 120 Hz）；可在 **设置** 中调节 **窗口状态栏**（仅横屏隐藏 / 始终隐藏 / 始终显示，下拉临时显示，分屏时保持显示）与 **屏幕挖孔避让**（始终避让 / 按单边深度 `dp` 阈值忽略 / 始终铺满，并提示当前方向检测到的挖孔深度，API 30+ 支持精确按边 `dp` 阈值，修改立即生效于已打开窗口）。

### Turnip 驱动下载与加载（高通 Adreno 免 Root KGSL）

Android `untrusted_app` 沙盒无法访问 `/dev/dri/renderD128`，但可直接读写 `/dev/kgsl-3d0`。因为 Android 16 系统 `vulkan.adreno.so` 运行时未暴露 `VK_EXT_external_memory_dma_buf`，本仓库采用**双侧 Mesa Turnip** 方案（仓库不提交第三方驱动二进制）：

1. **应用内在线下载 / 更新或自定义导入（推荐）**：在 **设置 → 默认配置 → 宿主 Turnip 驱动（Android） / 客体 Turnip 驱动（共享）** 或单实例 **实例设置 → 客体 Turnip 驱动（此实例）** 进入独立驱动管理页（[TurnipActivity.java](app/java/today/honkai/oronix/TurnipActivity.java)）：
   - **在线源**：直接拉取 [The412Banner/Banners-Turnip](https://github.com/The412Banner/Banners-Turnip/releases)（Mesa `main` 自动构建，未经真机逐一测试），按当前侧自动过滤匹配包（宿主为 Android Bionic `Turnip-*.zip`，客体为 Linux glibc `Turnip-*-Linux.zip`，已排除 `*-Wayland.zip` 与调试符号），按设备 GPU（`GL_RENDERER`）与 SoC 自动高亮/默认推荐匹配变体（如 `Standard` 对应 Adreno 6xx/7xx、`A8xx` 对应 Adreno 8xx / 骁龙 8 Elite、`710-720-Test` 对应 Adreno 710/720/722 等），支持 10 分钟双侧共享缓存、同变体更新检测、宿主/客体 **一键同步对齐**、右上角及失败页快捷配置 **HTTP 代理与 GitHub 镜像前缀**（`<前缀>/https://...`，发布列表失败自动回退直连）、可取消下载及 SHA-256 校验。
   - **自定义导入**：通过系统文件选择器直接选择本地 **`.so` 或 `.zip`**（自动按魔数识别并读取 `meta.json` 解压），统一校验 `aarch64` `ET_DYN` 并拦截 Bionic / glibc 互选误导入。
   - **宿主加载与熔断**：写入 `files/turnip-host/libvulkan_freedreno.so`（`0444`），优先于 APK 内置驱动；每次 `dlopen` / 初始化前同步落盘 `pending` 标记，若加载失败或原生崩溃，下次启动自动熔断并回退（可在驱动管理页重置熔断或移除）。
   - **客体生效**：共享写入 `files/turnip/libvulkan_freedreno.so`，单实例写入 `/opt/turnip/libvulkan_freedreno.so`（亦支持手动放置 `/opt/turnip/freedreno_icd.aarch64.json`）。导入、更新或移除后在实例菜单点击 **「更新/修复图形底座」**（或新建实例），`flake.nix` 会自动以 `stdenvNoCC` + `autoPatchelfHook` 修补依赖并生成 `/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json`（与 `mesa` 合并）。
2. **可选预置内置宿主 Turnip 构建 APK**（作为无导入驱动或熔断时的兜底）：
   ```bash
   make apk TURNIP_ANDROID_SO=/path/to/android/libvulkan_freedreno.so
   adb install -r build/oronix.apk
   ```

### Zink（OpenGL 4.6 / GLES 3.2 硬件加速）

每次启动或保存设置时，`Distro.syncRuntimeConfig` 会恢复 `/run/opengl-driver -> /root/.local/state/oronix/opengl-driver` 并自动生成 `/etc/profile.d/oronix-gpu.sh`：

- `Vulkan ICD JSON` 留空时优先探测 `/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json`（回退 `/opt/turnip/freedreno_icd.aarch64.json`，也可手动指定）并导出 `VK_DRIVER_FILES`。
- 勾选 **启用 Zink**（默认开启）时按需导出 `__EGL_VENDOR_LIBRARY_FILENAMES`、`LIBGL_DRIVERS_PATH`、`MESA_LOADER_DRIVER_OVERRIDE=zink` 与 `GALLIUM_DRIVER=zink`；当宿主 Turnip 就绪时，`LinuxService` 会将 `libzinkkopper.so` 绑定至 `/run/user/0/libzinkkopper.so` 并全局加入 `LD_PRELOAD`（Alpine `musl` 进程透明透传，`glibc` `nixpkgs` 应用直走 Kopper Vulkan WSI + `dma-buf`）。
- 若需测试软件渲染或排查兼容问题，可在全局或实例设置中关闭 **启用 Zink**（重启实例生效）。

```bash
# Nix 示例：图形底座已自动包含 Mesa/Zink、dbus、Xwayland 与 xwayland-satellite
# 临时运行图形测试工具（或使用 nix profile install 安装到当前实例 profile）：
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
nix profile install nixpkgs#foot
```

> OPD2413（`SM8750P` / Adreno 830 / Android 16 / Turnip `v27.0.0-20261215-A8xx` / Mesa `26.3.1`）真机实测：`vkcube --wsi wayland` 走 UBWC + 异步 `sync_fd`，稳态帧间隔 `8.3 ms`（`120.0 Hz`）；`glmark2-wayland -b terrain --size 1920x1080` 由无垫片 `wl_shm` 读回的 **51 FPS** 提升至线性同步 Kopper **113 FPS**，开启 UBWC + 异步 `sync_fd` 后达 **310 FPS**（`glmark2-es2-wayland` **268 FPS**，`build 800×600` **341 FPS**）；`foot` 通过 `wp_fractional_scale_v1`（`315/120 = 2.625×`）+ `wp_viewporter` 原生输出 `3392×2294`。

### 兼容性开关与沙盒安全说明

在**设置 → 兼容性与安全**中提供两个**显式且默认开启**的独立开关（均支持在「实例设置」与「单个应用 → 编辑启动参数与环境」中单独关闭或覆盖）：

1. **禁用 Glycin 图片沙盒**（写入 `/etc/profile.d/oronix-compat.sh` 与启动脚本：`GLYCIN_DISABLE_SANDBOX=i-know-the-risks`）
   - **原因**：`gdk-pixbuf2 2.44+` 使用 `glycin` 调用 `bwrap` 解码图标与图片；免 Root Android 的 `untrusted_app` SELinux 策略拒绝读取 `/proc/sys/kernel/overflowuid` 且禁止 `CLONE_NEWUSER`，而 `glycin 2.2.6` 未将该报错纳入自动回退白名单，导致 GTK4/Firefox 加载图标失败。
   - **影响**：跳过 `bwrap` 探测后解码器仍在独立子进程运行（主力 `glycin-image-rs` 为 Rust）。因免 Root 下 `bwrap` 本就不可用，增量风险较低。
2. **禁用浏览器 / Electron 内置沙盒**（Firefox 系 `MOZ_DISABLE_{CONTENT,RDD,GMP,SOCKET_PROCESS,UTILITY,GPU}_SANDBOX=1` 与 Electron 系 `ELECTRON_DISABLE_SANDBOX=1` 会同步写入 `/etc/profile.d/oronix-compat.sh` 与启动脚本，覆盖从终端/Thunar/D-Bus 拉起的应用，按应用关闭时会显式 `unset`；命中白名单或自动探测到的 Electron / Chromium 系还会在启动器追加 `--no-sandbox`）
   - **原因**：`lkernel` 与客体进程共享同一套 Linux `seccomp` 与每进程唯一的 `SIGSYS` 处理器，浏览器/Electron 的嵌套沙盒会与 `lkernel` 冲突导致子进程崩溃。
   - **⚠️ 安全风险**：所有进程仍受外层 Android `untrusted_app` 沙盒约束（无法直接读取其他 App 私有数据或获取 Root），但**关闭应用内沙盒后，一旦恶意网页或扩展攻破渲染/解码进程，攻击者将拥有整个 `today.honkai.oronix` 应用的权限**（可读写所有已装实例的 rootfs、SSH/Git 凭据，以及通过 Wayland 读写剪贴板）。**开启此开关时强烈建议不要授予「全部文件访问权限」（`MANAGE_EXTERNAL_STORAGE`），或在对应实例的绑定挂载中填 `# none`（仅按需挂载单个工作目录）；日常公网上网请优先使用 Android 原生浏览器。**

> 提示：启动器还会为内置白名单及自动探测到的 Electron/Chromium 应用（扫描 `#!` 包装脚本与同目录特征文件，跳过 `makeBinaryWrapper` ELF 包装器；可在单个应用 **编辑显示与启动设置 → 启动配方** 中手动切换 `自动 / 禁用 / Electron / Firefox / Zed / X11`，即时预览最终脚本）追加 `--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3`（配置 Vulkan ICD 时附加 `--use-gl=angle --use-angle=vulkan`，若显式指定 `--ozone-platform=x11` 或 `ELECTRON_OZONE_PLATFORM_HINT=x11` 则跳过并移除 Zink 覆写；开启 `fake-root` 时为 VS Code 系追加 `--user-data-dir=/root/.config/Code`；Paseo 桌面端会将其余参数透传给 CLI 解析器，因此命令行仅保留 `--no-sandbox`，Wayland/IME/ANGLE 开关改经 `PASEO_ELECTRON_FLAGS` 传递）、为 Zed 追加 `--foreground` 与 `ZED_ALLOW_ROOT=true`、为 X11 配方（WPS 系列或手动指定 `X11`）强制导出 `GDK_BACKEND=x11`/`QT_QPA_PLATFORM=xcb`/`MU_QT_QPA_PLATFORM=xcb`/`SDL_VIDEODRIVER=x11`/`MOZ_ENABLE_WAYLAND=0`/`ELECTRON_OZONE_PLATFORM_HINT=x11` 并移除 Zink 与 `libzinkkopper.so` 覆写（显式设置 X11 环境变量时同样移除 Zink 覆写）。启动失败过渡页的错误框支持滚动并自动定位到底部以显示末尾报错。ColorOS / MIUI 等 ROM 若拦截「固定到桌面」，请在系统设置 → 应用权限中允许 Oronix「创建桌面快捷方式」。

---

## 已知限制与待办

### 后台保活（暂缓，按需再做）

即使已开启「停用子进程限制」，长期后台运行仍存在 2 个与幽灵进程无关的被杀来源（[LinuxService.java](app/java/today/honkai/oronix/LinuxService.java) 与 [AndroidManifest.xml](app/AndroidManifest.xml) 已切换为 `foregroundServiceType="specialUse"`，不再受 `dataSync` 6 小时配额限制）：

1. **电池优化 / OEM 后台冻结（如 ColorOS）**：若未将 `today.honkai.oronix` 加入电池优化白名单，切后台久了可能被系统 Doze 或 ROM 墓碑机制冻结/杀掉父进程（连带终止子进程）。需要时可执行 `adb shell dumpsys deviceidle whitelist +today.honkai.oronix`，并在系统电池设置中允许完全后台行为。
2. **`lmkd` 内存不足**：物理内存吃紧时，系统仍会按进程优先级 `SIGKILL`。

### 其他限制与后续方向

- **引擎功能**：`-b` 绑定挂载上限为 16 条；未实现 `execveat(AT_EMPTY_PATH)`；当 Android SELinux 对 `/proc/{stat,uptime,loadavg,vmstat,net/dev,diskstats}` 返回 `EACCES` 时，`lkernel` 会回退为按真实核数与 `CLOCK_BOOTTIME` 合成的内存只读 fd，对只读枚举被拒的 `/sys` 目录回退为空 `rootfs/sys` 目录、对 `stat` 被拒的 `/sys/*` 映射为 `ENOENT`（使 `htop`/`btop` 等可正常启动，但免 Root 下整机 CPU 占用/负载/I/O 与温度传感器仍不可读，且 `hidepid=invisible` 仅展示同 UID 进程）；用户态 SysV `shm*`/`sem*`（固定 128 容量等）与 `AF_NETLINK` `RTM_GETLINK` 回退的边缘限制见 [lkernel.c](lkernel.c) / [lkernel_sysv.c](lkernel_sysv.c) / [lkernel_dispatch.c](lkernel_dispatch.c) 的 `shortcut:` 注释。
- **会话管理**：停止实例时会通过 `PtyBridge.killInstanceProcesses` 匹配该实例 `rootfs` 与 `rtDir` 清理孤儿进程，不影响其他运行中实例（见 `ptybridge.c` 中 `shortcut:` 注释）；子进程自行退出后界面暂未自动刷新。
- **Nix 版本、模板与 GC 边界**：Stage-0 基于 Alpine 3.21（Nix 2.23.3）；如需更新版本可将镜像源切至 Alpine `v3.23` 或 `edge`。共享 `/nix` 仅保护由 Oronix 钉在 `/nix/var/nix/{profiles,gcroots}/oronix/<id>/` 下的路径，用户在终端手动 `nix build -o /root/result` 产生的间接 root 无法跨实例保护。APK 更新内嵌 `flake.nix` 时，未修改过的旧实例会自动同步模板并在详情页提示重建图形底座，已自定义的 `flake.nix` 会保留并弹出更新提示；Turnip `.so` 同步按 SHA-256 摘要比对。
- **软件商店**：可在实例详情页打开内置图形化 Nix 软件商店（[StoreActivity.java](app/java/today/honkai/oronix/StoreActivity.java)，记住上次选中的源），并在 **设置 → 默认配置 → 软件源**（[SourcesActivity.java](app/java/today/honkai/oronix/SourcesActivity.java)，与 **镜像源** 并列；商店内可快捷跳转）统一管理内置 `nixos-unstable`（单 `rev` 锁定，初始复用 `flake.lock`，仅手动更新时推进）与任意自定义 Flake 源（如各类个人/社区 NUR 仓库；源表单支持可选关联或新建全局 **额外二进制缓存**，折叠高级的 `indexUrl` / `attrStripPrefix` 项，变更源地址时自动清空旧索引，删除源时默认保留缓存并在无其他源引用时提供可勾选清理，且严格不覆写 `manual` 实例的 `nix.conf`）。支持 `--refresh` 强制拉取最新 Flake `rev`、每源保留最近 10 条历史版本（仅钉住当前激活 `rev` 的 GC root，未 GC 前离线秒回滚，已 GC 的远端 Flake 支持按 `lockedUrl` 联网重拉，已 GC 的 `nixos-unstable` 置灰；GC 后自动清理孤立 TSV 索引）、客体 `brotli -dc` / HTTP JSON 流式裁剪与 `nix search --json` 回退（按标准化属性名去重且 `packages.<sys>` 优先于 `legacyPackages.<sys>`；注意 `nix search --json` 不含 `meta`，Flake 扫描源在点击检测时校验架构与 `unfree`）、结构化 `meta.platforms` 匹配与 5 级排序搜索、`nix build --dry-run` 缓存校验（`nixos-unstable` 走两段探测屏蔽 `extra-substituters` 避免不可达缓存拖慢主镜像；已启用额外缓存的自定义 Flake 源直接跳过第一段）、`--max-jobs 0` 默认零编译装卸、`unfree` 放行与本地构建白名单（弹窗列出待构建 `.drv` 清单确认后 `--max-jobs 1`）、「已安装」页离线版本比对（版本号变化高亮 `更新/切换 → 版本`，同版本不同 `rev` 标记 `源已变`，点详情手动单包升级）与单包历史版本降级（`installed.json` 记录最近 5 次历史并与 `profile-*-link` 旧代次合并，兼容外部/手动包，未 GC 前离线秒回退，已 GC 的远端 Flake 可经 `dry-run` 从缓存重拉）、多输出包合并为单条 profile 记录并扫描全部输出 `.desktop`，以及一键 GC；对 `*-fhs` / `*-fhsenv` 包显示 `FHS` 徽标与 `bubblewrap`/`CLONE_NEWUSER` 不可用提示，并在本地索引存在对应普通版时提供一键改选。待扩展：按需 CI 预索引与直连 NAR 拉取。
- **硬件加速覆盖**：GPU 硬件加速目前仅支持高通 Adreno（`/dev/kgsl-3d0`）；天玑（Mali）/ 麒麟等设备当前走 `wl_shm` CPU 软渲染。
- **测试覆盖**：[test.sh](test.sh) 仅覆盖 `x86_64` glibc 宿主机，尚未配置 GitHub Actions 自动构建。
- **Portal / 音频**：`OpenURI` 仅支持 URI scheme（`http`/`https`/`mailto`/`tel`），不支持本地文件/目录 Unix FD 传递；SAF `OpenFile` 为只读快照、`SaveFile` 在 `CLOSE_WRITE`/`MOVED_TO` 写回；[pabridge.c](app/jni/pabridge.c) 仅支持播放（不支持录音）。
- **GUI 待补齐**：`xwayland-satellite` 当前不透传 `_NET_WM_STATE_MODAL`；X11 中文输入桥仅在手动弹出软键盘提交时工作（无自动弹出、无行内候选 preedit、每批切换 keymap 需约 50 ms 同步）；拖放（`wl_data_device.start_drag` 立即取消）、`primary_selection` 与触控模拟滚轮惯性/捏合缩放尚未实现；`wl_subsurface` 渲染依赖 API 29+ `ASurfaceControl`（API 26–28 仅回退主/弹窗 `wl_shm`）；宿主剪贴板仅同步纯 UTF-8 文本（上限 1 MiB）且不支持 `set_selection` 清空回写系统；目标 `AHardwareBuffer` 为兼容占位 `libhardware.so` 下的线性布局仍带 `CPU_READ_OFTEN`（客体渲染缓冲已启用 UBWC），仅支持单平面 `dmabuf` 与 `create_immed`；`vulkaninfo` 会因主动启用 `VK_KHR_display` 被 Turnip KGSL 拒绝；关闭 Zink 切换尚未完整回归。
