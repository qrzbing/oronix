package today.honkai.oronix.x11;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM blocking X11 XDND v5 source client session over an X11 stream (zero Android dependencies).
 * Reuses {@link X11WireCodec} little-endian primitives and {@link DndLogic} XDND packet codecs.
 */
class XdndClientSession {
    interface TimeoutSetter {
        void setTimeoutMs(int ms) throws IOException;
    }

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final String[] FIXED_ATOMS = {
        "XdndAware", "XdndProxy", "XdndEnter", "XdndPosition", "XdndStatus",
        "XdndDrop", "XdndLeave", "XdndFinished", "XdndSelection", "XdndActionCopy",
        "XdndTypeList", "TARGETS", "TIMESTAMP", "ATOM", "INTEGER", "INCR",
        "_NET_WM_NAME", "WM_NAME", "WM_CLASS", "_NET_ACTIVE_WINDOW",
        "UTF8_STRING", "STRING"
    };

    private final InputStream in;
    private final OutputStream out;
    private final TimeoutSetter timeoutSetter;
    private final Deque<byte[]> pendingEvents = new ArrayDeque<>();
    private int seq;

    int ioTimeoutMs = 2000;
    int pollSliceMs = 200;
    int timestampTimeoutMs = 200;
    int statusTimeoutMs = 1000;
    int transferIdleMs = 3000;
    int transferMaxMs = 10000;

    XdndClientSession(InputStream in, OutputStream out, TimeoutSetter timeoutSetter) {
        this.in = in;
        this.out = out;
        this.timeoutSetter = timeoutSetter;
    }

    private static final class Reply {
        final byte[] hdr;
        final byte[] body;

        Reply(byte[] hdr, byte[] body) {
            this.hdr = hdr;
            this.body = body;
        }
    }

    static final class IncrTransfer implements Closeable {
        final int requestor;
        final int property;
        final int targetAtom;
        private final byte[] memBytes;
        private final InputStream stream;
        private final int maxBytes;
        private int offset;
        private boolean streamClosed;
        boolean eofSent;

        IncrTransfer(int requestor, int property, int targetAtom,
                     byte[] memBytes, InputStream stream, int maxBytes) {
            this.requestor = requestor;
            this.property = property;
            this.targetAtom = targetAtom;
            this.memBytes = memBytes;
            this.stream = stream;
            this.maxBytes = Math.max(0, maxBytes);
            this.streamClosed = (stream == null);
        }

        static IncrTransfer open(int requestor, int property, int targetAtom,
                                 DndLogic.PayloadEntry entry, int maxBytes) throws IOException {
            if (entry.bytes != null) {
                return new IncrTransfer(requestor, property, targetAtom, entry.bytes, null,
                    Math.min(entry.bytes.length, maxBytes));
            }
            return new IncrTransfer(requestor, property, targetAtom, null,
                entry.openStream(), maxBytes);
        }

        boolean isClosed() {
            return streamClosed;
        }

        /** Reads at most chunkSize bytes without buffering the full payload; returns null on EOF. */
        byte[] readNextChunk(int chunkSize) throws IOException {
            int rem = maxBytes - offset;
            if (rem <= 0 || chunkSize <= 0) {
                closeQuietly();
                return null;
            }
            int want = Math.min(chunkSize, rem);
            if (memBytes != null) {
                int avail = Math.min(want, memBytes.length - offset);
                if (avail <= 0) return null;
                byte[] slice = Arrays.copyOfRange(memBytes, offset, offset + avail);
                offset += avail;
                return slice;
            }
            if (streamClosed || stream == null) return null;
            byte[] buf = new byte[want];
            int got = 0;
            boolean hitEof = false;
            try {
                while (got < want) {
                    int r = stream.read(buf, got, want - got);
                    if (r < 0) {
                        hitEof = true;
                        break;
                    }
                    got += r;
                }
            } catch (IOException e) {
                closeQuietly();
                throw e;
            }
            if (got <= 0) {
                closeQuietly();
                return null;
            }
            offset += got;
            if (hitEof || offset >= maxBytes) {
                closeQuietly();
            }
            return got == buf.length ? buf : Arrays.copyOf(buf, got);
        }

        @Override
        public void close() throws IOException {
            if (streamClosed) return;
            streamClosed = true;
            if (stream != null) stream.close();
        }

        void closeQuietly() {
            try { close(); } catch (IOException ignored) {}
        }
    }

    boolean performDrop(String winTitle, String winAppId,
                        float viewX, float viewY, int viewW, int viewH,
                        List<DndLogic.PayloadEntry> entries) throws IOException {
        if (entries == null || entries.isEmpty()) return false;
        setTimeout(ioTimeoutMs);

        /* 1. X11 setup handshake */
        out.write(X11WireCodec.setupRequestLe());
        out.flush();
        byte[] shdr = new byte[8];
        readFull(shdr, 8);
        if (shdr[0] != 1) throw new IOException("X11 setup failed status=" + (shdr[0] & 0xff));
        int extra = X11WireCodec.getU16(shdr, 6) * 4;
        if (extra < 32 || extra > 1024 * 1024) throw new IOException("X11 setup size=" + extra);
        byte[] sbody = new byte[extra];
        readFull(sbody, extra);
        int ridBase = X11WireCodec.getU32(sbody, 4);
        int ridMask = X11WireCodec.getU32(sbody, 8);
        int vendorLen = X11WireCodec.getU16(sbody, 16);
        int maxReqUnits = X11WireCodec.getU16(sbody, 18);
        int maxReqBytes = maxReqUnits > 0 ? maxReqUnits * 4 : (65535 * 4);
        int numScreens = sbody[20] & 0xff;
        int numFormats = sbody[21] & 0xff;
        int screenOff = 32 + X11WireCodec.align4(vendorLen) + 8 * numFormats;
        if (numScreens < 1 || screenOff + 4 > sbody.length) {
            throw new IOException("Invalid X11 setup screen layout");
        }
        int rootWin = X11WireCodec.getU32(sbody, screenOff);
        int directLimit = Math.min(DndLogic.INCR_THRESHOLD_BYTES, Math.max(4096, maxReqBytes - 64));
        int incrChunk = Math.min(DndLogic.INCR_CHUNK_BYTES, directLimit);

        /* 2. Pipelined InternAtom for XDND/ICCCM/EWMH + payload MIMEs */
        LinkedHashSet<String> atomNames = new LinkedHashSet<>(Arrays.asList(FIXED_ATOMS));
        for (DndLogic.PayloadEntry e : entries) atomNames.add(e.mime);
        List<String> nameList = new ArrayList<>(atomNames);
        int[] internSeqs = new int[nameList.size()];
        for (int i = 0; i < nameList.size(); i++) {
            internSeqs[i] = sendReq(DndLogic.x11InternAtom(nameList.get(i), false));
        }
        out.flush();
        Map<String, Integer> atoms = new HashMap<>(nameList.size() * 2);
        for (int i = 0; i < nameList.size(); i++) {
            Reply r = readReplyForSeq(internSeqs[i]);
            if (r != null) atoms.put(nameList.get(i), X11WireCodec.getU32(r.hdr, 8));
        }

        int xdndAware = atom(atoms, "XdndAware");
        int xdndProxy = atom(atoms, "XdndProxy");
        int xdndEnter = atom(atoms, "XdndEnter");
        int xdndPos = atom(atoms, "XdndPosition");
        int xdndStatus = atom(atoms, "XdndStatus");
        int xdndDrop = atom(atoms, "XdndDrop");
        int xdndLeave = atom(atoms, "XdndLeave");
        int xdndFinished = atom(atoms, "XdndFinished");
        int xdndSelection = atom(atoms, "XdndSelection");
        int xdndActionCopy = atom(atoms, "XdndActionCopy");
        int xdndTypeList = atom(atoms, "XdndTypeList");
        int targetsAtom = atom(atoms, "TARGETS");
        int timestampAtom = atom(atoms, "TIMESTAMP");
        int atomAtom = atom(atoms, "ATOM");
        int integerAtom = atom(atoms, "INTEGER");
        int incrAtom = atom(atoms, "INCR");
        int netWmName = atom(atoms, "_NET_WM_NAME");
        int wmName = atom(atoms, "WM_NAME");
        int wmClass = atom(atoms, "WM_CLASS");
        int netActive = atom(atoms, "_NET_ACTIVE_WINDOW");
        if (xdndAware == 0 || xdndSelection == 0 || xdndEnter == 0 || xdndPos == 0 || xdndDrop == 0) {
            return false;
        }

        Map<Integer, DndLogic.PayloadEntry> targetToEntry = new LinkedHashMap<>();
        for (DndLogic.PayloadEntry e : entries) {
            int ma = atom(atoms, e.mime);
            if (ma != 0 && !targetToEntry.containsKey(ma)) targetToEntry.put(ma, e);
        }
        if (targetToEntry.isEmpty()) return false;
        int[] mimeAtoms = new int[targetToEntry.size()];
        int mi = 0;
        for (Integer ma : targetToEntry.keySet()) mimeAtoms[mi++] = ma;

        /* 3. Find best Viewable top-level window under root (no input-focus requirement) */
        int activeWin = getPropUint32(rootWin, netActive);
        int[] topWins = queryChildren(rootWin);
        if (topWins.length == 0) return false;

        int bestWin = 0, bestW = 0, bestH = 0, bestGeomX = 0, bestGeomY = 0, bestTopAware = 0;
        int bestScore = Integer.MIN_VALUE;
        for (int w : topWins) {
            int sAttr = sendReq(DndLogic.x11GetWindowAttributes(w));
            int sGeom = sendReq(DndLogic.x11GetGeometry(w));
            out.flush();
            Reply rAttr = readReplyForSeq(sAttr);
            Reply rGeom = readReplyForSeq(sGeom);
            if (rAttr == null || rGeom == null) continue;
            int mapState = rAttr.hdr[26] & 0xff;
            int winClass = X11WireCodec.getU16(rAttr.hdr, 12);
            if (mapState != 2 || winClass == 2) continue; /* Viewable InputOutput only */
            int cw = X11WireCodec.getU16(rGeom.hdr, 16);
            int ch = X11WireCodec.getU16(rGeom.hdr, 18);
            if (cw <= 1 || ch <= 1) continue;

            int sNetName = sendReq(DndLogic.x11GetProperty(w, netWmName, 0, 0, 256));
            int sWmName = sendReq(DndLogic.x11GetProperty(w, wmName, 0, 0, 256));
            int sClass = sendReq(DndLogic.x11GetProperty(w, wmClass, 0, 0, 64));
            int sAware = sendReq(DndLogic.x11GetProperty(w, xdndAware, 0, 0, 1));
            out.flush();
            String title = extractStringProp(readReplyForSeq(sNetName));
            String fallbackTitle = extractStringProp(readReplyForSeq(sWmName));
            if (title.isEmpty()) title = fallbackTitle;
            String[] clsPair = extractWmClass(readReplyForSeq(sClass));
            int awareVer = extractUint32Prop(readReplyForSeq(sAware));

            int score = DndLogic.scoreX11WindowMatch(
                winTitle, winAppId, viewW, viewH,
                title, clsPair[0], clsPair[1], cw, ch,
                w == activeWin, awareVer >= 3);
            if (score >= bestScore) { /* >= breaks ties toward topmost Z-order child */
                bestScore = score;
                bestWin = w;
                bestW = cw;
                bestH = ch;
                bestGeomX = X11WireCodec.getI16(rGeom.hdr, 12);
                bestGeomY = X11WireCodec.getI16(rGeom.hdr, 14);
                bestTopAware = awareVer;
            }
        }
        if (bestWin == 0) return false;

        /* 4. Project view coordinates to X11 root and resolve XdndAware + XdndProxy */
        int winRootX = bestGeomX, winRootY = bestGeomY;
        int sTrans = sendReq(DndLogic.x11TranslateCoordinates(bestWin, rootWin, 0, 0));
        out.flush();
        Reply rTrans = readReplyForSeq(sTrans);
        if (rTrans != null) {
            winRootX = X11WireCodec.getI16(rTrans.hdr, 12);
            winRootY = X11WireCodec.getI16(rTrans.hdr, 14);
        }
        int[] proj = DndLogic.projectViewToX11Root(viewX, viewY, viewW, viewH, winRootX, winRootY, bestW, bestH);
        int xRoot = proj[0], yRoot = proj[1], relX = proj[2], relY = proj[3];

        int awareWin = 0;
        int awareVer = 0;
        if (bestTopAware >= 3) {
            awareWin = bestWin;
            awareVer = bestTopAware;
        } else {
            int[] found = findDeepestAwareChild(bestWin, relX, relY, xdndAware);
            awareWin = found[0];
            awareVer = found[1];
        }
        if (awareWin == 0 || awareVer < 3) return false;
        int protoVer = Math.min(5, awareVer);

        int destWin = awareWin;
        int proxy = getPropUint32(awareWin, xdndProxy);
        if (proxy != 0 && proxy != awareWin) {
            int proxySelf = getPropUint32(proxy, xdndProxy);
            if (proxySelf == proxy) {
                int proxyAware = getPropUint32(proxy, xdndAware);
                if (proxyAware >= 3) protoVer = Math.min(5, proxyAware);
                destWin = proxy;
            }
        }

        /* 5. Create InputOnly source window, fetch ICCCM server timestamp, claim XdndSelection */
        int lowBit = ridMask != 0 ? (ridMask & -ridMask) : 1;
        int srcWin = ridBase | lowBit;
        sendReq(DndLogic.x11CreateInputOnlyWindow(srcWin, rootWin, 0, 0, 1, 1));
        List<IncrTransfer> activeIncrs = new ArrayList<>();
        try {
            int serverTime = fetchServerTimestamp(srcWin, xdndSelection, atomAtom);
            sendReq(DndLogic.x11SetSelectionOwner(srcWin, xdndSelection, serverTime));
            if (mimeAtoms.length > 3 && xdndTypeList != 0) {
                sendReq(DndLogic.x11ChangeProperty(srcWin, xdndTypeList, atomAtom, 32,
                    DndLogic.packInt32Array(mimeAtoms)));
            }

            /* 6. Send XdndEnter + XdndPosition */
            int[] enter = DndLogic.packXdndEnterData(srcWin, protoVer, mimeAtoms);
            sendReq(DndLogic.x11SendClientMessage(destWin, xdndEnter, awareWin,
                enter[0], enter[1], enter[2], enter[3], enter[4]));
            int packedPos = ((xRoot & 0xffff) << 16) | (yRoot & 0xffff);
            sendReq(DndLogic.x11SendClientMessage(destWin, xdndPos, awareWin,
                srcWin, 0, packedPos, serverTime, xdndActionCopy));
            out.flush();

            /* 7. Event loop: Phase 1 waits for XdndStatus (servicing early SelectionRequests) */
            setTimeout(pollSliceMs);
            boolean[] servedPayload = { false };
            DndLogic.XdndStatus status = null;
            long statusDeadline = nowMs() + statusTimeoutMs;
            while (nowMs() < statusDeadline) {
                byte[] ev = readEventOrTimeout();
                if (ev == null) continue;
                int evType = ev[0] & 0x7f;
                if (evType == 30) {
                    handleSelectionRequest(DndLogic.parseSelectionRequest(ev), xdndSelection, targetsAtom,
                        timestampAtom, atomAtom, integerAtom, incrAtom, mimeAtoms, targetToEntry,
                        directLimit, serverTime, activeIncrs, servedPayload);
                } else if (evType == 28) {
                    handlePropertyNotify(ev, activeIncrs, incrChunk, servedPayload);
                } else if (evType == 33) {
                    DndLogic.XdndStatus st = DndLogic.parseXdndStatus(ev, xdndStatus);
                    if (st != null) { status = st; break; }
                }
            }
            if (status == null || !status.accepted) {
                sendReq(DndLogic.x11SendClientMessage(destWin, xdndLeave, awareWin, srcWin, 0, 0, 0, 0));
                out.flush();
                return false;
            }

            /* Phase 2: Send XdndDrop and service SelectionRequests / INCR / XdndFinished */
            sendReq(DndLogic.x11SendClientMessage(destWin, xdndDrop, awareWin, srcWin, 0, serverTime, 0, 0));
            out.flush();

            long now = nowMs();
            long maxDeadline = now + transferMaxMs;
            long idleDeadline = now + transferIdleMs;
            boolean finished = false;
            boolean finishedOk = true;
            while (nowMs() < maxDeadline && nowMs() < idleDeadline) {
                byte[] ev = readEventOrTimeout();
                if (ev == null) continue;
                int evType = ev[0] & 0x7f;
                if (evType == 30) {
                    handleSelectionRequest(DndLogic.parseSelectionRequest(ev), xdndSelection, targetsAtom,
                        timestampAtom, atomAtom, integerAtom, incrAtom, mimeAtoms, targetToEntry,
                        directLimit, serverTime, activeIncrs, servedPayload);
                    idleDeadline = nowMs() + transferIdleMs;
                } else if (evType == 28) {
                    if (handlePropertyNotify(ev, activeIncrs, incrChunk, servedPayload)) {
                        idleDeadline = nowMs() + transferIdleMs;
                    }
                } else if (evType == 33) {
                    if ((ev[1] & 0xff) == 32 && X11WireCodec.getU32(ev, 8) == xdndFinished) {
                        finished = true;
                        int flags = X11WireCodec.getU32(ev, 16);
                        if (protoVer >= 5 && (flags & 1) == 0 && !servedPayload[0]) {
                            finishedOk = false;
                        }
                        break;
                    }
                } else if (evType == 29 && activeIncrs.isEmpty()) {
                    break; /* SelectionClear */
                }
            }
            return finished ? finishedOk : (servedPayload[0] && allIncrsDone(activeIncrs));
        } finally {
            for (IncrTransfer tr : activeIncrs) {
                tr.closeQuietly();
            }
            activeIncrs.clear();
            try {
                sendReq(DndLogic.x11DestroyWindow(srcWin));
                out.flush();
            } catch (IOException ignored) {}
        }
    }

    private int[] findDeepestAwareChild(int topWin, int relX, int relY, int xdndAware) throws IOException {
        int curWin = topWin, curX = relX, curY = relY;
        int foundWin = 0, foundVer = 0;
        for (int depth = 0; depth < 8; depth++) {
            int[] kids = queryChildren(curWin);
            if (kids.length == 0) break;
            int hitWin = 0, hitCx = 0, hitCy = 0;
            for (int i = kids.length - 1; i >= 0; i--) {
                int kid = kids[i];
                int sa = sendReq(DndLogic.x11GetWindowAttributes(kid));
                int sg = sendReq(DndLogic.x11GetGeometry(kid));
                out.flush();
                Reply ra = readReplyForSeq(sa);
                Reply rg = readReplyForSeq(sg);
                if (ra == null || rg == null || (ra.hdr[26] & 0xff) != 2) continue;
                int cx = X11WireCodec.getI16(rg.hdr, 12), cy = X11WireCodec.getI16(rg.hdr, 14);
                int cw = X11WireCodec.getU16(rg.hdr, 16), ch = X11WireCodec.getU16(rg.hdr, 18);
                if (curX >= cx && curX < cx + cw && curY >= cy && curY < cy + ch) {
                    hitWin = kid;
                    hitCx = cx;
                    hitCy = cy;
                    int ver = getPropUint32(kid, xdndAware);
                    if (ver >= 3) { foundWin = kid; foundVer = ver; }
                    break;
                }
            }
            if (hitWin == 0) break;
            curWin = hitWin;
            curX -= hitCx;
            curY -= hitCy;
        }
        if (foundWin != 0) return new int[] { foundWin, foundVer };

        /* Fallback: largest direct viewable XdndAware child if hit-test landed on a border */
        int[] direct = queryChildren(topWin);
        long bestArea = -1;
        for (int i = direct.length - 1; i >= 0; i--) {
            int kid = direct[i];
            int sa = sendReq(DndLogic.x11GetWindowAttributes(kid));
            int sg = sendReq(DndLogic.x11GetGeometry(kid));
            int sp = sendReq(DndLogic.x11GetProperty(kid, xdndAware, 0, 0, 1));
            out.flush();
            Reply ra = readReplyForSeq(sa);
            Reply rg = readReplyForSeq(sg);
            int ver = extractUint32Prop(readReplyForSeq(sp));
            if (ra == null || rg == null || (ra.hdr[26] & 0xff) != 2 || ver < 3) continue;
            long area = (long) X11WireCodec.getU16(rg.hdr, 16) * (long) X11WireCodec.getU16(rg.hdr, 18);
            if (area > bestArea) {
                bestArea = area;
                foundWin = kid;
                foundVer = ver;
            }
        }
        return new int[] { foundWin, foundVer };
    }

    private int fetchServerTimestamp(int srcWin, int propAtom, int typeAtom) throws IOException {
        /* ICCCM zero-length ChangeProperty yields an authoritative X11 server timestamp so Qt5 updates target_time. */
        sendReq(DndLogic.x11ChangeWindowEventMask(srcWin, DndLogic.PROPERTY_CHANGE_MASK));
        sendReq(DndLogic.x11ChangeProperty(srcWin, propAtom, typeAtom != 0 ? typeAtom : 4, 8, EMPTY_BYTES));
        out.flush();
        int serverTime = 0;
        long deadline = nowMs() + timestampTimeoutMs;
        while (true) {
            long rem = deadline - nowMs();
            if (rem <= 0) break;
            setTimeout((int) Math.max(1L, Math.min(rem, pollSliceMs)));
            byte[] ev = readWireEventOrTimeout();
            if (ev == null) continue;
            if ((ev[0] & 0x7f) == 28 && X11WireCodec.getU32(ev, 4) == srcWin) {
                serverTime = X11WireCodec.getU32(ev, 12);
                break;
            }
            pendingEvents.addLast(ev);
        }
        setTimeout(ioTimeoutMs);
        sendReq(DndLogic.x11ChangeWindowEventMask(srcWin, 0));
        return serverTime;
    }

    private void handleSelectionRequest(DndLogic.SelectionRequest req, int xdndSelection,
                                        int targetsAtom, int timestampAtom,
                                        int atomAtom, int integerAtom, int incrAtom,
                                        int[] mimeAtoms, Map<Integer, DndLogic.PayloadEntry> targetToEntry,
                                        int directLimit, int serverTime, List<IncrTransfer> activeIncrs,
                                        boolean[] servedPayload) throws IOException {
        if (req == null) return;
        if (req.selection != xdndSelection) {
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
            out.flush();
            return;
        }
        int prop = req.property != 0 ? req.property : req.target;
        if (req.target == targetsAtom) {
            int[] list = new int[2 + mimeAtoms.length];
            list[0] = targetsAtom;
            list[1] = timestampAtom;
            System.arraycopy(mimeAtoms, 0, list, 2, mimeAtoms.length);
            sendReq(DndLogic.x11ChangeProperty(req.requestor, prop, atomAtom, 32, DndLogic.packInt32Array(list)));
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
            out.flush();
            return;
        }
        if (req.target == timestampAtom) {
            int ts = serverTime != 0 ? serverTime : req.time;
            sendReq(DndLogic.x11ChangeProperty(req.requestor, prop, integerAtom, 32, DndLogic.packInt32Array(ts)));
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
            out.flush();
            return;
        }
        DndLogic.PayloadEntry entry = targetToEntry.get(req.target);
        if (entry == null) {
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
            out.flush();
            return;
        }
        long len = entry.byteLength();
        if (len < 0L || len > DndLogic.MAX_PAYLOAD_BYTES) {
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
            out.flush();
            return;
        }
        if (len <= directLimit) {
            byte[] data;
            try {
                data = entry.loadBytes(directLimit);
            } catch (IOException e) {
                data = null;
            }
            if (data == null) {
                sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                out.flush();
                return;
            }
            sendReq(DndLogic.x11ChangeProperty(req.requestor, prop, req.target, 8, data));
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
            out.flush();
            servedPayload[0] = true;
        } else {
            IncrTransfer tr;
            try {
                tr = IncrTransfer.open(req.requestor, prop, req.target, entry, DndLogic.MAX_PAYLOAD_BYTES);
            } catch (IOException e) {
                sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, 0, req.time));
                out.flush();
                return;
            }
            for (Iterator<IncrTransfer> it = activeIncrs.iterator(); it.hasNext(); ) {
                IncrTransfer old = it.next();
                if (old.requestor == req.requestor && old.property == prop) {
                    old.closeQuietly();
                    it.remove();
                }
            }
            activeIncrs.add(tr);
            sendReq(DndLogic.x11ChangeWindowEventMask(req.requestor, DndLogic.PROPERTY_CHANGE_MASK));
            sendReq(DndLogic.x11ChangeProperty(req.requestor, prop, incrAtom, 32, DndLogic.packInt32Array((int) len)));
            sendReq(DndLogic.x11SendSelectionNotify(req.requestor, req.selection, req.target, prop, req.time));
            out.flush();
        }
    }

    private boolean handlePropertyNotify(byte[] ev, List<IncrTransfer> activeIncrs,
                                         int incrChunk, boolean[] servedPayload) throws IOException {
        if ((ev[16] & 0xff) != 1 || activeIncrs.isEmpty()) return false; /* state == 1 (Deleted) */
        int win = X11WireCodec.getU32(ev, 4);
        int prop = X11WireCodec.getU32(ev, 8);
        Iterator<IncrTransfer> it = activeIncrs.iterator();
        while (it.hasNext()) {
            IncrTransfer tr = it.next();
            if (tr.requestor != win || tr.property != prop) continue;
            if (tr.eofSent) {
                tr.closeQuietly();
                it.remove();
                return true;
            }
            byte[] slice;
            try {
                slice = tr.readNextChunk(incrChunk);
            } catch (IOException e) {
                tr.closeQuietly();
                sendReq(DndLogic.x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, EMPTY_BYTES));
                out.flush();
                tr.eofSent = true;
                it.remove();
                return true;
            }
            if (slice != null && slice.length > 0) {
                sendReq(DndLogic.x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, slice));
                out.flush();
            } else {
                tr.closeQuietly();
                sendReq(DndLogic.x11ChangeProperty(tr.requestor, tr.property, tr.targetAtom, 8, EMPTY_BYTES));
                out.flush();
                tr.eofSent = true;
                servedPayload[0] = true;
            }
            return true;
        }
        return false;
    }

    private int[] queryChildren(int win) throws IOException {
        int s = sendReq(DndLogic.x11QueryTree(win));
        out.flush();
        Reply r = readReplyForSeq(s);
        if (r == null) return new int[0];
        int count = Math.min(X11WireCodec.getU16(r.hdr, 16), r.body.length / 4);
        int[] outIds = new int[count];
        for (int i = 0; i < count; i++) outIds[i] = X11WireCodec.getU32(r.body, i * 4);
        return outIds;
    }

    private int getPropUint32(int win, int propAtom) throws IOException {
        if (propAtom == 0) return 0;
        int s = sendReq(DndLogic.x11GetProperty(win, propAtom, 0, 0, 1));
        out.flush();
        return extractUint32Prop(readReplyForSeq(s));
    }

    private int sendReq(byte[] req) throws IOException {
        out.write(req);
        return ++seq;
    }

    private Reply readReplyForSeq(int expectedSeq) throws IOException {
        int want = expectedSeq & 0xffff;
        byte[] pkt = new byte[32];
        while (true) {
            readFull(pkt, 32);
            int type = pkt[0] & 0x7f;
            if (type == 0) {
                if (X11WireCodec.getU16(pkt, 2) == want) return null;
                continue;
            }
            if (type == 1) {
                int extra = X11WireCodec.getU32(pkt, 4);
                if (extra < 0 || extra > 65536) throw new IOException("X11 reply extra=" + extra);
                byte[] body = extra > 0 ? new byte[extra * 4] : EMPTY_BYTES;
                if (body.length > 0) readFull(body, body.length);
                if (X11WireCodec.getU16(pkt, 2) == want) return new Reply(Arrays.copyOf(pkt, 32), body);
                continue;
            }
            if (type == 35) {
                drainExtra(pkt);
                continue;
            }
            pendingEvents.addLast(Arrays.copyOf(pkt, 32));
        }
    }

    private byte[] readEventOrTimeout() throws IOException {
        if (!pendingEvents.isEmpty()) return pendingEvents.removeFirst();
        return readWireEventOrTimeout();
    }

    private byte[] readWireEventOrTimeout() throws IOException {
        byte[] pkt = new byte[32];
        while (true) {
            int first;
            try {
                first = in.read(pkt, 0, 32);
            } catch (IOException e) {
                if (DndLogic.isReadTimeout(e)) return null;
                throw e;
            }
            if (first <= 0) throw new IOException("X11 socket EOF");
            if (first < 32) readFull(pkt, first, 32 - first);
            int type = pkt[0] & 0x7f;
            if (type == 0) continue;
            if (type == 1 || type == 35) {
                drainExtra(pkt);
                continue;
            }
            return pkt;
        }
    }

    private void drainExtra(byte[] pkt) throws IOException {
        int extra = X11WireCodec.getU32(pkt, 4);
        if (extra < 0 || extra > 65536) throw new IOException("X11 packet extra=" + extra);
        if (extra > 0) readFull(new byte[extra * 4], extra * 4);
    }

    private void readFull(byte[] buf, int n) throws IOException {
        readFull(buf, 0, n);
    }

    private static boolean allIncrsDone(List<IncrTransfer> activeIncrs) {
        for (IncrTransfer tr : activeIncrs) {
            if (!tr.eofSent) return false;
        }
        return true;
    }

    private void readFull(byte[] buf, int off, int n) throws IOException {
        int got = 0;
        int retries = 0;
        while (got < n) {
            int r;
            try {
                r = in.read(buf, off + got, n - got);
            } catch (IOException e) {
                if (DndLogic.isReadTimeout(e) && (off + got) > 0 && ++retries <= 10) continue; /* finish partial packet without desync */
                throw e;
            }
            if (r <= 0) throw new IOException("X11 socket EOF");
            got += r;
            retries = 0;
        }
    }

    private void setTimeout(int ms) throws IOException {
        if (timeoutSetter != null) timeoutSetter.setTimeoutMs(ms);
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private static int atom(Map<String, Integer> map, String name) {
        Integer v = map.get(name);
        return v != null ? v : 0;
    }

    private static int extractUint32Prop(Reply r) {
        if (r == null || (r.hdr[1] & 0xff) != 32 || X11WireCodec.getU32(r.hdr, 16) < 1 || r.body.length < 4) return 0;
        return X11WireCodec.getU32(r.body, 0);
    }

    private static String extractStringProp(Reply r) {
        if (r == null || (r.hdr[1] & 0xff) != 8) return "";
        int n = Math.min(X11WireCodec.getU32(r.hdr, 16), r.body.length);
        while (n > 0 && r.body[n - 1] == 0) n--;
        return n > 0 ? new String(r.body, 0, n, StandardCharsets.UTF_8) : "";
    }

    private static String[] extractWmClass(Reply r) {
        if (r == null || (r.hdr[1] & 0xff) != 8) return new String[] { "", "" };
        int n = Math.min(X11WireCodec.getU32(r.hdr, 16), r.body.length);
        int nul1 = -1;
        for (int i = 0; i < n; i++) {
            if (r.body[i] == 0) { nul1 = i; break; }
        }
        if (nul1 < 0) return new String[] { new String(r.body, 0, n, StandardCharsets.UTF_8), "" };
        String inst = new String(r.body, 0, nul1, StandardCharsets.UTF_8);
        int start2 = nul1 + 1;
        int nul2 = n;
        for (int i = start2; i < n; i++) {
            if (r.body[i] == 0) { nul2 = i; break; }
        }
        String cls = start2 < nul2 ? new String(r.body, start2, nul2 - start2, StandardCharsets.UTF_8) : "";
        return new String[] { inst, cls };
    }
}
