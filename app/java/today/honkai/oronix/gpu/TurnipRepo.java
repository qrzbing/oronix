package today.honkai.oronix.gpu;

import android.content.Context;
import android.system.Os;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Signed GPU Catalog v2 repository (ECDSA P-256 verified disk cache + bundled rules seed +
 * official-URL streaming SHA-256 pack downloader) with legacy v1 compatibility adapters for Stage 3.
 */
public final class TurnipRepo {
    private static final String TAG = "OronixGPU";
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_CATALOG_JSON = 2 * 1024 * 1024;
    private static final int MAX_SIG_BYTES = 4096;

    /* Catalog v2 persistent signed cache under <filesDir> */
    private static final String CATALOG_V2_FILE = "gpu-catalog-v2.json";
    private static final String CATALOG_V2_SIG_FILE = "gpu-catalog-v2.sig";
    private static final String CATALOG_V2_ETAG_FILE = "gpu-catalog-v2.etag";
    private static final String SEED_ASSET_PATH = "gpu/rules-seed.json";
    private static final Object CATALOG_V2_LOCK = new Object();

    /* Legacy v1 cache under <cacheDir> (kept compiling until Stage 3 removes legacy callers) */
    private static final String CACHE_FILE = "turnip-drivers.json";
    private static final String ETAG_FILE = "turnip-drivers.etag";

    private static volatile GpuCatalogLogic.CatalogV2 cachedSeedV2;
    private static volatile GpuCatalogLogic.CatalogV2 cachedVerifiedV2;
    private static volatile long cachedV2JsonMtime = -1L;
    private static volatile long cachedV2JsonLen = -1L;
    private static volatile long cachedV2SigMtime = -1L;
    private static volatile long cachedV2SigLen = -1L;

    private static volatile long cachedRulesMtime = -1L;
    private static volatile long cachedRulesLen = -1L;
    private static volatile TurnipLogic.DeviceRules cachedRules;

    private TurnipRepo() {}

    interface ProgressCb { void onProgress(long done, long total); }

    /** Progress callback for Catalog v2 metadata fetches and official release pack downloads. */
    public interface ProgressCallback {
        void onProgress(long done, long total);
        default void onStage(String stage) {}
    }

    public static final class CachedCatalog {
        public final TurnipLogic.DriverCatalog catalog;
        public final boolean fresh;

        CachedCatalog(TurnipLogic.DriverCatalog catalog, boolean fresh) {
            this.catalog = catalog;
            this.fresh = fresh;
        }
    }

    private static final class FetchBytesResult {
        final boolean notModified;
        final byte[] bytes;
        final String etag;

        FetchBytesResult(boolean notModified, byte[] bytes, String etag) {
            this.notModified = notModified;
            this.bytes = bytes != null ? bytes : new byte[0];
            this.etag = etag != null ? etag : "";
        }
    }

    /* ======================== 1. SIGNED CATALOG V2 REPOSITORY ======================== */

    /** Reads and parses the offline bundled {@code assets/gpu/rules-seed.json} (memoized). */
    public static GpuCatalogLogic.CatalogV2 readSeedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 memo = cachedSeedV2;
        if (memo != null) return memo;
        if (ctx == null) return null;
        try {
            byte[] raw = PosixFs.readAssetBytes(ctx.getApplicationContext(), SEED_ASSET_PATH);
            if (raw == null || raw.length == 0 || raw.length > GpuCatalogLogic.MAX_CATALOG_BYTES) {
                return null;
            }
            GpuCatalogLogic.CatalogV2 parsed =
                GpuCatalogLogic.parseCatalog(new String(raw, StandardCharsets.UTF_8));
            cachedSeedV2 = parsed;
            return parsed;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to parse bundled " + SEED_ASSET_PATH, t);
            return null;
        }
    }

    private static GpuCatalogLogic.CatalogV2 readVerifiedDiskCatalogV2(Context ctx) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        File filesDir = app.getFilesDir();
        File jsonFile = new File(filesDir, CATALOG_V2_FILE);
        File sigFile = new File(filesDir, CATALOG_V2_SIG_FILE);
        synchronized (CATALOG_V2_LOCK) {
            if (!jsonFile.isFile() || PosixFs.isSymlink(jsonFile)
                    || !sigFile.isFile() || PosixFs.isSymlink(sigFile)) {
                return null;
            }
            long jsonLen = jsonFile.length();
            long sigLen = sigFile.length();
            if (jsonLen <= 0L || jsonLen > GpuCatalogLogic.MAX_CATALOG_BYTES
                    || sigLen <= 0L || sigLen > MAX_SIG_BYTES) {
                return null;
            }
            long jsonMtime = jsonFile.lastModified();
            long sigMtime = sigFile.lastModified();
            GpuCatalogLogic.CatalogV2 memo = cachedVerifiedV2;
            if (memo != null && jsonMtime == cachedV2JsonMtime && jsonLen == cachedV2JsonLen
                    && sigMtime == cachedV2SigMtime && sigLen == cachedV2SigLen) {
                return memo;
            }
            try {
                byte[] jsonBytes = Files.readAllBytes(jsonFile.toPath());
                String sigText = new String(Files.readAllBytes(sigFile.toPath()), StandardCharsets.UTF_8).trim();
                if (!GpuCatalogLogic.verifyCatalogSignature(jsonBytes, sigText)) {
                    String warn = "SECURITY: Cached GPU Catalog v2 signature verification failed; falling back to bundled rules seed";
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    cachedVerifiedV2 = null;
                    cachedV2JsonMtime = -1L;
                    cachedV2JsonLen = -1L;
                    cachedV2SigMtime = -1L;
                    cachedV2SigLen = -1L;
                    return null;
                }
                GpuCatalogLogic.CatalogV2 parsed =
                    GpuCatalogLogic.parseCatalog(new String(jsonBytes, StandardCharsets.UTF_8));
                cachedVerifiedV2 = parsed;
                cachedV2JsonMtime = jsonMtime;
                cachedV2JsonLen = jsonLen;
                cachedV2SigMtime = sigMtime;
                cachedV2SigLen = sigLen;
                return parsed;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read verified cached GPU Catalog v2", t);
                cachedVerifiedV2 = null;
                return null;
            }
        }
    }

    /**
     * Returns the verified on-disk Catalog v2 (re-verifying its ECDSA P-256 signature against
     * the cached {@code .sig} whenever files change), transparently falling back to
     * {@link #readSeedCatalogV2(Context)} if missing or corrupt.
     */
    public static GpuCatalogLogic.CatalogV2 readCachedCatalogV2(Context ctx) {
        if (ctx == null) return null;
        GpuCatalogLogic.CatalogV2 verified = readVerifiedDiskCatalogV2(ctx);
        return verified != null ? verified : readSeedCatalogV2(ctx);
    }

    /** Returns true when a signature-verified full online Catalog v2 is cached on disk. */
    public static boolean hasVerifiedCachedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 verified = readVerifiedDiskCatalogV2(ctx);
        return verified != null && !verified.isRulesSeedOnly();
    }

    /** Returns the mtime (ms) of the verified on-disk Catalog v2, or {@code 0} if absent. */
    public static long cachedCatalogV2MtimeMs(Context ctx) {
        if (ctx == null || readVerifiedDiskCatalogV2(ctx) == null) return 0L;
        File jsonFile = new File(ctx.getApplicationContext().getFilesDir(), CATALOG_V2_FILE);
        return jsonFile.isFile() ? jsonFile.lastModified() : 0L;
    }

    /** Returns true when a verified on-disk Catalog v2 exists and is within the freshness TTL. */
    public static boolean isCachedCatalogV2Fresh(Context ctx) {
        long mtime = cachedCatalogV2MtimeMs(ctx);
        return mtime > 0L && (System.currentTimeMillis() - mtime) < CACHE_TTL_MS;
    }

    /**
     * Fetches {@code catalog/v2/index.json} and {@code catalog/v2/index.json.sig} over Oronix's
     * mirror/direct failover chain with ETag support, strictly verifying the ECDSA P-256 signature
     * BEFORE parsing or atomically persisting to {@code <filesDir>/gpu-catalog-v2.{json,sig}}.
     */
    public static GpuCatalogLogic.CatalogV2 fetchCatalogV2(Context ctx,
                                                         boolean force,
                                                         AtomicBoolean cancel,
                                                         ProgressCallback progress) throws IOException {
        return fetchCatalogV2Internal(ctx, force, wrapCancel(cancel), progress);
    }

    /** {@link HttpClient.CancelToken} overload allowing immediate HTTP socket abort on cancel. */
    public static GpuCatalogLogic.CatalogV2 fetchCatalogV2(Context ctx,
                                                         boolean force,
                                                         HttpClient.CancelToken cancel,
                                                         ProgressCallback progress) throws IOException {
        return fetchCatalogV2Internal(ctx, force, cancel, progress);
    }

    private static GpuCatalogLogic.CatalogV2 fetchCatalogV2Internal(Context ctx,
                                                                  boolean force,
                                                                  HttpClient.CancelToken cancelTok,
                                                                  ProgressCallback progress) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_fetch_failed));
        if (cancelTok != null) cancelTok.check();

        Context a = ctx.getApplicationContext();
        File filesDir = a.getFilesDir();
        File jsonFile = new File(filesDir, CATALOG_V2_FILE);
        File sigFile = new File(filesDir, CATALOG_V2_SIG_FILE);
        File etagFile = new File(filesDir, CATALOG_V2_ETAG_FILE);

        GpuCatalogLogic.CatalogV2 cached = readVerifiedDiskCatalogV2(a);
        if (!force && cached != null && !cached.isRulesSeedOnly()
                && (System.currentTimeMillis() - jsonFile.lastModified()) < CACHE_TTL_MS) {
            return cached;
        }

        String effProxy = PrefsStore.getProxy(a);
        Proxy proxy = HttpClient.parseProxy(effProxy);
        String savedEtag = (cached != null) ? PosixFs.readTrimmed(etagFile) : "";
        List<GithubMirrorPolicy.CandidateUrl> cands = PrefsStore.githubCandidateUrls(
            a, GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL, effProxy);
        IOException lastErr = null;

        for (GithubMirrorPolicy.CandidateUrl cand : cands) {
            if (cancelTok != null) cancelTok.check();
            if (MirrorLogic.validateHttpRedirect(
                    GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL,
                    GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL,
                    cand.url) != null) {
                continue;
            }
            String sigUrl = deriveCandidateSigUrl(cand.url);
            if (MirrorLogic.validateHttpRedirect(
                    GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL,
                    GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL,
                    sigUrl) != null) {
                continue;
            }
            if (progress != null) {
                progress.onStage(I18n.t(cand.isMirrored()
                    ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh));
            }
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                FetchBytesResult idxRes = fetchSmallBytesConditional(
                    a, cand.url, proxy, "application/json, */*;q=0.8",
                    savedEtag.isEmpty() ? null : savedEtag,
                    GpuCatalogLogic.MAX_CATALOG_BYTES, timeout, cancelTok, progress);
                if (idxRes.notModified && cached != null) {
                    /* Re-verify on-disk files before honoring 304 so a corrupt cache is never kept. */
                    GpuCatalogLogic.CatalogV2 rechecked = readVerifiedDiskCatalogV2(a);
                    if (rechecked != null) {
                        recordMirrorOk(cand);
                        synchronized (CATALOG_V2_LOCK) {
                            long now = System.currentTimeMillis();
                            if (jsonFile.setLastModified(now)) {
                                cachedV2JsonMtime = jsonFile.lastModified();
                            }
                            if (!idxRes.etag.isEmpty()) {
                                writeBytesAtomic(etagFile, (idxRes.etag + "\n").getBytes(StandardCharsets.UTF_8));
                            }
                        }
                        return rechecked;
                    }
                    /* Disk cache became invalid concurrently: re-fetch unconditionally from this candidate. */
                    idxRes = fetchSmallBytesConditional(
                        a, cand.url, proxy, "application/json, */*;q=0.8",
                        null, GpuCatalogLogic.MAX_CATALOG_BYTES, timeout, cancelTok, progress);
                }

                FetchBytesResult sigRes = fetchSmallBytesConditional(
                    a, sigUrl, proxy, "text/plain, */*;q=0.8",
                    null, MAX_SIG_BYTES, timeout, cancelTok, null);
                String sigText = new String(sigRes.bytes, StandardCharsets.UTF_8).trim();

                /* CRITICAL SECURITY GATE: verify ECDSA P-256 signature BEFORE parsing or writing disk. */
                if (!GpuCatalogLogic.verifyCatalogSignature(idxRes.bytes, sigText)) {
                    String warn = "SECURITY: GPU Catalog v2 ECDSA signature verification failed from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    recordMirrorFail(cand);
                    lastErr = new IOException(I18n.t(S.turnip_catalog_v2_sig_failed));
                    continue;
                }

                GpuCatalogLogic.CatalogV2 parsed;
                try {
                    parsed = GpuCatalogLogic.parseCatalog(new String(idxRes.bytes, StandardCharsets.UTF_8));
                } catch (IllegalArgumentException iae) {
                    recordMirrorFail(cand);
                    lastErr = new IOException("Invalid GPU Catalog v2 JSON: " + iae.getMessage(), iae);
                    continue;
                }

                /* Anti-rollback guard against stale mirrors serving an older signed catalogSeq. */
                if (cached != null && cached.catalogSeq > 0L && parsed.catalogSeq > 0L
                        && parsed.catalogSeq < cached.catalogSeq) {
                    String warn = "GPU Catalog v2 mirror served stale catalogSeq=" + parsed.catalogSeq
                        + " (< cached " + cached.catalogSeq + ") from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    recordMirrorFail(cand);
                    lastErr = new IOException("Stale GPU Catalog v2 sequence from mirror");
                    continue;
                }

                synchronized (CATALOG_V2_LOCK) {
                    writeBytesAtomicChecked(sigFile, (sigText + "\n").getBytes(StandardCharsets.UTF_8));
                    writeBytesAtomicChecked(jsonFile, idxRes.bytes);
                    if (!idxRes.etag.isEmpty()) {
                        writeBytesAtomic(etagFile, (idxRes.etag + "\n").getBytes(StandardCharsets.UTF_8));
                    } else {
                        etagFile.delete();
                    }
                    cachedVerifiedV2 = parsed;
                    cachedV2JsonMtime = jsonFile.lastModified();
                    cachedV2JsonLen = jsonFile.length();
                    cachedV2SigMtime = sigFile.lastModified();
                    cachedV2SigLen = sigFile.length();
                }
                recordMirrorOk(cand);
                return parsed;
            } catch (HttpClient.CancelledException ce) {
                throw ce;
            } catch (IOException ioe) {
                if (cancelTok != null && cancelTok.isCancelled()) throw new HttpClient.CancelledException();
                lastErr = ioe;
                recordMirrorFail(cand);
            } catch (Throwable t) {
                if (cancelTok != null && cancelTok.isCancelled()) throw new HttpClient.CancelledException();
                lastErr = new IOException(t.getMessage() != null ? t.getMessage() : t.toString(), t);
                recordMirrorFail(cand);
            }
        }
        throw lastErr != null ? lastErr : new IOException(I18n.t(S.turnip_fetch_failed));
    }

    /**
     * Downloads an official {@code Era-Nova/oronix-gpu} release pack ZIP into app cache, strictly
     * enforcing {@link GpuCatalogLogic#isOfficialGpuReleaseUrl(String)}, redirect validation,
     * per-hop GitHub token policy, {@link GpuCatalogLogic#MAX_PACK_BYTES} (128 MiB) cap, and
     * single-pass streaming SHA-256 verification.
     */
    public static File downloadVerifiedPack(Context ctx,
                                            String url,
                                            String expectedSha256,
                                            long expectedSize,
                                            String displayName,
                                            Proxy proxy,
                                            AtomicBoolean cancel,
                                            ProgressCallback progress) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        checkCancel(cancel);

        if (!GpuCatalogLogic.isOfficialGpuReleaseUrl(url)) {
            String warn = "SECURITY: Refusing GPU pack download from non-official URL: "
                + (url != null ? url : "");
            Log.w(TAG, warn);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
            throw new IOException("Untrusted GPU pack release URL");
        }
        String normSha = MirrorLogic.normalizeSha256Digest(expectedSha256);
        if (!GpuCatalogLogic.isValidSha256Hex(normSha)) {
            throw new IOException(I18n.t(S.turnip_err_sha256));
        }
        if (expectedSize < 0L || expectedSize > GpuCatalogLogic.MAX_PACK_BYTES) {
            throw new IOException(I18n.t(S.turnip_err_too_large));
        }

        Context a = ctx.getApplicationContext();
        final Proxy effProxyObj;
        final String effProxySpec;
        if (proxy != null) {
            effProxyObj = proxy;
            effProxySpec = "explicit-proxy";
        } else {
            effProxySpec = PrefsStore.getProxy(a);
            effProxyObj = HttpClient.parseProxy(effProxySpec);
        }

        List<GithubMirrorPolicy.CandidateUrl> cands = PrefsStore.githubCandidateUrls(a, url, effProxySpec);
        if (cands.isEmpty()) throw new IOException(I18n.t(S.turnip_op_failed));

        HttpClient.CancelToken cancelTok = wrapCancel(cancel);
        File dst = new File(a.getCacheDir(),
            "gpu-pack-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".zip");
        IOException lastErr = null;
        boolean ok = false;
        try {
            for (GithubMirrorPolicy.CandidateUrl cand : cands) {
                checkCancel(cancel);
                if (MirrorLogic.validateHttpRedirect(url, url, cand.url) != null) {
                    continue;
                }
                dst.delete();
                if (progress != null) {
                    progress.onStage(I18n.t(cand.isMirrored()
                        ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh));
                }
                int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
                try {
                    String gotSha = streamDownloadWithSha256(
                        a, cand.url, dst, effProxyObj, timeout,
                        GpuCatalogLogic.MAX_PACK_BYTES, expectedSize, displayName, cancelTok, progress);
                    if (!isZipFile(dst)) {
                        throw new IOException(I18n.t(S.distro_err_zip_invalid));
                    }
                    if (!constantTimeEqualsAscii(normSha, gotSha)) {
                        String warn = "SECURITY: GPU pack SHA-256 mismatch from " + cand.url
                            + " (expected=" + normSha + ", got=" + gotSha + ")";
                        Log.w(TAG, warn);
                        AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                        throw new IOException(I18n.t(S.turnip_err_sha256));
                    }
                    recordMirrorOk(cand);
                    ok = true;
                    break;
                } catch (HttpClient.CancelledException ce) {
                    throw ce;
                } catch (IOException ioe) {
                    dst.delete();
                    if (cancel != null && cancel.get()) throw new HttpClient.CancelledException();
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

    private static String deriveCandidateSigUrl(String candidateIndexUrl) {
        if (candidateIndexUrl != null && candidateIndexUrl.endsWith("/index.json")) {
            return candidateIndexUrl + ".sig";
        }
        return GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL;
    }

    private static void checkCancel(AtomicBoolean cancel) throws HttpClient.CancelledException {
        if (cancel != null && cancel.get()) {
            throw new HttpClient.CancelledException();
        }
    }

    private static HttpClient.CancelToken wrapCancel(AtomicBoolean cancel) {
        if (cancel == null) return null;
        return new HttpClient.CancelToken() {
            @Override
            public boolean isCancelled() {
                return cancel.get() || super.isCancelled();
            }

            @Override
            public void check() throws HttpClient.CancelledException {
                if (isCancelled()) throw new HttpClient.CancelledException();
            }
        };
    }

    private static FetchBytesResult fetchSmallBytesConditional(Context ctx,
                                                               String urlStr,
                                                               Proxy proxy,
                                                               String accept,
                                                               String ifNoneMatch,
                                                               int maxBytes,
                                                               int connectTimeoutMs,
                                                               HttpClient.CancelToken cancel,
                                                               ProgressCallback progress) throws IOException {
        HttpURLConnection conn = HttpClient.openFollowingRedirects(
            ctx, urlStr, proxy, accept, ifNoneMatch, null, connectTimeoutMs, cancel);
        try {
            if (conn.getResponseCode() == 304) {
                return new FetchBytesResult(true, new byte[0],
                    MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag")));
            }
            long cl = conn.getContentLengthLong();
            if (cl > maxBytes) {
                throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
            }
            String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    if (bos.size() + n > maxBytes) {
                        throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
                    }
                    bos.write(buf, 0, n);
                    if (progress != null) progress.onProgress(bos.size(), cl > 0L ? cl : -1L);
                }
                if (cancel != null) cancel.check();
                return new FetchBytesResult(false, bos.toByteArray(), etag);
            }
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    private static String streamDownloadWithSha256(Context ctx,
                                                   String urlStr,
                                                   File dest,
                                                   Proxy proxy,
                                                   int connectTimeoutMs,
                                                   long maxBytes,
                                                   long expectedSize,
                                                   String displayName,
                                                   HttpClient.CancelToken cancel,
                                                   ProgressCallback progress) throws IOException {
        HttpURLConnection conn = HttpClient.openFollowingRedirects(
            ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, null, null, connectTimeoutMs, cancel);
        long contentLen = conn.getContentLengthLong();
        try {
            if (maxBytes > 0L && contentLen > maxBytes) {
                throw new IOException(I18n.t(S.turnip_err_too_large));
            }
            if (expectedSize > 0L && contentLen > 0L && contentLen != expectedSize) {
                throw new IOException("GPU pack size mismatch (expected " + expectedSize + ", got " + contentLen + ")");
            }
            final MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
            long denom = contentLen > 0L ? contentLen : expectedSize;
            String label = (displayName != null && !displayName.isEmpty()) ? displayName : "gpu-pack.zip";
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
                byte[] buf = new byte[65536];
                long done = 0L;
                long lastCb = 0L;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    done += n;
                    if (maxBytes > 0L && done > maxBytes) {
                        throw new IOException(I18n.t(S.turnip_err_too_large));
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    if (progress != null && done - lastCb >= 65536L) {
                        progress.onProgress(done, denom);
                        String sz = formatSize(done) + (denom > 0L ? (" / " + formatSize(denom)) : "");
                        progress.onStage(I18n.t(S.turnip_stage_downloading, label, sz));
                        lastCb = done;
                    }
                }
                if (cancel != null) cancel.check();
                if (done == 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
                if (expectedSize > 0L && done != expectedSize) {
                    throw new IOException("GPU pack truncated (expected " + expectedSize + ", got " + done + ")");
                }
                if (progress != null) progress.onProgress(done, denom > 0L ? denom : done);
            }
            return hexLower(md.digest());
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    private static boolean constantTimeEqualsAscii(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
            a.getBytes(StandardCharsets.US_ASCII),
            b.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hexLower(byte[] bytes) {
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    /* ======================== 2. LEGACY V1 ADAPTERS (STAGE 3 CLEANUP) ======================== */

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
            if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", cand.url) != null) {
                continue;
            }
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
                try {
                    HttpClient.downloadWithRedirects(a, cand.url, dst, proxy, timeout,
                        TurnipLogic.TURNIP_MAX_BYTES, cancel, (done, total) -> {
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
                    if (dst.length() > TurnipLogic.TURNIP_MAX_BYTES) throw new IOException(I18n.t(S.turnip_err_too_large));
                    if (!isZipFile(dst)) throw new IOException(I18n.t(S.distro_err_zip_invalid));
                    if (progress != null) progress.onStage(I18n.t(S.turnip_stage_sha256), 88);
                    if (!normSha.equals(PosixFs.fileSha256(dst))) throw new IOException(I18n.t(S.turnip_err_sha256));
                    recordMirrorOk(cand);
                    ok = true;
                    break;
                } catch (HttpClient.CancelledException ce) {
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

    private static void writeBytesAtomicChecked(File dst, byte[] bytes) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent.getPath());
        }
        File tmp = new File(parent, "." + dst.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            try {
                Os.chmod(tmp.getPath(), 0600);
            } catch (Throwable ignored) {}
            try {
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (Throwable e) {
                throw new IOException("Atomic rename failed for " + dst.getPath() + ": " + e.getMessage(), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static void writeBytesAtomic(File dst, byte[] bytes) {
        try {
            writeBytesAtomicChecked(dst, bytes);
        } catch (Throwable ignored) {}
    }

    private static void writeFileUtf8Atomic(File dst, String content) {
        writeBytesAtomic(dst, content.getBytes(StandardCharsets.UTF_8));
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
