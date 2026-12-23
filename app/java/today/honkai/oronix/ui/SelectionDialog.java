package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Unified {@link UiKit.StyledDialog} + {@link UiKit#optionRowViews} modal picker
 * for single-choice, tri-state, and multi-option selection.
 */
public final class SelectionDialog {
    public static final class Option {
        public final String key;
        final String title;
        final String subtitle;
        final String badge;
        final int badgeBg;
        final int badgeFg;
        final int iconRes;
        final boolean enabled;

        Option(String key, String title, String subtitle, String badge,
               int badgeBg, int badgeFg, int iconRes, boolean enabled) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.badge = badge;
            this.badgeBg = badgeBg;
            this.badgeFg = badgeFg;
            this.iconRes = iconRes;
            this.enabled = enabled;
        }

        static Option of(String key, String title) {
            return new Option(key, title, null, null, 0, 0, 0, true);
        }

        public static Option of(String key, String title, String subtitle) {
            return new Option(key, title, subtitle, null, 0, 0, 0, true);
        }

        public static Option withBadge(String key, String title, String subtitle, String badge, int bg, int fg) {
            return new Option(key, title, subtitle, badge, bg, fg, 0, true);
        }

        public static Option withIcon(String key, String title, String subtitle, int iconRes) {
            return new Option(key, title, subtitle, null, 0, 0, iconRes, true);
        }
    }

    private SelectionDialog() {}

    public static Builder builder(Activity act, UiKit.Palette p, String title) {
        return new Builder(act, p, title);
    }

    static UiKit.StyledDialog showSingleChoice(Activity act, UiKit.Palette p, String title, String subtitle,
                                               List<Option> options, String selectedKey, Consumer<Option> onSelect) {
        return builder(act, p, title)
            .subtitle(subtitle)
            .options(options)
            .selectedKey(selectedKey)
            .onSelect(onSelect)
            .show();
    }

    static UiKit.StyledDialog showSingleChoice(Activity act, UiKit.Palette p, String title,
                                               String[] labels, int selectedIdx, IntConsumer onSelect) {
        Builder b = builder(act, p, title).selectedIndex(selectedIdx).onSelectIndex(onSelect);
        if (labels != null) {
            for (int i = 0; i < labels.length; i++) {
                b.addOption(Integer.toString(i), labels[i], null);
            }
        }
        return b.show();
    }

    static UiKit.StyledDialog showTriState(Activity act, UiKit.Palette p, String title, String subtitle,
                                           Boolean current, boolean inherited, Consumer<Boolean> onSelect) {
        List<Option> opts = Arrays.asList(
            Option.of("inherit", inherited ? I18n.t(S.inst_tri_follow_on) : I18n.t(S.inst_tri_follow_off)),
            Option.of("on", I18n.t(S.inst_tri_on)),
            Option.of("off", I18n.t(S.inst_tri_off))
        );
        String selKey = current == null ? "inherit" : (current ? "on" : "off");
        return showSingleChoice(act, p, title, subtitle, opts, selKey, opt -> {
            if (onSelect == null) return;
            if ("on".equals(opt.key)) onSelect.accept(Boolean.TRUE);
            else if ("off".equals(opt.key)) onSelect.accept(Boolean.FALSE);
            else onSelect.accept(null);
        });
    }

    public static UiKit.StyledDialog showMultiChoice(Activity act, UiKit.Palette p, String title, String subtitle,
                                              List<Option> options, boolean[] initialChecked,
                                              String confirmLabel, Consumer<boolean[]> onConfirm) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        int n = options != null ? options.size() : 0;
        boolean[] checked = new boolean[n];
        if (initialChecked != null) {
            System.arraycopy(initialChecked, 0, checked, 0, Math.min(n, initialChecked.length));
        }

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subTv = UiKit.text(act, subtitle, 12.5f, p.textSecondary, UiKit.SANS);
            subTv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 10));
            body.addView(subTv);
        }

        LinearLayout listCard = new LinearLayout(act);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
        UiKit.clipRounded(listCard, UiKit.dp(act, 14));

        for (int i = 0; i < n; i++) {
            if (i > 0) listCard.addView(UiKit.hairline(act, p, 14));
            final int idx = i;
            Option opt = options.get(i);
            CheckBox cb = new CheckBox(act);
            cb.setChecked(checked[i]);
            cb.setEnabled(opt.enabled);
            cb.setOnCheckedChangeListener((b, isChecked) -> checked[idx] = isChecked);
            UiKit.SettingsRowViews views = UiKit.settingsRowViews(
                act, p, opt.title, opt.subtitle, cb, opt.enabled ? v -> cb.toggle() : null);
            views.row.setMinimumHeight(UiKit.dp(act, 48));
            views.row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));
            if (!opt.enabled) views.row.setAlpha(0.5f);
            listCard.addView(views.row);
        }

        ScrollView scroll = UiKit.cappedScrollView(act, 0.65f);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(listCard, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(scroll, UiKit.lpMatchWrap(act, 0, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, title, body);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, confirmLabel != null ? confirmLabel : I18n.t(S.common_ok), () -> {
            sd.dismiss();
            if (onConfirm != null) onConfirm.accept(checked);
        });
        sd.show();
        return sd;
    }

    public static final class Builder {
        private final Activity act;
        private final UiKit.Palette p;
        private final String title;
        private String subtitle;
        private final List<Option> options = new ArrayList<>();
        private String selectedKey;
        private int selectedIndex = -1;
        private Consumer<Option> onSelect;
        private IntConsumer onSelectIndex;
        private String cancelLabel;
        private boolean showCancel = true;
        private String secondaryLabel;
        private boolean secondaryDanger;
        private Runnable onSecondary;

        Builder(Activity act, UiKit.Palette p, String title) {
            this.act = act;
            this.p = p;
            this.title = title;
        }

        Builder subtitle(String subtitle) { this.subtitle = subtitle; return this; }
        Builder options(List<Option> list) { if (list != null) options.addAll(list); return this; }
        public Builder addOption(Option opt) { if (opt != null) options.add(opt); return this; }
        public Builder addOption(String key, String title, String subtitle) {
            options.add(Option.of(key, title, subtitle));
            return this;
        }
        public Builder selectedKey(String key) { this.selectedKey = key; return this; }
        Builder selectedIndex(int idx) { this.selectedIndex = idx; return this; }
        public Builder onSelect(Consumer<Option> cb) { this.onSelect = cb; return this; }
        public Builder onSelectIndex(IntConsumer cb) { this.onSelectIndex = cb; return this; }
        Builder cancelLabel(String label) { this.cancelLabel = label; this.showCancel = true; return this; }
        Builder hideCancel() { this.showCancel = false; return this; }

        Builder secondaryAction(String label, Runnable onClick) {
            this.secondaryLabel = label;
            this.secondaryDanger = false;
            this.onSecondary = onClick;
            return this;
        }

        Builder dangerSecondaryAction(String label, Runnable onClick) {
            this.secondaryLabel = label;
            this.secondaryDanger = true;
            this.onSecondary = onClick;
            return this;
        }

        public UiKit.StyledDialog show() {
            if (act == null || act.isFinishing() || act.isDestroyed()) return null;

            LinearLayout body = new LinearLayout(act);
            body.setOrientation(LinearLayout.VERTICAL);
            if (subtitle != null && !subtitle.isEmpty()) {
                TextView subTv = UiKit.text(act, subtitle, 12.5f, p.textSecondary, UiKit.SANS);
                subTv.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 10));
                body.addView(subTv);
            }

            LinearLayout listCard = new LinearLayout(act);
            listCard.setOrientation(LinearLayout.VERTICAL);
            listCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
            UiKit.clipRounded(listCard, UiKit.dp(act, 14));

            UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
            for (int i = 0; i < options.size(); i++) {
                if (i > 0) listCard.addView(UiKit.hairline(act, p, 14));
                final int idx = i;
                final Option opt = options.get(i);
                boolean selected = (selectedIndex >= 0) ? (idx == selectedIndex) : Objects.equals(opt.key, selectedKey);
                View badge = (opt.badge != null && !opt.badge.isEmpty())
                    ? UiKit.pill(act, opt.badge,
                        opt.badgeBg != 0 ? opt.badgeBg : p.accentSoft,
                        opt.badgeFg != 0 ? opt.badgeFg : p.accentText,
                        0, 20, 10.5f, 999f)
                    : null;
                Runnable click = opt.enabled ? () -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    if (onSelect != null) onSelect.accept(opt);
                    if (onSelectIndex != null) onSelectIndex.accept(idx);
                } : null;

                UiKit.SettingsRowViews views = UiKit.optionRowViews(
                    act, p, opt.title, opt.subtitle, selected, badge, click);
                views.row.setMinimumHeight(UiKit.dp(act, 48));
                views.row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 14), UiKit.dp(act, 10));
                if (!opt.enabled) views.row.setAlpha(0.5f);
                if (opt.iconRes != 0) {
                    ImageView iv = new ImageView(act);
                    iv.setImageResource(opt.iconRes);
                    iv.setImageTintList(ColorStateList.valueOf(selected ? p.accent : p.textSecondary));
                    LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(UiKit.dp(act, 18), UiKit.dp(act, 18));
                    ilp.setMarginEnd(UiKit.dp(act, 10));
                    views.row.addView(iv, 0, ilp);
                }
                listCard.addView(views.row);
            }

            ScrollView scroll = UiKit.cappedScrollView(act, 0.65f);
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scroll.addView(listCard, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            body.addView(scroll, UiKit.lpMatchWrap(act, 0, 0));

            UiKit.StyledDialog sd = UiKit.styledDialog(act, p, title, body);
            dlgRef[0] = sd;
            if (secondaryLabel != null && !secondaryLabel.isEmpty() && onSecondary != null) {
                Runnable actRun = () -> {
                    sd.dismiss();
                    onSecondary.run();
                };
                if (secondaryDanger) sd.addDangerAction(p, secondaryLabel, actRun);
                else sd.addSecondaryAction(p, secondaryLabel, actRun);
            }
            if (showCancel) {
                sd.addSecondaryAction(p, cancelLabel != null ? cancelLabel : I18n.t(S.common_cancel), sd::dismiss);
            }
            sd.show();
            return sd;
        }
    }
}
