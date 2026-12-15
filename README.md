# LGD — Linux Gui on anDroid (`wmdroid`)

在普通未 Root 的 Android 设备上直接运行未修改的 Linux 用户态程序与原生 Wayland 图形应用（支持 `arm64-v8a` / `x86_64`）：

- **免 Root、免 Termux、免 `proot`/`ptrace`、免虚拟机**，直接复用宿主机 Linux 内核。
- **多实例与图形应用启动器**：支持同时创建与运行多个 Linux 实例（Arch Linux ARM / Ubuntu / Alpine / Nix / 自定义 `.tar.gz`），缓存镜像复用；自动扫描实例内 `.desktop` 与 Nix profile 应用（含 rootfs 内软链解析与 PNG/SVG 图标缓存），支持**固定到桌面**、防 Android 14+ BAL 冷启动过渡页、应用启动参数与环境变量定制，以及集中日志查看（应用 / Wayland / 事件）与独立离线终端。
- **单文件引擎**：[lkernel.c](lkernel.c)（约 2,822 行）编译为零 `libc` 依赖的 freestanding `static-pie`（无重定位、无 `PT_INTERP`），无需外部 tracer 进程。
- **无根 Wayland GUI + GPU 硬件加速**：内置零第三方依赖的纯 C Wayland 合成器（多实例共享），将每个 `xdg_toplevel` 1:1 映射为独立 Android 多任务 `WaylandActivity`（遵循系统分屏/浮窗/最近任务并同步应用图标），支持 `xdg_popup`（非抢焦 `PopupWindow`）、`wl_subcompositor`（子 `ASurfaceControl`）、`wl_data_device_manager` 与 `ext_data_control_manager_v1`（双向剪贴板，免 `wl-clipboard` 闪窗）、`zwp_text_input_v3`（中文 IME / 软键盘自动避让）、`wp_fractional_scale_v1`、`wp_viewporter`、原生 `wl_touch`、120/144 Hz 高刷请求，以及免 Root 高通 Adreno KGSL **Mesa Turnip（Vulkan 1.4）+ Zink（OpenGL 4.6 / GLES 3.2）** 零拷贝渲染（`zwp_linux_dmabuf_v1` + UBWC + 异步 `sync_fd` + `ASurfaceControl`）。
- **超轻量双架构 APK**：免 Gradle 构建（纯 Java 11 + `aapt2` 原生矢量图标，零 AndroidX/Compose 依赖）；可选通过 `TURNIP_ANDROID_SO` 打包宿主 Turnip 驱动（不传则静默降级为纯 `wl_shm` + `ASurfaceControl`）。

> 说明：当前仓库目录名为 `wmdroid`，Android 应用包名为 **`today.honkai.lgd`**（显示名 **`LGD`**，全称 *Linux Gui on anDroid*）。此前旧包名 `dev.archdroid` 的数据目录相互独立，不会自动覆盖；同目录内旧版 `files/distros/<id>` 结构会在启动时自动无损迁移至 `instances.json`。

---

## 架构

```text
MainActivity (WebView + 离线 xterm.js 5.5.0 + 扩展键栏)
        │  http://127.0.0.1:<随机端口> + WebSocket (随机 128-bit token)
        ▼
LinuxService (前台服务) ──► TermServer (本地 HTTP/RFC 6455 WS 桥)
        │               └──► WaylandServer / libwlbridge.so (无根 Wayland 服务端)
        │                       ├─ wl_shm ──► ANativeWindow (WaylandActivity 独立任务卡)
        │                       └─ zwp_linux_dmabuf_v1 (LINEAR/UBWC + 异步 sync_fd)
        │                            └─ 宿主 Turnip (HMI) GPU blit ──► AHB ──► ASurfaceControl
        │  JNI (libptybridge.so) + PTY master/slave + -b <cache>/wl:/run/user/0
        ▼
liblkernel.so (static-pie，无 libc，随 APK extractNativeLibs 解包为可执行文件)
  ├─ 用户态 ELF64 加载器：映射主程序与 PT_INTERP、解析 #! shebang、同进程替换镜像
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
  │    更新 auxv AT_*ID、SO_PEERCRED 伪装为 0
  └─ Android 沙盒兼容：多线程 execve 清理同组线程 (dethread_siblings)、TCGETS2 → TCGETS 回退、
       linkat 被拒回退复制、/proc/self/ns 遇 EACCES 回退 /dev/null、/dev/pts/* chmod 遇 EACCES 返回 0、
       Zygote seccomp 拦截转发 (accept → accept4、x86_64 pause → ppoll，静默 io_uring / fanotify)
```

### 目录结构

| 路径 | 职责 |
| :--- | :--- |
| [lkernel.c](lkernel.c) | 核心用户态 ELF64 加载器、路径虚拟化与选择性 `seccomp-bpf` 运行时（支持 Linux 独立运行与 Android `liblkernel.so`） |
| [Makefile](Makefile) | 免 Gradle 构建：宿主 `lkernel`、双架构 `android-bins`（含 16 KiB 页对齐与零重定位校验）、`apk` 打包签名 |
| [test.sh](test.sh) | `x86_64` 宿主机 glibc 回归测试（路径/符号链接、`SO_PEERCRED`、虚拟凭据降权、多线程直 `execv`、`-b` 挂载、微基准） |
| [app/AndroidManifest.xml](app/AndroidManifest.xml) | 清单（`minSdk=26`、`targetSdk=35`、`extractNativeLibs="true"`） |
| [app/jni/ptybridge.c](app/jni/ptybridge.c) | JNI PTY 桥：创建伪终端、`setsid`、关闭多余 FD、清空 Zygote 信号掩码、注入 `XDG_RUNTIME_DIR`/`WAYLAND_DISPLAY` 并 `execv(liblkernel.so, ...)` |
| [app/jni/wlbridge.c](app/jni/wlbridge.c) | 零依赖纯 C 无根 Wayland 服务端（`wl_compositor` v4、`wl_shm`、`xdg_wm_base` v2 含 `xdg_popup`/`xdg_positioner`、`wl_subcompositor` v1、`wl_data_device_manager` v3 异步剪贴板、`zwp_text_input_manager_v3` v1、`wl_seat` v5 含原生 `wl_touch` 与只读密封 XKB keymap、`wl_output` v3、`zxdg_decoration_manager_v1` SSD、`zwp_linux_dmabuf_v1` v3、`wp_fractional_scale_v1`、`wp_viewporter`） |
| [app/jni/wlgpu.h](app/jni/wlgpu.h) / [wlgpu.c](app/jni/wlgpu.c) | 宿主 GPU 与 `ASurfaceControl` 图层呈现器：无 Turnip 时亦可在 API 29+ 上将 `wl_shm` 与 `wl_subsurface` 通过池化 `AHardwareBuffer` 直出 `ASurfaceControl`；加载 `libvulkan_freedreno.so`（HMI）后导入 `dma-buf`（`LINEAR` / 高通 `UBWC`），通过 4 缓冲 `AHardwareBuffer` 与异步 `sync_fd` 零 CPU 等待呈现 |
| [app/jni/hwstub.c](app/jni/hwstub.c) | 极简 `libhardware.so` 占位（`hw_get_module` 返回 `-ENOENT`），仅在传入 `TURNIP_ANDROID_SO` 时打包，使宿主 Turnip 可在 `untrusted_app` 命名空间直接 `dlopen` |
| [app/jni/zinkkopper.c](app/jni/zinkkopper.c) | 3.9 KB 零 `DT_NEEDED` `LD_PRELOAD` 垫片（按需绑定至 `/run/user/0/libzinkkopper.so`）：仅在无 `/dev/dri/renderD128` 且 `libEGL_mesa` 调用 `eglInitialize` 时返回 `LIBGL_ALWAYS_SOFTWARE=1`，避免 Mesa 清除 `Options.Zink` 回退到 `wl_shm` 读回，从而直走 Kopper Vulkan WSI 零拷贝 |
| [app/java/today/honkai/lgd/](app/java/today/honkai/lgd/) | Android 应用层：`MainActivity`（主页/镜像/设置）、`InstanceDetailActivity`（实例详情与应用列表）、`ShortcutLaunchActivity`（防 BAL 冷启动与桌面快捷方式入口，仅接受 `instanceId` + `appKey`）、`TerminalActivity`（离线 `xterm.js`）、`LogActivity`、`LinuxService`（多实例前台服务）、`WaylandServer` / `WaylandActivity`、`Instance` / `InstanceStore`、`Distro`、`AppCatalog` / `DesktopLogic`、`AppLogStore`、`UiKit`、`TermServer`、`TarGzExtractor` |
| [app/res/](app/res/) | 免 Gradle 原生资源：自适应启动图标、矢量图标与浅色/深色主题样式 |
| [app/test/DesktopLogicTest.java](app/test/DesktopLogicTest.java) | `.desktop` 解析、rootfs 软链防越界/防环与启动脚本 wrap 的宿主机自测 |
| [app/assets/term/](app/assets/term/) | 离线终端前端资源（`@xterm/xterm` 5.5.0、`addon-fit`、`index.html`） |

---

## 内置发行版

在 App **设置 → 默认配置**（以及各实例的 **实例设置**）中可切换镜像源（清华 TUNA / BFSU / 官方）、设置 HTTP 代理、以及编辑绑定挂载（默认 `/storage/emulated/0:/mnt/sdcard`）。

| 发行版 | 支持 ABI | 默认 Shell | 说明 |
| :--- | :--- | :--- | :--- |
| Alpine Linux 3.21 | `arm64-v8a`、`x86_64` | `/bin/sh` | `alpine-minirootfs-3.21.3`（~3.5–3.8 MB） |
| Ubuntu 24.04 Base | `arm64-v8a`、`x86_64` | `/bin/bash` | 自动写入 `APT::Sandbox::User "root";`（~30 MB） |
| Arch Linux ARM | `arm64-v8a` | `/bin/bash` | 自动启用 `DisableSandbox`、注释 `DownloadUser`/`CheckSpace`（~830 MB） |
| Nix (Alpine + Nix) | `arm64-v8a`、`x86_64` | `/bin/bash` | 基于 Alpine 3.21 自动 `apk add nix`（Nix 2.23.3），单用户 `nix.conf`（开启 flakes、关闭 `sandbox`/`filter-syscalls`/`auto-optimise-store`），设置 `GC_NPROCS` |

> 已在 OPD2413（`SM8750P` / Android 16 / `untrusted_app`）真机验证通过：`gcc 16.1`、`git 2.56`、`python 3.14` + `venv`/`pip`、`nodejs 26` + `esbuild` + `tsc 7.0.2`（200/200）、`go 1.27.5`（含 cgo）、`rust 1.100.1` + `cargo`（`serde` proc-macro）、`tmux 3.8a`、`neovim 0.13.0`、`openssh 10.4` `sshd`/`ssh`（含 `-tt` PTY）、以及 Nix 本地/远程 flake、`nix shell`/`nix develop`（`nixos-26.05`）。

---

## 同机三方性能对比

测试环境：**OPD2413**（`SM8750P` / Android 16 / SDK 36 / Linux `6.6.118` / `aarch64` / SELinux Enforcing），四组共享同一份 `archarm` rootfs，对比 Termux `proot 5.1.107.105`（`seccomp` 开启与关闭）。数据采集于 `adb shell` 单次未锁频运行（基于提交 `514acc9` 实测）。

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

# 3. 打包并签名双架构 APK（产出 build/lgd.apk，首次会自动生成 ~/.android/debug.keystore）
#    可选传入 TURNIP_ANDROID_SO=/path/to/libvulkan_freedreno.so 打包宿主 Turnip 驱动（不传仅含极简 wl_shm 路径）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
# 可选覆写：BUILD_TOOLS=... ANDROID_JAR=... KEYSTORE=... TURNIP_ANDROID_SO=...

# 4. 安装到设备
adb install -r build/lgd.apk

# 5. 清理产物
make clean
```

### 独立 CLI 用法

```bash
./lkernel [--no-fake-root] [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

示例：

```bash
./lkernel -b "$HOME/work:/mnt/work" ./work/arch-rootfs /bin/bash -l
```

### Android 12+ 子进程（幽灵进程）限制

Android 12+ 默认开启幽灵进程监控（`max_phantom_processes=32`），`liblkernel.so` 派生的子进程会计入其中；并发编译或多开守护进程时可能被 `SIGKILL`。可在系统**开发者选项**中开启**停用子进程限制**，或通过 ADB 执行：

```bash
adb shell "settings put global settings_enable_monitor_phantom_procs false"
```

---

## Linux GUI（Wayland + Turnip + Zink）

启动会话后，`LinuxService` 会自动拉起内置无根 Wayland 服务端并注入 `XDG_RUNTIME_DIR=/run/user/0`、`WAYLAND_DISPLAY=wayland-0`；无需桌面环境即可直接运行原生 Wayland 软件（如 `foot`、`vkcube`、`glmark2-wayland` 等）。每个顶层窗口对应一个独立 Android 任务卡，可直接参与系统最近任务、分屏与浮窗。

- **输入与交互**：手指/触控走原生 `wl_touch`（支持惯性滚动/多指），鼠标/触控板走 `wl_pointer`，键盘内置只读密封的最小 US XKB keymap；支持 `zwp_text_input_v3`（中文 IME 如小企鹅输入法 `fcitx5-android` 自动弹出/隐藏、软键盘避让、`delete_surrounding_text` 字节换算；显示中文需在客体安装中文字体如 `noto-fonts-cjk`）、`wl_data_device_manager` 双向剪贴板（宿主仅桥接纯 UTF-8 文本，客体间支持任意 MIME）以及非抢焦 `xdg_popup`（右键/下拉与嵌套子菜单，返回键/点外关闭）和 `wl_subcompositor`（子 `ASurfaceControl`，含 `sync`/`desync`、`place_above`/`place_below` 与 `wp_viewporter` 缩放）。
- **显示**：通过 `wp_fractional_scale_v1` + `wp_viewporter` 下发精确 `density × 120` 缩放因子，并自动向窗口/Surface 请求当前分辨率下的最高刷新率（OPD2413 实测由 60 Hz 切至 120.0 Hz，ColorOS 16 将普通应用渲染上限钳制在 120 Hz）。

### Turnip 驱动下载与加载（高通 Adreno 免 Root KGSL）

Android `untrusted_app` 沙盒无法访问 `/dev/dri/renderD128`，但可直接读写 `/dev/kgsl-3d0`。因为 Android 16 系统 `vulkan.adreno.so` 运行时未暴露 `VK_EXT_external_memory_dma_buf`，本仓库采用**双侧 Mesa Turnip** 方案（仓库不提交第三方驱动二进制）：

1. **下载驱动**（以 [The412Banner/Banners-Turnip](https://github.com/The412Banner/Banners-Turnip/releases) 为例；Adreno 830 / 骁龙 8 Elite 选 `A8xx`，Adreno 6xx/7xx 选对应构建）：
   - **宿主 Android（Bionic）**：`Turnip-*-A8xx.zip` → 解压出 `libvulkan_freedreno.so`（不选 `*-Wayland.zip`）。
   - **客体 Linux（glibc ≥ 2.38，适用于 Arch Linux ARM / Ubuntu 24.04）**：`Turnip-*-A8xx-Linux.zip` → 解压出 `libvulkan_freedreno.so`。
2. **构建含宿主 Turnip 的 APK**：
   ```bash
   make apk TURNIP_ANDROID_SO=/path/to/android/libvulkan_freedreno.so
   adb install -r build/lgd.apk
   ```
3. **在客体 Linux rootfs 中放入客体 Turnip**（默认自动探测路径 `/opt/turnip/freedreno_icd.aarch64.json`）：
   ```bash
   mkdir -p /opt/turnip
   # 将 Turnip-*-Linux.zip 中的 libvulkan_freedreno.so 放入 /opt/turnip/ 并 chmod +x
   cat <<'EOF' > /opt/turnip/freedreno_icd.aarch64.json
   {"file_format_version":"1.0.0","ICD":{"library_path":"/opt/turnip/libvulkan_freedreno.so","api_version":"1.4.370"}}
   EOF
   ```

### Zink（OpenGL 4.6 / GLES 3.2 硬件加速）

每次启动或保存设置时，`Distro.syncRuntimeConfig` 会自动生成 `/etc/profile.d/lgd-gpu.sh`：

- `Vulkan ICD JSON` 留空时自动检测 `/opt/turnip/freedreno_icd.aarch64.json`（也可手动指定其他路径）并导出 `VK_DRIVER_FILES`。
- 勾选 **启用 Zink**（默认开启）时导出 `MESA_LOADER_DRIVER_OVERRIDE=zink`、`GALLIUM_DRIVER=zink`；当宿主 Turnip 就绪且客体为 glibc 发行版时，`LinuxService` 会将 `libzinkkopper.so` 单文件绑定至 `/run/user/0/libzinkkopper.so` 并加入 `LD_PRELOAD`，绕过 Mesa 在无 `/dev/dri` 时退回 `wl_shm` CPU 读回的限制，直走 Kopper Vulkan WSI + `dma-buf`。
- 若只需测试软件渲染或排查兼容问题，可在全局或实例设置中关闭 **启用 Zink**（重启实例生效）。*(注：Alpine/Nix 为 musl，无法加载 glibc 版 Turnip。)*

```bash
# Arch Linux ARM 示例：安装 Mesa (含 Zink)、工具与基准
pacman -S mesa mesa-utils vulkan-icd-loader vulkan-tools glmark2 foot ttf-dejavu
# 可选 GUI 应用：pacman -S gtk4 mpv firefox

# 新开登录会话后环境变量已自动生效，直接运行即可：
vkcube --wsi wayland
eglinfo -p wayland -B
es2gears_wayland
glmark2-wayland --size 1920x1080
```

> OPD2413（`SM8750P` / Adreno 830 / Android 16 / Turnip `v27.0.0-20261215-A8xx` / Mesa `26.3.1`）真机实测：`vkcube --wsi wayland` 走 UBWC + 异步 `sync_fd`，稳态帧间隔 `8.3 ms`（`120.0 Hz`）；`glmark2-wayland -b terrain --size 1920x1080` 由无垫片 `wl_shm` 读回的 **51 FPS** 提升至线性同步 Kopper **113 FPS**，开启 UBWC + 异步 `sync_fd` 后达 **310 FPS**（`glmark2-es2-wayland` **268 FPS**，`build 800×600` **341 FPS**）；`foot` 通过 `wp_fractional_scale_v1`（`315/120 = 2.625×`）+ `wp_viewporter` 原生输出 `3392×2294`。

### 兼容性开关与沙盒安全说明

在**设置 → 兼容性与安全**中提供两个**显式且默认开启**的独立开关（均支持在「实例设置」与「单个应用 → 编辑启动参数与环境」中单独关闭或覆盖）：

1. **禁用 Glycin 图片沙盒**（写入 `/etc/profile.d/lgd-compat.sh` 与启动脚本：`GLYCIN_DISABLE_SANDBOX=i-know-the-risks`）
   - **原因**：`gdk-pixbuf2 2.44+` 使用 `glycin` 调用 `bwrap` 解码图标与图片；免 Root Android 的 `untrusted_app` SELinux 策略拒绝读取 `/proc/sys/kernel/overflowuid` 且禁止 `CLONE_NEWUSER`，而 `glycin 2.2.6` 未将该报错纳入自动回退白名单，导致 GTK4/Firefox 加载图标失败。
   - **影响**：跳过 `bwrap` 探测后解码器仍在独立子进程运行（主力 `glycin-image-rs` 为 Rust）。因免 Root 下 `bwrap` 本就不可用，增量风险较低。
2. **禁用浏览器 / Electron 内置沙盒**（仅在启动器匹配 Firefox 系注入 `MOZ_DISABLE_{CONTENT,RDD,GMP,SOCKET_PROCESS,UTILITY,GPU}_SANDBOX=1`，匹配 VS Code / Chromium / Electron 系追加 `--no-sandbox`，**不全局写入 `/etc/profile.d`**）
   - **原因**：`lkernel` 与客体进程共享同一套 Linux `seccomp` 与每进程唯一的 `SIGSYS` 处理器，浏览器/Electron 的嵌套沙盒会与 `lkernel` 冲突导致子进程崩溃。
   - **⚠️ 安全风险**：所有进程仍受外层 Android `untrusted_app` 沙盒约束（无法直接读取其他 App 私有数据或获取 Root），但**关闭应用内沙盒后，一旦恶意网页或扩展攻破渲染/解码进程，攻击者将拥有整个 `today.honkai.lgd` 应用的权限**（可读写所有已装实例的 rootfs、SSH/Git 凭据，以及通过 Wayland 读写剪贴板）。**开启此开关时强烈建议不要授予「全部文件访问权限」（`MANAGE_EXTERNAL_STORAGE`），或在对应实例的绑定挂载中填 `# none`（仅按需挂载单个工作目录）；日常公网上网请优先使用 Android 原生浏览器。**

> 提示：启动器还会为 Electron/VS Code 自动追加 `--ozone-platform=wayland --enable-wayland-ime`（开启 `fake-root` 时为 VS Code 系追加 `--user-data-dir=/root/.config/Code`）。ColorOS / MIUI 等 ROM 若拦截「固定到桌面」，请在系统设置 → 应用权限中允许 LGD「创建桌面快捷方式」。

---

## 已知限制与待办

### 后台保活（暂缓，按需再做）

即使已开启「停用子进程限制」，长期后台运行仍存在另外 3 个与幽灵进程无关的被杀来源：

1. **`dataSync` 前台服务配额**：[LinuxService.java](app/java/today/honkai/lgd/LinuxService.java) 与 [AndroidManifest.xml](app/AndroidManifest.xml) 当前声明为 `foregroundServiceType="dataSync"`。Android 15/16 对其在后台有 6 小时配额，超时会被系统停服；若后续需要长期后台挂机（如常驻 `sshd`），需切换为 `specialUse`。
2. **电池优化 / OEM 后台冻结（如 ColorOS）**：若未将 `today.honkai.lgd` 加入电池优化白名单，切后台久了可能被系统 Doze 或 ROM 墓碑机制冻结/杀掉父进程（连带终止子进程）。需要时可执行 `adb shell dumpsys deviceidle whitelist +today.honkai.lgd`，并在系统电池设置中允许完全后台行为。
3. **`lmkd` 内存不足**：物理内存吃紧时，系统仍会按进程优先级 `SIGKILL`。

### 其他限制与后续方向

- **引擎功能**：`-b` 绑定挂载上限为 16 条；未实现 `execveat(AT_EMPTY_PATH)`、跨进程 SysV SHM 与 `/proc/stat` 伪造。
- **会话管理**：停止会话时仅向主进程组发送信号（`kill(-pid, ...)`），已脱离进程组的孤儿守护进程（如 `tmux`/`gpg-agent`）不会自动清理；子进程自行退出后界面暂未自动刷新回 `Start`。
- **Nix 版本**：内置镜像基于 Alpine 3.21（Nix 2.23.3）；如需更新版本可将镜像源切至 Alpine `v3.23`（2.31.5）或 `edge`（2.36.0）。
- **测试覆盖**：[test.sh](test.sh) 仅覆盖 `x86_64` glibc 宿主机，尚未配置 GitHub Actions 自动构建。
- **GUI 待补齐**：尚未实现 `Xwayland -rootless`、拖放（`wl_data_device.start_drag` 立即取消）与 `primary_selection`；`wl_subsurface` 渲染依赖 API 29+ `ASurfaceControl`（API 26–28 仅回退主/弹窗 `wl_shm`）；宿主剪贴板仅同步纯 UTF-8 文本（上限 1 MiB）且不支持 `set_selection` 清空回写系统；目标 `AHardwareBuffer` 为兼容占位 `libhardware.so` 下的线性布局仍带 `CPU_READ_OFTEN`（客体渲染缓冲已启用 UBWC），仅支持单平面 `dmabuf` 与 `create_immed`；`vulkaninfo` 会因主动启用 `VK_KHR_display` 被 Turnip KGSL 拒绝；`wl_shm` 未加未 seal 缓冲的 `SIGBUS` 保护；尚未安装测试 GTK4/Firefox/mpv、Ubuntu 24.04，也未验证 `Cfg` 关闭 Zink 切换。
