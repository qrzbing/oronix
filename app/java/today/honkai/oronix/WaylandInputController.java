package today.honkai.oronix;

import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

/**
 * Coordinates pointer/touch/stylus, keyboard, and optional floating modifier rail controllers
 * for WaylandActivity and its popups while preserving a single-entry-point API for callers.
 */
final class WaylandInputController {
    static final int EVDEV_ESC = WaylandKeyboardController.EVDEV_ESC;
    static final int EVDEV_BACK = WaylandKeyboardController.EVDEV_BACK;
    static final int EVDEV_FORWARD = WaylandKeyboardController.EVDEV_FORWARD;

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
    };

    WaylandInputController(WaylandActivity act) {
        this.act = act;
        this.railLogic = new ModifierRailLogic(railListener);
        this.pointer = new WaylandPointerController(act, this.railLogic);
        this.keyboard = new WaylandKeyboardController(keyHost, this.railLogic);
    }

    void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq, long longPressTimeoutMs, long doubleTapTimeoutMs) {
        pointer.initViewConfiguration(touchSlopSq, doubleTapSlopSq, longPressTimeoutMs, doubleTapTimeoutMs);
    }

    void attachModifierRail(FrameLayout root) {
        syncInputSettings();
    }

    boolean isTrackpadMode() {
        return pointer.isTrackpadMode();
    }

    boolean isFingerTouchEvent(MotionEvent ev) {
        return pointer.isFingerTouchEvent(ev);
    }

    void syncInputSettings() {
        pointer.syncTrackpadSettings();
        railLogic.setTrackpadMode(pointer.isTrackpadMode());
        syncModifierRailSettings();
    }

    void onTrackpadToggleRequested() {
        boolean next = !Distro.isTrackpadMode(act);
        Distro.setTrackpadMode(act, next);
        syncInputSettings();
        WaylandServer.refreshDisplaySettings();
        if (railView != null) railView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        else if (act.sv != null) act.sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Toast.makeText(act, I18n.t(next ? S.wayland_trackpad_on : S.wayland_trackpad_off), Toast.LENGTH_SHORT).show();
    }

    void syncModifierRailSettings() {
        boolean enabled = Distro.isModRailEnabled(act);
        if (!enabled) {
            if (railView != null) {
                railView.cleanup();
                if (act.root != null) act.root.removeView(railView);
                railView = null;
                act.viewport.setRailGestureExclusionRect(null);
            }
            railLogic.setEnabled(false);
            return;
        }
        railLogic.setDockRight(Distro.isModRailRight(act));
        railLogic.setYFraction(Distro.getModRailY(act));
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

    void clampModifierRail() {
        if (railView != null) railView.clampAndPosition(false);
    }

    void setExternalDisplayAvailable(boolean available) {
        railLogic.setExternalDisplayAvailable(available);
    }

    void onViewportInsetsChanged(int imeLiftPx) {
        lastImeLiftPx = Math.max(0, imeLiftPx);
        if (railView != null) railView.setImeLiftPx(lastImeLiftPx);
    }

    void registerPencilClickReceiver() {
        pointer.registerPencilClickReceiver();
    }

    void unregisterPencilClickReceiver() {
        pointer.unregisterPencilClickReceiver();
    }

    void onResume() {
        pointer.onResume();
    }

    void onPause() {
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        /* Silent reset: let nativeSetFocus(false) -> send_keyboard_leave clear Virtual Alt without menu popups. */
        railLogic.resetAll(false);
        pointer.onPause();
    }

    void onWindowFocusLost() {
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        railLogic.onFocusLost();
        pointer.onWindowFocusLost();
    }

    void onWindowFocusGained() {
        int mask = railLogic.getActiveVirtualModMask();
        if (mask != 0 && act.winId > 0) {
            WaylandServer.setVirtualModifiers(act.winId, mask);
        }
        pointer.onWindowFocusGained();
    }

    void onSurfaceChanged() {
        pointer.onSurfaceChanged();
    }

    void onDestroy() {
        keyboard.resetEscapeState();
        if (railView != null) {
            railView.cleanup();
            railView = null;
        }
        railLogic.resetAll(false);
        pointer.onDestroy();
    }

    void onSurfaceDestroyed() {
        keyboard.resetEscapeState();
        if (railView != null) railView.cancelPendingTimers();
        railLogic.resetAll(true);
        pointer.onSurfaceDestroyed();
    }

    void onPopupClosed(int popupId, int now) {
        pointer.onPopupClosed(popupId, now);
    }

    void cancelAllActiveTouches(int now) {
        pointer.cancelAllActiveTouches(now);
    }

    void cancelActiveGestures(int now) {
        pointer.cancelActiveGestures(now);
    }

    boolean shouldSuppressLetterboxTouch(MotionEvent ev) {
        return pointer.shouldSuppressLetterboxTouch(ev);
    }

    void onPointerLockChanged(boolean locked) {
        pointer.onPointerLockChanged(locked);
    }

    void syncPointerCapture() {
        pointer.syncPointerCapture();
    }

    void handlePointerCaptureChange(boolean hasCapture) {
        pointer.handlePointerCaptureChange(hasCapture);
    }

    boolean handleCapturedPointer(MotionEvent ev) {
        return pointer.handleCapturedPointer(ev);
    }

    boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        return pointer.handleTouchOrMouse(popupId, ev);
    }

    boolean handleGenericMotion(int popupId, MotionEvent ev) {
        return pointer.handleGenericMotion(popupId, ev);
    }

    void sendSyntheticKey(int evdev) {
        keyboard.sendSyntheticKey(evdev);
    }

    void sendSyntheticKey(int evdev, boolean shift) {
        keyboard.sendSyntheticKey(evdev, shift);
    }

    void sendIsolatedChord(int evdev, int chordMods) {
        keyboard.sendIsolatedChord(evdev, chordMods);
    }

    boolean dispatchKeyEvent(KeyEvent ev) {
        return keyboard.dispatchKeyEvent(ev);
    }
}
