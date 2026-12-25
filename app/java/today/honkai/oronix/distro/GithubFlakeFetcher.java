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
 * for the local {@code nix store prefetch-file --unpack} import step.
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

    /** Returns true when {@code flakeUrl} is a supported {@code github:} ref with at least one mirrored host candidate. */
    public static boolean shouldPreferHostMirror(Context ctx, Instance inst, String flakeUrl) {
        if (ctx == null || inst == null) return false;
        NixCommonLogic.GithubFlakeRef ref = NixCommonLogic.parseGithubFlakeRef(flakeUrl);
        if (ref == null) return false;
        String archiveUrl = ref.archiveUrl();
        if (archiveUrl.isEmpty()) return false;
        return GithubMirrorPolicy.hasMirroredCandidate(
            PrefsStore.githubCandidateUrls(ctx, archiveUrl, inst.effectiveProxy(ctx)));
    }

    /**
     * Fetches a {@code github:} flake via configured GitHub mirrors into shared {@code /nix/store}.
     * Returns {@code null} when {@code flakeUrl} is unsupported, no mirrored candidate is configured/healthy,
     * or all mirrored attempts fail (allowing callers to fall back to direct guest {@code nix}).
     * Propagates {@link HttpClient.CancelledException} and guest SIGKILL ({@code exitCode == 137}) immediately.
     */
    public static FetchResult fetchGithubFlakeToStore(Context ctx, Instance inst, String flakeUrl,
                                                      HttpClient.CancelToken cancel,
                                                      Consumer<String> onStatus) throws IOException {
        if (cancel != null) cancel.check();
        if (ctx == null || inst == null) return null;
        NixCommonLogic.GithubFlakeRef ref = NixCommonLogic.parseGithubFlakeRef(flakeUrl);
        if (ref == null) return null;
        String archiveUrl = ref.archiveUrl();
        if (archiveUrl.isEmpty()) return null;

        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !new File(rootfs, "usr/bin/nix").exists()) return null;

        String guestProxy = inst.effectiveProxy(ctx);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(ctx, archiveUrl, guestProxy);
        if (!GithubMirrorPolicy.hasMirroredCandidate(candidates)) return null;

        SharedNixStore.ensureSharedNix(ctx);
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();
        File tmpTar = new File(tmpDir,
            "oronix-flake-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".tar.gz");
        Proxy proxy = HttpClient.parseProxy(guestProxy);
        String repoLabel = ref.owner + "/" + ref.repo;

        try {
            for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
                if (!cand.isMirrored()) continue;
                if (cancel != null) cancel.check();
                tmpTar.delete();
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
                    if (!NixCommonLogic.isValidRev(extractedRev)) {
                        String refLower = ref.ref.toLowerCase(Locale.ROOT);
                        if (NixCommonLogic.isValidRev(refLower)) extractedRev = refLower;
                    }

                    NixCommonLogic.PrefetchResult pr;
                    synchronized (SharedNixStore.NIX_LOCK) {
                        SharedNixStore.enterNixLock();
                        try {
                            if (cancel != null) cancel.check();
                            status(onStatus, I18n.t(S.repo_stage_fetch_flake_meta, repoLabel));
                            String cmd = NixCommonLogic.buildPrefetchTarballCmd("/tmp/" + tmpTar.getName(), "source");
                            GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(
                                ctx, rootfs, "", cmd, MAX_CMD_BYTES, cancel, onStatus);
                            if (r.exitCode != 0) {
                                throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                                    I18n.t(S.repo_err_fetch_flake, NixCommonLogic.extractError(r.exitCode, r.output)));
                            }
                            pr = NixCommonLogic.parsePrefetchJson(r.output);
                        } finally {
                            SharedNixStore.exitNixLock();
                        }
                    }

                    if (!ref.narHash.isEmpty() && !ref.narHash.equals(pr.narHash)) {
                        throw new IOException("Mirrored flake narHash mismatch");
                    }
                    String sub = MirrorLogic.mapGuestNixSubpath(pr.storePath);
                    if (sub == null || sub.isEmpty()) {
                        throw new IOException("Invalid flake store path");
                    }
                    File unpackedDir = new File(SharedNixStore.sharedNixDir(ctx), sub);
                    if (!new File(unpackedDir, "flake.nix").isFile()) {
                        throw new IOException("Unpacked archive does not contain flake.nix");
                    }
                    List<String> inputStorePaths = readFlakeLockInputStorePaths(unpackedDir);
                    recordMirrorOk(cand);

                    String finalRev = NixCommonLogic.isValidRev(extractedRev)
                        ? extractedRev : ("lm" + (System.currentTimeMillis() / 1000L));
                    String lockedUrl = NixCommonLogic.isValidRev(extractedRev)
                        ? ref.lockedFlakeUrl(extractedRev) : "";
                    return new FetchResult(finalRev, pr.narHash, pr.storePath, lockedUrl, inputStorePaths);
                } catch (HttpClient.CancelledException ce) {
                    throw ce;
                } catch (GuestCommandRunner.GuestCommandException gce) {
                    if (gce.exitCode == 137) throw gce;
                    if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                    recordMirrorFail(cand);
                    InstanceProvisioner.logDistroEvent(inst.id,
                        "GitHub flake mirror import failed (" + cand.mirrorPrefix + " for " + repoLabel + "): " + safeErr(gce));
                    tmpTar.delete();
                } catch (IOException e) {
                    if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                    recordMirrorFail(cand);
                    InstanceProvisioner.logDistroEvent(inst.id,
                        "GitHub flake mirror fetch failed (" + cand.mirrorPrefix + " for " + repoLabel + "): " + safeErr(e));
                    tmpTar.delete();
                }
            }
            InstanceProvisioner.logDistroEvent(inst.id,
                "GitHub flake mirror prefetch exhausted for " + repoLabel + "; falling back to direct nix fetch");
            return null;
        } finally {
            tmpTar.delete();
        }
    }

    private static String extractRevFromFile(File gzFile) {
        try (FileInputStream in = new FileInputStream(gzFile)) {
            return NixCommonLogic.extractGithubArchiveRev(in);
        } catch (IOException e) {
            return "";
        }
    }

    private static List<String> readFlakeLockInputStorePaths(File unpackedDir) {
        File lockFile = new File(unpackedDir, "flake.lock");
        if (!lockFile.isFile() || lockFile.length() <= 0L || lockFile.length() > MAX_LOCK_FILE_BYTES) {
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
