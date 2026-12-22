package today.honkai.oronix;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Secondary-display Presentation anchored to TouchpadControllerActivity (no overlay permission).
 * Hosts an always-visible warm SurfaceView for flicker-free window switching, lazy API 26-28
 * child SurfaceView popups and FallbackCursorView, and a solid-black idle overlay.
 */
final class WaylandPresentation extends Presentation implements SurfaceHolder.Callback {
    private static final String DEFAULT_IDLE_TITLE = "Oronix External Display";
    private static final String DEFAULT_IDLE_SUB = "Open or switch to a Linux app from your phone.";

    private static final class LegacyPopupEntry {
        final SurfaceView sv;
        boolean closed;

        LegacyPopupEntry(SurfaceView sv) {
            this.sv = sv;
        }
    }

    private final ExternalDisplayController host;
    private final float[] fallbackCursorXY = new float[2];
    private final SparseArray<LegacyPopupEntry> legacyPopups = new SparseArray<>();

    private FrameLayout root;
    private SurfaceView sv;
    private FrameLayout legacyPopupHost;
    private FallbackCursorView fallbackCursorOverlay;
    private LinearLayout idleOverlay;
    private TextView idleTitleView;
    private TextView idleSubView;
    private TextView idleBadgeView;

    private String idleTitleText = DEFAULT_IDLE_TITLE;
    private String idleSubText = DEFAULT_IDLE_SUB;
    private String idleBadgeText = "";
    private boolean idleVisible = true;

    private Surface currentSurface;
    private int surfaceWidth = 0;
    private int surfaceHeight = 0;
    private int boundWinId = 0;
    private long attachedSurfaceGen = 0L;
    private float targetRefreshHz = DesktopLogic.DEFAULT_REFRESH_HZ;
    private float appliedSurfaceHz = 0f;
    private boolean dismissing = false;

    WaylandPresentation(Context outerContext, Display display, ExternalDisplayController host) {
        super(outerContext, display, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.host = host;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        Window win = getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
            applyPreferredDisplayMode(win);
            prepareWindowChrome(win);
        }

        Context ctx = getContext();
        root = new FrameLayout(ctx);
        root.setBackgroundColor(Color.BLACK);

        /* Always-visible warm SurfaceView avoids surface teardown/recreation flicker across switches. */
        sv = new SurfaceView(ctx);
        sv.setZOrderOnTop(false);
        sv.setFocusable(false);
        sv.setClickable(false);
        sv.getHolder().addCallback(this);
        root.addView(sv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        idleOverlay = buildIdleOverlay(ctx);
        idleOverlay.setVisibility(idleVisible ? View.VISIBLE : View.GONE);
        root.addView(idleOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        if (win != null) {
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        applyImmersiveChrome();
    }

    private int dp(int v) {
        float d = ExternalDisplayLogic.sanitizeExternalDensity(
            getContext().getResources().getDisplayMetrics().density);
        return Math.max(1, Math.round(v * d));
    }

    private LinearLayout buildIdleOverlay(Context ctx) {
        LinearLayout overlay = new LinearLayout(ctx);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(Color.BLACK);
        overlay.setPadding(dp(40), dp(32), dp(40), dp(32));
        overlay.setClickable(false);
        overlay.setFocusable(false);

        idleTitleView = new TextView(ctx);
        idleTitleView.setText(idleTitleText);
        idleTitleView.setTextColor(0xFFF8FAFC);
        idleTitleView.setTextSize(26f);
        idleTitleView.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        idleTitleView.setGravity(Gravity.CENTER);
        overlay.addView(idleTitleView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        idleSubView = new TextView(ctx);
        idleSubView.setText(idleSubText);
        idleSubView.setTextColor(0xFF94A3B8);
        idleSubView.setTextSize(15f);
        idleSubView.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL);
        idleSubView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(10);
        overlay.addView(idleSubView, subLp);

        idleBadgeView = new TextView(ctx);
        idleBadgeView.setText(idleBadgeText);
        idleBadgeView.setTextColor(0xFFCBD5E1);
        idleBadgeView.setTextSize(13f);
        idleBadgeView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        idleBadgeView.setGravity(Gravity.CENTER);
        idleBadgeView.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFF1E293B);
        pill.setCornerRadius(dp(999));
        pill.setStroke(dp(1), 0xFF334155);
        idleBadgeView.setBackground(pill);
        idleBadgeView.setVisibility(idleBadgeText.isEmpty() ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.topMargin = dp(20);
        overlay.addView(idleBadgeView, badgeLp);

        return overlay;
    }

    @SuppressWarnings("deprecation")
    private void prepareWindowChrome(Window win) {
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams lp = win.getAttributes();
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                win.setAttributes(lp);
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = win.getAttributes();
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                win.setAttributes(lp);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveChrome() {
        Window win = getWindow();
        if (win == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = win.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            }
        } else {
            View decor = win.getDecorView();
            if (decor != null) {
                decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
        }
    }

    private float applyPreferredDisplayMode(Window win) {
        Display d = getDisplay();
        DesktopLogic.DisplayRefreshChoice choice = WaylandServer.queryDisplayRefresh(d);
        targetRefreshHz = choice.refreshHz;
        if (win != null) {
            WindowManager.LayoutParams lp = win.getAttributes();
            boolean changed = false;
            if (lp.preferredDisplayModeId != choice.modeId) {
                lp.preferredDisplayModeId = choice.modeId;
                changed = true;
            }
            if (choice.refreshHz > 0f && Math.abs(lp.preferredRefreshRate - choice.refreshHz) > 0.5f) {
                lp.preferredRefreshRate = choice.refreshHz;
                changed = true;
            }
            if (changed) {
                try { win.setAttributes(lp); } catch (Throwable ignored) {}
            }
        }
        return targetRefreshHz;
    }

    private void applySurfaceFrameRate(Surface s, float hz, boolean force) {
        if (s == null || !s.isValid() || hz <= 0f) return;
        if (!force && Math.abs(appliedSurfaceHz - hz) <= 0.5f) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
                appliedSurfaceHz = hz;
            } else if (Build.VERSION.SDK_INT >= 30) {
                s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                appliedSurfaceHz = hz;
            }
        } catch (Throwable ignored) {}
    }

    float refreshDisplayRate() {
        float hz = applyPreferredDisplayMode(getWindow());
        if (currentSurface != null && currentSurface.isValid()) {
            applySurfaceFrameRate(currentSurface, hz, false);
        }
        return hz;
    }

    float getTargetRefreshHz() { return targetRefreshHz; }

    void setIdleLabels(String title, String sub) {
        if (title != null && !title.isEmpty()) idleTitleText = title;
        if (sub != null && !sub.isEmpty()) idleSubText = sub;
        if (idleTitleView != null) idleTitleView.setText(idleTitleText);
        if (idleSubView != null) idleSubView.setText(idleSubText);
    }

    void setIdleBadge(String badge) {
        idleBadgeText = badge != null ? badge : "";
        if (idleBadgeView != null) {
            idleBadgeView.setText(idleBadgeText);
            idleBadgeView.setVisibility(idleBadgeText.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    void setIdleVisible(boolean idle) {
        idleVisible = idle;
        if (idleOverlay != null) {
            idleOverlay.setVisibility(idle ? View.VISIBLE : View.GONE);
        }
        if (idle && fallbackCursorOverlay != null) {
            fallbackCursorOverlay.hide();
        }
    }

    void setBoundSurfaceState(int winId, long surfaceGen) {
        boundWinId = Math.max(0, winId);
        attachedSurfaceGen = Math.max(0L, surfaceGen);
    }

    int getBoundWinId() { return boundWinId; }
    long getAttachedSurfaceGen() { return attachedSurfaceGen; }

    Surface getCurrentSurface() {
        return (currentSurface != null && currentSurface.isValid() && surfaceWidth > 0 && surfaceHeight > 0)
            ? currentSurface : null;
    }

    int getSurfaceWidth() { return surfaceWidth; }
    int getSurfaceHeight() { return surfaceHeight; }

    boolean showSafe() {
        if (dismissing) return false;
        Display d = getDisplay();
        if (d == null || !d.isValid()) return false;
        try {
            show();
            applyImmersiveChrome();
            return isShowing();
        } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException | IllegalStateException e) {
            Log.w(WaylandServer.TAG, "WaylandPresentation.showSafe failed: " + e);
            return false;
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "WaylandPresentation.showSafe unexpected error: " + t);
            return false;
        }
    }

    void dismissSafe() {
        dismissing = true;
        clearLegacyPopups();
        if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
        try {
            if (isShowing()) dismiss();
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDisplayRemoved() {
        super.onDisplayRemoved();
        clearLegacyPopups();
        if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
        if (host != null) host.onPresentationDisplayRemoved(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        clearLegacyPopups();
        if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
        int oldWin = boundWinId;
        long oldGen = attachedSurfaceGen;
        Surface oldSurf = currentSurface;
        boundWinId = 0;
        attachedSurfaceGen = 0L;
        currentSurface = null;
        surfaceWidth = 0;
        surfaceHeight = 0;
        appliedSurfaceHz = 0f;
        if (oldWin > 0 && host != null) {
            host.onPresentationSurfaceDestroyed(this, oldWin, oldGen, oldSurf);
        }
        if (!dismissing && host != null) {
            host.onPresentationStopped(this);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (dismissing || holder == null || width <= 0 || height <= 0) return;
        Surface s = holder.getSurface();
        if (s == null || !s.isValid()) return;
        currentSurface = s;
        surfaceWidth = width;
        surfaceHeight = height;
        applyPreferredDisplayMode(getWindow());
        applySurfaceFrameRate(s, targetRefreshHz, true);
        if (host != null) {
            host.onPresentationSurfaceChanged(this, s, width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Surface s = holder != null ? holder.getSurface() : currentSurface;
        int oldWin = boundWinId;
        long oldGen = attachedSurfaceGen;
        boundWinId = 0;
        attachedSurfaceGen = 0L;
        currentSurface = null;
        surfaceWidth = 0;
        surfaceHeight = 0;
        appliedSurfaceHz = 0f;
        clearLegacyPopups();
        if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
        if (host != null) {
            host.onPresentationSurfaceDestroyed(this, oldWin, oldGen, s);
        }
    }

    /* --- Lazy API 26-28 fallback cursor & child-SurfaceView popups --- */

    void updateFallbackCursorOverlay() {
        if (WaylandServer.hasSurfaceControl()) {
            if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
            return;
        }
        int winId = boundWinId;
        if (dismissing || winId <= 0 || idleVisible || root == null || sv == null || !isShowing()) {
            if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
            return;
        }
        boolean visible = WaylandServer.getSoftCursorPos(winId, fallbackCursorXY);
        if (!visible || fallbackCursorXY[0] < 0f || fallbackCursorXY[1] < 0f) {
            if (fallbackCursorOverlay != null) fallbackCursorOverlay.hide();
            return;
        }
        if (fallbackCursorOverlay == null) {
            fallbackCursorOverlay = new FallbackCursorView(getContext(), sv);
            int idx = idleOverlay != null ? root.indexOfChild(idleOverlay) : root.getChildCount();
            if (idx < 0) idx = root.getChildCount();
            root.addView(fallbackCursorOverlay, idx, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        fallbackCursorOverlay.update(fallbackCursorXY[0], fallbackCursorXY[1]);
    }

    private FrameLayout ensureLegacyPopupHost() {
        if (legacyPopupHost == null && root != null) {
            legacyPopupHost = new FrameLayout(getContext());
            legacyPopupHost.setBackgroundColor(Color.TRANSPARENT);
            legacyPopupHost.setClickable(false);
            legacyPopupHost.setFocusable(false);
            int idx = fallbackCursorOverlay != null ? root.indexOfChild(fallbackCursorOverlay)
                : (idleOverlay != null ? root.indexOfChild(idleOverlay) : root.getChildCount());
            if (idx < 0) idx = root.getChildCount();
            root.addView(legacyPopupHost, idx, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return legacyPopupHost;
    }

    void openLegacyPopup(int popupId, int x, int y, int w, int h) {
        if (WaylandServer.hasSurfaceControl() || dismissing || root == null) return;
        closeLegacyPopup(popupId);
        FrameLayout popupHost = ensureLegacyPopupHost();
        if (popupHost == null) return;

        SurfaceView psv = new SurfaceView(getContext());
        psv.setZOrderMediaOverlay(true);
        psv.setFocusable(false);
        psv.setClickable(false);
        psv.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        LegacyPopupEntry entry = new LegacyPopupEntry(psv);
        psv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {}
            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (!entry.closed && !dismissing && width > 0 && height > 0) {
                    WaylandServer.attachPopupSurface(popupId, holder.getSurface(), width, height);
                }
            }
            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                WaylandServer.detachPopupSurface(popupId);
            }
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            Math.max(1, w), Math.max(1, h), Gravity.TOP | Gravity.START);
        lp.leftMargin = x;
        lp.topMargin = y;
        legacyPopups.put(popupId, entry);
        popupHost.addView(psv, lp);
    }

    void updateLegacyPopup(int popupId, int x, int y, int w, int h) {
        if (WaylandServer.hasSurfaceControl()) return;
        LegacyPopupEntry entry = legacyPopups.get(popupId);
        if (entry == null || entry.closed) return;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            Math.max(1, w), Math.max(1, h), Gravity.TOP | Gravity.START);
        lp.leftMargin = x;
        lp.topMargin = y;
        entry.sv.setLayoutParams(lp);
    }

    void raiseLegacyPopup(int popupId) {
        if (WaylandServer.hasSurfaceControl()) return;
        LegacyPopupEntry entry = legacyPopups.get(popupId);
        if (entry == null || entry.closed) return;
        entry.sv.bringToFront();
        if (legacyPopupHost != null) legacyPopupHost.invalidate();
    }

    void closeLegacyPopup(int popupId) {
        LegacyPopupEntry entry = legacyPopups.get(popupId);
        if (entry == null) return;
        entry.closed = true;
        legacyPopups.remove(popupId);
        WaylandServer.detachPopupSurface(popupId);
        if (legacyPopupHost != null) {
            legacyPopupHost.removeView(entry.sv);
        }
    }

    void clearLegacyPopups() {
        for (int i = legacyPopups.size() - 1; i >= 0; i--) {
            int popupId = legacyPopups.keyAt(i);
            LegacyPopupEntry entry = legacyPopups.valueAt(i);
            if (entry != null) {
                entry.closed = true;
                WaylandServer.detachPopupSurface(popupId);
                if (legacyPopupHost != null) legacyPopupHost.removeView(entry.sv);
            }
        }
        legacyPopups.clear();
    }
}
