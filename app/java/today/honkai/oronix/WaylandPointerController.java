package today.honkai.oronix;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

/**
 * Translates Android touch, mouse, pointer capture, trackpad gesture, and stylus events into
 * Wayland seat/tablet events for WaylandActivity and its popups.
 */
final class WaylandPointerController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;
    private static final long MOUSE_NAV_SYNTH_SUPPRESS_MS = 500L;
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int EMU_NONE = 0;
    private static final int EMU_PENDING = 1;
    private static final int EMU_SCROLL = 2;
    private static final int EMU_DRAG = 3;
    private static final int EMU_DONE = 4;
    private static final int EMU_PINCH = 5;
    private static final int CLASSIFICATION_MULTI_FINGER_SWIPE = 4; /* @hide in AOSP MotionEvent */
    private static final int AXIS_GESTURE_SWIPE_FINGER_COUNT = 53;  /* @hide in AOSP MotionEvent */
    private static final int GESTURE_PHASE_BEGIN = 0;
    private static final int GESTURE_PHASE_UPDATE = 1;
    private static final int GESTURE_PHASE_END = 2;
    private static final int GESTURE_PHASE_CANCEL = 3;
    private static final int TP_GESTURE_NONE = 0;
    private static final int TP_GESTURE_PINCH = 1;
    private static final int TP_GESTURE_TWO_FINGER_SWIPE = 2;
    private static final int TP_GESTURE_MULTI_FINGER_SWIPE = 3;
    private static final float[] DEFAULT_TP_CAPTURE_SCALE = new float[] { 1.0f, 1.0f };
    private static final int TABLET_HOVER = 0;
    private static final int TABLET_DOWN = 1;
    private static final int TABLET_MOVE = 2;
    private static final int TABLET_UP = 3;
    private static final int TABLET_PROX_OUT = 4;
    private static final int TABLET_CANCEL = 5;
    private static final long STYLUS_PROX_OUT_DELAY_MS = 60L;
    private static final long STYLUS_NEAR_WINDOW_MS = 500L;
    private static final long MMB_CAPTURE_GRACE_MS = 120L;
    private static final int MMB_NONE = 0;
    private static final int MMB_TOUCH = 1;
    private static final int MMB_STYLUS = 2;
    private static final int MMB_3F = 3;
    private static final String ACTION_OPLUS_PENCIL_DOUBLE_CLICK = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK";
    private static final String ACTION_OPLUS_PENCIL_SINGLE_CLICK = "com.oplus.ipemanager.action.PENCIL_SINGLE_CLICK";

    private final WaylandActivity act;
    private final ModifierRailLogic railLogic;
    private int lastButtonState = 0;
    private boolean resumed = false;
    private boolean windowFocused = false;
    private boolean surfaceAttached = false;
    private boolean pointerLocked = false;
    private boolean pointerCaptureActive = false;
    private boolean canvasTouchActionActive = false;
    private boolean canvasStylusActionActive = false;
    private boolean canvasMouseActionActive = false;
    private boolean mmbDragActive = false;
    private boolean trackpadMode = false;
    private boolean trackpadGestureActive = false;
    private boolean trackpadMmbActive = false;
    private boolean softCursorSuppressedByOther = false;
    private boolean softCursorActive = false;
    private final float[] tmpCursorXY = new float[2];
    private boolean mmb3Draining = false;
    private boolean mmb3MotionDirty = false;
    private int mmbMode = MMB_NONE;
    private int mmbTouchPid = -1;
    private float mmbLastX = 0f, mmbLastY = 0f;
    private long mmbEndedUptimeMs = 0L;
    private final int[] touchPosPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] touchPosXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] touchPosYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private int touchPosCount = 0;
    private boolean capturedTpValid = false;
    private int capturedTpDeviceId = -1;
    private float capturedTpX, capturedTpY;
    private final SparseArray<float[]> capturedTpScales = new SparseArray<>();
    private int tpGestureMode = TP_GESTURE_NONE;
    private int tpGesturePopup = 0;
    private float tpPinchScale = 1.0f;
    private int tpScrollAxes = 0;
    private int tpSwipeFingers = 3;
    private float tpLastX, tpLastY;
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
    private boolean emuActive, emuCanDrag, emuMotionDirty, emuCanPinch;
    private int emuMode = EMU_NONE, emuPopup, emuScrollAxes, emuLastTapPopup = -1, emuCount = 0;
    private float emuDownX, emuDownY, emuLastX, emuLastY, emuLastTapX, emuLastTapY;
    private float emuPinchStartSpan, emuPinchLastAngle, emuPinchScale = 1.0f;
    private long emuLastTapTime;
    private final int[] emuPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] emuXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] emuYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    /* Activity-wide stylus + palm-rejection state machine shared across main canvas, popups, and letterbox. */
    private final WaylandInputLogic logic = new WaylandInputLogic();
    private boolean nativeTouchActive = false;
    private boolean touchPopupGestureActive = false;
    private int touchPopupGestureId = 0;
    private int[] tmpPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private int[] tmpTools = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private MotionEvent activeMotionEvent;
    /* Stylus state: native zwp_tablet_v2 proximity/stroke or wl_pointer fallback (locked per stroke). */
    private static boolean stylusEraserToggle = false;
    private final float[] stylusTiltBuf = new float[2];
    private boolean stylusGestureActive, stylusGestureNative, stylusNativeHovering, stylusPtrHovering;
    private boolean stylusHoverStreamActive, stylusHasPos, pencilReceiverRegistered;
    private int stylusPopup, stylusToolKind, stylusPtrBtns;
    private float stylusLastX, stylusLastY, stylusMainX, stylusMainY;
    private int cachedDistDevId = -1;
    private float cachedAxisDistMax = 0f;

    static boolean isStylusEraserToggled() {
        return stylusEraserToggle;
    }

    static boolean toggleStylusEraserState() {
        stylusEraserToggle = !stylusEraserToggle;
        return stylusEraserToggle;
    }

    private final WaylandInputLogic.Sink inputSink = new WaylandInputLogic.Sink() {
        @Override
        public void onTouchDown(int popupId, long timeMs, int pid, float x, float y) {
            handleLogicTouchDown(popupId, timeMs, pid, x, y);
        }

        @Override
        public void onTouchMotion(int popupId, long timeMs, int pid, float x, float y) {
            handleLogicTouchMotion(popupId, timeMs, pid, x, y);
        }

        @Override
        public void onTouchUp(int popupId, long timeMs, int pid) {
            handleLogicTouchUp(popupId, timeMs, pid);
        }

        @Override
        public void onTouchFrame(int popupId, long timeMs) {
            handleLogicTouchFrame(popupId, timeMs);
        }

        @Override
        public void onTouchCancel(int popupId, long timeMs) {
            handleLogicTouchCancel(popupId, timeMs);
        }

        @Override
        public void onStylusDown(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusDown(popupId, timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusMove(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusMove(popupId, timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusUp(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusUp(popupId, timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusCancel(int popupId, long timeMs) {
            handleLogicStylusCancel(popupId, timeMs);
        }

        @Override
        public void onStylusHover(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusHover(popupId, timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusHoverExit(int popupId, long timeMs) {
            handleLogicStylusHoverExit();
        }

        @Override
        public void onStylusButton(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, boolean tipDown, float x, float y) {
            handleLogicStylusButton(popupId, timeMs, stylusIdx, toolKind, tipDown, x, y);
        }
    };

    private final BroadcastReceiver pencilClickReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            onPencilClickReceive(intent);
        }
    };

    private final TrackpadLogic.Sink trackpadSink = new TrackpadLogic.Sink() {
        @Override
        public void onActionStarted(boolean isMmb) {
            if (isMmb) {
                mmbDragActive = true;
                trackpadMmbActive = true;
                mmbEndedUptimeMs = 0L;
                if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
                if (pointerCaptureActive) releasePointerCaptureLocally();
                updateRailPointerCaptureState();
            }
            beginCanvasTouchAction();
        }

        @Override
        public void onActionEnded(boolean isMmb, boolean cancelled) {
            finishCanvasTouchAction(cancelled);
            if (isMmb || trackpadMmbActive) {
                mmbDragActive = false;
                trackpadMmbActive = false;
                boolean fromLifecycle = cancelled
                    && (!resumed || !windowFocused || !surfaceAttached || act.isFinishing() || act.isDestroyed());
                if (fromLifecycle) {
                    mmbEndedUptimeMs = 0L;
                    if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
                    updateRailPointerCaptureState();
                } else {
                    mmbEndedUptimeMs = SystemClock.uptimeMillis();
                    if (act.sv != null) {
                        act.sv.removeCallbacks(mmbPostUpSyncTask);
                        act.sv.postDelayed(mmbPostUpSyncTask, MMB_CAPTURE_GRACE_MS);
                    }
                    syncPointerCapture();
                }
            }
        }

        @Override
        public void onMoveDelta(float dxLog, float dyLog, long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerMoveDelta(act.winId, (int) timeMs, dxLog, dyLog);
            act.updateFallbackCursorOverlay();
        }

        @Override
        public void onButton(int button, boolean pressed, long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerButtonAtCursor(act.winId, (int) timeMs, button, pressed);
            act.updateFallbackCursorOverlay();
        }

        @Override
        public void onSingleLeftTapCompleted(long timeMs) {
            if (act.winId <= 0 || activeMotionEvent == null) return;
            WaylandServer.getSoftCursorPos(act.winId, tmpCursorXY);
            if (tmpCursorXY[0] >= 0f && tmpCursorXY[1] >= 0f) {
                act.ime.maybeReshowImeAfterTap(0, tmpCursorXY[0], tmpCursorXY[1], tapDownTime,
                    false, tapWasPopupOpen, tapDownImeSeq, activeMotionEvent);
            }
        }

        @Override
        public void onScroll(float vDeltaLog, float hDeltaLog, long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerAxisAtCursor(act.winId, (int) timeMs, vDeltaLog, hDeltaLog, AXIS_FINGER);
            act.updateFallbackCursorOverlay();
        }

        @Override
        public void onScrollStop(int axesMask, long timeMs) {
            if (act.winId <= 0 || axesMask == 0) return;
            WaylandServer.pointerAxisAtCursor(act.winId, (int) timeMs, 0f, 0f, AXIS_STOP | (axesMask << 2));
        }

        @Override
        public void onPinchBegin(long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(act.winId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
            act.updateFallbackCursorOverlay();
        }

        @Override
        public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(act.winId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                (int) timeMs, 2, dxLog, dyLog, scale, rotationDeg);
        }

        @Override
        public void onPinchEnd(boolean cancelled, long timeMs) {
            if (act.winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(act.winId, WaylandServer.PTR_GESTURE_PINCH,
                cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }

        @Override
        public void onPinchWheelSteps(int discreteSteps, long timeMs) {
            if (act.winId <= 0 || discreteSteps == 0) return;
            WaylandServer.pointerCtrlWheelAtCursor(act.winId, (int) timeMs, discreteSteps);
            act.updateFallbackCursorOverlay();
        }
    };

    private final TrackpadLogic trackpad = new TrackpadLogic(trackpadSink);

    private final Runnable emuLongPressTask = this::runEmuLongPress;
    private final Runnable stylusProxOutTask = this::runStylusProxOut;
    private final Runnable mmbPostUpSyncTask = this::runMmbPostUpSync;

    WaylandPointerController(WaylandActivity act, ModifierRailLogic railLogic) {
        this.act = act;
        this.railLogic = railLogic;
    }

    boolean isTrackpadMode() {
        return trackpadMode;
    }

    boolean isFingerTouchEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (hasStylusPointer(ev) || isPointerEvent(ev)) return false;
        return !isFromStylusSource(ev);
    }

    void syncTrackpadSettings() {
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        trackpad.setDisplayMetrics(dm.xdpi, dm.ydpi, dm.density);
        trackpad.setSensitivity(Distro.getTrackpadSensitivity(act));
        trackpad.setNaturalScroll(Distro.isTrackpadNaturalScroll(act));
        trackpad.setTapClickEnabled(Distro.isTrackpadTapClick(act));
        trackpad.setThreeFingerMmbDrag(Distro.isThreeFingerMmbEnabled(act));

        boolean nextMode = Distro.isTrackpadMode(act);
        boolean modeChanged = nextMode != trackpadMode;
        if (modeChanged) {
            int now = (int) SystemClock.uptimeMillis();
            cancelAllActiveTouches(now);
            trackpad.reset(now);
            trackpadGestureActive = false;
            trackpadMode = nextMode;
            if (trackpadMode) softCursorSuppressedByOther = false;
        }
        syncSoftCursor(modeChanged);
    }

    private boolean hasValidMainSurface() {
        if (act.sv == null) return false;
        Surface s = act.sv.getHolder().getSurface();
        return s != null && s.isValid() && act.sv.getWidth() > 0 && act.sv.getHeight() > 0;
    }

    private boolean shouldShowSoftCursor() {
        return trackpadMode
            && !softCursorSuppressedByOther
            && act.winId > 0
            && resumed
            && windowFocused
            && surfaceAttached
            && !act.isFinishing()
            && !act.isDestroyed()
            && hasValidMainSurface();
    }

    private void syncSoftCursor(boolean force) {
        boolean want = shouldShowSoftCursor();
        if (act.winId > 0 && (force || want != softCursorActive)) {
            softCursorActive = want;
            WaylandServer.setSoftCursor(act.winId, want);
        } else if (act.winId <= 0) {
            softCursorActive = false;
        }
        act.updateFallbackCursorOverlay();
    }

    private void onHardwarePointerActivity(long timeMs) {
        if (trackpadGestureActive || trackpad.isActive()) {
            trackpad.cancel(timeMs);
            trackpadGestureActive = false;
            endTouchPopupGesture();
        }
        if (!softCursorSuppressedByOther) {
            softCursorSuppressedByOther = true;
            syncSoftCursor(false);
        }
    }

    private void onStylusSuppressSoftCursor(long timeMs) {
        if (trackpadGestureActive || trackpad.isActive()) {
            trackpad.cancel(timeMs);
            trackpadGestureActive = false;
            endTouchPopupGesture();
        }
        if (!softCursorSuppressedByOther) {
            softCursorSuppressedByOther = true;
            syncSoftCursor(false);
        }
    }

    private float toScreenRawX(float x) {
        MotionEvent ev = activeMotionEvent;
        if (ev != null && ev.getPointerCount() > 0) {
            float off = ev.getRawX() - ev.getX(0);
            if (Float.isFinite(off)) return x + off;
        }
        return x;
    }

    private float toScreenRawY(float y) {
        MotionEvent ev = activeMotionEvent;
        if (ev != null && ev.getPointerCount() > 0) {
            float off = ev.getRawY() - ev.getY(0);
            if (Float.isFinite(off)) return y + off;
        }
        return y;
    }

    private void runMmbPostUpSync() {
        mmbEndedUptimeMs = 0L;
        if (act.isFinishing() || act.isDestroyed()) return;
        syncPointerCapture();
    }

    boolean isStylusNear(long nowMs) {
        return logic.isStylusDown() || logic.isStylusHovering()
            || stylusGestureActive || stylusNativeHovering || stylusPtrHovering
            || (logic.lastStylusActiveMs() > 0L && (nowMs - logic.lastStylusActiveMs()) < STYLUS_NEAR_WINDOW_MS);
    }

    boolean isPointerCaptureRailCollapsed() {
        if (mmbDragActive) return false;
        if (mmbEndedUptimeMs > 0L
            && (SystemClock.uptimeMillis() - mmbEndedUptimeMs) < MMB_CAPTURE_GRACE_MS) {
            return false;
        }
        return pointerLocked || pointerCaptureActive;
    }

    private void updateRailPointerCaptureState() {
        railLogic.setPointerCaptured(isPointerCaptureRailCollapsed());
    }

    private void beginCanvasTouchAction() {
        if (!canvasTouchActionActive) {
            canvasTouchActionActive = true;
            railLogic.onCanvasActionStarted();
        }
    }

    private void finishCanvasTouchAction(boolean cancelled) {
        if (canvasTouchActionActive) {
            canvasTouchActionActive = false;
            if (cancelled) railLogic.onCanvasActionCancelled();
            else railLogic.onCanvasActionEnded();
        }
    }

    private void beginCanvasStylusAction() {
        if (!canvasStylusActionActive) {
            canvasStylusActionActive = true;
            railLogic.onCanvasActionStarted();
        }
    }

    private void finishCanvasStylusAction(boolean cancelled) {
        if (canvasStylusActionActive) {
            canvasStylusActionActive = false;
            if (cancelled) railLogic.onCanvasActionCancelled();
            else railLogic.onCanvasActionEnded();
        }
    }

    private void beginCanvasMouseAction() {
        if (!canvasMouseActionActive) {
            canvasMouseActionActive = true;
            railLogic.onCanvasActionStarted();
        }
    }

    private void finishCanvasMouseAction(boolean cancelled) {
        if (canvasMouseActionActive) {
            canvasMouseActionActive = false;
            if (cancelled) railLogic.onCanvasActionCancelled();
            else railLogic.onCanvasActionEnded();
        }
    }

    private void touchPosPut(int pid, float x, float y) {
        for (int i = 0; i < touchPosCount; i++) {
            if (touchPosPids[i] == pid) {
                touchPosXs[i] = x;
                touchPosYs[i] = y;
                return;
            }
        }
        if (touchPosCount < touchPosPids.length) {
            touchPosPids[touchPosCount] = pid;
            touchPosXs[touchPosCount] = x;
            touchPosYs[touchPosCount] = y;
            touchPosCount++;
        }
    }

    private void touchPosRemove(int pid) {
        for (int i = 0; i < touchPosCount; i++) {
            if (touchPosPids[i] == pid) {
                for (int j = i + 1; j < touchPosCount; j++) {
                    touchPosPids[j - 1] = touchPosPids[j];
                    touchPosXs[j - 1] = touchPosXs[j];
                    touchPosYs[j - 1] = touchPosYs[j];
                }
                touchPosCount--;
                return;
            }
        }
    }

    private float touchPosCentroid(boolean isY) {
        if (touchPosCount <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < touchPosCount; i++) {
            sum += isY ? touchPosYs[i] : touchPosXs[i];
        }
        return sum / touchPosCount;
    }

    private void startMmbDrag(int mode, int touchPid, int t, float x, float y) {
        mmbDragActive = true;
        mmbMode = mode;
        mmbTouchPid = touchPid;
        mmbLastX = x;
        mmbLastY = y;
        mmbEndedUptimeMs = 0L;
        if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
        if (pointerCaptureActive) releasePointerCaptureLocally();
        updateRailPointerCaptureState();
        if (act.winId > 0) {
            /* When pointer is already locked (Blender Continuous Grab), skip initial kind=0 so C re-anchors on kind=1. */
            if (!pointerLocked) WaylandServer.pointer(act.winId, 0, 0, t, x, y, 0);
            WaylandServer.pointer(act.winId, 0, 1, t, x, y, BTN_MIDDLE);
        }
    }

    private void endMmbDrag(int t, boolean isStylus, boolean cancelled, boolean fromLifecycle) {
        if (mmbMode == MMB_NONE && !mmbDragActive) return;
        if (act.winId > 0) {
            WaylandServer.pointer(act.winId, 0, 2, t, mmbLastX, mmbLastY, BTN_MIDDLE);
        }
        mmbMode = MMB_NONE;
        mmbTouchPid = -1;
        mmb3MotionDirty = false;
        mmbDragActive = false;
        if (isStylus) finishCanvasStylusAction(cancelled);
        else finishCanvasTouchAction(cancelled);
        if (fromLifecycle) {
            mmbEndedUptimeMs = 0L;
            if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
            updateRailPointerCaptureState();
        } else {
            mmbEndedUptimeMs = SystemClock.uptimeMillis();
            if (act.sv != null) {
                act.sv.removeCallbacks(mmbPostUpSyncTask);
                act.sv.postDelayed(mmbPostUpSyncTask, MMB_CAPTURE_GRACE_MS);
            }
            syncPointerCapture();
        }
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
        long nowMs = SystemClock.uptimeMillis();
        int t = (int) nowMs;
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
        if (!stylusGestureActive && mmbMode != MMB_STYLUS) {
            stylusHoverStreamActive = false;
            if (logic.isStylusHovering()) {
                logic.clearStylusHover(nowMs);
            }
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

    void toggleStylusEraser() {
        if (act.winId <= 0 || act.isFinishing() || act.isDestroyed()) return;
        boolean eraserOn = toggleStylusEraserState();
        if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Log.i("OronixWL", "Stylus tool toggled -> " + (eraserOn ? "eraser" : "pen") + " win=" + act.winId);
        if (stylusGestureActive || logic.isStylusDown() || !WaylandServer.hasTablet(act.winId)) return;
        int tk = eraserOn ? 1 : 0;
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

    boolean isPointerLockedOrCaptured() {
        return pointerLocked || pointerCaptureActive;
    }

    void escapePointerConstraint(long timeMs) {
        int t = (int) timeMs;
        if (lastButtonState != 0 && act.winId > 0) syncMouseButtons(0, t, 0, 0f, 0f, true, true);
        releasePointerCaptureLocally();
        if (act.winId > 0) WaylandServer.unlockPointer(act.winId);
        updateRailPointerCaptureState();
    }

    boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) {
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

    private void endTouchPopupGesture() {
        if (!touchPopupGestureActive) return;
        int pid = touchPopupGestureId;
        touchPopupGestureActive = false;
        touchPopupGestureId = 0;
        if (pid > 0) act.popups.endPopupGesture(pid);
    }

    void cancelAllActiveTouches(int now) {
        logic.cancelAllActiveTouches(now, inputSink);
        if (trackpadGestureActive || trackpad.isActive()) {
            trackpad.cancel(now);
            trackpadGestureActive = false;
        }
        if (mmbMode == MMB_TOUCH || mmbMode == MMB_3F) {
            endMmbDrag(now, false, true, true);
        }
        mmb3Draining = false;
        touchPosCount = 0;
        cancelEmuTouch(now);
        if (nativeTouchActive) {
            if (act.winId > 0) WaylandServer.touch(act.winId, touchPopupGestureId, 4, now, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        finishCanvasTouchAction(true);
        endTouchPopupGesture();
    }

    void onResume() {
        resumed = true;
        windowFocused = act.hasWindowFocus();
        registerPencilClickReceiver();
        syncSoftCursor(true);
    }

    void onPause() {
        resumed = false;
        windowFocused = false;
        unregisterPencilClickReceiver();
        mmbEndedUptimeMs = 0L;
        if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
        int now = (int) SystemClock.uptimeMillis();
        if (lastButtonState != 0 && act.winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true, true);
        cancelActiveGestures(now);
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onWindowFocusGained() {
        windowFocused = true;
        syncSoftCursor(true);
    }

    void onWindowFocusLost() {
        windowFocused = false;
        mmbEndedUptimeMs = 0L;
        if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
        int now = (int) SystemClock.uptimeMillis();
        if (lastButtonState != 0 && act.winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true, true);
        cancelActiveGestures(now);
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onDestroy() {
        resumed = false;
        windowFocused = false;
        surfaceAttached = false;
        unregisterPencilClickReceiver();
        mmbEndedUptimeMs = 0L;
        if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
        capturedTpScales.clear();
        int now = (int) SystemClock.uptimeMillis();
        cancelActiveGestures(now);
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onSurfaceChanged() {
        surfaceAttached = true;
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        trackpad.setDisplayMetrics(dm.xdpi, dm.ydpi, dm.density);
        syncSoftCursor(true);
    }

    void onSurfaceDestroyed() {
        surfaceAttached = false;
        mmbEndedUptimeMs = 0L;
        if (act.sv != null) act.sv.removeCallbacks(mmbPostUpSyncTask);
        int t = (int) SystemClock.uptimeMillis();
        releasePointerCaptureLocally();
        cancelActiveGestures(t);
        updateRailPointerCaptureState();
        syncSoftCursor(true);
    }

    void onPopupClosed(int popupId, int now) {
        logic.onPopupClosed(popupId, now, inputSink);
        if (emuActive && emuPopup == popupId) {
            cancelEmuTouch(now);
            finishCanvasTouchAction(true);
        }
        if (touchPopupGestureActive && touchPopupGestureId == popupId) endTouchPopupGesture();
        if ((stylusGestureActive || stylusNativeHovering || stylusPtrHovering) && stylusPopup == popupId) {
            cancelStylus(now);
            finishCanvasStylusAction(true);
        }
        if (tpGestureMode != TP_GESTURE_NONE && tpGesturePopup == popupId) {
            cancelTrackpadGesture(now);
        }
        syncSoftCursor(false);
    }

    void cancelActiveGestures(int now) {
        stylusHoverStreamActive = false;
        logic.onLifecycleReset(now, inputSink);
        trackpad.reset(now);
        trackpadGestureActive = false;
        if (mmbDragActive || mmbMode != MMB_NONE) {
            endMmbDrag(now, mmbMode == MMB_STYLUS, true, true);
        }
        mmb3Draining = false;
        touchPosCount = 0;
        cancelEmuTouch(now);
        if (nativeTouchActive) {
            if (act.winId > 0) WaylandServer.touch(act.winId, touchPopupGestureId, 4, now, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        endTouchPopupGesture();
        cancelStylus(now);
        cancelTrackpadGesture(now);
        finishCanvasTouchAction(true);
        finishCanvasStylusAction(true);
        finishCanvasMouseAction(true);
    }

    private static boolean hasStylusPointer(MotionEvent ev) {
        if (ev == null) return false;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
    }

    private static boolean isFromStylusSource(MotionEvent ev) {
        if (ev == null) return false;
        if (ev.isFromSource(InputDevice.SOURCE_STYLUS)) return true;
        return Build.VERSION.SDK_INT >= 23 && ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS);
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

    private static boolean isPointerEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0 || hasStylusPointer(ev)) return false;
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private static boolean isEventCanceled(MotionEvent ev) {
        return Build.VERSION.SDK_INT >= 33 && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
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

    boolean shouldSuppressLetterboxTouch(MotionEvent ev) {
        if (ev == null) return false;
        int n = ev.getPointerCount();
        boolean isStylus = hasStylusPointer(ev);
        boolean isMouse = isPointerEvent(ev);
        if (!isStylus && !isMouse && n > 0) {
            int idx = ev.getActionIndex();
            if (idx >= 0 && idx < n && WaylandInputLogic.isPalmToolType(ev.getToolType(idx))) {
                return true;
            }
        }
        return logic.shouldSuppressLetterboxTouch(ev.getEventTime(), isStylus, isMouse);
    }

    void onPointerLockChanged(boolean locked) {
        pointerLocked = locked;
        if (act.isFinishing() || act.isDestroyed()) return;
        if (act.sv == null) {
            updateRailPointerCaptureState();
            return;
        }
        syncPointerCapture();
    }

    private void releasePointerCaptureLocally() {
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        if (act.sv != null && act.sv.hasPointerCapture()) act.sv.releasePointerCapture();
        pointerCaptureActive = false;
    }

    void syncPointerCapture() {
        if (act.sv == null) {
            updateRailPointerCaptureState();
            return;
        }
        boolean inGrace = mmbEndedUptimeMs > 0L
            && (SystemClock.uptimeMillis() - mmbEndedUptimeMs) < MMB_CAPTURE_GRACE_MS;
        boolean want = pointerLocked && !mmbDragActive && !inGrace
            && resumed && act.hasWindowFocus() && !act.isFinishing() && !act.isDestroyed();
        if (want) {
            if (!act.sv.hasFocus()) act.sv.requestFocus();
            if (!act.sv.hasPointerCapture()) act.sv.requestPointerCapture();
        } else {
            releasePointerCaptureLocally();
        }
        updateRailPointerCaptureState();
    }

    void handlePointerCaptureChange(boolean hasCapture) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        if (hasCapture) {
            if (!pointerLocked || mmbDragActive || !resumed || !act.hasWindowFocus()
                || act.isFinishing() || act.isDestroyed()) {
                if (act.sv != null && act.sv.hasPointerCapture()) act.sv.releasePointerCapture();
                pointerCaptureActive = false;
            }
        } else if (wasActive && pointerLocked && !mmbDragActive && resumed && act.hasWindowFocus() && act.winId > 0) {
            /* Capture was revoked while focused (e.g. system release shortcut): notify client so user is never trapped. */
            WaylandServer.unlockPointer(act.winId);
        }
        updateRailPointerCaptureState();
    }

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
            ? DesktopLogic.touchpadCaptureScale(rx.getResolution(), rx.getRange(), DesktopLogic.TOUCHPAD_DEFAULT_WIDTH_MM)
            : 1.0f;
        float sy = ry != null
            ? DesktopLogic.touchpadCaptureScale(ry.getResolution(), ry.getRange(), DesktopLogic.TOUCHPAD_DEFAULT_HEIGHT_MM)
            : 1.0f;
        float[] sc = new float[] { sx, sy };
        if (capturedTpScales.size() >= 32) capturedTpScales.clear();
        capturedTpScales.put(devId, sc);
        return sc;
    }

    boolean handleCapturedPointer(MotionEvent ev) {
        if (act.winId <= 0 || ev == null) return false;
        onHardwarePointerActivity(ev.getEventTime());
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();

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
                    if (capturedTpValid) { capturedTpX = ev.getX(0); capturedTpY = ev.getY(0); }
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (ev.getPointerCount() == 1) {
                        capturedTpDeviceId = devId;
                        int hist = ev.getHistorySize();
                        for (int h = 0; h < hist; h++) {
                            float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                            if (capturedTpValid) {
                                float dx = (hx - capturedTpX) * sc[0], dy = (hy - capturedTpY) * sc[1];
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerRelative(act.winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                                }
                            }
                            capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                        }
                        float x = ev.getX(0), y = ev.getY(0);
                        if (capturedTpValid) {
                            float dx = (x - capturedTpX) * sc[0], dy = (y - capturedTpY) * sc[1];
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
                    syncMouseButtons(0, t, action == MotionEvent.ACTION_UP ? ev.getButtonState() : 0, 0f, 0f, true,
                        action == MotionEvent.ACTION_CANCEL);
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
                syncMouseButtons(0, t, 0, 0f, 0f, true, true);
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
        syncMouseButtons(popupId, t, state, x, y, relative, false);
    }

    private void syncMouseButtons(int popupId, int t, int state, float x, float y, boolean relative, boolean cancelled) {
        int prev = lastButtonState;
        int diff = state ^ prev;
        if (diff == 0) return;
        if (prev == 0 && state != 0) beginCanvasMouseAction();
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
        if (prev != 0 && state == 0) finishCanvasMouseAction(cancelled);
    }

    private static float clampPinchScale(float s) {
        if (!Float.isFinite(s) || s <= 0.01f) return 0.01f;
        if (s > 100.0f) return 100.0f;
        return s;
    }

    private static float normalizeAngleDeg(float deg) {
        if (!Float.isFinite(deg)) return 0f;
        while (deg > 180f) deg -= 360f;
        while (deg < -180f) deg += 360f;
        return deg;
    }

    private void cancelTrackpadGesture(int t) {
        if (tpGestureMode == TP_GESTURE_NONE) return;
        if (act.winId > 0) {
            if (tpGestureMode == TP_GESTURE_PINCH) {
                WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_CANCEL,
                    t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
            } else if (tpGestureMode == TP_GESTURE_TWO_FINGER_SWIPE) {
                if (tpScrollAxes != 0) {
                    WaylandServer.pointer(act.winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                }
            } else if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_CANCEL,
                    t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
            }
        }
        tpGestureMode = TP_GESTURE_NONE;
        tpPinchScale = 1.0f;
        tpScrollAxes = 0;
        if (lastButtonState == 0) finishCanvasMouseAction(true);
    }

    private void emitTrackpadScrollSample(int t, float sx, float sy, float ox, float oy, float curX, float curY) {
        float d = act.getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 1f;
        float vs, hs;
        if ((Float.isFinite(sx) && sx != 0f) || (Float.isFinite(sy) && sy != 0f)) {
            vs = Float.isFinite(sy) ? (sy / d) : 0f;
            hs = Float.isFinite(sx) ? (sx / d) : 0f;
        } else if ((Float.isFinite(ox) && ox != 0f) || (Float.isFinite(oy) && oy != 0f)) {
            vs = Float.isFinite(oy) ? (-oy * 650f) : 0f;
            hs = Float.isFinite(ox) ? (-ox * 1000f) : 0f;
        } else {
            vs = -(curY - tpLastY) / d;
            hs = -(curX - tpLastX) / d;
        }
        tpLastX = curX;
        tpLastY = curY;
        int iv = (int) (vs * 256f), ih = (int) (hs * 256f);
        if (iv != 0) tpScrollAxes |= 1;
        if (ih != 0) tpScrollAxes |= 2;
        if (iv != 0 || ih != 0) {
            WaylandServer.pointer(act.winId, tpGesturePopup, 3, t, vs, hs, AXIS_FINGER);
        }
    }

    private void emitTrackpadSwipeSample(int t, float ox, float oy, float curX, float curY) {
        float dxPx, dyPx;
        if ((Float.isFinite(ox) && ox != 0f) || (Float.isFinite(oy) && oy != 0f)) {
            float d = act.getResources().getDisplayMetrics().density;
            if (d <= 0f) d = 1f;
            dxPx = Float.isFinite(ox) ? (ox * 1000f * d) : 0f;
            dyPx = Float.isFinite(oy) ? (oy * 650f * d) : 0f;
        } else {
            dxPx = curX - tpLastX;
            dyPx = curY - tpLastY;
        }
        tpLastX = curX;
        tpLastY = curY;
        if (dxPx != 0f || dyPx != 0f) {
            WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_UPDATE,
                t, tpSwipeFingers, -1f, -1f, dxPx, dyPx, 0f, 0f);
        }
    }

    /**
     * Intercepts Android 14+ (API 34+) touchpad pinch, two-finger scroll, and multi-finger swipe
     * MotionEvent streams before standard mouse button handling so they never trigger bogus BTN_LEFT clicks.
     */
    private boolean handleTrackpadGesture(int popupId, MotionEvent ev) {
        if (Build.VERSION.SDK_INT < 34) return false;
        int cls = ev.getClassification();
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();

        if (cls == MotionEvent.CLASSIFICATION_PINCH) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    cancelTrackpadGesture(t);
                    beginCanvasMouseAction();
                    tpGestureMode = TP_GESTURE_PINCH;
                    tpGesturePopup = popupId;
                    tpPinchScale = 1.0f;
                    WaylandServer.pointerGesture(act.winId, popupId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                        t, 2, ev.getX(), ev.getY(), 0f, 0f, 1.0f, 0f);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_PINCH) {
                        cancelTrackpadGesture(t);
                        tpGestureMode = TP_GESTURE_PINCH;
                        tpGesturePopup = popupId;
                        tpPinchScale = 1.0f;
                        WaylandServer.pointerGesture(act.winId, popupId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                            t, 2, ev.getX(), ev.getY(), 0f, 0f, 1.0f, 0f);
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        float sf = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR, 0, h);
                        if (Float.isFinite(sf) && sf > 0f) {
                            tpPinchScale = clampPinchScale(tpPinchScale * sf);
                            WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                                (int) ev.getHistoricalEventTime(h), 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                        }
                    }
                    float sf = ev.getAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR);
                    if (Float.isFinite(sf) && sf > 0f) {
                        tpPinchScale = clampPinchScale(tpPinchScale * sf);
                        WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (tpGestureMode == TP_GESTURE_PINCH) {
                        boolean cancelled = action == MotionEvent.ACTION_CANCEL || isEventCanceled(ev);
                        WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH,
                            cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                        tpGestureMode = TP_GESTURE_NONE;
                        tpPinchScale = 1.0f;
                        if (lastButtonState == 0) finishCanvasMouseAction(cancelled);
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (cls == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    cancelTrackpadGesture(t);
                    beginCanvasMouseAction();
                    tpGestureMode = TP_GESTURE_TWO_FINGER_SWIPE;
                    tpGesturePopup = popupId;
                    tpScrollAxes = 0;
                    tpLastX = ev.getX();
                    tpLastY = ev.getY();
                    WaylandServer.pointer(act.winId, popupId, 0, t, tpLastX, tpLastY, 0);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_TWO_FINGER_SWIPE) {
                        cancelTrackpadGesture(t);
                        tpGestureMode = TP_GESTURE_TWO_FINGER_SWIPE;
                        tpGesturePopup = popupId;
                        tpScrollAxes = 0;
                        tpLastX = ev.getX();
                        tpLastY = ev.getY();
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        emitTrackpadScrollSample((int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
                    }
                    emitTrackpadScrollSample(t,
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE),
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE),
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET),
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET),
                        ev.getX(), ev.getY());
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (tpGestureMode == TP_GESTURE_TWO_FINGER_SWIPE) {
                        if (tpScrollAxes != 0) {
                            WaylandServer.pointer(act.winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                        }
                        tpGestureMode = TP_GESTURE_NONE;
                        tpScrollAxes = 0;
                        if (lastButtonState == 0) finishCanvasMouseAction(action == MotionEvent.ACTION_CANCEL || isEventCanceled(ev));
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (cls == CLASSIFICATION_MULTI_FINGER_SWIPE) {
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    cancelTrackpadGesture(t);
                    beginCanvasMouseAction();
                    int fingers = Math.round(ev.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT));
                    if (fingers < 3) fingers = 3;
                    tpGestureMode = TP_GESTURE_MULTI_FINGER_SWIPE;
                    tpGesturePopup = popupId;
                    tpSwipeFingers = fingers;
                    tpLastX = ev.getX();
                    tpLastY = ev.getY();
                    WaylandServer.pointerGesture(act.winId, popupId, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_BEGIN,
                        t, fingers, tpLastX, tpLastY, 0f, 0f, 0f, 0f);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_MULTI_FINGER_SWIPE) {
                        cancelTrackpadGesture(t);
                        int fingers = Math.round(ev.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT));
                        if (fingers < 3) fingers = 3;
                        tpGestureMode = TP_GESTURE_MULTI_FINGER_SWIPE;
                        tpGesturePopup = popupId;
                        tpSwipeFingers = fingers;
                        tpLastX = ev.getX();
                        tpLastY = ev.getY();
                        WaylandServer.pointerGesture(act.winId, popupId, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_BEGIN,
                            t, fingers, tpLastX, tpLastY, 0f, 0f, 0f, 0f);
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        emitTrackpadSwipeSample((int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
                    }
                    emitTrackpadSwipeSample(t,
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET),
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET),
                        ev.getX(), ev.getY());
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                        boolean cancelled = action == MotionEvent.ACTION_CANCEL || isEventCanceled(ev);
                        WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE,
                            cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                            t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
                        tpGestureMode = TP_GESTURE_NONE;
                        if (lastButtonState == 0) finishCanvasMouseAction(cancelled);
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (tpGestureMode != TP_GESTURE_NONE) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && !isEventCanceled(ev)) {
                    if (tpGestureMode == TP_GESTURE_PINCH) {
                        WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                    } else if (tpGestureMode == TP_GESTURE_TWO_FINGER_SWIPE && tpScrollAxes != 0) {
                        WaylandServer.pointer(act.winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                    } else if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                        WaylandServer.pointerGesture(act.winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_END,
                            t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
                    }
                    tpGestureMode = TP_GESTURE_NONE;
                    tpPinchScale = 1.0f;
                    tpScrollAxes = 0;
                    if (lastButtonState == 0) finishCanvasMouseAction(false);
                } else {
                    cancelTrackpadGesture(t);
                }
                return true;
            }
            cancelTrackpadGesture(t);
        }
        return false;
    }

    private void cancelEmuTouch(int t) {
        if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
        if (!emuActive) {
            emuCount = 0;
            emuMotionDirty = false;
            emuCanPinch = false;
            return;
        }
        if (act.winId > 0) {
            if (emuMode == EMU_DRAG) {
                WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
            } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                WaylandServer.pointer(act.winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
            } else if (emuMode == EMU_PINCH) {
                WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_CANCEL,
                    t, 2, -1f, -1f, 0f, 0f, emuPinchScale, 0f);
            }
        }
        emuActive = false;
        emuMode = EMU_NONE;
        emuCanDrag = false;
        emuCanPinch = false;
        emuPinchStartSpan = 0f;
        emuPinchScale = 1.0f;
        emuScrollAxes = 0;
        emuCount = 0;
        emuMotionDirty = false;
    }

    private float emuSpan() {
        if (emuCount < 2) return 0f;
        return (float) Math.hypot(emuXs[1] - emuXs[0], emuYs[1] - emuYs[0]);
    }

    private float emuAngleDeg() {
        if (emuCount < 2) return 0f;
        return (float) Math.toDegrees(Math.atan2(emuYs[1] - emuYs[0], emuXs[1] - emuXs[0]));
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

    private float emuCentroid(boolean isY) {
        if (emuCount <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < emuCount; i++) {
            sum += isY ? emuYs[i] : emuXs[i];
        }
        return sum / emuCount;
    }

    private void emuOnDown(int popupId, long timeMs, int pid, float x, float y) {
        int found = -1;
        for (int i = 0; i < emuCount; i++) {
            if (emuPids[i] == pid) { found = i; break; }
        }
        if (found >= 0) {
            emuXs[found] = x;
            emuYs[found] = y;
        } else if (emuCount < emuPids.length) {
            emuPids[emuCount] = pid;
            emuXs[emuCount] = x;
            emuYs[emuCount] = y;
            emuCount++;
        }
        int t = (int) timeMs;
        if (!emuActive) {
            float tdx = x - emuLastTapX, tdy = y - emuLastTapY;
            emuActive = true;
            emuPopup = popupId;
            emuMode = EMU_PENDING;
            emuScrollAxes = 0;
            emuMotionDirty = false;
            emuCanPinch = false;
            emuPinchStartSpan = 0f;
            emuPinchScale = 1.0f;
            emuDownX = emuLastX = x;
            emuDownY = emuLastY = y;
            emuCanDrag = popupId == emuLastTapPopup && emuLastTapTime > 0L
                && (timeMs - emuLastTapTime) <= doubleTapTimeoutMs
                && (tdx * tdx + tdy * tdy) <= doubleTapSlopSq;
            if (act.sv != null && !emuCanDrag) act.sv.postDelayed(emuLongPressTask, longPressTimeoutMs);
            return;
        }
        if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
        tapMoved = true;
        emuCanDrag = false;
        emuLastTapTime = 0L;
        if (emuMode == EMU_DRAG) {
            WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
        } else if (emuMode == EMU_PINCH) {
            WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                t, 2, -1f, -1f, 0f, 0f, emuPinchScale, 0f);
            emuCanPinch = false;
        }
        if (emuMode != EMU_DONE) {
            boolean entering = emuMode != EMU_SCROLL;
            emuMode = EMU_SCROLL;
            emuLastX = emuCentroid(false);
            emuLastY = emuCentroid(true);
            if (entering) WaylandServer.pointer(act.winId, emuPopup, 0, t, emuLastX, emuLastY, 0);
            if (emuCount == 2 && WaylandServer.hasPointerPinch(act.winId)) {
                emuCanPinch = true;
                emuPinchStartSpan = emuSpan();
                emuPinchLastAngle = emuAngleDeg();
                emuPinchScale = 1.0f;
            } else {
                emuCanPinch = false;
            }
        }
    }

    private void emuOnMotion(int pid, float x, float y) {
        for (int i = 0; i < emuCount; i++) {
            if (emuPids[i] == pid) {
                emuXs[i] = x;
                emuYs[i] = y;
                emuMotionDirty = true;
                return;
            }
        }
    }

    private void emuOnFrame(int t) {
        if (!emuActive || !emuMotionDirty || emuCount <= 0) return;
        emuMotionDirty = false;
        if (emuMode == EMU_PENDING) {
            float x = emuXs[0], y = emuYs[0];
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
            float x = emuXs[0], y = emuYs[0];
            WaylandServer.pointer(act.winId, emuPopup, 0, t, x, y, 0);
            emuLastX = x;
            emuLastY = y;
        } else if (emuMode == EMU_SCROLL) {
            float cx = emuCentroid(false), cy = emuCentroid(true);
            float dx = cx - emuLastX, dy = cy - emuLastY;
            if (emuCanPinch && emuCount == 2 && emuPinchStartSpan >= 1f) {
                float span = emuSpan();
                float pinchSlop = Math.max(12f, (float) Math.sqrt(touchSlopSq) * 1.5f);
                if (Math.abs(span - emuPinchStartSpan) > pinchSlop) {
                    if (emuScrollAxes != 0) {
                        WaylandServer.pointer(act.winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
                        emuScrollAxes = 0;
                    }
                    emuMode = EMU_PINCH;
                    emuCanPinch = false;
                    emuPinchScale = clampPinchScale(span / emuPinchStartSpan);
                    float angle = emuAngleDeg();
                    float drot = normalizeAngleDeg(angle - emuPinchLastAngle);
                    emuPinchLastAngle = angle;
                    emuLastX = cx;
                    emuLastY = cy;
                    WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                        t, 2, cx, cy, 0f, 0f, 1.0f, 0f);
                    WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                        t, 2, -1f, -1f, dx, dy, emuPinchScale, drot);
                    return;
                }
            }
            emuLastX = cx;
            emuLastY = cy;
            sendEmuScroll(t, dx, dy);
        } else if (emuMode == EMU_PINCH) {
            if (emuCount >= 2 && emuPinchStartSpan >= 1f) {
                float cx = emuCentroid(false), cy = emuCentroid(true);
                float dx = cx - emuLastX, dy = cy - emuLastY;
                emuLastX = cx;
                emuLastY = cy;
                emuPinchScale = clampPinchScale(emuSpan() / emuPinchStartSpan);
                float angle = emuAngleDeg();
                float drot = normalizeAngleDeg(angle - emuPinchLastAngle);
                emuPinchLastAngle = angle;
                WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                    t, 2, -1f, -1f, dx, dy, emuPinchScale, drot);
            }
        }
    }

    private void emuOnUp(int popupId, long timeMs, int pid) {
        for (int i = 0; i < emuCount; i++) {
            if (emuPids[i] == pid) {
                for (int j = i + 1; j < emuCount; j++) {
                    emuPids[j - 1] = emuPids[j];
                    emuXs[j - 1] = emuXs[j];
                    emuYs[j - 1] = emuYs[j];
                }
                emuCount--;
                break;
            }
        }
        int t = (int) timeMs;
        if (emuCount > 0) {
            if (emuMode == EMU_PINCH && emuCount < 2) {
                WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                    t, 2, -1f, -1f, 0f, 0f, emuPinchScale, 0f);
                emuMode = EMU_DONE;
                emuCanPinch = false;
            } else if (emuMode == EMU_SCROLL) {
                emuCanPinch = false;
                /* Re-anchor centroid to remaining fingers so lifting one does not jump the scroll offset. */
                emuLastX = emuCentroid(false);
                emuLastY = emuCentroid(true);
            }
            return;
        }
        if (act.sv != null) act.sv.removeCallbacks(emuLongPressTask);
        if (emuMode == EMU_PENDING) {
            WaylandServer.pointer(act.winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
            WaylandServer.pointer(act.winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
            WaylandServer.pointer(act.winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_LEFT);
            emuLastTapTime = timeMs;
            emuLastTapX = emuDownX;
            emuLastTapY = emuDownY;
            emuLastTapPopup = popupId;
        } else if (emuMode == EMU_DRAG) {
            WaylandServer.pointer(act.winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
        } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
            WaylandServer.pointer(act.winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
        } else if (emuMode == EMU_PINCH) {
            WaylandServer.pointerGesture(act.winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                t, 2, -1f, -1f, 0f, 0f, emuPinchScale, 0f);
        }
        emuActive = false;
        emuMode = EMU_NONE;
        emuCanDrag = false;
        emuCanPinch = false;
        emuPinchStartSpan = 0f;
        emuPinchScale = 1.0f;
        emuScrollAxes = 0;
        emuMotionDirty = false;
    }

    private void handleLogicTouchDown(int popupId, long timeMs, int pid, float x, float y) {
        if (trackpadMode || trackpadGestureActive) {
            if (!trackpadGestureActive) {
                trackpadGestureActive = true;
                if (softCursorSuppressedByOther) {
                    softCursorSuppressedByOther = false;
                    syncSoftCursor(true);
                }
                if (popupId > 0 && !touchPopupGestureActive) {
                    touchPopupGestureActive = true;
                    touchPopupGestureId = popupId;
                    act.popups.beginPopupGesture(popupId);
                }
                tapDownTime = timeMs;
                tapWasPopupOpen = act.popups.hasPopups();
                tapDownImeSeq = act.ime.getImeSeq();
                trackpad.setTwoFingerOnly(false);
                trackpad.setPinchMode(act.winId > 0 && WaylandServer.hasPointerPinch(act.winId)
                    ? TrackpadLogic.PINCH_MODE_NATIVE
                    : TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK);
            }
            trackpad.onFingerDown(pid, toScreenRawX(x), toScreenRawY(y), timeMs, railLogic.isMmbActive());
            return;
        }
        int t = (int) timeMs;
        if (mmb3Draining) return;
        if (mmbMode == MMB_TOUCH || mmbMode == MMB_3F) return;
        touchPosPut(pid, x, y);
        beginCanvasTouchAction();
        if (popupId == 0 && logic.activeGuestTouchCount() == 3 && Distro.isThreeFingerMmbEnabled(act)) {
            if (emuActive) cancelEmuTouch(t);
            if (nativeTouchActive) {
                if (act.winId > 0) WaylandServer.touch(act.winId, 0, 4, t, 0, 0f, 0f);
                nativeTouchActive = false;
            }
            tapMoved = true;
            mmb3MotionDirty = false;
            startMmbDrag(MMB_3F, -1, t, touchPosCentroid(false), touchPosCentroid(true));
            return;
        }
        if (popupId == 0 && !nativeTouchActive && !emuActive && railLogic.isMmbActive()) {
            tapMoved = true;
            startMmbDrag(MMB_TOUCH, pid, t, x, y);
            return;
        }
        if (!touchPopupGestureActive && popupId > 0) {
            touchPopupGestureActive = true;
            touchPopupGestureId = popupId;
            act.popups.beginPopupGesture(popupId);
        }
        if (!nativeTouchActive && !emuActive) {
            if (popupId == 0) {
                tapDownX = x; tapDownY = y;
                tapDownTime = timeMs;
                tapMoved = logic.activeGuestTouchCount() > 1;
                tapWasPopupOpen = act.popups.hasPopups();
                tapDownImeSeq = act.ime.getImeSeq();
            }
            if (WaylandServer.hasTouch(act.winId)) {
                nativeTouchActive = true;
            } else {
                emuOnDown(popupId, timeMs, pid, x, y);
                return;
            }
        } else {
            tapMoved = true;
            if (emuActive) {
                emuOnDown(popupId, timeMs, pid, x, y);
                return;
            }
        }
        if (act.winId > 0) WaylandServer.touch(act.winId, popupId, 0, t, pid, x, y);
    }

    private void handleLogicTouchMotion(int popupId, long timeMs, int pid, float x, float y) {
        if (trackpadGestureActive) {
            trackpad.onFingerMotion(pid, toScreenRawX(x), toScreenRawY(y), timeMs);
            return;
        }
        if (mmb3Draining) return;
        touchPosPut(pid, x, y);
        if (mmbMode == MMB_TOUCH) {
            if (pid == mmbTouchPid && act.winId > 0) {
                MotionEvent ev = activeMotionEvent;
                int ptrIdx = ev != null ? ev.findPointerIndex(pid) : -1;
                if (ev != null && ptrIdx >= 0) {
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        WaylandServer.pointer(act.winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(ptrIdx, h), ev.getHistoricalY(ptrIdx, h), 0);
                    }
                }
                WaylandServer.pointer(act.winId, 0, 0, (int) timeMs, x, y, 0);
                mmbLastX = x;
                mmbLastY = y;
            }
            return;
        }
        if (mmbMode == MMB_3F) {
            mmb3MotionDirty = true;
            return;
        }
        if (emuActive) {
            emuOnMotion(pid, x, y);
            return;
        }
        if (!nativeTouchActive || act.winId <= 0) return;
        if (popupId == 0 && !tapMoved && logic.activeGuestTouchCount() == 1) {
            float dx = x - tapDownX, dy = y - tapDownY;
            if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
        }
        WaylandServer.touch(act.winId, popupId, 1, (int) timeMs, pid, x, y);
    }

    private void handleLogicTouchUp(int popupId, long timeMs, int pid) {
        if (trackpadGestureActive) {
            trackpad.onFingerUp(pid, timeMs);
            if (logic.activeGuestTouchCount() == 0) {
                trackpadGestureActive = false;
                endTouchPopupGesture();
            }
            return;
        }
        touchPosRemove(pid);
        if (mmb3Draining) {
            if (logic.activeGuestTouchCount() == 0) {
                mmb3Draining = false;
                touchPosCount = 0;
            }
            return;
        }
        if (mmbMode == MMB_TOUCH) {
            if (pid == mmbTouchPid) {
                endMmbDrag((int) timeMs, false, false, false);
                if (logic.activeGuestTouchCount() > 0) mmb3Draining = true;
                else touchPosCount = 0;
            } else if (logic.activeGuestTouchCount() == 0) {
                touchPosCount = 0;
            }
            return;
        }
        if (mmbMode == MMB_3F) {
            if (logic.activeGuestTouchCount() < 3) {
                endMmbDrag((int) timeMs, false, false, false);
                if (logic.activeGuestTouchCount() > 0) mmb3Draining = true;
                else touchPosCount = 0;
            }
            return;
        }
        if (emuActive) {
            emuOnUp(popupId, timeMs, pid);
            if (logic.activeGuestTouchCount() == 0) {
                touchPosCount = 0;
                finishCanvasTouchAction(false);
                endTouchPopupGesture();
                if (activeMotionEvent != null) {
                    act.ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                        tapMoved, tapWasPopupOpen, tapDownImeSeq, activeMotionEvent);
                }
            }
            return;
        }
        if (nativeTouchActive && act.winId > 0) {
            WaylandServer.touch(act.winId, popupId, 2, (int) timeMs, pid, 0f, 0f);
        }
        if (logic.activeGuestTouchCount() == 0) {
            touchPosCount = 0;
            endTouchPopupGesture();
        }
    }

    private void handleLogicTouchFrame(int popupId, long timeMs) {
        if (trackpadGestureActive) {
            trackpad.onFrame(timeMs);
            return;
        }
        if (trackpadMode) return;
        int t = (int) timeMs;
        if (mmb3Draining) {
            if (logic.activeGuestTouchCount() == 0) {
                mmb3Draining = false;
                touchPosCount = 0;
            }
            return;
        }
        if (mmbMode == MMB_TOUCH) return;
        if (mmbMode == MMB_3F) {
            if (mmb3MotionDirty && touchPosCount >= 3 && act.winId > 0) {
                mmb3MotionDirty = false;
                MotionEvent ev = activeMotionEvent;
                if (ev != null) {
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        float sx = 0f, sy = 0f;
                        int cnt = 0;
                        for (int i = 0; i < touchPosCount; i++) {
                            int idx = ev.findPointerIndex(touchPosPids[i]);
                            if (idx >= 0) {
                                sx += ev.getHistoricalX(idx, h);
                                sy += ev.getHistoricalY(idx, h);
                                cnt++;
                            }
                        }
                        if (cnt >= 3) {
                            WaylandServer.pointer(act.winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                                sx / cnt, sy / cnt, 0);
                        }
                    }
                }
                float cx = touchPosCentroid(false), cy = touchPosCentroid(true);
                WaylandServer.pointer(act.winId, 0, 0, t, cx, cy, 0);
                mmbLastX = cx;
                mmbLastY = cy;
            }
            return;
        }
        if (emuActive) {
            emuOnFrame(t);
            return;
        }
        if (nativeTouchActive && act.winId > 0) {
            WaylandServer.touch(act.winId, popupId, 3, t, 0, 0f, 0f);
        }
        if (nativeTouchActive && logic.activeGuestTouchCount() == 0) {
            nativeTouchActive = false;
            finishCanvasTouchAction(false);
            if (activeMotionEvent != null) {
                act.ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                    tapMoved, tapWasPopupOpen, tapDownImeSeq, activeMotionEvent);
            }
        }
    }

    private void handleLogicTouchCancel(int popupId, long timeMs) {
        if (trackpadGestureActive || trackpad.isActive()) {
            trackpad.cancel(timeMs);
            trackpadGestureActive = false;
            endTouchPopupGesture();
            return;
        }
        int t = (int) timeMs;
        tapMoved = true;
        touchPosCount = 0;
        mmb3Draining = false;
        if (mmbMode == MMB_TOUCH || mmbMode == MMB_3F) {
            endMmbDrag(t, false, true, false);
            return;
        }
        if (emuActive) {
            cancelEmuTouch(t);
        } else if (nativeTouchActive) {
            if (act.winId > 0) WaylandServer.touch(act.winId, popupId, 4, t, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        finishCanvasTouchAction(true);
        endTouchPopupGesture();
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
        stylusHoverStreamActive = false;
        stylusPtrBtns = 0;
    }

    private void leaveOldStylusFallbackPointer(int oldPopup, int t, float oldX, float oldY) {
        if (!stylusPtrHovering) return;
        syncStylusFallbackButtons(oldPopup, t, 0, oldX, oldY);
        stylusPtrHovering = false;
        if (act.winId > 0) WaylandServer.pointer(act.winId, oldPopup, 4, t, 0f, 0f, 0);
    }

    private void handleLogicStylusDown(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
        stylusHoverStreamActive = false;
        onStylusSuppressSoftCursor(timeMs);
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        if (emuActive) cancelEmuTouch(t);
        if (mmbDragActive) endMmbDrag(t, mmbMode == MMB_STYLUS, true, false);
        if (stylusGestureActive) cancelStylus(t);
        beginCanvasStylusAction();
        if (popupId == 0 && railLogic.isMmbActive()) {
            tapMoved = true;
            if (stylusNativeHovering) {
                stylusNativeHovering = false;
                if (act.winId > 0) {
                    WaylandServer.tablet(act.winId, stylusPopup, TABLET_PROX_OUT, stylusToolKind, t,
                        0f, 0f, 0f, 0f, 0f, 0f, 0);
                }
            }
            if (stylusPtrHovering) {
                if (stylusPopup != 0) leaveOldStylusFallbackPointer(stylusPopup, t, stylusLastX, stylusLastY);
                else {
                    syncStylusFallbackButtons(0, t, 0, stylusLastX, stylusLastY);
                    stylusPtrHovering = false;
                }
            }
            stylusPopup = 0;
            stylusToolKind = toolKind;
            stylusLastX = x;
            stylusLastY = y;
            stylusMainX = x;
            stylusMainY = y;
            stylusHasPos = true;
            startMmbDrag(MMB_STYLUS, -1, t, x, y);
            return;
        }
        if (popupId > 0) act.popups.beginPopupGesture(popupId);
        if (popupId == 0) {
            tapDownX = x; tapDownY = y;
            tapDownTime = timeMs;
            tapMoved = false;
            tapWasPopupOpen = act.popups.hasPopups();
            tapDownImeSeq = act.ime.getImeSeq();
        }
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        int oldPopup = stylusPopup;
        float oldX = stylusLastX, oldY = stylusLastY;
        boolean useNative = WaylandServer.hasTablet(act.winId);
        if (useNative || oldPopup != popupId) {
            leaveOldStylusFallbackPointer(oldPopup, t, oldX, oldY);
        }
        stylusGestureActive = true;
        stylusGestureNative = useNative;
        stylusPopup = popupId;
        stylusToolKind = toolKind;
        stylusLastX = x;
        stylusLastY = y;
        if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(popupId, TABLET_DOWN, toolKind, t, x, y, pressure, 0f, tilt, orient, btnMask);
        } else {
            stylusPtrHovering = true;
            WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
            syncStylusFallbackButtons(popupId, t, 1 | (btnMask << 1), x, y);
        }
    }

    private void handleLogicStylusMove(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
        if (mmbMode == MMB_STYLUS) {
            if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
            int t = (int) timeMs;
            if (act.winId > 0) {
                MotionEvent ev = activeMotionEvent;
                boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
                int hist = validIdx ? ev.getHistorySize() : 0;
                for (int h = 0; h < hist; h++) {
                    WaylandServer.pointer(act.winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                        ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), 0);
                }
                WaylandServer.pointer(act.winId, 0, 0, t, x, y, 0);
            }
            mmbLastX = x;
            mmbLastY = y;
            stylusLastX = x;
            stylusLastY = y;
            stylusMainX = x;
            stylusMainY = y;
            stylusHasPos = true;
            return;
        }
        if (!stylusGestureActive) return;
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        if (popupId == 0 && !tapMoved) {
            float dx = x - tapDownX, dy = y - tapDownY;
            if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
        }
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        int hist = validIdx ? ev.getHistorySize() : 0;
        if (stylusGestureNative) {
            for (int h = 0; h < hist; h++) {
                sendNativeTabletSample(stylusPopup, TABLET_MOVE, toolKind,
                    (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h),
                    GraphicsTabletLogic.sanitizePressure(ev.getHistoricalPressure(stylusIdx, h)), 0f,
                    ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h),
                    ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h), btnMask);
            }
            float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(stylusPopup, TABLET_MOVE, toolKind, t, x, y, pressure, 0f, tilt, orient, btnMask);
        } else {
            for (int h = 0; h < hist; h++) {
                WaylandServer.pointer(act.winId, stylusPopup, 0, (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), 0);
            }
            WaylandServer.pointer(act.winId, stylusPopup, 0, t, x, y, 0);
            syncStylusFallbackButtons(stylusPopup, t, 1 | (btnMask << 1), x, y);
        }
        stylusLastX = x;
        stylusLastY = y;
        if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
    }

    private void handleLogicStylusUp(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
        if (mmbMode == MMB_STYLUS) {
            int t = (int) timeMs;
            if (act.winId > 0 && (x != mmbLastX || y != mmbLastY)) {
                WaylandServer.pointer(act.winId, 0, 0, t, x, y, 0);
            }
            mmbLastX = x;
            mmbLastY = y;
            stylusLastX = x;
            stylusLastY = y;
            stylusMainX = x;
            stylusMainY = y;
            stylusHasPos = true;
            endMmbDrag(t, true, false, false);
            return;
        }
        if (!stylusGestureActive) return;
        int t = (int) timeMs;
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        stylusLastX = x;
        stylusLastY = y;
        if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
        if (stylusGestureNative) {
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(stylusPopup, TABLET_UP, toolKind, t, x, y, 0f, 0f, tilt, orient, btnMask);
        } else {
            WaylandServer.pointer(act.winId, stylusPopup, 0, t, x, y, 0);
            syncStylusFallbackButtons(stylusPopup, t, btnMask << 1, x, y);
        }
        int liftedPopup = stylusPopup;
        stylusGestureActive = false;
        finishCanvasStylusAction(false);
        if (act.sv != null) act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        if (liftedPopup > 0) act.popups.endPopupGesture(liftedPopup);
        if (ev != null) {
            act.ime.maybeReshowImeAfterTap(liftedPopup, tapDownX, tapDownY, tapDownTime,
                tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
        }
    }

    private void handleLogicStylusCancel(int popupId, long timeMs) {
        stylusHoverStreamActive = false;
        tapMoved = true;
        if (mmbMode == MMB_STYLUS) {
            endMmbDrag((int) timeMs, true, true, false);
            return;
        }
        boolean wasActive = stylusGestureActive;
        int cancelPopup = stylusGestureActive ? stylusPopup : popupId;
        cancelStylus((int) timeMs);
        finishCanvasStylusAction(true);
        if (wasActive && cancelPopup > 0) act.popups.endPopupGesture(cancelPopup);
    }

    private void handleLogicStylusHover(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
        onStylusSuppressSoftCursor(timeMs);
        if (mmbMode == MMB_STYLUS || stylusGestureActive) return;
        stylusHoverStreamActive = true;
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        int oldPopup = stylusPopup;
        float oldX = stylusLastX, oldY = stylusLastY;
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean useNative = WaylandServer.hasTablet(act.winId);
        /* Send pointer leave to the OLD stylusPopup BEFORE overwriting stylusPopup = popupId. */
        if (useNative || oldPopup != popupId) {
            leaveOldStylusFallbackPointer(oldPopup, t, oldX, oldY);
        }
        stylusPopup = popupId;
        stylusToolKind = toolKind;
        stylusLastX = x;
        stylusLastY = y;
        if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            int hist = validIdx ? ev.getHistorySize() : 0;
            float distMax = resolveAxisDistanceMax(ev);
            for (int h = 0; h < hist; h++) {
                sendNativeTabletSample(popupId, TABLET_HOVER, toolKind,
                    (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), 0f,
                    GraphicsTabletLogic.normalizeHoverDistance(
                        ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx, h), distMax),
                    ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h),
                    ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h), btnMask);
            }
            float dist = GraphicsTabletLogic.normalizeHoverDistance(
                validIdx ? ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx) : 0f, distMax);
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(popupId, TABLET_HOVER, toolKind, t, x, y, 0f, dist, tilt, orient, btnMask);
        } else {
            stylusPtrHovering = true;
            WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
            syncStylusFallbackButtons(popupId, t, btnMask << 1, x, y);
        }
    }

    private void handleLogicStylusHoverExit() {
        stylusHoverStreamActive = false;
        if (mmbMode == MMB_STYLUS) return;
        /* Delay proximity_out briefly because Android emits HOVER_EXIT right before ACTION_DOWN. */
        if (!stylusGestureActive && act.sv != null) {
            act.sv.removeCallbacks(stylusProxOutTask);
            act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    private void handleLogicStylusButton(int popupId, long timeMs, int stylusIdx, int toolKind,
                                         boolean tipDown, float x, float y) {
        onStylusSuppressSoftCursor(timeMs);
        if (mmbMode == MMB_STYLUS) return;
        if (tipDown && !stylusGestureActive) return;
        if (act.winId <= 0) {
            if (!tipDown && !stylusHoverStreamActive) logic.clearStylusHover(timeMs);
            return;
        }
        if (act.sv != null) act.sv.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        int oldPopup = stylusPopup;
        float oldX = stylusLastX, oldY = stylusLastY;
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        stylusLastX = x;
        stylusLastY = y;
        if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
        if (WaylandServer.hasTablet(act.winId)) {
            int kind = tipDown ? TABLET_MOVE : TABLET_HOVER;
            if (!tipDown) {
                leaveOldStylusFallbackPointer(oldPopup, t, oldX, oldY);
                stylusPopup = popupId;
                stylusToolKind = toolKind;
                stylusNativeHovering = true;
            }
            float pressure = (tipDown && validIdx)
                ? GraphicsTabletLogic.sanitizePressure(ev.getPressure(stylusIdx)) : 0f;
            float dist = (!tipDown && validIdx)
                ? GraphicsTabletLogic.normalizeHoverDistance(
                    ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx), resolveAxisDistanceMax(ev))
                : 0f;
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(popupId, kind, toolKind, t, x, y, pressure, dist, tilt, orient, btnMask);
        } else {
            if (!tipDown) {
                if (oldPopup != popupId) leaveOldStylusFallbackPointer(oldPopup, t, oldX, oldY);
                stylusPopup = popupId;
            }
            stylusPtrHovering = true;
            WaylandServer.pointer(act.winId, popupId, 0, t, x, y, 0);
            syncStylusFallbackButtons(popupId, t, (tipDown ? 1 : 0) | (btnMask << 1), x, y);
        }
        if (!tipDown && !stylusHoverStreamActive && btnMask == 0) {
            if (act.sv != null) {
                act.sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
            } else {
                logic.clearStylusHover(timeMs);
            }
        }
    }

    boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        if (act.winId <= 0 || ev == null || ev.getPointerCount() <= 0) return false;
        int t = (int) ev.getEventTime();
        if (isPointerEvent(ev)) {
            onHardwarePointerActivity(ev.getEventTime());
            if (Build.VERSION.SDK_INT >= 34 && handleTrackpadGesture(popupId, ev)) return true;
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
            syncMouseButtons(popupId, t, bs, x, y, false,
                action == MotionEvent.ACTION_CANCEL || isEventCanceled(ev));
            if (popupId > 0 && bs == 0 && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                act.popups.endPopupGesture(popupId);
            }
            return true;
        }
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
                n, tmpPids, tmpTools, tmpXs, tmpYs, canceled, fromStylus, stylusEraserToggle, inputSink);
        } finally {
            activeMotionEvent = prev;
        }
        return true;
    }

    boolean handleGenericMotion(int popupId, MotionEvent ev) {
        if (GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        if (act.winId <= 0 || ev == null || ev.getPointerCount() <= 0) return false;
        boolean fromStylus = isFromStylusSource(ev);
        if (hasStylusPointer(ev) || (fromStylus && (logic.isStylusDown() || logic.isStylusHovering()))) {
            int n = extractPointers(ev);
            MotionEvent prev = activeMotionEvent;
            activeMotionEvent = ev;
            try {
                return logic.onStylusGenericMotion(popupId, ev.getActionMasked(), ev.getEventTime(),
                    n, tmpPids, tmpTools, tmpXs, tmpYs, fromStylus, stylusEraserToggle, inputSink);
            } finally {
                activeMotionEvent = prev;
            }
        }
        if (!isPointerEvent(ev)) return false;
        onHardwarePointerActivity(ev.getEventTime());
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                if (tpGestureMode != TP_GESTURE_NONE) cancelTrackpadGesture(t);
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
                if (tpGestureMode != TP_GESTURE_NONE) cancelTrackpadGesture(t);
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
}
