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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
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
import today.honkai.oronix.store.NixStoreLogic;
import today.honkai.oronix.store.NixStoreRepo;

/**
 * Official presets catalog cache (<filesDir>/presets-index.json) and isolated custom third-party
 * template sources (<filesDir>/template-sources/<sourceId>.json + PrefsStore custom_template_sources).
 */
public final class TemplateStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "presets-index.json";
    private static final String CATALOG_FILE = "presets-index.json";
    private static final String ETAG_FILE = "presets-index.etag";
    private static final String PREF_CUSTOM_SOURCES = "custom_template_sources";
    private static final String CUSTOM_SOURCES_DIR = "template-sources";

    private TemplateStore() {}

    public static final class RefreshResult {
        public final boolean notModified;
        public final int count;
        public final long updatedAtMs;

        RefreshResult(boolean notModified, int count, long updatedAtMs) {
            this.notModified = notModified;
            this.count = count;
            this.updatedAtMs = updatedAtMs;
        }
    }

    static final class AddedSourceResult {
        final TemplateSourceLogic.TemplateSourceSpec source;
        final RefreshResult refresh;

        AddedSourceResult(TemplateSourceLogic.TemplateSourceSpec source, RefreshResult refresh) {
            this.source = source;
            this.refresh = refresh;
        }
    }

    static final class SourceRefreshOutcome {
        final TemplateSourceLogic.TemplateSourceSpec source;
        final boolean success;
        final boolean notModified;
        final int count;
        final String error;

        SourceRefreshOutcome(TemplateSourceLogic.TemplateSourceSpec source, boolean success,
                             boolean notModified, int count, String error) {
            this.source = source;
            this.success = success;
            this.notModified = notModified;
            this.count = count;
            this.error = error != null ? error : "";
        }
    }

    static final class AllRefreshResult {
        final List<SourceRefreshOutcome> outcomes;
        final int updatedSources;
        final int upToDateSources;
        final int failedSources;
        final int totalUpdatedPresets;

        AllRefreshResult(List<SourceRefreshOutcome> outcomes, int updatedSources,
                         int upToDateSources, int failedSources, int totalUpdatedPresets) {
            this.outcomes = Collections.unmodifiableList(new ArrayList<>(outcomes));
            this.updatedSources = updatedSources;
            this.upToDateSources = upToDateSources;
            this.failedSources = failedSources;
            this.totalUpdatedPresets = totalUpdatedPresets;
        }
    }

    private static final class FetchedRemotePayload {
        final boolean notModified;
        final String body;
        final String etag;

        FetchedRemotePayload(boolean notModified, String body, String etag) {
            this.notModified = notModified;
            this.body = body != null ? body : "";
            this.etag = etag != null ? etag : "";
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    private static File customSourcesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CUSTOM_SOURCES_DIR);
    }

    private static File customCatalogFile(Context ctx, String sourceId) {
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return null;
        return new File(customSourcesDir(ctx), sourceId + ".json");
    }

    private static File customEtagFile(Context ctx, String sourceId) {
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return null;
        return new File(customSourcesDir(ctx), sourceId + ".etag");
    }

    private static Set<String> knownPackageSourceIds(Context ctx) {
        Set<String> ids = new HashSet<>();
        for (NixStoreLogic.SourceSpec s : NixStoreRepo.allSources(ctx)) {
            if (s != null && !s.id.isEmpty()) ids.add(s.id);
        }
        return ids;
    }

    /* ======================== SOURCE MANAGEMENT (CRUD) ======================== */

    public static List<TemplateSourceLogic.TemplateSourceSpec> listSources(Context ctx) {
        List<TemplateSourceLogic.TemplateSourceSpec> out = new ArrayList<>();
        out.add(TemplateSourceLogic.officialSource());
        out.addAll(listCustomSources(ctx));
        return out;
    }

    public static List<TemplateSourceLogic.TemplateSourceSpec> listCustomSources(Context ctx) {
        if (ctx == null) return new ArrayList<>();
        synchronized (LOCK) {
            String raw = PrefsStore.prefs(ctx).getString(PREF_CUSTOM_SOURCES, "");
            return TemplateSourceLogic.parseCustomSourcesJson(raw);
        }
    }

    private static void saveCustomSourcesLocked(Context ctx, List<TemplateSourceLogic.TemplateSourceSpec> list) {
        String encoded = TemplateSourceLogic.serializeCustomSourcesJson(list);
        PrefsStore.prefs(ctx).edit().putString(PREF_CUSTOM_SOURCES, encoded).apply();
    }

    static void mergeCustomSources(Context ctx, List<TemplateSourceLogic.TemplateSourceSpec> incoming) {
        if (ctx == null || incoming == null || incoming.isEmpty()) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = TemplateSourceLogic.parseCustomSourcesJson(
                PrefsStore.prefs(app).getString(PREF_CUSTOM_SOURCES, ""));
            List<TemplateSourceLogic.TemplateSourceSpec> merged = new ArrayList<>(cur);
            java.util.Set<String> seenIds = new HashSet<>();
            java.util.Set<String> seenUrls = new HashSet<>();
            for (TemplateSourceLogic.TemplateSourceSpec s : cur) {
                if (s != null) {
                    seenIds.add(s.id);
                    seenUrls.add(s.url);
                }
            }
            boolean changed = false;
            for (TemplateSourceLogic.TemplateSourceSpec s : incoming) {
                if (merged.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) break;
                if (s == null || !s.isValidCustom() || TemplateLogic.CATALOG_URL.equals(s.url)) continue;
                if (seenUrls.contains(s.url)) continue;
                String id = seenIds.contains(s.id)
                    ? TemplateSourceLogic.allocateCustomSourceId(s.name, s.url, merged)
                    : s.id;
                TemplateSourceLogic.TemplateSourceSpec next = new TemplateSourceLogic.TemplateSourceSpec(
                    id, s.name, s.url, false);
                if (next.isValidCustom() && seenIds.add(next.id) && seenUrls.add(next.url)) {
                    merged.add(next);
                    changed = true;
                }
            }
            if (changed) saveCustomSourcesLocked(app, merged);
        }
    }

    private static TemplateSourceLogic.TemplateSourceSpec prepareNewCustomSourceLocked(
            Context app, String rawName, String rawUrl, List<TemplateSourceLogic.TemplateSourceSpec> existing)
            throws IOException {
        String normUrl = TemplateSourceLogic.normalizeCatalogUrl(rawUrl);
        if (normUrl.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        if (existing.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            throw new IOException(I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
        }
        if (TemplateLogic.CATALOG_URL.equals(normUrl)) {
            throw new IOException(I18n.t(S.tpl_src_err_duplicate_url));
        }
        for (TemplateSourceLogic.TemplateSourceSpec s : existing) {
            if (normUrl.equals(s.url)) {
                throw new IOException(I18n.t(S.tpl_src_err_duplicate_url));
            }
        }
        String effName = TemplateSourceLogic.sanitizeSourceName(rawName, "");
        if (effName.isEmpty()) effName = TemplateSourceLogic.deriveSourceName(normUrl);
        String id = TemplateSourceLogic.allocateCustomSourceId(effName, normUrl, existing);
        TemplateSourceLogic.TemplateSourceSpec spec = new TemplateSourceLogic.TemplateSourceSpec(id, effName, normUrl, false);
        if (!spec.isValidCustom()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        return spec;
    }

    /** Validates and persists a new custom template source without fetching remote content. */
    static TemplateSourceLogic.TemplateSourceSpec addCustomSource(Context ctx, String name, String rawUrl)
            throws IOException {
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> list = listCustomSources(app);
            TemplateSourceLogic.TemplateSourceSpec spec = prepareNewCustomSourceLocked(app, name, rawUrl, list);
            list.add(spec);
            saveCustomSourcesLocked(app, list);
            return spec;
        }
    }

    /**
     * Validates a custom source URL, immediately fetches and validates the remote catalog JSON,
     * and only persists the source + cached catalog if remote validation succeeds.
     */
    static AddedSourceResult fetchAndAddCustomSource(Context ctx, String name, String rawUrl,
                                                     HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        TemplateSourceLogic.TemplateSourceSpec previewSpec;
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = listCustomSources(app);
            previewSpec = prepareNewCustomSourceLocked(app, name, rawUrl, cur);
        }

        FetchedRemotePayload payload = fetchRemoteJson(app, previewSpec.url, "", cancel);
        Set<String> knownPkgSources = knownPackageSourceIds(app);
        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCustomCatalogJson(
            payload.body, I18n.isChinese(), previewSpec, knownPkgSources);

        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = listCustomSources(app);
            TemplateSourceLogic.TemplateSourceSpec finalSpec = prepareNewCustomSourceLocked(app, name, rawUrl, cur);
            File catFile = customCatalogFile(app, finalSpec.id);
            File ef = customEtagFile(app, finalSpec.id);
            if (catFile == null || ef == null) {
                throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
            }
            atomicWrite(catFile, payload.body.getBytes(StandardCharsets.UTF_8));
            writeOrDeleteEtagLocked(ef, payload.etag);
            cur.add(finalSpec);
            saveCustomSourcesLocked(app, cur);
            long updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
            return new AddedSourceResult(finalSpec, new RefreshResult(false, parsed.size(), updatedAt));
        }
    }

    /** Removes a custom template source and cleans up its cached catalog and ETag files. */
    static boolean removeCustomSource(Context ctx, String sourceId) {
        if (ctx == null || !TemplateSourceLogic.isValidCustomSourceId(sourceId)) return false;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> list = listCustomSources(app);
            boolean removed = list.removeIf(s -> sourceId.equals(s.id));
            if (removed) saveCustomSourcesLocked(app, list);
            safeDeleteFile(customCatalogFile(app, sourceId));
            safeDeleteFile(customEtagFile(app, sourceId));
            return removed;
        }
    }

    static long sourceLastUpdatedAtMs(Context ctx, String sourceId) {
        if (ctx == null || sourceId == null || sourceId.isEmpty()) return 0L;
        if (TemplateSourceLogic.OFFICIAL_SOURCE_ID.equals(sourceId)) return lastUpdatedAtMs(ctx);
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return 0L;
        synchronized (LOCK) {
            File f = customCatalogFile(ctx, sourceId);
            if (isValidFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) {
                return Math.max(0L, f.lastModified());
            }
            return 0L;
        }
    }

    /* ======================== PRESET QUERIES ======================== */

    public static List<TemplateLogic.TemplateSpec> listOfficialPresets(Context ctx) {
        return loadOfficialPresets(ctx, I18n.isChinese());
    }

    static List<TemplateLogic.TemplateSpec> listCustomSourcePresets(
            Context ctx, TemplateSourceLogic.TemplateSourceSpec source) {
        if (ctx == null || source == null || !source.isValidCustom()) return Collections.emptyList();
        return loadCustomSourcePresets(ctx, source, I18n.isChinese(), knownPackageSourceIds(ctx));
    }

    public static List<TemplateLogic.TemplateSpec> listAll(Context ctx) {
        boolean zh = I18n.isChinese();
        List<TemplateLogic.TemplateSpec> out = new ArrayList<>();
        out.addAll(loadOfficialPresets(ctx, zh));
        List<TemplateSourceLogic.TemplateSourceSpec> customSources = listCustomSources(ctx);
        if (!customSources.isEmpty()) {
            Set<String> knownPkgSources = knownPackageSourceIds(ctx);
            for (TemplateSourceLogic.TemplateSourceSpec src : customSources) {
                out.addAll(loadCustomSourcePresets(ctx, src, zh, knownPkgSources));
            }
        }
        out.add(BuiltinTemplates.buildMinimal());
        return out;
    }

    /** Official-only default preset selector (third-party catalogs can never hijack the default preset). */
    public static String defaultPresetId(Context ctx) {
        return TemplateLogic.selectDefaultPresetId(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem());
    }

    /** Official-only quick-start preset selector for Home screen cards. */
    public static List<TemplateLogic.TemplateSpec> listQuickStartPresets(Context ctx, int limit) {
        return TemplateLogic.selectQuickStartPresets(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem(), limit);
    }

    public static TemplateLogic.TemplateSpec find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        if (BuiltinTemplates.isMinimalId(id)) return BuiltinTemplates.buildMinimal();
        if (TemplateSourceLogic.isScopedPresetId(id)) {
            String srcId = TemplateSourceLogic.extractSourceIdFromPresetId(id);
            for (TemplateSourceLogic.TemplateSourceSpec src : listCustomSources(ctx)) {
                if (srcId.equals(src.id)) {
                    for (TemplateLogic.TemplateSpec spec : listCustomSourcePresets(ctx, src)) {
                        if (id.equals(spec.id)) return spec;
                    }
                    break;
                }
            }
            return null;
        }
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
        String cachedJson = readCachedFileUtf8(catalogFile(ctx));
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

    private static List<TemplateLogic.TemplateSpec> loadCustomSourcePresets(
            Context ctx, TemplateSourceLogic.TemplateSourceSpec source,
            boolean preferChinese, Set<String> knownPkgSources) {
        if (source == null || !source.isValidCustom()) return Collections.emptyList();
        String cachedJson = readCachedFileUtf8(customCatalogFile(ctx, source.id));
        if (cachedJson == null) return Collections.emptyList();
        try {
            return TemplateLogic.parseCustomCatalogJson(cachedJson, preferChinese, source, knownPkgSources);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static String readCachedFileUtf8(File f) {
        synchronized (LOCK) {
            if (!isValidFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) return null;
            try {
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /* ======================== CATALOG REFRESH ======================== */

    /** Refreshes <filesDir>/presets-index.json from official oronix-packages with ETag & GitHub mirror failover. */
    public static RefreshResult refreshCatalog(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedFileUtf8(catalogFile(app));
            if (cached != null) {
                try {
                    TemplateLogic.parseCatalogJson(cached, false);
                    ifNoneMatch = readEtagLocked(etagFile(app));
                } catch (Throwable ignored) {}
            }
        }

        FetchedRemotePayload payload = fetchRemoteJson(app, TemplateLogic.CATALOG_URL, ifNoneMatch, cancel);
        if (payload.notModified) {
            int count = loadOfficialPresets(app, I18n.isChinese()).size();
            return new RefreshResult(true, count, lastUpdatedAtMs(app));
        }

        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCatalogJson(payload.body, I18n.isChinese());
        long updatedAt;
        synchronized (LOCK) {
            File catFile = catalogFile(app);
            atomicWrite(catFile, payload.body.getBytes(StandardCharsets.UTF_8));
            writeOrDeleteEtagLocked(etagFile(app), payload.etag);
            updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
        }
        return new RefreshResult(false, parsed.size(), updatedAt);
    }

    /** Refreshes either the official catalog or a custom third-party template source with ETag & mirror failover. */
    static RefreshResult refreshSource(Context ctx, TemplateSourceLogic.TemplateSourceSpec source,
                                       HttpClient.CancelToken cancel) throws IOException {
        if (source == null) throw new IOException(I18n.t(S.tpl_err_custom_catalog_invalid));
        if (source.isOfficial()) return refreshCatalog(ctx, cancel);
        if (!source.isValidCustom()) throw new IOException(I18n.t(S.tpl_src_err_url_invalid));

        Context app = ctx.getApplicationContext();
        Set<String> knownPkgSources = knownPackageSourceIds(app);
        File catFile = customCatalogFile(app, source.id);
        File ef = customEtagFile(app, source.id);
        if (catFile == null || ef == null) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }

        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedFileUtf8(catFile);
            if (cached != null) {
                try {
                    TemplateLogic.parseCustomCatalogJson(cached, false, source, knownPkgSources);
                    ifNoneMatch = readEtagLocked(ef);
                } catch (Throwable ignored) {}
            }
        }

        FetchedRemotePayload payload = fetchRemoteJson(app, source.url, ifNoneMatch, cancel);
        if (payload.notModified) {
            int count = loadCustomSourcePresets(app, source, I18n.isChinese(), knownPkgSources).size();
            return new RefreshResult(true, count, sourceLastUpdatedAtMs(app, source.id));
        }

        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCustomCatalogJson(
            payload.body, I18n.isChinese(), source, knownPkgSources);
        long updatedAt;
        synchronized (LOCK) {
            /* Guard against race where the user deleted this source while refresh was in flight. */
            boolean stillPresent = false;
            for (TemplateSourceLogic.TemplateSourceSpec s : listCustomSources(app)) {
                if (source.id.equals(s.id) && source.url.equals(s.url)) {
                    stillPresent = true;
                    break;
                }
            }
            if (!stillPresent) {
                return new RefreshResult(false, parsed.size(), System.currentTimeMillis());
            }
            atomicWrite(catFile, payload.body.getBytes(StandardCharsets.UTF_8));
            writeOrDeleteEtagLocked(ef, payload.etag);
            updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
        }
        return new RefreshResult(false, parsed.size(), updatedAt);
    }

    /** Refreshes official + all custom template sources sequentially, collecting per-source outcomes. */
    static AllRefreshResult refreshAllSources(Context ctx, HttpClient.CancelToken cancel,
                                              Consumer<String> onSourceStart) throws IOException {
        Context app = ctx.getApplicationContext();
        List<TemplateSourceLogic.TemplateSourceSpec> all = listSources(app);
        List<SourceRefreshOutcome> outcomes = new ArrayList<>(all.size());
        int updatedSources = 0;
        int upToDateSources = 0;
        int failedSources = 0;
        int totalUpdatedPresets = 0;

        for (TemplateSourceLogic.TemplateSourceSpec src : all) {
            if (cancel != null) cancel.check();
            if (onSourceStart != null) onSourceStart.accept(src.name);
            try {
                RefreshResult r = refreshSource(app, src, cancel);
                outcomes.add(new SourceRefreshOutcome(src, true, r.notModified, r.count, ""));
                if (r.notModified) {
                    upToDateSources++;
                } else {
                    updatedSources++;
                    totalUpdatedPresets += r.count;
                }
            } catch (HttpClient.CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                failedSources++;
                String err = e.getMessage() != null ? e.getMessage() : e.toString();
                outcomes.add(new SourceRefreshOutcome(src, false, false, 0, err));
            }
        }
        return new AllRefreshResult(outcomes, updatedSources, upToDateSources, failedSources, totalUpdatedPresets);
    }

    private static FetchedRemotePayload fetchRemoteJson(Context app, String targetUrl, String ifNoneMatch,
                                                        HttpClient.CancelToken cancel) throws IOException {
        String normUrl = TemplateSourceLogic.normalizeCatalogUrl(targetUrl);
        if (normUrl.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        String rawProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(app, normUrl, rawProxy);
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
                    return new FetchedRemotePayload(true, "", "");
                }

                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                String json;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    json = readCappedUtf8(in, TemplateLogic.MAX_CATALOG_JSON_BYTES, cancel);
                }
                if (json.trim().isEmpty()) {
                    throw new IOException(I18n.t(S.tplstore_err_remote_empty));
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return new FetchedRemotePayload(false, json, etag);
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

    private static String readEtagLocked(File ef) {
        if (!isValidFile(ef, 4096)) return "";
        try {
            String raw = new String(Files.readAllBytes(ef.toPath()), StandardCharsets.UTF_8);
            return MirrorLogic.sanitizeHeaderValue(raw);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeOrDeleteEtagLocked(File ef, String etag) throws IOException {
        if (ef == null) return;
        if (etag != null && !etag.isEmpty()) {
            atomicWrite(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8));
        } else {
            safeDeleteFile(ef);
        }
    }

    private static void safeDeleteFile(File f) {
        if (f != null && !isSymlink(f) && f.isFile()) {
            f.delete();
        }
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
        dst.imeAutoPopup = ImePolicyLogic.normalizeAutoPopupOverride(src.imeAutoPopup);
        if (dst.imeAutoPopup.isEmpty() && dst.disableAutoIme) {
            dst.imeAutoPopup = ImePolicyLogic.AUTO_POPUP_OFF;
        }
        dst.hwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(src.hwKbdMode);
        dst.hwKbdAutoShow = ImePolicyLogic.normalizeAutoPopupOverride(src.hwKbdAutoShow);
        dst.floatingBtnMode = ImePolicyLogic.normalizeFloatingBtnModeOverride(src.floatingBtnMode);
        dst.imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicyOverride(src.imeDismissPolicy);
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
        if (dir != null) {
            if (isSymlink(dir)) throw new IOException("Invalid catalog directory: " + dir.getName());
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("Unable to create directory: " + dir);
            }
            if (isSymlink(dir)) throw new IOException("Invalid catalog directory: " + dir.getName());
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
