package today.honkai.oronix;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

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
final class X11ImeBridge {
    private static final String TAG = "Oronix";
    private static final int KC_TAB = 23;
    private static final int KC_RETURN = 36;
    private static final int MAP_SYNC_DELAY_MS = 15;
    private static final long SLOT_REUSE_WINDOW_MS = 60L;
    private static final long SLOT_REUSE_GUARD_MS = 40L;
    private static final int MAX_SUN_PATH = 104;
    private static final int MAX_SLOTS = 32;
    private static final byte[] SETUP_REQ = { 'l', 0, 11, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    private static final byte[] GET_FOCUS_REQ = { 43, 0, 1, 0 };
    private static final byte[] GET_MODMAP_REQ = { 119, 0, 1, 0 };

    private static final class Job {
        final List<String> sockPaths;
        final String text;
        final Runnable onUnsupported;

        Job(List<String> sockPaths, String text, Runnable onUnsupported) {
            this.sockPaths = sockPaths;
            this.text = text;
            this.onUnsupported = onUnsupported;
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

        Conn(String path) throws IOException {
            if (path.getBytes().length >= MAX_SUN_PATH) {
                throw new IOException("X11 socket path too long");
            }
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
                s.setSoTimeout(2000);
                InputStream is = s.getInputStream();
                OutputStream os = s.getOutputStream();
                os.write(SETUP_REQ);
                os.flush();
                byte[] hdr = new byte[8];
                readFull(is, hdr, 8);
                if (hdr[0] != 1) throw new IOException("X11 setup status=" + (hdr[0] & 0xff));
                int extra = u16(hdr, 6) * 4;
                if (extra < 32 || extra > 1024 * 1024) throw new IOException("X11 setup size=" + extra);
                byte[] body = new byte[extra];
                readFull(is, body, extra);
                int mask = u32(body, 8);
                int lo = body[26] & 0xff;
                int hi = body[27] & 0xff;
                if (hi <= lo) throw new IOException("Invalid X11 keycode range");

                os.write(DesktopLogic.x11QueryExtension("XTEST"));
                os.flush();
                Reply xt = readReply(is, null);
                if (xt.hdr[8] == 0) throw new IOException("XTEST extension unavailable");

                int xkbEv = 0;
                int devId = 3;
                os.write(DesktopLogic.x11QueryExtension("XKEYBOARD"));
                os.flush();
                Reply xk = readReply(is, null);
                if (xk.hdr[8] != 0) {
                    int xkbMaj = xk.hdr[9] & 0xff;
                    xkbEv = xk.hdr[10] & 0xff;
                    os.write(new byte[]{ (byte) xkbMaj, 0, 2, 0, 1, 0, 0, 0 }); /* XkbUseExtension 1.0 */
                    byte[] gm = new byte[28];
                    gm[0] = (byte) xkbMaj; gm[1] = 8; gm[2] = 7; /* XkbGetMap */
                    gm[4] = 0; gm[5] = 1; /* XkbUseCoreKbd = 256 */
                    gm[8] = 2; gm[12] = (byte) lo; gm[13] = 1; /* partial = KeySyms */
                    os.write(gm);
                    os.flush();
                    readReply(is, null);
                    Reply gmr = readReplyAllowErr(is);
                    if (gmr != null && (gmr.hdr[1] & 0xff) > 0) devId = gmr.hdr[1] & 0xff;
                }

                /* Query modifier keycodes so we never overwrite synthetic Alt/Meta/Super/Mode_switch slots. */
                boolean[] isMod = new boolean[256];
                os.write(GET_MODMAP_REQ);
                os.flush();
                Reply mm = readReply(is, null);
                for (byte mb : mm.body) {
                    int kc = mb & 0xff;
                    if (kc > 0) isMod[kc] = true;
                }

                int cnt = hi - lo + 1;
                os.write(new byte[]{ 101, 0, 2, 0, (byte) lo, (byte) cnt, 0, 0 }); /* GetKeyboardMapping */
                os.flush();
                Reply km = readReply(is, null);
                int spk = Math.max(1, km.hdr[1] & 0xff);

                int[] slots = new int[MAX_SLOTS];
                int nSlots = 0;
                for (int i = 0; i < cnt && nSlots < MAX_SLOTS; i++) {
                    int kc = lo + i;
                    if (kc <= lo || isMod[kc]) continue;
                    boolean empty = true;
                    boolean unicodeOwned = false;
                    int base = i * spk * 4;
                    for (int j = 0; j < spk && base + j * 4 + 4 <= km.body.length; j++) {
                        int sym = u32(km.body, base + j * 4);
                        if (sym != 0) {
                            empty = false;
                            if (j == 0 && (sym & 0xff000000) == 0x01000000) unicodeOwned = true;
                        }
                    }
                    if (empty || unicodeOwned) slots[nSlots++] = kc;
                }
                if (nSlots < 4) throw new IOException("No unused non-modifier X11 keycodes");

                this.sock = s;
                this.in = is;
                this.out = os;
                this.xtestMajor = xt.hdr[9] & 0xff;
                this.xkbEventBase = xkbEv;
                this.coreDevId = devId;
                this.minKc = lo;
                this.maxKc = hi;
                this.ridMask = mask;
                this.slotKcs = Arrays.copyOf(slots, nSlots);
                this.syms = new int[nSlots];
                this.slotUsedNs = new long[nSlots];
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
                Arrays.fill(slotUsedNs, 0L);
                clientMapGen.clear();
            }
            return u32(rep.hdr, 8);
        }

        private int findSlot(int sym) {
            for (int i = 0; i < syms.length; i++) if (syms[i] == sym) return i;
            return -1;
        }

        boolean typeText(String text) throws IOException {
            int focus = getInputFocus(false);
            if (focus == 0 || focus == 1) return false; /* None or PointerRoot: not a focused X11 window */

            int slotCount = slotKcs.length;
            int[] one = new int[1];
            int len = text.length();
            int i = 0;
            while (i < len) {
                int[] kcs = new int[Math.min(slotCount, len - i)];
                int kLen = 0;
                boolean[] touched = new boolean[slotCount];
                boolean[] dirty = new boolean[slotCount];
                boolean[] overwritten = new boolean[slotCount];
                int touchedCount = 0;

                while (i < len && kLen < kcs.length) {
                    int cp = Character.codePointAt(text, i);
                    int step = Character.charCount(cp);
                    if (cp == '\r') {
                        if (i + 1 < len && text.charAt(i + 1) == '\n') { i += 2; kcs[kLen++] = KC_RETURN; continue; }
                        i += step;
                        continue;
                    }
                    if (cp == '\n') { i += step; kcs[kLen++] = KC_RETURN; continue; }
                    if (cp == '\t') { i += step; kcs[kLen++] = KC_TAB; continue; }
                    int sym = DesktopLogic.x11KeysymForCodePoint(cp);
                    if (sym == 0) { i += step; continue; }
                    int slot = findSlot(sym);
                    if (slot < 0) {
                        if (touchedCount >= slotCount) break;
                        slot = nextSlot;
                        while (touched[slot]) slot = (slot + 1) % slotCount;
                        if (syms[slot] != 0) overwritten[slot] = true;
                        syms[slot] = sym;
                        dirty[slot] = true;
                        nextSlot = (slot + 1) % slotCount;
                    }
                    if (!touched[slot]) { touched[slot] = true; touchedCount++; }
                    kcs[kLen++] = slotKcs[slot];
                    i += step;
                }

                long reuseWaitMs = 0L;
                long nowNs = System.nanoTime();
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s] && overwritten[s] && slotUsedNs[s] != 0L) {
                        long elapsedMs = (nowNs - slotUsedNs[s]) / 1_000_000L;
                        if (elapsedMs < SLOT_REUSE_WINDOW_MS) {
                            long wait = DesktopLogic.x11SlotReuseWaitMs(elapsedMs, SLOT_REUSE_GUARD_MS);
                            if (wait > reuseWaitMs) reuseWaitMs = wait;
                        }
                    }
                }
                if (reuseWaitMs > 0L) {
                    try { Thread.sleep(reuseWaitMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }

                boolean remapped = false;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s]) {
                        one[0] = syms[s];
                        out.write(DesktopLogic.x11ChangeKeyboardMapping(slotKcs[s], one, 0, 1));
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
                        out.write(DesktopLogic.x11SendXkbNewKeyboardNotify(focus, xkbEventBase, coreDevId, minKc, maxKc));
                        clientMapGen.put(clientId, mapGen);
                    }
                    getInputFocus(true);
                    try { Thread.sleep(MAP_SYNC_DELAY_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                for (int k = 0; k < kLen; k++) {
                    out.write(DesktopLogic.x11TestKeyEvent(xtestMajor, true, kcs[k]));
                    out.write(DesktopLogic.x11TestKeyEvent(xtestMajor, false, kcs[k]));
                }
                if (kLen > 0) {
                    out.flush();
                    getInputFocus(false);
                    long usedNs = System.nanoTime();
                    if (usedNs == 0L) usedNs = 1L;
                    for (int s = 0; s < slotCount; s++) {
                        if (touched[s]) slotUsedNs[s] = usedNs;
                    }
                }
            }
            return true;
        }

        void close() {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static final LinkedBlockingQueue<Job> QUEUE = new LinkedBlockingQueue<>();
    private static final Map<String, Conn> CONNS = new HashMap<>();
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger(0);
    private static volatile boolean workerStarted = false;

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

    static boolean isBusy() {
        return IN_FLIGHT.get() > 0;
    }

    static void submit(List<String> sockPaths, String text, Runnable onUnsupported) {
        if (sockPaths == null || sockPaths.isEmpty() || text == null || text.isEmpty()) {
            if (onUnsupported != null) onUnsupported.run();
            return;
        }
        ensureWorker();
        IN_FLIGHT.incrementAndGet();
        QUEUE.offer(new Job(sockPaths, text, onUnsupported));
    }

    static void closeSocket(String sockPath) {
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
            boolean ok = false;
            try {
                for (String path : job.sockPaths) {
                    if (tryType(path, job.text)) { ok = true; break; }
                }
            } finally {
                IN_FLIGHT.decrementAndGet();
            }
            if (!ok && job.onUnsupported != null) job.onUnsupported.run();
        }
    }

    private static boolean tryType(String path, String text) {
        for (int attempt = 0; attempt < 2; attempt++) {
            Conn c;
            synchronized (CONNS) { c = CONNS.get(path); }
            boolean fresh = false;
            try {
                if (c == null) {
                    c = new Conn(path);
                    fresh = true;
                    synchronized (CONNS) { CONNS.put(path, c); }
                }
                return c.typeText(text);
            } catch (IOException e) {
                closeSocket(path);
                if (fresh || attempt == 1) {
                    Log.d(TAG, "X11 IME unavailable on " + path + ": " + e.getMessage());
                    return false;
                }
            }
        }
        return false;
    }

    private static Reply readReplyAllowErr(InputStream in) throws IOException {
        byte[] pkt = new byte[32];
        while (true) {
            readFull(in, pkt, 32);
            int type = pkt[0] & 0x7f;
            if (type == 0) return null;
            if (type == 1) {
                int extra = u32(pkt, 4);
                if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                byte[] body = extra > 0 ? new byte[extra * 4] : new byte[0];
                if (body.length > 0) readFull(in, body, body.length);
                return new Reply(pkt, body);
            }
            if (type == 35) {
                int extra = u32(pkt, 4);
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
                int extra = u32(pkt, 4);
                if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                byte[] body = extra > 0 ? new byte[extra * 4] : new byte[0];
                if (body.length > 0) readFull(in, body, body.length);
                return new Reply(pkt, body);
            }
            if (type == 0) continue; /* X11 error packet (32 bytes) */
            if (type == 34 && mappingChanged != null) mappingChanged[0] = true; /* MappingNotify */
            if (type == 35) { /* GenericEvent (XGE) */
                int extra = u32(pkt, 4);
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

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static int u32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
            | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }
}
