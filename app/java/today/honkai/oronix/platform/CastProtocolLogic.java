package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.x11.ClipboardLogic;

/**
 * Pure-JVM Aquicast v1 wire protocol logic (zero Android dependencies):
 * 24-byte big-endian binary header codec, CSWSH Origin validation, constant-time auth,
 * RFC 6455 helpers, profile negotiation, 14 JSON control encoders/decoders (via JsonStream),
 * and bounded Drop-to-Next-IDR outbound queue state machine.
 */
public final class CastProtocolLogic {
    public static final int PROTOCOL_VERSION = 1;
    public static final int DEFAULT_PORT = 18765;
    public static final int AUTH_TIMEOUT_MS = 3000;
    public static final int MAX_CONTROL_BYTES = 65536;
    public static final int MAX_CLIPBOARD_BYTES = 262144;
    public static final int PING_INTERVAL_MS = 2000;
    public static final int PING_TIMEOUT_MS = 8000;
    public static final long KEYFRAME_REQ_MIN_INTERVAL_MS = 250L;
    public static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public static final int BIN_HDR_LEN = 24;
    public static final int TYPE_CONFIG = 0x01;
    public static final int TYPE_KEY = 0x02;
    public static final int TYPE_DELTA = 0x03;
    public static final int FLAG_DISCONTINUITY = 0x01;
    public static final int FLAG_CONFIG_INLINE = 0x02;

    public static final int ERR_AUTH = 4001;
    public static final int ERR_PROTOCOL = 4002;
    public static final int ERR_SUPERSEDED = 4003;
    public static final int ERR_MAX_CLIENTS = 4004;

    public static final int MAX_FANOUT_CLIENTS = 4;
    public static final String MODE_WORKSPACE = "workspace";
    public static final String MODE_WINDOW = "window";

    public static final int MIN_WORKSPACE = 1;
    public static final int MAX_WORKSPACE = 9;
    public static final int DEFAULT_WORKSPACE = 1;
    public static final int DEFAULT_WORKSPACE_PILLS = 4;

    public static final String PROFILE_ATLAS_H264 = "atlas-h264";
    public static final String PROFILE_ATLAS_HEVC = "atlas-hevc";
    public static final String CODEC_H264 = "avc1.640033";
    public static final String CODEC_HEVC = "hvc1.1.6.L123.B0";

    public static final String CODEC_PREF_AUTO = "auto";
    public static final String CODEC_PREF_H264 = "h264";
    public static final String CODEC_PREF_HEVC = "hevc";

    public static final List<String> DEFAULT_FEATURES = Collections.unmodifiableList(
        Arrays.asList("ime", "clipboard", "resize", "multi-window"));

    public static final long LAUNCH_MIN_INTERVAL_MS = 1000L;
    public static final long APP_LIST_MIN_INTERVAL_MS = 500L;
    public static final int MAX_LAUNCHER_APPS = 200;
    public static final int MAX_VISIBLE_IDS = 16;

    public static final long MAX_DROP_FILE_BYTES = 128L * 1024 * 1024;
    public static final long MAX_DROP_BATCH_BYTES = 256L * 1024 * 1024;
    public static final int MAX_DROP_FILES = 16;
    public static final int MAX_CONCURRENT_DROPS = 2;
    public static final int MAX_DROP_NAME_HEADER_BYTES = 1024;
    public static final int MAX_DROP_MIME_HEADER_BYTES = 256;
    public static final long DROP_BATCH_TTL_MS = 60_000L;
    public static final int BODY_READ_TIMEOUT_MS = 30_000;
    public static final long DROP_MAX_UPLOAD_MS = 5L * 60_000L;
    public static final long CLIP_IMAGE_MAX_UPLOAD_MS = 60_000L;
    public static final int HEADER_PHASE_TIMEOUT_MS = 5_000;
    public static final int MAX_HTTP_LINE_BYTES = 8192;
    public static final int MAX_HTTP_HEADER_BLOCK_BYTES = 32 * 1024;
    public static final double MAX_DROP_COORD = 1_000_000.0;
    public static final int MAX_CLIP_IMAGE_BYTES = ClipboardLogic.MAX_IMAGE_BYTES;

    private static final List<String> V11_FEATURES_BASE = Collections.unmodifiableList(
        Arrays.asList("ime", "clipboard", "resize", "multi-window", "viewport", "active-set",
            "pointer-lock", "file-drop", "image-clipboard", "fanout", "workspaces"));
    private static final List<String> V11_FEATURES_LAUNCHER = Collections.unmodifiableList(
        Arrays.asList("ime", "clipboard", "resize", "multi-window", "viewport", "active-set",
            "pointer-lock", "file-drop", "image-clipboard", "fanout", "workspaces", "launcher"));

    public static final int DEFAULT_MAX_VIDEO_FRAMES = 8;
    public static final int DEFAULT_MAX_VIDEO_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CONTROL_QUEUE_ITEMS = 256;

    public static final int IME_ROUTE_NONE = 0;
    public static final int IME_ROUTE_WAYLAND = 1;
    public static final int IME_ROUTE_X11_BRIDGE = 2;
    public static final int IME_ROUTE_X11_EVDEV = 3;
    public static final int MAX_X11_IME_DELETE_KEYS = 64;
    public static final int MAX_X11_IME_COMMIT_CHARS = 512;

    private CastProtocolLogic() {}

    /* ======================== 1. BINARY VIDEO HEADER (24B >BBHIIIQ) ======================== */

    public static final class BinaryHeader {
        public final int type;
        public final int flags;
        public final int streamId;
        public final long seq;
        public final long layoutEpoch;
        public final long encLatUs;
        public final long ptsUs;

        public BinaryHeader(int type, int flags, int streamId,
                            long seq, long layoutEpoch, long encLatUs, long ptsUs) {
            this.type = type & 0xff;
            this.flags = flags & 0xff;
            this.streamId = streamId & 0xffff;
            this.seq = seq & 0xffffffffL;
            this.layoutEpoch = layoutEpoch & 0xffffffffL;
            this.encLatUs = encLatUs & 0xffffffffL;
            this.ptsUs = ptsUs;
        }
    }

    public static byte[] encodeBinaryHeader(int type, int flags, int streamId,
                                            long seq, long layoutEpoch, long encLatUs, long ptsUs) {
        byte[] dst = new byte[BIN_HDR_LEN];
        encodeBinaryHeader(dst, 0, type, flags, streamId, seq, layoutEpoch, encLatUs, ptsUs);
        return dst;
    }

    public static void encodeBinaryHeader(byte[] dst, int off, int type, int flags, int streamId,
                                          long seq, long layoutEpoch, long encLatUs, long ptsUs) {
        dst[off]     = (byte) (type & 0xff);
        dst[off + 1] = (byte) (flags & 0xff);
        dst[off + 2] = (byte) ((streamId >>> 8) & 0xff);
        dst[off + 3] = (byte) (streamId & 0xff);
        putIntBE(dst, off + 4, (int) seq);
        putIntBE(dst, off + 8, (int) layoutEpoch);
        putIntBE(dst, off + 12, (int) encLatUs);
        putLongBE(dst, off + 16, ptsUs);
    }

    public static BinaryHeader decodeBinaryHeader(byte[] src, int off, int len) {
        if (src == null || off < 0 || len < BIN_HDR_LEN || off + BIN_HDR_LEN > src.length) {
            return null;
        }
        int type = src[off] & 0xff;
        int flags = src[off + 1] & 0xff;
        int streamId = ((src[off + 2] & 0xff) << 8) | (src[off + 3] & 0xff);
        long seq = getUIntBE(src, off + 4);
        long layoutEpoch = getUIntBE(src, off + 8);
        long encLatUs = getUIntBE(src, off + 12);
        long ptsUs = getLongBE(src, off + 16);
        return new BinaryHeader(type, flags, streamId, seq, layoutEpoch, encLatUs, ptsUs);
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off]     = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static long getUIntBE(byte[] b, int off) {
        return (((long) (b[off] & 0xff)) << 24)
            | (((long) (b[off + 1] & 0xff)) << 16)
            | (((long) (b[off + 2] & 0xff)) << 8)
            | ((long) (b[off + 3] & 0xff));
    }

    public static void putLongBE(byte[] b, int off, long v) {
        b[off]     = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    private static long getLongBE(byte[] b, int off) {
        return (((long) (b[off] & 0xff)) << 56)
            | (((long) (b[off + 1] & 0xff)) << 48)
            | (((long) (b[off + 2] & 0xff)) << 40)
            | (((long) (b[off + 3] & 0xff)) << 32)
            | (((long) (b[off + 4] & 0xff)) << 24)
            | (((long) (b[off + 5] & 0xff)) << 16)
            | (((long) (b[off + 6] & 0xff)) << 8)
            | ((long) (b[off + 7] & 0xff));
    }

    /* ======================== 2. SECURITY, ORIGIN & WS HELPERS ======================== */

    public static boolean hasControlChars(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    /** Validates an RFC 7230 HTTP header field-name token (non-empty, {@code tchar} only). */
    public static boolean isValidHttpHeaderName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\''
                || c == '*' || c == '+' || c == '-' || c == '.' || c == '^' || c == '_'
                || c == '`' || c == '|' || c == '~';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isSafeMimeTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
            || c == '!' || c == '#' || c == '$' || c == '&' || c == '^'
            || c == '_' || c == '.' || c == '+' || c == '-';
    }

    /**
     * Validates and normalizes an optional {@code X-Cast-Mime} header to strict {@code type/subtype}
     * syntax (RFC 6838 safe token chars only, stripping any {@code ;params} suffix).
     * Returns {@code ""} gracefully when absent or syntactically invalid.
     */
    public static String sanitizeDropMime(String rawMime) {
        if (rawMime == null) return "";
        String s = rawMime.trim();
        if (s.isEmpty() || s.length() > MAX_DROP_MIME_HEADER_BYTES) return "";
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi).trim();
        s = s.toLowerCase(Locale.ROOT);
        int slash = s.indexOf('/');
        if (slash <= 0 || slash >= s.length() - 1 || s.indexOf('/', slash + 1) >= 0) return "";
        for (int i = 0; i < s.length(); i++) {
            if (i == slash) continue;
            if (!isSafeMimeTokenChar(s.charAt(i))) return "";
        }
        return s;
    }

    /**
     * Validates HTTP {@code Origin} against {@code Host} per Aquicast v1 spec §1.3:
     * <ul>
     *   <li>Absent/blank Origin is allowed (native/CLI clients; still requires client_hello.auth).</li>
     *   <li>Literal "null" Origin is rejected.</li>
     *   <li>Present Origin must strictly match Host (no path/query/fragment/userinfo).</li>
     *   <li>Loopback mode: Host must be 127.0.0.1:&lt;p&gt; or localhost:&lt;p&gt; (1..65535);
     *       Origin may be http://&lt;same-host&gt; or https://&lt;same-host&gt;.</li>
     *   <li>Proxy mode (opt-in): non-loopback Origin must be https://&lt;same-host&gt;.</li>
     *   <li>Plain-HTTP LAN mode (opt-in): non-loopback Origin may be http://&lt;same-host&gt;.</li>
     * </ul>
     */
    public static boolean isAllowedCastWsOrigin(String origin, String hostHeader, boolean allowRemoteProxy) {
        return isAllowedCastWsOrigin(origin, hostHeader, allowRemoteProxy, false);
    }

    public static boolean isAllowedCastWsOrigin(String origin, String hostHeader,
                                                boolean allowRemoteProxy, boolean allowPlainLanHttp) {
        if (hasControlChars(origin) || hasControlChars(hostHeader)) return false;
        if (origin == null) return true;
        String o = origin.trim();
        if (o.isEmpty()) return true;
        String oLower = o.toLowerCase(Locale.ROOT);
        if ("null".equals(oLower)) return false;
        if (hostHeader == null) return false;
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty() || containsBadAuthorityChar(h)) return false;

        boolean isHttps;
        String originAuth;
        if (oLower.startsWith("http://")) {
            isHttps = false;
            originAuth = oLower.substring(7);
        } else if (oLower.startsWith("https://")) {
            isHttps = true;
            originAuth = oLower.substring(8);
        } else {
            return false;
        }
        if (originAuth.isEmpty() || containsBadAuthorityChar(originAuth)) return false;
        if (!originAuth.equals(h)) return false;

        if (isValidLoopbackHostPort(h)) return true;
        if (isHttps) return allowRemoteProxy && isValidRemoteHostPort(h);
        return allowPlainLanHttp && isValidRemoteHostPort(h);
    }

    public static final int BANNER_HIDDEN = 0;
    public static final int BANNER_LOOPBACK_LISTENING = 1;
    public static final int BANNER_LOOPBACK_CONNECTED = 2;
    public static final int BANNER_LAN_LISTENING = 3;
    public static final int BANNER_REMOTE_CONNECTED = 4;

    /**
     * Normalizes a raw socket peer address (strips leading slash, IPv6 zone suffix, and
     * {@code ::ffff:} IPv4-mapped prefix). Returns {@code ""} for null/blank input.
     */
    public static String normalizePeerAddress(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);
        if (s.isEmpty()) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("::ffff:") && s.length() > 7) {
            return s.substring(7);
        }
        if ("0:0:0:0:0:0:0:1".equals(lower)) return "::1";
        return s;
    }

    /** Returns true for loopback peer addresses (127.0.0.0/8, ::1, localhost). */
    public static boolean isLoopbackAddress(String raw) {
        String s = normalizePeerAddress(raw).toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return false;
        if ("::1".equals(s) || "localhost".equals(s)) return true;
        if (!s.startsWith("127.")) return false;
        int parts = 0, val = 0, digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                if (digits == 0 || parts >= 3) return false;
                parts++;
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
        return parts == 3 && digits > 0;
    }

    /** Classifies the Home-screen Aquicast banner severity tier. */
    public static int classifyBannerState(boolean running, boolean lanHttpActive,
                                          boolean clientConnected, String peerAddress) {
        if (!running) return BANNER_HIDDEN;
        if (clientConnected) {
            boolean remotePeer = !normalizePeerAddress(peerAddress).isEmpty() && !isLoopbackAddress(peerAddress);
            return (lanHttpActive || remotePeer) ? BANNER_REMOTE_CONNECTED : BANNER_LOOPBACK_CONNECTED;
        }
        return lanHttpActive ? BANNER_LAN_LISTENING : BANNER_LOOPBACK_LISTENING;
    }

    /**
     * Picks the best LAN/USB-tether IPv4 considering both interface type and RFC1918 subnet priority.
     * Prioritizes Wi-Fi/Ethernet ({@code wlan*}, {@code eth*}) &gt; USB tethering / hotspot
     * ({@code rndis*}, {@code ncm*}, {@code usb*}, {@code ap*}, {@code swlan*}) &gt; generic &gt; VPN
     * tunnels ({@code tun*}/{@code wg*}), while rejecting Wi-Fi Direct ({@code p2p*}), cellular
     * ({@code rmnet*}/{@code ccmni*}/{@code clat*}), loopback, and dummy interfaces.
     */
    public static String selectBestLanInterfaceIpv4(List<String> ifaceNames, List<String> ipv4Candidates) {
        if (ipv4Candidates == null || ipv4Candidates.isEmpty()) return null;
        String best = null;
        int bestScore = 0;
        int n = ipv4Candidates.size();
        for (int i = 0; i < n; i++) {
            String ip = ipv4Candidates.get(i);
            int ipRank = lanIpv4Rank(ip);
            if (ipRank <= 0) continue;
            String iface = (ifaceNames != null && i < ifaceNames.size()) ? ifaceNames.get(i) : null;
            int ifRank = lanInterfaceRank(iface);
            if (ifRank <= 0) continue;
            int score = ifRank * 10 + ipRank;
            if (score > bestScore) {
                bestScore = score;
                best = ip;
            }
        }
        return best;
    }

    private static int lanInterfaceRank(String ifaceName) {
        if (ifaceName == null || ifaceName.isEmpty()) return 2;
        String n = ifaceName.trim().toLowerCase(Locale.ROOT);
        if (n.isEmpty()) return 2;
        if (n.equals("lo") || n.startsWith("lo:")
                || n.startsWith("p2p") || n.startsWith("dummy")
                || n.startsWith("rmnet") || n.startsWith("v4-rmnet")
                || n.startsWith("ccmni") || n.startsWith("clat")
                || n.startsWith("epdg") || n.startsWith("ims")) {
            return 0;
        }
        if (n.startsWith("wlan") || n.startsWith("wifi") || n.startsWith("eth") || n.startsWith("en")) {
            return 4;
        }
        if (n.startsWith("rndis") || n.startsWith("ncm") || n.startsWith("usb")
                || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap")
                || n.startsWith("bridge")) {
            return 3;
        }
        if (n.startsWith("tun") || n.startsWith("tap") || n.startsWith("wg")
                || n.startsWith("utun") || n.startsWith("ppp") || n.startsWith("tailscale")) {
            return 1;
        }
        return 2;
    }

    /**
     * Picks the best non-loopback LAN/USB-tether IPv4 candidate:
     * {@code 192.168.*} &gt; {@code 10.*} &gt; {@code 172.16-31.*} &gt; other non-loopback non-link-local.
     * Rejects {@code 127.*}, {@code 169.254.*}, {@code 0.*}, multicast/reserved (&ge;224), and invalid strings.
     */
    public static String selectBestLanIpv4(List<String> ipv4Candidates) {
        if (ipv4Candidates == null || ipv4Candidates.isEmpty()) return null;
        String best = null;
        int bestRank = 0;
        for (String ip : ipv4Candidates) {
            int rank = lanIpv4Rank(ip);
            if (rank > bestRank) {
                bestRank = rank;
                best = ip;
            }
        }
        return best;
    }

    private static int lanIpv4Rank(String ip) {
        if (ip == null || ip.isEmpty() || ip.length() > 15) return 0;
        int a = -1, b = -1, part = 0, val = 0, digits = 0;
        for (int i = 0; i < ip.length(); i++) {
            char c = ip.charAt(i);
            if (c == '.') {
                if (digits == 0 || part >= 3) return 0;
                if (part == 0) a = val;
                else if (part == 1) b = val;
                part++;
                val = 0;
                digits = 0;
            } else if (c >= '0' && c <= '9') {
                if (digits > 0 && val == 0) return 0;
                val = val * 10 + (c - '0');
                if (val > 255) return 0;
                digits++;
            } else {
                return 0;
            }
        }
        if (part != 3 || digits == 0) return 0;
        if (a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224) return 0;
        if (a == 192 && b == 168) return 4;
        if (a == 10) return 3;
        if (a == 172 && b >= 16 && b <= 31) return 2;
        return 1;
    }

    private static boolean containsBadAuthorityChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= ' ' || c == '/' || c == '?' || c == '#' || c == '@' || c == '\\') return true;
        }
        return false;
    }

    private static boolean isValidLoopbackHostPort(String hostPort) {
        int colon = hostPort.lastIndexOf(':');
        if (colon <= 0 || colon >= hostPort.length() - 1) return false;
        String host = hostPort.substring(0, colon);
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) return false;
        return isValidDecimalPort(hostPort.substring(colon + 1));
    }

    private static boolean isValidRemoteHostPort(String hostPort) {
        String host = hostPort;
        int colon = hostPort.lastIndexOf(':');
        if (colon >= 0) {
            if (colon == 0 || colon == hostPort.length() - 1) return false;
            if (!isValidDecimalPort(hostPort.substring(colon + 1))) return false;
            host = hostPort.substring(0, colon);
        }
        if (host.isEmpty() || host.length() > 253 || "null".equals(host)) return false;
        if (host.startsWith(".") || host.endsWith(".") || host.contains("..")) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isValidDecimalPort(String portStr) {
        if (portStr.isEmpty() || portStr.length() > 5) return false;
        if (portStr.charAt(0) == '0') return false;
        int port = 0;
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') return false;
            port = port * 10 + (c - '0');
        }
        return port >= 1 && port <= 65535;
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ab = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(ab, bb);
    }

    /**
     * Parses an HTTP {@code Authorization: Bearer <32-hex-token>} header value.
     * Returns the exact 32-char lowercase hex token, or {@code null} if malformed.
     */
    public static String parseBearerToken(String authHeader) {
        if (authHeader == null || hasControlChars(authHeader)) return null;
        String s = authHeader.trim();
        if (s.length() < 39) return null; /* "Bearer " (7) + 32 hex */
        if (!s.regionMatches(true, 0, "Bearer", 0, 6)) return null;
        if (s.charAt(6) != ' ') return null;
        int i = 6;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        String tok = s.substring(i);
        if (tok.length() != 32) return null;
        for (int k = 0; k < 32; k++) {
            char c = tok.charAt(k);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        return tok;
    }

    public static String httpReasonPhrase(int statusCode) {
        switch (statusCode) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default:  return "Error";
        }
    }

    /** Strict Content-Length parse result for HTTP side-channel POST endpoints. */
    public static final class ContentLengthResult {
        public final boolean ok;
        public final int httpStatus;
        public final String errorMsg;
        public final long length;

        private ContentLengthResult(boolean ok, int httpStatus, String errorMsg, long length) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.errorMsg = errorMsg;
            this.length = length;
        }

        public static ContentLengthResult ok(long length) {
            return new ContentLengthResult(true, 200, "", length);
        }

        public static ContentLengthResult error(int status, String msg) {
            return new ContentLengthResult(false, status, msg, -1L);
        }
    }

    /**
     * Strictly parses an HTTP {@code Content-Length} header before reading any request body.
     * Rejects missing header with 411, duplicate/smuggled/invalid syntax with 400,
     * values below {@code minBytes} with 400, and values above {@code maxBytes} with 413.
     */
    public static ContentLengthResult parseContentLength(String rawHeader, boolean duplicateHeader,
                                                         boolean hasTransferEncoding,
                                                         long minBytes, long maxBytes) {
        if (duplicateHeader) {
            return ContentLengthResult.error(400, "invalid_content_length");
        }
        if (rawHeader == null) {
            return ContentLengthResult.error(411, "length_required");
        }
        if (hasTransferEncoding || hasControlChars(rawHeader)) {
            return ContentLengthResult.error(400, "invalid_content_length");
        }
        String s = rawHeader.trim();
        if (s.isEmpty()) {
            return ContentLengthResult.error(411, "length_required");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return ContentLengthResult.error(400, "invalid_content_length");
            }
        }
        long val = 0L;
        boolean overflow = false;
        for (int i = 0; i < s.length(); i++) {
            int d = s.charAt(i) - '0';
            if (val > (Long.MAX_VALUE - d) / 10L) {
                overflow = true;
                break;
            }
            val = val * 10L + d;
        }
        if (overflow || val > maxBytes) {
            return ContentLengthResult.error(413, "payload_too_large");
        }
        if (val < minBytes) {
            return ContentLengthResult.error(400, "empty_body");
        }
        return ContentLengthResult.ok(val);
    }

    private static boolean isLowerHexInRange(String s, int minLen, int maxLen) {
        if (s == null) return false;
        int len = s.length();
        if (len < minLen || len > maxLen) return false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Validates a batch identifier strictly matching {@code ^[0-9a-f]{16,32}$}. */
    public static boolean isValidBatchId(String batchId) {
        return isLowerHexInRange(batchId, 16, 32);
    }

    /** Validates a fan-out session clientId strictly matching {@code ^[0-9a-f]{16,32}$}. */
    public static boolean isValidClientId(String clientId) {
        return isLowerHexInRange(clientId, 16, 32);
    }

    /**
     * Trims and validates {@code raw} as a fan-out {@code clientId}.
     * Returns {@code ""} when absent or invalid (degrading to legacy single-client mode).
     */
    public static String normalizeClientId(String raw) {
        if (raw == null || hasControlChars(raw)) return "";
        String s = raw.trim();
        return isValidClientId(s) ? s : "";
    }

    /** Normalizes a client UI mode string to {@link #MODE_WINDOW} or {@link #MODE_WORKSPACE}. */
    public static String normalizeClientMode(String raw) {
        if (raw == null || hasControlChars(raw)) return MODE_WORKSPACE;
        return MODE_WINDOW.equals(raw.trim()) ? MODE_WINDOW : MODE_WORKSPACE;
    }

    /** Returns {@code true} iff {@code raw} (trimmed) is {@code "workspace"} or {@code "window"}. */
    public static boolean isRecognizedClientMode(String raw) {
        if (raw == null || hasControlChars(raw)) return false;
        String s = raw.trim();
        return MODE_WORKSPACE.equals(s) || MODE_WINDOW.equals(s);
    }

    /** Returns {@code true} iff {@code ws} is a valid workspace ID in {@code [1, 9]}. */
    public static boolean isValidWorkspaceId(int ws) {
        return ws >= MIN_WORKSPACE && ws <= MAX_WORKSPACE;
    }

    /** Normalizes a workspace ID to {@code [1, 9]}, defaulting to {@link #DEFAULT_WORKSPACE} (1). */
    public static int normalizeWorkspaceId(int ws) {
        return isValidWorkspaceId(ws) ? ws : DEFAULT_WORKSPACE;
    }

    /** Normalizes a client-requested workspace ID to {@code [1, 9]}, or {@code 0} for auto-assign. */
    public static int normalizeRequestedWorkspaceId(int ws) {
        return isValidWorkspaceId(ws) ? ws : 0;
    }

    private static int hexNibble(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
        return -1;
    }

    /**
     * Decodes an RFC 3986 percent-encoded UTF-8 header value (matching JS {@code encodeURIComponent}).
     * Rejects values exceeding {@code maxEncodedBytes}, non-printable ASCII, malformed {@code %XX},
     * decoded NUL bytes, or invalid UTF-8 sequences by returning {@code null}.
     * Does NOT treat {@code '+'} as space.
     */
    public static String decodePercentUtf8(String encoded, int maxEncodedBytes) {
        if (encoded == null || encoded.isEmpty()) return "";
        int n = encoded.length();
        if (n > maxEncodedBytes) return null;
        ByteArrayOutputStream raw = new ByteArrayOutputStream(n);
        for (int i = 0; i < n; i++) {
            char c = encoded.charAt(i);
            if (c < 0x20 || c >= 0x7f) return null;
            if (c == '%') {
                if (i + 2 >= n) return null;
                int hi = hexNibble(encoded.charAt(i + 1));
                int lo = hexNibble(encoded.charAt(i + 2));
                if (hi < 0 || lo < 0) return null;
                int b = (hi << 4) | lo;
                if (b == 0) return null;
                raw.write(b);
                i += 2;
            } else {
                raw.write((byte) c);
            }
        }
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(ByteBuffer.wrap(raw.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static int parseStrictNonNegInt(String raw, int maxVal) {
        if (raw == null || hasControlChars(raw)) return -1;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 10) return -1;
        long val = 0L;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = val * 10L + (c - '0');
            if (val > maxVal) return -1;
        }
        return (int) val;
    }

    /** Parsed and validated {@code X-Cast-*} headers for {@code POST /drop}. */
    public static final class DropHeaders {
        public final boolean ok;
        public final int httpStatus;
        public final String errorMsg;
        public final int winId;
        public final double x;
        public final double y;
        public final String decodedName;
        public final String mime;
        public final String batchId;
        public final int index;
        public final int count;

        private DropHeaders(boolean ok, int httpStatus, String errorMsg,
                            int winId, double x, double y,
                            String decodedName, String mime,
                            String batchId, int index, int count) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.errorMsg = errorMsg;
            this.winId = winId;
            this.x = x;
            this.y = y;
            this.decodedName = decodedName;
            this.mime = mime;
            this.batchId = batchId;
            this.index = index;
            this.count = count;
        }

        public static DropHeaders error(int status, String msg) {
            return new DropHeaders(false, status, msg, 0, 0.0, 0.0, "", "", null, 0, 1);
        }
    }

    /** Validates and decodes all {@code X-Cast-*} headers for {@code POST /drop}. */
    public static DropHeaders parseDropHeaders(String winHeader, String xHeader, String yHeader,
                                               String nameHeader, String mimeHeader,
                                               String batchHeader, String indexHeader, String countHeader) {
        int winId = parseStrictNonNegInt(winHeader, Integer.MAX_VALUE);
        if (winId <= 0) return DropHeaders.error(400, "invalid_win");

        double x = 0.0;
        if (xHeader != null && !xHeader.trim().isEmpty()) {
            if (hasControlChars(xHeader)) return DropHeaders.error(400, "invalid_coords");
            try {
                x = Double.parseDouble(xHeader.trim());
            } catch (NumberFormatException e) {
                return DropHeaders.error(400, "invalid_coords");
            }
            if (!Double.isFinite(x)) return DropHeaders.error(400, "invalid_coords");
            x = Math.max(-MAX_DROP_COORD, Math.min(MAX_DROP_COORD, x));
        }
        double y = 0.0;
        if (yHeader != null && !yHeader.trim().isEmpty()) {
            if (hasControlChars(yHeader)) return DropHeaders.error(400, "invalid_coords");
            try {
                y = Double.parseDouble(yHeader.trim());
            } catch (NumberFormatException e) {
                return DropHeaders.error(400, "invalid_coords");
            }
            if (!Double.isFinite(y)) return DropHeaders.error(400, "invalid_coords");
            y = Math.max(-MAX_DROP_COORD, Math.min(MAX_DROP_COORD, y));
        }

        String decodedName = "";
        if (nameHeader != null && !nameHeader.isEmpty()) {
            decodedName = decodePercentUtf8(nameHeader.trim(), MAX_DROP_NAME_HEADER_BYTES);
            if (decodedName == null) return DropHeaders.error(400, "invalid_name");
        }

        String mime = "";
        if (mimeHeader != null && !mimeHeader.isEmpty()) {
            if (hasControlChars(mimeHeader)) return DropHeaders.error(400, "invalid_mime");
            mime = sanitizeDropMime(mimeHeader);
        }

        int count = 1;
        if (countHeader != null && !countHeader.trim().isEmpty()) {
            count = parseStrictNonNegInt(countHeader, MAX_DROP_FILES);
            if (count < 1) return DropHeaders.error(400, "invalid_count");
        }

        int index;
        if (indexHeader == null || indexHeader.trim().isEmpty()) {
            if (count > 1) return DropHeaders.error(400, "invalid_index");
            index = 0;
        } else {
            index = parseStrictNonNegInt(indexHeader, count - 1);
            if (index < 0) return DropHeaders.error(400, "invalid_index");
        }

        String batchId = null;
        if (batchHeader != null && !batchHeader.trim().isEmpty()) {
            String trimmedBatch = batchHeader.trim();
            if (!isValidBatchId(trimmedBatch)) return DropHeaders.error(400, "invalid_batch");
            batchId = trimmedBatch;
        } else if (count > 1) {
            return DropHeaders.error(400, "invalid_batch");
        }

        return new DropHeaders(true, 200, "", winId, x, y, decodedName, mime, batchId, index, count);
    }

    /** Result of parsing optional {@code ?seq=<n>} query parameter for {@code GET /clip/image}. */
    public static final class SeqQueryResult {
        public final boolean ok;
        public final boolean hasSeq;
        public final long seq;

        private SeqQueryResult(boolean ok, boolean hasSeq, long seq) {
            this.ok = ok;
            this.hasSeq = hasSeq;
            this.seq = seq;
        }
    }

    /**
     * Parses optional {@code seq=<positive-int64>} from a URL query string (without leading '?').
     * Rejects duplicate, blank, negative, zero, non-numeric, or overflowing {@code seq} values.
     * Ignores unrelated query parameters (never extracts auth tokens from query strings).
     */
    public static SeqQueryResult parseOptionalSeqQuery(String query) {
        if (query == null || query.isEmpty()) {
            return new SeqQueryResult(true, false, 0L);
        }
        if (hasControlChars(query)) {
            return new SeqQueryResult(false, false, 0L);
        }
        boolean found = false;
        long seqVal = 0L;
        int start = 0;
        int len = query.length();
        while (start <= len) {
            int amp = query.indexOf('&', start);
            int end = amp >= 0 ? amp : len;
            if (end > start) {
                int eq = query.indexOf('=', start);
                String k;
                String v;
                if (eq >= 0 && eq < end) {
                    k = query.substring(start, eq);
                    v = query.substring(eq + 1, end);
                } else {
                    k = query.substring(start, end);
                    v = "";
                }
                if ("seq".equals(k)) {
                    if (found || v.isEmpty()) return new SeqQueryResult(false, false, 0L);
                    long parsed = 0L;
                    for (int i = 0; i < v.length(); i++) {
                        char c = v.charAt(i);
                        if (c < '0' || c > '9') return new SeqQueryResult(false, false, 0L);
                        int d = c - '0';
                        if (parsed > (Long.MAX_VALUE - d) / 10L) return new SeqQueryResult(false, false, 0L);
                        parsed = parsed * 10L + d;
                    }
                    if (parsed <= 0L) return new SeqQueryResult(false, false, 0L);
                    found = true;
                    seqVal = parsed;
                }
            }
            if (amp < 0) break;
            start = amp + 1;
        }
        return new SeqQueryResult(true, found, seqVal);
    }

    public static String computeWsAccept(String secWebSocketKey) {
        if (secWebSocketKey == null) return "";
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((secWebSocketKey.trim() + WS_MAGIC).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] encodeWsFrameHeader(int firstByte, int payloadLen) {
        if (payloadLen < 0) throw new IllegalArgumentException("negative payloadLen");
        if (payloadLen < 126) {
            return new byte[]{(byte) firstByte, (byte) payloadLen};
        }
        if (payloadLen <= 65535) {
            return new byte[]{
                (byte) firstByte, 126,
                (byte) ((payloadLen >>> 8) & 0xff),
                (byte) (payloadLen & 0xff)
            };
        }
        byte[] hdr = new byte[10];
        hdr[0] = (byte) firstByte;
        hdr[1] = 127;
        putLongBE(hdr, 2, payloadLen);
        return hdr;
    }

    public static byte[] encodeWsClosePayload(int code, String reason) {
        byte[] msg = (reason != null && !reason.isEmpty()) ? reason.getBytes(StandardCharsets.UTF_8) : new byte[0];
        int msgLen = Math.min(msg.length, 123);
        byte[] out = new byte[2 + msgLen];
        out[0] = (byte) ((code >>> 8) & 0xff);
        out[1] = (byte) (code & 0xff);
        if (msgLen > 0) System.arraycopy(msg, 0, out, 2, msgLen);
        return out;
    }

    /* ======================== 3. PROFILE NEGOTIATION ======================== */

    public static String normalizeCodecPref(String raw) {
        if (raw == null) return CODEC_PREF_AUTO;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (CODEC_PREF_H264.equals(s) || "avc".equals(s)) return CODEC_PREF_H264;
        if (CODEC_PREF_HEVC.equals(s) || "h265".equals(s)) return CODEC_PREF_HEVC;
        return CODEC_PREF_AUTO;
    }

    public static String negotiateProfile(List<String> clientProfiles, boolean hevcSupported) {
        return negotiateProfile(clientProfiles, hevcSupported, CODEC_PREF_AUTO);
    }

    public static String negotiateProfile(List<String> clientProfiles, boolean hevcSupported, String codecPref) {
        if (clientProfiles == null || clientProfiles.isEmpty()) return null;
        String pref = normalizeCodecPref(codecPref);
        boolean allowHevc = hevcSupported && !CODEC_PREF_H264.equals(pref);
        if (CODEC_PREF_HEVC.equals(pref) && allowHevc) {
            for (String p : clientProfiles) {
                if (PROFILE_ATLAS_HEVC.equals(p)) return PROFILE_ATLAS_HEVC;
            }
        }
        for (String p : clientProfiles) {
            if (PROFILE_ATLAS_HEVC.equals(p) && allowHevc) return PROFILE_ATLAS_HEVC;
            if (PROFILE_ATLAS_H264.equals(p)) return PROFILE_ATLAS_H264;
        }
        return null;
    }

    public static String negotiateSharedProfile(List<List<String>> allClientProfiles, boolean hevcSupported) {
        return negotiateSharedProfile(allClientProfiles, hevcSupported, CODEC_PREF_AUTO);
    }

    /**
     * Computes the shared video profile across all active fan-out sessions:
     * every session must support baseline {@link #PROFILE_ATLAS_H264}; selects
     * {@link #PROFILE_ATLAS_HEVC} only when hardware HEVC is enabled, {@code codecPref}
     * is not forced to H.264, and every active session advertises {@link #PROFILE_ATLAS_HEVC}.
     */
    public static String negotiateSharedProfile(List<List<String>> allClientProfiles,
                                                boolean hevcSupported, String codecPref) {
        if (allClientProfiles == null || allClientProfiles.isEmpty()) return null;
        boolean allSupportHevc = true;
        for (List<String> profiles : allClientProfiles) {
            if (profiles == null || profiles.isEmpty()) return null;
            boolean hasH264 = false;
            boolean hasHevc = false;
            for (String p : profiles) {
                if (PROFILE_ATLAS_H264.equals(p)) hasH264 = true;
                else if (PROFILE_ATLAS_HEVC.equals(p)) hasHevc = true;
            }
            if (!hasH264) return null;
            if (!hasHevc) allSupportHevc = false;
        }
        String pref = normalizeCodecPref(codecPref);
        if (!hevcSupported || CODEC_PREF_H264.equals(pref)) {
            return PROFILE_ATLAS_H264;
        }
        return allSupportHevc ? PROFILE_ATLAS_HEVC : PROFILE_ATLAS_H264;
    }

    public static String codecStringForProfile(String profile) {
        return PROFILE_ATLAS_HEVC.equals(profile) ? CODEC_HEVC : CODEC_H264;
    }

    public static boolean isHevcProfile(String profile) {
        return PROFILE_ATLAS_HEVC.equals(profile);
    }

    public static List<String> buildFeatures(boolean allowLauncher) {
        return allowLauncher ? V11_FEATURES_LAUNCHER : V11_FEATURES_BASE;
    }

    public static boolean isLauncherAllowedForSession(boolean lanHttpActive, String peerIp, boolean allowLanLauncher) {
        return !lanHttpActive || isLoopbackAddress(peerIp) || allowLanLauncher;
    }

    public static boolean isValidLauncherId(String s) {
        if (s == null || s.isEmpty() || s.length() > 256) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    public static boolean canLaunchNow(long lastLaunchMs, long nowMs) {
        return lastLaunchMs <= 0L || nowMs < lastLaunchMs || (nowMs - lastLaunchMs) >= LAUNCH_MIN_INTERVAL_MS;
    }

    public static boolean canFetchAppListNow(long lastReqMs, long nowMs) {
        return lastReqMs <= 0L || nowMs < lastReqMs || (nowMs - lastReqMs) >= APP_LIST_MIN_INTERVAL_MS;
    }

    /** Routing plan for an inbound Aquicast {@code ime} message. */
    public static final class ImePlan {
        public final int route;
        public final int delBeforeKeys;
        public final int delAfterKeys;
        public final boolean hasCommit;
        public final String commitText;

        public ImePlan(int route, int delBeforeKeys, int delAfterKeys, String commitText) {
            this.route = route;
            this.delBeforeKeys = delBeforeKeys;
            this.delAfterKeys = delAfterKeys;
            this.commitText = commitText != null ? commitText : "";
            this.hasCommit = !this.commitText.isEmpty();
        }
    }

    public static int clampX11DeleteCount(int raw) {
        if (raw <= 0) return 0;
        return Math.min(raw, MAX_X11_IME_DELETE_KEYS);
    }

    /** Truncates an X11 fallback commit string to {@link #MAX_X11_IME_COMMIT_CHARS} without splitting a surrogate pair. */
    public static String truncateX11Commit(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.length() <= MAX_X11_IME_COMMIT_CHARS) return s;
        int end = MAX_X11_IME_COMMIT_CHARS;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    private static boolean isX11BridgeFriendlyAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\b' || c == 0x7f) return false;
            if (c == '\r' && (i + 1 >= s.length() || s.charAt(i + 1) != '\n')) return false;
        }
        return true;
    }

    /**
     * Decides how {@link CastServer} dispatches an Aquicast {@code ime} message across:
     * <ul>
     *   <li>{@link #IME_ROUTE_WAYLAND}: native Wayland windows or any window with an active
     *       {@code zwp_text_input_v3} session (preserves full preedit/commit/cancel/delete semantics).</li>
     *   <li>{@link #IME_ROUTE_X11_BRIDGE}: X11 windows without active {@code zwp_text_input_v3} when
     *       committing non-ASCII text (CJK/punctuation/emoji), emitting multi-key or busy-queued
     *       Backspace/Delete taps, or committing ASCII while {@code X11ImeBridge} is busy (preserving
     *       FIFO order, single-transport delete+commit ordering, and Qt5/WPS key pacing) when an X11
     *       socket is available.</li>
     *   <li>{@link #IME_ROUTE_X11_EVDEV}: X11 windows committing pure ASCII or a single Backspace/Delete
     *       while idle, or falling back when no X11 socket is available.</li>
     *   <li>{@link #IME_ROUTE_NONE}: invalid {@code winId} or preedit-only/cancel updates on X11.</li>
     * </ul>
     */
    public static ImePlan planImeDispatch(int winId, String commit, String preedit,
                                          int delBefore, int delAfter,
                                          boolean isX11Window, boolean hasActiveTextInput,
                                          boolean hasX11Socket, boolean x11BridgeBusy) {
        if (winId <= 0) return new ImePlan(IME_ROUTE_NONE, 0, 0, "");
        String rawCommit = commit != null ? commit : "";
        if (!isX11Window || hasActiveTextInput) {
            return new ImePlan(IME_ROUTE_WAYLAND, Math.max(0, delBefore), Math.max(0, delAfter), rawCommit);
        }
        int db = clampX11DeleteCount(delBefore);
        int da = clampX11DeleteCount(delAfter);
        String x11Commit = truncateX11Commit(rawCommit);
        if (x11Commit.isEmpty()) {
            if (db == 0 && da == 0) return new ImePlan(IME_ROUTE_NONE, 0, 0, "");
            if (hasX11Socket && (x11BridgeBusy || db + da > 1)) {
                return new ImePlan(IME_ROUTE_X11_BRIDGE, db, da, "");
            }
            return new ImePlan(IME_ROUTE_X11_EVDEV, db, da, "");
        }
        boolean hasNonAscii = ImePolicyLogic.containsNonAscii(x11Commit);
        if (hasX11Socket && (hasNonAscii || (x11BridgeBusy && isX11BridgeFriendlyAscii(x11Commit)))) {
            return new ImePlan(IME_ROUTE_X11_BRIDGE, db, da, x11Commit);
        }
        return new ImePlan(IME_ROUTE_X11_EVDEV, db, da, x11Commit);
    }

    /* ======================== 4. JSON CONTROL ENCODERS ======================== */

    public static final class Stats {
        public final long submitted;
        public final long encoded;
        public final long dropped;
        public final long encLatUs;

        public Stats(long submitted, long encoded, long dropped, long encLatUs) {
            this.submitted = Math.max(0L, submitted);
            this.encoded = Math.max(0L, encoded);
            this.dropped = Math.max(0L, dropped);
            this.encLatUs = Math.max(0L, encLatUs);
        }
    }

    public static String buildServerHelloJson(String profile, List<String> features) {
        return buildServerHelloJson(profile, features, DEFAULT_WORKSPACE);
    }

    public static String buildServerHelloJson(String profile, List<String> features, int workspaceId) {
        List<String> feats = features != null ? features : DEFAULT_FEATURES;
        StringBuilder sb = new StringBuilder(176);
        sb.append("{\"t\":\"server_hello\",\"v\":").append(PROTOCOL_VERSION)
          .append(",\"profile\":");
        appendJsonString(sb, profile != null ? profile : PROFILE_ATLAS_H264);
        sb.append(",\"emitter\":\"oronix\",\"features\":[");
        for (int i = 0; i < feats.size(); i++) {
            if (i > 0) sb.append(',');
            appendJsonString(sb, feats.get(i));
        }
        sb.append("],\"ws\":").append(normalizeWorkspaceId(workspaceId)).append('}');
        return sb.toString();
    }

    public static String buildErrorJson(int code, String msg) {
        StringBuilder sb = new StringBuilder(64);
        sb.append("{\"t\":\"error\",\"code\":").append(code).append(",\"msg\":");
        appendJsonString(sb, msg != null ? msg : "");
        sb.append('}');
        return sb.toString();
    }

    public static final class AppLauncherItem {
        public final String instId;
        public final String instName;
        public final String appKey;
        public final String name;

        public AppLauncherItem(String instId, String instName, String appKey, String name) {
            this.instId = instId != null ? instId : "";
            this.instName = instName != null ? instName : "";
            this.appKey = appKey != null ? appKey : "";
            this.name = name != null ? name : "";
        }
    }

    public static String buildAppListJson(boolean enabled, String reason, List<AppLauncherItem> apps) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"t\":\"app_list\",\"enabled\":").append(enabled)
          .append(",\"reason\":");
        appendJsonString(sb, reason != null ? reason : "");
        sb.append(",\"apps\":[");
        if (apps != null && !apps.isEmpty()) {
            int emitted = 0;
            for (AppLauncherItem item : apps) {
                if (item == null) continue;
                if (emitted >= MAX_LAUNCHER_APPS) break;
                if (emitted > 0) sb.append(',');
                sb.append("{\"instId\":");
                appendJsonString(sb, item.instId);
                sb.append(",\"instName\":");
                appendJsonString(sb, item.instName);
                sb.append(",\"appKey\":");
                appendJsonString(sb, item.appKey);
                sb.append(",\"name\":");
                appendJsonString(sb, item.name);
                sb.append('}');
                emitted++;
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String buildAppLaunchAckJson(String instId, String appKey, boolean ok, String msg) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"t\":\"app_launch_ack\",\"instId\":");
        appendJsonString(sb, instId != null ? instId : "");
        sb.append(",\"appKey\":");
        appendJsonString(sb, appKey != null ? appKey : "");
        sb.append(",\"ok\":").append(ok)
          .append(",\"msg\":");
        appendJsonString(sb, msg != null ? msg : "");
        sb.append('}');
        return sb.toString();
    }

    /**
     * Serializes an {@link CastAtlasLogic.AtlasLayout} into a JSON {@code layout} frame.
     * Emits {@code streams: [...]} only when {@link CastAtlasLogic.AtlasLayout#hasVisibleTiles()} is true,
     * and {@code streams: []} when no visible tiles exist. Culled tiles ({@code streamId == 0}) always
     * serialize zeroed atlas coordinates while preserving their logical column dimensions and scale.
     */
    public static String buildLayoutJson(CastAtlasLogic.AtlasLayout layout) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"t\":\"layout\",\"epoch\":").append(layout.epoch)
          .append(",\"gutter\":").append(layout.gutter)
          .append(",\"streams\":[");
        if (layout.hasVisibleTiles()) {
            sb.append("{\"id\":").append(layout.streamId)
              .append(",\"codec\":");
            appendJsonString(sb, layout.codec);
            sb.append(",\"w\":").append(layout.canvasW)
              .append(",\"h\":").append(layout.canvasH)
              .append(",\"fps\":").append(layout.fps)
              .append('}');
        }
        sb.append("],\"tiles\":[");
        for (int i = 0; i < layout.tiles.size(); i++) {
            if (i > 0) sb.append(',');
            CastAtlasLogic.Tile t = layout.tiles.get(i);
            boolean culled = t.streamId <= 0;
            sb.append("{\"winId\":").append(t.winId)
              .append(",\"streamId\":").append(culled ? 0 : t.streamId)
              .append(",\"x\":").append(culled ? 0 : t.x)
              .append(",\"y\":").append(culled ? 0 : t.y)
              .append(",\"w\":").append(culled ? 0 : t.w)
              .append(",\"h\":").append(culled ? 0 : t.h)
              .append(",\"lw\":").append(t.lw)
              .append(",\"lh\":").append(t.lh)
              .append(",\"scale\":").append(formatScale(t.scale()))
              .append(",\"title\":");
            appendJsonString(sb, t.title);
            sb.append(",\"appId\":");
            appendJsonString(sb, t.appId);
            sb.append(",\"parentWinId\":").append(t.parentWinId)
              .append(",\"focused\":").append(t.focused)
              .append(",\"imeActive\":").append(t.imeActive)
              .append(",\"ptrLocked\":").append(t.ptrLocked)
              .append(",\"claimed\":").append(t.claimed)
              .append(",\"ws\":").append(t.workspaceId)
              .append('}');
        }
        sb.append("],\"wsViewers\":[");
        if (layout.wsViewers != null) {
            for (int i = 0; i < layout.wsViewers.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(layout.wsViewers.get(i).intValue());
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String buildWinMetaJson(int winId, String title, Boolean imeActive) {
        return buildWinMetaJson(winId, title, imeActive, null);
    }

    public static String buildWinMetaJson(int winId, String title, Boolean imeActive, Boolean ptrLocked) {
        StringBuilder sb = new StringBuilder(112);
        sb.append("{\"t\":\"win_meta\",\"winId\":").append(winId);
        if (title != null) {
            sb.append(",\"title\":");
            appendJsonString(sb, title);
        }
        if (imeActive != null) {
            sb.append(",\"imeActive\":").append(imeActive.booleanValue());
        }
        if (ptrLocked != null) {
            sb.append(",\"ptrLocked\":").append(ptrLocked.booleanValue());
        }
        sb.append('}');
        return sb.toString();
    }

    public static String buildClipboardJson(String text, long seq) {
        StringBuilder sb = new StringBuilder(64 + (text != null ? text.length() : 0));
        sb.append("{\"t\":\"clipboard\",\"text\":");
        appendJsonString(sb, text != null ? text : "");
        sb.append(",\"seq\":").append(seq).append('}');
        return sb.toString();
    }

    public static String buildClipboardImgJson(long seq, String mime, long size) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"t\":\"clipboard_img\",\"seq\":").append(seq)
          .append(",\"mime\":");
        appendJsonString(sb, mime != null ? mime : "");
        sb.append(",\"size\":").append(Math.max(0L, size)).append('}');
        return sb.toString();
    }

    public static String buildHttpErrorJson(String msg) {
        StringBuilder sb = new StringBuilder(48);
        sb.append("{\"ok\":false,\"msg\":");
        appendJsonString(sb, msg != null ? msg : "");
        sb.append('}');
        return sb.toString();
    }

    public static String buildDropStagedJson(int index, int count) {
        return "{\"ok\":true,\"staged\":true,\"index\":" + index + ",\"count\":" + count + "}";
    }

    public static String buildDropDeliveredJson(int count, boolean accepted, String guestDir) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"ok\":true,\"delivered\":true,\"count\":").append(count)
          .append(",\"accepted\":").append(accepted)
          .append(",\"guestDir\":");
        appendJsonString(sb, guestDir != null ? guestDir : "");
        sb.append('}');
        return sb.toString();
    }

    public static String buildClipImageOkJson(String mime, long bytes) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"ok\":true,\"mime\":");
        appendJsonString(sb, mime != null ? mime : "");
        sb.append(",\"bytes\":").append(Math.max(0L, bytes)).append('}');
        return sb.toString();
    }

    public static String buildPingJson(long t0) {
        return "{\"t\":\"ping\",\"t0\":" + t0 + "}";
    }

    public static String buildPongJson(long t0, long serverUs, Stats stats) {
        StringBuilder sb = new StringBuilder(144);
        sb.append("{\"t\":\"pong\",\"t0\":").append(t0)
          .append(",\"serverUs\":").append(serverUs);
        if (stats != null) {
            sb.append(",\"stats\":{\"submitted\":").append(stats.submitted)
              .append(",\"encoded\":").append(stats.encoded)
              .append(",\"dropped\":").append(stats.dropped)
              .append(",\"encLatUs\":").append(stats.encLatUs)
              .append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    private static String formatScale(double s) {
        double rounded = Math.round(s * 1000.0) / 1000.0;
        return Double.toString(rounded);
    }

    public static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':  sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                        break;
                }
            }
        }
        sb.append('"');
    }

    /* ======================== 5. JSON CONTROL PARSER (JsonStream) ======================== */

    public static final class ControlMessage {
        public String t = "";
        public int v;
        public String auth = "";
        public List<String> profiles = Collections.emptyList();
        public List<String> features = Collections.emptyList();
        public String profile = "";
        public String emitter = "";
        public int maxStreams;
        public int maxTexSize;
        public int maxFps;

        public int code;
        public String msg = "";

        public int epoch;
        public int gutter;

        public int winId;
        public int streamId;
        public String op = "";
        public String reason = "";
        public String title;
        public Boolean imeActive;
        public Boolean ptrLocked;

        public int w;
        public int h;
        public double scale;
        public boolean focused = true;
        public boolean hasFocused;

        public double x;
        public double y;
        public boolean hasPos;
        public double dx;
        public double dy;
        public int btn;
        public int id;
        public String src = "";
        public boolean discrete;
        public long ts;

        public boolean down;
        public int mods = -1;
        public int locked = -1;

        public String commit = "";
        public String preedit = "";
        public int cursor;
        public int delBefore;
        public int delAfter;

        public String text = "";
        public long seq;
        public String mime = "";
        public long size;

        public long t0;
        public long serverUs;
        public Stats stats;

        /* Aquicast v1.1 additive fields: client_hello viewport hint, viewport active-set, launcher */
        public final int vw;
        public final int vh;
        public final double dpr;
        public final int cols;
        public final List<Integer> visible;
        public final String instId;
        public final String appKey;

        /* Aquicast v1.2 fan-out additive fields: clientId, mode, hasMode, pinWinId */
        public final String clientId;
        public final String mode;
        public final boolean hasMode;
        public final int pinWinId;

        /* Aquicast v1.3 multi-workspace additive fields: ws, hasWs, hasVisible */
        public final int ws;
        public final boolean hasWs;
        public final boolean hasVisible;

        public ControlMessage() {
            this.vw = 0;
            this.vh = 0;
            this.dpr = 0.0;
            this.cols = 1;
            this.visible = Collections.emptyList();
            this.instId = "";
            this.appKey = "";
            this.clientId = "";
            this.mode = MODE_WORKSPACE;
            this.hasMode = false;
            this.pinWinId = 0;
            this.ws = 0;
            this.hasWs = false;
            this.hasVisible = false;
        }

        private ControlMessage(ControlMessage src, int vw, int vh, double dpr, int cols,
                               List<Integer> visible, String instId, String appKey,
                               String clientId, String mode, boolean hasMode, int pinWinId,
                               int ws, boolean hasWs, boolean hasVisible) {
            this.t = src.t;
            this.v = src.v;
            this.auth = src.auth;
            this.profiles = src.profiles;
            this.features = src.features;
            this.profile = src.profile;
            this.emitter = src.emitter;
            this.maxStreams = src.maxStreams;
            this.maxTexSize = src.maxTexSize;
            this.maxFps = src.maxFps;
            this.code = src.code;
            this.msg = src.msg;
            this.epoch = src.epoch;
            this.gutter = src.gutter;
            this.winId = src.winId;
            this.streamId = src.streamId;
            this.op = src.op;
            this.reason = src.reason;
            this.title = src.title;
            this.imeActive = src.imeActive;
            this.ptrLocked = src.ptrLocked;
            this.w = src.w;
            this.h = src.h;
            this.scale = src.scale;
            this.focused = src.focused;
            this.hasFocused = src.hasFocused;
            this.x = src.x;
            this.y = src.y;
            this.hasPos = src.hasPos;
            this.dx = src.dx;
            this.dy = src.dy;
            this.btn = src.btn;
            this.id = src.id;
            this.src = src.src;
            this.discrete = src.discrete;
            this.ts = src.ts;
            this.down = src.down;
            this.mods = src.mods;
            this.locked = src.locked;
            this.commit = src.commit;
            this.preedit = src.preedit;
            this.cursor = src.cursor;
            this.delBefore = src.delBefore;
            this.delAfter = src.delAfter;
            this.text = src.text;
            this.seq = src.seq;
            this.mime = src.mime;
            this.size = src.size;
            this.t0 = src.t0;
            this.serverUs = src.serverUs;
            this.stats = src.stats;
            this.vw = vw;
            this.vh = vh;
            this.dpr = dpr;
            this.cols = cols;
            this.visible = visible != null ? visible : Collections.emptyList();
            this.instId = instId != null ? instId : "";
            this.appKey = appKey != null ? appKey : "";
            this.clientId = clientId != null ? clientId : "";
            this.mode = mode != null ? mode : MODE_WORKSPACE;
            this.hasMode = hasMode;
            this.pinWinId = Math.max(0, pinWinId);
            this.ws = isValidWorkspaceId(ws) ? ws : 0;
            this.hasWs = hasWs && this.ws > 0;
            this.hasVisible = hasVisible;
        }
    }

    /** Parses any Aquicast v1 / v1.1 / v1.2 / v1.3 JSON control message using {@link JsonStream}, ignoring unknown fields. */
    public static ControlMessage parseMessage(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            ControlMessage m = new ControlMessage();
            int vw = 0;
            int vh = 0;
            double dpr = 0.0;
            int cols = 1;
            List<Integer> visible = Collections.emptyList();
            boolean hasVisible = false;
            String instId = "";
            String appKey = "";
            String clientId = "";
            String mode = MODE_WORKSPACE;
            boolean hasMode = false;
            int pinWinId = 0;
            int ws = 0;
            boolean hasWs = false;
            boolean hasX = false;
            boolean hasY = false;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                switch (k) {
                    case "t":          m.t = nn(readStringOrNull(js)); break;
                    case "v":          m.v = (int) js.readLongOrSkip(); break;
                    case "auth":       m.auth = nn(readStringOrNull(js)); break;
                    case "clientId":   clientId = normalizeClientId(readStringOrNull(js)); break;
                    case "mode": {
                        String rawMode = readStringOrNull(js);
                        if (isRecognizedClientMode(rawMode)) {
                            mode = normalizeClientMode(rawMode);
                            hasMode = true;
                        }
                        break;
                    }
                    case "pinWinId": {
                        long pv = js.readLongOrSkip();
                        pinWinId = (pv > 0L && pv <= Integer.MAX_VALUE) ? (int) pv : 0;
                        break;
                    }
                    case "ws": {
                        int b = js.peekNonWs();
                        if ((b >= '0' && b <= '9') || b == '-') {
                            long wv = js.readLongOrSkip();
                            if (wv >= MIN_WORKSPACE && wv <= MAX_WORKSPACE) {
                                ws = (int) wv;
                                hasWs = true;
                            } else {
                                ws = 0;
                                hasWs = false;
                            }
                        } else {
                            js.skipValue(0);
                            ws = 0;
                            hasWs = false;
                        }
                        break;
                    }
                    case "profiles":   m.profiles = readStringListOrSkip(js); break;
                    case "features":   m.features = readStringListOrSkip(js); break;
                    case "profile":    m.profile = nn(readStringOrNull(js)); break;
                    case "emitter":    m.emitter = nn(readStringOrNull(js)); break;
                    case "maxStreams": m.maxStreams = (int) js.readLongOrSkip(); break;
                    case "maxTexSize": m.maxTexSize = (int) js.readLongOrSkip(); break;
                    case "maxFps":     m.maxFps = (int) js.readLongOrSkip(); break;
                    case "code":       m.code = (int) js.readLongOrSkip(); break;
                    case "msg":        m.msg = nn(readStringOrNull(js)); break;
                    case "epoch":      m.epoch = (int) js.readLongOrSkip(); break;
                    case "gutter":     m.gutter = (int) js.readLongOrSkip(); break;
                    case "winId":      m.winId = (int) js.readLongOrSkip(); break;
                    case "streamId":   m.streamId = (int) js.readLongOrSkip(); break;
                    case "op":         m.op = nn(readStringOrNull(js)); break;
                    case "reason":     m.reason = nn(readStringOrNull(js)); break;
                    case "title":      m.title = readStringOrNull(js); break;
                    case "imeActive":  m.imeActive = readBoxedBoolOrNull(js); break;
                    case "ptrLocked":  m.ptrLocked = readBoxedBoolOrNull(js); break;
                    case "w":          m.w = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "h":          m.h = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "vw":         vw = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "vh":         vh = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "dpr":        dpr = js.readDoubleOrSkip(); break;
                    case "cols": {
                        int c = (int) js.readLongOrSkip();
                        if (c > 0) cols = Math.max(1, Math.min(2, c));
                        break;
                    }
                    case "visible": {
                        if (js.peekNonWs() == '[') {
                            hasVisible = true;
                            visible = readVisibleIdsOrSkip(js);
                        } else {
                            js.skipValue(0);
                            visible = Collections.emptyList();
                            hasVisible = false;
                        }
                        break;
                    }
                    case "instId":     instId = nn(readStringOrNull(js)); break;
                    case "appKey":     appKey = nn(readStringOrNull(js)); break;
                    case "scale":      m.scale = js.readDoubleOrSkip(); break;
                    case "focused":    m.focused = js.readBooleanOrSkip(); m.hasFocused = true; break;
                    case "x": {
                        int b = js.peekNonWs();
                        m.x = js.readDoubleOrSkip();
                        if ((b >= '0' && b <= '9') || b == '-') hasX = true;
                        break;
                    }
                    case "y": {
                        int b = js.peekNonWs();
                        m.y = js.readDoubleOrSkip();
                        if ((b >= '0' && b <= '9') || b == '-') hasY = true;
                        break;
                    }
                    case "dx":         m.dx = js.readDoubleOrSkip(); break;
                    case "dy":         m.dy = js.readDoubleOrSkip(); break;
                    case "btn":        m.btn = (int) js.readLongOrSkip(); break;
                    case "id":         m.id = (int) js.readLongOrSkip(); break;
                    case "src":        m.src = nn(readStringOrNull(js)); break;
                    case "discrete":   m.discrete = js.readBooleanOrSkip(); break;
                    case "ts":         m.ts = js.readLongOrSkip(); break;
                    case "down":       m.down = js.readBooleanOrSkip(); break;
                    case "mods":       m.mods = (int) js.readLongOrSkip(); break;
                    case "locked":     m.locked = (int) js.readLongOrSkip(); break;
                    case "commit":     m.commit = nn(readStringOrNull(js)); break;
                    case "preedit":    m.preedit = nn(readStringOrNull(js)); break;
                    case "cursor":     m.cursor = (int) js.readLongOrSkip(); break;
                    case "delBefore":  m.delBefore = (int) js.readLongOrSkip(); break;
                    case "delAfter":   m.delAfter = (int) js.readLongOrSkip(); break;
                    case "text":       m.text = nn(readStringOrNull(js)); break;
                    case "seq":        m.seq = js.readLongOrSkip(); break;
                    case "mime":       m.mime = nn(readStringOrNull(js)); break;
                    case "size":       m.size = js.readLongOrSkip(); break;
                    case "t0":         m.t0 = js.readLongOrSkip(); break;
                    case "serverUs":   m.serverUs = js.readLongOrSkip(); break;
                    case "stats":      m.stats = readStatsOrNull(js); break;
                    default:           js.skipValue(0); break;
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0 || m.t.isEmpty()) return null;
            m.hasPos = hasX && hasY;
            return new ControlMessage(m, vw, vh, dpr, cols, visible, instId, appKey,
                clientId, mode, hasMode, pinWinId, ws, hasWs, hasVisible);
        } catch (IOException e) {
            return null;
        }
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }

    private static String readStringOrNull(JsonStream js) throws IOException {
        if (js.peekNonWs() == '"') return js.readString();
        js.skipValue(0);
        return null;
    }

    private static Boolean readBoxedBoolOrNull(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == 't' || b == 'f') return Boolean.valueOf(js.readBooleanOrSkip());
        js.skipValue(0);
        return null;
    }

    private static List<String> readStringListOrSkip(JsonStream js) throws IOException {
        if (js.peekNonWs() != '[') {
            js.skipValue(0);
            return Collections.emptyList();
        }
        js.expect('[');
        List<String> out = new ArrayList<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"') out.add(js.readString());
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return out;
    }

    private static List<Integer> readVisibleIdsOrSkip(JsonStream js) throws IOException {
        if (js.peekNonWs() != '[') {
            js.skipValue(0);
            return Collections.emptyList();
        }
        js.expect('[');
        List<Integer> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            int b = js.peekNonWs();
            if ((b >= '0' && b <= '9') || b == '-') {
                long v = js.readLongOrSkip();
                if (v > 0L && v <= Integer.MAX_VALUE && out.size() < MAX_VISIBLE_IDS) {
                    int id = (int) v;
                    if (seen.add(id)) out.add(id);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    private static Stats readStatsOrNull(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        long sub = 0, enc = 0, drop = 0, lat = 0;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            switch (k) {
                case "submitted": sub = js.readLongOrSkip(); break;
                case "encoded":   enc = js.readLongOrSkip(); break;
                case "dropped":   drop = js.readLongOrSkip(); break;
                case "encLatUs":  lat = js.readLongOrSkip(); break;
                default:          js.skipValue(0); break;
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return new Stats(sub, enc, drop, lat);
    }

    /* ======================== 6. BOUNDED DROP-TO-NEXT-IDR QUEUE ======================== */

    public static final class OutboundFrame {
        public final int wsFirstByte;
        public final int videoType; /* 0=control/ws, 1=CONFIG, 2=KEY, 3=DELTA */
        public final byte[] header; /* 24B binary header for video, null otherwise */
        public final byte[] payload;
        public final boolean closeAfter;

        OutboundFrame(int wsFirstByte, int videoType, byte[] header, byte[] payload, boolean closeAfter) {
            this.wsFirstByte = wsFirstByte;
            this.videoType = videoType;
            this.header = header;
            this.payload = payload != null ? payload : new byte[0];
            this.closeAfter = closeAfter;
        }

        public int totalPayloadLen() {
            return (header != null ? header.length : 0) + payload.length;
        }
    }

    public static final class OfferResult {
        public final boolean enqueued;
        public final boolean dropped;
        public final boolean requestSync;

        OfferResult(boolean enqueued, boolean dropped, boolean requestSync) {
            this.enqueued = enqueued;
            this.dropped = dropped;
            this.requestSync = requestSync;
        }
    }

    /**
     * Thread-safe bounded single-client outbound queue implementing Aquicast v1 Drop-to-Next-IDR:
     * never blocks producer loops; on video queue overflow (>8 frames or >2 MiB) or slow write,
     * drops queued DELTA frames while preserving JSON control and CONFIG frames, sets
     * {@code waitingForKey=true}, requests a sync frame, and stamps {@code FLAG_DISCONTINUITY}
     * on the next KEY frame.
     */
    public static final class OutboundQueue {
        private final int maxVideoFrames;
        private final int maxVideoBytes;
        private final ArrayDeque<OutboundFrame> q = new ArrayDeque<>();
        private int queuedVideoFrames;
        private int queuedVideoBytes;
        private int queuedControlItems;
        private boolean waitingForKey;
        private boolean discontinuityPending;
        private long droppedFrames;
        private boolean closed;

        public OutboundQueue() {
            this(DEFAULT_MAX_VIDEO_FRAMES, DEFAULT_MAX_VIDEO_BYTES);
        }

        public OutboundQueue(int maxVideoFrames, int maxVideoBytes) {
            this.maxVideoFrames = Math.max(1, maxVideoFrames);
            this.maxVideoBytes = Math.max(1024, maxVideoBytes);
        }

        public synchronized boolean offerText(String json) {
            if (closed || json == null || queuedControlItems >= MAX_CONTROL_QUEUE_ITEMS) return false;
            q.addLast(new OutboundFrame(0x81, 0, null, json.getBytes(StandardCharsets.UTF_8), false));
            queuedControlItems++;
            notifyAll();
            return true;
        }

        public synchronized boolean offerWsPong(byte[] payload) {
            if (closed || queuedControlItems >= MAX_CONTROL_QUEUE_ITEMS) return false;
            byte[] copy = payload != null ? Arrays.copyOf(payload, payload.length) : new byte[0];
            q.addLast(new OutboundFrame(0x8A, 0, null, copy, false));
            queuedControlItems++;
            notifyAll();
            return true;
        }

        public synchronized boolean offerClose(int code, String reason) {
            if (closed) return false;
            q.addLast(new OutboundFrame(0x88, 0, null, encodeWsClosePayload(code, reason), true));
            queuedControlItems++;
            notifyAll();
            return true;
        }

        public synchronized OfferResult offerVideo(int type, int flags, int streamId,
                                                   long seq, long layoutEpoch, long encLatUs, long ptsUs,
                                                   byte[] src, int off, int len) {
            if (closed || src == null || len <= 0 || off < 0 || off > src.length - len) {
                return new OfferResult(false, false, false);
            }
            return offerVideoLocked(type, flags, streamId, seq, layoutEpoch, encLatUs, ptsUs,
                src, off, len, true);
        }

        /**
         * Zero-copy video frame enqueue for 1-to-N fan-out: stores the exact
         * {@code sharedImmutablePayload} reference without copying while allocating a fresh
         * per-session 24-byte binary header so {@link #FLAG_DISCONTINUITY} is stamped independently.
         */
        public synchronized OfferResult offerSharedVideo(int type, int flags, int streamId,
                                                         long seq, long layoutEpoch, long encLatUs, long ptsUs,
                                                         byte[] sharedImmutablePayload) {
            if (closed || sharedImmutablePayload == null || sharedImmutablePayload.length == 0) {
                return new OfferResult(false, false, false);
            }
            return offerVideoLocked(type, flags, streamId, seq, layoutEpoch, encLatUs, ptsUs,
                sharedImmutablePayload, 0, sharedImmutablePayload.length, false);
        }

        /**
         * Marks a newly joined session as waiting for its initial keyframe so leading DELTA frames
         * emitted before its fresh IDR are dropped cleanly without setting {@code discontinuityPending}
         * unless already set.
         */
        public synchronized void markWaitingForKey() {
            if (closed) return;
            waitingForKey = true;
        }

        private OfferResult offerVideoLocked(int type, int flags, int streamId,
                                             long seq, long layoutEpoch, long encLatUs, long ptsUs,
                                             byte[] src, int off, int len, boolean copyPayload) {
            if (type == TYPE_CONFIG) {
                byte[] hdr = encodeBinaryHeader(TYPE_CONFIG, flags, streamId, 0L, 0L, 0L, 0L);
                byte[] payload = copyPayload ? Arrays.copyOfRange(src, off, off + len) : src;
                q.addLast(new OutboundFrame(0x82, TYPE_CONFIG, hdr, payload, false));
                notifyAll();
                return new OfferResult(true, false, false);
            }

            int frameBytes = BIN_HDR_LEN + len;
            if (type == TYPE_DELTA) {
                if (waitingForKey) {
                    droppedFrames++;
                    return new OfferResult(false, true, false);
                }
                if (queuedVideoFrames >= maxVideoFrames || queuedVideoBytes + frameBytes > maxVideoBytes) {
                    purgeDeltasLocked();
                    waitingForKey = true;
                    discontinuityPending = true;
                    droppedFrames++;
                    return new OfferResult(false, true, true);
                }
                byte[] hdr = encodeBinaryHeader(TYPE_DELTA, flags, streamId, seq, layoutEpoch, encLatUs, ptsUs);
                byte[] payload = copyPayload ? Arrays.copyOfRange(src, off, off + len) : src;
                q.addLast(new OutboundFrame(0x82, TYPE_DELTA, hdr, payload, false));
                queuedVideoFrames++;
                queuedVideoBytes += frameBytes;
                notifyAll();
                return new OfferResult(true, false, false);
            }

            if (type == TYPE_KEY) {
                int effFlags = flags;
                if (discontinuityPending) {
                    effFlags |= FLAG_DISCONTINUITY;
                    discontinuityPending = false;
                }
                waitingForKey = false;
                if (queuedVideoFrames >= maxVideoFrames || queuedVideoBytes + frameBytes > maxVideoBytes) {
                    int purged = purgeDeltasLocked();
                    if (purged > 0) effFlags |= FLAG_DISCONTINUITY;
                    while ((queuedVideoFrames >= maxVideoFrames || queuedVideoBytes + frameBytes > maxVideoBytes)
                            && dropOldestVideoLocked()) {
                        effFlags |= FLAG_DISCONTINUITY;
                    }
                }
                byte[] hdr = encodeBinaryHeader(TYPE_KEY, effFlags, streamId, seq, layoutEpoch, encLatUs, ptsUs);
                byte[] payload = copyPayload ? Arrays.copyOfRange(src, off, off + len) : src;
                q.addLast(new OutboundFrame(0x82, TYPE_KEY, hdr, payload, false));
                queuedVideoFrames++;
                queuedVideoBytes += frameBytes;
                notifyAll();
                return new OfferResult(true, false, false);
            }
            return new OfferResult(false, false, false);
        }

        /** Called when socket write latency exceeds backpressure threshold (>100 ms). */
        public synchronized boolean onSlowWrite() {
            if (closed) return false;
            purgeDeltasLocked();
            boolean needSync = !waitingForKey;
            waitingForKey = true;
            discontinuityPending = true;
            return needSync;
        }

        public synchronized OutboundFrame poll() {
            OutboundFrame f = q.pollFirst();
            if (f != null) accountRemovedLocked(f);
            return f;
        }

        public synchronized OutboundFrame pollWait(long timeoutMs) throws InterruptedException {
            if (q.isEmpty() && !closed && timeoutMs > 0) {
                wait(timeoutMs);
            }
            OutboundFrame f = q.pollFirst();
            if (f != null) accountRemovedLocked(f);
            return f;
        }

        public synchronized void close() {
            closed = true;
            notifyAll();
        }

        public synchronized int size() { return q.size(); }
        public synchronized int queuedVideoFrames() { return queuedVideoFrames; }
        public synchronized int queuedVideoBytes() { return queuedVideoBytes; }
        public synchronized long droppedFrames() { return droppedFrames; }
        public synchronized boolean isWaitingForKey() { return waitingForKey; }
        public synchronized boolean isClosed() { return closed; }

        private int purgeDeltasLocked() {
            int dropped = 0;
            for (Iterator<OutboundFrame> it = q.iterator(); it.hasNext(); ) {
                OutboundFrame f = it.next();
                if (f.videoType == TYPE_DELTA) {
                    it.remove();
                    accountRemovedLocked(f);
                    droppedFrames++;
                    dropped++;
                }
            }
            return dropped;
        }

        private boolean dropOldestVideoLocked() {
            for (Iterator<OutboundFrame> it = q.iterator(); it.hasNext(); ) {
                OutboundFrame f = it.next();
                if (f.videoType == TYPE_DELTA || f.videoType == TYPE_KEY) {
                    it.remove();
                    accountRemovedLocked(f);
                    droppedFrames++;
                    return true;
                }
            }
            return false;
        }

        private void accountRemovedLocked(OutboundFrame f) {
            if (f.videoType == TYPE_DELTA || f.videoType == TYPE_KEY) {
                if (queuedVideoFrames > 0) queuedVideoFrames--;
                queuedVideoBytes = Math.max(0, queuedVideoBytes - f.totalPayloadLen());
            } else if (f.videoType == 0) {
                if (queuedControlItems > 0) queuedControlItems--;
            }
        }
    }
}
