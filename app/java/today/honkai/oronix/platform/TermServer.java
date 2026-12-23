package today.honkai.oronix.platform;

import android.content.res.AssetManager;
import android.util.Base64;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.PtyBridge;

/**
 * Localhost-only HTTP + RFC 6455 WebSocket server bridging offline xterm.js in WebView to a PTY fd.
 */
final class TermServer {
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int SCROLLBACK_CAP = 65536;

    private final AssetManager assets;
    private final int ptyFd;
    private final String token;
    private final ServerSocket server;
    private final byte[] scrollback = new byte[SCROLLBACK_CAP];
    private int scrollLen = 0;

    private volatile boolean running = true;
    private volatile Runnable onExit;
    private final AtomicBoolean exitFired = new AtomicBoolean(false);
    private final Object clientLock = new Object();
    private OutputStream activeWsOut;
    private Socket activeWsSock;

    TermServer(AssetManager assets, int ptyFd) throws IOException {
        this.assets = assets;
        this.ptyFd = ptyFd;
        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        this.token = sb.toString();
        this.server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));

        Thread acceptThread = new Thread(this::acceptLoop, "TermServer-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        Thread ptyThread = new Thread(this::ptyReadLoop, "TermServer-PtyRead");
        ptyThread.setDaemon(true);
        ptyThread.start();
    }

    void setOnExit(Runnable r) {
        this.onExit = r;
        if (!running && r != null) fireOnExit();
    }

    private void fireOnExit() {
        if (!exitFired.compareAndSet(false, true)) return;
        Runnable cb = onExit;
        if (cb != null) cb.run();
    }

    boolean isRunning() {
        return running;
    }

    String pageUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/?token=" + token;
    }

    void close() {
        running = false;
        try { server.close(); } catch (IOException ignored) {}
        synchronized (clientLock) {
            if (activeWsSock != null) {
                try { activeWsSock.close(); } catch (IOException ignored) {}
                activeWsSock = null;
                activeWsOut = null;
            }
        }
        fireOnExit();
    }

    private void ptyReadLoop() {
        byte[] buf = new byte[8192];
        while (running) {
            int n = PtyBridge.readFd(ptyFd, buf);
            if (n <= 0) break;
            ReliabilityMonitor.sampleIfStale(null);
            appendScrollback(buf, n);
            synchronized (clientLock) {
                if (activeWsOut != null) {
                    try {
                        writeWsFrame(activeWsOut, 0x82, buf, 0, n);
                    } catch (IOException e) {
                        try { activeWsSock.close(); } catch (IOException ignored) {}
                        activeWsSock = null;
                        activeWsOut = null;
                    }
                }
            }
        }
        running = false;
        synchronized (clientLock) {
            if (activeWsSock != null) {
                try { activeWsSock.close(); } catch (IOException ignored) {}
                activeWsSock = null;
                activeWsOut = null;
            }
        }
        fireOnExit();
    }

    private synchronized void appendScrollback(byte[] src, int n) {
        if (n >= SCROLLBACK_CAP) {
            System.arraycopy(src, n - SCROLLBACK_CAP, scrollback, 0, SCROLLBACK_CAP);
            scrollLen = SCROLLBACK_CAP;
            return;
        }
        if (scrollLen + n > SCROLLBACK_CAP) {
            int drop = scrollLen + n - SCROLLBACK_CAP;
            System.arraycopy(scrollback, drop, scrollback, 0, scrollLen - drop);
            scrollLen -= drop;
        }
        System.arraycopy(src, 0, scrollback, scrollLen, n);
        scrollLen += n;
    }

    private synchronized byte[] snapshotScrollback() {
        byte[] copy = new byte[scrollLen];
        System.arraycopy(scrollback, 0, copy, 0, scrollLen);
        return copy;
    }

    synchronized String recentTextTail(int maxBytes) {
        if (scrollLen <= 0 || maxBytes <= 0) return "";
        int len = Math.min(scrollLen, maxBytes);
        return new String(scrollback, scrollLen - len, len, StandardCharsets.UTF_8);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = server.accept();
                sock.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleClient(sock), "TermServer-Client");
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
                    if ("origin".equals(k) && headers.containsKey(k)) {
                        duplicateOrigin = true;
                    }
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
                String accept = computeWsAccept(key);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                synchronized (clientLock) {
                    if (activeWsSock != null) {
                        try { activeWsSock.close(); } catch (IOException ignored) {}
                    }
                    activeWsSock = sock;
                    activeWsOut = out;
                    byte[] snap = snapshotScrollback();
                    if (snap.length > 0) writeWsFrame(out, 0x82, snap, 0, snap.length);
                }
                wsReadLoop(in, out);
                return;
            }

            if ("/".equals(path) || "/index.html".equals(path)) {
                if (!hasValidToken(query)) {
                    sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                serveAsset(out, "term/index.html", "text/html; charset=utf-8");
            } else if ("/xterm.min.js".equals(path)) {
                serveAsset(out, "term/xterm.min.js", "application/javascript");
            } else if ("/addon-fit.min.js".equals(path)) {
                serveAsset(out, "term/addon-fit.min.js", "application/javascript");
            } else if ("/xterm.css".equals(path)) {
                serveAsset(out, "term/xterm.css", "text/css");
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
                int h = in.read(), l = in.read();
                if (h < 0 || l < 0) break;
                len = ((h & 0xff) << 8) | (l & 0xff);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int v = in.read();
                    if (v < 0) return;
                    len = (len << 8) | (v & 0xff);
                }
            }
            if (len > 1024 * 1024) break;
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
                    writeWsFrame(out, 0x8A, payload, 0, payload.length);
                }
                continue;
            }
            if ((opcode == 0x1 || opcode == 0x2) && payload.length >= 1) {
                byte kind = payload[0];
                if (kind == 0 && payload.length > 1) {
                    byte[] data = new byte[payload.length - 1];
                    System.arraycopy(payload, 1, data, 0, data.length);
                    PtyBridge.writeFd(ptyFd, data, data.length);
                } else if (kind == 1 && payload.length > 1) {
                    String s = new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8);
                    int comma = s.indexOf(',');
                    if (comma > 0) {
                        try {
                            int cols = Integer.parseInt(s.substring(0, comma).trim());
                            int rows = Integer.parseInt(s.substring(comma + 1).trim());
                            PtyBridge.setWinsize(ptyFd, cols, rows);
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        }
    }

    private static void writeWsFrame(OutputStream out, int headerByte, byte[] data, int off, int len) throws IOException {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream(10);
        hdr.write(headerByte);
        if (len < 126) {
            hdr.write(len);
        } else if (len <= 65535) {
            hdr.write(126);
            hdr.write((len >> 8) & 0xff);
            hdr.write(len & 0xff);
        } else {
            hdr.write(127);
            for (int i = 7; i >= 0; i--) hdr.write((int) (((long) len >> (i * 8)) & 0xff));
        }
        out.write(hdr.toByteArray());
        if (len > 0) out.write(data, off, len);
        out.flush();
    }

    private void serveAsset(OutputStream out, String assetPath, String mime) throws IOException {
        try (InputStream is = assets.open(assetPath)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            sendHttp(out, 200, mime, baos.toByteArray());
        }
    }

    private boolean hasValidToken(String query) {
        if (query == null || query.isEmpty()) return false;
        String expected = "token=" + token;
        for (String part : query.split("&")) {
            if (expected.equals(part)) return true;
        }
        return false;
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
            byte[] hash = sha1.digest((key + WS_MAGIC).getBytes(StandardCharsets.US_ASCII));
            return Base64.encodeToString(hash, Base64.NO_WRAP);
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
}
