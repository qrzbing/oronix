package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.os.Environment;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.display.AudioOutputController;
import today.honkai.oronix.display.AudioOutputLogic;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.ReliabilityUi;
import today.honkai.oronix.store.NixGcHelper;

/**
 * System & runtime settings sections: Bind Mounts, Storage & Cache, Audio Output, and Reliability.
 */
final class SettingsSystemSection implements SettingsSectionActivity.SectionController {
    private static final int REQ_STORAGE = 310;
    private static final long AUDIO_POLL_INTERVAL_MS = 1500L;

    private final SettingsSectionActivity.Host host;

    private boolean bindsRawMode;
    private String bindsRawDraft = "";
    private String bindHostDraft = "";
    private String bindGuestDraft = "";
    private boolean pendingStorageCheck;
    private boolean lastStorageGranted;
    private boolean calculatingNix;

    private boolean audioPollActive;
    private String lastAudioRenderSig;
    private final Runnable audioPollTick = new Runnable() {
        @Override public void run() {
            if (!audioPollActive || !host.isAlive()) {
                audioPollActive = false;
                return;
            }
            AudioOutputController.getInstance().refreshNow(host.activity());
            if (audioPollActive && host.isAlive()) {
                host.uiHandler().postDelayed(this, AUDIO_POLL_INTERVAL_MS);
            }
        }
    };
    private final AudioOutputController.AudioOutputListener audioOutputListener = this::renderAudioSectionIfChanged;

    SettingsSystemSection(SettingsSectionActivity.Host host) {
        this.host = host;
    }

    @Override
    public void onCreate(String section) {
        Activity act = host.activity();
        lastStorageGranted = SystemSettingsIntents.hasAllFilesAccess(act);
        if (SettingsSectionActivity.SECTION_AUDIO_OUTPUT.equals(section)) {
            AudioOutputController.getInstance().refreshNow(act);
        }
    }

    @Override
    public void onResume(String section) {
        Activity act = host.activity();
        if (pendingStorageCheck) {
            pendingStorageCheck = false;
            if (SystemSettingsIntents.hasAllFilesAccess(act)) {
                String msg = LinuxService.runningCount() > 0
                    ? I18n.t(S.main_storage_granted_restart)
                    : I18n.t(S.main_storage_granted);
                Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
            }
        }
        boolean grantedNow = SystemSettingsIntents.hasAllFilesAccess(act);
        if (SettingsSectionActivity.SECTION_BINDS.equals(section) && grantedNow != lastStorageGranted) {
            lastStorageGranted = grantedNow;
            host.render();
        } else if (SettingsSectionActivity.SECTION_STORAGE.equals(section)
                || SettingsSectionActivity.SECTION_RELIABILITY.equals(section)) {
            host.render();
        } else if (SettingsSectionActivity.SECTION_AUDIO_OUTPUT.equals(section)) {
            AudioOutputController.getInstance().addListener(act, audioOutputListener);
            startAudioPoll();
            renderAudioSectionIfChanged();
        }
    }

    @Override
    public void onPause(String section) {
        stopAudioPoll();
        AudioOutputController.getInstance().removeListener(audioOutputListener);
    }

    @Override
    public void onDestroy(String section) {
        stopAudioPoll();
        AudioOutputController.getInstance().removeListener(audioOutputListener);
    }

    @Override
    public void onRequestPermissionsResult(String section, int req, String[] perms, int[] grants) {
        Activity act = host.activity();
        if (req == REQ_STORAGE) {
            if (pendingStorageCheck) {
                pendingStorageCheck = false;
                Toast.makeText(act,
                    SystemSettingsIntents.hasAllFilesAccess(act)
                        ? I18n.t(S.main_storage_granted_legacy)
                        : I18n.t(S.main_storage_denied_legacy),
                    Toast.LENGTH_LONG).show();
            }
            lastStorageGranted = SystemSettingsIntents.hasAllFilesAccess(act);
            if (SettingsSectionActivity.SECTION_BINDS.equals(section)) host.render();
        }
    }

    @Override
    public void render(String section, FormBuilder form) {
        switch (section) {
            case SettingsSectionActivity.SECTION_BINDS:
                renderBinds(form);
                break;
            case SettingsSectionActivity.SECTION_STORAGE:
                renderStorage(form);
                break;
            case SettingsSectionActivity.SECTION_AUDIO_OUTPUT:
                renderAudioOutput(form);
                break;
            case SettingsSectionActivity.SECTION_RELIABILITY:
                ReliabilityUi.renderReliabilitySection(host.activity(), host.palette(), host.page(), host::render);
                break;
            default:
                break;
        }
    }

    /* ======================== BIND MOUNTS ======================== */

    private Instance currentInstance() {
        String id = host.instanceId();
        return (id != null && !id.isEmpty()) ? InstanceStore.find(host.activity(), id) : null;
    }

    private String readEffectiveBindsRaw() {
        Instance inst = currentInstance();
        if (inst != null && inst.binds != null) return inst.binds;
        return PrefsStore.getBindsRaw(host.activity());
    }

    private void persistBindsRaw(String raw, boolean resetToInheritForInstance) {
        Activity act = host.activity();
        Instance inst = currentInstance();
        if (inst != null) {
            inst.binds = resetToInheritForInstance ? null : raw;
            InstanceStore.save(act);
            Context app = act.getApplicationContext();
            AsyncActionRunner.runBackground(() -> FlakeAssetSync.syncRuntimeConfig(app, inst));
        } else {
            PrefsStore.setBindsRaw(act, raw);
            host.syncAllAsync();
        }
    }

    private void renderBinds(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        String instId = host.instanceId();
        Instance inst = currentInstance();
        if (instId != null && !instId.isEmpty() && inst == null) {
            act.finish();
            return;
        }
        host.page().setTitle(inst != null ? I18n.t(S.setsec_binds_inst_title) : I18n.t(S.main_set_binds));
        host.page().setSubtitle(inst != null
            ? I18n.t(S.setsec_binds_inst_sub, inst.name)
            : I18n.t(S.setsec_binds_global_sub));

        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        String effectiveRaw = readEffectiveBindsRaw();
        String[] parsed = PrefsStore.parseBinds(effectiveRaw);
        boolean granted = SystemSettingsIntents.hasAllFilesAccess(act);
        boolean usesExt = GuestConfigLogic.usesExternalStorageBind(parsed, extRoot);

        if (!granted && usesExt) {
            form.addView(GuideBanners.storagePermissionCard(act, p,
                I18n.t(S.main_storage_guide_title), I18n.t(S.setsec_binds_perm_msg), true,
                () -> {
                    pendingStorageCheck = true;
                    SystemSettingsIntents.openAllFilesAccessSettings(act, REQ_STORAGE);
                }, null), 6, 6);
        }

        if (inst != null && inst.binds == null && !bindsRawMode) {
            form.banner(I18n.t(S.setsec_binds_inherit_banner), p.accentSoft, p.accentText, 6, 4);
        }

        if (bindsRawMode) {
            renderBindsRawEditor(form, inst);
            return;
        }

        List<GuestConfigLogic.BindEntry> entries = GuestConfigLogic.parseBindEntries(effectiveRaw);
        String listHeader = entries.isEmpty()
            ? I18n.t(S.setsec_binds_sec_list)
            : I18n.t(S.setsec_binds_sec_list_count, entries.size());
        form.section(listHeader, card -> {
            if (entries.isEmpty()) {
                card.info(I18n.t(S.setsec_binds_empty_title), I18n.t(S.setsec_binds_empty_sub));
                return;
            }
            for (int i = 0; i < entries.size(); i++) {
                final int idx = i;
                GuestConfigLogic.BindEntry e = entries.get(i);
                String pair = e.host + ":" + e.guest;
                String sub = null;
                if (!granted && GuestConfigLogic.usesExternalStorageBind(new String[]{ pair }, extRoot)) {
                    sub = I18n.t(S.setsec_binds_ext_need_perm);
                } else if (PrefsStore.DEFAULT_FONTS_BIND.equals(pair)) {
                    sub = I18n.t(S.setsec_binds_fonts_rec);
                }
                ImageView rm = UiKit.iconButton(act, p, R.drawable.ic_close, p.textSecondary,
                    I18n.t(S.setsec_binds_delete_cd));
                rm.setLayoutParams(new LinearLayout.LayoutParams(host.dpPx(36), host.dpPx(36)));
                rm.setPadding(host.dpPx(8), host.dpPx(8), host.dpPx(8), host.dpPx(8));
                rm.setOnClickListener(v -> {
                    entries.remove(idx);
                    String next = GuestConfigLogic.formatBindEntries(entries);
                    if (inst != null && next.isEmpty()) next = "# none";
                    persistBindsRaw(next, false);
                    host.render();
                });
                card.info(e.host + "  \u2192  " + e.guest, sub, rm).lastRow().setTitleSizeSp(14f);
            }
        });

        /* Quick presets */
        form.header(I18n.t(S.setsec_binds_sec_presets));
        HorizontalScrollView presetScroll = new HorizontalScrollView(act);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(act);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(host.dpPx(2), host.dpPx(2), host.dpPx(2), host.dpPx(2));
        String[][] presets = {
            { I18n.t(S.setsec_binds_preset_sdcard), extRoot, "/mnt/sdcard" },
            { "Downloads \u2192 /mnt/downloads", extRoot + "/Download", "/mnt/downloads" },
            { I18n.t(S.setsec_binds_preset_fonts), "/system/fonts", "/usr/share/fonts/android" }
        };
        for (int i = 0; i < presets.length; i++) {
            String label = presets[i][0];
            String hostPath = presets[i][1];
            String guestPath = presets[i][2];
            boolean exists = GuestConfigLogic.containsBind(entries, hostPath, guestPath);
            LinearLayout chip = UiKit.tonalButton(act, label, exists ? R.drawable.ic_check : R.drawable.ic_add,
                exists ? p.surfaceMuted : p.accentSoft,
                exists ? p.textTertiary : p.accentText,
                exists ? p.surfacePressed : p.accentPressed);
            chip.setOnClickListener(v -> {
                if (exists) {
                    Toast.makeText(act, I18n.t(S.setsec_binds_exists_toast), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (entries.size() >= GuestConfigLogic.MAX_USER_BINDS) {
                    Toast.makeText(act, I18n.t(S.setsec_binds_max_toast, GuestConfigLogic.MAX_USER_BINDS),
                        Toast.LENGTH_SHORT).show();
                    return;
                }
                entries.add(new GuestConfigLogic.BindEntry(hostPath, guestPath));
                persistBindsRaw(GuestConfigLogic.formatBindEntries(entries), false);
                Toast.makeText(act, I18n.t(S.setsec_binds_added_guest, guestPath), Toast.LENGTH_SHORT).show();
                host.render();
            });
            presetRow.addView(chip, UiKit.lpWrap(act, i > 0 ? 8 : 0, 0, 0, 0));
        }
        presetScroll.addView(presetRow);
        form.addView(presetScroll, 0);

        /* Manual add form */
        form.header(I18n.t(S.setsec_binds_sec_manual))
            .surfaceCard(0, addCard -> {
                UiKit.InputField hostField = UiKit.inputField(act, p, I18n.t(S.setsec_binds_host_label),
                    extRoot + "/Documents", bindHostDraft, false);
                hostField.setMonospace();
                hostField.onTextChanged(v -> bindHostDraft = v);
                addCard.addView(hostField.root, UiKit.lpMatchWrap(act, 0, 0));

                UiKit.InputField guestField = UiKit.inputField(act, p, I18n.t(S.setsec_binds_guest_label),
                    "/mnt/documents", bindGuestDraft, false);
                guestField.setMonospace();
                guestField.onTextChanged(v -> bindGuestDraft = v);
                addCard.addView(guestField.root, UiKit.lpMatchWrap(act, 12, 0));

                LinearLayout addBtn = UiKit.tonalButton(act, I18n.t(S.setsec_binds_add_btn), R.drawable.ic_add,
                    p.accentSoft, p.accentText, p.accentPressed);
                addBtn.setOnClickListener(v -> {
                    String hPath = hostField.getTrimmed();
                    String gPath = guestField.getTrimmed();
                    GuestConfigLogic.BindValidationError err = GuestConfigLogic.validateBindPairDetailed(hPath, gPath);
                    if (err != null) {
                        if (err.hostField) hostField.setError(err.message);
                        else guestField.setError(err.message);
                        return;
                    }
                    if (GuestConfigLogic.containsBind(entries, hPath, gPath)) {
                        guestField.setError(I18n.t(S.setsec_binds_dup_err));
                        return;
                    }
                    if (entries.size() >= GuestConfigLogic.MAX_USER_BINDS) {
                        guestField.setError(I18n.t(S.setsec_binds_max_toast, GuestConfigLogic.MAX_USER_BINDS));
                        return;
                    }
                    entries.add(new GuestConfigLogic.BindEntry(hPath, gPath));
                    bindHostDraft = "";
                    bindGuestDraft = "";
                    persistBindsRaw(GuestConfigLogic.formatBindEntries(entries), false);
                    Toast.makeText(act, I18n.t(S.setsec_binds_added_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                });
                addCard.addView(addBtn, UiKit.lpWrap(act, 0, 14, 0, 0));
            });

        /* Utility row: Raw text & Reset default */
        LinearLayout utilRow = UiKit.buttonRow(act);
        LinearLayout rawBtn = UiKit.tonalButton(act, I18n.t(S.setsec_binds_raw_btn), 0,
            p.surface, p.textPrimary, p.surfacePressed);
        rawBtn.setOnClickListener(v -> {
            bindsRawDraft = inst != null ? (inst.binds != null ? inst.binds : "") : PrefsStore.getBindsRaw(act);
            bindsRawMode = true;
            host.render();
        });
        LinearLayout resetBtn = UiKit.tonalButton(act,
            inst != null ? I18n.t(S.setsec_binds_reset_global) : I18n.t(S.common_reset_default),
            0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
        resetBtn.setOnClickListener(v -> {
            if (inst != null) {
                persistBindsRaw(null, true);
                Toast.makeText(act, I18n.t(S.setsec_binds_reset_global_toast), Toast.LENGTH_SHORT).show();
            } else {
                persistBindsRaw(PrefsStore.defaultBinds(), false);
                Toast.makeText(act, I18n.t(S.setsec_binds_reset_def_toast), Toast.LENGTH_SHORT).show();
            }
            host.render();
        });
        utilRow.addView(rawBtn);
        utilRow.addView(resetBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        form.addView(utilRow, 16)
            .footer(I18n.t(S.setsec_binds_footer, GuestConfigLogic.MAX_USER_BINDS));
    }

    private void renderBindsRawEditor(FormBuilder form, Instance inst) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        form.header(I18n.t(S.setsec_binds_raw_btn))
            .surfaceCard(0, rawCard -> {
                String label = inst != null
                    ? I18n.t(S.setsec_binds_raw_label_inst)
                    : I18n.t(S.setsec_binds_raw_label_global);
                UiKit.InputField rawField = UiKit.inputField(act, p, label, PrefsStore.defaultBinds(), bindsRawDraft, true);
                rawField.setMonospace();
                rawField.edit.setMinLines(5);
                rawField.onTextChanged(v -> bindsRawDraft = v);
                rawCard.addView(rawField.root, UiKit.lpMatchWrap(act, 0, 0));

                LinearLayout btns = UiKit.buttonRow(act);
                LinearLayout saveBtn = UiKit.tonalButton(act, I18n.t(S.common_save), 0,
                    p.accentSoft, p.accentText, p.accentPressed);
                saveBtn.setOnClickListener(v -> {
                    String raw = rawField.getText();
                    bindsRawDraft = raw;
                    if (inst != null && raw.trim().isEmpty()) persistBindsRaw(null, true);
                    else persistBindsRaw(raw, false);
                    bindsRawMode = false;
                    Toast.makeText(act, I18n.t(S.setsec_binds_saved_toast), Toast.LENGTH_SHORT).show();
                    host.render();
                });
                LinearLayout backListBtn = UiKit.tonalButton(act, I18n.t(S.setsec_binds_list_view), 0,
                    p.surfaceMuted, p.textPrimary, p.surfacePressed);
                backListBtn.setOnClickListener(v -> {
                    bindsRawMode = false;
                    host.render();
                });
                LinearLayout resetBtn = UiKit.tonalButton(act,
                    inst != null ? I18n.t(S.common_follow_global) : I18n.t(S.common_reset_default),
                    0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
                resetBtn.setOnClickListener(v -> {
                    String def = inst != null ? "" : PrefsStore.defaultBinds();
                    bindsRawDraft = def;
                    rawField.setText(def);
                });
                btns.addView(saveBtn);
                btns.addView(backListBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                btns.addView(resetBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
                rawCard.addView(btns, UiKit.lpMatchWrap(act, 12, 0));
            });
    }

    /* ======================== STORAGE & CACHE ======================== */

    private void renderStorage(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_storage));
        host.page().setSubtitle(I18n.t(S.setsec_stor_sub));

        boolean bsCached = InstanceProvisioner.isBootstrapCached(act);
        File bsFile = InstanceProvisioner.cachedBootstrapTar(act);
        File nixDir = SharedNixStore.sharedNixDir(act);

        String bsSub = bsCached
            ? I18n.t(S.setsec_stor_bs_size, InstanceStore.formatBytes(bsFile.length()), bsFile.getName())
            : I18n.t(S.setsec_stor_bs_none);
        LinearLayout bsPill = UiKit.pill(act, bsCached ? I18n.t(S.setsec_stor_cached) : I18n.t(S.setsec_stor_uncached),
            bsCached ? p.greenPill : p.surfaceMuted,
            bsCached ? p.greenPillText : p.textSecondary, 0, 24, 11.5f, 999f);

        long cachedNixBytes = SharedNixStore.getCachedSharedNixSize();
        String nixSub = nixDir.getAbsolutePath() + "\n" + (calculatingNix
            ? I18n.t(S.setsec_stor_calc_running)
            : (cachedNixBytes >= 0
                ? I18n.t(S.setsec_stor_calc_cur, InstanceStore.formatBytes(cachedNixBytes))
                : I18n.t(S.setsec_stor_calc_hint)));
        LinearLayout calcBtn = UiKit.compactTonalButton(act,
            calculatingNix ? I18n.t(S.setsec_stor_calc_btn_busy) : I18n.t(S.setsec_stor_calc_btn),
            0, calculatingNix ? p.surfaceMuted : p.accentSoft,
            calculatingNix ? p.textTertiary : p.accentText,
            calculatingNix ? p.surfacePressed : p.accentPressed);
        calcBtn.setEnabled(!calculatingNix);
        calcBtn.setOnClickListener(v -> calculateStorageSizesAsync());

        form.card(6, card -> card
            .info(I18n.t(S.setsec_stor_bs_title), bsSub, bsPill)
            .info(I18n.t(S.setsec_stor_nix_title), nixSub, calcBtn));

        /* Per-instance private storage */
        List<Instance> instances = InstanceStore.list(act);
        LinearLayout privHdrRow = new LinearLayout(act);
        privHdrRow.setOrientation(LinearLayout.HORIZONTAL);
        privHdrRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView privHdr = UiKit.text(act, I18n.t(S.inst_stor_private_sec), 13f, p.textSecondary, UiKit.SANS_MED);
        privHdrRow.addView(privHdr, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (!instances.isEmpty()) {
            TextView recalcLink = UiKit.text(act,
                calculatingNix ? I18n.t(S.setsec_stor_calc_btn_busy) : I18n.t(S.setsec_stor_calc_btn),
                12.5f, calculatingNix ? p.textTertiary : p.accentText, UiKit.SANS_MED);
            recalcLink.setBackground(UiKit.rippleRound(act, Color.TRANSPARENT, p.surfacePressed, 8f));
            recalcLink.setPadding(host.dpPx(8), host.dpPx(4), host.dpPx(8), host.dpPx(4));
            if (!calculatingNix) {
                recalcLink.setOnClickListener(v -> calculateStorageSizesAsync());
            } else {
                recalcLink.setEnabled(false);
                recalcLink.setClickable(false);
                recalcLink.setFocusable(false);
            }
            privHdrRow.addView(recalcLink);
        }
        privHdrRow.setPadding(host.dpPx(4), 0, host.dpPx(2), 0);
        form.addView(privHdrRow, 18, 8);

        form.card(0, card -> {
            if (instances.isEmpty()) {
                card.info(I18n.t(S.inst_stor_private_empty), I18n.t(S.inst_stor_private_empty_sub));
                return;
            }
            for (Instance inst : instances) {
                boolean hasSize = inst.cachedSizeBytes >= 0 && !calculatingNix;
                String sizeText = calculatingNix
                    ? I18n.t(S.setsec_stor_calc_btn_busy)
                    : (inst.cachedSizeBytes >= 0
                        ? InstanceStore.formatBytes(inst.cachedSizeBytes)
                        : I18n.t(S.inst_stor_not_calculated));
                TextView sizeTv = UiKit.text(act, sizeText, 13.5f,
                    hasSize ? p.textPrimary : p.textTertiary,
                    hasSize ? UiKit.SANS_MED : UiKit.SANS);
                card.info(inst.name, inst.id + " · " + inst.effectiveHome(), sizeTv);
            }
        });
        TextView privNote = UiKit.text(act, I18n.t(S.inst_stor_private_note), 12f, p.textTertiary, UiKit.SANS);
        privNote.setLineSpacing(host.dpPx(2.5f), 1f);
        privNote.setPadding(host.dpPx(4), host.dpPx(8), host.dpPx(4), 0);
        form.addView(privNote, 0);

        form.section(I18n.t(S.setsec_stor_sec_ops), card -> {
            card.nav(
                bsCached ? I18n.t(S.setsec_stor_bs_redl) : I18n.t(S.setsec_stor_bs_dl),
                I18n.t(S.setsec_stor_bs_dl_sub, PrefsStore.mirrorLabel(act)),
                this::downloadBootstrapCache);
            if (bsCached) {
                card.action(I18n.t(S.setsec_stor_bs_del),
                    I18n.t(S.setsec_stor_bs_del_sub, InstanceStore.formatBytes(bsFile.length())),
                    true,
                    () -> UiKit.styledConfirmDialog(act, p, I18n.t(S.setsec_stor_bs_del_title),
                        I18n.t(S.setsec_stor_bs_del_msg, bsFile.getName(), InstanceStore.formatBytes(bsFile.length())),
                        I18n.t(S.common_delete), true, () -> {
                            InstanceProvisioner.deleteBootstrapCache(act);
                            Toast.makeText(act, I18n.t(S.setsec_stor_bs_del_toast), Toast.LENGTH_SHORT).show();
                            host.render();
                        }));
            }
            card.action(I18n.t(S.setsec_stor_gc_title), I18n.t(S.setsec_stor_gc_sub), true,
                () -> NixGcHelper.confirmAndRunGc(act, p, host::render));
        });

        form.footer(I18n.t(S.setsec_stor_footer));
    }

    private void calculateStorageSizesAsync() {
        if (calculatingNix) return;
        calculatingNix = true;
        host.render();
        Activity act = host.activity();
        Context app = act.getApplicationContext();
        AsyncActionRunner.runAsync(act,
            () -> {
                long nixBytes = SharedNixStore.sharedNixSizeBytes(app);
                SharedNixStore.setCachedSharedNixSize(nixBytes);
                List<Instance> snapshot = InstanceStore.list(app);
                for (Instance snap : snapshot) {
                    if (snap == null || snap.id == null || snap.id.isEmpty()) continue;
                    File rf = snap.rootfsDir();
                    long sz = rf.isDirectory() ? PosixFs.dirSizeNoFollow(rf) : 0L;
                    Instance live = InstanceStore.find(app, snap.id);
                    if (live != null) {
                        live.cachedSizeBytes = Math.max(0L, sz);
                        InstanceStore.save(app, live);
                    }
                }
                return nixBytes;
            },
            bytes -> {
                calculatingNix = false;
                host.render();
            },
            err -> {
                calculatingNix = false;
                host.render();
            });
    }

    private void downloadBootstrapCache() {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_stor_dl_title),
            I18n.t(S.common_preparing), false, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> {
                InstanceProvisioner.ensureBootstrapTar(app, true, progress);
                progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
            },
            () -> {
                Toast.makeText(act, I18n.t(S.setsec_stor_bs_updated), Toast.LENGTH_SHORT).show();
                host.render();
            },
            null,
            e -> {
                host.render();
                AsyncActionRunner.showError(act, p, I18n.t(S.setsec_op_failed), e);
            });
    }

    /* ======================== AUDIO OUTPUT ======================== */

    private void startAudioPoll() {
        if (audioPollActive) return;
        audioPollActive = true;
        host.uiHandler().removeCallbacks(audioPollTick);
        host.uiHandler().postDelayed(audioPollTick, AUDIO_POLL_INTERVAL_MS);
    }

    private void stopAudioPoll() {
        audioPollActive = false;
        host.uiHandler().removeCallbacks(audioPollTick);
    }

    private String computeAudioRenderSignature() {
        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean pulseRunning = PulseServer.isRunning();
        boolean hasActive = res != null && res.hasActiveStreams;
        boolean isOverridden = res != null && res.routeOverridden;
        int status = res != null ? res.status : AudioOutputLogic.STATUS_AUTO;
        int matchedId = (res != null && res.matchedDevice != null) ? res.matchedDevice.id : 0;
        int actualId = (res != null && res.actualDevice != null) ? res.actualDevice.id : 0;
        String actualLabel = aoc.currentActualRouteLabel();
        StringBuilder sb = new StringBuilder(128);
        sb.append(pulseRunning ? '1' : '0')
            .append('|').append(hasActive ? '1' : '0')
            .append('|').append(isOverridden ? '1' : '0')
            .append('|').append(status)
            .append('|').append(matchedId)
            .append('|').append(actualId)
            .append('|').append(actualLabel)
            .append('|').append(pref != null ? pref.mode : "")
            .append('|').append(pref != null ? pref.deviceKey : "")
            .append('|').append(pref != null ? pref.deviceType : 0)
            .append('|').append(pref != null ? pref.deviceLabel : "");
        if (devices != null) {
            sb.append('|').append(devices.size());
            for (AudioOutputLogic.DeviceSpec d : devices) {
                sb.append(';').append(d.id)
                    .append(',').append(d.type)
                    .append(',').append(AudioOutputController.devicePrimaryLabel(d))
                    .append(',').append(AudioOutputController.deviceSubtitle(d));
            }
        }
        return sb.toString();
    }

    private void renderAudioSectionIfChanged() {
        if (!host.isAlive()) return;
        String sig = computeAudioRenderSignature();
        if (!sig.equals(lastAudioRenderSig)) {
            host.render();
        }
    }

    private void renderAudioOutput(FormBuilder form) {
        Activity act = host.activity();
        UiKit.Palette p = host.palette();
        host.page().setTitle(I18n.t(S.main_set_audio_output));
        host.page().setSubtitle(I18n.t(S.setsec_audio_sub));
        lastAudioRenderSig = computeAudioRenderSignature();

        AudioOutputController aoc = AudioOutputController.getInstance();
        AudioOutputLogic.SavedPreference pref = aoc.getSavedPreference();
        AudioOutputLogic.ResolutionResult res = aoc.getResolution();
        List<AudioOutputLogic.DeviceSpec> devices = aoc.getAvailableDevices();
        boolean pulseRunning = PulseServer.isRunning();
        boolean hasActive = res != null && res.hasActiveStreams;
        boolean isOverridden = res != null && res.routeOverridden;
        boolean isOffline = res != null && res.status == AudioOutputLogic.STATUS_FALLBACK_UNPLUGGED;
        String actualLabel = aoc.currentActualRouteLabel();

        /* 1. Live Status Card */
        form.surfaceCard(6, statusCard -> {
            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(UiKit.text(act, I18n.t(S.setsec_audio_status_title), 14.5f, p.textPrimary, UiKit.SANS_BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String statusBadge = hasActive
                ? I18n.t(S.audio_status_playing)
                : (pulseRunning ? I18n.t(S.common_ready) : I18n.t(S.audio_status_idle));
            int statusBg = hasActive ? p.greenPill : (pulseRunning ? p.accentSoft : p.surfaceMuted);
            int statusFg = hasActive ? p.greenPillText : (pulseRunning ? p.accentText : p.textSecondary);
            head.addView(UiKit.pill(act, statusBadge, statusBg, statusFg, 0, 24, 11.5f, 999f));
            statusCard.addView(head);

            StringBuilder bodySb = new StringBuilder();
            if (pref == null || pref.isAuto()) {
                bodySb.append(I18n.t(S.setsec_audio_pref_auto));
            } else if (res != null && res.status == AudioOutputLogic.STATUS_MATCHED && res.matchedDevice != null) {
                bodySb.append(I18n.t(S.setsec_audio_pref_device,
                    AudioOutputController.devicePrimaryLabel(res.matchedDevice)));
            } else {
                bodySb.append(I18n.t(S.setsec_audio_pref_offline,
                    AudioOutputController.savedPreferenceDisplayLabel(pref)));
            }
            if (hasActive) {
                bodySb.append('\n');
                bodySb.append(!actualLabel.isEmpty()
                    ? I18n.t(S.audio_status_playing_on, actualLabel)
                    : I18n.t(S.setsec_audio_playing_system));
            }
            TextView bodyTv = UiKit.text(act, bodySb.toString(), 13f, p.textSecondary, UiKit.SANS);
            bodyTv.setPadding(0, host.dpPx(6), 0, 0);
            statusCard.addView(bodyTv);

            int warnBg = p.dark ? 0xFF3A250B : 0xFFFEF3C7;
            int warnFg = p.dark ? 0xFFFDE68A : 0xFF92400E;
            if (isOverridden) {
                String reqLabel = (res.matchedDevice != null)
                    ? AudioOutputController.devicePrimaryLabel(res.matchedDevice)
                    : AudioOutputController.savedPreferenceDisplayLabel(pref);
                String warnTxt = !actualLabel.isEmpty()
                    ? I18n.t(S.setsec_audio_override_warn, reqLabel, actualLabel)
                    : I18n.t(S.setsec_audio_override_warn_generic, reqLabel);
                statusCard.addView(UiKit.bannerBox(act, warnTxt, warnBg, warnFg), UiKit.lpMatchWrap(act, 10, 0));
            } else if (isOffline) {
                String offTxt = I18n.t(S.setsec_audio_offline_note,
                    AudioOutputController.savedPreferenceDisplayLabel(pref));
                statusCard.addView(UiKit.bannerBox(act, offTxt, warnBg, warnFg), UiKit.lpMatchWrap(act, 10, 0));
            }

            LinearLayout refreshBtn = UiKit.compactTonalButton(act, I18n.t(S.common_refresh), R.drawable.ic_refresh,
                p.surfaceMuted, p.textPrimary, p.surfacePressed);
            refreshBtn.setOnClickListener(v -> {
                aoc.refreshNow(act);
                renderAudioSectionIfChanged();
            });
            statusCard.addView(refreshBtn, UiKit.lpWrap(act, 0, 12, 0, 0));
        });

        /* 2. Output Device Card */
        boolean autoSelected = pref == null || pref.isAuto();
        form.section(I18n.t(S.setsec_audio_sec_devices), card -> {
            card.option(I18n.t(S.audio_auto_title), I18n.t(S.audio_auto_sub), autoSelected, () -> {
                if (!autoSelected) {
                    aoc.selectAuto(act);
                    Toast.makeText(act, I18n.t(S.audio_toast_switched, I18n.t(S.audio_auto_title)),
                        Toast.LENGTH_SHORT).show();
                    renderAudioSectionIfChanged();
                }
            });
            if (devices == null || devices.isEmpty()) {
                card.info(I18n.t(S.setsec_audio_empty_title), I18n.t(S.setsec_audio_empty_sub));
                return;
            }
            for (AudioOutputLogic.DeviceSpec d : devices) {
                final String primary = AudioOutputController.devicePrimaryLabel(d);
                final String catSub = AudioOutputController.deviceSubtitle(d);
                boolean isSelected = !autoSelected && res != null && res.matchedDevice != null
                    && res.matchedDevice.id == d.id;
                boolean isLive = hasActive && res.actualDevice != null && res.actualDevice.id == d.id;
                LinearLayout livePill = isLive
                    ? UiKit.pill(act, I18n.t(S.audio_badge_live), p.greenPill, p.greenPillText, 0, 20, 10.5f, 999f)
                    : null;
                card.option(primary, catSub, isSelected, livePill, () -> {
                    if (!isSelected) {
                        aoc.selectDevice(act, d);
                        Toast.makeText(act, I18n.t(S.audio_toast_switched, primary),
                            Toast.LENGTH_SHORT).show();
                        renderAudioSectionIfChanged();
                    }
                });
            }
        });

        form.footer(I18n.t(S.setsec_audio_footer));
    }
}
