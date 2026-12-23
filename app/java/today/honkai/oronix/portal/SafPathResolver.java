package today.honkai.oronix.portal;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import today.honkai.oronix.OronixDocumentsProvider;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Shared SAF / direct-file path resolution, display-name query, and collision-safe staging file
 * utilities used by both {@link PortalFileChooser} and {@link DndBridge}.
 */
public final class SafPathResolver {
    static final String EXT_STORAGE_AUTHORITY = "com.android.externalstorage.documents";

    public static final class DirectMatch {
        public final File hostFile;
        public final String guestPath;

        public DirectMatch(File hostFile, String guestPath) {
            this.hostFile = hostFile;
            this.guestPath = guestPath;
        }
    }

    private SafPathResolver() {}

    /**
     * Resolves a readable regular host file from a {@code file://} URI or a SAF
     * {@code com.android.externalstorage.documents} URI into an active bind-mounted guest path.
     */
    public static DirectMatch resolveDirectFile(Uri uri, String[] binds) {
        if (uri == null || binds == null || binds.length == 0) return null;
        String scheme = uri.getScheme();
        try {
            if ("file".equals(scheme)) {
                String path = uri.getPath();
                if (path == null || path.isEmpty() || path.charAt(0) != '/' || path.indexOf('\0') >= 0) {
                    return null;
                }
                for (String seg : path.split("/")) {
                    if ("..".equals(seg)) return null;
                }
                File f = new File(path);
                if (!OsConstants.S_ISREG(Os.lstat(f.getPath()).st_mode)) return null;
                File canon = f.getCanonicalFile();
                if (!canon.isFile() || !canon.canRead()) return null;
                String guest = DbusCodec.mapHostToGuest(canon.getAbsolutePath(), binds);
                if (guest == null) guest = DbusCodec.mapHostToGuest(f.getAbsolutePath(), binds);
                return guest != null ? new DirectMatch(canon, guest) : null;
            }
            if ("content".equals(scheme) && EXT_STORAGE_AUTHORITY.equals(uri.getAuthority())) {
                return resolveExternalStorage(uri, binds, false, false);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Resolves a SAF document/tree URI (either {@link OronixDocumentsProvider} or Android primary
     * external storage) directly to a guest path when accessible without copying.
     */
    static String resolveDirectGuestPath(Context ctx, String instanceId, Uri uri, String[] binds,
                                         boolean directory, boolean needWrite) {
        if (uri == null) return null;
        String auth = uri.getAuthority();
        if (OronixDocumentsProvider.AUTHORITY.equals(auth)) {
            if (ctx == null || instanceId == null || instanceId.isEmpty()) return null;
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
        if (EXT_STORAGE_AUTHORITY.equals(auth)) {
            DirectMatch match = resolveExternalStorage(uri, binds, directory, needWrite);
            return match != null ? match.guestPath : null;
        }
        return null;
    }

    static DirectMatch resolveExternalStorage(Uri uri, String[] binds, boolean directory, boolean needWrite) {
        if (uri == null || binds == null || binds.length == 0) return null;
        if (!EXT_STORAGE_AUTHORITY.equals(uri.getAuthority())) return null;
        try {
            String docId = directory ? DocumentsContract.getTreeDocumentId(uri)
                : DocumentsContract.getDocumentId(uri);
            if (docId == null || !docId.startsWith("primary:")) return null;
            String rel = docId.substring(8);
            if ((!directory && rel.isEmpty()) || rel.indexOf('\0') >= 0) return null;
            for (String seg : rel.split("/")) {
                if ("..".equals(seg)) return null;
            }
            File extRoot = Environment.getExternalStorageDirectory();
            File hostFile = rel.isEmpty() ? extRoot : new File(extRoot, rel);
            String rootCanon = extRoot.getCanonicalPath();
            File hostCanonFile = hostFile.getCanonicalFile();
            String hostCanon = hostCanonFile.getPath();
            if (!hostCanon.equals(rootCanon) && !hostCanon.startsWith(rootCanon + "/")) return null;
            /* On API 30+, scoped-storage FUSE reports canRead()=true for directories whose entries are hidden. */
            boolean hasAllFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
            if (directory) {
                if (!hasAllFiles || !hostCanonFile.isDirectory() || !hostCanonFile.canRead()) return null;
            } else if (needWrite) {
                boolean ok = (hostCanonFile.isFile() && hostCanonFile.canWrite())
                    || (hasAllFiles && !hostCanonFile.exists() && hostCanonFile.getParentFile() != null
                        && hostCanonFile.getParentFile().canWrite());
                if (!ok) return null;
            } else {
                if (!hostCanonFile.isFile() || !hostCanonFile.canRead()) return null;
            }
            String guest = DbusCodec.mapHostToGuest(hostFile.getAbsolutePath(), binds);
            if (guest == null) guest = DbusCodec.mapHostToGuest(hostCanon, binds);
            return guest != null ? new DirectMatch(hostCanonFile, guest) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Queries {@link OpenableColumns#DISPLAY_NAME} for a {@code content://} URI, falling back to last path segment. */
    public static String queryDisplayName(ContentResolver cr, Uri uri) {
        if (uri == null) return null;
        if (cr != null && "content".equals(uri.getScheme())) {
            try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) {
                        String s = c.getString(idx);
                        if (s != null && !s.trim().isEmpty()) return s;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return uri.getLastPathSegment();
    }

    static String querySanitizedDisplayName(ContentResolver cr, Uri uri, String fallback) {
        return DbusCodec.sanitizeFileName(queryDisplayName(cr, uri), fallback);
    }

    /** Returns a non-existing child file inside {@code dir}, appending {@code -1..-999} or timestamp on collision. */
    public static File uniqueChild(File dir, String name) {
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
}
