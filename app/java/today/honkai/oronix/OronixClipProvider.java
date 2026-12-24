package today.honkai.oronix;

import android.content.ClipDescription;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import today.honkai.oronix.x11.ClipboardLogic;

/**
 * Read-only ContentProvider serving guest-to-Android clipboard image files from <cacheDir>/clip.
 * Enforces strict filename validation, canonical containment, non-symlink lstat, and O_NOFOLLOW.
 */
public final class OronixClipProvider extends ContentProvider {
    public static final String AUTHORITY = "today.honkai.oronix.clipboard";

    private static final String[] DEFAULT_PROJECTION = {
        OpenableColumns.DISPLAY_NAME,
        OpenableColumns.SIZE,
        MediaStore.MediaColumns.MIME_TYPE,
    };

    public static Uri buildUri(String fileName) {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath("clip")
            .appendPath(fileName)
            .build();
    }

    public static File clipDir(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "clip");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        try {
            Os.chmod(dir.getAbsolutePath(), 0700);
        } catch (Throwable ignored) {}
        return dir;
    }

    private static String validatedFileName(Uri uri) {
        if (uri == null) return null;
        if (!ClipboardLogic.isOwnProviderUri(uri.getAuthority(), AUTHORITY)) return null;
        return ClipboardLogic.parseProviderFileName(uri.getPath());
    }

    private static String mimeForFileName(String fileName) {
        if (fileName == null) return null;
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= fileName.length()) return null;
        return ClipboardLogic.imageMimeForExtension(fileName.substring(dot + 1));
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String fileName = validatedFileName(uri);
        if (fileName == null) return null;
        return mimeForFileName(fileName);
    }

    @Override
    public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        String mime = getType(uri);
        if (mime == null) return null;
        if (mimeTypeFilter == null || ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) {
            return new String[]{mime};
        }
        return null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        String fileName = validatedFileName(uri);
        if (fileName == null) return null;
        Context ctx = getContext();
        if (ctx == null) return null;
        String mime = mimeForFileName(fileName);
        if (mime == null) return null;

        String[] cols = (projection != null && projection.length > 0) ? projection : DEFAULT_PROJECTION;
        MatrixCursor cursor = new MatrixCursor(cols, 1);

        File dir = clipDir(ctx);
        File canonDir;
        File target;
        File canonTarget;
        try {
            canonDir = dir.getCanonicalFile();
            target = new File(canonDir, fileName);
            canonTarget = target.getCanonicalFile();
        } catch (IOException e) {
            return cursor;
        }
        File parent = canonTarget.getParentFile();
        if (parent == null || !parent.equals(canonDir) || !fileName.equals(canonTarget.getName())) {
            return cursor;
        }

        StructStat st;
        try {
            st = Os.lstat(target.getAbsolutePath());
        } catch (ErrnoException e) {
            return cursor;
        }
        if (!OsConstants.S_ISREG(st.st_mode)) {
            return cursor;
        }

        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String col = cols[i];
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row[i] = fileName;
            } else if (OpenableColumns.SIZE.equals(col)) {
                row[i] = st.st_size;
            } else if (MediaStore.MediaColumns.MIME_TYPE.equals(col)) {
                row[i] = mime;
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    public static final class OpenedClipFile {
        public final ParcelFileDescriptor pfd;
        public final String fileName;
        public final String mime;
        public final long sizeBytes;

        OpenedClipFile(ParcelFileDescriptor pfd, String fileName, String mime, long sizeBytes) {
            this.pfd = pfd;
            this.fileName = fileName;
            this.mime = mime;
            this.sizeBytes = sizeBytes;
        }
    }

    /**
     * Validates {@code rawFileName} via {@link ClipboardLogic#parseProviderFileName}, enforces
     * canonical containment inside {@link #clipDir}, checks {@code lstat} + {@code O_NOFOLLOW} +
     * {@code fstat} {@code S_ISREG} (and optional size bounds when {@code maxBytes > 0}), and
     * returns a duplicated read-only {@link ParcelFileDescriptor} alongside verified metadata.
     */
    public static OpenedClipFile openValidatedFile(Context ctx, String rawFileName, long maxBytes)
            throws FileNotFoundException {
        String fileName = ClipboardLogic.parseProviderFileName(rawFileName);
        if (fileName == null) {
            throw new FileNotFoundException("Invalid clipboard file name");
        }
        String mime = mimeForFileName(fileName);
        if (mime == null) {
            throw new FileNotFoundException("Unsupported clipboard file type");
        }
        if (ctx == null) {
            throw new FileNotFoundException("Provider context unavailable");
        }

        File dir = clipDir(ctx);
        File canonDir;
        File target;
        File canonTarget;
        try {
            canonDir = dir.getCanonicalFile();
            target = new File(canonDir, fileName);
            canonTarget = target.getCanonicalFile();
        } catch (IOException e) {
            throw new FileNotFoundException("Path resolution failed");
        }
        File parent = canonTarget.getParentFile();
        if (parent == null || !parent.equals(canonDir) || !fileName.equals(canonTarget.getName())) {
            throw new SecurityException("Path escapes clip directory");
        }

        try {
            StructStat lst = Os.lstat(target.getAbsolutePath());
            if (!OsConstants.S_ISREG(lst.st_mode)) {
                throw new SecurityException("Clipboard entry is not a regular file");
            }
        } catch (ErrnoException e) {
            throw new FileNotFoundException("Clipboard file unavailable: " + fileName);
        }

        FileDescriptor rawFd = null;
        try {
            rawFd = Os.open(
                target.getAbsolutePath(),
                OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                0);
            StructStat fst = Os.fstat(rawFd);
            if (!OsConstants.S_ISREG(fst.st_mode)) {
                throw new SecurityException("Clipboard entry is not a regular file");
            }
            if (maxBytes > 0L && (fst.st_size <= 0L || fst.st_size > maxBytes)) {
                throw new FileNotFoundException("Clipboard file size out of range");
            }
            return new OpenedClipFile(ParcelFileDescriptor.dup(rawFd), fileName, mime, fst.st_size);
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ELOOP) {
                throw new SecurityException("Symlink rejected");
            }
            throw new FileNotFoundException("Open failed: " + e.getMessage());
        } catch (IOException e) {
            throw new FileNotFoundException("Dup failed: " + e.getMessage());
        } finally {
            if (rawFd != null) {
                try {
                    Os.close(rawFd);
                } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new SecurityException("Read-only clipboard provider");
        }
        String fileName = validatedFileName(uri);
        if (fileName == null) {
            throw new FileNotFoundException("Invalid clipboard URI");
        }
        return openValidatedFile(getContext(), fileName, 0L).pfd;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only clipboard provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only clipboard provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only clipboard provider");
    }
}
