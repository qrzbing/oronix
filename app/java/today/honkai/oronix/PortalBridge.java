package today.honkai.oronix;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

/**
 * Per-instance on-demand dbus-daemon launcher and minimal xdg-desktop-portal bridge.
 *
 * Owns org.freedesktop.portal.Desktop (/org/freedesktop/portal/desktop) and serves:
 * - org.freedesktop.portal.OpenURI (v1): OpenURI (http/https/mailto/tel + local file:// in instance home), SchemeSupported
 * - org.freedesktop.portal.FileChooser (v3): OpenFile (single/multi/directory), SaveFile
 * - org.freedesktop.portal.Settings (v2): Read, ReadOne, ReadAll, SettingChanged (color-scheme)
 *
 * shortcut: OpenURI handles URI schemes only (including local file:// inside instance home via
 * OronixDocumentsProvider, no OpenFile/OpenDirectory Unix FD passing); negotiate D-Bus UNIX_FD
 * passing if apps require FD-based OpenFile/OpenDirectory.
 * shortcut: SAF-staged OpenFile copies are one-way read snapshots, SaveFile syncs on
 * CLOSE_WRITE/MOVED_TO (not live FUSE), and directory=true requires a readable host bind
 * (e.g. MANAGE_EXTERNAL_STORAGE + /mnt/sdcard); replace with a FUSE document portal if needed.
 */
final class PortalBridge {
    private static final String TAG = "Oronix";
    private static final String CHANNEL_ID = "oronix_portal";

    static void refreshNotificationChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, I18n.t(S.portal_notif_channel), NotificationManager.IMPORTANCE_HIGH));
            }
        } catch (Throwable ignored) {}
    }
    private static final int NOTIF_BASE = 3000;
    private static final int MAX_SAVE_WATCHERS = 16;
    private static final long SAVE_FLUSH_TIMEOUT_MS = 1500;

    private static final String BUS_NAME = "org.freedesktop.portal.Desktop";
    private static final String IFACE_PEER = DbusCodec.IFACE_PEER;
    private static final String IFACE_INTROSPECT = DbusCodec.IFACE_INTROSPECT;
    private static final String IFACE_PROPS = DbusCodec.IFACE_PROPS;
    private static final String IFACE_OPEN_URI = DbusCodec.IFACE_OPEN_URI;
    private static final String IFACE_FILE_CHOOSER = DbusCodec.IFACE_FILE_CHOOSER;
    private static final String IFACE_SETTINGS = DbusCodec.IFACE_SETTINGS;
    private static final String IFACE_REQUEST = "org.freedesktop.portal.Request";
    private static final String NS_APPEARANCE = "org.freedesktop.appearance";
    private static final String KEY_COLOR_SCHEME = "color-scheme";
    private static final String GUEST_PORTAL_DIR = "/run/user/0/portal";
    private static final String NO_FILECHOOSER_MARKER = "portal-no-filechooser";

    private static final String[] DBUS_CANDIDATES = {
        "/usr/bin/dbus-daemon",
        "/bin/dbus-daemon",
        "/root/.nix-profile/bin/dbus-daemon",
        Distro.RUNTIME_STATE + "/bin/dbus-daemon",
        "/nix/var/nix/profiles/default/bin/dbus-daemon"
    };

    private static final String XDG_OPEN_SCRIPT =
        "#!/bin/sh\n"
        + "u=\"${1:-}\"\n"
        + "if [ -n \"${_ORONIX_XDG_OPEN_ACTIVE:-}\" ]; then\n"
        + "  echo \"xdg-open: unsupported or unavailable: $u\" >&2\n"
        + "  exit 3\n"
        + "fi\n"
        + "if [ -n \"${DBUS_SESSION_BUS_ADDRESS:-}\" ]; then\n"
        + "  case \"$u\" in\n"
        + "    http://*|https://*|mailto:*|tel:*)\n"
        + "      if command -v gdbus >/dev/null 2>&1; then\n"
        + "        exec gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "          --object-path /org/freedesktop/portal/desktop \\\n"
        + "          --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$u\" \"{}\" >/dev/null\n"
        + "      elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "        exec dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "          string:\"\" \"string:$u\" dict:string:variant: >/dev/null\n"
        + "      fi ;;\n"
        + "    file://*)\n"
        + "      if command -v gdbus >/dev/null 2>&1; then\n"
        + "        gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "          --object-path /org/freedesktop/portal/desktop \\\n"
        + "          --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$u\" \"{}\" >/dev/null 2>&1 && exit 0\n"
        + "      elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "        dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "          string:\"\" \"string:$u\" dict:string:variant: >/dev/null 2>&1 && exit 0\n"
        + "      fi ;;\n"
        + "    *)\n"
        + "      if [ -n \"$u\" ] && { [ -e \"$u\" ] || [ -L \"$u\" ]; }; then\n"
        + "        case \"$u\" in\n"
        + "          /*) _p=\"$u\" ;;\n"
        + "          *) _p=\"$(pwd)/$u\" ;;\n"
        + "        esac\n"
        + "        _enc=\"$({ printf '%s' \"$_p\" | od -An -v -tx1 | tr -s ' \\n\\t' '%'; echo; } | sed 's/^%//; s/%$//; s/^/%/; s/%2[fF]/\\//g')\"\n"
        + "        if [ -n \"$_enc\" ]; then\n"
        + "          _fu=\"file://$_enc\"\n"
        + "          if command -v gdbus >/dev/null 2>&1; then\n"
        + "            gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "              --object-path /org/freedesktop/portal/desktop \\\n"
        + "              --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$_fu\" \"{}\" >/dev/null 2>&1 && exit 0\n"
        + "          elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "            dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "              /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "              string:\"\" \"string:$_fu\" dict:string:variant: >/dev/null 2>&1 && exit 0\n"
        + "          fi\n"
        + "        fi\n"
        + "      fi ;;\n"
        + "  esac\n"
        + "fi\n"
        + "export _ORONIX_XDG_OPEN_ACTIVE=1\n"
        + "case \"${BROWSER:-}\" in /run/user/0/bin/xdg-open) unset BROWSER ;; esac\n"
        + "_np=\"\"; _op=\"${PATH:-}\"\n"
        + "while [ -n \"$_op\" ]; do\n"
        + "  _seg=\"${_op%%:*}\"\n"
        + "  if [ \"$_seg\" = \"$_op\" ]; then _op=\"\"; else _op=\"${_op#*:}\"; fi\n"
        + "  if [ -n \"$_seg\" ] && [ \"$_seg\" != \"/run/user/0/bin\" ]; then _np=\"${_np:+$_np:}$_seg\"; fi\n"
        + "done\n"
        + "[ -n \"$_np\" ] && export PATH=\"$_np\"\n"
        + "for _xo in /usr/bin/xdg-open /root/.nix-profile/bin/xdg-open " + Distro.RUNTIME_STATE + "/bin/xdg-open; do\n"
        + "  if [ -x \"$_xo\" ]; then exec \"$_xo\" \"$@\"; fi\n"
        + "done\n"
        + "echo \"xdg-open: unsupported or unavailable: $u\" >&2\n"
        + "exit 3\n";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<String, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ActiveRequest> PICKERS = new ConcurrentHashMap<>();
    private static final Set<String> DRAINING_PORTAL_DIRS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger PICKER_SEQ = new AtomicInteger(1);
    private static final AtomicInteger NOTIF_SEQ = new AtomicInteger(0);

    static String findDbusDaemon(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        for (String cand : DBUS_CANDIDATES) {
            File f = AppCatalog.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) return cand;
        }
        return null;
    }

    static int currentColorScheme(Context ctx, Configuration cfg) {
        String pref = Distro.getTheme(ctx);
        if (Distro.THEME_DARK.equals(pref)) return 1;
        if (Distro.THEME_LIGHT.equals(pref)) return 2;
        if (cfg == null) return UiKit.isDark(ctx) ? 1 : 2;
        int mode = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES ? 1 : 2;
    }

    static void notifyThemeChanged(Context ctx, Configuration cfg) {
        if (SESSIONS.isEmpty() || ctx == null) return;
        int scheme = currentColorScheme(ctx, cfg);
        for (Session s : SESSIONS.values()) s.maybeEmitColorScheme(scheme);
    }

    static boolean isFileChooserExposed(Context ctx) {
        String mode = ctx != null ? Distro.getExtFileDialogMode(ctx) : ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE;
        return !ExternalDisplayLogic.shouldHidePortalFileChooser(ExternalDisplayController.isProjecting(), mode);
    }

    static boolean hasActivePicker() {
        return !PICKERS.isEmpty();
    }

    static void syncFileChooserPolicy(Context ctx) {
        boolean exposed = isFileChooserExposed(ctx);
        for (Session s : SESSIONS.values()) s.syncFileChooserMarker(exposed);
    }

    private static void cleanPortalDir(File portalDir) {
        File[] children = portalDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!DRAINING_PORTAL_DIRS.contains(child.getAbsolutePath())) {
                    Distro.deleteRecursive(child);
                }
            }
        }
        portalDir.delete();
    }

    static Session start(Context ctx, Instance inst, String lkernel, File rtDir, String[] binds) {
        String dbusBin = findDbusDaemon(inst.rootfsDir());
        if (dbusBin == null) return null;

        /* Close any previous session first so SaveWatchers flush before portalDir is cleaned. */
        Session prev = SESSIONS.remove(inst.id);
        if (prev != null) prev.close();

        File busFile = new File(rtDir, "bus");
        File xdgOpenFile = new File(new File(rtDir, "bin"), "xdg-open");
        File noFileChooserMarker = new File(rtDir, NO_FILECHOOSER_MARKER);
        File portalDir = new File(rtDir, "portal");
        busFile.delete();
        xdgOpenFile.delete();
        noFileChooserMarker.delete();
        cleanPortalDir(portalDir);

        String cmd = "unset LD_PRELOAD; exec " + DesktopLogic.shQuote(dbusBin)
            + " --session --address=unix:path=/run/user/0/bus --nofork --nopidfile --print-address=1";
        int[] pair = PtyBridge.spawnPipe(lkernel, inst.rootfsPath, inst.shell, cmd, binds, inst.fakeRoot, inst.effectiveUsername());
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            Log.w(TAG, "Failed to spawn dbus-daemon for " + inst.id);
            return null;
        }

        Session sess = new Session(ctx.getApplicationContext(), inst, rtDir, busFile, xdgOpenFile,
            portalDir, binds.clone(), pair[1], readMachineId(inst.rootfsDir()));
        Session raced = SESSIONS.put(inst.id, sess);
        if (raced != null) raced.close();

        int pipeFd = pair[0];
        Thread dbusReader = new Thread(() -> sess.readDbusOutput(pipeFd), "Dbus-" + inst.id);
        dbusReader.setDaemon(true);
        dbusReader.start();
        return sess;
    }

    static boolean attachPickerActivity(int reqId, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || req.finished.get() || req.cancelled) return false;
        req.activity = act;
        req.session.cancelNotif(req.notifId);
        return !req.finished.get() && !req.cancelled;
    }

    static void onPickerResult(int reqId, int resultCode, Intent data, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || !req.resultHandled.compareAndSet(false, true)) {
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        req.session.cancelNotif(req.notifId);
        if (req.cancelled || req.finished.get()) {
            PICKERS.remove(reqId, req);
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            req.complete(1, null, act);
            return;
        }
        Thread worker = new Thread(() -> req.session.handlePickerResult(req, data, act), "PortalIO-" + reqId);
        worker.setDaemon(true);
        worker.start();
    }

    static void onPickerActivityFinished(int reqId) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req != null && !req.finished.get()) req.cancel(true);
    }

    private static String readMachineId(File rootfs) {
        try {
            File f = new File(rootfs, "etc/machine-id");
            if (f.isFile()) {
                String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (s.length() == 32) return s;
            }
        } catch (Throwable ignored) {}
        return "00000000000000000000000000000000";
    }

    private static String mimeFromExt(String ext) {
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }

    private static String optString(Map<String, DbusCodec.Variant> opts, String key) {
        DbusCodec.Variant v = opts.get(key);
        return (v != null && "s".equals(v.sig) && v.value instanceof String) ? (String) v.value : null;
    }

    private static boolean optBool(Map<String, DbusCodec.Variant> opts, String key) {
        DbusCodec.Variant v = opts.get(key);
        return v != null && "b".equals(v.sig) && Boolean.TRUE.equals(v.value);
    }

    private static final class ActiveRequest {
        final Session session;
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

        ActiveRequest(Session session, int pickerId, String handle, String sender,
                      boolean save, boolean directory, String currentName, int notifId) {
            this.session = session;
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
            session.activeByHandle.remove(handle, this);
            session.cancelNotif(notifId);
            PortalActivity act = activity;
            if (act != null) MAIN.post(act::finishSafely);
            /* Always include an empty uris array on FileChooser responses: GTK4 4.24 dereferences uris without checking NULL. */
            if (emitResponse) session.sendResponseAsync(handle, sender, 1, Collections.emptyList());
        }

        void complete(int code, List<String> uris, PortalActivity actToFinish) {
            if (!finished.compareAndSet(false, true)) {
                if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
                return;
            }
            PICKERS.remove(pickerId, this);
            session.activeByHandle.remove(handle, this);
            session.cancelNotif(notifId);
            if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
            session.sendResponseAsync(handle, sender, code, uris != null ? uris : Collections.emptyList());
        }
    }

    @SuppressWarnings("deprecation")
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
            super(dir.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO);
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

    static final class Session {
        final Context ctx;
        final String instanceId;
        final File rtDir;
        final File busFile;
        final File xdgOpenFile;
        final File noFileChooserMarker;
        final File portalDir;
        final String[] binds;
        final boolean fakeRoot;
        final String machineId;
        final int dbusPid;

        final AtomicBoolean dbusReaped = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final CountDownLatch readyLatch = new CountDownLatch(1);
        final Object writeLock = new Object();
        final Object markerLock = new Object();
        final AtomicInteger serialGen = new AtomicInteger(1);
        final AtomicInteger reqSeq = new AtomicInteger(1);
        final ConcurrentHashMap<String, ActiveRequest> activeByHandle = new ConcurrentHashMap<>();
        final LinkedHashMap<Integer, SaveWatcher> saveWatchers = new LinkedHashMap<>();

        volatile boolean ready;
        volatile LocalSocket sock;
        volatile OutputStream out;
        volatile int lastColorScheme;

        Session(Context ctx, Instance inst, File rtDir, File busFile, File xdgOpenFile,
                File portalDir, String[] binds, int dbusPid, String machineId) {
            this.ctx = ctx;
            this.instanceId = inst.id;
            this.rtDir = rtDir;
            this.busFile = busFile;
            this.xdgOpenFile = xdgOpenFile;
            this.noFileChooserMarker = new File(rtDir, NO_FILECHOOSER_MARKER);
            this.portalDir = portalDir;
            this.binds = binds;
            this.fakeRoot = inst.fakeRoot;
            this.dbusPid = dbusPid;
            this.machineId = machineId;
            this.lastColorScheme = currentColorScheme(ctx, null);
        }

        boolean awaitReady(long timeoutMs) {
            try {
                return readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && ready;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ready;
            }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            ready = false;
            readyLatch.countDown();
            SESSIONS.remove(instanceId, this);
            cancelAllPending();
            closeSocket();
            if (dbusReaped.compareAndSet(false, true) && dbusPid > 0) {
                ReliabilityMonitor.markUserKilledPid(dbusPid);
                PtyBridge.killGroup(dbusPid, true);
            }
            boolean flushed = closeSaveWatchers(true);
            busFile.delete();
            xdgOpenFile.delete();
            clearFileChooserMarker();
            cleanPortalDir(portalDir);
            if (!flushed) {
                Log.w(TAG, "Portal SaveFile flush timed out on close for " + instanceId + "; continuing in background");
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Some SaveFile writebacks are slow; continuing in background");
            }
        }

        private void closeSocket() {
            LocalSocket ls = sock;
            sock = null;
            synchronized (writeLock) { out = null; }
            if (ls != null) {
                try { ls.shutdownInput(); } catch (Throwable ignored) {}
                try { ls.close(); } catch (Throwable ignored) {}
            }
        }

        private void cancelAllPending() {
            for (ActiveRequest r : new ArrayList<>(activeByHandle.values())) {
                r.cancel(false);
            }
            activeByHandle.clear();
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
                    if (removeDir || closed.get()) {
                        Distro.deleteRecursive(sw.dir);
                        portalDir.delete();
                    }
                    if (latch != null) latch.countDown();
                }
            }, "PortalSaveClose");
            t.setDaemon(true);
            t.start();
        }

        private boolean closeSaveWatchers(boolean finalFlush) {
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

        private void readDbusOutput(int pipeFd) {
            byte[] buf = new byte[2048];
            StringBuilder lineBuf = new StringBuilder();
            StringBuilder tail = new StringBuilder();
            boolean busStarted = false;
            try {
                int n;
                while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                    lineBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    int nl;
                    while ((nl = lineBuf.indexOf("\n")) >= 0) {
                        String line = lineBuf.substring(0, nl).trim();
                        lineBuf.delete(0, nl + 1);
                        if (line.isEmpty()) continue;
                        if (!busStarted && line.startsWith("unix:")) {
                            busStarted = true;
                            Thread pt = new Thread(this::runPortalLoop, "Portal-" + instanceId);
                            pt.setDaemon(true);
                            pt.start();
                        } else if (!line.contains("Failed to set fd limit")) {
                            AppLogStore.append(instanceId, AppLogStore.CAT_APP, "dbus", line);
                            if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                            if (tail.length() > 0) tail.append('\n');
                            tail.append(line);
                        }
                    }
                }
            } finally {
                PtyBridge.closeFd(pipeFd);
                long detailed = dbusReaped.compareAndSet(false, true) ? PtyBridge.waitPidDetailed(dbusPid) : 0L;
                int rc = PtyBridge.exitCodeOf(detailed);
                ready = false;
                readyLatch.countDown();
                SESSIONS.remove(instanceId, this);
                cancelAllPending();
                closeSocket();
                busFile.delete();
                xdgOpenFile.delete();
                clearFileChooserMarker();
                if (!closed.get()) {
                    Log.w(TAG, "dbus-daemon exited for " + instanceId + " (code=" + rc + ")");
                    AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                        "dbus-daemon exited (code=" + rc + ")");
                    if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(dbusPid)) {
                        ReliabilityMonitor.recordSigkill(ctx, "dbus-daemon", instanceId,
                            detailed, false, false, tail.toString());
                    }
                }
            }
        }

        private void runPortalLoop() {
            LocalSocket ls = new LocalSocket();
            try {
                ls.connect(new LocalSocketAddress(busFile.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
                sock = ls;
                OutputStream os = new BufferedOutputStream(ls.getOutputStream(), 4096);
                InputStream is = new BufferedInputStream(ls.getInputStream(), 8192);
                synchronized (writeLock) { out = os; }

                String uidStr = fakeRoot ? "0" : Integer.toString(Os.getuid());
                String auth = "\0AUTH EXTERNAL " + DbusCodec.hexEncode(uidStr) + "\r\n";
                synchronized (writeLock) {
                    os.write(auth.getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                }
                String resp = new String(DbusCodec.readLineCrlf(is, 1024), StandardCharsets.US_ASCII);
                if (!resp.startsWith("OK ")) throw new IOException("D-Bus SASL rejected: " + resp);
                synchronized (writeLock) {
                    os.write("BEGIN\r\n".getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                }

                int helloSerial = sendCall("org.freedesktop.DBus", "/org/freedesktop/DBus",
                    "org.freedesktop.DBus", "Hello", null, null);
                waitReply(is, helloSerial);

                DbusCodec.Writer rn = new DbusCodec.Writer();
                rn.writeString(BUS_NAME);
                rn.writeUint32(6); /* REPLACE_EXISTING | DO_NOT_QUEUE */
                int rnSerial = sendCall("org.freedesktop.DBus", "/org/freedesktop/DBus",
                    "org.freedesktop.DBus", "RequestName", "su", rn.toByteArray());
                DbusCodec.Message rnReply = waitReply(is, rnSerial);
                int ownCode = rnReply.bodyReader().readUint32();
                if (ownCode != 1 && ownCode != 4) {
                    throw new IOException("RequestName failed: " + ownCode);
                }

                installXdgOpenShim();
                syncFileChooserMarker(isFileChooserExposed(ctx));
                lastColorScheme = currentColorScheme(ctx, null);
                ready = true;
                readyLatch.countDown();
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Portal ready (" + BUS_NAME + ")");

                while (!closed.get()) {
                    DbusCodec.Message m = DbusCodec.readMessage(is);
                    if (m == null) break;
                    if (m.type == DbusCodec.TYPE_METHOD_CALL) handleCall(m);
                }
            } catch (Throwable t) {
                if (!closed.get()) {
                    Log.w(TAG, "Portal bridge stopped for " + instanceId + ": " + t.getMessage());
                    AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                        "Portal start/connect failed: " + t.getMessage());
                }
            } finally {
                ready = false;
                readyLatch.countDown();
                cancelAllPending();
                xdgOpenFile.delete();
                clearFileChooserMarker();
                closeSocket();
            }
        }

        private void clearFileChooserMarker() {
            synchronized (markerLock) {
                noFileChooserMarker.delete();
            }
        }

        void syncFileChooserMarker(boolean exposed) {
            synchronized (markerLock) {
                try {
                    if (exposed || closed.get()) {
                        noFileChooserMarker.delete();
                    } else {
                        File dir = noFileChooserMarker.getParentFile();
                        if (dir != null) dir.mkdirs();
                        if (!noFileChooserMarker.isFile()) {
                            try (FileOutputStream fos = new FileOutputStream(noFileChooserMarker)) {
                                /* Empty marker checked by /etc/profile.d/oronix-portal.sh. */
                            }
                        }
                        Os.chmod(noFileChooserMarker.getPath(), 0644);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to sync FileChooser marker: " + t.getMessage());
                }
            }
        }

        private void installXdgOpenShim() {
            try {
                File dir = xdgOpenFile.getParentFile();
                if (dir != null) dir.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(xdgOpenFile)) {
                    fos.write(XDG_OPEN_SCRIPT.getBytes(StandardCharsets.UTF_8));
                }
                Os.chmod(xdgOpenFile.getPath(), 0755);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to write xdg-open shim: " + t.getMessage());
            }
        }

        private DbusCodec.Message waitReply(InputStream is, int serial) throws IOException {
            while (!closed.get()) {
                DbusCodec.Message m = DbusCodec.readMessage(is);
                if (m == null) throw new IOException("D-Bus closed while awaiting reply");
                if (m.replySerial == serial) {
                    if (m.type == DbusCodec.TYPE_ERROR) throw new IOException("D-Bus error: " + m.errorName);
                    return m;
                }
            }
            throw new IOException("Portal closed");
        }

        private void handleCall(DbusCodec.Message m) {
            try {
                String path = m.path != null ? m.path : "";
                String iface = m.iface != null ? m.iface : "";
                String member = m.member != null ? m.member : "";

                if (IFACE_PEER.equals(iface)) {
                    if ("Ping".equals(member)) sendReply(m, null, null);
                    else if ("GetMachineId".equals(member)) sendReplyString(m, machineId);
                    else sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                    return;
                }
                if (IFACE_INTROSPECT.equals(iface) && "Introspect".equals(member)) {
                    sendReplyString(m, DbusCodec.introspectXml(path, isFileChooserExposed(ctx)));
                    return;
                }
                if (path.startsWith(DbusCodec.REQUEST_PREFIX)) {
                    if ((iface.isEmpty() || IFACE_REQUEST.equals(iface)) && "Close".equals(member)) {
                        ActiveRequest req = activeByHandle.get(path);
                        if (req != null) {
                            if (req.sender != null && !req.sender.equals(m.sender)) {
                                sendError(m, "org.freedesktop.DBus.Error.AccessDenied",
                                    "Request belongs to another connection");
                                return;
                            }
                            activeByHandle.remove(path, req);
                            req.cancel(false);
                        }
                        sendReply(m, null, null);
                    } else {
                        sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                    }
                    return;
                }
                if (!DbusCodec.PORTAL_PATH.equals(path)) {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownObject", path);
                    return;
                }
                if (IFACE_PROPS.equals(iface)) {
                    handleProperties(m, member);
                } else if (IFACE_SETTINGS.equals(iface)) {
                    handleSettings(m, member);
                } else if (IFACE_OPEN_URI.equals(iface)) {
                    handleOpenUri(m, member);
                } else if (IFACE_FILE_CHOOSER.equals(iface)) {
                    handleFileChooser(m, member);
                } else if (iface.isEmpty()) {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                } else {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                }
            } catch (IOException e) {
                sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", String.valueOf(e.getMessage()));
            } catch (Throwable t) {
                Log.w(TAG, "Portal dispatch error", t);
                sendError(m, "org.freedesktop.DBus.Error.Failed", String.valueOf(t.getMessage()));
            }
        }

        private int interfaceVersion(String iface) {
            return DbusCodec.portalInterfaceVersion(iface, isFileChooserExposed(ctx));
        }

        private void handleProperties(DbusCodec.Message m, String member) throws IOException {
            DbusCodec.Reader r = m.bodyReader();
            if ("Get".equals(member)) {
                String iface = r.readString();
                String prop = r.readString();
                int ver = interfaceVersion(iface);
                if (ver < 0) {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                } else if (ver > 0 && "version".equals(prop)) {
                    DbusCodec.Writer w = new DbusCodec.Writer();
                    w.writeVariantUint32(ver);
                    sendReply(m, "v", w.toByteArray());
                } else {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownProperty", prop);
                }
            } else if ("GetAll".equals(member)) {
                String iface = r.readString();
                int ver = interfaceVersion(iface);
                if (ver < 0) {
                    sendError(m, "org.freedesktop.DBus.Error.UnknownInterface", iface);
                    return;
                }
                DbusCodec.Writer w = new DbusCodec.Writer();
                int[] arr = w.beginArray(8);
                if (ver > 0) {
                    w.align(8);
                    w.writeString("version");
                    w.writeVariantUint32(ver);
                }
                w.endArray(arr);
                sendReply(m, "a{sv}", w.toByteArray());
            } else if ("Set".equals(member)) {
                sendError(m, "org.freedesktop.DBus.Error.PropertyReadOnly", "Read-only");
            } else {
                sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        }

        private void handleSettings(DbusCodec.Message m, String member) throws IOException {
            DbusCodec.Reader r = m.bodyReader();
            int scheme = currentColorScheme(ctx, null);
            lastColorScheme = scheme;
            if ("ReadAll".equals(member)) {
                List<String> patterns = r.readStringArray();
                DbusCodec.Writer w = new DbusCodec.Writer();
                int[] outer = w.beginArray(8);
                if (DbusCodec.matchesNamespace(NS_APPEARANCE, patterns)) {
                    w.align(8);
                    w.writeString(NS_APPEARANCE);
                    int[] inner = w.beginArray(8);
                    w.align(8);
                    w.writeString(KEY_COLOR_SCHEME);
                    w.writeVariantUint32(scheme);
                    w.endArray(inner);
                }
                w.endArray(outer);
                sendReply(m, "a{sa{sv}}", w.toByteArray());
            } else if ("Read".equals(member) || "ReadOne".equals(member)) {
                String ns = r.readString();
                String key = r.readString();
                if (!NS_APPEARANCE.equals(ns) || !KEY_COLOR_SCHEME.equals(key)) {
                    sendError(m, "org.freedesktop.portal.Error.NotFound", "Requested setting not found");
                    return;
                }
                DbusCodec.Writer w = new DbusCodec.Writer();
                if ("Read".equals(member)) w.writeVariantDoubleUint32(scheme);
                else w.writeVariantUint32(scheme);
                sendReply(m, "v", w.toByteArray());
            } else {
                sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        }

        void maybeEmitColorScheme(int scheme) {
            if (!ready || closed.get() || scheme == lastColorScheme) return;
            lastColorScheme = scheme;
            Thread t = new Thread(() -> {
                DbusCodec.Writer w = new DbusCodec.Writer();
                w.writeString(NS_APPEARANCE);
                w.writeString(KEY_COLOR_SCHEME);
                w.writeVariantUint32(scheme);
                sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, serialGen.getAndIncrement(),
                    DbusCodec.PORTAL_PATH, IFACE_SETTINGS, "SettingChanged", null, 0, null, "ssv", w.toByteArray()));
            }, "PortalTheme");
            t.setDaemon(true);
            t.start();
        }

        private void handleOpenUri(DbusCodec.Message m, String member) throws IOException {
            DbusCodec.Reader r = m.bodyReader();
            if ("OpenURI".equals(member)) {
                r.readString(); /* parent_window */
                String uri = r.readString();
                Map<String, DbusCodec.Variant> opts = r.readVarDict();
                if (!DbusCodec.isAllowedOpenUri(uri)) {
                    sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Unsupported URI scheme");
                    return;
                }
                boolean ask = optBool(opts, "ask");
                if (uri.regionMatches(true, 0, "file:", 0, 5)) {
                    String guestPath = DocumentsLogic.parseFileUriPath(uri);
                    Instance inst = guestPath != null ? InstanceStore.find(ctx, instanceId) : null;
                    OronixDocumentsProvider.ResolvedDoc doc = (inst != null)
                        ? OronixDocumentsProvider.resolveGuestFileToDocUri(ctx, inst, guestPath)
                        : null;
                    if (doc == null) {
                        sendError(m, "org.freedesktop.DBus.Error.AccessDenied", "Local file access denied");
                        return;
                    }
                    String handle = DbusCodec.makeRequestHandle(m.sender, optString(opts, "handle_token"),
                        reqSeq.getAndIncrement());
                    sendReplyObjectPath(m, handle);
                    dispatchOpenLocalFile(handle, m.sender, doc, ask);
                    return;
                }
                String handle = DbusCodec.makeRequestHandle(m.sender, optString(opts, "handle_token"),
                    reqSeq.getAndIncrement());
                sendReplyObjectPath(m, handle);
                dispatchOpenUri(handle, m.sender, uri, ask);
            } else if ("SchemeSupported".equals(member)) {
                String scheme = r.readString();
                r.readVarDict();
                DbusCodec.Writer w = new DbusCodec.Writer();
                w.writeBool(DbusCodec.isAllowedUriScheme(scheme));
                sendReply(m, "b", w.toByteArray());
            } else if ("OpenFile".equals(member) || "OpenDirectory".equals(member)) {
                sendError(m, "org.freedesktop.DBus.Error.NotSupported", "Local FD opening is not supported");
            } else {
                sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            }
        }

        private void dispatchOpenLocalFile(String handle, String sender,
                                           OronixDocumentsProvider.ResolvedDoc doc, boolean ask) {
            MAIN.post(() -> {
                Intent target = new Intent(Intent.ACTION_VIEW);
                target.setDataAndType(doc.uri, doc.mimeType);
                target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                target.setClipData(ClipData.newRawUri(null, doc.uri));

                Intent launch;
                if (ask) {
                    launch = Intent.createChooser(target, I18n.t(S.portal_open_with));
                    launch.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    launch.setClipData(ClipData.newRawUri(null, doc.uri));
                } else {
                    launch = target;
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

                Activity fg = WaylandServer.foregroundActivity();
                if (fg != null && !fg.isFinishing()) {
                    try {
                        fg.startActivity(launch);
                        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                            "OpenURI (file): " + doc.displayName + " (" + doc.mimeType + ")");
                        sendResponseAsync(handle, sender, 0, null);
                        return;
                    } catch (ActivityNotFoundException e) {
                        if (!ask) {
                            try {
                                Intent chooser = Intent.createChooser(target, I18n.t(S.portal_open_with));
                                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                                chooser.setClipData(ClipData.newRawUri(null, doc.uri));
                                fg.startActivity(chooser);
                                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                                    "OpenURI (file chooser): " + doc.displayName + " (" + doc.mimeType + ")");
                                sendResponseAsync(handle, sender, 0, null);
                                return;
                            } catch (Throwable t2) {
                                Log.w(TAG, "OpenURI file chooser failed for " + doc.displayName + ": " + t2.getMessage());
                                sendResponseAsync(handle, sender, 2, null);
                                return;
                            }
                        }
                        Log.w(TAG, "OpenURI file failed for " + doc.displayName + ": " + e.getMessage());
                        sendResponseAsync(handle, sender, 2, null);
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "OpenURI file failed for " + doc.displayName + ": " + t.getMessage());
                        sendResponseAsync(handle, sender, 2, null);
                        return;
                    }
                }
                int nid = NOTIF_BASE + (NOTIF_SEQ.getAndIncrement() & 0x1ff);
                postPortalNotif(nid, I18n.t(S.portal_open_file), doc.displayName, launch);
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Background OpenURI (file notification sent): " + doc.displayName);
                sendResponseAsync(handle, sender, 0, null);
            });
        }

        private void dispatchOpenUri(String handle, String sender, String uri, boolean ask) {
            Uri parsed = Uri.parse(uri);
            String label = parsed.getScheme() + (parsed.getHost() != null ? ("://" + parsed.getHost()) : "");
            MAIN.post(() -> {
                Intent target = new Intent(Intent.ACTION_VIEW, parsed);
                target.addCategory(Intent.CATEGORY_BROWSABLE);
                Intent launch = ask ? Intent.createChooser(target, I18n.t(S.portal_open_with)) : target;
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                Activity fg = WaylandServer.foregroundActivity();
                if (fg != null && !fg.isFinishing()) {
                    try {
                        fg.startActivity(launch);
                        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal", "OpenURI: " + label);
                        sendResponseAsync(handle, sender, 0, null);
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "OpenURI failed for " + label + ": " + t.getMessage());
                        sendResponseAsync(handle, sender, 2, null);
                        return;
                    }
                }
                int nid = NOTIF_BASE + (NOTIF_SEQ.getAndIncrement() & 0x1ff);
                postPortalNotif(nid, I18n.t(S.portal_open_link), label, launch);
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Background OpenURI (notification sent): " + label);
                sendResponseAsync(handle, sender, 0, null);
            });
        }

        private void handleFileChooser(DbusCodec.Message m, String member) throws IOException {
            boolean save;
            if ("OpenFile".equals(member)) save = false;
            else if ("SaveFile".equals(member)) save = true;
            else {
                sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
                return;
            }
            DbusCodec.Reader r = m.bodyReader();
            r.readString(); /* parent_window */
            String title = r.readString();
            Map<String, DbusCodec.Variant> opts = r.readVarDict();
            String handle = DbusCodec.makeRequestHandle(m.sender, optString(opts, "handle_token"),
                reqSeq.getAndIncrement());
            if (activeByHandle.containsKey(handle)) {
                sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Duplicate handle_token");
                return;
            }
            /* Never return a D-Bus error here: cached portal clients deadlock/cancel if OpenFile/SaveFile fails. */
            if (!isFileChooserExposed(ctx)) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "FileChooser fallback to Android SAF (client cached portal prior to projection)");
            }

            boolean directory = !save && optBool(opts, "directory");
            String currentName = DbusCodec.sanitizeFileName(optString(opts, "current_name"), "untitled");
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
                if (optBool(opts, "multiple")) saf.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                String[] mimes = DbusCodec.extractMimeFilters(opts, PortalBridge::mimeFromExt);
                if (mimes != null) saf.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
            }

            int pickerId = PICKER_SEQ.getAndIncrement();
            int notifId = NOTIF_BASE + (NOTIF_SEQ.getAndIncrement() & 0x1ff);
            ActiveRequest req = new ActiveRequest(this, pickerId, handle, m.sender,
                save, directory, currentName, notifId);
            activeByHandle.put(handle, req);
            PICKERS.put(pickerId, req);
            sendReplyObjectPath(m, handle);

            String notifTitle = (title != null && !title.isEmpty()) ? title
                : (save ? I18n.t(S.portal_save_file) : (directory ? I18n.t(S.portal_select_dir) : I18n.t(S.portal_select_file)));
            MAIN.post(() -> {
                if (req.finished.get() || req.cancelled) return;
                Intent actIntent = new Intent(ctx, PortalActivity.class);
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
                postPortalNotif(notifId, notifTitle, I18n.t(S.portal_tap_file_picker), actIntent);
            });
        }

        private String pickSaveMime(Map<String, DbusCodec.Variant> opts, String currentName) {
            String[] mimes = DbusCodec.extractMimeFilters(opts, PortalBridge::mimeFromExt);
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

        void handlePickerResult(ActiveRequest req, Intent data, PortalActivity act) {
            try {
                if (req.save) {
                    Uri uri = data.getData();
                    if (uri == null) { req.complete(1, null, act); return; }
                    String direct = resolveDirectGuestPath(uri, false, true);
                    if (direct != null) {
                        req.complete(0, Collections.singletonList(DbusCodec.fileUri(direct)), act);
                        return;
                    }
                    boolean persisted = false;
                    try {
                        ctx.getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        persisted = true;
                    } catch (Throwable ignored) {}
                    String name = queryDisplayName(uri, req.currentName);
                    File dir = new File(portalDir, Integer.toString(req.pickerId));
                    dir.mkdirs();
                    File target = new File(dir, name);
                    if (!target.exists()) target.createNewFile();
                    SaveWatcher sw = new SaveWatcher(ctx, dir, target, name, uri, persisted);
                    sw.startWatching();
                    registerSaveWatcher(req.pickerId, sw);
                    req.complete(0, Collections.singletonList(
                        DbusCodec.fileUri(GUEST_PORTAL_DIR + "/" + req.pickerId + "/" + name)), act);
                    return;
                }

                if (req.directory) {
                    Uri uri = data.getData();
                    if (uri == null) { req.complete(1, null, act); return; }
                    String direct = resolveDirectGuestPath(uri, true, false);
                    if (direct != null) {
                        req.complete(0, Collections.singletonList(DbusCodec.fileUri(direct)), act);
                    } else {
                        MAIN.post(() -> Toast.makeText(ctx,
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
                int idx = 0;
                for (Uri u : picked) {
                    if (req.cancelled || closed.get()) {
                        Distro.deleteRecursive(stageDir);
                        req.complete(1, null, act);
                        return;
                    }
                    String direct = resolveDirectGuestPath(u, false, false);
                    if (direct != null) {
                        fileUris.add(DbusCodec.fileUri(direct));
                        continue;
                    }
                    stageDir.mkdirs();
                    String base = queryDisplayName(u, "file-" + (++idx));
                    File dest = uniqueChild(stageDir, base);
                    if (!copyFromUri(u, dest, req)) {
                        Distro.deleteRecursive(stageDir);
                        req.complete(req.cancelled ? 1 : 2, null, act);
                        return;
                    }
                    fileUris.add(DbusCodec.fileUri(GUEST_PORTAL_DIR + "/" + req.pickerId + "/" + dest.getName()));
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
                if (closed.get()) {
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

        private boolean copyFromUri(Uri uri, File dest, ActiveRequest req) {
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
                if (in == null) return false;
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (req.cancelled || closed.get()) return false;
                    out.write(buf, 0, n);
                }
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "SAF copy failed: " + t.getMessage());
                return false;
            }
        }

        private File uniqueChild(File dir, String name) {
            File f = new File(dir, name);
            if (!f.exists()) return f;
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            for (int n = 1; n < 1000; n++) {
                f = new File(dir, stem + "-" + n + ext);
                if (!f.exists()) return f;
            }
            return new File(dir, System.currentTimeMillis() + "-" + name);
        }

        private String queryDisplayName(Uri uri, String fallback) {
            try (Cursor c = ctx.getContentResolver().query(
                uri, new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) return DbusCodec.sanitizeFileName(c.getString(idx), fallback);
                }
            } catch (Throwable ignored) {}
            return DbusCodec.sanitizeFileName(uri.getLastPathSegment(), fallback);
        }

        private String resolveDirectGuestPath(Uri uri, boolean directory, boolean needWrite) {
            String auth = uri.getAuthority();
            if (OronixDocumentsProvider.AUTHORITY.equals(auth)) {
                try {
                    String docId = directory ? DocumentsContract.getTreeDocumentId(uri)
                        : DocumentsContract.getDocumentId(uri);
                    DocumentsLogic.ParsedDocId parsed = DocumentsLogic.parseDocId(docId);
                    if (parsed == null || !instanceId.equals(parsed.instanceId)) return null;
                    Instance inst = InstanceStore.find(ctx, instanceId);
                    if (inst == null) return null;
                    File verified = OronixDocumentsProvider.resolveVerifiedHostFile(
                        inst, parsed, directory, needWrite);
                    if (verified == null) return null;
                    String home = inst.effectiveHome();
                    return parsed.relPath.isEmpty() ? home : (home + "/" + parsed.relPath);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            if (!"com.android.externalstorage.documents".equals(auth)) return null;
            try {
                String docId = directory ? DocumentsContract.getTreeDocumentId(uri)
                    : DocumentsContract.getDocumentId(uri);
                if (docId == null || !docId.startsWith("primary:")) return null;
                String rel = docId.substring(8);
                if (rel.indexOf('\0') >= 0) return null;
                for (String seg : rel.split("/")) {
                    if ("..".equals(seg)) return null;
                }
                File extRoot = Environment.getExternalStorageDirectory();
                File hostFile = rel.isEmpty() ? extRoot : new File(extRoot, rel);
                String rootCanon = extRoot.getCanonicalPath();
                String hostCanon = hostFile.getCanonicalPath();
                if (!hostCanon.equals(rootCanon) && !hostCanon.startsWith(rootCanon + "/")) return null;
                /* On API 30+, scoped-storage FUSE reports canRead()=true for directories whose entries are hidden. */
                boolean hasAllFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
                if (directory) {
                    if (!hasAllFiles || !hostFile.isDirectory() || !hostFile.canRead()) return null;
                } else if (needWrite) {
                    boolean ok = (hostFile.isFile() && hostFile.canWrite())
                        || (hasAllFiles && !hostFile.exists() && hostFile.getParentFile() != null
                            && hostFile.getParentFile().canWrite());
                    if (!ok) return null;
                } else {
                    if (!hostFile.isFile() || !hostFile.canRead()) return null;
                }
                String guest = DbusCodec.mapHostToGuest(hostFile.getAbsolutePath(), binds);
                return guest != null ? guest : DbusCodec.mapHostToGuest(hostCanon, binds);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private void postPortalNotif(int notifId, String title, String text, Intent intent) {
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return;
                if (Build.VERSION.SDK_INT >= 26) {
                    nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, I18n.t(S.portal_notif_channel), NotificationManager.IMPORTANCE_HIGH));
                }
                PendingIntent pi = PendingIntent.getActivity(
                    ctx, notifId, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.drawable.ic_terminal)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
                nm.notify(notifId, n);
            } catch (Throwable t) {
                Log.w(TAG, "Portal notification failed: " + t.getMessage());
            }
        }

        void cancelNotif(int notifId) {
            if (notifId <= 0) return;
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId);
            } catch (Throwable ignored) {}
        }

        private int sendCall(String dest, String path, String iface, String member, String sig, byte[] body) {
            int serial = serialGen.getAndIncrement();
            sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_METHOD_CALL, 0, serial,
                path, iface, member, null, 0, dest, sig, body));
            return serial;
        }

        private void sendReply(DbusCodec.Message req, String sig, byte[] body) {
            if ((req.flags & DbusCodec.FLAG_NO_REPLY_EXPECTED) != 0) return;
            sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_METHOD_RETURN, 0, serialGen.getAndIncrement(),
                null, null, null, null, req.serial, req.sender, sig, body));
        }

        private void sendReplyString(DbusCodec.Message req, String val) {
            DbusCodec.Writer w = new DbusCodec.Writer();
            w.writeString(val);
            sendReply(req, "s", w.toByteArray());
        }

        private void sendReplyObjectPath(DbusCodec.Message req, String path) {
            DbusCodec.Writer w = new DbusCodec.Writer();
            w.writeString(path);
            sendReply(req, "o", w.toByteArray());
        }

        private void sendError(DbusCodec.Message req, String errName, String msg) {
            if ((req.flags & DbusCodec.FLAG_NO_REPLY_EXPECTED) != 0) return;
            DbusCodec.Writer w = new DbusCodec.Writer();
            w.writeString(msg != null ? msg : errName);
            sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_ERROR, 0, serialGen.getAndIncrement(),
                null, null, null, errName, req.serial, req.sender, "s", w.toByteArray()));
        }

        void sendResponseAsync(String handle, String dest, int responseCode, List<String> uris) {
            Runnable r = () -> {
                DbusCodec.Writer w = new DbusCodec.Writer();
                w.writeUint32(responseCode);
                int[] arr = w.beginArray(8);
                if (uris != null) {
                    w.align(8);
                    w.writeString("uris");
                    w.writeVariantStringArray(uris);
                }
                w.endArray(arr);
                sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, serialGen.getAndIncrement(),
                    handle, IFACE_REQUEST, "Response", null, 0, dest, "ua{sv}", w.toByteArray()));
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Thread t = new Thread(r, "PortalReply");
                t.setDaemon(true);
                t.start();
            } else {
                r.run();
            }
        }

        private void sendRaw(byte[] frame) {
            synchronized (writeLock) {
                if (out == null || closed.get()) return;
                try {
                    out.write(frame);
                    out.flush();
                } catch (IOException e) {
                    Log.w(TAG, "D-Bus write failed: " + e.getMessage());
                }
            }
        }
    }
}
