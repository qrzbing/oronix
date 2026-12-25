# `oronix-wm-niri`

Official minimal reference external desktop window manager for Oronix (`oronix-wm-v1`).
Implements a Niri-inspired horizontal scrolling column workbench in a single pure C99 file (`libc` + `libm` only, zero external dependencies, zero `recvmsg`/`sendmsg` on the hot path).

## Build & Test

```sh
make -C wm/oronix-wm-niri test
```

## Install via Nix Flake

```sh
nix build ./wm/oronix-wm-niri
# or install into an Oronix instance profile:
nix profile install ./wm/oronix-wm-niri
```

Run directly against a custom socket (defaults to `$ORONIX_WM_SOCKET` or `/run/user/0/oronix-wm.sock`):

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
