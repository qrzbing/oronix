package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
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
 * Unified GPU Drivers page backed by signed Catalog v2 ({@code Era-Nova/oronix-gpu}) and
 * zero-Nix read-only {@code /run/oronix/gpu} Guest driver packs:
 * <ol>
 *   <li>Device hardware probe, recommended logical channel, quirk notices, and Catalog v2 verification header.</li>
 *   <li>Option A Missing WSI Sentinel banner with 1-tap Cachix-cached {@code Update Base}.</li>
 *   <li>One-Tap Recommended Setup / Update card ({@link GpuCatalogLogic#planOneTapGpu}) supporting
 *       single-download {@code unified} dual installs and split Host/Guest verified downloads.</li>
 *   <li>Host GPU Driver (Android Bionic): mode switch, SysVk &amp; custom crash circuit breakers,
 *       channel/release browser with strict {@code minApi} gating, and local import with 1-tap ABI redirect.</li>
 *   <li>Guest GPU Drivers ({@code /run/oronix/gpu}, zero Nix): Global Default card, Guest channel/release
 *       browser (host-only channels disabled), local import with 1-tap ABI redirect, installed pack
 *       0-second switcher &amp; GC, and instant per-instance mode switching.</li>
 * </ol>
 */
public final class TurnipActivity extends OronixActivity {
    private static final String EXTRA_IS_HOST = "is_host";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String STATE_PENDING_GUEST_IMPORT_INST = "pending_guest_import_inst";
    private static final int REQ_PICK_HOST_FILE = 401;
    private static final int REQ_PICK_GUEST_FILE = 402;

    private static final int HOST_IDLE = 1;
    private static final int HOST_RESTARTED_OK = 2;
    private static final int HOST_RESTART_FAILED = 3;
    private static final int HOST_WINDOWS_OPEN = 4;

    public static Intent intent(Context ctx, boolean isHost, String instanceIdOrNull) {
        Intent i = new Intent(ctx, TurnipActivity.class);
        i.putExtra(EXTRA_IS_HOST, isHost);
        if (!isHost && instanceIdOrNull != null && !instanceIdOrNull.isEmpty()) {
            i.putExtra(EXTRA_INSTANCE_ID, instanceIdOrNull);
        }
        return i;
    }

    private static final class InstanceGpuRowState {
        final Instance inst;
        final boolean hasNix, running;
        final String customIcd, guestMode;
        final GuestGpuStore.InstalledPack pinnedPack, resolvedPack;
        final TurnipLogic.InstalledGuestInfo legacyGuest;
        final GuestGpuStore.WsiLibCheckResult wsiCheck;

        InstanceGpuRowState(Instance inst, boolean hasNix, boolean running, String customIcd, String guestMode,
                            GuestGpuStore.InstalledPack pinnedPack, GuestGpuStore.InstalledPack resolvedPack,
                            TurnipLogic.InstalledGuestInfo legacyGuest, GuestGpuStore.WsiLibCheckResult wsiCheck) {
            this.inst = inst; this.hasNix = hasNix; this.running = running;
            this.customIcd = customIcd != null ? customIcd : "";
            this.guestMode = guestMode != null ? guestMode : GuestConfigLogic.GUEST_GPU_MODE_DEFAULT;
            this.pinnedPack = pinnedPack; this.resolvedPack = resolvedPack;
            this.legacyGuest = legacyGuest; this.wsiCheck = wsiCheck;
        }
    }

    private static final class LocalGpuState {
        final boolean hasHostFile, autoSysVkEligible, hasSystemVulkanFeature, preferSysVk, hasAnyGuestConsumer;
        final int hostVersionCode;
        final String hostSummary, hostBlockedErr, sysBlockedErr, liveWaylandGpuLabel;
        final TurnipStore.InstalledHostInfo hostInfo, activeHostInfo;
        final List<String> kernelDevices;
        final GuestGpuStore.InstalledPack currentGuestPack;
        final TurnipLogic.InstalledGuestInfo legacyGlobalGuest;
        final List<GuestGpuStore.InstalledPack> installedPacks;
        final List<Instance> allInstances;
        final List<InstanceGpuRowState> instanceRows, missingWsiRows;
        final Instance patchelfHelperInst;

        LocalGpuState(boolean hasHostFile, String hostSummary,
                      TurnipStore.InstalledHostInfo hostInfo, TurnipStore.InstalledHostInfo activeHostInfo,
                      String hostBlockedErr, String sysBlockedErr,
                      boolean autoSysVkEligible, boolean hasSystemVulkanFeature, boolean preferSysVk,
                      String liveWaylandGpuLabel, int hostVersionCode, List<String> kernelDevices,
                      GuestGpuStore.InstalledPack currentGuestPack, TurnipLogic.InstalledGuestInfo legacyGlobalGuest,
                      List<GuestGpuStore.InstalledPack> installedPacks, List<Instance> allInstances,
                      List<InstanceGpuRowState> instanceRows, List<InstanceGpuRowState> missingWsiRows,
                      boolean hasAnyGuestConsumer, Instance patchelfHelperInst) {
            this.hasHostFile = hasHostFile;
            this.hostSummary = hostSummary != null ? hostSummary : "";
            this.hostInfo = hostInfo; this.activeHostInfo = activeHostInfo;
            this.hostBlockedErr = hostBlockedErr != null ? hostBlockedErr : "";
            this.sysBlockedErr = sysBlockedErr != null ? sysBlockedErr : "";
            this.autoSysVkEligible = autoSysVkEligible;
            this.hasSystemVulkanFeature = hasSystemVulkanFeature;
            this.preferSysVk = preferSysVk;
            this.liveWaylandGpuLabel = liveWaylandGpuLabel != null ? liveWaylandGpuLabel : "";
            this.hostVersionCode = Math.max(0, hostVersionCode);
            this.kernelDevices = kernelDevices != null ? kernelDevices : Collections.emptyList();
            this.currentGuestPack = currentGuestPack; this.legacyGlobalGuest = legacyGlobalGuest;
            this.installedPacks = installedPacks != null ? installedPacks : Collections.emptyList();
            this.allInstances = allInstances != null ? allInstances : Collections.emptyList();
            this.instanceRows = instanceRows != null ? instanceRows : Collections.emptyList();
            this.missingWsiRows = missingWsiRows != null ? missingWsiRows : Collections.emptyList();
            this.hasAnyGuestConsumer = hasAnyGuestConsumer; this.patchelfHelperInst = patchelfHelperInst;
        }

        static LocalGpuState empty() {
            return new LocalGpuState(false, "", null, null, "", "", false, false, false, "", 0,
                Collections.emptyList(), null, null, Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), false, null);
        }

        InstanceGpuRowState findRow(String id) {
            if (id == null || id.isEmpty()) return null;
            for (InstanceGpuRowState r : instanceRows) {
                if (r.inst != null && id.equals(r.inst.id)) return r;
            }
            return null;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger fetchGen = new AtomicInteger();
    private final AtomicInteger localGen = new AtomicInteger();

    private boolean focusHost;
    private boolean isArm64;
    private boolean loading;
    private boolean catalogVerified;
    private boolean familyInitialized;
    private boolean hostCatalogExpanded;
    private boolean guestCatalogExpanded;
    private boolean opRunning;
    private boolean localStateLoaded;
    private int pendingScrollY = -1;
    private String instanceId;
    private String pendingGuestImportInstId;
    private String gpuRenderer = "";
    private String loadError = "";
    private String selectedHostFamily = "";
    private String selectedGuestFamily = "";
    private String lastNetSig = "";

    private GpuCatalogLogic.CatalogV2 catalog;
    private GpuCatalogLogic.DeviceMatchResult deviceMatch = GpuCatalogLogic.matchDevice(null, null);
    private LocalGpuState localState = LocalGpuState.empty();
    private HttpClient.CancelToken fetchCancel;

    private final Object importTempLock = new Object();
    private File pendingImportTmp;
    private boolean importWorkerInFlight;
    private boolean activityDestroyed;
    private UiKit.StyledDialog activeRedirectDialog;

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
            catalog = TurnipRepo.readSeedCatalogV2(this);
            deviceMatch = GpuCatalogLogic.matchDevice(catalog, GpuDeviceProbe.probeV2Input(gpuRenderer));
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
        UiKit.StyledDialog dlg = activeRedirectDialog;
        activeRedirectDialog = null;
        if (dlg != null && dlg.isShowing()) {
            try { dlg.dismiss(); } catch (Throwable ignored) {}
        }
        File toDelete = null;
        synchronized (importTempLock) {
            activityDestroyed = true;
            if (!importWorkerInFlight && pendingImportTmp != null) {
                toDelete = pendingImportTmp;
                pendingImportTmp = null;
            }
        }
        if (toDelete != null) toDelete.delete();
        super.onDestroy();
    }

    private Instance currentInstance() {
        return instanceId != null ? InstanceStore.find(this, instanceId) : null;
    }

    private String currentNetSig() {
        Instance inst = currentInstance();
        String effProxy = inst != null ? inst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String tok = PrefsStore.getGithubToken(this);
        String tokFp = tok.isEmpty() ? "" : PosixFs.sha256Hex(tok.getBytes(StandardCharsets.UTF_8));
        return effProxy + "|" + PrefsStore.getGithubMirrorMode(this)
            + "|" + PrefsStore.getGithubCustomMirror(this) + "|" + tokFp;
    }

    private void openNetworkSettings() {
        startActivity(SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_NETWORK));
    }

    /* ======================== ASYNC LOCAL STATE & CATALOG V2 FETCH ======================== */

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
        TurnipStore.InstalledHostInfo hostInfo = hasHostFile ? TurnipStore.readHostMeta(app) : null;
        TurnipStore.InstalledHostInfo activeHostInfo = TurnipStore.readActiveHostDriver(app);
        String hostBlockedErr = TurnipStore.hostTurnipBlockedError(app);
        String sysBlockedErr = TurnipStore.hostSysVkBlockedError(app);
        String hostMode = PrefsStore.getHostGpuMode(app);
        boolean autoSysVkEligible = TurnipStore.isAutoSysVkEligible(app);
        boolean hasSysVkFeature = TurnipStore.hasSystemVulkanFeature(app);
        boolean preferSysVk = TurnipStore.shouldPreferSysVkBeforeCustomHost(app, hostMode);
        String liveWaylandGpuLabel = WaylandServer.isRunning() ? WaylandServer.gpuStatusLabel(app) : "";

        int hostVersionCode = 0;
        try {
            PackageInfo pi = CompanionPackageVerifier.getPackageInfoCompat(
                app.getPackageManager(), app.getPackageName(), 0);
            if (pi != null) {
                long vc = pi.getLongVersionCode();
                hostVersionCode = vc > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, vc);
            }
        } catch (Throwable ignored) {}

        List<String> kernelDevices = GpuDeviceProbe.probeKernelDevices();
        GuestGpuStore.InstalledPack currentGuestPack = GuestGpuStore.readCurrentPack(app);
        TurnipLogic.InstalledGuestInfo legacyGlobal = currentGuestPack == null
            ? TurnipStore.readGlobalDefaultGuestDriver(app) : null;
        List<GuestGpuStore.InstalledPack> installedPacks = GuestGpuStore.listInstalledPacks(app);

        List<Instance> allInstances = InstanceStore.list(app);
        List<InstanceGpuRowState> rows = new ArrayList<>(allInstances.size());
        List<InstanceGpuRowState> missingWsiRows = new ArrayList<>();
        String globalVkIcd = PrefsStore.getVkIcd(app);
        boolean hasAnyGuestConsumer = false;
        Instance patchelfHelper = null;

        for (Instance inst : allInstances) {
            if (inst == null) continue;
            boolean hasNix = new File(inst.rootfsDir(), "usr/bin/nix").exists();
            if (hasNix && patchelfHelper == null) patchelfHelper = inst;
            if (hasNix && focusInstanceId != null && focusInstanceId.equals(inst.id)) {
                patchelfHelper = inst;
            }
            boolean running = LinuxService.isRunning(inst.id);
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            String mode = inst.effectiveGuestGpuMode(app);
            String pinnedId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
            GuestGpuStore.InstalledPack pinnedPack = GpuCatalogLogic.isValidPackId(pinnedId)
                ? GuestGpuStore.readPack(app, pinnedId) : null;
            GuestGpuStore.InstalledPack resolvedPack = GuestGpuStore.resolveInstancePack(app, inst);
            TurnipLogic.InstalledGuestInfo legacyGuest = (resolvedPack == null && customIcd.isEmpty()
                    && !GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode))
                ? TurnipStore.readInstalledGuestTurnip(app, inst) : null;
            boolean checkWsi = hasNix && customIcd.isEmpty()
                && !GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode);
            GuestGpuStore.WsiLibCheckResult wsi = checkWsi
                ? GuestGpuStore.checkInstanceWsiLibs(app, inst)
                : new GuestGpuStore.WsiLibCheckResult(true, Collections.emptyList());

            if (customIcd.isEmpty() && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
                hasAnyGuestConsumer = true;
            }
            InstanceGpuRowState row = new InstanceGpuRowState(
                inst, hasNix, running, customIcd, mode, pinnedPack, resolvedPack, legacyGuest, wsi);
            rows.add(row);
            if (checkWsi && !wsi.ready) {
                missingWsiRows.add(row);
            }
        }
        /* Zero-Nix /run/oronix/gpu packs can be prepared before creating the first instance. */
        if (allInstances.isEmpty()) {
            hasAnyGuestConsumer = true;
        }

        return new LocalGpuState(
            hasHostFile, hostSummary, hostInfo, activeHostInfo,
            hostBlockedErr, sysBlockedErr, autoSysVkEligible, hasSysVkFeature, preferSysVk,
            liveWaylandGpuLabel, hostVersionCode, kernelDevices,
            currentGuestPack, legacyGlobal, installedPacks, allInstances, rows, missingWsiRows,
            hasAnyGuestConsumer, patchelfHelper);
    }

    private void fetchCatalog(boolean force) {
        if (fetchCancel != null) fetchCancel.cancel();
        int gen = fetchGen.incrementAndGet();
        HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        fetchCancel = cancel;
        loading = true;
        loadError = "";
        render();

        Context app = getApplicationContext();
        AsyncActionRunner.runBackground(() -> {
            String gpu = GpuDeviceProbe.probeGpuRenderer();
            GpuCatalogLogic.CatalogV2 cached = TurnipRepo.readCachedCatalogV2(app);
            boolean verified = TurnipRepo.hasVerifiedCachedCatalogV2(app);
            boolean fresh = TurnipRepo.isCachedCatalogV2Fresh(app);
            GpuCatalogLogic.DeviceMatchResult cachedMatch =
                GpuCatalogLogic.matchDevice(cached, GpuDeviceProbe.probeV2Input(gpu));

            if (!force && verified && fresh && cached != null) {
                applyFetchResult(gen, gpu, cached, true, cachedMatch, false, "");
                return;
            }
            if (cached != null) {
                applyFetchResult(gen, gpu, cached, verified, cachedMatch, true, "");
            }
            try {
                GpuCatalogLogic.CatalogV2 online = TurnipRepo.fetchCatalogV2(app, force, cancel, null);
                GpuCatalogLogic.DeviceMatchResult onlineMatch =
                    GpuCatalogLogic.matchDevice(online, GpuDeviceProbe.probeV2Input(gpu));
                UpdateHubStore.refreshSnapshotAsync(app);
                applyFetchResult(gen, gpu, online, true, onlineMatch, false, "");
            } catch (Throwable e) {
                if (e instanceof HttpClient.CancelledException || cancel.isCancelled()) return;
                String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                applyFetchResult(gen, gpu, cached, verified, cachedMatch, false, msg);
            }
        });
    }

    private void applyFetchResult(int gen, String gpu, GpuCatalogLogic.CatalogV2 cat,
                                  boolean verified, GpuCatalogLogic.DeviceMatchResult match,
                                  boolean stillLoading, String err) {
        main.post(() -> {
            if (!isAlive() || gen != fetchGen.get()) return;
            gpuRenderer = gpu != null ? gpu : "";
            if (cat != null) {
                catalog = cat;
                catalogVerified = verified && !cat.isRulesSeedOnly();
            }
            deviceMatch = match != null ? match : GpuCatalogLogic.matchDevice(null, null);
            loading = stillLoading;
            if (err != null && !err.isEmpty()) {
                if (catalogVerified) {
                    Toast.makeText(this, I18n.t(S.turnip_refresh_failed_cached, err), Toast.LENGTH_LONG).show();
                    loadError = "";
                } else {
                    loadError = err;
                }
            } else {
                loadError = "";
            }
            render();
        });
    }

    private void initSelectedFamiliesIfNeeded(LocalGpuState ls) {
        if (familyInitialized || catalog == null || catalog.families.isEmpty()) return;
        familyInitialized = true;
        String defFam = "";
        if (deviceMatch.supported && catalog.family(deviceMatch.familyId) != null) {
            defFam = deviceMatch.familyId;
        } else if (ls.hostInfo != null && catalog.family(ls.hostInfo.family) != null) {
            defFam = ls.hostInfo.family;
        } else if (ls.currentGuestPack != null && catalog.family(ls.currentGuestPack.family) != null) {
            defFam = ls.currentGuestPack.family;
        } else {
            defFam = catalog.families.keySet().iterator().next();
        }
        selectedHostFamily = (ls.hostInfo != null && catalog.family(ls.hostInfo.family) != null)
            ? ls.hostInfo.family : defFam;
        selectedGuestFamily = (ls.currentGuestPack != null && catalog.family(ls.currentGuestPack.family) != null)
            ? ls.currentGuestPack.family : defFam;
    }

    /* ======================== RENDER PIPELINE ======================== */

    private void render() {
        if (!isAlive() || page == null) return;
        Instance inst = currentInstance();
        if (instanceId != null && inst == null) {
            finish();
            return;
        }

        ScrollView sv = pageScrollView();
        final int savedScrollY = pendingScrollY >= 0 ? pendingScrollY : (sv != null ? sv.getScrollY() : 0);
        pendingScrollY = savedScrollY;
        page.col.removeAllViews();

        try {
            page.setTitle(I18n.t(S.turnip_title_unified));
            page.setSubtitle(inst != null
                ? I18n.t(S.turnip_sub_unified_v2_inst, inst.name)
                : I18n.t(S.turnip_sub_unified_v2_global));

            FormBuilder form = FormBuilder.into(this, p, page.col);
            if (!isArm64) {
                form.card(4, card -> card.info(
                    I18n.t(S.turnip_unsupported_arch),
                    I18n.t(S.turnip_unsupported_arch_sub, InstanceProvisioner.deviceAbi())));
                return;
            }

            LocalGpuState ls = localState;
            if (catalog != null && localStateLoaded) {
                initSelectedFamiliesIfNeeded(ls);
            }

            String hostMode = PrefsStore.getHostGpuMode(this);
            boolean hostTripped = ls.hasHostFile && !ls.hostBlockedErr.isEmpty();
            boolean sysVkEligible = ls.autoSysVkEligible && ls.hasSystemVulkanFeature;
            boolean sysVkTripped = !ls.sysBlockedErr.isEmpty();

            GpuCatalogLogic.InstalledDriverState hostDriverState = ls.hostInfo != null
                ? ls.hostInfo.toDriverState()
                : (ls.hasHostFile
                    ? new GpuCatalogLogic.InstalledDriverState(true, "", "", "", true)
                    : GpuCatalogLogic.InstalledDriverState.none());
            GpuCatalogLogic.InstalledDriverState guestDriverState = ls.currentGuestPack != null
                ? ls.currentGuestPack.toDriverState()
                : GpuCatalogLogic.InstalledDriverState.none();

            GpuCatalogLogic.OneTapGpuPlan plan = GpuCatalogLogic.planOneTapGpu(
                catalog,
                new GpuCatalogLogic.OneTapGpuInput(
                    deviceMatch, hostMode, Build.VERSION.SDK_INT, ls.hostVersionCode,
                    sysVkEligible, sysVkTripped, hostTripped,
                    hostDriverState, guestDriverState,
                    ls.hasAnyGuestConsumer, !ls.missingWsiRows.isEmpty()));

            /* 1. Device & Catalog v2 Header + Quirk & Channel Mismatch Notices */
            renderDeviceAndCatalogHeader(form, inst, ls);

            /* 2. Option A Missing WSI Sentinel Banner */
            renderWsiMissingBannerIfNeeded(form, inst, ls);

            /* 3. One-Tap Recommended Setup / Update Card */
            renderOneTapSection(form, plan, ls);

            /* 4. Host GPU Driver Section (Android / Wayland) */
            renderHostSection(form, ls, hostMode);

            /* 5. Guest GPU Drivers Section (Zero-Nix /run/oronix/gpu) */
            renderGuestSection(form, inst, ls);

            form.footer(I18n.t(S.turnip_catalog_v2_footer) + "\n" + I18n.t(S.turnip_footer_host));
        } finally {
            restoreScrollPosition(sv, savedScrollY);
        }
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
                if (targetY > 0 && isAlive()) sv.scrollTo(0, targetY);
            });
        } else {
            pendingScrollY = -1;
        }
    }

    /* ======================== SECTION 1: DEVICE & CATALOG V2 HEADER ======================== */

    private void renderDeviceAndCatalogHeader(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        boolean zh = I18n.isChinese();
        String hwRenderer = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
        String soc = GpuDeviceProbe.deviceSocModel();
        StringBuilder devSub = new StringBuilder();
        if (!soc.isEmpty() && !soc.equals(hwRenderer)) {
            devSub.append("SoC ").append(soc).append(" \u00b7 ");
        }
        devSub.append("Android ").append(apiToAndroidVersion(Build.VERSION.SDK_INT))
            .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (!ls.kernelDevices.isEmpty()) {
            devSub.append(" \u00b7 ").append(String.join(", ", ls.kernelDevices));
        }
        if (deviceMatch.supported && !deviceMatch.channelId.isEmpty()) {
            String chDisp = GpuCatalogLogic.channelDisplayName(catalog, deviceMatch.channelId);
            devSub.append('\n').append(I18n.t(S.turnip_device_rec,
                hwRenderer.isEmpty() ? "ARM64" : hwRenderer,
                chDisp + " (" + deviceMatch.channelId + ")"));
        }

        View recPill = deviceMatch.supported && !deviceMatch.channelId.isEmpty()
            ? UiKit.pill(this, deviceMatch.channelId, p.accentSoft, p.accentText, 0, 22, 11f, 999f)
            : (deviceMatch.isExplicitlyUnsupported()
                ? UiKit.pill(this, I18n.t(S.turnip_pill_off), p.dangerSoft, p.danger, 0, 22, 11f, 999f)
                : null);

        form.card(4, card -> {
            card.info(hwRenderer.isEmpty() ? "ARM64 GPU" : hwRenderer, devSub.toString(), recPill);

            StringBuilder catSub = new StringBuilder();
            View catTrail;
            if (loading && !catalogVerified) {
                catSub.append(I18n.t(S.turnip_fetching_releases));
                ProgressBar pb = new ProgressBar(this);
                pb.setLayoutParams(new LinearLayout.LayoutParams(dp(18), dp(18)));
                catTrail = pb;
            } else if (catalogVerified && catalog != null && !catalog.isRulesSeedOnly()) {
                if (!catalog.generatedAt.isEmpty()) {
                    catSub.append(I18n.t(S.turnip_catalog_v2_verified_seq,
                        catalog.catalogSeq, shortIsoDate(catalog.generatedAt)));
                } else {
                    catSub.append(I18n.t(S.turnip_catalog_v2_verified, catalog.catalogSeq));
                }
                appendNetTags(catSub, focusedInst);
                if (loading) catSub.append(I18n.t(S.turnip_tag_fetching));
                catTrail = UiKit.pill(this, I18n.t(S.turnip_catalog_v2_verified_short, catalog.catalogSeq),
                    p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 22, 11f, 999f);
            } else {
                catSub.append(!loadError.isEmpty() ? loadError : I18n.t(S.turnip_catalog_v2_seed_only));
                appendNetTags(catSub, focusedInst);
                catTrail = UiKit.pill(this, I18n.t(S.turnip_catalog_v2_seed_short),
                    p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
            }
            card.row(I18n.t(S.turnip_catalog_v2_source), catSub.toString(), catTrail, () -> fetchCatalog(true));
        });

        /* Matched Quirk notices (e.g. Kirin 990 kbase uAPI 11.38) */
        for (String notice : deviceMatch.notices(zh)) {
            if (notice != null && !notice.trim().isEmpty()) {
                form.banner(I18n.t(S.turnip_guide_quirk_notice_prefix, notice.trim()),
                    p.accentSoft, p.accentText, 8, 0);
            }
        }

        /* Installed Host/Guest channel mismatch banner */
        TurnipStore.InstalledHostInfo effHost = ls.preferSysVk ? null : ls.activeHostInfo;
        String hostFam = (effHost != null && !effHost.isCustomLocal()) ? effHost.family : "";
        String hostCh = (effHost != null && !effHost.isCustomLocal()) ? effHost.channel : "";
        GuestGpuStore.InstalledPack refGuest = ls.currentGuestPack;
        if (focusedInst != null) {
            InstanceGpuRowState fRow = ls.findRow(focusedInst.id);
            if (fRow != null) refGuest = fRow.resolvedPack;
        }
        String guestFam = (refGuest != null && !refGuest.isCustomLocal()) ? refGuest.family : "";
        String guestCh = (refGuest != null && !refGuest.isCustomLocal()) ? refGuest.channel : "";
        GpuCatalogLogic.ChannelMismatch mismatch = GpuCatalogLogic.evaluateChannelMismatch(
            catalog, deviceMatch, hostFam, hostCh, guestFam, guestCh);
        if (mismatch.hasMismatch()) {
            String summary = GpuCatalogLogic.formatChannelMismatchSummary(catalog, mismatch);
            if (!summary.isEmpty()) {
                form.banner(I18n.t(S.turnip_channel_mismatch_title) + "\n" + summary,
                    p.dangerSoft, p.danger, 8, 0);
            }
        }
    }

    private void appendNetTags(StringBuilder sb, Instance focusedInst) {
        String effProxy = focusedInst != null ? focusedInst.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        if (!effProxy.isEmpty()) sb.append(I18n.t(S.turnip_tag_proxy));
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) {
            sb.append(I18n.t(S.turnip_tag_mirror));
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            sb.append(I18n.t(S.turnip_tag_auto_mirror));
        }
    }

    /* ======================== SECTION 2: OPTION A WSI SENTINEL BANNER ======================== */

    private void renderWsiMissingBannerIfNeeded(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        List<InstanceGpuRowState> affected = new ArrayList<>();
        if (focusedInst != null) {
            InstanceGpuRowState fr = ls.findRow(focusedInst.id);
            if (fr != null && fr.hasNix && fr.wsiCheck != null && !fr.wsiCheck.ready) {
                affected.add(fr);
            }
        } else {
            affected.addAll(ls.missingWsiRows);
        }
        if (affected.isEmpty()) return;

        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;
        int amberStroke = p.dark ? 0xFFD97706 : 0xFFF59E0B;

        LinearLayout card = UiKit.groupedCard(this, p);
        card.setBackground(UiKit.roundRectStroke(this, p.surface, amberStroke, 1.5f, 20f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_shield);
        ic.setImageTintList(ColorStateList.valueOf(amberFg));
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        icLp.setMarginEnd(dp(8));
        head.addView(ic, icLp);
        TextView titleTv = UiKit.text(this, I18n.t(S.turnip_wsi_missing_title), 15f, p.textPrimary, UiKit.SANS_BOLD);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(UiKit.pill(this, I18n.t(S.turnip_wsi_missing_pill), amberBg, amberFg, 0, 22, 11f, 999f));
        card.addView(head, UiKit.lpMatchWrap(this, 0, 0));

        StringBuilder msg = new StringBuilder();
        if (affected.size() == 1) {
            InstanceGpuRowState one = affected.get(0);
            msg.append(one.inst.name).append(": ")
                .append(I18n.t(S.turnip_wsi_missing_sub, String.join(", ", one.wsiCheck.missingLibs)));
        } else {
            msg.append(I18n.t(S.turnip_wsi_missing_banner_home, affected.size()));
            for (InstanceGpuRowState r : affected) {
                msg.append("\n\u2022 ").append(r.inst.name).append(": ")
                    .append(String.join(", ", r.wsiCheck.missingLibs));
            }
        }
        TextView msgTv = UiKit.text(this, msg.toString(), 12.5f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(2f), 1f);
        msgTv.setPadding(0, dp(6), 0, dp(12));
        card.addView(msgTv, UiKit.lpMatchWrap(this, 0, 0));

        List<Instance> targets = new ArrayList<>(affected.size());
        for (InstanceGpuRowState r : affected) targets.add(r.inst);
        LinearLayout btn = UiKit.tonalButton(this, I18n.t(S.turnip_wsi_update_base_btn),
            R.drawable.ic_refresh, amberBg, amberFg, p.surfacePressed);
        btn.setOnClickListener(v -> runUpdateManagedBases(targets));
        card.addView(btn, UiKit.lpMatchWrap(this, 0, 0));

        form.addView(card, 10);
    }

    private void runUpdateManagedBases(List<Instance> targets) {
        if (targets == null || targets.isEmpty()) return;
        Context app = getApplicationContext();
        int total = targets.size();
        runOp(I18n.t(S.inst_base_updating), true, (cancel, progress) -> {
            try {
                for (int i = 0; i < total; i++) {
                    cancel.check();
                    Instance item = targets.get(i);
                    int idx = i;
                    int basePct = (idx * 100) / total;
                    int span = Math.max(1, 100 / total);
                    InstanceProvisioner.updateManagedBase(app, item, cancel, (stage, subPct) -> {
                        int overall = Math.min(99, basePct + (Math.max(0, subPct) * span) / 100);
                        String text = total == 1
                            ? stage
                            : I18n.t(S.turnip_flake_batch_progress, idx + 1, total, item.name, stage);
                        progress.onStage(text, Math.max(1, overall));
                    });
                }
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.inst_base_updated), Toast.LENGTH_LONG).show();
        });
    }

    /* ======================== SECTION 3: ONE-TAP SETUP / SYNC CARD ======================== */

    private void renderOneTapSection(FormBuilder form, GpuCatalogLogic.OneTapGpuPlan plan, LocalGpuState ls) {
        boolean zh = I18n.isChinese();
        switch (plan.actionType) {
            case INSTALL_RECOMMENDED:
            case SYNC_AND_UPDATE: {
                boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED;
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

                String recLbl = GpuCatalogLogic.channelDisplayName(catalog, plan.recommendedChannelId);
                if (!recLbl.isEmpty()) {
                    titleRow.addView(UiKit.pill(this,
                        TurnipLogic.familyShortName(plan.familyId) + " \u00b7 " + recLbl,
                        p.accentSoft, p.accentText, 0, 22, 11f, 999f));
                }
                card.addView(titleRow, UiKit.lpMatchWrap(this, 0, 0));

                if (plan.useUnifiedDownload && plan.needsHostAction && plan.needsGuestAction) {
                    UiKit.FlowLayout tags = UiKit.flowRow(this, 6, 4);
                    tags.addView(UiKit.pill(this, I18n.t(S.turnip_badge_unified),
                        p.greenPill, p.greenPillText, 0, 20, 10.5f, 999f));
                    card.addView(tags, UiKit.lpMatchWrap(this, 6, 0));
                }

                StringBuilder lines = new StringBuilder();
                if (plan.needsHostAction && plan.targetHostRelease != null && plan.targetHostAsset != null) {
                    String chLbl = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedHostChannelId);
                    lines.append(I18n.t(plan.hostActionIsUpdate
                        ? S.turnip_onetap_line_host_update : S.turnip_onetap_line_host_install,
                        chLbl, plan.targetHostRelease.tag, formatSize(plan.targetHostAsset.size)));
                } else if (plan.hostAlreadySysVk) {
                    lines.append(I18n.t(S.turnip_onetap_line_host_sysvk));
                } else if (plan.hostBlockedByMinApi) {
                    lines.append(I18n.t(S.turnip_min_api_incompat,
                        apiToAndroidVersion(plan.requiredHostMinApi), plan.requiredHostMinApi, Build.VERSION.SDK_INT));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_host_ready));
                }

                lines.append('\n');
                if (plan.needsGuestAction && plan.targetGuestRelease != null && plan.targetGuestAsset != null) {
                    String gChLbl = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedGuestChannelId);
                    int defaultCount = countDefaultFollowingInstances(ls);
                    if (defaultCount > 0) {
                        lines.append(I18n.p(
                            plan.guestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update_cover_one
                                : S.turnip_onetap_line_guest_default_install_cover_one,
                            plan.guestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update_cover_other
                                : S.turnip_onetap_line_guest_default_install_cover_other,
                            defaultCount, gChLbl, plan.targetGuestRelease.tag, defaultCount));
                    } else {
                        lines.append(I18n.t(
                            plan.guestActionIsUpdate
                                ? S.turnip_onetap_line_guest_default_update
                                : S.turnip_onetap_line_guest_default_install,
                            gChLbl, plan.targetGuestRelease.tag));
                    }
                } else if (plan.guestPreservedCustomLocal) {
                    String curLbl = ls.currentGuestPack != null
                        ? ls.currentGuestPack.displayName(catalog) : I18n.t(S.turnip_pill_local);
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_custom, curLbl));
                } else {
                    lines.append(I18n.t(S.turnip_onetap_line_guest_default_ready));
                }

                if (plan.useUnifiedDownload && plan.needsHostAction && plan.needsGuestAction) {
                    lines.append('\n').append(I18n.t(S.turnip_onetap_dlg_guest_v2_unified_sub));
                }

                TextView sumTv = UiKit.text(this, lines.toString(), 13f, p.textSecondary, UiKit.SANS);
                sumTv.setLineSpacing(dp(2.5f), 1f);
                sumTv.setPadding(0, dp(8), 0, dp(14));
                card.addView(sumTv, UiKit.lpMatchWrap(this, 0, 0));

                LinearLayout btn = UiKit.tonalButton(this,
                    I18n.t(isInstall ? S.turnip_onetap_btn_setup : S.turnip_onetap_btn_sync),
                    R.drawable.ic_download, p.accentSoft, p.accentText, p.accentPressed);
                btn.setOnClickListener(v -> showOneTapConfirmDialog(plan, ls));
                card.addView(btn, UiKit.lpMatchWrap(this, 0, 0));

                form.addView(card, 10);
                break;
            }
            case UP_TO_DATE: {
                String chDisp = GpuCatalogLogic.channelDisplayName(catalog, plan.recommendedChannelId);
                form.card(10, card -> card.info(
                    I18n.t(S.turnip_onetap_uptodate_title),
                    I18n.t(S.turnip_onetap_uptodate_sub, plan.familyDisplayName(zh), chDisp),
                    UiKit.pill(this, I18n.t(S.turnip_onetap_uptodate_pill),
                        p.greenPill, p.greenPillText, R.drawable.ic_check_circle, 24, 11.5f, 999f)));
                break;
            }
            case INCOMPATIBLE_API: {
                form.banner(I18n.t(S.turnip_min_api_incompat,
                    apiToAndroidVersion(plan.requiredHostMinApi), plan.requiredHostMinApi, Build.VERSION.SDK_INT),
                    p.dangerSoft, p.danger, 10, 0);
                break;
            }
            case HOST_DISABLED: {
                form.banner(I18n.t(S.turnip_onetap_host_disabled_banner), p.surfaceMuted, p.textSecondary, 10, 0);
                break;
            }
            case UNSUPPORTED_DEVICE: {
                if (deviceMatch.isExplicitlyUnsupported()) {
                    String hw = !gpuRenderer.isEmpty() ? gpuRenderer : GpuDeviceProbe.deviceSocModel();
                    String reason = deviceMatch.reason(zh);
                    if (reason.isEmpty()) {
                        reason = I18n.t(S.turnip_device_unsupported_generic, hw.isEmpty() ? "unknown" : hw);
                    }
                    form.banner(reason, p.dangerSoft, p.danger, 10, 0);
                } else {
                    form.banner(I18n.t(S.turnip_onetap_unknown_device_banner), p.surfaceMuted, p.textSecondary, 10, 0);
                }
                break;
            }
            case NO_CATALOG:
            default: {
                renderCatalogMissingCard(form);
                break;
            }
        }
    }

    private void renderCatalogMissingCard(FormBuilder form) {
        form.card(10, card -> {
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
                        loadError.isEmpty() ? I18n.t(S.turnip_catalog_v2_seed_only) : loadError)
                    .nav(I18n.t(S.common_retry), null, () -> fetchCatalog(true))
                    .lastRow().setTitleColor(p.accentText);
                card.nav(I18n.t(S.turnip_net_settings), null, this::openNetworkSettings);
            }
        });
    }

    private void showOneTapConfirmDialog(GpuCatalogLogic.OneTapGpuPlan plan, LocalGpuState ls) {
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
        if (plan.needsHostAction && plan.targetHostRelease != null && plan.targetHostAsset != null) {
            String hCh = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedHostChannelId);
            hostCb = new CheckBox(this);
            hostCb.setText(I18n.t(plan.hostActionIsUpdate
                ? S.turnip_onetap_dlg_host_update_cb : S.turnip_onetap_dlg_host_install_cb,
                hCh, plan.targetHostRelease.tag, formatSize(plan.targetHostAsset.size)));
            hostCb.setTextColor(p.textPrimary);
            hostCb.setTextSize(13.5f);
            hostCb.setChecked(true);
            hostCard.addView(hostCb, UiKit.lpMatchWrap(this, 0, 0));

            TextView hostMetaTv = UiKit.text(this,
                I18n.t(S.turnip_onetap_dlg_host_verify_sub, "Era-Nova/oronix-gpu"),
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

        /* Guest block */
        TextView guestHdr = UiKit.text(this, I18n.t(S.turnip_onetap_dlg_guest_default_hdr),
            12.5f, p.textSecondary, UiKit.SANS_MED);
        guestHdr.setPadding(dp(2), dp(14), dp(2), dp(6));
        box.addView(guestHdr);

        LinearLayout guestCard = UiKit.groupedCard(this, p);
        guestCard.setBackground(UiKit.roundRect(this, p.bg, 12f));
        guestCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        final CheckBox guestCb;
        if (plan.needsGuestAction && plan.targetGuestRelease != null && plan.targetGuestAsset != null) {
            String gCh = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedGuestChannelId);
            guestCb = new CheckBox(this);
            guestCb.setText(I18n.t(plan.guestActionIsUpdate
                ? S.turnip_onetap_dlg_guest_default_update_cb
                : S.turnip_onetap_dlg_guest_default_install_cb,
                gCh, plan.targetGuestRelease.tag));
            guestCb.setTextColor(p.textPrimary);
            guestCb.setTextSize(13.5f);
            guestCb.setChecked(true);
            guestCard.addView(guestCb, UiKit.lpMatchWrap(this, 0, 0));

            String sub = (plan.useUnifiedDownload && plan.needsHostAction)
                ? I18n.t(S.turnip_onetap_dlg_guest_v2_unified_sub)
                : I18n.t(S.turnip_onetap_dlg_guest_v2_sub);
            TextView guestMetaTv = UiKit.text(this, sub, 11.5f, p.textTertiary, UiKit.SANS);
            guestMetaTv.setLineSpacing(dp(1.5f), 1f);
            guestMetaTv.setPadding(dp(32), dp(2), dp(4), 0);
            guestCard.addView(guestMetaTv);
        } else {
            guestCb = null;
            String note = plan.guestPreservedCustomLocal
                ? I18n.t(S.turnip_onetap_dlg_guest_default_custom_note,
                    ls.currentGuestPack != null ? ls.currentGuestPack.displayName(catalog) : I18n.t(S.turnip_pill_local))
                : I18n.t(S.turnip_onetap_dlg_guest_default_ready_note);
            TextView guestReadyTv = UiKit.text(this, note, 13f,
                plan.guestPreservedCustomLocal ? p.textSecondary : p.greenPillText, UiKit.SANS_MED);
            guestReadyTv.setPadding(dp(2), dp(2), dp(2), dp(2));
            guestCard.addView(guestReadyTv);
        }
        box.addView(guestCard, UiKit.lpMatchWrap(this, 0, 0));

        ScrollView sv = UiKit.cappedScrollView(this, 0.62f);
        sv.addView(box);

        boolean isInstall = plan.actionType == GpuCatalogLogic.OneTapActionType.INSTALL_RECOMMENDED;
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p,
            I18n.t(isInstall ? S.turnip_onetap_dlg_title_setup : S.turnip_onetap_dlg_title_sync), sv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);

        final LinearLayout[] primaryRef = { null };
        Runnable refreshBtn = () -> {
            int sel = (hostCb != null && hostCb.isChecked() ? 1 : 0)
                + (guestCb != null && guestCb.isChecked() ? 1 : 0);
            LinearLayout btn = primaryRef[0];
            if (btn == null) return;
            btn.setAlpha(sel > 0 ? 1f : 0.45f);
            for (int i = 0; i < btn.getChildCount(); i++) {
                View c = btn.getChildAt(i);
                if (c instanceof TextView) {
                    ((TextView) c).setText(I18n.t(S.turnip_onetap_dlg_start_btn, sel));
                    break;
                }
            }
        };

        LinearLayout primaryBtn = sd.addPrimaryAction(p, I18n.t(S.turnip_onetap_dlg_start_btn, 0), () -> {
            boolean doHost = hostCb != null && hostCb.isChecked();
            boolean doGuest = guestCb != null && guestCb.isChecked();
            if (!doHost && !doGuest) {
                Toast.makeText(this, I18n.t(S.turnip_onetap_dlg_nothing_selected), Toast.LENGTH_SHORT).show();
                return;
            }
            sd.dismiss();
            executeOneTapPlan(plan, doHost, doGuest, ls);
        });
        primaryRef[0] = primaryBtn;

        if (hostCb != null) hostCb.setOnCheckedChangeListener((b, ch) -> refreshBtn.run());
        if (guestCb != null) guestCb.setOnCheckedChangeListener((b, ch) -> refreshBtn.run());
        refreshBtn.run();
        sd.show();
    }

    private void executeOneTapPlan(GpuCatalogLogic.OneTapGpuPlan plan, boolean doHost,
                                   boolean doGuest, LocalGpuState ls) {
        Context app = getApplicationContext();
        AtomicBoolean hostOk = new AtomicBoolean(false);
        AtomicBoolean guestOk = new AtomicBoolean(false);
        AtomicInteger hostState = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> liveGpu = new AtomicReference<>("");
        AtomicInteger completed = new AtomicInteger(0);
        List<String> errs = Collections.synchronizedList(new ArrayList<>());

        boolean singleUnified = doHost && doGuest && plan.useUnifiedDownload && plan.unifiedAsset != null;
        int totalSteps = singleUnified ? 1 : ((doHost ? 1 : 0) + (doGuest ? 1 : 0));

        runOp(I18n.t(S.turnip_onetap_op_title), true, (cancel, progress) -> {
            try {
                if (singleUnified) {
                    GpuCatalogLogic.ReleaseAsset ua = plan.unifiedAsset;
                    File zip = TurnipRepo.downloadVerifiedPack(
                        app, ua.url, ua.sha256, ua.size, ua.name, null, cancel,
                        scaledRepoProgress(progress, 0, 75, ""));
                    try {
                        progress.onStage(I18n.t(S.turnip_stage_verify_save), 80);
                        try {
                            TurnipStore.installHostFromSpecV1Zip(app, zip, plan.targetHostRelease);
                            hostOk.set(true);
                            completed.incrementAndGet();
                        } catch (HttpClient.CancelledException ce) {
                            throw ce;
                        } catch (Throwable e) {
                            errs.add("\u2022 " + I18n.t(S.turnip_side_host) + ": " + safeErr(e));
                        }

                        cancel.check();
                        progress.onStage(I18n.t(S.turnip_stage_verify_save), 90);
                        try {
                            GuestGpuStore.installFromSpecV1Zip(app, zip, plan.targetGuestRelease, true, null);
                            guestOk.set(true);
                            completed.incrementAndGet();
                        } catch (HttpClient.CancelledException ce) {
                            throw ce;
                        } catch (Throwable e) {
                            errs.add("\u2022 " + I18n.t(S.turnip_guest_global_default_label) + ": " + safeErr(e));
                        }
                    } finally {
                        zip.delete();
                    }
                } else {
                    int step = 0;
                    if (doHost && plan.targetHostAsset != null) {
                        runSplitOneTapStep(app, true, plan.targetHostRelease, plan.targetHostAsset,
                            ++step, totalSteps, cancel, progress, hostOk, completed, errs);
                    }
                    if (doGuest && plan.targetGuestAsset != null) {
                        runSplitOneTapStep(app, false, plan.targetGuestRelease, plan.targetGuestAsset,
                            ++step, totalSteps, cancel, progress, guestOk, completed, errs);
                    }
                }

                if (hostOk.get()) {
                    hostState.set(evaluateAndMaybeRestartWayland(app, progress));
                    liveGpu.set(WaylandServer.gpuStatusLabel(app));
                }
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                UpdateHubStore.refreshSnapshotAsync(app);
            }
        }, () -> {
            setResult(RESULT_OK);
            if (!plan.familyId.isEmpty()) {
                selectedHostFamily = plan.familyId;
                selectedGuestFamily = plan.familyId;
            }
            refreshLocalStateAsync();

            boolean hasRunningGuest = guestOk.get() && anyRunningDefaultInstance(ls);
            String runningSuffix = hasRunningGuest ? ("\n\n" + I18n.t(S.turnip_onetap_done_running_note)) : "";
            int hs = hostState.get();

            if (!errs.isEmpty()) {
                String msg = I18n.t(S.turnip_onetap_done_partial, completed.get(), errs.size(),
                    String.join("\n", errs)) + runningSuffix;
                if (hostOk.get() && (hs == HOST_WINDOWS_OPEN || hs == HOST_RESTART_FAILED)) {
                    promptRestartWayland(I18n.t(S.turnip_op_failed),
                        msg + "\n\n" + I18n.t(S.turnip_updated_host_msg));
                } else {
                    UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_op_failed), msg,
                        I18n.t(S.common_ok), false, null);
                }
                return;
            }

            if (hostOk.get() && (hs == HOST_WINDOWS_OPEN || hs == HOST_RESTART_FAILED)) {
                promptRestartWayland(I18n.t(S.turnip_updated_host_title),
                    I18n.t(S.turnip_updated_host_msg) + runningSuffix);
            } else if (hostOk.get() && hs == HOST_RESTARTED_OK) {
                String msg = guestOk.get()
                    ? I18n.t(S.turnip_onetap_done_host_guest_default_toast, liveGpu.get())
                    : I18n.t(S.turnip_host_live_toast, liveGpu.get());
                if (hasRunningGuest) msg += " \u00b7 " + I18n.t(S.turnip_onetap_done_running_note);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            } else if (hostOk.get() && !guestOk.get() && plan.targetHostRelease != null) {
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedHostChannelId);
                Toast.makeText(this, I18n.t(S.turnip_installed_host_next,
                    I18n.t(S.turnip_installed_toast, plan.targetHostRelease.tag, chLbl)),
                    Toast.LENGTH_LONG).show();
            } else if (guestOk.get() && plan.targetGuestRelease != null) {
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, plan.resolvedGuestChannelId);
                String msg = I18n.t(S.turnip_onetap_done_guest_default_toast,
                    chLbl + " \u00b7 " + plan.targetGuestRelease.tag);
                if (hasRunningGuest) msg += " \u00b7 " + I18n.t(S.turnip_onetap_done_running_note);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, I18n.t(S.turnip_onetap_done_toast), Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static void runSplitOneTapStep(Context app, boolean isHost,
                                           GpuCatalogLogic.ReleaseEntry rel, GpuCatalogLogic.ReleaseAsset asset,
                                           int stepIndex, int totalSteps,
                                           HttpClient.CancelToken cancel, InstanceProvisioner.InstallListener progress,
                                           AtomicBoolean okFlag, AtomicInteger completed,
                                           List<String> errs) throws Exception {
        cancel.check();
        int basePct = ((stepIndex - 1) * 90) / totalSteps;
        int span = Math.max(1, 90 / totalSteps);
        try {
            String prefix = totalSteps == 1 ? ""
                : I18n.t(isHost ? S.turnip_onetap_stage_host : S.turnip_onetap_stage_guest_default,
                    stepIndex, totalSteps, "");
            File zip = TurnipRepo.downloadVerifiedPack(
                app, asset.url, asset.sha256, asset.size, asset.name, null, cancel,
                scaledRepoProgress(progress, basePct, (span * 8) / 10, prefix));
            try {
                progress.onStage(I18n.t(S.turnip_stage_verify_save), basePct + (span * 9) / 10);
                if (isHost) {
                    TurnipStore.installHostFromSpecV1Zip(app, zip, rel);
                } else {
                    GuestGpuStore.installFromSpecV1Zip(app, zip, rel, true, null);
                }
                okFlag.set(true);
                completed.incrementAndGet();
            } finally {
                zip.delete();
            }
        } catch (HttpClient.CancelledException ce) {
            throw ce;
        } catch (Throwable e) {
            if (totalSteps == 1) throw toException(e);
            String label = I18n.t(isHost ? S.turnip_side_host : S.turnip_guest_global_default_label);
            errs.add("\u2022 " + label + ": " + safeErr(e));
        }
    }

    private void renderHostSection(FormBuilder form, LocalGpuState ls, String hostMode) {
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode) && ls.autoSysVkEligible);
        boolean hasSysVk = sysAllowed && ls.hasSystemVulkanFeature;
        String liveGpuLine = !ls.liveWaylandGpuLabel.isEmpty() ? ("\n" + ls.liveWaylandGpuLabel) : "";

        TurnipStore.InstalledHostInfo hi = ls.hostInfo;
        GpuCatalogLogic.ChannelUpdateResult hostUpd = null;
        if (catalog != null && !catalog.isRulesSeedOnly() && ls.hasHostFile && hi != null
                && !hi.isCustomLocal() && !hi.channel.isEmpty()) {
            GpuCatalogLogic.ChannelUpdateResult res = GpuCatalogLogic.findChannelUpdate(
                catalog, hi.channel, hi.version, hi.assetSha256,
                GpuCatalogLogic.TARGET_HOST, Build.VERSION.SDK_INT, ls.hostVersionCode);
            if (res.updateAvailable && res.targetRelease != null && res.targetAsset != null) {
                hostUpd = res;
            }
        }
        final GpuCatalogLogic.ChannelUpdateResult finalHostUpd = hostUpd;

        form.section(I18n.t(S.turnip_sec_host_driver), card -> {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostMode)) {
                card.info(I18n.t(S.turnip_status_host_off), I18n.t(S.turnip_using_shm),
                    UiKit.pill(this, I18n.t(S.turnip_pill_off), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)
                    || (ls.preferSysVk && hasSysVk && ls.sysBlockedErr.isEmpty())) {
                if (!ls.sysBlockedErr.isEmpty()) {
                    card.info(I18n.t(S.turnip_status_sysvk_ready),
                        I18n.t(S.turnip_status_sysvk_tripped, ls.sysBlockedErr),
                        UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f));
                } else {
                    String extraCustom = (ls.hasHostFile && hi != null)
                        ? ("\n" + hi.displayName(catalog) + " \u00b7 " + formatHostDetailSub(hi, ls.hostSummary))
                        : "";
                    card.info(I18n.t(S.turnip_status_sysvk_ready),
                        I18n.t(S.turnip_status_sysvk_sub) + liveGpuLine + extraCustom,
                        UiKit.pill(this, I18n.t(S.turnip_pill_sysvk), p.greenPill, p.greenPillText, 0, 22, 11f, 999f));
                }
            } else if (ls.hasHostFile && !ls.hostBlockedErr.isEmpty()) {
                String title = hi != null ? hi.displayName(catalog) : I18n.t(S.turnip_imported_custom);
                card.info(title, I18n.t(S.turnip_tripped_sub, ls.hostBlockedErr, formatHostDetailSub(hi, ls.hostSummary)),
                    UiKit.pill(this, I18n.t(S.turnip_pill_tripped), p.dangerSoft, p.danger, 0, 22, 11f, 999f));
            } else if (ls.hasHostFile) {
                String title = hi != null ? hi.displayName(catalog) : I18n.t(S.turnip_installed_custom);
                View pill = (hi != null && hi.isCustomLocal())
                    ? UiKit.pill(this, I18n.t(S.turnip_pill_local), p.accentSoft, p.accentText, 0, 22, 11f, 999f)
                    : UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.greenPill, p.greenPillText, 0, 22, 11f, 999f);
                card.info(title, formatHostDetailSub(hi, ls.hostSummary) + liveGpuLine, pill);
            } else if (hasSysVk) {
                if (!ls.sysBlockedErr.isEmpty()) {
                    card.info(I18n.t(S.turnip_status_sysvk_ready),
                        I18n.t(S.turnip_status_sysvk_tripped, ls.sysBlockedErr),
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

            if (finalHostUpd != null) {
                GpuCatalogLogic.GpuChannel ch = catalog.channel(finalHostUpd.targetChannelId);
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, finalHostUpd.targetChannelId);
                String sub = I18n.t(S.turnip_update_sub,
                    hi != null ? hi.version : "", chLbl, formatSize(finalHostUpd.targetAsset.size));
                if (finalHostUpd.installedYanked) sub += "\n" + formatYankNote(finalHostUpd.yankReason);
                card.row(I18n.t(S.turnip_update_available, finalHostUpd.latestVersion), sub,
                    UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText,
                        R.drawable.ic_download, 28, 12f, 999f),
                    () -> confirmDownloadHostRelease(ch, finalHostUpd.targetRelease, finalHostUpd.targetAsset));
            }

            card.nav(I18n.t(S.turnip_import_custom), I18n.t(S.turnip_import_custom_sub), this::openHostFilePicker);

            /* Preserved custom Host & System Vulkan crash circuit breaker resets */
            if (ls.hasHostFile && !ls.hostBlockedErr.isEmpty()) {
                card.nav(I18n.t(S.turnip_reset_breaker), I18n.t(S.turnip_reset_breaker_sub),
                    () -> resetHostBreakerAsync(false));
            }
            if (!ls.sysBlockedErr.isEmpty()) {
                card.nav(I18n.t(S.turnip_reset_sysvk_breaker), I18n.t(S.turnip_reset_sysvk_breaker_sub),
                    () -> resetHostBreakerAsync(true));
            }

            if (ls.hasHostFile) {
                card.action(I18n.t(S.turnip_rm_host), I18n.t(S.turnip_rm_host_sub), true, this::confirmRemoveHost);
            }

            String toggleLabel = (hostCatalogExpanded ? "\u25be " : "\u25b8 ")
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

        if (hostCatalogExpanded) {
            renderChannelBrowser(form, true, null, ls);
        }
    }

    private void resetHostBreakerAsync(boolean sysVk) {
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            if (sysVk) TurnipStore.resetHostSysVkBreaker(app);
            else TurnipStore.resetHostTurnipBreaker(app);
            WaylandServer.clearCachedGpuFlags();
            UpdateHubStore.refreshSnapshotAsync(app);
            return Boolean.TRUE;
        }, ok -> {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.turnip_breaker_reset_toast), Toast.LENGTH_SHORT).show();
        }, null);
    }

    private String formatHostDetailSub(TurnipStore.InstalledHostInfo hi, String fallbackSummary) {
        StringBuilder sb = new StringBuilder();
        if (hi != null) {
            sb.append(!hi.channel.isEmpty() ? hi.channel : TurnipLogic.familyShortName(hi.family));
            if (hi.minApi > 0) sb.append(" \u00b7 API ").append(hi.minApi).append('+');
            if (!fallbackSummary.isEmpty()) sb.append(" \u00b7 ").append(fallbackSummary);
            else if (hi.sha256.length() >= 8) sb.append(" \u00b7 SHA-256 ").append(hi.sha256.substring(0, 8));
        } else {
            sb.append(fallbackSummary);
        }
        return sb.toString();
    }

    private void renderChannelBrowser(FormBuilder form, boolean forHost,
                                      Instance guestTargetOrNull, LocalGpuState ls) {
        if (catalog == null || catalog.isRulesSeedOnly()) {
            renderCatalogMissingCard(form);
            return;
        }
        String famId = addFamilyChips(form, forHost);
        String target = forHost ? GpuCatalogLogic.TARGET_HOST : GpuCatalogLogic.TARGET_GUEST;
        /* For Guest, include host-only channels so they can be explicitly rendered as disabled. */
        List<GpuCatalogLogic.GpuChannel> channels = channelsForFamily(famId, target, !forHost);
        if (channels.isEmpty()) {
            form.card(6, card -> card.info(I18n.t(S.turnip_no_matching_releases), null));
            return;
        }

        TurnipStore.InstalledHostInfo installedHost = forHost ? ls.hostInfo : null;
        GuestGpuStore.InstalledPack installedGuest = null;
        if (!forHost) {
            installedGuest = ls.currentGuestPack;
            if (guestTargetOrNull != null) {
                InstanceGpuRowState r = ls.findRow(guestTargetOrNull.id);
                installedGuest = (r != null && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(r.guestMode))
                    ? r.pinnedPack : null;
            }
        }
        final GuestGpuStore.InstalledPack finalGuest = installedGuest;

        boolean zh = I18n.isChinese();
        int sdkInt = Build.VERSION.SDK_INT;
        List<GpuCatalogLogic.GpuChannel> hostOnlyChannels = new ArrayList<>();

        for (GpuCatalogLogic.GpuChannel ch : channels) {
            if (!forHost && !ch.supportsTarget(GpuCatalogLogic.TARGET_GUEST)) {
                hostOnlyChannels.add(ch);
                continue;
            }
            List<GpuCatalogLogic.ReleaseEntry> matched = new ArrayList<>();
            for (GpuCatalogLogic.ReleaseEntry r : catalog.releasesForChannel(ch.id)) {
                if (r != null && r.assetForTarget(target) != null) matched.add(r);
            }
            if (matched.isEmpty()) continue;

            addChannelMiniHeader(form, ch, zh, false);
            form.card(0, card -> {
                if (ch.isYanked()) {
                    card.info(I18n.t(S.turnip_badge_yanked), formatYankNote(ch.yankReason))
                        .lastRow().setTitleColor(p.danger);
                }
                for (int i = 0; i < matched.size(); i++) {
                    GpuCatalogLogic.ReleaseEntry rel = matched.get(i);
                    GpuCatalogLogic.ReleaseAsset asset = rel.assetForTarget(target);
                    if (asset == null) continue;
                    boolean apiBlocked = forHost && asset.minApi > 0 && asset.minApi > sdkInt;
                    boolean isUnified = asset == rel.unified;
                    boolean isInstalled = forHost
                        ? (installedHost != null && !installedHost.isCustomLocal()
                            && ((!installedHost.assetSha256.isEmpty() && installedHost.assetSha256.equals(asset.sha256))
                                || (ch.id.equals(installedHost.channel) && rel.tag.equals(installedHost.version))))
                        : (finalGuest != null && !finalGuest.isCustomLocal()
                            && ((!finalGuest.assetSha256.isEmpty() && finalGuest.assetSha256.equals(asset.sha256))
                                || (ch.id.equals(finalGuest.channel) && rel.tag.equals(finalGuest.version))));

                    StringBuilder sub = new StringBuilder();
                    if (i == 0 && !rel.isYanked() && !ch.isYanked()) sub.append(I18n.t(S.turnip_latest_prefix));
                    if (!rel.date.isEmpty()) sub.append(rel.date).append(" \u00b7 ");
                    sub.append(formatSize(asset.size));
                    if (forHost && asset.minApi > 0) sub.append(" \u00b7 API ").append(asset.minApi).append('+');
                    if (isUnified) sub.append(" \u00b7 ").append(I18n.t(S.turnip_badge_unified));
                    if (rel.isYanked()) sub.append('\n').append(formatYankNote(rel.yankReason));
                    if (apiBlocked) {
                        sub.append('\n').append(I18n.t(S.turnip_min_api_incompat,
                            apiToAndroidVersion(asset.minApi), asset.minApi, sdkInt));
                    }

                    View trailing;
                    if (apiBlocked) {
                        trailing = UiKit.pill(this,
                            I18n.t(S.turnip_min_api_android_ver, apiToAndroidVersion(asset.minApi)),
                            p.dangerSoft, p.danger, 0, 22, 10.5f, 999f);
                    } else if (isInstalled) {
                        trailing = UiKit.pill(this, I18n.t(S.turnip_pill_installed),
                            p.greenPill, p.greenPillText, 0, 24, 11.5f, 999f);
                    } else if (rel.isYanked()) {
                        trailing = UiKit.pill(this, I18n.t(S.turnip_badge_yanked),
                            p.dangerSoft, p.danger, 0, 22, 10.5f, 999f);
                    } else {
                        trailing = downloadIcon();
                    }

                    card.row(rel.tag, sub.toString(), trailing, () -> {
                        if (apiBlocked) {
                            Toast.makeText(this, I18n.t(S.turnip_min_api_incompat,
                                apiToAndroidVersion(asset.minApi), asset.minApi, sdkInt), Toast.LENGTH_LONG).show();
                        } else if (forHost) {
                            confirmDownloadHostRelease(ch, rel, asset);
                        } else {
                            confirmDownloadGuestRelease(ch, rel, asset, guestTargetOrNull);
                        }
                    });
                    if (apiBlocked) card.lastRow().setTitleColor(p.textTertiary);
                }
            });
        }

        /* Strictly disable Host-only channels (e.g. turnip/mrpurple) in Guest browser with clear explanation. */
        if (!forHost && !hostOnlyChannels.isEmpty()) {
            form.card(10, card -> {
                for (GpuCatalogLogic.GpuChannel ch : hostOnlyChannels) {
                    card.info(ch.displayName + " (" + ch.id + ")", I18n.t(S.turnip_channel_host_only_note),
                        UiKit.pill(this, I18n.t(S.turnip_badge_host_only),
                            p.surfaceMuted, p.textTertiary, 0, 22, 10.5f, 999f))
                        .lastRow().setTitleColor(p.textTertiary);
                }
            });
        }
    }

    private String formatYankNote(String reason) {
        return reason != null && !reason.isEmpty()
            ? I18n.t(S.turnip_channel_yanked_note, reason)
            : I18n.t(S.turnip_channel_yanked_generic);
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

    private void confirmDownloadHostRelease(GpuCatalogLogic.GpuChannel ch,
                                            GpuCatalogLogic.ReleaseEntry rel,
                                            GpuCatalogLogic.ReleaseAsset asset) {
        if (rel == null || asset == null) return;
        if (asset.minApi > 0 && asset.minApi > Build.VERSION.SDK_INT) {
            Toast.makeText(this, I18n.t(S.turnip_min_api_incompat,
                apiToAndroidVersion(asset.minApi), asset.minApi, Build.VERSION.SDK_INT), Toast.LENGTH_LONG).show();
            return;
        }
        String chDisp = GpuCatalogLogic.channelDisplayName(catalog, ch != null ? ch.id : rel.channel);
        boolean[] dangerOut = { false };
        String msg = buildReleaseConfirmMessage(ch, rel, asset, I18n.t(S.turnip_side_host), null,
            I18n.t(S.turnip_dl_disclaimer_host, "Era-Nova/oronix-gpu"), dangerOut);

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_dl_title), msg,
            I18n.t(S.turnip_dl_btn), dangerOut[0], () -> {
                Context app = getApplicationContext();
                AtomicInteger hs = new AtomicInteger(HOST_IDLE);
                AtomicReference<String> lg = new AtomicReference<>("");
                runOp(I18n.t(S.turnip_op_dl_host), true, (cancel, progress) -> {
                    try {
                        File zip = TurnipRepo.downloadVerifiedPack(
                            app, asset.url, asset.sha256, asset.size, asset.name, null, cancel,
                            scaledRepoProgress(progress, 0, 88, ""));
                        try {
                            progress.onStage(I18n.t(S.turnip_stage_extract), 92);
                            TurnipStore.installHostFromSpecV1Zip(app, zip, rel);
                        } finally {
                            zip.delete();
                        }
                        hs.set(evaluateAndMaybeRestartWayland(app, progress));
                        lg.set(WaylandServer.gpuStatusLabel(app));
                        progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> onHostDriverChanged(hs.get(), lg.get(), I18n.t(S.turnip_installed_toast, rel.tag, chDisp)));
            });
    }

    private String buildReleaseConfirmMessage(GpuCatalogLogic.GpuChannel ch,
                                              GpuCatalogLogic.ReleaseEntry rel,
                                              GpuCatalogLogic.ReleaseAsset asset,
                                              String targetLbl, Instance instOrNull,
                                              String footerDisclaimer, boolean[] dangerOut) {
        boolean zh = I18n.isChinese();
        String chId = ch != null ? ch.id : rel.channel;
        String chDisp = GpuCatalogLogic.channelDisplayName(catalog, chId);
        String desc = ch != null ? ch.description(zh) : "";

        StringBuilder msg = new StringBuilder();
        boolean danger = false;
        if (deviceMatch.isExplicitlyUnsupported()) {
            String r = deviceMatch.reason(zh);
            if (!r.isEmpty()) msg.append(r).append("\n\n");
            danger = true;
        }
        if ((ch != null && ch.isYanked()) || rel.isYanked()) {
            String yr = !rel.yankReason.isEmpty() ? rel.yankReason : (ch != null ? ch.yankReason : "");
            msg.append(formatYankNote(yr)).append("\n\n");
            danger = true;
        }
        dangerOut[0] = danger;
        msg.append(I18n.t(S.turnip_dl_target, targetLbl)).append('\n')
            .append(I18n.t(S.turnip_dl_version, rel.date.isEmpty() ? rel.tag : I18n.t(S.turnip_tag_date, rel.tag, rel.date))).append('\n')
            .append(I18n.t(S.turnip_dl_variant, chDisp, desc.isEmpty() ? chId : desc)).append('\n')
            .append(I18n.t(S.turnip_dl_file, asset.name, formatSize(asset.size))).append('\n');
        if (asset.sha256.length() >= 12) msg.append("SHA-256: ").append(asset.sha256.substring(0, 12)).append("\u2026\n");
        appendMirrorLine(msg, instOrNull);
        msg.append('\n').append(footerDisclaimer);
        return msg.toString();
    }

    private void confirmRemoveHost() {
        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_confirm_rm_host_title),
            I18n.t(S.turnip_confirm_rm_host_msg), I18n.t(S.common_remove), true, () -> {
                Context app = getApplicationContext();
                runOp(I18n.t(S.turnip_op_rm), false, (cancel, progress) -> {
                    progress.onStage(I18n.t(S.turnip_stage_rm), 50);
                    TurnipStore.removeHostTurnip(app);
                    WaylandServer.clearCachedGpuFlags();
                    UpdateHubStore.refreshSnapshotAsync(app);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    if (WaylandServer.isRunning()) {
                        promptRestartWayland(I18n.t(S.turnip_removed_host_title), I18n.t(S.turnip_removed_host_msg));
                    } else {
                        Toast.makeText(this, I18n.t(S.turnip_removed_host_toast), Toast.LENGTH_SHORT).show();
                    }
                });
            });
    }

    /* ======================== SECTION 5: GUEST GPU DRIVERS (/run/oronix/gpu) ======================== */

    private void renderGuestSection(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        /* 5a. Focused instance quick control card (when opened from a specific instance) */
        if (focusedInst != null) {
            InstanceGpuRowState row = ls.findRow(focusedInst.id);
            renderFocusedInstanceCard(form, focusedInst, row, ls);
        }

        /* 5b. Global Default Guest Driver card */
        GuestGpuStore.InstalledPack curPack = ls.currentGuestPack;
        GpuCatalogLogic.ChannelUpdateResult guestUpd = null;
        if (catalog != null && !catalog.isRulesSeedOnly() && curPack != null
                && !curPack.isCustomLocal() && !curPack.channel.isEmpty()) {
            GpuCatalogLogic.ChannelUpdateResult res = GpuCatalogLogic.findChannelUpdate(
                catalog, curPack.channel, curPack.version, curPack.assetSha256,
                GpuCatalogLogic.TARGET_GUEST, Build.VERSION.SDK_INT, ls.hostVersionCode);
            if (res.updateAvailable && res.targetRelease != null && res.targetAsset != null) {
                guestUpd = res;
            }
        }
        final GpuCatalogLogic.ChannelUpdateResult finalGuestUpd = guestUpd;

        form.section(I18n.t(S.turnip_sec_guest_global_default), card -> {
            if (curPack != null) {
                View pill = curPack.isCustomLocal()
                    ? UiKit.pill(this, I18n.t(S.turnip_pill_local), p.accentSoft, p.accentText, 0, 22, 11f, 999f)
                    : UiKit.pill(this, I18n.t(S.turnip_pill_active), p.greenPill, p.greenPillText, 0, 22, 11f, 999f);
                card.info(curPack.displayName(catalog), formatGuestPackSub(curPack), pill);
            } else if (ls.legacyGlobalGuest != null) {
                card.info(ls.legacyGlobalGuest.displayName(catalog),
                    I18n.t(S.turnip_guest_legacy_local) + " \u00b7 " + I18n.t(S.turnip_guest_packs_empty_sub),
                    UiKit.pill(this, I18n.t(S.turnip_pill_installed), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            } else {
                card.info(I18n.t(S.turnip_not_configured), I18n.t(S.turnip_guest_global_unset_sub),
                    UiKit.pill(this, I18n.t(S.turnip_pill_not_set), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f));
            }

            if (finalGuestUpd != null) {
                GpuCatalogLogic.GpuChannel ch = catalog.channel(finalGuestUpd.targetChannelId);
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, finalGuestUpd.targetChannelId);
                String sub = I18n.t(S.turnip_update_sub,
                    curPack.version, chLbl, formatSize(finalGuestUpd.targetAsset.size));
                if (finalGuestUpd.installedYanked) sub += "\n" + formatYankNote(finalGuestUpd.yankReason);
                card.row(I18n.t(S.turnip_update_available, finalGuestUpd.latestVersion), sub,
                    UiKit.pill(this, I18n.t(S.common_update), p.accentSoft, p.accentText,
                        R.drawable.ic_download, 28, 12f, 999f),
                    () -> confirmDownloadGuestRelease(ch, finalGuestUpd.targetRelease, finalGuestUpd.targetAsset, null));
            }

            /* Local Guest Import (ZERO Nix!) */
            String impTitle = focusedInst != null
                ? I18n.t(S.turnip_import_guest_inst, focusedInst.name)
                : I18n.t(S.turnip_import_guest_global);
            card.nav(impTitle, I18n.t(S.turnip_import_guest_v2_sub),
                () -> openGuestFilePicker(focusedInst != null ? focusedInst.id : null));

            if (curPack != null) {
                card.action(I18n.t(S.turnip_clear_global_default), I18n.t(S.turnip_clear_global_default_sub),
                    true, this::confirmClearGlobalDefault);
            }

            String gToggleLabel = (guestCatalogExpanded ? "\u25be " : "\u25b8 ")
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

        /* 5c. Collapsible Catalog v2 Guest Channels & Releases Browser */
        if (guestCatalogExpanded) {
            renderChannelBrowser(form, false, focusedInst, ls);
        }

        /* 5d. Installed Packs Management (/run/oronix/gpu/packs/) */
        renderInstalledPacksSection(form, focusedInst, ls);

        /* 5e. Per-Instance Guest Mode Control (global view lists all instances) */
        if (focusedInst == null && !ls.instanceRows.isEmpty()) {
            renderAllInstancesGuestSection(form, ls);
        }
    }

    private void renderFocusedInstanceCard(FormBuilder form, Instance inst,
                                           InstanceGpuRowState row, LocalGpuState ls) {
        String customIcd = row != null ? row.customIcd
            : (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(this)).trim();
        String mode = row != null ? row.guestMode
            : GuestConfigLogic.normalizeGuestGpuMode(inst.guestGpuMode, inst.effectiveBaseProfile());
        GuestGpuStore.InstalledPack activePack = row != null ? row.resolvedPack : null;
        boolean wsiMissing = row != null && row.hasNix && row.wsiCheck != null && !row.wsiCheck.ready;

        form.section(I18n.t(S.turnip_sec_guest_driver_inst, inst.name), card -> {
            if (!customIcd.isEmpty()) {
                card.info(I18n.t(S.turnip_guest_custom_icd_title),
                    I18n.t(S.turnip_guest_custom_icd_sub, customIcd),
                    UiKit.pill(this, I18n.t(S.turnip_pill_custom_icd), p.accentSoft, p.accentText, 0, 22, 11f, 999f));
            } else {
                String statusTitle;
                String statusSub;
                View pill;
                if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
                    statusTitle = I18n.t(S.turnip_mode_mesa_short);
                    statusSub = I18n.t(S.turnip_guest_inst_status_mesa);
                    pill = UiKit.pill(this, I18n.t(S.turnip_pill_mesa), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
                } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
                    if (row != null && row.pinnedPack != null) {
                        statusTitle = row.pinnedPack.displayName(catalog);
                        statusSub = formatGuestPackSub(row.pinnedPack);
                        pill = UiKit.pill(this, I18n.t(S.turnip_pill_pinned), p.accentSoft, p.accentText, 0, 22, 11f, 999f);
                    } else if (row != null && row.legacyGuest != null) {
                        statusTitle = row.legacyGuest.displayName(catalog);
                        statusSub = I18n.t(S.turnip_guest_legacy_local);
                        pill = UiKit.pill(this, I18n.t(S.turnip_pill_pinned), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
                    } else {
                        statusTitle = I18n.t(S.turnip_not_configured);
                        statusSub = I18n.t(S.turnip_using_mesa);
                        pill = UiKit.pill(this, I18n.t(S.turnip_pill_not_set), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
                    }
                } else if (activePack != null) {
                    statusTitle = activePack.displayName(catalog);
                    statusSub = I18n.t(S.turnip_guest_inst_status_default_active);
                    pill = UiKit.pill(this, I18n.t(S.turnip_pill_follows_default), p.greenPill, p.greenPillText, 0, 22, 11f, 999f);
                } else if (row != null && row.legacyGuest != null) {
                    statusTitle = row.legacyGuest.displayName(catalog);
                    statusSub = I18n.t(S.turnip_guest_legacy_local);
                    pill = UiKit.pill(this, I18n.t(S.turnip_pill_follows_default), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
                } else {
                    statusTitle = I18n.t(S.turnip_mode_mesa_short);
                    statusSub = I18n.t(S.turnip_guest_inst_status_default_unset);
                    pill = UiKit.pill(this, I18n.t(S.turnip_pill_follows_default), p.surfaceMuted, p.textSecondary, 0, 22, 11f, 999f);
                }
                if (row != null && row.hasNix) {
                    statusSub += " \u00b7 " + (wsiMissing
                        ? I18n.t(S.turnip_wsi_missing_short, row.wsiCheck.missingLibs.size())
                        : I18n.t(S.turnip_wsi_ready_pill));
                }
                card.info(statusTitle, statusSub, pill);

                card.nav(I18n.t(S.turnip_guest_mode_title),
                    guestModeSubtitle(mode, row, ls.currentGuestPack),
                    guestModeShortLabel(mode),
                    () -> showInstantInstanceModeDialog(inst, row, ls));
            }
        });
    }

    private void renderInstalledPacksSection(FormBuilder form, Instance focusedInst, LocalGpuState ls) {
        List<GuestGpuStore.InstalledPack> packs = ls.installedPacks;
        String currentId = ls.currentGuestPack != null ? ls.currentGuestPack.packId : "";
        Map<String, List<String>> pinnedBy = new LinkedHashMap<>();
        for (Instance inst : ls.allInstances) {
            if (inst == null || inst.guestGpuPackId == null) continue;
            String pid = inst.guestGpuPackId.trim();
            if (GpuCatalogLogic.isValidPackId(pid)) {
                pinnedBy.computeIfAbsent(pid, k -> new ArrayList<>()).add(inst.name);
            }
        }
        int unusedCount = 0;
        for (GuestGpuStore.InstalledPack pk : packs) {
            if (!pk.packId.equals(currentId) && !pinnedBy.containsKey(pk.packId)) {
                unusedCount++;
            }
        }
        final int finalUnusedCount = unusedCount;

        form.section(I18n.t(S.turnip_sec_guest_packs), card -> {
            if (packs.isEmpty()) {
                card.info(I18n.t(S.turnip_guest_packs_empty), I18n.t(S.turnip_guest_packs_empty_sub));
                return;
            }
            for (GuestGpuStore.InstalledPack pk : packs) {
                boolean isCurrent = pk.packId.equals(currentId);
                List<String> pinNames = pinnedBy.get(pk.packId);
                boolean isPinned = pinNames != null && !pinNames.isEmpty();

                StringBuilder sub = new StringBuilder(formatGuestPackSub(pk));
                if (isPinned) {
                    sub.append('\n').append(I18n.t(S.turnip_guest_inst_pinned, String.join(", ", pinNames)));
                }

                LinearLayout trail = new LinearLayout(this);
                trail.setOrientation(LinearLayout.HORIZONTAL);
                trail.setGravity(Gravity.CENTER_VERTICAL);
                if (isCurrent) {
                    trail.addView(UiKit.pill(this, I18n.t(S.turnip_guest_pack_current_pill),
                        p.greenPill, p.greenPillText, 0, 22, 10.5f, 999f));
                } else if (isPinned) {
                    trail.addView(UiKit.pill(this, I18n.t(S.turnip_pill_pinned),
                        p.accentSoft, p.accentText, 0, 22, 10.5f, 999f));
                }
                trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));

                card.row(pk.displayName(catalog), sub.toString(), trail,
                    () -> showInstalledPackActionsDialog(pk, isCurrent, isPinned, focusedInst, ls));
            }
            if (finalUnusedCount > 0) {
                card.action(I18n.t(S.turnip_guest_pack_gc_btn),
                    I18n.t(S.turnip_guest_pack_gc_sub, finalUnusedCount), false,
                    () -> runGcUnusedPacks(ls.allInstances));
            }
        });
    }

    private void showInstalledPackActionsDialog(GuestGpuStore.InstalledPack pack,
                                                boolean isCurrent,
                                                boolean isPinned,
                                                Instance focusedInst,
                                                LocalGpuState ls) {
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, pack.displayName(catalog));
        if (!isCurrent) {
            sb.addOption("default",
                I18n.t(S.turnip_guest_pack_switch_default),
                I18n.t(S.turnip_guest_pack_switch_default_sub));
        }
        if (focusedInst != null) {
            sb.addOption("pin_focused",
                I18n.t(S.turnip_guest_pack_pin_inst, focusedInst.name),
                pack.packId);
        }
        if (!isCurrent && !isPinned) {
            sb.addOption("delete", I18n.t(S.turnip_guest_pack_delete), pack.packId);
        } else {
            sb.addOption("in_use", I18n.t(S.turnip_guest_pack_in_use), pack.packId);
        }
        sb.onSelect(opt -> {
            if ("default".equals(opt.key)) {
                switchGlobalCurrentPackInstant(pack);
            } else if ("pin_focused".equals(opt.key) && focusedInst != null) {
                applyInstantInstanceGuestMode(focusedInst, GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                    pack.packId, pack.displayName(catalog));
            } else if ("delete".equals(opt.key)) {
                deleteUnusedPackInstant(pack, ls.allInstances);
            } else if ("in_use".equals(opt.key)) {
                Toast.makeText(this, I18n.t(S.turnip_guest_pack_in_use), Toast.LENGTH_SHORT).show();
            }
        }).show();
    }

    private void switchGlobalCurrentPackInstant(GuestGpuStore.InstalledPack pack) {
        if (opRunning || pack == null) return;
        opRunning = true;
        Context app = getApplicationContext();
        String label = pack.displayName(catalog);
        AsyncActionRunner.runAsync(this, () -> {
            GuestGpuStore.setGlobalCurrentPack(app, pack.packId);
            UpdateHubStore.refreshSnapshotAsync(app);
            return Boolean.TRUE;
        }, ok -> {
            opRunning = false;
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.turnip_guest_pack_switched_toast, label), Toast.LENGTH_SHORT).show();
        }, err -> {
            opRunning = false;
            refreshLocalStateAsync();
            AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
        });
    }

    private void deleteUnusedPackInstant(GuestGpuStore.InstalledPack pack, List<Instance> allInstances) {
        if (opRunning || pack == null) return;
        opRunning = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            List<Instance> freshInstances = InstanceStore.list(app);
            boolean removed = GuestGpuStore.removePackIfUnused(app, pack.packId, freshInstances);
            UpdateHubStore.refreshSnapshotAsync(app);
            return removed;
        }, removed -> {
            opRunning = false;
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, Boolean.TRUE.equals(removed)
                ? I18n.t(S.turnip_guest_pack_gc_done_one, 1)
                : I18n.t(S.turnip_guest_pack_in_use), Toast.LENGTH_SHORT).show();
        }, err -> {
            opRunning = false;
            refreshLocalStateAsync();
            AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
        });
    }

    private void runGcUnusedPacks(List<Instance> allInstances) {
        if (opRunning) return;
        opRunning = true;
        Context app = getApplicationContext();
        AsyncActionRunner.runAsync(this, () -> {
            List<Instance> freshInstances = InstanceStore.list(app);
            int removed = GuestGpuStore.gcUnusedPacks(app, freshInstances);
            UpdateHubStore.refreshSnapshotAsync(app);
            return removed;
        }, removed -> {
            opRunning = false;
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            int n = removed != null ? removed.intValue() : 0;
            String msg = n > 0
                ? I18n.p(S.turnip_guest_pack_gc_done_one, S.turnip_guest_pack_gc_done_other, n, n)
                : I18n.t(S.turnip_guest_pack_gc_none);
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        }, err -> {
            opRunning = false;
            refreshLocalStateAsync();
            AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
        });
    }

    private void renderAllInstancesGuestSection(FormBuilder form, LocalGpuState ls) {
        String globalDisp = ls.currentGuestPack != null
            ? ls.currentGuestPack.displayName(catalog)
            : (ls.legacyGlobalGuest != null
                ? ls.legacyGlobalGuest.displayName(catalog)
                : I18n.t(S.turnip_mode_mesa_short));

        int amberBg = p.dark ? 0xFF3B2A12 : 0xFFFEF3C7;
        int amberFg = p.dark ? 0xFFFBBF24 : 0xFFB45309;

        form.section(I18n.t(S.turnip_sec_guest_instances), card -> {
            for (InstanceGpuRowState row : ls.instanceRows) {
                Instance item = row.inst;
                String sub;
                if (!row.customIcd.isEmpty()) {
                    sub = I18n.t(S.inst_set_turnip_custom_icd, row.customIcd);
                } else if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(row.guestMode)) {
                    sub = I18n.t(S.turnip_mode_mesa_short);
                } else if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(row.guestMode)) {
                    String pDisp = row.pinnedPack != null
                        ? row.pinnedPack.displayName(catalog)
                        : (row.legacyGuest != null
                            ? row.legacyGuest.displayName(catalog)
                            : I18n.t(S.turnip_mode_mesa_short));
                    sub = I18n.t(S.turnip_guest_inst_pinned, pDisp);
                } else {
                    sub = I18n.t(S.turnip_guest_inst_follows_default, globalDisp);
                }

                boolean missingWsi = row.hasNix && row.wsiCheck != null && !row.wsiCheck.ready;
                if (missingWsi) {
                    sub += "\n" + I18n.t(S.turnip_wsi_missing_short, row.wsiCheck.missingLibs.size());
                }

                LinearLayout trail = new LinearLayout(this);
                trail.setOrientation(LinearLayout.HORIZONTAL);
                trail.setGravity(Gravity.CENTER_VERTICAL);
                if (row.hasNix) {
                    if (missingWsi) {
                        LinearLayout wsiPill = UiKit.pill(this, I18n.t(S.turnip_wsi_missing_pill),
                            amberBg, amberFg, 0, 22, 10.5f, 999f);
                        wsiPill.setOnClickListener(v -> runUpdateManagedBases(Collections.singletonList(item)));
                        trail.addView(wsiPill);
                    } else {
                        trail.addView(UiKit.pill(this, I18n.t(S.turnip_wsi_ready_pill),
                            p.greenPill, p.greenPillText, 0, 22, 10.5f, 999f));
                    }
                }
                trail.addView(UiKit.chevron(this, p), UiKit.lpWrap(this, 6, 0, 0, 0));

                card.row(item.name, sub, trail, () -> {
                    if (!row.customIcd.isEmpty()) {
                        startActivity(TurnipActivity.intent(this, false, item.id));
                    } else {
                        showInstantInstanceModeDialog(item, row, ls);
                    }
                });
            }
        });
    }

    private void showInstantInstanceModeDialog(Instance inst, InstanceGpuRowState row, LocalGpuState ls) {
        String curMode = row != null ? row.guestMode
            : GuestConfigLogic.normalizeGuestGpuMode(inst.guestGpuMode, inst.effectiveBaseProfile());
        String defaultSub = ls.currentGuestPack != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set, ls.currentGuestPack.displayName(catalog))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
        String pinnedSub;
        if (row != null && row.pinnedPack != null) {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, row.pinnedPack.displayName(catalog));
        } else if (row != null && row.legacyGuest != null
                && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(curMode)) {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_legacy, row.legacyGuest.displayName(catalog));
        } else {
            pinnedSub = I18n.t(S.turnip_inst_mode_picker_sub_pinned_pick);
        }

        SelectionDialog.Builder sb = SelectionDialog.builder(this, p,
                I18n.t(S.turnip_inst_mode_picker_title) + " \u00b7 " + inst.name)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT,
                I18n.t(S.turnip_mode_default_short), defaultSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                I18n.t(S.turnip_mode_pinned_short), pinnedSub)
            .addOption(GuestConfigLogic.GUEST_GPU_MODE_MESA,
                I18n.t(S.turnip_mode_mesa_short), I18n.t(S.turnip_mode_mesa_opt_sub))
            .selectedKey(curMode);

        sb.onSelect(opt -> {
            String chosen = opt.key;
            if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(chosen)) {
                showPinPackPickerForInstance(inst, ls);
                return;
            }
            if (curMode.equals(chosen)) return;
            applyInstantInstanceGuestMode(inst, chosen, "", guestModeShortLabel(chosen));
        }).show();
    }

    private void showPinPackPickerForInstance(Instance inst, LocalGpuState ls) {
        List<GuestGpuStore.InstalledPack> packs = ls.installedPacks;
        if (packs.isEmpty()) {
            UiKit.styledConfirmDialog(this, p,
                I18n.t(S.turnip_guest_pack_pin_pick_title),
                I18n.t(S.turnip_guest_pack_pin_none_msg),
                I18n.t(S.common_ok), false, () -> {
                    guestCatalogExpanded = true;
                    render();
                });
            return;
        }
        String currentGlobalId = ls.currentGuestPack != null ? ls.currentGuestPack.packId : "";
        String curPinId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
        SelectionDialog.Builder sb = SelectionDialog.builder(this, p, I18n.t(S.turnip_guest_pack_pin_pick_title));
        for (GuestGpuStore.InstalledPack pk : packs) {
            String sub = formatGuestPackSub(pk);
            if (pk.packId.equals(currentGlobalId)) {
                sub = I18n.t(S.turnip_guest_pack_current_pill) + " \u00b7 " + sub;
            }
            sb.addOption(pk.packId, pk.displayName(catalog), sub);
        }
        if (!curPinId.isEmpty()) sb.selectedKey(curPinId);
        sb.onSelect(opt -> {
            for (GuestGpuStore.InstalledPack pk : packs) {
                if (pk.packId.equals(opt.key)) {
                    applyInstantInstanceGuestMode(inst, GuestConfigLogic.GUEST_GPU_MODE_PINNED,
                        pk.packId, pk.displayName(catalog));
                    break;
                }
            }
        }).show();
    }

    private void applyInstantInstanceGuestMode(Instance inst, String mode, String packId, String displayLabel) {
        if (opRunning || inst == null) return;
        opRunning = true;
        Context app = getApplicationContext();
        String instId = inst.id;
        String instName = inst.name;
        AsyncActionRunner.runAsync(this, () -> {
            Instance cur = InstanceStore.find(app, instId);
            if (cur == null) throw new IOException(I18n.t(S.common_instance_not_found));
            cur.guestGpuMode = mode;
            cur.guestGpuPackId = (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode) && packId != null)
                ? packId.trim() : "";
            InstanceStore.save(app, cur);
            GuestFsSync.syncRuntimeConfig(app, cur);
            UpdateHubStore.refreshSnapshotAsync(app);
            return Boolean.TRUE;
        }, ok -> {
            opRunning = false;
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            String msg = GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)
                ? I18n.t(S.turnip_guest_pack_pinned_toast, displayLabel, instName)
                : I18n.t(S.turnip_inst_mode_instant_toast, displayLabel);
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        }, err -> {
            opRunning = false;
            refreshLocalStateAsync();
            AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
        });
    }

    private void confirmDownloadGuestRelease(GpuCatalogLogic.GpuChannel ch,
                                             GpuCatalogLogic.ReleaseEntry rel,
                                             GpuCatalogLogic.ReleaseAsset asset,
                                             Instance targetInstOrNull) {
        if (rel == null || asset == null) return;
        String chDisp = GpuCatalogLogic.channelDisplayName(catalog, ch != null ? ch.id : rel.channel);
        String targetLbl = targetInstOrNull != null
            ? I18n.t(S.turnip_target_pinned_inst, targetInstOrNull.name)
            : I18n.t(S.turnip_target_global_default);
        boolean[] dangerOut = { false };
        String msg = buildReleaseConfirmMessage(ch, rel, asset, targetLbl, targetInstOrNull,
            I18n.t(S.turnip_onetap_dlg_guest_v2_sub), dangerOut);

        UiKit.styledConfirmDialog(this, p, I18n.t(S.turnip_flake_confirm_title), msg,
            I18n.t(S.turnip_dl_btn), dangerOut[0], () -> {
                Context app = getApplicationContext();
                boolean setGlobal = targetInstOrNull == null;
                String pinInstId = targetInstOrNull != null ? targetInstOrNull.id : null;
                String targetShort = targetInstOrNull != null
                    ? targetInstOrNull.name : I18n.t(S.turnip_guest_global_default_label);
                runOp(I18n.t(S.turnip_op_flake_install), true, (cancel, progress) -> {
                    try {
                        File zip = TurnipRepo.downloadVerifiedPack(
                            app, asset.url, asset.sha256, asset.size, asset.name, null, cancel,
                            scaledRepoProgress(progress, 0, 88, ""));
                        try {
                            progress.onStage(I18n.t(S.turnip_stage_verify_save), 92);
                            GuestGpuStore.installFromSpecV1Zip(app, zip, rel, setGlobal, pinInstId);
                        } finally {
                            zip.delete();
                        }
                        progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    } finally {
                        UpdateHubStore.refreshSnapshotAsync(app);
                    }
                }, () -> {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    Toast.makeText(this,
                        I18n.t(S.turnip_guest_installed_toast_target, targetShort, chDisp + " \u00b7 " + rel.tag),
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
                    GuestGpuStore.clearGlobalCurrentPack(app);
                    UpdateHubStore.refreshSnapshotAsync(app);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                }, () -> {
                    setResult(RESULT_OK);
                    refreshLocalStateAsync();
                    Toast.makeText(this, I18n.t(S.turnip_cleared_global_toast), Toast.LENGTH_SHORT).show();
                });
            });
    }

    /* ======================== LOCAL IMPORTS WITH 1-TAP ABI REDIRECT ======================== */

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
        pendingGuestImportInstId = (targetInstIdOrNull != null && !targetInstIdOrNull.isEmpty())
            ? targetInstIdOrNull : null;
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
            importLocalFromUri(data.getData(), true, null);
        } else if (req == REQ_PICK_GUEST_FILE) {
            String targetInstId = pendingGuestImportInstId;
            pendingGuestImportInstId = null;
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            importLocalFromUri(data.getData(), false, targetInstId);
        }
    }

    private void importLocalFromUri(Uri uri, boolean asHost, String guestPinInstIdOrNull) {
        if (opRunning || !isAlive()) return;
        Context app = getApplicationContext();
        synchronized (importTempLock) {
            if (activityDestroyed) return;
            importWorkerInFlight = true;
        }
        opRunning = true;

        AtomicReference<File> stagedRef = new AtomicReference<>();
        AtomicReference<String> nameRef = new AtomicReference<>("");
        AtomicBoolean keepTempForRedirect = new AtomicBoolean(false);
        AtomicInteger hostState = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> liveGpu = new AtomicReference<>("");
        final Instance patchelfHelper = resolvePatchelfHelper(app, guestPinInstIdOrNull);

        AsyncActionRunner.runWithProgress(this, p,
            I18n.t(asHost ? S.turnip_op_imp_host : S.turnip_op_imp_guest_v2),
            I18n.t(S.turnip_stage_verify_save), true, I18n.t(S.turnip_op_failed),
            (cancel, progress) -> {
                File tmp = null;
                try {
                    String displayName = queryUriDisplayName(app, uri);
                    nameRef.set(displayName);
                    tmp = stageUriToTempFile(app, uri, cancel);
                    stagedRef.set(tmp);
                    File staleTmp = null;
                    synchronized (importTempLock) {
                        if (activityDestroyed) throw new HttpClient.CancelledException();
                        if (pendingImportTmp != null && pendingImportTmp != tmp) {
                            staleTmp = pendingImportTmp;
                        }
                        pendingImportTmp = tmp;
                    }
                    if (staleTmp != null) staleTmp.delete();
                    progress.onStage(I18n.t(S.turnip_stage_extract), 45);
                    installStagedLocalFile(app, tmp, displayName, asHost, guestPinInstIdOrNull,
                        patchelfHelper, progress, hostState, liveGpu);
                    progress.onStage(I18n.t(S.turnip_stage_done), 100);
                    return Boolean.TRUE;
                } catch (GuestGpuStore.WrongAbiException wae) {
                    boolean canRedirect = (asHost && wae.detectedAbi == Elf64InspectLogic.AbiKind.GUEST_GLIBC)
                        || (!asHost && wae.detectedAbi == Elf64InspectLogic.AbiKind.HOST_BIONIC);
                    if (canRedirect && tmp != null && tmp.isFile()) keepTempForRedirect.set(true);
                    throw wae;
                } finally {
                    boolean deleteNow;
                    synchronized (importTempLock) {
                        importWorkerInFlight = false;
                        deleteNow = !keepTempForRedirect.get() || activityDestroyed;
                        if (deleteNow && tmp != null && pendingImportTmp == tmp) pendingImportTmp = null;
                    }
                    if (deleteNow && tmp != null) tmp.delete();
                }
            },
            ok -> {
                opRunning = false;
                onLocalImportSuccess(asHost, guestPinInstIdOrNull, hostState.get(), liveGpu.get());
            },
            () -> {
                opRunning = false;
                deleteImportTmp(stagedRef.get());
                Toast.makeText(this, I18n.t(S.turnip_op_cancelled), Toast.LENGTH_SHORT).show();
            },
            err -> {
                opRunning = false;
                File tmp = stagedRef.get();
                if (err instanceof GuestGpuStore.WrongAbiException && keepTempForRedirect.get()
                        && tmp != null && tmp.isFile() && isAlive()) {
                    showAbiRedirectDialog(tmp, nameRef.get(), asHost);
                    return;
                }
                deleteImportTmp(tmp);
                AsyncActionRunner.showError(this, p, I18n.t(S.turnip_op_failed), err);
            });
    }

    private void showAbiRedirectDialog(File tmpFile, String displayName, boolean failedAsHost) {
        if (!isAlive() || tmpFile == null || !tmpFile.isFile()) {
            deleteImportTmp(tmpFile);
            return;
        }
        String title = I18n.t(failedAsHost
            ? S.turnip_abi_redirect_host_to_guest_title : S.turnip_abi_redirect_guest_to_host_title);
        String msg = I18n.t(failedAsHost
            ? S.turnip_abi_redirect_host_to_guest_msg : S.turnip_abi_redirect_guest_to_host_msg);
        String btn = I18n.t(failedAsHost
            ? S.turnip_abi_redirect_host_to_guest_btn : S.turnip_abi_redirect_guest_to_host_btn);

        TextView msgTv = UiKit.text(this, msg, 14f, p.textSecondary, UiKit.SANS);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setPadding(dp(2), 0, dp(2), 0);

        AtomicBoolean handedOff = new AtomicBoolean(false);
        UiKit.StyledDialog sd = UiKit.styledDialog(this, p, title, msgTv);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, btn, () -> {
            handedOff.set(true);
            sd.dismiss();
            runRedirectedLocalImport(tmpFile, displayName, !failedAsHost, failedAsHost ? instanceId : null);
        });
        sd.dialog.setOnDismissListener(d -> {
            if (activeRedirectDialog == sd) activeRedirectDialog = null;
            main.post(() -> { if (!handedOff.get()) deleteImportTmp(tmpFile); });
        });
        sd.show();
        if (!sd.isShowing()) deleteImportTmp(tmpFile);
        else activeRedirectDialog = sd;
    }

    private void runRedirectedLocalImport(File tmpFile, String displayName,
                                          boolean asHost, String guestPinInstIdOrNull) {
        if (opRunning || !isAlive() || tmpFile == null || !tmpFile.isFile()) {
            deleteImportTmp(tmpFile);
            return;
        }
        synchronized (importTempLock) {
            if (activityDestroyed) {
                if (pendingImportTmp == tmpFile) pendingImportTmp = null;
                tmpFile.delete();
                return;
            }
            importWorkerInFlight = true;
        }
        Context app = getApplicationContext();
        AtomicInteger hostState = new AtomicInteger(HOST_IDLE);
        AtomicReference<String> liveGpu = new AtomicReference<>("");
        final Instance patchelfHelper = resolvePatchelfHelper(app, guestPinInstIdOrNull);

        runOp(I18n.t(asHost ? S.turnip_op_imp_host : S.turnip_op_imp_guest_v2), true, (cancel, progress) -> {
            try {
                progress.onStage(I18n.t(S.turnip_stage_verify_save), 45);
                installStagedLocalFile(app, tmpFile, displayName, asHost, guestPinInstIdOrNull,
                    patchelfHelper, progress, hostState, liveGpu);
                progress.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                synchronized (importTempLock) {
                    importWorkerInFlight = false;
                    if (pendingImportTmp == tmpFile) pendingImportTmp = null;
                }
                tmpFile.delete();
            }
        }, () -> onLocalImportSuccess(asHost, guestPinInstIdOrNull, hostState.get(), liveGpu.get()));
    }

    private Instance resolvePatchelfHelper(Context app, String guestPinInstIdOrNull) {
        if (guestPinInstIdOrNull != null && !guestPinInstIdOrNull.isEmpty()) {
            Instance pinned = InstanceStore.find(app, guestPinInstIdOrNull);
            if (pinned != null) return pinned;
        }
        return localState.patchelfHelperInst;
    }

    private static void installStagedLocalFile(Context app, File file, String displayName,
                                               boolean asHost, String guestPinInstIdOrNull,
                                               Instance patchelfHelper,
                                               InstanceProvisioner.InstallListener progress,
                                               AtomicInteger hostStateOut,
                                               AtomicReference<String> liveGpuOut) throws IOException {
        if (asHost) {
            try (InputStream in = new FileInputStream(file)) {
                TurnipStore.importHostTurnipStream(app, in, displayName);
            }
            WaylandServer.clearCachedGpuFlags();
            hostStateOut.set(evaluateAndMaybeRestartWayland(app, progress));
            liveGpuOut.set(WaylandServer.gpuStatusLabel(app));
        } else {
            boolean setGlobal = guestPinInstIdOrNull == null || guestPinInstIdOrNull.isEmpty();
            GuestGpuStore.installLocalGuestDriver(
                app, file, displayName, patchelfHelper, setGlobal, guestPinInstIdOrNull);
        }
        UpdateHubStore.refreshSnapshotAsync(app);
    }

    private void onLocalImportSuccess(boolean asHost, String guestPinInstIdOrNull, int hostState, String liveGpu) {
        if (asHost) {
            onHostDriverChanged(hostState, liveGpu, I18n.t(S.turnip_imported_host));
        } else {
            setResult(RESULT_OK);
            refreshLocalStateAsync();
            Toast.makeText(this, I18n.t(S.turnip_imported_guest_toast,
                resolveGuestTargetShort(guestPinInstIdOrNull)), Toast.LENGTH_LONG).show();
        }
    }

    private static File stageUriToTempFile(Context app, Uri uri, HttpClient.CancelToken cancel) throws IOException {
        File tmp = new File(app.getCacheDir(),
            "gpu-local-import-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean ok = false;
        try {
            long total = 0L;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
                try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancel != null) cancel.check();
                        total += n;
                        if (total > GpuCatalogLogic.MAX_PACK_BYTES) {
                            throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                        }
                        out.write(buf, 0, n);
                    }
                }
            }
            if (total == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
            ok = true;
            return tmp;
        } finally {
            if (!ok) tmp.delete();
        }
    }

    private void deleteImportTmp(File tmp) {
        if (tmp == null) return;
        synchronized (importTempLock) {
            if (pendingImportTmp == tmp) pendingImportTmp = null;
        }
        tmp.delete();
    }

    private String resolveGuestTargetShort(String pinInstIdOrNull) {
        if (pinInstIdOrNull != null && !pinInstIdOrNull.isEmpty()) {
            Instance inst = InstanceStore.find(this, pinInstIdOrNull);
            if (inst != null) return inst.name;
        }
        return I18n.t(S.turnip_guest_global_default_label);
    }

    /* ======================== WAYLAND RESTART & SHARED UI HELPERS ======================== */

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

    private String addFamilyChips(FormBuilder form, boolean forHost) {
        List<GpuCatalogLogic.GpuFamily> fams = new ArrayList<>(catalog.families.values());
        if (fams.isEmpty()) return "";
        String cur = forHost ? selectedHostFamily : selectedGuestFamily;
        if (cur.isEmpty() || catalog.family(cur) == null) {
            cur = (deviceMatch.supported && catalog.family(deviceMatch.familyId) != null)
                ? deviceMatch.familyId : fams.get(0).id;
            if (forHost) selectedHostFamily = cur;
            else selectedGuestFamily = cur;
        }
        if (fams.size() <= 1) return cur;

        boolean zh = I18n.isChinese();
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(2), dp(8), dp(2), dp(6));

        for (int i = 0; i < fams.size(); i++) {
            GpuCatalogLogic.GpuFamily fam = fams.get(i);
            boolean sel = fam.id.equals(cur);
            String name = fam.displayName(zh);
            String lbl = (deviceMatch.supported && fam.id.equals(deviceMatch.familyId))
                ? I18n.t(S.turnip_chip_rec, name) : name;
            LinearLayout chip = UiKit.pill(this, lbl,
                sel ? p.accentSoft : p.surfaceMuted,
                sel ? p.accentText : p.textSecondary, 0, 30, 12.5f, 999f);
            chip.setBackground(UiKit.rippleRound(this,
                sel ? p.accentSoft : p.surfaceMuted,
                sel ? p.accentPressed : p.surfacePressed, 999f));
            chip.setPadding(dp(12), dp(4), dp(12), dp(4));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (!sel) {
                    if (forHost) selectedHostFamily = fam.id;
                    else selectedGuestFamily = fam.id;
                    render();
                }
            });
            chips.addView(chip, i == 0 ? UiKit.lpWrap(this, 0, 0, 0, 0) : UiKit.lpWrap(this, 8, 0, 0, 0));
        }
        hsv.addView(chips);
        form.addView(hsv, 0);
        return cur;
    }

    private List<GpuCatalogLogic.GpuChannel> channelsForFamily(String famId, String target, boolean includeHostOnly) {
        if (catalog == null) return Collections.emptyList();
        List<GpuCatalogLogic.GpuChannel> rec = new ArrayList<>();
        List<GpuCatalogLogic.GpuChannel> normal = new ArrayList<>();
        List<GpuCatalogLogic.GpuChannel> exp = new ArrayList<>();
        List<GpuCatalogLogic.GpuChannel> yanked = new ArrayList<>();

        for (GpuCatalogLogic.GpuChannel ch : catalog.channels.values()) {
            if (ch == null || !famId.equals(ch.family)) continue;
            if (!includeHostOnly && !ch.supportsTarget(target)) continue;
            if (deviceMatch.supported && ch.id.equals(deviceMatch.channelId)) {
                rec.add(ch);
            } else if (ch.isYanked()) {
                yanked.add(ch);
            } else if (ch.experimental) {
                exp.add(ch);
            } else {
                normal.add(ch);
            }
        }
        List<GpuCatalogLogic.GpuChannel> out = new ArrayList<>(rec.size() + normal.size() + exp.size() + yanked.size());
        out.addAll(rec);
        out.addAll(normal);
        out.addAll(exp);
        out.addAll(yanked);
        return out;
    }

    private void addChannelMiniHeader(FormBuilder form, GpuCatalogLogic.GpuChannel ch,
                                      boolean zh, boolean omitDescription) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(4), dp(12), dp(4), dp(6));

        UiKit.FlowLayout titleFlow = UiKit.flowRow(this, 6, 4);
        TextView titleTv = UiKit.text(this, ch.displayName + " (" + ch.id + ")",
            12.5f, p.textPrimary, UiKit.SANS_MED);
        titleFlow.addView(titleTv);

        boolean isDevRec = deviceMatch.supported && ch.id.equals(deviceMatch.channelId);
        if (isDevRec || "recommended".equalsIgnoreCase(ch.status)) {
            titleFlow.addView(UiKit.pill(this, I18n.t(S.turnip_badge_recommended),
                p.accentSoft, p.accentText, 0, 20, 10.5f, 999f));
        }
        if (ch.experimental) {
            titleFlow.addView(UiKit.pill(this, I18n.t(S.turnip_badge_experimental),
                p.surfaceMuted, p.textSecondary, 0, 20, 10.5f, 999f));
        }
        if (!ch.supportsTarget(GpuCatalogLogic.TARGET_GUEST)) {
            titleFlow.addView(UiKit.pill(this, I18n.t(S.turnip_badge_host_only),
                p.surfaceMuted, p.textSecondary, 0, 20, 10.5f, 999f));
        }
        if (ch.isYanked()) {
            titleFlow.addView(UiKit.pill(this, I18n.t(S.turnip_badge_yanked),
                p.dangerSoft, p.danger, 0, 20, 10.5f, 999f));
        }
        wrap.addView(titleFlow, UiKit.lpMatchWrap(this, 0, 0));

        if (!omitDescription) {
            String desc = ch.description(zh);
            if (!desc.isEmpty()) {
                TextView descTv = UiKit.text(this, desc, 11.5f, p.textTertiary, UiKit.SANS);
                descTv.setPadding(0, dp(2), 0, 0);
                wrap.addView(descTv, UiKit.lpMatchWrap(this, 0, 0));
            }
        }
        form.addView(wrap, 0);
    }

    private String formatGuestPackSub(GuestGpuStore.InstalledPack pk) {
        if (pk == null) return "";
        String src = pk.isCustomLocal()
            ? I18n.t(S.turnip_guest_pack_source_local)
            : I18n.t(S.turnip_guest_pack_source_catalog);
        StringBuilder sb = new StringBuilder(src);
        if (!pk.packId.isEmpty()) sb.append(" \u00b7 ").append(pk.packId);
        if (pk.sha256.length() >= 8) sb.append(" \u00b7 SHA-256 ").append(pk.sha256.substring(0, 8));
        if (!pk.vulkanApiVersion.isEmpty()) sb.append(" \u00b7 Vk ").append(pk.vulkanApiVersion);
        return sb.toString();
    }

    private String guestModeShortLabel(String mode) {
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) return I18n.t(S.turnip_mode_pinned_short);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) return I18n.t(S.turnip_mode_mesa_short);
        return I18n.t(S.turnip_mode_default_short);
    }

    private String guestModeSubtitle(String mode, InstanceGpuRowState row,
                                     GuestGpuStore.InstalledPack globalPack) {
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            return I18n.t(S.turnip_mode_mesa_opt_sub);
        }
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            if (row != null && row.pinnedPack != null) {
                return I18n.t(S.turnip_inst_mode_picker_sub_pinned_pack, row.pinnedPack.displayName(catalog));
            }
            return I18n.t(S.turnip_mode_pinned_opt_sub);
        }
        return globalPack != null
            ? I18n.t(S.turnip_mode_default_opt_sub_set, globalPack.displayName(catalog))
            : I18n.t(S.turnip_mode_default_opt_sub_unset);
    }

    private void appendMirrorLine(StringBuilder msg, Instance instOrNull) {
        String effProxy = instOrNull != null ? instOrNull.effectiveProxy(this) : PrefsStore.getProxy(this);
        String mirrorMode = PrefsStore.getGithubMirrorMode(this);
        String customMirror = PrefsStore.getGithubCustomMirror(this);
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            msg.append(I18n.t(S.turnip_dl_mirror, customMirror)).append('\n');
        } else if (GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, I18n.isChinese(), effProxy)) {
            msg.append(I18n.t(S.turnip_dl_mirror_auto)).append('\n');
        }
    }

    private ImageView downloadIcon() {
        ImageView dl = new ImageView(this);
        dl.setImageResource(R.drawable.ic_download);
        dl.setImageTintList(ColorStateList.valueOf(p.accentText));
        dl.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
        return dl;
    }

    private static TurnipRepo.ProgressCallback scaledRepoProgress(
            InstanceProvisioner.InstallListener progress, int basePct, int spanPct, String stagePrefix) {
        return new TurnipRepo.ProgressCallback() {
            private int lastPct = basePct;

            @Override
            public void onProgress(long done, long total) {
                if (progress == null) return;
                if (total > 0L) {
                    int sub = (int) Math.min(100L, (done * 100L) / total);
                    lastPct = Math.max(basePct, Math.min(99, basePct + (sub * spanPct) / 100));
                }
            }

            @Override
            public void onStage(String stage) {
                if (progress == null || stage == null) return;
                String text = (stagePrefix != null && !stagePrefix.isEmpty()) ? (stagePrefix + stage) : stage;
                progress.onStage(text, Math.max(1, lastPct));
            }
        };
    }

    private static int countDefaultFollowingInstances(LocalGpuState ls) {
        int n = 0;
        for (InstanceGpuRowState r : ls.instanceRows) {
            if (r.customIcd.isEmpty() && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(r.guestMode)) {
                n++;
            }
        }
        return n;
    }

    private static boolean anyRunningDefaultInstance(LocalGpuState ls) {
        for (InstanceGpuRowState r : ls.instanceRows) {
            if (r.running && r.customIcd.isEmpty()
                    && GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(r.guestMode)) {
                return true;
            }
        }
        return false;
    }

    private static int apiToAndroidVersion(int api) {
        switch (api) {
            case 29: return 10;
            case 30: return 11;
            case 31:
            case 32: return 12;
            default: return api >= 33 ? (api - 20) : Math.max(10, api - 19);
        }
    }

    private static String shortIsoDate(String iso) {
        if (iso == null) return "";
        String t = iso.trim();
        return t.length() >= 10 ? t.substring(0, 10) : t;
    }

    private static String queryUriDisplayName(Context app, Uri uri) {
        if (app == null || uri == null) return "";
        try (Cursor c = app.getContentResolver().query(uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0).trim();
        } catch (Throwable ignored) {}
        return "";
    }

    private static Exception toException(Throwable t) {
        if (t instanceof Exception) return (Exception) t;
        return new Exception(t != null ? t.getMessage() : "Error", t);
    }

    private static String safeErr(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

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

    private static String formatSize(long bytes) {
        return TurnipRepo.formatSize(bytes);
    }
}
