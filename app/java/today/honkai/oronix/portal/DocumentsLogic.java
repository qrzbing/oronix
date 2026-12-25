package today.honkai.oronix.portal;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Pure-JVM document ID codec, path validation, MIME inference, thumbnail scaling,
 * filename sanitization, and file:// URI translation for OronixDocumentsProvider
 * and PortalBridge OpenURI local file synergy.
 */
public final class DocumentsLogic {
    static final int MAX_DOC_ID_LEN = 4096;
    static final int MAX_INSTANCE_ID_LEN = 64;
    static final int MAX_FILENAME_UTF8_BYTES = 255;
    static final int MAX_URI_LEN = 8192;
    static final String MIME_TYPE_DIR = "vnd.android.document/directory";
    static final String MIME_OCTET_STREAM = "application/octet-stream";

    private static final int DEFAULT_THUMB_TARGET_PX = 256;
    private static final int MAX_THUMB_TARGET_PX = 1024;
    private static final int MAX_THUMB_DECODE_DIM = 2048;
    private static final int MAX_THUMB_IN_SAMPLE_SIZE = 1024;

    private static final Map<String, String> MIME_BY_EXT;
    private static final Map<String, String> EXT_BY_MIME;

    static {
        Map<String, String> m = new HashMap<>(128);
        /* Creative, 3D & Graphics authoring */
        m.put("blend", "application/x-blender");
        m.put("blend1", "application/x-blender");
        m.put("kra", "application/x-krita");
        m.put("krz", "application/x-krita");
        m.put("ora", "image/openraster");
        m.put("xcf", "image/x-xcf");
        m.put("psd", "image/vnd.adobe.photoshop");
        m.put("exr", "image/x-exr");
        m.put("hdr", "image/vnd.radiance");
        m.put("glb", "model/gltf-binary");
        m.put("gltf", "model/gltf+json");
        m.put("obj", "model/obj");
        m.put("stl", "model/stl");

        /* Raster & vector images */
        m.put("png", "image/png");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("webp", "image/webp");
        m.put("gif", "image/gif");
        m.put("bmp", "image/bmp");
        m.put("svg", "image/svg+xml");
        m.put("tif", "image/tiff");
        m.put("tiff", "image/tiff");
        m.put("avif", "image/avif");
        m.put("heic", "image/heic");

        /* Documents & Office */
        m.put("pdf", "application/pdf");
        m.put("epub", "application/epub+zip");
        m.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        m.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        m.put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        m.put("odt", "application/vnd.oasis.opendocument.text");
        m.put("csv", "text/csv");

        /* Video & Audio */
        m.put("mp4", "video/mp4");
        m.put("mkv", "video/x-matroska");
        m.put("webm", "video/webm");
        m.put("mov", "video/quicktime");
        m.put("mp3", "audio/mpeg");
        m.put("wav", "audio/wav");
        m.put("ogg", "audio/ogg");
        m.put("opus", "audio/opus");
        m.put("flac", "audio/flac");
        m.put("m4a", "audio/mp4");

        /* Web, markup & structured data */
        m.put("md", "text/markdown");
        m.put("json", "application/json");
        m.put("xml", "application/xml");
        m.put("html", "text/html");
        m.put("css", "text/css");
        m.put("js", "text/javascript");
        m.put("ts", "text/typescript");
        m.put("yaml", "application/yaml");
        m.put("yml", "application/yaml");
        m.put("toml", "application/toml");

        /* Source code & plain config */
        m.put("nix", "text/plain");
        m.put("rs", "text/plain");
        m.put("c", "text/plain");
        m.put("h", "text/plain");
        m.put("cpp", "text/plain");
        m.put("py", "text/plain");
        m.put("go", "text/plain");
        m.put("java", "text/plain");
        m.put("kt", "text/plain");
        m.put("sh", "text/plain");
        m.put("txt", "text/plain");
        m.put("log", "text/plain");
        m.put("conf", "text/plain");
        m.put("ini", "text/plain");

        /* Archives & packages */
        m.put("zip", "application/zip");
        m.put("tar", "application/x-tar");
        m.put("gz", "application/gzip");
        m.put("xz", "application/x-xz");
        m.put("zst", "application/zstd");
        m.put("bz2", "application/x-bzip2");
        m.put("7z", "application/x-7z-compressed");
        m.put("rar", "application/vnd.rar");
        m.put("apk", "application/vnd.android.package-archive");

        MIME_BY_EXT = Collections.unmodifiableMap(m);

        Map<String, String> r = new HashMap<>(64);
        r.put("application/x-blender", "blend");
        r.put("application/x-krita", "kra");
        r.put("image/openraster", "ora");
        r.put("image/x-xcf", "xcf");
        r.put("image/vnd.adobe.photoshop", "psd");
        r.put("image/x-exr", "exr");
        r.put("image/vnd.radiance", "hdr");
        r.put("model/gltf-binary", "glb");
        r.put("model/gltf+json", "gltf");
        r.put("model/obj", "obj");
        r.put("model/stl", "stl");
        r.put("image/png", "png");
        r.put("image/jpeg", "jpg");
        r.put("image/webp", "webp");
        r.put("image/gif", "gif");
        r.put("image/bmp", "bmp");
        r.put("image/svg+xml", "svg");
        r.put("image/tiff", "tiff");
        r.put("image/avif", "avif");
        r.put("image/heic", "heic");
        r.put("application/pdf", "pdf");
        r.put("application/epub+zip", "epub");
        r.put("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx");
        r.put("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx");
        r.put("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx");
        r.put("application/vnd.oasis.opendocument.text", "odt");
        r.put("text/csv", "csv");
        r.put("video/mp4", "mp4");
        r.put("video/x-matroska", "mkv");
        r.put("video/webm", "webm");
        r.put("video/quicktime", "mov");
        r.put("audio/mpeg", "mp3");
        r.put("audio/wav", "wav");
        r.put("audio/ogg", "ogg");
        r.put("audio/opus", "opus");
        r.put("audio/flac", "flac");
        r.put("audio/mp4", "m4a");
        r.put("text/markdown", "md");
        r.put("application/json", "json");
        r.put("application/xml", "xml");
        r.put("text/xml", "xml");
        r.put("text/html", "html");
        r.put("text/css", "css");
        r.put("text/javascript", "js");
        r.put("application/javascript", "js");
        r.put("text/typescript", "ts");
        r.put("application/yaml", "yaml");
        r.put("text/yaml", "yaml");
        r.put("application/toml", "toml");
        r.put("text/plain", "txt");
        r.put("application/zip", "zip");
        r.put("application/x-tar", "tar");
        r.put("application/gzip", "gz");
        r.put("application/x-xz", "xz");
        r.put("application/zstd", "zst");
        r.put("application/x-bzip2", "bz2");
        r.put("application/x-7z-compressed", "7z");
        r.put("application/vnd.rar", "rar");
        r.put("application/vnd.android.package-archive", "apk");
        EXT_BY_MIME = Collections.unmodifiableMap(r);
    }

    private DocumentsLogic() {}

    public static final class ParsedDocId {
        public final String instanceId;
        public final String relPath;

        public ParsedDocId(String instanceId, String relPath) {
            this.instanceId = instanceId;
            this.relPath = relPath;
        }

        public boolean isRoot() {
            return relPath.isEmpty();
        }

        public String docId() {
            return instanceId + ":" + relPath;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ParsedDocId)) return false;
            ParsedDocId that = (ParsedDocId) o;
            return Objects.equals(instanceId, that.instanceId) && Objects.equals(relPath, that.relPath);
        }

        @Override
        public int hashCode() {
            return Objects.hash(instanceId, relPath);
        }

        @Override
        public String toString() {
            return docId();
        }
    }

    /* ======================== DOCUMENT ID CODEC ======================== */

    public static boolean isValidInstanceId(String instId) {
        if (instId == null || instId.isEmpty() || instId.length() > MAX_INSTANCE_ID_LEN) return false;
        for (int i = 0; i < instId.length(); i++) {
            char c = instId.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    static boolean isBlockedRelPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) return false;
        return ".ssh".equals(relPath) || relPath.startsWith(".ssh/");
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x1f || c == 0x7f) return true;
        }
        return false;
    }

    private static boolean isValidRelPath(String relPath) {
        if (relPath == null) return false;
        if (relPath.isEmpty()) return true;
        if (hasControlChars(relPath)) return false;
        if (relPath.charAt(0) == '/' || relPath.charAt(relPath.length() - 1) == '/') return false;
        if (relPath.indexOf('\\') >= 0) return false;
        int start = 0;
        int len = relPath.length();
        while (start <= len) {
            int slash = relPath.indexOf('/', start);
            int end = slash < 0 ? len : slash;
            int segLen = end - start;
            if (segLen <= 0) return false;
            if (segLen == 1 && relPath.charAt(start) == '.') return false;
            if (segLen == 2 && relPath.charAt(start) == '.' && relPath.charAt(start + 1) == '.') return false;
            if (slash < 0) break;
            start = slash + 1;
        }
        return !isBlockedRelPath(relPath);
    }

    public static ParsedDocId parseDocId(String docId) {
        if (docId == null || docId.isEmpty() || docId.length() > MAX_DOC_ID_LEN) return null;
        if (hasControlChars(docId)) return null;
        int colon = docId.indexOf(':');
        if (colon <= 0) return null;
        String instId = docId.substring(0, colon);
        if (!isValidInstanceId(instId)) return null;
        String relPath = docId.substring(colon + 1);
        if (!isValidRelPath(relPath)) return null;
        return new ParsedDocId(instId, relPath);
    }

    public static String encodeDocId(String instId, String relPath) {
        if (!isValidInstanceId(instId)) return null;
        String rel = relPath == null ? "" : relPath;
        if (!isValidRelPath(rel)) return null;
        String out = instId + ":" + rel;
        return out.length() <= MAX_DOC_ID_LEN ? out : null;
    }

    public static String rootDocId(String instId) {
        return encodeDocId(instId, "");
    }

    public static String parentDocId(String docId) {
        ParsedDocId p = parseDocId(docId);
        if (p == null || p.relPath.isEmpty()) return null;
        int slash = p.relPath.lastIndexOf('/');
        String parentRel = slash < 0 ? "" : p.relPath.substring(0, slash);
        return encodeDocId(p.instanceId, parentRel);
    }

    public static String childDocId(String parentDocId, String name) {
        ParsedDocId p = parseDocId(parentDocId);
        if (p == null || name == null || name.isEmpty()) return null;
        if (hasControlChars(name) || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) return null;
        if (".".equals(name) || "..".equals(name)) return null;
        String rel = p.relPath.isEmpty() ? name : (p.relPath + "/" + name);
        return encodeDocId(p.instanceId, rel);
    }

    public static boolean isChildDocId(String parentDocId, String childDocId) {
        ParsedDocId p = parseDocId(parentDocId);
        ParsedDocId c = parseDocId(childDocId);
        if (p == null || c == null) return false;
        if (!p.instanceId.equals(c.instanceId)) return false;
        if (p.relPath.isEmpty()) return true;
        return c.relPath.equals(p.relPath) || c.relPath.startsWith(p.relPath + "/");
    }

    public static List<String> ancestorDocIds(String parentDocId, String childDocId) {
        ParsedDocId c = parseDocId(childDocId);
        if (c == null) return null;
        ParsedDocId p;
        if (parentDocId == null) {
            p = new ParsedDocId(c.instanceId, "");
        } else {
            p = parseDocId(parentDocId);
            if (p == null || !isChildDocId(parentDocId, childDocId)) return null;
        }
        List<String> out = new ArrayList<>();
        out.add(p.docId());
        if (p.relPath.equals(c.relPath)) return out;
        String tail = p.relPath.isEmpty() ? c.relPath : c.relPath.substring(p.relPath.length() + 1);
        StringBuilder cur = new StringBuilder(p.relPath);
        int start = 0;
        while (start < tail.length()) {
            int slash = tail.indexOf('/', start);
            String seg = slash < 0 ? tail.substring(start) : tail.substring(start, slash);
            if (cur.length() > 0) cur.append('/');
            cur.append(seg);
            out.add(c.instanceId + ":" + cur);
            if (slash < 0) break;
            start = slash + 1;
        }
        return out;
    }

    /* ======================== MIME & THUMBNAILS ======================== */

    public static String inferMimeType(String fileName, Function<String, String> platformFallback) {
        if (fileName == null || fileName.isEmpty()) return MIME_OCTET_STREAM;
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot >= fileName.length() - 1) return MIME_OCTET_STREAM;
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
        String known = MIME_BY_EXT.get(ext);
        if (known != null) return known;
        if (platformFallback != null) {
            String fb = platformFallback.apply(ext);
            if (fb != null && !fb.isEmpty()) return fb;
        }
        return MIME_OCTET_STREAM;
    }

    public static boolean isThumbnailSupported(String mime) {
        if (mime == null || mime.isEmpty()) return false;
        String m = mime.toLowerCase(Locale.US);
        return "image/png".equals(m) || "image/jpeg".equals(m) || "image/webp".equals(m)
            || "image/gif".equals(m) || "image/bmp".equals(m);
    }

    public static int computeThumbnailInSampleSize(int w, int h, int targetW, int targetH) {
        if (w <= 0 || h <= 0) return 1;
        int reqW = targetW > 0 ? Math.min(targetW, MAX_THUMB_TARGET_PX) : DEFAULT_THUMB_TARGET_PX;
        int reqH = targetH > 0 ? Math.min(targetH, MAX_THUMB_TARGET_PX) : DEFAULT_THUMB_TARGET_PX;
        int sample = 1;
        while ((w / (sample * 2)) >= reqW && (h / (sample * 2)) >= reqH && sample < MAX_THUMB_IN_SAMPLE_SIZE) {
            sample *= 2;
        }
        while (((w / sample) > MAX_THUMB_DECODE_DIM || (h / sample) > MAX_THUMB_DECODE_DIM)
            && sample < MAX_THUMB_IN_SAMPLE_SIZE) {
            sample *= 2;
        }
        return sample;
    }

    /* ======================== NAME SANITIZATION ======================== */

    public static String sanitizeNewFileName(String rawName, String mimeType, Function<String, String> extFromMime) {
        if (rawName == null || hasControlChars(rawName)) return null;
        String name = rawName.trim();
        if (name.isEmpty()) return null;
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) return null;
        if (".".equals(name) || "..".equals(name)) return null;
        if (utf8Length(name) > MAX_FILENAME_UTF8_BYTES) return null;

        if (isConcreteFileMime(mimeType) && name.indexOf('.') < 0) {
            String ext = resolveExtForMime(mimeType, extFromMime);
            if (ext != null) {
                String candidate = name + "." + ext;
                if (utf8Length(candidate) <= MAX_FILENAME_UTF8_BYTES) {
                    return candidate;
                }
            }
        }
        return name;
    }

    private static boolean isConcreteFileMime(String mimeType) {
        if (mimeType == null || mimeType.isEmpty()) return false;
        if (MIME_TYPE_DIR.equals(mimeType)) return false;
        String m = mimeType.toLowerCase(Locale.US);
        if (MIME_OCTET_STREAM.equals(m)) return false;
        int slash = m.indexOf('/');
        return slash > 0 && slash < m.length() - 1 && m.indexOf('*') < 0;
    }

    private static String resolveExtForMime(String mimeType, Function<String, String> extFromMime) {
        String m = mimeType.toLowerCase(Locale.US);
        String ext = extFromMime != null ? cleanExt(extFromMime.apply(m)) : null;
        if (ext != null) return ext;
        return cleanExt(EXT_BY_MIME.get(m));
    }

    private static String cleanExt(String ext) {
        if (ext == null) return null;
        String s = ext.trim();
        if (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty() || s.length() > 16) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (!ok) return null;
        }
        return s.toLowerCase(Locale.US);
    }

    public static String numberedFileName(String name, int n) {
        if (name == null || n <= 0) return name;
        int dot = name.lastIndexOf('.');
        String stem;
        String ext;
        if (dot > 0 && dot < name.length() - 1) {
            stem = name.substring(0, dot);
            ext = name.substring(dot);
        } else {
            stem = name;
            ext = "";
        }
        String suffix = " (" + n + ")" + ext;
        int maxStemBytes = MAX_FILENAME_UTF8_BYTES - utf8Length(suffix);
        if (maxStemBytes > 0 && utf8Length(stem) > maxStemBytes) {
            stem = truncateUtf8(stem, maxStemBytes);
        }
        return stem + suffix;
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String truncateUtf8(String s, int maxBytes) {
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int cpLen = Character.charCount(cp);
            int cpBytes = cp <= 0x7f ? 1 : (cp <= 0x7ff ? 2 : (cp <= 0xffff ? 3 : 4));
            if (bytes + cpBytes > maxBytes) break;
            bytes += cpBytes;
            i += cpLen;
        }
        return s.substring(0, i);
    }

    /* ======================== FILE:// URI & GUEST HOME ======================== */

    static String parseFileUriPath(String uri) {
        if (uri == null || uri.isEmpty() || uri.length() > MAX_URI_LEN) return null;
        if (hasControlChars(uri)) return null;
        if (!uri.regionMatches(true, 0, "file://", 0, 7)) return null;

        int end = uri.length();
        int q = uri.indexOf('?', 7);
        if (q >= 0 && q < end) end = q;
        int h = uri.indexOf('#', 7);
        if (h >= 0 && h < end) end = h;

        String rest = uri.substring(7, end);
        String encodedPath;
        if (rest.startsWith("/")) {
            encodedPath = rest;
        } else {
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            String host = rest.substring(0, slash);
            if (!"localhost".equalsIgnoreCase(host)) return null;
            encodedPath = rest.substring(slash);
        }

        String decoded = percentDecodeUtf8(encodedPath);
        if (decoded == null || decoded.isEmpty() || decoded.charAt(0) != '/') return null;
        if (hasControlChars(decoded)) return null;
        return decoded;
    }

    private static String percentDecodeUtf8(String s) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(s.length());
        int len = s.length();
        int i = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) return null;
                int hi = hexDigit(s.charAt(i + 1));
                int lo = hexDigit(s.charAt(i + 2));
                if (hi < 0 || lo < 0) return null;
                baos.write((hi << 4) | lo);
                i += 3;
            } else {
                int j = i;
                while (j < len && s.charAt(j) != '%') j++;
                byte[] chunk = s.substring(i, j).getBytes(StandardCharsets.UTF_8);
                baos.write(chunk, 0, chunk.length);
                i = j;
            }
        }
        byte[] raw = baos.toByteArray();
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer cb = dec.decode(ByteBuffer.wrap(raw));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    public static String guestPathToHomeRelPath(String resolvedGuestPath, String effectiveHome) {
        if (resolvedGuestPath == null || effectiveHome == null) return null;
        if (hasControlChars(resolvedGuestPath) || hasControlChars(effectiveHome)) return null;
        if (!resolvedGuestPath.startsWith("/") || !effectiveHome.startsWith("/")) return null;

        String home = trimTrailingSlashes(effectiveHome);
        if (home.isEmpty() || "/".equals(home)) return null;

        String prefix = home + "/";
        if (!resolvedGuestPath.startsWith(prefix)) return null;

        String rel = resolvedGuestPath.substring(prefix.length());
        if (rel.isEmpty() || !isValidRelPath(rel)) return null;
        return rel;
    }

    /** Maps a resolved host file path strictly inside an instance rootfs back to its guest path. */
    public static String hostPathToGuestPath(String hostPath, String rawRoot, String canonRoot) {
        if (hostPath == null || hostPath.isEmpty() || hostPath.charAt(0) != '/' || hasControlChars(hostPath)) {
            return null;
        }
        String guest = stripRootPrefix(hostPath, canonRoot);
        return guest != null ? guest : stripRootPrefix(hostPath, rawRoot);
    }

    private static String stripRootPrefix(String path, String root) {
        if (root == null || root.isEmpty() || root.charAt(0) != '/') return null;
        String norm = trimTrailingSlashes(root);
        if ("/".equals(norm)) return null;
        if (path.startsWith(norm + "/") && path.length() > norm.length() + 1) {
            return path.substring(norm.length());
        }
        return null;
    }

    private static String trimTrailingSlashes(String p) {
        int end = p.length();
        while (end > 1 && p.charAt(end - 1) == '/') end--;
        return end == p.length() ? p : p.substring(0, end);
    }

    /* ======================== OPENURI LOG LABEL ======================== */

    /**
     * Formats an {@code OpenURI} target for diagnostic logs:
     * loopback hosts ({@code 127.0.0.1}, {@code localhost}, {@code ::1}, {@code [::1]})
     * keep valid ports ({@code 1..65535}) as {@code scheme://host:port} (IPv6 as
     * {@code [::1]:port}), while non-loopback hosts strip port, userinfo, path, query,
     * and fragment ({@code scheme://host}) and authority-less URIs log only {@code scheme}.
     */
    public static String formatOpenUriLogLabel(String rawUri) {
        if (rawUri == null) return "";
        String uri = rawUri.trim();
        if (uri.isEmpty()) return "";
        int colon = uri.indexOf(':');
        if (colon <= 0) return "";
        String scheme = uri.substring(0, colon).toLowerCase(Locale.US);
        if (hasControlChars(scheme)) return "";
        if (!uri.regionMatches(colon, "://", 0, 3)) {
            return scheme;
        }
        int authStart = colon + 3;
        int authEnd = uri.length();
        for (int i = authStart; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i;
                break;
            }
        }
        String authority = uri.substring(authStart, authEnd);
        int at = authority.lastIndexOf('@');
        String hostPort = at >= 0 ? authority.substring(at + 1) : authority;
        if (hostPort.isEmpty()) return scheme;

        String host;
        int port = -1;
        if (hostPort.startsWith("[")) {
            int rb = hostPort.indexOf(']');
            if (rb <= 1) return scheme;
            host = hostPort.substring(0, rb + 1);
            if (rb + 1 < hostPort.length()) {
                if (hostPort.charAt(rb + 1) != ':') return scheme;
                port = parseValidPort(hostPort.substring(rb + 2));
            }
        } else {
            int firstColon = hostPort.indexOf(':');
            int lastColon = hostPort.lastIndexOf(':');
            if (firstColon < 0) {
                host = hostPort;
            } else if (firstColon == lastColon) {
                host = hostPort.substring(0, firstColon);
                port = parseValidPort(hostPort.substring(firstColon + 1));
            } else {
                host = hostPort;
            }
        }
        return formatOpenUriLogLabel(scheme, host, port);
    }

    public static String formatOpenUriLogLabel(String scheme, String host, int port) {
        if (scheme == null) return "";
        String s = scheme.trim().toLowerCase(Locale.US);
        if (s.isEmpty() || hasControlChars(s)) return "";
        if (host == null) return s;
        String h = host.trim();
        if (h.isEmpty() || hasControlChars(h)) return s;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c <= 0x20 || c == '/' || c == '?' || c == '#' || c == '@') return s;
        }
        String bare = (h.startsWith("[") && h.endsWith("]") && h.length() > 2)
            ? h.substring(1, h.length() - 1)
            : h;
        if (bare.isEmpty()) return s;
        boolean isLoopback = "127.0.0.1".equals(bare)
            || "localhost".equalsIgnoreCase(bare)
            || "::1".equals(bare);
        String formattedHost;
        if ("::1".equals(bare)) {
            formattedHost = "[::1]";
        } else if ("localhost".equalsIgnoreCase(bare)) {
            formattedHost = "localhost";
        } else if (bare.indexOf(':') >= 0) {
            formattedHost = "[" + bare + "]";
        } else {
            formattedHost = bare;
        }
        if (isLoopback && port >= 1 && port <= 65535) {
            return s + "://" + formattedHost + ":" + port;
        }
        return s + "://" + formattedHost;
    }

    private static int parseValidPort(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 5 || raw.charAt(0) == '0') return -1;
        int val = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = val * 10 + (c - '0');
        }
        return (val >= 1 && val <= 65535) ? val : -1;
    }
}
