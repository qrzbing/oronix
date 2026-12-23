package today.honkai.oronix.core;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.IntConsumer;

/**
 * Pure-JVM POSIX/GNU/PAX tar stream parser and hardened extractor (zero Android dependencies).
 * Prevents symlink-mediated parent/hardlink escapes and keeps tar framing aligned across >1 MiB metadata entries.
 */
public final class TarGzLogic {
    static final int MAX_META_BYTES = 1024 * 1024;

    interface FsOps {
        void remove(File f);
        void symlink(String target, File link);
        void link(File target, File link) throws IOException;
        void chmod(File f, int mode);
        /** Returns (st_mode & 0777) when {@code f} exists and lstat reports S_ISREG (never follows symlinks), else -1. */
        int regularFileModeNoFollow(File f);
    }

    private TarGzLogic() {}

    static int extractTar(InputStream in, File destDir, FsOps fs, IntConsumer onEntry) throws IOException {
        String canonicalRoot = destDir.getCanonicalPath();
        String rootPrefix = canonicalRoot.endsWith(File.separator)
            ? canonicalRoot : (canonicalRoot + File.separator);
        byte[] hdr = new byte[512];
        byte[] ioBuf = new byte[65536];
        int files = 0;

        String nextLongName = null;
        String nextLongLink = null;
        String paxPath = null;
        String paxLink = null;
        long paxSize = -1;
        long paxMtime = -1;

        while (readFully(in, hdr, 512)) {
            if (isZeroBlock(hdr)) break;

            byte type = hdr[156];
            long size = parseOctal(hdr, 124, 12);
            if (size < 0) throw new IOException("Negative tar entry size: " + size);
            long mtime = parseOctal(hdr, 136, 12);
            int mode = (int) parseOctal(hdr, 100, 8);
            String name = parseString(hdr, 0, 100);
            String prefix = parseString(hdr, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            String linkName = parseString(hdr, 157, 100);

            if (type == 'L' || type == 'K') {
                byte[] data = readEntryBytes(in, size, ioBuf);
                String val = trimNull(new String(data, StandardCharsets.UTF_8));
                if (type == 'L') nextLongName = val;
                else nextLongLink = val;
                continue;
            }
            if (type == 'x' || type == 'g') {
                byte[] data = readEntryBytes(in, size, ioBuf);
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
            if (name.isEmpty() || !ensureParentInside(destDir, canonicalRoot, rootPrefix, name)) {
                skipEntry(in, size, ioBuf);
                continue;
            }

            File out = new File(destDir, name);
            if (type == '5') {
                if (!out.exists()) out.mkdir();
                if (out.isDirectory() && isInsideOrEqual(out, canonicalRoot, rootPrefix)) {
                    fs.chmod(out, (mode & 0777) | 0700);
                }
                skipEntry(in, size, ioBuf);
            } else if (type == '2') {
                fs.remove(out);
                fs.symlink(linkName, out);
                skipEntry(in, size, ioBuf);
            } else if (type == '1') {
                fs.remove(out);
                String targetRel = sanitizeRelPath(linkName);
                if (!targetRel.isEmpty()) {
                    File target = new File(destDir, targetRel);
                    int targetMode = fs.regularFileModeNoFollow(target);
                    if (targetMode >= 0 && isStrictlyInside(target, rootPrefix)) {
                        try {
                            fs.link(target, out);
                        } catch (Throwable e) {
                            /* Android untrusted_app SELinux blocks hard links; copy verified regular file instead */
                            try (InputStream fis = new FileInputStream(target);
                                 OutputStream fos = new FileOutputStream(out)) {
                                int n;
                                while ((n = fis.read(ioBuf)) > 0) fos.write(ioBuf, 0, n);
                            } catch (Throwable ignored) {}
                            fs.chmod(out, targetMode | 0600);
                            if (mtime > 0) out.setLastModified(mtime * 1000L);
                        }
                    }
                }
                skipEntry(in, size, ioBuf);
            } else if (type == '0' || type == 0) {
                fs.remove(out);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    long rem = size;
                    while (rem > 0) {
                        int want = (int) Math.min(rem, ioBuf.length);
                        int n = in.read(ioBuf, 0, want);
                        if (n < 0) throw new EOFException("Truncated tar entry: " + name);
                        fos.write(ioBuf, 0, n);
                        rem -= n;
                    }
                }
                skipPadding(in, size);
                fs.chmod(out, (mode & 0777) | 0600);
                /* Preserve archive mtime so extracted files keep their original timestamps */
                if (mtime > 0) out.setLastModified(mtime * 1000L);
            } else {
                /* Device nodes ('3','4'), FIFOs ('6'), etc. skipped cleanly */
                skipEntry(in, size, ioBuf);
            }

            files++;
            if (onEntry != null) onEntry.accept(files);
        }
        return files;
    }

    /** Creates missing parent directories one segment at a time without following symlinks outside {@code canonicalRoot}. */
    static boolean ensureParentInside(File destDir, String canonicalRoot, String rootPrefix, String relName)
            throws IOException {
        int lastSlash = relName.lastIndexOf('/');
        if (lastSlash < 0) return true;
        String parentRel = relName.substring(0, lastSlash);
        File cur = destDir;
        int start = 0;
        while (start < parentRel.length()) {
            int slash = parentRel.indexOf('/', start);
            String seg = slash < 0 ? parentRel.substring(start) : parentRel.substring(start, slash);
            start = slash < 0 ? parentRel.length() : slash + 1;
            if (seg.isEmpty()) continue;
            cur = new File(cur, seg);
            if (!cur.exists()) {
                if (!isInsideOrEqual(cur, canonicalRoot, rootPrefix)) return false;
                cur.mkdir();
            }
            if (!cur.isDirectory() || !isInsideOrEqual(cur, canonicalRoot, rootPrefix)) return false;
        }
        return true;
    }

    static boolean isInsideOrEqual(File f, String canonicalRoot, String rootPrefix) throws IOException {
        String cp = f.getCanonicalPath();
        return cp.equals(canonicalRoot) || cp.startsWith(rootPrefix);
    }

    static boolean isStrictlyInside(File f, String rootPrefix) throws IOException {
        return f.getCanonicalPath().startsWith(rootPrefix);
    }

    static String sanitizeRelPath(String p) {
        if (p == null || p.isEmpty() || p.indexOf('\0') >= 0) return "";
        while (p.startsWith("./") || p.startsWith("/")) {
            p = p.startsWith("./") ? p.substring(2) : p.substring(1);
        }
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty() || ".".equals(p)) return "";
        int start = 0;
        int len = p.length();
        while (start <= len) {
            int sl = p.indexOf('/', start);
            int end = sl < 0 ? len : sl;
            if (end - start == 2 && p.charAt(start) == '.' && p.charAt(start + 1) == '.') {
                return "";
            }
            if (sl < 0) break;
            start = sl + 1;
        }
        return p;
    }

    static byte[] readEntryBytes(InputStream in, long size, byte[] scratch) throws IOException {
        if (size < 0) throw new IOException("Negative tar entry size: " + size);
        int n = (int) Math.min(size, MAX_META_BYTES);
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        long rem = size - n;
        while (rem > 0) {
            int r = in.read(scratch, 0, (int) Math.min(rem, scratch.length));
            if (r < 0) throw new EOFException();
            rem -= r;
        }
        skipPadding(in, size);
        return b;
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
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
