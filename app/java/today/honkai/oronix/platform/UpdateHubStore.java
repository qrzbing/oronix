package today.honkai.oronix.platform;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.GuestGpuStore;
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
    private static final String DIRECT_MANIFEST_PREFIX = "release-meta-";
    private static final String[] DIRECT_PACKAGE_IDS = {
        UpdateManifestLogic.ID_ORONIX,
        UpdateManifestLogic.ID_KEYBRIDGE,
        UpdateManifestLogic.ID_USBBRIDGE
    };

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

    public static final class PackageFetchResult {
        public final ManifestFetchStatus status;
        public final UpdateManifestLogic.PackageRelease pkg;
        public final String error;

        public PackageFetchResult(ManifestFetchStatus status,
                                  UpdateManifestLogic.PackageRelease pkg,
                                  String error) {
            this.status = status != null ? status : ManifestFetchStatus.FAILED;
            this.pkg = pkg;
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
        public final boolean catalogV2Verified;
        public final long catalogV2Seq;
        public final String catalogV2GeneratedAt;
        public final GuestGpuStore.InstalledPack currentGuestPack;
        public final int missingWsiInstanceCount;
        public final int installedPackCount;
        public final String recommendedChannelId;
        public final String recommendedChannelName;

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
            this(hostGpuMode, hasHostFile, hostTripped, sysVkEligible, sysVkTripped,
                guestTurnipCount, totalInstanceCount, globalDefaultGuest,
                false, 0L, "", null, 0, 0, "", "");
        }

        public GpuSummaryInfo(String hostGpuMode, boolean hasHostFile, boolean hostTripped,
                              boolean sysVkEligible, boolean sysVkTripped,
                              int guestTurnipCount, int totalInstanceCount,
                              TurnipLogic.InstalledGuestInfo globalDefaultGuest,
                              boolean catalogV2Verified, long catalogV2Seq, String catalogV2GeneratedAt,
                              GuestGpuStore.InstalledPack currentGuestPack,
                              int missingWsiInstanceCount, int installedPackCount,
                              String recommendedChannelId, String recommendedChannelName) {
            this.hostGpuMode = hostGpuMode != null ? hostGpuMode : GuestConfigLogic.HOST_GPU_MODE_AUTO;
            this.hasHostFile = hasHostFile;
            this.hostTripped = hostTripped;
            this.sysVkEligible = sysVkEligible;
            this.sysVkTripped = sysVkTripped;
            this.guestTurnipCount = Math.max(0, guestTurnipCount);
            this.totalInstanceCount = Math.max(0, totalInstanceCount);
            this.globalDefaultGuest = globalDefaultGuest;
            this.catalogV2Verified = catalogV2Verified;
            this.catalogV2Seq = Math.max(0L, catalogV2Seq);
            this.catalogV2GeneratedAt = catalogV2GeneratedAt != null ? catalogV2GeneratedAt : "";
            this.currentGuestPack = currentGuestPack;
            this.missingWsiInstanceCount = Math.max(0, missingWsiInstanceCount);
            this.installedPackCount = Math.max(0, installedPackCount);
            this.recommendedChannelId = recommendedChannelId != null ? recommendedChannelId : "";
            this.recommendedChannelName = recommendedChannelName != null ? recommendedChannelName : "";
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
        public final GpuCatalogLogic.OneTapGpuPlan gpuPlanV2;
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
                           GpuCatalogLogic.OneTapGpuPlan gpuPlanV2,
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
            this.gpuPlanV2 = gpuPlanV2;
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

    /** Reads and validates the cached {@code <filesDir>/updates-v1.json} manifest via {@code O_NOFOLLOW}, or {@code null} if absent/invalid. */
    public static UpdateManifestLogic.UpdateManifest readCachedManifest(Context ctx) {
        if (ctx == null) return null;
        File f = manifestFile(ctx.getApplicationContext());
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = readPrivateTextNoFollow(f, UpdateManifestLogic.MAX_MANIFEST_BYTES);
        }
        if (raw == null) return null;
        try {
            return UpdateManifestLogic.parse(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readCachedEtag(Context app) {
        File ef = etagFile(app);
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = readPrivateTextNoFollow(ef, 4096);
        }
        return raw != null ? MirrorLogic.sanitizeHeaderValue(raw.trim()) : "";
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

    private static File directManifestFile(Context app, String id) {
        return new File(app.getFilesDir(), DIRECT_MANIFEST_PREFIX + id + ".json");
    }

    private static File directEtagFile(Context app, String id) {
        return new File(app.getFilesDir(), DIRECT_MANIFEST_PREFIX + id + ".etag");
    }

    /** Reads a private regular file via {@code O_RDONLY | O_NOFOLLOW} up to {@code maxBytes}, or {@code null}. */
    private static String readPrivateTextNoFollow(File f, int maxBytes) {
        if (f == null || maxBytes <= 0) return null;
        FileDescriptor fd = null;
        try {
            fd = Os.open(f.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L || st.st_size > maxBytes) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) st.st_size);
            byte[] buf = new byte[Math.min(4096, maxBytes)];
            int total = 0;
            while (true) {
                int n = Os.read(fd, buf, 0, buf.length);
                if (n <= 0) break;
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.size() > 0 ? new String(out.toByteArray(), StandardCharsets.UTF_8) : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Reads and validates the cached per-component {@code <filesDir>/release-meta-<id>.json}
     * manifest via {@code O_NOFOLLOW}, or {@code null} if absent, unsupported, or invalid.
     */
    public static UpdateManifestLogic.PackageRelease readCachedDirectPackage(Context ctx, String id) {
        if (ctx == null || id == null) return null;
        String url = UpdateManifestLogic.releaseMetaUrlForId(id);
        String expectedPkg = UpdateManifestLogic.expectedPackageNameForId(id);
        if (url.isEmpty() || expectedPkg.isEmpty()) return null;
        File f = directManifestFile(ctx.getApplicationContext(), id);
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = readPrivateTextNoFollow(f, UpdateManifestLogic.MAX_SINGLE_MANIFEST_BYTES);
        }
        if (raw == null) return null;
        try {
            return UpdateManifestLogic.parseSinglePackageManifest(raw, id, expectedPkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readCachedDirectEtag(Context app, String id) {
        File ef = directEtagFile(app, id);
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = readPrivateTextNoFollow(ef, 4096);
        }
        return raw != null ? MirrorLogic.sanitizeHeaderValue(raw.trim()) : "";
    }

    private static void saveDirectPackageAtomic(Context app, String id, String body, String etag)
            throws IOException {
        File mf = directManifestFile(app, id);
        File ef = directEtagFile(app, id);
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

    private static void saveDirectEtagOnlyBestEffort(Context app, String id, String etag) {
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        if (cleanEtag.isEmpty()) return;
        synchronized (MANIFEST_LOCK) {
            try {
                PosixFs.writePrivateTextIfChanged(directEtagFile(app, id), cleanEtag + "\n", 0600);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Fetches a single component's per-repository {@code release-meta/release-manifest.json}
     * with proxy, GitHub mirror failover, PAT, conditional {@code If-None-Match} ETag, and strict
     * size/schema/id/packageName validation. HTTP 404 is treated gracefully as
     * {@link ManifestFetchStatus#NOT_PUBLISHED_404}.
     */
    public static PackageFetchResult fetchDirectPackageOnline(Context ctx, String id,
                                                              HttpClient.CancelToken cancel) {
        if (ctx == null) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, null, "Context is null");
        }
        String url = UpdateManifestLogic.releaseMetaUrlForId(id);
        String expectedPkg = UpdateManifestLogic.expectedPackageNameForId(id);
        if (url.isEmpty() || expectedPkg.isEmpty()) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, null, "Unsupported component id: " + id);
        }
        Context app = ctx.getApplicationContext();
        UpdateManifestLogic.PackageRelease cached = readCachedDirectPackage(app, id);
        if (cancel != null && cancel.isCancelled()) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
        }

        String savedEtag = cached != null ? readCachedDirectEtag(app, id) : "";
        String effProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(effProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(app, url, effProxy);
        if (candidates.isEmpty()) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, cached, "No candidate URL");
        }

        boolean sawMirror404 = false;
        String lastErr = "";
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null && cancel.isCancelled()) {
                return new PackageFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
            }
            if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", cand.url) != null) {
                continue;
            }
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                HttpClient.FetchTextResult res = HttpClient.fetchSmallTextConditional(
                    app, cand.url, proxy, "application/json, */*;q=0.8",
                    savedEtag.isEmpty() ? null : savedEtag,
                    UpdateManifestLogic.MAX_SINGLE_MANIFEST_BYTES, timeout, cancel);
                if (res.notModified && cached != null) {
                    recordMirrorOk(cand);
                    saveDirectEtagOnlyBestEffort(app, id, res.etag);
                    return new PackageFetchResult(ManifestFetchStatus.NOT_MODIFIED, cached, "");
                }
                UpdateManifestLogic.PackageRelease parsed =
                    UpdateManifestLogic.parseSinglePackageManifest(res.body, id, expectedPkg);
                saveDirectPackageAtomic(app, id, res.body, res.etag);
                recordMirrorOk(cand);
                return new PackageFetchResult(ManifestFetchStatus.UPDATED, parsed, "");
            } catch (HttpClient.CancelledException ce) {
                return new PackageFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
            } catch (HttpClient.HttpStatusException hse) {
                if (hse.statusCode == 404) {
                    if (!cand.isMirrored()) {
                        return new PackageFetchResult(ManifestFetchStatus.NOT_PUBLISHED_404, cached, "");
                    }
                    sawMirror404 = true;
                    continue;
                }
                lastErr = safeErr(hse);
                recordMirrorFail(cand);
            } catch (Throwable t) {
                if (cancel != null && cancel.isCancelled()) {
                    return new PackageFetchResult(ManifestFetchStatus.FAILED, cached, I18n.t(S.distro_err_cancelled));
                }
                lastErr = safeErr(t);
                recordMirrorFail(cand);
            }
        }
        if (sawMirror404) {
            return new PackageFetchResult(ManifestFetchStatus.NOT_PUBLISHED_404, cached, "");
        }
        return new PackageFetchResult(
            ManifestFetchStatus.FAILED, cached,
            lastErr.isEmpty() ? ("Failed to fetch release-meta for " + id) : lastErr);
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
        UpdateManifestLogic.PackageRelease directOronix = readCachedDirectPackage(app, UpdateManifestLogic.ID_ORONIX);
        UpdateManifestLogic.PackageRelease directKb = readCachedDirectPackage(app, UpdateManifestLogic.ID_KEYBRIDGE);
        UpdateManifestLogic.PackageRelease directUsb = readCachedDirectPackage(app, UpdateManifestLogic.ID_USBBRIDGE);
        UpdateManifestLogic.PackageRelease effOronix = UpdateManifestLogic.selectPreferredPackageRelease(
            directOronix, manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_ORONIX) : null);
        UpdateManifestLogic.PackageRelease effKb = UpdateManifestLogic.selectPreferredPackageRelease(
            directKb, manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_KEYBRIDGE) : null);
        UpdateManifestLogic.PackageRelease effUsb = UpdateManifestLogic.selectPreferredPackageRelease(
            directUsb, manifest != null ? manifest.packageRelease(UpdateManifestLogic.ID_USBBRIDGE) : null);
        boolean manifestPublished = manifest != null
            || directOronix != null || directKb != null || directUsb != null;
        long lastCheckMs = PrefsStore.getLastUpdateCheckMs(app);

        /* 1. Oronix Host App */
        PackageInfo selfPi = CompanionPackageVerifier.getPackageInfoCompat(pm, app.getPackageName(), 0);
        int hostVersionCode = safeVersionCode(selfPi);
        String hostVersionName = (selfPi != null && selfPi.versionName != null) ? selfPi.versionName : "";
        ComponentHubLogic.ComponentStatus selfStatus = ComponentHubLogic.evaluateSelfApp(
            hostVersionCode, hostVersionName,
            effOronix,
            skipped, zh);

        /* 2. Oronix KeyBridge Companion */
        CompanionPackageVerifier.VerifiedPackage kbVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.KEYBRIDGE_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus kbLoc = mapCompanionStatus(pm, kbVp);
        int kbCode = safeVersionCode(kbVp.packageInfo);
        String kbName = (kbVp.packageInfo != null && kbVp.packageInfo.versionName != null)
            ? kbVp.packageInfo.versionName : "";
        int kbProtoVer = readMetaPositiveInt(
            kbVp.packageInfo, "today.honkai.oronix.keybridge.PROTOCOL_VERSION");
        ComponentHubLogic.ComponentStatus kbStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, kbLoc,
            kbCode, kbName,
            kbProtoVer,
            false,
            hostVersionCode,
            UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION,
            effKb,
            skipped, zh);

        /* 2b. Oronix UsbBridge Companion */
        CompanionPackageVerifier.VerifiedPackage usbVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.USBBRIDGE_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus usbLoc = mapCompanionStatus(pm, usbVp);
        int usbCode = safeVersionCode(usbVp.packageInfo);
        String usbName = (usbVp.packageInfo != null && usbVp.packageInfo.versionName != null)
            ? usbVp.packageInfo.versionName : "";
        int usbProtoVer = readMetaPositiveInt(
            usbVp.packageInfo, "today.honkai.oronix.usbbridge.PROTOCOL_VERSION");
        ComponentHubLogic.ComponentStatus usbStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_USBBRIDGE, usbLoc,
            usbCode, usbName,
            usbProtoVer,
            false,
            hostVersionCode,
            UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION,
            effUsb,
            skipped, zh);

        /* 3. Aquicast Web Client */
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

        /* 5. GPU Drivers (Catalog v2 + Host v2 meta + zero-Nix /run/oronix/gpu Guest packs) */
        GpuCatalogLogic.CatalogV2 catalogV2 = TurnipRepo.readCachedCatalogV2(app);
        boolean catalogV2Verified = TurnipRepo.hasVerifiedCachedCatalogV2(app);
        long catalogV2Seq = (catalogV2Verified && catalogV2 != null) ? catalogV2.catalogSeq : 0L;
        String catalogV2GeneratedAt = (catalogV2Verified && catalogV2 != null) ? catalogV2.generatedAt : "";
        GpuCatalogLogic.DeviceMatchResult gpuMatch = GpuCatalogLogic.matchDevice(
            catalogV2, GpuDeviceProbe.probeV2Input(GpuDeviceProbe.cachedGpuRenderer()));
        int sdkInt = Build.VERSION.SDK_INT;
        String hostGpuMode = PrefsStore.getHostGpuMode(app);
        File hostDriverFile = TurnipStore.hostTurnipFile(app);
        boolean hasHostFile = hostDriverFile != null && hostDriverFile.isFile()
            && !PosixFs.isSymlink(hostDriverFile) && hostDriverFile.length() > 0L;
        TurnipStore.InstalledHostInfo hostInfo = hasHostFile ? TurnipStore.readHostMeta(app) : null;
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
        if (hostCustomMode && hasHostFile && !preferSysVkOverCustom && hostInfo != null
                && !hostInfo.isCustomLocal() && !hostInfo.channel.isEmpty()
                && catalogV2Verified && catalogV2 != null) {
            GpuCatalogLogic.ChannelUpdateResult hostUpd = GpuCatalogLogic.findChannelUpdate(
                catalogV2, hostInfo.channel, hostInfo.version, hostInfo.assetSha256,
                GpuCatalogLogic.TARGET_HOST, sdkInt, hostVersionCode);
            if (hostUpd.updateAvailable) {
                hostNeedsUpdate = true;
                hostAvailableTag = hostUpd.latestVersion;
            }
        }

        GuestGpuStore.InstalledPack currentGuestPack = GuestGpuStore.readCurrentPack(app);
        List<GuestGpuStore.InstalledPack> installedPacks = GuestGpuStore.listInstalledPacks(app);
        TurnipLogic.InstalledGuestInfo globalDefaultGuest = currentGuestPack != null
            ? currentGuestPack.toLegacyGuestInfo(true) : null;

        int guestInstalledCount = 0;
        int guestOutdatedCount = 0;
        int missingWsiCount = 0;
        boolean hasAnyGuestConsumer = false;
        String guestAvailableTag = "";
        Set<String> checkedGuestPackIds = new HashSet<>();

        String globalVkIcd = PrefsStore.getVkIcd(app);
        for (Instance inst : nixInstances) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            if (!customIcd.isEmpty()) continue;

            String explicitMode = GuestConfigLogic.normalizeExplicitGuestGpuMode(inst.guestGpuMode);
            String pinnedId = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
            boolean hasPinnedPackId = GpuCatalogLogic.isValidPackId(pinnedId);
            String instGpuMode = !explicitMode.isEmpty()
                ? explicitMode
                : GuestConfigLogic.resolveLegacyGuestGpuMode("", inst.effectiveBaseProfile(), hasPinnedPackId);
            if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(instGpuMode)) continue;

            GuestGpuStore.InstalledPack configuredPack;
            if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(instGpuMode)) {
                configuredPack = hasPinnedPackId ? GuestGpuStore.readPack(app, pinnedId) : null;
            } else {
                hasAnyGuestConsumer = true;
                configuredPack = currentGuestPack;
            }

            if (configuredPack != null) {
                GuestGpuStore.WsiLibCheckResult wsi = GuestGpuStore.checkInstanceWsiLibs(app, inst);
                if (wsi.ready) {
                    guestInstalledCount++;
                } else {
                    missingWsiCount++;
                }
                if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(instGpuMode)
                        && catalogV2Verified && catalogV2 != null
                        && !configuredPack.isCustomLocal()
                        && !configuredPack.channel.isEmpty()
                        && checkedGuestPackIds.add(configuredPack.packId)) {
                    GpuCatalogLogic.ChannelUpdateResult pinnedUpd = GpuCatalogLogic.findChannelUpdate(
                        catalogV2, configuredPack.channel, configuredPack.version, configuredPack.assetSha256,
                        GpuCatalogLogic.TARGET_GUEST, sdkInt, hostVersionCode);
                    if (pinnedUpd.updateAvailable) {
                        guestOutdatedCount++;
                        if (guestAvailableTag.isEmpty()) guestAvailableTag = pinnedUpd.latestVersion;
                    }
                }
            }
        }

        if (currentGuestPack != null && !currentGuestPack.isCustomLocal()
                && !currentGuestPack.channel.isEmpty()
                && catalogV2Verified && catalogV2 != null
                && checkedGuestPackIds.add(currentGuestPack.packId)) {
            GpuCatalogLogic.ChannelUpdateResult globalUpd = GpuCatalogLogic.findChannelUpdate(
                catalogV2, currentGuestPack.channel, currentGuestPack.version, currentGuestPack.assetSha256,
                GpuCatalogLogic.TARGET_GUEST, sdkInt, hostVersionCode);
            if (globalUpd.updateAvailable) {
                guestOutdatedCount++;
                if (!globalUpd.latestVersion.isEmpty()) guestAvailableTag = globalUpd.latestVersion;
            }
        }

        String recChannelId = gpuMatch.supported ? gpuMatch.channelId : "";
        String recChannelName = !recChannelId.isEmpty()
            ? GpuCatalogLogic.channelDisplayName(catalogV2, recChannelId) : "";
        GpuSummaryInfo gpuSummary = new GpuSummaryInfo(
            hostGpuMode, hasHostFile, hostTripped, sysVkFeature, sysVkTripped,
            guestInstalledCount, allInstances.size(), globalDefaultGuest,
            catalogV2Verified, catalogV2Seq, catalogV2GeneratedAt,
            currentGuestPack, missingWsiCount, installedPacks.size(),
            recChannelId, recChannelName);

        GpuCatalogLogic.InstalledDriverState hostDriverState = hostInfo != null
            ? hostInfo.toDriverState()
            : (hasHostFile
                ? new GpuCatalogLogic.InstalledDriverState(true, "", "", "", true)
                : GpuCatalogLogic.InstalledDriverState.none());
        GpuCatalogLogic.InstalledDriverState globalGuestState = currentGuestPack != null
            ? currentGuestPack.toDriverState()
            : GpuCatalogLogic.InstalledDriverState.none();
        GpuCatalogLogic.OneTapGpuPlan gpuPlanV2 = GpuCatalogLogic.planOneTapGpu(
            catalogV2,
            new GpuCatalogLogic.OneTapGpuInput(
                gpuMatch, hostGpuMode, sdkInt, hostVersionCode,
                sysVkFeature, sysVkTripped, hostTripped,
                hostDriverState, globalGuestState,
                hasAnyGuestConsumer, missingWsiCount > 0));

        if (hostAvailableTag.isEmpty() && gpuPlanV2.targetHostRelease != null) {
            hostAvailableTag = gpuPlanV2.targetHostRelease.tag;
        }
        if (guestAvailableTag.isEmpty() && gpuPlanV2.targetGuestRelease != null) {
            guestAvailableTag = gpuPlanV2.targetGuestRelease.tag;
        }
        String hostInstalledTag;
        if (hostInfo != null) {
            hostInstalledTag = !hostInfo.version.isEmpty() ? hostInfo.version
                : (!hostInfo.tag.isEmpty() ? hostInfo.tag
                    : (!hostInfo.channel.isEmpty() ? hostInfo.channel : "custom"));
        } else if (gpuPlanV2.hostAlreadySysVk) {
            hostInstalledTag = "System Vulkan";
        } else {
            hostInstalledTag = "";
        }
        boolean hasMissingHost = gpuPlanV2.needsHostAction && !gpuPlanV2.hostActionIsUpdate;
        boolean hasMissingGuest = gpuPlanV2.needsGuestAction && !gpuPlanV2.guestActionIsUpdate;
        boolean hasNoCatalogGap = gpuPlanV2.actionType == GpuCatalogLogic.OneTapActionType.NO_CATALOG
            && gpuMatch.supported
            && !GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostGpuMode)
            && ((!hasHostFile && !sysVkEligible) || (hasAnyGuestConsumer && currentGuestPack == null));
        boolean hasSetupGap = hasMissingHost || hasMissingGuest || missingWsiCount > 0 || hasNoCatalogGap;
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
            selfStatus, kbStatus, usbStatus, aquicastStatus, gpuStatus, baseStatus, compatStatus);
        ComponentHubLogic.HubSummary summary = ComponentHubLogic.summarize(components, dismissedFp);

        HubSnapshot snap = new HubSnapshot(
            components, summary, manifest, lastCheckMs, nixInstances.size(),
            outdatedBaseIds, unknownBaseIds, manifestPublished, gpuPlanV2, gpuSummary, baseEntries);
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
                    if (!TurnipRepo.isCachedCatalogV2Fresh(app)) {
                        TurnipRepo.fetchCatalogV2(app, false, (HttpClient.CancelToken) null, null);
                    }
                } catch (Throwable ignored) {}
                try {
                    TemplateStore.refreshCatalog(app, null);
                } catch (Throwable ignored) {}

                /* Tier 2 update metadata refreshes (zero binary downloads). */
                boolean needLegacyManifest = hasAnyNixInstance(app);
                try {
                    PackageFetchResult selfRes = fetchDirectPackageOnline(app, UpdateManifestLogic.ID_ORONIX, null);
                    if (selfRes.status == ManifestFetchStatus.NOT_PUBLISHED_404
                            || selfRes.status == ManifestFetchStatus.FAILED) {
                        needLegacyManifest = true;
                    }
                } catch (Throwable ignored) {
                    needLegacyManifest = true;
                }
                PackageManager pm = app.getPackageManager();
                if (CompanionPackageVerifier.getPackageInfoCompat(pm, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 0) != null) {
                    try {
                        PackageFetchResult kbRes = fetchDirectPackageOnline(app, UpdateManifestLogic.ID_KEYBRIDGE, null);
                        if (kbRes.status == ManifestFetchStatus.NOT_PUBLISHED_404
                                || kbRes.status == ManifestFetchStatus.FAILED) {
                            needLegacyManifest = true;
                        }
                    } catch (Throwable ignored) {
                        needLegacyManifest = true;
                    }
                }
                if (CompanionPackageVerifier.getPackageInfoCompat(pm, UpdateManifestLogic.USBBRIDGE_PACKAGE, 0) != null) {
                    try {
                        PackageFetchResult usbRes = fetchDirectPackageOnline(app, UpdateManifestLogic.ID_USBBRIDGE, null);
                        if (usbRes.status == ManifestFetchStatus.NOT_PUBLISHED_404
                                || usbRes.status == ManifestFetchStatus.FAILED) {
                            needLegacyManifest = true;
                        }
                    } catch (Throwable ignored) {
                        needLegacyManifest = true;
                    }
                }
                if (needLegacyManifest) {
                    try {
                        fetchManifestOnline(app, null);
                    } catch (Throwable ignored) {}
                }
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

        /* 1. Per-component single-hop release-meta + legacy updates-v1.json fallback & base.rev. */
        if (isCancelled(cancel)) {
            cancelled = true;
        } else {
            notifyStage(onStage, STAGE_MANIFEST);
            Map<String, PackageFetchResult> directResults = new LinkedHashMap<>();
            boolean allDirectSucceeded = true;
            for (String id : DIRECT_PACKAGE_IDS) {
                if (isCancelled(cancel)) {
                    cancelled = true;
                    break;
                }
                PackageFetchResult pr = fetchDirectPackageOnline(app, id, cancel);
                if (isCancelled(cancel)) {
                    cancelled = true;
                    break;
                }
                directResults.put(id, pr);
                if (pr.status == ManifestFetchStatus.UPDATED) {
                    anyUpdated = true;
                } else if (pr.status != ManifestFetchStatus.NOT_MODIFIED) {
                    allDirectSucceeded = false;
                }
            }

            ManifestFetchResult mr = null;
            if (!cancelled) {
                if (isCancelled(cancel)) {
                    cancelled = true;
                } else {
                    mr = fetchManifestOnline(app, cancel);
                    if (isCancelled(cancel)) {
                        cancelled = true;
                    } else if (mr.status == ManifestFetchStatus.UPDATED) {
                        anyUpdated = true;
                    }
                }
            }

            if (!cancelled) {
                boolean legacyOk = mr != null
                    && (mr.status == ManifestFetchStatus.UPDATED
                        || mr.status == ManifestFetchStatus.NOT_MODIFIED);
                for (String id : DIRECT_PACKAGE_IDS) {
                    PackageFetchResult pr = directResults.get(id);
                    if (pr != null && pr.status == ManifestFetchStatus.FAILED) {
                        UpdateManifestLogic.PackageRelease fallback =
                            (legacyOk && mr.manifest != null) ? mr.manifest.packageRelease(id) : null;
                        boolean fallbackSucceeded = fallback != null && fallback.versionCode > 0;
                        if (!fallbackSucceeded) {
                            String msg = !pr.error.isEmpty() ? pr.error : "release-meta fetch failed";
                            errors.put(STAGE_MANIFEST + ":" + id, msg);
                            failureSummaries.add(id + " release-meta: " + msg);
                        }
                    }
                }
                if (mr != null && mr.status == ManifestFetchStatus.FAILED) {
                    boolean legacyNeeded = !allDirectSucceeded || hasAnyNixInstance(app);
                    if (legacyNeeded) {
                        String msg = !mr.error.isEmpty() ? mr.error : "manifest fetch failed";
                        errors.put(STAGE_MANIFEST, msg);
                        failureSummaries.add("updates-v1.json: " + msg);
                    }
                }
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

        /* 3. Signed GPU driver catalog v2 (Era-Nova/oronix-gpu) */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_GPU_CATALOG);
                try {
                    boolean hadVerified = TurnipRepo.hasVerifiedCachedCatalogV2(app);
                    GpuCatalogLogic.CatalogV2 prev = hadVerified ? TurnipRepo.readCachedCatalogV2(app) : null;
                    long prevSeq = prev != null ? prev.catalogSeq : 0L;
                    String prevGen = prev != null ? prev.generatedAt : "";
                    GpuCatalogLogic.CatalogV2 online = TurnipRepo.fetchCatalogV2(app, true, cancel, null);
                    if (online != null && (!hadVerified
                            || online.catalogSeq != prevSeq
                            || !online.generatedAt.equals(prevGen))) {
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
                        failureSummaries.add("oronix-gpu catalog: " + msg);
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

    private static boolean hasAnyNixInstance(Context app) {
        if (app == null) return false;
        try {
            for (Instance inst : InstanceStore.list(app)) {
                if (inst != null && new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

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

    private static int readMetaPositiveInt(PackageInfo pi, String key) {
        if (pi == null || pi.applicationInfo == null || key == null || key.isEmpty()) return 0;
        Bundle meta = pi.applicationInfo.metaData;
        if (meta == null || !meta.containsKey(key)) return 0;
        try {
            int val = meta.getInt(key, 0);
            if (val > 0) return val;
            String raw = meta.getString(key);
            if (raw != null && !raw.trim().isEmpty()) {
                int parsed = Integer.parseInt(raw.trim());
                return parsed > 0 ? parsed : 0;
            }
        } catch (Throwable ignored) {}
        return 0;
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
