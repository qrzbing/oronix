package today.honkai.oronix.x11;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.WaylandServer;

/**
 * Minimal host-side X11 Unicode/CJK input bridge over Xwayland's Unix domain socket.
 * Dynamically maps unused non-modifier keycodes to Unicode keysyms (0x01000000 | cp) via
 * ChangeKeyboardMapping, notifies the focused client with XkbNewKeyboardNotify (so Qt5/WPS
 * reloads its cached XKB keymap), and emits XTEST KeyPress/KeyRelease. Works without guest
 * IME daemons or clipboard clobbering across Qt5 (WPS), Java AWT (Ghidra), and GTK/X11 clients.
 *
 * shortcut: commits only final IME text without inline X11 preedit or automatic popup;
 * add an XIM server if inline preedit or tap-to-auto-show on X11 fields is needed.
 */
public final class X11ImeBridge {
    private static final String TAG = "Oronix";
    private static final int KC_BACKSPACE = 22;
    private static final int KC_TAB = 23;
    private static final int KC_RETURN = 36;
    private static final int KC_DELETE = 119;
    private static final int MAP_SYNC_DELAY_MS = 15;
    private static final long KEY_STEP_DELAY_MS = 16L;
    private static final long SLOT_REUSE_GUARD_MS = 40L;
    private static final int FOCUS_RETRY_COUNT = 3;
    private static final long FOCUS_RETRY_DELAY_MS = 15L;
    private static final int MAX_QUEUE_JOBS = 64;
    private static final int MAX_SUN_PATH = 104;
    private static final int MAX_SLOTS = 32;
    private static final int TYPE_CANCELLED = -1;
    private static final int TYPE_UNSUPPORTED = 0;
    private static final int TYPE_OK = 1;
    private static final byte[] GET_FOCUS_REQ = { 43, 0, 1, 0 };
    private static final byte[] GET_MODMAP_REQ = { 119, 0, 1, 0 };

    private static final class Job {
        final List<String> sockPaths;
        final int delBefore;
        final int delAfter;
        final String text;
        final boolean waitFocusSettle;
        final BooleanSupplier shouldContinue;
        final Runnable onUnsupported;
        final Runnable action;

        Job(List<String> sockPaths, int delBefore, int delAfter, String text,
            boolean waitFocusSettle, BooleanSupplier shouldContinue, Runnable onUnsupported) {
            this.sockPaths = sockPaths;
            this.delBefore = delBefore;
            this.delAfter = delAfter;
            this.text = text;
            this.waitFocusSettle = waitFocusSettle;
            this.shouldContinue = shouldContinue;
            this.onUnsupported = onUnsupported;
            this.action = null;
        }

        private Job(Runnable action) {
            this.sockPaths = null;
            this.delBefore = 0;
            this.delAfter = 0;
            this.text = null;
            this.waitFocusSettle = false;
            this.shouldContinue = null;
            this.onUnsupported = null;
            this.action = action;
        }

        static Job orderedAction(Runnable action) {
            return new Job(action);
        }
    }

    private static final class Reply {
        final byte[] hdr;
        final byte[] body;

        Reply(byte[] hdr, byte[] body) {
            this.hdr = hdr;
            this.body = body;
        }
    }

    private static final class Conn {
        final LocalSocket sock;
        final InputStream in;
        final OutputStream out;
        final int xtestMajor;
        final int xkbEventBase;
        final int coreDevId;
        final int minKc;
        final int maxKc;
        final int ridMask;
        final int[] slotKcs;
        final int[] syms;
        final long[] slotUsedNs;
        final Map<Integer, Integer> clientMapGen = new HashMap<>();
        int mapGen;
        int nextSlot;
        long lastKeyEmitNs;

        Conn(String path) throws IOException {
            if (path.getBytes(StandardCharsets.UTF_8).length >= MAX_SUN_PATH) {
                throw new IOException("X11 socket path too long");
            }
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
                s.setSoTimeout(2000);
                InputStream is = s.getInputStream();
                OutputStream os = s.getOutputStream();
                os.write(X11WireCodec.setupRequestLe());
                os.flush();
                byte[] hdr = new byte[8];
                readFull(is, hdr, 8);
                if (hdr[0] != 1) throw new IOException("X11 setup status=" + (hdr[0] & 0xff));
                int extra = X11WireCodec.getU16(hdr, 6) * 4;
                if (extra < 32 || extra > 1024 * 1024) throw new IOException("X11 setup size=" + extra);
                byte[] body = new byte[extra];
                readFull(is, body, extra);
                int mask = X11WireCodec.getU32(body, 8);
                int lo = body[26] & 0xff;
                int hi = body[27] & 0xff;
                if (hi <= lo) throw new IOException("Invalid X11 keycode range");

                os.write(X11WireCodec.x11QueryExtension("XTEST"));
                os.flush();
                Reply xt = readReply(is, null);
                if (xt.hdr[8] == 0) throw new IOException("XTEST extension unavailable");

                int xkbMaj = 0;
                int xkbEv = 0;
                boolean xkbOk = false;
                int devId = 3;
                os.write(X11WireCodec.x11QueryExtension("XKEYBOARD"));
                os.flush();
                Reply xk = readReply(is, null);
                if (xk.hdr[8] != 0) {
                    xkbMaj = xk.hdr[9] & 0xff;
                    xkbEv = xk.hdr[10] & 0xff;
                    os.write(new byte[]{ (byte) xkbMaj, 0, 2, 0, 1, 0, 0, 0 }); /* XkbUseExtension 1.0 */
                    os.flush();
                    Reply ue = readReplyAllowErr(is);
                    xkbOk = ue != null && ue.hdr[1] != 0;
                }

                /* Discover all X11 keyboard devices (e.g. Master + XTEST slave + Xwayland slave). */
                int[] kbdDevIds = new int[0];
                os.write(X11WireCodec.x11QueryExtension("XInputExtension"));
                os.flush();
                Reply xi = readReply(is, null);
                if (xi.hdr[8] != 0) {
                    os.write(X11WireCodec.x11ListInputDevices(xi.hdr[9] & 0xff));
                    os.flush();
                    Reply lr = readReplyAllowErr(is);
                    if (lr != null) {
                        kbdDevIds = X11WireCodec.x11ParseKeyboardDeviceIds(lr.hdr, lr.body);
                    }
                }

                /* Intersect keycode safety across core maps and every keyboard device's XKB map so we
                 * never pick modifier/action/occupied keycodes hidden on the XTEST slave device. */
                boolean[] hardUnsafe = new boolean[256];
                boolean[] softUnsafe = new boolean[256];
                boolean[] occupied = new boolean[256];
                boolean[] unicodeOwned = new boolean[256];
                hardUnsafe[KC_BACKSPACE] = true;
                hardUnsafe[KC_TAB] = true;
                hardUnsafe[KC_RETURN] = true;
                hardUnsafe[KC_DELETE] = true;

                os.write(GET_MODMAP_REQ);
                os.flush();
                Reply mm = readReply(is, null);
                for (byte mb : mm.body) {
                    int kc = mb & 0xff;
                    if (kc > 0) hardUnsafe[kc] = true;
                }

                int cnt = hi - lo + 1;
                os.write(new byte[]{ 101, 0, 2, 0, (byte) lo, (byte) cnt, 0, 0 }); /* GetKeyboardMapping */
                os.flush();
                Reply km = readReply(is, null);
                int spk = Math.max(1, km.hdr[1] & 0xff);
                X11WireCodec.x11MarkCoreKeyboardMapping(lo, cnt, spk, km.body, occupied, unicodeOwned);

                if (xkbOk) {
                    os.write(X11WireCodec.x11XkbGetMapRequest(xkbMaj, 256, X11WireCodec.X11_XKB_MAP_INSPECT_MASK));
                    os.flush();
                    Reply gmr = readReplyAllowErr(is);
                    if (gmr != null) {
                        if ((gmr.hdr[1] & 0xff) > 0) devId = gmr.hdr[1] & 0xff;
                        X11WireCodec.x11MarkXkbMapKeycodes(
                            gmr.hdr, gmr.body, hardUnsafe, softUnsafe, occupied, unicodeOwned);
                    }
                    for (int xiDev : kbdDevIds) {
                        if (xiDev == devId) continue;
                        os.write(X11WireCodec.x11XkbGetMapRequest(xkbMaj, xiDev, X11WireCodec.X11_XKB_MAP_INSPECT_MASK));
                        os.flush();
                        Reply dr = readReplyAllowErr(is);
                        if (dr != null) {
                            X11WireCodec.x11MarkXkbMapKeycodes(
                                dr.hdr, dr.body, hardUnsafe, softUnsafe, occupied, unicodeOwned);
                        }
                    }
                }

                int[] slots = X11WireCodec.x11SelectKeycodeSlots(
                    lo, hi, hardUnsafe, softUnsafe, occupied, MAX_SLOTS);
                if (slots.length < 4) throw new IOException("No unused non-modifier X11 keycodes");

                this.sock = s;
                this.in = is;
                this.out = os;
                this.xtestMajor = xt.hdr[9] & 0xff;
                this.xkbEventBase = xkbEv;
                this.coreDevId = devId;
                this.minKc = lo;
                this.maxKc = hi;
                this.ridMask = mask;
                this.slotKcs = slots;
                this.syms = new int[slots.length];
                this.slotUsedNs = new long[slots.length];
            } catch (IOException e) {
                try { s.close(); } catch (Throwable ignored) {}
                throw e;
            }
        }

        int getInputFocus(boolean ignoreMappingNotify) throws IOException {
            out.write(GET_FOCUS_REQ);
            out.flush();
            boolean[] mappingChanged = { false };
            Reply rep = readReply(in, mappingChanged);
            if (!ignoreMappingNotify && mappingChanged[0]) {
                Arrays.fill(syms, 0);
                clientMapGen.clear();
            }
            return X11WireCodec.getU32(rep.hdr, 8);
        }

        private int findSlot(int sym) {
            for (int i = 0; i < syms.length; i++) if (syms[i] == sym) return i;
            return -1;
        }

        private boolean emitPacedKey(int kc, int slot, BooleanSupplier shouldContinue) throws IOException {
            if (!canContinue(shouldContinue)) return false;
            if (lastKeyEmitNs != 0L) {
                long elapsedMs = (System.nanoTime() - lastKeyEmitNs) / 1_000_000L;
                long stepWaitMs = X11WireCodec.x11KeyStepWaitMs(elapsedMs, KEY_STEP_DELAY_MS);
                if (stepWaitMs > 0L) {
                    if (!sleepCancelable(stepWaitMs, shouldContinue)) return false;
                }
            }
            out.write(X11WireCodec.x11TestKeyEvent(xtestMajor, true, kc));
            out.write(X11WireCodec.x11TestKeyEvent(xtestMajor, false, kc));
            out.flush();
            getInputFocus(true);
            long emittedNs = System.nanoTime();
            if (emittedNs == 0L) emittedNs = 1L;
            lastKeyEmitNs = emittedNs;
            if (slot >= 0) slotUsedNs[slot] = emittedNs;
            return true;
        }

        int typeText(int delBefore, int delAfter, String text,
                     boolean waitFocusSettle, BooleanSupplier shouldContinue) throws IOException {
            if (!canContinue(shouldContinue)) return TYPE_CANCELLED;
            if (waitFocusSettle) {
                if (!sleepCancelable(FOCUS_RETRY_DELAY_MS, shouldContinue)) return TYPE_CANCELLED;
            }
            int focus = getInputFocus(false);
            for (int retry = 0; (focus == 0 || focus == 1) && retry < FOCUS_RETRY_COUNT; retry++) {
                if (!sleepCancelable(FOCUS_RETRY_DELAY_MS, shouldContinue)) return TYPE_CANCELLED;
                focus = getInputFocus(false);
            }
            if (focus == 0 || focus == 1) return TYPE_UNSUPPORTED; /* None or PointerRoot: not a focused X11 window */

            for (int d = 0; d < delBefore; d++) {
                if (!emitPacedKey(KC_BACKSPACE, -1, shouldContinue)) return TYPE_CANCELLED;
            }
            for (int d = 0; d < delAfter; d++) {
                if (!emitPacedKey(KC_DELETE, -1, shouldContinue)) return TYPE_CANCELLED;
            }

            int slotCount = slotKcs.length;
            int len = text != null ? text.length() : 0;
            int i = 0;
            while (i < len) {
                if (!canContinue(shouldContinue)) return TYPE_CANCELLED;
                int[] kcs = new int[Math.min(slotCount, len - i)];
                int[] kSlots = new int[kcs.length];
                int kLen = 0;
                boolean[] touched = new boolean[slotCount];
                boolean[] dirty = new boolean[slotCount];
                int touchedCount = 0;

                while (i < len && kLen < kcs.length) {
                    int cp = Character.codePointAt(text, i);
                    int step = Character.charCount(cp);
                    if (cp == '\r') {
                        if (i + 1 < len && text.charAt(i + 1) == '\n') {
                            i += 2;
                            kSlots[kLen] = -1;
                            kcs[kLen++] = KC_RETURN;
                            continue;
                        }
                        i += step;
                        continue;
                    }
                    if (cp == '\n') { i += step; kSlots[kLen] = -1; kcs[kLen++] = KC_RETURN; continue; }
                    if (cp == '\t') { i += step; kSlots[kLen] = -1; kcs[kLen++] = KC_TAB; continue; }
                    int sym = X11WireCodec.x11KeysymForCodePoint(cp);
                    if (sym == 0) { i += step; continue; }
                    int slot = findSlot(sym);
                    if (slot < 0) {
                        if (touchedCount >= slotCount) break;
                        slot = nextSlot;
                        while (touched[slot]) slot = (slot + 1) % slotCount;
                        syms[slot] = sym;
                        dirty[slot] = true;
                        nextSlot = (slot + 1) % slotCount;
                    }
                    if (!touched[slot]) { touched[slot] = true; touchedCount++; }
                    kSlots[kLen] = slot;
                    kcs[kLen++] = slotKcs[slot];
                    i += step;
                }

                long reuseWaitMs = 0L;
                long nowNs = System.nanoTime();
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s] && slotUsedNs[s] != 0L) {
                        long elapsedMs = (nowNs - slotUsedNs[s]) / 1_000_000L;
                        long wait = X11WireCodec.x11SlotReuseWaitMs(elapsedMs, SLOT_REUSE_GUARD_MS);
                        if (wait > reuseWaitMs) reuseWaitMs = wait;
                    }
                }
                if (reuseWaitMs > 0L) {
                    if (!sleepCancelable(reuseWaitMs, shouldContinue)) return TYPE_CANCELLED;
                }

                boolean remapped = false;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s]) {
                        out.write(X11WireCodec.x11ChangeKeyboardMappingSingle(slotKcs[s], syms[s]));
                        remapped = true;
                    }
                }
                if (remapped) {
                    mapGen++;
                    clientMapGen.clear();
                }
                int clientId = focus & ~ridMask;
                Integer seen = clientMapGen.get(clientId);
                boolean needNotify = xkbEventBase != 0 && mapGen > 0 && (seen == null || seen < mapGen);
                if (remapped || needNotify) {
                    if (needNotify) {
                        /* Qt5 (WPS) ignores core MappingNotify and reloads XKB only on XkbNewKeyboardNotify. */
                        out.write(X11WireCodec.x11SendXkbNewKeyboardNotify(focus, xkbEventBase, coreDevId, minKc, maxKc));
                        clientMapGen.put(clientId, mapGen);
                    }
                    getInputFocus(true);
                    if (!sleepCancelable(MAP_SYNC_DELAY_MS, shouldContinue)) return TYPE_CANCELLED;
                }
                /* Pace XTEST key pairs one character at a time: WPS's Qt5 XEmbed shell caches only one
                 * native KeyPress/KeyRelease per event-loop drain and overwrites earlier queued keys. */
                for (int k = 0; k < kLen; k++) {
                    if (!emitPacedKey(kcs[k], kSlots[k], shouldContinue)) return TYPE_CANCELLED;
                }
            }
            return TYPE_OK;
        }

        void close() {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static final LinkedBlockingQueue<Job> QUEUE = new LinkedBlockingQueue<>(MAX_QUEUE_JOBS);
    private static final Map<String, Conn> CONNS = new HashMap<>();
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger(0);
    private static volatile boolean workerStarted = false;

    private static boolean canContinue(BooleanSupplier shouldContinue) {
        return shouldContinue == null || shouldContinue.getAsBoolean();
    }

    private static boolean sleepCancelable(long ms, BooleanSupplier shouldContinue) {
        if (!canContinue(shouldContinue)) return false;
        if (ms <= 0L) return true;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        return canContinue(shouldContinue);
    }

    private static void ensureWorker() {
        if (workerStarted) return;
        synchronized (QUEUE) {
            if (workerStarted) return;
            Thread t = new Thread(X11ImeBridge::runLoop, "X11ImeBridge");
            t.setDaemon(true);
            t.start();
            workerStarted = true;
        }
    }

    public static boolean isX11Window(int winId) {
        return winId > 0 && WaylandServer.isX11Window(winId);
    }

    public static List<String> candidateSocketsForWindow(int winId) {
        if (winId <= 0) return Collections.emptyList();
        String instId = WaylandServer.resolveInstanceIdForWindow(winId);
        return LinuxService.xwaylandSocketPathsForInstance(instId);
    }

    public static boolean hasSocketForWindow(int winId) {
        return isX11Window(winId) && !candidateSocketsForWindow(winId).isEmpty();
    }

    public static boolean isBusy() {
        return IN_FLIGHT.get() > 0;
    }

    /**
     * Runs {@code action} inline when idle, or enqueues it behind any in-flight X11 IME text jobs
     * so synthetic evdev edits and keyboard events preserve strict FIFO ordering.
     * Returns {@code false} only if the bounded queue is full and the action was dropped.
     */
    public static boolean runOrdered(Runnable action) {
        if (action == null) return true;
        if (!isBusy()) {
            action.run();
            return true;
        }
        ensureWorker();
        IN_FLIGHT.incrementAndGet();
        if (!QUEUE.offer(Job.orderedAction(action))) {
            IN_FLIGHT.decrementAndGet();
            Log.w(TAG, "X11 IME queue full (" + MAX_QUEUE_JOBS + "); dropping ordered action");
            return false;
        }
        return true;
    }

    public static void submit(List<String> sockPaths, String text, Runnable onUnsupported) {
        submit(sockPaths, 0, 0, text, false, null, onUnsupported);
    }

    public static boolean submit(List<String> sockPaths, int delBefore, int delAfter, String text,
                                 boolean waitFocusSettle, BooleanSupplier shouldContinue,
                                 Runnable onUnsupported) {
        int db = Math.max(0, delBefore);
        int da = Math.max(0, delAfter);
        String t = text != null ? text : "";
        if (db == 0 && da == 0 && t.isEmpty()) return true;
        if (sockPaths == null || sockPaths.isEmpty()) {
            if (onUnsupported != null && canContinue(shouldContinue)) onUnsupported.run();
            return false;
        }
        ensureWorker();
        IN_FLIGHT.incrementAndGet();
        if (!QUEUE.offer(new Job(sockPaths, db, da, t, waitFocusSettle, shouldContinue, onUnsupported))) {
            IN_FLIGHT.decrementAndGet();
            Log.w(TAG, "X11 IME queue full (" + MAX_QUEUE_JOBS + "); dropping commit");
            return false;
        }
        return true;
    }

    public static void closeSocket(String sockPath) {
        if (sockPath == null || sockPath.isEmpty()) return;
        synchronized (CONNS) {
            Conn c = CONNS.remove(sockPath);
            if (c != null) c.close();
        }
    }

    private static void runLoop() {
        while (true) {
            Job job;
            try {
                job = QUEUE.take();
            } catch (InterruptedException e) {
                continue;
            }
            if (job.action != null) {
                try {
                    job.action.run();
                } catch (Throwable t) {
                    Log.w(TAG, "X11 IME ordered action failed: " + t.getMessage());
                } finally {
                    IN_FLIGHT.decrementAndGet();
                }
                continue;
            }
            try {
                int result = TYPE_UNSUPPORTED;
                if (!canContinue(job.shouldContinue)) {
                    result = TYPE_CANCELLED;
                } else {
                    boolean settle = job.waitFocusSettle;
                    for (String path : job.sockPaths) {
                        result = tryType(path, job.delBefore, job.delAfter, job.text, settle, job.shouldContinue);
                        settle = false;
                        if (result != TYPE_UNSUPPORTED) break;
                    }
                }
                if (result == TYPE_UNSUPPORTED && job.onUnsupported != null && canContinue(job.shouldContinue)) {
                    try {
                        job.onUnsupported.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "X11 IME fallback failed: " + t.getMessage());
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "X11 IME dispatch failed: " + t.getMessage());
            } finally {
                IN_FLIGHT.decrementAndGet();
            }
        }
    }

    private static int tryType(String path, int delBefore, int delAfter, String text,
                               boolean waitFocusSettle, BooleanSupplier shouldContinue) {
        boolean settle = waitFocusSettle;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!canContinue(shouldContinue)) return TYPE_CANCELLED;
            Conn c;
            synchronized (CONNS) { c = CONNS.get(path); }
            boolean fresh = false;
            try {
                if (c == null) {
                    c = new Conn(path);
                    fresh = true;
                    synchronized (CONNS) { CONNS.put(path, c); }
                }
                int res = c.typeText(delBefore, delAfter, text, settle, shouldContinue);
                return res;
            } catch (IOException e) {
                closeSocket(path);
                settle = false;
                if (fresh || attempt == 1) {
                    Log.d(TAG, "X11 IME unavailable on " + path + ": " + e.getMessage());
                    return TYPE_UNSUPPORTED;
                }
            }
        }
        return TYPE_UNSUPPORTED;
    }

    private static Reply readReplyAllowErr(InputStream in) throws IOException {
        byte[] pkt = new byte[32];
        while (true) {
            readFull(in, pkt, 32);
            int type = pkt[0] & 0x7f;
            if (type == 0) return null;
            if (type == 1) {
                int extra = X11WireCodec.getU32(pkt, 4);
                if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                byte[] body = extra > 0 ? new byte[extra * 4] : new byte[0];
                if (body.length > 0) readFull(in, body, body.length);
                return new Reply(pkt, body);
            }
            if (type == 35) {
                int extra = X11WireCodec.getU32(pkt, 4);
                if (extra > 0 && extra <= 65536) readFull(in, new byte[extra * 4], extra * 4);
            }
        }
    }

    private static Reply readReply(InputStream in, boolean[] mappingChanged) throws IOException {
        byte[] pkt = new byte[32];
        while (true) {
            readFull(in, pkt, 32);
            int type = pkt[0] & 0x7f;
            if (type == 1) {
                int extra = X11WireCodec.getU32(pkt, 4);
                if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                byte[] body = extra > 0 ? new byte[extra * 4] : new byte[0];
                if (body.length > 0) readFull(in, body, body.length);
                return new Reply(pkt, body);
            }
            if (type == 0) continue; /* X11 error packet (32 bytes) */
            if (type == 34 && mappingChanged != null) mappingChanged[0] = true; /* MappingNotify */
            if (type == 35) { /* GenericEvent (XGE) */
                int extra = X11WireCodec.getU32(pkt, 4);
                if (extra > 0 && extra <= 65536) readFull(in, new byte[extra * 4], extra * 4);
            }
        }
    }

    private static void readFull(InputStream in, byte[] buf, int n) throws IOException {
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r <= 0) throw new IOException("X11 socket EOF");
            got += r;
        }
    }
}
