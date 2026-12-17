package today.honkai.lgd;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Android-side Nix store operations wired over Distro, AppCatalog, and NixStoreLogic. */
final class NixStoreRepo {
    private static final int MAX_CMD_BYTES = 4 * 1024 * 1024;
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
        return new File(inst.rootfsDir(), "etc/lgd/installed.json");
    }

    static String currentSystem() {
        return MirrorLogic.nixSystemForAbi(Distro.deviceAbi());
    }

    static List<NixStoreLogic.SourceSpec> allSources(Context ctx) {
        List<NixStoreLogic.SourceSpec> out = new ArrayList<>();
        out.add(NixStoreLogic.SourceSpec.nixosUnstable());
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
        if (spec == null || spec.isChannel()) {
            return st != null ? st.flakeRef(isSourceStorePresent(ctx, st)) : "";
        }
        if (st != null && isSourceStorePresent(ctx, st) && NixStoreLogic.isValidNarHash(st.narHash)) {
            return st.flakeRef(true);
        }
        return spec.flakeUrl;
    }

    static void deleteCustomSourceState(Context ctx, String sourceId) {
        if (!NixStoreLogic.isValidSourceId(sourceId) || NixStoreLogic.DEFAULT_SOURCE_ID.equals(sourceId)) return;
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
        final boolean reusedNixpkgs;

        RefreshResult(NixStoreLogic.SourceState source, int packageCount, boolean reusedNixpkgs) {
            this.source = source;
            this.packageCount = packageCount;
            this.reusedNixpkgs = reusedNixpkgs;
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
        if (system == null) throw new IOException("当前 CPU 架构不受支持: " + Distro.deviceAbi());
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

        status(onStatus, "正在获取频道版本 [" + mirror.name + "]...");
        String revRaw = Distro.fetchSmallText(ctx, chanUrl + "/git-revision", proxy, 4096, cancel);
        String newRev = NixStoreLogic.parseGitRevision(revRaw);
        if (newRev.isEmpty()) {
            throw new IOException("镜像返回了无效的 git-revision（可能为错误页，请切换镜像重试）");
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
            File tmpTar = new File(tmpDir, "lgd-nixexprs-" + System.nanoTime() + ".tar.xz");
            try {
                status(onStatus, "正在下载 nixpkgs (" + NixStoreLogic.shortRev(newRev) + ")...");
                Distro.downloadWithRedirects(ctx, chanUrl + "/nixexprs.tar.xz", tmpTar, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl("下载 nixpkgs", done, total)));
                synchronized (Distro.NIX_LOCK) {
                    if (cancel != null) cancel.check();
                    status(onStatus, "正在导入 nixpkgs 到共享存储...");
                    String cmd = NixStoreLogic.buildPrefetchTarballCmd(
                        "/tmp/" + tmpTar.getName(), "nixpkgs-" + NixStoreLogic.shortRev(newRev));
                    Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, guestProxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0) {
                        throw new IOException("导入 nixpkgs 失败: " + NixStoreLogic.extractError(r.exitCode, r.output));
                    }
                    NixStoreLogic.PrefetchResult pr = NixStoreLogic.parsePrefetchJson(r.output);
                    storePath = pr.storePath;
                    narHash = pr.narHash;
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
            File tmpBr = new File(tmpDir, "lgd-packages-" + System.nanoTime() + ".json.br");
            File tmpTsv = new File(dir, idxFile.getName() + ".part");
            try {
                status(onStatus, "正在下载软件包索引...");
                Distro.downloadWithRedirects(ctx, chanUrl + "/packages.json.br", tmpBr, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl("下载索引", done, total)));
                if (!new File(rootfs, "usr/bin/brotli").exists()) {
                    synchronized (Distro.NIX_LOCK) {
                        status(onStatus, "正在补装 brotli...");
                        Distro.ensureBrotli(ctx, inst, cancel);
                    }
                }
                status(onStatus, "正在流式裁剪索引...");
                String brCmd = "brotli -dc " + DesktopLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                int[] written = { 0 };
                int rc;
                try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                    rc = Distro.runGuestCmdStream(ctx, rootfs, "", brCmd, cancel, in -> {
                        written[0] = NixStoreLogic.trimPackagesJson(in, fos, system,
                            n -> status(onStatus, "已索引 " + n + " 个软件包..."));
                        /* Drain trailing whitespace/newline so brotli exits 0 instead of SIGPIPE. */
                        byte[] drain = new byte[4096];
                        while (in.read(drain, 0, drain.length) > 0) {}
                    });
                }
                if (rc != 0 || written[0] <= 0) {
                    throw new IOException("索引解压或解析失败 (exit " + rc + ")");
                }
                idxFile.delete();
                if (!tmpTsv.renameTo(idxFile)) throw new IOException("无法保存索引文件");
                count = written[0];
                pruneOldIndexes(dir, sid, idxFile.getName());
            } finally {
                tmpBr.delete();
                tmpTsv.delete();
            }
        }

        NixStoreLogic.SourceState next = new NixStoreLogic.SourceState(
            sid, newRev, narHash, storePath, System.currentTimeMillis());
        saveSource(ctx, next);
        return new RefreshResult(next, count, reused);
    }

    private static RefreshResult refreshFlakeSource(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                    String system, Distro.CancelToken cancel,
                                                    Consumer<String> onStatus) throws IOException {
        Proxy proxy = Distro.parseProxy(inst.effectiveProxy(ctx));
        String guestProxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();

        NixStoreLogic.SourceState cur = loadSource(ctx, spec.id);
        NixStoreLogic.FlakeMeta meta;
        synchronized (Distro.NIX_LOCK) {
            if (cancel != null) cancel.check();
            status(onStatus, "正在获取 " + spec.name + " 元数据...");
            Distro.CmdResult mr = Distro.runGuestCmdFull(ctx, rootfs, guestProxy,
                NixStoreLogic.buildFlakeMetadataCmd(spec.flakeUrl), MAX_CMD_BYTES, cancel, onStatus);
            if (mr.exitCode != 0) {
                throw new IOException("获取 Flake 失败: " + NixStoreLogic.extractError(mr.exitCode, mr.output));
            }
            meta = NixStoreLogic.parseFlakeMetadataJson(mr.output);
        }
        boolean reused = !meta.storePath.isEmpty() && meta.storePath.equals(cur.storePath);
        if (NixStoreLogic.isValidStorePath(meta.storePath)) {
            Distro.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id, meta.storePath);
        }
        NixStoreLogic.SourceState next = new NixStoreLogic.SourceState(
            spec.id, meta.rev, meta.narHash, meta.storePath, System.currentTimeMillis());

        File dir = storeDir(ctx);
        dir.mkdirs();
        File idxFile = indexFile(ctx, spec.id, meta.rev, system);
        File tmpTsv = new File(dir, idxFile.getName() + ".part");
        File tmpBr = new File(tmpDir, "lgd-src-" + System.nanoTime() + ".json.br");
        int[] written = { 0 };
        try {
            if (!spec.indexUrl.isEmpty()) {
                if (spec.indexUrl.toLowerCase(Locale.ROOT).endsWith(".br")) {
                    status(onStatus, "正在下载 " + spec.name + " 索引...");
                    Distro.downloadWithRedirects(ctx, spec.indexUrl, tmpBr, proxy, cancel,
                        (done, total) -> status(onStatus, formatDl("下载索引", done, total)));
                    if (!new File(rootfs, "usr/bin/brotli").exists()) {
                        synchronized (Distro.NIX_LOCK) { Distro.ensureBrotli(ctx, inst, cancel); }
                    }
                    status(onStatus, "正在流式裁剪索引...");
                    String brCmd = "brotli -dc " + DesktopLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                    int rc;
                    try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                        rc = Distro.runGuestCmdStream(ctx, rootfs, "", brCmd, cancel, in -> {
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, "已索引 " + n + " 个软件包..."));
                            byte[] drain = new byte[4096];
                            while (in.read(drain, 0, drain.length) > 0) {}
                        });
                    }
                    if (rc != 0) throw new IOException("索引解压失败 (exit " + rc + ")");
                } else {
                    status(onStatus, "正在流式拉取 " + spec.name + " 索引...");
                    try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                        Distro.streamUrl(ctx, spec.indexUrl, proxy, cancel, in ->
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, "已索引 " + n + " 个软件包...")));
                    }
                }
            } else {
                String flakeRef = resolveFlakeRef(ctx, spec, next);
                synchronized (Distro.NIX_LOCK) {
                    if (cancel != null) cancel.check();
                    status(onStatus, "正在扫描 " + spec.name + " 软件包...");
                    int rc;
                    try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                        rc = Distro.runGuestCmdStream(ctx, rootfs, guestProxy,
                            NixStoreLogic.buildFlakeSearchCmd(flakeRef), cancel, in -> {
                                written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                    n -> status(onStatus, "已索引 " + n + " 个软件包..."));
                                byte[] drain = new byte[4096];
                                while (in.read(drain, 0, drain.length) > 0) {}
                            });
                    }
                    if (rc != 0) {
                        throw new IOException("扫描 Flake 软件包失败 (exit " + rc + ")");
                    }
                }
            }
            if (written[0] <= 0) {
                throw new IOException("未在 " + spec.name + " 中找到适用于 " + system + " 的软件包");
            }
            idxFile.delete();
            if (!tmpTsv.renameTo(idxFile)) throw new IOException("无法保存索引文件");
            pruneOldIndexes(dir, spec.id, idxFile.getName());
        } finally {
            tmpBr.delete();
            tmpTsv.delete();
        }
        saveSource(ctx, next);
        return new RefreshResult(next, written[0], reused);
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
        if (spec != null && spec.isFlake() && Distro.hasEnabledExtraCache(ctx)) return "";
        return MirrorLogic.nixPrimarySubstituter(Distro.effectiveMirror(ctx, inst));
    }

    /** Two-stage dry-run: probe only the chosen mirror first to avoid ~15s timeout on unreachable cache.nixos.org. */
    static NixStoreLogic.DryRunPlan probePackage(Context ctx, Instance inst, NixStoreLogic.SourceState src,
                                                 String attr, boolean allowUnfree,
                                                 Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        NixStoreLogic.SourceSpec spec = findSource(ctx, src.sourceId);
        String flakeRef = resolveFlakeRef(ctx, spec, src);
        if (flakeRef.isEmpty()) throw new IOException("当前源尚未导入，请先点击「刷新源」");
        String primary = primarySubstituterIfFastPath(ctx, inst, spec);
        String proxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();

        synchronized (Distro.NIX_LOCK) {
            if (cancel != null) cancel.check();
            if (!primary.isEmpty()) {
                status(onStatus, "正在向主镜像检测缓存...");
                String cmd1 = NixStoreLogic.buildDryRunCmd(flakeRef, attr, primary, allowUnfree);
                Distro.CmdResult r1 = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd1, MAX_CMD_BYTES, cancel, onStatus);
                NixStoreLogic.DryRunPlan p1 = NixStoreLogic.parseDryRun(r1.exitCode, r1.output, false);
                if (p1.isCacheHit() || p1.unfreeBlocked || !p1.error.isEmpty()) return p1;

                status(onStatus, "主镜像缺失部分依赖，正在复查兜底缓存...");
                String cmd2 = NixStoreLogic.buildDryRunCmd(flakeRef, attr, null, allowUnfree);
                Distro.CmdResult r2 = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd2, MAX_CMD_BYTES, cancel, onStatus);
                return NixStoreLogic.parseDryRun(r2.exitCode, r2.output, true);
            }
            status(onStatus, "正在检测二进制缓存...");
            String cmd = NixStoreLogic.buildDryRunCmd(flakeRef, attr, null, allowUnfree);
            Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, proxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
            return NixStoreLogic.parseDryRun(r.exitCode, r.output, false);
        }
    }

    static NixStoreLogic.InstalledPkg installPackage(Context ctx, Instance inst, NixStoreLogic.SourceState src,
                                                     String attr, boolean allowLocalBuild, boolean allowUnfree,
                                                     boolean primaryOnly, boolean allowFallback, Distro.CancelToken cancel,
                                                     Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        NixStoreLogic.SourceSpec spec = findSource(ctx, src.sourceId);
        String flakeRef = resolveFlakeRef(ctx, spec, src);
        if (flakeRef.isEmpty()) throw new IOException("当前源尚未导入，请先点击「刷新源」");
        String safeId = Distro.safeNixId(inst.id);
        String subs = primaryOnly ? primarySubstituterIfFastPath(ctx, inst, spec) : "";
        File rootfs = inst.rootfsDir();

        synchronized (Distro.NIX_LOCK) {
            if (cancel != null) cancel.check();
            Distro.syncInstanceNixLinks(ctx, inst);
            Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
            List<NixStoreLogic.InstalledPkg> mergedBefore = NixStoreLogic.mergeInstalled(readInstalled(inst), before);
            String replaceKey = "";
            String existingSp = "";
            for (NixStoreLogic.InstalledPkg p : mergedBefore) {
                if (attr.equals(p.attr) || attr.equals(p.profileKey)) {
                    replaceKey = p.profileKey;
                    existingSp = p.storePath;
                    break;
                }
            }
            status(onStatus, allowLocalBuild ? "正在本地构建并安装..." : "正在从二进制缓存下载并安装...");
            String cmd = NixStoreLogic.buildInstallCmd(
                safeId, flakeRef, attr, allowLocalBuild, allowUnfree, subs, allowFallback, replaceKey, existingSp);
            Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
                cmd, MAX_CMD_BYTES, cancel, onStatus);
            if (r.exitCode != 0) {
                throw new IOException(NixStoreLogic.extractError(r.exitCode, r.output));
            }
            List<String> builtPaths = NixStoreLogic.extractStorePathMarkers(r.output);
            if (builtPaths.isEmpty()) throw new IOException("安装完成但未能读取 storePath");
            String storePath = NixStoreLogic.pickPrimaryStorePath(builtPaths);

            Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
            String profileKey = findProfileKey(before.keySet(), after, builtPaths, replaceKey);
            NixStoreLogic.ProfileElem elem = after.get(profileKey);
            List<String> allPaths = (elem != null && !elem.storePaths.isEmpty()) ? elem.storePaths : builtPaths;
            List<String> desktopKeys = scanDesktopKeys(rootfs, allPaths);
            NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                src.sourceId, attr, src.rev, storePath, desktopKeys, profileKey);

            List<NixStoreLogic.InstalledPkg> saved = readInstalled(inst);
            List<NixStoreLogic.InstalledPkg> next = new ArrayList<>();
            for (NixStoreLogic.InstalledPkg p : saved) {
                if (attr.equals(p.attr) || (!profileKey.isEmpty() && profileKey.equals(p.profileKey))
                        || storePath.equals(p.storePath)) continue;
                next.add(p);
            }
            next.add(entry);
            writeInstalled(inst, next);
            Distro.syncRuntimeConfig(ctx, inst);
            AppCatalog.invalidate(inst.id);
            return entry;
        }
    }

    static void removePackage(Context ctx, Instance inst, NixStoreLogic.InstalledPkg pkg,
                              Distro.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        Distro.ensureSharedNix(ctx);
        String safeId = Distro.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        synchronized (Distro.NIX_LOCK) {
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
                status(onStatus, "正在从实例 profile 移除 " + pkg.displayTitle() + "...");
                String cmd = NixStoreLogic.buildRemoveCmd(safeId, key);
                Distro.CmdResult r = Distro.runGuestCmdFull(ctx, rootfs, "", cmd, MAX_CMD_BYTES, cancel, onStatus);
                if (r.exitCode != 0) {
                    throw new IOException(NixStoreLogic.extractError(r.exitCode, r.output));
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
