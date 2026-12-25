package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.system.Os;
import android.system.StructUtsname;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.I18nAndroid;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.template.ConfigBundleLogic;
import today.honkai.oronix.template.ConfigSyncStore;
import today.honkai.oronix.template.ConfigTransferHelper;

/**
 * App-level settings sections: App Language, Backup & Sync, About, and Sponsor.
 */
final class SettingsAppSection implements SettingsSectionActivity.SectionController {
    private static final int REQ_EXPORT_BACKUP = 320;
    private static final int REQ_IMPORT_FILE = 321;
    private static final int REQ_SYNC_PICK_EXISTING = 322;
    private static final int REQ_SYNC_CREATE_FILE = 323;

    private static final String URL_TELEGRAM = "https://t.me/oro_nix";
    private static final String URL_GITHUB = "https://github.com/qrzbing/oronix";
    private static final String URL_AFDIAN = "https://afdian.com/a/qrzbing";
    private static final String URL_ALIPAY_QR = "https://qr.alipay.com/fkx18110zkzbgh6rypcmw45";

    private final SettingsSectionActivity.Host host;
    private boolean hubListenerRegistered;
    private final Runnable hubListener = this::onHubUpdated;

    SettingsAppSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    private void onHubUpdated() {
        if (host.isAlive()) host.render();
    }

    @Override
    public void onResume(String section) {
        if (SettingsSectionActivity.SECTION_UPDATES.equals(section)
                || SettingsSectionActivity.SECTION_ABOUT.equals(section)) {
            if (!hubListenerRegistered) {
                hubListenerRegistered = true;
                UpdateHubStore.addListener(hubListener);
            }
            if (UpdateHubStore.getCachedSnapshot() == null) {
                UpdateHubStore.refreshSnapshotAsync(host.activity());
            }
            host.render();
        }
    }

    @Override
    public void onPause(String section) {
        unregisterHubListener();
    }

    @Override
    public void onDestroy(String section) {
        unregisterHubListener();
    }

    private void unregisterHubListener() {
        if (!hubListenerRegistered) return;
        hubListenerRegistered = false;
        UpdateHubStore.removeListener(hubListener);
    }

    @Override
    public void render(String section, FormBuilder form) {
        switch (section) {
            case SettingsSectionActivity.SECTION_APP_LANG:
                renderAppLang(form);
                break;
            case SettingsSectionActivity.SECTION_BACKUP:
                renderBackup(form);
                break;
            case SettingsSectionActivity.SECTION_UPDATES:
                renderUpdates(form);
                break;
            case SettingsSectionActivity.SECTION_ABOUT:
                renderAbout(form);
                break;
            case SettingsSectionActivity.SECTION_SPONSOR:
                renderSponsor(form);
                break;
            default:
                break;
        }
    }

    @Override
    public void onActivityResult(String section, int req, int res, Intent data) {
        if (!SettingsSectionActivity.SECTION_BACKUP.equals(section)) return;
        if (res != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        Uri uri = data.getData();
        if (req == REQ_EXPORT_BACKUP) {
            ConfigTransferHelper.exportFullBackup(act, p, uri, false, host::render);
        } else if (req == REQ_IMPORT_FILE) {
            ConfigTransferHelper.importFromUri(act, p, uri, null, false, this::onImportFinished);
        } else if (req == REQ_SYNC_PICK_EXISTING) {
            ConfigSyncStore.saveSafTarget(act, uri, null);
            Toast.makeText(act,
                I18n.t(S.setsec_backup_sync_saved_toast, ConfigSyncStore.load(act).displayLabel()),
                Toast.LENGTH_SHORT).show();
            host.render();
        } else if (req == REQ_SYNC_CREATE_FILE) {
            ConfigSyncStore.saveSafTarget(act, uri, null);
            ConfigTransferHelper.exportFullBackup(act, p, uri, true, host::render);
        }
    }

    /* ======================== BACKUP, RESTORE & SYNC ======================== */

    private void renderBackup(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.setsec_backup_title));
        host.page().setSubtitle(I18n.t(S.setsec_backup_sub));

        form.section(I18n.t(S.setsec_backup_sec_transfer), 6, card -> card
            .nav(I18n.t(S.setsec_backup_export_full_title), I18n.t(S.setsec_backup_export_full_sub),
                () -> launchSafPicker(
                    ConfigTransferHelper.createExportDocumentIntent(
                        ConfigBundleLogic.suggestBackupFilename(System.currentTimeMillis())),
                    REQ_EXPORT_BACKUP))
            .nav(I18n.t(S.setsec_backup_import_file_title), I18n.t(S.setsec_backup_import_file_sub),
                () -> launchSafPicker(ConfigTransferHelper.createOpenDocumentIntent(false), REQ_IMPORT_FILE))
            .nav(I18n.t(S.setsec_backup_import_url_title), I18n.t(S.setsec_backup_import_url_sub),
                () -> ConfigTransferHelper.showUrlInputDialog(act, p, false, "", null, this::onImportFinished)));

        ConfigSyncStore.SyncTarget target = ConfigSyncStore.load(act);
        form.section(I18n.t(S.setsec_backup_sec_sync), card -> {
            if (target.isConfigured()) {
                LinearLayout statusBox = new LinearLayout(act);
                statusBox.setOrientation(LinearLayout.VERTICAL);
                statusBox.setPadding(host.dpPx(18), host.dpPx(14), host.dpPx(16), host.dpPx(14));

                LinearLayout topRow = new LinearLayout(act);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView nameTv = UiKit.text(act, target.displayLabel(), 15f, p.textPrimary, UiKit.SANS_MED);
                UiKit.ellipsizeSingle(nameTv);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                nlp.setMarginEnd(host.dpPx(8));
                topRow.addView(nameTv, nlp);
                topRow.addView(UiKit.pill(act,
                    I18n.t(target.isSaf() ? S.setsec_backup_sync_saf_badge : S.setsec_backup_sync_url_badge),
                    p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                statusBox.addView(topRow, UiKit.lpMatchWrap(act, 0, 0));

                TextView lastTv = UiKit.text(act, ConfigSyncStore.formatLastSync(target.lastSyncMs),
                    12.5f, p.textSecondary, UiKit.SANS);
                lastTv.setPadding(0, host.dpPx(4), 0, 0);
                statusBox.addView(lastTv);

                LinearLayout btnRow = UiKit.buttonRow(act);
                LinearLayout pullBtn = UiKit.tonalButton(act, I18n.t(S.setsec_backup_sync_pull_btn), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                pullBtn.setOnClickListener(v -> ConfigTransferHelper.pullFromSyncTarget(act, p, this::onImportFinished));
                btnRow.addView(pullBtn);
                if (target.isSaf()) {
                    LinearLayout pushBtn = UiKit.tonalButton(act, I18n.t(S.setsec_backup_sync_push_btn), 0,
                        p.surfaceMuted, p.textPrimary, p.surfacePressed);
                    pushBtn.setOnClickListener(v -> ConfigTransferHelper.pushToSyncTarget(act, p, host::render));
                    btnRow.addView(pushBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                }
                statusBox.addView(btnRow, UiKit.lpMatchWrap(act, 12, 0));
                card.custom(statusBox);

                card.nav(I18n.t(S.setsec_backup_sync_pick_file), I18n.t(S.setsec_backup_sync_pick_file_sub),
                        this::showPickSyncFileDialog)
                    .nav(I18n.t(S.setsec_backup_sync_set_url), I18n.t(S.setsec_backup_sync_set_url_sub),
                        () -> ConfigTransferHelper.showUrlInputDialog(act, p, true,
                            target.isUrl() ? target.uriOrUrl : "", null, host::render))
                    .action(I18n.t(S.setsec_backup_sync_clear), I18n.t(S.setsec_backup_sync_clear_sub), true, () -> {
                        ConfigSyncStore.clear(act);
                        Toast.makeText(act, I18n.t(S.setsec_backup_sync_cleared_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                    });
            } else {
                card.info(I18n.t(S.setsec_backup_sync_none_title), I18n.t(S.setsec_backup_sync_none_sub))
                    .nav(I18n.t(S.setsec_backup_sync_pick_file), I18n.t(S.setsec_backup_sync_pick_file_sub),
                        this::showPickSyncFileDialog)
                    .nav(I18n.t(S.setsec_backup_sync_set_url), I18n.t(S.setsec_backup_sync_set_url_sub),
                        () -> ConfigTransferHelper.showUrlInputDialog(act, p, true, "", null, host::render));
            }
        }).footer(I18n.t(S.setsec_backup_footer));
    }

    private void showPickSyncFileDialog() {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        SelectionDialog.builder(act, p, I18n.t(S.setsec_backup_sync_pick_file))
            .addOption("create", I18n.t(S.setsec_backup_sync_pick_create),
                I18n.t(S.setsec_backup_sync_pick_create_sub))
            .addOption("existing", I18n.t(S.setsec_backup_sync_pick_existing),
                I18n.t(S.setsec_backup_sync_pick_existing_sub))
            .onSelect(opt -> {
                if ("create".equals(opt.key)) {
                    launchSafPicker(
                        ConfigTransferHelper.createExportDocumentIntent(
                            ConfigBundleLogic.suggestBackupFilename(System.currentTimeMillis())),
                        REQ_SYNC_CREATE_FILE);
                } else {
                    launchSafPicker(ConfigTransferHelper.createOpenDocumentIntent(true), REQ_SYNC_PICK_EXISTING);
                }
            })
            .show();
    }

    @SuppressWarnings("deprecation")
    private void launchSafPicker(Intent intent, int reqCode) {
        Activity act = host.activity();
        try {
            act.startActivityForResult(intent, reqCode);
        } catch (Throwable e) {
            Toast.makeText(act, I18n.t(S.setsec_backup_no_picker), Toast.LENGTH_LONG).show();
        }
    }

    private void onImportFinished() {
        Activity act = host.activity();
        if (!host.isAlive()) return;
        if (UiKit.isDark(act) != host.palette().dark) {
            act.recreate();
            return;
        }
        host.syncI18n();
        host.render();
    }

    /* ======================== APP LANGUAGE ======================== */

    private void renderAppLang(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.setsec_app_lang_title));
        host.page().setSubtitle(I18n.t(S.setsec_app_lang_sub));

        String cfg = PrefsStore.getAppLang(act);
        List<I18n.LangInfo> langs = I18n.availableLanguages();
        String sysResolved = I18n.resolveSystemTag(I18nAndroid.systemLocale(act.getResources().getConfiguration()), langs);
        I18n.LangInfo sysInfo = I18n.findLanguage(sysResolved);
        String sysName = sysInfo != null ? sysInfo.nativeName : sysResolved;

        form.card(6, card -> {
            card.option(I18n.t(S.common_follow_system), I18n.t(S.setsec_app_lang_sys_sub, sysName),
                cfg.isEmpty(), () -> applyAppLang("", sysName));
            for (I18n.LangInfo info : langs) {
                String sub = info.englishName.equals(info.nativeName)
                    ? info.tag
                    : (info.englishName + " \u00b7 " + info.tag);
                card.option(info.nativeName, sub, info.tag.equalsIgnoreCase(cfg),
                    () -> applyAppLang(info.tag, info.nativeName));
            }
        }).footer(I18n.t(S.setsec_app_lang_footer));
    }

    private void applyAppLang(String tag, String displayLabel) {
        Activity act = host.activity();
        String prevCfg = PrefsStore.getAppLang(act);
        if (prevCfg.equalsIgnoreCase(I18n.normalizeConfiguredTag(tag))) return;
        I18nAndroid.setAppLang(act, tag);
        host.syncI18n();
        Toast.makeText(act, I18n.t(S.setsec_app_lang_switched, displayLabel), Toast.LENGTH_SHORT).show();
        host.render();
    }

    /* ======================== UPDATE SETTINGS ======================== */

    private void renderUpdates(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.setsec_upd_title));
        host.page().setSubtitle(I18n.t(S.setsec_upd_sub));

        boolean autoEnabled = PrefsStore.isAutoCheckUpdatesEnabled(act);
        boolean wifiOnly = PrefsStore.isUpdatesWifiOnly(act);
        long lastCheckMs = PrefsStore.getLastUpdateCheckMs(act);
        UpdateHubStore.HubSnapshot snap = UpdateHubStore.getCachedSnapshot();
        int updCnt = snap != null ? snap.summary.actionableUpdateCount : 0;

        form.section(I18n.t(S.setsec_upd_sec_auto), 6, card -> {
            card.toggle(I18n.t(S.setsec_upd_auto_title), I18n.t(S.setsec_upd_auto_sub), autoEnabled, on -> {
                PrefsStore.setAutoCheckUpdatesEnabled(act, on);
                host.render();
            });
            if (autoEnabled) {
                card.toggle(I18n.t(S.setsec_upd_wifi_title), I18n.t(S.setsec_upd_wifi_sub), wifiOnly,
                    on -> PrefsStore.setUpdatesWifiOnly(act, on));
            }
        });

        String lastSub = lastCheckMs > 0L
            ? SettingsSectionActivity.formatShortTimestamp(lastCheckMs)
            : I18n.t(S.setsec_upd_last_never);
        String statusVal = updCnt > 0
            ? I18n.p(S.main_set_components_upd_short_one, S.main_set_components_upd_short_other, updCnt)
            : I18n.t(S.main_set_components_up_to_date);

        form.section(I18n.t(S.setsec_upd_sec_actions), card -> card
            .info(I18n.t(S.setsec_upd_last_checked), lastSub,
                UiKit.text(act, statusVal, 13.5f, updCnt > 0 ? p.accentText : p.textSecondary, UiKit.SANS_MED))
            .action(I18n.t(S.setsec_upd_check_now_title), I18n.t(S.setsec_upd_check_now_sub), false,
                () -> ComponentsActivity.runCheckAllUpdates(act, p, report -> {
                    if (host.isAlive()) host.render();
                }))
            .nav(I18n.t(S.main_set_components), I18n.t(S.main_set_components_sub),
                updCnt > 0
                    ? I18n.p(S.main_set_components_upd_short_one, S.main_set_components_upd_short_other, updCnt)
                    : null,
                () -> act.startActivity(ComponentsActivity.intent(act))));

        Map<String, String> skipped = PrefsStore.getSkippedUpdateVersions(act);
        if (!skipped.isEmpty()) {
            form.section(I18n.t(S.setsec_upd_sec_skipped), card -> card
                .action(I18n.t(S.setsec_upd_clear_skip_title, skipped.size()),
                    I18n.t(S.setsec_upd_clear_skip_sub), false, () -> {
                        PrefsStore.setSkippedUpdateVersions(act, Collections.emptyMap());
                        UpdateHubStore.refreshSnapshotAsync(act);
                        Toast.makeText(act, I18n.t(S.setsec_upd_clear_skip_toast), Toast.LENGTH_SHORT).show();
                        host.render();
                    }));
        }

        form.footer(I18n.t(S.setsec_upd_footer));
    }

    /* ======================== ABOUT & SPONSOR ======================== */

    private void renderAbout(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_about));
        host.page().setSubtitle(I18n.t(S.setsec_about_sub, host.versionName(), act.getPackageName()));

        StructUtsname uts = Os.uname();
        UpdateHubStore.HubSnapshot snap = UpdateHubStore.getCachedSnapshot();
        ComponentHubLogic.ComponentStatus selfSt = snap != null
            ? snap.byId(UpdateManifestLogic.ID_ORONIX) : null;
        boolean selfUpdAvail = selfSt != null
            && selfSt.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
            && !selfSt.availableVersion.isEmpty();
        String updSub = selfUpdAvail
            ? I18n.t(S.setsec_about_update_avail,
                ComponentsActivity.formatVerTag(selfSt.availableVersion, UpdateManifestLogic.ID_ORONIX))
            : I18n.t(S.setsec_about_update_ok);
        String updRight = selfUpdAvail
            ? I18n.t(S.setsec_comp_pill_update)
            : ("v" + host.versionName());

        form.section(I18n.t(S.setsec_about_sec_links), card -> {
            card.nav(I18n.t(S.setsec_about_update_title), updSub, updRight,
                () -> act.startActivity(ComponentsActivity.intent(act)));
            addLinkRow(card, I18n.t(S.setsec_about_tg), URL_TELEGRAM);
            addLinkRow(card, I18n.t(S.setsec_about_gh), URL_GITHUB);
        }).section(I18n.t(S.setsec_about_sec_support), card -> card.nav(
            I18n.t(S.setsec_about_sponsor), I18n.t(S.setsec_about_sponsor_sub),
            () -> act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_SPONSOR))
        )).section(I18n.t(S.setsec_about_sec_env), card -> card
            .info(I18n.t(S.main_set_gfx_runtime), WaylandServer.gpuStatusLabel(act),
                UiKit.text(act, "Janux", 13.5f, p.textSecondary, UiKit.SANS_MED))
            .info(I18n.t(S.main_set_host_kernel),
                uts.release + " \u00b7 " + uts.machine + " \u00b7 API " + Build.VERSION.SDK_INT,
                UiKit.text(act, uts.sysname, 13.5f, p.textSecondary, UiKit.SANS_MED))
            .info(I18n.t(S.setsec_about_pid), "PID " + Process.myPid(),
                UiKit.text(act, "v" + host.versionName(), 13.5f, p.textSecondary, UiKit.SANS_MED))
        ).footer(I18n.t(S.setsec_about_copy_note));
    }

    private void renderSponsor(FormBuilder form) {
        Activity act = host.activity();
        host.page().setTitle(I18n.t(S.setsec_about_sponsor));
        host.page().setSubtitle(I18n.t(S.setsec_sponsor_sub));

        form.section(I18n.t(S.setsec_sponsor_afdian_sec),
            card -> addLinkRow(card, I18n.t(S.setsec_sponsor_afdian_home), URL_AFDIAN));

        form.header(I18n.t(S.setsec_sponsor_qr_sec));
        LinearLayout qrRow = new LinearLayout(act);
        qrRow.setOrientation(LinearLayout.HORIZONTAL);
        qrRow.setBaselineAligned(false);
        LinearLayout wechatCard = buildQrCard(I18n.t(S.setsec_sponsor_wechat), R.drawable.qr_wechat, null);
        LinearLayout alipayCard = buildQrCard(I18n.t(S.setsec_sponsor_alipay), R.drawable.qr_alipay, URL_ALIPAY_QR);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(host.dpPx(12));
        qrRow.addView(wechatCard, lp1);
        qrRow.addView(alipayCard, lp2);
        form.addView(qrRow, 0)
            .footer(I18n.t(S.setsec_sponsor_footer));
    }

    private void addLinkRow(FormBuilder.CardBuilder card, String title, String url) {
        card.nav(title, url, () -> openExternalUrl(url))
            .onLastLongClick(() -> copyLink(title, url));
    }

    private LinearLayout buildQrCard(String label, int drawableRes, String directUrl) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(UiKit.rippleRound(act, p.surface, p.surfacePressed, 20f));
        card.setPadding(host.dpPx(14), host.dpPx(16), host.dpPx(14), host.dpPx(14));
        card.setClickable(true);
        card.setFocusable(true);

        /* Pure white quiet-zone pad keeps vector QR codes reliably scannable in dark mode. */
        LinearLayout pad = new LinearLayout(act);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(act, Color.WHITE, 14f));
        pad.setPadding(host.dpPx(10), host.dpPx(10), host.dpPx(10), host.dpPx(10));
        ImageView iv = new ImageView(act);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int colW = Math.min(host.dpPx(660), act.getResources().getDisplayMetrics().widthPixels) - host.dpPx(32);
        int qrPx = Math.min(host.dpPx(160), Math.max(host.dpPx(96), (colW - host.dpPx(12)) / 2 - host.dpPx(48)));
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        card.addView(pad, UiKit.lpWrap(act, 0, 0, 0, 0));

        TextView titleTv = UiKit.text(act, label, 15f, p.textPrimary, UiKit.SANS_MED);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, host.dpPx(10), 0, 0);
        card.addView(titleTv, UiKit.lpWrap(act, 0, 0, 0, 0));

        TextView hintTv = UiKit.text(act, I18n.t(S.setsec_sponsor_tap_qr), 11.5f, p.textTertiary, UiKit.SANS);
        hintTv.setGravity(Gravity.CENTER);
        hintTv.setPadding(0, host.dpPx(2), 0, 0);
        card.addView(hintTv, UiKit.lpWrap(act, 0, 0, 0, 0));

        card.setOnClickListener(v -> showEnlargedQr(label, drawableRes, directUrl));
        return card;
    }

    private void showEnlargedQr(String label, int drawableRes, String directUrl) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout pad = new LinearLayout(act);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(UiKit.roundRect(act, Color.WHITE, 16f));
        pad.setPadding(host.dpPx(14), host.dpPx(14), host.dpPx(14), host.dpPx(14));
        ImageView iv = new ImageView(act);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int qrPx = host.dpPx(236);
        pad.addView(iv, new LinearLayout.LayoutParams(qrPx, qrPx));
        body.addView(pad, UiKit.lpWrap(act, 0, 4, 0, 0));

        TextView note = UiKit.text(act,
            directUrl != null ? I18n.t(S.setsec_sponsor_alipay_note) : I18n.t(S.setsec_sponsor_wechat_note),
            12.5f, p.textSecondary, UiKit.SANS);
        note.setGravity(Gravity.CENTER);
        note.setPadding(host.dpPx(4), host.dpPx(12), host.dpPx(4), 0);
        body.addView(note);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, label, body);
        if (directUrl != null) {
            sd.addPrimaryAction(p, I18n.t(S.setsec_sponsor_open_alipay), () -> {
                sd.dismiss();
                openExternalUrl(directUrl);
            });
        }
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.show();
    }

    private void openExternalUrl(String url) {
        Activity act = host.activity();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable e) {
            copyLink(I18n.t(S.setsec_link_label), url);
            Toast.makeText(act, I18n.t(S.setsec_link_no_app), Toast.LENGTH_LONG).show();
        }
    }

    private void copyLink(String label, String url) {
        Activity act = host.activity();
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, url));
            Toast.makeText(act, I18n.t(S.setsec_link_copied, label), Toast.LENGTH_SHORT).show();
        }
    }
}
