package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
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
        "https://raw.githubusercontent.com/Era-Nova/aquicast/main/web/dist/web-v1.json";
    public static final String DEFAULT_BUNDLE_URL =
        "https://raw.githubusercontent.com/Era-Nova/aquicast/main/web/dist/index.html";
    public static final int MAX_MANIFEST_BYTES = 32 * 1024;
    public static final int MAX_BUNDLE_BYTES = 512 * 1024;
    public static final int MAX_REDIRECT_HOPS = 5;

    /* All prefixes MUST stay lowercase because isAllowedBundleUrl matches against lower = url.toLowerCase(Locale.ROOT). */
    private static final String PREFIX_RAW_GH_REPO = "https://raw.githubusercontent.com/era-nova/aquicast/";
    private static final String PREFIX_GH_REPO = "https://github.com/era-nova/aquicast/";
    private static final String PREFIX_RAW_GH_REPO_LEGACY = "https://raw.githubusercontent.com/qrzbing/aquicast/";
    private static final String PREFIX_GH_REPO_LEGACY = "https://github.com/qrzbing/aquicast/";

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
     * Allows only HTTPS URLs pinned to {@code Era-Nova/aquicast/} (or legacy {@code qrzbing/aquicast/}
     * during org migration) on {@code raw.githubusercontent.com} or {@code github.com}, with a clean
     * non-empty subpath and zero whitespace, control chars, userinfo ({@code @}), backslashes,
     * fragments, or path-traversal ({@code ..}) segments.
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
        if (lower.startsWith(PREFIX_RAW_GH_REPO)) {
            pathStart = PREFIX_RAW_GH_REPO.length();
        } else if (lower.startsWith(PREFIX_GH_REPO)) {
            pathStart = PREFIX_GH_REPO.length();
        } else if (lower.startsWith(PREFIX_RAW_GH_REPO_LEGACY)) {
            pathStart = PREFIX_RAW_GH_REPO_LEGACY.length();
        } else if (lower.startsWith(PREFIX_GH_REPO_LEGACY)) {
            pathStart = PREFIX_GH_REPO_LEGACY.length();
        } else {
            return false;
        }
        if (pathStart >= url.length()) return false;
        String rest = url.substring(pathStart);
        int q = rest.indexOf('?');
        String subPath = q >= 0 ? rest.substring(0, q) : rest;
        if (subPath.isEmpty() || subPath.startsWith("/") || subPath.endsWith("/")) return false;
        String lowerSub = subPath.toLowerCase(Locale.ROOT);
        if (lowerSub.contains("%2e") || lowerSub.contains("%2f") || lowerSub.contains("%5c")) {
            return false;
        }
        int segStart = 0;
        for (int i = 0; i <= subPath.length(); i++) {
            if (i == subPath.length() || subPath.charAt(i) == '/') {
                int len = i - segStart;
                if (len == 0) return false;
                if (len == 1 && subPath.charAt(segStart) == '.') return false;
                if (len == 2 && subPath.charAt(segStart) == '.' && subPath.charAt(segStart + 1) == '.') {
                    return false;
                }
                segStart = i + 1;
            }
        }
        return true;
    }

    /**
     * Validates an HTTPS-only fetch/redirect hop URL for Aquicast web updates:
     * strictly requires {@code https://} (zero HTTPS-to-HTTP downgrade), rejects control/whitespace/
     * userinfo/backslash/fragment characters, rejects local/private/loopback/link-local literal hosts,
     * and when {@code !allowMirrorHost} restricts the host to GitHub / {@code *.githubusercontent.com}.
     */
    public static boolean isAllowedRedirectUrl(String url, boolean allowMirrorHost) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '@' || c == '\\' || c == '#' || c == '"' || c == '\'') {
                return false;
            }
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://")) return false;
        int authStart = 8;
        int authEnd = url.length();
        for (int i = authStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?') {
                authEnd = i;
                break;
            }
        }
        String authority = lower.substring(authStart, authEnd);
        if (authority.isEmpty() || authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
            return false;
        }
        String host = authority;
        int colon = authority.indexOf(':');
        if (colon >= 0) {
            if (colon == 0 || colon == authority.length() - 1 || authority.indexOf(':', colon + 1) >= 0) {
                return false;
            }
            if (!isValidDecimalPort(authority.substring(colon + 1))) return false;
            host = authority.substring(0, colon);
        }
        if (host.isEmpty() || host.length() > 253) return false;
        if (host.startsWith(".") || host.endsWith(".") || host.contains("..")) return false;
        if (host.indexOf('.') <= 0) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
            if (!ok) return false;
        }
        if (host.endsWith(".localhost") || host.endsWith(".local")
                || host.endsWith(".internal") || host.endsWith(".home.arpa")) {
            return false;
        }
        int lastDot = host.lastIndexOf('.');
        String tld = host.substring(lastDot + 1);
        if (tld.isEmpty()) return false;
        char tldFirst = tld.charAt(0);
        if (tldFirst >= '0' && tldFirst <= '9') {
            if (!allowMirrorHost) return false;
            return isPublicIpv4Literal(host);
        }
        if (!allowMirrorHost) {
            return isOfficialGithubAssetHost(host);
        }
        return true;
    }

    /** Rejects loopback, link-local, site-local, any-local, multicast, IPv6 ULA, and private IPv4-mapped addresses. */
    public static boolean isSafeRedirectAddress(InetAddress addr) {
        if (addr == null) return false;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return false;
        }
        byte[] raw = addr.getAddress();
        if (raw == null) return false;
        if (raw.length == 4) {
            return isPublicIpv4Bytes(raw[0] & 0xff, raw[1] & 0xff);
        }
        if (raw.length == 16) {
            int b0 = raw[0] & 0xff;
            int b1 = raw[1] & 0xff;
            if ((b0 & 0xfe) == 0xfc) return false; /* IPv6 ULA fc00::/7 */
            if (b0 == 0xfe && (b1 & 0xc0) == 0x80) return false; /* IPv6 link-local fe80::/10 */
            if (b0 == 0xff) return false; /* IPv6 multicast ff00::/8 */
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) { ipv4Mapped = false; break; }
            }
            if (ipv4Mapped && (raw[10] & 0xff) == 0xff && (raw[11] & 0xff) == 0xff) {
                return isPublicIpv4Bytes(raw[12] & 0xff, raw[13] & 0xff);
            }
            return true;
        }
        return false;
    }

    private static boolean isOfficialGithubAssetHost(String host) {
        if ("github.com".equals(host)
                || "raw.githubusercontent.com".equals(host)
                || "objects.githubusercontent.com".equals(host)
                || "release-assets.githubusercontent.com".equals(host)
                || "codeload.github.com".equals(host)) {
            return true;
        }
        return host.endsWith(".githubusercontent.com")
            && host.length() > ".githubusercontent.com".length();
    }

    private static boolean isValidDecimalPort(String portStr) {
        if (portStr.isEmpty() || portStr.length() > 5 || portStr.charAt(0) == '0') return false;
        int port = 0;
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') return false;
            port = port * 10 + (c - '0');
        }
        return port >= 1 && port <= 65535;
    }

    private static boolean isPublicIpv4Literal(String host) {
        int[] oct = new int[4];
        int part = 0, val = 0, digits = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                if (digits == 0 || part >= 3) return false;
                oct[part++] = val;
                val = 0;
                digits = 0;
            } else if (c >= '0' && c <= '9') {
                if (digits > 0 && val == 0) return false;
                val = val * 10 + (c - '0');
                if (val > 255) return false;
                digits++;
            } else {
                return false;
            }
        }
        if (part != 3 || digits == 0) return false;
        oct[3] = val;
        return isPublicIpv4Bytes(oct[0], oct[1]);
    }

    private static boolean isPublicIpv4Bytes(int b0, int b1) {
        if (b0 == 0 || b0 == 127 || b0 == 10 || b0 >= 224) return false;
        if (b0 == 169 && b1 == 254) return false;
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return false;
        if (b0 == 192 && b1 == 168) return false;
        return true;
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
