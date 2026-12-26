[← README](../README.md) | English | [简体中文](zh-CN/keyboard-and-ime.md)

# Keyboard, IME, Shortcuts & KeyBridge

Oronix supports touch soft keyboards (Gboard, Sogou, Baidu, Samsung, etc.), physical USB/Bluetooth/pogo keyboards, customizable host shortcuts, physical key remapping, and an optional standalone zero-network companion APK (**Oronix KeyBridge**) for reclaiming OS-hijacked desktop shortcuts on tablets.

> Looking for the formal 3-level IME lattice state machine, AOSP API 29–35 invariants, split-screen/dialog focus handoffs, and modular debug telemetry specification? See **[IME Bridge Architecture & State-Machine Specification](./ime-architecture.md)**.

---

## Input Layers at a Glance

| Layer / Mode | Permissions Added to Main APK | Best For | What It Handles |
| :--- | :--- | :--- | :--- |
| **Soft Keyboard + Modifier Rail** | None | Phones, tablets without a physical keyboard, external-display touchpad | Wayland `zwp_text_input_v3` & X11 CJK/Unicode IME, plus `Ctrl`/`Alt`/`Super` + soft-keyboard shortcuts (`Ctrl+A/C/V/Z/Backspace`) |
| **Physical Keyboard (`Android IME` + `onKeyPreIme`)** | None | Everyday physical keyboard with Android CJK IME | Normal typing & Android CJK composition, while `onKeyPreIme()` recovers chords and remapped keys from IMEs |
| **Physical Keyboard (`Direct Passthrough`)** | None | Games, terminals, Linux `fcitx5`, Desktop/XR | Suppresses Android `InputConnection` binding so hardware keys go directly to Linux without popping phone IME bars |
| **Host Shortcuts & Physical Key Remapping** | None | All devices (especially OEM tablets without installing plugins) | Customizing `Unlock Pointer`, `Cycle External Windows`, `Toggle Start Menu`, `Toggle Android IME`, and remapping 5 physical keys (`CapsLock`, `Right Alt`, `Right Ctrl`, `Esc`, `` ` ``) |
| **Oronix KeyBridge Companion APK** *(Optional)* | **None** *(separate `~42 KB` release, 0-permission APK)* | HyperOS / ColorOS / MagicOS / OneUI tablets with physical keyboards | Reclaims OS-hijacked `Super/Win`, `Super+*`, `Alt+Tab`, `Alt+F4`, `Alt+Space`, `Alt+Esc` (and opt-in `Esc`, `Ctrl+Space`, `F1–F12`, or fullscreen all-keys) |

---

## Soft Keyboard, IME & Virtual-Modifier Shortcuts

### On-Screen Keyboard & X11 IME

- **Wayland CJK / Unicode IME (`zwp_text_input_v3`)**: Configure **Settings → On-Screen Keyboard** (controls soft-keyboard layout only; local physical keyboard mode is under **Settings → Hardware Keyboard & Shortcuts**) to:
  - **Resize Window (Default)**: Shrinks the Wayland viewport above the keyboard so editor and terminal inputs stay visible.
  - **Floating Overlay**: Floats the soft keyboard over the window without triggering a resize (ideal for games and fullscreen apps, and for Chromium/Electron apps such as VS Code whose in-window menus close whenever the window is resized).
  - **Pan to Cursor**: Like Floating Overlay the Linux window is never resized, but while the keyboard is up the picture is shifted up so the text cursor rests comfortably above the keyboard (about a quarter of the visible area, 24–96 dp). The view only moves when the cursor would leave that comfortable band. Apps that do not report their cursor position (Electron apps such as VS Code) are followed by where you last tapped instead.
  - All three layouts can also be chosen per app (long-press an app card → **Edit Display & Launch Settings**).
    - If Oronix notices the keyboard hiding and immediately popping back up in **Resize Window** (the typical symptom: a menu opens and vanishes), a small translucent card names the app and offers **Use for this app** (switches only that app to Pan to Cursor) or **Not this session**. It disappears by itself after about ten seconds and is shown at most once per app per session.
  - **Show Soft Keyboard (Touch)** sets how much evidence is needed before the soft keyboard opens: **When a Text Field Gets Focus** (default), **When I Tap a Text Field**, or **Only on Request** (floating IME button, shortcut, action menu). It can also be overridden per app by long-pressing an app card inside an instance.
- **Rootless X11 IME (`X11ImeBridge`)**: Works when committing Unicode/CJK text from a manually opened soft keyboard or an attached physical keyboard using Android IME.

### Floating Modifier Rail + Soft-Keyboard Shortcut Routing

Modern Android soft keyboards (Gboard, Sogou, Baidu, Samsung) send text edits (`setComposingText`, `commitText`, `deleteSurroundingText`, `deleteSurroundingTextInCodePoints`) rather than raw `KeyEvent`s. When you enable the **Floating Modifier & MMB Rail** (**Settings → Touch & Trackpad**, or the built-in modifier bar in external-display **Touchpad Controller** mode), Oronix routes virtual-modifier chords cleanly into Linux evdev shortcuts across both `zwp_text_input_v3` and manual/X11 soft-IME sessions:

- **One-shot, hold-chord, and lock gestures**:
  - **Tap** `Ctrl` / `Alt` / `Super` on the rail, then tap a letter or symbol on the soft keyboard → emits the Linux shortcut (`Ctrl+A/C/V/Z/S/F`, etc.) and consumes the one-shot modifier.
  - **Hold** a modifier on the rail with one thumb while tapping soft-keyboard keys with the other → cleanly returns the modifier to `OFF` upon release without sticking in one-shot or locked state.
  - **Long-press / double-tap** to lock `Ctrl` for repeated shortcuts (e.g., tapping `z` repeatedly for multi-step Undo) → uses debounced `restartInput` coalescing so rapid taps stay on the live `InputConnection` without flickering or leaking `"zz"` into the editor.
- **Smart auto-cap & symbol handling**:
  - At sentence/field starts where soft keyboards auto-capitalize letters (`'A'..'Z'`), active `Ctrl`/`Alt`/`Super` without virtual `Shift` automatically strips the implicit Shift so `Ctrl+C` never turns into `Ctrl+Shift+C`.
  - Shifted ASCII punctuation (`Ctrl++`, `Ctrl+_`, `Ctrl+{`, `Ctrl+?`) and explicit virtual `Shift` (`Ctrl+Shift+Z`) preserve Shift.
- **Word delete (`Ctrl+Backspace` / `Ctrl+Delete`)**:
  - Intercepted *before* surrounding-text UTF-16 conversion, so `Ctrl+Backspace` works reliably even at the start of an empty line and immediately after Emoji surrogate pairs.
- **Zero interference with normal typing & pastes**:
  - Active CJK/word composition, multi-character clipboard pastes, swipe words, and locked virtual `Shift` during Pinyin typing pass through undisturbed (`sendPlainKey` ensures plain-text fallbacks never inherit an active virtual `Ctrl`/`Alt`/`Super`).
  - On busy X11 windows (`X11ImeBridge`), shortcuts queue in FIFO order behind in-flight CJK commits so `Ctrl+Z` never jumps ahead of newly committed Chinese text.

---

## Hardware Keyboard Mode, Host Shortcuts & Physical Key Remapping

Configure under **Settings → Hardware Keyboard & Shortcuts** (also reachable from **Settings → External Display**). This screen places **Physical Keyboard Input (Local / Desktop / XR)** (**Android IME Bridge (Default)** vs. **Direct Passthrough (Desktop / XR)**) at the top, followed by single-screen **Android IME Window with Physical Keyboard** (**Hidden (Default)** / **Floating Button (Manual On-Demand)** / **Auto-Follow Text Input (Candidate Bar)**, shown under **Android IME Bridge** so IMEs with compact hardware candidate bars like Xime or Gboard can display candidates instead of blind typing — pair with **Floating Overlay** in **On-Screen Keyboard** to avoid resizing), host shortcuts, key remapping, and KeyBridge. Changes apply live across all open windows and external displays with **zero extra permissions**.

### Host Shortcuts

| Action | Scope | Default | Built-In Safe Presets & Notes |
| :--- | :--- | :--- | :--- |
| **Unlock Pointer** | While pointer is captured/locked | `Ctrl+Alt+G` | `Ctrl+Alt+G`, `Ctrl+Alt+U`, `Ctrl+Alt+Backspace` (or disabled with caution warning) |
| **Cycle External Windows** | External Display projection | `Alt+Tab` | ``Alt+` ``, `Ctrl+Alt+Tab`, `Alt+Tab`; supports `Shift` reverse cycling and virtual modifiers |
| **Toggle Start Menu** | External Display projection | `Ctrl+Alt+Space` | `Ctrl+Alt+Space`, `Ctrl+Alt+M`, `Alt+Space`; works even with 0 open windows |
| **Toggle Android IME** | Global Wayland (local & external) | `Disabled` | `Ctrl+Alt+K`, `Ctrl+Alt+I`, `Ctrl+Alt+O`; summons or hides the Android IME window / candidate bar without touching the screen |

- **Chord Recorder (`KeyRecorderDialog`)**: Shows live held modifiers, detects OEM system shortcut hijacking in real time (via focus loss, canceled events, or bare modifier release), offers one-tap safe preset chips, and checks for conflicts or self-lockout.
- **External Start Menu Direct Typing**: When a physical keyboard is attached, opening the Start Menu pre-focuses the search field without popping the phone soft keyboard (so CJK IMEs compose from the very first keystroke), highlights the top match for `Enter`-to-launch, and dismisses cleanly on `Esc` (including remapped `Esc`).

### Physical Key Remapping (5 Curated Slots)

Remapping runs **before** host shortcut evaluation, separates Left/Right modifiers accurately, and handles Android's `CapsLock` LED/lock-bit state cleanly:

| Physical Key | Available Linux Targets |
| :--- | :--- |
| `CapsLock` | Default (`CapsLock`), `Esc`, `Left Ctrl`, `Left Super`, Disabled |
| `Right Alt` | Default (`Right Alt`), `Left Super`, `Right Ctrl`, `Esc` |
| `Right Ctrl` | Default (`Right Ctrl`), `Left Super`, `Right Alt` |
| `Esc` | Default (`Esc`), `CapsLock`, `` ` `` |
| `` ` `` (Grave) | Default (`` ` ``), `Esc` |

### `onKeyPreIme()` IME Recovery

`WaylandView`, `TrackpadView`, and the Start Menu search box implement `onKeyPreIme()` so `Ctrl`/`Alt`/`Meta` shortcuts, `Shift+Space`, and remapped keys are recovered *before* third-party Android IMEs (Sogou, Baidu, Gboard, OEM IMEs) can swallow them — while leaving bare `Shift` toggles, normal typing, and active CJK composition untouched.

---

## Optional Companion APK: Oronix KeyBridge

### Why a Separate Companion APK?

Even with `onKeyPreIme()` and custom presets, OEM ROMs (HyperOS, ColorOS, MagicOS, OneUI) intercept keys such as **`Super/Win`**, **`Super+*`**, **`Alt+Tab`**, **`Alt+F4`**, and sometimes bare **`Esc`** or **`Ctrl+Space`** in `PhoneWindowManager` *before* events ever reach normal Android apps.

On non-rooted Android, only an `AccessibilityService` (`FLAG_REQUEST_FILTER_KEY_EVENTS`) runs ahead of `PhoneWindowManager`. However, Oronix **refuses** to declare `BIND_ACCESSIBILITY_SERVICE` in the main APK (`today.honkai.oronix`) for two reasons:

1. **Zero burden on everyday users**: Users who do not need OS-level key grabbing never face Android 13–15 sideload Restricted Settings locks or OEM security-scanner warnings on the main app.
2. **Strict Linux UID isolation**: Because Oronix runs `--no-sandbox` Linux browsers under `today.honkai.oronix`'s UID, placing an `AccessibilityService` in the main APK would expose system-wide key events to the same UID. Isolating KeyBridge into `today.honkai.oronix.keybridge` separates them by kernel UID.

### Security & Isolation Guarantees

- **Zero permissions (zero `INTERNET`)**: `oronix-keybridge.apk` (`~42 KB` release, pure Java, zero `.so` libraries, maintained in [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) declares **zero `<uses-permission>` entries** — it physically cannot access the network, storage, microphone, or other apps' data.
- **Cannot read screen content**: Declares `android:canRetrieveWindowContent="false"` (enforced statically and at APK build time by [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)'s `check-arch.sh` and `verify-apk.py` gates).
- **Mutual cryptographic peer verification**: Every Binder transaction authenticates `Binder.getCallingUid()`, requires a single-package UID matching `today.honkai.oronix` / `today.honkai.oronix.keybridge`, and verifies `PackageManager.checkSignatures()` + symmetric SHA-256 signing-certificate equality before reading any Parcel bytes.
- **Companion-owned scope ceiling**: The companion app persists its own **Maximum Allowed Scope** (default: **System Shortcuts**). Even if `today.honkai.oronix` were compromised, it cannot silently escalate interception to `Extended` or `All Hardware Keys` without explicit user opt-in inside the companion app.
- **Hardware lock-screen & dual foreground gates**:
  - Unconditionally passes through all keys whenever `KeyguardManager.isKeyguardLocked()` or `!PowerManager.isInteractive()` (lock-screen PIN/passwords are never touched).
  - Combines Oronix host registration with `TYPE_WINDOW_STATE_CHANGED` foreground confirmation (rejecting undefined `windowId < 0` background events and clearing immediately when switching to any other app).
  - **27 permanent system keys** (`Home`, `Back`, `Power`, `Sleep`, `Wakeup`, `Volume`, `Mute`, `App Switch`, `Brightness`, `Camera`, `Media`, `Call`, `Assist`) are **never** intercepted in any mode.
  - **Split-screen protection**: `All Hardware Keys` automatically downgrades to `System Shortcuts` in multi-window / split-screen or while the Start Menu is open.
  - **Anti-stuck-key protection**: Tracks all intercepted `(deviceId, keyCode)` presses, synthesizes releases on focus loss / scope drop / `onUnbind` / `binderDied`, enforces monotonic `seq` ordering, and uses a cross-channel `ModWatermark` (`eventTime`) so simultaneous `Alt+Tab` releases across InputChannel and Binder never leave modifiers stuck.

### Interception Scopes

| Scope | Intercepted Hardware Keys (while Oronix is foreground & unlocked) |
| :--- | :--- |
| **Off** | None. |
| **System Shortcuts** *(Default)* | `Super/Win` (`Meta_L`/`Meta_R`) and all `Meta+*` chords, `Alt+Tab` (incl. `Shift`/`Ctrl` variants), `Alt+F4`, `Alt+Space`, `Alt+Esc`, ``Alt+` ``, `Ctrl+Esc`, `Ctrl+Alt+Del`, plus validated custom Oronix host shortcuts. Normal typing and Android IME stay unaffected. |
| **Extended Desktop Keys** | Everything in **System Shortcuts**, plus bare `Esc`, `Ctrl+Space`, `F1–F12`, `CapsLock`, `Menu`, `PrintScreen`, `Pause`, `ScrollLock`, `Search`, and all `Alt+*` / `Ctrl+Alt+*` chords (normal typing still stays on Android IME). Requires raising the ceiling in the KeyBridge companion app. |
| **All Hardware Keys** *(Fullscreen Only)* | All non-system physical keyboard keys directly to Linux (bypasses Android IME while fullscreen; auto-downgrades to **System Shortcuts** in split-screen/freeform and Start Menu). Requires explicit opt-in in both Oronix and the KeyBridge companion app. |

### Installation & Setup

1. **Install matching-signature APKs**: Open **Oronix → Settings → Components & Extensions** (also linked directly from **Settings → Hardware Keyboard & Shortcuts**) to download, SHA-256-verify, and same-signer-verify `oronix-keybridge` in one tap once published in `updates-v1.json` — or manually install `oronix-keybridge-v*.apk` (with `-debug.apk` variants also published) from [`Era-Nova/oronix-keyboard` Releases](https://github.com/Era-Nova/oronix-keyboard/releases), or build both repositories locally with the same keystore (see [Building from Source](./building.md)). Mismatched signatures are rejected automatically.
2. **Allow Restricted Settings (Android 13–15 sideloads)**:
   - Open Android **Settings → Apps → Oronix KeyBridge** → tap the top-right **⋮** menu → **Allow restricted settings**.
3. **Enable Accessibility Service**:
   - Open **Oronix → Settings → Hardware Keyboard & Shortcuts** (or launch **Oronix KeyBridge** directly) → tap **Accessibility Settings** → enable **Oronix KeyBridge**.
   - Return to Oronix: the KeyBridge card updates to **Active** (`System Shortcuts`).
4. *(Optional)* **Enable `Extended` or `All` scope**:
   - Open **Oronix KeyBridge**, raise **Maximum Allowed Scope** to your desired ceiling, then select the matching scope inside **Oronix → Settings → Hardware Keyboard & Shortcuts**.
5. *(Recommended on HyperOS / ColorOS / MagicOS)* In **Oronix KeyBridge → App Info**, set battery usage to **Unrestricted** so the OEM task killer does not stop the accessibility service in the background.

### Known Hardware & Platform Boundaries

- **Early-queued OS / hardware keys**: Keys consumed in `interceptKeyBeforeQueueing` (such as hardware `Power`, `Fn` firmware layers, or some ROMs' hardcoded `Win+L` lock chord) run before Android's accessibility filter and cannot be intercepted without root.
- **Firmware `KEYCODE_BACK` keyboards**: Some tablet pogo/Bluetooth keyboards emit `KEYCODE_BACK` instead of `KEYCODE_ESCAPE` on their `Esc` key. Because `Back` is permanently allowlisted, switch the keyboard's OS mode (e.g., Windows/Linux mode) or configure **Settings → Window Back Action → Esc**.
- **Banking / anti-cheat detection**: Some financial or anti-cheat apps check whether *any* third-party accessibility service is enabled regardless of `canRetrieveWindowContent="false"`. Because KeyBridge is a separate companion APK, you can disable or uninstall it anytime without affecting Oronix itself.
- **Split-screen disclosure**: Because `canRetrieveWindowContent="false"` prevents querying WindowManager window bounds, Android reports `isFullScreen=true` for split-screen Activities; `All Hardware Keys` therefore requires explicit companion-side opt-in and auto-downgrades whenever Oronix reports multi-window mode.
