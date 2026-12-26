# Oronix (`wmdroid`) — Contributor & AI Agent Guide

Oronix (`today.honkai.oronix`, `arm64-v8a`, `minSdk=29`, `targetSdk=35`) runs unmodified Linux CLI/GUI (Wayland & rootless X11) apps on non-rooted Android without Termux, `proot`/`ptrace`, or a VM. Built **without Gradle** (Java 11 + C, zero AndroidX, zero bundled GPU drivers).

---

## 1. Overview & Architecture

```text
Android UI (Java 11, UiKit + FormBuilder — zero AndroidX/Compose)
  └─► LinuxService (foregroundServiceType="specialUse|microphone")
        ├─► TermServer / CastServer     (127.0.0.1 xterm.js PTY; Aquicast v1.3 multi-WS atlas)
        ├─► PulseServer / GamepadServer (libpabridge.so AAudio; libgpbridge.so virtual evdev)
        ├─► UsbServer / PortalBridge    (SOCK_SEQPACKET + UsbBridge OTG; per-instance D-Bus portal)
        ├─► XwaylandSupervisor          (xwayland-satellite + rootless X11 IME/clipboard/XDND)
        ├─► WaylandServer (libwlbridge.so → ASurfaceControl)
        │     └─ wl_shm | linux-dmabuf → Host Vulkan (Turnip/PanVK/SysVk) → AHardwareBuffer
        └─► PtyBridge (libptybridge.so) → execv libjanux.so (static-pie, zero libc/PT_INTERP/relocs)
              └─ seccomp-bpf + SIGSYS → Stage-0 Alpine + shared /nix + per-instance glibc rootfs
```

Source roots: `app/java/today/honkai/oronix/` (root anchors + domain packages), `app/jni/`, `janux/`, `wm/`, `app/i18n/`, `app/assets/`, `app/test/`, `tools/`.

---

## 2. Domain Maps (Read On Demand)

**Before editing any subsystem, read only the 1–2 affected `.agents/maps/<domain>.md` files.** Java subpackages below live under `app/java/today/honkai/oronix/`.

| Domain Map | Owned Areas | Read Before Editing |
| :--- | :--- | :--- |
| `.agents/maps/janux-runtime.md` | `janux/`, `app/jni/pty/` | seccomp/SIGSYS, procfs/mount/`:ro` binds, ELF preload, PTY spawn, Linux 4.9/5.x |
| `.agents/maps/wayland-compositor.md` | `app/jni/wayland/`, `WaylandServer` | `libwlbridge.so`, `g_lock`, Mailbox/vsync/`wp_presentation`, XKB/cursor, `wl_wm_ipc` |
| `.agents/maps/gpu-drivers.md` | `app/jni/gpu/`, `gpu/` | Host Vulkan (Turnip/PanVK/SysVk), `zinkkopper`/`vgbm`/`hwstub`, `/run/oronix/gpu:ro` |
| `.agents/maps/display-desktop-cast.md` | `display/`, `desktop/`, `wm/` | `WaylandActivity`, external display, HUD, sink arbiter, `oronix-wm-niri`, Aquicast |
| `.agents/maps/input-ime-keybridge.md` | `input/` | Touch/trackpad/stylus, IME modes & soft-mod routing, modifier rail, `KeyBridge` |
| `.agents/maps/audio-gamepad-usb.md` | `app/jni/audio/`, `app/jni/gamepad/`, `usb/` | PulseAudio↔AAudio playback & mic hub, virtual evdev, `UsbServer`/`UsbBridge`/OTG |
| `.agents/maps/portal-x11-clipboard.md` | `portal/`, `x11/` | D-Bus portal (`OpenURI`/`FileChooser`), Documents/Clip providers, X11 clipboard/XDND |
| `.agents/maps/nix-distro-store-templates.md` | `distro/`, `store/`, `template/` | Instances, managed bases, shared `/nix`, Flake prefetch, Store, presets, backup |
| `.agents/maps/service-terminal-reliability.md` | `core/`, `platform/`, `LinuxService` | Session lifecycle, `TermServer`/terminals, WakeLock, OEM/phantom reliability, doctor |
| `.agents/maps/ui-settings-i18n.md` | `ui/`, `app/i18n/` | `UiKit`/`FormBuilder`, Global & Instance Settings, `SettingsSearchLogic`, i18n |
| `.agents/maps/updates-security-release.md` | `.github/`, Manifest, ProGuard | 3-tier updates, verified APK installer, GitHub PAT/mirrors, `release-manifest.json` |
| `.agents/maps/build-testing-ci.md` | `Makefile`, `tools/`, `app/test/` | No-Gradle build, R8/DEX checks, host C/Java/Janux tests, CI matrix, asset sync |

---

## 3. Non-Negotiable Global Invariants

### Static Architecture Gates (`tools/check-arch.sh`)

All 8 gates run in `make test-java` and must pass:

1. **Package consistency & zero wildcards**: `.java` `package` matches directory; `today.honkai.oronix...*` wildcards are forbidden in `app/java/` and `app/test/`.
2. **Root anchor pinning**: 6 Manifest (`OronixApp`, `MainActivity`, `ShortcutLaunchActivity`, `OronixDocumentsProvider`, `OronixClipProvider`, `LinuxService`) and 4 JNI (`WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer`) anchors stay in `today.honkai.oronix`.
3. **`core/` boundary**: `core/` never references `ui`, `store`, `template`, `gpu`, `portal`, `x11`, `desktop`, or `usb`.
4. **`store/` isolation**: `core`, `distro`, `gpu`, `display`, `input`, `x11`, `portal`, `platform`, `desktop`, and `usb` never reference `store/`.
5. **Pure-JVM boundary**: every class in `PURE_JVM_FILES` (`tools/check-arch.sh`, mirrored in `Makefile`) has zero `android.*` refs and runs on host JDK 11+ (`main()` tests, no JUnit).
6. **Zero AndroidX & legacy widgets**: no `androidx.*`, `AlertDialog`, or `Spinner` under `app/java/`; use `UiKit`/`FormBuilder` (`--release 11 -Xlint:deprecation`).
7. **Manifest hygiene**: `app/AndroidManifest.xml` (and APK) declare zero `BIND_ACCESSIBILITY_SERVICE`/`AccessibilityService` and zero USB permissions; companions stay separate.
8. **Agent docs gate (`tools/check-agents.py`)**: enforces budgets, anti-prose-wall limits, path & 1:1 map index liveness, and top-level module ownership.

### Lock Ordering, Threading & Native `.so` Baselines

- **`SharedNixStore.NIX_LOCK`**: serializes `<filesDir>/nix`. Never nest `GUEST_GPU_LOCK`, `HOST_TURNIP_LOCK`, or `HOST_SYSVK_LOCK` inside `NIX_LOCK`; keep `WaylandServer.class` → `HOST_SYSVK_LOCK` acyclic; run HTTP prefetch outside `NIX_LOCK`.
- **Wayland `g_lock`**: never hold `g_lock` in `libwlbridge.so` across GPU, Binder, or blocking calls (`g_lifecycle_lock` serializes lifecycle; `g_vk_err_lock` & `g_wl_log_lock` are leaf mutexes).
- **JNI lazy loading & UI thread**: `WaylandServer`, `PulseServer`, and `GamepadServer` lazy-load `.so`s via static holders so `MainActivity` cold start maps zero bridges. Keep I/O, `/proc`, logcat, probes, and Nix off the UI thread (`AsyncActionRunner`).
- **16 KB alignment (`Makefile` `android-bins`)**: all 8 `arm64-v8a` `.so` libs (`libjanux`, `libptybridge`, `libpabridge`, `libwlbridge`, `libgpbridge`, `libzinkkopper`, `libvgbm`, `libhardware`) require `-Wl,-z,max-page-size=16384`.
- **Standalone & shim ELF checks**: `libjanux.so` has 0 `R_AARCH64_*` relocs & 0 `PT_INTERP`; `libzinkkopper.so` & `libvgbm.so` have 0 `DT_NEEDED` & 0 Android/RELR relocs (`libvgbm.so`: 0 internal `JUMP_SLOT`/`GLOB_DAT`).
- **Compositor & stub ELF checks**: `libwlbridge.so` has 0 static `DT_NEEDED` on `libEGL`/`libGLESv2`/`libvulkan`; `libhardware.so` exports unversioned `hw_get_module` + `call_once` with 0 `VERDEF`.
- **Platform & doc hygiene**: Nix uses `--max-jobs 0` (never `--max-jobs 1` + `--option fallback true`); no Gradle or bundled GPU `.so`s; never hardcode drifting test/file counts in docs (point to `tools/check-arch.sh` and `Makefile`).

---

## 4. Common Commands & CI Pitfalls

```bash
# Compile & validate modular i18n tables (JDK 11+)
make i18n

# Static architecture & agent-doc gate (8 gates)
./tools/check-arch.sh

# Pure-JVM Java unit tests (check-arch.sh + i18n + all test classes in Makefile)
make test-java

# Host C bridge tests (Wayland, GPU shims, audio, PTY, gamepad)
make test-jni

# Host janux build + C regression suite (SUITE=fs|proc|sig|sysv|execmod|android|vinput|vusb|mount|robind)
make test-janux
make -C janux test SUITE=fs

# Full host test suite (test-janux + test-jni + test-java)
make test

# Python tool tests & offline fallback asset sync
python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py -v
make sync-assets

# Build arm64-v8a .so libs & sign APK (BUILD_TYPE=release uses R8 + DEX checks)
make android-bins
make apk
make apk BUILD_TYPE=debug
```

### Ubuntu CI `_FORTIFY_SOURCE=3` & ARM64 glibc `-Werror` Pitfalls

Host C tests (`janux/test/` uses `-O2 -Wall -Wextra -Werror`) face stricter Ubuntu glibc headers than NixOS GCC:

- **Check `warn_unused_result`**: `(void)read(...)`, `(void)write(...)`, `(void)chdir(...)`, `(void)ftruncate(...)`, `(void)chown(...)`, and `(void)getcwd(...)` fail `-Werror=unused-result` under `_FORTIFY_SOURCE=3`. Always inspect return values.
- **No literal `NULL` for `__nonnull` wrappers**: `utimensat(fd, NULL, ts, 0)` fails `-Werror=nonnull` on Ubuntu ARM64 glibc; use `futimens(fd, ts)` or `syscall(SYS_utimensat, fd, (const char *)NULL, ts, 0)`.
- **Local CI smoke-compile**: run `cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror -Ijanux/test <file.c> -o /tmp/check && rm -f /tmp/check`; on CI failure check both `build` and `test-janux-arm64` in `.github/workflows/ci.yml`.

---

## 5. UI, Release, CHANGELOG & Doc-Sync Rules

### LSPosed-Style Settings & UI

- **Strict App vs. Instance scope**: Android permissions live only in Global Settings (`SECTION_PERMISSIONS`), never in `InstanceSettingsActivity`. Avoid duplicate menu entries; screens with >5 actions use `OronixActivity` + `FormBuilder` instant-save cards preserving scroll.
- **Restrained presentation**: omit decorative leading row icons; keep cards focused (2–6 rows); use `null` or 1-line subtitles when a right-hand summary suffices; wrap multi-chip/hero rows with `UiKit.flowRow()` (`UiKit.FlowLayout`) + `ChipLinearLayout`.

### Release Workflow: RC (`vX.Y.Z-rcN`) vs. Formal (`vX.Y.Z`)

- **3 version files + monotonic `versionCode`**: bump `android:versionCode` (+1 per RC and +1 on final release) and set `versionName` in `app/AndroidManifest.xml`, `app/java/today/honkai/oronix/core/MirrorLogic.java` (`DEFAULT_USER_AGENT`), and `app/java/today/honkai/oronix/ui/OronixActivity.java` (`FALLBACK_VERSION`).
- **RC (`vX.Y.Z-rcN`)**: target the *next* version; never rename `## Unreleased` or add `## vX.Y.Z-rcN` in `CHANGELOG.md`; tag publishes GitHub prerelease + Telegram dev Debug APK.
- **Formal (`vX.Y.Z`)**: promote `## Unreleased` in `CHANGELOG.md` to `## vX.Y.Z (YYYY-MM-DD)`, optionally run `make sync-assets`, then tag & push → GitHub Latest + `release-manifest.json` + `release-meta` + Telegram formal & dev notices.

### 2-Level `CHANGELOG.md` `## Unreleased` Rule

Append bilingual (`### 中文` / `### English`) 2-level entries under `## Unreleased` in `CHANGELOG.md` for notable user-facing changes (never rewrite past `## v*` entries or add RC headings):

```markdown
- 概括内容（简短摘要，不堆砌类名与符号列表）
  - 细节 1
```

Keep top-level bullets short: `.github/workflows/release.yml` and Telegram webhooks strip indented sub-bullets and publish only top-level summaries.

### Settings, i18n & Agent-Doc Sync

- **Settings & user docs**: when changing settings, sync `SettingsSearchLogic` (+ `SettingsSearchLogicTest`), `MainActivity.openSettingsSearchTarget()`, `app/i18n/en/` & `app/i18n/zh-CN/` (`make i18n`), and paired EN + `docs/zh-CN/` files under `docs/`.
- **Pure-JVM registration**: register every new pure-JVM `*Logic` class in both `tools/check-arch.sh` and `Makefile`.
- **Agent-doc maintenance**: put subsystem details and pitfalls in the owning `.agents/maps/<domain>.md` — **never** append feature logs to root `AGENTS.md`. Claim any new top-level module directory in a map's `<!-- owns: ... -->` header and run `./tools/check-arch.sh`.

---

## 6. External Companion Repositories

| Repository | Role |
| :--- | :--- |
| `Era-Nova/oronix-gpu` | Oronix Driver Spec v1 packs (Turnip, PanVK universal & Kirin 990), ECDSA P-256 signed `catalog/v2/index.json` & `rules-seed.json`. |
| `Era-Nova/oronix-packages` | Managed `bases.{desktop,cli}`, zero-compile glue packages, `app-recipes.json`, presets, Store seeds, legacy `updates-v1.json`. |
| `Era-Nova/oronix-keyboard` | Zero-network, zero-permission `Oronix KeyBridge` companion APK (`today.honkai.oronix.keybridge`, Binder IPC v1, same cert). |
| `Era-Nova/oronix-usbbridge` | Zero-network `Oronix UsbBridge` companion APK (`today.honkai.oronix.usbbridge`, Binder IPC v1, policy ceiling) + Linux CLIs. |
| `qrzbing/nur-packages` | Built-in NUR Flake package source paired with Honkai Attic binary cache (`NixStoreLogic.QRZ_NUR_SOURCE_ID`). |
| `Era-Nova/aquicast` | Aquicast v1.x wire protocol spec, golden vectors, and SHA-256-verified on-demand WebCodecs/fMP4 Web client (`web-v1.json`). |
