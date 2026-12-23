package today.honkai.oronix.input;

import android.content.Context;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;

/**
 * Shared TrackpadLogic.Sink adapter, settings synchronizer, palm-filtered direct touch router,
 * and per-channel CanvasAction reference counter for WaylandPointerController and
 * TouchpadControllerActivity.
 */
public final class TrackpadSessionAdapter {
    static final int CHANNEL_TOUCH = 0;
    static final int CHANNEL_STYLUS = 1;
    public static final int CHANNEL_MOUSE = 2;

    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int GESTURE_PHASE_BEGIN = 0;
    private static final int GESTURE_PHASE_UPDATE = 1;
    private static final int GESTURE_PHASE_END = 2;
    private static final int GESTURE_PHASE_CANCEL = 3;

    public interface Host {
        int getActiveWinId();
        default void onTrackpadActionStarted(boolean isMmb) {}
        default void onTrackpadActionEnded(boolean isMmb, boolean cancelled) {}
        default void onSingleLeftTapAtCursor(float cursorX, float cursorY, long timeMs) {}
    }

    private final Host host;
    private final ModifierRailLogic railLogic;
    private final boolean[] canvasChannelActive = new boolean[3];
    private final float[] tmpCursorXY = new float[2];
    private final TrackpadLogic trackpad;

    /* Palm-filtered direct finger pointer tracking (used when TrackpadLogic receives raw MotionEvents) */
    private final int[] activePadPids = new int[TrackpadLogic.MAX_POINTERS];
    private int activePadCount = 0;
    private final int[] suppressedPadPids = new int[TrackpadLogic.MAX_POINTERS * 2];
    private int suppressedPadCount = 0;

    private final TrackpadLogic.Sink sink = new TrackpadLogic.Sink() {
        @Override
        public void onActionStarted(boolean isMmb) {
            host.onTrackpadActionStarted(isMmb);
            beginCanvasAction(CHANNEL_TOUCH);
        }

        @Override
        public void onActionEnded(boolean isMmb, boolean cancelled) {
            finishCanvasAction(CHANNEL_TOUCH, cancelled);
            host.onTrackpadActionEnded(isMmb, cancelled);
        }

        @Override
        public void onMoveDelta(float dxLog, float dyLog, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerMoveDelta(winId, (int) timeMs, dxLog, dyLog);
        }

        @Override
        public void onButton(int button, boolean pressed, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerButtonAtCursor(winId, (int) timeMs, button, pressed);
        }

        @Override
        public void onSingleLeftTapCompleted(long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.getSoftCursorPos(winId, tmpCursorXY);
            if (tmpCursorXY[0] >= 0f && tmpCursorXY[1] >= 0f) {
                host.onSingleLeftTapAtCursor(tmpCursorXY[0], tmpCursorXY[1], timeMs);
            }
        }

        @Override
        public void onScroll(float vDeltaLog, float hDeltaLog, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerAxisAtCursor(winId, (int) timeMs, vDeltaLog, hDeltaLog, AXIS_FINGER);
        }

        @Override
        public void onScrollStop(int axesMask, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0 || axesMask == 0) return;
            WaylandServer.pointerAxisAtCursor(winId, (int) timeMs, 0f, 0f, AXIS_STOP | (axesMask << 2));
        }

        @Override
        public void onPinchBegin(long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(winId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }

        @Override
        public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(winId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                (int) timeMs, 2, dxLog, dyLog, scale, rotationDeg);
        }

        @Override
        public void onPinchEnd(boolean cancelled, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0) return;
            WaylandServer.pointerGestureAtCursor(winId, WaylandServer.PTR_GESTURE_PINCH,
                cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }

        @Override
        public void onPinchWheelSteps(int discreteSteps, long timeMs) {
            int winId = host.getActiveWinId();
            if (winId <= 0 || discreteSteps == 0) return;
            WaylandServer.pointerCtrlWheelAtCursor(winId, (int) timeMs, discreteSteps);
        }
    };

    public TrackpadSessionAdapter(Host host, ModifierRailLogic railLogic) {
        this.host = host;
        this.railLogic = railLogic;
        this.trackpad = new TrackpadLogic(sink);
    }

    TrackpadLogic getLogic() {
        return trackpad;
    }

    public void setTwoFingerOnly(boolean twoFingerOnly) {
        trackpad.setTwoFingerOnly(twoFingerOnly);
    }

    static int resolvePinchMode(int winId) {
        return (winId > 0 && WaylandServer.hasPointerPinch(winId))
            ? TrackpadLogic.PINCH_MODE_NATIVE
            : TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK;
    }

    static float toScreenRawX(MotionEvent ev, int idx) {
        float x = ev.getX(idx);
        if (ev.getPointerCount() > 0) {
            float off = ev.getRawX() - ev.getX(0);
            if (Float.isFinite(off)) return x + off;
        }
        return x;
    }

    static float toScreenRawY(MotionEvent ev, int idx) {
        float y = ev.getY(idx);
        if (ev.getPointerCount() > 0) {
            float off = ev.getRawY() - ev.getY(0);
            if (Float.isFinite(off)) return y + off;
        }
        return y;
    }

    static float offsetScreenRawX(MotionEvent ev, float x) {
        if (ev != null && ev.getPointerCount() > 0) {
            float off = ev.getRawX() - ev.getX(0);
            if (Float.isFinite(off)) return x + off;
        }
        return x;
    }

    static float offsetScreenRawY(MotionEvent ev, float y) {
        if (ev != null && ev.getPointerCount() > 0) {
            float off = ev.getRawY() - ev.getY(0);
            if (Float.isFinite(off)) return y + off;
        }
        return y;
    }

    public void syncSettings(Context ctx) {
        if (ctx == null) return;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        trackpad.setDisplayMetrics(dm.xdpi, dm.ydpi, dm.density);
        trackpad.setSensitivity(PrefsStore.getTrackpadSensitivity(ctx));
        trackpad.setNaturalScroll(PrefsStore.isTrackpadNaturalScroll(ctx));
        trackpad.setTapClickEnabled(PrefsStore.isTrackpadTapClick(ctx));
        trackpad.setThreeFingerMmbDrag(PrefsStore.isThreeFingerMmbEnabled(ctx));
    }

    void updateDisplayMetrics(Context ctx) {
        if (ctx == null) return;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        trackpad.setDisplayMetrics(dm.xdpi, dm.ydpi, dm.density);
    }

    public void beginCanvasAction(int channel) {
        if (channel < 0 || channel >= canvasChannelActive.length) return;
        if (!canvasChannelActive[channel]) {
            canvasChannelActive[channel] = true;
            if (railLogic != null) railLogic.onCanvasActionStarted();
        }
    }

    public void finishCanvasAction(int channel, boolean cancelled) {
        if (channel < 0 || channel >= canvasChannelActive.length) return;
        if (canvasChannelActive[channel]) {
            canvasChannelActive[channel] = false;
            if (railLogic != null) {
                if (cancelled) railLogic.onCanvasActionCancelled();
                else railLogic.onCanvasActionEnded();
            }
        }
    }

    void finishAllCanvasActions(boolean cancelled) {
        for (int ch = 0; ch < canvasChannelActive.length; ch++) {
            finishCanvasAction(ch, cancelled);
        }
    }

    public void cancelActiveGesture(long timeMs) {
        activePadCount = 0;
        suppressedPadCount = 0;
        if (trackpad.isActive()) {
            trackpad.cancel(timeMs);
        }
        finishCanvasAction(CHANNEL_TOUCH, true);
    }

    void reset(long timeMs) {
        activePadCount = 0;
        suppressedPadCount = 0;
        trackpad.reset(timeMs);
    }

    /**
     * Routes raw finger MotionEvents directly to TrackpadLogic with palm & FLAG_CANCELED filtering.
     */
    public boolean handleDirectTouchEvent(MotionEvent ev, int activeWinId, boolean mmbActive,
                                   Runnable onFirstFingerDown) {
        if (activeWinId <= 0) return true;
        int action = ev.getActionMasked();
        int actionIdx = ev.getActionIndex();
        long timeMs = ev.getEventTime();
        boolean canceled = Build.VERSION.SDK_INT >= 33
            && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                suppressedPadCount = 0;
                if (activePadCount > 0 || trackpad.isActive()) {
                    trackpad.cancel(timeMs);
                    activePadCount = 0;
                }
                int pid = ev.getPointerId(actionIdx);
                if (WaylandInputLogic.isPalmToolType(ev.getToolType(actionIdx)) || canceled) {
                    addSuppressedPadPid(pid);
                    return true;
                }
                if (onFirstFingerDown != null) onFirstFingerDown.run();
                trackpad.setTwoFingerOnly(false);
                trackpad.setPinchMode(resolvePinchMode(activeWinId));
                addActivePadPid(pid);
                trackpad.onFingerDown(pid, toScreenRawX(ev, actionIdx), toScreenRawY(ev, actionIdx),
                    timeMs, mmbActive);
                trackpad.onFrame(timeMs);
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                int pid = ev.getPointerId(actionIdx);
                removeSuppressedPadPid(pid);
                if (WaylandInputLogic.isPalmToolType(ev.getToolType(actionIdx)) || canceled) {
                    addSuppressedPadPid(pid);
                    return true;
                }
                if (activePadCount == 0) {
                    if (onFirstFingerDown != null) onFirstFingerDown.run();
                    trackpad.setTwoFingerOnly(false);
                    trackpad.setPinchMode(resolvePinchMode(activeWinId));
                }
                addActivePadPid(pid);
                trackpad.onFingerDown(pid, toScreenRawX(ev, actionIdx), toScreenRawY(ev, actionIdx),
                    timeMs, mmbActive);
                trackpad.onFrame(timeMs);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (activePadCount <= 0) return true;
                boolean moved = false;
                int n = ev.getPointerCount();
                for (int i = 0; i < n; i++) {
                    int pid = ev.getPointerId(i);
                    if (!isActivePadPid(pid)) continue;
                    if (WaylandInputLogic.isPalmToolType(ev.getToolType(i))) {
                        addSuppressedPadPid(pid);
                        if (activePadCount == 1) {
                            activePadCount = 0;
                            trackpad.cancel(timeMs);
                            return true;
                        }
                        removeActivePadPid(pid);
                        trackpad.onFingerUp(pid, timeMs);
                        continue;
                    }
                    trackpad.onFingerMotion(pid, toScreenRawX(ev, i), toScreenRawY(ev, i), timeMs);
                    moved = true;
                }
                if (moved) trackpad.onFrame(timeMs);
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                int pid = ev.getPointerId(actionIdx);
                if (isSuppressedPadPid(pid)) {
                    removeSuppressedPadPid(pid);
                    return true;
                }
                if (!isActivePadPid(pid)) return true;
                if (canceled && activePadCount == 1) {
                    activePadCount = 0;
                    trackpad.cancel(timeMs);
                    return true;
                }
                removeActivePadPid(pid);
                trackpad.onFingerUp(pid, timeMs);
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int pid = ev.getPointerId(actionIdx);
                suppressedPadCount = 0;
                if (!isActivePadPid(pid)) {
                    activePadCount = 0;
                    return true;
                }
                if (canceled) {
                    activePadCount = 0;
                    trackpad.cancel(timeMs);
                    return true;
                }
                removeActivePadPid(pid);
                trackpad.onFingerUp(pid, timeMs);
                activePadCount = 0;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                cancelActiveGesture(timeMs);
                return true;
            default:
                return false;
        }
    }

    private boolean isActivePadPid(int pid) {
        for (int i = 0; i < activePadCount; i++) {
            if (activePadPids[i] == pid) return true;
        }
        return false;
    }

    private void addActivePadPid(int pid) {
        if (isActivePadPid(pid) || activePadCount >= activePadPids.length) return;
        activePadPids[activePadCount++] = pid;
    }

    private void removeActivePadPid(int pid) {
        for (int i = 0; i < activePadCount; i++) {
            if (activePadPids[i] == pid) {
                activePadPids[i] = activePadPids[--activePadCount];
                return;
            }
        }
    }

    private boolean isSuppressedPadPid(int pid) {
        for (int i = 0; i < suppressedPadCount; i++) {
            if (suppressedPadPids[i] == pid) return true;
        }
        return false;
    }

    private void addSuppressedPadPid(int pid) {
        if (isSuppressedPadPid(pid) || suppressedPadCount >= suppressedPadPids.length) return;
        suppressedPadPids[suppressedPadCount++] = pid;
    }

    private void removeSuppressedPadPid(int pid) {
        for (int i = 0; i < suppressedPadCount; i++) {
            if (suppressedPadPids[i] == pid) {
                suppressedPadPids[i] = suppressedPadPids[--suppressedPadCount];
                return;
            }
        }
    }
}
