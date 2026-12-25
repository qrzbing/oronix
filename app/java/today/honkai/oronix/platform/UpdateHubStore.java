package today.honkai.oronix.platform;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.distro.AppCompatStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.template.TemplateStore;

/**
 * Unified Components & Updates Hub storage, local snapshot aggregator, passive throttled
 * background checker, and manual "Check All Now" coordinator.
 *
 * <p>Strictly isolated from {@code today.honkai.oronix.store.*} (Nix Package Store stays
 * Tier 3 manual-only).
 */
public final class UpdateHubStore {
    private static final String MANIFEST_FILE = "updates-v1.json";
    private static final String ETAG_FILE = "updates-v1.etag";

    private static final String META_DESKTOP_SPI_VERSION = "today.honkai.oronix.desktop.SPI_VERSION";
    private static final String META_DESKTOP_MIN_HOST_SPI_VERSION = "today.honkai.oronix.desktop.MIN_HOST_SPI_VERSION";
    private static final String META_DESKTOP_MAX_HOST_SPI_VERSION = "today.honkai.oronix.desktop.MAX_HOST_SPI_VERSION";

    public static final String STAGE_MANIFEST = "manifest";
    public static final String STAGE_APP_COMPAT = "app_compat";
    public static final String STAGE_GPU_CATALOG = "gpu_catalog";
    public static final String STAGE_PRESETS = "presets";
    public static final String STAGE_AQUICAST = "aquicast";

    private static final Object MANIFEST_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean PASSIVE_RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean SNAPSHOT_REFRESHING = new AtomicBoolean(false);
    private static final AtomicBoolean SNAPSHOT_DIRTY = new AtomicBoolean(false);
    private static final AtomicLong SNAPSHOT_SEQ = new AtomicLong(0L);
    private static final AtomicLong CACHED_SEQ = new AtomicLong(0L);
    private static volatile HubSnapshot CACHED_SNAPSHOT;

    private UpdateHubStore() {}

    /* ======================== MODELS ======================== */

    public enum ManifestFetchStatus {
        UPDATED,
        NOT_MODIFIED,
        NOT_PUBLISHED_404,
        FAILED
    }

    public static final class ManifestFetchResult {
        public final ManifestFetchStatus status;
        public final UpdateManifestLogic.UpdateManifest manifest;
        public final String error;

        public ManifestFetchResult(ManifestFetchStatus status,
                                   UpdateManifestLogic.UpdateManifest manifest,
                                   String error) {
            this.status = status != null ? status : ManifestFetchStatus.FAILED;
            this.manifest = manifest;
            this.error = error != null ? error : "";
        }
    }

    public static final class GpuSummaryInfo {
        public final String hostGpuMode;
        public final boolean hasHostFile;
        public final boolean hostTripped;
        public final boolean sysVkEligible;
        public final boolean sysVkTripped;
        public final int guestTurnipCount;
        public final int totalInstanceCount;
        public final TurnipLogic.InstalledGuestInfo globalDefaultGuest;

        public GpuSummaryInfo(String hostGpuMode, boolean hasHostFile, boolean hostTripped,
                              boolean sysVkEligible, boolean sysVkTripped,
                              int guestTurnipCount, int totalInstanceCount) {
            this(hostGpuMode, hasHostFile, hostTripped, sysVkEligible, sysVkTripped,
                guestTurnipCount, totalInstanceCount, null);
        }

        public GpuSummaryInfo(String hostGpuMode, boolean hasHostFile, boolean hostTripped,
                              boolean sysVkEligible, boolean sysVkTripped,
                              int guestTurnipCount, int totalInstanceCount,
                              TurnipLogic.InstalledGuestInfo globalDefaultGuest) {
            this.hostGpuMode = hostGpuMode != null ? hostGpuMode : GuestConfigLogic.HOST_GPU_MODE_AUTO;
            this.hasHostFile = hasHostFile;
            this.hostTripped = hostTripped;
            this.sysVkEligible = sysVkEligible;
            this.sysVkTripped = sysVkTripped;
            this.guestTurnipCount = Math.max(0, guestTurnipCount);
            this.totalInstanceCount = Math.max(0, totalInstanceCount);
            this.globalDefaultGuest = globalDefaultGuest;
        }
    }

    public static final class BaseInstanceEntry {
        public final String id;
        public final String name;
        public final String baseProfile;
        public final String baseRev;

        public BaseInstanceEntry(String id, String name, String baseProfile, String baseRev) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : "";
            this.baseProfile = baseProfile != null ? baseProfile : GuestConfigLogic.BASE_PROFILE_DESKTOP;
            this.baseRev = baseRev != null ? baseRev : "";
        }
    }

    public static final class HubSnapshot {
        public final List<ComponentHubLogic.ComponentStatus> components;
        public final ComponentHubLogic.HubSummary summary;
        public final UpdateManifestLogic.UpdateManifest manifest;
        public final long lastCheckMs;
        public final int nixInstanceCount;
        public final List<String> outdatedBaseInstanceIds;
        public final List<String> unknownBaseInstanceIds;
        public final boolean manifestPublished;
        public final TurnipLogic.OneTapGpuPlan gpuPlan;
        public final GpuSummaryInfo gpuSummary;
        public final List<BaseInstanceEntry> nixBaseInstances;
        private final Map<String, ComponentHubLogic.ComponentStatus> byIdMap;

        public HubSnapshot(List<ComponentHubLogic.ComponentStatus> components,
                           ComponentHubLogic.HubSummary summary,
                           UpdateManifestLogic.UpdateManifest manifest,
                           long lastCheckMs,
                           int nixInstanceCount,
                           List<String> outdatedBaseInstanceIds,
                           List<String> unknownBaseInstanceIds,
                           boolean manifestPublished,
                           TurnipLogic.OneTapGpuPlan gpuPlan,
                           GpuSummaryInfo gpuSummary,
                           List<BaseInstanceEntry> nixBaseInstances) {
            List<ComponentHubLogic.ComponentStatus> list = components != null
                ? new ArrayList<>(components) : Collections.emptyList();
            this.components = Collections.unmodifiableList(list);
            Map<String, ComponentHubLogic.ComponentStatus> map = new LinkedHashMap<>(list.size());
            for (ComponentHubLogic.ComponentStatus st : list) {
                if (st != null && !st.id.isEmpty()) map.put(st.id, st);
            }
            this.byIdMap = Collections.unmodifiableMap(map);
            this.summary = summary != null
                ? summary
                : ComponentHubLogic.summarize(this.components, "");
            this.manifest = manifest;
            this.lastCheckMs = Math.max(0L, lastCheckMs);
            this.nixInstanceCount = Math.max(0, nixInstanceCount);
            this.outdatedBaseInstanceIds = outdatedBaseInstanceIds != null
                ? Collections.unmodifiableList(new ArrayList<>(outdatedBaseInstanceIds))
                : Collections.emptyList();
            this.unknownBaseInstanceIds = unknownBaseInstanceIds != null
                ? Collections.unmodifiableList(new ArrayList<>(unknownBaseInstanceIds))
                : Collections.emptyList();
            this.manifestPublished = manifestPublished;
            this.gpuPlan = gpuPlan;
            this.gpuSummary = gpuSummary;
            this.nixBaseInstances = nixBaseInstances != null
                ? Collections.unmodifiableList(new ArrayList<>(nixBaseInstances))
                : Collections.emptyList();
        }

        public ComponentHubLogic.ComponentStatus byId(String id) {
            if (id == null || id.isEmpty()) return null;
            return byIdMap.get(id);
        }
    }

    public static final class ManualCheckReport {
        public final HubSnapshot snapshot;
        public final List<String> failureSummaries;
        public final Map<String, String> errors;
        public final boolean anyUpdated;
        public final boolean cancelled;

        public ManualCheckReport(HubSnapshot snapshot,
                                 List<String> failureSummaries,
                                 Map<String, String> errors,
                                 boolean anyUpdated,
                                 boolean cancelled) {
            this.snapshot = snapshot;
            this.failureSummaries = failureSummaries != null
                ? Collections.unmodifiableList(new ArrayList<>(failureSummaries))
                : Collections.emptyList();
            this.errors = errors != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(errors))
                : Collections.emptyMap();
            this.anyUpdated = anyUpdated;
            this.cancelled = cancelled;
        }
    }

    /* ======================== LISTENER REGISTRY & CACHE ======================== */

    public static void addListener(Runnable listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Runnable listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    public static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            MAIN.post(() -> {
                try { r.run(); } catch (Throwable ignored) {}
            });
        }
    }

    /** Returns the last computed snapshot without blocking or doing disk/IPC I/O (nullable before first build). */
    public static HubSnapshot getCachedSnapshot() {
        return CACHED_SNAPSHOT;
    }

    /**
     * Asynchronously rebuilds {@link #CACHED_SNAPSHOT} off the UI thread and notifies listeners.
     * Coalesces concurrent invalidations via {@link #SNAPSHOT_DIRTY} so post-mutation refreshes
     * are never silently dropped while an earlier snapshot build is in flight.
     */
    public static void refreshSnapshotAsync(Context ctx) {
        if (ctx == null) return;
        SNAPSHOT_DIRTY.set(true);
        if (!SNAPSHOT_REFRESHING.compareAndSet(false, true)) return;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    while (SNAPSHOT_DIRTY.getAndSet(false)) {
                        try {
                            buildSnapshot(app);
                            notifyListeners();
                        } catch (Throwable ignored) {}
                    }
                    SNAPSHOT_REFRESHING.set(false);
                    if (!SNAPSHOT_DIRTY.get() || !SNAPSHOT_REFRESHING.compareAndSet(false, true)) {
                        return;
                    }
                }
            } catch (Throwable ignored) {
                SNAPSHOT_REFRESHING.set(false);
            }
        }, "OronixHubSnapshot");
        t.setDaemon(true);
        t.start();
    }

    /* ======================== MANIFEST STORAGE & FETCH ======================== */

    private static File manifestFile(Context app) {
        return new File(app.getFilesDir(), MANIFEST_FILE);
    }

    private static File etagFile(Context app) {
        return new File(app.getFilesDir(), ETAG_FILE);
    }

    /** Reads and validates the cached {@code <filesDir>/updates-v1.json} manifest, or {@code null} if absent/invalid. */
    public static UpdateManifestLogic.UpdateManifest readCachedManifest(Context ctx) {
        if (ctx == null) return null;
        File f = manifestFile(ctx.getApplicationContext());
        synchronized (MANIFEST_LOCK) {
            if (!f.isFile() || PosixFs.isSymlink(f)) return null;
            long len = f.length();
            if (len <= 0L || len > UpdateManifestLogic.MAX_MANIFEST_BYTES) return null;
            try {
                String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                return UpdateManifestLogic.parse(raw);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static String readCachedEtag(Context app) {
        File ef = etagFile(app);
        synchronized (MANIFEST_LOCK) {
            if (!ef.isFile() || PosixFs.isSymlink(ef) || ef.length() <= 0L || ef.length() > 4096L) {
                return "";
            }
            return MirrorLogic.sanitizeHeaderValue(PosixFs.readTrimmed(ef));
        }
    }

    private static void saveManifestAtomic(Context app, String body, String etag) throws IOException {
        File mf = manifestFile(app);
        File ef = etagFile(app);
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        synchronized (MANIFEST_LOCK) {
            PosixFs.writePrivateTextIfChanged(mf, body, 0600);
            if (!cleanEtag.isEmpty()) {
                PosixFs.writePrivateTextIfChanged(ef, cleanEtag + "\n", 0600);
            } else {
                PosixFs.removeIfFileOrSymlink(ef);
            }
        }
    }

    private static void saveEtagOnlyBestEffort(Context app, String etag) {
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        if (cleanEtag.isEmpty()) return;
        synchronized (MANIFEST_LOCK) {
            try {
                PosixFs.writePrivateTextIfChanged(etagFile(app), cleanEtag + "\n", 0600);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Fetches {@link UpdateManifestLogic#UPDATES_MANIFEST_URL} with proxy, GitHub mirror failover,
     * PAT, conditional {@code If-None-Match} ETag, and strict size/schema validation.
     * HTTP 404 is treated gracefully as {@link ManifestFetchStatus#NOT_PUBLISHED_404} without throwing.
     */
    public static ManifestFetchResult fetchManifestOnline(Context ctx, HttpClient.CancelToken cancel) {
        if (ctx == null) {
            return new ManifestFetchResult(ManifestFetchStatus.FAILED, null, "Context is null");
        }
        Context app = ctx.getApplicationContext();
        UpdateManifestLogic.UpdateManifest cached = readCachedManifest(app);
        if (cancel != null && cancel.isCancelled()) {
            return new ManifestFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
        }

        String savedEtag = cached != null ? readCachedEtag(app) : "";
        String effProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(effProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, UpdateManifestLogic.UPDATES_MANIFEST_URL, effProxy);
        if (candidates.isEmpty()) {
            return new ManifestFetchResult(ManifestFetchStatus.FAILED, cached, "No candidate URL");
        }

        boolean sawMirror404 = false;
        String lastErr = "";
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null && cancel.isCancelled()) {
                return new ManifestFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
            }
            if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", cand.url) != null) {
                continue;
            }
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                HttpClient.FetchTextResult res = HttpClient.fetchSmallTextConditional(
                    app, cand.url, proxy, "application/json, */*;q=0.8",
                    savedEtag.isEmpty() ? null : savedEtag,
                    UpdateManifestLogic.MAX_MANIFEST_BYTES, timeout, cancel);
                if (res.notModified && cached != null) {
                    recordMirrorOk(cand);
                    saveEtagOnlyBestEffort(app, res.etag);
                    return new ManifestFetchResult(ManifestFetchStatus.NOT_MODIFIED, cached, "");
                }
                UpdateManifestLogic.UpdateManifest parsed = UpdateManifestLogic.parse(res.body);
                saveManifestAtomic(app, res.body, res.etag);
                recordMirrorOk(cand);
                return new ManifestFetchResult(ManifestFetchStatus.UPDATED, parsed, "");
            } catch (HttpClient.CancelledException ce) {
                return new ManifestFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
            } catch (HttpClient.HttpStatusException hse) {
                if (hse.statusCode == 404) {
                    if (!cand.isMirrored()) {
                        return new ManifestFetchResult(ManifestFetchStatus.NOT_PUBLISHED_404, cached, "");
                    }
                    sawMirror404 = true;
                    continue;
                }
                lastErr = safeErr(hse);
                recordMirrorFail(cand);
            } catch (Throwable t) {
                if (cancel != null && cancel.isCancelled()) {
                    return new ManifestFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
                }
                lastErr = safeErr(t);
                recordMirrorFail(cand);
            }
        }
        if (sawMirror404) {
            return new ManifestFetchResult(ManifestFetchStatus.NOT_PUBLISHED_404, cached, "");
        }
        return new ManifestFetchResult(
            ManifestFetchStatus.FAILED, cached, lastErr.isEmpty() ? "Failed to fetch updates manifest" : lastErr);
    }

    /* ======================== LOCAL SNAPSHOT BUILDER ======================== */

    /**
     * Builds a fresh immutable {@link HubSnapshot} purely from local disk state and
     * {@link PackageManager} (zero network I/O). Safe to call off the UI thread; updates
     * {@link #CACHED_SNAPSHOT}.
     */
    public static HubSnapshot buildSnapshot(Context ctx) {
        if (ctx == null) {
            return new HubSnapshot(Collections.emptyList(), null, null, 0L, 0,
                Collections.emptyList(), Collections.emptyList(), false, null, null, Collections.emptyList());
        }
        final long mySeq = SNAPSHOT_SEQ.incrementAndGet();
        Context app = ctx.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        boolean zh = I18n.isChinese();
        Map<String, String> skipped = PrefsStore.getSkippedUpdateVersions(app);
        String dismissedFp = PrefsStore.getDismissedHomeUpdateFingerprint(app);
        UpdateManifestLogic.UpdateManifest manifest = readCachedManifest(app);
        long lastCheckMs = PrefsStore.getLastUpdateCheckMs(app);

        /* 1. Oronix Host App */
        PackageInfo selfPi = CompanionPackageVerifier.getPackageInfoCompat(pm, app.getPackageName(), 0);
        int hostVersionCode = safeVersionCode(selfPi);
        String hostVersionName = (selfPi != null && selfPi.versionName != null) ? selfPi.versionName : "";
        ComponentHubLogic.ComponentStatus selfStatus = ComponentHubLogic.evaluateSelfApp(
            hostVersionCode, hostVersionName,
            manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_ORONIX) : null,
            skipped, zh);

        /* 2. Oronix Desktop Companion */
        CompanionPackageVerifier.VerifiedPackage desktopVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.DESKTOP_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus desktopLoc = mapCompanionStatus(pm, desktopVp);
        int desktopCode = safeVersionCode(desktopVp.packageInfo);
        String desktopName = (desktopVp.packageInfo != null && desktopVp.packageInfo.versionName != null)
            ? desktopVp.packageInfo.versionName : "";
        Bundle desktopMeta = desktopVp.applicationInfo != null ? desktopVp.applicationInfo.metaData : null;
        int desktopSpi = desktopMeta != null ? Math.max(0, desktopMeta.getInt(META_DESKTOP_SPI_VERSION, 0)) : 0;
        int desktopMinHostSpi = desktopMeta != null
            ? Math.max(0, desktopMeta.getInt(META_DESKTOP_MIN_HOST_SPI_VERSION, 0)) : 0;
        int desktopMaxHostSpi = desktopMeta != null
            ? Math.max(0, desktopMeta.getInt(META_DESKTOP_MAX_HOST_SPI_VERSION, 0)) : 0;
        ComponentHubLogic.ComponentStatus desktopStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_DESKTOP, desktopLoc,
            desktopCode, desktopName,
            desktopSpi, desktopMinHostSpi, desktopMaxHostSpi,
            false,
            hostVersionCode,
            UpdateManifestLogic.HOST_DESKTOP_SPI_VERSION,
            UpdateManifestLogic.MIN_SUPPORTED_DESKTOP_SPI_VERSION,
            manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_DESKTOP) : null,
            skipped, zh);

        /* 3. Oronix KeyBridge Companion */
        CompanionPackageVerifier.VerifiedPackage kbVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 0, false);
        ComponentHubLogic.LocalPackageStatus kbLoc = mapCompanionStatus(pm, kbVp);
        int kbCode = safeVersionCode(kbVp.packageInfo);
        String kbName = (kbVp.packageInfo != null && kbVp.packageInfo.versionName != null)
            ? kbVp.packageInfo.versionName : "";
        ComponentHubLogic.ComponentStatus kbStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, kbLoc,
            kbCode, kbName,
            0, 0, 0,
            false,
            hostVersionCode,
            UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION,
            UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION,
            manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_KEYBRIDGE) : null,
            skipped, zh);

        /* 4. Aquicast Web Client */
        CastWebLogic.InstalledWebMeta castInstalled = CastWebStore.readInstalledMeta(app);
        CastWebStore.RemoteManifestMeta castRemote = CastWebStore.readCachedRemoteManifestMeta(app);
        ComponentHubLogic.ComponentStatus aquicastStatus = ComponentHubLogic.evaluateAquicastBundle(
            castInstalled != null,
            castInstalled != null ? castInstalled.version : "",
            castInstalled != null ? castInstalled.sha256 : "",
            castRemote != null ? castRemote.version : "",
            castRemote != null ? castRemote.sha256 : "",
            castRemote != null ? castRemote.date : "",
            "",
            skipped);

        /* Collect Nix instances once for GPU drivers + Managed Base evaluations. */
        List<Instance> allInstances = InstanceStore.list(app);
        List<Instance> nixInstances = new ArrayList<>();
        for (Instance inst : allInstances) {
            if (inst != null && new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
                nixInstances.add(inst);
            }
        }

        /* 5. GPU Drivers */
        TurnipRepo.CachedCatalog cachedGpuCat = TurnipRepo.readCachedCatalog(app);
        TurnipLogic.DriverCatalog gpuCatalog = cachedGpuCat != null ? cachedGpuCat.catalog : null;
        TurnipLogic.DeviceRecommendation gpuRec = GpuDeviceProbe.probeRecommendation(
            app, GpuDeviceProbe.cachedGpuRenderer());
        String hostGpuMode = PrefsStore.getHostGpuMode(app);
        File hostDriverFile = TurnipStore.hostTurnipFile(app);
        boolean hasHostFile = hostDriverFile != null && hostDriverFile.isFile()
            && !PosixFs.isSymlink(hostDriverFile) && hostDriverFile.length() > 0L;
        TurnipStore.InstalledHostInfo hostInfo = hasHostFile ? TurnipStore.readInstalledHostDriver(app) : null;
        boolean hostTripped = hasHostFile && !TurnipStore.hostTurnipBlockedError(app).isEmpty();
        boolean hostCustomMode = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostGpuMode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(hostGpuMode);
        boolean sysVkFeature = TurnipStore.isAutoSysVkEligible(app)
            && TurnipStore.hasSystemVulkanFeature(app);
        boolean sysVkTripped = !TurnipStore.hostSysVkBlockedError(app).isEmpty();
        boolean sysVkEligible = sysVkFeature && !sysVkTripped;
        boolean preferSysVkOverCustom = TurnipStore.shouldPreferSysVkBeforeCustomHost(app, hostGpuMode);

        boolean hostNeedsUpdate = false;
        String hostAvailableTag = "";
        if (hostCustomMode && hasHostFile && !preferSysVkOverCustom && hostInfo != null && gpuCatalog != null) {
            TurnipLogic.DriverAsset hostUpd = gpuCatalog.findHostUpdateAcrossFamilies(
                hostInfo.family, hostInfo.repo, hostInfo.tag, hostInfo.variant);
            if (hostUpd != null) {
                hostNeedsUpdate = true;
                hostAvailableTag = hostUpd.tag;
            }
        }

        TurnipLogic.InstalledGuestInfo globalDefaultGuest = TurnipStore.readGlobalDefaultGuestDriver(app);

        int guestInstalledCount = 0;
        int guestOutdatedCount = 0;
        String guestAvailableTag = "";
        if (!nixInstances.isEmpty() && globalDefaultGuest != null && gpuCatalog != null) {
            TurnipLogic.VariantRelease globalUpd = gpuCatalog.findGuestUpdateAcrossFamilies(globalDefaultGuest);
            if (globalUpd != null) {
                guestOutdatedCount++;
                String latestTag = !globalUpd.tag.isEmpty() ? globalUpd.tag
                    : (globalUpd.guest != null ? globalUpd.guest.tag : "");
                if (!latestTag.isEmpty()) guestAvailableTag = latestTag;
            }
        }
        String globalVkIcd = PrefsStore.getVkIcd(app);
        List<TurnipLogic.InstanceGpuCandidate> gpuCandidates = new ArrayList<>(nixInstances.size());
        for (Instance inst : nixInstances) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            boolean hasCustomIcd = !customIcd.isEmpty();
            String instGpuMode = inst.effectiveGuestGpuMode(app);
            TurnipLogic.InstalledGuestInfo gi = TurnipStore.readInstalledGuestTurnip(app, inst);
            if (gi != null) guestInstalledCount++;
            gpuCandidates.add(new TurnipLogic.InstanceGpuCandidate(
                inst.id, inst.name, true, inst.effectiveBaseProfile(),
                hasCustomIcd, SessionManager.isRunning(inst.id), gi, instGpuMode));
            if (!hasCustomIcd && GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(instGpuMode)
                    && gpuCatalog != null) {
                TurnipLogic.InstalledGuestInfo perInst = TurnipStore.readPerInstanceGuestDriver(app, inst);
                TurnipLogic.VariantRelease vr = gpuCatalog.findGuestUpdateAcrossFamilies(perInst);
                if (vr != null) {
                    guestOutdatedCount++;
                    if (guestAvailableTag.isEmpty()) {
                        String latestTag = !vr.tag.isEmpty() ? vr.tag
                            : (vr.guest != null ? vr.guest.tag : "");
                        if (!latestTag.isEmpty()) guestAvailableTag = latestTag;
                    }
                }
            }
        }
        GpuSummaryInfo gpuSummary = new GpuSummaryInfo(
            hostGpuMode, hasHostFile, hostTripped, sysVkFeature, sysVkTripped,
            guestInstalledCount, allInstances.size(), globalDefaultGuest);

        TurnipLogic.OneTapGpuPlan gpuPlan = TurnipLogic.planOneTapGpu(
            gpuRec, gpuCatalog, hostGpuMode, hasHostFile,
            hostInfo != null ? hostInfo.family : "",
            hostInfo != null ? hostInfo.variant : "",
            hostInfo != null ? hostInfo.tag : "",
            hostTripped, sysVkEligible, gpuCandidates, globalDefaultGuest);

        if (hostAvailableTag.isEmpty() && gpuPlan.targetHostAsset != null) {
            hostAvailableTag = gpuPlan.targetHostAsset.tag;
        }
        if (guestAvailableTag.isEmpty() && gpuPlan.targetGuestRelease != null) {
            guestAvailableTag = gpuPlan.targetGuestRelease.tag;
        }
        String hostInstalledTag;
        if (hostInfo != null) {
            hostInstalledTag = !hostInfo.tag.isEmpty() ? hostInfo.tag
                : (!hostInfo.variant.isEmpty() ? hostInfo.variant : "custom");
        } else if (gpuPlan.hostAlreadySysVk) {
            hostInstalledTag = "System Vulkan";
        } else {
            hostInstalledTag = "";
        }
        boolean hasSetupGap = gpuPlan.hasAnyMissing
            || (gpuPlan.actionType == TurnipLogic.OneTapActionType.NO_CATALOG
                && gpuRec.isSupported()
                && !hasHostFile
                && !sysVkEligible
                && !GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostGpuMode));
        ComponentHubLogic.ComponentStatus gpuStatus = ComponentHubLogic.evaluateGpuDriverSummary(
            hostNeedsUpdate, hostInstalledTag, hostAvailableTag,
            guestOutdatedCount, guestAvailableTag, hasSetupGap, skipped);

        /* 6. Managed Base */
        UpdateManifestLogic.BaseRelease remoteBase = manifest != null ? manifest.base : null;
        String remoteBaseRev = (remoteBase != null && remoteBase.isValid()) ? remoteBase.rev : "";
        List<String> installedBaseRevs = new ArrayList<>(nixInstances.size());
        List<String> outdatedBaseIds = new ArrayList<>();
        List<String> unknownBaseIds = new ArrayList<>();
        List<BaseInstanceEntry> baseEntries = new ArrayList<>(nixInstances.size());
        for (Instance inst : nixInstances) {
            String rev = InstanceProvisioner.readInstanceBaseRev(inst);
            installedBaseRevs.add(rev);
            baseEntries.add(new BaseInstanceEntry(inst.id, inst.name, inst.effectiveBaseProfile(), rev));
            if (!UpdateManifestLogic.isValidCommitRev(rev)) {
                unknownBaseIds.add(inst.id);
            } else if (!remoteBaseRev.isEmpty() && !remoteBaseRev.equals(rev)) {
                outdatedBaseIds.add(inst.id);
            }
        }
        ComponentHubLogic.ComponentStatus baseStatus = ComponentHubLogic.evaluateManagedBase(
            nixInstances.size(), installedBaseRevs, remoteBase, skipped, zh);

        /* 7. App Compat Rules (Tier 1 silent) */
        ComponentHubLogic.ComponentStatus compatStatus = ComponentHubLogic.evaluateAppCompatRules(
            AppCompatStore.lastUpdatedAtMs(app), AppCompatStore.isUsingCachedCopy(app));

        List<ComponentHubLogic.ComponentStatus> components = Arrays.asList(
            selfStatus, desktopStatus, kbStatus, aquicastStatus, gpuStatus, baseStatus, compatStatus);
        ComponentHubLogic.HubSummary summary = ComponentHubLogic.summarize(components, dismissedFp);

        HubSnapshot snap = new HubSnapshot(
            components, summary, manifest, lastCheckMs, nixInstances.size(),
            outdatedBaseIds, unknownBaseIds, manifest != null, gpuPlan, gpuSummary, baseEntries);
        /* Prevent an older concurrent buildSnapshot() from clobbering a newer cached snapshot. */
        while (true) {
            long prevSeq = CACHED_SEQ.get();
            if (mySeq < prevSeq) break;
            if (CACHED_SEQ.compareAndSet(prevSeq, mySeq)) {
                CACHED_SNAPSHOT = snap;
                break;
            }
        }
        return snap;
    }

    /* ======================== PASSIVE & MANUAL REFRESH ======================== */

    /**
     * Passive throttled background check honoring auto-check preference, Wi-Fi/unmetered toggle,
     * and 12h cooldown. Serialized against overlapping runs; 100% silent on any failure.
     */
    public static void maybeRunPassiveRefreshAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();

        /* Cheap in-memory preference & cooldown pre-filter avoids spawning a thread or querying ConnectivityManager on every resume. */
        long now = System.currentTimeMillis();
        ComponentHubLogic.PassiveCheckDecision preCheck = ComponentHubLogic.evaluatePassiveCheckEligibility(
            PrefsStore.isAutoCheckUpdatesEnabled(app),
            false,
            true,
            true,
            PrefsStore.getLastUpdateCheckMs(app),
            now,
            ComponentHubLogic.DEFAULT_PASSIVE_COOLDOWN_MS);
        if (!preCheck.shouldRun) {
            if (CACHED_SNAPSHOT == null) {
                refreshSnapshotAsync(app);
            }
            return;
        }
        if (!PASSIVE_RUNNING.compareAndSet(false, true)) return;

        Thread t = new Thread(() -> {
            try {
                boolean isConnected = false;
                boolean isUnmeteredOrWifi = false;
                try {
                    ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        Network active = cm.getActiveNetwork();
                        NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                        if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            isConnected = true;
                            isUnmeteredOrWifi = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                        }
                    }
                } catch (Throwable ignored) {}

                ComponentHubLogic.PassiveCheckDecision decision = ComponentHubLogic.evaluatePassiveCheckEligibility(
                    PrefsStore.isAutoCheckUpdatesEnabled(app),
                    PrefsStore.isUpdatesWifiOnly(app),
                    isConnected,
                    isUnmeteredOrWifi,
                    PrefsStore.getLastUpdateCheckMs(app),
                    System.currentTimeMillis(),
                    ComponentHubLogic.DEFAULT_PASSIVE_COOLDOWN_MS);
                if (!decision.shouldRun) {
                    if (CACHED_SNAPSHOT == null) {
                        buildSnapshot(app);
                        notifyListeners();
                    }
                    return;
                }

                /* Tier 1 silent data refreshes (official ETag-validated only). */
                try {
                    AppCompatStore.refreshWithStatus(app, null);
                } catch (Throwable ignored) {}
                try {
                    TurnipRepo.CachedCatalog cc = TurnipRepo.readCachedCatalog(app);
                    if (cc == null || !cc.fresh) {
                        TurnipRepo.fetchCatalogOnline(app, PrefsStore.getProxy(app), cc, null);
                    }
                } catch (Throwable ignored) {}
                try {
                    TemplateStore.refreshCatalog(app, null);
                } catch (Throwable ignored) {}

                /* Tier 2 update metadata refreshes (zero binary downloads). */
                try {
                    fetchManifestOnline(app, null);
                } catch (Throwable ignored) {}
                try {
                    if (CastWebStore.readInstalledMeta(app) != null) {
                        CastWebStore.checkLatestManifestMeta(app, null);
                    }
                } catch (Throwable ignored) {}

                PrefsStore.setLastUpdateCheckMs(app, System.currentTimeMillis());
                buildSnapshot(app);
                notifyListeners();
            } catch (Throwable ignored) {
            } finally {
                PASSIVE_RUNNING.set(false);
            }
        }, "OronixPassiveUpdateCheck");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Manual "Check All Now" runner covering all Tier 1 & Tier 2 sources (including Aquicast manifest
     * even when not yet installed). Collects per-source errors without aborting remaining checks.
     */
    public static ManualCheckReport checkAllNow(Context ctx, HttpClient.CancelToken cancel,
                                                Consumer<String> onStage) {
        if (ctx == null) {
            return new ManualCheckReport(buildSnapshot(null),
                Collections.singletonList("Context is null"),
                Collections.singletonMap("hub", "Context is null"), false, false);
        }
        Context app = ctx.getApplicationContext();
        Map<String, String> errors = new LinkedHashMap<>();
        List<String> failureSummaries = new ArrayList<>();
        boolean anyUpdated = false;
        boolean cancelled = false;

        /* 1. Unified update manifest (404 handled gracefully as NOT_PUBLISHED_404). */
        if (isCancelled(cancel)) {
            cancelled = true;
        } else {
            notifyStage(onStage, STAGE_MANIFEST);
            ManifestFetchResult mr = fetchManifestOnline(app, cancel);
            if (isCancelled(cancel)) {
                cancelled = true;
            } else if (mr.status == ManifestFetchStatus.UPDATED) {
                anyUpdated = true;
            } else if (mr.status == ManifestFetchStatus.FAILED) {
                String msg = !mr.error.isEmpty() ? mr.error : "manifest fetch failed";
                errors.put(STAGE_MANIFEST, msg);
                failureSummaries.add("updates-v1.json: " + msg);
            }
        }

        /* 2. App compat rules */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_APP_COMPAT);
                AppCompatStore.RefreshOutcome co = AppCompatStore.refreshWithStatus(app, cancel);
                if (isCancelled(cancel)) {
                    cancelled = true;
                } else if (co == AppCompatStore.RefreshOutcome.UPDATED) {
                    anyUpdated = true;
                } else if (co == AppCompatStore.RefreshOutcome.FAILED) {
                    String msg = "refresh failed";
                    errors.put(STAGE_APP_COMPAT, msg);
                    failureSummaries.add("app-recipes.json: " + msg);
                }
            }
        }

        /* 3. GPU driver catalog */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_GPU_CATALOG);
                try {
                    TurnipRepo.CachedCatalog prev = TurnipRepo.readCachedCatalog(app);
                    String prevGen = prev != null && prev.catalog != null ? prev.catalog.generatedAt : "";
                    TurnipLogic.DriverCatalog online = TurnipRepo.fetchCatalogOnline(
                        app, PrefsStore.getProxy(app), prev, cancel);
                    if (online != null && (prev == null || !online.generatedAt.equals(prevGen))) {
                        anyUpdated = true;
                    }
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                } catch (Throwable t) {
                    if (isCancelled(cancel)) {
                        cancelled = true;
                    } else {
                        String msg = safeErr(t);
                        errors.put(STAGE_GPU_CATALOG, msg);
                        failureSummaries.add("drivers.json: " + msg);
                    }
                }
            }
        }

        /* 4. Official presets index */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_PRESETS);
                try {
                    TemplateStore.RefreshResult tr = TemplateStore.refreshCatalog(app, cancel);
                    if (tr != null && !tr.notModified) anyUpdated = true;
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                } catch (Throwable t) {
                    if (isCancelled(cancel)) {
                        cancelled = true;
                    } else {
                        String msg = safeErr(t);
                        errors.put(STAGE_PRESETS, msg);
                        failureSummaries.add("presets-index.json: " + msg);
                    }
                }
            }
        }

        /* 5. Aquicast Web Client manifest (always checked on manual refresh so latest version is visible). */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_AQUICAST);
                try {
                    CastWebStore.RemoteManifestMeta prev = CastWebStore.readCachedRemoteManifestMeta(app);
                    CastWebStore.RemoteManifestMeta cur = CastWebStore.checkLatestManifestMeta(app, cancel);
                    if (cur != null && (prev == null
                            || !cur.sha256.equals(prev.sha256)
                            || !cur.version.equals(prev.version))) {
                        anyUpdated = true;
                    }
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                } catch (Throwable t) {
                    if (isCancelled(cancel)) {
                        cancelled = true;
                    } else {
                        String msg = safeErr(t);
                        errors.put(STAGE_AQUICAST, msg);
                        failureSummaries.add("aquicast web-v1.json: " + msg);
                    }
                }
            }
        }

        if (!cancelled) {
            PrefsStore.setLastUpdateCheckMs(app, System.currentTimeMillis());
        }
        HubSnapshot snap = buildSnapshot(app);
        notifyListeners();
        return new ManualCheckReport(snap, failureSummaries, errors, anyUpdated, cancelled);
    }

    /* ======================== HELPERS ======================== */

    private static ComponentHubLogic.LocalPackageStatus mapCompanionStatus(
            PackageManager pm, CompanionPackageVerifier.VerifiedPackage vp) {
        if (vp == null) return ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED;
        switch (vp.status) {
            case OK:
                if (pm != null && !CompanionPackageVerifier.isPackageEnabled(pm, vp.packageName, vp.applicationInfo)) {
                    return ComponentHubLogic.LocalPackageStatus.DISABLED;
                }
                return ComponentHubLogic.LocalPackageStatus.OK;
            case DISABLED:
                return ComponentHubLogic.LocalPackageStatus.DISABLED;
            case SIGNATURE_MISMATCH:
                return ComponentHubLogic.LocalPackageStatus.SIGNATURE_MISMATCH;
            case UID_INVALID:
                return ComponentHubLogic.LocalPackageStatus.UID_INVALID;
            case NOT_INSTALLED:
            case INVALID_ARGS:
            default:
                return ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED;
        }
    }

    private static int safeVersionCode(PackageInfo pi) {
        if (pi == null) return 0;
        long vc = pi.getLongVersionCode();
        if (vc <= 0L) return 0;
        return vc > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) vc;
    }

    private static boolean isCancelled(HttpClient.CancelToken cancel) {
        return cancel != null && cancel.isCancelled();
    }

    private static void notifyStage(Consumer<String> onStage, String stage) {
        if (onStage != null && stage != null) {
            try { onStage.accept(stage); } catch (Throwable ignored) {}
        }
    }

    private static void recordMirrorOk(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
        }
    }

    private static void recordMirrorFail(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
        }
    }

    private static String safeErr(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }
}
