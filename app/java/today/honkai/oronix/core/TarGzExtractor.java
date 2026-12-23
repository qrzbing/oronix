package today.honkai.oronix.core;

import android.system.Os;
import java.io.*;
import java.nio.charset.StandardCharsets;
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
        String canonicalRoot = destDir.getCanonicalPath();
        byte[] hdr = new byte[512];
        byte[] ioBuf = new byte[65536];
        int files = 0;

        try (CountingInputStream cis = new CountingInputStream(new BufferedInputStream(new FileInputStream(tarGz), 65536));
             GZIPInputStream gis = new GZIPInputStream(cis, 65536)) {
            String nextLongName = null;
            String nextLongLink = null;
            String paxPath = null;
            String paxLink = null;
            long paxSize = -1;
            long paxMtime = -1;

            while (readFully(gis, hdr, 512)) {
                if (isZeroBlock(hdr)) break;

                byte type = hdr[156];
                long size = parseOctal(hdr, 124, 12);
                long mtime = parseOctal(hdr, 136, 12);
                int mode = (int) parseOctal(hdr, 100, 8);
                String name = parseString(hdr, 0, 100);
                String prefix = parseString(hdr, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                String linkName = parseString(hdr, 157, 100);

                if (type == 'L' || type == 'K') {
                    byte[] data = readEntryBytes(gis, size);
                    String val = trimNull(new String(data, StandardCharsets.UTF_8));
                    if (type == 'L') nextLongName = val;
                    else nextLongLink = val;
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    byte[] data = readEntryBytes(gis, size);
                    if (type == 'x') {
                        String s = new String(data, StandardCharsets.UTF_8);
                        int i = 0;
                        while (i < s.length()) {
                            int sp = s.indexOf(' ', i);
                            if (sp <= i) break;
                            int recLen;
                            try { recLen = Integer.parseInt(s.substring(i, sp)); } catch (NumberFormatException e) { break; }
                            if (recLen <= 0 || i + recLen > s.length()) break;
                            String rec = s.substring(sp + 1, i + recLen);
                            if (rec.endsWith("\n")) rec = rec.substring(0, rec.length() - 1);
                            int eq = rec.indexOf('=');
                            if (eq > 0) {
                                String k = rec.substring(0, eq);
                                String v = rec.substring(eq + 1);
                                if ("path".equals(k)) paxPath = v;
                                else if ("linkpath".equals(k)) paxLink = v;
                                else if ("size".equals(k)) {
                                    try { paxSize = Long.parseLong(v); } catch (NumberFormatException ignored) {}
                                } else if ("mtime".equals(k)) {
                                    try {
                                        int dot = v.indexOf('.');
                                        paxMtime = Long.parseLong(dot >= 0 ? v.substring(0, dot) : v);
                                    } catch (NumberFormatException ignored) {}
                                }
                            }
                            i += recLen;
                        }
                    }
                    continue;
                }

                if (nextLongName != null) { name = nextLongName; nextLongName = null; }
                if (nextLongLink != null) { linkName = nextLongLink; nextLongLink = null; }
                if (paxPath != null) { name = paxPath; paxPath = null; }
                if (paxLink != null) { linkName = paxLink; paxLink = null; }
                if (paxSize >= 0) { size = paxSize; paxSize = -1; }
                if (paxMtime >= 0) { mtime = paxMtime; paxMtime = -1; }

                name = sanitizeRelPath(name);
                if (name.isEmpty()) {
                    skipEntry(gis, size, ioBuf);
                    continue;
                }

                File out = new File(destDir, name);
                /* Ensure destination stays inside destDir without following final symlink */
                File parent = out.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                    String cp = parent.getCanonicalPath();
                    if (!cp.equals(canonicalRoot) && !cp.startsWith(canonicalRoot + "/")) {
                        skipEntry(gis, size, ioBuf);
                        continue;
                    }
                }

                if (type == '5') {
                    out.mkdirs();
                    try { Os.chmod(out.getPath(), (mode & 0777) | 0700); } catch (Throwable ignored) {}
                    skipEntry(gis, size, ioBuf);
                } else if (type == '2') {
                    deleteIfExists(out);
                    try { Os.symlink(linkName, out.getPath()); } catch (Throwable ignored) {}
                    skipEntry(gis, size, ioBuf);
                } else if (type == '1') {
                    deleteIfExists(out);
                    String targetRel = sanitizeRelPath(linkName);
                    File target = new File(destDir, targetRel);
                    try {
                        Os.link(target.getPath(), out.getPath());
                    } catch (Throwable e) {
                        /* Android untrusted_app SELinux blocks hard links; copy file instead */
                        if (target.isFile()) {
                            try (InputStream fis = new FileInputStream(target);
                                 OutputStream fos = new FileOutputStream(out)) {
                                int n;
                                while ((n = fis.read(ioBuf)) > 0) fos.write(ioBuf, 0, n);
                            } catch (Throwable ignored) {}
                            try { Os.chmod(out.getPath(), (Os.stat(target.getPath()).st_mode & 0777) | 0600); } catch (Throwable ignored) {}
                            if (mtime > 0) out.setLastModified(mtime * 1000L);
                        }
                    }
                    skipEntry(gis, size, ioBuf);
                } else if (type == '0' || type == 0) {
                    deleteIfExists(out);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        long rem = size;
                        while (rem > 0) {
                            int want = (int) Math.min(rem, ioBuf.length);
                            int n = gis.read(ioBuf, 0, want);
                            if (n < 0) throw new EOFException("Truncated tar entry: " + name);
                            fos.write(ioBuf, 0, n);
                            rem -= n;
                        }
                    }
                    skipPadding(gis, size);
                    try { Os.chmod(out.getPath(), (mode & 0777) | 0600); } catch (Throwable ignored) {}
                    /* Preserve archive mtime so extracted files keep their original timestamps */
                    if (mtime > 0) out.setLastModified(mtime * 1000L);
                } else {
                    /* Device nodes ('3','4'), FIFOs ('6'), etc. skipped cleanly */
                    skipEntry(gis, size, ioBuf);
                }

                files++;
                if (cb != null && (files & 63) == 0) cb.onProgress(cis.readBytes, total, files);
            }
            if (cb != null) cb.onProgress(total, total, files);
        }
    }

    private static void deleteIfExists(File f) {
        try { Os.remove(f.getPath()); } catch (Throwable ignored) {}
    }

    private static String sanitizeRelPath(String p) {
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.equals(".") || p.equals("..") || p.contains("/../") || p.startsWith("../") || p.endsWith("/..")) {
            return "";
        }
        return p;
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return off != 0 ? false : false;
            off += n;
        }
        return true;
    }

    private static byte[] readEntryBytes(InputStream in, long size) throws IOException {
        int n = (int) Math.min(size, 1024 * 1024);
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        skipPadding(in, size);
        return b;
    }

    private static void skipEntry(InputStream in, long size, byte[] scratch) throws IOException {
        long rem = size;
        while (rem > 0) {
            int n = in.read(scratch, 0, (int) Math.min(rem, scratch.length));
            if (n < 0) break;
            rem -= n;
        }
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        while (pad > 0) {
            long s = in.skip(pad);
            if (s <= 0) {
                if (in.read() < 0) break;
                pad--;
            } else {
                pad -= s;
            }
        }
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte v : b) if (v != 0) return false;
        return true;
    }

    private static String parseString(byte[] b, int off, int len) {
        int end = off;
        int lim = off + len;
        while (end < lim && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static String trimNull(String s) {
        int i = s.indexOf('\0');
        return i >= 0 ? s.substring(0, i) : s;
    }

    private static long parseOctal(byte[] b, int off, int len) {
        long v = 0;
        int i = off, lim = off + len;
        while (i < lim && (b[i] == ' ' || b[i] == 0)) i++;
        if (i < lim && (b[i] & 0x80) != 0) {
            /* GNU base-256 size */
            v = b[i++] & 0x7f;
            while (i < lim) v = (v << 8) | (b[i++] & 0xff);
            return v;
        }
        while (i < lim && b[i] >= '0' && b[i] <= '7') {
            v = (v << 3) + (b[i++] - '0');
        }
        return v;
    }
}
