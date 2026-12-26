package today.honkai.oronix.portal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.platform.ReliabilityMonitor;

/**
 * Per-instance {@code dbus-daemon} supervision, D-Bus SASL/wire connection loop,
 * {@code xdg-open} shim &amp; FileChooser marker management, and portal notification helpers.
 */
final class PortalDbusSession {
    private static final String TAG = "Oronix";
    static final String CHANNEL_ID = "oronix_portal";
    static final String BUS_NAME = "org.freedesktop.portal.Desktop";
    static final String IFACE_REQUEST = "org.freedesktop.portal.Request";
    static final String NS_APPEARANCE = DbusCodec.NS_APPEARANCE;
    static final String KEY_COLOR_SCHEME = DbusCodec.KEY_COLOR_SCHEME;
    static final String USE_ANDROID_FILECHOOSER_MARKER = GuestConfigLogic.PORTAL_USE_ANDROID_MARKER;
    static final String LEGACY_NO_FILECHOOSER_MARKER = "portal-no-filechooser";

    private static final int NOTIF_BASE = 3000;
    private static final AtomicInteger NOTIF_SEQ = new AtomicInteger(0);

    private static final String[] DBUS_CANDIDATES = {
        "/usr/bin/dbus-daemon",
        "/bin/dbus-daemon",
        "/root/.nix-profile/bin/dbus-daemon",
        InstanceProvisioner.RUNTIME_STATE + "/bin/dbus-daemon",
        "/nix/var/nix/profiles/default/bin/dbus-daemon"
    };

    private static final String XDG_OPEN_SCRIPT =
        "#!/bin/sh\n"
        + "u=\"${1:-}\"\n"
        + "if [ -n \"${_ORONIX_XDG_OPEN_ACTIVE:-}\" ]; then\n"
        + "  echo \"xdg-open: unsupported or unavailable: $u\" >&2\n"
        + "  exit 3\n"
        + "fi\n"
        + "if [ -n \"${DBUS_SESSION_BUS_ADDRESS:-}\" ]; then\n"
        + "  case \"$u\" in\n"
        + "    http://*|https://*|mailto:*|tel:*)\n"
        + "      if command -v gdbus >/dev/null 2>&1; then\n"
        + "        exec gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "          --object-path /org/freedesktop/portal/desktop \\\n"
        + "          --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$u\" \"{}\" >/dev/null\n"
        + "      elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "        exec dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "          string:\"\" \"string:$u\" dict:string:variant: >/dev/null\n"
        + "      fi ;;\n"
        + "    file://*)\n"
        + "      if command -v gdbus >/dev/null 2>&1; then\n"
        + "        gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "          --object-path /org/freedesktop/portal/desktop \\\n"
        + "          --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$u\" \"{}\" >/dev/null 2>&1 && exit 0\n"
        + "      elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "        dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "          /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "          string:\"\" \"string:$u\" dict:string:variant: >/dev/null 2>&1 && exit 0\n"
        + "      fi ;;\n"
        + "    *)\n"
        + "      if [ -n \"$u\" ] && { [ -e \"$u\" ] || [ -L \"$u\" ]; }; then\n"
        + "        case \"$u\" in\n"
        + "          /*) _p=\"$u\" ;;\n"
        + "          *) _p=\"$(pwd)/$u\" ;;\n"
        + "        esac\n"
        + "        _enc=\"$({ printf '%s' \"$_p\" | od -An -v -tx1 | tr -s ' \\n\\t' '%'; echo; } | sed 's/^%//; s/%$//; s/^/%/; s/%2[fF]/\\//g')\"\n"
        + "        if [ -n \"$_enc\" ]; then\n"
        + "          _fu=\"file://$_enc\"\n"
        + "          if command -v gdbus >/dev/null 2>&1; then\n"
        + "            gdbus call --session --dest org.freedesktop.portal.Desktop \\\n"
        + "              --object-path /org/freedesktop/portal/desktop \\\n"
        + "              --method org.freedesktop.portal.OpenURI.OpenURI \"\" \"$_fu\" \"{}\" >/dev/null 2>&1 && exit 0\n"
        + "          elif command -v dbus-send >/dev/null 2>&1; then\n"
        + "            dbus-send --session --print-reply --dest=org.freedesktop.portal.Desktop \\\n"
        + "              /org/freedesktop/portal/desktop org.freedesktop.portal.OpenURI.OpenURI \\\n"
        + "              string:\"\" \"string:$_fu\" dict:string:variant: >/dev/null 2>&1 && exit 0\n"
        + "          fi\n"
        + "        fi\n"
        + "      fi ;;\n"
        + "  esac\n"
        + "fi\n"
        + "export _ORONIX_XDG_OPEN_ACTIVE=1\n"
        + "case \"${BROWSER:-}\" in /run/user/0/bin/xdg-open) unset BROWSER ;; esac\n"
        + "_np=\"\"; _op=\"${PATH:-}\"\n"
        + "while [ -n \"$_op\" ]; do\n"
        + "  _seg=\"${_op%%:*}\"\n"
        + "  if [ \"$_seg\" = \"$_op\" ]; then _op=\"\"; else _op=\"${_op#*:}\"; fi\n"
        + "  if [ -n \"$_seg\" ] && [ \"$_seg\" != \"/run/user/0/bin\" ]; then _np=\"${_np:+$_np:}$_seg\"; fi\n"
        + "done\n"
        + "[ -n \"$_np\" ] && export PATH=\"$_np\"\n"
        + "for _xo in /usr/bin/xdg-open /root/.nix-profile/bin/xdg-open " + InstanceProvisioner.RUNTIME_STATE + "/bin/xdg-open; do\n"
        + "  if [ -x \"$_xo\" ]; then exec \"$_xo\" \"$@\"; fi\n"
        + "done\n"
        + "echo \"xdg-open: unsupported or unavailable: $u\" >&2\n"
        + "exit 3\n";

    interface Listener {
        void onMethodCall(DbusCodec.Message m);
        void onDisconnected();
        void onDaemonExited();
    }

    final Context ctx;
    final String instanceId;
    final String januxPath;
    final String rootfsPath;
    final String username;
    final String homeDir;
    final String nixProfileDir;
    final File rtDir;
    final File busFile;
    final File xdgOpenFile;
    final File useAndroidFileChooserMarker;
    final File legacyNoFileChooserMarker;
    final String[] binds;
    final boolean fakeRoot;
    final String machineId;
    final int dbusPid;

    private final AtomicBoolean dbusReaped = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CountDownLatch readyLatch = new CountDownLatch(1);
    private final Object writeLock = new Object();
    private final Object markerLock = new Object();
    private final AtomicInteger serialGen = new AtomicInteger(1);
    private final AtomicInteger reqSeq = new AtomicInteger(1);
    private int lastGtkPortalMarkerState = -1;

    private volatile Listener listener;
    private volatile boolean ready;
    private volatile LocalSocket sock;
    private volatile OutputStream out;
    volatile int lastColorScheme;

    PortalDbusSession(Context ctx, Instance inst, String januxPath, String nixProfileDir,
                      File rtDir, File busFile, File xdgOpenFile,
                      String[] binds, int dbusPid, String machineId) {
        this.ctx = ctx;
        this.instanceId = inst.id;
        this.januxPath = januxPath != null ? januxPath : "";
        this.rootfsPath = inst.rootfsPath;
        this.username = inst.effectiveUsername();
        this.homeDir = inst.effectiveHome();
        this.nixProfileDir = nixProfileDir != null ? nixProfileDir : "";
        this.rtDir = rtDir;
        this.busFile = busFile;
        this.xdgOpenFile = xdgOpenFile;
        this.useAndroidFileChooserMarker = new File(rtDir, USE_ANDROID_FILECHOOSER_MARKER);
        this.legacyNoFileChooserMarker = new File(rtDir, LEGACY_NO_FILECHOOSER_MARKER);
        this.binds = binds;
        this.fakeRoot = inst.fakeRoot;
        this.dbusPid = dbusPid;
        this.machineId = machineId;
        this.lastColorScheme = PortalBridge.currentColorScheme(ctx, null);
    }

    static String findDbusDaemon(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        for (String cand : DBUS_CANDIDATES) {
            File f = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) return cand;
        }
        return null;
    }

    static String readMachineId(File rootfs) {
        try {
            File f = new File(rootfs, "etc/machine-id");
            if (f.isFile()) {
                String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (s.length() == 32) return s;
            }
        } catch (Throwable ignored) {}
        return "00000000000000000000000000000000";
    }

    static int[] spawnDaemon(Instance inst, String dbusBin, String janux, String[] binds) {
        String cmd = "unset LD_PRELOAD; exec " + GuestConfigLogic.shQuote(dbusBin)
            + " --session --address=unix:path=/run/user/0/bus --nofork --nopidfile --print-address=1";
        return PtyBridge.spawnPipe(
            janux, inst.rootfsPath, inst.shell, cmd, binds, inst.fakeRoot, inst.effectiveUsername());
    }

    static void refreshNotificationChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, I18n.t(S.portal_notif_channel), NotificationManager.IMPORTANCE_HIGH));
            }
        } catch (Throwable ignored) {}
    }

    static int nextNotifId() {
        return NOTIF_BASE + (NOTIF_SEQ.getAndIncrement() & 0x1ff);
    }

    static String optString(Map<String, DbusCodec.Variant> opts, String key) {
        DbusCodec.Variant v = opts.get(key);
        return (v != null && "s".equals(v.sig) && v.value instanceof String) ? (String) v.value : null;
    }

    static boolean optBool(Map<String, DbusCodec.Variant> opts, String key) {
        DbusCodec.Variant v = opts.get(key);
        return v != null && "b".equals(v.sig) && Boolean.TRUE.equals(v.value);
    }

    void startReader(int pipeFd, Listener l) {
        this.listener = l;
        Thread dbusReader = new Thread(() -> readDbusOutput(pipeFd), "Dbus-" + instanceId);
        dbusReader.setDaemon(true);
        dbusReader.start();
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean isReady() {
        return ready && !closed.get();
    }

    boolean markClosed() {
        if (!closed.compareAndSet(false, true)) return false;
        ready = false;
        readyLatch.countDown();
        return true;
    }

    boolean awaitReady(long timeoutMs) {
        try {
            return readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && ready;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ready;
        }
    }

    int nextRequestSeq() {
        return reqSeq.getAndIncrement();
    }

    void closeTransportAndDaemon() {
        closeSocket();
        if (dbusReaped.compareAndSet(false, true) && dbusPid > 0) {
            ReliabilityMonitor.markUserKilledPid(dbusPid);
            PtyBridge.killGroup(dbusPid, true);
        }
    }

    void cleanRuntimeFiles() {
        busFile.delete();
        xdgOpenFile.delete();
        clearFileChooserMarker();
    }

    private void closeSocket() {
        LocalSocket ls = sock;
        sock = null;
        synchronized (writeLock) { out = null; }
        if (ls != null) {
            try { ls.shutdownInput(); } catch (Throwable ignored) {}
            try { ls.close(); } catch (Throwable ignored) {}
        }
    }

    private void readDbusOutput(int pipeFd) {
        byte[] buf = new byte[2048];
        StringBuilder lineBuf = new StringBuilder();
        StringBuilder tail = new StringBuilder();
        boolean busStarted = false;
        try {
            int n;
            while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                lineBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                int nl;
                while ((nl = lineBuf.indexOf("\n")) >= 0) {
                    String line = lineBuf.substring(0, nl).trim();
                    lineBuf.delete(0, nl + 1);
                    if (line.isEmpty()) continue;
                    if (!busStarted && line.startsWith("unix:")) {
                        busStarted = true;
                        Thread pt = new Thread(this::runPortalLoop, "Portal-" + instanceId);
                        pt.setDaemon(true);
                        pt.start();
                    } else if (!line.contains("Failed to set fd limit")) {
                        AppLogStore.append(instanceId, AppLogStore.CAT_APP, "dbus", line);
                        if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                        if (tail.length() > 0) tail.append('\n');
                        tail.append(line);
                    }
                }
            }
        } finally {
            PtyBridge.closeFd(pipeFd);
            long detailed = dbusReaped.compareAndSet(false, true) ? PtyBridge.waitPidDetailed(dbusPid) : 0L;
            int rc = PtyBridge.exitCodeOf(detailed);
            ready = false;
            readyLatch.countDown();
            Listener l = listener;
            if (l != null) l.onDaemonExited();
            closeSocket();
            cleanRuntimeFiles();
            if (!closed.get()) {
                Log.w(TAG, "dbus-daemon exited for " + instanceId + " (code=" + rc + ")");
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "dbus-daemon exited (code=" + rc + ")");
                if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(dbusPid)) {
                    ReliabilityMonitor.recordSigkill(ctx, "dbus-daemon", instanceId,
                        detailed, false, false, tail.toString());
                }
            }
        }
    }

    private static final class FdSocketInputStream extends InputStream implements DbusCodec.FdSource {
        private static final int MAX_QUEUED_FDS = 64;
        private final int sockFd;
        private final ArrayDeque<Integer> fdQueue = new ArrayDeque<>();
        private final int[] rxFds = new int[DbusCodec.MAX_UNIX_FDS];
        private final int[] rxNfds = new int[1];
        private final byte[] oneByte = new byte[1];
        private boolean acceptFds;
        private boolean closed;

        FdSocketInputStream(int sockFd) {
            this.sockFd = sockFd;
        }

        void setAcceptFds(boolean acceptFds) {
            this.acceptFds = acceptFds;
        }

        @Override
        public int read() throws IOException {
            int n = read(oneByte, 0, 1);
            return n < 0 ? -1 : (oneByte[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || len > b.length - off) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            if (closed) throw new IOException("D-Bus socket stream closed");
            rxNfds[0] = 0;
            int n = PtyBridge.recvUnixMsg(sockFd, b, off, len, acceptFds ? rxFds : null, rxNfds);
            int nfds = acceptFds ? rxNfds[0] : 0;
            if (n < 0) {
                for (int i = 0; i < nfds; i++) PtyBridge.closeFd(rxFds[i]);
                throw new IOException("D-Bus socket recvmsg failed");
            }
            if (n == 0) {
                for (int i = 0; i < nfds; i++) PtyBridge.closeFd(rxFds[i]);
                return -1;
            }
            if (nfds > 0) {
                if (fdQueue.size() + nfds > MAX_QUEUED_FDS) {
                    for (int i = 0; i < nfds; i++) PtyBridge.closeFd(rxFds[i]);
                    closeQueuedFds();
                    throw new IOException("D-Bus queued UNIX_FD limit exceeded");
                }
                for (int i = 0; i < nfds; i++) fdQueue.addLast(rxFds[i]);
            }
            return n;
        }

        @Override
        public int[] takeFds(int count) throws IOException {
            if (count <= 0) return new int[0];
            if (!acceptFds || fdQueue.size() < count) {
                closeQueuedFds();
                throw new IOException("Missing D-Bus UNIX_FDS: expected " + count + ", got " + fdQueue.size());
            }
            int[] out = new int[count];
            for (int i = 0; i < count; i++) out[i] = fdQueue.removeFirst();
            return out;
        }

        private void closeQueuedFds() {
            Integer fd;
            while ((fd = fdQueue.pollFirst()) != null) {
                PtyBridge.closeFd(fd);
            }
        }

        @Override
        public void close() {
            closed = true;
            closeQueuedFds();
        }
    }

    static void closeMessageFds(DbusCodec.Message m) {
        if (m == null || m.fds == null || m.fds.length == 0) return;
        for (int i = 0; i < m.fds.length; i++) {
            int fd = m.fds[i];
            if (fd >= 0) {
                m.fds[i] = -1;
                PtyBridge.closeFd(fd);
            }
        }
    }

    private void runPortalLoop() {
        LocalSocket ls = new LocalSocket();
        ParcelFileDescriptor sockPfd = null;
        FdSocketInputStream is = null;
        try {
            ls.connect(new LocalSocketAddress(busFile.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            sock = ls;
            sockPfd = ParcelFileDescriptor.dup(ls.getFileDescriptor());
            OutputStream os = new BufferedOutputStream(ls.getOutputStream(), 4096);
            is = new FdSocketInputStream(sockPfd.getFd());
            synchronized (writeLock) { out = os; }

            String uidStr = fakeRoot ? "0" : Integer.toString(Os.getuid());
            String auth = "\0AUTH EXTERNAL " + DbusCodec.hexEncode(uidStr) + "\r\n";
            synchronized (writeLock) {
                os.write(auth.getBytes(StandardCharsets.US_ASCII));
                os.flush();
            }
            String resp = new String(DbusCodec.readLineCrlf(is, 1024), StandardCharsets.US_ASCII);
            if (!resp.startsWith("OK ")) throw new IOException("D-Bus SASL rejected: " + resp);

            synchronized (writeLock) {
                os.write("NEGOTIATE_UNIX_FD\r\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
            }
            String fdResp = new String(DbusCodec.readLineCrlf(is, 1024), StandardCharsets.US_ASCII);
            if ("AGREE_UNIX_FD".equals(fdResp)) {
                is.setAcceptFds(true);
            } else if (!fdResp.startsWith("ERROR")) {
                throw new IOException("D-Bus NEGOTIATE_UNIX_FD rejected: " + fdResp);
            }

            synchronized (writeLock) {
                os.write("BEGIN\r\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
            }

            int helloSerial = sendCall("org.freedesktop.DBus", "/org/freedesktop/DBus",
                "org.freedesktop.DBus", "Hello", null, null);
            closeMessageFds(waitReply(is, helloSerial));

            DbusCodec.Writer rn = new DbusCodec.Writer();
            rn.writeString(BUS_NAME);
            rn.writeUint32(6); /* REPLACE_EXISTING | DO_NOT_QUEUE */
            int rnSerial = sendCall("org.freedesktop.DBus", "/org/freedesktop/DBus",
                "org.freedesktop.DBus", "RequestName", "su", rn.toByteArray());
            DbusCodec.Message rnReply = waitReply(is, rnSerial);
            int ownCode;
            try {
                ownCode = rnReply.bodyReader().readUint32();
            } finally {
                closeMessageFds(rnReply);
            }
            if (ownCode != 1 && ownCode != 4) {
                throw new IOException("RequestName failed: " + ownCode);
            }

            installXdgOpenShim();
            syncGtkPortalMarker(PortalBridge.shouldExportGtkUsePortal(ctx));
            lastColorScheme = PortalBridge.currentColorScheme(ctx, null);
            ready = true;
            readyLatch.countDown();
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                "Portal ready (" + BUS_NAME + ")");

            while (!closed.get()) {
                DbusCodec.Message m = DbusCodec.readMessage(is);
                if (m == null) break;
                try {
                    if (m.type == DbusCodec.TYPE_METHOD_CALL) {
                        Listener l = listener;
                        if (l != null) l.onMethodCall(m);
                    }
                } finally {
                    closeMessageFds(m);
                }
            }
        } catch (Throwable t) {
            if (!closed.get()) {
                Log.w(TAG, "Portal bridge stopped for " + instanceId + ": " + t.getMessage());
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "portal",
                    "Portal start/connect failed: " + t.getMessage());
            }
        } finally {
            if (is != null) is.close();
            if (sockPfd != null) {
                try { sockPfd.close(); } catch (Throwable ignored) {}
            }
            ready = false;
            readyLatch.countDown();
            Listener l = listener;
            if (l != null) l.onDisconnected();
            xdgOpenFile.delete();
            clearFileChooserMarker();
            closeSocket();
        }
    }

    private void clearFileChooserMarker() {
        synchronized (markerLock) {
            useAndroidFileChooserMarker.delete();
            legacyNoFileChooserMarker.delete();
            lastGtkPortalMarkerState = 0;
        }
    }

    void syncGtkPortalMarker(boolean exportGtkPortal) {
        synchronized (markerLock) {
            int want = (exportGtkPortal && !closed.get()) ? 1 : 0;
            if (lastGtkPortalMarkerState == want) return;
            try {
                legacyNoFileChooserMarker.delete();
                if (want == 0) {
                    useAndroidFileChooserMarker.delete();
                } else {
                    File dir = useAndroidFileChooserMarker.getParentFile();
                    if (dir != null) dir.mkdirs();
                    if (!useAndroidFileChooserMarker.isFile()) {
                        try (FileOutputStream fos = new FileOutputStream(useAndroidFileChooserMarker)) {
                            /* Empty marker checked by /etc/profile.d/oronix-portal.sh. */
                        }
                    }
                    Os.chmod(useAndroidFileChooserMarker.getPath(), 0644);
                }
                lastGtkPortalMarkerState = want;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to sync GTK portal marker: " + t.getMessage());
            }
        }
    }

    private void installXdgOpenShim() {
        try {
            File dir = xdgOpenFile.getParentFile();
            if (dir != null) dir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(xdgOpenFile)) {
                fos.write(XDG_OPEN_SCRIPT.getBytes(StandardCharsets.UTF_8));
            }
            Os.chmod(xdgOpenFile.getPath(), 0755);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to write xdg-open shim: " + t.getMessage());
        }
    }

    private DbusCodec.Message waitReply(InputStream is, int serial) throws IOException {
        while (!closed.get()) {
            DbusCodec.Message m = DbusCodec.readMessage(is);
            if (m == null) throw new IOException("D-Bus closed while awaiting reply");
            if (m.replySerial == serial) {
                if (m.type == DbusCodec.TYPE_ERROR) {
                    closeMessageFds(m);
                    throw new IOException("D-Bus error: " + m.errorName);
                }
                return m;
            }
            closeMessageFds(m);
        }
        throw new IOException("Portal closed");
    }

    void maybeEmitColorScheme(int scheme) {
        int norm = DbusCodec.normalizeColorScheme(scheme);
        if (!ready || closed.get() || norm == lastColorScheme) return;
        lastColorScheme = norm;
        Thread t = new Thread(() -> {
            emitSettingChanged(DbusCodec.NS_APPEARANCE, DbusCodec.KEY_COLOR_SCHEME,
                new DbusCodec.Variant("u", norm));
            emitSettingChanged(DbusCodec.NS_GNOME_INTERFACE, DbusCodec.KEY_COLOR_SCHEME,
                new DbusCodec.Variant("s", DbusCodec.gnomeColorScheme(norm)));
        }, "PortalTheme");
        t.setDaemon(true);
        t.start();
    }

    private void emitSettingChanged(String ns, String key, DbusCodec.Variant value) {
        DbusCodec.Writer w = new DbusCodec.Writer();
        w.writeString(ns);
        w.writeString(key);
        w.writeVariant(value);
        sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, serialGen.getAndIncrement(),
            DbusCodec.PORTAL_PATH, DbusCodec.IFACE_SETTINGS, "SettingChanged",
            null, 0, null, "ssv", w.toByteArray()));
    }

    void postPortalNotif(int notifId, String title, String text, Intent intent) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, I18n.t(S.portal_notif_channel), NotificationManager.IMPORTANCE_HIGH));
            PendingIntent pi = PendingIntent.getActivity(
                ctx, notifId, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
            nm.notify(notifId, n);
        } catch (Throwable t) {
            Log.w(TAG, "Portal notification failed: " + t.getMessage());
        }
    }

    void cancelNotif(int notifId) {
        if (notifId <= 0) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(notifId);
        } catch (Throwable ignored) {}
    }

    private int sendCall(String dest, String path, String iface, String member, String sig, byte[] body) {
        int serial = serialGen.getAndIncrement();
        sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_METHOD_CALL, 0, serial,
            path, iface, member, null, 0, dest, sig, body));
        return serial;
    }

    void sendReply(DbusCodec.Message req, String sig, byte[] body) {
        if ((req.flags & DbusCodec.FLAG_NO_REPLY_EXPECTED) != 0) return;
        sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_METHOD_RETURN, 0, serialGen.getAndIncrement(),
            null, null, null, null, req.serial, req.sender, sig, body));
    }

    void sendReplyString(DbusCodec.Message req, String val) {
        DbusCodec.Writer w = new DbusCodec.Writer();
        w.writeString(val);
        sendReply(req, "s", w.toByteArray());
    }

    void sendReplyObjectPath(DbusCodec.Message req, String path) {
        DbusCodec.Writer w = new DbusCodec.Writer();
        w.writeString(path);
        sendReply(req, "o", w.toByteArray());
    }

    void sendError(DbusCodec.Message req, String errName, String msg) {
        if ((req.flags & DbusCodec.FLAG_NO_REPLY_EXPECTED) != 0) return;
        DbusCodec.Writer w = new DbusCodec.Writer();
        w.writeString(msg != null ? msg : errName);
        sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_ERROR, 0, serialGen.getAndIncrement(),
            null, null, null, errName, req.serial, req.sender, "s", w.toByteArray()));
    }

    void sendResponseAsync(String handle, String dest, int responseCode, List<String> uris) {
        Runnable r = () -> {
            DbusCodec.Writer w = new DbusCodec.Writer();
            w.writeUint32(responseCode);
            int[] arr = w.beginArray(8);
            if (uris != null) {
                w.align(8);
                w.writeString("uris");
                w.writeVariantStringArray(uris);
            }
            w.endArray(arr);
            sendRaw(DbusCodec.buildMessage(DbusCodec.TYPE_SIGNAL, 0, serialGen.getAndIncrement(),
                handle, IFACE_REQUEST, "Response", null, 0, dest, "ua{sv}", w.toByteArray()));
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread t = new Thread(r, "PortalReply");
            t.setDaemon(true);
            t.start();
        } else {
            r.run();
        }
    }

    private void sendRaw(byte[] frame) {
        synchronized (writeLock) {
            if (out == null || closed.get()) return;
            try {
                out.write(frame);
                out.flush();
            } catch (IOException e) {
                Log.w(TAG, "D-Bus write failed: " + e.getMessage());
            }
        }
    }
}
