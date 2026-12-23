package today.honkai.oronix;

import android.content.Context;
import android.system.Os;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Android-side Nix store operations wired over Distro, AppCatalog, and NixStoreLogic. */
final class NixStoreRepo {
    static final int AVAIL_NONE = 0;
    static final int AVAIL_LOCAL = 1;
    static final int AVAIL_REMOTE = 2;

    private static final int MAX_CMD_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PROFILE_GENS_SCAN = 30;
    private static final Object STATE_LOCK = new Object();

    static File storeDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "store");
    }

    private static File sourcesFile(Context ctx) {
        return new File(storeDir(ctx), "sources.json");
    }

    static File indexFile(Context ctx, String sourceId, String rev, String system) {
        if (rev == null || rev.isEmpty() || system == null || system.isEmpty()) return null;
        return new File(storeDir(ctx), NixStoreLogic.indexFileName(sourceId, rev, system));
    }

    private static File installedFile(Instance inst) {
        return new File(inst.rootfsDir(), "etc/oronix/installed.json");
    }

    static String currentSystem() {
        return MirrorLogic.nixSystemForAbi(Distro.deviceAbi());
    }

    static List<NixStoreLogic.SourceSpec> allSources(Context ctx) {
        List<NixStoreLogic.SourceSpec> out = new ArrayList<>();
        out.addAll(NixStoreLogic.builtinSources());
        out.addAll(Distro.getCustomSources(ctx));
        return out;
    }

    static NixStoreLogic.SourceSpec findSource(Context ctx, String sourceId) {
        if (sourceId != null && !sourceId.isEmpty()) {
            for (NixStoreLogic.SourceSpec s : allSources(ctx)) {
                if (s.id.equals(sourceId)) return s;
            }
        }
        return NixStoreLogic.SourceSpec.nixosUnstable();
    }

    static String resolveFlakeRef(Context ctx, NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceState st) {
        if (NixStoreLogic.isBuiltinLocalSource(spec)) {
            return spec.flakeUrl;
        }
        if (spec == null || spec.isChannel()) {
            return st != null ? st.flakeRef(isSourceStorePresent(ctx, st)) : "";
        }
        if (st != null && isSourceStorePresent(ctx, st) && NixStoreLogic.isValidNarHash(st.narHash)) {
            return st.flakeRef(true);
        }
        return spec.flakeUrl;
    }

    static void deleteCustomSourceState(Context ctx, String sourceId) {
        if (!NixStoreLogic.isValidSourceId(sourceId) || NixStoreLogic.isBuiltinSourceId(sourceId)) return;
        synchronized (STATE_LOCK) {
            File f = sourcesFile(ctx);
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(f));
            if (map.remove(sourceId) != null) {
                try { Distro.writeTextIfChanged(f, NixStoreLogic.serializeSourcesJson(map)); } catch (IOException ignored) {}
            }
        }
        pruneOldIndexes(storeDir(ctx), sourceId, "");
        Distro.unpinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + sourceId);
    }

    static NixStoreLogic.SourceState loadSource(Context ctx, String sourceId) {
        String sid = NixStoreLogic.isValidSourceId(sourceId) ? sourceId : NixStoreLogic.DEFAULT_SOURCE_ID;
        synchronized (STATE_LOCK) {
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(sourcesFile(ctx)));
            NixStoreLogic.SourceState st = map.get(sid);
            return st != null ? st : NixStoreLogic.SourceState.defaultFor(sid);
        }
    }

    private static void saveSource(Context ctx, NixStoreLogic.SourceState st) throws IOException {
        synchronized (STATE_LOCK) {
            File f = sourcesFile(ctx);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(f));
            map.put(st.sourceId, st);
            Distro.writeTextIfChanged(f, NixStoreLogic.serializeSourcesJson(map));
        }
    }

    static boolean isSourceStorePresent(Context ctx, NixStoreLogic.SourceState st) {
        if (st == null || !NixStoreLogic.isValidStorePath(st.storePath)) return false;
        return isStorePathDir(ctx, st.storePath);
    }

    private static boolean isStorePathDir(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        return new File(Distro.sharedNixDir(ctx), sub).isDirectory();
    }

    static boolean isLocalStorePathPresent(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        return new File(Distro.sharedNixDir(ctx), sub).exists();
    }

    static int sourceRevAvailability(Context ctx, NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceRev rev) {
        if (spec == null || rev == null || rev.rev.isEmpty()) return AVAIL_NONE;
        if (isStorePathDir(ctx, rev.storePath) && NixStoreLogic.isValidNarHash(rev.narHash)) {
            if (spec.isChannel()) {
                File idx = indexFile(ctx, spec.id, rev.rev, currentSystem());
                return (idx != null && idx.isFile() && idx.length() > 0) ? AVAIL_LOCAL : AVAIL_NONE;
            }
            return AVAIL_LOCAL;
        }
        return (spec.isFlake() && rev.isRemoteRefetchable()) ? AVAIL_REMOTE : AVAIL_NONE;
    }

    static void ensureDefaultSourcePinned(Context ctx, NixStoreLogic.SourceState st) {
        if (st != null && isSourceStorePresent(ctx, st)) {
            Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + st.sourceId, st.storePath);
        }
    }

    static int countIndexedPackages(Context ctx, NixStoreLogic.SourceState st) {
        File idx = indexFile(ctx, st.sourceId, st.rev, currentSystem());
        if (idx == null || !idx.isFile() || idx.length() == 0) return -1;
        try (FileInputStream in = new FileInputStream(idx)) {
            return NixStoreLogic.countLines(in);
        } catch (IOException e) {
            return -1;
        }
    }

    static NixStoreLogic.SearchResult search(Context ctx, NixStoreLogic.SourceState st,
                                             String query, int limit) throws IOException {
        File idx = indexFile(ctx, st.sourceId, st.rev, currentSystem());
        if (idx == null || !idx.isFile()) return new NixStoreLogic.SearchResult(Collections.emptyList(), 0);
        try (FileInputStream in = new FileInputStream(idx)) {
            return NixStoreLogic.searchIndex(in, query, limit);
        }
    }

    static final class RefreshResult {
        final NixStoreLogic.SourceState source;
        final int packageCount;
        final boolean reusedStore;
        final String previousRev;
        final boolean revChanged;

        RefreshResult(NixStoreLogic.SourceState source, int packageCount, boolean reusedStore,
                      String previousRev, boolean revChanged) {
            this.source = source;
            this.packageCount = packageCount;
            this.reusedStore = reusedStore;
            this.previousRev = previousRev != null ? previousRev : "";
            this.revChanged = revChanged;
        }
    }

    static final class UpdateInfo {
        final NixStoreLogic.SourceSpec spec;
        final NixStoreLogic.SourceState state;
        final NixStoreLogic.PkgRow row;
        final boolean sameVersion;
        final boolean isForward;

        UpdateInfo(NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceState state,
                   NixStoreLogic.PkgRow row, boolean sameVersion, boolean isForward) {
            this.spec = spec;
            this.state = state;
            this.row = row;
            this.sameVersion = sameVersion;
            this.isForward = isForward;
        }
    }

    /**
     * Fetches git-revision, nixexprs.tar.xz (only when the rev is not already in shared /nix), and streams
     * packages.json.br through guest brotli straight into a trimmed TSV index without writing 400 MB to flash.
     */
    static RefreshResult refreshSource(Context ctx, Instance inst, String sourceId,
                                       Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceSpec spec = findSource(ctx, sourceId);
        String sid = spec.id;
        String system = currentSystem();
        if (system == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, Distro.deviceAbi()));
        Distro.ensureSharedNix(ctx);
        Distro.syncRuntimeConfig(ctx, inst);

        if (spec.isFlake()) {
            return refreshFlakeSource(ctx, inst, spec, system, cancel, onStatus);
        }

        MirrorLogic.MirrorSpec mirror = Distro.effectiveMirror(ctx, inst);
        String chanUrl = MirrorLogic.nixChannelUrl(mirror, sid);
        Proxy proxy = Distro.parseProxy(inst.effectiveProxy(ctx));
        String guestProxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();

        status(onStatus, I18n.t(S.repo_stage_fetch_rev, MirrorLogic.displayName(mirror)));
        String revRaw = Distro.fetchSmallText(ctx, chanUrl + "/git-revision", proxy, 4096, cancel);
        String newRev = NixStoreLogic.parseGitRevision(revRaw);
        if (newRev.isEmpty()) {
            throw new IOException(I18n.t(S.repo_err_invalid_rev));
        }

        NixStoreLogic.SourceState cur = loadSource(ctx, sid);
        String storePath;
        String narHash;
        boolean reused = false;
        if (newRev.equals(cur.rev) && isSourceStorePresent(ctx, cur) && NixStoreLogic.isValidNarHash(cur.narHash)) {
            storePath = cur.storePath;
            narHash = cur.narHash;
            reused = true;
        } else if (NixStoreLogic.DEFAULT_REV.equals(newRev) && isStorePathDir(ctx, NixStoreLogic.DEFAULT_STORE_PATH)) {
            storePath = NixStoreLogic.DEFAULT_STORE_PATH;
            narHash = NixStoreLogic.DEFAULT_NAR_HASH;
            reused = true;
        } else {
            File tmpTar = new File(tmpDir, "oronix-nixexprs-" + System.nanoTime() + ".tar.xz");
            try {
                status(onStatus, I18n.t(S.repo_stage_dl_nixpkgs, NixStoreLogic.shortRev(newRev)));
                Distro.downloadWithRedirects(ctx, chanUrl + "/nixexprs.tar.xz", tmpTar, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_nixpkgs_label), done, total)));
                synchronized (Distro.NIX_LOCK) {
                    Distro.enterNixLock();
                    try {
                        if (cancel != null) cancel.check();
                        status(onStatus, I18n.t(S.repo_stage_import_nixpkgs));
                        String cmd = NixStoreLogic.buildPrefetchTarballCmd(
                            "/tmp/" + tmpTar.getName(), "nixpkgs-" + NixStoreLogic.shortRev(newRev));
                        Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, guestProxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
                        if (r.exitCode != 0) {
                            throw Distro.guestCommandFailed(ctx, "nix", inst.id, r,
                                I18n.t(S.repo_err_import_nixpkgs, NixStoreLogic.extractError(r.exitCode, r.output)));
                        }
                        NixStoreLogic.PrefetchResult pr = NixStoreLogic.parsePrefetchJson(r.output);
                        storePath = pr.storePath;
                        narHash = pr.narHash;
                    } finally {
                        Distro.exitNixLock();
                    }
                }
            } finally {
                tmpTar.delete();
            }
        }
        Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + sid, storePath);

        File dir = storeDir(ctx);
        dir.mkdirs();
        File idxFile = indexFile(ctx, sid, newRev, system);
        int count;
        if (idxFile != null && idxFile.isFile() && idxFile.length() > 0) {
            count = countIndexedPackages(ctx, new NixStoreLogic.SourceState(sid, newRev, narHash, storePath, 0L));
        } else {
            File tmpBr = new File(tmpDir, "oronix-packages-" + System.nanoTime() + ".json.br");
            File tmpTsv = new File(dir, idxFile.getName() + ".part");
            try {
                status(onStatus, I18n.t(S.repo_stage_dl_index));
                Distro.downloadWithRedirects(ctx, chanUrl + "/packages.json.br", tmpBr, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_index_label), done, total)));
                if (!new File(rootfs, "usr/bin/brotli").exists()) {
                    synchronized (Distro.NIX_LOCK) {
                        Distro.enterNixLock();
                        try {
                            status(onStatus, I18n.t(S.distro_stage_install_brotli));
                            Distro.ensureBrotli(ctx, inst, cancel);
                        } finally {
                            Distro.exitNixLock();
                        }
                    }
                }
                status(onStatus, I18n.t(S.repo_stage_trim_index));
                String brCmd = "brotli -dc " + DesktopLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                int[] written = { 0 };
                long detailed;
                try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                    detailed = Distro.runGuestCmdStreamDetailed(ctx, rootfs, "", brCmd, cancel, in -> {
                        written[0] = NixStoreLogic.trimPackagesJson(in, fos, system,
                            n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                        /* Drain trailing whitespace/newline so brotli exits 0 instead of SIGPIPE. */
                        byte[] drain = new byte[4096];
                        while (in.read(drain, 0, drain.length) > 0) {}
                    });
                }
                int rc = PtyBridge.exitCodeOf(detailed);
                if (rc != 0 || written[0] <= 0) {
                    throw Distro.guestCommandFailed(ctx, "brotli", inst.id,
                        rc, PtyBridge.wasSignaled(detailed), "", I18n.t(S.repo_err_index_decode, rc));
                }
                idxFile.delete();
                if (!tmpTsv.renameTo(idxFile)) throw new IOException(I18n.t(S.repo_err_save_index));
                count = written[0];
            } finally {
                tmpBr.delete();
                tmpTsv.delete();
            }
        }

        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(newRev, narHash, storePath, "", System.currentTimeMillis()));
        saveSource(ctx, next);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !newRev.equals(cur.rev));
    }

    private static RefreshResult refreshFlakeSource(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                    String system, Distro.CancelToken cancel,
                                                    Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceState cur = loadSource(ctx, spec.id);
        NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(ctx, inst, spec.flakeUrl, I18n.t(S.repo_stage_fetch_flake_meta, spec.name), cancel, onStatus);
        boolean reused = !meta.storePath.isEmpty() && meta.storePath.equals(cur.storePath);
        if (NixStoreLogic.isValidStorePath(meta.storePath)) {
            Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id, meta.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(meta.rev, meta.narHash, meta.storePath, meta.lockedUrl, System.currentTimeMillis()));
        File idxFile = indexFile(ctx, spec.id, meta.rev, system);
        int count;
        if (reused && spec.indexUrl.isEmpty() && idxFile != null && idxFile.isFile() && idxFile.length() > 0) {
            count = countIndexedPackages(ctx, next);
        } else {
            count = buildFlakeIndex(ctx, inst, spec, resolveFlakeRef(ctx, spec, next),
                meta.inputStorePaths, idxFile, system, cancel, onStatus);
        }
        saveSource(ctx, next);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !meta.rev.equals(cur.rev));
    }

    static RefreshResult switchSourceToRev(Context ctx, Instance inst, String sourceId,
                                           NixStoreLogic.SourceRev target,
                                           Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceSpec spec = findSource(ctx, sourceId);
        String system = currentSystem();
        if (system == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, Distro.deviceAbi()));
        Distro.ensureSharedNix(ctx);
        Distro.syncRuntimeConfig(ctx, inst);
        NixStoreLogic.SourceState cur = loadSource(ctx, spec.id);
        int avail = sourceRevAvailability(ctx, spec, target);
        if (avail == AVAIL_NONE) throw new IOException(I18n.t(S.repo_err_history_gc));

        NixStoreLogic.SourceRev resolved;
        List<String> inputStorePaths = Collections.emptyList();
        boolean reused;
        if (avail == AVAIL_LOCAL) {
            resolved = new NixStoreLogic.SourceRev(target.rev, target.narHash, target.storePath, target.lockedUrl,
                target.updatedAtMs > 0 ? target.updatedAtMs : System.currentTimeMillis());
            reused = true;
            status(onStatus, I18n.t(S.repo_stage_switching_rev, resolved.shortRev()));
        } else {
            NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(ctx, inst, target.lockedUrl,
                I18n.t(S.repo_stage_refetching_rev, spec.name, target.shortRev()), cancel, onStatus);
            if (!NixStoreLogic.isValidStorePath(meta.storePath)) throw new IOException(I18n.t(S.repo_err_history_store_path));
            resolved = new NixStoreLogic.SourceRev(
                !meta.rev.isEmpty() ? meta.rev : target.rev,
                !meta.narHash.isEmpty() ? meta.narHash : target.narHash,
                meta.storePath,
                !meta.lockedUrl.isEmpty() ? meta.lockedUrl : target.lockedUrl,
                System.currentTimeMillis());
            inputStorePaths = meta.inputStorePaths;
            reused = false;
        }
        if (NixStoreLogic.isValidStorePath(resolved.storePath)) {
            Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id, resolved.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur, resolved);
        File idxFile = indexFile(ctx, spec.id, resolved.rev, system);
        int count;
        if (idxFile != null && idxFile.isFile() && idxFile.length() > 0 && (spec.isChannel() || reused)) {
            count = countIndexedPackages(ctx, next);
        } else if (spec.isFlake()) {
            if (inputStorePaths.isEmpty()) inputStorePaths = readFlakeLockInputStorePaths(ctx, resolved.storePath);
            count = buildFlakeIndex(ctx, inst, spec, resolveFlakeRef(ctx, spec, next),
                inputStorePaths, idxFile, system, cancel, onStatus);
        } else {
            throw new IOException(I18n.t(S.repo_err_history_index_missing));
        }
        saveSource(ctx, next);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !resolved.rev.equals(cur.rev));
    }

    /** Locks an unfetched flake source into shared /nix + sources.json and prefetches its locked inputs from the primary mirror. */
    static NixStoreLogic.SourceState ensureFlakeSourceFetched(Context ctx, Instance inst,
                                                              NixStoreLogic.SourceSpec spec,
                                                              Distro.CancelToken cancel,
                                                              Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceState cur = loadSource(ctx, spec != null ? spec.id : "");
        if (spec == null || !spec.isFlake() || spec.flakeUrl.isEmpty() || NixStoreLogic.isBuiltinLocalSource(spec)) return cur;
        if (isSourceStorePresent(ctx, cur) && NixStoreLogic.isValidNarHash(cur.narHash)) return cur;
        Distro.ensureSharedNix(ctx);
        NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(
            ctx, inst, spec.flakeUrl, I18n.t(S.repo_stage_fetch_flake_meta, spec.name), cancel, onStatus);
        if (NixStoreLogic.isValidStorePath(meta.storePath)) {
            Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id, meta.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(meta.rev, meta.narHash, meta.storePath, meta.lockedUrl, System.currentTimeMillis()));
        if (NixStoreLogic.isValidStorePath(next.storePath)) {
            saveSource(ctx, next);
        }
        if (!meta.inputStorePaths.isEmpty()) {
            synchronized (Distro.NIX_LOCK) {
                Distro.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    prefetchFlakeInputsLocked(ctx, inst, meta.inputStorePaths, cancel, onStatus);
                } finally {
                    Distro.exitNixLock();
                }
            }
        }
        return next;
    }

    private static void prefetchFlakeInputsLocked(Context ctx, Instance inst, List<String> inputStorePaths,
                                                  Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        if (inputStorePaths == null || inputStorePaths.isEmpty()) return;
        List<String> missing = new ArrayList<>();
        for (String p : inputStorePaths) {
            if (!isLocalStorePathPresent(ctx, p)) missing.add(p);
        }
        if (missing.isEmpty()) return;
        String primary = Distro.isManualMirror(ctx, inst)
            ? "" : MirrorLogic.nixPrimarySubstituter(Distro.effectiveMirror(ctx, inst));
        String preCmd = NixStoreLogic.buildPrefetchStorePathsCmd(missing, primary);
        if (!preCmd.isEmpty()) {
            status(onStatus, I18n.t(S.repo_stage_prefetch_deps));
            Distro.runGuestCmdFull(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), preCmd, 64 * 1024, cancel, onStatus);
        }
    }

    private static NixStoreLogic.FlakeMeta fetchFlakeMeta(Context ctx, Instance inst, String flakeUrl, String label,
                                                          Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                status(onStatus, label);
                Distro.CmdResult mr = Distro.runGuestCmdFull(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    NixStoreLogic.buildFlakeMetadataCmd(flakeUrl), MAX_CMD_BYTES, cancel, onStatus);
                if (mr.exitCode != 0) {
                    throw Distro.guestCommandFailed(ctx, "nix", inst.id, mr,
                        I18n.t(S.repo_err_fetch_flake, NixStoreLogic.extractError(mr.exitCode, mr.output)));
                }
                return NixStoreLogic.parseFlakeMetadataJson(mr.output);
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    private static List<String> readFlakeLockInputStorePaths(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return Collections.emptyList();
        File lockFile = new File(new File(Distro.sharedNixDir(ctx), sub), "flake.lock");
        if (!lockFile.isFile()) return Collections.emptyList();
        return NixStoreLogic.parseFlakeLockInputStorePaths(readTextOrEmpty(lockFile));
    }

    private static int buildFlakeIndex(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                       String flakeRef, List<String> inputStorePaths, File idxFile, String system,
                                       Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Proxy proxy = Distro.parseProxy(inst.effectiveProxy(ctx));
        String guestProxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();
        File dir = storeDir(ctx);
        dir.mkdirs();
        File tmpTsv = new File(dir, idxFile.getName() + ".part");
        File tmpBr = new File(tmpDir, "oronix-src-" + System.nanoTime() + ".json.br");
        File tmpJson = new File(tmpDir, "oronix-search-" + System.nanoTime() + ".json");
        int[] written = { 0 };
        try {
            if (!spec.indexUrl.isEmpty()) {
                if (spec.indexUrl.toLowerCase(Locale.ROOT).endsWith(".br")) {
                    status(onStatus, I18n.t(S.repo_stage_dl_source_index, spec.name));
                    Distro.downloadWithRedirects(ctx, spec.indexUrl, tmpBr, proxy, cancel,
                        (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_index_label), done, total)));
                    if (!new File(rootfs, "usr/bin/brotli").exists()) {
                        synchronized (Distro.NIX_LOCK) {
                            Distro.enterNixLock();
                            try { Distro.ensureBrotli(ctx, inst, cancel); }
                            finally { Distro.exitNixLock(); }
                        }
                    }
                    status(onStatus, I18n.t(S.repo_stage_trim_index));
                    String brCmd = "brotli -dc " + DesktopLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                    long detailed;
                    try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                        detailed = Distro.runGuestCmdStreamDetailed(ctx, rootfs, "", brCmd, cancel, in -> {
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                            byte[] drain = new byte[4096];
                            while (in.read(drain, 0, drain.length) > 0) {}
                        });
                    }
                    int rc = PtyBridge.exitCodeOf(detailed);
                    if (rc != 0) {
                        throw Distro.guestCommandFailed(ctx, "brotli", inst.id,
                            rc, PtyBridge.wasSignaled(detailed), "", I18n.t(S.repo_err_index_decompress, rc));
                    }
                } else {
                    status(onStatus, I18n.t(S.repo_stage_stream_source_index, spec.name));
                    try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                        Distro.streamUrl(ctx, spec.indexUrl, proxy, cancel, in ->
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n))));
                    }
                }
            } else {
                synchronized (Distro.NIX_LOCK) {
                    Distro.enterNixLock();
                    try {
                        if (cancel != null) cancel.check();
                        prefetchFlakeInputsLocked(ctx, inst, inputStorePaths, cancel, onStatus);
                        if (cancel != null) cancel.check();
                        status(onStatus, I18n.t(S.repo_stage_scan_flake, spec.name));
                        Distro.CmdResult sr = Distro.runGuestCmdFull(ctx, rootfs, guestProxy,
                            NixStoreLogic.buildFlakeSearchCmd(flakeRef, "/tmp/" + tmpJson.getName()),
                            256 * 1024, cancel, onStatus);
                        if (sr.exitCode != 0) {
                            throw Distro.guestCommandFailed(ctx, "nix", inst.id, sr,
                                I18n.t(S.repo_err_scan_flake, NixStoreLogic.extractError(sr.exitCode, sr.output)));
                        }
                        if (!tmpJson.isFile() || tmpJson.length() == 0) {
                            throw new IOException(I18n.t(S.repo_err_scan_flake_empty));
                        }
                        try (FileInputStream in = new FileInputStream(tmpJson);
                             FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                        }
                    } finally {
                        Distro.exitNixLock();
                    }
                }
            }
            if (written[0] <= 0) {
                throw new IOException(I18n.t(S.repo_err_no_pkgs_for_sys, spec.name, system));
            }
            idxFile.delete();
            if (!tmpTsv.renameTo(idxFile)) throw new IOException(I18n.t(S.repo_err_save_index));
            return written[0];
        } finally {
            tmpBr.delete();
            tmpJson.delete();
            tmpTsv.delete();
        }
    }

    static void pruneOrphanedIndexes(Context ctx) {
        Map<String, NixStoreLogic.SourceState> map;
        synchronized (STATE_LOCK) {
            map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(sourcesFile(ctx)));
        }
        if (!map.containsKey(NixStoreLogic.DEFAULT_SOURCE_ID)) {
            map.put(NixStoreLogic.DEFAULT_SOURCE_ID, NixStoreLogic.SourceState.defaultFor(NixStoreLogic.DEFAULT_SOURCE_ID));
        }
        for (NixStoreLogic.SourceState st : map.values()) pruneOrphanedIndexesFor(ctx, st);
    }

    static void deleteAllTsvCaches(Context ctx) {
        File[] files = storeDir(ctx).listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".tsv") || n.endsWith(".tsv.part")) f.delete();
        }
    }

    private static void pruneOrphanedIndexesFor(Context ctx, NixStoreLogic.SourceState st) {
        String system = currentSystem();
        if (st == null || system == null) return;
        Set<String> keep = new HashSet<>();
        if (!st.rev.isEmpty()) keep.add(NixStoreLogic.indexFileName(st.sourceId, st.rev, system));
        for (NixStoreLogic.SourceRev h : st.history) {
            if (!h.rev.isEmpty() && isStorePathDir(ctx, h.storePath)) {
                keep.add(NixStoreLogic.indexFileName(st.sourceId, h.rev, system));
            }
        }
        String prefix = NixStoreLogic.indexFilePrefix(st.sourceId);
        File[] files = storeDir(ctx).listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(prefix) && n.endsWith(".tsv") && !keep.contains(n)) f.delete();
        }
    }

    private static void pruneOldIndexes(File dir, String sourceId, String keepName) {
        String prefix = NixStoreLogic.indexFilePrefix(sourceId);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(prefix) && n.endsWith(".tsv") && !n.equals(keepName)) f.delete();
        }
    }

    private static String primarySubstituterIfFastPath(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec) {
        if (Distro.isManualMirror(ctx, inst)) return "";
        if (spec != null && spec.isFlake() && !NixStoreLogic.isBuiltinLocalSource(spec)
                && Distro.hasEnabledExtraCache(ctx)) return "";
        return MirrorLogic.nixPrimarySubstituter(Distro.effectiveMirror(ctx, inst));
    }

    /** Shared guard for built-in local-glue installs (Store UI + Templates): verifies bundled flake SHA-256 and closed glue list. */
    static boolean canBuildVerifiedLocalGlue(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                             String attr, NixStoreLogic.DryRunPlan plan) {
        if (ctx == null || inst == null || plan == null) return false;
        if (!NixStoreLogic.isBuiltinLocalSource(spec)) return false;
        if (!NixStoreLogic.isTrustedLocalGlueAttr(attr)) return false;
        if (!plan.isOnlyLocalGlueBuilds()) return false;
        return Distro.isBundledFlakeUntouched(ctx, inst);
    }

    /** Two-stage dry-run: probe only the chosen mirror first to avoid ~15s timeout on unreachable cache.nixos.org. */
    static NixStoreLogic.DryRunPlan probePackage(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                 NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                 String attr, boolean allowUnfree,
                                                 Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        NixStoreLogic.SourceSpec effSpec = spec != null ? spec : findSource(ctx, src != null ? src.sourceId : "");
        String flakeRef = (overrideFlakeRef != null && !overrideFlakeRef.isEmpty())
            ? overrideFlakeRef : resolveFlakeRef(ctx, effSpec, src);
        if (flakeRef.isEmpty()) throw new IOException(I18n.t(S.repo_err_source_not_imported));
        String primary = primarySubstituterIfFastPath(ctx, inst, effSpec);
        String proxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();

        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                if (!primary.isEmpty()) {
                    status(onStatus, I18n.t(S.repo_stage_check_primary_cache));
                    String cmd1 = NixStoreLogic.buildDryRunCmd(flakeRef, attr, primary, allowUnfree);
                    Distro.CmdResult r1 = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd1, MAX_CMD_BYTES, cancel, onStatus);
                    if (r1.exitCode == 137) Distro.recordGuestSigkill(ctx, "nix", inst.id, r1);
                    NixStoreLogic.DryRunPlan p1 = NixStoreLogic.parseDryRun(r1.exitCode, r1.output, false);
                    boolean localGlueOnly = NixStoreLogic.isBuiltinLocalSource(effSpec)
                        && NixStoreLogic.isTrustedLocalGlueAttr(attr)
                        && p1.isOnlyLocalGlueBuilds();
                    if (p1.isCacheHit() || localGlueOnly || p1.unfreeBlocked || !p1.error.isEmpty()) return p1;

                    status(onStatus, I18n.t(S.repo_stage_check_fallback_cache));
                    String cmd2 = NixStoreLogic.buildDryRunCmd(flakeRef, attr, null, allowUnfree);
                    Distro.CmdResult r2 = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd2, MAX_CMD_BYTES, cancel, onStatus);
                    if (r2.exitCode == 137) Distro.recordGuestSigkill(ctx, "nix", inst.id, r2);
                    return NixStoreLogic.parseDryRun(r2.exitCode, r2.output, true);
                }
                status(onStatus, I18n.t(S.repo_stage_check_cache));
                String cmd = NixStoreLogic.buildDryRunCmd(flakeRef, attr, null, allowUnfree);
                Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
                if (r.exitCode == 137) Distro.recordGuestSigkill(ctx, "nix", inst.id, r);
                return NixStoreLogic.parseDryRun(r.exitCode, r.output, false);
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    static NixStoreLogic.InstalledPkg installPackage(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                     NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                     String attr, String version, boolean allowLocalBuild,
                                                     boolean allowUnfree, boolean primaryOnly, boolean allowFallback,
                                                     Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        return installPackage(ctx, inst, spec, src, overrideFlakeRef, attr, version,
            allowLocalBuild, false, null, allowUnfree, primaryOnly, allowFallback, cancel, onStatus);
    }

    static NixStoreLogic.InstalledPkg installPackage(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                     NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                     String attr, String version, boolean allowLocalBuild,
                                                     boolean localGlueOffline, List<String> preFetchPaths,
                                                     boolean allowUnfree, boolean primaryOnly, boolean allowFallback,
                                                     Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        NixStoreLogic.SourceSpec effSpec = spec != null ? spec : findSource(ctx, src != null ? src.sourceId : "");
        String flakeRef = (overrideFlakeRef != null && !overrideFlakeRef.isEmpty())
            ? overrideFlakeRef : resolveFlakeRef(ctx, effSpec, src);
        if (flakeRef.isEmpty()) throw new IOException(I18n.t(S.repo_err_source_not_imported));
        String safeId = Distro.safeNixId(inst.id);
        String subs = primaryOnly ? primarySubstituterIfFastPath(ctx, inst, effSpec) : "";
        File rootfs = inst.rootfsDir();
        String sid = src != null && !src.sourceId.isEmpty() ? src.sourceId : effSpec.id;
        String rev = src != null ? src.rev : "";

        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                boolean twoPhaseLocalGlue = allowLocalBuild && localGlueOffline;
                if (twoPhaseLocalGlue) {
                    if (!NixStoreLogic.isBuiltinLocalSource(effSpec)
                            || !NixStoreLogic.isTrustedLocalGlueAttr(attr)
                            || !Distro.isBundledFlakeUntouched(ctx, inst)) {
                        throw new IOException(I18n.t(S.distro_err_read_flake));
                    }
                }
                Distro.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
                List<NixStoreLogic.InstalledPkg> mergedBefore = NixStoreLogic.mergeInstalled(readInstalled(inst), before);
                NixStoreLogic.InstalledPkg prev = findExistingPkg(mergedBefore, sid, attr);
                String replaceKey = prev != null ? prev.profileKey : "";
                String existingSp = prev != null ? prev.storePath : "";
                status(onStatus, allowLocalBuild ? I18n.t(S.repo_stage_local_build_install) : I18n.t(S.repo_stage_cache_dl_install));
                String cmd = NixStoreLogic.buildInstallCmd(
                    safeId, flakeRef, attr, allowLocalBuild, twoPhaseLocalGlue, preFetchPaths,
                    allowUnfree, subs, allowFallback, replaceKey, existingSp);
                Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
                    cmd, MAX_CMD_BYTES, cancel, onStatus);
                if (r.exitCode != 0) {
                    throw Distro.guestCommandFailed(ctx, "nix", inst.id, r,
                        NixStoreLogic.extractError(r.exitCode, r.output));
                }
                List<String> builtPaths = NixStoreLogic.extractStorePathMarkers(r.output);
                if (builtPaths.isEmpty()) throw new IOException(I18n.t(S.repo_err_no_store_path_after_install));
                String storePath = NixStoreLogic.pickPrimaryStorePath(builtPaths);

                Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
                String profileKey = findProfileKey(before.keySet(), after, builtPaths, replaceKey);
                NixStoreLogic.ProfileElem elem = after.get(profileKey);
                List<String> allPaths = (elem != null && !elem.storePaths.isEmpty()) ? elem.storePaths : builtPaths;
                List<String> desktopKeys = scanDesktopKeys(rootfs, allPaths);
                String sourceRef = flakeRef.startsWith("path:/nix/store/") ? flakeRef : "";
                if (NixStoreLogic.isBuiltinLocalSource(effSpec)) {
                    try {
                        Distro.CmdResult mr = Distro.runGuestCmdFull(ctx, rootfs, "",
                            NixStoreLogic.buildOfflineFlakeMetadataCmd(effSpec.flakeUrl), 64 * 1024, cancel, null);
                        if (mr.exitCode == 0) {
                            NixStoreLogic.FlakeMeta lmeta = NixStoreLogic.parseFlakeMetadataJson(mr.output);
                            if (!lmeta.rev.isEmpty()) rev = lmeta.rev;
                            if (NixStoreLogic.isValidStorePath(lmeta.storePath) && NixStoreLogic.isValidNarHash(lmeta.narHash)) {
                                sourceRef = "path:" + lmeta.storePath + "?narHash=" + NixStoreLogic.encodeQueryValue(lmeta.narHash);
                            }
                        }
                    } catch (Throwable ignored) {}
                    if (rev.isEmpty()) {
                        NixStoreLogic.SourceState curSt = loadSource(ctx, sid);
                        if (!curSt.rev.isEmpty()) rev = curSt.rev;
                        if (sourceRef.isEmpty() && NixStoreLogic.isValidStorePath(curSt.storePath)
                                && NixStoreLogic.isValidNarHash(curSt.narHash)) {
                            sourceRef = curSt.flakeRef(true);
                        }
                    }
                }
                String lockedUrl = effSpec.isFlake()
                    ? (!flakeRef.startsWith("path:") ? flakeRef : (src != null ? src.lockedUrl : ""))
                    : "";
                List<NixStoreLogic.PkgVersion> history = NixStoreLogic.pushPkgHistory(prev, storePath, System.currentTimeMillis());
                NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                    sid, attr, rev, storePath, desktopKeys, profileKey,
                    version != null ? version : "", sourceRef, lockedUrl, allowUnfree, history);

                upsertInstalledEntry(inst, entry, prev != null ? prev.profileKey : "");
                Distro.syncRuntimeConfig(ctx, inst);
                AppCatalog.invalidate(inst.id);
                return entry;
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    static NixStoreLogic.InstalledPkg restoreLocalPackage(Context ctx, Instance inst,
                                                          NixStoreLogic.InstalledPkg current,
                                                          NixStoreLogic.PkgVersion target,
                                                          Distro.CancelToken cancel,
                                                          Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        if (!isLocalStorePathPresent(ctx, target.storePath)) {
            throw new IOException(I18n.t(S.repo_err_pkg_history_gc));
        }
        String safeId = Distro.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        String proxy = inst.effectiveProxy(ctx);
        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                Distro.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
                String replaceKey = current.profileKey;
                if ((replaceKey.isEmpty() || !before.containsKey(replaceKey)) && !current.storePath.isEmpty()) {
                    for (NixStoreLogic.ProfileElem e : before.values()) {
                        if (e.storePaths.contains(current.storePath)) { replaceKey = e.key; break; }
                    }
                }
                String sourceRef = target.sourceRef;
                String rev = target.rev;
                String lockedUrl = target.lockedUrl;
                String attr = !target.attr.isEmpty() ? target.attr : current.attr;
                String lookupSid = !target.sourceId.isEmpty() ? target.sourceId : current.sourceId;
                if (!lookupSid.isEmpty()) {
                    NixStoreLogic.SourceState st = loadSource(ctx, lookupSid);
                    NixStoreLogic.SourceRev matched = null;
                    if (!rev.isEmpty()) {
                        matched = rev.equals(st.rev) ? st.toRev() : st.findHistory(rev);
                    } else {
                        String sSp = target.immutableSourceStorePath();
                        if (!sSp.isEmpty()) {
                            if (sSp.equals(st.storePath)) matched = st.toRev();
                            else {
                                for (NixStoreLogic.SourceRev h : st.history) {
                                    if (sSp.equals(h.storePath)) { matched = h; break; }
                                }
                            }
                        }
                    }
                    if (matched != null) {
                        if (rev.isEmpty()) rev = matched.rev;
                        if (lockedUrl.isEmpty()) lockedUrl = matched.lockedUrl;
                        if (sourceRef.isEmpty() && isStorePathDir(ctx, matched.storePath)) sourceRef = matched.localFlakeRef();
                    }
                }
                NixStoreLogic.PkgVersion withRef = new NixStoreLogic.PkgVersion(
                    lookupSid, attr, rev, sourceRef, lockedUrl,
                    target.storePath, target.version, target.unfree, target.installedAtMs);
                status(onStatus, I18n.t(S.repo_stage_offline_switch, target.displayVersion()));

                Distro.CmdResult r = null;
                String srcSp = withRef.immutableSourceStorePath();
                if (!srcSp.isEmpty() && isStorePathDir(ctx, srcSp) && NixStoreLogic.isValidAttr(attr)) {
                    r = Distro.runGuestCmdFull(ctx, rootfs, proxy,
                        NixStoreLogic.buildRestoreFlakeCmd(safeId, sourceRef, attr, target.unfree, replaceKey),
                        MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0 && !target.unfree && NixStoreLogic.stripAnsi(r.output).contains("unfree license")) {
                        r = Distro.runGuestCmdFull(ctx, rootfs, proxy,
                            NixStoreLogic.buildRestoreFlakeCmd(safeId, sourceRef, attr, true, replaceKey),
                            MAX_CMD_BYTES, cancel, onStatus);
                    }
                }
                if (r == null || r.exitCode != 0) {
                    r = Distro.runGuestCmdFull(ctx, rootfs, proxy,
                        NixStoreLogic.buildInstallStorePathCmd(safeId, target.storePath, replaceKey),
                        MAX_CMD_BYTES, cancel, onStatus);
                }
                if (r.exitCode != 0) {
                    throw Distro.guestCommandFailed(ctx, "nix", inst.id, r,
                        NixStoreLogic.extractError(r.exitCode, r.output));
                }
                List<String> builtPaths = NixStoreLogic.extractStorePathMarkers(r.output);
                String storePath = !builtPaths.isEmpty() ? NixStoreLogic.pickPrimaryStorePath(builtPaths) : target.storePath;
                Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
                String profileKey = findProfileKey(before.keySet(), after,
                    builtPaths.isEmpty() ? Collections.singletonList(storePath) : builtPaths, replaceKey);
                NixStoreLogic.ProfileElem elem = after.get(profileKey);
                List<String> allPaths = (elem != null && !elem.storePaths.isEmpty()) ? elem.storePaths : Collections.singletonList(storePath);
                List<String> desktopKeys = scanDesktopKeys(rootfs, allPaths);
                String sid = !target.sourceId.isEmpty() ? target.sourceId : current.sourceId;
                if (!sid.isEmpty()) {
                    List<NixStoreLogic.PkgVersion> history = NixStoreLogic.pushPkgHistory(current, storePath, System.currentTimeMillis());
                    NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                        sid, attr, rev, storePath, desktopKeys, profileKey,
                        target.version, sourceRef, lockedUrl, target.unfree, history);
                    upsertInstalledEntry(inst, entry, replaceKey);
                    Distro.syncRuntimeConfig(ctx, inst);
                    AppCatalog.invalidate(inst.id);
                    return entry;
                }
                Distro.syncRuntimeConfig(ctx, inst);
                AppCatalog.invalidate(inst.id);
                return new NixStoreLogic.InstalledPkg("", profileKey, "", storePath, desktopKeys, profileKey);
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    private static NixStoreLogic.InstalledPkg findExistingPkg(List<NixStoreLogic.InstalledPkg> list,
                                                              String sourceId, String attr) {
        if (sourceId != null && !sourceId.isEmpty()) {
            for (NixStoreLogic.InstalledPkg p : list) {
                if (sourceId.equals(p.sourceId) && attr.equals(p.attr)) return p;
            }
        }
        for (NixStoreLogic.InstalledPkg p : list) {
            if (attr.equals(p.attr) || attr.equals(p.profileKey)) return p;
        }
        return null;
    }

    private static void upsertInstalledEntry(Instance inst, NixStoreLogic.InstalledPkg entry,
                                             String prevProfileKey) throws IOException {
        List<NixStoreLogic.InstalledPkg> saved = readInstalled(inst);
        List<NixStoreLogic.InstalledPkg> next = new ArrayList<>();
        for (NixStoreLogic.InstalledPkg p : saved) {
            if ((!entry.sourceId.isEmpty() && entry.sourceId.equals(p.sourceId) && entry.attr.equals(p.attr))
                    || (!entry.profileKey.isEmpty() && entry.profileKey.equals(p.profileKey))
                    || (!prevProfileKey.isEmpty() && prevProfileKey.equals(p.profileKey))
                    || entry.storePath.equals(p.storePath)) continue;
            next.add(p);
        }
        next.add(entry);
        writeInstalled(inst, next);
    }

    static Map<String, UpdateInfo> loadInstalledUpdates(Context ctx, List<NixStoreLogic.InstalledPkg> installed) {
        Map<String, UpdateInfo> out = new HashMap<>();
        String system = currentSystem();
        if (installed == null || installed.isEmpty() || system == null) return out;
        Map<String, NixStoreLogic.SourceSpec> specs = new HashMap<>();
        for (NixStoreLogic.SourceSpec s : allSources(ctx)) specs.put(s.id, s);
        Map<String, Set<String>> attrsBySrc = new HashMap<>();
        Map<String, NixStoreLogic.SourceState> statesBySrc = new HashMap<>();
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (!p.isManaged() || p.attr.isEmpty() || !specs.containsKey(p.sourceId)) continue;
            NixStoreLogic.SourceState st = statesBySrc.computeIfAbsent(p.sourceId, id -> loadSource(ctx, id));
            if (NixStoreLogic.shouldSkipRevDiffUpdate(p, specs.get(p.sourceId), st)) continue;
            attrsBySrc.computeIfAbsent(p.sourceId, k -> new HashSet<>()).add(p.attr);
        }
        Map<String, Map<String, NixStoreLogic.PkgRow>> rowsBySrc = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : attrsBySrc.entrySet()) {
            NixStoreLogic.SourceState st = statesBySrc.get(e.getKey());
            File idx = indexFile(ctx, st.sourceId, st.rev, system);
            if (idx == null || !idx.isFile()) continue;
            try (FileInputStream in = new FileInputStream(idx)) {
                rowsBySrc.put(e.getKey(), NixStoreLogic.lookupAttrsInIndex(in, e.getValue()));
            } catch (IOException ignored) {}
        }
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (!p.isManaged() || p.profileKey.isEmpty()) continue;
            Map<String, NixStoreLogic.PkgRow> rows = rowsBySrc.get(p.sourceId);
            if (rows == null) continue;
            NixStoreLogic.PkgRow row = rows.get(p.attr);
            if (row == null) continue;
            NixStoreLogic.SourceState st = statesBySrc.get(p.sourceId);
            boolean sameVer = NixStoreLogic.isSameVersion(p, row);
            boolean isForward = st.historyIndexOf(p.rev) >= 0;
            out.put(p.profileKey, new UpdateInfo(specs.get(p.sourceId), st, row, sameVer, isForward));
        }
        return out;
    }

    static Map<String, List<NixStoreLogic.PkgVersion>> loadProfileHistory(Context ctx, Instance inst,
                                                                          List<NixStoreLogic.InstalledPkg> installed) {
        Map<String, List<NixStoreLogic.PkgVersion>> fromProfiles = new HashMap<>();
        Map<String, List<NixStoreLogic.PkgVersion>> out = new HashMap<>();
        if (installed == null || installed.isEmpty()) return out;
        String safeId = Distro.safeNixId(inst.id);
        String system = currentSystem();
        File profDir = new File(Distro.sharedNixDir(ctx), "var/nix/profiles/oronix/" + safeId);
        String curTarget = "";
        try { curTarget = Os.readlink(new File(profDir, "profile").getPath()); } catch (Throwable ignored) {}
        File[] files = profDir.listFiles();
        if (files != null) {
            List<long[]> gens = new ArrayList<>();
            for (File f : files) {
                String n = f.getName();
                if (!n.startsWith("profile-") || !n.endsWith("-link") || n.equals(curTarget)) continue;
                try {
                    long num = Long.parseLong(n.substring(8, n.length() - 5));
                    long mtime = 0L;
                    try { mtime = Os.lstat(f.getPath()).st_mtime * 1000L; } catch (Throwable ignored) {}
                    gens.add(new long[]{ num, mtime });
                } catch (NumberFormatException ignored) {}
            }
            gens.sort((a, b) -> Long.compare(b[0], a[0]));
            int limit = Math.min(gens.size(), MAX_PROFILE_GENS_SCAN);
            for (int i = 0; i < limit; i++) {
                long num = gens.get(i)[0];
                long mtime = gens.get(i)[1];
                String vpath = MirrorLogic.NIX_PROFILES_ROOT + "/" + safeId + "/profile-" + num + "-link/manifest.json";
                File mf = AppCatalog.resolveGuestPath(inst.rootfsDir(), vpath);
                if (mf == null || !mf.isFile()) continue;
                Map<String, NixStoreLogic.ProfileElem> elems = NixStoreLogic.parseManifestJson(readTextOrEmpty(mf));
                for (NixStoreLogic.InstalledPkg p : installed) {
                    NixStoreLogic.ProfileElem e = elems.get(p.profileKey);
                    if (e == null) continue;
                    String sp = e.primaryStorePath();
                    if (sp.isEmpty() || sp.equals(p.storePath)) continue;
                    String sref = e.url.startsWith("path:/nix/store/") ? e.url : "";
                    String lurl = (!e.url.isEmpty() && !e.url.startsWith("path:")) ? e.url : "";
                    String attr = !sref.isEmpty() || !lurl.isEmpty()
                        ? NixStoreLogic.stripSystemAttrPrefix(e.attrPath, system) : "";
                    fromProfiles.computeIfAbsent(p.profileKey, k -> new ArrayList<>())
                        .add(new NixStoreLogic.PkgVersion(p.sourceId, attr, "", sref, lurl, sp, "", p.unfree, mtime));
                }
            }
        }
        for (NixStoreLogic.InstalledPkg p : installed) {
            List<NixStoreLogic.PkgVersion> merged = NixStoreLogic.mergePkgHistory(p, fromProfiles.get(p.profileKey), 10);
            if (!merged.isEmpty()) out.put(p.profileKey, merged);
        }
        return out;
    }

    static void removePackage(Context ctx, Instance inst, NixStoreLogic.InstalledPkg pkg,
                              Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        String safeId = Distro.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        synchronized (Distro.NIX_LOCK) {
            Distro.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                Distro.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> live = readManifest(rootfs, safeId);
                String key = pkg.profileKey;
                if ((key.isEmpty() || !live.containsKey(key)) && !pkg.storePath.isEmpty()) {
                    for (NixStoreLogic.ProfileElem e : live.values()) {
                        if (e.storePaths.contains(pkg.storePath)) { key = e.key; break; }
                    }
                }
                if (!key.isEmpty() && live.containsKey(key)) {
                    status(onStatus, I18n.t(S.repo_stage_removing_pkg, pkg.displayTitle()));
                    String cmd = NixStoreLogic.buildRemoveCmd(safeId, key);
                    Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, "", cmd, MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0) {
                        throw Distro.guestCommandFailed(ctx, "nix", inst.id, r,
                            NixStoreLogic.extractError(r.exitCode, r.output));
                    }
                }
                List<NixStoreLogic.InstalledPkg> saved = readInstalled(inst);
                List<NixStoreLogic.InstalledPkg> next = new ArrayList<>();
                for (NixStoreLogic.InstalledPkg p : saved) {
                    if ((!pkg.attr.isEmpty() && pkg.attr.equals(p.attr))
                            || (!key.isEmpty() && key.equals(p.profileKey))
                            || (!pkg.storePath.isEmpty() && pkg.storePath.equals(p.storePath))) continue;
                    next.add(p);
                }
                writeInstalled(inst, next);
                AppCatalog.invalidate(inst.id);
            } finally {
                Distro.exitNixLock();
            }
        }
    }

    static List<NixStoreLogic.InstalledPkg> listInstalled(Context ctx, Instance inst) {
        Distro.sharedNixDir(ctx);
        String safeId = Distro.safeNixId(inst.id);
        synchronized (STATE_LOCK) {
            return NixStoreLogic.mergeInstalled(readInstalled(inst), readManifest(inst.rootfsDir(), safeId));
        }
    }

    private static Map<String, NixStoreLogic.ProfileElem> readManifest(File rootfs, String safeId) {
        File mf = AppCatalog.resolveGuestPath(rootfs, MirrorLogic.nixInstanceProfilePath(safeId) + "/manifest.json");
        if (mf == null || !mf.isFile()) return Collections.emptyMap();
        return NixStoreLogic.parseManifestJson(readTextOrEmpty(mf));
    }

    private static List<NixStoreLogic.InstalledPkg> readInstalled(Instance inst) {
        return NixStoreLogic.parseInstalledJson(readTextOrEmpty(installedFile(inst)));
    }

    private static void writeInstalled(Instance inst, List<NixStoreLogic.InstalledPkg> list) throws IOException {
        synchronized (STATE_LOCK) {
            File f = installedFile(inst);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            Distro.writeTextIfChanged(f, NixStoreLogic.serializeInstalledJson(list));
        }
    }

    private static String findProfileKey(Set<String> beforeKeys, Map<String, NixStoreLogic.ProfileElem> after,
                                         List<String> builtPaths, String fallbackKey) {
        for (NixStoreLogic.ProfileElem e : after.values()) {
            if (!beforeKeys.contains(e.key) && sharesAny(e.storePaths, builtPaths)) return e.key;
        }
        for (NixStoreLogic.ProfileElem e : after.values()) {
            if (sharesAny(e.storePaths, builtPaths)) return e.key;
        }
        String primary = NixStoreLogic.pickPrimaryStorePath(builtPaths);
        return (fallbackKey != null && after.containsKey(fallbackKey))
            ? fallbackKey : NixStoreLogic.storePathDisplayName(primary);
    }

    private static boolean sharesAny(List<String> a, List<String> b) {
        for (String s : b) {
            if (a.contains(s)) return true;
        }
        return false;
    }

    private static List<String> scanDesktopKeys(File rootfs, List<String> storePaths) {
        java.util.TreeSet<String> keys = new java.util.TreeSet<>();
        for (String storePath : storePaths) {
            File dir = AppCatalog.resolveGuestPath(rootfs, storePath + "/share/applications");
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                String n = f.getName();
                if (n.endsWith(".desktop")) keys.add(n);
            }
        }
        return new ArrayList<>(keys);
    }

    private static String readTextOrEmpty(File f) {
        if (f == null || !f.isFile() || f.length() > 8 * 1024 * 1024) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void status(Consumer<String> cb, String msg) {
        if (cb != null && msg != null) cb.accept(msg);
    }

    private static String formatDl(String label, long done, long total) {
        if (total > 0) {
            return String.format(Locale.US, "%s %.1f / %.1f MB", label, done / 1048576.0, total / 1048576.0);
        }
        return String.format(Locale.US, "%s %.1f MB", label, done / 1048576.0);
    }
}
