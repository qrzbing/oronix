package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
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
    private static final int CURSOR_GESTURE_PINCH = 1;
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

        DimWakeLinearLayout(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (!oledDimmed) {
                wakingTap = false;
                return false;
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                wakingTap = true;
            }
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!oledDimmed && !wakingTap) return false;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_UP) {
                wakingTap = false;
                if (oledDimmed) {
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

    private final class TrackpadView extends View {
        TrackpadView(Context ctx) {
            super(ctx);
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
    private ImageButton dimBtn;
    private ImageButton kbdBtn;
    private TextView exitBtn;

    private LinearLayout modBarWrap;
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
    private LinearLayout dockWrap;
    private LinearLayout dockRow;

    private ModifierRailLogic railLogic;
    private WaylandKeyboardController keyboard;
    private WaylandImeController ime;
    private TrackpadLogic trackpad;

    private int activeWinId = 0;
    private String activeTitle = "";
    private boolean resumed = false;
    private boolean isLandscape = false;
    private boolean imeVisible = false;
    private boolean imeBtnActive = false;
    private boolean oledDimmed = false;
    private boolean attachedToController = false;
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
    private boolean swallowRecaptureUp = false;
    private int lastMouseButtons = 0;
    private long lastMouseBackMs = 0L;
    private long lastMouseFwdMs = 0L;
    private boolean canvasMouseActionActive = false;
    private boolean canvasTouchActionActive = false;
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
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
        @Override public void onWindowClosed(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
        @Override public void onWindowChanged(int winId) {
            if (!isFinishing() && !isDestroyed()) refreshWindowDock();
        }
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
        }

        @Override
        public void onScrollStop(int axesMask, long timeMs) {
            if (activeWinId <= 0 || axesMask == 0) return;
            WaylandServer.pointerAxisAtCursor(activeWinId, (int) timeMs, 0f, 0f, AXIS_STOP | (axesMask << 2));
        }

        @Override
        public void onPinchBegin(long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, CURSOR_GESTURE_PINCH, GESTURE_PHASE_BEGIN,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }

        @Override
        public void onPinchUpdate(float dxLog, float dyLog, float scale, float rotationDeg, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, CURSOR_GESTURE_PINCH, GESTURE_PHASE_UPDATE,
                (int) timeMs, 2, dxLog, dyLog, scale, rotationDeg);
        }

        @Override
        public void onPinchEnd(boolean cancelled, long timeMs) {
            if (activeWinId <= 0) return;
            WaylandServer.pointerGestureAtCursor(activeWinId, CURSOR_GESTURE_PINCH,
                cancelled ? GESTURE_PHASE_CANCEL : GESTURE_PHASE_END,
                (int) timeMs, 2, 0f, 0f, 1.0f, 0f);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();

        isLandscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        oledDimmed = Distro.isExtOledDimEnabled(this);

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

        attachedToController = ExternalDisplayController.getInstance().attachController(this, this);
        if (!attachedToController) {
            finish();
            return;
        }

        WaylandServer.addWindowListener(winListener);
        registerBackCallback();
        syncModifierBarVisuals();
        syncCaptureChip();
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
        ExternalDisplayController.getInstance().onControllerResumed(this);
        if (activeWinId > 0) {
            WaylandServer.setSoftCursor(activeWinId, true);
            if (hasWindowFocus()) WaylandServer.setFocus(activeWinId, true);
        }
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        syncHudState(false);
        applyOledDimState();
        refreshWindowDock();
        if (hasWindowFocus()) {
            WaylandServer.syncClipboardFromAndroid(this);
            int mask = railLogic.getActiveVirtualModMask();
            if (mask != 0 && activeWinId > 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            if (guestPointerLocked && !mouseCapturePaused && !captureUnavailable) {
                maybeRequestMouseCapture(false);
            }
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        restoreDefaultBrightness();
        keyboard.resetEscapeState();
        cancelModifierTimers();
        railLogic.resetAll(false);
        int now = (int) SystemClock.uptimeMillis();
        syncMouseButtons(0, now, true);
        cancelActiveTrackpadGesture(now);
        releasePointerCaptureLocally();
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
        if (hasFocus) {
            WaylandServer.syncClipboardFromAndroid(this);
            if (activeWinId > 0) {
                WaylandServer.setFocus(activeWinId, true);
                int mask = railLogic.getActiveVirtualModMask();
                if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            }
            if (guestPointerLocked && !mouseCapturePaused && !captureUnavailable) {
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
            int now = (int) SystemClock.uptimeMillis();
            syncMouseButtons(0, now, true);
            cancelActiveTrackpadGesture(now);
            releasePointerCaptureLocally();
            if (activeWinId > 0) WaylandServer.setFocus(activeWinId, false);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        isLandscape = newConfig != null && newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        syncTrackpadSettings();
        updateDockVisibility();
        ime.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        restoreDefaultBrightness();
        WaylandServer.removeWindowListener(winListener);
        unregisterBackCallback();
        if (keyboard != null) keyboard.resetEscapeState();
        cancelModifierTimers();
        if (railLogic != null) railLogic.resetAll(false);
        int now = (int) SystemClock.uptimeMillis();
        cancelActiveTrackpadGesture(now);
        releasePointerCaptureLocally();
        capturedTpScales.clear();
        if (ime != null) ime.onDestroy();
        syncHudState(false);
        if (attachedToController) {
            ExternalDisplayController.getInstance().onControllerDestroyed(this, isFinishing());
            attachedToController = false;
        }
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        return (keyboard != null && keyboard.dispatchKeyEvent(ev)) || super.dispatchKeyEvent(ev);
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
        modBarWrap = new LinearLayout(this);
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

        LinearLayout modBar = new LinearLayout(this);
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

        View div = new View(this);
        div.setBackgroundColor(0x33FFFFFF);
        div.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(1), dp(20));
        dlp.setMarginStart(dp(2));
        dlp.setMarginEnd(dp(7));
        modBar.addView(div, dlp);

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

        root.addView(trackpadFrame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        /* --- 4. Bottom Window Switcher Dock --- */
        dockWrap = new LinearLayout(this);
        dockWrap.setOrientation(LinearLayout.VERTICAL);
        dockWrap.setBackgroundColor(COLOR_BG_OLED);
        dockWrap.setFocusable(false);
        dockWrap.setFocusableInTouchMode(false);
        dockWrap.addView(makeHairline());

        HorizontalScrollView dockScroll = new HorizontalScrollView(this);
        dockScroll.setHorizontalScrollBarEnabled(false);
        dockScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        dockScroll.setFocusable(false);
        dockScroll.setFocusableInTouchMode(false);

        dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER_VERTICAL);
        dockRow.setPadding(dp(8), dp(6), dp(8), dp(6));
        dockRow.setFocusable(false);
        dockRow.setFocusableInTouchMode(false);
        dockScroll.addView(dockRow, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dockWrap.addView(dockScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dockWrap.setVisibility(View.GONE);
        root.addView(dockWrap, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
        openBtn.setOnClickListener(v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });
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
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
        }
        return false;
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
                    railLogic.onSlotCancel(slot, ev.getEventTime(), hasStylusPointer(ev));
                } else {
                    railLogic.onSlotUp(slot, ev.getEventTime());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                modBarWrap.removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                railLogic.onSlotCancel(slot, ev.getEventTime(), hasStylusPointer(ev));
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
            return handleFallbackMouseTouch(ev);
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
                trackpad.setPinchSupported(WaylandServer.hasPointerGestures(activeWinId));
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
                    trackpad.setPinchSupported(WaylandServer.hasPointerGestures(activeWinId));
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
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (!isPhysicalMouseEvent(ev)) return false;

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
            if (!resumed || !hasWindowFocus() || isFinishing() || isDestroyed()) {
                releasePointerCaptureLocally();
                return;
            }
        } else {
            syncMouseButtons(0, (int) SystemClock.uptimeMillis(), true);
            if (wasActive && resumed && hasWindowFocus() && !isFinishing() && !isDestroyed()) {
                mouseCapturePaused = true;
                if (guestPointerLocked && activeWinId > 0) {
                    WaylandServer.unlockPointer(activeWinId);
                }
            }
        }
        syncCaptureChip();
    }

    private void escapePointerConstraint(long timeMs, boolean showToast) {
        syncMouseButtons(0, (int) timeMs, true);
        mouseCapturePaused = true;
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
        float chromeAlpha = oledDimmed ? 0.06f : 1.0f;
        if (topBar != null) topBar.setAlpha(chromeAlpha);
        if (modBarWrap != null) modBarWrap.setAlpha(chromeAlpha);
        if (dockWrap != null) dockWrap.setAlpha(chromeAlpha);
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

    private void refreshWindowDock() {
        if (dockRow == null || emptyOverlay == null) return;
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(null);
        wins.sort((a, b) -> Integer.compare(a.winId, b.winId));

        boolean empty = wins.isEmpty();
        emptyOverlay.setVisibility(empty && activeWinId <= 0 ? View.VISIBLE : View.GONE);

        dockRow.removeAllViews();
        for (int i = 0; i < wins.size(); i++) {
            WaylandServer.WindowSnapshot w = wins.get(i);
            boolean active = w.winId == activeWinId;
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(10), dp(5), dp(10), dp(5));
            chip.setMinimumHeight(dp(34));
            chip.setBackground(makeRoundBg(
                active ? 0xFF2563EB : 0xFF151820,
                active ? 0xFF93C5FD : 0xFF2A303C, 10));
            chip.setClickable(true);
            chip.setFocusable(false);
            chip.setFocusableInTouchMode(false);

            String label = !w.title.isEmpty() ? w.title
                : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));
            TextView tv = new TextView(this);
            tv.setText(label);
            tv.setTextColor(active ? Color.WHITE : 0xFFD1D5DB);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(160));
            tv.setIncludeFontPadding(false);
            tv.setFocusable(false);
            chip.addView(tv);

            if (w.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE) {
                TextView badge = new TextView(this);
                badge.setText(I18n.t(S.tasks_badge_modal_win));
                badge.setTextColor(0xFFEDE9FE);
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setSingleLine(true);
                badge.setIncludeFontPadding(false);
                badge.setPadding(dp(5), dp(1), dp(5), dp(1));
                badge.setBackground(makeRoundBg(0xFF6D28D9, 0xFFA78BFA, 999));
                badge.setFocusable(false);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.setMarginStart(dp(6));
                chip.addView(badge, blp);
            }

            final int wid = w.winId;
            chip.setOnClickListener(v -> ExternalDisplayController.getInstance().switchToWindow(wid));
            chip.setOnLongClickListener(v -> {
                showDockWindowMenu(v, wid);
                return true;
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.setMarginStart(dp(6));
            dockRow.addView(chip, clp);
        }
        updateDockVisibility();
    }

    private void showDockWindowMenu(View anchor, int winId) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, I18n.t(S.ext_dock_switch));
        pm.getMenu().add(0, 2, 1, I18n.t(S.tasks_close_win));
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                ExternalDisplayController.getInstance().switchToWindow(winId);
            } else if (id == 2) {
                WaylandServer.requestClose(winId);
            }
            return true;
        });
        pm.show();
    }

    private void updateDockVisibility() {
        if (dockWrap == null || dockRow == null) return;
        boolean hasWins = dockRow.getChildCount() > 0;
        boolean hideForIme = isLandscape && imeVisible;
        dockWrap.setVisibility(hasWins && !hideForIme ? View.VISIBLE : View.GONE);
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
    @Override public boolean hasOpenPopups() { return ExternalDisplayController.getInstance().hasProjectedPopups(); }
    @Override public float getImeCursorDensity() {
        return ExternalDisplayController.getInstance().externalDispPxPerLogicalPx();
    }
    @Override public void onImeButtonStateChanged(boolean suggestShow, boolean active,
                                                  boolean imeEnabled, boolean autoDisabled) {
        imeBtnActive = active;
        syncKbdButton();
    }

    /* ======================== WaylandKeyHost ======================== */

    @Override public int getKeyWinId() { return activeWinId; }
    @Override public boolean isImeTextEditor() { return ime.isTextEditor(); }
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
        int now = (int) SystemClock.uptimeMillis();
        if (activeWinId > 0 && activeWinId != winId) {
            syncMouseButtons(0, now, true);
            cancelActiveTrackpadGesture(now);
        }
        activeWinId = winId;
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

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }
}
