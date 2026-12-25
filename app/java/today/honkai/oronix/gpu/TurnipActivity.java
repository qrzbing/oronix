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
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
 * 1. Recommended One-Tap Setup / Global Default Sync & Update card ({@link TurnipLogic#planOneTapGpu}).
 * 2. Host GPU Driver (Android Bionic): mode switch, SHA-256 verified downloads, local .so/.zip import,
 *    circuit breakers, and collapsible version/history browser.
 * 3. Guest GPU Drivers (Linux glibc via {@code oronix-packages}): Global Default management,
 *    symmetric version/history browser, local Linux .so/.zip offline Nix repack import, and
 *    per-instance 3-state mode switcher ({@code default} / {@code pinned} / {@code mesa}).
 */
public final class TurnipActivity extends OronixActivity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String STATE_PENDING_GUEST_IMPORT_INST = "pending_guest_import_inst";
    private static final int REQ_PICK_HOST_FILE = 401;
    private static final int REQ_PICK_GUEST_FILE = 402;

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
        final TurnipLogic.InstalledGuestInfo globalDefaultGuest;
        final Map<String, TurnipLogic.InstalledGuestInfo> guestById;
        final Map<String, String> guestModeById;
        final List<TurnipLogic.InstanceGpuCandidate> candidates;
        final TurnipLogic.InstalledGuestInfo focusedGuest;
        final String focusedGuestMode;
        final boolean focusedHasPerInstanceDriver;
        final boolean focusedHasNix;

        LocalGpuState(File hostFile, String hostSummary, boolean hasHostFile,
                      TurnipStore.TurnipMeta hostMeta, String hostBlockedErr, String sysBlockedErr,
                      boolean autoSysVkEligible, boolean hasSystemVulkanFeature,
                      String hostMetaFamily, String hostMetaVariant, String hostMetaTag,
                      TurnipStore.InstalledHostInfo activeHostInfo, String liveWaylandGpuLabel,
                      List<Instance> nixInsts,
                      TurnipLogic.InstalledGuestInfo globalDefaultGuest,
                      Map<String, TurnipLogic.InstalledGuestInfo> guestById,
                      Map<String, String> guestModeById,
                      List<TurnipLogic.InstanceGpuCandidate> candidates,
                      TurnipLogic.InstalledGuestInfo focusedGuest,
                      String focusedGuestMode,
                      boolean focusedHasPerInstanceDriver,
                      boolean focusedHasNix) {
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
            this.globalDefaultGuest = globalDefaultGuest;
            this.guestById = guestById != null ? guestById : Collections.emptyMap();
            this.guestModeById = guestModeById != null ? guestModeById : Collections.emptyMap();
            this.candidates = candidates != null ? candidates : Collections.emptyList();
            this.focusedGuest = focusedGuest;
            this.focusedGuestMode = focusedGuestMode != null ? focusedGuestMode : GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
            this.focusedHasPerInstanceDriver = focusedHasPerInstanceDriver;
            this.focusedHasNix = focusedHasNix;
        }

        static LocalGpuState empty() {
            return new LocalGpuState(null, "", false, null, "", "",
                false, false, "", "", "", null, "",
                Collections.emptyList(), null, Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyList(), null, GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, false, false);
        }
    }

    private static final class StagedLocalGuestImport {
        final File tmpFile;
        final String displayName;
        final String detectedFamily;
        final long sizeBytes;

        StagedLocalGuestImport(File tmpFile, String displayName, String detectedFamily, long sizeBytes) {
            this.tmpFile = tmpFile;
            this.displayName = displayName != null ? displayName : "";
            this.detectedFamily = detectedFamily != null ? detectedFamily : "";
            this.sizeBytes = Math.max(0L, sizeBytes);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();
    private final AtomicInteger localGen = new AtomicInteger();

    private boolean focusHost, isArm64, loading, fromCache, familyInitialized, variantInitialized, guestVariantInitialized;
    private boolean hostCatalogExpanded, guestCatalogExpanded, opRunning, localStateLoaded;
    private int pendingScrollY = -1;
    private String instanceId, pendingGuestImportInstId, gpuRenderer = "", loadError = "";
    private String selectedFamily = "", selectedVariant = "", selectedGuestVariant = "";
    private final Object guestImportLock = new Object();
    private File pendingGuestImportTmp;
    private boolean guestImportWorkerInFlight;
    private boolean activityDestroyed;
    private UiKit.StyledDialog activeGuestImportDialog;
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
        guestCatalogExpanded = !focusHost;
        if (savedInstanceState != null) {
            pendingGuestImportInstId = savedInstanceState.getString(STATE_PENDING_GUEST_IMPORT_INST);
        }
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
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (pendingGuestImportInstId != null) {
            outState.putString(STATE_PENDING_GUEST_IMPORT_INST, pendingGuestImportInstId);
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
        UiKit.StyledDialog impDlg = activeGuestImportDialog;
        activeGuestImportDialog = null;
        if (impDlg != null && impDlg.isShowing()) {
            try { impDlg.dismiss(); } catch (Throwable ignored) {}
        }
        File toDelete = null;
        synchronized (guestImportLock) {
            activityDestroyed = true;
            if (!guestImportWorkerInFlight && pendingGuestImportTmp != null) {
                toDelete = pendingGuestImportTmp;
                pendingGuestImportTmp = null;
            }
        }
        if (toDelete != null) toDelete.delete();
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

        TurnipLogic.InstalledGuestInfo globalDefaultGuest = TurnipStore.readGlobalDefaultGuestDriver(app);
        List<Instance> nixInsts = new ArrayList<>();
        for (Instance i : InstanceStore.list(app)) {
            if (i != null && new File(i.rootfsDir(), "usr/bin/nix").exists()) nixInsts.add(i);
        }
        Map<String, TurnipLogic.InstalledGuestInfo> guestById = new HashMap<>(nixInsts.size());
        Map<String, String> guestModeById = new HashMap<>(nixInsts.size());
        List<TurnipLogic.InstanceGpuCandidate> candidates = new ArrayList<>(nixInsts.size());
        String globalVkIcd = PrefsStore.getVkIcd(app);
        for (Instance item : nixInsts) {
            String customIcd = (item.vkIcd != null ? item.vkIcd : globalVkIcd).trim();
            String mode = item.effectiveGuestGpuMode(app);
            TurnipLogic.InstalledGuestInfo gi = TurnipStore.readInstalledGuestTurnip(app, item);
            guestById.put(item.id, gi);
            guestModeById.put(item.id, mode);
            candidates.add(new TurnipLogic.InstanceGpuCandidate(
                item.id, item.name, true, item.effectiveBaseProfile(),
                !customIcd.isEmpty(), LinuxService.isRunning(item.id), gi, mode));
        }
        TurnipLogic.InstalledGuestInfo focusedGuest = null;
        String focusedGuestMode = GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
        boolean focusedHasPerInstanceDriver = false;
        boolean focusedHasNix = false;
        if (focusInstanceId != null && !focusInstanceId.isEmpty()) {
            Instance fi = InstanceStore.find(app, focusInstanceId);
            if (guestById.containsKey(focusInstanceId)) {
                focusedGuest = guestById.get(focusInstanceId);
                focusedGuestMode = guestModeById.get(focusInstanceId);
                focusedHasNix = true;
            } else if (fi != null) {
                focusedGuest = TurnipStore.readInstalledGuestTurnip(app, fi);
                focusedGuestMode = fi.effectiveGuestGpuMode(app);
                focusedHasNix = new File(fi.rootfsDir(), "usr/bin/nix").exists();
            }
            if (fi != null) {
                focusedHasPerInstanceDriver = TurnipStore.hasPerInstanceGuestDriver(app, fi);
            }
        }
        return new LocalGpuState(
            hostFile, hostSummary, hasHostFile, hostMeta, hostBlockedErr, sysBlockedErr,
            autoSysVkEligible, hasSysVkFeature, hostMetaFamily, hostMetaVariant, hostMetaTag,
            activeHostInfo, liveWaylandGpuLabel, nixInsts, globalDefaultGuest,
            guestById, guestModeById, candidates, focusedGuest, focusedGuestMode,
            focusedHasPerInstanceDriver, focusedHasNix);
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
            List<TurnipLogic.InstanceGpuCandidate> candidates = ls.candidates;
            TurnipLogic.InstalledGuestInfo focusedGuest = ls.focusedGuest;

            if (catalog != null && localStateLoaded) {
                initSelectedFamilyIfNeeded(hostMeta, focusedGuest != null ? focusedGuest : ls.globalDefaultGuest);
            }

            TurnipLogic.OneTapGpuPlan plan = TurnipLogic.planOneTapGpu(
                recommendation, catalog, hostMode, hasHostFile,
                ls.hostMetaFamily, ls.hostMetaVariant, ls.hostMetaTag,
                hostTripped, sysVkEligibleAndActive, candidates, ls.globalDefaultGuest);

            /* Section 1: Top Primary Path — Recommended One-Tap Setup / Sync Update */
            boolean catalogCardRendered = renderOneTapSection(form, plan, nixInsts);

            /* Section 2: Host GPU Driver (Android / Wayland Compositor) */
            catalogCardRendered = renderHostSection(form, ls, hostSummary, hasHostFile, hostMeta,
                hostBlockedErr, sysBlockedErr, hostMode, catalogCardRendered);

            /* Section 3: Guest GPU Drivers (Linux · Global Default + Per-Instance) */
            renderGuestSection(form, inst, ls, catalogCardRendered);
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
                if (plan.needsGlobalGuestAction && plan.targetGuestRelease != null) {
                    if (plan.defaultFollowingInstanceCount > 0) {
                        lines.append(I18n.p(
                            plan.globalGuestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update_cover_one
                                : S.turnip_onetap_line_guest_default_install_cover_one,
                            plan.globalGuestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update_cover_other
                                : S.turnip_onetap_line_guest_default_install_cover_other,
                            plan.defaultFollowingInstanceCount,
                            plan.targetVariant, plan.targetGuestRelease.tag, plan.defaultFollowingInstanceCount));
                    } else {
                        lines.append(I18n.t(
                            plan.globalGuestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update
                                : S.turnip_onetap_line_guest_default_install,
                            plan.targetVariant, plan.targetGuestRelease.tag));
                    }
                } else if (plan.hasCustomGlobalGuest) {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_custom,
                        plan.currentGlobalGuestSummary.isEmpty()
                            ? I18n.t(S.turnip_pill_local) : plan.currentGlobalGuestSummary));
                } else if (nixInsts.isEmpty()) {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_none));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_ready));
                }
                if (plan.pinnedOutdatedInstanceCount > 0) {
                    lines.append('\n').append(I18n.p(
                        S.turnip_onetap_line_guest_pinned_one, S.turnip_onetap_line_guest_pinned_other,
                        plan.pinnedOutdatedInstanceCount));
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

        /* Global Default Guest Driver block */
        TextView globalGuestHdr = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_guest_default_hdr), 12.5f, p.textSecondary, UiKit.SANS_MED);
        globalGuestHdr.setPadding(dp(2), dp(14), dp(2), dp(6));
        box.addView(globalGuestHdr);

        LinearLayout globalGuestCard = UiKit.groupedCard(this, p);
        globalGuestCard.setBackground(UiKit.roundRect(this, p.bg, 12f));
        globalGuestCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        final CheckBox globalGuestCb;
        if (plan.needsGlobalGuestAction && plan.targetGuestRelease != null) {
            globalGuestCb = new CheckBox(this);
            globalGuestCb.setText(I18n.t(plan.globalGuestActionIsUpdate
                ? S.turnip_onetap_dlg_guest_default_update_cb
                : S.turnip_onetap_dlg_guest_default_install_cb,
                plan.targetVariant, plan.targetGuestRelease.tag));
            globalGuestCb.setTextColor(p.textPrimary);
            globalGuestCb.setTextSize(13.5f);
            globalGuestCb.setChecked(true);
            globalGuestCard.addView(globalGuestCb, UiKit.lpMatchWrap(this, 0, 0));

            String ggSub = plan.defaultFollowingInstanceCount > 0
                ? I18n.p(S.turnip_onetap_dlg_guest_default_sub_cover_one,
                    S.turnip_onetap_dlg_guest_default_sub_cover_other,
                    plan.defaultFollowingInstanceCount)
                : I18n.t(S.turnip_onetap_dlg_guest_default_sub);
            TextView ggMetaTv = UiKit.text(this, ggSub, 11.5f, p.textTertiary, UiKit.SANS);
            ggMetaTv.setLineSpacing(dp(1.5f), 1f);
            ggMetaTv.setPadding(dp(32), dp(2), dp(4), 0);
            globalGuestCard.addView(ggMetaTv);
        } else {
            globalGuestCb = null;
            String note;
            int noteColor;
            if (plan.hasCustomGlobalGuest) {
                note = I18n.t(S.turnip_onetap_dlg_guest_default_custom_note,
                    plan.currentGlobalGuestSummary.isEmpty()
                        ? I18n.t(S.turnip_pill_local) : plan.currentGlobalGuestSummary);
                noteColor = p.textSecondary;
            } else if (nixInsts.isEmpty()) {
                note = I18n.t(S.turnip_onetap_line_guest_none);
                noteColor = p.textTertiary;
            } else {
                note = I18n.t(S.turnip_onetap_dlg_guest_default_ready_note);
                noteColor = p.greenPillText;
            }
            TextView ggReadyTv = UiKit.text(this, note, 13f, noteColor, UiKit.SANS_MED);
            ggReadyTv.setPadding(dp(2), dp(2), dp(2), dp(2));
            globalGuestCard.addView(ggReadyTv);
        }
        box.addView(globalGuestCard, UiKit.lpMatchWrap(this, 0, 0));

        /* Instances block */
        final List<CheckBox> switchChecks = new ArrayList<>(plan.instanceItems.size());
        final List<TurnipLogic.InstanceGpuPlanItem> switchItems = new ArrayList<>(plan.instanceItems.size());

        if (!plan.instanceItems.isEmpty()) {
            TextView instHdr = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_instances_hdr), 12.5f, p.textSecondary, UiKit.SANS_MED);
            instHdr.setPadding(dp(2), dp(14), dp(2), dp(6));
            box.addView(instHdr);

            LinearLayout instCard = UiKit.groupedCard(this, p);
            instCard.setBackground(UiKit.roundRect(this, p.bg, 12f));
            instCard.setPadding(dp(12), dp(8), dp(12), dp(8));

            for (int i = 0; i < plan.instanceItems.size(); i++) {
                TurnipLogic.InstanceGpuPlanItem item = plan.instanceItems.get(i);
                if (i > 0) instCard.addView(UiKit.hairline(this, p, 4));

                LinearLayout itemRow = new LinearLayout(this);
                itemRow.setOrientation(LinearLayout.VERTICAL);
                itemRow.setPadding(0, dp(6), 0, dp(6));

                if ("follows_default".equals(item.skipReason)) {
                    TextView nameTv = UiKit.text(this, item.instanceName, 13.5f, p.textPrimary, UiKit.SANS_MED);
                    nameTv.setPadding(dp(4), 0, dp(4), 0);
                    itemRow.addView(nameTv);

                    String detail = I18n.t(S.turnip_onetap_dlg_inst_follows_default);
                    if (item.isRunning) {
                        detail += " · " + I18n.t(S.turnip_onetap_dlg_inst_running_note);
                    }
                    TextView subTv = UiKit.text(this, detail, 11.5f, p.greenPillText, UiKit.SANS);
                    subTv.setLineSpacing(dp(1.5f), 1f);
                    subTv.setPadding(dp(4), dp(2), dp(4), 0);
                    itemRow.addView(subTv);
                } else if (item.switchToDefault && item.needsAction) {
                    boolean isCli = "cli".equals(item.skipReason);
                    boolean isMesaOptOut = "mesa_opt_out".equals(item.skipReason);
                    boolean isCustomLocal = "custom_local".equals(item.skipReason);

                    CheckBox cb = new CheckBox(this);
                    cb.setText(isCli ? I18n.t(S.turnip_onetap_dlg_inst_cli_tag, item.instanceName) : item.instanceName);
                    cb.setTextSize(13.5f);
                    cb.setTextColor(p.textPrimary);
                    cb.setChecked(item.defaultSelected);
                    itemRow.addView(cb, UiKit.lpMatchWrap(this, 0, 0));

                    String detail;
                    if (isCli) {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_switch_cli_sub);
                    } else if (isMesaOptOut) {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_switch_mesa_sub);
                    } else if (isCustomLocal) {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_switch_custom_sub,
                            item.currentSummary.isEmpty() ? I18n.t(S.turnip_pill_local) : item.currentSummary);
                    } else if (!item.currentSummary.isEmpty()) {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_switch_pinned_sub, item.currentSummary);
                    } else {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_switch_default_sub);
                    }
                    if (item.isRunning) {
                        detail += "\n" + I18n.t(S.turnip_onetap_dlg_inst_running_note);
                    }
                    TextView subTv = UiKit.text(this, detail, 11.5f, p.textSecondary, UiKit.SANS);
                    subTv.setLineSpacing(dp(1.5f), 1f);
                    subTv.setPadding(dp(32), dp(1), dp(4), 0);
                    itemRow.addView(subTv);

                    switchChecks.add(cb);
                    switchItems.add(item);
                } else {
                    boolean isCustomIcd = "custom_icd".equals(item.skipReason);
                    boolean isUpToDate = "up_to_date".equals(item.skipReason);

                    CheckBox cb = new CheckBox(this);
                    cb.setText(item.instanceName);
                    cb.setTextSize(13.5f);
                    cb.setTextColor(p.textTertiary);
                    cb.setEnabled(false);
                    cb.setChecked(false);
                    itemRow.addView(cb, UiKit.lpMatchWrap(this, 0, 0));

                    String detail;
                    int detailColor = p.textTertiary;
                    if (isCustomIcd) {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_custom_icd);
                    } else if (isUpToDate) {
                        String sum = item.currentSummary.isEmpty() ? plan.targetVariant : item.currentSummary;
                        detail = GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(item.guestGpuMode)
                            ? I18n.t(S.turnip_onetap_dlg_inst_pinned_uptodate, sum)
                            : I18n.t(S.turnip_onetap_dlg_inst_uptodate, sum);
                        detailColor = p.greenPillText;
                    } else {
                        detail = I18n.t(S.turnip_onetap_dlg_inst_no_guest);
                    }
                    TextView subTv = UiKit.text(this, detail, 11.5f, detailColor, UiKit.SANS);
                    subTv.setLineSpacing(dp(1.5f), 1f);
                    subTv.setPadding(dp(32), dp(1), dp(4), 0);
                    itemRow.addView(subTv);
                }

                instCard.addView(itemRow, UiKit.lpMatchWrap(this, 0, 0));
            }
            box.addView(instCard, UiKit.lpMatchWrap(this, 0, 0));
        }

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(box);

        boolean isInstall = plan.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED;
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p,
            I18n.t(isInstall ? S.turnip_onetap_dlg_title_setup : S.turnip_onetap_dlg_title_sync), sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);

        final LinearLayout[] primaryBtnRef = { null };
        Runnable refreshPrimaryState = () -> {
            int selCount = (hostCb != null && hostCb.isChecked() ? 1 : 0)
                + (globalGuestCb != null && globalGuestCb.isChecked() ? 1 : 0);
            for (CheckBox cb : switchChecks) if (cb.isChecked()) selCount++;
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
            boolean doGlobalGuest = globalGuestCb != null && globalGuestCb.isChecked();
            Map<String, Instance> byId = new HashMap<>(nixInsts.size());
            for (Instance item : nixInsts) byId.put(item.id, item);

            List<Instance> switchTargets = new ArrayList<>();
            for (int i = 0; i < switchChecks.size(); i++) {
                if (switchChecks.get(i).isChecked()) {
                    Instance found = byId.get(switchItems.get(i).instanceId);
                    if (found == null) found = InstanceStore.find(this, switchItems.get(i).instanceId);
                    if (found != null) switchTargets.add(found);
                }
            }
            if (!doHost && !doGlobalGuest && switchTargets.isEmpty()) {
                Toast.makeText(this, I18n.t(S.turnip_onetap_dlg_nothing_selected), Toast.LENGTH_SHORT).show();
                return;
            }
            sd.dismiss();
            executeOneTapPlan(plan, doHost, doGlobalGuest, switchTargets);
        });
        primaryBtnRef[0] = primaryBtn;

        if (hostCb != null) hostCb.setOnCheckedChangeListener((b, ch) -> refreshPrimaryState.run());
        if (globalGuestCb != null) globalGuestCb.setOnCheckedChangeListener((b, ch) -> refreshPrimaryState.run());
        for (CheckBox cb : switchChecks) cb.setOnCheckedChangeListener((b, ch) -> refreshPrimaryState.run());
        refreshPrimaryState.run();
        sd.show();
    }

    private void executeOneTapPlan(TurnipLogic.OneTapGpuPlan plan, boolean doHost,
                                   boolean doGlobalGuest, List<Instance> switchTargets) {
        Context app = getApplicationContext();
        int totalSteps = (doHost ? 1 : 0) + (doGlobalGuest ? 1 : 0) + switchTargets.size();
        if (totalSteps <= 0) return;

        TurnipLogic.DriverFamily fam = catalog != null ? catalog.family(plan.familyId) : null;
        String hostRepo = fam != null ? fam.upstreamRepo : TurnipLogic.TURNIP_DEFAULT_REPO;

        AtomicBoolean hostSucceeded = new AtomicBoolean(false);
        AtomicBoolean globalGuestSucceeded = new AtomicBoolean(false);
        AtomicInteger hostState = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> liveGpu = new AtomicReference<>("");
        AtomicInteger completedCount = new AtomicInteger(0);
        AtomicInteger switchedOkCount = new AtomicInteger(0);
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

                if (doGlobalGuest && plan.targetGuestRelease != null) {
                    if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                    int curStep = ++step;
                    int basePct = ((curStep - 1) * 100) / totalSteps;
                    int span = Math.max(1, 100 / totalSteps);
                    try {
                        InstanceProvisioner.installGuestDriverLatest(
                            app, null, plan.familyId, plan.targetGuestRelease, cancel, (stage, subPct) -> {
                                int overall = Math.min(98, basePct + (Math.max(0, subPct) * span) / 100);
                                progress.onStage(
                                    totalSteps == 1 ? stage : I18n.t(S.turnip_onetap_stage_guest_default, curStep, totalSteps, stage),
                                    Math.max(1, overall));
                            });
                        globalGuestSucceeded.set(true);
                        completedCount.incrementAndGet();
                        for (TurnipLogic.InstanceGpuPlanItem it : plan.instanceItems) {
                            if ("follows_default".equals(it.skipReason) && it.isRunning) {
                                runningGuestUpdated.incrementAndGet();
                            }
                        }
                    } catch (HttpClient.CancelledException ce) {
                        throw ce;
                    } catch (Throwable e) {
                        if (totalSteps == 1) {
                            throw (e instanceof Exception) ? (Exception) e : new Exception(e.getMessage(), e);
                        }
                        String em = e.getMessage() != null ? e.getMessage() : e.toString();
                        errs.add("• " + I18n.t(S.turnip_guest_global_default_label) + ": " + em);
                    }
                }

                boolean globalAvailableForSwitch = !doGlobalGuest
                    || globalGuestSucceeded.get()
                    || TurnipStore.readGlobalDefaultGuestDriver(app) != null;
                if (!switchTargets.isEmpty() && !globalAvailableForSwitch) {
                    step += switchTargets.size();
                } else for (Instance inst : switchTargets) {
                    if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                    int curStep = ++step;
                    int basePct = ((curStep - 1) * 100) / totalSteps;
                    int span = Math.max(1, 100 / totalSteps);
                    try {
                        progress.onStage(
                            I18n.t(S.turnip_onetap_stage_switch_default, curStep, totalSteps, inst.name),
                            Math.max(1, basePct));
                        InstanceProvisioner.setInstanceGuestGpuMode(
                            app, inst, GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, cancel, (stage, subPct) -> {
                                int overall = Math.min(98, basePct + (Math.max(0, subPct) * span) / 100);
                                progress.onStage(
                                    totalSteps == 1 ? stage : I18n.t(S.turnip_flake_batch_progress, curStep, totalSteps, inst.name, stage),
                                    Math.max(1, overall));
                            });
                        switchedOkCount.incrementAndGet();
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
            if (!plan.targetVariant.isEmpty()) {
                if (hostSucceeded.get()) selectedVariant = plan.targetVariant;
                if (globalGuestSucceeded.get()) selectedGuestVariant = plan.targetVariant;
            }
            refreshLocalStateAsync();

            boolean hasRunningGuest = runningGuestUpdated.get() > 0;
            String runningSuffix = hasRunningGuest ? ("\n\n" + I18n.t(S.turnip_onetap_done_running_note)) : "";
            int hs = hostState.get();
            boolean anyGuestDone = globalGuestSucceeded.get() || switchedOkCount.get() > 0;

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
                String msg = anyGuestDone
                    ? I18n.t(S.turnip_onetap_done_host_guest_default_toast, liveGpu.get())
                    : I18n.t(S.turnip_host_live_toast, liveGpu.get());
                if (hasRunningGuest) msg += " · " + I18n.t(S.turnip_onetap_done_running_note);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            } else if (hostSucceeded.get() && !anyGuestDone && plan.targetHostAsset != null) {
                Toast.makeText(this, I18n.t(S.turnip_installed_host_next,
                    I18n.t(S.turnip_installed_toast, plan.targetHostAsset.tag, plan.targetVariant)),
                    Toast.LENGTH_LONG).show();
            } else {
                String msg;
                if (globalGuestSucceeded.get() && plan.targetGuestRelease != null) {
                    msg = I18n.t(S.turnip_onetap_done_guest_default_toast,
                        plan.targetVariant + " · " + plan.targetGuestRelease.tag);
                } else if (switchedOkCount.get() > 0) {
                    msg = I18n.t(S.turnip_onetap_done_switched_toast, switchedOkCount.get());
                } else {
                    msg = I18n.t(S.turnip_onetap_done_toast);
                }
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

            card.nav(I18n.t(S.turnip_import_custom), I18n.t(S.turnip_import_custom_sub), this::openHostFilePicker);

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

    private void renderGuestSection(FormBuilder form, Instance inst, LocalGpuState ls, boolean catalogCardShown) {
        TurnipLogic.InstalledGuestInfo focusedGuest = ls.focusedGuest;
        TurnipStore.InstalledHostInfo hostInfo = ls.activeHostInfo;
        List<Instance> nixInsts = ls.nixInsts;
        Map<String, TurnipLogic.InstalledGuestInfo> guestById = ls.guestById;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        boolean[] globalMismatched = new boolean[nixInsts.size()];

        if (inst != null) {
            String instCustomIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
            if (isArm64 && instCustomIcd.isEmpty() && focusedGuest != null) {
                String gv = focusedGuest.variantName(catalog);
                if (!gv.isEmpty()) {
                    TurnipLogic.VariantMismatch m = TurnipLogic.evaluateVariantMismatch(
                        recommendation, hostFam, hostVar, focusedGuest.family, gv);
                    if (m.hostGuestMismatch || m.guestNotRecommended) {
                        form.banner(TurnipLogic.formatMismatchSummary(m), p.dangerSoft, p.danger, 12, 0);
                    }
                }
            }
        } else {
            Map<String, List<String>> groupedWarns = new LinkedHashMap<>();
            boolean globalDefaultMismatched = false;
            if (isArm64 && ls.globalDefaultGuest != null) {
                String gv = ls.globalDefaultGuest.variantName(catalog);
                if (!gv.isEmpty()) {
                    TurnipLogic.VariantMismatch m = TurnipLogic.evaluateVariantMismatch(
                        recommendation, hostFam, hostVar, ls.globalDefaultGuest.family, gv);
                    if (m.hostGuestMismatch || m.guestNotRecommended) {
                        globalDefaultMismatched = true;
                        String summary = TurnipLogic.formatMismatchSummary(m);
                        if (!summary.isEmpty()) {
                            groupedWarns.computeIfAbsent(summary, k -> new ArrayList<>())
                                .add(I18n.t(S.turnip_guest_global_default_label));
                        }
                    }
                }
            }
            for (int i = 0; i < nixInsts.size(); i++) {
                Instance item = nixInsts.get(i);
                String itemCustomIcd = (item.vkIcd != null ? item.vkIcd : PrefsStore.getVkIcd(this)).trim();
                if (!itemCustomIcd.isEmpty()) continue;
                String mode = ls.guestModeById.get(item.id);
                if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
                    globalMismatched[i] = globalDefaultMismatched;
                    continue;
                }
                if (!GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) continue;
                TurnipLogic.InstalledGuestInfo gi = guestById.get(item.id);
                if (isArm64 && gi != null) {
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

        if (inst != null) {
            renderFocusedGuestSection(form, inst, ls, catalogCardShown);
        } else {
            renderGlobalGuestSection(form, ls, globalMismatched, catalogCardShown);
        }
    }

    private void renderGlobalGuestSection(FormBuilder form, LocalGpuState ls,
                                          boolean[] globalMismatched, boolean catalogCardShown) {
        List<Instance> nixInsts = ls.nixInsts;
        TurnipLogic.InstalledGuestInfo globalDef = ls.globalDefaultGuest;

        /* Card 1: Global Default Guest Driver */
        form.section(I18n.t(S.turnip_sec_guest_global_default), card -> {
            if (nixInsts.isEmpty() && globalDef == null) {
                card.info(I18n.t(S.turnip_guest_global_no_instances),
                    I18n.t(S.turnip_guest_global_no_instances_sub),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_set), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            } else if (globalDef != null) {
                String srcNote = globalDef.isCustomLocal
                    ? I18n.t(S.turnip_guest_global_source_local)
                    : I18n.t(S.turnip_guest_global_source_nix);
                View pill = globalDef.isCustomLocal
                    ? UiKit.pill(this, I18n.t(S.turnip_pill_local), p.accentSoft, p.accentText, 0, 22, 11f, 999f)
                    : UiKit.pill(this, I18n.t(S.turnip_pill_active), p.greenPill, p.greenPillText, 0, 22, 11f, 999f);
                card.info(globalDef.displayName(catalog),
                    I18n.t(S.turnip_guest_global_active_sub, srcNote), pill);
            } else {
                card.info(I18n.t(S.turnip_not_configured),
                    I18n.t(S.turnip_guest_global_unset_sub),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_set), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            }

            if (catalog != null && globalDef != null) {
                TurnipLogic.VariantRelease updVr = catalog.findGuestUpdateAcrossFamilies(globalDef);
                if (updVr != null) {
                    TurnipLogic.DriverFamily instFam = catalog.family(globalDef.family);
                    card.row(I18n.t(S.turnip_update_available, updVr.tag),
                        I18n.t(S.turnip_update_sub, globalDef.tag, updVr.variant, updVr.openglDriverAttr),
                        UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                        () -> confirmInstallGuestLatest(null, instFam, updVr));
                }
            }

            if (!nixInsts.isEmpty()) {
                card.nav(I18n.t(S.turnip_import_guest_global), I18n.t(S.turnip_import_guest_sub),
                    () -> openGuestFilePicker(null));
            } else {
                card.info(I18n.t(S.turnip_import_guest_global), I18n.t(S.turnip_import_guest_need_nix_sub))
                    .lastRow().setTitleColor(p.textTertiary);
            }

            if (globalDef != null) {
                card.action(I18n.t(S.turnip_clear_global_default), I18n.t(S.turnip_clear_global_default_sub),
                    true, this::confirmClearGlobalDefault);
            }

            String gToggleLabel = (guestCatalogExpanded ? "▾ " : "▸ ")
                + I18n.t(guestCatalogExpanded ? S.turnip_browse_host_versions_hide : S.turnip_browse_host_versions_expand);
            card.row(I18n.t(S.turnip_browse_guest_versions), I18n.t(S.turnip_browse_guest_versions_sub),
                UiKit.pill(this, gToggleLabel,
                    guestCatalogExpanded ? p.accentSoft : p.surfaceMuted,
                    guestCatalogExpanded ? p.accentText : p.textSecondary, 0, 26, 11.5f, 999f),
                () -> {
                    guestCatalogExpanded = !guestCatalogExpanded;
                    render();
                });
        });

        if (guestCatalogExpanded) {
            renderGuestVersionBrowser(form, null, ls, catalogCardShown);
        }

        /* Card 2: Instances Guest GPU Status */
        if (!nixInsts.isEmpty()) {
            String globalDisp = globalDef != null ? globalDef.displayName(catalog) : I18n.t(S.turnip_mode_mesa_short);
            form.section(I18n.t(S.turnip_sec_guest_instances), card -> {
                for (int i = 0; i < nixInsts.size(); i++) {
                    Instance item = nixInsts.get(i);
                    TurnipLogic.InstalledGuestInfo gi = ls.guestById.get(item.id);
                    String mode = ls.guestModeById.get(item.id);
                    if (mode == null) mode = GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
                    String customIcd = (item.vkIcd != null ? item.vkIcd : PrefsStore.getVkIcd(this)).trim();
                    TurnipLogic.VariantRelease updVr = null;
                    String itemSub;
                    if (!customIcd.isEmpty()) {
                        itemSub = I18n.t(S.inst_set_turnip_custom_icd, customIcd);
                    } else if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
                        itemSub = I18n.t(S.turnip_guest_inst_follows_default, globalDisp);
                    } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
                        itemSub = I18n.t(S.turnip_mode_mesa_short);
                    } else {
                        String pDisp = gi != null
                            ? ((gi.isFlakeTurnip || gi.isCustomLocal) ? gi.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local))
                            : I18n.t(S.turnip_mode_mesa_short);
                        itemSub = I18n.t(S.turnip_guest_inst_pinned, pDisp);
                        if (catalog != null && gi != null) {
                            updVr = catalog.findGuestUpdateAcrossFamilies(gi);
                        }
                    }
                    if (updVr != null) {
                        itemSub += I18n.t(S.turnip_guest_item_update_suffix, updVr.tag);
                    }
                    if (globalMismatched[i]) {
                        itemSub += I18n.t(S.turnip_variant_mismatch_badge);
                    }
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
            });
        }

        String footer = I18n.t(S.turnip_footer_guest_global);
        if (!hostCatalogExpanded) footer += "\n" + I18n.t(S.turnip_footer_host);
        form.footer(footer);
    }

    private void renderFocusedGuestSection(FormBuilder form, Instance inst, LocalGpuState ls, boolean catalogCardShown) {
        TurnipLogic.InstalledGuestInfo installed = ls.focusedGuest;
        String focusedMode = ls.focusedGuestMode;
        String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();

        form.section(I18n.t(S.turnip_sec_guest_driver_inst, inst.name), card -> {
            if (!customIcd.isEmpty()) {
                String subTxt = I18n.t(S.turnip_guest_custom_icd_sub, customIcd)
                    + (installed != null ? ("\n" + I18n.t(S.turnip_guest_flake_pinned, installed.displayName(catalog))) : "");
                card.info(I18n.t(S.turnip_guest_custom_icd_title), subTxt,
                    UiKit.pill(this, I18n.t(S.turnip_pill_custom_icd), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            } else if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(focusedMode)) {
                if (installed != null) {
                    card.info(installed.displayName(catalog),
                        I18n.t(S.turnip_guest_inst_status_default_active),
                        UiKit.pill(this, I18n.t(S.turnip_pill_follows_default), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
                } else {
                    card.info(I18n.t(S.turnip_mode_mesa_short),
                        I18n.t(S.turnip_guest_inst_status_default_unset),
                        UiKit.pill(this, I18n.t(S.turnip_pill_follows_default), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
                }
            } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(focusedMode)) {
                card.info(I18n.t(S.turnip_mode_mesa_short),
                    I18n.t(S.turnip_guest_inst_status_mesa),
                    UiKit.pill(this, I18n.t(S.turnip_pill_mesa), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            } else if (installed != null) {
                String disp = (installed.isFlakeTurnip || installed.isCustomLocal)
                    ? installed.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local);
                String sub;
                if (installed.isCustomLocal) {
                    sub = I18n.t(S.turnip_guest_inst_status_pinned_local);
                } else {
                    String attrNote = installed.isFlakeTurnip && !installed.slug.isEmpty()
                        ? ("oronix-packages#opengl-driver-" + installed.familyPrefix() + "-" + installed.slug)
                        : "/run/opengl-driver";
                    sub = I18n.t(S.turnip_guest_flake_pinned, attrNote);
                }
                card.info(disp, sub,
                    UiKit.pill(this, I18n.t(S.turnip_pill_pinned), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            } else {
                card.info(I18n.t(S.turnip_not_configured), I18n.t(S.turnip_using_mesa),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_set), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            }

            if (customIcd.isEmpty()) {
                card.nav(I18n.t(S.turnip_guest_mode_title),
                    guestModeSubtitle(focusedMode, ls.globalDefaultGuest),
                    guestModeShortLabel(focusedMode),
                    () -> showInstanceGuestModeDialog(inst, focusedMode, ls));
            }

            if (customIcd.isEmpty() && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(focusedMode)
                    && catalog != null && installed != null) {
                TurnipLogic.VariantRelease updVr = catalog.findGuestUpdateAcrossFamilies(installed);
                if (updVr != null) {
                    TurnipLogic.DriverFamily instFam = catalog.family(installed.family);
                    card.row(I18n.t(S.turnip_update_available, updVr.tag),
                        I18n.t(S.turnip_update_sub, installed.tag, updVr.variant, updVr.openglDriverAttr),
                        UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 28, 12f, 999f),
                        () -> confirmInstallGuestLatest(inst, instFam, updVr));
                }
            }

            if (ls.focusedHasNix) {
                card.nav(I18n.t(S.turnip_import_guest_inst, inst.name), I18n.t(S.turnip_import_guest_sub),
                    () -> openGuestFilePicker(inst.id));
            } else {
                card.info(I18n.t(S.turnip_import_guest_inst, inst.name), I18n.t(S.turnip_err_no_nix_instance))
                    .lastRow().setTitleColor(p.textTertiary);
            }

            String gToggleLabel = (guestCatalogExpanded ? "▾ " : "▸ ")
                + I18n.t(guestCatalogExpanded ? S.turnip_browse_host_versions_hide : S.turnip_browse_host_versions_expand);
            card.row(I18n.t(S.turnip_browse_guest_versions), I18n.t(S.turnip_browse_guest_versions_sub),
                UiKit.pill(this, gToggleLabel,
                    guestCatalogExpanded ? p.accentSoft : p.surfaceMuted,
                    guestCatalogExpanded ? p.accentText : p.textSecondary, 0, 26, 11.5f, 999f),
                () -> {
                    guestCatalogExpanded = !guestCatalogExpanded;
                    render();
                });
        });

        if (guestCatalogExpanded) {
            renderGuestVersionBrowser(form, inst, ls, catalogCardShown);
        }

        String footer = I18n.t(S.turnip_footer_guest_global);
        if (!hostCatalogExpanded) footer += "\n" + I18n.t(S.turnip_footer_host);
        form.footer(footer);
    }

    private void renderGuestVersionBrowser(FormBuilder form, Instance targetInstOrNull,
                                           LocalGpuState ls, boolean catalogCardShown) {
        addCatalogHeader(I18n.t(S.turnip_sec_guest_versions), "oronix-packages");
        if (catalog == null) {
            if (!catalogCardShown) ensureCatalogReadyCard(form);
            return;
        }

        addFamilyChipsIfMultiple(form);
        TurnipLogic.DriverFamily fam = activeFamily();
        if (fam == null) return;
        String famRecVar = recommendedVariantForFamily(fam);

        TurnipStore.InstalledHostInfo hostInfo = ls.activeHostInfo;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";

        TurnipLogic.InstalledGuestInfo refGuest = targetInstOrNull != null ? ls.focusedGuest : ls.globalDefaultGuest;
        TurnipLogic.InstalledGuestInfo matchRef = targetInstOrNull != null
            ? (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(ls.focusedGuestMode) ? ls.focusedGuest : null)
            : ls.globalDefaultGuest;

        List<String> gVariants = fam.guestVariantNames();
        if (!guestVariantInitialized) {
            guestVariantInitialized = true;
            String installedVar = (refGuest != null && fam.id.equals(refGuest.family))
                ? refGuest.variantName(catalog) : "";
            selectedGuestVariant = TurnipLogic.pickDefaultVariant(fam, installedVar, famRecVar, gVariants);
        }
        if (!selectedGuestVariant.isEmpty() && !gVariants.contains(selectedGuestVariant)) selectedGuestVariant = "";

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), 0, dp(2), dp(10));
        chips.addView(guestVariantChip(I18n.t(S.turnip_chip_all), ""));
        for (String v : gVariants) {
            chips.addView(guestVariantChip(v.equals(famRecVar) ? I18n.t(S.turnip_chip_rec, v) : v, v),
                UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        form.addView(hsv, 0);

        if (selectedGuestVariant.isEmpty()) {
            TurnipLogic.ReleaseEntry newest = fam.releases.isEmpty() ? null : fam.releases.get(0);
            String installedVar = (matchRef != null && fam.id.equals(matchRef.family))
                ? matchRef.variantName(catalog) : "";
            List<TurnipLogic.VariantRelease> orderedLatest = fam.orderedGuestVariants(famRecVar, installedVar);
            boolean hasNewestAssets = newest != null && !newest.guestAssets.isEmpty();

            if (!orderedLatest.isEmpty() || hasNewestAssets) {
                String hdrText;
                if (newest != null) {
                    hdrText = newest.date.isEmpty()
                        ? I18n.t(S.turnip_latest_hdr, newest.tag)
                        : I18n.t(S.turnip_latest_hdr_date, newest.tag, newest.date);
                } else {
                    hdrText = I18n.t(S.turnip_latest_hdr, orderedLatest.get(0).tag);
                }
                form.addView(miniHeader(hdrText, 4), 0)
                    .card(0, card -> {
                        List<String> shownVars = new ArrayList<>();
                        for (TurnipLogic.VariantRelease vr : orderedLatest) {
                            shownVars.add(vr.variant);
                            addGuestLatestVariantRow(card, fam, vr, newest != null ? newest.tag : "",
                                famRecVar, hostFam, hostVar, matchRef, targetInstOrNull);
                        }
                        if (hasNewestAssets) {
                            for (TurnipLogic.DriverAsset a : newest.guestAssets) {
                                if (shownVars.contains(a.variant)) continue;
                                String desc = fam.variantDescription(a.variant)
                                    + (a.variant.equals(famRecVar) ? I18n.t(S.turnip_rec_suffix) : "")
                                    + " · " + formatSize(a.size);
                                addGuestAssetRow(card, fam, a, a.variant, desc, matchRef, targetInstOrNull, false);
                            }
                        }
                    });
            }
            if (fam.releases.size() > 1) {
                List<TurnipLogic.ReleaseEntry> hist = new ArrayList<>();
                for (int i = 1; i < fam.releases.size(); i++) {
                    if (!fam.releases.get(i).guestAssets.isEmpty()) hist.add(fam.releases.get(i));
                }
                if (!hist.isEmpty()) {
                    form.addView(miniHeader(I18n.t(S.turnip_history_hdr), 14), 0)
                        .card(0, card -> {
                            for (TurnipLogic.ReleaseEntry r : hist) {
                                boolean cur = matchRef != null && !matchRef.isCustomLocal
                                    && fam.id.equals(matchRef.family) && r.tag.equals(matchRef.tag);
                                int vn = r.guestAssets.size();
                                String rSub = (r.date.isEmpty() ? "" : (r.date + " · "))
                                    + I18n.p(S.turnip_variants_one, S.turnip_variants_other, vn, vn)
                                    + (cur ? I18n.t(S.turnip_installed_variant, matchRef.variantName(catalog)) : "");
                                card.nav(r.tag, rSub, () -> showGuestReleaseVariantsDialog(fam, r, targetInstOrNull));
                            }
                        });
                }
            }
        } else {
            String vDesc = fam.variantDescription(selectedGuestVariant);
            form.addView(miniHeader(vDesc.isEmpty() ? selectedGuestVariant : (selectedGuestVariant + " · " + vDesc), 4), 0)
                .card(0, card -> {
                    int shown = 0;
                    for (TurnipLogic.ReleaseEntry r : fam.releases) {
                        TurnipLogic.DriverAsset a = r.findGuestAsset(selectedGuestVariant);
                        if (a == null) continue;
                        boolean isFirst = (shown++ == 0);
                        String rSub = (isFirst ? I18n.t(S.turnip_latest_prefix) : "")
                            + (r.date.isEmpty() ? "" : (r.date + " · ")) + formatSize(a.size);
                        addGuestAssetRow(card, fam, a, r.tag, rSub, matchRef, targetInstOrNull, isFirst);
                    }
                    if (shown == 0) {
                        TurnipLogic.VariantRelease fallbackVr = fam.latestFor(selectedGuestVariant);
                        if (fallbackVr != null && fallbackVr.guest != null) {
                            String rSub = I18n.t(S.turnip_latest_prefix)
                                + (fallbackVr.date.isEmpty() ? "" : (fallbackVr.date + " · "))
                                + formatSize(fallbackVr.guest.size);
                            addGuestAssetRow(card, fam, fallbackVr.guest, fallbackVr.tag, rSub,
                                matchRef, targetInstOrNull, true);
                        } else {
                            card.info(I18n.t(S.turnip_no_matching_releases), null);
                        }
                    }
                });
        }
    }

    private void addGuestLatestVariantRow(FormBuilder.CardBuilder card, TurnipLogic.DriverFamily fam,
                                          TurnipLogic.VariantRelease vr, String newestTag,
                                          String famRecVar, String hostFam, String hostVar,
                                          TurnipLogic.InstalledGuestInfo matchRef,
                                          Instance targetInstOrNull) {
        boolean isRec = famRecVar != null && !famRecVar.isEmpty() && vr.variant.equalsIgnoreCase(famRecVar);
        boolean matchesHost = !hostFam.isEmpty() && !hostVar.isEmpty()
            && fam.id.equals(hostFam) && vr.variant.equalsIgnoreCase(hostVar);
        String desc = fam.variantDescription(vr.variant);
        StringBuilder subSb = new StringBuilder();
        if (!desc.isEmpty()) subSb.append(desc);
        if (isRec) subSb.append(I18n.t(S.turnip_rec_suffix));
        if (!vr.tag.isEmpty() && !vr.tag.equals(newestTag)) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append(vr.tag);
        }
        if (vr.guest != null && vr.guest.size > 0) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append(formatSize(vr.guest.size));
        }
        if (matchesHost) {
            if (subSb.length() > 0) subSb.append('\n');
            subSb.append(I18n.t(S.turnip_matches_host_note));
        }
        String vrTag = !vr.tag.isEmpty() ? vr.tag : (vr.guest != null ? vr.guest.tag : "");
        boolean sameSlug = matchRef != null && !matchRef.isCustomLocal && matchRef.isFlakeTurnip
            && fam.id.equals(matchRef.family) && vr.slug.equals(matchRef.slug);
        View trailing = (sameSlug && vrTag.equals(matchRef.tag))
            ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
            : (sameSlug
                ? UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText, R.drawable.ic_download, 26, 11.5f, 999f)
                : downloadIcon());
        card.row(vr.variant, subSb.toString(), trailing,
            () -> confirmInstallGuestLatest(targetInstOrNull, fam, vr));
        if (isRec) card.lastRow().setTitleColor(p.accentText);
    }

    private void addGuestAssetRow(FormBuilder.CardBuilder card, TurnipLogic.DriverFamily fam,
                                  TurnipLogic.DriverAsset asset, String title, String subtitle,
                                  TurnipLogic.InstalledGuestInfo matchRef,
                                  Instance targetInstOrNull, boolean allowLatestFastPath) {
        boolean installed = matchRef != null && !matchRef.isCustomLocal
            && fam.id.equals(matchRef.family)
            && asset.tag.equals(matchRef.tag)
            && asset.variant.equalsIgnoreCase(matchRef.variantName(catalog));
        View trailing = installed
            ? UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f)
            : downloadIcon();
        TurnipLogic.VariantRelease latestVr = allowLatestFastPath ? fam.latestFor(asset.variant) : null;
        boolean useLatest = allowLatestFastPath && isLatestMatchingAsset(latestVr, asset);
        card.row(title, subtitle, trailing, () -> {
            if (useLatest) confirmInstallGuestLatest(targetInstOrNull, fam, latestVr);
            else confirmInstallGuestAsset(targetInstOrNull, fam, asset);
        });
    }

    private static boolean isLatestMatchingAsset(TurnipLogic.VariantRelease vr, TurnipLogic.DriverAsset asset) {
        if (vr == null || asset == null || vr.guest == null) return false;
        if (!TurnipLogic.isValidOpenGlDriverAttr(vr.openglDriverAttr)) return false;
        String vrTag = !vr.tag.isEmpty() ? vr.tag : vr.guest.tag;
        if (!vrTag.isEmpty() && !asset.tag.isEmpty()) {
            return vrTag.equals(asset.tag) && vr.variant.equalsIgnoreCase(asset.variant);
        }
        return !vr.guest.sha256.isEmpty() && vr.guest.sha256.equalsIgnoreCase(asset.sha256);
    }

    private void showGuestReleaseVariantsDialog(TurnipLogic.DriverFamily fam, TurnipLogic.ReleaseEntry rel,
                                                Instance targetInstOrNull) {
        String title = rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date);
        String famRecVar = recommendedVariantForFamily(fam);
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, title);
        for (int i = 0; i < rel.guestAssets.size(); i++) {
            TurnipLogic.DriverAsset a = rel.guestAssets.get(i);
            String desc = fam != null ? fam.variantDescription(a.variant) : "";
            String sub = (desc.isEmpty() ? "" : (desc + " · ")) + formatSize(a.size);
            if (a.variant.equals(famRecVar)) {
                sb.addOption(SelectionDialog.Option.withBadge(Integer.toString(i), a.variant, sub,
                    I18n.t(S.main_recommended_badge, a.variant), p.accentSoft, p.accentText));
            } else {
                sb.addOption(Integer.toString(i), a.variant, sub);
            }
        }
        sb.onSelectIndex(idx -> {
            TurnipLogic.DriverAsset chosen = rel.guestAssets.get(idx);
            TurnipLogic.VariantRelease latestVr = fam != null ? fam.latestFor(chosen.variant) : null;
            if (isLatestMatchingAsset(latestVr, chosen)) {
                confirmInstallGuestLatest(targetInstOrNull, fam, latestVr);
            } else {
                confirmInstallGuestAsset(targetInstOrNull, fam, chosen);
            }
        }).show();
    }

    private String guestModeShortLabel(String mode) {
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) return I18n.t(S.turnip_mode_pinned_short);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_short);
        return I18n.t(S.turnip_mode_default_short);
    }

    private String guestModeSubtitle(String mode, TurnipLogic.InstalledGuestInfo globalDef) {
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            return I18n.t(S.turnip_mode_mesa_opt_sub);
        }
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            return I18n.t(S.turnip_mode_pinned_opt_sub);
        }
        if (globalDef != null) {
            return I18n.t(S.turnip_mode_default_opt_sub_set, globalDef.displayName(catalog));
        }
        return I18n.t(S.turnip_mode_default_opt_sub_unset);
    }

    private void showInstanceGuestModeDialog(Instance inst, String curMode, LocalGpuState ls) {
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_guest_mode_title));
        String defaultSub = ls.globalDefaultGuest != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set, ls.globalDefaultGuest.displayName(catalog))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
        sb.addOption(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT, I18n.t(S.turnip_mode_default_short), defaultSub);
        sb.addOption(GuestConfigLogic.GUEST_GPU_MODE_MESA, I18n.t(S.turnip_mode_mesa_short),
            I18n.t(S.turnip_mode_mesa_opt_sub));
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(curMode)) {
            String drv = ls.focusedGuest != null
                ? ((ls.focusedGuest.isFlakeTurnip || ls.focusedGuest.isCustomLocal)
                    ? ls.focusedGuest.displayName(catalog) : I18n.t(S.turnip_guest_legacy_local))
                : I18n.t(S.turnip_mode_mesa_short);
            sb.addOption(GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                I18n.t(S.turnip_mode_pinned_opt, drv), I18n.t(S.turnip_mode_pinned_opt_sub));
        }
        sb.selectedKey(curMode).onSelect(opt -> {
            String chosen = opt.key;
            if (curMode.equals(chosen)) return;
            if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(chosen)
                    || GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(chosen)) {
                applyInstanceGuestMode(inst, chosen, ls.focusedHasPerInstanceDriver);
            }
        }).show();
    }

    private void applyInstanceGuestMode(Instance inst, String chosenMode, boolean hasPinnedDriver) {
        Context app = getApplicationContext();
        String modeLabel = guestModeShortLabel(chosenMode);
        if (!hasPinnedDriver) {
            if (opRunning) return;
            opRunning = true;
            AsyncActionRunner.runAsync(this, () -> {
                InstanceProvisioner.setInstanceGuestGpuMode(app, inst, chosenMode, null, null);
                UpdateHubStore.refreshSnapshotAsync(app);
                return Boolean.TRUE;
            }, ok -> {
                opRunning = false;
                setResult(RESULT_OK);
                refreshLocalStateAsync();
                Toast.makeText(this, I18n.t(S.turnip_guest_mode_changed_toast, modeLabel), Toast.LENGTH_SHORT).show();
            }, err -> {
                opRunning = false;
                refreshLocalStateAsync();
                AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
            });
            return;
        }
        runOp(I18n.t(S.turnip_op_switch_mode), true, (cancel, progress) -> {
            try {
                InstanceProvisioner.setInstanceGuestGpuMode(app, inst, chosenMode, cancel, progress);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.turnip_guest_mode_changed_toast, modeLabel), Toast.LENGTH_LONG).show();
        });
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
                    selectedGuestVariant = "";
                    guestVariantInitialized = false;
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

    private LinearLayout guestVariantChip(String label, String value) {
        boolean sel = value.equals(selectedGuestVariant);
        LinearLayout chip = UiKit.pill(this, label, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
        chip.setBackground(UiKit.rippleRound(this, sel ? p.accentSoft : p.surfaceMuted,
            sel ? p.accentPressed : p.surfacePressed, 999f));
        chip.setPadding(dp(12), dp(4), dp(12), dp(4));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> { if (!sel) { selectedGuestVariant = value; render(); } });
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
        if (ls.globalDefaultGuest != null && famId.equals(ls.globalDefaultGuest.family)) {
            String gv = ls.globalDefaultGuest.variantName(catalog);
            if (!gv.isEmpty() && !gv.equalsIgnoreCase(candidateHostVariant)) {
                return gv;
            }
        }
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
    private void openHostFilePicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK_HOST_FILE);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t(S.ssh_err_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void openGuestFilePicker(String targetInstIdOrNull) {
        if ((targetInstIdOrNull == null || targetInstIdOrNull.isEmpty()) && localState.nixInsts.isEmpty()) {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_guest_global_no_instances),
                I18n.t(S.turnip_guest_global_no_instances_sub), I18n.t(S.common_ok), false, null);
            return;
        }
        pendingGuestImportInstId = (targetInstIdOrNull != null && !targetInstIdOrNull.isEmpty()) ? targetInstIdOrNull : null;
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK_GUEST_FILE);
        } catch (Throwable t) {
            pendingGuestImportInstId = null;
            Toast.makeText(this, I18n.t(S.ssh_err_picker), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK_HOST_FILE) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            handleHostImportUri(data.getData());
        } else if (req == REQ_PICK_GUEST_FILE) {
            String targetInstId = pendingGuestImportInstId;
            pendingGuestImportInstId = null;
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            handleGuestImportUri(data.getData(), targetInstId);
        }
    }

    private void handleHostImportUri(Uri uri) {
        Context app = getApplicationContext();
        AtomicInteger hs = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> lg = new AtomicReference<>("");
        runOp(I18n.t(S.turnip_op_imp_host), false, (cancel, progress) -> {
            String displayName = queryUriDisplayName(app, uri);
            progress.onStage(I18n.t(S.turnip_stage_verify_save), 40);
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                TurnipStore.importHostTurnipStream(app, in, displayName);
            }
            WaylandServer.clearCachedGpuFlags();
            hs.set(evaluateAndMaybeRestartWayland(app, progress));
            lg.set(WaylandServer.gpuStatusLabel(app));
            progress.onStage(I18n.t(S.turnip_stage_done), 100);
        }, () -> onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_imported_host)));
    }

    private static String queryUriDisplayName(Context app, Uri uri) {
        if (app == null || uri == null) return "";
        try (Cursor c = app.getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0).trim();
        } catch (Throwable ignored) {}
        return "";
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

    /* ======================== GUEST ACTIONS (LATEST / HISTORICAL / LOCAL IMPORT / CLEAR) ======================== */

    private void confirmInstallGuestLatest(Instance targetInstOrNull, TurnipLogic.DriverFamily fam,
                                           TurnipLogic.VariantRelease vr) {
        if (vr == null) return;
        if (targetInstOrNull == null && localState.nixInsts.isEmpty()) {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_guest_global_no_instances),
                I18n.t(S.turnip_guest_global_no_instances_sub), I18n.t(S.common_ok), false, null);
            return;
        }
        String famId = fam != null ? fam.id : TurnipLogic.FAMILY_TURNIP;
        StringBuilder msg = new StringBuilder();
        TurnipStore.InstalledHostInfo hostInfo = isArm64 ? localState.activeHostInfo : null;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        String varWarn = installVariantWarning(false, fam, vr.variant, hostFam, hostVar);
        String warn = joinWarnings(driverWarningForFamily(fam), varWarn);
        if (!warn.isEmpty()) msg.append(warn).append("\n\n");

        String targetLbl = targetInstOrNull != null
            ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
            : I18n.t(S.turnip_target_global_default);
        String desc = fam != null ? fam.variantDescription(vr.variant) : "";
        String varLabel = desc.isEmpty() ? vr.variant : (vr.variant + " (" + desc + ")");
        String tagDate = vr.date.isEmpty() ? vr.tag : I18n.t(S.turnip_tag_date, vr.tag, vr.date);
        msg.append(I18n.t(S.turnip_guest_latest_confirm_msg, targetLbl, tagDate, varLabel,
            NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL + "#" + vr.openglDriverAttr));

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_flake_confirm_title), msg.toString(),
            I18n.t(S.common_install), recommendation.isUnsupportedKnown() || !varWarn.isEmpty(), () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_flake_install), true, (cancel, progress) -> {
                    try {
                        InstanceProvisioner.installGuestDriverLatest(app, targetInstOrNull, famId, vr, cancel, progress);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> {
                    setResult(RESULT_OK);
                    selectedFamily = famId;
                    selectedGuestVariant = vr.variant;
                    refreshLocalStateAsync();
                    String targetShort = targetInstOrNull != null
                        ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label);
                    Toast.makeText(this,
                        I18n.t(S.turnip_guest_installed_toast_target, targetShort, vr.variant + " · " + vr.tag),
                        Toast.LENGTH_LONG).show();
                });
            });
    }

    private void confirmInstallGuestAsset(Instance targetInstOrNull, TurnipLogic.DriverFamily fam,
                                          TurnipLogic.DriverAsset asset) {
        if (asset == null) return;
        if (targetInstOrNull == null && localState.nixInsts.isEmpty()) {
            UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_guest_global_no_instances),
                I18n.t(S.turnip_guest_global_no_instances_sub), I18n.t(S.common_ok), false, null);
            return;
        }
        String famId = fam != null ? fam.id : TurnipLogic.FAMILY_TURNIP;
        String effProxy = targetInstOrNull != null ? targetInstOrNull.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        String customMirror = PrefsStore.getGithubCustomMirror(this);

        StringBuilder msg = new StringBuilder();
        TurnipStore.InstalledHostInfo hostInfo = isArm64 ? localState.activeHostInfo : null;
        String hostFam = hostInfo != null ? hostInfo.family : "";
        String hostVar = hostInfo != null ? hostInfo.variant : "";
        String varWarn = installVariantWarning(false, fam, asset.variant, hostFam, hostVar);
        String warn = joinWarnings(driverWarningForFamily(fam), varWarn);
        if (!warn.isEmpty()) msg.append(warn).append("\n\n");

        String targetLbl = targetInstOrNull != null
            ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
            : I18n.t(S.turnip_target_global_default);
        String desc = fam != null ? fam.variantDescription(asset.variant) : "";
        String tagDate = asset.date.isEmpty() ? asset.tag : I18n.t(S.turnip_tag_date, asset.tag, asset.date);
        msg.append(I18n.t(S.turnip_dl_target, targetLbl)).append('\n')
            .append(I18n.t(S.turnip_dl_version, tagDate)).append('\n')
            .append(I18n.t(S.turnip_dl_variant, asset.variant, desc)).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, formatSize(asset.size))).append('\n');
        if (asset.sha256.length() >= 12) msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("…\n");
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
        msg.append('\n').append(I18n.t(S.turnip_guest_asset_confirm_msg));

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_guest_asset_confirm_title), msg.toString(),
            I18n.t(S.turnip_dl_btn), recommendation.isUnsupportedKnown() || !varWarn.isEmpty(), () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_guest_asset_install), true, (cancel, progress) -> {
                    try {
                        InstanceProvisioner.installGuestDriverFromAsset(app, targetInstOrNull, famId, asset, cancel, progress);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> {
                    setResult(RESULT_OK);
                    selectedFamily = famId;
                    if (!asset.variant.isEmpty()) selectedGuestVariant = asset.variant;
                    refreshLocalStateAsync();
                    String targetShort = targetInstOrNull != null
                        ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label);
                    Toast.makeText(this,
                        I18n.t(S.turnip_guest_installed_toast_target, targetShort, asset.variant + " · " + asset.tag),
                        Toast.LENGTH_LONG).show();
                });
            });
    }

    private void confirmClearGlobalDefault() {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_confirm_clear_global_title),
            I18n.t(S.turnip_confirm_clear_global_msg), I18n.t(S.common_remove), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_clear_global), false, (cancel, progress) -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    InstanceProvisioner.clearGlobalDefaultGuestDriver(app);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    Toast.makeText(this, I18n.t(S.turnip_cleared_global_toast), Toast.LENGTH_LONG).show();
                });
            });
    }

    private void deleteGuestImportTmp(File tmp) {
        if (tmp == null) return;
        synchronized (guestImportLock) {
            if (pendingGuestImportTmp == tmp) pendingGuestImportTmp = null;
        }
        tmp.delete();
    }

    private void handleGuestImportUri(Uri uri, String targetInstId) {
        if (opRunning || !isAlive()) return;
        Instance targetInst = null;
        if (targetInstId != null && !targetInstId.isEmpty()) {
            targetInst = InstanceStore.find(this, targetInstId);
            if (targetInst == null) {
                Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
                return;
            }
        }
        final Instance finalTarget = targetInst;
        Context app = getApplicationContext();
        synchronized (guestImportLock) {
            if (activityDestroyed) return;
            guestImportWorkerInFlight = true;
        }
        opRunning = true;
        AtomicReference<File> stagedRef = new AtomicReference<>();

        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(S.turnip_op_imp_guest_prepare), I18n.t(S.turnip_stage_verify_save),
            true, I18n.t(S.turnip_op_failed),
            (cancel, progress) -> {
                File tmp = null;
                boolean ok = false;
                try {
                    String displayName = queryUriDisplayName(app, uri);
                    tmp = new File(app.getCacheDir(),
                        "guest-import-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
                    synchronized (guestImportLock) {
                        if (activityDestroyed) throw new HttpClient.CancelledException();
                        pendingGuestImportTmp = tmp;
                    }
                    stagedRef.set(tmp);
                    long total = 0L;
                    try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                cancel.check();
                                total += n;
                                if (total > TurnipLogic.TURNIP_MAX_BYTES) {
                                    throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                                }
                                out.write(buf, 0, n);
                            }
                        }
                    }
                    if (total == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
                    cancel.check();
                    progress.onStage(I18n.t(S.turnip_stage_extract), 75);
                    String detectedFam = InstanceProvisioner.inspectLocalGuestDriverFamily(tmp, displayName);
                    cancel.check();
                    ok = true;
                    return new StagedLocalGuestImport(tmp, displayName, detectedFam, total);
                } finally {
                    boolean shouldDelete;
                    synchronized (guestImportLock) {
                        guestImportWorkerInFlight = false;
                        shouldDelete = !ok || activityDestroyed || cancel.isCancelled();
                        if (shouldDelete && tmp != null && pendingGuestImportTmp == tmp) {
                            pendingGuestImportTmp = null;
                        }
                    }
                    if (shouldDelete && tmp != null) tmp.delete();
                }
            },
            staged -> {
                opRunning = false;
                if (staged == null || staged.tmpFile == null) return;
                if (!isAlive() || !staged.tmpFile.isFile()) {
                    deleteGuestImportTmp(staged.tmpFile);
                    return;
                }
                if (!staged.detectedFamily.isEmpty()) {
                    confirmImportLocalGuestFile(finalTarget, staged.tmpFile, staged.displayName,
                        staged.sizeBytes, staged.detectedFamily);
                } else {
                    showGuestImportFamilyDialog(finalTarget, staged.tmpFile, staged.displayName, staged.sizeBytes);
                }
            },
            () -> {
                opRunning = false;
                synchronized (guestImportLock) { guestImportWorkerInFlight = false; }
                deleteGuestImportTmp(stagedRef.get());
                Toast.makeText(this, I18n.t(S.turnip_op_cancelled), Toast.LENGTH_SHORT).show();
            },
            err -> {
                opRunning = false;
                synchronized (guestImportLock) { guestImportWorkerInFlight = false; }
                deleteGuestImportTmp(stagedRef.get());
                AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
            });
    }

    private void confirmImportLocalGuestFile(Instance targetInstOrNull, File tmpFile, String displayName,
                                             long sizeBytes, String family) {
        if (!isAlive()) {
            deleteGuestImportTmp(tmpFile);
            return;
        }
        String targetLbl = targetInstOrNull != null
            ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
            : I18n.t(S.turnip_target_global_default);
        String shownName = !displayName.isEmpty() ? displayName : tmpFile.getName();
        String famLabel = TurnipLogic.FAMILY_PANVK.equals(family)
            ? I18n.t(S.turnip_import_guest_family_panvk)
            : I18n.t(S.turnip_import_guest_family_turnip);
        String msg = I18n.t(S.turnip_import_guest_confirm_msg,
            targetLbl, shownName, formatSize(sizeBytes), famLabel);

        TextView msgTv = UiKit.text(this, msg, 14f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);

        AtomicBoolean handedOff = new AtomicBoolean(false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, I18n.t(S.turnip_import_guest_confirm_title), msgTv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.common_install), () -> {
            handedOff.set(true);
            sd.dismiss();
            runImportLocalGuestFile(targetInstOrNull, tmpFile, displayName, family);
        });
        sd.dialog.setOnDismissListener(d -> {
            if (activeGuestImportDialog == sd) activeGuestImportDialog = null;
            main.post(() -> {
                if (!handedOff.get()) deleteGuestImportTmp(tmpFile);
            });
        });
        sd.show();
        if (!sd.isShowing()) {
            deleteGuestImportTmp(tmpFile);
        } else {
            activeGuestImportDialog = sd;
        }
    }

    private void showGuestImportFamilyDialog(Instance targetInstOrNull, File tmpFile, String displayName,
                                             long sizeBytes) {
        if (!isAlive()) {
            deleteGuestImportTmp(tmpFile);
            return;
        }
        String shownName = (!displayName.isEmpty() ? displayName : tmpFile.getName())
            + " (" + formatSize(sizeBytes) + ")";
        String targetShort = targetInstOrNull != null
            ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label);
        AtomicBoolean handedOff = new AtomicBoolean(false);

        UiKit.StyledDialog sd = SelectionDialog.builder(this, p, I18n.t(S.turnip_import_guest_family_title))
            .addOption(TurnipLogic.FAMILY_TURNIP,
                I18n.t(S.turnip_import_guest_family_turnip),
                I18n.t(S.turnip_import_guest_family_turnip_sub, shownName, targetShort))
            .addOption(TurnipLogic.FAMILY_PANVK,
                I18n.t(S.turnip_import_guest_family_panvk),
                I18n.t(S.turnip_import_guest_family_panvk_sub, shownName, targetShort))
            .onSelect(opt -> {
                handedOff.set(true);
                runImportLocalGuestFile(targetInstOrNull, tmpFile, displayName, opt.key);
            })
            .show();
        if (sd == null || !sd.isShowing()) {
            deleteGuestImportTmp(tmpFile);
            return;
        }
        activeGuestImportDialog = sd;
        sd.dialog.setOnDismissListener(d -> {
            if (activeGuestImportDialog == sd) activeGuestImportDialog = null;
            main.post(() -> {
                if (!handedOff.get()) deleteGuestImportTmp(tmpFile);
            });
        });
    }

    private void runImportLocalGuestFile(Instance targetInstOrNull, File tmpFile, String displayName, String family) {
        if (opRunning || !isAlive()) {
            deleteGuestImportTmp(tmpFile);
            return;
        }
        synchronized (guestImportLock) {
            if (activityDestroyed) {
                if (pendingGuestImportTmp == tmpFile) pendingGuestImportTmp = null;
                tmpFile.delete();
                return;
            }
            guestImportWorkerInFlight = true;
        }
        Context app = getApplicationContext();
        String targetShort = targetInstOrNull != null
            ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label);
        runOp(I18n.t(S.turnip_op_imp_guest), true, (cancel, progress) -> {
            try {
                InstanceProvisioner.importGuestDriverFile(app, targetInstOrNull, tmpFile, displayName, family, cancel, progress);
            } finally {
                synchronized (guestImportLock) {
                    guestImportWorkerInFlight = false;
                    if (pendingGuestImportTmp == tmpFile) pendingGuestImportTmp = null;
                }
                tmpFile.delete();
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.turnip_imported_guest_toast, targetShort), Toast.LENGTH_LONG).show();
        });
    }

    /* ======================== PROGRESS RUNNER ======================== */

    private void runOp(String title, boolean cancellable, AsyncActionRunner.VoidProgressTask task, Runnable onDone) {
        if (opRunning || !isAlive()) return;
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
