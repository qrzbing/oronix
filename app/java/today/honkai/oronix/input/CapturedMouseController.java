package today.honkai.oronix.input;

import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.portal.PortalBridge;

/**
 * Unified physical mouse, external physical touchpad scaling, PointerCapture lifecycle,
 * relative delta dispatch, and mouse-button synchronization controller shared by
 * WaylandPointerController (phone) and TouchpadControllerActivity (external display).
 */
public final class CapturedMouseController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;
    private static final long MOUSE_NAV_SYNTH_SUPPRESS_MS = 500L;
    private static final long CAPTURE_TIMEOUT_MS = 300L;
    private static final float[] DEFAULT_TP_CAPTURE_SCALE = new float[] { 1.0f, 1.0f };

    public interface Host {
        View getCaptureView();
        int getActiveWinId();
        boolean isResumed();
        boolean hasWindowFocus();
        boolean isHostAlive();

        /** External-display cursor mode uses pointerMoveDelta/pointerButtonAtCursor/pointerAxisAtCursor. */
        boolean isExternalCursorMode();

        default int getExternalDispWidth() { return 0; }
        default int getExternalDispHeight() { return 0; }

        void onHardwarePointerActivity(long timeMs);
        void onMouseActionStarted();
        void onMouseActionEnded(boolean cancelled);
        default void onCaptureUiStateChanged() {}
    }

    private final Host host;
    private final boolean externalMode;
    private final SparseArray<float[]> capturedTpScales = new SparseArray<>();
    private final Runnable captureTimeoutTask = this::onCaptureRequestTimeout;

    private boolean mouseSeen = false;
    private boolean pointerCaptureActive = false;
    private boolean guestPointerLocked = false;
    private boolean mouseCapturePaused = false;
    private boolean captureUnavailable = false;
    private boolean captureRequestPending = false;
    private boolean restoreCaptureOnResume = false;
    private boolean restoreCaptureOnStartMenuClose = false;
    private boolean swallowRecaptureUp = false;

    private int lastButtonState = 0;
    private long lastMouseBackMs = 0L;
    private long lastMouseFwdMs = 0L;

    private boolean capturedTpValid = false;
    private int capturedTpDeviceId = -1;
    private float capturedTpX = 0f;
    private float capturedTpY = 0f;

    public CapturedMouseController(Host host) {
        this.host = host;
        this.externalMode = host.isExternalCursorMode();
    }

    public static boolean isPhysicalMouseEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0 || StylusSessionController.hasStylusPointer(ev)) {
            return false;
        }
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private static boolean isCanceledEvent(MotionEvent ev) {
        return ev != null && Build.VERSION.SDK_INT >= 33
            && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    public boolean isMouseSeen() { return mouseSeen; }
    public boolean isPointerCaptureActive() { return pointerCaptureActive; }
    public boolean isGuestPointerLocked() { return guestPointerLocked; }
    boolean isCaptureRequestPending() { return captureRequestPending; }
    boolean hasActiveButtons() { return lastButtonState != 0; }
    int getLastButtonState() { return lastButtonState; }

    public boolean isPointerLockedOrCaptured() {
        return guestPointerLocked || pointerCaptureActive;
    }

    void setGuestPointerLocked(boolean locked) {
        this.guestPointerLocked = locked;
    }

    public void clearCache() {
        capturedTpScales.clear();
    }

    public void clearRestoreFlags() {
        restoreCaptureOnResume = false;
        restoreCaptureOnStartMenuClose = false;
    }

    public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return (lastButtonState & MotionEvent.BUTTON_BACK) != 0
                || (nowMs - lastMouseBackMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS;
        }
        if (keyCode == KeyEvent.KEYCODE_FORWARD) {
            return (lastButtonState & MotionEvent.BUTTON_FORWARD) != 0
                || (nowMs - lastMouseFwdMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS;
        }
        return false;
    }

    public void releaseAllButtons(int t, boolean cancelled) {
        if (externalMode) {
            syncExternalButtons(0, t, cancelled);
        } else if (lastButtonState != 0) {
            syncPhoneButtons(0, t, 0, 0f, 0f, true, cancelled);
        }
    }

    void syncPhoneButtons(int popupId, int t, int state, float x, float y, boolean relative) {
        syncPhoneButtons(popupId, t, state, x, y, relative, false);
    }

    void syncPhoneButtons(int popupId, int t, int state, float x, float y,
                          boolean relative, boolean cancelled) {
        int prev = lastButtonState;
        int diff = state ^ prev;
        if (diff == 0) return;
        int winId = host.getActiveWinId();
        if (prev == 0 && state != 0) host.onMouseActionStarted();
        if (winId > 0) {
            int down = relative ? 5 : 1;
            int up = relative ? 6 : 2;
            if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
                WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_PRIMARY) != 0 ? down : up, t, x, y, BTN_LEFT);
            }
            if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
                WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_SECONDARY) != 0 ? down : up, t, x, y, BTN_RIGHT);
            }
            if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
                WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_TERTIARY) != 0 ? down : up, t, x, y, BTN_MIDDLE);
            }
            if ((diff & MotionEvent.BUTTON_BACK) != 0) {
                lastMouseBackMs = SystemClock.uptimeMillis();
                WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_BACK) != 0 ? down : up, t, x, y, BTN_SIDE);
            }
            if ((diff & MotionEvent.BUTTON_FORWARD) != 0) {
                lastMouseFwdMs = SystemClock.uptimeMillis();
                WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_FORWARD) != 0 ? down : up, t, x, y, BTN_EXTRA);
            }
        }
        lastButtonState = state;
        if (prev != 0 && state == 0) host.onMouseActionEnded(cancelled);
    }

    void syncExternalButtons(int state, int timeMs, boolean cancelled) {
        int prev = lastButtonState;
        int diff = state ^ prev;
        if (diff == 0) return;
        if (prev == 0 && state != 0) host.onMouseActionStarted();
        int winId = host.getActiveWinId();
        if (winId > 0) {
            if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
                WaylandServer.pointerButtonAtCursor(winId, timeMs, BTN_LEFT,
                    (state & MotionEvent.BUTTON_PRIMARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
                WaylandServer.pointerButtonAtCursor(winId, timeMs, BTN_RIGHT,
                    (state & MotionEvent.BUTTON_SECONDARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
                WaylandServer.pointerButtonAtCursor(winId, timeMs, BTN_MIDDLE,
                    (state & MotionEvent.BUTTON_TERTIARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_BACK) != 0) {
                lastMouseBackMs = SystemClock.uptimeMillis();
                WaylandServer.pointerButtonAtCursor(winId, timeMs, BTN_SIDE,
                    (state & MotionEvent.BUTTON_BACK) != 0);
            }
            if ((diff & MotionEvent.BUTTON_FORWARD) != 0) {
                lastMouseFwdMs = SystemClock.uptimeMillis();
                WaylandServer.pointerButtonAtCursor(winId, timeMs, BTN_EXTRA,
                    (state & MotionEvent.BUTTON_FORWARD) != 0);
            }
        }
        lastButtonState = state;
        if (prev != 0 && state == 0) host.onMouseActionEnded(cancelled);
    }

    private void syncCapturedButtons(int state, int timeMs, boolean cancelled) {
        if (externalMode) {
            syncExternalButtons(state, timeMs, cancelled);
        } else {
            syncPhoneButtons(0, timeMs, state, 0f, 0f, true, cancelled);
        }
    }

    public void releasePointerCaptureLocally() {
        captureRequestPending = false;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        swallowRecaptureUp = false;
        View cv = host.getCaptureView();
        if (cv != null) {
            cv.removeCallbacks(captureTimeoutTask);
            if (cv.hasPointerCapture()) cv.releasePointerCapture();
        }
        pointerCaptureActive = false;
        if (externalMode) host.onCaptureUiStateChanged();
    }

    /* ======================== PHONE CAPTURE LIFECYCLE ======================== */

    void syncPhonePointerCapture(boolean allowed) {
        View cv = host.getCaptureView();
        if (cv == null) {
            host.onCaptureUiStateChanged();
            return;
        }
        boolean want = guestPointerLocked && allowed
            && host.isResumed() && host.hasWindowFocus() && host.isHostAlive();
        if (want) {
            if (pointerCaptureActive || cv.hasPointerCapture()) {
                pointerCaptureActive = true;
                captureRequestPending = false;
                captureUnavailable = false;
                cv.removeCallbacks(captureTimeoutTask);
            } else if (captureUnavailable) {
                captureRequestPending = false;
                cv.removeCallbacks(captureTimeoutTask);
                int winId = host.getActiveWinId();
                guestPointerLocked = false;
                if (winId > 0) WaylandServer.unlockPointer(winId);
            } else if (!captureRequestPending) {
                if (!cv.hasFocus()) cv.requestFocus();
                captureRequestPending = true;
                cv.removeCallbacks(captureTimeoutTask);
                cv.postDelayed(captureTimeoutTask, CAPTURE_TIMEOUT_MS);
                cv.requestPointerCapture();
            }
        } else {
            releasePointerCaptureLocally();
        }
        host.onCaptureUiStateChanged();
    }

    void handlePhonePointerCaptureChange(boolean hasCapture, boolean allowed) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        captureRequestPending = false;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        View cv = host.getCaptureView();
        if (cv != null) cv.removeCallbacks(captureTimeoutTask);
        if (hasCapture) {
            captureUnavailable = false;
            if (!guestPointerLocked || !allowed || !host.isResumed()
                    || !host.hasWindowFocus() || !host.isHostAlive()) {
                if (cv != null && cv.hasPointerCapture()) cv.releasePointerCapture();
                pointerCaptureActive = false;
            }
        } else if (wasActive && guestPointerLocked && allowed && host.isResumed()
                && host.hasWindowFocus() && host.getActiveWinId() > 0) {
            /* Capture was revoked while focused (e.g. system release shortcut): notify client so user is never trapped. */
            WaylandServer.unlockPointer(host.getActiveWinId());
        }
        host.onCaptureUiStateChanged();
    }

    void escapePhonePointerConstraint(long timeMs) {
        int t = (int) timeMs;
        int winId = host.getActiveWinId();
        if (lastButtonState != 0 && winId > 0) {
            syncPhoneButtons(0, t, 0, 0f, 0f, true, true);
        }
        releasePointerCaptureLocally();
        if (winId > 0) WaylandServer.unlockPointer(winId);
        host.onCaptureUiStateChanged();
    }

    boolean handlePhoneMouseTouch(int popupId, MotionEvent ev, TrackpadGestureController tpGesture) {
        int winId = host.getActiveWinId();
        int t = (int) ev.getEventTime();
        host.onHardwarePointerActivity(ev.getEventTime());
        if (Build.VERSION.SDK_INT >= 34 && tpGesture != null && tpGesture.handleMotionEvent(popupId, ev)) {
            return true;
        }
        float x = ev.getX(), y = ev.getY();
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL && popupId == 0 && isPointerLockedOrCaptured()) {
            /* Android cancels the active non-captured touch/mouse stream when entering pointer capture mid-drag. */
            return true;
        }
        int hist = (action == MotionEvent.ACTION_MOVE) ? ev.getHistorySize() : 0;
        for (int h = 0; h < hist; h++) {
            WaylandServer.pointer(winId, popupId, 0, (int) ev.getHistoricalEventTime(h),
                ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0);
        }
        WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
        int bs = ev.getButtonState();
        if (bs == 0 && action == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) bs = 0;
        syncPhoneButtons(popupId, t, bs, x, y, false,
            action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev));
        return true;
    }

    boolean handlePhoneMouseGenericMotion(int popupId, MotionEvent ev, TrackpadGestureController tpGesture) {
        int winId = host.getActiveWinId();
        host.onHardwarePointerActivity(ev.getEventTime());
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                if (tpGesture != null && tpGesture.isActive()) tpGesture.cancel(t);
                if (lastButtonState != 0 && ev.getButtonState() != lastButtonState) {
                    syncPhoneButtons(popupId, t, ev.getButtonState(), x, y, false);
                }
                WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                if (popupId == 0 && isPointerLockedOrCaptured()) return true;
                WaylandServer.pointer(winId, popupId, 4, t, 0f, 0f, 0);
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                if (tpGesture != null && tpGesture.isActive()) tpGesture.cancel(t);
                syncPhoneButtons(popupId, t, ev.getButtonState(), x, y, false);
                return true;
            case MotionEvent.ACTION_SCROLL:
                WaylandServer.pointer(winId, popupId, 3, t,
                    -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f,
                    ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f, 0);
                return true;
            default:
                return false;
        }
    }

    /* ======================== EXTERNAL DISPLAY CAPTURE LIFECYCLE ======================== */

    public void maybeRequestExternalCapture(boolean force) {
        View cv = host.getCaptureView();
        if (cv == null || !host.isResumed() || !host.hasWindowFocus() || !host.isHostAlive()) return;
        if (pointerCaptureActive || cv.hasPointerCapture()) {
            pointerCaptureActive = true;
            captureRequestPending = false;
            cv.removeCallbacks(captureTimeoutTask);
            host.onCaptureUiStateChanged();
            return;
        }
        if (!force && (mouseCapturePaused || captureUnavailable)) return;
        if (force) {
            mouseCapturePaused = false;
            captureUnavailable = false;
        }
        if (!cv.hasFocus()) cv.requestFocus();
        captureRequestPending = true;
        cv.removeCallbacks(captureTimeoutTask);
        cv.postDelayed(captureTimeoutTask, CAPTURE_TIMEOUT_MS);
        cv.requestPointerCapture();
        host.onCaptureUiStateChanged();
    }

    public void maybeRestoreExternalCaptureOnFocusOrResume() {
        if ((guestPointerLocked || restoreCaptureOnResume) && !mouseCapturePaused && !captureUnavailable) {
            restoreCaptureOnResume = false;
            maybeRequestExternalCapture(false);
        }
    }

    public void onExternalPauseOrFocusLost(int now) {
        syncExternalButtons(0, now, true);
        if (pointerCaptureActive && !mouseCapturePaused) {
            restoreCaptureOnResume = true;
        }
        releasePointerCaptureLocally();
    }

    public void onExternalStartMenuVisibilityChanged(boolean open) {
        if (open) {
            if (pointerCaptureActive && !mouseCapturePaused) {
                restoreCaptureOnStartMenuClose = true;
                releasePointerCaptureLocally();
            }
        } else if (restoreCaptureOnStartMenuClose) {
            restoreCaptureOnStartMenuClose = false;
            if (host.isResumed() && host.hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
                maybeRequestExternalCapture(false);
            }
        }
    }

    public void onExternalProjectedWindowActivated(boolean locked) {
        guestPointerLocked = locked;
        if (locked && host.getActiveWinId() > 0 && host.isResumed()
                && host.hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
            maybeRequestExternalCapture(false);
        }
    }

    public void onExternalProjectedPointerLockChanged(boolean locked) {
        guestPointerLocked = locked;
        if (locked && host.isResumed() && host.hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
            maybeRequestExternalCapture(false);
        }
        host.onCaptureUiStateChanged();
    }

    public void handleExternalPointerCaptureChange(boolean hasCapture) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        captureRequestPending = false;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        swallowRecaptureUp = false;
        View cv = host.getCaptureView();
        if (cv != null) cv.removeCallbacks(captureTimeoutTask);

        if (hasCapture) {
            mouseSeen = true;
            captureUnavailable = false;
            mouseCapturePaused = false;
            restoreCaptureOnResume = false;
            if (!host.isResumed() || !host.hasWindowFocus() || !host.isHostAlive()) {
                releasePointerCaptureLocally();
                return;
            }
        } else {
            syncExternalButtons(0, (int) SystemClock.uptimeMillis(), true);
            if (wasActive && host.isResumed() && host.hasWindowFocus() && host.isHostAlive()) {
                if (PortalBridge.hasActivePicker()) {
                    restoreCaptureOnResume = true;
                } else {
                    mouseCapturePaused = true;
                    int winId = host.getActiveWinId();
                    if (guestPointerLocked && winId > 0) {
                        WaylandServer.unlockPointer(winId);
                    }
                }
            }
        }
        host.onCaptureUiStateChanged();
    }

    public void escapeExternalPointerConstraint(long timeMs) {
        syncExternalButtons(0, (int) timeMs, true);
        mouseCapturePaused = true;
        restoreCaptureOnResume = false;
        releasePointerCaptureLocally();
        int winId = host.getActiveWinId();
        if (winId > 0 && (guestPointerLocked || WaylandServer.hasActivePointerConstraint(winId))) {
            WaylandServer.unlockPointer(winId);
        }
        host.onCaptureUiStateChanged();
    }

    private void onCaptureRequestTimeout() {
        if (captureRequestPending && !pointerCaptureActive) {
            captureRequestPending = false;
            captureUnavailable = true;
            if (!externalMode) {
                View cv = host.getCaptureView();
                if (cv != null && cv.hasPointerCapture()) cv.releasePointerCapture();
                int winId = host.getActiveWinId();
                if (guestPointerLocked) {
                    guestPointerLocked = false;
                    if (winId > 0) WaylandServer.unlockPointer(winId);
                }
                Log.w(WaylandServer.TAG, "Phone pointer capture timed out (" + CAPTURE_TIMEOUT_MS
                    + "ms); degraded to absolute pointer");
                if (cv != null && host.isHostAlive()) {
                    Toast.makeText(cv.getContext(), I18n.t(S.wayland_pointer_capture_unavailable),
                        Toast.LENGTH_SHORT).show();
                }
            }
            host.onCaptureUiStateChanged();
        }
    }

    /* ======================== CAPTURED POINTER DISPATCH ======================== */

    private float[] touchpadCaptureScaleFor(MotionEvent ev) {
        int devId = ev.getDeviceId();
        float[] cached = capturedTpScales.get(devId);
        if (cached != null) return cached;
        InputDevice dev = ev.getDevice();
        if (dev == null && devId >= 0) dev = InputDevice.getDevice(devId);
        if (dev == null) return DEFAULT_TP_CAPTURE_SCALE;
        int src = ev.getSource();
        InputDevice.MotionRange rx = dev.getMotionRange(MotionEvent.AXIS_X, src);
        if (rx == null) rx = dev.getMotionRange(MotionEvent.AXIS_X);
        InputDevice.MotionRange ry = dev.getMotionRange(MotionEvent.AXIS_Y, src);
        if (ry == null) ry = dev.getMotionRange(MotionEvent.AXIS_Y);
        float sx = rx != null
            ? ViewportLayoutLogic.touchpadCaptureScale(rx.getResolution(), rx.getRange(), ViewportLayoutLogic.TOUCHPAD_DEFAULT_WIDTH_MM)
            : 1.0f;
        float sy = ry != null
            ? ViewportLayoutLogic.touchpadCaptureScale(ry.getResolution(), ry.getRange(), ViewportLayoutLogic.TOUCHPAD_DEFAULT_HEIGHT_MM)
            : 1.0f;
        float[] sc = new float[] { sx, sy };
        if (capturedTpScales.size() >= 32) capturedTpScales.clear();
        capturedTpScales.put(devId, sc);
        return sc;
    }

    public boolean handleCapturedPointer(MotionEvent ev) {
        if (ev == null) return false;
        int winId = host.getActiveWinId();
        if (!externalMode && winId <= 0) return false;
        mouseSeen = true;
        host.onHardwarePointerActivity(ev.getEventTime());
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        if (winId <= 0) {
            if (lastButtonState != 0) syncExternalButtons(0, t, true);
            return true;
        }

        boolean useRelativeLock = !externalMode || guestPointerLocked;

        /* Trackpads in capture mode report absolute finger coordinates on the pad rather than relative deltas. */
        if (ev.isFromSource(InputDevice.SOURCE_TOUCHPAD) && !ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            int devId = ev.getDeviceId();
            if (capturedTpValid && devId != capturedTpDeviceId) {
                capturedTpValid = false;
            }
            float[] sc = touchpadCaptureScaleFor(ev);
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    capturedTpValid = ev.getPointerCount() == 1;
                    capturedTpDeviceId = devId;
                    if (capturedTpValid) {
                        capturedTpX = ev.getX(0);
                        capturedTpY = ev.getY(0);
                    }
                    syncCapturedButtons(ev.getButtonState(), t, false);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (ev.getPointerCount() == 1) {
                        capturedTpDeviceId = devId;
                        boolean dragging = (ev.getButtonState() != 0) || (lastButtonState != 0);
                        int hist = ev.getHistorySize();
                        if (useRelativeLock) {
                            for (int h = 0; h < hist; h++) {
                                float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                                if (capturedTpValid) {
                                    float dx = (hx - capturedTpX) * sc[0], dy = (hy - capturedTpY) * sc[1];
                                    if (dx != 0f || dy != 0f) {
                                        WaylandServer.pointerRelative(winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                                    }
                                }
                                capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                            }
                            float x = ev.getX(0), y = ev.getY(0);
                            if (capturedTpValid) {
                                float dx = (x - capturedTpX) * sc[0], dy = (y - capturedTpY) * sc[1];
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerRelative(winId, dx, dy, ev.getEventTime() * 1000L);
                                }
                            }
                            capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                        } else if (dragging) {
                            for (int h = 0; h < hist; h++) {
                                float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                                if (capturedTpValid) {
                                    float dx = (hx - capturedTpX) * sc[0], dy = (hy - capturedTpY) * sc[1];
                                    if (dx != 0f || dy != 0f) {
                                        WaylandServer.pointerMoveDelta(winId, (int) ev.getHistoricalEventTime(h), dx, dy);
                                    }
                                }
                                capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                            }
                            float x = ev.getX(0), y = ev.getY(0);
                            if (capturedTpValid) {
                                float dx = (x - capturedTpX) * sc[0], dy = (y - capturedTpY) * sc[1];
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerMoveDelta(winId, t, dx, dy);
                                }
                            }
                            capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                        } else {
                            float sumDx = 0f, sumDy = 0f;
                            for (int h = 0; h < hist; h++) {
                                float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                                if (capturedTpValid) {
                                    sumDx += (hx - capturedTpX) * sc[0];
                                    sumDy += (hy - capturedTpY) * sc[1];
                                }
                                capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                            }
                            float x = ev.getX(0), y = ev.getY(0);
                            if (capturedTpValid) {
                                sumDx += (x - capturedTpX) * sc[0];
                                sumDy += (y - capturedTpY) * sc[1];
                            }
                            capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                            if (sumDx != 0f || sumDy != 0f) {
                                WaylandServer.pointerMoveDelta(winId, t, sumDx, sumDy);
                            }
                        }
                    } else {
                        capturedTpValid = false;
                    }
                    syncCapturedButtons(ev.getButtonState(), t, false);
                    return true;
                }
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    syncCapturedButtons(ev.getButtonState(), t, false);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    capturedTpValid = false;
                    syncCapturedButtons(action == MotionEvent.ACTION_UP ? ev.getButtonState() : 0,
                        t, action == MotionEvent.ACTION_CANCEL);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    capturedTpValid = false;
                    return true;
                case MotionEvent.ACTION_SCROLL:
                    dispatchCapturedScroll(winId, t, ev);
                    return true;
                default:
                    return true;
            }
        }

        /* Captured physical mouse (SOURCE_MOUSE_RELATIVE raw deltas). */
        switch (action) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE: {
                boolean dragging = (ev.getButtonState() != 0) || (lastButtonState != 0);
                int hist = ev.getHistorySize();
                if (useRelativeLock) {
                    for (int h = 0; h < hist; h++) {
                        float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                        if (dx != 0f || dy != 0f) {
                            WaylandServer.pointerRelative(winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                        }
                    }
                    float dx = ev.getX(), dy = ev.getY();
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerRelative(winId, dx, dy, ev.getEventTime() * 1000L);
                    }
                } else if (dragging) {
                    for (int h = 0; h < hist; h++) {
                        float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                        if (dx != 0f || dy != 0f) {
                            WaylandServer.pointerMoveDelta(winId, (int) ev.getHistoricalEventTime(h), dx, dy);
                        }
                    }
                    float dx = ev.getX(), dy = ev.getY();
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerMoveDelta(winId, t, dx, dy);
                    }
                } else {
                    float sumDx = 0f, sumDy = 0f;
                    for (int h = 0; h < hist; h++) {
                        sumDx += ev.getHistoricalX(0, h);
                        sumDy += ev.getHistoricalY(0, h);
                    }
                    sumDx += ev.getX();
                    sumDy += ev.getY();
                    if (sumDx != 0f || sumDy != 0f) {
                        WaylandServer.pointerMoveDelta(winId, t, sumDx, sumDy);
                    }
                }
                syncCapturedButtons(ev.getButtonState(), t, false);
                return true;
            }
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
            case MotionEvent.ACTION_UP: {
                int bs = (action == MotionEvent.ACTION_UP) ? 0 : ev.getButtonState();
                if (bs == 0 && action == MotionEvent.ACTION_DOWN && lastButtonState == 0) {
                    bs = MotionEvent.BUTTON_PRIMARY;
                }
                syncCapturedButtons(bs, t, false);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                syncCapturedButtons(0, t, true);
                return true;
            case MotionEvent.ACTION_SCROLL:
                dispatchCapturedScroll(winId, t, ev);
                return true;
            default:
                return true;
        }
    }

    private void dispatchCapturedScroll(int winId, int t, MotionEvent ev) {
        float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
        float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
        if (externalMode) {
            WaylandServer.pointerAxisAtCursor(winId, t, vs, hs, 0);
        } else {
            WaylandServer.pointer(winId, 0, 3, t, vs, hs, 0);
        }
    }

    /* ======================== EXTERNAL FALLBACK PROPORTIONAL MOUSE ======================== */

    public boolean handleExternalFallbackGenericMotion(MotionEvent ev) {
        mouseSeen = true;
        host.onHardwarePointerActivity(ev.getEventTime());
        host.onCaptureUiStateChanged();
        if (!mouseCapturePaused && !captureUnavailable && !pointerCaptureActive) {
            maybeRequestExternalCapture(false);
        }
        int winId = host.getActiveWinId();
        if (winId <= 0) return true;

        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        switch (action) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                dispatchProportionalMouseMove(winId, t, ev.getX(), ev.getY());
                if (lastButtonState != 0 && ev.getButtonState() != lastButtonState) {
                    syncExternalButtons(ev.getButtonState(), t, false);
                }
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                int bs = ev.getButtonState();
                if (action == MotionEvent.ACTION_BUTTON_PRESS
                        && mouseCapturePaused && !pointerCaptureActive && !captureUnavailable
                        && (bs & MotionEvent.BUTTON_PRIMARY) != 0 && (lastButtonState & MotionEvent.BUTTON_PRIMARY) == 0) {
                    swallowRecaptureUp = true;
                    maybeRequestExternalCapture(true);
                    return true;
                }
                if (swallowRecaptureUp && action == MotionEvent.ACTION_BUTTON_RELEASE
                        && (bs & MotionEvent.BUTTON_PRIMARY) == 0) {
                    swallowRecaptureUp = false;
                    return true;
                }
                dispatchProportionalMouseMove(winId, t, ev.getX(), ev.getY());
                syncExternalButtons(bs, t, false);
                return true;
            }
            case MotionEvent.ACTION_SCROLL: {
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointerAxisAtCursor(winId, t, vs, hs, 0);
                return true;
            }
            default:
                return false;
        }
    }

    public boolean handleExternalFallbackTouch(MotionEvent ev) {
        mouseSeen = true;
        host.onHardwarePointerActivity(ev.getEventTime());
        host.onCaptureUiStateChanged();

        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        int bs = ev.getButtonState();

        /* Re-capture on primary click on TrackpadView (consumed, no click leaked to guest). */
        if (action == MotionEvent.ACTION_DOWN
                && mouseCapturePaused && !pointerCaptureActive && !captureUnavailable
                && (bs == 0 || (bs & MotionEvent.BUTTON_PRIMARY) != 0)) {
            swallowRecaptureUp = true;
            maybeRequestExternalCapture(true);
            return true;
        }
        if (swallowRecaptureUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swallowRecaptureUp = false;
            }
            return true;
        }

        if (!mouseCapturePaused && !captureUnavailable && !pointerCaptureActive) {
            maybeRequestExternalCapture(false);
        }
        if (action == MotionEvent.ACTION_CANCEL && (pointerCaptureActive || captureRequestPending)) {
            return true;
        }
        int winId = host.getActiveWinId();
        if (winId <= 0) return true;

        if (action == MotionEvent.ACTION_MOVE) {
            int hist = ev.getHistorySize();
            for (int h = 0; h < hist; h++) {
                dispatchProportionalMouseMove(winId, (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
            }
        }
        dispatchProportionalMouseMove(winId, t, ev.getX(), ev.getY());
        if (bs == 0 && action == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) bs = 0;
        syncExternalButtons(bs, t, action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev));
        return true;
    }

    private void dispatchProportionalMouseMove(int winId, int timeMs, float vx, float vy) {
        View cv = host.getCaptureView();
        if (winId <= 0 || cv == null) return;
        int vw = cv.getWidth();
        int vh = cv.getHeight();
        int extW = host.getExternalDispWidth();
        int extH = host.getExternalDispHeight();
        if (vw <= 0 || vh <= 0 || extW <= 0 || extH <= 0) return;
        float ex = Math.max(0f, Math.min(Math.max(0f, extW - 1f), (vx / (float) vw) * (float) extW));
        float ey = Math.max(0f, Math.min(Math.max(0f, extH - 1f), (vy / (float) vh) * (float) extH));
        WaylandServer.pointer(winId, 0, 0, timeMs, ex, ey, 0);
    }
}
