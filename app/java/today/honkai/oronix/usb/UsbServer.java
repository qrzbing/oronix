package today.honkai.oronix.usb;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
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

    private static final Object LOCK = new Object();
    private static int refCount = 0;
    private static Context appCtx;
    private static final Map<String, InstanceEndpoint> endpoints = new HashMap<>();
    private static ExecutorService workerPool;
    private static ExecutorService vfsSyncExec;
    private static boolean clientListenerAttached = false;
    private static final AtomicInteger workerSeq = new AtomicInteger(0);

    private static final UsbBridgeClient.Listener CLIENT_LISTENER =
        reasonCode -> scheduleVfsSyncAll();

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
        volatile boolean closed = false;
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
        UsbBridgeClient.getInstance().releaseConsumer();
    }

    public static boolean isRunning() {
        synchronized (LOCK) {
            return !endpoints.isEmpty();
        }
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
        synchronized (ep.vfsLock) {
            UsbVfsManager.sync(ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, initialDevices);
        }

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
                    handleOpen(ctx, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_LIST:
                    handleList(ctx, ep, clientFd);
                    break;
                case UsbServerLogic.VUSB_OP_REQ_PERM:
                    handleRequestPermission(ctx, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_STATUS:
                    handleStatus(ctx, clientFd);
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
            PtyBridge.closeFd(clientFd);
        }
    }

    private static void handleOpen(Context ctx, int clientFd, UsbServerLogic.CtlRequest req) {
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
        syncEndpointNow(ep, client.getStatusSnapshot(ctx).devices);
        byte[] payload = UsbServerLogic.encodeDeviceListPayload(rep.devices);
        byte[] resp = UsbServerLogic.encodeResponse(0, 0, payload);
        sendPacket(clientFd, resp, -1);
    }

    private static void handleRequestPermission(
            Context ctx, int clientFd, UsbServerLogic.CtlRequest req) {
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
    }

    private static void syncEndpointNow(
            InstanceEndpoint ep, List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (ep == null || ep.closed) return;
        synchronized (ep.vfsLock) {
            if (ep.closed) return;
            UsbVfsManager.sync(ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, devices);
        }
    }
}
