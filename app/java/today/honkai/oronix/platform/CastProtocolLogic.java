package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.core.JsonStream;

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

    public static final String PROFILE_ATLAS_H264 = "atlas-h264";
    public static final String PROFILE_ATLAS_HEVC = "atlas-hevc";
    public static final String CODEC_H264 = "avc1.640033";
    public static final String CODEC_HEVC = "hvc1.1.6.L123.B0";

    public static final String CODEC_PREF_AUTO = "auto";
    public static final String CODEC_PREF_H264 = "h264";
    public static final String CODEC_PREF_HEVC = "hevc";

    public static final List<String> DEFAULT_FEATURES = Collections.unmodifiableList(
        Arrays.asList("ime", "clipboard", "resize", "multi-window"));

    public static final int DEFAULT_MAX_VIDEO_FRAMES = 8;
    public static final int DEFAULT_MAX_VIDEO_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CONTROL_QUEUE_ITEMS = 256;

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
            if (c == '\r' || c == '\n' || c == '\0') return true;
        }
        return false;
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

    public static String codecStringForProfile(String profile) {
        return PROFILE_ATLAS_HEVC.equals(profile) ? CODEC_HEVC : CODEC_H264;
    }

    public static boolean isHevcProfile(String profile) {
        return PROFILE_ATLAS_HEVC.equals(profile);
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
        List<String> feats = features != null ? features : DEFAULT_FEATURES;
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"t\":\"server_hello\",\"v\":").append(PROTOCOL_VERSION)
          .append(",\"profile\":");
        appendJsonString(sb, profile != null ? profile : PROFILE_ATLAS_H264);
        sb.append(",\"emitter\":\"oronix\",\"features\":[");
        for (int i = 0; i < feats.size(); i++) {
            if (i > 0) sb.append(',');
            appendJsonString(sb, feats.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String buildErrorJson(int code, String msg) {
        StringBuilder sb = new StringBuilder(64);
        sb.append("{\"t\":\"error\",\"code\":").append(code).append(",\"msg\":");
        appendJsonString(sb, msg != null ? msg : "");
        sb.append('}');
        return sb.toString();
    }

    public static String buildLayoutJson(CastAtlasLogic.AtlasLayout layout) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"t\":\"layout\",\"epoch\":").append(layout.epoch)
          .append(",\"gutter\":").append(layout.gutter)
          .append(",\"streams\":[{\"id\":").append(layout.streamId)
          .append(",\"codec\":");
        appendJsonString(sb, layout.codec);
        sb.append(",\"w\":").append(layout.canvasW)
          .append(",\"h\":").append(layout.canvasH)
          .append(",\"fps\":").append(layout.fps)
          .append("}],\"tiles\":[");
        for (int i = 0; i < layout.tiles.size(); i++) {
            if (i > 0) sb.append(',');
            CastAtlasLogic.Tile t = layout.tiles.get(i);
            sb.append("{\"winId\":").append(t.winId)
              .append(",\"streamId\":").append(t.streamId)
              .append(",\"x\":").append(t.x)
              .append(",\"y\":").append(t.y)
              .append(",\"w\":").append(t.w)
              .append(",\"h\":").append(t.h)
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
              .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String buildWinMetaJson(int winId, String title, Boolean imeActive) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"t\":\"win_meta\",\"winId\":").append(winId);
        if (title != null) {
            sb.append(",\"title\":");
            appendJsonString(sb, title);
        }
        if (imeActive != null) {
            sb.append(",\"imeActive\":").append(imeActive.booleanValue());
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

        public long t0;
        public long serverUs;
        public Stats stats;
    }

    /** Parses any Aquicast v1 JSON control message using {@link JsonStream}, ignoring unknown fields. */
    public static ControlMessage parseMessage(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            ControlMessage m = new ControlMessage();
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                switch (k) {
                    case "t":          m.t = nn(readStringOrNull(js)); break;
                    case "v":          m.v = (int) js.readLongOrSkip(); break;
                    case "auth":       m.auth = nn(readStringOrNull(js)); break;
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
                    case "w":          m.w = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "h":          m.h = (int) Math.round(js.readDoubleOrSkip()); break;
                    case "scale":      m.scale = js.readDoubleOrSkip(); break;
                    case "focused":    m.focused = js.readBooleanOrSkip(); m.hasFocused = true; break;
                    case "x":          m.x = js.readDoubleOrSkip(); m.hasPos = true; break;
                    case "y":          m.y = js.readDoubleOrSkip(); m.hasPos = true; break;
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
                    case "t0":         m.t0 = js.readLongOrSkip(); break;
                    case "serverUs":   m.serverUs = js.readLongOrSkip(); break;
                    case "stats":      m.stats = readStatsOrNull(js); break;
                    default:           js.skipValue(0); break;
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0 || m.t.isEmpty()) return null;
            return m;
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
            if (closed || src == null || len <= 0) return new OfferResult(false, false, false);

            if (type == TYPE_CONFIG) {
                byte[] hdr = encodeBinaryHeader(TYPE_CONFIG, flags, streamId, 0L, 0L, 0L, 0L);
                byte[] copy = Arrays.copyOfRange(src, off, off + len);
                q.addLast(new OutboundFrame(0x82, TYPE_CONFIG, hdr, copy, false));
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
                byte[] copy = Arrays.copyOfRange(src, off, off + len);
                q.addLast(new OutboundFrame(0x82, TYPE_DELTA, hdr, copy, false));
                queuedVideoFrames++;
                queuedVideoBytes += frameBytes;
                notifyAll();
                return new OfferResult(true, false, false);
            }

            if (type == TYPE_KEY) {
                int effFlags = flags;
                if (waitingForKey || discontinuityPending) {
                    effFlags |= FLAG_DISCONTINUITY;
                    waitingForKey = false;
                    discontinuityPending = false;
                }
                if (queuedVideoFrames >= maxVideoFrames || queuedVideoBytes + frameBytes > maxVideoBytes) {
                    int purged = purgeDeltasLocked();
                    if (purged > 0) effFlags |= FLAG_DISCONTINUITY;
                    while ((queuedVideoFrames >= maxVideoFrames || queuedVideoBytes + frameBytes > maxVideoBytes)
                            && dropOldestVideoLocked()) {
                        effFlags |= FLAG_DISCONTINUITY;
                    }
                }
                byte[] hdr = encodeBinaryHeader(TYPE_KEY, effFlags, streamId, seq, layoutEpoch, encLatUs, ptsUs);
                byte[] copy = Arrays.copyOfRange(src, off, off + len);
                q.addLast(new OutboundFrame(0x82, TYPE_KEY, hdr, copy, false));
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
