package today.honkai.oronix.input;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;

/**
 * External-display Graphics Tablet Mode ("数位板模式") controller.
 * Owns stylus capability detection, smart hybrid / pen-only lock semantics,
 * GraphicsTabletLogic aspect-preserving active-area mapping, and zero-allocation
 * OLED-safe border/coordinate-ring overlay, delegating stylus protocol & palm-rejection
 * dispatch to StylusSessionController and OPPO Pencil broadcasts to OplusPencilReceiver.
 */
public final class ExternalStylusController {
    public interface Host {
        Activity getActivity();
        View getPadView();
        int getActiveWinId();
        int getExtDispWidth();
        int getExtDispHeight();
        String getDockPos();
        int getDockClearancePx();
        boolean isDockLayoutVisible();
        boolean isMmbArmed();
        boolean isGuestPointerLocked();
        boolean hasModalPopup();
        int getImeSeq();
        boolean hasWindowFocus();
        boolean isActivityAlive();
        void onTrackpadFingerSessionStart(long timeMs);
        void onStylusTapCompleted(float extX, float extY, long downTimeMs, boolean moved,
                                  boolean wasPopupOpen, int downImeSeq, long upTimeMs);
        void onTabletUiStateChanged();
    }

    private final Host host;
    private final TrackpadSessionAdapter trackpadAdapter;
    private final GraphicsTabletLogic.ActiveRect activeRect = new GraphicsTabletLogic.ActiveRect();
    private final StylusSessionController session;
    private final OplusPencilReceiver pencilReceiver;
    private final int[] tmpInsets = new int[4];

    private boolean hwStylusDetected = false, stylusEverSeen = false;
    private String configuredMode = GraphicsTabletLogic.DEFAULT_MODE;
    private boolean penOnlyLocked = false, sessionUnlockedFromPenOnly = false;
    private String effectiveMode = GraphicsTabletLogic.MODE_OFF;
    private boolean forceProportions = GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS;
    private float areaScale = GraphicsTabletLogic.DEFAULT_AREA_SCALE;
    private String cursorStyle = GraphicsTabletLogic.DEFAULT_CURSOR_STYLE;
    private boolean leftHanded = GraphicsTabletLogic.DEFAULT_LEFT_HANDED;
    private boolean hideDockInPenOnly = GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY;

    /* Short stylus tap tracking for IME reshow */
    private final int touchSlopSq;
    private float tapDownExtX = 0f, tapDownExtY = 0f;
    private long tapDownTimeMs = 0L;
    private boolean tapMoved = false, tapWasModalPopupOpen = false;
    private int tapDownImeSeq = 0;

    /* Pre-allocated OLED-safe overlay drawing state (zero allocations in onDraw) */
    private final float density;
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF drawRectF = new RectF();
    private boolean penIndicatorVisible = false, penIndicatorDown = false;
    private float penIndicatorPadX = 0f, penIndicatorPadY = 0f;

    /* Cached overlay label inputs */
    private String cachedLabel = "";
    private int cachedLabelExtW = -1, cachedLabelExtH = -1, cachedLabelScalePct = -1, cachedLabelI18nVer = -1;
    private boolean cachedLabelProp = false, cachedLabelLeftHanded = false, cachedLabelEraser = false;

    public ExternalStylusController(Host host, TrackpadSessionAdapter trackpadAdapter) {
        this.host = host;
        this.trackpadAdapter = trackpadAdapter;
        Activity act = host.getActivity();
        float d = act != null ? act.getResources().getDisplayMetrics().density : 2f;
        this.density = (Float.isFinite(d) && d > 0f) ? d : 2f;
        int slop = act != null ? ViewConfiguration.get(act).getScaledTouchSlop() : Math.round(8f * this.density);
        this.touchSlopSq = slop * slop;

        this.session = new StylusSessionController(new StylusSessionController.Host() {
            @Override public View getScheduleView() { return host.getPadView(); }
            @Override public int getActiveWinId() { return host.getActiveWinId(); }
            @Override public boolean isAlive() { return host.isActivityAlive(); }
            @Override public boolean isSessionEnabled() { return isTabletActive(); }
            @Override public boolean isMmbArmed(int popupId) { return host.isMmbArmed(); }
            @Override public boolean isGuestPointerLocked() { return host.isGuestPointerLocked(); }
            @Override public boolean canProcessHover() { return !trackpadAdapter.getLogic().isGestureEngaged(); }
            @Override public boolean shouldSendPointerLeaveOnFallbackEnd() { return false; }
            @Override public boolean shouldScheduleProxOutAfterMmbUp() { return true; }

            @Override public boolean mapCoordinates(float padX, float padY, float[] outXY) {
                int extW = host.getExtDispWidth(), extH = host.getExtDispHeight();
                if (!activeRect.valid) recomputeActiveRect();
                if (!activeRect.valid || extW <= 0 || extH <= 0
                        || !Float.isFinite(padX) || !Float.isFinite(padY)) return false;
                GraphicsTabletLogic.mapPadToExternal(padX, padY, activeRect, extW, extH, leftHanded, outXY);
                return true;
            }

            @Override public void adjustTiltDegrees(float[] tiltDegXY) {
                GraphicsTabletLogic.adjustTiltForLeftHanded(leftHanded, tiltDegXY);
            }

            @Override public boolean resolveMidAirPulseCoords(float lx, float ly, float[] outXY) {
                int ew = host.getExtDispWidth(), eh = host.getExtDispHeight();
                outXY[0] = ew > 0 ? Math.max(0f, Math.min(Math.max(0f, ew - 1f), lx)) : lx;
                outXY[1] = eh > 0 ? Math.max(0f, Math.min(Math.max(0f, eh - 1f), ly)) : ly;
                return true;
            }

            @Override public void onTouchDown(int p, long t, int pid, float x, float y, MotionEvent ev) {
                int winId = host.getActiveWinId();
                if (winId <= 0) return;
                TrackpadLogic tp = trackpadAdapter.getLogic();
                if (!tp.isActive()) {
                    host.onTrackpadFingerSessionStart(t);
                    tp.setTwoFingerOnly(isPenOnly());
                    tp.setPinchMode(TrackpadSessionAdapter.resolvePinchMode(winId));
                }
                tp.onFingerDown(pid, TrackpadSessionAdapter.offsetScreenRawX(ev, x),
                    TrackpadSessionAdapter.offsetScreenRawY(ev, y), t, host.isMmbArmed());
            }

            @Override public void onTouchMotion(int p, long t, int pid, float x, float y, MotionEvent ev) {
                if (host.getActiveWinId() <= 0) return;
                trackpadAdapter.getLogic().onFingerMotion(pid,
                    TrackpadSessionAdapter.offsetScreenRawX(ev, x),
                    TrackpadSessionAdapter.offsetScreenRawY(ev, y), t);
            }

            @Override public void onTouchUp(int p, long t, int pid, MotionEvent ev) { trackpadAdapter.getLogic().onFingerUp(pid, t); }
            @Override public void onTouchFrame(int p, long t, MotionEvent ev) { trackpadAdapter.getLogic().onFrame(t); }
            @Override public void onTouchCancel(int p, long t) { trackpadAdapter.cancelActiveGesture(t); }

            @Override public void onStylusActionStarted() { trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_STYLUS); }
            @Override public void onStylusActionEnded(boolean cancelled) { trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_STYLUS, cancelled); }
            @Override public void onStylusTapInvalidated() { tapMoved = true; }

            @Override public void onStylusTapDown(int p, float extX, float extY, long timeMs) {
                tapDownExtX = extX; tapDownExtY = extY; tapDownTimeMs = timeMs;
                tapMoved = false; tapWasModalPopupOpen = host.hasModalPopup(); tapDownImeSeq = host.getImeSeq();
            }

            @Override public void onStylusTapMoved(int p, float extX, float extY) {
                if (!tapMoved) {
                    float dx = extX - tapDownExtX, dy = extY - tapDownExtY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
            }

            @Override public void onStylusTapUp(int p, float extX, float extY, long timeMs, MotionEvent ev) {
                if (!tapMoved) {
                    float dx = extX - tapDownExtX, dy = extY - tapDownExtY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
                if (!tapMoved) {
                    host.onStylusTapCompleted(tapDownExtX, tapDownExtY, tapDownTimeMs,
                        false, tapWasModalPopupOpen, tapDownImeSeq, timeMs);
                }
            }

            @Override public void onPenIndicatorUpdated(float padX, float padY, boolean down) { updatePenIndicator(padX, padY, down); }
            @Override public void onPenIndicatorCleared() { penIndicatorVisible = false; penIndicatorDown = false; invalidatePad(); }
            @Override public void onEraserToggled(boolean eraserOn) { invalidatePad(); }
            @Override public void onProxOutCompleted(boolean stateChanged) {
                boolean changed = stateChanged;
                if (!session.isGestureActive() && !session.isMmbActive()
                        && (penIndicatorVisible || penIndicatorDown)) {
                    penIndicatorVisible = false; penIndicatorDown = false; changed = true;
                }
                if (changed) invalidatePad();
            }
        });

        this.pencilReceiver = new OplusPencilReceiver(new OplusPencilReceiver.Host() {
            @Override public Context getContext() { return host.getActivity(); }
            @Override public boolean canHandlePencilClick() {
                return isTabletActive() && host.getActiveWinId() > 0 && host.isActivityAlive() && host.hasWindowFocus();
            }
            @Override public void onEraserToggleRequested() { toggleStylusEraser(); }
        });

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, 1.0f * density));
        bracketPaint.setStyle(Paint.Style.STROKE);
        bracketPaint.setStrokeWidth(Math.max(1.5f, 1.8f * density));
        bracketPaint.setStrokeCap(Paint.Cap.ROUND);
        bracketPaint.setStrokeJoin(Paint.Join.ROUND);
        labelPaint.setTextSize(10.5f * density);
        labelPaint.setTypeface(Typeface.MONOSPACE);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(Math.max(1.2f, 1.25f * density));
        dotPaint.setStyle(Paint.Style.FILL);
        initFromPrefs();
    }

    private void initFromPrefs() {
        Activity act = host.getActivity();
        hwStylusDetected = scanHardwareStylus();
        if (act != null) {
            stylusEverSeen = PrefsStore.hasExtStylusBeenSeen(act);
            configuredMode = PrefsStore.getExtTabletMode(act);
            forceProportions = PrefsStore.isExtTabletForceProportions(act);
            areaScale = PrefsStore.getExtTabletAreaScale(act);
            cursorStyle = PrefsStore.getExtTabletCursorStyle(act);
            leftHanded = PrefsStore.isExtTabletLeftHanded(act);
            hideDockInPenOnly = PrefsStore.isExtTabletHideDockInPenOnly(act);
        }
        penOnlyLocked = GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode);
        sessionUnlockedFromPenOnly = false;
        effectiveMode = computeEffectiveMode();
        syncNativeCursorMode();
    }

    private static boolean scanHardwareStylus() {
        try {
            int[] ids = InputDevice.getDeviceIds();
            if (ids == null) return false;
            for (int id : ids) {
                InputDevice dev = InputDevice.getDevice(id);
                if (dev != null && (dev.supportsSource(InputDevice.SOURCE_STYLUS)
                        || dev.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS))) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private String computeEffectiveMode() {
        String baseMode = (GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode) && sessionUnlockedFromPenOnly)
            ? GraphicsTabletLogic.MODE_HYBRID : configuredMode;
        return GraphicsTabletLogic.resolveEffectiveMode(baseMode, penOnlyLocked, hwStylusDetected || stylusEverSeen);
    }

    public boolean shouldShowControls() { return GraphicsTabletLogic.shouldShowTabletControls(hwStylusDetected, stylusEverSeen, configuredMode); }
    public boolean isTabletActive() { return GraphicsTabletLogic.isTabletInputActive(effectiveMode); }
    public boolean isPenOnly() { return GraphicsTabletLogic.isPenOnlyMode(effectiveMode); }
    public boolean shouldHideDock() { return GraphicsTabletLogic.shouldHideDock(effectiveMode, hideDockInPenOnly); }
    public boolean isStylusNear(long nowMs) { return isTabletActive() && session.isStylusNear(nowMs); }

    private void syncNativeCursorMode() { WaylandServer.setTabletCursorMode(GraphicsTabletLogic.cursorStyleToNativeInt(cursorStyle)); }
    private void invalidatePad() { View pad = host.getPadView(); if (pad != null) pad.invalidate(); }

    public void syncSettings() {
        Activity act = host.getActivity();
        if (act == null) return;
        boolean prevShow = shouldShowControls(), prevHideDock = shouldHideDock();
        boolean prevProp = forceProportions, prevLeft = leftHanded;
        float prevScale = areaScale;
        String prevEffective = effectiveMode;

        hwStylusDetected = scanHardwareStylus();
        if (!stylusEverSeen && PrefsStore.hasExtStylusBeenSeen(act)) stylusEverSeen = true;
        String newCfgMode = PrefsStore.getExtTabletMode(act);
        if (!newCfgMode.equals(configuredMode)) {
            configuredMode = newCfgMode;
            penOnlyLocked = GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode);
            sessionUnlockedFromPenOnly = false;
        }
        forceProportions = PrefsStore.isExtTabletForceProportions(act);
        areaScale = PrefsStore.getExtTabletAreaScale(act);
        cursorStyle = PrefsStore.getExtTabletCursorStyle(act);
        leftHanded = PrefsStore.isExtTabletLeftHanded(act);
        hideDockInPenOnly = PrefsStore.isExtTabletHideDockInPenOnly(act);
        effectiveMode = computeEffectiveMode();
        syncNativeCursorMode();

        handleModeTransition(prevEffective, SystemClock.uptimeMillis());
        recomputeActiveRect();
        if (prevShow != shouldShowControls() || !prevEffective.equals(effectiveMode)
                || prevHideDock != shouldHideDock() || prevProp != forceProportions
                || prevScale != areaScale || prevLeft != leftHanded) {
            host.onTabletUiStateChanged();
        } else {
            invalidatePad();
        }
    }

    public String togglePenOnlyLock() {
        String prevEffective = effectiveMode;
        if (isPenOnly()) {
            penOnlyLocked = false;
            if (GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode)) sessionUnlockedFromPenOnly = true;
        } else {
            penOnlyLocked = true;
            sessionUnlockedFromPenOnly = false;
        }
        effectiveMode = computeEffectiveMode();
        handleModeTransition(prevEffective, SystemClock.uptimeMillis());
        recomputeActiveRect();
        host.onTabletUiStateChanged();
        return effectiveMode;
    }

    private void handleModeTransition(String prevEffective, long nowMs) {
        boolean wasActive = GraphicsTabletLogic.isTabletInputActive(prevEffective), nowActive = isTabletActive();
        boolean wasPenOnly = GraphicsTabletLogic.isPenOnlyMode(prevEffective), nowPenOnly = isPenOnly();
        if (wasActive && !nowActive) resetStylusAndLogic(nowMs);
        else if (!wasActive && nowActive) trackpadAdapter.cancelActiveGesture(nowMs);
        if (wasPenOnly != nowPenOnly) {
            session.cancelAllActiveTouches(nowMs);
            trackpadAdapter.cancelActiveGesture(nowMs);
        }
    }

    private void maybeDetectStylusFromEvent(MotionEvent ev) {
        if (!StylusSessionController.isStylusEvent(ev) || stylusEverSeen) return;
        stylusEverSeen = true;
        Activity act = host.getActivity();
        if (act != null) PrefsStore.markExtStylusSeen(act);
        boolean wasActive = isTabletActive();
        effectiveMode = computeEffectiveMode();
        syncNativeCursorMode();
        if (!wasActive && isTabletActive()) trackpadAdapter.cancelActiveGesture(ev.getEventTime());
        recomputeActiveRect();
        host.onTabletUiStateChanged();
    }

    public void recomputeActiveRect() {
        View pad = host.getPadView();
        int extW = host.getExtDispWidth(), extH = host.getExtDispHeight();
        if (pad == null || pad.getWidth() <= 0 || pad.getHeight() <= 0 || extW <= 0 || extH <= 0) {
            activeRect.reset();
            return;
        }
        int padW = pad.getWidth(), padH = pad.getHeight();
        int edgeMarginPx = Math.max(1, Math.round(12f * density));
        GraphicsTabletLogic.computePadInsetsForDock(host.getDockPos(), host.getDockClearancePx(),
            host.isDockLayoutVisible() && !shouldHideDock(), edgeMarginPx, tmpInsets);
        if (!GraphicsTabletLogic.computeActiveRect(padW, padH, tmpInsets[0], tmpInsets[1],
                tmpInsets[2], tmpInsets[3], extW, extH, forceProportions, areaScale, activeRect)
                && padW > 2 && padH > 2) {
            GraphicsTabletLogic.computeActiveRect(padW, padH, 0, 0, 0, 0, extW, extH,
                forceProportions, areaScale, activeRect);
        }
    }

    /* ======================== LIFECYCLE & INPUT ======================== */

    public void onResume() { pencilReceiver.register(); syncSettings(); }
    public void onPause(long nowMs) { pencilReceiver.unregister(); resetStylusAndLogic(nowMs); }
    public void onWindowFocusLost(long nowMs) { resetStylusAndLogic(nowMs); }
    public void onDestroy(long nowMs) { pencilReceiver.unregister(); resetStylusAndLogic(nowMs); }
    public void onActiveWindowChanging(long nowMs) { resetStylusAndLogic(nowMs); }
    public void toggleStylusEraser() { session.toggleEraser("External stylus"); }

    public void onActiveWindowChanged(int newWinId) {
        if (newWinId > 0) syncNativeCursorMode();
        recomputeActiveRect();
        invalidatePad();
    }

    public void onPhysicalMouseActivity(long timeMs) {
        if (session.isActiveOrHovering()) resetStylusAndLogic(timeMs);
    }

    private void resetStylusAndLogic(long nowMs) {
        session.resetAllWithLogic(nowMs, true);
        penIndicatorVisible = false;
        penIndicatorDown = false;
        invalidatePad();
    }

    public boolean handleTouchEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        maybeDetectStylusFromEvent(ev);
        if (!isTabletActive()) return false;
        if (host.getActiveWinId() <= 0) {
            int a = ev.getActionMasked();
            return a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN
                || a == MotionEvent.ACTION_MOVE || a == MotionEvent.ACTION_POINTER_UP
                || a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL;
        }
        return session.dispatchTouchEvent(0, ev);
    }

    public boolean handleGenericMotion(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        maybeDetectStylusFromEvent(ev);
        if (!isTabletActive() || !session.isStylusGenericMotion(ev)) return false;
        if (host.getActiveWinId() <= 0) return true;
        return session.dispatchStylusGenericMotion(0, ev,
            isPenOnly() || !trackpadAdapter.getLogic().isGestureEngaged());
    }

    /* ======================== OLED-SAFE ACTIVE-AREA OVERLAY ======================== */

    private void updatePenIndicator(float padX, float padY, boolean down) {
        if (!activeRect.valid) { penIndicatorVisible = false; penIndicatorDown = false; return; }
        penIndicatorPadX = Math.max(activeRect.left, Math.min(activeRect.right, padX));
        penIndicatorPadY = Math.max(activeRect.top, Math.min(activeRect.bottom, padY));
        penIndicatorVisible = true;
        penIndicatorDown = down;
        invalidatePad();
    }

    private String resolveOverlayLabel(int extW, int extH, boolean eraser) {
        int pct = GraphicsTabletLogic.areaScalePercent(areaScale), ver = I18n.version();
        if (extW == cachedLabelExtW && extH == cachedLabelExtH && forceProportions == cachedLabelProp
                && pct == cachedLabelScalePct && leftHanded == cachedLabelLeftHanded
                && eraser == cachedLabelEraser && ver == cachedLabelI18nVer) {
            return cachedLabel;
        }
        String ratioPart;
        if (!forceProportions || extW <= 0 || extH <= 0) {
            ratioPart = I18n.t(S.ext_tablet_full_area);
        } else {
            int g = gcd(extW, extH), rw = extW / g, rh = extH / g;
            ratioPart = (rw <= 32 && rh <= 32) ? (rw + ":" + rh)
                : String.format(Locale.US, "%.2f:1", (float) extW / (float) extH);
        }
        StringBuilder sb = new StringBuilder(32);
        sb.append(ratioPart).append(" \u00b7 ").append(pct).append("% \u00b7 ")
            .append(I18n.t(eraser ? S.ext_tablet_eraser_short : S.ext_tablet_pen_short));
        if (leftHanded) sb.append(" \u00b7 180\u00b0");
        cachedLabel = sb.toString();
        cachedLabelExtW = extW; cachedLabelExtH = extH; cachedLabelProp = forceProportions;
        cachedLabelScalePct = pct; cachedLabelLeftHanded = leftHanded;
        cachedLabelEraser = eraser; cachedLabelI18nVer = ver;
        return cachedLabel;
    }

    private static int gcd(int a, int b) {
        a = Math.abs(a); b = Math.abs(b);
        while (b != 0) { int t = a % b; a = b; b = t; }
        return Math.max(1, a);
    }

    public void drawOverlay(Canvas canvas, boolean oledDimmed) {
        if (canvas == null || !isTabletActive() || host.getActiveWinId() <= 0) return;
        if (!activeRect.valid) recomputeActiveRect();
        if (!activeRect.valid) return;
        float l = activeRect.left, t = activeRect.top, r = activeRect.right, b = activeRect.bottom;
        float rw = r - l, rh = b - t;
        if (rw < 8f || rh < 8f) return;

        boolean penOnly = isPenOnly();
        boolean penLive = penIndicatorVisible || session.isActiveOrHovering();
        boolean eraser = session.isEraserEffective();

        borderPaint.setColor(oledDimmed ? (penOnly ? 0x1E6366F1 : 0x16475569)
            : (penOnly ? (penLive ? 0x80818CF8 : 0x526366F1) : (penLive ? 0x6660A5FA : 0x36475569)));
        drawRectF.set(l, t, r, b);
        canvas.drawRoundRect(drawRectF, Math.min(4f * density, Math.min(rw, rh) * 0.10f),
            Math.min(4f * density, Math.min(rw, rh) * 0.10f), borderPaint);

        bracketPaint.setColor(oledDimmed ? (penOnly ? 0x30818CF8 : 0x2464748B)
            : (penOnly ? (penLive ? 0xCCA5B4FC : 0x99818CF8) : (penLive ? 0xB393C5FD : 0x6E64748B)));
        float arm = Math.min(13f * density, Math.min(rw, rh) * 0.22f);
        canvas.drawLine(l, t + arm, l, t, bracketPaint); canvas.drawLine(l, t, l + arm, t, bracketPaint);
        canvas.drawLine(r - arm, t, r, t, bracketPaint); canvas.drawLine(r, t, r, t + arm, bracketPaint);
        canvas.drawLine(l, b - arm, l, b, bracketPaint); canvas.drawLine(l, b, l + arm, b, bracketPaint);
        canvas.drawLine(r - arm, b, r, b, bracketPaint); canvas.drawLine(r, b, r, b - arm, bracketPaint);

        if (!oledDimmed && rw >= 96f * density && rh >= 36f * density) {
            String label = resolveOverlayLabel(host.getExtDispWidth(), host.getExtDispHeight(), eraser);
            if (!label.isEmpty()) {
                labelPaint.setColor(eraser ? (penLive ? 0xAAFB923C : 0x77FBBF24)
                    : (penOnly ? (penLive ? 0xB0C7D2FE : 0x80A5B4FC) : (penLive ? 0x99BFDBFE : 0x6694A3B8)));
                canvas.drawText(label, l + 10f * density, t + 16f * density, labelPaint);
            }
        }

        if (penIndicatorVisible) {
            ringPaint.setColor(oledDimmed ? (eraser ? 0x28FBBF24 : 0x2493C5FD)
                : (eraser ? (penIndicatorDown ? 0x99FBBF24 : 0x66FBBF24)
                : (penOnly ? (penIndicatorDown ? 0x99A5B4FC : 0x66818CF8)
                : (penIndicatorDown ? 0x8893C5FD : 0x5560A5FA))));
            canvas.drawCircle(penIndicatorPadX, penIndicatorPadY,
                (penIndicatorDown ? 3.8f : 5.5f) * density, ringPaint);
            if (penIndicatorDown && !oledDimmed) {
                dotPaint.setColor(eraser ? 0x66FBBF24 : 0x5593C5FD);
                canvas.drawCircle(penIndicatorPadX, penIndicatorPadY, 1.5f * density, dotPaint);
            }
        }
    }
}
