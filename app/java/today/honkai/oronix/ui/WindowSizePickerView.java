package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.display.ViewportLayoutLogic;

/**
 * Shared reusable window-size preset + custom W×H picker widget designed to unify
 * live window resizing ({@code RunningTasksDialog}) and per-app override forms
 * ({@code InstanceAppDialogs}).
 */
final class WindowSizePickerView extends LinearLayout {
    private static final String CUSTOM_KEY = "__custom__";

    private final Activity act;
    private final UiKit.Palette p;
    private final boolean liveDialogMode;

    private String selectedPresetKey;
    private boolean customSelected;
    private TextView selectorValueTv;
    private LinearLayout customBox;
    private EditText widthEt;
    private EditText heightEt;
    private CheckBox aspectFitCb;
    private TextView errorTv;
    private Runnable onChangedListener;

    private WindowSizePickerView(Activity act, UiKit.Palette p, String currentSpec,
                                 boolean liveDialogMode, Consumer<String> onApply) {
        super(act);
        this.act = act;
        this.p = p;
        this.liveDialogMode = liveDialogMode;
        setOrientation(VERTICAL);

        String curNorm = ViewportLayoutLogic.normalizeWindowSize(currentSpec);
        ViewportLayoutLogic.ViewportSpec parsed = ViewportLayoutLogic.parseWindowSize(curNorm);
        boolean matchedPreset = false;
        for (String preset : ViewportLayoutLogic.WIN_SIZE_PRESETS) {
            if (preset.equals(curNorm)) {
                matchedPreset = true;
                selectedPresetKey = preset;
                break;
            }
        }
        if (!matchedPreset) {
            if (curNorm.isEmpty()) {
                selectedPresetKey = ViewportLayoutLogic.WIN_SIZE_PRESETS[0];
                customSelected = false;
            } else {
                selectedPresetKey = CUSTOM_KEY;
                customSelected = true;
            }
        }

        if (liveDialogMode) {
            buildLivePresetsCard(curNorm, onApply);
            buildCustomSection(parsed, !matchedPreset, onApply);
        } else {
            buildInlineSelectorRow();
            buildCustomSection(parsed, customSelected, null);
            customBox.setVisibility(customSelected ? VISIBLE : GONE);
        }
    }

    /** Preset list card + always-visible custom W×H row with immediate Apply button (for live dialogs). */
    static WindowSizePickerView forLiveDialog(Activity act, UiKit.Palette p,
                                              String currentSpec, Consumer<String> onApply) {
        return new WindowSizePickerView(act, p, currentSpec, true, onApply);
    }

    /** Compact selector row opening {@link SelectionDialog} + collapsible custom W×H box (for edit forms). */
    static WindowSizePickerView forInlineForm(Activity act, UiKit.Palette p, String currentSpec) {
        return new WindowSizePickerView(act, p, currentSpec, false, null);
    }

    void setOnChangedListener(Runnable listener) {
        this.onChangedListener = listener;
    }

    boolean isCustomSelected() {
        return customSelected;
    }

    /**
     * Returns the normalized window size spec ("" for follow-screen default),
     * or {@code null} when custom mode is active and W×H input is invalid.
     */
    String resolveSpec() {
        if (!liveDialogMode && !customSelected) {
            return selectedPresetKey != null ? selectedPresetKey : "";
        }
        return parseCustomSpec();
    }

    String invalidErrorMessage() {
        return I18n.t(S.tasks_win_size_err_invalid,
            ViewportLayoutLogic.WIN_SIZE_MIN_PX, ViewportLayoutLogic.WIN_SIZE_MAX_PX);
    }

    void setError(String msg) {
        if (errorTv == null) return;
        boolean err = msg != null && !msg.isEmpty();
        errorTv.setText(err ? msg : "");
        errorTv.setVisibility(err ? VISIBLE : GONE);
    }

    private void buildLivePresetsCard(String curNorm, Consumer<String> onApply) {
        LinearLayout presetsCard = new LinearLayout(act);
        presetsCard.setOrientation(VERTICAL);
        presetsCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
        UiKit.clipRounded(presetsCard, UiKit.dp(act, 14));

        for (int i = 0; i < ViewportLayoutLogic.WIN_SIZE_PRESETS.length; i++) {
            String preset = ViewportLayoutLogic.WIN_SIZE_PRESETS[i];
            boolean selected = preset.equals(curNorm);
            if (i > 0) presetsCard.addView(UiKit.hairline(act, p, 14));
            UiKit.SettingsRowViews opt = UiKit.optionRowViews(act, p,
                ViewportLayoutLogic.formatWindowSizeLabel(preset), null, selected, null, () -> {
                    if (onApply != null) onApply.accept(preset);
                });
            opt.row.setMinimumHeight(UiKit.dp(act, 46));
            opt.row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 9), UiKit.dp(act, 14), UiKit.dp(act, 9));
            presetsCard.addView(opt.row);
        }
        addView(presetsCard, UiKit.lpMatchWrap(act, 0, 12));
    }

    private void buildInlineSelectorRow() {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(act, 44));
        row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));
        row.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 12f));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> openPresetPicker());

        selectorValueTv = UiKit.text(act, currentSelectorLabel(), 14.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(selectorValueTv);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(UiKit.dp(act, 8));
        row.addView(selectorValueTv, tlp);
        row.addView(UiKit.chevron(act, p));
        addView(row, UiKit.lpMatchWrap(act, 0, 0));
    }

    private void openPresetPicker() {
        List<SelectionDialog.Option> opts = new ArrayList<>(ViewportLayoutLogic.WIN_SIZE_PRESETS.length + 1);
        for (String preset : ViewportLayoutLogic.WIN_SIZE_PRESETS) {
            opts.add(SelectionDialog.Option.of(preset, ViewportLayoutLogic.formatWindowSizeLabel(preset)));
        }
        opts.add(SelectionDialog.Option.of(CUSTOM_KEY, I18n.t(S.inst_winsize_custom_opt)));
        String curKey = customSelected ? CUSTOM_KEY : selectedPresetKey;
        SelectionDialog.showSingleChoice(act, p, I18n.t(S.inst_app_window_size), null, opts, curKey, chosen -> {
            if (CUSTOM_KEY.equals(chosen.key)) {
                customSelected = true;
                selectedPresetKey = CUSTOM_KEY;
            } else {
                customSelected = false;
                selectedPresetKey = chosen.key;
                setError(null);
            }
            if (selectorValueTv != null) selectorValueTv.setText(currentSelectorLabel());
            if (customBox != null) customBox.setVisibility(customSelected ? VISIBLE : GONE);
            notifyChanged();
        });
    }

    private String currentSelectorLabel() {
        if (customSelected) return I18n.t(S.inst_winsize_custom_opt);
        return ViewportLayoutLogic.formatWindowSizeLabel(selectedPresetKey != null ? selectedPresetKey : "");
    }

    private void buildCustomSection(ViewportLayoutLogic.ViewportSpec parsed, boolean prefillCustom,
                                    Consumer<String> onApply) {
        customBox = new LinearLayout(act);
        customBox.setOrientation(VERTICAL);

        if (liveDialogMode) {
            TextView customLbl = UiKit.text(act,
                I18n.t(S.tasks_win_size_custom_label, ViewportLayoutLogic.WIN_SIZE_MIN_PX, ViewportLayoutLogic.WIN_SIZE_MAX_PX),
                12.5f, p.textSecondary, UiKit.SANS_MED);
            customLbl.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 6));
            customBox.addView(customLbl);
        } else {
            customBox.setPadding(0, UiKit.dp(act, 8), 0, UiKit.dp(act, 2));
        }

        LinearLayout dimRow = new LinearLayout(act);
        dimRow.setOrientation(HORIZONTAL);
        dimRow.setGravity(Gravity.CENTER_VERTICAL);
        widthEt = makeSizeInput(act, p, I18n.t(S.tasks_win_size_width_hint));
        heightEt = makeSizeInput(act, p, I18n.t(S.tasks_win_size_height_hint));
        TextView timesTv = UiKit.text(act, "\u00d7", 15f, p.textSecondary, UiKit.SANS_MED);
        timesTv.setPadding(UiKit.dp(act, 8), 0, UiKit.dp(act, 8), 0);
        dimRow.addView(widthEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dimRow.addView(timesTv);
        dimRow.addView(heightEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        customBox.addView(dimRow, UiKit.lpMatchWrap(act, 0, 8));

        LinearLayout actRow = new LinearLayout(act);
        actRow.setOrientation(HORIZONTAL);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        aspectFitCb = new CheckBox(act);
        aspectFitCb.setText(I18n.t(S.tasks_win_size_aspect_fit));
        aspectFitCb.setTextColor(p.textPrimary);
        aspectFitCb.setTextSize(13.5f);
        actRow.addView(aspectFitCb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (prefillCustom && parsed != null && parsed.mode == ViewportLayoutLogic.ViewportSpec.MODE_FIXED) {
            widthEt.setText(Integer.toString(parsed.width));
            heightEt.setText(Integer.toString(parsed.height));
            aspectFitCb.setChecked(parsed.aspectFit);
        }

        if (liveDialogMode) {
            LinearLayout applyBtn = UiKit.tonalButton(act, I18n.t(S.common_apply),
                0, p.accentSoft, p.accentText, p.accentPressed);
            applyBtn.setMinimumHeight(UiKit.dp(act, 36));
            applyBtn.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 6), UiKit.dp(act, 16), UiKit.dp(act, 6));
            applyBtn.setOnClickListener(v -> {
                String norm = parseCustomSpec();
                if (norm == null) {
                    String err = invalidErrorMessage();
                    setError(err);
                    Toast.makeText(act, err, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (onApply != null) onApply.accept(norm);
            });
            actRow.addView(applyBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        }
        customBox.addView(actRow, UiKit.lpMatchWrap(act, 0, 2));

        errorTv = UiKit.text(act, "", 12f, p.danger, UiKit.SANS);
        errorTv.setPadding(UiKit.dp(act, 2), UiKit.dp(act, 4), UiKit.dp(act, 2), 0);
        errorTv.setVisibility(GONE);
        customBox.addView(errorTv);

        UiKit.watchText(widthEt, s -> { setError(null); notifyChanged(); });
        UiKit.watchText(heightEt, s -> { setError(null); notifyChanged(); });
        aspectFitCb.setOnCheckedChangeListener((b, ch) -> notifyChanged());

        addView(customBox, UiKit.lpMatchWrap(act, 0, 0));
    }

    private String parseCustomSpec() {
        String w = widthEt != null && widthEt.getText() != null ? widthEt.getText().toString().trim() : "";
        String h = heightEt != null && heightEt.getText() != null ? heightEt.getText().toString().trim() : "";
        String raw = w + "x" + h + (aspectFitCb != null && aspectFitCb.isChecked() ? "@fit" : "");
        String norm = ViewportLayoutLogic.normalizeWindowSize(raw);
        return norm.isEmpty() ? null : norm;
    }

    private void notifyChanged() {
        if (onChangedListener != null) onChangedListener.run();
    }

    private static EditText makeSizeInput(Context ctx, UiKit.Palette p, String hint) {
        EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
        et.setGravity(Gravity.CENTER);
        et.setHint(hint);
        et.setTextColor(p.textPrimary);
        et.setHintTextColor(p.textTertiary);
        et.setTextSize(14f);
        et.setTypeface(UiKit.SANS);
        et.setBackground(UiKit.roundRectStroke(ctx, p.bg, p.stroke, 1f, 10f));
        et.setMinimumHeight(UiKit.dp(ctx, 40));
        et.setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 6), UiKit.dp(ctx, 10), UiKit.dp(ctx, 6));
        return et;
    }
}
