package today.honkai.oronix.display;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.ui.UiKit;

/**
 * Self-contained long-press context menu popup for window tiles in TouchpadDockView.
 * Positions itself opposite the active dock edge (top/bottom/left/right) and clamps to window insets.
 */
final class DockWindowContextMenu {
    interface Host {
        Activity getActivity();
        View getRootView();
        View getDockCapsuleView();
        String getDockPos();
        void onBeforeShow();
        void onSwitchToWindow(int winId);
        void onCloseWindow(int winId);
    }

    private final Host host;
    private PopupWindow activeMenu;

    DockWindowContextMenu(Host host) {
        this.host = host;
    }

    boolean isShowing() {
        return activeMenu != null && activeMenu.isShowing();
    }

    void dismiss() {
        PopupWindow pw = activeMenu;
        activeMenu = null;
        if (pw != null) {
            try {
                if (pw.isShowing()) pw.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    void show(View anchor, WaylandServer.WindowSnapshot w, ExternalDisplayLogic.DockWindowInfo info) {
        Activity act = host.getActivity();
        View root = host.getRootView();
        if (act == null || anchor == null || w == null || info == null || root == null
                || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        dismiss();
        host.onBeforeShow();

        int rootW = root.getWidth() > 0 ? root.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(act, 264), Math.max(dp(act, 208), rootW - dp(act, 24)));

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(DimWakeContainer.makeRoundBg(act, 0xF2161A24, 0x38FFFFFF, 16));
        card.setElevation(dp(act, 12));
        UiKit.clipRounded(card, dp(act, 16));

        /* 1. Header: 24dp rounded icon + full title (maxLines=2) + optional appId & violet modal pill */
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));

        ImageView hIcon = new ImageView(act);
        Bitmap bmp = w.icon != null
            ? w.icon
            : AppCatalog.getOrMakeMonogram(ExternalDisplayLogic.dockMonogramSeed(info), dp(act, 40));
        hIcon.setImageBitmap(bmp);
        hIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        UiKit.clipRounded(hIcon, dp(act, 6));
        LinearLayout.LayoutParams hilp = new LinearLayout.LayoutParams(dp(act, 24), dp(act, 24));
        hilp.setMarginEnd(dp(act, 10));
        header.addView(hIcon, hilp);

        LinearLayout hText = new LinearLayout(act);
        hText.setOrientation(LinearLayout.VERTICAL);

        String fullTitle = !w.title.isEmpty() ? w.title
            : (!w.appId.isEmpty() ? w.appId : ("Linux #" + w.winId));
        TextView hTitle = new TextView(act);
        hTitle.setText(fullTitle);
        hTitle.setTextColor(Color.WHITE);
        hTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hTitle.setTypeface(Typeface.DEFAULT_BOLD);
        hTitle.setMaxLines(2);
        hTitle.setEllipsize(TextUtils.TruncateAt.END);
        hTitle.setIncludeFontPadding(false);
        hText.addView(hTitle);

        boolean hasAppId = !w.appId.isEmpty();
        if (hasAppId || info.isModal) {
            LinearLayout metaRow = new LinearLayout(act);
            metaRow.setOrientation(LinearLayout.HORIZONTAL);
            metaRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mrlp.topMargin = dp(act, 3);

            if (hasAppId) {
                TextView aidTv = new TextView(act);
                aidTv.setText(w.appId);
                aidTv.setTextColor(0xFF9CA3AF);
                aidTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                aidTv.setSingleLine(true);
                aidTv.setEllipsize(TextUtils.TruncateAt.END);
                aidTv.setIncludeFontPadding(false);
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    info.isModal ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    info.isModal ? 1f : 0f);
                if (info.isModal) alp.setMarginEnd(dp(act, 6));
                metaRow.addView(aidTv, alp);
            }
            if (info.isModal) {
                TextView badge = new TextView(act);
                badge.setText(I18n.t(S.tasks_badge_modal_win));
                badge.setTextColor(0xFFEDE9FE);
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setSingleLine(true);
                badge.setIncludeFontPadding(false);
                badge.setPadding(dp(act, 6), dp(act, 2), dp(act, 6), dp(act, 2));
                badge.setBackground(DimWakeContainer.makeRoundBg(act, 0xFF6D28D9, 0xFFA78BFA, 999));
                metaRow.addView(badge, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            hText.addView(metaRow, mrlp);
        }
        header.addView(hText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(header);
        card.addView(DimWakeContainer.makeDivider(act, 0x22FFFFFF));

        /* 2. Action rows (DOCK_GROUP_WINDOW / DOCK_GROUP_DANGER), extensible loop */
        List<ExternalDisplayLogic.DockMenuAction> actions =
            ExternalDisplayLogic.buildDockWindowActions(info);
        int prevGroup = -1;
        for (int i = 0; i < actions.size(); i++) {
            final ExternalDisplayLogic.DockMenuAction menuAct = actions.get(i);
            String rowLabel;
            int rowIconRes;
            if (menuAct.id == ExternalDisplayLogic.DOCK_ACT_SWITCH) {
                rowLabel = I18n.t(S.ext_dock_switch);
                rowIconRes = R.drawable.ic_display;
            } else if (menuAct.id == ExternalDisplayLogic.DOCK_ACT_CLOSE) {
                rowLabel = I18n.t(S.tasks_close_win);
                rowIconRes = R.drawable.ic_close;
            } else {
                if (menuAct.payload.isEmpty()) continue;
                rowLabel = menuAct.payload;
                rowIconRes = 0;
            }
            if (prevGroup >= 0 && prevGroup != menuAct.group) {
                card.addView(DimWakeContainer.makeDivider(act, 0x22FFFFFF));
            }
            prevGroup = menuAct.group;

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(act, 42));
            row.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
            row.setBackground(UiKit.rippleRound(act, Color.TRANSPARENT,
                menuAct.destructive ? 0x33EF4444 : 0x26FFFFFF, 0f));
            row.setEnabled(menuAct.enabled);
            row.setClickable(menuAct.enabled);
            row.setAlpha(menuAct.enabled ? 1f : 0.45f);

            int fgColor = menuAct.destructive ? 0xFFF87171 : 0xFFF3F4F6;
            if (rowIconRes != 0) {
                ImageView rIcon = new ImageView(act);
                rIcon.setImageResource(rowIconRes);
                rIcon.setImageTintList(ColorStateList.valueOf(fgColor));
                LinearLayout.LayoutParams rilp = new LinearLayout.LayoutParams(dp(act, 16), dp(act, 16));
                rilp.setMarginEnd(dp(act, 10));
                row.addView(rIcon, rilp);
            }
            TextView rLabel = new TextView(act);
            rLabel.setText(rowLabel);
            rLabel.setTextColor(fgColor);
            rLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            rLabel.setTypeface(UiKit.SANS_MED);
            rLabel.setSingleLine(true);
            rLabel.setEllipsize(TextUtils.TruncateAt.END);
            rLabel.setIncludeFontPadding(false);
            row.addView(rLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (menuAct.id == ExternalDisplayLogic.DOCK_ACT_SWITCH && menuAct.checked) {
                TextView activePill = new TextView(act);
                activePill.setText(I18n.t(S.ext_dock_active));
                activePill.setTextColor(0xFFDBEAFE);
                activePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                activePill.setTypeface(Typeface.DEFAULT_BOLD);
                activePill.setSingleLine(true);
                activePill.setIncludeFontPadding(false);
                activePill.setPadding(dp(act, 7), dp(act, 2), dp(act, 7), dp(act, 2));
                activePill.setBackground(DimWakeContainer.makeRoundBg(act, 0x2E3B82F6, 0x8060A5FA, 999));
                LinearLayout.LayoutParams aplp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                aplp.setMarginStart(dp(act, 8));
                row.addView(activePill, aplp);
            }

            final int targetWinId = w.winId;
            row.setOnClickListener(v -> {
                dismiss();
                executeAction(menuAct, targetWinId);
            });
            card.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        PopupWindow pw = new PopupWindow(card, cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pw.setFocusable(true);
        pw.setOutsideTouchable(true);
        pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pw.setElevation(dp(act, 12));
        pw.setOnDismissListener(() -> {
            if (activeMenu == pw) activeMenu = null;
        });

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int popW = card.getMeasuredWidth();
        int popH = card.getMeasuredHeight();

        int[] ancLoc = new int[2];
        anchor.getLocationInWindow(ancLoc);
        int ancW = anchor.getWidth();
        int ancH = anchor.getHeight();

        View dockCapsule = host.getDockCapsuleView();
        int[] capLoc = new int[2];
        if (dockCapsule != null) dockCapsule.getLocationInWindow(capLoc);
        else { capLoc[0] = ancLoc[0]; capLoc[1] = ancLoc[1]; }
        int capW = dockCapsule != null ? dockCapsule.getWidth() : ancW;
        int capH = dockCapsule != null ? dockCapsule.getHeight() : ancH;

        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : root;
        int winW = decor.getWidth() > 0 ? decor.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : act.getResources().getDisplayMetrics().heightPixels;
        int margin = dp(act, 10);
        int gap = dp(act, 8);

        int x;
        int y;
        String normPos = ExternalDisplayLogic.normalizeDockPos(host.getDockPos());
        if (ExternalDisplayLogic.DOCK_POS_TOP.equals(normPos)) {
            x = ancLoc[0] + (ancW - popW) / 2;
            y = capLoc[1] + capH + gap;
        } else if (ExternalDisplayLogic.DOCK_POS_LEFT.equals(normPos)) {
            x = capLoc[0] + capW + gap;
            y = ancLoc[1] + (ancH - popH) / 2;
        } else if (ExternalDisplayLogic.DOCK_POS_RIGHT.equals(normPos)) {
            x = capLoc[0] - popW - gap;
            y = ancLoc[1] + (ancH - popH) / 2;
        } else {
            x = ancLoc[0] + (ancW - popW) / 2;
            y = capLoc[1] - popH - gap;
        }

        int minX = root.getPaddingLeft() + margin;
        int maxX = Math.max(minX, winW - root.getPaddingRight() - popW - margin);
        int minY = root.getPaddingTop() + margin;
        int maxY = Math.max(minY, winH - root.getPaddingBottom() - popH - margin);
        x = Math.max(minX, Math.min(maxX, x));
        y = Math.max(minY, Math.min(maxY, y));

        activeMenu = pw;
        pw.showAtLocation(root, Gravity.NO_GRAVITY, x, y);
    }

    private void executeAction(ExternalDisplayLogic.DockMenuAction act, int winId) {
        if (act == null || !act.enabled) return;
        if (act.id == ExternalDisplayLogic.DOCK_ACT_SWITCH) {
            host.onSwitchToWindow(winId);
        } else if (act.id == ExternalDisplayLogic.DOCK_ACT_CLOSE) {
            host.onCloseWindow(winId);
        }
    }

    private static int dp(Activity act, int v) {
        return DimWakeContainer.dp(act, v);
    }
}
