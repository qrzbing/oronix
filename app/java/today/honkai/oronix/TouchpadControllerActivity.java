package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-black OLED phone controller Activity for external display projection mode.
 * Hosts a full-bleed relative trackpad, physical mouse pointer capture & proportional fallback,
 * horizontal modifier/MMB bar (Shift/Ctrl/Alt/Super/MMB + Esc/Undo/Redo), Wayland IME bridge,
 * inline live GPU/FPS HUD, interactive OLED dim mode, and bottom window switcher dock.
 */
public final class TouchpadControllerActivity extends Activity
    implements WaylandImeHost, WaylandKeyHost, ExternalDisplayController.TouchpadHostCallback {

    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int GESTURE_PHASE_BEGIN = 0;
    private static final int GESTURE_PHASE_UPDATE = 1;
    private static final int GESTURE_PHASE_END = 2;
    private static final int GESTURE_PHASE_CANCEL = 3;
    private static final long MOUSE_NAV_SYNTH_SUPPRESS_MS = 500L;
    private static final long CAPTURE_TIMEOUT_MS = 300L;
    private static final long HUD_POLL_INTERVAL_MS = 500L;
    private static final long DOUBLE_BACK_EXIT_MS = 2000L;
    private static final float[] DEFAULT_TP_CAPTURE_SCALE = new float[] { 1.0f, 1.0f };

    private static final int COLOR_BG_OLED = 0xFF000000;
    private static final int COLOR_HAIRLINE = 0xFF1A1F28;
    private static final int COLOR_BTN_OFF = 0xFF161A22;
    private static final int COLOR_BTN_STROKE = 0xFF2B3140;
    private static final int COLOR_BTN_PRESSED = 0xFF2C3444;
    private static final int COLOR_BTN_ONESHOT = 0xCC2563EB;
    private static final int COLOR_BTN_HOLDING = 0xE61D4ED8;
    private static final int COLOR_BTN_LOCKED = 0xE6D97706;
    private static final int COLOR_STROKE_ONESHOT = 0xCC93C5FD;
    private static final int COLOR_STROKE_LOCKED = 0xFFFDE68A;
    private static final int COLOR_DOT_GPU_FAST = 0xFF4ADE80;
    private static final int COLOR_DOT_GPU_WARN = 0xFFFBBF24;
    private static final int COLOR_DOT_SHM = 0xFF94A3B8;

    private static final int[] BAR_SLOT_ORDER = {
        ModifierRailLogic.SLOT_SHIFT,
        ModifierRailLogic.SLOT_CTRL,
        ModifierRailLogic.SLOT_ALT,
        ModifierRailLogic.SLOT_SUPER,
        ModifierRailLogic.SLOT_MMB
    };

    private final class DimWakeLinearLayout extends LinearLayout {
        private boolean wakingTap = false;
        private boolean swallowingInvalid = false;

        DimWakeLinearLayout(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_CANCEL) {
                wakingTap = false;
                swallowingInvalid = false;
                return oledDimmed;
            }
            if (!oledDimmed) {
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                    wakingTap = false;
                    swallowingInvalid = false;
                }
                return false;
            }
            if (action == MotionEvent.ACTION_DOWN) {
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)
                        || (!hasStylusPointer(ev) && stylusController != null
                            && stylusController.isStylusNear(ev.getEventTime()))) {
                    swallowingInvalid = true;
                    wakingTap = false;
                } else {
                    swallowingInvalid = false;
                    wakingTap = true;
                }
            }
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (swallowingInvalid) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    swallowingInvalid = false;
                }
                return true;
            }
            if (!oledDimmed && !wakingTap) return false;
            if (action == MotionEvent.ACTION_UP) {
                boolean shouldWake = wakingTap && oledDimmed && !isCanceledEvent(ev);
                wakingTap = false;
                if (shouldWake) {
                    oledDimmed = false;
                    applyOledDimState();
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                wakingTap = false;
                return true;
            }
            return true;
        }
    }

    private final class DockCapsuleLayout extends FrameLayout {
        private boolean wakingTap = false;
        private boolean swallowingInvalid = false;

        DockCapsuleLayout(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)
                        || (!hasStylusPointer(ev) && stylusController != null
                            && stylusController.isStylusNear(ev.getEventTime()))) {
                    swallowingInvalid = true;
                    wakingTap = false;
                    return true;
                }
                swallowingInvalid = false;
                if (oledDimmed) {
                    wakingTap = true;
                    return true;
                }
                wakingTap = false;
                return false;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                swallowingInvalid = false;
                wakingTap = false;
                return oledDimmed;
            }
            if (swallowingInvalid) {
                if (action == MotionEvent.ACTION_UP) {
                    swallowingInvalid = false;
                }
                return true;
            }
            return oledDimmed || wakingTap;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (swallowingInvalid) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    swallowingInvalid = false;
                }
                return true;
            }
            if (oledDimmed || wakingTap) {
                if (action == MotionEvent.ACTION_UP) {
                    boolean shouldWake = wakingTap && oledDimmed && !isCanceledEvent(ev);
                    wakingTap = false;
                    if (shouldWake) {
                        oledDimmed = false;
                        applyOledDimState();
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    wakingTap = false;
                    return true;
                }
                return true;
            }
            /* Always consume touches inside the capsule so gaps never leak to trackpadView. */
            return true;
        }
    }

    private final class TrackpadView extends View {
        TrackpadView(Context ctx) {
            super(ctx);
            setWillNotDraw(false);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (stylusController != null) {
                stylusController.recomputeActiveRect();
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (stylusController != null) {
                stylusController.drawOverlay(canvas, oledDimmed);
            }
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return ime.isTextEditor();
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            return ime.createInputConnection(this, outAttrs);
        }

        @Override
        public void onPointerCaptureChange(boolean hasCapture) {
            super.onPointerCaptureChange(hasCapture);
            handlePointerCaptureChange(hasCapture);
        }
    }

    private LinearLayout root;
    private DimWakeLinearLayout topBar;
    private TextView titleTv;
    private TextView metricsTv;
    private LinearLayout hudPill;
    private GradientDrawable hudDotBg;
    private TextView hudLabelTv;
    private TextView capturePill;
    private TextView tabletPill;
    private ImageButton audioBtn;
    private boolean audioBtnSwallowingInvalid = false;
    private ImageButton dimBtn;
    private ImageButton kbdBtn;
    private TextView exitBtn;

    private DimWakeLinearLayout modBarWrap;
    private LinearLayout modBar;
    private View modBarDivider;
    private TextView unlockBtn;
    private final TextView[] slotBtns = new TextView[ModifierRailLogic.SLOT_COUNT];
    private final boolean[] slotTouchDown = new boolean[ModifierRailLogic.SLOT_COUNT];
    private final Runnable[] slotLongPressTasks = new Runnable[ModifierRailLogic.SLOT_COUNT];
    private TextView escBtn;
    private TextView undoBtn;
    private TextView redoBtn;
    private boolean escTouchDown = false;
    private boolean undoTouchDown = false;
    private boolean redoTouchDown = false;
    private Runnable undoLongPressTask;

    private TrackpadView trackpadView;
    private LinearLayout emptyOverlay;
    private DockCapsuleLayout dockCapsule;
    private LinearLayout dockContainer;
    private LinearLayout dockLauncherTile;
    private View dockLauncherDivider;
    private FrameLayout dockScrollHost;
    private HorizontalScrollView dockHScroll;
    private ScrollView dockVScroll;
    private LinearLayout dockItems;
    private PopupWindow activeDockMenu;
    private PopupWindow activeAudioMenu;
    private FrameLayout activeAudioMenuCard;
    private LinearLayout activeAudioMenuContent;
    private String lastAudioMenuSig;
    private int activeAudioMenuWidth = 0;
    private int activeAudioMenuX = 0;
    private int activeAudioMenuAnchorY = 0;
    private int activeAudioMenuMaxH = 0;
    private TouchpadStartMenu startMenu;
    private String dockPos = ExternalDisplayLogic.DEFAULT_DOCK_POS;
    private boolean dockLayoutInitialized = false;
    private int lastScrolledActiveWinId = 0;

    private static final class PendingStartLaunch {
        final String instId;
        final AppCatalog.LinuxApp app;
        final long launchedAtMs;

        PendingStartLaunch(String instId, AppCatalog.LinuxApp app, long launchedAtMs) {
            this.instId = instId;
            this.app = app;
            this.launchedAtMs = launchedAtMs;
        }
    }

    private final SparseArray<PendingStartLaunch> pendingStartLaunches = new SparseArray<>();

    private ModifierRailLogic railLogic;
    private WaylandKeyboardController keyboard;
    private WaylandImeController ime;
    private TrackpadLogic trackpad;
    private ExternalStylusController stylusController;

    private int activeWinId = 0;
    private String activeTitle = "";
    private boolean resumed = false;
    private boolean isLandscape = false;
    private boolean imeVisible = false;
    private boolean imeBtnActive = false;
    private boolean oledDimmed = false;
    private boolean attachedToController = false;
    private String lastObservedHwKbdMode = ExternalDisplayLogic.DEFAULT_HW_KBD_MODE;
    private Object backCb;
    private long lastBackExitMs = 0L;

    /* Live inline HUD state */
    private final HudLogic.Tracker hudTracker = new HudLogic.Tracker();
    private boolean hudAcquired = false;
    private boolean hudPolling = false;
    private String lastHudText = null;
    private int lastHudTone = -1;
    private final Runnable hudPollTask = this::onHudPollTick;

    /* Physical mouse & pointer capture state */
    private boolean mouseSeen = false;
    private boolean pointerCaptureActive = false;
    private boolean guestPointerLocked = false;
    private boolean mouseCapturePaused = false;
    private boolean captureUnavailable = false;
    private boolean captureRequestPending = false;
    private boolean restoreCaptureOnResume = false;
    private boolean restoreCaptureOnStartMenuClose = false;
    private boolean swallowRecaptureUp = false;
    private int lastMouseButtons = 0;
    private long lastMouseBackMs = 0L;
    private long lastMouseFwdMs = 0L;
    private boolean canvasMouseActionActive = false;
    private boolean canvasTouchActionActive = false;
    private boolean canvasStylusActionActive = false;
    private boolean capturedTpValid = false;
    private int capturedTpDeviceId = -1;
    private float capturedTpX = 0f, capturedTpY = 0f;
    private final SparseArray<float[]> capturedTpScales = new SparseArray<>();
    private final Runnable captureTimeoutTask = this::onCaptureRequestTimeout;

    /* Finger / stylus TrackpadLogic active pointer & palm-filter state */
    private final int[] activePadPids = new int[TrackpadLogic.MAX_POINTERS];
    private int activePadCount = 0;
    private final int[] suppressedPadPids = new int[TrackpadLogic.MAX_POINTERS * 2];
    private int suppressedPadCount = 0;
    private long tapDownTime = 0L;
    private boolean tapWasPopupOpen = false;
    private int tapDownImeSeq = 0;
    private final float[] tmpCursorXY = new float[2];

    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {
            clearMatchedPendingStartLaunches(instanceId, appId);
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
        @Override public void onWindowClosed(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
    };

    private final Runnable linuxStateListener = () -> {
        if (!isFinishing() && !isDestroyed() && startMenu != null && startMenu.isShowing()) {
            startMenu.onInstanceStateChanged();
        }
    };

    private final LinuxService.LaunchListener startMenuLaunchListener = new LinuxService.LaunchListener() {
        @Override
        public void onAppExited(int token, int exitCode, String tail) {
            PendingStartLaunch psl = pendingStartLaunches.get(token);
            if (psl == null) return;
            pendingStartLaunches.remove(token);
            if (isFinishing() || isDestroyed()) return;
            if (exitCode == 0) {
                WaylandServer.activateExistingWindow(TouchpadControllerActivity.this,
                    psl.instId, psl.app.key, psl.app.wmClass, psl.app.execBase);
                return;
            }
            String msg;
            if (exitCode == 137) {
                ReliabilityMonitor.Incident inc = ReliabilityMonitor.findRecentIncident(psl.instId, 10_000L);
                msg = inc != null
                    ? I18n.t(S.rel_launch_sigkill_summary, ReliabilityUi.verdictTitle(inc.diagnosis, inc.appExitHint))
                    : I18n.t(S.launch_exited_early, exitCode);
            } else {
                msg = I18n.t(S.launch_exited_early, exitCode);
            }
            Toast.makeText(TouchpadControllerActivity.this, psl.app.name + ": " + msg, Toast.LENGTH_LONG).show();
        }

        @Override
        public void onLaunchError(int token, String error) {
            PendingStartLaunch psl = pendingStartLaunches.get(token);
            if (psl == null) return;
            pendingStartLaunches.remove(token);
            if (isFinishing() || isDestroyed()) return;
            if (error != null && !error.isEmpty()) {
                Toast.makeText(TouchpadControllerActivity.this, error, Toast.LENGTH_LONG).show();
            }
        }
    };

    private final ExternalDisplayController.ExternalDisplayListener extSettingsListener =
        new ExternalDisplayController.ExternalDisplayListener() {
            @Override
            public void onExternalStateChanged() {
                if (isFinishing() || isDestroyed()) return;
                String curMode = Distro.getExtHwKbdMode(TouchpadControllerActivity.this);
                if (!curMode.equals(lastObservedHwKbdMode)) {
                    lastObservedHwKbdMode = curMode;
                    if (ime != null) ime.syncHardwareKeyboardPolicy();
                }
                if (stylusController != null) {
                    stylusController.syncSettings();
                }
            }
        };

    private final AudioOutputController.AudioOutputListener audioOutputListener = () -> {
        if (isFinishing() || isDestroyed()) return;
        syncAudioButton();
        refreshAudioMenuIfShowing();
    };

    private final ModifierRailLogic.Listener railListener = new ModifierRailLogic.Listener() {
        @Override
        public void onVirtualModifiersChanged(int mask) {
            if (activeWinId > 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
        }

        @Override
        public void onEscRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_ESC, 0);
        }

        @Override
        public void onUndoRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z, ModifierRailLogic.MOD_CTRL);
        }

        @Override
        public void onRedoRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z,
                ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_SHIFT);
        }

        @Override
        public void onUnlockRequested() {
            escapePointerConstraint(SystemClock.uptimeMillis(), true);
        }

        @Override
        public void onHapticLock() {
            if (trackpadView != null) {
                trackpadView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
        }

        @Override
        public void onVisualStateChanged() {
            syncModifierBarVisuals();
        }
    };

    private final TrackpadLogic.Sink trackpadSink = new TrackpadLogic.Sink() {
        @Override
        public void onActionStarted(boolean isMmb) {
            beginCanvasTouchAction();
        }

        @Override
        public void onActionEnded(boolean isMmb, boolean cancelled) {
            finishCanvasTouchAction(cancelled);
        }

        @Override
        public void onMoveDelta(float dxLog, float dyLog, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerMoveDelta(activeWinId, (int) timeMs, dxLog, dyLog);
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }

        @Override
        public void onButton(int button, boolean pressed, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerButtonAtCursor(activeWinId, (int) timeMs, button, pressed);
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }

        @Override
        public void onSingleLeftTapCompleted(long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.getSoftCursorPos(activeWinId, tmpCursorXY);
            if (tmpCursorXY[0] >= 0f && tmpCursorXY[1] >= 0f) {
                ime.maybeReshowImeAfterTap(0, tmpCursorXY[0], tmpCursorXY[1], tapDownTime,
                    false, tapWasPopupOpen, tapDownImeSeq, timeMs);
            }
        }

        @Override
        public void onScroll(float vDeltaLog, float hDeltaLog, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerAxisAtCursor(activeWinId, (int) timeMs, vDeltaLog, hDeltaLog, AXIS_FINGER);
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }

        @Override
        public void onScrollStop(int axesMask, long timeMs) {
            if (activeWinId <= 0 || axesMask == 0) return;
            WaylandServer.pointerAxisAtCursor(activeWinId, (int) timeMs, 0f, 0f, AXIS_STOP | (axesMask << 2));
        }

        @Override
        public void onPinchBegin(long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }

        @Override
        public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, WaylandServer.PTR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                (int) timeMs, 2, dxLog, dyLog, scale, rotationDeg);
        }

        @Override
        public void onPinchEnd(boolean cancelled, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, WaylandServer.PTR_GESTURE_PINCH,
                cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }

        @Override
        public void onPinchWheelSteps(int discreteSteps, long timeMs) {
            if (activeWinId <= 0 || discreteSteps == 0) return;
            WaylandServer.pointerCtrlWheelAtCursor(activeWinId, (int) timeMs, discreteSteps);
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }
    };

    private final ExternalStylusController.Host stylusHost = new ExternalStylusController.Host() {
        @Override public Activity getActivity() { return TouchpadControllerActivity.this; }
        @Override public View getPadView() { return trackpadView; }
        @Override public int getActiveWinId() { return activeWinId; }
        @Override public int getExtDispWidth() { return ExternalDisplayController.getInstance().externalDispWidth(); }
        @Override public int getExtDispHeight() { return ExternalDisplayController.getInstance().externalDispHeight(); }
        @Override public String getDockPos() { return dockPos; }
        @Override public int getDockClearancePx() { return computeDockClearancePx(); }
        @Override public boolean isDockLayoutVisible() {
            return dockCapsule != null && dockCapsule.getVisibility() == View.VISIBLE;
        }
        @Override public boolean isMmbArmed() { return railLogic != null && railLogic.isMmbActive(); }
        @Override public boolean isGuestPointerLocked() { return guestPointerLocked; }
        @Override public boolean isTrackpadGestureEngaged() { return trackpad != null && trackpad.isGestureEngaged(); }
        @Override public boolean hasOpenPopups() { return TouchpadControllerActivity.this.hasOpenPopups(); }
        @Override public int getImeSeq() { return ime != null ? ime.getImeSeq() : 0; }
        @Override public boolean hasWindowFocus() { return TouchpadControllerActivity.this.hasWindowFocus(); }
        @Override public boolean isActivityAlive() { return !isFinishing() && !isDestroyed(); }

        @Override public void onStylusCanvasActionStarted() { beginCanvasStylusAction(); }
        @Override public void onStylusCanvasActionEnded(boolean cancelled) { finishCanvasStylusAction(cancelled); }

        @Override
        public void onStylusTapCompleted(float extX, float extY, long downTimeMs, boolean moved,
                                         boolean wasPopupOpen, int downImeSeq, long upTimeMs) {
            if (activeWinId <= 0 || ime == null) return;
            ime.maybeReshowImeAfterTap(0, extX, extY, downTimeMs, moved, wasPopupOpen, downImeSeq, upTimeMs);
        }

        @Override
        public void onFingerDownFromLogic(long timeMs, int pid, float screenRawX, float screenRawY) {
            if (activeWinId <= 0 || trackpad == null) return;
            if (!trackpad.isActive()) {
                tapDownTime = timeMs;
                tapWasPopupOpen = hasOpenPopups();
                tapDownImeSeq = ime.getImeSeq();
                trackpad.setTwoFingerOnly(stylusController != null && stylusController.isPenOnly());
                trackpad.setPinchMode(resolveTrackpadPinchMode(activeWinId));
            }
            trackpad.onFingerDown(pid, screenRawX, screenRawY, timeMs, railLogic.isMmbActive());
        }

        @Override
        public void onFingerMotionFromLogic(long timeMs, int pid, float screenRawX, float screenRawY) {
            if (activeWinId <= 0 || trackpad == null) return;
            trackpad.onFingerMotion(pid, screenRawX, screenRawY, timeMs);
        }

        @Override
        public void onFingerUpFromLogic(long timeMs, int pid) {
            if (trackpad == null) return;
            trackpad.onFingerUp(pid, timeMs);
        }

        @Override
        public void onFingerFrameFromLogic(long timeMs) {
            if (trackpad == null) return;
            trackpad.onFrame(timeMs);
        }

        @Override
        public void onFingerCancelFromLogic(long timeMs) {
            cancelActiveTrackpadGesture(timeMs);
        }

        @Override
        public void onCancelActiveTrackpad(long timeMs) {
            cancelActiveTrackpadGesture(timeMs);
        }

        @Override
        public void onTabletUiStateChanged() {
            if (trackpad != null && stylusController != null) {
                trackpad.setTwoFingerOnly(stylusController.isPenOnly());
            }
            syncTabletPill();
            updateDockVisibility();
            if (stylusController != null) {
                stylusController.recomputeActiveRect();
            }
            if (trackpadView != null) {
                trackpadView.invalidate();
            }
        }

        @Override
        public void onExternalCursorMoved() {
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        configureWindow();

        isLandscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        oledDimmed = Distro.isExtOledDimEnabled(this);
        dockPos = Distro.getExtDockPos(this);
        lastObservedHwKbdMode = Distro.getExtHwKbdMode(this);

        railLogic = new ModifierRailLogic(railListener);
        railLogic.setEnabled(true);
        keyboard = new WaylandKeyboardController(this, railLogic);
        ime = new WaylandImeController(this);
        trackpad = new TrackpadLogic(trackpadSink);

        ViewConfiguration vc = ViewConfiguration.get(this);
        int slop = vc.getScaledTouchSlop();
        int kbdSlop = Math.max(slop * 2, dp(14));
        long longPressTimeoutMs = Math.max(250L, ViewConfiguration.getLongPressTimeout());
        ime.initViewConfiguration(kbdSlop * kbdSlop, longPressTimeoutMs);

        for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
            final int slot = s;
            slotLongPressTasks[s] = () -> {
                if (slotTouchDown[slot]) railLogic.onSlotLongPress(slot);
            };
        }
        undoLongPressTask = () -> {
            if (undoTouchDown) railLogic.onUndoLongPress();
        };

        buildUi();
        setContentView(root);
        installWindowInsets();
        syncTrackpadSettings();
        stylusController = new ExternalStylusController(stylusHost);

        attachedToController = ExternalDisplayController.getInstance().attachController(this, this);
        if (!attachedToController) {
            finish();
            return;
        }

        WaylandServer.addWindowListener(winListener);
        LinuxService.addLaunchListener(startMenuLaunchListener);
        registerBackCallback();
        syncModifierBarVisuals();
        syncCaptureChip();
        syncTabletPill();
        syncAudioButton();
        syncKbdButton();
        applyOledDimState();
        refreshWindowDock();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!isFinishing() && !isDestroyed()) {
            refreshWindowDock();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        WaylandServer.setForeground(this, true);
        syncTrackpadSettings();
        ExternalDisplayController ext = ExternalDisplayController.getInstance();
        ext.onControllerResumed(this);
        ext.addListener(extSettingsListener);
        AudioOutputController.getInstance().addListener(this, audioOutputListener);
        syncAudioButton();
        LinuxService.addStateListener(linuxStateListener);
        if (activeWinId > 0) {
            WaylandServer.setSoftCursor(activeWinId, true);
            if (hasWindowFocus()) WaylandServer.setFocus(activeWinId, true);
        }
        String curHwKbd = Distro.getExtHwKbdMode(this);
        boolean hwKbdChanged = !curHwKbd.equals(lastObservedHwKbdMode);
        lastObservedHwKbdMode = curHwKbd;
        ime.onResume();
        if (hwKbdChanged) ime.syncHardwareKeyboardPolicy();
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        applyDockPosition(Distro.getExtDockPos(this), false);
        if (stylusController != null) stylusController.onResume();
        syncHudState(false);
        applyOledDimState();
        refreshWindowDock();
        if (hasWindowFocus()) {
            syncGamepadFocus(true);
            WaylandServer.syncClipboardFromAndroid(this);
            int mask = railLogic.getActiveVirtualModMask();
            if (mask != 0 && activeWinId > 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            if ((guestPointerLocked || restoreCaptureOnResume) && !mouseCapturePaused && !captureUnavailable) {
                restoreCaptureOnResume = false;
                maybeRequestMouseCapture(false);
            }
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        dismissDockMenu();
        dismissAudioMenu();
        dismissStartMenu();
        LinuxService.removeStateListener(linuxStateListener);
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        ExternalDisplayController.getInstance().removeListener(extSettingsListener);
        restoreDefaultBrightness();
        keyboard.resetEscapeState();
        cancelModifierTimers();
        railLogic.resetAll(false);
        long nowMs = SystemClock.uptimeMillis();
        int now = (int) nowMs;
        syncMouseButtons(0, now, true);
        if (stylusController != null) stylusController.onPause(nowMs);
        cancelActiveTrackpadGesture(now);
        if (pointerCaptureActive && !mouseCapturePaused) {
            restoreCaptureOnResume = true;
        }
        releasePointerCaptureLocally();
        syncGamepadFocus(false);
        if (activeWinId > 0) WaylandServer.setFocus(activeWinId, false);
        ime.onPause();
        syncHudState(false);
        lastBackExitMs = 0L;
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        syncGamepadFocus(hasFocus);
        if (hasFocus) {
            WaylandServer.syncClipboardFromAndroid(this);
            if (activeWinId > 0) {
                WaylandServer.setFocus(activeWinId, true);
                int mask = railLogic.getActiveVirtualModMask();
                if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            }
            if ((guestPointerLocked || restoreCaptureOnResume) && !mouseCapturePaused && !captureUnavailable) {
                restoreCaptureOnResume = false;
                maybeRequestMouseCapture(false);
            }
            if (trackpadView != null) {
                trackpadView.post(() -> {
                    if (!hasWindowFocus()) return;
                    WaylandServer.syncClipboardFromAndroid(this);
                    ime.onWindowFocusGainedPost();
                });
            }
        } else {
            keyboard.resetEscapeState();
            cancelModifierTimers();
            railLogic.onFocusLost();
            long nowMs = SystemClock.uptimeMillis();
            int now = (int) nowMs;
            syncMouseButtons(0, now, true);
            if (stylusController != null) stylusController.onWindowFocusLost(nowMs);
            cancelActiveTrackpadGesture(now);
            if (pointerCaptureActive && !mouseCapturePaused) {
                restoreCaptureOnResume = true;
            }
            releasePointerCaptureLocally();
            if (activeWinId > 0) WaylandServer.setFocus(activeWinId, false);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        dismissDockMenu();
        dismissAudioMenu();
        isLandscape = newConfig != null && newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        syncTopBarDensity();
        syncTrackpadSettings();
        syncTabletPill();
        updateDockVisibility();
        if (startMenu != null && startMenu.isShowing()) startMenu.onConfigurationChanged();
        ime.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        dismissDockMenu();
        dismissAudioMenu();
        dismissStartMenu();
        pendingStartLaunches.clear();
        restoreCaptureOnResume = false;
        restoreCaptureOnStartMenuClose = false;
        LinuxService.removeStateListener(linuxStateListener);
        LinuxService.removeLaunchListener(startMenuLaunchListener);
        AudioOutputController.getInstance().removeListener(audioOutputListener);
        ExternalDisplayController.getInstance().removeListener(extSettingsListener);
        restoreDefaultBrightness();
        WaylandServer.removeWindowListener(winListener);
        unregisterBackCallback();
        if (keyboard != null) keyboard.resetEscapeState();
        cancelModifierTimers();
        if (railLogic != null) railLogic.resetAll(false);
        long nowMs = SystemClock.uptimeMillis();
        int now = (int) nowMs;
        if (stylusController != null) stylusController.onDestroy(nowMs);
        cancelActiveTrackpadGesture(now);
        releasePointerCaptureLocally();
        capturedTpScales.clear();
        if (ime != null) ime.onDestroy();
        syncGamepadFocus(false);
        syncHudState(false);
        if (attachedToController) {
            ExternalDisplayController.getInstance().onControllerDestroyed(this, isFinishing());
            attachedToController = false;
        }
        super.onDestroy();
    }

    private boolean syncGamepadFocus(boolean hasFocus) {
        if (hasFocus && resumed && !isStartMenuOpen() && activeWinId > 0
                && !isFinishing() && !isDestroyed()) {
            String instId = WaylandServer.resolveInstanceIdForWindow(activeWinId);
            if (instId != null && !instId.isEmpty()) {
                GamepadServer.setFocusedInstance(instId, activeWinId);
                return true;
            }
        }
        if (activeWinId > 0) {
            GamepadServer.clearFocusedWindow(activeWinId);
        }
        return false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (isStartMenuOpen()) {
            if (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ESCAPE
                    && ev.getAction() == KeyEvent.ACTION_DOWN) {
                dismissStartMenu();
                return true;
            }
            return super.dispatchKeyEvent(ev);
        }
        if (GamepadServer.dispatchKeyEvent(ev)) return true;
        return (keyboard != null && keyboard.dispatchKeyEvent(ev)) || super.dispatchKeyEvent(ev);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (!isStartMenuOpen() && GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        return super.dispatchGenericMotionEvent(ev);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        handleBackAction();
    }

    /* ======================== WINDOW & LAYOUT ======================== */

    @SuppressWarnings("deprecation")
    private void configureWindow() {
        Window w = getWindow();
        if (w == null) return;
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        w.setStatusBarColor(COLOR_BG_OLED);
        w.setNavigationBarColor(COLOR_BG_OLED);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            w.setAttributes(lp);
            w.getDecorView().post(() -> {
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    int lightMask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(0, lightMask);
                }
            });
        } else if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
    }

    @SuppressWarnings("deprecation")
    private void installWindowInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                boolean imeVis = insets.isVisible(WindowInsets.Type.ime());
                imeVisible = imeVis;
                ime.onImeInsetsChanged(imeVis);
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
                updateDockVisibility();
                ime.syncManualImeButton();
                return WindowInsets.CONSUMED;
            });
            root.requestApplyInsets();
        } else {
            root.setFitsSystemWindows(true);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                WindowInsets out = v.onApplyWindowInsets(insets);
                boolean imeVis = insets.getSystemWindowInsetBottom() > dp(120);
                if (imeVisible != imeVis) {
                    imeVisible = imeVis;
                    ime.onImeInsetsChanged(imeVis);
                    updateDockVisibility();
                    ime.syncManualImeButton();
                }
                return out;
            });
        }
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG_OLED);
        root.setMotionEventSplittingEnabled(true);

        /* --- 1. Top Bar --- */
        topBar = new DimWakeLinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(COLOR_BG_OLED);
        topBar.setMinimumHeight(dp(44));
        topBar.setPadding(dp(10), dp(4), dp(8), dp(4));
        topBar.setFocusable(false);
        topBar.setFocusableInTouchMode(false);

        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setFocusable(false);
        infoCol.setFocusableInTouchMode(false);

        titleTv = new TextView(this);
        titleTv.setText(I18n.t(S.ext_no_window_short));
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleTv.setIncludeFontPadding(false);
        titleTv.setFocusable(false);
        infoCol.addView(titleTv);

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setFocusable(false);
        LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrlp.topMargin = dp(2);

        metricsTv = new TextView(this);
        metricsTv.setText(ExternalDisplayController.getInstance().connectedDisplayLabel());
        metricsTv.setTextColor(0xFF9CA3AF);
        metricsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        metricsTv.setSingleLine(true);
        metricsTv.setEllipsize(TextUtils.TruncateAt.END);
        metricsTv.setIncludeFontPadding(false);
        metricsTv.setFocusable(false);
        metaRow.addView(metricsTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hudPill = buildInlineHudPill();
        hudPill.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMarginStart(dp(6));
        metaRow.addView(hudPill, hlp);

        infoCol.addView(metaRow, mrlp);
        LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        iclp.setMarginEnd(dp(6));
        topBar.addView(infoCol, iclp);

        capturePill = buildTopPill("", 0xFF1A2233, 0xFF60A5FA, 0xFFDBEAFE);
        capturePill.setVisibility(View.GONE);
        capturePill.setOnClickListener(v -> {
            if (pointerCaptureActive || guestPointerLocked) {
                escapePointerConstraint(SystemClock.uptimeMillis(), true);
            } else {
                maybeRequestMouseCapture(true);
            }
        });
        LinearLayout.LayoutParams cplp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        cplp.setMarginEnd(dp(4));
        topBar.addView(capturePill, cplp);

        tabletPill = buildTopPill("", 0xFF161D2C, 0xFF475569, 0xFFCBD5E1);
        tabletPill.setVisibility(View.GONE);
        tabletPill.setOnClickListener(v -> handleTabletPillClick());
        tabletPill.setOnLongClickListener(v -> {
            openExternalDisplaySettings();
            return true;
        });
        LinearLayout.LayoutParams tplp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        tplp.setMarginEnd(dp(4));
        topBar.addView(tabletPill, tplp);

        audioBtn = buildTopIconButton(R.drawable.ic_audio, I18n.t(S.audio_menu_title));
        audioBtn.setOnTouchListener((v, ev) -> handleAudioBtnTouch(v, ev));
        audioBtn.setOnClickListener(v -> toggleAudioMenu());
        audioBtn.setOnLongClickListener(v -> {
            dismissAudioMenu();
            openAudioOutputSettings();
            return true;
        });
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(dp(34), dp(34));
        ablp.setMarginEnd(dp(4));
        topBar.addView(audioBtn, ablp);

        dimBtn = buildTopIconButton(R.drawable.ic_dim, I18n.t(S.ext_dim_on));
        dimBtn.setOnClickListener(v -> {
            oledDimmed = !oledDimmed;
            applyOledDimState();
        });
        LinearLayout.LayoutParams dblp = new LinearLayout.LayoutParams(dp(34), dp(34));
        dblp.setMarginEnd(dp(4));
        topBar.addView(dimBtn, dblp);

        kbdBtn = buildTopIconButton(R.drawable.ic_keyboard, I18n.t(S.wayland_ime_show));
        kbdBtn.setOnClickListener(v -> ime.toggleManualIme());
        LinearLayout.LayoutParams kblp = new LinearLayout.LayoutParams(dp(34), dp(34));
        kblp.setMarginEnd(dp(4));
        topBar.addView(kbdBtn, kblp);

        exitBtn = buildTopPill(I18n.t(S.ext_exit_phone), 0xFF28171B, 0xFF7F1D1D, 0xFFFCA5A5);
        exitBtn.setOnClickListener(v -> ExternalDisplayController.getInstance().stopProjection(true));
        topBar.addView(exitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));

        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(makeHairline());

        /* --- 2. Horizontal Modifier & MMB Bar --- */
        modBarWrap = new DimWakeLinearLayout(this);
        modBarWrap.setOrientation(LinearLayout.VERTICAL);
        modBarWrap.setBackgroundColor(COLOR_BG_OLED);
        modBarWrap.setMotionEventSplittingEnabled(true);
        modBarWrap.setFocusable(false);
        modBarWrap.setFocusableInTouchMode(false);

        HorizontalScrollView modScroll = new HorizontalScrollView(this);
        modScroll.setHorizontalScrollBarEnabled(false);
        modScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        modScroll.setFocusable(false);
        modScroll.setFocusableInTouchMode(false);
        modScroll.setMotionEventSplittingEnabled(true);

        modBar = new LinearLayout(this);
        modBar.setOrientation(LinearLayout.HORIZONTAL);
        modBar.setGravity(Gravity.CENTER_VERTICAL);
        modBar.setPadding(dp(8), dp(5), dp(8), dp(5));
        modBar.setFocusable(false);
        modBar.setFocusableInTouchMode(false);
        modBar.setMotionEventSplittingEnabled(true);

        unlockBtn = buildModButton(I18n.t(S.wl_rail_unlock));
        GradientDrawable ubg = (GradientDrawable) unlockBtn.getBackground();
        ubg.setColor(0xFF3A250B);
        ubg.setStroke(dp(1), 0xFFFBBF24);
        unlockBtn.setTextColor(0xFFFDE68A);
        unlockBtn.setVisibility(View.GONE);
        unlockBtn.setOnClickListener(v -> railLogic.onUnlockTap());
        LinearLayout.LayoutParams unlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        unlp.setMarginEnd(dp(5));
        modBar.addView(unlockBtn, unlp);

        int[] barLabels = {
            S.wl_rail_shift, S.wl_rail_ctrl, S.wl_rail_alt, S.wl_rail_super, S.wl_rail_mmb
        };
        for (int i = 0; i < BAR_SLOT_ORDER.length; i++) {
            final int slot = BAR_SLOT_ORDER[i];
            TextView btn = buildModButton(I18n.t(barLabels[i]));
            btn.setOnTouchListener((v, ev) -> handleSlotTouch(slot, ev));
            slotBtns[slot] = btn;
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            blp.setMarginEnd(dp(5));
            modBar.addView(btn, blp);
        }

        modBarDivider = new View(this);
        modBarDivider.setBackgroundColor(0x33FFFFFF);
        modBarDivider.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(1), dp(20));
        dlp.setMarginStart(dp(2));
        dlp.setMarginEnd(dp(7));
        modBar.addView(modBarDivider, dlp);

        escBtn = buildModButton(I18n.t(S.wl_rail_esc));
        escBtn.setOnTouchListener((v, ev) -> handleEscTouch(ev));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        elp.setMarginEnd(dp(5));
        modBar.addView(escBtn, elp);

        undoBtn = buildModButton(I18n.t(S.wl_rail_undo));
        undoBtn.setOnTouchListener((v, ev) -> handleUndoTouch(ev));
        LinearLayout.LayoutParams ublp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        ublp.setMarginEnd(dp(5));
        modBar.addView(undoBtn, ublp);

        redoBtn = buildModButton(I18n.t(S.wl_rail_redo));
        redoBtn.setOnTouchListener((v, ev) -> handleRedoTouch(ev));
        modBar.addView(redoBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));

        modScroll.addView(modBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        modBarWrap.addView(modScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        modBarWrap.addView(makeHairline());
        root.addView(modBarWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        syncTopBarDensity();

        /* --- 3. Full-Bleed Black Trackpad Surface + Empty State Overlay --- */
        FrameLayout trackpadFrame = new FrameLayout(this);
        trackpadFrame.setBackgroundColor(COLOR_BG_OLED);
        trackpadFrame.setMotionEventSplittingEnabled(true);
        trackpadFrame.setFocusable(false);

        trackpadView = new TrackpadView(this);
        trackpadView.setBackgroundColor(COLOR_BG_OLED);
        trackpadView.setFocusable(true);
        trackpadView.setFocusableInTouchMode(true);
        trackpadView.requestFocus();
        trackpadView.setOnTouchListener((v, ev) -> handleTouchOrMouse(ev));
        trackpadView.setOnGenericMotionListener((v, ev) -> handleGenericMotion(ev));
        trackpadView.setOnCapturedPointerListener((v, ev) -> handleCapturedPointer(ev));
        trackpadFrame.addView(trackpadView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyOverlay = buildEmptyOverlay();
        emptyOverlay.setVisibility(View.GONE);
        trackpadFrame.addView(emptyOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        /* --- 4. Floating Glass Window Dock (child #2 inside trackpadFrame) --- */
        dockCapsule = new DockCapsuleLayout(this);
        dockCapsule.setBackground(makeRoundBg(0xCC141821, 0x33FFFFFF, 18));
        dockCapsule.setElevation(dp(6));
        UiKit.clipRounded(dockCapsule, dp(18));
        dockCapsule.setClickable(true);
        dockCapsule.setFocusable(false);
        dockCapsule.setFocusableInTouchMode(false);
        dockCapsule.setVisibility(View.GONE);
        dockCapsule.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            updateDockGestureExclusion();
            if (stylusController != null) {
                stylusController.recomputeActiveRect();
                if (trackpadView != null) trackpadView.invalidate();
            }
        });

        dockContainer = new LinearLayout(this);
        dockContainer.setGravity(Gravity.CENTER);
        dockContainer.setFocusable(false);
        dockContainer.setFocusableInTouchMode(false);
        dockCapsule.addView(dockContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockLauncherTile = new LinearLayout(this);
        dockLauncherTile.setGravity(Gravity.CENTER);
        dockLauncherTile.setClickable(true);
        dockLauncherTile.setFocusable(false);
        dockLauncherTile.setFocusableInTouchMode(false);
        dockLauncherTile.setContentDescription(I18n.t(S.ext_dock_apps_title));
        dockLauncherTile.setOnClickListener(v -> {
            dismissDockMenu();
            dismissAudioMenu();
            if (startMenu != null) startMenu.toggle();
        });
        dockContainer.addView(dockLauncherTile, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockLauncherDivider = new View(this);
        dockLauncherDivider.setBackgroundColor(0x2EFFFFFF);
        dockLauncherDivider.setFocusable(false);
        dockLauncherDivider.setVisibility(View.GONE);
        dockContainer.addView(dockLauncherDivider);

        dockScrollHost = new FrameLayout(this);
        dockScrollHost.setFocusable(false);
        dockScrollHost.setFocusableInTouchMode(false);
        dockScrollHost.setVisibility(View.GONE);
        dockContainer.addView(dockScrollHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockHScroll = new HorizontalScrollView(this);
        dockHScroll.setHorizontalScrollBarEnabled(false);
        dockHScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        dockHScroll.setFillViewport(false);
        dockHScroll.setFocusable(false);
        dockHScroll.setFocusableInTouchMode(false);
        dockScrollHost.addView(dockHScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockVScroll = new ScrollView(this);
        dockVScroll.setVerticalScrollBarEnabled(false);
        dockVScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        dockVScroll.setFillViewport(false);
        dockVScroll.setFocusable(false);
        dockVScroll.setFocusableInTouchMode(false);
        dockVScroll.setVisibility(View.GONE);
        dockScrollHost.addView(dockVScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dockItems = new LinearLayout(this);
        dockItems.setFocusable(false);
        dockItems.setFocusableInTouchMode(false);

        trackpadFrame.addView(dockCapsule, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        /* --- 5. Start Menu App Launcher Overlay (child #3 inside trackpadFrame) --- */
        startMenu = new TouchpadStartMenu(new TouchpadStartMenu.Host() {
            @Override public Activity getActivity() { return TouchpadControllerActivity.this; }
            @Override public String getActiveWindowInstanceId() { return resolveActiveWindowInstanceId(); }
            @Override public String getDockPos() { return dockPos; }
            @Override public int getDockClearancePx() { return computeDockClearancePx(); }
            @Override public void onStartMenuVisibilityChanged(boolean open) {
                handleStartMenuVisibilityChanged(open);
            }
            @Override public void onLaunchApp(Instance inst, AppCatalog.LinuxApp app) {
                launchAppFromStartMenu(inst, app);
            }
            @Override public void onOpenOronix() { openOronixMain(); }
            @Override public void onOpenExternalDisplaySettings() { openExternalDisplaySettings(); }
        });
        trackpadFrame.addView(startMenu.getRootView(), new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dockLayoutInitialized = false;
        applyDockPosition(dockPos, false);

        root.addView(trackpadFrame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private LinearLayout buildInlineHudPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setFocusable(false);
        pill.setFocusableInTouchMode(false);
        pill.setPadding(dp(6), dp(2), dp(6), dp(2));
        pill.setBackground(makeRoundBg(0xFF11151C, 0x33FFFFFF, 999));

        hudDotBg = new GradientDrawable();
        hudDotBg.setShape(GradientDrawable.OVAL);
        hudDotBg.setColor(COLOR_DOT_SHM);
        View dot = new View(this);
        dot.setBackground(hudDotBg);
        dot.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(5), dp(5));
        dlp.setMarginEnd(dp(4));
        pill.addView(dot, dlp);

        hudLabelTv = new TextView(this);
        hudLabelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hudLabelTv.setTypeface(Typeface.MONOSPACE);
        hudLabelTv.setTextColor(0xFFE5E7EB);
        hudLabelTv.setSingleLine(true);
        hudLabelTv.setIncludeFontPadding(false);
        hudLabelTv.setFocusable(false);
        pill.addView(hudLabelTv);
        return pill;
    }

    private LinearLayout buildEmptyOverlay() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(20), dp(24), dp(20));
        box.setFocusable(false);
        box.setFocusableInTouchMode(false);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_display);
        icon.setImageTintList(ColorStateList.valueOf(0xFF6B7280));
        icon.setFocusable(false);
        box.addView(icon, new LinearLayout.LayoutParams(dp(36), dp(36)));

        TextView t = new TextView(this);
        t.setText(I18n.t(S.ext_empty_title));
        t.setTextColor(0xFFF3F4F6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(12), 0, dp(4));
        t.setFocusable(false);
        box.addView(t);

        TextView s = new TextView(this);
        s.setText(I18n.t(S.ext_empty_sub));
        s.setTextColor(0xFF9CA3AF);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, 0, 0, dp(18));
        s.setFocusable(false);
        box.addView(s);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER);
        btns.setFocusable(false);

        TextView openBtn = buildTopPill(I18n.t(S.ext_empty_open_oronix), 0xFF1D3461, 0xFF3B82F6, 0xFFDBEAFE);
        openBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        openBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        openBtn.setOnClickListener(v -> openOronixMain());
        btns.addView(openBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView retBtn = buildTopPill(I18n.t(S.ext_empty_return_phone), 0xFF1F242E, 0xFF374151, 0xFFE5E7EB);
        retBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        retBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        retBtn.setOnClickListener(v -> ExternalDisplayController.getInstance().stopProjection(true));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMarginStart(dp(10));
        btns.addView(retBtn, rlp);

        box.addView(btns);
        return box;
    }

    private TextView buildTopPill(String text, int bgColor, int strokeColor, int textColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        tv.setBackground(makeRoundBg(bgColor, strokeColor, 999));
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        return tv;
    }

    private ImageButton buildTopIconButton(int iconRes, String desc) {
        ImageButton btn = new ImageButton(this);
        btn.setImageResource(iconRes);
        btn.setColorFilter(0xFFE5E7EB);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(8);
        btn.setPadding(pad, pad, pad, pad);
        btn.setBackground(makeRoundBg(COLOR_BTN_OFF, COLOR_BTN_STROKE, 10));
        btn.setContentDescription(desc);
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        return btn;
    }

    private TextView buildModButton(String label) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(0xFFE5E7EB);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setIncludeFontPadding(false);
        btn.setMinWidth(dp(44));
        btn.setPadding(dp(10), 0, dp(10), 0);
        btn.setBackground(makeRoundBg(COLOR_BTN_OFF, COLOR_BTN_STROKE, 9));
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        return btn;
    }

    private View makeHairline() {
        View v = new View(this);
        v.setBackgroundColor(COLOR_HAIRLINE);
        v.setFocusable(false);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    private GradientDrawable makeRoundBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(radiusDp));
        bg.setColor(fillColor);
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    /* ======================== MODIFIER BAR TOUCH & VISUALS ======================== */

    private static boolean isCanceledEvent(MotionEvent ev) {
        return Build.VERSION.SDK_INT >= 33 && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    private static boolean isPalmActionPointer(MotionEvent ev) {
        int idx = ev.getActionIndex();
        return idx >= 0 && idx < ev.getPointerCount()
            && WaylandInputLogic.isPalmToolType(ev.getToolType(idx));
    }

    private static boolean hasStylusPointer(MotionEvent ev) {
        if (ev == null) return false;
        if (ev.isFromSource(InputDevice.SOURCE_STYLUS)) return true;
        if (Build.VERSION.SDK_INT >= 23 && ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)) return true;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
    }

    private boolean isStylusNearForModifierBar(MotionEvent ev) {
        if (hasStylusPointer(ev)) return true;
        if (stylusController == null) return false;
        long t = ev != null && ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        return stylusController.isStylusNear(t);
    }

    private boolean handleSlotTouch(int slot, MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                slotTouchDown[slot] = true;
                railLogic.onSlotDown(slot, ev.getEventTime());
                modBarWrap.removeCallbacks(slotLongPressTasks[slot]);
                modBarWrap.postDelayed(slotLongPressTasks[slot], ModifierRailLogic.LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                return slotTouchDown[slot];
            case MotionEvent.ACTION_UP:
                modBarWrap.removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                if (isCanceledEvent(ev)) {
                    railLogic.onSlotCancel(slot, ev.getEventTime(), isStylusNearForModifierBar(ev));
                } else {
                    railLogic.onSlotUp(slot, ev.getEventTime());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                modBarWrap.removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                railLogic.onSlotCancel(slot, ev.getEventTime(), isStylusNearForModifierBar(ev));
                return true;
            default:
                return false;
        }
    }

    private boolean handleEscTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                escTouchDown = true;
                setInstantPressed(escBtn, true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return escTouchDown;
            case MotionEvent.ACTION_UP:
                setInstantPressed(escBtn, false);
                if (!escTouchDown) return true;
                escTouchDown = false;
                if (!isCanceledEvent(ev)) railLogic.onEscTap();
                return true;
            case MotionEvent.ACTION_CANCEL:
                setInstantPressed(escBtn, false);
                escTouchDown = false;
                return true;
            default:
                return false;
        }
    }

    private boolean handleUndoTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                undoTouchDown = true;
                setInstantPressed(undoBtn, true);
                railLogic.onUndoDown();
                modBarWrap.removeCallbacks(undoLongPressTask);
                modBarWrap.postDelayed(undoLongPressTask, ModifierRailLogic.LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                return undoTouchDown;
            case MotionEvent.ACTION_UP:
                modBarWrap.removeCallbacks(undoLongPressTask);
                setInstantPressed(undoBtn, false);
                if (!undoTouchDown) return true;
                undoTouchDown = false;
                if (isCanceledEvent(ev)) railLogic.onUndoCancel();
                else railLogic.onUndoUp();
                return true;
            case MotionEvent.ACTION_CANCEL:
                modBarWrap.removeCallbacks(undoLongPressTask);
                setInstantPressed(undoBtn, false);
                if (undoTouchDown) {
                    undoTouchDown = false;
                    railLogic.onUndoCancel();
                }
                return true;
            default:
                return false;
        }
    }

    private boolean handleRedoTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                redoTouchDown = true;
                setInstantPressed(redoBtn, true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return redoTouchDown;
            case MotionEvent.ACTION_UP:
                setInstantPressed(redoBtn, false);
                if (!redoTouchDown) return true;
                redoTouchDown = false;
                if (!isCanceledEvent(ev)) railLogic.onRedoTap();
                return true;
            case MotionEvent.ACTION_CANCEL:
                setInstantPressed(redoBtn, false);
                redoTouchDown = false;
                return true;
            default:
                return false;
        }
    }

    private void setInstantPressed(TextView btn, boolean pressed) {
        if (btn == null) return;
        GradientDrawable bg = (GradientDrawable) btn.getBackground();
        bg.setColor(pressed ? COLOR_BTN_PRESSED : COLOR_BTN_OFF);
    }

    private void cancelModifierTimers() {
        if (modBarWrap != null) {
            for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
                if (slotLongPressTasks[s] != null) modBarWrap.removeCallbacks(slotLongPressTasks[s]);
                slotTouchDown[s] = false;
            }
            if (undoLongPressTask != null) modBarWrap.removeCallbacks(undoLongPressTask);
        }
        escTouchDown = false;
        undoTouchDown = false;
        redoTouchDown = false;
        setInstantPressed(escBtn, false);
        setInstantPressed(undoBtn, false);
        setInstantPressed(redoBtn, false);
    }

    private void syncModifierBarVisuals() {
        if (unlockBtn != null) {
            unlockBtn.setVisibility(guestPointerLocked ? View.VISIBLE : View.GONE);
        }
        if (railLogic == null) return;
        for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
            TextView btn = slotBtns[s];
            if (btn == null) continue;
            GradientDrawable bg = (GradientDrawable) btn.getBackground();
            switch (railLogic.getSlotState(s)) {
                case ModifierRailLogic.STATE_ONESHOT:
                    bg.setColor(COLOR_BTN_ONESHOT);
                    bg.setStroke(dp(1), COLOR_STROKE_ONESHOT);
                    btn.setTextColor(Color.WHITE);
                    break;
                case ModifierRailLogic.STATE_HOLDING:
                    bg.setColor(COLOR_BTN_HOLDING);
                    bg.setStroke(dp(1), Color.WHITE);
                    btn.setTextColor(Color.WHITE);
                    break;
                case ModifierRailLogic.STATE_LOCKED:
                    bg.setColor(COLOR_BTN_LOCKED);
                    bg.setStroke(dp(2), COLOR_STROKE_LOCKED);
                    btn.setTextColor(Color.WHITE);
                    break;
                default:
                    bg.setColor(COLOR_BTN_OFF);
                    bg.setStroke(dp(1), COLOR_BTN_STROKE);
                    btn.setTextColor(0xFFE5E7EB);
                    break;
            }
        }
    }

    /* ======================== TRACKPAD & MOUSE INPUT ======================== */

    private void syncTrackpadSettings() {
        if (trackpad == null) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        trackpad.setDisplayMetrics(dm.xdpi, dm.ydpi, dm.density);
        trackpad.setSensitivity(Distro.getTrackpadSensitivity(this));
        trackpad.setNaturalScroll(Distro.isTrackpadNaturalScroll(this));
        trackpad.setTapClickEnabled(Distro.isTrackpadTapClick(this));
        trackpad.setThreeFingerMmbDrag(Distro.isThreeFingerMmbEnabled(this));
    }

    private static int resolveTrackpadPinchMode(int winId) {
        return WaylandServer.hasPointerPinch(winId)
            ? TrackpadLogic.PINCH_MODE_NATIVE
            : TrackpadLogic.PINCH_MODE_WHEEL_FALLBACK;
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

    private static boolean isPhysicalMouseEvent(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0 || hasStylusPointer(ev)) return false;
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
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

    private void cancelActiveTrackpadGesture(long timeMs) {
        activePadCount = 0;
        suppressedPadCount = 0;
        if (trackpad != null && trackpad.isActive()) {
            trackpad.cancel(timeMs);
        }
        finishCanvasTouchAction(true);
    }

    private static float toScreenRawX(MotionEvent ev, int idx) {
        float x = ev.getX(idx);
        if (ev.getPointerCount() > 0) {
            float off = ev.getRawX() - ev.getX(0);
            if (Float.isFinite(off)) return x + off;
        }
        return x;
    }

    private static float toScreenRawY(MotionEvent ev, int idx) {
        float y = ev.getY(idx);
        if (ev.getPointerCount() > 0) {
            float off = ev.getRawY() - ev.getY(0);
            if (Float.isFinite(off)) return y + off;
        }
        return y;
    }

    private boolean handleTouchOrMouse(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (isPhysicalMouseEvent(ev)) {
            if (stylusController != null) stylusController.onPhysicalMouseActivity(ev.getEventTime());
            return handleFallbackMouseTouch(ev);
        }
        if (stylusController != null && stylusController.handleTouchEvent(ev)) {
            return true;
        }
        if (activeWinId <= 0) return true;

        int action = ev.getActionMasked();
        int actionIdx = ev.getActionIndex();
        long timeMs = ev.getEventTime();
        boolean canceled = isCanceledEvent(ev);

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
                tapDownTime = timeMs;
                tapWasPopupOpen = hasOpenPopups();
                tapDownImeSeq = ime.getImeSeq();
                trackpad.setTwoFingerOnly(false);
                trackpad.setPinchMode(resolveTrackpadPinchMode(activeWinId));
                addActivePadPid(pid);
                trackpad.onFingerDown(pid, toScreenRawX(ev, actionIdx), toScreenRawY(ev, actionIdx),
                    timeMs, railLogic.isMmbActive());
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
                    tapDownTime = timeMs;
                    tapWasPopupOpen = hasOpenPopups();
                    tapDownImeSeq = ime.getImeSeq();
                    trackpad.setTwoFingerOnly(false);
                    trackpad.setPinchMode(resolveTrackpadPinchMode(activeWinId));
                }
                addActivePadPid(pid);
                trackpad.onFingerDown(pid, toScreenRawX(ev, actionIdx), toScreenRawY(ev, actionIdx),
                    timeMs, railLogic.isMmbActive());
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
                cancelActiveTrackpadGesture(timeMs);
                return true;
            default:
                return false;
        }
    }

    private boolean handleGenericMotion(MotionEvent ev) {
        if (!isStartMenuOpen() && GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (stylusController != null && stylusController.handleGenericMotion(ev)) {
            return true;
        }
        if (!isPhysicalMouseEvent(ev)) return false;
        if (stylusController != null) stylusController.onPhysicalMouseActivity(ev.getEventTime());

        mouseSeen = true;
        cancelActiveTrackpadGesture(ev.getEventTime());
        syncCaptureChip();
        if (!mouseCapturePaused && !captureUnavailable && !pointerCaptureActive) {
            maybeRequestMouseCapture(false);
        }
        if (activeWinId <= 0) return true;

        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        switch (action) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                dispatchProportionalMouseMove(t, ev.getX(), ev.getY());
                if (lastMouseButtons != 0 && ev.getButtonState() != lastMouseButtons) {
                    syncMouseButtons(ev.getButtonState(), t, false);
                }
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                int bs = ev.getButtonState();
                if (action == MotionEvent.ACTION_BUTTON_PRESS
                        && mouseCapturePaused && !pointerCaptureActive && !captureUnavailable
                        && (bs & MotionEvent.BUTTON_PRIMARY) != 0 && (lastMouseButtons & MotionEvent.BUTTON_PRIMARY) == 0) {
                    swallowRecaptureUp = true;
                    maybeRequestMouseCapture(true);
                    return true;
                }
                if (swallowRecaptureUp && action == MotionEvent.ACTION_BUTTON_RELEASE
                        && (bs & MotionEvent.BUTTON_PRIMARY) == 0) {
                    swallowRecaptureUp = false;
                    return true;
                }
                dispatchProportionalMouseMove(t, ev.getX(), ev.getY());
                syncMouseButtons(bs, t, false);
                return true;
            }
            case MotionEvent.ACTION_SCROLL: {
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointerAxisAtCursor(activeWinId, t, vs, hs, 0);
                return true;
            }
            default:
                return false;
        }
    }

    private boolean handleFallbackMouseTouch(MotionEvent ev) {
        mouseSeen = true;
        cancelActiveTrackpadGesture(ev.getEventTime());
        syncCaptureChip();

        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        int bs = ev.getButtonState();

        /* Re-capture on primary click on TrackpadView (consumed, no click leaked to guest). */
        if (action == MotionEvent.ACTION_DOWN
                && mouseCapturePaused && !pointerCaptureActive && !captureUnavailable
                && (bs == 0 || (bs & MotionEvent.BUTTON_PRIMARY) != 0)) {
            swallowRecaptureUp = true;
            maybeRequestMouseCapture(true);
            return true;
        }
        if (swallowRecaptureUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swallowRecaptureUp = false;
            }
            return true;
        }

        if (!mouseCapturePaused && !captureUnavailable && !pointerCaptureActive) {
            maybeRequestMouseCapture(false);
        }
        if (action == MotionEvent.ACTION_CANCEL && (pointerCaptureActive || captureRequestPending)) {
            return true;
        }
        if (activeWinId <= 0) return true;

        if (action == MotionEvent.ACTION_MOVE) {
            int hist = ev.getHistorySize();
            for (int h = 0; h < hist; h++) {
                dispatchProportionalMouseMove((int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(0, h), ev.getHistoricalY(0, h));
            }
        }
        dispatchProportionalMouseMove(t, ev.getX(), ev.getY());
        if (bs == 0 && action == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) bs = 0;
        syncMouseButtons(bs, t, action == MotionEvent.ACTION_CANCEL || isCanceledEvent(ev));
        return true;
    }

    private void dispatchProportionalMouseMove(int timeMs, float vx, float vy) {
        if (activeWinId <= 0 || trackpadView == null) return;
        int vw = trackpadView.getWidth();
        int vh = trackpadView.getHeight();
        ExternalDisplayController ext = ExternalDisplayController.getInstance();
        int extW = ext.externalDispWidth();
        int extH = ext.externalDispHeight();
        if (vw <= 0 || vh <= 0 || extW <= 0 || extH <= 0) return;
        float ex = Math.max(0f, Math.min(Math.max(0f, extW - 1f), (vx / (float) vw) * (float) extW));
        float ey = Math.max(0f, Math.min(Math.max(0f, extH - 1f), (vy / (float) vh) * (float) extH));
        WaylandServer.pointer(activeWinId, 0, 0, timeMs, ex, ey, 0);
        ext.notifyCursorMoved();
    }

    private void maybeRequestMouseCapture(boolean force) {
        if (trackpadView == null || !resumed || !hasWindowFocus() || isFinishing() || isDestroyed()) return;
        if (pointerCaptureActive || trackpadView.hasPointerCapture()) {
            pointerCaptureActive = true;
            captureRequestPending = false;
            trackpadView.removeCallbacks(captureTimeoutTask);
            syncCaptureChip();
            return;
        }
        if (!force && (mouseCapturePaused || captureUnavailable)) return;
        if (force) {
            mouseCapturePaused = false;
            captureUnavailable = false;
        }
        if (!trackpadView.hasFocus()) trackpadView.requestFocus();
        captureRequestPending = true;
        trackpadView.removeCallbacks(captureTimeoutTask);
        trackpadView.postDelayed(captureTimeoutTask, CAPTURE_TIMEOUT_MS);
        trackpadView.requestPointerCapture();
        syncCaptureChip();
    }

    private void onCaptureRequestTimeout() {
        if (captureRequestPending && !pointerCaptureActive) {
            captureRequestPending = false;
            captureUnavailable = true;
            syncCaptureChip();
        }
    }

    private void releasePointerCaptureLocally() {
        captureRequestPending = false;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        swallowRecaptureUp = false;
        if (trackpadView != null) {
            trackpadView.removeCallbacks(captureTimeoutTask);
            if (trackpadView.hasPointerCapture()) trackpadView.releasePointerCapture();
        }
        pointerCaptureActive = false;
        syncCaptureChip();
    }

    private void handlePointerCaptureChange(boolean hasCapture) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        captureRequestPending = false;
        capturedTpValid = false;
        capturedTpDeviceId = -1;
        swallowRecaptureUp = false;
        if (trackpadView != null) trackpadView.removeCallbacks(captureTimeoutTask);

        if (hasCapture) {
            mouseSeen = true;
            captureUnavailable = false;
            mouseCapturePaused = false;
            restoreCaptureOnResume = false;
            if (!resumed || !hasWindowFocus() || isFinishing() || isDestroyed()) {
                releasePointerCaptureLocally();
                return;
            }
        } else {
            syncMouseButtons(0, (int) SystemClock.uptimeMillis(), true);
            if (wasActive && resumed && hasWindowFocus() && !isFinishing() && !isDestroyed()) {
                if (PortalBridge.hasActivePicker()) {
                    restoreCaptureOnResume = true;
                } else {
                    mouseCapturePaused = true;
                    if (guestPointerLocked && activeWinId > 0) {
                        WaylandServer.unlockPointer(activeWinId);
                    }
                }
            }
        }
        syncCaptureChip();
    }

    private void escapePointerConstraint(long timeMs, boolean showToast) {
        syncMouseButtons(0, (int) timeMs, true);
        mouseCapturePaused = true;
        restoreCaptureOnResume = false;
        releasePointerCaptureLocally();
        if (activeWinId > 0 && (guestPointerLocked || WaylandServer.hasActivePointerConstraint(activeWinId))) {
            WaylandServer.unlockPointer(activeWinId);
        }
        syncCaptureChip();
        syncModifierBarVisuals();
        if (showToast && !isFinishing() && !isDestroyed()) {
            Toast.makeText(this, I18n.t(S.ext_toast_pointer_released), Toast.LENGTH_SHORT).show();
        }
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

    private boolean handleCapturedPointer(MotionEvent ev) {
        if (ev == null) return false;
        mouseSeen = true;
        if (stylusController != null) stylusController.onPhysicalMouseActivity(ev.getEventTime());
        cancelActiveTrackpadGesture(ev.getEventTime());
        int action = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        if (activeWinId <= 0) {
            if (lastMouseButtons != 0) syncMouseButtons(0, t, true);
            return true;
        }

        /* External physical touchpad in capture mode (absolute pad coordinates -> scaled deltas). */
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
                    syncMouseButtons(ev.getButtonState(), t, false);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (ev.getPointerCount() == 1) {
                        capturedTpDeviceId = devId;
                        boolean dragging = (ev.getButtonState() != 0) || (lastMouseButtons != 0);
                        int hist = ev.getHistorySize();
                        if (guestPointerLocked) {
                            for (int h = 0; h < hist; h++) {
                                float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                                if (capturedTpValid) {
                                    float dx = (hx - capturedTpX) * sc[0];
                                    float dy = (hy - capturedTpY) * sc[1];
                                    if (dx != 0f || dy != 0f) {
                                        WaylandServer.pointerRelative(activeWinId, dx, dy,
                                            ev.getHistoricalEventTime(h) * 1000L);
                                    }
                                }
                                capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                            }
                            float x = ev.getX(0), y = ev.getY(0);
                            if (capturedTpValid) {
                                float dx = (x - capturedTpX) * sc[0];
                                float dy = (y - capturedTpY) * sc[1];
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerRelative(activeWinId, dx, dy, ev.getEventTime() * 1000L);
                                }
                            }
                            capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                        } else if (dragging) {
                            boolean moved = false;
                            for (int h = 0; h < hist; h++) {
                                float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                                if (capturedTpValid) {
                                    float dx = (hx - capturedTpX) * sc[0];
                                    float dy = (hy - capturedTpY) * sc[1];
                                    if (dx != 0f || dy != 0f) {
                                        WaylandServer.pointerMoveDelta(activeWinId,
                                            (int) ev.getHistoricalEventTime(h), dx, dy);
                                        moved = true;
                                    }
                                }
                                capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                            }
                            float x = ev.getX(0), y = ev.getY(0);
                            if (capturedTpValid) {
                                float dx = (x - capturedTpX) * sc[0];
                                float dy = (y - capturedTpY) * sc[1];
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerMoveDelta(activeWinId, t, dx, dy);
                                    moved = true;
                                }
                            }
                            capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                            if (moved) ExternalDisplayController.getInstance().notifyCursorMoved();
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
                                WaylandServer.pointerMoveDelta(activeWinId, t, sumDx, sumDy);
                                ExternalDisplayController.getInstance().notifyCursorMoved();
                            }
                        }
                    } else {
                        capturedTpValid = false;
                    }
                    syncMouseButtons(ev.getButtonState(), t, false);
                    return true;
                }
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    syncMouseButtons(ev.getButtonState(), t, false);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    capturedTpValid = false;
                    syncMouseButtons(action == MotionEvent.ACTION_UP ? ev.getButtonState() : 0,
                        t, action == MotionEvent.ACTION_CANCEL);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    capturedTpValid = false;
                    return true;
                case MotionEvent.ACTION_SCROLL: {
                    float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                    float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                    WaylandServer.pointerAxisAtCursor(activeWinId, t, vs, hs, 0);
                    return true;
                }
                default:
                    return true;
            }
        }

        /* Captured physical mouse (SOURCE_MOUSE_RELATIVE raw deltas). */
        switch (action) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE: {
                boolean dragging = (ev.getButtonState() != 0) || (lastMouseButtons != 0);
                int hist = ev.getHistorySize();
                if (guestPointerLocked) {
                    for (int h = 0; h < hist; h++) {
                        float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                        if (dx != 0f || dy != 0f) {
                            WaylandServer.pointerRelative(activeWinId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                        }
                    }
                    float dx = ev.getX(), dy = ev.getY();
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerRelative(activeWinId, dx, dy, ev.getEventTime() * 1000L);
                    }
                } else if (dragging) {
                    boolean moved = false;
                    for (int h = 0; h < hist; h++) {
                        float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                        if (dx != 0f || dy != 0f) {
                            WaylandServer.pointerMoveDelta(activeWinId, (int) ev.getHistoricalEventTime(h), dx, dy);
                            moved = true;
                        }
                    }
                    float dx = ev.getX(), dy = ev.getY();
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerMoveDelta(activeWinId, t, dx, dy);
                        moved = true;
                    }
                    if (moved) ExternalDisplayController.getInstance().notifyCursorMoved();
                } else {
                    float sumDx = 0f, sumDy = 0f;
                    for (int h = 0; h < hist; h++) {
                        sumDx += ev.getHistoricalX(0, h);
                        sumDy += ev.getHistoricalY(0, h);
                    }
                    sumDx += ev.getX();
                    sumDy += ev.getY();
                    if (sumDx != 0f || sumDy != 0f) {
                        WaylandServer.pointerMoveDelta(activeWinId, t, sumDx, sumDy);
                        ExternalDisplayController.getInstance().notifyCursorMoved();
                    }
                }
                syncMouseButtons(ev.getButtonState(), t, false);
                return true;
            }
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
            case MotionEvent.ACTION_UP: {
                int bs = (action == MotionEvent.ACTION_UP) ? 0 : ev.getButtonState();
                if (bs == 0 && action == MotionEvent.ACTION_DOWN && lastMouseButtons == 0) {
                    bs = MotionEvent.BUTTON_PRIMARY;
                }
                syncMouseButtons(bs, t, false);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                syncMouseButtons(0, t, true);
                return true;
            case MotionEvent.ACTION_SCROLL: {
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointerAxisAtCursor(activeWinId, t, vs, hs, 0);
                return true;
            }
            default:
                return true;
        }
    }

    private void syncMouseButtons(int state, int timeMs, boolean cancelled) {
        int prev = lastMouseButtons;
        int diff = state ^ prev;
        if (diff == 0) return;
        if (prev == 0 && state != 0) beginCanvasMouseAction();
        if (activeWinId > 0) {
            if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
                WaylandServer.pointerButtonAtCursor(activeWinId, timeMs, BTN_LEFT,
                    (state & MotionEvent.BUTTON_PRIMARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
                WaylandServer.pointerButtonAtCursor(activeWinId, timeMs, BTN_RIGHT,
                    (state & MotionEvent.BUTTON_SECONDARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
                WaylandServer.pointerButtonAtCursor(activeWinId, timeMs, BTN_MIDDLE,
                    (state & MotionEvent.BUTTON_TERTIARY) != 0);
            }
            if ((diff & MotionEvent.BUTTON_BACK) != 0) {
                lastMouseBackMs = SystemClock.uptimeMillis();
                WaylandServer.pointerButtonAtCursor(activeWinId, timeMs, BTN_SIDE,
                    (state & MotionEvent.BUTTON_BACK) != 0);
            }
            if ((diff & MotionEvent.BUTTON_FORWARD) != 0) {
                lastMouseFwdMs = SystemClock.uptimeMillis();
                WaylandServer.pointerButtonAtCursor(activeWinId, timeMs, BTN_EXTRA,
                    (state & MotionEvent.BUTTON_FORWARD) != 0);
            }
            ExternalDisplayController.getInstance().notifyCursorMoved();
        }
        lastMouseButtons = state;
        if (prev != 0 && state == 0) finishCanvasMouseAction(cancelled);
    }

    /* ======================== INLINE HUD ======================== */

    private void syncHudState(boolean resetTracker) {
        boolean want = Distro.isHudEnabled(this) && resumed && activeWinId > 0
            && !isFinishing() && !isDestroyed();
        if (!want) {
            stopHudPolling();
            releaseHudRef();
            if (hudPill != null) hudPill.setVisibility(View.GONE);
            hudTracker.reset();
            lastHudText = null;
            lastHudTone = -1;
            return;
        }
        if (resetTracker) {
            hudTracker.reset();
            lastHudText = null;
            lastHudTone = -1;
        }
        if (hudPill != null) hudPill.setVisibility(View.VISIBLE);
        acquireHudRef();
        startHudPolling();
    }

    private void acquireHudRef() {
        if (!hudAcquired) {
            hudAcquired = true;
            WaylandServer.acquireHud();
        }
    }

    private void releaseHudRef() {
        if (hudAcquired) {
            hudAcquired = false;
            WaylandServer.releaseHud();
        }
    }

    private void startHudPolling() {
        if (hudPolling || !resumed || root == null) return;
        hudPolling = true;
        sampleHudOnce();
        root.removeCallbacks(hudPollTask);
        root.postDelayed(hudPollTask, HUD_POLL_INTERVAL_MS);
    }

    private void stopHudPolling() {
        if (!hudPolling) return;
        hudPolling = false;
        if (root != null) root.removeCallbacks(hudPollTask);
    }

    private void onHudPollTick() {
        if (!hudPolling || !resumed || activeWinId <= 0 || isFinishing() || isDestroyed() || root == null) {
            hudPolling = false;
            return;
        }
        sampleHudOnce();
        if (hudPolling && resumed && activeWinId > 0 && !isFinishing() && !isDestroyed()) {
            root.postDelayed(hudPollTask, HUD_POLL_INTERVAL_MS);
        }
    }

    private void sampleHudOnce() {
        if (activeWinId <= 0 || hudLabelTv == null || hudDotBg == null) return;
        long packed = WaylandServer.windowHudStats(activeWinId);
        HudLogic.Sample s = hudTracker.sample(packed, SystemClock.elapsedRealtime());
        if (s == null) return;
        String text = HudLogic.formatBadge(s);
        if (!text.equals(lastHudText)) {
            hudLabelTv.setText(text);
            lastHudText = text;
        }
        if (s.tone != lastHudTone) {
            int color = s.tone == HudLogic.TONE_GPU_FAST ? COLOR_DOT_GPU_FAST
                : (s.tone == HudLogic.TONE_GPU_WARN ? COLOR_DOT_GPU_WARN : COLOR_DOT_SHM);
            hudDotBg.setColor(color);
            lastHudTone = s.tone;
        }
    }

    /* ======================== CHROME, DIM & DOCK ======================== */

    private void syncCaptureChip() {
        if (capturePill == null) return;
        boolean show = mouseSeen || pointerCaptureActive || guestPointerLocked;
        capturePill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        GradientDrawable bg = (GradientDrawable) capturePill.getBackground();
        if (guestPointerLocked) {
            capturePill.setText(I18n.t(S.ext_cap_locked));
            bg.setColor(0xFF3B2608);
            bg.setStroke(dp(1), 0xFFFBBF24);
            capturePill.setTextColor(0xFFFDE68A);
        } else if (pointerCaptureActive) {
            capturePill.setText(I18n.t(S.ext_cap_captured));
            bg.setColor(0xFF0E3A36);
            bg.setStroke(dp(1), 0xFF2DD4BF);
            capturePill.setTextColor(0xFFCCFBF1);
        } else {
            capturePill.setText(I18n.t(S.ext_cap_paused));
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(1), COLOR_BTN_STROKE);
            capturePill.setTextColor(0xFFD1D5DB);
        }
    }

    private void handleTabletPillClick() {
        if (stylusController == null) return;
        dismissAudioMenu();
        if (tabletPill != null) {
            tabletPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
        String mode = stylusController.togglePenOnlyLock();
        if (GraphicsTabletLogic.isPenOnlyMode(mode)) {
            dismissStartMenu();
            dismissDockMenu();
            Toast.makeText(this, I18n.t(S.ext_tablet_toast_locked), Toast.LENGTH_SHORT).show();
        } else if (GraphicsTabletLogic.isTabletInputActive(mode)) {
            Toast.makeText(this, I18n.t(S.ext_tablet_toast_hybrid), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, I18n.t(S.ext_tablet_toast_off), Toast.LENGTH_SHORT).show();
        }
    }

    private void syncTabletPill() {
        if (tabletPill == null || stylusController == null) return;
        boolean show = stylusController.shouldShowControls();
        tabletPill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        boolean narrow = !isLandscape && getResources().getConfiguration().screenWidthDp < 400;
        GradientDrawable bg = (GradientDrawable) tabletPill.getBackground();
        if (stylusController.isPenOnly()) {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_locked_narrow : S.ext_tablet_pill_locked));
            bg.setColor(0xFF2E2A6E);
            bg.setStroke(dp(1), 0xFF818CF8);
            tabletPill.setTextColor(0xFFE0E7FF);
        } else if (stylusController.isTabletActive()) {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_hybrid_narrow : S.ext_tablet_pill_hybrid));
            bg.setColor(0xFF161D2C);
            bg.setStroke(dp(1), 0xFF475569);
            tabletPill.setTextColor(0xFFCBD5E1);
        } else {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_hybrid_narrow : S.ext_tablet_pill_hybrid));
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(1), COLOR_BTN_STROKE);
            tabletPill.setTextColor(0xFF6B7280);
        }
    }

    private boolean handleAudioBtnTouch(View v, MotionEvent ev) {
        if (ev == null) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (isPalmActionPointer(ev) || isCanceledEvent(ev)
                    || (!hasStylusPointer(ev) && stylusController != null
                        && stylusController.isStylusNear(ev.getEventTime()))) {
                audioBtnSwallowingInvalid = true;
                return true;
            }
            audioBtnSwallowingInvalid = false;
            return false;
        }
        if (audioBtnSwallowingInvalid) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                audioBtnSwallowingInvalid = false;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP && isCanceledEvent(ev)) {
            v.setPressed(false);
            v.cancelLongPress();
            return true;
        }
        return false;
    }

    private void syncTopBarDensity() {
        if (topBar == null) return;
        boolean compactLand = isLandscape;
        boolean narrow = !isLandscape && getResources().getConfiguration().screenWidthDp < 400;
        topBar.setMinimumHeight(dp(compactLand ? 36 : 44));
        int topPadV = dp(compactLand ? 2 : 4);
        topBar.setPadding(dp(narrow ? 6 : 10), topPadV, dp(narrow ? 6 : 8), topPadV);

        int iconSize = dp((narrow || compactLand) ? 30 : 34);
        int iconPad = dp((narrow || compactLand) ? 6 : 8);
        int gap = dp(narrow ? 3 : 4);
        int pillPadH = dp(narrow ? 7 : 10);
        int pillPadV = dp(compactLand ? 2 : 4);
        int pillHeight = dp(compactLand ? 28 : 30);

        if (topBar.getChildCount() > 0) {
            View info = topBar.getChildAt(0);
            ViewGroup.LayoutParams lp = info.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) lp).setMarginEnd(dp(narrow ? 4 : 6));
                info.setLayoutParams(lp);
            }
        }
        ImageButton[] iconBtns = { audioBtn, dimBtn, kbdBtn };
        for (ImageButton b : iconBtns) {
            if (b == null) continue;
            b.setPadding(iconPad, iconPad, iconPad, iconPad);
            ViewGroup.LayoutParams lp = b.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                llp.width = iconSize;
                llp.height = iconSize;
                llp.setMarginEnd(gap);
                b.setLayoutParams(llp);
            }
        }
        TextView[] pills = { capturePill, tabletPill, exitBtn };
        for (TextView pill : pills) {
            if (pill == null) continue;
            pill.setPadding(pillPadH, pillPadV, pillPadH, pillPadV);
            ViewGroup.LayoutParams lp = pill.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                llp.height = pillHeight;
                if (pill != exitBtn) llp.setMarginEnd(gap);
                pill.setLayoutParams(llp);
            }
        }

        if (modBar != null) {
            int modPadV = dp(compactLand ? 2 : 5);
            modBar.setPadding(dp(8), modPadV, dp(8), modPadV);
            int modBtnH = dp(compactLand ? 28 : 34);
            TextView[] modBtns = { unlockBtn, escBtn, undoBtn, redoBtn };
            for (TextView btn : modBtns) {
                setViewHeight(btn, modBtnH);
            }
            for (int slot : BAR_SLOT_ORDER) {
                setViewHeight(slotBtns[slot], modBtnH);
            }
            setViewHeight(modBarDivider, dp(compactLand ? 16 : 20));
        }
    }

    private static void setViewHeight(View v, int heightPx) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != heightPx) {
            lp.height = heightPx;
            v.setLayoutParams(lp);
        }
    }

    private void syncAudioButton() {
        if (audioBtn == null) return;
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        GradientDrawable bg = (GradientDrawable) audioBtn.getBackground();
        if (res != null && (res.routeOverridden || res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED)) {
            bg.setColor(0xFF3A250B);
            bg.setStroke(dp(1), 0xFFFBBF24);
            audioBtn.setColorFilter(0xFFFDE68A);
        } else if (res != null && res.status == AudioOutputLogic.STATUS_MATCHED) {
            bg.setColor(0xFF142A3A);
            bg.setStroke(dp(1), 0xFF60A5FA);
            audioBtn.setColorFilter(0xFF93C5FD);
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(1), COLOR_BTN_STROKE);
            audioBtn.setColorFilter(0xFFD1D5DB);
        }
        audioBtn.setContentDescription(I18n.t(S.audio_btn_cd, aoc.currentSummaryLabel(this)));
    }

    private void syncKbdButton() {
        if (kbdBtn == null) return;
        GradientDrawable bg = (GradientDrawable) kbdBtn.getBackground();
        if (imeBtnActive && activeWinId > 0) {
            bg.setColor(0xFF2563EB);
            bg.setStroke(dp(1), 0xFF93C5FD);
            kbdBtn.setColorFilter(Color.WHITE);
            kbdBtn.setContentDescription(I18n.t(S.wayland_ime_hide));
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(1), COLOR_BTN_STROKE);
            kbdBtn.setColorFilter(activeWinId > 0 ? 0xFFE5E7EB : 0xFF6B7280);
            kbdBtn.setContentDescription(I18n.t(S.wayland_ime_show));
        }
    }

    private void applyOledDimState() {
        if (oledDimmed) {
            dismissDockMenu();
            dismissAudioMenu();
            dismissStartMenu();
            if (railLogic != null) {
                long nowMs = SystemClock.uptimeMillis();
                for (int s = 0; s < ModifierRailLogic.SLOT_COUNT; s++) {
                    if (slotTouchDown[s]) {
                        railLogic.onSlotCancel(s, nowMs, false);
                    }
                }
                if (undoTouchDown) {
                    railLogic.onUndoCancel();
                }
            }
            cancelModifierTimers();
        }
        float chromeAlpha = oledDimmed ? 0.06f : 1.0f;
        if (topBar != null) topBar.setAlpha(chromeAlpha);
        if (modBarWrap != null) modBarWrap.setAlpha(chromeAlpha);
        if (dockCapsule != null) dockCapsule.setAlpha(chromeAlpha);
        if (dimBtn != null) {
            GradientDrawable bg = (GradientDrawable) dimBtn.getBackground();
            bg.setColor(oledDimmed ? 0xFF1E293B : COLOR_BTN_OFF);
            bg.setStroke(dp(1), oledDimmed ? 0xFF60A5FA : COLOR_BTN_STROKE);
            dimBtn.setColorFilter(oledDimmed ? 0xFF93C5FD : 0xFFD1D5DB);
            dimBtn.setContentDescription(I18n.t(oledDimmed ? S.ext_dim_off : S.ext_dim_on));
        }
        Window w = getWindow();
        if (w != null) {
            WindowManager.LayoutParams lp = w.getAttributes();
            float want = (resumed && oledDimmed && !isFinishing() && !isDestroyed())
                ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            if (lp.screenBrightness != want) {
                lp.screenBrightness = want;
                w.setAttributes(lp);
            }
        }
        if (trackpadView != null) trackpadView.invalidate();
    }

    private void restoreDefaultBrightness() {
        Window w = getWindow();
        if (w == null) return;
        WindowManager.LayoutParams lp = w.getAttributes();
        if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            w.setAttributes(lp);
        }
    }

    private void applyDockPosition(String newPos, boolean forceRebuild) {
        String norm = ExternalDisplayLogic.normalizeDockPos(newPos);
        boolean changed = !dockLayoutInitialized || !norm.equals(dockPos);
        if (!changed && !forceRebuild) return;
        dockPos = norm;
        if (dockCapsule == null || dockContainer == null || dockHScroll == null
                || dockVScroll == null || dockItems == null) {
            return;
        }
        if (changed) dismissDockMenu();
        dockLayoutInitialized = true;

        boolean vert = ExternalDisplayLogic.isVerticalDock(norm);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) dockCapsule.getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(norm)) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(dp(12), dp(8), dp(12), dp(8));
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(norm)) {
            lp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
            lp.setMargins(dp(8), dp(12), dp(8), dp(12));
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(norm)) {
            lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            lp.setMargins(dp(8), dp(12), dp(8), dp(12));
        } else {
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.setMargins(dp(12), dp(8), dp(12), dp(8));
        }
        dockCapsule.setLayoutParams(lp);

        dockContainer.setOrientation(vert ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        dockContainer.setPadding(
            vert ? dp(5) : dp(7),
            vert ? dp(7) : dp(5),
            vert ? dp(5) : dp(7),
            vert ? dp(7) : dp(5));

        if (dockLauncherDivider != null) {
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                vert ? dp(28) : Math.max(1, dp(1)),
                vert ? Math.max(1, dp(1)) : dp(28));
            if (vert) dlp.setMargins(0, dp(4), 0, dp(4));
            else dlp.setMargins(dp(4), 0, dp(4), 0);
            dockLauncherDivider.setLayoutParams(dlp);
        }

        rebuildDockLauncherTile();

        if (emptyOverlay != null) {
            int baseH = dp(24);
            int baseV = dp(20);
            int reserve = dp(76);
            emptyOverlay.setPadding(
                ExternalDisplayLogic.DOCK_POS_LEFT.equals(norm) ? baseH + reserve : baseH,
                ExternalDisplayLogic.DOCK_POS_TOP.equals(norm) ? baseV + reserve : baseV,
                ExternalDisplayLogic.DOCK_POS_RIGHT.equals(norm) ? baseH + reserve : baseH,
                ExternalDisplayLogic.DOCK_POS_BOTTOM.equals(norm) ? baseV + reserve : baseV);
        }

        ViewGroup wantScroll = vert ? dockVScroll : dockHScroll;
        if (dockItems.getParent() != wantScroll) {
            if (dockItems.getParent() instanceof ViewGroup) {
                ((ViewGroup) dockItems.getParent()).removeView(dockItems);
            }
            dockItems.setOrientation(vert ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            dockItems.setGravity(Gravity.CENTER);
            dockItems.setPadding(0, 0, 0, 0);
            wantScroll.addView(dockItems, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        dockHScroll.setVisibility(vert ? View.GONE : View.VISIBLE);
        dockVScroll.setVisibility(vert ? View.VISIBLE : View.GONE);

        if (startMenu != null) startMenu.applyDockPosition(norm);

        if (attachedToController) {
            refreshWindowDock();
        } else {
            updateDockVisibility();
        }
    }

    private void rebuildDockLauncherTile() {
        if (dockLauncherTile == null) return;
        boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        boolean active = isStartMenuOpen();
        dockLauncherTile.removeAllViews();
        dockLauncherTile.setOrientation(vert ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        dockLauncherTile.setGravity(Gravity.CENTER);
        if (vert) {
            dockLauncherTile.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            dockLauncherTile.setPadding(dp(4), dp(4), dp(4), dp(4));
        } else {
            dockLauncherTile.setPadding(dp(5), dp(4), dp(5), dp(4));
        }
        dockLauncherTile.setBackground(makeDockTileBg(active));

        View activeDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.RECTANGLE);
        dotBg.setCornerRadius(dp(999));
        dotBg.setColor(0xFF60A5FA);
        activeDot.setBackground(dotBg);
        activeDot.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        activeDot.setFocusable(false);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
            vert ? dp(3) : dp(10),
            vert ? dp(10) : dp(3));

        LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setGravity(Gravity.CENTER_HORIZONTAL);
        contentCol.setFocusable(false);
        contentCol.setFocusableInTouchMode(false);

        int iconSize = dp(38);
        int iconBoxSize = dp(40);
        int iconStrokePx = Math.max(1, Math.round(0.5f * getResources().getDisplayMetrics().density));

        FrameLayout iconBox = new FrameLayout(this);
        iconBox.setFocusable(false);

        FrameLayout iconFrame = new FrameLayout(this);
        GradientDrawable frameBg = new GradientDrawable();
        frameBg.setShape(GradientDrawable.RECTANGLE);
        frameBg.setCornerRadius(dp(9));
        frameBg.setColor(active ? 0x383B82F6 : 0x1EFFFFFF);
        frameBg.setStroke(iconStrokePx, active ? 0x8060A5FA : 0x30FFFFFF);
        iconFrame.setBackground(frameBg);
        iconFrame.setFocusable(false);

        ImageView iv = new ImageView(this);
        iv.setImageResource(R.drawable.ic_apps);
        iv.setImageTintList(ColorStateList.valueOf(active ? Color.WHITE : 0xFFE5E7EB));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(9), dp(9), dp(9), dp(9));
        iv.setFocusable(false);
        iconFrame.addView(iv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        iconBox.addView(iconFrame, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));
        contentCol.addView(iconBox, new LinearLayout.LayoutParams(iconBoxSize, iconBoxSize));

        TextView tv = new TextView(this);
        tv.setText(I18n.t(S.ext_dock_apps));
        tv.setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(50));
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setFocusable(false);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tvLp.topMargin = dp(2);
        contentCol.addView(tv, tvLp);

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(dockPos)) {
            dotLp.bottomMargin = dp(3);
            dockLauncherTile.addView(activeDot, dotLp);
            dockLauncherTile.addView(contentCol, colLp);
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(dockPos)) {
            dotLp.rightMargin = dp(3);
            dockLauncherTile.addView(activeDot, dotLp);
            dockLauncherTile.addView(contentCol, colLp);
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(dockPos)) {
            dotLp.leftMargin = dp(3);
            dockLauncherTile.addView(contentCol, colLp);
            dockLauncherTile.addView(activeDot, dotLp);
        } else {
            dotLp.topMargin = dp(3);
            dockLauncherTile.addView(contentCol, colLp);
            dockLauncherTile.addView(activeDot, dotLp);
        }
    }

    private void updateDockGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29 || dockCapsule == null) return;
        if (!ExternalDisplayLogic.isVerticalDock(dockPos) || dockCapsule.getVisibility() != View.VISIBLE) {
            dockCapsule.setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int w = dockCapsule.getWidth();
        int h = dockCapsule.getHeight();
        if (w <= 0 || h <= 0) {
            dockCapsule.setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int maxH = dp(200);
        int top = h > maxH ? (h - maxH) / 2 : 0;
        int bottom = Math.min(h, top + maxH);
        dockCapsule.setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, top, w, bottom)));
    }

    private Drawable makeDockTileBg(boolean active) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setCornerRadius(dp(12));
        mask.setColor(Color.WHITE);
        Drawable content = active ? makeRoundBg(0x2E3B82F6, 0x8060A5FA, 12) : null;
        return new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), content, mask);
    }

    private void refreshWindowDock() {
        if (dockItems == null || emptyOverlay == null) return;
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(null);
        wins.sort((a, b) -> Integer.compare(a.winId, b.winId));

        boolean empty = wins.isEmpty();
        emptyOverlay.setVisibility(empty && activeWinId <= 0 ? View.VISIBLE : View.GONE);
        if (dockLauncherDivider != null) {
            dockLauncherDivider.setVisibility(empty ? View.GONE : View.VISIBLE);
        }
        if (dockScrollHost != null) {
            dockScrollHost.setVisibility(empty ? View.GONE : View.VISIBLE);
        }

        final boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        final int prevScrollX = dockHScroll != null ? dockHScroll.getScrollX() : 0;
        final int prevScrollY = dockVScroll != null ? dockVScroll.getScrollY() : 0;
        final boolean activeChanged = activeWinId > 0 && activeWinId != lastScrolledActiveWinId;
        lastScrolledActiveWinId = activeWinId;

        List<ExternalDisplayLogic.DockWindowInfo> dockInfos = new ArrayList<>(wins.size());
        for (int i = 0; i < wins.size(); i++) {
            WaylandServer.WindowSnapshot w = wins.get(i);
            dockInfos.add(new ExternalDisplayLogic.DockWindowInfo(
                w.winId,
                w.title,
                w.appId,
                w.appKey,
                w.parentWinId,
                w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE,
                w.winId == activeWinId));
        }
        List<String> labels = ExternalDisplayLogic.computeDockLabels(dockInfos);

        dockItems.removeAllViews();
        View activeTile = null;
        int monoSize = dp(40);
        int iconSize = dp(38);
        int iconBoxSize = dp(40);
        int iconStrokePx = Math.max(1, Math.round(0.5f * getResources().getDisplayMetrics().density));

        for (int i = 0; i < wins.size(); i++) {
            final WaylandServer.WindowSnapshot w = wins.get(i);
            final ExternalDisplayLogic.DockWindowInfo info = dockInfos.get(i);
            final boolean active = info.isActive;
            final String shortLabel = i < labels.size() ? labels.get(i) : ("#" + w.winId);
            final String fullTitle = !w.title.isEmpty() ? w.title
                : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));

            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(vert ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            if (vert) {
                tile.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
                tile.setPadding(dp(4), dp(4), dp(4), dp(4));
            } else {
                tile.setPadding(dp(5), dp(4), dp(5), dp(4));
            }
            tile.setBackground(makeDockTileBg(active));
            tile.setAlpha(w.closeRequested ? 0.5f : 1.0f);
            tile.setClickable(true);
            tile.setLongClickable(true);
            tile.setFocusable(false);
            tile.setFocusableInTouchMode(false);
            tile.setContentDescription(fullTitle);

            /* macOS outer-edge active pill dot (space-reserved via VISIBLE/INVISIBLE) */
            View activeDot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.RECTANGLE);
            dotBg.setCornerRadius(dp(999));
            dotBg.setColor(0xFF60A5FA);
            activeDot.setBackground(dotBg);
            activeDot.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            activeDot.setFocusable(false);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                vert ? dp(3) : dp(10),
                vert ? dp(10) : dp(3));

            LinearLayout contentCol = new LinearLayout(this);
            contentCol.setOrientation(LinearLayout.VERTICAL);
            contentCol.setGravity(Gravity.CENTER_HORIZONTAL);
            contentCol.setFocusable(false);
            contentCol.setFocusableInTouchMode(false);

            FrameLayout iconBox = new FrameLayout(this);
            iconBox.setFocusable(false);
            iconBox.setFocusableInTouchMode(false);

            FrameLayout iconFrame = new FrameLayout(this);
            GradientDrawable frameBg = new GradientDrawable();
            frameBg.setShape(GradientDrawable.RECTANGLE);
            frameBg.setCornerRadius(dp(9));
            frameBg.setColor(0x12FFFFFF);
            frameBg.setStroke(iconStrokePx, 0x24FFFFFF);
            iconFrame.setBackground(frameBg);
            iconFrame.setFocusable(false);

            ImageView iv = new ImageView(this);
            Bitmap bmp = w.icon != null
                ? w.icon
                : AppCatalog.getOrMakeMonogram(ExternalDisplayLogic.dockMonogramSeed(info), monoSize);
            iv.setImageBitmap(bmp);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            UiKit.clipRounded(iv, dp(9));
            iv.setFocusable(false);
            iconFrame.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            iconBox.addView(iconFrame, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));

            if (w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE) {
                View modalDot = new View(this);
                GradientDrawable mdBg = new GradientDrawable();
                mdBg.setShape(GradientDrawable.OVAL);
                mdBg.setColor(0xFFA78BFA);
                mdBg.setStroke(dp(1), 0xFF141821);
                modalDot.setBackground(mdBg);
                modalDot.setFocusable(false);
                iconBox.addView(modalDot, new FrameLayout.LayoutParams(
                    dp(8), dp(8), Gravity.TOP | Gravity.END));
            }

            contentCol.addView(iconBox, new LinearLayout.LayoutParams(iconBoxSize, iconBoxSize));

            TextView tv = new TextView(this);
            tv.setText(shortLabel);
            tv.setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(50));
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setFocusable(false);
            LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tvLp.topMargin = dp(2);
            contentCol.addView(tv, tvLp);

            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);

            if (ExternalDisplayLogic.DOCK_POS_TOP.equals(dockPos)) {
                dotLp.bottomMargin = dp(3);
                tile.addView(activeDot, dotLp);
                tile.addView(contentCol, colLp);
            } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(dockPos)) {
                dotLp.rightMargin = dp(3);
                tile.addView(activeDot, dotLp);
                tile.addView(contentCol, colLp);
            } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(dockPos)) {
                dotLp.leftMargin = dp(3);
                tile.addView(contentCol, colLp);
                tile.addView(activeDot, dotLp);
            } else { /* DOCK_POS_BOTTOM */
                dotLp.topMargin = dp(3);
                tile.addView(contentCol, colLp);
                tile.addView(activeDot, dotLp);
            }

            final int wid = w.winId;
            tile.setOnClickListener(v -> ExternalDisplayController.getInstance().switchToWindow(wid));
            tile.setOnLongClickListener(v -> {
                showDockWindowMenu(v, w, info);
                return true;
            });

            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                if (vert) tlp.topMargin = dp(4);
                else tlp.setMarginStart(dp(4));
            }
            dockItems.addView(tile, tlp);
            if (active) activeTile = tile;
        }

        updateDockVisibility();

        final View targetActiveTile = activeChanged ? activeTile : null;
        final View scroller = vert ? dockVScroll : dockHScroll;
        if (scroller != null && dockItems.getChildCount() > 0) {
            scroller.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (vert) {
                    dockVScroll.scrollTo(0, prevScrollY);
                    if (targetActiveTile != null && targetActiveTile.getParent() == dockItems) {
                        int viewH = dockVScroll.getHeight();
                        int curY = dockVScroll.getScrollY();
                        int top = targetActiveTile.getTop();
                        int bot = targetActiveTile.getBottom();
                        if (viewH > 0) {
                            if (top < curY) {
                                dockVScroll.smoothScrollTo(0, Math.max(0, top - dp(8)));
                            } else if (bot > curY + viewH) {
                                dockVScroll.smoothScrollTo(0, Math.max(0, bot - viewH + dp(8)));
                            }
                        }
                    }
                } else {
                    dockHScroll.scrollTo(prevScrollX, 0);
                    if (targetActiveTile != null && targetActiveTile.getParent() == dockItems) {
                        int viewW = dockHScroll.getWidth();
                        int curX = dockHScroll.getScrollX();
                        int left = targetActiveTile.getLeft();
                        int right = targetActiveTile.getRight();
                        if (viewW > 0) {
                            if (left < curX) {
                                dockHScroll.smoothScrollTo(Math.max(0, left - dp(8)), 0);
                            } else if (right > curX + viewW) {
                                dockHScroll.smoothScrollTo(Math.max(0, right - viewW + dp(8)), 0);
                            }
                        }
                    }
                }
            });
        }
    }

    private boolean isStartMenuOpen() {
        return startMenu != null && startMenu.isShowing();
    }

    private int computeDockClearancePx() {
        if (dockCapsule == null || dockCapsule.getVisibility() != View.VISIBLE) return 0;
        boolean vert = ExternalDisplayLogic.isVerticalDock(dockPos);
        int size = vert ? dockCapsule.getWidth() : dockCapsule.getHeight();
        return size > 0 ? (size + dp(8)) : 0;
    }

    private void dismissStartMenu() {
        if (startMenu != null && startMenu.isShowing()) {
            startMenu.dismiss();
        }
    }

    private void handleStartMenuVisibilityChanged(boolean open) {
        rebuildDockLauncherTile();
        syncGamepadFocus(!open && hasWindowFocus());
        if (open) {
            dismissDockMenu();
            dismissAudioMenu();
            if (pointerCaptureActive && !mouseCapturePaused) {
                restoreCaptureOnStartMenuClose = true;
                releasePointerCaptureLocally();
            }
        } else {
            if (trackpadView != null && !isFinishing() && !isDestroyed()) {
                trackpadView.requestFocus();
            }
            if (restoreCaptureOnStartMenuClose) {
                restoreCaptureOnStartMenuClose = false;
                if (resumed && hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
                    maybeRequestMouseCapture(false);
                }
            }
        }
    }

    private String resolveActiveWindowInstanceId() {
        if (activeWinId <= 0) return "";
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(null);
        for (WaylandServer.WindowSnapshot w : wins) {
            if (w.winId == activeWinId && !w.instanceId.isEmpty()) {
                return w.instanceId;
            }
        }
        return "";
    }

    private void clearMatchedPendingStartLaunches(String instId, String appId) {
        long now = SystemClock.uptimeMillis();
        for (int i = pendingStartLaunches.size() - 1; i >= 0; i--) {
            PendingStartLaunch psl = pendingStartLaunches.valueAt(i);
            if (psl == null || (now - psl.launchedAtMs) > 30_000L) {
                pendingStartLaunches.removeAt(i);
                continue;
            }
            int score = DesktopLogic.matchWindowScore(
                instId, "", appId, psl.instId, psl.app.key, psl.app.wmClass, psl.app.execBase);
            if (score > 0) {
                pendingStartLaunches.removeAt(i);
            }
        }
    }

    private void launchAppFromStartMenu(Instance inst, AppCatalog.LinuxApp app) {
        if (inst == null || app == null || isFinishing() || isDestroyed()) return;
        if (app.terminal) {
            startActivity(TerminalActivity.buildDedicatedIntent(this, inst.id, app.key));
            return;
        }
        if (WaylandServer.launchPendingBalWindow(this, inst.id, app.key, app.wmClass, app.execBase)) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        for (int i = pendingStartLaunches.size() - 1; i >= 0; i--) {
            PendingStartLaunch stale = pendingStartLaunches.valueAt(i);
            if (stale == null || (now - stale.launchedAtMs) > 30_000L) {
                pendingStartLaunches.removeAt(i);
            }
        }
        int token = LinuxService.nextLaunchToken();
        pendingStartLaunches.put(token, new PendingStartLaunch(inst.id, app, now));
        LinuxService.launchApp(this, inst.id, app.key, token);
        Toast.makeText(this, I18n.t(S.launch_starting, app.name), Toast.LENGTH_SHORT).show();
    }

    private void openOronixMain() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    private void openExternalDisplaySettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_EXT_DISPLAY));
    }

    private void openAudioOutputSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_AUDIO_OUTPUT));
    }

    private void dismissAudioMenu() {
        PopupWindow pw = activeAudioMenu;
        activeAudioMenu = null;
        activeAudioMenuCard = null;
        activeAudioMenuContent = null;
        lastAudioMenuSig = null;
        if (pw != null) {
            try {
                if (pw.isShowing()) pw.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    private String computeAudioMenuSignature() {
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean isOverridden = res != null && res.routeOverridden;
        boolean isActive = res != null && res.hasActiveStreams;
        int status = res != null ? res.status : AudioOutputLogic.STATUS_AUTO;
        int matchedId = (res != null && res.matchedDevice != null) ? res.matchedDevice.id : 0;
        int actualId = (res != null && res.actualDevice != null) ? res.actualDevice.id : 0;
        String actualLabel = aoc.currentActualRouteLabel();
        StringBuilder sb = new StringBuilder(128);
        sb.append(isOverridden ? '1' : '0')
            .append('|').append(isActive ? '1' : '0')
            .append('|').append(status)
            .append('|').append(matchedId)
            .append('|').append(actualId)
            .append('|').append(actualLabel)
            .append('|').append(pref != null ? pref.mode : "")
            .append('|').append(pref != null ? pref.deviceKey : "")
            .append('|').append(pref != null ? pref.deviceLabel : "");
        if (devices != null) {
            sb.append('|').append(devices.size());
            for (AudioOutputLogic.DeviceSpec d : devices) {
                sb.append(';').append(d.id)
                    .append(',').append(d.type)
                    .append(',').append(AudioOutputController.devicePrimaryLabel(d))
                    .append(',').append(AudioOutputController.deviceSubtitle(d));
            }
        }
        return sb.toString();
    }

    private void toggleAudioMenu() {
        if (activeAudioMenu != null && activeAudioMenu.isShowing()) {
            dismissAudioMenu();
            return;
        }
        showAudioMenu();
    }

    private void showAudioMenu() {
        if (audioBtn == null || topBar == null || root == null
                || !root.isAttachedToWindow() || root.getWindowToken() == null
                || isFinishing() || isDestroyed()) {
            return;
        }
        dismissDockMenu();
        dismissStartMenu();
        dismissAudioMenu();

        AudioOutputController.getInstance().refreshNow(this);
        syncAudioButton();

        int rootW = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(280), Math.max(dp(224), rootW - dp(24)));

        View decor = getWindow() != null ? getWindow().getDecorView() : root;
        int winW = decor.getWidth() > 0 ? decor.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : getResources().getDisplayMetrics().heightPixels;

        int[] topLoc = new int[2];
        topBar.getLocationInWindow(topLoc);
        int anchorBottom = topLoc[1] + topBar.getHeight();
        int[] btnLoc = new int[2];
        audioBtn.getLocationInWindow(btnLoc);

        int margin = dp(10);
        int gap = dp(6);
        int maxPopH = Math.max(dp(160), winH - root.getPaddingBottom() - anchorBottom - gap - margin);

        FrameLayout card = new FrameLayout(this);
        card.setBackground(makeRoundBg(0xF2161A24, 0x38FFFFFF, 16));
        card.setElevation(dp(12));
        UiKit.clipRounded(card, dp(16));

        ScrollView scroll = new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setFocusable(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        lastAudioMenuSig = computeAudioMenuSignature();
        populateAudioMenuContent(content);
        scroll.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxPopH, View.MeasureSpec.AT_MOST));
        int popH = Math.min(card.getMeasuredHeight(), maxPopH);

        int x = btnLoc[0] + audioBtn.getWidth() - cardWidth;
        int minX = root.getPaddingLeft() + margin;
        int maxX = Math.max(minX, winW - root.getPaddingRight() - cardWidth - margin);
        x = Math.max(minX, Math.min(maxX, x));
        int anchorY = anchorBottom + gap;
        int maxY = Math.max(root.getPaddingTop() + margin, winH - root.getPaddingBottom() - popH - margin);
        int y = Math.min(anchorY, maxY);

        PopupWindow pw = new PopupWindow(card, cardWidth, popH, true);
        pw.setFocusable(true);
        pw.setOutsideTouchable(true);
        pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pw.setElevation(dp(12));
        pw.setOnDismissListener(() -> {
            if (activeAudioMenu == pw) {
                activeAudioMenu = null;
                activeAudioMenuCard = null;
                activeAudioMenuContent = null;
                lastAudioMenuSig = null;
            }
        });

        activeAudioMenu = pw;
        activeAudioMenuCard = card;
        activeAudioMenuContent = content;
        activeAudioMenuWidth = cardWidth;
        activeAudioMenuX = x;
        activeAudioMenuAnchorY = anchorY;
        activeAudioMenuMaxH = maxPopH;
        try {
            pw.showAtLocation(root, Gravity.NO_GRAVITY, x, y);
        } catch (Throwable ignored) {
            dismissAudioMenu();
        }
    }

    private void refreshAudioMenuIfShowing() {
        PopupWindow pw = activeAudioMenu;
        if (isFinishing() || isDestroyed() || root == null || !root.isAttachedToWindow()
                || pw == null || !pw.isShowing()
                || activeAudioMenuCard == null || activeAudioMenuContent == null) {
            return;
        }
        String sig = computeAudioMenuSignature();
        if (sig.equals(lastAudioMenuSig)) return;
        lastAudioMenuSig = sig;
        populateAudioMenuContent(activeAudioMenuContent);
        activeAudioMenuCard.measure(
            View.MeasureSpec.makeMeasureSpec(activeAudioMenuWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(activeAudioMenuMaxH, View.MeasureSpec.AT_MOST));
        int newPopH = Math.min(activeAudioMenuCard.getMeasuredHeight(), activeAudioMenuMaxH);
        View decor = getWindow() != null ? getWindow().getDecorView() : root;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : getResources().getDisplayMetrics().heightPixels;
        int margin = dp(10);
        int maxY = Math.max(root.getPaddingTop() + margin, winH - root.getPaddingBottom() - newPopH - margin);
        int newY = Math.min(activeAudioMenuAnchorY, maxY);
        try {
            pw.update(activeAudioMenuX, newY, activeAudioMenuWidth, newPopH);
        } catch (Throwable ignored) {
            dismissAudioMenu();
        }
    }

    private void populateAudioMenuContent(LinearLayout content) {
        content.removeAllViews();
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        String actualLabel = aoc.currentActualRouteLabel();

        boolean isOverridden = res != null && res.routeOverridden;
        boolean isOffline = res != null && res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED;
        boolean isMatched = res != null && res.status == AudioOutputLogic.STATUS_MATCHED;
        boolean isActive = res != null && res.hasActiveStreams;

        /* 1. Header */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(12), dp(10));

        ImageView hIcon = new ImageView(this);
        hIcon.setImageResource(R.drawable.ic_audio);
        int iconTint = (isOverridden || isOffline) ? 0xFFFBBF24
            : (isMatched ? 0xFF93C5FD : 0xFFE5E7EB);
        hIcon.setImageTintList(ColorStateList.valueOf(iconTint));
        LinearLayout.LayoutParams hilp = new LinearLayout.LayoutParams(dp(20), dp(20));
        hilp.setMarginEnd(dp(10));
        header.addView(hIcon, hilp);

        LinearLayout hText = new LinearLayout(this);
        hText.setOrientation(LinearLayout.VERTICAL);

        TextView hTitle = new TextView(this);
        hTitle.setText(I18n.t(S.audio_menu_title));
        hTitle.setTextColor(Color.WHITE);
        hTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hTitle.setTypeface(Typeface.DEFAULT_BOLD);
        hTitle.setSingleLine(true);
        hTitle.setEllipsize(TextUtils.TruncateAt.END);
        hTitle.setIncludeFontPadding(false);
        hText.addView(hTitle);

        String statusText;
        int statusColor;
        if (isOverridden) {
            statusText = !actualLabel.isEmpty()
                ? I18n.t(S.audio_status_overridden, actualLabel)
                : I18n.t(S.audio_status_overridden_generic);
            statusColor = 0xFFFBBF24;
        } else if (isOffline) {
            statusText = I18n.t(S.audio_status_offline_wait, AudioOutputController.savedPreferenceDisplayLabel(pref));
            statusColor = 0xFFFBBF24;
        } else if (isActive && !actualLabel.isEmpty()) {
            statusText = I18n.t(S.audio_status_playing_on, actualLabel);
            statusColor = 0xFF86EFAC;
        } else {
            statusText = I18n.t(S.audio_menu_instant_hint);
            statusColor = 0xFF9CA3AF;
        }
        TextView hSub = new TextView(this);
        hSub.setText(statusText);
        hSub.setTextColor(statusColor);
        hSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        hSub.setMaxLines(2);
        hSub.setEllipsize(TextUtils.TruncateAt.END);
        hSub.setIncludeFontPadding(false);
        LinearLayout.LayoutParams hslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hslp.topMargin = dp(3);
        hText.addView(hSub, hslp);

        header.addView(hText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        content.addView(header);
        content.addView(makeDockMenuDivider());

        /* 2. Auto (Follow System) */
        boolean autoSelected = pref == null || pref.isAuto();
        content.addView(buildAudioMenuOptionRow(
            I18n.t(S.audio_auto_title), "", autoSelected, false, false, () -> {
                aoc.selectAuto(this);
                Toast.makeText(this, I18n.t(S.audio_toast_switched, I18n.t(S.audio_auto_title)),
                    Toast.LENGTH_SHORT).show();
                dismissAudioMenu();
            }));

        /* 3. Connected usable output devices (Built-in Speaker first) */
        content.addView(makeDockMenuDivider());
        if (devices == null || devices.isEmpty()) {
            TextView emptyTv = new TextView(this);
            emptyTv.setText(I18n.t(S.audio_no_devices_short));
            emptyTv.setTextColor(0xFF9CA3AF);
            emptyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            emptyTv.setPadding(dp(12), dp(10), dp(12), dp(10));
            content.addView(emptyTv);
        } else {
            for (AudioOutputLogic.DeviceSpec d : devices) {
                final String label = AudioOutputController.devicePrimaryLabel(d);
                final String sub = AudioOutputController.deviceSubtitle(d);
                boolean selected = !autoSelected && res != null && res.matchedDevice != null
                    && res.matchedDevice.id == d.id;
                boolean isLive = isActive && res.actualDevice != null && res.actualDevice.id == d.id;
                content.addView(buildAudioMenuOptionRow(
                    label, sub, selected, isLive, selected && isOverridden, () -> {
                        aoc.selectDevice(this, d);
                        Toast.makeText(this, I18n.t(S.audio_toast_switched, label),
                            Toast.LENGTH_SHORT).show();
                        dismissAudioMenu();
                    }));
            }
        }

        /* 4. Footer: Audio settings… */
        content.addView(makeDockMenuDivider());
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setMinimumHeight(dp(40));
        footer.setPadding(dp(12), dp(8), dp(12), dp(8));
        footer.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT, 0x26FFFFFF, 0f));
        footer.setClickable(true);

        ImageView fIcon = new ImageView(this);
        fIcon.setImageResource(R.drawable.ic_settings);
        fIcon.setImageTintList(ColorStateList.valueOf(0xFF9CA3AF));
        LinearLayout.LayoutParams filp = new LinearLayout.LayoutParams(dp(15), dp(15));
        filp.setMarginEnd(dp(10));
        footer.addView(fIcon, filp);

        TextView fLabel = new TextView(this);
        fLabel.setText(I18n.t(S.audio_menu_settings));
        fLabel.setTextColor(0xFFD1D5DB);
        fLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        fLabel.setTypeface(UiKit.SANS_MED);
        fLabel.setSingleLine(true);
        fLabel.setEllipsize(TextUtils.TruncateAt.END);
        fLabel.setIncludeFontPadding(false);
        footer.addView(fLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        footer.setOnClickListener(v -> {
            dismissAudioMenu();
            openAudioOutputSettings();
        });
        content.addView(footer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout buildAudioMenuOptionRow(String title, String subtitle, boolean selected,
                                                 boolean isLive, boolean warnTint, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(42));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        int bgColor = selected ? (warnTint ? 0x24F59E0B : 0x223B82F6) : Color.TRANSPARENT;
        row.setBackground(UiKit.rippleRound(this, bgColor, 0x26FFFFFF, 0f));
        row.setClickable(true);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(selected ? Color.WHITE : 0xFFF3F4F6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        t.setTypeface(selected ? Typeface.DEFAULT_BOLD : UiKit.SANS_MED);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        texts.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(subtitle);
            sub.setTextColor(0xFF9CA3AF);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setIncludeFontPadding(false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(2);
            texts.addView(sub, slp);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isLive) {
            TextView livePill = new TextView(this);
            livePill.setText(I18n.t(S.audio_badge_live));
            livePill.setTextColor(0xFFBBF7D0);
            livePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            livePill.setTypeface(Typeface.DEFAULT_BOLD);
            livePill.setSingleLine(true);
            livePill.setIncludeFontPadding(false);
            livePill.setPadding(dp(7), dp(2), dp(7), dp(2));
            livePill.setBackground(makeRoundBg(0x2E22C55E, 0x804ADE80, 999));
            LinearLayout.LayoutParams lplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lplp.setMarginStart(dp(8));
            row.addView(livePill, lplp);
        }

        if (selected) {
            ImageView chk = new ImageView(this);
            chk.setImageResource(R.drawable.ic_check);
            chk.setImageTintList(ColorStateList.valueOf(warnTint ? 0xFFFBBF24 : 0xFF60A5FA));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(16), dp(16));
            clp.setMarginStart(dp(8));
            row.addView(chk, clp);
        }

        row.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void dismissDockMenu() {
        PopupWindow pw = activeDockMenu;
        activeDockMenu = null;
        if (pw != null) {
            try {
                if (pw.isShowing()) pw.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    private View makeDockMenuDivider() {
        View d = new View(this);
        d.setBackgroundColor(0x22FFFFFF);
        d.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return d;
    }

    private void executeDockAction(ExternalDisplayLogic.DockMenuAction act, int winId) {
        if (act == null || !act.enabled) return;
        if (act.id == ExternalDisplayLogic.DOCK_ACT_SWITCH) {
            ExternalDisplayController.getInstance().switchToWindow(winId);
            return;
        }
        if (act.id == ExternalDisplayLogic.DOCK_ACT_CLOSE) {
            WaylandServer.requestClose(winId);
        }
    }

    private void showDockWindowMenu(View anchor, WaylandServer.WindowSnapshot w,
                                    ExternalDisplayLogic.DockWindowInfo info) {
        if (anchor == null || w == null || info == null || root == null
                || isFinishing() || isDestroyed()) {
            return;
        }
        dismissDockMenu();
        dismissAudioMenu();

        int rootW = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(264), Math.max(dp(208), rootW - dp(24)));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundBg(0xF2161A24, 0x38FFFFFF, 16));
        card.setElevation(dp(12));
        UiKit.clipRounded(card, dp(16));

        /* 1. Header: 24dp rounded icon + full title (maxLines=2) + optional appId & violet modal pill */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(12), dp(10));

        ImageView hIcon = new ImageView(this);
        Bitmap bmp = w.icon != null
            ? w.icon
            : AppCatalog.getOrMakeMonogram(ExternalDisplayLogic.dockMonogramSeed(info), dp(40));
        hIcon.setImageBitmap(bmp);
        hIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        UiKit.clipRounded(hIcon, dp(6));
        LinearLayout.LayoutParams hilp = new LinearLayout.LayoutParams(dp(24), dp(24));
        hilp.setMarginEnd(dp(10));
        header.addView(hIcon, hilp);

        LinearLayout hText = new LinearLayout(this);
        hText.setOrientation(LinearLayout.VERTICAL);

        String fullTitle = !w.title.isEmpty() ? w.title
            : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));
        TextView hTitle = new TextView(this);
        hTitle.setText(fullTitle);
        hTitle.setTextColor(Color.WHITE);
        hTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hTitle.setTypeface(Typeface.DEFAULT_BOLD);
        hTitle.setMaxLines(2);
        hTitle.setEllipsize(TextUtils.TruncateAt.END);
        hTitle.setIncludeFontPadding(false);
        hText.addView(hTitle);

        boolean hasAppId = !w.appId.isEmpty();
        if (hasAppId || info.isModal) {
            LinearLayout metaRow = new LinearLayout(this);
            metaRow.setOrientation(LinearLayout.HORIZONTAL);
            metaRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mrlp.topMargin = dp(3);

            if (hasAppId) {
                TextView aidTv = new TextView(this);
                aidTv.setText(w.appId);
                aidTv.setTextColor(0xFF9CA3AF);
                aidTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                aidTv.setSingleLine(true);
                aidTv.setEllipsize(TextUtils.TruncateAt.END);
                aidTv.setIncludeFontPadding(false);
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    info.isModal ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    info.isModal ? 1f : 0f);
                if (info.isModal) alp.setMarginEnd(dp(6));
                metaRow.addView(aidTv, alp);
            }
            if (info.isModal) {
                TextView badge = new TextView(this);
                badge.setText(I18n.t(S.tasks_badge_modal_win));
                badge.setTextColor(0xFFEDE9FE);
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setSingleLine(true);
                badge.setIncludeFontPadding(false);
                badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                badge.setBackground(makeRoundBg(0xFF6D28D9, 0xFFA78BFA, 999));
                metaRow.addView(badge, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            hText.addView(metaRow, mrlp);
        }
        header.addView(hText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(header);
        card.addView(makeDockMenuDivider());

        /* 2. Action rows (DOCK_GROUP_WINDOW / DOCK_GROUP_DANGER), extensible loop */
        List<ExternalDisplayLogic.DockMenuAction> actions =
            ExternalDisplayLogic.buildDockWindowActions(info);
        int prevGroup = -1;
        for (int i = 0; i < actions.size(); i++) {
            final ExternalDisplayLogic.DockMenuAction act = actions.get(i);
            String rowLabel;
            int rowIconRes;
            if (act.id == ExternalDisplayLogic.DOCK_ACT_SWITCH) {
                rowLabel = I18n.t(S.ext_dock_switch);
                rowIconRes = R.drawable.ic_display;
            } else if (act.id == ExternalDisplayLogic.DOCK_ACT_CLOSE) {
                rowLabel = I18n.t(S.tasks_close_win);
                rowIconRes = R.drawable.ic_close;
            } else {
                if (act.payload.isEmpty()) continue;
                rowLabel = act.payload;
                rowIconRes = 0;
            }
            if (prevGroup >= 0 && prevGroup != act.group) {
                card.addView(makeDockMenuDivider());
            }
            prevGroup = act.group;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(42));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            row.setBackground(UiKit.rippleRound(this, Color.TRANSPARENT,
                act.destructive ? 0x33EF4444 : 0x26FFFFFF, 0f));
            row.setEnabled(act.enabled);
            row.setClickable(act.enabled);
            row.setAlpha(act.enabled ? 1f : 0.45f);

            int fgColor = act.destructive ? 0xFFF87171 : 0xFFF3F4F6;
            if (rowIconRes != 0) {
                ImageView rIcon = new ImageView(this);
                rIcon.setImageResource(rowIconRes);
                rIcon.setImageTintList(ColorStateList.valueOf(fgColor));
                LinearLayout.LayoutParams rilp = new LinearLayout.LayoutParams(dp(16), dp(16));
                rilp.setMarginEnd(dp(10));
                row.addView(rIcon, rilp);
            }
            TextView rLabel = new TextView(this);
            rLabel.setText(rowLabel);
            rLabel.setTextColor(fgColor);
            rLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            rLabel.setTypeface(UiKit.SANS_MED);
            rLabel.setSingleLine(true);
            rLabel.setEllipsize(TextUtils.TruncateAt.END);
            rLabel.setIncludeFontPadding(false);
            row.addView(rLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (act.id == ExternalDisplayLogic.DOCK_ACT_SWITCH && act.checked) {
                TextView activePill = new TextView(this);
                activePill.setText(I18n.t(S.ext_dock_active));
                activePill.setTextColor(0xFFDBEAFE);
                activePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                activePill.setTypeface(Typeface.DEFAULT_BOLD);
                activePill.setSingleLine(true);
                activePill.setIncludeFontPadding(false);
                activePill.setPadding(dp(7), dp(2), dp(7), dp(2));
                activePill.setBackground(makeRoundBg(0x2E3B82F6, 0x8060A5FA, 999));
                LinearLayout.LayoutParams aplp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                aplp.setMarginStart(dp(8));
                row.addView(activePill, aplp);
            }

            final int targetWinId = w.winId;
            row.setOnClickListener(v -> {
                dismissDockMenu();
                executeDockAction(act, targetWinId);
            });
            card.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        PopupWindow pw = new PopupWindow(card, cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pw.setFocusable(true);
        pw.setOutsideTouchable(true);
        pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pw.setElevation(dp(12));
        pw.setOnDismissListener(() -> {
            if (activeDockMenu == pw) activeDockMenu = null;
        });

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int popW = card.getMeasuredWidth();
        int popH = card.getMeasuredHeight();

        int[] ancLoc = new int[2];
        anchor.getLocationInWindow(ancLoc);
        int ancW = anchor.getWidth();
        int ancH = anchor.getHeight();

        int[] capLoc = new int[2];
        if (dockCapsule != null) dockCapsule.getLocationInWindow(capLoc);
        else { capLoc[0] = ancLoc[0]; capLoc[1] = ancLoc[1]; }
        int capW = dockCapsule != null ? dockCapsule.getWidth() : ancW;
        int capH = dockCapsule != null ? dockCapsule.getHeight() : ancH;

        View decor = getWindow() != null ? getWindow().getDecorView() : root;
        int winW = decor.getWidth() > 0 ? decor.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : getResources().getDisplayMetrics().heightPixels;
        int margin = dp(10);
        int gap = dp(8);

        int x;
        int y;
        String normPos = ExternalDisplayLogic.normalizeDockPos(dockPos);
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(normPos)) {
            x = ancLoc[0] + (ancW - popW) / 2;
            y = capLoc[1] + capH + gap;
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(normPos)) {
            x = capLoc[0] + capW + gap;
            y = ancLoc[1] + (ancH - popH) / 2;
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(normPos)) {
            x = capLoc[0] - popW - gap;
            y = ancLoc[1] + (ancH - popH) / 2;
        } else {
            x = ancLoc[0] + (ancW - popW) / 2;
            y = capLoc[1] - popH - gap;
        }

        int minX = root.getPaddingLeft() + margin;
        int maxX = Math.max(minX, winW - root.getPaddingRight() - popW - margin);
        int minY = root.getPaddingTop() + margin;
        int maxY = Math.max(minY, winH - root.getPaddingBottom() - popH - margin);
        x = Math.max(minX, Math.min(maxX, x));
        y = Math.max(minY, Math.min(maxY, y));

        activeDockMenu = pw;
        pw.showAtLocation(root, Gravity.NO_GRAVITY, x, y);
    }

    private void updateDockVisibility() {
        if (dockCapsule == null || dockItems == null) return;
        /* Always includes the pinned All Apps launcher tile (1 + open windows). */
        boolean hideForTablet = stylusController != null && stylusController.shouldHideDock();
        boolean show = !hideForTablet && ExternalDisplayLogic.shouldShowDock(
            1 + dockItems.getChildCount(), dockPos, isLandscape, imeVisible);
        int want = show ? View.VISIBLE : View.GONE;
        boolean visChanged = dockCapsule.getVisibility() != want;
        dockCapsule.setVisibility(want);
        if (!show) dismissDockMenu();
        if (visChanged && isStartMenuOpen()) startMenu.onConfigurationChanged();
        updateDockGestureExclusion();
        if (stylusController != null) {
            stylusController.recomputeActiveRect();
            if (trackpadView != null) trackpadView.invalidate();
        }
    }

    /* ======================== BACK HANDLING ======================== */

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null || isDestroyed()) return;
        OnBackInvokedCallback cb = this::handleBackAction;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        backCb = cb;
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb == null) return;
        try {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb);
        } catch (Throwable ignored) {}
        backCb = null;
    }

    private void handleBackAction() {
        if (isFinishing() || isDestroyed()) return;
        if (isStartMenuOpen()) {
            dismissStartMenu();
            return;
        }
        if (activeAudioMenu != null && activeAudioMenu.isShowing()) {
            dismissAudioMenu();
            return;
        }
        if (activeDockMenu != null && activeDockMenu.isShowing()) {
            dismissDockMenu();
            return;
        }
        if (activeWinId > 0 && hasOpenPopups() && WaylandServer.dismissPopups(activeWinId)) return;
        if (oledDimmed) {
            oledDimmed = false;
            applyOledDimState();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (lastBackExitMs > 0L && (now - lastBackExitMs) <= DOUBLE_BACK_EXIT_MS) {
            lastBackExitMs = 0L;
            ExternalDisplayController.getInstance().stopProjection(true);
        } else {
            lastBackExitMs = now;
            Toast.makeText(this, I18n.t(S.ext_double_back_exit), Toast.LENGTH_SHORT).show();
        }
    }

    /* ======================== WaylandImeHost ======================== */

    @Override public Activity getHostActivity() { return this; }
    @Override public int getImeWinId() { return activeWinId; }
    @Override public View getImeTargetView() { return trackpadView; }
    @Override public View getImeRootView() { return root; }
    @Override public void sendSyntheticKey(int evdev, boolean shift) { keyboard.sendSyntheticKey(evdev, shift); }
    @Override public boolean hasOpenPopups() {
        return ExternalDisplayController.getInstance().hasProjectedPopups()
            || (activeAudioMenu != null && activeAudioMenu.isShowing())
            || (activeDockMenu != null && activeDockMenu.isShowing());
    }
    @Override public float getImeCursorDensity() {
        return ExternalDisplayController.getInstance().externalDispPxPerLogicalPx();
    }
    @Override public void onImeButtonStateChanged(boolean suggestShow, boolean active,
                                                  boolean imeEnabled, boolean autoDisabled) {
        imeBtnActive = active;
        syncKbdButton();
    }
    @Override public boolean isExternalDisplayHost() { return true; }
    @Override public String getExternalHwKbdMode() { return Distro.getExtHwKbdMode(this); }

    /* ======================== WaylandKeyHost ======================== */

    @Override public int getKeyWinId() { return activeWinId; }
    @Override public boolean isImeTextEditor() { return ime.isTextEditor(); }
    @Override public boolean isWaylandImeEnabled() { return ime != null && ime.isWaylandImeEnabled(); }
    @Override public void commitImeKeyChars(String text) { ime.commitKeyChars(text); }
    @Override public boolean isPointerLockedOrCaptured() { return guestPointerLocked || pointerCaptureActive; }
    @Override public void onEscapePointerConstraint(long timeMs) { escapePointerConstraint(timeMs, true); }
    @Override public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return (lastMouseButtons & MotionEvent.BUTTON_BACK) != 0
                || (nowMs - lastMouseBackMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS;
        }
        if (keyCode == KeyEvent.KEYCODE_FORWARD) {
            return (lastMouseButtons & MotionEvent.BUTTON_FORWARD) != 0
                || (nowMs - lastMouseFwdMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS;
        }
        return false;
    }
    @Override public void onStylusEraserToggle() {
        if (stylusController != null) stylusController.toggleStylusEraser();
    }
    @Override public boolean onExternalAltTab(boolean reverse) {
        return ExternalDisplayController.getInstance().cycleWindow(reverse);
    }

    /* ======================== TouchpadHostCallback ======================== */

    @Override
    public void onProjectedWindowChanged(int winId, String title,
                                         int cachedImeState, int cachedImeHint,
                                         int cachedImePurpose, boolean cachedImeSuppressAuto,
                                         boolean cachedPointerLocked) {
        if (isFinishing() || isDestroyed()) return;
        long nowMs = SystemClock.uptimeMillis();
        int now = (int) nowMs;
        int prevWinId = activeWinId;
        if (activeWinId > 0 && activeWinId != winId) {
            syncMouseButtons(0, now, true);
            if (stylusController != null) stylusController.onActiveWindowChanging(nowMs);
            cancelActiveTrackpadGesture(now);
        }
        activeWinId = winId;
        boolean focusedNewWindow = false;
        if (resumed && hasWindowFocus() && !isStartMenuOpen() && activeWinId > 0) {
            focusedNewWindow = syncGamepadFocus(true);
        }
        if (prevWinId > 0 && prevWinId != winId && !focusedNewWindow) {
            GamepadServer.clearFocusedWindow(prevWinId);
        }
        activeTitle = (title != null && !title.isEmpty())
            ? title : (winId > 0 ? ("Linux #" + winId) : "");
        guestPointerLocked = winId > 0 && cachedPointerLocked;

        if (titleTv != null) {
            titleTv.setText(activeWinId > 0 ? activeTitle : I18n.t(S.ext_no_window_short));
        }
        if (activeWinId > 0) {
            WaylandServer.setSoftCursor(activeWinId, true);
            int mask = railLogic.getActiveVirtualModMask();
            if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            if (guestPointerLocked && resumed && hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
                maybeRequestMouseCapture(false);
            }
        }
        if (stylusController != null) stylusController.onActiveWindowChanged(winId);
        ime.onActiveWindowChanged(winId, cachedImeState, cachedImeHint, cachedImePurpose, cachedImeSuppressAuto);
        syncHudState(true);
        syncCaptureChip();
        syncModifierBarVisuals();
        syncKbdButton();
        refreshWindowDock();
    }

    @Override
    public void onProjectedWindowTitleChanged(int winId, String title) {
        if (isFinishing() || isDestroyed()) return;
        if (winId == activeWinId && activeWinId > 0) {
            activeTitle = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            if (titleTv != null) titleTv.setText(activeTitle);
        }
        refreshWindowDock();
    }

    @Override
    public void onExternalMetricsChanged(ExternalDisplayLogic.DisplaySpec display,
                                         ExternalDisplayLogic.ExternalViewport viewport,
                                         float refreshHz) {
        if (isFinishing() || isDestroyed() || metricsTv == null) return;
        String label;
        if (viewport != null && viewport.effectivePhysW() > 0 && viewport.effectivePhysH() > 0) {
            int hz = Math.round(refreshHz > 0f ? refreshHz
                : (display != null && display.refreshHz > 0f ? display.refreshHz : 60f));
            label = viewport.effectivePhysW() + "\u00d7" + viewport.effectivePhysH() + " \u00b7 " + hz + "Hz";
        } else if (display != null) {
            label = display.shortLabel();
        } else {
            label = ExternalDisplayController.getInstance().connectedDisplayLabel();
        }
        metricsTv.setText(label);
        if (stylusController != null) {
            stylusController.recomputeActiveRect();
            if (trackpadView != null) trackpadView.invalidate();
        }
    }

    @Override
    public void onProjectedImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {
        if (winId == activeWinId && !isFinishing() && !isDestroyed()) {
            ime.onImeState(state, hint, purpose, suppressAuto);
        }
    }

    @Override
    public void onProjectedImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        if (winId == activeWinId && !isFinishing() && !isDestroyed()) {
            ime.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
        }
    }

    @Override
    public void onProjectedImeCursor(int winId, int x, int y, int w, int h) {
        if (winId == activeWinId && !isFinishing() && !isDestroyed()) {
            ime.onImeCursor(x, y, w, h);
        }
    }

    @Override
    public void onProjectedPointerLockChanged(int winId, boolean locked) {
        if (winId != activeWinId || isFinishing() || isDestroyed()) return;
        guestPointerLocked = locked;
        if (locked && resumed && hasWindowFocus() && !mouseCapturePaused && !captureUnavailable) {
            maybeRequestMouseCapture(false);
        }
        syncCaptureChip();
        syncModifierBarVisuals();
    }

    @Override
    public void onProjectionEnded(boolean disconnected) {
        attachedToController = false;
        dismissDockMenu();
        dismissAudioMenu();
        dismissStartMenu();
        if (disconnected && !isFinishing() && !isDestroyed()) {
            Toast.makeText(this, I18n.t(S.ext_toast_disconnected), Toast.LENGTH_SHORT).show();
        }
        if (!isFinishing() && !isDestroyed()) {
            finish();
        }
    }

    @Override
    public String[] getIdleBannerLabels() {
        return new String[] { I18n.t(S.ext_idle_title), I18n.t(S.ext_idle_sub) };
    }

    @Override
    public void onDockPositionChanged(String newDockPos) {
        if (isFinishing() || isDestroyed()) return;
        applyDockPosition(newDockPos, false);
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }
}
