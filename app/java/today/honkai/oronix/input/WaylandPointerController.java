package today.honkai.oronix.input;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;

/**
 * Coordinates phone-screen touch, mouse, pointer capture, trackpad mode, hardware trackpad
 * gestures, touch emulation, and stylus input for any Wayland host and its popups by composing
 * StylusSessionController, CapturedMouseController, TrackpadSessionAdapter,
 * TouchEmulationController, TrackpadGestureController, and OplusPencilReceiver.
 */
final class WaylandPointerController {
    interface Host {
        Context getContext();
        int getActiveWinId();
        boolean isHostAlive();
        boolean hasWindowFocus();
        View getSurfaceView();
        WaylandImeController getImeController();
        boolean hasModalPopup();
        boolean isExternalCursorMode();
    }

    private static final int BTN_MIDDLE = 0x112;
    private static final long MMB_CAPTURE_GRACE_MS = 120L;
    private static final int MMB_NONE = 0, MMB_TOUCH = 1, MMB_3F = 2;

    private final Host host;
    private final ModifierRailLogic railLogic;
    private final TrackpadSessionAdapter trackpadAdapter;
    private final CapturedMouseController mouse;
    private final TouchEmulationController emu;
    private final TrackpadGestureController tpGesture;
    private final StylusSessionController stylus;
    private final OplusPencilReceiver pencilReceiver;

    private boolean resumed = false, windowFocused = false, surfaceAttached = false;
    private boolean mmbDragActive = false, trackpadMode = false, trackpadGestureActive = false, trackpadMmbActive = false;
    private boolean softCursorSuppressedByOther = false, softCursorActive = false;
    private boolean mmb3Draining = false, mmb3MotionDirty = false;
    private int mmbMode = MMB_NONE, mmbTouchPid = -1;
    private float mmbLastX = 0f, mmbLastY = 0f;
    private long mmbEndedUptimeMs = 0L;
    private final int[] touchPosPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] touchPosXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private final float[] touchPosYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private int touchPosCount = 0;

    private int touchSlopSq = 400;
    private float tapDownX, tapDownY;
    private long tapDownTime;
    private boolean tapMoved, tapWasModalPopupOpen;
    private int tapDownImeSeq = 0;
    private boolean nativeTouchActive = false, touchPopupGestureActive = false;
    private int touchPopupGestureId = 0;
    private final Runnable mmbPostUpSyncTask = this::runMmbPostUpSync;

    WaylandPointerController(Host host, ModifierRailLogic railLogic) {
        this.host = host;
        this.railLogic = railLogic;

        this.trackpadAdapter = new TrackpadSessionAdapter(new TrackpadSessionAdapter.Host() {
            @Override public int getActiveWinId() { return host.getActiveWinId(); }
            @Override public void onTrackpadActionStarted(boolean isMmb) {
                if (isMmb) { trackpadMmbActive = true; onMmbCaptureBegin(); }
            }
            @Override public void onTrackpadActionEnded(boolean isMmb, boolean cancelled) {
                if (isMmb || trackpadMmbActive) {
                    trackpadMmbActive = false;
                    boolean fromLifecycle = cancelled
                        && (!resumed || !windowFocused || !surfaceAttached || !host.isHostAlive());
                    onMmbCaptureEnd(fromLifecycle);
                }
            }
            @Override public void onSingleLeftTapAtCursor(float cx, float cy, long timeMs) {
                MotionEvent ev = stylus.getActiveMotionEvent();
                WaylandImeController ime = host.getImeController();
                if (ev != null && ime != null) {
                    ime.maybeReshowImeAfterTap(0, cx, cy, tapDownTime,
                        false, tapWasModalPopupOpen, tapDownImeSeq, ev);
                }
            }
        }, railLogic);

        this.mouse = new CapturedMouseController(new CapturedMouseController.Host() {
            @Override public View getCaptureView() { return host.getSurfaceView(); }
            @Override public int getActiveWinId() { return host.getActiveWinId(); }
            @Override public boolean isResumed() { return resumed; }
            @Override public boolean hasWindowFocus() { return host.hasWindowFocus(); }
            @Override public boolean isHostAlive() { return host.isHostAlive(); }
            @Override public boolean isExternalCursorMode() { return host.isExternalCursorMode(); }
            @Override public void onHardwarePointerActivity(long t) { suppressSoftCursorAndTrackpad(t); }
            @Override public void onMouseActionStarted() {
                WaylandImeController ime = host.getImeController();
                if (ime != null) ime.onUserPointerPress();
                trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE);
            }
            @Override public void onMouseActionEnded(boolean c) { trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE, c); }
            @Override public void onCaptureUiStateChanged() { updateRailPointerCaptureState(); }
        });

        this.emu = new TouchEmulationController(new TouchEmulationController.Host() {
            @Override public int getWinId() { return host.getActiveWinId(); }
            @Override public boolean isHostAlive() { return host.isHostAlive(); }
            @Override public boolean hasWindowFocus() { return host.hasWindowFocus(); }
            @Override public View getScheduleView() { return host.getSurfaceView(); }
            @Override public float getDisplayDensity() { return host.getContext().getResources().getDisplayMetrics().density; }
            @Override public void onTapInvalidated() { tapMoved = true; }
        });

        this.tpGesture = new TrackpadGestureController(new TrackpadGestureController.Host() {
            @Override public int getWinId() { return host.getActiveWinId(); }
            @Override public float getDisplayDensity() { return host.getContext().getResources().getDisplayMetrics().density; }
            @Override public boolean hasActiveMouseButtons() { return mouse.hasActiveButtons(); }
            @Override public void onGestureActionStarted() { trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE); }
            @Override public void onGestureActionEnded(boolean c) { trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE, c); }
        });

        this.stylus = new StylusSessionController(new StylusSessionController.Host() {
            @Override public View getScheduleView() { return host.getSurfaceView(); }
            @Override public int getActiveWinId() { return host.getActiveWinId(); }
            @Override public boolean isAlive() { return host.isHostAlive(); }
            @Override public boolean isSessionEnabled() { return true; }
            @Override public boolean isMmbArmed(int popupId) { return popupId == 0 && railLogic.isMmbActive(); }
            @Override public boolean isGuestPointerLocked() { return mouse.isGuestPointerLocked(); }
            @Override public boolean canProcessHover() { return true; }
            @Override public boolean shouldSendPointerLeaveOnFallbackEnd() { return true; }
            @Override public boolean mapCoordinates(float x, float y, float[] outXY) { outXY[0] = x; outXY[1] = y; return true; }
            @Override public boolean resolveMidAirPulseCoords(float lx, float ly, float[] outXY) {
                View sv = host.getSurfaceView();
                if (sv == null || lx < 0f || lx >= sv.getWidth() || ly < 0f || ly >= sv.getHeight()) return false;
                outXY[0] = lx; outXY[1] = ly; return true;
            }
            @Override public void onTouchDown(int p, long t, int pid, float x, float y, MotionEvent ev) { handleLogicTouchDown(p, t, pid, x, y, ev); }
            @Override public void onTouchMotion(int p, long t, int pid, float x, float y, MotionEvent ev) { handleLogicTouchMotion(p, t, pid, x, y, ev); }
            @Override public void onTouchUp(int p, long t, int pid, MotionEvent ev) { handleLogicTouchUp(p, t, pid, ev); }
            @Override public void onTouchFrame(int p, long t, MotionEvent ev) { handleLogicTouchFrame(p, t, ev); }
            @Override public void onTouchCancel(int p, long t) { handleLogicTouchCancel(p, t); }
            @Override public void onBeforeStylusDown(long t) {
                suppressSoftCursorAndTrackpad(t);
                if (emu.isActive()) emu.cancel((int) t);
                if (mmbMode != MMB_NONE) endTouchMmbDrag((int) t, true, false);
            }
            @Override public void onBeforeStylusHover(long t) { suppressSoftCursorAndTrackpad(t); }
            @Override public void onStylusActionStarted() { trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_STYLUS); }
            @Override public void onStylusActionEnded(boolean c) { trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_STYLUS, c); }
            @Override public void onStylusMmbStarting(float x, float y) { onMmbCaptureBegin(); }
            @Override public void onStylusMmbEnded(int t, float x, float y, boolean c, boolean fromLifecycle) { onMmbCaptureEnd(fromLifecycle); }
            @Override public void onStylusTapInvalidated() { tapMoved = true; }
            @Override public void onStylusTapDown(int popupId, float x, float y, long timeMs) {
                if (popupId == 0) {
                    tapDownX = x; tapDownY = y; tapDownTime = timeMs;
                    tapMoved = false; tapWasModalPopupOpen = host.hasModalPopup();
                    WaylandImeController ime = host.getImeController();
                    if (ime != null) ime.onUserPointerPress();
                    tapDownImeSeq = ime != null ? ime.getImeSeq() : 0;
                }
            }
            @Override public void onStylusTapMoved(int popupId, float x, float y) {
                if (popupId == 0 && !tapMoved) {
                    float dx = x - tapDownX, dy = y - tapDownY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
            }
            @Override public void onStylusTapUp(int popupId, float x, float y, long timeMs, MotionEvent ev) {
                WaylandImeController ime = host.getImeController();
                if (ev != null && ime != null) ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                    tapMoved, tapWasModalPopupOpen, tapDownImeSeq, ev);
            }
        });

        this.pencilReceiver = new OplusPencilReceiver(new OplusPencilReceiver.Host() {
            @Override public Context getContext() { return host.getContext(); }
            @Override public boolean canHandlePencilClick() {
                return host.getActiveWinId() > 0 && host.isHostAlive() && host.hasWindowFocus();
            }
            @Override public void onEraserToggleRequested() { toggleStylusEraser(); }
        });
    }

    boolean isTrackpadMode() { return trackpadMode; }
    boolean isStylusNear(long nowMs) { return stylus.isStylusNear(nowMs); }
    boolean isPointerLockedOrCaptured() { return mouse.isPointerLockedOrCaptured(); }
    void toggleStylusEraser() { stylus.toggleEraser("Stylus"); }
    void escapePointerConstraint(long timeMs) { mouse.escapePhonePointerConstraint(timeMs); }
    boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) { return mouse.shouldSuppressMouseNavKey(keyCode, nowMs); }
    boolean shouldSuppressLetterboxTouch(MotionEvent ev) { return stylus.shouldSuppressLetterboxTouch(ev); }
    boolean handleCapturedPointer(MotionEvent ev) { return mouse.handleCapturedPointer(ev); }

    boolean isFingerTouchEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        return !StylusSessionController.hasStylusPointer(ev)
            && !CapturedMouseController.isPhysicalMouseEvent(ev)
            && !StylusSessionController.isFromStylusSource(ev);
    }

    void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq, long longPressTimeoutMs, long doubleTapTimeoutMs) {
        this.touchSlopSq = touchSlopSq;
        emu.initViewConfiguration(touchSlopSq, doubleTapSlopSq, longPressTimeoutMs, doubleTapTimeoutMs);
    }

    void syncTrackpadSettings() {
        Context ctx = host.getContext();
        trackpadAdapter.syncSettings(ctx);
        boolean nextMode = PrefsStore.isTrackpadMode(ctx);
        boolean modeChanged = nextMode != trackpadMode;
        if (modeChanged) {
            int now = (int) SystemClock.uptimeMillis();
            cancelAllActiveTouches(now);
            trackpadAdapter.reset(now);
            trackpadGestureActive = false;
            trackpadMode = nextMode;
            if (trackpadMode) softCursorSuppressedByOther = false;
        }
        syncSoftCursor(modeChanged);
    }

    boolean isPointerCaptureRailCollapsed() {
        if (mmbDragActive) return false;
        if (mmbEndedUptimeMs > 0L && (SystemClock.uptimeMillis() - mmbEndedUptimeMs) < MMB_CAPTURE_GRACE_MS) return false;
        return mouse.isPointerLockedOrCaptured();
    }

    /* ======================== LIFECYCLE & CAPTURE ======================== */

    void onResume() { resumed = true; windowFocused = host.hasWindowFocus(); pencilReceiver.register(); syncSoftCursor(true); }
    void onWindowFocusGained() { windowFocused = true; syncSoftCursor(true); }
    void onSurfaceChanged() { surfaceAttached = true; trackpadAdapter.updateDisplayMetrics(host.getContext()); syncSoftCursor(true); }

    void onPause() {
        resumed = false; windowFocused = false;
        pencilReceiver.unregister();
        clearMmbGraceTimer();
        int now = (int) SystemClock.uptimeMillis();
        if (host.getActiveWinId() > 0) mouse.releaseAllButtons(now, true);
        cancelActiveGestures(now);
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onWindowFocusLost() {
        windowFocused = false;
        clearMmbGraceTimer();
        int now = (int) SystemClock.uptimeMillis();
        if (host.getActiveWinId() > 0) mouse.releaseAllButtons(now, true);
        cancelActiveGestures(now);
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onDestroy() {
        resumed = false; windowFocused = false; surfaceAttached = false;
        pencilReceiver.unregister();
        clearMmbGraceTimer();
        mouse.clearCache();
        cancelActiveGestures((int) SystemClock.uptimeMillis());
        syncPointerCapture();
        syncSoftCursor(true);
    }

    void onSurfaceDestroyed() {
        surfaceAttached = false;
        clearMmbGraceTimer();
        mouse.releasePointerCaptureLocally();
        cancelActiveGestures((int) SystemClock.uptimeMillis());
        updateRailPointerCaptureState();
        syncSoftCursor(true);
    }

    void onPopupClosed(int popupId, int now) {
        stylus.onPopupClosed(popupId, now);
        if (emu.isActive() && emu.getActivePopupId() == popupId) {
            emu.cancel(now);
            trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, true);
        }
        if (touchPopupGestureActive && touchPopupGestureId == popupId) endTouchPopupGesture();
        if (stylus.isActiveOnPopup(popupId)) {
            stylus.cancelStylus(now);
            trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_STYLUS, true);
        }
        if (tpGesture.isActive() && tpGesture.getActivePopupId() == popupId) tpGesture.cancel(now);
        syncSoftCursor(false);
    }

    void onPointerLockChanged(boolean locked) {
        mouse.setGuestPointerLocked(locked);
        if (!host.isHostAlive()) return;
        if (host.getSurfaceView() == null) { updateRailPointerCaptureState(); return; }
        syncPointerCapture();
    }

    void syncPointerCapture() {
        boolean inGrace = mmbEndedUptimeMs > 0L
            && (SystemClock.uptimeMillis() - mmbEndedUptimeMs) < MMB_CAPTURE_GRACE_MS;
        mouse.syncPhonePointerCapture(!mmbDragActive && !inGrace);
    }

    void handlePointerCaptureChange(boolean hasCapture) {
        mouse.handlePhonePointerCaptureChange(hasCapture, !mmbDragActive);
    }

    void cancelAllActiveTouches(int now) {
        stylus.cancelAllActiveTouches(now);
        if (trackpadGestureActive || trackpadAdapter.getLogic().isActive()) {
            trackpadAdapter.getLogic().cancel(now);
            trackpadGestureActive = false;
        }
        if (mmbMode != MMB_NONE) endTouchMmbDrag(now, true, true);
        mmb3Draining = false; touchPosCount = 0;
        emu.cancel(now);
        if (nativeTouchActive) {
            int wid = host.getActiveWinId();
            if (wid > 0) WaylandServer.touch(wid, touchPopupGestureId, 4, now, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, true);
        endTouchPopupGesture();
    }

    void cancelActiveGestures(int now) {
        stylus.clearHoverStreamFlag();
        stylus.resetLogicLifecycle(now);
        trackpadAdapter.reset(now);
        trackpadGestureActive = false; trackpadMmbActive = false;
        if (mmbMode != MMB_NONE) endTouchMmbDrag(now, true, true);
        mmb3Draining = false; touchPosCount = 0;
        emu.cancel(now);
        if (nativeTouchActive) {
            int wid = host.getActiveWinId();
            if (wid > 0) WaylandServer.touch(wid, touchPopupGestureId, 4, now, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        endTouchPopupGesture();
        stylus.resetAll(now, true);
        if (mmbDragActive) { mmbDragActive = false; updateRailPointerCaptureState(); }
        tpGesture.cancel(now);
        trackpadAdapter.finishAllCanvasActions(true);
    }

    /* ======================== MOTION EVENT DISPATCH ======================== */

    boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        if (host.getActiveWinId() <= 0 || ev == null || ev.getPointerCount() <= 0) return false;
        if (CapturedMouseController.isPhysicalMouseEvent(ev)) {
            return mouse.handlePhoneMouseTouch(popupId, ev, tpGesture);
        }
        return stylus.dispatchTouchEvent(popupId, ev);
    }

    boolean handleGenericMotion(int popupId, MotionEvent ev) {
        if (GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        if (host.getActiveWinId() <= 0 || ev == null || ev.getPointerCount() <= 0) return false;
        if (stylus.isStylusGenericMotion(ev)) {
            return stylus.dispatchStylusGenericMotion(popupId, ev, false);
        }
        if (CapturedMouseController.isPhysicalMouseEvent(ev)) {
            return mouse.handlePhoneMouseGenericMotion(popupId, ev, tpGesture);
        }
        return handleFallbackPointerGenericMotion(popupId, ev);
    }

    /** Forwards hover/scroll from XR controller rays or remote pointers that omit SOURCE_MOUSE. */
    private boolean handleFallbackPointerGenericMotion(int popupId, MotionEvent ev) {
        int wid = host.getActiveWinId();
        int t = (int) ev.getEventTime();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE: {
                float x = ev.getX(), y = ev.getY();
                if (!Float.isFinite(x) || !Float.isFinite(y)) return false;
                suppressSoftCursorAndTrackpad(ev.getEventTime());
                WaylandServer.pointer(wid, popupId, 0, t, x, y, 0);
                return true;
            }
            case MotionEvent.ACTION_HOVER_EXIT:
                if (popupId == 0 && mouse.isPointerLockedOrCaptured()) return true;
                WaylandServer.pointer(wid, popupId, 4, t, 0f, 0f, 0);
                return true;
            case MotionEvent.ACTION_SCROLL:
                suppressSoftCursorAndTrackpad(ev.getEventTime());
                WaylandServer.pointer(wid, popupId, 3, t,
                    -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f,
                    ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f, 0);
                return true;
            default:
                return false;
        }
    }

    /* ======================== TOUCH & TRACKPAD ROUTING ======================== */

    private void handleLogicTouchDown(int popupId, long timeMs, int pid, float x, float y, MotionEvent ev) {
        int wid = host.getActiveWinId();
        if (trackpadMode || trackpadGestureActive) {
            if (!trackpadGestureActive) {
                trackpadGestureActive = true;
                if (softCursorSuppressedByOther) { softCursorSuppressedByOther = false; syncSoftCursor(true); }
                if (popupId > 0 && !touchPopupGestureActive) { touchPopupGestureActive = true; touchPopupGestureId = popupId; }
                tapDownTime = timeMs; tapWasModalPopupOpen = host.hasModalPopup();
                WaylandImeController ime = host.getImeController();
                tapDownImeSeq = ime != null ? ime.getImeSeq() : 0;
                TrackpadLogic tp = trackpadAdapter.getLogic();
                tp.setTwoFingerOnly(false);
                tp.setPinchMode(TrackpadSessionAdapter.resolvePinchMode(wid));
            }
            trackpadAdapter.getLogic().onFingerDown(pid,
                TrackpadSessionAdapter.offsetScreenRawX(ev, x),
                TrackpadSessionAdapter.offsetScreenRawY(ev, y), timeMs, railLogic.isMmbActive());
            return;
        }
        int t = (int) timeMs;
        if (mmb3Draining || mmbMode != MMB_NONE) return;
        touchPosPut(pid, x, y);
        trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH);
        if (popupId == 0 && stylus.activeGuestTouchCount() == 3 && PrefsStore.isThreeFingerMmbEnabled(host.getContext())) {
            if (emu.isActive()) emu.cancel(t);
            if (nativeTouchActive) {
                if (wid > 0) WaylandServer.touch(wid, 0, 4, t, 0, 0f, 0f);
                nativeTouchActive = false;
            }
            tapMoved = true; mmb3MotionDirty = false;
            startTouchMmbDrag(MMB_3F, -1, t, touchPosCentroid(false), touchPosCentroid(true));
            return;
        }
        if (popupId == 0 && !nativeTouchActive && !emu.isActive() && railLogic.isMmbActive()) {
            tapMoved = true;
            startTouchMmbDrag(MMB_TOUCH, pid, t, x, y);
            return;
        }
        if (!touchPopupGestureActive && popupId > 0) { touchPopupGestureActive = true; touchPopupGestureId = popupId; }
        if (!nativeTouchActive && !emu.isActive()) {
            if (popupId == 0) {
                tapDownX = x; tapDownY = y; tapDownTime = timeMs;
                tapMoved = stylus.activeGuestTouchCount() > 1;
                tapWasModalPopupOpen = host.hasModalPopup();
                WaylandImeController ime = host.getImeController();
                if (ime != null && !tapMoved) ime.onUserPointerPress();
                tapDownImeSeq = ime != null ? ime.getImeSeq() : 0;
            }
            if (WaylandServer.hasTouch(wid)) {
                nativeTouchActive = true;
            } else {
                emu.onDown(popupId, timeMs, pid, x, y);
                return;
            }
        } else {
            tapMoved = true;
            if (emu.isActive()) { emu.onDown(popupId, timeMs, pid, x, y); return; }
        }
        if (wid > 0) WaylandServer.touch(wid, popupId, 0, t, pid, x, y);
    }

    private void handleLogicTouchMotion(int popupId, long timeMs, int pid, float x, float y, MotionEvent ev) {
        if (trackpadGestureActive) {
            trackpadAdapter.getLogic().onFingerMotion(pid,
                TrackpadSessionAdapter.offsetScreenRawX(ev, x),
                TrackpadSessionAdapter.offsetScreenRawY(ev, y), timeMs);
            return;
        }
        if (mmb3Draining) return;
        touchPosPut(pid, x, y);
        int wid = host.getActiveWinId();
        if (mmbMode == MMB_TOUCH) {
            if (pid == mmbTouchPid && wid > 0) {
                int ptrIdx = ev != null ? ev.findPointerIndex(pid) : -1;
                if (ev != null && ptrIdx >= 0) {
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        WaylandServer.pointer(wid, 0, 0, (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(ptrIdx, h), ev.getHistoricalY(ptrIdx, h), 0);
                    }
                }
                WaylandServer.pointer(wid, 0, 0, (int) timeMs, x, y, 0);
                mmbLastX = x; mmbLastY = y;
            }
            return;
        }
        if (mmbMode == MMB_3F) { mmb3MotionDirty = true; return; }
        if (emu.isActive()) { emu.onMotion(pid, x, y); return; }
        if (!nativeTouchActive || wid <= 0) return;
        if (popupId == 0 && !tapMoved && stylus.activeGuestTouchCount() == 1) {
            float dx = x - tapDownX, dy = y - tapDownY;
            if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
        }
        WaylandServer.touch(wid, popupId, 1, (int) timeMs, pid, x, y);
    }

    private void handleLogicTouchUp(int popupId, long timeMs, int pid, MotionEvent ev) {
        if (trackpadGestureActive) {
            trackpadAdapter.getLogic().onFingerUp(pid, timeMs);
            if (stylus.activeGuestTouchCount() == 0) { trackpadGestureActive = false; endTouchPopupGesture(); }
            return;
        }
        touchPosRemove(pid);
        int rem = stylus.activeGuestTouchCount();
        if (mmb3Draining) { if (rem == 0) { mmb3Draining = false; touchPosCount = 0; } return; }
        if (mmbMode == MMB_TOUCH) {
            if (pid == mmbTouchPid) {
                endTouchMmbDrag((int) timeMs, false, false);
                if (rem > 0) mmb3Draining = true; else touchPosCount = 0;
            } else if (rem == 0) { touchPosCount = 0; }
            return;
        }
        if (mmbMode == MMB_3F) {
            if (rem < 3) {
                endTouchMmbDrag((int) timeMs, false, false);
                if (rem > 0) mmb3Draining = true; else touchPosCount = 0;
            }
            return;
        }
        if (emu.isActive()) {
            emu.onUp(popupId, timeMs, pid);
            if (rem == 0) {
                touchPosCount = 0;
                trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, false);
                endTouchPopupGesture();
                WaylandImeController ime = host.getImeController();
                if (ev != null && ime != null) ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                    tapMoved, tapWasModalPopupOpen, tapDownImeSeq, ev);
            }
            return;
        }
        int wid = host.getActiveWinId();
        if (nativeTouchActive && wid > 0) WaylandServer.touch(wid, popupId, 2, (int) timeMs, pid, 0f, 0f);
        if (rem == 0) { touchPosCount = 0; endTouchPopupGesture(); }
    }

    private void handleLogicTouchFrame(int popupId, long timeMs, MotionEvent ev) {
        if (trackpadGestureActive) { trackpadAdapter.getLogic().onFrame(timeMs); return; }
        if (trackpadMode) return;
        int t = (int) timeMs;
        if (mmb3Draining) {
            if (stylus.activeGuestTouchCount() == 0) { mmb3Draining = false; touchPosCount = 0; }
            return;
        }
        if (mmbMode == MMB_TOUCH) return;
        int wid = host.getActiveWinId();
        if (mmbMode == MMB_3F) {
            if (mmb3MotionDirty && touchPosCount >= 3 && wid > 0) {
                mmb3MotionDirty = false;
                if (ev != null) {
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        float sx = 0f, sy = 0f; int cnt = 0;
                        for (int i = 0; i < touchPosCount; i++) {
                            int idx = ev.findPointerIndex(touchPosPids[i]);
                            if (idx >= 0) { sx += ev.getHistoricalX(idx, h); sy += ev.getHistoricalY(idx, h); cnt++; }
                        }
                        if (cnt >= 3) WaylandServer.pointer(wid, 0, 0, (int) ev.getHistoricalEventTime(h), sx / cnt, sy / cnt, 0);
                    }
                }
                float cx = touchPosCentroid(false), cy = touchPosCentroid(true);
                WaylandServer.pointer(wid, 0, 0, t, cx, cy, 0);
                mmbLastX = cx; mmbLastY = cy;
            }
            return;
        }
        if (emu.isActive()) { emu.onFrame(t); return; }
        if (nativeTouchActive && wid > 0) WaylandServer.touch(wid, popupId, 3, t, 0, 0f, 0f);
        if (nativeTouchActive && stylus.activeGuestTouchCount() == 0) {
            nativeTouchActive = false;
            trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, false);
            WaylandImeController ime = host.getImeController();
            if (ev != null && ime != null) ime.maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
                tapMoved, tapWasModalPopupOpen, tapDownImeSeq, ev);
        }
    }

    private void handleLogicTouchCancel(int popupId, long timeMs) {
        if (trackpadGestureActive || trackpadAdapter.getLogic().isActive()) {
            trackpadAdapter.getLogic().cancel(timeMs);
            trackpadGestureActive = false;
            endTouchPopupGesture();
            return;
        }
        int t = (int) timeMs;
        tapMoved = true; touchPosCount = 0; mmb3Draining = false;
        if (mmbMode != MMB_NONE) {
            boolean fromLifecycle = !resumed || !windowFocused || !surfaceAttached || !host.isHostAlive();
            endTouchMmbDrag(t, true, fromLifecycle);
            return;
        }
        if (emu.isActive()) emu.cancel(t);
        else if (nativeTouchActive) {
            int wid = host.getActiveWinId();
            if (wid > 0) WaylandServer.touch(wid, popupId, 4, t, 0, 0f, 0f);
            nativeTouchActive = false;
        }
        trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, true);
        endTouchPopupGesture();
    }

    /* ======================== HELPERS ======================== */

    private void onMmbCaptureBegin() {
        mmbDragActive = true;
        clearMmbGraceTimer();
        if (mouse.isPointerCaptureActive()) mouse.releasePointerCaptureLocally();
        updateRailPointerCaptureState();
    }

    private void onMmbCaptureEnd(boolean fromLifecycle) {
        mmbDragActive = false;
        if (fromLifecycle) {
            clearMmbGraceTimer();
            updateRailPointerCaptureState();
        } else {
            mmbEndedUptimeMs = SystemClock.uptimeMillis();
            View sv = host.getSurfaceView();
            if (sv != null) {
                sv.removeCallbacks(mmbPostUpSyncTask);
                sv.postDelayed(mmbPostUpSyncTask, MMB_CAPTURE_GRACE_MS);
            }
            syncPointerCapture();
        }
    }

    private void startTouchMmbDrag(int mode, int touchPid, int t, float x, float y) {
        mmbMode = mode; mmbTouchPid = touchPid; mmbLastX = x; mmbLastY = y;
        onMmbCaptureBegin();
        int wid = host.getActiveWinId();
        if (wid > 0) {
            if (!mouse.isGuestPointerLocked()) WaylandServer.pointer(wid, 0, 0, t, x, y, 0);
            WaylandServer.pointer(wid, 0, 1, t, x, y, BTN_MIDDLE);
        }
    }

    private void endTouchMmbDrag(int t, boolean cancelled, boolean fromLifecycle) {
        if (mmbMode == MMB_NONE) return;
        int wid = host.getActiveWinId();
        if (wid > 0) WaylandServer.pointer(wid, 0, 2, t, mmbLastX, mmbLastY, BTN_MIDDLE);
        mmbMode = MMB_NONE; mmbTouchPid = -1; mmb3MotionDirty = false;
        trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_TOUCH, cancelled);
        onMmbCaptureEnd(fromLifecycle);
    }

    private void clearMmbGraceTimer() {
        mmbEndedUptimeMs = 0L;
        View sv = host.getSurfaceView();
        if (sv != null) sv.removeCallbacks(mmbPostUpSyncTask);
    }

    private void runMmbPostUpSync() {
        mmbEndedUptimeMs = 0L;
        if (host.isHostAlive()) syncPointerCapture();
    }

    private void updateRailPointerCaptureState() { railLogic.setPointerCaptured(isPointerCaptureRailCollapsed()); }

    private void syncSoftCursor(boolean force) {
        View sv = host.getSurfaceView();
        Surface s = (sv instanceof SurfaceView) ? ((SurfaceView) sv).getHolder().getSurface() : null;
        boolean validSurf = s != null && s.isValid() && sv.getWidth() > 0 && sv.getHeight() > 0;
        int wid = host.getActiveWinId();
        boolean want = trackpadMode && !softCursorSuppressedByOther && wid > 0
            && resumed && windowFocused && surfaceAttached
            && host.isHostAlive() && validSurf;
        if (wid > 0 && (force || want != softCursorActive)) {
            softCursorActive = want;
            WaylandServer.setSoftCursor(wid, want);
        } else if (wid <= 0) {
            softCursorActive = false;
        }
    }

    private void suppressSoftCursorAndTrackpad(long timeMs) {
        if (trackpadGestureActive || trackpadAdapter.getLogic().isActive()) {
            trackpadAdapter.getLogic().cancel(timeMs);
            trackpadGestureActive = false;
            endTouchPopupGesture();
        }
        if (!softCursorSuppressedByOther) { softCursorSuppressedByOther = true; syncSoftCursor(false); }
    }

    private void endTouchPopupGesture() { touchPopupGestureActive = false; touchPopupGestureId = 0; }

    private void touchPosPut(int pid, float x, float y) {
        for (int i = 0; i < touchPosCount; i++) {
            if (touchPosPids[i] == pid) { touchPosXs[i] = x; touchPosYs[i] = y; return; }
        }
        if (touchPosCount < touchPosPids.length) {
            touchPosPids[touchPosCount] = pid; touchPosXs[touchPosCount] = x; touchPosYs[touchPosCount] = y;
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
        for (int i = 0; i < touchPosCount; i++) sum += isY ? touchPosYs[i] : touchPosXs[i];
        return sum / touchPosCount;
    }
}
