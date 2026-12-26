<!-- owns: app/jni/audio/, app/jni/gamepad/, app/java/today/honkai/oronix/usb/ -->
<!-- tests: make test-jni && make test-java -->

# Audio, Gamepad & USB OTG / Storage

PulseAudio TCP v21 <-> AAudio playback & opt-in mic capture (`libpabridge.so`), virtual evdev/hidraw gamepad bridge (`libgpbridge.so`), opt-in `Oronix UsbBridge` OTG broker (`UsbServer`), and zero-restart hot-plug removable USB storage (`/mnt/usb`).

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/jni/audio/pabridge_priv.h`, `app/jni/audio/pabridge.c`, `app/jni/audio/pa_proto.c`, `app/jni/audio/pa_aaudio.c`, `app/jni/audio/pa_dsp.c`, `app/jni/audio/pa_cmd.c` | PulseAudio native TCP v21 server (`libpabridge.so`): 256B cookie, DSP, AAudio playback & `g_rec_hub` mic |
| `app/java/today/honkai/oronix/PulseServer.java`, `app/java/today/honkai/oronix/platform/AudioFocusController.java`, `app/java/today/honkai/oronix/platform/AudioFocusLogic.java` | Root JNI anchor (lazy-loaded) + audio focus & dynamic `MICROPHONE` FGS mode policy |
| `app/jni/gamepad/gpbridge.c`, `janux/include/jx_vinput_proto.h`, `janux/src/jx_vinput.c` | Virtual evdev/hidraw daemon (`libgpbridge.so`), frozen `OXGP` wire contract & guest interceptor |
| `app/java/today/honkai/oronix/GamepadServer.java`, `app/java/today/honkai/oronix/input/GamepadLogic.java`, `app/java/today/honkai/oronix/input/GamepadApi31.java` | Root JNI anchor (lazy-loaded), device classification & API 31+ `VibratorManager` rumble |
| `app/java/today/honkai/oronix/usb/UsbBridgeLogic.java`, `app/java/today/honkai/oronix/usb/UsbServerLogic.java`, `app/java/today/honkai/oronix/usb/UsbStorageLogic.java` | Pure-JVM USB companion policy, VFS/broker protocol & `/mnt/usb` symlink planner |
| `app/java/today/honkai/oronix/usb/UsbBridgeProtocol.java`, `app/java/today/honkai/oronix/usb/UsbBridgeVerifier.java`, `app/java/today/honkai/oronix/usb/UsbBridgeClient.java` | Zero-wake Binder IPC v1 client & peer signer verifier for `today.honkai.oronix.usbbridge` |
| `app/java/today/honkai/oronix/usb/UsbVfsManager.java`, `app/java/today/honkai/oronix/usb/UsbServer.java`, `app/java/today/honkai/oronix/usb/UsbStorageManager.java` | Symlink-safe `/dev/bus/usb` + `/sys` + udev projection, `SOCK_SEQPACKET` broker & hot-plug `/mnt/usb` |
| `janux/include/jx_vusb_proto.h`, `janux/src/jx_vusb.c`, `app/jni/pty/ptybridge.c` | Cross-refs: frozen `USB1` wire contract, guest USB interceptor & `SCM_RIGHTS` / `usb-sdl-hid` helpers |

## 2. Runtime Flow & Contracts

```text
Audio:   Guest PA TCP v21 (256B cookie) -> libpabridge.so -> AAudio playback / shared g_rec_hub mic
Gamepad: Android InputDevice -> GamepadServer -> libgpbridge.so <-> oxvd: AF_UNIX <-> janux/src/jx_vinput.c
USB OTG: Guest /dev/bus/usb | oronix-usb -> /run/user/0/usb.sock (SEQPACKET+SCM_RIGHTS) -> UsbServer -> UsbBridge
Storage: Android StorageManager/media -> UsbStorageManager -> /mnt/.android-storage + <no_backup>/usb-storage:/mnt/usb
```

### Audio (`PulseServer`, `libpabridge.so`, `AudioFocusLogic`)

- PulseAudio native TCP v21 (`oronix-sink` / `oronix-source`, 48 kHz default, max 16 clients / 12 playback / 4 record streams) backed by AAudio.
- Opt-in mic capture runs one shared AAudio hub (`g_rec_hub`) fanned out across concurrent guest recorders.
- Packed 64-bit atomics (`g_mic_state`, `g_mic_preset_state`, `g_source_state`) synchronize tear-free hot-plug/mute/preset/kill-switch state with instant `AAUDIO_CALLBACK_RESULT_STOP` on disable.
- `AudioFocusLogic.desiredFgsMode` drives least-privilege dynamic API 30–35 `FOREGROUND_SERVICE_TYPE_MICROPHONE` in `LinuxService`.

### Gamepad (`GamepadServer`, `libgpbridge.so`, `jx_vinput_proto.h`)

- Projects virtual `/dev/input/event*` (major 13, minor 64+) and `/dev/hidraw*` (major 240) + uevent + `FF_RUMBLE`.
- Uses abstract `AF_UNIX` client bind addresses `oxvd:<e|h><idx><r|w>:<16-hex-cookie>` (stateless across `dup`/`fork`/`execve`/`SCM_RIGHTS`, carries open mode & linearizes pending `write(EV_FF)` before control ioctls).

### USB OTG (`UsbServer`, `Era-Nova/oronix-usbbridge`) & Hot-Plug Storage

- Standalone zero-network companion APK (`today.honkai.oronix.usbbridge`, frozen Binder IPC v1, `PROTOCOL_VERSION=1`, companion-owned policy ceiling `off`/`ask`/`allow_attach`, pure-C11 Linux CLIs `oronix-usb`, `oronix-usb-serial`, `oronix-usb-flash`).
- Shares release signing cert, 4 vendored Java contract classes (`CompanionPackageVerifier`, `UsbBridgeLogic`, `UsbBridgeProtocol`, `UsbBridgeVerifier`), and `jx_vusb_proto.h` (`make check-sync` & `make verify-apk`).
- Zero-cost when disabled: `UsbServer` allocates 0 threads, 0 sockets, and 0 Binder connections unless USB Bridge is enabled AND an instance registers.
- `UsbVfsManager` projects symlink-safe `/dev/bus/usb`, `/sys/bus/usb/devices`, `/run/udev/data/c189:*`, and `/sys/dev/char/189:*` (cleanly sharing `vinput` dirs when gamepad is active).

### USB Broker Protocol & Hot-Plug `/mnt/usb`

- Per-instance `SOCK_SEQPACKET` + `SCM_RIGHTS` broker speaks `jx_vusb_proto.h` (`VUSB_OP_OPEN`/`LIST`/`REQ_PERM`/`STATUS`/`SUBSCRIBE_UEVENT`) on `/run/user/0/usb.sock`.
- Pushes live `NETLINK_KOBJECT_UEVENT` datagrams non-blockingly via `PtyBridge.sendUnixPacketNoWait` (capped at **16 subscribers/instance**).
- Opt-in `<rtDir>/usb-sdl-hid` marker instructs `app/jni/pty/ptybridge.c` to export `SDL_HINT_HIDAPI_LIBUSB=1`.
- `UsbStorageManager` projects validated `/storage/<UUID>` volumes live without instance restart via `/mnt/.android-storage` + atomic symlink-only `<no_backup>/usb-storage/<runtimeId>:/mnt/usb`.

## 3. Hard Invariants

### Audio Privacy, Cookie & Concurrency

- **256-byte `0600` random cookie** (`PA_COOKIE_LEN = 256`, 5 s auth timeout) required before any PulseAudio command (`app/jni/audio/pabridge.c`, `app/jni/audio/pa_cmd.c`).
- **Mic disabled by default**: requires opt-in + runtime `RECORD_AUDIO` + dynamic `MICROPHONE` FGS, exposing a foreground notification badge, one-tap `Disable Mic` kill-switch, and `AppLogStore` audit events.
- **`MIC_CFG_LOCK` & Dekker barrier**: `MIC_CFG_LOCK` is a leaf lock protecting `setMicConfig` (never blocks UI on `nativeStop()`); `g_rec_hub` enforces a Dekker `SEQ_CST` RT callback barrier across concurrent recorders.

### USB Security, Kill-Switch & Locking

- **Zero USB permissions in main APK**: `app/AndroidManifest.xml` declares zero USB permissions — only `<queries><package android:name="today.honkai.oronix.usbbridge"/></queries>`.
- **1-tap Disconnect USB kill-switch**: `LinuxService` action `ACTION_DISABLE_USB` immediately triggers `UsbServer.disconnectAllSessions()` and disconnects `UsbStorageManager`.
- **Leaf locking & caps**: `UsbStorageManager.LOCK` is never held across `StorageManager`, `registerReceiver`, filesystem I/O, or callbacks (0 threads/receivers when inactive); `UsbServer` caps uevent subscribers at 16/instance.
- **Lazy `.so` loading & boundaries**: `PulseServer` and `GamepadServer` stay pinned in `today.honkai.oronix` and lazy-load 16 KB aligned `libpabridge.so` / `libgpbridge.so`; `usb/` never imports `store/`.

## 4. Why & Footguns

### Gamepad Classification & `gpbridge.c` Traps

- **Never classify gamepads via raw `GamepadLogic.isGamepadSource(sources)` alone**: BLE HID keyboards with Consumer Control `ABS_VOLUME` report `SOURCE_JOYSTICK`, and OEM `/dev/uinput` daemons (e.g. `uinput-xiaomi`) advertise broad gamepad/touchscreen/keyboard sources.
- Always use `GamepadServer.isGamepadInputDevice()` / `GamepadLogic.isGamepadDevice()` (unconditional `isOemUinputVirtualDevice()` for `uinput*`, exact `SOURCE_TOUCHSCREEN`, and internal zero-VID/PID alpha-keyboard guards).
- Keep `HardwareKeyboardObserver` aligned via `GamepadLogic.isNonPhysicalVirtualInputDevice()`.
- **Never filter `caps == 0` in `app/jni/gamepad/gpbridge.c`**: `caps` tracks `FF_RUMBLE` capability only, so non-rumble gamepads legitimately have `caps == 0`.

### PulseAudio & USB Coexistence Traps

- **PulseAudio `PA_SOURCE_DYNAMIC_LATENCY` flag bit**: source `DYNAMIC_LATENCY` is `0x0040U`, NOT sink's `0x0080U` (`app/jni/audio/pabridge_priv.h`).
- **Shared `vinput` / `vusb` dir cleanup**: `UsbVfsManager` shares `/run/udev/data` and `/sys/dev/char` with gamepad `vinput`; only prune USB `c189:*` / `189:*` entries so active gamepad nodes stay intact.
- **Companion sync drift**: changes to `UsbBridgeLogic`, `UsbBridgeProtocol`, `UsbBridgeVerifier`, `CompanionPackageVerifier`, or `janux/include/jx_vusb_proto.h` must be synced to `Era-Nova/oronix-usbbridge` (`make check-sync` & `make verify-apk`).

## 5. Verification

```bash
# Native audio, gamepad & ptybridge host C tests
make test-jni
make build/pabridge_latency_test && ./build/pabridge_latency_test
make build/gpbridge_test && ./build/gpbridge_test

# Pure-JVM audio-focus, gamepad & USB tests + arch gate
make test-java

# Guest janux virtual input & USB syscall regression suites
make -C janux test SUITE=vinput
make -C janux test SUITE=vusb
```

### Pure-JVM & Native Test Coverage

- Pure-JVM tests: `app/test/today/honkai/oronix/platform/AudioFocusLogicTest.java`, `app/test/today/honkai/oronix/input/GamepadLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbBridgeLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbServerLogicTest.java`, `app/test/today/honkai/oronix/usb/UsbStorageLogicTest.java`.
- Native C tests: `app/test/pabridge_latency_test.c`, `app/test/gpbridge_test.c`, `janux/test/test_vinput/vinput_guest_test.c`, `janux/test/t_vusb.c`.
