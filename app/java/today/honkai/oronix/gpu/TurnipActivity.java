package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.CheckBox;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.UpdateHubStore;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.ui.FormBuilder;
import today.honkai.oronix.ui.OronixActivity;
import today.honkai.oronix.ui.SelectionDialog;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.ui.UiKit;

/**
 * Unified GPU Drivers page combining:
 * 1. Recommended One-Tap Setup / Multi-Instance Sync Update card ({@link TurnipLogic#planOneTapGpu}).
 * 2. Host GPU Driver (Android Bionic): mode switch, SHA-256 verified downloads, local .so/.zip import,
 *    circuit breakers, and collapsible version/history browser.
 * 3. Guest GPU Drivers (Linux glibc via {@code oronix-packages} Nix Flake): focused instance or
 *    global multi-instance overview with per-instance update pills, variant catalog, and Reset to Mesa.
 */
public final class TurnipActivity extends OronixActivity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final int REQ_PICK_FILE = 401;

    private static final int HOST_IDLE = 1, HOST_RESTARTED_OK = 2, HOST_RESTART_FAILED = 3, HOST_WINDOWS_OPEN = 4;

    public static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) {
            i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        }
        return i;
    }

    private static final class LocalGpuState {
        final File hostFile;
        final String hostSummary;
        final boolean hasHostFile;
        final TurnipStore.TurnipMeta hostMeta;
        final String hostBlockedErr;
        final String sysBlockedErr;
        final boolean autoSysVkEligible;
        final boolean hasSystemVulkanFeature;
        final String hostMetaFamily;
        final String hostMetaVariant;
        final String hostMetaTag;
        final TurnipStore.InstalledHostInfo activeHostInfo;
        final String liveWaylandGpuLabel;
        final List<Instance> nixInsts;
        final Map<String, TurnipLogic.InstalledGuestInfo> guestById;
        final List<TurnipLogic.InstanceGpuCandidate> candidates;
        final TurnipLogic.InstalledGuestInfo focusedGuest;

        LocalGpuState(File hostFile, String hostSummary, boolean hasHostFile,
                      TurnipStore.TurnipMeta hostMeta, String hostBlockedErr, String sysBlockedErr,
                      boolean autoSysVkEligible, boolean hasSystemVulkanFeature,
                      String hostMetaFamily, String hostMetaVariant, String hostMetaTag,
                      TurnipStore.InstalledHostInfo activeHostInfo, String liveWaylandGpuLabel,
                      List<Instance> nixInsts,
                      Map<String, TurnipLogic.InstalledGuestInfo> guestById,
                      List<TurnipLogic.InstanceGpuCandidate> candidates,
                      TurnipLogic.InstalledGuestInfo focusedGuest) {
            this.hostFile = hostFile;
            this.hostSummary = hostSummary != null ? hostSummary : "";
            this.hasHostFile = hasHostFile;
            this.hostMeta = hostMeta;
            this.hostBlockedErr = hostBlockedErr != null ? hostBlockedErr : "";
            this.sysBlockedErr = sysBlockedErr != null ? sysBlockedErr : "";
            this.autoSysVkEligible = autoSysVkEligible;
            this.hasSystemVulkanFeature = hasSystemVulkanFeature;
            this.hostMetaFamily = hostMetaFamily != null ? hostMetaFamily : "";
            this.hostMetaVariant = hostMetaVariant != null ? hostMetaVariant : "";
            this.hostMetaTag = hostMetaTag != null ? hostMetaTag : "";
            this.activeHostInfo = activeHostInfo;
            this.liveWaylandGpuLabel = liveWaylandGpuLabel != null ? liveWaylandGpuLabel : "";
            this.nixInsts = nixInsts != null ? nixInsts : Collections.emptyList();
            this.guestById = guestById != null ? guestById : Collections.emptyMap();
            this.candidates = candidates != null ? candidates : Collections.emptyList();
            this.focusedGuest = focusedGuest;
        }

        static LocalGpuState empty() {
            return new LocalGpuState(null, "", false, null, "", "",
                false, false, "", "", "", null, "",
                Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), null);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();
    private final AtomicInteger localGen = new AtomicInteger();

    private boolean focusHost, isArm64, loading, fromCache, familyInitialized, variantInitialized;
    private boolean hostCatalogExpanded, opRunning, localStateLoaded;
    private int pendingScrollY = -1;
    private String instanceId, gpuRenderer = "", loadError = "", selectedFamily = "", selectedVariant = "";
    private TurnipLogic.DeviceRecommendation recommendation = TurnipLogic.DeviceRecommendation.unknown();
    private LocalGpuState localState = LocalGpuState.empty();
    private String lastNetSig = "";
    private TurnipLogic.DriverCatalog catalog;
    private HttpClient.CancelToken fetchCancel;

    @Override
    protected boolean tracksWaylandForeground() {
        return false;
    }

    @Override
    protected boolean canAutoRecreate() {
        return !opRunning && !hasActiveProgress();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        focusHost = in != null && in.getBooleanExtra(EXTRA_IS_HOST, false);
        instanceId = (!focusHost && in != null) ? in.getStringExtra(EXTRA_INSTANCE_ID) : null;
        hostCatalogExpanded = focusHost;
        if (instanceId != null && InstanceStore.find(this, instanceId) == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        isArm64 = "arm64-v8a".equals(InstanceProvisioner.deviceAbi());
        if (isArm64) {
            gpuRenderer = GpuDeviceProbe.cachedGpuRenderer();
            recommendation = recFor(null, gpuRenderer);
        }
        lastNetSig = currentNetSig();

        initSubPage(I18n.t(S.turnip_title_unified), "", false);
        if (isArm64) {
            ImageView net = UiKit.iconButton(this, p, R.drawable.ic_tune, p.textPrimary, I18n.t(S.turnip_net_settings));
            net.setOnClickListener(v -> openNetworkSettings());
            page.rightActions.addView(net);
            ImageView refresh = UiKit.iconButton(this, p, R.drawable.ic_refresh, p.textPrimary, I18n.t(S.turnip_refresh_list_cd));
            refresh.setOnClickListener(v -> fetchCatalog(true));
            page.rightActions.addView(refresh);
        }

        render();
        if (isArm64) {
            refreshLocalStateAsync();
            fetchCatalog(false);
        }
    }

    @Override
    protected void onOronixResume() {
        if (isArm64) refreshLocalStateAsync();
        String sig = currentNetSig();
        if (isArm64 && !sig.equals(lastNetSig)) {
            lastNetSig = sig;
            fetchCatalog(true);
        } else {
            render();
        }
    }

    @Override
    protected void onDestroy() {
        fetchGen.incrementAndGet();
        localGen.incrementAndGet();
        if (fetchCancel != null) fetchCancel.cancel();
        super.onDestroy();
    }

    private void refreshLocalStateAsync() {
        if (!isArm64) return;
        int gen = localGen.incrementAndGet();
        Context app = getApplicationContext();
        String focusId = instanceId;
        AsyncActionRunner.runAsync(this, () -> loadLocalGpuState(app, focusId), next -> {
            if (gen != localGen.get() || !isAlive()) return;
            localState = next != null ? next : LocalGpuState.empty();
            localStateLoaded = true;
            render();
        }, null);
    }

    private static LocalGpuState loadLocalGpuState(Context app, String focusInstanceId) {
        File hostFile = TurnipStore.hostTurnipFile(app);
        String hostSummary = TurnipStore.hostTurnipSummary(hostFile);
        boolean hasHostFile = !hostSummary.isEmpty();
        TurnipStore.TurnipMeta hostMeta = hasHostFile ? TurnipStore.getHostTurnipMeta(app, hostFile) : null;
        String hostBlockedErr = TurnipStore.hostTurnipBlockedError(app);
        String sysBlockedErr = TurnipStore.hostSysVkBlockedError(app);
        boolean autoSysVkEligible = TurnipStore.isAutoSysVkEligible(app);
        boolean hasSysVkFeature = TurnipStore.hasSystemVulkanFeature(app);
        String hostMetaFamily = (hostMeta != null && !hostMeta.family.isEmpty())
            ? hostMeta.family : (hasHostFile ? TurnipLogic.inferFamilyFromFileName(hostFile.getName()) : "");
        String hostMetaVariant = hostMeta != null ? hostMeta.variant : "";
        String hostMetaTag = hostMeta != null ? hostMeta.tag : "";
        TurnipStore.InstalledHostInfo activeHostInfo = TurnipStore.readActiveHostDriver(app);
        String liveWaylandGpuLabel = WaylandServer.isRunning() ? WaylandServer.gpuStatusLabel(app) : "";

        List<Instance> nixInsts = new ArrayList<>();
        for (Instance i : InstanceStore.list(app)) {
            if (i != null && new File(i.rootfsDir(), "usr/bin/nix").exists()) nixInsts.add(i);
        }
        Map<String, TurnipLogic.InstalledGuestInfo> guestById = new HashMap<>(nixInsts.size());
        List<TurnipLogic.InstanceGpuCandidate> candidates = new ArrayList<>(nixInsts.size());
        String globalVkIcd = PrefsStore.getVkIcd(app);
        for (Instance item : nixInsts) {
            String customIcd = (item.vkIcd != null ? item.vkIcd : globalVkIcd).trim();
            TurnipLogic.InstalledGuestInfo gi = TurnipStore.readInstalledGuestTurnip(app, item);
            guestById.put(item.id, gi);
            candidates.add(new TurnipLogic.InstanceGpuCandidate(
                item.id, item.name, true, item.effectiveBaseProfile(),
                !customIcd.isEmpty(), LinuxService.isRunning(item.id), gi));
        }
        TurnipLogic.InstalledGuestInfo focusedGuest = null;
        if (focusInstanceId != null && !focusInstanceId.isEmpty()) {
            if (guestById.containsKey(focusInstanceId)) {
                focusedGuest = guestById.get(focusInstanceId);
            } else {
                Instance fi = InstanceStore.find(app, focusInstanceId);
                if (fi != null) focusedGuest = TurnipStore.readInstalledGuestTurnip(app, fi);
            }
        }
        return new LocalGpuState(
            hostFile, hostSummary, hasHostFile, hostMeta, hostBlockedErr, sysBlockedErr,
            autoSysVkEligible, hasSysVkFeature, hostMetaFamily, hostMetaVariant, hostMetaTag,
            activeHostInfo, liveWaylandGpuLabel, nixInsts, guestById, candidates, focusedGuest);
    }

    private ScrollView pageScrollView() {
        if (page == null || page.col == null) return null;
        ViewParent p1 = page.col.getParent();
        ViewParent p2 = p1 != null ? p1.getParent() : null;
        return p2 instanceof ScrollView ? (ScrollView) p2 : null;
    }

    private void restoreScrollPosition(ScrollView sv, int savedScrollY) {
        if (sv != null && savedScrollY > 0) {
            sv.post(() -> {
                int targetY = pendingScrollY;
                pendingScrollY = -1;
                if (targetY > 0 && isAlive()) {
                    sv.scrollTo(0, targetY);
                }
            });
        } else {
            pendingScrollY = -1;
        }
    }

    private Instance currentInstance() { return instanceId != null ? InstanceStore.find(this, instanceId) : null; }

    private TurnipLogic.DriverFamily activeFamily() {
        return catalog != null ? catalog.familyOrDefault(selectedFamily) : null;
    }

    private String recommendedVariantForFamily(TurnipLogic.DriverFamily fam) {
        if (fam == null || !recommendation.isSupported()) return "";
        return fam.id.equals(recommendation.family) ? recommendation.variant : "";
    }

    private void initSelectedFamilyIfNeeded(TurnipStore.TurnipMeta hostMeta, TurnipLogic.InstalledGuestInfo guestInfo) {
        if (familyInitialized || catalog == null) return;
        familyInitialized = true;
        if (focusHost && hostMeta != null && !hostMeta.family.isEmpty() && catalog.family(hostMeta.family) != null) {
            selectedFamily = hostMeta.family;
        } else if (guestInfo != null && !guestInfo.family.isEmpty() && catalog.family(guestInfo.family) != null) {
            selectedFamily = guestInfo.family;
        } else if (hostMeta != null && !hostMeta.family.isEmpty() && catalog.family(hostMeta.family) != null) {
            selectedFamily = hostMeta.family;
        } else if (recommendation.isSupported() && catalog.family(recommendation.family) != null) {
            selectedFamily = recommendation.family;
        } else {
            TurnipLogic.DriverFamily def = catalog.familyOrDefault("");
            selectedFamily = def != null ? def.id : TurnipLogic.FAMILY_TURNIP;
        }
    }

    private String currentNetSig() {
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String tok = PrefsStore.getGithubToken(this);
        String tokFp = tok.isEmpty() ? "" : PosixFs.sha256Hex(tok.getBytes(StandardCharsets.UTF_8));
        return effProxy + "|" + PrefsStore.getGithubMirrorMode(this) + "|" + PrefsStore.getGithubCustomMirror(this) + "|" + tokFp;
    }

    private void openNetworkSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
    }

    private void render() {
        if (!isAlive() || page == null) return;
        Instance inst = currentInstance();
        if (instanceId != null && inst == null) { finish(); return; }

        ScrollView sv = pageScrollView();
        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : (sv != null ? sv.getScrollY() : 0);
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();

        try {
            page.setTitle(I18n.t(S.turnip_title_unified));
            String subtitle = inst != null
                ? I18n.t(S.turnip_sub_unified_inst, inst.name)
                : I18n.t(S.turnip_sub_unified_global);
            if (isArm64) {
                String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
                if (recommendation.isSupported() && !hw.isEmpty()) {
                    subtitle += "\n" + I18n.t(S.turnip_device_rec, hw, recommendation.variant);
                }
            }
            page.setSubtitle(subtitle);

            FormBuilder form = FormBuilder.into(this, p, page.col);
            if (!isArm64) {
                form.card(4, card -> card.info(I18n.t(S.turnip_unsupported_arch),
                    I18n.t(S.turnip_unsupported_arch_sub, InstanceProvisioner.deviceAbi())));
                return;
            }

            /* Read off-thread computed LocalGpuState (zero UI-thread disk/PM/SHA-256 I/O). */
            LocalGpuState ls = localState;
            String hostSummary = ls.hostSummary;
            boolean hasHostFile = ls.hasHostFile;
            TurnipStore.TurnipMeta hostMeta = ls.hostMeta;
            String hostBlockedErr = ls.hostBlockedErr;
            String sysBlockedErr = ls.sysBlockedErr;
            String hostMode = PrefsStore.getHostGpuMode(this);
            boolean hostTripped = hasHostFile && !hostBlockedErr.isEmpty();
            boolean sysVkEligibleAndActive = ls.autoSysVkEligible
                && ls.hasSystemVulkanFeature
                && sysBlockedErr.isEmpty();

            List<Instance> nixInsts = ls.nixInsts;
            Map<String, TurnipLogic.InstalledGuestInfo> guestById = ls.guestById;
            List<TurnipLogic.InstanceGpuCandidate> candidates = ls.candidates;
            TurnipLogic.InstalledGuestInfo focusedGuest = ls.focusedGuest;

            if (catalog != null && localStateLoaded) {
                initSelectedFamilyIfNeeded(hostMeta, focusedGuest);
            }

            TurnipLogic.OneTapGpuPlan plan = TurnipLogic.planOneTapGpu(
                recommendation, catalog, hostMode, hasHostFile,
                ls.hostMetaFamily, ls.hostMetaVariant, ls.hostMetaTag,
                hostTripped, sysVkEligibleAndActive, candidates);

            /* Section 1: Top Primary Path — Recommended One-Tap Setup / Sync Update */
            boolean catalogCardRendered = renderOneTapSection(form, plan, nixInsts);

            /* Section 2: Host GPU Driver (Android / Wayland Compositor) */
            catalogCardRendered = renderHostSection(form, ls, hostSummary, hasHostFile, hostMeta,
                hostBlockedErr, sysBlockedErr, hostMode, catalogCardRendered);

            /* Section 3: Guest GPU Drivers (Linux Instances · oronix-packages) */
            renderGuestSection(form, inst, focusedGuest, ls.activeHostInfo, nixInsts, guestById, catalogCardRendered);
        } finally {
            restoreScrollPosition(sv, savedScrollY);
        }
    }

    /* ======================== SECTION 1: ONE-TAP SETUP / SYNC ======================== */

    private boolean renderOneTapSection(FormBuilder form, TurnipLogic.OneTapGpuPlan plan, List<Instance> nixInsts) {
        switch (plan.actionType) {
            case INSTALL_RECOMMENDED:
            case SYNC_AND_UPDATE: {
                boolean isInstall = plan.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED;
                LinearLayout card = UiKit.groupedCard(this, p);
                card.setPadding(dp(18), dp(16), dp(18), dp(16));

                LinearLayout titleRow = new LinearLayout(this);
                titleRow.setOrientation(LinearLayout.HORIZONTAL);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView titleTv = UiKit.text(this,
                    I18n.t(isInstall ? S.turnip_onetap_install_title : S.turnip_onetap_sync_title),
                    16f, p.textPrimary, UiKit.SANS_BOLD);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                tlp.setMarginEnd(dp(8));
                titleRow.addView(titleTv, tlp);
                if (!plan.targetVariant.isEmpty()) {
                    String badge = !plan.familyDisplayName.isEmpty()
                        ? (TurnipLogic.familyShortName(plan.familyId) + " · " + plan.targetVariant)
                        : plan.targetVariant;
                    titleRow.addView(UiKit.pill(this, badge, p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                }
                card.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

                StringBuilder lines = new StringBuilder();
                if (plan.needsHostAction && plan.targetHostAsset != null) {
                    lines.append(I18n.t(plan.hostActionIsUpdate
                        ? S.turnip_onetap_line_host_update : S.turnip_onetap_line_host_install,
                        plan.targetVariant, plan.targetHostAsset.tag, formatSize(plan.targetHostAsset.size)));
                } else if (plan.hostAlreadySysVk) {
                    lines.append(I18n.t(S.turnip_onetap_line_host_sysvk));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_host_ready));
                }
                lines.append('\n');
                if (plan.defaultSelectedInstanceCount > 0 && plan.targetGuestRelease != null) {
                    lines.append(I18n.p(S.turnip_onetap_line_guest_count_one, S.turnip_onetap_line_guest_count_other,
                        plan.defaultSelectedInstanceCount, plan.defaultSelectedInstanceCount,
                        plan.targetVariant, plan.targetGuestRelease.tag));
                } else if (nixInsts.isEmpty()) {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_none));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_ready));
                }

                TextView sumTv = UiKit.text(this, lines.toString(), 13f, p.textSecondary, UiKit.SANS);
                sumTv.setLineSpacing(dp(2.5f), 1f);
                sumTv.setPadding(0, dp(8), 0, dp(14));
                card.addView(sumTv, UiKit.lpMatchWrap(this, 0, 0));

                LinearLayout btn = UiKit.tonalButton(this,
                    I18n.t(isInstall ? S.turnip_onetap_btn_setup : S.turnip_onetap_btn_sync),
                    R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
                btn.setOnClickListener(v -> showOneTapConfirmDialog(plan, nixInsts));
                card.addView(btn, UiKit.lpMatchWrap(this, 0, 0));

                form.addView(card, 4);
                return false;
            }
            case UP_TO_DATE: {
                form.card(4, card -> card.info(
                    I18n.t(S.turnip_onetap_uptodate_title),
                    I18n.t(S.turnip_onetap_uptodate_sub, plan.familyDisplayName, plan.targetVariant),
                    UiKit.pill(this, I18n.t(S.turnip_onetap_uptodate_pill),
                        p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 24, 11.5f, 999f)));
                return false;
            }
            case UNSUPPORTED_DEVICE: {
                if (recommendation.isUnsupportedKnown()) {
                    String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
                    String reason = !recommendation.unsupportedReason.isEmpty()
                        ? recommendation.unsupportedReason
                        : I18n.t(S.turnip_device_unsupported_generic, hw.isEmpty() ? "unknown" : hw);
                    form.banner(reason, p.dangerSoft, p.danger, 4, 4);
                } else {
                    form.banner(I18n.t(S.turnip_onetap_unknown_device_banner), p.surfaceMuted, p.textSecondary, 4, 4);
                }
                return false;
            }
            case HOST_DISABLED: {
                form.banner(I18n.t(S.turnip_onetap_host_disabled_banner), p.surfaceMuted, p.textSecondary, 4, 4);
                return false;
            }
            case NO_CATALOG:
            default: {
                if (catalog == null) {
                    ensureCatalogReadyCard(form);
                    return true;
                }
                return false;
            }
        }
    }

    private void showOneTapConfirmDialog(TurnipLogic.OneTapGpuPlan plan, List<Instance> nixInsts) {
        if (plan == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        /* Host block */
        TextView hostHdr = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_host_hdr), 12.5f, p.textSecondary, UiKit.SANS_MED);
        hostHdr.setPadding(dp(2), 0, dp(2), dp(6));
        box.addView(hostHdr);

        LinearLayout hostCard = UiKit.groupedCard(this, p);
        hostCard.setBackground(UiKit.roundRect(this, p.bg, 12f));
        hostCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        final CheckBox hostCb;
        if (plan.needsHostAction && plan.targetHostAsset != null) {
            hostCb = new CheckBox(this);
            hostCb.setText(I18n.t(plan.hostActionIsUpdate
                ? S.turnip_onetap_dlg_host_update_cb : S.turnip_onetap_dlg_host_install_cb,
                plan.targetVariant, plan.targetHostAsset.tag, formatSize(plan.targetHostAsset.size)));
            hostCb.setTextColor(p.textPrimary);
            hostCb.setTextSize(13.5f);
            hostCb.setChecked(true);
            hostCard.addView(hostCb, UiKit.lpMatchWrap(this, 0, 0));

            TurnipLogic.DriverFamily fam = catalog != null ? catalog.family(plan.familyId) : null;
            String repo = fam != null ? fam.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;
            TextView hostMetaTv = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_host_verify_sub, repo),
                11.5f, p.textTertiary, UiKit.SANS);
            hostMetaTv.setPadding(dp(32), dp(2), dp(4), 0);
            hostCard.addView(hostMetaTv);
        } else {
            hostCb = null;
            String note = plan.hostAlreadySysVk
                ? I18n.t(S.turnip_onetap_dlg_host_sysvk_note)
                : I18n.t(S.turnip_onetap_dlg_host_ready_note);
            TextView hostReadyTv = UiKit.text(this, note, 13f, p.greenPillText, UiKit.SANS_MED);
            hostReadyTv.setPadding(dp(2), dp(2), dp(2), dp(2));
            hostCard.addView(hostReadyTv);
        }
        box.addView(hostCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Guest instances block */
        TextView guestHdr = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_guest_hdr), 12.5f, p.textSecondary, UiKit.SANS_MED);
        guestHdr.setPadding(dp(2), dp(14), dp(2), dp(6));
        box.addView(guestHdr);

        LinearLayout guestCard = UiKit.groupedCard(this, p);
        guestCard.setBackground(UiKit.roundRect(this, p.bg, 12f));
        guestCard.setPadding(dp(12), dp(8), dp(12), dp(8));

        final List<CheckBox> guestChecks = new ArrayList<>(plan.instanceItems.size());
        final List<TurnipLogic.InstanceGpuPlanItem> guestItems = new ArrayList<>(plan.instanceItems.size());

        if (plan.instanceItems.isEmpty()) {
            TextView emptyTv = UiKit.text(this, I18n.t(S.turnip_onetap_line_guest_none), 13f, p.textTertiary, UiKit.SANS);
            emptyTv.setPadding(dp(2), dp(4), dp(2), dp(4));
            guestCard.addView(emptyTv);
        } else {
            for (int i = 0; i < plan.instanceItems.size(); i++) {
                TurnipLogic.InstanceGpuPlanItem item = plan.instanceItems.get(i);
                if (i > 0) guestCard.addView(UiKit.hairline(this, p, 4));

                LinearLayout itemRow = new LinearLayout(this);
                itemRow.setOrientation(LinearLayout.VERTICAL);
                itemRow.setPadding(0, dp(6), 0, dp(6));

                boolean isCustomIcd = "custom_icd".equals(item.skipReason);
                boolean isUpToDate = "up_to_date".equals(item.skipReason);
                boolean isCli = "cli".equals(item.skipReason);
                boolean selectable = !isCustomIcd && !isUpToDate && !"non_nix".equals(item.skipReason)
                    && item.needsAction && !item.targetAttr.isEmpty();

                CheckBox cb = new CheckBox(this);
                cb.setText(isCli ? I18n.t(S.turnip_onetap_dlg_inst_cli_tag, item.instanceName) : item.instanceName);
                cb.setTextSize(13.5f);
                cb.setTextColor(selectable ? p.textPrimary : p.textTertiary);
                cb.setEnabled(selectable);
                cb.setChecked(selectable && item.defaultSelected);
                itemRow.addView(cb, UiKit.lpMatchWrap(this, 0, 0));

                String detail;
                int detailColor = p.textSecondary;
                if (isCustomIcd) {
                    detail = I18n.t(S.turnip_onetap_dlg_inst_custom_icd);
                    detailColor = p.textTertiary;
                } else if (isUpToDate) {
                    detail = I18n.t(S.turnip_onetap_dlg_inst_uptodate,
                        item.currentSummary.isEmpty() ? plan.targetVariant : item.currentSummary);
                    detailColor = p.greenPillText;
                } else if (!selectable) {
                    detail = I18n.t(S.turnip_onetap_dlg_inst_no_guest);
                    detailColor = p.textTertiary;
                } else if (isCli) {
                    detail = I18n.t(S.turnip_onetap_dlg_inst_cli_sub, plan.targetVariant, item.targetTag);
                } else if (!item.currentSummary.isEmpty()) {
                    String tgt = item.isUpdate ? item.targetTag : (plan.targetVariant + " · " + item.targetTag);
                    detail = I18n.t(S.turnip_onetap_dlg_inst_update_sub, item.currentSummary, tgt);
                } else {
                    detail = I18n.t(S.turnip_onetap_dlg_inst_install_sub, plan.targetVariant, item.targetTag);
                }
                if (selectable && item.isRunning) {
                    detail += "\n" + I18n.t(S.turnip_onetap_dlg_inst_running_note);
                }

                TextView subTv = UiKit.text(this, detail, 11.5f, detailColor, UiKit.SANS);
                subTv.setLineSpacing(dp(1.5f), 1f);
                subTv.setPadding(dp(32), dp(1), dp(4), 0);
                itemRow.addView(subTv);

                guestCard.addView(itemRow, UiKit.lpMatchWrap(this, 0, 0));
                if (selectable) {
                    guestChecks.add(cb);
                    guestItems.add(item);
                }
            }
        }
        box.addView(guestCard, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(box);

        boolean isInstall = plan.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED;
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p,
            I18n.t(isInstall ? S.turnip_onetap_dlg_title_setup : S.turnip_onetap_dlg_title_sync), sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);

        final LinearLayout[] primaryBtnRef = { null };
        Runnable refreshPrimaryState = () -> {
            int selCount = (hostCb != null && hostCb.isChecked()) ? 1 : 0;
            for (CheckBox cb : guestChecks) if (cb.isChecked()) selCount++;
            LinearLayout btn = primaryBtnRef[0];
            if (btn == null) return;
            btn.setAlpha(selCount > 0 ? 1f : 0.45f);
            for (int i = 0; i < btn.getChildCount(); i++) {
                View c = btn.getChildAt(i);
                if (c instanceof TextView) {
                    ((TextView) c).setText(I18n.t(S.turnip_onetap_dlg_start_btn, selCount));
                    break;
                }
            }
        };

        LinearLayout primaryBtn = sd.addPrimaryAction(p, I18n.t(S.turnip_onetap_dlg_start_btn, 0), () -> {
            boolean doHost = hostCb != null && hostCb.isChecked();
            Map<String, Instance> byId = new HashMap<>(nixInsts.size());
            for (Instance item : nixInsts) byId.put(item.id, item);

            List<Instance> chosenGuests = new ArrayList<>();
            for (int i = 0; i < guestChecks.size(); i++) {
                if (guestChecks.get(i).isChecked()) {
                    Instance found = byId.get(guestItems.get(i).instanceId);
                    if (found == null) found = InstanceStore.find(this, guestItems.get(i).instanceId);
                    if (found != null) chosenGuests.add(found);
                }
            }
            if (!doHost && chosenGuests.isEmpty()) {
                Toast.makeText(this, I18n.t(S.turnip_onetap_dlg_nothing_selected), Toast.LENGTH_SHORT).show();
                return;
            }
            sd.dismiss();
            executeOneTapPlan(plan, doHost, chosenGuests);
        });
        primaryBtnRef[0] = primaryBtn;

        if (hostCb != null) hostCb.setOnCheckedChangeListener((b, ch) -> refreshPrimaryState.run());
        for (CheckBox cb : guestChecks) cb.setOnCheckedChangeListener((b, ch) -> refreshPrimaryState.run());
        refreshPrimaryState.run();
        sd.show();
    }

    private void executeOneTapPlan(TurnipLogic.OneTapGpuPlan plan, boolean doHost, List<Instance> guestTargets) {
        Context app = getApplicationContext();
        int totalSteps = (doHost ? 1 : 0) + guestTargets.size();
        if (totalSteps <= 0) return;

        TurnipLogic.DriverFamily fam = catalog != null ? catalog.family(plan.familyId) : null;
        String hostRepo = fam != null ? fam.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;
        String targetAttr = plan.targetGuestRelease != null ? plan.targetGuestRelease.openglDriverAttr : "";

        AtomicBoolean hostSucceeded = new AtomicBoolean(false);
        AtomicInteger hostState = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> liveGpu = new AtomicReference<>("");
        AtomicInteger completedCount = new AtomicInteger(0);
        AtomicInteger guestOkCount = new AtomicInteger(0);
        AtomicInteger runningGuestUpdated = new AtomicInteger(0);
        List<String> errs = Collections.synchronizedList(new ArrayList<>());

        runOp(I18n.t(S.turnip_onetap_op_title), true, (cancel, progress) -> {
            int step = 0;
            try {
                if (doHost && plan.targetHostAsset != null) {
                    if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                    int curStep = ++step;
                    int basePct = ((curStep - 1) * 100) / totalSteps;
                    int span = Math.max(1, 100 / totalSteps);
                    try {
                        TurnipRepo.downloadAndInstallHost(app, plan.familyId, hostRepo, plan.targetHostAsset,
                            PrefsStore.getProxy(app), cancel, (text, subPct) -> {
                                int overall = Math.min(98, basePct + (Math.max(0, subPct) * span) / 100);
                                progress.onStage(
                                    totalSteps == 1 ? text : I18n.t(S.turnip_onetap_stage_host, curStep, totalSteps, text),
                                    Math.max(1, overall));
                            });
                        hostSucceeded.set(true);
                        completedCount.incrementAndGet();
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable e) {
                        if (totalSteps == 1) {
                            throw (e instanceof Exception) ? (Exception) e : new Exception(e.getMessage(), e);
                        }
                        String em = e.getMessage() != null ? e.getMessage() : e.toString();
                        errs.add("• " + I18n.t(S.turnip_side_host) + ": " + em);
                    }
                }

                for (Instance inst : guestTargets) {
                    if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                    int curStep = ++step;
                    int basePct = ((curStep - 1) * 100) / totalSteps;
                    int span = Math.max(1, 100 / totalSteps);
                    try {
                        InstanceProvisioner.installGuestTurnipFromFlake(app, inst, targetAttr, cancel, (stage, subPct) -> {
                            int overall = Math.min(98, basePct + (Math.max(0, subPct) * span) / 100);
                            progress.onStage(
                                totalSteps == 1 ? stage : I18n.t(S.turnip_flake_batch_progress, curStep, totalSteps, inst.name, stage),
                                Math.max(1, overall));
                        });
                        guestOkCount.incrementAndGet();
                        completedCount.incrementAndGet();
                        if (LinuxService.isRunning(inst.id)) {
                            runningGuestUpdated.incrementAndGet();
                        }
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable e) {
                        if (totalSteps == 1) {
                            throw (e instanceof Exception) ? (Exception) e : new Exception(e.getMessage(), e);
                        }
                        String em = e.getMessage() != null ? e.getMessage() : e.toString();
                        errs.add("• " + inst.name + ": " + em);
                    }
                }

                if (hostSucceeded.get()) {
                    hostState.set(evaluateAndMaybeRestartWayland(app, progress));
                    liveGpu.set(WaylandServer.gpuStatusLabel(app));
                }
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            if (!plan.familyId.isEmpty()) selectedFamily = plan.familyId;
            if (!plan.targetVariant.isEmpty()) selectedVariant = plan.targetVariant;
            refreshLocalStateAsync();

            boolean hasRunningGuest = runningGuestUpdated.get() > 0;
            String runningSuffix = hasRunningGuest ? ("\n\n" + I18n.t(S.turnip_onetap_done_running_note)) : "";
            int hs = hostState.get();

            if (!errs.isEmpty()) {
                String msg = I18n.t(S.turnip_onetap_done_partial, completedCount.get(), errs.size(),
                    String.join("\n", errs)) + runningSuffix;
                if (hostSucceeded.get() && (hs == HOST_WINDOWS_OPEN || hs == HOST_RESTART_FAILED)) {
                    promptRestartWayland(I18n.t(S.turnip_op_failed),
                        msg + "\n\n" + I18n.t(S.turnip_updated_host_msg));
                } else {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_op_failed), msg,
                        I18n.t(S.common_ok), false, null);
                }
                return;
            }

            if (hostSucceeded.get() && (hs == HOST_WINDOWS_OPEN || hs == HOST_RESTART_FAILED)) {
                promptRestartWayland(I18n.t(S.turnip_updated_host_title),
                    I18n.t(S.turnip_updated_host_msg) + runningSuffix);
            } else if (hostSucceeded.get() && hs == HOST_RESTARTED_OK) {
                String msg = guestOkCount.get() > 0
                    ? I18n.t(S.turnip_onetap_done_host_guest_toast, liveGpu.get(), guestOkCount.get())
                    : I18n.t(S.turnip_host_live_toast, liveGpu.get());
                if (hasRunningGuest) msg += " · " + I18n.t(S.turnip_onetap_done_running_note);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            } else if (hostSucceeded.get() && guestOkCount.get() == 0 && plan.targetHostAsset != null) {
                Toast.makeText(this, I18n.t(S.turnip_installed_host_next,
                    I18n.t(S.turnip_installed_toast, plan.targetHostAsset.tag, plan.targetVariant)),
                    Toast.LENGTH_LONG).show();
            } else {
                String msg = guestOkCount.get() > 0 && plan.targetGuestRelease != null
                    ? I18n.t(S.turnip_flake_batch_done, plan.targetVariant, guestOkCount.get())
                    : I18n.t(S.turnip_onetap_done_toast);
                if (hasRunningGuest) msg += " · " + I18n.t(S.turnip_onetap_done_running_note);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    /* ======================== SECTION 2: HOST GPU DRIVER ======================== */

    private boolean renderHostSection(FormBuilder form, LocalGpuState ls, String summary, boolean hasFile,
                                      TurnipStore.TurnipMeta meta, String blockedErr, String sysBlockedErr,
                                      String hostMode, boolean catalogCardShown) {
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode) && ls.autoSysVkEligible);
        boolean hasSysVk = sysAllowed && ls.hasSystemVulkanFeature;
        String liveGpuLine = !ls.liveWaylandGpuLabel.isEmpty() ? ("\n" + ls.liveWaylandGpuLabel) : "";
        String label = (meta != null && !meta.displayName().isEmpty()) ? meta.displayName() : "";

        TurnipLogic.DriverAsset updateAsset = (catalog != null && meta != null)
            ? catalog.findHostUpdateAcrossFamilies(meta.family, meta.repo, meta.tag, meta.variant) : null;
        TurnipLogic.DriverFamily updateFam = (catalog != null && meta != null)
            ? catalog.familyOrDefault(meta.family) : null;

        boolean hostCustomActive = hasFile
            && (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode)
                || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(hostMode));
        TurnipLogic.VariantMismatch hostMismatch = (isArm64 && hostCustomActive && meta != null)
            ? TurnipLogic.evaluateVariantMismatch(recommendation, meta.family, meta.variant, "", "")
            : TurnipLogic.VariantMismatch.NONE;
        if (hostMismatch.hasMismatch()) {
            form.banner(TurnipLogic.formatMismatchSummary(hostMismatch), p.dangerSoft, p.danger, 12, 0);
        }

        form.section(I18n.t(S.turnip_sec_host_driver), card -> {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostMode)) {
                card.info(I18n.t(S.turnip_status_host_off), I18n.t(S.turnip_using_shm),
                    UiKit.pill(this, I18n.t(S.turnip_pill_off), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)) {
                if (!sysBlockedErr.isEmpty()) {
                    card.info(I18n.t(S.turnip_status_sysvk_ready), I18n.t(S.turnip_status_sysvk_tripped, sysBlockedErr),
                        UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f));
                } else {
                    card.info(I18n.t(S.turnip_status_sysvk_ready),
                        I18n.t(S.turnip_status_sysvk_sub) + liveGpuLine,
                        UiKit.pill(this, I18n.t(S.turnip_pill_sysvk), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
                }
            } else if (hasFile && !blockedErr.isEmpty()) {
                card.info(label.isEmpty() ? I18n.t(S.turnip_imported_custom) : label,
                    I18n.t(S.turnip_tripped_sub, blockedErr, summary),
                    UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f));
            } else if (hasFile) {
                card.info(label.isEmpty() ? I18n.t(S.turnip_installed_custom) : label,
                    summary + liveGpuLine,
                    UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
            } else if (hasSysVk) {
                if (!sysBlockedErr.isEmpty()) {
                    card.info(I18n.t(S.turnip_status_sysvk_ready), I18n.t(S.turnip_status_sysvk_tripped, sysBlockedErr),
                        UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f));
                } else {
                    card.info(I18n.t(S.turnip_status_sysvk_ready),
                        I18n.t(S.turnip_status_sysvk_sub) + liveGpuLine,
                        UiKit.pill(this, I18n.t(S.turnip_pill_sysvk), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
                }
            } else {
                card.info(I18n.t(S.turnip_not_configured), I18n.t(S.turnip_using_shm),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            }

            card.nav(I18n.t(S.turnip_host_mode_title), PrefsStore.hostGpuModeSubtitle(hostMode),
                PrefsStore.hostGpuModeLabel(hostMode), this::showHostGpuModeDialog);

            if (updateAsset != null) {
                card.row(I18n.t(S.turnip_update_available, updateAsset.tag),
                    I18n.t(S.turnip_update_sub, meta.tag, updateAsset.variant, formatSize(updateAsset.size)),
                    UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                    () -> confirmDownloadHost(updateFam, updateAsset));
            }

            card.nav(I18n.t(S.turnip_import_custom), I18n.t(S.turnip_import_custom_sub), this::openFilePicker);

            if (hasFile && !blockedErr.isEmpty()) {
                card.nav(I18n.t(S.turnip_reset_breaker), I18n.t(S.turnip_reset_breaker_sub), () -> {
                    Context app = getApplicationContext();
                    AsyncActionRunner.runAsync(this, () -> {
                        TurnipStore.resetHostTurnipBreaker(app);
                        WaylandServer.clearCachedGpuFlags();
                        UpdateHubStore.refreshSnapshotAsync(app);
                        return Boolean.TRUE;
                    }, ok -> {
                        refreshLocalStateAsync();
                        Toast.makeText(this, I18n.t(S.turnip_breaker_reset_toast), Toast.LENGTH_SHORT).show();
                    }, null);
                });
            }
            if (!sysBlockedErr.isEmpty()) {
                card.nav(I18n.t(S.turnip_reset_sysvk_breaker), I18n.t(S.turnip_reset_sysvk_breaker_sub), () -> {
                    Context app = getApplicationContext();
                    AsyncActionRunner.runAsync(this, () -> {
                        TurnipStore.resetHostSysVkBreaker(app);
                        WaylandServer.clearCachedGpuFlags();
                        UpdateHubStore.refreshSnapshotAsync(app);
                        return Boolean.TRUE;
                    }, ok -> {
                        refreshLocalStateAsync();
                        Toast.makeText(this, I18n.t(S.turnip_breaker_reset_toast), Toast.LENGTH_SHORT).show();
                    }, null);
                });
            }
            if (hasFile) {
                card.action(I18n.t(S.turnip_rm_host), I18n.t(S.turnip_rm_host_sub), true, this::confirmRemoveHost);
            }

            /* Expandable/collapsible Host driver version & history browser */
            String toggleLabel = (hostCatalogExpanded ? "▾ " : "▸ ")
                + I18n.t(hostCatalogExpanded ? S.turnip_browse_host_versions_hide : S.turnip_browse_host_versions_expand);
            card.row(I18n.t(S.turnip_browse_host_versions), I18n.t(S.turnip_browse_host_versions_sub),
                UiKit.pill(this, toggleLabel,
                    hostCatalogExpanded ? p.accentSoft : p.surfaceMuted,
                    hostCatalogExpanded ? p.accentText : p.textSecondary, 0, 26, 11.5f, 999f),
                () -> {
                    hostCatalogExpanded = !hostCatalogExpanded;
                    render();
                });
        });

        if (!hostCatalogExpanded) return catalogCardShown;

        addCatalogHeader(I18n.t(S.turnip_sec_online), "drivers.json");
        if (catalog == null) {
            if (!catalogCardShown) {
                ensureCatalogReadyCard(form);
                return true;
            }
            return true;
        }

        addFamilyChipsIfMultiple(form);
        TurnipLogic.DriverFamily fam = activeFamily();
        if (fam == null) return catalogCardShown;
        String famRecVar = recommendedVariantForFamily(fam);

        List<String> variants = fam.hostVariantNames();
        if (!variantInitialized) {
            variantInitialized = true;
            String installedVar = (meta != null && fam.id.equals(meta.family)) ? meta.variant : "";
            selectedVariant = TurnipLogic.pickDefaultVariant(fam, installedVar, famRecVar, variants);
        }
        if (!selectedVariant.isEmpty() && !variants.contains(selectedVariant)) selectedVariant = "";

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(10));
        chips.addView(variantChip(I18n.t(S.turnip_chip_all), ""));
        for (String v : variants) {
            chips.addView(variantChip(v.equals(famRecVar) ? I18n.t(S.turnip_chip_rec, v) : v, v),
                UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        form.addView(hsv, 0);

        if (selectedVariant.isEmpty()) {
            TurnipLogic.ReleaseEntry newest = fam.releases.isEmpty() ? null : fam.releases.get(0);
            if (newest != null && !newest.hostAssets.isEmpty()) {
                form.addView(miniHeader(newest.date.isEmpty()
                    ? I18n.t(S.turnip_latest_hdr, newest.tag)
                    : I18n.t(S.turnip_latest_hdr_date, newest.tag, newest.date), 4), 0)
                    .card(0, card -> {
                        for (TurnipLogic.DriverAsset a : newest.hostAssets) {
                            String desc = fam.variantDescription(a.variant)
                                + (a.variant.equals(famRecVar) ? I18n.t(S.turnip_rec_suffix) : "")
                                + " · " + formatSize(a.size);
                            addHostAssetRow(card, fam, a, a.variant, desc, meta);
                        }
                    });
            }
            if (fam.releases.size() > 1) {
                List<TurnipLogic.ReleaseEntry> hist = new ArrayList<>();
                for (int i = 1; i < fam.releases.size(); i++) {
                    if (!fam.releases.get(i).hostAssets.isEmpty()) hist.add(fam.releases.get(i));
                }
                if (!hist.isEmpty()) {
                    form.addView(miniHeader(I18n.t(S.turnip_history_hdr), 14), 0)
                        .card(0, card -> {
                            for (TurnipLogic.ReleaseEntry r : hist) {
                                boolean cur = meta != null && isFamilyRepo(fam, meta.repo) && r.tag.equals(meta.tag);
                                int vn = r.hostAssets.size();
                                String rSub = (r.date.isEmpty() ? "" : (r.date + " · "))
                                    + I18n.p(S.turnip_variants_one, S.turnip_variants_other, vn, vn)
                                    + (cur ? I18n.t(S.turnip_installed_variant, meta.variant) : "");
                                card.nav(r.tag, rSub, () -> showHostReleaseVariantsDialog(fam, r));
                            }
                        });
                }
            }
        } else {
            String vDesc = fam.variantDescription(selectedVariant);
            form.addView(miniHeader(vDesc.isEmpty() ? selectedVariant : (selectedVariant + " · " + vDesc), 4), 0)
                .card(0, card -> {
                    int shown = 0;
                    for (TurnipLogic.ReleaseEntry r : fam.releases) {
                        TurnipLogic.DriverAsset a = r.findHostAsset(selectedVariant);
                        if (a == null) continue;
                        String rSub = (shown++ == 0 ? I18n.t(S.turnip_latest_prefix) : "")
                            + (r.date.isEmpty() ? "" : (r.date + " · ")) + formatSize(a.size);
                        addHostAssetRow(card, fam, a, r.tag, rSub, meta);
                    }
                });
        }

        form.footer(I18n.t(S.turnip_footer_base, fam.upstreamRepo, I18n.t(S.turnip_footer_proxy_global))
            + "\n" + I18n.t(S.turnip_footer_host));
        return catalogCardShown;
    }

    private void showHostGpuModeDialog() {
        String cur = PrefsStore.getHostGpuMode(this);
        String[] modes = {
            GuestConfigLogic.HOST_GPU_MODE_AUTO,
            GuestConfigLogic.HOST_GPU_MODE_SYSTEM,
            GuestConfigLogic.HOST_GPU_MODE_CUSTOM,
            GuestConfigLogic.HOST_GPU_MODE_OFF
        };
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_host_mode_title));
        for (String m : modes) {
            sb.addOption(m, PrefsStore.hostGpuModeLabel(m), PrefsStore.hostGpuModeSubtitle(m));
        }
        sb.selectedKey(cur).onSelect(opt -> {
            String chosen = opt.key;
            if (cur.equals(chosen)) return;
            PrefsStore.setHostGpuMode(this, chosen);
            WaylandServer.clearCachedGpuFlags();
            UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
            setResult(RESULT_OK);
            render();
            refreshLocalStateAsync();
            String modeLabel = PrefsStore.hostGpuModeLabel(chosen);
            if (WaylandServer.isRunning()) {
                promptRestartWayland(I18n.t(S.turnip_host_mode_title),
                    I18n.t(S.turnip_host_mode_restart_msg, modeLabel));
            } else {
                Toast.makeText(this, I18n.t(S.turnip_host_mode_changed_toast, modeLabel), Toast.LENGTH_SHORT).show();
            }
        }).show();
    }

    private boolean isFamilyRepo(TurnipLogic.DriverFamily fam, String repo) {
        if (fam == null || repo == null || repo.isEmpty()) return false;
        String defRepo = TurnipLogic.FAMILY_PANVK.equals(fam.id)
            ? TurnipLogic.PANVK_DEFAULT_REPO : TurnipLogic.TURNIP_DEFAULT_REPO;
        return fam.upstreamRepo.equals(repo) || defRepo.equals(repo);
    }

    private void addHostAssetRow(FormBuilder.CardBuilder card, TurnipLogic.DriverFamily fam,
                                 TurnipLogic.DriverAsset asset, String title, String subtitle,
                                 TurnipStore.TurnipMeta meta) {
        boolean installed = meta != null && isFamilyRepo(fam, meta.repo)
            && asset.tag.equals(meta.tag) && asset.variant.equals(meta.variant);
        View trailing = installed
            ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
            : downloadIcon();
        card.row(title, subtitle, trailing, () -> confirmDownloadHost(fam, asset));
    }

    private void showHostReleaseVariantsDialog(TurnipLogic.DriverFamily fam, TurnipLogic.ReleaseEntry rel) {
        String title = rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date);
        String famRecVar = recommendedVariantForFamily(fam);
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, title);
        for (int i = 0; i < rel.hostAssets.size(); i++) {
            TurnipLogic.DriverAsset a = rel.hostAssets.get(i);
            String desc = fam != null ? fam.variantDescription(a.variant) : "";
            String sub = (desc.isEmpty() ? "" : (desc + " · ")) + formatSize(a.size);
            if (a.variant.equals(famRecVar)) {
                sb.addOption(SelectionDialog.Option.withBadge(Integer.toString(i), a.variant, sub,
                    I18n.t(S.main_recommended_badge, a.variant), p.accentSoft, p.accentText));
            } else {
                sb.addOption(Integer.toString(i), a.variant, sub);
            }
        }
        sb.onSelectIndex(idx -> confirmDownloadHost(fam, rel.hostAssets.get(idx))).show();
    }

    /* ======================== SECTION 3: GUEST GPU DRIVERS ======================== */

    private void renderGuestSection(FormBuilder form, Instance inst, TurnipLogic.InstalledGuestInfo installed,
                                    TurnipStore.InstalledHostInfo hostInfo,
                                    List<Instance> nixInsts,
                                    Map<String, TurnipLogic.InstalledGuestInfo> guestById,
                                    boolean catalogCardShown) {
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        boolean[] globalMismatched = new boolean[nixInsts.size()];

        if (inst != null) {
            String instCustomIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
            if (isArm64 && instCustomIcd.isEmpty() && installed != null) {
                String gv = installed.variantName(catalog);
                if (!gv.isEmpty()) {
                    TurnipLogic.VariantMismatch m = TurnipLogic.evaluateVariantMismatch(
                        recommendation, hostFam, hostVar, installed.family, gv);
                    if (m.hostGuestMismatch || m.guestNotRecommended) {
                        form.banner(TurnipLogic.formatMismatchSummary(m), p.dangerSoft, p.danger, 12, 0);
                    }
                }
            }
        } else {
            Map<String, List<String>> groupedWarns = new LinkedHashMap<>();
            for (int i = 0; i < nixInsts.size(); i++) {
                Instance item = nixInsts.get(i);
                TurnipLogic.InstalledGuestInfo gi = guestById.get(item.id);
                String itemCustomIcd = (item.vkIcd != null ? item.vkIcd : PrefsStore.getVkIcd(this)).trim();
                if (isArm64 && itemCustomIcd.isEmpty() && gi != null) {
                    String gv = gi.variantName(catalog);
                    if (!gv.isEmpty()) {
                        TurnipLogic.VariantMismatch m = TurnipLogic.evaluateVariantMismatch(
                            recommendation, hostFam, hostVar, gi.family, gv);
                        if (m.hostGuestMismatch || m.guestNotRecommended) {
                            globalMismatched[i] = true;
                            String summary = TurnipLogic.formatMismatchSummary(m);
                            if (!summary.isEmpty()) {
                                groupedWarns.computeIfAbsent(summary, k -> new ArrayList<>()).add(item.name);
                            }
                        }
                    }
                }
            }
            if (!groupedWarns.isEmpty()) {
                StringBuilder warnSb = new StringBuilder();
                for (Map.Entry<String, List<String>> e : groupedWarns.entrySet()) {
                    if (warnSb.length() > 0) warnSb.append('\n');
                    warnSb.append(I18n.t(S.turnip_variant_mismatch_inst_prefix,
                        String.join(", ", e.getValue()), e.getKey()));
                }
                form.banner(warnSb.toString(), p.dangerSoft, p.danger, 12, 0);
            }
        }

        String guestSectionTitle = inst != null
            ? I18n.t(S.turnip_sec_guest_driver_inst, inst.name)
            : I18n.t(S.turnip_sec_guest_drivers);

        form.section(guestSectionTitle, card -> {
            if (inst != null) {
                String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
                if (!customIcd.isEmpty()) {
                    String subTxt = I18n.t(S.turnip_guest_custom_icd_sub, customIcd)
                        + (installed != null ? ("\n" + I18n.t(S.turnip_guest_flake_pinned, installed.displayName(catalog))) : "");
                    card.info(I18n.t(S.turnip_guest_custom_icd_title), subTxt,
                        UiKit.pill(this, I18n.t(S.turnip_pill_custom_icd), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                } else if (installed != null) {
                    String disp = installed.isFlakeTurnip ? installed.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local);
                    String attrNote = installed.isFlakeTurnip && !installed.slug.isEmpty()
                        ? ("oronix-packages#opengl-driver-" + installed.familyPrefix() + "-" + installed.slug) : "/run/opengl-driver";
                    card.info(disp, I18n.t(S.turnip_guest_flake_pinned, attrNote),
                        UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
                } else {
                    card.info(I18n.t(S.turnip_not_configured), I18n.t(S.turnip_using_mesa),
                        UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
                }
                TurnipLogic.VariantRelease updVr = findGuestUpdate(installed);
                if (updVr != null && catalog != null) {
                    TurnipLogic.DriverFamily instFam = catalog.family(installed.family);
                    card.row(I18n.t(S.turnip_update_available, updVr.tag),
                        I18n.t(S.turnip_update_sub, installed.tag, updVr.variant, updVr.openglDriverAttr),
                        UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                        () -> confirmInstallGuestFlake(inst, instFam, updVr));
                }
                if (installed != null) {
                    card.action(I18n.t(S.turnip_reset_mesa), I18n.t(S.turnip_reset_mesa_sub), true,
                        () -> confirmResetGuestToMesa(inst));
                }
            } else {
                int activeCount = 0;
                for (Instance item : nixInsts) if (guestById.get(item.id) != null) activeCount++;
                if (nixInsts.isEmpty()) {
                    card.info(I18n.t(S.turnip_guest_global_no_instances),
                        I18n.t(S.turnip_guest_global_no_instances_sub),
                        UiKit.pill(this, I18n.t(S.turnip_pill_not_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
                } else {
                    card.info(I18n.t(S.turnip_guest_global_count, activeCount, nixInsts.size()),
                        I18n.t(S.turnip_sub_guest_flake_global),
                        UiKit.pill(this, activeCount + "/" + nixInsts.size(),
                            activeCount > 0 ? p.greenPill : p.surfaceMuted,
                            activeCount > 0 ? p.greenPillText : p.textSecondary, 0, 22, 11f, 999f));
                    for (int i = 0; i < nixInsts.size(); i++) {
                        Instance item = nixInsts.get(i);
                        TurnipLogic.InstalledGuestInfo gi = guestById.get(item.id);
                        String customIcd = (item.vkIcd != null ? item.vkIcd : PrefsStore.getVkIcd(this)).trim();
                        TurnipLogic.VariantRelease updVr = customIcd.isEmpty() ? findGuestUpdate(gi) : null;
                        String itemSub = !customIcd.isEmpty() ? I18n.t(S.inst_set_turnip_custom_icd, customIcd)
                            : (gi != null ? (gi.isFlakeTurnip ? gi.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local))
                                : I18n.t(S.turnip_using_mesa));
                        if (updVr != null) {
                            itemSub += I18n.t(S.turnip_guest_item_update_suffix, updVr.tag);
                        }
                        if (globalMismatched[i]) itemSub += I18n.t(S.turnip_variant_mismatch_badge);
                        if (updVr != null) {
                            LinearLayout trail = new LinearLayout(this);
                            trail.setOrientation(LinearLayout.HORIZONTAL);
                            trail.setGravity(Gravity.CENTER_VERTICAL);
                            trail.addView(UiKit.pill(this, I18n.t(S.turnip_pill_update_avail),
                                p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                            trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));
                            card.row(item.name, itemSub, trail,
                                () -> startActivity(TurnipActivity.intent(this, false, item.id)));
                        } else {
                            card.nav(item.name, itemSub,
                                () -> startActivity(TurnipActivity.intent(this, false, item.id)));
                        }
                    }
                }
            }
        });

        addCatalogHeader(I18n.t(S.turnip_sec_guest_catalog), "oronix-packages");
        if (catalog == null) {
            if (!catalogCardShown) ensureCatalogReadyCard(form);
            return;
        }

        addFamilyChipsIfMultiple(form);
        TurnipLogic.DriverFamily fam = activeFamily();
        if (fam == null) return;
        String famRecVar = recommendedVariantForFamily(fam);

        String installedVar = (inst != null && installed != null && fam.id.equals(installed.family))
            ? installed.variantName(catalog) : "";
        List<TurnipLogic.VariantRelease> guestVars = fam.orderedGuestVariants(famRecVar, installedVar);
        form.card(0, card -> {
            if (guestVars.isEmpty()) {
                card.info(I18n.t(S.turnip_no_matching_releases), null);
                return;
            }
            for (TurnipLogic.VariantRelease vr : guestVars) {
                boolean isRec = famRecVar != null && !famRecVar.isEmpty() && vr.variant.equalsIgnoreCase(famRecVar);
                boolean matchesHost = !hostFam.isEmpty() && !hostVar.isEmpty()
                    && fam.id.equals(hostFam) && vr.variant.equalsIgnoreCase(hostVar);
                String rowTitle = isRec ? I18n.t(S.turnip_chip_rec, vr.variant) : vr.variant;
                String desc = fam.variantDescription(vr.variant);
                String tagDate = vr.date.isEmpty() ? vr.tag : I18n.t(S.turnip_tag_date, vr.tag, vr.date);
                StringBuilder subSb = new StringBuilder();
                if (!desc.isEmpty()) subSb.append(desc).append('\n');
                subSb.append(tagDate).append(" · oronix-packages#").append(vr.openglDriverAttr);
                if (matchesHost) subSb.append('\n').append(I18n.t(S.turnip_matches_host_note));
                String rowSub = subSb.toString();
                boolean sameSlug = inst != null && installed != null && installed.isFlakeTurnip
                    && fam.id.equals(installed.family) && vr.slug.equals(installed.slug);
                View trailing = (sameSlug && vr.tag.equals(installed.tag))
                    ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
                    : (sameSlug
                        ? UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 26, 11.5f, 999f)
                        : downloadIcon());
                card.row(rowTitle, rowSub, trailing, () -> {
                    if (inst != null) confirmInstallGuestFlake(inst, fam, vr);
                    else openGuestInstancePicker(fam, vr);
                });
                if (isRec) card.lastRow().setTitleColor(p.accentText);
            }
        });

        String footer = I18n.t(S.turnip_footer_guest_flake);
        if (!hostCatalogExpanded) footer += "\n" + I18n.t(S.turnip_footer_host);
        form.footer(footer);
    }

    private TurnipLogic.VariantRelease findGuestUpdate(TurnipLogic.InstalledGuestInfo installed) {
        if (installed == null || !installed.isFlakeTurnip || catalog == null) return null;
        TurnipLogic.DriverFamily instFam = catalog.family(installed.family);
        TurnipLogic.VariantRelease vr = instFam != null ? instFam.latestFor(installed.variantName(catalog)) : null;
        if (vr != null && vr.guest != null && TurnipLogic.isValidOpenGlDriverAttr(vr.openglDriverAttr)
                && !vr.tag.isEmpty() && !vr.tag.equals(installed.tag)) {
            return vr;
        }
        return null;
    }

    /* ======================== SHARED UI HELPERS ======================== */

    private ImageView downloadIcon() {
        ImageView dl = new ImageView(this);
        dl.setImageResource(R.drawable.ic_download);
        dl.setImageTintList(ColorStateList.valueOf(p.accentText));
        dl.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
        return dl;
    }

    private void addCatalogHeader(String sectionTitle, String sourceLabel) {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = UiKit.lpMatchWrap(this, 18, 8);
        hlp.setMarginStart(dp(4));
        hlp.setMarginEnd(dp(4));
        hdr.addView(UiKit.text(this, sectionTitle, 13f, p.textSecondary, UiKit.SANS_MED),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        StringBuilder tagSb = new StringBuilder(sourceLabel);
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        if (!effProxy.isEmpty()) tagSb.append(I18n.t(S.turnip_tag_proxy));
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) tagSb.append(I18n.t(S.turnip_tag_mirror));
        else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) tagSb.append(I18n.t(S.turnip_tag_auto_mirror));
        if (loading) tagSb.append(I18n.t(S.turnip_tag_fetching));
        else if (fromCache) tagSb.append(I18n.t(S.turnip_tag_cached));
        hdr.addView(UiKit.text(this, tagSb.toString(), 11.5f, p.textTertiary, UiKit.SANS));
        page.col.addView(hdr, hlp);
    }

    private boolean ensureCatalogReadyCard(FormBuilder form) {
        if (!isArm64) {
            form.card(0, card -> card.info(I18n.t(S.turnip_unsupported_arch),
                I18n.t(S.turnip_unsupported_arch_sub, InstanceProvisioner.deviceAbi())));
            return false;
        }
        if (catalog != null) return true;
        form.card(0, card -> {
            if (loading) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(18), dp(16), dp(18), dp(16));
                ProgressBar pb = new ProgressBar(this);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(20), dp(20));
                plp.setMarginEnd(dp(12));
                row.addView(pb, plp);
                row.addView(UiKit.text(this, I18n.t(S.turnip_fetching_releases), 14f, p.textSecondary, UiKit.SANS));
                card.custom(row, false);
            } else {
                card.info(I18n.t(S.turnip_fetch_failed),
                        loadError.isEmpty() ? I18n.t(S.turnip_no_matching_releases) : loadError)
                    .nav(I18n.t(S.common_retry), null, () -> fetchCatalog(true))
                    .lastRow().setTitleColor(p.accentText);
                card.nav(I18n.t(S.turnip_net_settings), null, this::openNetworkSettings);
            }
        });
        return false;
    }

    private void addFamilyChipsIfMultiple(FormBuilder form) {
        if (catalog == null) return;
        List<TurnipLogic.DriverFamily> fams = catalog.allFamilies();
        if (fams.size() <= 1) return;
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(8));
        for (int i = 0; i < fams.size(); i++) {
            TurnipLogic.DriverFamily fam = fams.get(i);
            boolean sel = fam.id.equals(selectedFamily);
            String lbl = (recommendation.isSupported() && fam.id.equals(recommendation.family))
                ? I18n.t(S.turnip_chip_rec, fam.displayName) : fam.displayName;
            LinearLayout chip = UiKit.pill(this, lbl, sel ? p.accentSoft : p.surfaceMuted,
                sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
            chip.setBackground(UiKit.rippleRound(this, sel ? p.accentSoft : p.surfaceMuted,
                sel ? p.accentPressed : p.surfacePressed, 999f));
            chip.setPadding(dp(12), dp(4), dp(12), dp(4));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (!sel) {
                    selectedFamily = fam.id;
                    selectedVariant = "";
                    variantInitialized = false;
                    render();
                }
            });
            chips.addView(chip, i == 0 ? UiKit.lpWrap(this, 0, 0, 0, 0) : UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        form.addView(hsv, 0);
    }

    private LinearLayout variantChip(String label, String value) {
        boolean sel = value.equals(selectedVariant);
        LinearLayout chip = UiKit.pill(this, label, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
        chip.setBackground(UiKit.rippleRound(this, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentPressed : p.surfacePressed, 999f));
        chip.setPadding(dp(12), dp(4), dp(12), dp(4));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> { if (!sel) { selectedVariant = value; render(); } });
        return chip;
    }

    private TextView miniHeader(String text, int topDp) {
        TextView tv = UiKit.text(this, text, 12f, p.textTertiary, UiKit.SANS_MED);
        tv.setPadding(dp(4), dp(topDp), dp(4), dp(6));
        return tv;
    }

    /* ======================== CATALOG FETCHING ======================== */

    private void fetchCatalog(boolean force) {
        if (fetchCancel != null) fetchCancel.cancel();
        int gen = fetchGen.incrementAndGet();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        fetchCancel = cancel;
        loading = true;
        loadError = "";
        render();

        Context app = getApplicationContext();
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(app) : PrefsStore.getProxy(app);

        AsyncActionRunner.runBackground(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            TurnipRepo.CachedCatalog cached = TurnipRepo.readCachedCatalog(app);
            TurnipLogic.DeviceRecommendation recCached = recFor(cached != null ? cached.catalog.deviceRules : null, gpu);
            if (!force && cached != null && cached.fresh) {
                applyFetchResult(gen, gpu, recCached, cached.catalog, true, false, "");
                return;
            }
            if (cached != null) applyFetchResult(gen, gpu, recCached, cached.catalog, true, true, "");
            try {
                TurnipLogic.DriverCatalog online = TurnipRepo.fetchCatalogOnline(app, effProxy, cached, cancel);
                UpdateHubStore.refreshSnapshotAsync(app);
                applyFetchResult(gen, gpu, recFor(online.deviceRules, gpu), online, false, false, "");
            } catch (Throwable e) {
                if (e instanceof HttpClient.CancelledException || cancel.isCancelled()) return;
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                applyFetchResult(gen, gpu, recCached, null, fromCache, false, msg);
            }
        });
    }

    private TurnipLogic.DeviceRecommendation recFor(TurnipLogic.DeviceRules rules, String gpu) {
        return TurnipLogic.recommendDevice(rules, isArm64, gpu, GpuDeviceProbe.deviceSocModel(),
            GpuDeviceProbe.deviceManufacturer(), GpuDeviceProbe.deviceBrand(),
            GpuDeviceProbe.isSamsungOneUi(), I18n.isChinese());
    }

    private void applyFetchResult(int gen, String gpu, TurnipLogic.DeviceRecommendation rec,
                                  TurnipLogic.DriverCatalog cat,
                                  boolean cached, boolean stillLoading, String err) {
        main.post(() -> {
            if (!isAlive() || gen != fetchGen.get()) return;
            gpuRenderer = gpu;
            recommendation = rec != null ? rec : TurnipLogic.DeviceRecommendation.unknown();
            if (cat != null) { catalog = cat; fromCache = cached; }
            loading = stillLoading;
            if (!err.isEmpty()) {
                if (catalog != null) Toast.makeText(this, I18n.t(S.turnip_refresh_failed_cached, err), Toast.LENGTH_LONG).show();
                else loadError = err;
            } else {
                loadError = "";
            }
            render();
        });
    }

    private String driverWarningForFamily(TurnipLogic.DriverFamily fam) {
        if (!isArm64) return "";
        if (recommendation.isUnsupportedKnown()) {
            String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
            return !recommendation.unsupportedReason.isEmpty()
                ? recommendation.unsupportedReason
                : I18n.t(S.turnip_device_unsupported_generic, hw.isEmpty() ? "unknown" : hw);
        }
        if (recommendation.isSupported() && fam != null && !fam.id.equals(recommendation.family)
                && !gpuRenderer.isEmpty()) {
            return I18n.t(S.turnip_device_non_adreno, gpuRenderer);
        }
        return "";
    }

    private String installVariantWarning(boolean isHostSide, TurnipLogic.DriverFamily fam,
                                         String chosenVariant, String cpFam, String cpVar) {
        if (!isArm64 || fam == null || chosenVariant == null || chosenVariant.isEmpty()) return "";
        TurnipLogic.VariantMismatch m = TurnipLogic.evaluateInstallVariantWarning(
            recommendation, isHostSide, fam.id, chosenVariant, cpFam, cpVar);
        return TurnipLogic.formatInstallVariantWarning(m, isHostSide);
    }

    private static String joinWarnings(String first, String second) {
        boolean has1 = first != null && !first.isEmpty();
        boolean has2 = second != null && !second.isEmpty();
        if (has1 && has2) return first + "\n\n" + second;
        return has1 ? first : (has2 ? second : "");
    }

    private String findDifferingGuestVariant(String famId, String candidateHostVariant) {
        if (!isArm64 || famId == null || famId.isEmpty() || candidateHostVariant == null || candidateHostVariant.isEmpty()) {
            return "";
        }
        LocalGpuState ls = localState;
        for (Instance item : ls.nixInsts) {
            String customIcd = (item.vkIcd != null ? item.vkIcd : PrefsStore.getVkIcd(this)).trim();
            if (!customIcd.isEmpty()) continue;
            TurnipLogic.InstalledGuestInfo gi = ls.guestById.get(item.id);
            if (gi == null || !famId.equals(gi.family)) continue;
            String gv = gi.variantName(catalog);
            if (!gv.isEmpty() && !gv.equalsIgnoreCase(candidateHostVariant)) {
                return gv;
            }
        }
        return "";
    }

    /* ======================== HOST ACTIONS (DOWNLOAD / IMPORT / REMOVE) ======================== */

    private void confirmDownloadHost(TurnipLogic.DriverFamily fam, TurnipLogic.DriverAsset asset) {
        String effProxy = PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        String customMirror = PrefsStore.getGithubCustomMirror(this);
        String famId = fam != null ? fam.id : TurnipLogic.FAMILY_TURNIP;
        String repo = fam != null ? fam.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;
        String desc = fam != null ? fam.variantDescription(asset.variant) : "";
        StringBuilder msg = new StringBuilder();
        String diffGuest = findDifferingGuestVariant(famId, asset.variant);
        String varWarn = installVariantWarning(true, fam, asset.variant, diffGuest.isEmpty() ? "" : famId, diffGuest);
        String warn = joinWarnings(driverWarningForFamily(fam), varWarn);
        if (!warn.isEmpty()) msg.append(warn).append("\n\n");
        msg.append(I18n.t(S.turnip_dl_target, I18n.t(S.turnip_side_host))).append('\n')
            .append(I18n.t(S.turnip_dl_version, asset.tag)).append('\n')
            .append(I18n.t(S.turnip_dl_variant, asset.variant, desc)).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, formatSize(asset.size))).append('\n');
        if (asset.sha256.length() >= 12) msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("…\n");
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
        msg.append('\n').append(I18n.t(S.turnip_dl_disclaimer_host, repo));

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_dl_title), msg.toString(),
            I18n.t(S.turnip_dl_btn), recommendation.isUnsupportedKnown() || !varWarn.isEmpty(), () -> {
                Context app = getApplicationContext();
                AtomicInteger hs = new AtomicInteger(HOST_IDLE);
                AtomicReference<String> lg = new AtomicReference<>("");
                runOp(I18n.t(S.turnip_op_dl_host), true, (cancel, progress) -> {
                    TurnipRepo.downloadAndInstallHost(app, famId, repo, asset, PrefsStore.getProxy(app), cancel,
                        (text, pct) -> progress.onStage(text, Math.min(96, pct)));
                    hs.set(evaluateAndMaybeRestartWayland(app, progress));
                    lg.set(WaylandServer.gpuStatusLabel(app));
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    selectedFamily = famId;
                    selectedVariant = asset.variant;
                    onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_installed_toast, asset.tag, asset.variant));
                });
            });
    }

    @SuppressWarnings("deprecation")
    private void openFilePicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK_FILE);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.ssh_err_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK_FILE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String displayName = "";
        try (Cursor c = getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) displayName = c.getString(0).trim();
        } catch (Throwable ignored) {}
        String finalName = displayName;
        Context app = getApplicationContext();
        AtomicInteger hs = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> lg = new AtomicReference<>("");
        runOp(I18n.t(S.turnip_op_imp_host), false, (cancel, progress) -> {
            progress.onStage(I18n.t(S.turnip_stage_verify_save), 40);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                TurnipStore.importHostTurnipStream(app, in, finalName);
            }
            WaylandServer.clearCachedGpuFlags();
            hs.set(evaluateAndMaybeRestartWayland(app, progress));
            lg.set(WaylandServer.gpuStatusLabel(app));
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_imported_host)));
    }

    private void confirmRemoveHost() {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_confirm_rm_host_title),
            I18n.t(S.turnip_confirm_rm_host_msg), I18n.t(S.common_remove), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_rm), false, (cancel, progress) -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    TurnipStore.removeHostTurnip(app);
                    WaylandServer.clearCachedGpuFlags();
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    if (WaylandServer.isRunning()) promptRestartWayland(I18n.t(S.turnip_removed_host_title), I18n.t(S.turnip_removed_host_msg));
                    else Toast.makeText(this, I18n.t(S.turnip_removed_host_toast), Toast.LENGTH_SHORT).show();
                });
            });
    }

    private void onHostDriverChanged(int hostState, String liveGpu, String toast) {
        UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
        setResult(RESULT_OK);
        refreshLocalStateAsync();
        if (hostState == HOST_RESTARTED_OK) {
            Toast.makeText(this, I18n.t(S.turnip_host_live_toast, liveGpu), Toast.LENGTH_LONG).show();
        } else if (hostState == HOST_WINDOWS_OPEN || hostState == HOST_RESTART_FAILED) {
            promptRestartWayland(I18n.t(S.turnip_updated_host_title), I18n.t(S.turnip_updated_host_msg));
        } else {
            Toast.makeText(this, I18n.t(S.turnip_installed_host_next, toast), Toast.LENGTH_LONG).show();
        }
    }

    private static int evaluateAndMaybeRestartWayland(Context app, InstanceProvisioner.InstallListener progress) {
        if (!WaylandServer.isRunning()) return HOST_IDLE;
        if (WaylandServer.windowCount() == 0 && LinuxService.listRunningApps(null).isEmpty()) {
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_restart_wl), 98);
            return WaylandServer.restart(app) ? HOST_RESTARTED_OK : HOST_RESTART_FAILED;
        }
        return HOST_WINDOWS_OPEN;
    }

    private void promptRestartWayland(String title, String message) {
        TextView msgTv = UiKit.text(this, message, 14f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, msgTv);
        sd.addSecondaryAction(p, I18n.t(S.turnip_later), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.turnip_restart_wayland_now), () -> {
            sd.dismiss();
            Context app = getApplicationContext();
            AtomicReference<String> st = new AtomicReference<>("");
            runOp(I18n.t(S.turnip_restarting_wl), false, (cancel, progress) -> {
                progress.onStage(I18n.t(S.turnip_stage_restart_wl), 50);
                WaylandServer.restart(app);
                st.set(WaylandServer.gpuStatusLabel(app));
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            }, () -> {
                UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                refreshLocalStateAsync();
                String lbl = st.get();
                if (lbl != null && !lbl.isEmpty()) {
                    Toast.makeText(this, lbl, Toast.LENGTH_LONG).show();
                }
            });
        });
        sd.show();
    }

    /* ======================== GUEST ACTIONS (FLAKE INSTALL & RESET TO MESA) ======================== */

    private void confirmInstallGuestFlake(Instance inst, TurnipLogic.DriverFamily fam, TurnipLogic.VariantRelease vr) {
        StringBuilder msg = new StringBuilder();
        TurnipStore.InstalledHostInfo hostInfo = isArm64 ? localState.activeHostInfo : null;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        String varWarn = installVariantWarning(false, fam, vr.variant, hostFam, hostVar);
        String warn = joinWarnings(driverWarningForFamily(fam), varWarn);
        if (!warn.isEmpty()) msg.append(warn).append("\n\n");
        String desc = fam != null ? fam.variantDescription(vr.variant) : "";
        String varLabel = desc.isEmpty() ? vr.variant : (vr.variant + " (" + desc + ")");
        String tagDate = vr.date.isEmpty() ? vr.tag : I18n.t(S.turnip_tag_date, vr.tag, vr.date);
        msg.append(I18n.t(S.turnip_flake_confirm_msg, inst.name, tagDate, varLabel,
            NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL + "#" + vr.openglDriverAttr));

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_flake_confirm_title), msg.toString(),
            I18n.t(S.common_install), recommendation.isUnsupportedKnown() || !varWarn.isEmpty(),
            () -> runGuestFlakeInstall(Collections.singletonList(inst), vr));
    }

    private void openGuestInstancePicker(TurnipLogic.DriverFamily fam, TurnipLogic.VariantRelease vr) {
        LocalGpuState ls = localState;
        List<Instance> nixInsts = ls.nixInsts;
        if (nixInsts.isEmpty()) {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_guest_global_no_instances),
                I18n.t(S.turnip_guest_global_no_instances_sub), I18n.t(S.common_ok), false, null);
            return;
        }
        if (nixInsts.size() == 1) { confirmInstallGuestFlake(nixInsts.get(0), fam, vr); return; }
        List<SelectionDialog.Option> opts = new ArrayList<>(nixInsts.size());
        boolean[] checked = new boolean[nixInsts.size()];
        for (int i = 0; i < nixInsts.size(); i++) {
            Instance inst = nixInsts.get(i);
            TurnipLogic.InstalledGuestInfo gi = ls.guestById.get(inst.id);
            opts.add(SelectionDialog.Option.of(inst.id, inst.name,
                gi != null ? gi.displayName(catalog) : I18n.t(S.turnip_using_mesa)));
            checked[i] = true;
        }
        TurnipStore.InstalledHostInfo hostInfo = isArm64 ? ls.activeHostInfo : null;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        String varWarn = installVariantWarning(false, fam, vr.variant, hostFam, hostVar);
        String warn = joinWarnings(driverWarningForFamily(fam), varWarn);
        SelectionDialog.showMultiChoice(this, p, I18n.t(S.turnip_flake_pick_instances_title, vr.variant),
            warn.isEmpty() ? null : warn, opts, checked, I18n.t(S.common_install), chosenFlags -> {
                List<Instance> chosen = new ArrayList<>();
                for (int i = 0; i < nixInsts.size(); i++) if (chosenFlags[i]) chosen.add(nixInsts.get(i));
                if (!chosen.isEmpty()) runGuestFlakeInstall(chosen, vr);
            });
    }

    private void runGuestFlakeInstall(List<Instance> targets, TurnipLogic.VariantRelease vr) {
        Context app = getApplicationContext();
        List<Instance> okList = new ArrayList<>();
        List<String> errs = new ArrayList<>();
        int total = targets.size();

        runOp(I18n.t(S.turnip_op_flake_install), true, (cancel, progress) -> {
            for (int i = 0; i < total; i++) {
                if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                Instance inst = targets.get(i);
                int idx = i, basePct = (i * 100) / total, span = Math.max(1, 100 / total);
                try {
                    InstanceProvisioner.installGuestTurnipFromFlake(app, inst, vr.openglDriverAttr, cancel, (stage, subPct) -> {
                        int overall = Math.min(99, basePct + (Math.max(0, subPct) * span) / 100);
                        progress.onStage(total == 1 ? stage : I18n.t(S.turnip_flake_batch_progress, idx + 1, total, inst.name, stage),
                            Math.max(1, overall));
                    });
                    okList.add(inst);
                } catch (HttpClient.CancelledException ce) {
                    throw ce;
                } catch (Throwable e) {
                    String em = e.getMessage() != null ? e.getMessage() : e.toString();
                    if (total == 1) throw (e instanceof Exception) ? (Exception) e : new Exception(em, e);
                    errs.add("• " + inst.name + ": " + em);
                }
            }
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> {
            UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            if (errs.isEmpty()) {
                Toast.makeText(this, total == 1
                    ? I18n.t(S.turnip_flake_installed_toast, vr.variant + " · " + vr.tag)
                    : I18n.t(S.turnip_flake_batch_done, vr.variant, okList.size()), Toast.LENGTH_LONG).show();
            } else {
                UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_op_failed),
                    I18n.t(S.turnip_flake_batch_partial, okList.size(), errs.size(), String.join("\n", errs)),
                    I18n.t(S.common_ok), false, null);
            }
        });
    }

    private void confirmResetGuestToMesa(Instance inst) {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_confirm_reset_mesa_title),
            I18n.t(S.turnip_confirm_reset_mesa_msg, inst.name), I18n.t(S.common_reset), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_reset_mesa), true,
                    (cancel, progress) -> InstanceProvisioner.resetGuestTurnipToMesa(app, inst, cancel, progress),
                    () -> {
                        UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                        setResult(RESULT_OK);
                        refreshLocalStateAsync();
                        Toast.makeText(this, I18n.t(S.turnip_reset_mesa_toast, inst.name), Toast.LENGTH_LONG).show();
                    });
            });
    }

    /* ======================== PROGRESS RUNNER ======================== */

    private void runOp(String title, boolean cancellable, AsyncActionRunner.VoidProgressTask task, Runnable onDone) {
        if (opRunning) return;
        opRunning = true;
        AsyncActionRunner.runWithProgress(this, p, title, I18n.t(S.common_preparing), cancellable,
            I18n.t(S.turnip_op_failed), task,
            () -> {
                opRunning = false;
                if (onDone != null) onDone.run();
            },
            () -> {
                opRunning = false;
                UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                refreshLocalStateAsync();
                Toast.makeText(this, I18n.t(S.turnip_op_cancelled), Toast.LENGTH_SHORT).show();
            },
            e -> {
                opRunning = false;
                UpdateHubStore.refreshSnapshotAsync(getApplicationContext());
                refreshLocalStateAsync();
                AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), e);
            });
    }

    private static String formatSize(long bytes) { return TurnipRepo.formatSize(bytes); }
}
