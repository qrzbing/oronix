package today.honkai.oronix.keybridge;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Zero-network AccessibilityService that observes {@code TYPE_WINDOW_STATE_CHANGED} to maintain
 * the dual-foreground gate and filters only selected hardware keyboard shortcuts while Oronix is
 * confirmed in the foreground. {@code canRetrieveWindowContent} is permanently {@code false}.
 */
public final class KeyBridgeAccessibilityService extends AccessibilityService {
    private KeyguardManager keyguardManager;
    private PowerManager powerManager;
    private ContentObserver imeObserver;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        KeyBridgeHub.getInstance().init(this);
        keyguardManager = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);

        String imePkg = readDefaultImePackage();
        KeyBridgeHub.getInstance().onA11yConnected(imePkg);
        registerImeObserver();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkgCs = event.getPackageName();
        CharSequence clsCs = event.getClassName();
        String pkg = pkgCs != null ? pkgCs.toString() : null;
        String cls = clsCs != null ? clsCs.toString() : null;
        KeyBridgeHub.getInstance().onWindowStateChanged(
            pkg, cls, event.isFullScreen(), event.getWindowId());
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        boolean lockedOrNotInteractive =
            (keyguardManager != null && keyguardManager.isKeyguardLocked())
            || (powerManager != null && !powerManager.isInteractive());
        return KeyBridgeHub.getInstance().onKeyEvent(event, lockedOrNotInteractive);
    }

    @Override
    public void onInterrupt() {
        KeyBridgeHub.getInstance().onA11yInterrupted();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        unregisterImeObserver();
        KeyBridgeHub.getInstance().onA11yDisconnected();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        unregisterImeObserver();
        KeyBridgeHub.getInstance().onA11yDisconnected();
        super.onDestroy();
    }

    private void registerImeObserver() {
        unregisterImeObserver();
        try {
            Uri uri = Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD);
            if (uri == null) return;
            imeObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    KeyBridgeHub.getInstance().onDefaultImeChanged(readDefaultImePackage());
                }
            };
            getContentResolver().registerContentObserver(uri, false, imeObserver);
        } catch (Throwable ignored) {
            imeObserver = null;
        }
    }

    private void unregisterImeObserver() {
        if (imeObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(imeObserver);
            } catch (Throwable ignored) {}
            imeObserver = null;
        }
    }

    private String readDefaultImePackage() {
        try {
            String raw = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (raw == null || raw.isEmpty()) return "";
            int slash = raw.indexOf('/');
            return (slash > 0 ? raw.substring(0, slash) : raw).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
