package today.honkai.oronix.x11;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.display.WaylandActivity;
import today.honkai.oronix.portal.SafPathResolver;

/**
 * Android-to-Linux drag-and-drop staging and dispatch bridge.
 * Handles synchronous DragEvent/permission snapshotting on the main thread, direct bind-mount
 * mapping or bounded temporary staging into <rtDir>/dnd, and dispatch to Wayland or X11/Xwayland.
 *
 * shortcut: staged copies from content:// URIs are one-way snapshots under /run/user/0/dnd (no live FUSE write-back).
 */
public final class DndBridge {
    private static final String TAG = "Oronix";
    public static final String GUEST_DND_DIR = "/run/user/0/dnd";
    static final int MAX_STAGED_BATCHES = 12;
    static final long MAX_STAGED_BYTES = 256L * 1024 * 1024;
    static final long MAX_SINGLE_FILE_BYTES = 512L * 1024 * 1024;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService DND_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixDnD");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger BATCH_SEQ = new AtomicInteger(1);
    private static final Object PRUNE_LOCK = new Object();
    private static final Set<String> ACTIVE_BATCH_DIRS = ConcurrentHashMap.newKeySet();

    private static final class ClipItem {
        final Uri uri;
        final String text;
        final String htmlText;
        final String coerceText;

        ClipItem(Uri uri, String text, String htmlText, String coerceText) {
            this.uri = uri;
            this.text = text;
            this.htmlText = htmlText;
            this.coerceText = coerceText;
        }
    }

    private static final class DropSnapshot {
        final Context appCtx;
        final WeakReference<WaylandActivity> actRef;
        final int winId;
        final float x;
        final float y;
        final int viewW;
        final int viewH;
        final String instId;
        final int clientPid;
        final boolean isX11;
        final String title;
        final String appId;
        final String[] clipMimes;
        final List<ClipItem> items;
        final boolean hasUris;

        DropSnapshot(Context appCtx, WeakReference<WaylandActivity> actRef,
                     int winId, float x, float y, int viewW, int viewH,
                     String instId, int clientPid, boolean isX11, String title, String appId,
                     String[] clipMimes, List<ClipItem> items, boolean hasUris) {
            this.appCtx = appCtx;
            this.actRef = actRef;
            this.winId = winId;
            this.x = x;
            this.y = y;
            this.viewW = viewW;
            this.viewH = viewH;
            this.instId = instId;
            this.clientPid = clientPid;
            this.isX11 = isX11;
            this.title = title;
            this.appId = appId;
            this.clipMimes = clipMimes;
            this.items = items;
            this.hasUris = hasUris;
        }
    }

    private static final class BatchInfo {
        final File dir;
        final long mtime;
        final long bytes;

        BatchInfo(File dir, long mtime, long bytes) {
            this.dir = dir;
            this.mtime = mtime;
            this.bytes = bytes;
        }
    }

    private static String[] extractMimes(ClipDescription desc) {
        if (desc == null) return null;
        int n = desc.getMimeTypeCount();
        if (n <= 0) return null;
        String[] out = new String[n];
        for (int i = 0; i < n; i++) out[i] = desc.getMimeType(i);
        return out;
    }

    public static boolean onDragStarted(ClipDescription desc) {
        return DndLogic.shouldAcceptDragStart(extractMimes(desc));
    }

    public static void onDragEntered(int winId, float x, float y, ClipDescription desc) {
        if (winId <= 0 || WaylandServer.isX11Window(winId)) return;
        WaylandServer.dndEnter(winId, x, y, DndLogic.inferHoverMimes(extractMimes(desc)));
    }

    public static void onDragLocation(int winId, int timeMs, float x, float y) {
        if (winId <= 0 || WaylandServer.isX11Window(winId)) return;
        WaylandServer.dndMotion(winId, timeMs, x, y);
    }

    public static void onDragExited(int winId) {
        if (winId > 0) WaylandServer.dndLeave(winId);
    }

    public static void registerActiveBatchDir(File stageDir) {
        if (stageDir != null) ACTIVE_BATCH_DIRS.add(stageDir.getAbsolutePath());
    }

    public static void unregisterActiveBatchDir(File stageDir) {
        if (stageDir != null) ACTIVE_BATCH_DIRS.remove(stageDir.getAbsolutePath());
    }

    public static String sanitizeCastFileName(String decodedName, String rawMime, String fallbackStem) {
        return DndLogic.ensureFileExtension(
            decodedName, rawMime, MimeTypeMap.getSingleton()::getExtensionFromMimeType, fallbackStem);
    }

    /**
     * Prunes older staged batches (preserving {@code stageDir}), builds file drop payloads
     * (including dual {@code text/uri-list} + {@code image/*} offer for single image drops),
     * and delivers synchronously to a Wayland or X11 window.
     */
    public static boolean deliverCastDrop(String instId, int winId, boolean isX11,
                                          String title, String appId,
                                          float waylandPx, float waylandPy,
                                          float logicalX, float logicalY, int logicalW, int logicalH,
                                          File dndRoot, File stageDir,
                                          List<File> hostFiles, List<String> guestPaths, List<String> rawMimes) {
        if (winId <= 0 || hostFiles == null || guestPaths == null || guestPaths.isEmpty()) return false;
        if (dndRoot != null && stageDir != null) {
            pruneStagedBatches(dndRoot, stageDir);
        }
        File singleImageHostFile = null;
        String singleImageMime = null;
        if (guestPaths.size() == 1 && hostFiles.size() == 1) {
            File hf = hostFiles.get(0);
            if (isSafeRegularChild(hf, stageDir)) {
                String normMime = (rawMimes != null && !rawMimes.isEmpty())
                    ? DndLogic.normalizeMime(rawMimes.get(0)) : "";
                String imgMime = inferConcreteImageMime(normMime, hf.getName());
                if (imgMime == null) {
                    imgMime = sniffRasterImageMime(hf);
                }
                if (imgMime != null) {
                    singleImageHostFile = hf;
                    singleImageMime = imgMime;
                }
            }
        }
        List<DndLogic.PayloadEntry> entries = DndLogic.buildFileDropPayloads(
            guestPaths, singleImageHostFile, singleImageMime);
        if (entries.isEmpty()) return false;
        if (isX11) {
            List<String> socks = LinuxService.xwaylandSocketPathsForInstance(instId);
            int lw = logicalW > 0 ? logicalW : 1280;
            int lh = logicalH > 0 ? logicalH : 720;
            return X11DndBridge.performDrop(socks, title, appId, logicalX, logicalY, lw, lh, entries);
        }
        return WaylandServer.dndDrop(winId, waylandPx, waylandPy, entries);
    }

    private static boolean isSafeRegularChild(File file, File parentDir) {
        if (file == null || parentDir == null) return false;
        try {
            StructStat dirSt = Os.lstat(parentDir.getPath());
            if (OsConstants.S_ISLNK(dirSt.st_mode) || !OsConstants.S_ISDIR(dirSt.st_mode)) return false;
            StructStat fileSt = Os.lstat(file.getPath());
            if (OsConstants.S_ISLNK(fileSt.st_mode) || !OsConstants.S_ISREG(fileSt.st_mode) || fileSt.st_size <= 0L) {
                return false;
            }
            File canonParent = parentDir.getCanonicalFile();
            File canonFile = file.getCanonicalFile();
            return canonParent.equals(canonFile.getParentFile());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String sniffRasterImageMime(File f) {
        byte[] hdr = new byte[32];
        int n = 0;
        FileDescriptor fd = null;
        try {
            fd = Os.open(f.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L) return null;
            n = Os.read(fd, hdr, 0, hdr.length);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
        if (n <= 0) return null;
        String detected = ClipboardLogic.detectImageMime(hdr, n);
        if ("image/png".equals(detected) || "image/jpeg".equals(detected)
            || "image/webp".equals(detected) || "image/gif".equals(detected)
            || "image/bmp".equals(detected)) {
            return detected;
        }
        return null;
    }

    public static boolean onDrop(WaylandActivity act, int winId, float x, float y,
                          int viewW, int viewH, DragEvent event) {
        if (act == null || event == null || winId <= 0) {
            if (winId > 0) WaylandServer.dndLeave(winId);
            return false;
        }
        ClipData clip = event.getClipData();
        if (clip == null || clip.getItemCount() == 0) {
            WaylandServer.dndLeave(winId);
            return false;
        }

        /* Must request DragAndDropPermissions and snapshot ClipData synchronously inside ACTION_DROP. */
        DragAndDropPermissions perms = null;
        try {
            perms = act.requestDragAndDropPermissions(event);
        } catch (Throwable t) {
            Log.w(TAG, "requestDragAndDropPermissions failed: " + t.getMessage());
        }

        ClipDescription desc = clip.getDescription();
        if (desc == null) desc = event.getClipDescription();
        String[] clipMimes = extractMimes(desc);

        int count = clip.getItemCount();
        List<ClipItem> items = new ArrayList<>(count);
        boolean hasUris = false;
        boolean hasText = false;
        for (int i = 0; i < count; i++) {
            ClipData.Item it = clip.getItemAt(i);
            if (it == null) continue;
            Uri uri = it.getUri();
            CharSequence cs = it.getText();
            String text = cs != null ? cs.toString() : null;
            String html = it.getHtmlText();
            String coerce = null;
            if (uri == null && (text == null || text.isEmpty())) {
                try {
                    CharSequence coerced = it.coerceToText(act);
                    if (coerced != null && coerced.length() > 0) coerce = coerced.toString();
                } catch (Throwable ignored) {}
            }
            if (uri != null) hasUris = true;
            if ((text != null && !text.isEmpty()) || (html != null && !html.isEmpty())
                || (coerce != null && !coerce.isEmpty())) {
                hasText = true;
            }
            items.add(new ClipItem(uri, text, html, coerce));
        }

        if (!hasUris && !hasText) {
            releasePerms(perms);
            WaylandServer.dndLeave(winId);
            return false;
        }

        String instId = WaylandServer.resolveInstanceIdForWindow(winId);
        int clientPid = WaylandServer.clientPid(winId);
        boolean isX11 = WaylandServer.isX11Window(winId);
        String title = WaylandServer.windowTitle(winId);
        String appId = WaylandServer.windowAppId(winId);
        DropSnapshot snap = new DropSnapshot(
            act.getApplicationContext(), new WeakReference<>(act),
            winId, x, y, viewW, viewH, instId, clientPid, isX11, title, appId, clipMimes, items, hasUris);

        final DragAndDropPermissions dropPerms = perms;
        DND_EXEC.execute(() -> deliverDrop(snap, dropPerms));
        return true;
    }

    private static void deliverDrop(DropSnapshot snap, DragAndDropPermissions perms) {
        File stageDir = null;
        String stageKey = null;
        boolean delivered = false;
        String instId = snap.instId;
        try {
            if ((instId == null || instId.isEmpty()) && snap.clientPid > 0) {
                instId = LinuxService.instanceIdForPid(snap.clientPid);
            }
            if (instId == null || instId.isEmpty()) {
                instId = LinuxService.soleRunningInstanceId();
            }
            File rtDir = LinuxService.sessionRtDir(instId);
            String[] binds = LinuxService.sessionBinds(instId);
            List<DndLogic.PayloadEntry> entries;
            boolean usedStagedCopy = false;
            boolean hasNonImageStaged = false;
            int fileCount = 0;

            if (snap.hasUris) {
                List<Uri> uris = new ArrayList<>();
                for (ClipItem item : snap.items) {
                    if (item.uri != null) uris.add(item.uri);
                }
                ContentResolver cr = snap.appCtx.getContentResolver();
                List<String> guestPaths = new ArrayList<>(uris.size());
                File singleImageHostFile = null;
                String singleImageMime = null;
                String batchId = null;
                File dndRoot = rtDir != null ? new File(rtDir, "dnd") : null;

                int idx = 0;
                for (Uri uri : uris) {
                    idx++;
                    String mime = resolveUriMime(cr, uri, snap.clipMimes);
                    SafPathResolver.DirectMatch direct = SafPathResolver.resolveDirectFile(uri, binds);
                    File hostFile;
                    String guestPath;
                    if (direct != null) {
                        hostFile = direct.hostFile;
                        guestPath = direct.guestPath;
                    } else {
                        if (dndRoot == null) continue;
                        if (stageDir == null) {
                            batchId = System.currentTimeMillis() + "-" + BATCH_SEQ.getAndIncrement();
                            stageDir = new File(dndRoot, batchId);
                            stageKey = stageDir.getAbsolutePath();
                            ACTIVE_BATCH_DIRS.add(stageKey);
                            if (!stageDir.mkdirs() && !stageDir.isDirectory()) {
                                Log.w(TAG, "Failed to create DnD stage dir: " + stageDir);
                                break;
                            }
                        }
                        String rawName = SafPathResolver.queryDisplayName(cr, uri);
                        String baseName = DndLogic.ensureFileExtension(
                            rawName, mime, MimeTypeMap.getSingleton()::getExtensionFromMimeType, "drop-" + idx);
                        File dest = SafPathResolver.uniqueChild(stageDir, baseName);
                        if (!copyUriToFile(cr, uri, dest)) continue;
                        hostFile = dest;
                        guestPath = GUEST_DND_DIR + "/" + batchId + "/" + dest.getName();
                        usedStagedCopy = true;
                        if (!mime.startsWith("image/") && inferConcreteImageMime(mime, dest.getName()) == null) {
                            hasNonImageStaged = true;
                        }
                    }
                    guestPaths.add(guestPath);
                    if (uris.size() == 1) {
                        String imgMime = inferConcreteImageMime(mime, hostFile.getName());
                        if (imgMime != null) {
                            singleImageHostFile = hostFile;
                            singleImageMime = imgMime;
                        }
                    }
                }

                if (stageDir != null && !usedStagedCopy) {
                    PosixFs.deleteRecursive(stageDir);
                    stageDir = null;
                }
                if (dndRoot != null && usedStagedCopy) {
                    pruneStagedBatches(dndRoot, stageDir);
                }
                fileCount = guestPaths.size();
                entries = DndLogic.buildFileDropPayloads(guestPaths, singleImageHostFile, singleImageMime);
            } else {
                StringBuilder plainSb = new StringBuilder();
                StringBuilder htmlSb = new StringBuilder();
                for (ClipItem item : snap.items) {
                    String p = (item.text != null && !item.text.isEmpty()) ? item.text : item.coerceText;
                    if (p != null && !p.isEmpty()) {
                        if (plainSb.length() > 0) plainSb.append('\n');
                        plainSb.append(p);
                    }
                    if (item.htmlText != null && !item.htmlText.isEmpty()) {
                        if (htmlSb.length() > 0) htmlSb.append('\n');
                        htmlSb.append(item.htmlText);
                    }
                }
                entries = DndLogic.buildTextDropPayloads(plainSb.toString(), htmlSb.toString());
            }

            if (entries.isEmpty()) {
                WaylandServer.dndLeave(snap.winId);
                delivered = true;
                AppLogStore.append(instId, AppLogStore.CAT_EVENT, "dnd", "Drop failed: unable to read dropped content");
                showToast(snap.actRef, I18n.t(S.dnd_err_read_drop));
                return;
            }

            boolean ok;
            if (snap.isX11) {
                List<String> socks = LinuxService.xwaylandSocketPathsForInstance(instId);
                ok = X11DndBridge.performDrop(socks, snap.title, snap.appId,
                    snap.x, snap.y, snap.viewW, snap.viewH, entries);
            } else {
                ok = WaylandServer.dndDrop(snap.winId, snap.x, snap.y, entries);
            }
            delivered = true;

            String targetKind = snap.isX11 ? "X11" : "Wayland";
            String summary = snap.hasUris
                ? (fileCount + " file(s)" + (usedStagedCopy ? ", staged copy" : ""))
                : "text";
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, "dnd",
                (ok ? "Drop delivered" : "Drop not accepted") + " (" + targetKind + ", " + summary + ")");

            if (!ok) {
                showToast(snap.actRef, I18n.t(S.dnd_err_not_accepted));
            } else if (hasNonImageStaged && !DndLogic.isFileManagerTarget(snap.appId, snap.title)) {
                showToast(snap.actRef, I18n.t(S.dnd_toast_staged_copy));
            }
        } catch (Throwable t) {
            Log.w(TAG, "DnD delivery failed: " + t.getMessage(), t);
            if (!delivered) WaylandServer.dndLeave(snap.winId);
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, "dnd", "Drop exception: " + t.getMessage());
            showToast(snap.actRef, I18n.t(S.dnd_err_not_accepted));
        } finally {
            if (stageKey != null) ACTIVE_BATCH_DIRS.remove(stageKey);
            releasePerms(perms);
        }
    }

    private static String resolveUriMime(ContentResolver cr, Uri uri, String[] clipMimes) {
        String raw = null;
        try {
            raw = cr.getType(uri);
        } catch (Throwable ignored) {}
        String norm = DndLogic.normalizeMime(raw);
        if (!norm.isEmpty() && norm.indexOf('*') < 0) return norm;
        if (clipMimes != null) {
            for (String cm : clipMimes) {
                String m = DndLogic.normalizeMime(cm);
                if (!m.isEmpty() && m.indexOf('*') < 0
                    && !m.startsWith("application/vnd.android.")
                    && !"text/vnd.android.intent".equals(m)) {
                    return m;
                }
            }
        }
        return norm;
    }

    private static String inferConcreteImageMime(String normMime, String fileName) {
        if (normMime != null && normMime.startsWith("image/") && normMime.length() > 6 && normMime.indexOf('*') < 0) {
            return normMime;
        }
        if (fileName == null) return null;
        String lo = fileName.toLowerCase(Locale.US);
        if (lo.endsWith(".png")) return "image/png";
        if (lo.endsWith(".jpg") || lo.endsWith(".jpeg")) return "image/jpeg";
        if (lo.endsWith(".webp")) return "image/webp";
        if (lo.endsWith(".gif")) return "image/gif";
        if (lo.endsWith(".bmp")) return "image/bmp";
        return null;
    }

    private static boolean copyUriToFile(ContentResolver cr, Uri uri, File dest) {
        boolean ok = false;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) return false;
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
                byte[] buf = new byte[65536];
                long total = 0L;
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_SINGLE_FILE_BYTES) {
                        Log.w(TAG, "DnD file exceeds limit (" + MAX_SINGLE_FILE_BYTES + "B): " + dest.getName());
                        return false;
                    }
                    out.write(buf, 0, n);
                }
                out.flush();
                ok = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "DnD stage copy failed: " + t.getMessage());
            return false;
        } finally {
            if (!ok) dest.delete();
        }
        return true;
    }

    private static void pruneStagedBatches(File dndRoot, File keepDir) {
        if (dndRoot == null) return;
        synchronized (PRUNE_LOCK) {
            try {
                StructStat st = Os.lstat(dndRoot.getPath());
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) return;
            } catch (Throwable ignored) {
                return;
            }
            File[] children = dndRoot.listFiles();
            if (children == null || children.length == 0) return;
            String keepPath = keepDir != null ? keepDir.getAbsolutePath() : null;
            List<BatchInfo> evictable = new ArrayList<>(children.length);
            int totalCount = 0;
            long totalBytes = 0L;
            for (File child : children) {
                long sz = PosixFs.dirSizeNoFollow(child);
                totalCount++;
                totalBytes += sz;
                String abs = child.getAbsolutePath();
                if (abs.equals(keepPath) || ACTIVE_BATCH_DIRS.contains(abs)) continue;
                evictable.add(new BatchInfo(child, child.lastModified(), sz));
            }
            if (totalCount <= MAX_STAGED_BATCHES && totalBytes <= MAX_STAGED_BYTES) return;
            evictable.sort(Comparator.comparingLong((BatchInfo b) -> b.mtime)
                .thenComparing(b -> b.dir.getName()));
            for (BatchInfo b : evictable) {
                if (totalCount <= MAX_STAGED_BATCHES && totalBytes <= MAX_STAGED_BYTES) break;
                PosixFs.deleteRecursive(b.dir);
                totalCount--;
                totalBytes -= b.bytes;
            }
        }
    }

    private static void releasePerms(DragAndDropPermissions perms) {
        if (perms != null) {
            try { perms.release(); } catch (Throwable ignored) {}
        }
    }

    private static void showToast(WeakReference<WaylandActivity> actRef, String msg) {
        MAIN.post(() -> {
            WaylandActivity a = actRef.get();
            if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                Toast.makeText(a, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
