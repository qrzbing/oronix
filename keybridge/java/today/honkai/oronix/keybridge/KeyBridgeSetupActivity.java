package today.honkai.oronix.keybridge;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeyBridgeVerifier;

/**
 * Minimal, zero-AndroidX DayNight setup and status Activity for Oronix KeyBridge.
 */
public final class KeyBridgeSetupActivity extends Activity {
    private boolean dark;
    private int bgColor;
    private int surfaceColor;
    private int strokeColor;
    private int textPrimary;
    private int textSecondary;
    private int accent;
    private int accentSoft;
    private int accentText;
    private int greenBg;
    private int greenFg;
    private int amberBg;
    private int amberFg;
    private int mutedBg;
    private int rippleColor;

    private ScrollView scrollView;
    private LinearLayout contentCol;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        KeyBridgeHub.getInstance().init(this);
        resolveThemeColors();
        buildRoot();
        renderStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resolveThemeColors();
        renderStatus();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        resolveThemeColors();
        if (scrollView != null) scrollView.setBackgroundColor(bgColor);
        renderStatus();
    }

    private void resolveThemeColors() {
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = (night == Configuration.UI_MODE_NIGHT_YES);
        if (dark) {
            bgColor = 0xFF0E1013;
            surfaceColor = 0xFF171B21;
            strokeColor = 0xFF262C36;
            textPrimary = 0xFFF3F4F6;
            textSecondary = 0xFF9CA3AF;
            accent = 0xFF60A5FA;
            accentSoft = 0xFF1E2B42;
            accentText = 0xFF93C5FD;
            greenBg = 0xFF132E22;
            greenFg = 0xFF34D399;
            amberBg = 0xFF3B2A12;
            amberFg = 0xFFFBBF24;
            mutedBg = 0xFF222730;
            rippleColor = 0x26FFFFFF;
        } else {
            bgColor = 0xFFF4F5F7;
            surfaceColor = 0xFFFFFFFF;
            strokeColor = 0xFFE5E7EB;
            textPrimary = 0xFF111827;
            textSecondary = 0xFF6B7280;
            accent = 0xFF2563EB;
            accentSoft = 0xFFEFF6FF;
            accentText = 0xFF1D4ED8;
            greenBg = 0xFFDCFCE7;
            greenFg = 0xFF15803D;
            amberBg = 0xFFFEF3C7;
            amberFg = 0xFFB45309;
            mutedBg = 0xFFF3F4F6;
            rippleColor = 0x18000000;
        }
    }

    private void buildRoot() {
        scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(bgColor);
        scrollView.setFillViewport(true);

        contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        contentCol.setPadding(pad, dp(24), pad, dp(28));
        scrollView.addView(contentCol, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        installInsets(scrollView);
        setContentView(scrollView);
    }

    private void installInsets(View target) {
        if (Build.VERSION.SDK_INT >= 30) {
            target.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
            target.requestApplyInsets();
        } else {
            installLegacyInsets(target);
        }
    }

    @SuppressWarnings("deprecation")
    private void installLegacyInsets(View target) {
        target.setFitsSystemWindows(true);
    }

    private void renderStatus() {
        if (contentCol == null) return;
        contentCol.removeAllViews();

        boolean a11yConnected = KeyBridgeHub.getInstance().isA11yConnected();
        boolean a11yEnabled = isA11yEnabledInSettings();
        boolean hostInstalled = KeyBridgeVerifier.isPackageInstalled(this, KeyBridgeLogic.MAIN_PACKAGE);
        boolean hostVerified = hostInstalled
            && KeyBridgeVerifier.verifyInstalledPackage(this, KeyBridgeLogic.MAIN_PACKAGE);

        TextView titleTv = makeText(getString(R.string.app_name), 24f, textPrimary, Typeface.DEFAULT_BOLD);
        contentCol.addView(titleTv);

        TextView subTv = makeText(getString(R.string.setup_subtitle), 14f, textSecondary, Typeface.DEFAULT);
        subTv.setPadding(0, dp(4), 0, dp(18));
        contentCol.addView(subTv);

        /* Status Card */
        LinearLayout statusCard = makeCard();
        String a11yBadge;
        int a11yBadgeBg;
        int a11yBadgeFg;
        String a11ySub;
        if (a11yConnected) {
            a11yBadge = getString(R.string.status_a11y_active);
            a11yBadgeBg = greenBg;
            a11yBadgeFg = greenFg;
            a11ySub = getString(R.string.status_a11y_active_sub);
        } else if (a11yEnabled) {
            a11yBadge = getString(R.string.status_a11y_enabled);
            a11yBadgeBg = accentSoft;
            a11yBadgeFg = accentText;
            a11ySub = getString(R.string.status_a11y_enabled_sub);
        } else {
            a11yBadge = getString(R.string.status_a11y_off);
            a11yBadgeBg = amberBg;
            a11yBadgeFg = amberFg;
            a11ySub = getString(R.string.status_a11y_off_sub);
        }
        statusCard.addView(makeStatusRow(
            getString(R.string.status_a11y_title), a11ySub, a11yBadge, a11yBadgeBg, a11yBadgeFg));
        statusCard.addView(makeDivider());

        String hostBadge;
        int hostBadgeBg;
        int hostBadgeFg;
        String hostSub;
        if (hostVerified) {
            hostBadge = getString(R.string.status_host_verified);
            hostBadgeBg = greenBg;
            hostBadgeFg = greenFg;
            hostSub = getString(R.string.status_host_verified_sub);
        } else if (hostInstalled) {
            hostBadge = getString(R.string.status_host_mismatch);
            hostBadgeBg = amberBg;
            hostBadgeFg = amberFg;
            hostSub = getString(R.string.status_host_mismatch_sub);
        } else {
            hostBadge = getString(R.string.status_host_missing);
            hostBadgeBg = mutedBg;
            hostBadgeFg = textSecondary;
            hostSub = getString(R.string.status_host_missing_sub);
        }
        statusCard.addView(makeStatusRow(
            getString(R.string.status_host_title), hostSub, hostBadge, hostBadgeBg, hostBadgeFg));
        contentCol.addView(statusCard, matchWrapMargins(0, 0, 0, 14));

        /* Maximum Allowed Scope Ceiling Card (Companion-owned security boundary) */
        int curMaxScope = KeyBridgeHub.getInstance().getMaxAllowedScope();
        LinearLayout scopeCard = makeCard();
        LinearLayout scopeHdr = new LinearLayout(this);
        scopeHdr.setOrientation(LinearLayout.VERTICAL);
        scopeHdr.setPadding(dp(16), dp(14), dp(16), dp(10));
        scopeHdr.addView(makeText(
            getString(R.string.scope_ceiling_title), 15f, textPrimary, Typeface.DEFAULT_BOLD));
        TextView scopeSub = makeText(
            getString(R.string.scope_ceiling_sub), 12.5f, textSecondary, Typeface.DEFAULT);
        scopeSub.setLineSpacing(dp(2), 1f);
        scopeSub.setPadding(0, dp(4), 0, 0);
        scopeHdr.addView(scopeSub);
        scopeCard.addView(scopeHdr);
        scopeCard.addView(makeDivider());
        scopeCard.addView(makeScopeOptionRow(
            KeyBridgeLogic.SCOPE_SHORTCUTS, curMaxScope == KeyBridgeLogic.SCOPE_SHORTCUTS,
            getString(R.string.scope_opt_shortcuts_title), getString(R.string.scope_opt_shortcuts_sub)));
        scopeCard.addView(makeDivider());
        scopeCard.addView(makeScopeOptionRow(
            KeyBridgeLogic.SCOPE_EXTENDED, curMaxScope == KeyBridgeLogic.SCOPE_EXTENDED,
            getString(R.string.scope_opt_extended_title), getString(R.string.scope_opt_extended_sub)));
        scopeCard.addView(makeDivider());
        scopeCard.addView(makeScopeOptionRow(
            KeyBridgeLogic.SCOPE_ALL, curMaxScope == KeyBridgeLogic.SCOPE_ALL,
            getString(R.string.scope_opt_all_title), getString(R.string.scope_opt_all_sub)));
        contentCol.addView(scopeCard, matchWrapMargins(0, 0, 0, 14));

        /* Action Buttons */
        contentCol.addView(makeButton(
            getString(R.string.btn_open_a11y), accent, Color.WHITE, this::openAccessibilitySettings),
            matchWrapMargins(0, 0, 0, 10));

        if (hostVerified) {
            contentCol.addView(makeButton(
                getString(R.string.btn_open_oronix), accentSoft, accentText, this::openOronix),
                matchWrapMargins(0, 0, 0, 10));
        }

        contentCol.addView(makeButton(
            getString(R.string.btn_open_app_info), mutedBg, textPrimary, this::openAppInfo),
            matchWrapMargins(0, 0, 0, 16));

        /* Privacy Guarantees Card */
        LinearLayout privacyCard = makeCard();
        privacyCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView pTitle = makeText(getString(R.string.privacy_title), 14.5f, textPrimary, Typeface.DEFAULT_BOLD);
        privacyCard.addView(pTitle);
        TextView pBody = makeText(getString(R.string.privacy_body), 13f, textSecondary, Typeface.DEFAULT);
        pBody.setLineSpacing(dp(3), 1f);
        pBody.setPadding(0, dp(8), 0, 0);
        privacyCard.addView(pBody);
        contentCol.addView(privacyCard, matchWrapMargins(0, 0, 0, 14));

        /* Android 13+ Restricted Settings Note */
        TextView noteTv = makeText(getString(R.string.restricted_note), 12.5f, amberFg, Typeface.DEFAULT);
        noteTv.setLineSpacing(dp(2), 1f);
        noteTv.setBackground(roundRect(amberBg, 12));
        noteTv.setPadding(dp(14), dp(12), dp(14), dp(12));
        contentCol.addView(noteTv, matchWrapMargins(0, 0, 0, 0));
    }

    private boolean isA11yEnabledInSettings() {
        try {
            String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return KeyBridgeLogic.isServiceEnabledInSettingsString(
                enabled, getPackageName(), KeyBridgeLogic.COMPANION_A11Y_SERVICE_CLASS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        } catch (Throwable ignored) {}
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Throwable ignored) {
            Toast.makeText(this, R.string.err_open_settings, Toast.LENGTH_SHORT).show();
        }
    }

    private void openOronix() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(KeyBridgeLogic.MAIN_PACKAGE);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
                return;
            }
        } catch (Throwable ignored) {}
        Toast.makeText(this, R.string.err_open_oronix, Toast.LENGTH_SHORT).show();
    }

    private void openAppInfo() {
        try {
            startActivity(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        } catch (Throwable ignored) {
            Toast.makeText(this, R.string.err_open_settings, Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = roundRect(surfaceColor, 16);
        bg.setStroke(Math.max(1, dp(1)), strokeColor);
        card.setBackground(bg);
        return card;
    }

    private View makeStatusRow(String title, String subtitle, String badge, int badgeBg, int badgeFg) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = makeText(title, 15f, textPrimary, Typeface.DEFAULT_BOLD);
        header.addView(titleTv, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView pill = makeText(badge, 12f, badgeFg, Typeface.DEFAULT_BOLD);
        pill.setBackground(roundRect(badgeBg, 999));
        pill.setPadding(dp(10), dp(4), dp(10), dp(4));
        header.addView(pill);

        col.addView(header);

        TextView subTv = makeText(subtitle, 13f, textSecondary, Typeface.DEFAULT);
        subTv.setLineSpacing(dp(2), 1f);
        subTv.setPadding(0, dp(6), 0, 0);
        col.addView(subTv);
        return col;
    }

    private View makeScopeOptionRow(int scopeId, boolean selected, String title, String subtitle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable content = roundRect(selected ? accentSoft : Color.TRANSPARENT, 0);
        GradientDrawable mask = roundRect(Color.WHITE, 0);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            KeyBridgeHub.getInstance().setMaxAllowedScope(this, scopeId);
            renderStatus();
        });

        /* Custom radio circle without legacy widgets */
        LinearLayout radioOuter = new LinearLayout(this);
        radioOuter.setGravity(Gravity.CENTER);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(Color.TRANSPARENT);
        ring.setStroke(dp(2), selected ? accent : textSecondary);
        radioOuter.setBackground(ring);
        if (selected) {
            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(accent);
            dot.setBackground(dotBg);
            radioOuter.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(20), dp(20));
        rlp.setMargins(0, dp(2), dp(12), 0);
        row.addView(radioOuter, rlp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.addView(makeText(
            title, 14f, selected ? accentText : textPrimary,
            selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT));
        TextView subTv = makeText(subtitle, 12.5f, textSecondary, Typeface.DEFAULT);
        subTv.setLineSpacing(dp(2), 1f);
        subTv.setPadding(0, dp(3), 0, 0);
        textCol.addView(subTv);
        row.addView(textCol, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(strokeColor);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMarginStart(dp(16));
        v.setLayoutParams(lp);
        return v;
    }

    private TextView makeButton(String label, int bg, int fg, Runnable onClick) {
        TextView btn = makeText(label, 14.5f, fg, Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setMinimumHeight(dp(46));
        btn.setPadding(dp(16), dp(11), dp(16), dp(11));
        GradientDrawable content = roundRect(bg, 12);
        GradientDrawable mask = roundRect(Color.WHITE, 12);
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return btn;
    }

    private TextView makeText(String text, float sp, int color, Typeface tf) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(tf);
        return tv;
    }

    private GradientDrawable roundRect(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private LinearLayout.LayoutParams matchWrapMargins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
