package today.honkai.oronix.input;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Lightweight in-window floating IME action menu attached directly inside the host Activity's
 * window hierarchy (never steals window focus, so Linux text inputs stay focused and
 * InputMethodManager.showInputMethodPicker() / showSoftIme() succeed reliably).
 */
final class ImeActionMenu {
    interface Listener {
        void onActionSelected(ImePolicyLogic.ImeAction action);
    }

    private FrameLayout scrim;

    boolean isShowing() {
        return scrim != null;
    }

    void dismiss() {
        if (scrim == null) return;
        FrameLayout s = scrim;
        scrim = null;
        ViewParent p = s.getParent();
        if (p instanceof ViewGroup) {
            ((ViewGroup) p).removeView(s);
        }
    }

    void show(Activity act, View hostRoot, View anchor,
              int bottomOverlayInsetPx,
              ImePolicyLogic.ImeLevel level,
              ImePolicyLogic.UserOverride override,
              boolean softVisible,
              boolean bound,
              Listener listener) {
        dismiss();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        FrameLayout container = resolveContainer(act, hostRoot);
        if (container == null) return;

        Context ctx = act;
        FrameLayout overlay = new FrameLayout(ctx);
        overlay.setClickable(true);
        overlay.setFocusable(false);
        overlay.setFocusableInTouchMode(false);
        overlay.setElevation(dp(ctx, 16));
        overlay.setBackgroundColor(0x00000000);
        overlay.setOnClickListener(v -> dismiss());

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setFocusable(false);
        card.setFocusableInTouchMode(false);
        card.setPadding(0, dp(ctx, 6), 0, dp(ctx, 6));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF2181B20);
        cardBg.setCornerRadius(dp(ctx, 14));
        cardBg.setStroke(dp(ctx, 1), 0x33FFFFFF);
        card.setBackground(cardBg);
        card.setElevation(dp(ctx, 8));

        /* Status header */
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(ctx, 14), dp(ctx, 6), dp(ctx, 14), dp(ctx, 8));
        String statusTitle;
        if (softVisible || level == ImePolicyLogic.ImeLevel.SHOW) {
            statusTitle = I18n.t(S.wayland_ime_menu_title_show);
        } else if (bound || level == ImePolicyLogic.ImeLevel.BRIDGE) {
            statusTitle = I18n.t(S.wayland_ime_menu_title_bridge);
        } else {
            statusTitle = I18n.t(S.wayland_ime_menu_title_direct);
        }
        TextView titleTv = new TextView(ctx);
        titleTv.setText(statusTitle);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        titleTv.setTextColor(0xFF9CA3AF);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(titleTv, tlp);

        if (override != null && override != ImePolicyLogic.UserOverride.AUTO) {
            TextView pill = new TextView(ctx);
            pill.setText(I18n.t(S.wayland_ime_menu_override_tag));
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            pill.setTextColor(0xFF93C5FD);
            pill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setColor(0x332563EB);
            pillBg.setCornerRadius(dp(ctx, 6));
            pill.setBackground(pillBg);
            pill.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.setMarginStart(dp(ctx, 8));
            header.addView(pill, plp);
        }
        card.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View div = new View(ctx);
        div.setBackgroundColor(0x1FFFFFFF);
        card.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        /* Action 1: Toggle soft keyboard panel (L2) */
        boolean showHideSoft = softVisible || (level == ImePolicyLogic.ImeLevel.SHOW && override == ImePolicyLogic.UserOverride.PIN_SHOW);
        addActionRow(ctx, card,
            I18n.t(showHideSoft ? S.wayland_ime_act_hide_soft : S.wayland_ime_act_show_soft),
            0xFFF3F4F6, () -> select(listener, ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI));

        /* Action 2: Toggle Android IME bridge / Direct Linux (L1) */
        addActionRow(ctx, card,
            I18n.t(bound ? S.wayland_ime_act_disable_bridge : S.wayland_ime_act_enable_bridge),
            0xFFF3F4F6, () -> select(listener, ImePolicyLogic.ImeAction.TOGGLE_BRIDGE));

        /* Action 3: System Android IME switcher dialog */
        addActionRow(ctx, card,
            I18n.t(S.wayland_ime_act_picker),
            0xFFF3F4F6, () -> select(listener, ImePolicyLogic.ImeAction.SHOW_IME_PICKER));

        /* Action 4: Restore automatic policy (only shown while manually pinned) */
        if (override != null && override != ImePolicyLogic.UserOverride.AUTO) {
            View div2 = new View(ctx);
            div2.setBackgroundColor(0x1FFFFFFF);
            card.addView(div2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
            addActionRow(ctx, card,
                I18n.t(S.wayland_ime_act_reset_auto),
                0xFF93C5FD, () -> select(listener, ImePolicyLogic.ImeAction.RESET_AUTO));
        }

        int maxW = dp(ctx, 272);
        int minW = dp(ctx, 224);
        card.setMinimumWidth(minW);
        int cw = container.getWidth();
        int ch = container.getHeight();
        int availW = cw > 0 ? Math.min(maxW, Math.max(minW, cw - dp(ctx, 24))) : maxW;
        card.measure(
            View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(ch > 0 ? ch : dp(ctx, 400), View.MeasureSpec.AT_MOST));
        int cardW = Math.max(minW, card.getMeasuredWidth());
        int cardH = card.getMeasuredHeight();

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.TOP | Gravity.START;
        positionCard(ctx, container, anchor, bottomOverlayInsetPx, cardW, cardH, clp);

        overlay.addView(card, clp);
        container.addView(overlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scrim = overlay;
    }

    private void select(Listener listener, ImePolicyLogic.ImeAction action) {
        dismiss();
        if (listener != null) listener.onActionSelected(action);
    }

    private static void addActionRow(Context ctx, LinearLayout parent, String label,
                                     int textColor, Runnable onClick) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTextColor(textColor);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setMinHeight(dp(ctx, 44));
        tv.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        tv.setBackground(new RippleDrawable(
            ColorStateList.valueOf(0x28FFFFFF), null, new ColorDrawable(Color.WHITE)));
        tv.setOnClickListener(v -> onClick.run());
        parent.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static void positionCard(Context ctx, FrameLayout container, View anchor,
                                     int bottomOverlayInsetPx, int cardW, int cardH,
                                     FrameLayout.LayoutParams clp) {
        int m = dp(ctx, 12);
        int gap = dp(ctx, 8);
        int cw = container.getWidth();
        int ch = container.getHeight();
        int leftBound = container.getPaddingLeft() + m;
        int topBound = container.getPaddingTop() + m;
        int rightBound = Math.max(leftBound + cardW, cw - container.getPaddingRight() - m);
        int bottomPad = Math.max(container.getPaddingBottom(), bottomOverlayInsetPx);
        int bottomBound = Math.max(topBound + cardH, ch - bottomPad - m);

        int x, y;
        if (anchor != null && anchor.isAttachedToWindow() && anchor.getWidth() > 0 && cw > 0 && ch > 0) {
            int[] cLoc = new int[2];
            int[] aLoc = new int[2];
            container.getLocationInWindow(cLoc);
            anchor.getLocationInWindow(aLoc);
            int aLeft = aLoc[0] - cLoc[0];
            int aTop = aLoc[1] - cLoc[1];
            int aRight = aLeft + anchor.getWidth();
            int aBottom = aTop + anchor.getHeight();

            /* Align card edge near anchor; prefer opening above anchor, else below. */
            if (aLeft + anchor.getWidth() / 2 >= cw / 2) {
                x = aRight - cardW;
            } else {
                x = aLeft;
            }
            if (aTop - gap - cardH >= topBound) {
                y = aTop - gap - cardH;
            } else {
                y = aBottom + gap;
            }
        } else {
            x = Math.max(leftBound, (cw - cardW) / 2);
            y = Math.max(topBound, bottomBound - cardH);
        }

        clp.leftMargin = Math.max(leftBound, Math.min(rightBound - cardW, x));
        clp.topMargin = Math.max(topBound, Math.min(bottomBound - cardH, y));
    }

    private static FrameLayout resolveContainer(Activity act, View hostRoot) {
        if (hostRoot instanceof FrameLayout) return (FrameLayout) hostRoot;
        View content = act.findViewById(android.R.id.content);
        return content instanceof FrameLayout ? (FrameLayout) content : null;
    }

    private static int dp(Context ctx, float v) {
        return Math.max(1, Math.round(v * ctx.getResources().getDisplayMetrics().density));
    }
}
