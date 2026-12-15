# ArchDroid (`wmdroid`)

在普通未 Root 的 Android 设备上直接运行未修改的 Linux 用户态程序（支持 `arm64-v8a` / `x86_64`）：

- **免 Root、免 Termux、免 `proot`/`ptrace`、免虚拟机**，直接复用宿主机 Linux 内核。
- **单文件引擎**：[lkernel.c](lkernel.c)（约 2,822 行）编译为零 `libc` 依赖的 freestanding `static-pie`（无重定位、无 `PT_INTERP`），无需外部 tracer 进程。
- **超轻量双架构 APK**：免 Gradle 构建，打包后约 **261 KB**（`arm64-v8a/liblkernel.so` 43 KB、`x86_64/liblkernel.so` 52 KB，内置离线 `@xterm/xterm` 5.5.0）。

> 说明：当前仓库目录名为 `wmdroid`，Android 应用包名为 `dev.archdroid`（显示名 `ArchDroid`）。

---

## 架构

```text
MainActivity (WebView + 离线 xterm.js 5.5.0 + 扩展键栏)
        │  http://127.0.0.1:<随机端口> + WebSocket (随机 128-bit token)
        ▼
LinuxService (前台服务) ──► TermServer (本地 HTTP/RFC 6455 WS 桥)
        │  JNI (libptybridge.so) + PTY master/slave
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
| [app/jni/ptybridge.c](app/jni/ptybridge.c) | JNI PTY 桥：创建伪终端、`setsid`、关闭多余 FD、清空 Zygote 信号掩码并 `execv(liblkernel.so, ...)` |
| [app/java/dev/archdroid/MainActivity.java](app/java/dev/archdroid/MainActivity.java) | 主界面：发行版选择、安装/重置/启停、镜像/代理/自定义 URL/绑定挂载配置、`WebView` 终端 |
| [app/java/dev/archdroid/LinuxService.java](app/java/dev/archdroid/LinuxService.java) | 前台服务（当前为 `dataSync`），管理 PTY 会话与通知栏 |
| [app/java/dev/archdroid/TermServer.java](app/java/dev/archdroid/TermServer.java) | 仅监听 `127.0.0.1` 的 HTTP + WebSocket 服务（带 64 KiB 滚动回放与随机 token 校验） |
| [app/java/dev/archdroid/Distro.java](app/java/dev/archdroid/Distro.java) | 发行版定义、下载、镜像源切换、`/etc/resolv.conf` 同步、代理与绑定挂载配置、`pacman`/`apt`/`nix.conf` 自动适配 |
| [app/java/dev/archdroid/TarGzExtractor.java](app/java/dev/archdroid/TarGzExtractor.java) | 纯 Java `.tar.gz` 解包器（保留软/硬链接与可执行位，跳过字符/块设备节点，补齐目录写权限） |
| [app/assets/term/](app/assets/term/) | 离线终端前端资源（`@xterm/xterm` 5.5.0、`addon-fit`、`index.html`） |

---

## 内置发行版

在 App 顶部 **Cfg** 中可切换镜像源（清华 TUNA / BFSU / 官方）、设置 HTTP 代理、填入自定义 `.tar.gz` 地址，以及编辑绑定挂载（默认 `/storage/emulated/0:/mnt/sdcard`）。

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

# 3. 打包并签名双架构 APK（产出 build/archdroid.apk，首次会自动生成 ~/.android/debug.keystore）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
# 可选覆写：BUILD_TOOLS=... ANDROID_JAR=... KEYSTORE=...

# 4. 安装到设备
adb install -r build/archdroid.apk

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

## 已知限制与待办

### 后台保活（暂缓，按需再做）

即使已开启「停用子进程限制」，长期后台运行仍存在另外 3 个与幽灵进程无关的被杀来源：

1. **`dataSync` 前台服务配额**：[LinuxService.java](app/java/dev/archdroid/LinuxService.java) 与 [AndroidManifest.xml](app/AndroidManifest.xml) 当前声明为 `foregroundServiceType="dataSync"`。Android 15/16 对其在后台有 6 小时配额，超时会被系统停服；若后续需要长期后台挂机（如常驻 `sshd`），需切换为 `specialUse`。
2. **电池优化 / OEM 后台冻结（如 ColorOS）**：若未将 `dev.archdroid` 加入电池优化白名单，切后台久了可能被系统 Doze 或 ROM 墓碑机制冻结/杀掉父进程（连带终止子进程）。需要时可执行 `adb shell dumpsys deviceidle whitelist +dev.archdroid`，并在系统电池设置中允许完全后台行为。
3. **`lmkd` 内存不足**：物理内存吃紧时，系统仍会按进程优先级 `SIGKILL`。

### 其他限制与后续方向

- **引擎功能**：`-b` 绑定挂载上限为 16 条；未实现 `execveat(AT_EMPTY_PATH)`、跨进程 SysV SHM 与 `/proc/stat` 伪造。
- **会话管理**：停止会话时仅向主进程组发送信号（`kill(-pid, ...)`），已脱离进程组的孤儿守护进程（如 `tmux`/`gpg-agent`）不会自动清理；子进程自行退出后界面暂未自动刷新回 `Start`。
- **Nix 版本**：内置镜像基于 Alpine 3.21（Nix 2.23.3）；如需更新版本可将镜像源切至 Alpine `v3.23`（2.31.5）或 `edge`（2.36.0）。
- **测试覆盖**：[test.sh](test.sh) 仅覆盖 `x86_64` glibc 宿主机，尚未配置 GitHub Actions 自动构建。
- **GUI 方向（探索中）**：面向前台多窗口体验，研究无桌面（rootless）Wayland 合成器桥接至 Android 窗口系统 / `SurfaceFlinger`，并基于高通 KGSL（Mesa Turnip）探索 Vulkan/EGL 硬件加速与 `dma-buf` 零拷贝。
