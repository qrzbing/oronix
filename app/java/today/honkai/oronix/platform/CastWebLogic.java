package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;

/**
 * Pure-JVM Aquicast external web client distribution logic (Scheme B, zero Android dependencies):
 * manifest parsing/validation, SSRF-safe GitHub URL allowlisting, installed metadata serialization,
 * HTML bundle sanity checks, and self-contained CSP-safe setup fallback page generation.
 */
public final class CastWebLogic {
    public static final int SCHEMA_VERSION = 1;
    public static final int PROTOCOL_MAJOR = CastProtocolLogic.PROTOCOL_VERSION;
    public static final String MANIFEST_URL =
        "https://raw.githubusercontent.com/qrzbing/aquicast/main/web/dist/web-v1.json";
    public static final String DEFAULT_BUNDLE_URL =
        "https://raw.githubusercontent.com/qrzbing/aquicast/main/web/dist/index.html";
    public static final int MAX_MANIFEST_BYTES = 32 * 1024;
    public static final int MAX_BUNDLE_BYTES = 512 * 1024;

    private static final String PREFIX_RAW_GH = "https://raw.githubusercontent.com/";
    private static final String PREFIX_GH = "https://github.com/";

    private CastWebLogic() {}

    public static final class WebManifest {
        public final int schemaVersion;
        public final int protocolMajor;
        public final String version;
        public final String sha256;
        public final long size;
        public final String url;
        public final String updatedAt;

        public WebManifest(int schemaVersion, int protocolMajor, String version,
                           String sha256, long size, String url, String updatedAt) {
            this.schemaVersion = schemaVersion;
            this.protocolMajor = protocolMajor;
            this.version = version != null ? version : "";
            this.sha256 = sha256 != null ? sha256 : "";
            this.size = size;
            this.url = url != null ? url : "";
            this.updatedAt = updatedAt != null ? updatedAt : "";
        }
    }

    public static final class InstalledWebMeta {
        public final String version;
        public final String sha256;
        public final long size;
        public final int protocolMajor;
        public final String updatedAt;
        public final long installedAtMs;

        public InstalledWebMeta(String version, String sha256, long size,
                                int protocolMajor, String updatedAt, long installedAtMs) {
            this.version = version != null ? version : "";
            this.sha256 = sha256 != null ? sha256 : "";
            this.size = size;
            this.protocolMajor = protocolMajor;
            this.updatedAt = updatedAt != null ? updatedAt : "";
            this.installedAtMs = installedAtMs;
        }
    }

    /**
     * Parses and strictly validates an external Aquicast web manifest JSON using {@link JsonStream}.
     * Returns {@code null} on malformed JSON, incompatible schema/protocol major, invalid SHA-256,
     * out-of-range size, or disallowed download URL.
     */
    public static WebManifest parseManifest(String json) {
        if (json == null || json.isEmpty()) return null;
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_MANIFEST_BYTES) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            int schemaVersion = 0;
            int protocolMajor = 0;
            String version = null;
            String sha256 = null;
            long size = 0L;
            String url = null;
            String updatedAt = "";
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                switch (k) {
                    case "schemaVersion": schemaVersion = (int) js.readLongOrSkip(); break;
                    case "protocolMajor": protocolMajor = (int) js.readLongOrSkip(); break;
                    case "version":       version = readStringOrNull(js); break;
                    case "sha256":        sha256 = readStringOrNull(js); break;
                    case "size":          size = js.readLongOrSkip(); break;
                    case "url":           url = readStringOrNull(js); break;
                    case "updatedAt": {
                        String u = readStringOrNull(js);
                        updatedAt = u != null ? u.trim() : "";
                        break;
                    }
                    default:              js.skipValue(0); break;
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0) return null;
            if (schemaVersion != SCHEMA_VERSION) return null;
            if (protocolMajor != PROTOCOL_MAJOR) return null;
            if (version == null) return null;
            version = version.trim();
            if (version.isEmpty() || version.length() > 64 || hasControlChars(version)) return null;
            String normSha = MirrorLogic.normalizeSha256Digest(sha256);
            if (normSha.isEmpty()) return null;
            if (size <= 0L || size > MAX_BUNDLE_BYTES) return null;
            if (!isAllowedBundleUrl(url)) return null;
            if (updatedAt.length() > 128 || hasControlChars(updatedAt)) return null;
            return new WebManifest(schemaVersion, protocolMajor, version, normSha, size, url, updatedAt);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Allows only HTTPS URLs hosted on {@code raw.githubusercontent.com} or {@code github.com}
     * with a non-empty path and zero whitespace, control chars, userinfo, backslashes, or fragments.
     */
    public static boolean isAllowedBundleUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '@' || c == '\\' || c == '#' || c == '"' || c == '\'') {
                return false;
            }
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int pathStart;
        if (lower.startsWith(PREFIX_RAW_GH)) {
            pathStart = PREFIX_RAW_GH.length();
        } else if (lower.startsWith(PREFIX_GH)) {
            pathStart = PREFIX_GH.length();
        } else {
            return false;
        }
        if (pathStart >= url.length()) return false;
        char first = url.charAt(pathStart);
        return first != '/' && first != '?';
    }

    public static boolean isUpdateAvailable(InstalledWebMeta installed, WebManifest remote) {
        if (remote == null || remote.protocolMajor != PROTOCOL_MAJOR || remote.sha256.isEmpty()) {
            return false;
        }
        if (installed == null) return true;
        if (installed.protocolMajor != PROTOCOL_MAJOR) return true;
        return !installed.sha256.equalsIgnoreCase(remote.sha256);
    }

    public static InstalledWebMeta parseInstalledMeta(String json) {
        if (json == null || json.isEmpty()) return null;
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_MANIFEST_BYTES) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            String version = null;
            String sha256 = null;
            long size = 0L;
            int protocolMajor = 0;
            String updatedAt = "";
            long installedAtMs = 0L;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                switch (k) {
                    case "version":       version = readStringOrNull(js); break;
                    case "sha256":        sha256 = readStringOrNull(js); break;
                    case "size":          size = js.readLongOrSkip(); break;
                    case "protocolMajor": protocolMajor = (int) js.readLongOrSkip(); break;
                    case "updatedAt": {
                        String u = readStringOrNull(js);
                        updatedAt = u != null ? u.trim() : "";
                        break;
                    }
                    case "installedAtMs": installedAtMs = js.readLongOrSkip(); break;
                    default:              js.skipValue(0); break;
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0) return null;
            if (version == null) return null;
            version = version.trim();
            if (version.isEmpty() || version.length() > 64 || hasControlChars(version)) return null;
            String normSha = MirrorLogic.normalizeSha256Digest(sha256);
            if (normSha.isEmpty()) return null;
            if (size <= 0L || size > MAX_BUNDLE_BYTES) return null;
            if (protocolMajor <= 0) return null;
            if (installedAtMs < 0L) return null;
            if (updatedAt.length() > 128 || hasControlChars(updatedAt)) return null;
            return new InstalledWebMeta(version, normSha, size, protocolMajor, updatedAt, installedAtMs);
        } catch (IOException e) {
            return null;
        }
    }

    public static String serializeInstalledMeta(InstalledWebMeta meta) {
        if (meta == null) return "";
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"version\":");
        CastProtocolLogic.appendJsonString(sb, meta.version);
        sb.append(",\"sha256\":");
        CastProtocolLogic.appendJsonString(sb, meta.sha256);
        sb.append(",\"size\":").append(meta.size)
          .append(",\"protocolMajor\":").append(meta.protocolMajor)
          .append(",\"updatedAt\":");
        CastProtocolLogic.appendJsonString(sb, meta.updatedAt);
        sb.append(",\"installedAtMs\":").append(meta.installedAtMs)
          .append('}');
        return sb.toString();
    }

    public static boolean isValidHtmlBundle(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BUNDLE_BYTES) return false;
        int i = 0;
        if (bytes.length >= 3
                && (bytes[0] & 0xff) == 0xef
                && (bytes[1] & 0xff) == 0xbb
                && (bytes[2] & 0xff) == 0xbf) {
            i = 3;
        }
        while (i < bytes.length) {
            int b = bytes[i] & 0xff;
            if (b == ' ' || b == '\t' || b == '\r' || b == '\n' || b == '\f') {
                i++;
            } else {
                break;
            }
        }
        return startsWithAsciiIgnoreCase(bytes, i, "<!doctype html")
            || startsWithAsciiIgnoreCase(bytes, i, "<html");
    }

    /**
     * Builds a self-contained, CSP-safe (~1.5 KB UTF-8) setup page when the external Aquicast
     * Web Client bundle has not been downloaded yet.
     */
    public static byte[] buildSetupFallbackHtml(boolean isChinese, int port, boolean lanHttp) {
        int effPort = (port > 0 && port <= 65535) ? port : CastProtocolLogic.DEFAULT_PORT;
        String lang = isChinese ? "zh-CN" : "en";
        String title = isChinese ? "Aquicast · 需要下载 Web 客户端" : "Aquicast · Web Client Setup";
        String heading = isChinese ? "Aquicast 服务端已就绪" : "Aquicast Emitter Ready";
        String badge = isChinese
            ? (lanHttp ? ("LAN 端口 :" + effPort) : ("本地 127.0.0.1:" + effPort))
            : (lanHttp ? ("LAN :" + effPort) : ("Local 127.0.0.1:" + effPort));
        String body1 = isChinese
            ? "当前尚未下载 Aquicast Web 客户端。请在手机上打开 <b>Oronix → 设置 → Aquicast</b>，点击下载 Web 客户端。"
            : "The Aquicast Web Client bundle is not installed yet. Open <b>Oronix → Settings → Aquicast</b> on your phone and download the Web Client.";
        String body2 = isChinese
            ? "下载完成后点击下方按钮刷新本页面，URL 中的连接令牌会自动保留。"
            : "Once the download finishes, reload this page. Your session token in the URL fragment is preserved.";
        String reloadLabel = isChinese ? "刷新页面" : "Reload";

        String html = "<!doctype html><html lang=\"" + lang + "\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<title>" + title + "</title>"
            + "<style>"
            + ":root{color-scheme:dark}"
            + "body{margin:0;min-height:100vh;display:grid;place-items:center;background:#0d1016;color:#e6edf3;"
            + "font:15px/1.6 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:24px;box-sizing:border-box}"
            + ".card{max-width:480px;width:100%;background:#161b24;border:1px solid #2b3344;border-radius:16px;"
            + "padding:28px;box-shadow:0 16px 40px rgba(0,0,0,.45)}"
            + ".tag{display:inline-block;font:600 12px/1 monospace;padding:6px 10px;border-radius:999px;"
            + "background:#1e293b;color:#7dd3fc;margin-bottom:14px}"
            + "h1{margin:0 0 12px;font-size:21px;line-height:1.3}"
            + "p{margin:0 0 14px;color:#b6c2d2}"
            + "b{color:#f8fafc}"
            + ".btn{display:inline-block;margin-top:6px;padding:10px 18px;border-radius:10px;background:#3b82f6;"
            + "color:#fff;text-decoration:none;font-weight:600;border:0;cursor:pointer}"
            + ".btn:hover{background:#2563eb}"
            + "</style></head><body><main class=\"card\">"
            + "<div class=\"tag\">" + badge + "</div>"
            + "<h1>" + heading + "</h1>"
            + "<p>" + body1 + "</p>"
            + "<p>" + body2 + "</p>"
            + "<a class=\"btn\" href=\"\" onclick=\"location.reload();return false;\">" + reloadLabel + "</a>"
            + "</main></body></html>";
        return html.getBytes(StandardCharsets.UTF_8);
    }

    private static String readStringOrNull(JsonStream js) throws IOException {
        if (js.peekNonWs() == '"') return js.readString();
        js.skipValue(0);
        return null;
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static boolean startsWithAsciiIgnoreCase(byte[] bytes, int off, String lowerPrefix) {
        int n = lowerPrefix.length();
        if (off < 0 || bytes.length - off < n) return false;
        for (int i = 0; i < n; i++) {
            int b = bytes[off + i] & 0xff;
            if (b >= 'A' && b <= 'Z') b += ('a' - 'A');
            if (b != lowerPrefix.charAt(i)) return false;
        }
        return true;
    }
}
