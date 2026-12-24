package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.core.JsonStream;

public final class CastProtocolLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format("%02x", v & 0xff));
        return sb.toString();
    }

    private static void testBinaryHeaders() {
        byte[] h1 = CastProtocolLogic.encodeBinaryHeader(1, 0, 1, 0L, 0L, 0L, 0L);
        checkEq("010000010000000000000000000000000000000000000000", toHex(h1), "vector config_h264_stream1");
        CastProtocolLogic.BinaryHeader d1 = CastProtocolLogic.decodeBinaryHeader(h1, 0, h1.length);
        check(d1 != null && d1.type == 1 && d1.flags == 0 && d1.streamId == 1 && d1.seq == 0L && d1.ptsUs == 0L, "decode h1");

        byte[] h2 = CastProtocolLogic.encodeBinaryHeader(2, 3, 1, 42L, 3L, 15800L, 1234567890123L);
        checkEq("020300010000002a0000000300003db80000011f71fb04cb", toHex(h2), "vector keyframe_discontinuity_inline_config");
        CastProtocolLogic.BinaryHeader d2 = CastProtocolLogic.decodeBinaryHeader(h2, 0, h2.length);
        check(d2 != null, "decode h2 non-null");
        checkEq(2, d2.type, "h2.type");
        checkEq(3, d2.flags, "h2.flags");
        checkEq(1, d2.streamId, "h2.streamId");
        checkEq(42L, d2.seq, "h2.seq");
        checkEq(3L, d2.layoutEpoch, "h2.layoutEpoch");
        checkEq(15800L, d2.encLatUs, "h2.encLatUs");
        checkEq(1234567890123L, d2.ptsUs, "h2.ptsUs");

        byte[] h3 = CastProtocolLogic.encodeBinaryHeader(3, 0, 258, 100000L, 9L, 19250L, 9007199254740991L);
        checkEq("03000102000186a00000000900004b32001fffffffffffff", toHex(h3), "vector delta_frame_high_pts_and_stream");

        /* Unsigned 32-bit high values & short buffer rejection */
        byte[] h4 = CastProtocolLogic.encodeBinaryHeader(3, 1, 65535, 0xffffffffL, 0x80000001L, 0xfffffffeL, Long.MAX_VALUE);
        CastProtocolLogic.BinaryHeader d4 = CastProtocolLogic.decodeBinaryHeader(h4, 0, h4.length);
        checkEq(65535, d4.streamId, "max u16 streamId");
        checkEq(0xffffffffL, d4.seq, "max u32 seq");
        checkEq(0x80000001L, d4.layoutEpoch, "high u32 epoch");
        checkEq(0xfffffffeL, d4.encLatUs, "high u32 encLatUs");
        checkEq(Long.MAX_VALUE, d4.ptsUs, "max signed ptsUs");
        check(CastProtocolLogic.decodeBinaryHeader(new byte[23], 0, 23) == null, "reject <24B header");
        check(CastProtocolLogic.decodeBinaryHeader(null, 0, 24) == null, "reject null header");
    }

    private static void testOriginChecks() {
        check(CastProtocolLogic.isAllowedCastWsOrigin(null, "127.0.0.1:18765", false), "null origin allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("", "127.0.0.1:18765", false), "blank origin allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:18765", "127.0.0.1:18765", false), "same loopback 18765");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:19999", "127.0.0.1:19999", false), "adb forward cross-port 127.0.0.1");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://localhost:19999", "localhost:19999", false), "adb forward cross-port localhost");
        check(CastProtocolLogic.isAllowedCastWsOrigin("https://localhost:19999", "localhost:19999", false), "https loopback allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("HTTP://LocalHost:18765", "LOCALHOST:18765", false), "case-insensitive host/scheme");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:18765", "127.0.0.1:19999", false), "port mismatch rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("null", "127.0.0.1:18765", false), "literal null rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("NULL", "127.0.0.1:18765", true), "uppercase NULL rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://evil.com", "127.0.0.1:18765", false), "evil origin rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("https://pad.tailnet.ts.net", "pad.tailnet.ts.net", false), "remote rejected when proxy off");
        check(CastProtocolLogic.isAllowedCastWsOrigin("https://pad.tailnet.ts.net", "pad.tailnet.ts.net", true), "remote https allowed when proxy on");
        check(CastProtocolLogic.isAllowedCastWsOrigin("https://pad.tailnet.ts.net:8443", "pad.tailnet.ts.net:8443", true), "remote https with port allowed");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://pad.tailnet.ts.net", "pad.tailnet.ts.net", true), "remote http rejected even when proxy on");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:018765", "127.0.0.1:018765", false), "leading-zero port rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:0", "127.0.0.1:0", false), "port 0 rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:70000", "127.0.0.1:70000", false), "port >65535 rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:18765/", "127.0.0.1:18765/", false), "trailing slash rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://user@127.0.0.1:18765", "user@127.0.0.1:18765", false), "userinfo rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://127.0.0.1:18765\r\nX: 1", "127.0.0.1:18765", false), "CRLF rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("ws://127.0.0.1:18765", "127.0.0.1:18765", false), "ws scheme rejected");

        /* 4-arg plain-HTTP LAN / USB tethering direct checks */
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", "192.168.31.55:18765", false, false), "lan http rejected when off");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", "192.168.31.55:18765", true, false), "lan http rejected with proxy-only");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", "192.168.31.55:18765", false, true), "lan http same-origin allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("HTTP://192.168.31.55:18765", "192.168.31.55:18765", false, true), "lan http uppercase scheme allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://10.42.0.1:18765", "10.42.0.1:18765", false, true), "lan http 10.x allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://172.16.0.2:18765", "172.16.0.2:18765", false, true), "lan http 172.16.x allowed");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://phone.local:18765", "PHONE.LOCAL:18765", false, true), "lan http hostname case-insensitive");
        check(CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55", "192.168.31.55", false, true), "lan http default port allowed");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://evil.com", "192.168.31.55:18765", false, true), "lan http cross-origin rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", "192.168.31.55:18766", false, true), "lan http port mismatch rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("null", "192.168.31.55:18765", false, true), "lan http literal null rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", "", false, true), "lan http empty host rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765", null, false, true), "lan http null host rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://user@192.168.31.55:18765", "user@192.168.31.55:18765", false, true), "lan http userinfo rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765/", "192.168.31.55:18765/", false, true), "lan http path rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:18765\r\nX: 1", "192.168.31.55:18765", false, true), "lan http CRLF rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:0", "192.168.31.55:0", false, true), "lan http port 0 rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("http://192.168.31.55:70000", "192.168.31.55:70000", false, true), "lan http port >65535 rejected");
        check(!CastProtocolLogic.isAllowedCastWsOrigin("https://192.168.31.55:18765", "192.168.31.55:18765", false, true), "lan https still needs allowRemoteProxy");
        check(CastProtocolLogic.isAllowedCastWsOrigin("https://192.168.31.55:18765", "192.168.31.55:18765", true, true), "https allowed when both flags on");
    }

    private static void testSelectBestLanIpv4() {
        checkEq(null, CastProtocolLogic.selectBestLanIpv4(null), "null candidates -> null");
        checkEq(null, CastProtocolLogic.selectBestLanIpv4(Collections.emptyList()), "empty candidates -> null");
        checkEq(null, CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            null, "", "127.0.0.1", "127.1.2.3", "169.254.1.2", "0.0.0.0", "0.1.2.3",
            "224.0.0.1", "255.255.255.255", "not-an-ip", "192.168.1.256", "192.168.01.5",
            "192.168.1", "192.168.1.1.1", "fe80::1", "192.168.1.5:18765", " 192.168.1.5"
        )), "only loopback/link-local/zero/invalid -> null");

        checkEq("192.168.31.55", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "127.0.0.1", "169.254.10.2", "100.64.1.2", "172.16.0.5", "10.0.0.8", "192.168.31.55"
        )), "192.168.* beats 10.*, 172.16-31.*, and CGNAT");

        checkEq("10.42.0.1", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "172.20.10.1", "100.64.1.2", "10.42.0.1"
        )), "10.* beats 172.16-31.* and other");

        checkEq("172.31.255.1", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "172.15.0.1", "172.32.0.1", "100.64.0.5", "172.31.255.1"
        )), "172.16-31.* beats 172.15.*, 172.32.*, and other");

        checkEq("172.16.0.1", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "172.15.255.255", "172.16.0.1"
        )), "172.16 lower bound recognized as RFC1918");

        checkEq("100.64.12.34", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "127.0.0.1", "169.254.0.1", "100.64.12.34"
        )), "falls back to other non-loopback non-link-local");

        checkEq("192.168.42.129", CastProtocolLogic.selectBestLanIpv4(Arrays.asList(
            "192.168.42.129", "192.168.1.50"
        )), "preserves first candidate on same priority tier");

        /* Interface-aware LAN IPv4 selection (rejects p2p0/rmnet/dummy; prefers wlan/eth > rndis/usb > tun) */
        checkEq("192.168.31.55", CastProtocolLogic.selectBestLanInterfaceIpv4(
            Arrays.asList("p2p0", "rmnet_data0", "wlan0"),
            Arrays.asList("192.168.94.138", "10.12.34.56", "192.168.31.55")
        ), "wlan0 beats p2p0 and rmnet even when p2p0 appears first");
        checkEq("192.168.42.129", CastProtocolLogic.selectBestLanInterfaceIpv4(
            Arrays.asList("p2p0", "tun0", "rndis0"),
            Arrays.asList("192.168.94.138", "100.64.1.2", "192.168.42.129")
        ), "rndis0 USB tether beats tun0 and p2p0");
        checkEq(null, CastProtocolLogic.selectBestLanInterfaceIpv4(
            Arrays.asList("p2p0", "rmnet_data0", "lo", "dummy0"),
            Arrays.asList("192.168.94.138", "10.0.0.5", "127.0.0.1", "192.168.1.1")
        ), "only excluded interfaces -> null");
        checkEq("100.64.1.2", CastProtocolLogic.selectBestLanInterfaceIpv4(
            Arrays.asList("p2p0", "tun0"),
            Arrays.asList("192.168.94.138", "100.64.1.2")
        ), "falls back to tun0 when no wlan/usb available");

        /* Peer address normalization, loopback detection, and Home banner severity */
        checkEq("", CastProtocolLogic.normalizePeerAddress(null), "null peer -> empty");
        checkEq("", CastProtocolLogic.normalizePeerAddress("  "), "blank peer -> empty");
        checkEq("127.0.0.1", CastProtocolLogic.normalizePeerAddress("/127.0.0.1"), "strip leading slash");
        checkEq("192.168.31.195", CastProtocolLogic.normalizePeerAddress("::ffff:192.168.31.195"), "strip ipv4-mapped ipv6");
        checkEq("::1", CastProtocolLogic.normalizePeerAddress("0:0:0:0:0:0:0:1"), "normalize expanded ipv6 loopback");
        checkEq("fe80::1", CastProtocolLogic.normalizePeerAddress("fe80::1%wlan0"), "strip ipv6 zone");

        check(CastProtocolLogic.isLoopbackAddress("127.0.0.1"), "127.0.0.1 loopback");
        check(CastProtocolLogic.isLoopbackAddress("127.255.0.1"), "127.255.0.1 loopback");
        check(CastProtocolLogic.isLoopbackAddress("::ffff:127.0.0.1"), "mapped 127.0.0.1 loopback");
        check(CastProtocolLogic.isLoopbackAddress("::1"), "::1 loopback");
        check(CastProtocolLogic.isLoopbackAddress("0:0:0:0:0:0:0:1"), "expanded ::1 loopback");
        check(CastProtocolLogic.isLoopbackAddress("localhost"), "localhost loopback");
        check(!CastProtocolLogic.isLoopbackAddress("192.168.31.195"), "LAN IP not loopback");
        check(!CastProtocolLogic.isLoopbackAddress("127.0.0.256"), "invalid 127 octet not loopback");
        check(!CastProtocolLogic.isLoopbackAddress("127.01.0.1"), "leading zero octet not loopback");
        check(!CastProtocolLogic.isLoopbackAddress(""), "empty not loopback");

        checkEq(CastProtocolLogic.BANNER_HIDDEN,
            CastProtocolLogic.classifyBannerState(false, true, true, "192.168.31.195"), "stopped -> hidden");
        checkEq(CastProtocolLogic.BANNER_LOOPBACK_LISTENING,
            CastProtocolLogic.classifyBannerState(true, false, false, ""), "local listening");
        checkEq(CastProtocolLogic.BANNER_LOOPBACK_CONNECTED,
            CastProtocolLogic.classifyBannerState(true, false, true, "127.0.0.1"), "local connected");
        checkEq(CastProtocolLogic.BANNER_LAN_LISTENING,
            CastProtocolLogic.classifyBannerState(true, true, false, ""), "lan listening -> amber warn");
        checkEq(CastProtocolLogic.BANNER_REMOTE_CONNECTED,
            CastProtocolLogic.classifyBannerState(true, true, true, "192.168.31.195"), "lan remote connected -> warn");
        checkEq(CastProtocolLogic.BANNER_REMOTE_CONNECTED,
            CastProtocolLogic.classifyBannerState(true, true, true, "127.0.0.1"), "lan active even with local peer -> warn");
        checkEq(CastProtocolLogic.BANNER_REMOTE_CONNECTED,
            CastProtocolLogic.classifyBannerState(true, false, true, "100.64.1.9"), "proxy remote peer -> warn");
    }

    private static void testAuthWsAndProfileNegotiation() {
        check(CastProtocolLogic.constantTimeEquals("0123456789abcdef0123456789abcdef", "0123456789abcdef0123456789abcdef"), "ct eq match");
        check(!CastProtocolLogic.constantTimeEquals("0123456789abcdef0123456789abcdef", "0123456789abcdef0123456789abcdee"), "ct eq diff last");
        check(!CastProtocolLogic.constantTimeEquals("short", "longer"), "ct eq diff len");
        check(!CastProtocolLogic.constantTimeEquals(null, "abc"), "ct eq null");

        /* RFC 6455 §1.3 official test vector */
        checkEq("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            CastProtocolLogic.computeWsAccept("dGhlIHNhbXBsZSBub25jZQ=="), "RFC 6455 Sec-WebSocket-Accept");

        checkEq(2, CastProtocolLogic.encodeWsFrameHeader(0x82, 125).length, "ws hdr <126");
        byte[] h126 = CastProtocolLogic.encodeWsFrameHeader(0x82, 300);
        checkEq(4, h126.length, "ws hdr 126");
        checkEq(126, h126[1] & 0xff, "ws hdr 126 marker");
        byte[] hBig = CastProtocolLogic.encodeWsFrameHeader(0x82, 70000);
        checkEq(10, hBig.length, "ws hdr 127");
        checkEq(127, hBig[1] & 0xff, "ws hdr 127 marker");

        byte[] closePayload = CastProtocolLogic.encodeWsClosePayload(4003, "superseded");
        checkEq(4003, ((closePayload[0] & 0xff) << 8) | (closePayload[1] & 0xff), "ws close code 4003");

        /* Profile negotiation */
        List<String> both = Arrays.asList("atlas-hevc", "atlas-h264");
        checkEq("atlas-hevc", CastProtocolLogic.negotiateProfile(both, true), "auto prefers client order hevc");
        checkEq("atlas-h264", CastProtocolLogic.negotiateProfile(both, false), "auto falls back h264 when no hw hevc");
        checkEq("atlas-h264", CastProtocolLogic.negotiateProfile(both, true, CastProtocolLogic.CODEC_PREF_H264), "h264 pref forces h264");
        checkEq("atlas-hevc", CastProtocolLogic.negotiateProfile(Arrays.asList("atlas-h264", "atlas-hevc"), true, CastProtocolLogic.CODEC_PREF_HEVC), "hevc pref picks hevc");
        checkEq("atlas-h264", CastProtocolLogic.negotiateProfile(Collections.singletonList("atlas-h264"), true, CastProtocolLogic.CODEC_PREF_HEVC), "hevc pref falls back h264 if client h264 only");
        check(CastProtocolLogic.negotiateProfile(Collections.singletonList("per-window-av1"), true) == null, "unsupported profile -> null");
        checkEq("avc1.640033", CastProtocolLogic.codecStringForProfile("atlas-h264"), "h264 rfc6381");
        checkEq("hvc1.1.6.L123.B0", CastProtocolLogic.codecStringForProfile("atlas-hevc"), "hevc rfc6381");
    }

    private static void testControlMessages() {
        /* 1. client_hello */
        CastProtocolLogic.ControlMessage m = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"0123456789abcdef0123456789abcdef\",\"profiles\":[\"atlas-hevc\",\"atlas-h264\"],\"maxStreams\":4,\"maxTexSize\":4096,\"maxFps\":60,\"unknownFuture\":{\"a\":[1,2]}}");
        check(m != null && "client_hello".equals(m.t) && m.v == 1, "parse client_hello");
        checkEq("0123456789abcdef0123456789abcdef", m.auth, "client_hello.auth");
        checkEq(Arrays.asList("atlas-hevc", "atlas-h264"), m.profiles, "client_hello.profiles");
        checkEq(4, m.maxStreams, "client_hello.maxStreams");

        /* 2. server_hello */
        String sh = CastProtocolLogic.buildServerHelloJson("atlas-h264", CastProtocolLogic.DEFAULT_FEATURES);
        CastProtocolLogic.ControlMessage shParsed = CastProtocolLogic.parseMessage(sh);
        check(shParsed != null && "server_hello".equals(shParsed.t) && "oronix".equals(shParsed.emitter), "roundtrip server_hello");
        checkEq("atlas-h264", shParsed.profile, "server_hello.profile");
        checkEq(4, shParsed.features.size(), "server_hello.features");

        /* 3. error */
        String err = CastProtocolLogic.buildErrorJson(4001, "invalid_auth");
        CastProtocolLogic.ControlMessage errParsed = CastProtocolLogic.parseMessage(err);
        check(errParsed != null && "error".equals(errParsed.t) && errParsed.code == 4001 && "invalid_auth".equals(errParsed.msg), "roundtrip error");

        /* 4. layout */
        CastAtlasLogic.AtlasLayout lay = CastAtlasLogic.pack(1,
            Collections.singletonList(new CastAtlasLogic.WindowSpec(1, "foot \"hi\"", "foot", 0, true, false)),
            null, "avc1.640033", 60, false);
        String layJson = CastProtocolLogic.buildLayoutJson(lay);
        check(layJson.contains("\"t\":\"layout\"") && layJson.contains("\"epoch\":1") && layJson.contains("\"gutter\":64"), "layout fields");
        check(layJson.contains("\"title\":\"foot \\\"hi\\\"\""), "layout escapes quotes");
        CastProtocolLogic.ControlMessage layParsed = CastProtocolLogic.parseMessage(layJson);
        check(layParsed != null && "layout".equals(layParsed.t) && layParsed.epoch == 1 && layParsed.gutter == 64, "parse layout");

        /* 5. win_meta */
        String wm = CastProtocolLogic.buildWinMetaJson(7, "nvim", Boolean.TRUE);
        CastProtocolLogic.ControlMessage wmParsed = CastProtocolLogic.parseMessage(wm);
        check(wmParsed != null && "win_meta".equals(wmParsed.t) && wmParsed.winId == 7 && "nvim".equals(wmParsed.title) && Boolean.TRUE.equals(wmParsed.imeActive), "roundtrip win_meta");
        String wmTitleOnly = CastProtocolLogic.buildWinMetaJson(7, "bash", null);
        check(!wmTitleOnly.contains("imeActive"), "win_meta omits null imeActive");

        /* 6. win_ctrl */
        CastProtocolLogic.ControlMessage wc = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":2,\"op\":\"resize\",\"w\":1200,\"h\":800,\"scale\":1.5}");
        check(wc != null && "win_ctrl".equals(wc.t) && wc.winId == 2 && "resize".equals(wc.op) && wc.w == 1200 && wc.h == 800 && Math.abs(wc.scale - 1.5) < 1e-6, "parse win_ctrl resize");

        /* 7. keyframe_req */
        CastProtocolLogic.ControlMessage kf = CastProtocolLogic.parseMessage(
            "{\"t\":\"keyframe_req\",\"streamId\":1,\"reason\":\"stall\"}");
        check(kf != null && "keyframe_req".equals(kf.t) && kf.streamId == 1 && "stall".equals(kf.reason), "parse keyframe_req");

        /* 8. pointer */
        CastProtocolLogic.ControlMessage ptr = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"down\",\"x\":320.5,\"y\":140.0,\"btn\":272,\"src\":\"mouse\",\"ts\":12345}");
        check(ptr != null && "pointer".equals(ptr.t) && "down".equals(ptr.op) && ptr.btn == 272 && Math.abs(ptr.x - 320.5) < 1e-6, "parse pointer");

        /* 9. wheel */
        CastProtocolLogic.ControlMessage wh = CastProtocolLogic.parseMessage(
            "{\"t\":\"wheel\",\"winId\":1,\"x\":320.0,\"y\":140.0,\"dx\":0.0,\"dy\":15.0,\"discrete\":true,\"ts\":12345}");
        check(wh != null && "wheel".equals(wh.t) && wh.discrete && Math.abs(wh.dy - 15.0) < 1e-6, "parse wheel");

        /* 10. key (explicit + omitted mods/locked default -1) */
        CastProtocolLogic.ControlMessage k1 = CastProtocolLogic.parseMessage(
            "{\"t\":\"key\",\"winId\":1,\"code\":30,\"down\":true,\"mods\":4,\"locked\":2,\"ts\":12345}");
        check(k1 != null && "key".equals(k1.t) && k1.code == 30 && k1.down && k1.mods == 4 && k1.locked == 2, "parse key explicit");
        CastProtocolLogic.ControlMessage k2 = CastProtocolLogic.parseMessage(
            "{\"t\":\"key\",\"winId\":1,\"code\":28,\"down\":false}");
        check(k2 != null && k2.mods == -1 && k2.locked == -1, "key omitted mods/locked default -1");

        /* 11. ime */
        CastProtocolLogic.ControlMessage ime = CastProtocolLogic.parseMessage(
            "{\"t\":\"ime\",\"winId\":1,\"commit\":\"你好\",\"preedit\":\"ni\",\"cursor\":2,\"delBefore\":1,\"delAfter\":0}");
        check(ime != null && "ime".equals(ime.t) && "你好".equals(ime.commit) && "ni".equals(ime.preedit) && ime.cursor == 2 && ime.delBefore == 1, "parse ime UTF-8");

        /* 12. clipboard */
        String clipJson = CastProtocolLogic.buildClipboardJson("line1\n\"quoted\"\\中文", 9);
        CastProtocolLogic.ControlMessage clip = CastProtocolLogic.parseMessage(clipJson);
        check(clip != null && "clipboard".equals(clip.t) && "line1\n\"quoted\"\\中文".equals(clip.text) && clip.seq == 9L, "roundtrip clipboard");

        /* 13 & 14. ping / pong */
        String pingJson = CastProtocolLogic.buildPingJson(1710000000123L);
        CastProtocolLogic.ControlMessage ping = CastProtocolLogic.parseMessage(pingJson);
        check(ping != null && "ping".equals(ping.t) && ping.t0 == 1710000000123L, "roundtrip ping");

        String pongWithStats = CastProtocolLogic.buildPongJson(1710000000123L, 987654321L,
            new CastProtocolLogic.Stats(420, 419, 1, 15800));
        CastProtocolLogic.ControlMessage pong = CastProtocolLogic.parseMessage(pongWithStats);
        check(pong != null && "pong".equals(pong.t) && pong.t0 == 1710000000123L && pong.serverUs == 987654321L, "roundtrip pong");
        check(pong.stats != null && pong.stats.submitted == 420 && pong.stats.dropped == 1 && pong.stats.encLatUs == 15800, "roundtrip pong.stats");
        String pongNoStats = CastProtocolLogic.buildPongJson(123L, 456L, null);
        check(!pongNoStats.contains("stats"), "pong omits null stats");

        /* Malformed JSON rejected */
        check(CastProtocolLogic.parseMessage("not json") == null, "reject non-json");
        check(CastProtocolLogic.parseMessage("{\"v\":1}") == null, "reject missing t");
        check(CastProtocolLogic.parseMessage("{\"t\":\"ping\",\"t0\":1} trailing") == null, "reject trailing garbage");
    }

    private static void testV11ExtensionsAndLauncherPolicy() {
        /* DEFAULT_FEATURES preserved untouched; buildFeatures appends v1.1 capabilities */
        checkEq(Arrays.asList("ime", "clipboard", "resize", "multi-window"),
            CastProtocolLogic.DEFAULT_FEATURES, "DEFAULT_FEATURES unchanged");
        checkEq(Arrays.asList("ime", "clipboard", "resize", "multi-window", "viewport", "active-set",
                "pointer-lock", "file-drop", "image-clipboard", "fanout", "workspaces"),
            CastProtocolLogic.buildFeatures(false), "buildFeatures(false)");
        checkEq(Arrays.asList("ime", "clipboard", "resize", "multi-window", "viewport", "active-set",
                "pointer-lock", "file-drop", "image-clipboard", "fanout", "workspaces", "launcher"),
            CastProtocolLogic.buildFeatures(true), "buildFeatures(true)");

        /* Launcher LAN gating */
        check(CastProtocolLogic.isLauncherAllowedForSession(false, "127.0.0.1", false), "loopback mode allows launcher");
        check(CastProtocolLogic.isLauncherAllowedForSession(false, "192.168.1.50", false), "non-lanHttp allows launcher");
        check(CastProtocolLogic.isLauncherAllowedForSession(true, "127.0.0.1", false), "lanHttp + loopback peer allowed");
        check(CastProtocolLogic.isLauncherAllowedForSession(true, "::1", false), "lanHttp + ::1 peer allowed");
        check(CastProtocolLogic.isLauncherAllowedForSession(true, "::ffff:127.0.0.1", false), "lanHttp + mapped loopback allowed");
        check(!CastProtocolLogic.isLauncherAllowedForSession(true, "192.168.1.50", false), "lanHttp + LAN peer blocked by default");
        check(!CastProtocolLogic.isLauncherAllowedForSession(true, "", false), "lanHttp + empty peer blocked");
        check(CastProtocolLogic.isLauncherAllowedForSession(true, "192.168.1.50", true), "lanHttp + LAN peer allowed when opted in");

        /* Launcher ID validation */
        check(!CastProtocolLogic.isValidLauncherId(null), "null launcher id rejected");
        check(!CastProtocolLogic.isValidLauncherId(""), "empty launcher id rejected");
        check(CastProtocolLogic.isValidLauncherId("inst-01"), "simple launcher id accepted");
        check(CastProtocolLogic.isValidLauncherId("org.gnome.Terminal.desktop"), "desktop appKey accepted");
        check(CastProtocolLogic.isValidLauncherId("默认实例"), "UTF-8 launcher id accepted");
        StringBuilder max256 = new StringBuilder(256);
        for (int i = 0; i < 256; i++) max256.append('a');
        check(CastProtocolLogic.isValidLauncherId(max256.toString()), "256-char id accepted");
        check(!CastProtocolLogic.isValidLauncherId(max256.toString() + "x"), "257-char id rejected");
        check(!CastProtocolLogic.isValidLauncherId("bad\nid"), "newline control char rejected");
        check(!CastProtocolLogic.isValidLauncherId("bad\rid"), "CR control char rejected");
        check(!CastProtocolLogic.isValidLauncherId("bad\tid"), "tab control char rejected");
        check(!CastProtocolLogic.isValidLauncherId("bad\0id"), "NUL control char rejected");
        check(!CastProtocolLogic.isValidLauncherId("bad\u007fid"), "DEL control char rejected");

        /* Launch rate-limit */
        check(CastProtocolLogic.canLaunchNow(0L, 100L), "first launch (last=0) allowed");
        check(CastProtocolLogic.canLaunchNow(-1L, 100L), "negative last allowed");
        check(!CastProtocolLogic.canLaunchNow(1000L, 1000L), "0ms elapsed blocked");
        check(!CastProtocolLogic.canLaunchNow(1000L, 1999L), "999ms elapsed blocked");
        check(CastProtocolLogic.canLaunchNow(1000L, 2000L), "1000ms elapsed allowed");
        check(CastProtocolLogic.canLaunchNow(1000L, 5000L), "4000ms elapsed allowed");
        check(CastProtocolLogic.canLaunchNow(5000L, 1000L), "clock rollback allowed");

        /* app_list_req 500ms throttle */
        check(CastProtocolLogic.canFetchAppListNow(0L, 100L), "first app_list_req allowed");
        check(!CastProtocolLogic.canFetchAppListNow(1000L, 1000L), "0ms elapsed app_list_req blocked");
        check(!CastProtocolLogic.canFetchAppListNow(1000L, 1499L), "499ms elapsed app_list_req blocked");
        check(CastProtocolLogic.canFetchAppListNow(1000L, 1500L), "500ms elapsed app_list_req allowed");
        check(CastProtocolLogic.canFetchAppListNow(5000L, 1000L), "clock rollback app_list_req allowed");

        /* client_hello optional viewport hints */
        CastProtocolLogic.ControlMessage hDef = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"profiles\":[\"atlas-h264\"]}");
        check(hDef != null && hDef.vw == 0 && hDef.vh == 0 && hDef.dpr == 0.0 && hDef.cols == 1 && hDef.visible.isEmpty(),
            "client_hello defaults vw/vh/dpr/cols/visible");
        CastProtocolLogic.ControlMessage hVp = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"profiles\":[\"atlas-hevc\"],\"vw\":1440,\"vh\":900,\"dpr\":2.0}");
        check(hVp != null && hVp.vw == 1440 && hVp.vh == 900 && Math.abs(hVp.dpr - 2.0) < 1e-9,
            "client_hello parses vw/vh/dpr");

        /* viewport control message */
        CastProtocolLogic.ControlMessage vp1 = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"dpr\":2,\"cols\":2,\"visible\":[3,1,3,0,-5,\"bad\",2]}");
        check(vp1 != null && "viewport".equals(vp1.t), "parse viewport type");
        checkEq(1440, vp1.w, "viewport.w");
        checkEq(900, vp1.h, "viewport.h");
        check(Math.abs(vp1.dpr - 2.0) < 1e-9, "viewport.dpr");
        checkEq(2, vp1.cols, "viewport.cols=2");
        checkEq(Arrays.asList(3, 1, 2), vp1.visible, "viewport.visible deduped positive ints");

        /* cols clamping and visible MAX_VISIBLE_IDS cap */
        CastProtocolLogic.ControlMessage vpClampHi = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"cols\":5,\"visible\":[1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20]}");
        check(vpClampHi != null && vpClampHi.cols == 2, "viewport.cols >2 clamped to 2");
        checkEq(CastProtocolLogic.MAX_VISIBLE_IDS, vpClampHi.visible.size(), "viewport.visible capped at 16");
        checkEq(Integer.valueOf(16), vpClampHi.visible.get(15), "viewport.visible retains first 16");
        CastProtocolLogic.ControlMessage vpClampZero = CastProtocolLogic.parseMessage("{\"t\":\"viewport\",\"cols\":0}");
        check(vpClampZero != null && vpClampZero.cols == 1, "viewport.cols=0 defaults to 1");
        CastProtocolLogic.ControlMessage vpClampNeg = CastProtocolLogic.parseMessage("{\"t\":\"viewport\",\"cols\":-3}");
        check(vpClampNeg != null && vpClampNeg.cols == 1, "viewport.cols<0 defaults to 1");

        /* app_list_req & app_launch */
        CastProtocolLogic.ControlMessage req = CastProtocolLogic.parseMessage("{\"t\":\"app_list_req\"}");
        check(req != null && "app_list_req".equals(req.t), "parse app_list_req");
        CastProtocolLogic.ControlMessage launch = CastProtocolLogic.parseMessage(
            "{\"t\":\"app_launch\",\"instId\":\"dev-1\",\"appKey\":\"foot.desktop\"}");
        check(launch != null && "app_launch".equals(launch.t)
            && "dev-1".equals(launch.instId) && "foot.desktop".equals(launch.appKey), "parse app_launch");

        /* buildAppListJson (enabled, always emits reason key, escaping, 200 cap) */
        List<CastProtocolLogic.AppLauncherItem> items = new ArrayList<>();
        items.add(new CastProtocolLogic.AppLauncherItem("i1", "Dev \"Main\"", "foot.desktop", "Foot 终端"));
        String appListOk = CastProtocolLogic.buildAppListJson(true, null, items);
        check(appListOk.contains("\"t\":\"app_list\"") && appListOk.contains("\"enabled\":true"), "app_list header");
        check(appListOk.contains("\"reason\":\"\""), "app_list always emits empty reason for null");
        check(appListOk.contains("\"instName\":\"Dev \\\"Main\\\"\"") && appListOk.contains("\"name\":\"Foot 终端\""),
            "app_list escapes item fields");
        check(CastProtocolLogic.parseMessage(appListOk) != null, "app_list parses cleanly as valid JSON");

        String appListDisabled = CastProtocolLogic.buildAppListJson(false, "lan_disabled", Collections.emptyList());
        check(appListDisabled.contains("\"enabled\":false") && appListDisabled.contains("\"reason\":\"lan_disabled\"")
            && appListDisabled.contains("\"apps\":[]"), "app_list disabled with reason");

        List<CastProtocolLogic.AppLauncherItem> many = new ArrayList<>();
        for (int i = 0; i < 230; i++) {
            many.add(new CastProtocolLogic.AppLauncherItem("i", "Inst", "app-" + i, "App " + i));
        }
        String appListCapped = CastProtocolLogic.buildAppListJson(true, "", many);
        check(appListCapped.contains("\"reason\":\"\""), "app_list always emits empty reason for empty string");
        check(appListCapped.contains("\"app-199\"") && !appListCapped.contains("\"app-200\""),
            "app_list capped at MAX_LAUNCHER_APPS=200");

        /* buildAppLaunchAckJson */
        String ackJson = CastProtocolLogic.buildAppLaunchAckJson("dev-1", "foot.desktop", true, "started");
        CastProtocolLogic.ControlMessage ackParsed = CastProtocolLogic.parseMessage(ackJson);
        check(ackParsed != null && "app_launch_ack".equals(ackParsed.t)
            && "dev-1".equals(ackParsed.instId) && "foot.desktop".equals(ackParsed.appKey)
            && "started".equals(ackParsed.msg) && ackJson.contains("\"ok\":true"), "roundtrip app_launch_ack");

        /* buildLayoutJson: empty tiles -> streams: [], culled tiles -> streamId:0 + zeroed atlas rect */
        CastAtlasLogic.AtlasLayout emptyLay = CastAtlasLogic.pack(
            1, Collections.emptyList(), null, CastProtocolLogic.CODEC_H264, 60, false);
        String emptyJson = CastProtocolLogic.buildLayoutJson(emptyLay);
        check(emptyJson.contains("\"streams\":[]") && emptyJson.contains("\"tiles\":[]"),
            "empty layout emits empty streams array");
        check(CastProtocolLogic.parseMessage(emptyJson) != null, "empty layout valid JSON");

        List<CastAtlasLogic.Tile> mixed = Arrays.asList(
            new CastAtlasLogic.Tile(1, 1, 0, 0, 1152, 1504, 688, 898, 201, "win1", "app1", 0, true, false),
            new CastAtlasLogic.Tile(2, 0, 99, 88, 77, 66, 688, 898, 201, "win2", "app2", 0, false, false)
        );
        CastAtlasLogic.AtlasLayout mixedLay = new CastAtlasLogic.AtlasLayout(
            3, 64, 1, CastProtocolLogic.CODEC_H264, 2416, 1504, 60, mixed);
        String mixedJson = CastProtocolLogic.buildLayoutJson(mixedLay);
        check(mixedJson.contains("\"streams\":[{\"id\":1,"), "mixed layout emits active stream");
        check(mixedJson.contains("{\"winId\":2,\"streamId\":0,\"x\":0,\"y\":0,\"w\":0,\"h\":0,\"lw\":688,\"lh\":898,"),
            "culled tile zeroes x/y/w/h while keeping lw/lh/scale");
        check(CastProtocolLogic.parseMessage(mixedJson) != null, "mixed layout valid JSON");

        CastAtlasLogic.AtlasLayout allCulledLay = new CastAtlasLogic.AtlasLayout(
            4, 64, 1, CastProtocolLogic.CODEC_H264, 2416, 1504, 60,
            Collections.singletonList(mixed.get(1)));
        String allCulledJson = CastProtocolLogic.buildLayoutJson(allCulledLay);
        check(allCulledJson.contains("\"streams\":[]"), "all-culled layout emits empty streams");
    }

    private static void testPointerLockWireProtocol() {
        /* 1. server_hello includes pointer-lock feature via buildFeatures */
        String shBase = CastProtocolLogic.buildServerHelloJson("atlas-h264", CastProtocolLogic.buildFeatures(false));
        CastProtocolLogic.ControlMessage shBaseParsed = CastProtocolLogic.parseMessage(shBase);
        check(shBaseParsed != null && shBaseParsed.features.contains("pointer-lock")
            && !shBaseParsed.features.contains("launcher"), "server_hello base features contain pointer-lock");

        String shLaunch = CastProtocolLogic.buildServerHelloJson("atlas-hevc", CastProtocolLogic.buildFeatures(true));
        CastProtocolLogic.ControlMessage shLaunchParsed = CastProtocolLogic.parseMessage(shLaunch);
        check(shLaunchParsed != null && shLaunchParsed.features.contains("pointer-lock")
            && shLaunchParsed.features.contains("launcher"), "server_hello launcher features contain pointer-lock");

        /* 2. buildLayoutJson emits ptrLocked right after imeActive for visible & culled tiles */
        List<CastAtlasLogic.Tile> ptrTiles = Arrays.asList(
            new CastAtlasLogic.Tile(1, 1, 0, 0, 1248, 1440, 1248, 1440, 120, "fps", "game", 0, true, false, true),
            new CastAtlasLogic.Tile(2, 0, 0, 0, 0, 0, 1248, 1440, 120, "term", "foot", 0, false, true, false)
        );
        CastAtlasLogic.AtlasLayout ptrLay = new CastAtlasLogic.AtlasLayout(
            2, 64, 1, CastProtocolLogic.CODEC_H264, 2560, 1440, 60, ptrTiles);
        String ptrLayJson = CastProtocolLogic.buildLayoutJson(ptrLay);
        check(ptrLayJson.contains("\"imeActive\":false,\"ptrLocked\":true,\"claimed\":false,\"ws\":1}"),
            "layout emits ptrLocked:true, claimed:false, ws:1 after imeActive");
        check(ptrLayJson.contains("\"imeActive\":true,\"ptrLocked\":false,\"claimed\":false,\"ws\":1}"),
            "layout emits ptrLocked:false, claimed:false, ws:1 after imeActive");
        check(CastProtocolLogic.parseMessage(ptrLayJson) != null, "layout with ptrLocked parses cleanly");

        /* 3. buildWinMetaJson 3-arg and 4-arg overloads */
        String wm3 = CastProtocolLogic.buildWinMetaJson(5, "vim", Boolean.FALSE);
        check(!wm3.contains("ptrLocked"), "3-arg buildWinMetaJson omits ptrLocked");

        String wmPtrTrue = CastProtocolLogic.buildWinMetaJson(5, null, null, Boolean.TRUE);
        checkEq("{\"t\":\"win_meta\",\"winId\":5,\"ptrLocked\":true}", wmPtrTrue, "4-arg win_meta ptrLocked=true only");
        CastProtocolLogic.ControlMessage wmPtrTrueParsed = CastProtocolLogic.parseMessage(wmPtrTrue);
        check(wmPtrTrueParsed != null && "win_meta".equals(wmPtrTrueParsed.t) && wmPtrTrueParsed.winId == 5
            && wmPtrTrueParsed.title == null && wmPtrTrueParsed.imeActive == null
            && Boolean.TRUE.equals(wmPtrTrueParsed.ptrLocked), "roundtrip win_meta ptrLocked=true");

        String wmPtrFalse = CastProtocolLogic.buildWinMetaJson(5, null, null, Boolean.FALSE);
        checkEq("{\"t\":\"win_meta\",\"winId\":5,\"ptrLocked\":false}", wmPtrFalse, "4-arg win_meta ptrLocked=false only");
        CastProtocolLogic.ControlMessage wmPtrFalseParsed = CastProtocolLogic.parseMessage(wmPtrFalse);
        check(wmPtrFalseParsed != null && Boolean.FALSE.equals(wmPtrFalseParsed.ptrLocked),
            "roundtrip win_meta ptrLocked=false");

        String wmAll = CastProtocolLogic.buildWinMetaJson(6, "fps", Boolean.TRUE, Boolean.TRUE);
        CastProtocolLogic.ControlMessage wmAllParsed = CastProtocolLogic.parseMessage(wmAll);
        check(wmAllParsed != null && wmAllParsed.winId == 6 && "fps".equals(wmAllParsed.title)
            && Boolean.TRUE.equals(wmAllParsed.imeActive) && Boolean.TRUE.equals(wmAllParsed.ptrLocked),
            "roundtrip win_meta title + imeActive + ptrLocked");

        String wmPtrNull = CastProtocolLogic.buildWinMetaJson(6, "fps", null, null);
        check(!wmPtrNull.contains("ptrLocked") && !wmPtrNull.contains("imeActive"),
            "4-arg win_meta omits null imeActive and ptrLocked");

        /* 4. parseMessage: win_ctrl ptr_lock true/false/null/omitted */
        CastProtocolLogic.ControlMessage plOn = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":1,\"op\":\"ptr_lock\",\"ptrLocked\":true}");
        check(plOn != null && "win_ctrl".equals(plOn.t) && plOn.winId == 1
            && "ptr_lock".equals(plOn.op) && Boolean.TRUE.equals(plOn.ptrLocked),
            "parse win_ctrl ptr_lock true");

        CastProtocolLogic.ControlMessage plOff = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":1,\"op\":\"ptr_lock\",\"ptrLocked\":false}");
        check(plOff != null && "win_ctrl".equals(plOff.t) && plOff.winId == 1
            && "ptr_lock".equals(plOff.op) && Boolean.FALSE.equals(plOff.ptrLocked),
            "parse win_ctrl ptr_lock false");

        CastProtocolLogic.ControlMessage plNull = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":1,\"op\":\"ptr_lock\",\"ptrLocked\":null}");
        check(plNull != null && "ptr_lock".equals(plNull.op) && plNull.ptrLocked == null,
            "parse win_ctrl ptr_lock null -> ptrLocked null");

        CastProtocolLogic.ControlMessage plOmit = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":1,\"op\":\"ptr_lock\"}");
        check(plOmit != null && "ptr_lock".equals(plOmit.op) && plOmit.ptrLocked == null,
            "parse win_ctrl ptr_lock omitted -> ptrLocked null");

        /* 5. parseMessage: pointer down/up without x,y (hasPos == false) vs with x,y, and rel */
        CastProtocolLogic.ControlMessage pdNoPos = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"down\",\"btn\":272,\"src\":\"mouse\",\"ts\":123}");
        check(pdNoPos != null && "pointer".equals(pdNoPos.t) && pdNoPos.winId == 1 && "down".equals(pdNoPos.op)
            && pdNoPos.btn == 272 && "mouse".equals(pdNoPos.src) && pdNoPos.ts == 123L && !pdNoPos.hasPos,
            "parse pointer down without x,y -> hasPos=false");

        CastProtocolLogic.ControlMessage puNoPos = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"up\",\"btn\":272,\"src\":\"mouse\",\"ts\":124}");
        check(puNoPos != null && "pointer".equals(puNoPos.t) && puNoPos.winId == 1 && "up".equals(puNoPos.op)
            && puNoPos.btn == 272 && "mouse".equals(puNoPos.src) && puNoPos.ts == 124L && !puNoPos.hasPos,
            "parse pointer up without x,y -> hasPos=false");

        CastProtocolLogic.ControlMessage pdWithPos = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"down\",\"x\":50.5,\"y\":80.25,\"btn\":272,\"src\":\"mouse\",\"ts\":123}");
        check(pdWithPos != null && pdWithPos.hasPos && Math.abs(pdWithPos.x - 50.5) < 1e-6
            && Math.abs(pdWithPos.y - 80.25) < 1e-6, "parse pointer down with x,y -> hasPos=true");

        CastProtocolLogic.ControlMessage pdNullPos = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"down\",\"x\":null,\"y\":null,\"btn\":272,\"src\":\"mouse\",\"ts\":123}");
        check(pdNullPos != null && !pdNullPos.hasPos, "parse pointer down with null x,y -> hasPos=false");

        CastProtocolLogic.ControlMessage pdPartialPos = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"down\",\"x\":10.0,\"btn\":272,\"src\":\"mouse\",\"ts\":123}");
        check(pdPartialPos != null && !pdPartialPos.hasPos, "parse pointer down with x only -> hasPos=false");

        CastProtocolLogic.ControlMessage pRel = CastProtocolLogic.parseMessage(
            "{\"t\":\"pointer\",\"winId\":1,\"op\":\"rel\",\"dx\":12.5,\"dy\":-3.5,\"src\":\"mouse\",\"ts\":125}");
        check(pRel != null && "pointer".equals(pRel.t) && pRel.winId == 1 && "rel".equals(pRel.op)
            && !pRel.hasPos && Math.abs(pRel.dx - 12.5) < 1e-9 && Math.abs(pRel.dy - (-3.5)) < 1e-9
            && "mouse".equals(pRel.src) && pRel.ts == 125L,
            "parse pointer rel dx/dy");

        /* 6. key.locked integer bitmask does NOT collide with ptrLocked boolean */
        CastProtocolLogic.ControlMessage keyMsg = CastProtocolLogic.parseMessage(
            "{\"t\":\"key\",\"winId\":1,\"code\":30,\"down\":true,\"mods\":4,\"locked\":2,\"ts\":12345}");
        check(keyMsg != null && "key".equals(keyMsg.t) && keyMsg.locked == 2 && keyMsg.ptrLocked == null,
            "key.locked int bitmask unaffected and ptrLocked remains null");

        CastProtocolLogic.ControlMessage bothMsg = CastProtocolLogic.parseMessage(
            "{\"t\":\"key\",\"winId\":1,\"code\":30,\"down\":true,\"locked\":6,\"ptrLocked\":true}");
        check(bothMsg != null && bothMsg.locked == 6 && Boolean.TRUE.equals(bothMsg.ptrLocked),
            "locked int and ptrLocked boolean coexist independently");
    }

    private static void testOutboundQueueDropToNextIdr() {
        CastProtocolLogic.OutboundQueue q = new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024);
        byte[] small = new byte[128];

        check(q.offerText("{\"t\":\"layout\",\"epoch\":1}"), "enqueue text");
        check(q.offerVideo(CastProtocolLogic.TYPE_CONFIG, 0, 1, 0, 0, 0, 0, new byte[]{0, 0, 0, 1, 0x67}, 0, 5).enqueued, "enqueue config");
        for (int i = 1; i <= 8; i++) {
            CastProtocolLogic.OfferResult r = q.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, i, 1, 1000, i * 16666L, small, 0, small.length);
            check(r.enqueued && !r.dropped && !r.requestSync, "delta " + i + " fits");
        }
        checkEq(8, q.queuedVideoFrames(), "8 video frames queued");

        /* 9th DELTA overflows -> purges all 8 DELTAs + drops incoming, preserves JSON + CONFIG */
        CastProtocolLogic.OfferResult ov = q.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 9, 1, 1000, 9 * 16666L, small, 0, small.length);
        check(!ov.enqueued && ov.dropped && ov.requestSync, "9th delta triggers drop-to-next-IDR");
        check(q.isWaitingForKey(), "waitingForKey set");
        checkEq(0, q.queuedVideoFrames(), "all queued deltas purged");
        checkEq(9L, q.droppedFrames(), "9 deltas counted as dropped");
        checkEq(2, q.size(), "JSON + CONFIG preserved");

        /* Subsequent DELTA while waitingForKey dropped without spamming requestSync */
        CastProtocolLogic.OfferResult d10 = q.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 10, 1, 1000, 10 * 16666L, small, 0, small.length);
        check(!d10.enqueued && d10.dropped && !d10.requestSync, "10th delta dropped without extra sync req");
        checkEq(10L, q.droppedFrames(), "10 dropped");

        /* Next KEY clears waitingForKey and stamps FLAG_DISCONTINUITY */
        CastProtocolLogic.OfferResult k11 = q.offerVideo(CastProtocolLogic.TYPE_KEY, 0, 1, 11, 2, 15000, 11 * 16666L, small, 0, small.length);
        check(k11.enqueued && !k11.dropped && !q.isWaitingForKey(), "KEY resumes stream");

        /* Verify exact FIFO order: TEXT -> CONFIG -> KEY(DISCONTINUITY) */
        CastProtocolLogic.OutboundFrame f1 = q.poll();
        CastProtocolLogic.OutboundFrame f2 = q.poll();
        CastProtocolLogic.OutboundFrame f3 = q.poll();
        check(f1 != null && f1.wsFirstByte == 0x81, "first out is preserved JSON");
        check(f2 != null && f2.videoType == CastProtocolLogic.TYPE_CONFIG, "second out is preserved CONFIG");
        check(f3 != null && f3.videoType == CastProtocolLogic.TYPE_KEY, "third out is recovery KEY");
        CastProtocolLogic.BinaryHeader kh = CastProtocolLogic.decodeBinaryHeader(f3.header, 0, f3.header.length);
        check(kh != null && (kh.flags & CastProtocolLogic.FLAG_DISCONTINUITY) != 0, "KEY stamped with FLAG_DISCONTINUITY");
        checkEq(11L, kh.seq, "KEY seq 11");

        /* Byte-cap overflow (2 MiB) */
        byte[] huge = new byte[1_200_000];
        check(q.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 12, 2, 1000, 12, huge, 0, huge.length).enqueued, "1.2MB delta fits");
        CastProtocolLogic.OfferResult ov2 = q.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 13, 2, 1000, 13, huge, 0, huge.length);
        check(ov2.dropped && ov2.requestSync && q.isWaitingForKey(), "2.4MB triggers byte cap drop");

        /* Slow write callback */
        CastProtocolLogic.OutboundQueue q2 = new CastProtocolLogic.OutboundQueue();
        q2.offerVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 1, 1, 100, 100, small, 0, small.length);
        check(q2.onSlowWrite(), "slow write triggers sync once");
        check(!q2.onSlowWrite(), "repeated slow write while waitingForKey does not spam sync");
        checkEq(0, q2.queuedVideoFrames(), "slow write purges deltas");
    }

    private static void testExternalVectorsFileIfPresent() throws IOException {
        Path p = Paths.get("../aquicast/spec/vectors/vectors.json");
        if (!Files.isRegularFile(p)) return;
        byte[] data = Files.readAllBytes(p);
        JsonStream js = new JsonStream(new ByteArrayInputStream(data));
        js.expect('{');
        int binChecked = 0, originChecked = 0, msgChecked = 0;
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("binaryHeaders".equals(key)) {
                js.expect('[');
                while (!js.tryConsume(']')) {
                    js.expect('{');
                    int type = 0, flags = 0, streamId = 0;
                    long seq = 0, epoch = 0, encLat = 0, pts = 0;
                    String hex = "", name = "";
                    while (!js.tryConsume('}')) {
                        String fk = js.readString();
                        js.expect(':');
                        switch (fk) {
                            case "name":        name = js.readString(); break;
                            case "type":        type = (int) js.readLongOrSkip(); break;
                            case "flags":       flags = (int) js.readLongOrSkip(); break;
                            case "streamId":    streamId = (int) js.readLongOrSkip(); break;
                            case "seq":         seq = js.readLongOrSkip(); break;
                            case "layoutEpoch": epoch = js.readLongOrSkip(); break;
                            case "encLatUs":    encLat = js.readLongOrSkip(); break;
                            case "ptsUs":       pts = js.readLongOrSkip(); break;
                            case "hex":         hex = js.readString(); break;
                            default:            js.skipValue(0); break;
                        }
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    byte[] enc = CastProtocolLogic.encodeBinaryHeader(type, flags, streamId, seq, epoch, encLat, pts);
                    checkEq(hex, toHex(enc), "vectors.json binaryHeader " + name);
                    binChecked++;
                    if (!js.tryConsume(',')) { js.expect(']'); break; }
                }
            } else if ("originChecks".equals(key)) {
                js.expect('[');
                while (!js.tryConsume(']')) {
                    js.expect('{');
                    String origin = null, host = null;
                    boolean allowProxy = false, allowed = false;
                    while (!js.tryConsume('}')) {
                        String fk = js.readString();
                        js.expect(':');
                        switch (fk) {
                            case "origin":     origin = js.peekNonWs() == '"' ? js.readString() : skipNull(js); break;
                            case "host":       host = js.peekNonWs() == '"' ? js.readString() : skipNull(js); break;
                            case "allowProxy": allowProxy = js.readBooleanOrSkip(); break;
                            case "allowed":    allowed = js.readBooleanOrSkip(); break;
                            default:           js.skipValue(0); break;
                        }
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    checkEq(allowed, CastProtocolLogic.isAllowedCastWsOrigin(origin, host, allowProxy),
                        "vectors.json originCheck " + origin + " vs " + host + " proxy=" + allowProxy);
                    originChecked++;
                    if (!js.tryConsume(',')) { js.expect(']'); break; }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        /* Also parse every line in controlMessages block from raw file */
        String raw = new String(data, StandardCharsets.UTF_8);
        int idx = raw.indexOf("\"controlMessages\"");
        check(idx > 0, "vectors.json has controlMessages");
        int arrStart = raw.indexOf('[', idx);
        int arrEnd = raw.lastIndexOf(']');
        for (String line : raw.substring(arrStart + 1, arrEnd).split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            if (s.endsWith(",")) s = s.substring(0, s.length() - 1).trim();
            CastProtocolLogic.ControlMessage cm = CastProtocolLogic.parseMessage(s);
            check(cm != null && !cm.t.isEmpty(), "vectors.json controlMessage parses: " + s);
            msgChecked++;
        }
        checkEq(3, binChecked, "vectors.json binaryHeaders count");
        checkEq(10, originChecked, "vectors.json originChecks count");
        checkEq(14, msgChecked, "vectors.json controlMessages count");
    }

    private static String skipNull(JsonStream js) throws IOException {
        js.skipValue(0);
        return null;
    }

    private static void testImeRoutingPlan() {
        /* 1. Invalid winId -> NONE */
        CastProtocolLogic.ImePlan inv = CastProtocolLogic.planImeDispatch(
            0, "中文", "", 0, 0, true, false, true, false);
        checkEq(CastProtocolLogic.IME_ROUTE_NONE, inv.route, "winId=0 -> NONE");
        CastProtocolLogic.ImePlan neg = CastProtocolLogic.planImeDispatch(
            -2, "a", "", 1, 0, false, true, false, false);
        checkEq(CastProtocolLogic.IME_ROUTE_NONE, neg.route, "winId<0 -> NONE");

        /* 2. Native Wayland windows ALWAYS route to WAYLAND (never touch X11/evdev) */
        CastProtocolLogic.ImePlan wlActive = CastProtocolLogic.planImeDispatch(
            1, "你好", "", 0, 0, false, true, false, false);
        check(wlActive.route == CastProtocolLogic.IME_ROUTE_WAYLAND && wlActive.hasCommit,
            "Wayland active text_input -> WAYLAND");
        CastProtocolLogic.ImePlan wlInactive = CastProtocolLogic.planImeDispatch(
            1, "你好", "ni", 1, 2, false, false, true, true);
        check(wlInactive.route == CastProtocolLogic.IME_ROUTE_WAYLAND && wlInactive.hasCommit
            && wlInactive.delBeforeKeys == 1 && wlInactive.delAfterKeys == 2,
            "Wayland window without active text_input still routes straight to WAYLAND");
        CastProtocolLogic.ImePlan wlCancel = CastProtocolLogic.planImeDispatch(
            1, "", "", 0, 0, false, true, false, false);
        check(wlCancel.route == CastProtocolLogic.IME_ROUTE_WAYLAND && !wlCancel.hasCommit,
            "Wayland composition cancel routes to WAYLAND to clear preedit");

        /* 3. X11 window that happens to have active zwp_text_input_v3 prefers WAYLAND */
        CastProtocolLogic.ImePlan x11WithTi = CastProtocolLogic.planImeDispatch(
            2, "中文", "", 0, 0, true, true, true, false);
        checkEq(CastProtocolLogic.IME_ROUTE_WAYLAND, x11WithTi.route,
            "X11 window with active text_input_v3 prefers WAYLAND");

        /* 4. X11 window without active text_input_v3: preedit-only & cancel -> NONE */
        CastProtocolLogic.ImePlan x11Preedit = CastProtocolLogic.planImeDispatch(
            2, "", "zhong", 0, 0, true, false, true, false);
        check(x11Preedit.route == CastProtocolLogic.IME_ROUTE_NONE && !x11Preedit.hasCommit
            && x11Preedit.delBeforeKeys == 0 && x11Preedit.delAfterKeys == 0,
            "X11 preedit-only update -> NONE");
        CastProtocolLogic.ImePlan x11Cancel = CastProtocolLogic.planImeDispatch(
            2, "", "", 0, 0, true, false, true, true);
        checkEq(CastProtocolLogic.IME_ROUTE_NONE, x11Cancel.route, "X11 composition cancel -> NONE");

        /* 5. X11 window: CJK, Chinese punctuation, mixed, Latin-1, emoji -> X11_BRIDGE when socket exists */
        for (String s : new String[]{ "中文", "，。！？", "Hello世界", "café", "\uD83D\uDE00" }) {
            CastProtocolLogic.ImePlan p = CastProtocolLogic.planImeDispatch(
                3, s, "", 0, 0, true, false, true, false);
            check(p.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && p.hasCommit
                && p.delBeforeKeys == 0 && p.delAfterKeys == 0,
                "X11 non-ASCII commit -> X11_BRIDGE: " + s);
        }

        /* 6. X11 window: pure ASCII when bridge idle -> fast EVDEV; when busy -> X11_BRIDGE for FIFO ordering */
        CastProtocolLogic.ImePlan x11AsciiIdle = CastProtocolLogic.planImeDispatch(
            3, "Hello, world!\n", "", 0, 0, true, false, true, false);
        check(x11AsciiIdle.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV && x11AsciiIdle.hasCommit,
            "X11 pure ASCII when idle -> X11_EVDEV");
        CastProtocolLogic.ImePlan x11AsciiBusy = CastProtocolLogic.planImeDispatch(
            3, "world", "", 0, 0, true, false, true, true);
        check(x11AsciiBusy.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && x11AsciiBusy.hasCommit,
            "X11 pure ASCII when bridge busy -> X11_BRIDGE (preserves FIFO order)");
        CastProtocolLogic.ImePlan x11CtrlBusy = CastProtocolLogic.planImeDispatch(
            3, "\b", "", 0, 0, true, false, true, true);
        check(x11CtrlBusy.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV && x11CtrlBusy.hasCommit,
            "X11 ASCII control char (\\b) even when busy -> X11_EVDEV (ordered via runOrdered)");
        CastProtocolLogic.ImePlan x11CrOnlyBusy = CastProtocolLogic.planImeDispatch(
            3, "\r", "", 0, 0, true, false, true, true);
        checkEq(CastProtocolLogic.IME_ROUTE_X11_EVDEV, x11CrOnlyBusy.route,
            "X11 standalone CR when busy -> X11_EVDEV");
        CastProtocolLogic.ImePlan x11CrLfBusy = CastProtocolLogic.planImeDispatch(
            3, "hi\r\n", "", 0, 0, true, false, true, true);
        checkEq(CastProtocolLogic.IME_ROUTE_X11_BRIDGE, x11CrLfBusy.route,
            "X11 CRLF when busy -> X11_BRIDGE");

        /* 7. X11 window without socket -> falls back to EVDEV */
        CastProtocolLogic.ImePlan x11NoSock = CastProtocolLogic.planImeDispatch(
            3, "中文abc", "", 0, 0, true, false, false, false);
        check(x11NoSock.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV && x11NoSock.hasCommit,
            "X11 without socket -> X11_EVDEV fallback");

        /* 8. X11 window: delBefore / delAfter (mobile Backspace/Delete) & capping at 64 */
        CastProtocolLogic.ImePlan x11Bs = CastProtocolLogic.planImeDispatch(
            4, "", "", 1, 0, true, false, true, false);
        check(x11Bs.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV && !x11Bs.hasCommit
            && x11Bs.delBeforeKeys == 1 && x11Bs.delAfterKeys == 0 && x11Bs.commitText.isEmpty(),
            "X11 empty commit + single delBefore=1 while idle -> X11_EVDEV 1 Backspace");
        CastProtocolLogic.ImePlan x11BsBusy = CastProtocolLogic.planImeDispatch(
            4, "", "", 1, 0, true, false, true, true);
        check(x11BsBusy.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && !x11BsBusy.hasCommit
            && x11BsBusy.delBeforeKeys == 1 && x11BsBusy.delAfterKeys == 0,
            "X11 empty commit + delBefore=1 while bridge busy -> X11_BRIDGE (same-transport FIFO)");
        CastProtocolLogic.ImePlan x11MultiDel = CastProtocolLogic.planImeDispatch(
            4, "", "", 3, 0, true, false, true, false);
        check(x11MultiDel.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && !x11MultiDel.hasCommit
            && x11MultiDel.delBeforeKeys == 3 && x11MultiDel.delAfterKeys == 0,
            "X11 empty commit + multi-delete (3) with socket -> X11_BRIDGE (paced XTEST)");
        CastProtocolLogic.ImePlan x11DelBoth = CastProtocolLogic.planImeDispatch(
            4, "", "", 1, 1, true, false, true, false);
        check(x11DelBoth.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && !x11DelBoth.hasCommit
            && x11DelBoth.delBeforeKeys == 1 && x11DelBoth.delAfterKeys == 1,
            "X11 empty commit + delBefore=1,delAfter=1 with socket -> X11_BRIDGE");
        CastProtocolLogic.ImePlan x11DelCap = CastProtocolLogic.planImeDispatch(
            4, "", "", 5000, 999, true, false, false, false);
        check(x11DelCap.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV && !x11DelCap.hasCommit
            && x11DelCap.delBeforeKeys == CastProtocolLogic.MAX_X11_IME_DELETE_KEYS
            && x11DelCap.delAfterKeys == CastProtocolLogic.MAX_X11_IME_DELETE_KEYS,
            "X11 delete counts capped at MAX_X11_IME_DELETE_KEYS (64)");
        CastProtocolLogic.ImePlan x11DelCapBridge = CastProtocolLogic.planImeDispatch(
            4, "", "", 5000, 999, true, false, true, false);
        check(x11DelCapBridge.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && !x11DelCapBridge.hasCommit
            && x11DelCapBridge.delBeforeKeys == CastProtocolLogic.MAX_X11_IME_DELETE_KEYS
            && x11DelCapBridge.delAfterKeys == CastProtocolLogic.MAX_X11_IME_DELETE_KEYS,
            "X11 multi-delete with socket capped at MAX_X11_IME_DELETE_KEYS -> X11_BRIDGE");
        CastProtocolLogic.ImePlan x11NegDel = CastProtocolLogic.planImeDispatch(
            4, "", "", -5, -1, true, false, true, false);
        checkEq(CastProtocolLogic.IME_ROUTE_NONE, x11NegDel.route,
            "X11 negative delBefore/delAfter with empty commit -> NONE");
        CastProtocolLogic.ImePlan x11Replace = CastProtocolLogic.planImeDispatch(
            4, "替换", "", 3, 1, true, false, true, false);
        check(x11Replace.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && x11Replace.hasCommit
            && x11Replace.delBeforeKeys == 3 && x11Replace.delAfterKeys == 1
            && "替换".equals(x11Replace.commitText),
            "X11 autocorrect replace (delBefore + CJK commit) routes atomically to X11_BRIDGE");

        checkEq(0, CastProtocolLogic.clampX11DeleteCount(-10), "clampX11DeleteCount negative");
        checkEq(0, CastProtocolLogic.clampX11DeleteCount(0), "clampX11DeleteCount zero");
        checkEq(12, CastProtocolLogic.clampX11DeleteCount(12), "clampX11DeleteCount in range");
        checkEq(CastProtocolLogic.MAX_X11_IME_DELETE_KEYS, CastProtocolLogic.clampX11DeleteCount(10000),
            "clampX11DeleteCount capped at 64");

        /* 9. X11 commit length capping without splitting UTF-16 surrogate pairs */
        checkEq("", CastProtocolLogic.truncateX11Commit(null), "truncateX11Commit null");
        checkEq("", CastProtocolLogic.truncateX11Commit(""), "truncateX11Commit empty");
        checkEq("你好", CastProtocolLogic.truncateX11Commit("你好"), "truncateX11Commit short unchanged");

        StringBuilder exact = new StringBuilder();
        for (int i = 0; i < CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS; i++) exact.append('中');
        checkEq(CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS,
            CastProtocolLogic.truncateX11Commit(exact.toString()).length(),
            "truncateX11Commit exact limit preserved");

        StringBuilder over = new StringBuilder(exact);
        over.append("溢出测试");
        String overTrunc = CastProtocolLogic.truncateX11Commit(over.toString());
        checkEq(CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS, overTrunc.length(),
            "truncateX11Commit over limit capped at MAX_X11_IME_COMMIT_CHARS");

        /* High surrogate at index MAX-1 must NOT be split from its low surrogate at MAX */
        StringBuilder splitSurr = new StringBuilder();
        for (int i = 0; i < CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS - 1; i++) splitSurr.append('a');
        splitSurr.append("\uD83D\uDE00"); /* 😀 spans [511, 512] */
        String surrTrunc = CastProtocolLogic.truncateX11Commit(splitSurr.toString());
        checkEq(CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS - 1, surrTrunc.length(),
            "truncateX11Commit drops dangling high surrogate at boundary");
        check(!Character.isHighSurrogate(surrTrunc.charAt(surrTrunc.length() - 1)),
            "truncateX11Commit never ends with orphan high surrogate");

        /* Surrogate pair fitting completely at [MAX-2, MAX-1] is preserved intact */
        StringBuilder fitSurr = new StringBuilder();
        for (int i = 0; i < CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS - 2; i++) fitSurr.append('a');
        fitSurr.append("\uD83D\uDE00").append("tail");
        String fitTrunc = CastProtocolLogic.truncateX11Commit(fitSurr.toString());
        checkEq(CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS, fitTrunc.length(),
            "truncateX11Commit keeps complete surrogate pair ending at limit");
        check(fitTrunc.endsWith("\uD83D\uDE00"),
            "truncateX11Commit preserves complete surrogate pair intact");

        /* planImeDispatch caps X11 commits (including surrogate safety) while leaving Wayland uncapped */
        CastProtocolLogic.ImePlan x11Big = CastProtocolLogic.planImeDispatch(
            5, over.toString(), "", 0, 0, true, false, true, false);
        check(x11Big.route == CastProtocolLogic.IME_ROUTE_X11_BRIDGE && x11Big.hasCommit
            && x11Big.commitText.length() == CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS,
            "planImeDispatch caps X11 bridge commit at MAX_X11_IME_COMMIT_CHARS");

        CastProtocolLogic.ImePlan x11SurrBoundary = CastProtocolLogic.planImeDispatch(
            5, splitSurr.toString(), "", 0, 0, true, false, true, false);
        check(x11SurrBoundary.route == CastProtocolLogic.IME_ROUTE_X11_EVDEV
            && x11SurrBoundary.commitText.length() == CastProtocolLogic.MAX_X11_IME_COMMIT_CHARS - 1,
            "planImeDispatch evaluates route on truncated X11 commit (pure ASCII after emoji trimmed)");

        CastProtocolLogic.ImePlan wlBig = CastProtocolLogic.planImeDispatch(
            5, over.toString(), "", 0, 0, false, true, false, false);
        check(wlBig.route == CastProtocolLogic.IME_ROUTE_WAYLAND
            && wlBig.commitText.length() == over.length(),
            "planImeDispatch preserves full uncapped commit on native Wayland route");
    }

    private static void testDropAndImageClipboardSideChannel() {
        /* 1. Constants & server_hello features (v=1 preserved) */
        checkEq(1, CastProtocolLogic.PROTOCOL_VERSION, "PROTOCOL_VERSION remains 1");
        checkEq(128L * 1024 * 1024, CastProtocolLogic.MAX_DROP_FILE_BYTES, "MAX_DROP_FILE_BYTES=128MiB");
        checkEq(256L * 1024 * 1024, CastProtocolLogic.MAX_DROP_BATCH_BYTES, "MAX_DROP_BATCH_BYTES=256MiB");
        checkEq(16, CastProtocolLogic.MAX_DROP_FILES, "MAX_DROP_FILES=16");
        checkEq(2, CastProtocolLogic.MAX_CONCURRENT_DROPS, "MAX_CONCURRENT_DROPS=2");
        checkEq(16 * 1024 * 1024, CastProtocolLogic.MAX_CLIP_IMAGE_BYTES, "MAX_CLIP_IMAGE_BYTES=16MiB");
        checkEq(30_000, CastProtocolLogic.BODY_READ_TIMEOUT_MS, "BODY_READ_TIMEOUT_MS=30s");
        checkEq(60_000L, CastProtocolLogic.DROP_BATCH_TTL_MS, "DROP_BATCH_TTL_MS=60s");
        checkEq(5L * 60_000L, CastProtocolLogic.DROP_MAX_UPLOAD_MS, "DROP_MAX_UPLOAD_MS=5m");
        checkEq(60_000L, CastProtocolLogic.CLIP_IMAGE_MAX_UPLOAD_MS, "CLIP_IMAGE_MAX_UPLOAD_MS=60s");
        checkEq(5_000, CastProtocolLogic.HEADER_PHASE_TIMEOUT_MS, "HEADER_PHASE_TIMEOUT_MS=5s");
        checkEq(8192, CastProtocolLogic.MAX_HTTP_LINE_BYTES, "MAX_HTTP_LINE_BYTES=8KiB");
        checkEq(32 * 1024, CastProtocolLogic.MAX_HTTP_HEADER_BLOCK_BYTES, "MAX_HTTP_HEADER_BLOCK_BYTES=32KiB");
        check(Math.abs(CastProtocolLogic.MAX_DROP_COORD - 1_000_000.0) < 1e-9, "MAX_DROP_COORD=1e6");

        /* 1b. Tightened C0/DEL control-char check & RFC 7230 header-name validation */
        check(!CastProtocolLogic.hasControlChars(null), "null has no control chars");
        check(!CastProtocolLogic.hasControlChars("Hello 123 ~!@# 中文"), "printable + UTF-8 allowed");
        for (char c : new char[]{'\0', '\u0001', '\u0007', '\t', '\n', '\u000b', '\r', '\u001b', '\u001f', '\u007f'}) {
            check(CastProtocolLogic.hasControlChars("a" + c + "b"), "rejects C0/DEL char 0x" + Integer.toHexString(c));
        }

        check(CastProtocolLogic.isValidHttpHeaderName("Host"), "Host valid header name");
        check(CastProtocolLogic.isValidHttpHeaderName("X-Cast-Win"), "X-Cast-Win valid header name");
        check(CastProtocolLogic.isValidHttpHeaderName("Content-Length"), "Content-Length valid");
        check(CastProtocolLogic.isValidHttpHeaderName("!#$%&'*+-.^_`|~09azAZ"), "all RFC 7230 tchar valid");
        for (String badHdr : new String[]{
            null, "", "Host ", " Host", "X Cast", "X\tCast", "X:Cast", "X(Cast)",
            "X/Cast", "X\"Cast", "X\r\n", "X\0", "头"
        }) {
            check(!CastProtocolLogic.isValidHttpHeaderName(badHdr), "rejects invalid header name: " + badHdr);
        }
        StringBuilder hdr129 = new StringBuilder(129);
        for (int i = 0; i < 129; i++) hdr129.append('a');
        check(!CastProtocolLogic.isValidHttpHeaderName(hdr129.toString()), "rejects >128B header name");

        /* 1c. MIME token sanitization (type/subtype safe chars only, invalid ignored gracefully) */
        checkEq("image/png", CastProtocolLogic.sanitizeDropMime("image/png"), "plain image/png");
        checkEq("image/png", CastProtocolLogic.sanitizeDropMime("  IMAGE/PNG ; charset=utf-8 "), "normalizes case & strips params");
        checkEq("image/svg+xml", CastProtocolLogic.sanitizeDropMime("image/svg+xml"), "allows + in subtype");
        checkEq("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            CastProtocolLogic.sanitizeDropMime("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            "long vendor MIME allowed");
        for (String badMime : new String[]{
            null, "", "   ", "not-a-mime", "/png", "image/", "a/b/c",
            "image/*", "image/p ng", "image/png(1)", "image/\"png\""
        }) {
            checkEq("", CastProtocolLogic.sanitizeDropMime(badMime), "invalid MIME ignored gracefully: " + badMime);
        }

        String sh = CastProtocolLogic.buildServerHelloJson("atlas-h264", CastProtocolLogic.buildFeatures(true));
        CastProtocolLogic.ControlMessage shParsed = CastProtocolLogic.parseMessage(sh);
        check(shParsed != null && shParsed.v == 1
            && shParsed.features.contains("file-drop")
            && shParsed.features.contains("image-clipboard")
            && shParsed.features.contains("launcher"),
            "server_hello v=1 includes file-drop & image-clipboard");

        /* 2. Authorization: Bearer <32-hex-token> parsing */
        String tok = "0123456789abcdef0123456789abcdef";
        checkEq(tok, CastProtocolLogic.parseBearerToken("Bearer " + tok), "valid Bearer token");
        checkEq(tok, CastProtocolLogic.parseBearerToken("bearer " + tok), "lowercase bearer scheme");
        checkEq(tok, CastProtocolLogic.parseBearerToken("  BEARER   " + tok + "  "), "trimmed multi-space Bearer");
        checkEq(null, CastProtocolLogic.parseBearerToken(null), "null auth rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken(""), "empty auth rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Basic " + tok), "Basic scheme rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer" + tok), "missing space rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer " + tok.toUpperCase()), "uppercase hex rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer 0123456789abcdef0123456789abcde"), "31-char token rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer " + tok + "0"), "33-char token rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer 0123456789abcdef0123456789abcdeg"), "non-hex rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer " + tok + " extra"), "trailing garbage rejected");
        checkEq(null, CastProtocolLogic.parseBearerToken("Bearer " + tok + "\r\nX: 1"), "CRLF rejected");

        /* 3. Strict Content-Length parsing */
        CastProtocolLogic.ContentLengthResult cl0Drop = CastProtocolLogic.parseContentLength(
            "0", false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(cl0Drop.ok && cl0Drop.length == 0L, "drop allows 0-byte Content-Length");

        CastProtocolLogic.ContentLengthResult cl0Clip = CastProtocolLogic.parseContentLength(
            "0", false, false, 1L, CastProtocolLogic.MAX_CLIP_IMAGE_BYTES);
        check(!cl0Clip.ok && cl0Clip.httpStatus == 400 && "empty_body".equals(cl0Clip.errorMsg),
            "clip/image rejects 0-byte Content-Length with 400");

        CastProtocolLogic.ContentLengthResult clMaxClip = CastProtocolLogic.parseContentLength(
            Long.toString(CastProtocolLogic.MAX_CLIP_IMAGE_BYTES), false, false, 1L, CastProtocolLogic.MAX_CLIP_IMAGE_BYTES);
        check(clMaxClip.ok && clMaxClip.length == CastProtocolLogic.MAX_CLIP_IMAGE_BYTES, "exact 16 MiB accepted");

        CastProtocolLogic.ContentLengthResult clOverClip = CastProtocolLogic.parseContentLength(
            Long.toString(CastProtocolLogic.MAX_CLIP_IMAGE_BYTES + 1L), false, false, 1L, CastProtocolLogic.MAX_CLIP_IMAGE_BYTES);
        check(!clOverClip.ok && clOverClip.httpStatus == 413 && "payload_too_large".equals(clOverClip.errorMsg),
            "16 MiB + 1 rejected with 413");

        CastProtocolLogic.ContentLengthResult clMaxDrop = CastProtocolLogic.parseContentLength(
            Long.toString(CastProtocolLogic.MAX_DROP_FILE_BYTES), false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(clMaxDrop.ok && clMaxDrop.length == CastProtocolLogic.MAX_DROP_FILE_BYTES, "exact 128 MiB accepted");

        CastProtocolLogic.ContentLengthResult clOverDrop = CastProtocolLogic.parseContentLength(
            Long.toString(CastProtocolLogic.MAX_DROP_FILE_BYTES + 1L), false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clOverDrop.ok && clOverDrop.httpStatus == 413, "128 MiB + 1 rejected with 413");

        CastProtocolLogic.ContentLengthResult clOverflow = CastProtocolLogic.parseContentLength(
            "99999999999999999999999999999", false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clOverflow.ok && clOverflow.httpStatus == 413, "overflowing decimal rejected with 413");

        CastProtocolLogic.ContentLengthResult clMissing = CastProtocolLogic.parseContentLength(
            null, false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clMissing.ok && clMissing.httpStatus == 411, "missing Content-Length -> 411");

        CastProtocolLogic.ContentLengthResult clBlank = CastProtocolLogic.parseContentLength(
            "   ", false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clBlank.ok && clBlank.httpStatus == 411, "blank Content-Length -> 411");

        CastProtocolLogic.ContentLengthResult clTeOnly = CastProtocolLogic.parseContentLength(
            null, false, true, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clTeOnly.ok && clTeOnly.httpStatus == 411, "Transfer-Encoding without Content-Length -> 411");

        CastProtocolLogic.ContentLengthResult clTeAndCl = CastProtocolLogic.parseContentLength(
            "10", false, true, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clTeAndCl.ok && clTeAndCl.httpStatus == 400, "Transfer-Encoding + Content-Length -> 400");

        CastProtocolLogic.ContentLengthResult clDup = CastProtocolLogic.parseContentLength(
            "10", true, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
        check(!clDup.ok && clDup.httpStatus == 400, "duplicate Content-Length -> 400");

        for (String badCl : new String[]{"-1", "+10", "10.5", "12abc", "10, 10", "10\r\n"}) {
            CastProtocolLogic.ContentLengthResult r = CastProtocolLogic.parseContentLength(
                badCl, false, false, 0L, CastProtocolLogic.MAX_DROP_FILE_BYTES);
            check(!r.ok && r.httpStatus == 400, "bad Content-Length -> 400: " + badCl);
        }

        /* 4. RFC 3986 percent-UTF-8 decoding (X-Cast-Name) */
        checkEq("", CastProtocolLogic.decodePercentUtf8(null, 1024), "null name -> empty");
        checkEq("", CastProtocolLogic.decodePercentUtf8("", 1024), "empty name -> empty");
        checkEq("a+b_c-1.txt", CastProtocolLogic.decodePercentUtf8("a+b_c-1.txt", 1024), "plus preserved (not form-encoded)");
        checkEq("测试 😀%#1.png",
            CastProtocolLogic.decodePercentUtf8("%E6%B5%8B%E8%AF%95%20%F0%9F%98%80%25%231.png", 1024),
            "decodes UTF-8 CJK + emoji + reserved chars");
        checkEq("中文", CastProtocolLogic.decodePercentUtf8("%e4%b8%ad%E6%96%87", 1024), "mixed-case hex");
        StringBuilder name1024 = new StringBuilder(1024);
        for (int i = 0; i < 1024; i++) name1024.append('a');
        checkEq(1024, CastProtocolLogic.decodePercentUtf8(name1024.toString(), 1024).length(), "exact 1024 ASCII bytes accepted");
        checkEq(null, CastProtocolLogic.decodePercentUtf8(name1024.toString() + "a", 1024), "1025 ASCII bytes rejected");
        for (String badName : new String[]{
            "abc%", "abc%2", "abc%ZZ", "a%00b", "%FF%FE", "%C0%AF", "%E6%B5",
            "bad\nname", "bad\tname", "raw中文.png"
        }) {
            checkEq(null, CastProtocolLogic.decodePercentUtf8(badName, 1024), "rejects malformed name: " + badName);
        }

        /* 5. Batch ID validation */
        check(CastProtocolLogic.isValidBatchId("0123456789abcdef"), "16-hex batch valid");
        check(CastProtocolLogic.isValidBatchId("0123456789abcdef0123456789abcdef"), "32-hex batch valid");
        for (String badBatch : new String[]{
            null, "", "0123456789abcde", "0123456789abcdef0123456789abcdef0",
            "0123456789ABCDEF", "0123456789abcdeg", "../0123456789abcd", "01234567-89abcdef"
        }) {
            check(!CastProtocolLogic.isValidBatchId(badBatch), "rejects bad batchId: " + badBatch);
        }

        /* 6. X-Cast-* drop header validation */
        CastProtocolLogic.DropHeaders dhSingle = CastProtocolLogic.parseDropHeaders(
            "7", null, null, null, null, null, null, null);
        check(dhSingle.ok && dhSingle.winId == 7 && dhSingle.x == 0.0 && dhSingle.y == 0.0
            && "".equals(dhSingle.decodedName) && "".equals(dhSingle.mime)
            && dhSingle.batchId == null && dhSingle.index == 0 && dhSingle.count == 1,
            "minimal single-file drop headers");

        CastProtocolLogic.DropHeaders dhSingleFull = CastProtocolLogic.parseDropHeaders(
            "12", "123.5", "456.25", "%E5%9B%BE%E7%89%87.png", "image/png",
            "0123456789abcdef", "0", "1");
        check(dhSingleFull.ok && dhSingleFull.winId == 12
            && Math.abs(dhSingleFull.x - 123.5) < 1e-9 && Math.abs(dhSingleFull.y - 456.25) < 1e-9
            && "图片.png".equals(dhSingleFull.decodedName) && "image/png".equals(dhSingleFull.mime)
            && "0123456789abcdef".equals(dhSingleFull.batchId)
            && dhSingleFull.index == 0 && dhSingleFull.count == 1,
            "full single-file drop headers");

        CastProtocolLogic.DropHeaders dhBatch = CastProtocolLogic.parseDropHeaders(
            "4", "10", "20", "report.pdf", "application/pdf",
            "abcdef0123456789abcdef0123456789", "2", "3");
        check(dhBatch.ok && dhBatch.winId == 4 && dhBatch.index == 2 && dhBatch.count == 3
            && "abcdef0123456789abcdef0123456789".equals(dhBatch.batchId),
            "valid multi-file batch drop headers");

        check(!CastProtocolLogic.parseDropHeaders(null, null, null, null, null, null, null, null).ok, "missing win rejected");
        check(!CastProtocolLogic.parseDropHeaders("0", null, null, null, null, null, null, null).ok, "win=0 rejected");
        check(!CastProtocolLogic.parseDropHeaders("-1", null, null, null, null, null, null, null).ok, "win<0 rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "NaN", "0", null, null, null, null, null).ok, "NaN x rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "Infinity", null, null, null, null, null).ok, "Inf y rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "abc", "0", null, null, null, null, null).ok, "non-num x rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "bad%ZZ", null, null, null, null).ok, "bad name rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", "text/plain\r\n", null, null, null).ok, "CRLF mime rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", "image/png\u0007", null, null, null).ok, "C0 BEL mime rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", "image/png\t", null, null, null).ok, "C0 TAB mime rejected");
        CastProtocolLogic.DropHeaders dhWeirdMime = CastProtocolLogic.parseDropHeaders(
            "1", "0", "0", "a.txt", "not a/valid mime!", null, null, null);
        check(dhWeirdMime.ok && "".equals(dhWeirdMime.mime), "invalid MIME syntax ignored gracefully to empty string");
        CastProtocolLogic.DropHeaders dhClampCoords = CastProtocolLogic.parseDropHeaders(
            "1", "1e308", "-1e308", "a.txt", "IMAGE/PNG; q=1", null, null, null);
        check(dhClampCoords.ok
            && Math.abs(dhClampCoords.x - CastProtocolLogic.MAX_DROP_COORD) < 1e-9
            && Math.abs(dhClampCoords.y - (-CastProtocolLogic.MAX_DROP_COORD)) < 1e-9
            && Float.isFinite((float) (dhClampCoords.x * 2.0))
            && "image/png".equals(dhClampCoords.mime),
            "extreme finite coords clamped to [-1e6, 1e6] & MIME normalized");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, null, null, "0").ok, "count=0 rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, "0123456789abcdef", "0", "17").ok, "count=17 rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, null, "1", "1").ok, "index>=count rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, "0123456789abcdef", null, "2").ok, "missing index when count>1 rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, "0123456789abcdef", "2", "2").ok, "index==count rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, null, "0", "2").ok, "missing batch when count>1 rejected");
        check(!CastProtocolLogic.parseDropHeaders("1", "0", "0", "a.txt", null, "badbatch", "0", "1").ok, "invalid batch when count==1 rejected");

        /* 7. Optional ?seq=<n> query parsing (GET /clip/image) */
        CastProtocolLogic.SeqQueryResult sqEmpty = CastProtocolLogic.parseOptionalSeqQuery("");
        check(sqEmpty.ok && !sqEmpty.hasSeq, "empty query ok without seq");
        CastProtocolLogic.SeqQueryResult sqNull = CastProtocolLogic.parseOptionalSeqQuery(null);
        check(sqNull.ok && !sqNull.hasSeq, "null query ok without seq");
        CastProtocolLogic.SeqQueryResult sqOther = CastProtocolLogic.parseOptionalSeqQuery("token=" + tok + "&foo=bar");
        check(sqOther.ok && !sqOther.hasSeq, "unrelated query params ignored");
        CastProtocolLogic.SeqQueryResult sqValid = CastProtocolLogic.parseOptionalSeqQuery("a=1&seq=42&b=2");
        check(sqValid.ok && sqValid.hasSeq && sqValid.seq == 42L, "parses seq=42");
        CastProtocolLogic.SeqQueryResult sqMax = CastProtocolLogic.parseOptionalSeqQuery("seq=" + Long.MAX_VALUE);
        check(sqMax.ok && sqMax.hasSeq && sqMax.seq == Long.MAX_VALUE, "parses Long.MAX_VALUE seq");
        for (String badQ : new String[]{
            "seq=", "seq", "seq=0", "seq=-5", "seq=+1", "seq=abc",
            "seq=1&seq=2", "seq=99999999999999999999999", "seq=1\r\n"
        }) {
            check(!CastProtocolLogic.parseOptionalSeqQuery(badQ).ok, "rejects bad seq query: " + badQ);
        }

        /* 8. Wire JSON builders & clipboard_img roundtrip */
        String imgJson = CastProtocolLogic.buildClipboardImgJson(9, "image/png", 54321L);
        checkEq("{\"t\":\"clipboard_img\",\"seq\":9,\"mime\":\"image/png\",\"size\":54321}", imgJson, "buildClipboardImgJson exact wire format");
        CastProtocolLogic.ControlMessage imgParsed = CastProtocolLogic.parseMessage(imgJson);
        check(imgParsed != null && "clipboard_img".equals(imgParsed.t)
            && imgParsed.seq == 9L && "image/png".equals(imgParsed.mime) && imgParsed.size == 54321L,
            "roundtrip clipboard_img");

        checkEq("{\"ok\":false,\"msg\":\"unauthorized\"}",
            CastProtocolLogic.buildHttpErrorJson("unauthorized"), "buildHttpErrorJson exact");
        checkEq("{\"ok\":true,\"staged\":true,\"index\":1,\"count\":3}",
            CastProtocolLogic.buildDropStagedJson(1, 3), "buildDropStagedJson exact");
        checkEq("{\"ok\":true,\"delivered\":true,\"count\":3,\"accepted\":true,\"guestDir\":\"/run/user/0/dnd/cast-0123456789abcdef\"}",
            CastProtocolLogic.buildDropDeliveredJson(3, true, "/run/user/0/dnd/cast-0123456789abcdef"),
            "buildDropDeliveredJson exact");
        checkEq("{\"ok\":true,\"mime\":\"image/webp\",\"bytes\":10240}",
            CastProtocolLogic.buildClipImageOkJson("image/webp", 10240L), "buildClipImageOkJson exact");

        checkEq("OK", CastProtocolLogic.httpReasonPhrase(200), "reason 200");
        checkEq("Unauthorized", CastProtocolLogic.httpReasonPhrase(401), "reason 401");
        checkEq("Method Not Allowed", CastProtocolLogic.httpReasonPhrase(405), "reason 405");
        checkEq("Conflict", CastProtocolLogic.httpReasonPhrase(409), "reason 409");
        checkEq("Length Required", CastProtocolLogic.httpReasonPhrase(411), "reason 411");
        checkEq("Payload Too Large", CastProtocolLogic.httpReasonPhrase(413), "reason 413");
        checkEq("Unsupported Media Type", CastProtocolLogic.httpReasonPhrase(415), "reason 415");
        checkEq("Too Many Requests", CastProtocolLogic.httpReasonPhrase(429), "reason 429");
    }

    private static void testFanOutV12ProtocolAndSharedQueue() {
        /* 1. Constants, features, and 4004 max_clients wire encoding */
        checkEq(4004, CastProtocolLogic.ERR_MAX_CLIENTS, "ERR_MAX_CLIENTS=4004");
        checkEq(4, CastProtocolLogic.MAX_FANOUT_CLIENTS, "MAX_FANOUT_CLIENTS=4");
        checkEq("workspace", CastProtocolLogic.MODE_WORKSPACE, "MODE_WORKSPACE");
        checkEq("window", CastProtocolLogic.MODE_WINDOW, "MODE_WINDOW");

        String shBase = CastProtocolLogic.buildServerHelloJson("atlas-hevc", CastProtocolLogic.buildFeatures(false));
        CastProtocolLogic.ControlMessage shBaseMsg = CastProtocolLogic.parseMessage(shBase);
        check(shBaseMsg != null && shBaseMsg.v == 1 && shBaseMsg.features.contains("fanout")
            && !shBaseMsg.features.contains("launcher"), "server_hello v=1 base features include fanout");

        String shLaunch = CastProtocolLogic.buildServerHelloJson("atlas-h264", CastProtocolLogic.buildFeatures(true));
        CastProtocolLogic.ControlMessage shLaunchMsg = CastProtocolLogic.parseMessage(shLaunch);
        check(shLaunchMsg != null && shLaunchMsg.v == 1 && shLaunchMsg.features.contains("fanout")
            && shLaunchMsg.features.contains("launcher"), "server_hello v=1 launcher features include fanout");

        String maxClientsErr = CastProtocolLogic.buildErrorJson(CastProtocolLogic.ERR_MAX_CLIENTS, "max_clients");
        CastProtocolLogic.ControlMessage errMsg = CastProtocolLogic.parseMessage(maxClientsErr);
        check(errMsg != null && "error".equals(errMsg.t) && errMsg.code == 4004
            && "max_clients".equals(errMsg.msg), "4004 max_clients error roundtrip");
        byte[] close4004 = CastProtocolLogic.encodeWsClosePayload(CastProtocolLogic.ERR_MAX_CLIENTS, "max_clients");
        checkEq(4004, ((close4004[0] & 0xff) << 8) | (close4004[1] & 0xff), "ws close code 4004");
        checkEq("max_clients", new String(close4004, 2, close4004.length - 2, StandardCharsets.UTF_8),
            "ws close 4004 reason");

        /* 2. clientId validation & normalization (16..32 lower hex) */
        check(CastProtocolLogic.isValidClientId("0123456789abcdef"), "16-char lower hex clientId valid");
        check(CastProtocolLogic.isValidClientId("a1b2c3d4e5f6071890ab"), "20-char lower hex clientId valid");
        check(CastProtocolLogic.isValidClientId("0123456789abcdef0123456789abcdef"), "32-char lower hex clientId valid");
        for (String badCid : new String[]{
            null, "", "0123456789abcde", "0123456789abcdef0123456789abcdef0",
            "0123456789ABCDEF", "A1b2c3d4e5f60718", "0123456789abcdeg",
            "01234567-89abcdef", "../0123456789abcd", "0123456789abcdef\n",
            " 0123456789abcdef "
        }) {
            check(!CastProtocolLogic.isValidClientId(badCid), "isValidClientId rejects: " + badCid);
        }
        checkEq("0123456789abcdef", CastProtocolLogic.normalizeClientId("  0123456789abcdef  "),
            "normalizeClientId trims ASCII spaces around valid id");
        for (String badNorm : new String[]{
            null, "", "0123456789abcde", "0123456789abcdef0123456789abcdef0",
            "0123456789ABCDEF", "0123456789abcdeg", "01234567-89abcdef",
            "\n0123456789abcdef", "0123456789abcdef\r"
        }) {
            checkEq("", CastProtocolLogic.normalizeClientId(badNorm),
                "normalizeClientId degrades invalid to empty: " + badNorm);
        }

        /* 3. mode normalization & recognition */
        check(CastProtocolLogic.isRecognizedClientMode("workspace"), "workspace recognized");
        check(CastProtocolLogic.isRecognizedClientMode("window"), "window recognized");
        check(CastProtocolLogic.isRecognizedClientMode("  window  "), "trimmed window recognized");
        check(!CastProtocolLogic.isRecognizedClientMode(null), "null mode unrecognized");
        check(!CastProtocolLogic.isRecognizedClientMode(""), "empty mode unrecognized");
        check(!CastProtocolLogic.isRecognizedClientMode("WINDOW"), "uppercase mode unrecognized");
        check(!CastProtocolLogic.isRecognizedClientMode("xr"), "unknown mode unrecognized");
        check(!CastProtocolLogic.isRecognizedClientMode("window\n"), "control char mode unrecognized");

        checkEq("window", CastProtocolLogic.normalizeClientMode("window"), "normalize window");
        checkEq("window", CastProtocolLogic.normalizeClientMode("  window "), "normalize trimmed window");
        checkEq("workspace", CastProtocolLogic.normalizeClientMode("workspace"), "normalize workspace");
        checkEq("workspace", CastProtocolLogic.normalizeClientMode("bogus"), "normalize unknown -> workspace");
        checkEq("workspace", CastProtocolLogic.normalizeClientMode(null), "normalize null -> workspace");

        /* 4. parseMessage for clientId, mode, hasMode, pinWinId */
        CastProtocolLogic.ControlMessage chWin = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"0123456789abcdef0123456789abcdef\","
                + "\"clientId\":\"a1b2c3d4e5f60718\",\"mode\":\"window\",\"pinWinId\":7,"
                + "\"profiles\":[\"atlas-hevc\",\"atlas-h264\"],\"vw\":1280,\"vh\":800,\"dpr\":1.5}");
        check(chWin != null && "a1b2c3d4e5f60718".equals(chWin.clientId)
            && "window".equals(chWin.mode) && chWin.hasMode && chWin.pinWinId == 7,
            "client_hello parses valid clientId/mode/pinWinId");

        CastProtocolLogic.ControlMessage chLegacy = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"profiles\":[\"atlas-h264\"]}");
        check(chLegacy != null && "".equals(chLegacy.clientId)
            && "workspace".equals(chLegacy.mode) && !chLegacy.hasMode && chLegacy.pinWinId == 0,
            "legacy client_hello defaults clientId='', mode='workspace', hasMode=false, pinWinId=0");

        CastProtocolLogic.ControlMessage chBadCid = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"clientId\":\"TOO-SHORT\","
                + "\"mode\":\"invalid\",\"pinWinId\":-9,\"profiles\":[\"atlas-h264\"]}");
        check(chBadCid != null && "".equals(chBadCid.clientId)
            && "workspace".equals(chBadCid.mode) && !chBadCid.hasMode && chBadCid.pinWinId == 0,
            "invalid clientId/mode/pinWinId degrade cleanly");

        CastProtocolLogic.ControlMessage chOverflowPin = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"clientId\":12345,"
                + "\"mode\":null,\"pinWinId\":999999999999,\"profiles\":[\"atlas-h264\"]}");
        check(chOverflowPin != null && "".equals(chOverflowPin.clientId)
            && !chOverflowPin.hasMode && chOverflowPin.pinWinId == 0,
            "non-string clientId/null mode/overflow pinWinId degrade cleanly");

        CastProtocolLogic.ControlMessage vpWithMode = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1280,\"h\":800,\"dpr\":1.5,\"cols\":1,\"visible\":[3],\"mode\":\"window\"}");
        check(vpWithMode != null && "window".equals(vpWithMode.mode) && vpWithMode.hasMode,
            "viewport with mode='window' sets hasMode=true");

        CastProtocolLogic.ControlMessage vpWsMode = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1280,\"h\":800,\"dpr\":1.5,\"cols\":2,\"visible\":[1,2],\"mode\":\"workspace\"}");
        check(vpWsMode != null && "workspace".equals(vpWsMode.mode) && vpWsMode.hasMode,
            "viewport with mode='workspace' sets hasMode=true");

        CastProtocolLogic.ControlMessage vpNoMode = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1280,\"h\":800,\"dpr\":1.5,\"cols\":1,\"visible\":[3]}");
        check(vpNoMode != null && "workspace".equals(vpNoMode.mode) && !vpNoMode.hasMode,
            "viewport without mode leaves hasMode=false so caller preserves existing mode");

        /* 5. buildLayoutJson emits claimed:true|false on both visible and culled tiles */
        List<CastAtlasLogic.Tile> claimedTiles = Arrays.asList(
            new CastAtlasLogic.Tile(1, 1, 0, 0, 1248, 1440, 1248, 1440, 120, "zed", "zed", 0, true, false, false, true),
            new CastAtlasLogic.Tile(2, 1, 1312, 0, 1248, 1440, 1248, 1440, 120, "foot", "foot", 0, false, false, false, false),
            new CastAtlasLogic.Tile(3, 0, 0, 0, 0, 0, 1248, 1440, 120, "evicted", "app3", 0, false, false, true, true)
        );
        CastAtlasLogic.AtlasLayout claimedLay = new CastAtlasLogic.AtlasLayout(
            5, 64, 1, CastProtocolLogic.CODEC_H264, 2560, 1440, 60, claimedTiles);
        String claimedJson = CastProtocolLogic.buildLayoutJson(claimedLay);
        check(claimedJson.contains("\"winId\":1,") && claimedJson.contains("\"ptrLocked\":false,\"claimed\":true,\"ws\":1}"),
            "visible claimed tile emits claimed:true, ws:1");
        check(claimedJson.contains("\"winId\":2,") && claimedJson.contains("\"ptrLocked\":false,\"claimed\":false,\"ws\":1}"),
            "visible unclaimed tile emits claimed:false, ws:1");
        check(claimedJson.contains("\"winId\":3,\"streamId\":0,\"x\":0,\"y\":0,\"w\":0,\"h\":0,")
            && claimedJson.contains("\"ptrLocked\":true,\"claimed\":true,\"ws\":1}"),
            "culled claimed tile emits claimed:true, ws:1");
        check(CastProtocolLogic.parseMessage(claimedJson) != null, "layout with claimed parses cleanly");

        /* 6. negotiateSharedProfile heterogeneous codec intersection */
        List<String> hevcAndH264 = Arrays.asList("atlas-hevc", "atlas-h264");
        List<String> h264AndHevc = Arrays.asList("atlas-h264", "atlas-hevc");
        List<String> h264Only = Collections.singletonList("atlas-h264");
        List<String> hevcOnly = Collections.singletonList("atlas-hevc");

        checkEq(null, CastProtocolLogic.negotiateSharedProfile(null, true, "auto"), "null session list -> null");
        checkEq(null, CastProtocolLogic.negotiateSharedProfile(Collections.emptyList(), true, "auto"), "empty session list -> null");
        checkEq("atlas-hevc", CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, h264AndHevc, hevcAndH264), true, "auto"),
            "all HEVC+H264 with hw HEVC -> HEVC");
        checkEq("atlas-hevc", CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, h264AndHevc), true),
            "2-arg overload defaults to auto -> HEVC");
        checkEq("atlas-h264", CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, hevcAndH264, h264Only), true, "auto"),
            "mixed HEVC + H264-only -> H264");
        checkEq("atlas-h264", CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, hevcAndH264), true, CastProtocolLogic.CODEC_PREF_H264),
            "codecPref=h264 forces H264 even when all support HEVC");
        checkEq("atlas-h264", CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, hevcAndH264), false, CastProtocolLogic.CODEC_PREF_HEVC),
            "!hevcSupported forces H264 even when codecPref=hevc");
        checkEq(null, CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, hevcOnly), true, "auto"),
            "missing baseline atlas-h264 -> null");
        checkEq(null, CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, Collections.emptyList()), true, "auto"),
            "empty client profile list -> null");
        checkEq(null, CastProtocolLogic.negotiateSharedProfile(
            Arrays.asList(hevcAndH264, null), true, "auto"),
            "null client profile list -> null");

        /* 7. OutboundQueue.offerSharedVideo zero-copy fan-out + slow-client isolation */
        CastProtocolLogic.OutboundQueue[] queues = new CastProtocolLogic.OutboundQueue[]{
            new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024),
            new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024),
            new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024),
            new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024)
        };
        byte[] sharedCfg = new byte[]{0, 0, 0, 1, 0x67, 0x64};
        byte[] sharedDelta = new byte[128];
        sharedDelta[0] = 0x41;
        byte[] sharedKey = new byte[256];
        sharedKey[0] = 0x65;

        for (CastProtocolLogic.OutboundQueue q : queues) {
            check(q.offerText("{\"t\":\"layout\",\"epoch\":1}"), "enqueue layout on queue");
            CastProtocolLogic.OfferResult cr = q.offerSharedVideo(
                CastProtocolLogic.TYPE_CONFIG, 0, 1, 0, 0, 0, 0, sharedCfg);
            check(cr.enqueued && !cr.dropped && !cr.requestSync, "shared CONFIG accepted");
        }
        /* Keep q[0] undrained; actively drain q[1..3] so only q[0] overflows */
        for (int qi = 1; qi < 4; qi++) {
            CastProtocolLogic.OutboundFrame txt = queues[qi].poll();
            CastProtocolLogic.OutboundFrame cfg = queues[qi].poll();
            check(txt != null && txt.wsFirstByte == 0x81, "healthy queue got layout");
            check(cfg != null && cfg.payload == sharedCfg, "shared CONFIG keeps exact reference identity");
        }

        for (int seq = 1; seq <= 8; seq++) {
            for (int qi = 0; qi < 4; qi++) {
                CastProtocolLogic.OfferResult r = queues[qi].offerSharedVideo(
                    CastProtocolLogic.TYPE_DELTA, 0, 1, seq, 1, 1000, seq * 16666L, sharedDelta);
                check(r.enqueued && !r.dropped && !r.requestSync, "delta " + seq + " accepted on q" + qi);
                if (qi > 0) {
                    CastProtocolLogic.OutboundFrame f = queues[qi].poll();
                    check(f != null && f.payload == sharedDelta, "shared DELTA exact reference identity on q" + qi);
                }
            }
        }
        /* 9th DELTA overflows ONLY q[0]; q[1..3] accept cleanly with zero drops */
        CastProtocolLogic.OfferResult q0Ov = queues[0].offerSharedVideo(
            CastProtocolLogic.TYPE_DELTA, 0, 1, 9, 1, 1000, 9 * 16666L, sharedDelta);
        check(!q0Ov.enqueued && q0Ov.dropped && q0Ov.requestSync, "q0 overflows on 9th shared delta");
        check(queues[0].isWaitingForKey() && queues[0].droppedFrames() == 9L && queues[0].size() == 2,
            "q0 enters waitingForKey, purges deltas, preserves layout+CONFIG");
        for (int qi = 1; qi < 4; qi++) {
            CastProtocolLogic.OfferResult r = queues[qi].offerSharedVideo(
                CastProtocolLogic.TYPE_DELTA, 0, 1, 9, 1, 1000, 9 * 16666L, sharedDelta);
            check(r.enqueued && !r.dropped && !r.requestSync && queues[qi].droppedFrames() == 0L,
                "q" + qi + " unaffected by q0 overflow");
            CastProtocolLogic.OutboundFrame f = queues[qi].poll();
            check(f != null && f.payload == sharedDelta, "q" + qi + " polled 9th shared delta");
        }

        /* 10th DELTA dropped by q[0] without spamming requestSync, accepted by q[1..3] */
        CastProtocolLogic.OfferResult q0d10 = queues[0].offerSharedVideo(
            CastProtocolLogic.TYPE_DELTA, 0, 1, 10, 1, 1000, 10 * 16666L, sharedDelta);
        check(!q0d10.enqueued && q0d10.dropped && !q0d10.requestSync, "q0 drops 10th delta without resync spam");
        for (int qi = 1; qi < 4; qi++) {
            check(queues[qi].offerSharedVideo(
                CastProtocolLogic.TYPE_DELTA, 0, 1, 10, 1, 1000, 10 * 16666L, sharedDelta).enqueued,
                "q" + qi + " accepts 10th delta");
            queues[qi].poll();
        }

        /* Recovery KEY frame fanned out to all 4 queues: ONLY q[0] gets FLAG_DISCONTINUITY */
        CastProtocolLogic.OutboundFrame[] keyFrames = new CastProtocolLogic.OutboundFrame[4];
        for (int qi = 0; qi < 4; qi++) {
            CastProtocolLogic.OfferResult kr = queues[qi].offerSharedVideo(
                CastProtocolLogic.TYPE_KEY, 0, 1, 11, 2, 12000, 11 * 16666L, sharedKey);
            check(kr.enqueued && !kr.dropped && !queues[qi].isWaitingForKey(), "q" + qi + " accepts shared KEY");
        }
        /* Poll q[0]: preserved TEXT -> preserved CONFIG(sharedCfg) -> KEY(FLAG_DISCONTINUITY) */
        CastProtocolLogic.OutboundFrame q0Txt = queues[0].poll();
        CastProtocolLogic.OutboundFrame q0Cfg = queues[0].poll();
        keyFrames[0] = queues[0].poll();
        check(q0Txt != null && q0Txt.wsFirstByte == 0x81, "q0 preserved TEXT");
        check(q0Cfg != null && q0Cfg.payload == sharedCfg, "q0 preserved CONFIG ref");
        check(keyFrames[0] != null && keyFrames[0].payload == sharedKey, "q0 KEY zero-copy ref");
        CastProtocolLogic.BinaryHeader h0 = CastProtocolLogic.decodeBinaryHeader(
            keyFrames[0].header, 0, keyFrames[0].header.length);
        check(h0 != null && (h0.flags & CastProtocolLogic.FLAG_DISCONTINUITY) != 0,
            "q0 KEY stamped with FLAG_DISCONTINUITY");

        for (int qi = 1; qi < 4; qi++) {
            keyFrames[qi] = queues[qi].poll();
            check(keyFrames[qi] != null && keyFrames[qi].payload == sharedKey,
                "q" + qi + " KEY zero-copy ref matches sharedKey");
            check(keyFrames[qi].header != keyFrames[0].header,
                "q" + qi + " allocated independent 24B header");
            CastProtocolLogic.BinaryHeader hi = CastProtocolLogic.decodeBinaryHeader(
                keyFrames[qi].header, 0, keyFrames[qi].header.length);
            check(hi != null && (hi.flags & CastProtocolLogic.FLAG_DISCONTINUITY) == 0,
                "q" + qi + " KEY does NOT have FLAG_DISCONTINUITY");
            checkEq(0L, queues[qi].droppedFrames(), "q" + qi + " zero dropped frames");
        }

        /* Byte-cap overflow (>2 MiB) on qSlow only via offerSharedVideo */
        CastProtocolLogic.OutboundQueue qSlow = new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024);
        CastProtocolLogic.OutboundQueue qFast = new CastProtocolLogic.OutboundQueue(8, 2 * 1024 * 1024);
        byte[] huge = new byte[1_200_000];
        check(qSlow.offerSharedVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 1, 1, 1000, 1, huge).enqueued,
            "qSlow 1.2MB delta fits");
        check(qFast.offerSharedVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 1, 1, 1000, 1, huge).enqueued,
            "qFast 1.2MB delta fits");
        check(qFast.poll().payload == huge, "qFast drains 1.2MB delta zero-copy");
        CastProtocolLogic.OfferResult slowByteOv = qSlow.offerSharedVideo(
            CastProtocolLogic.TYPE_DELTA, 0, 1, 2, 1, 1000, 2, huge);
        check(!slowByteOv.enqueued && slowByteOv.dropped && slowByteOv.requestSync && qSlow.isWaitingForKey(),
            "qSlow byte-cap overflow triggers Drop-to-Next-IDR");
        check(qFast.offerSharedVideo(CastProtocolLogic.TYPE_DELTA, 0, 1, 2, 1, 1000, 2, huge).enqueued
            && qFast.droppedFrames() == 0L, "qFast unaffected by qSlow byte-cap overflow");

        /* 8. markWaitingForKey() for late-joining sessions */
        CastProtocolLogic.OutboundQueue qLate = new CastProtocolLogic.OutboundQueue();
        qLate.markWaitingForKey();
        check(qLate.isWaitingForKey(), "markWaitingForKey sets waitingForKey");
        CastProtocolLogic.OfferResult lateDelta = qLate.offerSharedVideo(
            CastProtocolLogic.TYPE_DELTA, 0, 1, 50, 1, 500, 50, sharedDelta);
        check(!lateDelta.enqueued && lateDelta.dropped && !lateDelta.requestSync && qLate.size() == 0,
            "late joiner drops leading DELTA cleanly without requesting sync");
        CastProtocolLogic.OfferResult lateKey = qLate.offerSharedVideo(
            CastProtocolLogic.TYPE_KEY, 0, 1, 51, 1, 5000, 51, sharedKey);
        check(lateKey.enqueued && !lateKey.dropped && !qLate.isWaitingForKey(),
            "late joiner resumes on fresh IDR");
        CastProtocolLogic.OutboundFrame lateKeyFrame = qLate.poll();
        check(lateKeyFrame != null && lateKeyFrame.payload == sharedKey, "late joiner receives shared KEY ref");
        CastProtocolLogic.BinaryHeader lateHdr = CastProtocolLogic.decodeBinaryHeader(
            lateKeyFrame.header, 0, lateKeyFrame.header.length);
        check(lateHdr != null && (lateHdr.flags & CastProtocolLogic.FLAG_DISCONTINUITY) == 0,
            "late joiner initial IDR does NOT stamp spurious FLAG_DISCONTINUITY");

        /* markWaitingForKey preserves already-pending discontinuity */
        qLate.onSlowWrite();
        qLate.markWaitingForKey();
        qLate.offerSharedVideo(CastProtocolLogic.TYPE_KEY, 0, 1, 52, 1, 5000, 52, sharedKey);
        CastProtocolLogic.OutboundFrame lateDiscKey = qLate.poll();
        CastProtocolLogic.BinaryHeader lateDiscHdr = CastProtocolLogic.decodeBinaryHeader(
            lateDiscKey.header, 0, lateDiscKey.header.length);
        check(lateDiscHdr != null && (lateDiscHdr.flags & CastProtocolLogic.FLAG_DISCONTINUITY) != 0,
            "markWaitingForKey preserves existing discontinuityPending");

        /* Invalid shared payload rejected cleanly */
        check(!qLate.offerSharedVideo(CastProtocolLogic.TYPE_KEY, 0, 1, 53, 1, 0, 53, null).enqueued,
            "null shared payload rejected");
        check(!qLate.offerSharedVideo(CastProtocolLogic.TYPE_KEY, 0, 1, 53, 1, 0, 53, new byte[0]).enqueued,
            "empty shared payload rejected");
        qLate.close();
        qLate.markWaitingForKey();
        check(!qLate.isWaitingForKey(), "markWaitingForKey on closed queue is no-op");
    }

    private static void testWorkspacesV13Protocol() {
        /* 1. Constants & protocol invariants */
        checkEq(1, CastProtocolLogic.PROTOCOL_VERSION, "v1.3 preserves PROTOCOL_VERSION=1");
        checkEq(24, CastProtocolLogic.BIN_HDR_LEN, "v1.3 preserves 24B binary header");
        checkEq(1, CastProtocolLogic.MIN_WORKSPACE, "MIN_WORKSPACE=1");
        checkEq(9, CastProtocolLogic.MAX_WORKSPACE, "MAX_WORKSPACE=9");
        checkEq(1, CastProtocolLogic.DEFAULT_WORKSPACE, "DEFAULT_WORKSPACE=1");
        checkEq(4, CastProtocolLogic.DEFAULT_WORKSPACE_PILLS, "DEFAULT_WORKSPACE_PILLS=4");

        /* 2. Workspace ID validation & normalization helpers */
        for (int ws = 1; ws <= 9; ws++) {
            check(CastProtocolLogic.isValidWorkspaceId(ws), "isValidWorkspaceId(" + ws + ") true");
            checkEq(ws, CastProtocolLogic.normalizeWorkspaceId(ws), "normalizeWorkspaceId(" + ws + ")");
            checkEq(ws, CastProtocolLogic.normalizeRequestedWorkspaceId(ws), "normalizeRequestedWorkspaceId(" + ws + ")");
        }
        for (int bad : new int[]{Integer.MIN_VALUE, -99, -1, 0, 10, 99, Integer.MAX_VALUE}) {
            check(!CastProtocolLogic.isValidWorkspaceId(bad), "isValidWorkspaceId(" + bad + ") false");
            checkEq(1, CastProtocolLogic.normalizeWorkspaceId(bad), "normalizeWorkspaceId(" + bad + ") -> 1");
            checkEq(0, CastProtocolLogic.normalizeRequestedWorkspaceId(bad), "normalizeRequestedWorkspaceId(" + bad + ") -> 0");
        }

        /* 3. Features & server_hello.ws */
        check(CastProtocolLogic.buildFeatures(false).contains("workspaces"), "base features include workspaces");
        check(CastProtocolLogic.buildFeatures(true).contains("workspaces"), "launcher features include workspaces");

        String shDef = CastProtocolLogic.buildServerHelloJson("atlas-h264", CastProtocolLogic.buildFeatures(false));
        check(shDef.contains("\"ws\":1}"), "2-arg buildServerHelloJson emits ws:1");
        CastProtocolLogic.ControlMessage shDefParsed = CastProtocolLogic.parseMessage(shDef);
        check(shDefParsed != null && "server_hello".equals(shDefParsed.t) && shDefParsed.v == 1
            && shDefParsed.ws == 1 && shDefParsed.hasWs && shDefParsed.features.contains("workspaces"),
            "2-arg server_hello roundtrip ws=1 + workspaces feature");

        String shWs4 = CastProtocolLogic.buildServerHelloJson("atlas-hevc", CastProtocolLogic.buildFeatures(true), 4);
        check(shWs4.contains("\"ws\":4}"), "3-arg buildServerHelloJson emits ws:4");
        CastProtocolLogic.ControlMessage shWs4Parsed = CastProtocolLogic.parseMessage(shWs4);
        check(shWs4Parsed != null && shWs4Parsed.ws == 4 && shWs4Parsed.hasWs
            && shWs4Parsed.features.contains("workspaces") && shWs4Parsed.features.contains("launcher"),
            "3-arg server_hello roundtrip ws=4");

        String shBadLow = CastProtocolLogic.buildServerHelloJson("atlas-h264", null, 0);
        check(shBadLow.contains("\"ws\":1}"), "3-arg buildServerHelloJson normalizes ws=0 -> 1");
        String shBadHigh = CastProtocolLogic.buildServerHelloJson("atlas-h264", null, 12);
        check(shBadHigh.contains("\"ws\":1}"), "3-arg buildServerHelloJson normalizes ws=12 -> 1");

        /* 4. buildLayoutJson emits wsViewers on root & ws on every tile (visible and culled) */
        CastAtlasLogic.AtlasLayout emptyLay = new CastAtlasLogic.AtlasLayout(
            1, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60, Collections.emptyList());
        String emptyJson = CastProtocolLogic.buildLayoutJson(emptyLay);
        check(emptyJson.contains("\"wsViewers\":[]"), "empty layout emits wsViewers:[]");
        check(CastProtocolLogic.parseMessage(emptyJson) != null, "empty layout with wsViewers parses cleanly");

        List<CastAtlasLogic.Tile> wsTiles = Arrays.asList(
            new CastAtlasLogic.Tile(1, 1, 0, 0, 1248, 1440, 1248, 1440, 120, "zed", "zed", 0, true, false, false, true, 2),
            new CastAtlasLogic.Tile(2, 1, 1312, 0, 1248, 1440, 1248, 1440, 120, "foot", "foot", 0, false, false, false, false, 5),
            new CastAtlasLogic.Tile(3, 0, 0, 0, 0, 0, 1248, 1440, 120, "bg", "firefox", 0, false, false, true, false, 9)
        );
        CastAtlasLogic.AtlasLayout wsLay = new CastAtlasLogic.AtlasLayout(
            7, 64, 1, CastProtocolLogic.CODEC_HEVC, 2560, 1440, 60, wsTiles, Arrays.asList(5, 2, 5));
        String wsLayJson = CastProtocolLogic.buildLayoutJson(wsLay);
        check(wsLayJson.contains("\"wsViewers\":[2,5,5]"), "layout emits sorted wsViewers with multiplicity");
        check(wsLayJson.contains("\"winId\":1,") && wsLayJson.contains("\"claimed\":true,\"ws\":2}"),
            "visible claimed tile emits ws:2");
        check(wsLayJson.contains("\"winId\":2,") && wsLayJson.contains("\"claimed\":false,\"ws\":5}"),
            "visible unclaimed tile emits ws:5");
        check(wsLayJson.contains("\"winId\":3,\"streamId\":0,\"x\":0,\"y\":0,\"w\":0,\"h\":0,")
            && wsLayJson.contains("\"claimed\":false,\"ws\":9}"),
            "culled tile emits ws:9");
        check(CastProtocolLogic.parseMessage(wsLayJson) != null, "multi-workspace layout parses cleanly");

        /* 5. ControlMessage defaults & parseMessage for ws / hasWs / hasVisible */
        CastProtocolLogic.ControlMessage defMsg = new CastProtocolLogic.ControlMessage();
        check(defMsg.ws == 0 && !defMsg.hasWs && !defMsg.hasVisible,
            "ControlMessage defaults ws=0, hasWs=false, hasVisible=false");

        CastProtocolLogic.ControlMessage chWs = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"clientId\":\"0123456789abcdef\","
                + "\"mode\":\"workspace\",\"ws\":3,\"profiles\":[\"atlas-h264\"]}");
        check(chWs != null && chWs.ws == 3 && chWs.hasWs && !chWs.hasVisible,
            "client_hello parses ws=3, hasWs=true, hasVisible=false");

        CastProtocolLogic.ControlMessage chNoWs = CastProtocolLogic.parseMessage(
            "{\"t\":\"client_hello\",\"v\":1,\"auth\":\"tok\",\"profiles\":[\"atlas-h264\"]}");
        check(chNoWs != null && chNoWs.ws == 0 && !chNoWs.hasWs && !chNoWs.hasVisible,
            "client_hello without ws has ws=0, hasWs=false");

        CastProtocolLogic.ControlMessage vpEmptyVis = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"dpr\":2,\"cols\":2,\"ws\":2,\"visible\":[]}");
        check(vpEmptyVis != null && "viewport".equals(vpEmptyVis.t)
            && vpEmptyVis.ws == 2 && vpEmptyVis.hasWs
            && vpEmptyVis.hasVisible && vpEmptyVis.visible.isEmpty(),
            "viewport with ws=2 and visible:[] sets hasVisible=true");

        CastProtocolLogic.ControlMessage vpNonEmptyVis = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"dpr\":2,\"cols\":2,\"ws\":9,\"visible\":[4,5]}");
        check(vpNonEmptyVis != null && vpNonEmptyVis.ws == 9 && vpNonEmptyVis.hasWs
            && vpNonEmptyVis.hasVisible && Arrays.asList(4, 5).equals(vpNonEmptyVis.visible),
            "viewport with ws=9 and visible:[4,5]");

        CastProtocolLogic.ControlMessage vpFilteredEmptyVis = CastProtocolLogic.parseMessage(
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"visible\":[0,-1,\"bad\"]}");
        check(vpFilteredEmptyVis != null && vpFilteredEmptyVis.hasVisible && vpFilteredEmptyVis.visible.isEmpty(),
            "viewport with visible array of invalid entries still sets hasVisible=true");

        for (String badVis : new String[]{
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900}",
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"visible\":null}",
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"visible\":123}",
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"visible\":\"1\"}",
            "{\"t\":\"viewport\",\"w\":1440,\"h\":900,\"visible\":{}}"
        }) {
            CastProtocolLogic.ControlMessage bv = CastProtocolLogic.parseMessage(badVis);
            check(bv != null && !bv.hasVisible && bv.visible.isEmpty(),
                "absent/non-array visible keeps hasVisible=false: " + badVis);
        }

        CastProtocolLogic.ControlMessage launchWs = CastProtocolLogic.parseMessage(
            "{\"t\":\"app_launch\",\"instId\":\"dev-1\",\"appKey\":\"dev.zed.Zed.desktop\",\"ws\":5}");
        check(launchWs != null && "app_launch".equals(launchWs.t)
            && "dev-1".equals(launchWs.instId) && "dev.zed.Zed.desktop".equals(launchWs.appKey)
            && launchWs.ws == 5 && launchWs.hasWs,
            "app_launch parses ws=5");

        CastProtocolLogic.ControlMessage moveWs = CastProtocolLogic.parseMessage(
            "{\"t\":\"win_ctrl\",\"winId\":7,\"op\":\"move_ws\",\"ws\":4}");
        check(moveWs != null && "win_ctrl".equals(moveWs.t) && moveWs.winId == 7
            && "move_ws".equals(moveWs.op) && moveWs.ws == 4 && moveWs.hasWs,
            "win_ctrl(op=move_ws, ws=4) parses cleanly");

        /* Out-of-range, overflow, float, and non-numeric ws values degrade safely to ws=0, hasWs=false */
        for (String badWsJson : new String[]{
            "{\"t\":\"viewport\",\"ws\":0}",
            "{\"t\":\"viewport\",\"ws\":-1}",
            "{\"t\":\"viewport\",\"ws\":10}",
            "{\"t\":\"viewport\",\"ws\":4294967298}",
            "{\"t\":\"viewport\",\"ws\":2.5}",
            "{\"t\":\"viewport\",\"ws\":\"3\"}",
            "{\"t\":\"viewport\",\"ws\":null}",
            "{\"t\":\"viewport\",\"ws\":true}",
            "{\"t\":\"viewport\",\"ws\":[2]}",
            "{\"t\":\"viewport\",\"ws\":{\"id\":2}}"
        }) {
            CastProtocolLogic.ControlMessage bw = CastProtocolLogic.parseMessage(badWsJson);
            check(bw != null && bw.ws == 0 && !bw.hasWs,
                "invalid/out-of-range ws yields ws=0, hasWs=false: " + badWsJson);
        }
    }

    public static void main(String[] args) throws Exception {
        testBinaryHeaders();
        testOriginChecks();
        testSelectBestLanIpv4();
        testAuthWsAndProfileNegotiation();
        testControlMessages();
        testV11ExtensionsAndLauncherPolicy();
        testPointerLockWireProtocol();
        testOutboundQueueDropToNextIdr();
        testExternalVectorsFileIfPresent();
        testImeRoutingPlan();
        testDropAndImageClipboardSideChannel();
        testFanOutV12ProtocolAndSharedQueue();
        testWorkspacesV13Protocol();
        System.out.println("CastProtocolLogicTest: all " + passed + " checks passed");
    }
}
