package today.honkai.oronix.core;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

/**
 * Minimal pure-Java .tar.gz extractor for Android app sandboxes:
 * - Preserves symlinks (Os.symlink), hardlinks (Os.link), and executable bits.
 * - Ensures owner u+rw (and u+rwx on dirs) so read-only 0555 dirs in rootfs tarballs never fail extraction.
 * - Skips char/block device nodes cleanly (mknod is disallowed in unrooted Android apps).
 */
public final class TarGzExtractor {
    public interface Progress {
        void onProgress(long compressedRead, long compressedTotal, int files);
    }

    private static final TarGzLogic.FsOps ANDROID_FS = new TarGzLogic.FsOps() {
        @Override public void remove(File f) {
            try { Os.remove(f.getPath()); } catch (Throwable ignored) {}
        }
        @Override public void symlink(String target, File link) {
            try { Os.symlink(target, link.getPath()); } catch (Throwable ignored) {}
        }
        @Override public void link(File target, File link) throws IOException {
            try {
                Os.link(target.getPath(), link.getPath());
            } catch (ErrnoException e) {
                throw new IOException(e);
            }
        }
        @Override public void chmod(File f, int mode) {
            try { Os.chmod(f.getPath(), mode); } catch (Throwable ignored) {}
        }
        @Override public int regularFileModeNoFollow(File f) {
            try {
                int stMode = Os.lstat(f.getPath()).st_mode;
                return OsConstants.S_ISREG(stMode) ? (stMode & 0777) : -1;
            } catch (Throwable e) {
                return -1;
            }
        }
    };

    private static final class CountingInputStream extends FilterInputStream {
        long readBytes;
        CountingInputStream(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) readBytes++;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) readBytes += n;
            return n;
        }
    }

    public static void extract(File tarGz, File destDir, Progress cb) throws IOException {
        long total = tarGz.length();
        try (CountingInputStream cis = new CountingInputStream(new BufferedInputStream(new FileInputStream(tarGz), 65536));
             GZIPInputStream gis = new GZIPInputStream(cis, 65536)) {
            int files = TarGzLogic.extractTar(gis, destDir, ANDROID_FS,
                cb == null ? null : count -> {
                    if ((count & 63) == 0) cb.onProgress(cis.readBytes, total, count);
                });
            if (cb != null) cb.onProgress(total, total, files);
        }
    }
}
