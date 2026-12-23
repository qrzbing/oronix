package today.honkai.oronix.store;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.ui.AsyncActionRunner;

/**
 * Curated Store catalog cache (<filesDir>/store-featured.json) seeded from APK assets and refreshed
 * silently in the background via ETag + GitHub mirror failover.
 */
final class StoreFeaturedStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "store-featured.json";
    private static final String CATALOG_FILE = "store-featured.json";
    private static final String ETAG_FILE = "store-featured.etag";
    private static final long REFRESH_THROTTLE_MS = 30L * 60L * 1000L;

    private static final AtomicBoolean REFRESHING = new AtomicBoolean(false);
    private static final AtomicLong LAST_ATTEMPT_MS = new AtomicLong(0L);

    private StoreFeaturedStore() {}

    static final class RefreshResult {
        final boolean notModified;
        final StoreFeaturedLogic.Catalog catalog;

        RefreshResult(boolean notModified, StoreFeaturedLogic.Catalog catalog) {
            this.notModified = notModified;
            this.catalog = catalog;
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    static StoreFeaturedLogic.Catalog load(Context ctx) {
        String cachedJson = readCachedCatalogJson(ctx);
        if (cachedJson != null) {
            try {
                return StoreFeaturedLogic.parseCatalogJson(cachedJson);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = ctx.getApplicationContext().getAssets().open(CATALOG_ASSET)) {
            String bundled = readCappedUtf8(in, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES, null);
            return StoreFeaturedLogic.parseCatalogJson(bundled);
        } catch (Throwable ignored) {
            return StoreFeaturedLogic.Catalog.EMPTY;
        }
    }

    private static String readCachedCatalogJson(Context ctx) {
        synchronized (LOCK) {
            File f = catalogFile(ctx);
            if (!isValidFile(f, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES)) return null;
            try {
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Triggers a silent, throttled, non-blocking background ETag refresh of store-featured.json.
     * Invokes {@code onUpdated} (on the background thread) only when a newer catalog is downloaded.
     */
    static void refreshIfStaleAsync(Context ctx, String effectiveProxy,
                                    Consumer<StoreFeaturedLogic.Catalog> onUpdated) {
        Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        long lastCheck = Math.max(LAST_ATTEMPT_MS.get(), StorePrefs.getFeaturedLastCheckMs(app));
        if (lastCheck > 0L && now >= lastCheck && (now - lastCheck) < REFRESH_THROTTLE_MS) {
            return;
        }
        if (!REFRESHING.compareAndSet(false, true)) return;
        LAST_ATTEMPT_MS.set(now);
        AsyncActionRunner.runBackground(() -> {
            try {
                RefreshResult res = refreshCatalog(app, effectiveProxy, null);
                StorePrefs.setFeaturedLastCheckMs(app, System.currentTimeMillis());
                if (!res.notModified && res.catalog != null && !res.catalog.isEmpty() && onUpdated != null) {
                    onUpdated.accept(res.catalog);
                }
            } catch (Throwable ignored) {
                /* Silent background refresh: never interrupt or nag the user when offline. */
            } finally {
                REFRESHING.set(false);
            }
        });
    }

    static RefreshResult refreshCatalog(Context ctx, String effectiveProxy,
                                        HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedCatalogJson(app);
            if (cached != null) {
                try {
                    StoreFeaturedLogic.parseCatalogJson(cached);
                    File ef = etagFile(app);
                    if (isValidFile(ef, 4096)) {
                        String raw = new String(Files.readAllBytes(ef.toPath()), StandardCharsets.UTF_8);
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(raw);
                    }
                } catch (Throwable ignored) {}
            }
        }

        String rawProxy = (effectiveProxy != null && !effectiveProxy.trim().isEmpty())
            ? effectiveProxy.trim() : PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, StoreFeaturedLogic.CATALOG_URL, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException("No candidate URL for featured catalog");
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
                    return new RefreshResult(true, load(app));
                }

                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                String json;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    json = readCappedUtf8(in, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES, cancel);
                }
                if (json.trim().isEmpty()) {
                    throw new IOException("Empty featured catalog response");
                }
                StoreFeaturedLogic.Catalog parsed = StoreFeaturedLogic.parseCatalogJson(json);
                synchronized (LOCK) {
                    atomicWrite(catalogFile(app), json.getBytes(StandardCharsets.UTF_8));
                    File ef = etagFile(app);
                    if (!etag.isEmpty()) {
                        atomicWrite(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (ef.isFile() && !isSymlink(ef)) {
                        ef.delete();
                    }
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return new RefreshResult(false, parsed);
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
        throw lastErr != null ? lastErr : new IOException("Failed to refresh featured catalog");
    }

    private static String readCappedUtf8(InputStream in, int maxBytes, HttpClient.CancelToken cancel) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (bos.size() + n > maxBytes) {
                throw new IOException("Featured catalog exceeds " + (maxBytes / 1048576) + " MB limit");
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
