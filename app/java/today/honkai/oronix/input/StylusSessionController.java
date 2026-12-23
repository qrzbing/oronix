package today.honkai.oronix.input;

import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import today.honkai.oronix.WaylandServer;

/**
 * Unified cross-screen stylus session engine shared by WaylandPointerController (phone)
 * and ExternalStylusController (external display graphics tablet mode).
 *
 * Manages native zwp_tablet_v2 vs wl_pointer fallback (locked per stroke), MMB-armed
 * stylus drag, hover proximity-out debouncing, AXIS_DISTANCE range caching & normalization,
 * pressure sanitization, tilt dispatch, and the single-source-of-truth eraser toggle state.
 */
final class StylusSessionController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;

    private static final int TABLET_HOVER = 0;
    private static final int TABLET_DOWN = 1;
    private static final int TABLET_MOVE = 2;
    private static final int TABLET_UP = 3;
    private static final int TABLET_PROX_OUT = 4;
    private static final int TABLET_CANCEL = 5;

    static final long STYLUS_PROX_OUT_DELAY_MS = 60L;
    static final long STYLUS_NEAR_WINDOW_MS = 500L;

    /* Single-source-of-truth software eraser toggle shared across phone and external display. */
    private static boolean stylusEraserToggle = false;

    static boolean isEraserToggled() {
        return stylusEraserToggle;
    }

    static boolean toggleEraserState() {
        stylusEraserToggle = !stylusEraserToggle;
        return stylusEraserToggle;
    }

    static boolean isStylusEvent(MotionEvent ev) {
        if (ev == null) return false;
        if (isFromStylusSource(ev)) return true;
        return hasStylusPointer(ev);
    }

    static boolean hasStylusPointer(MotionEvent ev) {
        if (ev == null) return false;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
    }

    static boolean isFromStylusSource(MotionEvent ev) {
        if (ev == null) return false;
        return ev.isFromSource(InputDevice.SOURCE_STYLUS)
            || ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS);
    }

    static boolean isEventCanceled(MotionEvent ev) {
        return ev != null && Build.VERSION.SDK_INT >= 33
            && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    static int stylusButtonMask(MotionEvent ev) {
        if (ev == null) return 0;
        int bs = ev.getButtonState();
        int mask = 0;
        if ((bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) mask |= 1;
        if ((bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) mask |= 2;
        return mask;
    }

    interface Host {
        View getScheduleView();
        int getActiveWinId();
        boolean isAlive();
        boolean isSessionEnabled();
        boolean isMmbArmed(int popupId);
        boolean isGuestPointerLocked();
        boolean canProcessHover();

        /** Maps raw input coordinates into target Wayland surface/external coordinates. */
        boolean mapCoordinates(float rawX, float rawY, float[] outXY);

        /** Optional tilt post-processing (e.g., 180-degree left-handed tablet flip). */
        default void adjustTiltDegrees(float[] tiltDegXY) {}

        /** Resolves target coordinates for mid-air eraser-toggle hover pulse; returns false to skip. */
        boolean resolveMidAirPulseCoords(float lastMainX, float lastMainY, float[] outXY);

        /** True on phone (send wl_pointer.leave on fallback exit/cancel); false on external display. */
        boolean shouldSendPointerLeaveOnFallbackEnd();

        /** True on external display so pen coordinate ring fades out after MMB stylus up. */
        default boolean shouldScheduleProxOutAfterMmbUp() { return false; }

        /** Touch-finger callbacks filtered through WaylandInputLogic palm rejection. */
        void onTouchDown(int popupId, long timeMs, int pid, float x, float y, MotionEvent ev);
        void onTouchMotion(int popupId, long timeMs, int pid, float x, float y, MotionEvent ev);
        void onTouchUp(int popupId, long timeMs, int pid, MotionEvent ev);
        void onTouchFrame(int popupId, long timeMs, MotionEvent ev);
        void onTouchCancel(int popupId, long timeMs);

        default void onBeforeStylusDown(long timeMs) {}
        default void onBeforeStylusHover(long timeMs) {}
        void onStylusActionStarted();
        void onStylusActionEnded(boolean cancelled);

        /** Called BEFORE emitting pointer events for MMB stylus drag (e.g., release capture on phone). */
        default void onStylusMmbStarting(float mappedX, float mappedY) {}
        default void onStylusMmbMoved(float mappedX, float mappedY) {}
        default void onStylusMmbEnded(int t, float mappedX, float mappedY, boolean cancelled, boolean fromLifecycle) {}

        default void onStylusTapDown(int popupId, float mappedX, float mappedY, long timeMs) {}
        default void onStylusTapMoved(int popupId, float mappedX, float mappedY) {}
        default void onStylusTapUp(int popupId, float mappedX, float mappedY, long timeMs, MotionEvent ev) {}
        default void onStylusTapInvalidated() {}

        default void onPenIndicatorUpdated(float rawX, float rawY, boolean down) {}
        default void onPenIndicatorCleared() {}
        default void onEraserToggled(boolean eraserOn) {}
        default void onProxOutCompleted(boolean stateChanged) {}
    }

    private final Host host;
    private final WaylandInputLogic logic = new WaylandInputLogic();
    private final float[] tmpXY = new float[2];
    private final float[] tmpPulseXY = new float[2];
    private final float[] stylusTiltBuf = new float[2];
    private final Runnable proxOutTask = this::runStylusProxOut;

    private int[] tmpPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private int[] tmpTools = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private MotionEvent activeMotionEvent;

    private boolean stylusGestureActive = false;
    private boolean stylusGestureNative = false;
    private boolean stylusNativeHovering = false;
    private boolean stylusPtrHovering = false;
    private boolean stylusHoverStreamActive = false;
    private boolean mmbStylusActive = false;
    private boolean stylusHasPos = false;
    private boolean inLifecycleReset = false;

    private int stylusWinId = 0;
    private int stylusPopup = 0;
    private int stylusToolKind = WaylandInputLogic.STYLUS_TOOL_PEN;
    private int stylusPtrBtns = 0;
    private float stylusLastX = 0f;
    private float stylusLastY = 0f;
    private float stylusMainX = 0f;
    private float stylusMainY = 0f;

    private int cachedDistDevId = -1;
    private float cachedAxisDistMax = 0f;

    private final WaylandInputLogic.Sink inputSink = new WaylandInputLogic.Sink() {
        @Override public void onTouchDown(int p, long t, int pid, float x, float y) {
            host.onTouchDown(p, t, pid, x, y, activeMotionEvent);
        }
        @Override public void onTouchMotion(int p, long t, int pid, float x, float y) {
            host.onTouchMotion(p, t, pid, x, y, activeMotionEvent);
        }
        @Override public void onTouchUp(int p, long t, int pid) {
            host.onTouchUp(p, t, pid, activeMotionEvent);
        }
        @Override public void onTouchFrame(int p, long t) {
            host.onTouchFrame(p, t, activeMotionEvent);
        }
        @Override public void onTouchCancel(int p, long t) {
            host.onTouchCancel(p, t);
        }
        @Override public void onStylusDown(int p, long t, int idx, int tk, float x, float y) {
            onDown(p, t, idx, tk, x, y, activeMotionEvent);
        }
        @Override public void onStylusMove(int p, long t, int idx, int tk, float x, float y) {
            onMove(p, t, idx, tk, x, y, activeMotionEvent);
        }
        @Override public void onStylusUp(int p, long t, int idx, int tk, float x, float y) {
            onUp(p, t, idx, tk, x, y, activeMotionEvent);
        }
        @Override public void onStylusCancel(int p, long t) {
            onCancel(t);
        }
        @Override public void onStylusHover(int p, int prev, long t, int idx, int tk, float x, float y) {
            onHover(p, t, idx, tk, x, y, activeMotionEvent);
        }
        @Override public void onStylusHoverExit(int p, long t) {
            onHoverExit();
        }
        @Override public void onStylusButton(int p, int prev, long t, int idx, int tk, boolean down, float x, float y) {
            onButton(p, t, idx, tk, down, x, y, activeMotionEvent);
        }
    };

    StylusSessionController(Host host) {
        this.host = host;
    }

    boolean isGestureActive() { return stylusGestureActive; }
    boolean isMmbActive() { return mmbStylusActive; }
    boolean isNativeHovering() { return stylusNativeHovering; }
    boolean isPtrHovering() { return stylusPtrHovering; }
    boolean isLogicStylusDown() { return logic.isStylusDown(); }
    boolean isLogicStylusHovering() { return logic.isStylusHovering(); }
    int activeGuestTouchCount() { return logic.activeGuestTouchCount(); }
    MotionEvent getActiveMotionEvent() { return activeMotionEvent; }

    boolean isActiveOrHovering() {
        return stylusGestureActive || mmbStylusActive || stylusNativeHovering || stylusPtrHovering
            || logic.isStylusDown() || logic.isStylusHovering();
    }

    boolean isStylusNear(long nowMs) {
        return isActiveOrHovering()
            || (logic.lastStylusActiveMs() > 0L && (nowMs - logic.lastStylusActiveMs()) < STYLUS_NEAR_WINDOW_MS);
    }

    boolean isStylusGenericMotion(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        return hasStylusPointer(ev)
            || (isFromStylusSource(ev) && (logic.isStylusDown() || logic.isStylusHovering()));
    }

    boolean shouldSuppressLetterboxTouch(MotionEvent ev) {
        if (ev == null) return false;
        int n = ev.getPointerCount();
        boolean isStylus = hasStylusPointer(ev);
        boolean isMouse = CapturedMouseController.isPhysicalMouseEvent(ev);
        if (!isStylus && !isMouse && n > 0) {
            int idx = ev.getActionIndex();
            if (idx >= 0 && idx < n && WaylandInputLogic.isPalmToolType(ev.getToolType(idx))) return true;
        }
        return logic.shouldSuppressLetterboxTouch(ev.getEventTime(), isStylus, isMouse);
    }

    boolean dispatchTouchEvent(int popupId, MotionEvent ev) {
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                break;
            default:
                return false;
        }
        int n = extractPointers(ev);
        boolean fromStylus = isFromStylusSource(ev);
        boolean canceled = isEventCanceled(ev);
        if (action == MotionEvent.ACTION_CANCEL && (fromStylus || hasStylusPointer(ev))) {
            stylusHoverStreamActive = false;
        }
        MotionEvent prev = activeMotionEvent;
        activeMotionEvent = ev;
        try {
            logic.onTouchEvent(popupId, action, ev.getActionIndex(), ev.getEventTime(),
                n, tmpPids, tmpTools, tmpXs, tmpYs, canceled, fromStylus,
                stylusEraserToggle, inputSink);
        } finally {
            activeMotionEvent = prev;
        }
        return true;
    }

    boolean dispatchStylusGenericMotion(int popupId, MotionEvent ev, boolean forceCancelSingle) {
        int n = extractPointers(ev);
        boolean fromStylus = isFromStylusSource(ev);
        MotionEvent prev = activeMotionEvent;
        activeMotionEvent = ev;
        try {
            return logic.onStylusGenericMotion(popupId, ev.getActionMasked(), ev.getEventTime(),
                n, tmpPids, tmpTools, tmpXs, tmpYs, fromStylus,
                stylusEraserToggle, forceCancelSingle, inputSink);
        } finally {
            activeMotionEvent = prev;
        }
    }

    void cancelAllActiveTouches(long nowMs) {
        logic.cancelAllActiveTouches(nowMs, inputSink);
    }

    void onPopupClosed(int popupId, int now) {
        logic.onPopupClosed(popupId, now, inputSink);
    }

    void resetLogicLifecycle(long nowMs) {
        boolean prev = inLifecycleReset;
        inLifecycleReset = true;
        try {
            logic.onLifecycleReset(nowMs, inputSink);
        } finally {
            inLifecycleReset = prev;
        }
    }

    void resetAllWithLogic(long nowMs, boolean fromLifecycle) {
        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);
        stylusHoverStreamActive = false;
        host.onStylusTapInvalidated();
        boolean prev = inLifecycleReset;
        inLifecycleReset = fromLifecycle;
        try {
            logic.onLifecycleReset(nowMs, inputSink);
        } finally {
            inLifecycleReset = prev;
        }
        int t = (int) nowMs;
        if (mmbStylusActive) {
            endMmbStylus(t, true, fromLifecycle);
        }
        cancelStylus(t);
    }

    private int extractPointers(MotionEvent ev) {
        int n = ev.getPointerCount();
        if (n > tmpPids.length) {
            tmpPids = new int[n];
            tmpTools = new int[n];
            tmpXs = new float[n];
            tmpYs = new float[n];
        }
        for (int i = 0; i < n; i++) {
            tmpPids[i] = ev.getPointerId(i);
            tmpTools[i] = ev.getToolType(i);
            tmpXs[i] = ev.getX(i);
            tmpYs[i] = ev.getY(i);
        }
        return n;
    }

    boolean isActiveOnPopup(int popupId) {
        return (stylusGestureActive || stylusNativeHovering || stylusPtrHovering)
            && stylusPopup == popupId;
    }

    boolean isToolEraserActive() {
        return (stylusGestureActive || stylusNativeHovering || stylusPtrHovering)
            && stylusToolKind == WaylandInputLogic.STYLUS_TOOL_ERASER;
    }

    boolean isEraserEffective() {
        return stylusEraserToggle || isToolEraserActive();
    }

    void clearHoverStreamFlag() {
        stylusHoverStreamActive = false;
    }

    void resetAll(int t, boolean fromLifecycle) {
        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);
        stylusHoverStreamActive = false;
        host.onStylusTapInvalidated();
        if (mmbStylusActive) {
            endMmbStylus(t, true, fromLifecycle);
        }
        cancelStylus(t);
    }

    void endMmbStylus(int t, boolean cancelled, boolean fromLifecycle) {
        if (!mmbStylusActive) return;
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        mmbStylusActive = false;
        if (winId > 0) {
            WaylandServer.pointer(winId, 0, 2, t, stylusLastX, stylusLastY, BTN_MIDDLE);
        }
        host.onStylusActionEnded(cancelled);
        host.onStylusMmbEnded(t, stylusLastX, stylusLastY, cancelled, fromLifecycle);
    }

    void cancelStylus(int t) {
        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        if (winId > 0) {
            if (stylusGestureActive) {
                if (stylusGestureNative) {
                    WaylandServer.tablet(winId, stylusPopup, TABLET_CANCEL, -1, t,
                        0f, 0f, 0f, 0f, 0f, 0f, 0);
                } else {
                    syncFallbackButtons(winId, stylusPopup, t, 0, stylusLastX, stylusLastY);
                }
            } else if (stylusNativeHovering) {
                WaylandServer.tablet(winId, stylusPopup, TABLET_PROX_OUT, -1, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            if (stylusPtrHovering) {
                syncFallbackButtons(winId, stylusPopup, t, 0, stylusLastX, stylusLastY);
                if (host.shouldSendPointerLeaveOnFallbackEnd()) {
                    WaylandServer.pointer(winId, stylusPopup, 4, t, 0f, 0f, 0);
                }
            }
        }
        stylusGestureActive = false;
        stylusGestureNative = false;
        stylusNativeHovering = false;
        stylusPtrHovering = false;
        stylusHoverStreamActive = false;
        stylusPtrBtns = 0;
        stylusWinId = 0;
    }

    void toggleEraser(String logPrefix) {
        int winId = host.getActiveWinId();
        if (!host.isSessionEnabled() || winId <= 0 || !host.isAlive()) return;
        boolean eraserOn = toggleEraserState();
        View sv = host.getScheduleView();
        if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Log.i(WaylandServer.TAG, logPrefix + " tool toggled -> "
            + (eraserOn ? "eraser" : "pen") + " win=" + winId);
        host.onEraserToggled(eraserOn);
        if (stylusGestureActive || mmbStylusActive || logic.isStylusDown()
                || !WaylandServer.hasTablet(winId)) {
            return;
        }
        int tk = eraserOn ? WaylandInputLogic.STYLUS_TOOL_ERASER : WaylandInputLogic.STYLUS_TOOL_PEN;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering) {
            stylusToolKind = tk;
            stylusWinId = winId;
            sendNativeTabletSample(winId, stylusPopup, TABLET_HOVER, stylusToolKind, t,
                stylusLastX, stylusLastY, 0f, 0.5f, 0f, 0f, 0);
        } else if (stylusHasPos && sv != null
                && host.resolveMidAirPulseCoords(stylusMainX, stylusMainY, tmpPulseXY)) {
            /* Pulse a brief hover on the new tool so apps like Krita switch brush/eraser UI immediately mid-air. */
            float px = tmpPulseXY[0];
            float py = tmpPulseXY[1];
            stylusWinId = winId;
            stylusPopup = 0;
            stylusToolKind = tk;
            stylusLastX = px;
            stylusLastY = py;
            stylusNativeHovering = true;
            sendNativeTabletSample(winId, 0, TABLET_HOVER, stylusToolKind, t,
                px, py, 0f, 0.5f, 0f, 0f, 0);
            sv.removeCallbacks(proxOutTask);
            sv.postDelayed(proxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    void onDown(int popupId, long timeMs, int stylusIdx, int toolKind,
                float rawX, float rawY, MotionEvent ev) {
        stylusHoverStreamActive = false;
        host.onBeforeStylusDown(timeMs);
        int winId = host.getActiveWinId();
        if (winId <= 0) return;
        if (!host.mapCoordinates(rawX, rawY, tmpXY)) return;
        float mappedX = tmpXY[0];
        float mappedY = tmpXY[1];

        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);
        int t = (int) timeMs;
        if (mmbStylusActive) endMmbStylus(t, true, false);
        if (stylusGestureActive) cancelStylus(t);

        host.onStylusActionStarted();

        if (host.isMmbArmed(popupId)) {
            host.onStylusTapInvalidated();
            int prevWin = stylusWinId > 0 ? stylusWinId : winId;
            if (stylusNativeHovering) {
                stylusNativeHovering = false;
                if (prevWin > 0) {
                    WaylandServer.tablet(prevWin, stylusPopup, TABLET_PROX_OUT, stylusToolKind, t,
                        0f, 0f, 0f, 0f, 0f, 0f, 0);
                }
            }
            if (stylusPtrHovering) {
                if (stylusPopup != 0) {
                    leaveFallbackPointer(prevWin, stylusPopup, t, stylusLastX, stylusLastY);
                } else {
                    syncFallbackButtons(prevWin, 0, t, 0, stylusLastX, stylusLastY);
                    stylusPtrHovering = false;
                }
            }
            mmbStylusActive = true;
            stylusWinId = winId;
            stylusPopup = 0;
            stylusToolKind = toolKind;
            stylusLastX = mappedX;
            stylusLastY = mappedY;
            stylusMainX = mappedX;
            stylusMainY = mappedY;
            stylusHasPos = true;
            host.onStylusMmbStarting(mappedX, mappedY);
            /* When pointer is already locked (Blender Continuous Grab), skip initial kind=0 so C re-anchors on kind=1. */
            if (!host.isGuestPointerLocked()) {
                WaylandServer.pointer(winId, 0, 0, t, mappedX, mappedY, 0);
            }
            WaylandServer.pointer(winId, 0, 1, t, mappedX, mappedY, BTN_MIDDLE);
            host.onPenIndicatorUpdated(rawX, rawY, true);
            return;
        }

        host.onStylusTapDown(popupId, mappedX, mappedY, timeMs);

        int btnMask = stylusButtonMask(ev);
        int oldWin = stylusWinId > 0 ? stylusWinId : winId;
        int oldPopup = stylusPopup;
        float oldX = stylusLastX;
        float oldY = stylusLastY;
        boolean useNative = WaylandServer.hasTablet(winId);
        if (useNative || oldPopup != popupId || oldWin != winId) {
            leaveFallbackPointer(oldWin, oldPopup, t, oldX, oldY);
        }
        if (!useNative && stylusNativeHovering) {
            stylusNativeHovering = false;
            if (oldWin > 0) {
                WaylandServer.tablet(oldWin, oldPopup, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
        }
        stylusGestureActive = true;
        stylusGestureNative = useNative;
        stylusWinId = winId;
        stylusPopup = popupId;
        stylusToolKind = toolKind;
        stylusLastX = mappedX;
        stylusLastY = mappedY;
        if (popupId == 0) {
            stylusMainX = mappedX;
            stylusMainY = mappedY;
            stylusHasPos = true;
        }

        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(winId, popupId, TABLET_DOWN, toolKind, t,
                mappedX, mappedY, pressure, 0f, tilt, orient, btnMask);
        } else {
            stylusPtrHovering = true;
            WaylandServer.pointer(winId, popupId, 0, t, mappedX, mappedY, 0);
            syncFallbackButtons(winId, popupId, t, 1 | (btnMask << 1), mappedX, mappedY);
        }
        host.onPenIndicatorUpdated(rawX, rawY, true);
    }

    void onMove(int popupId, long timeMs, int stylusIdx, int toolKind,
                float rawX, float rawY, MotionEvent ev) {
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        if (winId <= 0) return;

        View sv = host.getScheduleView();
        int t = (int) timeMs;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        int hist = validIdx ? ev.getHistorySize() : 0;

        if (mmbStylusActive) {
            if (sv != null) sv.removeCallbacks(proxOutTask);
            for (int h = 0; h < hist; h++) {
                if (host.mapCoordinates(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), tmpXY)) {
                    WaylandServer.pointer(winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                        tmpXY[0], tmpXY[1], 0);
                }
            }
            if (host.mapCoordinates(rawX, rawY, tmpXY)) {
                WaylandServer.pointer(winId, 0, 0, t, tmpXY[0], tmpXY[1], 0);
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                stylusMainX = tmpXY[0];
                stylusMainY = tmpXY[1];
                stylusHasPos = true;
                host.onStylusMmbMoved(tmpXY[0], tmpXY[1]);
            }
            host.onPenIndicatorUpdated(rawX, rawY, true);
            return;
        }

        if (!stylusGestureActive) return;
        if (sv != null) sv.removeCallbacks(proxOutTask);
        int btnMask = stylusButtonMask(ev);

        if (stylusGestureNative) {
            for (int h = 0; h < hist; h++) {
                if (host.mapCoordinates(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), tmpXY)) {
                    float hp = GraphicsTabletLogic.sanitizePressure(ev.getHistoricalPressure(stylusIdx, h));
                    float htilt = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h);
                    float horient = ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h);
                    sendNativeTabletSample(winId, stylusPopup, TABLET_MOVE, toolKind,
                        (int) ev.getHistoricalEventTime(h),
                        tmpXY[0], tmpXY[1], hp, 0f, htilt, horient, btnMask);
                }
            }
            if (host.mapCoordinates(rawX, rawY, tmpXY)) {
                float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, stylusPopup, TABLET_MOVE, toolKind, t,
                    tmpXY[0], tmpXY[1], pressure, 0f, tilt, orient, btnMask);
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                if (stylusPopup == 0) {
                    stylusMainX = tmpXY[0];
                    stylusMainY = tmpXY[1];
                    stylusHasPos = true;
                }
            }
        } else {
            for (int h = 0; h < hist; h++) {
                if (host.mapCoordinates(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), tmpXY)) {
                    WaylandServer.pointer(winId, stylusPopup, 0, (int) ev.getHistoricalEventTime(h),
                        tmpXY[0], tmpXY[1], 0);
                }
            }
            if (host.mapCoordinates(rawX, rawY, tmpXY)) {
                WaylandServer.pointer(winId, stylusPopup, 0, t, tmpXY[0], tmpXY[1], 0);
                syncFallbackButtons(winId, stylusPopup, t, 1 | (btnMask << 1), tmpXY[0], tmpXY[1]);
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                if (stylusPopup == 0) {
                    stylusMainX = tmpXY[0];
                    stylusMainY = tmpXY[1];
                    stylusHasPos = true;
                }
            }
        }
        host.onStylusTapMoved(popupId, stylusLastX, stylusLastY);
        host.onPenIndicatorUpdated(rawX, rawY, true);
    }

    void onUp(int popupId, long timeMs, int stylusIdx, int toolKind,
              float rawX, float rawY, MotionEvent ev) {
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        int t = (int) timeMs;
        View sv = host.getScheduleView();

        if (mmbStylusActive) {
            if (winId > 0 && host.mapCoordinates(rawX, rawY, tmpXY)) {
                if (tmpXY[0] != stylusLastX || tmpXY[1] != stylusLastY) {
                    WaylandServer.pointer(winId, 0, 0, t, tmpXY[0], tmpXY[1], 0);
                }
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                stylusMainX = tmpXY[0];
                stylusMainY = tmpXY[1];
                stylusHasPos = true;
                host.onStylusMmbMoved(tmpXY[0], tmpXY[1]);
            }
            endMmbStylus(t, false, false);
            host.onPenIndicatorUpdated(rawX, rawY, false);
            if (host.shouldScheduleProxOutAfterMmbUp() && sv != null) {
                sv.removeCallbacks(proxOutTask);
                sv.postDelayed(proxOutTask, STYLUS_PROX_OUT_DELAY_MS);
            }
            return;
        }

        if (!stylusGestureActive) return;
        float mappedX = stylusLastX;
        float mappedY = stylusLastY;
        if (host.mapCoordinates(rawX, rawY, tmpXY)) {
            mappedX = tmpXY[0];
            mappedY = tmpXY[1];
            stylusLastX = mappedX;
            stylusLastY = mappedY;
            if (stylusPopup == 0) {
                stylusMainX = mappedX;
                stylusMainY = mappedY;
                stylusHasPos = true;
            }
        }
        int btnMask = stylusButtonMask(ev);
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        if (winId > 0) {
            if (stylusGestureNative) {
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, stylusPopup, TABLET_UP, toolKind, t,
                    mappedX, mappedY, 0f, 0f, tilt, orient, btnMask);
            } else {
                WaylandServer.pointer(winId, stylusPopup, 0, t, mappedX, mappedY, 0);
                syncFallbackButtons(winId, stylusPopup, t, btnMask << 1, mappedX, mappedY);
            }
        }
        int liftedPopup = stylusPopup;
        stylusGestureActive = false;
        host.onStylusActionEnded(false);
        host.onPenIndicatorUpdated(rawX, rawY, false);
        if (sv != null) {
            sv.removeCallbacks(proxOutTask);
            sv.postDelayed(proxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
        host.onStylusTapUp(liftedPopup, mappedX, mappedY, timeMs, ev);
    }

    void onCancel(long timeMs) {
        stylusHoverStreamActive = false;
        host.onStylusTapInvalidated();
        int t = (int) timeMs;
        if (mmbStylusActive) {
            endMmbStylus(t, true, inLifecycleReset);
            host.onPenIndicatorCleared();
            return;
        }
        boolean wasActive = stylusGestureActive;
        cancelStylus(t);
        if (wasActive) {
            host.onStylusActionEnded(true);
        }
        host.onPenIndicatorCleared();
    }

    void onHover(int popupId, long timeMs, int stylusIdx, int toolKind,
                 float rawX, float rawY, MotionEvent ev) {
        host.onBeforeStylusHover(timeMs);
        if (mmbStylusActive || stylusGestureActive) return;
        stylusHoverStreamActive = true;
        if (!host.canProcessHover()) return;
        int winId = host.getActiveWinId();
        if (winId <= 0) return;

        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);

        int t = (int) timeMs;
        int btnMask = stylusButtonMask(ev);
        int oldWin = stylusWinId > 0 ? stylusWinId : winId;
        int oldPopup = stylusPopup;
        float oldX = stylusLastX;
        float oldY = stylusLastY;
        boolean useNative = WaylandServer.hasTablet(winId);
        /* Send pointer leave to the OLD stylusPopup BEFORE overwriting stylusPopup = popupId. */
        if (useNative || oldPopup != popupId || oldWin != winId) {
            leaveFallbackPointer(oldWin, oldPopup, t, oldX, oldY);
        }
        if (!useNative && stylusNativeHovering) {
            stylusNativeHovering = false;
            if (oldWin > 0) {
                WaylandServer.tablet(oldWin, oldPopup, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
        }
        stylusWinId = winId;
        stylusPopup = popupId;
        stylusToolKind = toolKind;

        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            int hist = validIdx ? ev.getHistorySize() : 0;
            float distMax = resolveAxisDistanceMax(ev);
            for (int h = 0; h < hist; h++) {
                if (host.mapCoordinates(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), tmpXY)) {
                    float hdist = GraphicsTabletLogic.normalizeHoverDistance(
                        ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx, h), distMax);
                    float htilt = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h);
                    float horient = ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h);
                    sendNativeTabletSample(winId, popupId, TABLET_HOVER, toolKind,
                        (int) ev.getHistoricalEventTime(h),
                        tmpXY[0], tmpXY[1], 0f, hdist, htilt, horient, btnMask);
                }
            }
            if (host.mapCoordinates(rawX, rawY, tmpXY)) {
                float dist = GraphicsTabletLogic.normalizeHoverDistance(
                    validIdx ? ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx) : 0f, distMax);
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, popupId, TABLET_HOVER, toolKind, t,
                    tmpXY[0], tmpXY[1], 0f, dist, tilt, orient, btnMask);
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                if (popupId == 0) {
                    stylusMainX = tmpXY[0];
                    stylusMainY = tmpXY[1];
                    stylusHasPos = true;
                }
            }
        } else {
            stylusPtrHovering = true;
            if (host.mapCoordinates(rawX, rawY, tmpXY)) {
                WaylandServer.pointer(winId, popupId, 0, t, tmpXY[0], tmpXY[1], 0);
                syncFallbackButtons(winId, popupId, t, btnMask << 1, tmpXY[0], tmpXY[1]);
                stylusLastX = tmpXY[0];
                stylusLastY = tmpXY[1];
                if (popupId == 0) {
                    stylusMainX = tmpXY[0];
                    stylusMainY = tmpXY[1];
                    stylusHasPos = true;
                }
            }
        }
        host.onPenIndicatorUpdated(rawX, rawY, false);
    }

    void onHoverExit() {
        stylusHoverStreamActive = false;
        if (mmbStylusActive || stylusGestureActive) return;
        /* Delay proximity_out briefly because Android emits HOVER_EXIT right before ACTION_DOWN. */
        View sv = host.getScheduleView();
        if (sv != null) {
            sv.removeCallbacks(proxOutTask);
            sv.postDelayed(proxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    void onButton(int popupId, long timeMs, int stylusIdx, int toolKind,
                  boolean tipDown, float rawX, float rawY, MotionEvent ev) {
        host.onBeforeStylusHover(timeMs);
        if (mmbStylusActive) return;
        if (tipDown && !stylusGestureActive) return;
        int winId = (tipDown && stylusWinId > 0) ? stylusWinId : host.getActiveWinId();
        if (winId <= 0 || !host.mapCoordinates(rawX, rawY, tmpXY)) {
            if (!tipDown && !stylusHoverStreamActive) logic.clearStylusHover(timeMs);
            return;
        }
        float mappedX = tmpXY[0];
        float mappedY = tmpXY[1];

        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(proxOutTask);

        int t = (int) timeMs;
        int btnMask = stylusButtonMask(ev);
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();

        if (tipDown) {
            stylusLastX = mappedX;
            stylusLastY = mappedY;
            if (stylusPopup == 0) {
                stylusMainX = mappedX;
                stylusMainY = mappedY;
                stylusHasPos = true;
            }
            stylusWinId = winId;
            stylusToolKind = toolKind;
            if (stylusGestureNative) {
                float pressure = validIdx
                    ? GraphicsTabletLogic.sanitizePressure(ev.getPressure(stylusIdx)) : 1f;
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, stylusPopup, TABLET_MOVE, toolKind, t,
                    mappedX, mappedY, pressure, 0f, tilt, orient, btnMask);
            } else {
                WaylandServer.pointer(winId, stylusPopup, 0, t, mappedX, mappedY, 0);
                syncFallbackButtons(winId, stylusPopup, t, 1 | (btnMask << 1), mappedX, mappedY);
            }
        } else {
            boolean useNative = WaylandServer.hasTablet(winId);
            int oldWin = stylusWinId > 0 ? stylusWinId : winId;
            int oldPopup = stylusPopup;
            if (useNative || oldPopup != popupId || oldWin != winId) {
                leaveFallbackPointer(oldWin, oldPopup, t, stylusLastX, stylusLastY);
            }
            if (!useNative && stylusNativeHovering) {
                stylusNativeHovering = false;
                if (oldWin > 0) {
                    WaylandServer.tablet(oldWin, oldPopup, TABLET_PROX_OUT, stylusToolKind, t,
                        0f, 0f, 0f, 0f, 0f, 0f, 0);
                }
            }
            stylusLastX = mappedX;
            stylusLastY = mappedY;
            if (popupId == 0) {
                stylusMainX = mappedX;
                stylusMainY = mappedY;
                stylusHasPos = true;
            }
            stylusWinId = winId;
            stylusPopup = popupId;
            stylusToolKind = toolKind;
            if (useNative) {
                stylusNativeHovering = true;
                float dist = validIdx
                    ? GraphicsTabletLogic.normalizeHoverDistance(
                        ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx), resolveAxisDistanceMax(ev))
                    : 0f;
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, popupId, TABLET_HOVER, toolKind, t,
                    mappedX, mappedY, 0f, dist, tilt, orient, btnMask);
            } else {
                stylusPtrHovering = true;
                WaylandServer.pointer(winId, popupId, 0, t, mappedX, mappedY, 0);
                syncFallbackButtons(winId, popupId, t, btnMask << 1, mappedX, mappedY);
            }
            if (!stylusHoverStreamActive && btnMask == 0) {
                if (sv != null) {
                    sv.postDelayed(proxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                } else {
                    logic.clearStylusHover(timeMs);
                }
            }
        }
        host.onPenIndicatorUpdated(rawX, rawY, tipDown);
    }

    private void runStylusProxOut() {
        if (!host.isAlive()) return;
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        long nowMs = SystemClock.uptimeMillis();
        int t = (int) nowMs;
        boolean changed = false;
        if (stylusNativeHovering && !stylusGestureActive) {
            stylusNativeHovering = false;
            if (winId > 0) {
                WaylandServer.tablet(winId, stylusPopup, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            changed = true;
        }
        if (stylusPtrHovering && !stylusGestureActive) {
            if (winId > 0) {
                syncFallbackButtons(winId, stylusPopup, t, 0, stylusLastX, stylusLastY);
                if (host.shouldSendPointerLeaveOnFallbackEnd()) {
                    WaylandServer.pointer(winId, stylusPopup, 4, t, 0f, 0f, 0);
                }
            }
            stylusPtrHovering = false;
            changed = true;
        }
        if (!stylusGestureActive && !mmbStylusActive) {
            stylusHoverStreamActive = false;
            if (logic.isStylusHovering()) {
                logic.clearStylusHover(nowMs);
                changed = true;
            }
        }
        host.onProxOutCompleted(changed);
    }

    private float resolveAxisDistanceMax(MotionEvent ev) {
        if (ev == null) return 0f;
        int devId = ev.getDeviceId();
        if (devId == cachedDistDevId) return cachedAxisDistMax;
        float max = 0f;
        InputDevice dev = ev.getDevice();
        if (dev == null && devId >= 0) dev = InputDevice.getDevice(devId);
        if (dev != null) {
            InputDevice.MotionRange r = dev.getMotionRange(MotionEvent.AXIS_DISTANCE, ev.getSource());
            if (r == null) r = dev.getMotionRange(MotionEvent.AXIS_DISTANCE);
            if (r != null) {
                float rm = r.getMax();
                if (Float.isFinite(rm) && rm > 0f) max = rm;
            }
        }
        cachedDistDevId = devId;
        cachedAxisDistMax = max;
        return max;
    }

    private void syncFallbackButtons(int winId, int popupId, int t, int mask, float x, float y) {
        int diff = mask ^ stylusPtrBtns;
        if (diff == 0 || winId <= 0) return;
        if ((diff & 1) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 1) != 0 ? 1 : 2, t, x, y, BTN_LEFT);
        }
        if ((diff & 2) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 2) != 0 ? 1 : 2, t, x, y, BTN_RIGHT);
        }
        if ((diff & 4) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 4) != 0 ? 1 : 2, t, x, y, BTN_MIDDLE);
        }
        stylusPtrBtns = mask;
    }

    private void leaveFallbackPointer(int winId, int popupId, int t, float x, float y) {
        if (!stylusPtrHovering) return;
        if (winId > 0) {
            syncFallbackButtons(winId, popupId, t, 0, x, y);
            WaylandServer.pointer(winId, popupId, 4, t, 0f, 0f, 0);
        }
        stylusPtrHovering = false;
    }

    private void sendNativeTabletSample(int winId, int popupId, int kind, int toolKind, int timeMs,
                                        float x, float y, float pressure, float distance,
                                        float tiltRad, float orientRad, int btnMask) {
        GraphicsTabletLogic.stylusTiltToDeg(tiltRad, orientRad, stylusTiltBuf);
        host.adjustTiltDegrees(stylusTiltBuf);
        WaylandServer.tablet(winId, popupId, kind, toolKind, timeMs, x, y,
            pressure, distance, stylusTiltBuf[0], stylusTiltBuf[1], btnMask);
    }
}
