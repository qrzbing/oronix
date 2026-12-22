package today.honkai.oronix;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseIntArray;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * Translates Android touch, mouse, pointer capture, stylus, and keyboard events into
 * Wayland seat/tablet events for WaylandActivity and its popups.
 */
final class WaylandInputController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;
    static final int EVDEV_ESC = 1;
    static final int EVDEV_BACK = 158;
    private static final int EVDEV_FORWARD = 159;
    private static final long MOUSE_NAV_SYNTH_SUPPRESS_MS = 500L;
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int EMU_NONE = 0;
    private static final int EMU_PENDING = 1;
    private static final int EMU_SCROLL = 2;
    private static final int EMU_DRAG = 3;
    private static final int EMU_DONE = 4;
    private static final int TABLET_HOVER = 0;
    private static final int TABLET_DOWN = 1;
    private static final int TABLET_MOVE = 2;
    private static final int TABLET_UP = 3;
    private static final int TABLET_PROX_OUT = 4;
    private static final int TABLET_CANCEL = 5;
    private static final long STYLUS_PROX_OUT_DELAY_MS = 60L;
    private static final String ACTION_OPLUS_PENCIL_DOUBLE_CLICK = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK";
    private static final String ACTION_OPLUS_PENCIL_SINGLE_CLICK = "com.oplus.ipemanager.action.PENCIL_SINGLE_CLICK";
    private static final int KEYCODE_STYLUS_BUTTON_TAIL_CODE = 311;
    private static final int KEYCODE_OPLUS_PENCIL_BTN1 = 756;

    private static final SparseIntArray KEYMAP = new SparseIntArray();
    static {
        KEYMAP.put(KeyEvent.KEYCODE_ESCAPE, 1);
        KEYMAP.put(KeyEvent.KEYCODE_1, 2);  KEYMAP.put(KeyEvent.KEYCODE_2, 3);
        KEYMAP.put(KeyEvent.KEYCODE_3, 4);  KEYMAP.put(KeyEvent.KEYCODE_4, 5);
        KEYMAP.put(KeyEvent.KEYCODE_5, 6);  KEYMAP.put(KeyEvent.KEYCODE_6, 7);
        KEYMAP.put(KeyEvent.KEYCODE_7, 8);  KEYMAP.put(KeyEvent.KEYCODE_8, 9);
        KEYMAP.put(KeyEvent.KEYCODE_9, 10); KEYMAP.put(KeyEvent.KEYCODE_0, 11);
        KEYMAP.put(KeyEvent.KEYCODE_MINUS, 12); KEYMAP.put(KeyEvent.KEYCODE_EQUALS, 13);
        KEYMAP.put(KeyEvent.KEYCODE_DEL, 14);   KEYMAP.put(KeyEvent.KEYCODE_TAB, 15);
        KEYMAP.put(KeyEvent.KEYCODE_Q, 16); KEYMAP.put(KeyEvent.KEYCODE_W, 17);
        KEYMAP.put(KeyEvent.KEYCODE_E, 18); KEYMAP.put(KeyEvent.KEYCODE_R, 19);
        KEYMAP.put(KeyEvent.KEYCODE_T, 20); KEYMAP.put(KeyEvent.KEYCODE_Y, 21);
        KEYMAP.put(KeyEvent.KEYCODE_U, 22); KEYMAP.put(KeyEvent.KEYCODE_I, 23);
        KEYMAP.put(KeyEvent.KEYCODE_O, 24); KEYMAP.put(KeyEvent.KEYCODE_P, 25);
        KEYMAP.put(KeyEvent.KEYCODE_LEFT_BRACKET, 26); KEYMAP.put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27);
        KEYMAP.put(KeyEvent.KEYCODE_ENTER, 28); KEYMAP.put(KeyEvent.KEYCODE_CTRL_LEFT, 29);
        KEYMAP.put(KeyEvent.KEYCODE_A, 30); KEYMAP.put(KeyEvent.KEYCODE_S, 31);
        KEYMAP.put(KeyEvent.KEYCODE_D, 32); KEYMAP.put(KeyEvent.KEYCODE_F, 33);
        KEYMAP.put(KeyEvent.KEYCODE_G, 34); KEYMAP.put(KeyEvent.KEYCODE_H, 35);
        KEYMAP.put(KeyEvent.KEYCODE_J, 36); KEYMAP.put(KeyEvent.KEYCODE_K, 37);
        KEYMAP.put(KeyEvent.KEYCODE_L, 38); KEYMAP.put(KeyEvent.KEYCODE_SEMICOLON, 39);
        KEYMAP.put(KeyEvent.KEYCODE_APOSTROPHE, 40); KEYMAP.put(KeyEvent.KEYCODE_GRAVE, 41);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_LEFT, 42); KEYMAP.put(KeyEvent.KEYCODE_BACKSLASH, 43);
        KEYMAP.put(KeyEvent.KEYCODE_Z, 44); KEYMAP.put(KeyEvent.KEYCODE_X, 45);
        KEYMAP.put(KeyEvent.KEYCODE_C, 46); KEYMAP.put(KeyEvent.KEYCODE_V, 47);
        KEYMAP.put(KeyEvent.KEYCODE_B, 48); KEYMAP.put(KeyEvent.KEYCODE_N, 49);
        KEYMAP.put(KeyEvent.KEYCODE_M, 50); KEYMAP.put(KeyEvent.KEYCODE_COMMA, 51);
        KEYMAP.put(KeyEvent.KEYCODE_PERIOD, 52); KEYMAP.put(KeyEvent.KEYCODE_SLASH, 53);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54); KEYMAP.put(KeyEvent.KEYCODE_ALT_LEFT, 56);
        KEYMAP.put(KeyEvent.KEYCODE_SPACE, 57); KEYMAP.put(KeyEvent.KEYCODE_CAPS_LOCK, 58);
        KEYMAP.put(KeyEvent.KEYCODE_F1, 59); KEYMAP.put(KeyEvent.KEYCODE_F2, 60);
        KEYMAP.put(KeyEvent.KEYCODE_F3, 61); KEYMAP.put(KeyEvent.KEYCODE_F4, 62);
        KEYMAP.put(KeyEvent.KEYCODE_F5, 63); KEYMAP.put(KeyEvent.KEYCODE_F6, 64);
        KEYMAP.put(KeyEvent.KEYCODE_F7, 65); KEYMAP.put(KeyEvent.KEYCODE_F8, 66);
        KEYMAP.put(KeyEvent.KEYCODE_F9, 67); KEYMAP.put(KeyEvent.KEYCODE_F10, 68);
        KEYMAP.put(KeyEvent.KEYCODE_F11, 87); KEYMAP.put(KeyEvent.KEYCODE_F12, 88);
        KEYMAP.put(KeyEvent.KEYCODE_CTRL_RIGHT, 97); KEYMAP.put(KeyEvent.KEYCODE_ALT_RIGHT, 100);
        KEYMAP.put(KeyEvent.KEYCODE_MOVE_HOME, 102); KEYMAP.put(KeyEvent.KEYCODE_DPAD_UP, 103);
        KEYMAP.put(KeyEvent.KEYCODE_PAGE_UP, 104); KEYMAP.put(KeyEvent.KEYCODE_DPAD_LEFT, 105);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_RIGHT, 106); KEYMAP.put(KeyEvent.KEYCODE_MOVE_END, 107);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_DOWN, 108); KEYMAP.put(KeyEvent.KEYCODE_PAGE_DOWN, 109);
        KEYMAP.put(KeyEvent.KEYCODE_INSERT, 110); KEYMAP.put(KeyEvent.KEYCODE_FORWARD_DEL, 111);
        KEYMAP.put(KeyEvent.KEYCODE_META_LEFT, 125); KEYMAP.put(KeyEvent.KEYCODE_META_RIGHT, 126);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_ENTER, 28);
        KEYMAP.put(KeyEvent.KEYCODE_FORWARD, EVDEV_FORWARD);
    }

    private final WaylandActivity act;
    private int lastButtonState = 0;
    private boolean pointerLocked = false;
    private boolean pointerCaptureActive = false;
    private boolean capturedTpValid = false;
    private float capturedTpX, capturedTpY;
    private int touchSlopSq = 400;
    private int doubleTapSlopSq = 6400;
    private long longPressTimeoutMs = 400L;
    private long doubleTapTimeoutMs = 300L;
    private float tapDownX, tapDownY;
    private long tapDownTime;
    private boolean tapMoved, tapWasPopupOpen;
    private int tapDownImeSeq = 0;
    private long lastMouseBackMs, lastMouseFwdMs;
    /* Touch-to-pointer state for clients without wl_touch (e.g. Zed/GPUI); locked per gesture to avoid unmatched up/down. */
    private boolean emuActive, emuCanDrag;
    private int emuMode = EMU_NONE, emuPopup, emuScrollAxes, emuLastTapPopup = -1;
    private float emuDownX, emuDownY, emuLastX, emuLastY, emuLastTapX, emuLastTapY;
    private long emuLastTapTime;
    /* Stylus state: native zwp_tablet_v2 proximity/stroke or wl_pointer fallback (locked per stroke). */
    private static boolean stylusEraserToggle = false;
    private final float[] stylusTiltBuf = new float[2];
    private boolean stylusGestureActive, stylusGestureNative, stylusNativeHovering, stylusPtrHovering;
    private boolean stylusHasPos, pencilReceiverRegistered;
    private int stylusPopup, stylusToolKind, stylusPtrBtns;
    private float stylusLastX, stylusLastY, stylusMainX, stylusMainY;

    private final BroadcastReceiver pencilClickReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            onPencilClickReceive(intent);
        }
    };

    private final Runnable emuLongPressTask = this::runEmuLongPress;
    private final Runnable stylusProxOutTask = this::runStylusProxOut;

    WaylandInputController(WaylandActivity act) {
        this.act = act;
    }

    private void onPencilClickReceive(Intent intent) {
        if (intent == null || act.winId <= 0 || act.isFinishing() || act.isDestroyed() || !act.hasWindowFocus()) return;
        String action = intent.getAction();
        int mode = -1;
        if (ACTION_OPLUS_PENCIL_DOUBLE_CLICK.equals(action)) {
            try {
                mode = Settings.Global.getInt(act.getContentResolver(), "ipe_pencil_double_click", 1);
            } catch (Throwable ignored) {
                mode = 1;
            }
        } else if (ACTION_OPLUS_PENCIL_SINGLE_CLICK.equals(action)) {
            mode = intent.getIntExtra("action", -1);
            if (mode < 0) {
                try {
                    mode = Settings.Global.getInt(act.getContentResolver(), "ipe_pencil_single_click", 0);
                } catch (Throwable ignored) {
                    mode = 0;
                }
            }
        }
        if (mode == 1) toggleStylusEraser();
    }

    private void runEmuLongPress() {
        if (!emuActive || emuMode != EMU_PENDING || act.winId <= 0 || act.isFinishing() || act.isDestroyed()) return;
        if (emuPopup == 0 && !act.hasWindowFocus()) return;
        emuMode = EMU_DONE;
        emuCanDrag = false;
        emuLastTapTime = 0L;
        tapMoved = true;
        if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.pointer(act.winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
        WaylandServer.pointer(act.winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_RIGHT);
        WaylandServer.pointer(act.winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_RIGHT);
    }

    private void runStylusProxOut() {
        if (act.winId <= 0 || act.isFinishing() || act.isDestroyed()) return;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering && !stylusGestureActive) {
            stylusNativeHovering = false;
            WaylandServer.tablet(act.winId, stylusPopup, TABLET_PROX_OUT, stylusToolKind, t,
                                 0f, 0f, 0f, 0f, 0f, 0f, 0);
        }
        if (stylusPtrHovering && !stylusGestureActive) {
            syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
            stylusPtrHovering = false;
            WaylandServer.pointer(act.winId, stylusPopup, 4, t, 0f, 0f, 0);
        }
    }

    void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq, long longPressTimeoutMs, long doubleTapTimeoutMs) {
        this.touchSlopSq = touchSlopSq;
        this.doubleTapSlopSq = doubleTapSlopSq;
        this.longPressTimeoutMs = longPressTimeoutMs;
        this.doubleTapTimeoutMs = doubleTapTimeoutMs;
    }

    void registerPencilClickReceiver() {
        if (pencilReceiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_OPLUS_PENCIL_DOUBLE_CLICK);
        f.addAction(ACTION_OPLUS_PENCIL_SINGLE_CLICK);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                act.registerReceiver(pencilClickReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                act.registerReceiver(pencilClickReceiver, f);
            }
            pencilReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w("OronixWL", "registerPencilClickReceiver failed: " + t);
        }
    }

    void unregisterPencilClickReceiver() {
        if (!pencilReceiverRegistered) return;
        pencilReceiverRegistered = false;
        try {
            act.unregisterReceiver(pencilClickReceiver);
        } catch (Throwable ignored) {}
    }

    private void toggleStylusEraser() {
        if (act.winId <= 0 || act.isFinishing() || act.isDestroyed()) return;
        stylusEraserToggle = !stylusEraserToggle;
        if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Log.i("OronixWL", "Stylus tool toggled -> " + (stylusEraserToggle ? "eraser" : "pen") + " win=" + act.winId);
        if (stylusGestureActive || !WaylandServer.hasTablet(act.winId)) return;
        int tk = stylusEraserToggle ? 1 : 0;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering) {
            stylusToolKind = tk;
            sendNativeTabletSample(stylusPopup, TABLET_HOVER, stylusToolKind, t,
                stylusLastX, stylusLastY, 0f, 0.5f, 0f, 0f, 0);
        } else if (stylusHasPos && act.sv != null
                   && stylusMainX >= 0f && stylusMainX < act.sv.getWidth()
                   && stylusMainY >= 0f && stylusMainY < act.sv.getHeight()) {
            /* Pulse a brief hover on the new tool so apps like Krita switch brush/eraser UI immediately even mid-air. */
            stylusPopup = 0;
            stylusToolKind = tk;
            stylusLastX = stylusMainX;
            stylusLastY = stylusMainY;
            stylusNativeHovering = true;
            sendNativeTabletSample(0, TABLET_HOVER, stylusToolKind, t,
                stylusMainX, stylusMainY, 0f, 0.5f, 0f, 0f, 0);
            act.sv.removeCallbacks(stylusProxOutTask);
            act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    void onPause() {
        unregisterPencilClickReceiver();
        int now = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        if (lastButtonState != 0 && act.winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true);
        cancelEmuTouch(now);
        cancelStylus(now);
    }

    void onWindowFocusLost() {
        int now = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        if (lastButtonState != 0 && act.winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true);
        cancelStylus(now);
    }

    void onDestroy() {
        unregisterPencilClickReceiver();
        int now = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        cancelEmuTouch(now);
        cancelStylus(now);
    }

    void onSurfaceDestroyed() {
        int t = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        cancelEmuTouch(t);
        cancelStylus(t);
    }

    void onPopupClosed(int popupId, int now) {
        if (emuActive && emuPopup == popupId) cancelEmuTouch(now);
        if ((stylusGestureActive || stylusNativeHovering || stylusPtrHovering) && stylusPopup == popupId) {
            cancelStylus(now);
        }
    }

    void cancelActiveGestures(int now) {
        cancelEmuTouch(now);
        cancelStylus(now);
    }

    private static boolean isStylusToolType(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_STYLUS
            || toolType == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean isStylusEvent(MotionEvent ev) {
        return ev.getPointerCount() > 0 && isStylusToolType(ev.getToolType(0));
    }

    private static boolean isPointerEvent(MotionEvent ev) {
        if (isStylusEvent(ev)) return false;
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    void sendSyntheticKey(int evdev) {
        sendSyntheticKey(evdev, false);
    }

    void sendSyntheticKey(int evdev, boolean shift) {
        if (act.winId <= 0) return;
        int t = (int) SystemClock.uptimeMillis();
        if (shift) WaylandServer.key(act.winId, t, 42, 1, 1, 0);
        WaylandServer.key(act.winId, t, evdev, 1, shift ? 1 : 0, 0);
        WaylandServer.key(act.winId, t, evdev, 0, shift ? 1 : 0, 0);
        if (shift) WaylandServer.key(act.winId, t, 42, 0, 0, 0);
    }

    void onPointerLockChanged(boolean locked) {
        pointerLocked = locked;
        if (act.isFinishing() || act.isDestroyed() || act.sv == null) return;
        syncPointerCapture();
    }

    void syncPointerCapture() {
        if (act.sv == null) return;
        boolean want = pointerLocked && act.hasWindowFocus() && !act.isFinishing() && !act.isDestroyed();
        if (want) {
            if (!act.sv.hasFocus()) act.sv.requestFocus();
            if (!act.sv.hasPointerCapture()) act.sv.requestPointerCapture();
        } else {
            capturedTpValid = false;
            if (act.sv.hasPointerCapture()) act.sv.releasePointerCapture();
            pointerCaptureActive = false;
        }
    }

    void handlePointerCaptureChange(boolean hasCapture) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        capturedTpValid = false;
        if (hasCapture) {
            if (!pointerLocked || !act.hasWindowFocus() || act.isFinishing() || act.isDestroyed()) {
                if (act.sv != null && act.sv.hasPointerCapture()) act.sv.releasePointerCapture();
                pointerCaptureActive = false;
            }
        } else if (wasActive && pointerLocked && act.hasWindowFocus() && act.winId > 0) {
            /* Capture was revoked while focused (e.g. system release shortcut): notify client so user is never trapped. */
            pointerLocked = false;
            WaylandServer.unlockPointer(act.winId);
        }
    }

    boolean handleCapturedPointer(MotionEvent ev) {
        if (act.winId <= 0 || ev == null) return false;
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();

        /* Trackpads in capture mode report absolute finger coordinates on the pad rather than relative deltas. */
        if (ev.isFromSource(InputDevice.SOURCE_TOUCHPAD) && !ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    capturedTpValid = ev.getPointerCount() == 1;
                    if (capturedTpValid) { capturedTpX = ev.getX(0); capturedTpY = ev.getY(0); }
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (ev.getPointerCount() == 1) {
                        int hist = ev.getHistorySize();
                        for (int h = 0; h < hist; h++) {
                            float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                            if (capturedTpValid) {
                                float dx = hx - capturedTpX, dy = hy - capturedTpY;
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerRelative(act.winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                                }
                            }
                            capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                        }
                        float x = ev.getX(0), y = ev.getY(0);
                        if (capturedTpValid) {
                            float dx = x - capturedTpX, dy = y - capturedTpY;
                            if (dx != 0f || dy != 0f) {
                                WaylandServer.pointerRelative(act.winId, dx, dy, ev.getEventTime() * 1000L);
                            }
                        }
                        capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                    } else {
                        capturedTpValid = false;
                    }
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    capturedTpValid = false;
                    if (action == MotionEvent.ACTION_UP) {
                        syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    } else if (!act.hasWindowFocus()) {
                        syncMouseButtons(0, t, 0, 0f, 0f, true);
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    capturedTpValid = false;
                    return true;
                case MotionEvent.ACTION_SCROLL: {
                    float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                    float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                    WaylandServer.pointer(act.winId, 0, 3, t, vs, hs, 0);
                    return true;
                }
                default:
                    return true;
            }
        }

        switch (action) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE: {
                int hist = ev.getHistorySize();
                for (int h = 0; h < hist; h++) {
                    float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerRelative(act.winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                    }
                }
                float dx = ev.getX(), dy = ev.getY();
                if (dx != 0f || dy != 0f) {
                    WaylandServer.pointerRelative(act.winId, dx, dy, ev.getEventTime() * 1000L);
                }
                syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                return true;
            }
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
            case MotionEvent.ACTION_UP: {
                int bs = (action == MotionEvent.ACTION_UP) ? 0 : ev.getButtonState();
                if (bs == 0 && action == MotionEvent.ACTION_DOWN && lastButtonState == 0) bs = MotionEvent.BUTTON_PRIMARY;
                syncMouseButtons(0, t, bs, 0f, 0f, true);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (!act.hasWindowFocus()) syncMouseButtons(0, t, 0, 0f, 0f, true);
                return true;
            case MotionEvent.ACTION_SCROLL: {
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointer(act.winId, 0, 3, t, vs, hs, 0);
                return true;
            }
            default:
                return true;
        }
    }

    private void syncMouseButtons(int popupId, int t, int state, float x, float y, boolean relative) {
        int diff = state ^ lastButtonState;
        if (diff == 0) return;
        int down = relative ? 5 : 1;
        int up = relative ? 6 : 2;
        if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
            WaylandServer.pointer(act.winId, popupId, (state & MotionEvent.BUTTON_PRIMARY) != 0 ? down : up, t, x, y, BTN_LEFT);
        }
        if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
            WaylandServer.pointer(act.winId, popupId, (state & MotionEvent.BUTTON_SECONDARY) != 0 ? down : up, t, x, y, BTN_RIGHT);
        }
        if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
            WaylandServer.pointer(act.winId, popupId, (state & MotionEvent.BUTTON_TERTIARY) != 0 ? down : up, t, x, y, BTN_MIDDLE);
        }
        if ((diff & MotionEvent.BUTTON_BACK) != 0) {
            lastMouseBackMs = SystemClock.uptimeMillis();
            WaylandServer.pointer(act.winId, popupId, (state & MotionEvent.BUTTON_BACK) != 0 ? down : up, t, x, y, BTN_SIDE);
        }
        if ((diff & MotionEvent.BUTTON_FORWARD) != 0) {
            lastMouseFwdMs = SystemClock.uptimeMillis();
            WaylandServer.pointer(act.winId, popupId, (state & MotionEvent.BUTTON_FORWARD) != 0 ? down : up, t, x, y, BTN_EXTRA);
        }
        lastButtonState = state;
    }

    private void cancelEmuTouch(int t) {
        if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
        if (!emuActive) return;
        if (act.winId > 0) {
            if (emuMode == EMU_DRAG) {
                WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
            } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                WaylandServer.pointer(act.winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
            }
        }
        emuActive = false;
        emuMode = EMU_NONE;
        emuCanDrag = false;
        emuScrollAxes = 0;
    }

    private void sendEmuScroll(int t, float dxPx, float dyPx) {
        /* shortcut: 1:1 finger scroll without fling inertia or pinch-zoom; add VelocityTracker if needed */
        float d = act.getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 1f;
        /* Natural scrolling: moving finger up/left scrolls viewport down/right (+axis in Wayland). */
        float vs = -dyPx / d;
        float hs = -dxPx / d;
        int iv = (int) (vs * 256f), ih = (int) (hs * 256f);
        if (iv != 0) emuScrollAxes |= 1;
        if (ih != 0) emuScrollAxes |= 2;
        if (iv != 0 || ih != 0) WaylandServer.pointer(act.winId, emuPopup, 3, t, vs, hs, AXIS_FINGER);
    }

    private static float centroid(MotionEvent ev, boolean isY, int skipIdx) {
        float sum = 0f;
        int n = 0;
        for (int i = 0; i < ev.getPointerCount(); i++) {
            if (i == skipIdx) continue;
            sum += isY ? ev.getY(i) : ev.getX(i);
            n++;
        }
        return n > 0 ? sum / n : 0f;
    }

    private void handleEmulatedTouch(int popupId, int action, int idx, int t, MotionEvent ev) {
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float x = ev.getX(0), y = ev.getY(0);
                long now = ev.getEventTime();
                float tdx = x - emuLastTapX, tdy = y - emuLastTapY;
                emuActive = true;
                emuPopup = popupId;
                emuMode = EMU_PENDING;
                emuScrollAxes = 0;
                emuDownX = emuLastX = x;
                emuDownY = emuLastY = y;
                emuCanDrag = popupId == emuLastTapPopup && emuLastTapTime > 0L
                    && (now - emuLastTapTime) <= doubleTapTimeoutMs
                    && (tdx * tdx + tdy * tdy) <= doubleTapSlopSq;
                if (act.sv != null && !emuCanDrag) act.sv.postDelayed(emuLongPressTask, longPressTimeoutMs);
                return;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
                tapMoved = true;
                emuCanDrag = false;
                emuLastTapTime = 0L;
                if (emuMode == EMU_DRAG) {
                    WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
                }
                if (emuMode != EMU_DONE) {
                    boolean entering = emuMode != EMU_SCROLL;
                    emuMode = EMU_SCROLL;
                    emuLastX = centroid(ev, false, -1);
                    emuLastY = centroid(ev, true, -1);
                    if (entering) WaylandServer.pointer(act.winId, emuPopup, 0, t, emuLastX, emuLastY, 0);
                }
                return;
            }
            case MotionEvent.ACTION_MOVE: {
                if (emuMode == EMU_PENDING) {
                    float x = ev.getX(0), y = ev.getY(0);
                    float dx = x - emuDownX, dy = y - emuDownY;
                    if (dx * dx + dy * dy <= touchSlopSq) return;
                    if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
                    tapMoved = true;
                    emuLastTapTime = 0L;
                    WaylandServer.pointer(act.winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
                    if (emuCanDrag) {
                        emuMode = EMU_DRAG;
                        emuCanDrag = false;
                        WaylandServer.pointer(act.winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
                        WaylandServer.pointer(act.winId, emuPopup, 0, t, x, y, 0);
                    } else {
                        emuMode = EMU_SCROLL;
                        sendEmuScroll(t, dx, dy);
                    }
                    emuLastX = x;
                    emuLastY = y;
                } else if (emuMode == EMU_DRAG) {
                    float x = ev.getX(0), y = ev.getY(0);
                    WaylandServer.pointer(act.winId, emuPopup, 0, t, x, y, 0);
                    emuLastX = x;
                    emuLastY = y;
                } else if (emuMode == EMU_SCROLL) {
                    float cx = centroid(ev, false, -1), cy = centroid(ev, true, -1);
                    float dx = cx - emuLastX, dy = cy - emuLastY;
                    emuLastX = cx;
                    emuLastY = cy;
                    sendEmuScroll(t, dx, dy);
                }
                return;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (emuMode == EMU_SCROLL && ev.getPointerCount() > 1) {
                    /* Re-anchor centroid to remaining fingers so lifting one does not jump the scroll offset. */
                    emuLastX = centroid(ev, false, idx);
                    emuLastY = centroid(ev, true, idx);
                }
                return;
            case MotionEvent.ACTION_UP:
                if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
                if (emuMode == EMU_PENDING) {
                    WaylandServer.pointer(act.winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
                    WaylandServer.pointer(act.winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
                    WaylandServer.pointer(act.winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_LEFT);
                    emuLastTapTime = ev.getEventTime();
                    emuLastTapX = emuDownX;
                    emuLastTapY = emuDownY;
                    emuLastTapPopup = popupId;
                } else if (emuMode == EMU_DRAG) {
                    WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
                } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                    WaylandServer.pointer(act.winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
                }
                emuActive = false;
                emuMode = EMU_NONE;
                emuCanDrag = false;
                emuScrollAxes = 0;
                act.ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                    tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                return;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                cancelEmuTouch(t);
                return;
            default:
        }
    }

    private static int stylusButtonMask(MotionEvent ev) {
        int bs = ev.getButtonState();
        int mask = 0;
        if ((bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) mask |= 1;
        if ((bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) mask |= 2;
        return mask;
    }

    private void syncStylusFallbackButtons(int popupId, int t, int mask, float x, float y) {
        int diff = mask ^ stylusPtrBtns;
        if (diff == 0 || act.winId <= 0) return;
        if ((diff & 1) != 0) {
            WaylandServer.pointer(act.winId, popupId, (mask & 1) != 0 ? 1 : 2, t, x, y, BTN_LEFT);
        }
        if ((diff & 2) != 0) {
            WaylandServer.pointer(act.winId, popupId, (mask & 2) != 0 ? 1 : 2, t, x, y, BTN_RIGHT);
        }
        if ((diff & 4) != 0) {
            WaylandServer.pointer(act.winId, popupId, (mask & 4) != 0 ? 1 : 2, t, x, y, BTN_MIDDLE);
        }
        stylusPtrBtns = mask;
    }

    private void sendNativeTabletSample(int popupId, int kind, int toolKind, int timeMs,
                                        float x, float y, float pressure, float distance,
                                        float tiltRad, float orientRad, int btnMask) {
        DesktopLogic.stylusTiltToDeg(tiltRad, orientRad, stylusTiltBuf);
        WaylandServer.tablet(act.winId, popupId, kind, toolKind, timeMs, x, y,
                             pressure, distance, stylusTiltBuf[0], stylusTiltBuf[1], btnMask);
    }

    private void cancelStylus(int t) {
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        if (act.winId > 0) {
            if (stylusGestureActive) {
                if (stylusGestureNative) {
                    WaylandServer.tablet(act.winId, stylusPopup, TABLET_CANCEL, -1, t,
                                         0f, 0f, 0f, 0f, 0f, 0f, 0);
                } else {
                    syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
                }
            } else if (stylusNativeHovering) {
                WaylandServer.tablet(act.winId, stylusPopup, TABLET_PROX_OUT, -1, t,
                                     0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            if (stylusPtrHovering) {
                syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
                WaylandServer.pointer(act.winId, stylusPopup, 4, t, 0f, 0f, 0);
            }
        }
        stylusGestureActive = false;
        stylusGestureNative = false;
        stylusNativeHovering = false;
        stylusPtrHovering = false;
        stylusPtrBtns = 0;
    }

    private int resolveStylusToolKind(MotionEvent ev) {
        return (ev.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || stylusEraserToggle) ? 1 : 0;
    }

    private boolean handleStylusTouch(int popupId, MotionEvent ev) {
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        int action = ev.getActionMasked();
        int toolKind = resolveStylusToolKind(ev);
        int t = (int) ev.getEventTime();
        float x = ev.getX(0), y = ev.getY(0);
        int btnMask = stylusButtonMask(ev);

        if (action == MotionEvent.ACTION_DOWN) {
            if (emuActive) cancelEmuTouch(t);
            if (stylusGestureActive) cancelStylus(t);
            if (popupId > 0) act.popups.beginPopupGesture(popupId);
            if (popupId == 0) {
                tapDownX = x; tapDownY = y;
                tapDownTime = ev.getEventTime();
                tapMoved = false;
                tapWasPopupOpen = act.popups.hasPopups();
                tapDownImeSeq = act.ime.getImeSeq();
            }
            boolean useNative = WaylandServer.hasTablet(act.winId);
            stylusGestureActive = true;
            stylusGestureNative = useNative;
            stylusPopup = popupId;
            stylusToolKind = toolKind;
            stylusLastX = x;
            stylusLastY = y;
            if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
            if (useNative) {
                if (stylusPtrHovering) {
                    syncStylusFallbackButtons(popupId, t, 0, x, y);
                    stylusPtrHovering = false;
                    WaylandServer.pointer(act.winId, popupId, 4, t, 0f, 0f, 0);
                }
                stylusNativeHovering = true;
                sendNativeTabletSample(popupId, TABLET_DOWN, toolKind, t, x, y,
                    ev.getPressure(0), 0f,
                    ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                    ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
            } else {
                stylusPtrHovering = true;
                WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
                syncStylusFallbackButtons(popupId, t, 1 | (btnMask << 1), x, y);
            }
            return true;
        }

        if (!stylusGestureActive) {
            if (action == MotionEvent.ACTION_CANCEL && popupId > 0) act.popups.endPopupGesture(popupId);
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_MOVE: {
                if (popupId == 0 && !tapMoved) {
                    float dx = x - tapDownX, dy = y - tapDownY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
                int hist = ev.getHistorySize();
                if (stylusGestureNative) {
                    for (int h = 0; h < hist; h++) {
                        sendNativeTabletSample(stylusPopup, TABLET_MOVE, stylusToolKind,
                            (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h),
                            ev.getHistoricalPressure(0, h), 0f,
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), btnMask);
                    }
                    sendNativeTabletSample(stylusPopup, TABLET_MOVE, stylusToolKind, t, x, y,
                        ev.getPressure(0), 0f,
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    for (int h = 0; h < hist; h++) {
                        WaylandServer.pointer(act.winId, stylusPopup, 0, (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0);
                    }
                    WaylandServer.pointer(act.winId, stylusPopup, 0, t, x, y, 0);
                    syncStylusFallbackButtons(stylusPopup, t, 1 | (btnMask << 1), x, y);
                }
                stylusLastX = x;
                stylusLastY = y;
                if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                return true;
            }
            case MotionEvent.ACTION_UP:
                stylusLastX = x;
                stylusLastY = y;
                if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (stylusGestureNative) {
                    sendNativeTabletSample(stylusPopup, TABLET_UP, stylusToolKind, t, x, y,
                        0f, 0f,
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    WaylandServer.pointer(act.winId, stylusPopup, 0, t, x, y, 0);
                    syncStylusFallbackButtons(stylusPopup, t, btnMask << 1, x, y);
                }
                stylusGestureActive = false;
                if (act.sv != null) act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                if (popupId > 0) act.popups.endPopupGesture(popupId);
                act.ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                    tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                return true;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                cancelStylus(t);
                if (popupId > 0) act.popups.endPopupGesture(popupId);
                return true;
            default:
                return true;
        }
    }

    private boolean handleStylusGenericMotion(int popupId, MotionEvent ev) {
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        int toolKind = resolveStylusToolKind(ev);
        float x = ev.getX(0), y = ev.getY(0);
        int btnMask = stylusButtonMask(ev);

        switch (action) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE: {
                if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
                if (stylusGestureActive) return true;
                stylusPopup = popupId;
                stylusToolKind = toolKind;
                stylusLastX = x;
                stylusLastY = y;
                if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (WaylandServer.hasTablet(act.winId)) {
                    if (stylusPtrHovering) {
                        syncStylusFallbackButtons(popupId, t, 0, x, y);
                        stylusPtrHovering = false;
                        WaylandServer.pointer(act.winId, popupId, 4, t, 0f, 0f, 0);
                    }
                    stylusNativeHovering = true;
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        sendNativeTabletSample(popupId, TABLET_HOVER, toolKind,
                            (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0f,
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), btnMask);
                    }
                    sendNativeTabletSample(popupId, TABLET_HOVER, toolKind, t, x, y, 0f,
                        ev.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    stylusPtrHovering = true;
                    WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
                    syncStylusFallbackButtons(popupId, t, btnMask << 1, x, y);
                }
                return true;
            }
            case MotionEvent.ACTION_HOVER_EXIT:
                /* Delay proximity_out briefly because Android emits HOVER_EXIT right before ACTION_DOWN. */
                if (!stylusGestureActive && act.sv != null) {
                    act.sv.removeCallbacks(stylusProxOutTask);
                    act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                }
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
                stylusLastX = x;
                stylusLastY = y;
                if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (WaylandServer.hasTablet(act.winId)) {
                    int kind = stylusGestureActive ? TABLET_MOVE : TABLET_HOVER;
                    int pId = stylusGestureActive ? stylusPopup : popupId;
                    int tk = stylusGestureActive ? stylusToolKind : toolKind;
                    if (!stylusGestureActive) {
                        stylusPopup = popupId;
                        stylusToolKind = toolKind;
                        stylusNativeHovering = true;
                    }
                    sendNativeTabletSample(pId, kind, tk, t, x, y,
                        stylusGestureActive ? ev.getPressure(0) : 0f,
                        stylusGestureActive ? 0f : ev.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    int pId = stylusGestureActive ? stylusPopup : popupId;
                    stylusPtrHovering = true;
                    WaylandServer.pointer(act.winId, pId, 0, t, x, y, 0);
                    syncStylusFallbackButtons(pId, t, (stylusGestureActive ? 1 : 0) | (btnMask << 1), x, y);
                }
                return true;
            default:
                return false;
        }
    }

    boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        if (act.winId <= 0) return false;
        if ((stylusGestureActive && popupId == stylusPopup) || isStylusEvent(ev)) {
            return handleStylusTouch(popupId, ev);
        }
        int t = (int) ev.getEventTime();
        if (isPointerEvent(ev)) {
            float x = ev.getX(), y = ev.getY();
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_CANCEL && popupId == 0 && (pointerLocked || pointerCaptureActive)) {
                /* Android cancels the active non-captured touch/mouse stream when entering pointer capture mid-drag. */
                return true;
            }
            if (popupId > 0 && action == MotionEvent.ACTION_DOWN) act.popups.beginPopupGesture(popupId);
            int hist = (action == MotionEvent.ACTION_MOVE) ? ev.getHistorySize() : 0;
            for (int h = 0; h < hist; h++) {
                WaylandServer.pointer(act.winId, popupId, 0, (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0);
            }
            WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
            int bs = ev.getButtonState();
            if (bs == 0 && action == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) bs = 0;
            syncMouseButtons(popupId, t, bs, x, y, false);
            if (popupId > 0 && bs == 0 && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                act.popups.endPopupGesture(popupId);
            }
            return true;
        }
        int action = ev.getActionMasked();
        int idx = ev.getActionIndex();
        if (action == MotionEvent.ACTION_DOWN) {
            if (emuActive) cancelEmuTouch(t);
            if (popupId > 0) act.popups.beginPopupGesture(popupId);
            if (popupId == 0) {
                tapDownX = ev.getX(0); tapDownY = ev.getY(0);
                tapDownTime = ev.getEventTime();
                tapMoved = false;
                tapWasPopupOpen = act.popups.hasPopups();
                tapDownImeSeq = act.ime.getImeSeq();
            }
            if (!WaylandServer.hasTouch(act.winId)) {
                handleEmulatedTouch(popupId, action, idx, t, ev);
                return true;
            }
        } else if (emuActive && popupId == emuPopup) {
            handleEmulatedTouch(popupId, action, idx, t, ev);
            if (popupId > 0 && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                act.popups.endPopupGesture(popupId);
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                WaylandServer.touch(act.winId, popupId, 0, t, ev.getPointerId(idx), ev.getX(idx), ev.getY(idx));
                WaylandServer.touch(act.winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                tapMoved = true;
                WaylandServer.touch(act.winId, popupId, 0, t, ev.getPointerId(idx), ev.getX(idx), ev.getY(idx));
                WaylandServer.touch(act.winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (popupId == 0 && !tapMoved && ev.getPointerCount() == 1) {
                    float dx = ev.getX(0) - tapDownX, dy = ev.getY(0) - tapDownY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
                for (int i = 0; i < ev.getPointerCount(); i++) {
                    WaylandServer.touch(act.winId, popupId, 1, t, ev.getPointerId(i), ev.getX(i), ev.getY(i));
                }
                WaylandServer.touch(act.winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                WaylandServer.touch(act.winId, popupId, 2, t, ev.getPointerId(idx), 0f, 0f);
                WaylandServer.touch(act.winId, popupId, 3, t, 0, 0f, 0f);
                if (action == MotionEvent.ACTION_UP) {
                    if (popupId > 0) act.popups.endPopupGesture(popupId);
                    act.ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                        tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                WaylandServer.touch(act.winId, popupId, 4, t, 0, 0f, 0f);
                if (popupId > 0) act.popups.endPopupGesture(popupId);
                return true;
            default:
                return false;
        }
    }

    boolean handleGenericMotion(int popupId, MotionEvent ev) {
        if (act.winId <= 0) return false;
        if (isStylusEvent(ev)) return handleStylusGenericMotion(popupId, ev);
        if (!isPointerEvent(ev)) return false;
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                if (lastButtonState != 0 && ev.getButtonState() != lastButtonState) {
                    syncMouseButtons(popupId, t, ev.getButtonState(), x, y, false);
                }
                WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                if (popupId == 0 && (pointerLocked || pointerCaptureActive)) return true;
                WaylandServer.pointer(act.winId, popupId, 4, t, 0f, 0f, 0);
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                int bs = ev.getButtonState();
                if (popupId > 0 && bs != 0) act.popups.beginPopupGesture(popupId);
                syncMouseButtons(popupId, t, bs, x, y, false);
                if (popupId > 0 && bs == 0) act.popups.endPopupGesture(popupId);
                return true;
            }
            case MotionEvent.ACTION_SCROLL:
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointer(act.winId, popupId, 3, t, vs, hs, 0);
                return true;
            default:
                return false;
        }
    }

    @SuppressWarnings("deprecation")
    boolean dispatchKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        if (kc == KEYCODE_STYLUS_BUTTON_TAIL_CODE || kc == KEYCODE_OPLUS_PENCIL_BTN1) {
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) toggleStylusEraser();
            return true;
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            long now = SystemClock.uptimeMillis();
            if (kc == KeyEvent.KEYCODE_BACK
                && ((lastButtonState & MotionEvent.BUTTON_BACK) != 0
                    || (now - lastMouseBackMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS)) {
                return true;
            }
            if (kc == KeyEvent.KEYCODE_FORWARD
                && ((lastButtonState & MotionEvent.BUTTON_FORWARD) != 0
                    || (now - lastMouseFwdMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS)) {
                return true;
            }
        }
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH) {
            return false;
        }
        if (action == KeyEvent.ACTION_MULTIPLE && act.winId > 0) {
            String chars = ev.getCharacters();
            if (chars != null && !chars.isEmpty() && (act.ime.isTextEditor() || DesktopLogic.containsNonAscii(chars))) {
                act.ime.commitKeyChars(chars);
                return true;
            }
        }
        if ((action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) || act.winId <= 0) {
            return false;
        }
        if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) return true; /* client repeats via repeat_info */

        int scan = ev.getScanCode();
        int evdev = (scan > 0 && scan < 256) ? scan : KEYMAP.get(kc, 0);
        if (evdev == 0) {
            if (action == KeyEvent.ACTION_DOWN) {
                int uni = ev.getUnicodeChar();
                if (uni > 0 && (uni & KeyCharacterMap.COMBINING_ACCENT) == 0 && (act.ime.isTextEditor() || uni > 0x7f)) {
                    String s = new String(Character.toChars(uni));
                    act.ime.commitKeyChars(s);
                    return true;
                }
            }
            return false;
        }

        int meta = ev.getMetaState();
        int dep = 0;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0) dep |= 1;
        if ((meta & KeyEvent.META_CTRL_ON) != 0)  dep |= 4;
        if ((meta & KeyEvent.META_ALT_ON) != 0)   dep |= 8;
        if ((meta & KeyEvent.META_META_ON) != 0)  dep |= 64;
        int lock = (meta & KeyEvent.META_CAPS_LOCK_ON) != 0 ? 2 : 0;
        int t = (int) (ev.getEventTime() > 0 ? ev.getEventTime() : SystemClock.uptimeMillis());
        WaylandServer.key(act.winId, t, evdev, action == KeyEvent.ACTION_DOWN ? 1 : 0, dep, lock);
        return true;
    }
}
