# Oronix (`wmdroid`) — Contributor & AI Agent Guide

Oronix (`today.honkai.oronix`, `arm64-v8a`, `minSdk=29`, `targetSdk=35`) runs unmodified Linux CLI/GUI (Wayland & rootless X11) applications on non-rooted Android without Termux, `proot`/`ptrace`, or a VM. It is built **without Gradle** (~1.4 MB release APK, pure Java 11 + C, zero AndroidX, zero bundled third-party GPU drivers).

---

## 1. Repository Layout & Cross-Layer Architecture

```text
Android UI (Java 11, UiKit + FormBuilder, no AndroidX/Compose)
  └─► LinuxService (foregroundServiceType="specialUse|microphone")
        ├─► TermServer         (127.0.0.1 HTTP/WS xterm.js PTY bridge; 128-bit token + Origin check)
        ├─► CastServer         (experimental Aquicast v1.3: 127.0.0.1 / opt-in LAN HTTP/WS + Hyprland-style numbered multi-workspaces + 1-to-N zero-copy VR/Niri MediaCodec atlas + pointer-lock + on-demand Web client + allowlisted launcher)
        ├─► PulseServer        (libpabridge.so: PulseAudio TCP v21 + 256-byte 0600 cookie ↔ AAudio playback + opt-in mic capture)
        ├─► GamepadServer      (libgpbridge.so: virtual /dev/input/event* + uevent + FF_RUMBLE)
        ├─► PortalBridge       (per-instance dbus-daemon + xdg-desktop-portal: OpenURI/FileChooser/Settings)
        ├─► XwaylandSupervisor (xwayland-satellite + rootless Xwayland + X11 IME/XDND bridges)
        ├─► WaylandServer      (libwlbridge.so: shared rootless Wayland compositor → ASurfaceControl)
        │     ├─ wl_shm        → ANativeWindow / ASurfaceControl
        │     └─ linux-dmabuf  → Host Vulkan blit (Turnip / PanVK-kbase / System Vulkan Mode 2A in wlgpu_*.c) → AHardwareBuffer → ASurfaceControl
        └─► PtyBridge          (libptybridge.so: PTY/pipes + bind mounts → execv libjanux.so)
              ▼
        libjanux.so (freestanding static-pie, zero libc, zero PT_INTERP, zero relocs)
          └─ Selective seccomp-bpf + SIGSYS → Stage-0 Alpine + shared /nix + per-instance glibc runtime
```

| Path | Role |
| :--- | :--- |
| `janux/` | Standalone, zero-Android, zero-libc `static-pie` Linux runtime. Unity Build driver `janux.c` `#include`s `include/jx_*.h` and `src/jx_*.c` in topological order (`jx_arch`, `jx_base`, `jx_nix_cache`, `jx_dir_cache`, `jx_vinput`, `jx_path`, `jx_net_tcp`, `jx_procfs`, `jx_mount`, `jx_overlay`, `jx_netlink`, `jx_cred`, `jx_sysv`, `jx_robust`, `jx_seccomp`, `jx_execmod`, `jx_binfmt`, `jx_elf`, `jx_dispatch_fs`, `jx_dispatch`, `jx_main`). |
| `app/jni/wayland/` | Modular rootless Wayland compositor (`libwlbridge.so` core): `wl_types.h`, `wlbridge_priv.h`, `wl_log.{c,h}`, `wlbridge.c`, `wl_wire.c`, `wl_cb.c`, `wl_present.c`, `wl_shell.c`, `wl_subsurface.c`, `wl_popup.c`, `wl_seat.c`, `wl_pointer.c`, `wl_cursor*.c`, `wl_data.c`, `wl_dispatch*.c`, `wl_jni*.c`. |
| `app/jni/gpu/` | Multi-backend Host Vulkan (Turnip / PanVK-kbase / System Vulkan Mode 2A) + `ASurfaceControl` presenter, read-only System Vulkan probe, startup sync-export & `dma_heap` linear dmabuf self-tests & Aquicast EGL atlas sink (`wlgpu_vk.c`, `wlgpu_probe.c`, `wlgpu_sc.c`, `wlgpu_present.c`, `wlgpu_stream.c` linked into `libwlbridge.so`), `zinkkopper.c` (`libzinkkopper.so` global 2-symbol preload shim for Zink/Kopper, `VK_KHR_display` filtering & Linux `< 6.0` `vkQueuePresentKHR` sync), `vgbm.c` (`libvgbm.so` isolated opt-in Chromium/Electron virtual DRM/GBM shim), and `hwstub.c` (`libhardware.so`). |
| `app/jni/audio/` | PulseAudio native TCP v21 ↔ AAudio playback & opt-in shared-hub microphone capture bridge (`libpabridge.so`: `pabridge.c`, `pa_proto.c`, `pa_aaudio.c`, `pa_dsp.c`, `pa_cmd.c`). |
| `app/jni/pty/` | `ptybridge.c` (`libptybridge.so`): PTY/pipe spawn, detailed `waitpid`, `/proc` child-process counting. |
| `app/jni/gamepad/` | `gpbridge.c` (`libgpbridge.so`): virtual evdev/hidraw bridge sharing wire contract `janux/include/jx_vinput_proto.h`. |
| `app/java/today/honkai/oronix/` | Root package (10 Manifest/JNI anchors + `I18n`/`I18nAndroid`) + 11 domain subpackages. |
| `app/i18n/` | Modular per-language JSON tables (`en/`, `zh-CN/`, each with `_meta.json` + 9 domain JSONs) compiled by `tools/I18nCompiler.java` into `S.java` and DEFLATE-compressed `assets/i18n/`. |
| `app/assets/` | `nix/` (per-instance `flake.nix` + `flake.lock`), `term/` (offline `xterm.js`), `presets-index.json`, and `store-featured.json` (offline curated catalog seeds). Aquicast Web Client is NOT bundled in APK (fetched on demand from `qrzbing/aquicast`). |
| `app/test/` | 19 host-side C test suites (`wl_*_test.c` incl. `wl_primary_selection_test.c`, `wl_stream_test.c` & `wl_log_test.c`, `wlgpu_sc_test.c`, `wlgpu_vk_mode_test.c`, `zinkkopper_test.c`, `vgbm_test.c`, `pabridge_latency_test.c`, `ptybridge_test.c`, `gpbridge_test.c`, shared `wl_test_harness.{c,h}` + `stubs/`) and 34 pure-JVM Java unit tests under `app/test/today/honkai/oronix/`. |
| `janux/test/` | Modular `x86_64`/`aarch64` C regression tests & microbenchmark (`run.sh`). |
| `tools/` | `check-arch.sh` (static architecture gate), `I18nCompiler.java`, `sign-apk.sh`. |

### Java Package Map (`app/java/today/honkai/oronix/`)

- **Root anchors (pinned in `today.honkai.oronix`)**:
  - 6 Manifest anchors: `OronixApp`, `MainActivity`, `ShortcutLaunchActivity`, `OronixDocumentsProvider`, `OronixClipProvider`, `LinuxService`.
  - 4 JNI anchors: `WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer`.
  - Localization: `I18n` (pure-JVM) and `I18nAndroid`.
- **11 domain subpackages**:
  - `core/` — `PrefsStore`, `AppLogStore`, `HttpClient`, `GuestCommandRunner`, `GuestPathResolver`, `PosixFs`, `TarGzExtractor`, `SystemSettingsIntents`, plus pure-JVM `JsonStream`, `NixCommonLogic`, `TarGzLogic`, `MirrorLogic`, `GithubMirrorPolicy`, `GuestConfigLogic`.
  - `distro/` — `Instance`, `InstanceStore`, `InstanceProvisioner`, `SharedNixStore`, `FlakeAssetSync`, `GuestFsSync`, `AppCatalog`, `DesktopEntryLogic`.
  - `store/` — Nix package browser, Flake/NUR index sync, curated catalog, batch updates, GC helper (`StoreActivity`, `SourcesActivity`, `NixStoreRepo`, `NixGcHelper`, `StorePrefs`, `StoreFeaturedStore`, `StoreBatchUpdateHelper`, pure-JVM `NixStoreLogic`, `StoreFeaturedLogic`).
  - `template/` — Official one-click Flake presets (`TemplatesActivity`, `TemplateStore`, `TemplateApplyHelper`, pure-JVM `BuiltinTemplates`, `TemplateLogic`).
  - `gpu/` — Host/Guest Turnip management & circuit breaker (`TurnipActivity`, `TurnipStore`, `TurnipRepo`, `GpuDeviceProbe`, pure-JVM `TurnipLogic`).
  - `display/` — `WaylandActivity`, `WaylandPresentation`, `TouchpadControllerActivity`, external display, HUD (`ExternalDisplay*`, `Hud*`, `ViewportLayoutLogic`, `WindowTaskMatcher`).
  - `input/` — Touch, relative trackpad, stylus/tablet, captured mouse, modifier rail, IME, keyboard shortcuts & physical key remapping (`KeybindingLogic`, `WaylandKeyboardController`), gamepad (`*Logic`, `*Controller`).
  - `x11/` — Wayland/X11 clipboard (`WaylandClipboardBridge`, `ClipboardLogic`), DnD (`DndBridge`, `X11DndBridge`, `XdndClientSession`, `DndLogic`), `X11ImeBridge`, `X11WireCodec`.
  - `portal/` — `PortalBridge`, `PortalDbusSession`, `PortalOpenUri`, `PortalFileChooser`, `PortalActivity`, `SafPathResolver`, pure-JVM `DbusCodec`, `DocumentsLogic`, `PortalFileChooserLogic`.
  - `platform/` — `SessionManager`, `AppProcessRunner`, `TerminalSessionManager`, `TerminalActivity`, `TermServer`, `CastServer`, `CastWebStore`, `XwaylandSupervisor`, `WakeLockController`, `AudioFocusController`, `ProcInstanceMapper`, `ReliabilityMonitor`, `ReliabilityUi`, `DiagnosticsCollector`, pure-JVM `AudioFocusLogic`, `CastAtlasLogic`, `CastProtocolLogic`, `CastWebLogic`, `ReliabilityLogic`, `DiagnosticsLogic`.
  - `ui/` — `OronixActivity`, `UiKit`, `FormBuilder`, `AsyncActionRunner`, `SettingsSectionActivity` + `Settings*Section`, `KeyRecorderDialog`, `InstanceDetailActivity`, `CreateInstanceActivity`, `LogActivity`, `MirrorsActivity`, `ConfigEditorActivity`, `RunningTasksDialog`, `GuideBanners`.

---

## 2. Non-Negotiable Architectural Invariants

All 6 static gates in `./tools/check-arch.sh` run as part of `make test-java` and **must always pass**:

1. **Package-directory consistency & zero wildcard internal imports**: every `.java` file's `package` must match its path; `import today.honkai.oronix...*;` is forbidden in both `app/java` and `app/test`.
2. **Root anchor pinning**: the 6 Manifest anchors and 4 JNI anchors above must stay in package `today.honkai.oronix` (renaming/moving breaks Manifest exports, launchers, or JNI symbol resolution).
3. **`core/` boundary**: `core/` must never import or reference `ui`, `store`, `template`, `gpu`, `portal`, or `x11`.
4. **`store/` isolation**: `core`, `distro`, `gpu`, `display`, `input`, `x11`, `portal`, and `platform` must never import or reference `store/`.
5. **Pure-JVM zero-Android boundary**: all 38 pure-JVM classes listed in `PURE_JVM_FILES` (`I18n`, `AppLogStore`, `JsonStream`, and every `*Logic` / `*Codec` / `BuiltinTemplates` / `XdndClientSession` / `WindowTaskMatcher` class) must contain **zero `android.*` references** and run directly on host JDK 11+ via `make test-java` (plain `main()` tests with no JUnit dependency). Put new business/parsing/security/policy logic in pure-JVM `*Logic` classes and register them in both `tools/check-arch.sh` and `Makefile`'s `test-java`.
6. **Zero AndroidX & zero legacy widgets**: no `androidx.*`, no `android.app.AlertDialog`, no `android.widget.Spinner`. Use `UiKit` (`styledDialog`, `styledConfirmDialog`, `SelectionDialog`, `FormBuilder`) instead. Compile cleanly under `--release 11 -Xlint:deprecation`.

### Native Binary, Storage, i18n, Nix & Security Invariants

- **Native `.so` invariants (`make android-bins`)**: all 8 `arm64-v8a` `.so` libraries (`libjanux.so`, `libptybridge.so`, `libpabridge.so`, `libwlbridge.so`, `libgpbridge.so`, `libzinkkopper.so`, `libvgbm.so`, `libhardware.so`) are built with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`). `libjanux.so` must have **0 `R_AARCH64_*` relocations** and **0 `PT_INTERP`**; both `libzinkkopper.so` (global 2-symbol `dlsym`/`getenv`, 0 B `.data`, Linux `< 6.0` `vkQueuePresentKHR` sync via host-probed `/run/user/0/wl-dmabuf-nosync` + safe dual-`LD_PRELOAD` `dlsym` `RTLD_NEXT` tail-call chaining) and `libvgbm.so` (isolated opt-in Chromium/Electron virtual DRM/GBM shim, `-Wl,-Bsymbolic-functions`, 0 B `.data`, 0 internal `JUMP_SLOT`, `ELECTRON_RUN_AS_NODE=1` & sibling-resource inert guard, explicit virtual FD table, host `WLGPU_CAP_DMAHEAP_IMPORT` -> `/run/user/0/wl-dmabuf-heap` self-test gate) must have **0 `DT_NEEDED`** and **0 Android/RELR dynamic relocations**; `libwlbridge.so` must have **0 static `DT_NEEDED` on `libEGL`/`libGLESv2`/`libvulkan`** (Aquicast lazy-`dlopen`s EGL/GLES only while streaming; System Vulkan Mode 2A & `wlgpu_probe.c` lazy-`dlopen` `libvulkan.so`). Runtime ABI enforcement (`MirrorLogic.evaluateRuntimeAbi` + `InstanceProvisioner.runtimeAbiStatus`) cross-checks `Os.uname().machine`, `Build.SUPPORTED_64_BIT_ABIS`, and the packaged `libjanux.so` ELF64 `e_machine` to enforce native `arm64-v8a` only (blocking `x86_64` / ARM-translated emulators and missing `libjanux.so` installs before provisioning).
- **i18n workflow**: edit modular JSON files in `app/i18n/en/*.json` and `app/i18n/zh-CN/*.json`, keeping keys and `printf` format specifiers 100% synchronized. Never use single-file `<lang>.json`. Run `make i18n` to validate and regenerate `build/gen/today/honkai/oronix/S.java` and `build/i18n-assets/`.
- **Nix `--max-jobs 0` & closed Oronix glue allowlist**:
  - Default installs run `nix build --dry-run` first and substitute with `--max-jobs 0` (no on-phone C/C++ compilation).
  - **Never** combine `--max-jobs 1` with `--option fallback true`.
  - Official zero-compile glue packages from `github:qrzbing/oronix-packages` (`oronix-preset-*`, `oronix-box64-*`, `oronix-wine*`, `oronix-gpu-tools`, `oronix-gpu-info`, `oronix-gpu-smoke`, `oronix-ai-tools`, `oronix-fonts.conf`, `builder.pl`, and `oronix-opengl-driver*` `buildEnv`s) are gated by `NixStoreLogic.isOnlyOronixGlueBuilds`: all runtime deps are fetched via `--max-jobs 0` first, then only allowlisted glue `.drv`s build with `--max-jobs 1 --offline`.
  - Keep `NixStoreLogic.DEFAULT_REV` / `DEFAULT_NAR_HASH` / `DEFAULT_STORE_PATH` synchronized with `app/assets/nix/flake.lock` (checked by `NixStoreLogicTest`).
- **Shared `/nix` vs per-instance `rootfsDir()`**:
  - All Nix instances share `<filesDir>/nix` bind-mounted as `:/nix` (serialized by `SharedNixStore.NIX_LOCK`), while each instance owns an isolated rootfs at `inst.rootfsDir()` (`<filesDir>/instances/<id>`), profile `/nix/var/nix/profiles/oronix/<safeId>/profile`, and GC roots `/nix/var/nix/gcroots/oronix/<safeId>/{runtime,opengl-driver}`.
  - Lock ordering: `TurnipStore.HOST_TURNIP_LOCK` and `TurnipStore.HOST_SYSVK_LOCK` must **never** nest inside `SharedNixStore.NIX_LOCK` (and `WaylandServer.class → HOST_SYSVK_LOCK` must stay acyclic). In `libwlbridge.so`, `g_lock` must **never** be held across GPU/Binder/blocking calls (`g_lifecycle_lock` serializes `nativeInitGpu`/`nativeStart`/`nativeStop`, `g_vk_caps` serves lock-free status queries, and `g_vk_err_lock` & `g_wl_log_lock` are pure leaf mutexes; enforced by `wl_glock_decouple_test` & `wl_log_test`). Both root windows (`w->mb_buf`) and `wl_subsurface` (`sub->mb_buf`, tracked by `g_nsub_mbs`) share 1-slot non-blocking dmabuf Mailbox coalescing (`max_busy = 3`, `age < 500 ms`), with explicit `pick_slot(..., wait_ms, ...)` isolating 40 ms SHM/RGBA cursor waits from 100 ms blocking dmabuf waits and mandatory `sub_mailbox_discard()` on `wl_surface.destroy` (self + `p_stack`/`c_stack` children) and `client_destroy()`. `wp_presentation` v1 (`G_PRESENTATION`) passes full 64-bit `CLOCK_MONOTONIC` nanoseconds via `WaylandServer.onVsync(int, long)` / `nativeVsync(int, long)` and `drain_external_vsyncs_locked()`, always sets `seq = 0` and never fabricates `HW_CLOCK` (`flags = VSYNC` on physical displays, `0` on Aquicast streams), couples feedback promotion/discard directly to Mailbox (`mb_pres_fb`), popup held frames (`held_pres_fb`), `win_can_present_vsync()` (discarding culled Aquicast windows), `sub_in_committed_tree()`, and `attach_seq` ABA guards, and keeps `c->pres_fb_inflight == 0` strictly O(1) with zero `clock_gettime`/object-table scan.
  - GPU variant & reliability guardrails: `TurnipLogic.orderGuestVariants()` pins the device-recommended Guest variant first and `TurnipLogic.evaluateVariantMismatch()` / `evaluateInstallVariantWarning()` guard Host/Guest/recommended variant divergence (avoiding false positives on custom local imports, stock Mesa, `off`/`system` host modes, and unsupported GPUs). `ReliabilityLogic.selectPreviousAppExit()` filters out WebView isolated-process exits (`[ISOLATED NOT NEEDED]` / `:sandboxed_process*`) before advancing `KEY_LAST_SEEN_APP_EXIT_TS` and classifies Honor MagicOS / Huawei EMUI `iAwareF[SystemManager]` / `iAwareF[SystemManagerSwipeUp]` force-stops separately from benign `clear data`.
- **Security baselines**:
  - `TermServer` binds `127.0.0.1:0`, enforces a 128-bit random token, rejects duplicate `Origin` headers, and validates WebSocket `Origin` via `DiagnosticsLogic.isAllowedTermWsOrigin` (exact `http://127.0.0.1:<port>` / `http://localhost:<port>` or absent Origin; rejects `"null"` and cross-origin).
  - `CastServer` (experimental Aquicast v1.3, zero C/JNI changes for fan-out & multi-workspace) is disabled by default (zero threads, zero encoder/EGL cost; 0 windows or all sessions on empty workspaces keeps `MediaCodec`/EGL closed) and binds `127.0.0.1` by default, authenticating via URL `#token=` fragment stripped on load + constant-time `client_hello.auth` + `CastProtocolLogic.isAllowedCastWsOrigin` (rejecting duplicate `Origin`, `"null"`, and cross-origin; plain-HTTP LAN / USB tethering and HTTPS reverse-proxy origins require explicit user opt-in), exposing a Home status/LAN-warning banner (with multi-window counts when `connectedClientCount() > 1`) and foreground notification kill-switch (`NOTIF_ID_CAST = 1003`, disconnecting all clients). Supports Hyprland-style numbered multi-workspaces (`"workspaces"`, `WS 1..9`, collaborative viewing with `layout.wsViewers` multiplicity, pure leaf lock `workspaceLock`, atomic `pickAutoWorkspace` on connect, 4-tier new-window attribution via parent/logical-parent inheritance + `appKey`/hint/12s-fallback `PendingWsLaunch` with theft recovery + focused WS, `win_ctrl(op="move_ws")` subtree moves, `sameGeometry` C `layout_epoch` advancement, and sibling fallback on window close) atop 1-to-N multi-browser / VR spatial fan-out (`"fanout"`, up to `MAX_FANOUT_CLIENTS = 4`, strict `encoderLock → clientLock → inputLock` lock ordering): valid `clientId` (`^[0-9a-f]{16,32}$`) replaces only its matching session (`4003`), legacy no-`clientId` preempts all (`4003`), a 5th concurrent client is rejected with `4004 max_clients` without kicking existing sessions, `negotiateSharedProfile` intersects HEVC/H.264 across live sessions (allowing HEVC → H.264 downgrade without mid-stream upgrade thrash), `CastAtlasLogic.reconcileFanOut` preserves pixel-identical `N=1` behavior while packing `N>=2` MRU 4-slot unions into fixed `2×1`/`2×2` atlases with a forced `3840×2160@30fps` thermal guardrail at 4K `|V|>=3`, `drainLoop` fans out a single immutable `byte[]` via `OutboundQueue.offerSharedVideo` into independent per-session queues (with per-session `keyframe_req` throttling + `syncLock` coalesced trailing sync), and per-session focus/pressed-keys/exclusive Pointer Lock (with preemption `win_meta(ptrLocked=false)` unlock & `inputLock` live-session guards)/IME/master-only `resize` are strictly isolated. `PortalFileChooser` notifies `CastServer.recordPendingChooserParent()` before launching `zenity`/`kdialog` so newly opened file dialogs latch `logicalParentByWinId` and inherit their parent window's workspace, and `WaylandServer.requestClose()` marshals `markCloseRequested`/`notifyWindowChanged` onto `MAIN` to prevent off-thread UI view-tree poisoning. Its external Web client (`CastWebStore` / `CastWebLogic`) is downloaded on demand from pinned `qrzbing/aquicast` (`web-v1.json`, `protocolMajor == 1`, HTTPS-only non-private redirect checks, mandatory SHA-256 verification). Remote app launch is restricted to a closed `AppCatalog` allowlist of visible non-terminal GUI apps in already-running instances (`LinuxService.launchAppIfRunning`, 1/s rate limit, audit log + Toast; plain-HTTP LAN launch is disabled by default). Stream Pointer Lock (`"pointer-lock"`, `WaylandServer.setStreamPointerLock` / `nativeStreamSetPointerLock`, `win_ctrl(op="ptr_lock")`) is host-coordinated in `libwlbridge.so` (activating `zwp_locked_pointer_v1` only after browser confirmation, suppressing phantom relative deltas while unlocked, preserving lock across quiet encoder reopens, invalidating `ptr_view_valid` across geometry/scale/stream changes, reverse-mapping `stream_fit_*` letterbox input after popup hit-testing, and resyncing focus via `syncFocusWithLayout` on reconnect). Stream IME routes Wayland clients via `zwp_text_input_v3` (with `utf8_floor_boundary` cursor clamping and explicit `preedit_string(NULL, 0, 0)` clearing in `wl_seat.c`/`wl_jni_input.c`) and falls back to `X11ImeBridge` for streamed X11 windows (`CastProtocolLogic.planImeDispatch`, 512-char cap, 64-job queue cap, per-step cancellation, same-transport XTEST delete+commit, and `WaylandWindowRegistry` lock-free `WIN_X11_CACHE`). Browser-to-Linux file drag-and-drop (`"file-drop"`, `POST /drop`, up to 128 MiB/file, 256 MiB/16 files per batch, delivered via `DndBridge.deliverCastDrop` & `X11DndBridge` under `X11_DND_LOCK`) and bidirectional image clipboard (`"image-clipboard"`, `POST /clip/image`, WS `clipboard_img`, `GET /clip/image?seq=<n>` via `WaylandClipboardBridge.stageHostImageFromStream` & `OronixClipProvider.openValidatedFile`) run over same-origin HTTP side-channels enforcing `Authorization: Bearer <token>` (zero `?token=` query auth), strict Origin/Host & header-deadline Slowloris limits, `MAX_CLIENT_CONNS = 16`, `activeHttpSockets` kill-switch teardown, and `O_NOFOLLOW`/`PosixFs.ensurePrivateDirNoFollow` symlink containment. Active external `WaylandPresentation` surfaces are protected from Aquicast preemption in both Java (`ExternalDisplayLogic`) and C (`external_vsync` + `attach_pending`) and auto-reattach on stream release (`WaylandWindowHost.onHostReattachSurface`).
  - `PulseServer` authenticates via a 256-byte `0600` random cookie (`pabridge.c`/`pa_cmd.c`), keeps microphone capture (`oronix-source`) **disabled by default** (opt-in + runtime `RECORD_AUDIO` + least-privilege dynamic API 30–35 `FOREGROUND_SERVICE_TYPE_MICROPHONE` via `AudioFocusLogic.desiredFgsMode`), protects `setMicConfig` with leaf `MIC_CFG_LOCK` (never blocking UI on `nativeStop()`), fans out a single shared AAudio capture hub (`g_rec_hub`, Dekker `SEQ_CST` RT callback barrier) across concurrent recorders, uses packed 64-bit atomics (`g_mic_state`, `g_mic_preset_state`, `g_source_state`) for tear-free hot-plug/mute/preset/kill-switch sync (instant `AAUDIO_CALLBACK_RESULT_STOP` on disable), and exposes a foreground notification status badge + one-tap `Disable Mic` kill-switch + `AppLogStore` audit events.
  - Wayland `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` are **disabled by default** (`g_allow_data_control = 0`, opt-in via `PrefsStore.isAllowDataControl`) to prevent unfocused background cross-instance clipboard snooping while preserving focused `wl_data_device` copy/paste. `zwp_primary_selection_v1` is strictly isolated from Android's system clipboard (never emits `CB_CLIP_*`) and hidden from Box64 clients (`c->is_box64`). Wayland XKB keymap delivery (`wl_jni.c:wl_create_keymap_fd_ex`) stages an `O_WRONLY` file next to `g_sock_path`, restricts it via `fchmod(0400)`, reopens `O_RDONLY | O_NOFOLLOW` with `fstat` inode verification, and immediately unlinks it (falling back to a `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL` memfd when SELinux blocks `/proc/self/fd` reopen); **never** add `F_SEAL_WRITE` to an `O_RDWR` memfd, which causes Linux `< 6.7` kernels to reject client `mmap(PROT_READ, MAP_SHARED)` with `-EPERM` (breaking Electron 43 / Chromium XKB).
  - `OronixDocumentsProvider` and `PortalOpenUri.OpenFile` (`recvmsg(..., MSG_CMSG_CLOEXEC)`) enforce `S_ISREG` / `O_NOFOLLOW` symlink checks and block `.ssh` exposure; `PortalFileChooser` defaults to Linux-native dialogs (exporting `GTK_USE_PORTAL=1` + `GDK_DEBUG=portals` only via opt-in `/run/user/0/portal-use-android-filechooser` marker when neither projecting nor casting, keeping `org.freedesktop.portal.FileChooser` v3 exposed for pure-portal apps like Zed via sequential `zenity` → `kdialog` Wayland choosers with `GTK_USE_PORTAL=0`/`GDK_DEBUG=no-portals`, shell-quoted argv, `CancelGate` PID-reuse protection, `O_NOFOLLOW`+`fstat` output reads, and Android SAF fallback); `TarGzExtractor` enforces canonical root containment and `S_ISREG` on hardlink fallbacks and drains oversized (>1 MiB) PAX metadata entries without desynchronizing the tar stream.
  - `janux` resolves Firefox ≥ 155 Android SELinux `DupReadOnly()` (`open("/proc/self/fd/<memfd>", O_RDONLY)`) `-EACCES` (Bug 2045119) via a scoped, zero-TOCTOU dup-first-then-validate `F_DUPFD[_CLOEXEC]` fallback (`jx_procfs.c`, strict `O_RDONLY` allowlist, own-process `"/memfd:mozilla-ipc"` `' '`/`'-'`, `F_SEAL_FUTURE_WRITE` capability check) with automatic `< 5.1` `-ENOSYS` fallback (`jx_main.c`/`jx_seccomp.c`/`jx_dispatch.c`). **Never** export `MOZ_SHM_NO_SEALS=1` alongside it (on Linux ≥ 6.3 `MFD_NOEXEC_SEAL` clears `F_SEAL_SEAL`, causing Firefox `Freeze()` to skip `F_SEAL_FUTURE_WRITE` on the duplicated fd).
  - Keyboard shortcuts & physical key remapping (`KeybindingLogic`, `KeyRecorderDialog`, `WaylandKeyboardController`, `TouchpadStartMenu`): zero-permission (main APK intentionally declares **no `BIND_ACCESSIBILITY_SERVICE`** to avoid sideload restricted-settings friction and cross-app keystroke exposure alongside `--no-sandbox` guests). `PrefsStore` stores `v1` delta-encoded configs (`volatile` hot-path cache); `WaylandView`, `TrackpadView`, and `TouchpadStartMenu`'s `searchEt` implement `onKeyPreIme()` via `ImePolicyLogic.shouldInterceptKeyPreIme` + `KeybindingLogic.RuntimeState.shouldForcePreIme` (16-slot paired `UP` tracking, CJK `isImeComposing()` guard). Opening `TouchpadStartMenu` saves capture state and emits `WaylandServer.setFocus(activeWinId, false)` so held opening-chord modifiers never stick in `libwlbridge.so`, pre-focuses `searchEt` with `setShowSoftInputOnFocus(false)` when a hardware keyboard is active (preserving first-char CJK composition), and restores focus + virtual modifiers on close.
  - JNI bridges (`WaylandServer`, `PulseServer`, `GamepadServer`) lazy-load their `.so` libraries via private static holders so `MainActivity` cold start maps zero bridge `.so`s.
- **Logging & Diagnostics**:
  - Captured Android logcat tags (`AppLogStore.LOGCAT_TAGS`): `Oronix`, `OronixWL`, `OronixGPU`, `OronixPA`, `OronixGP`, `OronixCast`, `Oronix.Reliability`, `Oronix.Distro`. `libwlbridge.so` mirrors `OronixWL` logs into a 32 KiB static BSS in-process ring (`wl_log.c`, pure leaf `g_wl_log_lock`, Modified-UTF-8 sanitized for JNI, exposed via `WaylandServer.recentNativeLogs()` without triggering eager `.so` loading) so diagnostics remain populated on OEM ROMs (e.g., Honor MagicOS) that suppress `logcat`/`logd` by default.
  - Dedicated CLI terminals (`TerminalSessionManager.startDedicatedScript`) log open/fail/exit events (and bounded ANSI-stripped non-zero exit tails) to `AppLogStore` and are counted alongside shared terminals in diagnostics; `PortalOpenUri` retains `:port` only for loopback URIs (`DocumentsLogic.formatOpenUriLogLabel`) while still stripping userinfo/path/query/fragment.
  - Diagnostics collection (`DiagnosticsCollector`) must always run off the UI thread (`AsyncActionRunner`), guard System Vulkan probing via `TurnipStore.probeSystemVulkanGuarded()`, surface `Runtime ABI:` (packaged `libjanux.so` ABI, 64-bit ABIs, mismatch warning), `Bootstrap Cache:` status, GPU variant mismatch warnings, `Chromium/Electron vGBM:` (opt-in toggle + host `dma_heap` import self-test), `Guest Present Sync:` status, and `[isolated]` exit tags, and pass through `DiagnosticsLogic.redact()` (stripping URL userinfo, auth/cookie/token/password/secret/proxy values, `/home/<username>`, and external storage subpaths while preserving `/nix/store/...`, `/etc/...`, `/proc/...`, `today.honkai.oronix`, and technical traces). `ptybridge.c` emits an async-signal-safe `execve` errno diagnostic to stderr before `_exit(127)`, and `InstanceProvisioner` / `GuestCommandRunner` log redacted `Oronix.Distro` + `AppLogStore` events for ABI blocks, bootstrap/provisioning errors, `spawnPipe` failures, and non-137 guest command exits. Optional one-click upload (`POST https://oronix-doctor.honkai.today/diag`, HTTPS-only, no redirects, ≤64 KiB UTF-8 safe truncation) forwards redacted text to a zero-storage Cloudflare Worker (`oronix-tg-webhook`) returning an `OX-XXXXXX` reference code.

---

## 3. Common Commands

```bash
# Validate & compile i18n tables (JDK 11+ only)
make i18n

# Static architecture boundary gate
./tools/check-arch.sh

# Pure-JVM Java unit tests (runs check-arch.sh + i18n + all 34 Java test classes)
make test-java

# Host C bridge tests (12 Wayland + wlgpu_sc + wlgpu_vk_mode + zinkkopper + vgbm + pabridge + ptybridge + gpbridge)
make test-jni

# Host janux build + full C regression suite (or filter: SUITE=fs|proc|sig|sysv|execmod|android|vinput|mount)
make test-janux
make -C janux test SUITE=fs

# Full test suite (test-janux + test-jni + test-java)
make test

# Build arm64-v8a Android native .so libraries & sign APK (output: build/oronix.apk)
# BUILD_TYPE defaults to 'release' (stripped .so, compressed native libs, d8 --release, Zopfli);
# pass BUILD_TYPE=debug for unstripped symbols and debug DEX.
make android-bins
make apk
make apk BUILD_TYPE=debug
```

---

## 4. External Companion Repositories

- **`qrzbing/oronix-packages`** (`github:qrzbing/oronix-packages`):
  - `drivers/drivers.json`: static SHA-256-verified multi-vendor Host/Guest GPU driver catalog (`schemaVersion: 1`, top-level Adreno Turnip + `families.panvk` for Mali v6–v14) and JSON-driven device/SoC/OneUI/`unsupportedRules`/`familyRules` recommendation rules.
  - `#opengl-driver-turnip-<slug>` & `#opengl-driver-panvk-<slug>`: atomic Guest Vulkan Flake outputs (`libvulkan_freedreno.so` / `libvulkan_panfrost.so`) pinned to each instance's `opengl-driver` GC root.
  - `templates/index.json` + `#preset-<slug>` + `gpu-tools` (`oronix-gpu-info`, `oronix-gpu-smoke`): official one-click instance presets (with bundled offline seed & ETag refresh) and zero-compile Oronix glue packages.
  - `store/index.json` + `store/featured.json`: prebuilt lightweight Flake package index and curated bilingual Store catalog seed/refresh source.
- **`qrzbing/nur-packages`** (`github:qrzbing/nur-packages`):
  - Built-in NUR Flake package source paired with the Honkai Attic binary cache (`NixStoreLogic.QRZ_NUR_SOURCE_ID`) and prebuilt `store/index.json`.
- **`qrzbing/aquicast`** (`https://github.com/qrzbing/aquicast`):
  - `spec/aquicast-v1.md` + `spec/vectors/vectors.json`: Aquicast v1/v1.1/v1.2/v1.3 wire protocol specification (incl. §5.7 `"fanout"` & §5.8 `"workspaces"`) and shared golden test vectors.
  - `web/dist/web-v1.json` + `web/dist/index.html`: protocol-major-versioned (`v1`, `v1.3.0`), SHA-256-verified zero-dependency Hyprland-style numbered multi-workspace WebCodecs/fMP4-MSE client fetched on demand by `CastWebStore` (zero web HTML bundled inside the Oronix APK).

---

## 5. Quick Do / Don't Checklist for Changes

- **Do** keep UI work off the main thread (`AsyncActionRunner.runAsync` / `runWithProgress`) for logcat, `/proc`, `ApplicationExitInfo`, EGL probes, file I/O, and Nix commands.
- **Do** extract testable pure-JVM logic into `*Logic` classes and register them in `tools/check-arch.sh` and `Makefile`.
- **Do** run `make i18n && make test-jni && make test-java && ./tools/check-arch.sh` (and `make test-janux` when touching `janux/`) before committing.
- **Don't** add Gradle files, AndroidX dependencies, `AlertDialog`/`Spinner`, wildcard `today.honkai.oronix.*` imports, or bundled third-party GPU `.so` drivers.
- **Don't** bypass `SharedNixStore.NIX_LOCK` or hold Wayland `g_lock` across blocking/GPU/Binder operations.
- **Don't** classify Android `InputDevice`s as gamepads via raw `GamepadLogic.isGamepadSource(sources)` alone (BLE HID keyboards with Consumer Control `ABS_VOLUME` report `SOURCE_JOYSTICK`); use `GamepadServer.isGamepadInputDevice()` / `GamepadLogic.hasRealGamepadCapabilities()`.
