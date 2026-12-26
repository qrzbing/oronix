<!-- owns: app/java/today/honkai/oronix/display/, app/java/today/honkai/oronix/desktop/, wm/ -->
<!-- tests: make test-java && make test-jni -->

# Display, External Desktop WM & Aquicast v1.3

Rootless Android window lifecycle, API 35 ARR, external display projection (`WaylandPresentation`), external Linux Desktop WM host (`oronix-wm-v1`), singleton EGL sink arbitration, and experimental Aquicast v1.3 multi-workspace fan-out streaming.

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/java/today/honkai/oronix/display/WaylandActivity.java`, `app/java/today/honkai/oronix/display/WaylandWindowHost.java`, `app/java/today/honkai/oronix/display/WaylandWindowRegistry.java` | Rootless per-window Activity, surface lifecycle (`onHostReattachSurface`) & lock-free `WIN_X11_CACHE` |
| `app/java/today/honkai/oronix/display/WaylandTaskController.java`, `app/java/today/honkai/oronix/display/WindowTaskMatcher.java`, `app/java/today/honkai/oronix/display/WindowDisplayOverrides.java`, `app/java/today/honkai/oronix/display/WindowIconResolver.java`, `app/java/today/honkai/oronix/display/WaylandPopupController.java` | Multi-window task routing (`BAL_TRANSITION_GRACE_MS`), per-window display overrides, icons & popups |
| `app/java/today/honkai/oronix/display/WaylandViewportController.java`, `app/java/today/honkai/oronix/display/ViewportLayoutLogic.java`, `app/java/today/honkai/oronix/display/WaylandHudController.java`, `app/java/today/honkai/oronix/display/HudPoller.java`, `app/java/today/honkai/oronix/display/HudLogic.java` | Viewport scaling, API 35 ARR frame-rate voting & GPU/FPS HUD |
| `app/java/today/honkai/oronix/display/ExternalDisplayMonitor.java`, `app/java/today/honkai/oronix/display/ExternalDisplayController.java`, `app/java/today/honkai/oronix/display/ExternalDisplayLogic.java`, `app/java/today/honkai/oronix/display/ExternalProjectionHost.java`, `app/java/today/honkai/oronix/display/WaylandPresentation.java` | Secondary display detection, single-window `ASurfaceControl` projection & preemption guards |
| `app/java/today/honkai/oronix/display/TouchpadControllerActivity.java`, `app/java/today/honkai/oronix/display/TouchpadStartMenu.java`, `app/java/today/honkai/oronix/display/TouchpadDockView.java`, `app/java/today/honkai/oronix/display/TouchpadTopBarView.java`, `app/java/today/honkai/oronix/display/TouchpadModifierBarView.java`, `app/java/today/honkai/oronix/display/DockWindowContextMenu.java`, `app/java/today/honkai/oronix/display/DimWakeContainer.java` | Phone touchpad companion UI for external displays |
| `app/java/today/honkai/oronix/display/SurfaceSinkArbiter.java`, `app/java/today/honkai/oronix/display/SurfaceSinkArbiterLogic.java` | Lease arbiter for singleton EGL/GLES2 `g_sink` (Local Desktop / Ext Multi-Win / Aquicast) |
| `app/java/today/honkai/oronix/desktop/DesktopHostActivity.java`, `app/java/today/honkai/oronix/desktop/DesktopSessionHost.java`, `app/java/today/honkai/oronix/desktop/DesktopWmSupervisor.java`, `app/java/today/honkai/oronix/desktop/DesktopWmLogic.java` | External Linux Desktop WM host, process supervisor & `oronix-wm-v1` command/backoff policy |
| `wm/oronix-wm-niri/` | Reference Linux WM (`oronix_wm_niri.c`, `oronix_wm_proto.h`, `oronix-wm-niri.desktop`, `Makefile`, `flake.nix`, `test_niri.c`) |
| `app/java/today/honkai/oronix/platform/CastServer.java`, `app/java/today/honkai/oronix/platform/CastWebStore.java`, `app/java/today/honkai/oronix/platform/CastAtlasLogic.java`, `app/java/today/honkai/oronix/platform/CastProtocolLogic.java`, `app/java/today/honkai/oronix/platform/CastWebLogic.java` | Cross-ref Aquicast v1.3 server, on-demand `Era-Nova/aquicast` web store & pure-JVM protocol/atlas logic |

## 2. Runtime Flow & Contracts

```text
Single-window local / external   -> ASurfaceControl direct (SurfaceSinkArbiter OWNER_NONE)
Desktop WM (X-Oronix-Desktop-WM) -> DesktopWmSupervisor -> /run/user/0/oronix-wm.sock (oronix-wm-v1) -> g_sink
Aquicast v1.3 (opt-in CastServer)-> g_sink -> MediaCodec (1 immutable byte[]) -> 1..4 WS sessions (WS 1..9)
```

### API 35 ARR, External Projection & Sink Arbitration

- `WaylandViewportController.Api35` invokes `View.setRequestedFrameRate` + `WindowManager.LayoutParams.setFrameRatePowerSavingsBalanced(false)` (via `ViewportLayoutLogic`).
- `SurfaceSinkArbiterLogic` arbitrates singleton `g_sink` (`OWNER_LOCAL_DESKTOP`, `OWNER_EXTERNAL_MULTIWIN`, `OWNER_AQUICAST`, `MAX_SUSPENDED_DEPTH = 2`).
- Single-window `WaylandPresentation` renders directly via `ASurfaceControl` (`OWNER_NONE`), preserving full concurrency with Aquicast.
- Active `WaylandPresentation` surfaces are shielded from Aquicast preemption in Java (`ExternalDisplayLogic`) and C (`external_vsync` + `attach_pending`), auto-reattaching on stream release (`WaylandWindowHost.onHostReattachSurface`).

### External Linux Desktop WM (`desktop/`, `wm/oronix-wm-niri/`)

- Launched directly from any `.desktop` entry tagged `X-Oronix-Desktop-WM=true`; `DesktopWmSupervisor` spawns the WM via `PtyBridge.spawnPipe` (or `manual` socket attach).
- Applies bounded rapid-crash backoff (`MAX_RAPID_CRASHES = 3`, `{300, 800, 2000} ms`, reset after 10 s uptime) and exports `ORONIX_WM_SOCKET=/run/user/0/oronix-wm.sock` + `WAYLAND_DISPLAY=wayland-0`.
- `oronix-wm-v1` uses plain `read()`/`write()` on the hot path (0 `janux` `SIGSYS` traps; `SCM_RIGHTS` only once per `ORWM_C2H_OVERLAY_ATTACH`) with 1:1 `WLGPU_SCENE_{I,F}_*` layer layout.

### Aquicast v1.3 1-to-N Fan-Out (`"fanout"`, Zero C/JNI Changes)

- Disabled by default (0 threads, 0 encoder/EGL cost; 0 windows or all sessions on empty workspaces keeps `MediaCodec`/EGL closed).
- Caps concurrent clients at `MAX_FANOUT_CLIENTS = 4`: valid `clientId` (`^[0-9a-f]{16,32}$`) replaces only its match (`4003`), legacy no-`clientId` preempts all (`4003`), 5th client gets `4004 max_clients`.
- `negotiateSharedProfile` intersects HEVC/H.264 across live sessions (HEVC -> H.264 downgrade allowed; no mid-stream upgrade thrash).

### Shared Atlas Packing & Per-Session Isolation

- `CastAtlasLogic.reconcileFanOut` keeps `N=1` pixel-identical and packs `N>=2` MRU 4-slot unions into fixed `2x1`/`2x2` atlases (`3840x2160@30fps` thermal guardrail at 4K `|V|>=3`).
- `drainLoop` fans out one immutable `byte[]` via `OutboundQueue.offerSharedVideo` with per-session `keyframe_req` throttling + `syncLock` coalesced sync.
- Per-session focus, pressed-keys, exclusive Pointer Lock (`win_meta(ptrLocked=false)` on preemption + `inputLock` live-session guards), IME, and master-only `resize` remain strictly isolated.

### Numbered Workspaces (`"workspaces"`, `WS 1..9`)

- Collaborative viewing (`layout.wsViewers` multiplicity), atomic `pickAutoWorkspace` on connect, `win_ctrl(op="move_ws")` subtree moves, `sameGeometry` C `layout_epoch` advancement, and sibling fallback on close.
- 4-tier new-window attribution: parent / `logicalParentByWinId` -> `appKey`/hint/12 s-fallback `PendingWsLaunch` (with theft recovery) -> focused WS.

### Stream Pointer Lock, IME, File Drop & Image Clipboard

- **Pointer Lock (`"pointer-lock"`, `win_ctrl(op="ptr_lock")`)**: host-coordinated via `WaylandServer.setStreamPointerLock` / `nativeStreamSetPointerLock` + reconnect `syncFocusWithLayout`.
- **Stream IME**: Wayland `zwp_text_input_v3` or `X11ImeBridge` fallback (`CastProtocolLogic.planImeDispatch`, 512-char cap, 64-job queue cap, per-step cancel, same-transport XTEST delete+commit, lock-free `WIN_X11_CACHE`).
- **File Drop (`"file-drop"`)**: `POST /drop` (`<=128 MiB`/file, `<=256 MiB` / 16 files/batch -> `DndBridge.deliverCastDrop` & `X11DndBridge` under `X11_DND_LOCK`).
- **Image Clipboard (`"image-clipboard"`)**: `POST /clip/image`, WS `clipboard_img`, `GET /clip/image?seq=<n>` via `WaylandClipboardBridge.stageHostImageFromStream` & `OronixClipProvider.openValidatedFile`.

## 3. Hard Invariants

### Aquicast Locking & WS Auth

- **Strict lock order**: `encoderLock -> clientLock -> inputLock`; `workspaceLock` is a pure leaf lock; `syncLock` only coalesces trailing layout syncs.
- **WS auth & Origin**: binds `127.0.0.1` by default (LAN / USB tethering & HTTPS reverse-proxy require opt-in); strips `#token=` on load; enforces constant-time `client_hello.auth` + `CastProtocolLogic.isAllowedCastWsOrigin` (rejects duplicate `Origin`, `"null"`, cross-origin).

### HTTP Side-Channels & Kill-Switch

- `POST /drop` & `/clip/image` enforce `Authorization: Bearer <token>` (**zero `?token=` query auth**), strict `Origin`/`Host`, Slowloris header deadlines, `MAX_CLIENT_CONNS = 16`, `activeHttpSockets` teardown, and `O_NOFOLLOW`/`PosixFs.ensurePrivateDirNoFollow`.
- Home status/LAN-warning banner (multi-window count when `connectedClientCount() > 1`) + foreground notification kill-switch (`NOTIF_ID_CAST = 1003`) disconnecting all clients and sockets.

### Remote Launch, Web Client & Package Isolation

- **Allowlisted launcher**: closed `AppCatalog` allowlist of visible non-terminal GUI apps in already-running instances (`LinuxService.launchAppIfRunning`, 1/s rate limit, audit log + Toast; plain-HTTP LAN launch OFF by default).
- **On-demand Web client (`Era-Nova/aquicast`)**: `CastWebStore` / `CastWebLogic` fetch `web-v1.json` (`protocolMajor == 1`, HTTPS-only non-private redirects, mandatory SHA-256; legacy `qrzbing/aquicast` compat); zero web HTML bundled in APK.
- Neither `display/` nor `desktop/` may import `store/`; all `*Logic` + `WindowTaskMatcher` classes remain pure-JVM.

## 4. Why & Footguns

- **Spurious BAL alerts (`WindowTaskMatcher.BAL_TRANSITION_GRACE_MS = 600 ms`)**: `WaylandTaskController` defers BAL notifications while another `WaylandActivity` launch is in flight so rapid secondary dialogs during `onPause -> onResume` never emit false BAL warnings.
- **File-chooser workspace latching**: `PortalFileChooser` must call `CastServer.recordPendingChooserParent()` **before** launching `zenity`/`kdialog` so dialogs latch `logicalParentByWinId` and inherit their parent's workspace.
- **Close-path UI thread safety**: `WaylandServer.requestClose()` must marshal `markCloseRequested`/`notifyWindowChanged` onto `MAIN`; off-thread calls poison Android's view tree.
- **Keep `WaylandPresentation` off `g_sink`**: routing single-window external displays through `g_sink` breaks Aquicast concurrency and causes preemption regressions.

## 5. Verification

```bash
# Pure-JVM display, desktop & Aquicast unit tests + arch gate
make test-java

# Native Wayland external-display, HUD, stream, desktop & wm-ipc tests
make test-jni

# Reference external Linux WM host unit tests
make -C wm/oronix-wm-niri test
```

### Test Suites

- Display/Desktop Java tests: `app/test/today/honkai/oronix/display/ExternalDisplayLogicTest.java`, `HudLogicTest.java`, `SurfaceSinkArbiterLogicTest.java`, `ViewportLayoutLogicTest.java`, `WindowTaskMatcherTest.java`, `app/test/today/honkai/oronix/desktop/DesktopWmLogicTest.java`.
- Aquicast Java tests: `app/test/today/honkai/oronix/platform/CastAtlasLogicTest.java`, `CastProtocolLogicTest.java`, `CastWebLogicTest.java`.
- Native C tests: `app/test/wl_external_display_test.c`, `app/test/wl_hud_test.c`, `app/test/wl_stream_test.c`, `app/test/wl_desktop_proto_test.c`, `app/test/wl_desktop_sink_test.c`, `app/test/wl_wm_ipc_test.c`. See also `docs/desktop-and-casting.md`.
