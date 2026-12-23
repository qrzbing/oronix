package today.honkai.oronix.platform;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.display.WaylandWindowRegistry;

/**
 * W7 single-window hardware cast probe server:
 * Wayland AHB -> lazy EGL/GLES2 flattener -> MediaCodec (1080p60 AVC/HEVC)
 * -> 127.0.0.1 HTTP/WebSocket (128-bit token + Origin check).
 */
public final class CastProbeServer {
    public static final String TAG = "OronixCast";
    public static final int DEFAULT_PORT = 18765;
    public static final int DEFAULT_WIDTH = 1920;
    public static final int DEFAULT_HEIGHT = 1080;
    public static final int DEFAULT_FPS = 60;
    public static final int DEFAULT_BITRATE = 12_000_000;

    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int TYPE_CONFIG = 0x01;
    private static final int TYPE_KEY = 0x02;
    private static final int TYPE_DELTA = 0x03;
    private static final int HDR_LEN = 25;

    private static final Object INST_LOCK = new Object();
    private static CastProbeServer active;

    private final AssetManager assets;
    private final int winId;
    private final int width;
    private final int height;
    private final int fps;
    private final int bitrate;
    private final String codecName;
    private final String token;
    private final byte[] tokenBytes;
    private final ServerSocket server;
    private final MediaCodec codec;
    private final Surface inputSurface;
    private final Thread acceptThread;
    private final Thread drainThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean running = true;

    private final Object clientLock = new Object();
    private Socket activeWsSock;
    private OutputStream activeWsOut;
    private byte[] cachedConfig;
    private byte[] cachedKeyframe;
    private long cachedKeySeq;
    private long cachedKeyPtsUs;
    private long cachedKeyDoneUs;

    private volatile long encodedFrames;
    private volatile double lastFps;
    private volatile double lastKbps;
    private volatile double lastEncLatMs;

    private final WaylandServer.WindowListener winListener = new WaylandServer.WindowListener() {
        @Override public void onWindowOpened(int id, String title, String appId, String instanceId) {}
        @Override public void onWindowClosed(int id) {
            if (id == winId) {
                logInfo("Target window #" + id + " closed; stopping cast probe");
                Thread t = new Thread(CastProbeServer::stop, "CastProbe-AutoStop");
                t.setDaemon(true);
                t.start();
            }
        }
    };

    public static boolean start(Context ctx, int reqWinId, int reqW, int reqH,
                                int reqFps, int reqBitrate, String reqCodec, int reqPort) {
        stop();
        if (!WaylandServer.isRunning()) {
            logWarn("Cannot start cast probe: WaylandServer is not running");
            return false;
        }
        int wid = reqWinId > 0 ? reqWinId : WaylandServer.firstWindowId();
        if (wid <= 0) {
            logWarn("Cannot start cast probe: no mapped Wayland window found");
            return false;
        }
        int w = alignEven(clamp(reqW > 0 ? reqW : DEFAULT_WIDTH, 320, 3840));
        int h = alignEven(clamp(reqH > 0 ? reqH : DEFAULT_HEIGHT, 240, 2160));
        int f = clamp(reqFps > 0 ? reqFps : DEFAULT_FPS, 15, 120);
        int br = clamp(reqBitrate > 0 ? reqBitrate : DEFAULT_BITRATE, 500_000, 60_000_000);
        boolean isHevc = reqCodec != null && (reqCodec.equalsIgnoreCase("hevc")
            || reqCodec.equalsIgnoreCase("h265") || reqCodec.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_HEVC));
        String cName = isHevc ? "hevc" : "avc";
        String mime = isHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        int port = (reqPort >= 0 && reqPort <= 65535) ? reqPort : DEFAULT_PORT;

        MediaCodec mc = null;
        Surface surf = null;
        ServerSocket ss = null;
        try {
            mc = MediaCodec.createEncoderByType(mime);
            configureEncoder(mc, mime, w, h, f, br);
            surf = mc.createInputSurface();
            mc.start();

            ss = bindLoopback(port);
            CastProbeServer srv = new CastProbeServer(ctx.getAssets(), wid, w, h, f, br, cName, ss, mc, surf);
            synchronized (INST_LOCK) {
                active = srv;
            }
            WaylandWindowRegistry.setStreamingWinId(wid);
            if (!WaylandServer.attachStreamSurface(wid, surf, w, h, f)) {
                logWarn("nativeAttachStreamSurface failed for win=" + wid);
                stop();
                return false;
            }
            WaylandServer.addWindowListener(srv.winListener);
            srv.startThreads();
            logInfo("Started win=" + wid + " " + cName + " " + w + "x" + h + "@" + f
                + " bitrate=" + br + " url=" + srv.pageUrl() + " ws=" + srv.wsUrl());
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start cast probe", t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "cast-probe",
                "Failed to start cast probe: " + t.getMessage());
            WaylandWindowRegistry.setStreamingWinId(-1);
            if (ss != null) { try { ss.close(); } catch (IOException ignored) {} }
            if (mc != null) {
                try { mc.stop(); } catch (Throwable ignored) {}
                try { mc.release(); } catch (Throwable ignored) {}
            }
            if (surf != null) { try { surf.release(); } catch (Throwable ignored) {} }
            return false;
        }
    }

    public static void stop() {
        CastProbeServer prev;
        synchronized (INST_LOCK) {
            prev = active;
            active = null;
        }
        if (prev != null) prev.close();
    }

    public static void logStatus() {
        CastProbeServer cur;
        synchronized (INST_LOCK) { cur = active; }
        if (cur == null) {
            logInfo("Status: idle");
            return;
        }
        long sub = WaylandServer.streamSubmittedCount(cur.winId);
        logInfo(String.format(Locale.US,
            "Status: win=%d %s %dx%d@%d submitted=%d encoded=%d fps=%.1f kbps=%.0f encLatMs=%.2f url=%s",
            cur.winId, cur.codecName, cur.width, cur.height, cur.fps,
            sub, cur.encodedFrames, cur.lastFps, cur.lastKbps, cur.lastEncLatMs, cur.pageUrl()));
    }

    private CastProbeServer(AssetManager assets, int winId, int width, int height, int fps, int bitrate,
                            String codecName, ServerSocket server, MediaCodec codec, Surface inputSurface) {
        this.assets = assets;
        this.winId = winId;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
        this.codecName = codecName;
        this.server = server;
        this.codec = codec;
        this.inputSurface = inputSurface;

        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        this.token = sb.toString();
        this.tokenBytes = ("token=" + this.token).getBytes(StandardCharsets.US_ASCII);

        this.acceptThread = new Thread(this::acceptLoop, "CastProbe-Accept");
        this.acceptThread.setDaemon(true);
        this.drainThread = new Thread(this::drainLoop, "CastProbe-EncDrain");
        this.drainThread.setDaemon(true);
    }

    private void startThreads() {
        acceptThread.start();
        drainThread.start();
    }

    private String pageUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/?token=" + token;
    }

    private String wsUrl() {
        return "ws://127.0.0.1:" + server.getLocalPort() + "/ws?token=" + token;
    }

    private void close() {
        if (!closed.compareAndSet(false, true)) return;
        running = false;
        WaylandServer.removeWindowListener(winListener);
        WaylandWindowRegistry.setStreamingWinId(-1);
        try { server.close(); } catch (IOException ignored) {}
        synchronized (clientLock) {
            if (activeWsSock != null) {
                try { activeWsSock.close(); } catch (IOException ignored) {}
                activeWsSock = null;
                activeWsOut = null;
            }
        }
        /* Detach EGL/GLES2 stream BEFORE stopping MediaCodec or releasing inputSurface. */
        WaylandServer.detachStreamSurface(winId);
        try { drainThread.join(500); } catch (InterruptedException ignored) {}
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
        try { inputSurface.release(); } catch (Throwable ignored) {}
        WaylandServer.reattachLocalWindow(winId);
        logInfo("Stopped win=" + winId + " (encoded=" + encodedFrames + ")");
    }

    private static void configureEncoder(MediaCodec mc, String mime, int w, int h, int fps, int bitrate) {
        MediaFormat fmt = makeFormat(mime, w, h, fps, bitrate, true);
        try {
            mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (RuntimeException first) {
            /* Fallback for API 29 OEM codecs that reject KEY_LATENCY. */
            MediaFormat fb = makeFormat(mime, w, h, fps, bitrate, false);
            mc.configure(fb, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
    }

    private static MediaFormat makeFormat(String mime, int w, int h, int fps, int bitrate, boolean withLatency) {
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (withLatency) {
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
            fmt.setInteger("latency", 1);
        }
        return fmt;
    }

    private static ServerSocket bindLoopback(int port) throws IOException {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        if (port > 0) {
            try {
                return new ServerSocket(port, 8, lo);
            } catch (IOException busy) {
                logWarn("Port " + port + " busy (" + busy.getMessage() + "); falling back to ephemeral port");
            }
        }
        return new ServerSocket(0, 8, lo);
    }

    private void requestSyncFrame() {
        if (!running) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        } catch (Throwable ignored) {}
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] tmp = new byte[65536];
        long statsWindowStartNs = System.nanoTime();
        long winFrames = 0;
        long winBytes = 0;
        long winLatUsSum = 0;
        long winLatSamples = 0;

        while (running) {
            int idx;
            try {
                idx = codec.dequeueOutputBuffer(info, 20_000L);
            } catch (IllegalStateException e) {
                if (running) logWarn("Encoder dequeue aborted: " + e.getMessage());
                break;
            }
            if (idx >= 0) {
                long encDoneUs = System.nanoTime() / 1000L;
                int size = info.size;
                int flags = info.flags;
                long ptsUs = info.presentationTimeUs;
                if (size > 0) {
                    if (size > tmp.length) tmp = new byte[Math.max(size, tmp.length * 2)];
                    ByteBuffer bb = codec.getOutputBuffer(idx);
                    if (bb != null) {
                        bb.position(info.offset);
                        bb.limit(info.offset + size);
                        bb.get(tmp, 0, size);
                    } else {
                        size = 0;
                    }
                }
                try {
                    codec.releaseOutputBuffer(idx, false);
                } catch (IllegalStateException ignored) {
                    break;
                }
                if (size > 0) {
                    boolean isConfig = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (isConfig) {
                        byte[] cfg = Arrays.copyOf(tmp, size);
                        synchronized (clientLock) {
                            cachedConfig = cfg;
                        }
                        sendBinaryPacket(TYPE_CONFIG, 0L, 0L, encDoneUs, cfg, 0, cfg.length);
                    } else {
                        long seq = ++encodedFrames;
                        winFrames++;
                        winBytes += size;
                        long latUs = encDoneUs - ptsUs;
                        if (latUs >= 0L && latUs < 5_000_000L) {
                            winLatUsSum += latUs;
                            winLatSamples++;
                        }
                        if (isKey) {
                            byte[] kf = Arrays.copyOf(tmp, size);
                            synchronized (clientLock) {
                                cachedKeyframe = kf;
                                cachedKeySeq = seq;
                                cachedKeyPtsUs = ptsUs;
                                cachedKeyDoneUs = encDoneUs;
                            }
                        }
                        sendBinaryPacket(isKey ? TYPE_KEY : TYPE_DELTA, seq, ptsUs, encDoneUs, tmp, 0, size);
                    }
                }
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    captureCsdFromFormat(codec.getOutputFormat());
                } catch (Throwable ignored) {}
            }

            long nowNs = System.nanoTime();
            long dtNs = nowNs - statsWindowStartNs;
            if (dtNs >= 1_000_000_000L) {
                double dtSec = dtNs / 1_000_000_000.0;
                double curFps = winFrames / dtSec;
                double curKbps = (winBytes * 8.0 / 1000.0) / dtSec;
                double curLatMs = winLatSamples > 0 ? (winLatUsSum / (double) winLatSamples) / 1000.0 : 0.0;
                lastFps = curFps;
                lastKbps = curKbps;
                lastEncLatMs = curLatMs;
                long sub = WaylandServer.streamSubmittedCount(winId);
                String statsJson = String.format(Locale.US,
                    "{\"type\":\"stats\",\"submitted\":%d,\"encoded\":%d,\"fps\":%.2f,\"kbps\":%.1f,\"encLatMs\":%.2f}",
                    sub, encodedFrames, curFps, curKbps, curLatMs);
                sendTextMessage(statsJson);
                statsWindowStartNs = nowNs;
                winFrames = 0;
                winBytes = 0;
                winLatUsSum = 0;
                winLatSamples = 0;
            }
        }
    }

    private void captureCsdFromFormat(MediaFormat fmt) {
        if (fmt == null) return;
        ByteBuffer csd0 = fmt.getByteBuffer("csd-0");
        ByteBuffer csd1 = fmt.getByteBuffer("csd-1");
        if (csd0 == null && csd1 == null) return;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (csd0 != null) {
            ByteBuffer dup = csd0.duplicate();
            byte[] b = new byte[dup.remaining()];
            dup.get(b);
            baos.write(b, 0, b.length);
        }
        if (csd1 != null) {
            ByteBuffer dup = csd1.duplicate();
            byte[] b = new byte[dup.remaining()];
            dup.get(b);
            baos.write(b, 0, b.length);
        }
        byte[] cfg = baos.toByteArray();
        if (cfg.length > 0) {
            boolean sendNow;
            synchronized (clientLock) {
                sendNow = (cachedConfig == null);
                cachedConfig = cfg;
            }
            if (sendNow) {
                sendBinaryPacket(TYPE_CONFIG, 0L, 0L, System.nanoTime() / 1000L, cfg, 0, cfg.length);
            }
        }
    }

    private void sendBinaryPacket(int type, long seq, long ptsUs, long encDoneUs,
                                  byte[] payload, int off, int len) {
        synchronized (clientLock) {
            if (activeWsOut == null) return;
            try {
                byte[] hdr = new byte[HDR_LEN];
                hdr[0] = (byte) type;
                putLongBE(hdr, 1, seq);
                putLongBE(hdr, 9, ptsUs);
                putLongBE(hdr, 17, encDoneUs);
                writeWsFrame2(activeWsOut, 0x82, hdr, 0, HDR_LEN, payload, off, len);
            } catch (IOException e) {
                dropActiveClientLocked();
            }
        }
    }

    private void sendTextMessage(String json) {
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        synchronized (clientLock) {
            if (activeWsOut == null) return;
            try {
                writeWsFrame2(activeWsOut, 0x81, data, 0, data.length, null, 0, 0);
            } catch (IOException e) {
                dropActiveClientLocked();
            }
        }
    }

    private void dropActiveClientLocked() {
        if (activeWsSock != null) {
            try { activeWsSock.close(); } catch (IOException ignored) {}
            activeWsSock = null;
            activeWsOut = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = server.accept();
                sock.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleClient(sock), "CastProbe-Client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket sock) {
        try {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String reqLine = readLine(in);
            if (reqLine == null) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String rawTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            boolean duplicateOrigin = false;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim().toLowerCase(Locale.US);
                    String v = line.substring(c + 1).trim();
                    if ("origin".equals(k) && headers.containsKey(k)) duplicateOrigin = true;
                    headers.put(k, v);
                }
            }

            String path = rawTarget;
            String query = "";
            int q = rawTarget.indexOf('?');
            if (q >= 0) {
                path = rawTarget.substring(0, q);
                query = rawTarget.substring(q + 1);
            }

            if ("/ws".equals(path)) {
                if (!hasValidToken(query)
                        || duplicateOrigin
                        || !DiagnosticsLogic.isAllowedTermWsOrigin(headers.get("origin"), server.getLocalPort())) {
                    sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String key = headers.get("sec-websocket-key");
                if (key == null) return;
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + computeWsAccept(key) + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String hello = String.format(Locale.US,
                    "{\"type\":\"hello\",\"codec\":\"%s\",\"width\":%d,\"height\":%d,\"fps\":%d,\"winId\":%d}",
                    codecName, width, height, fps, winId);
                byte[] helloBytes = hello.getBytes(StandardCharsets.UTF_8);

                synchronized (clientLock) {
                    if (activeWsSock != null) {
                        try { activeWsSock.close(); } catch (IOException ignored) {}
                    }
                    activeWsSock = sock;
                    activeWsOut = out;
                    writeWsFrame2(out, 0x81, helloBytes, 0, helloBytes.length, null, 0, 0);
                    if (cachedConfig != null && cachedConfig.length > 0) {
                        byte[] hdr = new byte[HDR_LEN];
                        hdr[0] = (byte) TYPE_CONFIG;
                        putLongBE(hdr, 17, System.nanoTime() / 1000L);
                        writeWsFrame2(out, 0x82, hdr, 0, HDR_LEN, cachedConfig, 0, cachedConfig.length);
                    }
                    if (cachedKeyframe != null && cachedKeyframe.length > 0) {
                        byte[] hdr = new byte[HDR_LEN];
                        hdr[0] = (byte) TYPE_KEY;
                        putLongBE(hdr, 1, cachedKeySeq);
                        putLongBE(hdr, 9, cachedKeyPtsUs);
                        putLongBE(hdr, 17, cachedKeyDoneUs);
                        writeWsFrame2(out, 0x82, hdr, 0, HDR_LEN, cachedKeyframe, 0, cachedKeyframe.length);
                    }
                }
                requestSyncFrame();
                wsReadLoop(in, out);
                return;
            }

            if ("/".equals(path) || "/index.html".equals(path)) {
                if (!hasValidToken(query)) {
                    sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                serveViewerHtml(out);
            } else {
                sendHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        } finally {
            synchronized (clientLock) {
                if (activeWsSock == sock) {
                    activeWsSock = null;
                    activeWsOut = null;
                }
            }
            try { sock.close(); } catch (IOException ignored2) {}
        }
    }

    private void wsReadLoop(InputStream in, OutputStream out) throws IOException {
        while (running) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            int opcode = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                int hi = in.read(), lo = in.read();
                if (hi < 0 || lo < 0) break;
                len = ((hi & 0xff) << 8) | (lo & 0xff);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int v = in.read();
                    if (v < 0) return;
                    len = (len << 8) | (v & 0xff);
                }
            }
            if (len > 65536) break;
            byte[] mask = new byte[4];
            if (masked && !readExact(in, mask, 4)) break;
            byte[] payload = new byte[(int) len];
            if (len > 0 && !readExact(in, payload, (int) len)) break;
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            if (opcode == 0x8) break;
            if (opcode == 0x9) {
                synchronized (clientLock) {
                    if (activeWsOut == out) {
                        writeWsFrame2(out, 0x8A, payload, 0, payload.length, null, 0, 0);
                    }
                }
                continue;
            }
            if (opcode == 0x1 && payload.length > 0) {
                handleClientJson(new String(payload, StandardCharsets.UTF_8));
            }
        }
    }

    private void handleClientJson(String msg) {
        if (msg.contains("\"keyframe\"")) {
            requestSyncFrame();
        } else if (msg.contains("\"ping\"")) {
            String tVal = extractJsonNumber(msg, "\"t\"");
            long serverUs = System.nanoTime() / 1000L;
            sendTextMessage("{\"type\":\"pong\",\"t\":" + tVal + ",\"serverUs\":" + serverUs + "}");
        }
    }

    private static String extractJsonNumber(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return "0";
        int colon = json.indexOf(':', idx + key.length());
        if (colon < 0) return "0";
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        int start = i;
        while (i < json.length()) {
            char c = json.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == '+' || c == 'e' || c == 'E') i++;
            else break;
        }
        if (i <= start) return "0";
        String tok = json.substring(start, i);
        try {
            Double.parseDouble(tok);
            return tok;
        } catch (NumberFormatException e) {
            return "0";
        }
    }

    private void serveViewerHtml(OutputStream out) throws IOException {
        try (InputStream is = assets.open("cast-probe/index.html")) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            sendHttp(out, 200, "text/html; charset=utf-8", baos.toByteArray());
        } catch (IOException missing) {
            byte[] fb = "<!doctype html><pre>cast-probe/index.html missing</pre>".getBytes(StandardCharsets.UTF_8);
            sendHttp(out, 404, "text/html; charset=utf-8", fb);
        }
    }

    private boolean hasValidToken(String query) {
        if (query == null || query.isEmpty()) return false;
        for (String part : query.split("&")) {
            if (MessageDigest.isEqual(tokenBytes, part.getBytes(StandardCharsets.US_ASCII))) return true;
        }
        return false;
    }

    private static void writeWsFrame2(OutputStream out, int headerByte,
                                      byte[] p1, int off1, int len1,
                                      byte[] p2, int off2, int len2) throws IOException {
        int total = len1 + len2;
        byte[] hdr;
        if (total < 126) {
            hdr = new byte[]{ (byte) headerByte, (byte) total };
        } else if (total <= 65535) {
            hdr = new byte[]{ (byte) headerByte, 126, (byte) ((total >> 8) & 0xff), (byte) (total & 0xff) };
        } else {
            hdr = new byte[10];
            hdr[0] = (byte) headerByte;
            hdr[1] = 127;
            putLongBE(hdr, 2, total);
        }
        out.write(hdr);
        if (len1 > 0) out.write(p1, off1, len1);
        if (len2 > 0) out.write(p2, off2, len2);
        out.flush();
    }

    private static void putLongBE(byte[] b, int off, long v) {
        b[off]     = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    private static void sendHttp(OutputStream out, int code, String mime, byte[] body) throws IOException {
        String status = code == 200 ? "OK" : (code == 403 ? "Forbidden" : "Not Found");
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
            + "Content-Type: " + mime + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String computeWsAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.encodeToString(sha1.digest((key + WS_MAGIC).getBytes(StandardCharsets.US_ASCII)), Base64.NO_WRAP);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 8192) throw new IOException("Header line too long");
        }
        if (b < 0 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private static boolean readExact(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int alignEven(int v) {
        return Math.max(2, v & ~1);
    }

    private static void logInfo(String msg) {
        Log.i(TAG, msg);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "cast-probe", msg);
    }

    private static void logWarn(String msg) {
        Log.w(TAG, msg);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "cast-probe", msg);
    }
}
