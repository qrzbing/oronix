package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.template.ConfigBundleLogic;
import today.honkai.oronix.template.ConfigTransferHelper;
import today.honkai.oronix.template.TemplateApplyHelper;
import today.honkai.oronix.template.TemplateLogic;
import today.honkai.oronix.template.TemplateStore;
import today.honkai.oronix.template.TemplatesActivity;

/**
 * Full-screen instance management and instant-save settings page consolidating
 * per-instance tools, environment overrides, graphics/display/compat options,
 * base maintenance/backup, and destructive operations.
 */
public final class InstanceSettingsActivity extends OronixActivity {
    public static final String EXTRA_INSTANCE_ID = "instance_id";
    public static final int RESULT_DELETED = Activity.RESULT_FIRST_USER + 1;

    private static final int REQ_STORAGE = 305;
    private static final int REQ_EXPORT_INSTANCE = 320;
    private static final int REQ_IMPORT_CONFIG = 321;

    private static final class GuestGpuState {
        static final GuestGpuState UNLOADED = new GuestGpuState(
            false, "", GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, null, null, "",
            Collections.emptyList(), null, false, Collections.emptyList());

        final boolean loaded;
        final String summaryText;
        final String effectiveMode;
        final GuestGpuStore.InstalledPack currentGlobalPack;
        final GuestGpuStore.InstalledPack pinnedPack;
        final String legacyGuestLabel;
        final List<GuestGpuStore.InstalledPack> installedPacks;
        final GpuCatalogLogic.CatalogV2 catalogV2;
        final boolean missingWsiLibs;
        final List<String> missingWsiLibNames;

        GuestGpuState(boolean loaded,
                      String summaryText,
                      String effectiveMode,
                      GuestGpuStore.InstalledPack currentGlobalPack,
                      GuestGpuStore.InstalledPack pinnedPack,
                      String legacyGuestLabel,
                      List<GuestGpuStore.InstalledPack> installedPacks,
                      GpuCatalogLogic.CatalogV2 catalogV2,
                      boolean missingWsiLibs,
                      List<String> missingWsiLibNames) {
            this.loaded = loaded;
            this.summaryText = summaryText != null ? summaryText : "";
            this.effectiveMode = effectiveMode != null ? effectiveMode : GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
            this.currentGlobalPack = currentGlobalPack;
            this.pinnedPack = pinnedPack;
            this.legacyGuestLabel = legacyGuestLabel != null ? legacyGuestLabel : "";
            this.installedPacks = installedPacks != null
                ? Collections.unmodifiableList(new ArrayList<>(installedPacks))
                : Collections.emptyList();
            this.catalogV2 = catalogV2;
            this.missingWsiLibs = missingWsiLibs;
            this.missingWsiLibNames = missingWsiLibNames != null
                ? Collections.unmodifiableList(new ArrayList<>(missingWsiLibNames))
                : Collections.emptyList();
        }
    }

    private String instanceId;
    private boolean pendingStorageCheck;
    private int pendingScrollY = -1;
    private final AtomicInteger gpuSummaryGen = new AtomicInteger();
    private GuestGpuState guestGpuState = GuestGpuState.UNLOADED;
    private final Runnable stateListener = this::render;

    public static Intent intent(Context ctx, String instId) {
        Intent i = new Intent(ctx, InstanceSettingsActivity.class);
        i.putExtra(EXTRA_INSTANCE_ID, instId);
        return i;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        initSubPage(I18n.t(S.inst_manage_title), formatSubtitle(inst), false);
        render();
        refreshGuestGpuSummaryAsync();
    }

    @Override
    protected void onOronixResume() {
        LinuxService.addStateListener(stateListener);
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (SystemSettingsIntents.hasAllFilesAccess(this)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }
        render();
        refreshGuestGpuSummaryAsync();
    }

    @Override
    protected void onOronixPause() {
        LinuxService.removeStateListener(stateListener);
    }

    @Override
    protected void onDestroy() {
        gpuSummaryGen.incrementAndGet();
        LinuxService.removeStateListener(stateListener);
        super.onDestroy();
    }

    private void refreshGuestGpuSummaryAsync() {
        int gen = gpuSummaryGen.incrementAndGet();
        Context app = getApplicationContext();
        String id = instanceId;
        AsyncActionRunner.runAsync(this, () -> loadGuestGpuState(app, id), next -> {
            if (gen != gpuSummaryGen.get() || !isAlive()) return;
            GuestGpuState resolved = next != null ? next : GuestGpuState.UNLOADED;
            boolean changed = !guestGpuState.loaded
                || !resolved.summaryText.equals(guestGpuState.summaryText)
                || !resolved.effectiveMode.equals(guestGpuState.effectiveMode)
                || resolved.missingWsiLibs != guestGpuState.missingWsiLibs
                || !resolved.missingWsiLibNames.equals(guestGpuState.missingWsiLibNames)
                || resolved.installedPacks.size() != guestGpuState.installedPacks.size();
            guestGpuState = resolved;
            if (changed) render();
        }, null);
    }

    private static GuestGpuState loadGuestGpuState(Context app, String instId) {
        Instance inst = InstanceStore.find(app, instId);
        if (inst == null) return GuestGpuState.UNLOADED;
        GpuCatalogLogic.CatalogV2 catalogV2 = TurnipRepo.readCachedCatalogV2(app);
        GuestGpuStore.InstalledPack currentGlobalPack = GuestGpuStore.readCurrentPack(app);
        List<GuestGpuStore.InstalledPack> installedPacks = GuestGpuStore.listInstalledPacks(app);
        String pinnedId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
        GuestGpuStore.InstalledPack pinnedPack = GpuCatalogLogic.isValidPackId(pinnedId)
            ? GuestGpuStore.readPack(app, pinnedId) : null;

        String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(app)).trim();
        String guestMode = inst.effectiveGuestGpuMode(app);

        GuestGpuStore.InstalledPack configuredPack = GuestGpuStore.resolveInstancePack(app, inst);
        boolean missingWsi = false;
        List<String> missingLibs = Collections.emptyList();
        if (configuredPack != null) {
            GuestGpuStore.WsiLibCheckResult wsi = GuestGpuStore.checkInstanceWsiLibs(app, inst);
            if (!wsi.ready) {
                missingWsi = true;
                missingLibs = wsi.missingLibs;
            }
        }

        String summary;
        String legacyGuestLabel = "";
        if (!customIcd.isEmpty()) {
            summary = I18n.t(S.inst_set_turnip_custom_icd, customIcd);
        } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(guestMode)) {
            summary = I18n.t(S.inst_set_turnip_mode_mesa);
        } else if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(guestMode)) {
            if (currentGlobalPack != null) {
                summary = I18n.t(S.inst_set_turnip_mode_default, currentGlobalPack.displayName(catalogV2));
            } else {
                TurnipLogic.InstalledGuestInfo legacyGuest = TurnipStore.readInstalledGuestTurnip(app, inst);
                String drv = legacyGuest != null
                    ? legacyGuest.displayName(null)
                    : I18n.t(S.inst_set_turnip_mode_mesa);
                summary = I18n.t(S.inst_set_turnip_mode_default, drv);
            }
        } else if (pinnedPack != null) {
            summary = I18n.t(S.inst_set_turnip_mode_pinned, pinnedPack.displayName(catalogV2));
        } else {
            TurnipLogic.InstalledGuestInfo legacyGuest = TurnipStore.readInstalledGuestTurnip(app, inst);
            if (legacyGuest != null) {
                String drv = (legacyGuest.isFlakeTurnip || legacyGuest.isCustomLocal)
                    ? legacyGuest.displayName(null)
                    : I18n.t(S.turnip_guest_legacy_local);
                legacyGuestLabel = drv;
                summary = I18n.t(S.inst_set_turnip_mode_pinned, drv);
            } else {
                summary = I18n.t(S.inst_set_turnip_mode_mesa);
            }
        }
        if (missingWsi) {
            summary = summary + " \u00b7 " + I18n.t(S.turnip_wsi_missing_short, missingLibs.size());
        }
        return new GuestGpuState(true, summary, guestMode, currentGlobalPack, pinnedPack, legacyGuestLabel,
            installedPacks, catalogV2, missingWsi, missingLibs);
    }

    private String formatSubtitle(Instance inst) {
        boolean running = LinuxService.isRunning(inst.id);
        return inst.name + "  \u00b7  " + inst.id + "  \u00b7  "
            + I18n.t(running ? S.common_running : S.common_stopped);
    }

    private void render() {
        if (!isAlive() || page == null) return;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            finish();
            return;
        }

        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : page.scroll.getScrollY();
        pendingScrollY = savedScrollY;
        page.setSubtitle(formatSubtitle(inst));
        page.col.removeAllViews();

        boolean hasNix = new File(inst.rootfsDir(), "usr/bin/nix").exists();
        boolean running = LinuxService.isRunning(inst.id);
        FormBuilder form = FormBuilder.into(this, p, page.col);

        /* 1. Tools */
        form.section(I18n.t(S.inst_sec_tools), 4, card -> {
            card.nav(I18n.t(S.inst_menu_open_files), I18n.t(S.inst_manage_open_files_sub),
                () -> openInstanceFiles(inst));
            card.nav(I18n.t(S.inst_menu_edit_config), I18n.t(S.inst_manage_edit_config_sub),
                () -> ConfigEditorActivity.open(this, inst.id, null));
            if (hasNix) {
                card.nav(I18n.t(S.inst_menu_apply_tpl), I18n.t(S.inst_manage_apply_tpl_sub),
                    () -> showApplyTemplateDialog(inst));
            }
            card.nav(I18n.t(S.tasks_menu_logs), I18n.t(S.inst_manage_logs_sub), () -> {
                Intent i = new Intent(this, LogActivity.class);
                i.putExtra(LogActivity.EXTRA_INSTANCE_ID, inst.id);
                startActivity(i);
            });
        });

        /* 2. General & Environment */
        String effUser = inst.effectiveUsername();
        String userDisplay = (inst.fakeRoot || effUser.isEmpty()) ? "fake-root" : effUser;
        String userSub = running
            ? I18n.t(S.inst_set_user_running_sub)
            : I18n.t(S.inst_set_user_home_sub, inst.effectiveHome());

        String curBase = inst.effectiveBaseProfile();
        boolean isCliBase = GuestConfigLogic.BASE_PROFILE_CLI.equals(curBase);

        String globalLang = PrefsStore.getLang(this);
        String globalLangLbl = globalLang.isEmpty()
            ? I18n.t(S.inst_set_lang_default, GuestConfigLogic.DEFAULT_LANG) : globalLang;
        boolean hasCustomLang = inst.lang != null && !inst.lang.isEmpty();
        String langSub = hasCustomLang
            ? inst.lang : I18n.t(S.inst_set_mirror_follow, globalLangLbl);

        String globalProxy = PrefsStore.getProxy(this);
        String globalProxyLbl = globalProxy.isEmpty() ? I18n.t(S.main_net_direct) : globalProxy;
        boolean hasCustomProxy = inst.proxy != null && !inst.proxy.trim().isEmpty();
        String proxySub = hasCustomProxy
            ? inst.proxy.trim() : I18n.t(S.inst_set_mirror_follow, globalProxyLbl);

        int envLineCount = countEnvLines(inst.extraEnv);
        String envSub = envLineCount > 0
            ? I18n.p(S.inst_set_env_count_one, S.inst_set_env_count_other, envLineCount)
            : I18n.t(S.inst_set_unset);

        String bindsSub;
        if (inst.binds == null || inst.binds.trim().isEmpty()) {
            String[] globalBinds = PrefsStore.parseBinds(PrefsStore.getBindsRaw(this));
            String globalBindLbl = globalBinds.length == 0
                ? I18n.t(S.common_none)
                : I18n.t(S.main_set_binds_count, globalBinds.length);
            bindsSub = I18n.t(S.inst_set_mirror_follow, globalBindLbl);
        } else {
            String[] instBinds = PrefsStore.parseBinds(inst.binds);
            bindsSub = instBinds.length == 0
                ? I18n.t(S.inst_set_binds_disabled)
                : I18n.t(S.main_set_binds_count, instBinds.length);
        }

        boolean needsStoragePerm = !SystemSettingsIntents.hasAllFilesAccess(this)
            && PrefsStore.usesExternalStorageBinds(this, inst);

        form.section(I18n.t(S.inst_sec_env), card -> {
            card.nav(I18n.t(S.create_name_label), null, inst.name, () -> showNameDialog(inst));
            card.nav(I18n.t(S.create_sec_user), userSub, userDisplay, () -> {
                if (LinuxService.isRunning(inst.id)) {
                    Toast.makeText(this, I18n.t(S.inst_set_user_err_running), Toast.LENGTH_LONG).show();
                } else {
                    showUserDialog(inst);
                }
            });
            card.nav(I18n.t(S.inst_set_base_profile_label),
                I18n.t(isCliBase ? S.create_base_cli_sub : S.create_base_desktop_sub),
                I18n.t(isCliBase ? S.inst_base_cli_short : S.inst_base_desktop_short),
                () -> showBaseProfileDialog(inst));
            card.nav(I18n.t(S.main_set_lang), langSub, () -> showLangDialog(inst, globalLangLbl));
            card.nav(I18n.t(S.inst_set_mirror_label), mirrorDisplaySummary(inst), () -> showMirrorDialog(inst));
            card.nav(I18n.t(S.inst_set_proxy_title), proxySub, () -> showProxyDialog(inst, globalProxyLbl));
            card.nav(I18n.t(S.inst_set_extra_env_label), envSub, () -> showExtraEnvDialog(inst));
            card.nav(I18n.t(S.inst_set_binds_title), bindsSub, () -> showBindsDialog(inst));
            if (needsStoragePerm) {
                card.nav(I18n.t(S.inst_storage_banner_title), I18n.t(S.inst_storage_banner_sub),
                    I18n.t(S.main_go_enable), this::openStoragePermissionSettings)
                    .lastRow().setTitleColor(p.accentText);
            }
            card.toggle(I18n.t(S.ssh_shared_title), I18n.t(S.ssh_shared_sub_inst), inst.sharedSsh, on -> {
                Instance cur = InstanceStore.find(this, instanceId);
                if (cur == null) return;
                cur.sharedSsh = on;
                InstanceStore.save(this);
                FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            });
        });

        /* 3. Graphics, Display & Compatibility */
        String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
        String turnipSub;
        if (!customIcd.isEmpty()) {
            turnipSub = I18n.t(S.inst_set_turnip_custom_icd, customIcd);
        } else if (guestGpuState.loaded && !guestGpuState.summaryText.isEmpty()) {
            turnipSub = guestGpuState.summaryText;
        } else {
            String explicitMode = GuestConfigLogic.normalizeExplicitGuestGpuMode(inst.guestGpuMode);
            turnipSub = GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(explicitMode)
                ? I18n.t(S.inst_set_turnip_mode_mesa)
                : I18n.t(S.common_preparing);
        }

        String globalVk = PrefsStore.getVkIcd(this);
        boolean hasCustomVk = inst.vkIcd != null && !inst.vkIcd.trim().isEmpty();
        String vkSub = hasCustomVk
            ? inst.vkIcd.trim()
            : (!globalVk.isEmpty()
                ? I18n.t(S.inst_set_mirror_follow, globalVk)
                : I18n.t(S.inst_set_vk_follow_auto));

        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int[] wh = InstanceAppDialogs.physicalScreenSize(this);
        int effScale = inst.scale120 > 0 ? inst.scale120 : sysS120;
        String scaleVal = inst.scale120 > 0
            ? ViewportLayoutLogic.formatScale(inst.scale120)
            : I18n.t(S.common_follow_system);
        String scalePreview = ViewportLayoutLogic.formatLogicalPreview(wh[0], wh[1], effScale, "");

        boolean globalZink = PrefsStore.isZinkEnabled(this);
        boolean globalGlycin = PrefsStore.isCompatGlycin(this);
        boolean globalSandbox = PrefsStore.isCompatSandbox(this);

        form.section(I18n.t(S.inst_sec_display_gpu), card -> {
            card.nav(I18n.t(S.inst_set_turnip_btn), turnipSub, () -> showGuestGpuModeDialog(inst));
            if (guestGpuState.missingWsiLibs) {
                String missingNames = String.join(", ", guestGpuState.missingWsiLibNames);
                card.nav(
                    I18n.t(S.turnip_wsi_missing_title),
                    I18n.t(S.turnip_wsi_missing_sub, missingNames),
                    I18n.t(S.turnip_wsi_update_base_btn),
                    () -> {
                        if (hasNix) updateManagedBase(inst);
                        else openInstanceTurnip(inst);
                    }).lastRow().setTitleColor(p.danger);
            }
            card.nav(I18n.t(S.main_set_vk_icd), vkSub, () -> showVkIcdDialog(inst));
            card.nav(I18n.t(S.inst_set_scale_title), scalePreview, scaleVal, () -> showScaleDialog(inst));
            card.nav(I18n.t(S.inst_set_zink_label), formatTriState(inst.zink, globalZink),
                () -> SelectionDialog.showTriState(this, p, I18n.t(S.inst_set_zink_label),
                    I18n.t(S.main_set_zink_sub), inst.zink, globalZink, chosen -> {
                        Instance cur = InstanceStore.find(this, instanceId);
                        if (cur == null) return;
                        cur.zink = chosen;
                        InstanceStore.save(this);
                        FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                        render();
                        Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
                    }));
            card.nav(I18n.t(S.main_set_glycin), formatTriState(inst.compatGlycin, globalGlycin),
                () -> SelectionDialog.showTriState(this, p, I18n.t(S.main_set_glycin),
                    I18n.t(S.main_set_glycin_sub), inst.compatGlycin, globalGlycin, chosen -> {
                        Instance cur = InstanceStore.find(this, instanceId);
                        if (cur == null) return;
                        cur.compatGlycin = chosen;
                        InstanceStore.save(this);
                        FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                        render();
                        Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
                    }));
            card.nav(I18n.t(S.main_set_sandbox), formatTriState(inst.compatSandbox, globalSandbox),
                () -> SelectionDialog.showTriState(this, p, I18n.t(S.main_set_sandbox),
                    I18n.t(S.main_set_sandbox_sub), inst.compatSandbox, globalSandbox, chosen -> {
                        Instance cur = InstanceStore.find(this, instanceId);
                        if (cur == null) return;
                        cur.compatSandbox = chosen;
                        InstanceStore.save(this);
                        FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                        render();
                        Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
                    }));
        });

        /* 4. Maintenance & Backup */
        form.section(I18n.t(S.inst_sec_maintenance), card -> {
            if (hasNix) {
                card.nav(I18n.t(S.inst_menu_update_managed_base), I18n.t(S.inst_manage_update_base_sub),
                    () -> updateManagedBase(inst));
            }
            card.nav(I18n.t(S.inst_menu_repair_runtime), I18n.t(S.inst_manage_repair_runtime_sub),
                () -> installRuntimeBase(inst));
            card.nav(I18n.t(S.setsec_backup_inst_export_menu), I18n.t(S.inst_manage_export_sub),
                () -> startExportInstanceConfig(inst));
            card.nav(I18n.t(S.setsec_backup_inst_import_menu), I18n.t(S.inst_manage_import_sub),
                () -> showImportConfigDialog(inst));
        });

        /* 5. Danger Zone */
        form.section(I18n.t(S.inst_sec_danger), card -> {
            card.nav(I18n.t(S.inst_menu_reset), I18n.t(S.inst_manage_reset_sub),
                () -> confirmReset(inst))
                .lastRow().setTitleColor(p.danger);
            card.nav(I18n.t(S.inst_menu_delete), I18n.t(S.inst_manage_delete_sub),
                () -> confirmDelete(inst))
                .lastRow().setTitleColor(p.danger);
        });

        if (savedScrollY > 0) {
            page.scroll.post(() -> {
                int targetY = pendingScrollY;
                pendingScrollY = -1;
                if (targetY > 0 && isAlive() && page != null) {
                    page.scroll.scrollTo(0, targetY);
                }
            });
        } else {
            pendingScrollY = -1;
        }
    }

    /* ======================== ENVIRONMENT DIALOGS ======================== */

    private void showNameDialog(Instance inst) {
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.create_name_label), null, inst.name, false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.create_name_label), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String n = field.getTrimmed();
            if (n.isEmpty()) {
                field.setError(I18n.t(S.inst_set_name_err_empty));
                return;
            }
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            boolean changed = !n.equals(cur.name);
            cur.name = n;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            if (changed) OronixDocumentsProvider.notifyRootsChanged(this);
            sd.dismiss();
            render();
            Toast.makeText(this, I18n.t(S.inst_set_saved_simple), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private void showUserDialog(Instance inst) {
        String initUser = inst.effectiveUsername();
        UiKit.InputField userField = UiKit.inputField(this, p,
            I18n.t(S.inst_set_user_stopped), GuestConfigLogic.DEFAULT_USERNAME, initUser, false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.create_sec_user), userField.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            if (LinuxService.isRunning(cur.id)) {
                userField.setError(I18n.t(S.inst_set_user_err_running));
                return;
            }
            String userRaw = userField.getTrimmed();
            String user = GuestConfigLogic.sanitizeUsername(userRaw);
            String oldUser = cur.effectiveUsername();
            if (!userRaw.isEmpty() && !"root".equals(userRaw) && user.isEmpty()) {
                userField.setError(I18n.t(S.inst_set_user_err_invalid));
                return;
            }
            if (!user.isEmpty() && !user.equals(oldUser)
                    && !FlakeAssetSync.syncGuestUser(cur.rootfsDir(), user, cur.shell, false)) {
                userField.setError(I18n.t(S.inst_set_user_err_conflict));
                return;
            }
            boolean userChanged = !user.equals(oldUser) || ("root".equals(userRaw) && !cur.fakeRoot);
            if (userChanged) {
                if (!oldUser.isEmpty() && !user.isEmpty()) {
                    File oldHome = new File(cur.rootfsDir(), "home/" + oldUser);
                    File newHome = new File(cur.rootfsDir(), "home/" + user);
                    if (oldHome.isDirectory() && !newHome.exists()) oldHome.renameTo(newHome);
                }
                cur.username = user;
                cur.fakeRoot = user.isEmpty();
                InstanceStore.save(this);
                FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                AppCatalog.invalidate(cur.id);
                OronixDocumentsProvider.notifyRootsChanged(this);
            }
            sd.dismiss();
            render();
            if (userChanged) {
                Toast.makeText(this, I18n.t(S.inst_set_saved_simple), Toast.LENGTH_SHORT).show();
            }
        });
        sd.show();
    }

    private void showBaseProfileDialog(Instance inst) {
        String curBase = inst.effectiveBaseProfile();
        SelectionDialog.builder(this, p, I18n.t(S.inst_set_base_profile_label))
            .addOption(GuestConfigLogic.BASE_PROFILE_DESKTOP,
                I18n.t(S.inst_base_desktop_opt), I18n.t(S.create_base_desktop_sub))
            .addOption(GuestConfigLogic.BASE_PROFILE_CLI,
                I18n.t(S.inst_base_cli_opt), I18n.t(S.create_base_cli_sub))
            .selectedKey(curBase)
            .onSelect(opt -> {
                Instance cur = InstanceStore.find(this, instanceId);
                if (cur == null) return;
                String oldBase = cur.effectiveBaseProfile();
                String newBase = GuestConfigLogic.normalizeBaseProfile(opt.key);
                if (oldBase.equals(newBase)) return;
                cur.baseProfile = newBase;
                InstanceStore.save(this);
                FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                render();
                refreshGuestGpuSummaryAsync();
                String bpName = GuestConfigLogic.BASE_PROFILE_CLI.equals(newBase)
                    ? I18n.t(S.inst_base_cli_short) : I18n.t(S.inst_base_desktop_short);
                UiKit.styledConfirmDialog(this, p,
                    I18n.t(S.inst_base_rebuild_title),
                    I18n.t(S.inst_base_rebuild_msg, bpName),
                    I18n.t(S.inst_base_rebuild_btn), false,
                    () -> installRuntimeBase(cur));
            })
            .show();
    }

    private void showLangDialog(Instance inst, String globalLangLbl) {
        UiKit.InputField field = UiKit.inputField(this, p,
            I18n.t(S.inst_set_lang_label, globalLangLbl), I18n.t(S.inst_set_lang_hint), inst.lang, false);
        field.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.main_set_lang), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String lgRaw = field.getTrimmed();
            String lg = GuestConfigLogic.sanitizeLang(lgRaw);
            if (!lgRaw.isEmpty() && lg.isEmpty()) {
                field.setError(I18n.t(S.setsec_lang_err_fmt));
                return;
            }
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            cur.lang = lg.isEmpty() ? null : lg;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            sd.dismiss();
            render();
            Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private String mirrorDisplaySummary(Instance inst) {
        String mid = inst.mirrorId != null ? inst.mirrorId : "";
        if (mid.isEmpty()) {
            return I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(PrefsStore.activeMirror(this)));
        }
        if (MirrorLogic.MIRROR_MANUAL.equals(mid)) {
            return I18n.t(S.inst_set_mirror_manual);
        }
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            if (mid.equals(ms.id)) return MirrorLogic.displayName(ms);
        }
        for (MirrorLogic.MirrorSpec ms : PrefsStore.getCustomMirrors(this)) {
            if (mid.equals(ms.id)) return I18n.t(S.inst_set_mirror_custom_tag, ms.name);
        }
        return I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(PrefsStore.activeMirror(this)));
    }

    private void showMirrorDialog(Instance inst) {
        List<String> mirrorIds = new ArrayList<>();
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.inst_set_mirror_label));
        mirrorIds.add("");
        sb.addOption("", I18n.t(S.inst_set_mirror_follow, MirrorLogic.displayName(PrefsStore.activeMirror(this))), null);
        mirrorIds.add(MirrorLogic.MIRROR_MANUAL);
        sb.addOption(MirrorLogic.MIRROR_MANUAL, I18n.t(S.inst_set_mirror_manual), null);
        for (MirrorLogic.MirrorSpec ms : MirrorLogic.BUILTIN) {
            mirrorIds.add(ms.id);
            sb.addOption(ms.id, MirrorLogic.displayName(ms), MirrorLogic.subtitle(ms));
        }
        for (MirrorLogic.MirrorSpec ms : PrefsStore.getCustomMirrors(this)) {
            mirrorIds.add(ms.id);
            sb.addOption(ms.id, I18n.t(S.inst_set_mirror_custom_tag, ms.name), MirrorLogic.subtitle(ms));
        }
        String curKey = inst.mirrorId != null ? inst.mirrorId : "";
        if (!mirrorIds.contains(curKey)) curKey = "";
        sb.selectedKey(curKey)
            .onSelect(opt -> {
                Instance cur = InstanceStore.find(this, instanceId);
                if (cur == null) return;
                cur.mirrorId = opt.key.isEmpty() ? null : opt.key;
                InstanceStore.save(this);
                FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
                render();
                Toast.makeText(this, I18n.t(S.inst_set_saved_simple), Toast.LENGTH_SHORT).show();
            })
            .show();
    }

    private void showProxyDialog(Instance inst, String globalProxyLbl) {
        UiKit.InputField field = UiKit.inputField(this, p,
            I18n.t(S.inst_set_proxy_label, globalProxyLbl), I18n.t(S.common_follow_global), inst.proxy, false);
        field.edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_set_proxy_title), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            String pr = field.getTrimmed();
            cur.proxy = pr.isEmpty() ? null : pr;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            sd.dismiss();
            render();
            Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private void showExtraEnvDialog(Instance inst) {
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.inst_set_extra_env_label),
            I18n.t(S.inst_set_extra_env_hint), inst.extraEnv, true);
        field.setMonospace();
        field.edit.setMinLines(3);
        field.edit.setMaxLines(8);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_set_extra_env_label), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            String rawExtraEnv = field.getText();
            cur.extraEnv = rawExtraEnv.trim().isEmpty() ? "" : rawExtraEnv;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            sd.dismiss();
            render();
            Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private void showBindsDialog(Instance inst) {
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.inst_set_binds_label),
            I18n.t(S.common_follow_global), inst.binds, true);
        field.setMonospace();
        field.edit.setMinLines(3);
        field.edit.setMaxLines(6);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.inst_set_binds_title), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            String bd = field.getText();
            cur.binds = bd.trim().isEmpty() ? null : bd;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            sd.dismiss();
            render();
            Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private void showGuestGpuModeDialog(Instance inst) {
        String curMode = guestGpuState.loaded
            ? guestGpuState.effectiveMode
            : GuestConfigLogic.normalizeGuestGpuMode(inst.guestGpuMode, inst.effectiveBaseProfile());
        String defSub = guestGpuState.currentGlobalPack != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set,
                guestGpuState.currentGlobalPack.displayName(guestGpuState.catalogV2))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
        String pinnedSub;
        if (guestGpuState.pinnedPack != null) {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack,
                guestGpuState.pinnedPack.displayName(guestGpuState.catalogV2));
        } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(curMode)) {
            String legacyLbl = !guestGpuState.legacyGuestLabel.isEmpty()
                ? guestGpuState.legacyGuestLabel : I18n.t(S.turnip_guest_legacy_local);
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_legacy, legacyLbl);
        } else {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pick);
        }

        SelectionDialog.builder(this, p, I18n.t(S.turnip_inst_mode_picker_title))
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT,
                I18n.t(S.turnip_mode_default_short), defSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                I18n.t(S.turnip_mode_pinned_short), pinnedSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_MESA,
                I18n.t(S.turnip_mode_mesa_short), I18n.t(S.turnip_mode_mesa_opt_sub))
            .selectedKey(curMode)
            .secondaryAction(I18n.t(S.turnip_guest_pack_open_manager), () -> openInstanceTurnip(inst))
            .onSelect(opt -> {
                if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(opt.key)) {
                    showPinGuestPackPicker(inst);
                } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(opt.key)) {
                    applyInstantGuestGpuMode(GuestConfigLogic.GUEST_GPU_MODE_MESA, "",
                        I18n.t(S.turnip_mode_mesa_short));
                } else {
                    applyInstantGuestGpuMode(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, "",
                        I18n.t(S.turnip_mode_default_short));
                }
            })
            .show();
    }

    private void showPinGuestPackPicker(Instance inst) {
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            List<GuestGpuStore.InstalledPack> packs = GuestGpuStore.listInstalledPacks(app);
            GuestGpuStore.InstalledPack curGlobal = GuestGpuStore.readCurrentPack(app);
            GpuCatalogLogic.CatalogV2 cat = TurnipRepo.readCachedCatalogV2(app);
            return new Object[]{ packs, curGlobal, cat };
        }, pair -> {
            if (!isAlive() || pair == null) return;
            @SuppressWarnings("unchecked")
            List<GuestGpuStore.InstalledPack> packs = (List<GuestGpuStore.InstalledPack>) pair[0];
            GuestGpuStore.InstalledPack curGlobal = (GuestGpuStore.InstalledPack) pair[1];
            GpuCatalogLogic.CatalogV2 cat = (GpuCatalogLogic.CatalogV2) pair[2];
            if (packs == null || packs.isEmpty()) {
                UiKit.styledConfirmDialog(this, p,
                    I18n.t(S.turnip_guest_pack_pin_pick_title),
                    I18n.t(S.turnip_guest_pack_pin_none_msg),
                    I18n.t(S.turnip_guest_pack_open_manager), false,
                    () -> openInstanceTurnip(inst));
                return;
            }
            SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_guest_pack_pin_pick_title))
                .secondaryAction(I18n.t(S.turnip_guest_pack_open_manager), () -> openInstanceTurnip(inst));
            String selectedPackId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
            for (GuestGpuStore.InstalledPack pack : packs) {
                String srcLbl = pack.isCustomLocal()
                    ? I18n.t(S.turnip_guest_pack_source_local)
                    : I18n.t(S.turnip_guest_pack_source_catalog);
                String sub = srcLbl + " \u00b7 " + pack.packId;
                if (curGlobal != null && pack.packId.equals(curGlobal.packId)) {
                    sub = I18n.t(S.turnip_guest_pack_current_pill) + " \u00b7 " + sub;
                }
                sb.addOption(pack.packId, pack.displayName(cat), sub);
            }
            if (!selectedPackId.isEmpty()) sb.selectedKey(selectedPackId);
            sb.onSelect(opt -> {
                GuestGpuStore.InstalledPack chosen = null;
                for (GuestGpuStore.InstalledPack pk : packs) {
                    if (pk.packId.equals(opt.key)) { chosen = pk; break; }
                }
                if (chosen != null) {
                    applyInstantGuestGpuMode(GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                        chosen.packId, chosen.displayName(cat));
                }
            }).show();
        }, null);
    }

    private void applyInstantGuestGpuMode(String mode, String packId, String toastLabel) {
        Instance cur = InstanceStore.find(this, instanceId);
        if (cur == null) return;
        cur.guestGpuMode = mode;
        cur.guestGpuPackId = (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode) && packId != null)
            ? packId.trim() : "";
        InstanceStore.save(this, cur);
        int gen = gpuSummaryGen.incrementAndGet();
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            GuestFsSync.syncRuntimeConfig(app, cur);
            UpdateHubStore.refreshSnapshotAsync(app);
            return loadGuestGpuState(app, cur.id);
        }, next -> {
            if (gen != gpuSummaryGen.get() || !isAlive()) return;
            if (next != null) guestGpuState = next;
            render();
        }, null);
        Toast.makeText(this,
            GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)
                ? I18n.t(S.turnip_guest_pack_pinned_toast, toastLabel, cur.name)
                : I18n.t(S.turnip_inst_mode_instant_toast, toastLabel),
            Toast.LENGTH_SHORT).show();
    }

    private void showVkIcdDialog(Instance inst) {
        UiKit.InputField field = UiKit.inputField(this, p, I18n.t(S.inst_set_vk_label),
            I18n.t(S.common_follow_global), inst.vkIcd, false);
        field.setMonospace();
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.main_set_vk_icd), field.root);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur == null) {
                sd.dismiss();
                finish();
                return;
            }
            String vk = field.getTrimmed();
            cur.vkIcd = vk.isEmpty() ? null : vk;
            InstanceStore.save(this);
            FlakeAssetSync.syncRuntimeConfigAsync(this, cur);
            sd.dismiss();
            render();
            refreshGuestGpuSummaryAsync();
            Toast.makeText(this, I18n.t(S.inst_set_saved_ok), Toast.LENGTH_SHORT).show();
        });
        sd.show();
    }

    private void showScaleDialog(Instance inst) {
        int sysS120 = WaylandServer.scale120FromDensity(getResources().getDisplayMetrics().density);
        int[] scaleVals = InstanceAppDialogs.buildScaleValues(inst.scale120);
        int[] wh = InstanceAppDialogs.physicalScreenSize(this);
        int selIdx = 0;
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.inst_set_scale_label));
        for (int i = 0; i < scaleVals.length; i++) {
            int val = scaleVals[i];
            if (val == inst.scale120) selIdx = i;
            String title = val == 0
                ? I18n.t(S.inst_scale_follow_sys, ViewportLayoutLogic.formatScale(sysS120))
                : ViewportLayoutLogic.formatScale(val);
            String sub = ViewportLayoutLogic.formatLogicalPreview(wh[0], wh[1], val > 0 ? val : sysS120, "");
            sb.addOption(Integer.toString(val), title, sub);
        }
        sb.selectedIndex(selIdx)
            .onSelectIndex(idx -> {
                Instance cur = InstanceStore.find(this, instanceId);
                if (cur == null) return;
                cur.scale120 = scaleVals[idx];
                InstanceStore.save(this);
                WaylandServer.refreshAppOverrides(cur);
                render();
                Toast.makeText(this, I18n.t(S.inst_set_saved_simple), Toast.LENGTH_SHORT).show();
            })
            .show();
    }

    /* ======================== TOOLS, MAINTENANCE & DANGER ACTIONS ======================== */

    private void openInstanceFiles(Instance inst) {
        Uri rootUri = DocumentsContract.buildRootUri(OronixDocumentsProvider.AUTHORITY, inst.id);
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM);
            startActivity(view);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent browse = new Intent("android.provider.action.BROWSE");
            browse.setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM);
            startActivity(browse);
            return;
        } catch (Throwable ignored) {}
        Toast.makeText(this, I18n.t(S.inst_err_open_files), Toast.LENGTH_SHORT).show();
    }

    private void showApplyTemplateDialog(Instance inst) {
        List<TemplateLogic.TemplateSpec> all = TemplateStore.listAll(this);
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.inst_menu_apply_tpl))
            .secondaryAction(I18n.t(S.inst_manage_templates), () -> startActivity(new Intent(this, TemplatesActivity.class)));
        for (TemplateLogic.TemplateSpec spec : all) {
            String sub = TemplateLogic.formatPackageSummary(spec)
                + (!spec.description.isEmpty() ? ("\n" + spec.description) : "");
            sb.addOption(spec.id, spec.name, sub);
        }
        sb.onSelectIndex(idx -> TemplateApplyHelper.applyWithResult(this, p, inst, all.get(idx), false, applied -> {
            if (!applied) return;
            AppCatalog.invalidate(inst.id);
            render();
        })).show();
    }

    private void installRuntimeBase(Instance inst) {
        Context app = getApplicationContext();
        runProgress(I18n.t(S.inst_runtime_updating),
            (cancel, l) -> {
                try {
                    InstanceProvisioner.installRuntimeBase(app, inst, cancel, l);
                } finally {
                    UpdateHubStore.refreshSnapshotAsync(app);
                }
            }, () -> {
            AppCatalog.invalidate(inst.id);
            render();
            refreshGuestGpuSummaryAsync();
            Toast.makeText(this, I18n.t(S.inst_runtime_updated), Toast.LENGTH_SHORT).show();
        });
    }

    private void updateManagedBase(Instance inst) {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p, I18n.t(S.inst_base_updating), I18n.t(S.common_preparing), true,
            I18n.t(S.inst_op_failed_short),
            (cancel, l) -> {
                try {
                    InstanceProvisioner.updateManagedBase(app, inst, cancel, l);
                } finally {
                    UpdateHubStore.refreshSnapshotAsync(app);
                }
            },
            () -> {
                AppCatalog.invalidate(inst.id);
                render();
                refreshGuestGpuSummaryAsync();
                Toast.makeText(this, I18n.t(S.inst_base_updated), Toast.LENGTH_SHORT).show();
            }, null, null);
    }

    private void confirmReset(Instance inst) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_reset_title, inst.name),
            I18n.t(S.inst_reset_msg), I18n.t(S.common_reset), true, () -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_resetting), (cancel, l) -> {
                    waitStopped(inst.id);
                    InstanceProvisioner.reinstallInstance(getApplicationContext(), inst, l);
                }, () -> {
                    AppCatalog.invalidate(inst.id);
                    render();
                    refreshGuestGpuSummaryAsync();
                });
            });
    }

    private void confirmDelete(Instance inst) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.inst_delete_title, inst.name),
            I18n.t(S.inst_delete_msg), I18n.t(S.common_delete), true, () -> {
                LinuxService.stopInstance(this, inst.id);
                runProgress(I18n.t(S.inst_deleting), (cancel, l) -> {
                    l.onStage(I18n.t(S.inst_deleting_stage), 30);
                    waitStopped(inst.id);
                    SharedNixStore.removeInstanceNixRoots(getApplicationContext(), inst.id);
                    PosixFs.deleteRecursive(inst.rootfsDir());
                    InstanceStore.remove(getApplicationContext(), inst.id);
                    AppCatalog.invalidate(inst.id);
                    l.onStage(I18n.t(S.inst_deleted_stage), 100);
                }, () -> {
                    ReliabilityMonitor.markPendingPostDeleteGc(inst.name);
                    setResult(RESULT_DELETED);
                    finish();
                });
            });
    }

    private static void waitStopped(String instId) {
        for (int i = 0; i < 30 && LinuxService.isRunning(instId); i++) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
        }
    }

    private void runProgress(String title, AsyncActionRunner.VoidProgressTask body, Runnable onDone) {
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), false,
            I18n.t(S.inst_op_failed_short), body, onDone, null, null);
    }

    @SuppressWarnings("deprecation")
    private void startExportInstanceConfig(Instance inst) {
        try {
            startActivityForResult(
                ConfigTransferHelper.createExportDocumentIntent(ConfigBundleLogic.suggestInstanceFilename(inst.id)),
                REQ_EXPORT_INSTANCE);
        } catch (Throwable e) {
            Toast.makeText(this, I18n.t(S.setsec_backup_no_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void showImportConfigDialog(Instance inst) {
        SelectionDialog.builder(this, p, I18n.t(S.setsec_backup_inst_import_menu))
            .addOption("file", I18n.t(S.setsec_backup_inst_import_from_file),
                I18n.t(S.setsec_backup_inst_import_from_file_sub))
            .addOption("url", I18n.t(S.setsec_backup_inst_import_from_url),
                I18n.t(S.setsec_backup_inst_import_from_url_sub))
            .onSelect(opt -> {
                if ("file".equals(opt.key)) {
                    try {
                        startActivityForResult(
                            ConfigTransferHelper.createOpenDocumentIntent(false), REQ_IMPORT_CONFIG);
                    } catch (Throwable e) {
                        Toast.makeText(this, I18n.t(S.setsec_backup_no_picker), Toast.LENGTH_LONG).show();
                    }
                } else {
                    ConfigTransferHelper.showUrlInputDialog(this, p, false, "", inst, this::refreshAfterConfigImport);
                }
            })
            .show();
    }

    private void refreshAfterConfigImport() {
        Instance cur = InstanceStore.find(this, instanceId);
        if (cur == null || !isAlive()) return;
        AppCatalog.invalidate(cur.id);
        render();
        refreshGuestGpuSummaryAsync();
    }

    private void openInstanceTurnip(Instance inst) {
        startActivity(TurnipActivity.intent(this, false, inst.id));
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_EXPORT_INSTANCE && res == RESULT_OK && data != null && data.getData() != null) {
            Instance cur = InstanceStore.find(this, instanceId);
            if (cur != null) ConfigTransferHelper.exportInstanceShare(this, p, cur, data.getData());
        } else if (req == REQ_IMPORT_CONFIG && res == RESULT_OK && data != null && data.getData() != null) {
            Instance cur = InstanceStore.find(this, instanceId);
            ConfigTransferHelper.importFromUri(this, p, data.getData(), cur, this::refreshAfterConfigImport);
        }
    }

    private void openStoragePermissionSettings() {
        pendingStorageCheck = !SystemSettingsIntents.hasAllFilesAccess(this);
        SystemSettingsIntents.openAllFilesAccessSettings(this, REQ_STORAGE);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                if (SystemSettingsIntents.hasAllFilesAccess(this)) {
                    Toast.makeText(this, I18n.t(S.main_storage_granted_legacy), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, I18n.t(S.main_storage_denied_legacy), Toast.LENGTH_LONG).show();
                }
            }
            render();
        }
    }

    private static String formatTriState(Boolean val, boolean inherited) {
        if (val == null) return inherited ? I18n.t(S.inst_tri_follow_on) : I18n.t(S.inst_tri_follow_off);
        return I18n.t(val ? S.inst_tri_on : S.inst_tri_off);
    }

    private static int countEnvLines(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        int n = 0;
        for (String line : raw.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) n++;
        }
        return n;
    }
}
