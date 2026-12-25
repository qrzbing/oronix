package today.honkai.oronix.keybridge;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeyBridgeProtocol;
import today.honkai.oronix.input.KeyBridgeVerifier;

/**
 * Bound Binder IPC service exposed by the companion APK exclusively to the
 * signature-verified {@code today.honkai.oronix} main application.
 */
public final class KeyBridgeIpcService extends Service {
    private final KeyBridgeProtocol.ServiceStub stub = new KeyBridgeProtocol.ServiceStub() {
        @Override
        protected boolean isCallerAuthorized(int callingUid) {
            if (KeyBridgeHub.getInstance().isActiveSessionUid(callingUid)) {
                return true;
            }
            return KeyBridgeVerifier.verifyPeer(
                KeyBridgeIpcService.this, callingUid, KeyBridgeLogic.MAIN_PACKAGE);
        }

        @Override
        protected int onGetStatus() {
            return KeyBridgeHub.getInstance().getStatusFlags();
        }

        @Override
        protected KeyBridgeProtocol.RegisterReply onRegisterSession(
                int callingUid,
                int clientProtocolVersion,
                IBinder callbackBinder,
                int requestedScope,
                int hostRole,
                int hostFlags,
                int[] packedCustomRules,
                int customRuleCount) {
            return KeyBridgeHub.getInstance().registerSession(
                callingUid, clientProtocolVersion, callbackBinder, requestedScope,
                hostRole, hostFlags, packedCustomRules, customRuleCount);
        }

        @Override
        protected void onUpdateHostState(
                int callingUid,
                int sessionToken,
                int requestedScope,
                int hostRole,
                int hostFlags,
                int[] packedCustomRules,
                int customRuleCount) {
            KeyBridgeHub.getInstance().updateHostState(
                callingUid, sessionToken, requestedScope, hostRole, hostFlags,
                packedCustomRules, customRuleCount);
        }

        @Override
        protected void onUnregisterSession(int callingUid, int sessionToken) {
            KeyBridgeHub.getInstance().unregisterSession(callingUid, sessionToken);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        KeyBridgeHub.getInstance().init(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return stub;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        KeyBridgeHub.getInstance().clearSessionOnUnbind();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        KeyBridgeHub.getInstance().clearSessionOnUnbind();
        super.onDestroy();
    }
}
