package today.honkai.oronix.keybridge;

import android.content.Context;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.KeyEvent;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeyBridgeProtocol;

/**
 * Process-local state hub bridging {@link KeyBridgeAccessibilityService} and
 * {@link KeyBridgeIpcService}.
 *
 * Locking invariant: {@link #lock} is a strict leaf mutex and is NEVER held across
 * any Binder call ({@code linkToDeath}, {@code unlinkToDeath}, or {@code FLAG_ONEWAY} sends).
 */
final class KeyBridgeHub {
    private static final String PREFS_NAME = "keybridge_prefs";
    private static final String KEY_MAX_ALLOWED_SCOPE = "max_allowed_scope";

    private static final KeyBridgeHub INSTANCE = new KeyBridgeHub();

    static KeyBridgeHub getInstance() {
        return INSTANCE;
    }

    private static final class FlushBatch {
        final KeyBridgeProtocol.CallbackProxy cb;
        final int sessionToken;
        final int count;
        final int[] seqs;
        final int[] deviceIds;
        final int[] keyCodes;
        final int[] scanCodes;
        final int[] sources;
        final long[] downTimes;

        FlushBatch(KeyBridgeProtocol.CallbackProxy cb, int sessionToken, int count) {
            this.cb = cb;
            this.sessionToken = sessionToken;
            this.count = count;
            this.seqs = new int[count];
            this.deviceIds = new int[count];
            this.keyCodes = new int[count];
            this.scanCodes = new int[count];
            this.sources = new int[count];
            this.downTimes = new long[count];
        }
    }

    private final Object lock = new Object();
    private final AtomicInteger tokenGenerator = new AtomicInteger(0);

    private boolean a11yConnected = false;
    private boolean prefsLoaded = false;
    private int maxAllowedScope = KeyBridgeLogic.SCOPE_SHORTCUTS;
    private String defaultImePkg = "";
    private final KeyBridgeLogic.WindowGate windowGate = new KeyBridgeLogic.WindowGate();
    private final KeyBridgeLogic.InterceptorState interceptor = new KeyBridgeLogic.InterceptorState();
    private final KeyBridgeLogic.InterceptorState.Decision decisionBuf =
        new KeyBridgeLogic.InterceptorState.Decision();
    private final KeyBridgeLogic.InterceptorState.TrackedKey[] flushBuf =
        new KeyBridgeLogic.InterceptorState.TrackedKey[KeyBridgeLogic.InterceptorState.MAX_TRACKED_KEYS];

    private int activeSessionToken = 0;
    private int activeSessionUid = -1;
    private IBinder activeCallbackBinder = null;
    private KeyBridgeProtocol.CallbackProxy activeCallbackProxy = null;
    private IBinder.DeathRecipient activeDeathRecipient = null;
    private int requestedScope = KeyBridgeLogic.SCOPE_OFF;
    private int hostRole = KeyBridgeLogic.HOST_ROLE_NONE;
    private int hostFlags = 0;
    private final int[] customRules = new int[KeyBridgeLogic.MAX_CUSTOM_RULES];
    private int customRuleCount = 0;
    private int outSeq = 0;

    private KeyBridgeHub() {
        for (int i = 0; i < flushBuf.length; i++) {
            flushBuf[i] = new KeyBridgeLogic.InterceptorState.TrackedKey();
        }
    }

    void init(Context ctx) {
        if (ctx == null) return;
        synchronized (lock) {
            if (prefsLoaded) return;
        }
        int saved = KeyBridgeLogic.SCOPE_SHORTCUTS;
        try {
            saved = KeyBridgeLogic.clampMaxAllowedScope(
                ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getInt(KEY_MAX_ALLOWED_SCOPE, KeyBridgeLogic.SCOPE_SHORTCUTS));
        } catch (Throwable ignored) {}
        synchronized (lock) {
            if (!prefsLoaded) {
                maxAllowedScope = saved;
                prefsLoaded = true;
            }
        }
    }

    int getMaxAllowedScope() {
        synchronized (lock) {
            return maxAllowedScope;
        }
    }

    void setMaxAllowedScope(Context ctx, int scope) {
        int clamped = KeyBridgeLogic.clampMaxAllowedScope(scope);
        if (ctx != null) {
            try {
                ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_MAX_ALLOWED_SCOPE, clamped)
                    .apply();
            } catch (Throwable ignored) {}
        }
        FlushBatch batch = null;
        KeyBridgeProtocol.CallbackProxy notifyCb = null;
        int notifyTok = 0;
        int notifyStatus = 0;
        synchronized (lock) {
            int prevMax = maxAllowedScope;
            int oldStatus = statusFlagsLocked();
            maxAllowedScope = clamped;
            prefsLoaded = true;
            if (clamped < prevMax) {
                batch = drainUnreleasedToBatchLocked();
            }
            int newStatus = statusFlagsLocked();
            if (newStatus != oldStatus && activeCallbackProxy != null && activeSessionToken > 0) {
                notifyCb = activeCallbackProxy;
                notifyTok = activeSessionToken;
                notifyStatus = newStatus;
            }
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
        if (notifyCb != null) {
            sendStateChangedSafe(notifyCb, notifyTok, notifyStatus);
        }
    }

    boolean isA11yConnected() {
        synchronized (lock) {
            return a11yConnected;
        }
    }

    boolean isActiveSessionUid(int callingUid) {
        if (callingUid < Process.FIRST_APPLICATION_UID) return false;
        IBinder binder;
        synchronized (lock) {
            if (callingUid != activeSessionUid || activeSessionToken <= 0 || activeCallbackBinder == null) {
                return false;
            }
            binder = activeCallbackBinder;
        }
        return binder.isBinderAlive();
    }

    int getStatusFlags() {
        synchronized (lock) {
            return statusFlagsLocked();
        }
    }

    void onA11yConnected(String imePkg) {
        KeyBridgeProtocol.CallbackProxy notifyCb = null;
        int notifyTok = 0;
        int notifyStatus = 0;
        synchronized (lock) {
            a11yConnected = true;
            defaultImePkg = imePkg != null ? imePkg : "";
            windowGate.reset();
            interceptor.resetAll();
            if (activeCallbackProxy != null && activeSessionToken > 0) {
                notifyCb = activeCallbackProxy;
                notifyTok = activeSessionToken;
                notifyStatus = statusFlagsLocked();
            }
        }
        if (notifyCb != null) {
            sendStateChangedSafe(notifyCb, notifyTok, notifyStatus);
        }
    }

    void onDefaultImeChanged(String imePkg) {
        synchronized (lock) {
            defaultImePkg = imePkg != null ? imePkg : "";
        }
    }

    void onA11yInterrupted() {
        FlushBatch batch;
        synchronized (lock) {
            batch = drainUnreleasedToBatchLocked();
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
    }

    void onA11yDisconnected() {
        FlushBatch batch;
        KeyBridgeProtocol.CallbackProxy notifyCb = null;
        int notifyTok = 0;
        int notifyStatus = 0;
        synchronized (lock) {
            a11yConnected = false;
            batch = drainUnreleasedToBatchLocked();
            windowGate.reset();
            interceptor.resetAll();
            if (activeCallbackProxy != null && activeSessionToken > 0) {
                notifyCb = activeCallbackProxy;
                notifyTok = activeSessionToken;
                notifyStatus = statusFlagsLocked();
            }
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
        if (notifyCb != null) {
            sendStateChangedSafe(notifyCb, notifyTok, notifyStatus);
        }
    }

    void onWindowStateChanged(String pkg, String className, boolean isFullScreen, int windowId) {
        FlushBatch batch = null;
        KeyBridgeProtocol.CallbackProxy notifyCb = null;
        int notifyTok = 0;
        int notifyStatus = 0;
        synchronized (lock) {
            int oldStatus = statusFlagsLocked();
            boolean gateClosed = windowGate.onWindowStateChanged(
                pkg, className, isFullScreen, windowId, defaultImePkg);
            if (gateClosed) {
                batch = drainUnreleasedToBatchLocked();
            }
            int newStatus = statusFlagsLocked();
            if (newStatus != oldStatus && activeCallbackProxy != null && activeSessionToken > 0) {
                notifyCb = activeCallbackProxy;
                notifyTok = activeSessionToken;
                notifyStatus = newStatus;
            }
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
        if (notifyCb != null) {
            sendStateChangedSafe(notifyCb, notifyTok, notifyStatus);
        }
    }

    boolean onKeyEvent(KeyEvent ev, boolean lockedOrNotInteractive) {
        if (ev == null) return false;

        FlushBatch lockFlush = null;
        int disposition;
        boolean hasSyn = false;
        int synSeq = 0;
        int synDeviceId = 0;
        int synKeyCode = 0;
        int synScanCode = 0;
        int synSource = 0;
        long synDownTime = 0L;
        int forwardSeq = 0;
        KeyBridgeProtocol.CallbackProxy cb = null;
        int tok = 0;

        int action = ev.getAction();
        int deviceId = ev.getDeviceId();
        int keyCode = ev.getKeyCode();
        int scanCode = ev.getScanCode();
        int metaState = ev.getMetaState();
        int repeatCount = ev.getRepeatCount();
        int flags = ev.getFlags();
        int source = ev.getSource();
        long downTime = ev.getDownTime();
        long eventTime = ev.getEventTime();

        synchronized (lock) {
            if (lockedOrNotInteractive) {
                lockFlush = drainUnreleasedToBatchLocked();
            }
            boolean sessionAlive = activeCallbackProxy != null && activeSessionToken > 0;
            boolean gateOpen = a11yConnected && sessionAlive && !lockedOrNotInteractive
                && windowGate.isConfirmedOronix();
            int effScope = gateOpen ? resolveEffectiveScopeLocked() : KeyBridgeLogic.SCOPE_OFF;

            interceptor.onKey(
                gateOpen, effScope, action, deviceId, keyCode, scanCode, metaState, repeatCount,
                source, downTime, customRules, customRuleCount, decisionBuf);

            disposition = decisionBuf.disposition;
            if (sessionAlive) {
                cb = activeCallbackProxy;
                tok = activeSessionToken;
                if (decisionBuf.hasSyntheticRelease) {
                    hasSyn = true;
                    synSeq = ++outSeq;
                    synDeviceId = decisionBuf.synDeviceId;
                    synKeyCode = decisionBuf.synKeyCode;
                    synScanCode = decisionBuf.synScanCode;
                    synSource = decisionBuf.synSource;
                    synDownTime = decisionBuf.synDownTime;
                }
                if (disposition == KeyBridgeLogic.InterceptorState.RESULT_CONSUME_AND_FORWARD) {
                    forwardSeq = ++outSeq;
                }
            }
        }

        if (lockFlush != null) {
            sendFlushBatch(lockFlush, eventTime > 0L ? eventTime : SystemClock.uptimeMillis());
        }
        boolean sendOk = true;
        if (hasSyn && cb != null) {
            sendOk = sendKeyEventSafe(
                cb, tok, synSeq, KeyEvent.ACTION_UP, synKeyCode, synScanCode, 0, 0,
                KeyEvent.FLAG_CANCELED, synDeviceId, synSource,
                KeyBridgeLogic.BRIDGE_FLAG_SYNTHETIC_RELEASE, synDownTime,
                eventTime > 0L ? eventTime : SystemClock.uptimeMillis());
        }
        if (sendOk && disposition == KeyBridgeLogic.InterceptorState.RESULT_CONSUME_AND_FORWARD && cb != null) {
            sendKeyEventSafe(
                cb, tok, forwardSeq, action, keyCode, scanCode, metaState, repeatCount,
                flags, deviceId, source, 0, downTime, eventTime);
        }

        return disposition != KeyBridgeLogic.InterceptorState.RESULT_PASS_THROUGH;
    }

    KeyBridgeProtocol.RegisterReply registerSession(
            int callerUid,
            int clientProtocolVersion,
            IBinder callbackBinder,
            int reqScope,
            int role,
            int flags,
            int[] rules,
            int ruleCount) {
        if (clientProtocolVersion != KeyBridgeLogic.PROTOCOL_VERSION || callbackBinder == null) {
            return new KeyBridgeProtocol.RegisterReply(
                KeyBridgeLogic.PROTOCOL_VERSION, 0, getStatusFlags());
        }

        int token = nextPositiveToken();
        final AtomicBoolean died = new AtomicBoolean(false);
        IBinder.DeathRecipient dr = () -> {
            died.set(true);
            onBinderDied(token);
        };
        try {
            callbackBinder.linkToDeath(dr, 0);
        } catch (RemoteException | RuntimeException e) {
            return new KeyBridgeProtocol.RegisterReply(
                KeyBridgeLogic.PROTOCOL_VERSION, 0, getStatusFlags());
        }

        IBinder oldBinder = null;
        IBinder.DeathRecipient oldDr = null;
        FlushBatch oldFlush = null;
        int statusFlags;
        boolean aborted = false;

        synchronized (lock) {
            if (died.get() || !callbackBinder.isBinderAlive()) {
                aborted = true;
                statusFlags = statusFlagsLocked();
            } else {
                oldBinder = activeCallbackBinder;
                oldDr = activeDeathRecipient;
                oldFlush = drainUnreleasedToBatchLocked();

                activeSessionToken = token;
                activeSessionUid = callerUid;
                activeCallbackBinder = callbackBinder;
                activeCallbackProxy = new KeyBridgeProtocol.CallbackProxy(callbackBinder);
                activeDeathRecipient = dr;
                requestedScope = reqScope;
                hostRole = role;
                hostFlags = flags;
                copyCustomRulesLocked(rules, ruleCount);
                outSeq = 0;
                statusFlags = statusFlagsLocked();
            }
        }

        if (aborted) {
            unlinkQuietly(callbackBinder, dr);
            return new KeyBridgeProtocol.RegisterReply(
                KeyBridgeLogic.PROTOCOL_VERSION, 0, statusFlags);
        }

        sendFlushBatch(oldFlush, SystemClock.uptimeMillis());
        if (oldBinder != null && oldDr != null) {
            unlinkQuietly(oldBinder, oldDr);
        }

        return new KeyBridgeProtocol.RegisterReply(KeyBridgeLogic.PROTOCOL_VERSION, token, statusFlags);
    }

    void updateHostState(
            int callerUid,
            int sessionToken,
            int reqScope,
            int role,
            int flags,
            int[] rules,
            int ruleCount) {
        FlushBatch batch = null;
        synchronized (lock) {
            if (sessionToken != activeSessionToken || callerUid != activeSessionUid
                    || activeCallbackProxy == null) {
                return;
            }
            boolean wasActive = a11yConnected && windowGate.isConfirmedOronix()
                && resolveEffectiveScopeLocked() > KeyBridgeLogic.SCOPE_OFF;
            requestedScope = reqScope;
            hostRole = role;
            hostFlags = flags;
            copyCustomRulesLocked(rules, ruleCount);
            boolean isActiveNow = a11yConnected && windowGate.isConfirmedOronix()
                && resolveEffectiveScopeLocked() > KeyBridgeLogic.SCOPE_OFF;
            if (wasActive && !isActiveNow) {
                batch = drainUnreleasedToBatchLocked();
            }
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
    }

    void unregisterSession(int callerUid, int sessionToken) {
        FlushBatch batch = null;
        IBinder oldBinder = null;
        IBinder.DeathRecipient oldDr = null;
        synchronized (lock) {
            if (sessionToken != activeSessionToken || callerUid != activeSessionUid) {
                return;
            }
            batch = drainUnreleasedToBatchLocked();
            oldBinder = activeCallbackBinder;
            oldDr = activeDeathRecipient;
            clearSessionLocked();
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
        if (oldBinder != null && oldDr != null) {
            unlinkQuietly(oldBinder, oldDr);
        }
    }

    void clearSessionOnUnbind() {
        FlushBatch batch = null;
        IBinder oldBinder = null;
        IBinder.DeathRecipient oldDr = null;
        synchronized (lock) {
            if (activeSessionToken <= 0 && activeCallbackBinder == null) {
                return;
            }
            batch = drainUnreleasedToBatchLocked();
            oldBinder = activeCallbackBinder;
            oldDr = activeDeathRecipient;
            clearSessionLocked();
        }
        sendFlushBatch(batch, SystemClock.uptimeMillis());
        if (oldBinder != null && oldDr != null) {
            unlinkQuietly(oldBinder, oldDr);
        }
    }

    private void onBinderDied(int sessionToken) {
        onSessionRemoteFailed(sessionToken);
    }

    private void onSessionRemoteFailed(int sessionToken) {
        IBinder oldBinder = null;
        IBinder.DeathRecipient oldDr = null;
        synchronized (lock) {
            if (sessionToken != activeSessionToken) return;
            /* Retain tracked slots as already-released so stray physical UPs are absorbed. */
            interceptor.drainUnreleasedForGateClose(null);
            oldBinder = activeCallbackBinder;
            oldDr = activeDeathRecipient;
            clearSessionLocked();
        }
        if (oldBinder != null && oldDr != null) {
            unlinkQuietly(oldBinder, oldDr);
        }
    }

    private void clearSessionLocked() {
        activeSessionToken = 0;
        activeSessionUid = -1;
        activeCallbackBinder = null;
        activeCallbackProxy = null;
        activeDeathRecipient = null;
        requestedScope = KeyBridgeLogic.SCOPE_OFF;
        hostRole = KeyBridgeLogic.HOST_ROLE_NONE;
        hostFlags = 0;
        customRuleCount = 0;
        outSeq = 0;
    }

    private void copyCustomRulesLocked(int[] rules, int count) {
        if (rules == null || count <= 0) {
            customRuleCount = 0;
            return;
        }
        int limit = Math.min(count, rules.length);
        int out = 0;
        for (int i = 0; i < limit && out < customRules.length; i++) {
            int rule = rules[i];
            if (KeyBridgeLogic.isValidCustomRule(rule)) {
                customRules[out++] = rule;
            }
        }
        customRuleCount = out;
    }

    private int resolveEffectiveScopeLocked() {
        return KeyBridgeLogic.resolveEffectiveScope(
            requestedScope, maxAllowedScope, hostRole, hostFlags, windowGate.isConfirmedFullScreen());
    }

    private int statusFlagsLocked() {
        boolean sessionAlive = activeCallbackProxy != null && activeSessionToken > 0;
        int eff = (a11yConnected && sessionAlive && windowGate.isConfirmedOronix())
            ? resolveEffectiveScopeLocked() : KeyBridgeLogic.SCOPE_OFF;
        return KeyBridgeLogic.packStatusFlags(
            a11yConnected, windowGate.isConfirmedOronix(), windowGate.isConfirmedFullScreen(),
            maxAllowedScope, eff);
    }

    private FlushBatch drainUnreleasedToBatchLocked() {
        int n = interceptor.drainUnreleasedForGateClose(flushBuf);
        if (n <= 0 || activeCallbackProxy == null || activeSessionToken <= 0) {
            return null;
        }
        FlushBatch batch = new FlushBatch(activeCallbackProxy, activeSessionToken, n);
        for (int i = 0; i < n; i++) {
            KeyBridgeLogic.InterceptorState.TrackedKey tk = flushBuf[i];
            batch.seqs[i] = ++outSeq;
            batch.deviceIds[i] = tk.deviceId;
            batch.keyCodes[i] = tk.keyCode;
            batch.scanCodes[i] = tk.scanCode;
            batch.sources[i] = tk.source;
            batch.downTimes[i] = tk.downTime;
        }
        return batch;
    }

    private void sendFlushBatch(FlushBatch batch, long eventTime) {
        if (batch == null || batch.cb == null || batch.count <= 0) return;
        for (int i = 0; i < batch.count; i++) {
            if (!sendKeyEventSafe(
                    batch.cb, batch.sessionToken, batch.seqs[i], KeyEvent.ACTION_UP,
                    batch.keyCodes[i], batch.scanCodes[i], 0, 0, KeyEvent.FLAG_CANCELED,
                    batch.deviceIds[i], batch.sources[i],
                    KeyBridgeLogic.BRIDGE_FLAG_SYNTHETIC_RELEASE, batch.downTimes[i], eventTime)) {
                return;
            }
        }
    }

    private boolean sendKeyEventSafe(
            KeyBridgeProtocol.CallbackProxy cb,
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
        try {
            cb.sendKeyEvent(
                tok, seq, action, keyCode, scanCode, metaState, repeatCount,
                flags, deviceId, source, bridgeFlags, downTime, eventTime);
            return true;
        } catch (RemoteException | RuntimeException e) {
            onSessionRemoteFailed(tok);
            return false;
        }
    }

    private void sendStateChangedSafe(KeyBridgeProtocol.CallbackProxy cb, int tok, int statusFlags) {
        try {
            cb.sendStateChanged(tok, statusFlags);
        } catch (RemoteException | RuntimeException e) {
            onSessionRemoteFailed(tok);
        }
    }

    private int nextPositiveToken() {
        for (;;) {
            int cur = tokenGenerator.get();
            int next = (cur >= Integer.MAX_VALUE - 1) ? 1 : cur + 1;
            if (tokenGenerator.compareAndSet(cur, next)) return next;
        }
    }

    private static void unlinkQuietly(IBinder binder, IBinder.DeathRecipient dr) {
        try {
            binder.unlinkToDeath(dr, 0);
        } catch (Throwable ignored) {}
    }
}
