package today.honkai.oronix.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.TurnipActivity;
import today.honkai.oronix.platform.CastWebLogic;
import today.honkai.oronix.platform.CastWebStore;
import today.honkai.oronix.platform.CompanionApkInstaller;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.usb.UsbBridgeLogic;

/**
 * Unified Extensions & Core Components Hub backed by {@link UpdateHubStore}.
 * Presents available/skipped updates, official companion extensions (KeyBridge, Aquicast),
 * core components (GPU drivers, Guest Base runtime, App Compatibility rules, Oronix host app),
 * and a quick link to update policy settings.
 */
public final class ComponentsActivity extends OronixActivity {
    private static final String FALLBACK_RELEASES_ORONIX = "https://github.com/Era-Nova/oronix/releases";
    private static final String FALLBACK_RELEASES_KEYBRIDGE = "https://github.com/Era-Nova/oronix-keyboard/releases";
    private static final String FALLBACK_RELEASES_USBBRIDGE = "https://github.com/Era-Nova/oronix-usbbridge/releases";

    public static Intent intent(Context ctx) {
        return new Intent(ctx, ComponentsActivity.class);
    }

    /** Localized display name for any canonical {@link UpdateManifestLogic} component ID. */
    public static String componentDisplayName(String id) {
        if (id == null) return "";
        switch (id) {
            case UpdateManifestLogic.ID_ORONIX:       return I18n.t(S.setsec_comp_oronix_title);
            case UpdateManifestLogic.ID_KEYBRIDGE:    return I18n.t(S.setsec_comp_kb_title);
            case UpdateManifestLogic.ID_USBBRIDGE:    return I18n.t(S.setsec_comp_usb_title);
            case UpdateManifestLogic.ID_AQUICAST:     return I18n.t(S.setsec_cast_web_title);
            case UpdateManifestLogic.ID_GPU_DRIVER:   return I18n.t(S.main_set_gpu_drivers);
            case UpdateManifestLogic.ID_MANAGED_BASE: return I18n.t(S.setsec_comp_base_title);
            case UpdateManifestLogic.ID_APP_COMPAT:   return I18n.t(S.setsec_comp_compat_title);
            default:                                  return id;
        }
    }

    /** Concise combined Host + Guest GPU summary formatted purely from off-thread {@link UpdateHubStore.HubSnapshot}. */
    public static String gpuRowSummary(UpdateHubStore.HubSnapshot snap) {
        if (snap == null || snap.gpuSummary == null) {
            return "Turnip / PanVK / System Vulkan";
        }
        UpdateHubStore.GpuSummaryInfo g = snap.gpuSummary;
        String hostPart;
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(g.hostGpuMode)) {
            hostPart = I18n.t(S.main_set_gpu_host_off);
        } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(g.hostGpuMode)) {
            hostPart = g.sysVkTripped
                ? I18n.t(S.main_set_gpu_host_tripped)
                : I18n.t(S.main_set_gpu_host_sysvk);
        } else if (g.hostTripped) {
            hostPart = I18n.t(S.main_set_gpu_host_tripped);
        } else if (g.hasHostFile) {
            hostPart = I18n.t(S.main_set_gpu_host_installed);
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(g.hostGpuMode) && g.sysVkEligible) {
            hostPart = g.sysVkTripped
                ? I18n.t(S.main_set_gpu_host_tripped)
                : I18n.t(S.main_set_gpu_host_sysvk);
        } else {
            hostPart = I18n.t(S.main_set_gpu_host_none);
        }

        String guestPart;
        if (g.currentGuestPack != null) {
            String defName = g.currentGuestPack.displayName(null);
            if (g.totalInstanceCount > 0) {
                guestPart = I18n.t(S.turnip_gpu_summary_guest_default_ratio,
                    defName, g.guestTurnipCount, g.totalInstanceCount);
            } else {
                guestPart = I18n.t(S.turnip_gpu_summary_guest_default, defName);
            }
        } else if (g.globalDefaultGuest != null) {
            String defName = g.globalDefaultGuest.displayName(null);
            if (g.totalInstanceCount > 0) {
                guestPart = I18n.t(S.turnip_gpu_summary_guest_default_ratio,
                    defName, g.guestTurnipCount, g.totalInstanceCount);
            } else {
                guestPart = I18n.t(S.turnip_gpu_summary_guest_default, defName);
            }
        } else if (g.guestTurnipCount > 0) {
            guestPart = I18n.t(S.main_set_gpu_guest_ratio, g.guestTurnipCount, g.totalInstanceCount);
        } else {
            guestPart = I18n.t(S.main_set_gpu_guest_none);
        }
        String base = I18n.t(S.main_set_gpu_drivers_sub, hostPart, guestPart);
        if (g.missingWsiInstanceCount > 0) {
            return base + " \u00b7 " + I18n.t(S.turnip_wsi_missing_title);
        }
        return base;
    }

    /**
     * Builds the compact dismissible weak Home update banner when installed components have
     * actionable updates matching an un-dismissed fingerprint; returns {@code null} otherwise.
     */
    public static View buildHomeUpdateBanner(Activity act, UiKit.Palette p, UpdateHubStore.HubSnapshot snap) {
        if (act == null || p == null || snap == null || !snap.summary.shouldShowHomeBanner) return null;
        int cnt = snap.summary.actionableUpdateCount;
        if (cnt <= 0) return null;

        String sep = I18n.isChinese() ? "\u3001" : ", ";
        StringBuilder names = new StringBuilder();
        int shown = 0;
        for (String id : snap.summary.actionableIds) {
            String label = componentDisplayName(id);
            if (label.isEmpty()) continue;
            if (shown > 0) names.append(sep);
            names.append(label);
            shown++;
            if (shown >= 3 && cnt > 3) {
                names.append(sep).append("\u2026");
                break;
            }
        }
        String text = cnt == 1
            ? I18n.t(S.main_home_upd_banner_one, names.toString())
            : I18n.t(S.main_home_upd_banner_other, cnt, names.toString());

        LinearLayout card = UiKit.surfaceCard(act, p, 18f, 14, 12);
        TextView msgTv = UiKit.text(act, text, 13.5f, p.textPrimary, UiKit.SANS_MED);
        msgTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        card.addView(msgTv);

        LinearLayout btns = UiKit.buttonRow(act);
        LinearLayout viewBtn = UiKit.compactTonalButton(act, I18n.t(S.main_home_upd_btn_view), 0,
            p.accentSoft, p.accentText, p.accentPressed);
        viewBtn.setOnClickListener(v -> act.startActivity(intent(act)));
        btns.addView(viewBtn);

        LinearLayout dismissBtn = UiKit.compactTonalButton(act, I18n.t(S.main_home_upd_btn_dismiss), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        String fp = snap.summary.bannerFingerprint;
        dismissBtn.setOnClickListener(v -> {
            PrefsStore.setDismissedHomeUpdateFingerprint(act, fp);
            UpdateHubStore.refreshSnapshotAsync(act);
            card.setVisibility(View.GONE);
        });
        btns.addView(dismissBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
        card.addView(btns, UiKit.lpMatchWrap(act, 10, 0));
        return card;
    }

    /**
     * Runs {@link UpdateHubStore#checkAllNow} inside a progress dialog and presents either
     * a concise failure summary dialog (with Network & Acceleration Settings shortcut) or a toast.
     */
    static void runCheckAllUpdates(Activity act, UiKit.Palette p,
                                   Consumer<UpdateHubStore.ManualCheckReport> onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p,
            I18n.t(S.setsec_comp_check_all),
            I18n.t(S.setsec_comp_check_stage_manifest),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> UpdateHubStore.checkAllNow(app, cancel, stage -> {
                if (progress == null) return;
                switch (stage) {
                    case UpdateHubStore.STAGE_MANIFEST:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_manifest), 15);
                        break;
                    case UpdateHubStore.STAGE_APP_COMPAT:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_compat), 35);
                        break;
                    case UpdateHubStore.STAGE_GPU_CATALOG:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_gpu), 55);
                        break;
                    case UpdateHubStore.STAGE_PRESETS:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_presets), 75);
                        break;
                    case UpdateHubStore.STAGE_AQUICAST:
                        progress.onStage(I18n.t(S.setsec_comp_check_stage_aquicast), 90);
                        break;
                    default:
                        break;
                }
            }),
            report -> {
                if (act.isFinishing() || act.isDestroyed()) return;
                if (onDone != null) onDone.accept(report);
                if (report == null) return;
                if (report.cancelled) {
                    Toast.makeText(act, I18n.t(S.tapply_cancelled_reason), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!report.failureSummaries.isEmpty()) {
                    showCheckFailuresDialog(act, p, report.failureSummaries);
                    return;
                }
                int updCount = report.snapshot != null ? report.snapshot.summary.actionableUpdateCount : 0;
                if (updCount > 0) {
                    Toast.makeText(act,
                        I18n.p(S.setsec_comp_check_all_upd_one, S.setsec_comp_check_all_upd_other, updCount),
                        Toast.LENGTH_SHORT).show();
                } else if (report.anyUpdated) {
                    Toast.makeText(act, I18n.t(S.setsec_comp_check_all_refreshed), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(act, I18n.t(S.setsec_comp_check_all_ok), Toast.LENGTH_SHORT).show();
                }
            },
            null, null);
    }

    private static void showCheckFailuresDialog(Activity act, UiKit.Palette p, List<String> failures) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView intro = UiKit.text(act, I18n.t(S.setsec_comp_check_fail_msg), 13.5f, p.textSecondary, UiKit.SANS);
        intro.setLineSpacing(UiKit.dp(act, 2), 1f);
        intro.setPadding(UiKit.dp(act, 2), 0, UiKit.dp(act, 2), UiKit.dp(act, 10));
        body.addView(intro);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append("\u2022 ").append(failures.get(i));
        }
        TextView listTv = UiKit.bannerBox(act, sb.toString(), p.dangerSoft, p.danger);
        listTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        ScrollView sv = UiKit.cappedScrollView(act, 0.45f);
        sv.addView(listTv, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(sv, UiKit.lpMatchWrap(act, 0, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.setsec_comp_check_fail_title), body);
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.setsec_comp_check_net_btn), () -> {
            sd.dismiss();
            act.startActivity(SettingsSectionActivity.intent(act, SettingsSectionActivity.SECTION_NETWORK));
        });
        sd.show();
    }

    private UpdateHubStore.HubSnapshot snapshot;
    private CastWebLogic.InstalledWebMeta castWebMeta;
    private boolean castMetaLoading;
    private int pendingScrollY = -1;
    private final Runnable hubListener = () -> {
        if (!isAlive()) return;
        snapshot = UpdateHubStore.getCachedSnapshot();
        refreshCastMetaAsync();
        render();
    };

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSubPage(I18n.t(S.setsec_comp_title), I18n.t(S.setsec_comp_sub), false);

        ImageView refreshBtn = UiKit.iconButton(
            this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.setsec_comp_check_all));
        refreshBtn.setOnClickListener(v -> runCheckAllUpdates(this, p, report -> {
            if (!isAlive()) return;
            if (report != null && report.snapshot != null) {
                snapshot = report.snapshot;
            } else {
                snapshot = UpdateHubStore.getCachedSnapshot();
            }
            refreshCastMetaAsync();
            render();
        }));
        page.rightActions.addView(refreshBtn);

        snapshot = UpdateHubStore.getCachedSnapshot();
        render();
    }

    @Override
    protected void onOronixResume() {
        UpdateHubStore.addListener(hubListener);
        snapshot = UpdateHubStore.getCachedSnapshot();
        UpdateHubStore.refreshSnapshotAsync(this);
        refreshCastMetaAsync();
        render();
    }

    @Override
    protected void onOronixPause() {
        UpdateHubStore.removeListener(hubListener);
    }

    @Override
    protected void onDestroy() {
        UpdateHubStore.removeListener(hubListener);
        super.onDestroy();
    }

    private void refreshCastMetaAsync() {
        if (castMetaLoading || !isAlive()) return;
        castMetaLoading = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this,
            () -> CastWebStore.readInstalledMeta(app),
            meta -> {
                castMetaLoading = false;
                boolean changed = !sameCastMeta(castWebMeta, meta);
                castWebMeta = meta;
                if (changed && isAlive()) render();
            },
            err -> castMetaLoading = false);
    }

    private static boolean sameCastMeta(CastWebLogic.InstalledWebMeta a, CastWebLogic.InstalledWebMeta b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.size == b.size && a.version.equals(b.version) && a.sha256.equals(b.sha256);
    }

    /* ======================== RENDER ======================== */

    private void render() {
        if (page == null) return;
        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : page.scroll.getScrollY();
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();

        UpdateHubStore.HubSnapshot snap = snapshot != null ? snapshot : UpdateHubStore.getCachedSnapshot();
        FormBuilder form = FormBuilder.into(this, p, page.col);

        /* Section 0: Available / Skipped Updates (only when present) */
        List<ComponentHubLogic.ComponentStatus> actionable = new ArrayList<>();
        List<ComponentHubLogic.ComponentStatus> skippedList = new ArrayList<>();
        if (snap != null) {
            for (ComponentHubLogic.ComponentStatus c : snap.components) {
                if (c == null || c.state != ComponentHubLogic.InstallState.UPDATE_AVAILABLE) continue;
                if (c.actionableUpdate && c.installed && !c.skipped) {
                    actionable.add(c);
                } else if (c.skipped && c.installed) {
                    skippedList.add(c);
                }
            }
        }
        boolean hasUpdatesSection = !actionable.isEmpty() || !skippedList.isEmpty();
        if (hasUpdatesSection) {
            form.section(I18n.t(S.setsec_comp_sec_updates), 4, card -> {
                for (ComponentHubLogic.ComponentStatus c : actionable) {
                    card.custom(buildActionableUpdateRow(c, snap));
                }
                for (ComponentHubLogic.ComponentStatus c : skippedList) {
                    card.custom(buildSkippedUpdateRow(c));
                }
            });
        }

        /* Section 1: Official Extensions */
        ComponentHubLogic.ComponentStatus kbSt = snap != null ? snap.byId(UpdateManifestLogic.ID_KEYBRIDGE) : null;
        ComponentHubLogic.ComponentStatus usbSt = snap != null ? snap.byId(UpdateManifestLogic.ID_USBBRIDGE) : null;
        ComponentHubLogic.ComponentStatus castSt = snap != null ? snap.byId(UpdateManifestLogic.ID_AQUICAST) : null;

        form.section(I18n.t(S.setsec_comp_sec_extensions), hasUpdatesSection ? 18 : 4, card -> {
            card.row(
                I18n.t(S.setsec_comp_kb_title),
                keyBridgeRowSubtitle(kbSt),
                pillWithChevron(kbSt),
                () -> showKeyBridgeDialog(kbSt));
            card.row(
                I18n.t(S.setsec_comp_usb_title),
                usbBridgeRowSubtitle(usbSt),
                pillWithChevron(usbSt),
                () -> showUsbBridgeDialog(usbSt));
            card.row(
                I18n.t(S.setsec_cast_web_title),
                aquicastRowSubtitle(castSt),
                aquicastPillWithChevron(castSt),
                () -> showAquicastDialog(castSt));
        });

        /* Section 2: Core Components & Rules */
        ComponentHubLogic.ComponentStatus gpuSt = snap != null ? snap.byId(UpdateManifestLogic.ID_GPU_DRIVER) : null;
        ComponentHubLogic.ComponentStatus baseSt = snap != null ? snap.byId(UpdateManifestLogic.ID_MANAGED_BASE) : null;
        ComponentHubLogic.ComponentStatus compatSt = snap != null ? snap.byId(UpdateManifestLogic.ID_APP_COMPAT) : null;
        ComponentHubLogic.ComponentStatus selfSt = snap != null ? snap.byId(UpdateManifestLogic.ID_ORONIX) : null;

        form.section(I18n.t(S.setsec_comp_sec_core), card -> {
            /* 1. GPU Drivers */
            card.row(
                I18n.t(S.main_set_gpu_drivers),
                gpuComponentRowSubtitle(snap),
                gpuPillWithChevron(gpuSt, snap),
                () -> startActivity(TurnipActivity.intent(this, false, null)));

            /* 2. Guest Base Runtime */
            card.row(
                I18n.t(S.setsec_comp_base_title),
                baseRowSubtitle(snap, baseSt),
                basePillWithChevron(snap, baseSt),
                () -> showBaseRuntimeDialog(snap, baseSt));

            /* 3. App Compatibility Rules (Tier 1 silent + 1-tap refresh) */
            LinearLayout refreshRulesBtn = UiKit.compactTonalButton(this,
                I18n.t(S.setsec_comp_compat_refresh_btn), 0,
                p.accentSoft, p.accentText, p.accentPressed);
            refreshRulesBtn.setOnClickListener(v -> refreshAppCompatNow());
            card.row(
                I18n.t(S.setsec_comp_compat_title),
                compatRowSubtitle(compatSt),
                refreshRulesBtn,
                this::refreshAppCompatNow);

            /* 4. Oronix App */
            card.row(
                I18n.t(S.setsec_comp_oronix_title),
                oronixRowSubtitle(selfSt),
                oronixPillWithChevron(selfSt),
                () -> showSelfAppDialog(selfSt));
        });

        /* Section 3: Update Policy */
        form.section(I18n.t(S.setsec_comp_sec_policy), card -> card
            .nav(I18n.t(S.main_set_updates),
                SettingsSectionActivity.updateSettingsSummary(this),
                SettingsSectionActivity.updatePolicyShortLabel(this),
                () -> startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_UPDATES))));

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

    /* ======================== SECTION 0 ROWS ======================== */

    private View buildActionableUpdateRow(ComponentHubLogic.ComponentStatus c,
                                          UpdateHubStore.HubSnapshot snap) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(16), dp(14));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, componentDisplayName(c.id), 15f, p.textPrimary, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(titleTv);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(dp(8));
        top.addView(titleTv, tlp);

        String pillTxt = !c.availableVersion.isEmpty()
            ? I18n.t(S.setsec_comp_pill_update_ver, formatVerTag(c.availableVersion, c.id))
            : I18n.t(S.setsec_comp_pill_update);
        top.addView(UiKit.pill(this, pillTxt, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
        box.addView(top, UiKit.lpMatchWrap(this, 0, 0));

        TextView subTv = UiKit.text(this, actionableDeltaSubtitle(c, snap), 12.5f, p.textSecondary, UiKit.SANS);
        subTv.setPadding(0, dp(4), 0, 0);
        subTv.setLineSpacing(dp(2), 1f);
        box.addView(subTv);

        LinearLayout btns = UiKit.buttonRow(this);
        LinearLayout updBtn = UiKit.compactTonalButton(this, I18n.t(S.common_update), 0,
            p.accentSoft, p.accentText, p.accentPressed);
        updBtn.setOnClickListener(v -> triggerQuickUpdate(c, snap));
        btns.addView(updBtn);

        if (!c.skipVersionKey.isEmpty()) {
            LinearLayout skipBtn = UiKit.compactTonalButton(this, I18n.t(S.setsec_comp_skip_btn), 0,
                p.surfaceMuted, p.textSecondary, p.surfacePressed);
            skipBtn.setOnClickListener(v -> {
                PrefsStore.skipUpdateVersion(this, c.id, c.skipVersionKey);
                Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
            });
            btns.addView(skipBtn, UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        box.addView(btns, UiKit.lpMatchWrap(this, 10, 0));
        return box;
    }

    private View buildSkippedUpdateRow(ComponentHubLogic.ComponentStatus c) {
        LinearLayout restoreBtn = UiKit.compactTonalButton(this, I18n.t(S.setsec_comp_unskip_btn), 0,
            p.surfaceMuted, p.textPrimary, p.surfacePressed);
        restoreBtn.setOnClickListener(v -> {
            PrefsStore.unskipUpdateVersion(this, c.id);
            Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
            UpdateHubStore.refreshSnapshotAsync(this);
        });
        String ver = !c.availableVersion.isEmpty()
            ? formatVerTag(c.availableVersion, c.id) : c.skipVersionKey;
        return UiKit.settingsRowViews(this, p,
            componentDisplayName(c.id),
            I18n.t(S.setsec_comp_skipped_item_sub, ver),
            restoreBtn, null).row;
    }

    private String actionableDeltaSubtitle(ComponentHubLogic.ComponentStatus c,
                                           UpdateHubStore.HubSnapshot snap) {
        if (UpdateManifestLogic.ID_GPU_DRIVER.equals(c.id)) {
            return !c.availableVersion.isEmpty()
                ? (gpuRowSummary(snap) + " \u00b7 " + c.availableVersion)
                : I18n.t(S.setsec_comp_upd_gpu_delta);
        }
        if (UpdateManifestLogic.ID_MANAGED_BASE.equals(c.id)) {
            return baseRowSubtitle(snap, c);
        }
        if (!c.installedVersion.isEmpty() && !c.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_upd_delta,
                formatVerTag(c.installedVersion, c.id),
                formatVerTag(c.availableVersion, c.id));
        }
        if (!c.releaseSummary.isEmpty()) return c.releaseSummary;
        return I18n.t(S.setsec_comp_pill_update);
    }

    private void triggerQuickUpdate(ComponentHubLogic.ComponentStatus c, UpdateHubStore.HubSnapshot snap) {
        switch (c.id) {
            case UpdateManifestLogic.ID_KEYBRIDGE:
                if (c.hasDirectDownload()) {
                    startVerifiedApkInstall(c, UpdateManifestLogic.KEYBRIDGE_PACKAGE,
                        I18n.t(S.setsec_comp_kb_title));
                } else {
                    showKeyBridgeDialog(c);
                }
                break;
            case UpdateManifestLogic.ID_USBBRIDGE:
                if (c.hasDirectDownload()) {
                    startVerifiedApkInstall(c, UpdateManifestLogic.USBBRIDGE_PACKAGE,
                        I18n.t(S.setsec_comp_usb_title));
                } else {
                    showUsbBridgeDialog(c);
                }
                break;
            case UpdateManifestLogic.ID_ORONIX:
                if (c.hasDirectDownload()) {
                    startVerifiedApkInstall(c, UpdateManifestLogic.HOST_PACKAGE,
                        I18n.t(S.setsec_comp_oronix_title));
                } else {
                    showSelfAppDialog(c);
                }
                break;
            case UpdateManifestLogic.ID_AQUICAST:
                downloadCastWebClient();
                break;
            case UpdateManifestLogic.ID_GPU_DRIVER:
                startActivity(TurnipActivity.intent(this, false, null));
                break;
            case UpdateManifestLogic.ID_MANAGED_BASE:
                showBaseRuntimeDialog(snap, c);
                break;
            default:
                break;
        }
    }

    /* ======================== ROW SUBTITLES & PILLS ======================== */

    private String keyBridgeRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        if (st == null) return I18n.t(S.setsec_comp_kb_sub);
        if (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE && !st.detailNote.isEmpty()) {
            return st.detailNote;
        }
        if (st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.installedVersion.isEmpty() && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_upd_delta,
                formatVerTag(st.installedVersion, st.id), formatVerTag(st.availableVersion, st.id));
        }
        return I18n.t(S.setsec_comp_kb_sub);
    }

    private String usbBridgeRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        if (st == null) return I18n.t(S.setsec_comp_usb_sub);
        if (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE && !st.detailNote.isEmpty()) {
            return st.detailNote;
        }
        if (st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.installedVersion.isEmpty() && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_upd_delta,
                formatVerTag(st.installedVersion, st.id), formatVerTag(st.availableVersion, st.id));
        }
        return I18n.t(S.setsec_comp_usb_sub);
    }

    private String aquicastRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        CastWebLogic.InstalledWebMeta meta = castWebMeta;
        boolean installed = (st != null && st.installed) || meta != null;
        if (!installed) return I18n.t(S.setsec_comp_cast_missing_sub);
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.availableVersion.isEmpty()) {
            String curVer = !st.installedVersion.isEmpty()
                ? formatVerTag(st.installedVersion, UpdateManifestLogic.ID_AQUICAST)
                : (meta != null ? formatVerTag(meta.version, UpdateManifestLogic.ID_AQUICAST) : "v1");
            return I18n.t(S.setsec_comp_cast_upd_sub,
                curVer, formatVerTag(st.availableVersion, UpdateManifestLogic.ID_AQUICAST));
        }
        if (meta != null) {
            if (!meta.sha256.isEmpty()) {
                String shaShort = meta.sha256.length() > 12
                    ? (meta.sha256.substring(0, 12) + "\u2026") : meta.sha256;
                return I18n.t(S.setsec_cast_web_installed_sub, InstanceStore.formatBytes(meta.size), shaShort);
            }
            return I18n.t(S.setsec_cast_web_local_sub, InstanceStore.formatBytes(meta.size));
        }
        return I18n.t(S.setsec_comp_cast_missing_sub);
    }

    private String baseRowSubtitle(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        int total = snap != null ? snap.nixInstanceCount : 0;
        if (total == 0) return I18n.t(S.setsec_comp_base_empty_sub);
        int outdated = snap.outdatedBaseInstanceIds.size();
        int unknown = snap.unknownBaseInstanceIds.size();
        if (outdated > 0 && st != null && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_base_outdated_sub, outdated, total, st.availableVersion);
        }
        if (unknown == total) {
            return I18n.t(S.setsec_comp_base_legacy_sub, total);
        }
        if (st != null && !st.installedVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_base_ok_sub, total, st.installedVersion);
        }
        return I18n.t(S.setsec_comp_base_ok_sub_norev, total);
    }

    private String compatRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        if (st != null && "cached".equals(st.installedVersion) && !st.detailNote.isEmpty()) {
            try {
                long ts = Long.parseLong(st.detailNote);
                if (ts > 0L) {
                    return I18n.t(S.setsec_comp_compat_updated_sub, SettingsSectionActivity.formatShortTimestamp(ts));
                }
            } catch (NumberFormatException ignored) {}
        }
        return I18n.t(S.setsec_comp_compat_bundled_sub);
    }

    private String oronixRowSubtitle(ComponentHubLogic.ComponentStatus st) {
        String curVer = (st != null && !st.installedVersion.isEmpty()) ? st.installedVersion : appVersionName();
        int curCode = (st != null && st.installedCode > 0) ? st.installedCode : 0;
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                && !st.availableVersion.isEmpty()) {
            return I18n.t(S.setsec_comp_oronix_sub_upd, curVer, curCode, st.availableVersion, st.availableCode);
        }
        return curCode > 0 ? I18n.t(S.setsec_comp_oronix_sub, curVer, curCode) : ("v" + curVer);
    }

    private View pillWithChevron(ComponentHubLogic.ComponentStatus st) {
        if (st == null) {
            return makePillChevron(I18n.t(S.setsec_comp_pill_not_installed), p.surfaceMuted, p.textSecondary);
        }
        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        switch (st.state) {
            case INSTALLED_OK: {
                String lbl = !st.installedVersion.isEmpty()
                    ? I18n.t(S.setsec_comp_pill_installed_ver, formatVerTag(st.installedVersion, st.id))
                    : I18n.t(S.main_installed);
                return makePillChevron(lbl, p.greenPill, p.greenPillText);
            }
            case UPDATE_AVAILABLE: {
                if (st.skipped) {
                    return makePillChevron(I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary);
                }
                String lbl = !st.availableVersion.isEmpty()
                    ? I18n.t(S.setsec_comp_pill_update_ver, formatVerTag(st.availableVersion, st.id))
                    : I18n.t(S.setsec_comp_pill_update);
                return makePillChevron(lbl, p.accentSoft, p.accentText);
            }
            case REQUIRES_HOST_UPDATE:
                return makePillChevron(I18n.t(S.setsec_comp_pill_req_host), amberBg, amberFg);
            case SIGNATURE_MISMATCH:
                return makePillChevron(I18n.t(S.setsec_comp_pill_sig_mismatch), p.dangerSoft, p.danger);
            case DISABLED:
                return makePillChevron(I18n.t(S.setsec_comp_pill_disabled), p.surfaceMuted, p.textSecondary);
            case INCOMPATIBLE_PROTOCOL:
                return makePillChevron(I18n.t(S.setsec_comp_pill_incompat_proto), amberBg, amberFg);
            case BREAKER_TRIPPED:
                return makePillChevron(I18n.t(S.setsec_comp_pill_breaker), p.dangerSoft, p.danger);
            case NOT_INSTALLED:
            default:
                return makePillChevron(I18n.t(S.setsec_comp_pill_not_installed), p.surfaceMuted, p.textSecondary);
        }
    }

    private View aquicastPillWithChevron(ComponentHubLogic.ComponentStatus st) {
        if (st == null) {
            if (castWebMeta != null) {
                String lbl = "local".equalsIgnoreCase(castWebMeta.version)
                    ? I18n.t(S.setsec_cast_web_state_local)
                    : formatVerTag(castWebMeta.version, UpdateManifestLogic.ID_AQUICAST);
                return makePillChevron(lbl, p.greenPill, p.greenPillText);
            }
            return makePillChevron(I18n.t(S.setsec_comp_pill_not_installed), p.surfaceMuted, p.textSecondary);
        }
        if (st.state == ComponentHubLogic.InstallState.INSTALLED_OK) {
            String ver = !st.installedVersion.isEmpty() ? st.installedVersion
                : (castWebMeta != null ? castWebMeta.version : "");
            String lbl = "local".equalsIgnoreCase(ver)
                ? I18n.t(S.setsec_cast_web_state_local)
                : (!ver.isEmpty() ? formatVerTag(ver, st.id) : I18n.t(S.main_installed));
            return makePillChevron(lbl, p.greenPill, p.greenPillText);
        }
        return pillWithChevron(st);
    }

    private String gpuComponentRowSubtitle(UpdateHubStore.HubSnapshot snap) {
        String summary = gpuRowSummary(snap);
        if (snap == null || snap.gpuSummary == null) return summary;
        UpdateHubStore.GpuSummaryInfo g = snap.gpuSummary;
        String catStatus = g.catalogV2Verified
            ? (g.catalogV2Seq > 0L
                ? I18n.t(S.turnip_catalog_v2_verified_seq, g.catalogV2Seq, "Era-Nova/oronix-gpu")
                : I18n.t(S.turnip_catalog_v2_verified, "Era-Nova/oronix-gpu"))
            : I18n.t(S.turnip_catalog_v2_seed_only);
        return summary + "\n" + catStatus;
    }

    private View gpuPillWithChevron(ComponentHubLogic.ComponentStatus st, UpdateHubStore.HubSnapshot snap) {
        if (st == null) return UiKit.chevron(this, p);
        if (st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            if (st.skipped) {
                return makePillChevron(I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary);
            }
            return makePillChevron(I18n.t(S.setsec_comp_pill_update), p.accentSoft, p.accentText);
        }
        if (snap != null && snap.gpuSummary != null && snap.gpuSummary.missingWsiInstanceCount > 0) {
            int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
            int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
            return makePillChevron(I18n.t(S.turnip_wsi_missing_pill), amberBg, amberFg);
        }
        if (st.state == ComponentHubLogic.InstallState.NEEDS_SETUP) {
            int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
            int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
            return makePillChevron(I18n.t(S.setsec_comp_gpu_setup_pill), amberBg, amberFg);
        }
        if (st.installed) {
            return makePillChevron(I18n.t(S.common_ready), p.greenPill, p.greenPillText);
        }
        return UiKit.chevron(this, p);
    }

    private View basePillWithChevron(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        int total = snap != null ? snap.nixInstanceCount : 0;
        if (total == 0) {
            return makePillChevron(I18n.t(S.common_none), p.surfaceMuted, p.textSecondary);
        }
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            if (st.skipped) {
                return makePillChevron(I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary);
            }
            return makePillChevron(I18n.t(S.setsec_comp_pill_update), p.accentSoft, p.accentText);
        }
        if (snap != null && snap.unknownBaseInstanceIds.size() == total) {
            return makePillChevron(I18n.t(S.main_installed), p.surfaceMuted, p.textSecondary);
        }
        return makePillChevron(I18n.t(S.setsec_comp_pill_up_to_date), p.greenPill, p.greenPillText);
    }

    private View oronixPillWithChevron(ComponentHubLogic.ComponentStatus st) {
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE) {
            if (st.skipped) {
                return makePillChevron(I18n.t(S.setsec_comp_pill_skipped), p.surfaceMuted, p.textSecondary);
            }
            String lbl = !st.availableVersion.isEmpty()
                ? I18n.t(S.setsec_comp_pill_update_ver, formatVerTag(st.availableVersion, st.id))
                : I18n.t(S.setsec_comp_pill_update);
            return makePillChevron(lbl, p.accentSoft, p.accentText);
        }
        return makePillChevron(I18n.t(S.setsec_comp_pill_up_to_date), p.greenPill, p.greenPillText);
    }

    private LinearLayout makePillChevron(String label, int bg, int fg) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.addView(UiKit.pill(this, label, bg, fg, 0, 22, 11f, 999f));
        ImageView chev = UiKit.chevron(this, p);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(18), dp(18));
        clp.setMarginStart(dp(6));
        wrap.addView(chev, clp);
        return wrap;
    }

    /* ======================== DETAIL / ACTION DIALOGS ======================== */

    private void showKeyBridgeDialog(ComponentHubLogic.ComponentStatus st) {
        String id = UpdateManifestLogic.ID_KEYBRIDGE;
        String pkgName = UpdateManifestLogic.KEYBRIDGE_PACKAGE;
        String title = I18n.t(S.setsec_comp_kb_title);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder info = new StringBuilder();
        info.append(I18n.t(S.setsec_comp_dlg_pkg, pkgName));
        if (st != null && st.installed && !st.installedVersion.isEmpty()) {
            String ver = formatVerTag(st.installedVersion, id)
                + (st.installedCode > 0 ? (" (" + st.installedCode + ")") : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_inst, ver));
        }
        if (st != null && !st.availableVersion.isEmpty()) {
            String avail = formatVerTag(st.availableVersion, id)
                + (st.availableCode > 0 ? (" (" + st.availableCode + ")") : "")
                + (!st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_avail, avail));
        }
        info.append('\n').append(I18n.t(S.setsec_comp_dlg_compat_kb,
            UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION));
        if (st != null && st.hasDirectDownload()) {
            String shaShort = st.sha256.length() > 12 ? (st.sha256.substring(0, 12) + "\u2026") : st.sha256;
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_size_sha,
                InstanceStore.formatBytes(st.sizeBytes), shaShort));
        }

        TextView infoTv = UiKit.text(this, info.toString(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(3), 1f);
        infoTv.setPadding(dp(2), 0, dp(2), dp(8));
        body.addView(infoTv);

        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        if (st != null && !st.detailNote.isEmpty()
                && (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
                    || st.state == ComponentHubLogic.InstallState.NOT_INSTALLED)) {
            body.addView(UiKit.bannerBox(this, st.detailNote, amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_sig_mismatch, title),
                p.dangerSoft, p.danger), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.DISABLED) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_disabled, title),
                amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_incompat_proto, title),
                amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.BREAKER_TRIPPED) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_breaker, title),
                p.dangerSoft, p.danger), UiKit.lpMatchWrap(this, 0, 8));
        }

        if (st != null && !st.releaseSummary.isEmpty()) {
            body.addView(UiKit.bannerBox(this, st.releaseSummary, p.surfaceMuted, p.textPrimary),
                UiKit.lpMatchWrap(this, 0, 8));
        } else if (st == null || (!st.hasDirectDownload() && st.availableVersion.isEmpty())) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_no_manifest),
                p.surfaceMuted, p.textSecondary), UiKit.lpMatchWrap(this, 0, 8));
        }

        String releaseUrl = (st != null && !st.releaseUrl.isEmpty()) ? st.releaseUrl : FALLBACK_RELEASES_KEYBRIDGE;
        String copyUrl = (st != null && st.hasDirectDownload()) ? st.downloadUrl : releaseUrl;
        boolean canInstallDirect = st != null && st.hasDirectDownload()
            && st.state != ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
            && (!st.installed || st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                || st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL);
        boolean kbInstalledVerified = st != null && st.installed
            && st.state != ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
            && st.state != ComponentHubLogic.InstallState.DISABLED
            && st.state != ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL;

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        LinearLayout actionsCard = UiKit.groupedCard(this, p);
        actionsCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        FormBuilder.CardBuilder cb = new FormBuilder.CardBuilder(this, p, actionsCard);

        if (kbInstalledVerified) {
            cb.nav(I18n.t(S.setsec_comp_action_a11y), I18n.t(S.setsec_comp_action_a11y_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                SystemSettingsIntents.openAccessibilitySettings(this);
            });
            cb.nav(I18n.t(S.setsec_comp_action_kb_settings), I18n.t(S.setsec_comp_action_kb_settings_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_KEYBINDINGS));
            });
        }

        if (st != null && (st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
                || st.state == ComponentHubLogic.InstallState.DISABLED)) {
            cb.nav(I18n.t(S.setsec_comp_action_app_info), I18n.t(S.setsec_comp_action_app_info_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openPackageAppInfo(pkgName);
            });
        }

        cb.nav(I18n.t(S.setsec_comp_action_releases), I18n.t(S.setsec_comp_action_releases_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            openExternalUrl(releaseUrl);
        });
        cb.nav(I18n.t(S.setsec_comp_action_copy_link), I18n.t(S.setsec_comp_action_copy_link_sub), () -> {
            copyToClipboard(title, copyUrl);
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });

        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && !st.skipVersionKey.isEmpty()) {
            if (st.skipped) {
                cb.action(I18n.t(S.setsec_comp_action_restore_skip),
                    I18n.t(S.setsec_comp_action_restore_skip_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.unskipUpdateVersion(this, id);
                        Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            } else {
                cb.action(I18n.t(S.setsec_comp_action_skip_ver),
                    I18n.t(S.setsec_comp_action_skip_ver_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.skipUpdateVersion(this, id, st.skipVersionKey);
                        Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            }
        }

        body.addView(actionsCard, UiKit.lpMatchWrap(this, 4, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (canInstallDirect) {
            String btnLabel = st.installed ? I18n.t(S.common_update) : I18n.t(S.setsec_comp_action_dl_install);
            sd.addPrimaryAction(p, btnLabel, () -> {
                sd.dismiss();
                startVerifiedApkInstall(st, pkgName, title);
            });
        }
        sd.show();
    }

    private void showUsbBridgeDialog(ComponentHubLogic.ComponentStatus st) {
        String id = UpdateManifestLogic.ID_USBBRIDGE;
        String pkgName = UpdateManifestLogic.USBBRIDGE_PACKAGE;
        String title = I18n.t(S.setsec_comp_usb_title);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder info = new StringBuilder();
        info.append(I18n.t(S.setsec_comp_dlg_pkg, pkgName));
        if (st != null && st.installed && !st.installedVersion.isEmpty()) {
            String ver = formatVerTag(st.installedVersion, id)
                + (st.installedCode > 0 ? (" (" + st.installedCode + ")") : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_inst, ver));
        }
        if (st != null && !st.availableVersion.isEmpty()) {
            String avail = formatVerTag(st.availableVersion, id)
                + (st.availableCode > 0 ? (" (" + st.availableCode + ")") : "")
                + (!st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_avail, avail));
        }
        info.append('\n').append(I18n.t(S.setsec_comp_dlg_compat_usb,
            UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION));
        if (st != null && st.hasDirectDownload()) {
            String shaShort = st.sha256.length() > 12 ? (st.sha256.substring(0, 12) + "\u2026") : st.sha256;
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_size_sha,
                InstanceStore.formatBytes(st.sizeBytes), shaShort));
        }

        TextView infoTv = UiKit.text(this, info.toString(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(3), 1f);
        infoTv.setPadding(dp(2), 0, dp(2), dp(8));
        body.addView(infoTv);

        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        if (st != null && !st.detailNote.isEmpty()
                && (st.state == ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
                    || st.state == ComponentHubLogic.InstallState.NOT_INSTALLED)) {
            body.addView(UiKit.bannerBox(this, st.detailNote, amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_sig_mismatch, title),
                p.dangerSoft, p.danger), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.DISABLED) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_disabled, title),
                amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_incompat_proto, title),
                amberBg, amberFg), UiKit.lpMatchWrap(this, 0, 8));
        } else if (st != null && st.state == ComponentHubLogic.InstallState.BREAKER_TRIPPED) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_breaker, title),
                p.dangerSoft, p.danger), UiKit.lpMatchWrap(this, 0, 8));
        }

        if (st != null && !st.releaseSummary.isEmpty()) {
            body.addView(UiKit.bannerBox(this, st.releaseSummary, p.surfaceMuted, p.textPrimary),
                UiKit.lpMatchWrap(this, 0, 8));
        } else if (st == null || (!st.hasDirectDownload() && st.availableVersion.isEmpty())) {
            body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_dlg_no_manifest),
                p.surfaceMuted, p.textSecondary), UiKit.lpMatchWrap(this, 0, 8));
        }

        String releaseUrl = (st != null && !st.releaseUrl.isEmpty()) ? st.releaseUrl : FALLBACK_RELEASES_USBBRIDGE;
        String copyUrl = (st != null && st.hasDirectDownload()) ? st.downloadUrl : releaseUrl;
        boolean canInstallDirect = st != null && st.hasDirectDownload()
            && st.state != ComponentHubLogic.InstallState.REQUIRES_HOST_UPDATE
            && (!st.installed || st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
                || st.state == ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL);
        boolean usbInstalledVerified = st != null && st.installed
            && st.state != ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
            && st.state != ComponentHubLogic.InstallState.DISABLED
            && st.state != ComponentHubLogic.InstallState.INCOMPATIBLE_PROTOCOL;

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        LinearLayout actionsCard = UiKit.groupedCard(this, p);
        actionsCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        FormBuilder.CardBuilder cb = new FormBuilder.CardBuilder(this, p, actionsCard);

        if (usbInstalledVerified) {
            cb.nav(I18n.t(S.setsec_comp_action_open_usb), I18n.t(S.setsec_comp_action_open_usb_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openUsbBridgeCompanion();
            });
            cb.nav(I18n.t(S.setsec_comp_action_usb_settings), I18n.t(S.setsec_comp_action_usb_settings_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_USB));
            });
        }

        if (st != null && (st.state == ComponentHubLogic.InstallState.SIGNATURE_MISMATCH
                || st.state == ComponentHubLogic.InstallState.DISABLED)) {
            cb.nav(I18n.t(S.setsec_comp_action_app_info), I18n.t(S.setsec_comp_action_app_info_sub), () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openPackageAppInfo(pkgName);
            });
        }

        cb.nav(I18n.t(S.setsec_comp_action_releases), I18n.t(S.setsec_comp_action_releases_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            openExternalUrl(releaseUrl);
        });
        cb.nav(I18n.t(S.setsec_comp_action_copy_link), I18n.t(S.setsec_comp_action_copy_link_sub), () -> {
            copyToClipboard(title, copyUrl);
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });

        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && !st.skipVersionKey.isEmpty()) {
            if (st.skipped) {
                cb.action(I18n.t(S.setsec_comp_action_restore_skip),
                    I18n.t(S.setsec_comp_action_restore_skip_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.unskipUpdateVersion(this, id);
                        Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            } else {
                cb.action(I18n.t(S.setsec_comp_action_skip_ver),
                    I18n.t(S.setsec_comp_action_skip_ver_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.skipUpdateVersion(this, id, st.skipVersionKey);
                        Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            }
        }

        body.addView(actionsCard, UiKit.lpMatchWrap(this, 4, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (canInstallDirect) {
            String btnLabel = st.installed ? I18n.t(S.common_update) : I18n.t(S.setsec_comp_action_dl_install);
            sd.addPrimaryAction(p, btnLabel, () -> {
                sd.dismiss();
                startVerifiedApkInstall(st, pkgName, title);
            });
        }
        sd.show();
    }

    private void openUsbBridgeCompanion() {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                UsbBridgeLogic.COMPANION_PACKAGE, UsbBridgeLogic.SETUP_ACTIVITY_CLASS));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(this, I18n.t(S.setsec_usb_open_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private void showSelfAppDialog(ComponentHubLogic.ComponentStatus st) {
        String title = I18n.t(S.setsec_comp_oronix_title);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        String curVer = (st != null && !st.installedVersion.isEmpty()) ? st.installedVersion : appVersionName();
        int curCode = (st != null && st.installedCode > 0) ? st.installedCode : 0;
        StringBuilder info = new StringBuilder();
        info.append(I18n.t(S.setsec_comp_dlg_pkg, getPackageName()));
        info.append('\n').append(I18n.t(S.setsec_comp_dlg_inst,
            curCode > 0 ? ("v" + curVer + " (" + curCode + ")") : ("v" + curVer)));
        if (st != null && !st.availableVersion.isEmpty()) {
            String avail = formatVerTag(st.availableVersion, UpdateManifestLogic.ID_ORONIX)
                + (st.availableCode > 0 ? (" (" + st.availableCode + ")") : "")
                + (!st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_avail, avail));
        }
        if (st != null && st.hasDirectDownload()) {
            String shaShort = st.sha256.length() > 12 ? (st.sha256.substring(0, 12) + "\u2026") : st.sha256;
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_size_sha,
                InstanceStore.formatBytes(st.sizeBytes), shaShort));
        }

        TextView infoTv = UiKit.text(this, info.toString(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(3), 1f);
        infoTv.setPadding(dp(2), 0, dp(2), dp(8));
        body.addView(infoTv);

        if (st != null && !st.releaseSummary.isEmpty()) {
            body.addView(UiKit.bannerBox(this, st.releaseSummary, p.surfaceMuted, p.textPrimary),
                UiKit.lpMatchWrap(this, 0, 8));
        }

        String releaseUrl = (st != null && !st.releaseUrl.isEmpty()) ? st.releaseUrl : FALLBACK_RELEASES_ORONIX;
        String copyUrl = (st != null && st.hasDirectDownload()) ? st.downloadUrl : releaseUrl;
        boolean canUpdateDirect = st != null
            && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE
            && st.hasDirectDownload();

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        LinearLayout actionsCard = UiKit.groupedCard(this, p);
        actionsCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        FormBuilder.CardBuilder cb = new FormBuilder.CardBuilder(this, p, actionsCard);

        cb.nav(I18n.t(S.setsec_comp_action_releases), I18n.t(S.setsec_comp_action_releases_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            openExternalUrl(releaseUrl);
        });
        cb.nav(I18n.t(S.setsec_comp_action_copy_link), I18n.t(S.setsec_comp_action_copy_link_sub), () -> {
            copyToClipboard(title, copyUrl);
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });
        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && !st.skipVersionKey.isEmpty()) {
            if (st.skipped) {
                cb.action(I18n.t(S.setsec_comp_action_restore_skip),
                    I18n.t(S.setsec_comp_action_restore_skip_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.unskipUpdateVersion(this, UpdateManifestLogic.ID_ORONIX);
                        Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            } else {
                cb.action(I18n.t(S.setsec_comp_action_skip_ver),
                    I18n.t(S.setsec_comp_action_skip_ver_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.skipUpdateVersion(this, UpdateManifestLogic.ID_ORONIX, st.skipVersionKey);
                        Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            }
        }
        body.addView(actionsCard, UiKit.lpMatchWrap(this, 4, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.72f);
        sv.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, sv);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (canUpdateDirect) {
            sd.addPrimaryAction(p, I18n.t(S.setsec_comp_action_dl_install), () -> {
                sd.dismiss();
                startVerifiedApkInstall(st, UpdateManifestLogic.HOST_PACKAGE, title);
            });
        }
        sd.show();
    }

    private void showAquicastDialog(ComponentHubLogic.ComponentStatus st) {
        String title = I18n.t(S.setsec_cast_web_title);
        CastWebLogic.InstalledWebMeta meta = castWebMeta;
        boolean installed = (st != null && st.installed) || meta != null;

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder info = new StringBuilder();
        if (installed) {
            String curVer = meta != null ? meta.version : (st != null ? st.installedVersion : "");
            String verDisp = "local".equalsIgnoreCase(curVer)
                ? I18n.t(S.setsec_cast_web_state_local)
                : formatVerTag(curVer, UpdateManifestLogic.ID_AQUICAST);
            info.append(I18n.t(S.setsec_comp_dlg_inst, verDisp));
            if (meta != null) {
                if (!meta.sha256.isEmpty()) {
                    String shaShort = meta.sha256.length() > 12
                        ? (meta.sha256.substring(0, 12) + "\u2026") : meta.sha256;
                    info.append('\n').append(I18n.t(S.setsec_cast_web_installed_sub,
                        InstanceStore.formatBytes(meta.size), shaShort));
                } else {
                    info.append('\n').append(I18n.t(S.setsec_cast_web_local_sub,
                        InstanceStore.formatBytes(meta.size)));
                }
            }
        } else {
            info.append(I18n.t(S.setsec_cast_web_missing_sub));
        }
        if (st != null && !st.availableVersion.isEmpty()) {
            String avail = formatVerTag(st.availableVersion, UpdateManifestLogic.ID_AQUICAST)
                + (!st.releaseDate.isEmpty() ? (" \u00b7 " + st.releaseDate) : "");
            info.append('\n').append(I18n.t(S.setsec_comp_dlg_avail, avail));
        }

        TextView infoTv = UiKit.text(this, info.toString(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(3), 1f);
        infoTv.setPadding(dp(2), 0, dp(2), dp(10));
        body.addView(infoTv);

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        LinearLayout actionsCard = UiKit.groupedCard(this, p);
        actionsCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        FormBuilder.CardBuilder cb = new FormBuilder.CardBuilder(this, p, actionsCard);

        cb.nav(I18n.t(S.setsec_comp_action_cast_settings), I18n.t(S.setsec_comp_action_cast_settings_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_AQUICAST));
        });

        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && !st.skipVersionKey.isEmpty()) {
            if (st.skipped) {
                cb.action(I18n.t(S.setsec_comp_action_restore_skip),
                    I18n.t(S.setsec_comp_action_restore_skip_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.unskipUpdateVersion(this, UpdateManifestLogic.ID_AQUICAST);
                        Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            } else {
                cb.action(I18n.t(S.setsec_comp_action_skip_ver),
                    I18n.t(S.setsec_comp_action_skip_ver_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.skipUpdateVersion(this, UpdateManifestLogic.ID_AQUICAST, st.skipVersionKey);
                        Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            }
        }

        if (installed) {
            cb.action(I18n.t(S.setsec_comp_action_remove_web),
                I18n.t(S.setsec_comp_action_remove_web_sub), true, () -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    removeCastWebClient();
                });
        }
        body.addView(actionsCard, UiKit.lpMatchWrap(this, 0, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, body);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        sd.addPrimaryAction(p,
            I18n.t(installed ? S.common_update : S.setsec_cast_web_btn_download),
            () -> {
                sd.dismiss();
                downloadCastWebClient();
            });
        sd.show();
    }

    private void showBaseRuntimeDialog(UpdateHubStore.HubSnapshot snap, ComponentHubLogic.ComponentStatus st) {
        List<UpdateHubStore.BaseInstanceEntry> entries = snap != null ? snap.nixBaseInstances : null;
        if (entries == null || entries.isEmpty()) {
            Toast.makeText(this, I18n.t(S.setsec_comp_base_empty_sub), Toast.LENGTH_SHORT).show();
            return;
        }
        String targetRev = (snap != null && snap.manifest != null && snap.manifest.base != null
            && snap.manifest.base.isValid()) ? snap.manifest.base.rev : null;
        Set<String> outdatedIds = snap != null ? new HashSet<>(snap.outdatedBaseInstanceIds) : new HashSet<>();
        List<UpdateHubStore.BaseInstanceEntry> outdatedEntries = new ArrayList<>();
        for (UpdateHubStore.BaseInstanceEntry e : entries) {
            if (outdatedIds.contains(e.id)) outdatedEntries.add(e);
        }

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        StringBuilder info = new StringBuilder();
        info.append(baseRowSubtitle(snap, st));
        if (st != null && !st.releaseDate.isEmpty()) {
            info.append(" \u00b7 ").append(st.releaseDate);
        }
        TextView infoTv = UiKit.text(this, info.toString(), 13f, p.textSecondary, UiKit.SANS);
        infoTv.setLineSpacing(dp(3), 1f);
        infoTv.setPadding(dp(2), 0, dp(2), dp(8));
        body.addView(infoTv);

        if (st != null && !st.releaseSummary.isEmpty()) {
            body.addView(UiKit.bannerBox(this, st.releaseSummary, p.surfaceMuted, p.textPrimary),
                UiKit.lpMatchWrap(this, 0, 8));
        }

        body.addView(UiKit.bannerBox(this, I18n.t(S.setsec_comp_base_dlg_note), p.accentSoft, p.accentText),
            UiKit.lpMatchWrap(this, 0, 8));

        UiKit.StyledDialog[] dlgRef = new UiKit.StyledDialog[1];
        LinearLayout actionsCard = UiKit.groupedCard(this, p);
        actionsCard.setBackground(UiKit.roundRectStroke(this, p.bg, p.stroke, 1f, 14f));
        FormBuilder.CardBuilder cb = new FormBuilder.CardBuilder(this, p, actionsCard);

        cb.nav(I18n.t(S.setsec_comp_base_choose_btn), I18n.t(S.setsec_comp_base_choose_sub), () -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            showChooseBaseInstancesDialog(entries, outdatedIds, targetRev);
        });

        if (st != null && st.state == ComponentHubLogic.InstallState.UPDATE_AVAILABLE && !st.skipVersionKey.isEmpty()) {
            if (st.skipped) {
                cb.action(I18n.t(S.setsec_comp_action_restore_skip),
                    I18n.t(S.setsec_comp_action_restore_skip_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.unskipUpdateVersion(this, UpdateManifestLogic.ID_MANAGED_BASE);
                        Toast.makeText(this, I18n.t(S.setsec_comp_unskip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            } else {
                cb.action(I18n.t(S.setsec_comp_action_skip_ver),
                    I18n.t(S.setsec_comp_action_skip_ver_sub), false, () -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        PrefsStore.skipUpdateVersion(this, UpdateManifestLogic.ID_MANAGED_BASE, st.skipVersionKey);
                        Toast.makeText(this, I18n.t(S.setsec_comp_skip_toast), Toast.LENGTH_SHORT).show();
                        UpdateHubStore.refreshSnapshotAsync(this);
                    });
            }
        }
        body.addView(actionsCard, UiKit.lpMatchWrap(this, 2, 0));

        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.setsec_comp_base_title), body);
        dlgRef[0] = sd;
        sd.addSecondaryAction(p, I18n.t(S.common_close), sd::dismiss);
        if (!outdatedEntries.isEmpty()) {
            sd.addPrimaryAction(p, I18n.t(S.setsec_comp_base_upd_outdated_btn, outdatedEntries.size()), () -> {
                sd.dismiss();
                runBaseUpdateBatch(resolveInstances(outdatedEntries), targetRev);
            });
        } else if (entries.size() == 1) {
            sd.addPrimaryAction(p, I18n.t(S.common_update), () -> {
                sd.dismiss();
                runBaseUpdateBatch(resolveInstances(entries), targetRev);
            });
        }
        sd.show();
    }

    private void showChooseBaseInstancesDialog(List<UpdateHubStore.BaseInstanceEntry> entries, Set<String> outdatedIds,
                                               String targetRev) {
        String shortTarget = UpdateManifestLogic.isValidCommitRev(targetRev) ? targetRev.substring(0, 7) : "";
        List<SelectionDialog.Option> opts = new ArrayList<>(entries.size());
        boolean[] initial = new boolean[entries.size()];
        boolean hasOutdated = !outdatedIds.isEmpty();

        for (int i = 0; i < entries.size(); i++) {
            UpdateHubStore.BaseInstanceEntry entry = entries.get(i);
            String curRev = entry.baseRev;
            boolean validCur = UpdateManifestLogic.isValidCommitRev(curRev);
            String sub;
            if (!validCur) {
                sub = I18n.t(S.setsec_comp_base_inst_rev_legacy);
            } else if (outdatedIds.contains(entry.id) && !shortTarget.isEmpty()) {
                sub = I18n.t(S.setsec_comp_base_inst_rev_outdated, curRev.substring(0, 7), shortTarget);
            } else {
                sub = I18n.t(S.setsec_comp_base_inst_rev, curRev.substring(0, 7));
            }
            opts.add(SelectionDialog.Option.of(entry.id, entry.name + " (" + entry.baseProfile + ")", sub));
            initial[i] = hasOutdated ? outdatedIds.contains(entry.id) : true;
        }

        SelectionDialog.showMultiChoice(this, p,
            I18n.t(S.setsec_comp_base_choose_title),
            I18n.t(S.setsec_comp_base_dlg_note),
            opts, initial, I18n.t(S.common_update), checked -> {
                List<UpdateHubStore.BaseInstanceEntry> selected = new ArrayList<>();
                for (int i = 0; i < entries.size() && i < checked.length; i++) {
                    if (checked[i]) selected.add(entries.get(i));
                }
                List<Instance> resolved = resolveInstances(selected);
                if (resolved.isEmpty()) {
                    Toast.makeText(this, I18n.t(S.setsec_comp_base_none_selected), Toast.LENGTH_SHORT).show();
                    return;
                }
                runBaseUpdateBatch(resolved, targetRev);
            });
    }

    private List<Instance> resolveInstances(List<UpdateHubStore.BaseInstanceEntry> entries) {
        List<Instance> out = new ArrayList<>(entries.size());
        for (UpdateHubStore.BaseInstanceEntry entry : entries) {
            Instance inst = InstanceStore.find(this, entry.id);
            if (inst != null) out.add(inst);
        }
        return out;
    }

    /* ======================== ACTIONS ======================== */

    private void startVerifiedApkInstall(ComponentHubLogic.ComponentStatus st, String expectedPkg,
                                         String displayName) {
        if (!CompanionApkInstaller.canRequestPackageInstalls(this)) {
            UiKit.styledConfirmDialog(this, p,
                I18n.t(S.setsec_comp_unknown_src_title),
                I18n.t(S.setsec_comp_unknown_src_msg),
                I18n.t(S.setsec_comp_unknown_src_btn), false, () -> {
                    try {
                        startActivity(CompanionApkInstaller.buildUnknownSourcesIntent(this));
                    } catch (Throwable ignored) {
                        Toast.makeText(this, I18n.t(S.setsec_comp_unknown_src_err), Toast.LENGTH_LONG).show();
                    }
                });
            return;
        }
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_apk_title, displayName),
            I18n.t(S.setsec_comp_apk_stage_connect),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> CompanionApkInstaller.downloadVerifyAndInstall(
                this, expectedPkg, st.availableCode, st.downloadUrl, st.sha256, st.sizeBytes, cancel,
                (stage, pct, done, total) -> {
                    if (progress == null) return;
                    String text;
                    switch (stage) {
                        case CONNECTING:
                            text = I18n.t(S.setsec_comp_apk_stage_connect);
                            break;
                        case DOWNLOADING: {
                            String sz = InstanceStore.formatBytes(done)
                                + (total > 0L ? (" / " + InstanceStore.formatBytes(total)) : "");
                            text = I18n.t(S.setsec_comp_apk_stage_dl, sz);
                            break;
                        }
                        case VERIFYING:
                            text = I18n.t(S.setsec_comp_apk_stage_verify);
                            break;
                        case INSTALLING:
                        default:
                            text = I18n.t(S.setsec_comp_apk_stage_install);
                            break;
                    }
                    progress.onStage(text, pct);
                }),
            res -> {
                Toast.makeText(this, I18n.t(S.setsec_comp_apk_install_launched), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
            },
            null, null);
    }

    private void downloadCastWebClient() {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_cast_web_dl_title),
            I18n.t(S.setsec_cast_web_stage_manifest),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> CastWebStore.downloadOrUpdateWithStatus(app, cancel, progress),
            res -> {
                CastWebLogic.InstalledWebMeta meta = res != null ? res.meta : null;
                castWebMeta = meta;
                String ver = meta != null && !meta.version.isEmpty()
                    ? formatVerTag(meta.version, UpdateManifestLogic.ID_AQUICAST) : "v1";
                int toastKey = (res == null || res.updated)
                    ? S.setsec_cast_web_dl_ok : S.setsec_cast_web_up_to_date;
                Toast.makeText(this, I18n.t(toastKey, ver), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
                render();
            },
            null,
            err -> {
                String msg = (err != null && err.getMessage() != null && !err.getMessage().isEmpty())
                    ? err.getMessage() : I18n.t(S.setsec_op_failed);
                Toast.makeText(this, I18n.t(S.setsec_cast_web_dl_fail, msg), Toast.LENGTH_LONG).show();
                refreshCastMetaAsync();
                UpdateHubStore.refreshSnapshotAsync(this);
            });
    }

    private void removeCastWebClient() {
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this,
            () -> {
                CastWebStore.removeInstalled(app);
                return Boolean.TRUE;
            },
            ok -> {
                castWebMeta = null;
                Toast.makeText(this, I18n.t(S.setsec_cast_web_removed), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
                render();
            },
            err -> UpdateHubStore.refreshSnapshotAsync(this));
    }

    private void runBaseUpdateBatch(List<Instance> targets, String targetRev) {
        if (targets == null || targets.isEmpty()) return;
        Context app = getApplicationContext();
        int total = targets.size();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_base_updating_title),
            I18n.t(S.common_preparing),
            true, I18n.t(S.inst_op_failed_short),
            (cancel, progress) -> {
                try {
                    for (int i = 0; i < total; i++) {
                        if (cancel != null) cancel.check();
                        Instance inst = targets.get(i);
                        final int idx = i;
                        InstanceProvisioner.updateManagedBase(app, inst, targetRev, cancel, (stage, pct) -> {
                            if (progress == null) return;
                            int clamped = Math.max(0, Math.min(100, pct));
                            int overall = ((idx * 100) + clamped) / total;
                            progress.onStage(
                                I18n.t(S.setsec_comp_base_prog_item, idx + 1, total, inst.name, stage),
                                overall);
                        });
                        AppCatalog.invalidate(inst.id);
                    }
                } finally {
                    UpdateHubStore.refreshSnapshotAsync(app);
                }
            },
            () -> {
                Toast.makeText(this, I18n.t(S.setsec_comp_base_upd_done, total), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
                render();
            },
            null, null);
    }

    private void refreshAppCompatNow() {
        Context app = getApplicationContext();
        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.setsec_comp_compat_title),
            I18n.t(S.setsec_comp_compat_refreshing),
            true, I18n.t(S.setsec_op_failed),
            (cancel, progress) -> AppCompatStore.refreshWithStatus(app, cancel),
            outcome -> {
                int key;
                if (outcome == AppCompatStore.RefreshOutcome.UPDATED) {
                    key = S.setsec_comp_compat_refresh_ok;
                } else if (outcome == AppCompatStore.RefreshOutcome.NOT_MODIFIED) {
                    key = S.setsec_comp_compat_refresh_same;
                } else {
                    key = S.setsec_comp_compat_refresh_fail;
                }
                Toast.makeText(this, I18n.t(key), Toast.LENGTH_SHORT).show();
                UpdateHubStore.refreshSnapshotAsync(this);
            },
            null, null);
    }

    private void openPackageAppInfo(String pkgName) {
        if (pkgName == null || pkgName.isEmpty()) return;
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkgName));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
            Toast.makeText(this, I18n.t(S.common_open_app_settings_failed), Toast.LENGTH_LONG).show();
        }
    }

    private void openExternalUrl(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable e) {
            copyToClipboard(I18n.t(S.setsec_link_label), url);
            Toast.makeText(this, I18n.t(S.setsec_link_no_app), Toast.LENGTH_LONG).show();
        }
    }

    private void copyToClipboard(String label, String text) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, I18n.t(S.setsec_comp_link_copied), Toast.LENGTH_SHORT).show();
        }
    }

    static String formatVerTag(String ver, String id) {
        if (ver == null || ver.isEmpty()) return "";
        if (UpdateManifestLogic.ID_MANAGED_BASE.equals(id) || UpdateManifestLogic.ID_GPU_DRIVER.equals(id)) {
            return ver;
        }
        return ver.startsWith("v") ? ver : ("v" + ver);
    }
}
