package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

final class UiKit {
    static final class Palette {
        final boolean dark;
        final int bg, surface, surfaceMuted, surfacePressed, divider, stroke;
        final int textPrimary, textSecondary, textTertiary;
        final int accent, accentSoft, accentText, accentPressed;
        final int greenBgStart, greenBgEnd, greenSolid, greenPill, greenPillText, greenBtnBg, greenBtnText;
        final int danger, dangerSoft;
        final int navBg, navDivider, watermarkMuted;

        Palette(boolean dark) {
            this.dark = dark;
            if (!dark) {
                bg = 0xFFF4F5F7;
                surface = 0xFFFFFFFF;
                surfaceMuted = 0xFFECEEF2;
                surfacePressed = 0xFFE3E6EC;
                divider = 0xFFEEEFF2;
                stroke = 0xFFE2E5EB;
                textPrimary = 0xFF14171A;
                textSecondary = 0xFF68707C;
                textTertiary = 0xFF98A0AC;
                accent = 0xFF2563EB;
                accentSoft = 0xFFE7EEFF;
                accentText = 0xFF2563EB;
                accentPressed = 0xFFD4E2FF;
                greenBgStart = 0xFFE6F8EC;
                greenBgEnd = 0xFFD6F4E0;
                greenSolid = 0xFF22A055;
                greenPill = 0xFFCDEED8;
                greenPillText = 0xFF157347;
                greenBtnBg = 0x1A0F5132;
                greenBtnText = 0xFF134E2E;
                danger = 0xFFDC2626;
                dangerSoft = 0xFFFEE2E2;
                navBg = 0xFFFFFFFF;
                navDivider = 0xFFE6E8EC;
                watermarkMuted = 0xFFE1E4EA;
            } else {
                bg = 0xFF0E1013;
                surface = 0xFF181B20;
                surfaceMuted = 0xFF232730;
                surfacePressed = 0xFF2D323E;
                divider = 0xFF232730;
                stroke = 0xFF2C313C;
                textPrimary = 0xFFF3F4F6;
                textSecondary = 0xFF9CA3AF;
                textTertiary = 0xFF6B7280;
                accent = 0xFF60A5FA;
                accentSoft = 0xFF1B2B48;
                accentText = 0xFF7CB3FF;
                accentPressed = 0xFF23385E;
                greenBgStart = 0xFF112B1C;
                greenBgEnd = 0xFF0E2317;
                greenSolid = 0xFF22A055;
                greenPill = 0xFF183D27;
                greenPillText = 0xFF6EE7A0;
                greenBtnBg = 0x26FFFFFF;
                greenBtnText = 0xFFD1FAE5;
                danger = 0xFFF87171;
                dangerSoft = 0xFF3A1A1A;
                navBg = 0xFF14171B;
                navDivider = 0xFF22262E;
                watermarkMuted = 0xFF252A34;
            }
        }
    }

    static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface SANS_MED = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface SANS_BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    static boolean isDark(Context ctx) {
        String pref = Distro.getTheme(ctx);
        if (Distro.THEME_DARK.equals(pref)) return true;
        if (Distro.THEME_LIGHT.equals(pref)) return false;
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    @SuppressWarnings("deprecation")
    static Palette applyThemeAndBars(Activity a) {
        boolean dark = isDark(a);
        a.setTheme(dark ? R.style.Theme_Oronix_Dark : R.style.Theme_Oronix);
        Palette p = new Palette(dark);
        Window w = a.getWindow();
        if (w != null) {
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                w.getDecorView().post(() -> {
                    WindowInsetsController c = w.getInsetsController();
                    if (c != null) {
                        int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        c.setSystemBarsAppearance(dark ? 0 : flags, flags);
                    }
                });
            } else {
                int vis = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (!dark) {
                    vis |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                w.getDecorView().setSystemUiVisibility(vis);
            }
        }
        return p;
    }

    interface InsetsCallback {
        void onInsets(int left, int top, int right, int bottom);
    }

    @SuppressWarnings("deprecation")
    static void applySystemBarInsets(View v, InsetsCallback cb) {
        v.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets ins = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                cb.onInsets(ins.left, ins.top, ins.right, ins.bottom);
            } else {
                cb.onInsets(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        v.requestApplyInsets();
    }

    static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    static int screenWidthDp(Context ctx) {
        return ctx.getResources().getConfiguration().screenWidthDp;
    }

    static int gridColumns(Context ctx) {
        return screenWidthDp(ctx) >= 840 ? 2 : 1;
    }

    static int maxContentWidthPx(Context ctx, boolean allowWide) {
        int sw = screenWidthDp(ctx);
        int cap = (allowWide && sw >= 840) ? 980 : 660;
        return dp(ctx, Math.min(sw, cap));
    }

    static LinearLayout centeredColumn(Context ctx, boolean allowWide) {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        int swPx = ctx.getResources().getDisplayMetrics().widthPixels;
        int maxPx = maxContentWidthPx(ctx, allowWide);
        int side = dp(ctx, 16) + Math.max(0, (swPx - maxPx) / 2);
        col.setPadding(side, 0, side, dp(ctx, 24));
        return col;
    }

    static GradientDrawable roundRect(Context ctx, int color, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(ctx, radiusDp));
        return gd;
    }

    static GradientDrawable roundRectStroke(Context ctx, int fill, int strokeColor, float strokeDp, float radiusDp) {
        GradientDrawable gd = roundRect(ctx, fill, radiusDp);
        gd.setStroke(Math.max(1, dp(ctx, strokeDp)), strokeColor);
        return gd;
    }

    static Drawable rippleRound(Context ctx, int bg, int ripple, float radiusDp) {
        GradientDrawable content = roundRect(ctx, bg, radiusDp);
        GradientDrawable mask = roundRect(ctx, Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }

    static Drawable rippleCircle(Context ctx, int ripple) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(ripple), null, mask);
    }

    static void clipRounded(View v, float radiusPx) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        v.setClipToOutline(true);
    }

    static TextView text(Context ctx, String s, float sp, int color, Typeface tf) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(tf);
        return tv;
    }

    static TextView sectionHeader(Context ctx, Palette p, String title) {
        TextView tv = text(ctx, title, 13f, p.textSecondary, SANS_MED);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(ctx, 4), dp(ctx, 18), dp(ctx, 4), dp(ctx, 8));
        tv.setLayoutParams(lp);
        return tv;
    }

    static LinearLayout pill(Context ctx, String label, int bg, int fg, int iconRes, int heightDp, float textSp, float radiusDp) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundRect(ctx, bg, radiusDp));
        row.setMinimumHeight(dp(ctx, heightDp));
        int hp = dp(ctx, iconRes != 0 ? 8 : 9);
        int vp = dp(ctx, 3);
        row.setPadding(hp, vp, hp, vp);
        if (iconRes != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setImageResource(iconRes);
            iv.setImageTintList(ColorStateList.valueOf(fg));
            int sz = dp(ctx, 13);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(sz, sz);
            ilp.setMarginEnd(dp(ctx, 4));
            row.addView(iv, ilp);
        }
        TextView tv = text(ctx, label, textSp, fg, SANS_MED);
        tv.setSingleLine(true);
        row.addView(tv);
        return row;
    }

    static LinearLayout statusPill(Context ctx, Palette p, boolean running) {
        return pill(ctx, running ? "运行中" : "已关机",
            running ? p.greenPill : p.surfaceMuted,
            running ? p.greenPillText : p.textSecondary,
            0, 22, 11f, 999f);
    }

    static LinearLayout metaChip(Context ctx, Palette p, String label, int iconRes, boolean onGreen) {
        return pill(ctx, label,
            onGreen ? p.greenBtnBg : p.bg,
            onGreen ? p.greenBtnText : p.textSecondary,
            iconRes, 26, 11.5f, 8f);
    }

    static LinearLayout clickablePill(Context ctx, String label, int bg, int fg, int ripple,
                                      int iconRes, int heightDp, float textSp, float radiusDp,
                                      View.OnClickListener onClick) {
        LinearLayout row = pill(ctx, label, bg, fg, iconRes, heightDp, textSp, radiusDp);
        row.setBackground(rippleRound(ctx, bg, ripple, radiusDp));
        row.setPadding(dp(ctx, iconRes != 0 ? 8 : 9), dp(ctx, 3), dp(ctx, 6), dp(ctx, 3));
        ImageView chev = new ImageView(ctx);
        chev.setImageResource(R.drawable.ic_chevron_right);
        chev.setImageTintList(ColorStateList.valueOf(fg));
        int sz = dp(ctx, 13);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(sz, sz);
        clp.setMarginStart(dp(ctx, 2));
        row.addView(chev, clp);
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(onClick);
        return row;
    }

    static LinearLayout clickableMetaChip(Context ctx, Palette p, String label, int iconRes,
                                          boolean onGreen, View.OnClickListener onClick) {
        return clickablePill(ctx, label,
            onGreen ? p.greenBtnBg : p.accentSoft,
            onGreen ? p.greenBtnText : p.accentText,
            onGreen ? p.greenPill : p.accentPressed,
            iconRes, 26, 11.5f, 8f, onClick);
    }

    static LinearLayout tonalButton(Context ctx, String label, int iconRes, int bg, int fg, int ripple) {
        LinearLayout btn = new LinearLayout(ctx);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(rippleRound(ctx, bg, ripple, 999f));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setMinimumHeight(dp(ctx, 38));
        btn.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 18), dp(ctx, 8));
        if (iconRes != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setImageResource(iconRes);
            iv.setImageTintList(ColorStateList.valueOf(fg));
            int sz = dp(ctx, 15);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(sz, sz);
            ilp.setMarginEnd(dp(ctx, 6));
            btn.addView(iv, ilp);
        }
        TextView tv = text(ctx, label, 14f, fg, SANS_MED);
        tv.setSingleLine(true);
        btn.addView(tv);
        return btn;
    }

    static ImageView iconButton(Context ctx, Palette p, int iconRes, int tint, String desc) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setContentDescription(desc);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setBackground(rippleCircle(ctx, p.surfacePressed));
        iv.setClickable(true);
        iv.setFocusable(true);
        int pad = dp(ctx, 9);
        iv.setPadding(pad, pad, pad, pad);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40)));
        return iv;
    }

    static View hairline(Context ctx, Palette p, int startMarginDp) {
        View v = new View(ctx);
        v.setBackgroundColor(p.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.7f)));
        lp.setMarginStart(dp(ctx, startMarginDp));
        v.setLayoutParams(lp);
        return v;
    }

    static FrameLayout nixBadge(Context ctx, Palette p, int sizeDp) {
        int bg = p.dark ? 0xFF2B1F48 : 0xFFEDE9FE;
        int fg = p.dark ? 0xFFA78BFA : 0xFF7C3AED;
        FrameLayout box = new FrameLayout(ctx);
        box.setBackground(roundRect(ctx, bg, sizeDp * 0.28f));
        TextView tv = text(ctx, "λ", sizeDp * 0.42f, fg, SANS_BOLD);
        tv.setGravity(Gravity.CENTER);
        box.addView(tv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return box;
    }

    /** Rounded card with oversized bottom-right clipped watermark matching avfbox hero banners. */
    static FrameLayout watermarkCard(Context ctx, int bgStart, int bgEnd, float radiusDp,
                                     int watermarkRes, int watermarkTintOr0, int wmSizeDp,
                                     int wmOffsetXDp, int wmOffsetYDp) {
        FrameLayout card = new FrameLayout(ctx);
        GradientDrawable gd = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, new int[]{ bgStart, bgEnd });
        gd.setCornerRadius(dp(ctx, radiusDp));
        card.setBackground(gd);
        card.setClipChildren(true);
        clipRounded(card, dp(ctx, radiusDp));

        ImageView wm = new ImageView(ctx);
        wm.setImageResource(watermarkRes);
        if (watermarkTintOr0 != 0) wm.setImageTintList(ColorStateList.valueOf(watermarkTintOr0));
        wm.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(dp(ctx, wmSizeDp), dp(ctx, wmSizeDp));
        wlp.gravity = Gravity.END | Gravity.BOTTOM;
        wm.setTranslationX(dp(ctx, wmOffsetXDp));
        wm.setTranslationY(dp(ctx, wmOffsetYDp));
        wm.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(wm, wlp);
        return card;
    }

    static LinearLayout.LayoutParams lpMatchWrap(int topDp, int bottomDp) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams lpWrap(Context ctx, int startDp, int topDp, int endDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(ctx, startDp));
        lp.topMargin = dp(ctx, topDp);
        lp.setMarginEnd(dp(ctx, endDp));
        lp.bottomMargin = dp(ctx, bottomDp);
        return lp;
    }

    static LinearLayout settingsRow(Context ctx, Palette p, String title, String subtitle,
                                    View trailing, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 56));
        row.setPadding(dp(ctx, 18), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12));
        if (onClick != null) {
            row.setBackground(rippleRound(ctx, Color.TRANSPARENT, p.surfacePressed, 0));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(onClick);
        }
        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(ctx, title, 15.5f, p.textPrimary, SANS_MED);
        texts.addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(ctx, subtitle, 12.5f, p.textSecondary, SANS);
            sub.setPadding(0, dp(ctx, 2), 0, 0);
            texts.addView(sub);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(ctx, 12));
        row.addView(texts, tlp);
        if (trailing != null) row.addView(trailing);
        return row;
    }

    static ImageView chevron(Context ctx, Palette p) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(R.drawable.ic_chevron_right);
        iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)));
        return iv;
    }

    static void addToGrid(Context ctx, LinearLayout parent, java.util.List<View> items, int cols, int gapDp) {
        int gap = dp(ctx, gapDp);
        if (cols <= 1) {
            for (int i = 0; i < items.size(); i++) {
                View v = items.get(i);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.topMargin = gap;
                parent.addView(v, lp);
            }
            return;
        }
        for (int i = 0; i < items.size(); i += cols) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = gap;
            for (int c = 0; c < cols; c++) {
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) clp.setMarginStart(gap);
                if (i + c < items.size()) {
                    row.addView(items.get(i + c), clp);
                } else {
                    row.addView(new View(ctx), clp);
                }
            }
            parent.addView(row, rlp);
        }
    }

    static void ellipsizeSingle(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
    }
}
