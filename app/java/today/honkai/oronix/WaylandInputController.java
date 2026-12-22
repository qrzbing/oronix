package today.honkai.oronix;

import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * Coordinates pointer/touch/stylus and keyboard input controllers for WaylandActivity
 * and its popups while preserving the single-entry-point API for callers.
 */
final class WaylandInputController {
    static final int EVDEV_ESC = WaylandKeyboardController.EVDEV_ESC;
    static final int EVDEV_BACK = WaylandKeyboardController.EVDEV_BACK;
    static final int EVDEV_FORWARD = WaylandKeyboardController.EVDEV_FORWARD;

    final WaylandActivity act;
    final WaylandPointerController pointer;
    final WaylandKeyboardController keyboard;

    WaylandInputController(WaylandActivity act) {
        this.act = act;
        this.pointer = new WaylandPointerController(act);
        this.keyboard = new WaylandKeyboardController(act, this.pointer);
    }

    void initViewConfiguration(int touchSlopSq, int doubleTapSlopSq, long longPressTimeoutMs, long doubleTapTimeoutMs) {
        pointer.initViewConfiguration(touchSlopSq, doubleTapSlopSq, longPressTimeoutMs, doubleTapTimeoutMs);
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
        pointer.onPause();
    }

    void onWindowFocusLost() {
        keyboard.resetEscapeState();
        pointer.onWindowFocusLost();
    }

    void onDestroy() {
        keyboard.resetEscapeState();
        pointer.onDestroy();
    }

    void onSurfaceDestroyed() {
        keyboard.resetEscapeState();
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

    boolean dispatchKeyEvent(KeyEvent ev) {
        return keyboard.dispatchKeyEvent(ev);
    }
}
