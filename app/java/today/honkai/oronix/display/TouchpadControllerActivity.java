package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.List;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.MainActivity;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.input.CapturedMouseController;
import today.honkai.oronix.input.ExternalStylusController;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeClient;
import today.honkai.oronix.input.KeyBridgeHost;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.input.ModifierRailLogic;
import today.honkai.oronix.input.TrackpadSessionAdapter;
import today.honkai.oronix.input.WaylandImeController;
import today.honkai.oronix.input.WaylandImeHost;
import today.honkai.oronix.input.WaylandKeyHost;
import today.honkai.oronix.input.WaylandKeyboardController;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.platform.TerminalActivity;
import today.honkai.oronix.ui.SettingsSectionActivity;

/**
 * Pure-black OLED phone controller Activity for external display projection mode.
 * Coordinates TouchpadTopBarView, TouchpadModifierBarView, TouchpadDockView,
 * DockWindowContextMenu, TouchpadStartMenu, HudPoller,
 * TrackpadSessionAdapter, CapturedMouseController, ExternalStylusController,
 * WaylandKeyboardController, and WaylandImeController.
 */
public final class TouchpadControllerActivity extends Activity
    implements WaylandImeHost, WaylandKeyHost, KeyBridgeHost,
               ExternalDisplayController.TouchpadHostCallback, DimWakeContainer.DimHost {

    private static final long DOUBLE_BACK_EXIT_MS = 2000L;
    private static final int COLOR_BG_OLED = 0xFF000000;
    private static final int COLOR_HAIRLINE = 0xFF1A1F28;

    private final class TrackpadView extends View {
        TrackpadView(Context ctx) { super(ctx); setWillNotDraw(false); }
        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (stylusController != null) { stylusController.recomputeActiveRect(); invalidate(); }
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (stylusController != null) stylusController.drawOverlay(canvas, oledDimmed);
        }
        @Override public boolean onCheckIsTextEditor() { return ime.isTextEditor(); }
        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) { return ime.createInputConnection(this, outAttrs); }
        @Override public boolean onKeyPreIme(int keyCode, KeyEvent event) {
            if (!isStartMenuOpen() && keyboard != null && keyboard.dispatchKeyEventPreIme(event)) return true;
            return super.onKeyPreIme(keyCode, event);
        }
        @Override public void onPointerCaptureChange(boolean hasCapture) {
            super.onPointerCaptureChange(hasCapture);
            if (mouseController != null) mouseController.handleExternalPointerCaptureChange(hasCapture);
        }
    }

    private static final class PendingStartLaunch {
        final String instId;
        final AppCatalog.LinuxApp app;
        final long launchedAtMs;
        PendingStartLaunch(String instId, AppCatalog.LinuxApp app, long launchedAtMs) {
            this.instId = instId; this.app = app; this.launchedAtMs = launchedAtMs;
        }
    }

    private LinearLayout root;
    private LinearLayout contentRow;
    private TouchpadTopBarView topBar;
    private TouchpadModifierBarView modBar;
    private FrameLayout trackpadFrame;
    private TrackpadView trackpadView;
    private LinearLayout emptyOverlay;
    private TouchpadDockView dockView;
    private DockWindowContextMenu dockMenu;
    private TouchpadStartMenu startMenu;

    private ModifierRailLogic railLogic;
    private WaylandKeyboardController keyboard;
    private WaylandImeController ime;
    private TrackpadSessionAdapter trackpadAdapter;
    private CapturedMouseController mouseController;
    private ExternalStylusController stylusController;
    private HudPoller hudPoller;

    private final SparseArray<PendingStartLaunch> pendingStartLaunches = new SparseArray<>();
    private int activeWinId = 0;
    private String activeTitle = "";
    private boolean resumed = false, isLandscape = false, wideLandscape = false, modBarRight = false;
    private boolean imeVisible = false, imeBtnActive = false;
    private boolean oledDimmed = false, attachedToController = false;
    private String lastObservedHwKbdMode = ExternalDisplayLogic.DEFAULT_HW_KBD_MODE;
    private Object backCb;
    private long lastBackExitMs = 0L, tapDownTime = 0L;
    private boolean tapWasModalPopupOpen = false;
    private int tapDownImeSeq = 0;

    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int id, String t, String appId, String instId) {
            clearMatchedPendingStartLaunches(instId, appId);
            if (isAlive()) refreshWindowDock();
        }
        @Override public void onWindowClosed(int id) { if (isAlive()) refreshWindowDock(); }
        @Override public void onWindowChanged(int id) { if (isAlive()) refreshWindowDock(); }
    };

    private final Runnable linuxStateListener = () -> {
        if (isAlive() && isStartMenuOpen()) startMenu.onInstanceStateChanged();
    };

    private final LinuxService.LaunchListener startMenuLaunchListener = new LinuxService.LaunchListener() {
        @Override public void onAppExited(int token, int exitCode, String tail) {
            PendingStartLaunch psl = pendingStartLaunches.get(token);
            if (psl == null) return;
            pendingStartLaunches.remove(token);
            if (!isAlive()) return;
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

        @Override public void onLaunchError(int token, String error) {
            PendingStartLaunch psl = pendingStartLaunches.get(token);
            if (psl == null) return;
            pendingStartLaunches.remove(token);
            if (isAlive() && error != null && !error.isEmpty()) {
                Toast.makeText(TouchpadControllerActivity.this, error, Toast.LENGTH_LONG).show();
            }
        }
    };

    private final ExternalDisplayController.ExternalDisplayListener extSettingsListener =
        new ExternalDisplayController.ExternalDisplayListener() {
            @Override public void onExternalStateChanged() {
                if (!isAlive()) return;
                String curMode = PrefsStore.getExtHwKbdMode(TouchpadControllerActivity.this);
                if (!curMode.equals(lastObservedHwKbdMode)) {
                    lastObservedHwKbdMode = curMode;
                    if (ime != null) ime.syncHardwareKeyboardPolicy();
                }
                if (stylusController != null) stylusController.syncSettings();
            }
        };

    private final ModifierRailLogic.Listener railListener = new ModifierRailLogic.Listener() {
        @Override public void onVirtualModifiersChanged(int mask) {
            if (activeWinId > 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            if (mask == 0 && ime != null) ime.onVirtualModifiersCleared();
        }
        @Override public void onEscRequested() { keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_ESC, 0); }
        @Override public void onUndoRequested() { keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z, ModifierRailLogic.MOD_CTRL); }
        @Override public void onRedoRequested() { keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z, ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_SHIFT); }
        @Override public void onUnlockRequested() { escapePointerConstraint(SystemClock.uptimeMillis(), true); }
        @Override public void onHapticLock() { if (trackpadView != null) trackpadView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); }
        @Override public void onVisualStateChanged() { syncModifierBarVisuals(); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        DimWakeContainer.configureOledWindow(getWindow(), COLOR_BG_OLED);

        Configuration initCfg = getResources().getConfiguration();
        isLandscape = initCfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
        wideLandscape = ExternalDisplayLogic.isWideLandscapeLayout(initCfg.screenWidthDp, isLandscape);
        modBarRight = PrefsStore.isExtModBarRight(this);
        oledDimmed = PrefsStore.isExtOledDimEnabled(this);
        String initDockPos = PrefsStore.getExtDockPos(this);
        lastObservedHwKbdMode = PrefsStore.getExtHwKbdMode(this);

        railLogic = new ModifierRailLogic(railListener);
        railLogic.setEnabled(true);
        keyboard = new WaylandKeyboardController(this, railLogic);
        ime = new WaylandImeController(this);
        initControllers();

        ViewConfiguration vc = ViewConfiguration.get(this);
        int kbdSlop = Math.max(vc.getScaledTouchSlop() * 2, dp(14));
        ime.initViewConfiguration(kbdSlop * kbdSlop, Math.max(250L, ViewConfiguration.getLongPressTimeout()));

        buildUi(initDockPos);
        setContentView(root);
        installWindowInsets();
        trackpadAdapter.syncSettings(this);
        stylusController = new ExternalStylusController(createStylusHost(), trackpadAdapter);

        attachedToController = ExternalDisplayController.getInstance().attachController(this, this);
        if (!attachedToController) { finish(); return; }

        WaylandServer.addWindowListener(winListener);
        LinuxService.addLaunchListener(startMenuLaunchListener);
        registerBackCallback();
        syncModifierBarVisuals();
        syncCaptureChip();
        syncTabletPill();
        syncKbdButton();
        applyOledDimState();
        refreshWindowDock();
    }

    private ExternalStylusController.Host createStylusHost() {
        return new ExternalStylusController.Host() {
            @Override public Activity getActivity() { return TouchpadControllerActivity.this; }
            @Override public View getPadView() { return trackpadView; }
            @Override public int getActiveWinId() { return activeWinId; }
            @Override public int getExtDispWidth() { return ExternalDisplayController.getInstance().externalDispWidth(); }
            @Override public int getExtDispHeight() { return ExternalDisplayController.getInstance().externalDispHeight(); }
            @Override public String getDockPos() { return dockView != null ? dockView.getDockPos() : ExternalDisplayLogic.DEFAULT_DOCK_POS; }
            @Override public int getDockClearancePx() { return dockView != null ? dockView.computeClearancePx() : 0; }
            @Override public boolean isDockLayoutVisible() { return dockView != null && dockView.getVisibility() == View.VISIBLE; }
            @Override public boolean isMmbArmed() { return railLogic != null && railLogic.isMmbActive(); }
            @Override public boolean isGuestPointerLocked() { return mouseController != null && mouseController.isGuestPointerLocked(); }
            @Override public boolean hasModalPopup() { return TouchpadControllerActivity.this.hasModalPopup(); }
            @Override public int getImeSeq() { return ime != null ? ime.getImeSeq() : 0; }
            @Override public boolean hasWindowFocus() { return TouchpadControllerActivity.this.hasWindowFocus(); }
            @Override public boolean isActivityAlive() { return isAlive(); }
            @Override public void onTrackpadFingerSessionStart(long timeMs) {
                tapDownTime = timeMs; tapWasModalPopupOpen = hasModalPopup(); tapDownImeSeq = ime.getImeSeq();
            }
            @Override public void onStylusTapCompleted(float ex, float ey, long downMs, boolean moved, boolean wasPopup, int seq, long upMs) {
                if (activeWinId > 0 && ime != null) ime.maybeReshowImeAfterTap(0, ex, ey, downMs, moved, wasPopup, seq, upMs);
            }
            @Override public void onTabletUiStateChanged() {
                if (trackpadAdapter != null && stylusController != null) {
                    trackpadAdapter.setTwoFingerOnly(stylusController.isPenOnly());
                }
                syncTabletPill();
                if (dockView != null) dockView.updateVisibility();
                if (stylusController != null) stylusController.recomputeActiveRect();
                if (trackpadView != null) trackpadView.invalidate();
            }
        };
    }

    private void initControllers() {
        trackpadAdapter = new TrackpadSessionAdapter(new TrackpadSessionAdapter.Host() {
            @Override public int getActiveWinId() { return activeWinId; }
            @Override public void onSingleLeftTapAtCursor(float cx, float cy, long timeMs) {
                ime.maybeReshowImeAfterTap(0, cx, cy, tapDownTime, false, tapWasModalPopupOpen, tapDownImeSeq, timeMs);
            }
        }, railLogic);

        mouseController = new CapturedMouseController(new CapturedMouseController.Host() {
            @Override public View getCaptureView() { return trackpadView; }
            @Override public int getActiveWinId() { return activeWinId; }
            @Override public boolean isResumed() { return resumed; }
            @Override public boolean hasWindowFocus() { return TouchpadControllerActivity.this.hasWindowFocus(); }
            @Override public boolean isHostAlive() { return isAlive(); }
            @Override public boolean isExternalCursorMode() { return true; }
            @Override public int getExternalDispWidth() { return ExternalDisplayController.getInstance().externalDispWidth(); }
            @Override public int getExternalDispHeight() { return ExternalDisplayController.getInstance().externalDispHeight(); }
            @Override public void onHardwarePointerActivity(long timeMs) {
                if (stylusController != null) stylusController.onPhysicalMouseActivity(timeMs);
                trackpadAdapter.cancelActiveGesture(timeMs);
            }
            @Override public void onMouseActionStarted() { trackpadAdapter.beginCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE); }
            @Override public void onMouseActionEnded(boolean c) { trackpadAdapter.finishCanvasAction(TrackpadSessionAdapter.CHANNEL_MOUSE, c); }
            @Override public void onCaptureUiStateChanged() {
                syncCaptureChip();
                KeyBridgeClient.getInstance().updateHost(TouchpadControllerActivity.this, TouchpadControllerActivity.this);
            }
        });

        hudPoller = new HudPoller(new HudPoller.Host() {
            @Override public View getScheduleView() { return root; }
            @Override public int getHudWinId() { return activeWinId; }
            @Override public boolean canPollHud() { return resumed && activeWinId > 0 && isAlive() && topBar != null; }
            @Override public void onHudTextChanged(String text) { if (topBar != null) topBar.setHudText(text); }
            @Override public void onHudToneChanged(int tone, int dotColor) { if (topBar != null) topBar.setHudDotColor(dotColor); }
        });

        dockMenu = new DockWindowContextMenu(new DockWindowContextMenu.Host() {
            @Override public Activity getActivity() { return TouchpadControllerActivity.this; }
            @Override public View getRootView() { return root; }
            @Override public View getDockCapsuleView() { return dockView; }
            @Override public String getDockPos() { return dockView != null ? dockView.getDockPos() : ExternalDisplayLogic.DEFAULT_DOCK_POS; }
            @Override public void onBeforeShow() {}
            @Override public void onSwitchToWindow(int winId) { ExternalDisplayController.getInstance().switchToWindow(winId); }
            @Override public void onCloseWindow(int winId) { WaylandServer.requestClose(winId); }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (isAlive()) refreshWindowDock();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        WaylandServer.setForeground(this, true);
        trackpadAdapter.syncSettings(this);
        ExternalDisplayController ext = ExternalDisplayController.getInstance();
        ext.onControllerResumed(this);
        ext.addListener(extSettingsListener);
        LinuxService.addStateListener(linuxStateListener);
        if (activeWinId > 0) {
            WaylandServer.setSoftCursor(activeWinId, true);
            if (hasWindowFocus() && !isStartMenuOpen()) WaylandServer.setFocus(activeWinId, true);
        }
        String curHwKbd = PrefsStore.getExtHwKbdMode(this);
        boolean hwKbdChanged = !curHwKbd.equals(lastObservedHwKbdMode);
        lastObservedHwKbdMode = curHwKbd;
        ime.onResume();
        if (hwKbdChanged) ime.syncHardwareKeyboardPolicy();
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        dockView.applyPosition(PrefsStore.getExtDockPos(this), false, attachedToController, activeWinId);
        if (stylusController != null) stylusController.onResume();
        syncHudState(false);
        applyOledDimState();
        refreshWindowDock();
        if (hasWindowFocus()) {
            syncGamepadFocus(true);
            WaylandServer.syncClipboardFromAndroid(this);
            int mask = railLogic.getActiveVirtualModMask();
            if (mask != 0 && activeWinId > 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            mouseController.maybeRestoreExternalCaptureOnFocusOrResume();
            KeyBridgeClient.getInstance().attachHost(this, this);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        KeyBridgeClient.getInstance().detachHost(this);
        dismissDockMenu(); dismissStartMenu();
        LinuxService.removeStateListener(linuxStateListener);
        ExternalDisplayController.getInstance().removeListener(extSettingsListener);
        DimWakeContainer.applyOledWindowBrightness(getWindow(), false);
        keyboard.resetEscapeState();
        modBar.cancelPendingTimers();
        railLogic.resetAll(false);
        long nowMs = SystemClock.uptimeMillis();
        mouseController.onExternalPauseOrFocusLost((int) nowMs);
        if (stylusController != null) stylusController.onPause(nowMs);
        trackpadAdapter.cancelActiveGesture(nowMs);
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
            if (!isStartMenuOpen()) {
                ime.onWindowFocusGainedSync(resumed);
                if (activeWinId > 0) {
                    WaylandServer.setFocus(activeWinId, true);
                    int mask = railLogic.getActiveVirtualModMask();
                    if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
                }
                mouseController.maybeRestoreExternalCaptureOnFocusOrResume();
            }
            if (resumed && isAlive()) {
                KeyBridgeClient.getInstance().attachHost(this, this);
            }
            if (trackpadView != null) {
                trackpadView.post(() -> {
                    if (!hasWindowFocus() || isStartMenuOpen()) return;
                    WaylandServer.syncClipboardFromAndroid(this);
                    ime.onWindowFocusGainedPost();
                });
            }
        } else {
            KeyBridgeClient.getInstance().detachHost(this);
            keyboard.resetEscapeState();
            modBar.cancelPendingTimers();
            railLogic.onFocusLost();
            long nowMs = SystemClock.uptimeMillis();
            mouseController.onExternalPauseOrFocusLost((int) nowMs);
            if (stylusController != null) stylusController.onWindowFocusLost(nowMs);
            trackpadAdapter.cancelActiveGesture(nowMs);
            if (activeWinId > 0 && !ime.shouldPreserveGuestFocusOnWindowFocusLost(resumed)) {
                WaylandServer.setFocus(activeWinId, false);
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        dismissDockMenu();
        syncLayoutForConfig(newConfig);
        trackpadAdapter.syncSettings(this);
        syncTabletPill();
        if (dockView != null) dockView.updateVisibility();
        if (isStartMenuOpen()) startMenu.onConfigurationChanged();
        ime.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        KeyBridgeClient.getInstance().updateHost(this, this);
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        KeyBridgeClient.getInstance().detachHost(this);
        dismissDockMenu(); dismissStartMenu();
        pendingStartLaunches.clear();
        if (mouseController != null) mouseController.clearRestoreFlags();
        LinuxService.removeStateListener(linuxStateListener);
        LinuxService.removeLaunchListener(startMenuLaunchListener);
        ExternalDisplayController.getInstance().removeListener(extSettingsListener);
        DimWakeContainer.applyOledWindowBrightness(getWindow(), false);
        WaylandServer.removeWindowListener(winListener);
        unregisterBackCallback();
        if (keyboard != null) keyboard.resetEscapeState();
        if (modBar != null) modBar.cancelPendingTimers();
        if (railLogic != null) railLogic.resetAll(false);
        long nowMs = SystemClock.uptimeMillis();
        if (stylusController != null) stylusController.onDestroy(nowMs);
        if (trackpadAdapter != null) trackpadAdapter.cancelActiveGesture(nowMs);
        if (mouseController != null) { mouseController.releasePointerCaptureLocally(); mouseController.clearCache(); }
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
        if (hasFocus && resumed && !isStartMenuOpen() && activeWinId > 0 && isAlive()) {
            String instId = WaylandServer.resolveInstanceIdForWindow(activeWinId);
            if (instId != null && !instId.isEmpty()) { GamepadServer.setFocusedInstance(instId, activeWinId); return true; }
        }
        if (activeWinId > 0) GamepadServer.clearFocusedWindow(activeWinId);
        return false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (isStartMenuOpen()) {
            if (keyboard != null && keyboard.dispatchStartMenuModalKeyEvent(ev)) return true;
            if (startMenu.dispatchKeyEvent(ev)) return true;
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
    @Override public void onBackPressed() { handleBackAction(); }

    /* ======================== UI ASSEMBLY & INSETS ======================== */

    @SuppressWarnings("deprecation")
    private void installWindowInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                imeVisible = insets.isVisible(WindowInsets.Type.ime());
                ime.onImeInsetsChanged(imeVisible);
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
                if (dockView != null) dockView.updateVisibility();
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
                    if (dockView != null) dockView.updateVisibility();
                    ime.syncManualImeButton();
                }
                return out;
            });
        }
    }

    private void buildUi(String initDockPos) {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG_OLED);
        root.setMotionEventSplittingEnabled(true);

        topBar = new TouchpadTopBarView(this, this, new TouchpadTopBarView.Host() {
            @Override public void onCapturePillClicked() {
                if (mouseController.isPointerLockedOrCaptured()) escapePointerConstraint(SystemClock.uptimeMillis(), true);
                else mouseController.maybeRequestExternalCapture(true);
            }
            @Override public void onTabletPillClicked() { handleTabletPillClick(); }
            @Override public void onTabletPillLongClicked() { openExternalDisplaySettings(); }
            @Override public void onDimButtonClicked() { oledDimmed = !oledDimmed; applyOledDimState(); }
            @Override public void onKbdButtonClicked(View anchor) { ime.onFloatingButtonTap(anchor); }
            @Override public void onKbdButtonLongClicked(View anchor) { ime.onFloatingButtonLongPress(anchor); }
            @Override public void onExitButtonClicked() { ExternalDisplayController.getInstance().stopProjection(true); }
        });
        root.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(DimWakeContainer.makeDivider(this, COLOR_HAIRLINE));

        modBar = new TouchpadModifierBarView(this, this, railLogic,
            t -> stylusController != null && stylusController.isStylusNear(t),
            this::toggleModBarSide);

        contentRow = new LinearLayout(this);
        contentRow.setOrientation(LinearLayout.VERTICAL);
        contentRow.setBackgroundColor(COLOR_BG_OLED);
        contentRow.setMotionEventSplittingEnabled(true);
        contentRow.setFocusable(false);

        trackpadFrame = new FrameLayout(this);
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
        trackpadView.setOnCapturedPointerListener((v, ev) -> mouseController.handleCapturedPointer(ev));
        trackpadFrame.addView(trackpadView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyOverlay = TouchpadDockView.buildEmptyOverlay(this, this::openOronixMain,
            () -> ExternalDisplayController.getInstance().stopProjection(true));
        emptyOverlay.setVisibility(View.GONE);
        trackpadFrame.addView(emptyOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        dockView = new TouchpadDockView(this, this, new TouchpadDockView.Host() {
            @Override public boolean isActivityAlive() { return isAlive(); }
            @Override public boolean isStartMenuOpen() { return TouchpadControllerActivity.this.isStartMenuOpen(); }
            @Override public boolean shouldHideDockForTablet() { return stylusController != null && stylusController.shouldHideDock(); }
            @Override public boolean isLandscape() { return isLandscape; }
            @Override public boolean isWideLandscape() { return wideLandscape; }
            @Override public boolean isImeVisible() { return imeVisible; }
            @Override public void onLauncherTileClicked() { dismissDockMenu(); if (startMenu != null) startMenu.toggle(); }
            @Override public void onWindowTileClicked(int winId) { ExternalDisplayController.getInstance().switchToWindow(winId); }
            @Override public void onWindowTileLongPressed(View anchor, WaylandServer.WindowSnapshot w, ExternalDisplayLogic.DockWindowInfo info) {
                dockMenu.show(anchor, w, info);
            }
            @Override public void onDockPositionApplied(String normPos, boolean changed) {
                if (changed) dismissDockMenu();
                TouchpadDockView.updateEmptyOverlayPadding(emptyOverlay, normPos);
                if (startMenu != null) startMenu.applyDockPosition(normPos);
            }
            @Override public void onDockWindowsRefreshed(boolean empty) {
                if (emptyOverlay != null) emptyOverlay.setVisibility(empty && activeWinId <= 0 ? View.VISIBLE : View.GONE);
            }
            @Override public void onDockBoundsChanged() {
                if (stylusController != null) {
                    stylusController.recomputeActiveRect();
                    if (trackpadView != null) trackpadView.invalidate();
                }
            }
            @Override public void onDockVisibilityChanged(boolean visible, boolean changed) {
                if (!visible) dismissDockMenu();
                if (changed && isStartMenuOpen()) startMenu.onConfigurationChanged();
                onDockBoundsChanged();
            }
        });
        trackpadFrame.addView(dockView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        startMenu = new TouchpadStartMenu(new TouchpadStartMenu.Host() {
            @Override public Activity getActivity() { return TouchpadControllerActivity.this; }
            @Override public String getActiveWindowInstanceId() { return resolveActiveWindowInstanceId(); }
            @Override public String getDockPos() { return dockView.getDockPos(); }
            @Override public int getDockClearancePx() { return dockView.computeClearancePx(); }
            @Override public boolean isHardwareKeyboardActive() { return ime != null && ime.isHardwareKeyboardActive(); }
            @Override public boolean onStartMenuPreImeKeyEvent(KeyEvent ev) { return keyboard != null && keyboard.dispatchStartMenuModalKeyEvent(ev); }
            @Override public void onStartMenuVisibilityChanged(boolean open) { handleStartMenuVisibilityChanged(open); }
            @Override public void onLaunchApp(Instance inst, AppCatalog.LinuxApp app) { launchAppFromStartMenu(inst, app); }
            @Override public void onOpenOronix() { openOronixMain(); }
            @Override public void onOpenExternalDisplaySettings() { openExternalDisplaySettings(); }
        });
        trackpadFrame.addView(startMenu.getRootView(), new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dockView.applyPosition(initDockPos, false, false, activeWinId);
        root.addView(contentRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        syncLayoutForConfig(getResources().getConfiguration());
    }

    /* ======================== INPUT, CHROME & LAUNCHER ======================== */

    private boolean handleTouchOrMouse(MotionEvent ev) {
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (CapturedMouseController.isPhysicalMouseEvent(ev)) return mouseController.handleExternalFallbackTouch(ev);
        if (stylusController != null && stylusController.handleTouchEvent(ev)) return true;
        return trackpadAdapter.handleDirectTouchEvent(ev, activeWinId, railLogic.isMmbActive(), () -> {
            tapDownTime = ev.getEventTime(); tapWasModalPopupOpen = hasModalPopup(); tapDownImeSeq = ime.getImeSeq();
        });
    }

    private boolean handleGenericMotion(MotionEvent ev) {
        if (!isStartMenuOpen() && GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        if (ev == null || ev.getPointerCount() <= 0) return false;
        if (stylusController != null && stylusController.handleGenericMotion(ev)) return true;
        if (!CapturedMouseController.isPhysicalMouseEvent(ev)) return false;
        return mouseController.handleExternalFallbackGenericMotion(ev);
    }

    private void escapePointerConstraint(long timeMs, boolean showToast) {
        mouseController.escapeExternalPointerConstraint(timeMs);
        syncModifierBarVisuals();
        if (showToast && isAlive()) Toast.makeText(this, I18n.t(S.ext_toast_pointer_released), Toast.LENGTH_SHORT).show();
    }

    private void syncHudState(boolean resetTracker) {
        if (hudPoller == null) return;
        if (!PrefsStore.isHudEnabled(this) || !resumed || activeWinId <= 0 || !isAlive()) {
            hudPoller.stop(true);
            if (topBar != null) topBar.setHudVisible(false);
            return;
        }
        if (topBar != null) topBar.setHudVisible(true);
        hudPoller.start(resetTracker);
    }

    private void syncCaptureChip() {
        if (topBar != null && mouseController != null) {
            topBar.syncCaptureChip(mouseController.isMouseSeen(),
                mouseController.isPointerCaptureActive(), mouseController.isGuestPointerLocked());
        }
    }

    private void syncTabletPill() {
        if (topBar != null && stylusController != null) {
            topBar.syncTabletPill(stylusController.shouldShowControls(),
                stylusController.isPenOnly(), stylusController.isTabletActive(), isLandscape);
        }
    }

    private void syncModifierBarVisuals() { if (modBar != null) modBar.syncVisuals(mouseController != null && mouseController.isGuestPointerLocked()); }

    private void syncLayoutForConfig(Configuration cfg) {
        Configuration c = cfg != null ? cfg : getResources().getConfiguration();
        isLandscape = c != null && c.orientation == Configuration.ORIENTATION_LANDSCAPE;
        int wDp = c != null ? c.screenWidthDp : 0;
        wideLandscape = ExternalDisplayLogic.isWideLandscapeLayout(wDp, isLandscape);
        if (topBar != null) topBar.syncDensity(isLandscape);
        if (contentRow == null || modBar == null || trackpadFrame == null) return;

        contentRow.setOrientation(wideLandscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        boolean wantModFirst = !wideLandscape || !modBarRight;
        View first = wantModFirst ? modBar : trackpadFrame;
        View second = wantModFirst ? trackpadFrame : modBar;
        if (contentRow.getChildCount() != 2 || contentRow.getChildAt(0) != first || contentRow.getChildAt(1) != second) {
            contentRow.removeAllViews();
            contentRow.addView(first);
            contentRow.addView(second);
        }

        LinearLayout.LayoutParams modLp = wideLandscape
            ? new LinearLayout.LayoutParams(dp(TouchpadModifierBarView.VERTICAL_RAIL_WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modBar.setLayoutParams(modLp);

        LinearLayout.LayoutParams padLp = wideLandscape
            ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        trackpadFrame.setLayoutParams(padLp);

        modBar.setLayoutMode(wideLandscape, modBarRight, isLandscape);
    }

    private void toggleModBarSide() {
        modBarRight = !modBarRight;
        PrefsStore.setExtModBarRight(this, modBarRight);
        dismissDockMenu();
        syncLayoutForConfig(getResources().getConfiguration());
        if (modBar != null) modBar.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        if (stylusController != null) {
            stylusController.recomputeActiveRect();
            if (trackpadView != null) trackpadView.invalidate();
        }
    }
    private void syncKbdButton() { if (topBar != null) topBar.syncKbdButton(imeBtnActive, activeWinId); }
    private void refreshWindowDock() { if (dockView != null) dockView.refreshWindows(activeWinId); }
    private boolean isStartMenuOpen() { return startMenu != null && startMenu.isShowing(); }
    private void dismissStartMenu() { if (isStartMenuOpen()) startMenu.dismiss(); }
    private void dismissDockMenu() { if (dockMenu != null) dockMenu.dismiss(); }
    private boolean isAlive() { return !isFinishing() && !isDestroyed(); }

    private void handleTabletPillClick() {
        if (stylusController == null) return;
        if (topBar != null) topBar.performTabletPillHaptic();
        String mode = stylusController.togglePenOnlyLock();
        if (GraphicsTabletLogic.isPenOnlyMode(mode)) {
            dismissStartMenu(); dismissDockMenu();
            Toast.makeText(this, I18n.t(S.ext_tablet_toast_locked), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, I18n.t(GraphicsTabletLogic.isTabletInputActive(mode)
                ? S.ext_tablet_toast_hybrid : S.ext_tablet_toast_off), Toast.LENGTH_SHORT).show();
        }
    }

    private void applyOledDimState() {
        if (oledDimmed) {
            dismissDockMenu(); dismissStartMenu();
            if (modBar != null) modBar.cancelActiveTouchesForDim(SystemClock.uptimeMillis());
        }
        float alpha = oledDimmed ? 0.06f : 1.0f;
        if (topBar != null) { topBar.setAlpha(alpha); topBar.syncDimButton(oledDimmed); }
        if (modBar != null) modBar.setAlpha(alpha);
        if (dockView != null) dockView.setAlpha(alpha);
        DimWakeContainer.applyOledWindowBrightness(getWindow(), resumed && oledDimmed && isAlive());
        if (trackpadView != null) trackpadView.invalidate();
    }

    private void handleStartMenuVisibilityChanged(boolean open) {
        if (dockView != null) dockView.rebuildLauncherTile();
        syncGamepadFocus(!open && hasWindowFocus());
        if (open) {
            dismissDockMenu();
            if (keyboard != null) keyboard.resetForModalOverlay();
            /* Snapshot pointer-capture restore state before setFocus(false) clears pointer lock. */
            mouseController.onExternalStartMenuVisibilityChanged(true);
            /* Send wl_keyboard.leave + modifiers(0) so modifiers held while opening never stick in Linux. */
            if (activeWinId > 0) WaylandServer.setFocus(activeWinId, false);
        } else {
            if (keyboard != null) keyboard.resetForModalOverlay();
            if (trackpadView != null && isAlive()) trackpadView.requestFocus();
            if (activeWinId > 0 && resumed && hasWindowFocus() && isAlive()) {
                WaylandServer.setFocus(activeWinId, true);
                int mask = railLogic.getActiveVirtualModMask();
                if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
            }
            mouseController.onExternalStartMenuVisibilityChanged(false);
        }
        KeyBridgeClient.getInstance().updateHost(this, this);
    }

    private String resolveActiveWindowInstanceId() {
        if (activeWinId <= 0) return "";
        List<WaylandServer.WindowSnapshot> wins = WaylandServer.listWindows(null);
        for (WaylandServer.WindowSnapshot w : wins) {
            if (w.winId == activeWinId && !w.instanceId.isEmpty()) return w.instanceId;
        }
        return "";
    }

    private void clearMatchedPendingStartLaunches(String instId, String appId) {
        long now = SystemClock.uptimeMillis();
        for (int i = pendingStartLaunches.size() - 1; i >= 0; i--) {
            PendingStartLaunch psl = pendingStartLaunches.valueAt(i);
            if (psl == null || (now - psl.launchedAtMs) > 30_000L
                    || WindowTaskMatcher.matchWindowScore(instId, "", appId, psl.instId,
                        psl.app.key, psl.app.wmClass, psl.app.execBase) > 0) {
                pendingStartLaunches.removeAt(i);
            }
        }
    }

    private void launchAppFromStartMenu(Instance inst, AppCatalog.LinuxApp app) {
        if (inst == null || app == null || app.desktopWm || !isAlive()) return;
        if (app.terminal) { startActivity(TerminalActivity.buildDedicatedIntent(this, inst.id, app.key)); return; }
        if (WaylandServer.launchPendingBalWindow(this, inst.id, app.key, app.wmClass, app.execBase)) return;
        long now = SystemClock.uptimeMillis();
        for (int i = pendingStartLaunches.size() - 1; i >= 0; i--) {
            PendingStartLaunch stale = pendingStartLaunches.valueAt(i);
            if (stale == null || (now - stale.launchedAtMs) > 30_000L) pendingStartLaunches.removeAt(i);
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
    private void openExternalDisplaySettings() { startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_EXT_DISPLAY)); }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null || isDestroyed()) return;
        OnBackInvokedCallback cb = this::handleBackAction;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        backCb = cb;
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb == null) return;
        try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb); }
        catch (Throwable ignored) {}
        backCb = null;
    }

    private void handleBackAction() {
        if (!isAlive()) return;
        if (ime != null && ime.dismissActionMenuIfOpen()) return;
        if (isStartMenuOpen()) { dismissStartMenu(); return; }
        if (dockMenu != null && dockMenu.isShowing()) { dismissDockMenu(); return; }
        if (activeWinId > 0 && ExternalDisplayController.getInstance().hasProjectedPopups()
                && WaylandServer.dismissPopups(activeWinId)) return;
        if (oledDimmed) { oledDimmed = false; applyOledDimState(); return; }
        long now = SystemClock.uptimeMillis();
        if (lastBackExitMs > 0L && (now - lastBackExitMs) <= DOUBLE_BACK_EXIT_MS) {
            lastBackExitMs = 0L;
            ExternalDisplayController.getInstance().stopProjection(true);
        } else {
            lastBackExitMs = now;
            Toast.makeText(this, I18n.t(S.ext_double_back_exit), Toast.LENGTH_SHORT).show();
        }
    }

    /* ======================== HOST INTERFACES & CALLBACKS ======================== */

    @Override public boolean isOledDimmed() { return oledDimmed; }
    @Override public boolean isStylusNear(long t) { return stylusController != null && stylusController.isStylusNear(t); }
    @Override public void onWakeFromDim() { oledDimmed = false; applyOledDimState(); }

    @Override public Activity getHostActivity() { return this; }
    @Override public int getImeWinId() { return activeWinId; }
    @Override public View getImeTargetView() { return trackpadView; }
    @Override public View getImeRootView() { return root; }
    @Override public void sendSyntheticKey(int evdev, boolean shift) { keyboard.sendSyntheticKey(evdev, shift); }
    @Override public void sendPlainKey(int evdev, boolean shift) { keyboard.sendPlainKey(evdev, shift); }
    @Override public void sendIsolatedChordNoConsume(int evdev, int chordMods) { keyboard.sendIsolatedChord(evdev, chordMods, false); }
    @Override public void consumeVirtualModifiersAfterKey() { keyboard.consumeVirtualModifiersAfterKey(); }
    @Override public boolean hasModalPopup() {
        return (dockMenu != null && dockMenu.isShowing())
            || (ExternalDisplayController.getInstance().hasProjectedPopups()
                && WaylandServer.hasGrabbedPopups(activeWinId));
    }
    @Override public float getImeCursorDensity() { return ExternalDisplayController.getInstance().externalDispPxPerLogicalPx(); }
    @Override public void onImeButtonStateChanged(ImePolicyLogic.FloatingBtnState btnState, boolean en, boolean ad) {
        /* The top-bar icon is always present, so it reflects whether the soft keyboard is
         * shown/requested rather than the floating-button presentation state (which is HIDDEN
         * in AUTO mode with a hardware keyboard or with auto-popup on). */
        imeBtnActive = ime != null && ime.isSoftImeShown();
        syncKbdButton();
    }
    @Override public String getImeLayoutMode() { return WaylandServer.windowImeLayoutMode(this, activeWinId); }
    @Override public String getImeAutoShow() { return WaylandServer.windowImeAutoShow(this, activeWinId); }
    @Override public String getHwKbdMode() {
        return WaylandServer.windowHwKbdMode(this, activeWinId, PrefsStore.getExtHwKbdModeOverride(this));
    }
    @Override public String getFloatingImeButtonTapAction() { return PrefsStore.getImeFloatingBtnTapAction(this); }
    @Override public String getFloatingImeButtonLongPressAction() { return PrefsStore.getImeFloatingBtnLongPressAction(this); }
    @Override public String getImeDismissPolicy() { return WaylandServer.windowImeDismissPolicy(this, activeWinId); }
    @Override public int getActiveVirtualModMask() { return railLogic != null ? railLogic.getActiveVirtualModMask() : 0; }
    @Override public boolean supportsCursorAnchorReporting() { return false; }
    @Override public void onImeSessionLostWhileUnfocused() {
        if (activeWinId > 0 && !hasWindowFocus()) WaylandServer.setFocus(activeWinId, false);
    }

    @Override public int getKeyWinId() { return activeWinId; }
    @Override public boolean isImeTextEditor() { return ime.isTextEditor(); }
    @Override public boolean isImeDebugLogEnabled() { return BuildFlags.DEBUG && PrefsStore.isDebugImeLogcatEnabled(this); }
    @Override public boolean isWaylandImeEnabled() { return ime != null && ime.isWaylandImeEnabled(); }
    @Override public boolean isImeComposing() { return ime != null && ime.isImeComposing(); }
    @Override public boolean isImeWindowHiddenExact() { return ime != null && ime.isImeWindowHiddenExact(); }
    @Override public void onPhysicalTypingKeyToIme() { if (ime != null) ime.onPhysicalTypingKeyToIme(); }
    @Override public void commitImeKeyChars(String text) { ime.commitKeyChars(text); }
    @Override public boolean isPointerLockedOrCaptured() { return mouseController != null && mouseController.isPointerLockedOrCaptured(); }
    @Override public void onEscapePointerConstraint(long timeMs) { escapePointerConstraint(timeMs, true); }
    @Override public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) { return mouseController != null && mouseController.shouldSuppressMouseNavKey(keyCode, nowMs); }
    @Override public void onStylusEraserToggle() { if (stylusController != null) stylusController.toggleStylusEraser(); }
    @Override public boolean onExternalAltTab(boolean reverse) { return ExternalDisplayController.getInstance().cycleWindow(reverse); }
    @Override public KeybindingLogic.Config getKeybindingConfig() { return PrefsStore.getKeybindings(this); }
    @Override public int getKeyContextFlags() {
        return KeybindingLogic.CTX_EXTERNAL_DISPLAY
            | (isPointerLockedOrCaptured() ? KeybindingLogic.CTX_POINTER_LOCKED : 0)
            | (isStartMenuOpen() ? KeybindingLogic.CTX_START_MENU_OPEN : 0);
    }
    @Override public boolean onToggleStartMenu() {
        if (startMenu != null) {
            startMenu.toggle();
            return true;
        }
        return false;
    }
    @Override public boolean onToggleIme() {
        if (activeWinId <= 0 || ime == null) return false;
        ime.toggleManualIme();
        return true;
    }
    @Override public boolean isKeyHostActive() {
        return resumed && hasWindowFocus() && !isStartMenuOpen() && isAlive();
    }

    @Override public int getKeyBridgeRole() { return KeyBridgeLogic.HOST_ROLE_TOUCHPAD; }

    @Override public int getKeyBridgeHostFlags() {
        int flags = KeyBridgeLogic.HOST_FLAG_EXTERNAL_DISPLAY;
        if (resumed && hasWindowFocus() && isAlive()) flags |= KeyBridgeLogic.HOST_FLAG_ACTIVE;
        if (isInMultiWindowMode()) flags |= KeyBridgeLogic.HOST_FLAG_MULTI_WINDOW;
        if (isPointerLockedOrCaptured()) flags |= KeyBridgeLogic.HOST_FLAG_POINTER_LOCKED;
        if (isStartMenuOpen()) flags |= KeyBridgeLogic.HOST_FLAG_START_MENU_OPEN;
        return flags;
    }

    @Override public View getKeyBridgeAnchorView() {
        return getWindow() != null ? getWindow().getDecorView() : root;
    }

    @Override public boolean onBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease) {
        if (ev == null) return false;
        if (isStartMenuOpen()) {
            if (keyboard != null && keyboard.dispatchBridgedStartMenuModalKeyEvent(ev, syntheticRelease)) {
                return true;
            }
            if (syntheticRelease) return true;
            if (startMenu != null && startMenu.dispatchKeyEvent(ev)) {
                return true;
            }
            return super.dispatchKeyEvent(ev);
        }
        return keyboard != null && keyboard.dispatchBridgedKeyEvent(ev, syntheticRelease);
    }

    @Override public void onKeyBridgeDisconnected() {
        if (keyboard != null) keyboard.onKeyBridgeDisconnected();
    }

    @Override
    public void onProjectedWindowChanged(int winId, String title, int cachedImeState, int cachedImeHint,
                                         int cachedImePurpose, boolean cachedImeSuppressAuto, boolean cachedPointerLocked) {
        if (!isAlive()) return;
        long nowMs = SystemClock.uptimeMillis();
        int prevWinId = activeWinId;
        if (prevWinId > 0 && prevWinId != winId) {
            if (keyboard != null) keyboard.resetForModalOverlay();
            mouseController.releaseAllButtons((int) nowMs, true);
            if (stylusController != null) stylusController.onActiveWindowChanging(nowMs);
            trackpadAdapter.cancelActiveGesture(nowMs);
        }
        activeWinId = winId;
        boolean focusedNew = resumed && hasWindowFocus() && !isStartMenuOpen() && activeWinId > 0 && syncGamepadFocus(true);
        if (prevWinId > 0 && prevWinId != winId && !focusedNew) GamepadServer.clearFocusedWindow(prevWinId);
        activeTitle = (title != null && !title.isEmpty()) ? title : (winId > 0 ? ("Linux #" + winId) : "");
        if (topBar != null) topBar.setTitleText(activeWinId > 0 ? activeTitle : I18n.t(S.ext_no_window_short));
        if (activeWinId > 0) {
            WaylandServer.setSoftCursor(activeWinId, true);
            int mask = railLogic.getActiveVirtualModMask();
            if (mask != 0) WaylandServer.setVirtualModifiers(activeWinId, mask);
        }
        mouseController.onExternalProjectedWindowActivated(winId > 0 && cachedPointerLocked);
        if (stylusController != null) stylusController.onActiveWindowChanged(winId);
        ime.onActiveWindowChanged(winId, cachedImeState, cachedImeHint, cachedImePurpose, cachedImeSuppressAuto);
        syncHudState(true); syncCaptureChip(); syncModifierBarVisuals(); syncKbdButton(); refreshWindowDock();
    }

    @Override
    public void onProjectedWindowTitleChanged(int winId, String title) {
        if (!isAlive()) return;
        if (winId == activeWinId && activeWinId > 0) {
            activeTitle = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            if (topBar != null) topBar.setTitleText(activeTitle);
        }
        refreshWindowDock();
    }

    @Override
    public void onExternalMetricsChanged(ExternalDisplayLogic.DisplaySpec display,
                                         ExternalDisplayLogic.ExternalViewport viewport, float refreshHz) {
        if (!isAlive() || topBar == null) return;
        topBar.setMetricsFromSpec(display, viewport, refreshHz);
        if (stylusController != null) {
            stylusController.recomputeActiveRect();
            if (trackpadView != null) trackpadView.invalidate();
        }
    }

    @Override public void onProjectedImeState(int w, int s, int h, int p, boolean sup) { if (w == activeWinId && isAlive()) ime.onImeState(s, h, p, sup); }
    @Override public void onProjectedImeSurrounding(int w, byte[] u, int c, int a, int cs) { if (w == activeWinId && isAlive()) ime.onImeSurrounding(u, c, a, cs); }
    @Override public void onProjectedImeCursor(int w, int x, int y, int cw, int ch) { if (w == activeWinId && isAlive()) ime.onImeCursor(x, y, cw, ch); }
    @Override public void onProjectedPointerLockChanged(int w, boolean locked) {
        if (w != activeWinId || !isAlive()) return;
        mouseController.onExternalProjectedPointerLockChanged(locked);
        syncModifierBarVisuals();
        KeyBridgeClient.getInstance().updateHost(this, this);
    }
    @Override public void onProjectionEnded(boolean disconnected) {
        attachedToController = false;
        dismissDockMenu(); dismissStartMenu();
        if (disconnected && isAlive()) Toast.makeText(this, I18n.t(S.ext_toast_disconnected), Toast.LENGTH_SHORT).show();
        if (isAlive()) finish();
    }
    @Override public String[] getIdleBannerLabels() { return new String[] { I18n.t(S.ext_idle_title), I18n.t(S.ext_idle_sub) }; }
    @Override public void onDockPositionChanged(String newDockPos) {
        if (isAlive() && dockView != null) dockView.applyPosition(newDockPos, false, attachedToController, activeWinId);
    }

    private int dp(int v) { return DimWakeContainer.dp(this, v); }
}
