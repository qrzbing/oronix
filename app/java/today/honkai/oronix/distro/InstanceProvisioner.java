package today.honkai.oronix.distro;

import android.content.Context;
import android.os.Build;
import android.system.ErrnoException;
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
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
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
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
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
    private static final long MAX_GUEST_DRIVER_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_GUEST_ZIP_ENTRIES = 4096;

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
                        listener.onStage(I18n.t(S.repo_stage_fetch_flake_meta, "Era-Nova/oronix-packages"), 95);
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

    /**
     * Picks an installed shared-Nix instance to execute global Nix operations, preferring one using
     * global network settings (no per-instance mirror or proxy override), else the first Nix instance.
     */
    public static Instance pickNixRunnerInstance(Context ctx) {
        if (ctx == null) return null;
        Instance fallback = null;
        for (Instance i : InstanceStore.list(ctx)) {
            if (i == null) continue;
            File rf = i.rootfsDir();
            if (!rf.isDirectory() || !SharedNixStore.usesSharedNix(rf)
                    || !new File(rf, "usr/bin/nix").exists()) {
                continue;
            }
            boolean usesGlobalNet = (i.mirrorId == null || i.mirrorId.isEmpty())
                && (i.proxy == null || i.proxy.isEmpty());
            if (usesGlobalNet) return i;
            if (fallback == null) fallback = i;
        }
        return fallback;
    }

    private static final class ResolvedGpuFlake {
        final String storePath;
        final String effectiveFlakeRef;
        final List<String> inputStorePaths;

        ResolvedGpuFlake(String storePath, String effectiveFlakeRef, List<String> inputStorePaths) {
            this.storePath = storePath != null ? storePath : "";
            this.effectiveFlakeRef = (effectiveFlakeRef != null && !effectiveFlakeRef.isEmpty())
                ? effectiveFlakeRef : NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
            this.inputStorePaths = inputStorePaths != null
                ? Collections.unmodifiableList(new ArrayList<>(inputStorePaths))
                : Collections.emptyList();
        }
    }

    private static final class StagedGuestFile implements AutoCloseable {
        final File hostDir;
        final String guestPath;

        StagedGuestFile(File hostDir, String guestPath) {
            this.hostDir = hostDir;
            this.guestPath = guestPath;
        }

        @Override
        public void close() {
            PosixFs.deleteRecursive(hostDir);
        }
    }

    private static final class LocalGuestInspection {
        final boolean isZip;
        final List<String> zipEntries;

        LocalGuestInspection(boolean isZip, List<String> zipEntries) {
            this.isZip = isZip;
            this.zipEntries = zipEntries != null ? zipEntries : Collections.emptyList();
        }
    }

    private static boolean isElfMagic(byte[] b, int len) {
        return b != null && len >= 4 && b[0] == 0x7f && b[1] == 'E' && b[2] == 'L' && b[3] == 'F';
    }

    private static boolean isSafeStagedFileName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128
                || ".".equals(name) || "..".equals(name) || name.startsWith("-")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '+' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean hasMkGuestGpuDriver(Context ctx, String storePath) {
        if (!GithubFlakeFetcher.isValidFlakeStoreDir(ctx, storePath, true)) return false;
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
            File libDir = new File(dir, "lib");
            if (PosixFs.isSymlink(libDir) || !libDir.isDirectory()) return false;
            if (!libDir.getCanonicalPath().startsWith(dirPrefix)) return false;
            File mk = new File(libDir, "mk-guest-gpu-driver.nix");
            if (PosixFs.isSymlink(mk) || !mk.isFile()) return false;
            return mk.getCanonicalPath().startsWith(dirPrefix);
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Resolves {@code github:qrzbing/oronix-packages} into shared {@code /nix/store} (pinning
     * {@code gpu-oronix-packages}) and prefetches locked {@code github:} inputs OUTSIDE {@code NIX_LOCK}.
     * When {@code requireMkGuestGpuDriver} is true, guarantees a concrete store path containing
     * {@code lib/mk-guest-gpu-driver.nix}.
     */
    private static ResolvedGpuFlake resolveGpuOronixPackagesFlake(Context ctx, Instance runner,
                                                                  boolean requireMkGuestGpuDriver,
                                                                  HttpClient.CancelToken cancel,
                                                                  InstallListener listener) throws IOException {
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);

        String storePath = "";
        String effectiveFlakeRef = NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
        List<String> inputStorePaths = Collections.emptyList();

        if (requireMkGuestGpuDriver) {
            String pinnedGpu = SharedNixStore.readSharedGcRoot(ctx, NixCommonLogic.GPU_ORONIX_PACKAGES_GCROOT_NAME);
            if (!pinnedGpu.isEmpty() && hasMkGuestGpuDriver(ctx, pinnedGpu)) {
                storePath = pinnedGpu;
                effectiveFlakeRef = "path:" + storePath;
            } else {
                String pinnedBase = SharedNixStore.readSharedGcRoot(ctx, NixCommonLogic.BASE_ORONIX_PACKAGES_GCROOT_NAME);
                if (!pinnedBase.isEmpty() && hasMkGuestGpuDriver(ctx, pinnedBase)) {
                    SharedNixStore.pinSharedGcRoot(ctx, NixCommonLogic.GPU_ORONIX_PACKAGES_GCROOT_NAME, pinnedBase);
                    storePath = pinnedBase;
                    effectiveFlakeRef = "path:" + storePath;
                }
            }
        }

        if (storePath.isEmpty()
                && GithubFlakeFetcher.shouldPreferHostMirror(ctx, runner, NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL)) {
            if (listener != null) listener.onStage(I18n.t(S.turnip_stage_connect_mirror), 10);
            Consumer<String> onMirrorStatus = listener != null ? (line -> listener.onStage(line, 15)) : null;
            GithubFlakeFetcher.FetchResult prefetched = GithubFlakeFetcher.fetchGithubFlakeToStore(
                ctx, runner, NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL,
                NixCommonLogic.GPU_ORONIX_PACKAGES_GCROOT_NAME, cancel, onMirrorStatus);
            if (prefetched != null && GithubFlakeFetcher.isValidFlakeStoreDir(ctx, prefetched.storePath, true)) {
                if (!requireMkGuestGpuDriver || hasMkGuestGpuDriver(ctx, prefetched.storePath)) {
                    storePath = prefetched.storePath;
                    String localRef = prefetched.localFlakeRef();
                    effectiveFlakeRef = !localRef.isEmpty() ? localRef : ("path:" + storePath);
                    inputStorePaths = prefetched.inputStorePaths;
                }
            }
            if (cancel != null) cancel.check();
        }

        if (storePath.isEmpty() && requireMkGuestGpuDriver) {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    SharedNixStore.ensureSharedNix(ctx);
                    FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                    if (listener != null) {
                        listener.onStage(I18n.t(S.repo_stage_fetch_flake_meta, "Era-Nova/oronix-packages"), 18);
                    }
                    String metaCmd = NixCommonLogic.buildFlakeMetadataCmd(NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL);
                    GuestCommandRunner.CmdResult r = runStageCmd(
                        ctx, runner.rootfsDir(), runner.effectiveProxy(ctx), metaCmd, cancel, listener, 18);
                    String resolved = NixCommonLogic.parseFlakeMetadataStorePath(r.output);
                    if (!hasMkGuestGpuDriver(ctx, resolved)) {
                        throw new IOException(I18n.t(S.repo_err_fetch_flake,
                            "oronix-packages missing lib/mk-guest-gpu-driver.nix"));
                    }
                    SharedNixStore.pinSharedGcRoot(ctx, NixCommonLogic.GPU_ORONIX_PACKAGES_GCROOT_NAME, resolved);
                    storePath = resolved;
                    effectiveFlakeRef = "path:" + storePath;
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
        }

        if (!storePath.isEmpty()) {
            List<NixCommonLogic.LockedGithubInput> lockedInputs =
                GithubFlakeFetcher.readLockedGithubInputs(ctx, storePath);
            if (!lockedInputs.isEmpty()) {
                List<String> allInputs = new ArrayList<>(lockedInputs.size());
                Consumer<String> onInputStatus = listener != null ? (line -> listener.onStage(line, 19)) : null;
                for (NixCommonLogic.LockedGithubInput in : lockedInputs) {
                    if (!NixCommonLogic.isValidStorePath(in.storePath)) continue;
                    allInputs.add(in.storePath);
                    if (GithubFlakeFetcher.isLocalStorePathPresent(ctx, in.storePath)) continue;
                    if (cancel != null) cancel.check();
                    String lockedUrl = in.lockedFlakeUrl();
                    if (!lockedUrl.isEmpty() && GithubFlakeFetcher.shouldPreferHostMirror(ctx, runner, lockedUrl)) {
                        GithubFlakeFetcher.fetchGithubFlakeToStore(
                            ctx, runner, lockedUrl, null, in.name, false, cancel, onInputStatus);
                    }
                }
                if (!allInputs.isEmpty()) inputStorePaths = allInputs;
            }
        }
        return new ResolvedGpuFlake(storePath, effectiveFlakeRef, inputStorePaths);
    }

    /**
     * Stages a verified host file into {@code <rootfs>/tmp/.oronix-gpu-<seq>/<fileName>} using
     * {@link PosixFs#ensureSafeSubdir} and {@code O_NOFOLLOW}. Callers must close the returned
     * handle in a try-with-resources / finally block to delete the staging directory.
     */
    private static StagedGuestFile stageFileIntoGuestTmp(File rootfs, File srcFile, String fileName,
                                                         HttpClient.CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        if (rootfs == null || !rootfs.isDirectory() || srcFile == null || !isSafeStagedFileName(fileName)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        String canonRoot = rootfs.getCanonicalPath();
        String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
        File tmpDir = new File(rootfs, "tmp");
        if (!PosixFs.ensureSafeSubdir(tmpDir, rootPrefix, 01777)) {
            throw new IOException("Unsafe guest /tmp directory");
        }
        String subName = ".oronix-gpu-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet();
        File stageDir = new File(tmpDir, subName);
        if (!PosixFs.ensureSafeSubdir(stageDir, rootPrefix, 0700)) {
            throw new IOException("Unable to create guest staging directory");
        }

        File dstFile = new File(stageDir, fileName);
        FileDescriptor inFd = null;
        FileDescriptor outFd = null;
        boolean ok = false;
        try {
            inFd = Os.open(srcFile.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            StructStat st = Os.fstat(inFd);
            if (!OsConstants.S_ISREG(st.st_mode)) {
                throw new IOException(I18n.t(S.distro_err_open_file));
            }
            if (st.st_size <= 0L) {
                throw new IOException(I18n.t(S.distro_err_file_empty));
            }
            if (st.st_size > MAX_GUEST_DRIVER_BYTES) {
                throw new IOException(I18n.t(S.distro_err_turnip_too_large));
            }
            outFd = Os.open(dstFile.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, 0600);
            byte[] buf = new byte[65536];
            long total = 0L;
            while (true) {
                if (cancel != null) cancel.check();
                int r = Os.read(inFd, buf, 0, buf.length);
                if (r <= 0) break;
                total += r;
                if (total > MAX_GUEST_DRIVER_BYTES) {
                    throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                }
                int off = 0;
                while (off < r) {
                    int w = Os.write(outFd, buf, off, r - off);
                    if (w <= 0) throw new IOException("Short write staging guest driver file");
                    off += w;
                }
            }
            if (total <= 0L) {
                throw new IOException(I18n.t(S.distro_err_file_empty));
            }
            Os.close(outFd);
            outFd = null;
            Os.close(inFd);
            inFd = null;
            ok = true;
            return new StagedGuestFile(stageDir, "/tmp/" + subName + "/" + fileName);
        } catch (HttpClient.CancelledException ce) {
            throw ce;
        } catch (IOException ioe) {
            throw ioe;
        } catch (ErrnoException e) {
            throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
        } finally {
            if (outFd != null) {
                try { Os.close(outFd); } catch (Throwable ignored) {}
            }
            if (inFd != null) {
                try { Os.close(inFd); } catch (Throwable ignored) {}
            }
            if (!ok) PosixFs.deleteRecursive(stageDir);
        }
    }

    private static LocalGuestInspection validateLocalGuestDriverFile(File file) throws IOException {
        if (file == null || !file.isFile() || PosixFs.isSymlink(file)) {
            throw new IOException(I18n.t(S.distro_err_open_file));
        }
        long len = file.length();
        if (len <= 0L) throw new IOException(I18n.t(S.distro_err_file_empty));
        if (len > MAX_GUEST_DRIVER_BYTES) throw new IOException(I18n.t(S.distro_err_turnip_too_large));

        byte[] magic = new byte[4];
        int got = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (got < 4) {
                int r = in.read(magic, got, 4 - got);
                if (r <= 0) break;
                got += r;
            }
        }
        boolean isZip = MirrorLogic.isZipHeader(magic, got);
        boolean isElf = isElfMagic(magic, got);
        if (!isZip && !isElf) {
            throw new IOException(I18n.t(S.turnip_elf_invalid));
        }
        if (!isZip) {
            return new LocalGuestInspection(false, Collections.emptyList());
        }

        List<String> entries = new ArrayList<>();
        try (ZipFile zf = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            int count = 0;
            while (en.hasMoreElements()) {
                if (++count > MAX_GUEST_ZIP_ENTRIES) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (name == null || name.isEmpty() || name.indexOf('\0') >= 0) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                String norm = name.replace('\\', '/');
                if (norm.startsWith("/") || norm.equals("..") || norm.startsWith("../")
                        || norm.endsWith("/..") || norm.contains("/../")) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
                entries.add(name);
            }
        } catch (ZipException ze) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), ze);
        }
        return new LocalGuestInspection(true, entries);
    }

    /**
     * Inspects a local Guest driver {@code .zip} or {@code .so} (size, magic, zip-slip check; zero
     * extraction and zero ELF parsing) and returns {@code "turnip"}, {@code "panvk"}, or {@code ""}.
     */
    public static String inspectLocalGuestDriverFamily(File file, String displayName) throws IOException {
        LocalGuestInspection info = validateLocalGuestDriverFile(file);
        return TurnipLogic.inferLocalGuestFamilyHint(info.zipEntries, displayName);
    }

    private static String normalizeRequiredDriverFamily(String family) throws IOException {
        String norm = family != null ? family.trim().toLowerCase(Locale.US) : "";
        if (!TurnipLogic.FAMILY_TURNIP.equals(norm) && !TurnipLogic.FAMILY_PANVK.equals(norm)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        return norm;
    }

    private static String resolveAssetSlug(String normFam, TurnipLogic.DriverAsset asset) {
        String rawSlug = asset.slug != null ? asset.slug.trim().toLowerCase(Locale.US) : "";
        if (TurnipLogic.isValidDriverToken(rawSlug)) return rawSlug;
        String v = asset.variant != null ? asset.variant.trim().toLowerCase(Locale.US) : "";
        if (TurnipLogic.FAMILY_PANVK.equals(normFam) && "panvk-universal".equals(v)) {
            return "universal";
        }
        String sanitized = TurnipLogic.sanitizeNixStoreFileName(v, "");
        return TurnipLogic.isValidDriverToken(sanitized) ? sanitized : "release";
    }

    private static String resolveAssetTag(TurnipLogic.DriverAsset asset) throws IOException {
        String rawTag = asset.tag != null ? asset.tag.trim() : "";
        if (TurnipLogic.isValidDriverToken(rawTag)) return rawTag;
        String sanitized = TurnipLogic.sanitizeNixStoreFileName(rawTag, "");
        if (TurnipLogic.isValidDriverToken(sanitized)) return sanitized;
        String shaTag = TurnipLogic.sanitizeLocalImportTag(asset.sha256);
        if (TurnipLogic.isValidDriverToken(shaTag)) return shaTag;
        throw new IOException(I18n.t(S.turnip_op_failed));
    }

    private static File downloadVerifiedGuestZip(Context ctx, String url, String sha256, long size,
                                                 String assetName, String effProxy,
                                                 HttpClient.CancelToken cancel,
                                                 InstallListener listener,
                                                 int pctStart, int pctSpan) throws IOException {
        InstallListener scaled = listener == null ? null : (text, subPct) -> {
            int clamped = Math.max(0, Math.min(100, subPct));
            listener.onStage(text, pctStart + (clamped * pctSpan) / 100);
        };
        try {
            return TurnipRepo.downloadVerifiedZip(ctx, url, sha256, size, assetName, effProxy, cancel, scaled);
        } catch (HttpClient.CancelledException ce) {
            throw ce;
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            String msg = e.getMessage();
            throw new IOException((msg != null && !msg.isEmpty()) ? msg : e.toString(), e);
        }
    }

    private static void finalizeGuestDriverInstall(Context ctx, Instance targetInstOrNull,
                                                   InstallListener listener) {
        if (targetInstOrNull == null) {
            GuestFsSync.syncAllInstalled(ctx);
        } else {
            targetInstOrNull.guestGpuMode = GuestConfigLogic.GUEST_GPU_MODE_PINNED;
            InstanceStore.upsert(ctx, targetInstOrNull);
            GuestFsSync.syncRuntimeConfig(ctx, targetInstOrNull);
        }
        if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
    }

    private static String resolveVariantReleaseSlug(String normFam, TurnipLogic.VariantRelease vr) {
        String raw = vr.slug != null ? vr.slug.trim().toLowerCase(Locale.US) : "";
        if (TurnipLogic.isValidDriverToken(raw)) return raw;
        String prefix = "opengl-driver-" + normFam + "-";
        if (vr.openglDriverAttr != null && vr.openglDriverAttr.startsWith(prefix)) {
            String fromAttr = vr.openglDriverAttr.substring(prefix.length()).trim().toLowerCase(Locale.US);
            if (TurnipLogic.isValidDriverToken(fromAttr)) return fromAttr;
        }
        return vr.guest != null ? resolveAssetSlug(normFam, vr.guest) : "release";
    }

    private static String resolveVariantReleaseTag(TurnipLogic.VariantRelease vr) throws IOException {
        String raw = vr.tag != null ? vr.tag.trim() : "";
        if (TurnipLogic.isValidDriverToken(raw)) return raw;
        String sanitized = TurnipLogic.sanitizeNixStoreFileName(raw, "");
        if (TurnipLogic.isValidDriverToken(sanitized)) return sanitized;
        if (vr.guest != null) return resolveAssetTag(vr.guest);
        throw new IOException(I18n.t(S.turnip_op_failed));
    }

    /**
     * Installs the latest Guest GPU driver variant (globally when {@code targetInstOrNull == null},
     * or pinned to a single instance). Tries the Cachix binary fast path first and automatically
     * falls back to host SHA-256 verified ZIP download (OUTSIDE {@code NIX_LOCK}) + offline Nix
     * repack via {@code nix-store --add-fixed sha256} (and {@code mkGuestGpuDriver} if CDN/tarball-ttl
     * skew causes the flake tarball to differ from {@code drivers.json}).
     */
    public static void installGuestDriverLatest(Context ctx, Instance targetInstOrNull, String family,
                                                TurnipLogic.VariantRelease vr,
                                                HttpClient.CancelToken cancel,
                                                InstallListener listener) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (!"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        if (vr == null || !TurnipLogic.isValidOpenGlDriverAttr(vr.openglDriverAttr)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        String normFam = family != null ? family.trim().toLowerCase(Locale.US) : "";
        if (!normFam.isEmpty()
                && !TurnipLogic.FAMILY_TURNIP.equals(normFam)
                && !TurnipLogic.FAMILY_PANVK.equals(normFam)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        String effFam = !normFam.isEmpty() ? normFam
            : (vr.openglDriverAttr.startsWith("opengl-driver-panvk-")
                ? TurnipLogic.FAMILY_PANVK : TurnipLogic.FAMILY_TURNIP);
        boolean isGlobal = (targetInstOrNull == null);
        Instance runner = isGlobal ? pickNixRunnerInstance(ctx) : targetInstOrNull;
        if (runner == null || !new File(runner.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, runner);

        String safeIdOrNull = isGlobal ? null : SharedNixStore.safeNixId(targetInstOrNull.id);
        ResolvedGpuFlake gpuFlake = resolveGpuOronixPackagesFlake(ctx, runner, false, cancel, listener);

        boolean needFallbackRepack = false;
        boolean flakeAttrMissing = false;
        String fallbackFlakeRef = gpuFlake.effectiveFlakeRef;
        String fallbackStorePath = gpuFlake.storePath;
        List<String> fallbackInputs = gpuFlake.inputStorePaths;

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                if (!fallbackStorePath.isEmpty()
                        && !GithubFlakeFetcher.isLocalStorePathPresent(ctx, fallbackStorePath)) {
                    fallbackFlakeRef = NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
                    fallbackStorePath = "";
                    fallbackInputs = Collections.emptyList();
                }
                Consumer<String> onPrefetchLine = listener != null ? (line -> listener.onStage(line, 20)) : null;
                boolean allInputsPresent = GithubFlakeFetcher.prefetchFlakeInputsLocked(
                    ctx, runner, fallbackInputs, cancel, onPrefetchLine);
                if (listener != null) {
                    listener.onStage(I18n.t(S.turnip_stage_flake_build, vr.openglDriverAttr), 25);
                }
                String fastCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
                    safeIdOrNull, fallbackFlakeRef, vr.openglDriverAttr, !allInputsPresent, false);
                Consumer<String> onFastLine = listener != null ? (line -> listener.onStage(line, 55)) : null;
                GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(
                    ctx, runner.rootfsDir(), runner.effectiveProxy(ctx), fastCmd, 64 * 1024, cancel, onFastLine);
                if (r.exitCode != 0) {
                    boolean repackableMiss = TurnipLogic.isCachixMissRepackable(r.output);
                    boolean attrMissing = TurnipLogic.isFlakeAttrMissing(r.output);
                    boolean canRepack = r.exitCode != 137
                        && (repackableMiss || attrMissing)
                        && vr.guest != null
                        && !vr.guest.url.isEmpty()
                        && !MirrorLogic.normalizeSha256Digest(vr.guest.sha256).isEmpty();
                    if (canRepack) {
                        needFallbackRepack = true;
                        flakeAttrMissing = attrMissing;
                        logDistroEvent(runner.id,
                            "Guest driver fast path missed (" + vr.openglDriverAttr
                                + (attrMissing ? ", attr missing in flake" : ", Cachix miss")
                                + "); falling back to host ZIP download + offline Nix repack");
                    } else {
                        String tail = r.output.length() > 768
                            ? r.output.substring(r.output.length() - 768) : r.output;
                        String msg = "command exit " + r.exitCode + ": " + tail.trim();
                        throw GuestCommandRunner.guestCommandFailed(
                            ctx, "guest", runner.rootfsDir().getName(), r, msg);
                    }
                }
            } finally {
                SharedNixStore.exitNixLock();
            }
        }

        if (needFallbackRepack) {
            if (cancel != null) cancel.check();
            File downloadedZip = downloadVerifiedGuestZip(
                ctx, vr.guest.url, vr.guest.sha256, vr.guest.size, vr.guest.name,
                runner.effectiveProxy(ctx), cancel, listener, 30, 35);
            try {
                boolean flakeRepackOk = false;
                if (!flakeAttrMissing && isSafeStagedFileName(vr.guest.name)) {
                    synchronized (SharedNixStore.NIX_LOCK) {
                        SharedNixStore.enterNixLock();
                        try {
                            if (cancel != null) cancel.check();
                            SharedNixStore.ensureSharedNix(ctx);
                            FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                            if (!fallbackStorePath.isEmpty()
                                    && !GithubFlakeFetcher.isLocalStorePathPresent(ctx, fallbackStorePath)) {
                                fallbackFlakeRef = NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL;
                                fallbackStorePath = "";
                                fallbackInputs = Collections.emptyList();
                            }
                            Consumer<String> onPrefetchLine = listener != null
                                ? (line -> listener.onStage(line, 68)) : null;
                            GithubFlakeFetcher.prefetchFlakeInputsLocked(
                                ctx, runner, fallbackInputs, cancel, onPrefetchLine);
                            try (StagedGuestFile staged = stageFileIntoGuestTmp(
                                    runner.rootfsDir(), downloadedZip, vr.guest.name, cancel)) {
                                if (listener != null) {
                                    listener.onStage(I18n.t(S.turnip_stage_flake_build, vr.openglDriverAttr), 72);
                                }
                                String repackCmd = TurnipLogic.buildAddFixedAndFlakeRepackCmd(
                                    safeIdOrNull, fallbackFlakeRef, vr.openglDriverAttr, staged.guestPath);
                                Consumer<String> onRepackLine = listener != null
                                    ? (line -> listener.onStage(line, 80)) : null;
                                GuestCommandRunner.CmdResult rr = GuestCommandRunner.runGuestCmdFull(
                                    ctx, runner.rootfsDir(), runner.effectiveProxy(ctx),
                                    repackCmd, 64 * 1024, cancel, onRepackLine);
                                if (rr.exitCode == 0) {
                                    flakeRepackOk = true;
                                } else if (rr.exitCode == 137) {
                                    String tail = rr.output.length() > 768
                                        ? rr.output.substring(rr.output.length() - 768) : rr.output;
                                    throw GuestCommandRunner.guestCommandFailed(
                                        ctx, "guest", runner.rootfsDir().getName(), rr,
                                        "command exit 137: " + tail.trim());
                                } else {
                                    logDistroEvent(runner.id,
                                        "Pure flake repack failed for " + vr.openglDriverAttr
                                            + " (exit " + rr.exitCode
                                            + "; possible drivers.json/flake CDN skew); falling back to mkGuestGpuDriver");
                                }
                            }
                        } finally {
                            SharedNixStore.exitNixLock();
                        }
                    }
                }

                if (!flakeRepackOk) {
                    if (cancel != null) cancel.check();
                    String slug = resolveVariantReleaseSlug(effFam, vr);
                    String tag = resolveVariantReleaseTag(vr);
                    String safeName = TurnipLogic.sanitizeNixStoreFileName(vr.guest.name, "guest-driver.zip");
                    if (!safeName.toLowerCase(Locale.US).endsWith(".zip")) {
                        safeName = TurnipLogic.sanitizeNixStoreFileName(safeName + ".zip", "guest-driver.zip");
                    }
                    ResolvedGpuFlake mkFlake = resolveGpuOronixPackagesFlake(ctx, runner, true, cancel, listener);

                    synchronized (SharedNixStore.NIX_LOCK) {
                        SharedNixStore.enterNixLock();
                        try {
                            if (cancel != null) cancel.check();
                            SharedNixStore.ensureSharedNix(ctx);
                            FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                            if (!hasMkGuestGpuDriver(ctx, mkFlake.storePath)) {
                                throw new IOException(I18n.t(S.repo_err_fetch_flake,
                                    "oronix-packages missing lib/mk-guest-gpu-driver.nix"));
                            }
                            Consumer<String> onPrefetchLine = listener != null
                                ? (line -> listener.onStage(line, 82)) : null;
                            GithubFlakeFetcher.prefetchFlakeInputsLocked(
                                ctx, runner, mkFlake.inputStorePaths, cancel, onPrefetchLine);
                            try (StagedGuestFile staged = stageFileIntoGuestTmp(
                                    runner.rootfsDir(), downloadedZip, safeName, cancel)) {
                                if (listener != null) {
                                    listener.onStage(I18n.t(S.turnip_stage_flake_build,
                                        effFam + "-" + slug + "-" + tag), 85);
                                }
                                String mkCmd = TurnipLogic.buildGuestLocalRepackCmd(
                                    safeIdOrNull, mkFlake.storePath, effFam, slug, tag, staged.guestPath);
                                runStageCmd(ctx, runner.rootfsDir(), runner.effectiveProxy(ctx),
                                    mkCmd, cancel, listener, 92);
                            }
                        } finally {
                            SharedNixStore.exitNixLock();
                        }
                    }
                }
            } finally {
                downloadedZip.delete();
            }
        }

        finalizeGuestDriverInstall(ctx, targetInstOrNull, listener);
    }

    /**
     * Installs a historical Guest GPU driver asset from {@code drivers.json} via SHA-256 verified
     * download (OUTSIDE {@code NIX_LOCK}) and offline Nix repack via {@code mkGuestGpuDriver}.
     */
    public static void installGuestDriverFromAsset(Context ctx, Instance targetInstOrNull, String family,
                                                   TurnipLogic.DriverAsset asset,
                                                   HttpClient.CancelToken cancel,
                                                   InstallListener listener) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (!"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        String normFam = normalizeRequiredDriverFamily(family);
        if (asset == null || asset.url.isEmpty()
                || MirrorLogic.normalizeSha256Digest(asset.sha256).isEmpty()) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        boolean isGlobal = (targetInstOrNull == null);
        Instance runner = isGlobal ? pickNixRunnerInstance(ctx) : targetInstOrNull;
        if (runner == null || !new File(runner.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        if (cancel != null) cancel.check();

        String slug = resolveAssetSlug(normFam, asset);
        String tag = resolveAssetTag(asset);
        String safeName = TurnipLogic.sanitizeNixStoreFileName(asset.name, "guest-driver.zip");
        if (!safeName.toLowerCase(Locale.US).endsWith(".zip")) {
            safeName = TurnipLogic.sanitizeNixStoreFileName(safeName + ".zip", "guest-driver.zip");
        }
        String safeIdOrNull = isGlobal ? null : SharedNixStore.safeNixId(targetInstOrNull.id);

        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, runner);

        File downloadedZip = downloadVerifiedGuestZip(
            ctx, asset.url, asset.sha256, asset.size, asset.name,
            runner.effectiveProxy(ctx), cancel, listener, 0, 45);
        try {
            if (cancel != null) cancel.check();
            ResolvedGpuFlake gpuFlake = resolveGpuOronixPackagesFlake(ctx, runner, true, cancel, listener);

            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    SharedNixStore.ensureSharedNix(ctx);
                    FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                    if (!hasMkGuestGpuDriver(ctx, gpuFlake.storePath)) {
                        throw new IOException(I18n.t(S.repo_err_fetch_flake,
                            "oronix-packages missing lib/mk-guest-gpu-driver.nix"));
                    }
                    Consumer<String> onPrefetchLine = listener != null
                        ? (line -> listener.onStage(line, 58)) : null;
                    GithubFlakeFetcher.prefetchFlakeInputsLocked(
                        ctx, runner, gpuFlake.inputStorePaths, cancel, onPrefetchLine);
                    try (StagedGuestFile staged = stageFileIntoGuestTmp(
                            runner.rootfsDir(), downloadedZip, safeName, cancel)) {
                        if (listener != null) {
                            listener.onStage(I18n.t(S.turnip_stage_flake_build,
                                normFam + "-" + slug + "-" + tag), 65);
                        }
                        String cmd = TurnipLogic.buildGuestLocalRepackCmd(
                            safeIdOrNull, gpuFlake.storePath, normFam, slug, tag, staged.guestPath);
                        runStageCmd(ctx, runner.rootfsDir(), runner.effectiveProxy(ctx),
                            cmd, cancel, listener, 82);
                    }
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
        } finally {
            downloadedZip.delete();
        }

        finalizeGuestDriverInstall(ctx, targetInstOrNull, listener);
    }

    /**
     * Imports a local Guest GPU driver {@code .zip} or {@code .so} into shared {@code /nix/store}
     * via offline {@code mkGuestGpuDriver} repack and pins it globally or to a single instance.
     */
    public static void importGuestDriverFile(Context ctx, Instance targetInstOrNull, File localFile,
                                             String displayName, String family,
                                             HttpClient.CancelToken cancel,
                                             InstallListener listener) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (!"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        String normFam = normalizeRequiredDriverFamily(family);
        LocalGuestInspection info = validateLocalGuestDriverFile(localFile);
        boolean isGlobal = (targetInstOrNull == null);
        Instance runner = isGlobal ? pickNixRunnerInstance(ctx) : targetInstOrNull;
        if (runner == null || !new File(runner.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        if (cancel != null) cancel.check();

        if (listener != null) listener.onStage(I18n.t(S.turnip_stage_sha256), 5);
        String sha = PosixFs.fileSha256(localFile);
        String tag = TurnipLogic.sanitizeLocalImportTag(sha);
        if (tag.isEmpty()) throw new IOException(I18n.t(S.turnip_err_sha256));

        String safeName = TurnipLogic.sanitizeNixStoreFileName(
            displayName, info.isZip ? "guest-driver.zip" : "libvulkan_driver.so");
        String lowSafe = safeName.toLowerCase(Locale.US);
        if (info.isZip && !lowSafe.endsWith(".zip")) {
            safeName = TurnipLogic.sanitizeNixStoreFileName(safeName + ".zip", "guest-driver.zip");
        } else if (!info.isZip && !lowSafe.endsWith(".so")) {
            safeName = TurnipLogic.sanitizeNixStoreFileName(safeName + ".so", "libvulkan_driver.so");
        }
        String safeIdOrNull = isGlobal ? null : SharedNixStore.safeNixId(targetInstOrNull.id);

        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, runner);
        ResolvedGpuFlake gpuFlake = resolveGpuOronixPackagesFlake(ctx, runner, true, cancel, listener);

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, runner);
                if (!hasMkGuestGpuDriver(ctx, gpuFlake.storePath)) {
                    throw new IOException(I18n.t(S.repo_err_fetch_flake,
                        "oronix-packages missing lib/mk-guest-gpu-driver.nix"));
                }
                Consumer<String> onPrefetchLine = listener != null
                    ? (line -> listener.onStage(line, 35)) : null;
                GithubFlakeFetcher.prefetchFlakeInputsLocked(
                    ctx, runner, gpuFlake.inputStorePaths, cancel, onPrefetchLine);
                try (StagedGuestFile staged = stageFileIntoGuestTmp(
                        runner.rootfsDir(), localFile, safeName, cancel)) {
                    if (listener != null) {
                        listener.onStage(I18n.t(S.turnip_stage_verify_save), 50);
                    }
                    String cmd = TurnipLogic.buildGuestLocalRepackCmd(
                        safeIdOrNull, gpuFlake.storePath, normFam, "local", tag, staged.guestPath);
                    runStageCmd(ctx, runner.rootfsDir(), runner.effectiveProxy(ctx),
                        cmd, cancel, listener, 75);
                }
            } finally {
                SharedNixStore.exitNixLock();
            }
        }

        finalizeGuestDriverInstall(ctx, targetInstOrNull, listener);
    }

    /** Unpins the shared Global Default Guest GPU driver and resyncs all installed instances. */
    public static void clearGlobalDefaultGuestDriver(Context ctx) {
        if (ctx == null) return;
        SharedNixStore.unpinSharedGcRoot(ctx, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME);
        GuestFsSync.syncAllInstalled(ctx);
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

        ResolvedGpuFlake gpuFlake = resolveGpuOronixPackagesFlake(ctx, inst, false, cancel, listener);
        String effectiveFlakeRef = gpuFlake.effectiveFlakeRef;
        String prefetchedStorePath = gpuFlake.storePath;
        List<String> inputStorePaths = gpuFlake.inputStorePaths;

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
            } finally {
                SharedNixStore.exitNixLock();
            }
        }

        finalizeGuestDriverInstall(ctx, inst, listener);
    }

    private static void removeInstanceOpenGlDriverGcRootLocked(Context ctx, Instance inst) {
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                File gcLink = new File(SharedNixStore.sharedNixDir(ctx),
                    "var/nix/gcroots/oronix/" + SharedNixStore.safeNixId(inst.id) + "/opengl-driver");
                PosixFs.removeIfFileOrSymlink(gcLink);
                File stateLink = new File(inst.rootfsDir(), "root/.local/state/oronix/opengl-driver");
                String cur = PosixFs.readlinkOrNull(stateLink);
                if (cur != null && cur.startsWith("/nix/store/")) {
                    PosixFs.removeIfFileOrSymlink(stateLink);
                }
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    private static void resetGuestOpenGlGcRootToMesaInternal(Context ctx, Instance inst,
                                                             HttpClient.CancelToken cancel,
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
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /**
     * Switches an instance's 3-state Guest GPU mode ({@code default}, {@code pinned}, {@code mesa}).
     * When switching to {@code default} or {@code mesa} without an existing per-instance driver,
     * this is instant (zero {@code nix build}); if a per-instance driver was pinned, resets it to
     * stock Mesa (desktop) or removes its {@code opengl-driver} GC root (cli).
     */
    public static void setInstanceGuestGpuMode(Context ctx, Instance inst, String mode,
                                               HttpClient.CancelToken cancel,
                                               InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (cancel != null) cancel.check();
        String targetMode = GuestConfigLogic.normalizeGuestGpuMode(mode, inst.effectiveBaseProfile());
        if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(targetMode)
                || GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(targetMode)) {
            inst.guestGpuPackId = "";
            if (TurnipStore.hasPerInstanceGuestDriver(ctx, inst)) {
                if (GuestConfigLogic.BASE_PROFILE_CLI.equals(inst.effectiveBaseProfile())) {
                    removeInstanceOpenGlDriverGcRootLocked(ctx, inst);
                } else {
                    resetGuestOpenGlGcRootToMesaInternal(ctx, inst, cancel, listener);
                }
            }
        }
        inst.guestGpuMode = targetMode;
        InstanceStore.upsert(ctx, inst);
        GuestFsSync.syncRuntimeConfig(ctx, inst);
        if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
    }

    static void resetGuestTurnipToMesa(Context ctx, Instance inst, InstallListener listener) throws IOException {
        resetGuestTurnipToMesa(ctx, inst, null, listener);
    }

    /** Resets an instance's $GC/opengl-driver back to stock Mesa and sets guestGpuMode to {@code mesa}. */
    public static void resetGuestTurnipToMesa(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                       InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (cancel != null) cancel.check();
        if (GuestConfigLogic.BASE_PROFILE_CLI.equals(inst.effectiveBaseProfile())) {
            removeInstanceOpenGlDriverGcRootLocked(ctx, inst);
        } else {
            resetGuestOpenGlGcRootToMesaInternal(ctx, inst, cancel, listener);
        }
        inst.guestGpuMode = GuestConfigLogic.GUEST_GPU_MODE_MESA;
        inst.guestGpuPackId = "";
        InstanceStore.upsert(ctx, inst);
        GuestFsSync.syncRuntimeConfig(ctx, inst);
        if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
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
        inst.guestGpuMode = GuestConfigLogic.normalizeGuestGpuMode("", inst.baseProfile);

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
                    if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(
                            GuestConfigLogic.normalizeExplicitGuestGpuMode(inst.guestGpuMode))) {
                        inst.guestGpuMode = GuestConfigLogic.normalizeGuestGpuMode("", inst.effectiveBaseProfile());
                    }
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
