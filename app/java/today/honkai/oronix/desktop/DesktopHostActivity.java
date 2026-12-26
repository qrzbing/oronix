package today.honkai.oronix.desktop;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandHudController;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.WaylandImeController;
import today.honkai.oronix.input.WaylandImeHost;
import today.honkai.oronix.input.WaylandInputController;
import today.honkai.oronix.portal.SafPathResolver;
import today.honkai.oronix.ui.UiKit;
import today.honkai.oronix.x11.DndBridge;
import today.honkai.oronix.x11.DndLogic;

/**
 * Fullscreen single-Activity host for per-instance External Linux Desktop WMs:
 * dual-sibling {@link SurfaceControl} layering (canvas + native HW cursor), strict anti-ANR
 * teardown, lightweight native fallback overlay while disconnected, and full reuse of Oronix
 * IME, KeyBridge, keyboard routing, clipboard, DnD, gamepad, modifier rail, and Start Menu.
 */
public final class DesktopHostActivity extends Activity implements
        SurfaceHolder.Callback,
        DisplayManager.DisplayListener,
        WaylandImeHost,
        WaylandInputController.Host,
        WaylandTaskController.DesktopStartMenuHost {

    public static final String EXTRA_INSTANCE_ID = "instance_id";
    public static final String EXTRA_WM_CMD      = "wm_cmd";
    public static final String EXTRA_WM_NAME     = "wm_name";
    public static final String EXTRA_APP_KEY     = "app_key";

    private static final String TAG = "OronixDesktop";
    private static final long MAX_DND_FILE_BYTES = 512L * 1024L * 1024L;
    static final ExecutorService DESKTOP_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixDesktop");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger DND_BATCH_SEQ = new AtomicInteger(1);

    private static final class LaunchSpec {
        final Instance inst;
        final String wmCmd;
        final String wmName;
        final String appKey;

        LaunchSpec(Instance inst, String wmCmd, String wmName, String appKey) {
            this.inst = inst;
            this.wmCmd = wmCmd;
            this.wmName = wmName != null ? wmName.trim() : "";
            this.appKey = appKey != null ? appKey.trim() : "";
        }
    }

    public static Intent buildIntent(Context ctx, String instanceId, String wmCmd,
                                     String wmName, String appKey) {
        Intent i = new Intent(ctx, DesktopHostActivity.class);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        if (wmCmd != null && !wmCmd.isEmpty()) i.putExtra(EXTRA_WM_CMD, wmCmd);
        if (wmName != null && !wmName.isEmpty()) i.putExtra(EXTRA_WM_NAME, wmName);
        if (appKey != null && !appKey.isEmpty()) i.putExtra(EXTRA_APP_KEY, appKey);
        return i;
    }

    public static Intent buildBringToFrontIntent(Context ctx, String instanceId) {
        return buildIntent(ctx, instanceId, null, null, null);
    }

    private final class DesktopSurfaceView extends SurfaceView {
        DesktopSurfaceView(Context ctx) { super(ctx); }
        @Override public void onPointerCaptureChange(boolean hasCapture) { super.onPointerCaptureChange(hasCapture); input.handlePointerCaptureChange(hasCapture); }
        @Override public boolean onCheckIsTextEditor() { return ime.isTextEditor(); }
        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) { return ime.createInputConnection(this, outAttrs); }
        @Override public boolean onKeyPreIme(int keyCode, KeyEvent ev) {
            if (startMenu != null && startMenu.isShowing()) return super.onKeyPreIme(keyCode, ev);
            return input.dispatchKeyEventPreIme(ev) || super.onKeyPreIme(keyCode, ev);
        }
        @Override public boolean onTouchEvent(MotionEvent ev) { return handleCanvasTouchOrMouse(ev); }
        @Override public boolean onGenericMotionEvent(MotionEvent ev) { return handleCanvasGenericMotion(ev) || super.onGenericMotionEvent(ev); }
        @Override public boolean onCapturedPointerEvent(MotionEvent ev) { return handleCapturedPointer(ev); }
        @Override public boolean onDragEvent(DragEvent ev) { return handleDrag(ev); }
    }

    final WaylandImeController ime = new WaylandImeController(this);
    final WaylandInputController input = new WaylandInputController(this);
    private final WaylandHudController hud = new WaylandHudController(new WaylandHudController.Host() {
        @Override public Activity getHostActivity() { return DesktopHostActivity.this; }
        @Override public FrameLayout getHudRoot() { return root; }
        @Override public int getHudWinId() { return getImeWinId(); }
        @Override public int dp(int v) { return DesktopHostActivity.this.dp(v); }
        @Override public int getCutoutTop() { return safeTopPx; }
        @Override public int getCutoutLeft() { return safeLeftPx; }
        @Override public int getCutoutRight() { return safeRightPx; }
        @Override public ImePolicyLogic.ImeDebugSnapshot queryImeDebugSnapshot() {
            return BuildFlags.DEBUG ? ime.buildDebugSnapshot() : null;
        }
    });
    private DesktopSessionHost sessionHost;
    private WaylandTaskController.DesktopStartMenuHandle startMenu;

    private FrameLayout root;
    private DesktopSurfaceView sv;
    private FrameLayout fallbackOverlay;
    private TextView fallbackTitleTv;
    private TextView fallbackStatusTv;
    private SurfaceControl desktopSc;
    private Surface desktopSurface;
    private int surfaceW, surfaceH;

    private String instanceName = "";
    private String wmDisplayName = "";
    private float targetRefreshHz = 60f, appliedSurfaceHz, appliedViewFrameRate;
    private DisplayManager displayManager;
    private boolean displayListenerRegistered, resumed, exiting, imeVisible;
    private int safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, gestureLeftPx, gestureRightPx, imeBottomPx;
    private Object backCb;

    private final int[] touchIds = new int[DesktopWmLogic.MAX_TOUCH_POINTERS];
    private final float[] touchXs = new float[DesktopWmLogic.MAX_TOUCH_POINTERS];
    private final float[] touchYs = new float[DesktopWmLogic.MAX_TOUCH_POINTERS];
    private int lastMouseButtons, dragWinId;
    private boolean dragActive, dragDropDispatched;
    private ClipDescription dragDesc;
    private final Runnable instanceStateListener = this::onInstanceStateChanged;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        LaunchSpec spec = resolveLaunchSpec(getIntent());
        if (!WaylandServer.isRunning() || spec == null) {
            Toast.makeText(this, I18n.t(S.desktop_wm_need_instance), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        instanceName = (spec.inst.name != null && !spec.inst.name.isEmpty()) ? spec.inst.name : spec.inst.id;
        wmDisplayName = spec.wmName;
        sessionHost = new DesktopSessionHost(this, spec.inst.id, spec.wmCmd);
        updateTaskDescription(spec.inst, spec.appKey);
        requestHighRefreshRate(true);

        ViewConfiguration vc = ViewConfiguration.get(this);
        int slop = vc.getScaledTouchSlop(), dtSlop = vc.getScaledDoubleTapSlop();
        int kbdSlop = Math.max(slop * 2, dp(14));
        long lpMs = Math.max(250L, ViewConfiguration.getLongPressTimeout());
        input.initViewConfiguration(slop * slop, dtSlop * dtSlop, lpMs, ViewConfiguration.getDoubleTapTimeout());
        ime.initViewConfiguration(kbdSlop * kbdSlop, lpMs);

        root = new FrameLayout(this);
        root.setMotionEventSplittingEnabled(true);
        root.setBackgroundColor(Color.BLACK);
        applyWindowChrome(getResources().getConfiguration(), false);
        installWindowInsets(root);

        sv = new DesktopSurfaceView(this);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        appliedViewFrameRate = WaylandTaskController.applyViewRequestedFrameRate(sv, targetRefreshHz, appliedViewFrameRate, true);
        sv.getHolder().addCallback(this);
        root.addView(sv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildFallbackOverlay(root);
        updateFallbackOverlay(false, "", DesktopWmSupervisor.State.STARTING, sessionHost.desktopWm);

        ime.attachManualImeButton(root);
        input.attachModifierRail(root);
        startMenu = WaylandTaskController.createDesktopStartMenu(this);
        if (startMenu != null) {
            root.addView(startMenu.getRootView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            ime.clampKbdButton(false);
            input.clampModifierRail();
        });
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        setContentView(root);
        applyWindowChrome(getResources().getConfiguration(), true);
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = this::handleBackAction;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
            backCb = cb;
        }
        LinuxService.addStateListener(instanceStateListener);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (exiting || !isHostAlive() || intent == null) return;
        String reqWm = DesktopWmLogic.normalizeDesktopWm(intent.getStringExtra(EXTRA_WM_CMD));
        if (reqWm.isEmpty()) {
            /* Bring-to-front intent for the already-active desktop session; preserve getIntent(). */
            return;
        }
        LaunchSpec next = resolveLaunchSpec(intent);
        if (next == null) return;
        setIntent(intent);
        if (sessionHost != null && next.inst.id.equals(sessionHost.instanceId)
                && next.wmCmd.equals(sessionHost.desktopWm)) {
            if (!next.wmName.isEmpty() && !next.wmName.equals(wmDisplayName)) {
                wmDisplayName = next.wmName;
                updateTaskDescription(next.inst, next.appKey);
            }
            return;
        }
        switchSessionHost(next);
    }

    private LaunchSpec resolveLaunchSpec(Intent intent) {
        if (intent == null) return null;
        String reqId = intent.getStringExtra(EXTRA_INSTANCE_ID);
        String reqWm = DesktopWmLogic.normalizeDesktopWm(intent.getStringExtra(EXTRA_WM_CMD));
        if (reqId == null || reqId.isEmpty() || !DesktopWmLogic.isEnabled(reqWm) || !LinuxService.isRunning(reqId)) {
            return null;
        }
        Instance inst = InstanceStore.find(this, reqId);
        if (inst == null) return null;
        return new LaunchSpec(inst, reqWm, intent.getStringExtra(EXTRA_WM_NAME), intent.getStringExtra(EXTRA_APP_KEY));
    }

    private void switchSessionHost(LaunchSpec next) {
        if (startMenu != null && startMenu.isShowing()) startMenu.dismiss();
        if (sessionHost != null) {
            teardownSurfaceSink(false);
            sessionHost.destroy();
            sessionHost = null;
        }
        instanceName = (next.inst.name != null && !next.inst.name.isEmpty()) ? next.inst.name : next.inst.id;
        wmDisplayName = next.wmName;
        sessionHost = new DesktopSessionHost(this, next.inst.id, next.wmCmd);
        updateTaskDescription(next.inst, next.appKey);
        sessionHost.onInsetsChanged(safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, imeBottomPx, imeVisible);
        sessionHost.setPaused(!resumed);
        updateFallbackOverlay(false, "", DesktopWmSupervisor.State.STARTING, sessionHost.desktopWm);
        if (sv != null) {
            SurfaceHolder h = sv.getHolder();
            int w = sv.getWidth(), hPx = sv.getHeight();
            if (h != null && h.getSurface() != null && h.getSurface().isValid() && w > 0 && hPx > 0) {
                openDualSiblingSink(h, w, hPx);
            }
        }
    }

    private void updateTaskDescription(Instance inst, String appKey) {
        String label = !wmDisplayName.isEmpty()
            ? wmDisplayName
            : (sessionHost != null && DesktopWmLogic.isManual(sessionHost.desktopWm)
                ? I18n.t(S.desktop_wm_manual_short)
                : (instanceName.isEmpty() ? "Desktop" : instanceName));
        AppCatalog.LinuxApp app = (inst != null && appKey != null && !appKey.isEmpty())
            ? AppCatalog.findCachedApp(inst.id, appKey) : null;
        Bitmap cached = (inst != null && app != null) ? AppCatalog.getCachedIcon(this, inst, app) : null;
        applyTaskDescription(label, cached);
        if (cached == null && inst != null && app != null) {
            final String expectedInstId = inst.id;
            final String expectedName = wmDisplayName;
            AppCatalog.loadIconAsync(this, inst, app, loaded -> {
                if (loaded != null && isHostAlive() && !exiting
                        && sessionHost != null && expectedInstId.equals(sessionHost.instanceId)
                        && expectedName.equals(wmDisplayName)) {
                    applyTaskDescription(label, loaded);
                }
            });
        }
    }

    @SuppressWarnings("deprecation")
    private void applyTaskDescription(String label, Bitmap icon) {
        setTitle(label);
        setTaskDescription(new ActivityManager.TaskDescription(label, icon, 0xFF0E131B));
    }

    private void buildFallbackOverlay(FrameLayout container) {
        fallbackOverlay = new FrameLayout(this);
        fallbackOverlay.setClickable(false);
        fallbackOverlay.setFocusable(false);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.roundRectStroke(this, 0xCC12141A, 0x33FFFFFF, 1f, 20f));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));

        fallbackTitleTv = UiKit.text(this, "", 16f, 0xFFF3F6FB, UiKit.SANS_BOLD);
        fallbackTitleTv.setGravity(Gravity.CENTER);
        card.addView(fallbackTitleTv);

        fallbackStatusTv = UiKit.text(this, "", 13f, 0xFFB8C2D4, UiKit.SANS);
        fallbackStatusTv.setGravity(Gravity.CENTER);
        fallbackStatusTv.setPadding(0, dp(6), 0, 0);
        card.addView(fallbackStatusTv);

        LinearLayout btns = UiKit.buttonRow(this);
        btns.setGravity(Gravity.CENTER);
        LinearLayout appsBtn = UiKit.tonalButton(this, I18n.t(S.desktop_wm_btn_apps),
            R.drawable.ic_apps, 0xFF23324D, 0xFF8AB4F8, 0xFF2D4164);
        appsBtn.setOnClickListener(v -> toggleStartMenu());

        LinearLayout retryBtn = UiKit.tonalButton(this, I18n.t(S.desktop_wm_btn_retry),
            R.drawable.ic_refresh, 0xFF222834, 0xFFE6ECF5, 0xFF323A4A);
        retryBtn.setOnClickListener(v -> {
            if (sessionHost != null) sessionHost.retryWm();
        });

        LinearLayout rootlessBtn = UiKit.tonalButton(this, I18n.t(S.desktop_wm_btn_rootless),
            R.drawable.ic_close, 0xFF382026, 0xFFF28B82, 0xFF4C2B33);
        rootlessBtn.setOnClickListener(v -> exitDesktop(false, "user_rootless"));

        btns.addView(appsBtn);
        btns.addView(retryBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        btns.addView(rootlessBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        card.addView(btns, UiKit.lpWrap(this, 0, 14, 0, 0));

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        clp.leftMargin = dp(24);
        clp.rightMargin = dp(24);
        fallbackOverlay.addView(card, clp);

        container.addView(fallbackOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    void onWmOverlayState(boolean connected, String clientName,
                          DesktopWmSupervisor.State supState, String detail) {
        if (!isHostAlive()) return;
        updateFallbackOverlay(connected, clientName, supState, detail);
    }

    private void updateFallbackOverlay(boolean connected, String clientName,
                                       DesktopWmSupervisor.State supState, String detail) {
        if (fallbackOverlay == null) return;
        if (connected) {
            fallbackOverlay.setVisibility(View.GONE);
            return;
        }
        String wmLabel = !wmDisplayName.isEmpty()
            ? wmDisplayName
            : (sessionHost != null
                ? (DesktopWmLogic.isManual(sessionHost.desktopWm)
                    ? I18n.t(S.desktop_wm_manual_short) : sessionHost.desktopWm)
                : "");
        fallbackTitleTv.setText(instanceName.isEmpty() ? wmLabel : (instanceName + "  ·  " + wmLabel));

        String status;
        if (supState == DesktopWmSupervisor.State.WAITING_MANUAL) {
            status = I18n.t(S.desktop_wm_status_manual, DesktopWmLogic.GUEST_SOCKET_PATH);
        } else if (supState == DesktopWmSupervisor.State.RESTARTING) {
            status = I18n.t(S.desktop_wm_status_restarting, detail != null ? detail : "");
        } else if (supState == DesktopWmSupervisor.State.CRASHED
                || supState == DesktopWmSupervisor.State.FAILED) {
            status = I18n.t(S.desktop_wm_status_exited,
                (detail != null && !detail.isEmpty()) ? detail : wmLabel);
        } else {
            status = I18n.t(S.desktop_wm_status_starting, wmLabel);
        }
        fallbackStatusTv.setText(status);
        fallbackOverlay.setVisibility(View.VISIBLE);
    }

    private void onInstanceStateChanged() {
        if (startMenu != null) startMenu.onInstanceStateChanged();
        if (!exiting && sessionHost != null && !LinuxService.isRunning(sessionHost.instanceId)) {
            exitDesktop(false, "instance_stopped");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (exiting || sessionHost == null) return;
        if (!LinuxService.isRunning(sessionHost.instanceId)) {
            exitDesktop(false, "instance_stopped");
            return;
        }
        resumed = true;
        applyWindowChrome(getResources().getConfiguration(), true);
        if (!displayListenerRegistered) {
            displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager != null) {
                displayManager.registerDisplayListener(this, WaylandServer.MAIN);
                displayListenerRegistered = true;
            }
        }
        requestHighRefreshRate(false);
        ime.onResume();
        hud.onResume();
        WaylandServer.setForeground(this, true);
        if (LinuxService.isMicFgsDeferred()) LinuxService.syncMicPolicy(this);
        input.onResume();
        sessionHost.setPaused(false);
        if (hasWindowFocus()) {
            WaylandServer.syncClipboardFromAndroid(this);
            syncGamepadFocus(true);
            input.onWindowFocusGained();
            input.syncPointerCapture();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (sessionHost != null) sessionHost.setPaused(true);
        input.onPause();
        syncGamepadFocus(false);
        ime.onPause();
        hud.onPause();
        if (displayListenerRegistered && displayManager != null) {
            displayListenerRegistered = false;
            try { displayManager.unregisterDisplayListener(this); } catch (Throwable ignored) {}
        }
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        LinuxService.removeStateListener(instanceStateListener);
        if (displayListenerRegistered && displayManager != null) {
            displayListenerRegistered = false;
            try { displayManager.unregisterDisplayListener(this); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 33 && backCb != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb); } catch (Throwable ignored) {}
            backCb = null;
        }
        if (startMenu != null && startMenu.isShowing()) startMenu.dismiss();
        syncGamepadFocus(false);
        input.onDestroy();
        ime.onDestroy();
        hud.onDestroy();
        if (sessionHost != null) {
            teardownSurfaceSink(false);
            sessionHost.destroy();
            sessionHost = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyWindowChrome(newConfig, true);
        requestHighRefreshRate(false);
        if (root != null) root.requestApplyInsets();
        ime.onConfigurationChanged(newConfig);
        if (startMenu != null) startMenu.onConfigurationChanged();
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        applyWindowChrome(newConfig, true);
        if (root != null) root.requestApplyInsets();
        input.onMultiWindowModeChanged();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            WaylandTaskController.onWindowFocused(this);
            applyWindowChrome(getResources().getConfiguration(), true);
            WaylandServer.syncClipboardFromAndroid(this);
        } else {
            input.onWindowFocusLost();
        }
        syncGamepadFocus(hasFocus && !isStartMenuOpen());
        if (hasFocus) {
            input.onWindowFocusGained();
            input.syncPointerCapture();
            if (sv != null) {
                sv.post(() -> {
                    if (!hasWindowFocus()) return;
                    WaylandServer.syncClipboardFromAndroid(this);
                    ime.onWindowFocusGainedPost();
                });
            }
        }
    }

    @Override public void onDisplayAdded(int displayId) {}
    @Override public void onDisplayRemoved(int displayId) {}
    @Override public void onDisplayChanged(int displayId) {
        if (!isHostAlive()) return;
        Display d = resolveActivityDisplay();
        if (d == null || d.getDisplayId() == displayId) requestHighRefreshRate(false);
    }

    /* ======================== DUAL-SIBLING SURFACECONTROL & ANTI-ANR ======================== */

    @Override public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (exiting || sessionHost == null || width <= 0 || height <= 0) return;
        requestHighRefreshRate(false);
        if (desktopSc == null || desktopSurface == null || !desktopSurface.isValid()) {
            openDualSiblingSink(holder, width, height);
            return;
        }
        if (width != surfaceW || height != surfaceH) {
            surfaceW = width;
            surfaceH = height;
            try { new SurfaceControl.Transaction().setBufferSize(desktopSc, width, height).apply(); } catch (Throwable ignored) {}
            applyChildSurfaceFrameRate(desktopSurface, targetRefreshHz, false);
            sessionHost.resizeSink(width, height, getResources().getDisplayMetrics().densityDpi, targetRefreshHz);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        input.onSurfaceDestroyed();
        teardownSurfaceSink(false);
    }

    private void openDualSiblingSink(SurfaceHolder holder, int width, int height) {
        if (sv == null || sessionHost == null || sessionHost.sinkSuspended) return;
        SurfaceControl rootSc = sv.getSurfaceControl();
        Surface cursorParentSurface = holder != null ? holder.getSurface() : null;
        if (rootSc == null || !rootSc.isValid() || cursorParentSurface == null || !cursorParentSurface.isValid()) return;
        SurfaceControl sc = null;
        Surface surf = null;
        try {
            sc = new SurfaceControl.Builder().setName("oronix-desktop").setParent(rootSc).setBufferSize(width, height).build();
            new SurfaceControl.Transaction().setVisibility(sc, true).setLayer(sc, 0).apply();
            surf = new Surface(sc);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to create desktop child SurfaceControl", t);
            if (surf != null) { try { surf.release(); } catch (Throwable ignored) {} }
            if (sc != null) { try { sc.release(); } catch (Throwable ignored) {} }
            exitDesktop(true, "surface_control_failed");
            return;
        }
        appliedSurfaceHz = 0f;
        applyChildSurfaceFrameRate(surf, targetRefreshHz, true);
        appliedViewFrameRate = WaylandTaskController.applyViewRequestedFrameRate(sv, targetRefreshHz, appliedViewFrameRate, true);

        int dpi = getResources().getDisplayMetrics().densityDpi;
        if (!sessionHost.openSink(surf, cursorParentSurface, width, height, dpi, targetRefreshHz)) {
            try { new SurfaceControl.Transaction().setVisibility(sc, false).reparent(sc, null).apply(); } catch (Throwable ignored) {}
            try { surf.release(); } catch (Throwable ignored) {}
            try { sc.release(); } catch (Throwable ignored) {}
            exitDesktop(true, "open_sink_failed");
            return;
        }
        desktopSc = sc;
        desktopSurface = surf;
        surfaceW = width;
        surfaceH = height;
    }

    private void teardownSurfaceSink(boolean notifyRestore) {
        SurfaceControl sc = desktopSc;
        Surface surf = desktopSurface;
        detachChildSurfaceRefs(sc);
        if (sessionHost != null) sessionHost.stopWmAndIpc();
        boolean drained = sessionHost == null || sessionHost.closeSinkBounded(notifyRestore, 150);
        if (drained) releaseChildSurface(surf, sc);
    }

    void onSinkSuspended(boolean drained) {
        SurfaceControl sc = desktopSc;
        Surface surf = desktopSurface;
        detachChildSurfaceRefs(sc);
        if (sessionHost != null) sessionHost.onSurfaceSinkClosed();
        if (drained) releaseChildSurface(surf, sc);
    }

    void onSinkResumed() {
        if (!isHostAlive() || exiting || sv == null) return;
        SurfaceHolder h = sv.getHolder();
        int w = sv.getWidth(), hPx = sv.getHeight();
        if (h != null && h.getSurface() != null && h.getSurface().isValid() && w > 0 && hPx > 0) {
            openDualSiblingSink(h, w, hPx);
        }
    }

    private void detachChildSurfaceRefs(SurfaceControl sc) {
        desktopSc = null;
        desktopSurface = null;
        surfaceW = 0;
        surfaceH = 0;
        appliedSurfaceHz = 0f;
        if (sc != null) {
            try { new SurfaceControl.Transaction().setVisibility(sc, false).reparent(sc, null).apply(); } catch (Throwable ignored) {}
        }
    }

    private static void releaseChildSurface(Surface surf, SurfaceControl sc) {
        if (surf != null) { try { surf.release(); } catch (Throwable ignored) {} }
        if (sc != null) { try { sc.release(); } catch (Throwable ignored) {} }
    }

    @SuppressWarnings("deprecation")
    void exitDesktop(boolean fallback, String detail) {
        if (exiting) return;
        exiting = true;
        if (startMenu != null && startMenu.isShowing()) startMenu.dismiss();
        int preferredWinId = sessionHost != null ? sessionHost.focusedWinId : 0;
        String instId = sessionHost != null ? sessionHost.instanceId : "";
        if (sessionHost != null) {
            sessionHost.stopWmAndIpc();
            sessionHost.unregisterBridgeForExit();
            teardownSurfaceSink(false);
            sessionHost.destroy();
            sessionHost = null;
        }
        if (fallback && detail != null && !detail.isEmpty()) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, "Desktop", "Falling back to Rootless 1:1: " + detail);
        }
        if (WaylandServer.isRunning() && WaylandServer.windowCount() > 0 && !"instance_stopped".equals(detail)) {
            WaylandTaskController.restoreWindowsToRootlessFromDesktop(this, preferredWinId, instId);
        }
        finish();
        if (Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        else overridePendingTransition(0, 0);
    }

    /* ======================== DISPLAY, CHROME & INSETS ======================== */

    @SuppressWarnings("deprecation")
    private Display resolveActivityDisplay() {
        if (Build.VERSION.SDK_INT >= 30) {
            try { Display d = getDisplay(); if (d != null) return d; } catch (Throwable ignored) {}
        }
        WindowManager wm = getWindowManager();
        return wm != null ? wm.getDefaultDisplay() : null;
    }

    private void requestHighRefreshRate(boolean force) {
        ViewportLayoutLogic.DisplayRefreshChoice choice = WaylandServer.queryDisplayRefresh(resolveActivityDisplay());
        targetRefreshHz = choice.refreshHz;
        Window win = getWindow();
        if (win != null) {
            WindowManager.LayoutParams lp = win.getAttributes();
            int modeId = WaylandTaskController.displayRefreshModeId(choice);
            boolean changed = lp.preferredDisplayModeId != modeId;
            if (changed) lp.preferredDisplayModeId = modeId;
            if (choice.refreshHz > 0f && Math.abs(lp.preferredRefreshRate - choice.refreshHz) > 0.5f) {
                lp.preferredRefreshRate = choice.refreshHz;
                changed = true;
            }
            if (WaylandTaskController.disableWindowFrameRatePowerSavings(lp)) changed = true;
            if (changed) win.setAttributes(lp);
        }
        if (sv != null) appliedViewFrameRate = WaylandTaskController.applyViewRequestedFrameRate(sv, targetRefreshHz, appliedViewFrameRate, force);
        if (desktopSurface != null && desktopSurface.isValid()) applyChildSurfaceFrameRate(desktopSurface, targetRefreshHz, force);
    }

    private void applyChildSurfaceFrameRate(Surface s, float hz, boolean force) {
        if (s == null || !s.isValid() || hz <= 0f || !WaylandTaskController.shouldUpdateFrameRate(appliedSurfaceHz, hz, force)) return;
        if (Build.VERSION.SDK_INT >= 31) {
            s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
            appliedSurfaceHz = hz;
        } else if (Build.VERSION.SDK_INT >= 30) {
            s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            appliedSurfaceHz = hz;
        }
    }

    @SuppressWarnings("deprecation")
    private void applyWindowChrome(Configuration cfg, boolean canTouchController) {
        Window win = getWindow();
        if (win == null) return;
        boolean hideStatus = WaylandTaskController.shouldHideStatusBar(
            PrefsStore.getStatusBarMode(this), cfg != null && cfg.orientation == Configuration.ORIENTATION_LANDSCAPE, isInMultiWindowMode());
        WindowManager.LayoutParams lp = win.getAttributes();
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                win.setAttributes(lp);
            }
            WindowInsetsController c = canTouchController ? win.getInsetsController() : null;
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if (hideStatus) c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                else c.show(WindowInsets.Type.statusBars());
            }
        } else {
            int want = PrefsStore.getCutoutMaxDp(this) != 0
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            if (lp.layoutInDisplayCutoutMode != want) { lp.layoutInDisplayCutoutMode = want; win.setAttributes(lp); }
            if (canTouchController) {
                win.getDecorView().setSystemUiVisibility(hideStatus
                    ? (View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
                    : View.SYSTEM_UI_FLAG_VISIBLE);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void installWindowInsets(FrameLayout container) {
        container.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                Insets imeIns = insets.getInsets(WindowInsets.Type.ime());
                Insets gest = insets.getInsets(WindowInsets.Type.systemGestures());
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                int maxCutDp = PrefsStore.getCutoutMaxDp(this);
                float d = getResources().getDisplayMetrics().density;
                safeLeftPx = Math.max(sys.left, WaylandTaskController.effectiveCutoutInset(cut.left, maxCutDp, d));
                safeTopPx = Math.max(sys.top, WaylandTaskController.effectiveCutoutInset(cut.top, maxCutDp, d));
                safeRightPx = Math.max(sys.right, WaylandTaskController.effectiveCutoutInset(cut.right, maxCutDp, d));
                safeBottomPx = Math.max(sys.bottom, WaylandTaskController.effectiveCutoutInset(cut.bottom, maxCutDp, d));
                gestureLeftPx = gest.left;
                gestureRightPx = gest.right;
                imeVisible = insets.isVisible(WindowInsets.Type.ime());
                imeBottomPx = imeVisible ? imeIns.bottom : 0;
                ime.onImeInsetsChanged(imeVisible);
                ime.updateKbdButtonImeMargin(imeBottomPx);
                input.onViewportInsetsChanged(imeBottomPx);
                if (sessionHost != null) sessionHost.onInsetsChanged(safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, imeBottomPx, imeVisible);
                return WindowInsets.CONSUMED;
            }
            DisplayCutout dc = insets.getDisplayCutout();
            safeLeftPx = dc != null ? dc.getSafeInsetLeft() : 0;
            safeTopPx = dc != null ? dc.getSafeInsetTop() : 0;
            safeRightPx = dc != null ? dc.getSafeInsetRight() : 0;
            safeBottomPx = dc != null ? dc.getSafeInsetBottom() : 0;
            /* API 29 has no WindowInsets.Type.ime(): infer IME visibility from the adjustResize
             * bottom inset so the IME state machine can tell shown from dismissed. */
            float density = getResources().getDisplayMetrics().density;
            boolean imeVis = insets.getSystemWindowInsetBottom() > Math.round(120f * density);
            if (imeVisible != imeVis) {
                imeVisible = imeVis;
                ime.onImeInsetsChanged(imeVis);
            }
            if (sessionHost != null) sessionHost.onInsetsChanged(safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, 0, false);
            return v.onApplyWindowInsets(insets);
        });
    }

    /* ======================== 120HZ INPUT ROUTING ======================== */

    private static boolean isStylusEvent(MotionEvent ev) {
        if (ev.isFromSource(InputDevice.SOURCE_STYLUS) || ev.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)) return true;
        int tt = ev.getPointerCount() > 0 ? ev.getToolType(0) : MotionEvent.TOOL_TYPE_UNKNOWN;
        return tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean isMouseEvent(MotionEvent ev) {
        return ev.isFromSource(InputDevice.SOURCE_MOUSE) || ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
            || (ev.getPointerCount() > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE);
    }

    private static int androidButtonToLinux(int btn) {
        switch (btn) {
            case MotionEvent.BUTTON_SECONDARY:
            case MotionEvent.BUTTON_STYLUS_SECONDARY: return 0x111;
            case MotionEvent.BUTTON_TERTIARY:         return 0x112;
            case MotionEvent.BUTTON_BACK:             return 0x113;
            case MotionEvent.BUTTON_FORWARD:          return 0x114;
            default:                                  return 0x110;
        }
    }

    private boolean handleCanvasTouchOrMouse(MotionEvent ev) {
        if (ev == null || sessionHost == null || !sessionHost.isWmConnected()) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && sv != null && !sv.hasFocus()) sv.requestFocus();
        if (isStylusEvent(ev) || isMouseEvent(ev)) return dispatchMouseMotion(ev);
        int n = Math.min(ev.getPointerCount(), DesktopWmLogic.MAX_TOUCH_POINTERS);
        int activeIdx = ev.getActionIndex();
        int activeId = (activeIdx >= 0 && activeIdx < ev.getPointerCount()) ? ev.getPointerId(activeIdx) : 0;
        for (int i = 0; i < n; i++) {
            touchIds[i] = ev.getPointerId(i);
            touchXs[i] = ev.getX(i);
            touchYs[i] = ev.getY(i);
        }
        return sessionHost.dispatchTouch(action, activeId, n, touchIds, touchXs, touchYs, (int) ev.getEventTime());
    }

    private boolean handleCanvasGenericMotion(MotionEvent ev) {
        if (ev == null || sessionHost == null || !sessionHost.isWmConnected()) return false;
        int a = ev.getActionMasked();
        if (isStylusEvent(ev) || isMouseEvent(ev) || a == MotionEvent.ACTION_SCROLL || a == MotionEvent.ACTION_HOVER_MOVE
                || a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_EXIT) {
            return dispatchMouseMotion(ev);
        }
        return false;
    }

    private boolean dispatchMouseMotion(MotionEvent ev) {
        int a = ev.getActionMasked(), bs = ev.getButtonState();
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        if (a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_MOVE) {
            return sessionHost.dispatchPointer(DesktopWmLogic.PTR_MOTION, t, x, y, 0);
        }
        if (a == MotionEvent.ACTION_HOVER_EXIT) {
            return sessionHost.dispatchPointer(DesktopWmLogic.PTR_LEAVE, t, x, y, 0);
        }
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_BUTTON_PRESS
                || a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_BUTTON_RELEASE) {
            boolean down = (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_BUTTON_PRESS);
            int changed = ev.getActionButton();
            if (changed == 0) changed = down ? (bs & ~lastMouseButtons) : (lastMouseButtons & ~bs);
            lastMouseButtons = bs;
            int kind = down ? DesktopWmLogic.PTR_BTN_DOWN : DesktopWmLogic.PTR_BTN_UP;
            return sessionHost.dispatchPointer(kind, t, x, y, androidButtonToLinux(changed));
        }
        if (a == MotionEvent.ACTION_SCROLL) {
            float vAxis = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float hAxis = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
            boolean sent = false;
            if (vAxis != 0f) {
                int arg = Math.round(-vAxis * 15f);
                if (arg == 0) arg = vAxis > 0f ? -1 : 1;
                sent |= sessionHost.dispatchPointer(DesktopWmLogic.PTR_SCROLL_V, t, x, y, arg);
            }
            if (hAxis != 0f) {
                int arg = Math.round(hAxis * 15f);
                if (arg == 0) arg = hAxis > 0f ? 1 : -1;
                sent |= sessionHost.dispatchPointer(DesktopWmLogic.PTR_SCROLL_H, t, x, y, arg);
            }
            return sent;
        }
        return false;
    }

    private boolean handleCapturedPointer(MotionEvent ev) {
        if (ev == null || sessionHost == null) return false;
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_MOVE || a == MotionEvent.ACTION_HOVER_MOVE) {
            float dx = ev.getX(), dy = ev.getY();
            if (dx == 0f && dy == 0f) { dx = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X); dy = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y); }
            if (sessionHost.focusedWinId > 0) {
                WaylandServer.pointerRelative(sessionHost.focusedWinId, dx, dy, ev.getEventTime() * 1000L);
            }
            return true;
        }
        return input.handleCapturedPointer(ev);
    }

    /* ======================== DRAG & DROP ======================== */

    private boolean handleDrag(DragEvent ev) {
        if (ev == null || sessionHost == null) return false;
        int foc = sessionHost.focusedWinId;
        switch (ev.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                dragActive = false; dragWinId = 0; dragDropDispatched = false;
                dragDesc = ev.getClipDescription();
                return DndBridge.onDragStarted(dragDesc);
            case DragEvent.ACTION_DRAG_ENTERED:
                if (ev.getClipDescription() != null) dragDesc = ev.getClipDescription();
                dragActive = true; dragWinId = 0; dragDropDispatched = false;
                return true;
            case DragEvent.ACTION_DRAG_LOCATION:
                if (!dragActive) return true;
                if (foc != dragWinId) {
                    if (dragWinId > 0) DndBridge.onDragExited(dragWinId);
                    dragWinId = foc;
                    if (dragWinId > 0) DndBridge.onDragEntered(dragWinId, ev.getX(), ev.getY(), dragDesc);
                } else if (dragWinId > 0) {
                    DndBridge.onDragLocation(dragWinId, (int) SystemClock.uptimeMillis(), ev.getX(), ev.getY());
                }
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
                if (dragWinId > 0) DndBridge.onDragExited(dragWinId);
                dragActive = false; dragWinId = 0;
                return true;
            case DragEvent.ACTION_DROP: {
                int target = foc > 0 ? foc : dragWinId;
                if (dragWinId > 0 && dragWinId != target) DndBridge.onDragExited(dragWinId);
                dragActive = false; dragWinId = 0; dragDesc = null;
                dragDropDispatched = target > 0 && dispatchDesktopDrop(target, ev.getX(), ev.getY(), ev);
                return dragDropDispatched;
            }
            case DragEvent.ACTION_DRAG_ENDED:
                if (dragWinId > 0 && !dragDropDispatched) DndBridge.onDragExited(dragWinId);
                dragActive = false; dragWinId = 0; dragDropDispatched = false; dragDesc = null;
                return true;
            default: return false;
        }
    }

    private boolean dispatchDesktopDrop(int winId, float lx, float ly, DragEvent event) {
        ClipData clip = event.getClipData();
        if (clip == null || clip.getItemCount() == 0) { DndBridge.onDragExited(winId); return false; }
        DragAndDropPermissions perms = null;
        try { perms = requestDragAndDropPermissions(event); } catch (Throwable ignored) {}
        final List<Uri> uris = new ArrayList<>();
        final StringBuilder plainSb = new StringBuilder(), htmlSb = new StringBuilder();
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item it = clip.getItemAt(i);
            if (it == null) continue;
            if (it.getUri() != null) { uris.add(it.getUri()); continue; }
            CharSequence cs = it.getText();
            String text = cs != null ? cs.toString() : null;
            if (text == null || text.isEmpty()) {
                try { CharSequence co = it.coerceToText(this); if (co != null) text = co.toString(); } catch (Throwable ignored) {}
            }
            if (text != null && !text.isEmpty()) { if (plainSb.length() > 0) plainSb.append('\n'); plainSb.append(text); }
            if (it.getHtmlText() != null && !it.getHtmlText().isEmpty()) {
                if (htmlSb.length() > 0) htmlSb.append('\n'); htmlSb.append(it.getHtmlText());
            }
        }
        if (uris.isEmpty() && plainSb.length() == 0 && htmlSb.length() == 0) {
            if (perms != null) { try { perms.release(); } catch (Throwable ignored) {} }
            DndBridge.onDragExited(winId);
            return false;
        }
        final Context app = getApplicationContext();
        final String instId = sessionHost != null ? sessionHost.instanceId : WaylandServer.resolveInstanceIdForWindow(winId);
        final boolean isX11 = WaylandServer.isX11Window(winId);
        final String title = WaylandServer.windowTitle(winId), appId = WaylandServer.windowAppId(winId);
        final int cw = Math.max(surfaceW, WaylandServer.windowClientWidth(winId));
        final int ch = Math.max(surfaceH, WaylandServer.windowClientHeight(winId));
        final DragAndDropPermissions dropPerms = perms;
        DESKTOP_EXEC.execute(() -> {
            File stageDir = null;
            boolean ok = false;
            try {
                if (!uris.isEmpty()) {
                    String inst = (instId != null && !instId.isEmpty()) ? instId : LinuxService.soleRunningInstanceId();
                    File rtDir = LinuxService.sessionRtDir(inst);
                    File dndRoot = rtDir != null ? new File(rtDir, "dnd") : null;
                    String[] binds = LinuxService.sessionBinds(inst);
                    ContentResolver cr = app.getContentResolver();
                    List<File> files = new ArrayList<>(uris.size());
                    List<String> gPaths = new ArrayList<>(uris.size()), mimes = new ArrayList<>(uris.size());
                    String batchId = null;
                    int idx = 0;
                    for (Uri uri : uris) {
                        idx++;
                        String mime = null;
                        try { mime = cr.getType(uri); } catch (Throwable ignored) {}
                        SafPathResolver.DirectMatch dm = SafPathResolver.resolveDirectFile(uri, binds);
                        if (dm != null) {
                            files.add(dm.hostFile); gPaths.add(dm.guestPath); mimes.add(mime != null ? mime : "");
                        } else if (dndRoot != null) {
                            if (stageDir == null) {
                                batchId = System.currentTimeMillis() + "-d" + DND_BATCH_SEQ.getAndIncrement();
                                stageDir = new File(dndRoot, batchId);
                                DndBridge.registerActiveBatchDir(stageDir);
                                if (!stageDir.mkdirs() && !stageDir.isDirectory()) break;
                            }
                            File dest = SafPathResolver.uniqueChild(stageDir,
                                DndBridge.sanitizeCastFileName(SafPathResolver.queryDisplayName(cr, uri), mime, "drop-" + idx));
                            if (copyUriBounded(cr, uri, dest)) {
                                files.add(dest); gPaths.add(DndBridge.GUEST_DND_DIR + "/" + batchId + "/" + dest.getName());
                                mimes.add(mime != null ? mime : "");
                            }
                        }
                    }
                    ok = DndBridge.deliverCastDrop(inst, winId, isX11, title, appId, lx, ly, lx, ly, cw, ch, dndRoot, stageDir, files, gPaths, mimes);
                    if (!ok && stageDir != null) PosixFs.deleteRecursive(stageDir);
                } else {
                    List<DndLogic.PayloadEntry> entries = new ArrayList<>(5);
                    if (plainSb.length() > 0) {
                        String p = plainSb.toString();
                        entries.add(DndLogic.PayloadEntry.ofUtf8("text/plain;charset=utf-8", p));
                        entries.add(DndLogic.PayloadEntry.ofUtf8("UTF8_STRING", p));
                        entries.add(DndLogic.PayloadEntry.ofUtf8("text/plain", p));
                        entries.add(DndLogic.PayloadEntry.ofUtf8("STRING", p));
                    }
                    if (htmlSb.length() > 0) entries.add(DndLogic.PayloadEntry.ofUtf8("text/html", htmlSb.toString()));
                    ok = !entries.isEmpty() && WaylandServer.dndDrop(winId, lx, ly, entries);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Desktop DnD failed: " + t.getMessage());
            } finally {
                if (!ok) WaylandServer.dndLeave(winId);
                if (stageDir != null) DndBridge.unregisterActiveBatchDir(stageDir);
                if (dropPerms != null) { try { dropPerms.release(); } catch (Throwable ignored) {} }
            }
        });
        return true;
    }

    private static boolean copyUriBounded(ContentResolver cr, Uri uri, File dest) {
        boolean ok = false;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) return false;
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
                byte[] buf = new byte[65536];
                long total = 0L;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if ((total += n) > MAX_DND_FILE_BYTES) return false;
                    out.write(buf, 0, n);
                }
                ok = true;
            }
        } catch (Throwable ignored) { return false; } finally { if (!ok) dest.delete(); }
        return true;
    }

    /* ======================== KEYS, BACK & SESSION CALLBACKS ======================== */

    @Override public boolean dispatchKeyEvent(KeyEvent ev) {
        if (GamepadServer.dispatchKeyEvent(ev)) return true;
        if (isStartMenuOpen()) return startMenu.dispatchKeyEvent(ev) || super.dispatchKeyEvent(ev);
        return input.dispatchKeyEvent(ev) || super.dispatchKeyEvent(ev);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        return GamepadServer.dispatchGenericMotionEvent(ev) || super.dispatchGenericMotionEvent(ev);
    }

    @SuppressWarnings("deprecation") @Override public void onBackPressed() { handleBackAction(); }

    private void handleBackAction() {
        if (ime.dismissActionMenuIfOpen()) return;
        if (isStartMenuOpen()) { startMenu.dismiss(); return; }
        if (sessionHost != null && sessionHost.sendBack()) return;
        int wid = sessionHost != null ? sessionHost.focusedWinId : 0;
        if (wid > 0 && sessionHost != null && sessionHost.hasOpenPopups() && WaylandServer.dismissPopups(wid)) return;
        moveTaskToBack(true);
    }

    private void syncGamepadFocus(boolean hasFocus) {
        int wid = sessionHost != null ? sessionHost.focusedWinId : 0;
        if (hasFocus && wid > 0 && isHostAlive() && !exiting) {
            String instId = sessionHost != null ? sessionHost.instanceId : WaylandServer.resolveInstanceIdForWindow(wid);
            if (instId != null && !instId.isEmpty()) { GamepadServer.setFocusedInstance(instId, wid); return; }
        }
        if (wid > 0) GamepadServer.clearFocusedWindow(wid);
    }

    boolean isHostAlive() { return !isFinishing() && !isDestroyed(); }
    boolean isResumedForHost() { return resumed && isHostAlive() && !exiting; }
    void toggleStartMenu() { if (isHostAlive() && startMenu != null) startMenu.toggle(); }

    void onFocusedWinChanged(int prevWinId, int newWinId) {
        if (!isHostAlive()) return;
        if (prevWinId > 0 && prevWinId != newWinId) GamepadServer.clearFocusedWindow(prevWinId);
        syncGamepadFocus(resumed && hasWindowFocus() && !isStartMenuOpen());
        input.onPointerLockChanged(newWinId > 0 && WaylandWindowRegistry.isWindowPointerLocked(newWinId));
        input.syncPointerCapture();
        input.updateKeyBridgeHost();
        hud.onActiveWindowChanged();
    }

    void onRequestShowIme(int winId) {
        if (isHostAlive() && winId > 0 && !imeVisible) {
            ime.dispatchImeAction(ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI, null);
        }
    }

    void onRequestHideIme() {
        if (!isHostAlive()) return;
        if (imeVisible && getImeWinId() > 0) {
            ime.dispatchImeAction(ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI, null);
        }
        if (sv != null && sv.getWindowToken() != null) {
            try {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(sv.getWindowToken(), 0);
            } catch (Throwable ignored) {}
        }
    }

    void onHapticFeedback(boolean longPress) {
        View v = sv != null ? sv : root;
        if (v == null || !isHostAlive()) return;
        v.performHapticFeedback(longPress ? HapticFeedbackConstants.LONG_PRESS : HapticFeedbackConstants.VIRTUAL_KEY);
    }

    void onDisplaySettingsChanged() {
        if (!isHostAlive()) return;
        applyWindowChrome(getResources().getConfiguration(), true);
        if (root != null) root.requestApplyInsets();
        ime.syncHardwareKeyboardPolicy();
        hud.syncSettings();
        ime.refreshDebugSnapshot();
        input.syncInputSettings();
    }

    /* ======================== HOST INTERFACES ======================== */

    @Override public Activity getActivity() { return this; }
    @Override public String getActiveWindowInstanceId() {
        return sessionHost != null ? sessionHost.instanceId : "";
    }
    @Override public boolean isHardwareKeyboardActive() { return ime.isHardwareKeyboardActive(); }
    @Override public void onStartMenuVisibilityChanged(boolean open) {
        input.updateKeyBridgeHost();
        syncGamepadFocus(!open && resumed && hasWindowFocus());
        if (!open && sv != null) sv.requestFocus();
    }

    @Override public Activity getHostActivity() { return this; }
    @Override public int getImeWinId() { return sessionHost != null ? sessionHost.getEffectiveImeWinId() : 0; }
    @Override public View getImeTargetView() { return sv; }
    @Override public View getImeRootView() { return root; }
    @Override public void sendSyntheticKey(int evdev, boolean shift) { input.sendSyntheticKey(evdev, shift); }
    @Override public void sendPlainKey(int evdev, boolean shift) { input.sendPlainKey(evdev, shift); }
    @Override public void sendIsolatedChordNoConsume(int evdev, int chordMods) { input.sendIsolatedChord(evdev, chordMods, false); }
    @Override public void consumeVirtualModifiersAfterKey() { input.consumeVirtualModifiersAfterKey(); }
    @Override public boolean hasModalPopup() {
        return sessionHost != null && sessionHost.hasOpenPopups() && WaylandServer.hasGrabbedPopups(0);
    }
    @Override public int getImeGestureInsetLeft() { return gestureLeftPx; }
    @Override public int getImeGestureInsetRight() { return gestureRightPx; }
    @Override public int getImeOverlayBottomInset() { return imeBottomPx; }
    @Override public int getActiveVirtualModMask() { return input.getActiveVirtualModMask(); }
    @Override public String getImeLayoutMode() { return WaylandServer.windowImeLayoutMode(this, getImeWinId()); }
    @Override public String getImeAutoShow() { return WaylandServer.windowImeAutoShow(this, getImeWinId()); }
    @Override public String getHwKbdMode() {
        Display d = resolveActivityDisplay();
        String dispOv = (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY)
            ? PrefsStore.getExtHwKbdModeOverride(this) : "";
        return WaylandServer.windowHwKbdMode(this, getImeWinId(), dispOv);
    }
    @Override public boolean isHwKbdAutoShowImeEnabled() {
        Display d = resolveActivityDisplay();
        return (d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY)
            && WaylandServer.windowHwKbdAutoShow(this, getImeWinId());
    }
    @Override public String getFloatingImeButtonMode() {
        Display d = resolveActivityDisplay();
        return (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY)
            ? ImePolicyLogic.FLOATING_BTN_NEVER
            : WaylandServer.windowFloatingBtnMode(this, getImeWinId());
    }
    @Override public String getFloatingImeButtonTapAction() { return PrefsStore.getImeFloatingBtnTapAction(this); }
    @Override public String getFloatingImeButtonLongPressAction() { return PrefsStore.getImeFloatingBtnLongPressAction(this); }
    @Override public String getImeDismissPolicy() { return WaylandServer.windowImeDismissPolicy(this, getImeWinId()); }
    @Override public boolean isImeDebugActive() { return BuildFlags.DEBUG && PrefsStore.isAnyImeDebugEnabled(this); }
    @Override public boolean isImeDebugLogEnabled() { return BuildFlags.DEBUG && PrefsStore.isDebugImeLogcatEnabled(this); }
    @Override public void onImeDebugSnapshotChanged(ImePolicyLogic.ImeDebugSnapshot snapshot) {
        if (BuildFlags.DEBUG) hud.updateImeDebugSnapshot(snapshot);
    }
    @Override public boolean getImeCursorTransform(float[] outOffsetScale) {
        int wid = getImeWinId();
        return wid > 0 && WaylandServer.wmIpcGetWindowTransform(wid, outOffsetScale);
    }

    @Override public Context getHostContext() { return this; }
    @Override public int getActiveWinId() { return sessionHost != null ? sessionHost.focusedWinId : 0; }
    @Override public boolean isInputHostAlive() { return isHostAlive() && !exiting; }
    @Override public View getSurfaceView() { return sv; }
    @Override public FrameLayout getRootContainer() { return root; }
    @Override public WaylandImeController getImeController() { return ime; }
    @Override public boolean isStartMenuOpen() { return startMenu != null && startMenu.isShowing(); }
    @Override public View getKeyBridgeAnchorView() { return getWindow() != null ? getWindow().getDecorView() : root; }
    @Override public boolean isKeyBridgeActive() { return resumed && hasWindowFocus() && isHostAlive() && !exiting; }
    @Override public boolean hasDesktopKeyInterceptor() { return sessionHost != null && sessionHost.isWmConnected(); }
    @Override public boolean onDesktopKeyEvent(
            int action, int effEvdev, int effMods, int lockedMods,
            int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
        return sessionHost != null
            && sessionHost.dispatchKey(action, effEvdev, effMods, lockedMods, (int) eventTimeMs);
    }
    @Override public void setRailGestureExclusionRect(Rect rect) {
        if (root == null) return;
        if (rect == null || rect.isEmpty()) { root.setSystemGestureExclusionRects(Collections.emptyList()); return; }
        Rect r = new Rect(rect);
        int maxH = dp(140);
        if (r.height() > maxH) r.bottom = r.top + maxH;
        root.setSystemGestureExclusionRects(Collections.singletonList(r));
    }
    @Override public int dp(int v) { return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density)); }
}
