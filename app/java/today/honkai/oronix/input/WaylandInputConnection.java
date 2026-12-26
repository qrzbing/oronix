package today.honkai.oronix.input;

import android.app.Activity;
import android.os.Build;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import android.widget.Toast;
import java.nio.charset.StandardCharsets;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Standalone InputConnection for Wayland zwp_text_input_v3 and X11/ASCII manual fallback.
 * Owns preedit/composing batching, surrounding-text UTF-8/UTF-16 byte-offset bookkeeping,
 * EditorInfo configuration, and X11/ASCII manual text routing.
 */
final class WaylandInputConnection extends BaseInputConnection {
    interface Host {
        Activity getHostActivity();
        int getWinId();
        boolean isHostAlive();
        boolean isWaylandImeEnabled();
        int getActiveVirtualModMask();
        void sendSyntheticKey(int evdev, boolean shift);
        void sendPlainKey(int evdev, boolean shift);
        void sendPlainKeyDirect(int evdev, boolean shift);
        void sendPlainKeys(int evdev, int count);
        void sendManualText(String text);
        void scheduleDeferredRestartInput(WaylandInputConnection conn);
        boolean onRequestCursorUpdates(WaylandInputConnection conn, int cursorUpdateMode);
        void onConnectionClosed(WaylandInputConnection conn);
        default void onInputConnectionActivity() {}
    }

    /** Tracks client-reported zwp_text_input_v3 surrounding text and UTF-16 selection offsets. */
    static final class SurroundingState {
        private boolean hasSurr = false;
        private String text = "";
        private int cursor = 0;
        private int anchor = 0;

        boolean hasSurrounding() { return hasSurr; }
        int length() { return hasSurr && text != null ? text.length() : 0; }
        int getCursor() { return cursor; }
        int getAnchor() { return anchor; }

        void clear() {
            hasSurr = false;
            text = "";
            cursor = 0;
            anchor = 0;
        }

        void updateFromUtf8(byte[] utf8, int cursorByte, int anchorByte) {
            hasSurr = true;
            if (utf8 != null && utf8.length > 0) {
                text = new String(utf8, StandardCharsets.UTF_8);
                cursor = utf8ByteToUtf16(utf8, cursorByte);
                anchor = utf8ByteToUtf16(utf8, anchorByte);
            } else {
                text = "";
                cursor = anchor = 0;
            }
        }

        void populateInitialSelection(EditorInfo outAttrs) {
            if (hasSurr) {
                outAttrs.initialSelStart = Math.min(cursor, anchor);
                outAttrs.initialSelEnd = Math.max(cursor, anchor);
            }
        }

        void applyCommittedText(String cs) {
            if (cs == null || !hasSurr) return;
            String base = text != null ? text : "";
            int len = base.length();
            int s = Math.max(0, Math.min(Math.min(cursor, anchor), len));
            int e = Math.max(s, Math.min(Math.max(cursor, anchor), len));
            text = base.substring(0, s) + cs + base.substring(e);
            cursor = anchor = s + cs.length();
        }

        int[] applyDelete(int beforeLength, int afterLength) {
            String base = text != null ? text : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(cursor, anchor), len));
            int selE = Math.max(selS, Math.min(Math.max(cursor, anchor), len));
            int bStart = Math.max(0, selS - Math.max(0, beforeLength));
            if (bStart > 0 && bStart < len && Character.isLowSurrogate(base.charAt(bStart))) bStart--;
            int aEnd = Math.min(len, selE + Math.max(0, afterLength));
            if (aEnd < len && Character.isLowSurrogate(base.charAt(aEnd))) aEnd++;
            int delBeforeBytes = utf16RangeByteLen(base, bStart, selS);
            int delAfterBytes = utf16RangeByteLen(base, selE, aEnd);
            text = base.substring(0, bStart) + base.substring(aEnd);
            cursor = anchor = bStart;
            return new int[]{ delBeforeBytes, delAfterBytes };
        }

        int[] codePointsToCharLengths(int beforeLength, int afterLength) {
            String base = text != null ? text : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(cursor, anchor), len));
            int selE = Math.max(selS, Math.min(Math.max(cursor, anchor), len));
            int bChars = 0, aChars = 0;
            for (int i = 0; i < beforeLength && selS - bChars > 0; i++) {
                bChars += Character.charCount(Character.codePointBefore(base, selS - bChars));
            }
            for (int i = 0; i < afterLength && selE + aChars < len; i++) {
                aChars += Character.charCount(Character.codePointAt(base, selE + aChars));
            }
            return new int[]{ bChars, aChars };
        }

        CharSequence textBeforeCursor(int n) {
            if (!hasSurr || n <= 0) return "";
            String base = text != null ? text : "";
            int selS = Math.max(0, Math.min(Math.min(cursor, anchor), base.length()));
            return base.substring(Math.max(0, selS - n), selS);
        }

        CharSequence textAfterCursor(int n) {
            if (!hasSurr || n <= 0) return "";
            String base = text != null ? text : "";
            int len = base.length();
            int selE = Math.max(0, Math.min(Math.max(cursor, anchor), len));
            return base.substring(selE, Math.min(len, selE + n));
        }

        CharSequence selectedText() {
            if (!hasSurr || cursor == anchor) return null;
            String base = text != null ? text : "";
            int len = base.length();
            int s = Math.max(0, Math.min(Math.min(cursor, anchor), len));
            int e = Math.max(s, Math.min(Math.max(cursor, anchor), len));
            return s < e ? base.substring(s, e) : null;
        }

        SurroundingText toSurroundingText(int beforeLength, int afterLength) {
            if (Build.VERSION.SDK_INT < 31 || !hasSurr) return null;
            String base = text != null ? text : "";
            int len = base.length();
            int selS = Math.max(0, Math.min(Math.min(cursor, anchor), len));
            int selE = Math.max(selS, Math.min(Math.max(cursor, anchor), len));
            int start = Math.max(0, selS - Math.max(0, beforeLength));
            int end = Math.min(len, selE + Math.max(0, afterLength));
            return new SurroundingText(base.substring(start, end), selS - start, selE - start, start);
        }

        static int utf8ByteToUtf16(byte[] utf8, int byteOff) {
            int n = Math.max(0, Math.min(byteOff, utf8.length));
            while (n > 0 && n < utf8.length && (utf8[n] & 0xC0) == 0x80) n--;
            return new String(utf8, 0, n, StandardCharsets.UTF_8).length();
        }

        static int utf16RangeByteLen(String s, int start, int end) {
            int a = Math.max(0, Math.min(start, s.length()));
            int b = Math.max(a, Math.min(end, s.length()));
            if (a == b) return 0;
            return s.substring(a, b).getBytes(StandardCharsets.UTF_8).length;
        }
    }

    /** Routes text commits across Wayland text_input_v3, X11ImeBridge, and evdev ASCII fallback. */
    static final class TextRouter {
        private boolean manualNonAsciiWarned = false;

        static boolean isX11Window(int winId) {
            return X11ImeBridge.isX11Window(winId);
        }

        static List<String> candidateX11Sockets(int winId) {
            return X11ImeBridge.candidateSocketsForWindow(winId);
        }

        static boolean hasX11BridgeSocket(int winId) {
            return X11ImeBridge.hasSocketForWindow(winId);
        }

        void commitKeyChars(Host host, String s) {
            int wid = host.getWinId();
            if (wid <= 0) return;
            if (host.isWaylandImeEnabled()) {
                WaylandServer.imeUpdate(wid, 0, 0, s.getBytes(StandardCharsets.UTF_8), null, 0);
            } else {
                sendManualText(host, s);
            }
        }

        void sendManualText(Host host, String s) {
            int wid = host.getWinId();
            if (wid <= 0 || s == null || s.isEmpty()) return;
            boolean hasNonAscii = ImePolicyLogic.containsNonAscii(s);
            if ((hasNonAscii || X11ImeBridge.isBusy()) && isX11Window(wid)) {
                List<String> socks = candidateX11Sockets(wid);
                if (!socks.isEmpty()) {
                    Activity a = host.getHostActivity();
                    if (a != null) {
                        X11ImeBridge.submit(socks, s, () -> a.runOnUiThread(() -> {
                            if (host.isHostAlive()) sendAsciiManualText(host, s);
                        }));
                        return;
                    }
                }
            }
            sendAsciiManualText(host, s);
        }

        private void sendAsciiManualText(Host host, String s) {
            if (host.getWinId() <= 0 || s == null || s.isEmpty()) return;
            boolean skippedNonAscii = false;
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
                int code = ImePolicyLogic.asciiToEvdev(ch);
                if (code != 0) {
                    host.sendPlainKeyDirect(code & 0xFF, (code & 0x100) != 0);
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
    }

    static void configureEditorInfo(EditorInfo outAttrs, boolean waylandImeEnabled, boolean x11WithSocket,
                                    int imeHint, int imePurpose, SurroundingState surr) {
        if (!waylandImeEnabled) {
            /* Manual/hardware fallback (e.g. Xwayland): enable CJK composing when an X11 bridge socket is available. */
            outAttrs.inputType = x11WithSocket
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                : InputType.TYPE_NULL;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                | (x11WithSocket ? 0 : EditorInfo.IME_FLAG_FORCE_ASCII);
            return;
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
        surr.populateInitialSelection(outAttrs);
    }

    private final Host host;
    private final SurroundingState surr;
    private final StringBuilder pendCommit = new StringBuilder();
    private String composing = "";
    private int composingCursor = 0;
    private int batchDepth = 0;
    private int pendDelBeforeBytes = 0;
    private int pendDelAfterBytes = 0;
    private boolean dirty = false;
    private boolean sentPreedit = false;
    private String suppressedComposing = "";
    private boolean pendingRestartAfterBatch = false;

    WaylandInputConnection(View target, Host host, SurroundingState surr) {
        super(target, false);
        this.host = host;
        this.surr = surr;
    }

    boolean hasComposing() {
        return !composing.isEmpty() || sentPreedit;
    }

    int composingLength() {
        return composing.length();
    }

    String composingText() {
        return composing;
    }

    boolean hasSentPreedit() {
        return sentPreedit;
    }

    boolean hasSuppressedComposing() {
        return !suppressedComposing.isEmpty();
    }

    int suppressedComposingLength() {
        return suppressedComposing.length();
    }

    boolean isInBatchEdit() {
        return batchDepth > 0;
    }

    int batchDepth() {
        return batchDepth;
    }

    boolean hasPendingRestartAfterBatch() {
        return pendingRestartAfterBatch;
    }

    void markPendingRestartAfterBatch() {
        if (batchDepth > 0) {
            pendingRestartAfterBatch = true;
        }
    }

    void clearSuppressedComposing() {
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
    }

    void clearPreeditOnly() {
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
        if (host.isWaylandImeEnabled() && (sentPreedit || !composing.isEmpty())) {
            composing = "";
            composingCursor = 0;
            pendCommit.setLength(0);
            pendDelBeforeBytes = 0;
            pendDelAfterBytes = 0;
            batchDepth = 0;
            dirty = true;
            flushNow();
        } else {
            resetLocal();
        }
    }

    void resetLocal() {
        composing = "";
        composingCursor = 0;
        pendCommit.setLength(0);
        pendDelBeforeBytes = 0;
        pendDelAfterBytes = 0;
        dirty = false;
        sentPreedit = false;
        batchDepth = 0;
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
    }

    private void flushNow() {
        int wid = host.getWinId();
        if (!dirty || !host.isWaylandImeEnabled() || wid <= 0) return;
        dirty = false;
        String cs = pendCommit.length() > 0 ? pendCommit.toString() : null;
        byte[] cb = cs != null ? cs.getBytes(StandardCharsets.UTF_8) : null;
        byte[] pb = !composing.isEmpty() ? composing.getBytes(StandardCharsets.UTF_8) : null;
        int pcur = (pb != null && composingCursor > 0)
            ? SurroundingState.utf16RangeByteLen(composing, 0, Math.min(composingCursor, composing.length())) : 0;
        int db = pendDelBeforeBytes, da = pendDelAfterBytes;
        pendCommit.setLength(0);
        pendDelBeforeBytes = 0;
        pendDelAfterBytes = 0;
        sentPreedit = (pb != null && pb.length > 0);
        if (cs != null) surr.applyCommittedText(cs);
        WaylandServer.imeUpdate(wid, db, da, cb, pb, pcur);
    }

    private void maybeFlush() {
        if (batchDepth <= 0) flushNow();
    }

    private void flushPendingEditsBeforeKey() {
        if (pendCommit.length() > 0 || pendDelBeforeBytes > 0 || pendDelAfterBytes > 0) {
            dirty = true;
            flushNow();
        }
    }

    private void scheduleRestartAfterComposingIntercept() {
        if (batchDepth > 0) {
            pendingRestartAfterBatch = true;
        } else {
            pendingRestartAfterBatch = false;
            host.scheduleDeferredRestartInput(this);
        }
    }

    private boolean tryHandleVirtualModDelete(int evdev) {
        if (evdev == 0 || host.getWinId() <= 0) return false;
        flushPendingEditsBeforeKey();
        host.sendSyntheticKey(evdev, false);
        return true;
    }

    private void commitPlainText(String s, boolean hadComp) {
        if (!host.isWaylandImeEnabled()) {
            host.sendManualText(s);
            return;
        }
        if ("\n".equals(s)) {
            if (hadComp || pendCommit.length() > 0 || pendDelBeforeBytes > 0 || pendDelAfterBytes > 0) {
                dirty = true;
                flushNow();
            }
            host.sendPlainKey(ImePolicyLogic.EVDEV_ENTER, false);
            return;
        }
        if (s.endsWith("\n") && s.length() > 1) {
            pendCommit.append(s, 0, s.length() - 1);
            dirty = true;
            flushNow();
            host.sendPlainKey(ImePolicyLogic.EVDEV_ENTER, false);
            return;
        }
        if (!s.isEmpty() || hadComp) {
            pendCommit.append(s);
            dirty = true;
            maybeFlush();
        }
    }

    private boolean deleteSurroundingCharsInternal(int beforeLength, int afterLength) {
        if (beforeLength <= 0 && afterLength <= 0) return true;
        if (!surr.hasSurrounding()) {
            flushNow();
            if (beforeLength > 0) host.sendPlainKeys(ImePolicyLogic.EVDEV_BACKSPACE, beforeLength);
            if (afterLength > 0) host.sendPlainKeys(ImePolicyLogic.EVDEV_DELETE, afterLength);
            return true;
        }
        int[] deletedBytes = surr.applyDelete(beforeLength, afterLength);
        pendDelBeforeBytes += deletedBytes[0];
        pendDelAfterBytes += deletedBytes[1];
        dirty = true;
        maybeFlush();
        return true;
    }

    @Override
    public boolean beginBatchEdit() {
        batchDepth++;
        return true;
    }

    @Override
    public boolean endBatchEdit() {
        if (batchDepth > 0 && --batchDepth == 0) {
            flushNow();
            if (pendingRestartAfterBatch) {
                pendingRestartAfterBatch = false;
                if (!suppressedComposing.isEmpty() && !hasComposing()) {
                    host.scheduleDeferredRestartInput(this);
                }
            }
        }
        return batchDepth > 0;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        String s = text != null ? text.toString() : "";
        if (host.getWinId() > 0) {
            ImePolicyLogic.SoftImeAction action = ImePolicyLogic.evaluateComposingShortcut(
                s, suppressedComposing, hasComposing(), host.getActiveVirtualModMask());
            if (action.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY) {
                flushPendingEditsBeforeKey();
                suppressedComposing = action.nextSuppressedComposing;
                host.sendSyntheticKey(action.evdev, action.shift);
                if (action.scheduleRestart) {
                    scheduleRestartAfterComposingIntercept();
                } else if (suppressedComposing.isEmpty()) {
                    pendingRestartAfterBatch = false;
                }
                return true;
            }
            if (action.kind == ImePolicyLogic.SoftImeAction.Kind.COMMIT_DELTA) {
                suppressedComposing = action.nextSuppressedComposing;
                composing = "";
                composingCursor = 0;
                if (action.effectiveText != null && !action.effectiveText.isEmpty()) {
                    commitPlainText(action.effectiveText, false);
                }
                if (action.scheduleRestart) {
                    scheduleRestartAfterComposingIntercept();
                } else if (suppressedComposing.isEmpty()) {
                    pendingRestartAfterBatch = false;
                }
                return true;
            }
            if (action.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW) {
                suppressedComposing = action.nextSuppressedComposing;
                if (action.scheduleRestart) {
                    scheduleRestartAfterComposingIntercept();
                } else if (suppressedComposing.isEmpty()) {
                    pendingRestartAfterBatch = false;
                }
                return true;
            }
        }
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
        composing = s;
        composingCursor = newCursorPosition > 0 ? s.length() : 0;
        if (!s.isEmpty()) host.onInputConnectionActivity();
        if (!host.isWaylandImeEnabled()) return true;
        dirty = true;
        maybeFlush();
        return true;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        String s = text != null ? text.toString() : "";
        boolean hadComp = hasComposing();
        if (host.getWinId() > 0) {
            ImePolicyLogic.SoftImeAction action = ImePolicyLogic.evaluateCommitShortcut(
                s, suppressedComposing, hadComp, host.getActiveVirtualModMask());
            suppressedComposing = "";
            pendingRestartAfterBatch = false;
            if (action.kind == ImePolicyLogic.SoftImeAction.Kind.SEND_KEY) {
                flushPendingEditsBeforeKey();
                host.sendSyntheticKey(action.evdev, action.shift);
                return true;
            }
            if (action.kind == ImePolicyLogic.SoftImeAction.Kind.SWALLOW) {
                return true;
            }
            if (action.effectiveText != null) {
                s = action.effectiveText;
            }
        } else {
            suppressedComposing = "";
            pendingRestartAfterBatch = false;
        }
        composing = "";
        composingCursor = 0;
        if (!s.isEmpty()) host.onInputConnectionActivity();
        commitPlainText(s, hadComp);
        return true;
    }

    @Override
    public boolean finishComposingText() {
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
        if (!host.isWaylandImeEnabled()) {
            if (!composing.isEmpty()) {
                String s = composing;
                composing = "";
                composingCursor = 0;
                host.sendManualText(s);
            }
            return true;
        }
        if (!composing.isEmpty() || sentPreedit) {
            if (!composing.isEmpty()) pendCommit.append(composing);
            composing = "";
            composingCursor = 0;
            dirty = true;
            maybeFlush();
        }
        return true;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        if (beforeLength <= 0 && afterLength <= 0) return true;
        if (host.getWinId() > 0) {
            CharSequence before = (beforeLength == 2 && afterLength == 0 && surr.hasSurrounding())
                ? surr.textBeforeCursor(2) : null;
            CharSequence after = (beforeLength == 0 && afterLength == 2 && surr.hasSurrounding())
                ? surr.textAfterCursor(2) : null;
            int evdev = ImePolicyLogic.resolveVirtualModDeleteChars(
                beforeLength, afterLength, before, after, host.getActiveVirtualModMask(), hasComposing());
            if (tryHandleVirtualModDelete(evdev)) return true;
        }
        return deleteSurroundingCharsInternal(beforeLength, afterLength);
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        if (beforeLength <= 0 && afterLength <= 0) return true;
        if (host.getWinId() > 0) {
            int evdev = ImePolicyLogic.resolveVirtualModDeleteShortcut(
                beforeLength, afterLength, host.getActiveVirtualModMask(), hasComposing());
            if (tryHandleVirtualModDelete(evdev)) return true;
        }
        if (!surr.hasSurrounding()) return deleteSurroundingCharsInternal(beforeLength, afterLength);
        int[] charLens = surr.codePointsToCharLengths(beforeLength, afterLength);
        return deleteSurroundingCharsInternal(charLens[0], charLens[1]);
    }

    @Override
    public CharSequence getTextBeforeCursor(int n, int flags) {
        return surr.textBeforeCursor(n);
    }

    @Override
    public CharSequence getTextAfterCursor(int n, int flags) {
        return surr.textAfterCursor(n);
    }

    @Override
    public CharSequence getSelectedText(int flags) {
        return surr.selectedText();
    }

    @Override
    public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
        if (ImePlatformAdapter.effectiveApiLevel(host.getHostActivity()) < 31) return null;
        return surr.toSurroundingText(beforeLength, afterLength);
    }

    @Override
    public boolean performEditorAction(int editorAction) {
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
        batchDepth = 0;
        flushNow();
        host.sendPlainKey(ImePolicyLogic.EVDEV_ENTER, false);
        return true;
    }

    @Override
    public boolean requestCursorUpdates(int cursorUpdateMode) {
        return host.onRequestCursorUpdates(this, cursorUpdateMode);
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        Activity a = host.getHostActivity();
        return event != null && ((a != null && a.dispatchKeyEvent(event)) || super.sendKeyEvent(event));
    }

    @Override
    public void closeConnection() {
        suppressedComposing = "";
        pendingRestartAfterBatch = false;
        if (host.isWaylandImeEnabled() && (sentPreedit || !composing.isEmpty() || dirty)) {
            composing = "";
            composingCursor = 0;
            batchDepth = 0;
            dirty = true;
            flushNow();
        } else {
            resetLocal();
        }
        host.onConnectionClosed(this);
        super.closeConnection();
    }
}
