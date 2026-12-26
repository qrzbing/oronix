package today.honkai.oronix.input;

import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;

/**
 * Coordinates pointer/touch/stylus, keyboard, and optional floating modifier rail controllers
 * for any {@link Host} (such as {@code WaylandActivity} or {@code DesktopHostActivity}) while
 * preserving a single-entry-point API for callers.
 */
public final class WaylandInputController {
    public interface Host {
        Context getHostContext();
        int getActiveWinId();
        boolean isInputHostAlive();
        boolean hasWindowFocus();
        View getSurfaceView();
        FrameLayout getRootContainer();
        WaylandImeController getImeController();
        boolean hasModalPopup();
        int dp(int dp);
        void setRailGestureExclusionRect(Rect rect);
        boolean isKeyBridgeActive();

        default boolean isInMultiWindowMode() { return false; }
        default boolean isExternalCursorMode() { return false; }
        default boolean isStartMenuOpen() { return false; }
        default View getKeyBridgeAnchorView() { return getRootContainer(); }
        default void onExternalProjectRequested(int winId) {}
        default boolean hasDesktopKeyInterceptor() { return false; }
        default boolean onDesktopKeyEvent(
                int action, int effEvdev, int effMods, int lockedMods,
                int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
            return false;
        }
    }

    public static final int EVDEV_ESC = WaylandKeyboardController.EVDEV_ESC;
    public static final int EVDEV_BACK = WaylandKeyboardController.EVDEV_BACK;

    final Host host;
    final ModifierRailLogic railLogic;
    final WaylandPointerController pointer;
    final WaylandKeyboardController keyboard;
    private WaylandModifierRailView railView;
    private int lastImeLiftPx = 0;

    private final WaylandModifierRailView.Host railViewHost = new WaylandModifierRailView.Host() {
        @Override public Context getContext() { return host.getHostContext(); }
        @Override public int dp(int dp) { return host.dp(dp); }
        @Override public FrameLayout getRootContainer() { return host.getRootContainer(); }
        @Override public void setRailGestureExclusionRect(Rect rect) { host.setRailGestureExclusionRect(rect); }
    };

    private final WaylandPointerController.Host pointerHost = new WaylandPointerController.Host() {
        @Override public Context getContext() { return host.getHostContext(); }
        @Override public int getActiveWinId() { return host.getActiveWinId(); }
        @Override public boolean isHostAlive() { return host.isInputHostAlive(); }
        @Override public boolean hasWindowFocus() { return host.hasWindowFocus(); }
        @Override public View getSurfaceView() { return host.getSurfaceView(); }
        @Override public WaylandImeController getImeController() { return host.getImeController(); }
        @Override public boolean hasModalPopup() { return host.hasModalPopup(); }
        @Override public boolean isExternalCursorMode() { return host.isExternalCursorMode(); }
    };

    private final ModifierRailLogic.Listener railListener = new ModifierRailLogic.Listener() {
        @Override
        public void onVirtualModifiersChanged(int mask) {
            int wid = host.getActiveWinId();
            if (wid > 0) WaylandServer.setVirtualModifiers(wid, mask);
            WaylandImeController ime = host.getImeController();
            if (mask == 0 && ime != null) ime.onVirtualModifiersCleared();
        }

        @Override
        public void onEscRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_ESC, 0);
        }

        @Override
        public void onUndoRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z, ModifierRailLogic.MOD_CTRL);
        }

        @Override
        public void onRedoRequested() {
            keyboard.sendIsolatedChord(WaylandKeyboardController.EVDEV_Z,
                ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_SHIFT);
        }

        @Override
        public void onUnlockRequested() {
            pointer.escapePointerConstraint(SystemClock.uptimeMillis());
            Toast.makeText(host.getHostContext(), I18n.t(S.wayland_pointer_released), Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onHapticLock() {
            View sv = host.getSurfaceView();
            if (railView != null) railView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            else if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }

        @Override
        public void onVisualStateChanged() {
            if (railView != null) railView.syncFromLogic();
        }

        @Override
        public void onTrackpadToggleRequested() {
            WaylandInputController.this.onTrackpadToggleRequested();
        }

        @Override
        public void onExternalProjectRequested() {
            int wid = host.getActiveWinId();
            if (wid > 0 && host.isInputHostAlive()) {
                host.onExternalProjectRequested(wid);
            }
        }
    };

    private final WaylandKeyHost keyHost = new WaylandKeyHost() {
        @Override public int getKeyWinId() { return host.getActiveWinId(); }
        @Override public boolean isImeTextEditor() {
            WaylandImeController ime = host.getImeController();
            return ime != null && ime.isTextEditor();
        }
        @Override public boolean isWaylandImeEnabled() {
            WaylandImeController ime = host.getImeController();
            return ime != null && ime.isWaylandImeEnabled();
        }
        @Override public boolean isImeComposing() {
            WaylandImeController ime = host.getImeController();
            return ime != null && ime.isImeComposing();
        }
        @Override public boolean isImeWindowHiddenExact() {
            WaylandImeController ime = host.getImeController();
            return ime != null && ime.isImeWindowHiddenExact();
        }
        @Override public void onPhysicalTypingKeyToIme() {
            WaylandImeController ime = host.getImeController();
            if (ime != null) ime.onPhysicalTypingKeyToIme();
        }
        @Override public void commitImeKeyChars(String text) {
            WaylandImeController ime = host.getImeController();
            if (ime != null) ime.commitKeyChars(text);
        }
        @Override public boolean isPointerLockedOrCaptured() { return pointer.isPointerLockedOrCaptured(); }
        @Override public void onEscapePointerConstraint(long timeMs) {
            pointer.escapePointerConstraint(timeMs);
            Toast.makeText(host.getHostContext(), I18n.t(S.wayland_pointer_released), Toast.LENGTH_SHORT).show();
        }
        @Override public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) {
            return pointer.shouldSuppressMouseNavKey(keyCode, nowMs);
        }
        @Override public void onStylusEraserToggle() {
            pointer.toggleStylusEraser();
        }
        @Override public KeybindingLogic.Config getKeybindingConfig() {
            return PrefsStore.getKeybindings(host.getHostContext());
        }
        @Override public int getKeyContextFlags() {
            int flags = 0;
            if (pointer.isPointerLockedOrCaptured()) flags |= KeybindingLogic.CTX_POINTER_LOCKED;
            if (host.isStartMenuOpen()) flags |= KeybindingLogic.CTX_START_MENU_OPEN;
            return flags;
        }
        @Override public boolean onToggleIme() {
            WaylandImeController ime = host.getImeController();
            if (ime == null || ime.getWinId() <= 0) return false;
            ime.toggleManualIme();
            return true;
        }
        @Override public boolean isKeyHostActive() {
            return host.isKeyBridgeActive();
        }
        @Override public boolean hasDesktopKeyInterceptor() {
            return host.hasDesktopKeyInterceptor();
        }
        @Override public boolean onDesktopKeyEvent(
                int action, int effEvdev, int effMods, int lockedMods,
                int repeatCount, long eventTimeMs, boolean fromBridge, boolean syntheticRelease) {
            return host.onDesktopKeyEvent(
                action, effEvdev, effMods, lockedMods, repeatCount, eventTimeMs, fromBridge, syntheticRelease);
        }
    };

    private final KeyBridgeHost keyBridgeHost = new KeyBridgeHost() {
        @Override public int getKeyBridgeRole() { return KeyBridgeLogic.HOST_ROLE_WAYLAND; }
        @Override public int getKeyBridgeHostFlags() {
            int flags = 0;
            if (host.isKeyBridgeActive()) flags |= KeyBridgeLogic.HOST_FLAG_ACTIVE;
            if (host.isInMultiWindowMode()) flags |= KeyBridgeLogic.HOST_FLAG_MULTI_WINDOW;
            if (host.isStartMenuOpen()) flags |= KeyBridgeLogic.HOST_FLAG_START_MENU_OPEN;
            int wid = host.getActiveWinId();
            if (pointer.isPointerLockedOrCaptured()
                    || (wid > 0 && WaylandServer.hasActivePointerConstraint(wid))) {
                flags |= KeyBridgeLogic.HOST_FLAG_POINTER_LOCKED;
            }
            return flags;
        }
        @Override public View getKeyBridgeAnchorView() {
            return host.getKeyBridgeAnchorView();
        }
        @Override public boolean onBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease) {
            return keyboard.dispatchBridgedKeyEvent(ev, syntheticRelease);
        }
        @Override public void onKeyBridgeDisconnected() {
            keyboard.onKeyBridgeDisconnected();
        }
    };

    public WaylandInputController(Host host) {
        this.host = host;
        this.railLogic = new ModifierRailLogic(railListener);
        this.pointer = new WaylandPointerController(pointerHost, this.railLogic);
        this.keyboard = new WaylandKeyboardController(keyHost, this.railLogic);
    }

    public void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq, long longPressTimeoutMs, long doubleTapTimeoutMs) {
        pointer.initViewConfiguration(touchSlopSq, doubleTapSlopSq, longPressTimeoutMs, doubleTapTimeoutMs);
    }

    public void attachModifierRail(FrameLayout root) {
        syncInputSettings();
    }

    public boolean isTrackpadMode() {
        return pointer.isTrackpadMode();
    }

    public boolean isFingerTouchEvent(MotionEvent ev) {
        return pointer.isFingerTouchEvent(ev);
    }

    public void syncInputSettings() {
        pointer.syncTrackpadSettings();
        railLogic.setTrackpadMode(pointer.isTrackpadMode());
        syncModifierRailSettings();
    }

    void onTrackpadToggleRequested() {
        Context ctx = host.getHostContext();
        boolean next = !PrefsStore.isTrackpadMode(ctx);
        PrefsStore.setTrackpadMode(ctx, next);
        syncInputSettings();
        WaylandServer.refreshDisplaySettings();
        View sv = host.getSurfaceView();
        if (railView != null) railView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        else if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Toast.makeText(ctx, I18n.t(next ? S.wayland_trackpad_on : S.wayland_trackpad_off), Toast.LENGTH_SHORT).show();
    }

    void syncModifierRailSettings() {
        Context ctx = host.getHostContext();
        FrameLayout root = host.getRootContainer();
        boolean enabled = PrefsStore.isModRailEnabled(ctx);
        if (!enabled) {
            if (railView != null) {
                railView.cleanup();
                if (root != null) root.removeView(railView);
                railView = null;
                host.setRailGestureExclusionRect(null);
            }
            railLogic.setEnabled(false);
            return;
        }
        railLogic.setDockRight(PrefsStore.isModRailRight(ctx));
        railLogic.setYFraction(PrefsStore.getModRailY(ctx));
        railLogic.setTrackpadMode(pointer.isTrackpadMode());
        railLogic.setEnabled(true);
        railLogic.setPointerCaptured(pointer.isPointerCaptureRailCollapsed());
        if (railView == null && root != null) {
            railView = new WaylandModifierRailView(railViewHost, railLogic, pointer::isStylusNear);
            railView.setImeLiftPx(lastImeLiftPx);
            root.addView(railView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        }
        if (railView != null) {
            railView.syncFromLogic();
            railView.clampAndPosition(false);
        }
    }

    public void clampModifierRail() {
        if (railView != null) railView.clampAndPosition(false);
    }

    public void setExternalDisplayAvailable(boolean available) {
        railLogic.setExternalDisplayAvailable(available);
    }

    public void onViewportInsetsChanged(int imeLiftPx) {
        lastImeLiftPx = Math.max(0, imeLiftPx);
        if (railView != null) railView.setImeLiftPx(lastImeLiftPx);
    }

    public void onResume() {
        pointer.onResume();
        /* KeyBridge host attach happens exclusively in onWindowFocusGained(), which WaylandActivity
         * invokes from both onResume() (when already focused) and onWindowFocusChanged(true). */
    }

    public void onPause() {
        KeyBridgeClient.getInstance().detachHost(keyBridgeHost);
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        /* Silent reset: let nativeSetFocus(false) -> send_keyboard_leave clear Virtual Alt without menu popups. */
        railLogic.resetAll(false);
        pointer.onPause();
    }

    public void onWindowFocusLost() {
        KeyBridgeClient.getInstance().detachHost(keyBridgeHost);
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        railLogic.onFocusLost();
        pointer.onWindowFocusLost();
    }

    public void onWindowFocusGained() {
        int mask = railLogic.getActiveVirtualModMask();
        int wid = host.getActiveWinId();
        if (mask != 0 && wid > 0) {
            WaylandServer.setVirtualModifiers(wid, mask);
        }
        pointer.onWindowFocusGained();
        if (host.isKeyBridgeActive()) {
            KeyBridgeClient.getInstance().attachHost(host.getHostContext(), keyBridgeHost);
        }
    }

    public void onMultiWindowModeChanged() {
        KeyBridgeClient.getInstance().updateHost(host.getHostContext(), keyBridgeHost);
    }

    public void updateKeyBridgeHost() {
        KeyBridgeClient.getInstance().updateHost(host.getHostContext(), keyBridgeHost);
    }

    public void detachKeyBridge() {
        KeyBridgeClient.getInstance().detachHost(keyBridgeHost);
    }

    public void onSurfaceChanged() {
        pointer.onSurfaceChanged();
    }

    public void onDestroy() {
        KeyBridgeClient.getInstance().detachHost(keyBridgeHost);
        keyboard.resetEscapeState();
        if (railView != null) {
            railView.cleanup();
            railView = null;
        }
        railLogic.resetAll(false);
        pointer.onDestroy();
    }

    public void onSurfaceDestroyed() {
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        railLogic.resetAll(true);
        pointer.onSurfaceDestroyed();
    }

    public void onPopupClosed(int popupId, int now) {
        pointer.onPopupClosed(popupId, now);
    }

    public void cancelActiveGestures(int now) {
        pointer.cancelActiveGestures(now);
    }

    public boolean shouldSuppressLetterboxTouch(MotionEvent ev) {
        return pointer.shouldSuppressLetterboxTouch(ev);
    }

    public void onPointerLockChanged(boolean locked) {
        pointer.onPointerLockChanged(locked);
        KeyBridgeClient.getInstance().updateHost(host.getHostContext(), keyBridgeHost);
    }

    public void syncPointerCapture() {
        pointer.syncPointerCapture();
    }

    public void handlePointerCaptureChange(boolean hasCapture) {
        pointer.handlePointerCaptureChange(hasCapture);
        KeyBridgeClient.getInstance().updateHost(host.getHostContext(), keyBridgeHost);
    }

    public boolean handleCapturedPointer(MotionEvent ev) {
        return pointer.handleCapturedPointer(ev);
    }

    public boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        return pointer.handleTouchOrMouse(popupId, ev);
    }

    public boolean handleGenericMotion(int popupId, MotionEvent ev) {
        return pointer.handleGenericMotion(popupId, ev);
    }

    public int getActiveVirtualModMask() {
        return railLogic.getActiveVirtualModMask();
    }

    public void sendSyntheticKey(int evdev, boolean shift) {
        keyboard.sendSyntheticKey(evdev, shift);
    }

    public void sendPlainKey(int evdev, boolean shift) {
        keyboard.sendPlainKey(evdev, shift);
    }

    public void sendIsolatedChord(int evdev, int chordMods) {
        keyboard.sendIsolatedChord(evdev, chordMods);
    }

    public void sendIsolatedChord(int evdev, int chordMods, boolean consumeVirtualMods) {
        keyboard.sendIsolatedChord(evdev, chordMods, consumeVirtualMods);
    }

    public void consumeVirtualModifiersAfterKey() {
        keyboard.consumeVirtualModifiersAfterKey();
    }

    public boolean dispatchKeyEventPreIme(KeyEvent ev) {
        return keyboard.dispatchKeyEventPreIme(ev);
    }

    public boolean dispatchKeyEvent(KeyEvent ev) {
        return keyboard.dispatchKeyEvent(ev);
    }
}
