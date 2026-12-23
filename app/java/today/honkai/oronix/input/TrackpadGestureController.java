package today.honkai.oronix.input;

import android.os.Build;
import android.view.MotionEvent;
import today.honkai.oronix.WaylandServer;

/**
 * Android 14+ (API 34+) hardware trackpad multi-finger gesture controller.
 * Intercepts pinch, two-finger swipe/scroll, and 3+-finger swipe MotionEvent classifications
 * before standard mouse button handling so they never synthesize bogus BTN_LEFT clicks.
 */
final class TrackpadGestureController {
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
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

    interface Host {
        int getWinId();
        float getDisplayDensity();
        boolean hasActiveMouseButtons();
        void onGestureActionStarted();
        void onGestureActionEnded(boolean cancelled);
    }

    private final Host host;
    private int tpGestureMode = TP_GESTURE_NONE;
    private int tpGesturePopup = 0;
    private float tpPinchScale = 1.0f;
    private int tpScrollAxes = 0;
    private int tpSwipeFingers = 3;
    private float tpLastX, tpLastY;

    TrackpadGestureController(Host host) {
        this.host = host;
    }

    boolean isActive() {
        return tpGestureMode != TP_GESTURE_NONE;
    }

    int getActivePopupId() {
        return tpGesturePopup;
    }

    void cancel(int t) {
        if (tpGestureMode == TP_GESTURE_NONE) return;
        int winId = host.getWinId();
        if (winId > 0) {
            if (tpGestureMode == TP_GESTURE_PINCH) {
                WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_CANCEL,
                    t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
            } else if (tpGestureMode == TP_GESTURE_TWO_FINGER_SWIPE) {
                if (tpScrollAxes != 0) {
                    WaylandServer.pointer(winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                }
            } else if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_CANCEL,
                    t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
            }
        }
        tpGestureMode = TP_GESTURE_NONE;
        tpPinchScale = 1.0f;
        tpScrollAxes = 0;
        if (!host.hasActiveMouseButtons()) host.onGestureActionEnded(true);
    }

    boolean handleMotionEvent(int popupId, MotionEvent ev) {
        if (Build.VERSION.SDK_INT < 34) return false;
        int winId = host.getWinId();
        int cls = ev.getClassification();
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();

        if (cls == MotionEvent.CLASSIFICATION_PINCH) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    cancel(t);
                    host.onGestureActionStarted();
                    tpGestureMode = TP_GESTURE_PINCH;
                    tpGesturePopup = popupId;
                    tpPinchScale = 1.0f;
                    WaylandServer.pointerGesture(winId, popupId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                        t, 2, ev.getX(), ev.getY(), 0f, 0f, 1.0f, 0f);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_PINCH) {
                        cancel(t);
                        tpGestureMode = TP_GESTURE_PINCH;
                        tpGesturePopup = popupId;
                        tpPinchScale = 1.0f;
                        WaylandServer.pointerGesture(winId, popupId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                            t, 2, ev.getX(), ev.getY(), 0f, 0f, 1.0f, 0f);
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        float sf = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR, 0, h);
                        if (Float.isFinite(sf) && sf > 0f) {
                            tpPinchScale = TouchEmulationController.clampPinchScale(tpPinchScale * sf);
                            WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                                (int) ev.getHistoricalEventTime(h), 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                        }
                    }
                    float sf = ev.getAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR);
                    if (Float.isFinite(sf) && sf > 0f) {
                        tpPinchScale = TouchEmulationController.clampPinchScale(tpPinchScale * sf);
                        WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (tpGestureMode == TP_GESTURE_PINCH) {
                        boolean cancelled = action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev);
                        WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH,
                            cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                        tpGestureMode = TP_GESTURE_NONE;
                        tpPinchScale = 1.0f;
                        if (!host.hasActiveMouseButtons()) host.onGestureActionEnded(cancelled);
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (cls == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    cancel(t);
                    host.onGestureActionStarted();
                    tpGestureMode = TP_GESTURE_TWO_FINGER_SWIPE;
                    tpGesturePopup = popupId;
                    tpScrollAxes = 0;
                    tpLastX = ev.getX();
                    tpLastY = ev.getY();
                    WaylandServer.pointer(winId, popupId, 0, t, tpLastX, tpLastY, 0);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_TWO_FINGER_SWIPE) {
                        cancel(t);
                        tpGestureMode = TP_GESTURE_TWO_FINGER_SWIPE;
                        tpGesturePopup = popupId;
                        tpScrollAxes = 0;
                        tpLastX = ev.getX();
                        tpLastY = ev.getY();
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        emitScrollSample((int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
                    }
                    emitScrollSample(t,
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
                            WaylandServer.pointer(winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                        }
                        tpGestureMode = TP_GESTURE_NONE;
                        tpScrollAxes = 0;
                        if (!host.hasActiveMouseButtons()) {
                            host.onGestureActionEnded(action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev));
                        }
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (cls == CLASSIFICATION_MULTI_FINGER_SWIPE) {
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    cancel(t);
                    host.onGestureActionStarted();
                    int fingers = Math.round(ev.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT));
                    if (fingers < 3) fingers = 3;
                    tpGestureMode = TP_GESTURE_MULTI_FINGER_SWIPE;
                    tpGesturePopup = popupId;
                    tpSwipeFingers = fingers;
                    tpLastX = ev.getX();
                    tpLastY = ev.getY();
                    WaylandServer.pointerGesture(winId, popupId, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_BEGIN,
                        t, fingers, tpLastX, tpLastY, 0f, 0f, 0f, 0f);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (tpGestureMode != TP_GESTURE_MULTI_FINGER_SWIPE) {
                        cancel(t);
                        int fingers = Math.round(ev.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT));
                        if (fingers < 3) fingers = 3;
                        tpGestureMode = TP_GESTURE_MULTI_FINGER_SWIPE;
                        tpGesturePopup = popupId;
                        tpSwipeFingers = fingers;
                        tpLastX = ev.getX();
                        tpLastY = ev.getY();
                        WaylandServer.pointerGesture(winId, popupId, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_BEGIN,
                            t, fingers, tpLastX, tpLastY, 0f, 0f, 0f, 0f);
                    }
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        emitSwipeSample((int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
                    }
                    emitSwipeSample(t,
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET),
                        ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET),
                        ev.getX(), ev.getY());
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                        boolean cancelled = action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev);
                        WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE,
                            cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                            t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
                        tpGestureMode = TP_GESTURE_NONE;
                        if (!host.hasActiveMouseButtons()) host.onGestureActionEnded(cancelled);
                    }
                    return true;
                default:
                    return true;
            }
        }

        if (tpGestureMode != TP_GESTURE_NONE) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && !isCanceledEvent(ev)) {
                    if (tpGestureMode == TP_GESTURE_PINCH) {
                        WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_END,
                            t, 2, -1f, -1f, 0f, 0f, tpPinchScale, 0f);
                    } else if (tpGestureMode == TP_GESTURE_TWO_FINGER_SWIPE && tpScrollAxes != 0) {
                        WaylandServer.pointer(winId, tpGesturePopup, 3, t, 0f, 0f, AXIS_STOP | (tpScrollAxes << 2));
                    } else if (tpGestureMode == TP_GESTURE_MULTI_FINGER_SWIPE) {
                        WaylandServer.pointerGesture(winId, tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_END,
                            t, tpSwipeFingers, -1f, -1f, 0f, 0f, 0f, 0f);
                    }
                    tpGestureMode = TP_GESTURE_NONE;
                    tpPinchScale = 1.0f;
                    tpScrollAxes = 0;
                    if (!host.hasActiveMouseButtons()) host.onGestureActionEnded(false);
                } else {
                    cancel(t);
                }
                return true;
            }
            cancel(t);
        }
        return false;
    }

    private void emitScrollSample(int t, float sx, float sy, float ox, float oy, float curX, float curY) {
        float d = host.getDisplayDensity();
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
            WaylandServer.pointer(host.getWinId(), tpGesturePopup, 3, t, vs, hs, AXIS_FINGER);
        }
    }

    private void emitSwipeSample(int t, float ox, float oy, float curX, float curY) {
        float dxPx, dyPx;
        if ((Float.isFinite(ox) && ox != 0f) || (Float.isFinite(oy) && oy != 0f)) {
            float d = host.getDisplayDensity();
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
            WaylandServer.pointerGesture(host.getWinId(), tpGesturePopup, WaylandServer.PTR_GESTURE_SWIPE, GESTURE_PHASE_UPDATE,
                t, tpSwipeFingers, -1f, -1f, dxPx, dyPx, 0f, 0f);
        }
    }

    private static boolean isCanceledEvent(MotionEvent ev) {
        return Build.VERSION.SDK_INT >= 33 && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }
}
