package today.honkai.oronix;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Pure-Java DnD payload/MIME helpers and X11 XDND v5 wire codec/session (no Android deps). */
final class DndLogic {
    static final int MAX_OFFER_MIMES = 16;
    static final int MAX_PAYLOAD_BYTES = 32 * 1024 * 1024;
    static final int INCR_THRESHOLD_BYTES = 196608; /* 192 KiB, safely below 256 KiB X11 max_request_length */
    static final int INCR_CHUNK_BYTES = 131072;     /* 128 KiB chunks */
    static final int PROPERTY_CHANGE_MASK = 0x00400000;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final byte[] SETUP_REQ = { 'l', 0, 11, 0, 0, 0, 0, 0, 0, 0, 0, 0 };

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

    static final class PayloadEntry {
        final String mime;
        final byte[] bytes;
        final File file;

        private PayloadEntry(String mime, byte[] bytes, File file) {
            if (mime == null || mime.isEmpty()) throw new IllegalArgumentException("Empty MIME");
            this.mime = mime;
            this.bytes = bytes;
            this.file = file;
        }

        static PayloadEntry ofBytes(String mime, byte[] bytes) {
            return new PayloadEntry(mime, bytes != null ? bytes : EMPTY_BYTES, null);
        }

        static PayloadEntry ofUtf8(String mime, String text) {
            return new PayloadEntry(mime, text != null ? text.getBytes(StandardCharsets.UTF_8) : EMPTY_BYTES, null);
        }

        static PayloadEntry ofFile(String mime, File file) {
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

    private static final java.util.Set<String> FILE_MANAGER_TOKENS = new java.util.HashSet<>(Arrays.asList(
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

    /* ---------------- X11 XDND v5 wire codec (little-endian) ---------------- */

    static byte[] x11InternAtom(String name, boolean onlyIfExists) {
        byte[] nb = name.getBytes(StandardCharsets.ISO_8859_1);
        int words = 2 + align4(nb.length) / 4;
        byte[] b = new byte[words * 4];
        b[0] = 16; /* InternAtom */
        b[1] = (byte) (onlyIfExists ? 1 : 0);
        putU16(b, 2, words);
        putU16(b, 4, nb.length);
        System.arraycopy(nb, 0, b, 8, nb.length);
        return b;
    }

    static byte[] x11CreateInputOnlyWindow(int wid, int parent, int x, int y, int w, int h) {
        byte[] b = new byte[32];
        b[0] = 1; /* CreateWindow; depth=0 (CopyFromParent) */
        putU16(b, 2, 8);
        putU32(b, 4, wid);
        putU32(b, 8, parent);
        putU16(b, 12, x);
        putU16(b, 14, y);
        putU16(b, 16, Math.max(1, w));
        putU16(b, 18, Math.max(1, h));
        putU16(b, 22, 2); /* class = InputOnly */
        return b;
    }

    static byte[] x11ChangeWindowEventMask(int window, int eventMask) {
        byte[] b = new byte[16];
        b[0] = 2; /* ChangeWindowAttributes */
        putU16(b, 2, 4);
        putU32(b, 4, window);
        putU32(b, 8, 0x00000800); /* CWEventMask */
        putU32(b, 12, eventMask);
        return b;
    }

    static byte[] x11DestroyWindow(int wid) {
        byte[] b = new byte[8];
        b[0] = 4; /* DestroyWindow */
        putU16(b, 2, 2);
        putU32(b, 4, wid);
        return b;
    }

    static byte[] x11SetSelectionOwner(int ownerWin, int selectionAtom, int time) {
        byte[] b = new byte[16];
        b[0] = 22; /* SetSelectionOwner */
        putU16(b, 2, 4);
        putU32(b, 4, ownerWin);
        putU32(b, 8, selectionAtom);
        putU32(b, 12, time);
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
        int padded = align4(src.length);
        int words = 6 + padded / 4;
        byte[] b = new byte[words * 4];
        b[0] = 18; /* ChangeProperty; mode=0 (Replace) */
        putU16(b, 2, words);
        putU32(b, 4, window);
        putU32(b, 8, propertyAtom);
        putU32(b, 12, typeAtom);
        b[16] = (byte) format;
        putU32(b, 20, src.length / unit);
        if (src.length > 0) System.arraycopy(src, 0, b, 24, src.length);
        return b;
    }

    static byte[] x11GetProperty(int window, int propertyAtom, int typeAtom, int longOffset, int longLength) {
        byte[] b = new byte[24];
        b[0] = 20; /* GetProperty; delete=0 */
        putU16(b, 2, 6);
        putU32(b, 4, window);
        putU32(b, 8, propertyAtom);
        putU32(b, 12, typeAtom);
        putU32(b, 16, longOffset);
        putU32(b, 20, longLength);
        return b;
    }

    static byte[] x11QueryTree(int window) {
        byte[] b = new byte[8];
        b[0] = 15; /* QueryTree */
        putU16(b, 2, 2);
        putU32(b, 4, window);
        return b;
    }

    static byte[] x11GetWindowAttributes(int window) {
        byte[] b = new byte[8];
        b[0] = 3; /* GetWindowAttributes */
        putU16(b, 2, 2);
        putU32(b, 4, window);
        return b;
    }

    static byte[] x11GetGeometry(int drawable) {
        byte[] b = new byte[8];
        b[0] = 14; /* GetGeometry */
        putU16(b, 2, 2);
        putU32(b, 4, drawable);
        return b;
    }

    static byte[] x11TranslateCoordinates(int srcWin, int dstWin, int srcX, int srcY) {
        byte[] b = new byte[16];
        b[0] = 40; /* TranslateCoordinates */
        putU16(b, 2, 4);
        putU32(b, 4, srcWin);
        putU32(b, 8, dstWin);
        putU16(b, 12, srcX);
        putU16(b, 14, srcY);
        return b;
    }

    static byte[] x11SendClientMessage(int destWin, int msgTypeAtom, int targetWin,
                                       int d0, int d1, int d2, int d3, int d4) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent; propagate=0, eventMask=0 */
        putU16(b, 2, 11);
        putU32(b, 4, destWin);
        b[12] = 33; /* ClientMessage */
        b[13] = 32; /* format 32 */
        putU32(b, 16, targetWin);
        putU32(b, 20, msgTypeAtom);
        putU32(b, 24, d0);
        putU32(b, 28, d1);
        putU32(b, 32, d2);
        putU32(b, 36, d3);
        putU32(b, 40, d4);
        return b;
    }

    static byte[] x11SendSelectionNotify(int requestorWin, int selectionAtom,
                                         int targetAtom, int propertyAtom, int time) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent; propagate=0, eventMask=0 */
        putU16(b, 2, 11);
        putU32(b, 4, requestorWin);
        b[12] = 31; /* SelectionNotify */
        putU32(b, 16, time);
        putU32(b, 20, requestorWin);
        putU32(b, 24, selectionAtom);
        putU32(b, 28, targetAtom);
        putU32(b, 32, propertyAtom);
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
        for (int i = 0; i < values.length; i++) putU32(b, i * 4, values[i]);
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
        if (u32(pkt, 8) != xdndStatusAtom) return null;
        int targetWin = u32(pkt, 12);
        int flags = u32(pkt, 16);
        int action = u32(pkt, 28);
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
            u32(pkt, 4), u32(pkt, 8), u32(pkt, 12),
            u32(pkt, 16), u32(pkt, 20), u32(pkt, 24));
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

    /* ---------------- Pure-Java XDND v5 client session ---------------- */

    interface TimeoutSetter {
        void setTimeoutMs(int ms) throws IOException;
    }

    static final class XdndClientSession {
        private static final String[] FIXED_ATOMS = {
            "XdndAware", "XdndProxy", "XdndEnter", "XdndPosition", "XdndStatus",
            "XdndDrop", "XdndLeave", "XdndFinished", "XdndSelection", "XdndActionCopy",
            "XdndTypeList", "TARGETS", "TIMESTAMP", "ATOM", "INTEGER", "INCR",
            "_NET_WM_NAME", "WM_NAME", "WM_CLASS", "_NET_ACTIVE_WINDOW",
            "UTF8_STRING", "STRING"
        };

        private final InputStream in;
        private final OutputStream out;
        private final TimeoutSetter timeoutSetter;
        private final Deque<byte[]> pendingEvents = new ArrayDeque<>();
        private int seq;

        int ioTimeoutMs = 2000;
        int pollSliceMs = 200;
        int timestampTimeoutMs = 200;
        int statusTimeoutMs = 1000;
        int transferIdleMs = 3000;
        int transferMaxMs = 10000;

        XdndClientSession(InputStream in, OutputStream out, TimeoutSetter timeoutSetter) {
            this.in = in;
            this.out = out;
            this.timeoutSetter = timeoutSetter;
        }

        private static final class Reply {
            final byte[] hdr;
            final byte[] body;

            Reply(byte[] hdr, byte[] body) {
                this.hdr = hdr;
                this.body = body;
            }
        }

        static final class IncrTransfer implements Closeable {
            final int requestor;
            final int property;
            final int targetAtom;
            private final byte[] memBytes;
            private final InputStream stream;
            private final int maxBytes;
            private int offset;
            private boolean streamClosed;
            boolean eofSent;

            IncrTransfer(int requestor, int property, int targetAtom,
                         byte[] memBytes, InputStream stream, int maxBytes) {
                this.requestor = requestor;
                this.property = property;
                this.targetAtom = targetAtom;
                this.memBytes = memBytes;
                this.stream = stream;
                this.maxBytes = Math.max(0, maxBytes);
                this.streamClosed = (stream == null);
            }

            static IncrTransfer open(int requestor, int property, int targetAtom,
                                     PayloadEntry entry, int maxBytes) throws IOException {
                if (entry.bytes != null) {
                    return new IncrTransfer(requestor, property, targetAtom, entry.bytes, null,
                        Math.min(entry.bytes.length, maxBytes));
                }
                return new IncrTransfer(requestor, property, targetAtom, null,
                    entry.openStream(), maxBytes);
            }

            boolean isClosed() {
                return streamClosed;
            }

            /** Reads at most chunkSize bytes without buffering the full payload; returns null on EOF. */
            byte[] readNextChunk(int chunkSize) throws IOException {
                int rem = maxBytes - offset;
                if (rem <= 0 || chunkSize <= 0) {
                    closeQuietly();
                    return null;
                }
                int want = Math.min(chunkSize, rem);
                if (memBytes != null) {
                    int avail = Math.min(want, memBytes.length - offset);
                    if (avail <= 0) return null;
                    byte[] slice = Arrays.copyOfRange(memBytes, offset, offset + avail);
                    offset += avail;
                    return slice;
                }
                if (streamClosed || stream == null) return null;
                byte[] buf = new byte[want];
                int got = 0;
                boolean hitEof = false;
                try {
                    while (got < want) {
                        int r = stream.read(buf, got, want - got);
                        if (r < 0) {
                            hitEof = true;
                            break;
                        }
                        got += r;
                    }
                } catch (IOException e) {
                    closeQuietly();
                    throw e;
                }
                if (got <= 0) {
                    closeQuietly();
                    return null;
                }
                offset += got;
                if (hitEof || offset >= maxBytes) {
                    closeQuietly();
                }
                return got == buf.length ? buf : Arrays.copyOf(buf, got);
            }

            @Override
            public void close() throws IOException {
                if (streamClosed) return;
                streamClosed = true;
                if (stream != null) stream.close();
            }

            void closeQuietly() {
                try { close(); } catch (IOException ignored) {}
            }
        }

        boolean performDrop(String winTitle, String winAppId,
                            float viewX, float viewY, int viewW, int viewH,
                            List<PayloadEntry> entries) throws IOException {
            if (entries == null || entries.isEmpty()) return false;
            setTimeout(ioTimeoutMs);

            /* 1. X11 setup handshake */
            out.write(SETUP_REQ);
            out.flush();
            byte[] shdr = new byte[8];
            readFull(shdr, 8);
            if (shdr[0] != 1) throw new IOException("X11 setup failed status=" + (shdr[0] & 0xff));
            int extra = u16(shdr, 6) * 4;
            if (extra < 32 || extra > 1024 * 1024) throw new IOException("X11 setup size=" + extra);
            byte[] sbody = new byte[extra];
            readFull(sbody, extra);
            int ridBase = u32(sbody, 4);
            int ridMask = u32(sbody, 8);
            int vendorLen = u16(sbody, 16);
            int maxReqUnits = u16(sbody, 18);
            int maxReqBytes = maxReqUnits > 0 ? maxReqUnits * 4 : (65535 * 4);
            int numScreens = sbody[20] & 0xff;
            int numFormats = sbody[21] & 0xff;
            int screenOff = 32 + align4(vendorLen) + 8 * numFormats;
            if (numScreens < 1 || screenOff + 4 > sbody.length) {
                throw new IOException("Invalid X11 setup screen layout");
            }
            int rootWin = u32(sbody, screenOff);
            int directLimit = Math.min(INCR_THRESHOLD_BYTES, Math.max(4096, maxReqBytes - 64));
            int incrChunk = Math.min(INCR_CHUNK_BYTES, directLimit);

            /* 2. Pipelined InternAtom for XDND/ICCCM/EWMH + payload MIMEs */
            LinkedHashSet<String> atomNames = new LinkedHashSet<>(Arrays.asList(FIXED_ATOMS));
            for (PayloadEntry e : entries) atomNames.add(e.mime);
            List<String> nameList = new ArrayList<>(atomNames);
            int[] internSeqs = new int[nameList.size()];
            for (int i = 0; i < nameList.size(); i++) {
                internSeqs[i] = sendReq(x11InternAtom(nameList.get(i), false));
            }
            out.flush();
            Map<String, Integer> atoms = new HashMap<>(nameList.size() * 2);
            for (int i = 0; i < nameList.size(); i++) {
                Reply r = readReplyForSeq(internSeqs[i]);
                if (r != null) atoms.put(nameList.get(i), u32(r.hdr, 8));
            }

            int xdndAware = atom(atoms, "XdndAware");
            int xdndProxy = atom(atoms, "XdndProxy");
            int xdndEnter = atom(atoms, "XdndEnter");
            int xdndPos = atom(atoms, "XdndPosition");
            int xdndStatus = atom(atoms, "XdndStatus");
            int xdndDrop = atom(atoms, "XdndDrop");
            int xdndLeave = atom(atoms, "XdndLeave");
            int xdndFinished = atom(atoms, "XdndFinished");
            int xdndSelection = atom(atoms, "XdndSelection");
            int xdndActionCopy = atom(atoms, "XdndActionCopy");
            int xdndTypeList = atom(atoms, "XdndTypeList");
            int targetsAtom = atom(atoms, "TARGETS");
            int timestampAtom = atom(atoms, "TIMESTAMP");
            int atomAtom = atom(atoms, "ATOM");
            int integerAtom = atom(atoms, "INTEGER");
            int incrAtom = atom(atoms, "INCR");
            int netWmName = atom(atoms, "_NET_WM_NAME");
            int wmName = atom(atoms, "WM_NAME");
            int wmClass = atom(atoms, "WM_CLASS");
            int netActive = atom(atoms, "_NET_ACTIVE_WINDOW");
            if (xdndAware == 0 || xdndSelection == 0 || xdndEnter == 0 || xdndPos == 0 || xdndDrop == 0) {
                return false;
            }

            Map<Integer, PayloadEntry> targetToEntry = new LinkedHashMap<>();
            for (PayloadEntry e : entries) {
                int ma = atom(atoms, e.mime);
                if (ma != 0 && !targetToEntry.containsKey(ma)) targetToEntry.put(ma, e);
            }
            if (targetToEntry.isEmpty()) return false;
            int[] mimeAtoms = new int[targetToEntry.size()];
            int mi = 0;
            for (Integer ma : targetToEntry.keySet()) mimeAtoms[mi++] = ma;

            /* 3. Find best Viewable top-level window under root (no input-focus requirement) */
            int activeWin = getPropUint32(rootWin, netActive);
            int[] topWins = queryChildren(rootWin);
            if (topWins.length == 0) return false;

            int bestWin = 0, bestW = 0, bestH = 0, bestGeomX = 0, bestGeomY = 0, bestTopAware = 0;
            int bestScore = Integer.MIN_VALUE;
            for (int w : topWins) {
                int sAttr = sendReq(x11GetWindowAttributes(w));
                int sGeom = sendReq(x11GetGeometry(w));
                out.flush();
                Reply rAttr = readReplyForSeq(sAttr);
                Reply rGeom = readReplyForSeq(sGeom);
                if (rAttr == null || rGeom == null) continue;
                int mapState = rAttr.hdr[26] & 0xff;
                int winClass = u16(rAttr.hdr, 12);
                if (mapState != 2 || winClass == 2) continue; /* Viewable InputOutput only */
                int cw = u16(rGeom.hdr, 16);
                int ch = u16(rGeom.hdr, 18);
                if (cw <= 1 || ch <= 1) continue;

                int sNetName = sendReq(x11GetProperty(w, netWmName, 0, 0, 256));
                int sWmName = sendReq(x11GetProperty(w, wmName, 0, 0, 256));
                int sClass = sendReq(x11GetProperty(w, wmClass, 0, 0, 64));
                int sAware = sendReq(x11GetProperty(w, xdndAware, 0, 0, 1));
                out.flush();
                String title = extractStringProp(readReplyForSeq(sNetName));
                String fallbackTitle = extractStringProp(readReplyForSeq(sWmName));
                if (title.isEmpty()) title = fallbackTitle;
                String[] clsPair = extractWmClass(readReplyForSeq(sClass));
                int awareVer = extractUint32Prop(readReplyForSeq(sAware));

                int score = scoreX11WindowMatch(
                    winTitle, winAppId, viewW, viewH,
                    title, clsPair[0], clsPair[1], cw, ch,
                    w == activeWin, awareVer >= 3);
                if (score >= bestScore) { /* >= breaks ties toward topmost Z-order child */
                    bestScore = score;
                    bestWin = w;
                    bestW = cw;
                    bestH = ch;
                    bestGeomX = i16(rGeom.hdr, 12);
                    bestGeomY = i16(rGeom.hdr, 14);
                    bestTopAware = awareVer;
                }
            }
            if (bestWin == 0) return false;

            /* 4. Project view coordinates to X11 root and resolve XdndAware + XdndProxy */
            int winRootX = bestGeomX, winRootY = bestGeomY;
            int sTrans = sendReq(x11TranslateCoordinates(bestWin, rootWin, 0, 0));
            out.flush();
            Reply rTrans = readReplyForSeq(sTrans);
            if (rTrans != null) {
                winRootX = i16(rTrans.hdr, 12);
                winRootY = i16(rTrans.hdr, 14);
            }
            int[] proj = projectViewToX11Root(viewX, viewY, viewW, viewH, winRootX, winRootY, bestW, bestH);
            int xRoot = proj[0], yRoot = proj[1], relX = proj[2], relY = proj[3];

            int awareWin = 0;
            int awareVer = 0;
            if (bestTopAware >= 3) {
                awareWin = bestWin;
                awareVer = bestTopAware;
            } else {
                int[] found = findDeepestAwareChild(bestWin, relX, relY, xdndAware);
                awareWin = found[0];
                awareVer = found[1];
            }
            if (awareWin == 0 || awareVer < 3) return false;
            int protoVer = Math.min(5, awareVer);

            int destWin = awareWin;
            int proxy = getPropUint32(awareWin, xdndProxy);
            if (proxy != 0 && proxy != awareWin) {
                int proxySelf = getPropUint32(proxy, xdndProxy);
                if (proxySelf == proxy) {
                    int proxyAware = getPropUint32(proxy, xdndAware);
                    if (proxyAware >= 3) protoVer = Math.min(5, proxyAware);
                    destWin = proxy;
                }
            }

            /* 5. Create InputOnly source window, fetch ICCCM server timestamp, claim XdndSelection */
            int lowBit = ridMask != 0 ? (ridMask & -ridMask) : 1;
            int srcWin = ridBase | lowBit;
            sendReq(x11CreateInputOnlyWindow(srcWin, rootWin, 0, 0, 1, 1));
            List<IncrTransfer> activeIncrs = new ArrayList<>();
            try {
                int serverTime = fetchServerTimestamp(srcWin, xdndSelection, atomAtom);
                sendReq(x11SetSelectionOwner(srcWin, xdndSelection, serverTime));
                if (mimeAtoms.length > 3 && xdndTypeList != 0) {
                    sendReq(x11ChangeProperty(srcWin, xdndTypeList, atomAtom, 32, packInt32Array(mimeAtoms)));
                }

                /* 6. Send XdndEnter + XdndPosition */
                int[] enter = packXdndEnterData(srcWin, protoVer, mimeAtoms);
                sendReq(x11SendClientMessage(destWin, xdndEnter, awareWin,
                    enter[0], enter[1], enter[2], enter[3], enter[4]));
                int packedPos = ((xRoot & 0xffff) << 16) | (yRoot & 0xffff);
                sendReq(x11SendClientMessage(destWin, xdndPos, awareWin,
                    srcWin, 0, packedPos, serverTime, xdndActionCopy));
                out.flush();

                /* 7. Event loop: Phase 1 waits for XdndStatus (servicing early SelectionRequests) */
                setTimeout(pollSliceMs);
                boolean[] servedPayload = { false };
                XdndStatus status = null;
                long statusDeadline = nowMs() + statusTimeoutMs;
                while (nowMs() < statusDeadline) {
                    byte[] ev = readEventOrTimeout();
                    if (ev == null) continue;
                    int evType = ev[0] & 0x7f;
                    if (evType == 30) {
                        handleSelectionRequest(parseSelectionRequest(ev), xdndSelection, targetsAtom,
                            timestampAtom, atomAtom, integerAtom, incrAtom, mimeAtoms, targetToEntry,
                            directLimit, serverTime, activeIncrs, servedPayload);
                    } else if (evType == 28) {
                        handlePropertyNotify(ev, activeIncrs, incrChunk, servedPayload);
                    } else if (evType == 33) {
                        XdndStatus st = parseXdndStatus(ev, xdndStatus);
                        if (st != null) { status = st; break; }
                    }
                }
                if (status == null || !status.accepted) {
                    sendReq(x11SendClientMessage(destWin, xdndLeave, awareWin, srcWin, 0, 0, 0, 0));
                    out.flush();
                    return false;
                }

                /* Phase 2: Send XdndDrop and service SelectionRequests / INCR / XdndFinished */
                sendReq(x11SendClientMessage(destWin, xdndDrop, awareWin, srcWin, 0, serverTime, 0, 0));
                out.flush();

                long now = nowMs();
                long maxDeadline = now + transferMaxMs;
                long idleDeadline = now + transferIdleMs;
                boolean finished = false;
                boolean finishedOk = true;
                while (nowMs() < maxDeadline && nowMs() < idleDeadline) {
                    byte[] ev = readEventOrTimeout();
                    if (ev == null) continue;
                    int evType = ev[0] & 0x7f;
                    if (evType == 30) {
                        handleSelectionRequest(parseSelectionRequest(ev), xdndSelection, targetsAtom,
                            timestampAtom, atomAtom, integerAtom, incrAtom, mimeAtoms, targetToEntry,
                            directLimit, serverTime, activeIncrs, servedPayload);
                        idleDeadline = nowMs() + transferIdleMs;
                    } else if (evType == 28) {
                        if (handlePropertyNotify(ev, activeIncrs, incrChunk, servedPayload)) {
                            idleDeadline = nowMs() + transferIdleMs;
                        }
                    } else if (evType == 33) {
                        if ((ev[1] & 0xff) == 32 && u32(ev, 8) == xdndFinished) {
                            finished = true;
                            int flags = u32(ev, 16);
                            if (protoVer >= 5 && (flags & 1) == 0 && !servedPayload[0]) {
                                finishedOk = false;
                            }
                            break;
                        }
                    } else if (evType == 29 && activeIncrs.isEmpty()) {
                        break; /* SelectionClear */
                    }
                }
                return finished ? finishedOk : (servedPayload[0] && allIncrsDone(activeIncrs));
            } finally {
                for (IncrTransfer tr : activeIncrs) {
                    tr.closeQuietly();
                }
                activeIncrs.clear();
                try {
                    sendReq(x11DestroyWindow(srcWin));
                    out.flush();
                } catch (IOException ignored) {}
            }
        }

        private int[] findDeepestAwareChild(int topWin, int relX, int relY, int xdndAware) throws IOException {
            int curWin = topWin, curX = relX, curY = relY;
            int foundWin = 0, foundVer = 0;
            for (int depth = 0; depth < 8; depth++) {
                int[] kids = queryChildren(curWin);
                if (kids.length == 0) break;
                int hitWin = 0, hitCx = 0, hitCy = 0;
                for (int i = kids.length - 1; i >= 0; i--) {
                    int kid = kids[i];
                    int sa = sendReq(x11GetWindowAttributes(kid));
                    int sg = sendReq(x11GetGeometry(kid));
                    out.flush();
                    Reply ra = readReplyForSeq(sa);
                    Reply rg = readReplyForSeq(sg);
                    if (ra == null || rg == null || (ra.hdr[26] & 0xff) != 2) continue;
                    int cx = i16(rg.hdr, 12), cy = i16(rg.hdr, 14);
                    int cw = u16(rg.hdr, 16), ch = u16(rg.hdr, 18);
                    if (curX >= cx && curX < cx + cw && curY >= cy && curY < cy + ch) {
                        hitWin = kid;
                        hitCx = cx;
                        hitCy = cy;
                        int ver = getPropUint32(kid, xdndAware);
                        if (ver >= 3) { foundWin = kid; foundVer = ver; }
                        break;
                    }
                }
                if (hitWin == 0) break;
                curWin = hitWin;
                curX -= hitCx;
                curY -= hitCy;
            }
            if (foundWin != 0) return new int[] { foundWin, foundVer };

            /* Fallback: largest direct viewable XdndAware child if hit-test landed on a border */
            int[] direct = queryChildren(topWin);
            long bestArea = -1;
            for (int i = direct.length - 1; i >= 0; i--) {
                int kid = direct[i];
                int sa = sendReq(x11GetWindowAttributes(kid));
                int sg = sendReq(x11GetGeometry(kid));
                int sp = sendReq(x11GetProperty(kid, xdndAware, 0, 0, 1));
                out.flush();
                Reply ra = readReplyForSeq(sa);
                Reply rg = readReplyForSeq(sg);
                int ver = extractUint32Prop(readReplyForSeq(sp));
                if (ra == null || rg == null || (ra.hdr[26] & 0xff) != 2 || ver < 3) continue;
                long area = (long) u16(rg.hdr, 16) * (long) u16(rg.hdr, 18);
                if (area > bestArea) {
                    bestArea = area;
                    foundWin = kid;
                    foundVer = ver;
                }
            }
            return new int[] { foundWin, foundVer };
        }

        private int fetchServerTimestamp(int srcWin, int propAtom, int typeAtom) throws IOException {
            /* ICCCM zero-length ChangeProperty yields an authoritative X11 server timestamp so Qt5 updates target_time. */
            sendReq(x11ChangeWindowEventMask(srcWin, PROPERTY_CHANGE_MASK));
            sendReq(x11ChangeProperty(srcWin, propAtom, typeAtom != 0 ? typeAtom : 4, 8, EMPTY_BYTES));
            out.flush();
            int serverTime = 0;
            long deadline = nowMs() + timestampTimeoutMs;
            while (true) {
                long rem = deadline - nowMs();
                if (rem <= 0) break;
                setTimeout((int) Math.max(1L, Math.min(rem, pollSliceMs)));
                byte[] ev = readWireEventOrTimeout();
                if (ev == null) continue;
                if ((ev[0] & 0x7f) == 28 && u32(ev, 4) == srcWin) {
                    serverTime = u32(ev, 12);
                    break;
                }
                pendingEvents.addLast(ev);
            }
            setTimeout(ioTimeoutMs);
            sendReq(x11ChangeWindowEventMask(srcWin, 0));
            return serverTime;
        }

        private void handleSelectionRequest(SelectionRequest req, int xdndSelection,
                                            int targetsAtom, int timestampAtom,
                                            int atomAtom, int integerAtom, int incrAtom,
                                            int[] mimeAtoms, Map<Integer, PayloadEntry> targetToEntry,
                                            int directLimit, int serverTime, List<IncrTransfer> activeIncrs,
                                            boolean[] servedPayload) throws IOException {
            if (req == null) return;
            if (req.selection != xdndSelection) {
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                out.flush();
                return;
            }
            int prop = req.property != 0 ? req.property : req.target;
            if (req.target == targetsAtom) {
                int[] list = new int[2 + mimeAtoms.length];
                list[0] = targetsAtom;
                list[1] = timestampAtom;
                System.arraycopy(mimeAtoms, 0, list, 2, mimeAtoms.length);
                sendReq(x11ChangeProperty(req.requestor, prop, atomAtom, 32, packInt32Array(list)));
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
                out.flush();
                return;
            }
            if (req.target == timestampAtom) {
                int ts = serverTime != 0 ? serverTime : req.time;
                sendReq(x11ChangeProperty(req.requestor, prop, integerAtom, 32, packInt32Array(ts)));
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
                out.flush();
                return;
            }
            PayloadEntry entry = targetToEntry.get(req.target);
            if (entry == null) {
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                out.flush();
                return;
            }
            long len = entry.byteLength();
            if (len < 0L || len > MAX_PAYLOAD_BYTES) {
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                out.flush();
                return;
            }
            if (len <= directLimit) {
                byte[] data;
                try {
                    data = entry.loadBytes(directLimit);
                } catch (IOException e) {
                    data = null;
                }
                if (data == null) {
                    sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                    out.flush();
                    return;
                }
                sendReq(x11ChangeProperty(req.requestor, prop, req.target, 8, data));
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
                out.flush();
                servedPayload[0] = true;
            } else {
                IncrTransfer tr;
                try {
                    tr = IncrTransfer.open(req.requestor, prop, req.target, entry, MAX_PAYLOAD_BYTES);
                } catch (IOException e) {
                    sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                    out.flush();
                    return;
                }
                for (Iterator<IncrTransfer> it = activeIncrs.iterator(); it.hasNext(); ) {
                    IncrTransfer old = it.next();
                    if (old.requestor == req.requestor && old.property == prop) {
                        old.closeQuietly();
                        it.remove();
                    }
                }
                activeIncrs.add(tr);
                sendReq(x11ChangeWindowEventMask(req.requestor, PROPERTY_CHANGE_MASK));
                sendReq(x11ChangeProperty(req.requestor, prop, incrAtom, 32, packInt32Array((int) len)));
                sendReq(x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
                out.flush();
            }
        }

        private boolean handlePropertyNotify(byte[] ev, List<IncrTransfer> activeIncrs,
                                             int incrChunk, boolean[] servedPayload) throws IOException {
            if ((ev[16] & 0xff) != 1 || activeIncrs.isEmpty()) return false; /* state == 1 (Deleted) */
            int win = u32(ev, 4);
            int prop = u32(ev, 8);
            Iterator<IncrTransfer> it = activeIncrs.iterator();
            while (it.hasNext()) {
                IncrTransfer tr = it.next();
                if (tr.requestor != win || tr.property != prop) continue;
                if (tr.eofSent) {
                    tr.closeQuietly();
                    it.remove();
                    return true;
                }
                byte[] slice;
                try {
                    slice = tr.readNextChunk(incrChunk);
                } catch (IOException e) {
                    tr.closeQuietly();
                    sendReq(x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, EMPTY_BYTES));
                    out.flush();
                    tr.eofSent = true;
                    it.remove();
                    return true;
                }
                if (slice != null && slice.length > 0) {
                    sendReq(x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, slice));
                    out.flush();
                } else {
                    tr.closeQuietly();
                    sendReq(x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, EMPTY_BYTES));
                    out.flush();
                    tr.eofSent = true;
                    servedPayload[0] = true;
                }
                return true;
            }
            return false;
        }

        private int[] queryChildren(int win) throws IOException {
            int s = sendReq(x11QueryTree(win));
            out.flush();
            Reply r = readReplyForSeq(s);
            if (r == null) return new int[0];
            int count = Math.min(u16(r.hdr, 16), r.body.length / 4);
            int[] outIds = new int[count];
            for (int i = 0; i < count; i++) outIds[i] = u32(r.body, i * 4);
            return outIds;
        }

        private int getPropUint32(int win, int propAtom) throws IOException {
            if (propAtom == 0) return 0;
            int s = sendReq(x11GetProperty(win, propAtom, 0, 0, 1));
            out.flush();
            return extractUint32Prop(readReplyForSeq(s));
        }

        private int sendReq(byte[] req) throws IOException {
            out.write(req);
            return ++seq;
        }

        private Reply readReplyForSeq(int expectedSeq) throws IOException {
            int want = expectedSeq & 0xffff;
            byte[] pkt = new byte[32];
            while (true) {
                readFull(pkt, 32);
                int type = pkt[0] & 0x7f;
                if (type == 0) {
                    if (u16(pkt, 2) == want) return null;
                    continue;
                }
                if (type == 1) {
                    int extra = u32(pkt, 4);
                    if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                    byte[] body = extra > 0 ? new byte[extra * 4] : EMPTY_BYTES;
                    if (body.length > 0) readFull(body, body.length);
                    if (u16(pkt, 2) == want) return new Reply(Arrays.copyOf(pkt, 32), body);
                    continue;
                }
                if (type == 35) {
                    drainExtra(pkt);
                    continue;
                }
                pendingEvents.addLast(Arrays.copyOf(pkt, 32));
            }
        }

        private byte[] readEventOrTimeout() throws IOException {
            if (!pendingEvents.isEmpty()) return pendingEvents.removeFirst();
            return readWireEventOrTimeout();
        }

        private byte[] readWireEventOrTimeout() throws IOException {
            byte[] pkt = new byte[32];
            while (true) {
                int first;
                try {
                    first = in.read(pkt, 0, 32);
                } catch (IOException e) {
                    if (isReadTimeout(e)) return null;
                    throw e;
                }
                if (first <= 0) throw new IOException("X11 socket EOF");
                if (first < 32) readFull(pkt, first, 32 - first);
                int type = pkt[0] & 0x7f;
                if (type == 0) continue;
                if (type == 1 || type == 35) {
                    drainExtra(pkt);
                    continue;
                }
                return pkt;
            }
        }

        private void drainExtra(byte[] pkt) throws IOException {
            int extra = u32(pkt, 4);
            if (extra < 0 || extra > 65536) throw new IOException("X11 packet extra=" + extra);
            if (extra > 0) readFull(new byte[extra * 4], extra * 4);
        }

        private void readFull(byte[] buf, int n) throws IOException {
            readFull(buf, 0, n);
        }

        private static boolean allIncrsDone(List<IncrTransfer> activeIncrs) {
            for (IncrTransfer tr : activeIncrs) {
                if (!tr.eofSent) return false;
            }
            return true;
        }

        private void readFull(byte[] buf, int off, int n) throws IOException {
            int got = 0;
            int retries = 0;
            while (got < n) {
                int r;
                try {
                    r = in.read(buf, off + got, n - got);
                } catch (IOException e) {
                    if (isReadTimeout(e) && (off + got) > 0 && ++retries <= 10) continue; /* finish partial packet without desync */
                    throw e;
                }
                if (r <= 0) throw new IOException("X11 socket EOF");
                got += r;
                retries = 0;
            }
        }

        private void setTimeout(int ms) throws IOException {
            if (timeoutSetter != null) timeoutSetter.setTimeoutMs(ms);
        }

        private static long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }

        private static int atom(Map<String, Integer> map, String name) {
            Integer v = map.get(name);
            return v != null ? v : 0;
        }

        private static int extractUint32Prop(Reply r) {
            if (r == null || (r.hdr[1] & 0xff) != 32 || u32(r.hdr, 16) < 1 || r.body.length < 4) return 0;
            return u32(r.body, 0);
        }

        private static String extractStringProp(Reply r) {
            if (r == null || (r.hdr[1] & 0xff) != 8) return "";
            int n = Math.min(u32(r.hdr, 16), r.body.length);
            while (n > 0 && r.body[n - 1] == 0) n--;
            return n > 0 ? new String(r.body, 0, n, StandardCharsets.UTF_8) : "";
        }

        private static String[] extractWmClass(Reply r) {
            if (r == null || (r.hdr[1] & 0xff) != 8) return new String[] { "", "" };
            int n = Math.min(u32(r.hdr, 16), r.body.length);
            int nul1 = -1;
            for (int i = 0; i < n; i++) {
                if (r.body[i] == 0) { nul1 = i; break; }
            }
            if (nul1 < 0) return new String[] { new String(r.body, 0, n, StandardCharsets.UTF_8), "" };
            String inst = new String(r.body, 0, nul1, StandardCharsets.UTF_8);
            int start2 = nul1 + 1;
            int nul2 = n;
            for (int i = start2; i < n; i++) {
                if (r.body[i] == 0) { nul2 = i; break; }
            }
            String cls = start2 < nul2 ? new String(r.body, start2, nul2 - start2, StandardCharsets.UTF_8) : "";
            return new String[] { inst, cls };
        }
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

    static int align4(int n) {
        return (n + 3) & ~3;
    }

    static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    static int i16(byte[] b, int o) {
        return (short) u16(b, o);
    }

    static int u32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
            | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    static void putU16(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
    }

    static void putU32(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }
}
