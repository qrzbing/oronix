package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * Lazy, zero-overhead-when-disabled Debug Overlay controller for WaylandActivity,
 * WaylandDesktopActivity, and DesktopHostActivity.
 *
 * Hosts three independently toggleable debug modules:
 *   1. Render Path & FPS telemetry capsule (polled via HudPoller only while enabled);
 *   2. IME State Inspector readout inside the same touch-passthrough capsule (reactive, zero polling);
 *   3. Full-surface translucent IME Cursor & Bounds visual overlay ({@link ImeDebugOverlayView}).
 */
public final class WaylandHudController {
    private static final float ALPHA_IDLE = 0.62f;
    private static final float ALPHA_ACTIVE = 0.92f;

    public interface Host {
        Activity getHostActivity();
        FrameLayout getHudRoot();
        int getHudWinId();
        int dp(int v);
        default int getCutoutTop() { return 0; }
        default int getCutoutLeft() { return 0; }
        default int getCutoutRight() { return 0; }
        default ImePolicyLogic.ImeDebugSnapshot queryImeDebugSnapshot() { return null; }
    }

    private static final class PassthroughCapsule extends LinearLayout {
        PassthroughCapsule(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            return false;
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent ev) {
            return false;
        }

        @Override
        public boolean dispatchDragEvent(DragEvent event) {
            return false;
        }
    }

    private final Host host;
    private final HudPoller poller;

    private PassthroughCapsule capsule;
    private LinearLayout renderRow;
    private GradientDrawable dotBg;
    private TextView labelView;
    private View dividerView;
    private TextView imeStateView;
    private ImeDebugOverlayView imeOverlayView;
    private ImePolicyLogic.ImeDebugSnapshot lastImeSnapshot;

    private boolean resumed = false;
    private int lastTrackedWinId = 0;

    public WaylandHudController(WaylandActivity act) {
        this(new Host() {
            @Override public Activity getHostActivity() { return act; }
            @Override public FrameLayout getHudRoot() { return act.root; }
            @Override public int getHudWinId() { return act.winId; }
            @Override public int dp(int v) { return act.dp(v); }
            @Override public int getCutoutTop() { return act.viewport.getRawCutoutTop(); }
            @Override public int getCutoutLeft() { return act.viewport.getRawCutoutLeft(); }
            @Override public int getCutoutRight() { return act.viewport.getRawCutoutRight(); }
            @Override public ImePolicyLogic.ImeDebugSnapshot queryImeDebugSnapshot() {
                return (BuildFlags.DEBUG && act.ime != null) ? act.ime.buildDebugSnapshot() : null;
            }
        });
    }

    public WaylandHudController(Host host) {
        this.host = host;
        this.poller = new HudPoller(new HudPoller.Host() {
            @Override public View getScheduleView() { return host.getHudRoot(); }
            @Override public int getHudWinId() { return host.getHudWinId(); }
            @Override public boolean canPollHud() {
                Activity a = host.getHostActivity();
                return resumed && host.getHudWinId() > 0 && a != null && !a.isFinishing() && !a.isDestroyed()
                    && capsule != null && labelView != null && dotBg != null
                    && renderRow != null && renderRow.getVisibility() == View.VISIBLE;
            }
            @Override public void onHudTextChanged(String text) {
                if (labelView != null) labelView.setText(text);
            }
            @Override public void onHudToneChanged(int tone, int dotColor) {
                if (dotBg != null) dotBg.setColor(dotColor);
            }
            @Override public void onHudIdleChanged(boolean idle) {
                if (capsule != null) {
                    boolean imeHudOn = imeStateView != null && imeStateView.getVisibility() == View.VISIBLE;
                    capsule.setAlpha((idle && !imeHudOn) ? ALPHA_IDLE : ALPHA_ACTIVE);
                }
            }
        });
    }

    public void onResume() {
        resumed = true;
        syncSettings();
    }

    public void onPause() {
        resumed = false;
        poller.stop(false);
    }

    public void onDestroy() {
        resumed = false;
        poller.stop(false);
    }

    public void onActiveWindowChanged() {
        int wid = host.getHudWinId();
        boolean winChanged = wid != lastTrackedWinId;
        lastTrackedWinId = wid;
        syncSettings(winChanged);
    }

    public void syncSettings() {
        syncSettings(false);
    }

    public void updateImeDebugSnapshot(ImePolicyLogic.ImeDebugSnapshot snap) {
        if (!BuildFlags.DEBUG) return;
        lastImeSnapshot = snap;
        Activity act = host.getHostActivity();
        if (!resumed || act == null || act.isFinishing() || act.isDestroyed()) return;
        if (imeStateView != null && imeStateView.getVisibility() == View.VISIBLE) {
            int imeMask = PrefsStore.getDebugImeHudMask(act);
            imeStateView.setText(snap != null ? snap.formatHudText(imeMask) : "IME NONE");
        }
        if (imeOverlayView != null && imeOverlayView.getVisibility() == View.VISIBLE) {
            imeOverlayView.setSnapshot(snap);
        }
    }

    private void syncSettings(boolean resetTracker) {
        Activity act = host.getHostActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            poller.stop(false);
            return;
        }
        int wid = host.getHudWinId();
        boolean wantRender = PrefsStore.isHudEnabled(act) && wid > 0;
        int imeMask = BuildFlags.DEBUG ? PrefsStore.getDebugImeHudMask(act) : 0;
        boolean wantImeHud = imeMask != 0;
        boolean wantImeOverlay = BuildFlags.DEBUG && PrefsStore.isDebugImeOverlayEnabled(act);
        boolean wantCapsule = wantRender || wantImeHud;

        if (!wantRender) {
            poller.stop(true);
        }
        if (!wantCapsule && capsule != null && capsule.getVisibility() != View.GONE) {
            capsule.setVisibility(View.GONE);
        }
        if (BuildFlags.DEBUG && !wantImeOverlay && imeOverlayView != null && imeOverlayView.getVisibility() != View.GONE) {
            imeOverlayView.setVisibility(View.GONE);
        }
        if (!wantCapsule && !wantImeOverlay) {
            return;
        }
        if (!resumed) {
            if (capsule != null) updateInsets();
            return;
        }
        if (host.getHudRoot() == null) return;

        if (BuildFlags.DEBUG && wantImeOverlay) {
            ensureImeOverlayView();
            if (imeOverlayView != null && imeOverlayView.getVisibility() != View.VISIBLE) {
                imeOverlayView.setVisibility(View.VISIBLE);
            }
        }
        if (wantCapsule) {
            ensureCapsuleViews();
            if (renderRow != null) renderRow.setVisibility(wantRender ? View.VISIBLE : View.GONE);
            if (BuildFlags.DEBUG) {
                if (dividerView != null) dividerView.setVisibility((wantRender && wantImeHud) ? View.VISIBLE : View.GONE);
                if (imeStateView != null) imeStateView.setVisibility(wantImeHud ? View.VISIBLE : View.GONE);
            }
            updateCapsuleCorners(wantImeHud);
            updateInsets();
            if (capsule != null) {
                if (capsule.getVisibility() != View.VISIBLE) {
                    capsule.setVisibility(View.VISIBLE);
                }
                if (wantImeHud) capsule.setAlpha(ALPHA_ACTIVE);
            }
        }

        if (BuildFlags.DEBUG && (wantImeHud || wantImeOverlay)) {
            ImePolicyLogic.ImeDebugSnapshot snap = host.queryImeDebugSnapshot();
            if (snap != null) lastImeSnapshot = snap;
            if (imeStateView != null && wantImeHud) {
                imeStateView.setText(lastImeSnapshot != null ? lastImeSnapshot.formatHudText(imeMask) : "IME NONE");
            }
            if (imeOverlayView != null && wantImeOverlay) {
                imeOverlayView.setSnapshot(lastImeSnapshot);
            }
        }

        lastTrackedWinId = wid;
        if (wantRender) {
            poller.start(resetTracker);
        }
    }

    public void updateInsets() {
        FrameLayout root = host.getHudRoot();
        Activity act = host.getHostActivity();
        if (capsule == null || root == null || act == null) return;
        ViewGroup.LayoutParams raw = capsule.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        String pos = PrefsStore.getHudPosition(act);
        int wantGravity = Gravity.TOP | (HudLogic.POS_TOP_START.equals(pos) ? Gravity.START : Gravity.END);
        int base = host.dp(8);
        int extraTop = Math.max(0, host.getCutoutTop() - root.getPaddingTop());
        int extraLeft = Math.max(0, host.getCutoutLeft() - root.getPaddingLeft());
        int extraRight = Math.max(0, host.getCutoutRight() - root.getPaddingRight());
        int wantTop = base + extraTop;
        int wantLeft = base + extraLeft;
        int wantRight = base + extraRight;
        if (lp.gravity != wantGravity || lp.topMargin != wantTop
                || lp.leftMargin != wantLeft || lp.rightMargin != wantRight) {
            lp.gravity = wantGravity;
            lp.topMargin = wantTop;
            lp.leftMargin = wantLeft;
            lp.rightMargin = wantRight;
            lp.bottomMargin = 0;
            capsule.setLayoutParams(lp);
        }
    }

    private void updateCapsuleCorners(boolean multiLine) {
        if (capsule == null || !(capsule.getBackground() instanceof GradientDrawable)) return;
        GradientDrawable bg = (GradientDrawable) capsule.getBackground();
        bg.setCornerRadius(host.dp(multiLine ? 10 : 999));
    }

    private void ensureImeOverlayView() {
        if (!BuildFlags.DEBUG) return;
        FrameLayout root = host.getHudRoot();
        Activity act = host.getHostActivity();
        if (imeOverlayView != null || root == null || act == null) return;
        ImeDebugOverlayView ov = new ImeDebugOverlayView(act);
        ov.setElevation(host.dp(11));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(ov, lp);
        imeOverlayView = ov;
    }

    private void ensureCapsuleViews() {
        FrameLayout root = host.getHudRoot();
        Activity act = host.getHostActivity();
        if (capsule != null || root == null || act == null) return;
        PassthroughCapsule cap = new PassthroughCapsule(act);
        cap.setOrientation(LinearLayout.VERTICAL);
        cap.setClickable(false);
        cap.setLongClickable(false);
        cap.setFocusable(false);
        cap.setFocusableInTouchMode(false);
        cap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        cap.setElevation(host.dp(12));
        cap.setAlpha(ALPHA_IDLE);
        cap.setPadding(host.dp(8), host.dp(4), host.dp(8), host.dp(4));

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xCC111419);
        pillBg.setStroke(host.dp(1), 0x33FFFFFF);
        pillBg.setCornerRadius(host.dp(999));
        cap.setBackground(pillBg);

        LinearLayout rRow = new LinearLayout(act);
        rRow.setOrientation(LinearLayout.HORIZONTAL);
        rRow.setGravity(Gravity.CENTER_VERTICAL);
        rRow.setClickable(false);
        rRow.setFocusable(false);

        GradientDrawable dBg = new GradientDrawable();
        dBg.setShape(GradientDrawable.OVAL);
        dBg.setColor(HudPoller.COLOR_DOT_SHM);
        View dot = new View(act);
        dot.setBackground(dBg);
        dot.setClickable(false);
        dot.setFocusable(false);
        int dotSz = host.dp(6);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dotSz, dotSz);
        dlp.setMarginEnd(host.dp(6));
        rRow.addView(dot, dlp);

        TextView tv = new TextView(act);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFFF3F4F6);
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setClickable(false);
        tv.setFocusable(false);
        rRow.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        cap.addView(rRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View div = null;
        TextView imeTv = null;
        if (BuildFlags.DEBUG) {
            div = new View(act);
            div.setBackgroundColor(0x28FFFFFF);
            div.setVisibility(View.GONE);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, host.dp(1)));
            divLp.topMargin = host.dp(3);
            divLp.bottomMargin = host.dp(3);
            cap.addView(div, divLp);

            imeTv = new TextView(act);
            imeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            imeTv.setTypeface(Typeface.MONOSPACE);
            imeTv.setTextColor(0xFF93C5FD);
            imeTv.setIncludeFontPadding(false);
            imeTv.setLineSpacing(host.dp(1), 1f);
            imeTv.setClickable(false);
            imeTv.setFocusable(false);
            imeTv.setVisibility(View.GONE);
            cap.addView(imeTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.END);
        int base = host.dp(8);
        lp.setMargins(base, base, base, 0);
        root.addView(cap, lp);

        capsule = cap;
        renderRow = rRow;
        dotBg = dBg;
        labelView = tv;
        dividerView = div;
        imeStateView = imeTv;
    }
}
