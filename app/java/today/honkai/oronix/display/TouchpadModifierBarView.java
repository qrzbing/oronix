package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Collections;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.input.ModifierBarTouchBinder;
import today.honkai.oronix.input.ModifierRailLogic;

/**
 * Adaptive OLED modifier & MMB bar (Unlock + Shift/Ctrl/Alt/Super/MMB + Esc/Undo/Redo)
 * for TouchpadControllerActivity, supporting horizontal (portrait/narrow) and vertical
 * side ExpressKeys rail (wide landscape, with left/right mirror toggle) layouts.
 */
final class TouchpadModifierBarView extends DimWakeContainer {
    static final int VERTICAL_RAIL_WIDTH_DP = 56;

    private static final int COLOR_BG_OLED = 0xFF000000;
    private static final int COLOR_HAIRLINE = 0xFF1A1F28;
    private static final int COLOR_BTN_OFF = 0xFF161A22;
    private static final int COLOR_BTN_STROKE = 0xFF2B3140;
    private static final int COLOR_BTN_PRESSED = 0xFF2C3444;

    private static final int[] BAR_SLOT_ORDER = {
        ModifierRailLogic.SLOT_SHIFT,
        ModifierRailLogic.SLOT_CTRL,
        ModifierRailLogic.SLOT_ALT,
        ModifierRailLogic.SLOT_SUPER,
        ModifierRailLogic.SLOT_MMB
    };

    private final ModifierBarTouchBinder binder;
    private final LinearLayout outerBox;
    private final FrameLayout scrollHost;
    private final HorizontalScrollView hScroll;
    private final ScrollView vScroll;
    private final View outerDivider;
    private final LinearLayout modBar;
    private final View modBarDivider;
    private final View mirrorDivider;
    private final TextView unlockBtn;
    private final TextView[] slotBtns = new TextView[ModifierRailLogic.SLOT_COUNT];
    private final TextView escBtn;
    private final TextView undoBtn;
    private final TextView redoBtn;
    private final TextView mirrorBtn;
    private boolean verticalMode = false;

    TouchpadModifierBarView(Context ctx, DimHost dimHost, ModifierRailLogic railLogic,
                            ModifierBarTouchBinder.StylusNearProbe stylusNearProbe,
                            Runnable onMirrorRequested) {
        super(ctx, dimHost, false, false);
        setBackgroundColor(COLOR_BG_OLED);
        setMotionEventSplittingEnabled(true);
        setFocusable(false);
        setFocusableInTouchMode(false);
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> updateGestureExclusion());

        this.binder = new ModifierBarTouchBinder(
            this, railLogic, stylusNearProbe,
            COLOR_BTN_OFF, COLOR_BTN_STROKE, COLOR_BTN_PRESSED,
            dp(ctx, 1), dp(ctx, 2));

        outerBox = new LinearLayout(ctx);
        outerBox.setOrientation(LinearLayout.VERTICAL);
        outerBox.setBackgroundColor(COLOR_BG_OLED);
        outerBox.setMotionEventSplittingEnabled(true);
        outerBox.setFocusable(false);
        outerBox.setFocusableInTouchMode(false);

        scrollHost = new FrameLayout(ctx);
        scrollHost.setBackgroundColor(COLOR_BG_OLED);
        scrollHost.setMotionEventSplittingEnabled(true);
        scrollHost.setFocusable(false);
        scrollHost.setFocusableInTouchMode(false);

        hScroll = new HorizontalScrollView(ctx);
        hScroll.setHorizontalScrollBarEnabled(false);
        hScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hScroll.setFocusable(false);
        hScroll.setFocusableInTouchMode(false);
        hScroll.setMotionEventSplittingEnabled(true);
        scrollHost.addView(hScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        vScroll = new ScrollView(ctx);
        vScroll.setVerticalScrollBarEnabled(false);
        vScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        vScroll.setFocusable(false);
        vScroll.setFocusableInTouchMode(false);
        vScroll.setMotionEventSplittingEnabled(true);
        vScroll.setVisibility(View.GONE);
        scrollHost.addView(vScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        modBar = new LinearLayout(ctx);
        modBar.setOrientation(LinearLayout.HORIZONTAL);
        modBar.setGravity(Gravity.CENTER_VERTICAL);
        modBar.setPadding(dp(ctx, 8), dp(ctx, 5), dp(ctx, 8), dp(ctx, 5));
        modBar.setFocusable(false);
        modBar.setFocusableInTouchMode(false);
        modBar.setMotionEventSplittingEnabled(true);

        unlockBtn = buildModButton(ctx, I18n.t(S.wl_rail_unlock));
        GradientDrawable ubg = (GradientDrawable) unlockBtn.getBackground();
        ubg.setColor(0xFF3A250B);
        ubg.setStroke(dp(ctx, 1), 0xFFFBBF24);
        unlockBtn.setTextColor(0xFFFDE68A);
        unlockBtn.setVisibility(View.GONE);
        unlockBtn.setOnClickListener(v -> railLogic.onUnlockTap());
        modBar.addView(unlockBtn);

        int[] barLabels = {
            S.wl_rail_shift, S.wl_rail_ctrl, S.wl_rail_alt, S.wl_rail_super, S.wl_rail_mmb
        };
        for (int i = 0; i < BAR_SLOT_ORDER.length; i++) {
            int slot = BAR_SLOT_ORDER[i];
            TextView btn = buildModButton(ctx, I18n.t(barLabels[i]));
            binder.bindSlotButton(slot, btn);
            slotBtns[slot] = btn;
            modBar.addView(btn);
        }

        modBarDivider = new View(ctx);
        modBarDivider.setBackgroundColor(0x33FFFFFF);
        modBarDivider.setFocusable(false);
        modBar.addView(modBarDivider);

        escBtn = buildModButton(ctx, I18n.t(S.wl_rail_esc));
        binder.bindInstantButton(escBtn, railLogic::onEscTap);
        modBar.addView(escBtn);

        undoBtn = buildModButton(ctx, I18n.t(S.wl_rail_undo));
        binder.bindUndoButton(undoBtn);
        modBar.addView(undoBtn);

        redoBtn = buildModButton(ctx, I18n.t(S.wl_rail_redo));
        binder.bindInstantButton(redoBtn, railLogic::onRedoTap);
        modBar.addView(redoBtn);

        mirrorDivider = new View(ctx);
        mirrorDivider.setBackgroundColor(0x33FFFFFF);
        mirrorDivider.setFocusable(false);
        mirrorDivider.setVisibility(View.GONE);
        modBar.addView(mirrorDivider);

        mirrorBtn = buildModButton(ctx, "\u2192");
        mirrorBtn.setTextColor(0xFF93C5FD);
        mirrorBtn.setVisibility(View.GONE);
        binder.bindInstantButton(mirrorBtn, onMirrorRequested);
        modBar.addView(mirrorBtn);

        hScroll.addView(modBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        outerDivider = makeDivider(ctx, COLOR_HAIRLINE);
        outerBox.addView(scrollHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        outerBox.addView(outerDivider);

        addView(outerBox, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setLayoutMode(false, false, false);
    }

    private static TextView buildModButton(Context ctx, String label) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextColor(0xFFE5E7EB);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setIncludeFontPadding(false);
        btn.setMinWidth(dp(ctx, 44));
        btn.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0);
        btn.setBackground(makeRoundBg(ctx, COLOR_BTN_OFF, COLOR_BTN_STROKE, 9));
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        return btn;
    }

    void syncVisuals(boolean guestPointerLocked) {
        unlockBtn.setVisibility(guestPointerLocked ? View.VISIBLE : View.GONE);
        binder.syncSlotVisuals();
    }

    void setLayoutMode(boolean vertical, boolean dockRight, boolean isLandscape) {
        Context ctx = getContext();
        verticalMode = vertical;

        ViewGroup wantScroll = vertical ? vScroll : hScroll;
        if (modBar.getParent() != wantScroll) {
            if (modBar.getParent() instanceof ViewGroup) {
                ((ViewGroup) modBar.getParent()).removeView(modBar);
            }
            wantScroll.addView(modBar, new FrameLayout.LayoutParams(
                vertical ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        hScroll.setVisibility(vertical ? View.GONE : View.VISIBLE);
        vScroll.setVisibility(vertical ? View.VISIBLE : View.GONE);

        outerBox.setOrientation(vertical ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        outerBox.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            vertical ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));

        View first = (vertical && dockRight) ? outerDivider : scrollHost;
        View second = (vertical && dockRight) ? scrollHost : outerDivider;
        if (outerBox.getChildCount() != 2 || outerBox.getChildAt(0) != first || outerBox.getChildAt(1) != second) {
            outerBox.removeAllViews();
            outerBox.addView(first);
            outerBox.addView(second);
        }

        scrollHost.setLayoutParams(vertical
            ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        outerDivider.setLayoutParams(vertical
            ? new LinearLayout.LayoutParams(Math.max(1, dp(ctx, 1)), ViewGroup.LayoutParams.MATCH_PARENT)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1))));

        modBar.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        modBar.setGravity(vertical ? Gravity.CENTER_HORIZONTAL : Gravity.CENTER_VERTICAL);
        if (vertical) {
            modBar.setPadding(dp(ctx, 4), dp(ctx, 6), dp(ctx, 4), dp(ctx, 6));
        } else {
            int modPadV = dp(ctx, isLandscape ? 2 : 5);
            modBar.setPadding(dp(ctx, 8), modPadV, dp(ctx, 8), modPadV);
        }

        int btnW = vertical ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
        int btnH = dp(ctx, vertical ? 32 : (isLandscape ? 28 : 34));
        int btnPadH = dp(ctx, vertical ? 2 : 10);
        int btnMinW = vertical ? 0 : dp(ctx, 44);
        float textSp = vertical ? 10.5f : 11.5f;
        int gap = dp(ctx, 5);

        applyButtonLayout(unlockBtn, btnW, btnH, btnMinW, btnPadH, textSp, vertical, gap);
        for (int slot : BAR_SLOT_ORDER) {
            applyButtonLayout(slotBtns[slot], btnW, btnH, btnMinW, btnPadH, textSp, vertical, gap);
        }
        applyButtonLayout(escBtn, btnW, btnH, btnMinW, btnPadH, textSp, vertical, gap);
        applyButtonLayout(undoBtn, btnW, btnH, btnMinW, btnPadH, textSp, vertical, gap);
        applyButtonLayout(redoBtn, btnW, btnH, btnMinW, btnPadH, textSp, vertical, vertical ? gap : 0);

        LinearLayout.LayoutParams dlp = vertical
            ? new LinearLayout.LayoutParams(dp(ctx, 24), Math.max(1, dp(ctx, 1)))
            : new LinearLayout.LayoutParams(Math.max(1, dp(ctx, 1)), dp(ctx, isLandscape ? 16 : 20));
        if (vertical) {
            dlp.topMargin = dp(ctx, 2);
            dlp.bottomMargin = dp(ctx, 6);
        } else {
            dlp.setMarginStart(dp(ctx, 2));
            dlp.setMarginEnd(dp(ctx, 7));
        }
        modBarDivider.setLayoutParams(dlp);

        mirrorDivider.setVisibility(vertical ? View.VISIBLE : View.GONE);
        mirrorBtn.setVisibility(vertical ? View.VISIBLE : View.GONE);
        if (vertical) {
            LinearLayout.LayoutParams mdlp = new LinearLayout.LayoutParams(dp(ctx, 24), Math.max(1, dp(ctx, 1)));
            mdlp.topMargin = dp(ctx, 2);
            mdlp.bottomMargin = dp(ctx, 6);
            mirrorDivider.setLayoutParams(mdlp);
            mirrorBtn.setText(dockRight ? "\u2190" : "\u2192");
            mirrorBtn.setContentDescription(I18n.t(
                dockRight ? S.ext_mod_bar_move_left : S.ext_mod_bar_move_right));
            applyButtonLayout(mirrorBtn, btnW, btnH, 0, btnPadH, 13f, true, 0);
        }
        updateGestureExclusion();
    }

    private static void applyButtonLayout(TextView btn, int w, int h, int minW, int padH,
                                          float textSp, boolean vertical, int trailingGap) {
        btn.setMinWidth(minW);
        btn.setPadding(padH, 0, padH, 0);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        if (vertical) lp.bottomMargin = trailingGap;
        else lp.setMarginEnd(trailingGap);
        btn.setLayoutParams(lp);
    }

    private void updateGestureExclusion() {
        if (!verticalMode) {
            setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            setSystemGestureExclusionRects(Collections.emptyList());
            return;
        }
        int maxH = dp(getContext(), 200);
        int top = h > maxH ? (h - maxH) / 2 : 0;
        int bottom = Math.min(h, top + maxH);
        setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, top, w, bottom)));
    }

    void cancelPendingTimers() {
        binder.cancelPendingTimers();
    }

    void cancelActiveTouchesForDim(long nowMs) {
        binder.cancelActiveTouchesIntoLogic(nowMs);
    }
}
