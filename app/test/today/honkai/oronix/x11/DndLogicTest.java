package today.honkai.oronix.x11;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

public final class DndLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        testMimeAndClassification();
        testUriAndFilenames();
        testPayloadBuilders();
        testX11WireBuildersAndParsers();
        testWindowScoringAndProjection();
        testEndToEndXdndHandshake();
        testEndToEndXdndProxyAndChildWalk();
        testEndToEndXdndRejectAndTimeout();
        testEndToEndXdndIncrLargeFile();
        testStreamingIncrUnitAndCleanup();
        testTopLevelXdndClientSessionAndWireCodecReuse();
        System.out.println("DndLogicTest: all tests passed");
    }

    private static void testMimeAndClassification() {
        /* normalizeMime */
        check("".equals(DndLogic.normalizeMime(null)), "null mime");
        check("image/jpeg".equals(DndLogic.normalizeMime("  IMAGE/JPG ; quality=90 ")), "jpg->jpeg");
        check("text/plain".equals(DndLogic.normalizeMime("Text/Plain; charset=utf-8")), "strip params");
        check("text/html".equals(DndLogic.normalizeMime("text/html; charset=UTF-8")), "html strip");

        /* shouldAcceptDragStart */
        check(DndLogic.shouldAcceptDragStart(null), "null accepted (OEM permissive)");
        check(DndLogic.shouldAcceptDragStart(new String[0]), "empty accepted");
        check(DndLogic.shouldAcceptDragStart(new String[] { null, "  " }), "blank accepted");
        check(!DndLogic.shouldAcceptDragStart(new String[] { "application/vnd.android.activity" }), "activity rejected");
        check(!DndLogic.shouldAcceptDragStart(new String[] {
            "application/vnd.android.shortcut", "application/vnd.android.task", "text/vnd.android.intent"
        }), "all android-internal rejected");
        check(DndLogic.shouldAcceptDragStart(new String[] {
            "application/vnd.android.activity", "image/png"
        }), "activity + image accepted");
        check(DndLogic.shouldAcceptDragStart(new String[] {
            "text/vnd.android.intent", "text/plain"
        }), "intent + text/plain accepted");
        check(DndLogic.shouldAcceptDragStart(new String[] { "application/pdf" }), "pdf accepted");

        /* inferHoverMimes */
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files" },
            DndLogic.inferHoverMimes(null)), "null -> file offers");
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files" },
            DndLogic.inferHoverMimes(new String[0])), "empty -> file offers");
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files" },
            DndLogic.inferHoverMimes(new String[] { "*/*" })), "wildcard -> file offers");
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files" },
            DndLogic.inferHoverMimes(new String[] { "application/pdf" })), "pdf -> file offers");
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files" },
            DndLogic.inferHoverMimes(new String[] { "image/*" })), "image/* omits wildcard image");
        check(Arrays.equals(
            new String[] { "text/uri-list", "x-special/gnome-copied-files", "image/jpeg" },
            DndLogic.inferHoverMimes(new String[] { "IMAGE/JPG", "image/jpeg" })), "image/jpg normalized & deduped");
        check(Arrays.equals(
            new String[] {
                "text/uri-list", "x-special/gnome-copied-files", "image/png",
                "text/plain;charset=utf-8", "text/plain"
            },
            DndLogic.inferHoverMimes(new String[] { "image/png", "text/plain; charset=utf-8" })),
            "image + text/plain");
        check(Arrays.equals(
            new String[] { "text/plain;charset=utf-8", "UTF8_STRING", "text/plain" },
            DndLogic.inferHoverMimes(new String[] { "text/plain" })), "text/plain only");
        check(Arrays.equals(
            new String[] { "text/html", "text/plain;charset=utf-8", "UTF8_STRING", "text/plain" },
            DndLogic.inferHoverMimes(new String[] { "text/html", "text/plain" })), "html + plain");
        check(Arrays.equals(
            new String[] { "text/uri-list", "text/plain;charset=utf-8", "UTF8_STRING", "text/plain" },
            DndLogic.inferHoverMimes(new String[] { "text/uri-list" })), "text/uri-list kept");

        /* Cap at 16 entries */
        String[] many = new String[24];
        for (int i = 0; i < 24; i++) many[i] = "image/x-fmt" + i;
        check(DndLogic.inferHoverMimes(many).length == 16, "hover mimes capped at 16");

        /* isFileManagerTarget */
        check(DndLogic.isFileManagerTarget("org.kde.dolphin", "Downloads — Dolphin"), "dolphin appId");
        check(DndLogic.isFileManagerTarget("org.gnome.Nautilus.desktop", "Files"), "nautilus desktop appId");
        check(DndLogic.isFileManagerTarget("Thunar", "user - Thunar"), "thunar");
        check(DndLogic.isFileManagerTarget("", "Downloads — Dolphin"), "dolphin title fallback");
        check(!DndLogic.isFileManagerTarget("wps", "Doc1.docx - WPS Writer"), "wps is not file manager");
        check(!DndLogic.isFileManagerTarget("code", "project - Visual Studio Code"), "vscode is not file manager");
    }

    private static void testUriAndFilenames() {
        List<String> paths = Arrays.asList(
            "/home/user/My Report 100% #1.pdf",
            "/home/user/测试 图片.png"
        );
        String uriList = DndLogic.formatUriList(paths);
        check(uriList.equals(
            "file:///home/user/My%20Report%20100%25%20%231.pdf\r\n"
            + "file:///home/user/%E6%B5%8B%E8%AF%95%20%E5%9B%BE%E7%89%87.png\r\n"),
            "uriList: " + uriList);

        String gnome = DndLogic.formatGnomeCopiedFiles(paths);
        check(gnome.equals(
            "copy\nfile:///home/user/My%20Report%20100%25%20%231.pdf\n"
            + "file:///home/user/%E6%B5%8B%E8%AF%95%20%E5%9B%BE%E7%89%87.png"),
            "gnome: " + gnome);
        check("".equals(DndLogic.formatUriList(Collections.emptyList())), "empty uri list");
        check("".equals(DndLogic.formatGnomeCopiedFiles(Collections.emptyList())), "empty gnome list");

        /* ensureFileExtension */
        check("photo.png".equals(DndLogic.ensureFileExtension("photo.png", "image/jpeg", null, "drop")),
            "keeps existing ext");
        check("archive.tar.gz".equals(DndLogic.ensureFileExtension("archive.tar.gz", "application/zip", null, "drop")),
            "keeps compound ext");
        check("IMG_001.jpg".equals(DndLogic.ensureFileExtension("IMG_001", "IMAGE/JPG", null, "drop")),
            "appends builtin jpg");
        check("doc.pdf".equals(DndLogic.ensureFileExtension("/tmp/evil/../doc", "application/pdf", null, "drop")),
            "sanitizes path and appends pdf");
        check("drop.webp".equals(DndLogic.ensureFileExtension("..", "image/webp", null, "drop")),
            "fallback stem + builtin webp");
        check(".bashrc.txt".equals(DndLogic.ensureFileExtension(".bashrc", "text/plain", null, "drop")),
            "dotfile has no plausible ext -> appends .txt");
        check(".hidden".equals(DndLogic.ensureFileExtension(".hidden", "application/octet-stream", null, "drop")),
            "dotfile with unknown mime kept");
        check("trailing.pdf".equals(DndLogic.ensureFileExtension("trailing.", "application/pdf", null, "drop")),
            "trailing dot not plausible ext");
        check("my.weird ext.png".equals(DndLogic.ensureFileExtension("my.weird ext", "image/png", null, "drop")),
            "non-alnum after dot appends ext");
        check("custom.docx".equals(DndLogic.ensureFileExtension(
            "custom", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            m -> m.contains("wordprocessingml") ? ".DOCX" : null, "drop")),
            "custom extFromMime resolver");
        check("longext.12345678901.txt".equals(DndLogic.ensureFileExtension(
            "longext.12345678901", "text/plain", null, "drop")),
            ">10 chars after dot is not plausible ext");
    }

    private static void testPayloadBuilders() {
        File fakeImg = new File("/tmp/sample.jpg");
        List<DndLogic.PayloadEntry> fp = DndLogic.buildFileDropPayloads(
            Collections.singletonList("/tmp/sample.jpg"), fakeImg, "IMAGE/JPG");
        check(fp.size() == 3, "file drop with single image has 3 entries");
        check("text/uri-list".equals(fp.get(0).mime) && fp.get(0).bytes != null && fp.get(0).file == null, "uri-list");
        check("x-special/gnome-copied-files".equals(fp.get(1).mime), "gnome copied files");
        check("image/jpeg".equals(fp.get(2).mime) && fakeImg.equals(fp.get(2).file) && fp.get(2).bytes == null,
            "normalized image file entry");

        List<DndLogic.PayloadEntry> fpNoImg = DndLogic.buildFileDropPayloads(
            Arrays.asList("/a/1.pdf", "/a/2.pdf"), null, null);
        check(fpNoImg.size() == 2, "multi-file drop has 2 entries");

        List<DndLogic.PayloadEntry> tp = DndLogic.buildTextDropPayloads("Hello 世界", "<b>Hello</b>");
        check(tp.size() == 5, "text + html has 5 entries");
        check("text/plain;charset=utf-8".equals(tp.get(0).mime), "tp[0]");
        check("UTF8_STRING".equals(tp.get(1).mime), "tp[1]");
        check("text/plain".equals(tp.get(2).mime), "tp[2]");
        check("STRING".equals(tp.get(3).mime), "tp[3]");
        check("text/html".equals(tp.get(4).mime), "tp[4]");
        check("Hello 世界".equals(new String(tp.get(0).bytes, StandardCharsets.UTF_8)), "utf8 bytes");

        List<DndLogic.PayloadEntry> tpPlain = DndLogic.buildTextDropPayloads("abc", "");
        check(tpPlain.size() == 4, "plain-only has 4 entries");
    }

    private static void testX11WireBuildersAndParsers() {
        /* InternAtom */
        byte[] ia = DndLogic.x11InternAtom("XdndAware", false);
        check(ia.length == 20, "InternAtom padded length: " + ia.length);
        check(ia[0] == 16 && ia[1] == 0 && DndLogic.u16(ia, 2) == 5 && DndLogic.u16(ia, 4) == 9, "InternAtom hdr");
        check("XdndAware".equals(new String(ia, 8, 9, StandardCharsets.ISO_8859_1)), "InternAtom name");
        byte[] iaOnly = DndLogic.x11InternAtom("ATOM", true);
        check(iaOnly.length == 12 && iaOnly[1] == 1 && DndLogic.u16(iaOnly, 2) == 3, "InternAtom onlyIfExists");

        /* CreateWindow InputOnly */
        byte[] cw = DndLogic.x11CreateInputOnlyWindow(0x02000001, 0x00000042, 10, 20, 1, 1);
        check(cw.length == 32 && cw[0] == 1 && cw[1] == 0 && DndLogic.u16(cw, 2) == 8, "CreateWindow hdr");
        check(DndLogic.u32(cw, 4) == 0x02000001 && DndLogic.u32(cw, 8) == 0x00000042, "CreateWindow ids");
        check(DndLogic.u16(cw, 12) == 10 && DndLogic.u16(cw, 14) == 20, "CreateWindow xy");
        check(DndLogic.u16(cw, 16) == 1 && DndLogic.u16(cw, 18) == 1 && DndLogic.u16(cw, 22) == 2, "InputOnly class");

        /* ChangeProperty padding */
        byte[] cp5 = DndLogic.x11ChangeProperty(0x10, 0x20, 0x30, 8, "hello".getBytes(StandardCharsets.UTF_8));
        check(cp5.length == 32 && cp5[0] == 18 && DndLogic.u16(cp5, 2) == 8, "ChangeProperty 5B padded to 8B");
        check(cp5[16] == 8 && DndLogic.u32(cp5, 20) == 5, "ChangeProperty format=8 count=5");
        check(cp5[29] == 0 && cp5[30] == 0 && cp5[31] == 0, "ChangeProperty zero pad");
        byte[] cp32 = DndLogic.x11ChangeProperty(0x10, 0x20, 4, 32, DndLogic.packInt32Array(101, 102));
        check(cp32.length == 32 && cp32[16] == 32 && DndLogic.u32(cp32, 20) == 2, "ChangeProperty format=32 count=2");
        check(DndLogic.u32(cp32, 24) == 101 && DndLogic.u32(cp32, 28) == 102, "ChangeProperty int32 payload");

        /* XdndEnter <= 3 and > 3 types */
        int[] e3 = DndLogic.packXdndEnterData(0x500, 5, new int[] { 10, 20, 30 });
        check(e3[0] == 0x500 && e3[1] == (5 << 24) && e3[2] == 10 && e3[3] == 20 && e3[4] == 30, "XdndEnter <=3");
        int[] e5 = DndLogic.packXdndEnterData(0x500, 5, new int[] { 10, 20, 30, 40, 50 });
        check(e5[0] == 0x500 && e5[1] == ((5 << 24) | 1) && e5[2] == 10 && e5[3] == 20 && e5[4] == 30, "XdndEnter >3");

        /* ClientMessage XdndPosition packed coordinates */
        int packed = ((640 & 0xffff) << 16) | (480 & 0xffff);
        byte[] cm = DndLogic.x11SendClientMessage(0x900, 301, 0x800, 0x500, 0, packed, 0, 309);
        check(cm.length == 44 && cm[0] == 25 && DndLogic.u32(cm, 4) == 0x900, "SendEvent dest=proxy");
        check(cm[12] == 33 && cm[13] == 32 && DndLogic.u32(cm, 16) == 0x800 && DndLogic.u32(cm, 20) == 301, "CM hdr");
        check(DndLogic.u32(cm, 32) == packed && DndLogic.u32(cm, 40) == 309, "XdndPosition coords+action");

        /* SelectionNotify */
        byte[] sn = DndLogic.x11SendSelectionNotify(0x700, 401, 402, 403, 999);
        check(sn.length == 44 && sn[0] == 25 && DndLogic.u32(sn, 4) == 0x700 && sn[12] == 31, "SelectionNotify hdr");
        check(DndLogic.u32(sn, 16) == 999 && DndLogic.u32(sn, 20) == 0x700
            && DndLogic.u32(sn, 24) == 401 && DndLogic.u32(sn, 28) == 402 && DndLogic.u32(sn, 32) == 403,
            "SelectionNotify fields");

        /* XdndStatus parsing (with SendEvent 0x80 high bit set) */
        byte[] stPkt = new byte[32];
        stPkt[0] = (byte) (33 | 0x80);
        stPkt[1] = 32;
        DndLogic.putU32(stPkt, 8, 505);
        DndLogic.putU32(stPkt, 12, 0x800);
        DndLogic.putU32(stPkt, 16, 3);
        DndLogic.putU32(stPkt, 28, 309);
        DndLogic.XdndStatus st = DndLogic.parseXdndStatus(stPkt, 505);
        check(st != null && st.targetWin == 0x800 && st.accepted && st.flags == 3 && st.actionAtom == 309,
            "parseXdndStatus accepted");
        check(DndLogic.parseXdndStatus(stPkt, 999) == null, "parseXdndStatus wrong atom");

        /* SelectionRequest parsing */
        byte[] srPkt = new byte[32];
        srPkt[0] = 30;
        DndLogic.putU32(srPkt, 4, 1234);
        DndLogic.putU32(srPkt, 8, 0x500);
        DndLogic.putU32(srPkt, 12, 0x800);
        DndLogic.putU32(srPkt, 16, 401);
        DndLogic.putU32(srPkt, 20, 402);
        DndLogic.putU32(srPkt, 24, 403);
        DndLogic.SelectionRequest sr = DndLogic.parseSelectionRequest(srPkt);
        check(sr != null && sr.time == 1234 && sr.owner == 0x500 && sr.requestor == 0x800
            && sr.selection == 401 && sr.target == 402 && sr.property == 403, "parseSelectionRequest");
    }

    private static void testWindowScoringAndProjection() {
        int sWpsUnfocused = DndLogic.scoreX11WindowMatch(
            "Doc1.docx - WPS Writer", "wps", 1200, 800,
            "Doc1.docx - WPS Writer", "wps", "Wps", 1200, 800, false, true);
        int sOtherActive = DndLogic.scoreX11WindowMatch(
            "Doc1.docx - WPS Writer", "wps", 1200, 800,
            "Terminal", "xterm", "XTerm", 1200, 800, true, true);
        int sDummy = DndLogic.scoreX11WindowMatch(
            "Doc1.docx - WPS Writer", "wps", 1200, 800,
            "Doc1.docx - WPS Writer", "wps", "Wps", 1, 1, true, true);
        check(sWpsUnfocused > sOtherActive, "unfocused WPS beats active unrelated window");
        check(sDummy < 0, "1x1 dummy rejected");

        int sNautilus = DndLogic.scoreX11WindowMatch(
            "", "org.gnome.Nautilus", 2400, 1600,
            "Downloads", "nautilus", "Nautilus", 1200, 800, false, true);
        int sOther = DndLogic.scoreX11WindowMatch(
            "", "org.gnome.Nautilus", 2400, 1600,
            "Other", "other", "Other", 1200, 800, true, true);
        check(sNautilus > sOther, "reverse-DNS appId tail matches WM_CLASS");

        int[] p1 = DndLogic.projectViewToX11Root(1200f, 800f, 2400, 1600, 100, 200, 1200, 800);
        check(Arrays.equals(p1, new int[] { 700, 600, 600, 400 }), "scaled projection: " + Arrays.toString(p1));
        int[] pClamp = DndLogic.projectViewToX11Root(-20f, 9999f, 1000, 1000, 50, 60, 400, 300);
        check(Arrays.equals(pClamp, new int[] { 50, 359, 0, 299 }), "clamped projection: " + Arrays.toString(pClamp));
        int[] pZeroView = DndLogic.projectViewToX11Root(Float.NaN, 10f, 0, 0, 10, 20, 200, 100);
        check(Arrays.equals(pZeroView, new int[] { 110, 70, 100, 50 }), "fallback center projection");
    }

    /* ---------------- Mock X11 Server for End-to-End XDND Tests ---------------- */

    private static final class MockWindow {
        final int id;
        final int parent;
        int x, y, w, h;
        int rootX, rootY;
        int mapState = 2; /* IsViewable */
        int winClass = 1; /* InputOutput */
        int eventMask = 0;
        final Map<Integer, PropVal> props = new HashMap<>();
        final List<Integer> children = new ArrayList<>();

        MockWindow(int id, int parent, int x, int y, int w, int h) {
            this.id = id;
            this.parent = parent;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.rootX = x;
            this.rootY = y;
        }
    }

    private static final class PropVal {
        final int type;
        final int format;
        final byte[] data;

        PropVal(int type, int format, byte[] data) {
            this.type = type;
            this.format = format;
            this.data = data;
        }
    }

    private enum MockBehavior {
        ACCEPT_WITH_EARLY_REQ,
        REJECT_STATUS,
        TIMEOUT_STATUS,
        INCR_TRANSFER,
        INCR_STALL_AFTER_FIRST_CHUNK
    }

    private static final class MockX11Server implements AutoCloseable {
        final ServerSocket server;
        final int rootWin = 0x100;
        final int ridBase = 0x04000000;
        final int ridMask = 0x001fffff;
        final Map<String, Integer> atoms = new LinkedHashMap<>();
        final Map<Integer, String> atomNames = new HashMap<>();
        final Map<Integer, MockWindow> windows = new HashMap<>();
        final List<String> trace = new CopyOnWriteArrayList<>();
        final ByteArrayOutputStream incrReceived = new ByteArrayOutputStream();
        final List<Integer> incrChunkSizes = new CopyOnWriteArrayList<>();
        int nextAtom = 100;
        MockBehavior behavior = MockBehavior.ACCEPT_WITH_EARLY_REQ;
        int targetRequestorWin;
        String incrTargetMime;
        boolean emitTimestampPropertyNotify = true;
        int mockServerTime = 0x12345678;
        volatile byte[] lastUriListReceived;
        volatile int[] lastTargetsReceived;
        volatile int lastUnknownNotifyProp = -1;
        volatile int lastSelectionOwnerTime = -1;
        volatile int lastPositionTime = -1;
        volatile int lastDropTime = -1;
        volatile int lastTimestampPropVal = -1;
        volatile int lastEnterDestWin;
        volatile int lastEnterTargetWin;
        volatile boolean sawTypeListProp;
        volatile boolean sawPropertyChangeMask;
        volatile boolean sawClearSrcEventMask;
        volatile boolean sawDestroySrcWin;
        volatile Throwable serverError;
        Thread thread;

        MockX11Server() throws IOException {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            windows.put(rootWin, new MockWindow(rootWin, 0, 0, 0, 1920, 1080));
        }

        int intern(String name) {
            Integer existing = atoms.get(name);
            if (existing != null) return existing;
            int id = nextAtom++;
            atoms.put(name, id);
            atomNames.put(id, name);
            return id;
        }

        MockWindow addWindow(int id, int parentId, int x, int y, int w, int h) {
            MockWindow mw = new MockWindow(id, parentId, x, y, w, h);
            MockWindow par = windows.get(parentId);
            if (par != null) {
                par.children.add(id);
                mw.rootX = par.rootX + x;
                mw.rootY = par.rootY + y;
            }
            windows.put(id, mw);
            return mw;
        }

        void setPropString(int winId, String atomName, String val) {
            int a = intern(atomName);
            windows.get(winId).props.put(a, new PropVal(intern("UTF8_STRING"), 8, val.getBytes(StandardCharsets.UTF_8)));
        }

        void setPropWmClass(int winId, String inst, String cls) {
            byte[] b = (inst + "\0" + cls + "\0").getBytes(StandardCharsets.UTF_8);
            windows.get(winId).props.put(intern("WM_CLASS"), new PropVal(intern("STRING"), 8, b));
        }

        void setPropUint32(int winId, String atomName, int val) {
            int a = intern(atomName);
            windows.get(winId).props.put(a, new PropVal(intern("ATOM"), 32, DndLogic.packInt32Array(val)));
        }

        void start() {
            thread = new Thread(this::serve, "MockX11Server");
            thread.setDaemon(true);
            thread.start();
        }

        private void serve() {
            try (Socket sock = server.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();

                /* Read 12-byte setup */
                byte[] setup = readExact(in, 12);
                if (setup[0] != 'l' || DndLogic.u16(setup, 2) != 11) {
                    throw new IOException("Bad setup header");
                }
                /* Non-4-aligned vendor ("OronixMock", len 10 -> align4 12) + 2 formats (16B) to test screen offset! */
                byte[] vendor = "OronixMock".getBytes(StandardCharsets.ISO_8859_1);
                int numFormats = 2;
                int screenOff = 32 + DndLogic.align4(vendor.length) + 8 * numFormats;
                byte[] body = new byte[screenOff + 40];
                DndLogic.putU32(body, 4, ridBase);
                DndLogic.putU32(body, 8, ridMask);
                DndLogic.putU16(body, 16, vendor.length);
                DndLogic.putU16(body, 18, 65535); /* max_request_length = 256 KiB */
                body[20] = 1; /* 1 screen */
                body[21] = (byte) numFormats;
                body[26] = 8;
                body[27] = (byte) 255;
                System.arraycopy(vendor, 0, body, 32, vendor.length);
                DndLogic.putU32(body, screenOff, rootWin);
                byte[] shdr = new byte[8];
                shdr[0] = 1;
                DndLogic.putU16(shdr, 2, 11);
                DndLogic.putU16(shdr, 6, body.length / 4);
                out.write(shdr);
                out.write(body);
                out.flush();

                int seq = 0;
                int srcWin = 0;
                int dropStep = 0;
                boolean incrActive = false;
                int incrProp = intern("ORONIX_INCR_PROP");

                while (true) {
                    byte[] rh = readExactOrEof(in, 4);
                    if (rh == null) break;
                    int op = rh[0] & 0xff;
                    int words = DndLogic.u16(rh, 2);
                    byte[] req = new byte[words * 4];
                    System.arraycopy(rh, 0, req, 0, 4);
                    if (req.length > 4) readExactInto(in, req, 4, req.length - 4);
                    seq++;

                    switch (op) {
                        case 16: { /* InternAtom */
                            int nlen = DndLogic.u16(req, 4);
                            String name = new String(req, 8, nlen, StandardCharsets.ISO_8859_1);
                            int a = intern(name);
                            byte[] rep = new byte[32];
                            rep[0] = 1;
                            DndLogic.putU16(rep, 2, seq);
                            DndLogic.putU32(rep, 8, a);
                            out.write(rep);
                            out.flush();
                            break;
                        }
                        case 15: { /* QueryTree */
                            int w = DndLogic.u32(req, 4);
                            MockWindow mw = windows.get(w);
                            int[] kids = mw != null ? mw.children.stream().mapToInt(Integer::intValue).toArray() : new int[0];
                            byte[] rep = new byte[32 + kids.length * 4];
                            rep[0] = 1;
                            DndLogic.putU16(rep, 2, seq);
                            DndLogic.putU32(rep, 4, kids.length);
                            DndLogic.putU32(rep, 8, rootWin);
                            DndLogic.putU32(rep, 12, mw != null ? mw.parent : 0);
                            DndLogic.putU16(rep, 16, kids.length);
                            for (int i = 0; i < kids.length; i++) DndLogic.putU32(rep, 32 + i * 4, kids[i]);
                            out.write(rep);
                            out.flush();
                            break;
                        }
                        case 3: { /* GetWindowAttributes */
                            int w = DndLogic.u32(req, 4);
                            MockWindow mw = windows.get(w);
                            if (mw == null) {
                                sendError(out, 3, seq);
                            } else {
                                byte[] rep = new byte[44];
                                rep[0] = 1;
                                DndLogic.putU16(rep, 2, seq);
                                DndLogic.putU32(rep, 4, 3);
                                DndLogic.putU16(rep, 12, mw.winClass);
                                rep[26] = (byte) mw.mapState;
                                out.write(rep);
                                out.flush();
                            }
                            break;
                        }
                        case 14: { /* GetGeometry */
                            int w = DndLogic.u32(req, 4);
                            MockWindow mw = windows.get(w);
                            if (mw == null) {
                                sendError(out, 9, seq);
                            } else {
                                byte[] rep = new byte[32];
                                rep[0] = 1;
                                DndLogic.putU16(rep, 2, seq);
                                DndLogic.putU32(rep, 8, rootWin);
                                DndLogic.putU16(rep, 12, mw.x);
                                DndLogic.putU16(rep, 14, mw.y);
                                DndLogic.putU16(rep, 16, mw.w);
                                DndLogic.putU16(rep, 18, mw.h);
                                out.write(rep);
                                out.flush();
                            }
                            break;
                        }
                        case 40: { /* TranslateCoordinates */
                            int src = DndLogic.u32(req, 4);
                            MockWindow mw = windows.get(src);
                            byte[] rep = new byte[32];
                            rep[0] = 1;
                            rep[1] = 1; /* sameScreen */
                            DndLogic.putU16(rep, 2, seq);
                            if (mw != null) {
                                DndLogic.putU16(rep, 12, mw.rootX + DndLogic.i16(req, 12));
                                DndLogic.putU16(rep, 14, mw.rootY + DndLogic.i16(req, 14));
                            }
                            out.write(rep);
                            out.flush();
                            break;
                        }
                        case 20: { /* GetProperty */
                            int w = DndLogic.u32(req, 4);
                            int prop = DndLogic.u32(req, 8);
                            MockWindow mw = windows.get(w);
                            PropVal pv = mw != null ? mw.props.get(prop) : null;
                            if (pv == null) {
                                byte[] rep = new byte[32];
                                rep[0] = 1;
                                DndLogic.putU16(rep, 2, seq);
                                out.write(rep);
                                out.flush();
                            } else {
                                int padded = DndLogic.align4(pv.data.length);
                                byte[] rep = new byte[32 + padded];
                                rep[0] = 1;
                                rep[1] = (byte) pv.format;
                                DndLogic.putU16(rep, 2, seq);
                                DndLogic.putU32(rep, 4, padded / 4);
                                DndLogic.putU32(rep, 8, pv.type);
                                DndLogic.putU32(rep, 16, pv.data.length / (pv.format / 8));
                                System.arraycopy(pv.data, 0, rep, 32, pv.data.length);
                                out.write(rep);
                                out.flush();
                            }
                            break;
                        }
                        case 1: { /* CreateWindow */
                            srcWin = DndLogic.u32(req, 4);
                            windows.put(srcWin, new MockWindow(srcWin, DndLogic.u32(req, 8), 0, 0, 1, 1));
                            trace.add("CreateWindow");
                            break;
                        }
                        case 2: { /* ChangeWindowAttributes */
                            int w = DndLogic.u32(req, 4);
                            int mask = DndLogic.u32(req, 8);
                            int evMask = DndLogic.u32(req, 12);
                            if ((mask & 0x0800) != 0) {
                                MockWindow mw = windows.get(w);
                                if (mw != null) mw.eventMask = evMask;
                                if (w == targetRequestorWin && (evMask & DndLogic.PROPERTY_CHANGE_MASK) != 0) {
                                    sawPropertyChangeMask = true;
                                    trace.add("SubscribePropertyChange");
                                } else if (w == srcWin && evMask == 0) {
                                    sawClearSrcEventMask = true;
                                }
                            }
                            break;
                        }
                        case 4: { /* DestroyWindow */
                            if (DndLogic.u32(req, 4) == srcWin) {
                                sawDestroySrcWin = true;
                                trace.add("DestroyWindow");
                            }
                            break;
                        }
                        case 22: { /* SetSelectionOwner */
                            lastSelectionOwnerTime = DndLogic.u32(req, 12);
                            trace.add("SetSelectionOwner");
                            break;
                        }
                        case 18: { /* ChangeProperty */
                            int w = DndLogic.u32(req, 4);
                            int prop = DndLogic.u32(req, 8);
                            int type = DndLogic.u32(req, 12);
                            int fmt = req[16] & 0xff;
                            int count = DndLogic.u32(req, 20);
                            int byteLen = count * (fmt / 8);
                            byte[] data = Arrays.copyOfRange(req, 24, 24 + byteLen);
                            MockWindow mw = windows.get(w);
                            if (mw != null) {
                                mw.props.put(prop, new PropVal(type, fmt, data));
                                if (w == srcWin && emitTimestampPropertyNotify
                                    && (mw.eventMask & DndLogic.PROPERTY_CHANGE_MASK) != 0) {
                                    sendPropertyNotify(out, srcWin, prop, 0, mockServerTime);
                                }
                            }
                            if (w == srcWin && prop == intern("XdndTypeList")) {
                                sawTypeListProp = true;
                                trace.add("XdndTypeList");
                            }
                            if (incrActive && w == targetRequestorWin && prop == incrProp) {
                                if (data.length > 0) {
                                    incrChunkSizes.add(data.length);
                                    incrReceived.write(data);
                                    if (behavior != MockBehavior.INCR_STALL_AFTER_FIRST_CHUNK) {
                                        sendPropertyNotify(out, targetRequestorWin, incrProp, 1, mockServerTime); /* Deleted -> next chunk */
                                    }
                                } else {
                                    /* 0-byte EOF chunk */
                                    incrActive = false;
                                    trace.add("IncrEOF");
                                    sendPropertyNotify(out, targetRequestorWin, incrProp, 1, mockServerTime);
                                    sendXdndFinished(out, srcWin, targetRequestorWin, 1);
                                }
                            }
                            break;
                        }
                        case 25: { /* SendEvent */
                            int dest = DndLogic.u32(req, 4);
                            int evType = req[12] & 0x7f;
                            if (evType == 33) { /* ClientMessage */
                                int targetWin = DndLogic.u32(req, 16);
                                int msgType = DndLogic.u32(req, 20);
                                if (msgType == intern("XdndEnter")) {
                                    lastEnterDestWin = dest;
                                    lastEnterTargetWin = targetWin;
                                    trace.add("XdndEnter");
                                } else if (msgType == intern("XdndPosition")) {
                                    lastPositionTime = DndLogic.u32(req, 36);
                                    trace.add("XdndPosition");
                                    if (behavior == MockBehavior.ACCEPT_WITH_EARLY_REQ) {
                                        /* Early SelectionRequest BEFORE XdndStatus (like Qt5/Firefox)! */
                                        sendSelectionRequest(out, srcWin, targetRequestorWin,
                                            intern("XdndSelection"), intern("TARGETS"), intern("ORONIX_PROP_EARLY"), 77);
                                    } else if (behavior == MockBehavior.REJECT_STATUS) {
                                        sendXdndStatus(out, srcWin, targetRequestorWin, 0, 0);
                                    } else if (behavior == MockBehavior.INCR_TRANSFER
                                        || behavior == MockBehavior.INCR_STALL_AFTER_FIRST_CHUNK) {
                                        sendXdndStatus(out, srcWin, targetRequestorWin, 1, intern("XdndActionCopy"));
                                    }
                                    /* TIMEOUT_STATUS sends nothing */
                                } else if (msgType == intern("XdndDrop")) {
                                    lastDropTime = DndLogic.u32(req, 32);
                                    trace.add("XdndDrop");
                                    if (behavior == MockBehavior.ACCEPT_WITH_EARLY_REQ) {
                                        dropStep = 1;
                                        sendSelectionRequest(out, srcWin, targetRequestorWin,
                                            intern("XdndSelection"), intern("text/uri-list"), intern("ORONIX_PROP_URI"), 88);
                                    } else if (behavior == MockBehavior.INCR_TRANSFER
                                        || behavior == MockBehavior.INCR_STALL_AFTER_FIRST_CHUNK) {
                                        sendSelectionRequest(out, srcWin, targetRequestorWin,
                                            intern("XdndSelection"), intern(incrTargetMime), incrProp, 99);
                                    }
                                } else if (msgType == intern("XdndLeave")) {
                                    trace.add("XdndLeave");
                                }
                            } else if (evType == 31) { /* SelectionNotify */
                                int requestor = DndLogic.u32(req, 20);
                                int target = DndLogic.u32(req, 28);
                                int prop = DndLogic.u32(req, 32);
                                trace.add("SelectionNotify:" + atomNames.getOrDefault(target, "" + target));
                                MockWindow rw = windows.get(requestor);
                                PropVal pv = (rw != null && prop != 0) ? rw.props.get(prop) : null;
                                if (behavior == MockBehavior.ACCEPT_WITH_EARLY_REQ) {
                                    if (target == intern("TARGETS") && pv != null) {
                                        int cnt = pv.data.length / 4;
                                        int[] arr = new int[cnt];
                                        for (int i = 0; i < cnt; i++) arr[i] = DndLogic.u32(pv.data, i * 4);
                                        lastTargetsReceived = arr;
                                        /* Now reply XdndStatus(accepted=true) after early TARGETS succeeded */
                                        sendXdndStatus(out, srcWin, targetRequestorWin, 1, intern("XdndActionCopy"));
                                    } else if (dropStep == 1 && target == intern("text/uri-list") && pv != null) {
                                        lastUriListReceived = pv.data;
                                        dropStep = 2;
                                        /* Also probe TIMESTAMP and an unknown target to verify graceful handling */
                                        sendSelectionRequest(out, srcWin, targetRequestorWin,
                                            intern("XdndSelection"), intern("TIMESTAMP"), intern("ORONIX_PROP_TS"), 89);
                                    } else if (dropStep == 2 && target == intern("TIMESTAMP")) {
                                        if (pv != null && pv.data.length >= 4) {
                                            lastTimestampPropVal = DndLogic.u32(pv.data, 0);
                                        }
                                        dropStep = 3;
                                        sendSelectionRequest(out, srcWin, targetRequestorWin,
                                            intern("XdndSelection"), intern("application/x-unknown"), intern("ORONIX_PROP_UNK"), 90);
                                    } else if (dropStep == 3 && target == intern("application/x-unknown")) {
                                        lastUnknownNotifyProp = prop;
                                        sendXdndFinished(out, srcWin, targetRequestorWin, 1);
                                    }
                                } else if ((behavior == MockBehavior.INCR_TRANSFER
                                        || behavior == MockBehavior.INCR_STALL_AFTER_FIRST_CHUNK)
                                        && pv != null && pv.type == intern("INCR")) {
                                    trace.add("IncrStart:" + DndLogic.u32(pv.data, 0));
                                    incrActive = true;
                                    /* Delete property to start chunk stream */
                                    sendPropertyNotify(out, requestor, prop, 1, mockServerTime);
                                }
                            }
                            break;
                        }
                        default:
                            break;
                    }
                }
            } catch (Throwable t) {
                serverError = t;
            }
        }

        private void sendError(OutputStream out, int code, int seq) throws IOException {
            byte[] err = new byte[32];
            err[0] = 0;
            err[1] = (byte) code;
            DndLogic.putU16(err, 2, seq);
            out.write(err);
            out.flush();
        }

        private void sendXdndStatus(OutputStream out, int srcWin, int targetWin, int flags, int action) throws IOException {
            byte[] ev = new byte[32];
            ev[0] = (byte) (33 | 0x80);
            ev[1] = 32;
            DndLogic.putU32(ev, 4, srcWin);
            DndLogic.putU32(ev, 8, intern("XdndStatus"));
            DndLogic.putU32(ev, 12, targetWin);
            DndLogic.putU32(ev, 16, flags);
            DndLogic.putU32(ev, 28, action);
            out.write(ev);
            out.flush();
        }

        private void sendXdndFinished(OutputStream out, int srcWin, int targetWin, int flags) throws IOException {
            byte[] ev = new byte[32];
            ev[0] = (byte) (33 | 0x80);
            ev[1] = 32;
            DndLogic.putU32(ev, 4, srcWin);
            DndLogic.putU32(ev, 8, intern("XdndFinished"));
            DndLogic.putU32(ev, 12, targetWin);
            DndLogic.putU32(ev, 16, flags);
            DndLogic.putU32(ev, 20, intern("XdndActionCopy"));
            out.write(ev);
            out.flush();
        }

        private void sendSelectionRequest(OutputStream out, int owner, int requestor,
                                          int selection, int target, int prop, int time) throws IOException {
            byte[] ev = new byte[32];
            ev[0] = 30;
            DndLogic.putU32(ev, 4, time);
            DndLogic.putU32(ev, 8, owner);
            DndLogic.putU32(ev, 12, requestor);
            DndLogic.putU32(ev, 16, selection);
            DndLogic.putU32(ev, 20, target);
            DndLogic.putU32(ev, 24, prop);
            out.write(ev);
            out.flush();
        }

        private void sendPropertyNotify(OutputStream out, int win, int prop, int state, int time) throws IOException {
            byte[] ev = new byte[32];
            ev[0] = 28;
            DndLogic.putU32(ev, 4, win);
            DndLogic.putU32(ev, 8, prop);
            DndLogic.putU32(ev, 12, time);
            ev[16] = (byte) state;
            out.write(ev);
            out.flush();
        }

        private static byte[] readExact(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            readExactInto(in, b, 0, n);
            return b;
        }

        private static byte[] readExactOrEof(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            int first = in.read(b, 0, n);
            if (first < 0) return null;
            if (first < n) readExactInto(in, b, first, n - first);
            return b;
        }

        private static void readExactInto(InputStream in, byte[] b, int off, int n) throws IOException {
            int got = 0;
            while (got < n) {
                int r = in.read(b, off + got, n - got);
                if (r < 0) throw new IOException("Unexpected EOF");
                got += r;
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            if (thread != null) {
                try { thread.join(1000); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void testEndToEndXdndHandshake() throws Exception {
        try (MockX11Server srv = new MockX11Server()) {
            /* Unrelated active window + unfocused WPS target window */
            srv.addWindow(0x200, srv.rootWin, 0, 0, 1200, 800);
            srv.setPropString(0x200, "_NET_WM_NAME", "Other App");
            srv.setPropWmClass(0x200, "other", "Other");
            srv.setPropUint32(0x200, "XdndAware", 5);

            srv.addWindow(0x300, srv.rootWin, 50, 80, 1200, 800);
            srv.setPropString(0x300, "_NET_WM_NAME", "Report.docx - WPS Writer");
            srv.setPropWmClass(0x300, "wps", "Wps");
            srv.setPropUint32(0x300, "XdndAware", 5);
            srv.setPropUint32(srv.rootWin, "_NET_ACTIVE_WINDOW", 0x200); /* WPS is UNFOCUSED! */
            srv.targetRequestorWin = 0x300;
            srv.behavior = MockBehavior.ACCEPT_WITH_EARLY_REQ;
            srv.start();

            /* Use > 3 entries so XdndTypeList property path is also exercised */
            List<DndLogic.PayloadEntry> entries = Arrays.asList(
                DndLogic.PayloadEntry.ofUtf8("text/uri-list", "file:///home/user/a.png\r\n"),
                DndLogic.PayloadEntry.ofUtf8("x-special/gnome-copied-files", "copy\nfile:///home/user/a.png"),
                DndLogic.PayloadEntry.ofBytes("image/png", new byte[] { (byte) 0x89, 'P', 'N', 'G' }),
                DndLogic.PayloadEntry.ofUtf8("text/plain", "/home/user/a.png")
            );

            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                ok = s.performDrop("Report.docx - WPS Writer", "wps", 600f, 400f, 1200, 800, entries);
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(srv.serverError == null, "mock server error: " + srv.serverError);
            check(ok, "complete XDND v5 handshake succeeded");
            check(srv.lastEnterDestWin == 0x300 && srv.lastEnterTargetWin == 0x300, "matched unfocused WPS 0x300");
            check(srv.sawTypeListProp, "set XdndTypeList for >3 types");
            check(srv.lastTargetsReceived != null && srv.lastTargetsReceived.length == 6,
                "TARGETS includes TARGETS+TIMESTAMP+4 mimes");
            check("file:///home/user/a.png\r\n".equals(
                new String(srv.lastUriListReceived, StandardCharsets.UTF_8)), "uri-list transferred");
            check(srv.lastUnknownNotifyProp == 0, "unknown target rejected with property=None");
            check(srv.sawClearSrcEventMask, "cleared event mask on srcWin after fetching timestamp");
            check(srv.lastSelectionOwnerTime == srv.mockServerTime,
                "SetSelectionOwner got serverTime: " + srv.lastSelectionOwnerTime);
            check(srv.lastPositionTime == srv.mockServerTime,
                "XdndPosition got serverTime: " + srv.lastPositionTime);
            check(srv.lastDropTime == srv.mockServerTime,
                "XdndDrop got serverTime: " + srv.lastDropTime);
            check(srv.lastTimestampPropVal == srv.mockServerTime,
                "TIMESTAMP answered with serverTime: " + srv.lastTimestampPropVal);
            check(srv.sawDestroySrcWin, "source window destroyed in cleanup");
            check(srv.trace.indexOf("XdndEnter") < srv.trace.indexOf("XdndPosition")
                && srv.trace.indexOf("XdndPosition") < srv.trace.indexOf("XdndDrop")
                && srv.trace.indexOf("XdndDrop") < srv.trace.indexOf("DestroyWindow"),
                "protocol order: " + srv.trace);
        }

        /* Fallback check when server does not emit PropertyNotify for timestamp fetch */
        try (MockX11Server srv = new MockX11Server()) {
            srv.emitTimestampPropertyNotify = false;
            srv.addWindow(0x310, srv.rootWin, 0, 0, 800, 600);
            srv.setPropString(0x310, "_NET_WM_NAME", "Minimal Server");
            srv.setPropUint32(0x310, "XdndAware", 5);
            srv.targetRequestorWin = 0x310;
            srv.behavior = MockBehavior.ACCEPT_WITH_EARLY_REQ;
            srv.start();

            List<DndLogic.PayloadEntry> entries = Collections.singletonList(
                DndLogic.PayloadEntry.ofUtf8("text/uri-list", "file:///tmp/b.txt\r\n"));
            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                s.pollSliceMs = 30;
                s.timestampTimeoutMs = 60;
                ok = s.performDrop("Minimal Server", "", 100f, 100f, 800, 600, entries);
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(srv.serverError == null, "timestamp fallback error: " + srv.serverError);
            check(ok, "timestamp fallback handshake succeeded");
            check(srv.lastSelectionOwnerTime == 0 && srv.lastPositionTime == 0 && srv.lastDropTime == 0,
                "fallback passed time=0 on timeout");
            check(srv.lastTimestampPropVal == 89,
                "fallback answered TIMESTAMP with req.time=89, got " + srv.lastTimestampPropVal);
        }
    }

    private static void testEndToEndXdndProxyAndChildWalk() throws Exception {
        try (MockX11Server srv = new MockX11Server()) {
            /* Top-level frame without XdndAware -> child with XdndAware + valid self-pointing XdndProxy */
            srv.addWindow(0x400, srv.rootWin, 0, 0, 1000, 700);
            srv.setPropString(0x400, "_NET_WM_NAME", "Wrapped App");
            srv.addWindow(0x401, 0x400, 10, 10, 980, 680);
            srv.setPropUint32(0x401, "XdndAware", 5);
            srv.setPropUint32(0x401, "XdndProxy", 0x402);
            srv.addWindow(0x402, srv.rootWin, 0, 0, 1, 1); /* proxy window */
            srv.setPropUint32(0x402, "XdndProxy", 0x402);
            srv.setPropUint32(0x402, "XdndAware", 5);
            srv.targetRequestorWin = 0x402;
            srv.behavior = MockBehavior.ACCEPT_WITH_EARLY_REQ;
            srv.start();

            List<DndLogic.PayloadEntry> entries = Collections.singletonList(
                DndLogic.PayloadEntry.ofUtf8("text/uri-list", "file:///tmp/x.txt\r\n"));
            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                ok = s.performDrop("Wrapped App", "", 500f, 350f, 1000, 700, entries);
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(srv.serverError == null, "proxy server error: " + srv.serverError);
            check(ok, "proxy + child walk handshake succeeded");
            check(srv.lastEnterDestWin == 0x402 && srv.lastEnterTargetWin == 0x401,
                "SendEvent dest=proxy 0x402, CM target=child 0x401");
        }
    }

    private static void testEndToEndXdndRejectAndTimeout() throws Exception {
        /* 1. XdndStatus reject -> XdndLeave */
        try (MockX11Server srv = new MockX11Server()) {
            srv.addWindow(0x500, srv.rootWin, 0, 0, 800, 600);
            srv.setPropString(0x500, "_NET_WM_NAME", "Rejector");
            srv.setPropUint32(0x500, "XdndAware", 5);
            srv.targetRequestorWin = 0x500;
            srv.behavior = MockBehavior.REJECT_STATUS;
            srv.start();

            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                ok = s.performDrop("Rejector", "", 100f, 100f, 800, 600,
                    Collections.singletonList(DndLogic.PayloadEntry.ofUtf8("text/plain", "hi")));
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(!ok, "rejected drop returns false");
            check(srv.trace.contains("XdndLeave"), "sent XdndLeave on rejection: " + srv.trace);
            check(!srv.trace.contains("XdndDrop"), "did not send XdndDrop on rejection");
            check(srv.sawDestroySrcWin, "destroyed source window on rejection");
        }

        /* 2. XdndStatus timeout -> XdndLeave */
        try (MockX11Server srv = new MockX11Server()) {
            srv.addWindow(0x501, srv.rootWin, 0, 0, 800, 600);
            srv.setPropString(0x501, "_NET_WM_NAME", "Silent");
            srv.setPropUint32(0x501, "XdndAware", 5);
            srv.targetRequestorWin = 0x501;
            srv.behavior = MockBehavior.TIMEOUT_STATUS;
            srv.start();

            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                s.pollSliceMs = 50;
                s.statusTimeoutMs = 120;
                ok = s.performDrop("Silent", "", 100f, 100f, 800, 600,
                    Collections.singletonList(DndLogic.PayloadEntry.ofUtf8("text/plain", "hi")));
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(!ok, "timed out drop returns false");
            check(srv.trace.contains("XdndLeave"), "sent XdndLeave on timeout: " + srv.trace);
            check(srv.sawDestroySrcWin, "destroyed source window on timeout");
        }
    }

    private static void testEndToEndXdndIncrLargeFile() throws Exception {
        /* 310 KiB (> 192 KiB INCR threshold, spans 3 chunks: 128K + 128K + 54K + 0B EOF) */
        byte[] big = new byte[310 * 1024 + 17];
        for (int i = 0; i < big.length; i++) big[i] = (byte) ((i * 31 + 7) & 0xff);
        File tmp = File.createTempFile("oronix-dnd-incr-", ".png");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(big);
            }
            try (MockX11Server srv = new MockX11Server()) {
                srv.addWindow(0x600, srv.rootWin, 0, 0, 1280, 720);
                srv.setPropString(0x600, "_NET_WM_NAME", "GIMP");
                srv.setPropUint32(0x600, "XdndAware", 5);
                srv.targetRequestorWin = 0x600;
                srv.incrTargetMime = "image/png";
                srv.behavior = MockBehavior.INCR_TRANSFER;
                srv.start();

                List<DndLogic.PayloadEntry> entries = DndLogic.buildFileDropPayloads(
                    Collections.singletonList("/tmp/big.png"), tmp, "image/png");
                boolean ok;
                try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                    DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                        sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                    ok = s.performDrop("GIMP", "", 640f, 360f, 1280, 720, entries);
                }
                if (srv.thread != null) srv.thread.join(1000);
                check(srv.serverError == null, "INCR server error: " + srv.serverError);
                check(ok, "INCR transfer succeeded");
                check(srv.sawPropertyChangeMask, "subscribed PropertyChangeMask on requestor");
                check(srv.trace.contains("IncrStart:" + big.length), "sent INCR size hint: " + srv.trace);
                check(srv.trace.contains("IncrEOF"), "sent 0-byte INCR EOF");
                check(Arrays.equals(big, srv.incrReceived.toByteArray()),
                    "INCR reassembled payload byte-exact (got " + srv.incrReceived.size() + ")");
                check(srv.incrChunkSizes.equals(Arrays.asList(131072, 131072, 55313)),
                    "INCR streamed in bounded 128 KiB chunks: " + srv.incrChunkSizes);
                check(srv.sawDestroySrcWin, "destroyed source window after INCR");
            }

            /* Exact multiple of 128 KiB (256 KiB -> 2 full chunks + 0B EOF) */
            byte[] exact = new byte[2 * DndLogic.INCR_CHUNK_BYTES];
            for (int i = 0; i < exact.length; i++) exact[i] = (byte) ((i * 17 + 3) & 0xff);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(exact);
            }
            try (MockX11Server srv = new MockX11Server()) {
                srv.addWindow(0x601, srv.rootWin, 0, 0, 1280, 720);
                srv.setPropString(0x601, "_NET_WM_NAME", "GIMP");
                srv.setPropUint32(0x601, "XdndAware", 5);
                srv.targetRequestorWin = 0x601;
                srv.incrTargetMime = "image/png";
                srv.behavior = MockBehavior.INCR_TRANSFER;
                srv.start();

                List<DndLogic.PayloadEntry> entries = DndLogic.buildFileDropPayloads(
                    Collections.singletonList("/tmp/exact.png"), tmp, "image/png");
                boolean ok;
                try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                    DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                        sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                    ok = s.performDrop("GIMP", "", 640f, 360f, 1280, 720, entries);
                }
                if (srv.thread != null) srv.thread.join(1000);
                check(srv.serverError == null, "exact INCR server error: " + srv.serverError);
                check(ok, "exact-multiple INCR succeeded");
                check(srv.incrChunkSizes.equals(Arrays.asList(131072, 131072)),
                    "exact-multiple INCR chunk sizes: " + srv.incrChunkSizes);
                check(Arrays.equals(exact, srv.incrReceived.toByteArray()), "exact-multiple INCR byte-exact");
            }

            /* Stalled INCR transfer times out cleanly and destroys source window without leaking stream */
            try (MockX11Server srv = new MockX11Server()) {
                srv.addWindow(0x602, srv.rootWin, 0, 0, 1280, 720);
                srv.setPropString(0x602, "_NET_WM_NAME", "StallApp");
                srv.setPropUint32(0x602, "XdndAware", 5);
                srv.targetRequestorWin = 0x602;
                srv.incrTargetMime = "image/png";
                srv.behavior = MockBehavior.INCR_STALL_AFTER_FIRST_CHUNK;
                srv.start();

                List<DndLogic.PayloadEntry> entries = DndLogic.buildFileDropPayloads(
                    Collections.singletonList("/tmp/stall.png"), tmp, "image/png");
                boolean ok;
                try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                    DndLogic.XdndClientSession s = new DndLogic.XdndClientSession(
                        sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                    s.pollSliceMs = 30;
                    s.transferIdleMs = 100;
                    s.transferMaxMs = 200;
                    ok = s.performDrop("StallApp", "", 640f, 360f, 1280, 720, entries);
                }
                if (srv.thread != null) srv.thread.join(1000);
                check(!ok, "stalled INCR returns false");
                check(srv.incrChunkSizes.size() == 1 && srv.incrChunkSizes.get(0) == 131072,
                    "stalled INCR only sent first 128 KiB chunk: " + srv.incrChunkSizes);
                check(srv.sawDestroySrcWin, "stalled INCR still destroyed source window");
            }
        } finally {
            tmp.delete();
        }
    }

    private static void testStreamingIncrUnitAndCleanup() throws Exception {
        /* 1. Trickle stream yielding 777 bytes per read() coalesces into bounded chunks and auto-closes at EOF */
        final byte[] src = new byte[300_000];
        for (int i = 0; i < src.length; i++) src[i] = (byte) ((i * 13 + 5) & 0xff);
        final int[] closeCount = { 0 };
        final int[] maxSingleReadReq = { 0 };
        InputStream trickle = new InputStream() {
            int pos = 0;

            @Override
            public int read() {
                return pos < src.length ? (src[pos++] & 0xff) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (len > maxSingleReadReq[0]) maxSingleReadReq[0] = len;
                if (pos >= src.length) return -1;
                int n = Math.min(Math.min(len, 777), src.length - pos);
                System.arraycopy(src, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override
            public void close() {
                closeCount[0]++;
            }
        };

        DndLogic.XdndClientSession.IncrTransfer tr = new DndLogic.XdndClientSession.IncrTransfer(
            0x100, 0x200, 0x300, null, trickle, DndLogic.MAX_PAYLOAD_BYTES);
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        List<Integer> sizes = new ArrayList<>();
        byte[] chunk;
        while ((chunk = tr.readNextChunk(DndLogic.INCR_CHUNK_BYTES)) != null) {
            sizes.add(chunk.length);
            got.write(chunk);
        }
        check(tr.isClosed() && closeCount[0] == 1, "stream auto-closed exactly once on EOF");
        check(maxSingleReadReq[0] <= DndLogic.INCR_CHUNK_BYTES,
            "never requested more than 128 KiB at once: " + maxSingleReadReq[0]);
        check(sizes.equals(Arrays.asList(131072, 131072, 37856)), "coalesced chunk sizes: " + sizes);
        check(Arrays.equals(src, got.toByteArray()), "streamed payload matches byte-for-byte");

        /* 2. maxBytes cap stops streaming and closes stream even if underlying stream has more data */
        final int[] capCloses = { 0 };
        InputStream infiniteZero = new InputStream() {
            @Override public int read() { return 0x5A; }
            @Override public int read(byte[] b, int off, int len) {
                Arrays.fill(b, off, off + len, (byte) 0x5A);
                return len;
            }
            @Override public void close() { capCloses[0]++; }
        };
        DndLogic.XdndClientSession.IncrTransfer capped = new DndLogic.XdndClientSession.IncrTransfer(
            0x100, 0x201, 0x300, null, infiniteZero, 200_000);
        int totalCapped = 0;
        while ((chunk = capped.readNextChunk(DndLogic.INCR_CHUNK_BYTES)) != null) {
            check(chunk.length <= DndLogic.INCR_CHUNK_BYTES, "capped chunk <= 128 KiB");
            totalCapped += chunk.length;
        }
        check(totalCapped == 200_000, "capped total bytes == 200000, got " + totalCapped);
        check(capped.isClosed() && capCloses[0] == 1, "capped stream closed exactly once");

        /* 3. IOException mid-stream closes underlying stream immediately */
        final int[] errCloses = { 0 };
        InputStream failing = new InputStream() {
            int calls = 0;
            @Override public int read() throws IOException { throw new IOException("boom"); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (++calls == 1) {
                    Arrays.fill(b, off, off + Math.min(len, 1024), (byte) 1);
                    return Math.min(len, 1024);
                }
                throw new IOException("disk error");
            }
            @Override public void close() { errCloses[0]++; }
        };
        DndLogic.XdndClientSession.IncrTransfer errTr = new DndLogic.XdndClientSession.IncrTransfer(
            0x100, 0x202, 0x300, null, failing, 100_000);
        boolean threw = false;
        try {
            errTr.readNextChunk(DndLogic.INCR_CHUNK_BYTES);
        } catch (IOException expected) {
            threw = true;
        }
        check(threw, "IOException propagated from failing stream");
        check(errTr.isClosed() && errCloses[0] == 1, "failing stream closed on IOException");

        /* 4. Early abort closeQuietly closes stream idempotently */
        final int[] abortCloses = { 0 };
        InputStream abortable = new InputStream() {
            @Override public int read() { return 0; }
            @Override public void close() { abortCloses[0]++; }
        };
        DndLogic.XdndClientSession.IncrTransfer abortTr = new DndLogic.XdndClientSession.IncrTransfer(
            0x100, 0x203, 0x300, null, abortable, 100_000);
        check(!abortTr.isClosed(), "open before closeQuietly");
        abortTr.closeQuietly();
        abortTr.closeQuietly();
        check(abortTr.isClosed() && abortCloses[0] == 1, "closeQuietly idempotent");
        check(abortTr.readNextChunk(1024) == null, "readNextChunk returns null after close");
    }

    private static void testTopLevelXdndClientSessionAndWireCodecReuse() throws Exception {
        /* 1. Verify DndLogic wire primitives delegate identically to X11WireCodec */
        byte[] buf = new byte[12];
        DndLogic.putU16(buf, 0, 0xCAFE);
        DndLogic.putU32(buf, 4, 0xDEADBEEF);
        check(DndLogic.u16(buf, 0) == X11WireCodec.getU16(buf, 0) && DndLogic.u16(buf, 0) == 0xCAFE,
            "u16 parity with X11WireCodec");
        check(DndLogic.i16(buf, 0) == X11WireCodec.getI16(buf, 0) && DndLogic.i16(buf, 0) == (short) 0xCAFE,
            "i16 parity with X11WireCodec");
        check(DndLogic.u32(buf, 4) == X11WireCodec.getU32(buf, 4) && DndLogic.u32(buf, 4) == 0xDEADBEEF,
            "u32 parity with X11WireCodec");
        for (int n = 0; n <= 16; n++) {
            check(DndLogic.align4(n) == X11WireCodec.align4(n), "align4 parity for " + n);
        }
        byte[] setup = X11WireCodec.setupRequestLe();
        check(setup.length == 12 && setup[0] == 'l' && X11WireCodec.getU16(setup, 2) == 11,
            "X11WireCodec.setupRequestLe header");

        /* 2. Exercise top-level XdndClientSession directly end-to-end */
        try (MockX11Server srv = new MockX11Server()) {
            srv.addWindow(0x700, srv.rootWin, 20, 30, 1024, 768);
            srv.setPropString(0x700, "_NET_WM_NAME", "Direct Session App");
            srv.setPropWmClass(0x700, "direct", "Direct");
            srv.setPropUint32(0x700, "XdndAware", 5);
            srv.targetRequestorWin = 0x700;
            srv.behavior = MockBehavior.ACCEPT_WITH_EARLY_REQ;
            srv.start();

            List<DndLogic.PayloadEntry> entries = Collections.singletonList(
                DndLogic.PayloadEntry.ofUtf8("text/uri-list", "file:///home/user/direct.txt\r\n"));
            boolean ok;
            try (Socket sock = new Socket(InetAddress.getLoopbackAddress(), srv.server.getLocalPort())) {
                XdndClientSession s = new XdndClientSession(
                    sock.getInputStream(), sock.getOutputStream(), sock::setSoTimeout);
                ok = s.performDrop("Direct Session App", "direct", 512f, 384f, 1024, 768, entries);
            }
            if (srv.thread != null) srv.thread.join(1000);
            check(srv.serverError == null, "top-level XdndClientSession server error: " + srv.serverError);
            check(ok, "top-level XdndClientSession drop succeeded");
            check("file:///home/user/direct.txt\r\n".equals(
                new String(srv.lastUriListReceived, StandardCharsets.UTF_8)),
                "top-level XdndClientSession transferred uri-list");
        }

        /* 3. Verify DndLogic.XdndClientSession.IncrTransfer and top-level XdndClientSession.IncrTransfer share type */
        byte[] sample = "hello-incr".getBytes(StandardCharsets.UTF_8);
        XdndClientSession.IncrTransfer tr = new XdndClientSession.IncrTransfer(
            0x1, 0x2, 0x3, sample, null, sample.length);
        byte[] chunk = tr.readNextChunk(64);
        check(Arrays.equals(sample, chunk), "top-level IncrTransfer memory chunk");
        check(tr.readNextChunk(64) == null, "top-level IncrTransfer EOF");
    }
}
