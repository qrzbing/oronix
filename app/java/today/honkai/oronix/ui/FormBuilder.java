package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Declarative, chainable Micro UI DSL over {@link UiKit} primitives.
 * Targets a vertical {@link LinearLayout} container and auto-inserts dividers between card rows.
 */
public final class FormBuilder {
    private final Context ctx;
    private final UiKit.Palette p;
    private final LinearLayout container;

    private FormBuilder(Context ctx, UiKit.Palette p, LinearLayout container) {
        this.ctx = ctx;
        this.p = p;
        this.container = container;
    }

    public static FormBuilder into(Activity act, UiKit.Palette p, LinearLayout container) {
        return new FormBuilder(act, p, container);
    }

    public static FormBuilder into(Context ctx, UiKit.Palette p, LinearLayout container) {
        return new FormBuilder(ctx, p, container);
    }

    FormBuilder header(String title) {
        if (title != null && !title.isEmpty()) {
            container.addView(UiKit.sectionHeader(ctx, p, title));
        }
        return this;
    }

    FormBuilder header(String title, int topMarginDp) {
        if (title != null && !title.isEmpty()) {
            TextView hdr = UiKit.sectionHeader(ctx, p, title);
            ViewGroup.LayoutParams lp = hdr.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) lp).topMargin = UiKit.dp(ctx, topMarginDp);
            }
            container.addView(hdr);
        }
        return this;
    }

    public FormBuilder section(String title, Consumer<CardBuilder> block) {
        header(title);
        return card(0, block);
    }

    public FormBuilder section(String title, int headerTopMarginDp, Consumer<CardBuilder> block) {
        header(title, headerTopMarginDp);
        return card(0, block);
    }

    FormBuilder card(Consumer<CardBuilder> block) {
        return card(6, block);
    }

    public FormBuilder card(int topMarginDp, Consumer<CardBuilder> block) {
        LinearLayout card = UiKit.groupedCard(ctx, p);
        if (block != null) block.accept(new CardBuilder(ctx, p, card));
        container.addView(card, UiKit.lpMatchWrap(ctx, topMarginDp, 0));
        return this;
    }

    FormBuilder surfaceCard(Consumer<LinearLayout> block) {
        return surfaceCard(6, block);
    }

    FormBuilder surfaceCard(int topMarginDp, Consumer<LinearLayout> block) {
        LinearLayout card = UiKit.surfaceCard(ctx, p);
        if (block != null) block.accept(card);
        container.addView(card, UiKit.lpMatchWrap(ctx, topMarginDp, 0));
        return this;
    }

    FormBuilder radioSection(String title, List<RadioOption> options, String selectedKey,
                             Consumer<String> onSelect) {
        return section(title, card -> addRadioOptions(card, options, selectedKey, onSelect));
    }

    FormBuilder radioCard(int topMarginDp, List<RadioOption> options, String selectedKey,
                          Consumer<String> onSelect) {
        return card(topMarginDp, card -> addRadioOptions(card, options, selectedKey, onSelect));
    }

    private static void addRadioOptions(CardBuilder card, List<RadioOption> options,
                                        String selectedKey, Consumer<String> onSelect) {
        if (options == null) return;
        for (RadioOption opt : options) {
            boolean selected = Objects.equals(opt.key, selectedKey);
            card.option(opt.title, opt.subtitle, selected, () -> {
                if (!selected && onSelect != null) onSelect.accept(opt.key);
            });
        }
    }

    FormBuilder inlineCustomForm(Consumer<CustomFormSpec> configurer) {
        CustomFormSpec spec = new CustomFormSpec();
        if (configurer != null) configurer.accept(spec);
        return inlineCustomForm(spec);
    }

    FormBuilder inlineCustomForm(CustomFormSpec spec) {
        if (spec == null) return this;
        LinearLayout card = UiKit.surfaceCard(ctx, p);
        UiKit.InputField field = UiKit.inputField(
            ctx, p, spec.label, spec.hint, spec.initialValue, spec.multiline);
        if (spec.inputType != 0) field.edit.setInputType(spec.inputType);
        if (spec.monospace) field.setMonospace();
        if (spec.minLines > 0) field.edit.setMinLines(spec.minLines);
        if (spec.onDraftChanged != null || spec.liveValidator != null) {
            field.onTextChanged(text -> {
                if (spec.onDraftChanged != null) spec.onDraftChanged.accept(text);
                if (spec.liveValidator != null) {
                    String err = spec.liveValidator.apply(text);
                    if (err != null && !err.isEmpty()) field.setError(err);
                }
            });
        }
        card.addView(field.root, UiKit.lpMatchWrap(ctx, 0, 0));

        boolean hasTip = spec.tip != null && !spec.tip.isEmpty();
        if (hasTip) {
            TextView tip = UiKit.text(ctx, spec.tip, 12f, p.textSecondary, UiKit.SANS);
            tip.setPadding(UiKit.dp(ctx, 2), UiKit.dp(ctx, 8), UiKit.dp(ctx, 2), UiKit.dp(ctx, 12));
            card.addView(tip);
        }

        LinearLayout btns = UiKit.buttonRow(ctx);
        if (spec.primaryLabel != null && !spec.primaryLabel.isEmpty()) {
            LinearLayout primaryBtn = UiKit.tonalButton(
                ctx, spec.primaryLabel, spec.primaryIconRes, p.accentSoft, p.accentText, p.accentPressed);
            primaryBtn.setOnClickListener(v -> {
                if (spec.onSubmit != null) {
                    String err = spec.onSubmit.apply(field.getTrimmed());
                    if (err != null && !err.isEmpty()) field.setError(err);
                }
            });
            btns.addView(primaryBtn);
        }
        if (spec.secondaryLabel != null && !spec.secondaryLabel.isEmpty() && spec.onSecondary != null) {
            LinearLayout secondaryBtn = UiKit.tonalButton(
                ctx, spec.secondaryLabel, 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
            secondaryBtn.setOnClickListener(v -> spec.onSecondary.run());
            btns.addView(secondaryBtn, UiKit.lpWrap(ctx, btns.getChildCount() > 0 ? 8 : 0, 0, 0, 0));
        }
        if (btns.getChildCount() > 0) {
            card.addView(btns, UiKit.lpMatchWrap(ctx, hasTip ? 0 : 12, 0));
        }
        container.addView(card, UiKit.lpMatchWrap(ctx, spec.topMarginDp, 0));
        return this;
    }

    FormBuilder banner(String text, int bg, int fg) {
        return banner(text, bg, fg, 6, 4);
    }

    public FormBuilder banner(String text, int bg, int fg, int topMarginDp, int bottomMarginDp) {
        container.addView(UiKit.bannerBox(ctx, text, bg, fg), UiKit.lpMatchWrap(ctx, topMarginDp, bottomMarginDp));
        return this;
    }

    public FormBuilder footer(String text) {
        if (text != null && !text.isEmpty()) {
            container.addView(UiKit.footerNote(ctx, p, text));
        }
        return this;
    }

    FormBuilder emptyState(int iconRes, String title, String subtitle) {
        return emptyState(iconRes, title, subtitle, null, 0, null);
    }

    FormBuilder emptyState(int iconRes, String title, String subtitle,
                           String actionLabel, int actionIconRes, Runnable onAction) {
        container.addView(
            UiKit.emptyStateCard(ctx, p, iconRes, title, subtitle, actionLabel, actionIconRes, onAction),
            UiKit.lpMatchWrap(ctx, 0, 0));
        return this;
    }

    public FormBuilder addView(View view, int topMarginDp) {
        return addView(view, topMarginDp, 0);
    }

    FormBuilder addView(View view, int topMarginDp, int bottomMarginDp) {
        if (view != null) container.addView(view, UiKit.lpMatchWrap(ctx, topMarginDp, bottomMarginDp));
        return this;
    }

    FormBuilder addWrapView(View view, int topMarginDp) {
        if (view != null) container.addView(view, UiKit.lpWrap(ctx, 0, topMarginDp, 0, 0));
        return this;
    }

    static final class RadioOption {
        final String key;
        final String title;
        final String subtitle;

        RadioOption(String key, String title, String subtitle) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
        }

        static RadioOption of(String key, String title, String subtitle) {
            return new RadioOption(key, title, subtitle);
        }
    }

    static final class CustomFormSpec {
        String label;
        String hint;
        String initialValue;
        String tip;
        int inputType;
        boolean monospace;
        boolean multiline;
        int minLines;
        Consumer<String> onDraftChanged;
        Function<String, String> liveValidator;
        String primaryLabel;
        int primaryIconRes;
        Function<String, String> onSubmit;
        String secondaryLabel;
        Runnable onSecondary;
        int topMarginDp = 10;

        CustomFormSpec label(String v) { this.label = v; return this; }
        CustomFormSpec hint(String v) { this.hint = v; return this; }
        CustomFormSpec value(String v) { this.initialValue = v; return this; }
        CustomFormSpec tip(String v) { this.tip = v; return this; }
        CustomFormSpec inputType(int v) { this.inputType = v; return this; }
        CustomFormSpec monospace() { this.monospace = true; return this; }
        CustomFormSpec multiline(int minLines) { this.multiline = true; this.minLines = minLines; return this; }
        CustomFormSpec topMargin(int dp) { this.topMarginDp = dp; return this; }
        CustomFormSpec onDraftChanged(Consumer<String> cb) { this.onDraftChanged = cb; return this; }
        CustomFormSpec liveValidator(Function<String, String> fn) { this.liveValidator = fn; return this; }

        CustomFormSpec primary(String label, Function<String, String> onSubmit) {
            this.primaryLabel = label;
            this.primaryIconRes = 0;
            this.onSubmit = onSubmit;
            return this;
        }

        CustomFormSpec primary(String label, int iconRes, Function<String, String> onSubmit) {
            this.primaryLabel = label;
            this.primaryIconRes = iconRes;
            this.onSubmit = onSubmit;
            return this;
        }

        CustomFormSpec secondary(String label, Runnable onSecondary) {
            this.secondaryLabel = label;
            this.onSecondary = onSecondary;
            return this;
        }
    }

    public static final class CardBuilder {
        private final Context ctx;
        private final UiKit.Palette p;
        private final LinearLayout card;
        private int rowCount;
        private UiKit.SettingsRowViews lastRow;

        public CardBuilder(Context ctx, UiKit.Palette p, LinearLayout card) {
            this.ctx = ctx;
            this.p = p;
            this.card = card;
        }

        private void beforeRow() {
            if (rowCount > 0) card.addView(UiKit.hairline(ctx, p, 18));
            rowCount++;
        }

        public CardBuilder toggle(String title, String subtitle, boolean checked, Consumer<Boolean> onChanged) {
            beforeRow();
            Switch sw = new Switch(ctx);
            sw.setChecked(checked);
            if (onChanged != null) {
                sw.setOnCheckedChangeListener((b, on) -> onChanged.accept(on));
            }
            lastRow = UiKit.settingsRowViews(ctx, p, title, subtitle, sw, v -> sw.toggle());
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder nav(String title, String subtitle, Runnable onClick) {
            return nav(title, subtitle, null, onClick);
        }

        public CardBuilder nav(String title, String subtitle, String valueOrNull, Runnable onClick) {
            beforeRow();
            View trailing = (valueOrNull != null && !valueOrNull.isEmpty())
                ? UiKit.valueChevron(ctx, p, valueOrNull)
                : UiKit.chevron(ctx, p);
            lastRow = UiKit.settingsRowViews(ctx, p, title, subtitle, trailing,
                onClick != null ? v -> onClick.run() : null);
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder info(String title, String subtitle) {
            return info(title, subtitle, null);
        }

        public CardBuilder info(String title, String subtitle, View trailing) {
            beforeRow();
            lastRow = UiKit.settingsRowViews(ctx, p, title, subtitle, trailing, null);
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder action(String title, String subtitle, boolean danger, Runnable onClick) {
            return action(title, subtitle, danger, null, onClick);
        }

        CardBuilder action(String title, String subtitle, boolean danger, View trailing, Runnable onClick) {
            beforeRow();
            lastRow = UiKit.settingsRowViews(ctx, p, title, subtitle, trailing,
                onClick != null ? v -> onClick.run() : null);
            if (danger) lastRow.setTitleColor(p.danger);
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder segmented(String title, String[] labels, int selectedIdx, IntConsumer onSelect) {
            return segmented(title, null, labels, selectedIdx, onSelect);
        }

        CardBuilder segmented(String title, String subtitle, String[] labels, int selectedIdx, IntConsumer onSelect) {
            beforeRow();
            card.addView(UiKit.segmentedRow(ctx, p, title, labels, selectedIdx, onSelect));
            if (subtitle != null && !subtitle.isEmpty()) {
                TextView cap = UiKit.text(ctx, subtitle, 12f, p.textSecondary, UiKit.SANS);
                cap.setPadding(UiKit.dp(ctx, 18), 0, UiKit.dp(ctx, 16), UiKit.dp(ctx, 12));
                card.addView(cap);
            }
            lastRow = null;
            return this;
        }

        CardBuilder option(String title, String subtitle, boolean selected, Runnable onClick) {
            return option(title, subtitle, selected, null, onClick);
        }

        CardBuilder option(String title, String subtitle, boolean selected, View extraTrailing, Runnable onClick) {
            beforeRow();
            lastRow = UiKit.optionRowViews(ctx, p, title, subtitle, selected, extraTrailing, onClick);
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder row(String title, String subtitle, View trailing, Runnable onClick) {
            beforeRow();
            lastRow = UiKit.settingsRowViews(ctx, p, title, subtitle, trailing,
                onClick != null ? v -> onClick.run() : null);
            card.addView(lastRow.row);
            return this;
        }

        public CardBuilder custom(View view) {
            return custom(view, true);
        }

        public CardBuilder custom(View view, boolean withDivider) {
            if (view == null) return this;
            if (withDivider) beforeRow();
            card.addView(view);
            lastRow = null;
            return this;
        }

        public UiKit.SettingsRowViews lastRow() {
            return lastRow;
        }

        CardBuilder onLastLongClick(Runnable onLongClick) {
            if (lastRow != null) lastRow.setOnLongClick(onLongClick);
            return this;
        }
    }
}
