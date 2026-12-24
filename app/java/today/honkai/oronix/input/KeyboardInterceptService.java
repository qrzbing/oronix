package today.honkai.oronix.input;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import today.honkai.oronix.core.PrefsStore;

/**
 * Optional, privacy-minimal AccessibilityService that only requests
 * {@code flagRequestFilterKeyEvents} (with {@code canRetrieveWindowContent="false"})
 * to capture raw physical keyboard shortcuts (Alt+Tab, Meta/Super, Ctrl+Space, Esc, etc.)
 * before OEM PhoneWindowManager layers (e.g. MIUI/HyperOS) swallow them.
 *
 * Strictly active ONLY while a registered Oronix Linux window host is alive, resumed,
 * and window-focused without a modal in-app overlay open.
 */
public final class KeyboardInterceptService extends AccessibilityService {
    public interface Host {
        boolean isKeyInterceptHostActive();
        boolean isKeyInterceptModalOpen();
        default boolean isKeyInterceptAltTabActive() { return false; }
        boolean dispatchInterceptedKeyEvent(KeyEvent ev);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean serviceConnected = false;
    private static volatile Host activeHost = null;
    private static volatile String cachedScope = WaylandInputLogic.KEY_INTERCEPT_SCOPE_SHORTCUTS;
    /* Synchronously latched inside onKeyEvent when Alt+Tab is intercepted so an immediate
     * Alt UP (<2ms before MAIN.post runs) still gets routed to commit the preview. */
    private static volatile boolean altTabLatch = false;

    public static void refreshScope(Context ctx) {
        if (ctx != null) {
            cachedScope = PrefsStore.getKeyInterceptScope(ctx);
        }
    }

    public static void registerHost(Host host) {
        if (host != null) {
            activeHost = host;
            altTabLatch = false;
            if (host instanceof Context) {
                refreshScope((Context) host);
            }
        }
    }

    public static void unregisterHost(Host host) {
        if (host != null && activeHost == host) {
            activeHost = null;
            altTabLatch = false;
        }
    }

    public static boolean isConnected() {
        return serviceConnected;
    }

    public static boolean isEnabled(Context ctx) {
        if (serviceConnected) return true;
        if (ctx == null) return false;
        try {
            String enabled = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName self = new ComponentName(ctx, KeyboardInterceptService.class);
            String flat = self.flattenToString();
            String shortFlat = self.flattenToShortString();
            for (String part : enabled.split(":")) {
                if (flat.equalsIgnoreCase(part) || shortFlat.equalsIgnoreCase(part)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void openAccessibilitySettings(Context ctx) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        serviceConnected = true;
        refreshScope(this);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        serviceConnected = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        serviceConnected = false;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        /* Intentionally unused: this service never reads screen content or UI events. */
    }

    @Override
    public void onInterrupt() {}

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        final Host host = activeHost;
        if (host == null) return false;
        final int kc = event.getKeyCode();
        final int action = event.getAction();
        final int meta = event.getMetaState();
        final boolean hostActive = host.isKeyInterceptHostActive();
        final boolean modalOpen = host.isKeyInterceptModalOpen();
        final boolean altTabActive = altTabLatch || host.isKeyInterceptAltTabActive();
        if (!WaylandInputLogic.shouldAccessibilityInterceptKey(
                kc, action, meta, hostActive, modalOpen, altTabActive, cachedScope)) {
            if (!hostActive || modalOpen) altTabLatch = false;
            return false;
        }
        if (kc == KeyEvent.KEYCODE_TAB && action == KeyEvent.ACTION_DOWN
                && (meta & KeyEvent.META_ALT_ON) != 0 && (meta & KeyEvent.META_CTRL_ON) == 0) {
            altTabLatch = true;
        } else if ((kc == KeyEvent.KEYCODE_ALT_LEFT || kc == KeyEvent.KEYCODE_ALT_RIGHT)
                && action == KeyEvent.ACTION_UP) {
            altTabLatch = false;
        } else if (altTabActive && action == KeyEvent.ACTION_DOWN
                && (kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_NUMPAD_ENTER
                    || kc == KeyEvent.KEYCODE_ESCAPE)) {
            altTabLatch = false;
        }
        /* Return true immediately (<0.1ms) so AccessibilityManagerService never hits its ~500ms
         * dispatch timeout (which causes MIUI/HyperOS to fall back to System Recents on rapid Alt+Tab). */
        final KeyEvent copy = new KeyEvent(event);
        MAIN.post(() -> {
            if (host.isKeyInterceptHostActive() && !host.isKeyInterceptModalOpen()) {
                host.dispatchInterceptedKeyEvent(copy);
            }
        });
        return true;
    }
}
