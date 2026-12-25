package today.honkai.oronix.input;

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
import today.honkai.oronix.display.ExternalDisplayController;
import today.honkai.oronix.display.WaylandActivity;

/**
 * Coordinates pointer/touch/stylus, keyboard, and optional floating modifier rail controllers
 * for WaylandActivity and its popups while preserving a single-entry-point API for callers.
 */
public final class WaylandInputController {
    public static final int EVDEV_ESC = WaylandKeyboardController.EVDEV_ESC;
    public static final int EVDEV_BACK = WaylandKeyboardController.EVDEV_BACK;

    final WaylandActivity act;
    final ModifierRailLogic railLogic;
    final WaylandPointerController pointer;
    final WaylandKeyboardController keyboard;
    private WaylandModifierRailView railView;
    private int lastImeLiftPx = 0;

    private final ModifierRailLogic.Listener railListener = new ModifierRailLogic.Listener() {
        @Override
        public void onVirtualModifiersChanged(int mask) {
            if (act.winId > 0) WaylandServer.setVirtualModifiers(act.winId, mask);
            if (mask == 0 && act.ime != null) act.ime.onVirtualModifiersCleared();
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
            Toast.makeText(act, I18n.t(S.wayland_pointer_released), Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onHapticLock() {
            if (railView != null) railView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            else if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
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
            if (act.winId > 0 && !act.isFinishing() && !act.isDestroyed()) {
                ExternalDisplayController.getInstance().startProjection(act, 0, act.winId);
            }
        }
    };

    private final WaylandKeyHost keyHost = new WaylandKeyHost() {
        @Override public int getKeyWinId() { return act.winId; }
        @Override public boolean isImeTextEditor() { return act.ime.isTextEditor(); }
        @Override public boolean isWaylandImeEnabled() { return act.ime.isWaylandImeEnabled(); }
        @Override public boolean isImeComposing() { return act.ime.isImeComposing(); }
        @Override public void commitImeKeyChars(String text) { act.ime.commitKeyChars(text); }
        @Override public boolean isPointerLockedOrCaptured() { return pointer.isPointerLockedOrCaptured(); }
        @Override public void onEscapePointerConstraint(long timeMs) {
            pointer.escapePointerConstraint(timeMs);
            Toast.makeText(act, I18n.t(S.wayland_pointer_released), Toast.LENGTH_SHORT).show();
        }
        @Override public boolean shouldSuppressMouseNavKey(int keyCode, long nowMs) {
            return pointer.shouldSuppressMouseNavKey(keyCode, nowMs);
        }
        @Override public void onStylusEraserToggle() {
            pointer.toggleStylusEraser();
        }
        @Override public KeybindingLogic.Config getKeybindingConfig() {
            return PrefsStore.getKeybindings(act);
        }
        @Override public int getKeyContextFlags() {
            return pointer.isPointerLockedOrCaptured() ? KeybindingLogic.CTX_POINTER_LOCKED : 0;
        }
        @Override public boolean onToggleIme() {
            if (act.winId <= 0 || act.ime == null) return false;
            act.ime.toggleManualIme();
            return true;
        }
        @Override public boolean isKeyHostActive() {
            return act.isKeyBridgeActive();
        }
    };

    private final KeyBridgeHost keyBridgeHost = new KeyBridgeHost() {
        @Override public int getKeyBridgeRole() { return KeyBridgeLogic.HOST_ROLE_WAYLAND; }
        @Override public int getKeyBridgeHostFlags() {
            int flags = 0;
            if (act.isKeyBridgeActive()) flags |= KeyBridgeLogic.HOST_FLAG_ACTIVE;
            if (act.isInMultiWindowMode()) flags |= KeyBridgeLogic.HOST_FLAG_MULTI_WINDOW;
            if (pointer.isPointerLockedOrCaptured()
                    || (act.winId > 0 && WaylandServer.hasActivePointerConstraint(act.winId))) {
                flags |= KeyBridgeLogic.HOST_FLAG_POINTER_LOCKED;
            }
            return flags;
        }
        @Override public View getKeyBridgeAnchorView() {
            return act.getWindow() != null ? act.getWindow().getDecorView() : act.root;
        }
        @Override public boolean onBridgedKeyEvent(KeyEvent ev, boolean syntheticRelease) {
            return keyboard.dispatchBridgedKeyEvent(ev, syntheticRelease);
        }
        @Override public void onKeyBridgeDisconnected() {
            keyboard.onKeyBridgeDisconnected();
        }
    };

    public WaylandInputController(WaylandActivity act) {
        this.act = act;
        this.railLogic = new ModifierRailLogic(railListener);
        this.pointer = new WaylandPointerController(act, this.railLogic);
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
        boolean next = !PrefsStore.isTrackpadMode(act);
        PrefsStore.setTrackpadMode(act, next);
        syncInputSettings();
        WaylandServer.refreshDisplaySettings();
        if (railView != null) railView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        else if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Toast.makeText(act, I18n.t(next ? S.wayland_trackpad_on : S.wayland_trackpad_off), Toast.LENGTH_SHORT).show();
    }

    void syncModifierRailSettings() {
        boolean enabled = PrefsStore.isModRailEnabled(act);
        if (!enabled) {
            if (railView != null) {
                railView.cleanup();
                if (act.root != null) act.root.removeView(railView);
                railView = null;
                act.setRailGestureExclusionRect(null);
            }
            railLogic.setEnabled(false);
            return;
        }
        railLogic.setDockRight(PrefsStore.isModRailRight(act));
        railLogic.setYFraction(PrefsStore.getModRailY(act));
        railLogic.setTrackpadMode(pointer.isTrackpadMode());
        railLogic.setEnabled(true);
        railLogic.setPointerCaptured(pointer.isPointerCaptureRailCollapsed());
        if (railView == null && act.root != null) {
            railView = new WaylandModifierRailView(act, railLogic, pointer::isStylusNear);
            railView.setImeLiftPx(lastImeLiftPx);
            act.root.addView(railView, new FrameLayout.LayoutParams(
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
        if (mask != 0 && act.winId > 0) {
            WaylandServer.setVirtualModifiers(act.winId, mask);
        }
        pointer.onWindowFocusGained();
        if (act.isKeyBridgeActive()) {
            KeyBridgeClient.getInstance().attachHost(act, keyBridgeHost);
        }
    }

    public void onMultiWindowModeChanged() {
        KeyBridgeClient.getInstance().updateHost(act, keyBridgeHost);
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
        KeyBridgeClient.getInstance().updateHost(act, keyBridgeHost);
    }

    public void syncPointerCapture() {
        pointer.syncPointerCapture();
    }

    public void handlePointerCaptureChange(boolean hasCapture) {
        pointer.handlePointerCaptureChange(hasCapture);
        KeyBridgeClient.getInstance().updateHost(act, keyBridgeHost);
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
