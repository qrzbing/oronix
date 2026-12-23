package today.honkai.oronix.display;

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
import today.honkai.oronix.core.PrefsStore;

/**
 * Lazy, zero-overhead-when-disabled real-time GPU/FPS overlay for WaylandActivity.
 * Allocates zero views, schedules zero timers, and invokes zero JNI while disabled.
 */
final class WaylandHudController {
    private static final float ALPHA_IDLE = 0.62f;
    private static final float ALPHA_ACTIVE = 0.92f;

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

    private final WaylandActivity act;
    private final HudPoller poller;

    private PassthroughCapsule capsule;
    private GradientDrawable dotBg;
    private TextView labelView;
    private boolean resumed = false;

    WaylandHudController(WaylandActivity act) {
        this.act = act;
        this.poller = new HudPoller(new HudPoller.Host() {
            @Override public View getScheduleView() { return act.root; }
            @Override public int getHudWinId() { return act.winId; }
            @Override public boolean canPollHud() {
                return resumed && act.winId > 0 && !act.isFinishing() && !act.isDestroyed()
                    && capsule != null && labelView != null && dotBg != null;
            }
            @Override public void onHudTextChanged(String text) {
                if (labelView != null) labelView.setText(text);
            }
            @Override public void onHudToneChanged(int tone, int dotColor) {
                if (dotBg != null) dotBg.setColor(dotColor);
            }
            @Override public void onHudIdleChanged(boolean idle) {
                if (capsule != null) capsule.setAlpha(idle ? ALPHA_IDLE : ALPHA_ACTIVE);
            }
        });
    }

    void onResume() {
        resumed = true;
        syncSettings();
    }

    void onPause() {
        resumed = false;
        poller.stop(false);
    }

    void onDestroy() {
        resumed = false;
        poller.stop(false);
    }

    void syncSettings() {
        if (act.isFinishing() || act.isDestroyed()) {
            poller.stop(false);
            return;
        }
        boolean enabled = PrefsStore.isHudEnabled(act) && act.winId > 0;
        if (!enabled) {
            poller.stop(true);
            if (capsule != null && capsule.getVisibility() != View.GONE) {
                capsule.setVisibility(View.GONE);
            }
            return;
        }
        if (!resumed) {
            if (capsule != null) updateInsets();
            return;
        }
        if (act.root == null) return;
        ensureViews();
        updateInsets();
        if (capsule.getVisibility() != View.VISIBLE) {
            capsule.setVisibility(View.VISIBLE);
        }
        poller.start(false);
    }

    void updateInsets() {
        if (capsule == null || act.root == null) return;
        ViewGroup.LayoutParams raw = capsule.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        String pos = PrefsStore.getHudPosition(act);
        int wantGravity = Gravity.TOP | (HudLogic.POS_TOP_START.equals(pos) ? Gravity.START : Gravity.END);
        int base = act.dp(8);
        int extraTop = Math.max(0, act.viewport.getRawCutoutTop() - act.root.getPaddingTop());
        int extraLeft = Math.max(0, act.viewport.getRawCutoutLeft() - act.root.getPaddingLeft());
        int extraRight = Math.max(0, act.viewport.getRawCutoutRight() - act.root.getPaddingRight());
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

    private void ensureViews() {
        if (capsule != null || act.root == null) return;
        PassthroughCapsule cap = new PassthroughCapsule(act);
        cap.setOrientation(LinearLayout.HORIZONTAL);
        cap.setGravity(Gravity.CENTER_VERTICAL);
        cap.setClickable(false);
        cap.setLongClickable(false);
        cap.setFocusable(false);
        cap.setFocusableInTouchMode(false);
        cap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        cap.setElevation(act.dp(3));
        cap.setAlpha(ALPHA_IDLE);
        cap.setPadding(act.dp(8), act.dp(4), act.dp(8), act.dp(4));

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xCC111419);
        pillBg.setStroke(act.dp(1), 0x33FFFFFF);
        pillBg.setCornerRadius(act.dp(999));
        cap.setBackground(pillBg);

        GradientDrawable dBg = new GradientDrawable();
        dBg.setShape(GradientDrawable.OVAL);
        dBg.setColor(HudPoller.COLOR_DOT_SHM);
        View dot = new View(act);
        dot.setBackground(dBg);
        dot.setClickable(false);
        dot.setFocusable(false);
        int dotSz = act.dp(6);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dotSz, dotSz);
        dlp.setMarginEnd(act.dp(6));
        cap.addView(dot, dlp);

        TextView tv = new TextView(act);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFFF3F4F6);
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setClickable(false);
        tv.setFocusable(false);
        cap.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.END);
        int base = act.dp(8);
        lp.setMargins(base, base, base, 0);
        act.root.addView(cap, lp);

        capsule = cap;
        dotBg = dBg;
        labelView = tv;
    }
}
