package today.honkai.oronix.display;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipDescription;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.WaylandImeController;
import today.honkai.oronix.input.WaylandImeHost;
import today.honkai.oronix.input.WaylandInputController;
import today.honkai.oronix.x11.DndBridge;

/**
 * Hosts a single Linux xdg_toplevel surface as a native Android multi-window Activity.
 * Finger input emits native wl_touch, mouse/trackpad emits wl_pointer, and stylus input
 * emits native zwp_tablet_v2 (falling back to wl_pointer when the client does not bind it).
 */
public final class WaylandActivity extends Activity
    implements SurfaceHolder.Callback, WaylandWindowHost, WaylandImeHost, WaylandInputController.Host {
    static final String EXTRA_WIN_ID = "win_id";
    private static final long DOUBLE_BACK_EXIT_MS = 2000L;
    private static final long EXT_QUICK_PILL_MS = 6000L;

    public final class WaylandView extends SurfaceView {
        WaylandView(Context ctx) { super(ctx); }

        @Override
        public void onPointerCaptureChange(boolean hasCapture) {
            super.onPointerCaptureChange(hasCapture);
            input.handlePointerCaptureChange(hasCapture);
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
        public boolean onKeyPreIme(int keyCode, KeyEvent event) {
            if (input.dispatchKeyEventPreIme(event)) return true;
            return super.onKeyPreIme(keyCode, event);
        }
    }

    final WaylandViewportController viewport = new WaylandViewportController(this);
    final ImeLayoutHint layoutHint = new ImeLayoutHint(this);
    final WaylandPopupController popups = new WaylandPopupController(this);
    public final WaylandImeController ime = new WaylandImeController(this);
    final WaylandInputController input = new WaylandInputController(this);
    final WaylandHudController hud = new WaylandHudController(this);

    public void setRailGestureExclusionRect(Rect rect) {
        viewport.setRailGestureExclusionRect(rect);
    }

    public boolean hasPopups() {
        return popups.hasPopups();
    }

    public FrameLayout root;
    public WaylandView sv;
    View dropOverlay;
    public int winId = -1;
    private boolean detachedForProjection = false;
    private boolean dragActive = false;
    private boolean dragEnteredSent = false;
    private boolean dragDropDispatched = false;
    private ClipDescription dragDesc = null;
    private boolean closedByServer = false;
    private boolean hasBeenResumed = false;
    private boolean resumed = false;
    private boolean handoffPending = false;
    private boolean vsyncScheduled = false;
    private Object backCb;
    private long lastBackCloseMs;
    private View extQuickPill;
    private final Runnable dismissExtPillTask = this::dismissExtQuickPill;
    private final ExternalDisplayController.ExternalDisplayListener extDisplayListener =
        new ExternalDisplayController.ExternalDisplayListener() {
            @Override
            public void onExternalStateChanged() {
                if (isFinishing() || isDestroyed()) return;
                syncExternalDisplayBanner();
            }

            @Override
            public void onExternalDisplayConnected(ExternalDisplayLogic.DisplaySpec display) {
                if (isFinishing() || isDestroyed() || !resumed) return;
                syncExternalDisplayBanner();
                boolean willAutoProject = PrefsStore.isExtAutoProjectEnabled(WaylandActivity.this)
                    && !ExternalDisplayController.getInstance().shouldAutoYieldToNativeDesktop(WaylandActivity.this);
                boolean nativeOnly = ExternalDisplayLogic.EXT_MODE_NATIVE_DESKTOP.equals(
                    PrefsStore.getExtDisplayMode(WaylandActivity.this));
                if (display != null && !willAutoProject && !nativeOnly
                        && !ExternalDisplayController.isProjecting()) {
                    showExtQuickPill(display);
                }
            }
        };

    private final Choreographer.FrameCallback frameCb = frameTimeNanos -> {
        vsyncScheduled = false;
        if (winId > 0) WaylandServer.onVsync(winId, frameTimeNanos);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        winId = getIntent() != null ? getIntent().getIntExtra(EXTRA_WIN_ID, -1) : -1;
        String title = winId > 0 ? WaylandServer.registerActivity(winId, this) : null;
        if (title == null) {
            closedByServer = true;
            finishAndRemoveTask();
            return;
        }
        updateTitle(title);
        viewport.requestHighRefreshRate();

        ViewConfiguration vc = ViewConfiguration.get(this);
        int slop = vc.getScaledTouchSlop();
        int dtSlop = vc.getScaledDoubleTapSlop();
        int kbdSlop = Math.max(slop * 2, dp(14));
        long longPressTimeoutMs = Math.max(250L, ViewConfiguration.getLongPressTimeout());
        input.initViewConfiguration(slop * slop, dtSlop * dtSlop, longPressTimeoutMs, ViewConfiguration.getDoubleTapTimeout());
        ime.initViewConfiguration(kbdSlop * kbdSlop, longPressTimeoutMs);

        root = new FrameLayout(this);
        root.setMotionEventSplittingEnabled(true);
        root.setBackgroundColor(Color.BLACK);
        root.setOnTouchListener((v, ev) -> {
            if (input.isTrackpadMode() && input.isFingerTouchEvent(ev)) {
                return input.handleTouchOrMouse(0, ev);
            }
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && winId > 0 && popups.hasPopups()
                && !input.shouldSuppressLetterboxTouch(ev)) {
                WaylandServer.dismissPopups(winId);
            }
            return false;
        });
        viewport.applyWindowChrome(getResources().getConfiguration(), false);
        viewport.installWindowInsets(root);

        sv = new WaylandView(this);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        viewport.onSurfaceViewCreated(sv);
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, ev) -> input.handleTouchOrMouse(0, ev));
        sv.setOnGenericMotionListener((v, ev) -> input.handleGenericMotion(0, ev));
        sv.setOnCapturedPointerListener((v, ev) -> input.handleCapturedPointer(ev));
        sv.setOnDragListener((v, ev) -> handleDrag(ev));
        sv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) ->
            viewport.onSurfaceLayoutChanged(l, t, r, b, ol, ot, or2, ob));
        root.addView(sv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dropOverlay = new View(this);
        GradientDrawable dropBg = new GradientDrawable();
        dropBg.setColor(0x142563EB);
        dropBg.setStroke(dp(3), 0xCC2563EB);
        dropOverlay.setBackground(dropBg);
        dropOverlay.setVisibility(View.GONE);
        dropOverlay.setClickable(false);
        dropOverlay.setFocusable(false);
        dropOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(dropOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        viewport.syncViewportLayout(false);
        ime.attachManualImeButton(root);
        input.attachModifierRail(root);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            viewport.onRootLayoutChanged(v, l, t, r, b);
            ime.clampKbdButton(false);
            hud.updateInsets();
            input.clampModifierRail();
        });
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        setContentView(root);
        applyDisplaySettings();
        registerBackCallback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hasBeenResumed = true;
        resumed = true;
        applyDisplaySettings();
        viewport.onResume();
        ime.onResume();
        WaylandServer.setForeground(this, true);
        if (LinuxService.isMicFgsDeferred()) {
            LinuxService.syncMicPolicy(this);
        }
        input.onResume();
        hud.onResume();
        ExternalDisplayController ext = ExternalDisplayController.getInstance();
        ext.ensureMonitoring(this);
        ext.addListener(extDisplayListener);
        syncExternalDisplayBanner();
        if (hasWindowFocus()) {
            if (winId > 0) WaylandServer.setFocus(winId, true);
            syncGamepadFocus(true);
            input.onWindowFocusGained();
            input.syncPointerCapture();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        viewport.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
        ime.onConfigurationChanged(newConfig);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        if (isInMultiWindowMode) {
            WaylandServer.applyOrientation(this, "", true);
        }
        viewport.applyWindowChrome(newConfig, true);
        if (root != null) root.requestApplyInsets();
        input.onMultiWindowModeChanged();
    }

    @Override
    protected void onPause() {
        resumed = false;
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        dismissExtQuickPill();
        input.onPause();
        syncGamepadFocus(false);
        if (winId > 0) WaylandServer.setFocus(winId, false);
        ime.onPause();
        hud.onPause();
        viewport.onPause();
        lastBackCloseMs = 0L;
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (handoffPending && !isFinishing()) {
            WaylandServer.cancelHandoff(this);
            finishAndRemoveTask();
        }
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            ime.onWindowFocusGainedSync(resumed);
            WaylandTaskController.onWindowFocused(this);
            applyDisplaySettings();
            WaylandServer.syncClipboardFromAndroid(this);
        } else {
            input.onWindowFocusLost();
        }
        if (winId > 0) {
            if (hasFocus || !ime.shouldPreserveGuestFocusOnWindowFocusLost(resumed)) {
                WaylandServer.setFocus(winId, hasFocus);
            }
        }
        syncGamepadFocus(hasFocus);
        if (hasFocus) {
            input.onWindowFocusGained();
            input.syncPointerCapture();
        }
        if (hasFocus && sv != null) {
            sv.post(() -> {
                if (!hasWindowFocus()) return;
                WaylandServer.syncClipboardFromAndroid(this);
                ime.onWindowFocusGainedPost();
            });
        }
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        ExternalDisplayController.getInstance().removeListener(extDisplayListener);
        dismissExtQuickPill();
        input.onDestroy();
        layoutHint.dismissNow();
        popups.onDestroy();
        ime.onDestroy();
        hud.onDestroy();
        viewport.onDestroy();
        unregisterBackCallback();
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        if (handoffPending) WaylandServer.cancelHandoff(this);
        if (dragEnteredSent && !dragDropDispatched && winId > 0) {
            DndBridge.onDragExited(winId);
        }
        dragActive = false;
        dragEnteredSent = false;
        dragDropDispatched = false;
        dragDesc = null;
        if (winId > 0) {
            GamepadServer.clearFocusedWindow(winId);
            WaylandServer.unregisterActivity(winId, this);
            if (!closedByServer && isFinishing()) WaylandServer.requestClose(winId);
        }
        super.onDestroy();
    }

    public int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }

    void applyDisplaySettings() {
        applyDisplaySettings(false);
    }

    void applyDisplaySettings(boolean reattachIfUnchanged) {
        viewport.applyDisplaySettings(reattachIfUnchanged);
        ime.syncHardwareKeyboardPolicy();
        hud.syncSettings();
        ime.refreshDebugSnapshot();
    }

    void onClientSizeChanged(int w, int h) {
        viewport.onClientSizeChanged(w, h);
    }

    boolean hasBeenResumed() { return hasBeenResumed; }

    public boolean isKeyBridgeActive() {
        return resumed && hasWindowFocus() && !detachedForProjection && !isFinishing() && !isDestroyed();
    }

    void markHandoffPending() {
        handoffPending = true;
        closedByServer = true;
    }

    void closeFromServer() {
        handoffPending = false;
        closedByServer = true;
        finishAndRemoveTask();
    }

    /**
     * Cleanly hands off this window to external Presentation projection without closing
     * the Linux client or allowing stale Display-0 pause/surfaceDestroyed callbacks to
     * clobber external focus, soft cursor, or ANativeWindow ownership.
     */
    void detachForExternalProjection() {
        if (detachedForProjection) return;
        detachedForProjection = true;
        input.detachKeyBridge();
        dismissExtQuickPill();
        int oldId = winId;
        handoffPending = false;
        closedByServer = true;
        viewport.cancelPendingReattach();
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        winId = -1;
        if (oldId > 0) {
            GamepadServer.clearFocusedWindow(oldId);
            WaylandServer.unregisterActivity(oldId, this);
        }
        if (!isFinishing() && !isDestroyed()) {
            finishAndRemoveTask();
        }
    }

    @SuppressWarnings("deprecation")
    void updateTitle(String title) {
        setTitle(title);
        Bitmap icon = winId > 0 ? WaylandServer.getWindowIcon(winId) : null;
        if (icon != null) {
            setTaskDescription(new ActivityManager.TaskDescription(title, icon, Color.BLACK));
        } else {
            setTaskDescription(new ActivityManager.TaskDescription(title));
        }
    }

    void scheduleVsync() {
        if (!vsyncScheduled && !isFinishing() && !isDestroyed()) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        viewport.onSurfaceChanged(holder, width, height);
    }

    void reattachSurface() {
        viewport.reattachSurface();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        viewport.cancelPendingReattach();
        input.onSurfaceDestroyed();
        Surface surf = holder != null ? holder.getSurface() : null;
        if (winId > 0 && !detachedForProjection && surf != null) {
            WaylandWindowRegistry.detachSurface(winId, this, 0L, surf);
        }
    }

    @Override public boolean isHostAlive() { return !detachedForProjection && !isFinishing() && !isDestroyed() && winId > 0; }
    @Override public void onHostTitleChanged(int id, String title) { if (id == winId) updateTitle(title); }
    @Override public void onHostClientSizeChanged(int id, int w, int h) { if (id == winId) onClientSizeChanged(w, h); }
    @Override public void onHostRequestVsync(int id) { if (id == winId) scheduleVsync(); }
    @Override public void onHostPopupOpen(int id, int popupId, int x, int y, int w, int h) { if (id == winId) openPopup(popupId, x, y, w, h); }
    @Override public void onHostPopupClose(int id, int popupId) { if (id == winId) closePopup(popupId); }
    @Override public void onHostImeState(int id, int state, int hint, int purpose, boolean suppressAuto) { if (id == winId) onImeState(state, hint, purpose, suppressAuto); }
    @Override public void onHostImeSurrounding(int id, byte[] utf8, int cursorByte, int anchorByte, int cause) { if (id == winId) onImeSurrounding(utf8, cursorByte, anchorByte, cause); }
    @Override public void onHostImeCursor(int id, int x, int y, int w, int h) { if (id == winId) onImeCursor(x, y, w, h); }
    @Override public void onHostPointerLockChanged(int id, boolean locked) { if (id == winId) onPointerLockChanged(locked); }

    /* --- WaylandImeHost --- */
    @Override public Activity getHostActivity() { return this; }
    @Override public int getImeWinId() { return winId; }
    @Override public View getImeTargetView() { return sv; }
    @Override public View getImeRootView() { return root; }
    @Override public void sendSyntheticKey(int evdev, boolean shift) { input.sendSyntheticKey(evdev, shift); }
    @Override public void sendPlainKey(int evdev, boolean shift) { input.sendPlainKey(evdev, shift); }
    @Override public void sendIsolatedChordNoConsume(int evdev, int chordMods) { input.sendIsolatedChord(evdev, chordMods, false); }
    @Override public void consumeVirtualModifiersAfterKey() { input.consumeVirtualModifiersAfterKey(); }
    @Override public boolean hasModalPopup() { return popups.hasPopups() && WaylandServer.hasGrabbedPopups(getActiveWinId()); }
    @Override public int getImeGestureInsetLeft() { return viewport.getGestureInsetLeft(); }
    @Override public int getImeGestureInsetRight() { return viewport.getGestureInsetRight(); }
    @Override public int getImeOverlayBottomInset() {
        return viewport.isImeOverlay() ? viewport.getImeInsetBottom() : 0;
    }
    @Override public void setImeButtonExclusionRect(Rect rect) { viewport.setKbdGestureExclusionRect(rect); }
    @Override public String getImeLayoutMode() { return WaylandServer.windowImeLayoutMode(this, winId); }
    @Override public String getImeAutoShow() { return WaylandServer.windowImeAutoShow(this, winId); }
    @Override public String getHwKbdMode() { return WaylandServer.windowHwKbdMode(this, winId, ""); }
    @Override public boolean isHwKbdAutoShowImeEnabled() { return WaylandServer.windowHwKbdAutoShow(this, winId); }
    @Override public String getFloatingImeButtonMode() { return WaylandServer.windowFloatingBtnMode(this, winId); }
    @Override public String getFloatingImeButtonTapAction() { return PrefsStore.getImeFloatingBtnTapAction(this); }
    @Override public String getFloatingImeButtonLongPressAction() { return PrefsStore.getImeFloatingBtnLongPressAction(this); }
    @Override public String getImeDismissPolicy() { return WaylandServer.windowImeDismissPolicy(this, winId); }
    @Override public boolean isImeDebugActive() { return BuildFlags.DEBUG && PrefsStore.isAnyImeDebugEnabled(this); }
    @Override public boolean isImeDebugLogEnabled() { return BuildFlags.DEBUG && PrefsStore.isDebugImeLogcatEnabled(this); }
    @Override public void onImeCursorRectChanged() { viewport.syncImeOverlayPan(); }
    @Override public void onImeResizeLayoutBounce() { layoutHint.onResizeBounce(winId); }
    @Override public void onImeDebugSnapshotChanged(ImePolicyLogic.ImeDebugSnapshot snapshot) {
        if (BuildFlags.DEBUG) hud.updateImeDebugSnapshot(snapshot);
    }
    @Override public void onImeSessionLostWhileUnfocused() {
        if (winId > 0 && !hasWindowFocus()) WaylandServer.setFocus(winId, false);
    }
    @Override public int getActiveVirtualModMask() { return input != null ? input.getActiveVirtualModMask() : 0; }

    /* --- WaylandInputController.Host --- */
    @Override public Context getHostContext() { return this; }
    @Override public int getActiveWinId() { return winId; }
    @Override public boolean isInputHostAlive() { return !isFinishing() && !isDestroyed(); }
    @Override public View getSurfaceView() { return sv; }
    @Override public FrameLayout getRootContainer() { return root; }
    @Override public WaylandImeController getImeController() { return ime; }
    @Override public View getKeyBridgeAnchorView() { return getWindow() != null ? getWindow().getDecorView() : root; }
    @Override public void onExternalProjectRequested(int targetWinId) {
        if (targetWinId > 0 && !isFinishing() && !isDestroyed()) {
            ExternalDisplayController.getInstance().startProjection(this, 0, targetWinId);
        }
    }

    private void syncExternalDisplayBanner() {
        boolean connected = ExternalDisplayController.getInstance().hasAvailableDisplay();
        boolean projecting = ExternalDisplayController.isProjecting();
        input.setExternalDisplayAvailable(connected && !projecting);
        if (!connected || projecting) {
            dismissExtQuickPill();
        }
    }

    private void showExtQuickPill(ExternalDisplayLogic.DisplaySpec display) {
        dismissExtQuickPill();
        if (display == null || root == null || winId <= 0 || isFinishing() || isDestroyed()) return;

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setFocusable(false);
        pill.setFocusableInTouchMode(false);
        pill.setClickable(true);
        pill.setElevation(dp(6));
        pill.setPadding(dp(12), dp(8), dp(8), dp(8));

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(999));
        bg.setColor(0xE61C2029);
        bg.setStroke(dp(1), 0x8060A5FA);
        pill.setBackground(bg);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_display);
        icon.setImageTintList(ColorStateList.valueOf(0xFF93C5FD));
        icon.setFocusable(false);
        icon.setFocusableInTouchMode(false);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(16), dp(16));
        ilp.setMarginEnd(dp(8));
        pill.addView(icon, ilp);

        String label = display.shortLabel();
        if (label == null || label.isEmpty()) label = I18n.t(S.ext_display_generic);
        TextView tv = new TextView(this);
        tv.setText(I18n.t(S.ext_quick_pill_prompt, label));
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(300));
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        pill.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView close = new ImageView(this);
        close.setImageResource(R.drawable.ic_close);
        close.setImageTintList(ColorStateList.valueOf(0xFFD1D5DB));
        close.setContentDescription(I18n.t(S.common_close));
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        close.setFocusable(false);
        close.setFocusableInTouchMode(false);
        int cpad = dp(5);
        close.setPadding(cpad, cpad, cpad, cpad);
        close.setOnClickListener(v -> dismissExtQuickPill());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(26), dp(26));
        clp.setMarginStart(dp(6));
        pill.addView(close, clp);

        final int targetDisplayId = display.displayId;
        pill.setOnClickListener(v -> {
            dismissExtQuickPill();
            if (winId > 0 && !isFinishing() && !isDestroyed()) {
                ExternalDisplayController.getInstance().startProjection(
                    WaylandActivity.this, targetDisplayId, winId);
            }
        });

        int topMargin = dp(24) + Math.max(0, viewport.getRawCutoutTop() - root.getPaddingTop());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.setMargins(dp(16), topMargin, dp(16), 0);
        root.addView(pill, lp);
        extQuickPill = pill;
        root.removeCallbacks(dismissExtPillTask);
        root.postDelayed(dismissExtPillTask, EXT_QUICK_PILL_MS);
    }

    private void dismissExtQuickPill() {
        if (root != null) {
            root.removeCallbacks(dismissExtPillTask);
            if (extQuickPill != null) root.removeView(extQuickPill);
        }
        extQuickPill = null;
    }

    void onImeState(int state, int hint, int purpose, boolean suppressAuto) {
        ime.onImeState(state, hint, purpose, suppressAuto);
    }

    void onImeSurrounding(byte[] utf8, int cursorByte, int anchorByte, int cause) {
        ime.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
    }

    void onImeCursor(int x, int y, int w, int h) {
        ime.onImeCursor(x, y, w, h);
    }

    void openPopup(int popupId, int x, int y, int w, int h) {
        popups.openPopup(popupId, x, y, w, h);
    }

    void closePopup(int popupId) {
        popups.closePopup(popupId);
    }

    void onPointerLockChanged(boolean locked) {
        input.onPointerLockChanged(locked);
    }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null || winId <= 0 || isDestroyed()) return;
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

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (winId > 0) {
            handleBackAction();
            return;
        }
        super.onBackPressed();
    }

    private void handleBackAction() {
        if (handoffPending) {
            WaylandServer.cancelHandoff(this);
            finishAndRemoveTask();
            return;
        }
        if (winId <= 0 || isFinishing() || isDestroyed()) return;
        if (ime.dismissActionMenuIfOpen()) return;
        if (popups.hasPopups() && WaylandServer.dismissPopups(winId)) return;
        String mode = WaylandServer.windowBackMode(this, winId);
        if (ViewportLayoutLogic.BACK_MODE_IGNORE.equals(mode)) return;
        if (ViewportLayoutLogic.BACK_MODE_BACKGROUND.equals(mode)) {
            WaylandServer.moveWindowChainToBack(winId, this);
            return;
        }
        if (ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE.equals(mode)) {
            if (WaylandServer.hasParentWindow(winId)) {
                WaylandServer.requestClose(winId);
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (lastBackCloseMs > 0L && (now - lastBackCloseMs) <= DOUBLE_BACK_EXIT_MS) {
                lastBackCloseMs = 0L;
                WaylandServer.requestClose(winId);
            } else {
                lastBackCloseMs = now;
                Toast.makeText(this, I18n.t(S.wayland_double_back_close), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (ViewportLayoutLogic.BACK_MODE_NAV_BACK.equals(mode)) {
            input.sendIsolatedChord(WaylandInputController.EVDEV_BACK, 0);
            return;
        }
        input.sendIsolatedChord(WaylandInputController.EVDEV_ESC, 0);
    }

    private void setDropHighlight(boolean visible) {
        if (dropOverlay != null) dropOverlay.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private boolean handleDrag(DragEvent ev) {
        if (ev == null) return false;
        switch (ev.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                dragActive = false;
                dragEnteredSent = false;
                dragDropDispatched = false;
                dragDesc = ev.getClipDescription();
                return winId > 0 && DndBridge.onDragStarted(dragDesc);
            case DragEvent.ACTION_DRAG_ENTERED: {
                if (winId <= 0) return false;
                input.cancelActiveGestures((int) SystemClock.uptimeMillis());
                if (ev.getClipDescription() != null) dragDesc = ev.getClipDescription();
                dragActive = true;
                dragEnteredSent = false;
                dragDropDispatched = false;
                setDropHighlight(true);
                /* Defer Wayland enter to the first ACTION_DRAG_LOCATION because ACTION_DRAG_ENTERED reports (0, 0). */
                return true;
            }
            case DragEvent.ACTION_DRAG_LOCATION:
                if (dragActive && winId > 0) {
                    if (!dragEnteredSent) {
                        dragEnteredSent = true;
                        DndBridge.onDragEntered(winId, ev.getX(), ev.getY(), dragDesc);
                    } else {
                        DndBridge.onDragLocation(winId, (int) SystemClock.uptimeMillis(), ev.getX(), ev.getY());
                    }
                }
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
                setDropHighlight(false);
                if (dragEnteredSent && winId > 0) DndBridge.onDragExited(winId);
                dragActive = false;
                dragEnteredSent = false;
                return true;
            case DragEvent.ACTION_DROP: {
                setDropHighlight(false);
                dragActive = false;
                dragEnteredSent = false;
                dragDesc = null;
                if (winId <= 0 || sv == null) return false;
                boolean accepted = DndBridge.onDrop(this, winId, ev.getX(), ev.getY(),
                    sv.getWidth(), sv.getHeight(), ev);
                dragDropDispatched = accepted;
                return accepted;
            }
            case DragEvent.ACTION_DRAG_ENDED:
                setDropHighlight(false);
                /* Android sends ACTION_DRAG_ENDED immediately after ACTION_DROP; keep the Wayland offer alive while staging. */
                if (dragEnteredSent && !dragDropDispatched && winId > 0) {
                    DndBridge.onDragExited(winId);
                }
                dragActive = false;
                dragEnteredSent = false;
                dragDropDispatched = false;
                dragDesc = null;
                return true;
            default:
                return false;
        }
    }

    private void syncGamepadFocus(boolean hasFocus) {
        if (hasFocus && winId > 0 && !detachedForProjection && !isFinishing() && !isDestroyed()) {
            String instId = WaylandServer.resolveInstanceIdForWindow(winId);
            if (instId != null && !instId.isEmpty()) {
                GamepadServer.setFocusedInstance(instId, winId);
                return;
            }
        }
        if (winId > 0) {
            GamepadServer.clearFocusedWindow(winId);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (GamepadServer.dispatchKeyEvent(ev)) return true;
        return input.dispatchKeyEvent(ev) || super.dispatchKeyEvent(ev);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (GamepadServer.dispatchGenericMotionEvent(ev)) return true;
        return super.dispatchGenericMotionEvent(ev);
    }
}
