# Changelog

All notable changes to Oronix are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag.
Starting from `v0.3.1`, entries are grouped under both Chinese and English into four categories (omitting empty sections): `新增功能 / Added`, `优化改进 / Improved`, `Bug 修复 / Fixed`, and `破坏性变更 / Breaking Changes`.

## Unreleased

### 中文

#### 新增功能
- **实现 Wayland `wp_presentation`（`presentation-time`）v1 高刷帧率同步协议（`wl_dispatch.c` + `wl_wire.c` + `wl_subsurface.c` + `wlbridge.c` + `WaylandServer`）**：解锁 Chromium / Electron 120/144 Hz 高刷渲染并改善 `mpv` 等播放器音画同步；将 `WaylandServer.onVsync` / `nativeVsync` 升级为透传完整 64 位 `CLOCK_MONOTONIC` `Choreographer` 纳秒时间戳（外接屏沿用 SurfaceFlinger latch 时间），严格按规范填 `seq = 0`、不伪报 `HW_CLOCK`（物理屏幕发 `VSYNC`，Aquicast 串流发 `0`），并与根窗口 / 子表面 dmabuf Mailbox（`mb_pres_fb`）、Popup 暂存帧（`held_pres_fb`）、表面热切换、`stream_culled` 后台工作区裁剪及 `attach_seq` ABA 防护协同处理 `presented`/`discarded`，未启用时保持严格 `O(1)` 零系统调用、零对象表扫描开销。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#5](https://github.com/qrzbing/oronix/pull/5) / [44a3b7d](https://github.com/qrzbing/oronix/commit/44a3b7d)，后续加固与协同 [dcee223](https://github.com/qrzbing/oronix/commit/dcee223)）
- 新增：默认关闭的 PulseAudio 麦克风采集桥接（`oronix-source`，基于 Android AAudio）— 支持 3 档 Android HAL 采集模式（语音通话 / 标准录音 / 原始未处理）、PulseAudio 实时热插拔事件、单路共享 AAudio 采集中心多流无锁扇出、增量式 `peak_detect` 电平表、抗混叠重采样、API 29–35 最小权限前台服务（`specialUse|microphone`）以及通知栏「麦克风就绪 / 正在录音」状态与一键「关闭麦克风」熔断。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#1](https://github.com/qrzbing/oronix/pull/1) / [2060329](https://github.com/qrzbing/oronix/commit/2060329)，后续加固 [6f5276e](https://github.com/qrzbing/oronix/commit/6f5276e)）

#### 优化改进
- **GPU 推荐驱动置顶与 Host / Guest 变体错配防护（`TurnipLogic` + `TurnipActivity` + `InstanceDetailActivity`）**：按设备自动将推荐 Guest 变体置顶；当宿主与客体驱动变体不一致或偏离推荐项时，在驱动管理页、安装确认弹窗与实例详情页展示针对性告警并支持一键跳转修复（自动豁免自定义本地驱动、原厂 Mesa、`off`/`system` 宿主模式及不支持的 GPU，避免误报）
- **可观测性与诊断报告增强（`wl_log.c` + `DiagnosticsCollector` + `TerminalSessionManager` + `PortalOpenUri`）**：
  - `libwlbridge.so` 新增 32 KiB 静态 BSS 进程内 `OronixWL` 日志环（纯叶子锁 `g_wl_log_lock`、Modified-UTF-8 清洗防 JNI 异常、保持惰性加载），在荣耀 MagicOS 等默认屏蔽 `logcat`/`logd` 的 OEM ROM 上自动补齐原生合成器诊断日志
  - 独立 CLI 终端的启动/失败/退出（含截断去 ANSI 的非零退出尾部输出）纳入 `AppLogStore` 与诊断统计；`OpenURI` 日志仅对回环地址保留 `:port`（其余仍剥离敏感信息）；诊断报告接入 `GPU Variant Warning:` / `variantWarn=` 告警与 `[isolated]` 进程标记
- **新增 Oronix vs TAWC 中英双语对比指南**：补充基于 OPD2413 的 ARM64 / x86_64 实测基准与架构对比文档（`docs/comparisons/tawc.md`、`docs/zh-CN/comparisons/tawc.md`）
- **外接屏启动菜单搜索回车快捷启动（`TouchpadStartMenu`）**：搜索框过滤应用时高亮首个匹配项，支持通过实体键盘 `Enter` / 小键盘回车（在 `ACTION_UP` 且未取消时关闭菜单并启动，避免修饰键/焦点泄漏）或软键盘搜索键直接启动首个匹配应用；无结果提交自动收起软键盘，并在实例列表变化时同步刷新应用网格。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#7](https://github.com/qrzbing/oronix/pull/7) / [3069e07](https://github.com/qrzbing/oronix/commit/3069e07)，后续打磨 [2a57019](https://github.com/qrzbing/oronix/commit/2a57019)）

#### Bug 修复
- **强制原生 `arm64-v8a` 运行时 ABI 门禁，拦截 `x86_64` / ARM 转译模拟器并补齐创建失败诊断日志（`MirrorLogic` + `InstanceProvisioner` + `ptybridge.c` + `GuestCommandRunner` + `DiagnosticsCollector`）**：通过交叉校验宿主内核 `uname().machine`、`SUPPORTED_64_BIT_ABIS` 与包内 `libjanux.so` 的 ELF64 `e_machine`，精准识别在 `x86_64` 模拟器经 `libndk_translation`/`libhoudini` 运行 `arm64-v8a` APK 或缺失 `libjanux.so` 的场景；在首页展示醒目架构不兼容告警横幅并在创建/重装实例与下载 Bootstrap 前给出明确弹窗拦截；同时在 `ptybridge.c` 中新增异步信号安全的 `execve` 失败 `errno` 输出、在 `InstanceProvisioner`/`GuestCommandRunner` 中补齐脱敏 `Oronix.Distro` 与 `AppLogStore` 事件日志，并在诊断报告中新增 `Runtime ABI:` 与 `Bootstrap Cache:` 字段
- **修复重负载 GPU 合成下 Wayland 子表面过早抢槽与帧序倒退（`wl_subsurface.c` + `wl_present.c` + `wlgpu_sc.c`）**：为 `wl_subsurface` dmabuf 补齐与根窗口一致的 1 槽非阻塞 Mailbox 合并（`max_busy = 3`、`age < 500 ms`），避免 Firefox WebRender 等子表面在 `CLIENT` 合成背压下阻塞 `server_loop` 或抢占在途 `sf_busy` 槽位；补齐 `wl_surface.destroy`（自身与 `p_stack`/`c_stack` 子节点）及 `client_destroy()` 的 Mailbox 释放以根除 dmabuf FD 泄漏与 20 Hz 空转，重锁后二次校验宿主 `nw` 存活，并通过显式 `pick_slot(..., wait_ms, ...)` 参数将 SHM/光标 RGBA 维持在 40 ms（阻塞 dmabuf 100 ms），补充 `wl_hud_test` / `wl_glock_decouple_test` / `wlgpu_sc_test` 回归测试。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#4](https://github.com/qrzbing/oronix/pull/4) / [381605e](https://github.com/qrzbing/oronix/commit/381605e)，后续加固 [0aa4c95](https://github.com/qrzbing/oronix/commit/0aa4c95)）
- **修复 Linux `< 6.7` 内核下 Wayland XKB 键盘映射 `MAP_SHARED` 被拒导致的 Electron 43 崩溃与 Chromium 键盘异常（`wl_jni.c` + `wl_types.h`）**：Android SELinux 禁止通过 `/proc/self/fd/<memfd>` 只读重开 `memfd`，原 `O_RDWR` + `F_SEAL_WRITE` 组合在 Linux `< 6.7` 内核上会使客户端 `mmap(PROT_READ, MAP_SHARED)` 返回 `-EPERM`；现优先在 Wayland socket 同级创建 `O_WRONLY` 临时文件、`fchmod(0400)` 后以 `O_RDONLY | O_NOFOLLOW` 重开并经 `fstat` 校验后立即 `unlink`，回退 `memfd` 路径改用 `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL`（老 `< 5.1` 内核回退 `SHRINK|GROW|SEAL`），并补充 `wl_input_gestures_test.c` 宿主 C 回归测试。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#3](https://github.com/qrzbing/oronix/pull/3) / [7313eab](https://github.com/qrzbing/oronix/commit/7313eab)，后续加固 [a34eb79](https://github.com/qrzbing/oronix/commit/a34eb79)）
- **修复 Android NDK r28c 构建 `libptybridge.so` 及桌面 Linux 宿主机 `PortalFileChooserLogicTest` 隔离问题（`ptybridge.c` + `PortalFileChooserLogicTest`）**：在 `ptybridge.c` 无条件定义 `_GNU_SOURCE` 以在 NDK r28c (API 29) 暴露 `pipe2()`；在 `PortalFileChooserLogicTest` 中清理宿主机 `DISPLAY`/`WAYLAND_DISPLAY`/`XDG_RUNTIME_DIR` 并以空临时目录作为 `PATH`，避免在装有 `/usr/bin/zenity` 的桌面 Linux 宿主机运行 `make test-java` 时弹出真实对话框挂起。感谢 [@yzqzss](https://github.com/yzqzss) 的贡献！（[#2](https://github.com/qrzbing/oronix/pull/2) / [39306fa](https://github.com/qrzbing/oronix/commit/39306fa)，[#9](https://github.com/qrzbing/oronix/pull/9) / [6ee76e9](https://github.com/qrzbing/oronix/commit/6ee76e9)）
- **修复 WebView 隔离进程退出误报及荣耀 MagicOS / 华为 EMUI `iAwareF` 后台强杀归类（`ReliabilityLogic` + `ReliabilityMonitor` + `ReliabilityUi`）**：事后退出分析自动过滤 `[ISOLATED NOT NEEDED]` / `:sandboxed_process*` 隔离进程退出记录（避免覆盖主进程退出时间戳），将 `iAwareF[SystemManager]` 后台强杀与 `SystemManagerSwipeUp`/`OneKeyClean` 多任务上滑清理从普通 `clear data` 中区分识别并给出对应保活指引，同时修复 `wasSignaled` 状态上报

### English

#### Added
- **Wayland `wp_presentation` (`presentation-time`) v1 high-refresh frame pacing (`wl_dispatch.c` + `wl_wire.c` + `wl_subsurface.c` + `wlbridge.c` + `WaylandServer`)**: unlocks 120/144 Hz rendering in Chromium/Electron and improves A/V pacing in players such as `mpv`; upgrades `WaylandServer.onVsync` / `nativeVsync` to forward full 64-bit `CLOCK_MONOTONIC` `Choreographer` nanosecond timestamps (preserving SurfaceFlinger latch timestamps on external displays), strictly emits `seq = 0` without fabricating `HW_CLOCK` (`VSYNC` on physical displays, `0` on Aquicast streams), coordinates `presented`/`discarded` across root & subsurface dmabuf Mailboxes (`mb_pres_fb`), held popup frames (`held_pres_fb`), direct surface swaps, culled Aquicast background workspaces, and `attach_seq` ABA guards, and keeps idle/unused VSync strictly `O(1)` with zero syscalls or object-table scans. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#5](https://github.com/qrzbing/oronix/pull/5) / [44a3b7d](https://github.com/qrzbing/oronix/commit/44a3b7d), follow-up hardening & synergy [dcee223](https://github.com/qrzbing/oronix/commit/dcee223))
- Added: Opt-in PulseAudio microphone capture (`oronix-source`, backed by Android AAudio) — disabled by default, with 3 Android HAL input presets (Voice Communication / Standard Recording / Unprocessed), live PulseAudio hot-plug events, a single shared AAudio capture hub fanning out lock-free across concurrent recorders, incremental `peak_detect` metering, anti-aliased downsampling, least-privilege API 29–35 foreground service typing (`specialUse|microphone`), and a foreground notification status badge with a one-tap **Disable Mic** kill-switch. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#1](https://github.com/qrzbing/oronix/pull/1) / [2060329](https://github.com/qrzbing/oronix/commit/2060329), follow-up hardening [6f5276e](https://github.com/qrzbing/oronix/commit/6f5276e))

#### Improved
- **Pinned recommended GPU Guest variant & Host/Guest mismatch guardrails (`TurnipLogic` + `TurnipActivity` + `InstanceDetailActivity`)**: pins each device's recommended Guest variant first and surfaces actionable mismatch warnings / install confirmations across GPU settings and instance details (avoiding false positives for custom local imports, stock Mesa, `off`/`system` host modes, and unsupported GPUs)
- **Observability & diagnostics report fallback (`wl_log.c` + `DiagnosticsCollector` + `TerminalSessionManager` + `PortalOpenUri`)**:
  - Added a 32 KiB static BSS in-process `OronixWL` log ring inside `libwlbridge.so` (pure leaf `g_wl_log_lock`, Modified-UTF-8 JNI sanitization, zero eager `.so` loading) so diagnostics stay populated on OEM ROMs (e.g. Honor MagicOS) that suppress `logcat`/`logd` by default
  - Logged dedicated CLI terminal open/fail/exit events (including bounded ANSI-stripped non-zero exit tails) and included them in terminal counts; retained `:port` only for loopback `OpenURI` log labels while stripping sensitive parts; wired `GPU Variant Warning:` / `variantWarn=` and `[isolated]` exit process tags into diagnostics reports
- **Bilingual Oronix vs TAWC comparison guide**: added `docs/comparisons/tawc.md` and `docs/zh-CN/comparisons/tawc.md` with OPD2413 ARM64 & x86_64 benchmarks
- **External-display Start Menu Enter-to-launch search (`TouchpadStartMenu`)**: highlights the primary matched app while filtering and launches it via hardware `Enter` / Numpad Enter (deferred to non-canceled `ACTION_UP` to prevent modifier/focus leaks) or soft-keyboard Search actions; hides the IME when submitting with no results and reloads apps if the selected instance changes while open. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#7](https://github.com/qrzbing/oronix/pull/7) / [3069e07](https://github.com/qrzbing/oronix/commit/3069e07), follow-up polish [2a57019](https://github.com/qrzbing/oronix/commit/2a57019))

#### Fixed
- **Strict native `arm64-v8a` runtime ABI gate, `x86_64` / ARM-translated emulator blocking & provisioning failure diagnostics (`MirrorLogic` + `InstanceProvisioner` + `ptybridge.c` + `GuestCommandRunner` + `DiagnosticsCollector`)**: cross-checks host kernel `uname().machine`, `SUPPORTED_64_BIT_ABIS`, and the packaged `libjanux.so` ELF64 `e_machine` to detect `x86_64` emulators running the `arm64-v8a` APK under `libndk_translation`/`libhoudini` as well as missing/corrupt `libjanux.so` installs; surfaces a Home warning banner and clear dialog blocking instance creation/reinstall and bootstrap downloads; adds async-signal-safe `execve` errno reporting to `ptybridge.c`, redacted `Oronix.Distro` + `AppLogStore` failure logging in `InstanceProvisioner`/`GuestCommandRunner`, and `Runtime ABI:` / `Bootstrap Cache:` telemetry in diagnostics reports
- **Wayland subsurface dmabuf 1-slot Mailbox & premature SurfaceFlinger slot stealing under heavy GPU load (`wl_subsurface.c` + `wl_present.c` + `wlgpu_sc.c`)**: adds 1-slot non-blocking Mailbox coalescing (`max_busy = 3`, `age < 500 ms`) to `wl_subsurface` dmabuf layers (e.g. Firefox WebRender) matching root windows so GPU `CLIENT` composition backpressure neither blocks `server_loop` nor steals in-flight `sf_busy` slots; closes all 3 subsurface teardown paths (`wl_surface.destroy` self + `p_stack`/`c_stack` children and `client_destroy()`) to prevent dmabuf FD leaks and 20 Hz poll spin, re-validates host `nw` liveness after `WLGPU_PRESENT_BUSY` relock, and parameterizes `pick_slot(..., wait_ms, ...)` so SHM/RGBA cursor uploads stay at 40 ms while blocking dmabuf waits up to 100 ms, with regression tests in `wl_hud_test`, `wl_glock_decouple_test`, and `wlgpu_sc_test`. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#4](https://github.com/qrzbing/oronix/pull/4) / [381605e](https://github.com/qrzbing/oronix/commit/381605e), follow-up hardening [0aa4c95](https://github.com/qrzbing/oronix/commit/0aa4c95))
- **Wayland XKB keymap `MAP_SHARED` `-EPERM` on Linux `< 6.7` kernels (Electron 43 SEGV / Chromium XKB errors) (`wl_jni.c` + `wl_types.h`)**: Android SELinux denies reopening `/proc/self/fd/<memfd>` `O_RDONLY`, leaving a sealed `O_RDWR` `memfd` whose `F_SEAL_WRITE` caused Linux `< 6.7` kernels to reject client `mmap(PROT_READ, MAP_SHARED)` with `-EPERM`; now stages an `O_WRONLY` file next to the Wayland socket, restricts it with `fchmod(0400)`, reopens `O_RDONLY | O_NOFOLLOW` with `fstat` inode verification, and immediately unlinks it, falling back to a `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL`-sealed `memfd` (or `SHRINK|GROW|SEAL` on `< 5.1`), with host C regression tests in `wl_input_gestures_test.c`. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#3](https://github.com/qrzbing/oronix/pull/3) / [7313eab](https://github.com/qrzbing/oronix/commit/7313eab), follow-up hardening [a34eb79](https://github.com/qrzbing/oronix/commit/a34eb79))
- **Android NDK r28c `libptybridge.so` build & desktop-host `PortalFileChooserLogicTest` isolation (`ptybridge.c` + `PortalFileChooserLogicTest`)**: unconditionally defines `_GNU_SOURCE` in `ptybridge.c` so `pipe2()` builds under NDK r28c (API 29), and clears `DISPLAY`/`WAYLAND_DISPLAY`/`XDG_RUNTIME_DIR` with an empty temporary `PATH` directory in `PortalFileChooserLogicTest` so desktop Linux hosts with `/usr/bin/zenity` never spawn live GUI dialogs during `make test-java`. Thanks to [@yzqzss](https://github.com/yzqzss) for the contribution! ([#2](https://github.com/qrzbing/oronix/pull/2) / [39306fa](https://github.com/qrzbing/oronix/commit/39306fa), [#9](https://github.com/qrzbing/oronix/pull/9) / [6ee76e9](https://github.com/qrzbing/oronix/commit/6ee76e9))
- **WebView isolated-process exit false positives & Honor MagicOS / Huawei EMUI `iAwareF` classification (`ReliabilityLogic` + `ReliabilityMonitor` + `ReliabilityUi`)**: filters out `[ISOLATED NOT NEEDED]` / `:sandboxed_process*` exits before advancing `KEY_LAST_SEEN_APP_EXIT_TS`, distinguishes `iAwareF[SystemManager]` background kills and `SystemManagerSwipeUp`/`OneKeyClean` recents swipe-ups from benign `clear data` with targeted guidance, and fixes `wasSignaled` reporting

## v0.5.4 (2026-12-25)

### 中文

#### 新增功能
- **非高通 GPU（天玑 Mali / 小米玄戒 O1）双侧 `PanVK-kbase` 与宿主系统 Vulkan（Mode 2A）硬件加速**：
  - **宿主多后端 Vulkan 合成器（`wlgpu_vk.c` + `wl_jni.c`）**：新增 `g_lifecycle_lock` 保护的无锁 `nativeInitGpu(driverPath, targetMode)` 单目标初始化接口、3-bit `WLGPU_MODE_*`（`TURNIP`/`PANVK`/`SYSVK`）状态位图与 `HudLogic` 后端标识；支持 **Mode 1**（自定义 Turnip / PanVK ICD，加载前按 `sysconf(_SC_PAGESIZE)` 动态预检 16 KB `PT_LOAD` 页对齐与 `O_NOFOLLOW`）与 **Mode 2A**（懒加载系统 `/system/lib64/libvulkan.so` + `DRM_FORMAT_MOD_LINEAR` + `VK_EXT_queue_family_foreign` + 1×1 `AHardwareBuffer` 启动自检，保持 `libwlbridge.so` 零静态 `libvulkan`/`libEGL` 依赖）
  - **多厂商驱动目录、四态宿主 GPU 模式与独立双熔断器（`TurnipLogic` + `TurnipStore` + `TurnipActivity`）**：零破坏扩展 `drivers.json`（保持 `schemaVersion: 1`，增量支持 `families.panvk`、`unsupportedRules` 与 `familyRules`），自动匹配 Mali v6–v14 / 天玑 / 玄戒 O1 并拦截暂不支持的玄戒 O3 v15 / PowerVR / Maleoon / Xclipse 防止误装黑屏；新增四态 `host_gpu_mode`（`auto`/`system`/`custom`/`off`）与独立 `HOST_SYSVK_LOCK` 系统 Vulkan 熔断器（高通 Adreno `"auto"` 行为与 `v0.5.3` 保持 100% 一致）；通过 `<rtDir>/wl-dmabuf` 标记动态控制 `PANVK_KBASE_DRI3`；泛化 `zinkkopper.c` 同时过滤 `/dev/mali0` PanVK 的 `VK_KHR_display` 扩展
- **只读 GPU / 设备节点探针与一键脱敏诊断上报**：
  - 新增零副作用只读系统 Vulkan 探针 `wlgpu_probe.c`（`nativeProbeSystemVulkan`，受 `HOST_SYSVK_LOCK` 熔断器守卫）与 `/dev/mali0`、`/dev/kgsl-3d0`、`/dev/dma_heap/system`、`/dev/dri/renderD128` 只读权限探测
  - 在 **日志 → 诊断报告** 新增一键脱敏上报（默认指向零存储 Cloudflare Worker `https://oronix-doctor.honkai.today/diag`，仅 HTTPS、禁重定向、≤ 64 KiB 截断与二次脱敏，返回 `OX-XXXXXX` 短码方便在社区/Issue 快速定位）
- **配套零编译系统体检工具 `Oronix Doctor`（`oronix-packages`）**：
  - 伴生仓上线纯 Python 3 标准库单 `.drv` 体检工具 `oronix-doctor`（内置 14 项 `janux`/GPU/Wayland/Xwayland/PulseAudio/幽灵手柄/Portal/字体/Nix 缓存确定性探针、48 列自适应手机终端摘要与加固 `127.0.0.1` Local WebUI），已内置进「桌面入门套件」与「GPU 性能基准演示」并在商店精选置顶；同步刷新内置离线种子清单并将 `oronix-doctor` 与 `oronix-gpu-smoke` 加入零编译胶水白名单

#### 优化改进
- **Nix 实例缺失图形底座（`oronix-runtime`）一键修复横幅**：`FlakeAssetSync.isRuntimeBaseMissing()` 与 `InstanceDetailActivity` 检测到 Nix 实例缺少 `runtime` GC root（如建实例中途网络中断）时，在详情页顶部展示醒目警示横幅，点击即可一键补装
- **文档与测试扩充**：更新中英双语 GPU 加速、架构与安全文档；新增 `wlgpu_vk_mode_test` 与 `zinkkopper_test` 两套 Host C 单测，并扩充 `TurnipLogicTest`、`DiagnosticsLogicTest`、`HudLogicTest`、`GuestConfigLogicTest`、`NixStoreLogicTest` 与 `wl_glock_decouple_test`

#### Bug 修复
- **修复 Firefox ≥ 155 在 Android SELinux 下的共享内存崩溃（Mozilla Bug 2045119）**：`janux`（`jx_procfs.c` / `jx_dispatch.c` / `jx_main.c`）针对 Android 10–17 SELinux 拒绝 `open("/proc/self/fd/<memfd>", O_RDONLY)`（`-EACCES`）新增严格白名单且零 TOCTOU 的 `F_DUPFD[_CLOEXEC]` 只读回退（仅放行自身 `/memfd:mozilla-ipc` + `O_RDONLY` + `F_SEAL_FUTURE_WRITE`），并补齐 `< 5.1` 老内核 `-ENOSYS` 兜底，彻底根治子进程 `IPDL protocol error: Shared memory PlatformHandle is not safe to map`（`SIGSEGV`）且无需依赖有害的 `MOZ_SHM_NO_SEALS=1`

### English

#### Added
- **Non-Adreno GPU (MediaTek Dimensity Mali / Xiaomi XRING O1) dual-side `PanVK-kbase` & Host System Vulkan (Mode 2A) acceleration**:
  - **Multi-backend Host Vulkan presenter (`wlgpu_vk.c` + `wl_jni.c`)**: added `g_lifecycle_lock`-serialized, `g_lock`-free single-target `nativeInitGpu(driverPath, targetMode)`, 3-bit `WLGPU_MODE_*` (`TURNIP`/`PANVK`/`SYSVK`) status bits, and `HudLogic` backend labels; supports **Mode 1** (custom Turnip / PanVK ICD with dynamic `sysconf(_SC_PAGESIZE)` 16 KB `PT_LOAD` alignment pre-check and `O_NOFOLLOW`) and **Mode 2A** (lazy-`dlopen` system `/system/lib64/libvulkan.so` with `DRM_FORMAT_MOD_LINEAR`, `VK_EXT_queue_family_foreign`, and 1×1 `AHardwareBuffer` startup self-test while keeping zero static `libvulkan`/`libEGL` `DT_NEEDED` in `libwlbridge.so`)
  - **Multi-vendor driver catalog, 4-state host GPU mode & independent dual circuit breakers (`TurnipLogic` + `TurnipStore` + `TurnipActivity`)**: extended `drivers.json` without breaking `schemaVersion: 1` (`families.panvk`, `unsupportedRules`, `familyRules`), matching Mali v6–v14 / Dimensity / XRING O1 while blocking unsupported Mali-G2 (v15) / PowerVR / Maleoon / Xclipse GPUs; added 4-state `host_gpu_mode` (`auto`/`system`/`custom`/`off`) and an isolated `HOST_SYSVK_LOCK` System Vulkan circuit breaker (preserving identical Qualcomm Adreno `"auto"` behavior); dynamically gates `PANVK_KBASE_DRI3` via `<rtDir>/wl-dmabuf`; generalized `zinkkopper.c` to filter `VK_KHR_display` for `/dev/mali0` PanVK ICDs as well
- **Read-only GPU / device-node probes & one-tap redacted diagnostics upload**:
  - Added side-effect-free System Vulkan probe (`wlgpu_probe.c` / `nativeProbeSystemVulkan`, guarded by `HOST_SYSVK_LOCK`) plus read-only `/dev/mali0`, `/dev/kgsl-3d0`, `/dev/dma_heap/system`, and `/dev/dri/renderD128` permission checks
  - Added one-tap redacted diagnostics upload in **Logs → Diagnostics** (defaulting to zero-storage Cloudflare Worker `https://oronix-doctor.honkai.today/diag`, HTTPS-only, no redirects, ≤ 64 KiB UTF-8 truncation, returning an `OX-XXXXXX` reference code)
- **Companion zero-compile diagnostics app `Oronix Doctor` (`oronix-packages`)**:
  - Shipped single-derivation pure-Python3 `oronix-doctor` (14 deterministic probes across `janux`, GPU, Wayland, Xwayland, PulseAudio, ghost gamepads, Portal, fonts, and Nix caches, adaptive mobile terminal summary, and hardened `127.0.0.1` local WebUI), pre-bundled in `Starter Desktop` and `GPU Benchmark Demo` and pinned in Featured Store; refreshed bundled offline preset/featured seeds and added `oronix-doctor` & `oronix-gpu-smoke` to the zero-compile glue allowlist

#### Improved
- **One-tap missing graphical base (`oronix-runtime`) repair banner**: `FlakeAssetSync.isRuntimeBaseMissing()` and `InstanceDetailActivity` now surface an actionable warning banner when a Nix instance lacks its pinned `runtime` GC root (e.g. after an interrupted setup), allowing one-tap installation
- **Documentation & test coverage**: updated bilingual GPU acceleration, architecture, and security docs; added `wlgpu_vk_mode_test` and `zinkkopper_test` C host test suites alongside expanded `TurnipLogicTest`, `DiagnosticsLogicTest`, `HudLogicTest`, `GuestConfigLogicTest`, `NixStoreLogicTest`, and `wl_glock_decouple_test`

#### Fixed
- **Firefox ≥ 155 shared-memory child crashes under Android SELinux (Mozilla Bug 2045119)**: added a strictly scoped, zero-TOCTOU `F_DUPFD[_CLOEXEC]` fallback in `janux` (`jx_procfs.c` / `jx_dispatch.c` / `jx_main.c`) for `open("/proc/self/fd/<memfd>", O_RDONLY)` `-EACCES` on own-process `/memfd:mozilla-ipc` descriptors with `F_SEAL_FUTURE_WRITE`, plus an automatic `< 5.1` kernel `-ENOSYS` fallback, resolving `IPDL protocol error: Shared memory PlatformHandle is not safe to map` (`SIGSEGV`) without requiring `MOZ_SHM_NO_SEALS=1`

## v0.5.3 (2026-12-24)

### 中文

#### 新增功能
- **Aquicast v1.3 Hyprland 风格编号多工作区（`"workspaces"`）与 v1.2 VR 1-to-N 零拷贝扇出（`"fanout"`，零 `libwlbridge.so` C 改动）**：
  - **编号多工作区协议与 4 级归属引擎（`CastProtocolLogic` + `CastAtlasLogic` + `CastServer`）**：在 `"v": 1` 上增量扩展 `"workspaces"`、`client_hello.ws`（`0` 自动分配 / `1..9` 指定）、`server_hello.ws`、`layout.wsViewers`（含重数供多端协同查看绿点）、`layout.tiles[].ws`、`viewport.ws` + 显式 `visible: []` 空工作区编码器休眠、`app_launch.ws` 与 `win_ctrl(op="move_ws")`；`CastServer` 新增纯叶子锁 `workspaceLock` 实现 4 级新窗归属（父窗/两步 `CB_PARENT`/`zenity` 逻辑父窗继承 → `appKey` 精确匹配/提示/12 s 兜底 `PendingWsLaunch` 含防误吞恢复 → 当前聚焦工作区 → `WS 1`）、原子空闲工作区分配、`move_ws` 连带子窗树迁移与跨工作区焦点/指针锁清理，并在 `sameGeometry` 快路径推进 C 层 `g_sink.layout_epoch` 防止移窗定格，同时在关闭多窗工作区聚焦窗时平滑回落同工作区兄弟窗避免误关编码器
  - **纯 JVM 协议与并集图集底座（`CastProtocolLogic` + `CastAtlasLogic`）**：保持 `"v": 1` 与 24 字节视频帧头零破坏向后兼容，新增 `"fanout"` 能力、`ERR_MAX_CLIENTS = 4004`、`client_hello`（`clientId` / `mode` / `pinWinId`）、`viewport.mode`、`layout.tiles[].claimed`、`negotiateSharedProfile` 多端异构 HEVC/H.264 交集仲裁、`OutboundQueue.offerSharedVideo` 零拷贝共享不可变载荷与 `markWaitingForKey` 晚连预热，以及 `ClientView` / `packFanOut` / `reconcileFanOut` / `isResizeOwner`（`N=1` 与 v1.1 逐像素一致零退化，`N>=2` 按 `lastInteractSeq` MRU 取最多 4 槽并集，`2×1`/`2×2` 固定图集免拖拽重开编码器，4K 且 `|V|>=3` 强制 `3840×2160@30fps` VPU/热墙护栏）
  - **1-to-N 零拷贝扇出与多会话状态隔离（`CastServer`）**：将单 `activeClient` 升级为最多 4 并发会话表（遵循严格锁序 `encoderLock → clientLock → inputLock`），支持同 `clientId` 刷新独立替换（`4003`）、老无 `clientId` 兼容单端抢占（`4003`）与满 4 槽拒绝新连（`4004 max_clients`），仅在最后一个客户端断开后才关闭 `MediaCodec`/EGL；`drainLoop` 每帧单次拷贝后零拷贝扇出至各会话独立背压队列（含每会话 `keyframe_req` 节流与 `syncLock` 合并延迟补帧，消除 0-FPS 静态桌面错峰唤醒黑屏）；全链路隔离每会话焦点、按下键集合、独占 Pointer Lock（含跨会话抢占下发 `win_meta(ptrLocked=false)` 与复焦回补）、IME 归属、主控 `resize` 仲裁、全员剪贴板广播及多会话 HTTP `/drop` `/clip/image` 访问
  - **`PortalFileChooser` 逻辑父窗吸附**：在启动容器内 `zenity`/`kdialog` 前通过 `CastServer.recordPendingChooserParent()` 记录同实例聚焦父窗及已开窗快照（5 秒 TTL），新开文件框在 `snapshotWindowsOnMain()` 中锁存 `logicalParentByWinId` 直至对话框关闭，使文件框自动弹入对应的 VR 独立子窗栈
  - **多窗口状态 UI 与双语 i18n**：新增 `CastServer.connectedClientCount()`，在 `statusSummary()`、首页警戒横幅（`GuideBanners`）、通知栏 `1003`（`LinuxService`）与 Aquicast 设置页状态卡（`SettingsDisplaySection`）展示多客户端窗口数（`N clients` / `N 个窗口`），一键停止立即断开全部客户端

#### 优化改进
- **双语文档精简与结构化拆分**：精简主页 `README.md` / `README_zh.md`，将上手指南、桌面与串流、GPU 加速、系统架构、安全模型、性能基准、方案对比与源码构建拆分整理至中英双语 `docs/` 目录

#### Bug 修复
- **修复 Aquicast 网页端点击窗口关闭按钮导致手机端 Oronix 白屏**：`CastServer.handleWinCtrl("close")` 在 `Cast-Client` 后台线程调用 `WaylandServer.requestClose()` 时直接读写主线程 `WINDOWS` `SparseArray` 并同步触发 `MainActivity` / `InstanceDetailActivity` 的 `WindowListener`，导致 `scrollHost.removeAllViews()` 在子线程清屏后抛 `CalledFromWrongThreadException` 被吞并毒化 `DecorView` 的 `PFLAG_FORCE_LAYOUT` 标记；现将 `WaylandServer.requestClose()` 的状态标记与监听器通知切回 `MAIN.post(...)`，并在 `WaylandWindowRegistry.markCloseRequested()` / `notifyWindowChanged()` 补齐主线程守卫与兜底分发

### English

#### Added
- **Aquicast v1.3 Hyprland-style numbered Multi-Workspace (`"workspaces"`) & v1.2 VR 1-to-N zero-copy fan-out (`"fanout"`, zero `libwlbridge.so` C changes)**:
  - **Numbered Multi-Workspace protocol & 4-tier attribution engine (`CastProtocolLogic` + `CastAtlasLogic` + `CastServer`)**: extends `"v": 1` additively with `"workspaces"`, `client_hello.ws` (`0` auto-assign / `1..9` explicit), `server_hello.ws`, `layout.wsViewers` (with multiplicity for collaborative peer dots), `layout.tiles[].ws`, `viewport.ws` + explicit empty-workspace `visible: []` encoder sleep, `app_launch.ws`, and `win_ctrl(op="move_ws")`; adds leaf-locked `workspaceLock` in `CastServer` for 4-tier window attribution (parent / two-step `CB_PARENT` / `zenity` logical parent inheritance → `appKey` / hint / 12 s fallback `PendingWsLaunch` with theft recovery → focused session WS → `WS 1`), atomic lowest-unviewed WS assignment, `move_ws` subtree migration with cross-workspace focus/pointer-lock cleanup, `sameGeometry` fast-path `g_sink.layout_epoch` advancement preventing 0-FPS post-move freezes, and sibling-window fallback on close to avoid spurious encoder teardowns
  - **Pure-JVM protocol & union atlas core (`CastProtocolLogic` + `CastAtlasLogic`)**: keeps `"v": 1` and the 24-byte binary video header intact, adding `"fanout"` feature negotiation, `ERR_MAX_CLIENTS = 4004`, optional `client_hello` (`clientId` / `mode` / `pinWinId`), `viewport.mode`, `layout.tiles[].claimed`, heterogeneous HEVC/H.264 intersection (`negotiateSharedProfile`), zero-copy `OutboundQueue.offerSharedVideo` + `markWaitingForKey`, and `ClientView` / `packFanOut` / `reconcileFanOut` / `isResizeOwner` (pixel-identical `N=1` v1.1 behavior, MRU 4-slot union `V = ⋃ V_i` for `N>=2`, fixed `2×1`/`2×2` atlas avoiding drag reopens, and forced `3840×2160@30fps` thermal guardrail at 4K `|V| >= 3`)
  - **1-to-N zero-copy fan-out & per-session isolation (`CastServer`)**: replaces single `activeClient` with up to 4 concurrent sessions under strict `encoderLock → clientLock → inputLock` lock ordering (`4003` same-`clientId` replacement / legacy full preemption, `4004 max_clients` without kicking live sessions, encoder teardown only when the last client disconnects); `drainLoop` allocates each frame payload once and fans out zero-copy into independent per-session queues (with per-session `keyframe_req` throttling and coalesced trailing sync timer preventing 0-FPS idle wake blackouts); isolates per-session focus, pressed keys, exclusive Pointer Lock (including synthetic preemption `win_meta(ptrLocked=false)` unlock & focus refresh), IME, master-only `resize`, broadcast text/image clipboard, and multi-session HTTP `/drop` & `/clip/image` access
  - **`PortalFileChooser` logical parent window attachment**: records same-instance focused parent + existing open window snapshot (`CastServer.recordPendingChooserParent()`, 5 s TTL) before spawning `zenity`/`kdialog` and latches `logicalParentByWinId` for the dialog's lifetime so file dialogs appear directly inside their parent VR browser window
  - **Multi-client status UI & bilingual i18n**: added `CastServer.connectedClientCount()` and updated `statusSummary()`, Home banner (`GuideBanners`), notification `1003` (`LinuxService`), and Settings status card (`SettingsDisplaySection`) to display connected client counts (`N clients` / `N 个窗口`) while keeping one-tap Stop-all teardown

#### Improved
- **Simplified README & modular bilingual documentation**: streamlined top-level `README.md` / `README_zh.md` and organized detailed guides (getting started, desktop & casting, GPU acceleration, architecture, security, benchmarks, comparison, and building) under `docs/` and `docs/zh-CN/`

#### Fixed
- **Android UI white screen when closing a Linux window from the Aquicast web tab bar**: `CastServer.handleWinCtrl("close")` previously called `WaylandServer.requestClose()` on the background `Cast-Client` thread, mutating main-thread `WaylandWindowRegistry.WINDOWS` and invoking `MainActivity` / `InstanceDetailActivity` listeners off-thread (`scrollHost.removeAllViews()` cleared views before throwing `CalledFromWrongThreadException`, leaving `PFLAG_FORCE_LAYOUT` poisoned on `DecorView`); `WaylandServer.requestClose()` now marshals `markCloseRequested` and `notifyWindowChanged` onto `MAIN.post(...)`, backed by a main-thread guard in `WaylandWindowRegistry.markCloseRequested()` and defensive main-looper dispatch in `notifyWindowChanged()`

## v0.5.2 (2026-12-24)

### 中文

#### 新增功能
- **全局默认 Linux 原生文件对话框与容器内 `zenity` / `kdialog` Portal 后端**：
  - 全局文件对话框默认切换为「Linux 原生」（**设置 → 外观与窗口 → 文件对话框**，平滑迁移旧 `ext_display_file_dialog` 偏好），不再默认导出 `GTK_USE_PORTAL=1`；仅在显式选择 Android SAF 且未处于外接投屏/Aquicast 串流时，通过 `/run/user/0/portal-use-android-filechooser` 正向标记同时导出 `GTK_USE_PORTAL=1` 与 `GDK_DEBUG=portals`（兼容 GTK 4.18–4.24）
  - 始终保持 D-Bus `org.freedesktop.portal.FileChooser` v3 接口可见，新增纯 JVM `PortalFileChooserLogic` 并在 `PortalFileChooser` 中为 Zed 等纯 Portal 应用按序调用容器内原生 Wayland 选择器（`zenity` → `kdialog`，零 Shell 注入、`GTK_USE_PORTAL=0`/`GDK_DEBUG=no-portals` 防递归、`/bin/sh` 隔离非 POSIX 登录 Shell、支持打开/多选/目录/保存与过滤器及 `CancelGate` 防 PID 复用竞态取消、`O_NOFOLLOW`+`fstat` 输出读取）；直接返回真实容器路径（零 SAF 拷贝与 `SaveWatcher` 写回开销），均未安装时弹提示并平滑回退 Android SAF
- **Aquicast 串流 X11 中文输入法回退（`CastServer` → `X11ImeBridge`）**：
  - 新增 `WaylandServer.hasActiveTextInput(winId)`（C 层 `nativeHasActiveTextInput`）与纯 JVM `CastProtocolLogic.planImeDispatch`，对未启用 `zwp_text_input_v3` 的串流 X11 窗口（WPS / Wine / Ghidra 等）自动经 `X11ImeBridge` 路由中文提交与同连接 XTEST 退格/删除（限长 512 字符、队列上限 64、支持断连/切窗即时取消、`handleKey` 忙时自动入队保序，避免快打中文+回车/退格乱序）
- **Aquicast 浏览器拖放文件入 Linux（`"file-drop"`）与双向图片剪贴板（`"image-clipboard"`）**：
  - 在 `CastServer` 新增同源 HTTP 侧信道（`POST /drop`、`POST /clip/image`、`GET /clip/image`），统一执行 `Authorization: Bearer <token>` 常时鉴权（严禁 `?token=` 查询参数）、严格 Origin/Host 与重复头校验、活跃 WS 会话校验、`MAX_CLIENT_CONNS = 16` 并发连接上限、严格 HTTP 头字节/时长防 Slowloris 及停服 `activeHttpSockets` 立即断开
  - **多文件拖放（`POST /drop`）**：零内存堆缓冲流式落盘至 `<rtDir>/dnd/cast-<batch>/`（单文件 ≤128 MiB、单批 ≤256 MiB / 16 文件、`PosixFs.ensurePrivateDirNoFollow` + 原子 `Os.open(O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC)` 防容器符号链接逃逸、60 秒废弃批回收），复用 `DndBridge.deliverCastDrop` 与 `X11DndBridge`（`X11_DND_LOCK` 串行化）同时支持 Wayland 物理像素坐标与 X11 逻辑坐标投递（单图自动双供 `text/uri-list` + `image/*`）
  - **双向图片剪贴板**：`POST /clip/image`（1 B..16 MiB）复用 `WaylandClipboardBridge.stageHostImageFromStream` 魔数校验与 4096 px / 16 MP 有界 PNG 转码（点前缀暂存进 `HOST_CLIP_LOCK` 原子重命名防并发互删 + `stillActive` 守卫停服熔断）；Linux 复制图片经 WS `clipboard_img` 推送，由 `GET /clip/image?seq=<n>` 复用 `OronixClipProvider.openValidatedFile` 安全回传
- **官方预设开箱原生文件对话框**：同步伴生仓 `oronix-packages` 的预设种子元数据（`preset-starter` 与 `preset-dev` 内置 `zenity`，`preset-kde` 内置 `kdialog`）

#### 优化改进
- **Aquicast Web 客户端检查更新交互优化**：设置页已安装按钮文案改为「检查更新」，`CastWebStore.downloadOrUpdateWithStatus` 区分版本号/包体变更与已是最新状态，并在已是最新时弹出明确提示
- **测试覆盖扩充**：纯 JVM 单测增至 **33 套**（37 个纯 JVM 类，新增 `PortalFileChooserLogicTest` 541 项校验并扩充 `CastProtocolLogicTest` / `GuestConfigLogicTest` / `DbusCodecTest` / `wl_input_gestures_test`）

#### Bug 修复
- **Wayland `zwp_text_input_v3` 首字多字节光标越界与取消拼写残留下划线**：`wl_seat.c` 新增 `utf8_floor_boundary` 替代首字回退时返回非法中间字节的 `utf8_clamp`，避免 Rust/winit/Zed 解析预编辑光标 panic；`wl_jni_input.c` 追踪 `has_preedit` 并在取消/提交时显式下发 `preedit_string(NULL, 0, 0)` 清除残留预编辑下划线
- **`WaylandWindowRegistry` 跨线程查窗安全**：新增无锁 `ConcurrentHashMap` 缓存 `WIN_X11_CACHE`，消除 `Cast-Client` 线程并发读写主线程 `SparseArray` 的竞态

### English

#### Added
- **Global Linux-native file dialogs & in-container `zenity` / `kdialog` Portal backend**:
  - Made Linux-native file dialogs the global default (**Settings → Appearance & Window → File Dialogs**, migrating legacy `ext_display_file_dialog`), removing default `GTK_USE_PORTAL=1`; only exports `GTK_USE_PORTAL=1` and `GDK_DEBUG=portals` (required for GTK 4.18–4.24) via the positive `/run/user/0/portal-use-android-filechooser` marker when Android SAF is explicitly opted in and neither external projection nor Aquicast is active
  - Kept `org.freedesktop.portal.FileChooser` v3 exposed on D-Bus so pure-portal apps like Zed work seamlessly via a new pure-JVM `PortalFileChooserLogic` and sequential in-container Wayland chooser runner (`zenity` → `kdialog`, shell-quoted argv, `GTK_USE_PORTAL=0`/`GDK_DEBUG=no-portals` anti-recursion, forced POSIX `/bin/sh`, Open/Multiple/Directory/Save + filter translation, `CancelGate` PID-reuse-safe cancellation, and `O_NOFOLLOW`+`fstat` output reads), returning real container paths directly with zero SAF staging and gracefully falling back to Android SAF with a Toast when neither binary is installed
- **Aquicast X11 IME fallback (`CastServer` → `X11ImeBridge`)**:
  - Added `WaylandServer.hasActiveTextInput(winId)` (`nativeHasActiveTextInput`) and pure-JVM `CastProtocolLogic.planImeDispatch` to route streamed X11 window CJK commits and same-transport XTEST Backspace/Delete through `X11ImeBridge` (512-char commit cap, 64-job queue cap, per-step disconnect/focus-switch cancellation, and busy-time `handleKey` ordering so fast mixed CJK + Enter/Backspace typing stays strictly in order)
- **Aquicast browser-to-Linux file drag-and-drop (`"file-drop"`) & bidirectional image clipboard (`"image-clipboard"`)**:
  - Added same-origin HTTP side-channels (`POST /drop`, `POST /clip/image`, `GET /clip/image`) to `CastServer` with constant-time `Authorization: Bearer <token>` auth (zero `?token=` query support), strict Origin/Host and duplicate-header validation, active WS session requirement, `MAX_CLIENT_CONNS = 16` connection cap, strict Slowloris-proof header byte/deadline limits, and immediate `activeHttpSockets` teardown on stop
  - **Multi-file drop (`POST /drop`)**: streams files directly to `<rtDir>/dnd/cast-<batch>/` (128 MiB/file, 256 MiB/16 files per batch, hardened against guest symlink escapes via `PosixFs.ensurePrivateDirNoFollow` + atomic `Os.open(O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC)` and 60s abandoned-batch expiry), delivering to both Wayland (physical pixel scaling) and X11 (`X11DndBridge` serialized under `X11_DND_LOCK`) with dual `text/uri-list` + `image/*` offers for single images
  - **Bidirectional image clipboard**: `POST /clip/image` (1 B..16 MiB) reuses `WaylandClipboardBridge.stageHostImageFromStream` (magic-byte sniffing, bounded 4096 px / 16 MP PNG transcode, dot-prefixed pre-commit staging renamed inside `HOST_CLIP_LOCK`, and `stillActive` kill-switch guard); guest image copies emit WS `clipboard_img` and serve via `GET /clip/image?seq=<n>` reusing `OronixClipProvider.openValidatedFile`
- **Out-of-the-box native file dialog presets**: synced bundled `presets-index.json` and `store-featured.json` seeds with `oronix-packages` (`zenity` in `preset-starter` & `preset-dev`, `kdialog` in `preset-kde`)

#### Improved
- **Aquicast Web Client check-for-updates UX**: renamed the installed Web Client action button to "Check for Updates" and added `CastWebStore.downloadOrUpdateWithStatus` so up-to-date checks display an explicit "already up to date" Toast
- **Expanded test coverage**: grew pure-JVM coverage to **33 test suites** (37 pure-JVM classes, adding `PortalFileChooserLogicTest` with 541 checks and expanding `CastProtocolLogicTest`, `GuestConfigLogicTest`, `DbusCodecTest`, and `wl_input_gestures_test`)

#### Fixed
- **Wayland `zwp_text_input_v3` mid-UTF-8 preedit cursor & lingering preedit underline**: added `utf8_floor_boundary` in `wl_seat.c` so cursors inside the first multibyte character floor cleanly to `0` instead of sending invalid UTF-8 byte offsets to Rust/winit/Zed, and tracked `has_preedit` in `wl_jni_input.c` to emit explicit `preedit_string(NULL, 0, 0)` on cancel/commit
- **Off-main-thread `WaylandWindowRegistry` safety**: added lock-free `WIN_X11_CACHE` (`ConcurrentHashMap`) so `CastServer` queries never touch main-thread `SparseArray` state concurrently

## v0.5.1 (2026-12-24)

### 中文

#### 新增功能
- **Aquicast v1.1 动态视口、Niri Mode 3 64 窗驻留与白名单 Web 启动器**：
  - **动态浏览器视口与 Mode 3 恒定画布裁剪（`stream_culled`）**：零二进制头改动扩展 `client_hello`（`vw`/`vh`/`dpr`）与 `viewport`（`w`/`h`/`dpr`/`cols`/`visible`）；`CastServer` 探测硬件 `MediaCodecInfo.VideoCapabilities`（优先等比缩放保竖屏纵横比），在 `<= 3.69 Mpx`（可选 4K `8.29 Mpx`）像素预算下结合 600 ms 拖拽迟滞与连续码率插值动态适配任意浏览器分辨率；`libwlbridge.so` 将 `nativeStreamSetLayout` 扩展至 64 窗并新增 `stream_culled` 离屏驻留（跳过离屏 `configure` 风暴、暂停 `frame_cb` 且不唤醒编码器、滚回可见立即唤醒并重提、编码器重开静默解绑 `notify_restore=0`），实现 Niri 1 列 / 2 列（64 px CTU 对齐）恒定画布零闪烁切换
  - **方案 B 外置按需 Web 客户端（`CastWebLogic` + `CastWebStore`）**：移除 APK 内置 `app/assets/cast/index.html`，改为在 **设置 → Aquicast** 按协议大版本（`v1`）从 [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) 拉取 `web/dist/web-v1.json` 与单文件 Niri 工作台（锚定仓库路径、全跳 HTTPS 禁止降级与内网 SSRF 重定向、强制 SHA-256 校验及原子落盘缓存，未安装时返回自包含双语引导页）
  - **闭合白名单 Web 应用启动器与 0 窗空态**：支持 `app_list_req`/`app_list`/`app_launch`/`app_launch_ack`，严格限定已运行实例（`LinuxService.launchAppIfRunning` 消除冷启 TOCTOU）、可见且非终端 GUI 应用（`!app.terminal`）、缓存扫描、1 次/秒限流与审计日志；`127.0.0.1`/HTTPS 默认开放，明文 LAN HTTP 默认禁用需显式开启「允许局域网远程启动应用」（开启后实时向已连接浏览器推送热解锁）
  - **首页 Aquicast 运行与局域网安全警戒横幅**：`MainActivity` + `GuideBanners` 实时展示回环监听/连接及局域网明文 HTTP 警示与对端 IP（正文绝不暴露 `#token=`），提供一键「停止 / 复制链接 / 设置」
- **Aquicast v1.1 浏览器 Pointer Lock 相对鼠标捕获（`"pointer-lock"`）与固定尺寸画面输入反算**：
  - **C 合成器主机协同 Pointer Lock（`libwlbridge.so`）**：新增 `WaylandServer.setStreamPointerLock` / `nativeStreamSetPointerLock(winId, locked)`；流模式下待浏览器确认获取 Pointer Lock 后再激活 `zwp_locked_pointer_v1`（含带 `region` 约束的坐标钳制），未锁定期间自动抑制幽灵 `relative_motion`，无缝重开编码器（`notify_restore=0`）时保持锁态不中断，同时 100% 保留本地 Android 指针捕获语义
  - **Java 协议与焦点状态桥接**：`CastProtocolLogic` / `CastAtlasLogic` / `WaylandWindowRegistry` / `CastServer` 扩展 v1.1 `"pointer-lock"` 能力、`layout.tiles[].ptrLocked`、`win_meta.ptrLocked`（不递增 `layout.epoch`）、`win_ctrl(op="ptr_lock")`、无坐标锁定鼠标按键（`kind=5/6`）与锁定态滚轮免合成 hover；支持在编码器重开或窗口滚回可见后幂等重申锁态，以及断连/切焦/隐藏/关闭时自动清理锁态
  - **固定尺寸应用等比居中（`stream_fit_*`）输入反算**：`wl_present.c` 记录 aspect-fit 居中源尺寸与黑边偏移，`wl_jni_input.c` 先以原始 tile 坐标做 `xdg_popup` 命中判定，再对主窗口指针与触控做 `unmap_stream_fit()` 反算并追踪 `ptr_view_fit` 防止跨空间伪增量

#### 优化改进
- **0 窗延迟开编与运行中任务徽标**：Aquicast 无窗口时不再空开 `MediaCodec`/EGL，关至 0 窗立即释放；`RunningTasksDialog` 展示 `Aquicast` 串流徽标；纯 JVM 逻辑单测增至 **32 套**（36 个纯 JVM 类，新增 `CastWebLogicTest`）并扩充 `wl_pointer_constraints_test` / `wl_stream_test` 回归用例

#### Bug 修复
- **Aquicast 竖横屏/缩放切换首帧光标跳变与重连首击锁鼠失效**：在 `libwlbridge.so`（`wl_jni.c`、`wl_shell.c`、`wl_present.c`、`wl_jni_input.c`）中于流布局/缩放/几何/cull/detach/attach 及 `stream_fit_*` 变化时统一清零 `c->ptr_view_valid`，消除如 `osu!` 等相对鼠标应用在竖横屏切换时的首帧跳变；`CastServer.applyStreamLayoutLocked` 补齐 `syncFocusWithLayout`，修复浏览器断开重连后首焦窗口未向 Wayland 恢复焦点导致 `osu!` 需点两次才能锁鼠的问题，并拦截被 `4003` 挤掉的旧会话继续踩踏焦点/锁态与收紧 `ControlMessage.hasPos` 数值校验
- **Aquicast 与外接投影（`ExternalDisplayController`）抢占/不恢复 Surface 冲突**：在 `libwlbridge.so` 为 `nativeStreamSetLayout` 补齐 `external_vsync` + `attach_pending` 双守卫，`CastServer` 过滤外接投影窗口并串行化首连激活，`WaylandWindowRegistry.reattachLocalWindows()` 通过 `WaylandWindowHost.onHostReattachSurface()` 在断流后自动重绑 `WaylandPresentation` Surface，停止外接投影时若 Aquicast 在线则平滑交接而不弹出本地黑屏壳
- **Aquicast 连接期间手机开新应用弹黑屏与误杀远程窗**：入流时对旧本地 `WaylandActivity` 静默剥壳（不发 `requestClose`），手机端新开 GUI 应用改停留当前页并弹 Toast 提示
- **通知栏 LAN 态谎报 `127.0.0.1`、Wi-Fi Direct `p2p0` 网卡误选及重开帧序黑屏**：修正 `LinuxService.syncCastNotification()` 如实展示 LAN IP/对端 IP；`CastProtocolLogic.selectBestLanInterfaceIpv4()` 优先选 `wlan*`/`eth*` 并排除 `p2p*`/`rmnet*`/`dummy*`；`CastServer` 严格先推送 `layout` JSON 再启动 `drainThread`/`setStreamLayout` 并在 `keyframe_req` 重放 `cachedConfig`，根治 0→1 窗与 600 ms 重开下的 MSE/WebCodecs 黑屏

### English

#### Added
- **Aquicast v1.1 dynamic viewport, Niri Mode 3 64-window residency & allowlisted Web launcher**:
  - **Dynamic browser viewport & Mode 3 constant-canvas culling (`stream_culled`)**: backward-compatible v1.1 extensions on `client_hello` (`vw`/`vh`/`dpr`) and `viewport` (`w`/`h`/`dpr`/`cols`/`visible`) with zero binary header changes; `CastServer` probes hardware `MediaCodecInfo.VideoCapabilities` (preserving portrait aspect ratios via proportional downscale first), adapting canvas resolution up to `3.69 Mpx` (`8.29 Mpx` opt-in 4K) with 600 ms resize hysteresis and continuous bitrate interpolation; `libwlbridge.so` expands `nativeStreamSetLayout` to 64 windows with `stream_culled` offscreen residency (zero offscreen `configure` storms, paused `frame_cb`, zero idle encoder wakes, instant resubmit on scroll-back, and quiet detach `notify_restore=0` on encoder reopen) for flicker-free constant-canvas Niri 1-col / 2-col (64 px CTU-aligned) switching
  - **Scheme B on-demand external Web client (`CastWebLogic` + `CastWebStore`)**: removed bundled `app/assets/cast/index.html` from the APK; **Settings → Aquicast** downloads the protocol-major-versioned (`v1`) single-file Niri Web client on demand from [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) (`web/dist/web-v1.json`) with repo-pinned URL validation, HTTPS-only non-private redirect guards, mandatory SHA-256 verification, and atomic offline caching (serving a self-contained bilingual setup page until downloaded)
  - **Closed-allowlist Web app launcher & 0-window empty state**: added `app_list_req`/`app_list`/`app_launch`/`app_launch_ack` restricted strictly to visible non-terminal GUI apps (`!app.terminal`) in already-running instances (`LinuxService.launchAppIfRunning` eliminating cold-start TOCTOU), cached scans, 1/s rate limiting, and audit logs; enabled by default for loopback/HTTPS and opt-in for plain-HTTP LAN with live unlock push on settings toggle
  - **Home Aquicast status & LAN security banner**: `MainActivity` and `GuideBanners` display loopback/LAN plain-HTTP warnings and connected peer IPs (never exposing `#token=`) with one-tap Stop / Copy URL / Settings actions
- **Aquicast v1.1 browser Pointer Lock relative mouse capture (`"pointer-lock"`) & aspect-fit input reverse-mapping**:
  - **Host-coordinated C compositor Pointer Lock (`libwlbridge.so`)**: added `WaylandServer.setStreamPointerLock` / `nativeStreamSetPointerLock(winId, locked)`; in stream mode, `zwp_locked_pointer_v1` activates only after browser lock confirmation (clamping into constrained `region` bounds when set), suppresses phantom `relative_motion` while unlocked, preserves lock across quiet encoder reopens (`notify_restore=0`), and leaves local Android pointer capture unchanged
  - **Java protocol & state bridge**: extended `CastProtocolLogic`, `CastAtlasLogic`, `WaylandWindowRegistry`, and `CastServer` with `"pointer-lock"` capability advertisement, `layout.tiles[].ptrLocked`, `win_meta.ptrLocked` (without bumping `layout.epoch`), `win_ctrl(op="ptr_lock")`, positionless locked mouse buttons (`kind=5/6`), and hover-free locked wheel dispatch; idempotently resyncs `lockedPtrWinId` after `setStreamLayout` / encoder reopen and releases lock cleanly on focus switch, hide, close, or disconnect
  - **Aspect-fit letterbox (`stream_fit_*`) input reverse-mapping**: `wl_present.c` records source dimensions and letterbox bounds for fixed-size windows; `wl_jni_input.c` hit-tests `xdg_popup` surfaces in raw tile coordinates before applying `unmap_stream_fit()` to root pointer/touch input and tracks `ptr_view_fit` to prevent cross-space phantom deltas

#### Improved
- **0-window deferred encoder startup & Running Tasks badges**: `CastServer` defers opening `MediaCodec`/EGL until a window is visible and tears it down at 0 windows; `RunningTasksDialog` shows `Aquicast` streaming badges; expanded pure-JVM suite to **32 test classes** (36 pure-JVM classes, adding `CastWebLogicTest`) and expanded `wl_pointer_constraints_test` / `wl_stream_test` coverage

#### Fixed
- **Aquicast portrait↔landscape cursor jump & reconnect first-click pointer-lock miss**: invalidated `c->ptr_view_valid` in `libwlbridge.so` (`wl_jni.c`, `wl_shell.c`, `wl_present.c`, `wl_jni_input.c`) across layout, scale, geometry, cull, detach, attach, and `stream_fit_*` transitions to eliminate relative-pointer jump spikes (e.g., `osu!` portrait↔landscape switches); added `syncFocusWithLayout` in `CastServer.applyStreamLayoutLocked` so reconnecting browsers immediately restore Wayland focus for single-click pointer lock, guarded `handleClientMessage` against superseded (`4003`) sessions stomping focus/lock state, and tightened `ControlMessage.hasPos` numeric coordinate checks
- **Aquicast vs. `ExternalDisplayController` surface preemption & non-recovery**: guarded `nativeStreamSetLayout` with `external_vsync` + `attach_pending` in `libwlbridge.so`, excluded externally hosted windows and serialized initial activation in `CastServer`, routed post-stream recovery through `WaylandWindowHost.onHostReattachSurface()` to rebind `WaylandPresentation`, and handed windows smoothly to Aquicast when external projection stops
- **Local black-screen hijack & accidental remote close**: silently detaches existing `WaylandActivity` shells when windows enter Aquicast without sending `requestClose`, and keeps phone launches on the current screen with a Toast while Aquicast is connected
- **Notification LAN `127.0.0.1` misreporting, Wi-Fi Direct `p2p0` IP mis-selection, and reopen frame-ordering blackout**: reported real LAN/peer addresses in `LinuxService.syncCastNotification()`, excluded `p2p*`/`rmnet*`/`dummy*` in `CastProtocolLogic.selectBestLanInterfaceIpv4()`, enforced `layout` JSON delivery before `drainThread` / `setStreamLayout`, and replayed `cachedConfig` on `keyframe_req`

## v0.5.0 (2026-12-24)

### 中文

#### 新增功能
- **Aquicast 多窗浏览器串流（实验性）**：
  - **共享多窗图集 EGL/GLES2 合成管线（`wlgpu_stream.c` + `wl_jni.c`）**：按需 `dlopen("libEGL.so"/"libGLESv2.so")`（`libwlbridge.so` 零静态 EGL/GLES 依赖、默认关闭零开销），支持最多 4 窗动态图集（单窗 `1920×1080`、2–4 窗默认 `2560×1440` 64 px 黑边隔离、主动散热 XR 可选 4K）、尾帧合并定时器（严格 0 FPS 空闲静默且不吞尾帧）、`nativeStreamResubmitLast` 异步鲜 IDR 重提、两阶段无锁 `wl_subsurface` 与窗内 `xdg_popup` 拍平及弹窗 `wl_callback.done` 修复，以及本地 `ASurfaceControl` 热切回（新增 `wl_stream_test.c` 宿主机 C 单测）
  - **Aquicast v1 发射端、纯 JVM 协议/图集逻辑与设置页**：新增纯 JVM `CastProtocolLogic`（24B 大端视频帧头 + 14 条 JSON 控制面、同源 Origin 校验、Drop-to-Next-IDR 有界队列、`selectBestLanIpv4`）与 `CastAtlasLogic`（含 263 项纯 JVM 单测）；`CastServer` 配置 `MediaCodec` H.264/HEVC（`BT.709`、0 B 帧、非阻塞 `CastWriter`）、按 `winId` 路由指针/滚轮/键盘/中文 IME/双向剪贴板与通知栏 `id=1003` 一键熔断；默认仅绑定 `127.0.0.1`（USB `adb forward`/头显回环走 WebCodecs），在 **设置 → Aquicast 多窗串流（实验性）** 提供显式「允许局域网 / USB 共享直连（明文 HTTP）」开关与内置离线零依赖单文件工作台 `app/assets/cast/index.html`（非安全上下文自动降级纯 TS 单帧 fMP4/MSE 渲染至同一 WebGL2 0.5 px 内缩图集管线）
- **桌面模式 / XR 2D 多窗适配与横屏触控板布局**：
  - **DeX / Android 15–16 原生桌面模式零反射自动退让**：`ExternalDisplayLogic` / `ExternalDisplayController` 基于 `UI_MODE_TYPE_DESK`、`FEATURE_PC` 与多窗/副屏状态自动识别系统桌面模式并退让，不再抢占或销毁已有原生多窗 `WaylandActivity`；外接显示设置新增三态策略（`auto` 自动退让 / `presentation` 始终单窗投屏 / `native_desktop` 始终原生多窗），`WindowDisplayOverrides` 在多窗或副屏下自动跳过锁屏方向
  - **横屏宽幅触控板与 ExpressKeys 竖条**：`TouchpadControllerActivity` 与 `TouchpadModifierBarView` 在横屏（`screenWidthDp >= 640`）切换为宽幅布局，修饰键栏转为默认左侧的纯黑 OLED 竖条并在条内提供左右镜像一键切换（自动持久化）
  - **桌面 / XR 2D 面板微适配**：为 `MainActivity`/`TerminalActivity` 补全 `resizeableActivity="true"` 与 `WaylandActivity`/`TerminalActivity` `1280×760dp` 默认 `<layout>`；放开物理键盘 `direct` 直通模式至单屏/桌面/XR 场景；`WaylandPointerController` 兜底转发非鼠标射线 Hover/滚轮事件；`CapturedMouseController` 为手机端指针捕获补齐 300 ms 超时熔断
- **Wayland 划词中键粘贴（`zwp_primary_selection_v1`）**：纯 C 实现 `zwp_primary_selection_device_manager_v1` v1 及与 `ext_data_control_v1`/`zwlr_data_control_v1` 的双向互通（兼容 `xwayland-satellite`），状态（`g_prim_sel`）与 Android 系统剪贴板彻底隔离（不触发 `CB_CLIP_*`）且对 Box64 客户端自动隐藏，同时修补异常 `receive` 路径 FD 回收（新增 `wl_primary_selection_test.c` 95 项单测）
- **Android `AudioFocus` 策略与拔耳机防社死软静音**：`libpabridge.so` 新增与客体音量正交的 `g_host_gain_q16` 128 帧线性软斜坡与活跃播放流 `0↔1` 通知（全程不断 AAudio 流）；新增纯 JVM `AudioFocusLogic` 与 `AudioFocusController`，支持三态策略（默认 `standard` / `duck_only` / `ignore`）、停播 3 秒防抖释放焦点，以及监听 `ACTION_AUDIO_BECOMING_NOISY` 在拔出有线/断开蓝牙耳机瞬间软静音并挂出低干扰通知支持一键恢复
- **Portal `OpenURI.OpenFile`（D-Bus `UNIX_FD` 传递）**：`libptybridge.so` 新增 `recvmsg(..., MSG_CMSG_CLOEXEC)` 包装，`DbusCodec` / `PortalDbusSession` 协商 `NEGOTIATE_UNIX_FD` 并解析消息附带 FD，`PortalOpenUri.OpenFile` 经 `/proc/self/fd`、`S_ISREG`/`O_NOFOLLOW` 与禁 `.ssh` 校验后复用 `OronixDocumentsProvider` 拉起宿主应用并确保全路径关闭 FD；`PortalFileChooser` 补齐 SAF 只读副本提示

#### 优化改进
- **JNI 桥接 `.so` 懒加载与架构内功**：`WaylandServer`、`PulseServer`、`GamepadServer` 改由私有静态 Holder 按需加载 `.so`，`MainActivity` 冷启零映射桥接原生库；下沉纯 JVM `core/JsonStream` 与 `core/NixCommonLogic`，清零 `distro/` 与 `gpu/` 对 `store/` 的全部反依赖并锁入 `tools/check-arch.sh` 规则 4；`DiagnosticsCollector` / `DiagnosticsLogic` 补采 Gamepad 与 Portal 运行态

#### Bug 修复
- **Multi-Resume 活跃前台焦点栈与副屏启动定向**：`WaylandTaskController` 将单 `foregroundRef` 升级为有序活跃栈（`WindowTaskMatcher.FocusStack`）并在 `WaylandActivity.onWindowFocusChanged(true)` 同步焦点，修复平板自由窗/桌面模式关闭一窗后剩余前台窗被误判后台触发 BAL 通知的问题；`launchWindow()` 在非默认显示设备上通过 `ActivityOptions.setLaunchDisplayId()` 保持新窗落在当前副屏（含异常回退）
- **`TarGzExtractor` 硬链逃逸与超大 PAX 流错位修复**：抽出纯 JVM `TarGzLogic`（含恶意用例回归测试），在 `Os.link()` 回退拷贝前严格校验 `S_ISREG` 与目标规范路径位于 `destDir` 内，并在 `readEntryBytes()` 丢弃超过 1 MiB 的剩余元数据字节后再跳过 512B 对齐填充，防止后续 tar 帧错位
- **蓝牙键盘上下左右方向键失效（如带多媒体/音量 Consumer Control 的 BLE HID 键盘）**：修复蓝牙键盘在单一 HID 描述符中合并 Consumer Control（`ABS_VOLUME` 触发 Android `SOURCE_JOYSTICK`/`AXIS_GENERIC_1`，`BTN_MISC` 经 `Generic.kl` 映射为 `KEYCODE_BUTTON_1`）时被 `GamepadServer` 误识别为虚拟手柄、进而在 `WaylandActivity` / `TouchpadControllerActivity` 中优先截获并吞掉 `KEYCODE_DPAD_*` 方向键的问题。现通过 `GamepadLogic.hasRealGamepadCapabilities()` 区分标准手柄按键、摇杆轴与通用 `BUTTON_1..4` 并排除无 `SOURCE_GAMEPAD` 的完整字母键盘，`GamepadServer` 缓存非手柄设备并在 `dispatchKeyEvent` / `dispatchGenericMotionEvent` 中直接放行，`HardwareKeyboardObserver` 同步改用 `GamepadServer.isGamepadInputDevice()` 以正确识别此类外接蓝牙键盘（补充 `GamepadLogicTest` 回归用例）

### English

#### Added
- **Aquicast multi-window browser streaming (Experimental)**:
  - **Shared multi-window atlas EGL/GLES2 sink (`wlgpu_stream.c` + `wl_jni.c`)**: lazy-`dlopen` `libEGL.so`/`libGLESv2.so` (zero static EGL/GLES `DT_NEEDED` on `libwlbridge.so`, zero overhead when disabled), supporting 1–4 windows in dynamic `1920×1080` / `2560×1440` (64 px black gutters, opt-in 4K for active-cooled XR), tail-frame coalescing timer (strict 0-FPS idle without dropping tail frames), asynchronous fresh IDR resubmit (`nativeStreamResubmitLast`), two-phase lock-free `wl_subsurface` + in-window `xdg_popup` compositing with popup `wl_callback.done` delivery, and hot switchback to local `ASurfaceControl` (with new host C suite `wl_stream_test.c`)
  - **Aquicast v1 emitter, pure-JVM protocol/atlas logic & settings UI**: added pure-JVM `CastProtocolLogic` (24B big-endian video header + 14 flat JSON messages, CSWSH Origin checks, Drop-to-Next-IDR bounded queue, `selectBestLanIpv4`) and `CastAtlasLogic` (263 combined JVM checks); `CastServer` drives H.264/HEVC `MediaCodec` (`BT.709`, 0 B-frames, non-blocking `CastWriter`), per-`winId` pointer/wheel/key/IME/clipboard routing, and a foreground notification kill-switch (`id=1003`); defaults to `127.0.0.1` loopback (`adb forward`/headset WebCodecs) with an explicit **Settings → Aquicast (Experimental)** toggle for trusted plain-HTTP LAN / USB tethering direct access paired with the embedded offline zero-dependency `app/assets/cast/index.html` client (automatic pure-TS fMP4/MSE fallback feeding the same WebGL2 0.5 px UV-inset atlas shader)
- **Desktop / XR 2D multi-window adaptations & landscape touchpad layout**:
  - **Zero-reflection DeX / Android 15–16 desktop auto-yield**: `ExternalDisplayLogic` / `ExternalDisplayController` detect native desktop mode via `UI_MODE_TYPE_DESK`, `FEATURE_PC`, and multi-window/external-display signals, yielding automatically without detaching existing `WaylandActivity` windows; added 3-state external display mode preference (`auto` / `presentation` / `native_desktop`) and skipped orientation locking in `WindowDisplayOverrides` while in multi-window or on secondary displays
  - **Landscape wide touchpad & ExpressKeys rail**: `TouchpadControllerActivity` and `TouchpadModifierBarView` switch to a wide landscape layout (`screenWidthDp >= 640`) with a pure-black OLED vertical modifier rail defaulting to the left side plus an inline left/right mirror toggle persisted in `PrefsStore`
  - **Desktop / XR 2D panel refinements**: added `resizeableActivity="true"` to `MainActivity`/`TerminalActivity` and `1280×760dp` default `<layout>` on `WaylandActivity`/`TerminalActivity`; enabled physical-keyboard `direct` passthrough on single-screen/desktop/XR hosts; added non-mouse hover/scroll fallback forwarding in `WaylandPointerController`; added a 300 ms pointer-capture timeout fuse to `CapturedMouseController` phone mode
- **Wayland primary selection (`zwp_primary_selection_v1`)**: pure-C implementation of `zwp_primary_selection_device_manager_v1` v1 with bidirectional `ext_data_control_v1`/`zwlr_data_control_v1` interop (for `xwayland-satellite`), strictly isolated (`g_prim_sel`) from Android's clipboard (never emits `CB_CLIP_*`), gated off for Box64 clients (`c->is_box64`), and hardened against `receive` FD leaks (with 95 host C checks in `wl_primary_selection_test.c`)
- **Android `AudioFocus` policies & headphone-unplug soft mute**: added orthogonal atomic `g_host_gain_q16` with a 128-frame linear soft ramp and `0↔1` active-stream notifications in `libpabridge.so` (never pausing/closing AAudio streams); added pure-JVM `AudioFocusLogic` and `AudioFocusController` with 3-state policies (`standard` default / `duck_only` / `ignore`), 3 s debounced focus release, and `ACTION_AUDIO_BECOMING_NOISY` soft-mute with a one-tap notification restore action
- **Portal `OpenURI.OpenFile` (D-Bus `UNIX_FD` passing)**: added `recvmsg(..., MSG_CMSG_CLOEXEC)` in `libptybridge.so` (with `socketpair` tests in `ptybridge_test.c`), `NEGOTIATE_UNIX_FD` handshake & FD-aware message reading in `DbusCodec`/`PortalDbusSession`, and `PortalOpenUri.OpenFile` enforcing `/proc/self/fd`, `S_ISREG`/`O_NOFOLLOW`, `.ssh` rejection, and unconditional FD cleanup; added SAF read-only copy notice in `PortalFileChooser`

#### Improved
- **Lazy JNI `.so` loading & architecture hygiene**: moved `System.loadLibrary` in `WaylandServer`, `PulseServer`, and `GamepadServer` into private static holders so `MainActivity` cold start maps zero bridge `.so`s; extracted pure-JVM `core/JsonStream` and `core/NixCommonLogic` to eliminate all `distro/` and `gpu/` dependencies on `store/` (locked in `tools/check-arch.sh` Rule 4); enriched `DiagnosticsCollector`/`DiagnosticsLogic` with live Gamepad and Portal status

#### Fixed
- **Multi-Resume foreground focus stack & secondary-display launch targeting**: replaced the single `foregroundRef` in `WaylandTaskController` with an ordered `WindowTaskMatcher.FocusStack` synced via `WaylandActivity.onWindowFocusChanged(true)`, preventing false BAL notification fallbacks when closing one of multiple resumed windows; added `ActivityOptions.setLaunchDisplayId()` targeting (with exception fallback) in `launchWindow()` so new windows stay on secondary displays
- **`TarGzExtractor` hardlink escape & oversized PAX stream framing**: extracted pure-JVM `TarGzLogic` (with regression tests), enforced `S_ISREG` and canonical `destDir` containment before hardlink fallback copies, and drained remaining payload bytes on >1 MiB PAX/LongName entries before skipping 512-byte padding
- **Bluetooth keyboard arrow keys ignored (BLE HID keyboards with Consumer Control descriptors)**: fixed an issue where Bluetooth keyboards combining a Consumer Control HID report (`ABS_VOLUME` adding Android `SOURCE_JOYSTICK`/`AXIS_GENERIC_1`, plus `BTN_MISC` mapped by `Generic.kl` to `KEYCODE_BUTTON_1`) were misclassified as virtual gamepads by `GamepadServer`, causing `WaylandActivity` / `TouchpadControllerActivity` to intercept and swallow `KEYCODE_DPAD_*` arrow keys as gamepad hat events. Added capability-aware classification in `GamepadLogic.hasRealGamepadCapabilities()` (excluding full alphabetic keyboards without `SOURCE_GAMEPAD` and requiring an X/Y analog stick before `KEYCODE_BUTTON_1..4` count as joystick evidence), cached non-gamepad devices in `GamepadServer` so `dispatchKeyEvent` / `dispatchGenericMotionEvent` never swallow their events, updated `HardwareKeyboardObserver` to use `GamepadServer.isGamepadInputDevice()`, and added regression tests in `GamepadLogicTest`

## v0.4.5 (2026-12-23)

### 中文

#### 新增功能
- **首跑 Time-to-Wow 改造与默认入门套件 `Starter Desktop` (`preset-starter`)**：
  - 首页 0 实例空态新增 4 张开箱场景卡（推荐 **桌面入门套件 Starter**、**VSCodium + Zed 开发**、**Blender + Krita 创意**、**GPU 性能基准演示**）+「更多预设 / 自定义空白实例」入口
  - `CreateInstanceActivity` 将官方预设置顶为第一区块（默认选中轻量化全开源 `starter-desktop`，`Minimal` 移至末尾，各预设展示 `轻量/中等/大型` 体量标签），并将「用户模式 + 共享 SSH」默认折叠为「高级选项」单行摘要
  - 新建实例执行模板预检全部绿灯（命中缓存或官方零编译胶水白名单、无 `unfree`/本地编译/报错）时自动跳过中间确认弹窗直通安装，全成功以 Toast 替代阻塞总结弹窗直达实例详情页
- **软件商店零等待精选目录、免索引直装与批量「全部更新 (N)」**：
  - 新增纯 JVM `StoreFeaturedLogic`、`StoreFeaturedStore` 与随 APK 内置的 6 分类双语精选种子（`app/assets/store-featured.json`，支持 `ETag` + GitHub 镜像后台静默热更）：首次进入默认 `nixos-unstable` 零等待直接逛、直接装（跨源直达 `oronix-packages` 与 `qrzbing/nur-packages` 特色包）；未下载 10 万+ 全量索引时搜索可实时过滤精选并支持「直接按属性名探测安装」
  - 为内置 `Oronix Packages` 与 `qrzbing/nur-packages` 配置预生成轻量 `store/index.json` 并接入 GitHub 镜像故障转移（远端不可用时自动回退本地 `nix search`）
  - 已安装 Tab 新增顶部批量 **「全部更新 (N)」**（`StoreBatchUpdateHelper`）：默认仅升级版本实际前移包（`!sameVersion && isForward`），预检确认框支持按需勾选同版本重建包，全程严格 `--max-jobs 0` 逐包更新，单包失败不阻断且支持失败项一键重试
- **分实例私有空间占用展示**：启用 `Instance.cachedSizeBytes`，在 **设置 → 存储与缓存** 新增「实例私有存储」分区并与共享 `/nix` 一并异步刷新持久化，清晰区分实例私有数据（`/home`、`/etc`、`/var`）与共享 `/nix` 存储，并在实例详情页副标题显示已缓存大小
- **一键脱敏诊断报告与架构指南**：
  - `AppLogStore` 补全抓取 `OronixPA`、`OronixGP`、`Oronix.Reliability`、`Oronix.Distro` logcat；新增纯 JVM `DiagnosticsLogic` 与后台采集器 `DiagnosticsCollector`，在 **日志页** 与 **稳定性与后台诊断** 页面提供「一键复制诊断报告」与「导出 `.txt`」（自动脱敏 URL/代理凭据、认证头/Cookie/Token、`/home/<user>` 与外置存储私密路径，保留设备/GPU/Turnip/幽灵进程/`ApplicationExitInfo` 与技术栈轨迹）
  - 新增仓库根文档 `AGENTS.md`，沉淀跨层架构图、6 条静态架构红线与构建测试口令
- **`janux` 进程内动态挂载表与虚拟命名空间引擎（打通 `bwrap` 与 Nix `buildFHSEnv`）**：
  - 新增独立模块 `janux/src/jx_mount.c`（编译门控 `JANUX_ENABLE_DYN_MOUNT=1`，静态模式零开销）：进程首次调用 `clone(CLONE_NEW*)` / `unshare` / `mount` / `pivot_root` / `mount_setattr` 时延迟切换为 512 槽 `.bss` 动态挂载表（256 KiB 紧凑字符串区、无锁 seqlock 读 + 抗 `fork` 自旋锁写 + 自动压缩 GC），借助内核 `fork()` CoW 自然隔离每进程视图并跨进程内 `execve()` 持久保留
  - 完整覆盖真实 `bwrap 0.13.1` 与 `nixpkgs` `buildFHSEnv` 调用链：支持目录与单文件 `MS_BIND`、`MS_BIND|MS_REC` 递归子挂载克隆、`tmpfs`（`<ipc_dir>/mnt/<pid>-<seq>` 落盘目录 + `mode=` 解析与死 PID 清理）、`proc`/`devpts`/`sysfs`、`MS_REMOUNT`、`MS_MOVE`、`mount_setattr(MOUNT_ATTR_RDONLY)`、`umount2(MNT_DETACH)`、经典与叠根 `.`/`.` 两阶段 `pivot_root`、不拦截 `close()`/`write()` 的实时 `readlink` 校验 `fd -> vpath` 侧表与 `memfd` `uid_map`/`gid_map`/`setgroups`、合成 `/proc/self/mountinfo` 与 Android SELinux `/proc/sys/kernel/overflow{u,g}id` 回退、`DMNT_RDONLY` `-EROFS` 写保护（正确处理 RO/RW 符号链接跨界与 `O_CREAT|O_EXCL` `-EEXIST` 优先级），以及按 store 条目检查子挂载保护 `nix_cache`（适配 `buildFHSEnv` 的 `--tmpfs ${glibc}/etc`）
  - **虚拟 `CLONE_NEWNET` 兼容与零 `recvfrom` 拦截 Netlink 环回 ACK**（`janux/src/jx_netlink.c`）：在虚拟网络命名空间内于抵达宿主机内核前拦截 `RTM_NEWADDR`/`RTM_NEWLINK`，以 `socketpair(AF_UNIX, SOCK_DGRAM)` + `dup3` 注入 36 字节 `NLMSG_ERROR(0)` ACK（零 `__NR_recvfrom` 拦截、零泄漏 FD、抗 `fork`/`dup`/多线程 `execve` 的 `(dev, ino)` 跟踪），配合 Android SELinux `SIOCGIFINDEX`（`AF_UNIX` → `AF_INET` / `"lo"->1`）与 `bind(AF_NETLINK, nl_pid=getpid())` 回退，开箱跑通 `bwrap --unshare-net`、`--unshare-all` 与 `--unshare-all --seccomp <fd>`（如 `glycin` 沙盒），同时保持 `unshare(CLONE_NEWTIME)` 与 `ext4`/`fuse`/`squashfs` 返回 `-EPERM`；新增第 8 测试套 `suite_mount`（覆盖真实 `bwrap`、`buildFHSEnv` 拓扑、嵌套 `bwrap`、`--unshare-all --seccomp`、`vinput` 透传、多线程压测与 `--android-sandbox-vnetns` Android Zygote/SELinux 模拟）
  - **用户态虚拟 OverlayFS（打通 `bwrap --overlay` / `--tmp-overlay` / `--ro-overlay`）**（`janux/src/jx_overlay.c`）：在 `JANUX_ENABLE_DYN_MOUNT=1` 下支持最多 32 个活跃 overlay 挂载、每挂载最多 16 层 lower 与 64 路并发合并目录流；采用 `<workdir>/.jx_wh/d_.../w_..., o_...` 无冲突 whiteout/opaque 存储（零 `mknod`、零 xattr、零 `upperdir` 污染）、`<workdir>` 临时文件 + `RENAME_NOREPLACE` 原子 copy-up、逐级 `O_PATH|O_DIRECTORY|O_NOFOLLOW` 抗跨层符号链接越狱遍历，以及零 `lseek` 拦截的合并去重 `getdents64` + `rewinddir`（未挂载 overlay 时仅单次原子读 `g_dmnt_ovl_active`，静态模式零回退）；实测通过 `bwrap 0.11.2 / 0.12.0 / 0.13.1` 全模式及 `--android-sandbox-vnetns` 模拟
- **开箱支持免 FUSE AppImage 运行**：在 `ptybridge.c`、`GuestFsSync.java`（`/etc/profile.d/zz-oronix-nix.sh`）与 `DesktopEntryLogic.java` 全路径默认导出 `APPIMAGE_EXTRACT_AND_RUN=1`（保留用户显式覆盖如 `=0`，不耦合沙盒开关），使 Type-2 AppImage 绕过 Android SELinux `/dev/fuse` 限制自动解压运行

#### 优化改进
- **`janux` 三层路径解析快路径与无回退 BPF 精简**：
  - **Layer 1（零缓存）**：新增 `RP_DEFER_LEAF` 延迟叶子 `readlinkat` + `O_NOFOLLOW`/`AT_SYMLINK_NOFOLLOW` 乐观直执（覆盖 `stat`/`newfstatat`/`statx`/`open`/`openat`/`access(F_OK)`，同步修复悬空符号链接 `O_CREAT|O_EXCL` 与 `O_DIRECTORY|O_NOFOLLOW` 返回 `ENOTDIR` 语义），并在 `!g_fake_root && !vinput` 时免拦截 `__NR_fstat`
  - **Layer 2（零残留 FD）**：对深度 $\ge 4$ 的非缓存可变路径在单次 `SIGSYS` 内使用临时 `openat(O_PATH|O_DIRECTORY|O_NOFOLLOW)` + `readlinkat("/proc/self/fd/pfd") == host_parent`（`d_path` 严格验证 0 中间符号链接）+ 相对 `pfd` 执行并立即关闭，封顶深路径开销与 Android SELinux AVC 检查次数
  - **Layer 3（跨进程一致根目录缓存）**：新增 `janux/src/jx_dir_cache.c`（编译门控 `JANUX_ENABLE_DIR_CACHE=1`，基于 `<ipc_dir>/dirgen` 1 页 `MAP_SHARED` 跨进程纪元，仅缓存 `<rootfs>` 内非符号链接目录、动态挂载模式自动隔离、只读 rootfs 自动降级）；`x86_64` 实测浅层（$D=2$）`stat`/`access`/`open_close` 提速 **1.40–1.49×**、深层（$D=7$）提速 **2.37–2.81×**、`nix_store_hit` 提速 **1.22×**，`getpid`/`pipe_rw` 1.00× 零回退，且真实 `bwrap` 容器内路径开销仍低于旧版非容器基线
- **国内 Nix 二进制缓存三级自动降级**：`MirrorLogic` 为内置国内镜像（TUNA / BFSU / USTC / NJU / CERNET）自动生成 `主镜像 (priority=10) → 互备国内镜像 (priority=20, 如 TUNA↔NJU) → cache.nixos.org (priority=40)` 降级链
- **2 处本地安全边界收口**：
  - `TermServer` `/ws` WebSocket 握手强制校验同源 `Origin`（放行无 `Origin` 的本地客户端或精确 `http://127.0.0.1:<port>` / `http://localhost:<port>`，拒绝跨站、重复 `Origin` 与 `"null"` 来源防 CSWSH）
  - Wayland `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` 改为**默认关闭**（全链路广播、`bind`、`get_data_device`、`receive`、`set_selection` 拦截并支持热切换），防止无焦点后台进程跨实例静默读取剪贴板，同时不影响常规 GUI 应用聚焦复制粘贴；在 **设置 → 兼容性与安全** 新增「命令行剪贴板访问 (`wl-copy` / `wl-paste`)」显式开关，并扩充 `wl_clipboard_test`（115 项检查）
- **移除自建音频输出切换、回归 Android 原生媒体输出路由**（净减 **4,067 行**代码）：删除应用内音频设备路由控制器、设置二级页、触控板顶栏弹窗与原生 `g_route_slots` 路由表，保留 `AAudio` 低延迟默认路由与断连指数退避自动重开机制（在系统状态栏切换蓝牙/扬声器/投屏或热插拔外设时自动无缝重连）
- **新增 `BUILD_TYPE=release/debug` 区分构建并将正式版 APK 瘦身至 ~1.14 MiB（−29%）**：release 构建启用 NDK `llvm-strip` 剥离本地符号、压缩打入 `lib/arm64-v8a/*.so`（配合 `extractNativeLibs="true"` 安装解压后仍保持 16 KB ELF 页对齐）、`d8 --release` 与 `zipalign -z`（Zopfli）；GitHub Release 与滚动 `prerelease` 现同步提供精简正式版 APK 与同签名未剥离符号的 `*-debug.apk`（可直接覆盖安装用于崩溃排查）
- 纯 JVM 逻辑单测保持 **26 套**（新增 `StoreFeaturedLogicTest` 与 `DiagnosticsLogicTest`，移除 `AudioOutputLogicTest`，共 29 个纯 JVM 零 Android 类）

#### Bug 修复
- **商店精选目录修复**：将精选列表中的 MuseScore 切换至官方 `nixos-unstable` 包
- **国内镜像缺缓存不降级直接报错（如 TUNA 半同步缺 `.narinfo`/`.nar.xz` 时安装 `fastfetch`/`mpv` 失败）**：修复 `NixStoreRepo.probePackage` 在 Stage 1 遇到瞬时错误直接返回而不进入 Stage 2 的问题，放宽 Stage 2 探测超时至 `connect-timeout 8` / `download-attempts 2`，且 `installPackage` / `buildInstallCmd` 不再因 `primaryOnly` 剥离低优先级 fallback cache（仍严格维持 `--max-jobs 0`）
- **Android Zygote seccomp 下 `set_robust_list` / `get_robust_list` 导致客体崩溃（如 ARM64 Steam `steamclient.so` 触发 `SIGSEGV`）**：在 `janux` 新增纯被动兜底模块 `src/jx_robust.c`（原生 Linux 保持零 `SIGSYS` 开销与内核原生 `exit_robust_list()`；仅在 Android Zygote 拦截 `nr=99/100` 时接管）。内置 4096 槽静态 `.bss` 哈希表（Knuth 后移删除、动态 `tgkill(..., 0)` 死 TID 回收、跨未拦截 `fork()` 抗死锁 PID 标记自旋锁、`execve`/`vfork` 复位与释放锁后再写客体内存以兼容 `PAGE_GUARD`/`protectDB`），并在 `janux/test` 中新增 `--trap-robust-list` 模拟与 9 项回归测试
- **Android 10–16 Enforcing 下 Steam 启动卡死双根因修复（真 `lsof` 鉴权失败与 Breakpad 整进程冻结）**：
  - **合成 `/proc/net/tcp` 与 `/proc/net/tcp6` 回退**（`janux/src/jx_net_tcp.c`）：以惰性 `MAP_SHARED` 共享内存 `<ipc_dir>/net_tcp`（512×64 B 槽位、跨进程 PID 标记自旋锁 + 每槽 seqlock + 死写者奇数 `seq` 读时自愈）跟踪冷路径 `bind`/`listen`/`connect`（含非阻塞 `-EINPROGRESS`）/`accept4`，严格在宿主返回 `-EACCES` 时按内核格式合成 `/proc/net/tcp[6]` 与 `/proc/(self|thread-self|<pid>)/net/tcp[6]` 并经 `/proc/<pid>/fd` 懒裁剪已关 socket 与死进程（`read`/`write`/`recvfrom`/`close` 零拦截），使真版 `lsof -P -F upnR -i TCP@127.0.0.1:<port>` 在免 Root Android SELinux 下原生通过 Steam `GetIPCConnectionDetails` 校验
  - **Breakpad `PTRACE_ATTACH`/`PTRACE_SEIZE` + `SIGSYS` 死锁防护**：在 BPF 中对 `__NR_ptrace` 仅条件匹配 `PTRACE_ATTACH`/`PTRACE_SEIZE` 默认返回 `-EPERM`（保留 `PTRACE_TRACEME`/`CONT`/`PEEK*` 零拦截，不影响 `strace <cmd>`/`gdb <cmd>`），使 Breakpad `crashhandler.so` 安全中止 dump 退出而不再吞掉 `SIGSYS` 并遗留 `SIGSTOP` 冻死整进程，同时支持初始及 `execve` 后动态环境变量 `ORONIX_ALLOW_PTRACE_ATTACH=1` 按需放行

### English

#### Added
- **First-run Time-to-Wow overhaul & new default `Starter Desktop` (`preset-starter`) preset**:
  - Replaced the 0-instance empty state in `MainActivity` with 4 curated quick-start scenario cards (recommended **Starter Desktop**, **VSCodium + Zed Dev**, **Blender + Krita Creative**, **GPU Benchmark Demo**) plus a **More presets / Custom blank instance** action
  - Reordered `CreateInstanceActivity` to place Official Presets first (defaulting to the lightweight all-FOSS `starter-desktop` preset, moving `Minimal` to the end, displaying `Light`/`Medium`/`Large` size tiers) and collapsed User Mode + Shared SSH into an expandable **Advanced options** summary card
  - Added green-light straight-through preset installation in `TemplateApplyHelper` / `TemplateLogic` for newly-created instances: skips intermediate confirmation and summary dialogs when preflight is 100% ready (cached or allowlisted Oronix glue builds with zero unfree/build/error items), preserving full dialogs whenever confirmation or error triage is needed
- **Zero-wait Store curated catalog, direct-by-attr install, prebuilt Flake indexes, and batch "Update All (N)"**:
  - Added pure-JVM `StoreFeaturedLogic`, `StoreFeaturedStore`, and a bundled 6-category bilingual curated catalog seed (`app/assets/store-featured.json` with silent background `ETag` + GitHub mirror refresh): `nixos-unstable` now opens immediately with browsable curated apps (including cross-source `oronix-packages` and `qrzbing/nur-packages` highlights), live curated search, and **direct-by-attr probe & install** without downloading the 65–85 MB full index
  - Configured prebuilt lightweight `store/index.json` URLs with GitHub mirror failover (and local `nix search` fallback) for built-in `Oronix Packages` and `qrzbing/nur-packages`
  - Added batch **Update All (N)** (`StoreBatchUpdateHelper`) to the Installed tab: defaults to real forward version upgrades (`!sameVersion && isForward`) with an opt-in checkbox for same-version rebuilds, sequential dry-run preflight, strict `--max-jobs 0` execution, per-package fault isolation, and failed-item retry
- **Per-instance private storage tracking**: wired `Instance.cachedSizeBytes` into a new **Instance Private Storage** breakdown under **Settings → Storage & Cache** (scanned asynchronously alongside shared `/nix`, clearly separating private `/home`/`/etc`/`/var` data from shared `/nix`) and displayed cached sizes in `InstanceDetailActivity`'s subtitle
- **One-tap redacted diagnostics report & `AGENTS.md`**:
  - Expanded `AppLogStore` logcat tags to capture `OronixPA`, `OronixGP`, `Oronix.Reliability`, and `Oronix.Distro`; added pure-JVM `DiagnosticsLogic` and background `DiagnosticsCollector` with **Copy Diagnostics** / **Export (.txt)** actions in `LogActivity` and **Background & Process Reliability** (redacting URL/proxy credentials, auth/cookie/token values, `/home/<user>`, and external storage subpaths while preserving device, GPU/Turnip, phantom-process, `ApplicationExitInfo`, and stack-trace details)
  - Added root contributor & AI guide [AGENTS.md](AGENTS.md) documenting cross-layer architecture, static boundary invariants, and build/test commands
- **`janux` in-process dynamic mount table & virtual namespace engine (`bwrap` and Nix `buildFHSEnv` support)**:
  - Added `janux/src/jx_mount.c` (compile-gated `JANUX_ENABLE_DYN_MOUNT=1`, zero static-mode overhead): lazily promotes static rootfs, `-b` binds, and implicit `/proc`/`/sys`/`/dev`/`/dev/shm` into a 512-entry `.bss` dynamic mount table (256 KiB compact string arena, lock-free seqlock readers, fork-safe writer spinlock, compaction GC) on the first `clone(CLONE_NEW*)`/`unshare`/`mount`/`pivot_root`/`mount_setattr`, inheriting per-process views via kernel `fork()` CoW and preserving them across in-process `execve()`
  - Covers the full real `bwrap 0.13.1` and `nixpkgs` `buildFHSEnv` syscall chain without trapping `close()` or `write()` and without issuing host mount/userns syscalls: directory & single-file `MS_BIND`, recursive `MS_BIND|MS_REC` child cloning, `tmpfs` (backed by `<ipc_dir>/mnt/<pid>-<seq>` with `mode=` parsing and stale-PID reaping), `proc`/`devpts`/`sysfs`, `MS_REMOUNT`, `MS_MOVE`, `mount_setattr(MOUNT_ATTR_RDONLY)`, `umount2(MNT_DETACH)`, classic and stacked `.`/`.` two-stage `pivot_root`, live-verified `fd -> vpath` side-table, `memfd`-backed `/proc/self/{uid_map,gid_map,setgroups}`, synthetic `/proc/self/mountinfo` and Android SELinux `/proc/sys/kernel/overflow{u,g}id` fallbacks, `DMNT_RDONLY` `-EROFS` enforcement (including RO/RW symlink crossings and `O_CREAT|O_EXCL` `-EEXIST` precedence), and per-entry `nix_cache` child-mount guards (for `buildFHSEnv`'s `--tmpfs ${glibc}/etc`)
  - **Virtual `CLONE_NEWNET` compatibility & zero-`recvfrom`-trap Netlink loopback ACK** (`janux/src/jx_netlink.c`): intercepts `RTM_NEWADDR`/`RTM_NEWLINK` before reaching the host kernel and swaps the fd onto an `AF_UNIX` `SOCK_DGRAM` `socketpair` preloaded with a 36-byte `NLMSG_ERROR(0)` ACK (zero `__NR_recvfrom` trap, zero leaked FDs, fork/dup/exec-safe `(dev, ino)` tracking), paired with Android SELinux `SIOCGIFINDEX` (`AF_UNIX` → `AF_INET` / `"lo"->1`) and `bind(AF_NETLINK, nl_pid=getpid())` fallbacks — enabling `bwrap --unshare-net`, `--unshare-all`, and `--unshare-all --seccomp <fd>` (e.g., `glycin` sandboxes) while keeping `unshare(CLONE_NEWTIME)` and `ext4`/`fuse`/`squashfs` returning `-EPERM`; added 8th `janux` test suite `suite_mount` covering real `bwrap`, `buildFHSEnv`-fidelity layouts, nested `bwrap`, `--unshare-all --seccomp`, `vinput` passthrough, multi-threaded stress, and `--android-sandbox-vnetns` Zygote/SELinux simulation
  - **Userspace virtual OverlayFS (`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay`)** (`janux/src/jx_overlay.c`): gated under `JANUX_ENABLE_DYN_MOUNT=1` with up to 32 active overlays, 16 lowers per mount, and 64 concurrent merged directory streams; stores collision-free whiteouts/opaques in `<workdir>/.jx_wh/d_.../w_..., o_...` (zero `mknod`, zero xattrs, zero `upperdir` pollution), stages regular-file copy-up atomically via `<workdir>` + `RENAME_NOREPLACE`, enforces component-by-component `O_PATH|O_DIRECTORY|O_NOFOLLOW` traversal against cross-layer symlink jail escapes, and merges `getdents64` + `rewinddir` with zero `lseek` trap (single atomic `g_dmnt_ovl_active` load when inactive, 0% static-mode regression); verified against real `bwrap 0.11.2 / 0.12.0 / 0.13.1` and `--android-sandbox-vnetns`
- **Out-of-the-box FUSE-less AppImage execution**: exports `APPIMAGE_EXTRACT_AND_RUN=1` by default across `ptybridge.c`, `GuestFsSync.java` (`/etc/profile.d/zz-oronix-nix.sh`), and `DesktopEntryLogic.java` (preserving explicit user overrides such as `=0` and decoupled from sandbox toggles) so Type-2 AppImages run without `/dev/fuse` on Android

#### Improved
- **`janux` 3-layer path resolution fast-paths & zero-regression BPF trim**:
  - **Layer 1 (zero-cache)**: added `RP_DEFER_LEAF` deferred leaf `readlinkat` + optimistic `O_NOFOLLOW`/`AT_SYMLINK_NOFOLLOW` execution across `stat`/`newfstatat`/`statx`/`open`/`openat`/`access(F_OK)` (fixing POSIX `O_CREAT|O_EXCL` on dangling symlinks and Linux `O_DIRECTORY|O_NOFOLLOW` `ENOTDIR` fallback) and omitted `__NR_fstat` from BPF when `!g_fake_root && !vinput`
  - **Layer 2 (zero hidden FDs)**: ephemeral in-handler `openat(O_PATH|O_DIRECTORY|O_NOFOLLOW)` + `readlinkat("/proc/self/fd/pfd") == host_parent` (`d_path` proof of zero intermediate symlinks) + `pfd`-relative leaf execution for deep (`depth >= 4`) uncached paths, immediately closed before returning from `SIGSYS`
  - **Layer 3 (cross-process coherent rootfs dir cache)**: added `janux/src/jx_dir_cache.c` (compile-gated `JANUX_ENABLE_DIR_CACHE=1`, 1-page `MAP_SHARED` `<ipc_dir>/dirgen` epoch, caching only non-symlink directories inside `g_rootfs`, auto-disabled in dynamic mount mode or on read-only rootfs); speeds up `x86_64` shallow ($D=2$) `stat`/`access`/`open_close` by **1.40–1.49×**, deep ($D=7$) paths by **2.37–2.81×**, and `nix_store_hit` by **1.22×** with **1.00×** hot-path parity (`getpid`/`pipe_rw`), keeping even real `bwrap` container path ops faster than the previous non-container baseline
- **3-tier domestic Nix binary cache fallback**: `MirrorLogic` now configures a paired domestic backup mirror (`priority=20`, e.g., `TUNA ↔ NJU`) between the primary CN mirror (`priority=10`) and `cache.nixos.org` (`priority=40`)
- **2 local security hardenings**:
  - `TermServer` `/ws` handshake now validates WebSocket `Origin` via `DiagnosticsLogic.isAllowedTermWsOrigin` (allowing absent Origin or exact `http://127.0.0.1:<port>` / `http://localhost:<port>`, rejecting cross-origin, duplicate `Origin`, and `"null"` origins against CSWSH)
  - Wayland `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` are now **disabled by default** (enforced across advertisement, `bind`, `get_data_device`, `receive`, `set_selection`, and live toggling) to prevent unfocused background cross-instance clipboard snooping without affecting normal focused GUI copy/paste; added an explicit **CLI clipboard access (`wl-copy` / `wl-paste`)** toggle under **Settings → Compatibility & Security** and expanded `wl_clipboard_test` (115 checks)
- **Removed custom audio output routing in favor of Android's native media output switcher** (−4,067 net lines): removed the in-app audio device routing controller, settings subpage, touchpad toolbar popup, and native `g_route_slots` route table while keeping low-latency default `AAudio` routing and exponential-backoff disconnect reopen (seamless recovery across system media switcher changes and device hotplug)
- **Added `BUILD_TYPE=release|debug` builds and shrunk the release APK to ~1.14 MiB (−29%)**: release builds now apply NDK `llvm-strip`, DEFLATE-compressed `lib/arm64-v8a/*.so` (preserving 16 KB ELF page alignment when extracted via `extractNativeLibs="true"`), `d8 --release`, and `zipalign -z` (Zopfli); GitHub Releases and rolling pre-releases now publish both the compact release APK and a same-signature `*-debug.apk` (unstripped native symbols & debug DEX, in-place installable for crash diagnostics)
- Pure-JVM unit test coverage stands at **26 suites** (added `StoreFeaturedLogicTest` and `DiagnosticsLogicTest`, removed `AudioOutputLogicTest`; 29 pure-JVM zero-Android classes)

#### Fixed
- **Store featured catalog**: switched the featured MuseScore entry to the official `nixos-unstable` package
- **Domestic Nix mirror misses failing instead of falling back to secondary caches (e.g., TUNA missing `.narinfo`/`.nar.xz` on `fastfetch`/`mpv`)**: fixed `NixStoreRepo.probePackage` short-circuiting Stage 1 transient errors before Stage 2, relaxed Stage 2 probe timeouts to `connect-timeout 8` / `download-attempts 2`, and stopped `installPackage` / `buildInstallCmd` from stripping fallback substituters when `primaryOnly` was set (preserving `--max-jobs 0`)
- **Guest crashes under Android Zygote seccomp blocking `set_robust_list` / `get_robust_list` (e.g., ARM64 Steam `steamclient.so` `SIGSEGV`)**: added a pure passive fallback module `src/jx_robust.c` in `janux` (zero `SIGSYS` overhead and native kernel `exit_robust_list()` preserved on Linux; activated only when Android Zygote traps `nr=99/100`). Uses a process-private 4096-slot `.bss` hash table with Knuth backward-shift deletion, dynamic `tgkill(..., 0)` dead-TID reaping, a PID-tagged fork-safe spinlock, `execve`/`vfork` resets, and lock-free guest-memory writes compatible with `PAGE_GUARD`/`protectDB`, covered by a new `--trap-robust-list` harness mode and 9 regression tests in `janux/test`
- **Steam launch hang on Android 10–16 Enforcing (real `lsof` auth rejection & Breakpad `SIGSTOP` freeze)**:
  - **Synthetic `/proc/net/tcp` & `/proc/net/tcp6` fallback** (`janux/src/jx_net_tcp.c`): lazily maps `<ipc_dir>/net_tcp` (`MAP_SHARED`, 512×64 B slots, PID-tagged cross-process atomic spinlock + per-slot seqlock with `SIGKILL` odd-`seq` recovery) tracking cold `bind`/`listen`/`connect` (including non-blocking `-EINPROGRESS`)/`accept4` calls, and synthesizes kernel-format `/proc/net/tcp[6]` and `/proc/(self|thread-self|<pid>)/net/tcp[6]` strictly on host `-EACCES` with lazy `/proc/<pid>/fd` liveness pruning (zero `read`/`write`/`recvfrom`/`close` traps), enabling unmodified `lsof -P -F upnR -i TCP@127.0.0.1:<port>` to pass Steam `GetIPCConnectionDetails` authentication natively
  - **Breakpad `PTRACE_ATTACH`/`PTRACE_SEIZE` + `SIGSYS` deadlock guard**: conditionally traps `__NR_ptrace` strictly for `PTRACE_ATTACH`/`PTRACE_SEIZE` (leaving `PTRACE_TRACEME`/`CONT`/`PEEK*` untrapped so `strace <cmd>`/`gdb <cmd>` still work) and returns `-EPERM` by default so Breakpad crash dumpers abort cleanly instead of dropping `SIGSYS` and leaving `SIGSTOP` queued across all threads; opt-in via initial or `execve`-scoped `ORONIX_ALLOW_PTRACE_ATTACH=1`

## v0.4.4 (2026-12-23)

### 中文

#### Bug 修复
- **关键回归修复（`libzinkkopper.so` 导致 Guest 进程 `SIGSEGV` / `code=139`）**：修复 `v0.4.3` 将 `minSdk` 升至 29 后，Android NDK 29 Clang 自动向 `ld.lld` 注入 `--use-android-relr-tags --pack-dyn-relocs=relr`、将 `.init_array` 写入 Android 私有标签 `DT_ANDROID_RELR`（`0x6fffe000`）的问题——该标签不被 Linux 客体 glibc / musl 动态链接器识别，导致所有预加载 `/run/user/0/libzinkkopper.so` 的客体进程在进入 `main()` 前立即空基址跳转触发 `SIGSEGV`（`code=139`）。现为 `libzinkkopper.so` 追加 `-Wl,--pack-dyn-relocs=none -fno-sanitize=shadow-call-stack -mbranch-protection=none` 恢复标准 `R_AARCH64_RELATIVE` 重定位，并在 `Makefile` 与 CI 中新增 `readelf -d/-S` 防回归门禁拦截任何 Android 私有重定位与 `RELR` 段

#### 优化改进
- **独立运行时正式更名为 `janux` 并完成全栈模块化**：
  - 将 freestanding `static-pie` 进程内 Linux 运行时由 `lkernel` 更名为 **`janux`**（`lkernel/` → `janux/`、`liblkernel.so` → `libjanux.so`、`include/jx_*.h`、`src/jx_*.c`、`JANUX_ENABLE_*`），重构为零 Android / 零 JDK 依赖的 Unity Build 独立子引擎（16 个拓扑分层模块、独立 `Makefile` / `janux.mk` 编译特性门控与 `janux/README.md`）
  - 以模块化 7 套件 C 回归测试与微基准（`janux/test/run.sh`：覆盖 `fs`、`proc`、`sig`、`sysv`、`execmod`、`android`、`vinput`）替换旧版单文件 `test.sh`，并在 ARM64 CI 中加入 `gcc` / `clang` 与多组合特性门控 `-Werror` 构建矩阵
- **原生 JNI 与多语言资源模块化**：
  - 将 `app/jni/` 重组为 `wayland/`、`gpu/`、`audio/`、`pty/`、`gamepad/` 5 个子系统（`wlbridge` 拆为 16 个 C 模块，`wlgpu` 拆为 3 模块，`pabridge` 拆为 5 模块），统一 Wayland 宿主测试脚手架与 `.o`/`.d` 增量构建缓存，新增 `wlgpu_sc_test` 与 `ptybridge_test`（共 **13 套宿主 C 单测**）
  - 将 `app/i18n/` 单文件翻译拆分为按语种与业务域组织的 `<tag>/_meta.json` + 10 个模块 JSON 文件，升级 `I18nCompiler.java` 校验跨文件重键与格式占位符，并确保跨子包 `public final class S` 编译期内联后在 `classes.dex` 仍保持 **0 字节**
- **Android Java 层全量架构重构、微型 UI DSL 与子包边界锁死**：
  - 抽离 8 个跨屏共享输入/显示引擎（`StylusSessionController`、`CapturedMouseController`、`TrackpadSessionAdapter`、`TouchEmulationController`、`TrackpadGestureController`、`ModifierBarTouchBinder`、`OplusPencilReceiver`、`HudPoller`），解体 `TouchpadControllerActivity`（4,196 → 883 行）、`WaylandPointerController`、`ExternalStylusController`、`WaylandImeController`、`ExternalDisplayController`（以单一 5 态 `enum State` 取代 4 布尔值）与 `WaylandWindowRegistry`（统一 7 字段 4 级继承优先级的 `WindowDisplayOverrides` 与异步 `WindowIconResolver`）
  - 解体 `Distro`、`DesktopLogic`、`LinuxService`（将独立 CLI PTY 收回 `TerminalSessionManager` 彻底消除对 `TerminalActivity` 的反向依赖）、`PortalBridge`（与 `DndBridge` 共享 `SafPathResolver`）及 `DndLogic`/`X11ImeBridge`（共享纯 JVM `X11WireCodec` 与 `XdndClientSession`），并移除全部临时转发壳（净删 1,200+ 行），纯 JVM 单测扩充至 **25 套**
  - 搭建纯 Java 11 零 AndroidX 微型 UI DSL 底座（`OronixActivity`、`FormBuilder`、`SelectionDialog`、`AsyncActionRunner`、`GuideBanners`、`WindowSizePickerView`），将 `SettingsSectionActivity`（2,291 → 193 行）拆为 5 个独立设置控制器，并将全应用标准页面与弹窗（含 `StoreActivity` 拆出带 `ViewHolder` 的 `StoreListAdapter` 与 `StorePackageDialog`，完整保留 NixStore 回滚/探针能力）全部迁移，**清零全仓 62 处遗留 `AlertDialog` 与 `Spinner`**
  - 将全部 150 个 Java 类划入根包（12 个 Manifest / JNI / i18n 锚点，保障老版本覆盖安装图标、桌面快捷方式与 SAF 零损耗）与 **11 个业务子包**（`core/`、`distro/`、`store/`、`template/`、`gpu/`、`platform/`、`portal/`、`x11/`、`input/`、`display/`、`ui/`），收紧 **47 个内部协作类为包私有**，并新增零依赖静态架构门禁 `tools/check-arch.sh` 接入 `make test-java` 与 CI，强制锁死 `core/` 边界、`store/`（NixStore）独立隔离、28 个纯 JVM 类零 `android.*` 与零 AndroidX 约束

#### 破坏性变更
- **仅影响源码构建与翻译贡献者（Android APK 覆盖升级 100% 兼容无损）**：
  - 独立运行时目录、构建目标与编译开关由 `lkernel` 更名为 `janux`（`lkernel/` → `janux/`、`liblkernel.so` → `libjanux.so`、`make lkernel` / `test-lkernel` / `bench-lkernel` / `LKERNEL_ENABLE_*` → `make janux` / `test-janux` / `bench-janux` / `JANUX_ENABLE_*`）
  - `app/i18n/` 移除旧版单文件 `<tag>.json` 支持，翻译贡献需采用 `<tag>/_meta.json` + `<tag>/<module>.json` 模块化目录结构

### English

#### Fixed
- **Critical regression fix (`libzinkkopper.so` causing `SIGSEGV` / `code=139` in Linux guests)**: fixed a `v0.4.3` binary regression introduced when raising `minSdk` to 29—Android NDK 29 Clang automatically passed `--use-android-relr-tags --pack-dyn-relocs=relr` to `ld.lld`, emitting `DT_ANDROID_RELR` (`0x6fffe000`) for `.init_array`. Because Linux guest glibc/musl dynamic linkers ignore Android-private RELR tags, every guest process with `LD_PRELOAD=/run/user/0/libzinkkopper.so` jumped to an un-rebased offset before `main()` and crashed with `SIGSEGV` (`code=139`). Added `-Wl,--pack-dyn-relocs=none -fno-sanitize=shadow-call-stack -mbranch-protection=none` to restore standard `R_AARCH64_RELATIVE` relocations and added `readelf -d/-S` build/CI gates rejecting any `ANDROID_REL`/`RELR` tags or sections

#### Improved
- **Renamed freestanding runtime `lkernel` → `janux` with full standalone modularization**:
  - Renamed `lkernel` to **`janux`** across the codebase (`lkernel/` → `janux/`, `liblkernel.so` → `libjanux.so`, `include/jx_*.h`, `src/jx_*.c`, `JANUX_ENABLE_*`) and reorganized it into a self-contained, zero-Android/zero-JDK Unity Build engine (16 topologically layered C modules, standalone `Makefile` / `janux.mk` feature gates, and `janux/README.md`)
  - Replaced the monolithic `test.sh` with a modular 7-suite C regression runner and microbenchmark (`janux/test/run.sh`: `fs`, `proc`, `sig`, `sysv`, `execmod`, `android`, `vinput`) and added a native ARM64 CI build matrix covering `gcc`/`clang` and feature-gate `-Werror` builds
- **Modularized native JNI subsystems and i18n assets**:
  - Reorganized `app/jni/` into 5 subsystems (`wayland/`, `gpu/`, `audio/`, `pty/`, `gamepad/`, decomposing `wlbridge` into 16 modules, `wlgpu` into 3, and `pabridge` into 5), unified the host Wayland test harness with cached `.o`/`.d` compilation, and added `wlgpu_sc_test` and `ptybridge_test` (**13 host C test suites**)
  - Split `app/i18n/` into per-language modular directories (`<tag>/_meta.json` + 10 domain JSON files) with cross-file duplicate key checks in `I18nCompiler.java`, while keeping `public final class S` compile-time inlined at **0 bytes** in `classes.dex` across all subpackages
- **Full Android Java modularization, zero-AndroidX Micro UI DSL, and enforced package boundaries**:
  - Extracted 8 shared cross-screen input/display engines (`StylusSessionController`, `CapturedMouseController`, `TrackpadSessionAdapter`, `TouchEmulationController`, `TrackpadGestureController`, `ModifierBarTouchBinder`, `OplusPencilReceiver`, `HudPoller`) and decomposed `TouchpadControllerActivity` (4,196 → 883 lines), `WaylandPointerController`, `ExternalStylusController`, `WaylandImeController`, `ExternalDisplayController` (single 5-state `enum State` replacing 4 booleans), and `WaylandWindowRegistry` (unified 7-field `WindowDisplayOverrides` inheritance and async `WindowIconResolver`)
  - Decomposed `Distro`, `DesktopLogic`, `LinuxService` (moving standalone CLI PTY management into `TerminalSessionManager` to eliminate the reverse dependency on `TerminalActivity`), `PortalBridge` (sharing `SafPathResolver` with `DndBridge`), and `DndLogic`/`X11ImeBridge` (sharing pure-JVM `X11WireCodec` and `XdndClientSession`), then removed all temporary compatibility facades (−1,200+ net lines) and expanded pure-JVM unit tests to **25 suites**
  - Built a pure Java 11, zero-AndroidX Micro UI DSL (`OronixActivity`, `FormBuilder`, `SelectionDialog`, `AsyncActionRunner`, `GuideBanners`, `WindowSizePickerView`), split `SettingsSectionActivity` (2,291 → 193 lines) into 5 focused section controllers, and migrated all standard pages and dialogs (including `StoreActivity` with `ViewHolder`-backed `StoreListAdapter` and `StorePackageDialog`, preserving all NixStore rollback/probe capabilities), **eliminating all 62 legacy `AlertDialog` and `Spinner` usages**
  - Organized all 150 Java classes into root Manifest/JNI/i18n anchors (12 classes kept in `today.honkai.oronix` for lossless in-place upgrades of icons, shortcuts, and SAF mounts) plus **11 domain subpackages** (`core/`, `distro/`, `store/`, `template/`, `gpu/`, `platform/`, `portal/`, `x11/`, `input/`, `display/`, `ui/`), tightened **47 internal collaborators to package-private**, and added a zero-dependency static architecture boundary gate (`tools/check-arch.sh`, wired into `make test-java` & CI) enforcing `core/` boundaries, `store/` (NixStore) isolation, 28 pure-JVM zero-Android classes, and zero AndroidX/legacy widgets

#### Breaking Changes
- **Source builders & translation contributors only (in-place Android APK upgrades from `v0.4.3` remain 100% compatible)**:
  - Renamed the standalone runtime directory, Make targets, and feature flags from `lkernel` to `janux` (`lkernel/` → `janux/`, `liblkernel.so` → `libjanux.so`, `make lkernel` / `test-lkernel` / `bench-lkernel` / `LKERNEL_ENABLE_*` → `make janux` / `test-janux` / `bench-janux` / `JANUX_ENABLE_*`)
  - Dropped legacy single-file `app/i18n/<tag>.json` translations in favor of modular `<tag>/_meta.json` + `<tag>/<module>.json` directories

## v0.4.3 (2026-12-23)

### 中文

#### 新增功能
- 新增实验性 ARM64 **Windows 应用栈（Box64 + Wine + DXVK）**与外部包生态 [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages)：将 `box64-wine`（Box64 0.4.4 + RPATH 修补 aarch64 包装库 + x86_64 Wine 11.0 WoW64 `winewayland.drv` + 64/32 位 DXVK 及 `oronix-box64`/`oronix-wine`/`oronix-dxvk-setup`/`oronix-wine-run`/`oronix-wine-dxvk` 工具）与官方 `preset-*` 预设包外置为内置远程 Flake 源 **Oronix Packages**（绑定 `Honkai Cachix` 缓存并支持零编译两阶段胶水安装）；`lkernel` 同步新增用户态异构 ELF `binfmt` 路由（`ORONIX_BINFMT_X86_64`）、SELinux `mprotect(PROT_EXEC)` 原子 `mremap` 回退（带双护卫页防 `vma_merge`）、精确 `PT_LOAD` / `ET_EXEC` 预提交校验、32 槽 scratch 池与 SysV 1024 槽孤儿回收
- 新增免 Root **虚拟手柄桥接子系统**（`libgpbridge.so` + `lkernel_vinput` + `GamepadServer` / `GamepadLogic` / `GamepadApi31`）：最多支持 16 路 Android 实体手柄通过独立 `/dev/input/event*`、`/sys/class/input` 与 `NETLINK_KOBJECT_UEVENT` 热插拔合成映射至 Linux 客体，支持 Android 12+（API 31）`FF_RUMBLE` 震动回传及 **设置 → 游戏手柄** 死区与键位布局配置
- 重构**官方预设目录**与 **Turnip 驱动双侧解耦管线**：
  - 官方预设改由 `oronix-packages/templates/index.json` 驱动（APK 内置 9 KB 离线种子 + 顶栏 `ETag` / 镜像故障转移热刷新），支持 7 套双语预设一键单次安装 `oronix-packages#preset-*`
  - **Host Turnip（Android Bionic）** 保留只读 `0444`、内容哈希命名、ELF 校验、`dlopen` 崩溃熔断器与本地 `.so`/`.zip` 导入，切换为静态 `drivers/drivers.json` 清单（强制 SHA-256 校验与 JSON 驱动设备变体推荐规则）
  - **Guest Turnip（Linux glibc）** 直接通过外部 Flake（`github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>`）原子切换 `/nix/var/nix/gcroots/oronix/<id>/opengl-driver`（直读符号链接显示已装变体/版本真值，支持一键回退上游 Mesa）
- 新增逐实例**「挂载共享 `~/.ssh`」**开关（`Instance.sharedSsh`）：以防符号链接越界的 `0700` 宿主机私有目录（`<filesDir>/shared_ssh`，已排除云备份与 SAF 暴露）挂载至 `~/.ssh`，将密钥生成与口令加密完全交还客体原生 `ssh-keygen` / `ssh-agent`

#### 优化改进
- 完成 **Android 10+（`minSdk=29`）架构清理与全仓大瘦身**（累计净删超 **10,080 行**源码，APK 体积降至 **1.5 MB**，双语 i18n 精简至 1,650 键）：
  - 移除 API 26–28 遗留路径（`blit_shm_to_window`、`-Wl,--wrap` 链接 hack、`FallbackCursorView`、旧版独立 `PopupWindow` 弹窗双轨与冗余版本守卫），将 13 个 API 29 `ASurfaceControl` 符号改为直连 `-landroid`
  - 将本地 `app/assets/nix/flake.nix` 从 824 行精简至 **241 行（−70.8%）**，保持单 `nixpkgs` 输入确保国内镜像冷启动零 GitHub 依赖，并在 `runtime` 刷新时自动保护外部 Flake Turnip 的 `opengl-driver` GC root
  - 抽离纯 JVM 共享模块 `GithubMirrorPolicy`（解除 `Distro`/`Settings`/`Templates` 对 `TurnipLogic` 的反向依赖）；彻底移除 GitHub Atom XML / HTML 正则爬虫、双侧强制配对回滚状态机、3 槽位客体驱动拷贝、重复 `fonts.conf` 与自定义模板编排平台
- 扩充双架构 CI 与自动化测试：拆分架构自适应 `test.sh`、新增免费 `ubuntu-24.04-arm` 原生 ARM64 CI 测试任务与 `libzinkkopper.so` 零 `DT_NEEDED` 构建门禁，新增 `gpbridge_test`、`GamepadLogicTest`、`GithubMirrorPolicyTest` 并重写 `TemplateLogicTest` / `TurnipLogicTest`（共 **11 套宿主 C 单测 + 20 套纯 JVM 逻辑单测**）

#### Bug 修复
- **安全与隔离**：修复 `DndBridge` 在已知目标实例时跨实例回退 Xwayland Socket 导致拖拽内容跨容器投递的隐患；在 `lkernel` 中为虚拟输入 BPF 拦截增加 `g_vinput_enabled` 门控与指令缓冲区边界检查
- **主线程 ANR 与 POSIX 死锁**：将 `LinuxService.onStartCommand` 的实例启停/等待与多处 UI 主线程 `NIX_LOCK` / `/proc` 扫描迁入后台线程；重构 `ptybridge.c` 在 `fork()` 前构造 `envp[]` 并直接 `execve()`，消除多线程 ART 进程 `fork()` 后调用 `setenv()` 导致的死锁 UB
- **并发、竞态与资源泄漏**：补齐 `Distro.reinstallInstance` 缺失的 `NIX_LOCK` 互斥并将 `writeTextIfChanged` 改为原子重命名写；修复 `PortalBridge.start` 先删目录后关旧会话竞态、`TermServer` 正常关闭泄漏 TCP FD、`WaylandActivity.surfaceDestroyed` 绕过 Registry 泄漏 `surfaceOwner`、`DndLogic` X11 `INCR` 32 MiB 堆内存 OOM（改为流式分块读写）、`WaylandImeController` `substring` 越界、`wl_cursor.c` 非对称解锁、`wlbridge.c` 回调队列溢出、`pa_audio.c` `pthread_once` 竞态，以及主屏与外接屏手写笔状态机 6 处单边漂移

#### 破坏性变更
- **最低系统要求提升至 Android 10（API 29）**（`minSdkVersion` `26 → 29`），不再支持 Android 8 / 9
- **移除宿主机 SSH 密钥库页面**（`SshKeysActivity`），改用逐实例「挂载共享 `~/.ssh`」开关与 Linux 客体原生 `ssh-keygen` / `ssh-agent`（升级覆盖安装时自动忽略旧版 `instances.json` 中的 `sshKeyIds` 字段）
- **自定义模板导入/导出与编辑平台替换为官方 Flake 预设目录**（`Minimal` + `oronix-packages` 远程热更新预设）；退役 `oronix-local` 内置源并切换为 `oronix-packages`；客体 Turnip 改为外部 Flake 切换（自定义本地客体 Vulkan ICD 仍可通过 `VK_DRIVER_FILES` 配置）

### English

#### Added
- Added experimental ARM64 **Windows Apps stack (Box64 + Wine + DXVK)** backed by the external [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) repository: externalizes `box64-wine` (Box64 0.4.4 with RPATH-patched aarch64 wrapped libraries, x86_64 Wine 11.0 WoW64 `winewayland.drv`, 64/32-bit DXVK, and `oronix-box64`/`oronix-wine`/`oronix-dxvk-setup`/`oronix-wine-run`/`oronix-wine-dxvk`) and official `preset-*` bundles as a built-in **Oronix Packages** Flake source (linked to `Honkai Cachix` with verified zero-compile two-phase glue installs); added `lkernel` user-space `binfmt` routing (`ORONIX_BINFMT_X86_64`), SELinux `mprotect(PROT_EXEC)` atomic `mremap` fallback (with guard pages against `vma_merge`), precise `PT_LOAD`/`ET_EXEC` VA validation, a 32-slot scratch pool, and 1024-slot SysV orphan cleanup
- Added rootless **Virtual Gamepad Bridge** (`libgpbridge.so` + `lkernel_vinput` + `GamepadServer` / `GamepadLogic` / `GamepadApi31`): synthesizes up to 16 virtual `/dev/input/event*` devices, `/sys/class/input` trees, and `NETLINK_KOBJECT_UEVENT` hotplug notifications into Linux guests, with Android 12+ (API 31) `FF_RUMBLE` haptic feedback and deadzone/layout controls under **Settings → Gamepad**
- Rebuilt **Official Presets Catalog** and **Decoupled Host/Guest Turnip Pipeline**:
  - Official presets now load from `oronix-packages/templates/index.json` (with a 9 KB bundled offline seed and conditional `ETag`/mirror hot-refresh), installing via single-shot `oronix-packages#preset-*` bundles
  - **Host Turnip (Android Bionic)** preserves the full host safety core (`0444`, content-hashed filenames, ELF validation, `dlopen` crash circuit breaker, local `.so`/`.zip` import) while switching to the static `drivers/drivers.json` manifest (mandatory SHA-256 verification and JSON-driven device recommendation rules)
  - **Guest Turnip (Linux glibc)** installs directly from `github:qrzbing/oronix-packages#opengl-driver-turnip-<slug>` by atomically pinning `/nix/var/nix/gcroots/oronix/<id>/opengl-driver` (reading ground-truth installed variant/tag directly from the GC root symlink, with one-tap Reset to Stock Mesa)
- Added a per-instance **Mount shared `~/.ssh`** toggle (`Instance.sharedSsh`) backed by a symlink-safe `0700` host-private directory (`<filesDir>/shared_ssh`, excluded from cloud backup and blocked from SAF) so users manage real passphrase-protected keys with native Linux `ssh-keygen` / `ssh-agent`

#### Improved
- Completed **Android 10+ (`minSdk=29`) modernization and major codebase slimming** (**−10,080+ net lines** removed across Stage 1B + 1C, signed APK reduced to **1.5 MB**, i18n streamlined to 1,650 keys × 2 languages):
  - Removed API 26–28 legacy tracks (`blit_shm_to_window`, `-Wl,--wrap` link hack, `FallbackCursorView`, legacy `PopupWindow` dual track, and redundant SDK guards) and direct-linked 13 API 29 `ASurfaceControl` symbols
  - Slimmed bundled `app/assets/nix/flake.nix` from 824 to **241 lines (−70.8%)**, keeping `nixpkgs` as its sole input for domestic-mirror cold bootstrap with zero GitHub dependency while protecting externally installed Turnip `opengl-driver` GC roots across runtime refreshes
  - Extracted pure-JVM `GithubMirrorPolicy` to decouple `Distro`/`Settings`/`Templates` from `TurnipLogic`; removed GitHub Atom XML & HTML regex scraping, dual-pairing rollback machinery, 3-slot Guest Turnip file copying, duplicated `fonts.conf`, and the custom template orchestration platform
- Expanded dual-arch CI and automated test coverage: made `test.sh` architecture-adaptive, added a native `ubuntu-24.04-arm` ARM64 CI job and a zero-`DT_NEEDED` gate for `libzinkkopper.so`, added `gpbridge_test`, `GamepadLogicTest`, and `GithubMirrorPolicyTest`, and rewrote `TemplateLogicTest` / `TurnipLogicTest` (**11 host C suites + 20 pure-JVM suites**)

#### Fixed
- **Security & Isolation**: fixed `DndBridge` falling back across other instances' Xwayland sockets when a target `instId` is known; gated `lkernel` virtual-input BPF rules behind `g_vinput_enabled` with BPF capacity and bounds checks
- **Main-Thread ANR & POSIX Deadlock**: moved `LinuxService.onStartCommand` lifecycle waits and UI-thread `NIX_LOCK` / `/proc` scans onto background threads; rewrote `ptybridge.c` to build `envp[]` pre-fork and call `execve()` directly, eliminating post-fork `setenv()` async-signal-safety deadlocks
- **Concurrency, Races & Leaks**: added missing `synchronized (NIX_LOCK)` in `Distro.reinstallInstance` and atomic rename writes in `writeTextIfChanged`; fixed `PortalBridge.start` directory-wipe race, `TermServer` TCP FD leak on clean close, `WaylandActivity.surfaceDestroyed` `surfaceOwner` leak, `DndLogic` 32 MiB `INCR` heap OOM (converted to streaming chunks), `WaylandImeController` `substring` clamping, `wl_cursor.c` asymmetric unlock, `wlbridge.c` callback overflow, `pa_audio.c` `pthread_once` DCLP, and Display-0 vs external stylus state drift

#### Breaking Changes
- **Minimum supported Android version raised to Android 10 (API 29)** (`minSdkVersion` `26 → 29`); Android 8 and 9 are no longer supported
- **Removed the host-side SSH Key Vault** (`SshKeysActivity`) in favor of the per-instance **Mount shared `~/.ssh`** toggle and native guest `ssh-keygen` / `ssh-agent` (legacy `sshKeyIds` in `instances.json` are safely ignored on upgrade)
- **Replaced custom template import/export & editing** with the **Official `oronix-packages` Presets Catalog** (`Minimal` + hot-refreshable `templates/index.json` Flake presets); retired the `oronix-local` built-in source in favor of `oronix-packages`; replaced 3-slot Guest Turnip file copying with direct `oronix-packages#opengl-driver-turnip-*` Flake GC-root switching (custom local Guest Vulkan ICDs remain supported via `VK_DRIVER_FILES`)

## v0.4.2 (2026-12-23)

### 中文

#### 新增功能
- 新增**音频输出设备选择与实时热切换**（`AudioOutputLogic` + `AudioOutputController` + `libpabridge.so` AAudio 路由，零新增运行时权限、无需 Root）：接入 HDMI / USB-C DP 外接显示器时，支持手动将 Linux 音频输出定向至**平板/手机内置扬声器**、HDMI/DP 显示器、USB DAC / Type-C 耳机、蓝牙 A2DP / LE Audio 耳机音箱或 3.5 mm 有线输出（保持单一 `oronix-sink`，切换瞬间无锁热重开 AAudio 流并保留环形缓冲，不中断正在播放的 Linux 应用）
- 在多处提供开箱即用的切换与状态入口：外接屏纯黑 OLED 控制器（`TouchpadControllerActivity`）顶栏新增**扬声器快捷图标与暗色实时选单**（支持防手掌/悬停笔误触、熄屏与多弹窗互斥、窄竖屏顶栏自适应紧凑布局、长按直达设置），同步在 **设置 → 音频输出** 与 **设置 → 外接显示器** 新增独立设备选择页与实时路由状态卡（含实际播放设备显示与系统路由覆盖提醒）
- 实现跨重启/热插拔**稳定设备识别与自动回迁**（`AudioOutputLogic`）：自动过滤听筒、蓝牙 SCO 通话通道、电话与虚拟子混音等非媒体节点，按活跃媒体 Profile 与地址去重双模蓝牙（Classic A2DP / LE Audio）及多接口 USB 设备，内置扬声器置顶便于外接屏一键拉回；偏好设备拔出时自动回退系统默认并保留偏好，重新接入后自动切回

#### 优化改进
- 加固原生 `pabridge` AAudio 路由与异常恢复机制（`pa_audio.c` / `pa_cmd.c` / `pabridge.c`）：显式设备优先尝试 `LOW_LATENCY`（保留 MMAP/FastMixer 低延迟），若检测到系统路由不匹配或失败自动降级至 `PERFORMANCE_MODE_NONE` 原生采样率及系统默认回退；增加流真正启动（`hw_started_at_ms`）后的二次 `AAudioStream_getDeviceId()` 校验以规避 AOSP `AudioTrack` 预启动路由滞后并诚实通过 64-bit `nativeGetRouteSnapshot()` 向 UI 汇报真实生效设备（绝不因 OEM 策略覆写陷入死循环）；新增错误断连指数退避与 `CLOCK_MONOTONIC` 单调时钟计时；同时为 `WaylandActivity` 与 `TouchpadControllerActivity` 绑定 `STREAM_MUSIC` 硬件音量键
- 扩充 `pabridge_latency_test`（新增 Route 1–11 路由/回退/热切换/退避/延迟启动校验测试）并新增 `AudioOutputLogicTest`（294 项纯 JVM 过滤、去重、稳定键匹配与路由快照解包单测），自动化测试扩充至 **10 套 C 单测 + 18 套纯 JVM 逻辑单测 + `I18nTest`（4,199 项，2,085 词条 × 2 语言）**

### English

#### Added
- Added **Audio Output Device Selection & Live Hot-Switching** (`AudioOutputLogic` + `AudioOutputController` + `libpabridge.so` AAudio routing, zero new runtime permissions, rootless): lets users explicitly route Linux audio to **Built-in Speaker** (e.g., keeping audio on the tablet/phone while connected to an HDMI / USB-C DisplayPort monitor), HDMI/DP displays, USB DACs / Type-C headsets, Bluetooth A2DP / LE Audio devices, or 3.5 mm wired outputs while keeping a single `oronix-sink` and hot-reopening active AAudio streams in place without disrupting playing Linux apps
- Added quick access across external display and settings workflows: a palm/stylus-guarded **audio output icon button & dark OLED live picker popup** in the `TouchpadControllerActivity` top bar (with OLED dim/popup mutual exclusion, narrow-portrait top-bar compaction, and long-press shortcut to settings), plus a dedicated **Settings → Audio Output** page (also linked from **Settings → External Display**) showing live status, actual routed output, and OEM override notices
- Added **stable device identity persistence & hotplug auto-reclaim** (`AudioOutputLogic`): filters non-media sinks (earpiece, telephony, Bluetooth SCO, remote submix), deduplicates dual-mode Bluetooth (A2DP / LE Audio, honoring Android 13+ `getAudioDevicesForAttributes()` active media routes) and multi-port USB endpoints, sorts Built-in Speaker first right under Auto, falls back to System Default when a preferred device is unplugged, and automatically reclaims routing when it reconnects

#### Improved
- Hardened native `pabridge` AAudio routing and fault tolerance (`pa_audio.c` / `pa_cmd.c` / `pabridge.c`): explicit device selection tries `LOW_LATENCY` first and falls back to `PERFORMANCE_MODE_NONE` (native sample rate) and then `AAUDIO_UNSPECIFIED` on route mismatch or open failure; performs post-start `AAudioStream_getDeviceId()` verification anchored to `hw_started_at_ms` to bypass the AOSP `AudioTrack` pre-start routing lag and reports ground-truth routing via a lock-free 64-bit `nativeGetRouteSnapshot()` without triggering reopen loops on OEM overrides; adds exponential backoff for disconnect storms, switches internal timing to `CLOCK_MONOTONIC`, and binds hardware volume keys to `AudioManager.STREAM_MUSIC` in `WaylandActivity` and `TouchpadControllerActivity`
- Expanded `pabridge_latency_test` with 11 routing/fallback/hot-switch/backoff/delayed-start regression suites (Route 1–11) and added `AudioOutputLogicTest` (294 pure-JVM checks), bringing automated coverage to **10 host C test suites, 18 pure-JVM logic test suites, and `I18nTest` (4,199 checks across 2,085 keys × 2 languages)**

## v0.4.1 (2026-12-23)

### 中文

#### 新增功能
- 新增外接显示器**数位板模式（手写笔）**（`GraphicsTabletLogic` + `ExternalStylusController`）：支持静态 `InputDevice`（`SOURCE_STYLUS` / `SOURCE_BLUETOOTH_STYLUS`）探测与首次笔事件动态解锁持久化（无笔手机零界面入侵）；默认 **智能混合模式**（手写笔绝对数位板 + 手指相对触控板与防误触），顶栏提供一键锁定 **纯数位板** 胶囊（屏蔽单指与手掌误触、可选自动隐藏悬浮停靠栏扩大绘图区，同时保留双指缩放与平移画布，长按直达外接屏设置）；在 **设置 → 外接显示器** 新增工作模式、保持等比例映射（防止 7:5 平板映射 16:9 显示器画圆变形）、映射区域缩放（`100%` / `75%` / `50%`）、外屏笔尖光标、纯数位板隐藏停靠栏与左手 180° 翻转（同步旋转倾角）；支持低亮度 OLED 有效区边框与笔尖指示环（随 OLED 暗屏压暗防烧屏）、高报点率历史采样点批处理、修饰条 `Shift`/`Ctrl`/`Alt`/`MMB` 多点并发（兼容 Blender Continuous Grab）、OPPO/一加手写笔双击悬空脉冲切橡皮擦，以及无 `zwp_tablet_v2` 客户端的绝对 `wl_pointer` 回退
- Wayland 合成器实现 `zwp_tablet_tool_v2.set_cursor` 完整协议与 `wl_pointer` / `zwp_tablet_tool` 双源 `ASurfaceControl` 硬件光标无缝切换（`wl_cursor.c` / `wl_dispatch_input.c` / `wl_jni_input.c`）：支持客户端自定义 SHM/`dmabuf` 笔尖光标、显式隐藏防重影、以及无 libm 4×4 SSAA 内置高对比十字准星；支持「跟随应用 / 始终准星」实时切换（`nativeSetTabletCursorMode`）；本机直画未开启软光标时保持零开销不变量
- 新增虚拟触控板双指捏合缩放的原子级 **`Ctrl + 滚轮` 自动回退**（`nativeHasPointerPinch` + `nativePointerCtrlWheelAtCursor` + `TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK`）：对绑定 `zwp_pointer_gesture_pinch_v1` 的客户端（Rnote、Xournal++、Firefox、GTK3/4、Qt6 等）发送原生无级捏合事件；对未绑定客户端（XWayland / Qt5 / Electron 等）在单次 `g_lock` 内以对数跨度比原子包裹 `KEY_LEFTCTRL` + `wl_pointer.axis_source(wheel)` / `axis_discrete` 实现缩放，不改动用户实体/虚拟 `Ctrl` 状态且绝不卡键

#### 优化改进
- 优化 `TrackpadLogic` 双指捏合识别与手感：通过扣除死区的基准跨度消除首帧缩放跳变；新增进入 2 指滚动初期窗口（`≤ 260 ms`、`≤ 12 mm`）的早期平滑升级至捏合（先发 `axis_stop` 再无缝切换），超过窗口后保持滚动硬锁；新增 `twoFingerOnly` 模式与 `isGestureEngaged()` 支撑纯数位板双指缩放平移
- 强化 `WaylandInputLogic` 悬停掌压抑制（`forceCancelSingleTouch`）：在纯数位板模式或单指尚未触发手势时，手写笔进入悬停即无视 250 ms 窗口清理并抑制搁置手掌单指，避免残留掌压导致后续双指捏合掉进三指丢弃态或漂移劫持光标，同时不打断正在进行的双指缩放
- 新增 `wl_tablet_cursor_test`（8 套 C 双源光标/准星/滞留坐标同步套件）与 `GraphicsTabletLogicTest`（1,327 项纯 JVM 几何与模式仲裁单测），扩充 `wl_cursor_test`（9 套）、`wl_input_gestures_test`、`TrackpadLogicTest`（1,044 项）与 `WaylandInputLogicTest`（111 项），自动化测试扩充至 **10 套 C 单测 + 18 套纯 JVM 单测 + `I18nTest`（4,109 项，2,040 词条 × 2 语言）**

#### Bug 修复
- 修复虚拟触控板双指捏合在**外接屏控制器**与**单屏触控板模式**下完全失效（导致 Rnote 等 Wayland 应用无法双指缩放）的问题：`TouchpadControllerActivity` 与 `WaylandPointerController` 此前将常量错写为 `CURSOR_GESTURE_PINCH = 1`（与 C 侧 `PTR_GESTURE_SWIPE = 1` 冲突），实际发出的是 2 指滑动并丢弃了 `scale`/`rotation`；现统一改用 `WaylandServer.PTR_GESTURE_{SWIPE,PINCH,HOLD}` 唯一常量源
- 修复数位板混合模式下写字后立即双指缩放或滚动错位/无响应的问题：在 C 侧新增 `ensure_pointer_at_locked` 同步同 `wl_surface` 滞留的 `wl_pointer` 坐标（并同步清除 `ptr_view_valid` 防止后续鼠标移动产生 `zwp_relative_pointer_v1` 相对位移尖峰），确保 Rnote 等单 surface GTK4 应用始终命中画布并以当前光标为中心缩放；同步补齐 `detach_surface_impl` 的 `tablet_leave_root` 清理与 `nativePointerAxisAtCursor` 浮点溢出防护

### English

#### Added
- Added **External Display Graphics Tablet Mode (Stylus)** (`GraphicsTabletLogic` + `ExternalStylusController`): combines static `InputDevice` (`SOURCE_STYLUS` / `SOURCE_BLUETOOTH_STYLUS`) detection with dynamic first-event unlock persistence (zero UI footprint on non-stylus phones); defaults to **Hybrid Mode** (absolute stylus tablet + relative finger trackpad with palm rejection) with a top-bar **Pen Lock** toggle pill (blocks single-finger and palm touches, optionally hides the floating Dock for maximum drawing area, and preserves 2-finger zoom & pan; long-press opens External Display settings); adds **Settings → External Display** controls for Tablet Mode, Force Proportions (prevents circle distortion when mapping 7:5 tablets onto 16:9 monitors), Active Area scaling (`100%` / `75%` / `50%`), External Pen Cursor, Hide Dock in Pen-Only Mode, and Left-Handed 180° Flip (including rotated tilt axes); supports ultra-dim OLED active-area framing & pen-tip indicator ring (dims automatically with OLED Dim), batched historical samples, concurrent modifier bar (`Shift`/`Ctrl`/`Alt`/`MMB` with Blender Continuous Grab support), OPPO/OnePlus Pencil double-tap mid-air eraser toggle pulse, and absolute `wl_pointer` fallback for non-`zwp_tablet_v2` clients
- Implemented full `zwp_tablet_tool_v2.set_cursor` support and dual-source (`wl_pointer` ↔ `zwp_tablet_tool`) `ASurfaceControl` hardware cursor handoff in the C Wayland compositor (`wl_cursor.c` / `wl_dispatch_input.c` / `wl_jni_input.c`): supports client SHM/`dmabuf` pen cursors, explicit `NULL` hide, and a libm-free 4×4 SSAA procedural high-contrast pen reticle with live **Follow App / Always Reticle** switching (`nativeSetTabletCursorMode`), preserving the zero-overhead invariant when soft cursor is disabled on local direct-touch windows
- Added automatic atomic **`Ctrl + Wheel` pinch-zoom fallback** (`nativeHasPointerPinch` + `nativePointerCtrlWheelAtCursor` + `TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK`): sends smooth native `zwp_pointer_gesture_pinch_v1` to clients that bind pinch gestures (Rnote, Xournal++, Firefox, GTK3/4, Qt6, etc.) and automatically falls back to log-ratio discrete vertical wheel ticks (`axis_source(wheel)` + `axis_discrete`) atomically bracketed by temporary `KEY_LEFTCTRL` + `modifiers` under a single `g_lock` for XWayland/Qt5/Electron apps without mutating physical/virtual modifier state or risking stuck `Ctrl`

#### Improved
- Refined `TrackpadLogic` two-finger pinch feel and arbitration: deadzone-subtracted base span eliminates frame-1 scale snap; added early scroll-to-pinch grace promotion (`≤ 260 ms`, `≤ 12 mm` with clean `axis_stop` handoff) while keeping post-window scroll hard-lock; added `twoFingerOnly` mode and `isGestureEngaged()` powering 2-finger zoom & pan in Pen-Only lock
- Hardened `WaylandInputLogic` hover palm rejection (`forceCancelSingleTouch`): cancels and suppresses resting single-finger palms regardless of age upon stylus hover entry whenever Pen-Only mode is active or no trackpad gesture is engaged (preventing orphaned palm contacts from forcing subsequent 2-finger pinches into 3-finger drain or hijacking the cursor in Hybrid mode while leaving active 2-finger gestures untouched)
- Added `wl_tablet_cursor_test` (8 C suites) and `GraphicsTabletLogicTest` (1,327 pure-JVM checks), plus expanded `wl_cursor_test` (9 suites), `wl_input_gestures_test`, `TrackpadLogicTest` (1,044 checks), and `WaylandInputLogicTest` (111 checks), bringing automated coverage to **10 host C test suites, 18 pure-JVM unit test suites, and `I18nTest` (4,109 checks across 2,040 keys × 2 languages)**

#### Fixed
- Fixed virtual trackpad two-finger pinch-to-zoom being completely broken in both **external display projection** and **single-screen trackpad mode** (preventing pinch zoom in Rnote and other Wayland apps): `TouchpadControllerActivity` and `WaylandPointerController` previously passed `CURSOR_GESTURE_PINCH = 1` (colliding with `PTR_GESTURE_SWIPE = 1` in C), emitting 2-finger swipes and dropping `scale`/`rotation`; unified all callers onto canonical `WaylandServer.PTR_GESTURE_{SWIPE,PINCH,HOLD}` constants
- Fixed stale `wl_pointer` coordinates breaking or mis-centering two-finger pinch and scroll immediately after stylus drawing in Hybrid mode: added `ensure_pointer_at_locked` to sync stale pointer positions on the same `wl_surface` before gesture/wheel dispatch (and invalidate `ptr_view_valid` so subsequent moves never trigger bogus `zwp_relative_pointer_v1` spikes), ensuring single-surface GTK4 apps like Rnote always hit the canvas centered at the active cursor; also added missing `tablet_leave_root` cleanup in `detach_surface_impl` and finite/overflow bounds guarding in `nativePointerAxisAtCursor`

## v0.4.0 (2026-12-22)

### 中文

#### 新增功能
- 新增免 Root、零悬浮窗权限**外接显示器单窗投屏闭环**（`WaylandPresentation` + `ExternalDisplayController` + 纯 JVM `ExternalDisplayLogic`）：支持 USB-C DP / HDMI / AR 眼镜及系统无线投屏（`DISPLAY_CATEGORY_PRESENTATION`）；按显示设备协商原生高刷新率；默认 `auto` 策略在 `≤1080p` 显示器原生 `1×` 渲染，在 2K/4K/带鱼屏（`>1080p`）自动按短边 `1080` 等比适配 `1×`（零黑边、HWC `ASurfaceControl` 零开销硬件拉伸），并支持在 **设置 → 外接显示器** 实时切换 `auto` / `原生 1×` / `原生 2×` / `1080p 适配` / `720p 适配`、停靠栏位置、自动投屏开关（默认关闭）与 OLED 暗屏开关
- 新增纯黑 OLED **外接屏触控板与键鼠控制器**（`TouchpadControllerActivity` + `TouchpadStartMenu`）：
  - **外接键鼠支持**：在普通镜像/`Presentation` 模式下自动对物理鼠标请求 `requestPointerCapture()`（隐藏主屏光标，以 1:1 相对增量驱动外接屏 `ASurfaceControl` 硬件光标及 `zwp_locked_pointer_v1`，支持 `Ctrl+Alt+G` 释放与捕获不可用时的等比悬停回退同步），物理键盘直通中英文输入并支持 `Alt+Tab` / `Alt+Shift+Tab` 外屏切窗（自动跳过被模态框阻塞的父窗）
  - **无键鼠 / 仅外接键盘盲操**：100% 复用 `TrackpadLogic` 相对触控板，配备横向修饰/中键栏（`Shift`/`Ctrl`/`Alt`/`Super`/`MMB`/`Esc`/`撤销`/`重做` 及指针锁定态 `解锁`）、顶部外屏分辨率/刷新率与实时 `HudLogic` GPU/FPS 遥测、**macOS 风格悬浮深色毛玻璃图标 Dock**（内置**「应用」全部应用启动菜单**支持跨实例搜索/一键拉起且点击未运行实例的应用可自动开机，4 级零主线程 I/O 真实应用图标继承解析 + 同应用多窗智能区分微标 + 外边缘活跃指示点，在 **设置 → 外接显示器** 可选底部/顶部/左侧/右侧四边停靠并配置 API 29+ 竖向手势排除区，自绘暗色锚定长按菜单支持切换与关闭窗口）、可交互 OLED 极低亮暗屏模式（`screenBrightness=0.01` + 控件极暗化，触控区纯黑仍可盲操，轻点顶栏或返回键唤醒），以及抽离 `WaylandImeHost` 复用的原生中文/语音软键盘直通（只在手机端弹出，绝不挤压外接屏画面）
- 新增外接投屏**实体键盘输入模式**与**外屏原生文件对话框**开关（**设置 → 外接显示器**）：
  - **实体键盘直通外屏（默认） / 安卓输入法桥接**：新增 `InputManager.InputDeviceListener` 实体字母键盘热插拔探测，彻底屏蔽连接实体键盘时的手机端自动软键盘弹出；`direct` 默认模式进一步断开手机端 `InputConnection` 绑定实现零悬浮候选条/零亮条破黑屏（点击顶栏键盘图标仍可随时按需唤起安卓中文 IME），`android_ime` 模式保留手机端中文输入法桥接
  - **Linux 原生文件对话框（外屏显示，默认） / Android 文件选择器（手机显示）**：采用「D-Bus `Introspect`/`Properties` 动态隐藏 `FileChooser` + `/run/user/0/portal-no-filechooser` 条件跳过 `GTK_USE_PORTAL=1` + 存量已缓存客户端优雅回退 SAF」三层零死锁架构，保留 `OpenURI` 与深浅色 `Settings` 100% 完好，并加固 OEM 切 SAF 时的 `Presentation` 抗遮挡与鼠标捕获恢复
- 新增多入口发现与拔线无损回迁：主页外接屏连接横幅、运行中任务弹窗单窗投屏菜单、悬浮修饰条条件显示的 `投屏` 按钮、及 `WaylandActivity` 接入外接屏时的 6 秒顶部快捷投屏胶囊；投屏期间新开子窗/模态框自动路由至外接屏而不抢占手机主屏；拔线或点击「返回手机」经所有权令牌 + `nativeDetachSurfaceIfMatch` 与 `detach_gen` 安全解绑、恢复主屏 `wl_output` 参数并无缝回迁本机 `WaylandActivity` 不丢状态
- 新增第 7 套官方内置一键模板：**WPS Office 办公套件**（`builtin_wps_office`）：通过内置源 `qrzbing/nur-packages`（`honkai.cachix.org` 二进制缓存）安装 `wpsoffice-365`（支持 `aarch64-linux` / `x86_64-linux`）及 4 套 Office 度量兼容字体（`carlito`、`caladea`、`liberation_ttf`、`dejavu_fonts`），预设非 root 普通用户 `office`、沙盒兼容并默认隐藏诊断工具启动器

#### 优化改进
- Wayland 合成器支持非 Display 0 **外屏 VSync 脱钩**（`WIN_FLAG_EXTERNAL_VSYNC`）：外接屏窗口彻底绕开主屏 `Choreographer`（防止手机 OLED 静止被 LTPO 降频至 1–10 Hz 拖累外屏帧率），改由 SurfaceFlinger `on_tx_complete` 硬件锁存时间戳 + 按外屏 `refresh_hz` 相位锁定的无忙等定时器驱动 `wl_surface.frame`（空闲时 `poll` 超时回归 `-1`）
- Wayland 合成器新增单 `wl_output` 热更新（`nativeUpdateDisplayInfo`，向全客户端广播 `geometry`/`mode`/`scale`/`done` 并兼容 v1/v2+/多缩放客户端），并在 `wl_jni_input.c` 补齐悬停回退硬件光标快路径同步与跨 DPI 切窗光标 `send_frac_scale` 刷新；抽离 `WaylandWindowHost`、`WaylandImeHost`、`WaylandKeyHost` 与独立 `FallbackCursorView`，并将 `ModifierRailLogic` 扩充至 `SLOT_SUPER`（5 槽）
- 强化字体配置与 Office 开箱兼容性：在 `flake.nix`（`fonts-conf`）与 `GuestFsSync`/`MirrorLogic` 默认 fontconfig 中通过 `<selectfont><rejectfont>` 屏蔽 Android 特殊字体回退陷阱（`CarroisGothicSC*`、`AndroidClock*`、`Clockopia*`、`ComingSoon*`、`DancingScript*`），补齐 `Calibri`/`Cambria`/`Arial`/`Helvetica`/`Times New Roman`/`Courier New` 的 `<alias binding="same"><accept>` 替换链（保留用户自装 Windows 字体优先级并避免 `LANG=zh_CN` 抢占拉丁/等宽字体），同时在 `oronix-runtime` 合入轻量零传递依赖的 Office 度量兼容字体（`carlito`、`caladea`、`liberation_ttf`，合计约 7.0 MiB）并为存量实例自动提示刷新底座
- 加固内置 NUR / Flake 模板应用链路（`TemplateApplyHelper` + `NixStoreRepo`）：应用模板前自动检测并提示重启用被禁用的关联二进制缓存（如 `honkai.cachix.org`）、预检前自动同步 `nix.conf`、首次自动拉取锁定未初始化的内置 flake 源并从主镜像预热依赖输入（`ensureFlakeSourceFetched`），同时消除 `allowUnfree = true` 包的重复 dry-run 探测
- 新增 `wl_external_display_test`（7 套 C 外屏 VSync/热更新/归属竞态/跨屏往返/光标同步测试）与 `ExternalDisplayLogicTest`（256 项纯 JVM 视口/选屏/路由/Dock/启动菜单/外设策略单测），并大幅扩充 `DesktopLogicTest`、`MirrorLogicTest`、`TemplateLogicTest` 与 `DbusCodecTest`，自动化测试保持 **9 套 C 单测 + 17 套纯 JVM 单测 + `I18nTest`（4057 项）**全覆盖

#### Bug 修复
- 修复 WPS Office 等 X11 应用通过 `X11ImeBridge` 提交中文时出现字符重复覆盖（如 `中文输入` 变成 `文文入入`）的问题：定位到 WPS Prometheus 多进程 Qt5 XEmbed 外壳的 `EmbedNativeEventFilter` 仅缓存 1 组 32 字节原生按键事件，改为逐字 `XTestFakeInput` + X11 往返屏障与 `16 ms` 跨提交节流（`KEY_STEP_DELAY_MS`）；同步修复跨所有 XInput 键盘设备（Master + XTEST slave + Xwayland slave）的 XKB `KeySyms`/`KeyActions`/`ModifierMap` 交集选槽（从 `maxKc` 降序分配避开 `kc=92 Mod5`、`kc=97 Home` 等隐含冲突键）、`MappingNotify` 清除槽位冷却计时，以及拉丁大写字母被 Xwayland 归一化为小写的问题（改用 `keysyms_per_keycode=2` 映射 `[sym, sym]`）
- 修复 WPS Office 等应用在缺少 `Calibri` 等字体时误回退到 Android 小型大写字体 `CarroisGothicSC-Regular.ttf` 导致界面与正文小写字母全部显示为大写的问题
- 修复 `MIN_XKB_KEYMAP` 缺少 `xkb_indicators` 定义导致 `Xwayland` 崩溃的问题（`app/jni/wl_wire.c`）
- 修复 Chromium（及依赖 ANGLE `libpci` 的应用）在 Android `untrusted_app` SELinux 环境下 GPU 进程循环以 `exit_code=256` 退出导致瞬间闪退的问题：在 `lkernel` 补齐 `/sys/bus/pci`、`/sys/bus/pci/devices` 与 `/proc/bus/pci` 的 `access`/`stat`/`statx`/`open` 空目录回退（及无 PCI 内核下 `/proc/bus/pci[/devices]` 的 `-ENOENT` 回退），使 `libpci` 的 `sysfs_detect` 与 `proc_detect` 均优雅返回 0 个 PCI 设备而不再触发 `pci_generic_error` 调用 `exit(1)`

#### 破坏性变更
- **协议变更（Dual Licensing）**：自本版本起，Oronix 的开源协议由 `MIT` 变更为 **`GPL-3.0-only` + 商业双授权**（开源项目可继续遵循 `GPL-3.0-only` 自由使用与分发，闭源/专有产品或商业 OEM 集成需另行获取商业授权）；新增 [CONTRIBUTING.md](CONTRIBUTING.md) 双授权贡献声明，并明确保留 `Oronix` 名称与图标商标权。协议变更前已发布的旧版 commit 与 Release 在对应历史版本中仍适用原 MIT 协议

### English

#### Added
- Added a rootless, zero-overlay-permission **external display single-window projection loop** (`WaylandPresentation` + `ExternalDisplayController` + pure-JVM `ExternalDisplayLogic`): works with USB-C DP / HDMI / AR glasses and system wireless displays (`DISPLAY_CATEGORY_PRESENTATION`), negotiates per-display native high refresh rates, defaults to native `1×` on `≤1080p` displays and aspect-preserving short-side `1080p` fit (`1×` desktop density + zero-bar HWC `ASurfaceControl` stretch) on `>1080p` (2K/4K/ultrawide) monitors, and adds **Settings → External Display** for live resolution switching (`auto` / `native_1x` / `native_2x` / `1080p_fit` / `720p_fit`), Dock edge placement, opt-in auto-project on connect (off by default), and OLED dim defaults
- Added a pure-black OLED **external display touchpad & KB/mouse controller** (`TouchpadControllerActivity` + `TouchpadStartMenu`):
  - **Physical mouse & keyboard**: automatically engages `requestPointerCapture()` when a physical mouse interacts with the focused controller (hiding the phone cursor and driving the external `ASurfaceControl` hardware cursor & `zwp_locked_pointer_v1` via 1:1 raw deltas, with `Ctrl+Alt+G` escape and proportional hover fallback), routes physical keyboard + hardware CJK IME directly to the external window, and adds modal-safe `Alt+Tab` / `Alt+Shift+Tab` external window cycling
  - **Zero-peripheral & keyboard-only operation**: reuses 100% of `TrackpadLogic`, adds a horizontal modifier & MMB bar (`Shift`/`Ctrl`/`Alt`/`Super`/`MMB`/`Esc`/`Undo`/`Redo` + `Unlock` when locked), inline external-window `HudLogic` GPU/FPS badge, a **macOS-style floating dark-glass icon Dock** (featuring an **All Apps Start Menu launcher** with cross-instance search, auto-start for stopped instances, and Settings shortcut; 4-tier zero-main-thread-I/O real app icon inheritance + smart multi-window caption disambiguation + outer-edge active indicator dot; configurable **Bottom/Top/Left/Right** placement in **Settings → External Display** with API 29+ vertical gesture-exclusion rects; and an OEM-safe dark-glass anchored long-press menu for switching and closing windows), interactive OLED dimming (`screenBrightness=0.01` + ultra-dim chrome while keeping the pure-black touchpad live; tap top bar or Back to wake), and full Android CJK/voice IME via extracted `WaylandImeHost` (opens on the phone without resizing the external window)
- Added **External Display Physical Keyboard Mode** and **External File Dialog Mode** controls (**Settings → External Display**):
  - **Direct to External Display (default) / Android IME Bridge**: adds cached `InputManager.InputDeviceListener` external alphabetic keyboard detection and blocks automatic soft-IME popups whenever a physical keyboard is attached; `direct` mode suppresses Display-0 `InputConnection` binding for zero phone IME bar/candidate interference (while the top keyboard icon still summons Android IME on demand), and `android_ime` preserves Android hardware-keyboard CJK bridging
  - **Linux Native Dialog on External Display (default) / Android File Picker**: uses a zero-deadlock 3-layer design (dynamic D-Bus `Introspect`/`Properties` `FileChooser` gating + `/run/user/0/portal-no-filechooser` conditional `GTK_USE_PORTAL=1` + graceful SAF fallback for pre-cached apps) while keeping `OpenURI` and `Settings` intact, plus OEM `Presentation` occlusion resilience and pointer-capture recovery across SAF return
- Added live discovery entry points (Home banner, Running Tasks per-window projection menu, conditional modifier-rail `Ext` button, and a 6-second auto-dismissing quick-project pill on `WaylandActivity`) and seamless unplug / "Return to Phone" handback: suppresses Display-0 window hijacks while projecting, safely detaches via `(surfaceOwner, surfaceGen)` + `nativeDetachSurfaceIfMatch` + `detach_gen`, restores Display 0 `wl_output` metrics, and resumes the active Linux window on the phone without closing the app
- Added the 7th official built-in one-click template: **WPS Office Suite** (`builtin_wps_office`), installing `wpsoffice-365` from built-in `qrzbing/nur-packages` (`honkai.cachix.org` binary cache, `aarch64-linux` / `x86_64-linux`) alongside 4 metric-compatible Office font packages (`carlito`, `caladea`, `liberation_ttf`, `dejavu_fonts`), configured with unprivileged user `office`, `compatSandbox = true`, and the diagnostic launcher hidden by default

#### Improved
- Decoupled non-Display-0 **external VSync** in the C Wayland compositor (`WIN_FLAG_EXTERNAL_VSYNC`): bypasses Display 0's `Choreographer` (preventing phone LTPO 1–10 Hz downclocking from throttling external monitors) by combining SurfaceFlinger `on_tx_complete` hardware-latch timestamps with a phase-locked `refresh_hz` deadline timer that returns `poll_ms = -1` when idle
- Added dynamic single-`wl_output` hot-updates (`nativeUpdateDisplayInfo` broadcasting `geometry`/`mode`/`scale`/`done` safely across v1/v2+ and mixed-scale clients), C hover-fallback hardware cursor fast-move sync (`wl_jni_input.c`), cross-DPI `send_frac_scale` refresh on cursor window switches, extracted `WaylandWindowHost` / `WaylandImeHost` / `WaylandKeyHost` / `FallbackCursorView`, and added `SLOT_SUPER` to `ModifierRailLogic`
- Hardened fontconfig & Office out-of-the-box font compatibility: rejected Android specialty fallback hazards (`CarroisGothicSC*`, `AndroidClock*`, `Clockopia*`, `ComingSoon*`, `DancingScript*`) via `<selectfont><rejectfont>` in both `flake.nix` (`fonts-conf`) and `GuestFsSync`/`MirrorLogic` default fontconfig, added `<alias binding="same"><accept>` substitution chains for Windows Office fonts (`Calibri`, `Cambria`, `Arial`, `Helvetica`, `Times New Roman`, `Courier New`) preserving user-installed Windows fonts while preventing `LANG=zh_CN` from overriding Latin/mono metrics, bundled lightweight zero-dep metric-compatible Office fonts (`carlito`, `caladea`, `liberation_ttf`, ~7.0 MiB total) in `oronix-runtime`, and registered legacy `flake.nix` hashes for automatic existing-instance upgrade prompts
- Hardened built-in NUR/flake template activation (`TemplateApplyHelper` + `NixStoreRepo`): automatically detects and prompts to re-enable disabled linked binary caches (`honkai.cachix.org`), syncs runtime `nix.conf` before preflight probing, locks and prefetches unfetched built-in flake sources from the primary mirror (`ensureFlakeSourceFetched`), and eliminates redundant double dry-run probes for `allowUnfree = true` packages
- Added `wl_external_display_test` (7 host C suites) and `ExternalDisplayLogicTest` (256 pure-JVM checks), plus expanded `DesktopLogicTest`, `MirrorLogicTest`, `TemplateLogicTest`, and `DbusCodecTest` across **9 host C test suites, 17 pure-JVM unit test suites, and `I18nTest` (4,057 checks)**

#### Fixed
- Fixed CJK character duplication in WPS Office and other X11 apps (`中文输入` turning into `文文入入`) over `X11ImeBridge`: traced to WPS Prometheus's multi-process Qt5 XEmbed shell (`EmbedNativeEventFilter` caching only a single 32-byte native `KeyPress`/`KeyRelease` event per event-loop drain) and fixed via per-character `XTestFakeInput` pacing (`16 ms` step + X11 round-trip barrier); also fixed multi-device XKB keycode intersection across all XInput keyboard devices (Master + XTEST slave + Xwayland slave, scanning descending from `maxKc` to avoid hidden modifier/action/nav keys like `kc=92 Mod5` and `kc=97 Home`), preserved slot reuse cooldown across `MappingNotify`, and encoded uppercase Latin-1 keysyms with `keysyms_per_keycode=2 ([sym, sym])` so unshifted XTEST preserves uppercase letters
- Fixed missing-font fallback in WPS Office (and similar Linux apps) rendering all lowercase letters in ALL CAPS due to alphabetical fallback to Android's Small Caps `CarroisGothicSC-Regular.ttf`
- Fixed `Xwayland` crash caused by missing `xkb_indicators` definitions in `MIN_XKB_KEYMAP` (`app/jni/wl_wire.c`)
- Fixed instant Chromium (and ANGLE/`libpci`) crashes on Android `untrusted_app` (`GPU process exited unexpectedly: exit_code=256` × 6 → `GPU process isn't usable`): added `lkernel` `access`/`stat`/`statx`/`open` empty-directory fallbacks for `/sys/bus/pci`, `/sys/bus/pci/devices`, and `/proc/bus/pci` (plus `-ENOENT` fallback for `/proc/bus/pci[/devices]` on `CONFIG_PCI=n` kernels) so `libpci`'s `sysfs_detect` and `proc_detect` cleanly enumerate zero PCI devices instead of calling `exit(1)` via `pci_generic_error`

#### Breaking Changes
- **License Change (Dual Licensing)**: Starting from this release, Oronix is dual-licensed under **`GPL-3.0-only` + Commercial License** (free for open-source use and redistribution under `GPL-3.0-only`; a separate commercial license is required for closed-source/proprietary products or commercial OEM integration). Added [CONTRIBUTING.md](CONTRIBUTING.md) with a contributor dual-licensing grant and reserved the `Oronix` name and icon trademarks. Prior commits and releases remain available under the MIT License at their original revisions

## v0.3.3 (2026-12-22)

### 中文

#### 新增功能
- Wayland 合成器实现 `wl_pointer.set_cursor` 完整协议与零开销 `ASurfaceControl` 硬件图层光标（`wl_cursor.c`、`CURSOR_Z = 100000`）：支持内置程序化 HiDPI 预乘箭头、客户端自定义 SHM/`dmabuf` 光标（兼容 Pattern A/B 提交顺序、即时 `wl_buffer.release`、`attach`/`offset` 热点偏移、HiDPI/`@fit` 等比缩放与 VSync 节流动画光标）、显式隐藏与 `zwp_locked_pointer_v1` / `zwp_confined_pointer_v1` 联动、物理鼠标无缝坐标交接，以及 API 26–28 轻量 Canvas 光标回退；未开启相对触控板时零图层零开销
- 新增单机通用**相对触控板模式**（纯 JVM `TrackpadLogic`，零 `android.*` 依赖，默认关闭保持现有直接触控体验）：基于物理毫米速度的 3 段平滑加速曲线与 0.25 逻辑像素亚像素保真、1.6 mm 轻触防抖死区、单指轻点左键、零延迟双击按住拖动与三击、交错双指轻点右键、双指滚动与 `zwp_pointer_gestures_v1` 捏合缩放硬锁定解歧、防国产系统三指截屏冲突的安全三指轻点中键（可选三指拖动中键）、黑边留白区触控扩展、手写笔直控与实体鼠标自动隐藏软光标协同，并与悬浮修饰键条（`Ctrl`/`Shift`/`Alt`/`MMB`）深度联动；在 **设置 → 输入控制**（含灵敏度分段、自然滚动、轻触点击开关）、悬浮修饰条新增 `触控`/`Pad` 快捷按钮及运行中任务长按菜单支持零重启即时切换

#### 优化改进
- API 29+ 统一将 `xdg_popup` 弹出菜单/提示框作为父窗口 `ANativeWindow` 下的子 `ASurfaceControl` 图层渲染（按窗口活跃弹窗动态归一化 `20000 + rank * 512` 紧致 Z 序，严格位于硬件光标下方），彻底根治右键菜单遮挡硬件光标、消除 `PopupWindow` 创建延迟与重排闪烁并提前为后续外接屏 `Presentation` 扫清窗口令牌限制（API 26–28 完整保留 `PopupWindow` 降级路径）
- 完善虚拟修饰键与硬件键盘协同：C 侧补充 `Super/Meta`（`0x40` / 键码 `125`）及右侧物理修饰键（`54`/`97`/`100`/`126`）的 1:1 键码领养去重（杜绝右修饰键与虚拟修饰交错卡键）；瞬时失焦（如通知栏/浮窗/分屏焦点切换）保留已锁定的虚拟修饰键并在重新获焦时自动重同步，切后台仍全量清零
- 新增 `wl_cursor_test`（8 套 C 协议/Z 序/并发清理测试）与 `TrackpadLogicTest`（901 项纯 JVM 手势与加速曲线单测），覆盖率扩充至 **8 套 C 单测 + 16 套纯 JVM 单测**

#### Bug 修复
- 修复不支持 `zwp_text_input_v3` 的纯 Wayland 窗口与 `xwayland-satellite` 共存时，`WaylandImeController` 误判为 X11 窗口导致硬件键盘中文输入被吞或错发至后台 X11 窗口的问题（全面复用基于 `SO_PEERCRED` PID 与 session ID 的 `WaylandServer.isX11Window` 精准识别）
- 修复 `WaylandViewportController` 将主屏 Display 0 的局部 `preferredDisplayModeId` 与刷新率错套用于其他屏幕及 LTPO 屏幕 `getRefreshRate()` 与当前模式不一致导致锁 60Hz 的问题，改为按当前窗口所属 `Display` 动态查询最佳模式并同步至 C 侧每窗口 `refresh_hz`
- 修复 `WaylandKeyboardController.sendSyntheticKey` 在按住物理键盘修饰键时覆写清零 `phys_mods_depressed` 的问题，以及统一子图层弹窗下鼠标悬停离开弹窗漏发 `wl_pointer.leave` 与弹窗内按住拖出边界丢失隐式抓取的问题

### English

#### Added
- Implemented full `wl_pointer.set_cursor` support and a zero-overhead `ASurfaceControl` hardware cursor layer (`wl_cursor.c`, `CURSOR_Z = 100000`): procedural premultiplied-RGBA HiDPI default arrow, client SHM/`dmabuf` cursors (Pattern A/B commit order, immediate `wl_buffer.release`, `attach`/`offset` hotspot deltas, HiDPI/`@fit` scaling, and VSync-throttled animated cursors), explicit cursor hiding and `zwp_locked_pointer_v1` / `zwp_confined_pointer_v1` coordination, seamless physical-mouse coordinate handoff, and an API 26–28 Canvas fallback overlay; zero layers and zero overhead when disabled
- Added standalone **Relative Trackpad Mode** (pure-JVM `TrackpadLogic` with zero `android.*` dependencies; off by default to preserve existing direct-touch behavior): physical-mm 3-zone monotonic pointer acceleration with 0.25-logical-px sub-pixel remainder retention, 1.6 mm tap dead-zone, 1-finger tap left-click, zero-latency deferred double-tap-and-drag & triple-click, staggered 2-finger tap right-click, hard-locked 2-finger scroll vs. `zwp_pointer_gestures_v1` pinch disambiguation, OEM-screenshot-safe 3-finger tap middle-click (plus opt-in 3-finger drag MMB), letterbox thumb-pad forwarding, direct-pen stylus & auto-hide physical-mouse coexistence, and full `ModifierRailLogic` integration; live-toggleable in **Settings → Input Controls** (with sensitivity stops, natural scrolling, and tap-to-click), a new compact `Pad` button on the modifier rail, and the running-tasks window menu

#### Improved
- Unified API 29+ `xdg_popup` rendering as child `ASurfaceControl` layers parented to the window's `ANativeWindow` with dense per-window rank Z-ordering (`20000 + rank * 512`, strictly beneath `CURSOR_Z = 100000`), eliminating cursor occlusion over menus, `PopupWindow` creation latency, and raise-flicker while paving the way for external-display `Presentation` (API 26–28 preserves the legacy `PopupWindow` path)
- Hardened virtual/physical modifier parity: added `Super/Meta` (`0x40`, evdev `125`) and symmetric right-side physical modifier (`54`/`97`/`100`/`126`) 1:1 wire-key adoption in C (preventing stuck modifier keycodes), and preserved released `STATE_LOCKED` rail slots across transient focus losses with automatic focus-gain resynchronization (while backgrounding still clears all locks)
- Added `wl_cursor_test` (8 C protocol/Z-order/lifecycle suites) and `TrackpadLogicTest` (901 pure-JVM checks), expanding automated coverage to **8 host C test suites and 16 pure-JVM unit test suites**

#### Fixed
- Fixed `WaylandImeController` misidentifying non-`text_input_v3` native Wayland windows as X11 whenever `xwayland-satellite` was running in the same instance (causing swallowed or misrouted hardware-keyboard CJK), switching all three call sites to `SO_PEERCRED`/SID-backed `WaylandServer.isX11Window`
- Fixed `WaylandViewportController` applying Display 0's local `preferredDisplayModeId` and refresh rate across displays and fixed an LTPO `getRefreshRate()` vs. `getMode()` mismatch that could lock to 60 Hz; now queries each Activity's actual `Display` via `DesktopLogic.selectPreferredDisplayMode` and propagates per-window `refresh_hz` to C
- Fixed `WaylandKeyboardController.sendSyntheticKey` clobbering held physical `phys_mods_depressed`, plus popup `ACTION_HOVER_EXIT` (`wl_pointer.leave`) and implicit popup drag-grab behavior under unified child-`ASurfaceControl` popups

## v0.3.2 (2026-12-22)

### 中文

#### 新增功能
- Wayland 合成器实现 `zwp_relative_pointer_manager_v1`、`zwp_pointer_constraints_v1`（`locked_pointer` / `confined_pointer`）与 Android `requestPointerCapture()` 指针捕获，支持 3D 视角与游戏鼠标锁定；新增 `Ctrl+Alt+G` 强制逃生快捷键与持久约束抑制状态机
- Wayland 合成器实现 `zwp_pointer_gestures_v1` v3（捏合 / 滑动 / 按住），支持 Android 14+ 物理触控板捏合与多指滑动手势，以及对未绑定 `wl_touch` 客户端的双指模拟捏合缩放
- Wayland 合成器实现 `xdg-dialog-v1`（`xdg_wm_dialog_v1` v1）与三态模态 Z-Order 管理，准确区分真模态对话框与非模态浮动工具面板，并在运行中任务弹窗为模态窗口显示独立「模态窗口」徽章
- 补全内置 `MIN_XKB_KEYMAP` 与 Android 键码表的全部小键盘映射（`KP0`–`KP9`、运算符、`KP_Enter`、`Num_Lock` 及 `KEYPAD` 类型），同步 `NumLock`（`Mod2`）状态，修复 Blender 等应用的数字小键盘快捷键
- 新增客体 Turnip 独立哈希跟踪（`.applied-turnip-sha256`）与轻量 `#opengl-driver` 驱动快速同步（增/升/删驱动无需重建整个 `#runtime` 底座）
- 新增一键双侧（宿主 + 客体）Turnip 同版本原子安装流：按设备推荐变体严格匹配同 Tag 双资产，先双侧解压并校验 ELF 再两阶段原子提交（任一侧失败自动回滚不留半套），空闲时在后台自动重启 Wayland 并重拉 `xwayland-satellite`，安装完成后自动列出过期实例一键批量同步 `#opengl-driver`
- 基于 `TemplateLogic` 扩充至 6 套官方内置一键样板（新增 **GPU 性能基准演示**、**Blender + Krita 创意套件**、**VSCodium + Zed 开发工作站**、**本地 Vulkan AI (`llama-cpp-vulkan`)**，全量包均为开源且命中二进制缓存），并在模板管理与新建实例向导新增「官方」徽章、基于模板新建实例入口与自动实例命名
- 新增零热路径开销实时性能浮窗（GPU / FPS HUD，默认关闭）：关闭态不创建视图、不启定时器且 C 侧热路径零写入；开启后以穿透触摸的防打孔悬浮胶囊实时显示渲染路径（异步 Turnip `dmabuf` / `sync`/`poll` 回退 / `wl_shm`）与有效帧率（兼容主画布与子面渲染），支持右上/左上停靠及设置页与运行中任务菜单即时开关
- 新增可选悬浮修饰键与触控/手写笔中键（MMB）条（默认完全关闭，可在 **设置 → 输入控制** 开启）：折叠式边缘微胶囊展开提供 `Ctrl`/`Shift`/`Alt`/`MMB`（点按单次、双击或长按锁定、按住组合且支持跨设备手写笔取消自动升格）、`Esc`、`撤销/重做` 与指针捕获态手指解锁；C 侧拆分物理/虚拟修饰双掩码并 1:1 去重键事件；支持触控与手写笔中键拖拽（兼容 Blender Continuous Grab）及可选三指拖动中键（默认关闭并附 OEM 截屏提示）
- 新增 Tier 0.3 可靠性防线：
  - `rc=137`（`SIGKILL`）智能诊断：复用 `ptybridge` `/proc` 扫描（`countLiveChildProcesses` 与 `waitPidDetailed`）结合 30 秒滑动进程峰值/最低可用内存、`Settings.Global` 幽灵监控状态、API 31/32+ 区分与 stderr 输出，诚实区分幽灵进程限制、内存不足（`lmkd`）与未知查杀，覆盖终端、GUI 应用、Xwayland/D-Bus 与 Nix 构建全退出点，并冷启动检测 `ApplicationExitInfo` 整 App 后台查杀
  - 电池优化白名单零权限检测与引导：新增首页引导卡、**设置 → 后台防杀与进程限制** 实时诊断页（含国产系统后台策略说明）及三级降级授权跳转（直弹 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` → 电池列表 → 应用详情）
  - 删除实例（含无剩余实例时安全清空共享 `/nix` 缓存兜底）与商店卸载软件包后的一键 `/nix/store` GC 空间回收提示，支持可取消进度框与解析 Nix 原生释放统计
- 新增 Android ↔ Linux 双向图片剪贴板（支持原生 Wayland 与 X11）：Wayland 合成器放宽剪贴板 MIME 上限至 64、新增 `zwlr_data_control_manager_v1` v2（兼容旧版 `wl-copy`/`wl-paste`）、以 256 KiB/tick 非阻塞流式落盘（16 MiB 上限与超时保护，避免堵塞 `server_loop`）并支持客体退出后图片保活；Android 侧新增独立只读 `OronixClipProvider`（`exported="false"`、LRU 保留 3 图、4 层循环防抖、PNG 零解码直通与 JPEG/WebP/HEIC 有界转码）
- 新增零权限 `OronixDocumentsProvider`（Android SAF `today.honkai.oronix.documents`，无需任何存储权限）：按实例暴露用户家目录至系统「文件」与第三方 App 选取器，支持完整目录/文件读写增删改名、`findDocumentPath` 面包屑与低内存图片缩略图；严格采用 `Os.lstat` + `O_NOFOLLOW` 规范路径校验防御符号链接逃逸与 FIFO/socket 阻塞并隔离 `.ssh` 私钥目录；实例详情菜单新增「浏览文件」入口，`PortalBridge` 支持客体 `xdg-open` / `OpenURI` 以 `content://` 零权限直开家目录本地文件（免 `FileUriExposedException`）及同实例 `FileChooser` 零拷贝直通
- 新增本地 Vulkan AI 与长时算力保护：支持 4 层 Vulkan ICD 环境一致注入（`/etc/profile.d/oronix-gpu.sh`、`ptybridge` 启动前读取 `/etc/oronix/vk-icd`、`/etc/vulkan/icd.d/00-oronix-*.json` 软链及 `/etc/ssh/sshd_config.d/90-oronix.conf` / `/etc/environment` 托管块，同时导出 `VK_DRIVER_FILES` 与 `VK_ICD_FILENAMES` 且绝不向静态/SSH/musl 泄漏 `LD_PRELOAD`）；新增默认关闭的可选「保持 CPU 唤醒」（`PARTIAL_WAKE_LOCK`，随实例生命周期自动释放并在通知栏明示）、实时可用内存与 API 29+ 温控健康状态栏（运行中任务弹窗与可靠性设置页），并在「本地 Vulkan AI」官方模板新增 `Llama.cpp WebUI` 一键自启与 `xdg-open` 自动拉起浏览器入口

#### 优化改进
- 对齐客体 glibc 指纹（同时保留 Stage-0 Alpine 与 `apk`）：原子写入 `/etc/os-release`（`ID=oronix` / `Oronix Linux`）并移除 `/etc/alpine-release` 与 `/usr/lib/os-release`，在 `flake.nix` 底座中加入 `glibc.bin`（`ldd`、`getconf` 等，旧实例自动提示刷新底座），并在底座就绪时将 `/usr/bin/ldd` 与 `/bin/sh` 原子软链至 Nix 运行时（缺失时自动回退至 musl/BusyBox）
- `lkernel` 初始加载与用户态 `execve` 时更新内核进程名（`prctl(PR_SET_NAME)` 及非主线程 `execve` 同步写 `/proc/self/task/<pid>/comm`），并保留初始 `argv` 所在页原地覆写 `/proc/<pid>/cmdline`
- 解耦 Wayland 合成器全局锁 `g_lock` 与阻塞 GPU / Sync / Binder / SHM 呈送路径（引入每层 `op_lock`、代际令牌 `detach_gen`/`geom_gen`、短时 `g_vk_lock` 与不可变引用计数 `shm_map`），将 UI 线程上的重型呈送与销毁迁移至 `server_loop` 执行，同时保留 1 槽 Mailbox 零解锁热路径；缓存 `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` 的 `ENOTTY` 探测结果并记录首次同步路径日志
- PulseAudio 音频桥（`pabridge`）支持按硬件路径分级低延迟（`AAudio` MMAP + `adjust_latency` 下端到端总延迟由 50–70 ms 降至 18–25 ms；媒体默认流保持 ~72 ms，FastMixer 与蓝牙 A2DP 维持安全缓冲）并支持 `early_requests`
- GitHub 镜像升级为三态模式（`auto` / `direct` / `custom`，平滑迁移存量配置）；中文区无自定义代理时默认通过 `releases.atom` + `expanded_assets` 与公共镜像（`gh-proxy.com` / `ghfast.top`，带 10 分钟熔断冷却与直连回退）拉取 Turnip 发布列表，并补齐 `If-None-Match` / `304` 与 HTTP `429` / `Retry-After` 限流容错
- 完善三星 Snapdragon 8 Gen 2 OneUI 设备的 `8G2-OneUI` 驱动推荐（通过 `SEM_PLATFORM_INT` / `ro.build.version.oneui` 探测）与变体回退链，宿主 Turnip 改用内容哈希文件名避免 Android Bionic 同路径 `dlopen` 缓存
- 模块化拆分 `app/jni/` 原生核心（`pabridge`、`wlgpu`、`wlbridge` 系列）及超大 Java 文件（`WaylandActivity`、`WaylandServer`、`WaylandInputController` → 指针/键盘两块、`Distro` → `TurnipStore`/`GuestFsSync`、`TurnipActivity` → `TurnipRepo`、`InstanceDetailActivity` → `InstanceAppDialogs`/`InstanceSettingsDialog`），配套 7 套宿主机 C 单元测试与 15 套纯 JVM 单测
- 优化 `X11ImeBridge` 键位同步策略：在保留 Xwayland `GetInputFocus` 屏障的同时，将正常提交延迟由 50 ms 降至 15 ms，并新增按槽位时间戳的 40 ms 热槽复用保护修复连续粘贴 >32 个不重复汉字时的字符覆盖竞态

#### Bug 修复
- 修复 `Instance.effectiveVkIcd()` 将上游 `pkgs.mesa` 自带 DRM 版 `freedreno_icd.aarch64.json` 误判为 KGSL Turnip 导致首页/详情页虚假「Turnip + Zink」徽章及错误污染 Guest 环境变量的问题，升级为 8 态真实 GPU 状态分类；`LinuxService` 在 Wayland 就绪时无条件绑定只读 `libzinkkopper.so` 避免热同步后缺 shim
- 修复 `pabridge` 蓝牙切换重连后延迟被棘轮锁死在蓝牙高缓冲值、`align_up` 32 位无符号回绕归零、重开流后 `hw_latency_us` 残留旧设备值及 `CMD_GET_PLAYBACK_LATENCY` 部分欠载/帧域计数偏差
- 修复捕获态原始鼠标增量被 HiDPI/虚拟分辨率双重缩放、捕获态触控板未按 `MotionRange` 归一化、`PERSISTENT` 指针约束逃生后移动 1 像素立刻重锁死循环、`onPause` 导致 Java/C 指针锁永久失步、失焦/关窗后修饰键/鼠标键/触点残留（`Alt+Tab` 切回卡键、失焦释放按钮误发 `wl_pointer.enter`），以及合成按键清零 `CapsLock`/`NumLock` 的问题
- 修复 Android 14+ 物理触控板双指捏合与滑动手势被误译为左键拖拽的问题
- 全面修复 8 处手写笔防误触缺陷（按 `pointerId` 跟踪多指消除笔划飞线与独立触屏流腰斩、悬停抑制与 300 ms 抬笔冷却双指破窗、Android 13+ `ACTION_POINTER_UP | FLAG_CANCELED` 改发 `wl_touch.cancel` 杜绝误点击、跨弹窗与黑边防误触、跨弹窗悬停退出发错 `popupId`、C 侧 `nativeTouch` 活跃 `pid` 守卫与全生命周期触点清理）
- 修复 VS Code、Zed、`detect-libc`、`rustup`、`uv` 误判 Alpine/musl 以及 `fastfetch` / `ps` / `htop` / `pgrep` 显示 `liblkernel.so` 的问题
- 修复 `TurnipActivity` 在 UI 线程同步重启 `WaylandServer`、重启后未重拉 `xwayland-satellite`，以及 `StoreActivity` 执行 GC 后未清空共享 `/nix` 占用缓存的问题
- 修复独立终端漏调 `waitPid` 残留僵尸进程、`RunningTasksDialog` 强杀未标记用户主动停止、`NixStoreLogic.extractError` 吞掉构建 `exit 137` 状态码，以及删除最后一个实例时调 `collectGarbage()` 报错的问题
- 修复 `TemplateApplyHelper` 对 APK 内置官方模板误弹不可信命令警告、`TemplateLogic` 静态初始化提前调用 `I18n.t()` 竞态、持久指针锁二次拖拽跳变，以及 `WaylandViewportController` 单矩形覆盖系统手势排斥区的问题
- 修复 `DesktopLogic` 对 X11 应用误剥离 `LD_PRELOAD` 中的 `libzinkkopper.so` 导致 X11 Vulkan/DXVK/wgpu 丢失 KGSL `VK_KHR_display` 过滤的问题，以及 `PortalBridge` `xdg-open` 回退至容器内 `xdg-utils` 时经由 `$BROWSER`/`PATH` 重入造成无限递归的问题

### English

#### Added
- Implemented `zwp_relative_pointer_manager_v1`, `zwp_pointer_constraints_v1` (`locked_pointer` / `confined_pointer`), and Android `requestPointerCapture()` pointer capture for 3D viewports and games, with a `Ctrl+Alt+G` force-escape shortcut and persistent-constraint inhibition state machine
- Implemented `zwp_pointer_gestures_v1` v3 (pinch / swipe / hold) supporting Android 14+ physical trackpad pinch & multi-finger swipe gestures, plus emulated two-finger pinch-zoom for clients without `wl_touch`
- Implemented `xdg-dialog-v1` (`xdg_wm_dialog_v1` v1) and a 3-state modal vs. non-modal Z-order policy so floating tool panels do not hijack focus from parent windows, with a dedicated `Modal` badge in the running tasks dialog
- Added full numpad mappings to `MIN_XKB_KEYMAP` and Android `KEYMAP` (`KP0`–`KP9`, operators, `KP_Enter`, `Num_Lock`, and `KEYPAD` type) with `NumLock` (`Mod2`) synchronization for apps such as Blender
- Added independent guest Turnip hash tracking (`.applied-turnip-sha256`) and lightweight `#opengl-driver` syncing (adding, upgrading, or removing guest Turnip no longer requires rebuilding the entire `#runtime` base)
- Added one-tap dual-side (host + guest) Turnip same-tag transactional setup: matches the exact release tag across both assets using the device variant fallback chain, validates both ELFs before two-phase atomic commit (full rollback on any failure), restarts Wayland off the UI thread with `xwayland-satellite` recovery when idle, and offers one-tap batch `#opengl-driver` sync for stale instances
- Expanded built-in templates in pure-JVM `BuiltinTemplates` to 6 official presets (adding **GPU Benchmark Demo**, **Blender + Krita Creative Suite**, **VSCodium + Zed Dev Workspace**, and **Local Vulkan AI** with `llama-cpp-vulkan`, all FOSS and verified binary-cache-backed), with `Official` badges, create-instance-from-template actions, and auto-suggested instance names
- Added an opt-in zero-overhead real-time GPU/FPS HUD (disabled by default: zero views, zero timers, zero hot-path C writes when off): renders a touch-passthrough, cutout-safe capsule showing rendering path (async Turnip `dmabuf`, `sync`/`poll` fallback, `wl_shm`) and effective FPS (toplevel & subsurface aware), with top-right/top-left placement and live toggles in Settings and the running tasks menu
- Added an opt-in collapsible floating modifier & touch/stylus MMB rail (disabled by default; enable in **Settings → Input Controls**): provides `Ctrl`, `Shift`, `Alt`, `MMB` (tap oneshot, double-tap/long-press lock, chord-hold with separate-device stylus cancel promotion), `Esc`, `Undo`/`Redo`, and a finger-tappable `Unlock` pill during pointer capture; split C physical/virtual modifier dual-masks with 1:1 key dedup, touch/stylus MMB dragging (compatible with Blender Continuous Grab), and opt-in 3-finger drag MMB
- Added Tier 0.3 reliability defenses:
  - Smart `rc=137` (`SIGKILL`) diagnosis combining `ptybridge` `/proc` scanning (`countLiveChildProcesses`, `waitPidDetailed`), 30-second rolling peak process/low-RAM telemetry, `Settings.Global` phantom-monitor status, API 31 vs. 32+ detection, and stderr hints across terminal, GUI, Xwayland/D-Bus, and Nix command exit paths, plus startup `ApplicationExitInfo` whole-app background-kill post-mortem
  - Zero-permission battery optimization whitelist detection (`PowerManager.isIgnoringBatteryOptimizations`), Home guide card, unified **Settings → Background & Process Reliability** page, and 3-tier fallback system settings launch (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` → battery list → app info)
  - Post-instance-delete (with safe empty-store wipe when 0 instances remain) and post-uninstall `/nix/store` GC reclaim prompts with cancellable progress dialogs and parsed Nix freed-space summaries
- Added bidirectional Android ↔ Linux image clipboard (Wayland & X11): raised Wayland clipboard MIME cap to 64, advertised `zwlr_data_control_manager_v1` v2 for older `wl-copy`/`wl-paste`, switched guest-to-host image capture to budgeted 256 KiB/tick non-blocking file streaming (16 MiB cap, idle/total timeouts, and persistence after client exit), and added a dedicated read-only `OronixClipProvider` (`exported="false"`, 3-file LRU, 4-layer loop prevention, zero-decode PNG passthrough, and bounded two-pass JPEG/WebP/HEIC transcoding)
- Added a zero-permission `OronixDocumentsProvider` (`today.honkai.oronix.documents`, zero runtime storage permissions): exposes each instance's home directory to Android Files and SAF pickers with full CRUD, `findDocumentPath` breadcrumbs, and bounded seekable image thumbnails; enforces strict `Os.lstat` + `O_NOFOLLOW` canonical containment (blocking symlink escapes, FIFOs/sockets, and `.ssh` private keys); added a `Browse Files` menu action in instance details, `PortalBridge` local `file://` / `xdg-open` launching via `content://` (no `FileUriExposedException`), and zero-copy same-instance `FileChooser` resolution
- Added local Vulkan AI & long-running compute guardrails: 4-layer Vulkan ICD parity (`/etc/profile.d/oronix-gpu.sh`, `ptybridge` pre-shell `/etc/oronix/vk-icd`, `/etc/vulkan/icd.d/00-oronix-*.json` symlinks, and `/etc/ssh/sshd_config.d/90-oronix.conf` / `/etc/environment` managed blocks exporting both `VK_DRIVER_FILES` and `VK_ICD_FILENAMES` with zero static `LD_PRELOAD`/Zink leaks); opt-in `PARTIAL_WAKE_LOCK` (`Keep CPU awake`, off by default, lifecycle-managed with ongoing notification indicator); live RAM & API 29+ thermal health strip in the running tasks dialog and Reliability settings; and a one-tap `Llama.cpp WebUI` shortcut in the Local Vulkan AI official template with automatic browser launch via `xdg-open`

#### Improved
- Aligned guest glibc fingerprint while keeping Stage-0 Alpine/`apk` intact: atomically write `/etc/os-release` (`ID=oronix` / `Oronix Linux`), remove `/etc/alpine-release` and `/usr/lib/os-release`, include `glibc.bin` (`ldd`, `getconf`, etc.) in `flake.nix` `runtime` (with automatic refresh prompts for existing instances), and atomically symlink `/usr/bin/ldd` and `/bin/sh` to the Nix runtime with musl/BusyBox fallbacks
- Updated `lkernel` to set kernel process names (`prctl(PR_SET_NAME)` plus `/proc/self/task/<pid>/comm` for worker-thread `execve`) and overwrite `/proc/<pid>/cmdline` in-place while retaining only the initial `argv` page(s) across `execve`
- Decoupled the global Wayland compositor lock `g_lock` from blocking GPU, sync, Binder, and SHM presentation (introducing per-layer `op_lock`, `detach_gen`/`geom_gen` generation tokens, leaf `g_vk_lock`, and refcounted immutable `shm_map`), moving heavy UI-thread presents and destroys to `server_loop` while keeping the 1-slot Mailbox coalescing hot path lock-free; cached `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` `ENOTTY` fallback and added one-shot sync-path diagnostics
- Added hardware-aware tiered latency calculation to `pabridge` (reducing end-to-end latency on AAudio MMAP `adjust_latency` streams from 50–70 ms down to 18–25 ms while keeping ~72 ms media defaults and safe FastMixer/Bluetooth A2DP floors) and wired `early_requests`
- Upgraded GitHub mirror configuration to 3-state `auto` / `direct` / `custom` (losslessly migrating existing preferences); for Chinese locales without a proxy in `auto` mode, Turnip release discovery defaults to `releases.atom` + `expanded_assets` over accelerated mirrors (`gh-proxy.com` / `ghfast.top` with 10-minute failure cooldown and direct fallback), alongside `If-None-Match` / `304` caching and HTTP `429` / `Retry-After` handling
- Added Samsung Snapdragon 8 Gen 2 OneUI detection (`SEM_PLATFORM_INT` / `ro.build.version.oneui`) for `8G2-OneUI` Turnip recommendations with variant fallback chains, and switched host Turnip storage to content-hashed filenames to avoid Android Bionic same-path `dlopen` caching
- Modularized native `app/jni/` sources (`pabridge`, `wlgpu`, `wlbridge`) and oversized Java classes (`WaylandActivity`, `WaylandServer`, `WaylandInputController` → pointer/keyboard split, `Distro` → `TurnipStore`/`GuestFsSync`, `TurnipActivity` → `TurnipRepo`, `InstanceDetailActivity` → `InstanceAppDialogs`/`InstanceSettingsDialog`), now backed by 7 host C test suites and 15 pure-JVM unit test suites
- Improved `X11ImeBridge` keymap synchronization: trimmed post-barrier settle delay from 50 ms to 15 ms while adding a 40 ms per-slot reuse guard to prevent character overwrites during >32-unique-character CJK pastes

#### Fixed
- Fixed `Instance.effectiveVkIcd()` treating upstream `pkgs.mesa`'s DRM-only `freedreno_icd.aarch64.json` as KGSL Turnip (which caused false "Turnip + Zink" badges and polluted guest GPU env vars), replacing it with an 8-state GPU classifier; unconditionally bound read-only `libzinkkopper.so` when Wayland is active so hot-synced drivers do not miss the shim
- Fixed `pabridge` Bluetooth A2DP reconnect ratcheting latency permanently high, `align_up` 32-bit unsigned wraparound near `UINT32_MAX`, stale `hw_latency_us` after reopen, and `CMD_GET_PLAYBACK_LATENCY` partial-underrun / sample-rate domain accounting
- Fixed captured raw mouse deltas being attenuated by HiDPI and virtual-resolution scaling, unnormalized captured touchpad sensor units, `PERSISTENT` constraints immediately re-locking after escape, `onPause` Java/C pointer-lock desync, 8 focus-loss / window-close stuck modifier/button/touch leaks (including bogus `wl_pointer.enter` on unfocused releases), and synthetic keys clearing `CapsLock`/`NumLock`
- Fixed Android 14+ physical trackpad pinch and swipe gestures being misinterpreted as left-button drags
- Fixed 8 stylus palm-rejection bugs (per-`pointerId` tracking eliminating fly-lines and cut strokes from concurrent touchscreen streams, hover suppression and 300 ms post-pen cooldown with 2-finger pinch breakout, API 33+ `ACTION_POINTER_UP | FLAG_CANCELED` emitting `wl_touch.cancel` instead of phantom clicks, cross-popup & letterbox palm filtering, wrong `popupId` on cross-popup hover exit, and C-side active-`pid` touch guards)
- Fixed Alpine/musl misdetection in VS Code, Zed, `detect-libc`, `rustup`, and `uv`, and fixed `fastfetch`, `ps`, `htop`, and `pgrep` reporting `liblkernel.so`
- Fixed `TurnipActivity` calling `WaylandServer.restart()` on the UI thread without respawning `xwayland-satellite`, and fixed `StoreActivity` leaving cached shared `/nix` size stale after GC
- Fixed dedicated terminals leaking zombies by skipping `waitPid`, `RunningTasksDialog` force-kills triggering false `rc=137` alerts, `NixStoreLogic.extractError` hiding `exit 137` build errors, and `collectGarbage()` failing after deleting the last instance
- Fixed `TemplateApplyHelper` showing untrusted-command warnings for APK-bundled official templates, `TemplateLogic` `<clinit>` calling `I18n.t()` prematurely, consecutive locked-pointer drag jumps, and single-rect system gesture exclusion overwrites in `WaylandViewportController`
- Fixed `DesktopLogic` stripping `libzinkkopper.so` from `LD_PRELOAD` for X11 apps (which inadvertently removed KGSL `VK_KHR_display` filtering for X11 Vulkan/DXVK/wgpu apps), and fixed an infinite recursion loop when `PortalBridge`'s `xdg-open` shim fell back to container `xdg-utils` with `$BROWSER`/`PATH` still pointing at `/run/user/0/bin/xdg-open`

## v0.3.1 (2026-12-22)

### 中文

#### 新增功能
- 新增轻量级多语言架构（构建期编译 DEFLATE 压缩行索引资产，每语种约 20 KB），内置英文与简体中文，支持应用内手动切换语言与社区单文件 PR 贡献
- 新增每窗口视口尺寸与虚拟分辨率模式（全屏、固定分辨率 1:1 居中、虚拟分辨率等比 HWC 硬件铺满、`client` / `client@fit` 客户端自定尺寸），支持应用设置持久化、模板导入导出、运行中任务弹窗一键实时切换及按客户端动态同步 `wl_output.scale`

#### 优化改进
- 默认客体语言环境 `LANG` 切换为 `en_US.UTF-8`（默认底座已内置 `glibcLocales`，Stage-0 引导期自动回退 `C.UTF-8`）
- 首次启动默认镜像源按应用语言自动选择（中文默认清华 TUNA，非中文默认官方上游）
- 绑定挂载上限由 16 条提升至 128 条（UI 预留 5 条系统挂载，支持最多 123 条用户挂载），并改为系统挂载优先合并
- Wayland GPU 呈现器新增 1 槽 Mailbox 帧合并，合成器升级至 `wl_compositor` v6（支持 `preferred_buffer_scale` / `preferred_buffer_transform`），`dmabuf` 呈现按目标物理尺寸分配 AHB 并启用 `VK_FILTER_LINEAR` 降采样，大幅降低无效 Blit

#### Bug 修复
- 修复 `pick_slot` / `on_tx_complete` 同步导致的低刷新率与无帧回调渲染缓冲池阻塞，以及非分数缩放客户端的超采与坐标对齐问题
- 修复用户挂载过多时挤掉 `/nix`、Wayland、音频与 Zink 系统挂载的问题，并修复多处依赖中文文案的分支判断

### English

#### Added
- Added lightweight i18n architecture (build-time compiled, DEFLATE-compressed line-indexed assets, ~20 KB per language) with English and Simplified Chinese, in-app manual language switching, and single-file JSON community PR support
- Added per-window viewport sizing and hardware-scaled virtual resolution modes (fullscreen, 1:1 centered, aspect-fit HWC upscale, and unmaximized `client` / `client@fit`), with per-app & template persistence, live switching in the running tasks dialog, and per-client `wl_output.scale` synchronization

#### Improved
- Switched default guest `LANG` to `en_US.UTF-8` (`glibcLocales` already included in the default base, with automatic `C.UTF-8` fallback during Stage-0 bootstrap)
- Selected default Nix mirror by active locale on fresh install (Tsinghua TUNA for Chinese, Official Upstream otherwise)
- Raised `-b` bind mount limit from 16 to 128 (reserving 5 slots for system mounts, up to 123 user mounts in UI) and prioritized system binds ahead of user binds
- Added 1-slot Mailbox frame coalescing to the Wayland GPU presenter, upgraded the compositor to `wl_compositor` v6 (`preferred_buffer_scale` / `preferred_buffer_transform`), and capped `dmabuf` AHB allocations to physical target size with `VK_FILTER_LINEAR` downsampling

#### Fixed
- Fixed `pick_slot` / `on_tx_complete` slot pacing stalls under uncapped or low-refresh rendering, as well as non-fractional client oversampling and coordinate alignment
- Fixed user bind mounts crowding out `/nix`, Wayland, PulseAudio, and Zink system mounts, and replaced hardcoded Chinese string checks in core logic

## v0.3.0 (2026-12-21)

### 中文
- 新增分屏场景下从 Android 向 Linux 窗口拖拽传文件（支持 Wayland 与 X11）
- 新增内置 SSH 密钥库（纯 Java 生成 Ed25519/RSA、安全同步到容器）与声明式安装模板
- 重构设置子页面与新建实例向导，新增运行中任务快速切换、关于与赞助页面
- 修复 Dolphin/XDG 默认应用、终端退出递归崩溃、Nix 镜像预拉取及多项安全边界问题
- APK 改为仅打包 `arm64-v8a`，减小安装包体积

### English
- Added split-screen Android-to-Linux drag-and-drop file transfer (Wayland & X11)
- Added built-in SSH key vault (pure-Java Ed25519/RSA generation & guest sync) and declarative install templates
- Redesigned settings sub-pages and create-instance wizard; added running tasks switcher, About, and Sponsor pages
- Fixed Dolphin/XDG default apps, terminal exit recursion crash, Nix mirror prefetch, and multiple security/UI issues
- Packaged `arm64-v8a` only to reduce APK size
