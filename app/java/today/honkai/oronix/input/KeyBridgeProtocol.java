package today.honkai.oronix.input;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.KeyEvent;

/**
 * Compact hand-written Binder/Parcel IPC wire contract shared between Oronix and
 * the standalone zero-network KeyBridge companion APK.
 *
 * Security invariants:
 * - Every Stub enforces caller authorization in {@code onTransact()} BEFORE reading any Parcel bytes.
 * - {@code TX_CB_KEY_EVENT} carries a fixed 60-byte primitive payload (11 ints + 2 longs), zero Parcelables.
 * - All incoming primitive bounds are validated before dispatching to business logic.
 */
public final class KeyBridgeProtocol {
    public static final String SERVICE_DESCRIPTOR = "today.honkai.oronix.input.IKeyBridgeService";
    public static final String CALLBACK_DESCRIPTOR = "today.honkai.oronix.input.IKeyBridgeCallback";
    public static final int PROTOCOL_VERSION = KeyBridgeLogic.PROTOCOL_VERSION;

    /* IKeyBridgeService transactions. */
    public static final int TX_GET_STATUS = IBinder.FIRST_CALL_TRANSACTION;          /* sync */
    public static final int TX_REGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 1;/* sync */
    public static final int TX_UPDATE_HOST_STATE = IBinder.FIRST_CALL_TRANSACTION + 2;/* oneway */
    public static final int TX_UNREGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 3;/* oneway */

    /* IKeyBridgeCallback transactions. */
    public static final int TX_CB_KEY_EVENT = IBinder.FIRST_CALL_TRANSACTION;        /* oneway, 60B payload */
    public static final int TX_CB_STATE_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 1;/* oneway */

    private static final int MAX_KEYCODE = KeyBridgeLogic.MAX_KEYCODE;
    private static final int MAX_SCANCODE = 65535;

    private KeyBridgeProtocol() {}

    public static final class StatusReply {
        public final int protocolVersion;
        public final int statusFlags;

        public StatusReply(int protocolVersion, int statusFlags) {
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
        }
    }

    public static final class RegisterReply {
        public final int protocolVersion;
        public final int sessionToken;
        public final int statusFlags;

        public RegisterReply(int protocolVersion, int sessionToken, int statusFlags) {
            this.protocolVersion = protocolVersion;
            this.sessionToken = sessionToken;
            this.statusFlags = statusFlags;
        }
    }

    /* ======================== SERVICE STUB & PROXY ======================== */

    public abstract static class ServiceStub extends Binder {
        protected ServiceStub() {
            attachInterface(null, SERVICE_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract int onGetStatus();

        protected abstract RegisterReply onRegisterSession(
            int callingUid,
            int clientProtocolVersion,
            IBinder callbackBinder,
            int requestedScope,
            int hostRole,
            int hostFlags,
            int[] packedCustomRules,
            int customRuleCount);

        protected abstract void onUpdateHostState(
            int callingUid,
            int sessionToken,
            int requestedScope,
            int hostRole,
            int hostFlags,
            int[] packedCustomRules,
            int customRuleCount);

        protected abstract void onUnregisterSession(int callingUid, int sessionToken);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                /* Enforce peer authorization BEFORE touching a single Parcel byte. */
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized KeyBridge service caller");
                }
                switch (code) {
                    case TX_GET_STATUS: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int statusFlags = onGetStatus();
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(PROTOCOL_VERSION);
                            reply.writeInt(statusFlags);
                        }
                        return true;
                    }
                    case TX_REGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int clientVer = data.readInt();
                        IBinder cbBinder = data.readStrongBinder();
                        int reqScope = data.readInt();
                        int hostRole = data.readInt();
                        int hostFlags = data.readInt() & KeyBridgeLogic.HOST_FLAG_VALID_MASK;
                        int ruleCount = data.readInt();
                        if (ruleCount < 0 || ruleCount > KeyBridgeLogic.MAX_CUSTOM_RULES) {
                            throw new IllegalArgumentException("Invalid customRuleCount: " + ruleCount);
                        }
                        int[] rules = ruleCount > 0 ? new int[ruleCount] : null;
                        for (int i = 0; i < ruleCount; i++) {
                            rules[i] = data.readInt();
                        }
                        int clampedScope = clampScope(reqScope);
                        int clampedRole = clampRole(hostRole);
                        RegisterReply res = onRegisterSession(
                            callingUid, clientVer, cbBinder, clampedScope, clampedRole, hostFlags, rules, ruleCount);
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(res != null ? res.protocolVersion : PROTOCOL_VERSION);
                            reply.writeInt(res != null ? res.sessionToken : 0);
                            reply.writeInt(res != null ? res.statusFlags : 0);
                        }
                        return true;
                    }
                    case TX_UPDATE_HOST_STATE: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int reqScope = data.readInt();
                        int hostRole = data.readInt();
                        int hostFlags = data.readInt() & KeyBridgeLogic.HOST_FLAG_VALID_MASK;
                        int ruleCount = data.readInt();
                        if (sessionToken <= 0 || ruleCount < 0 || ruleCount > KeyBridgeLogic.MAX_CUSTOM_RULES) {
                            return true;
                        }
                        int[] rules = ruleCount > 0 ? new int[ruleCount] : null;
                        for (int i = 0; i < ruleCount; i++) {
                            rules[i] = data.readInt();
                        }
                        onUpdateHostState(
                            callingUid, sessionToken, clampScope(reqScope), clampRole(hostRole),
                            hostFlags, rules, ruleCount);
                        return true;
                    }
                    case TX_UNREGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        if (sessionToken > 0) {
                            onUnregisterSession(callingUid, sessionToken);
                        }
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class ServiceProxy {
        private final IBinder remote;

        public ServiceProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        public StatusReply getStatus() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                remote.transact(TX_GET_STATUS, data, reply, 0);
                reply.readException();
                int proto = reply.readInt();
                int statusFlags = reply.readInt();
                return new StatusReply(proto, statusFlags);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public RegisterReply registerSession(
                IBinder callbackBinder,
                int requestedScope,
                int hostRole,
                int hostFlags,
                int[] packedCustomRules,
                int customRuleCount) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                int count = safeRuleCount(packedCustomRules, customRuleCount);
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(PROTOCOL_VERSION);
                data.writeStrongBinder(callbackBinder);
                data.writeInt(requestedScope);
                data.writeInt(hostRole);
                data.writeInt(hostFlags);
                data.writeInt(count);
                for (int i = 0; i < count; i++) {
                    data.writeInt(packedCustomRules[i]);
                }
                remote.transact(TX_REGISTER_SESSION, data, reply, 0);
                reply.readException();
                int proto = reply.readInt();
                int token = reply.readInt();
                int statusFlags = reply.readInt();
                return new RegisterReply(proto, token, statusFlags);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public void updateHostState(
                int sessionToken,
                int requestedScope,
                int hostRole,
                int hostFlags,
                int[] packedCustomRules,
                int customRuleCount) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                int count = safeRuleCount(packedCustomRules, customRuleCount);
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(requestedScope);
                data.writeInt(hostRole);
                data.writeInt(hostFlags);
                data.writeInt(count);
                for (int i = 0; i < count; i++) {
                    data.writeInt(packedCustomRules[i]);
                }
                remote.transact(TX_UPDATE_HOST_STATE, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public void unregisterSession(int sessionToken) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                remote.transact(TX_UNREGISTER_SESSION, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }
    }

    /* ======================== CALLBACK STUB & PROXY ======================== */

    public abstract static class CallbackStub extends Binder {
        protected CallbackStub() {
            attachInterface(null, CALLBACK_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract void onKeyEvent(
            int sessionToken,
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
            long eventTime);

        protected abstract void onStateChanged(int sessionToken, int statusFlags);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                /* Enforce peer authorization BEFORE touching a single Parcel byte. */
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized KeyBridge callback caller");
                }
                switch (code) {
                    case TX_CB_KEY_EVENT: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int seq = data.readInt();
                        int action = data.readInt();
                        int keyCode = data.readInt();
                        int scanCode = data.readInt();
                        int metaState = data.readInt();
                        int repeatCount = data.readInt();
                        int evFlags = data.readInt();
                        int deviceId = data.readInt();
                        int source = data.readInt();
                        int bridgeFlags = data.readInt();
                        long downTime = data.readLong();
                        long eventTime = data.readLong();

                        if (sessionToken <= 0 || seq <= 0) return true;
                        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return true;
                        if (keyCode < 1 || keyCode > MAX_KEYCODE) return true;
                        if (scanCode < 0 || scanCode > MAX_SCANCODE) return true;
                        if (repeatCount < 0) return true;

                        onKeyEvent(
                            sessionToken, seq, action, keyCode, scanCode, metaState,
                            repeatCount, evFlags, deviceId, source, bridgeFlags, downTime, eventTime);
                        return true;
                    }
                    case TX_CB_STATE_CHANGED: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int statusFlags = data.readInt();
                        if (sessionToken > 0) {
                            onStateChanged(sessionToken, statusFlags);
                        }
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class CallbackProxy {
        private final IBinder remote;

        public CallbackProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        /**
         * Sends a fixed 60-byte primitive payload (11 ints + 2 longs) via FLAG_ONEWAY.
         */
        public void sendKeyEvent(
                int sessionToken,
                int seq,
                int action,
                int keyCode,
                int scanCode,
                int metaState,
                int repeatCount,
                int evFlags,
                int deviceId,
                int source,
                int bridgeFlags,
                long downTime,
                long eventTime) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(seq);
                data.writeInt(action);
                data.writeInt(keyCode);
                data.writeInt(scanCode);
                data.writeInt(metaState);
                data.writeInt(repeatCount);
                data.writeInt(evFlags);
                data.writeInt(deviceId);
                data.writeInt(source);
                data.writeInt(bridgeFlags);
                data.writeLong(downTime);
                data.writeLong(eventTime);
                remote.transact(TX_CB_KEY_EVENT, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public void sendStateChanged(int sessionToken, int statusFlags) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(statusFlags);
                remote.transact(TX_CB_STATE_CHANGED, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }
    }

    private static int clampScope(int scope) {
        if (scope < KeyBridgeLogic.SCOPE_OFF || scope > KeyBridgeLogic.SCOPE_ALL) {
            return KeyBridgeLogic.SCOPE_OFF;
        }
        return scope;
    }

    private static int clampRole(int role) {
        if (role < KeyBridgeLogic.HOST_ROLE_NONE || role > KeyBridgeLogic.HOST_ROLE_RECORDER) {
            return KeyBridgeLogic.HOST_ROLE_NONE;
        }
        return role;
    }

    private static int safeRuleCount(int[] rules, int count) {
        if (rules == null || count <= 0) return 0;
        return Math.min(Math.min(count, rules.length), KeyBridgeLogic.MAX_CUSTOM_RULES);
    }
}
