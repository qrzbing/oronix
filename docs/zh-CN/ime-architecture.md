[← 返回 README](../../README_zh.md) | [English](../ime-architecture.md) | 简体中文 | [键盘与输入法使用指南](./keyboard-and-ime.md) | [架构总览](./architecture.md)

# Oronix IME Bridge 架构设计与状态机规范

> 本文档完整定义 Oronix（`minSdk=29`, `targetSdk=35`）Android ↔ Linux IME 桥接层的形式化状态机、正交配置模型、跨平台焦点交接机制、关键工程权衡与模块化调试体系。所有不变量、状态转移与边界处理均与代码实现及 `ImePolicyLogicTest` 单元测试严格一致。

---

## 1. 设计目标与架构分层

在 Android 上为无根 Linux（Wayland + rootless X11）应用桥接宿主输入法，本质上是在协调两套完全不同的输入模型：
- **Android 侧**：将焦点拆分为全局唯一的 **Window Focus** 与每窗持久的 **View Focus**，并将 IME 拆分为 **L1 会话通道（`InputConnection`）** 与 **L2 软键盘窗体（`InputMethodService` / `WindowInsets.Type.ime()`）**。
- **Linux 侧**：Wayland `zwp_text_input_v3` 是跨进程异步协议，窗口失焦即 `leave` 清零，重新获焦后需等待客户端 UI/渲染线程异步回传 `enable`；而 Xwayland 下无内置 XIM 服务器，默认走 `X11ImeBridge` 终态提交。

为了彻底消除“状态量散落四处、补丁互相打架”的脆弱性，Oronix 将 IME 体系严格划分为 **4 层**，且所有核心决策收敛到 **零 `android.*` 依赖的纯 JVM 状态机** [ImePolicyLogic.java](../../app/java/today/honkai/oronix/input/ImePolicyLogic.java)：

```mermaid
flowchart TD
    subgraph Linux["Linux Guest（Wayland / Xwayland）"]
        WL["zwp_text_input_v3\n(enable/disable/surrounding/cursor_rect)"]
        X11["Xwayland 窗口\n(X11ImeBridge / 预留 oronix-xim)"]
    end

    subgraph Native["Native 合成器（libwlbridge.so）"]
        SEAT["wl_seat.c / wl_dispatch_input.c\nCB_IME_STATE · CB_IME_SURR · CB_IME_CURSOR"]
    end

    subgraph PureJVM["纯 JVM 策略层（零 android.* 依赖）"]
        FSM["ImePolicyLogic\n• 3 态全序格 ImeLevel (DIRECT/BRIDGE/SHOW)\n• 5 维正交求值 evaluate()\n• 纯语义动作 ImeAction\n• 焦点与生命周期谓词"]
    end

    subgraph Host["Android 宿主控制与适配层"]
        CTRL["WaylandImeController\n协调状态机、去抖、焦点交接与事件追踪"]
        IC["WaylandInputConnection\nPreedit / Surrounding / 虚拟修饰键快捷路由"]
        ADAPT["ImePlatformAdapter\nAPI 29–35 单通道显隐 / CursorAnchor / 子类型"]
        UI["FloatingImeButton & ImeActionMenu\n3 态悬浮按钮 + 零失焦窗口内动作菜单"]
    end

    subgraph Android["Android Framework & IME"]
        IMMS["ViewRootImpl / ImeFocusController\nInputMethodManagerService / WindowInsetsController"]
        IMS["宿主输入法\n(Fcitx5 / Gboard / Xime / 搜狗等)"]
    end

    WL --> SEAT
    X11 --> CTRL
    SEAT --> CTRL
    CTRL <--> FSM
    CTRL <--> IC
    CTRL --> ADAPT
    UI -->|纯语义 ImeAction| CTRL
    ADAPT <--> IMMS
    IC <--> IMMS
    IMMS <--> IMS
```

---

## 2. AOSP 物理约束与 3 态全序格（`ImeLevel`）

通过核对 AOSP API 35 源码（`ViewRootImpl.java`、`ImeFocusController.java`、`InputMethodManager.java`、`InputMethodService.java`、`InsetsController.java`），可以推导出两条无法绕过的物理不变量：

1. **不变量 1（L1 → L2 单向依赖）**
   当 L1 通道处于 `UNBOUND`（`View.onCheckIsTextEditor() == false` 且 `onCreateInputConnection() == null`）时，Android 侧不存在合法的 L2 `PASSIVE` 或 `SHOW` 状态。
2. **不变量 2（L1 绑定态的物理键盘唤醒特性）**
   只要 L1 仍处于 `BOUND_*`（`mInputStarted == true`），调用 `hideSoftInputFromWindow()` 或 `WindowInsetsController.hide(ime())` 仅关闭当前可见的 IME 视图（`InputMethodService.finishViews(false)`），**并不会解绑 `InputConnection`**。一旦用户敲击物理键盘，按键进入 `ImeInputStage` 交给输入法后，输入法内部调用 `setCandidatesViewShown(true)` 会重新唤醒候选条或窗体。
   因此，`(BOUND, HIDE)` 在物理键盘下并不是稳定态；唯一能保证敲物理键**绝不唤醒任何 Android IME** 的状态是 **`L1 = UNBOUND` + `restartInput()`**。

由此，Android 侧全部物理可达且稳定的状态构成一个 **3 元素全序格（`ImeLevel`）**：

| 层级 (`ImeLevel`) | Rank | L1 通道 (`BindingState`) | L2 窗体意图 (`SoftUiIntent`) | 实际语义 |
| :---: | :---: | :--- | :--- | :--- |
| **`0 · DIRECT`** | `0` | `UNBOUND` | `HIDE` | **直通 Linux**：彻底断开 `InputConnection`，物理键直达 Linux，敲字绝不唤醒 Android IME |
| **`1 · BRIDGE`** | `1` | `BOUND_*` | `PASSIVE` | **桥接待命**：绑定 `InputConnection` 但不主动弹软键盘，实体键盘打字时由输入法按需显示候选条 |
| **`2 · SHOW`** | `2` | `BOUND_*` | `SHOW` | **桥接 + 弹窗**：绑定 `InputConnection` 并主动请求显示软键盘 / IME 面板 |

- **无外接物理键盘（触屏模式）**：自动基线 `computeAutoLevel()` 自然坍缩到 `{0 · DIRECT, 2 · SHOW}`。
- **接入物理键盘**：全部 3 个层级 `{0 · DIRECT, 1 · BRIDGE, 2 · SHOW}` 均独立可达。

---

## 3. 五维正交状态空间

### D1 · Android API 29–35 能力矩阵与平台适配层（`ImePlatformAdapter`）

| 能力 | API 29 (Android 10) | API 30 (Android 11) | API 31–32 (Android 12/12L) | API 33–35 (Android 13–15) |
| :--- | :---: | :---: | :---: | :---: |
| 物理键盘枚举（`InputManager` + `InputDevice.isExternal()`） | ✅（零权限） | ✅ | ✅ | ✅ |
| 精确 IME 可见性 `WindowInsets.isVisible(Type.ime())` | ❌（高度差兜底） | ✅ | ✅ | ✅ |
| `WindowInsetsController.show/hide(Type.ime())` 单通道 | ❌（`IMM` 兜底） | ✅ | ✅ | ✅ |
| `InputConnection.getSurroundingText()` | ❌ | ❌ | ✅ | ✅ |
| `CursorAnchorInfo` + `EditorBoundsInfo` | 仅插入点 | 仅插入点 | 仅插入点 | ✅ 含编辑器与手写边界 |
| `imm.getCurrentInputMethodInfo()` | ❌（`Settings.Secure` 兜底） | ❌ | ❌ | ✅（API 34+） |

**工程权衡**：[ImePlatformAdapter.java](../../app/java/today/honkai/oronix/input/ImePlatformAdapter.java) 在 API 30+ 严格只走 `WindowInsetsController` 单通道显隐，禁止与 `IMM.showSoftInput / hideSoftInputFromWindow` 混用，彻底避免系统 Insets 动画与 IMM 状态失步；仅在 API 29（或 Debug 模拟低版本 API 时）回退至 `IMM`。

---

### D2 · Guest 窗口协议态（`GuestTarget`）

`ImePolicyLogic.classifyGuestTarget(...)` 将当前焦点 Linux 窗口无歧义地归类为 7 种互斥协议态：

| `GuestTarget` | 判定条件 | 绑定时的 L1 通道 |
| :--- | :--- | :--- |
| `NONE` | 无活跃窗口（`winId <= 0`） | `UNBOUND` |
| `WL_TEXT_ACTIVE` | `zwp_text_input_v3` 已启用且非误报 | `BOUND_WAYLAND` |
| `WL_TEXT_SUPPRESSED` | `zwp_text_input_v3` 已启用，但命中 Qt `QAbstractItemView` 假激活启发式（无 surrounding、默认 hint/purpose、宽矩形 `w >= 24 && w >= h`） | `BOUND_WAYLAND` |
| `X11_EXT_XIM` | X11 窗口且外置 `oronix-xim` 上报聚焦（Phase 4 预留） | `BOUND_X11_XIM` |
| `WL_TEXT_IDLE` | Wayland 客户端绑定了 `zwp_text_input_v3`，当前未激活 | `BOUND_RAW_ASCII` |
| `X11_XTEST` | Xwayland 窗口且 `X11ImeBridge` socket 就绪 | `BOUND_X11_XTEST` |
| `WL_NO_PROTOCOL` | Wayland 窗口且客户端未绑定 `zwp_text_input_v3`（如终端/游戏/SDL） | `BOUND_RAW_ASCII` |

---

### D3 · 正交生效配置（`EffectiveImeConfig`）

配置解析遵循统一覆盖优先级链：**Per-App `AppOverride` > 祖先/同 `appId` 窗口继承 > 外接屏覆写 > Global 默认**（由 [WindowDisplayOverrides.java](../../app/java/today/honkai/oronix/display/WindowDisplayOverrides.java) 统一解析）。

6 个配置维度完全正交，互不耦合：

| 字段 | 可选值（默认值） | 职责 |
| :--- | :--- | :--- |
| `layoutMode` | `resize`（默认） / `overlay` | 软键盘弹出时是否压缩 Wayland 视口 |
| `autoShow` | `focus`（默认） / `tap` / `manual` | 触屏自动弹出阈值：足以弹出软键盘的最弱“用户想打字”证据（见 §3.1） |
| `hwKbdMode` | `android_ime`（默认） / `direct` | 接入实体键盘时的默认 L1 基线（`BRIDGE` vs `DIRECT`） |
| `hwKbdAutoShow` | `false`（默认） / `true` | 实体键盘 + `android_ime` 下，聚焦输入框/敲字时是否主动请求 IME 窗体（面向 Xime 等不主动弹候选条的输入法） |
| `floatingBtnMode` | `auto`（默认） / `always` / `never` | 悬浮输入法按钮显隐策略，与 `direct`/`android_ime` 完全正交 |
| `dismissPolicy` | `latch`（默认） / `auto_reset` | 手动 L1 锁定（对称作用于 `PIN_DIRECT` 与 `PIN_BRIDGE`）的归位时机 |

> **向后兼容**：旧版 3 选 1 配置键 `wayland_local_hw_kbd_ime_window`（`off` / `manual` / `auto`）通过 `migrateLegacyHwKbdAutoShow` 与 `migrateLegacyFloatingBtnMode` 无损迁移到正交字段 `hwKbdAutoShow` + `floatingBtnMode`（旧 `manual` 与 `auto` 在实体键盘下都保留屏幕按钮，因此都映射为 `floatingBtnMode = always`）。旧的布尔型自动弹出偏好与单应用 `on`/`off` 覆盖通过 `migrateLegacyAutoShow` / `normalizeAutoShowOverride` 迁移为 `on → focus`、`off → tap`。

---

### D4 · 4 态 `UserOverride` 与生命周期

`UserOverride` 与 3 态格严格一一对应：

| `UserOverride` | 锁定层级 | 归位为 `AUTO` 的触发条件 |
| :--- | :---: | :--- |
| **`AUTO`** | 跟随 `autoLevel` | 默认态 |
| **`PIN_DIRECT`** | `0 · DIRECT` | `dismissPolicy == auto_reset` 时切窗或新输入框启用；或拔出实体键盘；或 `RESET_AUTO` |
| **`PIN_BRIDGE`** | `1 · BRIDGE` | 实体键盘下同 `PIN_DIRECT`（受 `dismissPolicy` 对称控制）；触屏下切窗/新输入框/点击输入框归位；**软键盘/候选条隐藏（insets hidden）绝不误杀 `PIN_BRIDGE`** |
| **`PIN_SHOW`** | `2 · SHOW` | 软键盘隐藏（insets hidden）、切窗、`onPause()`、新接入实体键盘或 `RESET_AUTO` |

---

### D5 · 触发器无关的纯语义动作（`ImeAction`）与状态转移

状态机完全不关心触发来源（快捷键、悬浮按钮单击/长按、动作菜单、任务栏按钮均统一派发纯语义 `ImeAction`）：

```mermaid
stateDiagram-v2
    [*] --> AUTO

    state "AUTO\n(跟随 autoLevel: 0/1/2)" as AUTO
    state "PIN_DIRECT\n(强制 0 · DIRECT)" as PIN_DIRECT
    state "PIN_BRIDGE\n(强制 1 · BRIDGE)" as PIN_BRIDGE
    state "PIN_SHOW\n(强制 2 · SHOW)" as PIN_SHOW

    AUTO --> PIN_DIRECT : TOGGLE_BRIDGE\n(当 autoLevel > 0)
    AUTO --> PIN_BRIDGE : TOGGLE_BRIDGE\n(当 autoLevel == 0 且 hwKbd 且 !hwKbdAutoShow)
    AUTO --> PIN_SHOW : TOGGLE_BRIDGE\n(当 autoLevel == 0 且触屏或 hwKbdAutoShow)
    AUTO --> PIN_SHOW : TOGGLE_SOFT_UI\n(当软键盘未显且 autoLevel < 2)
    AUTO --> PIN_BRIDGE : TOGGLE_SOFT_UI\n(当软键盘已显且 autoLevel == 2)

    PIN_DIRECT --> AUTO : TOGGLE_BRIDGE / RESET_AUTO\n或拔出实体键盘\n或 auto_reset + 切窗/新输入框
    PIN_DIRECT --> PIN_SHOW : TOGGLE_SOFT_UI\n(软键盘未显)

    PIN_BRIDGE --> AUTO : TOGGLE_BRIDGE (autoLevel==0) / RESET_AUTO\n或拔出实体键盘\n或 auto_reset + 切窗/新输入框\n或 TOGGLE_SOFT_UI (autoLevel==2 且未显)
    PIN_BRIDGE --> PIN_DIRECT : TOGGLE_BRIDGE\n(当 autoLevel > 0)
    PIN_BRIDGE --> PIN_SHOW : TOGGLE_SOFT_UI\n(当 autoLevel < 2 且未显)

    PIN_SHOW --> AUTO : 软键盘收起 (insets hidden；触屏用户收起被锁存时除外)\n或 TOGGLE_SOFT_UI (autoLevel < 2)\n或 切窗 / onPause / 接入实体键盘
    PIN_SHOW --> PIN_BRIDGE : TOGGLE_SOFT_UI\n(当 autoLevel == 2 且已显)
    PIN_SHOW --> PIN_DIRECT : TOGGLE_BRIDGE\n(当 autoLevel > 0)

    AUTO --> PIN_BRIDGE : 用户收起\n(触屏且 autoLevel == 2)
    PIN_SHOW --> PIN_BRIDGE : 用户收起\n(触屏且 autoLevel == 2)
    AUTO --> PIN_SHOW : EDIT_TAP\n(达到阈值且 autoLevel < 2)
    PIN_BRIDGE --> AUTO : EDIT_TAP\n(达到阈值且 autoLevel == 2)
    PIN_BRIDGE --> PIN_SHOW : EDIT_TAP\n(达到阈值且 autoLevel < 2)
```

> **非 FSM 动作**：`SHOW_IME_PICKER`（系统输入法切换器）与 `SHOW_ACTION_MENU`（窗口内菜单）不修改 `UserOverride`。

> **用户收起是状态机里的事实**：返回键与输入法自带的收起键不会送达应用，因此“用户收起”只能推断（`isUserSoftUiDismissal`）：软键盘消失时宿主窗口仍持有焦点（失焦本身就会让输入法隐藏），且状态机当时仍期望 `SHOW`（说明不是我们自己发起的隐藏）。触屏下，如果收起后 `autoLevel == SHOW` 仍会生效，则锁存为 `PIN_BRIDGE`（`nextOverrideOnSoftUiHidden`）：输入框保持绑定、键盘保持收起，直到出现至少同等强度的证据——输入框重新获得焦点、编辑点击、宿主触发器或切换窗口。Android 窗口焦点的来回（下拉通知栏、对话框）不属于这类证据。接入实体键盘时，“软键盘”只是输入法会自行收起的候选栏，它的消失不代表用户意图，不做锁存。

### 3.1 自动弹出阈值与 `EDIT_TAP` 事件

触屏下宿主无法直接观测“用户想打字”，只能从证据推断。证据恰好分为三类，按强度构成全序：

| 证据 | 含义 | 来源 |
| :--- | :--- | :--- |
| **焦点** | 输入框被激活，但不一定来自用户手势（应用启动自动聚焦、切换窗口、分屏切回） | 客户端首次 `zwp_text_input_v3.enable` |
| **编辑点击** | 用户的手指点在了已激活输入框的内部 | 点击沉降（100 ms）后：客户端在 text-input 上作出了响应（`imeSeq` 前进——重发 `enable` 或上报用户引起的变化），**或**落点在上报的光标附近；无法定位光标的客户端（终端、既无 surrounding text 也无光标矩形）按“是”处理（`isEditTap`） |
| **宿主触发器** | 明确的请求 | 悬浮按钮、快捷键、快捷菜单（`ImeAction`） |

`autoShow` 就是这个全序上的**阈值**——足以弹出软键盘的最弱证据。单个布尔值无法表达它：“关”有两种不同含义（`tap` 与 `manual`），这正是旧布尔开关会落入未定义中间行为的原因。

编辑点击是状态机的一等事件，而不是旁路。`shouldShowOnEditTap` 判定它在当前阈值下是否有效（触屏：`autoShow != manual`；实体键盘：`android_ime` + `hwKbdAutoShow`），且永不覆盖显式的 `PIN_DIRECT`。`nextOverrideOnEditTap` 随后用能到达 `SHOW` 的最弱覆写完成转移：`autoLevel` 本身已是 `SHOW` 时只撤销收起锁存（`→ AUTO`），否则为当前输入框会话置 `PIN_SHOW`（按既有的 `PIN_SHOW` 规则释放：软键盘收起、输入框停用、切换窗口、切后台）。

被**模态弹窗**吃掉的点击永远不算编辑点击：落点在弹窗上，或按下时 / 点击沉降后存在持有 `xdg_popup.grab` 的弹窗（菜单）——这样的点击是在关闭或操作菜单，并没有到达输入框。只有抢占输入的弹窗才算数（`WaylandServer.hasGrabbedPopups` → `WaylandImeHost.hasModalPopup`）。不抢占输入的弹窗不影响窗口本身的交互，不能否决点击：GTK4 的文本选择手柄（光标下的水滴）就是一个不抢占输入的弹窗，只要光标可见就一直开着，若把“有弹窗开着”一概视为模态，`GtkTextView`（GNOME Text Editor）里的每一次点击都会被丢弃。

| 情形（触屏、输入框已激活） | `focus` | `tap` | `manual` |
| :--- | :---: | :---: | :---: |
| 输入框未经触摸获得焦点（启动自动聚焦、切换窗口） | 弹出 | — | — |
| 第一次点进输入框 | 弹出 | 弹出 | — |
| 收起软键盘后，再点输入框文字区域 | 弹出 | 弹出 | — |
| 收起软键盘后，点同一窗口的非文字区域 | — | — | — |
| 已锁存 `PIN_DIRECT` 后点输入框 | — | — | — |
| 悬浮按钮 / 快捷键 / 快捷菜单 | 有效 | 有效 | 有效 |

---

## 4. 纯函数求值真值表（`computeAutoLevel`）

| `GuestTarget` | 触屏 (`hw=false`, `autoShow=focus`) | 触屏 (`hw=false`, `autoShow=tap` / `manual`) | 实体键盘 (`direct`) | 实体键盘 (`android_ime`, `autoShow=false`) | 实体键盘 (`android_ime`, `autoShow=true`) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `NONE` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |
| `WL_TEXT_ACTIVE` | `SHOW` | `DIRECT` | `DIRECT` | `BRIDGE` | `SHOW` |
| `X11_EXT_XIM` | `SHOW` | `DIRECT` | `DIRECT` | `BRIDGE` | `SHOW` |
| `WL_TEXT_SUPPRESSED` | `DIRECT` | `DIRECT` | `DIRECT` | `BRIDGE` | `BRIDGE` |
| `X11_XTEST` | `DIRECT` | `DIRECT` | `DIRECT` | `BRIDGE` | `BRIDGE` |
| `WL_TEXT_IDLE` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |
| `WL_NO_PROTOCOL` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |

**悬浮按钮 4 态（`FloatingBtnState`）**：
- `floatingBtnMode == never` 或 `GuestTarget == NONE` → `HIDDEN`
- `floatingBtnMode == always` → 始终可见（哪怕在 `direct` 模式下，点击即可一键进入 `BRIDGE` 或 `SHOW`）
- `floatingBtnMode == auto` → 实体键盘下隐藏；触屏下仅在需要人工入口时显示（`autoShow == manual`、`WL_NO_PROTOCOL`、`X11_XTEST`、`PIN_DIRECT` 或 `WL_TEXT_IDLE + PIN_SHOW`）
- 可见时视觉三态与当前真实状态对齐：`!binding.isBound() → DIRECT`；`imeWindowVisible || (effLevel==SHOW && PIN_SHOW) → SHOW`；其余 → `BRIDGE`。

---

## 5. 跨平台焦点、生命周期与关键工程权衡

这一章记录所有来自真机实测与 AOSP 源码验证的核心边界问题与取舍。

### 5.1 输入法附属弹窗闪退与键盘回弹（Fcitx5 / Gboard 语言切换框）

**根因**：长按 Fcitx5 / Gboard 的语言键会弹出输入法自身持有的附属弹窗（`Window{... org.fcitx.fcitx5.android}`）。此时 Android 将窗口焦点短暂移交给该弹窗，`WaylandActivity.onWindowFocusChanged(false)` 触发（但 Activity 仍处于 `resumed == true`）。
如果宿主此时无条件调用 `WaylandServer.setFocus(winId, false)` 或在 `!hasWindowFocus()` 时调用 `hideSoftIme()` / `restartInput()`，就会触发 `InputMethodService.hideWindow()` 把输入法弹窗瞬间杀掉，焦点弹回后又重新拉起软键盘。

**AOSP 源码依据（`InputMethodManager.java`）**：
- **输入法附属弹窗 / 切换输入法（`MSG_UNBIND`）**：`mCurRootViewWindowFocused` 变为 `false`，但 **`mActive` 与 `mServedView` 保持有效**，`imm.isActive(targetView)` 始终为 **`true`**。
- **分屏/小窗真正点到其他应用（`MSG_SET_ACTIVE(false)`）**：IMMS 触发 `clearCurRootViewIfNeeded()` → `finishInputLocked()` → 清空 `mServedView` 并调用 `InputConnection.closeConnection()`，此时 **`imm.isActive(targetView)` 立即变为 `false`**。

**两层防线（[ImePolicyLogic.java](../../app/java/today/honkai/oronix/input/ImePolicyLogic.java) + [WaylandImeController.java](../../app/java/today/honkai/oronix/input/WaylandImeController.java)）**：
1. **`canMutatePlatformIme(hasWindowFocus)`**：窗口无焦点时**严禁**调用 `showSoftIme()` / `hideSoftIme()` / `restartInput()`；状态变更记入 `pendingPlatformSync` / `pendingPlatformHide`，待焦点返回时再对齐。
2. **`shouldPreserveGuestFocusOnWindowFocusLost(resumed, imeBound, imeInsetsVisible, immActive)`**：在 `resumed == true` 且活跃 IME 会话存在时，暂不发送 `WaylandServer.setFocus(winId, false)`（Linux 输入框与弹窗保持焦点）；若随后 `onConnectionClosed()` 或 `onImeInsetsChanged(false)` 发现 `shouldReleaseDeferredGuestFocus()` 为真（即 `!hasWindowFocus() && !immActive`，确认焦点已真正切往其他应用而非切换输入法），立即通过 `WaylandImeHost.onImeSessionLostWhileUnfocused()` 补发 `setFocus(winId, false)`。

```mermaid
sequenceDiagram
    participant User as 用户
    participant IME as Fcitx5 / Gboard
    participant Act as WaylandActivity
    participant Ctrl as WaylandImeController
    participant WL as Linux App

    User->>IME: 长按语言键
    IME->>Act: 弹出附属弹窗 → onWindowFocusChanged(false) (resumed=true)
    Act->>Ctrl: shouldPreserveGuestFocusOnWindowFocusLost(true)?
    Ctrl-->>Act: true (imm.isActive==true, 记录 keepFoc)
    Note over Act,WL: 不发 setFocus(false)，不调用 hideSoftIme()
    User->>IME: 在弹窗中选择语言 / 切换输入法
    Note over IME,Ctrl: 若切换 IME：MSG_UNBIND 期间 imm.isActive 仍为 true → 焦点继续保活
    IME->>Act: 关闭弹窗 → onWindowFocusChanged(true)
    Act->>Ctrl: onWindowFocusGainedSync / Post (零隐藏、零回弹)
```

---

### 5.2 分屏 / 小窗切换的“键盘抽搐”与零定时器原子交接

**平台模型差异**：
- **Android 原生**：窗口失焦时，`EditText` 保留 View Focus；切回窗口时 `ViewRootImpl.handleWindowFocusChanged()` **同步**按顺序执行：
  1. `Activity.onWindowFocusChanged(true)`
  2. `ImeFocusController.onPostWindowFocus()` → 同步调用 `onCheckIsTextEditor()` + `onCreateInputConnection()`，合并为一条原子 IPC `startInputOrWindowGainedFocus(WINDOW_FOCUS_GAIN, EditorInfo, IC)`。
  因为 IMMS 原子拿到有效 `EditorInfo`，软键盘 0 帧下坠，两侧 `Resize` 窗口零跳动。
- **Wayland 异步间隙**：分屏切走后 `send_ti_leave()` 触发 `commitImeDisable()` 清空了 `wlEnabled`；切回瞬间 `send_ti_enter()` → 客户端 UI/渲染线程回复 `zwp_text_input_v3.enable` 需要 15–60 ms 异步往返。若此时 `onCheckIsTextEditor()` 返回 `false`，IMMS 会立即发出 `HIDE_SAME_WINDOW_FOCUSED_WITHOUT_EDITOR`，导致软键盘下落、15 ms 后又顶起，造成两侧 `Resize` 窗口剧烈抽搐。

**解法（纯状态驱动，零定时器）**：
1. 在 `!hasWindowFocus()` 下触发 `commitImeDisable()` 时，记录 `hadWaylandEditorBeforeFocusLoss = true` 及上次 `imeHint` / `imePurpose`（`onPause()` 切后台或聚焦态主动点离输入框时清空）。
2. 在 `WaylandActivity.onWindowFocusChanged(true)` 的**第一行**（严格早于 `applyDisplaySettings()` 与 `ImeFocusController.onPostWindowFocus()`！）同步调用 `ime.onWindowFocusGainedSync(resumed)`：
   - 若存在未到期的 `wlDisablePending`，直接取消；
   - 若 `shouldProvisionalRebindOnFocusGain(...)` 为真，同步恢复 `BOUND_WAYLAND` 并设 `provisionalWlBind = true`。
3. 0.1 ms 后 `onPostWindowFocus()` 同步读到 `isTextEditor() == true` 并原子移交 `EditorInfo` / `InputConnection`；几十毫秒后 Linux 客户端的 `zwp_text_input_v3.enable` 到达时直接确认并跳过多余 `restartInput()`。
4. **撤销猜错的预恢复**：若 Linux 应用在失焦期间自己关掉了那个输入框，它既不会发 `enable`（无可启用），也不会发 `disable`（早已停用），于是没有任何事件能纠正预恢复的绑定。因此在该绑定**真正被使用**的时刻——输入法第一次通过连接写入、以及一次点击沉降之后——用合成器的真实状态（`WaylandServer.hasActiveTextInput`，规则 `shouldRevokeProvisionalBind`）校验，客户端没有已启用的 text-input 时走正常的停用路径。全程事件驱动，没有新增确认去抖。

```mermaid
sequenceDiagram
    participant Right as 右侧分屏应用
    participant VRI as ViewRootImpl (左侧 Oronix)
    participant Act as WaylandActivity
    participant Ctrl as WaylandImeController
    participant IMMS as Android IMMS
    participant WL as Linux App

    Note over Ctrl: 先前失焦时 commitImeDisable 记录 memEd=true
    Right->>VRI: 用户点回左侧 Oronix 窗口
    VRI->>Act: 1. onWindowFocusChanged(true)
    Act->>Ctrl: onWindowFocusGainedSync(resumed=true) [第一行!]
    Ctrl-->>Ctrl: 同步恢复 BOUND_WAYLAND (prov=true)
    Act->>WL: WaylandServer.setFocus(winId, true) → send_ti_enter()
    VRI->>Act: 2. onPostWindowFocus() → onCheckIsTextEditor() == true
    VRI->>IMMS: startInputOrWindowGainedFocus(EditorInfo, IC) [原子交接]
    Note over IMMS: 软键盘 0 帧下坠，Resize 窗口零跳动
    WL-->>Ctrl: ~25ms 后异步回传 zwp_text_input_v3.enable
    Ctrl-->>Ctrl: prov=false (确认成功，不触发多余 restartInput)
```

**明确放弃的方案与工程权衡**：
- **放弃定时防抖**：会把时间耦合进状态机，引入竞态且难以单测。
- **放弃 `xdg_wm_base.ping/pong` 兜底**：实测发现 GTK/Chromium/Electron 在 Wayland 事件线程立即回 `pong`（~30 ms），但 UI/渲染线程在 ~58 ms 才发出 `zwp_text_input_v3.enable`，`pong` 反而早于 `enable` 导致误杀隐藏。
- **可接受的轻微权衡**：若某 Linux 应用在分屏失焦期间*自己在后台关闭了输入框*（极少见），切回时软键盘会短暂保留，点非输入区或按返回键即收起——与 Android 原生 `EditText` 行为一致。

---

### 5.3 光标位置同步、点击清 Preedit 与客户端差异

1. **`CursorAnchorInfo` 坐标变换**：
   Wayland `set_cursor_rectangle`（窗口逻辑坐标）→ `libwlbridge.so` 转为物理像素 → `WaylandImeController.emitCursorAnchorInfo()` 通过宿主 `getImeCursorTransform()` 映射到 View 坐标，叠加 `target.getLocationOnScreen()` 矩阵与 API 33+ `EditorBoundsInfo` 上报给宿主 IME，使 Fcitx5 / Gboard / Xime 悬浮候选框精准跟随输入框光标。
2. **点击其他行/偏移量不残留 Preedit 与候选词**：
   在 [WaylandPointerController.java](../../app/java/today/honkai/oronix/input/WaylandPointerController.java) 将主按键/触控/触控笔按下转发给 Linux **之前**，先调用 `WaylandImeController.onUserPointerPress()`：
   - 若存在下划线组字（`activeIc.hasComposing()`），先在**旧光标位置**调用 `finishComposingText()` 提交并清空；
   - 若处于组字态或 `imeInputActive == true`（覆盖 Xime / Fcitx5 等内部缓冲不发 `setComposingText` 的输入法），调用 `restartInputNow()` 重置输入法候选态；空闲点击时零开销不闪烁。
3. **已知客户端差异（Firefox 地址栏）**：
   Zed / Chromium / GTK4 等会随选区变化及时更新 `set_cursor_rectangle`；Firefox（`IMContextWrapper.cpp` + GTK 3.24 `imwayland.c`）在中文上屏与点击移动偏移时仅更新 `surrounding_text` 而不重发 `set_cursor_rectangle`，且英文直输时在插入字符前上报旧坐标（导致光标框落后 1 字符）。此为上游 Firefox GTK3 Wayland 实现限制，Oronix 已确保在 `surrounding_text` 选区变化时同步调用 `imm.updateSelection()`。

---

### 5.4 实体键盘 `hwKbdAutoShow`（Xime 兼容唤醒）与 `ImeActionMenu` 零失焦设计

- **Xime 兼容唤醒**：Gboard 在实体键盘下自带正常的候选条管理，无需开启 `hwKbdAutoShow`；该选项专为 Xime 等在 `L1=BOUND, L2=PASSIVE` 下不会自动弹出候选条的输入法准备。在 [WaylandKeyboardController.java](../../app/java/today/honkai/oronix/input/WaylandKeyboardController.java) 放行可打印物理键给 IME 时，通过 `ImePolicyLogic.shouldAutoShowOnHwTyping()` 主动唤醒 IME 窗口，彻底解决 `PIN_BRIDGE` / X11 `BRIDGE` 下盲打无候选条的问题。
- **`UNBOUND` 时实体按键绕过 Android 输入法**：只有 L1 处于绑定状态时，输入法才是按键路径的一部分。解除绑定后，视图上仍挂着一个编辑框为空的输入法会话，Fcitx5 等输入法在这种会话里依然会吃掉实体按键（自行重新弹出窗口，并向一个不存在的连接组字）。因此 `ImePolicyLogic.shouldInterceptKeyPreIme(imeBound, …)` 在 L1 为 `UNBOUND` 时于 `onKeyPreIme()` 截走全部实体按键，`DIRECT` 不再依赖输入法如何处理它本不该看到的按键。软键盘自身的按键、系统键与手柄按键不受影响。
- **为什么 `ImeActionMenu` 不用 `PopupMenu` / `PopupWindow`**：`PopupWindow` 会抢走宿主 Activity 的 `hasWindowFocus()`，导致 `WaylandServer.setFocus(winId, false)` 触发 Linux 失焦以及 `showInputMethodPicker()` 客户端校验失败。[ImeActionMenu.java](../../app/java/today/honkai/oronix/input/ImeActionMenu.java) 直接作为子视图挂载在根 `FrameLayout` 内，实现**零焦点丢失**，并自动避让软键盘高度。

### 5.5 Resize 反馈环与悬浮覆盖的光标跟随

`resize` 布局把现实中两件互相独立的事耦合在了一起：**软键盘是否可见** 与 **Guest 窗口的尺寸**。对大多数工具包而言这种耦合无害；但对「窗口一变尺寸就改动文本输入焦点」的客户端，它会闭合成一个环：

```text
编辑器 disable ──► 软键盘 HIDE ──► adjustResize 把窗口撑大
      ▲                                    │
      │                                    ▼
 菜单取得焦点              Chromium/Electron 在 resize 时关闭窗内
      ▲                    （DOM）菜单，并把焦点还给编辑器
      │                                    │
 软键盘 SHOW ◄── 编辑器 enable ◄───────────┘
```

状态机的每一步单独看都是正确的（Guest 确实先 disable 再 enable），因此格内任何规则都无法在不谎报 Guest 状态、不引入防抖的前提下打断这个环。模型层面的解法是去掉这层耦合：在不缩放窗口的布局（`overlay`、`pan`）下 Guest 窗口尺寸不变，`pan` 进一步把光标是否可见改在 *视图层* 解决——与 Chrome `resizes-visual` 的拆分思路一致。

- **光标跟随平移（`ViewportLayoutLogic.computeImeOverlayPan`）**：纯函数，输入为光标矩形（`set_cursor_rectangle` 映射到视图像素）、键盘上方的可见区间与当前平移量；返回让光标（外加 `computeImePanMargin` 给出的舒适余量：可见区间的四分之一，钳制在 24–96 dp）落入可见区间所需的 *最小改动*，并钳制在 `[0, imeInset]`；没有光标信息则保持当前平移，键盘不可见则为 `0`。`WaylandViewportController.syncImeOverlayPan()` 以 Surface 视图的 `translationY` 应用它，Guest 不会收到 configure、不会 resize、也不会发生焦点变化。`pan` 是与 `resize`、`overlay` 并列的第三个 `layoutMode` 取值（`ImePolicyLogic.IME_MODE_PAN`；`isImeOverlay()` 对两种不缩放布局都为真，`isImePan()` 才启用平移），因此沿用同一条「全局 → 单应用覆盖」解析链并随配置备份迁移；`overlay` 保持原有的不平移行为。
- **客户端不上报光标时的锚点**：VS Code 等 Electron 应用完全不发送可用的 `set_cursor_rectangle`（仅在 `enable` 之前发过一个 `0x0` 空矩形，此后不再发送）。因此 `WaylandImeController.getImeCursorRectInTarget()` 会退回到用户最后一次点按 Guest 内容的位置（以点按点为中心、24 dp 高的区间）：那是用户正在看的地方，对文本框而言也是光标落下的位置。真实光标矩形始终优先。已知限制：这类客户端里画面只跟随点按——由打字移动的光标（如连续回车）位置未知，无法跟随。
- **弹跳检测（`ImePolicyLogic.isResizeLayoutBounce`）**：在 `resize` 布局、触摸场景下，若 Guest disable 收起了一个可见的软键盘，而新的 Guest enable 在其后 `RESIZE_BOUNCE_WINDOW_MS`（400 ms）内到达，且 **期间用户没有任何触摸**，就归因于上述反馈环。这只是一次 *观测*，不是状态机输入：它不会改变 `ImeLevel`、`UserOverride` 或软键盘意图。
- **提示（`ImeLayoutHint`、`ImePolicyLogic.shouldShowLayoutHint`）**：同一应用（`instanceId/appKey`）累计 `LAYOUT_HINT_MIN_BOUNCES`（2）次弹跳后，在根 `FrameLayout` 内挂载一张半透明卡片（与 `ImeActionMenu` 一样零失焦），显示应用图标与名称及两个操作：**为此应用启用** 写入该应用的 `imeMode = pan` 覆盖项，**本次不再提醒** 置位一个进程生命周期内的标志。卡片 10 秒后自动消失，每个应用每个进程最多提示一次。默认布局仍为 `resize`。

---

## 6. 模块化 Debug 可视化与 R8 零体积裁剪

位于 **设置 → 服务、权限与关于 → 调试与浮窗 → 输入法 (IME)**，所有模块均为 `BuildFlags.DEBUG` 门控；Release 构建保留入口（点击弹出 Debug-only Toast），并经 R8 验证在 `classes.dex` 中 **0 残留**（`ImeDebugOverlayView`、`ImeDebugSnapshot` 等调试类完全剔除）：

| 独立开关 | 位掩码 (`ImePolicyLogic`) | 展示内容 |
| :--- | :--- | :--- |
| **输入法状态机 (FSM)** | `DEBUG_IME_MOD_FSM` | `Target`、`HW`、`LVL(auto/ovr)`、`L1/L2(ins)`、`API`、`seq`、`ct=hint/purpose` 及过渡标志 `[disPend dirty pSync pHide keepFoc memEd prov]` |
| **Android IME 与焦点会话** | `DEBUG_IME_MOD_ANDROID` | 当前输入法与语言子类型、实时 `imeH` (px)、`EditorInfo` 摘要、`WF/VF/IC/IMM/ACC/FS/ACT` |
| **输入缓冲与光标** | `DEBUG_IME_MOD_BUFFER` | `CUR:(x,y w×h) VIS/OFF`、`MON`、`PRE` 长度与截断预览 + `(S)`、`SURR`、`vMod`、`sup`、`defRst`、`batch`/`bRst` |
| **IME 最近事件流** | `DEBUG_IME_MOD_EVENTS` | 最近 3 条关键动作/状态流转（如 `focusGainSync(prov) -> wlEn(ok) -> showSoftIme`） |
| **输入法状态机日志（logcat）** | `KEY_DEBUG_IME_LOGCAT` | 需手动开启、默认关闭：把每个状态机事件与 `reconcile` 决策写入 logcat 标签 `OronixIme`，用 `adb logcat -s OronixIme` 查看。只含状态名与标志位，绝不包含输入的文字、键码或输入框内容。在所有宿主下都可用，包括屏幕 HUD 不显示输入法信息的触控板 / 投屏模式；该标签不在 `AppLogStore.LOGCAT_TAGS` 中，不会进入应用内日志或诊断上传 |
| **光标与区域可视化浮层** | `KEY_DEBUG_IME_OVERLAY` | 半透明绘制 Wayland 光标矩形（青）、`CursorAnchorInfo` 插入线与基线（洋红）、点击重弹热区（虚线黄） |
| **模拟低版本 Android IME API** | `KEY_DEBUG_IME_API_SIM` | 在高版本设备上模拟 API 29 / 30 / 32 的 `IMM` / `InsetsController` / `EditorBoundsInfo` 行为 |

---

## 7. Phase 4 预留扩展：`oronix-ime-v1` + 外置 `oronix-xim`

为了保持 Oronix 主 APK 极简体积，不将庞大 XIM 协议栈打包进 APK，而是沿用 `oronix-wm-v1` 外置守护进程范式：
- 宿主 `libwlbridge.so` 暴露轻量 `/run/user/0/oronix-ime.sock`；
- Linux 侧独立 Nix 包 `oronix-xim`（基于 `xcb-imdkit`）上报 `FOCUS_IN` / `SPOT_RECT` 时，对应 X11 窗口的 `GuestTarget` 自动升级为 `X11_EXT_XIM`，直接复用全部 3 态格状态机、内联 Preedit 与 `CursorAnchorInfo`；未安装时无感回退至内置 `X11ImeBridge`（`X11_XTEST`）。

---

## 8. 代码与测试索引

| 文件 | 职责 |
| :--- | :--- |
| [ImePolicyLogic.java](../../app/java/today/honkai/oronix/input/ImePolicyLogic.java) | 纯 JVM 3 态格状态机、5 维正交求值、焦点/唤醒谓词、光标几何换算与模块化调试快照 |
| [WaylandImeController.java](../../app/java/today/honkai/oronix/input/WaylandImeController.java) | 状态机驱动、去抖、失焦保活、分屏同步预恢复、光标锚点上报与事件追踪 |
| [WaylandInputConnection.java](../../app/java/today/honkai/oronix/input/WaylandInputConnection.java) | `InputConnection` 实现、UTF-8/UTF-16 Surrounding 换算、Preedit 与虚拟修饰键快捷路由 |
| [ImePlatformAdapter.java](../../app/java/today/honkai/oronix/input/ImePlatformAdapter.java) | API 29–35 单通道显隐、`imeH` 读取、输入法/子类型解析与 Debug 低版本 API 模拟 |
| [FloatingImeButton.java](../../app/java/today/honkai/oronix/input/FloatingImeButton.java) | 3 态视觉悬浮按钮、自定义单击/长按手势与拖动防误触 |
| [ImeActionMenu.java](../../app/java/today/honkai/oronix/input/ImeActionMenu.java) | 零焦点丢失的窗口内快捷动作菜单 |
| [ImeDebugOverlayView.java](../../app/java/today/honkai/oronix/display/ImeDebugOverlayView.java) | Debug-only 光标矩形、插入线与点击重弹热区可视化浮层 |
| [ImePolicyLogicTest.java](../../app/test/today/honkai/oronix/input/ImePolicyLogicTest.java) | 2855 项纯 JVM 断言，穷举验证 3 态格不变量、动作转移、焦点谓词与调试快照格式 |
