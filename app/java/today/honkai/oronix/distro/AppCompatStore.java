package today.honkai.oronix.distro;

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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;

/**
 * Hot-updatable app compatibility rules cache ({@code <filesDir>/app-recipes.json} + ETag),
 * seeded from APK asset {@code compat/app-recipes.json} and refreshed over HTTPS with GitHub mirror failover.
 */
public final class AppCompatStore {
    private static final Object LOCK = new Object();
    private static final String CACHE_FILE = "app-recipes.json";
    private static final String ETAG_FILE = "app-recipes.etag";
    private static volatile boolean loaded = false;

    private static final ExecutorService REFRESH_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixCompatRefresh");
        t.setDaemon(true);
        return t;
    });

    public enum RefreshOutcome {
        UPDATED,
        NOT_MODIFIED,
        FAILED
    }

    private AppCompatStore() {}

    private static File cacheFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CACHE_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    /** Returns the cached {@code app-recipes.json} mtime in epoch ms, or {@code 0L} when only bundled seed exists. */
    public static long lastUpdatedAtMs(Context ctx) {
        if (ctx == null) return 0L;
        synchronized (LOCK) {
            File cf = cacheFile(ctx.getApplicationContext());
            if (isValidFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
                return Math.max(0L, cf.lastModified());
            }
            return 0L;
        }
    }

    /** Returns {@code true} when a valid downloaded {@code app-recipes.json} cache exists on disk. */
    public static boolean isUsingCachedCopy(Context ctx) {
        if (ctx == null) return false;
        synchronized (LOCK) {
            return isValidFile(cacheFile(ctx.getApplicationContext()), AppCompatLogic.MAX_JSON_BYTES);
        }
    }

    /** Loads cached or bundled app compatibility rules into {@link DesktopEntryLogic} once per process. */
    public static AppCompatLogic.Rules ensureLoaded(Context ctx) {
        if (loaded || ctx == null) return DesktopEntryLogic.getActiveRules();
        synchronized (LOCK) {
            if (loaded) return DesktopEntryLogic.getActiveRules();
            AppCompatLogic.Rules rules = loadFromCacheOrAssetLocked(ctx.getApplicationContext());
            DesktopEntryLogic.setActiveRules(rules);
            loaded = true;
            return rules;
        }
    }

    private static AppCompatLogic.Rules loadFromCacheOrAssetLocked(Context app) {
        File cf = cacheFile(app);
        if (isValidFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
            try {
                byte[] raw = Files.readAllBytes(cf.toPath());
                return AppCompatLogic.parseJson(raw);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = app.getAssets().open(AppCompatLogic.ASSET_PATH)) {
            byte[] raw = readCappedBytes(in, AppCompatLogic.MAX_JSON_BYTES, null);
            return AppCompatLogic.parseJson(raw);
        } catch (Throwable ignored) {}
        return AppCompatLogic.defaultRules();
    }

    /**
     * Refreshes {@code <filesDir>/app-recipes.json} from {@code oronix-packages} with ETag & GitHub mirror failover.
     * Validates the JSON strictly before atomically replacing the cache and updating {@link DesktopEntryLogic}.
     * Returns {@code true} if new rules were fetched and applied, or {@code false} on HTTP 304 Not Modified.
     */
    public static boolean refresh(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            File cf = cacheFile(app);
            if (isValidFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
                try {
                    AppCompatLogic.parseJson(Files.readAllBytes(cf.toPath()));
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
            app, AppCompatLogic.REMOTE_URL, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException("No candidate URL for app-recipes.json");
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
                    ensureLoaded(app);
                    return false;
                }
                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                byte[] raw;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    raw = readCappedBytes(in, AppCompatLogic.MAX_JSON_BYTES, cancel);
                }
                AppCompatLogic.Rules parsed = AppCompatLogic.parseJson(raw);
                synchronized (LOCK) {
                    atomicWrite(cacheFile(app), raw);
                    File ef = etagFile(app);
                    if (!etag.isEmpty()) {
                        atomicWrite(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (ef.isFile() && !isSymlink(ef)) {
                        ef.delete();
                    }
                    DesktopEntryLogic.setActiveRules(parsed);
                    loaded = true;
                }
                AppCatalog.invalidateAll();
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return true;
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
        throw lastErr != null ? lastErr : new IOException("Failed to refresh app-recipes.json");
    }

    /**
     * Refreshes compat rules via ETag + mirror + PAT without throwing, reporting whether
     * new rules were applied ({@link RefreshOutcome#UPDATED}), unchanged ({@link RefreshOutcome#NOT_MODIFIED}),
     * or unreachable/failed ({@link RefreshOutcome#FAILED}).
     */
    public static RefreshOutcome refreshWithStatus(Context ctx, HttpClient.CancelToken cancel) {
        if (ctx == null) return RefreshOutcome.FAILED;
        try {
            boolean updated = refresh(ctx, cancel);
            return updated ? RefreshOutcome.UPDATED : RefreshOutcome.NOT_MODIFIED;
        } catch (Throwable ignored) {
            ensureLoaded(ctx);
            return RefreshOutcome.FAILED;
        }
    }

    /** Opportunistically refreshes compat rules without failing the caller on offline/network errors. */
    public static void refreshBestEffort(Context ctx, HttpClient.CancelToken cancel) {
        refreshWithStatus(ctx, cancel);
    }

    public static void refreshBestEffortAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        REFRESH_EXEC.execute(() -> refreshBestEffort(app, null));
    }

    private static byte[] readCappedBytes(InputStream in, int maxBytes, HttpClient.CancelToken cancel) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (bos.size() + n > maxBytes) {
                throw new IOException("app-recipes.json exceeds " + maxBytes + " byte limit");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void atomicWrite(File target, byte[] content) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Unable to create directory: " + dir);
        }
        if (isSymlink(target) || target.isDirectory()) {
            throw new IOException("Invalid compat file target: " + target.getName());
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
