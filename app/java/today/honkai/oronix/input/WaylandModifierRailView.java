package today.honkai.oronix.input;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.WaylandActivity;

/**
 * Collapsible floating edge modifier & MMB rail for WaylandActivity and WaylandDesktopActivity.
 * Strictly non-focusable so it never steals focus or IME from WaylandView/DesktopSurfaceView,
 * supports multi-touch motion splitting for simultaneous rail-hold + canvas drag,
 * delegates slot/instant button touch & palm filtering to ModifierBarTouchBinder,
 * and reports its gesture-exclusion rect.
 */
public final class WaylandModifierRailView extends FrameLayout {
    public interface Host {
        Activity getHostActivity();
        FrameLayout getRailRoot();
        int dp(int v);
        default void setRailGestureExclusionRect(Rect rect) {}
        default boolean supportsTrackpadToggle() { return true; }
    }

    interface StylusNearProbe extends ModifierBarTouchBinder.StylusNearProbe {}

    private static final int RAIL_SLOT_COUNT = 4; /* Compact phone rail: Ctrl / Shift / Alt / MMB */

    private static final int COLOR_BG_PILL = 0x991C1F26;
    private static final int COLOR_BG_STRIP = 0xCC181B22;
    private static final int COLOR_BG_UNLOCK = 0xB31C1F26;
    private static final int COLOR_STROKE_IDLE = 0x4DFFFFFF;
    private static final int COLOR_BTN_OFF = 0x33FFFFFF;
    private static final int COLOR_BTN_PRESSED = 0x66FFFFFF;
    private static final int COLOR_DOT_ONESHOT = 0xFF60A5FA;
    private static final int COLOR_DOT_LOCKED = 0xFFFBBF24;
    private static final int COLOR_BTN_PAD_ON = 0xCC0D9488;
    private static final int COLOR_STROKE_PAD_ON = 0xCC5EEAD4;
    private static final int COLOR_STROKE_PILL_PAD = 0x995EEAD4;
    private static final int COLOR_BTN_EXT = 0x992563EB;
    private static final int COLOR_STROKE_EXT = 0xCC93C5FD;

    private final Host host;
    private final Activity act;
    private final ModifierRailLogic logic;
    private final ModifierBarTouchBinder binder;
    private final int dragSlopSq;

    private final LinearLayout collapsedPill;
    private final TextView collapsedArrow;
    private final View[] slotDots = new View[RAIL_SLOT_COUNT];

    private final LinearLayout expandedStrip;
    private final TextView expandedHandle;
    private final ScrollView buttonScroll;
    private final TextView padBtn;
    private final TextView extBtn;
    private final TextView unlockPill;

    private int imeLiftPx = 0;
    private boolean dragActive = false;
    private boolean dragging = false;
    private float dragDownRawX, dragDownRawY, dragStartTx, dragStartTy;

    WaylandModifierRailView(WaylandActivity act, ModifierRailLogic logic, StylusNearProbe stylusNearProbe) {
        this(new Host() {
            @Override public Activity getHostActivity() { return act; }
            @Override public FrameLayout getRailRoot() { return act.root; }
            @Override public int dp(int v) { return act.dp(v); }
            @Override public void setRailGestureExclusionRect(Rect rect) { act.setRailGestureExclusionRect(rect); }
        }, logic, stylusNearProbe);
    }

    public WaylandModifierRailView(Host host, ModifierRailLogic logic,
                                   ModifierBarTouchBinder.StylusNearProbe stylusNearProbe) {
        super(host.getHostActivity());
        this.host = host;
        this.act = host.getHostActivity();
        this.logic = logic;
        this.binder = new ModifierBarTouchBinder(
            this, logic, stylusNearProbe,
            COLOR_BTN_OFF, 0x33FFFFFF, COLOR_BTN_PRESSED,
            host.dp(1), host.dp(2));
        int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        int minSlop = host.dp(8);
        this.dragSlopSq = Math.max(slop * slop, minSlop * minSlop);

        setFocusable(false);
        setFocusableInTouchMode(false);
        setMotionEventSplittingEnabled(true);
        setElevation(host.dp(6));

        /* --- 1. Collapsed 22dp x 48dp edge pill --- */
        collapsedPill = new LinearLayout(act);
        collapsedPill.setOrientation(LinearLayout.VERTICAL);
        collapsedPill.setGravity(Gravity.CENTER);
        collapsedPill.setFocusable(false);
        collapsedPill.setFocusableInTouchMode(false);
        collapsedPill.setBackground(makeRoundBg(COLOR_BG_PILL, COLOR_STROKE_IDLE, 11f));

        collapsedArrow = new TextView(act);
        collapsedArrow.setTextColor(0xFFE5E7EB);
        collapsedArrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        collapsedArrow.setTypeface(Typeface.DEFAULT_BOLD);
        collapsedArrow.setGravity(Gravity.CENTER);
        collapsedArrow.setIncludeFontPadding(false);
        collapsedArrow.setFocusable(false);
        collapsedPill.addView(collapsedArrow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout dotsRow = new LinearLayout(act);
        dotsRow.setOrientation(LinearLayout.HORIZONTAL);
        dotsRow.setGravity(Gravity.CENTER);
        dotsRow.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = host.dp(3);
        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            View dot = new View(act);
            dot.setFocusable(false);
            GradientDrawable dbg = new GradientDrawable();
            dbg.setShape(GradientDrawable.OVAL);
            dbg.setColor(COLOR_DOT_ONESHOT);
            dot.setBackground(dbg);
            int dsz = host.dp(3);
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(dsz, dsz);
            if (s > 0) itemLp.leftMargin = host.dp(1);
            dot.setVisibility(View.GONE);
            slotDots[s] = dot;
            dotsRow.addView(dot, itemLp);
        }
        collapsedPill.addView(dotsRow, dlp);
        installDragHandle(collapsedPill, logic::toggleExpanded);
        addView(collapsedPill, new FrameLayout.LayoutParams(host.dp(22), host.dp(48)));

        /* --- 2. Expanded 48dp floating vertical strip --- */
        expandedStrip = new LinearLayout(act);
        expandedStrip.setOrientation(LinearLayout.VERTICAL);
        expandedStrip.setGravity(Gravity.CENTER_HORIZONTAL);
        expandedStrip.setFocusable(false);
        expandedStrip.setFocusableInTouchMode(false);
        expandedStrip.setMotionEventSplittingEnabled(true);
        expandedStrip.setBackground(makeRoundBg(COLOR_BG_STRIP, COLOR_STROKE_IDLE, 16f));
        expandedStrip.setPadding(host.dp(4), host.dp(2), host.dp(4), host.dp(6));

        expandedHandle = new TextView(act);
        expandedHandle.setTextColor(0xFFD1D5DB);
        expandedHandle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        expandedHandle.setTypeface(Typeface.DEFAULT_BOLD);
        expandedHandle.setGravity(Gravity.CENTER);
        expandedHandle.setIncludeFontPadding(false);
        expandedHandle.setFocusable(false);
        expandedHandle.setFocusableInTouchMode(false);
        installDragHandle(expandedHandle, () -> logic.setUserExpanded(false));
        expandedStrip.addView(expandedHandle, new LinearLayout.LayoutParams(host.dp(40), host.dp(28)));

        buttonScroll = new ScrollView(act);
        buttonScroll.setVerticalScrollBarEnabled(false);
        buttonScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        buttonScroll.setFocusable(false);
        buttonScroll.setFocusableInTouchMode(false);
        buttonScroll.setMotionEventSplittingEnabled(true);

        LinearLayout buttonCol = new LinearLayout(act);
        buttonCol.setOrientation(LinearLayout.VERTICAL);
        buttonCol.setGravity(Gravity.CENTER_HORIZONTAL);
        buttonCol.setFocusable(false);
        buttonCol.setFocusableInTouchMode(false);
        buttonCol.setMotionEventSplittingEnabled(true);

        int[] slotLabelIds = { S.wl_rail_ctrl, S.wl_rail_shift, S.wl_rail_alt, S.wl_rail_mmb };
        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            TextView btn = buildRailButton(I18n.t(slotLabelIds[s]), 11.5f);
            binder.bindSlotButton(s, btn);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(host.dp(40), host.dp(38));
            blp.topMargin = host.dp(3);
            buttonCol.addView(btn, blp);
        }

        View divider = new View(act);
        divider.setBackgroundColor(0x33FFFFFF);
        divider.setFocusable(false);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(host.dp(28), host.dp(1));
        divLp.topMargin = host.dp(5);
        divLp.bottomMargin = host.dp(2);
        buttonCol.addView(divider, divLp);

        TextView escBtn = buildRailButton(I18n.t(S.wl_rail_esc), 11f);
        binder.bindInstantButton(escBtn, logic::onEscTap);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(host.dp(40), host.dp(34));
        elp.topMargin = host.dp(3);
        buttonCol.addView(escBtn, elp);

        TextView undoBtn = buildRailButton(I18n.t(S.wl_rail_undo), 10.5f);
        binder.bindUndoButton(undoBtn);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(host.dp(40), host.dp(34));
        ulp.topMargin = host.dp(3);
        buttonCol.addView(undoBtn, ulp);

        padBtn = buildRailButton(I18n.t(S.wl_rail_pad), 10.5f);
        padBtn.setContentDescription(I18n.t(S.wl_rail_pad_cd));
        binder.bindInstantButton(padBtn, logic::onTrackpadToggleTap, (b, pressed) -> {
            if (pressed) binder.setInstantPressed(b, true);
            else stylePadButton(logic.isTrackpadMode());
        });
        if (!host.supportsTrackpadToggle()) padBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(host.dp(40), host.dp(34));
        plp.topMargin = host.dp(3);
        buttonCol.addView(padBtn, plp);

        extBtn = buildRailButton(I18n.t(S.wl_rail_ext), 10.5f);
        extBtn.setContentDescription(I18n.t(S.wl_rail_ext_cd));
        binder.bindInstantButton(extBtn, logic::onExternalProjectTap, (b, pressed) -> styleExtButton(pressed));
        extBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(host.dp(40), host.dp(34));
        xlp.topMargin = host.dp(3);
        buttonCol.addView(extBtn, xlp);

        buttonScroll.addView(buttonCol, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        expandedStrip.addView(buttonScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(expandedStrip, new FrameLayout.LayoutParams(host.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- 3. Pointer-capture low-opacity finger-tappable Unlock pill --- */
        unlockPill = new TextView(act);
        unlockPill.setText(I18n.t(S.wl_rail_unlock));
        unlockPill.setTextColor(Color.WHITE);
        unlockPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        unlockPill.setTypeface(Typeface.DEFAULT_BOLD);
        unlockPill.setGravity(Gravity.CENTER);
        unlockPill.setSingleLine(true);
        unlockPill.setMinWidth(host.dp(52));
        unlockPill.setPadding(host.dp(10), 0, host.dp(10), 0);
        unlockPill.setFocusable(false);
        unlockPill.setFocusableInTouchMode(false);
        unlockPill.setBackground(makeRoundBg(COLOR_BG_UNLOCK, COLOR_STROKE_IDLE, 18f));
        unlockPill.setAlpha(0.55f);
        installDragHandle(unlockPill, logic::onUnlockTap);
        addView(unlockPill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(36)));

        syncFromLogic();
    }

    private TextView buildRailButton(String label, float textSizeSp) {
        TextView btn = new TextView(act);
        btn.setText(label);
        btn.setTextColor(0xFFE5E7EB);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setIncludeFontPadding(false);
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        btn.setBackground(makeRoundBg(COLOR_BTN_OFF, 0x33FFFFFF, 10f));
        return btn;
    }

    private GradientDrawable makeRoundBg(int fillColor, int strokeColor, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(host.dp(Math.round(radiusDp)));
        bg.setColor(fillColor);
        bg.setStroke(host.dp(1), strokeColor);
        return bg;
    }

    private void stylePadButton(boolean active) {
        GradientDrawable bg = (GradientDrawable) padBtn.getBackground();
        if (active) {
            bg.setColor(COLOR_BTN_PAD_ON);
            bg.setStroke(host.dp(1), COLOR_STROKE_PAD_ON);
            padBtn.setTextColor(Color.WHITE);
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(host.dp(1), 0x33FFFFFF);
            padBtn.setTextColor(0xFFE5E7EB);
        }
    }

    private void styleExtButton(boolean pressed) {
        GradientDrawable bg = (GradientDrawable) extBtn.getBackground();
        bg.setColor(pressed ? ModifierBarTouchBinder.COLOR_BTN_HOLDING : COLOR_BTN_EXT);
        bg.setStroke(host.dp(1), pressed ? Color.WHITE : COLOR_STROKE_EXT);
        extBtn.setTextColor(Color.WHITE);
    }

    private void installDragHandle(View handle, Runnable onTap) {
        handle.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (ModifierBarTouchBinder.isPalmActionPointer(ev)
                            || ModifierBarTouchBinder.isCanceledEvent(ev)) return false;
                    dragActive = true;
                    dragging = false;
                    dragDownRawX = ev.getRawX();
                    dragDownRawY = ev.getRawY();
                    dragStartTx = getTranslationX();
                    dragStartTy = getTranslationY();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!dragActive) return false;
                    float dx = ev.getRawX() - dragDownRawX;
                    float dy = ev.getRawY() - dragDownRawY;
                    if (!dragging && dx * dx + dy * dy > dragSlopSq) dragging = true;
                    if (dragging) {
                        applyDraggedTranslation(dragStartTx + dx, dragStartTy + dy);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!dragActive) return false;
                    dragActive = false;
                    if (dragging) {
                        dragging = false;
                        finishDragSnap();
                    } else if (!ModifierBarTouchBinder.isCanceledEvent(ev)) {
                        onTap.run();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (!dragActive) return false;
                    dragActive = false;
                    if (dragging) {
                        dragging = false;
                        finishDragSnap();
                    }
                    return true;
                default:
                    return false;
            }
        });
    }

    private void applyDraggedTranslation(float rawTx, float rawTy) {
        FrameLayout root = host.getRailRoot();
        if (root == null) return;
        int rw = root.getWidth(), rh = root.getHeight();
        int vw = getWidth(), vh = getHeight();
        if (rw <= 0 || rh <= 0 || vw <= 0 || vh <= 0) return;
        int marginX = host.dp(2);
        int leftBound = root.getPaddingLeft() + marginX;
        int rightBound = Math.max(leftBound, rw - root.getPaddingRight() - marginX - vw);
        int minY = root.getPaddingTop() + host.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int maxY = Math.max(minY, rh - bottomPad - host.dp(12) - vh);
        setTranslationX(Math.max(leftBound, Math.min(rightBound, rawTx)));
        setTranslationY(Math.max(minY, Math.min(maxY, rawTy)));
    }

    private void finishDragSnap() {
        FrameLayout root = host.getRailRoot();
        if (root == null) return;
        int rw = root.getWidth(), rh = root.getHeight();
        int vw = getWidth(), vh = getHeight();
        if (rw <= 0 || rh <= 0 || vw <= 0 || vh <= 0) return;
        int minY = root.getPaddingTop() + host.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int maxY = Math.max(minY, rh - bottomPad - host.dp(12) - vh);
        float curY = Math.max(minY, Math.min(maxY, getTranslationY()));
        float yFrac = maxY > minY ? (curY - minY) / (float) (maxY - minY) : 0.5f;
        boolean snapRight = (getTranslationX() + vw * 0.5f) > (rw * 0.5f);
        logic.setYFraction(yFrac);
        logic.setDockRight(snapRight);
        PrefsStore.setModRailRight(act, snapRight);
        PrefsStore.setModRailY(act, logic.getYFraction());
        syncFromLogic();
        clampAndPosition(false);
    }

    public void setImeLiftPx(int liftPx) {
        int clean = Math.max(0, liftPx);
        if (imeLiftPx != clean) {
            imeLiftPx = clean;
            clampAndPosition(false);
        }
    }

    public void cancelPendingTimers() {
        binder.cancelPendingTimers();
        dragActive = false;
        dragging = false;
    }

    public void cleanup() {
        cancelPendingTimers();
    }

    public void syncFromLogic() {
        boolean captured = logic.isPointerCaptured();
        boolean expanded = logic.isExpanded();
        boolean dockRight = logic.isDockRight();
        boolean padOn = logic.isTrackpadMode() && host.supportsTrackpadToggle();
        boolean extAvail = logic.isExternalDisplayAvailable();

        unlockPill.setVisibility(captured ? View.VISIBLE : View.GONE);
        expandedStrip.setVisibility(!captured && expanded ? View.VISIBLE : View.GONE);
        collapsedPill.setVisibility(!captured && !expanded ? View.VISIBLE : View.GONE);

        collapsedArrow.setText(dockRight ? "\u2039" : "\u203A");
        collapsedPill.setContentDescription(I18n.t(S.wl_rail_expand_cd));
        expandedHandle.setText(dockRight ? "\u203A" : "\u2039");
        expandedHandle.setContentDescription(I18n.t(S.wl_rail_collapse_cd));
        unlockPill.setText(I18n.t(S.wl_rail_unlock));
        padBtn.setVisibility(host.supportsTrackpadToggle() ? View.VISIBLE : View.GONE);
        padBtn.setText(I18n.t(S.wl_rail_pad));
        padBtn.setContentDescription(I18n.t(S.wl_rail_pad_cd));
        stylePadButton(padOn);

        extBtn.setVisibility(extAvail ? View.VISIBLE : View.GONE);
        extBtn.setText(I18n.t(S.wl_rail_ext));
        extBtn.setContentDescription(I18n.t(S.wl_rail_ext_cd));
        styleExtButton(false);

        GradientDrawable pillBg = (GradientDrawable) collapsedPill.getBackground();
        pillBg.setStroke(host.dp(1), padOn ? COLOR_STROKE_PILL_PAD : COLOR_STROKE_IDLE);

        boolean anyActive = false;
        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            int st = logic.getSlotState(s);
            boolean active = st != ModifierRailLogic.STATE_OFF;
            if (active) anyActive = true;
            slotDots[s].setVisibility(active ? View.VISIBLE : View.GONE);
            if (active) {
                GradientDrawable dbg = (GradientDrawable) slotDots[s].getBackground();
                dbg.setColor(st == ModifierRailLogic.STATE_LOCKED ? COLOR_DOT_LOCKED : COLOR_DOT_ONESHOT);
            }
        }
        binder.syncSlotVisuals();
        collapsedPill.setAlpha((anyActive || padOn) ? 0.94f : 0.78f);

        clampAndPosition(true);
        post(() -> clampAndPosition(false));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            FrameLayout root = host.getRailRoot();
            if (root != null && root.getWidth() > 0 && root.getHeight() > 0) {
                applyClampedPosition(root, w, h);
            }
            post(() -> clampAndPosition(false));
        }
    }

    private void applyClampedPosition(FrameLayout root, int vw, int vh) {
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0 || vw <= 0 || vh <= 0) return;
        int minTop = root.getPaddingTop() + host.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int maxBottom = rh - bottomPad - host.dp(12);
        int marginX = (expandedStrip.getVisibility() == View.VISIBLE) ? host.dp(6) : host.dp(2);
        int leftBound = root.getPaddingLeft() + marginX;
        int rightBound = Math.max(leftBound, rw - root.getPaddingRight() - marginX - vw);
        float tx = logic.isDockRight() ? rightBound : leftBound;
        int maxY = Math.max(minTop, maxBottom - vh);
        float ty = minTop + (maxY - minTop) * logic.getYFraction();
        ty = Math.max(minTop, Math.min(maxY, ty));

        setTranslationX(tx);
        setTranslationY(ty);
        invalidate();
        root.invalidate();
        root.postInvalidateOnAnimation();

        int l = Math.round(tx);
        int t = Math.round(ty);
        host.setRailGestureExclusionRect(new Rect(l, t, l + vw, t + vh));
    }

    public void clampAndPosition(boolean forceMeasure) {
        FrameLayout root = host.getRailRoot();
        if (root == null || getVisibility() != View.VISIBLE) return;
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return;

        int minTop = root.getPaddingTop() + host.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int bottomMargin = host.dp(12);
        int maxBottom = rh - bottomPad - bottomMargin;
        int availH = Math.max(host.dp(48), maxBottom - minTop);

        if (expandedStrip.getVisibility() == View.VISIBLE) {
            int handleHeight = host.dp(28) + host.dp(8);
            int maxScrollH = Math.max(host.dp(44), availH - handleHeight);
            int extraBtns = 2 + (host.supportsTrackpadToggle() ? 1 : 0) + (logic.isExternalDisplayAvailable() ? 1 : 0);
            int naturalButtonsH = RAIL_SLOT_COUNT * host.dp(41) + host.dp(8) + extraBtns * host.dp(37) + host.dp(4);
            int wantScrollH = naturalButtonsH > maxScrollH ? maxScrollH : ViewGroup.LayoutParams.WRAP_CONTENT;
            ViewGroup.LayoutParams slp = buttonScroll.getLayoutParams();
            if (slp != null && slp.height != wantScrollH) {
                slp.height = wantScrollH;
                buttonScroll.setLayoutParams(slp);
            }
        }

        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0 || forceMeasure) {
            measure(
                MeasureSpec.makeMeasureSpec(rw, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(availH, MeasureSpec.AT_MOST));
            vw = getMeasuredWidth();
            vh = getMeasuredHeight();
        }
        if (vw <= 0 || vh <= 0) return;

        applyClampedPosition(root, vw, vh);
    }
}
