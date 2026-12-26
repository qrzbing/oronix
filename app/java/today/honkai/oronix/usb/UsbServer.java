package today.honkai.oronix.usb;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Per-instance host Unix {@code SOCK_SEQPACKET} + {@code SCM_RIGHTS} USB broker daemon.
 *
 * Bridges guest {@code libjanux.so} {@code /dev/bus/usb/BBB/DDD} opens and {@code oronix-usb}
 * CLI requests ({@code jx_vusb_proto.h}) to {@link UsbBridgeClient} and keeps each registered
 * instance's virtual {@code /dev/bus/usb}, {@code /sys/bus/usb/devices}, {@code /run/udev/data},
 * and {@code /sys/dev/char} trees synchronized on USB attach/detach/permission events.
 *
 * Zero-cost when disabled: allocates 0 threads, 0 sockets, and 0 Binder connections unless USB
 * Bridge is enabled in preferences AND an instance registers.
 */
public final class UsbServer {
    private static final String LOG_SOURCE = "UsbServer";
    private static final int WORKER_POOL_SIZE = 4;
    private static final long ACCEPT_JOIN_TIMEOUT_MS = 1_000L;

    public interface StatusListener {
        void onUsbServerStatusChanged();
    }

    private static final Object LOCK = new Object();
    private static int refCount = 0;
    private static Context appCtx;
    private static final Map<String, InstanceEndpoint> endpoints = new HashMap<>();
    private static final CopyOnWriteArrayList<StatusListener> statusListeners =
        new CopyOnWriteArrayList<>();
    private static ExecutorService workerPool;
    private static ExecutorService vfsSyncExec;
    private static boolean clientListenerAttached = false;
    private static final AtomicInteger workerSeq = new AtomicInteger(0);
    private static final AtomicLong ueventSeq = new AtomicLong(0L);
    private static volatile int cachedAuthorizedCount = 0;
    private static volatile int cachedDeviceCount = 0;

    private static final UsbBridgeClient.Listener CLIENT_LISTENER =
        reasonCode -> scheduleVfsSyncAll();

    private static final class UeventSubscriber {
        final int fd;
        int consecutiveEagain = 0;
        boolean closed = false;

        UeventSubscriber(int fd) {
            this.fd = fd;
        }
    }

    private static final class InstanceEndpoint {
        final String instId;
        final File vusbDir;
        final File udevDataDir;
        final File sysDevCharDir;
        final File ctlSockFile;
        final int listenFd;
        final int wakeReadFd;
        final int wakeWriteFd;
        final Object vfsLock = new Object();
        final Object subLock = new Object();
        final List<UeventSubscriber> subscribers = new ArrayList<>();
        int pendingSubscribers = 0;
        List<UsbBridgeLogic.UsbDeviceInfo> lastSyncedDevices = Collections.emptyList();
        volatile boolean closed = false;
        volatile boolean disconnected = false;
        Thread acceptThread;

        InstanceEndpoint(
                String instId,
                File vusbDir,
                File udevDataDir,
                File sysDevCharDir,
                File ctlSockFile,
                int listenFd,
                int wakeReadFd,
                int wakeWriteFd) {
            this.instId = instId;
            this.vusbDir = vusbDir;
            this.udevDataDir = udevDataDir;
            this.sysDevCharDir = sysDevCharDir;
            this.ctlSockFile = ctlSockFile;
            this.listenFd = listenFd;
            this.wakeReadFd = wakeReadFd;
            this.wakeWriteFd = wakeWriteFd;
        }
    }

    private UsbServer() {}

    public static void acquire(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            appCtx = app;
            refCount++;
        }
        UsbBridgeClient.getInstance().acquireConsumer(app);
    }

    public static void release() {
        List<InstanceEndpoint> leftover = null;
        ExecutorService poolToStop = null;
        ExecutorService syncToStop = null;
        boolean detachListener = false;
        synchronized (LOCK) {
            if (refCount > 0) refCount--;
            if (refCount == 0) {
                if (!endpoints.isEmpty()) {
                    leftover = new ArrayList<>(endpoints.values());
                    endpoints.clear();
                }
                if (clientListenerAttached) {
                    clientListenerAttached = false;
                    detachListener = true;
                }
                poolToStop = workerPool;
                workerPool = null;
                syncToStop = vfsSyncExec;
                vfsSyncExec = null;
            }
        }
        if (detachListener) {
            UsbBridgeClient.getInstance().removeListener(CLIENT_LISTENER);
        }
        if (leftover != null) {
            for (InstanceEndpoint ep : leftover) {
                teardownEndpoint(ep);
            }
        }
        if (poolToStop != null) poolToStop.shutdownNow();
        if (syncToStop != null) syncToStop.shutdownNow();
        if (leftover != null) {
            cachedAuthorizedCount = 0;
            cachedDeviceCount = 0;
            notifyStatusListeners();
        }
        UsbBridgeClient.getInstance().releaseConsumer();
    }

    public static void addStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.addIfAbsent(listener);
        }
    }

    public static void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.remove(listener);
        }
    }

    public static int activeInstanceCount() {
        synchronized (LOCK) {
            int count = 0;
            for (InstanceEndpoint ep : endpoints.values()) {
                if (ep != null && !ep.closed && !ep.disconnected) {
                    count++;
                }
            }
            return count;
        }
    }

    public static int authorizedDeviceCount() {
        if (activeInstanceCount() <= 0) return 0;
        return cachedAuthorizedCount;
    }

    public static boolean isRunning() {
        return activeInstanceCount() > 0;
    }

    /**
     * Immediately disconnects all active USB bridge sessions: marks every active instance
     * endpoint disconnected, wipes its projected {@code /dev/bus/usb}, sysfs, and {@code c189:*} /
     * {@code 189:*} entries, broadcasts {@code remove} uevents for all previously visible devices,
     * and closes all uevent subscriber sockets while leaving bind-mounted {@code ctl} sockets
     * intact until instances stop.
     */
    public static void disconnectAllSessions() {
        List<InstanceEndpoint> snapshot;
        synchronized (LOCK) {
            if (endpoints.isEmpty()) {
                snapshot = Collections.emptyList();
            } else {
                snapshot = new ArrayList<>(endpoints.values());
                for (InstanceEndpoint ep : snapshot) {
                    if (ep != null) {
                        ep.disconnected = true;
                    }
                }
            }
        }
        for (InstanceEndpoint ep : snapshot) {
            if (ep == null || ep.closed) continue;
            synchronized (ep.vfsLock) {
                List<UsbBridgeLogic.UsbDeviceInfo> prev = ep.lastSyncedDevices;
                ep.lastSyncedDevices = Collections.emptyList();
                if (!ep.closed) {
                    UsbVfsManager.sync(
                        ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, Collections.emptyList());
                }
                List<UsbServerLogic.UeventEvent> removals =
                    UsbServerLogic.diffDevicesForUevent(prev, Collections.emptyList());
                if (!removals.isEmpty()) {
                    broadcastUevents(ep, removals);
                }
                closeAllSubscribers(ep);
            }
        }
        cachedAuthorizedCount = 0;
        cachedDeviceCount = 0;
        notifyStatusListeners();
    }

    /**
     * Re-arms previously disconnected endpoints when the user toggles USB Bridge back ON while
     * instances are already running, or disconnects them immediately when toggled OFF.
     */
    public static void onUsbBridgeEnabledChanged(Context ctx, boolean enabled) {
        if (!enabled) {
            disconnectAllSessions();
            return;
        }
        boolean anyReconnected = false;
        synchronized (LOCK) {
            if (ctx != null) appCtx = ctx.getApplicationContext();
            for (InstanceEndpoint ep : endpoints.values()) {
                if (ep != null && !ep.closed && ep.disconnected) {
                    ep.disconnected = false;
                    anyReconnected = true;
                }
            }
        }
        if (anyReconnected) {
            scheduleVfsSyncAll();
        }
        notifyStatusListeners();
    }

    public static boolean registerInstance(
            Context ctx,
            String instId,
            File vusbDir,
            File udevDataDir,
            File sysDevCharDir) {
        if (ctx == null || instId == null || instId.isEmpty()
                || vusbDir == null || udevDataDir == null || sysDevCharDir == null) {
            return false;
        }
        Context app = ctx.getApplicationContext();
        if (!PrefsStore.isUsbBridgeEnabled(app)) {
            return false;
        }
        /* Tear down any prior endpoint for instId BEFORE binding the new ctl socket so old
         * cleanup cannot unlink the new ctl socket or wipe newly seeded VFS entries. */
        InstanceEndpoint prior;
        synchronized (LOCK) {
            prior = endpoints.remove(instId);
        }
        if (prior != null) {
            teardownEndpoint(prior);
        }
        if (!UsbVfsManager.prepareDirectories(vusbDir, udevDataDir, sysDevCharDir)) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to prepare vusb directories");
            return false;
        }

        File ctlSock = new File(vusbDir, "ctl");
        int listenFd = PtyBridge.listenUnixSeqpacket(ctlSock.getPath());
        if (listenFd < 0) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "listenUnixSeqpacket failed (err=" + listenFd + ")");
            return false;
        }
        int[] wakePipe = PtyBridge.createWakePipe();
        if (wakePipe == null || wakePipe.length != 2) {
            PtyBridge.closeFd(listenFd);
            PosixFs.removeIfFileOrSymlink(ctlSock);
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "createWakePipe failed");
            return false;
        }

        InstanceEndpoint ep = new InstanceEndpoint(
            instId, vusbDir, udevDataDir, sysDevCharDir, ctlSock,
            listenFd, wakePipe[0], wakePipe[1]);

        /* Seed initial VFS from currently known snapshot before guest spawns. */
        List<UsbBridgeLogic.UsbDeviceInfo> initialDevices =
            UsbBridgeClient.getInstance().getStatusSnapshot(app).devices;
        List<UsbBridgeLogic.UsbDeviceInfo> initialCopy = (initialDevices != null && !initialDevices.isEmpty())
            ? new ArrayList<>(initialDevices) : Collections.emptyList();
        synchronized (ep.vfsLock) {
            UsbVfsManager.sync(ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, initialCopy);
            ep.lastSyncedDevices = initialCopy;
        }
        cachedAuthorizedCount = UsbServerLogic.countAuthorizedDevices(initialCopy);
        cachedDeviceCount = initialCopy.size();

        InstanceEndpoint replaced;
        boolean attachListener = false;
        synchronized (LOCK) {
            appCtx = app;
            replaced = endpoints.put(instId, ep);
            ensureExecutorsLocked();
            if (!clientListenerAttached) {
                clientListenerAttached = true;
                attachListener = true;
            }
        }
        if (replaced != null) {
            teardownEndpoint(replaced);
        }
        if (attachListener) {
            UsbBridgeClient.getInstance().addListener(app, CLIENT_LISTENER);
        }

        String shortId = instId.length() > 8 ? instId.substring(0, 8) : instId;
        Thread acceptThread = new Thread(() -> acceptLoop(ep), "Oronix-UsbCtl-" + shortId);
        acceptThread.setDaemon(true);
        ep.acceptThread = acceptThread;
        acceptThread.start();

        /* Trigger an async device refresh so companion binds & syncs VFS immediately. */
        UsbBridgeClient.getInstance().refreshDevices(app);
        notifyStatusListeners();
        return true;
    }

    public static void unregisterInstance(String instId) {
        if (instId == null || instId.isEmpty()) return;
        InstanceEndpoint ep;
        boolean detachListener = false;
        ExecutorService poolToStop = null;
        ExecutorService syncToStop = null;
        synchronized (LOCK) {
            ep = endpoints.remove(instId);
            if (endpoints.isEmpty()) {
                if (clientListenerAttached) {
                    clientListenerAttached = false;
                    detachListener = true;
                }
                if (refCount == 0) {
                    poolToStop = workerPool;
                    workerPool = null;
                    syncToStop = vfsSyncExec;
                    vfsSyncExec = null;
                }
            }
        }
        if (detachListener) {
            UsbBridgeClient.getInstance().removeListener(CLIENT_LISTENER);
        }
        if (ep != null) {
            teardownEndpoint(ep);
            if (activeInstanceCount() == 0) {
                cachedAuthorizedCount = 0;
                cachedDeviceCount = 0;
            }
            notifyStatusListeners();
        }
        if (poolToStop != null) poolToStop.shutdownNow();
        if (syncToStop != null) syncToStop.shutdownNow();
    }

    private static void ensureExecutorsLocked() {
        if (workerPool == null || workerPool.isShutdown()) {
            workerPool = Executors.newFixedThreadPool(WORKER_POOL_SIZE, r -> {
                Thread t = new Thread(r, "Oronix-UsbWorker-" + workerSeq.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
        }
        if (vfsSyncExec == null || vfsSyncExec.isShutdown()) {
            vfsSyncExec = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Oronix-UsbVfsSync");
                t.setDaemon(true);
                return t;
            });
        }
    }

    private static void teardownEndpoint(InstanceEndpoint ep) {
        ep.closed = true;
        synchronized (ep.vfsLock) {
            List<UsbBridgeLogic.UsbDeviceInfo> prev = ep.lastSyncedDevices;
            ep.lastSyncedDevices = Collections.emptyList();
            List<UsbServerLogic.UeventEvent> removals =
                UsbServerLogic.diffDevicesForUevent(prev, Collections.emptyList());
            if (!removals.isEmpty()) {
                broadcastUevents(ep, removals);
            }
            closeAllSubscribers(ep);
        }
        try {
            PtyBridge.writeFd(ep.wakeWriteFd, new byte[]{1}, 1);
        } catch (Throwable ignored) {}
        /* Close write end before join so acceptThread wakes on POLLHUP even if pipe was full. */
        PtyBridge.closeFd(ep.wakeWriteFd);
        Thread t = ep.acceptThread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(ACCEPT_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        PtyBridge.closeFd(ep.listenFd);
        PtyBridge.closeFd(ep.wakeReadFd);
        PosixFs.removeIfFileOrSymlink(ep.ctlSockFile);
        synchronized (ep.vfsLock) {
            UsbVfsManager.cleanupSharedEntries(ep.udevDataDir, ep.sysDevCharDir);
        }
    }

    private static void acceptLoop(InstanceEndpoint ep) {
        while (!ep.closed) {
            int clientFd = PtyBridge.acceptUnixClient(ep.listenFd, ep.wakeReadFd);
            if (clientFd == -2 || ep.closed) {
                if (clientFd >= 0) PtyBridge.closeFd(clientFd);
                break;
            }
            if (clientFd < 0) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            ExecutorService pool;
            synchronized (LOCK) {
                pool = workerPool;
            }
            if (pool == null || pool.isShutdown()) {
                PtyBridge.closeFd(clientFd);
                continue;
            }
            try {
                pool.execute(() -> handleClient(ep, clientFd));
            } catch (RejectedExecutionException rejected) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleClient(InstanceEndpoint ep, int clientFd) {
        boolean keepOpen = false;
        try {
            byte[] reqBuf = new byte[UsbServerLogic.VUSB_REQ_SIZE];
            int n = PtyBridge.recvUnixPacket(
                clientFd, reqBuf, 0, reqBuf.length, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);
            if (n <= 0) {
                return;
            }
            UsbServerLogic.CtlRequest req = UsbServerLogic.parseRequest(reqBuf, 0, n);
            if (req == null) {
                sendPacket(clientFd,
                    UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EPROTO, "invalid request"),
                    -1);
                return;
            }

            Context ctx;
            synchronized (LOCK) {
                ctx = appCtx;
            }
            if (ctx == null) {
                sendPacket(clientFd,
                    UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "service unavailable"),
                    -1);
                return;
            }

            switch (req.op) {
                case UsbServerLogic.VUSB_OP_OPEN:
                    handleOpen(ctx, ep, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_LIST:
                    handleList(ctx, ep, clientFd);
                    break;
                case UsbServerLogic.VUSB_OP_REQ_PERM:
                    handleRequestPermission(ctx, ep, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_STATUS:
                    handleStatus(ctx, clientFd);
                    break;
                case UsbServerLogic.VUSB_OP_SUBSCRIBE_UEVENT:
                    keepOpen = handleSubscribeUevent(ctx, ep, clientFd);
                    break;
                default:
                    sendPacket(clientFd,
                        UsbServerLogic.encodeErrorResponse(
                            UsbServerLogic.NEG_EOPNOTSUPP, "unsupported op"),
                        -1);
                    break;
            }
        } catch (Throwable t) {
            AppLogStore.append(ep.instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Client handler error: " + t.getClass().getSimpleName());
        } finally {
            if (!keepOpen) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleOpen(
            Context ctx, InstanceEndpoint ep, int clientFd, UsbServerLogic.CtlRequest req) {
        if (ep.closed || ep.disconnected || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return;
        }
        if (!UsbBridgeLogic.isValidBusDev(req.bus, req.dev)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EINVAL, "invalid bus/dev"),
                -1);
            return;
        }
        try (UsbBridgeProtocol.OpenDeviceReply reply =
                UsbBridgeClient.getInstance().openDeviceBlocking(ctx, req.bus, req.dev, req.flags)) {
            if (reply != null && reply.openResult == UsbBridgeLogic.OPEN_OK && reply.pfd != null) {
                int fdToSend = reply.pfd.getFd();
                byte[] resp = UsbServerLogic.encodeResponse(UsbServerLogic.VUSB_RESP_F_HAS_FD, 0, null);
                sendPacket(clientFd, resp, fdToSend);
            } else {
                int code = (reply != null) ? reply.openResult : UsbBridgeLogic.OPEN_ERR_OPEN_FAILED;
                int negErr = UsbBridgeLogic.mapOpenResultToNegErrno(code);
                sendPacket(clientFd, UsbServerLogic.encodeResponse(0, negErr, null), -1);
            }
        }
    }

    private static void handleList(Context ctx, InstanceEndpoint ep, int clientFd) {
        if (ep.closed || ep.disconnected || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "disabled_in_oronix"),
                -1);
            return;
        }
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        UsbBridgeProtocol.ListDevicesReply rep = client.listDevicesBlocking(ctx);
        if (rep == null) {
            UsbBridgeClient.StatusSnapshot snap = client.getStatusSnapshot(ctx);
            int negErr = mapUnavailableStateToErrno(snap.state);
            String hint = snap.state.name().toLowerCase(Locale.ROOT);
            sendPacket(clientFd, UsbServerLogic.encodeErrorResponse(negErr, hint), -1);
            return;
        }
        /* Sync VFS from the monotonically newest cached snapshot to avoid out-of-order clobber. */
        List<UsbBridgeLogic.UsbDeviceInfo> snapDevices = client.getStatusSnapshot(ctx).devices;
        syncEndpointNow(ep, snapDevices);
        updateCachedDeviceCounts(snapDevices);
        byte[] payload = UsbServerLogic.encodeDeviceListPayload(rep.devices);
        byte[] resp = UsbServerLogic.encodeResponse(0, 0, payload);
        sendPacket(clientFd, resp, -1);
    }

    private static void handleRequestPermission(
            Context ctx, InstanceEndpoint ep, int clientFd, UsbServerLogic.CtlRequest req) {
        if (ep.closed || ep.disconnected || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return;
        }
        if (!UsbBridgeLogic.isValidBusDev(req.bus, req.dev)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EINVAL, "invalid bus/dev"),
                -1);
            return;
        }
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        int permRes = client.requestPermissionAndWait(
            ctx, req.bus, req.dev, UsbServerLogic.VUSB_PERM_WAIT_MS);
        if (permRes == UsbBridgeLogic.PERM_GRANTED) {
            /* Synchronously refresh VFS before replying so descriptors & serial appear immediately. */
            UsbBridgeProtocol.ListDevicesReply fresh = client.listDevicesBlocking(ctx, 1_500L);
            if (fresh != null) {
                syncAllEndpointsNow(client.getStatusSnapshot(ctx).devices);
            }
            sendPacket(clientFd, UsbServerLogic.encodeResponse(0, 0, null), -1);
        } else {
            int negErr = UsbServerLogic.mapPermResultToNegErrno(permRes);
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(negErr, permResultHint(permRes)),
                -1);
        }
    }

    private static boolean handleSubscribeUevent(
            Context ctx, InstanceEndpoint ep, int clientFd) {
        if (ep.closed || ep.disconnected || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return false;
        }
        boolean full = false;
        boolean unavailable = false;
        synchronized (ep.subLock) {
            if (ep.closed || ep.disconnected) {
                unavailable = true;
            } else if (ep.subscribers.size() + ep.pendingSubscribers
                    >= UsbServerLogic.MAX_UEVENT_SUBSCRIBERS) {
                full = true;
            } else {
                ep.pendingSubscribers++;
            }
        }
        if (unavailable) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return false;
        }
        if (full) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(
                    UsbServerLogic.NEG_EMFILE, "too many uevent subscribers"),
                -1);
            return false;
        }

        /* Send 16-byte ack outside locks before adding to subscribers so no uevent frame
         * can ever overtake the subscribe ack on this SOCK_SEQPACKET connection. */
        byte[] ack = UsbServerLogic.encodeResponse(0, 0, null);
        int wr = PtyBridge.sendUnixPacketWithFd(
            clientFd, ack, 0, ack.length, -1, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);

        synchronized (ep.subLock) {
            ep.pendingSubscribers--;
            if (wr == ack.length && !ep.closed && !ep.disconnected) {
                ep.subscribers.add(new UeventSubscriber(clientFd));
                return true;
            }
        }
        return false;
    }

    private static void handleStatus(Context ctx, int clientFd) {
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        if (PrefsStore.isUsbBridgeEnabled(ctx)) {
            client.listDevicesBlocking(ctx, 1_500L);
        }
        UsbBridgeClient.StatusSnapshot snap = client.getStatusSnapshot(ctx);
        byte[] payload = UsbServerLogic.formatStatusPayload(
            snap.state.name().toLowerCase(Locale.ROOT),
            snap.enabledInOronix,
            snap.installed,
            snap.signatureValid,
            snap.bound,
            snap.protocolVersion,
            snap.statusFlags,
            snap.devices.size());
        byte[] resp = UsbServerLogic.encodeResponse(0, 0, payload);
        sendPacket(clientFd, resp, -1);
    }

    private static void sendPacket(int clientFd, byte[] resp, int fdToSend) {
        PtyBridge.sendUnixPacketWithFd(
            clientFd, resp, 0, resp.length, fdToSend, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);
    }

    private static int mapUnavailableStateToErrno(UsbBridgeClient.CompanionState state) {
        switch (state) {
            case SIGNATURE_MISMATCH:
                return UsbServerLogic.NEG_EPERM;
            case CONNECTING:
                return UsbServerLogic.NEG_EAGAIN;
            case NOT_INSTALLED:
            case DISABLED_IN_ORONIX:
            case COMPANION_POLICY_OFF:
            default:
                return UsbServerLogic.NEG_EACCES;
        }
    }

    private static String permResultHint(int permRes) {
        switch (permRes) {
            case UsbBridgeLogic.PERM_PROMPT_SHOWN:
                return "permission prompt timed out";
            case UsbBridgeLogic.PERM_DENIED_OR_DISABLED:
                return "permission denied or disabled";
            case UsbBridgeLogic.PERM_NO_DEVICE:
                return "usb device not found";
            case UsbBridgeLogic.PERM_SECURITY_ERROR:
                return "companion security verification failed";
            default:
                return "permission request failed";
        }
    }

    private static void scheduleVfsSyncAll() {
        ExecutorService exec;
        Context ctx;
        synchronized (LOCK) {
            exec = vfsSyncExec;
            ctx = appCtx;
            if (exec == null || exec.isShutdown() || endpoints.isEmpty() || ctx == null) {
                return;
            }
        }
        try {
            exec.execute(() -> {
                UsbBridgeClient.StatusSnapshot snap = UsbBridgeClient.getInstance().getStatusSnapshot(ctx);
                syncAllEndpointsNow(snap.devices);
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private static void syncAllEndpointsNow(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        List<InstanceEndpoint> snapshot;
        synchronized (LOCK) {
            if (endpoints.isEmpty()) return;
            snapshot = new ArrayList<>(endpoints.values());
        }
        for (InstanceEndpoint ep : snapshot) {
            syncEndpointNow(ep, devices);
        }
        updateCachedDeviceCounts(devices);
    }

    private static void syncEndpointNow(
            InstanceEndpoint ep, List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (ep == null || ep.closed || ep.disconnected) return;
        List<UsbBridgeLogic.UsbDeviceInfo> next = (devices != null && !devices.isEmpty())
            ? new ArrayList<>(devices) : Collections.emptyList();
        synchronized (ep.vfsLock) {
            if (ep.closed || ep.disconnected) return;
            UsbVfsManager.sync(ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, next);
            List<UsbServerLogic.UeventEvent> events =
                UsbServerLogic.diffDevicesForUevent(ep.lastSyncedDevices, next);
            ep.lastSyncedDevices = next;
            if (!events.isEmpty()) {
                broadcastUevents(ep, events);
            }
        }
    }

    private static void broadcastUevents(
            InstanceEndpoint ep, List<UsbServerLogic.UeventEvent> events) {
        if (ep == null || events == null || events.isEmpty()) return;
        List<UeventSubscriber> subs;
        synchronized (ep.subLock) {
            if (ep.subscribers.isEmpty()) return;
            subs = new ArrayList<>(ep.subscribers);
        }

        List<byte[]> frames = new ArrayList<>(events.size());
        for (UsbServerLogic.UeventEvent ev : events) {
            long seq = ueventSeq.incrementAndGet();
            frames.add(UsbServerLogic.encodeKernelUevent(ev.action, ev.device, seq));
        }

        List<UeventSubscriber> toEvict = null;
        for (UeventSubscriber sub : subs) {
            boolean evict = false;
            for (byte[] frame : frames) {
                int rc;
                synchronized (sub) {
                    if (sub.closed) {
                        evict = true;
                        break;
                    }
                    rc = PtyBridge.sendUnixPacketNoWait(sub.fd, frame, 0, frame.length);
                    if (rc >= 0) {
                        sub.consecutiveEagain = 0;
                    } else if (rc == UsbServerLogic.NEG_EAGAIN) {
                        sub.consecutiveEagain++;
                        if (sub.consecutiveEagain >= UsbServerLogic.MAX_UEVENT_CONSECUTIVE_EAGAIN) {
                            evict = true;
                            break;
                        }
                    } else if (UsbServerLogic.isFatalSubscriberSendError(rc)) {
                        evict = true;
                        break;
                    }
                }
            }
            if (evict) {
                if (toEvict == null) toEvict = new ArrayList<>();
                toEvict.add(sub);
            }
        }

        if (toEvict != null) {
            synchronized (ep.subLock) {
                ep.subscribers.removeAll(toEvict);
            }
            for (UeventSubscriber dead : toEvict) {
                closeSubscriber(dead);
            }
        }
    }

    private static void closeAllSubscribers(InstanceEndpoint ep) {
        if (ep == null) return;
        List<UeventSubscriber> subs;
        synchronized (ep.subLock) {
            if (ep.subscribers.isEmpty()) return;
            subs = new ArrayList<>(ep.subscribers);
            ep.subscribers.clear();
        }
        for (UeventSubscriber sub : subs) {
            closeSubscriber(sub);
        }
    }

    private static void closeSubscriber(UeventSubscriber sub) {
        if (sub == null) return;
        synchronized (sub) {
            if (sub.closed) return;
            sub.closed = true;
            PtyBridge.closeFd(sub.fd);
        }
    }

    private static void updateCachedDeviceCounts(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        boolean active = activeInstanceCount() > 0;
        int auth = active ? UsbServerLogic.countAuthorizedDevices(devices) : 0;
        int total = (active && devices != null) ? devices.size() : 0;
        if (auth != cachedAuthorizedCount || total != cachedDeviceCount) {
            cachedAuthorizedCount = auth;
            cachedDeviceCount = total;
            notifyStatusListeners();
        }
    }

    private static void notifyStatusListeners() {
        for (StatusListener l : statusListeners) {
            try {
                l.onUsbServerStatusChanged();
            } catch (Throwable ignored) {}
        }
    }
}
