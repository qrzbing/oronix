package today.honkai.oronix.display;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.ui.UiKit;

/**
 * Self-contained audio output selector dropdown popup anchored below TouchpadTopBarView.
 */
final class AudioOutputMenuPopup {
    interface Host {
        Activity getActivity();
        View getRootView();
        View getTopBarView();
        View getAnchorButton();
        void onBeforeShow();
        void onAudioStateRefreshed();
        void onOpenAudioSettings();
    }

    private final Host host;

    private PopupWindow activeMenu;
    private FrameLayout activeCard;
    private LinearLayout activeContent;
    private String lastSignature;
    private int activeWidth = 0;
    private int activeX = 0;
    private int activeAnchorY = 0;
    private int activeMaxH = 0;

    AudioOutputMenuPopup(Host host) {
        this.host = host;
    }

    boolean isShowing() {
        return activeMenu != null && activeMenu.isShowing();
    }

    void toggle() {
        if (isShowing()) {
            dismiss();
            return;
        }
        show();
    }

    void dismiss() {
        PopupWindow pw = activeMenu;
        activeMenu = null;
        activeCard = null;
        activeContent = null;
        lastSignature = null;
        if (pw != null) {
            try {
                if (pw.isShowing()) pw.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    void show() {
        Activity act = host.getActivity();
        View root = host.getRootView();
        View topBar = host.getTopBarView();
        View audioBtn = host.getAnchorButton();
        if (act == null || audioBtn == null || topBar == null || root == null
                || !root.isAttachedToWindow() || root.getWindowToken() == null
                || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        host.onBeforeShow();
        dismiss();

        AudioOutputController.getInstance().refreshNow(act);
        host.onAudioStateRefreshed();

        int rootW = root.getWidth() > 0 ? root.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(act, 280), Math.max(dp(act, 224), rootW - dp(act, 24)));

        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : root;
        int winW = decor.getWidth() > 0 ? decor.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : act.getResources().getDisplayMetrics().heightPixels;

        int[] topLoc = new int[2];
        topBar.getLocationInWindow(topLoc);
        int anchorBottom = topLoc[1] + topBar.getHeight();
        int[] btnLoc = new int[2];
        audioBtn.getLocationInWindow(btnLoc);

        int margin = dp(act, 10);
        int gap = dp(act, 6);
        int maxPopH = Math.max(dp(act, 160), winH - root.getPaddingBottom() - anchorBottom - gap - margin);

        FrameLayout card = new FrameLayout(act);
        card.setBackground(DimWakeContainer.makeRoundBg(act, 0xF2161A24, 0x38FFFFFF, 16));
        card.setElevation(dp(act, 12));
        UiKit.clipRounded(card, dp(act, 16));

        ScrollView scroll = new ScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setFocusable(false);

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        lastSignature = computeSignature();
        populateContent(act, content);
        scroll.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxPopH, View.MeasureSpec.AT_MOST));
        int popH = Math.min(card.getMeasuredHeight(), maxPopH);

        int x = btnLoc[0] + audioBtn.getWidth() - cardWidth;
        int minX = root.getPaddingLeft() + margin;
        int maxX = Math.max(minX, winW - root.getPaddingRight() - cardWidth - margin);
        x = Math.max(minX, Math.min(maxX, x));
        int anchorY = anchorBottom + gap;
        int maxY = Math.max(root.getPaddingTop() + margin, winH - root.getPaddingBottom() - popH - margin);
        int y = Math.min(anchorY, maxY);

        PopupWindow pw = new PopupWindow(card, cardWidth, popH, true);
        pw.setFocusable(true);
        pw.setOutsideTouchable(true);
        pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pw.setElevation(dp(act, 12));
        pw.setOnDismissListener(() -> {
            if (activeMenu == pw) {
                activeMenu = null;
                activeCard = null;
                activeContent = null;
                lastSignature = null;
            }
        });

        activeMenu = pw;
        activeCard = card;
        activeContent = content;
        activeWidth = cardWidth;
        activeX = x;
        activeAnchorY = anchorY;
        activeMaxH = maxPopH;
        try {
            pw.showAtLocation(root, Gravity.NO_GRAVITY, x, y);
        } catch (Throwable ignored) {
            dismiss();
        }
    }

    void refreshIfShowing() {
        Activity act = host.getActivity();
        View root = host.getRootView();
        PopupWindow pw = activeMenu;
        if (act == null || act.isFinishing() || act.isDestroyed()
                || root == null || !root.isAttachedToWindow()
                || pw == null || !pw.isShowing()
                || activeCard == null || activeContent == null) {
            return;
        }
        String sig = computeSignature();
        if (sig.equals(lastSignature)) return;
        lastSignature = sig;
        populateContent(act, activeContent);
        activeCard.measure(
            View.MeasureSpec.makeMeasureSpec(activeWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(activeMaxH, View.MeasureSpec.AT_MOST));
        int newPopH = Math.min(activeCard.getMeasuredHeight(), activeMaxH);
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : root;
        int winH = decor.getHeight() > 0 ? decor.getHeight() : act.getResources().getDisplayMetrics().heightPixels;
        int margin = dp(act, 10);
        int maxY = Math.max(root.getPaddingTop() + margin, winH - root.getPaddingBottom() - newPopH - margin);
        int newY = Math.min(activeAnchorY, maxY);
        try {
            pw.update(activeX, newY, activeWidth, newPopH);
        } catch (Throwable ignored) {
            dismiss();
        }
    }

    private String computeSignature() {
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean isOverridden = res != null && res.routeOverridden;
        boolean isActive = res != null && res.hasActiveStreams;
        int status = res != null ? res.status : AudioOutputLogic.STATUS_AUTO;
        int matchedId = (res != null && res.matchedDevice != null) ? res.matchedDevice.id : 0;
        int actualId = (res != null && res.actualDevice != null) ? res.actualDevice.id : 0;
        String actualLabel = aoc.currentActualRouteLabel();
        StringBuilder sb = new StringBuilder(128);
        sb.append(isOverridden ? '1' : '0')
            .append('|').append(isActive ? '1' : '0')
            .append('|').append(status)
            .append('|').append(matchedId)
            .append('|').append(actualId)
            .append('|').append(actualLabel)
            .append('|').append(pref != null ? pref.mode : "")
            .append('|').append(pref != null ? pref.deviceKey : "")
            .append('|').append(pref != null ? pref.deviceLabel : "");
        if (devices != null) {
            sb.append('|').append(devices.size());
            for (AudioOutputLogic.DeviceSpec d : devices) {
                sb.append(';').append(d.id)
                    .append(',').append(d.type)
                    .append(',').append(AudioOutputController.devicePrimaryLabel(d))
                    .append(',').append(AudioOutputController.deviceSubtitle(d));
            }
        }
        return sb.toString();
    }

    private void populateContent(Activity act, LinearLayout content) {
        content.removeAllViews();
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        String actualLabel = aoc.currentActualRouteLabel();

        boolean isOverridden = res != null && res.routeOverridden;
        boolean isOffline = res != null && res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED;
        boolean isMatched = res != null && res.status == AudioOutputLogic.STATUS_MATCHED;
        boolean isActive = res != null && res.hasActiveStreams;

        /* 1. Header */
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));

        ImageView hIcon = new ImageView(act);
        hIcon.setImageResource(R.drawable.ic_audio);
        int iconTint = (isOverridden || isOffline) ? 0xFFFBBF24
            : (isMatched ? 0xFF93C5FD : 0xFFE5E7EB);
        hIcon.setImageTintList(ColorStateList.valueOf(iconTint));
        LinearLayout.LayoutParams hilp = new LinearLayout.LayoutParams(dp(act, 20), dp(act, 20));
        hilp.setMarginEnd(dp(act, 10));
        header.addView(hIcon, hilp);

        LinearLayout hText = new LinearLayout(act);
        hText.setOrientation(LinearLayout.VERTICAL);

        TextView hTitle = new TextView(act);
        hTitle.setText(I18n.t(S.audio_menu_title));
        hTitle.setTextColor(Color.WHITE);
        hTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hTitle.setTypeface(Typeface.DEFAULT_BOLD);
        hTitle.setSingleLine(true);
        hTitle.setEllipsize(TextUtils.TruncateAt.END);
        hTitle.setIncludeFontPadding(false);
        hText.addView(hTitle);

        String statusText;
        int statusColor;
        if (isOverridden) {
            statusText = !actualLabel.isEmpty()
                ? I18n.t(S.audio_status_overridden, actualLabel)
                : I18n.t(S.audio_status_overridden_generic);
            statusColor = 0xFFFBBF24;
        } else if (isOffline) {
            statusText = I18n.t(S.audio_status_offline_wait, AudioOutputController.savedPreferenceDisplayLabel(pref));
            statusColor = 0xFFFBBF24;
        } else if (isActive && !actualLabel.isEmpty()) {
            statusText = I18n.t(S.audio_status_playing_on, actualLabel);
            statusColor = 0xFF86EFAC;
        } else {
            statusText = I18n.t(S.audio_menu_instant_hint);
            statusColor = 0xFF9CA3AF;
        }
        TextView hSub = new TextView(act);
        hSub.setText(statusText);
        hSub.setTextColor(statusColor);
        hSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        hSub.setMaxLines(2);
        hSub.setEllipsize(TextUtils.TruncateAt.END);
        hSub.setIncludeFontPadding(false);
        LinearLayout.LayoutParams hslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hslp.topMargin = dp(act, 3);
        hText.addView(hSub, hslp);

        header.addView(hText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        content.addView(header);
        content.addView(DimWakeContainer.makeDivider(act, 0x22FFFFFF));

        /* 2. Auto (Follow System) */
        boolean autoSelected = pref == null || pref.isAuto();
        content.addView(buildOptionRow(act,
            I18n.t(S.audio_auto_title), "", autoSelected, false, false, () -> {
                aoc.selectAuto(act);
                Toast.makeText(act, I18n.t(S.audio_toast_switched, I18n.t(S.audio_auto_title)),
                    Toast.LENGTH_SHORT).show();
                dismiss();
            }));

        /* 3. Connected usable output devices (Built-in Speaker first) */
        content.addView(DimWakeContainer.makeDivider(act, 0x22FFFFFF));
        if (devices == null || devices.isEmpty()) {
            TextView emptyTv = new TextView(act);
            emptyTv.setText(I18n.t(S.audio_no_devices_short));
            emptyTv.setTextColor(0xFF9CA3AF);
            emptyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            emptyTv.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
            content.addView(emptyTv);
        } else {
            for (AudioOutputLogic.DeviceSpec d : devices) {
                final String label = AudioOutputController.devicePrimaryLabel(d);
                final String sub = AudioOutputController.deviceSubtitle(d);
                boolean selected = !autoSelected && res != null && res.matchedDevice != null
                    && res.matchedDevice.id == d.id;
                boolean isLive = isActive && res.actualDevice != null && res.actualDevice.id == d.id;
                content.addView(buildOptionRow(act,
                    label, sub, selected, isLive, selected && isOverridden, () -> {
                        aoc.selectDevice(act, d);
                        Toast.makeText(act, I18n.t(S.audio_toast_switched, label),
                            Toast.LENGTH_SHORT).show();
                        dismiss();
                    }));
            }
        }

        /* 4. Footer: Audio settings… */
        content.addView(DimWakeContainer.makeDivider(act, 0x22FFFFFF));
        LinearLayout footer = new LinearLayout(act);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setMinimumHeight(dp(act, 40));
        footer.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
        footer.setBackground(UiKit.rippleRound(act, Color.TRANSPARENT, 0x26FFFFFF, 0f));
        footer.setClickable(true);

        ImageView fIcon = new ImageView(act);
        fIcon.setImageResource(R.drawable.ic_settings);
        fIcon.setImageTintList(ColorStateList.valueOf(0xFF9CA3AF));
        LinearLayout.LayoutParams filp = new LinearLayout.LayoutParams(dp(act, 15), dp(act, 15));
        filp.setMarginEnd(dp(act, 10));
        footer.addView(fIcon, filp);

        TextView fLabel = new TextView(act);
        fLabel.setText(I18n.t(S.audio_menu_settings));
        fLabel.setTextColor(0xFFD1D5DB);
        fLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        fLabel.setTypeface(UiKit.SANS_MED);
        fLabel.setSingleLine(true);
        fLabel.setEllipsize(TextUtils.TruncateAt.END);
        fLabel.setIncludeFontPadding(false);
        footer.addView(fLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        footer.setOnClickListener(v -> {
            dismiss();
            host.onOpenAudioSettings();
        });
        content.addView(footer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout buildOptionRow(Activity act, String title, String subtitle, boolean selected,
                                        boolean isLive, boolean warnTint, Runnable onClick) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(act, 42));
        row.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
        int bgColor = selected ? (warnTint ? 0x24F59E0B : 0x223B82F6) : Color.TRANSPARENT;
        row.setBackground(UiKit.rippleRound(act, bgColor, 0x26FFFFFF, 0f));
        row.setClickable(true);

        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(act);
        t.setText(title);
        t.setTextColor(selected ? Color.WHITE : 0xFFF3F4F6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        t.setTypeface(selected ? Typeface.DEFAULT_BOLD : UiKit.SANS_MED);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        texts.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(act);
            sub.setText(subtitle);
            sub.setTextColor(0xFF9CA3AF);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setIncludeFontPadding(false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(act, 2);
            texts.addView(sub, slp);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isLive) {
            TextView livePill = new TextView(act);
            livePill.setText(I18n.t(S.audio_badge_live));
            livePill.setTextColor(0xFFBBF7D0);
            livePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            livePill.setTypeface(Typeface.DEFAULT_BOLD);
            livePill.setSingleLine(true);
            livePill.setIncludeFontPadding(false);
            livePill.setPadding(dp(act, 7), dp(act, 2), dp(act, 7), dp(act, 2));
            livePill.setBackground(DimWakeContainer.makeRoundBg(act, 0x2E22C55E, 0x804ADE80, 999));
            LinearLayout.LayoutParams lplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lplp.setMarginStart(dp(act, 8));
            row.addView(livePill, lplp);
        }

        if (selected) {
            ImageView chk = new ImageView(act);
            chk.setImageResource(R.drawable.ic_check);
            chk.setImageTintList(ColorStateList.valueOf(warnTint ? 0xFFFBBF24 : 0xFF60A5FA));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(act, 16), dp(act, 16));
            clp.setMarginStart(dp(act, 8));
            row.addView(chk, clp);
        }

        row.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        row.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private static int dp(Activity act, int v) {
        return DimWakeContainer.dp(act, v);
    }
}
