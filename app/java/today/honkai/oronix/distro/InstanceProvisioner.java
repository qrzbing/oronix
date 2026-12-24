package today.honkai.oronix.distro;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.TarGzExtractor;
import today.honkai.oronix.gpu.TurnipLogic;

/**
 * Instance lifecycle provisioning: ABI checks, bootstrap tarball cache, shared {@code ~/.ssh}
 * mountpoints, instance creation, reinstall, runtime base installation, and opengl-driver provisioning.
 */
public final class InstanceProvisioner {
    static final String ID_NIX = "nix";

    static final String OPENGL_DRIVER_LINK = "/run/opengl-driver";
    static final String OPENGL_DRIVER_STATE = "/root/.local/state/oronix/opengl-driver";
    public static final String RUNTIME_STATE = "/root/.local/state/oronix/runtime";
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

    public interface InstallListener {
        void onStage(String text, int percent);
    }

    private InstanceProvisioner() {}

    public static String deviceAbi() {
        for (String abi : Build.SUPPORTED_64_BIT_ABIS) {
            if ("arm64-v8a".equals(abi) || "x86_64".equals(abi)) return abi;
        }
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown";
    }

    public static boolean isSupportedAbi() {
        String abi = deviceAbi();
        return "arm64-v8a".equals(abi) || "x86_64".equals(abi);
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

    public static void installRuntimeBase(Context ctx, Instance inst, InstallListener listener) throws IOException {
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (!new File(inst.rootfsDir(), "usr/bin/brotli").exists()) {
                    if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_brotli), 95);
                    ensureBrotli(ctx, inst);
                }
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_runtime), 96);
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    MirrorLogic.buildRuntimeInstallCmd(SharedNixStore.safeNixId(inst.id)), null, listener, 96);
                File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
                String appliedSha = PosixFs.fileSha256(new File(flakeDir, "flake.nix"));
                if (!appliedSha.isEmpty()) {
                    PosixFs.writeTextIfChanged(new File(flakeDir, FlakeAssetSync.FLAKE_APPLIED_MARKER), appliedSha + "\n");
                }
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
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
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_flake_build, openglDriverAttr), 25);
                String cmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
                    SharedNixStore.safeNixId(inst.id), NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, openglDriverAttr);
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

    /** Resets an instance's $GC/opengl-driver back to stock path:/etc/oronix/flake#opengl-driver (Mesa). */
    public static void resetGuestTurnipToMesa(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                       InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.ensureSharedNix(ctx);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_reset_mesa), 35);
                String cmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd(SharedNixStore.safeNixId(inst.id));
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 70);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    public static File ensureBootstrapTar(Context ctx, boolean forceDownload, InstallListener listener) throws IOException {
        File dest = cachedBootstrapTar(ctx);
        if (!forceDownload && PosixFs.isValidGzipFile(dest)) return dest;
        if (!forceDownload && dest.exists()) dest.delete();
        String url = MirrorLogic.bootstrapDownloadUrl(PrefsStore.activeMirror(ctx), deviceAbi());
        if (url == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, deviceAbi()));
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
            throw e;
        }
    }

    static Instance createInstance(Context ctx, String customName, String customUsername, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, false, listener);
    }

    public static Instance createInstance(Context ctx, String customName, String customUsername,
                                   boolean sharedSsh, InstallListener listener) throws IOException {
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

        try {
            extractInto(ctx, tar, inst, listener);
        } catch (IOException e) {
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
            throw new IOException(I18n.t(S.distro_err_runtime_after_create, e.getMessage()), e);
        }
        listener.onStage(I18n.t(S.distro_stage_create_done), 100);
        return inst;
    }

    public static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                SharedNixStore.ensureSharedNix(ctx);
                File tar = ensureBootstrapTar(ctx, false, listener);
                File rootfs = inst.rootfsDir();
                listener.onStage(I18n.t(S.distro_stage_clean_old), 60);
                SharedNixStore.removeInstanceNixRoots(ctx, inst.id);
                PosixFs.deleteRecursive(rootfs);
                rootfs.mkdirs();
                extractInto(ctx, tar, inst, listener);
                inst.cachedAppCount = -1;
                inst.cachedSizeBytes = -1;
                InstanceStore.upsert(ctx, inst);
                installRuntimeBase(ctx, inst, listener);
                listener.onStage(I18n.t(S.distro_stage_reset_done), 100);
            } finally {
                SharedNixStore.exitNixLock();
            }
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
