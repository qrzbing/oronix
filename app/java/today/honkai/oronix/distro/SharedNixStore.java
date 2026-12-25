package today.honkai.oronix.distro;

import android.content.Context;
import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestCommandRunner;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.platform.ReliabilityLogic;

/**
 * Shared {@code /nix} store directory setup, global lock/busy tracking, GC root pinning/unpinning,
 * instance {@code /nix} link sync, and garbage collection / empty-store wipe orchestration.
 */
public final class SharedNixStore {
    public static final Object NIX_LOCK = new Object();

    private static final AtomicInteger NIX_LOCK_DEPTH = new AtomicInteger();
    private static volatile long cachedSharedNixSizeBytes = -1L;

    private SharedNixStore() {}

    public static class GcResult {
        public final int deletedPaths;
        public final long freedBytes;
        final String rawOutput;

        public GcResult(int deletedPaths, long freedBytes, String rawOutput) {
            this.deletedPaths = deletedPaths;
            this.freedBytes = freedBytes;
            this.rawOutput = rawOutput != null ? rawOutput : "";
        }
    }

    public static File sharedNixDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "nix");
        GuestPathResolver.setSharedNixDir(dir);
        return dir;
    }

    static boolean usesSharedNix(File rootfs) {
        return rootfs == null || !new File(rootfs, "nix/var/nix/db").isDirectory();
    }

    public static String safeNixId(String id) {
        String s = InstanceStore.sanitizeId(id);
        return s.isEmpty() ? Integer.toHexString(id != null ? id.hashCode() : 0) : s;
    }

    public static void enterNixLock() {
        NIX_LOCK_DEPTH.incrementAndGet();
    }

    public static void exitNixLock() {
        int cur;
        do {
            cur = NIX_LOCK_DEPTH.get();
        } while (cur > 0 && !NIX_LOCK_DEPTH.compareAndSet(cur, cur - 1));
    }

    public static boolean isNixBusy() {
        return NIX_LOCK_DEPTH.get() > 0;
    }

    public static long getCachedSharedNixSize() {
        return cachedSharedNixSizeBytes;
    }

    public static void setCachedSharedNixSize(long bytes) {
        cachedSharedNixSizeBytes = bytes;
    }

    static void clearCachedSharedNixSize() {
        cachedSharedNixSizeBytes = -1L;
    }

    public static void ensureSharedNix(Context ctx) {
        Context app = ctx.getApplicationContext();
        File shared = sharedNixDir(app);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (!new File(shared, "var/nix/db").isDirectory()) {
                    File legacy = findLegacyPrivateNix(app);
                    if (legacy != null) {
                        try {
                            if (shared.exists() && PosixFs.isDirEmpty(shared)) shared.delete();
                            if (!shared.exists()) {
                                Os.rename(legacy.getPath(), shared.getPath());
                                legacy.mkdirs();
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                new File(shared, "store").mkdirs();
                new File(shared, "var/nix/profiles/oronix").mkdirs();
                new File(shared, "var/nix/gcroots/oronix").mkdirs();
            } finally {
                exitNixLock();
            }
        }
    }

    private static File findLegacyPrivateNix(Context app) {
        File legacy = new File(app.getFilesDir(), "distros/nix/nix");
        if (new File(legacy, "var/nix/db").isDirectory()) return legacy;
        File[] children = InstanceStore.instancesRoot(app).listFiles();
        if (children != null) {
            for (File dir : children) {
                File cand = new File(dir, "nix");
                if (new File(cand, "var/nix/db").isDirectory()) return cand;
            }
        }
        return null;
    }

    public static String sharedNixBindSpec(Context ctx, File rootfs) {
        if (!usesSharedNix(rootfs)) return null;
        File shared = sharedNixDir(ctx);
        if (rootfs != null) new File(rootfs, "nix").mkdirs();
        return shared.getAbsolutePath() + ":/nix";
    }

    public static String[] withSharedNixBind(Context ctx, File rootfs, String[] base) {
        String nixBind = sharedNixBindSpec(ctx, rootfs);
        return GuestConfigLogic.mergeBinds(
            nixBind != null ? Collections.singletonList(nixBind) : null, base);
    }

    public static void syncInstanceNixLinks(Context ctx, Instance inst) {
        GuestFsSync.syncInstanceNixLinks(ctx, inst);
    }

    public static void pinSharedGcRoot(Context ctx, String name, String storePath) {
        if (name == null || name.isEmpty() || !NixCommonLogic.isValidStorePath(storePath)) return;
        File shared = sharedNixDir(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                PosixFs.replaceSymlink(new File(shared, "var/nix/gcroots/oronix/" + name), storePath);
            } finally {
                exitNixLock();
            }
        }
    }

    /** Returns the validated {@code /nix/store/...} path of a shared GC root, or {@code ""} if absent/invalid. */
    public static String readSharedGcRoot(Context ctx, String name) {
        if (ctx == null || name == null || name.isEmpty()
                || name.indexOf('/') >= 0 || ".".equals(name) || "..".equals(name)) {
            return "";
        }
        File link = new File(sharedNixDir(ctx), "var/nix/gcroots/oronix/" + name);
        String target = PosixFs.readlinkOrNull(link);
        return NixCommonLogic.isValidStorePath(target) ? target : "";
    }

    public static void unpinSharedGcRoot(Context ctx, String name) {
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0) return;
        File shared = sharedNixDir(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                new File(shared, "var/nix/gcroots/oronix/" + name).delete();
            } finally {
                exitNixLock();
            }
        }
    }

    public static void removeInstanceNixRoots(Context ctx, String instId) {
        if (instId == null || instId.isEmpty()) return;
        File shared = sharedNixDir(ctx);
        String safeId = safeNixId(instId);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                PosixFs.deleteRecursive(new File(shared, "var/nix/profiles/oronix/" + safeId));
                PosixFs.deleteRecursive(new File(shared, "var/nix/gcroots/oronix/" + safeId));
            } finally {
                exitNixLock();
            }
        }
    }

    static boolean hasRuntimeGcRoot(Context ctx, String instanceId) {
        File f = new File(sharedNixDir(ctx), "var/nix/gcroots/oronix/" + safeNixId(instanceId) + "/runtime");
        return PosixFs.isSymlink(f) || f.exists();
    }

    public static long sharedNixSizeBytes(Context ctx) {
        return PosixFs.dirSizeNoFollow(sharedNixDir(ctx));
    }

    static void collectGarbage(Context ctx, InstanceProvisioner.InstallListener listener) throws IOException {
        collectGarbageWithResult(ctx, null, listener);
    }

    public static GcResult collectGarbageWithResult(Context ctx, HttpClient.CancelToken cancel,
                                             InstanceProvisioner.InstallListener listener) throws IOException {
        if (cancel != null) cancel.check();
        List<Instance> all = InstanceStore.list(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (cancel != null) cancel.check();
                ensureSharedNix(ctx);
                Instance runner = null;
                for (Instance i : all) {
                    syncInstanceNixLinks(ctx, i);
                    File rf = i.rootfsDir();
                    if (runner == null && usesSharedNix(rf) && new File(rf, "usr/bin/nix").exists()) {
                        runner = i;
                    }
                }
                if (runner == null) throw new IOException(I18n.t(S.distro_err_gc_no_instance));
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_gc_running), 50);
                Consumer<String> onLine = listener != null ? (line -> listener.onStage(line, 50)) : null;
                GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdChecked(
                    ctx, runner.rootfsDir(), "", "nix-collect-garbage -d", cancel, onLine);
                clearCachedSharedNixSize();
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_gc_done), 100);
                ReliabilityLogic.NixGcSummary sum = ReliabilityLogic.parseNixGcSummary(r.output);
                return new GcResult(sum.parsed ? sum.deletedPaths : 0,
                    sum.parsed ? sum.freedBytes : -1L, r.output);
            } finally {
                exitNixLock();
            }
        }
    }

    public static boolean hasSharedNixStoreEntries(Context ctx) {
        if (ctx == null) return false;
        File store = new File(sharedNixDir(ctx), "store");
        if (!store.isDirectory()) return false;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(store.toPath())) {
            return ds.iterator().hasNext();
        } catch (Throwable ignored) {
            String[] names = store.list();
            return names != null && names.length > 0;
        }
    }

    public static boolean wipeSharedNixStore(Context ctx) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (!InstanceStore.list(app).isEmpty()) return false;
                File shared = sharedNixDir(app);
                PosixFs.deleteRecursive(new File(shared, "store"));
                PosixFs.deleteRecursive(new File(shared, "var"));
                new File(shared, "store").mkdirs();
                new File(shared, "var/nix/profiles/oronix").mkdirs();
                new File(shared, "var/nix/gcroots/oronix").mkdirs();
                clearCachedSharedNixSize();
                return true;
            } finally {
                exitNixLock();
            }
        }
    }
}
