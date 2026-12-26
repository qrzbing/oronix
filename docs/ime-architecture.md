[← README](../README.md) | English | [简体中文](zh-CN/ime-architecture.md) | [Keyboard & IME Guide](./keyboard-and-ime.md) | [System Architecture](./architecture.md)

# Oronix IME Bridge Architecture & State-Machine Specification

> This document formally specifies Oronix's (`minSdk=29`, `targetSdk=35`) Android ↔ Linux IME bridge: the 3-level ordered lattice derived from AOSP API 29–35 invariants, the 5-dimensional orthogonal state space, cross-platform focus-handoff mechanisms, key engineering trade-offs, and the modular R8-stripped debug telemetry system. Every invariant, transition, and predicate directly mirrors the codebase and `ImePolicyLogicTest`.

---

## 1. Design Goals & Architectural Layering

Bridging Android host IMEs to rootless Linux (Wayland + rootless X11) applications requires reconciling two fundamentally different input models:
- **Android**: Splits focus into system-global **Window Focus** and per-window persistent **View Focus**, and splits IME control into **L1 Session Binding (`InputConnection`)** and **L2 Soft Keyboard UI (`InputMethodService` / `WindowInsets.Type.ime()`)**.
- **Linux**: Wayland `zwp_text_input_v3` is an asynchronous cross-process protocol where losing window focus sends `leave` and clears `enabled`, requiring an asynchronous round-trip to the client's UI/renderer thread for `enable` on re-focus; rootless X11 defaults to final-commit delivery via `X11ImeBridge` without bundling an XIM server.

To eliminate ad-hoc flags and conflicting workarounds, Oronix partitions the IME stack into **4 clean layers**, with all policy logic isolated in a **zero-`android.*` pure-JVM state machine** ([ImePolicyLogic.java](../app/java/today/honkai/oronix/input/ImePolicyLogic.java)):

```mermaid
flowchart TD
    subgraph Linux["Linux Guest (Wayland / Xwayland)"]
        WL["zwp_text_input_v3\n(enable/disable/surrounding/cursor_rect)"]
        X11["Xwayland Windows\n(X11ImeBridge / future oronix-xim)"]
    end

    subgraph Native["Native Compositor (libwlbridge.so)"]
        SEAT["wl_seat.c / wl_dispatch_input.c\nCB_IME_STATE · CB_IME_SURR · CB_IME_CURSOR"]
    end

    subgraph PureJVM["Pure-JVM Policy Layer (zero android.* imports)"]
        FSM["ImePolicyLogic\n• 3-level lattice ImeLevel (DIRECT/BRIDGE/SHOW)\n• 5-D orthogonal evaluate()\n• Trigger-agnostic ImeAction\n• Focus & lifecycle predicates"]
    end

    subgraph Host["Android Host Controller & Adapters"]
        CTRL["WaylandImeController\nDrives FSM, debounce, focus handoff & event trail"]
        IC["WaylandInputConnection\nPreedit / Surrounding / virtual-modifier shortcuts"]
        ADAPT["ImePlatformAdapter\nAPI 29–35 single-channel show/hide, CursorAnchor, subtype"]
        UI["FloatingImeButton & ImeActionMenu\n3-state floating button + zero-focus-loss action menu"]
    end

    subgraph Android["Android Framework & IME"]
        IMMS["ViewRootImpl / ImeFocusController\nInputMethodManagerService / WindowInsetsController"]
        IMS["Host Android IME\n(Fcitx5 / Gboard / Xime / Sogou / etc.)"]
    end

    WL --> SEAT
    X11 --> CTRL
    SEAT --> CTRL
    CTRL <--> FSM
    CTRL <--> IC
    CTRL --> ADAPT
    UI -->|Pure ImeAction| CTRL
    ADAPT <--> IMMS
    IC <--> IMMS
    IMMS <--> IMS
```

---

## 2. AOSP Physical Constraints & the 3-Level Lattice (`ImeLevel`)

Auditing AOSP API 35 (`ViewRootImpl.java`, `ImeFocusController.java`, `InputMethodManager.java`, `InputMethodService.java`, `InsetsController.java`) establishes two hard physical invariants:

1. **Invariant 1 (L1 → L2 Dependency)**
   When L1 is `UNBOUND` (`View.onCheckIsTextEditor() == false` and `onCreateInputConnection() == null`), no valid L2 `PASSIVE` or `SHOW` state exists on Android.
2. **Invariant 2 (Physical-Keyboard Wakeup Under Bound L1)**
   While L1 remains `BOUND_*` (`mInputStarted == true`), `hideSoftInputFromWindow()` / `WindowInsetsController.hide(ime())` only calls `InputMethodService.finishViews(false)` and **does not unbind `InputConnection`**. Physical keystrokes still enter `ImeInputStage`, where the IME can call `setCandidatesViewShown(true)` and re-open its candidate bar/window.
   Therefore, `(BOUND, HIDE)` is not a stable state for hardware keyboards; the **only** state guaranteeing that physical typing never wakes an Android IME is **`L1 = UNBOUND` + `restartInput()`**.

Consequently, all physically reachable and stable Android IME states form a **3-element total-order lattice (`ImeLevel`)**:

| Level (`ImeLevel`) | Rank | L1 Binding (`BindingState`) | L2 Soft UI (`SoftUiIntent`) | Semantics |
| :---: | :---: | :--- | :--- | :--- |
| **`0 · DIRECT`** | `0` | `UNBOUND` | `HIDE` | **Direct to Linux**: unbinds `InputConnection`; physical keys bypass Android IME completely |
| **`1 · BRIDGE`** | `1` | `BOUND_*` | `PASSIVE` | **Bridge Standby**: binds `InputConnection` without forcing the soft keyboard; physical typing wakes candidate bar on demand |
| **`2 · SHOW`** | `2` | `BOUND_*` | `SHOW` | **Bridge + Show UI**: binds `InputConnection` and actively requests the soft keyboard / IME panel |

- **Touch-only (no hardware keyboard)**: `computeAutoLevel()` naturally collapses to `{0 · DIRECT, 2 · SHOW}`.
- **Hardware keyboard attached**: all 3 levels `{0 · DIRECT, 1 · BRIDGE, 2 · SHOW}` are independently reachable.

---

## 3. Five-Dimensional Orthogonal State Space

### D1 · Android API 29–35 Capability Matrix (`ImePlatformAdapter`)

| Capability | API 29 (Android 10) | API 30 (Android 11) | API 31–32 (Android 12/12L) | API 33–35 (Android 13–15) |
| :--- | :---: | :---: | :---: | :---: |
| Physical keyboard enumeration (`InputManager` + `isExternal()`) | ✅ (zero perms) | ✅ | ✅ | ✅ |
| Exact IME visibility `WindowInsets.isVisible(Type.ime())` | ❌ (height fallback) | ✅ | ✅ | ✅ |
| Single-channel `WindowInsetsController.show/hide(Type.ime())` | ❌ (`IMM` fallback) | ✅ | ✅ | ✅ |
| `InputConnection.getSurroundingText()` | ❌ | ❌ | ✅ | ✅ |
| `CursorAnchorInfo` + `EditorBoundsInfo` | Caret only | Caret only | Caret only | ✅ Includes editor/handwriting bounds |
| `imm.getCurrentInputMethodInfo()` | ❌ (`Settings.Secure`) | ❌ | ❌ | ✅ (API 34+) |

**Trade-off**: [ImePlatformAdapter.java](../app/java/today/honkai/oronix/input/ImePlatformAdapter.java) restricts API 30+ strictly to `WindowInsetsController` for visibility (never mixing `IMM.showSoftInput`/`hideSoftInputFromWindow` with `WindowInsetsController`), preventing insets-animation desync; API 29 (and Debug low-API simulation) falls back cleanly to `IMM`.

---

### D2 · Guest Protocol State (`GuestTarget`)

`ImePolicyLogic.classifyGuestTarget(...)` classifies the focused Linux window into 7 mutually exclusive protocol states:

| `GuestTarget` | Condition | Bound L1 Channel |
| :--- | :--- | :--- |
| `NONE` | No active window (`winId <= 0`) | `UNBOUND` |
| `WL_TEXT_ACTIVE` | `zwp_text_input_v3` enabled (genuine text editor) | `BOUND_WAYLAND` |
| `WL_TEXT_SUPPRESSED` | `zwp_text_input_v3` enabled but matched Qt `QAbstractItemView` type-ahead heuristic (no surrounding, default hint/purpose, wide cell `w >= 24 && w >= h`) | `BOUND_WAYLAND` |
| `X11_EXT_XIM` | X11 window with external `oronix-xim` focus (reserved for Phase 4) | `BOUND_X11_XIM` |
| `WL_TEXT_IDLE` | Wayland client bound `zwp_text_input_v3`, currently disabled | `BOUND_RAW_ASCII` |
| `X11_XTEST` | Xwayland window with `X11ImeBridge` socket ready | `BOUND_X11_XTEST` |
| `WL_NO_PROTOCOL` | Wayland window without `zwp_text_input_v3` (terminals, games, SDL) | `BOUND_RAW_ASCII` |

---

### D3 · Orthogonal Effective Configuration (`EffectiveImeConfig`)

Override precedence chain: **Per-App `AppOverride` > Ancestor/Same-`appId` Inheritance > External-Display Override > Global Default** (unified in [WindowDisplayOverrides.java](../app/java/today/honkai/oronix/display/WindowDisplayOverrides.java)).

All 6 dimensions are strictly orthogonal:

| Field | Values (Default) | Responsibility |
| :--- | :--- | :--- |
| `layoutMode` | `resize` (default) / `overlay` | Viewport resize vs overlay when soft keyboard opens |
| `autoShow` | `focus` (default) / `tap` / `manual` | Touch auto-show threshold: the weakest evidence of "the user wants to type" that suffices to show the soft keyboard (see §3.1) |
| `hwKbdMode` | `android_ime` (default) / `direct` | Default L1 baseline with physical keyboard (`BRIDGE` vs `DIRECT`) |
| `hwKbdAutoShow` | `false` (default) / `true` | Proactively request IME window under `android_ime` + hardware keyboard (for IMEs like Xime) |
| `floatingBtnMode` | `auto` (default) / `always` / `never` | Floating IME button visibility, fully orthogonal to `direct`/`android_ime` |
| `dismissPolicy` | `latch` (default) / `auto_reset` | Reset timing for manual L1 overrides (symmetric for `PIN_DIRECT` and `PIN_BRIDGE`) |

> **Lossless Migration**: Legacy 3-way `wayland_local_hw_kbd_ime_window` (`off`/`manual`/`auto`) migrates losslessly via `migrateLegacyHwKbdAutoShow` and `migrateLegacyFloatingBtnMode` into `hwKbdAutoShow` + `floatingBtnMode` (legacy `manual` and `auto` both map to `floatingBtnMode = always`, since both kept an on-screen button with a hardware keyboard). The former boolean auto-popup preference and per-app `on`/`off` override migrate via `migrateLegacyAutoShow` / `normalizeAutoShowOverride` as `on → focus`, `off → tap`.

---

### D4 · 4-State `UserOverride` & Lifecycle

| `UserOverride` | Pinned Level | Reset Conditions Back to `AUTO` |
| :--- | :---: | :--- |
| **`AUTO`** | Follows `autoLevel` | Default state |
| **`PIN_DIRECT`** | `0 · DIRECT` | Window change or fresh text-input enable when `dismissPolicy == auto_reset`; detaching hardware keyboard; `RESET_AUTO` |
| **`PIN_BRIDGE`** | `1 · BRIDGE` | Under hardware keyboard: symmetric with `PIN_DIRECT` (`dismissPolicy`); on touch: window change / fresh text-input / tapping editor; **soft-UI hide (insets hidden) never clears `PIN_BRIDGE`** |
| **`PIN_SHOW`** | `2 · SHOW` | Soft keyboard hidden (insets hidden), window change, `onPause()`, attaching hardware keyboard, or `RESET_AUTO` |

---

### D5 · Trigger-Agnostic Pure Semantic Actions (`ImeAction`)

The FSM never inspects trigger sources (shortcuts, floating button tap/long-press, action menu, and taskbar buttons all dispatch pure `ImeAction` values):

```mermaid
stateDiagram-v2
    [*] --> AUTO

    state "AUTO\n(follows autoLevel: 0/1/2)" as AUTO
    state "PIN_DIRECT\n(forces 0 · DIRECT)" as PIN_DIRECT
    state "PIN_BRIDGE\n(forces 1 · BRIDGE)" as PIN_BRIDGE
    state "PIN_SHOW\n(forces 2 · SHOW)" as PIN_SHOW

    AUTO --> PIN_DIRECT : TOGGLE_BRIDGE\n(when autoLevel > 0)
    AUTO --> PIN_BRIDGE : TOGGLE_BRIDGE\n(when autoLevel == 0, hwKbd, !hwKbdAutoShow)
    AUTO --> PIN_SHOW : TOGGLE_BRIDGE\n(when autoLevel == 0, touch or hwKbdAutoShow)
    AUTO --> PIN_SHOW : TOGGLE_SOFT_UI\n(when soft UI hidden & autoLevel < 2)
    AUTO --> PIN_BRIDGE : TOGGLE_SOFT_UI\n(when soft UI shown & autoLevel == 2)

    PIN_DIRECT --> AUTO : TOGGLE_BRIDGE / RESET_AUTO\nor hwKbd detached\nor auto_reset + window/textInput
    PIN_DIRECT --> PIN_SHOW : TOGGLE_SOFT_UI\n(soft UI hidden)

    PIN_BRIDGE --> AUTO : TOGGLE_BRIDGE (autoLevel==0) / RESET_AUTO\nor hwKbd detached\nor auto_reset + window/textInput\nor TOGGLE_SOFT_UI (autoLevel==2 & hidden)
    PIN_BRIDGE --> PIN_DIRECT : TOGGLE_BRIDGE\n(when autoLevel > 0)
    PIN_BRIDGE --> PIN_SHOW : TOGGLE_SOFT_UI\n(when autoLevel < 2 & hidden)

    PIN_SHOW --> AUTO : Soft UI hidden (insets; not a latched touch dismissal)\nor TOGGLE_SOFT_UI (autoLevel < 2)\nor window change / onPause / hwKbd attached
    PIN_SHOW --> PIN_BRIDGE : TOGGLE_SOFT_UI\n(when autoLevel == 2 & shown)
    PIN_SHOW --> PIN_DIRECT : TOGGLE_BRIDGE\n(when autoLevel > 0)

    AUTO --> PIN_BRIDGE : User dismissal\n(touch & autoLevel == 2)
    PIN_SHOW --> PIN_BRIDGE : User dismissal\n(touch & autoLevel == 2)
    AUTO --> PIN_SHOW : EDIT_TAP\n(threshold reached & autoLevel < 2)
    PIN_BRIDGE --> AUTO : EDIT_TAP\n(threshold reached & autoLevel == 2)
    PIN_BRIDGE --> PIN_SHOW : EDIT_TAP\n(threshold reached & autoLevel < 2)
```

> **Non-FSM actions**: `SHOW_IME_PICKER` and `SHOW_ACTION_MENU` leave `UserOverride` untouched.

> **User dismissal is an FSM fact**: Back and the IME's own hide key never reach the app, so a dismissal is inferred (`isUserSoftUiDismissal`) from the soft UI disappearing while the host window still holds focus (a focus loss hides the IME by itself) and the FSM still wanted `SHOW` (so the hide was not ours). On touch, a dismissal that would otherwise leave `autoLevel == SHOW` in force latches `PIN_BRIDGE` (`nextOverrideOnSoftUiHidden`): the editor stays bound and the keyboard stays down until evidence at least as strong arrives — a fresh editor focus, an edit tap, a host trigger, or a window change. Android window focus bouncing (notification shade, dialogs) is not such evidence. With a hardware keyboard the "soft UI" is a candidate bar that IMEs hide on their own, so its disappearance carries no intent and is not latched.

### 3.1 Auto-Show Threshold & the `EDIT_TAP` Event

On a touch screen the host cannot observe "the user wants to type"; it can only infer it from evidence. There are exactly three classes of evidence, totally ordered by strength:

| Evidence | Meaning | Source |
| :--- | :--- | :--- |
| **Focus** | An editor became active, not necessarily by a user gesture (app launch auto-focus, window switch, split-screen return) | Client's first `zwp_text_input_v3.enable` |
| **Edit tap** | The user touched inside the active editor | After the tap settles (100 ms): the client answered on its text-input (`imeSeq` advanced — re-sent `enable` or a user-caused change), **or** the tap landed near the reported caret; clients that give no way to locate the caret (terminals, no surrounding text and no cursor rectangle) get the benefit of the doubt (`isEditTap`) |
| **Host trigger** | An explicit request | Floating button, shortcut, action menu (`ImeAction`) |

`autoShow` is the **threshold** on that order — the weakest evidence that suffices. A single boolean cannot express it: "off" has two distinct meanings (`tap` and `manual`), which is why the former boolean produced an undefined in-between behaviour.

An edit tap is a first-class FSM event, not a side path. `shouldShowOnEditTap` decides whether it counts under the current threshold (touch: `autoShow != manual`; hardware keyboard: `android_ime` + `hwKbdAutoShow`), and it never overrides an explicit `PIN_DIRECT`. `nextOverrideOnEditTap` then reaches `SHOW` with the weakest override that does so: drop a dismissal latch (`→ AUTO`) when `autoLevel` already is `SHOW`, otherwise `PIN_SHOW` for the current editor session (released by the usual `PIN_SHOW` rules: soft UI hidden, editor disabled, window change, pause).

A tap is never an edit tap when a **modal popup** consumed it: the press landed on a popup, or a popup holding an `xdg_popup.grab` (a menu) was open at touch-down or is open once the tap settles — such a press dismisses or drives the menu instead of reaching the editor. Only grabbing popups count (`WaylandServer.hasGrabbedPopups` → `WaylandImeHost.hasModalPopup`). Ungrabbed popups leave the window interactive and must not veto the tap: GTK4 keeps its text-selection handles open as ungrabbed popups for as long as the caret is shown, so treating “any popup is open” as modal would discard every tap inside a `GtkTextView` (GNOME Text Editor).

| Situation (touch, editor active) | `focus` | `tap` | `manual` |
| :--- | :---: | :---: | :---: |
| Editor gains focus without a touch (launch auto-focus, window switch) | show | — | — |
| First tap into an editor | show | show | — |
| Keyboard dismissed, then tap inside the editor text | show | show | — |
| Keyboard dismissed, then tap a non-text area of the same window | — | — | — |
| `PIN_DIRECT` latched, then tap inside the editor | — | — | — |
| Floating button / shortcut / action menu | works | works | works |

---

## 4. Pure Evaluator Truth Table (`computeAutoLevel`)

| `GuestTarget` | Touch (`autoShow=focus`) | Touch (`autoShow=tap` / `manual`) | HwKbd (`direct`) | HwKbd (`android_ime`, `autoShow=false`) | HwKbd (`android_ime`, `autoShow=true`) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `NONE` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |
| `WL_TEXT_ACTIVE` | `SHOW` | `DIRECT` | `DIRECT` | `BRIDGE` | `SHOW` |
| `X11_EXT_XIM` | `SHOW` | `DIRECT` | `DIRECT` | `BRIDGE` | `SHOW` |
| `WL_TEXT_SUPPRESSED` | `DIRECT` | `DIRECT` | `DIRECT` | `BRIDGE` | `BRIDGE` |
| `X11_XTEST` | `DIRECT` | `DIRECT` | `DIRECT` | `BRIDGE` | `BRIDGE` |
| `WL_TEXT_IDLE` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |
| `WL_NO_PROTOCOL` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` | `DIRECT` |

**Floating Button 4-State (`FloatingBtnState`)**:
- `floatingBtnMode == never` or `GuestTarget == NONE` → `HIDDEN`
- `floatingBtnMode == always` → always visible (even in `direct` mode, giving 1-tap access to `BRIDGE` / `SHOW`)
- `floatingBtnMode == auto` → hidden with physical keyboard; shown on touch when manual access is needed (`autoShow == manual`, `WL_NO_PROTOCOL`, `X11_XTEST`, `PIN_DIRECT`, or `WL_TEXT_IDLE + PIN_SHOW`)
- When visible: `!binding.isBound() → DIRECT`; `imeWindowVisible || (effLevel==SHOW && PIN_SHOW) → SHOW`; otherwise `BRIDGE`.

---

## 5. Cross-Platform Focus, Lifecycle & Key Engineering Trade-Offs

### 5.1 IME-Owned Dialog Instant-Dismiss & Keyboard Bounce (Fcitx5 / Gboard Language Picker)

**Root Cause**: Long-pressing the language key on Fcitx5 or Gboard opens an IME-attached dialog (`Window{... org.fcitx.fcitx5.android}`). Android transfers window focus to that dialog, firing `WaylandActivity.onWindowFocusChanged(false)` while `resumed == true`.
If the host unconditionally sends `WaylandServer.setFocus(winId, false)` or calls `hideSoftIme()` / `restartInput()` while `!hasWindowFocus()`, `InputMethodService.hideWindow()` immediately destroys the IME's dialog; focus snaps back to `WaylandActivity`, and the keyboard bounces right back up.

**AOSP Evidence (`InputMethodManager.java`)**:
- **IME-owned dialog / IME switch (`MSG_UNBIND`)**: `mCurRootViewWindowFocused` becomes `false`, **but `mActive` and `mServedView` stay intact** (`imm.isActive(targetView) == true`).
- **Switching to another app in split-screen/freeform (`MSG_SET_ACTIVE(false)`)**: IMMS runs `clearCurRootViewIfNeeded()` → `finishInputLocked()` → clears `mServedView` and invokes `InputConnection.closeConnection()`, immediately turning **`imm.isActive(targetView) == false`**.

**Two-Layer Defense**:
1. **`canMutatePlatformIme(hasWindowFocus)`**: An unfocused Activity must never call `showSoftIme()`, `hideSoftIme()`, or `restartInput()`; state changes are recorded in `pendingPlatformSync` / `pendingPlatformHide` and reconciled once focus returns.
2. **`shouldPreserveGuestFocusOnWindowFocusLost(resumed, imeBound, imeInsetsVisible, immActive)`**: Preserves Wayland keyboard/text-input focus while `resumed == true` and our IME session is active; if `onConnectionClosed()` or `onImeInsetsChanged(false)` later observes `shouldReleaseDeferredGuestFocus()` (`!hasWindowFocus() && !immActive`), `WaylandImeHost.onImeSessionLostWhileUnfocused()` releases `WaylandServer.setFocus(winId, false)`.

```mermaid
sequenceDiagram
    participant User as User
    participant IME as Fcitx5 / Gboard
    participant Act as WaylandActivity
    participant Ctrl as WaylandImeController
    participant WL as Linux App

    User->>IME: Long-press language key
    IME->>Act: Opens IME dialog → onWindowFocusChanged(false) (resumed=true)
    Act->>Ctrl: shouldPreserveGuestFocusOnWindowFocusLost(true)?
    Ctrl-->>Act: true (imm.isActive==true, sets keepFoc)
    Note over Act,WL: Skips setFocus(false) & blocks hideSoftIme()
    User->>IME: Selects language / switches IME
    Note over IME,Ctrl: On IME switch: MSG_UNBIND keeps imm.isActive==true
    IME->>Act: Closes dialog → onWindowFocusChanged(true)
    Act->>Ctrl: onWindowFocusGainedSync / Post (zero hide, zero bounce)
```

---

### 5.2 Split-Screen / Multi-Window Keyboard Bounce & Zero-Timer Atomic Handoff

**Platform Model Gap**:
- **Native Android**: An `EditText` keeps its View Focus when its split-screen Activity loses Window Focus. On focus return, `ViewRootImpl.handleWindowFocusChanged()` runs **synchronously**:
  1. `Activity.onWindowFocusChanged(true)`
  2. `ImeFocusController.onPostWindowFocus()` → calls `onCheckIsTextEditor()` + `onCreateInputConnection()` and sends a single atomic `startInputOrWindowGainedFocus(WINDOW_FOCUS_GAIN, EditorInfo, IC)` to IMMS → **0 frames of hide animation, 0 Resize twitch**.
- **Wayland Async Gap**: Losing focus sends `send_ti_leave()` → `commitImeDisable()` clears `wlEnabled`. On focus return, `send_ti_enter()` → client UI/renderer thread `zwp_text_input_v3.enable` takes ~15–60 ms. Reporting `onCheckIsTextEditor() == false` at `t = 0 ms` causes IMMS to fire `HIDE_SAME_WINDOW_FOCUSED_WITHOUT_EDITOR`, dropping the keyboard and twitching both split-screen `Resize` viewports.

**Solution (State-Driven, Zero Timers)**:
1. When `commitImeDisable()` runs while `!hasWindowFocus()`, record `hadWaylandEditorBeforeFocusLoss = true` plus `savedImeHint`/`savedImePurpose` (cleared on `onPause()` or focused disable).
2. As the **first line** of `WaylandActivity.onWindowFocusChanged(true)` (strictly before `applyDisplaySettings()` and `ImeFocusController.onPostWindowFocus()`), call `ime.onWindowFocusGainedSync(resumed)`:
   - Cancels any pending `wlDisablePending`;
   - If `shouldProvisionalRebindOnFocusGain(...)` is true, synchronously restores `BOUND_WAYLAND` (`provisionalWlBind = true`).
3. `onPostWindowFocus()` immediately sees `isTextEditor() == true` and hands `EditorInfo`/`InputConnection` to IMMS atomically; when the Linux app's `zwp_text_input_v3.enable` arrives ~25 ms later, `provisionalWlBind` is confirmed without a redundant `restartInput()`.
4. **Revoking a wrong guess**: if the Linux app closed that editor while unfocused, it sends neither `enable` (nothing to enable) nor `disable` (already disabled), so no event would ever correct the provisional binding. It is therefore validated against the compositor's real state (`WaylandServer.hasActiveTextInput`, rule `shouldRevokeProvisionalBind`) at the moments the binding is actually used — the first IME write through the connection, and after a tap has settled — and the normal disable path runs when the client has no enabled text input. This stays event-driven; no confirmation debounce is added.

```mermaid
sequenceDiagram
    participant Right as Other Split-Screen App
    participant VRI as ViewRootImpl (Oronix)
    participant Act as WaylandActivity
    participant Ctrl as WaylandImeController
    participant IMMS as Android IMMS
    participant WL as Linux App

    Note over Ctrl: Previous unfocused commitImeDisable saved memEd=true
    Right->>VRI: User taps back into Oronix
    VRI->>Act: 1. onWindowFocusChanged(true)
    Act->>Ctrl: onWindowFocusGainedSync(resumed=true) [first line!]
    Ctrl-->>Ctrl: Synchronously arms BOUND_WAYLAND (prov=true)
    Act->>WL: WaylandServer.setFocus(winId, true) → send_ti_enter()
    VRI->>Act: 2. onPostWindowFocus() → onCheckIsTextEditor() == true
    VRI->>IMMS: startInputOrWindowGainedFocus(EditorInfo, IC) [atomic]
    Note over IMMS: 0 frames of hide animation, 0 Resize twitch
    WL-->>Ctrl: ~25ms later: zwp_text_input_v3.enable arrives
    Ctrl-->>Ctrl: prov=false (confirmed, no redundant restartInput)
```

**Explicitly Rejected Alternatives & Trade-Offs**:
- **No debounce timers**: Time-coupled state machines introduce races and fragile testability.
- **No `xdg_wm_base.ping/pong` barrier**: Empirically, GTK/Chromium/Electron reply `pong` on their Wayland event loop (~30 ms) *before* their UI/renderer thread emits `zwp_text_input_v3.enable` (~58 ms), causing false-negative hides.
- **Accepted minor trade-off**: If a Linux app closes its text field *in the background while unfocused*, returning to that window keeps the keyboard open until tapping a non-text area or pressing Back — matching native Android `EditText` behavior.

---

### 5.3 Cursor Anchor Reporting, Click-to-Clear Preedit & Client Quirks

1. **`CursorAnchorInfo` Pipeline**: Wayland `set_cursor_rectangle` (logical) → `libwlbridge.so` (physical px) → `getImeCursorTransform()` (View coords) → `target.getLocationOnScreen()` matrix + API 33+ `EditorBoundsInfo` → host IME floating candidate bar follows the Linux caret.
2. **Preedit & Candidate Cleanup on Pointer Press**: Before forwarding a primary mouse/touch/stylus press to Linux, `WaylandPointerController` calls `WaylandImeController.onUserPointerPress()`, which finishes underlined preedit (`finishComposingText()`) at the old offset and calls `restartInputNow()` when composing or `imeInputActive` (clearing internal-buffer IMEs like Xime/Fcitx5 without idle flicker).
3. **Known Client Quirk (Firefox Address Bar)**: Unlike Zed/Chromium/GTK4, Firefox (`IMContextWrapper.cpp` + GTK 3.24 `imwayland.c`) updates `surrounding_text` on CJK commit/click without re-emitting `set_cursor_rectangle`, and emits the old caret rect before ASCII insertion. Oronix ensures `imm.updateSelection()` is called on `surrounding_text` selection changes.

---

### 5.4 Hardware-Keyboard Xime Wakeup & Zero-Focus-Loss `ImeActionMenu`

- **Xime Compatibility (`hwKbdAutoShow`)**: Gboard manages hardware-keyboard candidate bars natively; `hwKbdAutoShow` targets IMEs like Xime that stay invisible under `L1=BOUND, L2=PASSIVE`. `WaylandKeyboardController` invokes `onPhysicalTypingKeyToIme()` → `ImePolicyLogic.shouldAutoShowOnHwTyping()` to proactively wake Xime on printable keys.
- **`UNBOUND` bypasses the Android IME for hardware keys**: The IME is part of the key path only while L1 is bound. Unbinding leaves an IME session attached to the view with a null editor, and IMEs such as Fcitx5 still consume physical keys there (re-showing their own window and composing into a connection that does not exist). `ImePolicyLogic.shouldInterceptKeyPreIme(imeBound, …)` therefore intercepts every hardware key in `onKeyPreIme()` while L1 is `UNBOUND`, so `DIRECT` does not depend on how an IME treats keys it should never see. Soft-keyboard, system, and gamepad keys are untouched.
- **Why `ImeActionMenu` avoids `PopupMenu`/`PopupWindow`**: `PopupWindow` steals `hasWindowFocus()` from the host Activity, blurring the Linux app and breaking `showInputMethodPicker()`. [ImeActionMenu.java](../app/java/today/honkai/oronix/input/ImeActionMenu.java) mounts directly inside the root `FrameLayout` with **zero focus loss** and automatic IME-height avoidance.

### 5.5 The Resize Feedback Loop & Overlay Caret-Follow

`resize` layout couples two things that are independent in reality: **whether the soft keyboard is visible** and **the size of the guest window**. For most toolkits that coupling is harmless. For clients that react to a resize by changing text-input focus it closes a loop:

```text
editor disable ──► soft UI HIDE ──► adjustResize grows the window
      ▲                                        │
      │                                        ▼
 menu takes focus              Chromium/Electron closes its in-window
      ▲                        (DOM) menu on resize and refocuses the editor
      │                                        │
 soft UI SHOW ◄── editor enable ◄──────────────┘
```

Every FSM step is individually correct (the guest really did disable and re-enable), so no rule inside the lattice can break the loop without lying about guest state or adding a debounce. The model-level fix is to remove the coupling: in the non-resizing layouts (`overlay`, `pan`) the guest window keeps its size, and in `pan` visibility of the caret is solved in the *view* instead — the same split Chrome made with `resizes-visual`.

- **Caret-follow pan (`ViewportLayoutLogic.computeImeOverlayPan`)**: pure function of the caret rectangle (`set_cursor_rectangle`, mapped to view pixels), the visible band above the keyboard and the current pan. It returns the *smallest change* to the current pan that keeps the caret (plus a comfort margin from `computeImePanMargin`: a quarter of the band, clamped to 24–96 dp) inside the band, clamped to `[0, imeInset]`; no caret → keep the current pan; no keyboard → `0`. `WaylandViewportController.syncImeOverlayPan()` applies it as a `translationY` on the surface view, so the guest sees no configure, no resize and no focus change. `pan` is a third `layoutMode` value next to `resize` and `overlay` (`ImePolicyLogic.IME_MODE_PAN`; `isImeOverlay()` is true for both non-resizing layouts, `isImePan()` selects the pan), so it resolves per app through the same global → app-override chain and travels in config backups; `overlay` keeps its old no-pan behaviour.
- **Anchor when the client reports no caret**: Electron apps such as VS Code send no usable `set_cursor_rectangle` at all (one empty `0x0` rectangle before `enable`, nothing afterwards). `WaylandImeController.getImeCursorRectInTarget()` therefore falls back to the last tap on guest content (a 24 dp tall band around the tap point): it is where the user is looking and, for a text field, where the caret went. A real caret rectangle always wins. Known limit: in such clients the view follows taps only — a caret moved by typing (e.g. repeated Enter) cannot be followed because its position is unknown.
- **Bounce detection (`ImePolicyLogic.isResizeLayoutBounce`)**: a fresh guest enable that arrives within `RESIZE_BOUNCE_WINDOW_MS` (400 ms) of a guest-disable that hid a visible soft keyboard, in `resize` layout, on touch, **with no user touch in between**, is attributed to the loop above. This is an *observation*, not a state-machine input: it never changes `ImeLevel`, `UserOverride` or the soft-UI intent.
- **Hint (`ImeLayoutHint`, `ImePolicyLogic.shouldShowLayoutHint`)**: after `LAYOUT_HINT_MIN_BOUNCES` (2) bounces for the same app (`instanceId/appKey`), a translucent card mounted in the root `FrameLayout` (zero focus loss, like `ImeActionMenu`) shows the app icon and name with two actions: **Use for this app** writes the per-app `imeMode = pan` override, **Not this session** sets a process-lifetime flag. It auto-dismisses after 10 s and is shown at most once per app per process. The default layout stays `resize`.

---

## 6. Modular Debug Telemetry & R8 Zero-Overhead Stripping

Under **Settings → Service, Permissions & About → Debug & Overlays → Input Method (IME)**, all IME debug modules are gated by `BuildFlags.DEBUG`. Release builds keep the menu entries (showing a Debug-only toast) while R8 strips `ImeDebugOverlayView`, `ImeDebugSnapshot`, and all geometry helpers completely (`0` symbols in release `classes.dex`):

| Independent Toggle | Bitmask (`ImePolicyLogic`) | Telemetry Shown |
| :--- | :--- | :--- |
| **IME State Machine (FSM)** | `DEBUG_IME_MOD_FSM` | `Target`, `HW`, `LVL(auto/ovr)`, `L1/L2(ins)`, `API`, `seq`, `ct=hint/purpose`, transition flags `[disPend dirty pSync pHide keepFoc memEd prov]` |
| **Android IME & Session State** | `DEBUG_IME_MOD_ANDROID` | Active IME & language subtype, live `imeH` (px), `EditorInfo` summary, `WF/VF/IC/IMM/ACC/FS/ACT` |
| **Input Buffer & Cursor** | `DEBUG_IME_MOD_BUFFER` | `CUR:(x,y w×h) VIS/OFF`, `MON`, `PRE` length + preview + `(S)`, `SURR`, `vMod`, `sup`, `defRst`, `batch`/`bRst` |
| **IME Event Trail** | `DEBUG_IME_MOD_EVENTS` | Rolling trail of the last 3 key IME transitions (e.g. `focusGainSync(prov) -> wlEn(ok) -> showSoftIme`) |
| **IME State Trace to Logcat** | `KEY_DEBUG_IME_LOGCAT` | Opt-in, off by default: writes every FSM event and `reconcile` decision to logcat tag `OronixIme` for `adb logcat -s OronixIme`. State names and flags only — never typed text, key codes, or editor contents. Works in every host, including touchpad/projection mode where the on-screen HUD has no IME lines; the tag is not in `AppLogStore.LOGCAT_TAGS`, so it never enters in-app logs or diagnostics uploads |
| **Cursor & Bounds Visual Overlay** | `KEY_DEBUG_IME_OVERLAY` | Semi-transparent Wayland cursor box (cyan), `CursorAnchorInfo` caret/baseline (magenta), tap-to-reshow zone (dashed yellow) |
| **Simulate Lower Android IME API** | `KEY_DEBUG_IME_API_SIM` | Exercises API 29 / 30 / 32 platform paths on newer devices |

---

## 7. Phase 4 Extension Point: `oronix-ime-v1` + External `oronix-xim`

To keep the main APK lean, XIM is intentionally not bundled into the APK. Following the `oronix-wm-v1` external-daemon model, `libwlbridge.so` can expose `/run/user/0/oronix-ime.sock` for an external Nix package `oronix-xim` (`xcb-imdkit`), upgrading X11 windows to `GuestTarget.X11_EXT_XIM` to reuse the entire 3-level lattice, inline preedit, and `CursorAnchorInfo` — falling back transparently to built-in `X11ImeBridge` (`X11_XTEST`) when not installed.

---

## 8. Code & Test Index

| File | Role |
| :--- | :--- |
| [ImePolicyLogic.java](../app/java/today/honkai/oronix/input/ImePolicyLogic.java) | Pure-JVM 3-level lattice FSM, 5-D evaluator, focus/wakeup predicates, cursor geometry & modular debug snapshot |
| [WaylandImeController.java](../app/java/today/honkai/oronix/input/WaylandImeController.java) | FSM driver, debounce, unfocused preservation, split-screen provisional rebind, `CursorAnchorInfo` & event ring |
| [WaylandInputConnection.java](../app/java/today/honkai/oronix/input/WaylandInputConnection.java) | `InputConnection`, UTF-8/UTF-16 surrounding sync, preedit & virtual-modifier shortcut routing |
| [ImePlatformAdapter.java](../app/java/today/honkai/oronix/input/ImePlatformAdapter.java) | API 29–35 single-channel show/hide, live `imeH`, IME/subtype lookup & low-API simulation |
| [FloatingImeButton.java](../app/java/today/honkai/oronix/input/FloatingImeButton.java) | 3-state visual floating button, customizable tap/long-press & drag slop cancellation |
| [ImeActionMenu.java](../app/java/today/honkai/oronix/input/ImeActionMenu.java) | Zero-focus-loss in-window quick action menu |
| [ImeDebugOverlayView.java](../app/java/today/honkai/oronix/display/ImeDebugOverlayView.java) | Debug-only visual overlay for cursor rect, insertion caret & tap-reshow zone |
| [ImePolicyLogicTest.java](../app/test/today/honkai/oronix/input/ImePolicyLogicTest.java) | 2,855 pure-JVM assertions exhaustively verifying lattice invariants, transitions, focus predicates & debug HUD formatting |
