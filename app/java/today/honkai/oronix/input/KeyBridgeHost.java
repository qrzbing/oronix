package today.honkai.oronix.input;

import android.view.KeyEvent;
import android.view.View;

/**
 * Contract for foreground Oronix hosts (WaylandActivity, TouchpadControllerActivity,
 * KeyRecorderDialog) that receive bridged hardware key events from the companion APK.
 */
public interface KeyBridgeHost {
    /** One of {@code KeyBridgeLogic.HOST_ROLE_*}. */
    int getKeyBridgeRole();

    /** Bitmask of {@code KeyBridgeLogic.HOST_FLAG_*}. */
    int getKeyBridgeHostFlags();

    /**
     * Window DecorView (preferred) or root view used to nudge
     * {@code AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED} on focus gain when active.
     */
    View getKeyBridgeAnchorView();

    /** Dispatched on the main thread for every bridged hardware key event. */
    boolean onBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease);

    /** Dispatched on the main thread if the companion IPC session dies or disconnects. */
    void onKeyBridgeDisconnected();
}
