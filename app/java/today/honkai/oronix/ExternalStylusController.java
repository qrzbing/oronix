package today.honkai.oronix;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.Locale;

/**
 * Modular Graphics Tablet Mode ("数位板模式") controller for external display projection.
 * Coordinates stylus capability detection, smart hybrid / pen-only lock semantics,
 * WaylandInputLogic palm rejection, GraphicsTabletLogic aspect-preserving active-area mapping,
 * native zwp_tablet_v2 / fallback wl_pointer / Modifier-bar MMB dispatch, OPPO Pencil broadcasts,
 * and zero-allocation OLED-safe active-area visualization.
 */
final class ExternalStylusController {
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;

    private static final int TABLET_HOVER = 0;
    private static final int TABLET_DOWN = 1;
    private static final int TABLET_MOVE = 2;
    private static final int TABLET_UP = 3;
    private static final int TABLET_PROX_OUT = 4;
    private static final int TABLET_CANCEL = 5;

    private static final long STYLUS_PROX_OUT_DELAY_MS = 60L;
    private static final long STYLUS_NEAR_WINDOW_MS = 500L;

    private static final String ACTION_OPLUS_PENCIL_DOUBLE_CLICK = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK";
    private static final String ACTION_OPLUS_PENCIL_SINGLE_CLICK = "com.oplus.ipemanager.action.PENCIL_SINGLE_CLICK";

    interface Host {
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
        boolean isTrackpadGestureEngaged();
        boolean hasOpenPopups();
        int getImeSeq();
        boolean hasWindowFocus();
        boolean isActivityAlive();

        void onStylusCanvasActionStarted();
        void onStylusCanvasActionEnded(boolean cancelled);
        void onStylusTapCompleted(float extX, float extY, long downTimeMs, boolean moved,
                                  boolean wasPopupOpen, int downImeSeq, long upTimeMs);
        void onFingerDownFromLogic(long timeMs, int pid, float screenRawX, float screenRawY);
        void onFingerMotionFromLogic(long timeMs, int pid, float screenRawX, float screenRawY);
        void onFingerUpFromLogic(long timeMs, int pid);
        void onFingerFrameFromLogic(long timeMs);
        void onFingerCancelFromLogic(long timeMs);
        void onCancelActiveTrackpad(long timeMs);
        void onTabletUiStateChanged();
        void onExternalCursorMoved();
    }

    private final Host host;
    private final WaylandInputLogic logic = new WaylandInputLogic();
    private final GraphicsTabletLogic.ActiveRect activeRect = new GraphicsTabletLogic.ActiveRect();

    /* Reusable scratch buffers (zero per-event heap allocation) */
    private int[] tmpPids = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private int[] tmpTools = new int[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpXs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private float[] tmpYs = new float[WaylandInputLogic.MAX_TOUCH_PTS];
    private final int[] tmpInsets = new int[4];
    private final float[] tmpExtXY = new float[2];
    private final float[] stylusTiltBuf = new float[2];
    private MotionEvent activeMotionEvent;

    /* Capability & settings state */
    private boolean hwStylusDetected = false;
    private boolean stylusEverSeen = false;
    private String configuredMode = GraphicsTabletLogic.DEFAULT_MODE;
    private boolean penOnlyLocked = false;
    private boolean sessionUnlockedFromPenOnly = false;
    private String effectiveMode = GraphicsTabletLogic.MODE_OFF;
    private boolean forceProportions = GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS;
    private float areaScale = GraphicsTabletLogic.DEFAULT_AREA_SCALE;
    private String cursorStyle = GraphicsTabletLogic.DEFAULT_CURSOR_STYLE;
    private boolean leftHanded = GraphicsTabletLogic.DEFAULT_LEFT_HANDED;
    private boolean hideDockInPenOnly = GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY;

    /* Stylus active stream state */
    private boolean stylusGestureActive = false;
    private boolean stylusGestureNative = false;
    private boolean stylusNativeHovering = false;
    private boolean stylusPtrHovering = false;
    private boolean stylusHoverStreamActive = false;
    private boolean mmbStylusActive = false;
    private boolean stylusHasPos = false;
    private int stylusWinId = 0;
    private int stylusToolKind = WaylandInputLogic.STYLUS_TOOL_PEN;
    private int stylusPtrBtns = 0;
    private float stylusLastExtX = 0f;
    private float stylusLastExtY = 0f;

    /* Short stylus tap tracking for IME reshow */
    private final int touchSlopSq;
    private float tapDownExtX = 0f;
    private float tapDownExtY = 0f;
    private long tapDownTimeMs = 0L;
    private boolean tapMoved = false;
    private boolean tapWasPopupOpen = false;
    private int tapDownImeSeq = 0;

    /* Cached AXIS_DISTANCE range for current stylus device */
    private int cachedDistDevId = -1;
    private float cachedAxisDistMax = 0f;

    /* Pencil broadcast receiver */
    private boolean pencilReceiverRegistered = false;
    private final BroadcastReceiver pencilClickReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            onPencilClickReceive(intent);
        }
    };

    private final Runnable stylusProxOutTask = this::runStylusProxOut;

    /* Pre-allocated overlay drawing state (zero allocations in onDraw) */
    private final float density;
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF drawRectF = new RectF();
    private boolean penIndicatorVisible = false;
    private boolean penIndicatorDown = false;
    private float penIndicatorPadX = 0f;
    private float penIndicatorPadY = 0f;

    /* Cached overlay label inputs */
    private String cachedLabel = "";
    private int cachedLabelExtW = -1;
    private int cachedLabelExtH = -1;
    private boolean cachedLabelProp = false;
    private int cachedLabelScalePct = -1;
    private boolean cachedLabelLeftHanded = false;
    private boolean cachedLabelEraser = false;
    private int cachedLabelI18nVer = -1;

    private final WaylandInputLogic.Sink inputSink = new WaylandInputLogic.Sink() {
        @Override
        public void onTouchDown(int popupId, long timeMs, int pid, float x, float y) {
            host.onFingerDownFromLogic(timeMs, pid, toScreenRawX(x), toScreenRawY(y));
        }

        @Override
        public void onTouchMotion(int popupId, long timeMs, int pid, float x, float y) {
            host.onFingerMotionFromLogic(timeMs, pid, toScreenRawX(x), toScreenRawY(y));
        }

        @Override
        public void onTouchUp(int popupId, long timeMs, int pid) {
            host.onFingerUpFromLogic(timeMs, pid);
        }

        @Override
        public void onTouchFrame(int popupId, long timeMs) {
            host.onFingerFrameFromLogic(timeMs);
        }

        @Override
        public void onTouchCancel(int popupId, long timeMs) {
            host.onFingerCancelFromLogic(timeMs);
        }

        @Override
        public void onStylusDown(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusDown(timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusMove(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusMove(timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusUp(int popupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusUp(timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusCancel(int popupId, long timeMs) {
            handleLogicStylusCancel(timeMs);
        }

        @Override
        public void onStylusHover(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, float x, float y) {
            handleLogicStylusHover(timeMs, stylusIdx, toolKind, x, y);
        }

        @Override
        public void onStylusHoverExit(int popupId, long timeMs) {
            handleLogicStylusHoverExit();
        }

        @Override
        public void onStylusButton(int popupId, int prevPopupId, long timeMs, int stylusIdx, int toolKind, boolean tipDown, float x, float y) {
            handleLogicStylusButton(timeMs, stylusIdx, toolKind, tipDown, x, y);
        }
    };

    ExternalStylusController(Host host) {
        this.host = host;
        Activity act = host.getActivity();
        float d = act != null ? act.getResources().getDisplayMetrics().density : 2f;
        this.density = (Float.isFinite(d) && d > 0f) ? d : 2f;
        int slop = act != null ? ViewConfiguration.get(act).getScaledTouchSlop() : Math.round(8f * this.density);
        this.touchSlopSq = slop * slop;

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
            stylusEverSeen = Distro.hasExtStylusBeenSeen(act);
            configuredMode = Distro.getExtTabletMode(act);
            forceProportions = Distro.isExtTabletForceProportions(act);
            areaScale = Distro.getExtTabletAreaScale(act);
            cursorStyle = Distro.getExtTabletCursorStyle(act);
            leftHanded = Distro.isExtTabletLeftHanded(act);
            hideDockInPenOnly = Distro.isExtTabletHideDockInPenOnly(act);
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
                if (dev == null) continue;
                if (dev.supportsSource(InputDevice.SOURCE_STYLUS)) return true;
                if (Build.VERSION.SDK_INT >= 23 && dev.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static boolean isStylusEvent(MotionEvent ev) {
        if (ev == null) return false;
        if (ev.isFromSource(InputDevice.SOURCE_STYLUS)) return true;
        if (Build.VERSION.SDK_INT >= 23 && ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)) return true;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
    }

    private static boolean hasStylusToolPointer(MotionEvent ev) {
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

    private static boolean isEventCanceled(MotionEvent ev) {
        return Build.VERSION.SDK_INT >= 33 && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    private String computeEffectiveMode() {
        String baseMode = (GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode) && sessionUnlockedFromPenOnly)
            ? GraphicsTabletLogic.MODE_HYBRID
            : configuredMode;
        return GraphicsTabletLogic.resolveEffectiveMode(baseMode, penOnlyLocked, isStylusAvailable());
    }

    boolean isStylusAvailable() {
        return hwStylusDetected || stylusEverSeen;
    }

    boolean shouldShowControls() {
        return GraphicsTabletLogic.shouldShowTabletControls(hwStylusDetected, stylusEverSeen, configuredMode);
    }

    String getEffectiveMode() {
        return effectiveMode;
    }

    boolean isTabletActive() {
        return GraphicsTabletLogic.isTabletInputActive(effectiveMode);
    }

    boolean isPenOnly() {
        return GraphicsTabletLogic.isPenOnlyMode(effectiveMode);
    }

    boolean shouldHideDock() {
        return GraphicsTabletLogic.shouldHideDock(effectiveMode, hideDockInPenOnly);
    }

    boolean isEraserActive() {
        boolean toolIsEraser = (stylusGestureActive || stylusNativeHovering || stylusPtrHovering)
            && stylusToolKind == WaylandInputLogic.STYLUS_TOOL_ERASER;
        return WaylandPointerController.isStylusEraserToggled() || toolIsEraser;
    }

    boolean isStylusNear(long nowMs) {
        if (!isTabletActive()) return false;
        return logic.isStylusDown() || logic.isStylusHovering()
            || stylusGestureActive || mmbStylusActive || stylusNativeHovering || stylusPtrHovering
            || (logic.lastStylusActiveMs() > 0L && (nowMs - logic.lastStylusActiveMs()) < STYLUS_NEAR_WINDOW_MS);
    }

    private void syncNativeCursorMode() {
        WaylandServer.setTabletCursorMode(GraphicsTabletLogic.cursorStyleToNativeInt(cursorStyle));
    }

    private void invalidatePad() {
        View pad = host.getPadView();
        if (pad != null) pad.invalidate();
    }

    void syncSettings() {
        Activity act = host.getActivity();
        if (act == null) return;

        boolean prevShowControls = shouldShowControls();
        String prevEffective = effectiveMode;
        boolean prevHideDock = shouldHideDock();
        boolean prevForceProp = forceProportions;
        float prevScale = areaScale;
        boolean prevLeftHanded = leftHanded;

        hwStylusDetected = scanHardwareStylus();
        if (!stylusEverSeen && Distro.hasExtStylusBeenSeen(act)) {
            stylusEverSeen = true;
        }
        String newCfgMode = Distro.getExtTabletMode(act);
        if (!newCfgMode.equals(configuredMode)) {
            configuredMode = newCfgMode;
            penOnlyLocked = GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode);
            sessionUnlockedFromPenOnly = false;
        }
        forceProportions = Distro.isExtTabletForceProportions(act);
        areaScale = Distro.getExtTabletAreaScale(act);
        cursorStyle = Distro.getExtTabletCursorStyle(act);
        leftHanded = Distro.isExtTabletLeftHanded(act);
        hideDockInPenOnly = Distro.isExtTabletHideDockInPenOnly(act);

        effectiveMode = computeEffectiveMode();
        syncNativeCursorMode();

        long now = SystemClock.uptimeMillis();
        boolean wasActive = GraphicsTabletLogic.isTabletInputActive(prevEffective);
        boolean nowActive = isTabletActive();
        boolean wasPenOnly = GraphicsTabletLogic.isPenOnlyMode(prevEffective);
        boolean nowPenOnly = isPenOnly();
        if (wasActive && !nowActive) {
            resetStylusAndLogic(now);
        } else if (!wasActive && nowActive) {
            host.onCancelActiveTrackpad(now);
        }
        if (wasPenOnly != nowPenOnly) {
            logic.cancelAllActiveTouches(now, inputSink);
            host.onCancelActiveTrackpad(now);
        }

        recomputeActiveRect();
        boolean uiChanged = prevShowControls != shouldShowControls()
            || !prevEffective.equals(effectiveMode)
            || prevHideDock != shouldHideDock()
            || prevForceProp != forceProportions
            || prevScale != areaScale
            || prevLeftHanded != leftHanded;
        if (uiChanged) {
            host.onTabletUiStateChanged();
        } else {
            invalidatePad();
        }
    }

    /**
     * Toggles the top-bar "纯数位板" (Pen Lock) pill and returns the new effective mode.
     */
    String togglePenOnlyLock() {
        long now = SystemClock.uptimeMillis();
        boolean wasActive = isTabletActive();
        boolean wasPenOnly = isPenOnly();
        if (wasPenOnly) {
            penOnlyLocked = false;
            if (GraphicsTabletLogic.MODE_PEN_ONLY.equals(configuredMode)) {
                sessionUnlockedFromPenOnly = true;
            }
        } else {
            penOnlyLocked = true;
            sessionUnlockedFromPenOnly = false;
        }
        effectiveMode = computeEffectiveMode();
        boolean nowActive = isTabletActive();
        boolean nowPenOnly = isPenOnly();

        if (wasActive && !nowActive) {
            resetStylusAndLogic(now);
        } else if (!wasActive && nowActive) {
            host.onCancelActiveTrackpad(now);
        }
        if (wasPenOnly != nowPenOnly) {
            logic.cancelAllActiveTouches(now, inputSink);
            host.onCancelActiveTrackpad(now);
        }

        recomputeActiveRect();
        host.onTabletUiStateChanged();
        return effectiveMode;
    }

    private void maybeDetectStylusFromEvent(MotionEvent ev) {
        if (!isStylusEvent(ev)) return;
        if (stylusEverSeen) return;
        stylusEverSeen = true;
        Activity act = host.getActivity();
        if (act != null) {
            Distro.markExtStylusSeen(act);
        }
        boolean wasActive = isTabletActive();
        effectiveMode = computeEffectiveMode();
        syncNativeCursorMode();
        if (!wasActive && isTabletActive()) {
            host.onCancelActiveTrackpad(ev.getEventTime());
        }
        recomputeActiveRect();
        host.onTabletUiStateChanged();
    }

    void recomputeActiveRect() {
        View pad = host.getPadView();
        if (pad == null) {
            activeRect.reset();
            return;
        }
        int padW = pad.getWidth();
        int padH = pad.getHeight();
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        if (padW <= 0 || padH <= 0 || extW <= 0 || extH <= 0) {
            activeRect.reset();
            return;
        }
        int edgeMarginPx = Math.max(1, Math.round(12f * density));
        boolean dockVis = host.isDockLayoutVisible() && !shouldHideDock();
        GraphicsTabletLogic.computePadInsetsForDock(
            host.getDockPos(), host.getDockClearancePx(), dockVis, edgeMarginPx, tmpInsets);
        boolean ok = GraphicsTabletLogic.computeActiveRect(
            padW, padH, tmpInsets[0], tmpInsets[1], tmpInsets[2], tmpInsets[3],
            extW, extH, forceProportions, areaScale, activeRect);
        if (!ok && padW > 2 && padH > 2) {
            GraphicsTabletLogic.computeActiveRect(
                padW, padH, 0, 0, 0, 0, extW, extH, forceProportions, areaScale, activeRect);
        }
    }

    /* ======================== LIFECYCLE ======================== */

    void onResume() {
        registerPencilClickReceiver();
        syncSettings();
    }

    void onPause(long nowMs) {
        unregisterPencilClickReceiver();
        resetStylusAndLogic(nowMs);
    }

    void onWindowFocusLost(long nowMs) {
        resetStylusAndLogic(nowMs);
    }

    void onDestroy(long nowMs) {
        unregisterPencilClickReceiver();
        resetStylusAndLogic(nowMs);
    }

    void onActiveWindowChanging(long nowMs) {
        resetStylusAndLogic(nowMs);
    }

    void onActiveWindowChanged(int newWinId) {
        if (newWinId > 0) {
            syncNativeCursorMode();
        }
        recomputeActiveRect();
        invalidatePad();
    }

    void onPhysicalMouseActivity(long timeMs) {
        if (stylusGestureActive || mmbStylusActive || stylusNativeHovering || stylusPtrHovering
                || logic.isStylusDown() || logic.isStylusHovering()) {
            resetStylusAndLogic(timeMs);
        }
    }

    private void resetStylusAndLogic(long nowMs) {
        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);
        stylusHoverStreamActive = false;
        tapMoved = true;
        logic.onLifecycleReset(nowMs, inputSink);
        int t = (int) nowMs;
        if (mmbStylusActive) {
            endMmbStylus(t, true);
        }
        cancelStylus(t);
        penIndicatorVisible = false;
        penIndicatorDown = false;
        invalidatePad();
    }

    /* ======================== PENCIL BROADCAST & ERASER TOGGLE ======================== */

    private void registerPencilClickReceiver() {
        if (pencilReceiverRegistered) return;
        Activity act = host.getActivity();
        if (act == null) return;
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
            Log.w(WaylandServer.TAG, "ExternalStylusController.registerPencilClickReceiver failed: " + t);
        }
    }

    private void unregisterPencilClickReceiver() {
        if (!pencilReceiverRegistered) return;
        pencilReceiverRegistered = false;
        Activity act = host.getActivity();
        if (act == null) return;
        try {
            act.unregisterReceiver(pencilClickReceiver);
        } catch (Throwable ignored) {}
    }

    private void onPencilClickReceive(Intent intent) {
        if (intent == null || !isTabletActive() || host.getActiveWinId() <= 0
                || !host.isActivityAlive() || !host.hasWindowFocus()) {
            return;
        }
        Activity act = host.getActivity();
        if (act == null) return;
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

    void toggleStylusEraser() {
        int winId = host.getActiveWinId();
        if (!isTabletActive() || winId <= 0 || !host.isActivityAlive()) return;
        boolean eraserOn = WaylandPointerController.toggleStylusEraserState();
        View pad = host.getPadView();
        if (pad != null) pad.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Log.i(WaylandServer.TAG, "External stylus tool toggled -> "
            + (eraserOn ? "eraser" : "pen") + " win=" + winId);
        invalidatePad();
        if (stylusGestureActive || mmbStylusActive || logic.isStylusDown() || !WaylandServer.hasTablet(winId)) {
            return;
        }
        int tk = eraserOn ? WaylandInputLogic.STYLUS_TOOL_ERASER : WaylandInputLogic.STYLUS_TOOL_PEN;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering) {
            stylusToolKind = tk;
            stylusWinId = winId;
            sendNativeTabletSample(winId, TABLET_HOVER, stylusToolKind, t,
                stylusLastExtX, stylusLastExtY, 0f, 0.5f, 0f, 0f, 0);
            host.onExternalCursorMoved();
        } else if (stylusHasPos && pad != null) {
            /* Pulse a brief hover on the new tool so apps like Krita switch brush/eraser UI immediately mid-air. */
            int extW = host.getExtDispWidth();
            int extH = host.getExtDispHeight();
            float px = extW > 0 ? Math.max(0f, Math.min(Math.max(0f, extW - 1f), stylusLastExtX)) : stylusLastExtX;
            float py = extH > 0 ? Math.max(0f, Math.min(Math.max(0f, extH - 1f), stylusLastExtY)) : stylusLastExtY;
            stylusWinId = winId;
            stylusToolKind = tk;
            stylusNativeHovering = true;
            sendNativeTabletSample(winId, TABLET_HOVER, stylusToolKind, t,
                px, py, 0f, 0.5f, 0f, 0f, 0);
            host.onExternalCursorMoved();
            pad.removeCallbacks(stylusProxOutTask);
            pad.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    /* ======================== MOTION EVENT ENTRY POINTS ======================== */

    /**
     * Handles touch / stylus touch events on TrackpadView when tablet mode is active.
     * Returns true if consumed, or false if tablet mode is inactive (caller falls back to regular trackpad).
     */
    boolean handleTouchEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        maybeDetectStylusFromEvent(ev);
        if (!isTabletActive()) return false;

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
        if (host.getActiveWinId() <= 0) return true;

        int n = extractPointers(ev);
        boolean fromStylus = isFromStylusSource(ev);
        boolean canceled = isEventCanceled(ev);
        if (action == MotionEvent.ACTION_CANCEL && (fromStylus || hasStylusToolPointer(ev))) {
            stylusHoverStreamActive = false;
        }
        MotionEvent prev = activeMotionEvent;
        activeMotionEvent = ev;
        try {
            logic.onTouchEvent(0, action, ev.getActionIndex(), ev.getEventTime(),
                n, tmpPids, tmpTools, tmpXs, tmpYs, canceled, fromStylus,
                WaylandPointerController.isStylusEraserToggled(), inputSink);
        } finally {
            activeMotionEvent = prev;
        }
        return true;
    }

    /**
     * Handles stylus hover and barrel-button generic motion events on TrackpadView.
     * Returns true if handled as stylus input.
     */
    boolean handleGenericMotion(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        maybeDetectStylusFromEvent(ev);
        if (!isTabletActive()) return false;

        boolean fromStylus = isFromStylusSource(ev);
        if (!hasStylusToolPointer(ev) && !(fromStylus && (logic.isStylusDown() || logic.isStylusHovering()))) {
            return false;
        }
        if (host.getActiveWinId() <= 0) return true;

        int n = extractPointers(ev);
        MotionEvent prev = activeMotionEvent;
        activeMotionEvent = ev;
        try {
            boolean forceCancelSingle = isPenOnly() || !host.isTrackpadGestureEngaged();
            return logic.onStylusGenericMotion(0, ev.getActionMasked(), ev.getEventTime(),
                n, tmpPids, tmpTools, tmpXs, tmpYs, fromStylus,
                WaylandPointerController.isStylusEraserToggled(),
                forceCancelSingle, inputSink);
        } finally {
            activeMotionEvent = prev;
        }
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

    /* ======================== STYLUS DISPATCH & TELEMETRY ======================== */

    private static int stylusButtonMask(MotionEvent ev) {
        int bs = ev.getButtonState();
        int mask = 0;
        if ((bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) mask |= 1;
        if ((bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) mask |= 2;
        return mask;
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

    private boolean mapToExternal(float padX, float padY, int extW, int extH) {
        if (!activeRect.valid) recomputeActiveRect();
        if (!activeRect.valid || extW <= 0 || extH <= 0) return false;
        if (!Float.isFinite(padX) || !Float.isFinite(padY)) return false;
        GraphicsTabletLogic.mapPadToExternal(padX, padY, activeRect, extW, extH, leftHanded, tmpExtXY);
        return true;
    }

    private void updatePenIndicator(float padX, float padY, boolean down) {
        if (!activeRect.valid) {
            penIndicatorVisible = false;
            penIndicatorDown = false;
            return;
        }
        float cx = Math.max(activeRect.left, Math.min(activeRect.right, padX));
        float cy = Math.max(activeRect.top, Math.min(activeRect.bottom, padY));
        penIndicatorPadX = cx;
        penIndicatorPadY = cy;
        penIndicatorVisible = true;
        penIndicatorDown = down;
        invalidatePad();
    }

    private void syncStylusFallbackButtons(int winId, int t, int mask, float x, float y) {
        int diff = mask ^ stylusPtrBtns;
        if (diff == 0 || winId <= 0) return;
        if ((diff & 1) != 0) {
            WaylandServer.pointer(winId, 0, (mask & 1) != 0 ? 1 : 2, t, x, y, BTN_LEFT);
        }
        if ((diff & 2) != 0) {
            WaylandServer.pointer(winId, 0, (mask & 2) != 0 ? 1 : 2, t, x, y, BTN_RIGHT);
        }
        if ((diff & 4) != 0) {
            WaylandServer.pointer(winId, 0, (mask & 4) != 0 ? 1 : 2, t, x, y, BTN_MIDDLE);
        }
        stylusPtrBtns = mask;
    }

    private void sendNativeTabletSample(int winId, int kind, int toolKind, int timeMs,
                                        float extX, float extY, float pressure, float distance,
                                        float tiltRad, float orientRad, int btnMask) {
        DesktopLogic.stylusTiltToDeg(tiltRad, orientRad, stylusTiltBuf);
        GraphicsTabletLogic.adjustTiltForLeftHanded(leftHanded, stylusTiltBuf);
        WaylandServer.tablet(winId, 0, kind, toolKind, timeMs, extX, extY,
            pressure, distance, stylusTiltBuf[0], stylusTiltBuf[1], btnMask);
    }

    private void leaveStylusFallbackPointer(int winId, int t, float x, float y) {
        if (!stylusPtrHovering) return;
        if (winId > 0) {
            syncStylusFallbackButtons(winId, t, 0, x, y);
            WaylandServer.pointer(winId, 0, 4, t, 0f, 0f, 0);
        }
        stylusPtrHovering = false;
    }

    private void endMmbStylus(int t, boolean cancelled) {
        if (!mmbStylusActive) return;
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        mmbStylusActive = false;
        if (winId > 0) {
            WaylandServer.pointer(winId, 0, 2, t, stylusLastExtX, stylusLastExtY, BTN_MIDDLE);
            host.onExternalCursorMoved();
        }
        host.onStylusCanvasActionEnded(cancelled);
    }

    private void cancelStylus(int t) {
        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        if (winId > 0) {
            if (stylusGestureActive) {
                if (stylusGestureNative) {
                    WaylandServer.tablet(winId, 0, TABLET_CANCEL, -1, t,
                        0f, 0f, 0f, 0f, 0f, 0f, 0);
                } else {
                    syncStylusFallbackButtons(winId, t, 0, stylusLastExtX, stylusLastExtY);
                }
            } else if (stylusNativeHovering) {
                WaylandServer.tablet(winId, 0, TABLET_PROX_OUT, -1, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            if (stylusPtrHovering) {
                syncStylusFallbackButtons(winId, t, 0, stylusLastExtX, stylusLastExtY);
            }
        }
        stylusGestureActive = false;
        stylusGestureNative = false;
        stylusNativeHovering = false;
        stylusPtrHovering = false;
        stylusHoverStreamActive = false;
        tapMoved = true;
        stylusPtrBtns = 0;
        stylusWinId = 0;
    }

    private void runStylusProxOut() {
        if (!host.isActivityAlive()) return;
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        long nowMs = SystemClock.uptimeMillis();
        int t = (int) nowMs;
        boolean changed = false;
        if (stylusNativeHovering && !stylusGestureActive) {
            stylusNativeHovering = false;
            if (winId > 0) {
                WaylandServer.tablet(winId, 0, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            changed = true;
        }
        if (stylusPtrHovering && !stylusGestureActive) {
            if (winId > 0) {
                syncStylusFallbackButtons(winId, t, 0, stylusLastExtX, stylusLastExtY);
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
            if (penIndicatorVisible || penIndicatorDown) {
                penIndicatorVisible = false;
                penIndicatorDown = false;
                changed = true;
            }
        }
        if (changed) {
            invalidatePad();
            host.onExternalCursorMoved();
        }
    }

    private void handleLogicStylusDown(long timeMs, int stylusIdx, int toolKind, float padX, float padY) {
        stylusHoverStreamActive = false;
        int winId = host.getActiveWinId();
        if (winId <= 0) return;
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        if (!mapToExternal(padX, padY, extW, extH)) return;
        float extX = tmpExtXY[0];
        float extY = tmpExtXY[1];

        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        if (mmbStylusActive) endMmbStylus(t, true);
        if (stylusGestureActive) cancelStylus(t);

        host.onStylusCanvasActionStarted();

        if (host.isMmbArmed()) {
            if (stylusNativeHovering) {
                stylusNativeHovering = false;
                int prevWin = stylusWinId > 0 ? stylusWinId : winId;
                WaylandServer.tablet(prevWin, 0, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            if (stylusPtrHovering) {
                int prevWin = stylusWinId > 0 ? stylusWinId : winId;
                syncStylusFallbackButtons(prevWin, t, 0, stylusLastExtX, stylusLastExtY);
                stylusPtrHovering = false;
            }
            mmbStylusActive = true;
            stylusWinId = winId;
            stylusToolKind = toolKind;
            stylusLastExtX = extX;
            stylusLastExtY = extY;
            stylusHasPos = true;
            /* When pointer is already locked (Blender Continuous Grab), skip initial kind=0 so C re-anchors on kind=1. */
            if (!host.isGuestPointerLocked()) {
                WaylandServer.pointer(winId, 0, 0, t, extX, extY, 0);
            }
            WaylandServer.pointer(winId, 0, 1, t, extX, extY, BTN_MIDDLE);
            host.onExternalCursorMoved();
            updatePenIndicator(padX, padY, true);
            return;
        }

        tapDownExtX = extX;
        tapDownExtY = extY;
        tapDownTimeMs = timeMs;
        tapMoved = false;
        tapWasPopupOpen = host.hasOpenPopups();
        tapDownImeSeq = host.getImeSeq();

        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean useNative = WaylandServer.hasTablet(winId);
        if (useNative) {
            leaveStylusFallbackPointer(stylusWinId > 0 ? stylusWinId : winId, t, stylusLastExtX, stylusLastExtY);
        } else if (stylusNativeHovering) {
            stylusNativeHovering = false;
            WaylandServer.tablet(stylusWinId > 0 ? stylusWinId : winId, 0, TABLET_PROX_OUT, stylusToolKind, t,
                0f, 0f, 0f, 0f, 0f, 0f, 0);
        }
        stylusGestureActive = true;
        stylusGestureNative = useNative;
        stylusWinId = winId;
        stylusToolKind = toolKind;
        stylusLastExtX = extX;
        stylusLastExtY = extY;
        stylusHasPos = true;

        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
            float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
            float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
            sendNativeTabletSample(winId, TABLET_DOWN, toolKind, t, extX, extY, pressure, 0f, tilt, orient, btnMask);
        } else {
            stylusPtrHovering = true;
            WaylandServer.pointer(winId, 0, 0, t, extX, extY, 0);
            syncStylusFallbackButtons(winId, t, 1 | (btnMask << 1), extX, extY);
        }
        host.onExternalCursorMoved();
        updatePenIndicator(padX, padY, true);
    }

    private void handleLogicStylusMove(long timeMs, int stylusIdx, int toolKind, float padX, float padY) {
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        if (winId <= 0) return;
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        if (!activeRect.valid) recomputeActiveRect();
        if (!activeRect.valid || extW <= 0 || extH <= 0) return;

        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);
        int t = (int) timeMs;
        MotionEvent ev = activeMotionEvent;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        int hist = validIdx ? ev.getHistorySize() : 0;

        if (mmbStylusActive) {
            for (int h = 0; h < hist; h++) {
                if (mapToExternal(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), extW, extH)) {
                    WaylandServer.pointer(winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                        tmpExtXY[0], tmpExtXY[1], 0);
                }
            }
            if (mapToExternal(padX, padY, extW, extH)) {
                WaylandServer.pointer(winId, 0, 0, t, tmpExtXY[0], tmpExtXY[1], 0);
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
            host.onExternalCursorMoved();
            updatePenIndicator(padX, padY, true);
            return;
        }

        if (!stylusGestureActive) return;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        if (stylusGestureNative) {
            for (int h = 0; h < hist; h++) {
                if (mapToExternal(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), extW, extH)) {
                    float hp = GraphicsTabletLogic.sanitizePressure(ev.getHistoricalPressure(stylusIdx, h));
                    float htilt = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h);
                    float horient = ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h);
                    sendNativeTabletSample(winId, TABLET_MOVE, toolKind, (int) ev.getHistoricalEventTime(h),
                        tmpExtXY[0], tmpExtXY[1], hp, 0f, htilt, horient, btnMask);
                }
            }
            if (mapToExternal(padX, padY, extW, extH)) {
                float pressure = GraphicsTabletLogic.sanitizePressure(validIdx ? ev.getPressure(stylusIdx) : 1f);
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, TABLET_MOVE, toolKind, t,
                    tmpExtXY[0], tmpExtXY[1], pressure, 0f, tilt, orient, btnMask);
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
        } else {
            for (int h = 0; h < hist; h++) {
                if (mapToExternal(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), extW, extH)) {
                    WaylandServer.pointer(winId, 0, 0, (int) ev.getHistoricalEventTime(h),
                        tmpExtXY[0], tmpExtXY[1], 0);
                }
            }
            if (mapToExternal(padX, padY, extW, extH)) {
                WaylandServer.pointer(winId, 0, 0, t, tmpExtXY[0], tmpExtXY[1], 0);
                syncStylusFallbackButtons(winId, t, 1 | (btnMask << 1), tmpExtXY[0], tmpExtXY[1]);
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
        }
        if (!tapMoved) {
            float dx = stylusLastExtX - tapDownExtX;
            float dy = stylusLastExtY - tapDownExtY;
            if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
        }
        host.onExternalCursorMoved();
        updatePenIndicator(padX, padY, true);
    }

    private void handleLogicStylusUp(long timeMs, int stylusIdx, int toolKind, float padX, float padY) {
        int winId = stylusWinId > 0 ? stylusWinId : host.getActiveWinId();
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        int t = (int) timeMs;

        if (mmbStylusActive) {
            if (winId > 0 && mapToExternal(padX, padY, extW, extH)) {
                if (tmpExtXY[0] != stylusLastExtX || tmpExtXY[1] != stylusLastExtY) {
                    WaylandServer.pointer(winId, 0, 0, t, tmpExtXY[0], tmpExtXY[1], 0);
                }
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
            endMmbStylus(t, false);
            updatePenIndicator(padX, padY, false);
            View pad = host.getPadView();
            if (pad != null) {
                pad.removeCallbacks(stylusProxOutTask);
                pad.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
            }
            return;
        }

        if (!stylusGestureActive) return;
        float extX = stylusLastExtX;
        float extY = stylusLastExtY;
        if (mapToExternal(padX, padY, extW, extH)) {
            extX = tmpExtXY[0];
            extY = tmpExtXY[1];
            stylusLastExtX = extX;
            stylusLastExtY = extY;
            stylusHasPos = true;
        }
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
        if (winId > 0) {
            if (stylusGestureNative) {
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, TABLET_UP, toolKind, t, extX, extY, 0f, 0f, tilt, orient, btnMask);
            } else {
                WaylandServer.pointer(winId, 0, 0, t, extX, extY, 0);
                syncStylusFallbackButtons(winId, t, btnMask << 1, extX, extY);
            }
            host.onExternalCursorMoved();
        }
        if (!tapMoved) {
            float dx = extX - tapDownExtX;
            float dy = extY - tapDownExtY;
            if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
        }
        stylusGestureActive = false;
        host.onStylusCanvasActionEnded(false);
        updatePenIndicator(padX, padY, false);
        View pad = host.getPadView();
        if (pad != null) {
            pad.removeCallbacks(stylusProxOutTask);
            pad.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
        if (!tapMoved) {
            host.onStylusTapCompleted(tapDownExtX, tapDownExtY, tapDownTimeMs,
                false, tapWasPopupOpen, tapDownImeSeq, timeMs);
        }
    }

    private void handleLogicStylusCancel(long timeMs) {
        stylusHoverStreamActive = false;
        tapMoved = true;
        int t = (int) timeMs;
        if (mmbStylusActive) {
            endMmbStylus(t, true);
            penIndicatorVisible = false;
            penIndicatorDown = false;
            invalidatePad();
            return;
        }
        boolean wasActive = stylusGestureActive;
        cancelStylus(t);
        if (wasActive) {
            host.onStylusCanvasActionEnded(true);
        }
        penIndicatorVisible = false;
        penIndicatorDown = false;
        invalidatePad();
    }

    private void handleLogicStylusHover(long timeMs, int stylusIdx, int toolKind, float padX, float padY) {
        if (mmbStylusActive || stylusGestureActive) return;
        stylusHoverStreamActive = true;
        if (host.isTrackpadGestureEngaged()) return;
        int winId = host.getActiveWinId();
        if (winId <= 0) return;
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        if (!activeRect.valid) recomputeActiveRect();
        if (!activeRect.valid || extW <= 0 || extH <= 0) return;

        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);

        int t = (int) timeMs;
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean useNative = WaylandServer.hasTablet(winId);
        if (useNative) {
            leaveStylusFallbackPointer(stylusWinId > 0 ? stylusWinId : winId, t, stylusLastExtX, stylusLastExtY);
        } else if (stylusNativeHovering) {
            stylusNativeHovering = false;
            WaylandServer.tablet(stylusWinId > 0 ? stylusWinId : winId, 0, TABLET_PROX_OUT, stylusToolKind, t,
                0f, 0f, 0f, 0f, 0f, 0f, 0);
        }
        stylusWinId = winId;
        stylusToolKind = toolKind;

        if (useNative) {
            stylusNativeHovering = true;
            boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();
            int hist = validIdx ? ev.getHistorySize() : 0;
            float distMax = resolveAxisDistanceMax(ev);
            for (int h = 0; h < hist; h++) {
                if (mapToExternal(ev.getHistoricalX(stylusIdx, h), ev.getHistoricalY(stylusIdx, h), extW, extH)) {
                    float hdist = GraphicsTabletLogic.normalizeHoverDistance(
                        ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx, h), distMax);
                    float htilt = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, stylusIdx, h);
                    float horient = ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx, h);
                    sendNativeTabletSample(winId, TABLET_HOVER, toolKind, (int) ev.getHistoricalEventTime(h),
                        tmpExtXY[0], tmpExtXY[1], 0f, hdist, htilt, horient, btnMask);
                }
            }
            if (mapToExternal(padX, padY, extW, extH)) {
                float dist = GraphicsTabletLogic.normalizeHoverDistance(
                    validIdx ? ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx) : 0f, distMax);
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, TABLET_HOVER, toolKind, t,
                    tmpExtXY[0], tmpExtXY[1], 0f, dist, tilt, orient, btnMask);
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
        } else {
            stylusPtrHovering = true;
            if (mapToExternal(padX, padY, extW, extH)) {
                WaylandServer.pointer(winId, 0, 0, t, tmpExtXY[0], tmpExtXY[1], 0);
                syncStylusFallbackButtons(winId, t, btnMask << 1, tmpExtXY[0], tmpExtXY[1]);
                stylusLastExtX = tmpExtXY[0];
                stylusLastExtY = tmpExtXY[1];
                stylusHasPos = true;
            }
        }
        host.onExternalCursorMoved();
        updatePenIndicator(padX, padY, false);
    }

    private void handleLogicStylusHoverExit() {
        stylusHoverStreamActive = false;
        if (mmbStylusActive || stylusGestureActive) return;
        View pad = host.getPadView();
        if (pad != null) {
            pad.removeCallbacks(stylusProxOutTask);
            pad.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    private void handleLogicStylusButton(long timeMs, int stylusIdx, int toolKind,
                                         boolean tipDown, float padX, float padY) {
        if (mmbStylusActive) return;
        if (tipDown && !stylusGestureActive) return;
        int winId = (tipDown && stylusWinId > 0) ? stylusWinId : host.getActiveWinId();
        if (winId <= 0) {
            if (!tipDown && !stylusHoverStreamActive) logic.clearStylusHover(timeMs);
            return;
        }
        int extW = host.getExtDispWidth();
        int extH = host.getExtDispHeight();
        if (!mapToExternal(padX, padY, extW, extH)) {
            if (!tipDown && !stylusHoverStreamActive) logic.clearStylusHover(timeMs);
            return;
        }
        float extX = tmpExtXY[0];
        float extY = tmpExtXY[1];

        View pad = host.getPadView();
        if (pad != null) pad.removeCallbacks(stylusProxOutTask);

        int t = (int) timeMs;
        MotionEvent ev = activeMotionEvent;
        int btnMask = ev != null ? stylusButtonMask(ev) : 0;
        boolean validIdx = ev != null && stylusIdx >= 0 && stylusIdx < ev.getPointerCount();

        if (tipDown) {
            stylusLastExtX = extX;
            stylusLastExtY = extY;
            stylusHasPos = true;
            stylusWinId = winId;
            stylusToolKind = toolKind;
            if (stylusGestureNative) {
                float pressure = validIdx
                    ? GraphicsTabletLogic.sanitizePressure(ev.getPressure(stylusIdx)) : 1f;
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, TABLET_MOVE, toolKind, t, extX, extY, pressure, 0f, tilt, orient, btnMask);
            } else {
                WaylandServer.pointer(winId, 0, 0, t, extX, extY, 0);
                syncStylusFallbackButtons(winId, t, 1 | (btnMask << 1), extX, extY);
            }
        } else {
            boolean useNative = WaylandServer.hasTablet(winId);
            int prevWin = stylusWinId > 0 ? stylusWinId : winId;
            if (useNative) {
                leaveStylusFallbackPointer(prevWin, t, stylusLastExtX, stylusLastExtY);
            } else if (stylusNativeHovering) {
                stylusNativeHovering = false;
                WaylandServer.tablet(prevWin, 0, TABLET_PROX_OUT, stylusToolKind, t,
                    0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            stylusLastExtX = extX;
            stylusLastExtY = extY;
            stylusHasPos = true;
            stylusWinId = winId;
            stylusToolKind = toolKind;
            if (useNative) {
                stylusNativeHovering = true;
                float dist = validIdx
                    ? GraphicsTabletLogic.normalizeHoverDistance(
                        ev.getAxisValue(MotionEvent.AXIS_DISTANCE, stylusIdx), resolveAxisDistanceMax(ev))
                    : 0f;
                float tilt = validIdx ? ev.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx) : 0f;
                float orient = validIdx ? ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, stylusIdx) : 0f;
                sendNativeTabletSample(winId, TABLET_HOVER, toolKind, t, extX, extY, 0f, dist, tilt, orient, btnMask);
            } else {
                stylusPtrHovering = true;
                WaylandServer.pointer(winId, 0, 0, t, extX, extY, 0);
                syncStylusFallbackButtons(winId, t, btnMask << 1, extX, extY);
            }
            if (!stylusHoverStreamActive && btnMask == 0) {
                if (pad != null) {
                    pad.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                } else {
                    logic.clearStylusHover(timeMs);
                }
            }
        }
        host.onExternalCursorMoved();
        updatePenIndicator(padX, padY, tipDown);
    }

    /* ======================== OLED-SAFE ACTIVE-AREA OVERLAY ======================== */

    private boolean isPenLiveForOverlay() {
        return penIndicatorVisible || stylusGestureActive || mmbStylusActive
            || stylusNativeHovering || stylusPtrHovering
            || logic.isStylusDown() || logic.isStylusHovering();
    }

    private String resolveOverlayLabel(int extW, int extH, boolean eraser) {
        int pct = GraphicsTabletLogic.areaScalePercent(areaScale);
        int ver = I18n.version();
        if (extW == cachedLabelExtW && extH == cachedLabelExtH
                && forceProportions == cachedLabelProp
                && pct == cachedLabelScalePct
                && leftHanded == cachedLabelLeftHanded
                && eraser == cachedLabelEraser
                && ver == cachedLabelI18nVer) {
            return cachedLabel;
        }
        String ratioPart;
        if (!forceProportions || extW <= 0 || extH <= 0) {
            ratioPart = I18n.t(S.ext_tablet_full_area);
        } else {
            int g = gcd(extW, extH);
            int rw = extW / g;
            int rh = extH / g;
            if (rw <= 32 && rh <= 32) {
                ratioPart = rw + ":" + rh;
            } else {
                ratioPart = String.format(Locale.US, "%.2f:1", (float) extW / (float) extH);
            }
        }
        String toolPart = I18n.t(eraser ? S.ext_tablet_eraser_short : S.ext_tablet_pen_short);
        StringBuilder sb = new StringBuilder(32);
        sb.append(ratioPart).append(" \u00b7 ").append(pct).append("% \u00b7 ").append(toolPart);
        if (leftHanded) {
            sb.append(" \u00b7 180\u00b0");
        }
        cachedLabel = sb.toString();
        cachedLabelExtW = extW;
        cachedLabelExtH = extH;
        cachedLabelProp = forceProportions;
        cachedLabelScalePct = pct;
        cachedLabelLeftHanded = leftHanded;
        cachedLabelEraser = eraser;
        cachedLabelI18nVer = ver;
        return cachedLabel;
    }

    private static int gcd(int a, int b) {
        a = Math.abs(a);
        b = Math.abs(b);
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1, a);
    }

    void drawOverlay(Canvas canvas, boolean oledDimmed) {
        if (canvas == null || !isTabletActive() || host.getActiveWinId() <= 0) return;
        if (!activeRect.valid) recomputeActiveRect();
        if (!activeRect.valid) return;

        float l = activeRect.left;
        float t = activeRect.top;
        float r = activeRect.right;
        float b = activeRect.bottom;
        float rw = r - l;
        float rh = b - t;
        if (rw < 8f || rh < 8f) return;

        boolean penOnly = isPenOnly();
        boolean penLive = isPenLiveForOverlay();
        boolean eraser = isEraserActive();

        int borderColor;
        int bracketColor;
        if (oledDimmed) {
            borderColor = penOnly ? 0x1E6366F1 : 0x16475569;
            bracketColor = penOnly ? 0x30818CF8 : 0x2464748B;
        } else if (penOnly) {
            borderColor = penLive ? 0x80818CF8 : 0x526366F1;
            bracketColor = penLive ? 0xCCA5B4FC : 0x99818CF8;
        } else {
            borderColor = penLive ? 0x6660A5FA : 0x36475569;
            bracketColor = penLive ? 0xB393C5FD : 0x6E64748B;
        }

        /* 1. Subtle rounded hairline boundary */
        borderPaint.setColor(borderColor);
        drawRectF.set(l, t, r, b);
        float radius = Math.min(4f * density, Math.min(rw, rh) * 0.10f);
        canvas.drawRoundRect(drawRectF, radius, radius, borderPaint);

        /* 2. Crisp corner L-brackets */
        bracketPaint.setColor(bracketColor);
        float arm = Math.min(13f * density, Math.min(rw, rh) * 0.22f);
        /* Top-left */
        canvas.drawLine(l, t + arm, l, t, bracketPaint);
        canvas.drawLine(l, t, l + arm, t, bracketPaint);
        /* Top-right */
        canvas.drawLine(r - arm, t, r, t, bracketPaint);
        canvas.drawLine(r, t, r, t + arm, bracketPaint);
        /* Bottom-left */
        canvas.drawLine(l, b - arm, l, b, bracketPaint);
        canvas.drawLine(l, b, l + arm, b, bracketPaint);
        /* Bottom-right */
        canvas.drawLine(r - arm, b, r, b, bracketPaint);
        canvas.drawLine(r, b, r, b - arm, bracketPaint);

        /* 3. Tiny dim corner status label (hidden in OLED dim mode to prevent static burn-in) */
        if (!oledDimmed && rw >= 96f * density && rh >= 36f * density) {
            String label = resolveOverlayLabel(host.getExtDispWidth(), host.getExtDispHeight(), eraser);
            if (!label.isEmpty()) {
                int labelColor;
                if (eraser) {
                    labelColor = penLive ? 0xAAFB923C : 0x77FBBF24;
                } else if (penOnly) {
                    labelColor = penLive ? 0xB0C7D2FE : 0x80A5B4FC;
                } else {
                    labelColor = penLive ? 0x99BFDBFE : 0x6694A3B8;
                }
                labelPaint.setColor(labelColor);
                float tx = l + 10f * density;
                float ty = t + 16f * density;
                canvas.drawText(label, tx, ty, labelPaint);
            }
        }

        /* 4. Faint mapped pen coordinate ring ONLY while pen is hovering or down */
        if (penIndicatorVisible) {
            int ringColor;
            if (oledDimmed) {
                ringColor = eraser ? 0x28FBBF24 : 0x2493C5FD;
            } else if (eraser) {
                ringColor = penIndicatorDown ? 0x99FBBF24 : 0x66FBBF24;
            } else if (penOnly) {
                ringColor = penIndicatorDown ? 0x99A5B4FC : 0x66818CF8;
            } else {
                ringColor = penIndicatorDown ? 0x8893C5FD : 0x5560A5FA;
            }
            ringPaint.setColor(ringColor);
            float rad = (penIndicatorDown ? 3.8f : 5.5f) * density;
            canvas.drawCircle(penIndicatorPadX, penIndicatorPadY, rad, ringPaint);
            if (penIndicatorDown && !oledDimmed) {
                dotPaint.setColor(eraser ? 0x66FBBF24 : 0x5593C5FD);
                canvas.drawCircle(penIndicatorPadX, penIndicatorPadY, 1.5f * density, dotPaint);
            }
        }
    }
}
