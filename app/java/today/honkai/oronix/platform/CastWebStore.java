package today.honkai.oronix.platform;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Scheme B external Aquicast v1 Web Client storage, manifest fetcher, and SHA-256 verified updater.
 * Stores {@code index.html}, {@code meta.json}, and {@code etag} atomically under
 * {@code <filesDir>/cast-web/}.
 */
public final class CastWebStore {
    private static final String DIR_NAME = "cast-web";
    private static final String HTML_FILE = "index.html";
    private static final String META_FILE = "meta.json";
    private static final String ETAG_FILE = "etag";
    private static final String REMOTE_CACHE_FILE = "cast-web-remote.json";
    private static final String REMOTE_ETAG_FILE = "cast-web-remote.etag";

    private static final Object OP_LOCK = new Object();
    private static final Object CACHE_LOCK = new Object();
    private static final Object REMOTE_META_LOCK = new Object();

    private static long cachedHtmlMtime = -1L;
    private static long cachedHtmlLen = -1L;
    private static long cachedMetaMtime = -1L;
    private static long cachedMetaLen = -1L;
    private static boolean cachedMetaPresent;
    private static CastWebLogic.InstalledWebMeta cachedMeta;

    private CastWebStore() {}

    private static File storeDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), DIR_NAME);
    }

    private static File htmlFile(Context ctx) {
        return new File(storeDir(ctx), HTML_FILE);
    }

    private static File metaFile(Context ctx) {
        return new File(storeDir(ctx), META_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(storeDir(ctx), ETAG_FILE);
    }

    private static File remoteCacheFile(Context ctx) {
        return new File(ctx.getApplicationContext().getCacheDir(), REMOTE_CACHE_FILE);
    }

    private static File remoteEtagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getCacheDir(), REMOTE_ETAG_FILE);
    }

    public static final class RemoteManifestMeta {
        public final String version;
        public final String sha256;
        public final long sizeBytes;
        public final String date;
        public final long checkedAtMs;

        public RemoteManifestMeta(String version, String sha256, long sizeBytes,
                                  String date, long checkedAtMs) {
            this.version = version != null ? version.trim() : "";
            this.sha256 = MirrorLogic.normalizeSha256Digest(sha256);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.date = date != null ? date.trim() : "";
            this.checkedAtMs = Math.max(0L, checkedAtMs);
        }

        public boolean isValid() {
            return !version.isEmpty() && version.length() <= 64
                && !hasControlChars(version)
                && !sha256.isEmpty()
                && sizeBytes > 0L && sizeBytes <= CastWebLogic.MAX_BUNDLE_BYTES
                && date.length() <= 128 && !hasControlChars(date);
        }

        private static boolean hasControlChars(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x20 || c == 0x7f) return true;
            }
            return false;
        }
    }

    /** Reads cached remote Aquicast manifest metadata from {@code <cacheDir>/cast-web-remote.json}, or {@code null}. */
    public static RemoteManifestMeta readCachedRemoteManifestMeta(Context ctx) {
        if (ctx == null) return null;
        File f = remoteCacheFile(ctx);
        synchronized (REMOTE_META_LOCK) {
            if (!f.isFile() || PosixFs.isSymlink(f)) return null;
            long len = f.length();
            if (len <= 0L || len > CastWebLogic.MAX_MANIFEST_BYTES) return null;
            try {
                byte[] raw = Files.readAllBytes(f.toPath());
                return parseRemoteManifestMeta(raw);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Lightweight manifest-only check against {@link CastWebLogic#MANIFEST_URL} (never downloads {@code index.html}).
     * Uses proxy, GitHub mirror failover, PAT, SSRF validation, and conditional {@code If-None-Match} ETag.
     */
    public static RemoteManifestMeta checkLatestManifestMeta(Context ctx, HttpClient.CancelToken cancel)
            throws IOException {
        if (ctx == null) throw new IOException("Context is null");
        if (cancel != null) cancel.check();
        Context app = ctx.getApplicationContext();

        RemoteManifestMeta cached = readCachedRemoteManifestMeta(app);
        String savedEtag = "";
        if (cached != null) {
            File ef = remoteEtagFile(app);
            synchronized (REMOTE_META_LOCK) {
                if (ef.isFile() && !PosixFs.isSymlink(ef) && ef.length() > 0L && ef.length() <= 4096L) {
                    savedEtag = MirrorLogic.sanitizeHeaderValue(PosixFs.readTrimmed(ef));
                }
            }
        }

        String effProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(effProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates =
            PrefsStore.githubCandidateUrls(app, CastWebLogic.MANIFEST_URL, effProxy);
        if (candidates.isEmpty()) {
            throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
        }

        IOException lastErr = null;
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                HttpClient.FetchTextResult res = fetchSmallTextHttpsConditional(
                    app, cand.url, cand.isMirrored(), proxy, "application/json, */*;q=0.8",
                    savedEtag.isEmpty() ? null : savedEtag,
                    CastWebLogic.MAX_MANIFEST_BYTES, timeout, cancel);
                long now = System.currentTimeMillis();
                if (res.notModified && cached != null) {
                    recordMirrorOk(cand);
                    RemoteManifestMeta refreshed = new RemoteManifestMeta(
                        cached.version, cached.sha256, cached.sizeBytes, cached.date, now);
                    String effEtag = !res.etag.isEmpty() ? res.etag : savedEtag;
                    persistRemoteManifestMeta(app, refreshed, effEtag);
                    return refreshed;
                }
                CastWebLogic.WebManifest parsed = CastWebLogic.parseManifest(res.body);
                if (parsed == null) {
                    int badProto = peekIncompatibleProtocolMajor(res.body);
                    if (badProto > 0) {
                        throw new IOException(I18n.t(
                            S.setsec_cast_web_err_proto, badProto, CastWebLogic.PROTOCOL_MAJOR));
                    }
                    throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
                }
                recordMirrorOk(cand);
                RemoteManifestMeta meta = new RemoteManifestMeta(
                    parsed.version, parsed.sha256, parsed.size, parsed.updatedAt, now);
                persistRemoteManifestMeta(app, meta, res.etag);
                return meta;
            } catch (IOException e) {
                if (e instanceof HttpClient.CancelledException || (cancel != null && cancel.isCancelled())) {
                    throw new HttpClient.CancelledException();
                }
                lastErr = e;
                recordMirrorFail(cand);
            }
        }
        throw lastErr != null ? lastErr : new IOException(I18n.t(S.setsec_cast_web_err_manifest));
    }

    private static void persistRemoteManifestMeta(Context app, RemoteManifestMeta meta, String etag) {
        if (app == null || meta == null || !meta.isValid()) return;
        File cf = remoteCacheFile(app);
        File ef = remoteEtagFile(app);
        String json = serializeRemoteManifestMeta(meta) + "\n";
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        synchronized (REMOTE_META_LOCK) {
            try {
                PosixFs.writePrivateTextIfChanged(cf, json, 0600);
                if (!cleanEtag.isEmpty()) {
                    PosixFs.writePrivateTextIfChanged(ef, cleanEtag + "\n", 0600);
                } else {
                    PosixFs.removeIfFileOrSymlink(ef);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static String serializeRemoteManifestMeta(RemoteManifestMeta meta) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"version\":");
        CastProtocolLogic.appendJsonString(sb, meta.version);
        sb.append(",\"sha256\":");
        CastProtocolLogic.appendJsonString(sb, meta.sha256);
        sb.append(",\"sizeBytes\":").append(meta.sizeBytes)
          .append(",\"date\":");
        CastProtocolLogic.appendJsonString(sb, meta.date);
        sb.append(",\"checkedAtMs\":").append(meta.checkedAtMs)
          .append('}');
        return sb.toString();
    }

    private static RemoteManifestMeta parseRemoteManifestMeta(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > CastWebLogic.MAX_MANIFEST_BYTES) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            String version = "";
            String sha256 = "";
            long sizeBytes = 0L;
            String date = "";
            long checkedAtMs = 0L;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("version".equals(k) && js.peekNonWs() == '"') version = js.readString();
                else if ("sha256".equals(k) && js.peekNonWs() == '"') sha256 = js.readString();
                else if ("sizeBytes".equals(k)) sizeBytes = js.readLongOrSkip();
                else if ("date".equals(k) && js.peekNonWs() == '"') date = js.readString();
                else if ("checkedAtMs".equals(k)) checkedAtMs = js.readLongOrSkip();
                else js.skipValue(0);
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0) return null;
            if (checkedAtMs < 0L || date.length() > 128) return null;
            RemoteManifestMeta meta = new RemoteManifestMeta(version, sha256, sizeBytes, date, checkedAtMs);
            return meta.isValid() ? meta : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static boolean isInstalled(Context ctx) {
        if (ctx == null) return false;
        File html = htmlFile(ctx);
        if (!html.isFile() || PosixFs.isSymlink(html)) return false;
        long len = html.length();
        return len > 0L && len <= CastWebLogic.MAX_BUNDLE_BYTES;
    }

    /**
     * Returns installed metadata when {@code index.html} exists and is within size bounds, or
     * {@code null} when not installed. If {@code index.html} exists without valid matching
     * {@code meta.json} (e.g. manual dev push), returns a synthetic local fallback metadata object.
     */
    public static CastWebLogic.InstalledWebMeta readInstalledMeta(Context ctx) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        File html = htmlFile(app);
        if (!html.isFile() || PosixFs.isSymlink(html)) {
            clearMetaCache();
            return null;
        }
        long htmlLen = html.length();
        if (htmlLen <= 0L || htmlLen > CastWebLogic.MAX_BUNDLE_BYTES) {
            clearMetaCache();
            return null;
        }
        long htmlMtime = html.lastModified();
        File mf = metaFile(app);
        boolean mfPresent = mf.isFile() && !PosixFs.isSymlink(mf);
        long mfLen = mfPresent ? mf.length() : -1L;
        long mfMtime = mfPresent ? mf.lastModified() : -1L;

        synchronized (CACHE_LOCK) {
            if (cachedMeta != null
                    && cachedHtmlLen == htmlLen && cachedHtmlMtime == htmlMtime
                    && cachedMetaPresent == mfPresent
                    && cachedMetaLen == mfLen && cachedMetaMtime == mfMtime) {
                return cachedMeta;
            }
        }

        CastWebLogic.InstalledWebMeta parsed = null;
        if (mfPresent && mfLen > 0L && mfLen <= CastWebLogic.MAX_MANIFEST_BYTES) {
            try {
                String raw = new String(Files.readAllBytes(mf.toPath()), StandardCharsets.UTF_8);
                CastWebLogic.InstalledWebMeta cand = CastWebLogic.parseInstalledMeta(raw);
                if (cand != null && cand.size == htmlLen) {
                    parsed = cand;
                }
            } catch (Throwable ignored) {}
        }
        if (parsed == null) {
            parsed = new CastWebLogic.InstalledWebMeta(
                "local", "", htmlLen, CastWebLogic.PROTOCOL_MAJOR, "", Math.max(0L, htmlMtime));
        }

        synchronized (CACHE_LOCK) {
            cachedHtmlLen = htmlLen;
            cachedHtmlMtime = htmlMtime;
            cachedMetaPresent = mfPresent;
            cachedMetaLen = mfLen;
            cachedMetaMtime = mfMtime;
            cachedMeta = parsed;
        }
        return parsed;
    }

    public static byte[] readInstalledHtml(Context ctx) {
        if (ctx == null) return null;
        File html = htmlFile(ctx);
        if (!html.isFile() || PosixFs.isSymlink(html)) return null;
        long len = html.length();
        if (len <= 0L || len > CastWebLogic.MAX_BUNDLE_BYTES) return null;
        try {
            byte[] bytes = Files.readAllBytes(html.toPath());
            return CastWebLogic.isValidHtmlBundle(bytes) ? bytes : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static final class UpdateResult {
        public final CastWebLogic.InstalledWebMeta meta;
        public final boolean updated;

        public UpdateResult(CastWebLogic.InstalledWebMeta meta, boolean updated) {
            this.meta = meta;
            this.updated = updated;
        }
    }

    public static CastWebLogic.InstalledWebMeta downloadOrUpdate(Context ctx, HttpClient.CancelToken cancel)
            throws Exception {
        return downloadOrUpdateWithStatus(ctx, cancel, null).meta;
    }

    public static CastWebLogic.InstalledWebMeta downloadOrUpdate(Context ctx, HttpClient.CancelToken cancel,
                                                                 InstanceProvisioner.InstallListener progress)
            throws Exception {
        return downloadOrUpdateWithStatus(ctx, cancel, progress).meta;
    }

    public static UpdateResult downloadOrUpdateWithStatus(Context ctx, HttpClient.CancelToken cancel,
                                                          InstanceProvisioner.InstallListener progress)
            throws Exception {
        if (ctx == null) throw new IOException("Context is null");
        if (cancel != null) cancel.check();
        Context app = ctx.getApplicationContext();

        synchronized (OP_LOCK) {
            if (cancel != null) cancel.check();
            File dir = storeDir(app);
            if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) {
                throw new IOException("Failed to prepare cast-web storage directory");
            }

            String effProxy = PrefsStore.getProxy(app);
            Proxy proxy = HttpClient.parseProxy(effProxy);
            File html = htmlFile(app);
            File mf = metaFile(app);
            File ef = etagFile(app);

            byte[] existingBytes = readInstalledHtml(app);
            String existingSha = (existingBytes != null) ? PosixFs.fileSha256(html) : "";
            CastWebLogic.InstalledWebMeta installed = (existingBytes != null) ? readInstalledMeta(app) : null;
            boolean hasVerifiedInstalled = installed != null
                && !existingSha.isEmpty()
                && existingSha.equalsIgnoreCase(installed.sha256)
                && installed.protocolMajor == CastWebLogic.PROTOCOL_MAJOR;
            String savedEtag = hasVerifiedInstalled ? PosixFs.readTrimmed(ef) : "";

            if (progress != null) progress.onStage(I18n.t(S.setsec_cast_web_stage_manifest), 10);

            CastWebLogic.WebManifest manifest = null;
            String manifestEtag = "";
            Throwable manifestErr = null;
            List<GithubMirrorPolicy.CandidateUrl> manifestCands =
                PrefsStore.githubCandidateUrls(app, CastWebLogic.MANIFEST_URL, effProxy);
            if (manifestCands.isEmpty()) {
                throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
            }
            for (GithubMirrorPolicy.CandidateUrl cand : manifestCands) {
                if (cancel != null) cancel.check();
                int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
                try {
                    HttpClient.FetchTextResult res = fetchSmallTextHttpsConditional(
                        app, cand.url, cand.isMirrored(), proxy, "application/json, */*;q=0.8",
                        savedEtag.isEmpty() ? null : savedEtag,
                        CastWebLogic.MAX_MANIFEST_BYTES, timeout, cancel);
                    if (res.notModified && hasVerifiedInstalled) {
                        recordMirrorOk(cand);
                        if (!res.etag.isEmpty()) writeTextAtomic(ef, res.etag + "\n");
                        if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
                        return new UpdateResult(installed, false);
                    }
                    CastWebLogic.WebManifest parsed = CastWebLogic.parseManifest(res.body);
                    if (parsed == null) {
                        int badProto = peekIncompatibleProtocolMajor(res.body);
                        if (badProto > 0) {
                            throw new IOException(I18n.t(
                                S.setsec_cast_web_err_proto, badProto, CastWebLogic.PROTOCOL_MAJOR));
                        }
                        throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
                    }
                    recordMirrorOk(cand);
                    manifest = parsed;
                    manifestEtag = res.etag;
                    break;
                } catch (Throwable e) {
                    if (e instanceof HttpClient.CancelledException || (cancel != null && cancel.isCancelled())) {
                        throw e;
                    }
                    manifestErr = e;
                    recordMirrorFail(cand);
                }
            }
            if (manifest == null) {
                if (manifestErr instanceof Exception) throw (Exception) manifestErr;
                throw new IOException(manifestErr != null ? manifestErr.getMessage()
                    : I18n.t(S.setsec_cast_web_err_manifest));
            }
            persistRemoteManifestMeta(app,
                new RemoteManifestMeta(manifest.version, manifest.sha256, manifest.size,
                    manifest.updatedAt, System.currentTimeMillis()),
                manifestEtag);

            /* Already installed with matching verified SHA-256 and valid HTML: refresh meta/etag only. */
            if (existingBytes != null
                    && existingBytes.length == manifest.size
                    && !existingSha.isEmpty()
                    && existingSha.equals(manifest.sha256)) {
                CastWebLogic.InstalledWebMeta refreshed = new CastWebLogic.InstalledWebMeta(
                    manifest.version, manifest.sha256, manifest.size, manifest.protocolMajor,
                    manifest.updatedAt,
                    (installed != null && installed.installedAtMs > 0L)
                        ? installed.installedAtMs : System.currentTimeMillis());
                writeTextAtomic(mf, CastWebLogic.serializeInstalledMeta(refreshed) + "\n");
                if (!manifestEtag.isEmpty()) writeTextAtomic(ef, manifestEtag + "\n");
                else ef.delete();
                clearMetaCache();
                if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
                boolean versionChanged = installed == null || !manifest.version.equals(installed.version);
                return new UpdateResult(refreshed, versionChanged);
            }

            /* Download verified HTML bundle to temp file in same directory, then atomic Os.rename. */
            List<GithubMirrorPolicy.CandidateUrl> bundleCands =
                PrefsStore.githubCandidateUrls(app, manifest.url, effProxy);
            if (bundleCands.isEmpty()) {
                throw new IOException(I18n.t(S.setsec_cast_web_err_bundle));
            }
            File tmp = new File(dir, "." + HTML_FILE + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
            Throwable dlErr = null;
            boolean committed = false;
            try {
                for (GithubMirrorPolicy.CandidateUrl cand : bundleCands) {
                    if (cancel != null) cancel.check();
                    tmp.delete();
                    int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
                    try {
                        downloadBoundedFileSynced(app, cand.url, cand.isMirrored(), tmp, proxy, timeout,
                            manifest.size, cancel, progress);
                        if (tmp.length() <= 0L || tmp.length() > CastWebLogic.MAX_BUNDLE_BYTES
                                || tmp.length() != manifest.size) {
                            throw new IOException(I18n.t(S.setsec_cast_web_err_size));
                        }
                        if (progress != null) progress.onStage(I18n.t(S.setsec_cast_web_stage_verify), 90);
                        byte[] bytes = Files.readAllBytes(tmp.toPath());
                        if (!CastWebLogic.isValidHtmlBundle(bytes)) {
                            throw new IOException(I18n.t(S.setsec_cast_web_err_bundle));
                        }
                        String actualSha = PosixFs.fileSha256(tmp);
                        if (!manifest.sha256.equals(actualSha)) {
                            throw new IOException(I18n.t(S.setsec_cast_web_err_sha256));
                        }
                        try {
                            Os.rename(tmp.getPath(), html.getPath());
                        } catch (ErrnoException ee) {
                            throw new IOException("Atomic rename failed: " + ee.getMessage(), ee);
                        }
                        committed = true;
                        recordMirrorOk(cand);
                        break;
                    } catch (Throwable e) {
                        tmp.delete();
                        if (e instanceof HttpClient.CancelledException || (cancel != null && cancel.isCancelled())) {
                            throw e;
                        }
                        dlErr = e;
                        recordMirrorFail(cand);
                    }
                }
                if (!committed) {
                    if (dlErr instanceof Exception) throw (Exception) dlErr;
                    throw new IOException(dlErr != null ? dlErr.getMessage()
                        : I18n.t(S.setsec_cast_web_err_bundle));
                }
            } finally {
                if (!committed) tmp.delete();
            }

            CastWebLogic.InstalledWebMeta meta = new CastWebLogic.InstalledWebMeta(
                manifest.version, manifest.sha256, manifest.size,
                manifest.protocolMajor, manifest.updatedAt, System.currentTimeMillis());
            writeTextAtomic(mf, CastWebLogic.serializeInstalledMeta(meta) + "\n");
            if (!manifestEtag.isEmpty()) writeTextAtomic(ef, manifestEtag + "\n");
            else ef.delete();
            clearMetaCache();

            AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast",
                "Installed Aquicast Web Client " + meta.version + " (" + meta.size + " B)");
            if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
            return new UpdateResult(meta, true);
        }
    }

    public static void removeInstalled(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (OP_LOCK) {
            PosixFs.removeIfFileOrSymlink(htmlFile(app));
            PosixFs.removeIfFileOrSymlink(metaFile(app));
            PosixFs.removeIfFileOrSymlink(etagFile(app));
            clearMetaCache();
        }
        AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast", "Removed cached Aquicast Web Client");
    }

    private static HttpURLConnection openHttpsFollowingRedirects(
            Context app, String urlStr, boolean allowMirrorHost, Proxy proxy,
            String accept, String ifNoneMatch, int connectTimeoutMs,
            HttpClient.CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        String cur = MirrorLogic.normalizeUrl(urlStr);
        if (cur.isEmpty() || !CastWebLogic.isAllowedRedirectUrl(cur, allowMirrorHost)) {
            throw new IOException(I18n.t(S.distro_err_unsupported_url));
        }
        String ua = PrefsStore.effectiveUserAgent(app);
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(ifNoneMatch);
        String ghToken = app != null ? PrefsStore.getGithubToken(app) : "";
        boolean allow304 = !cleanEtag.isEmpty();
        int connTimeout = connectTimeoutMs > 0 ? connectTimeoutMs : 15000;
        for (int hops = 0; hops <= CastWebLogic.MAX_REDIRECT_HOPS; hops++) {
            if (cancel != null) cancel.check();
            if (!CastWebLogic.isAllowedRedirectUrl(cur, allowMirrorHost)) {
                throw new IOException("Blocked unsafe redirect URL");
            }
            URL u = new URL(cur);
            if (!"https".equalsIgnoreCase(u.getProtocol())) {
                throw new IOException("HTTPS required");
            }
            validateHostAddresses(u.getHost(), proxy);
            HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
            conn.setConnectTimeout(connTimeout);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", accept);
            boolean attachToken = !ghToken.isEmpty() && GithubMirrorPolicy.shouldAttachGithubToken(cur);
            if (attachToken) {
                conn.setRequestProperty("Authorization", "Bearer " + ghToken);
            }
            if (!cleanEtag.isEmpty() && hops == 0) conn.setRequestProperty("If-None-Match", cleanEtag);
            if (cancel != null) {
                cancel.conn.set(conn);
                if (cancel.isCancelled()) {
                    cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                    throw new HttpClient.CancelledException();
                }
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
            } catch (IOException e) {
                conn.disconnect();
                if (cancel != null) {
                    cancel.conn.compareAndSet(conn, null);
                    if (cancel.isCancelled()) throw new HttpClient.CancelledException();
                }
                throw e;
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (hops >= CastWebLogic.MAX_REDIRECT_HOPS) {
                    throw new IOException("Too many redirects");
                }
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Redirect without Location");
                }
                String next = new URL(u, loc.trim()).toString();
                if (!CastWebLogic.isAllowedRedirectUrl(next, allowMirrorHost)) {
                    throw new IOException("Blocked unsafe redirect target");
                }
                cur = next;
                continue;
            }
            if (code == 304 && allow304) {
                return conn;
            }
            if (code != 200) {
                String rateRem = conn.getHeaderField("X-RateLimit-Remaining");
                String rateReset = conn.getHeaderField("X-RateLimit-Reset");
                String retryAfter = conn.getHeaderField("Retry-After");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (GithubMirrorPolicy.isRateLimitedResponse(code, rateRem, retryAfter)) {
                    long waitSec = GithubMirrorPolicy.parseRateLimitWaitSeconds(
                        retryAfter, rateReset, System.currentTimeMillis() / 1000L);
                    String waitPart = waitSec > 0L
                        ? I18n.t(S.distro_err_rate_limit_wait, GithubMirrorPolicy.formatWaitDuration(waitSec))
                        : "";
                    throw new IOException(I18n.t(S.distro_err_github_rate_limit, code, waitPart));
                }
                if (code == 401 && attachToken) {
                    throw new IOException(I18n.t(S.distro_err_github_token_401));
                }
                if (code == 403) {
                    throw new IOException(I18n.t(S.distro_err_mirror_403, cur));
                }
                throw new IOException("HTTP " + code + " for " + cur);
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static void validateHostAddresses(String host, Proxy proxy) throws IOException {
        if (host == null || host.isEmpty()) throw new IOException("Empty host");
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            if (proxy != null) return; /* Explicit HTTP proxy handles external DNS */
            String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : host;
            throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
        }
        if (addrs == null || addrs.length == 0) {
            throw new IOException(I18n.t(S.distro_err_dns, host));
        }
        for (InetAddress addr : addrs) {
            if (!CastWebLogic.isSafeRedirectAddress(addr)) {
                throw new IOException("Blocked local/private redirect address for " + host);
            }
        }
    }

    private static HttpClient.FetchTextResult fetchSmallTextHttpsConditional(
            Context app, String urlStr, boolean allowMirrorHost, Proxy proxy, String accept,
            String ifNoneMatch, int maxBytes, int connectTimeoutMs,
            HttpClient.CancelToken cancel) throws IOException {
        HttpURLConnection conn = openHttpsFollowingRedirects(
            app, urlStr, allowMirrorHost, proxy, accept, ifNoneMatch, connectTimeoutMs, cancel);
        try {
            if (conn.getResponseCode() == 304) {
                return new HttpClient.FetchTextResult(true, "", MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag")));
            }
            String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    if (bos.size() + n > maxBytes) {
                        throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
                    }
                    bos.write(buf, 0, n);
                }
                if (cancel != null) cancel.check();
                return new HttpClient.FetchTextResult(false, bos.toString(StandardCharsets.UTF_8.name()), etag);
            }
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    private static void downloadBoundedFileSynced(Context app, String url, boolean allowMirrorHost,
                                                  File dst, Proxy proxy,
                                                  int connectTimeoutMs, long expectedSize,
                                                  HttpClient.CancelToken cancel,
                                                  InstanceProvisioner.InstallListener progress) throws IOException {
        HttpURLConnection conn = openHttpsFollowingRedirects(
            app, url, allowMirrorHost, proxy, "text/html, */*;q=0.8", null, connectTimeoutMs, cancel);
        long contentLen = conn.getContentLengthLong();
        if (contentLen > CastWebLogic.MAX_BUNDLE_BYTES) {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
            throw new IOException(I18n.t(S.setsec_cast_web_err_size));
        }
        long denom = contentLen > 0L ? contentLen : expectedSize;
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            long done = 0L;
            long lastCb = 0L;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancel != null) cancel.check();
                done += n;
                if (done > CastWebLogic.MAX_BUNDLE_BYTES) {
                    throw new IOException(I18n.t(S.setsec_cast_web_err_size));
                }
                fos.write(buf, 0, n);
                if (progress != null && (done - lastCb >= 16384L || done == denom)) {
                    lastCb = done;
                    int pct = denom > 0L ? (20 + (int) Math.min(65L, (done * 65L) / denom)) : 40;
                    String sz = InstanceStore.formatBytes(done)
                        + (denom > 0L ? (" / " + InstanceStore.formatBytes(denom)) : "");
                    progress.onStage(I18n.t(S.setsec_cast_web_stage_download, sz), pct);
                }
            }
            if (cancel != null) cancel.check();
            fos.flush();
            fos.getFD().sync();
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) {
                throw new HttpClient.CancelledException();
            }
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    /** Extracts a positive incompatible {@code protocolMajor != PROTOCOL_MAJOR} when present in JSON. */
    private static int peekIncompatibleProtocolMajor(String json) {
        if (json == null || json.isEmpty()) return 0;
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        if (raw.length > CastWebLogic.MAX_MANIFEST_BYTES) return 0;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return 0;
            js.expect('{');
            int found = 0;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("protocolMajor".equals(k)) {
                    found = (int) js.readLongOrSkip();
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            return (found > 0 && found != CastWebLogic.PROTOCOL_MAJOR) ? found : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void writeTextAtomic(File dst, String content) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, "." + dst.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            try {
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (ErrnoException e) {
                throw new IOException("Atomic write failed for " + dst.getPath() + ": " + e.getMessage(), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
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

    private static void clearMetaCache() {
        synchronized (CACHE_LOCK) {
            cachedHtmlMtime = -1L;
            cachedHtmlLen = -1L;
            cachedMetaMtime = -1L;
            cachedMetaLen = -1L;
            cachedMetaPresent = false;
            cachedMeta = null;
        }
    }
}
