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
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Signed GPU Catalog v2 repository (ECDSA P-256 verified disk cache + bundled rules seed +
 * official-URL streaming SHA-256 pack downloader).
 */
public final class TurnipRepo {
    private static final String TAG = "OronixGPU";
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_SIG_BYTES = 4096;

    /* Catalog v2 persistent signed cache under <filesDir> */
    private static final String CATALOG_V2_FILE = "gpu-catalog-v2.json";
    private static final String CATALOG_V2_SIG_FILE = "gpu-catalog-v2.sig";
    private static final String CATALOG_V2_ETAG_FILE = "gpu-catalog-v2.etag";
    private static final String SEED_ASSET_PATH = "gpu/rules-seed.json";
    private static final Object CATALOG_V2_LOCK = new Object();

    private static volatile GpuCatalogLogic.CatalogV2 cachedSeedV2;
    private static volatile GpuCatalogLogic.CatalogV2 cachedVerifiedV2;
    private static volatile long cachedV2JsonMtime = -1L;
    private static volatile long cachedV2JsonLen = -1L;
    private static volatile long cachedV2SigMtime = -1L;
    private static volatile long cachedV2SigLen = -1L;

    private TurnipRepo() {}

    /** Progress callback for Catalog v2 metadata fetches and official release pack downloads. */
    public interface ProgressCallback {
        void onProgress(long done, long total);
        default void onStage(String stage) {}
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
        return readVerifiedDiskCatalogV2(ctx, false);
    }

    private static GpuCatalogLogic.CatalogV2 readVerifiedDiskCatalogV2(Context ctx, boolean forceReverify) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        File filesDir = app.getFilesDir();
        File jsonFile = new File(filesDir, CATALOG_V2_FILE);
        File sigFile = new File(filesDir, CATALOG_V2_SIG_FILE);
        synchronized (CATALOG_V2_LOCK) {
            if (!jsonFile.isFile() || PosixFs.isSymlink(jsonFile)
                    || !sigFile.isFile() || PosixFs.isSymlink(sigFile)) {
                clearCatalogV2MemoLocked();
                return null;
            }
            long jsonLen = jsonFile.length();
            long sigLen = sigFile.length();
            if (jsonLen <= 0L || jsonLen > GpuCatalogLogic.MAX_CATALOG_BYTES
                    || sigLen <= 0L || sigLen > MAX_SIG_BYTES) {
                clearCatalogV2MemoLocked();
                return null;
            }
            long jsonMtime = jsonFile.lastModified();
            long sigMtime = sigFile.lastModified();
            GpuCatalogLogic.CatalogV2 memo = cachedVerifiedV2;
            if (!forceReverify && memo != null && jsonMtime == cachedV2JsonMtime && jsonLen == cachedV2JsonLen
                    && sigMtime == cachedV2SigMtime && sigLen == cachedV2SigLen) {
                return memo;
            }
            try {
                byte[] jsonBytes = Files.readAllBytes(jsonFile.toPath());
                String sigText = new String(Files.readAllBytes(sigFile.toPath()), StandardCharsets.UTF_8);
                if (!GpuCatalogLogic.verifyCatalogSignature(jsonBytes, sigText)) {
                    String warn = "SECURITY: Cached GPU Catalog v2 signature verification failed; falling back to bundled rules seed";
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    clearCatalogV2MemoLocked();
                    return null;
                }
                GpuCatalogLogic.CatalogV2 parsed =
                    GpuCatalogLogic.parseCatalog(new String(jsonBytes, StandardCharsets.UTF_8));
                if (parsed.isRulesSeedOnly() || parsed.catalogSeq <= 0L) {
                    clearCatalogV2MemoLocked();
                    return null;
                }
                cachedVerifiedV2 = parsed;
                cachedV2JsonMtime = jsonMtime;
                cachedV2JsonLen = jsonLen;
                cachedV2SigMtime = sigMtime;
                cachedV2SigLen = sigLen;
                return parsed;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read verified cached GPU Catalog v2", t);
                clearCatalogV2MemoLocked();
                return null;
            }
        }
    }

    private static void clearCatalogV2MemoLocked() {
        cachedVerifiedV2 = null;
        cachedV2JsonMtime = -1L;
        cachedV2JsonLen = -1L;
        cachedV2SigMtime = -1L;
        cachedV2SigLen = -1L;
    }

    /** Returns true if a verified online Catalog v2 is already warm in memory. */
    public static boolean isVerifiedCatalogMemoWarm() {
        return cachedVerifiedV2 != null;
    }

    /**
     * Returns the already-verified in-memory Catalog v2 (or memoized offline rules seed) without
     * blocking on disk ECDSA verification. Suitable for main UI thread rendering.
     */
    public static GpuCatalogLogic.CatalogV2 peekCachedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 memo = cachedVerifiedV2;
        if (memo != null) return memo;
        GpuCatalogLogic.CatalogV2 seed = cachedSeedV2;
        if (seed != null) return seed;
        return ctx != null ? readSeedCatalogV2(ctx) : null;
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
            a, GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL, effProxy, force);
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
                    GpuCatalogLogic.MAX_CATALOG_BYTES, timeout, false, cancelTok, progress);
                if (idxRes.notModified && cached != null) {
                    /* Force full disk ECDSA re-verification before honoring 304 so a corrupt cache is never kept. */
                    GpuCatalogLogic.CatalogV2 rechecked = readVerifiedDiskCatalogV2(a, true);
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
                    /* Disk cache became invalid concurrently: drop stale ETag and re-fetch unconditionally. */
                    synchronized (CATALOG_V2_LOCK) {
                        etagFile.delete();
                    }
                    idxRes = fetchSmallBytesConditional(
                        a, cand.url, proxy, "application/json, */*;q=0.8",
                        null, GpuCatalogLogic.MAX_CATALOG_BYTES, timeout, false, cancelTok, progress);
                }

                /* Explicitly request identity encoding for the tiny 97-byte .sig to bypass GitHub
                 * Fastly/Varnish gzip cache-miss 503 (Backend.max_conn reached) bursts. */
                FetchBytesResult sigRes = fetchSmallBytesConditional(
                    a, sigUrl, proxy, "text/plain, */*;q=0.8",
                    null, MAX_SIG_BYTES, timeout, true, cancelTok, null);
                String sigRaw = new String(sigRes.bytes, StandardCharsets.UTF_8);

                /* CRITICAL SECURITY GATE: verify ECDSA P-256 signature BEFORE parsing or writing disk. */
                if (!GpuCatalogLogic.verifyCatalogSignature(idxRes.bytes, sigRaw)) {
                    String warn = "SECURITY: GPU Catalog v2 ECDSA signature verification failed from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    recordMirrorFail(cand);
                    lastErr = new IOException(I18n.t(S.turnip_catalog_v2_sig_failed));
                    continue;
                }
                String sigText = sigRaw.trim();

                GpuCatalogLogic.CatalogV2 parsed;
                try {
                    parsed = GpuCatalogLogic.parseCatalog(new String(idxRes.bytes, StandardCharsets.UTF_8));
                } catch (IllegalArgumentException iae) {
                    recordMirrorFail(cand);
                    lastErr = new IOException("Invalid GPU Catalog v2 JSON: " + iae.getMessage(), iae);
                    continue;
                }

                if (parsed.isRulesSeedOnly()) {
                    recordMirrorFail(cand);
                    lastErr = new IOException("Invalid GPU Catalog v2 JSON: rules-seed-only document rejected");
                    continue;
                }

                /* Anti-rollback guard: reject non-positive catalogSeq or any downgrade below verified cache / seed floor. */
                long minAllowedSeq = 0L;
                if (cached != null && cached.catalogSeq > minAllowedSeq) {
                    minAllowedSeq = cached.catalogSeq;
                }
                GpuCatalogLogic.CatalogV2 seedFloor = readSeedCatalogV2(a);
                if (seedFloor != null && seedFloor.catalogSeq > minAllowedSeq) {
                    minAllowedSeq = seedFloor.catalogSeq;
                }
                if (parsed.catalogSeq <= 0L || (minAllowedSeq > 0L && parsed.catalogSeq < minAllowedSeq)) {
                    String warn = "GPU Catalog v2 mirror served stale/invalid catalogSeq=" + parsed.catalogSeq
                        + " (min allowed " + Math.max(1L, minAllowedSeq) + ") from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    recordMirrorFail(cand);
                    lastErr = new IOException("Stale GPU Catalog v2 sequence from mirror");
                    continue;
                }

                synchronized (CATALOG_V2_LOCK) {
                    try {
                        writeBytesAtomicChecked(sigFile, (sigText + "\n").getBytes(StandardCharsets.UTF_8));
                        writeBytesAtomicChecked(jsonFile, idxRes.bytes);
                    } catch (IOException writeErr) {
                        clearCatalogV2MemoLocked();
                        etagFile.delete();
                        throw writeErr;
                    }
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
        return downloadVerifiedPack(ctx, url, expectedSha256, expectedSize, displayName,
            proxy, wrapCancel(cancel), progress);
    }

    /** {@link HttpClient.CancelToken} overload allowing immediate HTTP socket abort on cancel. */
    public static File downloadVerifiedPack(Context ctx,
                                            String url,
                                            String expectedSha256,
                                            long expectedSize,
                                            String displayName,
                                            Proxy proxy,
                                            HttpClient.CancelToken cancelTok,
                                            ProgressCallback progress) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (cancelTok != null) cancelTok.check();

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

        File dst = new File(a.getCacheDir(),
            "gpu-pack-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".zip");
        IOException lastErr = null;
        boolean ok = false;
        try {
            for (GithubMirrorPolicy.CandidateUrl cand : cands) {
                if (cancelTok != null) cancelTok.check();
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
                    if (cancelTok != null && cancelTok.isCancelled()) throw new HttpClient.CancelledException();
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
                                                               boolean identityEncoding,
                                                               HttpClient.CancelToken cancel,
                                                               ProgressCallback progress) throws IOException {
        final int maxAttempts = 3;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (cancel != null) cancel.check();
            HttpURLConnection conn;
            try {
                conn = HttpClient.openFollowingRedirects(
                    ctx, urlStr, proxy, accept, ifNoneMatch, null, connectTimeoutMs, identityEncoding, cancel);
            } catch (HttpClient.HttpStatusException hse) {
                boolean retryable = hse.statusCode == 502 || hse.statusCode == 503 || hse.statusCode == 504;
                if (retryable && attempt + 1 < maxAttempts) {
                    sleepRetryBackoff(attempt, cancel);
                    continue;
                }
                throw hse;
            }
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
        throw new IOException(I18n.t(S.turnip_fetch_failed));
    }

    private static void sleepRetryBackoff(int attempt, HttpClient.CancelToken cancel) throws HttpClient.CancelledException {
        long ms = attempt == 0 ? 350L : 700L;
        long deadline = System.currentTimeMillis() + ms;
        while (true) {
            if (cancel != null) cancel.check();
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0L) return;
            try {
                Thread.sleep(Math.min(rem, 50L));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (cancel != null) cancel.check();
                return;
            }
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
