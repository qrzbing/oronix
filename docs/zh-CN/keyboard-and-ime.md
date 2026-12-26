[← README](../../README_zh.md) | [English](../keyboard-and-ime.md) | 简体中文

# 键盘、输入法、快捷键与 KeyBridge 伴生插件

Oronix 同时覆盖触屏软键盘（Gboard、搜狗、百度、三星等）、USB / 蓝牙 / 平板磁吸实体键盘、自定义宿主快捷键、实体按键重映射，以及面向平板重度键鼠用户的可选独立零网络权限伴生插件（**Oronix KeyBridge**）。

> 如需查阅 3 态格 IME 状态机形式化定义、AOSP API 29–35 物理不变量、分屏/弹窗焦点交接机制与模块化调试规范，请参阅 **[IME Bridge 架构设计与状态机规范](./ime-architecture.md)**。

---

## 输入能力分层一览

| 层级 / 模式 | 主包新增权限 | 适用场景 | 解决的核心问题 |
| :--- | :--- | :--- | :--- |
| **软键盘 + 悬浮修饰键栏** | 无 | 手机、无实体键盘的平板、外接屏触控板模式 | Wayland `zwp_text_input_v3` 与 X11 中文/Unicode 输入法，以及 `Ctrl`/`Alt`/`Super` + 软键盘快捷路由（`Ctrl+A/C/V/Z/Backspace`） |
| **实体键盘（`Android 输入法` + `onKeyPreIme`）** | 无 | 日常使用实体键盘并依赖 Android 中文输入法 | 保留原生中文拼音组字，同时通过 `onKeyPreIme()` 免权限抢回被输入法误吞的组合键与改键 |
| **实体键盘（`桌面 / XR 直通`）** | 无 | 游戏、终端、Linux `fcitx5`、外接屏/XR 办公 | 抑制 Android `InputConnection` 绑定，实体键直达 Linux 且不弹出手机输入法条 |
| **宿主快捷键自定义与实体改键** | 无 | 全平台（尤其不装插件的国产平板） | 自定义「解锁指针」「切换外屏窗口」「开关开始菜单」「开关安卓输入法」，并支持 5 槽位实体键重映射（`CapsLock`、`Right Alt`、`Right Ctrl`、`Esc`、`` ` ``） |
| **Oronix KeyBridge 独立伴生插件** *（可选）* | **无** *（独立约 `42 KB` Release、零权限 APK）* | HyperOS / ColorOS / MagicOS / OneUI 平板外接物理键盘 | 抢回被系统 `PhoneWindowManager` 截胡的 `Super/Win`、`Super+*`、`Alt+Tab`、`Alt+F4`、`Alt+Space`、`Alt+Esc`（及按需开启的裸 `Esc`、`Ctrl+Space`、`F1–F12` 或全屏全量键） |

---

## 软键盘、输入法与虚拟修饰键快捷路由

### 窗口软键盘与 X11 输入法

- **Wayland 中文 / Unicode 输入法（`zwp_text_input_v3`）**：在 **设置 → 窗口软键盘**（仅控制屏幕软键盘布局；本机实体键盘模式位于 **设置 → 实体键盘与快捷键**）中按需选择：
  - **压缩窗口（默认）**：自动收缩 Wayland 视口，保证编辑器与终端的输入框不被软键盘遮挡。
  - **悬浮覆盖**：软键盘浮在画面上方，不触发窗口重排（适合游戏与全屏应用，以及 VS Code 等 Chromium/Electron 应用——它们的窗内菜单会在窗口尺寸变化时自动关闭）。
  - **平移跟随**：与悬浮覆盖一样不缩放 Linux 窗口，但键盘弹出期间画面会上移，让文本光标停在键盘上方一个舒适的位置（约为可见区域的四分之一，24–96 dp）。只有光标将要离开这段舒适区间时画面才会移动。不上报光标位置的应用（VS Code 等 Electron 应用）则改为跟随你最后一次点按的位置。
  - 三种布局都可以按应用单独设置（长按应用卡片 → **编辑显示与启动设置**）。
    - 若 Oronix 在 **调整窗口大小** 布局下检测到键盘刚收起又立刻弹回（典型现象：菜单弹出后马上消失），会显示一张半透明小卡片，标明是哪个应用，并提供 **为此应用启用**（仅把该应用切到平移跟随）与 **本次不再提醒**。卡片约十秒后自动消失，每个应用每次会话最多提示一次。
  - **触屏弹出软键盘的时机** 决定需要多强的依据才弹出软键盘：**输入框获得焦点时**（默认）、**点击输入框时** 或 **仅手动唤出**（悬浮输入法按钮、快捷键、快捷菜单）。在实例内长按任意应用卡片，还可按应用单独覆盖软键盘模式与弹出时机。
- **无根 X11 输入法（`X11ImeBridge`）**：支持通过手动唤起的软键盘或外接实体键盘配合 Android 输入法向 X11 窗口提交中文与 Unicode 文本。

### 悬浮修饰键栏 + 软键盘快捷路由

现代 Android 软键盘（Gboard、搜狗、百度、三星等）在启用输入法协议时默认发送文本编辑指令（`setComposingText`、`commitText`、`deleteSurroundingText`、`deleteSurroundingTextInCodePoints`）而非原始 `KeyEvent`。开启 **悬浮修饰键与中键条**（**设置 → 触控与触控板**）或使用外接屏 **触控板控制器** 底栏时，Oronix 会将激活虚拟修饰键期间的软键盘操作准确路由为 Linux evdev 快捷键（同时兼容 `zwp_text_input_v3` 与 X11 / 手动软键盘）：

- **点按单次、按住组合与锁定连发**：
  - **点按（One-shot）**：点修饰栏 `Ctrl` / `Alt` / `Super` 再点软键盘字母或符号 → 发送对应 Linux 快捷键（如 `Ctrl+A/C/V/Z/S/F`）并自动熄灭单次修饰键。
  - **按住（Hold-chord）**：一手拇指按住修饰栏 `Ctrl`、另一手点软键盘按键，松开修饰键即干净恢复关闭态，不会卡在 one-shot 或锁定态。
  - **长按 / 双击锁定**：锁定 `Ctrl` 后连续点按 `z` 执行多步撤销时，采用 250 ms 合并防抖 `restartInput`，保持 `InputConnection` 存活不闪烁、不丢键、不向编辑器泄漏 `"zz"`；解除修饰键后立即刷新同步。
- **句首自动大写剥离与符号保留**：
  - 在空输入框触发句首自动大写（`'A'..'Z'`）时，若仅激活了 `Ctrl`/`Alt`/`Super` 而未激活虚拟 `Shift`，会自动剥离隐式 Shift，保证行首 `Ctrl+C` 不会误发为 `Ctrl+Shift+C`。
  - 符号键自带 Shift（如 `Ctrl++`、`Ctrl+_`、`Ctrl+{`、`Ctrl+?`）以及显式激活虚拟 `Shift`（如 `Ctrl+Shift+Z`）会正常保留 Shift。
- **删词快捷键（`Ctrl+Backspace` / `Ctrl+Delete`）**：
  - 在周边文本 UTF-16 换算**之前**优先拦截，确保光标位于**行首/空文本**或 **Emoji 代理对** 之后时，`Ctrl+Backspace` 依然稳定生效。
- **零干扰正常打字与粘贴**：
  - 正在进行中文拼音/英文选词组字、多字符剪贴板粘贴、滑行输入或锁定虚拟 `Shift` 打中文时全部按原通道放行；普通文本回退路径改走隔离的 `sendPlainKey`，绝不误叠当前锁定的虚拟 `Ctrl`/`Alt`/`Super`。
  - 在繁忙的 X11 窗口（`X11ImeBridge` 逐字投递期间），快捷键会按 FIFO 排队在未发完的中文之后执行，避免 `Ctrl+Z` 插队撤销错位。

---

## 实体键盘模式、自定义宿主快捷键与实体按键重映射

在 **设置 → 实体键盘与快捷键**（也可从 **设置 → 外接显示器** 进入）配置。该页面将 **实体键盘输入（单屏 / 桌面 / XR）**（**安卓输入法桥接（默认）** 与 **实体键盘直通（桌面 / XR）**）置于顶部；当选择 **安卓输入法桥接** 时，紧接展示单屏 **实体键盘安卓输入法窗口** 策略（**隐藏（默认）** / **保留悬浮按钮（按需手动唤起）** / **自动跟随输入框（候选条）**，适配 Xime、Gboard 等带实体键盘精简候选条的输入法，避免盲打；自动跟随建议搭配 **窗口软键盘 → 悬浮覆盖** 以避免窗口随候选条高度反复缩放），下方为宿主快捷键、实体改键与 KeyBridge；修改立即对所有已开窗口和外接屏生效，**零额外权限**。

### 宿主快捷键

| 动作 | 生效作用域 | 默认组合 | 内置免拦截预设与说明 |
| :--- | :--- | :--- | :--- |
| **解锁指针** | 指针捕获 / 锁定态 | `Ctrl+Alt+G` | `Ctrl+Alt+G`、`Ctrl+Alt+U`、`Ctrl+Alt+Backspace`（支持禁用并附防自锁提示） |
| **切换外屏窗口** | 外接显示器投屏 | `Alt+Tab` | ``Alt+` ``、`Ctrl+Alt+Tab`、`Alt+Tab`；支持 `Shift` 反向切换与虚拟修饰键 |
| **开关开始菜单** | 外接显示器投屏 | `Ctrl+Alt+Space` | `Ctrl+Alt+Space`、`Ctrl+Alt+M`、`Alt+Space`；外屏 0 窗口时同样可用 |
| **开关安卓输入法** | 全局 Wayland（单屏与外屏） | `禁用` | `Ctrl+Alt+K`、`Ctrl+Alt+I`、`Ctrl+Alt+O`；免触屏按需唤起或隐藏安卓输入法窗口 / 候选条 |

- **防劫持组合键录制器（`KeyRecorderDialog`）**：实时预览已按下的修饰键，通过失焦、`FLAG_CANCELED` 或修饰键孤立释放自动识别 OEM 系统抢键并提示一键点选安全预设，同时校验冲突与防自锁。
- **外接屏开始菜单实体键盘直输**：检测到实体键盘在线时，打开开始菜单直接预聚焦搜索框且不误弹手机软键盘（保障中文拼音首字不漏拼），首项高亮支持回车直启，并兼容重映射 `Esc` 的防穿透关闭。

### 实体按键重映射（5 个精选槽位）

重映射在宿主快捷键判定**之前**生效，支持左右修饰键独立掩码计算，并自动处理 Android `CapsLock` 锁定标志位：

| 实体按键 | 可选 Linux 目标键 |
| :--- | :--- |
| `CapsLock` | 默认（`CapsLock`）、`Esc`、`Left Ctrl`、`Left Super`、禁用 |
| `Right Alt` | 默认（`Right Alt`）、`Left Super`、`Right Ctrl`、`Esc` |
| `Right Ctrl` | 默认（`Right Ctrl`）、`Left Super`、`Right Alt` |
| `Esc` | 默认（`Esc`）、`CapsLock`、`` ` `` |
| `` ` ``（反引号） | 默认（`` ` ``）、`Esc` |

### `onKeyPreIme()` 零权限防输入法抢键

`WaylandView`、`TrackpadView` 与开始菜单搜索框均实现了 `onKeyPreIme()`：在事件到达 Android 输入法之前提前截获 `Ctrl`/`Alt`/`Meta` 组合键、`Shift+Space` 与已重映射按键，同时保留裸 `Shift` 中英切换、正常打字与中文组字过程。

---

## 可选独立伴生插件：Oronix KeyBridge

### 为什么要拆成独立伴生 APK？

即便有了 `onKeyPreIme()` 和自定义预设，HyperOS、ColorOS、MagicOS、OneUI 等平板 ROM 仍会在 `PhoneWindowManager` 层截胡 **`Super/Win`**、**`Super+*`**、**`Alt+Tab`**、**`Alt+F4`** 以及部分机型上的裸 **`Esc`** 与 **`Ctrl+Space`**——普通免 Root 应用永远收不到这些按键。

免 Root 环境下只有无障碍服务（`FLAG_REQUEST_FILTER_KEY_EVENTS`）排在 `PhoneWindowManager` 之前。但 Oronix **坚决不在主包（`today.honkai.oronix`）中声明 `BIND_ACCESSIBILITY_SERVICE`**：

1. **普通用户零负担**：不外接实体键盘的绝大多数用户不受 Android 13–15 侧载「受限设置」阻拦，也不会让主包背上手机管家高危权限组合。
2. **Linux 内核 UID 物理隔离**：Oronix 主进程与 `--no-sandbox` 浏览器/Electron 共享同一 UID；把无障碍拆到独立包 `today.honkai.oronix.keybridge` 后，系统全局按键过滤运行在完全独立的零网络权限 UID 沙盒内。

### 安全与隔离机制

- **零权限（无 `INTERNET`）**：`oronix-keybridge.apk`（Release 约 `42 KB`，纯 Java、0 个 `.so`，独立维护于 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)）不申请任何 `<uses-permission>`，物理上无法联网、无法访问存储或麦克风。
- **禁止读取屏幕内容**：静态声明 `android:canRetrieveWindowContent="false"`（由独立仓库 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 的 `check-arch.sh` 与 `verify-apk.py` 构建门禁双重强制校验）。
- **双向密码学鉴权**：每次 Binder 事务在读取任何 Parcel 字节前均校验 `Binder.getCallingUid()`、单包 UID 归属（`today.honkai.oronix` / `today.honkai.oronix.keybridge`）、`PackageManager.checkSignatures()` 与对称 SHA-256 证书指纹。
- **插件侧独立安全上限**：伴生插件自身持久化 **最大允许范围（默认：系统快捷键）**，主包无法通过 IPC 越权提升到「扩展桌面按键」或「全部实体按键」，必须由用户在插件应用内显式授权。
- **锁屏硬门禁与双前台校验**：
  - 锁屏（`KeyguardManager.isKeyguardLocked()`）或息屏（`!PowerManager.isInteractive()`）时无条件放行全部按键，绝不触碰锁屏密码。
  - 叠加 Oronix 宿主活跃态与 `TYPE_WINDOW_STATE_CHANGED` 前台包校验（拒绝 `windowId < 0` 的后台伪造事件；切去其他应用瞬间自动关闭门控）。
  - **27 个永久系统键**（`Home`、`返回`、`电源`、`休眠/唤醒`、`音量`、`静音`、`多任务`、`亮度`、`相机`、`媒体控制`、`通话`、`语音助手`）在任何模式下永不拦截。
  - **分屏自动降级**：「全部实体按键」在分屏/小窗或开始菜单打开时自动降级为「系统快捷键」。
  - **防卡键与跨通道定序**：按 `(deviceId, keyCode)` 追踪全部已拦截按键，在失焦、降级、`onUnbind` 或主进程崩溃（`binderDied`）时自动合成释放并吸收孤立 `UP`；客户端强制 `seq` 单调递增并配合跨通道 `ModWatermark`（内核 `eventTime` 水位），彻底避免 `Alt+Tab` 快速同时松手导致 `Alt` 卡死。

### 按键接管范围说明

| 范围档位 | 接管的实体按键（仅 Oronix 前台且未锁屏时生效） |
| :--- | :--- |
| **关闭（`off`）** | 不通过 KeyBridge 接管任何按键。 |
| **系统快捷键（默认，`shortcuts`）** | `Super/Win`（`Meta_L`/`Meta_R`）及全部 `Meta+*`、`Alt+Tab`（含 `Shift`/`Ctrl` 变体）、`Alt+F4`、`Alt+Space`、`Alt+Esc`、``Alt+` ``、`Ctrl+Esc`、`Ctrl+Alt+Del`，以及经合法性校验的 Oronix 自定义宿主快捷键；正常打字与安卓输入法完全不受影响。 |
| **扩展桌面按键（`extended`）** | 包含「系统快捷键」全部内容，额外增加裸 **`Esc`**、**`Ctrl+Space`**、`F1–F12`、`CapsLock`、`Menu`、`PrintScreen`、`Pause`、`ScrollLock`、`Search` 与全部 `Alt+*` / `Ctrl+Alt+*` 组合（正常打字仍走安卓输入法）。需先在 KeyBridge 插件内提高允许上限。 |
| **全部实体按键（仅全屏，`all`）** | Oronix 全屏时接管全部非系统实体键直通 Linux（绕过安卓输入法；分屏/小窗及开始菜单打开时自动降级为「系统快捷键」）。需在插件与 Oronix 两侧同时显式授权。 |

### 安装与开启步骤

1. **安装同源同签名 APK**：打开 **Oronix → 设置 → 扩展与组件**（也可从 **设置 → 实体键盘与快捷键** 的快捷入口直达），清单发布后即可一键下载并通过 SHA-256 与同签名校验直接安装/升级 `oronix-keybridge`；也可手动从 [`Era-Nova/oronix-keyboard` Releases](https://github.com/Era-Nova/oronix-keyboard/releases) 下载安装 `oronix-keybridge-v*.apk`（同页也提供 `-debug.apk`；或自行源码编译两个仓库时使用同一签名密钥，详见 [从源码构建](./building.md)）。签名不一致会被安全校验拒绝。
2. **解锁 Android 13–15「受限设置」**（侧载安装必需）：
   - 进入系统 **设置 → 应用 → Oronix KeyBridge** → 点击右上角 **⋮** → 选择 **允许受限制的设置**。
3. **开启无障碍服务**：
   - 打开 **Oronix → 设置 → 实体键盘与快捷键**（或直接打开 **Oronix KeyBridge**）→ 点击 **无障碍设置** → 启用 **Oronix KeyBridge**。
   - 返回 Oronix，状态卡片变为 **已生效**（默认「系统快捷键」）。
4. *（可选）***解锁扩展或全量档位**：
   - 打开 **Oronix KeyBridge**，在插件界面将 **最大允许范围** 提高到所需档位，再回 Oronix 的 **设置 → 实体键盘与快捷键** 选择对应范围。
5. *（HyperOS / ColorOS / MagicOS 建议）*在 **Oronix KeyBridge → 应用信息** 中将省电策略设为**无限制**，防止系统后台查杀导致无障碍服务停摆。

### 已知硬件与平台边界

- **极早期硬件/系统硬拦截键**：部分在 `interceptKeyBeforeQueueing` 阶段消费的按键（如硬件电源键、`Fn` 固件层、部分 ROM 写死的 `Win+L` 锁屏）早于无障碍过滤器，免 Root 无法接管。
- **固件直接发 `KEYCODE_BACK` 的键盘**：少数平板磁吸/蓝牙键盘的 `Esc` 键在硬件固件层发的是 `KEYCODE_BACK`。因 `Back` 属于永久放行系统键，建议切换键盘系统模式（如 Windows/Linux 模式）或在 Oronix **设置 → 窗口返回行为** 中设为 **发送 `Esc`**。
- **银行/反作弊应用检测**：部分金融或游戏反作弊应用只要检测到系统启用了任意第三方无障碍服务就会提示关闭（不区分 `canRetrieveWindowContent="false"`）。由于 KeyBridge 是独立伴生包，你可以随时单独关闭或卸载插件而不影响 Oronix 主程序。
- **分屏安全说明**：因 `canRetrieveWindowContent="false"` 无法查询 WindowManager 窗口坐标，Android 在分屏模式下仍会上报 `isFullScreen=true`；因此「全部实体按键」档位须在插件内显式开启，且 Oronix 进入分屏多窗口时会自动降级为「系统快捷键」。
