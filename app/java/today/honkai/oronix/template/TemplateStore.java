package today.honkai.oronix.template;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.store.NixStoreRepo;

/** Official presets catalog cache (<filesDir>/presets-index.json) seeded from APK assets and refreshed over HTTP. */
public final class TemplateStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "presets-index.json";
    private static final String CATALOG_FILE = "presets-index.json";
    private static final String ETAG_FILE = "presets-index.etag";

    private TemplateStore() {}

    static final class RefreshResult {
        final boolean notModified;
        final int count;
        final long updatedAtMs;

        RefreshResult(boolean notModified, int count, long updatedAtMs) {
            this.notModified = notModified;
            this.count = count;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    public static List<TemplateLogic.TemplateSpec> listAll(Context ctx) {
        List<TemplateLogic.TemplateSpec> out = new ArrayList<>();
        out.addAll(loadOfficialPresets(ctx, I18n.isChinese()));
        out.add(BuiltinTemplates.buildMinimal());
        return out;
    }

    public static String defaultPresetId(Context ctx) {
        return TemplateLogic.selectDefaultPresetId(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem());
    }

    public static List<TemplateLogic.TemplateSpec> listQuickStartPresets(Context ctx, int limit) {
        return TemplateLogic.selectQuickStartPresets(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem(), limit);
    }

    public static TemplateLogic.TemplateSpec find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        if (BuiltinTemplates.isMinimalId(id)) return BuiltinTemplates.buildMinimal();
        for (TemplateLogic.TemplateSpec spec : loadOfficialPresets(ctx, I18n.isChinese())) {
            if (id.equals(spec.id)) return spec;
        }
        return null;
    }

    static long lastUpdatedAtMs(Context ctx) {
        synchronized (LOCK) {
            File f = catalogFile(ctx);
            if (isValidFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) {
                return Math.max(0L, f.lastModified());
            }
            return 0L;
        }
    }

    private static List<TemplateLogic.TemplateSpec> loadOfficialPresets(Context ctx, boolean preferChinese) {
        String cachedJson = readCachedCatalogJson(ctx);
        if (cachedJson != null) {
            try {
                return TemplateLogic.parseCatalogJson(cachedJson, preferChinese);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = ctx.getApplicationContext().getAssets().open(CATALOG_ASSET)) {
            String bundled = readCappedUtf8(in, TemplateLogic.MAX_CATALOG_JSON_BYTES, null);
            return TemplateLogic.parseCatalogJson(bundled, preferChinese);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static String readCachedCatalogJson(Context ctx) {
        synchronized (LOCK) {
            File f = catalogFile(ctx);
            if (!isValidFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) return null;
            try {
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /** Refreshes <filesDir>/presets-index.json from official oronix-packages with ETag & GitHub mirror failover. */
    static RefreshResult refreshCatalog(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedCatalogJson(app);
            if (cached != null) {
                try {
                    TemplateLogic.parseCatalogJson(cached, false);
                    File ef = etagFile(app);
                    if (isValidFile(ef, 4096)) {
                        String raw = new String(Files.readAllBytes(ef.toPath()), StandardCharsets.UTF_8);
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(raw);
                    }
                } catch (Throwable ignored) {}
            }
        }

        String rawProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, TemplateLogic.CATALOG_URL, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_err_catalog_refresh));
        }

        IOException lastErr = null;
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            int connectTimeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            HttpURLConnection conn = null;
            try {
                conn = HttpClient.openFollowingRedirects(
                    app, cand.url, proxy, MirrorLogic.ACCEPT_ANY, ifNoneMatch, null, connectTimeout, cancel);
                if (conn.getResponseCode() == 304) {
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                    }
                    int count = loadOfficialPresets(app, I18n.isChinese()).size();
                    return new RefreshResult(true, count, lastUpdatedAtMs(app));
                }

                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                String json;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    json = readCappedUtf8(in, TemplateLogic.MAX_CATALOG_JSON_BYTES, cancel);
                }
                if (json.trim().isEmpty()) {
                    throw new IOException(I18n.t(S.tplstore_err_remote_empty));
                }
                List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCatalogJson(json, I18n.isChinese());
                long updatedAt;
                synchronized (LOCK) {
                    File catFile = catalogFile(app);
                    atomicWrite(catFile, json.getBytes(StandardCharsets.UTF_8));
                    File ef = etagFile(app);
                    if (!etag.isEmpty()) {
                        atomicWrite(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (ef.isFile() && !isSymlink(ef)) {
                        ef.delete();
                    }
                    updatedAt = catFile.lastModified();
                    if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return new RefreshResult(false, parsed.size(), updatedAt);
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                if (e instanceof HttpClient.CancelledException) throw e;
                lastErr = e;
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            } finally {
                if (conn != null) {
                    if (cancel != null) cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException(I18n.t(S.tpl_err_catalog_refresh));
    }

    /* ======================== MODEL CONVERSIONS & IO HELPERS ======================== */

    static Instance.AppOverride toInstanceOverride(TemplateLogic.TemplateAppOverride src) {
        Instance.AppOverride dst = new Instance.AppOverride();
        dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
        dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.scale120 = ViewportLayoutLogic.clampScale120(src.scale120);
        dst.orientation = ViewportLayoutLogic.normalizeOrientation(src.orientation);
        dst.imeMode = ImePolicyLogic.normalizeImeModeOverride(src.imeMode);
        dst.disableAutoIme = src.disableAutoIme;
        dst.backMode = ViewportLayoutLogic.normalizeBackModeOverride(src.backMode);
        dst.windowSize = ViewportLayoutLogic.normalizeWindowSize(src.windowSize);
        dst.recipe = DesktopEntryLogic.normalizeRecipeOverride(src.recipe);
        dst.hidden = src.hidden;
        return dst;
    }

    static Instance.CustomApp toInstanceCustomApp(TemplateLogic.TemplateCustomApp src) {
        Instance.CustomApp dst = new Instance.CustomApp();
        dst.key = src.key;
        dst.name = src.name;
        dst.exec = src.exec;
        dst.terminal = src.terminal;
        dst.workDir = src.workDir;
        return dst;
    }

    private static String readCappedUtf8(InputStream in, int maxBytes, HttpClient.CancelToken cancel) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (bos.size() + n > maxBytes) {
                throw new IOException(I18n.t(S.tplstore_err_file_mb_limit, maxBytes / 1048576));
            }
            bos.write(buf, 0, n);
        }
        return bos.toString(StandardCharsets.UTF_8.name());
    }

    private static void atomicWrite(File target, byte[] content) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Unable to create directory: " + dir);
        }
        if (isSymlink(target) || target.isDirectory()) {
            throw new IOException("Invalid catalog file target: " + target.getName());
        }
        byte[] rnd = new byte[8];
        new SecureRandom().nextBytes(rnd);
        StringBuilder suffix = new StringBuilder(16);
        for (byte b : rnd) suffix.append(String.format(Locale.US, "%02x", b & 0xff));
        File tmp = new File(dir, "." + target.getName() + "." + suffix + ".tmp");
        FileDescriptor fd = null;
        try {
            fd = Os.open(tmp.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, 0600);
            int off = 0;
            while (off < content.length) {
                int w = Os.write(fd, content, off, content.length - off);
                if (w <= 0) throw new IOException("Short write updating " + target.getName());
                off += w;
            }
            Os.fsync(fd);
            Os.close(fd);
            fd = null;
            Os.rename(tmp.getPath(), target.getPath());
        } catch (ErrnoException | InterruptedIOException e) {
            throw new IOException(e.getMessage(), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            if (existsLstat(tmp)) {
                try { Os.remove(tmp.getPath()); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isValidFile(File f, int maxBytes) {
        return f != null && !isSymlink(f) && f.isFile() && f.length() > 0 && f.length() <= maxBytes;
    }

    private static boolean existsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }
}
