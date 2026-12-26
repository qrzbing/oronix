package today.honkai.oronix.core;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.DiagnosticsLogic;
import today.honkai.oronix.platform.ReliabilityLogic;
import today.honkai.oronix.platform.ReliabilityMonitor;

/**
 * Guest process execution over {@link PtyBridge} pipes, ANSI status-line extraction,
 * SIGKILL incident recording, and {@link GuestCommandException} error wrapping.
 */
public final class GuestCommandRunner {
    private GuestCommandRunner() {}

    public static class CmdResult {
        public final int exitCode;
        public final String output;
        final boolean truncated;
        final boolean wasSignaled;

        public CmdResult(int exitCode, String output, boolean truncated) {
            this(exitCode, output, truncated, false);
        }

        public CmdResult(int exitCode, String output, boolean truncated, boolean wasSignaled) {
            this.exitCode = exitCode;
            this.output = output;
            this.truncated = truncated;
            this.wasSignaled = wasSignaled;
        }
    }

    public static class GuestCommandException extends IOException {
        public final int exitCode;
        public final ReliabilityLogic.Diagnosis diagnosis;
        public final ReliabilityMonitor.Incident incident;

        public GuestCommandException(int exitCode, String message,
                              ReliabilityLogic.Diagnosis diagnosis,
                              ReliabilityMonitor.Incident incident) {
            super(message);
            this.exitCode = exitCode;
            this.diagnosis = diagnosis;
            this.incident = incident;
        }

        public GuestCommandException(int exitCode, String message, ReliabilityLogic.Diagnosis diagnosis) {
            this(exitCode, message, diagnosis, null);
        }
    }

    private static int[] spawnGuestPipe(Context ctx, File rootfs, String proxy, String cmd,
                                        String[] extraBinds) throws IOException {
        String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
        String full = (proxy != null && !proxy.isEmpty())
            ? ("export http_proxy=" + GuestConfigLogic.shQuote(proxy.contains("://") ? proxy : ("http://" + proxy))
                + " https_proxy=\"$http_proxy\" HTTP_PROXY=\"$http_proxy\" HTTPS_PROXY=\"$http_proxy\"; " + cmd)
            : cmd;
        String[] binds = SharedNixStore.withSharedNixBind(ctx, rootfs, extraBinds != null ? extraBinds : new String[0]);
        int[] pair = PtyBridge.spawnPipe(janux, rootfs.getAbsolutePath(), "/bin/sh", full, binds, true, null);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            String msg = "PtyBridge.spawnPipe failed (januxExists=" + new File(janux).isFile() + ")";
            android.util.Log.w("Oronix.Distro", msg);
            AppLogStore.append(rootfs != null ? rootfs.getName() : "", AppLogStore.CAT_EVENT, "distro", msg);
            throw new IOException(I18n.t(S.distro_err_spawn_guest));
        }
        return pair;
    }

    public static CmdResult runGuestCmdFull(Context ctx, File rootfs, String proxy, String cmd, int maxBytes,
                                     HttpClient.CancelToken cancel, Consumer<String> onLine) throws IOException {
        return runGuestCmdFull(ctx, rootfs, proxy, cmd, null, maxBytes, cancel, onLine);
    }

    public static CmdResult runGuestCmdFull(Context ctx, File rootfs, String proxy, String cmd,
                                     String[] extraBinds, int maxBytes,
                                     HttpClient.CancelToken cancel, Consumer<String> onLine) throws IOException {
        if (cancel != null) cancel.check();
        int cap = Math.max(4096, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cap, 16384));
        boolean[] truncated = { false };
        long detailed = runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, extraBinds, cancel, in -> {
            byte[] buf = new byte[8192];
            StringBuilder tail = onLine != null ? new StringBuilder() : null;
            long lastUi = 0;
            int n;
            while ((n = in.read(buf, 0, buf.length)) > 0) {
                int remain = cap - out.size();
                if (remain > 0) out.write(buf, 0, Math.min(n, remain));
                if (n > remain) truncated[0] = true;
                long now = System.currentTimeMillis();
                if (now - lastUi >= 200) {
                    ReliabilityMonitor.sampleIfStale(ctx);
                    if (tail != null) {
                        tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        if (tail.length() > 1536) tail.delete(0, tail.length() - 768);
                        String line = lastStatusLine(tail);
                        if (!line.isEmpty()) onLine.accept(line);
                    }
                    lastUi = now;
                } else if (tail != null) {
                    tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    if (tail.length() > 1536) tail.delete(0, tail.length() - 768);
                }
            }
        });
        return new CmdResult(PtyBridge.exitCodeOf(detailed),
            out.toString(StandardCharsets.UTF_8.name()), truncated[0], PtyBridge.wasSignaled(detailed));
    }

    static int runGuestCmdStream(Context ctx, File rootfs, String proxy, String cmd,
                                 HttpClient.CancelToken cancel, HttpClient.StreamConsumer consumer) throws IOException {
        return PtyBridge.exitCodeOf(runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, cancel, consumer));
    }

    public static long runGuestCmdStreamDetailed(Context ctx, File rootfs, String proxy, String cmd,
                                          HttpClient.CancelToken cancel,
                                          HttpClient.StreamConsumer consumer) throws IOException {
        return runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, null, cancel, consumer);
    }

    public static long runGuestCmdStreamDetailed(Context ctx, File rootfs, String proxy, String cmd,
                                          String[] extraBinds,
                                          HttpClient.CancelToken cancel,
                                          HttpClient.StreamConsumer consumer) throws IOException {
        if (cancel != null) cancel.check();
        int[] pair = spawnGuestPipe(ctx, rootfs, proxy, cmd, extraBinds);
        int fd = pair[0], pid = pair[1];
        if (cancel != null) {
            cancel.pid.set(pid);
            if (cancel.isCancelled()) {
                ReliabilityMonitor.markUserKilledPid(pid);
                PtyBridge.killGroup(pid, false);
            }
        }
        boolean aborted = false;
        InputStream pipeIn = new InputStream() {
            private byte[] scratch;
            private long lastSampleUi = 0L;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xff);
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len <= 0) return 0;
                if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
                long now = System.currentTimeMillis();
                if (now - lastSampleUi >= 200L) {
                    lastSampleUi = now;
                    ReliabilityMonitor.sampleIfStale(ctx);
                }
                int n;
                if (off == 0 && len == b.length) {
                    n = PtyBridge.readFd(fd, b);
                } else {
                    int want = Math.min(len, 65536);
                    if (scratch == null || scratch.length != want) scratch = new byte[want];
                    n = PtyBridge.readFd(fd, scratch);
                    if (n > 0) System.arraycopy(scratch, 0, b, off, n);
                }
                if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
                return n <= 0 ? -1 : n;
            }
        };
        try {
            consumer.accept(pipeIn);
        } catch (Throwable t) {
            aborted = true;
            ReliabilityMonitor.markUserKilledPid(pid);
            PtyBridge.killGroup(pid, false);
            if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            throw new IOException(t);
        } finally {
            PtyBridge.closeFd(fd);
            if (cancel != null) {
                cancel.pid.compareAndSet(pid, -1);
                if (!aborted && cancel.isCancelled()) {
                    ReliabilityMonitor.markUserKilledPid(pid);
                    PtyBridge.killGroup(pid, false);
                }
            }
            if (aborted) PtyBridge.waitPid(pid);
        }
        long detailed = PtyBridge.waitPidDetailed(pid);
        if (cancel != null && cancel.isCancelled()) throw cancel.newCancelledException();
        return detailed;
    }

    public static CmdResult runGuestCmdChecked(Context ctx, File rootfs, String proxy, String cmd,
                                        HttpClient.CancelToken cancel, Consumer<String> onLine) throws IOException {
        return runGuestCmdChecked(ctx, rootfs, proxy, cmd, null, cancel, onLine);
    }

    public static CmdResult runGuestCmdChecked(Context ctx, File rootfs, String proxy, String cmd,
                                        String[] extraBinds,
                                        HttpClient.CancelToken cancel, Consumer<String> onLine) throws IOException {
        CmdResult r = runGuestCmdFull(ctx, rootfs, proxy, cmd, extraBinds, 64 * 1024, cancel, onLine);
        if (r.exitCode != 0) {
            String tail = r.output.length() > 768 ? r.output.substring(r.output.length() - 768) : r.output;
            String msg = "command exit " + r.exitCode + ": " + tail.trim();
            throw guestCommandFailed(ctx, "guest", rootfs != null ? rootfs.getName() : "", r, msg);
        }
        return r;
    }

    static String lastStatusLine(CharSequence s) {
        String raw = s.toString().replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        String[] parts = raw.split("[\\r\\n]+");
        for (int i = parts.length - 1; i >= 0; i--) {
            String t = parts[i].trim();
            if (!t.isEmpty()) return t.length() > 96 ? t.substring(0, 96) + "..." : t;
        }
        return "";
    }

    public static ReliabilityMonitor.Incident recordGuestSigkill(Context ctx, String sourceLabel,
                                                          String instanceId, CmdResult r) {
        if (r == null || r.exitCode != 137) return null;
        long detailed = (r.wasSignaled ? (1L << 32) : 0L) | (r.exitCode & 0xffffffffL);
        return ReliabilityMonitor.recordSigkill(ctx, sourceLabel, instanceId, detailed, false, false, r.output);
    }

    public static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    CmdResult r, String message) {
        int rc = r != null ? r.exitCode : -1;
        boolean signaled = r != null && r.wasSignaled;
        String out = r != null ? r.output : "";
        return guestCommandFailed(ctx, sourceLabel, instanceId, rc, signaled, out, message);
    }

    public static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    int exitCode, boolean wasSignaled, String output,
                                                    String message) {
        ReliabilityMonitor.Incident inc = null;
        ReliabilityLogic.Diagnosis diag = null;
        if (exitCode == 137) {
            long detailed = (wasSignaled ? (1L << 32) : 0L) | (exitCode & 0xffffffffL);
            inc = ReliabilityMonitor.recordSigkill(ctx, sourceLabel, instanceId, detailed, false, false, output);
            if (inc != null) diag = inc.diagnosis;
        } else {
            String src = (sourceLabel != null && !sourceLabel.isEmpty()) ? sourceLabel : "guest";
            String cleanInst = instanceId != null ? instanceId : "";
            NixCommonLogic.ProfileConflict conflict = NixCommonLogic.parseProfileConflict(output);
            String detail;
            if (conflict != null) {
                detail = conflict.formatSummary().replace("\n", " | ");
            } else {
                List<String> tail = DiagnosticsLogic.extractBoundedTailLines(output, 3, 200);
                detail = !tail.isEmpty() ? String.join(" | ", tail)
                    : (message != null ? message.replace('\n', ' ').trim() : "");
            }
            if (detail.length() > 360) detail = detail.substring(0, 357) + "...";
            String line = DiagnosticsLogic.redact(
                "Guest command failed (source=" + src + ", rc=" + exitCode
                + (wasSignaled ? ", signaled" : "") + ")"
                + (detail.isEmpty() ? "" : (": " + detail)));
            android.util.Log.w("Oronix.Distro", line);
            AppLogStore.append(cleanInst, AppLogStore.CAT_EVENT, "distro", line);
        }
        return new GuestCommandException(exitCode, message, diag, inc);
    }
}
