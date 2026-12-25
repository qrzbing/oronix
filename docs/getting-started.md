[← README](../README.md) | English | [简体中文](zh-CN/getting-started.md)

# Getting Started with Oronix

Oronix lets you run unmodified Linux CLI and GUI applications (Wayland and rootless X11) on non-rooted Android devices using an in-process Linux runtime (`janux`) and a shared multi-instance Nix environment — with no Termux, `proot`, or virtual machine required.

---

## Requirements & Downloads

- **Supported devices**: Android 10+ (`minSdk=29`, `targetSdk=35`), native **`arm64-v8a`** (uses Android `ASurfaceControl` for software and hardware-accelerated Linux window presentation; `x86_64` devices and ARM-translated `x86_64` emulators are not supported).
- **Downloads**: Prebuilt APKs are published on [GitHub Releases](https://github.com/qrzbing/oronix/releases), including both tagged releases and rolling `prerelease` builds:
  - **`oronix-v*.apk` (`release`, ~1.4 MB)**: Compact, stripped production build for daily use. Ships with zero bundled third-party GPU drivers and zero Accessibility permissions.
  - **`oronix-v*-debug.apk`**: Same-signature build containing unstripped native symbols for crash investigation and bug reports (can be installed directly over a release build without losing data).
  - **`oronix-keybridge-v*.apk` *(Optional, ~50 KB release)* & `-debug.apk`**: Separate, zero-permission (zero `INTERNET`) Accessibility companion APK signed with the same release key for reclaiming OEM-hijacked physical keyboard shortcuts (`Super/Win`, `Alt+Tab`, `Alt+F4`, etc.) on tablets — see [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md). (Rolling pre-releases publish matching `oronix-prerelease*.apk` and `oronix-keybridge-prerelease*.apk` assets.)
- **App language**: Oronix ships with **English** and **Simplified Chinese**. Switch anytime under **Settings → App Language** (`English`, `Simplified Chinese`, or `Follow System`) — this changes only the Android UI and leaves your guest Linux locale (`LANG`) untouched. Community translations are welcome; see [app/i18n/README.md](../app/i18n/README.md).

---

## First-Run Quick Start & Official Presets

On first launch, Oronix presents the **Quick Start** screen with **4 scenario cards** so you can spin up a ready-to-use Linux workspace in one tap, or open **Official Presets** to pick a curated bundle or start from **Minimal Default**.

Once packages are installed, Oronix automatically scans `.desktop` entries into launchable app cards inside each instance, and you can pin any Linux app directly to your Android home screen as a shortcut.

### Official One-Click Presets

Official presets are served from [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages). Oronix bundles an offline catalog seed with **size-tier hints** (`Light`, `Medium`, `Large`), refreshes the catalog automatically in the background using HTTP `ETag`, and runs straight-through binary-cache installs. You can create a new instance from a preset or incrementally apply a preset to an existing instance without removing existing packages; package-dependent preset shortcuts and app overrides are applied only after package installation succeeds, so cancelling or hitting a network error never leaves broken launchers behind.

| Preset | Size | What It Includes |
| :--- | :--- | :--- |
| **Starter Desktop (`preset-starter`)** | Light | All-FOSS starter bundle: Kitty GPU terminal, PDF Arranger, GNOME Text Editor, `zenity` native Linux file dialogs, `htop`/`fastfetch`, Oronix Doctor diagnostics, and a one-tap `vkcube` Vulkan test (Zink enabled). |
| **KDE File Manager Suite** (KDE Desktop) | Medium | Dolphin file manager, `kdialog` native Linux file dialogs, default MIME associations, thumbnails/KIO plugins, and Breeze icons. |
| **GPU Benchmark Demo** | Light | `vkmark`, `glmark2`, `mesa-demos`, `vulkan-tools`, and Oronix Doctor with Zink enabled plus one-tap Vulkan/EGL info and 1080p benchmark launchers. |
| **Blender + Krita Creative Suite** | Large | Blender, Krita, and Breeze icons with Zink enabled plus landscape and manual-IME presets tailored for stylus and touch workflows. |
| **VSCodium + Zed Dev Workspace** | Large | VSCodium, Zed Editor, Git, `ripgrep`, `fd`, `foot` terminal, and `zenity` native file dialogs with an unprivileged `dev` user, Zink, and browser/Electron sandbox compatibility. |
| **Local Vulkan AI (`llama-cpp-vulkan`)** | Medium | `llama.cpp` (Vulkan backend), `vulkan-tools`, and `curl` with Zink enabled plus one-tap Vulkan AI device inspector and Llama.cpp WebUI launchers. |
| **WPS Office Suite** (WPS Office 365) | Large | WPS Office 365 (from built-in `qrzbing/nur-packages`, requires unfree opt-in) and metric-compatible Office fonts (Carlito, Caladea, Liberation, DejaVu) with an unprivileged `office` user and sandbox compatibility. |
| **Windows Apps (Box64 + Wine · Experimental)** | Large | ARM64-only preset with Box64, x86_64 Wine WoW64 (Wayland driver), DXVK, an unprivileged `wine` user, Zink/Turnip acceleration, and `.exe` / `winecfg` / Explorer / DXVK helpers. Requires Qualcomm Adreno with Turnip/Zink (see [GPU Acceleration](./gpu-acceleration.md#experimental-arm64-windows-apps-box64--wine--dxvk)). |
| **Minimal Default** | Light | Pure Nix graphical runtime base with no extra apps installed — add only the packages you want from the Store or terminal. |

---

## Android 12+ Phantom Process Limit & Battery Survival

Starting with **Android 12**, Android enforces a global cap of 32 background child processes (`max_phantom_processes=32`). Linux processes spawned inside Oronix count toward this limit, so parallel builds, multi-process apps (browsers, IDEs, compilers), or multiple running instances may be terminated abruptly with `SIGKILL` (`rc=137`).

### Built-In Reliability Dashboard & Triage

Open **Settings → Android 12+ Phantom Process Limit** (titled **Background & Process Restrictions** on Android 10–11, and inspect active processes via **Settings → Service Status**) for built-in survival tools:

- **Phantom process monitor**: Detects whether Android's 32-process restriction is currently active following AOSP precedence (`Settings.Global` ADB override → Android 14+ Developer Options `persist.sys.fflag.override.settings_enable_monitor_phantom_procs` → default active).
- **Live & peak child process counter**: Tracks running Linux child processes in real time (showing `/ 32` and warning thresholds while the cap is enforced, or an uncapped count once disabled / on Android 10–11).
- **`rc=137` root-cause triage**: When a session is killed with exit code `137`, Oronix filters out WebView isolated-process exits and diagnoses whether the cause was the 32-process phantom limit, low memory (`lmkd` OOM), or OEM background battery termination (including Honor MagicOS / Huawei EMUI `iAware`), surfacing targeted survival guidance and copyable **API-matched ADB commands**.
- **One-tap battery optimization whitelist**: Opens system settings via **Settings → Battery Optimization** (or from inside the restrictions screen) to set Oronix to **Unrestricted**.
- **Keep CPU awake (`PARTIAL_WAKE_LOCK`)**: Opt-in toggle (off by default) that keeps the CPU running while the screen is off for long AI inference or compilation tasks.
- **Device health**: Live **free RAM** and **Android 10+ thermal health** indicators to spot memory pressure or throttling early.

### Recommended Fixes

1. **Disable the phantom process limit (Android 12L / 13+ on-device)**:
   - Unlock **Developer Options** (tap *Build number* 7 times in Android Settings → About phone) and enable **Disable child process restrictions**.
2. **Disable the phantom process limit via ADB (all Android 12+ devices, including Android 12 / API 31)**:
   ```bash
   adb shell "settings put global settings_enable_monitor_phantom_procs false"
   ```
3. **Exclude Oronix from Doze & battery optimization**:
   - Tap **Settings → Battery Optimization** (or the battery whitelist shortcut inside **Settings → Android 12+ Phantom Process Limit**), or run via ADB:
     ```bash
     adb shell dumpsys deviceidle whitelist +today.honkai.oronix
     ```
   - On aggressive OEM ROMs (HyperOS/MIUI, ColorOS, OriginOS), also enable background activity / autostart and set battery usage to *Unrestricted* / *No restrictions* for long-running sessions.

---

## Managing Instances, Nix Store & Mirrors

### Shared `/nix` Store & Guest Environment

- **Shared store, isolated instances**: Every Nix instance shares a single host `/nix` store so common dependencies are downloaded once, while maintaining isolated per-instance profiles (`/nix/var/nix/profiles/oronix/<id>/profile`) and GC roots (`/nix/var/nix/gcroots/oronix/<id>/`). Deleting or resetting one instance never breaks others.
- **Glibc runtime base & declarative config**: New instances bootstrap from a minimal Alpine 3.21.3 + Nix 2.23.3 stage-0 environment into a per-instance glibc graphical base (`/etc/oronix/flake/flake.nix`, powered by `oronix-packages.lib.mkInstance`) with `en_US.UTF-8` as the default guest locale (configurable under **Settings → Guest Locale (LANG)**; falls back to `C.UTF-8` during bootstrap), automatic Android timezone sync, `GSETTINGS_BACKEND=keyfile` (persisting GTK settings without `dconf-service`), `GTK_A11Y=none`, and idempotent first-run `~/.config/user-dirs.dirs` setup. Guest OS identity (`/etc/os-release`), `/usr/bin/ldd`, and `/bin/sh` are aligned to the Nix glibc runtime so tools like VS Code, Zed, `rustup`, `uv`, and `detect-libc` detect glibc instead of Alpine/musl.
- **Runtime user**: Run as default `fake-root` (`/root`) or create a per-instance unprivileged user (`/home/<username>`, recommended for desktop apps and development tools).
- **AppImage support**: `APPIMAGE_EXTRACT_AND_RUN=1` is exported by default so Type-2 AppImages run without kernel FUSE (you can override this in your shell, `local.nix`, or per-app environment).

### Declarative Instance & Per-App Configuration (`local.nix`)

Open **Instance Menu → Edit Config Files** (or tap the `local.nix` link inside any app's **Display & Launch Settings**) to edit `/etc/oronix/flake/local.nix` and tap **Apply Config** directly in the editor (rebuilds only the tiny `#config` derivation in under a second when packages haven't changed):

```nix
{ pkgs, lib, ... }:
{
  # Instance-wide environment variables (set to null to unset)
  env = {
    EDITOR = "nvim";
    NO_AT_BRIDGE = null;
  };

  # Extra POSIX shell snippet sourced by login shells
  shellInit = ''
    alias ll='ls -la'
  '';

  # Per-app overrides (keyed by binary name like "firefox", or .desktop key)
  apps.firefox = {
    env = { MOZ_USE_XINPUT2 = "1"; GSK_RENDERER = null; };
    extraArgs = [ "--new-instance" ];
    workDir = "/home/user/Projects";
    preExec = ''mkdir -p "$HOME/Downloads"'';
  };
}
```

- **Priority order**: Built-in Oronix recipes → `local.nix` `apps.<name>` (`execBase` then `.desktop` key) → Android UI per-app **Display & Launch Settings** (UI `Environment Variables` also supports `!KEY` or `unset KEY` to unset inherited variables).
- **Terminal parity**: Run `oronix-run <cmd> [args...]` from any terminal to apply the same `local.nix` `apps.<name>` environment, working directory, `preExec`, and `extraArgs`.
- **Update config defaults anytime**: Run **Instance Menu → Update Oronix Config (`oronix-packages`)** to pull the latest upstream `oronix-packages` module defaults (using configured GitHub mirrors) without reinstalling the instance or overwriting your `local.nix`.

### Graphical Package Store & Mirrors

- **Sources**: Supports the built-in **`nixos-unstable`** channel (pinned to a single revision and updated only when you trigger a refresh) as well as custom Flake and NUR repositories.
- **Zero-wait curated catalog**: Opens immediately to a **6-category curated catalog** (*Recommended*, *Browser & Office*, *Development*, *Creative & Media*, *Terminal & Tools*, *Oronix Curated*) backed by a bundled offline seed with background `ETag` updates.
- **Direct-by-attr probe & install**: Install any known package attribute directly without waiting to download the full 100k+ `nixpkgs` index.
- **Lightweight prebuilt indexes & GitHub Flake mirror prefetch**: Built-in **Oronix Packages** and **[`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages)** ship lightweight prebuilt indexes with automatic GitHub mirror failover. In addition, `github:` Flake source refreshes and Guest GPU driver Flake installs prefetch archive tarballs via configured GitHub mirrors into shared `/nix/store` before local evaluation (falling back automatically to direct `nix` fetches with relaxed 15 s / 30 s timeouts).
- **Custom GitHub Access Token (avoiding API rate limits)**: If shared IPs, proxies, or frequent `nix flake` operations trigger GitHub's 60 req/hr unauthenticated rate limit (HTTP 403/429), open **Settings → Network & Proxy → GitHub Access Token** and enter a read-only Personal Access Token (a classic PAT with zero scopes or a fine-grained PAT with Public Repositories read-only access is sufficient) to raise the limit to **5,000 req/hr**. Oronix syncs the token to `/etc/nix/oronix-access-tokens.conf` (`0600`) for all Nix commands, attaches it only on direct first-party GitHub HTTPS requests (never to mirrors), and lets you verify remaining quota on demand via **Verify Token & Rate Limit**.
- **Batch updates & rollback**: Tap **Update All (N)** on the **Installed** tab to apply forward upgrades across installed packages in one pass. Per-source and per-package version rollback let you revert cleanly if an update misbehaves.
- **Mirrors & binary caches**: Choose from built-in mirror presets (**NJU**, **CERNET**, **TUNA**, **BFSU**, **USTC**, **Official** `cache.nixos.org`, or a custom mirror URL) with automatic **3-tier domestic cache fallback** (`primary → backup CN mirror → cache.nixos.org`), plus support for extra binary caches (**Attic** / **Cachix**).
- **Zero-compile default**: Package installs run `nix build --dry-run` to check cache availability and install with `--max-jobs 0` (binary cache only, avoiding accidental on-phone C/C++ builds). Unfree packages and local builds require explicit opt-in.

### Storage, SSH, Terminal & Diagnostics

- **Storage breakdown & GC**: View per-instance private storage alongside shared `/nix` store usage in **Settings → Storage & Cache** (and inside each instance), with guided garbage-collection (`nix-collect-garbage -d`) reclaim prompts after uninstalling packages or removing instances.
- **Shared SSH keys**: Enable the per-instance **Mount shared `~/.ssh`** toggle to share a single host-private SSH key directory across selected instances. This directory is excluded from Android backups and Android Files / SAF sharing.
- **Offline terminal**: Built-in `xterm.js` terminal runs completely offline over loopback for fast shell access alongside native Linux terminal emulators (`kitty`, `foot`, etc.).
- **Logs & redacted diagnostics**: View centralized app, Wayland (backed by an in-process `OronixWL` native log ring on OEM ROMs that suppress `logcat`), audio, and runtime logs in **Settings → View All Logs**, or use **one-tap copy / export (`.txt`) / upload (`OX-XXXXXX`)** for a redacted diagnostics report (including runtime ABI and GPU variant warnings) that automatically strips passwords, tokens, proxy URLs, and usernames before you attach it to an issue.

---

## Companion Repositories

Oronix keeps the APK minimal (~1.4 MB) by sourcing optional presets, drivers, extra packages, and the Aquicast web frontend from companion repositories:

| Repository | Purpose |
| :--- | :--- |
| [`qrzbing/oronix-packages`](https://github.com/qrzbing/oronix-packages) | Declarative `lib.mkInstance` runtime & config module, official one-click instance presets, SHA-256-verified Host/Guest GPU driver catalog (Turnip & PanVK) & Flake outputs, curated Store catalog, and zero-compile Oronix glue packages. |
| [`qrzbing/nur-packages`](https://github.com/qrzbing/nur-packages) | Built-in NUR Flake package source (including WPS Office 365) with prebuilt lightweight index and binary cache. |
| [`qrzbing/aquicast`](https://github.com/qrzbing/aquicast) | Aquicast v1 protocol specification and on-demand, SHA-256-verified Web client for multi-window and VR browser streaming. |

---

## Next Steps

- **Qualcomm Adreno or supported Mali device?** Follow [GPU Acceleration (Adreno & Experimental Mali)](./gpu-acceleration.md) to unlock hardware Vulkan 1.4 and OpenGL 4.6 / GLES 3.2.
- **Explore windowing, stylus, external monitors & VR streaming**: See [Desktop, External Display & Aquicast Streaming](./desktop-and-casting.md).
- **Customize shortcuts, soft-keyboard modifier chords, or install KeyBridge**: See [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md).
- **Review security trade-offs & limits**: Read [Security & Limitations](./security-and-limitations.md).
- **Compare with `nix-on-droid`, Termux, and AVF**: Read [How Oronix Compares](./comparison.md).
- **Want to run `janux` standalone on Linux or inspect internals?** See [janux/README.md](../janux/README.md), [Architecture](./architecture.md), and [AGENTS.md](../AGENTS.md).
