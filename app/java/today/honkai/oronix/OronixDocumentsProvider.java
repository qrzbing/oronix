package today.honkai.oronix;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.portal.DocumentsLogic;

/**
 * Zero-permission Storage Access Framework DocumentsProvider exposing each installed
 * Oronix instance's home directory (~) safely without following symlinks, exposing
 * special files, or exposing ~/.ssh private keys.
 */
public final class OronixDocumentsProvider extends DocumentsProvider {
    public static final String AUTHORITY = "today.honkai.oronix.documents";

    private static final long MAX_THUMB_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_CREATE_COLLISIONS = 999;

    private static final String[] DEFAULT_ROOT_PROJECTION = {
        DocumentsContract.Root.COLUMN_ROOT_ID,
        DocumentsContract.Root.COLUMN_MIME_TYPES,
        DocumentsContract.Root.COLUMN_FLAGS,
        DocumentsContract.Root.COLUMN_ICON,
        DocumentsContract.Root.COLUMN_TITLE,
        DocumentsContract.Root.COLUMN_SUMMARY,
        DocumentsContract.Root.COLUMN_DOCUMENT_ID,
        DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        DocumentsContract.Root.COLUMN_CAPACITY_BYTES,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_FLAGS,
        DocumentsContract.Document.COLUMN_SIZE,
    };

    public static final class ResolvedDoc {
        final String docId;
        public final Uri uri;
        public final String mimeType;
        public final String displayName;

        public ResolvedDoc(String docId, Uri uri, String mimeType, String displayName) {
            this.docId = docId;
            this.uri = uri;
            this.mimeType = mimeType;
            this.displayName = displayName;
        }
    }

    private static final class HomeInfo {
        final Instance inst;
        final File rootfs;
        final File homeDir;
        final String homeCanon;

        HomeInfo(Instance inst, File rootfs, File homeDir, String homeCanon) {
            this.inst = inst;
            this.rootfs = rootfs;
            this.homeDir = homeDir;
            this.homeCanon = homeCanon;
        }
    }

    private static final class DocHandle {
        final HomeInfo home;
        final DocumentsLogic.ParsedDocId parsed;
        final File file;
        final StructStat lstat;

        DocHandle(HomeInfo home, DocumentsLogic.ParsedDocId parsed, File file, StructStat lstat) {
            this.home = home;
            this.parsed = parsed;
            this.file = file;
            this.lstat = lstat;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) throws FileNotFoundException {
        Context ctx = getContext();
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        if (ctx == null) return result;

        for (Instance inst : InstanceStore.list(ctx)) {
            HomeInfo home = resolveHomeDir(inst);
            if (home == null) continue;
            String rootDoc = DocumentsLogic.rootDocId(inst.id);
            if (rootDoc == null) continue;

            long avail = -1L;
            long cap = -1L;
            try {
                StatFs sf = new StatFs(home.homeCanon);
                avail = sf.getAvailableBytes();
                cap = sf.getTotalBytes();
            } catch (Throwable ignored) {}

            String title = (inst.name != null && !inst.name.isEmpty()) ? inst.name : inst.id;
            MatrixCursor.RowBuilder row = result.newRow();
            row.add(DocumentsContract.Root.COLUMN_ROOT_ID, inst.id);
            row.add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, rootDoc);
            row.add(DocumentsContract.Root.COLUMN_TITLE, title);
            row.add(DocumentsContract.Root.COLUMN_SUMMARY, "Oronix · " + inst.effectiveHome());
            row.add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher);
            row.add(DocumentsContract.Root.COLUMN_MIME_TYPES, "*/*");
            row.add(DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_LOCAL_ONLY
                    | DocumentsContract.Root.FLAG_SUPPORTS_CREATE
                    | DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD);
            if (avail >= 0) row.add(DocumentsContract.Root.COLUMN_AVAILABLE_BYTES, avail);
            if (cap >= 0) row.add(DocumentsContract.Root.COLUMN_CAPACITY_BYTES, cap);
        }

        result.setNotificationUri(ctx.getContentResolver(), DocumentsContract.buildRootsUri(AUTHORITY));
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        DocHandle doc = resolveDoc(requireProviderContext(), documentId);
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        addDocumentRow(result, doc);
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        Context ctx = requireProviderContext();
        DocHandle parent = resolveDoc(ctx, parentDocumentId);
        if (!OsConstants.S_ISDIR(parent.lstat.st_mode)) {
            throw new FileNotFoundException("Not a directory");
        }

        MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        String[] names = parent.file.list();
        if (names != null && names.length > 0) {
            List<DocHandle> children = new ArrayList<>(names.length);
            String parentId = parent.parsed.docId();
            for (String name : names) {
                String childId = DocumentsLogic.childDocId(parentId, name);
                if (childId == null) continue;
                try {
                    DocHandle child = resolveDocInHome(parent.home, childId);
                    if (child != null) children.add(child);
                } catch (Throwable ignored) {}
            }
            children.sort((a, b) -> {
                boolean ad = OsConstants.S_ISDIR(a.lstat.st_mode);
                boolean bd = OsConstants.S_ISDIR(b.lstat.st_mode);
                if (ad != bd) return ad ? -1 : 1;
                int cmp = a.file.getName().compareToIgnoreCase(b.file.getName());
                return cmp != 0 ? cmp : a.file.getName().compareTo(b.file.getName());
            });
            for (DocHandle child : children) {
                addDocumentRow(result, child);
            }
        }

        result.setNotificationUri(ctx.getContentResolver(),
            DocumentsContract.buildChildDocumentsUri(AUTHORITY, parent.parsed.docId()));
        return result;
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        DocHandle doc = resolveDoc(requireProviderContext(), documentId);
        if (OsConstants.S_ISDIR(doc.lstat.st_mode)) {
            return DocumentsContract.Document.MIME_TYPE_DIR;
        }
        return inferMime(doc.file.getName());
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        return DocumentsLogic.isChildDocId(parentDocumentId, documentId);
    }

    @Override
    public DocumentsContract.Path findDocumentPath(String parentDocumentId, String childDocumentId)
            throws FileNotFoundException {
        Context ctx = requireProviderContext();
        DocHandle child = resolveDoc(ctx, childDocumentId);
        if (parentDocumentId != null) {
            resolveDoc(ctx, parentDocumentId);
        }
        List<String> path = DocumentsLogic.ancestorDocIds(parentDocumentId, child.parsed.docId());
        if (path == null) {
            throw new FileNotFoundException("Document is not a descendant");
        }
        return new DocumentsContract.Path(parentDocumentId == null ? child.parsed.instanceId : null, path);
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        Context ctx = requireProviderContext();
        DocHandle doc = resolveDoc(ctx, documentId);
        if (!OsConstants.S_ISREG(doc.lstat.st_mode)) {
            throw new FileNotFoundException("Not a regular file");
        }
        String parentId = DocumentsLogic.parentDocId(doc.parsed.docId());
        if (parentId == null) {
            throw new FileNotFoundException("Missing parent directory");
        }
        DocHandle parent = resolveDocInHome(doc.home, parentId);
        if (parent == null || !OsConstants.S_ISDIR(parent.lstat.st_mode)) {
            throw new FileNotFoundException("Unsafe parent directory");
        }

        int pfdMode;
        try {
            pfdMode = ParcelFileDescriptor.parseMode(mode != null ? mode : "r");
        } catch (IllegalArgumentException e) {
            throw fileNotFound("Invalid mode", e);
        }
        int osFlags = toPosixOpenFlags(pfdMode);

        FileDescriptor raw = null;
        try {
            raw = Os.open(doc.file.getPath(), osFlags, 0644);
            StructStat fst = Os.fstat(raw);
            if (!OsConstants.S_ISREG(fst.st_mode)) {
                throw new FileNotFoundException("Opened target is not a regular file");
            }
            return ParcelFileDescriptor.dup(raw);
        } catch (ErrnoException e) {
            throw fileNotFound("Failed to open document", e);
        } catch (IOException e) {
            throw fileNotFound("Failed to duplicate descriptor", e);
        } finally {
            if (raw != null) {
                try { Os.close(raw); } catch (ErrnoException ignored) {}
            }
        }
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        Context ctx = requireProviderContext();
        DocHandle parent = resolveDoc(ctx, parentDocumentId);
        if (!OsConstants.S_ISDIR(parent.lstat.st_mode)) {
            throw new FileNotFoundException("Parent is not a directory");
        }

        boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType);
        String baseName = DocumentsLogic.sanitizeNewFileName(
            displayName, mimeType, OronixDocumentsProvider::extFromMime);
        if (baseName == null) {
            throw new FileNotFoundException("Invalid display name");
        }

        String parentId = parent.parsed.docId();
        for (int attempt = 0; attempt <= MAX_CREATE_COLLISIONS; attempt++) {
            String candName = attempt == 0 ? baseName : DocumentsLogic.numberedFileName(baseName, attempt);
            String childId = DocumentsLogic.childDocId(parentId, candName);
            if (childId == null) {
                throw new FileNotFoundException("Invalid or protected target name");
            }
            File target = new File(parent.file, candName);
            try {
                if (isDir) {
                    Os.mkdir(target.getPath(), 0755);
                } else {
                    FileDescriptor fd = Os.open(target.getPath(),
                        OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_WRONLY
                            | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                        0644);
                    try { Os.close(fd); } catch (ErrnoException ignored) {}
                }
                notifyChildrenChanged(ctx, parentId);
                return childId;
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EEXIST) continue;
                throw fileNotFound("Failed to create document", e);
            }
        }
        throw new FileNotFoundException("Too many filename collisions");
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        Context ctx = requireProviderContext();
        DocHandle doc = resolveDoc(ctx, documentId);
        if (doc.parsed.isRoot()) {
            throw new FileNotFoundException("Cannot delete root directory");
        }
        String docId = doc.parsed.docId();
        String parentId = DocumentsLogic.parentDocId(docId);

        if (OsConstants.S_ISDIR(doc.lstat.st_mode)) {
            PosixFs.deleteRecursive(doc.file);
            if (pathExistsLstat(doc.file)) {
                throw new FileNotFoundException("Failed to delete directory");
            }
        } else {
            try {
                Os.remove(doc.file.getPath());
            } catch (ErrnoException e) {
                throw fileNotFound("Failed to delete file", e);
            }
        }

        revokeDocumentPermission(docId);
        if (parentId != null) notifyChildrenChanged(ctx, parentId);
    }

    @Override
    public void removeDocument(String documentId, String parentDocumentId) throws FileNotFoundException {
        if (parentDocumentId != null && !DocumentsLogic.isChildDocId(parentDocumentId, documentId)) {
            throw new FileNotFoundException("Document is not a child of parent");
        }
        deleteDocument(documentId);
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        Context ctx = requireProviderContext();
        DocHandle doc = resolveDoc(ctx, documentId);
        if (doc.parsed.isRoot()) {
            throw new FileNotFoundException("Cannot rename root directory");
        }
        String parentId = DocumentsLogic.parentDocId(doc.parsed.docId());
        if (parentId == null) {
            throw new FileNotFoundException("Invalid parent directory");
        }

        String newName = DocumentsLogic.sanitizeNewFileName(displayName, null, null);
        if (newName == null) {
            throw new FileNotFoundException("Invalid target name");
        }
        String newDocId = DocumentsLogic.childDocId(parentId, newName);
        if (newDocId == null) {
            throw new FileNotFoundException("Invalid or protected target name");
        }
        if (newDocId.equals(doc.parsed.docId())) {
            return newDocId;
        }

        File parentDir = doc.file.getParentFile();
        if (parentDir == null) {
            throw new FileNotFoundException("Missing parent directory");
        }
        File dst = new File(parentDir, newName);
        if (pathExistsLstat(dst)) {
            throw new FileNotFoundException("Target already exists");
        }

        try {
            Os.rename(doc.file.getPath(), dst.getPath());
        } catch (ErrnoException e) {
            throw fileNotFound("Failed to rename document", e);
        }
        notifyChildrenChanged(ctx, parentId);
        return newDocId;
    }

    @Override
    public AssetFileDescriptor openDocumentThumbnail(String documentId, Point sizeHint, CancellationSignal signal)
            throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        Context ctx = requireProviderContext();
        DocHandle doc = resolveDoc(ctx, documentId);
        if (!OsConstants.S_ISREG(doc.lstat.st_mode)) {
            throw new FileNotFoundException("Not a regular file");
        }
        String mime = inferMime(doc.file.getName());
        if (!DocumentsLogic.isThumbnailSupported(mime)) {
            throw new FileNotFoundException("Thumbnail not supported for " + mime);
        }
        if (doc.lstat.st_size <= 0 || doc.lstat.st_size > MAX_THUMB_BYTES) {
            throw new FileNotFoundException("File size unsuitable for thumbnail");
        }

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (ParcelFileDescriptor pfd1 = openReadOnlyNoFollow(doc.file, MAX_THUMB_BYTES);
             InputStream in1 = new ParcelFileDescriptor.AutoCloseInputStream(pfd1)) {
            BitmapFactory.decodeStream(in1, null, bounds);
        } catch (IOException e) {
            throw fileNotFound("Failed to read image bounds", e);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new FileNotFoundException("Invalid image dimensions");
        }

        if (signal != null) signal.throwIfCanceled();
        int targetW = (sizeHint != null && sizeHint.x > 0) ? sizeHint.x : 256;
        int targetH = (sizeHint != null && sizeHint.y > 0) ? sizeHint.y : 256;
        int sample = DocumentsLogic.computeThumbnailInSampleSize(
            bounds.outWidth, bounds.outHeight, targetW, targetH);

        BitmapFactory.Options decOpts = new BitmapFactory.Options();
        decOpts.inSampleSize = sample;
        decOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (ParcelFileDescriptor pfd2 = openReadOnlyNoFollow(doc.file, MAX_THUMB_BYTES);
             InputStream in2 = new ParcelFileDescriptor.AutoCloseInputStream(pfd2)) {
            bmp = BitmapFactory.decodeStream(in2, null, decOpts);
        } catch (IOException e) {
            throw fileNotFound("Failed to decode thumbnail", e);
        }
        if (bmp == null) {
            throw new FileNotFoundException("Unable to decode image");
        }

        File thumbDir = new File(ctx.getCacheDir(), "doc-thumbs");
        thumbDir.mkdirs();
        File tmp = null;
        try {
            tmp = File.createTempFile("thumb-", ".tmp", thumbDir);
            Bitmap.CompressFormat fmt = bmp.hasAlpha() ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            int quality = bmp.hasAlpha() ? 100 : 82;
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                if (!bmp.compress(fmt, quality, fos)) {
                    throw new FileNotFoundException("Failed to compress thumbnail");
                }
            }
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
            return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
        } catch (IOException e) {
            throw fileNotFound("Failed to prepare thumbnail descriptor", e);
        } finally {
            bmp.recycle();
            if (tmp != null) tmp.delete();
        }
    }

    /* ======================== STATIC HELPERS ======================== */

    public static void notifyRootsChanged(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().getContentResolver()
                .notifyChange(DocumentsContract.buildRootsUri(AUTHORITY), null);
        } catch (Throwable ignored) {}
    }

    public static ResolvedDoc resolveGuestFileToDocUri(Context ctx, Instance inst, String guestPath) {
        if (inst == null || guestPath == null || !guestPath.startsWith("/")) return null;
        HomeInfo home = resolveHomeDir(inst);
        if (home == null) return null;

        File rootfs = home.rootfs;
        String resolvedGuest = GuestConfigLogic.resolveVirtualPath(guestPath, vp -> {
            File f = "/".equals(vp) ? rootfs : new File(rootfs, vp.substring(1));
            try {
                int mode = Os.lstat(f.getPath()).st_mode;
                if (OsConstants.S_ISLNK(mode)) return Os.readlink(f.getPath());
            } catch (Throwable ignored) {}
            return null;
        });
        if (resolvedGuest == null) return null;

        String relPath = DocumentsLogic.guestPathToHomeRelPath(resolvedGuest, inst.effectiveHome());
        if (relPath == null) return null;
        String docId = DocumentsLogic.encodeDocId(inst.id, relPath);
        if (docId == null) return null;

        DocHandle doc = resolveDocInHome(home, docId);
        if (doc == null || !OsConstants.S_ISREG(doc.lstat.st_mode)) return null;

        Uri uri = DocumentsContract.buildDocumentUri(AUTHORITY, docId);
        String displayName = doc.file.getName();
        String mime = inferMime(displayName);
        return new ResolvedDoc(docId, uri, mime, displayName);
    }

    /**
     * Verifies a parsed docId against an instance's home directory for PortalBridge's
     * same-instance direct path fast path. Returns the verified host File or null.
     */
    public static File resolveVerifiedHostFile(Instance inst, DocumentsLogic.ParsedDocId parsed,
                                        boolean directory, boolean needWrite) {
        if (inst == null || parsed == null || !inst.id.equals(parsed.instanceId)) return null;
        HomeInfo home = resolveHomeDir(inst);
        if (home == null) return null;
        DocHandle doc = resolveDocInHome(home, parsed.docId());
        if (doc == null) return null;
        if (directory) {
            if (!OsConstants.S_ISDIR(doc.lstat.st_mode) || !doc.file.canRead()) return null;
            return doc.file;
        }
        if (!OsConstants.S_ISREG(doc.lstat.st_mode)) return null;
        if (needWrite ? !doc.file.canWrite() : !doc.file.canRead()) return null;
        return doc.file;
    }

    /* ======================== INTERNAL HELPERS ======================== */

    private Context requireProviderContext() throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null) throw new FileNotFoundException("Provider context unavailable");
        return ctx;
    }

    private static HomeInfo resolveHomeDir(Instance inst) {
        if (inst == null || !DocumentsLogic.isValidInstanceId(inst.id)
            || inst.rootfsPath == null || inst.rootfsPath.isEmpty()) {
            return null;
        }
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return null;

        String effHome = inst.effectiveHome();
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)) return null;

        try {
            File cur = rootfs;
            for (String seg : effHome.substring(1).split("/")) {
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return null;
                cur = new File(cur, seg);
                StructStat st = Os.lstat(cur.getPath());
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) return null;
            }
            String rootfsCanon = rootfs.getCanonicalPath();
            String homeCanon = cur.getCanonicalPath();
            String expected = rootfsCanon + effHome;
            if (!homeCanon.equals(expected) || !homeCanon.startsWith(rootfsCanon + "/")) return null;
            return new HomeInfo(inst, rootfs, cur, homeCanon);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static DocHandle resolveDoc(Context ctx, String documentId) throws FileNotFoundException {
        DocumentsLogic.ParsedDocId parsed = DocumentsLogic.parseDocId(documentId);
        if (parsed == null) {
            throw new FileNotFoundException("Invalid document ID");
        }
        Instance inst = InstanceStore.find(ctx, parsed.instanceId);
        HomeInfo home = resolveHomeDir(inst);
        if (home == null) {
            throw new FileNotFoundException("Instance home unavailable");
        }
        DocHandle doc = resolveDocInHome(home, parsed);
        if (doc == null) {
            throw new FileNotFoundException("Document not found or not accessible");
        }
        return doc;
    }

    private static DocHandle resolveDocInHome(HomeInfo home, String docId) {
        DocumentsLogic.ParsedDocId parsed = DocumentsLogic.parseDocId(docId);
        if (parsed == null || !home.inst.id.equals(parsed.instanceId)) return null;
        return resolveDocInHome(home, parsed);
    }

    private static DocHandle resolveDocInHome(HomeInfo home, DocumentsLogic.ParsedDocId parsed) {
        File target = parsed.isRoot() ? home.homeDir : new File(home.homeDir, parsed.relPath);
        try {
            StructStat st = Os.lstat(target.getPath());
            if (OsConstants.S_ISLNK(st.st_mode)) return null;
            if (!OsConstants.S_ISREG(st.st_mode) && !OsConstants.S_ISDIR(st.st_mode)) return null;

            String expected = parsed.isRoot() ? home.homeCanon : (home.homeCanon + "/" + parsed.relPath);
            String actual = target.getCanonicalPath();
            if (!actual.equals(expected)) return null;
            return new DocHandle(home, parsed, target, st);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void addDocumentRow(MatrixCursor cursor, DocHandle doc) {
        boolean isDir = OsConstants.S_ISDIR(doc.lstat.st_mode);
        boolean isRoot = doc.parsed.isRoot();
        String displayName;
        if (isRoot) {
            displayName = (doc.home.inst.name != null && !doc.home.inst.name.isEmpty())
                ? doc.home.inst.name : doc.home.inst.id;
        } else {
            displayName = doc.file.getName();
        }
        String mime = isDir ? DocumentsContract.Document.MIME_TYPE_DIR : inferMime(displayName);

        int flags = 0;
        if (isRoot) {
            if (doc.file.canWrite()) {
                flags |= DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE;
            }
        } else if (isDir) {
            if (doc.file.canWrite()) {
                flags |= DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE;
            }
            File parent = doc.file.getParentFile();
            if (parent != null && parent.canWrite()) {
                flags |= DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                    | DocumentsContract.Document.FLAG_SUPPORTS_REMOVE
                    | DocumentsContract.Document.FLAG_SUPPORTS_RENAME;
            }
        } else {
            if (doc.file.canWrite()) {
                flags |= DocumentsContract.Document.FLAG_SUPPORTS_WRITE;
            }
            File parent = doc.file.getParentFile();
            if (parent != null && parent.canWrite()) {
                flags |= DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                    | DocumentsContract.Document.FLAG_SUPPORTS_REMOVE
                    | DocumentsContract.Document.FLAG_SUPPORTS_RENAME;
            }
            if (DocumentsLogic.isThumbnailSupported(mime)) {
                flags |= DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL;
            }
        }

        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, doc.parsed.docId());
        row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, mime);
        row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, displayName);
        row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, doc.lstat.st_mtime * 1000L);
        row.add(DocumentsContract.Document.COLUMN_FLAGS, flags);
        row.add(DocumentsContract.Document.COLUMN_SIZE, isDir ? 0L : doc.lstat.st_size);
    }

    private static int toPosixOpenFlags(int pfdMode) {
        int access = pfdMode & ParcelFileDescriptor.MODE_READ_WRITE;
        int flags;
        if (access == ParcelFileDescriptor.MODE_READ_WRITE) {
            flags = OsConstants.O_RDWR;
        } else if (access == ParcelFileDescriptor.MODE_WRITE_ONLY) {
            flags = OsConstants.O_WRONLY;
        } else {
            flags = OsConstants.O_RDONLY;
        }
        if ((pfdMode & ParcelFileDescriptor.MODE_CREATE) != 0) flags |= OsConstants.O_CREAT;
        if ((pfdMode & ParcelFileDescriptor.MODE_TRUNCATE) != 0) flags |= OsConstants.O_TRUNC;
        if ((pfdMode & ParcelFileDescriptor.MODE_APPEND) != 0) flags |= OsConstants.O_APPEND;
        flags |= OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;
        return flags;
    }

    private static ParcelFileDescriptor openReadOnlyNoFollow(File file, long maxBytes) throws FileNotFoundException {
        FileDescriptor raw = null;
        try {
            raw = Os.open(file.getPath(),
                OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            StructStat fst = Os.fstat(raw);
            if (!OsConstants.S_ISREG(fst.st_mode)) {
                throw new FileNotFoundException("Not a regular file");
            }
            if (maxBytes > 0 && (fst.st_size <= 0 || fst.st_size > maxBytes)) {
                throw new FileNotFoundException("File size out of bounds");
            }
            return ParcelFileDescriptor.dup(raw);
        } catch (ErrnoException e) {
            throw fileNotFound("Failed to open file", e);
        } catch (IOException e) {
            throw fileNotFound("Failed to duplicate file descriptor", e);
        } finally {
            if (raw != null) {
                try { Os.close(raw); } catch (ErrnoException ignored) {}
            }
        }
    }

    private static boolean pathExistsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (ErrnoException e) {
            return e.errno != OsConstants.ENOENT;
        }
    }

    private static void notifyChildrenChanged(Context ctx, String parentDocId) {
        try {
            ctx.getContentResolver().notifyChange(
                DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocId), null);
        } catch (Throwable ignored) {}
    }

    private static String inferMime(String fileName) {
        return DocumentsLogic.inferMimeType(fileName,
            ext -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext));
    }

    private static String extFromMime(String mime) {
        return MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
    }

    private static FileNotFoundException fileNotFound(String msg, Throwable cause) {
        FileNotFoundException fnfe = new FileNotFoundException(msg + ": " + cause.getMessage());
        fnfe.initCause(cause);
        return fnfe;
    }
}
