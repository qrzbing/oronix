<!-- owns: app/java/today/honkai/oronix/core/, app/java/today/honkai/oronix/platform/, app/assets/term/ -->
<!-- tests: make test-java -->

# Service, Terminal, Reliability & Diagnostics

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Root Anchors | `app/java/today/honkai/oronix/OronixApp.java`, `app/java/today/honkai/oronix/LinuxService.java`, `app/java/today/honkai/oronix/ShortcutLaunchActivity.java`, `app/java/today/honkai/oronix/WaylandServer.java`, `app/java/today/honkai/oronix/PulseServer.java`, `app/java/today/honkai/oronix/GamepadServer.java`, `app/java/today/honkai/oronix/PtyBridge.java` |
| Core Utilities | `app/java/today/honkai/oronix/core/` — `AppLogStore.java`, `PrefsStore.java`, `HttpClient.java`, `PosixFs.java`, `JsonStream.java`, `GuestCommandRunner.java`, `GuestPathResolver.java`, `SystemSettingsIntents.java`, `CompanionPackageVerifier.java` |
| Sessions & Terminal | `app/java/today/honkai/oronix/platform/` — `SessionManager.java`, `AppProcessRunner.java`, `TerminalSessionManager.java`, `TerminalActivity.java`, `TermServer.java`; `app/assets/term/` (`index.html`, `xterm.min.js`, `xterm.css`, `addon-fit.min.js`) |
| Reliability & Diagnostics | `app/java/today/honkai/oronix/platform/` — `WakeLockController.java`, `ProcInstanceMapper.java`, `ReliabilityMonitor.java`, `ReliabilityLogic.java`, `ReliabilityUi.java`, `DiagnosticsCollector.java`, `DiagnosticsLogic.java` |
| Native & Tests | `app/jni/wayland/wl_log.c`, `app/jni/pty/ptybridge.c`, `app/test/today/honkai/oronix/platform/ReliabilityLogicTest.java`, `app/test/today/honkai/oronix/platform/DiagnosticsLogicTest.java`, `app/test/wl_log_test.c`, `app/test/ptybridge_test.c` |

Note: `platform/` sibling subsystems are documented in `.agents/maps/portal-x11-clipboard.md` (`XwaylandSupervisor`), `.agents/maps/updates-security-release.md` (`UpdateHubStore`, `CompanionApkInstaller`), and the dedicated Cast/Audio maps.

## 2. Runtime Flow & Contracts

### App Startup, `LinuxService` & Lazy JNI Bridges
- `OronixApp` initializes `I18nAndroid` and forwards system config updates; it loads zero JNI `.so` libraries at startup.
- `WaylandServer`, `PulseServer`, and `GamepadServer` defer `System.loadLibrary()` into private lazy holders / guards (`WaylandServer.nativeLoaded`, `PulseServer.Native`, `GamepadServer.Native`) so `MainActivity` cold start maps zero bridge `.so`s.
- `LinuxService` (`foregroundServiceType="specialUse|microphone"`) supervises per-instance sessions (`SessionManager`, `AppProcessRunner`, `PortalBridge`, `XwaylandSupervisor`), dynamic least-privilege FGS types (`AudioFocusLogic.desiredFgsMode`), and `WakeLockController`.
- `LinuxService` exposes foreground notification kill-switches: `ACTION_STOP_ALL`, `ACTION_DISABLE_MIC`, `ACTION_DISABLE_USB` (calling `UsbServer.disconnectAllSessions()` + `UsbStorageManager.disconnectAllSessions()`), `ACTION_CAST_STOP` (`NOTIF_ID_CAST = 1003`), and `ACTION_RESTORE_AUDIO`.
- `ShortcutLaunchActivity` (`today.honkai.oronix.LAUNCH_APP`, `oronix://launch`) and `LinuxService.launchAppIfRunning()` dispatch visible non-terminal `AppCatalog` GUI apps only (1/s rate limit, audit log, Toast on remote launches).

### Embedded Terminal (`TermServer` + `xterm.js`)
- `TerminalSessionManager` manages per-instance shared terminals and dedicated CLI script terminals (`startDedicatedScript`), pairing each PTY FD with a loopback `TermServer` serving offline `app/assets/term/` files to `TerminalActivity`.
- Activity recreation detaches the WebView while leaving the PTY process and `TermServer` running for seamless reattachment.
- Dedicated CLI sessions log open/fail/exit events and bounded ANSI-stripped non-zero exit tails to `AppLogStore` and are counted alongside shared terminals in diagnostics.

### Process Reliability, OEM Kill Classification & Phantom Monitor
- `ProcInstanceMapper` attributes live `/proc` children to running instances; `ReliabilityMonitor` records guest `SIGKILL` events and inspects Android `ApplicationExitInfo` history (`KEY_LAST_SEEN_APP_EXIT_TS`).
- `ReliabilityLogic.selectPreviousAppExit()` filters out WebView isolated-process exits (`[ISOLATED NOT NEEDED]` / `:sandboxed_process*`) **before** advancing `KEY_LAST_SEEN_APP_EXIT_TS`.
- Honor MagicOS / Huawei EMUI `iAwareF[SystemManager]` and `iAwareF[SystemManagerSwipeUp]` force-stops are classified separately from benign `clear data`.
- Xiaomi HyperOS / MIUI `SwipeUpClean` maps to `OEM_SWIPE_FORCE_STOP`; `MiResMonitor`, `PowerKeeper`, and `Millet` kills across `OTHER (13)`, `USER_REQUESTED (10)`, `EXCESSIVE_RESOURCE_USAGE (9)`, `FREEZER (14)`, and `SIGNALED (2, 9/137)` classify into `OEM_WAKELOCK_KILL` vs `OEM_BG_KILL`, leaving benign/update exits `NONE`.
- `ReliabilityLogic.resolvePhantomMonitorSetting()` + `ReliabilityMonitor.readPhantomMonitorSetting()` mirror AOSP `FeatureFlagUtils.isEnabled()` precedence: `Settings.Global` → `persist.sys.fflag.override.settings_enable_monitor_phantom_procs` (via NDK `PtyBridge.getSystemProperty`) → default enabled; API 31 stays `UNKNOWN`.
- `ReliabilityLogic.isPhantomCapEnforced()` gates `/ 32` UI/diagnostics caps when monitoring is disabled or on API `< 31`.

### Logging & One-Click Redacted Diagnostics
- `AppLogStore` buffers in-memory `CAT_APP`, `CAT_WAYLAND`, and `CAT_EVENT` rings and reads logcat across 8 tags (`AppLogStore.LOGCAT_TAGS`): `Oronix`, `OronixWL`, `OronixGPU`, `OronixPA`, `OronixGP`, `OronixCast`, `Oronix.Reliability`, `Oronix.Distro`.
- `app/jni/wayland/wl_log.c` mirrors `OronixWL` logs (including `wl_display.error`, rate-limited dmabuf failures, and per-window first-frame summaries) into a 32 KiB static BSS ring (`g_wl_log_lock` leaf mutex, Modified-UTF-8 sanitized), exposed by `WaylandServer.recentNativeLogs()` without loading `libwlbridge.so`.
- `DiagnosticsCollector` collects snapshots off-thread via `AsyncActionRunner`, calls `TurnipStore.probeSystemVulkanGuarded()`, and reports `Runtime ABI:`, `Bootstrap Cache:`, GPU variant warnings, `Chromium/Electron vGBM:`, `Guest Present Sync:`, `[isolated]` exit tags, and `GitHub Auth: PAT configured / none`.
- Optional one-click upload (`POST https://oronix-doctor.honkai.today/diag`, HTTPS-only, no redirects, `<= 64 KiB` UTF-8 safe truncation via `DiagnosticsLogic.MAX_UPLOAD_BYTES`) posts redacted text to a zero-storage Cloudflare Worker (`oronix-tg-webhook`) returning an `OX-XXXXXX` reference code (`^OX-[0-9A-F]{4,8}$`).

## 3. Hard Invariants

- **`core/` boundary (Gate 3)**: `core/` must NEVER import or reference `ui`, `store`, `template`, `gpu`, `portal`, `x11`, `desktop`, or `usb` (`tools/check-arch.sh`).
- **Root anchor pinning (Gate 2)**: `OronixApp`, `LinuxService`, `ShortcutLaunchActivity`, `WaylandServer`, `PulseServer`, `PtyBridge`, and `GamepadServer` must remain in package `today.honkai.oronix`.
- **`TermServer` HTTP/WS security**: bind `127.0.0.1:0` only, require a 128-bit `SecureRandom` token, reject duplicate `Origin` headers, and validate WebSocket `Origin` via `DiagnosticsLogic.isAllowedTermWsOrigin()` (exact `http://127.0.0.1:<port>` or `http://localhost:<port>` or absent; reject `"null"` and cross-origin).
- **Zero cold-start `.so` mapping**: keep JNI bridge `.so` loading behind lazy holders; `WaylandServer.recentNativeLogs()` must return empty when `!nativeLoaded` without calling `System.loadLibrary("wlbridge")`.
- **Diagnostics off UI thread**: `DiagnosticsCollector` must always run via `AsyncActionRunner`, never on the main thread.
- **Mandatory redaction**: every report/upload passes through `DiagnosticsLogic.redact()`, stripping URL userinfo, auth/cookie/token/password/secret/proxy values, Nix `(extra-)?access-tokens=` lines, literal `gh[pousr]_*`/`github_pat_*` tokens, `/home/<username>`, and external storage subpaths.
- Redaction preserves `/nix/store/...`, `/etc/...`, `/proc/...`, `today.honkai.oronix`, and stack traces so diagnostics remain actionable.
- **Sanitized GPU & distro events**: `TurnipStore`, `GuestGpuStore`, `InstanceProvisioner`, and `GuestCommandRunner` log sanitized events (`AppLogStore.CAT_EVENT` / `Oronix.Distro`) outside locks, omitting raw local user paths.
- **Pure-JVM boundary (Gate 5)**: `AppLogStore`, `JsonStream`, `DiagnosticsLogic`, and `ReliabilityLogic` must contain zero `android.*` references.

## 4. Why & Footguns

- **Do not advance `KEY_LAST_SEEN_APP_EXIT_TS` on isolated WebView exits**: Android routinely reclaims `TerminalActivity`'s `:sandboxed_process*` helper (`[ISOLATED NOT NEEDED]`); updating the watermark on those hides genuine prior `Oronix` kills.
- **OEM ROMs suppress `logcat`/`logd`**: Honor MagicOS and Xiaomi HyperOS often return empty `logcat`; keep critical events in `AppLogStore`'s memory ring and `wl_log.c`'s 32 KiB BSS ring.
- **Always use `TurnipStore.probeSystemVulkanGuarded()`**: unguarded Vulkan probing on buggy OEM HALs can crash the app process and leave diagnostics unusable.
- **Async-signal-safe `execve` diagnostics**: `app/jni/pty/ptybridge.c` writes `execve` errno directly to stderr before `_exit(127)` so failed `janux` spawns surface concrete reasons in `AppLogStore` / `Oronix.Distro`.
- **API 31 Phantom Monitor limitation**: `READ_DEVICE_CONFIG` blocks `activity_manager` reads on Android 12, so `ReliabilityMonitor` intentionally returns `UNKNOWN` instead of guessing.

## 5. Verification

```bash
# Architecture gates (incl. Gate 2 anchors & Gate 3 core/ boundary) + all 48 pure-JVM Java tests
make test-java

# Focused pure-JVM tests
java -cp build/test-classes today.honkai.oronix.platform.ReliabilityLogicTest
java -cp build/test-classes today.honkai.oronix.platform.DiagnosticsLogicTest

# Native wl_log ring & ptybridge host C tests
make test-jni
./build/wl_log_test && ./build/ptybridge_test
```
