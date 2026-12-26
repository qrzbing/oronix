[← README](../README.md) | English | [简体中文](zh-CN/desktop-and-casting.md)

# Desktop, External Display & Aquicast Streaming

Oronix includes a built-in pure-C Wayland compositor, on-demand rootless X11 (`Xwayland`), audio/gamepad/portal bridges, external monitor projection with Graphics Tablet mode, and experimental Aquicast browser/VR streaming.

---

## Display Modes at a Glance

| Mode | Best For | Multi-Window Model | Audio & Input |
| :--- | :--- | :--- | :--- |
| **On-Device Multi-Window** | Everyday use on phones, tablets, foldables, and Samsung DeX / Android Desktop | Each Linux top-level window maps 1:1 to a native Android multitasking window (split-screen, freeform, recents) | Local Android AAudio; touch, stylus, relative trackpad, captured mouse, physical keyboard, IME, virtual gamepads |
| **External Display Projection** | Connecting a phone or stylus tablet to a USB-C / HDMI monitor or TV | Rootless external-display desktop with floating 4-edge glass Dock, All Apps Start Menu, and `Alt+Tab` cycling (auto-yields to DeX / Android Desktop) | Local Android audio routing; phone acts as a pure-black OLED touchpad, ExpressKeys rail, or **Graphics Tablet**, plus captured mouse & direct keyboard |
| **Aquicast Browser / VR Streaming (Experimental)** | Streaming Linux windows to a PC, iPad, or standalone XR headset browser over USB, loopback, or trusted LAN | Tracks up to 64 Wayland windows across **Hyprland-style numbered workspaces (`WS 1..9`)**; composites up to 4 active visible tiles into 1 shared H.264/HEVC stream for up to 4 concurrent browser windows | Audio remains on host Android (AAudio); per-window browser Pointer Lock, CJK IME, drag-and-drop file upload, bidirectional text & image clipboard |

---

## Native Wayland & Rootless X11 Windows

### 1:1 Android Multitasking Windows

Oronix's shared Wayland compositor maps every Linux top-level window 1:1 to an Android multitasking window, supporting:

- **Android split-screen & freeform windows**, **Multi-Resume foreground stacking** (without spurious background-launch notifications), **secondary-display targeting**, **desktop/XR wide layouts** (with pointer/ray hover), and standard Android Recents.
- **Per-window viewport & virtual resolution**: switch between **`1:1` centered**, **`aspect-fit`** (HWC hardware upscaling), and **unmaximized client-chosen size** — either saved per app or live-switched from the **Running Tasks** dialog.
- **Per-app display & launch overrides**: long-press any app card inside an instance to customize DPI scaling, window size & virtual resolution, orientation, IME layout & auto-popup, Back action, launch recipe, arguments, and environment variables.

### On-Demand Rootless X11

Legacy X11 applications automatically launch rootless `Xwayland` via `xwayland-satellite`, complete with:

- **X11 Unicode / CJK IME** input from Android soft or hardware keyboards.
- **Android → X11 `XDND` drag-and-drop** for dragging files, images, and text into X11 apps such as WPS Office.

For the full list of implemented Wayland protocols, see [Architecture](./architecture.md).

---

## Input, Clipboard & Drag-and-Drop

### Touch, Virtual Trackpad & Captured Mouse

- **Direct touch & hardware cursor**: Default direct touch with touch-to-pointer fallback for desktop apps that do not handle touch directly, plus hardware-composited cursors, pipelined 120/144 Hz `dmabuf` presentation, and per-display peak refresh-rate requests (including Android 15+ / API 35+ ARR high-Hz voting).
- **Relative Trackpad mode** (**Settings → Touch & Trackpad**, opt-in): Turns the entire screen (including letterbox bars) into a laptop-style touchpad with physical-millimeter acceleration, 1-finger move/tap/double-tap-drag, 2-finger tap right-click, 2-finger scroll and pinch (with automatic `Ctrl+Wheel` fallback for apps without native pinch gesture support), and safe 3-finger tap middle-click (plus an optional 3-finger drag middle-click toggle).
- **Captured physical mouse**: Uses Android pointer capture for 1:1 raw relative deltas in 3D apps and games. Press **`Ctrl+Alt+G`** (customizable) at any time to release pointer capture.
- **Desktop peripherals**: Supports mouse side back/forward buttons and full numpad input (`NumLock`).

### Stylus & Pen Support

- Native **pressure**, **tilt**, **hover distance**, and **barrel buttons**, with hardware tablet cursor support and automatic pointer fallback.
- **Hardened palm rejection** with **2-finger pinch breakout**, so you can rest your palm while still pinching to zoom.
- **Pen / eraser switching** supporting standard tail eraser buttons as well as **OPPO / OnePlus Pencil double-tap**.

### IME, Keyboard Shortcuts, Modifier Rail, HUD & Back Navigation

- **Wayland CJK / Unicode IME**: Configure **Settings → On-Screen Keyboard** to either **Resize Window (Default)** (keeps text inputs visible in editors and terminals) or **Floating Overlay** (floats keyboard without resizing games or fullscreen apps), plus per-app auto-popup control.
- **Hardware Keyboard & Shortcuts** (**Settings → Hardware Keyboard & Shortcuts**, zero extra permissions):
  - Choose local **Physical Keyboard Input (Local / Desktop / XR)** mode (**Android IME Bridge (Default)** vs. **Direct Passthrough (Desktop / XR)**), and under **Android IME Bridge** optionally enable the single-screen **Android IME Window with Physical Keyboard** policy (**Hidden (Default)** / **Floating Button (Manual On-Demand)** / **Auto-Follow Text Input (Candidate Bar)**) so IMEs with compact hardware candidate bars (e.g., Xime, Gboard) can display candidates without blind typing.
  - Customize **Unlock Pointer** (default `Ctrl+Alt+G`), **Cycle External Windows** (default `Alt+Tab`, with `Shift` reverse cycling and safe presets such as ``Alt+` `` / `Ctrl+Alt+Tab`), **Toggle Start Menu** (default `Ctrl+Alt+Space`), and **Toggle Android IME** (default disabled; presets `Ctrl+Alt+K` / `I` / `O`) live across all open windows and external displays.
  - Remap 5 physical key slots (`CapsLock` → `Esc`/`Left Ctrl`/`Left Super`/disabled, `Right Alt` → `Left Super`/`Right Ctrl`/`Esc`, `Right Ctrl` → `Left Super`/`Right Alt`, `Esc` → `CapsLock`/`` ` ``, `` ` `` → `Esc`) before host shortcuts evaluate, with automatic `CapsLock` lock-bit handling and per-side modifier separation.
  - Built-in chord recorder detects OS/OEM shortcut hijacking in real time and offers one-tap safe preset chips; `onKeyPreIme()` recovers chords and remapped keys from Android IMEs without breaking CJK composition.
  - **Optional Oronix KeyBridge Companion APK (`today.honkai.oronix.keybridge`)**: Separate `~42 KB` (release), zero-permission (zero `INTERNET`, `canRetrieveWindowContent="false"`) companion APK ([`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) that reclaims OS-hijacked `Super/Win`, `Alt+Tab`, `Alt+F4`, and opt-in `Esc`/`Ctrl+Space` without adding Accessibility permission to the main APK.
- **Floating Modifier & MMB Rail + Soft-Keyboard Shortcut Routing** (**Settings → Touch & Trackpad**, off by default): Collapsible left- or right-edge pill providing `Ctrl`, `Shift`, `Alt`, `MMB` (with Blender Continuous Grab support), `Esc`, `Undo`, and a quick `Pad` toggle (tap = one-shot, hold = chord, long-press or double-tap = lock). Active `Ctrl`/`Alt`/`Super` also routes soft-keyboard text edits and `Backspace`/`Delete` (including line-start and Emoji surrogate pairs) as Linux evdev shortcuts across Wayland and X11 windows without breaking normal CJK/Shift typing. See [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md) for the full guide.
- **Performance HUD** (**Settings → Performance HUD**, off by default): Optional touch-passthrough capsule showing live GPU rendering mode and FPS.
- **Configurable Back Navigation** (**Settings → Window Back Action**, overridable per app): Always dismisses open popup menus first, then triggers your chosen action — **`Esc` (default)**, `XF86Back`, move window to background, double-back close, or ignore (prevents accidental edge swipes while drawing or gaming).

### Clipboard & Drag-and-Drop

- **Bidirectional clipboard**: Syncs plain UTF-8 text (up to **1 MiB**) and raster images (up to **16 MiB**) between Android and focused Linux windows.
- **Linux middle-click primary selection**: Works across Linux Wayland apps while staying strictly isolated from Android's system clipboard (and disabled for Box64 clients).
- **Android → Linux drag-and-drop**: Drag files, images, or text from Android apps in split-screen or freeform mode directly into Wayland and X11 Linux windows.
- **CLI clipboard (`wl-copy` / `wl-paste`)**: Disabled by default to prevent unfocused background processes from snooping your clipboard (opt in under **Settings → Rendering & Compatibility**; see [Security & Limitations](./security-and-limitations.md)).

---

## Audio, Virtual Gamepads & Desktop Portals

### Audio (PulseAudio → AAudio)

- Built-in PulseAudio TCP bridge feeding low-latency Android **AAudio** playback (down to **18–25 ms** on hardware MMAP streams, with safe latency floors for FastMixer and Bluetooth A2DP), automatic native sample-rate resampling, automatic stream reopen across output route switches, and ALSA-to-PulseAudio routing for ALSA-only apps.
- **3-state Audio Focus policies** (**Settings → Audio & Microphone**):
  - **Standard (Default)**: Soft-mutes on focus loss or calls, ducks on short notifications, and restores automatically.
  - **Duck Only (Never Mute)**: Lowers volume when other apps play or calls arrive; never mutes on focus loss.
  - **Ignore Audio Focus**: Mixes Linux audio freely with Android music or podcasts.
- **Headphone-unplug protection**: Disconnecting wired or Bluetooth headphones automatically soft-ramps Linux audio to mute without pausing guest playback clocks, and displays a one-tap **Restore Audio** notification.
- **Opt-in Microphone Capture (`oronix-source`)**: Disabled by default under **Settings → Audio & Microphone** (requires runtime `RECORD_AUDIO` permission). Fans out a single shared Android **AAudio** input stream across concurrent Linux recorders with anti-aliased resampling, incremental `peak_detect` metering, live PulseAudio hot-plug events, 3 selectable Android HAL presets (**Voice Communication**, **Standard Recording**, **Unprocessed/Raw**), live recording status in the service notification, and a one-tap **Disable Mic** kill-switch.

### Virtual Gamepad Bridge

- Exposes up to **16 connected USB, Bluetooth, or built-in handheld Android gamepads** into Linux guests as standard `/dev/input/event*` devices with live hotplug events, automatically filtering out OEM kernel `/dev/uinput` virtual injectors (such as `uinput-xiaomi`), touchscreen/alphabetic omni-injectors, and BLE HID keyboards while preserving non-rumble controllers and DualSense touchpads.
- Supports **Android 12+ dual-motor haptic rumble feedback** (single-motor fallback on Android 10–11), with deadzone, layout, and controller test controls under **Settings → Gamepad**.

### Portals & Android File Access

- Runs an on-demand `dbus-daemon` and minimal `xdg-desktop-portal` providing:
  - **`OpenURI` & `OpenFile`**: Opens links (`http`, `https`, `mailto`, `tel`) and zero-permission local home files (`file://` / `xdg-open`) in Android apps.
  - **`FileChooser` (Linux-native first)**: GTK, Qt, and Electron apps use their built-in Linux file dialogs by default, while pure-portal apps such as Zed launch in-container `zenity` or `kdialog` Wayland dialogs returning direct container paths. An opt-in **Android File Picker (SAF)** mode is also available under **Settings → File Dialogs** (automatically preferring Linux native while projecting or casting).
  - **`Settings`**: Syncs Android light/dark appearance preferences to Linux apps.
- **Android Files integration**: A built-in zero-permission document provider exposes each instance's home directory in Android's Files app and system pickers, enforcing symlink-escape checks and excluding `.ssh`.

---

## External Linux Desktop Window Managers (`X-Oronix-Desktop-WM`)

Alongside 1:1 rootless Android windows, any Linux instance can launch an external Linux desktop window manager (such as the reference scrolling WM [`wm/oronix-wm-niri/`](../wm/oronix-wm-niri/)) simply by installing a `.desktop` entry tagged with `X-Oronix-Desktop-WM=true`:

- **App-like launch & zero global toggles**: Regular apps continue opening 1:1 rootless fullscreen by default. Opening a desktop WM app from the instance app list (or a pinned Android home-screen shortcut) launches `DesktopHostActivity` over the per-instance `oronix-wm-v1` binary IPC socket (`/run/user/0/oronix-wm.sock`), hosting all windows of that instance while active and cleanly falling back to rootless mode when closed.
- **One-tap Store & Preset installation**: Install **Niri Desktop (`wm-niri`)** directly from **Package Store → Oronix Curated / Recommended** (prebuilt via `Era-Nova/oronix-packages` + `honkai.cachix.org`), or pick the **Starter Desktop** (`preset-starter`, now includes Niri Desktop) or standalone **Niri Desktop Workbench** (`preset-niri`) preset when creating or configuring an instance.
- **Full native host integration**: Shares Oronix's zero-copy GLES2/AHB compositor sink (`SurfaceSinkArbiter`), dual-sibling hardware cursor `SurfaceControl`, IME, KeyBridge shortcuts, clipboard, drag-and-drop, modifier rail, and gamepad passthrough.

---

## External Display Projection & Graphics Tablet Mode

Connect a USB-C / HDMI monitor or wireless presentation display and configure behavior under **Settings → External Display**:

- **Rootless external-display projection**: Renders Linux windows at the external monitor's native refresh rate with independent external display VSync, live resolution/scaling updates, automatic **`4K → 1080p Fit`** HWC scaling (plus **Native 1×**, **Native 2× (HiDPI)**, **1080p Fit**, and **720p Fit** presets), and seamless unplug handback to your phone screen.
- **DeX & Android Desktop cooperation**: Auto-yields to Samsung DeX and Android 15–16 native desktop mode by default, controlled by a 3-state mode preference (**Auto (Recommended)**, **Force Oronix Projection**, or **Native Multi-Window Desktop**).
- **Pure-black OLED touchpad controller**: Your phone acts as a full-screen OLED touchpad (with **Default OLED Dim Mode** to reduce burn-in), a landscape **left/right mirrorable vertical ExpressKeys rail**, and a **`Shift` / `Ctrl` / `Alt` / `Super` / `MMB`** modifier bar. Plugging in a physical mouse drives the external display's hardware cursor directly.
- **Graphics Tablet Mode** (for stylus tablets & pen-enabled phones):
  - **Hybrid** (finger trackpad + absolute stylus with palm rejection) or **Pen Only** lock (blocks single-finger and palm touches while keeping 2-finger zoom and pan).
  - **Aspect-ratio-locked active-area framing** so circles never stretch, **`100%` / `75%` / `50%`** active area scaling, **left-handed 180° flip**, and app-following tablet cursor or always-reticle hardware cursor modes.
- **External desktop controls**:
  - **4-edge macOS-style floating glass Dock** with an **All Apps** Start Menu launcher — toggleable via **`Ctrl+Alt+Space`** (customizable, works even with 0 open windows), supporting hardware-keyboard direct typing (including first-character CJK composition without popping the phone soft keyboard), highlighted first match with `Enter` / soft-keyboard Search to launch, and remap-aware `Esc` dismissal — plus a dark long-press menu and customizable **`Alt+Tab`** window cycling.
  - **Direct Passthrough (Desktop / XR)** for physical keyboards (configured under **Settings → Hardware Keyboard & Shortcuts** for single-screen/Desktop/XR and **Settings → External Display** for external displays) so hardware typing never triggers a phone keyboard bar, plus on-demand phone CJK IME that never resizes the external window.
  - Native Linux file dialogs appear directly on the external monitor.

---

## Aquicast Multi-Window & VR 1-to-N Streaming (Experimental)

Enable under **Settings → Aquicast (Experimental)** — **off by default** with zero background threads or encoder/EGL cost, and automatic encoder shutdown whenever 0 Linux windows are open.

### Multi-Window & VR 1-to-N Fan-Out

- **Shared hardware encoder**: Tracks up to **64 Wayland windows** and composites up to **4 active visible tiles** into a single shared hardware H.264 / HEVC stream.
- **Up to 4 concurrent Hyprland-style numbered workspaces (`WS 1..9`)**:
  - Every browser window acts as an independent numbered Niri workspace (**`1` `2` `3` `4`** always shown in the top bar, `5..9` shown dynamically, plus **`+WS`**) with its own filtered tab strip, independent `1|2` column layout, and `[WS N]` title.
  - Opening a second tab with the same URL, clicking **`+WS`**, or duplicating a tab automatically lands on the lowest unviewed workspace (empty, with a direct **Launch App** / **Move window here** panel) instead of mirroring Window 1; collaborative viewing is allowed with a peer-active dot indicator.
  - Move windows (together with their modal/file dialogs) across workspaces via tab **`→`** (or right-click), tear off to a fresh workspace via **`↗`**, or use **`Alt+Shift+1..9`** (switch WS) and **`Ctrl+Alt+Shift+1..9`** (move focused window). Empty workspaces automatically sleep `MediaCodec`/EGL for zero idle power, while exceeding 4 visible windows shows a per-column click-to-resume pill.
- **Adaptive resolution & thermal guardrail**: Dynamically sizes to your browser viewport up to **`2560×1440`** by default, or opt in to **4K (Active-Cooled XR)**, which automatically enforces a **`3840×2160@30fps`** thermal guardrail when `>= 3` tiles are visible simultaneously.

### Browser Interaction, Input & Launcher

- **Host-coordinated browser Pointer Lock**: Full relative pointer lock for 3D apps and games inside the browser; press **`Esc`** to release.
- **Per-window CJK IME routing**: Works across native Wayland windows and streamed X11 windows.
- **Drag-and-drop & clipboard**: Supports browser-to-Linux multi-file drag-and-drop (for both Wayland and X11 apps) and bidirectional text + raster image clipboard.
- **Workspace-attached file dialogs**: In-container `zenity` / `kdialog` file chooser dialogs automatically inherit their parent window's workspace rather than floating into another workspace.
- **Allowlisted GUI app launcher**: Start visible GUI apps from already-running instances directly from the browser (never cold-starts stopped instances or opens terminals; disabled over plain-HTTP LAN unless explicitly opted in).

### On-Demand Web Client, Transport & Safeguards

- **On-demand Web client**: Downloaded from [`Era-Nova/aquicast`](https://github.com/Era-Nova/aquicast) (protocol v1, SHA-256 verified, cached offline in app storage — zero web HTML is bundled inside the APK). Install, update, or remove the bundle under **Settings → Components & Extensions** (also linked directly from the status row in **Settings → Aquicast (Experimental)**).
- **Transport**: Uses low-latency **WebCodecs** over `127.0.0.1`, USB **`adb forward`**, or an opt-in HTTPS reverse proxy (e.g., Tailscale), and falls back automatically to **plain-HTTP fMP4 / MSE** for opt-in trusted LAN or USB tethering direct access (such as iPad or PC browsers without ADB).
- **Safeguards**: Displays a **Home status / LAN warning banner** and a persistent **foreground notification kill-switch** while active, and never preempts an active external display projection.

For network binding rules, threat model, and streaming limits, see [Security & Limitations — Aquicast Network Security](./security-and-limitations.md#aquicast-network-security).
