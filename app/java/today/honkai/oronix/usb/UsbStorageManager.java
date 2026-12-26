package today.honkai.oronix.usb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.SystemSettingsIntents;

/**
 * Host hot-plug removable USB storage manager ({@code /mnt/usb}).
 *
 * Queries mounted removable volumes via {@link StorageManager#getStorageVolumes()}, projects
 * guest-absolute symlinks ({@code /mnt/.android-storage/<UUID>}) atomically into each registered
 * instance's private {@code usb-storage/<runtimeId>} directory, and reacts live to Android media
 * broadcasts and {@link UsbBridgeClient} attach/detach events without restarting running instances.
 *
 * Zero-cost when inactive: allocates 0 threads and registers 0 receivers unless at least one
 * running instance or UI listener is registered. Strict leaf locking: {@code LOCK} is never held
 * across {@link StorageManager}, {@link Context#registerReceiver}, filesystem I/O, or callbacks.
 */
public final class UsbStorageManager {
    private static final String LOG_SOURCE = "UsbStorage";
    private static final int DIR_MODE = 0700;
    private static final long ATTACH_RESCAN_FIRST_MS = 600L;
    private static final long ATTACH_RESCAN_SECOND_MS = 1_800L;
    private static final long MEDIA_FOLLOWUP_MS = 500L;

    public interface Listener {
        void onUsbStorageUpdated();
    }

    private static final class InstanceTarget {
        final String instId;
        final File storageDir;
        final Object dirLock = new Object();
        volatile boolean closed = false;
        volatile boolean disconnected = false;

        InstanceTarget(String instId, File storageDir) {
            this.instId = instId;
            this.storageDir = storageDir;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static final Map<String, InstanceTarget> instances = new LinkedHashMap<>();
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private static Context appCtx;
    private static boolean active = false;
    private static ScheduledThreadPoolExecutor syncExec;
    private static ScheduledFuture<?> pendingAttachFirst;
    private static ScheduledFuture<?> pendingAttachSecond;
    private static ScheduledFuture<?> pendingMediaFollowup;
    private static List<UsbStorageLogic.PlannedLink> cachedLinks = Collections.emptyList();

    /* Accessed exclusively on MAIN thread. */
    private static boolean receiverRegistered = false;
    private static boolean usbListenerRegistered = false;
    private static Context registeredCtx;
    private static Object storageVolumeCallback;
    private static Context storageVolumeCbCtx;

    private static final BroadcastReceiver MEDIA_RECEIVER = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_MEDIA_MOUNTED.equals(action)
                    || Intent.ACTION_MEDIA_UNMOUNTED.equals(action)
                    || Intent.ACTION_MEDIA_EJECT.equals(action)
                    || Intent.ACTION_MEDIA_REMOVED.equals(action)
                    || Intent.ACTION_MEDIA_BAD_REMOVAL.equals(action)) {
                scheduleImmediateAndFollowup();
            }
        }
    };

    private static final UsbBridgeClient.Listener USB_CLIENT_LISTENER = reasonCode -> {
        if (reasonCode == UsbBridgeLogic.REASON_ATTACHED
                || reasonCode == UsbBridgeLogic.REASON_DETACHED) {
            scheduleDebouncedAttachScans();
        } else if (reasonCode == UsbBridgeLogic.REASON_REFRESH) {
            scheduleScan(0L, false);
        }
    };

    private UsbStorageManager() {}

    /**
     * Checks whether Oronix holds storage permission required to traverse {@code /storage/<UUID>}:
     * API 30+ {@code MANAGE_EXTERNAL_STORAGE}, API 29 {@code READ/WRITE_EXTERNAL_STORAGE}.
     */
    public static boolean hasStoragePermission(Context ctx) {
        return ctx != null && SystemSettingsIntents.hasAllFilesAccess(ctx);
    }

    /**
     * Queries currently mounted removable non-primary volumes via Android {@link StorageManager}
     * and returns the validated, deduplicated symlink plan. Safe to call off the UI thread.
     */
    public static List<UsbStorageLogic.PlannedLink> queryMountedVolumes(Context ctx) {
        if (ctx == null) return Collections.emptyList();
        Context app = ctx.getApplicationContext();
        try {
            StorageManager sm = (StorageManager) app.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) return Collections.emptyList();
            List<StorageVolume> volumes = sm.getStorageVolumes();
            if (volumes == null || volumes.isEmpty()) return Collections.emptyList();

            List<UsbStorageLogic.VolumeRecord> records = new ArrayList<>(volumes.size());
            for (StorageVolume vol : volumes) {
                if (vol == null) continue;
                boolean removable = vol.isRemovable();
                boolean primary = vol.isPrimary();
                boolean emulated = vol.isEmulated();
                String state = vol.getState();
                boolean mounted = Environment.MEDIA_MOUNTED.equals(state)
                    || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state);
                if (!removable || primary || emulated || !mounted) continue;

                String uuid;
                String hostPath;
                if (Build.VERSION.SDK_INT >= 30) {
                    File dir = vol.getDirectory();
                    if (dir == null) continue;
                    hostPath = dir.getPath();
                    uuid = UsbStorageLogic.resolveVolumeUuid(vol.getUuid(), hostPath);
                } else {
                    uuid = vol.getUuid();
                    if (!UsbStorageLogic.isValidVolumeUuid(uuid)) continue;
                    hostPath = UsbStorageLogic.HOST_STORAGE_ROOT + "/" + uuid;
                    if (!new File(hostPath).isDirectory()) continue;
                }

                String label = "";
                try {
                    String desc = vol.getDescription(app);
                    if (desc != null) label = desc;
                } catch (Throwable ignored) {}

                records.add(new UsbStorageLogic.VolumeRecord(
                    uuid, label, hostPath, removable, primary, mounted));
            }
            return UsbStorageLogic.planLinks(records);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    /** Returns the latest cached planned volume list without blocking on StorageManager/I/O. */
    public static List<UsbStorageLogic.PlannedLink> getCachedVolumes() {
        synchronized (LOCK) {
            return cachedLinks;
        }
    }

    /** Returns how many running instances currently have a registered {@code /mnt/usb} projection. */
    public static int registeredInstanceCount() {
        synchronized (LOCK) {
            int count = 0;
            for (InstanceTarget t : instances.values()) {
                if (t != null && !t.closed) count++;
            }
            return count;
        }
    }

    /**
     * Prepares {@code storageDir} ({@code 0700}), runs an immediate synchronous initial symlink
     * sync, and registers {@code instId} for live hot-plug updates.
     */
    public static boolean registerInstance(Context ctx, String instId, File storageDir) {
        if (ctx == null || instId == null || instId.isEmpty() || storageDir == null) {
            return false;
        }
        Context app = ctx.getApplicationContext();

        InstanceTarget prior;
        synchronized (LOCK) {
            prior = instances.remove(instId);
        }
        if (prior != null) {
            teardownTarget(prior);
        }

        if (!PosixFs.ensurePrivateDirNoFollow(storageDir, DIR_MODE)) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to prepare usb-storage directory");
            return false;
        }

        List<UsbStorageLogic.PlannedLink> initial = queryMountedVolumes(app);
        InstanceTarget target = new InstanceTarget(instId, storageDir);
        synchronized (target.dirLock) {
            syncDirectory(storageDir, initial);
        }

        InstanceTarget replaced;
        synchronized (LOCK) {
            appCtx = app;
            replaced = instances.put(instId, target);
            cachedLinks = initial;
            ensureExecutorLocked();
            active = true;
        }
        if (replaced != null) {
            if (replaced.storageDir.equals(target.storageDir)) {
                replaced.closed = true;
                synchronized (replaced.dirLock) {
                    /* Drain any in-flight sync on replaced without wiping target's symlinks. */
                }
                synchronized (target.dirLock) {
                    if (!target.closed) {
                        syncDirectory(target.storageDir, initial);
                    }
                }
            } else {
                teardownTarget(replaced);
            }
        }
        MAIN.post(UsbStorageManager::syncActivationOnMain);
        return true;
    }

    /** Unregisters {@code instId}, removes managed symlinks, and stops background resources if idle. */
    public static void unregisterInstance(String instId) {
        if (instId == null || instId.isEmpty()) return;
        InstanceTarget target;
        ScheduledThreadPoolExecutor execToStop;
        synchronized (LOCK) {
            target = instances.remove(instId);
            execToStop = maybeDeactivateLocked();
        }
        if (target != null) {
            teardownTarget(target);
        }
        if (execToStop != null) {
            execToStop.shutdownNow();
            MAIN.post(UsbStorageManager::syncActivationOnMain);
        }
    }

    /** Subscribes a UI listener and activates live media/USB monitoring until removed. */
    public static void addListener(Context ctx, Listener listener) {
        if (listener == null) return;
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        synchronized (LOCK) {
            if (app != null) appCtx = app;
            listeners.addIfAbsent(listener);
            ensureExecutorLocked();
            active = true;
        }
        MAIN.post(UsbStorageManager::syncActivationOnMain);
        scheduleScan(0L, true);
    }

    /** Unsubscribes a UI listener and tears down receiver/executor if no instances or listeners remain. */
    public static void removeListener(Listener listener) {
        if (listener == null) return;
        ScheduledThreadPoolExecutor execToStop;
        synchronized (LOCK) {
            listeners.remove(listener);
            execToStop = maybeDeactivateLocked();
        }
        if (execToStop != null) {
            execToStop.shutdownNow();
            MAIN.post(UsbStorageManager::syncActivationOnMain);
        }
    }

    /** Schedules an immediate off-UI-thread volume re-scan if active (zero-cost no-op when idle). */
    public static void refreshAsync(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            synchronized (LOCK) {
                appCtx = app;
            }
        }
        scheduleScan(0L, true);
    }

    /**
     * Immediately disconnects all active {@code /mnt/usb} instance projections: cancels pending
     * media/attach rescans, marks active targets disconnected so stray media broadcasts cannot
     * re-populate symlinks, and unlinks every managed {@code /mnt/usb/*} symlink immediately.
     */
    public static void disconnectAllSessions() {
        List<InstanceTarget> targets;
        synchronized (LOCK) {
            cancelFuture(pendingAttachFirst);
            cancelFuture(pendingAttachSecond);
            cancelFuture(pendingMediaFollowup);
            pendingAttachFirst = null;
            pendingAttachSecond = null;
            pendingMediaFollowup = null;
            cachedLinks = Collections.emptyList();
            if (instances.isEmpty()) {
                targets = Collections.emptyList();
            } else {
                targets = new ArrayList<>(instances.values());
                for (InstanceTarget t : targets) {
                    if (t != null) t.disconnected = true;
                }
            }
        }
        for (InstanceTarget target : targets) {
            if (target == null) continue;
            synchronized (target.dirLock) {
                removeManagedSymlinks(target.storageDir);
            }
        }
        for (Listener l : listeners) {
            try {
                l.onUsbStorageUpdated();
            } catch (Throwable ignored) {}
        }
    }

    /** Re-enables previously disconnected targets when the user turns USB Bridge back ON. */
    public static void reconnectAllSessions(Context ctx) {
        boolean anyReconnected = false;
        synchronized (LOCK) {
            if (ctx != null) appCtx = ctx.getApplicationContext();
            for (InstanceTarget t : instances.values()) {
                if (t != null && !t.closed && t.disconnected) {
                    t.disconnected = false;
                    anyReconnected = true;
                }
            }
        }
        if (anyReconnected) {
            scheduleScan(0L, true);
        }
    }

    private static void ensureExecutorLocked() {
        if (syncExec == null || syncExec.isShutdown()) {
            ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "Oronix-UsbStorage");
                t.setDaemon(true);
                return t;
            });
            exec.setRemoveOnCancelPolicy(true);
            syncExec = exec;
        }
    }

    private static ScheduledThreadPoolExecutor maybeDeactivateLocked() {
        if (!instances.isEmpty() || !listeners.isEmpty()) {
            return null;
        }
        active = false;
        cachedLinks = Collections.emptyList();
        cancelFuture(pendingAttachFirst);
        cancelFuture(pendingAttachSecond);
        cancelFuture(pendingMediaFollowup);
        pendingAttachFirst = null;
        pendingAttachSecond = null;
        pendingMediaFollowup = null;
        ScheduledThreadPoolExecutor exec = syncExec;
        syncExec = null;
        return exec;
    }

    private static void cancelFuture(ScheduledFuture<?> f) {
        if (f != null) f.cancel(false);
    }

    private static void scheduleScan(long delayMs, boolean forceNotify) {
        ScheduledThreadPoolExecutor exec;
        synchronized (LOCK) {
            exec = syncExec;
            if (!active || exec == null || exec.isShutdown()) return;
            try {
                if (delayMs <= 0L) {
                    exec.execute(() -> runSyncAll(forceNotify));
                } else {
                    exec.schedule(() -> runSyncAll(forceNotify), delayMs, TimeUnit.MILLISECONDS);
                }
            } catch (RejectedExecutionException ignored) {}
        }
    }

    private static void scheduleImmediateAndFollowup() {
        synchronized (LOCK) {
            ScheduledThreadPoolExecutor exec = syncExec;
            if (!active || exec == null || exec.isShutdown()) return;
            try {
                exec.execute(() -> runSyncAll(false));
                cancelFuture(pendingMediaFollowup);
                pendingMediaFollowup = exec.schedule(
                    () -> runSyncAll(false), MEDIA_FOLLOWUP_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {}
        }
    }

    private static void scheduleDebouncedAttachScans() {
        synchronized (LOCK) {
            ScheduledThreadPoolExecutor exec = syncExec;
            if (!active || exec == null || exec.isShutdown()) return;
            try {
                cancelFuture(pendingAttachFirst);
                cancelFuture(pendingAttachSecond);
                pendingAttachFirst = exec.schedule(
                    () -> runSyncAll(false), ATTACH_RESCAN_FIRST_MS, TimeUnit.MILLISECONDS);
                pendingAttachSecond = exec.schedule(
                    () -> runSyncAll(false), ATTACH_RESCAN_SECOND_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {}
        }
    }

    private static void runSyncAll(boolean forceNotify) {
        Context ctx;
        List<InstanceTarget> targets;
        synchronized (LOCK) {
            if (!active || appCtx == null) return;
            ctx = appCtx;
            targets = instances.isEmpty()
                ? Collections.emptyList()
                : new ArrayList<>(instances.values());
        }

        List<UsbStorageLogic.PlannedLink> planned = queryMountedVolumes(ctx);
        for (InstanceTarget target : targets) {
            if (target == null || target.closed || target.disconnected) continue;
            synchronized (target.dirLock) {
                if (!target.closed && !target.disconnected) {
                    syncDirectory(target.storageDir, planned);
                }
            }
        }

        boolean changed;
        synchronized (LOCK) {
            if (!active) return;
            changed = !planned.equals(cachedLinks);
            cachedLinks = planned;
        }

        if (changed || forceNotify) {
            for (Listener l : listeners) {
                try {
                    l.onUsbStorageUpdated();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void syncActivationOnMain() {
        boolean want;
        Context ctx;
        synchronized (LOCK) {
            want = active;
            ctx = appCtx;
        }

        if (want && ctx != null) {
            if (!receiverRegistered) {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
                filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
                filter.addAction(Intent.ACTION_MEDIA_EJECT);
                filter.addAction(Intent.ACTION_MEDIA_REMOVED);
                filter.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
                filter.addDataScheme("file");
                try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        ctx.registerReceiver(MEDIA_RECEIVER, filter, Context.RECEIVER_NOT_EXPORTED);
                    } else {
                        registerReceiverLegacy(ctx, MEDIA_RECEIVER, filter);
                    }
                    receiverRegistered = true;
                    registeredCtx = ctx;
                } catch (Throwable t) {
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "registerReceiver failed: " + t.getClass().getSimpleName());
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && storageVolumeCallback == null) {
                try {
                    Object cb = Api30VolumeCallbackHelper.register(ctx);
                    if (cb != null) {
                        storageVolumeCallback = cb;
                        storageVolumeCbCtx = ctx;
                    }
                } catch (Throwable ignored) {}
            }
            if (!usbListenerRegistered) {
                usbListenerRegistered = true;
                UsbBridgeClient.getInstance().addListener(ctx, USB_CLIENT_LISTENER);
            }
        } else {
            if (receiverRegistered) {
                receiverRegistered = false;
                Context c = registeredCtx;
                registeredCtx = null;
                if (c != null) {
                    try {
                        c.unregisterReceiver(MEDIA_RECEIVER);
                    } catch (Throwable ignored) {}
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && storageVolumeCallback != null) {
                Object cb = storageVolumeCallback;
                Context c = storageVolumeCbCtx;
                storageVolumeCallback = null;
                storageVolumeCbCtx = null;
                try {
                    Api30VolumeCallbackHelper.unregister(c, cb);
                } catch (Throwable ignored) {}
            }
            if (usbListenerRegistered) {
                usbListenerRegistered = false;
                UsbBridgeClient.getInstance().removeListener(USB_CLIENT_LISTENER);
            }
        }
    }

    /** Isolated API 30+ helper so API 29 ART verification never resolves StorageVolumeCallback. */
    private static final class Api30VolumeCallbackHelper {
        private static Object register(Context ctx) {
            if (ctx == null || Build.VERSION.SDK_INT < 30) return null;
            StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) return null;
            StorageManager.StorageVolumeCallback cb = new StorageManager.StorageVolumeCallback() {
                @Override
                public void onStateChanged(StorageVolume volume) {
                    if (volume == null || volume.isPrimary() || volume.isEmulated()) return;
                    scheduleImmediateAndFollowup();
                }
            };
            sm.registerStorageVolumeCallback(Runnable::run, cb);
            return cb;
        }

        private static void unregister(Context ctx, Object cbObj) {
            if (ctx == null || Build.VERSION.SDK_INT < 30
                    || !(cbObj instanceof StorageManager.StorageVolumeCallback)) {
                return;
            }
            StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                sm.unregisterStorageVolumeCallback((StorageManager.StorageVolumeCallback) cbObj);
            }
        }
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private static void registerReceiverLegacy(Context ctx, BroadcastReceiver r, IntentFilter f) {
        ctx.registerReceiver(r, f);
    }

    private static void teardownTarget(InstanceTarget target) {
        target.closed = true;
        synchronized (target.dirLock) {
            removeManagedSymlinks(target.storageDir);
        }
    }

    private static void syncDirectory(File storageDir, List<UsbStorageLogic.PlannedLink> planned) {
        if (!PosixFs.ensurePrivateDirNoFollow(storageDir, DIR_MODE)) return;

        Map<String, String> expected = new LinkedHashMap<>();
        if (planned != null) {
            String targetPrefix = UsbStorageLogic.GUEST_STORAGE_BACKING_DIR + "/";
            for (UsbStorageLogic.PlannedLink link : planned) {
                if (link == null
                        || !UsbStorageLogic.isManagedLinkName(link.linkName)
                        || !link.symlinkTarget.startsWith(targetPrefix)
                        || !UsbStorageLogic.isValidVolumeUuid(
                            link.symlinkTarget.substring(targetPrefix.length()))) {
                    continue;
                }
                expected.put(link.linkName, link.symlinkTarget);
            }
        }

        for (Map.Entry<String, String> e : expected.entrySet()) {
            ensureSymlinkAtomic(new File(storageDir, e.getKey()), e.getValue());
        }

        File[] entries = storageDir.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            String name = entry.getName();
            if (expected.containsKey(name)) continue;
            unlinkIfSymlinkOnly(entry);
        }
    }

    /**
     * Atomically creates or replaces a symlink without ever overwriting non-symlink files or dirs.
     */
    private static void ensureSymlinkAtomic(File linkFile, String target) {
        if (target.equals(PosixFs.readlinkOrNull(linkFile))) return;
        try {
            StructStat st = Os.lstat(linkFile.getPath());
            if (!OsConstants.S_ISLNK(st.st_mode)) {
                /* Defensively refuse to overwrite real files or directories. */
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        }

        File parent = linkFile.getParentFile();
        if (parent == null) return;
        File tmp = new File(parent, "." + linkFile.getName() + ".oronix."
            + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        boolean created = false;
        try {
            Os.symlink(target, tmp.getPath());
            created = true;
            Os.rename(tmp.getPath(), linkFile.getPath());
        } catch (Throwable ignored) {
            if (created) unlinkIfSymlinkOnly(tmp);
        }
    }

    private static void removeManagedSymlinks(File storageDir) {
        if (storageDir == null || PosixFs.isSymlink(storageDir) || !storageDir.isDirectory()) return;
        File[] entries = storageDir.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            unlinkIfSymlinkOnly(entry);
        }
    }

    private static void unlinkIfSymlinkOnly(File entry) {
        if (entry == null) return;
        try {
            StructStat st = Os.lstat(entry.getPath());
            if (OsConstants.S_ISLNK(st.st_mode)) {
                Os.remove(entry.getPath());
            }
        } catch (Throwable ignored) {}
    }
}
