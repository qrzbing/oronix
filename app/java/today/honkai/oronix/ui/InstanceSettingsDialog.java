package today.honkai.oronix.ui;

import android.app.Activity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.desktop.DesktopWmLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;

/** Instance-level settings dialog extracted from InstanceDetailActivity. */
final class InstanceSettingsDialog {
    interface Callbacks {
        void openInstanceTurnip(Instance inst);
        void showApplyTemplateDialog(Instance inst);
        void openStoragePermissionSettings();
        void onSaved(boolean userChanged, boolean baseProfileChanged);
    }

    private InstanceSettingsDialog() {}

    static void show(Activity act, UiKit.Palette p, Instance inst, Callbacks cb) {
        if (inst == null) return;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField nameField = UiKit.inputField(act, p, I18n.t(S.create_name_label), null, inst.name, false);
        box.addView(nameField.root, UiKit.lpMatchWrap(act, 0, 0));

        UiKit.InputField proxyField = UiKit.inputField(act, p,
            I18n.t(S.inst_set_proxy_label, PrefsStore.getProxy(act).isEmpty() ? I18n.t(S.main_net_direct) : PrefsStore.getProxy(act)),
            I18n.t(S.common_follow_global), inst.proxy, false);
        box.addView(proxyField.root, UiKit.lpMatchWrap(act, 12, 0));

        String globalLang = PrefsStore.getLang(act);
        String globalLangLbl = globalLang.isEmpty() ? I18n.t(S.inst_set_lang_default, GuestConfigLogic.DEFAULT_LANG) : globalLang;
        UiKit.InputField langField = UiKit.inputField(act, p,
            I18n.t(S.inst_set_lang_label, globalLangLbl), I18n.t(S.inst_set_lang_hint), inst.lang, false);
        box.addView(langField.root, UiKit.lpMatchWrap(act, 12, 0));

        List<String> mirrorIds = new ArrayList<>();
        List<String> mirrorLabels = new ArrayList<>();
        mirrorIds.add("");
        mirrorLabels.add(I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(PrefsStore.activeMirror(act))));
        mirrorIds.add(MirrorLogic.MIRROR_MANUAL);
        mirrorLabels.add(I18n.t(S.inst_set_mirror_manual));
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(MirrorLogic.displayName(ms));
        }
        for (MirrorLogic.MirrorSpec ms : PrefsStore.getCustomMirrors(act)) {
            mirrorIds.add(ms.id);
            mirrorLabels.add(I18n.t(S.inst_set_mirror_custom_tag, ms.name));
        }
        InstanceAppDialogs.ChoiceField<String> mirrorField = InstanceAppDialogs.singleChoiceField(
            act, p, I18n.t(S.inst_set_mirror_label),
            mirrorIds.toArray(new String[0]), mirrorLabels.toArray(new String[0]),
            inst.mirrorId != null ? inst.mirrorId : "");
        box.addView(mirrorField.root, UiKit.lpMatchWrap(act, 12, 0));

        InstanceAppDialogs.ChoiceField<String> baseProfileField = InstanceAppDialogs.singleChoiceField(
            act, p, I18n.t(S.inst_set_base_profile_label),
            new String[] { GuestConfigLogic.BASE_PROFILE_DESKTOP, GuestConfigLogic.BASE_PROFILE_CLI },
            new String[] { I18n.t(S.inst_base_desktop_opt), I18n.t(S.inst_base_cli_opt) },
            inst.effectiveBaseProfile());
        box.addView(baseProfileField.root, UiKit.lpMatchWrap(act, 12, 0));

        final String wmCustomKey = "__custom__";
        String curWm = DesktopWmLogic.normalizeDesktopWm(inst.desktopWm);
        String curWmChoice = DesktopWmLogic.isSafePreset(curWm) ? curWm : wmCustomKey;
        InstanceAppDialogs.ChoiceField<String> wmChoiceField = InstanceAppDialogs.singleChoiceField(
            act, p, I18n.t(S.inst_set_desktop_wm_label),
            new String[] {
                DesktopWmLogic.MODE_ROOTLESS,
                DesktopWmLogic.PRESET_NIRI,
                DesktopWmLogic.MODE_MANUAL,
                wmCustomKey
            },
            new String[] {
                I18n.t(S.inst_set_desktop_wm_rootless),
                I18n.t(S.inst_set_desktop_wm_niri),
                I18n.t(S.inst_set_desktop_wm_manual),
                I18n.t(S.inst_set_desktop_wm_custom)
            },
            curWmChoice);
        box.addView(wmChoiceField.root, UiKit.lpMatchWrap(act, 12, 0));

        UiKit.InputField wmCustomField = UiKit.inputField(act, p,
            I18n.t(S.inst_set_desktop_wm_custom_label),
            I18n.t(S.inst_set_desktop_wm_custom_hint),
            wmCustomKey.equals(curWmChoice) ? curWm : "", false);
        wmCustomField.setMonospace();
        wmCustomField.root.setVisibility(wmCustomKey.equals(curWmChoice) ? View.VISIBLE : View.GONE);
        wmChoiceField.setOnChanged(() ->
            wmCustomField.root.setVisibility(wmCustomKey.equals(wmChoiceField.get()) ? View.VISIBLE : View.GONE));
        box.addView(wmCustomField.root, UiKit.lpMatchWrap(act, 8, 0));

        UiKit.InputField extraEnvField = UiKit.inputField(act, p, I18n.t(S.inst_set_extra_env_label),
            I18n.t(S.inst_set_extra_env_hint), inst.extraEnv, true);
        extraEnvField.setMonospace();
        extraEnvField.edit.setMinLines(2);
        extraEnvField.edit.setMaxLines(6);
        box.addView(extraEnvField.root, UiKit.lpMatchWrap(act, 12, 0));

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        box.addView(actionButton(act, p, I18n.t(S.inst_set_edit_nix_btn), 13.5f, () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            ConfigEditorActivity.open(act, inst.id, null);
        }), UiKit.lpMatchWrap(act, 10, 0));

        Switch sharedSshSw = new Switch(act);
        sharedSshSw.setChecked(inst.sharedSsh);
        sharedSshSw.setOnCheckedChangeListener((b, on) -> {
            inst.sharedSsh = on;
            InstanceStore.save(act);
            FlakeAssetSync.syncRuntimeConfigAsync(act, inst);
        });
        LinearLayout sshRow = UiKit.settingsRow(act, p,
            I18n.t(S.ssh_shared_title), I18n.t(S.ssh_shared_sub_inst),
            sharedSshSw, v -> sharedSshSw.toggle());
        sshRow.setBackground(UiKit.rippleRound(act, p.surfaceMuted, p.surfacePressed, 12f));
        sshRow.setPadding(dp(act, 14), dp(act, 10), dp(act, 12), dp(act, 10));
        box.addView(sshRow, UiKit.lpMatchWrap(act, 10, 0));

        if (new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            box.addView(actionButton(act, p, I18n.t(S.inst_menu_apply_tpl), 13.5f, () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (cb != null) cb.showApplyTemplateDialog(inst);
            }), UiKit.lpMatchWrap(act, 10, 0));
        }

        UiKit.InputField bindsField = UiKit.inputField(act, p, I18n.t(S.inst_set_binds_label),
            I18n.t(S.common_follow_global), inst.binds, true);
        bindsField.edit.setMinLines(2);
        bindsField.edit.setMaxLines(5);
        box.addView(bindsField.root, UiKit.lpMatchWrap(act, 12, 0));

        if (!SystemSettingsIntents.hasAllFilesAccess(act) && PrefsStore.usesExternalStorageBinds(act, inst)) {
            box.addView(actionButton(act, p, I18n.t(S.inst_set_binds_perm_btn), 12.5f, () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (cb != null) cb.openStoragePermissionSettings();
            }), UiKit.lpMatchWrap(act, 8, 0));
        }

        UiKit.InputField vkField = UiKit.inputField(act, p, I18n.t(S.inst_set_vk_label), null, inst.vkIcd, false);
        box.addView(vkField.root, UiKit.lpMatchWrap(act, 12, 0));

        TurnipLogic.InstalledGuestInfo guestTurnip = TurnipStore.readInstalledGuestTurnip(act, inst);
        String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(act)).trim();
        String turnipSub;
        if (!customIcd.isEmpty()) {
            turnipSub = I18n.t(S.inst_set_turnip_custom_icd, customIcd);
        } else if (guestTurnip != null) {
            turnipSub = I18n.t(S.inst_set_turnip_active,
                guestTurnip.isFlakeTurnip ? guestTurnip.displayName(null) : I18n.t(S.turnip_guest_legacy_local));
        } else {
            turnipSub = I18n.t(S.main_set_guest_turnip_empty);
        }
        box.addView(actionButton(act, p, I18n.t(S.inst_set_turnip_btn) + "\n" + turnipSub, 13f, () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            if (cb != null) cb.openInstanceTurnip(inst);
        }), UiKit.lpMatchWrap(act, 10, 0));

        int sysS120 = WaylandServer.scale120FromDensity(act.getResources().getDisplayMetrics().density);
        int[] scaleVals = InstanceAppDialogs.buildScaleValues(inst.scale120);
        InstanceAppDialogs.ChoiceField<Integer> scaleField = InstanceAppDialogs.scaleField(
            act, p, I18n.t(S.inst_set_scale_label), scaleVals, inst.scale120,
            I18n.t(S.inst_scale_follow_sys, ViewportLayoutLogic.formatScale(sysS120)));
        box.addView(scaleField.root, UiKit.lpMatchWrap(act, 12, 0));

        TextView scalePreview = UiKit.text(act, "", 12f, p.textTertiary, UiKit.SANS);
        scalePreview.setPadding(dp(act, 2), dp(act, 4), dp(act, 2), dp(act, 2));
        box.addView(scalePreview);
        Runnable updateInstPreview = () -> {
            int sel = scaleField.get();
            int[] wh = InstanceAppDialogs.physicalScreenSize(act);
            scalePreview.setText(ViewportLayoutLogic.formatLogicalPreview(wh[0], wh[1], sel > 0 ? sel : sysS120, ""));
        };
        scaleField.setOnChanged(updateInstPreview);
        updateInstPreview.run();

        InstanceAppDialogs.ChoiceField<Boolean> zField = InstanceAppDialogs.triStateField(
            act, p, I18n.t(S.inst_set_zink_label), inst.zink, PrefsStore.isZinkEnabled(act));
        box.addView(zField.root, UiKit.lpMatchWrap(act, 12, 0));

        InstanceAppDialogs.ChoiceField<Boolean> gField = InstanceAppDialogs.triStateField(
            act, p, I18n.t(S.main_set_glycin), inst.compatGlycin, PrefsStore.isCompatGlycin(act));
        box.addView(gField.root, UiKit.lpMatchWrap(act, 12, 0));

        InstanceAppDialogs.ChoiceField<Boolean> sField = InstanceAppDialogs.triStateField(
            act, p, I18n.t(S.main_set_sandbox), inst.compatSandbox, PrefsStore.isCompatSandbox(act));
        box.addView(sField.root, UiKit.lpMatchWrap(act, 12, 0));

        boolean running = LinuxService.isRunning(inst.id);
        String initUser = inst.effectiveUsername();
        UiKit.InputField userField = UiKit.inputField(act, p,
            running ? I18n.t(S.inst_set_user_running) : I18n.t(S.inst_set_user_stopped),
            GuestConfigLogic.DEFAULT_USERNAME, initUser, false);
        userField.setEnabled(!running);
        box.addView(userField.root, UiKit.lpMatchWrap(act, 12, 0));

        ScrollView sv = UiKit.cappedScrollView(act, 0.72f);
        sv.addView(box);
        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.inst_cd_settings), sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String n = nameField.getTrimmed();
            boolean nameChanged = !n.isEmpty() && !n.equals(inst.name);
            if (!n.isEmpty()) inst.name = n;
            String pr = proxyField.getTrimmed();
            inst.proxy = pr.isEmpty() ? null : pr;
            String lgRaw = langField.getTrimmed();
            String lg = GuestConfigLogic.sanitizeLang(lgRaw);
            boolean langInvalid = !lgRaw.isEmpty() && lg.isEmpty();
            if (!langInvalid) inst.lang = lg.isEmpty() ? null : lg;
            String selMirror = mirrorField.get();
            inst.mirrorId = selMirror.isEmpty() ? null : selMirror;
            String oldBase = inst.effectiveBaseProfile();
            String newBase = GuestConfigLogic.normalizeBaseProfile(baseProfileField.get());
            boolean baseProfileChanged = !oldBase.equals(newBase);
            inst.baseProfile = newBase;
            String selWm = wmChoiceField.get();
            inst.desktopWm = wmCustomKey.equals(selWm)
                ? DesktopWmLogic.normalizeDesktopWm(wmCustomField.getTrimmed())
                : DesktopWmLogic.normalizeDesktopWm(selWm);
            String rawExtraEnv = extraEnvField.getText();
            inst.extraEnv = rawExtraEnv.trim().isEmpty() ? "" : rawExtraEnv;
            String bd = bindsField.getText();
            inst.binds = bd.trim().isEmpty() ? null : bd;
            String vk = vkField.getTrimmed();
            inst.vkIcd = vk.isEmpty() ? null : vk;
            inst.scale120 = scaleField.get();
            inst.zink = zField.get();
            inst.compatGlycin = gField.get();
            inst.compatSandbox = sField.get();
            String userRaw = userField.getTrimmed();
            String user = GuestConfigLogic.sanitizeUsername(userRaw);
            String oldUser = inst.effectiveUsername();
            String userErr = null;
            boolean userChanged = false;
            if (LinuxService.isRunning(inst.id)) {
                if (!userRaw.equals(initUser)) userErr = I18n.t(S.inst_set_user_err_running);
            } else if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                userErr = I18n.t(S.inst_set_user_err_invalid);
            } else if (!user.isEmpty() && !user.equals(oldUser)
                    && !FlakeAssetSync.syncGuestUser(inst.rootfsDir(), user, inst.shell, false)) {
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
            FlakeAssetSync.syncRuntimeConfigAsync(act, inst);
            if (userChanged) AppCatalog.invalidate(inst.id);
            if (nameChanged || userChanged) OronixDocumentsProvider.notifyRootsChanged(act);
            WaylandServer.refreshAppOverrides(inst);
            sd.dismiss();
            if (cb != null) cb.onSaved(userChanged, baseProfileChanged);

            if (userErr != null) {
                Toast.makeText(act, I18n.t(S.inst_set_saved_with_warn, userErr), Toast.LENGTH_LONG).show();
            } else if (langInvalid) {
                Toast.makeText(act, I18n.t(S.inst_set_saved_lang_invalid), Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(act, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
            }
        });
        sd.show();
    }

    private static TextView actionButton(Activity act, UiKit.Palette p, String label, float sp, Runnable onClick) {
        TextView btn = UiKit.text(act, label, sp, p.accentText, UiKit.SANS_MED);
        btn.setBackground(UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 12f));
        btn.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private static int dp(Activity act, float v) { return UiKit.dp(act, v); }
}
