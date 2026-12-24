[← README](../../README_zh.md) | [English](../gpu-acceleration.md) | 简体中文

# GPU 硬件加速（高通 Adreno）

Oronix 通过双侧 Mesa Turnip 与 Zink，为高通 Adreno 设备提供可选的 **Vulkan 1.4** 与 **OpenGL 4.6 / GLES 3.2** 硬件加速渲染——同时不在约 1.3 MB 的主 APK 内打包任何第三方 GPU 驱动二进制文件。

---

## 双侧 Turnip + Zink 的工作原理

在未 Root 的 Android 上，普通应用无法打开 `/dev/dri/renderD128`，但在高通 Adreno 设备上可以直接访问 `/dev/kgsl-3d0`。然而，厂商自带的 Android Adreno Vulkan 驱动通常未暴露 `VK_EXT_external_memory_dma_buf` 扩展，导致 Linux 客体无法绕过昂贵的 CPU 读回、直接把 GPU 缓冲交给 Android 显示合成器。

Oronix 通过**双侧 Mesa Turnip** 解决这一瓶颈：

| 层级 | 驱动 | 职责 |
| :--- | :--- | :--- |
| **Android 宿主侧** | **宿主 Turnip（Android Bionic）** | 导入客体传来的 `dmabuf` 缓冲，直接提交给 Android `ASurfaceControl` 硬件呈现（支持 UBWC 压缩与异步 `sync_fd` 同步栅栏）。 |
| **Linux 客体侧（按实例）** | **客体 Turnip（Linux glibc）** | 为 Nix 实例内提供硬件 **Vulkan 1.4** 能力，并通过 **Zink**（基于 Vulkan 的 OpenGL 实现）驱动 **OpenGL 4.6 / GLES 3.2**。 |
| **软渲染回退（非 Adreno / 未配置驱动）** | **`wl_shm` CPU 软渲染** | Mali、Xclipse、PowerVR 等非 Adreno 设备——或尚未配置 Turnip 的 Adreno 设备——无需任何设置即可自动静默运行在 `wl_shm` 软件渲染模式下。 |

---

## 分步配置指南

1. **安装宿主 Turnip（Android Bionic）**
   - 打开 **设置 → 宿主 Turnip 驱动（Android）**（位于**图形与驱动**分组下，或点击主页、实例详情页的 GPU 横幅）。
   - 从强制 SHA-256 校验的 [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) `drivers/drivers.json` 目录中选择构建版本。Oronix 会按你的 GPU、SoC 与 ROM（包含 OneUI 专用变体）自动推荐合适版本，并遵循你配置的 HTTP 代理以及 `auto` / `direct` / `custom` GitHub 镜像模式。
   - 你也可以导入本地 Android Bionic `.so` 或 AdrenoTools `.zip` 驱动包（Oronix 会自动校验 ARM64 Bionic ELF 合法性）。

2. **安装或切换客体 Turnip（Linux glibc）**
   - 打开 **设置 → 客体 Turnip 驱动（共享）**（或单个实例中的 **客体 Turnip 驱动（此实例）**），直接从 `github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>` 安装所需的客体 Turnip 变体。
   - 每个实例的驱动会原子固定到 `/nix/var/nix/gcroots/oronix/<id>/opengl-driver`，因此切换变体或升级驱动永远不会触发完整图形底座重建。
   - 随时可点击**恢复默认 Mesa**，一键将任意实例还原为上游 `nixpkgs` Mesa。

3. **使用性能浮窗验证（可选）**
   - 开启 **设置 → 性能浮窗 (GPU / FPS)**（默认关闭，关闭时零运行时开销），即可在 Linux 窗口角落显示完全穿透触摸的悬浮胶囊，实时确认 `Turnip · dmabuf` 呈现路径与帧率。

4. **自动崩溃熔断保护**
   - 如果不兼容的宿主 Turnip 驱动加载失败或发生原生崩溃，持久化**熔断器**会在下次启动时自动停用该驱动并回退至 `wl_shm` 软渲染，确保 Oronix 不会陷入闪退循环。之后你可以在宿主 Turnip 设置中更换变体或点击**重置熔断标记**。

---

## Zink 与常见问题排查

- **默认启用 Zink**：只要容器内检测到可用的 Vulkan ICD，Zink 就会自动通过 Vulkan 硬件加速 OpenGL 与 OpenGL ES 应用。如果某个特定应用出现渲染异常需要切回软件 OpenGL，可以在 **设置 → 启用 Zink (OpenGL / GLES)** 全局关闭，或在对应实例设置中单独关闭。
- **一致的 Vulkan ICD 环境**：Oronix 会在登录 Shell、图形应用启动、`/etc/vulkan/icd.d/` 与 SSH 会话间保持 `VK_DRIVER_FILES` 与 `VK_ICD_FILENAMES` 同步，确保命令行工具、桌面应用与远程会话看到的是同一份驱动。如需指向自定义的本地 ICD JSON，可在 **设置 → Vulkan ICD JSON** 中配置。
- **硬件加速未生效时的快速排查**：
  - **性能浮窗显示 `wl_shm`**：检查**宿主 Turnip** 与**客体 Turnip** 是否均已安装，并确认宿主驱动未触发熔断。
  - **应用在 Zink 下渲染异常**：尝试在该实例内临时关闭 Zink，或从在线目录换用其他 Turnip 变体。
  - **非 Adreno GPU**：Turnip 硬件加速仅支持高通 Adreno；在 Mali 等其他 GPU 上显示 `wl_shm` 软渲染属于预期行为。

---

## GPU 快速冒烟测试

在任意 Nix 实例终端内执行以下命令，即可检查当前生效的 Wayland EGL / Vulkan 驱动并运行 1080p OpenGL 渲染基准测试：

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

你也可以一键创建 **GPU 性能基准演示** 预设（见 [快速上手](./getting-started.md#官方一键预设)），直接获得现成的 `vkcube`、`vkmark` 与 `glmark2` 启动入口。关于 Adreno 830（`SM8750P`）上 `vkcube` 与 `glmark2` 的实测数据，请参阅 [性能实测](./benchmarks.md)。

---

## 实验性 ARM64 Windows 应用（Box64 + Wine + DXVK）

在已配置 Turnip 与 Zink 的 `arm64-v8a` 高通 Adreno 设备上，你可以通过 [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) 提供的 **Windows 应用 (Box64 + Wine · 实验性)** 一键预设来体验 Windows 程序。

- **工作原理**：结合 `janux` 的异构架构 ELF `binfmt` 路由、Box64、x86_64 Wine WoW64（原生 Wayland 驱动）与 DXVK（Direct3D 转 Vulkan）。首次启动会初始化 Wine 前缀与 DXVK，通常需要 1–2 分钟。
- **运行要求**：高通 Adreno GPU，且已启用宿主与客体 Turnip 以及 Zink。
- **已知注意事项**：
  - Box64 0.4.4 缺少 Wayland `data_control` / `wl_data_source` 包装，因此 Box64 客户端暂不支持高级 Wayland 剪贴板扩展。
  - 依赖内核级反作弊的程序以及部分 x86_64 Windows 软件暂不可用。
  - 完整的运行时限制请参阅 [安全与已知限制](./security-and-limitations.md)。
