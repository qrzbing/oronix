<!-- owns: app/java/today/honkai/oronix/portal/, app/java/today/honkai/oronix/x11/ -->
<!-- tests: make test-java -->

# Portal, X11 Bridges & Clipboard

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Root ContentProviders | `app/java/today/honkai/oronix/OronixDocumentsProvider.java`, `app/java/today/honkai/oronix/OronixClipProvider.java` |
| XDG Portal (Android) | `app/java/today/honkai/oronix/portal/` — `PortalBridge.java`, `PortalDbusSession.java`, `PortalOpenUri.java`, `PortalFileChooser.java`, `PortalActivity.java`, `SafPathResolver.java` |
| XDG Portal (Pure-JVM) | `app/java/today/honkai/oronix/portal/` — `DbusCodec.java`, `DocumentsLogic.java`, `PortalFileChooserLogic.java` |
| X11 & Clipboard (Android) | `app/java/today/honkai/oronix/x11/` — `WaylandClipboardBridge.java`, `DndBridge.java`, `X11DndBridge.java`, `X11ImeBridge.java`; `app/java/today/honkai/oronix/platform/XwaylandSupervisor.java` |
| X11 & Clipboard (Pure-JVM) | `app/java/today/honkai/oronix/x11/` — `ClipboardLogic.java`, `DndLogic.java`, `X11WireCodec.java`, `XdndClientSession.java` |
| Cross-Layer Callers | `app/java/today/honkai/oronix/WaylandServer.java`, `app/java/today/honkai/oronix/distro/DesktopEntryLogic.java`, `app/java/today/honkai/oronix/core/GuestConfigLogic.java`, `janux/src/jx_elf.c` |
| Tests | `app/test/today/honkai/oronix/portal/` (`DbusCodecTest`, `DocumentsLogicTest`, `PortalFileChooserLogicTest`), `app/test/today/honkai/oronix/x11/` (`ClipboardLogicTest`, `DndLogicTest`, `X11WireCodecTest`), `app/test/wl_clipboard_test.c`, `app/test/wl_primary_selection_test.c` |

## 2. Runtime Flow & Contracts

### Per-Instance XDG Desktop Portal & DocumentsProvider
- `PortalDbusSession` supervises one `dbus-daemon` per running instance and speaks D-Bus SASL/wire framing via `DbusCodec`.
- Unexpected `dbus-daemon` exits are reported through `ReliabilityMonitor.recordSigkill()` for diagnostics attribution.
- `PortalBridge` serves `org.freedesktop.portal.OpenURI`, `org.freedesktop.portal.FileChooser` v3, and `org.freedesktop.portal.Settings` (`Read`/`ReadAll`, plus theme-change broadcasts from `LinuxService`).
- `OronixDocumentsProvider` (`today.honkai.oronix.documents`, `MANAGE_DOCUMENTS`) projects each instance's home directory via `DocumentsLogic` doc IDs, thumbnail downsampling, and `lstat`/`O_NOFOLLOW` checks.
- `PortalOpenUri` handles `OpenURI` and `OpenFile` (`recvmsg(..., MSG_CMSG_CLOEXEC)`), validating regular files inside instance home before handing URIs to Android via `OronixDocumentsProvider`.

### FileChooser Default Policy & Aquicast Workspace Latch
- `PortalFileChooser` defaults to Linux-native Wayland dialogs by invoking `zenity` and falling back sequentially to `kdialog`.
- Keeping `org.freedesktop.portal.FileChooser` v3 registered ensures pure-portal apps (e.g., Zed) still reach Linux-native dialogs seamlessly.
- If neither `zenity` nor `kdialog` is installed, or when the user opts into Android SAF, `PortalFileChooser` falls back to `PortalActivity` + `SafPathResolver`.
- Before spawning `zenity`/`kdialog`, `PortalFileChooser` calls `CastServer.recordPendingChooserParent()` so the chooser window latches `logicalParentByWinId` and inherits its parent's Aquicast workspace.

### Xwayland Supervision, X11 IME & XDND
- `XwaylandSupervisor` spawns `xwayland-satellite -glamor none -nolisten tcp` per instance, writes `<rtDir>/xwayland-display`, and respawns if the Unix socket disappears or the process exits.
- `X11ImeBridge` connects over raw Unix sockets (`X11WireCodec`, `MAX_SUN_PATH = 104`), queries `XTEST`, scans all keyboard devices (Master, XTEST slave, Xwayland slave), allocates safe temporary keycodes (`MAX_SLOTS = 32`), reloads XKB, and emits paced XTEST KeyPress/KeyRelease pairs.
- `X11ImeBridge` queues jobs in a bounded `LinkedBlockingQueue` (`MAX_QUEUE_JOBS = 64`) and exposes `X11ImeBridge.runOrdered()` to keep soft-keyboard virtual-modifier shortcuts strictly FIFO with in-flight XTEST commits.
- For Aquicast streamed X11 windows, `X11ImeBridge` handles IME fallback (`CastProtocolLogic.planImeDispatch`: 512-char cap, 64-job cap, per-step cancellation, same-transport XTEST delete+commit, lock-free `WIN_X11_CACHE`).
- `DndBridge` dispatches Android drops and Aquicast browser `"file-drop"` batches (`POST /drop`, up to 128 MiB/file, 256 MiB / 16 files via `deliverCastDrop`) to Wayland `wl_data_device` or `X11DndBridge`.
- `X11DndBridge` runs an atomic drop-time XDND handshake via `XdndClientSession` (omitting hover-time `XdndPosition` live preview) serialized under `X11_DND_LOCK`.

### Bidirectional Text & Image Clipboard
- `WaylandClipboardBridge` syncs Android `ClipboardManager` ↔ `WaylandServer` (`libwlbridge.so`) for both UTF-8 text and images (PNG/JPEG/BMP, `ClipboardLogic.MAX_IMAGE_BYTES` = 16 MiB).
- Host image copies stage asynchronously on `CLIP_IO` (`stageHostImageFromStream()` also serves Aquicast `POST /clip/image`), verify magic bytes, and transcode within `MAX_TRANSCODE_DIM` / `MAX_TRANSCODE_PIXELS`.
- Guest image copies arrive via `onGuestClipboardFile()`, verify magic bytes and size, prune the cache (`MAX_GUEST_FILES` / `MAX_GUEST_CACHE_BYTES`), and expose `content://today.honkai.oronix.clipboard/...` via `OronixClipProvider` (and Aquicast `clipboard_img` + `GET /clip/image?seq=<n>`).

## 3. Hard Invariants

- **Root anchor pinning (Gate 2)**: `OronixDocumentsProvider` and `OronixClipProvider` must stay in package `today.honkai.oronix` (`tools/check-arch.sh`).
- **Symlink & `.ssh` containment**: `OronixDocumentsProvider`, `PortalOpenUri.OpenFile`, and `OronixClipProvider.openValidatedFile()` must enforce canonical root containment, `lstat` + `O_NOFOLLOW | O_CLOEXEC` + `fstat` `S_ISREG`, and block `.ssh` exposure.
- **OpenURI log privacy**: `PortalOpenUri` must log via `DocumentsLogic.formatOpenUriLogLabel()`, preserving `:port` only for loopback URIs while stripping userinfo, path, query, and fragment.
- **Opt-in Android FileChooser gate**: export `GTK_USE_PORTAL=1` and `GDK_DEBUG=portals` ONLY when opt-in `/run/user/0/portal-use-android-filechooser` exists and neither external projection nor Aquicast is active.
- **Anti-portal recursion & safe argv**: spawned `zenity`/`kdialog` always set `GTK_USE_PORTAL=0` and `GDK_DEBUG=no-portals`, shell-quote all argv tokens, terminate `kdialog` flags with `--`, guard cancellation against PID reuse via `PortalFileChooserLogic.CancelGate`, and read output files via `O_NOFOLLOW` + `fstat`.
- **Xwayland Zink opt-out & Lavapipe append**: `XwaylandSupervisor` must unset `LD_PRELOAD MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER DISPLAY` and export `ORONIX_DISABLE_ZINK_SHIM=1`; `DesktopEntryLogic.buildLaunchScript()` must append `GuestConfigLogic.LVP_VK_ICD` (`lvp_icd.aarch64.json`) on X11 paths.
- **X11 serialization**: all XDND handshakes must hold `X11_DND_LOCK`; soft-keyboard virtual-modifier shortcuts targeting X11 windows must route via `X11ImeBridge.runOrdered()`.
- **Clipboard privacy & primary-selection isolation**: `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` stay off by default (`g_allow_data_control = 0`, opt-in `PrefsStore.isAllowDataControl`); `zwp_primary_selection_v1` never emits `CB_CLIP_*` to Android and stays hidden from Box64 (`c->is_box64`).
- **Pure-JVM zero-Android boundary (Gate 5)**: `DbusCodec`, `DocumentsLogic`, `PortalFileChooserLogic`, `ClipboardLogic`, `DndLogic`, `X11WireCodec`, and `XdndClientSession` must contain zero `android.*` references.

## 4. Why & Footguns

- **Removing `ORONIX_DISABLE_ZINK_SHIM=1` breaks Xwayland**: `janux/src/jx_elf.c` (`maybe_restore_zink_preload()`) restores `/run/user/0/libzinkkopper.so` into `LD_PRELOAD` for glibc ELFs whenever a hardware Vulkan/Zink env is active; `XwaylandSupervisor` relies on this env opt-out to stay clean.
- **Why X11 apps need `LVP_VK_ICD` appended**: `xwayland-satellite -glamor none` provides no DRI3 hardware WSI; appending `lvp_icd.aarch64.json` lets X11 Vulkan clients fall back to Lavapipe without breaking Wayland hardware ICDs.
- **Never call `ClipData.Item.coerceToText()` on `image/*` URIs**: Android stringifies the `content://` URI into plain text and corrupts guest pastes; `WaylandClipboardBridge` checks MIME/URI before taking the text fast-path.
- **XTEST slave keycode & WPS pacing traps**: allocating a keycode used by modifiers or occupied on the XTEST slave device breaks typing, so `X11ImeBridge` queries every keyboard device and paces commits one character at a time for WPS's Qt5 XEmbed shell.
- **`kdialog` filter & leading-dash filename traps**: always pass `--` before paths in `buildKdialogArgv()` and keep `*` in name filters so Qt's `kdialog.cpp` classifies them as name filters rather than MIME filters.
- **Never omit `MSG_CMSG_CLOEXEC` in `PortalOpenUri`**: received guest FDs must stay close-on-exec and pass rootfs `S_ISREG` checks before wrapping into Android `ParcelFileDescriptor`s.

## 5. Verification

```bash
# Architecture gates + pure-JVM tests (DbusCodec, DocumentsLogic, PortalFileChooserLogic, ClipboardLogic, DndLogic, X11WireCodec)
make test-java

# Targeted pure-JVM runs
java -cp build/test-classes today.honkai.oronix.portal.DbusCodecTest
java -cp build/test-classes today.honkai.oronix.portal.DocumentsLogicTest
java -cp build/test-classes today.honkai.oronix.portal.PortalFileChooserLogicTest
java -cp build/test-classes today.honkai.oronix.x11.ClipboardLogicTest
java -cp build/test-classes today.honkai.oronix.x11.DndLogicTest
java -cp build/test-classes today.honkai.oronix.x11.X11WireCodecTest

# Host C Wayland clipboard & primary-selection isolation suites
make test-jni
./build/wl_clipboard_test && ./build/wl_primary_selection_test
```
