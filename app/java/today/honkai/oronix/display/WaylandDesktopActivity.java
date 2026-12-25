package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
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
import android.util.DisplayMetrics;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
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
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.MainActivity;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.input.KeyboardInterceptService;
import today.honkai.oronix.input.ModifierRailLogic;
import today.honkai.oronix.input.WaylandImeController;
import today.honkai.oronix.input.WaylandImeHost;
import today.honkai.oronix.input.WaylandKeyHost;
import today.honkai.oronix.input.WaylandKeyboardController;
import today.honkai.oronix.input.WaylandModifierRailView;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;
import today.honkai.oronix.x11.WaylandClipboardBridge;

/**
 * Lightweight native single-window Linux desktop mode hosting all open Wayland/X11 windows
 * simultaneously on one SurfaceView via zero-copy ASurfaceControl layers, SSD titlebars,
 * floating/snapped/maximized window management, and an integrated taskbar + Start Menu.
 */
public final class WaylandDesktopActivity extends Activity
    implements SurfaceHolder.Callback, WaylandWindowHost, WaylandImeHost, WaylandKeyHost,
               KeyboardInterceptService.Host {

    private static final long DOUBLE_TAP_MS = 320L;
    private static final long RESIZE_THROTTLE_MS = 24L;
    private static final long DOUBLE_BACK_EXIT_MS = 2000L;
    private static final int TASKBAR_HEIGHT_DP = 46;

    private static volatile WaylandDesktopActivity activeInstance;

    public static Intent intent(Context ctx) {
        Intent i = new Intent(ctx, WaylandDesktopActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return i;
    }

    public static void open(Context ctx) {
        if (ctx == null) return;
        ctx.startActivity(intent(ctx));
    }

    public static boolean isRunning() {
        WaylandDesktopActivity inst = activeInstance;
        return inst != null && inst.isHostAlive();
    }

    static boolean shouldHostNewWindows(Context ctx) {
        if (ExternalDisplayController.isProjecting()) return false;
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive() && inst.resumed) return true;
        return ctx != null && PrefsStore.isDesktopModeEnabled(ctx);
    }

    static boolean shouldHostWindow(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        if (e == null || ExternalDisplayController.isProjecting()) return false;
        WaylandDesktopActivity inst = activeInstance;
        boolean desktopAllowed = (ctx != null && PrefsStore.isDesktopModeEnabled(ctx))
            || (inst != null && inst.isHostAlive() && inst.resumed);
        if (desktopAllowed && inst != null && inst.isHostAlive()
                && (e.externalHost == inst || (inst.wm != null && inst.wm.getWindow(e.winId) != null))) {
            return true;
        }
        return e.activity == null && desktopAllowed;
    }

    static boolean isHostingWindow(int winId) {
        WaylandDesktopActivity inst = activeInstance;
        return inst != null && inst.isHostAlive() && inst.wm != null && inst.wm.getWindow(winId) != null;
    }

    public static void closeAndReleaseToMultiWindow() {
        WaylandDesktopActivity inst = activeInstance;
        if (inst == null) return;
        activeInstance = null;
        inst.releaseAndFinish();
    }

    static void onWindowOpened(WaylandWindowRegistry.WindowEntry e, Activity fg) {
        if (e == null) return;
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) {
            inst.adoptWindow(e, true);
            if (fg != null && fg != inst && !fg.isFinishing() && !fg.isDestroyed()) {
                try { fg.startActivity(intent(fg)); } catch (Throwable ignored) {}
            }
            return;
        }
        Context ctx = WaylandServer.appContext();
        if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
            try { fg.startActivity(intent(fg)); } catch (Throwable ignored) {}
        } else if (ctx != null) {
            WaylandTaskController.markPendingBalWithNotif(e);
        }
    }

    static void onWindowClosed(int winId) {
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) inst.handleWindowClosed(winId);
    }

    static void onWindowHierarchyChanged(int winId, int parentWinId, int modalMode) {
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) {
            inst.handleHierarchyChanged(winId, parentWinId, modalMode);
        }
    }

    static boolean bringWindowToFront(Activity fg, int winId) {
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) {
            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(winId);
            if (e != null && inst.wm.getWindow(winId) == null) {
                inst.adoptWindow(e, true);
            } else {
                inst.focusWindow(winId);
            }
            if (fg != null && fg != inst && !fg.isFinishing() && !fg.isDestroyed()) {
                try { fg.startActivity(intent(fg)); } catch (Throwable ignored) {}
            }
            return true;
        }
        if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
            try { fg.startActivity(intent(fg)); return true; } catch (Throwable ignored) {}
        }
        return false;
    }

    static void detachForExternalProjection() {
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) {
            inst.yieldToExternalDisplay();
        }
    }

    static void refreshDisplaySettings() {
        WaylandDesktopActivity inst = activeInstance;
        if (inst != null && inst.isHostAlive()) {
            inst.applyDisplayPrefs();
        }
    }

    private final class DesktopSurfaceView extends SurfaceView {
        DesktopSurfaceView(Context ctx) { super(ctx); }

        @Override
        public boolean onCheckIsTextEditor() {
            return ime != null && ime.isTextEditor();
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            return ime != null ? ime.createInputConnection(this, outAttrs) : null;
        }
    }

    private FrameLayout root;
    private DesktopSurfaceView sv;
    private View snapOverlay;
    private LinearLayout emptyHint;
    private LinearLayout altTabOverlay;
    private LinearLayout taskbar;
    private LinearLayout taskbarWindows;
    private TextView kbdBtn;
    private TouchpadStartMenu startMenu;
    private DesktopWindowManagerLogic wm;
    private boolean dragVsyncPending = false;
    private boolean flushVsyncPending = false;

    private final DesktopChromeRenderer chromeRenderer = new DesktopChromeRenderer();
    private ModifierRailLogic railLogic;
    private WaylandModifierRailView railView;
    private boolean railCanvasActionActive = false;
    private boolean touchUsingMmbEmu = false;
    private long lastStylusEventMs = 0L;
    private int lastVirtModWinId = 0;
    private WaylandKeyboardController keyboard;
    private WaylandImeController ime;
    private WaylandHudController hud;

    private Surface surface;
    private int surfW = 0;
    private int surfH = 0;
    private int taskbarHeightPx = 0;
    private int focusedWinId = 0;
    private int imeActiveWinId = -1;
    private int hoverWinId = 0;
    private int touchWinId = 0;
    private int touchSlopSq = 400;
    private float tapDownLx = 0f;
    private float tapDownLy = 0f;
    private long tapDownTimeMs = 0L;
    private boolean tapMoved = false;
    private boolean tapWasPopupOpen = false;
    private int tapDownImeSeq = 0;
    private int lastImeBottomPx = -1;
    private boolean lastHasFullscreen = false;
    private int lastWorkSurfW = 0;
    private int lastWorkSurfH = 0;
    private float lastPointerPx = 0f;
    private float lastPointerPy = 0f;
    private boolean touchUsingMouseEmu = false;
    private int lastMouseButtons = 0;
    private long lastResizeSyncMs = 0L;
    private long lastTitleTapMs = 0L;
    private int lastTitleTapWinId = 0;
    private long lastBackMs = 0L;
    private boolean vsyncScheduled = false;
    private boolean resumed = false;
    private boolean yieldedForProjection = false;
    private boolean metaDownAlone = false;
    private Object backCb;

    private final Set<Integer> openPopups = new HashSet<>();
    private final SparseArray<int[]> popupMeta = new SparseArray<>(); /* popupId -> {winId, x, y, w, h} */
    private final Map<Integer, String> lastDecoKey = new HashMap<>();
    private final SparseArray<Integer> touchWinByPointerId = new SparseArray<>();

    private final Choreographer.FrameCallback dragFrameCb = frameTimeNanos -> {
        dragVsyncPending = false;
        if (!isHostAlive() || wm == null || wm.dragMode() == DesktopWindowManagerLogic.DRAG_NONE) return;
        flushDraggedWindowNow();
    };

    private final Choreographer.FrameCallback flushFrameCb = frameTimeNanos -> {
        flushVsyncPending = false;
        if (!isHostAlive() || surface == null || !surface.isValid() || surfW <= 0 || surfH <= 0) return;
        if (WaylandServer.stepDesktopDamageFlush(surface, surfW, surfH, 0)) {
            scheduleDesktopFlushVsync();
        }
    };

    private final Choreographer.FrameCallback frameCb = frameTimeNanos -> {
        vsyncScheduled = false;
        if (!isHostAlive() || surface == null || !surface.isValid()) return;
        WaylandServer.onDesktopVsync((int) (frameTimeNanos / 1_000_000L));
        if (surfW > 0 && surfH > 0 && WaylandServer.stepDesktopDamageFlush(surface, surfW, surfH, 0)) {
            scheduleDesktopFlushVsync();
        }
    };

    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int winId, String title, String appId, String instanceId) {
            rebuildTaskbar();
        }
        @Override public void onWindowClosed(int winId) {
            rebuildTaskbar();
        }
        @Override public void onWindowChanged(int winId) {
            if (wm != null && wm.getWindow(winId) != null) {
                refreshWindowChrome(winId, false);
                rebuildTaskbar();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = this;
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        float density = getResources().getDisplayMetrics().density;
        taskbarHeightPx = dp(TASKBAR_HEIGHT_DP);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int initW = Math.max(640, dm.widthPixels);
        int initH = Math.max(480, dm.heightPixels);
        wm = new DesktopWindowManagerLogic(
            DesktopWindowManagerLogic.ChromeMetrics.forDensity(density),
            0, 0, initW, Math.max(240, initH - taskbarHeightPx), initW, initH);

        railLogic = new ModifierRailLogic(new ModifierRailLogic.Listener() {
            @Override public void onVirtualModifiersChanged(int mask) {
                if (focusedWinId > 0) {
                    WaylandServer.setVirtualModifiers(focusedWinId, mask);
                    lastVirtModWinId = mask != 0 ? focusedWinId : 0;
                }
            }
            @Override public void onEscRequested() {
                if (keyboard != null && focusedWinId > 0) {
                    keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_ESC, 0);
                }
            }
            @Override public void onUndoRequested() {
                if (keyboard != null && focusedWinId > 0) {
                    keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z, ModifierRailLogic.MOD_CTRL);
                }
            }
            @Override public void onRedoRequested() {
                if (keyboard != null && focusedWinId > 0) {
                    keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z,
                        ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_SHIFT);
                }
            }
            @Override public void onUnlockRequested() {
                if (focusedWinId > 0) WaylandServer.unlockPointer(focusedWinId);
                Toast.makeText(WaylandDesktopActivity.this,
                    I18n.t(S.wayland_pointer_released), Toast.LENGTH_SHORT).show();
            }
            @Override public void onHapticLock() {
                View target = railView != null ? railView : sv;
                if (target != null) target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
            @Override public void onVisualStateChanged() {
                if (railView != null) railView.syncFromLogic();
            }
        });
        keyboard = new WaylandKeyboardController(this, railLogic);
        ime = new WaylandImeController(this);
        hud = new WaylandHudController(new WaylandHudController.Host() {
            @Override public Activity getHostActivity() { return WaylandDesktopActivity.this; }
            @Override public FrameLayout getHudRoot() { return root; }
            @Override public int getHudWinId() { return focusedWinId; }
            @Override public int dp(int v) { return WaylandDesktopActivity.this.dp(v); }
        });
        ViewConfiguration vc = ViewConfiguration.get(this);
        int slop = vc.getScaledTouchSlop();
        touchSlopSq = Math.max(400, slop * slop);
        int kbdSlop = Math.max(slop * 2, dp(14));
        ime.initViewConfiguration(kbdSlop * kbdSlop, Math.max(250L, ViewConfiguration.getLongPressTimeout()));

        buildUi();
        syncModifierRailSettings();
        ime.syncHwX11Ime(getResources().getConfiguration());
        ime.syncManualImeButton();
        applyImmersiveChrome();
        registerBackCallback();
        WaylandServer.addWindowListener(winListener);
        adoptExistingWindows();
    }

    private void buildUi() {
        root = new FrameLayout(this);
        GradientDrawable wallpaper = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            new int[] { 0xFF0D1322, 0xFF131B2E, 0xFF0B0F1A });
        root.setBackground(wallpaper);

        sv = new DesktopSurfaceView(this);
        sv.setZOrderOnTop(false);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, ev) -> handleTouchOrMouse(ev));
        sv.setOnGenericMotionListener((v, ev) -> handleGenericMotion(ev));
        root.addView(sv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        /* Empty-desktop hint (shown behind/when zero windows are visible) */
        emptyHint = new LinearLayout(this);
        emptyHint.setOrientation(LinearLayout.VERTICAL);
        emptyHint.setGravity(Gravity.CENTER);
        emptyHint.setClickable(false);
        emptyHint.setFocusable(false);
        TextView hintTitle = new TextView(this);
        hintTitle.setText(I18n.t(S.desktop_empty_title));
        hintTitle.setTextColor(0xFFE2E8F0);
        hintTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        hintTitle.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        hintTitle.setGravity(Gravity.CENTER);
        emptyHint.addView(hintTitle);
        TextView hintSub = new TextView(this);
        hintSub.setText(I18n.t(S.desktop_empty_sub));
        hintSub.setTextColor(0xFF94A3B8);
        hintSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hintSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(8);
        emptyHint.addView(hintSub, subLp);
        TextView hintKeys = new TextView(this);
        hintKeys.setText(I18n.t(S.desktop_empty_shortcuts));
        hintKeys.setTextColor(0xFF64748B);
        hintKeys.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hintKeys.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams keyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        keyLp.topMargin = dp(12);
        emptyHint.addView(hintKeys, keyLp);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        hintLp.bottomMargin = taskbarHeightPx;
        root.addView(emptyHint, hintLp);

        /* Edge-snap translucent preview overlay */
        snapOverlay = new View(this);
        GradientDrawable snapBg = new GradientDrawable();
        snapBg.setColor(0x333B82F6);
        snapBg.setStroke(dp(2), 0xCC60A5FA);
        snapBg.setCornerRadius(dp(8));
        snapOverlay.setBackground(snapBg);
        snapOverlay.setVisibility(View.GONE);
        snapOverlay.setClickable(false);
        root.addView(snapOverlay, new FrameLayout.LayoutParams(0, 0));

        /* Centered floating Alt+Tab window switcher HUD */
        altTabOverlay = new LinearLayout(this);
        altTabOverlay.setOrientation(LinearLayout.HORIZONTAL);
        altTabOverlay.setGravity(Gravity.CENTER);
        GradientDrawable altBg = new GradientDrawable();
        altBg.setColor(0xEB111827);
        altBg.setCornerRadius(dp(14));
        altBg.setStroke(dp(1), 0x44FFFFFF);
        altTabOverlay.setBackground(altBg);
        altTabOverlay.setElevation(dp(10));
        altTabOverlay.setPadding(dp(10), dp(10), dp(10), dp(10));
        altTabOverlay.setClickable(true);
        altTabOverlay.setFocusable(false);
        altTabOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams altLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(altTabOverlay, altLp);

        /* Bottom frosted taskbar */
        taskbar = new LinearLayout(this);
        taskbar.setOrientation(LinearLayout.HORIZONTAL);
        taskbar.setGravity(Gravity.CENTER_VERTICAL);
        taskbar.setBackgroundColor(0xE6111622);
        taskbar.setElevation(dp(8));
        taskbar.setPadding(dp(8), dp(4), dp(8), dp(4));
        taskbar.setClickable(true);

        TextView appsBtn = makeTaskbarPill(I18n.t(S.desktop_taskbar_apps), true);
        appsBtn.setOnClickListener(v -> toggleStartMenu());
        taskbar.addView(appsBtn);

        HorizontalScrollView winScroll = new HorizontalScrollView(this);
        winScroll.setHorizontalScrollBarEnabled(false);
        winScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        winScroll.setFocusable(false);
        winScroll.setFocusableInTouchMode(false);
        taskbarWindows = new LinearLayout(this);
        taskbarWindows.setOrientation(LinearLayout.HORIZONTAL);
        taskbarWindows.setGravity(Gravity.CENTER_VERTICAL);
        taskbarWindows.setFocusable(false);
        taskbarWindows.setFocusableInTouchMode(false);
        winScroll.addView(taskbarWindows, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        scrollLp.leftMargin = dp(8);
        scrollLp.rightMargin = dp(8);
        taskbar.addView(winScroll, scrollLp);

        kbdBtn = makeTaskbarPill(I18n.t(S.desktop_taskbar_kbd), false);
        kbdBtn.setOnClickListener(v -> {
            if (ime != null) ime.toggleManualIme();
        });
        kbdBtn.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
            return true;
        });
        taskbar.addView(kbdBtn);

        TextView homeBtn = makeTaskbarPill(I18n.t(S.desktop_taskbar_home), false);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.leftMargin = dp(6);
        homeBtn.setOnClickListener(v -> openOronixMain());
        taskbar.addView(homeBtn, hLp);

        FrameLayout.LayoutParams tbLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, taskbarHeightPx, Gravity.BOTTOM);
        root.addView(taskbar, tbLp);

        /* Reuse Oronix's dark Start Menu launcher */
        startMenu = new TouchpadStartMenu(new TouchpadStartMenu.Host() {
            @Override public Activity getActivity() { return WaylandDesktopActivity.this; }
            @Override public String getActiveWindowInstanceId() {
                return focusedWinId > 0 ? WaylandServer.resolveInstanceIdForWindow(focusedWinId) : "";
            }
            @Override public String getDockPos() { return ExternalDisplayLogic.DOCK_POS_BOTTOM; }
            @Override public int getDockClearancePx() {
                return (taskbar != null && taskbar.getVisibility() == View.VISIBLE ? taskbarHeightPx : 0) + dp(8);
            }
            @Override public void onStartMenuVisibilityChanged(boolean open) {}
            @Override public void onLaunchApp(Instance inst, AppCatalog.LinuxApp app) {
                launchAppFromMenu(inst, app);
            }
            @Override public void onOpenOronix() { openOronixMain(); }
            @Override public void onOpenExternalDisplaySettings() {
                startActivity(SettingsSectionActivity.intent(
                    WaylandDesktopActivity.this, SettingsSectionActivity.SECTION_DESKTOP_MODE));
            }
        });
        root.addView(startMenu.getRootView(), new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30 && ime != null) {
                boolean imeVis = insets.isVisible(WindowInsets.Type.ime());
                ime.onImeInsetsChanged(imeVis);
                int imeBottom = imeVis ? insets.getInsets(WindowInsets.Type.ime()).bottom : 0;
                updateTaskbarAndWorkArea(imeBottom);
            }
            return insets;
        });

        setContentView(root);
    }

    private TextView makeTaskbarPill(String label, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(accent ? 0xFFFFFFFF : 0xFFCBD5E1);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.SANS_SERIF, accent ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(accent ? 0xFF2563EB : 0xFF1E293B);
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), accent ? 0xFF60A5FA : 0xFF334155);
        tv.setBackground(bg);
        tv.setClickable(true);
        tv.setFocusable(false);
        return tv;
    }

    private void updateTaskbarAndWorkArea(int imeBottomPx) {
        if (taskbar == null || wm == null) return;
        boolean hasFullscreen = false;
        List<DesktopWindowManagerLogic.WinState> all = wm.orderedWindows();
        for (int i = 0; i < all.size(); i++) {
            DesktopWindowManagerLogic.WinState s = all.get(i);
            if (!s.minimized && s.fullscreen) {
                hasFullscreen = true;
                break;
            }
        }
        taskbar.setVisibility(hasFullscreen ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) taskbar.getLayoutParams();
        if (lp != null && lp.bottomMargin != imeBottomPx) {
            lp.bottomMargin = imeBottomPx;
            taskbar.setLayoutParams(lp);
        }
        int bottomReserve = (hasFullscreen ? 0 : taskbarHeightPx) + imeBottomPx;
        if (railView != null) {
            railView.setImeLiftPx(bottomReserve);
        }
        if (startMenu != null) {
            startMenu.setImeBottomPx(imeBottomPx);
        }
        boolean changed = (imeBottomPx != lastImeBottomPx)
            || (hasFullscreen != lastHasFullscreen)
            || (surfW != lastWorkSurfW)
            || (surfH != lastWorkSurfH);
        if (surfW > 0 && surfH > 0 && changed) {
            lastImeBottomPx = imeBottomPx;
            lastHasFullscreen = hasFullscreen;
            lastWorkSurfW = surfW;
            lastWorkSurfH = surfH;
            wm.updateWorkArea(0, 0, surfW, Math.max(180, surfH - bottomReserve), surfW, surfH, imeBottomPx > 0);
            syncAllWindows(true);
            if (railView != null) railView.clampAndPosition(false);
        }
    }

    private void syncModifierRailSettings() {
        if (railLogic == null || root == null) return;
        boolean enabled = PrefsStore.isModRailEnabled(this);
        if (!enabled) {
            if (railView != null) {
                railView.cleanup();
                root.removeView(railView);
                railView = null;
                setRailGestureExclusionRect(null);
            }
            railLogic.setEnabled(false);
            return;
        }
        railLogic.setDockRight(PrefsStore.isModRailRight(this));
        railLogic.setYFraction(PrefsStore.getModRailY(this));
        railLogic.setEnabled(true);
        if (railView == null) {
            railView = new WaylandModifierRailView(new WaylandModifierRailView.Host() {
                @Override public Activity getHostActivity() { return WaylandDesktopActivity.this; }
                @Override public FrameLayout getRailRoot() { return root; }
                @Override public int dp(int v) { return WaylandDesktopActivity.this.dp(v); }
                @Override public void setRailGestureExclusionRect(Rect rect) {
                    WaylandDesktopActivity.this.setRailGestureExclusionRect(rect);
                }
                @Override public boolean supportsTrackpadToggle() { return false; }
            }, railLogic, nowMs -> (nowMs - lastStylusEventMs) < 500L);
            int bottomReserve = (lastHasFullscreen ? 0 : taskbarHeightPx) + Math.max(0, lastImeBottomPx);
            railView.setImeLiftPx(bottomReserve);
            int idx = startMenu != null ? root.indexOfChild(startMenu.getRootView()) : -1;
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
            if (idx >= 0) root.addView(railView, idx, rlp);
            else root.addView(railView, rlp);
        }
        railView.syncFromLogic();
        railView.clampAndPosition(false);
    }

    private void setRailGestureExclusionRect(Rect rect) {
        if (Build.VERSION.SDK_INT < 29 || root == null) return;
        root.setSystemGestureExclusionRects(rect != null ? Collections.singletonList(rect) : Collections.emptyList());
    }

    private int desktopScale120() {
        int custom = PrefsStore.getDesktopScale120(this);
        if (custom >= 120) return custom;
        return WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
    }

    private void applyDisplayPrefs() {
        if (!isHostAlive()) return;
        applyImmersiveChrome();
        syncModifierRailSettings();
        if (ime != null) ime.syncHardwareKeyboardPolicy();
        if (hud != null) hud.syncSettings();
        syncAllWindows(true);
    }

    /* ======================== WINDOW ADOPTION & SYNC ======================== */

    private void adoptExistingWindows() {
        List<WaylandServer.WindowSnapshot> snaps = WaylandServer.listWindows(null);
        for (int i = snaps.size() - 1; i >= 0; i--) {
            WaylandServer.WindowSnapshot ws = snaps.get(i);
            if (ws == null || ws.projected || WaylandWindowRegistry.isStreamingWindow(ws.winId)) continue;
            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(ws.winId);
            if (e != null) adoptWindow(e, false);
        }
        int top = wm.topVisibleWinId();
        if (top > 0) focusWindow(top);
        rebuildTaskbar();
    }

    private void adoptWindow(WaylandWindowRegistry.WindowEntry e, boolean focus) {
        if (e == null || !isHostAlive()) return;
        if (e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed()) {
            e.activity.detachForExternalProjection();
        }
        WaylandWindowRegistry.bindExternalHost(e.winId, this);
        DesktopWindowManagerLogic.WinState s = wm.addWindow(e.winId, e.parentWinId, e.modalMode, e.clientW, e.clientH);
        if (s == null) return;
        if (focus || focusedWinId <= 0) {
            focusedWinId = wm.focusAndRaise(e.winId);
        }
        syncAllWindows(true);
        syncFocusToServer();
        notifyImeActiveWindowChanged(focusedWinId);
        rebuildTaskbar();
    }

    private void handleWindowClosed(int winId) {
        for (int i = popupMeta.size() - 1; i >= 0; i--) {
            int[] r = popupMeta.valueAt(i);
            if (r != null && r.length > 0 && r[0] == winId) {
                openPopups.remove(popupMeta.keyAt(i));
                popupMeta.removeAt(i);
            }
        }
        lastDecoKey.remove(winId);
        int next = wm.removeWindow(winId);
        if (focusedWinId == winId) {
            focusedWinId = next;
            syncFocusToServer();
            notifyImeActiveWindowChanged(focusedWinId);
        }
        if (hoverWinId == winId) hoverWinId = 0;
        if (touchWinId == winId) touchWinId = 0;
        syncAllWindows(false);
        rebuildTaskbar();
    }

    private void handleHierarchyChanged(int winId, int parentWinId, int modalMode) {
        wm.setWindowHierarchy(winId, parentWinId, modalMode);
        if (modalMode == WaylandServer.MODAL_EXPLICIT_TRUE) {
            focusedWinId = wm.focusAndRaise(winId);
            syncFocusToServer();
            notifyImeActiveWindowChanged(focusedWinId);
        }
        syncAllWindows(true);
        rebuildTaskbar();
    }

    private void focusWindow(int winId) {
        if (winId <= 0 || wm.getWindow(winId) == null) return;
        DesktopWindowManagerLogic.WinState cur = wm.getWindow(winId);
        int prev = focusedWinId;
        boolean alreadyTopFocused = (prev == winId && cur != null && !cur.minimized
            && wm.topVisibleWinId() == winId);
        if (alreadyTopFocused) {
            if (resumed && sv != null && !sv.hasFocus()) sv.requestFocus();
            return;
        }
        int actual = wm.focusAndRaise(winId);
        focusedWinId = actual;
        if (prev != actual && prev > 0) {
            WaylandServer.setFocus(prev, false);
        }
        syncAllWindows(false);
        syncFocusToServer();
        notifyImeActiveWindowChanged(actual);
        rebuildTaskbar();
    }

    /**
     * Applies a layout/state transition (maximize, restore, snap left/right) and raises/focuses
     * the target window even if it was already top-focused, ensuring compositor geometry, chrome,
     * and multi-frame HWC triple-buffer damage flush always run.
     */
    private void applyWindowLayoutAndFocus(int winId) {
        if (winId <= 0 || wm == null || wm.getWindow(winId) == null) return;
        int prev = focusedWinId;
        int actual = wm.focusAndRaise(winId);
        focusedWinId = actual;
        if (prev != actual && prev > 0) {
            WaylandServer.setFocus(prev, false);
        }
        syncAllWindows(true);
        syncFocusToServer();
        notifyImeActiveWindowChanged(actual);
        rebuildTaskbar();
        if (root != null) {
            root.invalidate();
            root.postInvalidateOnAnimation();
        }
    }

    private void notifyImeActiveWindowChanged(int newWinId) {
        if (ime == null) return;
        if (newWinId == imeActiveWinId) return;
        imeActiveWinId = newWinId;
        WaylandWindowRegistry.WindowEntry e = newWinId > 0
            ? WaylandWindowRegistry.getWindowEntry(newWinId) : null;
        if (e != null) {
            ime.onActiveWindowChanged(newWinId, e.imeState, e.imeHint, e.imePurpose, e.imeSuppressAuto);
        } else {
            ime.onActiveWindowChanged(0, 0, 0, 0, false);
        }
    }

    private void syncFocusToServer() {
        List<DesktopWindowManagerLogic.WinState> list = wm.orderedWindows();
        for (int i = 0; i < list.size(); i++) {
            DesktopWindowManagerLogic.WinState s = list.get(i);
            WaylandServer.setFocus(s.winId, !s.minimized && s.winId == focusedWinId && resumed);
        }
        if (lastVirtModWinId > 0 && lastVirtModWinId != focusedWinId) {
            WaylandServer.setVirtualModifiers(lastVirtModWinId, 0);
            lastVirtModWinId = 0;
        }
        if (focusedWinId > 0 && resumed && sv != null) {
            if (!sv.hasFocus()) sv.requestFocus();
            /* Keep soft cursor disabled on local Display 0 (Android renders the hardware mouse
             * cursor natively, and touchscreens should never show a permanent center arrow). */
            WaylandServer.setSoftCursor(focusedWinId, false);
            int vmask = railLogic != null ? railLogic.getActiveVirtualModMask() : 0;
            if (vmask != 0) {
                WaylandServer.setVirtualModifiers(focusedWinId, vmask);
                lastVirtModWinId = focusedWinId;
            }
        }
        notifyImeActiveWindowChanged(focusedWinId);
        if (hud != null) hud.onActiveWindowChanged();
    }

    private void syncAllWindows(boolean forceChrome) {
        if (wm == null) return;
        boolean hasSurface = (surface != null && surface.isValid() && surfW > 0 && surfH > 0 && !yieldedForProjection);
        int scale120 = desktopScale120();
        List<DesktopWindowManagerLogic.WinState> list = wm.orderedWindows();
        int visibleCount = 0;
        for (int i = 0; i < list.size(); i++) {
            DesktopWindowManagerLogic.WinState s = list.get(i);
            if (!s.minimized) visibleCount++;
            syncSingleWindow(s, hasSurface, scale120, forceChrome);
        }
        if (emptyHint != null) {
            emptyHint.setVisibility(visibleCount == 0 ? View.VISIBLE : View.GONE);
        }
        if (hasSurface) requestDesktopDamageFlush(8);
    }

    private void syncSingleWindow(DesktopWindowManagerLogic.WinState s, boolean hasSurface,
                                  int scale120, boolean forceChrome) {
        if (s == null) return;
        int flags = WaylandServer.WIN_FLAG_DESKTOP;
        if (s.isFloating()) flags |= WaylandServer.WIN_FLAG_FLOATING;
        if (s.minimized || !hasSurface) flags |= WaylandServer.WIN_FLAG_HIDDEN;
        WaylandServer.attachDesktopWindow(
            s.winId, hasSurface && !s.minimized ? surface : null,
            s.x, s.y, s.w, s.h, scale120, s.zRank, flags);
        if (hasSurface && !s.minimized) {
            refreshWindowChrome(s.winId, forceChrome);
        } else {
            lastDecoKey.remove(s.winId);
            WaylandServer.setDesktopDeco(s.winId, null, 0, 0, 0, 0);
        }
    }

    private void refreshWindowChrome(int winId, boolean force) {
        if (wm == null || surface == null || !surface.isValid() || yieldedForProjection) return;
        DesktopWindowManagerLogic.WinState s = wm.getWindow(winId);
        if (s == null || s.minimized || !s.hasChrome()) {
            lastDecoKey.remove(winId);
            WaylandServer.setDesktopDeco(winId, null, 0, 0, 0, 0);
            return;
        }
        DesktopWindowManagerLogic.ChromeMetrics m = wm.metrics();
        /* Render ONLY the compact titlebar strip (dw x titleBarH) instead of a full-window
         * bitmap: 25-40x smaller memory (~0.5MB vs ~20MB on 2880x1800) and <1ms focus switches. */
        int dw = s.decoW(m);
        int dh = m.titleBarH;
        int dx = s.decoX(m);
        int dy = s.decoY(m);
        boolean focused = (winId == focusedWinId);
        boolean maxOrSnap = s.maximized || s.snapMode != DesktopWindowManagerLogic.SNAP_NONE;
        String title = WaylandServer.windowTitle(winId);
        Bitmap icon = WaylandWindowRegistry.getWindowIcon(winId);
        String key = dw + "x" + dh + ":" + (s.isFloating() ? 1 : 0) + ":" + (focused ? 1 : 0)
            + ":" + (maxOrSnap ? 1 : 0) + ":" + (icon != null ? System.identityHashCode(icon) : 0)
            + ":" + title;
        if (!force && key.equals(lastDecoKey.get(winId))) return;
        byte[] rgba = chromeRenderer.render(
            m, dw, dh, s.isFloating(), focused, maxOrSnap, title, icon,
            getResources().getDisplayMetrics().density);
        if (rgba != null) {
            lastDecoKey.put(winId, key);
            WaylandServer.setDesktopDeco(winId, rgba, dw, dh, dx, dy);
        }
    }

    private void rebuildTaskbar() {
        if (taskbarWindows == null || wm == null) return;
        taskbarWindows.removeAllViews();
        List<DesktopWindowManagerLogic.WinState> list = wm.taskbarWindows();
        for (int i = 0; i < list.size(); i++) {
            DesktopWindowManagerLogic.WinState s = list.get(i);
            final int wid = s.winId;
            boolean active = (!s.minimized && wid == focusedWinId);
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setFocusable(false);
            chip.setFocusableInTouchMode(false);
            chip.setPadding(dp(10), dp(4), dp(10), dp(4));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF28354E : (s.minimized ? 0x66141A26 : 0xCC1B2232));
            bg.setCornerRadius(dp(8));
            bg.setStroke(dp(1), active ? 0xFF60A5FA : 0x33FFFFFF);
            chip.setBackground(bg);

            Bitmap icon = WaylandWindowRegistry.getWindowIcon(wid);
            if (icon != null && !icon.isRecycled()) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(icon);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(16), dp(16));
                ilp.rightMargin = dp(6);
                chip.addView(iv, ilp);
            }

            TextView tv = new TextView(this);
            String t = WaylandServer.windowTitle(wid);
            tv.setText(t != null && !t.isEmpty() ? t : ("Linux #" + wid));
            tv.setTextColor(active ? 0xFFF8FAFC : (s.minimized ? 0xFF64748B : 0xFFCBD5E1));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(136));
            chip.addView(tv);

            chip.setOnClickListener(v -> {
                DesktopWindowManagerLogic.WinState cur = wm.getWindow(wid);
                if (cur == null) return;
                if (!cur.minimized && wid == focusedWinId) {
                    wm.setMinimized(wid, true);
                    focusedWinId = wm.topVisibleWinId();
                    syncAllWindows(false);
                    syncFocusToServer();
                    rebuildTaskbar();
                } else {
                    focusWindow(wid);
                }
            });
            chip.setOnLongClickListener(v -> {
                showWindowActionDialog(wid);
                return true;
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            clp.rightMargin = dp(6);
            taskbarWindows.addView(chip, clp);
        }
    }

    private void showWindowActionDialog(int winId) {
        DesktopWindowManagerLogic.WinState s = wm.getWindow(winId);
        if (s == null) return;
        String title = WaylandServer.windowTitle(winId);
        SelectionDialog.builder(this, new UiKit.Palette(true),
                title != null && !title.isEmpty() ? title : ("Linux #" + winId))
            .addOption("max", s.maximized ? I18n.t(S.desktop_win_restore) : I18n.t(S.desktop_win_maximize), null)
            .addOption("left", I18n.t(S.desktop_win_snap_left), null)
            .addOption("right", I18n.t(S.desktop_win_snap_right), null)
            .addOption("min", s.minimized ? I18n.t(S.desktop_win_unminimize) : I18n.t(S.desktop_win_minimize), null)
            .addOption("close", I18n.t(S.desktop_win_close), null)
            .onSelectIndex(idx -> {
                if (idx == 0) {
                    wm.toggleMaximize(winId);
                    applyWindowLayoutAndFocus(winId);
                } else if (idx == 1) {
                    wm.snapWindow(winId, DesktopWindowManagerLogic.SNAP_LEFT);
                    applyWindowLayoutAndFocus(winId);
                } else if (idx == 2) {
                    wm.snapWindow(winId, DesktopWindowManagerLogic.SNAP_RIGHT);
                    applyWindowLayoutAndFocus(winId);
                } else if (idx == 3) {
                    boolean wantMin = !s.minimized;
                    wm.setMinimized(winId, wantMin);
                    focusedWinId = wantMin ? wm.topVisibleWinId() : winId;
                    syncAllWindows(false);
                    syncFocusToServer();
                    rebuildTaskbar();
                } else if (idx == 4) {
                    WaylandServer.requestClose(winId);
                }
            })
            .show();
    }

    /* ======================== INPUT DISPATCH ======================== */

    private boolean handleTouchOrMouse(MotionEvent ev) {
        if (ev == null || wm == null || ev.getPointerCount() <= 0) return false;
        if (startMenu != null && startMenu.isShowing()) return false;

        int action = ev.getActionMasked();
        int toolType = ev.getToolType(0);
        boolean isMouse = (toolType == MotionEvent.TOOL_TYPE_MOUSE)
            || ((ev.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE);
        boolean isStylus = (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER);
        if (isStylus) lastStylusEventMs = SystemClock.uptimeMillis();
        float px = ev.getX(0);
        float py = ev.getY(0);
        lastPointerPx = px;
        lastPointerPy = py;
        int timeMs = (int) ev.getEventTime();

        /* 1. Active window drag/resize takes priority */
        if (wm.dragMode() != DesktopWindowManagerLogic.DRAG_NONE) {
            if (action == MotionEvent.ACTION_MOVE) {
                if (wm.updateDrag(px, py)) {
                    syncDraggedWindow();
                }
                updateSnapPreviewOverlay();
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || (isMouse && (ev.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0)) {
                int wid = wm.dragWinId();
                cancelPendingDragVsync();
                wm.endDrag();
                hideSnapPreviewOverlay();
                syncAllWindows(true);
                refreshWindowChrome(wid, true);
                rebuildTaskbar();
                /* Force a full Activity surface refresh to clear any Qualcomm SDM panel partial-update artifacts. */
                if (root != null) {
                    root.invalidate();
                    root.postInvalidateOnAnimation();
                }
                return true;
            }
            return true;
        }

        /* 2. ACTION_DOWN: check open popups first, then hit-test windows & chrome */
        if (action == MotionEvent.ACTION_DOWN) {
            wm.resetAltTab();
            hideAltTabOverlay();
            int popupHitWin = hitTestOpenPopupWin(px, py);
            if (popupHitWin > 0) {
                DesktopWindowManagerLogic.WinState pw = wm.getWindow(popupHitWin);
                if (pw != null && !pw.minimized) {
                    if (sv != null) sv.requestFocus();
                    touchWinId = popupHitWin;
                    float lx = px - pw.x;
                    float ly = py - pw.y;
                    if (isMouse) {
                        dispatchMouseToWindow(popupHitWin, ev, lx, ly);
                    } else if (isStylus) {
                        dispatchStylusToWindow(popupHitWin, ev, lx, ly);
                    } else {
                        touchUsingMouseEmu = !WaylandServer.hasTouch(popupHitWin);
                        if (touchUsingMouseEmu) {
                            WaylandServer.pointer(popupHitWin, 0, 0, timeMs, lx, ly, 0);
                            WaylandServer.pointer(popupHitWin, 0, 1, timeMs, lx, ly, 0x110);
                        } else {
                            int pid = ev.getPointerId(0);
                            touchWinByPointerId.put(pid, popupHitWin);
                            WaylandServer.touch(popupHitWin, 0, 0, timeMs, pid, lx, ly);
                            WaylandServer.touch(popupHitWin, 0, 3, timeMs, 0, 0, 0);
                        }
                    }
                    return true;
                }
            }

            DesktopWindowManagerLogic.HitResult hit = wm.hitTest(px, py);
            if (!openPopups.isEmpty() && focusedWinId > 0 && hit.winId != focusedWinId) {
                WaylandServer.dismissPopups(focusedWinId);
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_NONE) {
                return true;
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_BTN_CLOSE) {
                WaylandServer.requestClose(hit.winId);
                return true;
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_BTN_MAX) {
                wm.toggleMaximize(hit.winId);
                applyWindowLayoutAndFocus(hit.winId);
                return true;
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_BTN_MIN) {
                wm.setMinimized(hit.winId, true);
                focusedWinId = wm.topVisibleWinId();
                syncAllWindows(false);
                syncFocusToServer();
                rebuildTaskbar();
                return true;
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_TITLEBAR) {
                focusWindow(hit.winId);
                long now = SystemClock.uptimeMillis();
                if (hit.winId == lastTitleTapWinId && (now - lastTitleTapMs) <= DOUBLE_TAP_MS) {
                    lastTitleTapMs = 0L;
                    lastTitleTapWinId = 0;
                    wm.toggleMaximize(hit.winId);
                    applyWindowLayoutAndFocus(hit.winId);
                    return true;
                }
                lastTitleTapMs = now;
                lastTitleTapWinId = hit.winId;
                wm.beginMove(hit.winId, px, py);
                return true;
            }
            if (hit.zone == DesktopWindowManagerLogic.HIT_RESIZE) {
                focusWindow(hit.winId);
                wm.beginResize(hit.winId, hit.resizeEdges, px, py);
                return true;
            }

            /* HIT_CONTENT */
            boolean wasPopupOpen = !openPopups.isEmpty();
            focusWindow(hit.winId);
            if (sv != null && !sv.hasFocus()) sv.requestFocus();
            touchWinId = hit.winId;
            tapDownLx = hit.localX;
            tapDownLy = hit.localY;
            tapDownTimeMs = ev.getEventTime();
            tapMoved = false;
            tapWasPopupOpen = wasPopupOpen;
            tapDownImeSeq = ime != null ? ime.getImeSeq() : 0;
            if (railLogic != null && !railCanvasActionActive) {
                railLogic.onCanvasActionStarted();
                railCanvasActionActive = true;
            }
            if (isMouse) {
                touchUsingMmbEmu = false;
                dispatchMouseToWindow(hit.winId, ev, hit.localX, hit.localY);
                return true;
            }
            touchUsingMmbEmu = (railLogic != null && railLogic.isMmbActive());
            if (touchUsingMmbEmu) {
                WaylandServer.pointer(hit.winId, 0, 0, timeMs, hit.localX, hit.localY, 0);
                WaylandServer.pointer(hit.winId, 0, 1, timeMs, hit.localX, hit.localY, 0x112);
                return true;
            }
            if (isStylus) {
                dispatchStylusToWindow(hit.winId, ev, hit.localX, hit.localY);
                return true;
            }
            touchUsingMouseEmu = !WaylandServer.hasTouch(hit.winId);
            if (touchUsingMouseEmu) {
                WaylandServer.pointer(hit.winId, 0, 0, timeMs, hit.localX, hit.localY, 0);
                WaylandServer.pointer(hit.winId, 0, 1, timeMs, hit.localX, hit.localY, 0x110);
            } else {
                int pid = ev.getPointerId(0);
                touchWinByPointerId.put(pid, hit.winId);
                WaylandServer.touch(hit.winId, 0, 0, timeMs, pid, hit.localX, hit.localY);
                WaylandServer.touch(hit.winId, 0, 3, timeMs, 0, 0, 0); /* wl_touch.frame */
            }
            return true;
        }

        /* 3. Subsequent events for active mouse / stylus / touch stream */
        if (touchWinId > 0) {
            DesktopWindowManagerLogic.WinState tw = wm.getWindow(touchWinId);
            if (tw == null || tw.minimized) {
                touchWinId = 0;
                touchUsingMmbEmu = false;
                touchWinByPointerId.clear();
                lastMouseButtons = 0;
                finishRailCanvasAction(true);
                return true;
            }
            float lx = px - tw.x;
            float ly = py - tw.y;
            if (!tapMoved && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_POINTER_DOWN)) {
                float dx = lx - tapDownLx, dy = ly - tapDownLy;
                if (ev.getPointerCount() > 1 || dx * dx + dy * dy > touchSlopSq) tapMoved = true;
            }
            if (touchUsingMmbEmu) {
                if (action == MotionEvent.ACTION_MOVE) {
                    WaylandServer.pointer(touchWinId, 0, 0, timeMs, lx, ly, 0);
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    WaylandServer.pointer(touchWinId, 0, 2, timeMs, lx, ly, 0x112);
                    touchWinId = 0;
                    touchUsingMmbEmu = false;
                    finishRailCanvasAction(action == MotionEvent.ACTION_CANCEL);
                }
                return true;
            }
            if (isMouse) {
                dispatchMouseToWindow(touchWinId, ev, lx, ly);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    releaseAllMouseButtons(touchWinId, timeMs, lx, ly);
                    touchWinId = 0;
                    finishRailCanvasAction(action == MotionEvent.ACTION_CANCEL);
                }
                return true;
            }
            if (isStylus) {
                dispatchStylusToWindow(touchWinId, ev, lx, ly);
                if (action == MotionEvent.ACTION_UP) {
                    touchWinId = 0;
                    finishRailCanvasAction(false);
                    if (ime != null) {
                        ime.maybeReshowImeAfterTap(0, tapDownLx, tapDownLy, tapDownTimeMs,
                            tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                    }
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    touchWinId = 0;
                    finishRailCanvasAction(true);
                }
                return true;
            }
            if (touchUsingMouseEmu) {
                if (action == MotionEvent.ACTION_MOVE) {
                    WaylandServer.pointer(touchWinId, 0, 0, timeMs, lx, ly, 0);
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    WaylandServer.pointer(touchWinId, 0, 2, timeMs, lx, ly, 0x110);
                    touchWinId = 0;
                    finishRailCanvasAction(action == MotionEvent.ACTION_CANCEL);
                    if (action == MotionEvent.ACTION_UP && ime != null) {
                        ime.maybeReshowImeAfterTap(0, tapDownLx, tapDownLy, tapDownTimeMs,
                            tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                    }
                }
            } else {
                dispatchMultiTouch(tw, ev, timeMs);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    touchWinId = 0;
                    touchWinByPointerId.clear();
                    finishRailCanvasAction(action == MotionEvent.ACTION_CANCEL);
                    if (action == MotionEvent.ACTION_UP && ime != null) {
                        ime.maybeReshowImeAfterTap(0, tapDownLx, tapDownLy, tapDownTimeMs,
                            tapMoved, tapWasPopupOpen, tapDownImeSeq, ev);
                    }
                }
            }
            return true;
        }
        return false;
    }

    private void finishRailCanvasAction(boolean cancelled) {
        if (!railCanvasActionActive || railLogic == null) return;
        railCanvasActionActive = false;
        if (cancelled) railLogic.onCanvasActionCancelled();
        else railLogic.onCanvasActionEnded();
    }

    private int hitTestOpenPopupWin(float px, float py) {
        if (popupMeta.size() == 0) return 0;
        for (int i = popupMeta.size() - 1; i >= 0; i--) {
            int[] r = popupMeta.valueAt(i);
            if (r == null || r.length < 5) continue;
            DesktopWindowManagerLogic.WinState w = wm.getWindow(r[0]);
            if (w == null || w.minimized) continue;
            float rx = w.x + r[1];
            float ry = w.y + r[2];
            if (px >= rx && px < rx + r[3] && py >= ry && py < ry + r[4]) {
                return r[0];
            }
        }
        return 0;
    }

    private void dispatchMultiTouch(DesktopWindowManagerLogic.WinState tw, MotionEvent ev, int timeMs) {
        /* nativeTouch kind: 0=down, 1=motion, 2=up, 3=frame, 4=cancel */
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            int idx = ev.getActionIndex();
            int pid = ev.getPointerId(idx);
            touchWinByPointerId.put(pid, tw.winId);
            WaylandServer.touch(tw.winId, 0, 0, timeMs, pid, ev.getX(idx) - tw.x, ev.getY(idx) - tw.y);
            WaylandServer.touch(tw.winId, 0, 3, timeMs, 0, 0, 0);
        } else if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < ev.getPointerCount(); i++) {
                int pid = ev.getPointerId(i);
                WaylandServer.touch(tw.winId, 0, 1, timeMs, pid, ev.getX(i) - tw.x, ev.getY(i) - tw.y);
            }
            WaylandServer.touch(tw.winId, 0, 3, timeMs, 0, 0, 0);
        } else if (action == MotionEvent.ACTION_POINTER_UP) {
            int idx = ev.getActionIndex();
            int pid = ev.getPointerId(idx);
            touchWinByPointerId.remove(pid);
            WaylandServer.touch(tw.winId, 0, 2, timeMs, pid, ev.getX(idx) - tw.x, ev.getY(idx) - tw.y);
            WaylandServer.touch(tw.winId, 0, 3, timeMs, 0, 0, 0);
        } else if (action == MotionEvent.ACTION_UP) {
            int pid = ev.getPointerId(0);
            touchWinByPointerId.remove(pid);
            WaylandServer.touch(tw.winId, 0, 2, timeMs, pid, ev.getX(0) - tw.x, ev.getY(0) - tw.y);
            WaylandServer.touch(tw.winId, 0, 3, timeMs, 0, 0, 0);
        } else if (action == MotionEvent.ACTION_CANCEL) {
            WaylandServer.touch(tw.winId, 0, 4, timeMs, 0, 0, 0);
        }
    }

    private void dispatchMouseToWindow(int winId, MotionEvent ev, float lx, float ly) {
        int timeMs = (int) ev.getEventTime();
        int action = ev.getActionMasked();
        int buttons = ev.getButtonState();
        if (action == MotionEvent.ACTION_DOWN && buttons == 0) {
            buttons = MotionEvent.BUTTON_PRIMARY;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            buttons = 0;
        }
        if ((buttons & MotionEvent.BUTTON_PRIMARY) != 0 && railLogic != null && railLogic.isMmbActive()) {
            buttons = (buttons & ~MotionEvent.BUTTON_PRIMARY) | MotionEvent.BUTTON_TERTIARY;
        }
        WaylandServer.pointer(winId, 0, 0, timeMs, lx, ly, 0);
        int changed = buttons ^ lastMouseButtons;
        syncMouseButton(winId, timeMs, lx, ly, buttons, changed, MotionEvent.BUTTON_PRIMARY, 0x110);
        syncMouseButton(winId, timeMs, lx, ly, buttons, changed, MotionEvent.BUTTON_SECONDARY, 0x111);
        syncMouseButton(winId, timeMs, lx, ly, buttons, changed, MotionEvent.BUTTON_TERTIARY, 0x112);
        syncMouseButton(winId, timeMs, lx, ly, buttons, changed, MotionEvent.BUTTON_BACK, 0x113);
        syncMouseButton(winId, timeMs, lx, ly, buttons, changed, MotionEvent.BUTTON_FORWARD, 0x114);
        lastMouseButtons = buttons;
    }

    private void releaseAllMouseButtons(int winId, int timeMs, float lx, float ly) {
        if (lastMouseButtons == 0) return;
        int changed = lastMouseButtons;
        syncMouseButton(winId, timeMs, lx, ly, 0, changed, MotionEvent.BUTTON_PRIMARY, 0x110);
        syncMouseButton(winId, timeMs, lx, ly, 0, changed, MotionEvent.BUTTON_SECONDARY, 0x111);
        syncMouseButton(winId, timeMs, lx, ly, 0, changed, MotionEvent.BUTTON_TERTIARY, 0x112);
        syncMouseButton(winId, timeMs, lx, ly, 0, changed, MotionEvent.BUTTON_BACK, 0x113);
        syncMouseButton(winId, timeMs, lx, ly, 0, changed, MotionEvent.BUTTON_FORWARD, 0x114);
        lastMouseButtons = 0;
    }

    private static void syncMouseButton(int winId, int timeMs, float lx, float ly,
                                        int buttons, int changed, int mask, int linuxBtn) {
        if ((changed & mask) != 0) {
            boolean down = (buttons & mask) != 0;
            WaylandServer.pointer(winId, 0, down ? 1 : 2, timeMs, lx, ly, linuxBtn);
        }
    }

    private void dispatchStylusToWindow(int winId, MotionEvent ev, float lx, float ly) {
        int timeMs = (int) ev.getEventTime();
        int action = ev.getActionMasked();
        int toolKind = ev.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER ? 1 : 0;
        int kind = action == MotionEvent.ACTION_DOWN ? 1
            : (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ? 3 : 2);
        float pressure = ev.getPressure();
        int btns = ev.getButtonState();
        int penBtns = 0;
        if ((btns & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) penBtns |= 1;
        if ((btns & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) penBtns |= 2;
        WaylandServer.tablet(winId, 0, kind, toolKind, timeMs, lx, ly, pressure, 0f, 0f, 0f, penBtns);
    }

    private boolean handleGenericMotion(MotionEvent ev) {
        if (ev == null || wm == null || ev.getPointerCount() <= 0) return false;
        if ((startMenu == null || !startMenu.isShowing()) && GamepadServer.dispatchGenericMotionEvent(ev)) {
            return true;
        }
        int action = ev.getActionMasked();
        float px = ev.getX(0);
        float py = ev.getY(0);
        lastPointerPx = px;
        lastPointerPy = py;
        int timeMs = (int) ev.getEventTime();

        if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_ENTER) {
            DesktopWindowManagerLogic.HitResult hit = wm.hitTest(px, py);
            if (hit.zone == DesktopWindowManagerLogic.HIT_CONTENT) {
                if (hoverWinId != hit.winId) {
                    if (hoverWinId > 0) WaylandServer.pointer(hoverWinId, 0, 4, timeMs, 0, 0, 0);
                    hoverWinId = hit.winId;
                }
                WaylandServer.pointer(hit.winId, 0, 0, timeMs, hit.localX, hit.localY, 0);
            } else if (hoverWinId > 0) {
                WaylandServer.pointer(hoverWinId, 0, 4, timeMs, 0, 0, 0);
                hoverWinId = 0;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_SCROLL) {
            DesktopWindowManagerLogic.HitResult hit = wm.hitTest(px, py);
            int target = hit.zone == DesktopWindowManagerLogic.HIT_CONTENT ? hit.winId : focusedWinId;
            if (target > 0) {
                DesktopWindowManagerLogic.WinState w = wm.getWindow(target);
                if (w != null && !w.minimized) {
                    float vScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    float hScroll = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
                    if (vScroll != 0f || hScroll != 0f) {
                        /* nativePointer kind=3 (axis): x=vertical_log, y=horizontal_log, arg=axis_flags */
                        WaylandServer.pointer(target, 0, 0, timeMs, px - w.x, py - w.y, 0);
                        WaylandServer.pointer(target, 0, 3, timeMs, -vScroll * 36f, hScroll * 36f, 0);
                    }
                }
            }
            return true;
        }
        return false;
    }

    private void syncDraggedWindow() {
        if (!dragVsyncPending && isHostAlive()) {
            dragVsyncPending = true;
            Choreographer.getInstance().postFrameCallback(dragFrameCb);
        }
    }

    private void cancelPendingDragVsync() {
        if (dragVsyncPending) {
            Choreographer.getInstance().removeFrameCallback(dragFrameCb);
            dragVsyncPending = false;
        }
    }

    private void scheduleDesktopFlushVsync() {
        if (!flushVsyncPending && isHostAlive()) {
            flushVsyncPending = true;
            Choreographer.getInstance().postFrameCallback(flushFrameCb);
        }
    }

    private void cancelPendingFlushVsync() {
        if (flushVsyncPending) {
            Choreographer.getInstance().removeFrameCallback(flushFrameCb);
            flushVsyncPending = false;
        }
    }

    private void requestDesktopDamageFlush(int frames) {
        if (!isHostAlive() || surface == null || !surface.isValid() || surfW <= 0 || surfH <= 0) return;
        if (WaylandServer.stepDesktopDamageFlush(surface, surfW, surfH, frames)) {
            scheduleDesktopFlushVsync();
        }
    }

    private void flushDraggedWindowNow() {
        int wid = wm.dragWinId();
        DesktopWindowManagerLogic.WinState s = wm.getWindow(wid);
        if (s == null || surface == null || !surface.isValid()) return;
        int mode = wm.dragMode();
        if (mode == DesktopWindowManagerLogic.DRAG_RESIZE) {
            long now = SystemClock.uptimeMillis();
            if (now - lastResizeSyncMs < RESIZE_THROTTLE_MS) return;
            lastResizeSyncMs = now;
            syncSingleWindow(s, true, desktopScale120(), true);
        } else {
            /* VSync-aligned atomic position update (titlebar + root + subsurfaces move in 1 transaction). */
            int flags = WaylandServer.WIN_FLAG_DESKTOP | (s.isFloating() ? WaylandServer.WIN_FLAG_FLOATING : 0);
            WaylandServer.attachDesktopWindow(
                s.winId, surface, s.x, s.y, s.w, s.h, desktopScale120(), s.zRank, flags);
        }
        requestDesktopDamageFlush(5);
    }

    private void updateSnapPreviewOverlay() {
        if (snapOverlay == null || wm == null) return;
        int snap = wm.snapPreview();
        boolean max = wm.snapPreviewMaximize();
        if (!max && snap == DesktopWindowManagerLogic.SNAP_NONE) {
            hideSnapPreviewOverlay();
            return;
        }
        int pad = dp(6);
        int x, y, w, h;
        if (max) {
            x = wm.workX() + pad;
            y = wm.workY() + pad;
            w = Math.max(1, wm.workW() - pad * 2);
            h = Math.max(1, wm.workH() - pad * 2);
        } else if (snap == DesktopWindowManagerLogic.SNAP_LEFT) {
            x = wm.workX() + pad;
            y = wm.workY() + pad;
            w = Math.max(1, wm.workW() / 2 - pad * 2);
            h = Math.max(1, wm.workH() - pad * 2);
        } else {
            int half = wm.workW() / 2;
            x = wm.workX() + half + pad;
            y = wm.workY() + pad;
            w = Math.max(1, wm.workW() - half - pad * 2);
            h = Math.max(1, wm.workH() - pad * 2);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        snapOverlay.setLayoutParams(lp);
        snapOverlay.setVisibility(View.VISIBLE);
    }

    private void hideSnapPreviewOverlay() {
        if (snapOverlay != null && snapOverlay.getVisibility() != View.GONE) {
            snapOverlay.setVisibility(View.GONE);
        }
    }

    /* ======================== LAUNCHER & NAVIGATION ======================== */

    private void toggleStartMenu() {
        if (startMenu == null) return;
        if (startMenu.isShowing()) startMenu.dismiss();
        else startMenu.show();
    }

    private void launchAppFromMenu(Instance inst, AppCatalog.LinuxApp app) {
        if (inst == null || app == null) return;
        if (startMenu != null) startMenu.dismiss();
        int token = LinuxService.nextLaunchToken();
        LinuxService.launchApp(this, inst.id, app.key, token);
        Toast.makeText(this, I18n.t(S.launch_starting, app.name), Toast.LENGTH_SHORT).show();
    }

    private void openOronixMain() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    private void yieldToExternalDisplay() {
        yieldedForProjection = true;
        cancelPendingFlushVsync();
        WaylandServer.stepDesktopDamageFlush(null, 0, 0, 0);
        List<DesktopWindowManagerLogic.WinState> list = wm.orderedWindows();
        for (int i = 0; i < list.size(); i++) {
            int wid = list.get(i).winId;
            WaylandServer.setDesktopDeco(wid, null, 0, 0, 0, 0);
            WaylandWindowRegistry.unbindExternalHost(wid, this);
        }
        lastDecoKey.clear();
    }

    /* ======================== LIFECYCLE ======================== */

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        yieldedForProjection = ExternalDisplayController.isProjecting();
        WaylandServer.setForeground(this, true);
        KeyboardInterceptService.registerHost(this);
        WaylandClipboardBridge.syncClipboardFromAndroid(this);
        if (ime != null) ime.onResume();
        if (hud != null) hud.onResume();
        syncModifierRailSettings();
        applyImmersiveChrome();
        if (!yieldedForProjection) {
            adoptExistingWindows();
            syncAllWindows(true);
            syncFocusToServer();
            notifyImeActiveWindowChanged(focusedWinId);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        KeyboardInterceptService.unregisterHost(this);
        WaylandServer.setForeground(this, false);
        cancelPendingDragVsync();
        cancelPendingFlushVsync();
        WaylandServer.stepDesktopDamageFlush(null, 0, 0, 0);
        if (wm != null && wm.isAltTabActive()) {
            wm.cancelAltTab();
            hideAltTabOverlay();
        }
        if (wm != null && wm.dragMode() != DesktopWindowManagerLogic.DRAG_NONE) {
            wm.cancelDrag();
            hideSnapPreviewOverlay();
        }
        finishRailCanvasAction(true);
        if (railView != null) railView.cancelPendingTimers();
        if (railLogic != null) railLogic.resetAll(false);
        if (keyboard != null) keyboard.resetEscapeState();
        if (ime != null) ime.onPause();
        if (hud != null) hud.onPause();
        if (focusedWinId > 0) WaylandServer.setFocus(focusedWinId, false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            KeyboardInterceptService.registerHost(this);
            WaylandTaskController.onWindowFocused(this);
            applyImmersiveChrome();
            if (ime != null) ime.onWindowFocusGainedPost();
            if (railLogic != null && focusedWinId > 0) {
                int mask = railLogic.getActiveVirtualModMask();
                if (mask != 0) {
                    WaylandServer.setVirtualModifiers(focusedWinId, mask);
                    lastVirtModWinId = focusedWinId;
                }
            }
        } else {
            finishRailCanvasAction(true);
            if (railView != null) railView.cancelPendingTimers();
            if (railLogic != null) railLogic.onFocusLost();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveChrome();
        if (ime != null) ime.onConfigurationChanged(newConfig);
        if (railView != null) railView.clampAndPosition(false);
        if (startMenu != null && startMenu.isShowing()) startMenu.onConfigurationChanged();
    }

    @Override
    protected void onDestroy() {
        KeyboardInterceptService.unregisterHost(this);
        unregisterBackCallback();
        WaylandServer.removeWindowListener(winListener);
        cancelPendingDragVsync();
        cancelPendingFlushVsync();
        WaylandServer.stepDesktopDamageFlush(null, 0, 0, 0);
        finishRailCanvasAction(true);
        if (railView != null) {
            railView.cleanup();
            railView = null;
        }
        if (railLogic != null) railLogic.resetAll(false);
        if (ime != null) ime.onDestroy();
        if (hud != null) hud.onDestroy();
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        detachAllDesktopWindows();
        if (activeInstance == this) activeInstance = null;
        super.onDestroy();
    }

    private void releaseAndFinish() {
        detachAllDesktopWindows();
        if (!isFinishing() && !isDestroyed()) {
            try { finishAndRemoveTask(); } catch (Throwable ignored) { finish(); }
        }
    }

    private void detachAllDesktopWindows() {
        cancelPendingFlushVsync();
        WaylandServer.stepDesktopDamageFlush(null, 0, 0, 0);
        if (wm == null) return;
        List<DesktopWindowManagerLogic.WinState> list = wm.orderedWindows();
        for (int i = 0; i < list.size(); i++) {
            int wid = list.get(i).winId;
            WaylandServer.setSoftCursor(wid, false);
            WaylandServer.setFocus(wid, false);
            WaylandServer.setDesktopDeco(wid, null, 0, 0, 0, 0);
            if (surface != null) {
                WaylandServer.detachSurfaceIfMatch(wid, surface);
            } else {
                WaylandServer.detachSurface(wid);
            }
        }
        WaylandWindowRegistry.unbindAllExternalHosts(this);
        lastDecoKey.clear();
        openPopups.clear();
        popupMeta.clear();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surface = holder.getSurface();
        if (surfW > 0 && surfH > 0) syncAllWindows(true);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surface = holder.getSurface();
        surfW = width;
        surfH = height;
        updateTaskbarAndWorkArea(Math.max(0, lastImeBottomPx));
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        cancelPendingFlushVsync();
        WaylandServer.stepDesktopDamageFlush(null, 0, 0, 0);
        finishRailCanvasAction(true);
        if (railView != null) railView.cancelPendingTimers();
        if (railLogic != null) railLogic.resetAll(true);
        Surface dead = surface;
        surface = null;
        if (wm != null && dead != null) {
            List<DesktopWindowManagerLogic.WinState> list = wm.orderedWindows();
            for (int i = 0; i < list.size(); i++) {
                int wid = list.get(i).winId;
                WaylandServer.setDesktopDeco(wid, null, 0, 0, 0, 0);
                WaylandServer.detachSurfaceIfMatch(wid, dead);
            }
        }
        lastDecoKey.clear();
    }

    /* ======================== KEYBOARD & BACK ======================== */

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (ev == null) return super.dispatchKeyEvent(ev);
        if (handleDesktopKeyEvent(ev)) return true;
        return super.dispatchKeyEvent(ev);
    }

    private boolean handleDesktopKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        /* 1. Active Alt+Tab preview session: keep preview open until Alt is released (or Enter/Esc),
         *    and allow Left/Right arrows + Tab/Shift+Tab to move selection without switching yet! */
        if (wm != null && wm.isAltTabActive()) {
            if (kc == KeyEvent.KEYCODE_ALT_LEFT || kc == KeyEvent.KEYCODE_ALT_RIGHT) {
                if (action == KeyEvent.ACTION_UP) {
                    int chosen = wm.commitAltTab();
                    hideAltTabOverlay();
                    if (chosen > 0 && chosen != focusedWinId) focusWindow(chosen);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (action == KeyEvent.ACTION_DOWN) {
                    int next = wm.moveAltTabSelection(1);
                    if (next > 0) showAltTabOverlay(next);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (action == KeyEvent.ACTION_DOWN) {
                    int prev = wm.moveAltTabSelection(-1);
                    if (prev > 0) showAltTabOverlay(prev);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_TAB) {
                if (action == KeyEvent.ACTION_DOWN) {
                    int next = wm.moveAltTabSelection(ev.isShiftPressed() ? -1 : 1);
                    if (next > 0) showAltTabOverlay(next);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (action == KeyEvent.ACTION_DOWN) {
                    int chosen = wm.commitAltTab();
                    hideAltTabOverlay();
                    if (chosen > 0 && chosen != focusedWinId) focusWindow(chosen);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_ESCAPE) {
                if (action == KeyEvent.ACTION_DOWN) {
                    wm.cancelAltTab();
                    hideAltTabOverlay();
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_SHIFT_LEFT || kc == KeyEvent.KEYCODE_SHIFT_RIGHT) {
                return true;
            }
            /* Any other key cancels preview cleanly */
            if (action == KeyEvent.ACTION_DOWN) {
                wm.cancelAltTab();
                hideAltTabOverlay();
            }
        }
        if (kc == KeyEvent.KEYCODE_META_LEFT || kc == KeyEvent.KEYCODE_META_RIGHT) {
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                metaDownAlone = true;
            }
            boolean handled = keyboard != null && focusedWinId > 0 && keyboard.dispatchKeyEvent(ev);
            if (action == KeyEvent.ACTION_UP && ev.getRepeatCount() == 0 && metaDownAlone) {
                metaDownAlone = false;
                toggleStartMenu();
                return true;
            }
            if (action == KeyEvent.ACTION_UP) metaDownAlone = false;
            return handled || true;
        }
        if (action == KeyEvent.ACTION_DOWN) metaDownAlone = false;
        if (kc == KeyEvent.KEYCODE_F4 && ev.isAltPressed()
                && action == KeyEvent.ACTION_DOWN && focusedWinId > 0) {
            WaylandServer.requestClose(focusedWinId);
            return true;
        }
        if (startMenu != null && startMenu.isShowing()) {
            if (kc == KeyEvent.KEYCODE_ESCAPE && action == KeyEvent.ACTION_DOWN) {
                startMenu.dismiss();
                return true;
            }
            return false;
        }
        if (GamepadServer.dispatchKeyEvent(ev)) return true;
        return keyboard != null && focusedWinId > 0 && keyboard.dispatchKeyEvent(ev);
    }

    @Override
    public boolean isKeyInterceptHostActive() {
        return isHostAlive() && resumed && hasWindowFocus();
    }

    @Override
    public boolean isKeyInterceptModalOpen() {
        return startMenu != null && startMenu.isShowing();
    }

    @Override
    public boolean isKeyInterceptAltTabActive() {
        return wm != null && wm.isAltTabActive();
    }

    @Override
    public boolean dispatchInterceptedKeyEvent(KeyEvent ev) {
        return ev != null && handleDesktopKeyEvent(ev);
    }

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
        if (startMenu != null && startMenu.isShowing()) { startMenu.dismiss(); return; }
        if (focusedWinId > 0 && !openPopups.isEmpty() && WaylandServer.dismissPopups(focusedWinId)) return;
        long now = SystemClock.uptimeMillis();
        if (lastBackMs > 0L && (now - lastBackMs) <= DOUBLE_BACK_EXIT_MS) {
            lastBackMs = 0L;
            moveTaskToBack(true);
        } else {
            lastBackMs = now;
            Toast.makeText(this, I18n.t(S.desktop_double_back_bg), Toast.LENGTH_SHORT).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveChrome() {
        Window win = getWindow();
        if (win == null) return;
        win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            WindowInsetsController ctrl = win.getInsetsController();
            if (ctrl != null) {
                ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            win.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }

    /* ======================== WaylandWindowHost ======================== */

    @Override public boolean isHostAlive() { return !isFinishing() && !isDestroyed(); }

    @Override public void onHostTitleChanged(int winId, String title) {
        refreshWindowChrome(winId, false);
        rebuildTaskbar();
    }

    @Override public void onHostClientSizeChanged(int winId, int w, int h) {
        if (wm != null && wm.getWindow(winId) != null) {
            requestDesktopDamageFlush(5);
        }
    }

    @Override public void onHostRequestVsync(int winId) {
        if (!vsyncScheduled && isHostAlive() && surface != null && surface.isValid()) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    @Override public void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h) {
        openPopups.add(popupId);
        popupMeta.put(popupId, new int[] { winId, x, y, w, h });
    }

    @Override public void onHostPopupClose(int winId, int popupId) {
        openPopups.remove(popupId);
        popupMeta.remove(popupId);
    }

    @Override public void onHostImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {
        if (winId == focusedWinId && ime != null) ime.onImeState(state, hint, purpose, suppressAuto);
    }

    @Override public void onHostImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        if (winId == focusedWinId && ime != null) ime.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
    }

    @Override public void onHostImeCursor(int winId, int x, int y, int w, int h) {
        if (winId == focusedWinId && ime != null) ime.onImeCursor(x, y, w, h);
    }

    @Override public void onHostPointerLockChanged(int winId, boolean locked) {}

    @Override
    public void onHostWmRequest(int winId, int action, int arg0, int arg1) {
        if (wm == null || wm.getWindow(winId) == null) return;
        switch (action) {
            case WaylandServer.WM_REQ_MOVE:
                focusWindow(winId);
                wm.beginMove(winId, lastPointerPx, lastPointerPy);
                break;
            case WaylandServer.WM_REQ_RESIZE:
                focusWindow(winId);
                wm.beginResize(winId, arg0, lastPointerPx, lastPointerPy);
                break;
            case WaylandServer.WM_REQ_MAXIMIZE:
                wm.setMaximized(winId, true);
                applyWindowLayoutAndFocus(winId);
                break;
            case WaylandServer.WM_REQ_UNMAXIMIZE:
                wm.setMaximized(winId, false);
                applyWindowLayoutAndFocus(winId);
                break;
            case WaylandServer.WM_REQ_MINIMIZE:
                wm.setMinimized(winId, true);
                if (focusedWinId == winId) {
                    focusedWinId = wm.topVisibleWinId();
                    syncFocusToServer();
                }
                syncAllWindows(false);
                rebuildTaskbar();
                break;
            case WaylandServer.WM_REQ_FULLSCREEN:
                wm.setFullscreen(winId, true);
                updateTaskbarAndWorkArea(Math.max(0, lastImeBottomPx));
                break;
            case WaylandServer.WM_REQ_UNFULLSCREEN:
                wm.setFullscreen(winId, false);
                updateTaskbarAndWorkArea(Math.max(0, lastImeBottomPx));
                break;
            case WaylandServer.WM_REQ_MIN_SIZE:
                wm.setWindowSizeConstraints(winId, arg0, arg1, -1, -1);
                syncAllWindows(true);
                break;
            case WaylandServer.WM_REQ_MAX_SIZE:
                wm.setWindowSizeConstraints(winId, -1, -1, arg0, arg1);
                syncAllWindows(true);
                break;
            default:
                break;
        }
    }

    @Override
    public void onHostReattachSurface(int winId) {
        if (isHostAlive() && !yieldedForProjection) syncAllWindows(true);
    }

    /* ======================== WaylandImeHost & WaylandKeyHost ======================== */

    @Override public Activity getHostActivity() { return this; }
    @Override public int getImeWinId() { return focusedWinId; }
    @Override public View getImeTargetView() { return sv; }
    @Override public View getImeRootView() { return root; }
    @Override public void sendSyntheticKey(int evdev, boolean shift) {
        if (keyboard != null) keyboard.sendSyntheticKey(evdev, shift);
    }
    @Override public boolean hasOpenPopups() { return !openPopups.isEmpty(); }
    @Override public float getImeCursorDensity() { return desktopScale120() / 120f; }
    @Override public void onImeButtonStateChanged(boolean suggestShow, boolean active,
                                                  boolean imeEnabled, boolean autoDisabled) {
        if (kbdBtn == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0xFF2563EB : 0xFF1E293B);
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), active ? 0xFF93C5FD : 0xFF334155);
        kbdBtn.setBackground(bg);
        kbdBtn.setTextColor(active ? 0xFFFFFFFF : 0xFFCBD5E1);
    }
    @Override public String getHwKbdMode() { return PrefsStore.getLocalHwKbdMode(this); }
    @Override public int getActiveVirtualModMask() { return railLogic != null ? railLogic.getActiveVirtualModMask() : 0; }

    @Override public int getKeyWinId() { return focusedWinId; }
    @Override public boolean isImeTextEditor() { return ime != null && ime.isTextEditor(); }
    @Override public boolean isWaylandImeEnabled() { return ime != null && ime.isWaylandImeEnabled(); }
    @Override public void commitImeKeyChars(String text) { if (ime != null) ime.commitKeyChars(text); }
    @Override public boolean isPointerLockedOrCaptured() { return false; }
    @Override public void onEscapePointerConstraint(long timeMs) {
        if (focusedWinId > 0) WaylandServer.unlockPointer(focusedWinId);
    }
    @Override public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) { return false; }

    @Override
    public boolean onExternalAltTab(boolean reverse) {
        if (wm == null) return false;
        int next = wm.beginOrStepAltTab(focusedWinId, reverse);
        if (next > 0) {
            if (wm.altTabSnapshot().size() >= 2) {
                /* Hold preview open until Alt is released (or Enter/tap); do NOT switch away yet. */
                showAltTabOverlay(next);
            } else if (next != focusedWinId) {
                focusWindow(next);
            }
            return true;
        }
        return false;
    }

    private void showAltTabOverlay(int selectedWinId) {
        if (altTabOverlay == null || wm == null) return;
        List<Integer> order = wm.altTabSnapshot();
        if (order.size() < 2) {
            hideAltTabOverlay();
            return;
        }
        altTabOverlay.removeAllViews();
        int maxShown = Math.min(order.size(), 8);
        for (int i = 0; i < maxShown; i++) {
            final int wid = order.get(i);
            boolean sel = (wid == selectedWinId);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            GradientDrawable cbg = new GradientDrawable();
            cbg.setColor(sel ? 0xFF2563EB : 0xFF1E293B);
            cbg.setCornerRadius(dp(10));
            cbg.setStroke(dp(sel ? 2 : 1), sel ? 0xFF93C5FD : 0x33FFFFFF);
            card.setBackground(cbg);
            card.setClickable(true);
            card.setFocusable(false);
            card.setOnClickListener(v -> {
                if (wm != null) wm.resetAltTab();
                hideAltTabOverlay();
                focusWindow(wid);
            });

            Bitmap icon = WaylandWindowRegistry.getWindowIcon(wid);
            if (icon != null && !icon.isRecycled()) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(icon);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(26), dp(26));
                ilp.bottomMargin = dp(6);
                card.addView(iv, ilp);
            }

            TextView tv = new TextView(this);
            String t = WaylandServer.windowTitle(wid);
            tv.setText(t != null && !t.isEmpty() ? t : ("Linux #" + wid));
            tv.setTextColor(sel ? 0xFFFFFFFF : 0xFFCBD5E1);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(dp(112));
            tv.setGravity(Gravity.CENTER);
            card.addView(tv);

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.leftMargin = dp(8);
            altTabOverlay.addView(card, clp);
        }
        altTabOverlay.setVisibility(View.VISIBLE);
    }

    private void hideAltTabOverlay() {
        if (altTabOverlay != null) {
            altTabOverlay.setVisibility(View.GONE);
        }
    }
}
