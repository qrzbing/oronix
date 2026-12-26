<!-- owns: app/jni/wayland/ -->
<!-- tests: make test-jni -->

# Wayland Compositor (`libwlbridge.so`)

Modular zero-dependency rootless Wayland compositor mapping each `xdg_toplevel` 1:1 to an Android `ANativeWindow` and popups, subsurfaces, and cursors to child `ASurfaceControl` layers.

## 1. Scope & Key Files

| Path | Role |
| :--- | :--- |
| `app/jni/wayland/wl_types.h`, `app/jni/wayland/wlbridge_priv.h` | Core compositor structs (`wl_client`, `wl_win`, `wl_popup`, `wl_sel`), shared globals & inline helpers |
| `app/jni/wayland/wlbridge.c`, `app/jni/wayland/wl_wire.h`, `app/jni/wayland/wl_wire.c` | Main `poll()` server loop, client lifecycle, vsync dispatch & Wayland wire codec |
| `app/jni/wayland/wl_cb.c`, `app/jni/wayland/wl_log.h`, `app/jni/wayland/wl_log.c` | Deferred JNI callback queue (`g_cbs`, `drain_cbs()`) & 32 KiB static BSS ring log |
| `app/jni/wayland/wl_present.c`, `app/jni/wayland/wl_subsurface.c`, `app/jni/wayland/wl_popup.c` | Frame presentation, 1-slot dmabuf Mailbox (root + subsurface `g_nsub_mbs`) & popup holding/stacking |
| `app/jni/wayland/wl_shell.h`, `app/jni/wayland/wl_shell.c` | `xdg_wm_base`, `xdg_toplevel`, `xdg_decoration`, modal/limits & activation tokens |
| `app/jni/wayland/wl_seat.h`, `app/jni/wayland/wl_seat.c`, `app/jni/wayland/wl_pointer.c` | Seat, keyboard, `zwp_text_input_v3` IME, relative/locked pointer & tablet/gesture dispatch |
| `app/jni/wayland/wl_cursor.c`, `app/jni/wayland/wl_cursor_raster.c`, `app/jni/wayland/wl_data.c` | Hardware/software cursor rasterization, `wl_data_device`, `ext_data_control` & `zwp_primary_selection_v1` |
| `app/jni/wayland/wl_dispatch.c`, `app/jni/wayland/wl_dispatch_surface.c`, `app/jni/wayland/wl_dispatch_input.c` | Protocol request routers (core globals, surfaces/buffers/dmabuf, input/seat) |
| `app/jni/wayland/wl_jni.c`, `app/jni/wayland/wl_jni_input.c`, `app/jni/wayland/wl_jni_data.c` | JNI entrypoints (`nativeStart`, `nativeVsync`, XKB keymap fd, input/IME & clipboard/DnD) |
| `app/jni/wayland/oronix_wm_proto.h`, `app/jni/wayland/wl_wm_ipc.h`, `app/jni/wayland/wl_wm_ipc.c` | `oronix-wm-v1` external Linux WM binary IPC bridge over `/run/user/0/oronix-wm.sock` |
| `app/java/today/honkai/oronix/WaylandServer.java` | Pinned root JNI anchor (lazy-loads `libwlbridge.so` via private static holder) |
| `app/jni/gpu/wlgpu_sc.c`, `app/jni/gpu/wlgpu_present.c`, `app/jni/gpu/wlgpu_stream.c` | Cross-ref GPU/sink units linked into `libwlbridge.so` (owned by `.agents/maps/gpu-drivers.md`) |

## 2. Runtime Flow & Contracts

```text
Wayland client -> wl_dispatch*.c (under g_lock) -> queue_cb / dmabuf_present_req
  ├─► wl_shm       -> wlgpu_present_shm / ANativeWindow (outside g_lock)
  ├─► linux-dmabuf -> 1-slot Mailbox -> wlgpu_present_rect[_try] -> AHB -> ASurfaceControl
  ├─► Aquicast/WM  -> wlgpu_stream.c (lazy-dlopen EGL/GLES2 atlas sink) + wl_wm_ipc.c
  └─► Java events  -> g_cbs drained by wl_cb.c:drain_cbs() strictly outside g_lock
```

### 1-Slot Non-Blocking dmabuf Mailbox & Slot Timeouts

- Root windows (`w->mb_buf`, paced and uncapped commits) and `wl_subsurface` (`sub->mb_buf`, counted in `g_nsub_mbs`) share 1-slot Mailbox coalescing (`max_busy = 3`, `age < 500 ms`).
- Pipelining 2 pending `ASurfaceTransaction`s alongside `cur_slot` eliminates 120/144 Hz `on_tx_complete` stop-and-wait bubbles without blocking `server_loop`.
- `app/jni/gpu/wlgpu_sc.c` uses explicit `pick_slot(..., wait_ms, ...)` to isolate 40 ms SHM/RGBA cursor waits from 100 ms blocking dmabuf waits.
- `wlgpu_win_cancel_wait()` bumps atomic `detach_gen` so in-flight presents abort (`WLGPU_PRESENT_ABORTED`) on detach or destroy.

### `wp_presentation` v1 (`G_PRESENTATION`) Contract

- Consumes full 64-bit `CLOCK_MONOTONIC` nanoseconds via `WaylandServer.onVsync(int, long)` -> `nativeVsync(int, long)` and `drain_external_vsyncs_locked()`.
- Always reports `seq = 0` and never fabricates `HW_CLOCK` (`flags = VSYNC` on physical displays, `0` on Aquicast streams).
- Couples promotion/discard directly to Mailbox (`mb_pres_fb`), popup held frames (`held_pres_fb`), `win_can_present_vsync()` (discarding culled Aquicast windows), `sub_in_committed_tree()`, and `attach_seq` ABA guards.
- Keeps `c->pres_fb_inflight == 0` strictly O(1) with zero `clock_gettime` calls or object-table scans.

### Stream Pointer Lock, IME & 32 KiB Ring Log

- Stream Pointer Lock (`nativeStreamSetPointerLock`) activates `zwp_locked_pointer_v1` only after browser confirmation and suppresses phantom relative deltas while unlocked.
- Preserves lock across quiet encoder reopens, invalidates `ptr_view_valid` on geometry/scale/stream changes, and reverse-maps `stream_fit_*` letterbox input after popup hit-testing.
- `zwp_text_input_v3` (`app/jni/wayland/wl_seat.c`, `app/jni/wayland/wl_jni_input.c`) applies `utf8_floor_boundary` cursor clamping and explicit `preedit_string(NULL, 0, 0)` clearing.
- `app/jni/wayland/wl_log.c` mirrors `OronixWL` logs (`wl_display.error`, rate-limited dmabuf failures, one-shot per-window first-frame summaries) into a 32 KiB static BSS ring, Modified-UTF-8 sanitized for JNI (`WaylandServer.recentNativeLogs()` without eager `.so` loading) for OEM ROMs that suppress `logcat`.

## 3. Hard Invariants

### Lock Hierarchy & `g_lock` Decoupling

- **`g_lock` MUST NEVER be held across GPU/Vulkan/EGL, Binder/`ASurfaceControl`, JNI callbacks, or blocking I/O** (`app/test/wl_glock_decouple_test.c`).
- `g_lifecycle_lock` serializes `nativeInitGpu`, `nativeStart`, and `nativeStop` outside `g_lock`.
- `g_vk_caps` serves lock-free status queries; `g_vk_err_lock` and `g_wl_log_lock` are pure **leaf mutexes** (`app/test/wl_log_test.c`).
- Per-layer `wlgpu_win.op_lock` is never acquired under `g_lock`; `wlgpu_win.lock` is a leaf mutex; `WaylandServer.class -> TurnipStore.HOST_SYSVK_LOCK` stays acyclic.

### Mailbox & Surface Destruction Hygiene

- **`sub_mailbox_discard()` is mandatory** on `wl_surface.destroy` (self + `p_stack`/`c_stack` children) and `client_destroy()` so no dangling buffer ref or stuck `g_nsub_mbs` count survives.
- `WaylandServer.requestClose()` marshals `markCloseRequested`/`notifyWindowChanged` onto `MAIN` to prevent off-thread UI view-tree poisoning.
- Active external `WaylandPresentation` surfaces are shielded from Aquicast preemption in C via `external_vsync` + `attach_pending`.
- `wl_shm_pool.create_buffer`/`resize` validate signed `off/w/h/st > 0` before `uint64_t` overflow-safe bounds checks (`WL_SHM_ERROR_INVALID_FORMAT`/`INVALID_STRIDE`/`INVALID_FD`), `wl_surface.frame` uses a 16-slot zero-heap FIFO array (`WL_MAX_FRAME_CBS`), `set_buffer_scale(<= 0)` emits `WL_SURFACE_ERROR_INVALID_SCALE`, and nested `sync -> desync` subsurfaces flush `has_sync_cached` on ancestor commit or `set_desync`.

### Clipboard, Primary Selection & Binary Linkage

- **`ext_data_control_manager_v1` / `zwlr_data_control_manager_v1` are OFF by default** (`g_allow_data_control = 0`, opt-in via `PrefsStore.isAllowDataControl`) to block unfocused background clipboard snooping while preserving focused `wl_data_device` copy/paste.
- **`zwp_primary_selection_v1` (`g_prim_sel`) is strictly isolated** from Android's clipboard (never emits `CB_CLIP_*`) and hidden from Box64 (`c->is_box64`).
- **`libwlbridge.so` MUST have 0 static `DT_NEEDED` on `libEGL`, `libGLESv2`, or `libvulkan`** (`Makefile` `android-bins`) and 16 KB page alignment.
- `WaylandServer` stays pinned in `today.honkai.oronix` and lazy-loaded so `MainActivity` cold start maps zero bridge `.so`s.

## 4. Why & Footguns

### XKB Keymap `O_RDONLY` Staging & Linux `< 6.7` `F_SEAL_WRITE` Trap

- `app/jni/wayland/wl_jni.c` (`wl_create_keymap_fd_ex`) stages an `O_WRONLY` file next to `g_sock_path`, calls `fchmod(0400)`, reopens `O_RDONLY | O_NOFOLLOW` with `fstat` inode verification, and immediately unlinks it.
- Falls back to a `F_SEAL_FUTURE_WRITE | F_SEAL_SEAL` memfd when SELinux blocks `/proc/self/fd` reopen.
- **NEVER add `F_SEAL_WRITE` to an `O_RDWR` memfd**: Linux `< 6.7` kernels reject client `mmap(PROT_READ, MAP_SHARED)` with `-EPERM`, breaking Electron 43 / Chromium XKB keymap loading.

### Performance & Linkage Footguns

- Never revert root or subsurface dmabuf commits to synchronous `wlgpu_present_rect` on the main Wayland loop: 120/144 Hz displays immediately stall on `on_tx_complete`.
- Preserve `g_hud_enabled == 0` relaxed atomic checks and `c->pres_fb_inflight == 0` fast skips so normal frames incur zero extra syscalls or scans.
- Never add `-lEGL`, `-lGLESv2`, or `-lvulkan` to `libwlbridge.so`: breaks `android-bins` and eagerly pulls vendor GPU drivers into cold startup.
- Keep `app/jni/wayland/oronix_wm_proto.h` hot-path frames strictly `read()`/`write()` (`SCM_RIGHTS` only once per `ORWM_C2H_OVERLAY_ATTACH`) for zero `janux` `SIGSYS` traps.

## 5. Verification

```bash
# Run all Wayland C suites + GPU/audio/pty/gamepad host C tests
make test-jni

# Run targeted Wayland C suites (reuses cached build/libwlcore_host.a)
make build/wl_glock_decouple_test && ./build/wl_glock_decouple_test
make build/wl_primary_selection_test && ./build/wl_primary_selection_test
make build/wl_log_test && ./build/wl_log_test
make build/wl_stream_test && ./build/wl_stream_test
make build/wl_wm_ipc_test && ./build/wl_wm_ipc_test
```

### Host Wayland C Test Suites (`app/test/`)

- Harness & stubs: `app/test/wl_test_harness.c`, `app/test/wl_test_harness.h`, `app/test/wl_jni_exports.h`, `app/test/stubs/`.
- Core, conformance & locks: `app/test/wl_glock_decouple_test.c`, `app/test/wl_log_test.c`, `app/test/wl_opaque_region_test.c`, `app/test/wl_xdg_dialog_test.c`, `app/test/wl_protocol_conformance_test.c`.
- Input & clipboard: `app/test/wl_pointer_constraints_test.c`, `app/test/wl_input_gestures_test.c`, `app/test/wl_cursor_test.c`, `app/test/wl_tablet_cursor_test.c`.
- Selection, display & desktop: `app/test/wl_clipboard_test.c`, `app/test/wl_primary_selection_test.c`, `app/test/wl_hud_test.c`, `app/test/wl_external_display_test.c`.
- Streaming & WM IPC: `app/test/wl_stream_test.c`, `app/test/wl_desktop_proto_test.c`, `app/test/wl_desktop_sink_test.c`, `app/test/wl_wm_ipc_test.c`.

### Binary & DEX Contract Gates

- `make android-bins` asserts 0 static `DT_NEEDED` on `libEGL`/`libGLESv2`/`libvulkan` and 16 KB ELF alignment.
- `make apk` runs `tools/verify-dex-contracts.py` against `WaylandServer` JNI callbacks and native methods.
