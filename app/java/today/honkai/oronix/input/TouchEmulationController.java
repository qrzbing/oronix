package today.honkai.oronix.input;

import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.View;
import today.honkai.oronix.WaylandServer;

/**
 * 6-state touch-to-pointer emulation engine for Wayland clients that do not bind wl_touch
 * (e.g., Zed/GPUI). Supports tap-click, long-press right-click, double-tap drag, natural scroll,
 * and 2-finger pinch gestures locked per gesture to avoid unmatched up/down events.
 */
final class TouchEmulationController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int GESTURE_PHASE_BEGIN = 0;
    private static final int GESTURE_PHASE_UPDATE = 1;
    private static final int GESTURE_PHASE_END = 2;
    private static final int GESTURE_PHASE_CANCEL = 3;

    private static final int EMU_NONE = 0;
    private static final int EMU_PENDING = 1;
    private static final int EMU_SCROLL = 2;
    private static final int EMU_DRAG = 3;
    private static final int EMU_DONE = 4;
    private static final int EMU_PINCH = 5;

    interface Host {
        int getWinId();
        boolean isHostAlive();
        boolean hasWindowFocus();
        View getScheduleView();
        float getDisplayDensity();
        void onTapInvalidated();
    }

    private final Host host;
    private final Runnable longPressTask = this::runLongPress;

    private int touchSlopSq = 400;
    private int doubleTapSlopSq = 6400;
    private long longPressTimeoutMs = 400L;
    private long doubleTapTimeoutMs = 300L;

    private boolean emuActive, emuCanDrag, emuMotionDirty, emuCanPinch;
    private int emuMode = EMU_NONE, emuPopup, emuScrollAxes, emuLastTapPopup = -1, emuCount = 0;
    private float emuDownX, emuDownY, emuLastX, emuLastY, emuLastTapX, emuLastTapY;
    private float emuPinchStartSpan, emuPinchLastAngle, emuPinchScale = 1.0f;
    private long emuLastTapTime;
    private final int[] emuPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] emuXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] emuYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];

    TouchEmulationController(Host host) {
        this.host = host;
    }

    static float clampPinchScale(float s) {
        if (!Float.isFinite(s) || s <= 0.01f) return 0.01f;
        if (s > 100.0f) return 100.0f;
        return s;
    }

    static float normalizeAngleDeg(float deg) {
        if (!Float.isFinite(deg)) return 0f;
        while (deg > 180f) deg -= 360f;
        while (deg < -180f) deg += 360f;
        return deg;
    }

    void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq,
                               long longPressTimeoutMs, long doubleTapTimeoutMs) {
        this.touchSlopSq = touchSlopSq;
        this.doubleTapSlopSq = doubleTapSlopSq;
        this.longPressTimeoutMs = longPressTimeoutMs;
        this.doubleTapTimeoutMs = doubleTapTimeoutMs;
    }

    boolean isActive() {
        return emuActive;
    }

    int getActivePopupId() {
        return emuPopup;
    }

    void cancel(int t) {
        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(longPressTask);
        if (!emuActive) {
            emuCount = 0;
            emuMotionDirty = false;
            emuCanPinch = false;
            return;
        }
        int winId = host.getWinId();
        if (winId > 0) {
            if (emuMode == EMU_DRAG) {
                WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
            } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                WaylandServer.pointer(winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
            } else if (emuMode == EMU_PINCH) {
                WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_CANCEL,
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

    void onDown(int popupId, long timeMs, int pid, float x, float y) {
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
        View sv = host.getScheduleView();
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
            if (sv != null && !emuCanDrag) sv.postDelayed(longPressTask, longPressTimeoutMs);
            return;
        }
        if (sv != null) sv.removeCallbacks(longPressTask);
        host.onTapInvalidated();
        emuCanDrag = false;
        emuLastTapTime = 0L;
        int winId = host.getWinId();
        if (emuMode == EMU_DRAG) {
            WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
        } else if (emuMode == EMU_PINCH) {
            WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                t, 2, -1f, -1f, 0f, 0f, emuPinchScale, 0f);
            emuCanPinch = false;
        }
        if (emuMode != EMU_DONE) {
            boolean entering = emuMode != EMU_SCROLL;
            emuMode = EMU_SCROLL;
            emuLastX = emuCentroid(false);
            emuLastY = emuCentroid(true);
            if (entering) WaylandServer.pointer(winId, emuPopup, 0, t, emuLastX, emuLastY, 0);
            if (emuCount == 2 && WaylandServer.hasPointerPinch(winId)) {
                emuCanPinch = true;
                emuPinchStartSpan = emuSpan();
                emuPinchLastAngle = emuAngleDeg();
                emuPinchScale = 1.0f;
            } else {
                emuCanPinch = false;
            }
        }
    }

    void onMotion(int pid, float x, float y) {
        for (int i = 0; i < emuCount; i++) {
            if (emuPids[i] == pid) {
                emuXs[i] = x;
                emuYs[i] = y;
                emuMotionDirty = true;
                return;
            }
        }
    }

    void onFrame(int t) {
        if (!emuActive || !emuMotionDirty || emuCount <= 0) return;
        emuMotionDirty = false;
        int winId = host.getWinId();
        if (emuMode == EMU_PENDING) {
            float x = emuXs[0], y = emuYs[0];
            float dx = x - emuDownX, dy = y - emuDownY;
            if (dx * dx + dy * dy <= touchSlopSq) return;
            View sv = host.getScheduleView();
            if (sv != null) sv.removeCallbacks(longPressTask);
            host.onTapInvalidated();
            emuLastTapTime = 0L;
            WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
            if (emuCanDrag) {
                emuMode = EMU_DRAG;
                emuCanDrag = false;
                WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
                WaylandServer.pointer(winId, emuPopup, 0, t, x, y, 0);
            } else {
                emuMode = EMU_SCROLL;
                sendEmuScroll(t, dx, dy);
            }
            emuLastX = x;
            emuLastY = y;
        } else if (emuMode == EMU_DRAG) {
            float x = emuXs[0], y = emuYs[0];
            WaylandServer.pointer(winId, emuPopup, 0, t, x, y, 0);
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
                        WaylandServer.pointer(winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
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
                    WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                        t, 2, cx, cy, 0f, 0f, 1.0f, 0f);
                    WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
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
                WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                    t, 2, -1f, -1f, dx, dy, emuPinchScale, drot);
            }
        }
    }

    void onUp(int popupId, long timeMs, int pid) {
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
        int winId = host.getWinId();
        if (emuCount > 0) {
            if (emuMode == EMU_PINCH && emuCount < 2) {
                WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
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
        View sv = host.getScheduleView();
        if (sv != null) sv.removeCallbacks(longPressTask);
        if (emuMode == EMU_PENDING) {
            WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
            WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
            WaylandServer.pointer(winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_LEFT);
            emuLastTapTime = timeMs;
            emuLastTapX = emuDownX;
            emuLastTapY = emuDownY;
            emuLastTapPopup = popupId;
        } else if (emuMode == EMU_DRAG) {
            WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
        } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
            WaylandServer.pointer(winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
        } else if (emuMode == EMU_PINCH) {
            WaylandServer.pointerGesture(winId, emuPopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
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

    private void runLongPress() {
        int winId = host.getWinId();
        if (!emuActive || emuMode != EMU_PENDING || winId <= 0 || !host.isHostAlive()) return;
        if (emuPopup == 0 && !host.hasWindowFocus()) return;
        emuMode = EMU_DONE;
        emuCanDrag = false;
        emuLastTapTime = 0L;
        host.onTapInvalidated();
        View sv = host.getScheduleView();
        if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
        WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_RIGHT);
        WaylandServer.pointer(winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_RIGHT);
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
        float d = host.getDisplayDensity();
        if (d <= 0f) d = 1f;
        /* Natural scrolling: moving finger up/left scrolls viewport down/right (+axis in Wayland). */
        float vs = -dyPx / d;
        float hs = -dxPx / d;
        int iv = (int) (vs * 256f), ih = (int) (hs * 256f);
        if (iv != 0) emuScrollAxes |= 1;
        if (ih != 0) emuScrollAxes |= 2;
        if (iv != 0 || ih != 0) WaylandServer.pointer(host.getWinId(), emuPopup, 3, t, vs, hs, AXIS_FINGER);
    }

    private float emuCentroid(boolean isY) {
        if (emuCount <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < emuCount; i++) {
            sum += isY ? emuYs[i] : emuXs[i];
        }
        return sum / emuCount;
    }
}
