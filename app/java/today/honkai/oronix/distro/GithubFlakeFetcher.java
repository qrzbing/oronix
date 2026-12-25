package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Host-side GitHub flake archive prefetcher using {@link PrefsStore#githubCandidateUrls} mirror failover.
 * Downloads archive tarballs outside {@link SharedNixStore#NIX_LOCK} and acquires {@code NIX_LOCK} only
 * for the local {@code nix store prefetch-file --unpack} import, validation, and atomic GC-root pinning.
 */
public final class GithubFlakeFetcher {
    private static final int MAX_CMD_BYTES = 256 * 1024;
    private static final long MAX_LOCK_FILE_BYTES = 8L * 1024L * 1024L;

    private GithubFlakeFetcher() {}

    public static final class FetchResult {
        public final String rev;
        public final String narHash;
        public final String storePath;
        public final String lockedUrl;
        public final List<String> inputStorePaths;

        public FetchResult(String rev, String narHash, String storePath,
                           String lockedUrl, List<String> inputStorePaths) {
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.storePath = storePath != null ? storePath : "";
            this.lockedUrl = NixCommonLogic.normalizeFlakeUrl(lockedUrl);
            this.inputStorePaths = inputStorePaths != null
                ? Collections.unmodifiableList(new ArrayList<>(inputStorePaths))
                : Collections.emptyList();
        }

        public String localFlakeRef() {
            return NixCommonLogic.buildLocalFlakeRef(storePath, narHash);
        }
    }

    /** Returns true when {@code storePath} exists inside the shared host {@code /nix} store directory. */
    public static boolean isLocalStorePathPresent(Context ctx, String storePath) {
        if (ctx == null || !NixCommonLogic.isValidStorePath(storePath)) return false;
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        return new File(SharedNixStore.sharedNixDir(ctx), sub).exists();
    }

    /**
     * Verifies canonically (without following symlinks) that {@code storePath} is a directory inside shared
     * {@code /nix} containing a regular {@code flake.nix} (and optionally a regular {@code flake.lock}).
     */
    public static boolean isValidFlakeStoreDir(Context ctx, String storePath, boolean requireLockFile) {
        if (ctx == null || !NixCommonLogic.isValidStorePath(storePath)) return false;
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        try {
            File sharedNix = SharedNixStore.sharedNixDir(ctx);
            String sharedNixCanon = sharedNix.getCanonicalPath();
            String sharedNixPrefix = "/".equals(sharedNixCanon) ? "/" : (sharedNixCanon + File.separator);
            File dir = new File(sharedNix, sub);
            if (PosixFs.isSymlink(dir) || !dir.isDirectory()) return false;
            String dirCanon = dir.getCanonicalPath();
            if (!dirCanon.startsWith(sharedNixPrefix)) return false;
            String dirPrefix = "/".equals(dirCanon) ? "/" : (dirCanon + File.separator);
            if (!isSafeRegularFileInside(new File(dir, "flake.nix"), dirPrefix)) return false;
            if (requireLockFile && !isSafeRegularFileInside(new File(dir, "flake.lock"), dirPrefix)) return false;
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Reads locked {@code type="github"} inputs from {@code <storePath>/flake.lock} safely on the host side. */
    public static List<NixCommonLogic.LockedGithubInput> readLockedGithubInputs(Context ctx, String storePath) {
        if (ctx == null || !NixCommonLogic.isValidStorePath(storePath)) return Collections.emptyList();
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return Collections.emptyList();
        try {
            File sharedNix = SharedNixStore.sharedNixDir(ctx);
            String sharedNixCanon = sharedNix.getCanonicalPath();
            String sharedNixPrefix = "/".equals(sharedNixCanon) ? "/" : (sharedNixCanon + File.separator);
            File dir = new File(sharedNix, sub);
            if (PosixFs.isSymlink(dir) || !dir.isDirectory()) return Collections.emptyList();
            String dirCanon = dir.getCanonicalPath();
            if (!dirCanon.startsWith(sharedNixPrefix)) return Collections.emptyList();
            String dirPrefix = "/".equals(dirCanon) ? "/" : (dirCanon + File.separator);
            File lockFile = new File(dir, "flake.lock");
            if (!isSafeRegularFileInside(lockFile, dirPrefix)
                    || lockFile.length() <= 0L || lockFile.length() > MAX_LOCK_FILE_BYTES) {
                return Collections.emptyList();
            }
            String json = new String(Files.readAllBytes(lockFile.toPath()), StandardCharsets.UTF_8);
            return NixCommonLogic.parseFlakeLockGithubInputs(json);
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
    }

    /**
     * Must be called while holding {@link SharedNixStore#NIX_LOCK}.
     * Opportunistically substitutes missing locked flake input store paths from binary caches.
     * Preserves guest SIGKILL (exit 137) by throwing {@link GuestCommandRunner.GuestCommandException}.
     * Returns {@code true} when all valid {@code inputStorePaths} are present locally after prefetch.
     */
    public static boolean prefetchFlakeInputsLocked(Context ctx, Instance inst, List<String> inputStorePaths,
                                                    HttpClient.CancelToken cancel,
                                                    Consumer<String> onStatus) throws IOException {
        if (ctx == null || inst == null || inputStorePaths == null || inputStorePaths.isEmpty()) return true;
        List<String> missing = findMissingStorePaths(ctx, inputStorePaths);
        if (missing.isEmpty()) return true;

        String substitutersOrNull = null;
        if (!PrefsStore.isManualMirror(ctx, inst) && !PrefsStore.hasEnabledExtraCache(ctx)) {
            String primary = MirrorLogic.nixPrimarySubstituter(PrefsStore.effectiveMirror(ctx, inst));
            if (!primary.isEmpty()) substitutersOrNull = primary;
        }
        String preCmd = NixCommonLogic.buildPrefetchStorePathsCmd(missing, substitutersOrNull);
        if (!preCmd.isEmpty()) {
            status(onStatus, I18n.t(S.repo_stage_prefetch_deps));
            GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(
                ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), preCmd, 64 * 1024, cancel, onStatus);
            if (r.exitCode == 137) {
                throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                    NixCommonLogic.extractError(r.exitCode, r.output));
            }
        }
        return findMissingStorePaths(ctx, missing).isEmpty();
    }

    /** Returns true when {@code flakeUrl} is a supported {@code github:} ref with at least one mirrored host candidate. */
    public static boolean shouldPreferHostMirror(Context ctx, Instance inst, String flakeUrl) {
        if (ctx == null || inst == null) return false;
        File rootfs = inst.rootfsDir();
        if (!SharedNixStore.usesSharedNix(rootfs)) return false;
        NixCommonLogic.GithubFlakeRef ref = NixCommonLogic.parseGithubFlakeRef(flakeUrl);
        if (ref == null) return false;
        String archiveUrl = ref.archiveUrl();
        if (archiveUrl.isEmpty()) return false;
        return GithubMirrorPolicy.hasMirroredCandidate(
            PrefsStore.githubCandidateUrls(ctx, archiveUrl, inst.effectiveProxy(ctx)));
    }

    /**
     * Fetches a {@code github:} flake via configured GitHub mirrors into shared {@code /nix/store},
     * optionally pinning {@code gcRootName} atomically inside the import {@code NIX_LOCK} critical section.
     * Returns {@code null} when {@code flakeUrl} is unsupported, the instance does not use shared {@code /nix},
     * no mirrored candidate is configured/healthy, or all mirrored attempts fail (allowing fallback to direct nix).
     * Propagates {@link HttpClient.CancelledException} and guest SIGKILL ({@code exitCode == 137}) immediately.
     */
    public static FetchResult fetchGithubFlakeToStore(Context ctx, Instance inst, String flakeUrl,
                                                      String gcRootName,
                                                      HttpClient.CancelToken cancel,
                                                      Consumer<String> onStatus) throws IOException {
        return fetchGithubFlakeToStore(ctx, inst, flakeUrl, gcRootName, "source", true, cancel, onStatus);
    }

    public static FetchResult fetchGithubFlakeToStore(Context ctx, Instance inst, String flakeUrl,
                                                      String gcRootName, String prefetchName,
                                                      boolean requireFlakeNix,
                                                      HttpClient.CancelToken cancel,
                                                      Consumer<String> onStatus) throws IOException {
        if (cancel != null) cancel.check();
        if (ctx == null || inst == null) return null;
        String effPrefetchName = (prefetchName != null && !prefetchName.trim().isEmpty())
            ? prefetchName.trim() : "source";
        NixCommonLogic.GithubFlakeRef ref = NixCommonLogic.parseGithubFlakeRef(flakeUrl);
        if (ref == null) return null;
        String archiveUrl = ref.archiveUrl();
        if (archiveUrl.isEmpty()) return null;

        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !SharedNixStore.usesSharedNix(rootfs)
                || !new File(rootfs, "usr/bin/nix").exists()) {
            return null;
        }

        String guestProxy = inst.effectiveProxy(ctx);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(ctx, archiveUrl, guestProxy);
        if (!GithubMirrorPolicy.hasMirroredCandidate(candidates)) return null;

        String canonRoot;
        try {
            canonRoot = rootfs.getCanonicalPath();
        } catch (IOException e) {
            return null;
        }
        String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
        File tmpDir = new File(rootfs, "tmp");
        if (!PosixFs.ensureSafeSubdir(tmpDir, rootPrefix, 01777)) {
            InstanceProvisioner.logDistroEvent(inst.id,
                "Skipping host flake mirror: unsafe guest /tmp directory");
            return null;
        }

        SharedNixStore.ensureSharedNix(ctx);
        File tmpTar = new File(tmpDir,
            "oronix-flake-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".tar.gz");
        Proxy proxy = HttpClient.parseProxy(guestProxy);
        String repoLabel = ref.owner + "/" + ref.repo;
        String refLower = ref.ref.toLowerCase(Locale.ROOT);
        boolean explicitShaRef = NixCommonLogic.isValidRev(refLower);

        try {
            for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
                if (!cand.isMirrored()) continue;
                if (cancel != null) cancel.check();
                PosixFs.removeIfFileOrSymlink(tmpTar);
                status(onStatus, I18n.t(S.turnip_stage_connect_mirror));
                try {
                    HttpClient.downloadWithRedirects(
                        ctx, cand.url, tmpTar, proxy,
                        GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS,
                        NixCommonLogic.MAX_FLAKE_TARBALL_BYTES,
                        cancel,
                        (done, total) -> {
                            if (onStatus != null && done > 0L) {
                                String sz = total > 0L
                                    ? String.format(Locale.US, "%.1f / %.1f MB", done / 1048576.0, total / 1048576.0)
                                    : String.format(Locale.US, "%.1f MB", done / 1048576.0);
                                onStatus.accept(I18n.t(S.repo_stage_fetch_flake_meta, repoLabel) + " (" + sz + ")");
                            }
                        });
                    if (cancel != null) cancel.check();
                    if (tmpTar.length() > NixCommonLogic.MAX_FLAKE_TARBALL_BYTES) {
                        throw new IOException(I18n.t(S.turnip_err_too_large));
                    }
                    if (!PosixFs.isValidGzipFile(tmpTar)) {
                        throw new IOException(I18n.t(S.distro_err_invalid_gzip));
                    }

                    String extractedRev = extractRevFromFile(tmpTar);
                    if (explicitShaRef) {
                        if (!extractedRev.isEmpty() && !refLower.equalsIgnoreCase(extractedRev)) {
                            throw new IOException("Mirrored flake rev mismatch");
                        }
                        if (extractedRev.isEmpty()) {
                            extractedRev = refLower;
                        }
                    }

                    NixCommonLogic.PrefetchResult pr;
                    List<String> inputStorePaths;
                    synchronized (SharedNixStore.NIX_LOCK) {
                        SharedNixStore.enterNixLock();
                        try {
                            if (cancel != null) cancel.check();
                            status(onStatus, I18n.t(S.repo_stage_fetch_flake_meta, repoLabel));
                            String cmd = NixCommonLogic.buildPrefetchTarballCmd("/tmp/" + tmpTar.getName(), effPrefetchName);
                            GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(
                                ctx, rootfs, "", cmd, MAX_CMD_BYTES, cancel, onStatus);
                            if (r.exitCode != 0) {
                                throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                                    I18n.t(S.repo_err_fetch_flake, NixCommonLogic.extractError(r.exitCode, r.output)));
                            }
                            pr = NixCommonLogic.parsePrefetchJson(r.output);

                            if (!ref.narHash.isEmpty() && !ref.narHash.equals(pr.narHash)) {
                                throw new IOException("Mirrored flake narHash mismatch");
                            }
                            String sub = MirrorLogic.mapGuestNixSubpath(pr.storePath);
                            if (sub == null || sub.isEmpty()) {
                                throw new IOException("Invalid flake store path");
                            }
                            File sharedNix = SharedNixStore.sharedNixDir(ctx);
                            String sharedNixCanon = sharedNix.getCanonicalPath();
                            String sharedNixPrefix = "/".equals(sharedNixCanon) ? "/" : (sharedNixCanon + File.separator);
                            File unpackedDir = new File(sharedNix, sub);
                            if (PosixFs.isSymlink(unpackedDir) || !unpackedDir.isDirectory()) {
                                throw new IOException("Invalid unpacked flake directory");
                            }
                            String unpackedCanon = unpackedDir.getCanonicalPath();
                            if (!unpackedCanon.startsWith(sharedNixPrefix)) {
                                throw new IOException("Unpacked flake path escapes shared /nix");
                            }
                            String unpackedPrefix = "/".equals(unpackedCanon) ? "/" : (unpackedCanon + File.separator);
                            if (requireFlakeNix) {
                                File flakeNix = new File(unpackedDir, "flake.nix");
                                if (!isSafeRegularFileInside(flakeNix, unpackedPrefix)) {
                                    throw new IOException("Unpacked archive does not contain a valid flake.nix");
                                }
                                inputStorePaths = readFlakeLockInputStorePaths(unpackedDir, unpackedPrefix);
                            } else {
                                inputStorePaths = Collections.emptyList();
                            }
                            if (gcRootName != null && !gcRootName.isEmpty()) {
                                SharedNixStore.pinSharedGcRoot(ctx, gcRootName, pr.storePath);
                            }
                        } finally {
                            SharedNixStore.exitNixLock();
                        }
                    }

                    recordMirrorOk(cand);
                    String finalRev = NixCommonLogic.isValidRev(extractedRev)
                        ? extractedRev : NixCommonLogic.fallbackRevFromStorePath(pr.storePath);
                    String lockedUrl = NixCommonLogic.isValidRev(extractedRev)
                        ? ref.lockedFlakeUrl(extractedRev, pr.narHash) : "";
                    return new FetchResult(finalRev, pr.narHash, pr.storePath, lockedUrl, inputStorePaths);
                } catch (HttpClient.CancelledException ce) {
                    throw ce;
                } catch (GuestCommandRunner.GuestCommandException gce) {
                    if (gce.exitCode == 137) throw gce;
                    if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                    recordMirrorFail(cand);
                    InstanceProvisioner.logDistroEvent(inst.id,
                        "GitHub flake mirror import failed (" + cand.mirrorPrefix + " for " + repoLabel + "): " + safeErr(gce));
                    PosixFs.removeIfFileOrSymlink(tmpTar);
                } catch (IOException e) {
                    if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                    recordMirrorFail(cand);
                    InstanceProvisioner.logDistroEvent(inst.id,
                        "GitHub flake mirror fetch failed (" + cand.mirrorPrefix + " for " + repoLabel + "): " + safeErr(e));
                    PosixFs.removeIfFileOrSymlink(tmpTar);
                }
            }
            InstanceProvisioner.logDistroEvent(inst.id,
                "GitHub flake mirror prefetch exhausted for " + repoLabel + "; falling back to direct nix fetch");
            return null;
        } finally {
            PosixFs.removeIfFileOrSymlink(tmpTar);
        }
    }

    private static List<String> findMissingStorePaths(Context ctx, List<String> storePaths) {
        List<String> missing = new ArrayList<>();
        for (String p : storePaths) {
            if (NixCommonLogic.isValidStorePath(p) && !isLocalStorePathPresent(ctx, p)) {
                missing.add(p);
            }
        }
        return missing;
    }

    private static boolean isSafeRegularFileInside(File child, String parentCanonPrefix) {
        if (child == null || parentCanonPrefix == null || parentCanonPrefix.isEmpty()) return false;
        if (PosixFs.isSymlink(child) || !child.isFile()) return false;
        try {
            return child.getCanonicalPath().startsWith(parentCanonPrefix);
        } catch (IOException e) {
            return false;
        }
    }

    private static String extractRevFromFile(File gzFile) {
        try (FileInputStream in = new FileInputStream(gzFile)) {
            return NixCommonLogic.extractGithubArchiveRev(in);
        } catch (IOException e) {
            return "";
        }
    }

    private static List<String> readFlakeLockInputStorePaths(File unpackedDir, String unpackedPrefix) {
        File lockFile = new File(unpackedDir, "flake.lock");
        if (!isSafeRegularFileInside(lockFile, unpackedPrefix)
                || lockFile.length() <= 0L || lockFile.length() > MAX_LOCK_FILE_BYTES) {
            return Collections.emptyList();
        }
        try {
            String json = new String(Files.readAllBytes(lockFile.toPath()), StandardCharsets.UTF_8);
            return NixCommonLogic.parseFlakeLockInputStorePaths(json);
        } catch (IOException e) {
            return Collections.emptyList();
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

    private static void status(Consumer<String> cb, String msg) {
        if (cb != null && msg != null) cb.accept(msg);
    }

    private static String safeErr(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }
}
