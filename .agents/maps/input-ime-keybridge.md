<!-- owns: app/java/today/honkai/oronix/input/ -->
<!-- tests: make test-java && make test-jni -->

# Input, IME, Shortcuts & KeyBridge

Touch, relative trackpad, stylus/tablet, captured mouse, modifier rail, single-screen hardware-keyboard IME policy, soft-keyboard virtual-modifier shortcut routing, keybinding/remap engine, and optional zero-permission `Oronix KeyBridge` companion IPC. (Gamepad files are covered in `.agents/maps/audio-gamepad-usb.md`.)

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/java/today/honkai/oronix/input/ImePolicyLogic.java`, `app/java/today/honkai/oronix/input/WaylandInputConnection.java`, `app/java/today/honkai/oronix/input/WaylandImeController.java`, `app/java/today/honkai/oronix/input/WaylandImeHost.java`, `app/java/today/honkai/oronix/input/FloatingImeButton.java` | Single-screen `localHwKbdImeWindow` 3-state policy, soft-keyboard virtual-mod shortcuts & floating IME button |
| `app/java/today/honkai/oronix/input/KeybindingLogic.java`, `app/java/today/honkai/oronix/input/WaylandKeyboardController.java`, `app/java/today/honkai/oronix/input/WaylandKeyHost.java`, `app/java/today/honkai/oronix/input/HardwareKeyboardObserver.java` | Shortcuts (`TOGGLE_IME`), physical key remapping, `onKeyPreIme()` state & hardware keyboard observer |
| `app/java/today/honkai/oronix/input/KeyBridgeLogic.java`, `app/java/today/honkai/oronix/input/KeyBridgeProtocol.java`, `app/java/today/honkai/oronix/input/KeyBridgeVerifier.java`, `app/java/today/honkai/oronix/input/KeyBridgeClient.java`, `app/java/today/honkai/oronix/input/KeyBridgeHost.java` | Frozen Binder IPC v1 client/codec/verifier & `ModWatermark` for `Era-Nova/oronix-keyboard` companion |
| `app/java/today/honkai/oronix/input/ModifierRailLogic.java`, `app/java/today/honkai/oronix/input/WaylandModifierRailView.java`, `app/java/today/honkai/oronix/input/ModifierBarTouchBinder.java` | Virtual modifier rail state, sticky/hold tracking (`actedDuringHold`) & touch binder |
| `app/java/today/honkai/oronix/input/WaylandInputLogic.java`, `app/java/today/honkai/oronix/input/WaylandInputController.java`, `app/java/today/honkai/oronix/input/WaylandPointerController.java`, `app/java/today/honkai/oronix/input/TouchEmulationController.java`, `app/java/today/honkai/oronix/input/CapturedMouseController.java` | Unified touch/pointer dispatch & Android pointer-capture mouse controller |
| `app/java/today/honkai/oronix/input/TrackpadLogic.java`, `app/java/today/honkai/oronix/input/TrackpadGestureController.java`, `app/java/today/honkai/oronix/input/TrackpadSessionAdapter.java` | Relative trackpad acceleration, gestures & touchpad session adapter |
| `app/java/today/honkai/oronix/input/GraphicsTabletLogic.java`, `app/java/today/honkai/oronix/input/StylusSessionController.java`, `app/java/today/honkai/oronix/input/ExternalStylusController.java`, `app/java/today/honkai/oronix/input/OplusPencilReceiver.java` | Stylus/tablet pressure/tilt protocol & vendor pencil button hooks |
| `app/java/today/honkai/oronix/core/CompanionPackageVerifier.java`, `app/java/today/honkai/oronix/display/TouchpadStartMenu.java`, `app/java/today/honkai/oronix/ui/KeyRecorderDialog.java` | Cross-refs: shared APK signer verifier, start-menu focus/IME handoff & shortcut recorder |

## 2. Runtime Flow & Contracts

```text
Android View / KeyBridge (Binder ONEWAY 60B)
  ├─► onKeyPreIme() (ImePolicyLogic + KeybindingLogic.RuntimeState, CJK composing guard)
  ├─► WaylandKeyboardController (ModWatermark + computeEffectiveDepressed) -> WaylandServer
  └─► WaylandInputConnection (soft-kbd virt-mod shortcuts / COMMIT_DELTA) -> zwp_text_input_v3 | X11ImeBridge
```

### Single-Screen `localHwKbdImeWindow` 3-State Policy

- Active strictly in single-screen `android_ime` mode (inactive in `direct` mode; synced in `ConfigBundleLogic`), gated via `ImePolicyLogic.shouldAllowAutoImeWindow`, `shouldShowFloatingImeButton`, and `shouldKeepManualOverrideWhenImeHidden`.
- `off` (default): hides IME window while a hardware keyboard is attached.
- `manual`: draggable `FloatingImeButton` toggle (including active `zwp_text_input_v3` editors).
- `auto`: text-input focus & tap-reshow candidate bar, retaining the floating button for X11 and non-text-input windows.

### Global `TOGGLE_IME` & Keybinding Storage

- Global `KeybindingLogic.Action.TOGGLE_IME` (default `DISABLED`, presets `Ctrl+Alt+K`/`I`/`O`) works across `WaylandActivity`, `DesktopHostActivity`, and `TouchpadControllerActivity`; `PrefsStore` stores `v1` delta-encoded configs in a `volatile` cache.

### `onKeyPreIme()` & Soft-Keyboard Virtual-Modifier Routing

- `WaylandView`, `TrackpadView`, and `TouchpadStartMenu`'s `searchEt` run `onKeyPreIme()` via `ImePolicyLogic.shouldInterceptKeyPreIme` + `KeybindingLogic.RuntimeState.shouldForcePreIme` (16-slot paired `UP` tracking + CJK `isImeComposing()` guard).
- Soft-keyboard virtual-mod shortcut routing (`evaluateComposingShortcut`, `evaluateCommitShortcut`, `resolveVirtualModDelete*`, `COMMIT_DELTA`) runs across both `WaylandActivity` and `TouchpadControllerActivity` (both `zwp_text_input_v3` and manual/X11 IME).
- Gates composing intercepts on `NON_SHIFT_VIRT_MODS` with 250 ms locked-mod `restartInput` debounce + `onVirtualModifiersCleared()` flush + `isInBatchEdit()` deferral.
- Marks `actedDuringHold` via `ModifierRailLogic.onNonModifierKeyCompleted()`, isolates plain-text fallbacks onto `sendPlainKey()`, and preserves FIFO ordering via `X11ImeBridge.runOrdered()` when X11 IME is busy.

### Optional `Oronix KeyBridge` Companion (`Era-Nova/oronix-keyboard`)

- Standalone zero-permission APK (`today.honkai.oronix.keybridge`, `0` `INTERNET`, `canRetrieveWindowContent="false"`, ~50 KiB release, frozen Binder IPC v1, `PROTOCOL_VERSION=1`, `versionCode >= 27`) sharing release signing cert and 4 vendored contract classes (`make check-sync`).
- `KeyBridgeClient` runs sync `registerSession`/`getStatus` off the main thread (`ipcExec`), enforces monotonic `lastKeySeq` and `activeHostAttachedAtMs` host-switch guards.
- Pairs with `KeyBridgeLogic.ModWatermark` (in `WaylandKeyboardController` & `KeyRecorderDialog`) + `KeybindingLogic.computeEffectiveDepressed()` cross-channel remap synthesis.

## 3. Hard Invariants

### Manifest & Accessibility Hygiene (Gate 7)

- `app/AndroidManifest.xml` and `build/oronix.apk` MUST declare **ZERO** `BIND_ACCESSIBILITY_SERVICE` / `AccessibilityService` — only `<queries><package android:name="today.honkai.oronix.keybridge"/></queries>`.
- Isolating Accessibility in a zero-network companion UID avoids sideload restricted-settings friction and keeps cross-app keystrokes out of Oronix's `--no-sandbox` UID.

### KeyBridge Peer Verification & Scope Ceiling

- **Bidirectional peer verification**: `KeyBridgeProtocol` enforces `KeyBridgeVerifier.verifyPeer()` (delegating to `CompanionPackageVerifier`: single-package UID + `checkSignatures` + symmetric SHA-256 `MessageDigest.isEqual` under `clearCallingIdentity()`) **before** reading Parcel bytes.
- **Companion-owned `maxAllowedScope` ceiling**: enforced by `KeyBridgeHub` (default `SCOPE_SHORTCUTS`) under a pure leaf `lock` (never held across Binder/framework calls), with lockscreen/screen-off gate (`KeyguardManager`/`PowerManager`), `WindowGate` (`windowId >= 0`), and `SCOPE_ALL` fullscreen-only / multi-window downgrade.

### System-Key Allowlist & Payload Safety

- **27-key permanent system allowlist**: `HOME`, `BACK`, `CALL`, `ENDCALL`, `VOLUME_*`, `POWER`, `CAMERA`, `HEADSETHOOK`, `MEDIA_*`, `MUTE`, `APP_SWITCH`, `ASSIST`, `BRIGHTNESS_*`, `SLEEP`, `WAKEUP`, `VOICE_ASSIST`, and `ALL_APPS` are never intercepted.
- Validated `customRules` (`<=8`, `MAX_KEYCODE=1024`), `InterceptorState` 32-slot anti-stuck-key tracking, `DeathRecipient` + `onUnbind`/`onDestroy` cleanup, and `FLAG_ONEWAY` 60-byte primitive key payloads.

### Package & Settings Boundaries

- `input/` must never import `store/`; all 7 non-gamepad `*Logic` classes stay pure-JVM (registered in `tools/check-arch.sh` & `Makefile`).
- Keep local hardware keyboard mode, shortcuts, remapping, and KeyBridge under **Hardware Keyboard & Shortcuts** (`SECTION_KEYBINDINGS`), distinct from **On-Screen Keyboard** (`SECTION_IME_MODE`).

## 4. Why & Footguns

### Focus & Soft-Keyboard Traps

- **`TouchpadStartMenu` stuck-modifier trap**: opening it must save capture state and emit `WaylandServer.setFocus(activeWinId, false)` so held opening-chord modifiers never stick in `libwlbridge.so`.
- Pre-focus `searchEt` with `setShowSoftInputOnFocus(false)` when a hardware keyboard is active (preserving first-char CJK composition), and restore focus + virtual modifiers on close.
- **Auto-cap shift & Emoji surrogate pairs**: strip auto-cap `'A'..'Z'` shift under non-Shift virtual mods (else `Ctrl+c` becomes `Ctrl+Shift+C`), and intercept `deleteSurroundingTextInCodePoints` **before** UTF-16 conversion so line-start and Emoji surrogate pairs delete cleanly.

### Composition, Multi-Channel & Virtual Device Traps

- **CJK composition guard**: `onKeyPreIme()` must consult `isImeComposing()` and keep 16-slot paired `UP` tracking via `shouldForcePreIme` so composing strokes aren't stolen and released keys never leak orphaned `UP` events.
- **Cross-channel modifier drift**: merge Android `View` dispatch and KeyBridge Binder keys via `ModWatermark` + `computeEffectiveDepressed()`.
- **Virtual device false positives**: keep `HardwareKeyboardObserver` aligned with `GamepadLogic.isNonPhysicalVirtualInputDevice()` so OEM `uinput*` daemons don't masquerade as physical keyboards.

## 5. Verification

```bash
# Pure-JVM input/IME/KeyBridge tests + Gate 5 (zero-Android) + Gate 7 (Manifest hygiene)
make test-java

# Native Wayland input, pointer-constraints, tablet & cursor C tests
make test-jni
make build/wl_input_gestures_test && ./build/wl_input_gestures_test
make build/wl_pointer_constraints_test && ./build/wl_pointer_constraints_test
make build/wl_tablet_cursor_test && ./build/wl_tablet_cursor_test
```

### Pure-JVM & Companion Contract Coverage

- Pure-JVM tests (`app/test/today/honkai/oronix/input/`): `ImePolicyLogicTest.java`, `KeybindingLogicTest.java`, `KeyBridgeLogicTest.java`, `ModifierRailLogicTest.java`, `TrackpadLogicTest.java`, `WaylandInputLogicTest.java`, `GraphicsTabletLogicTest.java`.
- Companion sync check: `make check-sync` in `Era-Nova/oronix-keyboard` verifies the 4 vendored contract classes (`CompanionPackageVerifier`, `KeyBridgeLogic`, `KeyBridgeProtocol`, `KeyBridgeVerifier`). See also `docs/keyboard-and-ime.md`.
