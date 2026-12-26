[← README](../../README_zh.md) | [English](../gpu-acceleration.md) | 简体中文

# GPU 硬件加速（高通 Adreno 与实验性 Mali）

Oronix 在约 1.4 MB 的主 APK 内不打包任何第三方 GPU 驱动二进制，按需为不同 GPU 提供可选的 **Vulkan** 与 **OpenGL 4.6 / GLES 3.2（Zink）** 硬件加速：

- **高通 Adreno 6xx / 7xx / 8xx（稳定）**：双侧 Mesa **Turnip**（`/dev/kgsl-3d0`），支持 UBWC 压缩与异步 `sync_fd` 同步栅栏。
- **ARM Mali v6–v14（实验性，覆盖联发科天玑 8300–9500、小米玄戒 O1、Tensor G1–G4、Exynos）** 与 **华为麒麟 990 / Mali-G76 Bifrost v7（`panvk/kirin990`，实验性）**：客体侧 **`PanVK-kbase`**（`/dev/mali0` + `/dev/dma_heap/system`），宿主侧支持 **PanVK-kbase** 或 Android **系统 Vulkan Mode 2A**（`libvulkan.so` + `VK_EXT_image_drm_format_modifier`，`DRM_FORMAT_MOD_LINEAR`；麒麟 990 HarmonyOS 4.2 / EMUI kbase 11.38 使用专属 `panvk/kirin990` 频道并搭配宿主系统 Vulkan）。
- **暂不支持的 GPU（自动 `wl_shm` 软渲染）**：小米玄戒 O3（Mali-G2 v15）、旧版 Midgard/Utgard Mali、PowerVR（Pixel 10）、华为 Maleoon 与三星 Xclipse 自动保持 `wl_shm` 软件渲染（Oronix 会主动拦截不兼容的 PanVK 推荐以防误装黑屏）。

---

## 双侧 Vulkan + Zink 的工作原理

在未 Root 的 Android 上，普通应用无法打开 `/dev/dri/renderD128`，Oronix 通过协调 Android 宿主 Vulkan 呈现器与容器内 Linux glibc Vulkan ICD 实现零拷贝硬件呈现：

| 层级 | 驱动 | 职责 |
| :--- | :--- | :--- |
| **Android 宿主侧** | **宿主 Turnip / PanVK（Android Bionic）** 或 **系统 Vulkan（Mode 2A）** | 导入客体传来的 `dmabuf` 缓冲并直接提交给 Android `ASurfaceControl`（Turnip 支持 UBWC 与异步 `sync_fd`；在 Android 10 / API 29 上，`libhardware.so` 还会以 `RTLD_GLOBAL` 导出无版本 `call_once` → `pthread_once` 垫片，使按 NDK API `>= 30` 编译的宿主 ICD 可顺利加载；系统 Vulkan Mode 2A 优先探测纯 GPU AFBC AHB 并在需要时自动回退 `CPU_READ_OFTEN`，支持硬件异步 `sync_fd`；宿主 PanVK 采用 `DRM_FORMAT_MOD_LINEAR` 并内置锁外 `sync_file` 等待防护以规避上游 `panvk-kbase` 宿主 FD 泄漏；全后端启动期执行 1×1 AHB 导入自检、`EXPORT_SYNC_FILE` 与 64×64 线性 `dma_heap` 导入探测以及动态 `sysconf(_SC_PAGESIZE)` 4 KB / 16 KB ELF 页对齐预检）。 |
| **Linux 客体侧（零 Nix `/run/oronix/gpu:ro`，全局默认或按实例固定）** | **客体 Turnip**（`libvulkan_freedreno.so`）或 **客体 PanVK-kbase**（`libvulkan_panfrost.so`）+ **`libzinkkopper.so`** / 可选 **`libvgbm.so`** | 为 Nix 实例提供硬件 Vulkan 并通过 **Zink** 驱动 **OpenGL / GLES**（`libzinkkopper.so` 负责 Zink/Kopper EGL、`VK_KHR_display` 过滤及经 `/run/user/0/wl-dmabuf-nosync` 触发的 Linux `< 6.0` 呈现同步；默认关闭的独立 `libvgbm.so` 在 `/run/user/0/wl-dmabuf-heap` 就绪时按需为 Chromium/Electron 解锁零拷贝 `dmabuf` 合成）。驱动包保存在 Android 宿主侧不可变包库（`<filesDir>/gpu-guest/packs/<packId>/`，`0555`/`0444` 权限 + 原子 `current` 符号链接），以只读方式绑定挂载到 **`/run/oronix/gpu:ro`**（`janux` `DMNT_LOCK_RDONLY`）——无需 Nix 评估、无需等待 Cachix，更新期间运行中应用零 `SIGBUS`。运行时 WSI 依赖库（`libdrm.so.2`、`libwayland-client.so.0`、`libxcb-dri3.so.0`、`libX11-xcb.so.1`、`libxshmfence.so.1`）由实例底座的 Option A `/run/current-system/sw/share/nix-ld/lib` 提供，驱动附带的调优环境变量严格受闭合安全白名单过滤。Zink、`PANVK_KBASE_DRI3=1` 以及 Oronix 托管客体 Vulkan ICD 钉死均由 `/run/user/0/wl-dmabuf` 动态门控：当宿主 GPU 未就绪时自动降级回 `wl_shm`（`llvmpipe`/`lavapipe`）以免黑屏或屏蔽软渲染适配器，同时保留用户显式自定义 `vkIcd` 覆盖。 |
| **软渲染回退** | **`wl_shm` CPU 软渲染** | 暂不支持的 GPU 或未配置驱动的实例无需任何设置即可自动静默运行在 `wl_shm` 软件渲染模式下。 |

---

## 分步配置指南

1. **打开统一的「GPU 驱动」页并一键安装 / 同步**
   - 打开 **设置 → GPU 驱动**（位于**组件、驱动与扩展**分组下，也可直接点击主页实例卡片或实例详情页顶部的可点击 GPU 状态徽标，如 `wl_shm · 缺 Host` / `wl_shm · 缺 Guest` / `wl_shm · 驱动异常`，或从**扩展与组件**进入）。
   - **顶部「一键安装推荐驱动 / 一键同步更新」卡片**：自动根据本机 GPU 规划宿主驱动（遵循宿主模式与 Mali 优先 `SysVk` 策略）及共享的**全局默认客体驱动**（自动覆盖全部「跟随全局默认」桌面实例而无需逐实例重建，并为过期或变体错配的「独立固定」实例提供零构建切换回全局默认的选项；自动跳过已设自定义 `vkIcd` 的实例、尊重本地自定义导入，并将 `CLI` 与显式退回「默认 Mesa」的实例保持按需手动勾选），一张确认清单即可完成双侧安装或同步升级。

2. **宿主侧驱动区块（Android Bionic / 系统 Vulkan · 签名 Catalog v2）**
   - **宿主 GPU 模式**：支持 `自动`（默认：Adreno 保持优先加载已安装 Host Turnip；受支持的 Mali 设备——含麒麟 990——优先尝试 Android **系统 Vulkan Mode 2A** 以获得原厂异步同步与 AFBC AHB，失败或熔断时再自动回退至已安装的 Host PanVK）、`系统 Vulkan`、`自定义 ICD` 与 `关闭 (wl_shm)`。
   - 展开**浏览宿主驱动版本**即可从经 ECDSA P-256（`k1`/`k2`）签名的 [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) `catalog/v2/index.json` + `.sig` 目录自选频道或历史版本（内置单调 `catalogSeq` 防回滚、流式 SHA-256 与加固 ZIP 校验、离线 `rules-seed.json` 机型规则匹配，覆盖 `Turnip`、`PanVK-Universal` 与 `PanVK-Kirin990`），或点击**导入本地自定义驱动**安装 Android Bionic `.so` / AdrenoTools `.zip`（`Elf64InspectLogic` 会校验 ARM64 Bionic ELF 头部与 `PT_LOAD` 页对齐，若误选了 Linux glibc 客体驱动会自动识别并提示一键跳转至客体导入）。

3. **客体侧驱动区块（Linux glibc · 零 Nix `/run/oronix/gpu:ro`、Option A WSI 检测与本地导入）**
   - **零 Nix 不可变包库与三态实例模式**：在 **设置 → GPU 驱动** 中直接从 [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu) 秒级安装或升级**全局默认客体驱动**（存放在 `<filesDir>/gpu-guest/packs/<packId>/`，原子切换 `current` 软链并只读挂载至 `/run/oronix/gpu:ro`，全程不触发 `nix build` 也不依赖 Cachix）。全部桌面实例在默认的**「跟随全局默认」**模式下即时共享（`CLI` 实例默认处于**「默认 Mesa」**模式，可随时按需加入）。点击任意实例行（或通过 **实例设置（`⚙`）→ GPU 驱动**）可按实例切换为**「跟随全局默认」**、**「独立固定」**（绑定任意频道、历史版本或本地导入的专属 `packId`）或**「默认 Mesa」**（使用上游 `nixpkgs` Mesa）。
   - **Option A 底座 WSI 哨兵库检测**：零 Nix 客体驱动包从实例底座的 `/run/current-system/sw/share/nix-ld/lib` 动态加载 5 个 WSI 共享库（`libdrm.so.2`、`libwayland-client.so.0`、`libxcb-dri3.so.0`、`libX11-xcb.so.1`、`libxshmfence.so.1`）。若旧实例底座尚未包含这些库，**设置 → GPU 驱动** 会弹出醒目提示并提供一键 **更新底座**（走 Cachix 零编译缓存），在更新完成前自动保留旧 Nix `opengl-driver` 兼容回退。
   - **对称频道浏览器与免 Nix 本地 `.so`/`.zip` 导入**：展开**浏览客体驱动版本**可从 Catalog v2 自选任意频道（如 `turnip/standard`、`turnip/a8xx`、`turnip/710-720-test`、`panvk/universal`、`panvk/kirin990`）或历史版本；点击**导入本地客体驱动**可导入本地 Linux glibc `.so` 或 `.zip`（`Elf64InspectLogic` 自动识别 Linux glibc ABI，若误选 Android Bionic `.so` 会提示一键跳转宿主导入；仅在需要规范化 RUNPATH 或页对齐时借用可用实例运行一次离线 `patchelf --page-size 65536`，零 Nix 构建）。
   - **推荐置顶与错配防护**：Catalog v2 自动将本机推荐频道置顶（例如 Adreno 720 置顶 `turnip/710-720-test`，麒麟 990 Mali-G76 置顶 `panvk/kirin990`）并标注宿主兼容性；若安装与推荐或宿主不一致的驱动家族/频道会给出确认提醒，并在实例详情页、GPU 驱动页与诊断报告中提示修复入口。

4. **使用性能浮窗验证（可选）**
   - 开启 **设置 → 性能浮窗 (GPU / FPS)**（位于**组件、驱动与扩展**分组下，默认关闭，关闭时零运行时开销），即可在 Linux 窗口角落显示完全穿透触摸的悬浮胶囊，实时确认 `Turnip` / `PanVK` / `Vulkan`（`dmabuf`）呈现路径与帧率。

5. **独立自动崩溃熔断保护**
   - 自定义宿主 ICD（`host_turnip_*`）与 Android 系统 Vulkan（`host_sysvk_*`）各自拥有**独立的**持久化熔断器。任一路加载失败或原生崩溃时仅自动停用该路并安全回退，绝不陷入闪退循环；可在 **设置 → GPU 驱动** 中更换变体或点击**重置熔断标记**。

---

## Zink 与常见问题排查

- **默认启用 Zink**：只要容器内检测到可用的 Vulkan ICD，Zink 就会自动通过 Vulkan 硬件加速 OpenGL 与 OpenGL ES 应用。如果某个特定应用出现渲染异常需要切回软件 OpenGL，可以在 **设置 → 渲染与兼容选项 → 启用 Zink (OpenGL / GLES)** 全局关闭，或在对应 **实例设置（`⚙`）** 中单独关闭。
- **Linux `< 6.0` 内核 Vulkan 呈现同步**：在缺少 `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` 的旧内核（如 Android 10–13 / Linux 4.19–5.15）上，宿主合成器在启动期单次探测并写入 `/run/user/0/wl-dmabuf-nosync`，由 `libzinkkopper.so` 在 `vkQueuePresentKHR` 前自动执行 `vkQueueWaitIdle` 消除重负载帧倒退（Linux `>= 6.0` 上每帧严格零开销；支持 `ORONIX_DISABLE_PRESENT_SYNC=1` / `ORONIX_FORCE_PRESENT_SYNC=1` 覆盖）。
- **IDE / 调试器子进程自动恢复 `libzinkkopper.so`（`janux`）**：VS Code Extension Host（`removeDangerousEnvVariables()`）等父运行时会在保留 `WAYLAND_DISPLAY`、`MESA_LOADER_DRIVER_OVERRIDE=zink` 与 `VK_DRIVER_FILES` 的同时剥离 `LD_PRELOAD`，导致 F5 调试启动的 Flutter / OpenGL / Vulkan 应用脱离 Kopper `dmabuf` 退化为 `wl_shm`（或在 Impeller 下全黑）。当 `janux` 执行 glibc 动态 ELF（`ld-linux*`）且同时存在 Wayland + Zink/Vulkan 环境变量且 `/run/user/0/libzinkkopper.so` 可读时，会自动补回 `LD_PRELOAD` 中的 `/run/user/0/libzinkkopper.so`（已包含时走零系统调用快路径；支持 `ORONIX_DISABLE_ZINK_SHIM=1` 显式关闭；绝不注入 `libvgbm.so`，亦不触碰 musl 或静态二进制）。
- **实验性 Chromium / Electron 硬件合成（独立 `libvgbm.so`，默认关闭）**：可在 **设置 → 渲染与兼容选项 → Chromium / Electron 硬件合成（实验性）** 开启，仅在宿主通过线性 `dma_heap` dmabuf 导入自检（`/run/user/0/wl-dmabuf-heap`）且 GPU 就绪时，按需向 Electron / Chromium Wayland 应用注入独立虚拟 DRM/GBM 垫片 `libvgbm.so`（终端也可通过 `oronix-vgbm <应用>` 手动调用），在不污染非 Electron 进程与集成终端的前提下解锁 `ANGLE Vulkan + zwp_linux_dmabuf_v1` 零拷贝合成（单应用支持 `ORONIX_DISABLE_VGBM=1` / `ORONIX_ENABLE_VGBM=1`）。
- **一致的 Vulkan ICD 环境**：当宿主 `dmabuf` 就绪（`/run/user/0/wl-dmabuf` 存在）时，Oronix 会在登录 Shell 与图形应用启动间保持 `VK_DRIVER_FILES` 与 `VK_ICD_FILENAMES` 同步，且**仅**在用户显式设置自定义 `vkIcd` 时才写入无门控的 `/etc/vulkan/icd.d/00-oronix-*.json`、`/etc/environment` 与 `/etc/ssh/sshd_config.d/90-oronix.conf`（对托管驱动会自动清理残留，杜绝无宿主 GPU 时硬件 ICD 泄漏导致软渲染异常）。若宿主 GPU 不可用，托管驱动自动解除钉死并平滑退回 `llvmpipe`/`lavapipe`，同时 X11 启动路径自动追加 `lvp_icd.aarch64.json` 兜底（兼容无 DRI3 的 `xwayland-satellite -glamor none`）。如需强制指定本地自定义 ICD JSON（含无 `wl-dmabuf` 下的无头 Vulkan 计算），可在 **设置 → 渲染与兼容选项 → Vulkan ICD JSON**（或对应 **实例设置（`⚙`）**）中配置。
- **硬件加速未生效时的快速排查**：
  - **性能浮窗显示 `wl_shm`**：检查宿主后端（Turnip / PanVK / 系统 Vulkan）与客体驱动是否均已生效、熔断器是否未触发，并确认未设置 `ORONIX_DISABLE_ZINK_SHIM=1`（在具备 `janux` 自动恢复前的旧版本中，VS Code 需在 `settings.json` 添加 `"dart.env": { "LD_PRELOAD": "/run/user/0/libzinkkopper.so" }` 才能覆盖 CodeLens / F5 启动）。在 Mali 设备上需确保应用沙盒可打开 `/dev/mali0` 与 `/dev/dma_heap/system`。
  - **应用在 Vulkan / Zink 下渲染异常或闪退**：检查宿主与客体是否使用同一款本机推荐变体（例如 Adreno 710/720 需在宿主与客体**双侧**均安装 `710-720-Test` 而非 `Standard`），或在该实例内临时关闭 Zink 排查。
  - **Mali PanVK 在 Linux `>= 6.0` 下触发 `vkAcquireNextImageKHR: ErrorOutOfHostMemory` 或长时掉帧**：上游未打补丁的 `panvk-kbase`（`v26.3.1` / 未合入 PR #66 的 `v27.0.0`）在 `kbase_cpu_sync_wait_one` 中存在每帧 `sync_file` FD 泄漏。建议宿主模式保持「自动」或「系统 Vulkan」（优先使用原厂 `SysVk`），在实例内运行 `oronix-doctor` 核查当前客体 `libvulkan_panfrost.so` 是否受影响，并在 **设置 → GPU 驱动** 中将客体 PanVK 升级至 `panvk-kbase-v27.0.0-oronix.1`（或更新版本）。
  - **Mali PanVK CSF 致命错误（`exception 0xc1` / `0x88`、`VK_ERROR_DEVICE_LOST` / `zink: DEVICE LOST!`）**：属于上游 `panvk-kbase` 尚未完全解决的已知问题（如 `zenithblue-oss/panvk-kbase-android#73`，在 `panvk-kbase-v26.3.1` 上可见，且不保证在 `v27.0.0-oronix.1` / Mesa 27 中彻底消除），可能在 OpenGL/Zink 负载下触发 Mali CSF 队列异常。仍建议在 **设置 → GPU 驱动** 中升级至 `panvk-kbase-v27.0.0-oronix.1`（或更新版本）以获得 Mesa 27 与 PR #66 修复；对受影响的 OpenGL 应用，可在 **实例设置（`⚙`）** 中关闭 Zink，或在对应应用的**环境变量**覆盖中设置 `LIBGL_ALWAYS_SOFTWARE=1`、`MESA_LOADER_DRIVER_OVERRIDE=swrast` 与 `GALLIUM_DRIVER=llvmpipe`。
  - **暂不支持的 GPU**：玄戒 O3（Mali-G2 v15）、PowerVR、Maleoon 与 Xclipse 默认保持 `wl_shm` 软渲染属于预期行为。

---

## GPU 快速冒烟测试与一键诊断上报

在已安装 `gpu-tools`（或 **GPU 性能基准演示** 预设）的实例终端中，可直接执行带超时保护的 7 步冒烟脚本：

```bash
oronix-gpu-smoke --report
```

或在任意 Nix 实例终端手动验证 Wayland EGL / OpenGL 呈现：

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

在天玑 / 玄戒等新机型实测反馈时，可进入 **日志与诊断 → 一键上报**（仅上传经脱敏的设备/节点/系统 Vulkan 探针与近期日志文本至 `https://oronix-doctor.honkai.today/diag`，返回短编号 `OX-XXXXXX`），或点**导出**保存本地 `.txt` 报告。关于 Adreno 830（`SM8750P`）的实测数据，请参阅 [性能实测](./benchmarks.md)。

---

## 向社区贡献新 GPU 驱动

GPU 驱动包、机型匹配规则与 Catalog v2 签名均维护在独立仓库 [`Era-Nova/oronix-gpu`](https://github.com/Era-Nova/oronix-gpu)：

- **Oronix Driver Spec v1 规范包**：每个发布压缩包内含 `oronix-driver.json` 元数据以及通过检验的 `host/libvulkan_*.so`（Android Bionic）和/或 `guest/lib/libvulkan_*.so`（Linux glibc，`RUNPATH=/run/current-system/sw/share/nix-ld/lib:$ORIGIN/lib`，`>= 16 KB` `PT_LOAD` 页对齐）。
- **CI ABI 门禁与 ECDSA 签名发布**：PR 会自动执行 ELF64 ABI / 符号版本 / 页对齐检查与机型规则测试；发布后由 Era-Nova ECDSA P-256 密钥签名生成 `catalog/v2/index.json` + `.sig`，客户端即可直接获取，无需重新构建 APK 或等待 Nix 缓存。

---

## 实验性 ARM64 Windows 应用（Box64 + Wine + DXVK）

在已配置 Turnip 与 Zink 的 `arm64-v8a` 高通 Adreno 设备上，你可以通过 [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages) 提供的 **Windows 应用 (Box64 + Wine · 实验性)** 一键预设来体验 Windows 程序。

- **工作原理**：结合 `janux` 的异构架构 ELF `binfmt` 路由、Box64、x86_64 Wine WoW64（原生 Wayland 驱动）与 DXVK（Direct3D 转 Vulkan）。首次启动会初始化 Wine 前缀与 DXVK，通常需要 1–2 分钟。
- **运行要求**：高通 Adreno GPU，且已启用宿主与客体 Turnip 以及 Zink。
- **已知注意事项**：
  - Box64 0.4.4 缺少 Wayland `data_control` / `wl_data_source` 包装，因此 Box64 客户端暂不支持高级 Wayland 剪贴板扩展。
  - 依赖内核级反作弊的程序以及部分 x86_64 Windows 软件暂不可用。
  - 完整的运行时限制请参阅 [安全与已知限制](./security-and-limitations.md)。
