package today.honkai.oronix;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Headless Turnip release discovery, disk caching, mirror failover, and verified ZIP download helpers. */
final class TurnipRepo {
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_RELEASES_JSON = 4 * 1024 * 1024;
    private static final String CACHE_FILE = "turnip-releases-banners.json";
    private static final String ETAG_FILE = "turnip-releases-banners.etag";
    private static final int ATOM_MAX_RELEASES = 6;

    private TurnipRepo() {}

    static final class FetchBundle {
        final List<TurnipLogic.TurnipRelease> target;
        final List<TurnipLogic.TurnipRelease> other;
        final boolean viaAtom;

        FetchBundle(List<TurnipLogic.TurnipRelease> target, List<TurnipLogic.TurnipRelease> other, boolean viaAtom) {
            this.target = target;
            this.other = other;
            this.viaAtom = viaAtom;
        }
    }

    static final class CachedReleases {
        final List<TurnipLogic.TurnipRelease> target;
        final List<TurnipLogic.TurnipRelease> other;
        final boolean fresh;

        CachedReleases(List<TurnipLogic.TurnipRelease> target, List<TurnipLogic.TurnipRelease> other, boolean fresh) {
            this.target = target;
            this.other = other;
            this.fresh = fresh;
        }
    }

    static CachedReleases readCachedReleases(Context app, boolean hostSide) {
        File cache = new File(app.getCacheDir(), CACHE_FILE);
        if (!cache.isFile() || cache.length() > MAX_RELEASES_JSON) return null;
        try {
            String raw = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
            List<TurnipLogic.TurnipRelease> target = parseReleases(raw, hostSide);
            if (target == null || target.isEmpty()) return null;
            List<TurnipLogic.TurnipRelease> other = parseReleases(raw, !hostSide);
            boolean fresh = (System.currentTimeMillis() - cache.lastModified()) < CACHE_TTL_MS;
            return new CachedReleases(target, other != null ? other : new ArrayList<>(), fresh);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static FetchBundle fetchReleasesOnline(Context app, String effProxy, boolean hostSide,
                                           CachedReleases cached, Distro.CancelToken cancel) throws Exception {
        Proxy proxy = Distro.parseProxy(effProxy);
        String mirrorMode = Distro.getGithubMirrorMode(app);
        String customMirror = Distro.getGithubCustomMirror(app);
        boolean isChinese = I18n.isChinese();
        File cache = new File(app.getCacheDir(), CACHE_FILE);
        File etagFile = new File(app.getCacheDir(), ETAG_FILE);
        boolean preferAtom = GithubMirrorPolicy.shouldPreferCnMirror(mirrorMode, isChinese, effProxy);
        if (preferAtom) {
            return fetchReleasesViaAtom(
                app, proxy, effProxy, mirrorMode, customMirror, isChinese, hostSide, cache, etagFile, cancel);
        }
        List<TurnipLogic.TurnipRelease> cachedTarget = cached != null ? cached.target : null;
        List<TurnipLogic.TurnipRelease> cachedOther = cached != null ? cached.other : null;
        try {
            return fetchReleasesViaRestApi(
                app, proxy, mirrorMode, customMirror, hostSide,
                cache, etagFile, cachedTarget, cachedOther, cancel);
        } catch (Throwable apiErr) {
            if (apiErr instanceof Distro.CancelledException || (cancel != null && cancel.isCancelled())) throw apiErr;
            try {
                return fetchReleasesViaAtom(
                    app, proxy, effProxy, mirrorMode, customMirror, isChinese, hostSide, cache, etagFile, cancel);
            } catch (Throwable atomErr) {
                if (atomErr instanceof Distro.CancelledException || (cancel != null && cancel.isCancelled())) throw atomErr;
                throw apiErr;
            }
        }
    }

    private static FetchBundle fetchReleasesViaRestApi(Context app, Proxy proxy, String mirrorMode,
                                                       String customMirror, boolean hostSide,
                                                       File cache, File etagFile,
                                                       List<TurnipLogic.TurnipRelease> cached,
                                                       List<TurnipLogic.TurnipRelease> cachedOther,
                                                       Distro.CancelToken cancel) throws Exception {
        String savedEtag = (cached != null && !cached.isEmpty()) ? readTrimmedFile(etagFile) : "";
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mirrorMode) && !customMirror.isEmpty()) {
            try {
                String mUrl = GithubMirrorPolicy.applyGithubMirror(MirrorLogic.TURNIP_RELEASES_URL, customMirror);
                Distro.FetchTextResult mr = Distro.fetchSmallTextConditional(
                    app, mUrl, proxy, "application/vnd.github+json", savedEtag,
                    MAX_RELEASES_JSON, GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS, cancel);
                if (mr.notModified && cached != null && !cached.isEmpty()) {
                    cache.setLastModified(System.currentTimeMillis());
                    if (!mr.etag.isEmpty()) writeFileUtf8Atomic(etagFile, mr.etag + "\n");
                    return new FetchBundle(cached, cachedOther != null ? cachedOther : new ArrayList<>(), false);
                }
                List<TurnipLogic.TurnipRelease> mp = parseReleases(mr.body, hostSide);
                if (!mp.isEmpty()) {
                    List<TurnipLogic.TurnipRelease> mo = parseReleases(mr.body, !hostSide);
                    writeFileUtf8Atomic(cache, mr.body);
                    if (!mr.etag.isEmpty()) writeFileUtf8Atomic(etagFile, mr.etag + "\n");
                    else etagFile.delete();
                    return new FetchBundle(mp, mo, false);
                }
            } catch (Throwable me) {
                if (me instanceof Distro.CancelledException || (cancel != null && cancel.isCancelled())) throw me;
            }
        }
        Distro.FetchTextResult res = Distro.fetchSmallTextConditional(
            app, MirrorLogic.TURNIP_RELEASES_URL, proxy, "application/vnd.github+json",
            savedEtag, MAX_RELEASES_JSON, 15000, cancel);
        if (res.notModified && cached != null && !cached.isEmpty()) {
            cache.setLastModified(System.currentTimeMillis());
            if (!res.etag.isEmpty()) writeFileUtf8Atomic(etagFile, res.etag + "\n");
            return new FetchBundle(cached, cachedOther != null ? cachedOther : new ArrayList<>(), false);
        }
        List<TurnipLogic.TurnipRelease> parsed = parseReleases(res.body, hostSide);
        List<TurnipLogic.TurnipRelease> parsedOther = parseReleases(res.body, !hostSide);
        writeFileUtf8Atomic(cache, res.body);
        if (!res.etag.isEmpty()) writeFileUtf8Atomic(etagFile, res.etag + "\n");
        else etagFile.delete();
        return new FetchBundle(parsed, parsedOther, false);
    }

    private static FetchBundle fetchReleasesViaAtom(Context app, Proxy proxy, String effProxy,
                                                    String mirrorMode, String customMirror, boolean isChinese,
                                                    boolean hostSide, File cache, File etagFile,
                                                    Distro.CancelToken cancel) throws Exception {
        List<GithubMirrorPolicy.CandidateUrl> atomCands = GithubMirrorPolicy.buildGithubCandidateUrls(
            TurnipLogic.TURNIP_RELEASES_ATOM_URL, mirrorMode, customMirror, isChinese, effProxy,
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
        List<TurnipLogic.AtomReleaseEntry> entries = null;
        String winningMirror = "";
        Throwable lastErr = null;
        for (GithubMirrorPolicy.CandidateUrl cand : atomCands) {
            if (cancel != null) cancel.check();
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                Distro.FetchTextResult res = Distro.fetchSmallTextConditional(
                    app, cand.url, proxy, "application/atom+xml, application/xml;q=0.9, */*;q=0.8",
                    null, MAX_RELEASES_JSON, timeout, cancel);
                List<TurnipLogic.AtomReleaseEntry> parsed = TurnipLogic.parseReleasesAtom(res.body, ATOM_MAX_RELEASES);
                if (!parsed.isEmpty()) {
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                    }
                    winningMirror = cand.mirrorPrefix;
                    entries = parsed;
                    break;
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            } catch (Throwable e) {
                if (e instanceof Distro.CancelledException || (cancel != null && cancel.isCancelled())) throw e;
                lastErr = e;
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            }
        }
        if (entries == null || entries.isEmpty()) {
            if (lastErr instanceof Exception) throw (Exception) lastErr;
            throw new IOException(lastErr != null ? lastErr.getMessage() : I18n.t(S.turnip_no_matching_releases));
        }

        List<TurnipLogic.TurnipRelease> hostReleases = new ArrayList<>();
        List<TurnipLogic.TurnipRelease> guestReleases = new ArrayList<>();
        JSONArray normalizedCache = new JSONArray();
        Throwable assetErr = null;

        for (TurnipLogic.AtomReleaseEntry entry : entries) {
            if (cancel != null) cancel.check();
            String expUrl = TurnipLogic.turnipExpandedAssetsUrl(entry.tag);
            if (expUrl.isEmpty()) continue;
            List<GithubMirrorPolicy.CandidateUrl> cands = orderedCandidatesWithPreferred(
                expUrl, winningMirror, mirrorMode, customMirror, isChinese, effProxy);
            List<TurnipLogic.TurnipAsset> hAssets = null;
            List<TurnipLogic.TurnipAsset> gAssets = null;
            for (GithubMirrorPolicy.CandidateUrl cand : cands) {
                if (cancel != null) cancel.check();
                int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
                try {
                    Distro.FetchTextResult res = Distro.fetchSmallTextConditional(
                        app, cand.url, proxy, "text/html, */*;q=0.8", null, MAX_RELEASES_JSON, timeout, cancel);
                    List<TurnipLogic.TurnipAsset> ha = TurnipLogic.parseExpandedAssetsHtml(
                        res.body, MirrorLogic.TURNIP_DEFAULT_REPO, entry.tag, true);
                    List<TurnipLogic.TurnipAsset> ga = TurnipLogic.parseExpandedAssetsHtml(
                        res.body, MirrorLogic.TURNIP_DEFAULT_REPO, entry.tag, false);
                    if (!ha.isEmpty() || !ga.isEmpty()) {
                        if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                        }
                        winningMirror = cand.mirrorPrefix;
                        hAssets = ha;
                        gAssets = ga;
                        break;
                    }
                    if (!cand.isMirrored()) {
                        /* Direct GitHub succeeded with 200 but this release simply has no matching assets. */
                        break;
                    }
                    if (GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                    }
                } catch (Throwable e) {
                    if (e instanceof Distro.CancelledException || (cancel != null && cancel.isCancelled())) throw e;
                    assetErr = e;
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                    }
                }
            }
            if (hAssets != null && !hAssets.isEmpty()) {
                hostReleases.add(new TurnipLogic.TurnipRelease(entry.tag, entry.date, hAssets));
            }
            if (gAssets != null && !gAssets.isEmpty()) {
                guestReleases.add(new TurnipLogic.TurnipRelease(entry.tag, entry.date, gAssets));
            }
            if ((hAssets != null && !hAssets.isEmpty()) || (gAssets != null && !gAssets.isEmpty())) {
                JSONObject ro = new JSONObject();
                ro.put("tag_name", entry.tag);
                ro.put("published_at", entry.date.isEmpty() ? "" : (entry.date + "T00:00:00Z"));
                JSONArray aa = new JSONArray();
                if (hAssets != null) appendAssetsJson(aa, hAssets);
                if (gAssets != null) appendAssetsJson(aa, gAssets);
                ro.put("assets", aa);
                normalizedCache.put(ro);
            }
        }
        List<TurnipLogic.TurnipRelease> target = hostSide ? hostReleases : guestReleases;
        List<TurnipLogic.TurnipRelease> other = hostSide ? guestReleases : hostReleases;
        if (target.isEmpty() && other.isEmpty()) {
            if (assetErr instanceof Exception) throw (Exception) assetErr;
            throw new IOException(I18n.t(S.turnip_no_matching_releases));
        }
        writeFileUtf8Atomic(cache, normalizedCache.toString());
        etagFile.delete();
        return new FetchBundle(target, other, true);
    }

    private static List<GithubMirrorPolicy.CandidateUrl> orderedCandidatesWithPreferred(
            String targetUrl, String preferredMirror, String mirrorMode,
            String customMirror, boolean isChinese, String effProxy) {
        List<GithubMirrorPolicy.CandidateUrl> base = GithubMirrorPolicy.buildGithubCandidateUrls(
            targetUrl, mirrorMode, customMirror, isChinese, effProxy,
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
        if (preferredMirror == null || preferredMirror.isEmpty()) return base;
        List<GithubMirrorPolicy.CandidateUrl> out = new ArrayList<>(base.size() + 1);
        for (GithubMirrorPolicy.CandidateUrl c : base) {
            if (preferredMirror.equals(c.mirrorPrefix)) out.add(c);
        }
        for (GithubMirrorPolicy.CandidateUrl c : base) {
            if (!preferredMirror.equals(c.mirrorPrefix)) out.add(c);
        }
        return out;
    }

    private static void appendAssetsJson(JSONArray dst, List<TurnipLogic.TurnipAsset> assets) throws Exception {
        for (TurnipLogic.TurnipAsset a : assets) {
            JSONObject ao = new JSONObject();
            ao.put("name", a.name);
            ao.put("browser_download_url", a.downloadUrl);
            ao.put("size", a.size);
            if (!a.sha256.isEmpty()) ao.put("digest", "sha256:" + a.sha256);
            dst.put(ao);
        }
    }

    private static String readTrimmedFile(File f) {
        if (f == null || !f.isFile()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeFileUtf8Atomic(File dst, String content) {
        File tmp = new File(dst.getParentFile(), dst.getName() + "." + Distro.TMP_SEQ.incrementAndGet() + ".tmp");
        try {
            Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Throwable ignored) {
            tmp.delete();
        }
    }

    static List<TurnipLogic.TurnipRelease> parseReleases(String json, boolean host) throws Exception {
        JSONArray arr = new JSONArray(json);
        List<TurnipLogic.TurnipRelease> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null || r.optBoolean("draft", false)) continue;
            String tag = r.optString("tag_name", "").trim();
            if (tag.isEmpty()) continue;
            String pub = r.optString("published_at", "");
            String date = pub.length() >= 10 ? pub.substring(0, 10) : "";
            JSONArray assetsArr = r.optJSONArray("assets");
            if (assetsArr == null) continue;
            List<TurnipLogic.TurnipAsset> assets = new ArrayList<>();
            for (int j = 0; j < assetsArr.length(); j++) {
                JSONObject a = assetsArr.optJSONObject(j);
                if (a == null) continue;
                String name = a.optString("name", "").trim();
                String variant = MirrorLogic.classifyTurnipVariant(name, tag, host);
                if (variant == null) continue;
                String url = MirrorLogic.normalizeUrl(a.optString("browser_download_url", ""));
                if (!url.startsWith("https://")) continue;
                String sha = MirrorLogic.normalizeSha256Digest(a.optString("digest", ""));
                long size = Math.max(0L, a.optLong("size", 0L));
                assets.add(new TurnipLogic.TurnipAsset(name, variant, url, sha, size));
            }
            if (assets.isEmpty()) continue;
            assets.sort(Comparator.comparingInt((TurnipLogic.TurnipAsset a) -> MirrorLogic.turnipVariantRank(a.variant))
                .thenComparing(a -> a.variant, String.CASE_INSENSITIVE_ORDER));
            out.add(new TurnipLogic.TurnipRelease(tag, date, assets));
        }
        return out;
    }

    private static List<GithubMirrorPolicy.CandidateUrl> prioritizeMirror(
            List<GithubMirrorPolicy.CandidateUrl> base, String preferredMirror) {
        if (preferredMirror == null || base.size() <= 1) return base;
        List<GithubMirrorPolicy.CandidateUrl> out = new ArrayList<>(base.size());
        for (GithubMirrorPolicy.CandidateUrl c : base) {
            if (preferredMirror.equals(c.mirrorPrefix)) out.add(c);
        }
        for (GithubMirrorPolicy.CandidateUrl c : base) {
            if (!preferredMirror.equals(c.mirrorPrefix)) out.add(c);
        }
        return out;
    }

    private static String withStagePrefix(String prefix, String text) {
        return (prefix == null || prefix.isEmpty()) ? text : (prefix + " · " + text);
    }

    static void downloadAssetZip(Context app, TurnipLogic.TurnipAsset asset, String effProxy,
                                 File dstZip, Distro.CancelToken cancel,
                                 Distro.InstallListener progress) throws Exception {
        downloadAssetZipWithMirror(app, asset, effProxy, null, dstZip, cancel, 0, 80, 86, "", progress);
    }

    private static String downloadAssetZipWithMirror(Context app, TurnipLogic.TurnipAsset asset,
                                                     String effProxy, String preferredMirror,
                                                     File dstZip, Distro.CancelToken cancel,
                                                     int pctStart, int pctDownloadEnd, int pctVerify,
                                                     String stagePrefix,
                                                     Distro.InstallListener progress) throws Exception {
        if (asset.size > MirrorLogic.TURNIP_MAX_BYTES) {
            throw new IOException(I18n.t(S.turnip_err_too_large));
        }
        Proxy proxy = Distro.parseProxy(effProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = prioritizeMirror(
            Distro.githubCandidateUrls(app, asset.downloadUrl, effProxy), preferredMirror);
        IOException lastErr = null;
        String winningMirror = null;
        Distro.CancelToken effCancel = cancel != null ? cancel : new Distro.CancelToken();
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            dstZip.delete();
            if (progress != null) {
                progress.onStage(
                    withStagePrefix(stagePrefix,
                        I18n.t(cand.isMirrored() ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh)),
                    pctStart);
            }
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            final boolean[] tooLarge = { false };
            try {
                Distro.downloadWithRedirects(app, cand.url, dstZip, proxy, timeout, effCancel, (done, total) -> {
                    if (done > MirrorLogic.TURNIP_MAX_BYTES) {
                        tooLarge[0] = true;
                        effCancel.cancel();
                        return;
                    }
                    if (progress == null) return;
                    long denom = total > 0 ? total : asset.size;
                    int span = Math.max(1, pctDownloadEnd - pctStart);
                    int pct = denom > 0
                        ? Math.min(pctDownloadEnd, pctStart + (int) ((done * span) / denom))
                        : pctStart;
                    if (pct == 0 && done > 0) pct = 1;
                    String sizePart = formatSize(done) + (denom > 0 ? (" / " + formatSize(denom)) : "");
                    progress.onStage(
                        withStagePrefix(stagePrefix, I18n.t(S.turnip_stage_downloading, asset.name, sizePart)),
                        pct);
                });
                if (tooLarge[0] || dstZip.length() > MirrorLogic.TURNIP_MAX_BYTES) {
                    throw new IOException(I18n.t(S.turnip_err_too_large));
                }
                if (!isZipFile(dstZip)) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                if (!asset.sha256.isEmpty()) {
                    if (progress != null) {
                        progress.onStage(withStagePrefix(stagePrefix, I18n.t(S.turnip_stage_sha256)), pctVerify);
                    }
                    String got = Distro.fileSha256(dstZip);
                    if (!asset.sha256.equals(got)) {
                        throw new IOException(I18n.t(S.turnip_err_sha256));
                    }
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                winningMirror = cand.mirrorPrefix;
                break;
            } catch (Distro.CancelledException ce) {
                if (tooLarge[0]) throw new IOException(I18n.t(S.turnip_err_too_large));
                throw ce;
            } catch (IOException ioe) {
                dstZip.delete();
                lastErr = ioe;
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            }
        }
        if (winningMirror == null) {
            throw lastErr != null ? lastErr : new IOException(I18n.t(S.turnip_op_failed));
        }
        return winningMirror;
    }

    static TurnipStore.DualInstallResult downloadAndInstallDual(
            Context app, TurnipLogic.DualTurnipPair pair, String effProxy,
            Distro.CancelToken cancel, Distro.InstallListener progress) throws Exception {
        if (pair == null || pair.hostAsset == null || pair.guestAsset == null) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        long seq = Distro.TMP_SEQ.incrementAndGet();
        File hostZip = new File(app.getCacheDir(), "turnip-dual-" + seq + "-host.zip");
        File guestZip = new File(app.getCacheDir(), "turnip-dual-" + seq + "-guest.zip");
        try {
            if (cancel != null) cancel.check();
            String winningMirror = downloadAssetZipWithMirror(
                app, pair.hostAsset, effProxy, null, hostZip, cancel,
                0, 34, 36, I18n.t(S.turnip_dual_prefix_host), progress);
            if (cancel != null) cancel.check();
            downloadAssetZipWithMirror(
                app, pair.guestAsset, effProxy, winningMirror, guestZip, cancel,
                38, 72, 74, I18n.t(S.turnip_dual_prefix_guest), progress);
            if (cancel != null) cancel.check();
            if (progress != null) progress.onStage(I18n.t(S.turnip_dual_stage_commit), 76);
            Distro.TurnipMeta hostMeta = new Distro.TurnipMeta(
                MirrorLogic.TURNIP_DEFAULT_REPO, pair.tag, pair.hostAsset.name, pair.variant, "", "");
            Distro.TurnipMeta guestMeta = new Distro.TurnipMeta(
                MirrorLogic.TURNIP_DEFAULT_REPO, pair.tag, pair.guestAsset.name, pair.variant, "", "");
            TurnipStore.DualInstallResult res = TurnipStore.commitDualTurnipZips(
                app, hostZip, hostMeta, guestZip, guestMeta);
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_done), 100);
            return res;
        } finally {
            hostZip.delete();
            guestZip.delete();
        }
    }

    static void downloadAndInstall(Context app, TurnipLogic.TurnipRelease rel, TurnipLogic.TurnipAsset asset,
                                   boolean targetIsHost, Instance targetInst, String effProxy,
                                   Distro.CancelToken cancel, Distro.InstallListener progress) throws Exception {
        File tmpZip = new File(app.getCacheDir(),
            "turnip-dl-" + System.currentTimeMillis() + "-" + Distro.TMP_SEQ.incrementAndGet() + ".zip");
        try {
            downloadAssetZip(app, asset, effProxy, tmpZip, cancel, progress);
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_extract), 94);
            Distro.TurnipMeta meta = new Distro.TurnipMeta(
                MirrorLogic.TURNIP_DEFAULT_REPO, rel.tag, asset.name, asset.variant, "", "");
            Distro.importTurnipZip(app, targetIsHost, targetInst, tmpZip, meta);
            if (targetIsHost) WaylandServer.clearCachedGpuFlags();
            if (progress != null) progress.onStage(I18n.t(S.turnip_stage_done), 100);
        } finally {
            tmpZip.delete();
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
