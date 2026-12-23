package today.honkai.oronix.portal;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;

/**
 * XDG {@code org.freedesktop.portal.FileChooser} v3 handler and {@link SaveWatcher} writeback bridge.
 * Shares SAF / direct-file path mapping and staging helpers via {@link SafPathResolver}.
 */
final class PortalFileChooser {
    private static final String TAG = "Oronix";
    private static final String GUEST_PORTAL_DIR = "/run/user/0/portal";
    private static final int MAX_SAVE_WATCHERS = 16;
    private static final long SAVE_FLUSH_TIMEOUT_MS = 1500;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<Integer, ActiveRequest> PICKERS = new ConcurrentHashMap<>();
    private static final Set<String> DRAINING_PORTAL_DIRS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger PICKER_SEQ = new AtomicInteger(1);

    private static final class ActiveRequest {
        final PortalFileChooser owner;
        final int pickerId;
        final String handle;
        final String sender;
        final boolean save;
        final boolean directory;
        final String currentName;
        final int notifId;
        final AtomicBoolean resultHandled = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        volatile boolean cancelled;
        volatile PortalActivity activity;

        ActiveRequest(PortalFileChooser owner, int pickerId, String handle, String sender,
                      boolean save, boolean directory, String currentName, int notifId) {
            this.owner = owner;
            this.pickerId = pickerId;
            this.handle = handle;
            this.sender = sender;
            this.save = save;
            this.directory = directory;
            this.currentName = currentName;
            this.notifId = notifId;
        }

        void cancel(boolean emitResponse) {
            cancelled = true;
            if (!finished.compareAndSet(false, true)) return;
            PICKERS.remove(pickerId, this);
            owner.activeByHandle.remove(handle, this);
            owner.dbus.cancelNotif(notifId);
            PortalActivity act = activity;
            if (act != null) MAIN.post(act::finishSafely);
            /* Always include an empty uris array on FileChooser responses: GTK4 4.24 dereferences uris without checking NULL. */
            if (emitResponse) owner.dbus.sendResponseAsync(handle, sender, 1, Collections.emptyList());
        }

        void complete(int code, List<String> uris, PortalActivity actToFinish) {
            if (!finished.compareAndSet(false, true)) {
                if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
                return;
            }
            PICKERS.remove(pickerId, this);
            owner.activeByHandle.remove(handle, this);
            owner.dbus.cancelNotif(notifId);
            if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
            owner.dbus.sendResponseAsync(handle, sender, code, uris != null ? uris : Collections.emptyList());
        }
    }

    private static final class SaveWatcher extends FileObserver {
        private final Context ctx;
        final File dir;
        private final File target;
        private final String fileName;
        private final Uri safUri;
        private final boolean persisted;
        private final Object flushLock = new Object();
        private final Runnable flushTask;
        private volatile boolean dirty;
        private volatile boolean stopped;

        SaveWatcher(Context ctx, File dir, File target, String fileName, Uri safUri, boolean persisted) {
            super(dir, FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO);
            this.ctx = ctx;
            this.dir = dir;
            this.target = target;
            this.fileName = fileName;
            this.safUri = safUri;
            this.persisted = persisted;
            this.flushTask = () -> {
                if (stopped) return;
                Thread t = new Thread(this::flushIfDirty, "PortalSave");
                t.setDaemon(true);
                t.start();
            };
        }

        @Override
        public void onEvent(int event, String path) {
            if (stopped || path == null || !path.equals(fileName)) return;
            dirty = true;
            MAIN.removeCallbacks(flushTask);
            MAIN.postDelayed(flushTask, 250);
        }

        void flushIfDirty() {
            synchronized (flushLock) {
                if (!dirty) return;
                dirty = false;
                try {
                    int mode = Os.lstat(target.getPath()).st_mode;
                    if (!OsConstants.S_ISREG(mode) || OsConstants.S_ISLNK(mode)) return;
                    try (InputStream in = new BufferedInputStream(new FileInputStream(target), 65536);
                         OutputStream out = ctx.getContentResolver().openOutputStream(safUri, "wt")) {
                        if (out == null) return;
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Portal SaveFile sync failed for " + fileName + ": " + t.getMessage());
                }
            }
        }

        void stopWatchingOnly() {
            stopped = true;
            stopWatching();
            MAIN.removeCallbacks(flushTask);
        }

        void close(boolean finalFlush) {
            stopWatchingOnly();
            if (finalFlush) flushIfDirty();
            if (persisted) {
                try {
                    ctx.getContentResolver().releasePersistableUriPermission(
                        safUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {}
            }
        }
    }

    private final PortalDbusSession dbus;
    private final File portalDir;
    private final ConcurrentHashMap<String, ActiveRequest> activeByHandle = new ConcurrentHashMap<>();
    private final LinkedHashMap<Integer, SaveWatcher> saveWatchers = new LinkedHashMap<>();

    PortalFileChooser(PortalDbusSession dbus, File portalDir) {
        this.dbus = dbus;
        this.portalDir = portalDir;
    }

    static boolean hasActivePicker() {
        return !PICKERS.isEmpty();
    }

    static void cleanPortalDir(File portalDir) {
        File[] children = portalDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!DRAINING_PORTAL_DIRS.contains(child.getAbsolutePath())) {
                    PosixFs.deleteRecursive(child);
                }
            }
        }
        portalDir.delete();
    }

    static boolean attachPickerActivity(int reqId, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || req.finished.get() || req.cancelled) return false;
        req.activity = act;
        req.owner.dbus.cancelNotif(req.notifId);
        return !req.finished.get() && !req.cancelled;
    }

    static void onPickerResult(int reqId, int resultCode, Intent data, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || !req.resultHandled.compareAndSet(false, true)) {
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        req.owner.dbus.cancelNotif(req.notifId);
        if (req.cancelled || req.finished.get()) {
            PICKERS.remove(reqId, req);
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            req.complete(1, null, act);
            return;
        }
        Thread worker = new Thread(() -> req.owner.handlePickerResult(req, data, act), "PortalIO-" + reqId);
        worker.setDaemon(true);
        worker.start();
    }

    static void onPickerActivityFinished(int reqId) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req != null && !req.finished.get()) req.cancel(true);
    }

    void handleRequestClose(DbusCodec.Message m, String path) {
        ActiveRequest req = activeByHandle.get(path);
        if (req != null) {
            if (req.sender != null && !req.sender.equals(m.sender)) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.AccessDenied",
                    "Request belongs to another connection");
                return;
            }
            activeByHandle.remove(path, req);
            req.cancel(false);
        }
        dbus.sendReply(m, null, null);
    }

    void handleCall(DbusCodec.Message m, String member) throws IOException {
        boolean save;
        if ("OpenFile".equals(member)) save = false;
        else if ("SaveFile".equals(member)) save = true;
        else {
            dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            return;
        }
        DbusCodec.Reader r = m.bodyReader();
        r.readString(); /* parent_window */
        String title = r.readString();
        Map<String, DbusCodec.Variant> opts = r.readVarDict();
        String handle = DbusCodec.makeRequestHandle(
            m.sender, PortalDbusSession.optString(opts, "handle_token"), dbus.nextRequestSeq());
        if (activeByHandle.containsKey(handle)) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Duplicate handle_token");
            return;
        }
        /* Never return a D-Bus error here: cached portal clients deadlock/cancel if OpenFile/SaveFile fails. */
        if (!PortalBridge.isFileChooserExposed(dbus.ctx)) {
            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                "FileChooser fallback to Android SAF (client cached portal prior to projection)");
        }

        boolean directory = !save && PortalDbusSession.optBool(opts, "directory");
        String currentName = DbusCodec.sanitizeFileName(
            PortalDbusSession.optString(opts, "current_name"), "untitled");
        Intent saf;
        if (save) {
            saf = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            saf.addCategory(Intent.CATEGORY_OPENABLE);
            saf.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            saf.setType(pickSaveMime(opts, currentName));
            saf.putExtra(Intent.EXTRA_TITLE, currentName);
        } else if (directory) {
            saf = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        } else {
            saf = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            saf.addCategory(Intent.CATEGORY_OPENABLE);
            saf.setType("*/*");
            if (PortalDbusSession.optBool(opts, "multiple")) saf.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            String[] mimes = DbusCodec.extractMimeFilters(opts, PortalFileChooser::mimeFromExt);
            if (mimes != null) saf.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
        }

        int pickerId = PICKER_SEQ.getAndIncrement();
        int notifId = PortalDbusSession.nextNotifId();
        ActiveRequest req = new ActiveRequest(this, pickerId, handle, m.sender,
            save, directory, currentName, notifId);
        activeByHandle.put(handle, req);
        PICKERS.put(pickerId, req);
        dbus.sendReplyObjectPath(m, handle);

        String notifTitle = (title != null && !title.isEmpty()) ? title
            : (save ? I18n.t(S.portal_save_file)
                : (directory ? I18n.t(S.portal_select_dir) : I18n.t(S.portal_select_file)));
        MAIN.post(() -> {
            if (req.finished.get() || req.cancelled) return;
            Intent actIntent = new Intent(dbus.ctx, PortalActivity.class);
            actIntent.putExtra(PortalActivity.EXTRA_REQ_ID, pickerId);
            actIntent.putExtra(PortalActivity.EXTRA_SAF_INTENT, saf);
            Activity fg = WaylandServer.foregroundActivity();
            if (fg != null && !fg.isFinishing()) {
                try {
                    fg.startActivity(actIntent);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "PortalActivity launch failed: " + t.getMessage());
                }
            }
            actIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            dbus.postPortalNotif(notifId, notifTitle, I18n.t(S.portal_tap_file_picker), actIntent);
        });
    }

    void cancelAllPending() {
        for (ActiveRequest r : new ArrayList<>(activeByHandle.values())) {
            r.cancel(false);
        }
        activeByHandle.clear();
    }

    boolean closeSaveWatchers(boolean finalFlush) {
        List<SaveWatcher> copy;
        synchronized (saveWatchers) {
            copy = new ArrayList<>(saveWatchers.values());
            saveWatchers.clear();
        }
        if (copy.isEmpty()) return true;
        CountDownLatch latch = new CountDownLatch(copy.size());
        for (SaveWatcher sw : copy) closeWatcherAsync(sw, finalFlush, true, latch);
        try {
            return latch.await(SAVE_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void handlePickerResult(ActiveRequest req, Intent data, PortalActivity act) {
        try {
            if (req.save) {
                Uri uri = data.getData();
                if (uri == null) { req.complete(1, null, act); return; }
                String direct = SafPathResolver.resolveDirectGuestPath(
                    dbus.ctx, dbus.instanceId, uri, dbus.binds, false, true);
                if (direct != null) {
                    req.complete(0, Collections.singletonList(DbusCodec.fileUri(direct)), act);
                    return;
                }
                boolean persisted = false;
                try {
                    dbus.ctx.getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    persisted = true;
                } catch (Throwable ignored) {}
                String name = SafPathResolver.querySanitizedDisplayName(
                    dbus.ctx.getContentResolver(), uri, req.currentName);
                File dir = new File(portalDir, Integer.toString(req.pickerId));
                dir.mkdirs();
                File target = new File(dir, name);
                if (!target.exists()) target.createNewFile();
                SaveWatcher sw = new SaveWatcher(dbus.ctx, dir, target, name, uri, persisted);
                sw.startWatching();
                registerSaveWatcher(req.pickerId, sw);
                req.complete(0, Collections.singletonList(
                    DbusCodec.fileUri(GUEST_PORTAL_DIR + "/" + req.pickerId + "/" + name)), act);
                return;
            }

            if (req.directory) {
                Uri uri = data.getData();
                if (uri == null) { req.complete(1, null, act); return; }
                String direct = SafPathResolver.resolveDirectGuestPath(
                    dbus.ctx, dbus.instanceId, uri, dbus.binds, true, false);
                if (direct != null) {
                    req.complete(0, Collections.singletonList(DbusCodec.fileUri(direct)), act);
                } else {
                    MAIN.post(() -> Toast.makeText(dbus.ctx,
                        I18n.t(S.portal_need_all_files), Toast.LENGTH_LONG).show());
                    req.complete(2, null, act);
                }
                return;
            }

            List<Uri> picked = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) picked.add(u);
                }
            } else if (data.getData() != null) {
                picked.add(data.getData());
            }
            if (picked.isEmpty()) { req.complete(1, null, act); return; }

            File stageDir = new File(portalDir, Integer.toString(req.pickerId));
            List<String> fileUris = new ArrayList<>(picked.size());
            int stagedCount = 0;
            for (Uri u : picked) {
                if (req.cancelled || dbus.isClosed()) {
                    PosixFs.deleteRecursive(stageDir);
                    req.complete(1, null, act);
                    return;
                }
                String direct = SafPathResolver.resolveDirectGuestPath(
                    dbus.ctx, dbus.instanceId, u, dbus.binds, false, false);
                if (direct != null) {
                    fileUris.add(DbusCodec.fileUri(direct));
                    continue;
                }
                stageDir.mkdirs();
                String base = SafPathResolver.querySanitizedDisplayName(
                    dbus.ctx.getContentResolver(), u, "file-" + (++stagedCount));
                File dest = SafPathResolver.uniqueChild(stageDir, base);
                if (!copyFromUri(u, dest, req)) {
                    PosixFs.deleteRecursive(stageDir);
                    req.complete(req.cancelled ? 1 : 2, null, act);
                    return;
                }
                fileUris.add(DbusCodec.fileUri(GUEST_PORTAL_DIR + "/" + req.pickerId + "/" + dest.getName()));
            }
            if (stagedCount > 0) {
                AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                    "FileChooser staged " + stagedCount + " read-only SAF cop"
                        + (stagedCount == 1 ? "y" : "ies") + " (no automatic save-back)");
                MAIN.post(() -> Toast.makeText(dbus.ctx,
                    I18n.t(S.portal_readonly_copy_hint), Toast.LENGTH_LONG).show());
            }
            req.complete(0, fileUris, act);
        } catch (Throwable t) {
            Log.w(TAG, "FileChooser handling failed: " + t.getMessage());
            req.complete(2, null, act);
        }
    }

    private void registerSaveWatcher(int id, SaveWatcher sw) {
        SaveWatcher evicted = null;
        boolean dropNew = false;
        synchronized (saveWatchers) {
            if (dbus.isClosed()) {
                dropNew = true;
            } else {
                saveWatchers.put(id, sw);
                if (saveWatchers.size() > MAX_SAVE_WATCHERS) {
                    Iterator<Map.Entry<Integer, SaveWatcher>> it = saveWatchers.entrySet().iterator();
                    evicted = it.next().getValue();
                    it.remove();
                }
            }
        }
        if (dropNew) {
            closeWatcherAsync(sw, false, true, null);
        } else if (evicted != null) {
            closeWatcherAsync(evicted, true, false, null);
        }
    }

    private void closeWatcherAsync(SaveWatcher sw, boolean finalFlush, boolean removeDir,
                                   CountDownLatch latch) {
        sw.stopWatchingOnly();
        String dirKey = sw.dir.getAbsolutePath();
        DRAINING_PORTAL_DIRS.add(dirKey);
        Thread t = new Thread(() -> {
            try {
                sw.close(finalFlush);
            } finally {
                DRAINING_PORTAL_DIRS.remove(dirKey);
                if (removeDir || dbus.isClosed()) {
                    PosixFs.deleteRecursive(sw.dir);
                    portalDir.delete();
                }
                if (latch != null) latch.countDown();
            }
        }, "PortalSaveClose");
        t.setDaemon(true);
        t.start();
    }

    private boolean copyFromUri(Uri uri, File dest, ActiveRequest req) {
        try (InputStream in = dbus.ctx.getContentResolver().openInputStream(uri);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            if (in == null) return false;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (req.cancelled || dbus.isClosed()) return false;
                out.write(buf, 0, n);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "SAF copy failed: " + t.getMessage());
            return false;
        }
    }

    private static String pickSaveMime(Map<String, DbusCodec.Variant> opts, String currentName) {
        String[] mimes = DbusCodec.extractMimeFilters(opts, PortalFileChooser::mimeFromExt);
        if (mimes != null) {
            for (String mime : mimes) {
                if (mime.indexOf('*') < 0) return mime;
            }
        }
        int dot = currentName.lastIndexOf('.');
        if (dot > 0 && dot < currentName.length() - 1) {
            String mime = mimeFromExt(currentName.substring(dot + 1).toLowerCase(Locale.US));
            if (mime != null && !mime.isEmpty()) return mime;
        }
        return "application/octet-stream";
    }

    private static String mimeFromExt(String ext) {
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }
}
