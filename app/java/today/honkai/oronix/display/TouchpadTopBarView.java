package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.input.ModifierBarTouchBinder;

/**
 * OLED top status & action bar for TouchpadControllerActivity.
 * Houses active window title, external display metrics, inline GPU/FPS HUD pill,
 * mouse capture & graphics-tablet status chips, audio output button, OLED dim toggle,
 * IME toggle, and exit pill.
 */
final class TouchpadTopBarView extends DimWakeContainer {
    private static final int COLOR_BG_OLED = 0xFF000000;
    private static final int COLOR_BTN_OFF = 0xFF161A22;
    private static final int COLOR_BTN_STROKE = 0xFF2B3140;

    interface Host {
        void onCapturePillClicked();
        void onTabletPillClicked();
        void onTabletPillLongClicked();
        void onAudioButtonClicked();
        void onAudioButtonLongClicked();
        void onDimButtonClicked();
        void onKbdButtonClicked();
        void onExitButtonClicked();
    }

    private final Host host;
    private final LinearLayout row;
    private final LinearLayout infoCol;
    private final TextView titleTv;
    private final TextView metricsTv;
    private final LinearLayout hudPill;
    private final GradientDrawable hudDotBg;
    private final TextView hudLabelTv;
    private final TextView capturePill;
    private final TextView tabletPill;
    private final ImageButton audioBtn;
    private final ImageButton dimBtn;
    private final ImageButton kbdBtn;
    private final TextView exitBtn;

    private boolean audioBtnSwallowingInvalid = false;

    TouchpadTopBarView(Context ctx, DimHost dimHost, Host host) {
        super(ctx, dimHost, false, false);
        this.host = host;

        setBackgroundColor(COLOR_BG_OLED);
        setFocusable(false);
        setFocusableInTouchMode(false);

        row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(COLOR_BG_OLED);
        row.setMinimumHeight(dp(ctx, 44));
        row.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4));
        row.setFocusable(false);
        row.setFocusableInTouchMode(false);

        infoCol = new LinearLayout(ctx);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setFocusable(false);
        infoCol.setFocusableInTouchMode(false);

        titleTv = new TextView(ctx);
        titleTv.setText(I18n.t(S.ext_no_window_short));
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleTv.setIncludeFontPadding(false);
        titleTv.setFocusable(false);
        infoCol.addView(titleTv);

        LinearLayout metaRow = new LinearLayout(ctx);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setFocusable(false);
        LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrlp.topMargin = dp(ctx, 2);

        metricsTv = new TextView(ctx);
        metricsTv.setText(ExternalDisplayController.getInstance().connectedDisplayLabel());
        metricsTv.setTextColor(0xFF9CA3AF);
        metricsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        metricsTv.setSingleLine(true);
        metricsTv.setEllipsize(TextUtils.TruncateAt.END);
        metricsTv.setIncludeFontPadding(false);
        metricsTv.setFocusable(false);
        metaRow.addView(metricsTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hudPill = new LinearLayout(ctx);
        hudPill.setOrientation(LinearLayout.HORIZONTAL);
        hudPill.setGravity(Gravity.CENTER_VERTICAL);
        hudPill.setFocusable(false);
        hudPill.setFocusableInTouchMode(false);
        hudPill.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2));
        hudPill.setBackground(makeRoundBg(ctx, 0xFF11151C, 0x33FFFFFF, 999));

        hudDotBg = new GradientDrawable();
        hudDotBg.setShape(GradientDrawable.OVAL);
        hudDotBg.setColor(HudPoller.COLOR_DOT_SHM);
        View dot = new View(ctx);
        dot.setBackground(hudDotBg);
        dot.setFocusable(false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(ctx, 5), dp(ctx, 5));
        dlp.setMarginEnd(dp(ctx, 4));
        hudPill.addView(dot, dlp);

        hudLabelTv = new TextView(ctx);
        hudLabelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hudLabelTv.setTypeface(Typeface.MONOSPACE);
        hudLabelTv.setTextColor(0xFFE5E7EB);
        hudLabelTv.setSingleLine(true);
        hudLabelTv.setIncludeFontPadding(false);
        hudLabelTv.setFocusable(false);
        hudPill.addView(hudLabelTv);

        hudPill.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMarginStart(dp(ctx, 6));
        metaRow.addView(hudPill, hlp);

        infoCol.addView(metaRow, mrlp);
        LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        iclp.setMarginEnd(dp(ctx, 6));
        row.addView(infoCol, iclp);

        capturePill = buildPill(ctx, "", 0xFF1A2233, 0xFF60A5FA, 0xFFDBEAFE);
        capturePill.setVisibility(View.GONE);
        capturePill.setOnClickListener(v -> host.onCapturePillClicked());
        LinearLayout.LayoutParams cplp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 30));
        cplp.setMarginEnd(dp(ctx, 4));
        row.addView(capturePill, cplp);

        tabletPill = buildPill(ctx, "", 0xFF161D2C, 0xFF475569, 0xFFCBD5E1);
        tabletPill.setVisibility(View.GONE);
        tabletPill.setOnClickListener(v -> host.onTabletPillClicked());
        tabletPill.setOnLongClickListener(v -> {
            host.onTabletPillLongClicked();
            return true;
        });
        LinearLayout.LayoutParams tplp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 30));
        tplp.setMarginEnd(dp(ctx, 4));
        row.addView(tabletPill, tplp);

        audioBtn = buildIconButton(ctx, R.drawable.ic_audio, I18n.t(S.audio_menu_title));
        audioBtn.setOnTouchListener((v, ev) -> handleAudioBtnTouch(v, ev));
        audioBtn.setOnClickListener(v -> host.onAudioButtonClicked());
        audioBtn.setOnLongClickListener(v -> {
            host.onAudioButtonLongClicked();
            return true;
        });
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(dp(ctx, 34), dp(ctx, 34));
        ablp.setMarginEnd(dp(ctx, 4));
        row.addView(audioBtn, ablp);

        dimBtn = buildIconButton(ctx, R.drawable.ic_dim, I18n.t(S.ext_dim_on));
        dimBtn.setOnClickListener(v -> host.onDimButtonClicked());
        LinearLayout.LayoutParams dblp = new LinearLayout.LayoutParams(dp(ctx, 34), dp(ctx, 34));
        dblp.setMarginEnd(dp(ctx, 4));
        row.addView(dimBtn, dblp);

        kbdBtn = buildIconButton(ctx, R.drawable.ic_keyboard, I18n.t(S.wayland_ime_show));
        kbdBtn.setOnClickListener(v -> host.onKbdButtonClicked());
        LinearLayout.LayoutParams kblp = new LinearLayout.LayoutParams(dp(ctx, 34), dp(ctx, 34));
        kblp.setMarginEnd(dp(ctx, 4));
        row.addView(kbdBtn, kblp);

        exitBtn = buildPill(ctx, I18n.t(S.ext_exit_phone), 0xFF28171B, 0xFF7F1D1D, 0xFFFCA5A5);
        exitBtn.setOnClickListener(v -> host.onExitButtonClicked());
        row.addView(exitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 30)));

        addView(row, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    static TextView buildPill(Context ctx, String text, int bgColor, int strokeColor, int textColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        tv.setBackground(makeRoundBg(ctx, bgColor, strokeColor, 999));
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        return tv;
    }

    private static ImageButton buildIconButton(Context ctx, int iconRes, String desc) {
        ImageButton btn = new ImageButton(ctx);
        btn.setImageResource(iconRes);
        btn.setColorFilter(0xFFE5E7EB);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(ctx, 8);
        btn.setPadding(pad, pad, pad, pad);
        btn.setBackground(makeRoundBg(ctx, COLOR_BTN_OFF, COLOR_BTN_STROKE, 10));
        btn.setContentDescription(desc);
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        return btn;
    }

    ImageButton getAudioButton() {
        return audioBtn;
    }

    void performTabletPillHaptic() {
        tabletPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    void setTitleText(String text) {
        titleTv.setText(text);
    }

    void setMetricsFromSpec(ExternalDisplayLogic.DisplaySpec display,
                            ExternalDisplayLogic.ExternalViewport viewport,
                            float refreshHz) {
        String label;
        if (viewport != null && viewport.effectivePhysW() > 0 && viewport.effectivePhysH() > 0) {
            int hz = Math.round(refreshHz > 0f ? refreshHz
                : (display != null && display.refreshHz > 0f ? display.refreshHz : 60f));
            label = viewport.effectivePhysW() + "\u00d7" + viewport.effectivePhysH() + " \u00b7 " + hz + "Hz";
        } else if (display != null) {
            label = display.shortLabel();
        } else {
            label = ExternalDisplayController.getInstance().connectedDisplayLabel();
        }
        metricsTv.setText(label);
    }

    void setHudVisible(boolean visible) {
        hudPill.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void setHudText(String text) {
        hudLabelTv.setText(text);
    }

    void setHudDotColor(int color) {
        hudDotBg.setColor(color);
    }

    void syncCaptureChip(boolean mouseSeen, boolean pointerCaptureActive, boolean guestPointerLocked) {
        boolean show = mouseSeen || pointerCaptureActive || guestPointerLocked;
        capturePill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        Context ctx = getContext();
        GradientDrawable bg = (GradientDrawable) capturePill.getBackground();
        if (guestPointerLocked) {
            capturePill.setText(I18n.t(S.ext_cap_locked));
            bg.setColor(0xFF3B2608);
            bg.setStroke(dp(ctx, 1), 0xFFFBBF24);
            capturePill.setTextColor(0xFFFDE68A);
        } else if (pointerCaptureActive) {
            capturePill.setText(I18n.t(S.ext_cap_captured));
            bg.setColor(0xFF0E3A36);
            bg.setStroke(dp(ctx, 1), 0xFF2DD4BF);
            capturePill.setTextColor(0xFFCCFBF1);
        } else {
            capturePill.setText(I18n.t(S.ext_cap_paused));
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(ctx, 1), COLOR_BTN_STROKE);
            capturePill.setTextColor(0xFFD1D5DB);
        }
    }

    void syncTabletPill(boolean show, boolean penOnly, boolean tabletActive, boolean isLandscape) {
        tabletPill.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        Context ctx = getContext();
        boolean narrow = !isLandscape && getResources().getConfiguration().screenWidthDp < 400;
        GradientDrawable bg = (GradientDrawable) tabletPill.getBackground();
        if (penOnly) {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_locked_narrow : S.ext_tablet_pill_locked));
            bg.setColor(0xFF2E2A6E);
            bg.setStroke(dp(ctx, 1), 0xFF818CF8);
            tabletPill.setTextColor(0xFFE0E7FF);
        } else if (tabletActive) {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_hybrid_narrow : S.ext_tablet_pill_hybrid));
            bg.setColor(0xFF161D2C);
            bg.setStroke(dp(ctx, 1), 0xFF475569);
            tabletPill.setTextColor(0xFFCBD5E1);
        } else {
            tabletPill.setText(I18n.t(narrow ? S.ext_tablet_pill_hybrid_narrow : S.ext_tablet_pill_hybrid));
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(ctx, 1), COLOR_BTN_STROKE);
            tabletPill.setTextColor(0xFF6B7280);
        }
    }

    void syncAudioButton(Context ctx) {
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        GradientDrawable bg = (GradientDrawable) audioBtn.getBackground();
        if (res != null && (res.routeOverridden || res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED)) {
            bg.setColor(0xFF3A250B);
            bg.setStroke(dp(ctx, 1), 0xFFFBBF24);
            audioBtn.setColorFilter(0xFFFDE68A);
        } else if (res != null && res.status == AudioOutputLogic.STATUS_MATCHED) {
            bg.setColor(0xFF142A3A);
            bg.setStroke(dp(ctx, 1), 0xFF60A5FA);
            audioBtn.setColorFilter(0xFF93C5FD);
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(ctx, 1), COLOR_BTN_STROKE);
            audioBtn.setColorFilter(0xFFD1D5DB);
        }
        audioBtn.setContentDescription(I18n.t(S.audio_btn_cd, aoc.currentSummaryLabel(ctx)));
    }

    void syncKbdButton(boolean imeBtnActive, int activeWinId) {
        Context ctx = getContext();
        GradientDrawable bg = (GradientDrawable) kbdBtn.getBackground();
        if (imeBtnActive && activeWinId > 0) {
            bg.setColor(0xFF2563EB);
            bg.setStroke(dp(ctx, 1), 0xFF93C5FD);
            kbdBtn.setColorFilter(Color.WHITE);
            kbdBtn.setContentDescription(I18n.t(S.wayland_ime_hide));
        } else {
            bg.setColor(COLOR_BTN_OFF);
            bg.setStroke(dp(ctx, 1), COLOR_BTN_STROKE);
            kbdBtn.setColorFilter(activeWinId > 0 ? 0xFFE5E7EB : 0xFF6B7280);
            kbdBtn.setContentDescription(I18n.t(S.wayland_ime_show));
        }
    }

    void syncDimButton(boolean oledDimmed) {
        Context ctx = getContext();
        GradientDrawable bg = (GradientDrawable) dimBtn.getBackground();
        bg.setColor(oledDimmed ? 0xFF1E293B : COLOR_BTN_OFF);
        bg.setStroke(dp(ctx, 1), oledDimmed ? 0xFF60A5FA : COLOR_BTN_STROKE);
        dimBtn.setColorFilter(oledDimmed ? 0xFF93C5FD : 0xFFD1D5DB);
        dimBtn.setContentDescription(I18n.t(oledDimmed ? S.ext_dim_off : S.ext_dim_on));
    }

    void syncDensity(boolean isLandscape) {
        Context ctx = getContext();
        boolean compactLand = isLandscape;
        boolean narrow = !isLandscape && getResources().getConfiguration().screenWidthDp < 400;
        row.setMinimumHeight(dp(ctx, compactLand ? 36 : 44));
        int topPadV = dp(ctx, compactLand ? 2 : 4);
        row.setPadding(dp(ctx, narrow ? 6 : 10), topPadV, dp(ctx, narrow ? 6 : 8), topPadV);

        int iconSize = dp(ctx, (narrow || compactLand) ? 30 : 34);
        int iconPad = dp(ctx, (narrow || compactLand) ? 6 : 8);
        int gap = dp(ctx, narrow ? 3 : 4);
        int pillPadH = dp(ctx, narrow ? 7 : 10);
        int pillPadV = dp(ctx, compactLand ? 2 : 4);
        int pillHeight = dp(ctx, compactLand ? 28 : 30);

        ViewGroup.LayoutParams infoLp = infoCol.getLayoutParams();
        if (infoLp instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) infoLp).setMarginEnd(dp(ctx, narrow ? 4 : 6));
            infoCol.setLayoutParams(infoLp);
        }

        ImageButton[] iconBtns = { audioBtn, dimBtn, kbdBtn };
        for (ImageButton b : iconBtns) {
            b.setPadding(iconPad, iconPad, iconPad, iconPad);
            ViewGroup.LayoutParams lp = b.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                llp.width = iconSize;
                llp.height = iconSize;
                llp.setMarginEnd(gap);
                b.setLayoutParams(llp);
            }
        }
        TextView[] pills = { capturePill, tabletPill, exitBtn };
        for (TextView pill : pills) {
            pill.setPadding(pillPadH, pillPadV, pillPadH, pillPadV);
            ViewGroup.LayoutParams lp = pill.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                llp.height = pillHeight;
                if (pill != exitBtn) llp.setMarginEnd(gap);
                pill.setLayoutParams(llp);
            }
        }
    }

    private boolean handleAudioBtnTouch(View v, MotionEvent ev) {
        if (ev == null) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (ModifierBarTouchBinder.isPalmActionPointer(ev)
                    || ModifierBarTouchBinder.isCanceledEvent(ev)
                    || (!ModifierBarTouchBinder.hasStylusPointer(ev)
                        && isStylusNearHost(ev.getEventTime()))) {
                audioBtnSwallowingInvalid = true;
                return true;
            }
            audioBtnSwallowingInvalid = false;
            return false;
        }
        if (audioBtnSwallowingInvalid) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                audioBtnSwallowingInvalid = false;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP && ModifierBarTouchBinder.isCanceledEvent(ev)) {
            v.setPressed(false);
            v.cancelLongPress();
            return true;
        }
        return false;
    }
}
