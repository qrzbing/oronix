package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runtime base status check and synchronous/asynchronous guest configuration synchronization facade.
 */
public final class FlakeAssetSync {
    private static final ExecutorService SYNC_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixConfigSync");
        t.setDaemon(true);
        return t;
    });

    private FlakeAssetSync() {}

    /** Returns true if a Nix instance is missing its pinned {@code runtime} GC root (e.g. interrupted creation). */
    public static boolean isRuntimeBaseMissing(Context ctx, Instance inst) {
        if (inst == null) return false;
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) return false;
        return !SharedNixStore.hasRuntimeGcRoot(ctx, inst.id);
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
