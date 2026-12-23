package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.Toast;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Manages zwp_text_input_v3 state, WaylandInputConnection, manual IME toggle button,
 * hardware-keyboard X11 IME binding, and tap-to-reshow heuristics.
 */
final class WaylandImeController {
    private static final long IME_DISABLE_DEBOUNCE_MS = 150L;
    private static final long IME_SHOW_VERIFY_MS = 450L;
    private static final long IME_MANUAL_GRACE_MS = 500L;

    private final class WaylandInputConnection extends BaseInputConnection {
        private final StringBuilder pendCommit = new StringBuilder();
        private String composing = "";
        private int composingCursor = 0;
        private int batchDepth = 0;
        private int pendDelBeforeBytes = 0;
        private int pendDelAfterBytes = 0;
        private boolean dirty = false;
        private boolean sentPreedit = false;

        WaylandInputConnection(View target) { super(target, false); }

        boolean hasComposing() { return !composing.isEmpty() || sentPreedit; }

        void resetLocal() {
            composing = ""; composingCursor = 0;
            pendCommit.setLength(0); pendDelBeforeBytes = 0; pendDelAfterBytes = 0;
            dirty = false; sentPreedit = false; batchDepth = 0;
        }

        private void flushNow() {
            int wid = winId();
            if (!dirty || !imeEnabled || wid <= 0) return;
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
                String base = surrText != null ? surrText : "";
                int len = base.length();
                int s = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), len));
                int e = Math.max(s, Math.min(Math.max(surrCursor, surrAnchor), len));
                surrText = base.substring(0, s) + cs + base.substring(e);
                surrCursor = surrAnchor = s + cs.length();
            }
            WaylandServer.imeUpdate(wid, db, da, cb, pb, pcur);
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
                host.sendSyntheticKey(28, false);
                return true;
            }
            if (s.endsWith("\n") && s.length() > 1) {
                pendCommit.append(s, 0, s.length() - 1);
                dirty = true; flushNow();
                host.sendSyntheticKey(28, false);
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
                for (int i = 0; i < Math.min(beforeLength, 64); i++) host.sendSyntheticKey(14, false);
                for (int i = 0; i < Math.min(afterLength, 64); i++) host.sendSyntheticKey(111, false);
                return true;
            }
            String base = surrText != null ? surrText : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), len));
            int selE = Math.max(selS, Math.min(Math.max(surrCursor, surrAnchor), len));
            int bStart = Math.max(0, selS - Math.max(0, beforeLength));
            if (bStart > 0 && bStart < len && Character.isLowSurrogate(base.charAt(bStart))) bStart--;
            int aEnd = Math.min(len, selE + Math.max(0, afterLength));
            if (aEnd < len && Character.isLowSurrogate(base.charAt(aEnd))) aEnd++;
            pendDelBeforeBytes += utf16RangeByteLen(base, bStart, selS);
            pendDelAfterBytes += utf16RangeByteLen(base, selE, aEnd);
            surrText = base.substring(0, bStart) + base.substring(aEnd);
            surrCursor = surrAnchor = bStart;
            dirty = true;
            maybeFlush();
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            if (!hasSurr) return deleteSurroundingText(beforeLength, afterLength);
            String base = surrText != null ? surrText : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), len));
            int selE = Math.max(selS, Math.min(Math.max(surrCursor, surrAnchor), len));
            int bChars = 0, aChars = 0;
            for (int i = 0; i < beforeLength && selS - bChars > 0; i++) {
                bChars += Character.charCount(Character.codePointBefore(base, selS - bChars));
            }
            for (int i = 0; i < afterLength && selE + aChars < len; i++) {
                aChars += Character.charCount(Character.codePointAt(base, selE + aChars));
            }
            return deleteSurroundingText(bChars, aChars);
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) {
            if (!hasSurr || n <= 0) return "";
            String base = surrText != null ? surrText : "";
            int selS = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), base.length()));
            return base.substring(Math.max(0, selS - n), selS);
        }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) {
            if (!hasSurr || n <= 0) return "";
            String base = surrText != null ? surrText : "";
            int len = base.length();
            int selE = Math.max(0, Math.min(Math.max(surrCursor, surrAnchor), len));
            return base.substring(selE, Math.min(len, selE + n));
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            if (!hasSurr || surrCursor == surrAnchor) return null;
            String base = surrText != null ? surrText : "";
            int len = base.length();
            int s = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), len));
            int e = Math.max(s, Math.min(Math.max(surrCursor, surrAnchor), len));
            return s < e ? base.substring(s, e) : null;
        }

        @Override
        public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
            if (Build.VERSION.SDK_INT < 31 || !hasSurr) return null;
            String base = surrText != null ? surrText : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(surrCursor, surrAnchor), len));
            int selE = Math.max(selS, Math.min(Math.max(surrCursor, surrAnchor), len));
            int start = Math.max(0, selS - Math.max(0, beforeLength));
            int end = Math.min(len, selE + Math.max(0, afterLength));
            return new SurroundingText(base.substring(start, end), selS - start, selE - start, start);
        }

        @Override
        public boolean performEditorAction(int editorAction) {
            batchDepth = 0;
            flushNow();
            host.sendSyntheticKey(28, false);
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            Activity a = host.getHostActivity();
            return event != null && ((a != null && a.dispatchKeyEvent(event)) || super.sendKeyEvent(event));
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

    private final WaylandImeHost host;
    private ImageButton kbdBtn;
    private WaylandInputConnection activeIc;
    private boolean imeEnabled = false;
    private boolean imeManual = false;
    private boolean imeHwX11 = false;
    private boolean imeSuppressAuto = false;
    private boolean manualNonAsciiWarned = false;
    private boolean imeWantShow = false;
    private boolean imeWasVisible = false;
    private boolean imeInputDirty = false;
    private boolean imeDisablePending = false;
    private boolean cachedExternalAlphaKeyboard = false;
    private boolean cachedSuppressConfigHwKbd = false;
    private boolean externalKeyboardCacheInitialized = false;
    private boolean lastHwKbdActive = false;
    private boolean lastSuppressBind = false;
    private boolean pendingUnsuppressFlush = false;
    private boolean inputListenerRegistered = false;
    private boolean imeManualOverride = false;
    private long imeLastManualShowMs = 0L;
    private int imeHint = 0;
    private int imePurpose = 0;
    private boolean hasImeCursor = false;
    private int imeCurX, imeCurY, imeCurW, imeCurH;
    private int imeSeq = 0, imeReshowToken = 0;
    private boolean hasSurr = false;
    private String surrText = "";
    private int surrCursor = 0;
    private int surrAnchor = 0;
    private int kbdDragSlopSq = 1200;
    private long longPressTimeoutMs = 400L;
    private float kbdDownRawX, kbdDownRawY, kbdStartTx, kbdStartTy;
    private boolean kbdDragging;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable imeDisableTask = this::commitImeDisable;
    private final Runnable imeShowVerifyTask = this::verifyImeShown;
    private final InputManager.InputDeviceListener inputDeviceListener =
        new InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int deviceId) { onInputDevicesChanged(); }
            @Override public void onInputDeviceRemoved(int deviceId) { onInputDevicesChanged(); }
            @Override public void onInputDeviceChanged(int deviceId) { onInputDevicesChanged(); }
        };

    WaylandImeController(WaylandImeHost host) {
        this.host = host;
    }

    private int winId() {
        return host.getImeWinId();
    }

    private View targetView() {
        return host.getImeTargetView();
    }

    private View rootView() {
        return host.getImeRootView();
    }

    private boolean isHostAlive() {
        Activity a = host.getHostActivity();
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    private boolean hasWindowFocus() {
        Activity a = host.getHostActivity();
        return a != null && a.hasWindowFocus();
    }

    private Configuration hostConfig() {
        Activity a = host.getHostActivity();
        return a != null ? a.getResources().getConfiguration() : null;
    }

    private int dp(int v) {
        Activity a = host.getHostActivity();
        float d = a != null ? a.getResources().getDisplayMetrics().density : 1f;
        return Math.max(1, Math.round(v * d));
    }

    void initViewConfiguration(int kbdDragSlopSq, long longPressTimeoutMs) {
        this.kbdDragSlopSq = kbdDragSlopSq;
        this.longPressTimeoutMs = longPressTimeoutMs;
        refreshExternalKeyboardCache();
        boolean hwKbd = isHardKeyboardActive(hostConfig());
        lastHwKbdActive = hwKbd;
        lastSuppressBind = isEditorBindingSuppressed(hwKbd);
    }

    int getImeSeq() { return imeSeq; }

    boolean isTextEditor() {
        if (isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) return false;
        return imeEnabled || imeManual || imeHwX11;
    }

    boolean isWaylandImeEnabled() {
        return imeEnabled;
    }

    InputConnection createInputConnection(View target, EditorInfo outAttrs) {
        if (isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) return null;
        if (!imeEnabled && !imeManual && !imeHwX11) return null;
        if (!imeEnabled) {
            /* Manual/hardware fallback (e.g. Xwayland): enable CJK composing when an X11 bridge socket is available. */
            boolean x11 = isX11Window() && !candidateX11Sockets().isEmpty();
            outAttrs.inputType = x11
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                : InputType.TYPE_NULL;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                | (x11 ? 0 : EditorInfo.IME_FLAG_FORCE_ASCII);
            activeIc = new WaylandInputConnection(target);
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
        activeIc = new WaylandInputConnection(target);
        return activeIc;
    }

    void commitKeyChars(String s) {
        int wid = winId();
        if (wid <= 0) return;
        if (imeEnabled) WaylandServer.imeUpdate(wid, 0, 0, s.getBytes(StandardCharsets.UTF_8), null, 0);
        else sendManualText(s);
    }

    void attachManualImeButton(FrameLayout root) {
        if (root == null || host.getHostActivity() == null) return;
        kbdBtn = buildManualImeButton();
        int sz = dp(44);
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(sz, sz, Gravity.BOTTOM | Gravity.END);
        klp.setMargins(dp(12), dp(12), dp(12), dp(72));
        root.addView(kbdBtn, klp);
    }

    void onImeInsetsChanged(boolean imeVis) {
        View target = targetView();
        if (imeVis && target != null) target.removeCallbacks(imeShowVerifyTask);
        if (imeWasVisible && !imeVis) {
            imeWantShow = false;
            boolean wasManualOverride = imeManualOverride;
            imeManualOverride = false;
            boolean needRestart = false;
            boolean clearedManual = false;
            if (imeManual && !imeEnabled) {
                imeManual = false;
                clearedManual = true;
                if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                needRestart = true;
            }
            Configuration cfg = hostConfig();
            boolean suppressBind = isEditorBindingSuppressed(isHardKeyboardActive(cfg));
            if (suppressBind && (wasManualOverride || activeIc != null)) {
                if (imeEnabled) imeInputDirty = true;
                needRestart = true;
                lastSuppressBind = true;
                pendingUnsuppressFlush = false;
            }
            if (needRestart) {
                InputMethodManager imm = getImm();
                if (imm != null && target != null) imm.restartInput(target);
            }
            if (clearedManual) {
                syncHwX11Ime(cfg);
            }
        }
        imeWasVisible = imeVis;
    }

    void onConfigurationChanged(Configuration newConfig) {
        refreshExternalKeyboardCache();
        syncHardwareKeyboardPolicy(newConfig);
    }

    void onWindowFocusGainedPost() {
        Configuration cfg = hostConfig();
        syncHardwareKeyboardPolicy(cfg);
        if ((imeEnabled || imeManual) && imeWantShow
                && (!isHardKeyboardActive(cfg) || imeManualOverride)) {
            showIme(imeManualOverride);
        }
    }

    void onResume() {
        registerInputDeviceListener();
        refreshExternalKeyboardCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    void syncHardwareKeyboardPolicy() {
        refreshExternalKeyboardCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    void syncHardwareKeyboardPolicy(Configuration cfg) {
        boolean hwKbd = isHardKeyboardActive(cfg);
        if (!lastHwKbdActive && hwKbd) {
            imeManualOverride = false;
            if (imeWantShow || imeWasVisible) {
                imeWantShow = false;
                hideIme();
            }
        }
        lastHwKbdActive = hwKbd;

        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        boolean newlySuppressed = !lastSuppressBind && suppressBind;
        boolean newlyUnsuppressed = lastSuppressBind && !suppressBind;
        lastSuppressBind = suppressBind;

        View target = targetView();
        if (suppressBind) {
            pendingUnsuppressFlush = false;
            if (imeManual) {
                imeManual = false;
                imeWantShow = false;
            }
            if (newlySuppressed || activeIc != null) {
                imeWantShow = false;
                hideIme();
                if (imeEnabled) imeInputDirty = true;
                if (target != null && target.getWindowToken() != null) {
                    InputMethodManager imm = getImm();
                    if (imm != null) {
                        /* Do not call activeIc.resetLocal() so closeConnection() flushes/clears preedit. */
                        imm.restartInput(target);
                    }
                }
            }
        } else {
            if (newlyUnsuppressed) pendingUnsuppressFlush = true;
            if (!imeEnabled || (!imeInputDirty && activeIc != null)) {
                pendingUnsuppressFlush = false;
            } else if (!imeSuppressAuto && (hwKbd || pendingUnsuppressFlush)
                    && target != null && target.getWindowToken() != null && hasWindowFocus()) {
                if (!target.hasFocus()) target.requestFocus();
                imeInputDirty = false;
                pendingUnsuppressFlush = false;
                InputMethodManager imm = getImm();
                if (imm != null) imm.restartInput(target);
            }
        }

        syncHwX11Ime(cfg);
        syncManualImeButton(cfg);
    }

    void onPause() {
        unregisterInputDeviceListener();
        imeReshowToken++;
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        boolean wasManualOverride = imeManualOverride;
        imeManualOverride = false;
        if (imeManual) {
            setManualIme(false);
        } else if (wasManualOverride && isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) {
            imeWantShow = false;
            hideIme();
            InputMethodManager imm = getImm();
            if (imm != null && target != null) imm.restartInput(target);
            if (imeEnabled) imeInputDirty = true;
            lastSuppressBind = true;
            pendingUnsuppressFlush = false;
            syncManualImeButton();
        }
    }

    void onDestroy() {
        unregisterInputDeviceListener();
        imeReshowToken++;
        cancelPendingImeDisable();
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        imeManualOverride = false;
    }

    void onActiveWindowChanged(int newWinId, int cachedState, int cachedHint,
                               int cachedPurpose, boolean cachedSuppressAuto) {
        cancelPendingImeDisable();
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        imeReshowToken++;

        boolean hadIc = activeIc != null;
        boolean wasActive = imeWasVisible || imeWantShow;
        if (activeIc != null) activeIc.resetLocal();
        imeEnabled = false;
        imeManual = false;
        imeManualOverride = false;
        imeHwX11 = false;
        imeSuppressAuto = false;
        imeWantShow = false;
        imeInputDirty = false;
        pendingUnsuppressFlush = false;
        imeHint = 0;
        imePurpose = 0;
        hasImeCursor = false;
        imeCurX = imeCurY = imeCurW = imeCurH = 0;
        hasSurr = false;
        surrText = "";
        surrCursor = surrAnchor = 0;
        imeSeq++;

        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        lastHwKbdActive = hwKbd;
        lastSuppressBind = suppressBind;

        if (newWinId > 0 && cachedState != 0) {
            boolean willAutoShow = DesktopLogic.shouldAutoShowSoftIme(
                WaylandServer.isWindowAutoImeDisabled(newWinId), cachedSuppressAuto, hwKbd, suppressBind);
            if (!willAutoShow && wasActive) hideIme();
            onImeState(cachedState, cachedHint, cachedPurpose, cachedSuppressAuto);
        } else {
            if (wasActive) hideIme();
            if (hadIc && target != null) {
                InputMethodManager imm = getImm();
                if (imm != null) imm.restartInput(target);
            }
            syncHwX11Ime(cfg);
            syncManualImeButton(cfg);
        }
    }

    private boolean isAutoImeDisabled() {
        int wid = winId();
        return wid > 0 && WaylandServer.isWindowAutoImeDisabled(wid);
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
        Activity a = host.getHostActivity();
        return a != null ? (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE) : null;
    }

    private boolean showIme(boolean userInitiated) {
        View target = targetView();
        if (target == null || (!imeEnabled && !imeManual) || !isHostAlive()) return false;
        boolean hwKbd = isHardKeyboardActive(hostConfig());
        if (!userInitiated && hwKbd) return false;
        if (isEditorBindingSuppressed(hwKbd)) return false;
        if (!target.hasFocus()) target.requestFocus();
        InputMethodManager imm = getImm();
        if (imm != null && (imeInputDirty || activeIc == null)) {
            imeInputDirty = false;
            imm.restartInput(target);
        }
        boolean ok = imm != null && imm.showSoftInput(target, 0);
        if (!ok && Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController wic = target.getWindowInsetsController();
            if (wic != null) {
                wic.show(WindowInsets.Type.ime());
                ok = true;
            }
        }
        if (ok && Build.VERSION.SDK_INT >= 30) {
            target.removeCallbacks(imeShowVerifyTask);
            target.postDelayed(imeShowVerifyTask, IME_SHOW_VERIFY_MS);
        }
        return ok;
    }

    private void verifyImeShown() {
        View root = rootView();
        if (Build.VERSION.SDK_INT < 30 || root == null || !isHostAlive()) return;
        WindowInsets rw = root.getRootWindowInsets();
        boolean vis = rw != null && rw.isVisible(WindowInsets.Type.ime());
        imeWasVisible = vis;
        if (!vis && imeWantShow) {
            imeWantShow = false;
            boolean keepCandidateSession = imeManualOverride && isHardKeyboardActive(hostConfig());
            if (!keepCandidateSession) {
                imeManualOverride = false;
                if (imeManual && !imeEnabled) {
                    imeManual = false;
                    if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                    InputMethodManager imm = getImm();
                    View target = targetView();
                    if (imm != null && target != null) imm.restartInput(target);
                }
            }
            syncManualImeButton();
        }
    }

    private void hideIme() {
        View target = targetView();
        if (target == null) return;
        target.removeCallbacks(imeShowVerifyTask);
        InputMethodManager imm = getImm();
        if (imm != null && target.getWindowToken() != null) {
            imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
        }
    }

    private ImageButton buildManualImeButton() {
        ImageButton btn = new ImageButton(host.getHostActivity());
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
        btn.setOnClickListener(v -> toggleManualIme());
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

    void updateKbdButtonImeMargin(int liftPx) {
        View root = rootView();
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

    void clampKbdButton(boolean snapEdge) {
        View root = rootView();
        if (root == null || kbdBtn == null || kbdBtn.getVisibility() != View.VISIBLE) return;
        int bw = kbdBtn.getWidth(), bh = kbdBtn.getHeight();
        int rw = root.getWidth(), rh = root.getHeight();
        if (bw <= 0 || bh <= 0 || rw <= 0 || rh <= 0) return;
        int m = dp(12);
        int leftBound = Math.max(root.getPaddingLeft() + m, host.getImeGestureInsetLeft() + dp(4));
        int rightBound = rw - Math.max(root.getPaddingRight() + m, host.getImeGestureInsetRight() + dp(4));
        int padBottom = Math.max(root.getPaddingBottom(), host.getImeOverlayBottomInset());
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
        int l = Math.round(kbdBtn.getLeft() + tx);
        int t = Math.round(kbdBtn.getTop() + ty);
        host.setImeButtonExclusionRect(new Rect(l, t, l + bw, t + bh));
    }

    private InputManager getInputManager() {
        Activity a = host.getHostActivity();
        return a != null ? (InputManager) a.getSystemService(Context.INPUT_SERVICE) : null;
    }

    private void registerInputDeviceListener() {
        if (inputListenerRegistered) return;
        InputManager im = getInputManager();
        if (im == null) return;
        try {
            im.registerInputDeviceListener(inputDeviceListener, mainHandler);
            inputListenerRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterInputDeviceListener() {
        if (!inputListenerRegistered) return;
        inputListenerRegistered = false;
        InputManager im = getInputManager();
        if (im == null) return;
        try {
            im.unregisterInputDeviceListener(inputDeviceListener);
        } catch (Throwable ignored) {}
    }

    private void onInputDevicesChanged() {
        if (!inputListenerRegistered || !isHostAlive()) return;
        refreshExternalKeyboardCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    private void refreshExternalKeyboardCache() {
        externalKeyboardCacheInitialized = true;
        boolean foundExternal = false;
        boolean foundAnyNonGamepadAlpha = false;
        boolean foundGamepadAlpha = false;
        try {
            InputManager im = getInputManager();
            int[] ids = im != null ? im.getInputDeviceIds() : InputDevice.getDeviceIds();
            if (ids != null) {
                for (int id : ids) {
                    InputDevice dev = im != null ? im.getInputDevice(id) : InputDevice.getDevice(id);
                    if (dev == null || dev.isVirtual()) continue;
                    if (Build.VERSION.SDK_INT >= 27 && !dev.isEnabled()) continue;
                    int sources = dev.getSources();
                    boolean isGamepad = GamepadLogic.isGamepadSource(sources);
                    if (dev.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC) continue;
                    if (isGamepad) {
                        foundGamepadAlpha = true;
                        continue;
                    }
                    if ((sources & InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) continue;
                    boolean[] keys = dev.hasKeys(
                        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER);
                    if (keys != null && keys.length == 4 && keys[0] && keys[1] && keys[2] && keys[3]) {
                        foundAnyNonGamepadAlpha = true;
                        if (Build.VERSION.SDK_INT < 29 || dev.isExternal()) {
                            foundExternal = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        cachedExternalAlphaKeyboard = foundExternal;
        cachedSuppressConfigHwKbd = foundGamepadAlpha && !foundAnyNonGamepadAlpha;
    }

    private boolean isHardKeyboardActive(Configuration cfg) {
        if (!externalKeyboardCacheInitialized) refreshExternalKeyboardCache();
        boolean configHasHwKbd = !cachedSuppressConfigHwKbd
            && cfg != null
            && cfg.keyboard != Configuration.KEYBOARD_NOKEYS
            && cfg.keyboard != Configuration.KEYBOARD_UNDEFINED;
        boolean configHwKbdVisible = cfg != null
            && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
        return DesktopLogic.isHardwareKeyboardActive(
            configHasHwKbd, configHwKbdVisible, cachedExternalAlphaKeyboard);
    }

    private boolean isEditorBindingSuppressed(boolean hwKbd) {
        return DesktopLogic.shouldSuppressAndroidImeBinding(
            host.isExternalDisplayHost(), hwKbd, host.getExternalHwKbdMode(), imeManualOverride);
    }

    private boolean isX11Window() {
        int wid = winId();
        return wid > 0 && WaylandServer.isX11Window(wid);
    }

    void syncHwX11Ime(Configuration cfg) {
        int wid = winId();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        boolean isX11 = isX11Window();
        boolean hasX11Sock = isX11 && !candidateX11Sockets().isEmpty();
        boolean want = !suppressBind && !(imeManual && imeManualOverride)
            && DesktopLogic.shouldBindHwX11Ime(
                wid > 0, hwKbd, imeEnabled,
                wid > 0 && WaylandServer.hasTextInput(wid), isX11, hasX11Sock);
        boolean changed = want != imeHwX11;
        imeHwX11 = want;
        if (want && imeManual) {
            imeManual = false;
            imeWantShow = false;
        }
        if (changed && !want && !imeEnabled && !imeManual && activeIc != null) {
            activeIc.resetLocal();
        }
        View target = targetView();
        if (target != null && target.getWindowToken() != null
                && (changed || (want && activeIc == null && hasWindowFocus()))) {
            if (want && !target.hasFocus()) target.requestFocus();
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(target);
        }
    }

    void syncManualImeButton() {
        syncManualImeButton(hostConfig());
    }

    void syncManualImeButton(Configuration cfg) {
        int wid = winId();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean autoDisabled = isAutoImeDisabled();
        boolean show = wid > 0 && !hwKbd
            && (autoDisabled || (!imeEnabled && (imeManual || !WaylandServer.hasTextInput(wid))));
        boolean active = wid > 0 && (imeEnabled ? (imeWasVisible || imeWantShow || imeManualOverride) : imeManual);
        host.onImeButtonStateChanged(show, active, imeEnabled, autoDisabled);
        if (kbdBtn == null) return;
        kbdBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            host.setImeButtonExclusionRect(null);
            return;
        }
        GradientDrawable bg = (GradientDrawable) kbdBtn.getBackground();
        bg.setColor(active ? 0xE62563EB : (autoDisabled ? 0xCC1C1F26 : 0x991C1F26));
        bg.setStroke(dp(1), active ? 0x99FFFFFF : (autoDisabled ? 0x80FFFFFF : 0x4DFFFFFF));
        kbdBtn.setAlpha(active ? 0.96f : (autoDisabled ? 0.86f : 0.72f));
        kbdBtn.setContentDescription(I18n.t(active ? S.wayland_ime_hide : S.wayland_ime_show));
        View root = rootView();
        if (root != null) root.post(() -> clampKbdButton(false));
    }

    void toggleManualIme() {
        if (host.getImeWinId() <= 0 || !isHostAlive()) return;
        if (imeEnabled) {
            if (imeWasVisible || imeWantShow || imeManualOverride) {
                imeManualOverride = false;
                imeWantShow = false;
                hideIme();
                if (isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) {
                    View target = targetView();
                    InputMethodManager imm = getImm();
                    if (imm != null && target != null) {
                        /* Do not call activeIc.resetLocal() so closeConnection() flushes/clears preedit. */
                        imm.restartInput(target);
                    }
                    imeInputDirty = true;
                    lastSuppressBind = true;
                    pendingUnsuppressFlush = false;
                }
            } else {
                imeManualOverride = true;
                imeLastManualShowMs = SystemClock.uptimeMillis();
                imeWantShow = true;
                imeInputDirty = true;
                lastSuppressBind = false;
                if (!showIme(true)) {
                    imeWantShow = false;
                    if (!isHardKeyboardActive(hostConfig())) {
                        imeManualOverride = false;
                    }
                }
            }
            syncManualImeButton();
        } else {
            if (imeManual) {
                imeManualOverride = false;
                setManualIme(false);
            } else {
                imeManualOverride = true;
                setManualIme(true);
            }
        }
    }

    private void setManualIme(boolean on) {
        if (on && (imeEnabled || !isHostAlive() || winId() <= 0)) return;
        if (imeManual == on) {
            if (on) showIme(true);
            return;
        }
        imeManual = on;
        imeWantShow = on;
        if (!on) imeManualOverride = false;
        if (on) imeLastManualShowMs = SystemClock.uptimeMillis();
        if (activeIc != null) activeIc.resetLocal();
        imeInputDirty = false;
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        lastSuppressBind = isEditorBindingSuppressed(hwKbd);
        if (lastSuppressBind) pendingUnsuppressFlush = false;
        View target = targetView();
        if (target != null) {
            target.removeCallbacks(imeShowVerifyTask);
            if (on && !target.hasFocus()) target.requestFocus();
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(target);
        }
        if (on) {
            if (!showIme(true)) {
                if (imeManualOverride && hwKbd) {
                    imeWantShow = false;
                } else {
                    imeManual = false;
                    imeWantShow = false;
                    imeManualOverride = false;
                    lastSuppressBind = isEditorBindingSuppressed(hwKbd);
                }
            }
        } else {
            hideIme();
            syncHwX11Ime(cfg);
        }
        syncManualImeButton(cfg);
    }

    private List<String> candidateX11Sockets() {
        int wid = winId();
        String instId = wid > 0 ? WaylandServer.resolveInstanceIdForWindow(wid) : "";
        return LinuxService.xwaylandSocketPathsForInstance(instId);
    }

    void sendManualText(String s) {
        if (winId() <= 0 || s == null || s.isEmpty()) return;
        boolean hasNonAscii = DesktopLogic.containsNonAscii(s);
        if ((hasNonAscii || X11ImeBridge.isBusy()) && isX11Window()) {
            List<String> socks = candidateX11Sockets();
            if (!socks.isEmpty()) {
                Activity a = host.getHostActivity();
                if (a != null) {
                    X11ImeBridge.submit(socks, s, () -> a.runOnUiThread(() -> {
                        if (isHostAlive()) sendAsciiManualText(s);
                    }));
                    return;
                }
            }
        }
        sendAsciiManualText(s);
    }

    private void sendAsciiManualText(String s) {
        if (winId() <= 0 || s == null || s.isEmpty()) return;
        boolean skippedNonAscii = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
            int code = DesktopLogic.asciiToEvdev(ch);
            if (code != 0) {
                host.sendSyntheticKey(code & 0xFF, (code & 0x100) != 0);
            } else if (ch >= 0x20) {
                skippedNonAscii = true;
            }
        }
        if (skippedNonAscii && !manualNonAsciiWarned) {
            manualNonAsciiWarned = true;
            Activity a = host.getHostActivity();
            if (a != null) Toast.makeText(a, I18n.t(S.wayland_ime_non_ascii_hint), Toast.LENGTH_SHORT).show();
        }
    }

    private void cancelPendingImeDisable() {
        imeDisablePending = false;
        View target = targetView();
        if (target != null) target.removeCallbacks(imeDisableTask);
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
            if (hasWindowFocus()) showIme(imeManualOverride);
            syncManualImeButton();
            return;
        }
        imeEnabled = false;
        imeManual = false;
        imeManualOverride = false;
        imeSuppressAuto = false;
        imeWantShow = false;
        imeInputDirty = false;
        pendingUnsuppressFlush = false;
        hasImeCursor = false;
        hasSurr = false; surrText = ""; surrCursor = surrAnchor = 0;
        if (activeIc != null) activeIc.resetLocal();
        if (wasActive) hideIme();
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        lastHwKbdActive = hwKbd;
        lastSuppressBind = isEditorBindingSuppressed(hwKbd);
        View target = targetView();
        if (hadIc && target != null) {
            InputMethodManager imm = getImm();
            if (imm != null) imm.restartInput(target);
        }
        syncHwX11Ime(cfg);
        syncManualImeButton(cfg);
    }

    void onImeState(int state, int hint, int purpose, boolean suppressAuto) {
        View target = targetView();
        if (state == 0) {
            if (!imeEnabled) {
                cancelPendingImeDisable();
                return;
            }
            imeDisablePending = true;
            if (target != null) {
                target.removeCallbacks(imeDisableTask);
                target.postDelayed(imeDisableTask, IME_DISABLE_DEBOUNCE_MS);
            } else {
                commitImeDisable();
            }
            return;
        }
        boolean fromDebounce = imeDisablePending;
        cancelPendingImeDisable();
        boolean wasEnabled = imeEnabled;
        boolean wasManual = imeManual;
        boolean wasHwX11 = imeHwX11;
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        if (!(wasEnabled || wasManual)) {
            imeManualOverride = false;
        }
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        lastHwKbdActive = hwKbd;
        lastSuppressBind = suppressBind;
        if (suppressBind) pendingUnsuppressFlush = false;
        boolean restart = !wasEnabled || wasManual || wasHwX11 || fromDebounce || state == 2 || imeHint != hint || imePurpose != purpose;
        boolean autoShow = DesktopLogic.shouldAutoShowSoftIme(
            isAutoImeDisabled(), suppressAuto, hwKbd, suppressBind);
        imeSeq++;
        imeEnabled = true;
        imeManual = false;
        imeHwX11 = false;
        imeSuppressAuto = suppressAuto;
        if (autoShow) {
            imeWantShow = true;
        } else if ((suppressAuto || suppressBind) && (imeWasVisible || imeWantShow)) {
            imeWantShow = false;
            hideIme();
        }
        if (!fromDebounce && !wasEnabled) hasImeCursor = false;
        imeHint = hint;
        imePurpose = purpose;
        hasSurr = false; surrText = ""; surrCursor = surrAnchor = 0;
        if (suppressBind) {
            imeInputDirty = true;
            if (activeIc != null) {
                if (target != null) {
                    InputMethodManager imm = getImm();
                    if (imm != null) imm.restartInput(target);
                    else activeIc.resetLocal();
                } else {
                    activeIc.resetLocal();
                }
            }
        } else {
            if (activeIc != null) activeIc.resetLocal();
            if (restart) {
                if (target != null && (autoShow || imeWasVisible || imeWantShow || (hwKbd && !suppressAuto))) {
                    imeInputDirty = false;
                    pendingUnsuppressFlush = false;
                    InputMethodManager imm = getImm();
                    if (imm != null) imm.restartInput(target);
                } else {
                    imeInputDirty = true;
                }
            }
        }
        syncManualImeButton(cfg);
        if (hasWindowFocus()) {
            if (autoShow) {
                showIme(false);
            } else if (imeWantShow && imeManualOverride && !suppressBind) {
                showIme(true);
            }
        }
    }

    void onImeSurrounding(byte[] utf8, int cursorByte, int anchorByte, int cause) {
        hasSurr = true;
        if (utf8 != null && utf8.length > 0) {
            surrText = new String(utf8, StandardCharsets.UTF_8);
            surrCursor = utf8ByteToUtf16(utf8, cursorByte);
            surrAnchor = utf8ByteToUtf16(utf8, anchorByte);
        } else {
            surrText = "";
            surrCursor = surrAnchor = 0;
        }
        View target = targetView();
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        if (imeSuppressAuto && imeEnabled) {
            imeSuppressAuto = false;
            boolean autoShow = DesktopLogic.shouldAutoShowSoftIme(
                isAutoImeDisabled(), false, hwKbd, suppressBind);
            if (autoShow && hasWindowFocus() && !imeWantShow) {
                imeWantShow = true;
                showIme(false);
                syncManualImeButton(cfg);
            } else if (hwKbd && !suppressBind && imeInputDirty && target != null) {
                imeInputDirty = false;
                pendingUnsuppressFlush = false;
                InputMethodManager imm = getImm();
                if (imm != null) imm.restartInput(target);
            }
        }
        if (cause == 1 && imeEnabled && target != null) {
            imeSeq++;
            if (suppressBind) return;
            InputMethodManager imm = getImm();
            if (imm == null) return;
            if (activeIc != null && activeIc.hasComposing()) {
                activeIc.resetLocal();
                imm.restartInput(target);
            } else {
                imm.updateSelection(target, surrCursor, surrAnchor, -1, -1);
            }
        }
    }

    void onImeCursor(int x, int y, int w, int h) {
        hasImeCursor = true;
        imeCurX = x; imeCurY = y; imeCurW = w; imeCurH = h;
    }

    void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                boolean tapMoved, boolean tapWasPopupOpen, int tapDownImeSeq,
                                MotionEvent ev) {
        if (ev == null) return;
        maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
            tapMoved, tapWasPopupOpen, tapDownImeSeq, ev.getEventTime());
    }

    void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                boolean tapMoved, boolean tapWasPopupOpen, int tapDownImeSeq,
                                long tapUpTime) {
        View target = targetView();
        if (popupId != 0 || tapMoved || tapWasPopupOpen || target == null
            || (tapUpTime - tapDownTime) >= longPressTimeoutMs
            || isHardKeyboardActive(hostConfig())) {
            return;
        }
        boolean autoDisabled = isAutoImeDisabled();
        if (!autoDisabled && imeEnabled && !imeDisablePending && !imeSuppressAuto
            && (imePurpose == 13 || (!hasSurr && !hasImeCursor))) {
            imeWantShow = true;
            if (!showIme(false)) imeWantShow = false;
            syncManualImeButton();
            return;
        }
        if (!autoDisabled && (!imeEnabled || imeSuppressAuto)) return;
        /* Wait briefly so GUI taps that blur/open popups do not reopen a dismissed IME,
         * and taps on an unfocused text box can receive enable + cursor_rectangle first. */
        final float tx = tapDownX, ty = tapDownY;
        final int seq = tapDownImeSeq, tok = ++imeReshowToken;
        target.postDelayed(() -> {
            if (tok != imeReshowToken || !imeEnabled || imeDisablePending || imeSuppressAuto
                || !hasWindowFocus() || host.hasOpenPopups()
                || isHardKeyboardActive(hostConfig())) return;
            float d = host.getImeCursorDensity();
            boolean near = hasImeCursor
                && DesktopLogic.isTapNearImeCursor(tx, ty, imeCurX, imeCurY, imeCurW, imeCurH, d);
            if (autoDisabled) {
                if (near) {
                    imeWantShow = true;
                    if (!showIme(false)) imeWantShow = false;
                    syncManualImeButton();
                }
            } else if (imeSeq != seq || near) {
                imeWantShow = true;
                if (!showIme(false)) imeWantShow = false;
                syncManualImeButton();
            }
        }, 100L);
    }
}
