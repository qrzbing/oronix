package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;

/**
 * Bundled Nix flake/lock SHA synchronization, template update status tracking,
 * and synchronous/asynchronous runtime configuration synchronization.
 */
public final class FlakeAssetSync {
    static final String FLAKE_TEMPLATE_MARKER = ".template-sha256";
    static final String FLAKE_LOCK_MARKER = ".lock-sha256";
    static final String FLAKE_APPLIED_MARKER = ".applied-flake-sha256";
    static final String FLAKE_DISMISSED_MARKER = ".dismissed-template-sha256";

    private static final ExecutorService SYNC_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixConfigSync");
        t.setDaemon(true);
        return t;
    });

    private FlakeAssetSync() {}

    /** Creates the starter local.nix template if absent; never overwrites an existing file or symlink. */
    public static void ensureDefaultLocalNix(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!new File(rootfs, "usr/bin/nix").exists()) return;
        ensureDefaultLocalNix(ctx, new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1)));
    }

    /** Creates the starter local.nix template if absent; never overwrites an existing file or symlink. */
    static void ensureDefaultLocalNix(Context ctx, File flakeDir) {
        if (ctx == null || flakeDir == null) return;
        File localFile = new File(flakeDir, "local.nix");
        if (PosixFs.existsLstat(localFile)) return;
        byte[] assetBytes = PosixFs.readAssetBytes(ctx, "nix/local.nix");
        if (assetBytes == null) return;
        try {
            flakeDir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(localFile)) { out.write(assetBytes); }
        } catch (Throwable ignored) {}
    }

    /** Installs or upgrades an untouched flake.lock while preserving any user-edited lock file. */
    static void syncBundledFlakeLock(Context ctx, File flakeDir) {
        if (ctx == null || flakeDir == null) return;
        byte[] assetBytes = PosixFs.readAssetBytes(ctx, "nix/flake.lock");
        if (assetBytes == null) return;
        String assetSha = PosixFs.sha256Hex(assetBytes);
        if (assetSha.isEmpty()) return;
        File lockFile = new File(flakeDir, "flake.lock");
        File marker = new File(flakeDir, FLAKE_LOCK_MARKER);
        try {
            if (!lockFile.exists()) {
                flakeDir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(lockFile)) { out.write(assetBytes); }
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
                return;
            }
            if (PosixFs.isSymlink(lockFile)) return;
            String curSha = PosixFs.fileSha256(lockFile);
            String markerSha = PosixFs.readTrimmed(marker);
            if (curSha.equals(assetSha)) {
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
            } else if (MirrorLogic.isKnownFlakeLockSha(curSha, markerSha)) {
                try (FileOutputStream out = new FileOutputStream(lockFile)) { out.write(assetBytes); }
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
            }
        } catch (Throwable ignored) {}
    }

    static String readAssetFlakeShaAndSync(Context ctx, File flakeDir, boolean hasRuntime) {
        byte[] assetBytes = PosixFs.readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) return "";
        String assetSha = PosixFs.sha256Hex(assetBytes);
        File flakeFile = new File(flakeDir, "flake.nix");
        File marker = new File(flakeDir, FLAKE_TEMPLATE_MARKER);
        File applied = new File(flakeDir, FLAKE_APPLIED_MARKER);
        try {
            if (!flakeFile.exists()) {
                flakeDir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
                syncBundledFlakeLock(ctx, flakeDir);
                ensureDefaultLocalNix(ctx, flakeDir);
                return assetSha;
            }
            String curSha = PosixFs.fileSha256(flakeFile);
            String markerSha = PosixFs.readTrimmed(marker);
            if (curSha.equals(assetSha)) {
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
            } else if (MirrorLogic.isKnownFlakeTemplateSha(curSha, markerSha)) {
                if (hasRuntime && !applied.exists()) PosixFs.writeTextIfChanged(applied, curSha + "\n");
                try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
                PosixFs.writeTextIfChanged(marker, assetSha + "\n");
            }
        } catch (Throwable ignored) {}
        syncBundledFlakeLock(ctx, flakeDir);
        ensureDefaultLocalNix(ctx, flakeDir);
        return assetSha;
    }

    /** Returns true if a Nix instance is missing its pinned {@code runtime} GC root (e.g. interrupted creation). */
    public static boolean isRuntimeBaseMissing(Context ctx, Instance inst) {
        if (inst == null) return false;
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) return false;
        return !SharedNixStore.hasRuntimeGcRoot(ctx, inst.id);
    }

    public static int checkFlakeTemplateStatus(Context ctx, Instance inst) {
        if (inst == null) return MirrorLogic.FLAKE_OK;
        File rootfs = inst.rootfsDir();
        if (!new File(rootfs, "usr/bin/nix").exists()) return MirrorLogic.FLAKE_OK;
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        boolean hasRuntime = SharedNixStore.hasRuntimeGcRoot(ctx, inst.id);
        String assetSha = readAssetFlakeShaAndSync(ctx, flakeDir, hasRuntime);
        String curSha = PosixFs.fileSha256(new File(flakeDir, "flake.nix"));
        String markerSha = PosixFs.readTrimmed(new File(flakeDir, FLAKE_TEMPLATE_MARKER));
        String appliedSha = PosixFs.readTrimmed(new File(flakeDir, FLAKE_APPLIED_MARKER));
        String dismissedSha = PosixFs.readTrimmed(new File(flakeDir, FLAKE_DISMISSED_MARKER));
        return MirrorLogic.classifyFlakeTemplate(curSha, assetSha, markerSha, appliedSha, dismissedSha, hasRuntime);
    }

    public static void applyBundledFlakeTemplate(Context ctx, Instance inst) throws IOException {
        byte[] assetBytes = PosixFs.readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) throw new IOException(I18n.t(S.distro_err_read_flake));
        String assetSha = PosixFs.sha256Hex(assetBytes);
        File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
        flakeDir.mkdirs();
        File flakeFile = new File(flakeDir, "flake.nix");
        File applied = new File(flakeDir, FLAKE_APPLIED_MARKER);
        if (SharedNixStore.hasRuntimeGcRoot(ctx, inst.id) && !applied.exists() && flakeFile.isFile()) {
            String curSha = PosixFs.fileSha256(flakeFile);
            if (!curSha.isEmpty()) PosixFs.writeTextIfChanged(applied, curSha + "\n");
        }
        try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
        PosixFs.writeTextIfChanged(new File(flakeDir, FLAKE_TEMPLATE_MARKER), assetSha + "\n");
        new File(flakeDir, FLAKE_DISMISSED_MARKER).delete();
        syncBundledFlakeLock(ctx, flakeDir);
        ensureDefaultLocalNix(ctx, flakeDir);
    }

    public static void dismissFlakeTemplateUpdate(Context ctx, Instance inst) {
        byte[] assetBytes = PosixFs.readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) return;
        File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
        try {
            flakeDir.mkdirs();
            PosixFs.writeTextIfChanged(new File(flakeDir, FLAKE_DISMISSED_MARKER), PosixFs.sha256Hex(assetBytes) + "\n");
        } catch (Throwable ignored) {}
    }

    public static void syncRuntimeConfig(Context ctx, Instance inst) { GuestFsSync.syncRuntimeConfig(ctx, inst); }
    public static void syncAllInstalled(Context ctx) { GuestFsSync.syncAllInstalled(ctx); }

    public static void syncRuntimeConfigAsync(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return;
        Context app = ctx.getApplicationContext();
        SYNC_EXECUTOR.execute(() -> {
            try { syncRuntimeConfig(app, inst); } catch (Throwable ignored) {}
        });
    }

    public static void syncAllInstalledAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        SYNC_EXECUTOR.execute(() -> {
            try { syncAllInstalled(app); } catch (Throwable ignored) {}
        });
    }

    static void syncGlibcLoaderLink(File rootfs) { GuestFsSync.syncGlibcLoaderLink(rootfs); }
    static void syncGlibcToolsLinks(File rootfs) { GuestFsSync.syncGlibcToolsLinks(rootfs); }
    public static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        return GuestFsSync.syncGuestUser(rootfs, username, shell, write);
    }
    static void syncPackageMirrors(Context ctx, Instance inst) { GuestFsSync.syncPackageMirrors(ctx, inst); }
    static void syncGuestTimezone(Context ctx, File rootfs) { GuestFsSync.syncGuestTimezone(ctx, rootfs); }
}
