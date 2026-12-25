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
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import java.util.concurrent.CopyOnWriteArrayList;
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

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean serviceEnabledInSettings,
                boolean bound,
                boolean a11yConnected,
                boolean a11yConfirmed,
                boolean a11yFullscreen,
                String scope) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.serviceEnabledInSettings = serviceEnabledInSettings;
            this.bound = bound;
            this.a11yConnected = a11yConnected;
            this.a11yConfirmed = a11yConfirmed;
            this.a11yFullscreen = a11yFullscreen;
            this.scope = scope;
        }
    }

    private static final KeyBridgeClient INSTANCE = new KeyBridgeClient();

    public static KeyBridgeClient getInstance() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Runnable> statusListeners = new CopyOnWriteArrayList<>();

    private Context appCtx;
    private KeyBridgeHost activeHost;
    private boolean bindRequested = false;
    private KeyBridgeProtocol.ServiceProxy serviceProxy;
    private IBinder serviceBinder;
    private IBinder.DeathRecipient serviceDeathRecipient;
    private int sessionToken = 0;
    private int lastStatusFlags = 0;

    private volatile int boundCompanionUid = -1;
    private volatile int verifiedCallbackUid = -1;

    private final Runnable idleUnbindTask = this::unbindIfIdleMain;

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
            mainHandler.post(() -> dispatchIncomingKeyMain(tok, ev, syntheticRelease));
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
            onTransportLostMain("binding_died");
            unbindNowMain(false);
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
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                notifyStatusListeners();
                return;
            }
            if (serviceProxy != null && sessionToken > 0) {
                try {
                    KeyBridgeProtocol.StatusReply st = serviceProxy.getStatus();
                    if (st != null && st.protocolVersion == KeyBridgeLogic.PROTOCOL_VERSION) {
                        lastStatusFlags = st.statusFlags;
                    }
                } catch (RemoteException e) {
                    onTransportLostMain("status_probe_failed");
                }
                notifyStatusListeners();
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
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false, false, false, scope);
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
            state, installed, sigValid, enabled, bound, a11yConn, a11yConf, a11yFull, scope);
    }

    public void attachHost(Context ctx, KeyBridgeHost host) {
        if (ctx == null || host == null) return;
        Context app = ctx.getApplicationContext();
        runOnMain(() -> {
            appCtx = app;
            cancelIdleUnbindMain();
            activeHost = host;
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
            if (!shouldBindToCompanion(app)) {
                if (bindRequested) unbindNowMain(true);
                return;
            }
            if (serviceProxy != null && sessionToken > 0) {
                pushHostStateMain();
            } else {
                ensureBoundMain(app);
            }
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
            if (!ok) {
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
        if (appCtx == null || !bindRequested || service == null) {
            unbindNowMain(false);
            return;
        }
        int uid = KeyBridgeVerifier.getVerifiedPackageUid(appCtx, KeyBridgeLogic.COMPANION_PACKAGE);
        if (uid < Process.FIRST_APPLICATION_UID) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Rejected companion connection: signature verification failed");
            unbindNowMain(false);
            notifyStatusListeners();
            return;
        }
        boundCompanionUid = uid;
        verifiedCallbackUid = -1;

        KeyBridgeProtocol.ServiceProxy proxy = new KeyBridgeProtocol.ServiceProxy(service);
        int scopeId = KeyBridgeLogic.scopeToId(PrefsStore.getKeyBridgeScope(appCtx));
        int role = activeHost != null ? activeHost.getKeyBridgeRole() : KeyBridgeLogic.HOST_ROLE_NONE;
        int flags = activeHost != null ? activeHost.getKeyBridgeHostFlags() : 0;
        int[] rules = KeyBridgeLogic.packCustomRules(PrefsStore.getKeybindings(appCtx));

        try {
            KeyBridgeProtocol.RegisterReply rep = proxy.registerSession(
                callbackStub, scopeId, role, flags, rules, rules.length);
            if (rep == null || rep.protocolVersion != KeyBridgeLogic.PROTOCOL_VERSION || rep.sessionToken <= 0) {
                AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                    "Companion rejected session registration");
                unbindNowMain(false);
                notifyStatusListeners();
                return;
            }

            unlinkServiceDeathMain();
            IBinder.DeathRecipient dr = () -> mainHandler.post(() -> {
                if (serviceBinder == service) {
                    onTransportLostMain("binder_died");
                }
            });
            try {
                service.linkToDeath(dr, 0);
            } catch (RemoteException dead) {
                onTransportLostMain("dead_on_connect");
                return;
            }

            serviceBinder = service;
            serviceDeathRecipient = dr;
            serviceProxy = proxy;
            sessionToken = rep.sessionToken;
            lastStatusFlags = rep.statusFlags;

            if (activeHost != null) {
                nudgeWindowStateChanged(activeHost);
            }
            notifyStatusListeners();
        } catch (Throwable t) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "registerSession failed: " + t.getClass().getSimpleName());
            unbindNowMain(false);
            notifyStatusListeners();
        }
    }

    private void onTransportLostMain(String reason) {
        boolean wasActiveSession = sessionToken > 0;
        unlinkServiceDeathMain();
        serviceProxy = null;
        serviceBinder = null;
        sessionToken = 0;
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
        int[] rules = KeyBridgeLogic.packCustomRules(PrefsStore.getKeybindings(appCtx));
        try {
            serviceProxy.updateHostState(sessionToken, scopeId, role, flags, rules, rules.length);
        } catch (RemoteException e) {
            onTransportLostMain("update_state_failed");
        }
    }

    private void pushInactiveStateMain() {
        if (serviceProxy == null || sessionToken <= 0) return;
        try {
            serviceProxy.updateHostState(
                sessionToken, KeyBridgeLogic.SCOPE_OFF, KeyBridgeLogic.HOST_ROLE_NONE, 0, null, 0);
        } catch (RemoteException e) {
            onTransportLostMain("push_inactive_failed");
        }
    }

    private void dispatchIncomingKeyMain(int tok, KeyEvent ev, boolean syntheticRelease) {
        if (tok != sessionToken || sessionToken <= 0) return;
        KeyBridgeHost host = activeHost;
        if (host == null) return;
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
        if (sendUnregister && serviceProxy != null && sessionToken > 0) {
            try {
                serviceProxy.unregisterSession(sessionToken);
            } catch (Throwable ignored) {}
        }
        unlinkServiceDeathMain();
        serviceProxy = null;
        serviceBinder = null;
        sessionToken = 0;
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
