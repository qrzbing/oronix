package today.honkai.oronix.desktop;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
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
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.desktop.spi.DesktopHost;
import today.honkai.oronix.desktop.spi.DesktopHostInfo;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.input.WaylandImeController;
import today.honkai.oronix.input.WaylandImeHost;
import today.honkai.oronix.input.WaylandInputController;
import today.honkai.oronix.portal.SafPathResolver;
import today.honkai.oronix.x11.DndBridge;
import today.honkai.oronix.x11.DndLogic;

/**
 * Ultra-thin fullscreen single-Activity host for Oronix Desktop SPI v1 plugins:
 * dual-sibling {@link SurfaceControl} layering (canvas + native HW cursor), strict 3-layer
 * anti-ANR teardown, and full reuse of Oronix IME, KeyBridge ({@code HOST_ROLE_WAYLAND}),
 * 7-level keyboard routing, clipboard, DnD, gamepad, modifier rail, and Start Menu.
 */
public final class DesktopHostActivity extends Activity implements
        SurfaceHolder.Callback,
        DisplayManager.DisplayListener,
        WaylandImeHost,
        WaylandInputController.Host,
        WaylandTaskController.DesktopStartMenuHost {

    private static final String TAG = "OronixDesktop";
    private static final long MAX_DND_FILE_BYTES = 512L * 1024L * 1024L;
    static final ExecutorService DESKTOP_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixDesktop");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger DND_BATCH_SEQ = new AtomicInteger(1);

    public static Intent buildIntent(Context ctx) {
        return new Intent(ctx, DesktopHostActivity.class);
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
    private DesktopSessionHost sessionHost;
    private WaylandTaskController.DesktopStartMenuHandle startMenu;

    private FrameLayout root;
    private DesktopSurfaceView sv;
    private SurfaceControl desktopSc;
    private Surface desktopSurface;
    private int surfaceW, surfaceH;

    private float targetRefreshHz = 60f, appliedSurfaceHz, appliedViewFrameRate;
    private DisplayManager displayManager;
    private boolean displayListenerRegistered, resumed, exiting, pluginLoading, imeVisible;
    private int safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, gestureLeftPx, gestureRightPx, imeBottomPx;
    private Object backCb;

    private final int[] touchIds = new int[DesktopSpiVersion.MAX_TOUCH_POINTERS];
    private final float[] touchXs = new float[DesktopSpiVersion.MAX_TOUCH_POINTERS];
    private final float[] touchYs = new float[DesktopSpiVersion.MAX_TOUCH_POINTERS];
    private final float[] dndLocalXY = new float[2];
    private float lastMouseX, lastMouseY;
    private int lastMouseButtons, dragWinId;
    private boolean dragActive, dragDropDispatched;
    private ClipDescription dragDesc;
    private final Runnable instanceStateListener = this::onInstanceStateChanged;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (!WaylandServer.isRunning()) {
            Toast.makeText(this, I18n.t(S.setsec_desktop_need_instance), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        sessionHost = new DesktopSessionHost(this);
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

        input.attachModifierRail(root);
        startMenu = WaylandTaskController.createDesktopStartMenu(this);
        if (startMenu != null) {
            root.addView(startMenu.getRootView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> input.clampModifierRail());
        ime.syncHwX11Ime(getResources().getConfiguration());
        setContentView(root);
        applyWindowChrome(getResources().getConfiguration(), true);
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = this::handleBackAction;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
            backCb = cb;
        }
        LinuxService.addStateListener(instanceStateListener);
    }

    private void onInstanceStateChanged() {
        if (startMenu != null) startMenu.onInstanceStateChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (exiting || sessionHost == null) return;
        resumed = true;
        DesktopPluginManager.verifyPinnedInodeOrReload(this);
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
        WaylandServer.setForeground(this, true);
        if (LinuxService.isMicFgsDeferred()) LinuxService.syncMicPolicy(this);
        input.onResume();
        sessionHost.setPaused(false);
        ensurePluginSessionAsync();
        if (hasWindowFocus()) {
            WaylandServer.syncClipboardFromAndroid(this);
            syncGamepadFocus(true);
            input.onWindowFocusGained();
            input.syncPointerCapture();
        }
    }

    @Override
    protected void onPause() {
        /* Layer 1 anti-ANR: immediately stop Choreographer & mark desktop sink paused. */
        resumed = false;
        if (sessionHost != null) sessionHost.setPaused(true);
        input.onPause();
        syncGamepadFocus(false);
        ime.onPause();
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
        if (sessionHost != null && sessionHost.guardedSession != null) {
            boolean dark = (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            sessionHost.guardedSession.onThemeChanged(dark, I18n.currentLocale().toLanguageTag());
        }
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

    /* ======================== DUAL-SIBLING SURFACECONTROL & 3-LAYER ANTI-ANR ======================== */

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
            sessionHost.resizeSink(width, height, buildHostInfo(width, height));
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
            exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "surface_control_failed");
            return;
        }
        appliedSurfaceHz = 0f;
        applyChildSurfaceFrameRate(surf, targetRefreshHz, true);
        appliedViewFrameRate = WaylandTaskController.applyViewRequestedFrameRate(sv, targetRefreshHz, appliedViewFrameRate, true);

        if (!sessionHost.openSink(surf, cursorParentSurface, width, height, targetRefreshHz, buildHostInfo(width, height))) {
            try { new SurfaceControl.Transaction().setVisibility(sc, false).reparent(sc, null).apply(); } catch (Throwable ignored) {}
            try { surf.release(); } catch (Throwable ignored) {}
            try { sc.release(); } catch (Throwable ignored) {}
            exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "open_sink_failed");
            return;
        }
        desktopSc = sc;
        desktopSurface = surf;
        surfaceW = width;
        surfaceH = height;
        ensurePluginSessionAsync();
    }

    private void teardownSurfaceSink(boolean notifyRestore) {
        SurfaceControl sc = desktopSc;
        Surface surf = desktopSurface;
        detachChildSurfaceRefs(sc);
        boolean drained = sessionHost == null || sessionHost.closeSinkBounded(notifyRestore, 150);
        if (sessionHost != null) sessionHost.onSurfaceSinkClosed();
        /* Layer 3 anti-ANR: release ONLY when synchronously drained (else wl-sink-reaper owns refs). */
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

    private void ensurePluginSessionAsync() {
        if (exiting || !isHostAlive() || sessionHost == null
                || sessionHost.hasActiveSession() || sessionHost.waitingHotReload || !sessionHost.isSinkOpen()) {
            return;
        }
        DesktopPluginManager.LoadedPlugin loaded = DesktopPluginManager.getLoadedPlugin();
        if (loaded != null) {
            if (!sessionHost.attachPluginSession(loaded, buildHostInfo(surfaceW, surfaceH))) {
                exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "create_session_failed");
            }
            return;
        }
        if (pluginLoading) return;
        pluginLoading = true;
        final Context app = getApplicationContext();
        DESKTOP_EXEC.execute(() -> {
            DesktopPluginManager.LoadResult res = DesktopPluginManager.loadPlugin(app);
            WaylandServer.MAIN.post(() -> {
                pluginLoading = false;
                if (exiting || !isHostAlive() || sessionHost == null) return;
                if (!res.isOk()) {
                    Toast.makeText(this, formatPluginErrorToast(res.status, res.detail), Toast.LENGTH_LONG).show();
                    exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, res.status.name());
                } else if (sessionHost.isSinkOpen() && surfaceW > 0 && surfaceH > 0
                        && !sessionHost.attachPluginSession(res.plugin, buildHostInfo(surfaceW, surfaceH))) {
                    exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "create_session_failed");
                }
            });
        });
    }

    private static String formatPluginErrorToast(DesktopPluginLogic.DesktopPluginStatus st, String detail) {
        if (st == DesktopPluginLogic.DesktopPluginStatus.NOT_INSTALLED) return I18n.t(S.setsec_desktop_status_not_installed);
        if (st == DesktopPluginLogic.DesktopPluginStatus.SIGNATURE_MISMATCH) return I18n.t(S.setsec_desktop_status_sig_mismatch);
        if (st == DesktopPluginLogic.DesktopPluginStatus.SPI_INCOMPATIBLE) return I18n.t(S.setsec_desktop_status_spi_incompat, DesktopSpiVersion.SPI_VERSION);
        if (st == DesktopPluginLogic.DesktopPluginStatus.CIRCUIT_BREAKER_TRIPPED) return I18n.t(S.setsec_desktop_status_tripped, detail != null ? detail : "");
        return I18n.t(S.setsec_desktop_status_rejected, st != null ? st.name() : "");
    }

    @SuppressWarnings("deprecation")
    void exitDesktop(int reason, String detail) {
        if (exiting) return;
        exiting = true;
        if (startMenu != null && startMenu.isShowing()) startMenu.dismiss();
        int preferredWinId = sessionHost != null ? sessionHost.focusedWinId : 0;
        if (sessionHost != null) {
            sessionHost.unregisterBridgeForExit();
            teardownSurfaceSink(false);
            sessionHost.destroy();
            sessionHost = null;
        }
        if (reason == DesktopHost.EXIT_FALLBACK_ROOTLESS && detail != null && !detail.isEmpty() && !"plugin_unloaded".equals(detail)) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "Desktop", "Falling back to Rootless 1:1: " + detail);
        }
        if (WaylandServer.isRunning() && WaylandServer.windowCount() > 0) {
            WaylandTaskController.restoreWindowsToRootlessFromDesktop(this, preferredWinId);
        }
        finish();
        if (Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        else overridePendingTransition(0, 0);
    }

    /* ======================== DISPLAY, CHROME & INSETS ======================== */

    private DesktopHostInfo buildHostInfo(int w, int h) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Display d = resolveActivityDisplay();
        int dispId = d != null ? d.getDisplayId() : Display.DEFAULT_DISPLAY;
        Configuration cfg = getResources().getConfiguration();
        int dispType = dispId != Display.DEFAULT_DISPLAY ? DesktopSpiVersion.DISPLAY_TYPE_EXTERNAL_DISPLAY
            : (cfg.smallestScreenWidthDp >= 600 ? DesktopSpiVersion.DISPLAY_TYPE_TABLET : DesktopSpiVersion.DISPLAY_TYPE_PHONE);
        boolean dark = (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        long hostVc = 0L;
        String hostVn = "";
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null) { hostVc = pi.getLongVersionCode(); hostVn = pi.versionName != null ? pi.versionName : ""; }
        } catch (Throwable ignored) {}
        return new DesktopHostInfo(
            DesktopSpiVersion.SPI_VERSION, hostVc, hostVn, DesktopSessionHost.buildHostCapabilities(),
            dispType, dispId, w, h, dm.density, dm.xdpi, dm.ydpi, targetRefreshHz,
            safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, dark, I18n.currentLocale().toLanguageTag());
    }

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
                input.onViewportInsetsChanged(imeBottomPx);
                if (sessionHost != null) sessionHost.onInsetsChanged(safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, imeBottomPx, imeVisible);
                return WindowInsets.CONSUMED;
            }
            DisplayCutout dc = insets.getDisplayCutout();
            safeLeftPx = dc != null ? dc.getSafeInsetLeft() : 0;
            safeTopPx = dc != null ? dc.getSafeInsetTop() : 0;
            safeRightPx = dc != null ? dc.getSafeInsetRight() : 0;
            safeBottomPx = dc != null ? dc.getSafeInsetBottom() : 0;
            if (sessionHost != null) sessionHost.onInsetsChanged(safeLeftPx, safeTopPx, safeRightPx, safeBottomPx, 0, false);
            return v.onApplyWindowInsets(insets);
        });
    }

    /* ======================== 120HZ ZERO-GC INPUT ROUTING ======================== */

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
        GuardedDesktopSession s = sessionHost != null ? sessionHost.guardedSession : null;
        if (ev == null || s == null) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && sv != null && !sv.hasFocus()) sv.requestFocus();
        if (isStylusEvent(ev)) return dispatchStylusMotion(s, ev, false);
        if (isMouseEvent(ev)) return dispatchMouseMotion(s, ev);
        int n = Math.min(ev.getPointerCount(), DesktopSpiVersion.MAX_TOUCH_POINTERS);
        for (int i = 0; i < n; i++) {
            touchIds[i] = ev.getPointerId(i);
            touchXs[i] = ev.getX(i);
            touchYs[i] = ev.getY(i);
        }
        s.onTouchEvent(action, ev.getActionIndex(), n, touchIds, touchXs, touchYs, ev.getEventTime());
        return true;
    }

    private boolean handleCanvasGenericMotion(MotionEvent ev) {
        GuardedDesktopSession s = sessionHost != null ? sessionHost.guardedSession : null;
        if (ev == null || s == null) return false;
        if (isStylusEvent(ev)) return dispatchStylusMotion(s, ev, true);
        int a = ev.getActionMasked();
        if (isMouseEvent(ev) || a == MotionEvent.ACTION_SCROLL || a == MotionEvent.ACTION_HOVER_MOVE
                || a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_EXIT) {
            return dispatchMouseMotion(s, ev);
        }
        return false;
    }

    private boolean dispatchMouseMotion(GuardedDesktopSession s, MotionEvent ev) {
        int a = ev.getActionMasked(), bs = ev.getButtonState(), meta = ev.getMetaState();
        long t = ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        if (a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_MOVE) {
            float dx = x - lastMouseX, dy = y - lastMouseY;
            lastMouseX = x; lastMouseY = y;
            s.onPointerEvent(DesktopSession.PTR_MOTION, t, x, y, dx, dy, 0, bs, meta);
            return true;
        }
        if (a == MotionEvent.ACTION_HOVER_EXIT) {
            s.onPointerEvent(DesktopSession.PTR_LEAVE, t, x, y, 0f, 0f, 0, bs, meta);
            return true;
        }
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_BUTTON_PRESS
                || a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_BUTTON_RELEASE) {
            boolean down = (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_BUTTON_PRESS);
            lastMouseX = x; lastMouseY = y;
            int changed = ev.getActionButton();
            if (changed == 0) changed = down ? (bs & ~lastMouseButtons) : (lastMouseButtons & ~bs);
            lastMouseButtons = bs;
            s.onPointerEvent(down ? DesktopSession.PTR_BUTTON_DOWN : DesktopSession.PTR_BUTTON_UP,
                t, x, y, 0f, 0f, androidButtonToLinux(changed), bs, meta);
            return true;
        }
        if (a == MotionEvent.ACTION_SCROLL) {
            s.onPointerEvent(DesktopSession.PTR_SCROLL, t, x, y,
                ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f, -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f,
                0, bs, meta);
            return true;
        }
        return false;
    }

    private boolean dispatchStylusMotion(GuardedDesktopSession s, MotionEvent ev, boolean isGeneric) {
        int kind;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE: kind = DesktopSession.STYLUS_HOVER; break;
            case MotionEvent.ACTION_DOWN:       kind = DesktopSession.STYLUS_DOWN; break;
            case MotionEvent.ACTION_MOVE:       kind = DesktopSession.STYLUS_MOVE; break;
            case MotionEvent.ACTION_UP:         kind = DesktopSession.STYLUS_UP; break;
            case MotionEvent.ACTION_HOVER_EXIT: kind = DesktopSession.STYLUS_PROX_OUT; break;
            case MotionEvent.ACTION_CANCEL:     kind = DesktopSession.STYLUS_CANCEL; break;
            default: if (isGeneric) return false; kind = DesktopSession.STYLUS_MOVE; break;
        }
        int toolKind = (ev.getPointerCount() > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) ? 1 : 0;
        float pressure = Math.max(0f, Math.min(1f, Float.isFinite(ev.getPressure()) ? ev.getPressure() : 0f));
        float dist = Math.max(0f, Float.isFinite(ev.getAxisValue(MotionEvent.AXIS_DISTANCE)) ? ev.getAxisValue(MotionEvent.AXIS_DISTANCE) : 0f);
        float tiltRad = ev.getAxisValue(MotionEvent.AXIS_TILT), orient = ev.getAxisValue(MotionEvent.AXIS_ORIENTATION);
        float tiltDeg = (Float.isFinite(tiltRad) && tiltRad > 0f) ? (float) Math.toDegrees(tiltRad) : 0f;
        int bs = ev.getButtonState();
        int buttons = ((bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ? 1 : 0) | ((bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0 ? 2 : 0);
        s.onStylusEvent(kind, toolKind, ev.getEventTime(), ev.getX(), ev.getY(), pressure, dist,
            tiltDeg > 0f ? (float) (tiltDeg * Math.sin(orient)) : 0f,
            tiltDeg > 0f ? (float) (-tiltDeg * Math.cos(orient)) : 0f, buttons);
        return true;
    }

    private boolean handleCapturedPointer(MotionEvent ev) {
        if (ev == null || sessionHost == null) return false;
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_MOVE || a == MotionEvent.ACTION_HOVER_MOVE) {
            float dx = ev.getX(), dy = ev.getY();
            if (dx == 0f && dy == 0f) { dx = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X); dy = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y); }
            GuardedDesktopSession s = sessionHost.guardedSession;
            boolean handled = s != null && s.onPointerEvent(
                DesktopSession.PTR_RELATIVE_MOVE, ev.getEventTime(), 0f, 0f, dx, dy, 0, ev.getButtonState(), ev.getMetaState());
            if (!handled && sessionHost.focusedWinId > 0) {
                WaylandServer.pointerRelative(sessionHost.focusedWinId, dx, dy, ev.getEventTime() * 1000L);
            }
            return true;
        }
        return input.handleCapturedPointer(ev);
    }

    /* ======================== DRAG & DROP ======================== */

    private boolean handleDrag(DragEvent ev) {
        GuardedDesktopSession s = sessionHost != null ? sessionHost.guardedSession : null;
        if (ev == null || s == null) return false;
        switch (ev.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                dragActive = false; dragWinId = 0; dragDropDispatched = false;
                dragDesc = ev.getClipDescription();
                return DndBridge.onDragStarted(dragDesc);
            case DragEvent.ACTION_DRAG_ENTERED:
                if (ev.getClipDescription() != null) dragDesc = ev.getClipDescription();
                dragActive = true; dragWinId = 0; dragDropDispatched = false;
                s.onDragHitTest(DesktopSession.DND_ENTER, ev.getX(), ev.getY(), dndLocalXY);
                return true;
            case DragEvent.ACTION_DRAG_LOCATION:
                if (!dragActive) return true;
                int hit = s.onDragHitTest(DesktopSession.DND_LOCATION, ev.getX(), ev.getY(), dndLocalXY);
                if (hit != dragWinId) {
                    if (dragWinId > 0) DndBridge.onDragExited(dragWinId);
                    dragWinId = hit;
                    if (dragWinId > 0) DndBridge.onDragEntered(dragWinId, dndLocalXY[0], dndLocalXY[1], dragDesc);
                } else if (dragWinId > 0) {
                    DndBridge.onDragLocation(dragWinId, (int) SystemClock.uptimeMillis(), dndLocalXY[0], dndLocalXY[1]);
                }
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
                s.onDragHitTest(DesktopSession.DND_EXIT, ev.getX(), ev.getY(), dndLocalXY);
                if (dragWinId > 0) DndBridge.onDragExited(dragWinId);
                dragActive = false; dragWinId = 0;
                return true;
            case DragEvent.ACTION_DROP: {
                int target = s.onDragHitTest(DesktopSession.DND_DROP, ev.getX(), ev.getY(), dndLocalXY);
                if (target <= 0) target = dragWinId;
                if (dragWinId > 0 && dragWinId != target) DndBridge.onDragExited(dragWinId);
                dragActive = false; dragWinId = 0; dragDesc = null;
                dragDropDispatched = target > 0 && dispatchDesktopDrop(target, dndLocalXY[0], dndLocalXY[1], ev);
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
        final String instId = WaylandServer.resolveInstanceIdForWindow(winId);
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
        if (isStartMenuOpen()) { startMenu.dismiss(); return; }
        if (sessionHost != null && sessionHost.guardedSession != null && sessionHost.guardedSession.onBackRequested()) return;
        int wid = sessionHost != null ? sessionHost.focusedWinId : 0;
        if (wid > 0 && sessionHost != null && sessionHost.hasOpenPopups() && WaylandServer.dismissPopups(wid)) return;
        moveTaskToBack(true);
    }

    private void syncGamepadFocus(boolean hasFocus) {
        int wid = sessionHost != null ? sessionHost.focusedWinId : 0;
        if (hasFocus && wid > 0 && isHostAlive() && !exiting) {
            String instId = WaylandServer.resolveInstanceIdForWindow(wid);
            if (instId != null && !instId.isEmpty()) { GamepadServer.setFocusedInstance(instId, wid); return; }
        }
        if (wid > 0) GamepadServer.clearFocusedWindow(wid);
    }

    boolean isHostAlive() { return !isFinishing() && !isDestroyed(); }
    void toggleStartMenu() { if (isHostAlive() && startMenu != null) startMenu.toggle(); }

    void onFocusedWinChanged(int prevWinId, int newWinId) {
        if (!isHostAlive()) return;
        if (prevWinId > 0 && prevWinId != newWinId) GamepadServer.clearFocusedWindow(prevWinId);
        syncGamepadFocus(resumed && hasWindowFocus() && !isStartMenuOpen());
        input.onPointerLockChanged(newWinId > 0 && WaylandWindowRegistry.isWindowPointerLocked(newWinId));
        input.syncPointerCapture();
        input.updateKeyBridgeHost();
    }

    void onRequestShowIme(int winId) { if (isHostAlive() && winId > 0 && !imeVisible) ime.toggleManualIme(); }

    void onRequestHideIme() {
        if (!isHostAlive()) return;
        if (imeVisible && getImeWinId() > 0) ime.toggleManualIme();
        if (sv != null && sv.getWindowToken() != null) {
            try {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(sv.getWindowToken(), 0);
            } catch (Throwable ignored) {}
        }
    }

    void onPreferredRefreshRate(float hz) {
        if (!isHostAlive() || !Float.isFinite(hz) || hz <= 0f) return;
        targetRefreshHz = hz;
        if (desktopSurface != null && desktopSurface.isValid()) applyChildSurfaceFrameRate(desktopSurface, hz, false);
        if (sv != null) appliedViewFrameRate = WaylandTaskController.applyViewRequestedFrameRate(sv, hz, appliedViewFrameRate, false);
    }

    void onHapticFeedback(int type) {
        View v = sv != null ? sv : root;
        if (v == null || !isHostAlive()) return;
        int flag = type == DesktopHost.HAPTIC_LONG_PRESS ? HapticFeedbackConstants.LONG_PRESS
            : (type == DesktopHost.HAPTIC_SNAP ? HapticFeedbackConstants.CLOCK_TICK : HapticFeedbackConstants.VIRTUAL_KEY);
        v.performHapticFeedback(flag);
    }

    void onDisplaySettingsChanged() {
        if (!isHostAlive()) return;
        applyWindowChrome(getResources().getConfiguration(), true);
        if (root != null) root.requestApplyInsets();
        input.syncInputSettings();
    }

    /* ======================== HOST INTERFACES ======================== */

    @Override public Activity getActivity() { return this; }
    @Override public String getActiveWindowInstanceId() {
        int wid = sessionHost != null ? sessionHost.focusedWinId : 0;
        return wid > 0 ? WaylandServer.resolveInstanceIdForWindow(wid) : "";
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
    @Override public boolean hasOpenPopups() { return sessionHost != null && sessionHost.hasOpenPopups(); }
    @Override public int getImeGestureInsetLeft() { return gestureLeftPx; }
    @Override public int getImeGestureInsetRight() { return gestureRightPx; }
    @Override public int getImeOverlayBottomInset() { return imeBottomPx; }
    @Override public int getActiveVirtualModMask() { return input.getActiveVirtualModMask(); }
    @Override public String getHwKbdMode() {
        Display d = resolveActivityDisplay();
        return (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY)
            ? PrefsStore.getExtHwKbdMode(this) : ExternalDisplayLogic.HW_KBD_ANDROID_IME;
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
    @Override public boolean hasDesktopKeyInterceptor() { return sessionHost != null && sessionHost.hasActiveSession(); }
    @Override public boolean onDesktopKeyEvent(
            int action, int effEvdev, int effMods, int lockedMods,
            int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
        return sessionHost != null && sessionHost.guardedSession != null
            && sessionHost.guardedSession.onKeyEvent(
                action, effEvdev, effMods, lockedMods, repeatCount, eventTimeMs, fromBridge, syntheticRelease);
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
