package today.honkai.oronix.gpu;

import android.content.Context;
import android.system.Os;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;

/** Static drivers.json catalog fetcher, disk cache, mirror failover, and SHA-256 verified Host ZIP downloader. */
public final class TurnipRepo {
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_CATALOG_JSON = 2 * 1024 * 1024;
    private static final String CACHE_FILE = "turnip-drivers.json";
    private static final String ETAG_FILE = "turnip-drivers.etag";

    private static volatile long cachedRulesMtime = -1L;
    private static volatile long cachedRulesLen = -1L;
    private static volatile TurnipLogic.DeviceRules cachedRules;

    private TurnipRepo() {}

    interface ProgressCb { void onProgress(long done, long total); }

    public static final class CachedCatalog {
        public final TurnipLogic.DriverCatalog catalog;
        public final boolean fresh;

        CachedCatalog(TurnipLogic.DriverCatalog catalog, boolean fresh) {
            this.catalog = catalog;
            this.fresh = fresh;
        }
    }

    public static CachedCatalog readCachedCatalog(Context app) {
        if (app == null) return null;
        File cache = new File(app.getApplicationContext().getCacheDir(), CACHE_FILE);
        if (!cache.isFile() || cache.length() <= 0 || cache.length() > MAX_CATALOG_JSON) return null;
        try {
            String raw = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
            TurnipLogic.DriverCatalog catalog = TurnipLogic.parseDriversCatalog(raw, I18n.isChinese());
            memoizeRules(cache, catalog.deviceRules);
            return new CachedCatalog(catalog, (System.currentTimeMillis() - cache.lastModified()) < CACHE_TTL_MS);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static TurnipLogic.DeviceRules readCachedDeviceRules(Context ctx) {
        if (ctx == null) return null;
        File cache = new File(ctx.getApplicationContext().getCacheDir(), CACHE_FILE);
        if (!cache.isFile() || cache.length() <= 0 || cache.length() > MAX_CATALOG_JSON) return null;
        TurnipLogic.DeviceRules memo = cachedRules;
        if (memo != null && cache.lastModified() == cachedRulesMtime && cache.length() == cachedRulesLen) return memo;
        CachedCatalog cc = readCachedCatalog(ctx);
        return cc != null ? cc.catalog.deviceRules : null;
    }

    private static void memoizeRules(File cache, TurnipLogic.DeviceRules rules) {
        if (rules != null && cache != null) {
            cachedRules = rules;
            cachedRulesMtime = cache.lastModified();
            cachedRulesLen = cache.length();
        }
    }

    public static TurnipLogic.DriverCatalog fetchCatalogOnline(Context app, String effProxy,
                                                        CachedCatalog cached,
                                                        HttpClient.CancelToken cancel) throws Exception {
        Context a = app.getApplicationContext();
        Proxy proxy = HttpClient.parseProxy(effProxy);
        File cache = new File(a.getCacheDir(), CACHE_FILE);
        File etagFile = new File(a.getCacheDir(), ETAG_FILE);
        String savedEtag = (cached != null && cached.catalog != null) ? PosixFs.readTrimmed(etagFile) : "";
        boolean preferChinese = I18n.isChinese();
        Throwable lastErr = null;

        for (GithubMirrorPolicy.CandidateUrl cand : PrefsStore.githubCandidateUrls(a, TurnipLogic.DRIVERS_MANIFEST_URL, effProxy)) {
            if (cancel != null) cancel.check();
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                HttpClient.FetchTextResult res = HttpClient.fetchSmallTextConditional(
                    a, cand.url, proxy, "application/json, */*;q=0.8",
                    savedEtag.isEmpty() ? null : savedEtag, MAX_CATALOG_JSON, timeout, cancel);
                if (res.notModified && cached != null && cached.catalog != null) {
                    recordMirrorOk(cand);
                    cache.setLastModified(System.currentTimeMillis());
                    if (!res.etag.isEmpty()) writeFileUtf8Atomic(etagFile, res.etag + "\n");
                    return cached.catalog;
                }
                TurnipLogic.DriverCatalog parsed = TurnipLogic.parseDriversCatalog(res.body, preferChinese);
                recordMirrorOk(cand);
                writeFileUtf8Atomic(cache, res.body);
                memoizeRules(cache, parsed.deviceRules);
                if (!res.etag.isEmpty()) writeFileUtf8Atomic(etagFile, res.etag + "\n");
                else etagFile.delete();
                return parsed;
            } catch (Throwable e) {
                if (e instanceof HttpClient.CancelledException || (cancel != null && cancel.isCancelled())) throw e;
                lastErr = e;
                recordMirrorFail(cand);
            }
        }
        if (lastErr instanceof Exception) throw (Exception) lastErr;
        throw new IOException(lastErr != null ? lastErr.getMessage() : I18n.t(S.turnip_fetch_failed));
    }

    /** Downloads a Host Turnip ZIP via mirror failover and verifies its mandatory SHA-256 digest. */
    static File downloadHostZipVerified(Context app, String url, String expectedSha256,
                                        String effProxy, HttpClient.CancelToken cancel,
                                        ProgressCb onProgress) throws Exception {
        return downloadHostZipInternal(app, url, expectedSha256, 0L, "", effProxy, cancel, onProgress, null);
    }

    /** Downloads a SHA-256 verified GPU driver ZIP (Host or Guest) via mirror failover with HTTPS/SSRF candidate filtering. */
    public static File downloadVerifiedZip(Context app, String url, String expectedSha256,
                                           long expectedSize, String assetName, String effProxy,
                                           HttpClient.CancelToken cancel,
                                           InstanceProvisioner.InstallListener progress) throws Exception {
        return downloadHostZipInternal(app, url, expectedSha256, expectedSize, assetName,
            effProxy, cancel, null, progress);
    }

    static void downloadAndInstallHost(Context app, String upstreamRepo, TurnipLogic.DriverAsset asset,
                                       String effProxy, HttpClient.CancelToken cancel,
                                       InstanceProvisioner.InstallListener progress) throws Exception {
        downloadAndInstallHost(app, TurnipLogic.FAMILY_TURNIP, upstreamRepo, asset, effProxy, cancel, progress);
    }

    static void downloadAndInstallHost(Context app, String family, String upstreamRepo, TurnipLogic.DriverAsset asset,
                                       String effProxy, HttpClient.CancelToken cancel,
                                       InstanceProvisioner.InstallListener progress) throws Exception {
        if (asset == null || asset.url.isEmpty()) throw new IOException(I18n.t(S.turnip_op_failed));
        String fam = (family != null && !family.trim().isEmpty()) ? family.trim() : TurnipLogic.FAMILY_TURNIP;
        Context a = app.getApplicationContext();
        File tmpZip = downloadHostZipInternal(a, asset.url, asset.sha256, asset.size, asset.name, effProxy, cancel, null, progress);
        try {
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_extract), 94);
            String defRepo = TurnipLogic.FAMILY_PANVK.equals(fam)
                ? TurnipLogic.PANVK_DEFAULT_REPO : TurnipLogic.TURNIP_DEFAULT_REPO;
            String repo = (upstreamRepo != null && !upstreamRepo.isEmpty()) ? upstreamRepo : defRepo;
            TurnipStore.importHostTurnipZip(a, tmpZip,
                new TurnipStore.TurnipMeta(fam, repo, asset.tag, asset.name, asset.variant, "", ""));
            WaylandServer.clearCachedGpuFlags();
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_done), 100);
        } finally {
            tmpZip.delete();
        }
    }

    private static File downloadHostZipInternal(Context app, String url, String expectedSha256,
                                                long expectedSize, String assetName, String effProxy,
                                                HttpClient.CancelToken cancel, ProgressCb onProgress,
                                                InstanceProvisioner.InstallListener progress) throws Exception {
        String normSha = MirrorLogic.normalizeSha256Digest(expectedSha256);
        if (normSha.isEmpty()) throw new IOException(I18n.t(S.turnip_err_sha256));
        if (expectedSize > TurnipLogic.TURNIP_MAX_BYTES) throw new IOException(I18n.t(S.turnip_err_too_large));
        Context a = app.getApplicationContext();
        Proxy proxy = HttpClient.parseProxy(effProxy);
        List<GithubMirrorPolicy.CandidateUrl> cands = PrefsStore.githubCandidateUrls(a, url, effProxy);
        if (cands.isEmpty()) throw new IOException(I18n.t(S.turnip_op_failed));
        File dst = new File(a.getCacheDir(),
            "turnip-host-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".zip");
        IOException lastErr = null;
        boolean ok = false;
        HttpClient.CancelToken effCancel = cancel != null ? cancel : new HttpClient.CancelToken();
        try {
            for (GithubMirrorPolicy.CandidateUrl cand : cands) {
                if (cancel != null) cancel.check();
                if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", cand.url) != null) {
                    continue;
                }
                dst.delete();
                if (progress != null) {
                    progress.onStage(I18n.t(cand.isMirrored() ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh), 0);
                }
                int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
                final boolean[] tooLarge = { false };
                try {
                    HttpClient.downloadWithRedirects(a, cand.url, dst, proxy, timeout, effCancel, (done, total) -> {
                        if (done > TurnipLogic.TURNIP_MAX_BYTES) { tooLarge[0] = true; effCancel.cancel(); return; }
                        long denom = total > 0 ? total : expectedSize;
                        if (onProgress != null) onProgress.onProgress(done, denom);
                        if (progress != null) {
                            int pct = denom > 0 ? Math.min(84, (int) ((done * 84L) / denom)) : 0;
                            if (pct == 0 && done > 0) pct = 1;
                            String sz = formatSize(done) + (denom > 0 ? (" / " + formatSize(denom)) : "");
                            progress.onStage(I18n.t(S.turnip_stage_downloading,
                                (assetName != null && !assetName.isEmpty()) ? assetName : "turnip.zip", sz), pct);
                        }
                    });
                    if (tooLarge[0] || dst.length() > TurnipLogic.TURNIP_MAX_BYTES) throw new IOException(I18n.t(S.turnip_err_too_large));
                    if (!isZipFile(dst)) throw new IOException(I18n.t(S.distro_err_zip_invalid));
                    if (progress != null) progress.onStage(I18n.t(S.turnip_stage_sha256), 88);
                    if (!normSha.equals(PosixFs.fileSha256(dst))) throw new IOException(I18n.t(S.turnip_err_sha256));
                    recordMirrorOk(cand);
                    ok = true;
                    break;
                } catch (HttpClient.CancelledException ce) {
                    if (tooLarge[0]) throw new IOException(I18n.t(S.turnip_err_too_large));
                    throw ce;
                } catch (IOException ioe) {
                    dst.delete();
                    lastErr = ioe;
                    recordMirrorFail(cand);
                }
            }
            if (!ok) throw lastErr != null ? lastErr : new IOException(I18n.t(S.turnip_op_failed));
            return dst;
        } finally {
            if (!ok) dst.delete();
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

    private static void writeFileUtf8Atomic(File dst, String content) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, "." + dst.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            Os.rename(tmp.getPath(), dst.getPath());
            committed = true;
        } catch (Throwable ignored) {
        } finally {
            if (!committed) tmp.delete();
        }
    }

    static boolean isZipFile(File f) {
        if (f == null || !f.isFile() || f.length() < 4) return false;
        byte[] head = new byte[4];
        try (FileInputStream in = new FileInputStream(f)) {
            return MirrorLogic.isZipHeader(head, in.read(head));
        } catch (IOException e) {
            return false;
        }
    }

    static String formatSize(long bytes) {
        return bytes > 0 ? InstanceStore.formatBytes(bytes) : I18n.t(S.turnip_size_unknown);
    }
}
