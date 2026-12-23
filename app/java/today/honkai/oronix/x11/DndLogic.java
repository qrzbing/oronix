package today.honkai.oronix.x11;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import today.honkai.oronix.portal.DbusCodec;

/**
 * Pure-JVM DnD payload/MIME helpers, X11 XDND v5 wire packet codecs, and window/coordinate matching
 * (zero Android dependencies). Blocking X11 XDND socket sessions live in {@link XdndClientSession},
 * and low-level little-endian X11 wire primitives live in {@link X11WireCodec}.
 */
public final class DndLogic {
    public static final int MAX_OFFER_MIMES = 16;
    static final int MAX_PAYLOAD_BYTES = 32 * 1024 * 1024;
    static final int INCR_THRESHOLD_BYTES = 196608; /* 192 KiB, safely below 256 KiB X11 max_request_length */
    static final int INCR_CHUNK_BYTES = 131072;     /* 128 KiB chunks */
    static final int PROPERTY_CHANGE_MASK = 0x00400000;

    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final Map<String, String> BUILTIN_MIME_EXT;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("image/png", "png");
        m.put("image/jpeg", "jpg");
        m.put("image/webp", "webp");
        m.put("image/gif", "gif");
        m.put("image/bmp", "bmp");
        m.put("image/svg+xml", "svg");
        m.put("application/pdf", "pdf");
        m.put("text/plain", "txt");
        m.put("text/html", "html");
        m.put("application/zip", "zip");
        m.put("video/mp4", "mp4");
        m.put("audio/mpeg", "mp3");
        BUILTIN_MIME_EXT = Collections.unmodifiableMap(m);
    }

    public static final class PayloadEntry {
        public final String mime;
        public final byte[] bytes;
        public final File file;

        private PayloadEntry(String mime, byte[] bytes, File file) {
            if (mime == null || mime.isEmpty()) throw new IllegalArgumentException("Empty MIME");
            this.mime = mime;
            this.bytes = bytes;
            this.file = file;
        }

        public static PayloadEntry ofBytes(String mime, byte[] bytes) {
            return new PayloadEntry(mime, bytes != null ? bytes : EMPTY_BYTES, null);
        }

        public static PayloadEntry ofUtf8(String mime, String text) {
            return new PayloadEntry(mime, text != null ? text.getBytes(StandardCharsets.UTF_8) : EMPTY_BYTES, null);
        }

        public static PayloadEntry ofFile(String mime, File file) {
            if (file == null) throw new IllegalArgumentException("Null file");
            return new PayloadEntry(mime, null, file);
        }

        long byteLength() {
            if (bytes != null) return bytes.length;
            if (file == null || !file.isFile()) return -1L;
            return file.length();
        }

        InputStream openStream() throws IOException {
            if (file == null || !file.isFile()) throw new IOException("Payload file unavailable");
            return new FileInputStream(file);
        }

        byte[] loadBytes(int maxBytes) throws IOException {
            if (bytes != null) return bytes.length <= maxBytes ? bytes : null;
            if (file == null || !file.isFile()) return null;
            long flen = file.length();
            if (flen < 0 || flen > maxBytes) return null;
            byte[] buf = new byte[(int) flen];
            int off = 0;
            try (FileInputStream fis = new FileInputStream(file)) {
                while (off < buf.length) {
                    int r = fis.read(buf, off, buf.length - off);
                    if (r < 0) return Arrays.copyOf(buf, off);
                    off += r;
                }
            }
            return buf;
        }
    }

    static String normalizeMime(String mime) {
        if (mime == null) return "";
        String s = mime.trim().toLowerCase(Locale.US);
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi).trim();
        return "image/jpg".equals(s) ? "image/jpeg" : s;
    }

    private static boolean isAndroidInternalMime(String normMime) {
        return "application/vnd.android.activity".equals(normMime)
            || "application/vnd.android.shortcut".equals(normMime)
            || "application/vnd.android.task".equals(normMime)
            || "text/vnd.android.intent".equals(normMime);
    }

    static boolean shouldAcceptDragStart(String[] androidClipMimes) {
        if (androidClipMimes == null || androidClipMimes.length == 0) return true;
        boolean sawAny = false;
        for (String raw : androidClipMimes) {
            String m = normalizeMime(raw);
            if (m.isEmpty()) continue;
            sawAny = true;
            if (!isAndroidInternalMime(m)) return true;
        }
        return !sawAny;
    }

    static String[] inferHoverMimes(String[] androidClipMimes) {
        List<String> valid = new ArrayList<>();
        if (androidClipMimes != null) {
            for (String raw : androidClipMimes) {
                String m = normalizeMime(raw);
                if (!m.isEmpty() && !isAndroidInternalMime(m)) valid.add(m);
            }
        }
        boolean hasFileLike = valid.isEmpty();
        boolean hasTextPlain = false;
        boolean hasTextHtml = false;
        boolean hasTextUriList = false;
        List<String> concreteImages = new ArrayList<>();
        for (String m : valid) {
            if ("*/*".equals(m)) {
                hasFileLike = true;
            } else if ("text/plain".equals(m)) {
                hasTextPlain = true;
            } else if ("text/html".equals(m)) {
                hasTextHtml = true;
            } else if ("text/uri-list".equals(m)) {
                hasTextUriList = true;
            } else if (!m.startsWith("text/")) {
                hasFileLike = true;
                if (m.startsWith("image/")) {
                    String sub = m.substring(6);
                    if (!sub.isEmpty() && sub.indexOf('*') < 0) concreteImages.add(m);
                }
            }
        }
        Set<String> out = new LinkedHashSet<>();
        if (hasFileLike) {
            addOffer(out, "text/uri-list");
            addOffer(out, "x-special/gnome-copied-files");
            for (String img : concreteImages) addOffer(out, img);
            if (hasTextPlain) {
                addOffer(out, "text/plain;charset=utf-8");
                addOffer(out, "text/plain");
            }
        } else {
            if (hasTextUriList) addOffer(out, "text/uri-list");
            if (hasTextHtml) addOffer(out, "text/html");
            addOffer(out, "text/plain;charset=utf-8");
            addOffer(out, "UTF8_STRING");
            addOffer(out, "text/plain");
        }
        return out.toArray(new String[0]);
    }

    private static void addOffer(Set<String> out, String mime) {
        if (out.size() < MAX_OFFER_MIMES) out.add(mime);
    }

    static String formatUriList(List<String> guestPaths) {
        if (guestPaths == null || guestPaths.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String p : guestPaths) {
            if (p == null || p.isEmpty()) continue;
            sb.append(DbusCodec.fileUri(p)).append("\r\n");
        }
        return sb.toString();
    }

    static String formatGnomeCopiedFiles(List<String> guestPaths) {
        if (guestPaths == null || guestPaths.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String p : guestPaths) {
            if (p == null || p.isEmpty()) continue;
            sb.append(sb.length() == 0 ? "copy\n" : "\n").append(DbusCodec.fileUri(p));
        }
        return sb.toString();
    }

    static String ensureFileExtension(String rawName, String mime,
                                      Function<String, String> extFromMime, String fallbackStem) {
        String fb = (fallbackStem != null && !fallbackStem.isEmpty()) ? fallbackStem : "drop";
        String name = DbusCodec.sanitizeFileName(rawName, fb);
        if (hasPlausibleExtension(name)) return name;
        String normMime = normalizeMime(mime);
        String ext = null;
        if (extFromMime != null && !normMime.isEmpty()) {
            ext = cleanExt(extFromMime.apply(normMime));
        }
        if (ext == null && !normMime.isEmpty()) {
            ext = BUILTIN_MIME_EXT.get(normMime);
        }
        if (ext == null) return name;
        if (name.endsWith(".") && name.length() > 1) name = name.substring(0, name.length() - 1);
        return name + "." + ext;
    }

    private static boolean hasPlausibleExtension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot >= name.length() - 1) return false;
        int len = name.length() - dot - 1;
        if (len < 1 || len > 10) return false;
        for (int i = dot + 1; i < name.length(); i++) {
            if (!isAsciiAlnum(name.charAt(i))) return false;
        }
        return true;
    }

    private static String cleanExt(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty() || s.length() > 10) return null;
        for (int i = 0; i < s.length(); i++) {
            if (!isAsciiAlnum(s.charAt(i))) return null;
        }
        return s;
    }

    private static boolean isAsciiAlnum(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    static List<PayloadEntry> buildFileDropPayloads(List<String> guestPaths,
                                                    File singleImageHostFile, String singleImageMime) {
        List<PayloadEntry> out = new ArrayList<>();
        String uriList = formatUriList(guestPaths);
        if (!uriList.isEmpty()) {
            out.add(PayloadEntry.ofUtf8("text/uri-list", uriList));
            out.add(PayloadEntry.ofUtf8("x-special/gnome-copied-files", formatGnomeCopiedFiles(guestPaths)));
        }
        if (singleImageHostFile != null && singleImageMime != null) {
            String norm = normalizeMime(singleImageMime);
            if (norm.startsWith("image/") && norm.length() > 6 && norm.indexOf('*') < 0) {
                out.add(PayloadEntry.ofFile(norm, singleImageHostFile));
            }
        }
        return out;
    }

    private static final Set<String> FILE_MANAGER_TOKENS = new HashSet<>(Arrays.asList(
        "dolphin", "nautilus", "thunar", "nemo", "pcmanfm", "pcmanfm-qt",
        "caja", "krusader", "spacefm", "doublecmd", "files", "org.gnome.nautilus",
        "org.kde.dolphin", "org.kde.krusader", "io.elementary.files"
    ));

    static boolean isFileManagerTarget(String appId, String title) {
        if (appId != null) {
            String a = appId.trim().toLowerCase(Locale.US);
            if (a.endsWith(".desktop")) a = a.substring(0, a.length() - 8);
            if (FILE_MANAGER_TOKENS.contains(a)) return true;
            int dot = a.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < a.length() && FILE_MANAGER_TOKENS.contains(a.substring(dot + 1))) {
                return true;
            }
        }
        if (title != null) {
            String t = title.trim().toLowerCase(Locale.US);
            return t.endsWith("— dolphin") || t.endsWith("- dolphin") || "dolphin".equals(t)
                || t.endsWith("- thunar") || "thunar".equals(t);
        }
        return false;
    }

    static List<PayloadEntry> buildTextDropPayloads(String plainText, String htmlText) {
        List<PayloadEntry> out = new ArrayList<>();
        if (plainText != null && !plainText.isEmpty()) {
            out.add(PayloadEntry.ofUtf8("text/plain;charset=utf-8", plainText));
            out.add(PayloadEntry.ofUtf8("UTF8_STRING", plainText));
            out.add(PayloadEntry.ofUtf8("text/plain", plainText));
            out.add(PayloadEntry.ofUtf8("STRING", plainText));
        }
        if (htmlText != null && !htmlText.isEmpty()) {
            out.add(PayloadEntry.ofUtf8("text/html", htmlText));
        }
        return out;
    }

    /* ---------------- X11 XDND v5 wire codec (via X11WireCodec) ---------------- */

    static byte[] x11InternAtom(String name, boolean onlyIfExists) {
        byte[] nb = name.getBytes(StandardCharsets.ISO_8859_1);
        int words = 2 + X11WireCodec.align4(nb.length) / 4;
        byte[] b = new byte[words * 4];
        b[0] = 16; /* InternAtom */
        b[1] = (byte) (onlyIfExists ? 1 : 0);
        X11WireCodec.putU16(b, 2, words);
        X11WireCodec.putU16(b, 4, nb.length);
        System.arraycopy(nb, 0, b, 8, nb.length);
        return b;
    }

    static byte[] x11CreateInputOnlyWindow(int wid, int parent, int x, int y, int w, int h) {
        byte[] b = new byte[32];
        b[0] = 1; /* CreateWindow; depth=0 (CopyFromParent) */
        X11WireCodec.putU16(b, 2, 8);
        X11WireCodec.putU32(b, 4, wid);
        X11WireCodec.putU32(b, 8, parent);
        X11WireCodec.putU16(b, 12, x);
        X11WireCodec.putU16(b, 14, y);
        X11WireCodec.putU16(b, 16, Math.max(1, w));
        X11WireCodec.putU16(b, 18, Math.max(1, h));
        X11WireCodec.putU16(b, 22, 2); /* class = InputOnly */
        return b;
    }

    static byte[] x11ChangeWindowEventMask(int window, int eventMask) {
        byte[] b = new byte[16];
        b[0] = 2; /* ChangeWindowAttributes */
        X11WireCodec.putU16(b, 2, 4);
        X11WireCodec.putU32(b, 4, window);
        X11WireCodec.putU32(b, 8, 0x00000800); /* CWEventMask */
        X11WireCodec.putU32(b, 12, eventMask);
        return b;
    }

    static byte[] x11DestroyWindow(int wid) {
        byte[] b = new byte[8];
        b[0] = 4; /* DestroyWindow */
        X11WireCodec.putU16(b, 2, 2);
        X11WireCodec.putU32(b, 4, wid);
        return b;
    }

    static byte[] x11SetSelectionOwner(int ownerWin, int selectionAtom, int time) {
        byte[] b = new byte[16];
        b[0] = 22; /* SetSelectionOwner */
        X11WireCodec.putU16(b, 2, 4);
        X11WireCodec.putU32(b, 4, ownerWin);
        X11WireCodec.putU32(b, 8, selectionAtom);
        X11WireCodec.putU32(b, 12, time);
        return b;
    }

    static byte[] x11ChangeProperty(int window, int propertyAtom, int typeAtom, int format, byte[] data) {
        if (format != 8 && format != 16 && format != 32) {
            throw new IllegalArgumentException("Invalid X11 property format: " + format);
        }
        byte[] src = data != null ? data : EMPTY_BYTES;
        int unit = format / 8;
        if ((src.length % unit) != 0) {
            throw new IllegalArgumentException("Data length not multiple of format unit");
        }
        int padded = X11WireCodec.align4(src.length);
        int words = 6 + padded / 4;
        byte[] b = new byte[words * 4];
        b[0] = 18; /* ChangeProperty; mode=0 (Replace) */
        X11WireCodec.putU16(b, 2, words);
        X11WireCodec.putU32(b, 4, window);
        X11WireCodec.putU32(b, 8, propertyAtom);
        X11WireCodec.putU32(b, 12, typeAtom);
        b[16] = (byte) format;
        X11WireCodec.putU32(b, 20, src.length / unit);
        if (src.length > 0) System.arraycopy(src, 0, b, 24, src.length);
        return b;
    }

    static byte[] x11GetProperty(int window, int propertyAtom, int typeAtom, int longOffset, int longLength) {
        byte[] b = new byte[24];
        b[0] = 20; /* GetProperty; delete=0 */
        X11WireCodec.putU16(b, 2, 6);
        X11WireCodec.putU32(b, 4, window);
        X11WireCodec.putU32(b, 8, propertyAtom);
        X11WireCodec.putU32(b, 12, typeAtom);
        X11WireCodec.putU32(b, 16, longOffset);
        X11WireCodec.putU32(b, 20, longLength);
        return b;
    }

    static byte[] x11QueryTree(int window) {
        byte[] b = new byte[8];
        b[0] = 15; /* QueryTree */
        X11WireCodec.putU16(b, 2, 2);
        X11WireCodec.putU32(b, 4, window);
        return b;
    }

    static byte[] x11GetWindowAttributes(int window) {
        byte[] b = new byte[8];
        b[0] = 3; /* GetWindowAttributes */
        X11WireCodec.putU16(b, 2, 2);
        X11WireCodec.putU32(b, 4, window);
        return b;
    }

    static byte[] x11GetGeometry(int drawable) {
        byte[] b = new byte[8];
        b[0] = 14; /* GetGeometry */
        X11WireCodec.putU16(b, 2, 2);
        X11WireCodec.putU32(b, 4, drawable);
        return b;
    }

    static byte[] x11TranslateCoordinates(int srcWin, int dstWin, int srcX, int srcY) {
        byte[] b = new byte[16];
        b[0] = 40; /* TranslateCoordinates */
        X11WireCodec.putU16(b, 2, 4);
        X11WireCodec.putU32(b, 4, srcWin);
        X11WireCodec.putU32(b, 8, dstWin);
        X11WireCodec.putU16(b, 12, srcX);
        X11WireCodec.putU16(b, 14, srcY);
        return b;
    }

    static byte[] x11SendClientMessage(int destWin, int msgTypeAtom, int targetWin,
                                       int d0, int d1, int d2, int d3, int d4) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent; propagate=0, eventMask=0 */
        X11WireCodec.putU16(b, 2, 11);
        X11WireCodec.putU32(b, 4, destWin);
        b[12] = 33; /* ClientMessage */
        b[13] = 32; /* format 32 */
        X11WireCodec.putU32(b, 16, targetWin);
        X11WireCodec.putU32(b, 20, msgTypeAtom);
        X11WireCodec.putU32(b, 24, d0);
        X11WireCodec.putU32(b, 28, d1);
        X11WireCodec.putU32(b, 32, d2);
        X11WireCodec.putU32(b, 36, d3);
        X11WireCodec.putU32(b, 40, d4);
        return b;
    }

    static byte[] x11SendSelectionNotify(int requestorWin, int selectionAtom,
                                         int targetAtom, int propertyAtom, int time) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent; propagate=0, eventMask=0 */
        X11WireCodec.putU16(b, 2, 11);
        X11WireCodec.putU32(b, 4, requestorWin);
        b[12] = 31; /* SelectionNotify */
        X11WireCodec.putU32(b, 16, time);
        X11WireCodec.putU32(b, 20, requestorWin);
        X11WireCodec.putU32(b, 24, selectionAtom);
        X11WireCodec.putU32(b, 28, targetAtom);
        X11WireCodec.putU32(b, 32, propertyAtom);
        return b;
    }

    static int[] packXdndEnterData(int srcWin, int protoVersion, int[] typeAtoms) {
        int n = typeAtoms != null ? typeAtoms.length : 0;
        int flags = ((protoVersion & 0xff) << 24) | (n > 3 ? 1 : 0);
        return new int[] {
            srcWin,
            flags,
            n > 0 ? typeAtoms[0] : 0,
            n > 1 ? typeAtoms[1] : 0,
            n > 2 ? typeAtoms[2] : 0
        };
    }

    static byte[] packInt32Array(int... values) {
        if (values == null || values.length == 0) return EMPTY_BYTES;
        byte[] b = new byte[values.length * 4];
        for (int i = 0; i < values.length; i++) X11WireCodec.putU32(b, i * 4, values[i]);
        return b;
    }

    static final class XdndStatus {
        final int targetWin;
        final boolean accepted;
        final int flags;
        final int actionAtom;

        XdndStatus(int targetWin, boolean accepted, int flags, int actionAtom) {
            this.targetWin = targetWin;
            this.accepted = accepted;
            this.flags = flags;
            this.actionAtom = actionAtom;
        }
    }

    static XdndStatus parseXdndStatus(byte[] pkt, int xdndStatusAtom) {
        if (pkt == null || pkt.length < 32) return null;
        if ((pkt[0] & 0x7f) != 33 || (pkt[1] & 0xff) != 32) return null;
        if (X11WireCodec.getU32(pkt, 8) != xdndStatusAtom) return null;
        int targetWin = X11WireCodec.getU32(pkt, 12);
        int flags = X11WireCodec.getU32(pkt, 16);
        int action = X11WireCodec.getU32(pkt, 28);
        return new XdndStatus(targetWin, (flags & 1) != 0, flags, action);
    }

    static final class SelectionRequest {
        final int time;
        final int owner;
        final int requestor;
        final int selection;
        final int target;
        final int property;

        SelectionRequest(int time, int owner, int requestor, int selection, int target, int property) {
            this.time = time;
            this.owner = owner;
            this.requestor = requestor;
            this.selection = selection;
            this.target = target;
            this.property = property;
        }
    }

    static SelectionRequest parseSelectionRequest(byte[] pkt) {
        if (pkt == null || pkt.length < 32 || (pkt[0] & 0x7f) != 30) return null;
        return new SelectionRequest(
            X11WireCodec.getU32(pkt, 4), X11WireCodec.getU32(pkt, 8), X11WireCodec.getU32(pkt, 12),
            X11WireCodec.getU32(pkt, 16), X11WireCodec.getU32(pkt, 20), X11WireCodec.getU32(pkt, 24));
    }

    /* ---------------- Window matching & coordinate projection ---------------- */

    static int scoreX11WindowMatch(String wantTitle, String wantAppId, int viewW, int viewH,
                                   String candTitle, String candWmClassInstance, String candWmClassClass,
                                   int candW, int candH, boolean isActive, boolean hasXdndAware) {
        if (candW <= 1 || candH <= 1) return -1000;
        int score = 0;
        if (hasXdndAware) score += 50;
        if (isActive) score += 25;
        if (candW >= 100 && candH >= 100) score += 10;

        String wt = wantTitle != null ? wantTitle.trim() : "";
        String ct = candTitle != null ? candTitle.trim() : "";
        if (!wt.isEmpty() && !ct.isEmpty()) {
            if (wt.equals(ct)) {
                score += 100;
            } else if (wt.equalsIgnoreCase(ct)) {
                score += 85;
            } else {
                String wlo = wt.toLowerCase(Locale.US);
                String clo = ct.toLowerCase(Locale.US);
                if (clo.contains(wlo) || wlo.contains(clo)) score += 50;
            }
        }

        String wa = wantAppId != null ? wantAppId.trim().toLowerCase(Locale.US) : "";
        if (wa.endsWith(".desktop")) wa = wa.substring(0, wa.length() - 8);
        if (!wa.isEmpty()) {
            int dot = wa.lastIndexOf('.');
            String tail = (dot >= 0 && dot < wa.length() - 1) ? wa.substring(dot + 1) : null;
            String inst = candWmClassInstance != null ? candWmClassInstance.trim().toLowerCase(Locale.US) : "";
            String cls = candWmClassClass != null ? candWmClassClass.trim().toLowerCase(Locale.US) : "";
            if (wa.equals(inst) || wa.equals(cls)) {
                score += 70;
            } else if (tail != null && (tail.equals(inst) || tail.equals(cls))) {
                score += 60;
            } else if ((wa.length() >= 2 && (inst.contains(wa) || cls.contains(wa)))
                || (inst.length() >= 2 && wa.contains(inst))
                || (cls.length() >= 2 && wa.contains(cls))
                || (tail != null && tail.length() >= 2 && (inst.contains(tail) || cls.contains(tail)))) {
                score += 40;
            } else if (!ct.isEmpty()) {
                String clo = ct.toLowerCase(Locale.US);
                if ((wa.length() >= 2 && clo.contains(wa))
                    || (tail != null && tail.length() >= 2 && clo.contains(tail))) {
                    score += 20;
                }
            }
        }

        if (viewW > 0 && viewH > 0) {
            if (candW == viewW && candH == viewH) {
                score += 30;
            } else if (Math.abs(candW - viewW) * 10 <= viewW && Math.abs(candH - viewH) * 10 <= viewH) {
                score += 20;
            } else {
                double ratio = ((double) viewW / (double) viewH) / ((double) candW / (double) candH);
                if (ratio >= 0.9 && ratio <= 1.11) score += 15;
            }
        }
        return score;
    }

    static int[] projectViewToX11Root(float viewX, float viewY, int viewW, int viewH,
                                      int winRootX, int winRootY, int winW, int winH) {
        int relX;
        if (winW <= 0) {
            relX = 0;
        } else if (viewW <= 0 || !Float.isFinite(viewX)) {
            relX = winW / 2;
        } else {
            int rawX = Math.round((viewX / (float) viewW) * (float) winW);
            relX = Math.max(0, Math.min(winW - 1, rawX));
        }

        int relY;
        if (winH <= 0) {
            relY = 0;
        } else if (viewH <= 0 || !Float.isFinite(viewY)) {
            relY = winH / 2;
        } else {
            int rawY = Math.round((viewY / (float) viewH) * (float) winH);
            relY = Math.max(0, Math.min(winH - 1, rawY));
        }
        return new int[] { winRootX + relX, winRootY + relY, relX, relY };
    }

    static boolean isReadTimeout(IOException e) {
        if (e instanceof SocketTimeoutException || e instanceof InterruptedIOException) return true;
        String msg = e.getMessage();
        if (msg == null) return false;
        String lo = msg.toLowerCase(Locale.US);
        return lo.contains("try again") || lo.contains("timed out")
            || lo.contains("timeout") || lo.contains("would block")
            || lo.contains("temporarily unavailable");
    }

    /* ---------------- Compatibility aliases (delegating to XdndClientSession & X11WireCodec) ---------------- */

    interface TimeoutSetter extends today.honkai.oronix.x11.XdndClientSession.TimeoutSetter {}

    static final class XdndClientSession extends today.honkai.oronix.x11.XdndClientSession {
        XdndClientSession(InputStream in, OutputStream out,
                          today.honkai.oronix.x11.XdndClientSession.TimeoutSetter timeoutSetter) {
            super(in, out, timeoutSetter);
        }
    }

    static int align4(int n) { return X11WireCodec.align4(n); }
    static int u16(byte[] b, int o) { return X11WireCodec.getU16(b, o); }
    static int i16(byte[] b, int o) { return X11WireCodec.getI16(b, o); }
    static int u32(byte[] b, int o) { return X11WireCodec.getU32(b, o); }
    static void putU16(byte[] b, int o, int v) { X11WireCodec.putU16(b, o, v); }
    static void putU32(byte[] b, int o, int v) { X11WireCodec.putU32(b, o, v); }
}
