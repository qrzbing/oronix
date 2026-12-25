package today.honkai.oronix.distro;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.system.StructUtsname;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.TarGzExtractor;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.platform.DiagnosticsLogic;

/**
 * Instance lifecycle provisioning: ABI checks, bootstrap tarball cache, shared {@code ~/.ssh}
 * mountpoints, instance creation, reinstall, runtime base installation, and opengl-driver provisioning.
 */
public final class InstanceProvisioner {
    static final String ID_NIX = "nix";

    static final String OPENGL_DRIVER_LINK = "/run/opengl-driver";
    static final String OPENGL_DRIVER_STATE = "/root/.local/state/oronix/opengl-driver";
    public static final String RUNTIME_STATE = "/root/.local/state/oronix/runtime";
    public static final String CONFIG_STATE = "/root/.local/state/oronix/config";
    static final String NIX_LD_BIN = RUNTIME_STATE + "/libexec/nix-ld";
    static final String NIX_LD_DIR = RUNTIME_STATE + "/share/nix-ld";
    static final String NIX_LD_LINK = "/run/current-system/sw/share/nix-ld";
    public static final String DEFAULT_VK_ICD_DIR = OPENGL_DRIVER_LINK + "/share/vulkan/icd.d";
    public static final String DEFAULT_VK_ICD = DEFAULT_VK_ICD_DIR + "/freedreno_icd.aarch64.json";
    public static final String DEFAULT_VK_ICD_MARKER = DEFAULT_VK_ICD_DIR + "/" + TurnipLogic.ORONIX_TURNIP_MARKER_NAME;
    public static final String DEFAULT_VK_GPU_MARKER = DEFAULT_VK_ICD_DIR + "/" + TurnipLogic.ORONIX_GPU_MARKER_NAME;
    public static final String FALLBACK_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    public static final String FALLBACK_PANVK_ICD = "/opt/panvk/panfrost_icd.aarch64.json";
    static final String EGL_MESA_VENDOR = OPENGL_DRIVER_LINK + "/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = OPENGL_DRIVER_LINK + "/lib/dri";
    static final String DEFAULT_FONTS_CONF = "/etc/fonts/oronix-fonts.conf";
    static final String STATE_FONTS_CONF = "/root/.local/state/oronix/fonts.conf";
    static final String BASE_REV_REL_PATH = "etc/oronix/base-rev";
    private static final String SHARED_BASE_REV_CACHE_FILE = "base-flake-rev.txt";
    private static final int MAX_BASE_REV_FILE_BYTES = 256;

    public interface InstallListener {
        void onStage(String text, int percent);
    }

    private static volatile MirrorLogic.RuntimeAbiStatus cachedRuntimeAbi;

    private InstanceProvisioner() {}

    private static String hostKernelMachine() {
        try {
            StructUtsname uts = Os.uname();
            return (uts != null && uts.machine != null) ? uts.machine : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int readPackagedJanuxElfMachine(Context ctx) {
        if (ctx == null) return MirrorLogic.ELF_MACHINE_UNCHECKED;
        try {
            String libDir = ctx.getApplicationContext().getApplicationInfo().nativeLibraryDir;
            if (libDir == null || libDir.isEmpty()) return MirrorLogic.ELF_MACHINE_INVALID;
            File f = new File(libDir, "libjanux.so");
            if (!f.isFile()) return MirrorLogic.ELF_MACHINE_INVALID;
            byte[] head = new byte[24];
            int got = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                while (got < head.length) {
                    int r = in.read(head, got, head.length - got);
                    if (r <= 0) break;
                    got += r;
                }
            }
            return MirrorLogic.readElf64Machine(head, got);
        } catch (Throwable ignored) {
            return MirrorLogic.ELF_MACHINE_INVALID;
        }
    }

    /**
     * Evaluates host kernel architecture, 64-bit userland support, and packaged libjanux.so ELF
     * architecture. Pass a non-null {@code ctx} whenever available to detect ARM-translated x86_64
     * emulators and missing libjanux.so installs.
     */
    public static MirrorLogic.RuntimeAbiStatus runtimeAbiStatus(Context ctx) {
        MirrorLogic.RuntimeAbiStatus cached = cachedRuntimeAbi;
        if (cached != null) return cached;
        String kMach = hostKernelMachine();
        if (ctx == null) {
            return MirrorLogic.evaluateRuntimeAbi(kMach, MirrorLogic.ELF_MACHINE_UNCHECKED,
                Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        }
        int elfMachine = readPackagedJanuxElfMachine(ctx);
        MirrorLogic.RuntimeAbiStatus st = MirrorLogic.evaluateRuntimeAbi(kMach, elfMachine,
            Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        cachedRuntimeAbi = st;
        return st;
    }

    public static String deviceAbi() {
        return runtimeAbiStatus(null).effectiveAbi;
    }

    public static boolean isSupportedAbi() {
        return runtimeAbiStatus(null).isSupported();
    }

    public static boolean isSupportedAbi(Context ctx) {
        return runtimeAbiStatus(ctx).isSupported();
    }

    public static String unsupportedAbiMessage(Context ctx) {
        MirrorLogic.RuntimeAbiStatus st = runtimeAbiStatus(ctx);
        if (st.status == MirrorLogic.ABI_TRANSLATED_MISMATCH) {
            String host = !st.kernelAbi.isEmpty() ? st.kernelAbi : st.effectiveAbi;
            return I18n.t(S.distro_err_abi_translated_mismatch, host, st.packagedJanuxAbi);
        }
        if (st.status == MirrorLogic.ABI_MISSING_JANUX) {
            return I18n.t(S.distro_err_abi_missing_janux, st.effectiveAbi);
        }
        return I18n.t(S.distro_err_unsupported_abi, st.effectiveAbi);
    }

    public static void logDistroEvent(String instId, String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        String safe = DiagnosticsLogic.redact(msg).trim();
        if (safe.isEmpty()) return;
        android.util.Log.w("Oronix.Distro", safe);
        AppLogStore.append(instId != null ? instId : "", AppLogStore.CAT_EVENT, "distro", safe);
    }

    private static void ensureSupportedRuntimeAbi(Context ctx) throws IOException {
        MirrorLogic.RuntimeAbiStatus st = runtimeAbiStatus(ctx);
        if (!st.isSupported()) {
            logDistroEvent("", "Blocked operation on unsupported runtime ABI: " + st.diagnosticWarning());
            throw new IOException(unsupportedAbiMessage(ctx));
        }
    }

    static File imagesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "images");
    }

    /* Stage-0 bootstrap uses the frozen Alpine minirootfs tarball (kept under alpine.tar.gz for cache reuse). */
    public static File cachedBootstrapTar(Context ctx) {
        return new File(imagesDir(ctx), "alpine.tar.gz");
    }

    public static boolean isBootstrapCached(Context ctx) {
        return PosixFs.isValidGzipFile(cachedBootstrapTar(ctx));
    }

    public static void deleteBootstrapCache(Context ctx) {
        cachedBootstrapTar(ctx).delete();
    }

    static File sharedSshDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "shared_ssh");
    }

    static boolean ensureGuestSshMountpoint(File rootfs, String effHome) {
        if (rootfs == null || !rootfs.isDirectory()) return false;
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return false;
        }
        String[] segs = effHome.substring(1).split("/");
        if (segs.length == 0) return false;
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        try {
            String canonRoot = rootfs.getCanonicalPath();
            String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + "/");
            File cur = rootfs;
            for (String seg : segs) {
                cur = new File(cur, seg);
                if (!PosixFs.ensureSafeSubdir(cur, rootPrefix, 0755)) return false;
            }
            File sshDir = new File(cur, ".ssh");
            if (!PosixFs.ensureSafeSubdir(sshDir, rootPrefix, 0700)) return false;
            Os.chmod(sshDir.getPath(), 0700);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String sharedSshBindSpec(Context ctx, Instance inst) {
        if (ctx == null || inst == null || !inst.sharedSsh) return null;
        String effHome = inst.effectiveHome();
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return null;
        }
        File dir = sharedSshDir(ctx);
        if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return null;
        if (!ensureGuestSshMountpoint(inst.rootfsDir(), effHome)) return null;
        return dir.getAbsolutePath() + ":" + effHome + "/.ssh";
    }

    static void ensureBrotli(Context ctx, Instance inst) throws IOException {
        ensureBrotli(ctx, inst, null);
    }

    public static void ensureBrotli(Context ctx, Instance inst, HttpClient.CancelToken cancel) throws IOException {
        File rootfs = inst.rootfsDir();
        if (new File(rootfs, "usr/bin/brotli").exists()) return;
        GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache brotli", 64 * 1024, cancel, null);
        if (r.exitCode != 0) {
            throw GuestCommandRunner.guestCommandFailed(ctx, "apk", inst.id, r,
                I18n.t(S.distro_err_install_brotli, NixCommonLogic.extractError(r.exitCode, r.output)));
        }
    }

    private static final class ResolvedBaseFlake {
        final String storePath;
        final String rev;
        final List<String> inputStorePaths;

        ResolvedBaseFlake(String storePath, String rev, List<String> inputStorePaths) {
            this.storePath = storePath;
            this.rev = UpdateManifestLogic.isValidCommitRev(rev) ? rev : "";
            this.inputStorePaths = inputStorePaths;
        }
    }

    private static File sharedBaseRevCacheFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), SHARED_BASE_REV_CACHE_FILE);
    }

    private static String readCachedSharedBaseRev(Context ctx, String expectedStorePath) {
        if (ctx == null || !NixCommonLogic.isValidStorePath(expectedStorePath)) return "";
        File f = sharedBaseRevCacheFile(ctx);
        if (!f.isFile() || PosixFs.isSymlink(f) || f.length() <= 0L || f.length() > 1024L) return "";
        String raw = PosixFs.readTrimmed(f);
        if (raw.isEmpty()) return "";
        String[] lines = raw.split("\\r?\\n", -1);
        if (lines.length < 2) return "";
        String sp = lines[0].trim();
        String rev = lines[1].trim().toLowerCase(Locale.ROOT);
        if (!expectedStorePath.equals(sp)) return "";
        return UpdateManifestLogic.isValidCommitRev(rev) ? rev : "";
    }

    private static void saveCachedSharedBaseRev(Context ctx, String storePath, String rev) {
        if (ctx == null || !NixCommonLogic.isValidStorePath(storePath)
                || !UpdateManifestLogic.isValidCommitRev(rev)) {
            return;
        }
        try {
            PosixFs.writePrivateTextIfChanged(
                sharedBaseRevCacheFile(ctx), storePath + "\n" + rev + "\n", 0600);
        } catch (Throwable ignored) {}
    }

    /**
     * Reads the persisted 40-hex managed base commit SHA from {@code <rootfs>/etc/oronix/base-rev}
     * safely ({@code O_NOFOLLOW} + size cap), returning {@code ""} when absent or invalid.
     */
    public static String readInstanceBaseRev(Instance inst) {
        if (inst == null) return "";
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || PosixFs.isSymlink(rootfs)) return "";
        File etcDir = new File(rootfs, "etc");
        File oronixDir = new File(etcDir, "oronix");
        File revFile = new File(oronixDir, "base-rev");
        if (PosixFs.isSymlink(etcDir) || PosixFs.isSymlink(oronixDir) || PosixFs.isSymlink(revFile)) {
            return "";
        }
        FileDescriptor fd = null;
        try {
            fd = Os.open(revFile.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L || st.st_size > MAX_BASE_REV_FILE_BYTES) {
                return "";
            }
            byte[] buf = new byte[(int) st.st_size];
            int total = 0;
            while (total < buf.length) {
                int r = Os.read(fd, buf, total, buf.length - total);
                if (r <= 0) break;
                total += r;
            }
            if (total <= 0) return "";
            String rev = new String(buf, 0, total, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            return UpdateManifestLogic.isValidCommitRev(rev) ? rev : "";
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    private static void writeInstanceBaseRev(Instance inst, String rev) {
        if (inst == null || !UpdateManifestLogic.isValidCommitRev(rev)) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || PosixFs.isSymlink(rootfs)) return;
        try {
            String canonRoot = rootfs.getCanonicalPath();
            String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
            File etcDir = new File(rootfs, "etc");
            if (!PosixFs.ensureSafeSubdir(etcDir, rootPrefix, 0755)) return;
            File oronixDir = new File(etcDir, "oronix");
            if (!PosixFs.ensureSafeSubdir(oronixDir, rootPrefix, 0755)) return;
            File revFile = new File(oronixDir, "base-rev");
            if (PosixFs.isSymlink(revFile)) {
                PosixFs.removeIfFileOrSymlink(revFile);
            } else if (revFile.isDirectory()) {
                return;
            }
            PosixFs.writeTextIfChanged(revFile, rev + "\n");
        } catch (Throwable ignored) {}
    }

    /**
     * Resolves the managed {@code oronix-packages} flake in shared {@code /nix/store} and prefetches
     * its locked {@code github:} inputs (e.g. {@code nixpkgs}) via GitHub mirrors OUTSIDE {@code NIX_LOCK}.
     */
    private static ResolvedBaseFlake resolveManagedBaseFlake(Context ctx, Instance inst, boolean forceRefresh,
                                                             String targetRevOrNull,
                                                             HttpClient.CancelToken cancel,
                                                             InstallListener listener) throws IOException {
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        String pinnedTargetRev = UpdateManifestLogic.isValidCommitRev(targetRevOrNull)
            ? targetRevOrNull.trim().toLowerCase(Locale.ROOT) : "";
        String flakeUrl = !pinnedTargetRev.isEmpty()
            ? (NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL + "/" + pinnedTargetRev)
            : NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;

        String storePath = "";
        String resolvedRev = "";
        String pinned = SharedNixStore.readSharedGcRoot(ctx, NixCommonLogic.BASE_ORONIX_PACKAGES_GCROOT_NAME);
        if (!pinned.isEmpty() && GithubFlakeFetcher.isValidFlakeStoreDir(ctx, pinned, true)) {
            String cachedRev = readCachedSharedBaseRev(ctx, pinned);
            boolean canReuse = (!forceRefresh && pinnedTargetRev.isEmpty())
                || (!pinnedTargetRev.isEmpty() && pinnedTargetRev.equals(cachedRev));
            if (canReuse) {
                storePath = pinned;
                resolvedRev = cachedRev;
            }
        }
        if (storePath.isEmpty()) {
            if (GithubFlakeFetcher.shouldPreferHostMirror(ctx, inst, flakeUrl)) {
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_connect_mirror), 94);
                Consumer<String> onMirrorStatus = listener != null ? (line -> listener.onStage(line, 95)) : null;
                GithubFlakeFetcher.FetchResult fetched = GithubFlakeFetcher.fetchGithubFlakeToStore(
                    ctx, inst, flakeUrl,
                    NixCommonLogic.BASE_ORONIX_PACKAGES_GCROOT_NAME, cancel, onMirrorStatus);
                if (fetched != null && GithubFlakeFetcher.isValidFlakeStoreDir(ctx, fetched.storePath, true)) {
                    storePath = fetched.storePath;
                    String fRev = fetched.rev != null ? fetched.rev.trim().toLowerCase(Locale.ROOT) : "";
                    resolvedRev = UpdateManifestLogic.isValidCommitRev(fRev) ? fRev : pinnedTargetRev;
                    saveCachedSharedBaseRev(ctx, storePath, resolvedRev);
                }
            }
            if (cancel != null) cancel.check();
        }
        if (storePath.isEmpty()) {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    SharedNixStore.ensureSharedNix(ctx);
                    FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                    if (listener != null) {
                        listener.onStage(I18n.t(S.repo_stage_fetch_flake_meta, "qrzbing/oronix-packages"), 95);
                    }
                    String metaCmd = NixCommonLogic.buildFlakeMetadataCmd(flakeUrl);
                    GuestCommandRunner.CmdResult r = runStageCmd(
                        ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), metaCmd, cancel, listener, 95);
                    String resolved = NixCommonLogic.parseFlakeMetadataStorePath(r.output);
                    if (!GithubFlakeFetcher.isValidFlakeStoreDir(ctx, resolved, true)) {
                        throw new IOException(I18n.t(S.repo_err_fetch_flake, "invalid managed base flake"));
                    }
                    String metaRev = NixCommonLogic.parseFlakeMetadataRev(r.output);
                    resolvedRev = UpdateManifestLogic.isValidCommitRev(metaRev) ? metaRev : pinnedTargetRev;
                    SharedNixStore.pinSharedGcRoot(ctx, NixCommonLogic.BASE_ORONIX_PACKAGES_GCROOT_NAME, resolved);
                    saveCachedSharedBaseRev(ctx, resolved, resolvedRev);
                    storePath = resolved;
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
        }

        /* Prefetch locked github: inputs (especially nixpkgs) via GitHub mirrors OUTSIDE NIX_LOCK. */
        List<NixCommonLogic.LockedGithubInput> lockedInputs = GithubFlakeFetcher.readLockedGithubInputs(ctx, storePath);
        List<String> inputStorePaths = new ArrayList<>(lockedInputs.size());
        Consumer<String> onInputStatus = listener != null ? (line -> listener.onStage(line, 95)) : null;
        for (NixCommonLogic.LockedGithubInput in : lockedInputs) {
            if (!NixCommonLogic.isValidStorePath(in.storePath)) continue;
            inputStorePaths.add(in.storePath);
            if (GithubFlakeFetcher.isLocalStorePathPresent(ctx, in.storePath)) continue;
            if (cancel != null) cancel.check();
            String lockedUrl = in.lockedFlakeUrl();
            if (!lockedUrl.isEmpty() && GithubFlakeFetcher.shouldPreferHostMirror(ctx, inst, lockedUrl)) {
                GithubFlakeFetcher.fetchGithubFlakeToStore(
                    ctx, inst, lockedUrl, null, in.name, false, cancel, onInputStatus);
            }
        }
        return new ResolvedBaseFlake(storePath, resolvedRev, inputStorePaths);
    }

    public static void installRuntimeBase(Context ctx, Instance inst, InstallListener listener) throws IOException {
        installRuntimeBase(ctx, inst, null, listener, false, null);
    }

    public static void installRuntimeBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                          InstallListener listener) throws IOException {
        installRuntimeBase(ctx, inst, cancel, listener, false, null);
    }

    public static void installRuntimeBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                          InstallListener listener, boolean forceRefresh) throws IOException {
        installRuntimeBase(ctx, inst, cancel, listener, forceRefresh, null);
    }

    private static void installRuntimeBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                           InstallListener listener, boolean forceRefresh,
                                           String targetRevOrNull) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        ResolvedBaseFlake base = resolveManagedBaseFlake(ctx, inst, forceRefresh, targetRevOrNull, cancel, listener);

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (!new File(inst.rootfsDir(), "usr/bin/brotli").exists()) {
                    if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_brotli), 95);
                    ensureBrotli(ctx, inst, cancel);
                }
                Consumer<String> onPrefetchLine = listener != null ? (line -> listener.onStage(line, 95)) : null;
                boolean allInputsPresent = GithubFlakeFetcher.prefetchFlakeInputsLocked(
                    ctx, inst, base.inputStorePaths, cancel, onPrefetchLine);
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_runtime), 96);
                String cmd = MirrorLogic.buildManagedBaseInstallCmd(
                    SharedNixStore.safeNixId(inst.id), base.storePath,
                    inst.effectiveBaseProfile(), forceRefresh || !allInputsPresent);
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 96);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (UpdateManifestLogic.isValidCommitRev(base.rev)) {
                    writeInstanceBaseRev(inst, base.rev);
                }
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /** Refreshes the shared {@code base-oronix-packages} pin, rebuilds the instance base, and refreshes compat rules. */
    public static void updateManagedBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                         InstallListener listener) throws IOException {
        updateManagedBase(ctx, inst, null, cancel, listener);
    }

    /**
     * Rebuilds the instance managed base, optionally pinned to a validated 40-hex {@code targetRevOrNull}
     * commit of {@code qrzbing/oronix-packages}, and persists {@code /etc/oronix/base-rev}.
     */
    public static void updateManagedBase(Context ctx, Instance inst, String targetRevOrNull,
                                         HttpClient.CancelToken cancel,
                                         InstallListener listener) throws IOException {
        String pinnedRev = UpdateManifestLogic.isValidCommitRev(targetRevOrNull) ? targetRevOrNull : null;
        installRuntimeBase(ctx, inst, cancel, listener, true, pinnedRev);
        AppCompatStore.refreshBestEffort(ctx, cancel);
        String revPart = pinnedRev != null ? (", rev=" + pinnedRev.substring(0, 7)) : "";
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro",
            "Managed base updated (profile=" + inst.effectiveBaseProfile() + revPart + ")");
    }

    static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            InstallListener listener) throws IOException {
        installGuestTurnipFromFlake(ctx, inst, openglDriverAttr, null, listener);
    }

    /** Installs a Guest Turnip variant directly from github:qrzbing/oronix-packages and pins $GC/opengl-driver. */
    public static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            HttpClient.CancelToken cancel, InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (!"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        if (!TurnipLogic.isValidOpenGlDriverAttr(openglDriverAttr)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);

        String effectiveFlakeRef = NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
        String prefetchedStorePath = "";
        List<String> inputStorePaths = Collections.emptyList();
        if (GithubFlakeFetcher.shouldPreferHostMirror(ctx, inst, NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL)) {
            if (listener != null) listener.onStage(I18n.t(S.turnip_stage_connect_mirror), 10);
            Consumer<String> onMirrorStatus = listener != null ? (line -> listener.onStage(line, 15)) : null;
            GithubFlakeFetcher.FetchResult prefetched = GithubFlakeFetcher.fetchGithubFlakeToStore(
                ctx, inst, NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL,
                NixCommonLogic.GPU_ORONIX_PACKAGES_GCROOT_NAME, cancel, onMirrorStatus);
            if (prefetched != null) {
                String localRef = prefetched.localFlakeRef();
                if (!localRef.isEmpty()) {
                    effectiveFlakeRef = localRef;
                    prefetchedStorePath = prefetched.storePath;
                    inputStorePaths = prefetched.inputStorePaths;
                }
            }
            if (cancel != null) cancel.check();
        }

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (!prefetchedStorePath.isEmpty() && !GithubFlakeFetcher.isLocalStorePathPresent(ctx, prefetchedStorePath)) {
                    effectiveFlakeRef = NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
                    inputStorePaths = Collections.emptyList();
                }
                Consumer<String> onPrefetchLine = listener != null ? (line -> listener.onStage(line, 20)) : null;
                boolean allInputsPresent = GithubFlakeFetcher.prefetchFlakeInputsLocked(
                    ctx, inst, inputStorePaths, cancel, onPrefetchLine);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_flake_build, openglDriverAttr), 25);
                String cmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
                    SharedNixStore.safeNixId(inst.id), effectiveFlakeRef, openglDriverAttr, !allInputsPresent);
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 65);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    static void resetGuestTurnipToMesa(Context ctx, Instance inst, InstallListener listener) throws IOException {
        resetGuestTurnipToMesa(ctx, inst, null, listener);
    }

    /** Resets an instance's $GC/opengl-driver back to stock oronix-packages#bases.desktop.opengl-driver (Mesa). */
    public static void resetGuestTurnipToMesa(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                       InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        ResolvedBaseFlake base = resolveManagedBaseFlake(ctx, inst, false, null, cancel, listener);

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                Consumer<String> onPrefetchLine = listener != null ? (line -> listener.onStage(line, 25)) : null;
                boolean allInputsPresent = GithubFlakeFetcher.prefetchFlakeInputsLocked(
                    ctx, inst, base.inputStorePaths, cancel, onPrefetchLine);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_reset_mesa), 35);
                String cmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd(
                    SharedNixStore.safeNixId(inst.id), "path:" + base.storePath, !allInputsPresent);
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 70);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    public static File ensureBootstrapTar(Context ctx, boolean forceDownload, InstallListener listener) throws IOException {
        ensureSupportedRuntimeAbi(ctx);
        File dest = cachedBootstrapTar(ctx);
        if (!forceDownload && PosixFs.isValidGzipFile(dest)) return dest;
        if (!forceDownload && dest.exists()) dest.delete();
        String abi = runtimeAbiStatus(ctx).effectiveAbi;
        String url = MirrorLogic.bootstrapDownloadUrl(PrefsStore.activeMirror(ctx), abi);
        if (url == null) throw new IOException(unsupportedAbiMessage(ctx));
        imagesDir(ctx).mkdirs();
        File part = new File(imagesDir(ctx), dest.getName() + ".part");
        Proxy proxy = HttpClient.parseProxy(PrefsStore.getProxy(ctx));
        listener.onStage(I18n.t(S.distro_stage_dl_bootstrap, PrefsStore.mirrorLabel(ctx)), 0);
        try {
            HttpClient.downloadWithRedirects(ctx, url, part, proxy, null, (done, total) -> {
                int pct = total > 0 ? (int) ((done * 58L) / total) : 0;
                String msg = total > 0
                    ? I18n.t(S.distro_stage_dl_progress, done / 1048576.0, total / 1048576.0)
                    : I18n.t(S.distro_stage_dl_progress_unknown, done / 1048576.0);
                listener.onStage(msg, Math.min(58, pct));
            });
            if (!PosixFs.isValidGzipFile(part)) {
                throw new IOException(I18n.t(S.distro_err_invalid_gzip));
            }
            dest.delete();
            if (!part.renameTo(dest)) throw new IOException(I18n.t(S.distro_err_save_cache));
            return dest;
        } catch (IOException e) {
            part.delete();
            logDistroEvent("", "Bootstrap download failed (" + abi + "): "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            throw e;
        }
    }

    static Instance createInstance(Context ctx, String customName, String customUsername, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, false, GuestConfigLogic.BASE_PROFILE_DESKTOP, listener);
    }

    public static Instance createInstance(Context ctx, String customName, String customUsername,
                                          boolean sharedSsh, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, sharedSsh, GuestConfigLogic.BASE_PROFILE_DESKTOP, listener);
    }

    public static Instance createInstance(Context ctx, String customName, String customUsername,
                                          boolean sharedSsh, String baseProfile,
                                          InstallListener listener) throws IOException {
        ensureSupportedRuntimeAbi(ctx);
        SharedNixStore.ensureSharedNix(ctx);
        File tar = ensureBootstrapTar(ctx, false, listener);
        String name = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : "Nix";
        String user = GuestConfigLogic.sanitizeUsername(customUsername);
        String id = InstanceStore.uniqueId(ctx, name);
        File rootfs = new File(InstanceStore.instancesRoot(ctx), id);
        if (rootfs.exists()) PosixFs.deleteRecursive(rootfs);
        rootfs.mkdirs();

        Instance inst = new Instance();
        inst.id = id;
        inst.name = name;
        inst.distroId = ID_NIX;
        inst.imageId = ID_NIX;
        inst.rootfsPath = rootfs.getAbsolutePath();
        inst.shell = "/bin/bash";
        inst.username = user;
        inst.fakeRoot = user.isEmpty();
        inst.sharedSsh = sharedSsh;
        inst.baseProfile = GuestConfigLogic.normalizeBaseProfile(baseProfile);

        try {
            extractInto(ctx, tar, inst, listener);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst.id, "Instance bootstrap/extract failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            SharedNixStore.removeInstanceNixRoots(ctx, inst.id);
            PosixFs.deleteRecursive(rootfs);
            throw e;
        }
        if (!inst.username.isEmpty() && !FlakeAssetSync.syncGuestUser(rootfs, inst.username, inst.shell, false)) {
            android.util.Log.w("Oronix.Distro", "Username conflicts with system account, falling back to root: " + inst.username);
            inst.username = "";
            inst.fakeRoot = true;
        }
        InstanceStore.upsert(ctx, inst);
        try {
            installRuntimeBase(ctx, inst, listener);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst.id, "Runtime base install failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            throw new IOException(I18n.t(S.distro_err_runtime_after_create, e.getMessage()), e);
        }
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro",
            "Instance created (abi=" + runtimeAbiStatus(ctx).effectiveAbi
                + ", base=" + inst.effectiveBaseProfile() + ")");
        listener.onStage(I18n.t(S.distro_stage_create_done), 100);
        return inst;
    }

    public static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        ensureSupportedRuntimeAbi(ctx);
        SharedNixStore.ensureSharedNix(ctx);
        File tar = ensureBootstrapTar(ctx, false, listener);
        try {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    SharedNixStore.ensureSharedNix(ctx);
                    File rootfs = inst.rootfsDir();
                    listener.onStage(I18n.t(S.distro_stage_clean_old), 60);
                    SharedNixStore.removeInstanceNixRoots(ctx, inst.id);
                    PosixFs.deleteRecursive(rootfs);
                    rootfs.mkdirs();
                    extractInto(ctx, tar, inst, listener);
                    inst.cachedAppCount = -1;
                    inst.cachedSizeBytes = -1;
                    InstanceStore.upsert(ctx, inst);
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            installRuntimeBase(ctx, inst, listener);
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro", "Instance reset complete");
            listener.onStage(I18n.t(S.distro_stage_reset_done), 100);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst != null ? inst.id : "", "Instance reset failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            throw e;
        }
    }

    private static void extractInto(Context ctx, File tar, Instance inst, InstallListener listener) throws IOException {
        File rootfs = inst.rootfsDir();
        listener.onStage(I18n.t(S.distro_stage_extracting_name, inst.name), 62);
        TarGzExtractor.extract(tar, rootfs, (done, total, files) -> {
            int pct = total > 0 ? 62 + (int) ((done * 28L) / total) : 76;
            listener.onStage(I18n.t(S.distro_stage_extracting_files, files), Math.min(90, pct));
        });
        try { Os.chmod(rootfs.getPath(), 0755); } catch (Throwable ignored) {}

        listener.onStage(I18n.t(S.distro_stage_write_config), 91);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        new File(rootfs, "nix").mkdirs();

        /* Configure Alpine apk repositories once for the frozen Stage-0 bootstrap. */
        File repo = new File(rootfs, "etc/apk/repositories");
        if (repo.getParentFile() != null) repo.getParentFile().mkdirs();
        String base = MirrorLogic.alpineBase(PrefsStore.effectiveMirror(ctx, inst));
        PosixFs.writeTextIfChanged(repo, base + "/v3.21/main\n" + base + "/v3.21/community\n");

        inst.shell = InstanceStore.detectShell(rootfs, "/bin/sh");
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);

        listener.onStage(I18n.t(S.distro_stage_install_nix_boot), 94);
        runStageCmd(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache nix ca-certificates bash git coreutils xz tar brotli openssh-client-default && update-ca-certificates",
            null, listener, 94);
        inst.shell = InstanceStore.detectShell(rootfs, "/bin/bash");
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
    }

    private static GuestCommandRunner.CmdResult runStageCmd(Context ctx, File rootfs, String proxy, String cmd,
                                                            HttpClient.CancelToken cancel,
                                                            InstallListener listener, int pct) throws IOException {
        Consumer<String> onLine = listener != null ? (line -> listener.onStage(line, pct)) : null;
        return GuestCommandRunner.runGuestCmdChecked(ctx, rootfs, proxy, cmd, cancel, onLine);
    }
}
