package today.honkai.oronix;

import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Collapsible floating edge modifier & MMB rail for WaylandActivity.
 * Strictly non-focusable so it never steals focus or IME from WaylandView,
 * supports multi-touch motion splitting for simultaneous rail-hold + canvas drag,
 * filters palm & FLAG_CANCELED events, and reports its gesture-exclusion rect.
 */
final class WaylandModifierRailView extends FrameLayout {
    interface StylusNearProbe {
        boolean isStylusNear(long nowMs);
    }

    private static final int RAIL_SLOT_COUNT = 4; /* Compact phone rail: Ctrl / Shift / Alt / MMB */

    private static final int COLOR_BG_PILL = 0x991C1F26;
    private static final int COLOR_BG_STRIP = 0xCC181B22;
    private static final int COLOR_BG_UNLOCK = 0xB31C1F26;
    private static final int COLOR_STROKE_IDLE = 0x4DFFFFFF;
    private static final int COLOR_BTN_OFF = 0x33FFFFFF;
    private static final int COLOR_BTN_PRESSED = 0x66FFFFFF;
    private static final int COLOR_BTN_ONESHOT = 0xCC2563EB;
    private static final int COLOR_BTN_HOLDING = 0xE61D4ED8;
    private static final int COLOR_BTN_LOCKED = 0xE6D97706;
    private static final int COLOR_STROKE_ONESHOT = 0xCC93C5FD;
    private static final int COLOR_STROKE_LOCKED = 0xFFFDE68A;
    private static final int COLOR_DOT_ONESHOT = 0xFF60A5FA;
    private static final int COLOR_DOT_LOCKED = 0xFFFBBF24;
    private static final int COLOR_BTN_PAD_ON = 0xCC0D9488;
    private static final int COLOR_STROKE_PAD_ON = 0xCC5EEAD4;
    private static final int COLOR_STROKE_PILL_PAD = 0x995EEAD4;
    private static final int COLOR_BTN_EXT = 0x992563EB;
    private static final int COLOR_STROKE_EXT = 0xCC93C5FD;

    private final WaylandActivity act;
    private final ModifierRailLogic logic;
    private final StylusNearProbe stylusNearProbe;
    private final int dragSlopSq;

    private final LinearLayout collapsedPill;
    private final TextView collapsedArrow;
    private final View[] slotDots = new View[RAIL_SLOT_COUNT];

    private final LinearLayout expandedStrip;
    private final TextView expandedHandle;
    private final ScrollView buttonScroll;
    private final TextView[] slotBtns = new TextView[RAIL_SLOT_COUNT];
    private final TextView escBtn;
    private final TextView undoBtn;
    private final TextView padBtn;
    private final TextView extBtn;
    private final TextView unlockPill;

    private final boolean[] slotTouchDown = new boolean[RAIL_SLOT_COUNT];
    private final Runnable[] slotLongPressTasks = new Runnable[RAIL_SLOT_COUNT];
    private boolean escTouchDown = false;
    private boolean undoTouchDown = false;
    private boolean padTouchDown = false;
    private boolean extTouchDown = false;
    private final Runnable undoLongPressTask;

    private int imeLiftPx = 0;
    private boolean dragActive = false;
    private boolean dragging = false;
    private float dragDownRawX, dragDownRawY, dragStartTx, dragStartTy;

    WaylandModifierRailView(WaylandActivity act, ModifierRailLogic logic, StylusNearProbe stylusNearProbe) {
        super(act);
        this.act = act;
        this.logic = logic;
        this.stylusNearProbe = stylusNearProbe;
        int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        int minSlop = act.dp(8);
        this.dragSlopSq = Math.max(slop * slop, minSlop * minSlop);

        setFocusable(false);
        setFocusableInTouchMode(false);
        setMotionEventSplittingEnabled(true);
        setElevation(act.dp(6));

        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            final int slot = s;
            slotLongPressTasks[s] = () -> {
                if (slotTouchDown[slot]) logic.onSlotLongPress(slot);
            };
        }
        undoLongPressTask = () -> {
            if (undoTouchDown) logic.onUndoLongPress();
        };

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
        dlp.topMargin = act.dp(3);
        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            View dot = new View(act);
            dot.setFocusable(false);
            GradientDrawable dbg = new GradientDrawable();
            dbg.setShape(GradientDrawable.OVAL);
            dbg.setColor(COLOR_DOT_ONESHOT);
            dot.setBackground(dbg);
            int dsz = act.dp(3);
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(dsz, dsz);
            if (s > 0) itemLp.leftMargin = act.dp(1);
            dot.setVisibility(View.GONE);
            slotDots[s] = dot;
            dotsRow.addView(dot, itemLp);
        }
        collapsedPill.addView(dotsRow, dlp);
        installDragHandle(collapsedPill, logic::toggleExpanded);
        addView(collapsedPill, new FrameLayout.LayoutParams(act.dp(22), act.dp(48)));

        /* --- 2. Expanded 48dp floating vertical strip --- */
        expandedStrip = new LinearLayout(act);
        expandedStrip.setOrientation(LinearLayout.VERTICAL);
        expandedStrip.setGravity(Gravity.CENTER_HORIZONTAL);
        expandedStrip.setFocusable(false);
        expandedStrip.setFocusableInTouchMode(false);
        expandedStrip.setMotionEventSplittingEnabled(true);
        expandedStrip.setBackground(makeRoundBg(COLOR_BG_STRIP, COLOR_STROKE_IDLE, 16f));
        expandedStrip.setPadding(act.dp(4), act.dp(2), act.dp(4), act.dp(6));

        expandedHandle = new TextView(act);
        expandedHandle.setTextColor(0xFFD1D5DB);
        expandedHandle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        expandedHandle.setTypeface(Typeface.DEFAULT_BOLD);
        expandedHandle.setGravity(Gravity.CENTER);
        expandedHandle.setIncludeFontPadding(false);
        expandedHandle.setFocusable(false);
        expandedHandle.setFocusableInTouchMode(false);
        installDragHandle(expandedHandle, () -> logic.setUserExpanded(false));
        expandedStrip.addView(expandedHandle, new LinearLayout.LayoutParams(act.dp(40), act.dp(28)));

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
            final int slot = s;
            TextView btn = buildRailButton(I18n.t(slotLabelIds[s]), 11.5f);
            btn.setOnTouchListener((v, ev) -> handleSlotTouch(slot, ev));
            slotBtns[s] = btn;
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(act.dp(40), act.dp(38));
            blp.topMargin = act.dp(3);
            buttonCol.addView(btn, blp);
        }

        View divider = new View(act);
        divider.setBackgroundColor(0x33FFFFFF);
        divider.setFocusable(false);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(act.dp(28), act.dp(1));
        divLp.topMargin = act.dp(5);
        divLp.bottomMargin = act.dp(2);
        buttonCol.addView(divider, divLp);

        escBtn = buildRailButton(I18n.t(S.wl_rail_esc), 11f);
        escBtn.setOnTouchListener((v, ev) -> handleEscTouch(ev));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(act.dp(40), act.dp(34));
        elp.topMargin = act.dp(3);
        buttonCol.addView(escBtn, elp);

        undoBtn = buildRailButton(I18n.t(S.wl_rail_undo), 10.5f);
        undoBtn.setOnTouchListener((v, ev) -> handleUndoTouch(ev));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(act.dp(40), act.dp(34));
        ulp.topMargin = act.dp(3);
        buttonCol.addView(undoBtn, ulp);

        padBtn = buildRailButton(I18n.t(S.wl_rail_pad), 10.5f);
        padBtn.setContentDescription(I18n.t(S.wl_rail_pad_cd));
        padBtn.setOnTouchListener((v, ev) -> handlePadTouch(ev));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(act.dp(40), act.dp(34));
        plp.topMargin = act.dp(3);
        buttonCol.addView(padBtn, plp);

        extBtn = buildRailButton(I18n.t(S.wl_rail_ext), 10.5f);
        extBtn.setContentDescription(I18n.t(S.wl_rail_ext_cd));
        extBtn.setOnTouchListener((v, ev) -> handleExtTouch(ev));
        extBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(act.dp(40), act.dp(34));
        xlp.topMargin = act.dp(3);
        buttonCol.addView(extBtn, xlp);

        buttonScroll.addView(buttonCol, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        expandedStrip.addView(buttonScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(expandedStrip, new FrameLayout.LayoutParams(act.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT));

        /* --- 3. Pointer-capture low-opacity finger-tappable Unlock pill --- */
        unlockPill = new TextView(act);
        unlockPill.setText(I18n.t(S.wl_rail_unlock));
        unlockPill.setTextColor(Color.WHITE);
        unlockPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        unlockPill.setTypeface(Typeface.DEFAULT_BOLD);
        unlockPill.setGravity(Gravity.CENTER);
        unlockPill.setSingleLine(true);
        unlockPill.setMinWidth(act.dp(52));
        unlockPill.setPadding(act.dp(10), 0, act.dp(10), 0);
        unlockPill.setFocusable(false);
        unlockPill.setFocusableInTouchMode(false);
        unlockPill.setBackground(makeRoundBg(COLOR_BG_UNLOCK, COLOR_STROKE_IDLE, 18f));
        unlockPill.setAlpha(0.55f);
        installDragHandle(unlockPill, logic::onUnlockTap);
        addView(unlockPill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(36)));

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
        bg.setCornerRadius(act.dp(Math.round(radiusDp)));
        bg.setColor(fillColor);
        bg.setStroke(act.dp(1), strokeColor);
        return bg;
    }

    private static boolean isCanceledEvent(MotionEvent ev) {
        return Build.VERSION.SDK_INT >= 33 && (ev.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    private static boolean isPalmActionPointer(MotionEvent ev) {
        int idx = ev.getActionIndex();
        return idx >= 0 && idx < ev.getPointerCount()
            && WaylandInputLogic.isPalmToolType(ev.getToolType(idx));
    }

    private boolean isStylusNear(MotionEvent ev) {
        if (ev != null) {
            if (ev.isFromSource(InputDevice.SOURCE_STYLUS)) return true;
            for (int i = 0; i < ev.getPointerCount(); i++) {
                if (WaylandInputLogic.isStylusToolType(ev.getToolType(i))) return true;
            }
        }
        if (stylusNearProbe == null) return false;
        long t = ev != null && ev.getEventTime() > 0L ? ev.getEventTime() : SystemClock.uptimeMillis();
        return stylusNearProbe.isStylusNear(t);
    }

    private boolean handleSlotTouch(int slot, MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                slotTouchDown[slot] = true;
                logic.onSlotDown(slot, ev.getEventTime());
                removeCallbacks(slotLongPressTasks[slot]);
                postDelayed(slotLongPressTasks[slot], ModifierRailLogic.LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                return slotTouchDown[slot];
            case MotionEvent.ACTION_UP:
                removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                if (isCanceledEvent(ev)) {
                    logic.onSlotCancel(slot, ev.getEventTime(), isStylusNear(ev));
                } else {
                    logic.onSlotUp(slot, ev.getEventTime());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(slotLongPressTasks[slot]);
                if (!slotTouchDown[slot]) return true;
                slotTouchDown[slot] = false;
                logic.onSlotCancel(slot, ev.getEventTime(), isStylusNear(ev));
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
                setInstantButtonPressed(escBtn, true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return escTouchDown;
            case MotionEvent.ACTION_UP:
                setInstantButtonPressed(escBtn, false);
                if (!escTouchDown) return true;
                escTouchDown = false;
                if (!isCanceledEvent(ev)) logic.onEscTap();
                return true;
            case MotionEvent.ACTION_CANCEL:
                setInstantButtonPressed(escBtn, false);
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
                setInstantButtonPressed(undoBtn, true);
                logic.onUndoDown();
                removeCallbacks(undoLongPressTask);
                postDelayed(undoLongPressTask, ModifierRailLogic.LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                return undoTouchDown;
            case MotionEvent.ACTION_UP:
                removeCallbacks(undoLongPressTask);
                setInstantButtonPressed(undoBtn, false);
                if (!undoTouchDown) return true;
                undoTouchDown = false;
                if (isCanceledEvent(ev)) logic.onUndoCancel();
                else logic.onUndoUp();
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(undoLongPressTask);
                setInstantButtonPressed(undoBtn, false);
                if (undoTouchDown) {
                    undoTouchDown = false;
                    logic.onUndoCancel();
                }
                return true;
            default:
                return false;
        }
    }

    private void setInstantButtonPressed(TextView btn, boolean pressed) {
        GradientDrawable bg = (GradientDrawable) btn.getBackground();
        bg.setColor(pressed ? COLOR_BTN_PRESSED : COLOR_BTN_OFF);
    }

    private boolean handlePadTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                padTouchDown = true;
                setInstantButtonPressed(padBtn, true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return padTouchDown;
            case MotionEvent.ACTION_UP:
                if (!padTouchDown) {
                    stylePadButton(logic.isTrackpadMode());
                    return true;
                }
                padTouchDown = false;
                stylePadButton(logic.isTrackpadMode());
                if (!isCanceledEvent(ev)) logic.onTrackpadToggleTap();
                return true;
            case MotionEvent.ACTION_CANCEL:
                padTouchDown = false;
                stylePadButton(logic.isTrackpadMode());
                return true;
            default:
                return false;
        }
    }

    private void stylePadButton(boolean active) {
        GradientDrawable bg = (GradientDrawable) padBtn.getBackground();
        if (active) {
            bg.setColor(COLOR_BTN_PAD_ON);
            bg.setStroke(act.dp(1), COLOR_STROKE_PAD_ON);
            padBtn.setTextColor(Color.WHITE);
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(act.dp(1), 0x33FFFFFF);
            padBtn.setTextColor(0xFFE5E7EB);
        }
    }

    private boolean handleExtTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
                extTouchDown = true;
                styleExtButton(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                return extTouchDown;
            case MotionEvent.ACTION_UP:
                styleExtButton(false);
                if (!extTouchDown) return true;
                extTouchDown = false;
                if (!isCanceledEvent(ev)) logic.onExternalProjectTap();
                return true;
            case MotionEvent.ACTION_CANCEL:
                extTouchDown = false;
                styleExtButton(false);
                return true;
            default:
                return false;
        }
    }

    private void styleExtButton(boolean pressed) {
        GradientDrawable bg = (GradientDrawable) extBtn.getBackground();
        bg.setColor(pressed ? COLOR_BTN_HOLDING : COLOR_BTN_EXT);
        bg.setStroke(act.dp(1), pressed ? Color.WHITE : COLOR_STROKE_EXT);
        extBtn.setTextColor(Color.WHITE);
    }

    private void installDragHandle(View handle, Runnable onTap) {
        handle.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (isPalmActionPointer(ev) || isCanceledEvent(ev)) return false;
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
                    } else if (!isCanceledEvent(ev)) {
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
        FrameLayout root = act.root;
        if (root == null) return;
        int rw = root.getWidth(), rh = root.getHeight();
        int vw = getWidth(), vh = getHeight();
        if (rw <= 0 || rh <= 0 || vw <= 0 || vh <= 0) return;
        int marginX = act.dp(2);
        int leftBound = root.getPaddingLeft() + marginX;
        int rightBound = Math.max(leftBound, rw - root.getPaddingRight() - marginX - vw);
        int minY = root.getPaddingTop() + act.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int maxY = Math.max(minY, rh - bottomPad - act.dp(12) - vh);
        setTranslationX(Math.max(leftBound, Math.min(rightBound, rawTx)));
        setTranslationY(Math.max(minY, Math.min(maxY, rawTy)));
    }

    private void finishDragSnap() {
        FrameLayout root = act.root;
        if (root == null) return;
        int rw = root.getWidth(), rh = root.getHeight();
        int vw = getWidth(), vh = getHeight();
        if (rw <= 0 || rh <= 0 || vw <= 0 || vh <= 0) return;
        int minY = root.getPaddingTop() + act.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int maxY = Math.max(minY, rh - bottomPad - act.dp(12) - vh);
        float curY = Math.max(minY, Math.min(maxY, getTranslationY()));
        float yFrac = maxY > minY ? (curY - minY) / (float) (maxY - minY) : 0.5f;
        boolean snapRight = (getTranslationX() + vw * 0.5f) > (rw * 0.5f);
        logic.setYFraction(yFrac);
        logic.setDockRight(snapRight);
        Distro.setModRailRight(act, snapRight);
        Distro.setModRailY(act, logic.getYFraction());
        syncFromLogic();
        clampAndPosition(false);
    }

    void setImeLiftPx(int liftPx) {
        int clean = Math.max(0, liftPx);
        if (imeLiftPx != clean) {
            imeLiftPx = clean;
            clampAndPosition(false);
        }
    }

    void cancelPendingTimers() {
        for (int s = 0; s < RAIL_SLOT_COUNT; s++) {
            removeCallbacks(slotLongPressTasks[s]);
            slotTouchDown[s] = false;
        }
        removeCallbacks(undoLongPressTask);
        undoTouchDown = false;
        escTouchDown = false;
        padTouchDown = false;
        extTouchDown = false;
        setInstantButtonPressed(escBtn, false);
        setInstantButtonPressed(undoBtn, false);
        stylePadButton(logic.isTrackpadMode());
        styleExtButton(false);
        dragActive = false;
        dragging = false;
    }

    void cleanup() {
        cancelPendingTimers();
    }

    void syncFromLogic() {
        boolean captured = logic.isPointerCaptured();
        boolean expanded = logic.isExpanded();
        boolean dockRight = logic.isDockRight();
        boolean padOn = logic.isTrackpadMode();
        boolean extAvail = logic.isExternalDisplayAvailable();

        unlockPill.setVisibility(captured ? View.VISIBLE : View.GONE);
        expandedStrip.setVisibility(!captured && expanded ? View.VISIBLE : View.GONE);
        collapsedPill.setVisibility(!captured && !expanded ? View.VISIBLE : View.GONE);

        collapsedArrow.setText(dockRight ? "\u2039" : "\u203A");
        collapsedPill.setContentDescription(I18n.t(S.wl_rail_expand_cd));
        expandedHandle.setText(dockRight ? "\u203A" : "\u2039");
        expandedHandle.setContentDescription(I18n.t(S.wl_rail_collapse_cd));
        unlockPill.setText(I18n.t(S.wl_rail_unlock));
        padBtn.setText(I18n.t(S.wl_rail_pad));
        padBtn.setContentDescription(I18n.t(S.wl_rail_pad_cd));
        stylePadButton(padOn);

        extBtn.setVisibility(extAvail ? View.VISIBLE : View.GONE);
        extBtn.setText(I18n.t(S.wl_rail_ext));
        extBtn.setContentDescription(I18n.t(S.wl_rail_ext_cd));
        styleExtButton(false);

        GradientDrawable pillBg = (GradientDrawable) collapsedPill.getBackground();
        pillBg.setStroke(act.dp(1), padOn ? COLOR_STROKE_PILL_PAD : COLOR_STROKE_IDLE);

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
            styleSlotButton(slotBtns[s], st);
        }
        collapsedPill.setAlpha((anyActive || padOn) ? 0.94f : 0.78f);

        post(() -> clampAndPosition(false));
    }

    private void styleSlotButton(TextView btn, int state) {
        GradientDrawable bg = (GradientDrawable) btn.getBackground();
        switch (state) {
            case ModifierRailLogic.STATE_ONESHOT:
                bg.setColor(COLOR_BTN_ONESHOT);
                bg.setStroke(act.dp(1), COLOR_STROKE_ONESHOT);
                btn.setTextColor(Color.WHITE);
                break;
            case ModifierRailLogic.STATE_HOLDING:
                bg.setColor(COLOR_BTN_HOLDING);
                bg.setStroke(act.dp(1), Color.WHITE);
                btn.setTextColor(Color.WHITE);
                break;
            case ModifierRailLogic.STATE_LOCKED:
                bg.setColor(COLOR_BTN_LOCKED);
                bg.setStroke(act.dp(2), COLOR_STROKE_LOCKED);
                btn.setTextColor(Color.WHITE);
                break;
            default:
                bg.setColor(COLOR_BTN_OFF);
                bg.setStroke(act.dp(1), 0x33FFFFFF);
                btn.setTextColor(0xFFE5E7EB);
                break;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) post(() -> clampAndPosition(false));
    }

    void clampAndPosition(boolean forceMeasure) {
        FrameLayout root = act.root;
        if (root == null || getVisibility() != View.VISIBLE) return;
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return;

        int minTop = root.getPaddingTop() + act.dp(48);
        int bottomPad = Math.max(root.getPaddingBottom(), imeLiftPx);
        int bottomMargin = act.dp(12);
        int maxBottom = rh - bottomPad - bottomMargin;
        int availH = Math.max(act.dp(48), maxBottom - minTop);

        if (expandedStrip.getVisibility() == View.VISIBLE) {
            int handleHeight = act.dp(28) + act.dp(8);
            int maxScrollH = Math.max(act.dp(44), availH - handleHeight);
            int extraBtns = logic.isExternalDisplayAvailable() ? 4 : 3;
            int naturalButtonsH = RAIL_SLOT_COUNT * act.dp(41) + act.dp(8) + extraBtns * act.dp(37) + act.dp(4);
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

        int marginX = (expandedStrip.getVisibility() == View.VISIBLE) ? act.dp(6) : act.dp(2);
        int leftBound = root.getPaddingLeft() + marginX;
        int rightBound = Math.max(leftBound, rw - root.getPaddingRight() - marginX - vw);
        float tx = logic.isDockRight() ? rightBound : leftBound;

        int minY = minTop;
        int maxY = Math.max(minY, maxBottom - vh);
        float ty = minY + (maxY - minY) * logic.getYFraction();
        ty = Math.max(minY, Math.min(maxY, ty));

        setTranslationX(tx);
        setTranslationY(ty);

        int l = Math.round(tx);
        int t = Math.round(ty);
        act.viewport.setRailGestureExclusionRect(new Rect(l, t, l + vw, t + vh));
    }
}
