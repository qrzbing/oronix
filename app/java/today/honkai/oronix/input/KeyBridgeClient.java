package today.honkai.oronix.input;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;

/**
 * Main-app client managing bound Binder IPC sessions with the standalone zero-network
 * {@code today.honkai.oronix.keybridge} companion APK.
 *
 * Zero-wake guarantee: {@code bindService()} is NEVER called unless the companion APK is installed,
 * matches Oronix's SHA-256 signing certificate, is enabled in Android Accessibility Settings, and
 * Oronix's KeyBridge scope is not {@code off}.
 */
public final class KeyBridgeClient {
    private static final String LOG_SOURCE = "KeyBridge";
    private static final long IDLE_UNBIND_DELAY_MS = 5_000L;
    private static final int MAX_REBIND_ATTEMPTS = 3;
    private static final long REBIND_BASE_DELAY_MS = 250L;

    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        NOT_ENABLED,
        DISABLED_IN_ORONIX,
        CONNECTING,
        CONNECTED
    }

    public static final class StatusSnapshot {
        public final CompanionState state;
        public final boolean installed;
        public final boolean signatureValid;
        public final boolean serviceEnabledInSettings;
        public final boolean bound;
        public final boolean a11yConnected;
        public final boolean a11yConfirmed;
        public final boolean a11yFullscreen;
        public final String scope;
        public final int requestedScope;
        public final int maxAllowedScope;
        public final int effectiveScope;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean serviceEnabledInSettings,
                boolean bound,
                boolean a11yConnected,
                boolean a11yConfirmed,
                boolean a11yFullscreen,
                String scope,
                int requestedScope,
                int maxAllowedScope,
                int effectiveScope) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.serviceEnabledInSettings = serviceEnabledInSettings;
            this.bound = bound;
            this.a11yConnected = a11yConnected;
            this.a11yConfirmed = a11yConfirmed;
            this.a11yFullscreen = a11yFullscreen;
            this.scope = scope;
            this.requestedScope = requestedScope;
            this.maxAllowedScope = maxAllowedScope;
            this.effectiveScope = effectiveScope;
        }
    }

    private static final KeyBridgeClient INSTANCE = new KeyBridgeClient();

    public static KeyBridgeClient getInstance() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ipcExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Oronix-KeyBridge-IPC");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Runnable> statusListeners = new CopyOnWriteArrayList<>();

    private volatile Context appCtx;
    private KeyBridgeHost activeHost;
    private long activeHostAttachedAtMs = 0L;
    private boolean bindRequested = false;
    private volatile int bindGen = 0;
    private int rebindAttempts = 0;
    private KeyBridgeProtocol.ServiceProxy serviceProxy;
    private IBinder serviceBinder;
    private IBinder.DeathRecipient serviceDeathRecipient;
    private int sessionToken = 0;
    private long lastKeySeq = 0L;
    private int lastStatusFlags = 0;

    private volatile int boundCompanionUid = -1;
    private volatile int verifiedCallbackUid = -1;

    private final Runnable idleUnbindTask = this::unbindIfIdleMain;
    private final Runnable rebindTask = this::rebindIfNeededMain;

    private final KeyBridgeProtocol.CallbackStub callbackStub = new KeyBridgeProtocol.CallbackStub() {
        @Override
        protected boolean isCallerAuthorized(int callingUid) {
            int expected = boundCompanionUid;
            if (expected < Process.FIRST_APPLICATION_UID || callingUid != expected) {
                return false;
            }
            if (verifiedCallbackUid == callingUid) {
                return true;
            }
            Context ctx = appCtx;
            if (ctx != null && KeyBridgeVerifier.verifyPeer(ctx, callingUid, KeyBridgeLogic.COMPANION_PACKAGE)) {
                verifiedCallbackUid = callingUid;
                return true;
            }
            return false;
        }

        @Override
        protected void onKeyEvent(
                int tok,
                int seq,
                int action,
                int keyCode,
                int scanCode,
                int metaState,
                int repeatCount,
                int flags,
                int deviceId,
                int source,
                int bridgeFlags,
                long downTime,
                long eventTime) {
            KeyEvent ev = new KeyEvent(
                downTime, eventTime, action, keyCode, repeatCount,
                metaState, deviceId, scanCode, flags, source);
            boolean syntheticRelease = (bridgeFlags & KeyBridgeLogic.BRIDGE_FLAG_SYNTHETIC_RELEASE) != 0;
            mainHandler.post(() -> dispatchIncomingKeyMain(tok, seq, ev, syntheticRelease));
        }

        @Override
        protected void onStateChanged(int tok, int statusFlags) {
            mainHandler.post(() -> {
                if (tok != sessionToken || sessionToken <= 0) return;
                int prevFlags = lastStatusFlags;
                if (prevFlags != statusFlags) {
                    lastStatusFlags = statusFlags;
                    boolean justConnected = (prevFlags & KeyBridgeLogic.STATUS_A11Y_CONNECTED) == 0
                        && (statusFlags & KeyBridgeLogic.STATUS_A11Y_CONNECTED) != 0;
                    if (justConnected && (statusFlags & KeyBridgeLogic.STATUS_A11Y_CONFIRMED) == 0
                            && activeHost != null) {
                        nudgeWindowStateChanged(activeHost);
                    }
                    notifyStatusListeners();
                }
            });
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
            onTransportLostMain("null_binding");
            unbindNowMain(false);
        }
    };

    private KeyBridgeClient() {}

    public void addStatusListener(Context ctx, Runnable listener) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (listener == null) return;
        statusListeners.addIfAbsent(listener);
        runOnMain(() -> {
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (appCtx != null && shouldBindToCompanion(appCtx)) {
                ensureBoundMain(appCtx);
            }
        });
    }

    public void removeStatusListener(Runnable listener) {
        if (listener == null) return;
        statusListeners.remove(listener);
        runOnMain(() -> {
            if (activeHost == null && statusListeners.isEmpty()) {
                scheduleIdleUnbindMain();
            }
        });
    }

    public void refreshStatus(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            rebindAttempts = 0;
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                notifyStatusListeners();
                return;
            }
            if (serviceProxy != null && sessionToken > 0) {
                final KeyBridgeProtocol.ServiceProxy proxy = serviceProxy;
                final int tok = sessionToken;
                final int gen = bindGen;
                ipcExec.execute(() -> {
                    try {
                        KeyBridgeProtocol.StatusReply st = proxy.getStatus();
                        mainHandler.post(() -> {
                            if (gen != bindGen || tok != sessionToken) return;
                            if (st != null && st.protocolVersion == KeyBridgeLogic.PROTOCOL_VERSION) {
                                if (lastStatusFlags != st.statusFlags) {
                                    lastStatusFlags = st.statusFlags;
                                    notifyStatusListeners();
                                }
                            }
                        });
                    } catch (Throwable t) {
                        mainHandler.post(() -> {
                            if (gen != bindGen || tok != sessionToken) return;
                            recoverFromTransportErrorMain("status_probe_failed");
                        });
                    }
                });
            } else if (activeHost != null || !statusListeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyStatusListeners();
            }
        });
    }

    public StatusSnapshot getStatusSnapshot(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : appCtx;
        String scope = c != null ? PrefsStore.getKeyBridgeScope(c) : KeyBridgeLogic.DEFAULT_SCOPE;
        int requestedScope = KeyBridgeLogic.scopeToId(scope);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false, false, false,
                scope, requestedScope, 0, KeyBridgeLogic.SCOPE_OFF);
        }
        boolean installed = KeyBridgeVerifier.isPackageInstalled(c, KeyBridgeLogic.COMPANION_PACKAGE);
        boolean sigValid = installed
            && KeyBridgeVerifier.verifyInstalledPackage(c, KeyBridgeLogic.COMPANION_PACKAGE);
        boolean enabled = sigValid && isServiceEnabledInSettings(c);
        boolean bound = serviceProxy != null && sessionToken > 0;
        int sf = bound ? lastStatusFlags : 0;
        boolean a11yConn = (sf & KeyBridgeLogic.STATUS_A11Y_CONNECTED) != 0;
        boolean a11yConf = (sf & KeyBridgeLogic.STATUS_A11Y_CONFIRMED) != 0;
        boolean a11yFull = (sf & KeyBridgeLogic.STATUS_A11Y_FULLSCREEN) != 0;
        int maxAllowedScope = bound ? KeyBridgeLogic.statusMaxAllowedScope(sf) : 0;
        int effectiveScope = (bound && a11yConn && requestedScope > KeyBridgeLogic.SCOPE_OFF)
            ? Math.min(requestedScope, maxAllowedScope)
            : KeyBridgeLogic.SCOPE_OFF;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabled) {
            state = CompanionState.NOT_ENABLED;
        } else if (KeyBridgeLogic.SCOPE_KEY_OFF.equals(scope)) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (bound && a11yConn) {
            state = CompanionState.CONNECTED;
        } else {
            state = CompanionState.CONNECTING;
        }
        return new StatusSnapshot(
            state, installed, sigValid, enabled, bound, a11yConn, a11yConf, a11yFull,
            scope, requestedScope, maxAllowedScope, effectiveScope);
    }

    public void attachHost(Context ctx, KeyBridgeHost host) {
        if (ctx == null || host == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            cancelIdleUnbindMain();
            rebindAttempts = 0;
            if (activeHost != host) {
                activeHost = host;
                activeHostAttachedAtMs = SystemClock.uptimeMillis();
            }
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                return;
            }
            if (serviceProxy != null && sessionToken > 0) {
                pushHostStateMain();
                nudgeWindowStateChanged(host);
            } else {
                ensureBoundMain(app);
            }
        });
    }

    public void updateHost(Context ctx, KeyBridgeHost host) {
        if (ctx == null || host == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            if (activeHost != host) return;
            if (serviceProxy != null && sessionToken > 0) {
                if (KeyBridgeLogic.SCOPE_KEY_OFF.equals(PrefsStore.getKeyBridgeScope(app))) {
                    unbindNowMain(true);
                } else {
                    pushHostStateMain();
                }
                return;
            }
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                return;
            }
            ensureBoundMain(app);
        });
    }

    public void detachHost(KeyBridgeHost host) {
        if (host == null) return;
        runOnMain(() -> {
            if (activeHost != host) return;
            activeHost = null;
            if (serviceProxy != null && sessionToken > 0) {
                pushInactiveStateMain();
            }
            if (statusListeners.isEmpty()) {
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
                notifyStatusListeners();
                return;
            }
            if (serviceProxy != null && sessionToken > 0) {
                pushHostStateMain();
                notifyStatusListeners();
            } else if (activeHost != null || !statusListeners.isEmpty()) {
                ensureBoundMain(app);
            } else {
                notifyStatusListeners();
            }
        });
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private boolean shouldBindToCompanion(Context ctx) {
        if (ctx == null) return false;
        if (KeyBridgeLogic.SCOPE_KEY_OFF.equals(PrefsStore.getKeyBridgeScope(ctx))) {
            return false;
        }
        int uid = KeyBridgeVerifier.getVerifiedPackageUid(ctx, KeyBridgeLogic.COMPANION_PACKAGE);
        if (uid < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        return isServiceEnabledInSettings(ctx);
    }

    private static boolean isServiceEnabledInSettings(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return KeyBridgeLogic.isServiceEnabledInSettingsString(
                enabled, KeyBridgeLogic.COMPANION_PACKAGE, KeyBridgeLogic.COMPANION_A11Y_SERVICE_CLASS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void ensureBoundMain(Context ctx) {
        mainHandler.removeCallbacks(rebindTask);
        if (bindRequested) return;
        int uid = KeyBridgeVerifier.getVerifiedPackageUid(ctx, KeyBridgeLogic.COMPANION_PACKAGE);
        if (uid < Process.FIRST_APPLICATION_UID) {
            return;
        }
        boundCompanionUid = uid;
        verifiedCallbackUid = -1;
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(
            KeyBridgeLogic.COMPANION_PACKAGE, KeyBridgeLogic.COMPANION_IPC_SERVICE_CLASS));
        try {
            boolean ok = ctx.bindService(intent, serviceConn, Context.BIND_AUTO_CREATE);
            bindRequested = ok;
            if (ok) {
                bindGen++;
            } else {
                boundCompanionUid = -1;
            }
            notifyStatusListeners();
        } catch (Throwable t) {
            bindRequested = false;
            boundCompanionUid = -1;
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "bindService failed: " + t.getClass().getSimpleName());
        }
    }

    private void onServiceConnectedMain(IBinder service) {
        final Context ctx = appCtx;
        if (ctx == null || !bindRequested || service == null) {
            unbindNowMain(false);
            return;
        }
        final int expectedUid = boundCompanionUid;
        verifiedCallbackUid = -1;
        final int gen = ++bindGen;
        final int scopeId = KeyBridgeLogic.scopeToId(PrefsStore.getKeyBridgeScope(ctx));
        final int role = activeHost != null ? activeHost.getKeyBridgeRole() : KeyBridgeLogic.HOST_ROLE_NONE;
        final int flags = activeHost != null ? activeHost.getKeyBridgeHostFlags() : 0;
        final int[] rules = KeybindingLogic.packCustomRules(PrefsStore.getKeybindings(ctx));

        ipcExec.execute(() -> {
            if (gen != bindGen) return;
            int uid = KeyBridgeVerifier.getVerifiedPackageUid(ctx, KeyBridgeLogic.COMPANION_PACKAGE);
            if (uid < Process.FIRST_APPLICATION_UID || uid != expectedUid) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Rejected companion connection: signature verification failed");
                    unbindNowMain(false);
                    notifyStatusListeners();
                });
                return;
            }
            if (gen != bindGen) return;

            KeyBridgeProtocol.ServiceProxy proxy = new KeyBridgeProtocol.ServiceProxy(service);
            KeyBridgeProtocol.RegisterReply rep;
            try {
                rep = proxy.registerSession(callbackStub, scopeId, role, flags, rules, rules.length);
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "registerSession failed: " + t.getClass().getSimpleName());
                    recoverFromTransportErrorMain("register_failed");
                });
                return;
            }

            if (rep == null || rep.protocolVersion != KeyBridgeLogic.PROTOCOL_VERSION || rep.sessionToken <= 0) {
                mainHandler.post(() -> {
                    if (gen != bindGen) return;
                    AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                        "Companion rejected session registration");
                    unbindNowMain(false);
                    notifyStatusListeners();
                });
                return;
            }

            mainHandler.post(() -> completeSessionRegistrationMain(gen, uid, service, proxy, rep));
        });
    }

    private void completeSessionRegistrationMain(
            int gen,
            int uid,
            IBinder service,
            KeyBridgeProtocol.ServiceProxy proxy,
            KeyBridgeProtocol.RegisterReply rep) {
        if (gen != bindGen || !bindRequested || appCtx == null) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            return;
        }
        if (!shouldBindToCompanion(appCtx)) {
            unregisterQuietlyAsync(proxy, rep.sessionToken);
            unbindNowMain(false);
            notifyStatusListeners();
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
        serviceProxy = proxy;
        sessionToken = rep.sessionToken;
        lastKeySeq = 0L;
        lastStatusFlags = rep.statusFlags;
        rebindAttempts = 0;

        /* Sync latest host state in case activeHost or config changed while registerSession ran off-main. */
        if (activeHost != null) {
            pushHostStateMain();
            nudgeWindowStateChanged(activeHost);
        } else {
            pushInactiveStateMain();
        }
        notifyStatusListeners();
    }

    private void unregisterQuietlyAsync(KeyBridgeProtocol.ServiceProxy proxy, int tok) {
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
        if ((activeHost != null || !statusListeners.isEmpty())
                && ctx != null
                && rebindAttempts < MAX_REBIND_ATTEMPTS) {
            long delay = REBIND_BASE_DELAY_MS << rebindAttempts;
            rebindAttempts++;
            mainHandler.removeCallbacks(rebindTask);
            mainHandler.postDelayed(rebindTask, delay);
        }
    }

    private void rebindIfNeededMain() {
        if (bindRequested || appCtx == null) return;
        if (activeHost == null && statusListeners.isEmpty()) return;
        if (!shouldBindToCompanion(appCtx)) {
            notifyStatusListeners();
            return;
        }
        ensureBoundMain(appCtx);
    }

    private void onTransportLostMain(String reason) {
        boolean wasActiveSession = sessionToken > 0;
        unlinkServiceDeathMain();
        serviceProxy = null;
        serviceBinder = null;
        sessionToken = 0;
        lastKeySeq = 0L;
        lastStatusFlags = 0;
        verifiedCallbackUid = -1;
        if (wasActiveSession && activeHost != null) {
            activeHost.onKeyBridgeDisconnected();
        }
        if (wasActiveSession) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Companion session lost (" + reason + ")");
        }
        notifyStatusListeners();
    }

    private void pushHostStateMain() {
        if (appCtx == null || serviceProxy == null || sessionToken <= 0) return;
        int scopeId = KeyBridgeLogic.scopeToId(PrefsStore.getKeyBridgeScope(appCtx));
        int role = activeHost != null ? activeHost.getKeyBridgeRole() : KeyBridgeLogic.HOST_ROLE_NONE;
        int flags = activeHost != null ? activeHost.getKeyBridgeHostFlags() : 0;
        int[] rules = KeybindingLogic.packCustomRules(PrefsStore.getKeybindings(appCtx));
        try {
            serviceProxy.updateHostState(sessionToken, scopeId, role, flags, rules, rules.length);
        } catch (RemoteException | RuntimeException e) {
            recoverFromTransportErrorMain("update_state_failed");
        }
    }

    private void pushInactiveStateMain() {
        if (serviceProxy == null || sessionToken <= 0) return;
        try {
            serviceProxy.updateHostState(
                sessionToken, KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.HOST_ROLE_NONE, 0, null, 0);
        } catch (RemoteException | RuntimeException e) {
            recoverFromTransportErrorMain("push_inactive_failed");
        }
    }

    private void dispatchIncomingKeyMain(int tok, long seq, KeyEvent ev, boolean syntheticRelease) {
        if (tok != sessionToken || sessionToken <= 0) return;
        if (!syntheticRelease && seq <= lastKeySeq) return;
        if (seq > lastKeySeq) lastKeySeq = seq;
        KeyBridgeHost host = activeHost;
        if (host == null) return;
        if (!syntheticRelease
                && ev.getAction() == KeyEvent.ACTION_DOWN
                && ev.getEventTime() > 0L
                && ev.getEventTime() < activeHostAttachedAtMs) {
            return;
        }
        if (!syntheticRelease && (host.getKeyBridgeHostFlags() & KeyBridgeLogic.HOST_FLAG_ACTIVE) == 0) {
            return;
        }
        host.onBridgedKeyEvent(ev, syntheticRelease);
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
        if (activeHost != null || !statusListeners.isEmpty()) return;
        unbindNowMain(true);
    }

    private void unbindNowMain(boolean sendUnregister) {
        cancelIdleUnbindMain();
        mainHandler.removeCallbacks(rebindTask);
        bindGen++;
        boolean wasActiveSession = sessionToken > 0;
        if (sendUnregister && serviceProxy != null && sessionToken > 0) {
            try {
                serviceProxy.unregisterSession(sessionToken);
            } catch (Throwable ignored) {}
        }
        unlinkServiceDeathMain();
        serviceProxy = null;
        serviceBinder = null;
        sessionToken = 0;
        lastKeySeq = 0L;
        lastStatusFlags = 0;
        boundCompanionUid = -1;
        verifiedCallbackUid = -1;
        if (bindRequested && appCtx != null) {
            bindRequested = false;
            try {
                appCtx.unbindService(serviceConn);
            } catch (Throwable ignored) {}
        } else {
            bindRequested = false;
        }
        if (wasActiveSession && activeHost != null) {
            activeHost.onKeyBridgeDisconnected();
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

    private void notifyStatusListeners() {
        for (Runnable r : statusListeners) {
            try {
                r.run();
            } catch (Throwable ignored) {}
        }
    }

    private static void nudgeWindowStateChanged(KeyBridgeHost host) {
        if (host == null) return;
        if ((host.getKeyBridgeHostFlags() & KeyBridgeLogic.HOST_FLAG_ACTIVE) == 0) return;
        View anchor = host.getKeyBridgeAnchorView();
        if (anchor != null && anchor.isAttachedToWindow() && anchor.isShown()) {
            try {
                anchor.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
            } catch (Throwable ignored) {}
        }
    }
}
