# `oronix-wm-niri`

Official minimal reference external desktop window manager for Oronix (`oronix-wm-v1`).
Implements a Niri-inspired horizontal scrolling column workbench in a single pure C99 file (`libc` + `libm` only, zero external dependencies, zero `recvmsg`/`sendmsg` on the hot path).

## Build & Test

```sh
make -C wm/oronix-wm-niri test
```

## Install via Oronix Store / Presets or Nix Flake

For end users on Android, install **Niri Desktop (`wm-niri`)** directly from **Package Store → Recommended / Oronix Curated** (prebuilt via `Era-Nova/oronix-packages` + `honkai.cachix.org`), or pick the **Starter Desktop** (`preset-starter`) or standalone **Niri Desktop Workbench** (`preset-niri`) preset.

To build/install directly from source with Nix:

```sh
nix build ./wm/oronix-wm-niri
# or install into an Oronix instance profile:
nix profile install ./wm/oronix-wm-niri
```

`make install` / `nix profile install` installs:
- `bin/oronix-wm-niri`
- `share/applications/oronix-wm-niri.desktop` (with `X-Oronix-Desktop-WM=true`)
- `share/icons/hicolor/scalable/apps/oronix-wm-niri.svg`

Oronix discovers any `.desktop` entry with `X-Oronix-Desktop-WM=true` as a launchable Desktop app inside the instance's app list (and lets you pin it to your Android home screen). Everyday apps keep opening in 1:1 Rootless fullscreen unless a Desktop app is open.

For manual socket debugging, create `~/.local/share/applications/manual-wm.desktop` with `Exec=manual` and `X-Oronix-Desktop-WM=true`, launch it from Oronix, and run your WM in a terminal:

```sh
oronix-wm-niri --socket /run/user/0/oronix-wm.sock
```

## Gestures & Top Bar

| Input | Action |
| :--- | :--- |
| Top-left `+` pill (or empty-desktop center pill) | Open Oronix App Launcher |
| Tap any center window capsule | Focus & scroll to that column |
| 1-finger horizontal drag on top bar | Scrub/scroll strip with velocity-aware snap |
| 3-finger horizontal swipe anywhere | Scrub/scroll strip with velocity-aware snap |
| Right pills (left → right) | Cycle column width (`0.85 → 0.50 → 1.00`), Close focused window, Exit to Rootless |
| Tap an unfocused visible column | Focus & scroll to that column |
| `Super` + scroll wheel (or horizontal scroll outside window) | Smoothly scroll strip |
| Android Back | Dismiss popups + send `Esc` to focused window (opens launcher if empty) |

## Keyboard Shortcuts

| Shortcut | Action |
| :--- | :--- |
| `Super + H` / `Super + Left` | Focus previous column |
| `Super + L` / `Super + Right` | Focus next column |
| `Alt + Tab` / `Alt + Shift + Tab` | Cycle next / previous column |
| `Super + R` | Cycle focused column width (`0.85 → 0.50 → 1.00`) |
| `Super + Q` | Close focused window |
| `Super + Space` / `Super + D` | Open Oronix App Launcher |
| `Super + Shift + E` | Exit Desktop Mode |

## Fork & Customize

`wm/oronix-wm-niri/` is self-contained (`oronix_wm_niri.c`, `oronix_wm_proto.h`, `Makefile`, `flake.nix`).
To build your own Oronix desktop WM, copy this directory, tweak the palette (`COL_*`), spring frequency (`SPRING_OMEGA`), layout in `recompute_layout()` / `submit_scene()`, and point Oronix Desktop Mode at your binary.
