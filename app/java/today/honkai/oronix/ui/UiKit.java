package today.honkai.oronix.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

public final class UiKit {
    public static final class Palette {
        public final boolean dark;
        public final int bg, surface, surfaceMuted, surfacePressed, divider, stroke;
        public final int textPrimary, textSecondary, textTertiary;
        public final int accent, accentSoft, accentText, accentPressed;
        public final int greenBgStart, greenBgEnd, greenSolid, greenPill, greenPillText, greenBtnBg, greenBtnText;
        public final int danger, dangerSoft;
        public final int navBg, navDivider, watermarkMuted;

        public Palette(boolean dark) {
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

    public static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    public static final Typeface SANS_MED = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    public static final Typeface SANS_BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    public static boolean isDark(Context ctx) {
        String pref = PrefsStore.getTheme(ctx);
        if (PrefsStore.THEME_DARK.equals(pref)) return true;
        if (PrefsStore.THEME_LIGHT.equals(pref)) return false;
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    @SuppressWarnings("deprecation")
    public static Palette applyThemeAndBars(Activity a) {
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

    public interface InsetsCallback {
        void onInsets(int left, int top, int right, int bottom);
    }

    public static void applySystemBarInsets(View v, InsetsCallback cb) {
        applySystemBarInsets(v, false, cb);
    }

    @SuppressWarnings("deprecation")
    static void applySystemBarInsets(View v, boolean includeIme, InsetsCallback cb) {
        v.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                int mask = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
                if (includeIme) mask |= WindowInsets.Type.ime();
                Insets ins = insets.getInsets(mask);
                cb.onInsets(ins.left, ins.top, ins.right, ins.bottom);
            } else {
                cb.onInsets(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        v.requestApplyInsets();
    }

    public static String detectCutoutHint(Activity act) {
        if (act == null || act.getWindow() == null) return "";
        WindowInsets wi = act.getWindow().getDecorView().getRootWindowInsets();
        android.view.DisplayCutout dc = wi != null ? wi.getDisplayCutout() : null;
        if (dc == null) return "";
        float d = Math.max(0.5f, act.getResources().getDisplayMetrics().density);
        String[] dirs = { I18n.t(S.uikit_dir_left), I18n.t(S.uikit_dir_top), I18n.t(S.uikit_dir_right), I18n.t(S.uikit_dir_bottom) };
        int[] px = { dc.getSafeInsetLeft(), dc.getSafeInsetTop(), dc.getSafeInsetRight(), dc.getSafeInsetBottom() };
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (px[i] <= 0) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(dirs[i]).append(' ').append((int) Math.ceil(px[i] / d)).append(" dp");
        }
        return sb.toString();
    }

    public static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static int screenWidthDp(Context ctx) {
        return ctx.getResources().getConfiguration().screenWidthDp;
    }

    public static int gridColumns(Context ctx) {
        return screenWidthDp(ctx) >= 840 ? 2 : 1;
    }

    public static int maxContentWidthPx(Context ctx, boolean allowWide) {
        int sw = screenWidthDp(ctx);
        int cap = (allowWide && sw >= 840) ? 980 : 660;
        return dp(ctx, Math.min(sw, cap));
    }

    public static LinearLayout centeredColumn(Context ctx, boolean allowWide) {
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

    public static GradientDrawable roundRect(Context ctx, int color, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(ctx, radiusDp));
        return gd;
    }

    public static GradientDrawable roundRectStroke(Context ctx, int fill, int strokeColor, float strokeDp, float radiusDp) {
        GradientDrawable gd = roundRect(ctx, fill, radiusDp);
        gd.setStroke(Math.max(1, dp(ctx, strokeDp)), strokeColor);
        return gd;
    }

    public static Drawable rippleRound(Context ctx, int bg, int ripple, float radiusDp) {
        GradientDrawable content = roundRect(ctx, bg, radiusDp);
        GradientDrawable mask = roundRect(ctx, Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }

    public static Drawable rippleCircle(Context ctx, int ripple) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(ripple), null, mask);
    }

    public static void clipRounded(View v, float radiusPx) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        v.setClipToOutline(true);
    }

    public static TextView text(Context ctx, String s, float sp, int color, Typeface tf) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(tf);
        return tv;
    }

    public static TextView sectionHeader(Context ctx, Palette p, String title) {
        TextView tv = text(ctx, title, 13f, p.textSecondary, SANS_MED);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(ctx, 4), dp(ctx, 18), dp(ctx, 4), dp(ctx, 8));
        tv.setLayoutParams(lp);
        return tv;
    }

    /**
     * Horizontal single-line container for pills and tonal buttons that reserves fixed sibling
     * icon/chevron widths when measuring its TextView child under bounded width specs, so long
     * labels ellipsize cleanly instead of pushing trailing chevrons outside the bounds.
     */
    private static final class ChipLinearLayout extends LinearLayout {
        ChipLinearLayout(Context ctx) {
            super(ctx);
            setOrientation(HORIZONTAL);
        }

        @Override
        protected void measureChildWithMargins(View child, int parentWidthMeasureSpec, int widthUsed,
                                               int parentHeightMeasureSpec, int heightUsed) {
            if (child instanceof TextView
                    && MeasureSpec.getMode(parentWidthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                int otherW = 0;
                for (int i = 0; i < getChildCount(); i++) {
                    View c = getChildAt(i);
                    if (c == child || c.getVisibility() == GONE) continue;
                    ViewGroup.LayoutParams lp = c.getLayoutParams();
                    int cw = (lp != null && lp.width >= 0) ? lp.width : c.getMeasuredWidth();
                    if (lp instanceof MarginLayoutParams) {
                        MarginLayoutParams mlp = (MarginLayoutParams) lp;
                        if (mlp.isMarginRelative()) {
                            cw += mlp.getMarginStart() + mlp.getMarginEnd();
                        } else {
                            cw += mlp.leftMargin + mlp.rightMargin;
                        }
                    }
                    otherW += cw;
                }
                widthUsed = Math.max(widthUsed, otherW);
            }
            super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed,
                parentHeightMeasureSpec, heightUsed);
        }
    }

    public static LinearLayout pill(Context ctx, String label, int bg, int fg, int iconRes, int heightDp, float textSp, float radiusDp) {
        LinearLayout row = new ChipLinearLayout(ctx);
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
        ellipsizeSingle(tv);
        row.addView(tv);
        return row;
    }

    public static LinearLayout statusPill(Context ctx, Palette p, boolean running) {
        return pill(ctx, running ? I18n.t(S.common_running) : I18n.t(S.common_stopped),
            running ? p.greenPill : p.surfaceMuted,
            running ? p.greenPillText : p.textSecondary,
            0, 22, 11f, 999f);
    }

    public static LinearLayout metaChip(Context ctx, Palette p, String label, int iconRes, boolean onGreen) {
        return pill(ctx, label,
            onGreen ? p.greenBtnBg : p.bg,
            onGreen ? p.greenBtnText : p.textSecondary,
            iconRes, 26, 11.5f, 8f);
    }

    public static LinearLayout clickablePill(Context ctx, String label, int bg, int fg, int ripple,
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

    public static LinearLayout clickableMetaChip(Context ctx, Palette p, String label, int iconRes,
                                          boolean onGreen, View.OnClickListener onClick) {
        return clickablePill(ctx, label,
            onGreen ? p.greenBtnBg : p.accentSoft,
            onGreen ? p.greenBtnText : p.accentText,
            onGreen ? p.greenPill : p.accentPressed,
            iconRes, 26, 11.5f, 8f, onClick);
    }

    public static LinearLayout clickableGpuChip(Context ctx, Palette p, String label, boolean onGreen,
                                                boolean actionNeeded, boolean isDanger,
                                                View.OnClickListener onClick) {
        final int bg;
        final int fg;
        final int ripple;
        if (isDanger) {
            bg = p.dangerSoft;
            fg = p.danger;
            ripple = p.surfacePressed;
        } else if (onGreen) {
            bg = actionNeeded ? p.greenPill : p.greenBtnBg;
            fg = actionNeeded ? p.greenPillText : p.greenBtnText;
            ripple = actionNeeded ? p.greenBtnBg : p.greenPill;
        } else {
            bg = actionNeeded ? p.accentSoft : p.bg;
            fg = actionNeeded ? p.accentText : p.textSecondary;
            ripple = actionNeeded ? p.accentPressed : p.surfacePressed;
        }
        return clickablePill(ctx, label, bg, fg, ripple, R.drawable.ic_gpu, 26, 11.5f, 8f, onClick);
    }

    public static LinearLayout tonalButton(Context ctx, String label, int iconRes, int bg, int fg, int ripple) {
        LinearLayout btn = new ChipLinearLayout(ctx);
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
        ellipsizeSingle(tv);
        btn.addView(tv);
        return btn;
    }

    public static ImageView iconButton(Context ctx, Palette p, int iconRes, int tint, String desc) {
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

    public static View hairline(Context ctx, Palette p, int startMarginDp) {
        View v = new View(ctx);
        v.setBackgroundColor(p.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.7f)));
        lp.setMarginStart(dp(ctx, startMarginDp));
        v.setLayoutParams(lp);
        return v;
    }

    public static FrameLayout nixBadge(Context ctx, Palette p, int sizeDp) {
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
    public static FrameLayout watermarkCard(Context ctx, int bgStart, int bgEnd, float radiusDp,
                                     int watermarkRes, int watermarkTintOr0, int wmSizeDp,
                                     int wmOffsetXDp, int wmOffsetYDp) {
        return watermarkCard(ctx, bgStart, bgEnd, radiusDp, watermarkRes, watermarkTintOr0,
            wmSizeDp, wmOffsetXDp, wmOffsetYDp, watermarkTintOr0 == 0 ? 0.16f : 0.72f);
    }

    /** Rounded card with oversized bottom-right clipped watermark and configurable alpha. */
    public static FrameLayout watermarkCard(Context ctx, int bgStart, int bgEnd, float radiusDp,
                                     int watermarkRes, int watermarkTintOr0, int wmSizeDp,
                                     int wmOffsetXDp, int wmOffsetYDp, float wmAlpha) {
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
        wm.setAlpha(Math.max(0f, Math.min(1f, wmAlpha)));
        wm.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(dp(ctx, wmSizeDp), dp(ctx, wmSizeDp));
        wlp.gravity = Gravity.END | Gravity.BOTTOM;
        wm.setTranslationX(dp(ctx, wmOffsetXDp));
        wm.setTranslationY(dp(ctx, wmOffsetYDp));
        wm.setClickable(false);
        wm.setFocusable(false);
        wm.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(wm, wlp);
        return card;
    }

    static LinearLayout.LayoutParams lpMatchWrap(int topDp, int bottomDp) {
        float d = Resources.getSystem().getDisplayMetrics().density;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(topDp * d);
        lp.bottomMargin = Math.round(bottomDp * d);
        return lp;
    }

    public static LinearLayout.LayoutParams lpMatchWrap(Context ctx, int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, topDp);
        lp.bottomMargin = dp(ctx, bottomDp);
        return lp;
    }

    public static LinearLayout.LayoutParams lpWrap(Context ctx, int startDp, int topDp, int endDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(ctx, startDp));
        lp.topMargin = dp(ctx, topDp);
        lp.setMarginEnd(dp(ctx, endDp));
        lp.bottomMargin = dp(ctx, bottomDp);
        return lp;
    }

    public static final class SettingsRowViews {
        final LinearLayout row;
        final LinearLayout texts;
        final TextView titleView;
        TextView subtitleView;
        final View trailingView;
        private final Context ctx;
        private final Palette p;

        SettingsRowViews(Context ctx, Palette p, LinearLayout row, LinearLayout texts,
                         TextView titleView, TextView subtitleView, View trailingView) {
            this.ctx = ctx;
            this.p = p;
            this.row = row;
            this.texts = texts;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.trailingView = trailingView;
        }

        public SettingsRowViews setTitleColor(int color) {
            titleView.setTextColor(color);
            return this;
        }

        SettingsRowViews setTitleSizeSp(float sp) {
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            return this;
        }

        SettingsRowViews setSubtitle(String subtitle) {
            boolean has = subtitle != null && !subtitle.isEmpty();
            if (subtitleView == null) {
                if (!has) return this;
                subtitleView = text(ctx, subtitle, 12.5f, p.textSecondary, SANS);
                subtitleView.setPadding(0, dp(ctx, 2), 0, 0);
                texts.addView(subtitleView);
            } else {
                subtitleView.setText(has ? subtitle : "");
                subtitleView.setVisibility(has ? View.VISIBLE : View.GONE);
            }
            return this;
        }

        SettingsRowViews setOnLongClick(Runnable onLongClick) {
            if (onLongClick == null) {
                row.setOnLongClickListener(null);
            } else {
                row.setOnLongClickListener(v -> {
                    onLongClick.run();
                    return true;
                });
            }
            return this;
        }
    }

    static SettingsRowViews settingsRowViews(Context ctx, Palette p, String title, String subtitle,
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
        TextView sub = null;
        if (subtitle != null && !subtitle.isEmpty()) {
            sub = text(ctx, subtitle, 12.5f, p.textSecondary, SANS);
            sub.setPadding(0, dp(ctx, 2), 0, 0);
            texts.addView(sub);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(ctx, 12));
        row.addView(texts, tlp);
        if (trailing != null) row.addView(trailing);
        return new SettingsRowViews(ctx, p, row, texts, t, sub, trailing);
    }

    public static LinearLayout settingsRow(Context ctx, Palette p, String title, String subtitle,
                                    View trailing, View.OnClickListener onClick) {
        return settingsRowViews(ctx, p, title, subtitle, trailing, onClick).row;
    }

    public static ImageView chevron(Context ctx, Palette p) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(R.drawable.ic_chevron_right);
        iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)));
        return iv;
    }

    public static void addToGrid(Context ctx, LinearLayout parent, java.util.List<View> items, int cols, int gapDp) {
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

    public static void ellipsizeSingle(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
    }

    public static LinearLayout groupedCard(Context ctx, Palette p) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(ctx, p.surface, 20f));
        clipRounded(card, dp(ctx, 20));
        return card;
    }

    static SettingsRowViews optionRowViews(Context ctx, Palette p, String title, String subtitle,
                                           boolean selected, View extraTrailing, Runnable onClick) {
        View trailing = null;
        if (selected && extraTrailing != null) {
            LinearLayout trailBox = new LinearLayout(ctx);
            trailBox.setOrientation(LinearLayout.HORIZONTAL);
            trailBox.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            elp.setMarginEnd(dp(ctx, 8));
            trailBox.addView(extraTrailing, elp);
            trailBox.addView(checkmark(ctx, p));
            trailing = trailBox;
        } else if (selected) {
            trailing = checkmark(ctx, p);
        } else if (extraTrailing != null) {
            trailing = extraTrailing;
        }
        SettingsRowViews views = settingsRowViews(ctx, p, title, subtitle, trailing,
            onClick != null ? v -> onClick.run() : null);
        if (selected) {
            views.row.setBackground(onClick != null
                ? rippleRound(ctx, p.accentSoft, p.accentPressed, 0)
                : roundRect(ctx, p.accentSoft, 0));
        }
        return views;
    }

    static LinearLayout optionRow(Context ctx, Palette p, String title, String subtitle,
                                  boolean selected, Runnable onClick) {
        return optionRowViews(ctx, p, title, subtitle, selected, null, onClick).row;
    }

    static ImageView checkmark(Context ctx, Palette p) {
        ImageView chk = new ImageView(ctx);
        chk.setImageResource(R.drawable.ic_check);
        chk.setImageTintList(ColorStateList.valueOf(p.accent));
        chk.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)));
        return chk;
    }

    static LinearLayout surfaceCard(Context ctx, Palette p) {
        return surfaceCard(ctx, p, 20f, 16, 16);
    }

    static LinearLayout surfaceCard(Context ctx, Palette p, float radiusDp, int padHDp, int padVDp) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(ctx, p.surface, radiusDp));
        card.setPadding(dp(ctx, padHDp), dp(ctx, padVDp), dp(ctx, padHDp), dp(ctx, padVDp));
        return card;
    }

    public static LinearLayout buttonRow(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    /** Lightweight wrapping horizontal flow container with RTL and per-row vertical centering. */
    public static final class FlowLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;

        public FlowLayout(Context ctx, int hGapPx, int vGapPx) {
            super(ctx);
            this.hGap = Math.max(0, hGapPx);
            this.vGap = Math.max(0, vGapPx);
        }

        private static int marginStart(MarginLayoutParams mlp, boolean rtl) {
            if (mlp.isMarginRelative()) return mlp.getMarginStart();
            return rtl ? mlp.rightMargin : mlp.leftMargin;
        }

        private static int marginEnd(MarginLayoutParams mlp, boolean rtl) {
            if (mlp.isMarginRelative()) return mlp.getMarginEnd();
            return rtl ? mlp.leftMargin : mlp.rightMargin;
        }

        @Override
        protected LayoutParams generateDefaultLayoutParams() {
            return new MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        }

        @Override
        protected LayoutParams generateLayoutParams(LayoutParams p) {
            return p instanceof MarginLayoutParams
                ? new MarginLayoutParams((MarginLayoutParams) p)
                : new MarginLayoutParams(p);
        }

        @Override
        protected boolean checkLayoutParams(LayoutParams p) {
            return p instanceof MarginLayoutParams;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            final boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            final int padStart = getPaddingStart();
            final int padEnd = getPaddingEnd();
            final int padTop = getPaddingTop();
            final int padBottom = getPaddingBottom();
            final int padH = padStart + padEnd;
            final int padV = padTop + padBottom;

            final int wMode = MeasureSpec.getMode(widthMeasureSpec);
            final int wSize = MeasureSpec.getSize(widthMeasureSpec);
            final boolean boundedWidth = wMode != MeasureSpec.UNSPECIFIED;
            final int availWidth = boundedWidth ? Math.max(0, wSize - padH) : Integer.MAX_VALUE;

            int lineWidth = 0;
            int lineHeight = 0;
            int maxLineWidth = 0;
            int totalHeight = 0;
            int lineCount = 0;
            int itemsOnLine = 0;

            final int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;

                LayoutParams lp = child.getLayoutParams();
                int mStart = 0, mEnd = 0, mTop = 0, mBottom = 0;
                if (lp instanceof MarginLayoutParams) {
                    MarginLayoutParams mlp = (MarginLayoutParams) lp;
                    mStart = marginStart(mlp, rtl);
                    mEnd = marginEnd(mlp, rtl);
                    mTop = mlp.topMargin;
                    mBottom = mlp.bottomMargin;
                }

                int childWSpec;
                if (!boundedWidth) {
                    if (lp != null && lp.width >= 0) {
                        childWSpec = MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY);
                    } else {
                        childWSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
                    }
                } else {
                    int childMaxW = Math.max(0, availWidth - mStart - mEnd);
                    if (lp != null && lp.width >= 0) {
                        childWSpec = MeasureSpec.makeMeasureSpec(Math.min(lp.width, childMaxW), MeasureSpec.EXACTLY);
                    } else if (lp != null && lp.width == LayoutParams.MATCH_PARENT) {
                        childWSpec = MeasureSpec.makeMeasureSpec(childMaxW, MeasureSpec.EXACTLY);
                    } else {
                        childWSpec = MeasureSpec.makeMeasureSpec(childMaxW, MeasureSpec.AT_MOST);
                    }
                }

                int childHSpec = (lp != null && lp.height >= 0)
                    ? MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                    : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

                child.measure(childWSpec, childHSpec);

                int childW = child.getMeasuredWidth() + mStart + mEnd;
                int childH = child.getMeasuredHeight() + mTop + mBottom;

                int needed = (itemsOnLine > 0 ? hGap : 0) + childW;
                if (itemsOnLine > 0 && boundedWidth && lineWidth + needed > availWidth) {
                    if (lineCount > 0) totalHeight += vGap;
                    totalHeight += lineHeight;
                    if (lineWidth > maxLineWidth) maxLineWidth = lineWidth;
                    lineCount++;
                    lineWidth = childW;
                    lineHeight = childH;
                    itemsOnLine = 1;
                } else {
                    lineWidth += needed;
                    if (childH > lineHeight) lineHeight = childH;
                    itemsOnLine++;
                }
            }
            if (itemsOnLine > 0) {
                if (lineCount > 0) totalHeight += vGap;
                totalHeight += lineHeight;
                if (lineWidth > maxLineWidth) maxLineWidth = lineWidth;
            }

            int desiredW = Math.max(maxLineWidth + padH, getSuggestedMinimumWidth());
            int desiredH = Math.max(totalHeight + padV, getSuggestedMinimumHeight());
            setMeasuredDimension(
                resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            final boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            final int padStart = getPaddingStart();
            final int padEnd = getPaddingEnd();
            final int padTop = getPaddingTop();
            final int width = r - l;
            final int availWidth = Math.max(0, width - padStart - padEnd);
            final int count = getChildCount();

            int y = padTop;
            int i = 0;
            boolean firstLine = true;
            while (i < count) {
                while (i < count && getChildAt(i).getVisibility() == GONE) i++;
                if (i >= count) break;

                int lineStart = i;
                int lineWidth = 0;
                int lineHeight = 0;
                int itemsOnLine = 0;
                while (i < count) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) {
                        i++;
                        continue;
                    }
                    int mStart = 0, mEnd = 0, mTop = 0, mBottom = 0;
                    LayoutParams lp = child.getLayoutParams();
                    if (lp instanceof MarginLayoutParams) {
                        MarginLayoutParams mlp = (MarginLayoutParams) lp;
                        mStart = marginStart(mlp, rtl);
                        mEnd = marginEnd(mlp, rtl);
                        mTop = mlp.topMargin;
                        mBottom = mlp.bottomMargin;
                    }
                    int childW = child.getMeasuredWidth() + mStart + mEnd;
                    int childH = child.getMeasuredHeight() + mTop + mBottom;
                    int needed = (itemsOnLine > 0 ? hGap : 0) + childW;
                    if (itemsOnLine > 0 && lineWidth + needed > availWidth) {
                        break;
                    }
                    lineWidth += needed;
                    if (childH > lineHeight) lineHeight = childH;
                    itemsOnLine++;
                    i++;
                }
                int lineEnd = i;

                if (!firstLine) y += vGap;
                firstLine = false;

                int cursor = 0;
                boolean firstOnLine = true;
                for (int j = lineStart; j < lineEnd; j++) {
                    View child = getChildAt(j);
                    if (child.getVisibility() == GONE) continue;
                    int mStart = 0, mEnd = 0, mTop = 0, mBottom = 0;
                    LayoutParams lp = child.getLayoutParams();
                    if (lp instanceof MarginLayoutParams) {
                        MarginLayoutParams mlp = (MarginLayoutParams) lp;
                        mStart = marginStart(mlp, rtl);
                        mEnd = marginEnd(mlp, rtl);
                        mTop = mlp.topMargin;
                        mBottom = mlp.bottomMargin;
                    }
                    int cw = child.getMeasuredWidth();
                    int ch = child.getMeasuredHeight();
                    int totalChildH = ch + mTop + mBottom;
                    if (!firstOnLine) cursor += hGap;
                    firstOnLine = false;

                    int childTop = y + (lineHeight - totalChildH) / 2 + mTop;
                    int childLeft;
                    if (rtl) {
                        int childRight = width - padStart - cursor - mStart;
                        childLeft = childRight - cw;
                    } else {
                        childLeft = padStart + cursor + mStart;
                    }
                    child.layout(childLeft, childTop, childLeft + cw, childTop + ch);
                    cursor += mStart + cw + mEnd;
                }
                y += lineHeight;
            }
        }
    }

    public static FlowLayout flowRow(Context ctx, int hGapDp, int vGapDp) {
        return new FlowLayout(ctx, dp(ctx, hGapDp), dp(ctx, vGapDp));
    }

    static LinearLayout compactTonalButton(Context ctx, String label, int iconRes, int bg, int fg, int ripple) {
        LinearLayout btn = tonalButton(ctx, label, iconRes, bg, fg, ripple);
        btn.setMinimumHeight(dp(ctx, 34));
        btn.setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, iconRes != 0 ? 14 : 12), dp(ctx, 6));
        return btn;
    }

    static TextView footerNote(Context ctx, Palette p, String text) {
        TextView tv = text(ctx, text, 12f, p.textTertiary, SANS);
        tv.setLineSpacing(dp(ctx, 2.5f), 1f);
        tv.setPadding(dp(ctx, 4), dp(ctx, 14), dp(ctx, 4), dp(ctx, 8));
        return tv;
    }

    static LinearLayout valueChevron(Context ctx, Palette p, String text) {
        return valueChevron(ctx, p, text, 150);
    }

    static LinearLayout valueChevron(Context ctx, Palette p, String text, int maxWidthDp) {
        LinearLayout trail = new LinearLayout(ctx);
        trail.setOrientation(LinearLayout.HORIZONTAL);
        trail.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = text(ctx, text != null ? text : "", 14f, p.textSecondary, SANS);
        ellipsizeSingle(tv);
        if (maxWidthDp > 0) tv.setMaxWidth(dp(ctx, maxWidthDp));
        trail.addView(tv);
        trail.addView(chevron(ctx, p), lpWrap(ctx, 4, 0, 0, 0));
        return trail;
    }

    static TextView bannerBox(Context ctx, String text, int bg, int fg) {
        TextView tv = text(ctx, text != null ? text : "", 12.5f, fg, SANS_MED);
        tv.setBackground(roundRect(ctx, bg, 12f));
        tv.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        return tv;
    }

    public static LinearLayout emptyStateCard(Context ctx, Palette p, int iconRes, String title, String subtitle,
                                       String actionLabel, int actionIconRes, Runnable onAction) {
        LinearLayout empty = new LinearLayout(ctx);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setBackground(roundRect(ctx, p.surface, 20f));
        empty.setPadding(dp(ctx, 24), dp(ctx, 36), dp(ctx, 24), dp(ctx, 32));

        if (iconRes != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setImageResource(iconRes);
            iv.setImageTintList(ColorStateList.valueOf(p.textTertiary));
            empty.addView(iv, new LinearLayout.LayoutParams(dp(ctx, 38), dp(ctx, 38)));
        }
        if (title != null && !title.isEmpty()) {
            TextView et = text(ctx, title, 16f, p.textPrimary, SANS_BOLD);
            et.setGravity(Gravity.CENTER);
            et.setPadding(0, dp(ctx, iconRes != 0 ? 12 : 0), 0, dp(ctx, 4));
            empty.addView(et);
        }
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView es = text(ctx, subtitle, 13f, p.textSecondary, SANS);
            es.setGravity(Gravity.CENTER);
            es.setPadding(0, 0, 0, dp(ctx, onAction != null ? 18 : 0));
            empty.addView(es);
        }
        if (actionLabel != null && !actionLabel.isEmpty() && onAction != null) {
            LinearLayout btn = tonalButton(ctx, actionLabel, actionIconRes, p.accentSoft, p.accentText, p.accentPressed);
            btn.setOnClickListener(v -> onAction.run());
            empty.addView(btn);
        }
        return empty;
    }

    public static TextWatcher watchText(EditText edit, Consumer<String> onText) {
        TextWatcher tw = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (onText != null) onText.accept(s != null ? s.toString() : "");
            }
        };
        edit.addTextChangedListener(tw);
        return tw;
    }

    public static final class InputField {
        public final LinearLayout root;
        final TextView labelView;
        public final EditText edit;
        final TextView errorView;
        private final Context ctx;
        private final Palette p;
        private boolean hasError;

        InputField(Context ctx, Palette p, String label, String hint, String value, boolean multiline) {
            this.ctx = ctx;
            this.p = p;
            root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);

            labelView = text(ctx, label != null ? label : "", 12.5f, p.textSecondary, SANS_MED);
            labelView.setPadding(dp(ctx, 2), 0, dp(ctx, 2), dp(ctx, 6));
            if (label == null || label.isEmpty()) labelView.setVisibility(View.GONE);
            root.addView(labelView);

            edit = new EditText(ctx);
            edit.setTextColor(p.textPrimary);
            edit.setHintTextColor(p.textTertiary);
            edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            edit.setTypeface(SANS);
            edit.setPadding(dp(ctx, 14), dp(ctx, 11), dp(ctx, 14), dp(ctx, 11));
            edit.setMinimumHeight(dp(ctx, 44));
            if (multiline) {
                edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                edit.setSingleLine(false);
                edit.setMinLines(3);
                edit.setMaxLines(8);
                edit.setGravity(Gravity.TOP | Gravity.START);
            } else {
                edit.setSingleLine(true);
                edit.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            }
            if (hint != null) edit.setHint(hint);
            if (value != null) edit.setText(value);
            updateStroke();
            edit.setOnFocusChangeListener((v, focused) -> updateStroke());
            edit.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {
                    if (hasError) setError(null);
                }
            });
            root.addView(edit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            errorView = text(ctx, "", 12f, p.danger, SANS);
            errorView.setPadding(dp(ctx, 2), dp(ctx, 5), dp(ctx, 2), 0);
            errorView.setVisibility(View.GONE);
            root.addView(errorView);
        }

        public String getText() {
            return edit.getText() != null ? edit.getText().toString() : "";
        }

        public String getTrimmed() {
            return getText().trim();
        }

        void setText(String v) {
            edit.setText(v != null ? v : "");
        }

        public void setError(String msg) {
            boolean err = msg != null && !msg.isEmpty();
            hasError = err;
            errorView.setText(err ? msg : "");
            errorView.setVisibility(err ? View.VISIBLE : View.GONE);
            updateStroke();
        }

        void setEnabled(boolean enabled) {
            edit.setEnabled(enabled);
            edit.setAlpha(enabled ? 1f : 0.55f);
        }

        public void setMonospace() {
            edit.setTypeface(Typeface.MONOSPACE);
            edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        }

        void onTextChanged(Consumer<String> listener) {
            watchText(edit, listener);
        }

        private void updateStroke() {
            int color = hasError ? p.danger : (edit.hasFocus() ? p.accent : p.stroke);
            float widthDp = (hasError || edit.hasFocus()) ? 1.5f : 1f;
            edit.setBackground(roundRectStroke(ctx, p.bg, color, widthDp, 12f));
        }
    }

    public static InputField inputField(Context ctx, Palette p, String label, String hint, String value, boolean multiline) {
        return new InputField(ctx, p, label, hint, value, multiline);
    }

    static LinearLayout segmentedRow(Context ctx, Palette p, String title, String[] labels,
                                     int selectedIdx, IntConsumer onSelect) {
        LinearLayout track = new LinearLayout(ctx);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setGravity(Gravity.CENTER_VERTICAL);
        track.setBackground(roundRectStroke(ctx, p.bg, p.stroke, 0.8f, 999f));
        int pad = dp(ctx, 3);
        track.setPadding(pad, pad, pad, pad);

        float trackEstPx = pad * 2f;
        if (labels != null) {
            for (int i = 0; i < labels.length; i++) {
                final int idx = i;
                boolean sel = idx == selectedIdx;
                TextView seg = text(ctx, labels[i], 12.5f,
                    sel ? p.accentText : p.textSecondary, sel ? SANS_BOLD : SANS_MED);
                ellipsizeSingle(seg);
                seg.setGravity(Gravity.CENTER);
                seg.setMinimumHeight(dp(ctx, 30));
                seg.setPadding(dp(ctx, 11), dp(ctx, 5), dp(ctx, 11), dp(ctx, 5));
                seg.setBackground(sel
                    ? rippleRound(ctx, p.accentSoft, p.accentPressed, 999f)
                    : rippleRound(ctx, Color.TRANSPARENT, p.surfacePressed, 999f));
                seg.setClickable(true);
                seg.setFocusable(true);
                seg.setOnClickListener(v -> {
                    if (idx != selectedIdx && onSelect != null) onSelect.accept(idx);
                });
                trackEstPx += seg.getPaint().measureText(labels[i]) + dp(ctx, 22) + (i > 0 ? dp(ctx, 2) : 0);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) slp.setMarginStart(dp(ctx, 2));
                track.addView(seg, slp);
            }
        }

        boolean hasTitle = title != null && !title.isEmpty();
        TextView tv = hasTitle ? text(ctx, title, 15.5f, p.textPrimary, SANS_MED) : null;
        int availPx = Math.min(dp(ctx, 420), ctx.getResources().getDisplayMetrics().widthPixels - dp(ctx, 96));
        boolean stackVertical = hasTitle && (tv.getPaint().measureText(title) + trackEstPx + dp(ctx, 46) > availPx);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(stackVertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setGravity(stackVertical ? Gravity.START : Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 56));
        row.setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10));

        if (hasTitle) {
            if (stackVertical) {
                row.addView(tv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            } else {
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                tlp.setMarginEnd(dp(ctx, 12));
                row.addView(tv, tlp);
            }
        }
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (stackVertical) trackLp.topMargin = dp(ctx, 8);
        row.addView(track, trackLp);
        return row;
    }

    public static final class SubPage {
        final LinearLayout root;
        final FrameLayout topBar;
        final ImageView backBtn;
        final TextView collapsedTitle;
        public final LinearLayout rightActions;
        final ScrollView scroll;
        final LinearLayout scrollCol;
        final TextView bigTitle;
        final TextView bigSub;
        public final LinearLayout col;
        final LinearLayout bottomBarWrap;
        final LinearLayout bottomBar;

        private final Activity act;
        private final boolean allowWide;
        private int insetLeft, insetTop, insetRight, insetBottom;

        SubPage(Activity act, Palette p, String title, String subtitle, boolean allowWide) {
            this.act = act;
            this.allowWide = allowWide;

            root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(p.bg);

            topBar = new FrameLayout(act);
            topBar.setMinimumHeight(dp(act, 52));

            backBtn = iconButton(act, p, R.drawable.ic_back, p.textPrimary, I18n.t(S.common_back));
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                dp(act, 40), dp(act, 40), Gravity.START | Gravity.CENTER_VERTICAL);
            blp.setMarginStart(dp(act, 8));
            backBtn.setOnClickListener(v -> act.finish());
            topBar.addView(backBtn, blp);

            collapsedTitle = text(act, title != null ? title : "", 17f, p.textPrimary, SANS_BOLD);
            ellipsizeSingle(collapsedTitle);
            collapsedTitle.setAlpha(0f);
            FrameLayout.LayoutParams ctlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            ctlp.setMarginStart(dp(act, 56));
            ctlp.setMarginEnd(dp(act, 56));
            topBar.addView(collapsedTitle, ctlp);

            rightActions = new LinearLayout(act);
            rightActions.setOrientation(LinearLayout.HORIZONTAL);
            rightActions.setGravity(Gravity.CENTER_VERTICAL);
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
            rlp.setMarginEnd(dp(act, 8));
            topBar.addView(rightActions, rlp);

            root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            scroll = new ScrollView(act);
            scroll.setClipToPadding(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

            scrollCol = centeredColumn(act, allowWide);
            bigTitle = text(act, "", 28f, p.textPrimary, SANS_BOLD);
            scrollCol.addView(bigTitle);

            bigSub = text(act, "", 13.5f, p.textSecondary, SANS);
            bigSub.setPadding(dp(act, 2), 0, dp(act, 2), dp(act, 12));
            scrollCol.addView(bigSub);

            scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
                float start = dp(act, 32), end = dp(act, 84);
                float a = Math.max(0f, Math.min(1f, (sy - start) / (end - start)));
                collapsedTitle.setAlpha(a);
                float inv = 1f - a * 0.65f;
                bigTitle.setAlpha(inv);
                bigSub.setAlpha(inv);
            });

            col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            scrollCol.addView(col, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            scroll.addView(scrollCol);
            root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            bottomBarWrap = new LinearLayout(act);
            bottomBarWrap.setOrientation(LinearLayout.VERTICAL);
            bottomBarWrap.setBackgroundColor(p.navBg);
            bottomBarWrap.setVisibility(View.GONE);
            bottomBarWrap.addView(hairline(act, p, 0));

            bottomBar = new LinearLayout(act);
            bottomBar.setOrientation(LinearLayout.HORIZONTAL);
            bottomBar.setGravity(Gravity.CENTER_VERTICAL);
            bottomBarWrap.addView(bottomBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            root.addView(bottomBarWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            setTitle(title);
            setSubtitle(subtitle);
            refreshHorizontalPadding();
            act.setContentView(root);
            applySystemBarInsets(root, true, this::updateInsets);
        }

        public void setTitle(String title) {
            String t = title != null ? title : "";
            collapsedTitle.setText(t);
            bigTitle.setText(t);
        }

        public void setSubtitle(String subtitle) {
            boolean has = subtitle != null && !subtitle.isEmpty();
            bigSub.setText(has ? subtitle : "");
            bigSub.setVisibility(has ? View.VISIBLE : View.GONE);
            bigTitle.setPadding(dp(act, 2), dp(act, 8), dp(act, 2), dp(act, has ? 2 : 12));
        }

        void setBottomBarVisible(boolean visible) {
            bottomBarWrap.setVisibility(visible ? View.VISIBLE : View.GONE);
            applyCachedInsets();
        }

        void refreshHorizontalPadding() {
            int swPx = act.getResources().getDisplayMetrics().widthPixels;
            int availPx = Math.max(0, swPx - insetLeft - insetRight);
            int maxPx = maxContentWidthPx(act, allowWide);
            int side = dp(act, 16) + Math.max(0, (availPx - maxPx) / 2);
            scrollCol.setPadding(side, 0, side, dp(act, 24));
            bottomBar.setPadding(side, dp(act, 10), side, dp(act, 10));
        }

        private void updateInsets(int l, int t, int r, int b) {
            insetLeft = l;
            insetTop = t;
            insetRight = r;
            insetBottom = b;
            applyCachedInsets();
            refreshHorizontalPadding();
        }

        private void applyCachedInsets() {
            topBar.setPadding(insetLeft, insetTop + dp(act, 4), insetRight, dp(act, 4));
            boolean hasBottom = bottomBarWrap.getVisibility() == View.VISIBLE;
            if (hasBottom) {
                scroll.setPadding(insetLeft, 0, insetRight, dp(act, 12));
                bottomBarWrap.setPadding(insetLeft, 0, insetRight, insetBottom);
            } else {
                scroll.setPadding(insetLeft, 0, insetRight, insetBottom + dp(act, 12));
                bottomBarWrap.setPadding(insetLeft, 0, insetRight, 0);
            }
        }
    }

    static SubPage subPageScaffold(Activity act, Palette p, String title, String subtitle, boolean allowWide) {
        return new SubPage(act, p, title, subtitle, allowWide);
    }

    public static ScrollView cappedScrollView(Context ctx, float maxScreenFraction) {
        return new ScrollView(ctx) {
            private final Rect vis = new Rect();
            @Override protected void onMeasure(int wSpec, int hSpec) {
                getWindowVisibleDisplayFrame(vis);
                int baseH = vis.height() > 0 ? vis.height() : ctx.getResources().getDisplayMetrics().heightPixels;
                int maxH = Math.round(baseH * maxScreenFraction);
                int mode = MeasureSpec.getMode(hSpec);
                int size = MeasureSpec.getSize(hSpec);
                int cap = (mode == MeasureSpec.UNSPECIFIED) ? maxH : Math.min(size, maxH);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(Math.max(dp(ctx, 100), cap), MeasureSpec.AT_MOST));
            }
        };
    }

    public static final class StyledDialog {
        public final Dialog dialog;
        final LinearLayout card;
        final TextView titleView;
        final LinearLayout bodyHost;
        final android.widget.HorizontalScrollView actionsScroll;
        final LinearLayout actionsRow;
        private final java.lang.ref.WeakReference<Activity> hostAct;

        StyledDialog(Activity act, Palette p, String title, View body) {
            hostAct = new java.lang.ref.WeakReference<>(act);
            dialog = new Dialog(act, p.dark ? R.style.Theme_Oronix_Dialog_Dark : R.style.Theme_Oronix_Dialog_Light);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            card = new LinearLayout(act);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(roundRect(act, p.surface, 22f));
            clipRounded(card, dp(act, 22));
            card.setPadding(dp(act, 20), dp(act, 20), dp(act, 20), dp(act, 16));

            titleView = text(act, "", 18f, p.textPrimary, SANS_BOLD);
            titleView.setPadding(dp(act, 2), 0, dp(act, 2), dp(act, 10));
            card.addView(titleView);
            setTitle(title);

            bodyHost = new LinearLayout(act);
            bodyHost.setOrientation(LinearLayout.VERTICAL);
            if (body != null) {
                bodyHost.addView(body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            card.addView(bodyHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            actionsRow = new LinearLayout(act);
            actionsRow.setOrientation(LinearLayout.HORIZONTAL);
            actionsRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            actionsScroll = new android.widget.HorizontalScrollView(act);
            actionsScroll.setHorizontalScrollBarEnabled(false);
            actionsScroll.setFillViewport(true);
            actionsScroll.setVisibility(View.GONE);
            actionsScroll.addView(actionsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(actionsScroll, lpMatchWrap(act, 16, 0));

            dialog.setContentView(card);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                enableDialogImeResize(w);
                int sw = act.getResources().getDisplayMetrics().widthPixels;
                int targetW = Math.min(dp(act, 460), Math.max(dp(act, 280), sw - dp(act, 48)));
                w.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        }

        void setTitle(String title) {
            boolean has = title != null && !title.isEmpty();
            titleView.setText(has ? title : "");
            titleView.setVisibility(has ? View.VISIBLE : View.GONE);
        }

        public LinearLayout addAction(String label, int bg, int fg, int ripple, Runnable onClick) {
            Context ctx = card.getContext();
            LinearLayout btn = tonalButton(ctx, label, 0, bg, fg, ripple);
            btn.setOnClickListener(v -> {
                if (onClick != null) onClick.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (actionsRow.getChildCount() > 0) lp.setMarginStart(dp(ctx, 8));
            actionsRow.addView(btn, lp);
            actionsScroll.setVisibility(View.VISIBLE);
            return btn;
        }

        public LinearLayout addPrimaryAction(Palette p, String label, Runnable onClick) {
            return addAction(label, p.accentSoft, p.accentText, p.accentPressed, onClick);
        }

        public LinearLayout addSecondaryAction(Palette p, String label, Runnable onClick) {
            return addAction(label, p.surfaceMuted, p.textSecondary, p.surfacePressed, onClick);
        }

        public LinearLayout addDangerAction(Palette p, String label, Runnable onClick) {
            return addAction(label, p.dangerSoft, p.danger, p.surfacePressed, onClick);
        }

        public void show() {
            Activity a = hostAct.get();
            if (a == null || a.isFinishing() || a.isDestroyed()) return;
            try { dialog.show(); } catch (Throwable ignored) {}
        }
        public void dismiss() {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (Throwable ignored) {}
        }
        public boolean isShowing() {
            try { return dialog.isShowing(); } catch (Throwable ignored) { return false; }
        }
    }

    @SuppressWarnings("deprecation")
    private static void enableDialogImeResize(Window w) {
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    public static StyledDialog styledDialog(Activity act, Palette p, String title, View body) {
        return new StyledDialog(act, p, title, body);
    }

    /** Shows a styled confirmation dialog (or single-button alert when {@code onConfirm == null}). */
    public static StyledDialog styledConfirmDialog(Activity act, Palette p, String title, String message,
                                            String confirmLabel, boolean danger, Runnable onConfirm) {
        TextView msgTv = text(act, message != null ? message : "", 14f, p.textSecondary, SANS);
        msgTv.setLineSpacing(dp(act, 3), 1f);
        msgTv.setPadding(dp(act, 2), 0, dp(act, 2), 0);
        StyledDialog sd = styledDialog(act, p, title, msgTv);
        if (onConfirm != null) {
            sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, sd::dismiss);
            sd.addAction(confirmLabel != null ? confirmLabel : I18n.t(S.common_ok),
                danger ? p.dangerSoft : p.accentSoft,
                danger ? p.danger : p.accentText,
                danger ? p.surfacePressed : p.accentPressed,
                () -> {
                    sd.dismiss();
                    onConfirm.run();
                });
        } else {
            sd.addAction(confirmLabel != null ? confirmLabel : I18n.t(S.common_ok),
                p.accentSoft, p.accentText, p.accentPressed, sd::dismiss);
        }
        sd.show();
        return sd;
    }

    public static final class ProgressDialog {
        final StyledDialog styled;
        final TextView messageView;
        final ProgressBar progressBar;

        ProgressDialog(StyledDialog styled, TextView messageView, ProgressBar progressBar) {
            this.styled = styled;
            this.messageView = messageView;
            this.progressBar = progressBar;
        }

        public void update(String text, int percent) {
            if (text != null) messageView.setText(text);
            progressBar.setIndeterminate(percent <= 0);
            if (percent > 0) progressBar.setProgress(Math.min(100, percent));
        }

        public void dismiss() { styled.dismiss(); }
        public boolean isShowing() { return styled.isShowing(); }
    }

    public static ProgressDialog styledProgressDialog(Activity act, Palette p, String title,
                                               String initialMessage, Runnable onCancel) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(act, 2), 0, dp(act, 2), dp(act, 4));
        TextView msg = text(act, initialMessage != null ? initialMessage : I18n.t(S.common_preparing), 13.5f, p.textSecondary, SANS);
        msg.setLineSpacing(dp(act, 2), 1f);
        box.addView(msg);

        ProgressBar pb = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setIndeterminate(true);
        ColorStateList accentTint = ColorStateList.valueOf(p.accent);
        pb.setProgressTintList(accentTint);
        pb.setIndeterminateTintList(accentTint);
        box.addView(pb, lpMatchWrap(act, 14, 0));

        StyledDialog sd = styledDialog(act, p, title, box);
        sd.dialog.setCancelable(false);
        if (onCancel != null) {
            sd.addAction(I18n.t(S.common_cancel), p.surfaceMuted, p.textSecondary, p.surfacePressed, onCancel);
        }
        sd.show();
        return new ProgressDialog(sd, msg, pb);
    }
}
