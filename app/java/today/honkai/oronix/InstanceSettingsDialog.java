package today.honkai.oronix;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Instance-level settings dialog extracted from InstanceDetailActivity. */
final class InstanceSettingsDialog {
    interface Callbacks {
        void openInstanceTurnip(Instance inst);
        void showSshKeysDialog(Instance inst);
        void showApplyTemplateDialog(Instance inst);
        void showExportTemplateDialog(Instance inst);
        void openStoragePermissionSettings();
        void onSaved(boolean userChanged);
    }

    private InstanceSettingsDialog() {}

    static void show(Activity act, UiKit.Palette p, Instance inst, Callbacks cb) {
        if (inst == null) return;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(act, 20), dp(act, 12), dp(act, 20), dp(act, 4));

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.create_name_label)));
        EditText nameEt = new EditText(act);
        nameEt.setSingleLine(true);
        nameEt.setText(inst.name);
        box.addView(nameEt);

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_proxy_label,
            Distro.getProxy(act).isEmpty() ? I18n.t(S.main_net_direct) : Distro.getProxy(act))));
        EditText proxyEt = new EditText(act);
        proxyEt.setSingleLine(true);
        proxyEt.setHint(I18n.t(S.common_follow_global));
        if (inst.proxy != null) proxyEt.setText(inst.proxy);
        box.addView(proxyEt);

        String globalLang = Distro.getLang(act);
        String globalLangLbl = globalLang.isEmpty() ? I18n.t(S.inst_set_lang_default, DesktopLogic.DEFAULT_LANG) : globalLang;
        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_lang_label, globalLangLbl)));
        EditText langEt = new EditText(act);
        langEt.setSingleLine(true);
        langEt.setHint(I18n.t(S.inst_set_lang_hint));
        if (inst.lang != null) langEt.setText(inst.lang);
        box.addView(langEt);

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_mirror_label)));
        List<String> mirrorIds = new ArrayList<>();
        List<String> mirrorLabels = new ArrayList<>();
        mirrorIds.add("");
        mirrorLabels.add(I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(Distro.activeMirror(act))));
        mirrorIds.add(MirrorLogic.MIRROR_MANUAL);
        mirrorLabels.add(I18n.t(S.inst_set_mirror_manual));
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(MirrorLogic.displayName(ms));
        }
        for (MirrorLogic.MirrorSpec ms : Distro.getCustomMirrors(act)) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(I18n.t(S.inst_set_mirror_custom_tag, ms.name));
        }
        int mSel = 0;
        if (inst.mirrorId != null) {
            int idx = mirrorIds.indexOf(inst.mirrorId);
            if (idx >= 0) mSel = idx;
        }
        Spinner mirrorSpin = InstanceAppDialogs.makeSpinner(act, mirrorLabels.toArray(new String[0]), mSel);
        box.addView(mirrorSpin);

        AlertDialog[] dlgRef = new AlertDialog[1];
        TextView cfgBtn = UiKit.text(act, I18n.t(S.inst_set_edit_nix_btn), 13.5f, p.accentText, UiKit.SANS_MED);
        cfgBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
        cfgBtn.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        cfgBtn.setClickable(true);
        cfgBtn.setFocusable(true);
        cfgBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            ConfigEditorActivity.open(act, inst.id, null);
        });
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cblp.topMargin = dp(act, 8);
        box.addView(cfgBtn, cblp);

        int injectedCount = inst.sshKeyIds.size();
        String sshBtnSub = injectedCount == 0 ? I18n.t(S.inst_set_ssh_none)
            : I18n.p(S.inst_set_ssh_injected_one, S.inst_set_ssh_injected_other, injectedCount, injectedCount, inst.effectiveHome());
        TextView sshBtn = UiKit.text(act, I18n.t(S.inst_menu_ssh_keys) + "\n" + sshBtnSub, 13f, p.accentText, UiKit.SANS_MED);
        sshBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
        sshBtn.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        sshBtn.setClickable(true);
        sshBtn.setFocusable(true);
        sshBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            if (cb != null) cb.showSshKeysDialog(inst);
        });
        LinearLayout.LayoutParams sklp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sklp.topMargin = dp(act, 8);
        box.addView(sshBtn, sklp);

        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            LinearLayout tplRow = new LinearLayout(act);
            tplRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView applyTplBtn = UiKit.text(act, I18n.t(S.inst_menu_apply_tpl), 13f, p.accentText, UiKit.SANS_MED);
            applyTplBtn.setGravity(Gravity.CENTER);
            applyTplBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
            applyTplBtn.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
            applyTplBtn.setClickable(true);
            applyTplBtn.setFocusable(true);
            applyTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (cb != null) cb.showApplyTemplateDialog(inst);
            });
            TextView exportTplBtn = UiKit.text(act, I18n.t(S.inst_menu_export_tpl), 13f, p.accentText, UiKit.SANS_MED);
            exportTplBtn.setGravity(Gravity.CENTER);
            exportTplBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
            exportTplBtn.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
            exportTplBtn.setClickable(true);
            exportTplBtn.setFocusable(true);
            exportTplBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (cb != null) cb.showExportTemplateDialog(inst);
            });
            LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            LinearLayout.LayoutParams t2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            t2.setMarginStart(dp(act, 8));
            tplRow.addView(applyTplBtn, t1);
            tplRow.addView(exportTplBtn, t2);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.topMargin = dp(act, 8);
            box.addView(tplRow, trlp);
        }

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_binds_label)));
        EditText bindsEt = new EditText(act);
        bindsEt.setMinLines(2);
        bindsEt.setMaxLines(5);
        bindsEt.setHint(I18n.t(S.common_follow_global));
        if (inst.binds != null) bindsEt.setText(inst.binds);
        box.addView(bindsEt);
        if (!Distro.hasAllFilesAccess(act) && Distro.usesExternalStorageBinds(act, inst)) {
            TextView permBtn = UiKit.text(act, I18n.t(S.inst_set_binds_perm_btn),
                12.5f, p.accentText, UiKit.SANS_MED);
            permBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
            permBtn.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
            permBtn.setClickable(true);
            permBtn.setFocusable(true);
            permBtn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (cb != null) cb.openStoragePermissionSettings();
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = dp(act, 6);
            box.addView(permBtn, plp);
        }

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_vk_label)));
        EditText vkEt = new EditText(act);
        vkEt.setSingleLine(true);
        if (inst.vkIcd != null) vkEt.setText(inst.vkIcd);
        box.addView(vkEt);

        String instTurnip = Distro.turnipSummaryWithMeta(act, Distro.instanceTurnipFile(inst),
            Distro.turnipSlot(false, inst));
        String sharedTurnip = Distro.turnipSummaryWithMeta(act, Distro.sharedTurnipFile(act),
            Distro.turnipSlot(false, null));
        String turnipSub = !instTurnip.isEmpty() ? I18n.t(S.inst_set_turnip_inst, instTurnip)
            : (!sharedTurnip.isEmpty() ? I18n.t(S.inst_set_turnip_shared, sharedTurnip) : I18n.t(S.main_set_guest_turnip_empty));
        TextView turnipBtn = UiKit.text(act, I18n.t(S.inst_set_turnip_btn) + "\n" + turnipSub, 13f, p.accentText, UiKit.SANS_MED);
        turnipBtn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
        turnipBtn.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        turnipBtn.setClickable(true);
        turnipBtn.setFocusable(true);
        turnipBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            if (cb != null) cb.openInstanceTurnip(inst);
        });
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.topMargin = dp(act, 8);
        box.addView(turnipBtn, tblp);

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_scale_label)));
        int sysS120 = WaylandServer.scale120FromDensity(act.getResources().getDisplayMetrics().density);
        int[] scaleVals = InstanceAppDialogs.buildScaleValues(inst.scale120);
        Spinner scaleSpin = InstanceAppDialogs.scaleSpinner(act, scaleVals, inst.scale120,
            I18n.t(S.inst_scale_follow_sys, DesktopLogic.formatScale(sysS120)));
        box.addView(scaleSpin);
        TextView scalePreview = UiKit.text(act, "", 12f, p.textTertiary, UiKit.SANS);
        scalePreview.setPadding(dp(act, 2), dp(act, 2), dp(act, 2), dp(act, 4));
        box.addView(scalePreview);
        Runnable updateInstPreview = () -> {
            int sel = scaleVals[scaleSpin.getSelectedItemPosition()];
            int[] wh = InstanceAppDialogs.physicalScreenSize(act);
            scalePreview.setText(DesktopLogic.formatLogicalPreview(wh[0], wh[1], sel > 0 ? sel : sysS120, ""));
        };
        scaleSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) { updateInstPreview.run(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        updateInstPreview.run();

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.inst_set_zink_label)));
        Spinner zSpin = InstanceAppDialogs.triSpinner(act, inst.zink, Distro.isZinkEnabled(act));
        box.addView(zSpin);

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.main_set_glycin)));
        Spinner gSpin = InstanceAppDialogs.triSpinner(act, inst.compatGlycin, Distro.isCompatGlycin(act));
        box.addView(gSpin);

        box.addView(InstanceAppDialogs.fieldLabel(act, p, I18n.t(S.main_set_sandbox)));
        Spinner sSpin = InstanceAppDialogs.triSpinner(act, inst.compatSandbox, Distro.isCompatSandbox(act));
        box.addView(sSpin);

        boolean running = LinuxService.isRunning(inst.id);
        String initUser = inst.effectiveUsername();
        box.addView(InstanceAppDialogs.fieldLabel(act, p, running ? I18n.t(S.inst_set_user_running) : I18n.t(S.inst_set_user_stopped)));
        EditText userEt = new EditText(act);
        userEt.setSingleLine(true);
        userEt.setHint(DesktopLogic.DEFAULT_USERNAME);
        userEt.setText(initUser);
        userEt.setEnabled(!running);
        box.addView(userEt);

        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        dlgRef[0] = new AlertDialog.Builder(act)
            .setTitle(I18n.t(S.inst_cd_settings))
            .setView(sv)
            .setPositiveButton(I18n.t(S.common_save), (d, w) -> {
                String n = nameEt.getText().toString().trim();
                boolean nameChanged = !n.isEmpty() && !n.equals(inst.name);
                if (!n.isEmpty()) inst.name = n;
                String pr = proxyEt.getText().toString().trim();
                inst.proxy = pr.isEmpty() ? null : pr;
                String lgRaw = langEt.getText().toString().trim();
                String lg = DesktopLogic.sanitizeLang(lgRaw);
                boolean langInvalid = !lgRaw.isEmpty() && lg.isEmpty();
                if (!langInvalid) inst.lang = lg.isEmpty() ? null : lg;
                String selMirror = mirrorIds.get(mirrorSpin.getSelectedItemPosition());
                inst.mirrorId = selMirror.isEmpty() ? null : selMirror;
                String bd = bindsEt.getText().toString();
                inst.binds = bd.trim().isEmpty() ? null : bd;
                String vk = vkEt.getText().toString().trim();
                inst.vkIcd = vk.isEmpty() ? null : vk;
                inst.scale120 = scaleVals[scaleSpin.getSelectedItemPosition()];
                inst.zink = InstanceAppDialogs.triValue(zSpin.getSelectedItemPosition());
                inst.compatGlycin = InstanceAppDialogs.triValue(gSpin.getSelectedItemPosition());
                inst.compatSandbox = InstanceAppDialogs.triValue(sSpin.getSelectedItemPosition());
                String userRaw = userEt.getText().toString().trim();
                String user = DesktopLogic.sanitizeUsername(userRaw);
                String oldUser = inst.effectiveUsername();
                String oldHomePath = inst.effectiveHome();
                String userErr = null;
                boolean userChanged = false;
                if (LinuxService.isRunning(inst.id)) {
                    if (!userRaw.equals(initUser)) userErr = I18n.t(S.inst_set_user_err_running);
                } else if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                    userErr = I18n.t(S.inst_set_user_err_invalid);
                } else if (!user.isEmpty() && !user.equals(oldUser)
                        && !Distro.syncGuestUser(inst.rootfsDir(), user, inst.shell, false)) {
                    userErr = I18n.t(S.inst_set_user_err_conflict);
                } else if (!user.equals(oldUser) || ("root".equals(userRaw) && !inst.fakeRoot)) {
                    if (!oldUser.isEmpty() && !user.isEmpty()) {
                        File oldHome = new File(inst.rootfsDir(), "home/" + oldUser);
                        File newHome = new File(inst.rootfsDir(), "home/" + user);
                        if (oldHome.isDirectory() && !newHome.exists()) oldHome.renameTo(newHome);
                    }
                    inst.username = user;
                    inst.fakeRoot = user.isEmpty();
                    userChanged = true;
                }
                InstanceStore.save(act);
                Distro.syncRuntimeConfigAsync(act, inst);
                if (userChanged) {
                    if (!oldHomePath.equals(inst.effectiveHome())) {
                        try { SshKeyStore.cleanupManagedKeysInHome(inst.rootfsDir(), oldHomePath); } catch (IOException ignored) {}
                    }
                    if (!inst.sshKeyIds.isEmpty()) {
                        try { SshKeyStore.syncInstanceSshKeys(act, inst); } catch (IOException ignored) {}
                    }
                    AppCatalog.invalidate(inst.id);
                }
                if (nameChanged || userChanged) {
                    OronixDocumentsProvider.notifyRootsChanged(act);
                }
                WaylandServer.refreshAppOverrides(inst);
                if (cb != null) cb.onSaved(userChanged);

                if (userErr != null) {
                    Toast.makeText(act, I18n.t(S.inst_set_saved_with_warn, userErr), Toast.LENGTH_LONG).show();
                } else if (langInvalid) {
                    Toast.makeText(act, I18n.t(S.inst_set_saved_lang_invalid), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(act, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton(I18n.t(S.common_cancel), null)
            .show();
    }

    private static int dp(Activity act, float v) { return UiKit.dp(act, v); }
}
