package today.honkai.oronix.ui;

import android.app.Activity;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.ImePolicyLogic;

/** Per-app override and custom-app dialogs plus shared selector/viewport UI helpers for InstanceDetailActivity. */
final class InstanceAppDialogs {
    private static final String[] BACK_MODE_KEYS = {
        "", ViewportLayoutLogic.BACK_MODE_ESC, ViewportLayoutLogic.BACK_MODE_NAV_BACK,
        ViewportLayoutLogic.BACK_MODE_BACKGROUND, ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE, ViewportLayoutLogic.BACK_MODE_IGNORE
    };

    private static final String[] RECIPE_KEYS = {
        "", DesktopEntryLogic.RECIPE_KEY_NONE, DesktopEntryLogic.RECIPE_KEY_ELECTRON,
        DesktopEntryLogic.RECIPE_KEY_FIREFOX, DesktopEntryLogic.RECIPE_KEY_ZED, DesktopEntryLogic.RECIPE_KEY_X11,
        DesktopEntryLogic.RECIPE_KEY_WINE
    };

    private static final String[] ORIENT_KEYS = {
        "", ViewportLayoutLogic.ORIENT_LANDSCAPE, ViewportLayoutLogic.ORIENT_PORTRAIT
    };

    private static final String[] IME_MODE_KEYS = {
        "", ImePolicyLogic.IME_MODE_RESIZE, ImePolicyLogic.IME_MODE_OVERLAY, ImePolicyLogic.IME_MODE_PAN
    };

    private static final String[] AUTO_POPUP_KEYS = {
        "", ImePolicyLogic.AUTO_POPUP_ON, ImePolicyLogic.AUTO_POPUP_OFF
    };

    private static final String[] AUTO_SHOW_KEYS = {
        "", ImePolicyLogic.AUTO_SHOW_FOCUS, ImePolicyLogic.AUTO_SHOW_TAP, ImePolicyLogic.AUTO_SHOW_MANUAL
    };

    private static final String[] HW_KBD_MODE_KEYS = {
        "", PrefsStore.EXT_HW_KBD_ANDROID_IME, PrefsStore.EXT_HW_KBD_DIRECT
    };

    private static final String[] FLOATING_BTN_MODE_KEYS = {
        "", ImePolicyLogic.FLOATING_BTN_AUTO, ImePolicyLogic.FLOATING_BTN_ALWAYS, ImePolicyLogic.FLOATING_BTN_NEVER
    };

    private static final String[] IME_DISMISS_KEYS = {
        "", ImePolicyLogic.IME_DISMISS_LATCH, ImePolicyLogic.IME_DISMISS_AUTO_RESET
    };

    private InstanceAppDialogs() {}

    static final class ChoiceField<T> {
        final LinearLayout root;
        final TextView valueView;
        private T value;
        private Runnable onChanged;

        ChoiceField(LinearLayout root, TextView valueView, T initialValue) {
            this.root = root;
            this.valueView = valueView;
            this.value = initialValue;
        }

        T get() { return value; }

        void set(T next, String label) {
            this.value = next;
            valueView.setText(label != null ? label : "");
            if (onChanged != null) onChanged.run();
        }

        void setOnChanged(Runnable onChanged) {
            this.onChanged = onChanged;
        }
    }

    static void showEditAppDialog(Activity act, UiKit.Palette p, Instance inst,
                                  AppCatalog.LinuxApp app, Runnable onChanged) {
        Instance.AppOverride cur = inst.appOverrides.get(app.key);
        if (cur == null) cur = new Instance.AppOverride();

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView note = UiKit.text(act, recipeDescription(app, cur.recipe), 12f, p.textSecondary, UiKit.SANS);
        note.setBackground(UiKit.roundRect(act, p.bg, 10f));
        note.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        box.addView(note, UiKit.lpMatchWrap(act, 0, 0));

        ChoiceField<String> recipeField = null;
        if (!app.terminal || app.recipe != DesktopEntryLogic.RECIPE_NONE || !cur.recipe.isEmpty()) {
            String rName = recipeShortName(app.recipe);
            String auto = (app.recipe != DesktopEntryLogic.RECIPE_NONE && app.recipeAutoDetected)
                ? I18n.t(S.inst_recipe_auto_detected_opt, rName)
                : I18n.t(S.inst_recipe_auto_opt, rName);
            String[] recipeLabels = {
                auto, I18n.t(S.inst_recipe_disable_opt), "Electron / Chromium", "Firefox", "Zed",
                I18n.t(S.inst_recipe_x11_opt), I18n.t(S.inst_recipe_wine_opt)
            };
            recipeField = singleChoiceField(act, p, I18n.t(S.inst_app_recipe),
                RECIPE_KEYS, recipeLabels, cur.recipe);
            ChoiceField<String> rfRef = recipeField;
            recipeField.setOnChanged(() -> note.setText(recipeDescription(app, rfRef.get())));
            box.addView(recipeField.root, UiKit.lpMatchWrap(act, 12, 0));
        }

        int sysS120 = WaylandServer.scale120FromDensity(act.getResources().getDisplayMetrics().density);
        int inheritedS120 = inst.scale120 > 0 ? inst.scale120 : sysS120;
        String inhLabel = inst.scale120 > 0
            ? I18n.t(S.inst_scale_follow_inst, ViewportLayoutLogic.formatScale(inst.scale120))
            : I18n.t(S.inst_scale_follow_sys, ViewportLayoutLogic.formatScale(sysS120));
        int[] scaleVals = buildScaleValues(cur.scale120);
        ChoiceField<Integer> scaleField = null;
        WindowSizePickerView winSizePicker = null;
        if (!app.terminal) {
            scaleField = scaleField(act, p, I18n.t(S.inst_app_scale_label), scaleVals, cur.scale120, inhLabel);
            box.addView(scaleField.root, UiKit.lpMatchWrap(act, 12, 0));

            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_window_size)));
            winSizePicker = WindowSizePickerView.forInlineForm(act, p, cur.windowSize);
            box.addView(winSizePicker, UiKit.lpMatchWrap(act, 0, 0));
        }

        String[] orientLabels = {
            I18n.t(S.common_follow_system), I18n.t(S.inst_orient_opt_land), I18n.t(S.inst_orient_opt_port)
        };
        ChoiceField<String> orientField = singleChoiceField(act, p, I18n.t(S.inst_app_orient_label),
            ORIENT_KEYS, orientLabels, cur.orientation);
        box.addView(orientField.root, UiKit.lpMatchWrap(act, 12, 0));

        if (scaleField != null) {
            TextView previewTv = UiKit.text(act, "", 12f, p.textTertiary, UiKit.SANS);
            previewTv.setPadding(dp(act, 2), dp(act, 6), dp(act, 2), dp(act, 2));
            box.addView(previewTv);
            ChoiceField<Integer> scRef = scaleField;
            WindowSizePickerView wsRef = winSizePicker;
            Runnable updatePreview = () -> {
                int selS = scRef.get();
                String selO = orientField.get();
                String selWs = wsRef != null ? wsRef.resolveSpec() : "";
                if (selWs == null) {
                    previewTv.setText(wsRef.invalidErrorMessage());
                    return;
                }
                int[] wh = physicalScreenSize(act);
                previewTv.setText(ViewportLayoutLogic.formatViewportPreview(wh[0], wh[1], selS, inheritedS120, selO, selWs));
            };
            scaleField.setOnChanged(updatePreview);
            orientField.setOnChanged(updatePreview);
            if (winSizePicker != null) winSizePicker.setOnChangedListener(updatePreview);
            updatePreview.run();
        }

        ChoiceField<String> imeModeField = null;
        ChoiceField<String> autoImeField = null;
        ChoiceField<String> hwKbdModeField = null;
        ChoiceField<String> hwKbdAutoShowField = null;
        ChoiceField<String> floatingBtnField = null;
        ChoiceField<String> imeDismissField = null;
        ChoiceField<String> backModeField = null;
        if (!app.terminal) {
            String[] imeLabels = {
                I18n.t(S.inst_ime_opt_follow, PrefsStore.imeModeLabel(PrefsStore.getImeMode(act))),
                I18n.t(S.inst_ime_opt_resize),
                I18n.t(S.inst_ime_opt_overlay),
                I18n.t(S.inst_ime_opt_pan)
            };
            imeModeField = singleChoiceField(act, p, I18n.t(S.inst_app_ime_layout),
                IME_MODE_KEYS, imeLabels, cur.imeMode);
            box.addView(imeModeField.root, UiKit.lpMatchWrap(act, 12, 0));

            String globalAutoLabel = PrefsStore.imeAutoShowLabel(PrefsStore.getImeAutoShow(act));
            String curAutoOv = ImePolicyLogic.normalizeAutoShowOverride(cur.imeAutoPopup);
            if (curAutoOv.isEmpty() && cur.disableAutoIme) curAutoOv = ImePolicyLogic.AUTO_SHOW_TAP;
            String[] autoLabels = {
                I18n.t(S.inst_ime_opt_follow, globalAutoLabel),
                I18n.t(S.setsec_ime_auto_show_focus_short),
                I18n.t(S.setsec_ime_auto_show_tap_short),
                I18n.t(S.setsec_ime_auto_show_manual_short)
            };
            autoImeField = singleChoiceField(act, p, I18n.t(S.inst_app_auto_ime),
                AUTO_SHOW_KEYS, autoLabels, curAutoOv);
            box.addView(autoImeField.root, UiKit.lpMatchWrap(act, 12, 0));

            String[] hwKbdLabels = {
                I18n.t(S.inst_ime_opt_follow, PrefsStore.hwKbdModeLabel(PrefsStore.getLocalHwKbdMode(act))),
                I18n.t(S.setsec_ime_hw_kbd_android_short),
                I18n.t(S.setsec_ime_hw_kbd_direct_short)
            };
            hwKbdModeField = singleChoiceField(act, p, I18n.t(S.inst_app_hw_kbd_mode),
                HW_KBD_MODE_KEYS, hwKbdLabels, cur.hwKbdMode);
            box.addView(hwKbdModeField.root, UiKit.lpMatchWrap(act, 12, 0));

            String globalHwAutoLabel = I18n.t(PrefsStore.isHwKbdAutoShowImeEnabled(act) ? S.common_enabled : S.common_disabled);
            String[] hwAutoLabels = {
                I18n.t(S.inst_ime_opt_follow, globalHwAutoLabel),
                I18n.t(S.common_enabled),
                I18n.t(S.common_disabled)
            };
            hwKbdAutoShowField = singleChoiceField(act, p, I18n.t(S.inst_app_hw_kbd_auto_show),
                AUTO_POPUP_KEYS, hwAutoLabels, cur.hwKbdAutoShow);
            box.addView(hwKbdAutoShowField.root, UiKit.lpMatchWrap(act, 12, 0));

            String[] btnLabels = {
                I18n.t(S.inst_ime_opt_follow, PrefsStore.imeFloatingBtnModeLabel(PrefsStore.getImeFloatingBtnMode(act))),
                I18n.t(S.setsec_ime_btn_auto_short),
                I18n.t(S.setsec_ime_btn_always_short),
                I18n.t(S.setsec_ime_btn_never_short)
            };
            floatingBtnField = singleChoiceField(act, p, I18n.t(S.inst_app_floating_ime_btn),
                FLOATING_BTN_MODE_KEYS, btnLabels, cur.floatingBtnMode);
            box.addView(floatingBtnField.root, UiKit.lpMatchWrap(act, 12, 0));

            String[] dismissLabels = {
                I18n.t(S.inst_ime_opt_follow, PrefsStore.imeDismissPolicyLabel(PrefsStore.getImeDismissPolicy(act))),
                I18n.t(S.setsec_ime_dismiss_latch_short),
                I18n.t(S.setsec_ime_dismiss_reset_short)
            };
            imeDismissField = singleChoiceField(act, p, I18n.t(S.inst_app_ime_dismiss),
                IME_DISMISS_KEYS, dismissLabels, cur.imeDismissPolicy);
            box.addView(imeDismissField.root, UiKit.lpMatchWrap(act, 12, 0));

            String[] backLabels = {
                I18n.t(S.inst_ime_opt_follow, PrefsStore.backModeLabel(PrefsStore.getBackMode(act))),
                I18n.t(S.inst_back_opt_esc),
                I18n.t(S.distro_back_nav_back),
                I18n.t(S.inst_back_opt_bg),
                I18n.t(S.distro_back_double_close),
                I18n.t(S.inst_back_opt_ignore)
            };
            backModeField = singleChoiceField(act, p, I18n.t(S.inst_app_back_mode),
                BACK_MODE_KEYS, backLabels, cur.backMode);
            box.addView(backModeField.root, UiKit.lpMatchWrap(act, 12, 0));
        }

        UiKit.InputField argsField = UiKit.inputField(act, p, I18n.t(S.inst_app_extra_args),
            I18n.t(S.inst_app_extra_args_hint), cur.extraArgs, false);
        box.addView(argsField.root, UiKit.lpMatchWrap(act, 12, 0));

        UiKit.InputField envField = UiKit.inputField(act, p, I18n.t(S.inst_app_extra_env),
            I18n.t(S.inst_app_extra_env_hint), cur.extraEnv, true);
        envField.setMonospace();
        envField.edit.setMinLines(2);
        envField.edit.setMaxLines(5);
        box.addView(envField.root, UiKit.lpMatchWrap(act, 12, 0));

        ChoiceField<Boolean> gField = triStateField(act, p, I18n.t(S.main_set_glycin),
            cur.compatGlycin, inst.effectiveCompatGlycin(act));
        box.addView(gField.root, UiKit.lpMatchWrap(act, 12, 0));

        ChoiceField<Boolean> sField = triStateField(act, p, I18n.t(S.main_set_sandbox),
            cur.compatSandbox, inst.effectiveCompatSandbox(act));
        box.addView(sField.root, UiKit.lpMatchWrap(act, 12, 0));

        ScrollView sv = UiKit.cappedScrollView(act, 0.68f);
        sv.addView(box);

        Instance.AppOverride base = cur;
        ChoiceField<Integer> finalScale = scaleField;
        WindowSizePickerView finalWinSize = winSizePicker;
        ChoiceField<String> finalRecipe = recipeField;
        ChoiceField<String> finalImeMode = imeModeField;
        ChoiceField<String> finalAutoIme = autoImeField;
        ChoiceField<String> finalHwKbdMode = hwKbdModeField;
        ChoiceField<String> finalHwKbdAutoShow = hwKbdAutoShowField;
        ChoiceField<String> finalFloatingBtn = floatingBtnField;
        ChoiceField<String> finalImeDismiss = imeDismissField;
        ChoiceField<String> finalBackMode = backModeField;

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, app.name, sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addSecondaryAction(p, I18n.t(S.inst_app_preview_btn), () -> {
            String rKey = finalRecipe != null ? finalRecipe.get() : base.recipe;
            int effRecipe = DesktopEntryLogic.resolveRecipe(app.recipe, rKey);
            Boolean gVal = gField.get();
            Boolean sVal = sField.get();
            String preview = DesktopEntryLogic.buildLaunchScript(
                app.execClean, app.execBase, app.wmClass, app.key, effRecipe, app.workDir, inst.fakeRoot,
                gVal != null ? gVal : inst.effectiveCompatGlycin(act),
                sVal != null ? sVal : inst.effectiveCompatSandbox(act),
                argsField.getTrimmed(), envField.getText(),
                PrefsStore.isExperimentalVgbmEnabled(act));
            showPreviewDialog(act, p, preview);
        });
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String resolvedWs = "";
            if (finalWinSize != null) {
                resolvedWs = finalWinSize.resolveSpec();
                if (resolvedWs == null) {
                    String err = finalWinSize.invalidErrorMessage();
                    finalWinSize.setError(err);
                    Toast.makeText(act, err, Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            if (finalScale != null) base.scale120 = finalScale.get();
            if (finalWinSize != null) base.windowSize = resolvedWs;
            if (finalRecipe != null) base.recipe = finalRecipe.get();
            base.orientation = orientField.get();
            if (finalImeMode != null) base.imeMode = finalImeMode.get();
            if (finalAutoIme != null) {
                base.imeAutoPopup = finalAutoIme.get();
                /* Legacy flag kept in sync for older readers: any non-focus threshold. */
                base.disableAutoIme = !base.imeAutoPopup.isEmpty()
                    && !ImePolicyLogic.AUTO_SHOW_FOCUS.equals(base.imeAutoPopup);
            }
            if (finalHwKbdMode != null) base.hwKbdMode = finalHwKbdMode.get();
            if (finalHwKbdAutoShow != null) base.hwKbdAutoShow = finalHwKbdAutoShow.get();
            if (finalFloatingBtn != null) base.floatingBtnMode = finalFloatingBtn.get();
            if (finalImeDismiss != null) base.imeDismissPolicy = finalImeDismiss.get();
            if (finalBackMode != null) base.backMode = finalBackMode.get();
            base.extraArgs = argsField.getTrimmed();
            base.extraEnv = envField.getText();
            base.compatGlycin = gField.get();
            base.compatSandbox = sField.get();
            if (base.isEmpty()) inst.appOverrides.remove(app.key);
            else inst.appOverrides.put(app.key, base);
            InstanceStore.save(act);
            WaylandServer.refreshAppOverrides(inst);
            if (onChanged != null) onChanged.run();
            sd.dismiss();
        });
        sd.show();
    }

    private static void showPreviewDialog(Activity act, UiKit.Palette p, String preview) {
        TextView tv = UiKit.text(act, preview, 12f, p.textPrimary, Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setBackground(UiKit.roundRect(act, p.bg, 10f));
        tv.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        ScrollView sv = UiKit.cappedScrollView(act, 0.55f);
        sv.addView(tv);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.inst_app_preview_title), sv);
        sd.addPrimaryAction(p, I18n.t(S.common_ok), sd::dismiss);
        sd.show();
    }

    static void showAddCustomAppDialog(Activity act, UiKit.Palette p, Instance inst,
                                       Instance.CustomApp edit, Runnable onChanged) {
        if (inst == null) return;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(act, p, I18n.t(S.inst_custom_display_name),
            I18n.t(S.inst_custom_name_hint), edit != null ? edit.name : "", false);
        box.addView(nameField.root, UiKit.lpMatchWrap(act, 0, 0));

        UiKit.InputField execField = UiKit.inputField(act, p, I18n.t(S.inst_custom_exec_label),
            I18n.t(S.inst_custom_exec_hint), edit != null ? edit.exec : "", false);
        execField.setMonospace();
        box.addView(execField.root, UiKit.lpMatchWrap(act, 10, 0));

        CheckBox termCb = new CheckBox(act);
        termCb.setText(I18n.t(S.inst_custom_in_term));
        termCb.setTextColor(p.textPrimary);
        termCb.setTextSize(13.5f);
        if (edit != null) termCb.setChecked(edit.terminal);
        box.addView(termCb, UiKit.lpMatchWrap(act, 10, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p,
            edit == null ? I18n.t(S.inst_cd_add_app) : I18n.t(S.inst_custom_edit_title), box);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String n = nameField.getTrimmed();
            String e = execField.getTrimmed();
            if (n.isEmpty()) {
                nameField.setError(I18n.t(S.inst_custom_err_empty));
                return;
            }
            if (e.isEmpty()) {
                execField.setError(I18n.t(S.inst_custom_err_empty));
                return;
            }
            Instance.CustomApp ca = edit != null ? edit : new Instance.CustomApp();
            if (edit == null) {
                ca.key = "custom:" + InstanceStore.sanitizeId(n) + "-" + (System.currentTimeMillis() % 10000);
                inst.customApps.add(ca);
            }
            ca.name = n;
            ca.exec = e;
            ca.terminal = termCb.isChecked();
            InstanceStore.save(act);
            AppCatalog.invalidate(inst.id);
            sd.dismiss();
            if (onChanged != null) onChanged.run();
        });
        sd.show();
    }

    static TextView fieldLabel(Activity act, UiKit.Palette p, String text) {
        TextView tv = UiKit.text(act, text, 12.5f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(dp(act, 2), dp(act, 12), dp(act, 2), dp(act, 6));
        return tv;
    }

    static ChoiceField<String> singleChoiceField(Activity act, UiKit.Palette p, String label,
                                                 String[] keys, String[] labels, String initialKey) {
        int selIdx = 0;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(initialKey)) { selIdx = i; break; }
        }
        String initKey = keys[selIdx];
        String initLabel = labels[selIdx];
        TextView[] valRef = new TextView[1];
        @SuppressWarnings("unchecked")
        ChoiceField<String>[] fieldRef = new ChoiceField[1];
        LinearLayout root = buildSelectorRoot(act, p, label, initLabel, valRef, () -> {
            int curIdx = 0;
            String cur = fieldRef[0].get();
            for (int i = 0; i < keys.length; i++) {
                if (keys[i].equals(cur)) { curIdx = i; break; }
            }
            SelectionDialog.showSingleChoice(act, p, label, labels, curIdx, idx ->
                fieldRef[0].set(keys[idx], labels[idx]));
        });
        fieldRef[0] = new ChoiceField<>(root, valRef[0], initKey);
        return fieldRef[0];
    }

    static ChoiceField<Integer> scaleField(Activity act, UiKit.Palette p, String label,
                                           int[] values, int cur, String inheritLabel) {
        String[] labels = new String[values.length];
        int selIdx = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] == 0 ? inheritLabel : ViewportLayoutLogic.formatScale(values[i]);
            if (values[i] == cur) selIdx = i;
        }
        TextView[] valRef = new TextView[1];
        @SuppressWarnings("unchecked")
        ChoiceField<Integer>[] fieldRef = new ChoiceField[1];
        LinearLayout root = buildSelectorRoot(act, p, label, labels[selIdx], valRef, () -> {
            int curIdx = 0;
            int curVal = fieldRef[0].get();
            for (int i = 0; i < values.length; i++) {
                if (values[i] == curVal) { curIdx = i; break; }
            }
            SelectionDialog.showSingleChoice(act, p, label, labels, curIdx, idx ->
                fieldRef[0].set(values[idx], labels[idx]));
        });
        fieldRef[0] = new ChoiceField<>(root, valRef[0], values[selIdx]);
        return fieldRef[0];
    }

    static ChoiceField<Boolean> triStateField(Activity act, UiKit.Palette p, String label,
                                              Boolean cur, boolean inherited) {
        TextView[] valRef = new TextView[1];
        @SuppressWarnings("unchecked")
        ChoiceField<Boolean>[] fieldRef = new ChoiceField[1];
        LinearLayout root = buildSelectorRoot(act, p, label, formatTriState(cur, inherited), valRef, () ->
            SelectionDialog.showTriState(act, p, label, null, fieldRef[0].get(), inherited, chosen ->
                fieldRef[0].set(chosen, formatTriState(chosen, inherited))));
        fieldRef[0] = new ChoiceField<>(root, valRef[0], cur);
        return fieldRef[0];
    }

    private static String formatTriState(Boolean val, boolean inherited) {
        if (val == null) return inherited ? I18n.t(S.inst_tri_follow_on) : I18n.t(S.inst_tri_follow_off);
        return I18n.t(val ? S.inst_tri_on : S.inst_tri_off);
    }

    private static LinearLayout buildSelectorRoot(Activity act, UiKit.Palette p, String label,
                                                  String initialText, TextView[] valOut, Runnable onClick) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);

        if (label != null && !label.isEmpty()) {
            TextView lbl = UiKit.text(act, label, 12.5f, p.textSecondary, UiKit.SANS_MED);
            lbl.setPadding(dp(act, 2), 0, dp(act, 2), dp(act, 6));
            root.addView(lbl);
        }

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(act, 44));
        row.setPadding(dp(act, 14), dp(act, 10), dp(act, 12), dp(act, 10));
        row.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 12f));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> { if (onClick != null) onClick.run(); });

        TextView tv = UiKit.text(act, initialText != null ? initialText : "", 14.5f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(tv);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(act, 8));
        row.addView(tv, tlp);
        row.addView(UiKit.chevron(act, p));
        root.addView(row, UiKit.lpMatchWrap(act, 0, 0));
        valOut[0] = tv;
        return root;
    }

    static int[] buildScaleValues(int cur) {
        int[] base = ViewportLayoutLogic.SCALE_PRESETS_120;
        boolean extra = cur > 0;
        if (extra) {
            for (int v : base) { if (v == cur) { extra = false; break; } }
        }
        int[] out = new int[1 + base.length + (extra ? 1 : 0)];
        out[0] = 0;
        System.arraycopy(base, 0, out, 1, base.length);
        if (extra) out[out.length - 1] = cur;
        return out;
    }

    private static String recipeShortName(int recipe) {
        if (recipe == DesktopEntryLogic.RECIPE_ELECTRON) return "Electron";
        if (recipe == DesktopEntryLogic.RECIPE_FIREFOX) return "Firefox";
        if (recipe == DesktopEntryLogic.RECIPE_ZED) return "Zed";
        if (recipe == DesktopEntryLogic.RECIPE_X11) return "X11";
        if (recipe == DesktopEntryLogic.RECIPE_WINE) return "Wine";
        return I18n.t(S.common_none);
    }

    private static String recipeDescription(AppCatalog.LinuxApp app, String overrideKey) {
        boolean manual = overrideKey != null && !overrideKey.isEmpty();
        int r = DesktopEntryLogic.resolveRecipe(app.recipe, overrideKey);
        if (r == DesktopEntryLogic.RECIPE_NONE) {
            return manual ? I18n.t(S.inst_recipe_disabled_cmd, app.execClean) : I18n.t(S.inst_recipe_raw_cmd, app.execClean);
        }
        String src = manual ? I18n.t(S.inst_recipe_src_manual)
            : (app.recipeAutoDetected ? I18n.t(S.inst_recipe_src_auto) : I18n.t(S.inst_recipe_src_builtin));
        if (r == DesktopEntryLogic.RECIPE_FIREFOX) return I18n.t(S.inst_recipe_desc_firefox, src);
        if (r == DesktopEntryLogic.RECIPE_ELECTRON) {
            return DesktopEntryLogic.isPaseoApp(app.execBase, app.wmClass, app.key)
                ? I18n.t(S.inst_recipe_desc_paseo, src)
                : I18n.t(S.inst_recipe_desc_electron, src);
        }
        if (r == DesktopEntryLogic.RECIPE_ZED) return I18n.t(S.inst_recipe_desc_zed, src);
        if (r == DesktopEntryLogic.RECIPE_WINE) return I18n.t(S.inst_recipe_desc_wine, src);
        return I18n.t(S.inst_recipe_desc_x11, src);
    }

    static int[] physicalScreenSize(Activity act) {
        if (Build.VERSION.SDK_INT >= 30 && act.getWindowManager() != null) {
            Rect b = act.getWindowManager().getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{ b.width(), b.height() };
        }
        android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    private static int dp(Activity act, float v) { return UiKit.dp(act, v); }
}
