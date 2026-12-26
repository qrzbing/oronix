package today.honkai.oronix.core;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.platform.ReliabilityMonitor;

/**
 * HTTP redirect handling, ETag conditional requests, streaming downloads, proxy parsing,
 * and cooperative operation cancellation tokens.
 */
public final class HttpClient {
    private HttpClient() {}

    public static class CancelledException extends IOException {
        public CancelledException() { super(I18n.t(S.distro_err_cancelled)); }
    }

    public static class CancelToken {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicInteger pid = new AtomicInteger(-1);
        public final AtomicReference<HttpURLConnection> conn = new AtomicReference<>();

        public boolean isCancelled() { return cancelled.get(); }

        CancelledException newCancelledException() {
            return new CancelledException();
        }

        public void check() throws CancelledException {
            if (cancelled.get()) throw newCancelledException();
        }

        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            int p = pid.getAndSet(-1);
            HttpURLConnection c = conn.getAndSet(null);
            if (p <= 0 && c == null) return;
            Thread t = new Thread(() -> {
                if (p > 0) {
                    ReliabilityMonitor.markUserKilledPid(p);
                    PtyBridge.killGroup(p, false);
                }
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }, "CancelOronixOp");
            t.setDaemon(true);
            t.start();
        }
    }

    public static class HttpStatusException extends IOException {
        public final int statusCode;

        public HttpStatusException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }

    static class RateLimitException extends IOException {
        final int httpCode;
        final long waitSeconds;

        RateLimitException(int httpCode, long waitSeconds, String message) {
            super(message);
            this.httpCode = httpCode;
            this.waitSeconds = waitSeconds;
        }
    }

    public static class FetchTextResult {
        public final boolean notModified;
        public final String body;
        public final String etag;

        public FetchTextResult(boolean notModified, String body, String etag) {
            this.notModified = notModified;
            this.body = body != null ? body : "";
            this.etag = etag != null ? etag : "";
        }
    }

    public static final class PostResult {
        public final int code;
        public final String body;

        public PostResult(int code, String body) {
            this.code = code;
            this.body = body != null ? body : "";
        }
    }

    public interface DlProgress { void onBytes(long done, long total); }
    public interface StreamConsumer { void accept(InputStream in) throws IOException; }

    /** Returns null when unset so URL.openConnection() honors Android's system/Wi-Fi proxy. */
    public static Proxy parseProxy(String spec) {
        if (spec == null || spec.trim().isEmpty()) return null;
        String s = spec.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return null;
        try {
            return new Proxy(Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1))));
        } catch (Throwable e) {
            return null;
        }
    }

    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, CancelToken cancel) throws IOException {
        return openFollowingRedirects(ctx, urlStr, proxy, accept, null, null, 15000, cancel);
    }

    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, CancelToken cancel) throws IOException {
        return openFollowingRedirects(ctx, urlStr, proxy, accept, ifNoneMatch, ifModifiedSince, 15000, cancel);
    }

    public static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, int connectTimeoutMs,
                                                    CancelToken cancel) throws IOException {
        return openFollowingRedirects(ctx, urlStr, proxy, accept, ifNoneMatch, ifModifiedSince,
            connectTimeoutMs, false, cancel);
    }

    public static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, int connectTimeoutMs,
                                                    boolean identityEncoding,
                                                    CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        String cur = MirrorLogic.normalizeUrl(urlStr);
        if (cur.isEmpty()) throw new IOException(I18n.t(S.distro_err_unsupported_url));
        String initialUrl = cur;
        String ua = PrefsStore.effectiveUserAgent(ctx);
        String lang = MirrorLogic.buildAcceptLanguage(I18n.currentLocale());
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(ifNoneMatch);
        String cleanMod = MirrorLogic.sanitizeHeaderValue(ifModifiedSince);
        String ghToken = ctx != null ? PrefsStore.getGithubToken(ctx) : "";
        boolean allow304 = !cleanEtag.isEmpty() || !cleanMod.isEmpty();
        int connTimeout = connectTimeoutMs > 0 ? connectTimeoutMs : 15000;
        for (int hops = 0; hops < 8; hops++) {
            if (cancel != null) cancel.check();
            URL u = new URL(cur);
            HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
            conn.setConnectTimeout(connTimeout);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("Accept-Language", lang);
            if (identityEncoding) {
                conn.setRequestProperty("Accept-Encoding", "identity");
            }
            boolean attachToken = !ghToken.isEmpty() && GithubMirrorPolicy.shouldAttachGithubToken(cur);
            if (attachToken) {
                conn.setRequestProperty("Authorization", "Bearer " + ghToken);
            }
            if (!cleanEtag.isEmpty()) conn.setRequestProperty("If-None-Match", cleanEtag);
            if (!cleanMod.isEmpty()) conn.setRequestProperty("If-Modified-Since", cleanMod);
            if (cancel != null) {
                cancel.conn.set(conn);
                if (cancel.isCancelled()) {
                    cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                    throw cancel.newCancelledException();
                }
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
            } catch (IOException e) {
                conn.disconnect();
                if (cancel != null) {
                    cancel.conn.compareAndSet(conn, null);
                    if (cancel.isCancelled()) throw cancel.newCancelledException();
                }
                throw e;
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (loc == null) throw new IOException("Redirect without Location");
                String next = new URL(u, loc).toString();
                String redirErr = MirrorLogic.validateHttpRedirect(initialUrl, cur, next);
                if (redirErr != null) {
                    throw new IOException(redirErr);
                }
                cur = next;
                continue;
            }
            if (code == 304 && allow304) {
                return conn;
            }
            if (code != 200) {
                String rateRem = conn.getHeaderField("X-RateLimit-Remaining");
                String rateReset = conn.getHeaderField("X-RateLimit-Reset");
                String retryAfter = conn.getHeaderField("Retry-After");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (GithubMirrorPolicy.isRateLimitedResponse(code, rateRem, retryAfter)) {
                    long waitSec = GithubMirrorPolicy.parseRateLimitWaitSeconds(
                        retryAfter, rateReset, System.currentTimeMillis() / 1000L);
                    String waitPart = waitSec > 0L
                        ? I18n.t(S.distro_err_rate_limit_wait, GithubMirrorPolicy.formatWaitDuration(waitSec))
                        : "";
                    throw new RateLimitException(code, waitSec,
                        I18n.t(S.distro_err_github_rate_limit, code, waitPart));
                }
                if (code == 401 && attachToken) {
                    throw new IOException(I18n.t(S.distro_err_github_token_401));
                }
                if (code == 403) {
                    throw new IOException(I18n.t(S.distro_err_mirror_403, cur));
                }
                throw new HttpStatusException(code, "HTTP " + code + " for " + cur);
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    public static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      CancelToken cancel, DlProgress cb) throws IOException {
        downloadWithRedirects(ctx, urlStr, dest, proxy, 15000, cancel, cb);
    }

    public static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      int connectTimeoutMs, CancelToken cancel, DlProgress cb) throws IOException {
        downloadWithRedirects(ctx, urlStr, dest, proxy, connectTimeoutMs, 0L, cancel, cb);
    }

    public static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      int connectTimeoutMs, long maxBytes, CancelToken cancel, DlProgress cb) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(
            ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, null, null, connectTimeoutMs, cancel);
        long total = conn.getContentLengthLong();
        try {
            if (maxBytes > 0L && total > maxBytes) {
                throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
                byte[] buf = new byte[65536];
                long done = 0, lastCb = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    done += n;
                    if (maxBytes > 0L && done > maxBytes) {
                        throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
                    }
                    out.write(buf, 0, n);
                    if (cb != null && done - lastCb >= 65536) {
                        cb.onBytes(done, total);
                        lastCb = done;
                    }
                }
                if (cancel != null) cancel.check();
                if (cb != null) cb.onBytes(done, total);
            }
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    public static void streamUrl(Context ctx, String urlStr, Proxy proxy, CancelToken cancel,
                          StreamConsumer consumer) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, cancel);
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536)) {
            if (cancel != null) cancel.check();
            consumer.accept(in);
            if (cancel != null) cancel.check();
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    public static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, int maxBytes,
                                 CancelToken cancel) throws IOException {
        return fetchSmallText(ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, maxBytes, cancel);
    }

    static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, String accept, int maxBytes,
                                 CancelToken cancel) throws IOException {
        return fetchSmallTextConditional(ctx, urlStr, proxy, accept, null, maxBytes, 15000, cancel).body;
    }

    public static FetchTextResult fetchSmallTextConditional(Context ctx, String urlStr, Proxy proxy, String accept,
                                                     String ifNoneMatch, int maxBytes, int connectTimeoutMs,
                                                     CancelToken cancel) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(
            ctx, urlStr, proxy, accept, ifNoneMatch, null, connectTimeoutMs, cancel);
        try {
            if (conn.getResponseCode() == 304) {
                return new FetchTextResult(true, "", MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag")));
            }
            String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    if (bos.size() + n > maxBytes) throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
                    bos.write(buf, 0, n);
                }
                if (cancel != null) cancel.check();
                return new FetchTextResult(false, bos.toString(StandardCharsets.UTF_8.name()), etag);
            }
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    /**
     * Probes {@code https://api.github.com/rate_limit} directly (never via mirrors, no redirects)
     * to verify a custom GitHub token and read its current API quota without consuming quota.
     */
    public static GithubMirrorPolicy.RateLimitStatus probeGithubRateLimit(
            Context ctx, String rawToken, Proxy proxy, CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        String clean = GithubMirrorPolicy.normalizeGithubToken(rawToken);
        if (clean.isEmpty()) throw new IOException("Invalid GitHub token");
        URL u = new URL(GithubMirrorPolicy.GITHUB_RATE_LIMIT_URL);
        HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestProperty("User-Agent", PrefsStore.effectiveUserAgent(ctx));
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        conn.setRequestProperty("Authorization", "Bearer " + clean);
        if (cancel != null) {
            cancel.conn.set(conn);
            if (cancel.isCancelled()) {
                cancel.conn.compareAndSet(conn, null);
                conn.disconnect();
                throw cancel.newCancelledException();
            }
        }
        try {
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
            }
            String lim = conn.getHeaderField("X-RateLimit-Limit");
            String rem = conn.getHeaderField("X-RateLimit-Remaining");
            String rst = conn.getHeaderField("X-RateLimit-Reset");
            String ra = conn.getHeaderField("Retry-After");
            String body = "";
            if (code == 200 && (lim == null || lim.trim().isEmpty() || rem == null || rem.trim().isEmpty())) {
                try (InputStream in = conn.getInputStream()) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
                    byte[] buf = new byte[2048];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancel != null) cancel.check();
                        int take = Math.min(n, 16384 - bos.size());
                        if (take > 0) bos.write(buf, 0, take);
                        if (bos.size() >= 16384) break;
                    }
                    body = bos.toString(StandardCharsets.UTF_8.name());
                } catch (IOException ignored) {}
            }
            return GithubMirrorPolicy.parseRateLimitStatus(
                code, lim, rem, rst, ra, body, System.currentTimeMillis() / 1000L);
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    /** Sends an HTTPS-only UTF-8 text/plain POST without following redirects and reads a bounded response body. */
    public static PostResult postPlainText(Context ctx, String urlStr, Proxy proxy, byte[] body,
                                           String userAgent, Map<String, String> extraHeaders,
                                           int maxRespBytes, CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        String norm = MirrorLogic.normalizeUrl(urlStr);
        if (norm.isEmpty() || !norm.toLowerCase(Locale.US).startsWith("https://")) {
            throw new IOException(I18n.t(S.distro_err_unsupported_url));
        }
        byte[] payload = body != null ? body : new byte[0];
        int cap = maxRespBytes > 0 ? maxRespBytes : 16384;
        URL u = new URL(norm);
        HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setFixedLengthStreamingMode(payload.length);
        String ua = MirrorLogic.sanitizeHeaderValue(userAgent);
        conn.setRequestProperty("User-Agent", ua.isEmpty() ? PrefsStore.effectiveUserAgent(ctx) : ua);
        conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                String k = MirrorLogic.sanitizeHeaderValue(e.getKey());
                String v = MirrorLogic.sanitizeHeaderValue(e.getValue());
                if (!k.isEmpty() && !v.isEmpty()) conn.setRequestProperty(k, v);
            }
        }
        if (cancel != null) {
            cancel.conn.set(conn);
            if (cancel.isCancelled()) {
                cancel.conn.compareAndSet(conn, null);
                conn.disconnect();
                throw cancel.newCancelledException();
            }
        }
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
            }
            InputStream in = null;
            try {
                in = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            } catch (IOException ignored) {
                in = conn.getErrorStream();
            }
            String respBody = "";
            if (in != null) {
                try (InputStream stream = in) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(cap, 1024));
                    byte[] buf = new byte[2048];
                    int n;
                    while ((n = stream.read(buf)) > 0) {
                        if (cancel != null) cancel.check();
                        int take = Math.min(n, cap - bos.size());
                        if (take > 0) bos.write(buf, 0, take);
                        if (bos.size() >= cap) break;
                    }
                    respBody = bos.toString(StandardCharsets.UTF_8.name());
                }
            }
            return new PostResult(code, respBody);
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }
}
