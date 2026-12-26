package today.honkai.oronix.usb;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PrefsStore;

/**
 * Main-app Binder IPC client for the standalone zero-network
 * {@code today.honkai.oronix.usbbridge} companion APK.
 *
 * Zero-wake guarantee: {@code bindService()} is NEVER called unless
 * {@link PrefsStore#isUsbBridgeEnabled(Context)} is {@code true} AND the companion APK is
 * installed, enabled, holds an exclusive application UID, and matches Oronix's single-signer
 * SHA-256 certificate.
 */
public final class UsbBridgeClient {
    private static final String LOG_SOURCE = "UsbBridge";
    private static final long IDLE_UNBIND_DELAY_MS = 5_000L;
    private static final int MAX_REBIND_ATTEMPTS = 3;
    private static final long REBIND_BASE_DELAY_MS = 250L;
    private static final long DEFAULT_BIND_WAIT_MS = 2_500L;

    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        DISABLED_IN_ORONIX,
        COMPANION_POLICY_OFF,
        CONNECTING,
        CONNECTED
    }

    public interface Listener {
        void onUsbBridgeUpdated(int reasonCode);
    }

    public static final class StatusSnapshot {
        public final CompanionState state;
        public final boolean installed;
        public final boolean signatureValid;
        public final boolean packageDisabled;
        public final boolean enabledInOronix;
        public final boolean bound;
        public final int protocolVersion;
        public final int statusFlags;
        public final int policy;
        public final List<UsbBridgeLogic.UsbDeviceInfo> devices;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean packageDisabled,
                boolean enabledInOronix,
                boolean bound,
                int protocolVersion,
                int statusFlags,
                int policy,
                List<UsbBridgeLogic.UsbDeviceInfo> devices) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.packageDisabled = packageDisabled;
            this.enabledInOronix = enabledInOronix;
            this.bound = bound;
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
            this.policy = policy;
            this.devices = (devices == null || devices.isEmpty())
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(devices));
        }
    }

    private static final class ActiveSession {
        final UsbBridgeProtocol.ServiceProxy proxy;
        final IBinder binder;
        final int sessionToken;
        final int protocolVersion;
        final int companionUid;

        ActiveSession(
                UsbBridgeProtocol.ServiceProxy proxy,
                IBinder binder,
                int sessionToken,
                int protocolVersion,
                int companionUid) {
            this.proxy = proxy;
            this.binder = binder;
            this.sessionToken = sessionToken;
            this.protocolVersion = protocolVersion;
            this.companionUid = companionUid;
        }
    }

    private static final class PermissionWaiter {
        static final int PENDING = -1;
        static final int DENIED = 0;
        static final int GRANTED = 1;
        static final int LOST = 2;

        final int sessionToken;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int outcome = PENDING;

        PermissionWaiter(int sessionToken) {
            this.sessionToken = sessionToken;
        }

        void complete(int result) {
            if (outcome == PENDING) {
                outcome = result;
            }
            latch.countDown();
        }
    }

    private static final UsbBridgeClient INSTANCE = new UsbBridgeClient();

    public static UsbBridgeClient getInstance() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ipcExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Oronix-UsbBridge-IPC");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicInteger activeConsumers = new AtomicInteger(0);

    private final Object sessionLock = new Object();
    private volatile ActiveSession activeSession;
    private volatile boolean bindTerminalFailure = false;

    private final Object stateLock = new Object();
    private final AtomicLong listRpcSeq = new AtomicLong(0L);
    private long lastAppliedListSeq = 0L;
    private volatile int lastProtocolVersion = 0;
    private volatile int lastStatusFlags = 0;
    private List<UsbBridgeLogic.UsbDeviceInfo> cachedDevices = Collections.emptyList();

    private final Object permLock = new Object();
    private final Map<UsbBridgeLogic.BusDev, List<PermissionWaiter>> pendingPermWaiters = new HashMap<>();

    private volatile Context appCtx;
    private boolean bindRequested = false;
    private volatile int bindGen = 0;
    private int rebindAttempts = 0;
    private IBinder serviceBinder;
    private IBinder.DeathRecipient serviceDeathRecipient;
    private volatile int boundCompanionUid = -1;
    private volatile int verifiedCallbackUid = -1;

    private final Runnable idleUnbindTask = this::unbindIfIdleMain;
    private final Runnable rebindTask = this::rebindIfNeededMain;

    private final UsbBridgeProtocol.CallbackStub callbackStub = new UsbBridgeProtocol.CallbackStub() {
        @Override
        protected boolean isCallerAuthorized(int callingUid) {
            int expected = boundCompanionUid;
            if (!CompanionPackageVerifier.isApplicationUid(expected) || callingUid != expected) {
                return false;
            }
            if (verifiedCallbackUid == callingUid) {
                return true;
            }
            Context ctx = appCtx;
            if (ctx != null && UsbBridgeVerifier.verifyPeer(ctx, callingUid, UsbBridgeLogic.COMPANION_PACKAGE)) {
                verifiedCallbackUid = callingUid;
                return true;
            }
            return false;
        }

        @Override
        protected void onStateChanged(int tok, int statusFlags) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) return;
            boolean changed;
            synchronized (stateLock) {
                changed = (lastStatusFlags != statusFlags);
                lastStatusFlags = statusFlags;
                if (UsbBridgeLogic.statusPolicy(statusFlags) == UsbBridgeLogic.POLICY_OFF) {
                    lastAppliedListSeq = listRpcSeq.incrementAndGet();
                    cachedDevices = Collections.emptyList();
                }
            }
            if (UsbBridgeLogic.statusPolicy(statusFlags) == UsbBridgeLogic.POLICY_OFF) {
                failAllPendingPermissions(PermissionWaiter.DENIED);
                notifyListeners(UsbBridgeLogic.REASON_POLICY);
            } else if (changed) {
                scheduleRefreshInternal(bindGen, tok, UsbBridgeLogic.REASON_POLICY);
            }
        }

        @Override
        protected void onDevicesChanged(int tok, int statusFlags, int reasonCode) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) return;
            synchronized (stateLock) {
                lastStatusFlags = statusFlags;
            }
            scheduleRefreshInternal(bindGen, tok, reasonCode);
        }

        @Override
        protected void onPermissionResult(int tok, int busNum, int devNum, boolean granted) {
            ActiveSession s = activeSession;
            if (s == null || tok != s.sessionToken) return;
            completePermissionWaiters(tok, busNum, devNum, granted);
            scheduleRefreshInternal(bindGen, tok, UsbBridgeLogic.REASON_PERMISSION);
        }
    };

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            onServiceConnectedMain(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            onTransportLostMain("disconnected");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            recoverFromTransportErrorMain("binding_died");
        }

        @Override
        public void onNullBinding(ComponentName name) {
            markTerminalFailure();
            onTransportLostMain("null_binding");
            unbindNowMain(false);
        }
    };

    private UsbBridgeClient() {}

    public void acquireConsumer(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        activeConsumers.incrementAndGet();
        runOnMain(() -> {
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (appCtx != null && shouldBindToCompanion(appCtx)) {
                ensureBoundMain(appCtx);
            }
        });
    }

    public void releaseConsumer() {
        int left = activeConsumers.updateAndGet(v -> v > 0 ? v - 1 : 0);
        if (left == 0) {
            runOnMain(() -> {
                if (activeConsumers.get() == 0 && listeners.isEmpty()) {
                    scheduleIdleUnbindMain();
                }
            });
        }
    }

    public void addListener(Context ctx, Listener listener) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        runOnMain(() -> {
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (appCtx != null && shouldBindToCompanion(appCtx)) {
                ensureBoundMain(appCtx);
            }
        });
    }

    public void removeListener(Listener listener) {
        if (listener == null) return;
        listeners.remove(listener);
        runOnMain(() -> {
            if (activeConsumers.get() == 0 && listeners.isEmpty()) {
                scheduleIdleUnbindMain();
            }
        });
    }

    public void onConfigChanged(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            rebindAttempts = 0;
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                clearCachedState();
                notifyListeners(UsbBridgeLogic.REASON_POLICY);
                return;
            }
            ActiveSession s = activeSession;
            if (s != null) {
                scheduleRefreshInternal(bindGen, s.sessionToken, UsbBridgeLogic.REASON_REFRESH);
            } else if (activeConsumers.get() > 0 || !listeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyListeners(UsbBridgeLogic.REASON_REFRESH);
            }
        });
    }

    public void refreshDevices(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            rebindAttempts = 0;
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                clearCachedState();
                notifyListeners(UsbBridgeLogic.REASON_REFRESH);
                return;
            }
            ActiveSession s = activeSession;
            if (s != null) {
                scheduleRefreshInternal(bindGen, s.sessionToken, UsbBridgeLogic.REASON_REFRESH);
            } else if (activeConsumers.get() > 0 || !listeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyListeners(UsbBridgeLogic.REASON_REFRESH);
            }
        });
    }

    /**
     * Pure read-only status snapshot: inspects local preference, companion package signature,
     * and cached session state without ever waking or binding the companion service.
     */
    public StatusSnapshot getStatusSnapshot(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appCtx;
        boolean enabledInOronix = c != null && PrefsStore.isUsbBridgeEnabled(c);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false,
                0, 0, -1, Collections.emptyList());
        }
        CompanionPackageVerifier.VerifiedPackage vp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                c, UsbBridgeLogic.COMPANION_PACKAGE, 0, false);
        boolean installed = vp.status != CompanionPackageVerifier.Status.NOT_INSTALLED
            && vp.status != CompanionPackageVerifier.Status.INVALID_ARGS;
        boolean sigValid = vp.isOk();
        boolean packageDisabled = installed && vp.applicationInfo != null
            && !CompanionPackageVerifier.isPackageEnabled(
                c.getPackageManager(), UsbBridgeLogic.COMPANION_PACKAGE, vp.applicationInfo);

        ActiveSession s = activeSession;
        boolean bound = s != null && enabledInOronix && sigValid && !packageDisabled;
        int proto;
        int sf;
        List<UsbBridgeLogic.UsbDeviceInfo> devs;
        synchronized (stateLock) {
            proto = bound ? lastProtocolVersion : 0;
            sf = bound ? lastStatusFlags : 0;
            devs = bound ? cachedDevices : Collections.emptyList();
        }
        int policy = bound ? UsbBridgeLogic.statusPolicy(sf) : -1;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabledInOronix) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (packageDisabled) {
            state = CompanionState.COMPANION_POLICY_OFF;
        } else if (bound) {
            if (policy == UsbBridgeLogic.POLICY_OFF) {
                state = CompanionState.COMPANION_POLICY_OFF;
            } else if (UsbBridgeLogic.isServiceReady(sf)) {
                state = CompanionState.CONNECTED;
            } else {
                state = CompanionState.CONNECTING;
            }
        } else {
            state = CompanionState.CONNECTING;
        }

        return new StatusSnapshot(
            state, installed, sigValid, packageDisabled, enabledInOronix, bound,
            proto, sf, policy, devs);
    }

    /**
     * Blocking Binder RPC to list attached USB devices. Must NEVER be called on the main thread.
     * Returns {@code null} when disabled, unverified, or companion is unreachable.
     */
    public UsbBridgeProtocol.ListDevicesReply listDevicesBlocking(Context ctx) {
        return listDevicesBlocking(ctx, DEFAULT_BIND_WAIT_MS);
    }

    public UsbBridgeProtocol.ListDevicesReply listDevicesBlocking(Context ctx, long bindTimeoutMs) {
        Context c = resolveCtx(ctx);
        if (c == null) return null;
        ActiveSession s = awaitSessionBlocking(c, bindTimeoutMs);
        if (s == null) return null;
        try {
            long seq = listRpcSeq.incrementAndGet();
            UsbBridgeProtocol.ListDevicesReply rep = s.proxy.listDevices(s.sessionToken);
            if (rep != null && activeSession == s) {
                synchronized (stateLock) {
                    if (seq >= lastAppliedListSeq) {
                        lastAppliedListSeq = seq;
                        lastStatusFlags = rep.statusFlags;
                        cachedDevices = rep.devices != null ? rep.devices : Collections.emptyList();
                    }
                }
            }
            return rep;
        } catch (RemoteException | RuntimeException e) {
            mainHandler.post(() -> {
                if (activeSession == s) {
                    recoverFromTransportErrorMain("list_devices_failed");
                }
            });
            return null;
        }
    }

    /**
     * Blocking Binder RPC to open a USB device FD. Caller MUST close the returned
     * {@link UsbBridgeProtocol.OpenDeviceReply} in a {@code finally} block.
     */
    public UsbBridgeProtocol.OpenDeviceReply openDeviceBlocking(
            Context ctx, int bus, int dev, int openFlags) {
        if (!UsbBridgeLogic.isValidBusDev(bus, dev)) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_INVALID_ARGS, null);
        }
        Context c = resolveCtx(ctx);
        if (c == null || !PrefsStore.isUsbBridgeEnabled(c)) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
        }
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(c);
        if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_SECURITY, null);
        }
        if (!vp.isOk()) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
        }
        ActiveSession s = awaitSessionBlocking(c, DEFAULT_BIND_WAIT_MS);
        if (s == null) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
        }
        try {
            UsbBridgeProtocol.OpenDeviceReply rep = s.proxy.openDevice(s.sessionToken, bus, dev, openFlags);
            if (rep == null) {
                return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_OPEN_FAILED, null);
            }
            return rep;
        } catch (RemoteException | RuntimeException e) {
            mainHandler.post(() -> {
                if (activeSession == s) {
                    recoverFromTransportErrorMain("open_device_failed");
                }
            });
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_OPEN_FAILED, null);
        }
    }

    /**
     * Blocking permission request. Registers a per-(bus,dev) {@link CountDownLatch} BEFORE invoking
     * {@code TX_REQUEST_PERMISSION} so rapid {@code onPermissionResult} callbacks are never lost.
     *
     * Returns {@link UsbBridgeLogic#PERM_GRANTED} on grant,
     * {@link UsbBridgeLogic#PERM_PROMPT_SHOWN} on timeout, or another {@code PERM_*} error code.
     */
    public int requestPermissionAndWait(Context ctx, int bus, int dev, long timeoutMs) {
        if (!UsbBridgeLogic.isValidBusDev(bus, dev)) {
            return UsbBridgeLogic.PERM_NO_DEVICE;
        }
        Context c = resolveCtx(ctx);
        if (c == null || !PrefsStore.isUsbBridgeEnabled(c)) {
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        }
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(c);
        if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
            return UsbBridgeLogic.PERM_SECURITY_ERROR;
        }
        if (!vp.isOk()) {
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        }
        ActiveSession s = awaitSessionBlocking(c, DEFAULT_BIND_WAIT_MS);
        if (s == null) {
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        }

        UsbBridgeLogic.BusDev key = new UsbBridgeLogic.BusDev(bus, dev);
        PermissionWaiter waiter = new PermissionWaiter(s.sessionToken);
        addPermissionWaiter(key, waiter);
        try {
            int immediate;
            try {
                immediate = s.proxy.requestPermission(s.sessionToken, bus, dev);
            } catch (RemoteException | RuntimeException e) {
                mainHandler.post(() -> {
                    if (activeSession == s) {
                        recoverFromTransportErrorMain("request_permission_failed");
                    }
                });
                return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            }
            if (immediate != UsbBridgeLogic.PERM_PROMPT_SHOWN) {
                if (immediate == UsbBridgeLogic.PERM_GRANTED) {
                    scheduleRefreshInternal(bindGen, s.sessionToken, UsbBridgeLogic.REASON_PERMISSION);
                }
                return immediate;
            }
            long clamped = Math.max(500L, Math.min(timeoutMs, 120_000L));
            try {
                boolean done = waiter.latch.await(clamped, TimeUnit.MILLISECONDS);
                if (!done) {
                    return UsbBridgeLogic.PERM_PROMPT_SHOWN;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            }
            if (waiter.outcome == PermissionWaiter.GRANTED) {
                return UsbBridgeLogic.PERM_GRANTED;
            }
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        } finally {
            removePermissionWaiter(key, waiter);
        }
    }

    private Context resolveCtx(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            appCtx = app;
            return app;
        }
        return appCtx;
    }

    private ActiveSession awaitSessionBlocking(Context ctx, long timeoutMs) {
        if (ctx == null || !shouldBindToCompanion(ctx)) {
            return null;
        }
        ActiveSession cur = activeSession;
        if (cur != null) return cur;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null;
        }
        synchronized (sessionLock) {
            bindTerminalFailure = false;
        }
        mainHandler.post(() -> {
            appCtx = ctx;
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (shouldBindToCompanion(ctx)) {
                ensureBoundMain(ctx);
            } else {
                markTerminalFailure();
            }
        });
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMs));
        synchronized (sessionLock) {
            while (activeSession == null && !bindTerminalFailure) {
                long remNs = deadline - System.nanoTime();
                if (remNs <= 0L) break;
                long waitMs = remNs / 1_000_000L;
                int waitNs = (int) (remNs % 1_000_000L);
                try {
                    sessionLock.wait(waitMs, waitNs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return activeSession;
        }
    }

    private static CompanionPackageVerifier.VerifiedPackage verifyCompanionEnabled(Context ctx) {
        return CompanionPackageVerifier.verifySameSignaturePackage(
            ctx, UsbBridgeLogic.COMPANION_PACKAGE, 0, true);
    }

    private boolean shouldBindToCompanion(Context ctx) {
        if (ctx == null) return false;
        if (!PrefsStore.isUsbBridgeEnabled(ctx)) return false;
        return verifyCompanionEnabled(ctx).isOk();
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private void ensureBoundMain(Context ctx) {
        mainHandler.removeCallbacks(rebindTask);
        if (bindRequested) return;
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
        if (!vp.isOk()) {
            markTerminalFailure();
            return;
        }
        boundCompanionUid = vp.uid;
        verifiedCallbackUid = -1;
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(
            UsbBridgeLogic.COMPANION_PACKAGE, UsbBridgeLogic.IPC_SERVICE_CLASS));
        try {
            boolean ok = ctx.bindService(intent, serviceConn, Context.BIND_AUTO_CREATE);
            bindRequested = ok;
            if (ok) {
                bindGen++;
            } else {
                boundCompanionUid = -1;
                markTerminalFailure();
            }
            notifyListeners(UsbBridgeLogic.REASON_REFRESH);
        } catch (Throwable t) {
            bindRequested = false;
            boundCompanionUid = -1;
            markTerminalFailure();
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "bindService failed: " + t.getClass().getSimpleName());
        }
    }

    private void onServiceConnectedMain(IBinder service) {
        final Context ctx = appCtx;
        if (ctx == null || !bindRequested || service == null) {
            markTerminalFailure();
            unbindNowMain(false);
            return;
        }
        final int expectedUid = boundCompanionUid;
        verifiedCallbackUid = -1;
        final int gen = ++bindGen;

        ipcExec.execute(() -> {
            if (gen != bindGen) return;
            CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
            if (!vp.isOk() || vp.uid != expectedUid) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Rejected companion connection: signature verification failed");
                    markTerminalFailure();
                    unbindNowMain(false);
                    notifyListeners(UsbBridgeLogic.REASON_POLICY);
                });
                return;
            }
            if (gen != bindGen) return;

            UsbBridgeProtocol.ServiceProxy proxy = new UsbBridgeProtocol.ServiceProxy(service);
            UsbBridgeProtocol.RegisterReply rep;
            try {
                rep = proxy.registerSession(callbackStub);
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "registerSession failed: " + t.getClass().getSimpleName());
                    recoverFromTransportErrorMain("register_failed");
                });
                return;
            }

            if (rep == null || rep.protocolVersion != UsbBridgeLogic.PROTOCOL_VERSION || rep.sessionToken <= 0) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Companion rejected session registration");
                    markTerminalFailure();
                    unbindNowMain(false);
                    notifyListeners(UsbBridgeLogic.REASON_POLICY);
                });
                return;
            }

            long initSeq = listRpcSeq.incrementAndGet();
            UsbBridgeProtocol.ListDevicesReply initialList = null;
            try {
                initialList = proxy.listDevices(rep.sessionToken);
            } catch (Throwable ignored) {}

            final UsbBridgeProtocol.ListDevicesReply firstList = initialList;
            mainHandler.post(() ->
                completeSessionRegistrationMain(gen, vp.uid, service, proxy, rep, firstList, initSeq));
        });
    }

    private void completeSessionRegistrationMain(
            int gen,
            int uid,
            IBinder service,
            UsbBridgeProtocol.ServiceProxy proxy,
            UsbBridgeProtocol.RegisterReply rep,
            UsbBridgeProtocol.ListDevicesReply initialList,
            long initSeq) {
        if (gen != bindGen || !bindRequested || appCtx == null) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            return;
        }
        if (!shouldBindToCompanion(appCtx)) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            markTerminalFailure();
            unbindNowMain(false);
            notifyListeners(UsbBridgeLogic.REASON_POLICY);
            return;
        }

        unlinkServiceDeathMain();
        IBinder.DeathRecipient dr = () -> mainHandler.post(() -> {
            if (serviceBinder == service) {
                recoverFromTransportErrorMain("binder_died");
            }
        });
        try {
            service.linkToDeath(dr, 0);
        } catch (RemoteException | RuntimeException dead) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            recoverFromTransportErrorMain("dead_on_connect");
            return;
        }

        boundCompanionUid = uid;
        serviceBinder = service;
        serviceDeathRecipient = dr;
        rebindAttempts = 0;

        int sf = (initialList != null) ? initialList.statusFlags : rep.statusFlags;
        List<UsbBridgeLogic.UsbDeviceInfo> devs = (initialList != null && initialList.devices != null)
            ? initialList.devices
            : Collections.emptyList();
        synchronized (stateLock) {
            lastProtocolVersion = rep.protocolVersion;
            lastAppliedListSeq = initSeq;
            lastStatusFlags = sf;
            cachedDevices = devs;
        }
        synchronized (sessionLock) {
            activeSession = new ActiveSession(proxy, service, rep.sessionToken, rep.protocolVersion, uid);
            bindTerminalFailure = false;
            sessionLock.notifyAll();
        }
        if (activeConsumers.get() == 0 && listeners.isEmpty()) {
            scheduleIdleUnbindMain();
        }
        notifyListeners(UsbBridgeLogic.REASON_REFRESH);
    }

    private void scheduleRefreshInternal(int gen, int tok, int reasonCode) {
        ipcExec.execute(() -> {
            ActiveSession s = activeSession;
            if (s == null || gen != bindGen || tok != s.sessionToken) return;
            try {
                long seq = listRpcSeq.incrementAndGet();
                UsbBridgeProtocol.ListDevicesReply rep = s.proxy.listDevices(tok);
                if (rep == null || gen != bindGen || activeSession != s) return;
                synchronized (stateLock) {
                    if (seq >= lastAppliedListSeq) {
                        lastAppliedListSeq = seq;
                        lastStatusFlags = rep.statusFlags;
                        cachedDevices = rep.devices != null ? rep.devices : Collections.emptyList();
                    }
                }
                notifyListeners(reasonCode);
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (gen != bindGen || activeSession != s) return;
                    recoverFromTransportErrorMain("refresh_failed");
                });
            }
        });
    }

    private void unregisterQuietlyAsync(UsbBridgeProtocol.ServiceProxy proxy, int tok) {
        if (proxy == null || tok <= 0) return;
        ipcExec.execute(() -> {
            try {
                proxy.unregisterSession(tok);
            } catch (Throwable ignored) {}
        });
    }

    private void recoverFromTransportErrorMain(String reason) {
        onTransportLostMain(reason);
        unbindNowMain(false);
        Context ctx = appCtx;
        if ((activeConsumers.get() > 0 || !listeners.isEmpty())
                && ctx != null
                && shouldBindToCompanion(ctx)
                && rebindAttempts < MAX_REBIND_ATTEMPTS) {
            long delay = REBIND_BASE_DELAY_MS << rebindAttempts;
            rebindAttempts++;
            mainHandler.removeCallbacks(rebindTask);
            mainHandler.postDelayed(rebindTask, delay);
        } else {
            markTerminalFailure();
        }
    }

    private void rebindIfNeededMain() {
        if (bindRequested || appCtx == null) return;
        if (activeConsumers.get() == 0 && listeners.isEmpty()) return;
        if (!shouldBindToCompanion(appCtx)) {
            markTerminalFailure();
            notifyListeners(UsbBridgeLogic.REASON_POLICY);
            return;
        }
        ensureBoundMain(appCtx);
    }

    private void onTransportLostMain(String reason) {
        ActiveSession prev;
        synchronized (sessionLock) {
            prev = activeSession;
            activeSession = null;
            sessionLock.notifyAll();
        }
        unlinkServiceDeathMain();
        serviceBinder = null;
        verifiedCallbackUid = -1;
        clearCachedState();
        failAllPendingPermissions(PermissionWaiter.LOST);
        if (prev != null) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Companion session lost (" + reason + ")");
        }
        notifyListeners(UsbBridgeLogic.REASON_DETACHED);
    }

    private void scheduleIdleUnbindMain() {
        mainHandler.removeCallbacks(idleUnbindTask);
        if (bindRequested) {
            mainHandler.postDelayed(idleUnbindTask, IDLE_UNBIND_DELAY_MS);
        }
    }

    private void cancelIdleUnbindMain() {
        mainHandler.removeCallbacks(idleUnbindTask);
    }

    private void unbindIfIdleMain() {
        if (activeConsumers.get() > 0 || !listeners.isEmpty()) return;
        unbindNowMain(true);
    }

    private void unbindNowMain(boolean sendUnregister) {
        cancelIdleUnbindMain();
        mainHandler.removeCallbacks(rebindTask);
        bindGen++;
        ActiveSession prev;
        synchronized (sessionLock) {
            prev = activeSession;
            activeSession = null;
            sessionLock.notifyAll();
        }
        if (sendUnregister && prev != null) {
            unregisterQuietlyAsync(prev.proxy, prev.sessionToken);
        }
        unlinkServiceDeathMain();
        serviceBinder = null;
        boundCompanionUid = -1;
        verifiedCallbackUid = -1;
        clearCachedState();
        failAllPendingPermissions(PermissionWaiter.LOST);
        if (bindRequested && appCtx != null) {
            bindRequested = false;
            try {
                appCtx.unbindService(serviceConn);
            } catch (Throwable ignored) {}
        } else {
            bindRequested = false;
        }
    }

    private void unlinkServiceDeathMain() {
        if (serviceBinder != null && serviceDeathRecipient != null) {
            try {
                serviceBinder.unlinkToDeath(serviceDeathRecipient, 0);
            } catch (Throwable ignored) {}
        }
        serviceDeathRecipient = null;
    }

    private void clearCachedState() {
        synchronized (stateLock) {
            lastAppliedListSeq = listRpcSeq.incrementAndGet();
            lastProtocolVersion = 0;
            lastStatusFlags = 0;
            cachedDevices = Collections.emptyList();
        }
    }

    private void markTerminalFailure() {
        synchronized (sessionLock) {
            bindTerminalFailure = true;
            sessionLock.notifyAll();
        }
    }

    private void addPermissionWaiter(UsbBridgeLogic.BusDev key, PermissionWaiter waiter) {
        synchronized (permLock) {
            List<PermissionWaiter> list = pendingPermWaiters.get(key);
            if (list == null) {
                list = new ArrayList<>(2);
                pendingPermWaiters.put(key, list);
            }
            list.add(waiter);
        }
    }

    private void removePermissionWaiter(UsbBridgeLogic.BusDev key, PermissionWaiter waiter) {
        synchronized (permLock) {
            List<PermissionWaiter> list = pendingPermWaiters.get(key);
            if (list == null) return;
            list.remove(waiter);
            if (list.isEmpty()) {
                pendingPermWaiters.remove(key);
            }
        }
    }

    private void completePermissionWaiters(int sessionToken, int bus, int dev, boolean granted) {
        List<PermissionWaiter> matches = null;
        UsbBridgeLogic.BusDev key = new UsbBridgeLogic.BusDev(bus, dev);
        synchronized (permLock) {
            List<PermissionWaiter> list = pendingPermWaiters.get(key);
            if (list != null && !list.isEmpty()) {
                matches = new ArrayList<>(list);
            }
        }
        if (matches == null) return;
        int result = granted ? PermissionWaiter.GRANTED : PermissionWaiter.DENIED;
        for (PermissionWaiter w : matches) {
            if (w.sessionToken == sessionToken) {
                w.complete(result);
            }
        }
    }

    private void failAllPendingPermissions(int outcome) {
        List<PermissionWaiter> all = new ArrayList<>();
        synchronized (permLock) {
            for (List<PermissionWaiter> list : pendingPermWaiters.values()) {
                all.addAll(list);
            }
            pendingPermWaiters.clear();
        }
        for (PermissionWaiter w : all) {
            w.complete(outcome);
        }
    }

    private void notifyListeners(int reasonCode) {
        for (Listener l : listeners) {
            try {
                l.onUsbBridgeUpdated(reasonCode);
            } catch (Throwable ignored) {}
        }
    }
}
