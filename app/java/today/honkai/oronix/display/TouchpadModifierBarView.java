package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.input.ModifierBarTouchBinder;
import today.honkai.oronix.input.ModifierRailLogic;

/**
 * Horizontal OLED modifier & MMB bar (Unlock + Shift/Ctrl/Alt/Super/MMB + Esc/Undo/Redo)
 * for TouchpadControllerActivity, wired through ModifierBarTouchBinder.
 */
final class TouchpadModifierBarView extends DimWakeContainer {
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
    private final LinearLayout modBar;
    private final View modBarDivider;
    private final TextView unlockBtn;
    private final TextView[] slotBtns = new TextView[ModifierRailLogic.SLOT_COUNT];
    private final TextView escBtn;
    private final TextView undoBtn;
    private final TextView redoBtn;

    TouchpadModifierBarView(Context ctx, DimHost dimHost, ModifierRailLogic railLogic,
                            ModifierBarTouchBinder.StylusNearProbe stylusNearProbe) {
        super(ctx, dimHost, false, false);
        setBackgroundColor(COLOR_BG_OLED);
        setMotionEventSplittingEnabled(true);
        setFocusable(false);
        setFocusableInTouchMode(false);

        this.binder = new ModifierBarTouchBinder(
            this, railLogic, stylusNearProbe,
            COLOR_BTN_OFF, COLOR_BTN_STROKE, COLOR_BTN_PRESSED,
            dp(ctx, 1), dp(ctx, 2));

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(COLOR_BG_OLED);
        col.setMotionEventSplittingEnabled(true);
        col.setFocusable(false);
        col.setFocusableInTouchMode(false);

        HorizontalScrollView modScroll = new HorizontalScrollView(ctx);
        modScroll.setHorizontalScrollBarEnabled(false);
        modScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        modScroll.setFocusable(false);
        modScroll.setFocusableInTouchMode(false);
        modScroll.setMotionEventSplittingEnabled(true);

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
        LinearLayout.LayoutParams unlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 34));
        unlp.setMarginEnd(dp(ctx, 5));
        modBar.addView(unlockBtn, unlp);

        int[] barLabels = {
            S.wl_rail_shift, S.wl_rail_ctrl, S.wl_rail_alt, S.wl_rail_super, S.wl_rail_mmb
        };
        for (int i = 0; i < BAR_SLOT_ORDER.length; i++) {
            int slot = BAR_SLOT_ORDER[i];
            TextView btn = buildModButton(ctx, I18n.t(barLabels[i]));
            binder.bindSlotButton(slot, btn);
            slotBtns[slot] = btn;
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 34));
            blp.setMarginEnd(dp(ctx, 5));
            modBar.addView(btn, blp);
        }

        modBarDivider = new View(ctx);
        modBarDivider.setBackgroundColor(0x33FFFFFF);
        modBarDivider.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(ctx, 1), dp(ctx, 20));
        dlp.setMarginStart(dp(ctx, 2));
        dlp.setMarginEnd(dp(ctx, 7));
        modBar.addView(modBarDivider, dlp);

        escBtn = buildModButton(ctx, I18n.t(S.wl_rail_esc));
        binder.bindInstantButton(escBtn, railLogic::onEscTap);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 34));
        elp.setMarginEnd(dp(ctx, 5));
        modBar.addView(escBtn, elp);

        undoBtn = buildModButton(ctx, I18n.t(S.wl_rail_undo));
        binder.bindUndoButton(undoBtn);
        LinearLayout.LayoutParams ublp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 34));
        ublp.setMarginEnd(dp(ctx, 5));
        modBar.addView(undoBtn, ublp);

        redoBtn = buildModButton(ctx, I18n.t(S.wl_rail_redo));
        binder.bindInstantButton(redoBtn, railLogic::onRedoTap);
        modBar.addView(redoBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 34)));

        modScroll.addView(modBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(modScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(makeDivider(ctx, COLOR_HAIRLINE));

        addView(col, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static TextView buildModButton(Context ctx, String label) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextColor(0xFFE5E7EB);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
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

    void syncDensity(boolean isLandscape) {
        Context ctx = getContext();
        int modPadV = dp(ctx, isLandscape ? 2 : 5);
        modBar.setPadding(dp(ctx, 8), modPadV, dp(ctx, 8), modPadV);
        int modBtnH = dp(ctx, isLandscape ? 28 : 34);
        TextView[] modBtns = { unlockBtn, escBtn, undoBtn, redoBtn };
        for (TextView btn : modBtns) {
            setViewHeight(btn, modBtnH);
        }
        for (int slot : BAR_SLOT_ORDER) {
            setViewHeight(slotBtns[slot], modBtnH);
        }
        setViewHeight(modBarDivider, dp(ctx, isLandscape ? 16 : 20));
    }

    void cancelPendingTimers() {
        binder.cancelPendingTimers();
    }

    void cancelActiveTouchesForDim(long nowMs) {
        binder.cancelActiveTouchesIntoLogic(nowMs);
    }

    private static void setViewHeight(View v, int heightPx) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != heightPx) {
            lp.height = heightPx;
            v.setLayoutParams(lp);
        }
    }
}
