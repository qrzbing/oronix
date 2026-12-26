[← README](../../README_zh.md) | [English](../security-and-limitations.md) | 简体中文

# 安全模型、兼容性与已知限制

本文档说明 Oronix 的安全边界、可配置的沙盒与剪贴板隔离开关、Aquicast 网络安全注意事项，以及当前已知的运行时与平台限制。

---

## 安全模型概览

Oronix 完全运行在 Android 标准的非特权 `untrusted_app` 应用沙盒内——**不需要 Root 权限**，也**无法访问其他应用的私有数据**。在应用内部，宿主机各桥接层默认遵循纵深防御策略：

- **仅监听回环地址的本地服务**：
  - `TermServer` 仅绑定 `127.0.0.1` 的随机临时端口，采用 128 位随机 Token 鉴权，拒绝重复的 `Origin` 请求头，并严格校验 WebSocket `Origin`（拒绝 `"null"` 及跨源请求）。
  - `CastServer`（Aquicast）**默认关闭**，开启后默认仅绑定 `127.0.0.1`，通过 URL `#token=` 配合常量时间比对的 `client_hello.auth` 鉴权、严格的 WebSocket `Origin` 校验，以及 HTTP 侧信道（`/drop`、`/clip/image`）的 `Authorization: Bearer <token>` 保护。
- **带认证的音频桥**：`PulseServer` 使用 256 字节、`0600` 权限的随机 Cookie 对 PulseAudio TCP 连接进行认证；麦克风采集源（`oronix-source`）**默认关闭**（需手动开启并授予运行时 `RECORD_AUDIO` 权限，且在通知栏展示就绪/录音状态并提供一键「关闭麦克风」熔断）。
- **防符号链接逃逸的文件共享与 `.ssh` 保护**：`OronixDocumentsProvider` 与 `PortalOpenUri`（`OpenFile`）强制执行 `S_ISREG` 与 `O_NOFOLLOW` 校验，防止符号链接越权并阻止 `.ssh` 暴露。按实例共享的 `~/.ssh` 存放在 `0700` 权限的宿主机私有目录中，且被排除在 Android 云备份与 SAF 访问范围之外。
- **HTTP 重定向加固与完整性校验的 Flake 镜像预取**：`HttpClient` 通过 `MirrorLogic.validateHttpRedirect()` 逐跳拦截 `https:// → http://` 协议降级及非回环指向回环/未指定地址的 SSRF 重定向；宿主机 `GithubFlakeFetcher` 强制执行 64 MiB tarball 体积上限、`<rootfs>/tmp` 与解包 `/nix/store` 目录的规范路径防符号链接逃逸校验、显式 commit SHA 校验及 `narHash` 钉死。
- **自定义 GitHub 访问令牌隔离**：在 **设置 → 代理与 GitHub 加速** 中可选配置的 GitHub PAT 隔离存储于独立私有偏好文件 `oronix_secrets` 中，并已排除在 Android 云备份与设备迁移之外（`backup_rules.xml` / `data_extraction_rules.xml`）；客体侧通过 `O_NOFOLLOW` 原子写入 `0600` 权限的 `/etc/nix/oronix-access-tokens.conf`（与 `nix.conf` 分离，不会在配置编辑器中明文暴露）；宿主机 HTTP 逐跳校验域名，**仅**向直连 HTTPS 默认 443 端口的官方第一方 GitHub 域名（`api.github.com`、`github.com`、`codeload.github.com`、`raw.githubusercontent.com`、`gist.githubusercontent.com`）附加 `Authorization: Bearer` 请求头，绝不发往公共/自定义镜像站、明文 HTTP 或预签名对象存储域名（`objects.githubusercontent.com`、`release-assets.githubusercontent.com`）。诊断报告仅输出 `GitHub Auth: PAT configured / none`，并自动脱敏 Nix `(extra-)?access-tokens=` 及裸露的 `gh[pousr]_*` / `github_pat_*` 令牌。
- **应用内强校验伴生插件与主程序安装器（`REQUEST_INSTALL_PACKAGES`）**：在 **设置 → 扩展与组件** 中依据 `catalog/updates-v1.json` 触发的 APK 下载严格限定官方 `https://github.com/Era-Nova/` 与 `https://raw.githubusercontent.com/Era-Nova/` 白名单（迁移期兼容旧 `qrzbing/`），逐跳执行 HTTPS-only 与非回环重定向校验（`MirrorLogic.validateHttpRedirect`），流式常量时间比对 SHA-256 并以 64 MiB 上限写入 `0700` 私有目录的 `O_NOFOLLOW` 临时文件；在提交 `PackageInstaller.Session` 之前通过 `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)` 拒绝多签名 APK，并强制校验精确 `packageName`、单调 `versionCode`（拦截主程序降级）以及与当前运行 Oronix 主程序完全一致的单一签名证书（`CompanionPackageVerifier`），随后以显式包名可变 `PendingIntent`、`RECEIVER_NOT_EXPORTED`（API 33+）、失败/取消自动 `abandonSession()` 及 `finally` 临时文件必删保障收尾。
- **便携 JSON 配置导入与第三方预设源隔离**：配置导出严格排除敏感密钥（`github_token`）、GPU 熔断状态、`/nix` 缓存与个人 `$HOME` 文件（分享模式还自动剥离代理、宿主挂载与自定义 `vkIcd`）。所有配置导入与第三方预设均对 URL 执行 HTTPS-only 及 SSRF/userinfo 校验，硬拦截高危环境变量（`LD_PRELOAD`、`PATH`、`ORONIX_*` 等，同样作用于热更新的 `compat/app-recipes.json`），绝不覆盖已有实例 rootfs，并在应用前弹出透明安全审查（自定义启动入口、环境变量/参数、网络/镜像与软件源、宿主挂载均明文展开且**默认不勾选**）。自定义第三方预设源采用 `<sourceId>:<rawId>` 隔离命名空间防止冒充官方 ID，禁止进入快速开始，无条件禁用本机编译（`allowLocalBuild = false`），且永不触发绿灯自动安装。
- **签名 GPU 驱动目录 Catalog v2、不可变 `/run/oronix/gpu:ro` 与闭合 GPU 环境变量白名单**：`TurnipRepo` 与 `GpuCatalogLogic` 使用内置固定的 ECDSA P-256 双公钥（`k1`/`k2`）严格校验 `Era-Nova/oronix-gpu` 的 `catalog/v2/index.json` + `.sig`（强制规范 Base64 与规范 ASN.1 DER 签名结构、`catalogSeq` 单调递增防回滚、HTTP 304 强制重验磁盘签名、`.sig` 强制 `Accept-Encoding: identity`）。驱动包下载严格白名单校验 `https://github.com/Era-Nova/oronix-gpu/releases/download/`、流式 SHA-256、加固 ZIP 防护（拦截路径穿越、多卷压缩包与 ZIP64 尺寸/偏移伪造）及 `Elf64InspectLogic` ABI/页对齐校验，提交为 `0555`/`0444` 不可变目录后只读挂载至 `/run/oronix/gpu:ro`。驱动附带的调优环境变量仅允许通过闭合安全白名单（`TU_*`、`FD_*`、`IR3_*`、`PAN_*`、`PANVK_*`、`PANFROST_*`、`RADV_*`、`MESA_VK_*`、`MESA_SHADER_*`、`ZINK_*`、`DRI_*` 与 `VK_LOADER_DEBUG`，且值不含任何 Shell 元字符），绝不放行 `LD_PRELOAD`、`PATH` 或 `ORONIX_*`。
- **非 Root 只读根目录（`--ro-root`）与不可变 `:ro` 绑定挂载隔离（`DMNT_LOCK_RDONLY`）**：非 Root 实例（`fakeRoot = false`，即新建实例与 WPS Office 等桌面预设的默认模式）会自动向 `janux` 传入 `--ro-root` 与显式可写白名单（`-w /tmp`、`-w /var/tmp`、`-w /run/user/0`、`-w /home/<user>`、`-w /mnt` 及非系统自定义用户绑定挂载，绝不将 `:ro` 挂载加入 `-w`）。同时，CLI `-b host:guest:ro` 挂载（如 `/run/oronix/gpu:ro`）带有不可撤销的 `DMNT_LOCK_RDONLY` 标志，禁止客体通过 `MS_REMOUNT`/`mount_setattr` 解除只读（返回 `-EPERM`），覆盖 `fchmod`/`fchown`/`fsetxattr`/`fremovexattr` 与 `/proc/(self|thread-self|<pid>)[/task/<tid>]/(fd|cwd|root|map_files|exe)` 魔法符号链接并补丁 `statfs`/`fstatfs` 的 `ST_RDONLY`。普通应用对 `/`、`/etc`、`/usr`、`/var`（`/var/tmp` 除外）、`/opt`、`/root`、共享 `/nix` 及 `/run/oronix/gpu` 的写操作均会返回 `-EROFS`；Oronix 内部维护任务（`GuestCommandRunner`）及显式伪 Root 实例仍可写 rootfs（但 `:ro` 挂载始终保持不可变）。需注意：该机制属于进程内防误写/防污染边界，而非对抗恶意原生代码的内核级强安全沙盒。
- **分级隔离的剪贴板暴露**：`zwp_primary_selection_v1`（Linux 划词中键选择）与 Android 系统剪贴板严格隔离；全局 Wayland 数据控制协议（`ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`）默认关闭。
- **主包零无障碍与零 USB 权限 + 可选独立 UID 的 KeyBridge / UsbBridge 伴生插件**：Oronix 主包不声明 `BIND_ACCESSIBILITY_SERVICE` 与任何 USB 权限。若需要在平板上抢回被 OEM 拦截的 `Super/Win` 或 `Alt+Tab`，可按需安装独立的约 `42 KB`（Release）伴生插件 `today.honkai.oronix.keybridge`（[`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)）：声明**零权限**（无 `INTERNET`）、强制 `canRetrieveWindowContent="false"`、每次 Binder 事务双向校验 UID 与对称 SHA-256 签名证书、由插件自身持有最大作用域上限（默认仅「系统快捷键」）、锁屏/息屏与 27 个系统键永久放行，并在分屏下自动降级「全部实体按键」。同理，若需要将 Android USB Host（OTG）外设透传进 Linux（`libusb`、`fastboot`、`dfu-util`、`openocd`），可在 **设置 → USB 设备（UsbBridge）** 按需启用（默认关闭，零后台线程且绝不唤醒伴侣）并配合独立的零网络权限伴生插件 `today.honkai.oronix.usbbridge`（[`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)），在读取任意 Parcel 字节前强制双向独占 UID 与单一签名证书 SHA-256 校验，由伴侣端持有权限策略上限（`关闭` / `逐设备确认` / `插拔放行`），仅在用户通过 Android `UsbManager` 显式授权后才传递 `usbdevfs` 文件描述符。

---

## 兼容性与安全开关

在 **设置 → 渲染与兼容选项**（**兼容性与安全**分组）中提供三个独立开关，用于控制嵌套沙盒与剪贴板隔离。前两项**默认开启**且支持按实例或按单个应用关闭/覆盖，第三项**默认关闭**。

### 1. 禁用 Glycin 图片沙盒（默认：开启）

- **机制**：导出 `GLYCIN_DISABLE_SANDBOX=i-know-the-risks`。
- **原因**：`gdk-pixbuf2 2.44+` 会通过 `glycin` 调用 `bwrap --unshare-all --seccomp` 隔离图片解码器。虽然 `janux` 现已在进程内兼容 `bwrap --unshare-all --seccomp`（无内核级网络隔离），但保持该开关开启可跳过每张图片的 `bwrap` 启动开销，从而显著加快 GTK4 / Firefox 图标加载速度，同时解码器仍在独立的辅助子进程中运行。

### 2. 禁用浏览器 / Electron 内置沙盒（默认：开启）

- **机制**：自动应用 `--no-sandbox`、`ELECTRON_DISABLE_SANDBOX=1` 与 `MOZ_DISABLE_*_SANDBOX=1`。
- **原因**：`janux` 与客体共享进程级的 `seccomp` 过滤器与唯一 `SIGSYS` 处理器，浏览器 / Electron 的嵌套沙盒会与其冲突并导致子进程崩溃。

> [!WARNING]
> **安全影响：** 所有进程仍位于外层 Android `untrusted_app` 沙盒内（无 Root 权限，也无法访问其他应用的私有数据），**但一旦恶意网页或扩展攻破渲染/解码进程，攻击者将获得整个 Oronix 应用数据的完全访问权限**——包括所有实例的 rootfs、保存的 SSH / Git 凭据以及 Wayland 剪贴板。

**开启此开关时的加固建议：**

- **不要**授予 **全部文件访问权限**（`MANAGE_EXTERNAL_STORAGE`，位于 **设置 → 权限与后台保活**），或收紧绑定挂载范围（例如填写 `# none` 或仅挂载单个工作目录）。
- 日常浏览不可信网页请优先使用 Android 原生浏览器。

### 3. 命令行剪贴板访问（默认：关闭）

- **适用范围**：`wl-copy`、`wl-paste` 等命令行工具。
- **行为说明**：控制共享 Wayland 合成器是否广播 `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`。保持关闭可防止无焦点后台进程跨实例静默读取全局与 Android 系统剪贴板，同时不影响正常聚焦后的图形界面复制粘贴（`wl_data_device`）。

---

## Aquicast 网络安全

Aquicast（实验性多窗与 VR 浏览器串流，详见 [桌面、外接投屏与串流](./desktop-and-casting.md)）默认遵循最小权限网络原则：

- **默认关闭**：关闭时零后台线程、零编码器及 EGL 开销；开启后若当前无打开窗口，`MediaCodec` 与 EGL 也会自动保持关闭状态。
- **默认仅监听回环地址**：仅绑定 `127.0.0.1`（供本机浏览器、USB `adb forward` 或用户自建 HTTPS 反向代理使用）。
- **显式开启的局域网 / USB 网络共享直连模式**：采用**明文未加密 HTTP**，仅应在可信的本地网络中开启。
- **受限的远程应用启动**：局域网远程启动应用默认关闭，需另行显式授权。即便放行，远程启动也严格受限于已运行实例内 `AppCatalog` 的封闭白名单（仅限可见的非终端图形应用，并配套频率限制、审计日志与本机 Toast 提示）。
- **按需拉取且经校验的 Web 客户端**：APK 内零内置网页 HTML。Web 客户端按需从 [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast) 下载（协议 v1，强制 SHA-256 校验）并离线缓存在应用私有存储中。
- **可见状态提示与一键熔断**：串流活跃时，主页会显示状态与局域网安全警告横幅，前台通知栏亦提供一键熔断开关，可立即停止串流并断开所有客户端。

---

## 已知限制

### GPU 覆盖范围

- 硬件加速支持 **高通 Adreno**（`/dev/kgsl-3d0`，稳定版 Turnip）与 **实验性 ARM Mali v6–v14 及华为麒麟 990 / Mali-G76 Bifrost v7**（`/dev/mali0`，天玑 / 玄戒 O1 / 麒麟 990，通过签名 [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) 的 `panvk/universal`、`panvk/kirin990` 与 Android 系统 Vulkan Mode 2A；Mali 在 `auto` 模式下优先使用 Android `SysVk`，且宿主 PanVK 已屏蔽 `vkImportSemaphoreFdKHR(SYNC_FD)` 以防主进程 FD 泄漏；零 Nix `/run/oronix/gpu:ro` 客体包依赖 `bases.desktop` 提供的 Option A WSI 哨兵库，旧实例可在 **设置 → GPU 驱动** 中一键 **更新底座**；上游尚未完全关闭的 Mali CSF `0xc1`/`0x88` 异常（如 `#73`）仍可能影响部分 Vulkan/Zink 负载，受影响的 OpenGL 应用可关闭 Zink 或逐应用切回软件 OpenGL）。玄戒 O3（Mali-G2 v15）、PowerVR、华为 Maleoon 与三星 Xclipse 自动回退至 `wl_shm` CPU 软渲染。详见 [GPU 硬件加速](./gpu-acceleration.md)。
- **Linux `< 6.0` 内核 Vulkan 呈现同步与 Android 10 宿主 ICD 兼容**：缺少 `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` 的旧内核（Android 10–13 / Linux 4.19–5.15）无法为 KGSL/Mali dmabuf 传递跨进程 `dma_resv` 栅栏。Oronix 在合成器启动期单次探测（无 `/dev/dma_heap/system` 时自动回退 `uname() < 6.0`）并写入 `/run/user/0/wl-dmabuf-nosync`，由 `libzinkkopper.so` 在 `vkQueuePresentKHR` 前自动同步 `vkQueueWaitIdle` 消除重负载帧倒退（Linux `>= 6.0` 每帧零开销；支持 `ORONIX_DISABLE_PRESENT_SYNC=1` 关闭）。在 Android 10（API 29）上，`libhardware.so` 会导出无版本 `call_once` → `pthread_once` 垫片（仅在 API `< 30` 时以 `RTLD_GLOBAL` 预加载）使按 NDK API `>= 30` 构建的宿主 ICD 可解析 `call_once@LIBC_R`；同时 Zink 与托管客体 Vulkan ICD 钉死均受 `/run/user/0/wl-dmabuf` 动态门控，在宿主 GPU 不可用时自动平滑回退至 `wl_shm`/`lavapipe`。
- **实验性 Chromium / Electron 虚拟 DRM/GBM（`libvgbm.so`，默认关闭）**：位于 **设置 → 渲染与兼容选项**，与全局 `LD_PRELOAD` 彻底隔离（仅按需注入 Electron / Chromium Wayland 应用或通过终端 `oronix-vgbm <应用>` 手动启用，登录 Shell 自动剥离继承项，且对 `ELECTRON_RUN_AS_NODE=1` 与非 Electron 子进程自动惰性早退；`janux` 针对被 IDE / 调试器剥离 `LD_PRELOAD` 的子进程也仅自动恢复 `/run/user/0/libzinkkopper.so`，绝不恢复 `libvgbm.so`，且支持 `ORONIX_DISABLE_ZINK_SHIM=1` 按进程关闭）。启用须先通过宿主线性 `dma_heap` dmabuf 导入自检（`/run/user/0/wl-dmabuf-heap`）；仅分配 `DRM_FORMAT_MOD_LINEAR`（不含 UBWC），且无法拦截静态内嵌 `minigbm` 的第三方二进制（单应用可通过 `ORONIX_DISABLE_VGBM=1` 禁用）。

### 后台保活

- `LinuxService` 声明 `foregroundServiceType="specialUse|microphone"`（遵循最小权限动态类型：仅在显式启用且已授权麦克风时附加 `MICROPHONE`，其余情况保持 `SPECIAL_USE` / `NONE`），但 OEM 电池优化 / Doze、厂商系统管家与资源监控（如荣耀 MagicOS / 华为 EMUI 的 `iAware`、小米 HyperOS / MIUI 的 `MiResMonitor` / `Millet`）与 `lmkd` 仍可能在后台终止会话。
- 建议将 `today.honkai.oronix` 加入电池优化白名单（通过 **设置 → 权限与后台保活 → 电池优化白名单** 或执行 `adb shell dumpsys deviceidle whitelist +today.honkai.oronix`），并在长时运行场景下配合 **设置 → 权限与后台保活 → Android 12+ 子进程限制**（Android 10–11 上为**后台防杀与进程限制**）进行排查与配置。在荣耀 MagicOS / 华为 EMUI 上还需进入「应用启动管理」关闭自动管理并开启手动三项（允许自启动、关联启动、后台活动）并在多任务界面下拉锁定任务卡片；在小米 HyperOS / MIUI 上需开启「自启动」、省电策略设为「无限制」、锁定多任务卡片，若无息屏后台任务也可关闭「保持 CPU 唤醒」以减少触发 `MiResMonitor:wakelock`。Oronix 事后诊断已自动过滤 WebView 隔离进程退出记录（`[ISOLATED NOT NEEDED]`）并识别荣耀/华为 `iAwareF` 及小米 `SwipeUpClean` / `MiResMonitor` / `PowerKeeper` / `Millet` 的划卡清理、WakeLock 与后台强杀，给出对应修复建议。Android 12+ 幽灵进程限制处理请参阅 [快速上手](./getting-started.md)。

### janux 运行时

- **仅支持原生 `arm64-v8a`（不支持 `x86_64` 与 ARM 转译模拟器）**：
  - 官方 Oronix APK 仅打包 `arm64-v8a` 原生二进制，且 `janux`（`seccomp-bpf` + `SIGSYS` 用户态 `exec`）依赖原生 `aarch64` Linux 内核与 64 位 Android 用户态。
  - 暂不支持在 `x86_64` Android 模拟器中通过 ARM 二进制转译层（`libndk_translation` / `libhoudini`）运行 `arm64-v8a` 安装包；Oronix 会联合校验宿主内核 `uname().machine`、`SUPPORTED_64_BIT_ABIS` 与包内 `libjanux.so` 的 ELF64 头部，在首页给出提示横幅并在创建实例前提前拦截。
- **挂载与命名空间**：
  - 静态 `-b host[:guest[:ro|:rw]]` 命令行绑定挂载上限为 **128** 条（`:ro` 挂载附带不可变 `DMNT_LOCK_RDONLY`），`--ro-root` 下的 `-w` 可写路径白名单上限为 **128** 条，进程内动态挂载表上限为 **512** 条。
  - 虚拟命名空间支持 `CLONE_NEWNS`、`CLONE_NEWUSER`、`CLONE_NEWUTS`、`CLONE_NEWIPC` 与 `CLONE_NEWCGROUP`，以及仅用于兼容的进程内 `CLONE_NEWPID` 与 `CLONE_NEWNET`（不提供真正的内核级 PID 隔离、独立网络栈、`veth` 或 `iptables`）。
  - `unshare(CLONE_NEWTIME)` 与内核文件系统（`ext4`、`fuse`、`squashfs`）均返回 `-EPERM`。
- **用户态 OverlayFS**：
  - 最多支持 **32** 个活跃挂载、每挂载最多 **16** 层 lower 及 **64** 路并发合并目录流。
  - 强制 `redirect_dir=off`（重命名 lower / 合并目录返回 `-EXDEV`）。
  - 不支持跨层硬链接与设备节点。
  - 对 overlay 子目录执行 bind mount 会绑定到解析后的底层目录。
- **Android SELinux / Zygote 边界**：
  - 为防止 Breakpad 触发 `SIGSYS`+`SIGSTOP` 死锁，`PTRACE_ATTACH` / `PTRACE_SEIZE` 默认返回 `-EPERM`（直接启动 `gdb <cmd>` 与 `strace <cmd>` 可用；对已有进程附加 `-p` 需显式设置 `ORONIX_ALLOW_PTRACE_ATTACH=1`）。
  - 被动 `robust_list` 回退机制每进程最多支持 **4,095** 个活跃线程；线程异常终止时不会触发内核 `FUTEX_OWNER_DIED` / `EOWNERDEAD` 恢复，且拒绝跨进程 `get_robust_list`。
  - 合成 `/proc/net/tcp[6]` 回退仅在 SELinux 返回 `-EACCES` 时触发，最多追踪 **512** 个在 `janux` 下创建的 TCP 套接字。`/proc/net/udp`、`/proc/net/unix` 及其他受限 `/proc`/`/sys` 节点仍受 SELinux 拒绝；免 Root 无法读取整机 CPU / 负载 / I/O / 传感器；`hidepid` 会隐藏其他 UID 的进程。
  - Android SELinux（Android 10–17）禁止对 `appdomain_tmpfs:file` / `memfd_file` 执行 `open("/proc/self/fd/<memfd>", O_RDONLY)`，会导致 Firefox ≥ 155 共享内存 seal 校验崩溃（Mozilla Bug 2045119）。在支持 `F_SEAL_FUTURE_WRITE` 的内核（Linux ≥ 5.1 及 AOSP 回移植的 4.14/4.19）上，`janux` 通过严格限定范围且无 TOCTOU 的先复制后校验回退（仅限本进程 `"/memfd:mozilla-ipc"`（`' '`/`'-'`）与显式只读 flag 白名单）处理，由 Firefox 施加的内核级 `F_SEAL_FUTURE_WRITE`（在 `shmem_mmap()` 中清除 `VM_MAYWRITE`）保障冻结句柄只读，同时完全不影响 Chromium、Wayland 及其他 `memfd` 调用方（保持返回 `-EACCES`）；极少数未打补丁的 `< 5.1` 内核会自动回退为对 `"mozilla-ipc*"` 的 `memfd_create` 返回 `-ENOSYS`。**请勿**在 Linux ≥ 6.3 上手动导出 `MOZ_SHM_NO_SEALS=1`，否则会跳过 `F_SEAL_FUTURE_WRITE` 而 `MFD_NOEXEC_SEAL` 仍使回退生效。
  - **硬链接（`linkat` 拷贝回退）：** Android 的 `untrusted_app` SELinux 策略会以 `-EACCES` 拒绝 `linkat(2)`。`janux` 在 `host_linkat_or_copy` 中改用内核态 `copy_file_range(2)` 拷贝文件（在 Android `< 14` 等 Zygote seccomp 拦截 `copy_file_range` 的系统上自动缓存 `-ENOSYS` 并降级为 `read`/`write`）。由于拷贝会产生独立 inode（`st_nlink=1`），需注意两点：
    - `git clone --local` 会因 Git 的 CVE-2022-39253 `st_ino` 硬链接校验而报错退出（`rc=128`，`fatal: hardlink different from source`）——本地克隆请改用 **`git clone --no-hardlinks`**（或 `file:///...`）。
    - 依赖硬链接去重的包管理器（`pnpm`、默认 `bun`、`uv`）在多项目间会按独立副本占用磁盘。实测推荐配置：`pnpm` 设置 `pnpm config set package-import-method copy`；`bun` 使用 `bun install --backend=symlink`（速度最快且磁盘增量与原生一致，仅 `+3.0 MiB`/项目；若个别工具不允许指向项目外的符号链接则保持默认）；**`uv` 保持默认 link 模式即可**（强行设置 `--link-mode=copy` 或 `bun --backend=copyfile` 会增加每文件 `SIGSYS` 陷入次数反而更慢）。详细实测数据见 [包管理器与 `linkat` 专项基准测试](./package-manager-benchmarks.md)。
  - **Android 10（API 29 / Linux 4.9）父 `seccomp` 边界**：在 Android 父 Zygote seccomp 拦截 `statx(2)`（如 API 29 的 `SECCOMP_RET_TRAP`）及 Linux 5.x+ 可选系统调用（`pidfd_open`、`close_range`、`epoll_pwait2`、`landlock_*` 等）的系统上，`janux` 会在安装 `SIGSYS` 处理器后静默单次探测 `statx(2)` 并通过内核 BPF 快路径与 `jx_dispatch_fs.c` 短路直接返回 `-ENOSYS`（兼顾叠加父 `RET_TRAP` 优先级），同时对上述可选探测系统调用静默返回 `-ENOSYS`，让客体平滑退回 `newfstatat`/POSIX 且无 `stderr` 刷屏。
  - 嵌套客体 `seccomp` 过滤器为进程级共享（非按线程独立），用户态 SysV `shm*`/`sem*` 具有固定表容量上限。

### Wayland 与 X11 图形界面

- **拖放与滚动**：
  - 暂不支持客体发起的拖放（`start_drag`，即从 Linux 拖出到 Android 或在 Linux 窗口间拖放），当前会立即取消。
  - 从 Android 分屏/多窗口拖入的 `content://` 文件以一次性只读快照复制到 `/run/user/0/dnd`（无实时写回）。
  - X11 `XDND` 仅在松手落点时投递，不提供悬停预览。
  - 暂不支持触控模拟滚轮的惯性滚动（fling inertia）。
- **剪贴板**：
  - 宿主机剪贴板桥接支持纯 UTF-8 文本（上限 **1 MiB**）与光栅图片（经 `OronixClipProvider`，上限 **16 MiB**），不支持富文本 `text/html` 与文件 URI 剪贴板。
  - `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` 默认关闭。
- **X11 输入法与模态窗口**：
  - X11 中文 / Unicode 输入需通过手动弹出软键盘或使用外接实体键盘配合 Android 输入法提交时生效（无自动弹出与行内 preedit；采用 15 ms 键位表同步 + 16 ms 逐字节流投递，以兼容 WPS Office 等多进程 XEmbed 应用）。
  - `xwayland-satellite` 当前不转发 `_NET_WM_STATE_MODAL`。
- **实体键盘 OEM 系统抢键（主包零无障碍权限 + 可选 KeyBridge 伴生插件）**：
  - Oronix 主 APK 刻意**不声明 `BIND_ACCESSIBILITY_SERVICE`**，既避免全体用户承受 Android 13+ 侧载「受限设置」与手机管家高危告警，也防止其他应用的全局物理按键流进入与 `--no-sandbox` 浏览器同 UID 的进程。
  - `onKeyPreIme()` 可零权限拦回被 Android 输入法吞掉的组合键与改键，但在免 Root 条件下，HyperOS、ColorOS、MagicOS、OneUI 等 ROM 在系统 `PhoneWindowManager` 层硬截胡的组合键（如 `Alt+Tab`、`Win/Super`、`Alt+F4`）无法被普通应用接管。你可以前往 **设置 → 实体键盘与快捷键** 改用免拦截预设（如 ``Alt+` ``、`Ctrl+Alt+Tab`）或将 `Right Alt` 映射为 `Left Super`、`CapsLock` 映射为 `Esc`，也可以按需安装独立零网络权限伴生插件 **Oronix KeyBridge**（`today.honkai.oronix.keybridge`，同源同签名、独立 UID、`canRetrieveWindowContent="false"`、插件侧最大范围上限、锁屏与 27 系统键放行）。需注意：早于无障碍分发的硬件键（电源键、固件 `Fn`、部分 ROM 的 `Win+L`）仍无法接管，且部分金融/反作弊应用可能检测任意已启用的第三方无障碍服务。详见 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)。
- **Android SELinux 下的 Wayland XKB 键盘映射**：
  - 由于 Android SELinux 拒绝以 `O_RDONLY` 重开 `/proc/self/fd/<memfd>`，且 Linux `< 6.7` 内核会拒绝在带 `F_SEAL_WRITE` 的 `O_RDWR` `memfd` 上执行 `mmap(PROT_READ, MAP_SHARED)`（影响 Electron 43、Chromium 等 `wl_seat < 7` 客户端），`libwlbridge.so` 优先通过 Wayland socket 同级已解链的 `0400` `O_RDONLY` 普通文件分发只读 XKB 键盘映射（必要时回退至 `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL` 封存的 `memfd`）。
- **`dmabuf` 格式**：
  - 仅支持单平面 `create_immed` 缓冲（`XRGB8888`、`ARGB8888`、`XBGR8888`、`ABGR8888`），拒绝 v1 异步 `create`。
- **Aquicast（实验性）**：
  - 最多支持 **4 个并发浏览器窗口**（超限返回 `4004 max_clients`）与 **4 个活跃可见图集槽**共享单路硬件编码器；其余离屏窗口按 MRU 策略点击即晋升恢复；在 4K 且可见槽数 `>= 3` 时强制触发 `3840×2160@30fps` VPU / 温控护栏。
  - 部分固定尺寸应用可能会忽略调整大小的 `configure` 事件（将在其图集槽内等比缩放居中，并自动反算指针/触控输入坐标）。
  - 音频不经网络传输（保留在宿主机 AAudio 播放）。

### 音频、USB 透传与桌面 Portal

- **USB 设备透传（`UsbBridge`，默认关闭）与可移动 USB 存储（`/mnt/usb`）**：
  - 默认关闭（零后台线程、不唤醒伴侣、不挂载 `/dev/bus/usb` 或 `/mnt/usb`）；原始 USB 透传需安装同一签名密钥构建的独立 `Oronix UsbBridge` 伴侣 APK，开启后需重启已运行实例生效。
  - 仅经 Android 系统 `UsbManager` 弹窗显式授权的设备可被打开；启用期间，随该开关启动的实例内进程可访问已授权设备（在 `--no-sandbox` 浏览器访问不可信网页时，请勿长期保持敏感硬件密钥类 USB 设备处于授权状态）。当运行中的实例启用 USB 桥接时，`LinuxService` 前台通知会展示当前 USB 状态并提供一键「断开 USB」熔断开关（`ACTION_DISABLE_USB`），点击后立即关闭 USB 桥接、广播 `remove` uevent、清空 `/dev/bus/usb` 与 sysfs 投影、关闭订阅连接并移除 `/mnt/usb/*` 符号链接。
  - 面向用户态 `usbdevfs`（`/dev/bus/usb`、`libusb`、`libudev`/`libusb_hotplug` 实时 `NETLINK_KOBJECT_UEVENT` 热插拔、`fastboot`、`dfu-util`、`openocd` 及用户态串口/驱动工具）；免 Root 的 Android `UsbManager` 不创建内核态 `/dev/ttyUSB*`、`/dev/ttyACM*` 或原始块设备（`/dev/sd*`）。
  - **SDL 通过 `libusb` 访问 HID（`SDL_HINT_HIDAPI_LIBUSB`）**：默认保持 `"0"`（关闭），避免 SDL2/SDL3 应用与 `GamepadServer` 虚拟手柄桥冲突；若需在模拟器/游戏中使用 DualSense / Switch Pro 原生 USB HID（如陀螺仪与专属震动），可在 **设置 → USB 设备（UsbBridge）→ 允许 SDL 通过 libusb 访问 HID** 中按需开启（经 `<rtDir>/usb-sdl-hid` 标记对新启动应用立即生效）。
  - 针对 U 盘与移动硬盘，启用 USB 桥接后默认开启的 **自动映射可移动 USB 存储（`/mnt/usb`）** 配合 Android **全部文件访问权限** 会对系统已挂载的非主可移动卷执行严格的 `/storage/<UUID>` 校验（拒绝 `emulated`/`self`/`enc_emulated`/`persist` 与路径穿越），并通过隐藏的 `/mnt/.android-storage` 与纯符号链接原子同步将卷热映射到 `/mnt/usb`（插拔无需重启实例，且尊重用户自定义的 `/mnt/usb` 绑定覆盖）。请注意，「全部文件访问权限」作用域较广，若在 `--no-sandbox` Linux 浏览器中访问不可信网页请勿授予该权限。

- **PulseAudio 音频桥**：
  - 支持 PCM 播放与**默认关闭的可选麦克风采集**（`oronix-source`，不支持 AC3/DTS 直通）。
  - 由于所有运行中的实例共享同一个 `PulseServer` 且浏览器 / Electron 默认启用 `--no-sandbox`，开启麦克风期间任意运行中的实例（含后台进程）均可访问 `oronix-source`，直至在设置页关闭或点击通知栏「关闭麦克风」一键熔断。AAudio 采集硬件仅在存在活跃（非 cork）录音流时打开，且多路并发 Linux 录音共享单路 AAudio 采集中心。
  - 遵循 Android 系统媒体输出路由（在部分原生 AOSP / Pixel ROM 外接带音频功能的有线 HDMI 显示器时，Android 系统输出切换面板可能不提供切回本机扬声器的选项）。语音通话模式的 HAL 回声消除与蓝牙 HFP 路由因机型 HAL 而异。
- **`OpenURI` Portal**：
  - 支持 `http`、`https`、`mailto`、`tel`、实例家目录内的本地 `file://` URI，以及基于 D-Bus `UNIX_FD` 传递的 `OpenFile`（经 `OronixDocumentsProvider` 打开）。
  - 家目录之外的路径、符号链接与 `.ssh` 均会被拒绝；暂不支持 `OpenDirectory`。
- **`FileChooser` Portal**：
  - 默认使用 Linux 原生文件对话框（GTK / Qt / Electron 使用自带文件框，Zed 等纯 Portal 应用按序调用容器内 `zenity` / `kdialog` 原生 Wayland 对话框）。
  - 当手动切换为 Android SAF 模式（或容器内未安装 `zenity` 与 `kdialog`）时，SAF 读取使用一次性只读快照（附只读副本提示），保存操作在关闭或移动文件时写回。

### Nix、打包格式与实验性 Windows 应用栈

- **Bubblewrap 与 AppImage**：
  - 标准 `bwrap`（`--bind`、`--ro-bind`、`--dev`、`--proc`、`--tmpfs`、`--symlink`、`--remount-ro`、`--overlay`、`--tmp-overlay`、`--ro-overlay`、`--unshare-net`、`--unshare-all --seccomp`）与 Nix `buildFHSEnv` 均已通过 `janux` 的进程内动态挂载与用户态 OverlayFS 引擎提供支持，且默认导出 `APPIMAGE_EXTRACT_AND_RUN=1` 以免 FUSE 运行 Type-2 AppImage。
  - 免 Root 环境下仍不支持真实内核 FUSE（`/dev/fuse`，例如旧版 Type-1 ISO AppImage 或 FUSE 挂载）。
- **Nix 构建与 GC Root**：
  - 安装软件包默认以 `--max-jobs 0`（仅使用二进制缓存）执行。未命中二进制缓存的包需要用户显式确认才允许本地构建，而大型编译会受限于移动端内存、温控与幽灵进程限制。
  - 在共享 `/nix` 的多实例之间，手动创建的间接 GC root（例如 `nix build -o /root/result`）不受自动保护。
- **实验性 Windows 应用栈（`Box64 + Wine + DXVK`）**：
  - 依赖高通 Adreno GPU 及 Turnip / Zink 加速。
  - Box64 0.4.4 缺少 Wayland `data_control` / `wl_data_source` 包装，且不支持内核级反作弊及部分 x86_64 程序。

### 宿主机测试范围

- `janux/test/run.sh` 面向 `x86_64` 与 `aarch64` glibc Linux 宿主机（可传入 `--suite <name>` 或 `--bench`，或执行 `make -C janux test SUITE=<name>`）。详见 [从源码构建与测试](./building.md)。
