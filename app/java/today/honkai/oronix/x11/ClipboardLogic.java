package today.honkai.oronix.x11;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * Pure-JVM logic for bidirectional Android <-> Linux Wayland text/image clipboard:
 * MIME selection priority, magic-byte sniffing, bounded decode sizing, provider path validation,
 * cache LRU eviction, and timestamp/MIME echo-loop guards. Zero Android dependencies.
 */
public final class ClipboardLogic {
    static final int MAX_TEXT_BYTES = 1024 * 1024;
    public static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    static final int MAX_TRANSCODE_DIM = 4096;
    static final long MAX_TRANSCODE_PIXELS = 16_777_216L;
    static final int MAX_GUEST_FILES = 3;
    static final long MAX_GUEST_CACHE_BYTES = 48L * 1024 * 1024;

    enum SyncKind {
        NONE,
        TEXT,
        IMAGE
    }

    static final class SyncTarget {
        static final SyncTarget NONE = new SyncTarget(SyncKind.NONE, null, null);

        final SyncKind kind;
        final String rawMime;
        final String canonicalMime;

        SyncTarget(SyncKind kind, String rawMime, String canonicalMime) {
            this.kind = kind;
            this.rawMime = rawMime;
            this.canonicalMime = canonicalMime;
        }
    }

    static final class FileEntry {
        final String name;
        final long lastModified;
        final long size;

        FileEntry(String name, long lastModified, long size) {
            this.name = name;
            this.lastModified = lastModified;
            this.size = size;
        }
    }

    private ClipboardLogic() {}

    /**
     * Selects the best MIME type to sync from a guest Wayland selection to Android.
     * Priority 1: plain text (text/plain;charset=utf-8 > UTF8_STRING > text/plain).
     * Intentionally excludes text/html so browser "Copy Image" selects the raster image.
     * Priority 2: raster image (png > jpeg/jpg > webp > gif > bmp/x-bmp/x-ms-bmp).
     * Preserves the exact raw MIME string offered by the guest alongside its canonical MIME.
     */
    static SyncTarget selectGuestSyncTarget(String[] offeredMimes) {
        if (offeredMimes == null || offeredMimes.length == 0) return SyncTarget.NONE;

        int bestTextRank = Integer.MAX_VALUE;
        String bestTextRaw = null;
        int bestImgRank = Integer.MAX_VALUE;
        String bestImgRaw = null;
        String bestImgCanon = null;

        for (String raw : offeredMimes) {
            if (raw == null || raw.isEmpty()) continue;

            int textRank = matchPlainTextRank(raw);
            if (textRank >= 0) {
                if (textRank < bestTextRank) {
                    bestTextRank = textRank;
                    bestTextRaw = raw;
                }
                continue;
            }

            int imgRank = matchRasterImageRank(raw);
            if (imgRank >= 0 && imgRank < bestImgRank) {
                bestImgRank = imgRank;
                bestImgRaw = raw;
                bestImgCanon = canonicalRasterImageMime(imgRank);
            }
        }

        if (bestTextRaw != null) {
            return new SyncTarget(SyncKind.TEXT, bestTextRaw, "text/plain");
        }
        if (bestImgRaw != null) {
            return new SyncTarget(SyncKind.IMAGE, bestImgRaw, bestImgCanon);
        }
        return SyncTarget.NONE;
    }

    private static int matchPlainTextRank(String raw) {
        if (raw.equalsIgnoreCase("text/plain;charset=utf-8")
            || raw.equalsIgnoreCase("text/plain; charset=utf-8")) {
            return 0;
        }
        if (raw.equals("UTF8_STRING")) {
            return 1;
        }
        if (raw.equalsIgnoreCase("text/plain")) {
            return 2;
        }
        return -1;
    }

    private static int matchRasterImageRank(String raw) {
        if (raw.equalsIgnoreCase("image/png")) return 0;
        if (raw.equalsIgnoreCase("image/jpeg")) return 1;
        if (raw.equalsIgnoreCase("image/jpg")) return 2;
        if (raw.equalsIgnoreCase("image/webp")) return 3;
        if (raw.equalsIgnoreCase("image/gif")) return 4;
        if (raw.equalsIgnoreCase("image/bmp")) return 5;
        if (raw.equalsIgnoreCase("image/x-bmp")) return 6;
        if (raw.equalsIgnoreCase("image/x-ms-bmp")) return 7;
        return -1;
    }

    private static String canonicalRasterImageMime(int rank) {
        switch (rank) {
            case 0: return "image/png";
            case 1:
            case 2: return "image/jpeg";
            case 3: return "image/webp";
            case 4: return "image/gif";
            case 5:
            case 6:
            case 7: return "image/bmp";
            default: return null;
        }
    }

    /** Sniffs canonical image MIME from magic header bytes, or returns null if unrecognized. */
    static String detectImageMime(byte[] header, int len) {
        if (header == null || len <= 0) return null;
        int n = Math.min(len, header.length);

        if (n >= 8
            && (header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G'
            && header[4] == 0x0D && header[5] == 0x0A && header[6] == 0x1A && header[7] == 0x0A) {
            return "image/png";
        }
        if (n >= 3
            && (header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (n >= 12
            && matchAscii4(header, 0, 'R', 'I', 'F', 'F')
            && matchAscii4(header, 8, 'W', 'E', 'B', 'P')) {
            return "image/webp";
        }
        if (n >= 6
            && header[0] == 'G' && header[1] == 'I' && header[2] == 'F' && header[3] == '8'
            && (header[4] == '7' || header[4] == '9') && header[5] == 'a') {
            return "image/gif";
        }
        if (n >= 2 && header[0] == 'B' && header[1] == 'M') {
            return "image/bmp";
        }
        if (n >= 12 && matchAscii4(header, 4, 'f', 't', 'y', 'p')) {
            if (matchAscii4(header, 8, 'a', 'v', 'i', 'f')
                || matchAscii4(header, 8, 'a', 'v', 'i', 's')) {
                return "image/avif";
            }
            if (matchAscii4(header, 8, 'h', 'e', 'i', 'c')
                || matchAscii4(header, 8, 'h', 'e', 'i', 'x')) {
                return "image/heic";
            }
            if (matchAscii4(header, 8, 'm', 'i', 'f', '1')) {
                for (int off = 16; off + 4 <= n; off += 4) {
                    if (matchAscii4(header, off, 'a', 'v', 'i', 'f')
                        || matchAscii4(header, off, 'a', 'v', 'i', 's')) {
                        return "image/avif";
                    }
                    if (matchAscii4(header, off, 'h', 'e', 'i', 'c')
                        || matchAscii4(header, off, 'h', 'e', 'i', 'x')) {
                        return "image/heic";
                    }
                }
                return "image/heic";
            }
        }
        return null;
    }

    private static boolean matchAscii4(byte[] b, int off, char c0, char c1, char c2, char c3) {
        return b[off] == (byte) c0 && b[off + 1] == (byte) c1
            && b[off + 2] == (byte) c2 && b[off + 3] == (byte) c3;
    }

    static String extensionForImageMime(String mime) {
        if (mime == null || mime.isEmpty()) return null;
        String m = mime.trim().toLowerCase(Locale.US);
        switch (m) {
            case "image/png": return "png";
            case "image/jpeg":
            case "image/jpg": return "jpg";
            case "image/webp": return "webp";
            case "image/gif": return "gif";
            case "image/bmp":
            case "image/x-bmp":
            case "image/x-ms-bmp": return "bmp";
            default: return null;
        }
    }

    public static String imageMimeForExtension(String ext) {
        if (ext == null || ext.isEmpty()) return null;
        String e = ext.trim().toLowerCase(Locale.US);
        switch (e) {
            case "png": return "image/png";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            default: return null;
        }
    }

    /**
     * Computes the smallest power-of-two BitmapFactory inSampleSize keeping decoded dimensions
     * within maxDim on both axes and total pixels within maxPixels. Returns -1 if any arg <= 0.
     */
    static int computeSampleSize(int width, int height, int maxDim, long maxPixels) {
        if (width <= 0 || height <= 0 || maxDim <= 0 || maxPixels <= 0L) return -1;
        int sample = 1;
        while (sample < (1 << 30)) {
            long w = ((long) width + sample - 1L) / sample;
            long h = ((long) height + sample - 1L) / sample;
            if (w <= maxDim && h <= maxDim && w * h <= maxPixels) return sample;
            sample <<= 1;
        }
        return sample;
    }

    /** Builds the ordered list of host image MIME offers for Wayland. */
    static String[] buildHostOfferMimes(boolean hasPng, boolean hasJpeg, boolean pngDownscaled) {
        if (hasPng && hasJpeg) {
            return pngDownscaled
                ? new String[]{"image/jpeg", "image/png"}
                : new String[]{"image/png", "image/jpeg"};
        }
        if (hasPng) return new String[]{"image/png"};
        if (hasJpeg) return new String[]{"image/jpeg"};
        return new String[0];
    }

    /**
     * Strictly validates a provider path ("/clip/g-<hex>.<ext>", "clip/g-<hex>.<ext>", or
     * bare "g-<hex>.<ext>") matching ^/?clip/(g-[0-9a-f]{16,32}\.(png|jpg|webp|gif))$.
     * Returns the validated filename or null if rejected.
     */
    public static String parseProviderFileName(String path) {
        if (path == null || path.isEmpty()) return null;
        String name = path;
        if (name.startsWith("/clip/")) {
            name = name.substring(6);
        } else if (name.startsWith("clip/")) {
            name = name.substring(5);
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            return null;
        }
        if (!name.startsWith("g-")) return null;
        int dot = name.indexOf('.');
        if (dot < 0 || name.indexOf('.', dot + 1) >= 0) return null;
        int hexLen = dot - 2;
        if (hexLen < 16 || hexLen > 32) return null;
        for (int i = 2; i < dot; i++) {
            char c = name.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        String ext = name.substring(dot + 1);
        if (!("png".equals(ext) || "jpg".equals(ext) || "webp".equals(ext) || "gif".equals(ext))) {
            return null;
        }
        return name;
    }

    /**
     * Selects guest clipboard files to evict, oldest-first, until remaining file count <= maxCount
     * and total bytes <= maxBytes. Never evicts keepName.
     */
    static List<String> selectEvictions(List<FileEntry> files, String keepName, int maxCount, long maxBytes) {
        if (files == null || files.isEmpty()) return Collections.emptyList();
        int countLimit = Math.max(0, maxCount);
        long byteLimit = Math.max(0L, maxBytes);

        List<FileEntry> sorted = new ArrayList<>(files.size());
        long totalBytes = 0L;
        for (FileEntry e : files) {
            if (e == null || e.name == null || e.name.isEmpty()) continue;
            sorted.add(e);
            totalBytes += Math.max(0L, e.size);
        }
        if (sorted.size() <= countLimit && totalBytes <= byteLimit) {
            return Collections.emptyList();
        }

        sorted.sort(Comparator.comparingLong((FileEntry e) -> e.lastModified)
            .thenComparing(e -> e.name));

        List<String> evict = new ArrayList<>();
        int remainingCount = sorted.size();
        for (FileEntry e : sorted) {
            if (remainingCount <= countLimit && totalBytes <= byteLimit) break;
            if (keepName != null && keepName.equals(e.name)) continue;
            evict.add(e.name);
            remainingCount--;
            totalBytes -= Math.max(0L, e.size);
        }
        return evict;
    }

    /** Produces a canonical, order-independent signature for an array of MIME types. */
    static String mimeSignature(String[] mimes) {
        if (mimes == null || mimes.length == 0) return "";
        TreeSet<String> set = new TreeSet<>();
        for (String m : mimes) {
            if (m == null) continue;
            String trimmed = m.trim().toLowerCase(Locale.US);
            if (!trimmed.isEmpty()) set.add(trimmed);
        }
        if (set.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String m : set) {
            if (sb.length() > 0) sb.append('|');
            sb.append(m);
        }
        return sb.toString();
    }

    /** Returns true if authority matches ownAuthority (including Android userId@authority form). */
    public static boolean isOwnProviderUri(String authority, String ownAuthority) {
        if (authority == null || ownAuthority == null || authority.isEmpty() || ownAuthority.isEmpty()) {
            return false;
        }
        String bare = authority;
        int at = bare.indexOf('@');
        if (at > 0) {
            boolean allDigits = true;
            for (int i = 0; i < at; i++) {
                char c = bare.charAt(i);
                if (c < '0' || c > '9') {
                    allDigits = false;
                    break;
                }
            }
            if (allDigits) bare = bare.substring(at + 1);
        }
        return bare.equals(ownAuthority);
    }

    /**
     * Returns true when a ClipDescription timestamp and MIME signature match a previously
     * seen or written clip, allowing callers to skip ClipboardManager.getPrimaryClip().
     */
    static boolean shouldSkipByTimestamp(long ts, String mimeSig, long refTs, String refMimeSig) {
        return ts > 0L && refTs > 0L && ts == refTs
            && mimeSig != null && refMimeSig != null && mimeSig.equals(refMimeSig);
    }
}
