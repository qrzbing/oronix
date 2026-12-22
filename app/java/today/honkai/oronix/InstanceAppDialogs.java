package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.util.function.Supplier;

/** Per-app override and custom-app dialogs plus shared spinner/viewport UI helpers for InstanceDetailActivity. */
final class InstanceAppDialogs {
    private static final String[] BACK_MODE_KEYS = {
        "", DesktopLogic.BACK_MODE_ESC, DesktopLogic.BACK_MODE_NAV_BACK,
        DesktopLogic.BACK_MODE_BACKGROUND, DesktopLogic.BACK_MODE_DOUBLE_CLOSE, DesktopLogic.BACK_MODE_IGNORE
    };

    private static final String[] RECIPE_KEYS = {
        "", DesktopLogic.RECIPE_KEY_NONE, DesktopLogic.RECIPE_KEY_ELECTRON,
        DesktopLogic.RECIPE_KEY_FIREFOX, DesktopLogic.RECIPE_KEY_ZED, DesktopLogic.RECIPE_KEY_X11,
        DesktopLogic.RECIPE_KEY_WINE
    };

    private InstanceAppDialogs() {}

    static void showEditAppDialog(Activity act, UiKit.Palette p, Instance inst,
                                  AppCatalog.LinuxApp app, Runnable onChanged) {
        Instance.AppOverride cur = inst.appOverrides.get(app.key);
        if (cur == null) cur = new Instance.AppOverride();

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(act, 20), dp(act, 12), dp(act, 20), dp(act, 4));

        TextView note = UiKit.text(act, recipeDescription(app, cur.recipe), 12f, p.textSecondary, UiKit.SANS);
        note.setBackground(UiKit.roundRect(act, p.bg, 10f));
        note.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        box.addView(note);

        Spinner recipeSpin = null;
        if (!app.terminal || app.recipe != DesktopLogic.RECIPE_NONE || !cur.recipe.isEmpty()) {
            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_recipe)));
            recipeSpin = recipeSpinner(act, cur.recipe, app);
            recipeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                    note.setText(recipeDescription(app, recipeValue(pos)));
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            box.addView(recipeSpin);
        }

        int sysS120 = WaylandServer.scale120FromDensity(act.getResources().getDisplayMetrics().density);
        int inheritedS120 = inst.scale120 > 0 ? inst.scale120 : sysS120;
        String inhLabel = inst.scale120 > 0
            ? I18n.t(S.inst_scale_follow_inst, DesktopLogic.formatScale(inst.scale120))
            : I18n.t(S.inst_scale_follow_sys, DesktopLogic.formatScale(sysS120));
        int[] scaleVals = buildScaleValues(cur.scale120);
        Spinner scaleSpin = null;
        Spinner winSizeSpin = null;
        LinearLayout customWinBox = null;
        EditText customWinW = null;
        EditText customWinH = null;
        CheckBox customWinFit = null;
        int customWsIdx = DesktopLogic.WIN_SIZE_PRESETS.length;
        if (!app.terminal) {
            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_scale_label)));
            scaleSpin = scaleSpinner(act, scaleVals, cur.scale120, inhLabel);
            box.addView(scaleSpin);

            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_window_size)));
            String curWs = DesktopLogic.normalizeWindowSize(cur.windowSize);
            String[] wsOpts = new String[customWsIdx + 1];
            int wsSel = -1;
            for (int i = 0; i < customWsIdx; i++) {
                wsOpts[i] = DesktopLogic.formatWindowSizeLabel(DesktopLogic.WIN_SIZE_PRESETS[i]);
                if (DesktopLogic.WIN_SIZE_PRESETS[i].equals(curWs)) wsSel = i;
            }
            wsOpts[customWsIdx] = I18n.t(S.inst_winsize_custom_opt);
            if (wsSel < 0) wsSel = curWs.isEmpty() ? 0 : customWsIdx;
            winSizeSpin = makeSpinner(act, wsOpts, wsSel);
            box.addView(winSizeSpin);

            customWinBox = new LinearLayout(act);
            customWinBox.setOrientation(LinearLayout.VERTICAL);
            customWinBox.setPadding(0, dp(act, 4), 0, dp(act, 2));
            LinearLayout dimRow = new LinearLayout(act);
            dimRow.setOrientation(LinearLayout.HORIZONTAL);
            dimRow.setGravity(Gravity.CENTER_VERTICAL);
            customWinW = new EditText(act);
            customWinW.setInputType(InputType.TYPE_CLASS_NUMBER);
            customWinW.setSingleLine(true);
            customWinW.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
            customWinW.setHint(I18n.t(S.tasks_win_size_width_hint));
            customWinH = new EditText(act);
            customWinH.setInputType(InputType.TYPE_CLASS_NUMBER);
            customWinH.setSingleLine(true);
            customWinH.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(4) });
            customWinH.setHint(I18n.t(S.tasks_win_size_height_hint));
            TextView timesTv = UiKit.text(act, "\u00d7", 15f, p.textSecondary, UiKit.SANS_MED);
            timesTv.setPadding(dp(act, 8), 0, dp(act, 8), 0);
            dimRow.addView(customWinW, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dimRow.addView(timesTv);
            dimRow.addView(customWinH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            customWinBox.addView(dimRow);
            customWinFit = new CheckBox(act);
            customWinFit.setText(I18n.t(S.tasks_win_size_aspect_fit));
            customWinBox.addView(customWinFit);
            if (wsSel == customWsIdx) {
                DesktopLogic.ViewportSpec curSpec = DesktopLogic.parseWindowSize(curWs);
                if (curSpec.mode == DesktopLogic.ViewportSpec.MODE_FIXED) {
                    customWinW.setText(Integer.toString(curSpec.width));
                    customWinH.setText(Integer.toString(curSpec.height));
                    customWinFit.setChecked(curSpec.aspectFit);
                }
            }
            customWinBox.setVisibility(wsSel == customWsIdx ? View.VISIBLE : View.GONE);
            box.addView(customWinBox);
        }

        box.addView(fieldLabel(act, p, I18n.t(S.inst_app_orient_label)));
        Spinner orientSpin = orientationSpinner(act, cur.orientation);
        box.addView(orientSpin);

        Spinner finalWinSizeSpin = winSizeSpin;
        EditText finalCustomW = customWinW;
        EditText finalCustomH = customWinH;
        CheckBox finalCustomFit = customWinFit;
        Supplier<String> resolveWindowSize = () -> {
            if (finalWinSizeSpin == null) return "";
            int pos = finalWinSizeSpin.getSelectedItemPosition();
            if (pos >= 0 && pos < customWsIdx) return DesktopLogic.WIN_SIZE_PRESETS[pos];
            String raw = finalCustomW.getText().toString().trim() + "x" + finalCustomH.getText().toString().trim()
                + (finalCustomFit.isChecked() ? "@fit" : "");
            String norm = DesktopLogic.normalizeWindowSize(raw);
            return norm.isEmpty() ? null : norm;
        };

        if (scaleSpin != null) {
            TextView previewTv = UiKit.text(act, "", 12f, p.textTertiary, UiKit.SANS);
            previewTv.setPadding(dp(act, 2), dp(act, 2), dp(act, 2), dp(act, 4));
            box.addView(previewTv);
            Spinner scRef = scaleSpin;
            LinearLayout cwBoxRef = customWinBox;
            Runnable updatePreview = () -> {
                if (cwBoxRef != null && finalWinSizeSpin != null) {
                    cwBoxRef.setVisibility(finalWinSizeSpin.getSelectedItemPosition() == customWsIdx ? View.VISIBLE : View.GONE);
                }
                int selS = scaleVals[scRef.getSelectedItemPosition()];
                String selO = orientationValue(orientSpin.getSelectedItemPosition());
                String selWs = resolveWindowSize.get();
                if (selWs == null) {
                    previewTv.setText(I18n.t(S.tasks_win_size_err_invalid,
                        DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX));
                    return;
                }
                int[] wh = physicalScreenSize(act);
                previewTv.setText(DesktopLogic.formatViewportPreview(wh[0], wh[1], selS, inheritedS120, selO, selWs));
            };
            AdapterView.OnItemSelectedListener l = new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updatePreview.run(); }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            };
            scaleSpin.setOnItemSelectedListener(l);
            if (winSizeSpin != null) winSizeSpin.setOnItemSelectedListener(l);
            orientSpin.setOnItemSelectedListener(l);
            if (customWinFit != null) customWinFit.setOnCheckedChangeListener((b, ch) -> updatePreview.run());
            if (customWinW != null && customWinH != null) {
                TextWatcher tw = new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void afterTextChanged(Editable s) { updatePreview.run(); }
                };
                customWinW.addTextChangedListener(tw);
                customWinH.addTextChangedListener(tw);
            }
            updatePreview.run();
        }

        Spinner imeModeSpin = null;
        Spinner autoImeSpin = null;
        Spinner backModeSpin = null;
        if (!app.terminal) {
            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_ime_layout)));
            imeModeSpin = imeModeSpinner(act, cur.imeMode);
            box.addView(imeModeSpin);

            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_auto_ime)));
            autoImeSpin = autoImeSpinner(act, cur.disableAutoIme);
            box.addView(autoImeSpin);

            box.addView(fieldLabel(act, p, I18n.t(S.inst_app_back_mode)));
            backModeSpin = backModeSpinner(act, cur.backMode);
            box.addView(backModeSpin);
        }

        box.addView(fieldLabel(act, p, I18n.t(S.inst_app_extra_args)));
        EditText argsEt = new EditText(act);
        argsEt.setSingleLine(true);
        argsEt.setHint(I18n.t(S.inst_app_extra_args_hint));
        argsEt.setText(cur.extraArgs);
        box.addView(argsEt);

        box.addView(fieldLabel(act, p, I18n.t(S.inst_app_extra_env)));
        EditText envEt = new EditText(act);
        envEt.setMinLines(2);
        envEt.setMaxLines(5);
        envEt.setHint(I18n.t(S.inst_app_extra_env_hint));
        envEt.setTypeface(Typeface.MONOSPACE);
        envEt.setTextSize(13f);
        envEt.setText(cur.extraEnv);
        box.addView(envEt);

        box.addView(fieldLabel(act, p, I18n.t(S.main_set_glycin)));
        Spinner gSpin = triSpinner(act, cur.compatGlycin, inst.effectiveCompatGlycin(act));
        box.addView(gSpin);

        box.addView(fieldLabel(act, p, I18n.t(S.main_set_sandbox)));
        Spinner sSpin = triSpinner(act, cur.compatSandbox, inst.effectiveCompatSandbox(act));
        box.addView(sSpin);

        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        Instance.AppOverride base = cur;
        Spinner finalScaleSpin = scaleSpin;
        Spinner finalRecipeSpin = recipeSpin;
        Spinner finalImeModeSpin = imeModeSpin;
        Spinner finalAutoImeSpin = autoImeSpin;
        Spinner finalBackModeSpin = backModeSpin;
        AlertDialog dlg = new AlertDialog.Builder(act)
            .setTitle(app.name)
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), null)
            .setNeutralButton(I18n.t(S.inst_app_preview_btn), (d, w) -> {
                String rKey = finalRecipeSpin != null ? recipeValue(finalRecipeSpin.getSelectedItemPosition()) : base.recipe;
                int effRecipe = DesktopLogic.resolveRecipe(app.recipe, rKey);
                String preview = DesktopLogic.buildLaunchScript(
                    app.execClean, app.execBase, app.wmClass, app.key, effRecipe, app.workDir, inst.fakeRoot,
                    triValue(gSpin.getSelectedItemPosition()) != null ? triValue(gSpin.getSelectedItemPosition()) : inst.effectiveCompatGlycin(act),
                    triValue(sSpin.getSelectedItemPosition()) != null ? triValue(sSpin.getSelectedItemPosition()) : inst.effectiveCompatSandbox(act),
                    argsEt.getText().toString().trim(), envEt.getText().toString());
                new AlertDialog.Builder(act)
                    .setTitle(I18n.t(S.inst_app_preview_title))
                    .setMessage(preview)
                    .setPositiveButton(I18n.t(S.common_ok), null)
                    .show();
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .create();
        dlg.setOnShowListener(di -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String resolvedWs = "";
            if (finalWinSizeSpin != null) {
                resolvedWs = resolveWindowSize.get();
                if (resolvedWs == null) {
                    Toast.makeText(act, I18n.t(S.tasks_win_size_err_invalid,
                        DesktopLogic.WIN_SIZE_MIN_PX, DesktopLogic.WIN_SIZE_MAX_PX), Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            if (finalScaleSpin != null) base.scale120 = scaleVals[finalScaleSpin.getSelectedItemPosition()];
            if (finalWinSizeSpin != null) base.windowSize = resolvedWs;
            if (finalRecipeSpin != null) base.recipe = recipeValue(finalRecipeSpin.getSelectedItemPosition());
            base.orientation = orientationValue(orientSpin.getSelectedItemPosition());
            if (finalImeModeSpin != null) base.imeMode = imeModeValue(finalImeModeSpin.getSelectedItemPosition());
            if (finalAutoImeSpin != null) base.disableAutoIme = finalAutoImeSpin.getSelectedItemPosition() == 1;
            if (finalBackModeSpin != null) base.backMode = backModeValue(finalBackModeSpin.getSelectedItemPosition());
            base.extraArgs = argsEt.getText().toString().trim();
            base.extraEnv = envEt.getText().toString();
            base.compatGlycin = triValue(gSpin.getSelectedItemPosition());
            base.compatSandbox = triValue(sSpin.getSelectedItemPosition());
            if (base.isEmpty()) inst.appOverrides.remove(app.key);
            else inst.appOverrides.put(app.key, base);
            InstanceStore.save(act);
            WaylandServer.refreshAppOverrides(inst);
            if (onChanged != null) onChanged.run();
            dlg.dismiss();
        }));
        dlg.show();
    }

    static void showAddCustomAppDialog(Activity act, UiKit.Palette p, Instance inst,
                                       Instance.CustomApp edit, Runnable onChanged) {
        if (inst == null) return;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(act, 20), dp(act, 12), dp(act, 20), dp(act, 4));

        box.addView(fieldLabel(act, p, I18n.t(S.inst_custom_display_name)));
        EditText nameEt = new EditText(act);
        nameEt.setSingleLine(true);
        nameEt.setHint(I18n.t(S.inst_custom_name_hint));
        if (edit != null) nameEt.setText(edit.name);
        box.addView(nameEt);

        box.addView(fieldLabel(act, p, I18n.t(S.inst_custom_exec_label)));
        EditText execEt = new EditText(act);
        execEt.setSingleLine(true);
        execEt.setHint(I18n.t(S.inst_custom_exec_hint));
        if (edit != null) execEt.setText(edit.exec);
        box.addView(execEt);

        CheckBox termCb = new CheckBox(act);
        termCb.setText(I18n.t(S.inst_custom_in_term));
        if (edit != null) termCb.setChecked(edit.terminal);
        box.addView(termCb);

        new AlertDialog.Builder(act)
            .setTitle(edit == null ? I18n.t(S.inst_cd_add_app) : I18n.t(S.inst_custom_edit_title))
            .setView(box)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                String n = nameEt.getText().toString().trim();
                String e = execEt.getText().toString().trim();
                if (n.isEmpty() || e.isEmpty()) {
                    Toast.makeText(act, I18n.t(S.inst_custom_err_empty), Toast.LENGTH_SHORT).show();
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
                if (onChanged != null) onChanged.run();
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    static TextView fieldLabel(Activity act, UiKit.Palette p, String text) {
        TextView tv = UiKit.text(act, text, 12.5f, p.textSecondary, UiKit.SANS_MED);
        tv.setPadding(0, dp(act, 12), 0, dp(act, 2));
        return tv;
    }

    static int[] buildScaleValues(int cur) {
        int[] base = DesktopLogic.SCALE_PRESETS_120;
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

    static Spinner scaleSpinner(Activity act, int[] values, int cur, String inheritLabel) {
        String[] opts = new String[values.length];
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            opts[i] = values[i] == 0 ? inheritLabel : DesktopLogic.formatScale(values[i]);
            if (values[i] == cur) sel = i;
        }
        return makeSpinner(act, opts, sel);
    }

    private static Spinner orientationSpinner(Activity act, String cur) {
        String[] opts = { I18n.t(S.common_follow_system), I18n.t(S.inst_orient_opt_land), I18n.t(S.inst_orient_opt_port) };
        int sel = DesktopLogic.ORIENT_LANDSCAPE.equals(cur) ? 1
            : (DesktopLogic.ORIENT_PORTRAIT.equals(cur) ? 2 : 0);
        return makeSpinner(act, opts, sel);
    }

    private static String orientationValue(int pos) {
        if (pos == 1) return DesktopLogic.ORIENT_LANDSCAPE;
        if (pos == 2) return DesktopLogic.ORIENT_PORTRAIT;
        return "";
    }

    private static Spinner imeModeSpinner(Activity act, String cur) {
        String[] opts = {
            I18n.t(S.inst_ime_opt_follow, Distro.imeModeLabel(Distro.getImeMode(act))),
            I18n.t(S.inst_ime_opt_resize),
            I18n.t(S.inst_ime_opt_overlay)
        };
        int sel = DesktopLogic.IME_MODE_RESIZE.equals(cur) ? 1
            : (DesktopLogic.IME_MODE_OVERLAY.equals(cur) ? 2 : 0);
        return makeSpinner(act, opts, sel);
    }

    private static String imeModeValue(int pos) {
        if (pos == 1) return DesktopLogic.IME_MODE_RESIZE;
        if (pos == 2) return DesktopLogic.IME_MODE_OVERLAY;
        return "";
    }

    private static Spinner autoImeSpinner(Activity act, boolean disableAutoIme) {
        String[] opts = { I18n.t(S.inst_auto_ime_on), I18n.t(S.inst_auto_ime_off) };
        return makeSpinner(act, opts, disableAutoIme ? 1 : 0);
    }

    private static Spinner backModeSpinner(Activity act, String cur) {
        String[] opts = {
            I18n.t(S.inst_ime_opt_follow, Distro.backModeLabel(Distro.getBackMode(act))),
            I18n.t(S.inst_back_opt_esc),
            I18n.t(S.distro_back_nav_back),
            I18n.t(S.inst_back_opt_bg),
            I18n.t(S.distro_back_double_close),
            I18n.t(S.inst_back_opt_ignore)
        };
        int sel = 0;
        for (int i = 1; i < BACK_MODE_KEYS.length; i++) {
            if (BACK_MODE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(act, opts, sel);
    }

    private static String backModeValue(int pos) {
        return (pos >= 0 && pos < BACK_MODE_KEYS.length) ? BACK_MODE_KEYS[pos] : "";
    }

    private static String recipeShortName(int recipe) {
        if (recipe == DesktopLogic.RECIPE_ELECTRON) return "Electron";
        if (recipe == DesktopLogic.RECIPE_FIREFOX) return "Firefox";
        if (recipe == DesktopLogic.RECIPE_ZED) return "Zed";
        if (recipe == DesktopLogic.RECIPE_X11) return "X11";
        if (recipe == DesktopLogic.RECIPE_WINE) return "Wine";
        return I18n.t(S.common_none);
    }

    private static String recipeDescription(AppCatalog.LinuxApp app, String overrideKey) {
        boolean manual = overrideKey != null && !overrideKey.isEmpty();
        int r = DesktopLogic.resolveRecipe(app.recipe, overrideKey);
        if (r == DesktopLogic.RECIPE_NONE) {
            return manual ? I18n.t(S.inst_recipe_disabled_cmd, app.execClean) : I18n.t(S.inst_recipe_raw_cmd, app.execClean);
        }
        String src = manual ? I18n.t(S.inst_recipe_src_manual)
            : (app.recipeAutoDetected ? I18n.t(S.inst_recipe_src_auto) : I18n.t(S.inst_recipe_src_builtin));
        if (r == DesktopLogic.RECIPE_FIREFOX) {
            return I18n.t(S.inst_recipe_desc_firefox, src);
        }
        if (r == DesktopLogic.RECIPE_ELECTRON) {
            return DesktopLogic.isPaseoApp(app.execBase, app.wmClass, app.key)
                ? I18n.t(S.inst_recipe_desc_paseo, src)
                : I18n.t(S.inst_recipe_desc_electron, src);
        }
        if (r == DesktopLogic.RECIPE_ZED) {
            return I18n.t(S.inst_recipe_desc_zed, src);
        }
        if (r == DesktopLogic.RECIPE_WINE) {
            return I18n.t(S.inst_recipe_desc_wine, src);
        }
        return I18n.t(S.inst_recipe_desc_x11, src);
    }

    private static Spinner recipeSpinner(Activity act, String cur, AppCatalog.LinuxApp app) {
        String rName = recipeShortName(app.recipe);
        String auto = (app.recipe != DesktopLogic.RECIPE_NONE && app.recipeAutoDetected)
            ? I18n.t(S.inst_recipe_auto_detected_opt, rName)
            : I18n.t(S.inst_recipe_auto_opt, rName);
        String[] opts = {
            auto, I18n.t(S.inst_recipe_disable_opt), "Electron / Chromium", "Firefox", "Zed",
            I18n.t(S.inst_recipe_x11_opt), I18n.t(S.inst_recipe_wine_opt)
        };
        int sel = 0;
        for (int i = 1; i < RECIPE_KEYS.length; i++) {
            if (RECIPE_KEYS[i].equals(cur)) { sel = i; break; }
        }
        return makeSpinner(act, opts, sel);
    }

    private static String recipeValue(int pos) {
        return (pos >= 0 && pos < RECIPE_KEYS.length) ? RECIPE_KEYS[pos] : "";
    }

    static int[] physicalScreenSize(Activity act) {
        if (Build.VERSION.SDK_INT >= 30 && act.getWindowManager() != null) {
            Rect b = act.getWindowManager().getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{ b.width(), b.height() };
        }
        android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    static Spinner makeSpinner(Activity act, String[] opts, int sel) {
        Spinner sp = new Spinner(act);
        ArrayAdapter<String> a = new ArrayAdapter<>(act, android.R.layout.simple_spinner_item, opts);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(a);
        sp.setSelection(sel);
        return sp;
    }

    static Spinner triSpinner(Activity act, Boolean cur, boolean inherited) {
        String[] opts = {
            inherited ? I18n.t(S.inst_tri_follow_on) : I18n.t(S.inst_tri_follow_off),
            I18n.t(S.inst_tri_on), I18n.t(S.inst_tri_off)
        };
        return makeSpinner(act, opts, cur == null ? 0 : (cur ? 1 : 2));
    }

    static Boolean triValue(int pos) {
        if (pos == 1) return Boolean.TRUE;
        if (pos == 2) return Boolean.FALSE;
        return null;
    }

    private static int dp(Activity act, float v) { return UiKit.dp(act, v); }
}
