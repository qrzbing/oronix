package today.honkai.oronix;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ClipDescription;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.view.Choreographer;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.PopupWindow;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;

/**
 * Hosts a single Linux xdg_toplevel surface as a native Android multi-window Activity.
 * Finger input emits native wl_touch, mouse/trackpad emits wl_pointer, and stylus input
 * emits native zwp_tablet_v2 (falling back to wl_pointer when the client does not bind it).
 */
public final class WaylandActivity extends Activity implements SurfaceHolder.Callback {
    static final String EXTRA_WIN_ID = "win_id";

    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;
    private static final int EVDEV_ESC = 1;
    private static final int EVDEV_BACK = 158;
    private static final int EVDEV_FORWARD = 159;
    private static final long DOUBLE_BACK_EXIT_MS = 2000L;
    private static final long MOUSE_NAV_SYNTH_SUPPRESS_MS = 500L;
    private static final int AXIS_FINGER = 1;
    private static final int AXIS_STOP = 2;
    private static final int EMU_NONE = 0;
    private static final int EMU_PENDING = 1;
    private static final int EMU_SCROLL = 2;
    private static final int EMU_DRAG = 3;
    private static final int EMU_DONE = 4;
    private static final int TABLET_HOVER = 0;
    private static final int TABLET_DOWN = 1;
    private static final int TABLET_MOVE = 2;
    private static final int TABLET_UP = 3;
    private static final int TABLET_PROX_OUT = 4;
    private static final int TABLET_CANCEL = 5;
    private static final long STYLUS_PROX_OUT_DELAY_MS = 60L;
    private static final String ACTION_OPLUS_PENCIL_DOUBLE_CLICK = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK";
    private static final String ACTION_OPLUS_PENCIL_SINGLE_CLICK = "com.oplus.ipemanager.action.PENCIL_SINGLE_CLICK";
    private static final int KEYCODE_STYLUS_BUTTON_TAIL_CODE = 311;
    private static final int KEYCODE_OPLUS_PENCIL_BTN1 = 756;
    private static final long IME_DISABLE_DEBOUNCE_MS = 150L;
    private static final long IME_SHOW_VERIFY_MS = 450L;
    private static final long IME_MANUAL_GRACE_MS = 500L;

    private static final SparseIntArray KEYMAP = new SparseIntArray();
    static {
        KEYMAP.put(KeyEvent.KEYCODE_ESCAPE, 1);
        KEYMAP.put(KeyEvent.KEYCODE_1, 2);  KEYMAP.put(KeyEvent.KEYCODE_2, 3);
        KEYMAP.put(KeyEvent.KEYCODE_3, 4);  KEYMAP.put(KeyEvent.KEYCODE_4, 5);
        KEYMAP.put(KeyEvent.KEYCODE_5, 6);  KEYMAP.put(KeyEvent.KEYCODE_6, 7);
        KEYMAP.put(KeyEvent.KEYCODE_7, 8);  KEYMAP.put(KeyEvent.KEYCODE_8, 9);
        KEYMAP.put(KeyEvent.KEYCODE_9, 10); KEYMAP.put(KeyEvent.KEYCODE_0, 11);
        KEYMAP.put(KeyEvent.KEYCODE_MINUS, 12); KEYMAP.put(KeyEvent.KEYCODE_EQUALS, 13);
        KEYMAP.put(KeyEvent.KEYCODE_DEL, 14);   KEYMAP.put(KeyEvent.KEYCODE_TAB, 15);
        KEYMAP.put(KeyEvent.KEYCODE_Q, 16); KEYMAP.put(KeyEvent.KEYCODE_W, 17);
        KEYMAP.put(KeyEvent.KEYCODE_E, 18); KEYMAP.put(KeyEvent.KEYCODE_R, 19);
        KEYMAP.put(KeyEvent.KEYCODE_T, 20); KEYMAP.put(KeyEvent.KEYCODE_Y, 21);
        KEYMAP.put(KeyEvent.KEYCODE_U, 22); KEYMAP.put(KeyEvent.KEYCODE_I, 23);
        KEYMAP.put(KeyEvent.KEYCODE_O, 24); KEYMAP.put(KeyEvent.KEYCODE_P, 25);
        KEYMAP.put(KeyEvent.KEYCODE_LEFT_BRACKET, 26); KEYMAP.put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27);
        KEYMAP.put(KeyEvent.KEYCODE_ENTER, 28); KEYMAP.put(KeyEvent.KEYCODE_CTRL_LEFT, 29);
        KEYMAP.put(KeyEvent.KEYCODE_A, 30); KEYMAP.put(KeyEvent.KEYCODE_S, 31);
        KEYMAP.put(KeyEvent.KEYCODE_D, 32); KEYMAP.put(KeyEvent.KEYCODE_F, 33);
        KEYMAP.put(KeyEvent.KEYCODE_G, 34); KEYMAP.put(KeyEvent.KEYCODE_H, 35);
        KEYMAP.put(KeyEvent.KEYCODE_J, 36); KEYMAP.put(KeyEvent.KEYCODE_K, 37);
        KEYMAP.put(KeyEvent.KEYCODE_L, 38); KEYMAP.put(KeyEvent.KEYCODE_SEMICOLON, 39);
        KEYMAP.put(KeyEvent.KEYCODE_APOSTROPHE, 40); KEYMAP.put(KeyEvent.KEYCODE_GRAVE, 41);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_LEFT, 42); KEYMAP.put(KeyEvent.KEYCODE_BACKSLASH, 43);
        KEYMAP.put(KeyEvent.KEYCODE_Z, 44); KEYMAP.put(KeyEvent.KEYCODE_X, 45);
        KEYMAP.put(KeyEvent.KEYCODE_C, 46); KEYMAP.put(KeyEvent.KEYCODE_V, 47);
        KEYMAP.put(KeyEvent.KEYCODE_B, 48); KEYMAP.put(KeyEvent.KEYCODE_N, 49);
        KEYMAP.put(KeyEvent.KEYCODE_M, 50); KEYMAP.put(KeyEvent.KEYCODE_COMMA, 51);
        KEYMAP.put(KeyEvent.KEYCODE_PERIOD, 52); KEYMAP.put(KeyEvent.KEYCODE_SLASH, 53);
        KEYMAP.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54); KEYMAP.put(KeyEvent.KEYCODE_ALT_LEFT, 56);
        KEYMAP.put(KeyEvent.KEYCODE_SPACE, 57); KEYMAP.put(KeyEvent.KEYCODE_CAPS_LOCK, 58);
        KEYMAP.put(KeyEvent.KEYCODE_F1, 59); KEYMAP.put(KeyEvent.KEYCODE_F2, 60);
        KEYMAP.put(KeyEvent.KEYCODE_F3, 61); KEYMAP.put(KeyEvent.KEYCODE_F4, 62);
        KEYMAP.put(KeyEvent.KEYCODE_F5, 63); KEYMAP.put(KeyEvent.KEYCODE_F6, 64);
        KEYMAP.put(KeyEvent.KEYCODE_F7, 65); KEYMAP.put(KeyEvent.KEYCODE_F8, 66);
        KEYMAP.put(KeyEvent.KEYCODE_F9, 67); KEYMAP.put(KeyEvent.KEYCODE_F10, 68);
        KEYMAP.put(KeyEvent.KEYCODE_F11, 87); KEYMAP.put(KeyEvent.KEYCODE_F12, 88);
        KEYMAP.put(KeyEvent.KEYCODE_CTRL_RIGHT, 97); KEYMAP.put(KeyEvent.KEYCODE_ALT_RIGHT, 100);
        KEYMAP.put(KeyEvent.KEYCODE_MOVE_HOME, 102); KEYMAP.put(KeyEvent.KEYCODE_DPAD_UP, 103);
        KEYMAP.put(KeyEvent.KEYCODE_PAGE_UP, 104); KEYMAP.put(KeyEvent.KEYCODE_DPAD_LEFT, 105);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_RIGHT, 106); KEYMAP.put(KeyEvent.KEYCODE_MOVE_END, 107);
        KEYMAP.put(KeyEvent.KEYCODE_DPAD_DOWN, 108); KEYMAP.put(KeyEvent.KEYCODE_PAGE_DOWN, 109);
        KEYMAP.put(KeyEvent.KEYCODE_INSERT, 110); KEYMAP.put(KeyEvent.KEYCODE_FORWARD_DEL, 111);
        KEYMAP.put(KeyEvent.KEYCODE_META_LEFT, 125); KEYMAP.put(KeyEvent.KEYCODE_META_RIGHT, 126);
        KEYMAP.put(KeyEvent.KEYCODE_NUMPAD_ENTER, 28);
        KEYMAP.put(KeyEvent.KEYCODE_FORWARD, EVDEV_FORWARD);
    }

    private static final class PopupEntry {
        final PopupWindow pw;
        int x, y, w, h;
        boolean closed;
        PopupEntry(PopupWindow pw, int x, int y, int w, int h) {
            this.pw = pw; this.x = x; this.y = y; this.w = w; this.h = h;
        }
    }

    private final class WaylandView extends SurfaceView {
        WaylandView(Context ctx) { super(ctx); }

        @Override
        public void onPointerCaptureChange(boolean hasCapture) {
            super.onPointerCaptureChange(hasCapture);
            handlePointerCaptureChange(hasCapture);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return imeEnabled || imeManual || imeHwX11;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (!imeEnabled && !imeManual && !imeHwX11) return null;
            if (!imeEnabled) {
                /* Manual/hardware fallback (e.g. Xwayland): enable CJK composing when an X11 bridge socket is available. */
                boolean x11 = !candidateX11Sockets().isEmpty();
                outAttrs.inputType = x11
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                    : InputType.TYPE_NULL;
                outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                    | (x11 ? 0 : EditorInfo.IME_FLAG_FORCE_ASCII);
                activeIc = new WaylandInputConnection(this);
                return activeIc;
            }
            int type = InputType.TYPE_CLASS_TEXT;
            if (imePurpose == 8 || (imeHint & 0x40) != 0) {
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
            } else if (imePurpose == 9) {
                type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD;
            } else if (imePurpose == 2 || imePurpose == 3) {
                type = InputType.TYPE_CLASS_NUMBER;
            } else if (imePurpose == 4) {
                type = InputType.TYPE_CLASS_PHONE;
            } else if (imePurpose == 5) {
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
            } else if (imePurpose == 6) {
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
            } else if (imePurpose == 13) {
                /* Avoid VISIBLE_PASSWORD: fcitx5/Gboard disable CJK composing on password variants */
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            } else {
                if ((imeHint & 0x4) != 0) type |= InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
                if ((imeHint & 0x200) != 0) type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            }
            outAttrs.inputType = type;
            int action = (imePurpose == 5) ? EditorInfo.IME_ACTION_GO : EditorInfo.IME_ACTION_NONE;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI | action;
            if (hasSurr) {
                outAttrs.initialSelStart = Math.min(surrCursor, surrAnchor);
                outAttrs.initialSelEnd = Math.max(surrCursor, surrAnchor);
            }
            activeIc = new WaylandInputConnection(this);
            return activeIc;
        }
    }

    private final class WaylandInputConnection extends BaseInputConnection {
        private final StringBuilder pendCommit = new StringBuilder();
        private String composing = "";
        private int composingCursor = 0;
        private int batchDepth = 0;
        private int pendDelBeforeBytes = 0;
        private int pendDelAfterBytes = 0;
        private boolean dirty = false;
        private boolean sentPreedit = false;

        WaylandInputConnection(SurfaceView target) { super(target, false); }

        boolean hasComposing() { return !composing.isEmpty() || sentPreedit; }

        void resetLocal() {
            composing = ""; composingCursor = 0;
            pendCommit.setLength(0); pendDelBeforeBytes = 0; pendDelAfterBytes = 0;
            dirty = false; sentPreedit = false; batchDepth = 0;
        }

        private void flushNow() {
            if (!dirty || !imeEnabled || winId <= 0) return;
            dirty = false;
            String cs = pendCommit.length() > 0 ? pendCommit.toString() : null;
            byte[] cb = cs != null ? cs.getBytes(StandardCharsets.UTF_8) : null;
            byte[] pb = !composing.isEmpty() ? composing.getBytes(StandardCharsets.UTF_8) : null;
            int pcur = (pb != null && composingCursor > 0)
                ? utf16RangeByteLen(composing, 0, Math.min(composingCursor, composing.length())) : 0;
            int db = pendDelBeforeBytes, da = pendDelAfterBytes;
            pendCommit.setLength(0); pendDelBeforeBytes = 0; pendDelAfterBytes = 0;
            sentPreedit = (pb != null && pb.length > 0);
            if (cs != null && hasSurr) {
                int s = Math.min(surrCursor, surrAnchor), e = Math.max(surrCursor, surrAnchor);
                surrText = surrText.substring(0, s) + cs + surrText.substring(e);
                surrCursor = surrAnchor = s + cs.length();
            }
            WaylandServer.imeUpdate(winId, db, da, cb, pb, pcur);
        }

        private void maybeFlush() {
            if (batchDepth <= 0) flushNow();
        }

        @Override
        public boolean beginBatchEdit() {
            batchDepth++;
            return true;
        }

        @Override
        public boolean endBatchEdit() {
            if (batchDepth > 0 && --batchDepth == 0) flushNow();
            return batchDepth > 0;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            String s = text != null ? text.toString() : "";
            composing = s;
            composingCursor = newCursorPosition > 0 ? s.length() : 0;
            if (!imeEnabled) return true;
            dirty = true;
            maybeFlush();
            return true;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String s = text != null ? text.toString() : "";
            boolean hadComp = !composing.isEmpty() || sentPreedit;
            composing = ""; composingCursor = 0;
            if (!imeEnabled) {
                sendManualText(s);
                return true;
            }
            if ("\n".equals(s)) {
                if (hadComp || pendCommit.length() > 0 || pendDelBeforeBytes > 0 || pendDelAfterBytes > 0) {
                    dirty = true; flushNow();
                }
                sendSyntheticKey(28);
                return true;
            }
            if (s.endsWith("\n") && s.length() > 1) {
                pendCommit.append(s, 0, s.length() - 1);
                dirty = true; flushNow();
                sendSyntheticKey(28);
                return true;
            }
            if (!s.isEmpty() || hadComp) {
                pendCommit.append(s);
                dirty = true;
                maybeFlush();
            }
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (!imeEnabled) {
                if (!composing.isEmpty()) {
                    String s = composing;
                    composing = ""; composingCursor = 0;
                    sendManualText(s);
                }
                return true;
            }
            if (!composing.isEmpty() || sentPreedit) {
                if (!composing.isEmpty()) pendCommit.append(composing);
                composing = ""; composingCursor = 0;
                dirty = true;
                maybeFlush();
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (beforeLength <= 0 && afterLength <= 0) return true;
            if (!hasSurr) {
                flushNow();
                for (int i = 0; i < Math.min(beforeLength, 64); i++) sendSyntheticKey(14);
                for (int i = 0; i < Math.min(afterLength, 64); i++) sendSyntheticKey(111);
                return true;
            }
            int selS = Math.min(surrCursor, surrAnchor), selE = Math.max(surrCursor, surrAnchor);
            int bStart = Math.max(0, selS - Math.max(0, beforeLength));
            if (bStart > 0 && Character.isLowSurrogate(surrText.charAt(bStart))) bStart--;
            int aEnd = Math.min(surrText.length(), selE + Math.max(0, afterLength));
            if (aEnd < surrText.length() && Character.isLowSurrogate(surrText.charAt(aEnd))) aEnd++;
            pendDelBeforeBytes += utf16RangeByteLen(surrText, bStart, selS);
            pendDelAfterBytes += utf16RangeByteLen(surrText, selE, aEnd);
            surrText = surrText.substring(0, bStart) + surrText.substring(aEnd);
            surrCursor = surrAnchor = bStart;
            dirty = true;
            maybeFlush();
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            if (!hasSurr) return deleteSurroundingText(beforeLength, afterLength);
            int selS = Math.min(surrCursor, surrAnchor), selE = Math.max(surrCursor, surrAnchor);
            int bChars = 0, aChars = 0;
            for (int i = 0; i < beforeLength && selS - bChars > 0; i++) {
                bChars += Character.charCount(Character.codePointBefore(surrText, selS - bChars));
            }
            for (int i = 0; i < afterLength && selE + aChars < surrText.length(); i++) {
                aChars += Character.charCount(Character.codePointAt(surrText, selE + aChars));
            }
            return deleteSurroundingText(bChars, aChars);
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) {
            if (!hasSurr || n <= 0) return "";
            int selS = Math.min(surrCursor, surrAnchor);
            return surrText.substring(Math.max(0, selS - n), selS);
        }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) {
            if (!hasSurr || n <= 0) return "";
            int selE = Math.max(surrCursor, surrAnchor);
            return surrText.substring(selE, Math.min(surrText.length(), selE + n));
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            if (!hasSurr || surrCursor == surrAnchor) return null;
            return surrText.substring(Math.min(surrCursor, surrAnchor), Math.max(surrCursor, surrAnchor));
        }

        @Override
        public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
            if (Build.VERSION.SDK_INT < 31 || !hasSurr) return null;
            int selS = Math.min(surrCursor, surrAnchor), selE = Math.max(surrCursor, surrAnchor);
            int start = Math.max(0, selS - Math.max(0, beforeLength));
            int end = Math.min(surrText.length(), selE + Math.max(0, afterLength));
            return new SurroundingText(surrText.substring(start, end), selS - start, selE - start, start);
        }

        @Override
        public boolean performEditorAction(int editorAction) {
            batchDepth = 0;
            flushNow();
            sendSyntheticKey(28);
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return event != null && (dispatchKeyEvent(event) || super.sendKeyEvent(event));
        }

        @Override
        public void closeConnection() {
            if (imeEnabled && (sentPreedit || !composing.isEmpty() || dirty)) {
                composing = ""; composingCursor = 0; batchDepth = 0; dirty = true; flushNow();
            } else {
                resetLocal();
            }
            if (activeIc == this) activeIc = null;
            super.closeConnection();
        }
    }

    private final SparseArray<PopupEntry> popups = new SparseArray<>();
    private final ArrayList<Integer> pendingPopupRaises = new ArrayList<>();
    private int activePopupGesture = 0;
    private FrameLayout root;
    private WaylandView sv;
    private View dropOverlay;
    private ImageButton kbdBtn;
    private WaylandInputConnection activeIc;
    private int winId = -1;
    private boolean dragActive = false;
    private boolean dragEnteredSent = false;
    private boolean dragDropDispatched = false;
    private ClipDescription dragDesc = null;
    private boolean closedByServer = false;
    private boolean hasBeenResumed = false;
    private boolean handoffPending = false;
    private boolean vsyncScheduled = false;
    private DesktopLogic.ViewportLayout curViewportLayout;
    private boolean pendingViewportReattach = false;
    private int lastAvailW = 0, lastAvailH = 0;
    private int lastButtonState = 0;
    private boolean pointerLocked = false;
    private boolean pointerCaptureActive = false;
    private boolean capturedTpValid = false;
    private float capturedTpX, capturedTpY;
    private boolean imeEnabled = false;
    private boolean imeManual = false;
    private boolean imeHwX11 = false;
    private boolean imeSuppressAuto = false;
    private boolean manualNonAsciiWarned = false;
    private boolean imeWantShow = false;
    private boolean imeWasVisible = false;
    private boolean imeInputDirty = false;
    private boolean imeDisablePending = false;
    private long imeLastManualShowMs = 0L;
    private int imeInsetBottom = 0;
    private int gestureInsetLeft = 0;
    private int gestureInsetRight = 0;
    private int imeHint = 0;
    private int imePurpose = 0;
    private boolean hasImeCursor = false;
    private int imeCurX, imeCurY, imeCurW, imeCurH;
    private int imeSeq = 0, tapDownImeSeq = 0, imeReshowToken = 0;
    private boolean hasSurr = false;
    private String surrText = "";
    private int surrCursor = 0;
    private int surrAnchor = 0;
    private int touchSlopSq = 400;
    private int kbdDragSlopSq = 1200;
    private int doubleTapSlopSq = 6400;
    private long longPressTimeoutMs = 400L;
    private long doubleTapTimeoutMs = 300L;
    private float tapDownX, tapDownY;
    private long tapDownTime;
    private boolean tapMoved, tapWasPopupOpen;
    private Object backCb;
    private long lastBackCloseMs, lastMouseBackMs, lastMouseFwdMs;
    private float kbdDownRawX, kbdDownRawY, kbdStartTx, kbdStartTy;
    private boolean kbdDragging;
    /* Touch-to-pointer state for clients without wl_touch (e.g. Zed/GPUI); locked per gesture to avoid unmatched up/down. */
    private boolean emuActive, emuCanDrag;
    private int emuMode = EMU_NONE, emuPopup, emuScrollAxes, emuLastTapPopup = -1;
    private float emuDownX, emuDownY, emuLastX, emuLastY, emuLastTapX, emuLastTapY;
    private long emuLastTapTime;
    /* Stylus state: native zwp_tablet_v2 proximity/stroke or wl_pointer fallback (locked per stroke). */
    private static boolean stylusEraserToggle = false;
    private final float[] stylusTiltBuf = new float[2];
    private boolean stylusGestureActive, stylusGestureNative, stylusNativeHovering, stylusPtrHovering;
    private boolean stylusHasPos, pencilReceiverRegistered;
    private int stylusPopup, stylusToolKind, stylusPtrBtns;
    private float stylusLastX, stylusLastY, stylusMainX, stylusMainY;

    private final BroadcastReceiver pencilClickReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || winId <= 0 || isFinishing() || isDestroyed() || !hasWindowFocus()) return;
            String act = intent.getAction();
            int mode = -1;
            if (ACTION_OPLUS_PENCIL_DOUBLE_CLICK.equals(act)) {
                try {
                    mode = Settings.Global.getInt(getContentResolver(), "ipe_pencil_double_click", 1);
                } catch (Throwable ignored) {
                    mode = 1;
                }
            } else if (ACTION_OPLUS_PENCIL_SINGLE_CLICK.equals(act)) {
                mode = intent.getIntExtra("action", -1);
                if (mode < 0) {
                    try {
                        mode = Settings.Global.getInt(getContentResolver(), "ipe_pencil_single_click", 0);
                    } catch (Throwable ignored) {
                        mode = 0;
                    }
                }
            }
            if (mode == 1) toggleStylusEraser();
        }
    };

    private final Runnable emuLongPressTask = () -> {
        if (!emuActive || emuMode != EMU_PENDING || winId <= 0 || isFinishing() || isDestroyed()) return;
        if (emuPopup == 0 && !hasWindowFocus()) return;
        emuMode = EMU_DONE;
        emuCanDrag = false;
        emuLastTapTime = 0L;
        tapMoved = true;
        if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int t = (int) SystemClock.uptimeMillis();
        WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
        WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_RIGHT);
        WaylandServer.pointer(winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_RIGHT);
    };

    private final Runnable stylusProxOutTask = () -> {
        if (winId <= 0 || isFinishing() || isDestroyed()) return;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering && !stylusGestureActive) {
            stylusNativeHovering = false;
            WaylandServer.tablet(winId, stylusPopup, TABLET_PROX_OUT, stylusToolKind, t,
                                 0f, 0f, 0f, 0f, 0f, 0f, 0);
        }
        if (stylusPtrHovering && !stylusGestureActive) {
            syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
            stylusPtrHovering = false;
            WaylandServer.pointer(winId, stylusPopup, 4, t, 0f, 0f, 0);
        }
    };

    private final Runnable flushPopupRaisesTask = this::flushPopupRaises;
    private final Runnable imeDisableTask = this::commitImeDisable;
    private final Runnable imeShowVerifyTask = this::verifyImeShown;
    private final Runnable viewportReattachTask = this::runViewportReattach;
    private final Choreographer.FrameCallback viewportReattachFrameCb = frameTimeNanos -> {
        if (pendingViewportReattach && sv != null && !isFinishing() && !isDestroyed()) {
            sv.removeCallbacks(viewportReattachTask);
            sv.post(viewportReattachTask);
        }
    };

    private void runViewportReattach() {
        if (!pendingViewportReattach || isFinishing() || isDestroyed() || sv == null) return;
        if (sv.isLayoutRequested()) {
            if (sv.isAttachedToWindow()) {
                Choreographer.getInstance().postFrameCallback(viewportReattachFrameCb);
            }
            return;
        }
        pendingViewportReattach = false;
        reattachSurface();
    }

    private final Choreographer.FrameCallback frameCb = frameTimeNanos -> {
        vsyncScheduled = false;
        if (winId > 0) WaylandServer.onVsync(winId, (int) (frameTimeNanos / 1_000_000L));
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        winId = getIntent() != null ? getIntent().getIntExtra(EXTRA_WIN_ID, -1) : -1;
        String title = winId > 0 ? WaylandServer.registerActivity(winId, this) : null;
        if (title == null) {
            closedByServer = true;
            finishAndRemoveTask();
            return;
        }
        updateTitle(title);
        requestHighRefreshRate();

        ViewConfiguration vc = ViewConfiguration.get(this);
        int slop = vc.getScaledTouchSlop();
        int dtSlop = vc.getScaledDoubleTapSlop();
        touchSlopSq = slop * slop;
        int kbdSlop = Math.max(slop * 2, dp(14));
        kbdDragSlopSq = kbdSlop * kbdSlop;
        doubleTapSlopSq = dtSlop * dtSlop;
        longPressTimeoutMs = Math.max(250L, ViewConfiguration.getLongPressTimeout());
        doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && winId > 0 && popups.size() > 0) {
                WaylandServer.dismissPopups(winId);
            }
            return false;
        });
        applyWindowChrome(getResources().getConfiguration(), false);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean imeOverlay = isImeOverlay();
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                    | (imeOverlay ? 0 : WindowInsets.Type.ime()));
                Insets imeIns = insets.getInsets(WindowInsets.Type.ime());
                Insets gest = insets.getInsets(WindowInsets.Type.systemGestures());
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                int maxCutDp = Distro.getCutoutMaxDp(this);
                float density = getResources().getDisplayMetrics().density;
                int left = Math.max(sys.left, DesktopLogic.effectiveCutoutInset(cut.left, maxCutDp, density));
                int top = Math.max(sys.top, DesktopLogic.effectiveCutoutInset(cut.top, maxCutDp, density));
                int right = Math.max(sys.right, DesktopLogic.effectiveCutoutInset(cut.right, maxCutDp, density));
                int bottom = Math.max(sys.bottom, DesktopLogic.effectiveCutoutInset(cut.bottom, maxCutDp, density));
                gestureInsetLeft = gest.left;
                gestureInsetRight = gest.right;
                boolean imeVis = insets.isVisible(WindowInsets.Type.ime());
                imeInsetBottom = imeVis ? imeIns.bottom : 0;
                if (imeVis && sv != null) sv.removeCallbacks(imeShowVerifyTask);
                if (imeWasVisible && !imeVis) {
                    imeWantShow = false;
                    if (imeManual && !imeEnabled) {
                        imeManual = false;
                        if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                        InputMethodManager imm = getImm();
                        if (imm != null && sv != null) imm.restartInput(sv);
                    }
                }
                imeWasVisible = imeVis;
                v.setPadding(left, top, right, bottom);
                syncViewportLayout(false);
                updateKbdButtonImeMargin(imeOverlay ? imeInsetBottom : 0);
                syncManualImeButton();
                return WindowInsets.CONSUMED;
            });
        } else {
            root.setFitsSystemWindows(true);
        }

        sv = new WaylandView(this);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, ev) -> handleTouchOrMouse(0, ev));
        sv.setOnGenericMotionListener((v, ev) -> handleGenericMotion(0, ev));
        sv.setOnCapturedPointerListener((v, ev) -> handleCapturedPointer(ev));
        sv.setOnDragListener((v, ev) -> handleDrag(ev));
        sv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if ((l != ol || t != ot || r != or2 || b != ob) && popups.size() > 0) {
                int[] loc = new int[2];
                sv.getLocationInWindow(loc);
                for (int i = 0; i < popups.size(); i++) {
                    PopupEntry pe = popups.valueAt(i);
                    if (pe != null && !pe.closed && pe.pw.isShowing()) {
                        try { pe.pw.update(loc[0] + pe.x, loc[1] + pe.y, pe.w, pe.h); } catch (Throwable ignored) {}
                    }
                }
            }
            if (pendingViewportReattach && (r - l) > 0 && (b - t) > 0
                    && (r - l) == (or2 - ol) && (b - t) == (ob - ot)) {
                pendingViewportReattach = false;
                Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
                sv.removeCallbacks(viewportReattachTask);
                sv.post(this::reattachSurface);
            }
        });
        root.addView(sv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dropOverlay = new View(this);
        GradientDrawable dropBg = new GradientDrawable();
        dropBg.setColor(0x142563EB);
        dropBg.setStroke(dp(3), 0xCC2563EB);
        dropOverlay.setBackground(dropBg);
        dropOverlay.setVisibility(View.GONE);
        dropOverlay.setClickable(false);
        dropOverlay.setFocusable(false);
        dropOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(dropOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        syncViewportLayout(false);
        kbdBtn = buildManualImeButton();
        int sz = dp(44);
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(sz, sz, Gravity.BOTTOM | Gravity.END);
        klp.setMargins(dp(12), dp(12), dp(12), dp(72));
        root.addView(kbdBtn, klp);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            int aw = (r - l) - v.getPaddingLeft() - v.getPaddingRight();
            int ah = (b - t) - v.getPaddingTop() - v.getPaddingBottom();
            if (aw > 0 && ah > 0 && (aw != lastAvailW || ah != lastAvailH)) {
                lastAvailW = aw;
                lastAvailH = ah;
                syncViewportLayout(false);
            }
            clampKbdButton(false);
        });
        syncHwX11Ime(getResources().getConfiguration());
        syncManualImeButton();
        setContentView(root);
        applyDisplaySettings();
        registerBackCallback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hasBeenResumed = true;
        applyDisplaySettings();
        requestHighRefreshRate();
        syncHwX11Ime(getResources().getConfiguration());
        syncManualImeButton();
        WaylandServer.setForeground(this, true);
        registerPencilClickReceiver();
    }

    private void registerPencilClickReceiver() {
        if (pencilReceiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_OPLUS_PENCIL_DOUBLE_CLICK);
        f.addAction(ACTION_OPLUS_PENCIL_SINGLE_CLICK);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(pencilClickReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(pencilClickReceiver, f);
            }
            pencilReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w("OronixWL", "registerPencilClickReceiver failed: " + t);
        }
    }

    private void unregisterPencilClickReceiver() {
        if (!pencilReceiverRegistered) return;
        pencilReceiverRegistered = false;
        try {
            unregisterReceiver(pencilClickReceiver);
        } catch (Throwable ignored) {}
    }

    private void toggleStylusEraser() {
        if (winId <= 0 || isFinishing() || isDestroyed()) return;
        stylusEraserToggle = !stylusEraserToggle;
        if (sv != null) sv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Log.i("OronixWL", "Stylus tool toggled -> " + (stylusEraserToggle ? "eraser" : "pen") + " win=" + winId);
        if (stylusGestureActive || !WaylandServer.hasTablet(winId)) return;
        int tk = stylusEraserToggle ? 1 : 0;
        int t = (int) SystemClock.uptimeMillis();
        if (stylusNativeHovering) {
            stylusToolKind = tk;
            sendNativeTabletSample(stylusPopup, TABLET_HOVER, stylusToolKind, t,
                stylusLastX, stylusLastY, 0f, 0.5f, 0f, 0f, 0);
        } else if (stylusHasPos && sv != null
                   && stylusMainX >= 0f && stylusMainX < sv.getWidth()
                   && stylusMainY >= 0f && stylusMainY < sv.getHeight()) {
            /* Pulse a brief hover on the new tool so apps like Krita switch brush/eraser UI immediately even mid-air. */
            stylusPopup = 0;
            stylusToolKind = tk;
            stylusLastX = stylusMainX;
            stylusLastY = stylusMainY;
            stylusNativeHovering = true;
            sendNativeTabletSample(0, TABLET_HOVER, stylusToolKind, t,
                stylusMainX, stylusMainY, 0f, 0.5f, 0f, 0f, 0);
            sv.removeCallbacks(stylusProxOutTask);
            sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyWindowChrome(newConfig, true);
        if (root != null) root.requestApplyInsets();
        syncHwX11Ime(newConfig);
        if (imeEnabled && imeInputDirty && !imeSuppressAuto && isHardKeyboardActive(newConfig)
                && sv != null && sv.getWindowToken() != null) {
            imeInputDirty = false;
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(sv);
        }
        syncManualImeButton(newConfig);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        applyWindowChrome(newConfig, true);
        if (root != null) root.requestApplyInsets();
    }

    private boolean isImeOverlay() {
        return WaylandServer.isWindowImeOverlay(this, winId);
    }

    private boolean isAutoImeDisabled() {
        return WaylandServer.isWindowAutoImeDisabled(winId);
    }

    void applyDisplaySettings() {
        applyDisplaySettings(false);
    }

    void applyDisplaySettings(boolean reattachIfUnchanged) {
        if (isFinishing() || isDestroyed()) return;
        applyWindowChrome(getResources().getConfiguration(), true);
        if (root != null) root.requestApplyInsets();
        syncViewportLayout(reattachIfUnchanged);
        syncManualImeButton();
    }

    void onClientSizeChanged(int w, int h) {
        if (isFinishing() || isDestroyed() || winId <= 0) return;
        if (DesktopLogic.parseWindowSize(WaylandServer.effectiveWindowSize(winId)).isClientSize()) {
            syncViewportLayout(true);
        }
    }

    private int[] computeAvailableSize() {
        if (root != null) {
            int w = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
            int h = root.getHeight() - root.getPaddingTop() - root.getPaddingBottom();
            if (w > 0 && h > 0) return new int[]{ w, h };
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    private void syncViewportLayout(boolean reattachIfUnchanged) {
        if (sv == null || isFinishing() || isDestroyed()) return;
        DesktopLogic.ViewportSpec spec = DesktopLogic.parseWindowSize(WaylandServer.effectiveWindowSize(winId));
        int clientW = WaylandServer.windowClientWidth(winId);
        int clientH = WaylandServer.windowClientHeight(winId);
        int[] avail = computeAvailableSize();
        if (root != null && root.getWidth() > 0 && root.getHeight() > 0) {
            lastAvailW = avail[0];
            lastAvailH = avail[1];
        }
        DesktopLogic.ViewportLayout vl = DesktopLogic.computeViewportLayout(spec, avail[0], avail[1], clientW, clientH);
        curViewportLayout = vl;

        int wantW = vl.fillParent ? ViewGroup.LayoutParams.MATCH_PARENT : Math.max(1, vl.viewW);
        int wantH = vl.fillParent ? ViewGroup.LayoutParams.MATCH_PARENT : Math.max(1, vl.viewH);
        int wantGravity = vl.fillParent
            ? Gravity.CENTER
            : ((isImeOverlay() && imeInsetBottom > 0)
                ? (Gravity.TOP | Gravity.CENTER_HORIZONTAL)
                : Gravity.CENTER);

        boolean sizeChanged = applyViewportLayoutParams(sv, wantW, wantH, wantGravity);
        if (dropOverlay != null) applyViewportLayoutParams(dropOverlay, wantW, wantH, wantGravity);

        Surface s = sv.getHolder().getSurface();
        boolean hasValidSurface = winId > 0 && s != null && s.isValid() && sv.getWidth() > 0 && sv.getHeight() > 0;
        if ((sizeChanged || pendingViewportReattach) && hasValidSurface) {
            pendingViewportReattach = true;
            Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
            Choreographer.getInstance().postFrameCallback(viewportReattachFrameCb);
        } else if (reattachIfUnchanged && hasValidSurface) {
            reattachSurface();
        }
    }

    private static boolean applyViewportLayoutParams(View v, int w, int h, int gravity) {
        ViewGroup.LayoutParams raw = v.getLayoutParams();
        FrameLayout.LayoutParams lp = (raw instanceof FrameLayout.LayoutParams)
            ? (FrameLayout.LayoutParams) raw
            : new FrameLayout.LayoutParams(w, h, gravity);
        boolean sizeChanged = !(raw instanceof FrameLayout.LayoutParams) || lp.width != w || lp.height != h;
        boolean gravChanged = !(raw instanceof FrameLayout.LayoutParams) || lp.gravity != gravity;
        if (sizeChanged || gravChanged) {
            lp.width = w;
            lp.height = h;
            lp.gravity = gravity;
            v.setLayoutParams(lp);
        }
        return sizeChanged;
    }

    @SuppressWarnings("deprecation")
    private void applyWindowChrome(Configuration cfg, boolean canTouchController) {
        Window win = getWindow();
        if (win == null) return;
        boolean landscape = cfg != null && cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean hideStatus = DesktopLogic.shouldHideStatusBar(
            Distro.getStatusBarMode(this), landscape, isInMultiWindowMode());
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams lp = win.getAttributes();
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                win.setAttributes(lp);
            }
            if (canTouchController) {
                WindowInsetsController c = win.getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    if (hideStatus) c.hide(WindowInsets.Type.statusBars());
                    else c.show(WindowInsets.Type.statusBars());
                }
            }
        } else {
            int wantSoft = isImeOverlay()
                ? (WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
                : (WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            if (win.getAttributes().softInputMode != wantSoft) win.setSoftInputMode(wantSoft);
            /* shortcut: API 26-29 lacks separate WindowInsets.Type.displayCutout; dp threshold toggles SHORT_EDGES vs DEFAULT. */
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = win.getAttributes();
                int want = Distro.getCutoutMaxDp(this) != 0
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
                if (lp.layoutInDisplayCutoutMode != want) {
                    lp.layoutInDisplayCutoutMode = want;
                    win.setAttributes(lp);
                }
            }
            if (canTouchController) {
                int vis = hideStatus
                    ? (View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
                    : View.SYSTEM_UI_FLAG_VISIBLE;
                win.getDecorView().setSystemUiVisibility(vis);
            }
        }
    }

    private void requestHighRefreshRate() {
        Window win = getWindow();
        if (win == null) return;
        float hz = WaylandServer.targetRefreshHz();
        int modeId = WaylandServer.preferredModeId();
        WindowManager.LayoutParams lp = win.getAttributes();
        boolean changed = false;
        if (modeId > 0 && lp.preferredDisplayModeId != modeId) {
            lp.preferredDisplayModeId = modeId;
            changed = true;
        }
        if (hz > 0f && Math.abs(lp.preferredRefreshRate - hz) > 0.5f) {
            lp.preferredRefreshRate = hz;
            changed = true;
        }
        if (changed) win.setAttributes(lp);
    }

    @Override
    protected void onPause() {
        unregisterPencilClickReceiver();
        int now = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        if (lastButtonState != 0 && winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true);
        cancelEmuTouch(now);
        cancelStylus(now);
        clearPendingPopupRaises();
        if (sv != null) sv.removeCallbacks(imeShowVerifyTask);
        activePopupGesture = 0;
        lastBackCloseMs = 0L;
        if (imeManual) setManualIme(false);
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (handoffPending && !isFinishing()) {
            WaylandServer.cancelHandoff(this);
            finishAndRemoveTask();
        }
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyDisplaySettings();
            WaylandServer.syncClipboardFromAndroid(this);
        } else {
            int now = (int) SystemClock.uptimeMillis();
            pointerLocked = false;
            syncPointerCapture();
            if (lastButtonState != 0 && winId > 0) syncMouseButtons(0, now, 0, 0f, 0f, true);
            cancelStylus(now);
        }
        if (winId > 0) WaylandServer.setFocus(winId, hasFocus);
        if (hasFocus) syncPointerCapture();
        if (hasFocus && sv != null) {
            sv.post(() -> {
                if (!hasWindowFocus()) return;
                WaylandServer.syncClipboardFromAndroid(this);
                syncHwX11Ime(getResources().getConfiguration());
                syncManualImeButton();
                if ((imeEnabled || imeManual) && imeWantShow) showIme();
            });
        }
    }

    @Override
    protected void onDestroy() {
        unregisterPencilClickReceiver();
        int now = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        cancelEmuTouch(now);
        cancelStylus(now);
        clearPendingPopupRaises();
        cancelPendingImeDisable();
        pendingViewportReattach = false;
        Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
        if (sv != null) {
            sv.removeCallbacks(imeShowVerifyTask);
            sv.removeCallbacks(viewportReattachTask);
        }
        activePopupGesture = 0;
        for (int i = 0; i < popups.size(); i++) {
            PopupEntry pe = popups.valueAt(i);
            pe.closed = true;
            try { if (pe.pw.isShowing()) pe.pw.dismiss(); } catch (Throwable ignored) {}
        }
        popups.clear();
        unregisterBackCallback();
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        if (handoffPending) WaylandServer.cancelHandoff(this);
        if (dragEnteredSent && !dragDropDispatched && winId > 0) {
            DndBridge.onDragExited(winId);
        }
        dragActive = false;
        dragEnteredSent = false;
        dragDropDispatched = false;
        dragDesc = null;
        if (winId > 0) {
            WaylandServer.unregisterActivity(winId, this);
            if (!closedByServer && isFinishing()) WaylandServer.requestClose(winId);
        }
        super.onDestroy();
    }

    boolean hasBeenResumed() { return hasBeenResumed; }

    void markHandoffPending() {
        handoffPending = true;
        closedByServer = true;
    }

    void closeFromServer() {
        handoffPending = false;
        closedByServer = true;
        finishAndRemoveTask();
    }

    @SuppressWarnings("deprecation")
    void updateTitle(String title) {
        setTitle(title);
        Bitmap icon = winId > 0 ? WaylandServer.getWindowIcon(winId) : null;
        if (icon != null) {
            if (Build.VERSION.SDK_INT >= 28) {
                setTaskDescription(new ActivityManager.TaskDescription(title, icon, Color.BLACK));
            } else {
                setTaskDescription(new ActivityManager.TaskDescription(title, icon));
            }
        } else {
            setTaskDescription(new ActivityManager.TaskDescription(title));
        }
    }

    void scheduleVsync() {
        if (!vsyncScheduled && !isFinishing() && !isDestroyed()) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        pendingViewportReattach = false;
        Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
        if (sv != null) sv.removeCallbacks(viewportReattachTask);
        if (winId > 0 && width > 0 && height > 0) {
            Surface s = holder.getSurface();
            float hz = WaylandServer.targetRefreshHz();
            if (s != null && hz > 0f) {
                if (Build.VERSION.SDK_INT >= 31) {
                    s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                                   Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
                } else if (Build.VERSION.SDK_INT >= 30) {
                    s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                }
            }
            if (hasWindowFocus()) WaylandServer.syncClipboardFromAndroid(this);
            attachSurfaceForSize(s, width, height);
        }
    }

    void reattachSurface() {
        Surface s = sv != null ? sv.getHolder().getSurface() : null;
        if (sv != null) attachSurfaceForSize(s, sv.getWidth(), sv.getHeight());
    }

    private void attachSurfaceForSize(Surface s, int width, int height) {
        if (winId <= 0 || s == null || !s.isValid() || width <= 0 || height <= 0) return;
        DesktopLogic.ViewportSpec spec = DesktopLogic.parseWindowSize(WaylandServer.effectiveWindowSize(winId));
        int clientW = WaylandServer.windowClientWidth(winId);
        int clientH = WaylandServer.windowClientHeight(winId);
        int[] avail = computeAvailableSize();
        curViewportLayout = DesktopLogic.computeViewportLayout(spec, avail[0], avail[1], clientW, clientH);
        int virtW, virtH;
        if (spec.isFullscreen()) {
            virtW = 0;
            virtH = 0;
        } else if (spec.mode == DesktopLogic.ViewportSpec.MODE_FIXED && !spec.aspectFit) {
            virtW = width;
            virtH = height;
        } else {
            virtW = curViewportLayout.virtW;
            virtH = curViewportLayout.virtH;
        }
        float density = getResources().getDisplayMetrics().density;
        WaylandServer.attachSurface(winId, s, width, height, virtW, virtH, curViewportLayout.unmaximized, density);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        pendingViewportReattach = false;
        Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
        if (sv != null) sv.removeCallbacks(viewportReattachTask);
        int t = (int) SystemClock.uptimeMillis();
        pointerLocked = false;
        syncPointerCapture();
        cancelEmuTouch(t);
        cancelStylus(t);
        if (winId > 0) WaylandServer.detachSurface(winId);
    }

    private static boolean isStylusToolType(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_STYLUS
            || toolType == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean isStylusEvent(MotionEvent ev) {
        return ev.getPointerCount() > 0 && isStylusToolType(ev.getToolType(0));
    }

    private static boolean isPointerEvent(MotionEvent ev) {
        if (isStylusEvent(ev)) return false;
        return ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            || ev.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private static int utf8ByteToUtf16(byte[] utf8, int byteOff) {
        int n = Math.max(0, Math.min(byteOff, utf8.length));
        while (n > 0 && n < utf8.length && (utf8[n] & 0xC0) == 0x80) n--;
        return new String(utf8, 0, n, StandardCharsets.UTF_8).length();
    }

    private static int utf16RangeByteLen(String s, int start, int end) {
        int a = Math.max(0, Math.min(start, s.length()));
        int b = Math.max(a, Math.min(end, s.length()));
        if (a == b) return 0;
        return s.substring(a, b).getBytes(StandardCharsets.UTF_8).length;
    }

    private InputMethodManager getImm() {
        return (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
    }

    private boolean showIme() {
        if (sv == null || (!imeEnabled && !imeManual) || isFinishing() || isDestroyed()) return false;
        if (!sv.hasFocus()) sv.requestFocus();
        InputMethodManager imm = getImm();
        if (imm != null && (imeInputDirty || activeIc == null)) {
            imeInputDirty = false;
            imm.restartInput(sv);
        }
        boolean ok = imm != null && imm.showSoftInput(sv, 0);
        if (!ok && Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController wic = sv.getWindowInsetsController();
            if (wic != null) {
                wic.show(WindowInsets.Type.ime());
                ok = true;
            }
        }
        if (ok && Build.VERSION.SDK_INT >= 30) {
            sv.removeCallbacks(imeShowVerifyTask);
            sv.postDelayed(imeShowVerifyTask, IME_SHOW_VERIFY_MS);
        }
        return ok;
    }

    private void verifyImeShown() {
        if (Build.VERSION.SDK_INT < 30 || root == null || isFinishing() || isDestroyed()) return;
        WindowInsets rw = root.getRootWindowInsets();
        boolean vis = rw != null && rw.isVisible(WindowInsets.Type.ime());
        imeWasVisible = vis;
        if (!vis && imeWantShow) {
            imeWantShow = false;
            if (imeManual && !imeEnabled) {
                imeManual = false;
                if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                InputMethodManager imm = getImm();
                if (imm != null && sv != null) imm.restartInput(sv);
            }
            syncManualImeButton();
        }
    }

    private void hideIme() {
        if (sv == null) return;
        sv.removeCallbacks(imeShowVerifyTask);
        InputMethodManager imm = getImm();
        if (imm != null && sv.getWindowToken() != null) {
            imm.hideSoftInputFromWindow(sv.getWindowToken(), 0);
        }
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }

    private ImageButton buildManualImeButton() {
        ImageButton btn = new ImageButton(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x991C1F26);
        bg.setStroke(dp(1), 0x4DFFFFFF);
        btn.setBackground(bg);
        btn.setImageResource(R.drawable.ic_keyboard);
        btn.setColorFilter(Color.WHITE);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(10);
        btn.setPadding(pad, pad, pad, pad);
        btn.setElevation(dp(4));
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        btn.setOnClickListener(v -> onKbdButtonClick());
        btn.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    kbdDownRawX = ev.getRawX();
                    kbdDownRawY = ev.getRawY();
                    kbdStartTx = v.getTranslationX();
                    kbdStartTy = v.getTranslationY();
                    kbdDragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getRawX() - kbdDownRawX, dy = ev.getRawY() - kbdDownRawY;
                    if (!kbdDragging && dx * dx + dy * dy > kbdDragSlopSq) kbdDragging = true;
                    if (kbdDragging) {
                        v.setTranslationX(kbdStartTx + dx);
                        v.setTranslationY(kbdStartTy + dy);
                        clampKbdButton(false);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (kbdDragging) clampKbdButton(true);
                    else v.performClick();
                    kbdDragging = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (kbdDragging) clampKbdButton(true);
                    kbdDragging = false;
                    return true;
                default:
                    return false;
            }
        });
        return btn;
    }

    private void updateKbdButtonImeMargin(int liftPx) {
        if (kbdBtn == null || root == null) return;
        ViewGroup.LayoutParams raw = kbdBtn.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        int baseBottom = dp(72);
        int want = liftPx > 0
            ? Math.max(baseBottom, Math.max(0, liftPx - root.getPaddingBottom()) + dp(12))
            : baseBottom;
        if (lp.bottomMargin != want) {
            lp.bottomMargin = want;
            kbdBtn.setLayoutParams(lp);
        }
    }

    private void clampKbdButton(boolean snapEdge) {
        if (root == null || kbdBtn == null || kbdBtn.getVisibility() != View.VISIBLE) return;
        int bw = kbdBtn.getWidth(), bh = kbdBtn.getHeight();
        int rw = root.getWidth(), rh = root.getHeight();
        if (bw <= 0 || bh <= 0 || rw <= 0 || rh <= 0) return;
        int m = dp(12);
        int leftBound = Math.max(root.getPaddingLeft() + m, gestureInsetLeft + dp(4));
        int rightBound = rw - Math.max(root.getPaddingRight() + m, gestureInsetRight + dp(4));
        int padBottom = Math.max(root.getPaddingBottom(), isImeOverlay() ? imeInsetBottom : 0);
        float minTx = leftBound - kbdBtn.getLeft();
        float maxTx = rightBound - kbdBtn.getRight();
        float minTy = (root.getPaddingTop() + m) - kbdBtn.getTop();
        float maxTy = (rh - padBottom - m) - kbdBtn.getBottom();
        float tx = maxTx < minTx ? (minTx + maxTx) * 0.5f : Math.max(minTx, Math.min(maxTx, kbdBtn.getTranslationX()));
        float ty = maxTy < minTy ? (minTy + maxTy) * 0.5f : Math.max(minTy, Math.min(maxTy, kbdBtn.getTranslationY()));
        if (snapEdge && maxTx > minTx) {
            tx = (tx - minTx < maxTx - tx) ? minTx : maxTx;
        }
        kbdBtn.setTranslationX(tx);
        kbdBtn.setTranslationY(ty);
        if (Build.VERSION.SDK_INT >= 29) {
            int l = Math.round(kbdBtn.getLeft() + tx);
            int t = Math.round(kbdBtn.getTop() + ty);
            root.setSystemGestureExclusionRects(Collections.singletonList(new Rect(l, t, l + bw, t + bh)));
        }
    }

    private static boolean isHardKeyboardActive(Configuration cfg) {
        return cfg != null
            && cfg.keyboard != Configuration.KEYBOARD_NOKEYS
            && cfg.keyboard != Configuration.KEYBOARD_UNDEFINED
            && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
    }

    /* shortcut: reuses !hasTextInput && hasX11Socket (matching manual IME); upgrade to per-client Xwayland tagging
       if a non-text-input Wayland window sharing a session with Xwayland must keep raw keys away from host IMEs. */
    private void syncHwX11Ime(Configuration cfg) {
        boolean want = DesktopLogic.shouldBindHwX11Ime(
            winId > 0, isHardKeyboardActive(cfg), imeEnabled,
            WaylandServer.hasTextInput(winId), !candidateX11Sockets().isEmpty());
        boolean changed = want != imeHwX11;
        imeHwX11 = want;
        if (want && imeManual) {
            imeManual = false;
            imeWantShow = false;
        }
        if (changed && !want && !imeEnabled && !imeManual && activeIc != null) {
            activeIc.resetLocal();
        }
        if (sv != null && sv.getWindowToken() != null && (changed || (want && activeIc == null && hasWindowFocus()))) {
            if (want && !sv.hasFocus()) sv.requestFocus();
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(sv);
        }
    }

    private void syncManualImeButton() {
        syncManualImeButton(getResources().getConfiguration());
    }

    private void syncManualImeButton(Configuration cfg) {
        if (kbdBtn == null) return;
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean autoDisabled = isAutoImeDisabled();
        boolean show = winId > 0 && !hwKbd
            && (autoDisabled || (!imeEnabled && (imeManual || !WaylandServer.hasTextInput(winId))));
        kbdBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            if (Build.VERSION.SDK_INT >= 29 && root != null) {
                root.setSystemGestureExclusionRects(Collections.emptyList());
            }
            return;
        }
        boolean active = imeEnabled ? (imeWasVisible || imeWantShow) : imeManual;
        GradientDrawable bg = (GradientDrawable) kbdBtn.getBackground();
        bg.setColor(active ? 0xE62563EB : (autoDisabled ? 0xCC1C1F26 : 0x991C1F26));
        bg.setStroke(dp(1), active ? 0x99FFFFFF : (autoDisabled ? 0x80FFFFFF : 0x4DFFFFFF));
        kbdBtn.setAlpha(active ? 0.96f : (autoDisabled ? 0.86f : 0.72f));
        kbdBtn.setContentDescription(I18n.t(active ? S.wayland_ime_hide : S.wayland_ime_show));
        if (root != null) root.post(() -> clampKbdButton(false));
    }

    private void onKbdButtonClick() {
        if (imeEnabled) {
            if (imeWasVisible || imeWantShow) {
                imeWantShow = false;
                hideIme();
            } else {
                imeLastManualShowMs = SystemClock.uptimeMillis();
                imeWantShow = true;
                imeInputDirty = true;
                if (!showIme()) imeWantShow = false;
            }
            syncManualImeButton();
        } else {
            setManualIme(!imeManual);
        }
    }

    private void setManualIme(boolean on) {
        if (on && (imeEnabled || isFinishing() || isDestroyed())) return;
        if (imeManual == on) {
            if (on) showIme();
            return;
        }
        imeManual = on;
        imeWantShow = on;
        if (on) imeLastManualShowMs = SystemClock.uptimeMillis();
        if (activeIc != null) activeIc.resetLocal();
        imeInputDirty = false;
        if (sv != null) {
            sv.removeCallbacks(imeShowVerifyTask);
            if (on && !sv.hasFocus()) sv.requestFocus();
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(sv);
        }
        if (on) {
            if (!showIme()) {
                imeManual = false;
                imeWantShow = false;
            }
        } else {
            hideIme();
        }
        syncManualImeButton();
    }

    private void sendSyntheticKey(int evdev) {
        sendSyntheticKey(evdev, false);
    }

    private void sendSyntheticKey(int evdev, boolean shift) {
        if (winId <= 0) return;
        int t = (int) SystemClock.uptimeMillis();
        if (shift) WaylandServer.key(winId, t, 42, 1, 1, 0);
        WaylandServer.key(winId, t, evdev, 1, shift ? 1 : 0, 0);
        WaylandServer.key(winId, t, evdev, 0, shift ? 1 : 0, 0);
        if (shift) WaylandServer.key(winId, t, 42, 0, 0, 0);
    }

    private java.util.List<String> candidateX11Sockets() {
        String instId = winId > 0 ? WaylandServer.instanceIdForWindow(winId) : "";
        return LinuxService.xwaylandSocketPaths(instId);
    }

    private void sendManualText(String s) {
        if (winId <= 0 || s == null || s.isEmpty()) return;
        boolean hasNonAscii = DesktopLogic.containsNonAscii(s);
        if (hasNonAscii || X11ImeBridge.isBusy()) {
            java.util.List<String> socks = candidateX11Sockets();
            if (!socks.isEmpty()) {
                X11ImeBridge.submit(socks, s, () -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) sendAsciiManualText(s);
                }));
                return;
            }
        }
        sendAsciiManualText(s);
    }

    private void sendAsciiManualText(String s) {
        if (winId <= 0 || s == null || s.isEmpty()) return;
        boolean skippedNonAscii = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
            int code = DesktopLogic.asciiToEvdev(ch);
            if (code != 0) {
                sendSyntheticKey(code & 0xFF, (code & 0x100) != 0);
            } else if (ch >= 0x20) {
                skippedNonAscii = true;
            }
        }
        if (skippedNonAscii && !manualNonAsciiWarned) {
            manualNonAsciiWarned = true;
            Toast.makeText(this, I18n.t(S.wayland_ime_non_ascii_hint), Toast.LENGTH_SHORT).show();
        }
    }

    private void cancelPendingImeDisable() {
        imeDisablePending = false;
        if (sv != null) sv.removeCallbacks(imeDisableTask);
    }

    private void commitImeDisable() {
        imeDisablePending = false;
        if (!imeEnabled) return;
        boolean wasActive = imeWasVisible || imeWantShow;
        boolean hadIc = activeIc != null;
        if (imeWantShow && (SystemClock.uptimeMillis() - imeLastManualShowMs) < IME_MANUAL_GRACE_MS) {
            imeEnabled = false;
            imeManual = true;
            imeSuppressAuto = false;
            hasImeCursor = false;
            hasSurr = false; surrText = ""; surrCursor = surrAnchor = 0;
            if (activeIc != null) activeIc.resetLocal();
            imeInputDirty = true;
            if (hasWindowFocus()) showIme();
            syncManualImeButton();
            return;
        }
        imeEnabled = false;
        imeManual = false;
        imeSuppressAuto = false;
        imeWantShow = false;
        imeInputDirty = false;
        hasImeCursor = false;
        hasSurr = false; surrText = ""; surrCursor = surrAnchor = 0;
        if (activeIc != null) activeIc.resetLocal();
        if (wasActive) hideIme();
        if (hadIc && sv != null) {
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(sv);
        }
        syncHwX11Ime(getResources().getConfiguration());
        syncManualImeButton();
    }

    void onImeState(int state, int hint, int purpose, boolean suppressAuto) {
        if (state == 0) {
            if (!imeEnabled) {
                cancelPendingImeDisable();
                return;
            }
            imeDisablePending = true;
            if (sv != null) {
                sv.removeCallbacks(imeDisableTask);
                sv.postDelayed(imeDisableTask, IME_DISABLE_DEBOUNCE_MS);
            } else {
                commitImeDisable();
            }
            return;
        }
        boolean fromDebounce = imeDisablePending;
        cancelPendingImeDisable();
        boolean wasEnabled = imeEnabled;
        boolean wasHwX11 = imeHwX11;
        boolean hwKbd = isHardKeyboardActive(getResources().getConfiguration());
        boolean restart = !wasEnabled || imeManual || wasHwX11 || fromDebounce || state == 2 || imeHint != hint || imePurpose != purpose;
        boolean autoShow = !isAutoImeDisabled() && !suppressAuto;
        imeSeq++;
        imeEnabled = true;
        imeManual = false;
        imeHwX11 = false;
        imeSuppressAuto = suppressAuto;
        if (autoShow) {
            imeWantShow = true;
        } else if (suppressAuto && (imeWasVisible || imeWantShow)) {
            imeWantShow = false;
            hideIme();
        }
        if (!fromDebounce && !wasEnabled) hasImeCursor = false;
        imeHint = hint;
        imePurpose = purpose;
        hasSurr = false; surrText = ""; surrCursor = surrAnchor = 0;
        if (activeIc != null) activeIc.resetLocal();
        if (restart) {
            if (sv != null && (autoShow || imeWasVisible || imeWantShow || (hwKbd && !suppressAuto))) {
                imeInputDirty = false;
                InputMethodManager imm = getImm();
                if (imm != null) imm.restartInput(sv);
            } else {
                imeInputDirty = true;
            }
        }
        syncManualImeButton();
        if (hasWindowFocus() && (autoShow || imeWantShow)) showIme();
    }

    void onImeSurrounding(byte[] utf8, int cursorByte, int anchorByte, int cause) {
        hasSurr = true;
        if (imeSuppressAuto && imeEnabled) {
            imeSuppressAuto = false;
            if (!isAutoImeDisabled() && hasWindowFocus() && !imeWantShow) {
                imeWantShow = true;
                showIme();
                syncManualImeButton();
            }
        }
        if (utf8 != null && utf8.length > 0) {
            surrText = new String(utf8, StandardCharsets.UTF_8);
            surrCursor = utf8ByteToUtf16(utf8, cursorByte);
            surrAnchor = utf8ByteToUtf16(utf8, anchorByte);
        } else {
            surrText = "";
            surrCursor = surrAnchor = 0;
        }
        if (cause == 1 && imeEnabled && sv != null) {
            imeSeq++;
            InputMethodManager imm = getImm();
            if (imm == null) return;
            if (activeIc != null && activeIc.hasComposing()) {
                activeIc.resetLocal();
                imm.restartInput(sv);
            } else {
                imm.updateSelection(sv, surrCursor, surrAnchor, -1, -1);
            }
        }
    }

    void onImeCursor(int x, int y, int w, int h) {
        hasImeCursor = true;
        imeCurX = x; imeCurY = y; imeCurW = w; imeCurH = h;
    }

    void openPopup(int popupId, int x, int y, int w, int h) {
        closePopup(popupId);
        clearPendingPopupRaises();
        if (sv == null || isFinishing() || isDestroyed()) return;
        SurfaceView psv = new SurfaceView(this);
        psv.setZOrderOnTop(true);
        psv.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        psv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {}
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (width > 0 && height > 0) {
                    WaylandServer.attachPopupSurface(popupId, holder.getSurface(), width, height);
                }
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                WaylandServer.detachPopupSurface(popupId);
            }
        });
        psv.setOnTouchListener((v, ev) -> handleTouchOrMouse(popupId, ev));
        psv.setOnGenericMotionListener((v, ev) -> handleGenericMotion(popupId, ev));
        PopupWindow pw = new PopupWindow(psv, Math.max(1, w), Math.max(1, h), false);
        pw.setBackgroundDrawable(null);
        pw.setTouchable(true);
        pw.setOutsideTouchable(false);
        pw.setClippingEnabled(true);
        PopupEntry pe = new PopupEntry(pw, x, y, Math.max(1, w), Math.max(1, h));
        popups.put(popupId, pe);
        Runnable show = () -> {
            if (pe.closed || isFinishing() || isDestroyed() || sv == null || sv.getWindowToken() == null) return;
            int[] loc = new int[2];
            sv.getLocationInWindow(loc);
            try {
                pw.showAtLocation(sv, Gravity.NO_GRAVITY, loc[0] + pe.x, loc[1] + pe.y);
            } catch (Throwable ignored) {}
        };
        if (sv.isAttachedToWindow() && sv.getWindowToken() != null) show.run();
        else sv.post(show);
    }

    void updatePopup(int popupId, int x, int y, int w, int h) {
        PopupEntry pe = popups.get(popupId);
        if (pe == null || pe.closed || sv == null) return;
        pe.x = x; pe.y = y; pe.w = Math.max(1, w); pe.h = Math.max(1, h);
        if (pe.pw.isShowing()) {
            int[] loc = new int[2];
            sv.getLocationInWindow(loc);
            try { pe.pw.update(loc[0] + pe.x, loc[1] + pe.y, pe.w, pe.h); } catch (Throwable ignored) {}
        }
    }

    private void clearPendingPopupRaises() {
        if (sv != null) sv.removeCallbacks(flushPopupRaisesTask);
        pendingPopupRaises.clear();
    }

    void raisePopup(int popupId) {
        PopupEntry pe = popups.get(popupId);
        if (pe == null || pe.closed || popups.size() <= 1) return;
        if (activePopupGesture != 0) {
            pendingPopupRaises.remove((Integer) popupId);
            pendingPopupRaises.add(popupId);
            return;
        }
        reshowPopup(pe);
    }

    private void endPopupGesture(int popupId) {
        if (activePopupGesture != popupId) return;
        activePopupGesture = 0;
        if (!pendingPopupRaises.isEmpty() && sv != null) {
            sv.removeCallbacks(flushPopupRaisesTask);
            /* Brief delay lets a quick tap on a dialog's close button close it without flickering. */
            sv.postDelayed(flushPopupRaisesTask, 50L);
        }
    }

    private void flushPopupRaises() {
        if (activePopupGesture != 0 || pendingPopupRaises.isEmpty()) return;
        ArrayList<Integer> ids = new ArrayList<>(pendingPopupRaises);
        pendingPopupRaises.clear();
        if (popups.size() <= 1) return;
        for (int id : ids) {
            PopupEntry pe = popups.get(id);
            if (pe != null && !pe.closed) reshowPopup(pe);
        }
    }

    private void reshowPopup(PopupEntry pe) {
        if (pe.closed || !pe.pw.isShowing() || isFinishing() || isDestroyed()
            || sv == null || sv.getWindowToken() == null) return;
        int[] loc = new int[2];
        sv.getLocationInWindow(loc);
        try {
            pe.pw.dismiss();
            pe.pw.setWidth(pe.w);
            pe.pw.setHeight(pe.h);
            pe.pw.showAtLocation(sv, Gravity.NO_GRAVITY, loc[0] + pe.x, loc[1] + pe.y);
        } catch (Throwable ignored) {}
    }

    void closePopup(int popupId) {
        int now = (int) SystemClock.uptimeMillis();
        if (emuActive && emuPopup == popupId) cancelEmuTouch(now);
        if ((stylusGestureActive || stylusNativeHovering || stylusPtrHovering) && stylusPopup == popupId) {
            cancelStylus(now);
        }
        if (activePopupGesture == popupId) activePopupGesture = 0;
        pendingPopupRaises.remove((Integer) popupId);
        PopupEntry pe = popups.get(popupId);
        if (pe == null) return;
        pe.closed = true;
        popups.remove(popupId);
        try { if (pe.pw.isShowing()) pe.pw.dismiss(); } catch (Throwable ignored) {}
    }

    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb != null || winId <= 0 || isDestroyed()) return;
        OnBackInvokedCallback cb = this::handleBackAction;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        backCb = cb;
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCb == null) return;
        try {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCb);
        } catch (Throwable ignored) {}
        backCb = null;
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (winId > 0) {
            handleBackAction();
            return;
        }
        super.onBackPressed();
    }

    private void handleBackAction() {
        if (handoffPending) {
            WaylandServer.cancelHandoff(this);
            finishAndRemoveTask();
            return;
        }
        if (winId <= 0 || isFinishing() || isDestroyed()) return;
        if (popups.size() > 0 && WaylandServer.dismissPopups(winId)) return;
        String mode = WaylandServer.windowBackMode(this, winId);
        if (DesktopLogic.BACK_MODE_IGNORE.equals(mode)) return;
        if (DesktopLogic.BACK_MODE_BACKGROUND.equals(mode)) {
            WaylandServer.moveWindowChainToBack(winId, this);
            return;
        }
        if (DesktopLogic.BACK_MODE_DOUBLE_CLOSE.equals(mode)) {
            if (WaylandServer.hasParentWindow(winId)) {
                WaylandServer.requestClose(winId);
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (lastBackCloseMs > 0L && (now - lastBackCloseMs) <= DOUBLE_BACK_EXIT_MS) {
                lastBackCloseMs = 0L;
                WaylandServer.requestClose(winId);
            } else {
                lastBackCloseMs = now;
                Toast.makeText(this, I18n.t(S.wayland_double_back_close), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (DesktopLogic.BACK_MODE_NAV_BACK.equals(mode)) {
            sendSyntheticKey(EVDEV_BACK);
            return;
        }
        sendSyntheticKey(EVDEV_ESC);
    }

    void onPointerLockChanged(boolean locked) {
        pointerLocked = locked;
        if (isFinishing() || isDestroyed() || sv == null) return;
        syncPointerCapture();
    }

    private void syncPointerCapture() {
        if (sv == null) return;
        boolean want = pointerLocked && hasWindowFocus() && !isFinishing() && !isDestroyed();
        if (want) {
            if (!sv.hasFocus()) sv.requestFocus();
            if (!sv.hasPointerCapture()) sv.requestPointerCapture();
        } else {
            capturedTpValid = false;
            if (sv.hasPointerCapture()) sv.releasePointerCapture();
            pointerCaptureActive = false;
        }
    }

    private void handlePointerCaptureChange(boolean hasCapture) {
        boolean wasActive = pointerCaptureActive;
        pointerCaptureActive = hasCapture;
        capturedTpValid = false;
        if (hasCapture) {
            if (!pointerLocked || !hasWindowFocus() || isFinishing() || isDestroyed()) {
                if (sv != null && sv.hasPointerCapture()) sv.releasePointerCapture();
                pointerCaptureActive = false;
            }
        } else if (wasActive && pointerLocked && hasWindowFocus() && winId > 0) {
            /* Capture was revoked while focused (e.g. system release shortcut): notify client so user is never trapped. */
            pointerLocked = false;
            WaylandServer.unlockPointer(winId);
        }
    }

    private boolean handleCapturedPointer(MotionEvent ev) {
        if (winId <= 0 || ev == null) return false;
        int act = ev.getActionMasked();
        int t = (int) ev.getEventTime();

        /* Trackpads in capture mode report absolute finger coordinates on the pad rather than relative deltas. */
        if (ev.isFromSource(InputDevice.SOURCE_TOUCHPAD) && !ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            switch (act) {
                case MotionEvent.ACTION_DOWN:
                    capturedTpValid = ev.getPointerCount() == 1;
                    if (capturedTpValid) { capturedTpX = ev.getX(0); capturedTpY = ev.getY(0); }
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (ev.getPointerCount() == 1) {
                        int hist = ev.getHistorySize();
                        for (int h = 0; h < hist; h++) {
                            float hx = ev.getHistoricalX(0, h), hy = ev.getHistoricalY(0, h);
                            if (capturedTpValid) {
                                float dx = hx - capturedTpX, dy = hy - capturedTpY;
                                if (dx != 0f || dy != 0f) {
                                    WaylandServer.pointerRelative(winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                                }
                            }
                            capturedTpX = hx; capturedTpY = hy; capturedTpValid = true;
                        }
                        float x = ev.getX(0), y = ev.getY(0);
                        if (capturedTpValid) {
                            float dx = x - capturedTpX, dy = y - capturedTpY;
                            if (dx != 0f || dy != 0f) {
                                WaylandServer.pointerRelative(winId, dx, dy, ev.getEventTime() * 1000L);
                            }
                        }
                        capturedTpX = x; capturedTpY = y; capturedTpValid = true;
                    } else {
                        capturedTpValid = false;
                    }
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    capturedTpValid = false;
                    if (act == MotionEvent.ACTION_UP) {
                        syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                    } else if (!hasWindowFocus()) {
                        syncMouseButtons(0, t, 0, 0f, 0f, true);
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    capturedTpValid = false;
                    return true;
                case MotionEvent.ACTION_SCROLL: {
                    float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                    float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                    WaylandServer.pointer(winId, 0, 3, t, vs, hs, 0);
                    return true;
                }
                default:
                    return true;
            }
        }

        switch (act) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_HOVER_MOVE: {
                int hist = ev.getHistorySize();
                for (int h = 0; h < hist; h++) {
                    float dx = ev.getHistoricalX(0, h), dy = ev.getHistoricalY(0, h);
                    if (dx != 0f || dy != 0f) {
                        WaylandServer.pointerRelative(winId, dx, dy, ev.getHistoricalEventTime(h) * 1000L);
                    }
                }
                float dx = ev.getX(), dy = ev.getY();
                if (dx != 0f || dy != 0f) {
                    WaylandServer.pointerRelative(winId, dx, dy, ev.getEventTime() * 1000L);
                }
                syncMouseButtons(0, t, ev.getButtonState(), 0f, 0f, true);
                return true;
            }
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
            case MotionEvent.ACTION_UP: {
                int bs = (act == MotionEvent.ACTION_UP) ? 0 : ev.getButtonState();
                if (bs == 0 && act == MotionEvent.ACTION_DOWN && lastButtonState == 0) bs = MotionEvent.BUTTON_PRIMARY;
                syncMouseButtons(0, t, bs, 0f, 0f, true);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (!hasWindowFocus()) syncMouseButtons(0, t, 0, 0f, 0f, true);
                return true;
            case MotionEvent.ACTION_SCROLL: {
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointer(winId, 0, 3, t, vs, hs, 0);
                return true;
            }
            default:
                return true;
        }
    }

    private void syncMouseButtons(int popupId, int t, int state, float x, float y, boolean relative) {
        int diff = state ^ lastButtonState;
        if (diff == 0) return;
        int down = relative ? 5 : 1;
        int up = relative ? 6 : 2;
        if ((diff & MotionEvent.BUTTON_PRIMARY) != 0) {
            WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_PRIMARY) != 0 ? down : up, t, x, y, BTN_LEFT);
        }
        if ((diff & MotionEvent.BUTTON_SECONDARY) != 0) {
            WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_SECONDARY) != 0 ? down : up, t, x, y, BTN_RIGHT);
        }
        if ((diff & MotionEvent.BUTTON_TERTIARY) != 0) {
            WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_TERTIARY) != 0 ? down : up, t, x, y, BTN_MIDDLE);
        }
        if ((diff & MotionEvent.BUTTON_BACK) != 0) {
            lastMouseBackMs = SystemClock.uptimeMillis();
            WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_BACK) != 0 ? down : up, t, x, y, BTN_SIDE);
        }
        if ((diff & MotionEvent.BUTTON_FORWARD) != 0) {
            lastMouseFwdMs = SystemClock.uptimeMillis();
            WaylandServer.pointer(winId, popupId, (state & MotionEvent.BUTTON_FORWARD) != 0 ? down : up, t, x, y, BTN_EXTRA);
        }
        lastButtonState = state;
    }

    private void cancelEmuTouch(int t) {
        if (sv != null) sv.removeCallbacks(emuLongPressTask);
        if (!emuActive) return;
        if (winId > 0) {
            if (emuMode == EMU_DRAG) {
                WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
            } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                WaylandServer.pointer(winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
            }
        }
        emuActive = false;
        emuMode = EMU_NONE;
        emuCanDrag = false;
        emuScrollAxes = 0;
    }

    private void sendEmuScroll(int t, float dxPx, float dyPx) {
        /* shortcut: 1:1 finger scroll without fling inertia or pinch-zoom; add VelocityTracker if needed */
        float d = getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 1f;
        /* Natural scrolling: moving finger up/left scrolls viewport down/right (+axis in Wayland). */
        float vs = -dyPx / d;
        float hs = -dxPx / d;
        int iv = (int) (vs * 256f), ih = (int) (hs * 256f);
        if (iv != 0) emuScrollAxes |= 1;
        if (ih != 0) emuScrollAxes |= 2;
        if (iv != 0 || ih != 0) WaylandServer.pointer(winId, emuPopup, 3, t, vs, hs, AXIS_FINGER);
    }

    private static float centroid(MotionEvent ev, boolean isY, int skipIdx) {
        float sum = 0f;
        int n = 0;
        for (int i = 0; i < ev.getPointerCount(); i++) {
            if (i == skipIdx) continue;
            sum += isY ? ev.getY(i) : ev.getX(i);
            n++;
        }
        return n > 0 ? sum / n : 0f;
    }

    private void handleEmulatedTouch(int popupId, int act, int idx, int t, MotionEvent ev) {
        switch (act) {
            case MotionEvent.ACTION_DOWN: {
                float x = ev.getX(0), y = ev.getY(0);
                long now = ev.getEventTime();
                float tdx = x - emuLastTapX, tdy = y - emuLastTapY;
                emuActive = true;
                emuPopup = popupId;
                emuMode = EMU_PENDING;
                emuScrollAxes = 0;
                emuDownX = emuLastX = x;
                emuDownY = emuLastY = y;
                emuCanDrag = popupId == emuLastTapPopup && emuLastTapTime > 0L
                    && (now - emuLastTapTime) <= doubleTapTimeoutMs
                    && (tdx * tdx + tdy * tdy) <= doubleTapSlopSq;
                if (sv != null && !emuCanDrag) sv.postDelayed(emuLongPressTask, longPressTimeoutMs);
                return;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (sv != null) sv.removeCallbacks(emuLongPressTask);
                tapMoved = true;
                emuCanDrag = false;
                emuLastTapTime = 0L;
                if (emuMode == EMU_DRAG) {
                    WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
                }
                if (emuMode != EMU_DONE) {
                    boolean entering = emuMode != EMU_SCROLL;
                    emuMode = EMU_SCROLL;
                    emuLastX = centroid(ev, false, -1);
                    emuLastY = centroid(ev, true, -1);
                    if (entering) WaylandServer.pointer(winId, emuPopup, 0, t, emuLastX, emuLastY, 0);
                }
                return;
            }
            case MotionEvent.ACTION_MOVE: {
                if (emuMode == EMU_PENDING) {
                    float x = ev.getX(0), y = ev.getY(0);
                    float dx = x - emuDownX, dy = y - emuDownY;
                    if (dx * dx + dy * dy <= touchSlopSq) return;
                    if (sv != null) sv.removeCallbacks(emuLongPressTask);
                    tapMoved = true;
                    emuLastTapTime = 0L;
                    WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
                    if (emuCanDrag) {
                        emuMode = EMU_DRAG;
                        emuCanDrag = false;
                        WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
                        WaylandServer.pointer(winId, emuPopup, 0, t, x, y, 0);
                    } else {
                        emuMode = EMU_SCROLL;
                        sendEmuScroll(t, dx, dy);
                    }
                    emuLastX = x;
                    emuLastY = y;
                } else if (emuMode == EMU_DRAG) {
                    float x = ev.getX(0), y = ev.getY(0);
                    WaylandServer.pointer(winId, emuPopup, 0, t, x, y, 0);
                    emuLastX = x;
                    emuLastY = y;
                } else if (emuMode == EMU_SCROLL) {
                    float cx = centroid(ev, false, -1), cy = centroid(ev, true, -1);
                    float dx = cx - emuLastX, dy = cy - emuLastY;
                    emuLastX = cx;
                    emuLastY = cy;
                    sendEmuScroll(t, dx, dy);
                }
                return;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (emuMode == EMU_SCROLL && ev.getPointerCount() > 1) {
                    /* Re-anchor centroid to remaining fingers so lifting one does not jump the scroll offset. */
                    emuLastX = centroid(ev, false, idx);
                    emuLastY = centroid(ev, true, idx);
                }
                return;
            case MotionEvent.ACTION_UP:
                if (sv != null) sv.removeCallbacks(emuLongPressTask);
                if (emuMode == EMU_PENDING) {
                    WaylandServer.pointer(winId, emuPopup, 0, t, emuDownX, emuDownY, 0);
                    WaylandServer.pointer(winId, emuPopup, 1, t, emuDownX, emuDownY, BTN_LEFT);
                    WaylandServer.pointer(winId, emuPopup, 2, t, emuDownX, emuDownY, BTN_LEFT);
                    emuLastTapTime = ev.getEventTime();
                    emuLastTapX = emuDownX;
                    emuLastTapY = emuDownY;
                    emuLastTapPopup = popupId;
                } else if (emuMode == EMU_DRAG) {
                    WaylandServer.pointer(winId, emuPopup, 2, t, emuLastX, emuLastY, BTN_LEFT);
                } else if (emuMode == EMU_SCROLL && emuScrollAxes != 0) {
                    WaylandServer.pointer(winId, emuPopup, 3, t, 0f, 0f, AXIS_STOP | (emuScrollAxes << 2));
                }
                emuActive = false;
                emuMode = EMU_NONE;
                emuCanDrag = false;
                emuScrollAxes = 0;
                maybeReshowImeAfterTap(popupId, ev);
                return;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                cancelEmuTouch(t);
                return;
            default:
        }
    }

    private void maybeReshowImeAfterTap(int popupId, MotionEvent ev) {
        if (popupId != 0 || tapMoved || tapWasPopupOpen || sv == null
            || (ev.getEventTime() - tapDownTime) >= longPressTimeoutMs) {
            return;
        }
        boolean autoDisabled = isAutoImeDisabled();
        if (!autoDisabled && imeEnabled && !imeDisablePending && !imeSuppressAuto
            && (imePurpose == 13 || (!hasSurr && !hasImeCursor))) {
            imeWantShow = true;
            showIme();
            syncManualImeButton();
            return;
        }
        if (!autoDisabled && (!imeEnabled || imeSuppressAuto)) return;
        /* Wait briefly so GUI taps that blur/open popups do not reopen a dismissed IME,
         * and taps on an unfocused text box can receive enable + cursor_rectangle first. */
        final float tx = tapDownX, ty = tapDownY;
        final int seq = tapDownImeSeq, tok = ++imeReshowToken;
        sv.postDelayed(() -> {
            if (tok != imeReshowToken || !imeEnabled || imeDisablePending || imeSuppressAuto
                || !hasWindowFocus() || popups.size() > 0) return;
            float d = getResources().getDisplayMetrics().density;
            boolean near = hasImeCursor
                && DesktopLogic.isTapNearImeCursor(tx, ty, imeCurX, imeCurY, imeCurW, imeCurH, d);
            if (autoDisabled) {
                if (near) {
                    imeWantShow = true;
                    if (!showIme()) imeWantShow = false;
                    syncManualImeButton();
                }
            } else if (imeSeq != seq || near) {
                imeWantShow = true;
                if (!showIme()) imeWantShow = false;
                syncManualImeButton();
            }
        }, 100L);
    }

    private static int stylusButtonMask(MotionEvent ev) {
        int bs = ev.getButtonState();
        int mask = 0;
        if ((bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) mask |= 1;
        if ((bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) mask |= 2;
        return mask;
    }

    private void syncStylusFallbackButtons(int popupId, int t, int mask, float x, float y) {
        int diff = mask ^ stylusPtrBtns;
        if (diff == 0 || winId <= 0) return;
        if ((diff & 1) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 1) != 0 ? 1 : 2, t, x, y, BTN_LEFT);
        }
        if ((diff & 2) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 2) != 0 ? 1 : 2, t, x, y, BTN_RIGHT);
        }
        if ((diff & 4) != 0) {
            WaylandServer.pointer(winId, popupId, (mask & 4) != 0 ? 1 : 2, t, x, y, BTN_MIDDLE);
        }
        stylusPtrBtns = mask;
    }

    private void sendNativeTabletSample(int popupId, int kind, int toolKind, int timeMs,
                                        float x, float y, float pressure, float distance,
                                        float tiltRad, float orientRad, int btnMask) {
        DesktopLogic.stylusTiltToDeg(tiltRad, orientRad, stylusTiltBuf);
        WaylandServer.tablet(winId, popupId, kind, toolKind, timeMs, x, y,
                             pressure, distance, stylusTiltBuf[0], stylusTiltBuf[1], btnMask);
    }

    private void cancelStylus(int t) {
        if (sv != null) sv.removeCallbacks(stylusProxOutTask);
        if (winId > 0) {
            if (stylusGestureActive) {
                if (stylusGestureNative) {
                    WaylandServer.tablet(winId, stylusPopup, TABLET_CANCEL, -1, t,
                                         0f, 0f, 0f, 0f, 0f, 0f, 0);
                } else {
                    syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
                }
            } else if (stylusNativeHovering) {
                WaylandServer.tablet(winId, stylusPopup, TABLET_PROX_OUT, -1, t,
                                     0f, 0f, 0f, 0f, 0f, 0f, 0);
            }
            if (stylusPtrHovering) {
                syncStylusFallbackButtons(stylusPopup, t, 0, stylusLastX, stylusLastY);
                WaylandServer.pointer(winId, stylusPopup, 4, t, 0f, 0f, 0);
            }
        }
        stylusGestureActive = false;
        stylusGestureNative = false;
        stylusNativeHovering = false;
        stylusPtrHovering = false;
        stylusPtrBtns = 0;
    }

    private int resolveStylusToolKind(MotionEvent ev) {
        return (ev.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || stylusEraserToggle) ? 1 : 0;
    }

    private boolean handleStylusTouch(int popupId, MotionEvent ev) {
        if (sv != null) sv.removeCallbacks(stylusProxOutTask);
        int act = ev.getActionMasked();
        int toolKind = resolveStylusToolKind(ev);
        int t = (int) ev.getEventTime();
        float x = ev.getX(0), y = ev.getY(0);
        int btnMask = stylusButtonMask(ev);

        if (act == MotionEvent.ACTION_DOWN) {
            if (emuActive) cancelEmuTouch(t);
            if (stylusGestureActive) cancelStylus(t);
            if (popupId > 0) activePopupGesture = popupId;
            if (popupId == 0) {
                tapDownX = x; tapDownY = y;
                tapDownTime = ev.getEventTime();
                tapMoved = false;
                tapWasPopupOpen = popups.size() > 0;
                tapDownImeSeq = imeSeq;
            }
            boolean useNative = WaylandServer.hasTablet(winId);
            stylusGestureActive = true;
            stylusGestureNative = useNative;
            stylusPopup = popupId;
            stylusToolKind = toolKind;
            stylusLastX = x;
            stylusLastY = y;
            if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
            if (useNative) {
                if (stylusPtrHovering) {
                    syncStylusFallbackButtons(popupId, t, 0, x, y);
                    stylusPtrHovering = false;
                    WaylandServer.pointer(winId, popupId, 4, t, 0f, 0f, 0);
                }
                stylusNativeHovering = true;
                sendNativeTabletSample(popupId, TABLET_DOWN, toolKind, t, x, y,
                    ev.getPressure(0), 0f,
                    ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                    ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
            } else {
                stylusPtrHovering = true;
                WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
                syncStylusFallbackButtons(popupId, t, 1 | (btnMask << 1), x, y);
            }
            return true;
        }

        if (!stylusGestureActive) {
            if (act == MotionEvent.ACTION_CANCEL && popupId > 0) endPopupGesture(popupId);
            return true;
        }

        switch (act) {
            case MotionEvent.ACTION_MOVE: {
                if (popupId == 0 && !tapMoved) {
                    float dx = x - tapDownX, dy = y - tapDownY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
                int hist = ev.getHistorySize();
                if (stylusGestureNative) {
                    for (int h = 0; h < hist; h++) {
                        sendNativeTabletSample(stylusPopup, TABLET_MOVE, stylusToolKind,
                            (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h),
                            ev.getHistoricalPressure(0, h), 0f,
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), btnMask);
                    }
                    sendNativeTabletSample(stylusPopup, TABLET_MOVE, stylusToolKind, t, x, y,
                        ev.getPressure(0), 0f,
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    for (int h = 0; h < hist; h++) {
                        WaylandServer.pointer(winId, stylusPopup, 0, (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0);
                    }
                    WaylandServer.pointer(winId, stylusPopup, 0, t, x, y, 0);
                    syncStylusFallbackButtons(stylusPopup, t, 1 | (btnMask << 1), x, y);
                }
                stylusLastX = x;
                stylusLastY = y;
                if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                return true;
            }
            case MotionEvent.ACTION_UP:
                stylusLastX = x;
                stylusLastY = y;
                if (stylusPopup == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (stylusGestureNative) {
                    sendNativeTabletSample(stylusPopup, TABLET_UP, stylusToolKind, t, x, y,
                        0f, 0f,
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    WaylandServer.pointer(winId, stylusPopup, 0, t, x, y, 0);
                    syncStylusFallbackButtons(stylusPopup, t, btnMask << 1, x, y);
                }
                stylusGestureActive = false;
                if (sv != null) sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                if (popupId > 0) endPopupGesture(popupId);
                maybeReshowImeAfterTap(popupId, ev);
                return true;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                cancelStylus(t);
                if (popupId > 0) endPopupGesture(popupId);
                return true;
            default:
                return true;
        }
    }

    private boolean handleStylusGenericMotion(int popupId, MotionEvent ev) {
        int act = ev.getActionMasked();
        int t = (int) ev.getEventTime();
        int toolKind = resolveStylusToolKind(ev);
        float x = ev.getX(0), y = ev.getY(0);
        int btnMask = stylusButtonMask(ev);

        switch (act) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE: {
                if (sv != null) sv.removeCallbacks(stylusProxOutTask);
                if (stylusGestureActive) return true;
                stylusPopup = popupId;
                stylusToolKind = toolKind;
                stylusLastX = x;
                stylusLastY = y;
                if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (WaylandServer.hasTablet(winId)) {
                    if (stylusPtrHovering) {
                        syncStylusFallbackButtons(popupId, t, 0, x, y);
                        stylusPtrHovering = false;
                        WaylandServer.pointer(winId, popupId, 4, t, 0f, 0f, 0);
                    }
                    stylusNativeHovering = true;
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        sendNativeTabletSample(popupId, TABLET_HOVER, toolKind,
                            (int) ev.getHistoricalEventTime(h),
                            ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0f,
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h),
                            ev.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), btnMask);
                    }
                    sendNativeTabletSample(popupId, TABLET_HOVER, toolKind, t, x, y, 0f,
                        ev.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    stylusPtrHovering = true;
                    WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
                    syncStylusFallbackButtons(popupId, t, btnMask << 1, x, y);
                }
                return true;
            }
            case MotionEvent.ACTION_HOVER_EXIT:
                /* Delay proximity_out briefly because Android emits HOVER_EXIT right before ACTION_DOWN. */
                if (!stylusGestureActive && sv != null) {
                    sv.removeCallbacks(stylusProxOutTask);
                    sv.postDelayed(stylusProxOutTask, STYLUS_PROX_OUT_DELAY_MS);
                }
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                if (sv != null) sv.removeCallbacks(stylusProxOutTask);
                stylusLastX = x;
                stylusLastY = y;
                if (popupId == 0) { stylusMainX = x; stylusMainY = y; stylusHasPos = true; }
                if (WaylandServer.hasTablet(winId)) {
                    int kind = stylusGestureActive ? TABLET_MOVE : TABLET_HOVER;
                    int pId = stylusGestureActive ? stylusPopup : popupId;
                    int tk = stylusGestureActive ? stylusToolKind : toolKind;
                    if (!stylusGestureActive) {
                        stylusPopup = popupId;
                        stylusToolKind = toolKind;
                        stylusNativeHovering = true;
                    }
                    sendNativeTabletSample(pId, kind, tk, t, x, y,
                        stylusGestureActive ? ev.getPressure(0) : 0f,
                        stylusGestureActive ? 0f : ev.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
                        ev.getAxisValue(MotionEvent.AXIS_TILT, 0),
                        ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), btnMask);
                } else {
                    int pId = stylusGestureActive ? stylusPopup : popupId;
                    stylusPtrHovering = true;
                    WaylandServer.pointer(winId, pId, 0, t, x, y, 0);
                    syncStylusFallbackButtons(pId, t, (stylusGestureActive ? 1 : 0) | (btnMask << 1), x, y);
                }
                return true;
            default:
                return false;
        }
    }

    private boolean handleTouchOrMouse(int popupId, MotionEvent ev) {
        if (winId <= 0) return false;
        if ((stylusGestureActive && popupId == stylusPopup) || isStylusEvent(ev)) {
            return handleStylusTouch(popupId, ev);
        }
        int t = (int) ev.getEventTime();
        if (isPointerEvent(ev)) {
            float x = ev.getX(), y = ev.getY();
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_CANCEL && popupId == 0 && (pointerLocked || pointerCaptureActive)) {
                /* Android cancels the active non-captured touch/mouse stream when entering pointer capture mid-drag. */
                return true;
            }
            if (popupId > 0 && act == MotionEvent.ACTION_DOWN) activePopupGesture = popupId;
            int hist = (act == MotionEvent.ACTION_MOVE) ? ev.getHistorySize() : 0;
            for (int h = 0; h < hist; h++) {
                WaylandServer.pointer(winId, popupId, 0, (int) ev.getHistoricalEventTime(h),
                    ev.getHistoricalX(0, h), ev.getHistoricalY(0, h), 0);
            }
            WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
            int bs = ev.getButtonState();
            if (bs == 0 && act == MotionEvent.ACTION_DOWN) bs = MotionEvent.BUTTON_PRIMARY;
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) bs = 0;
            syncMouseButtons(popupId, t, bs, x, y, false);
            if (popupId > 0 && bs == 0 && (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL)) {
                endPopupGesture(popupId);
            }
            return true;
        }
        int act = ev.getActionMasked();
        int idx = ev.getActionIndex();
        if (act == MotionEvent.ACTION_DOWN) {
            if (emuActive) cancelEmuTouch(t);
            if (popupId > 0) activePopupGesture = popupId;
            if (popupId == 0) {
                tapDownX = ev.getX(0); tapDownY = ev.getY(0);
                tapDownTime = ev.getEventTime();
                tapMoved = false;
                tapWasPopupOpen = popups.size() > 0;
                tapDownImeSeq = imeSeq;
            }
            if (!WaylandServer.hasTouch(winId)) {
                handleEmulatedTouch(popupId, act, idx, t, ev);
                return true;
            }
        } else if (emuActive && popupId == emuPopup) {
            handleEmulatedTouch(popupId, act, idx, t, ev);
            if (popupId > 0 && (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL)) {
                endPopupGesture(popupId);
            }
            return true;
        }
        switch (act) {
            case MotionEvent.ACTION_DOWN:
                WaylandServer.touch(winId, popupId, 0, t, ev.getPointerId(idx), ev.getX(idx), ev.getY(idx));
                WaylandServer.touch(winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                tapMoved = true;
                WaylandServer.touch(winId, popupId, 0, t, ev.getPointerId(idx), ev.getX(idx), ev.getY(idx));
                WaylandServer.touch(winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (popupId == 0 && !tapMoved && ev.getPointerCount() == 1) {
                    float dx = ev.getX(0) - tapDownX, dy = ev.getY(0) - tapDownY;
                    if (dx * dx + dy * dy > touchSlopSq) tapMoved = true;
                }
                for (int i = 0; i < ev.getPointerCount(); i++) {
                    WaylandServer.touch(winId, popupId, 1, t, ev.getPointerId(i), ev.getX(i), ev.getY(i));
                }
                WaylandServer.touch(winId, popupId, 3, t, 0, 0f, 0f);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                WaylandServer.touch(winId, popupId, 2, t, ev.getPointerId(idx), 0f, 0f);
                WaylandServer.touch(winId, popupId, 3, t, 0, 0f, 0f);
                if (act == MotionEvent.ACTION_UP) {
                    if (popupId > 0) endPopupGesture(popupId);
                    maybeReshowImeAfterTap(popupId, ev);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                tapMoved = true;
                WaylandServer.touch(winId, popupId, 4, t, 0, 0f, 0f);
                if (popupId > 0) endPopupGesture(popupId);
                return true;
            default:
                return false;
        }
    }

    private void setDropHighlight(boolean visible) {
        if (dropOverlay != null) dropOverlay.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private boolean handleDrag(DragEvent ev) {
        if (ev == null) return false;
        switch (ev.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                dragActive = false;
                dragEnteredSent = false;
                dragDropDispatched = false;
                dragDesc = ev.getClipDescription();
                return winId > 0 && DndBridge.onDragStarted(dragDesc);
            case DragEvent.ACTION_DRAG_ENTERED: {
                if (winId <= 0) return false;
                int now = (int) SystemClock.uptimeMillis();
                cancelEmuTouch(now);
                cancelStylus(now);
                if (ev.getClipDescription() != null) dragDesc = ev.getClipDescription();
                dragActive = true;
                dragEnteredSent = false;
                dragDropDispatched = false;
                setDropHighlight(true);
                /* Defer Wayland enter to the first ACTION_DRAG_LOCATION because ACTION_DRAG_ENTERED reports (0, 0). */
                return true;
            }
            case DragEvent.ACTION_DRAG_LOCATION:
                if (dragActive && winId > 0) {
                    if (!dragEnteredSent) {
                        dragEnteredSent = true;
                        DndBridge.onDragEntered(winId, ev.getX(), ev.getY(), dragDesc);
                    } else {
                        DndBridge.onDragLocation(winId, (int) SystemClock.uptimeMillis(), ev.getX(), ev.getY());
                    }
                }
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
                setDropHighlight(false);
                if (dragEnteredSent && winId > 0) DndBridge.onDragExited(winId);
                dragActive = false;
                dragEnteredSent = false;
                return true;
            case DragEvent.ACTION_DROP: {
                setDropHighlight(false);
                dragActive = false;
                dragEnteredSent = false;
                dragDesc = null;
                if (winId <= 0 || sv == null) return false;
                boolean accepted = DndBridge.onDrop(this, winId, ev.getX(), ev.getY(),
                    sv.getWidth(), sv.getHeight(), ev);
                dragDropDispatched = accepted;
                return accepted;
            }
            case DragEvent.ACTION_DRAG_ENDED:
                setDropHighlight(false);
                /* Android sends ACTION_DRAG_ENDED immediately after ACTION_DROP; keep the Wayland offer alive while staging. */
                if (dragEnteredSent && !dragDropDispatched && winId > 0) {
                    DndBridge.onDragExited(winId);
                }
                dragActive = false;
                dragEnteredSent = false;
                dragDropDispatched = false;
                dragDesc = null;
                return true;
            default:
                return false;
        }
    }

    private boolean handleGenericMotion(int popupId, MotionEvent ev) {
        if (winId <= 0) return false;
        if (isStylusEvent(ev)) return handleStylusGenericMotion(popupId, ev);
        if (!isPointerEvent(ev)) return false;
        int t = (int) ev.getEventTime();
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                if (lastButtonState != 0 && ev.getButtonState() != lastButtonState) {
                    syncMouseButtons(popupId, t, ev.getButtonState(), x, y, false);
                }
                WaylandServer.pointer(winId, popupId, 0, t, x, y, 0);
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                if (popupId == 0 && (pointerLocked || pointerCaptureActive)) return true;
                WaylandServer.pointer(winId, popupId, 4, t, 0f, 0f, 0);
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                int bs = ev.getButtonState();
                if (popupId > 0 && bs != 0) activePopupGesture = popupId;
                syncMouseButtons(popupId, t, bs, x, y, false);
                if (popupId > 0 && bs == 0) endPopupGesture(popupId);
                return true;
            }
            case MotionEvent.ACTION_SCROLL:
                float vs = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15f;
                float hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15f;
                WaylandServer.pointer(winId, popupId, 3, t, vs, hs, 0);
                return true;
            default:
                return false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public boolean dispatchKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        int action = ev.getAction();
        if (kc == KEYCODE_STYLUS_BUTTON_TAIL_CODE || kc == KEYCODE_OPLUS_PENCIL_BTN1) {
            if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) toggleStylusEraser();
            return true;
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            long now = SystemClock.uptimeMillis();
            if (kc == KeyEvent.KEYCODE_BACK
                && ((lastButtonState & MotionEvent.BUTTON_BACK) != 0
                    || (now - lastMouseBackMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS)) {
                return true;
            }
            if (kc == KeyEvent.KEYCODE_FORWARD
                && ((lastButtonState & MotionEvent.BUTTON_FORWARD) != 0
                    || (now - lastMouseFwdMs) < MOUSE_NAV_SYNTH_SUPPRESS_MS)) {
                return true;
            }
        }
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_VOLUME_UP
            || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE
            || kc == KeyEvent.KEYCODE_POWER || kc == KeyEvent.KEYCODE_HOME
            || kc == KeyEvent.KEYCODE_APP_SWITCH) {
            return super.dispatchKeyEvent(ev);
        }
        if (action == KeyEvent.ACTION_MULTIPLE && winId > 0) {
            String chars = ev.getCharacters();
            if (chars != null && !chars.isEmpty() && (imeEnabled || imeManual || imeHwX11 || DesktopLogic.containsNonAscii(chars))) {
                if (imeEnabled) WaylandServer.imeUpdate(winId, 0, 0, chars.getBytes(StandardCharsets.UTF_8), null, 0);
                else sendManualText(chars);
                return true;
            }
        }
        if ((action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) || winId <= 0) {
            return super.dispatchKeyEvent(ev);
        }
        if (action == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0) return true; /* client repeats via repeat_info */

        int scan = ev.getScanCode();
        int evdev = (scan > 0 && scan < 256) ? scan : KEYMAP.get(kc, 0);
        if (evdev == 0) {
            if (action == KeyEvent.ACTION_DOWN) {
                int uni = ev.getUnicodeChar();
                if (uni > 0 && (uni & KeyCharacterMap.COMBINING_ACCENT) == 0 && (imeEnabled || imeManual || imeHwX11 || uni > 0x7f)) {
                    String s = new String(Character.toChars(uni));
                    if (imeEnabled) WaylandServer.imeUpdate(winId, 0, 0, s.getBytes(StandardCharsets.UTF_8), null, 0);
                    else sendManualText(s);
                    return true;
                }
            }
            return super.dispatchKeyEvent(ev);
        }

        int meta = ev.getMetaState();
        int dep = 0;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0) dep |= 1;
        if ((meta & KeyEvent.META_CTRL_ON) != 0)  dep |= 4;
        if ((meta & KeyEvent.META_ALT_ON) != 0)   dep |= 8;
        if ((meta & KeyEvent.META_META_ON) != 0)  dep |= 64;
        int lock = (meta & KeyEvent.META_CAPS_LOCK_ON) != 0 ? 2 : 0;
        int t = (int) (ev.getEventTime() > 0 ? ev.getEventTime() : SystemClock.uptimeMillis());
        WaylandServer.key(winId, t, evdev, action == KeyEvent.ACTION_DOWN ? 1 : 0, dep, lock);
        return true;
    }
}
