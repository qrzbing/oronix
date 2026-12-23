package today.honkai.oronix.x11;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class X11WireCodecTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        /* 1. Shared little-endian X11 wire primitives (pad4, align4, getU16/getI16/getU32, putU16/putU32, setupRequestLe) */
        check(X11WireCodec.pad4(0) == 0 && X11WireCodec.pad4(1) == 3
            && X11WireCodec.pad4(2) == 2 && X11WireCodec.pad4(3) == 1
            && X11WireCodec.pad4(4) == 0 && X11WireCodec.pad4(5) == 3, "pad4");
        check(X11WireCodec.align4(0) == 0 && X11WireCodec.align4(1) == 4
            && X11WireCodec.align4(4) == 4 && X11WireCodec.align4(5) == 8, "align4");
        byte[] wire = new byte[12];
        X11WireCodec.putU16(wire, 0, 0xBEEF);
        X11WireCodec.putU16(wire, 2, -123);
        X11WireCodec.putU32(wire, 4, 0x12345678);
        X11WireCodec.putU32(wire, 8, 0xFEDCBA98);
        check(X11WireCodec.getU16(wire, 0) == 0xBEEF, "putU16/getU16 round-trip");
        check(X11WireCodec.getI16(wire, 2) == -123, "putU16/getI16 signed round-trip");
        check(X11WireCodec.getU32(wire, 4) == 0x12345678, "putU32/getU32 positive round-trip");
        check(X11WireCodec.getU32(wire, 8) == 0xFEDCBA98, "putU32/getU32 high-bit round-trip");
        byte[] setup = X11WireCodec.setupRequestLe();
        check(setup.length == 12 && setup[0] == 'l' && X11WireCodec.getU16(setup, 2) == 11, "setupRequestLe");
        setup[0] = 'B';
        check(X11WireCodec.setupRequestLe()[0] == 'l', "setupRequestLe returns fresh copy");

        /* 2. Keysym mapping & basic packets */
        check(X11WireCodec.x11KeysymForCodePoint('A') == 0x41, "latin1 ascii keysym");
        check(X11WireCodec.x11KeysymForCodePoint(0x00e9) == 0x00e9, "latin1 accented keysym");
        check(X11WireCodec.x11KeysymForCodePoint('你') == 0x01004f60, "cjk unicode keysym");
        check(X11WireCodec.x11KeysymForCodePoint(0x1f600) == 0x0101f600, "supplementary emoji keysym");
        check(X11WireCodec.x11KeysymForCodePoint('\n') == 0 && X11WireCodec.x11KeysymForCodePoint(0x7f) == 0,
            "control chars return 0");
        byte[] qx = X11WireCodec.x11QueryExtension("XTEST");
        check(qx.length == 16 && qx[0] == 98 && qx[2] == 4 && qx[4] == 5 && qx[8] == 'X' && qx[12] == 'T' && qx[15] == 0,
            "QueryExtension 4-byte padded packet");
        byte[] ckm = X11WireCodec.x11ChangeKeyboardMapping(200, new int[]{ 0x01004f60, 0x0100597d }, 0, 2);
        check(ckm.length == 16 && ckm[0] == 100 && ckm[1] == 2 && ckm[2] == 4 && (ckm[4] & 0xff) == 200 && ckm[5] == 1
            && (ckm[8] & 0xff) == 0x60 && (ckm[9] & 0xff) == 0x4f && ckm[10] == 0 && ckm[11] == 1,
            "ChangeKeyboardMapping little-endian packet");
        byte[] xt = X11WireCodec.x11TestKeyEvent(132, true, 200);
        check(xt.length == 36 && (xt[0] & 0xff) == 132 && xt[1] == 2 && xt[2] == 9 && xt[4] == 2 && (xt[5] & 0xff) == 200,
            "XTestFakeInput KeyPress packet");
        byte[] nkn = X11WireCodec.x11SendXkbNewKeyboardNotify(0x01400004, 85, 3, 8, 255);
        check(nkn.length == 44 && nkn[0] == 25 && nkn[2] == 11 && nkn[4] == 4 && nkn[7] == 1
            && (nkn[12] & 0xff) == 85 && nkn[13] == 0 && nkn[20] == 3 && (nkn[23] & 0xff) == 255 && nkn[28] == 7,
            "SendEvent XkbNewKeyboardNotify packet");

        /* 3. Slot reuse cooldown & key step pacing */
        check(X11WireCodec.x11SlotReuseWaitMs(0L, 40L) == 40L, "0ms elapsed -> full 40ms guard");
        check(X11WireCodec.x11SlotReuseWaitMs(15L, 40L) == 25L, "15ms elapsed -> 25ms remaining");
        check(X11WireCodec.x11SlotReuseWaitMs(39L, 40L) == 1L, "39ms elapsed -> 1ms remaining");
        check(X11WireCodec.x11SlotReuseWaitMs(40L, 40L) == 0L, "40ms elapsed -> 0ms");
        check(X11WireCodec.x11SlotReuseWaitMs(60L, 40L) == 0L, "60ms elapsed -> 0ms");
        check(X11WireCodec.x11SlotReuseWaitMs(-5L, 40L) == 40L, "negative elapsed clamped -> full guard");
        check(X11WireCodec.x11SlotReuseWaitMs(10L, 0L) == 0L
            && X11WireCodec.x11SlotReuseWaitMs(10L, -10L) == 0L, "non-positive guard -> 0ms");

        check(X11WireCodec.x11KeyStepWaitMs(0L, 16L) == 16L, "keyStepWait: 0ms -> 16ms");
        check(X11WireCodec.x11KeyStepWaitMs(5L, 16L) == 11L, "keyStepWait: 5ms -> 11ms");
        check(X11WireCodec.x11KeyStepWaitMs(16L, 16L) == 0L, "keyStepWait: 16ms -> 0ms");
        check(X11WireCodec.x11KeyStepWaitMs(25L, 16L) == 0L, "keyStepWait: 25ms -> 0ms");
        check(X11WireCodec.x11KeyStepWaitMs(-3L, 16L) == 16L, "keyStepWait: negative elapsed clamped");
        check(X11WireCodec.x11KeyStepWaitMs(4L, 0L) == 0L
            && X11WireCodec.x11KeyStepWaitMs(4L, -1L) == 0L, "keyStepWait: non-positive step -> 0ms");

        /* 4. Uppercase Latin-1 single-keycode remap */
        check(X11WireCodec.x11IsUppercaseLatin1Keysym('A')
            && X11WireCodec.x11IsUppercaseLatin1Keysym('H')
            && X11WireCodec.x11IsUppercaseLatin1Keysym('Z')
            && X11WireCodec.x11IsUppercaseLatin1Keysym(0x00c0)
            && X11WireCodec.x11IsUppercaseLatin1Keysym(0x00de)
            && !X11WireCodec.x11IsUppercaseLatin1Keysym(0x00d7)
            && !X11WireCodec.x11IsUppercaseLatin1Keysym('a')
            && !X11WireCodec.x11IsUppercaseLatin1Keysym('0')
            && !X11WireCodec.x11IsUppercaseLatin1Keysym(0x01004e2d),
            "uppercase Latin-1 keysym detection");
        byte[] mapUpperH = X11WireCodec.x11ChangeKeyboardMappingSingle(248, 'H');
        check(mapUpperH.length == 16 && mapUpperH[0] == 100 && mapUpperH[1] == 1 && mapUpperH[2] == 4
            && (mapUpperH[4] & 0xff) == 248 && mapUpperH[5] == 2
            && (mapUpperH[8] & 0xff) == 'H' && mapUpperH[9] == 0
            && (mapUpperH[12] & 0xff) == 'H' && mapUpperH[13] == 0,
            "uppercase H uses spk=2 [H, H] to prevent ALPHABETIC lowercasing");
        byte[] mapMul = X11WireCodec.x11ChangeKeyboardMappingSingle(247, 0x00d7);
        check(mapMul.length == 12 && mapMul[2] == 3 && mapMul[5] == 1 && (mapMul[8] & 0xff) == 0xd7,
            "0x00d7 multiplication sign uses spk=1");
        byte[] mapCjk = X11WireCodec.x11ChangeKeyboardMappingSingle(246, X11WireCodec.x11KeysymForCodePoint('中'));
        check(mapCjk.length == 12 && mapCjk[0] == 100 && mapCjk[1] == 1 && mapCjk[2] == 3
            && (mapCjk[4] & 0xff) == 246 && mapCjk[5] == 1
            && (mapCjk[8] & 0xff) == 0x2d && (mapCjk[9] & 0xff) == 0x4e && mapCjk[10] == 0 && mapCjk[11] == 1,
            "CJK char uses spk=1 [0x01004e2d]");
        byte[] mapEmoji = X11WireCodec.x11ChangeKeyboardMappingSingle(245, X11WireCodec.x11KeysymForCodePoint(0x1f600));
        check(mapEmoji.length == 12 && mapEmoji[5] == 1
            && (mapEmoji[8] & 0xff) == 0x00 && (mapEmoji[9] & 0xff) == 0xf6
            && (mapEmoji[10] & 0xff) == 0x01 && (mapEmoji[11] & 0xff) == 0x01,
            "supplementary emoji uses spk=1 [0x0101f600]");

        /* 5. XInput ListInputDevices wire request & keyboard device ID extraction */
        byte[] xiReq = X11WireCodec.x11ListInputDevices(131);
        check(xiReq.length == 4 && (xiReq[0] & 0xff) == 131 && xiReq[1] == 2 && xiReq[2] == 1 && xiReq[3] == 0,
            "XI_ListInputDevices request packet");
        byte[] xiHdr = new byte[32];
        xiHdr[0] = 1; xiHdr[8] = 6;
        byte[] xiBody = new byte[6 * 8];
        xiBody[0 * 8 + 4] = 2; xiBody[0 * 8 + 6] = 0;
        xiBody[1 * 8 + 4] = 3; xiBody[1 * 8 + 6] = 1;
        xiBody[2 * 8 + 4] = 4; xiBody[2 * 8 + 6] = 4;
        xiBody[3 * 8 + 4] = 5; xiBody[3 * 8 + 6] = 3;
        xiBody[4 * 8 + 4] = 9; xiBody[4 * 8 + 6] = 3;
        xiBody[5 * 8 + 4] = 5; xiBody[5 * 8 + 6] = 3;
        int[] kbdDevs = X11WireCodec.x11ParseKeyboardDeviceIds(xiHdr, xiBody);
        check(Arrays.equals(kbdDevs, new int[]{ 3, 5, 9 }),
            "parses unique X11 keyboard device IDs [3, 5, 9]: " + Arrays.toString(kbdDevs));
        check(X11WireCodec.x11ParseKeyboardDeviceIds(null, xiBody).length == 0
            && X11WireCodec.x11ParseKeyboardDeviceIds(new byte[8], xiBody).length == 0,
            "handles null/short ListInputDevices reply safely");

        /* 6. XkbGetMap wire request & multi-device XKB map intersection */
        byte[] xkbReq = X11WireCodec.x11XkbGetMapRequest(135, 5, X11WireCodec.X11_XKB_MAP_INSPECT_MASK);
        check(xkbReq.length == 28 && (xkbReq[0] & 0xff) == 135 && xkbReq[1] == 8 && xkbReq[2] == 7
            && xkbReq[4] == 5 && xkbReq[5] == 0 && xkbReq[6] == 0x16 && xkbReq[7] == 0,
            "XkbGetMap full=0x16 request packet");

        boolean[] hardUnsafe = new boolean[256];
        boolean[] softUnsafe = new boolean[256];
        boolean[] occupied = new boolean[256];
        boolean[] unicodeOwned = new boolean[256];
        hardUnsafe[23] = true;
        hardUnsafe[36] = true;

        int coreLo = 8, coreCnt = 248, coreSpk = 2;
        byte[] coreBody = new byte[coreCnt * coreSpk * 4];
        X11WireCodec.putU32(coreBody, (248 - coreLo) * coreSpk * 4, 0x01004e2d);
        X11WireCodec.putU32(coreBody, (249 - coreLo) * coreSpk * 4, 0x01006587);
        X11WireCodec.putU32(coreBody, (249 - coreLo) * coreSpk * 4 + 4, 'x');
        X11WireCodec.x11MarkCoreKeyboardMapping(coreLo, coreCnt, coreSpk, coreBody, occupied, unicodeOwned);
        check(unicodeOwned[248] && !occupied[248], "core single Unicode slot marked unicodeOwned, not occupied");
        check(occupied[249] && !unicodeOwned[249], "core mixed [Unicode, x] slot marked occupied");

        byte[][] dev5Reply = buildSyntheticXkbMapReply(
            5, 92,
            new int[][]{
                { 0, 1, 1, 0xfe03 },
                { 8, 1, 2, 0, 0 },
                { 11, 1, 4, 0, 0, 0, 0 },
                { 0, 0, 0 },
                { 0, 1, 1, 0x01006587 },
                { 0, 1, 1, 0xff50 },
            },
            92, new int[]{ 1, 0, 0, 0, 0, 0 },
            new int[][]{ { 92, 0x80 }, { 203, 0x08 }, { 204, 0x08 } }
        );
        check(X11WireCodec.x11MarkXkbMapKeycodes(dev5Reply[0], dev5Reply[1],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "parses synthetic dev 5 XkbGetMap reply");
        check(hardUnsafe[92] && occupied[92], "dev 5 marks kc=92 hardUnsafe + occupied");
        check(softUnsafe[93] && softUnsafe[94] && !hardUnsafe[93], "dev 5 marks kc=93,94 softUnsafe");
        check(!hardUnsafe[95] && !softUnsafe[95] && !occupied[95], "dev 5 leaves kc=95 clean");
        check(unicodeOwned[96] && !occupied[96] && !hardUnsafe[96], "dev 5 marks kc=96 unicodeOwned");
        check(occupied[97], "dev 5 marks kc=97 Home occupied");
        check(hardUnsafe[203] && hardUnsafe[204], "dev 5 marks ModMap kc=203,204 hardUnsafe");

        byte[] badHdr = dev5Reply[0].clone();
        badHdr[12] |= 0x01;
        check(!X11WireCodec.x11MarkXkbMapKeycodes(badHdr, dev5Reply[1],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "rejects KeyTypes present=0x01");
        check(!X11WireCodec.x11MarkXkbMapKeycodes(dev5Reply[0], new byte[4],
            hardUnsafe, softUnsafe, occupied, unicodeOwned), "rejects truncated XkbGetMap body");

        for (int kc = 9; kc < 92; kc++) occupied[kc] = true;
        for (int kc = 98; kc <= 247; kc++) {
            if (kc < 240 && kc != 203 && kc != 204) occupied[kc] = true;
        }
        int[] picked = X11WireCodec.x11SelectKeycodeSlots(8, 255, hardUnsafe, softUnsafe, occupied, 32);
        check(picked.length == 17 && picked[0] == 255 && picked[5] == 250 && picked[6] == 248
            && picked[7] == 247 && picked[14] == 240 && picked[15] == 96 && picked[16] == 95,
            "selects descending clean high slots and rejects unsafe/occupied: " + Arrays.toString(picked));

        boolean[] t2Hard = new boolean[256];
        boolean[] t2Soft = new boolean[256];
        boolean[] t2Occ = new boolean[256];
        Arrays.fill(t2Occ, true);
        t2Occ[240] = false; t2Occ[241] = false;
        t2Occ[93] = false; t2Soft[93] = true;
        t2Occ[94] = false; t2Soft[94] = true;
        t2Occ[92] = false; t2Hard[92] = true;
        int[] t2Picked = X11WireCodec.x11SelectKeycodeSlots(8, 255, t2Hard, t2Soft, t2Occ, 8);
        check(Arrays.equals(t2Picked, new int[]{ 241, 240, 94, 93 }),
            "Tier 2 fallback adds softUnsafe slots without ever picking hardUnsafe kc=92: " + Arrays.toString(t2Picked));

        /* 7. End-to-end slot/cooldown/pacing simulation */
        checkX11PacingAndSlotSimulation();

        System.out.println("X11WireCodecTest: " + passed + " checks passed");
    }

    private static byte[][] buildSyntheticXkbMapReply(
            int devId, int firstKc, int[][] symRows, int firstActKc, int[] actCounts, int[][] modPairs) {
        byte[] hdr = new byte[32];
        hdr[0] = 1;
        hdr[1] = (byte) devId;
        hdr[10] = 8;
        hdr[11] = (byte) 255;
        hdr[12] = 0x16;
        hdr[17] = (byte) firstKc;
        hdr[20] = (byte) symRows.length;
        int totalSyms = 0;
        for (int[] row : symRows) totalSyms += row.length - 3;
        X11WireCodec.putU16(hdr, 18, totalSyms);
        hdr[21] = (byte) firstActKc;
        int totalActs = 0;
        for (int c : actCounts) totalActs += c;
        X11WireCodec.putU16(hdr, 22, totalActs);
        hdr[24] = (byte) actCounts.length;

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(modPairs.length);
        bos.write(modPairs.length);
        for (int z = 0; z < 6; z++) bos.write(0);
        for (int[] row : symRows) {
            int kt0 = row[0], groups = row[1], width = row[2];
            int nSyms = row.length - 3;
            bos.write(kt0); bos.write(0); bos.write(0); bos.write(0);
            bos.write(groups); bos.write(width);
            bos.write(nSyms & 0xff); bos.write((nSyms >>> 8) & 0xff);
            for (int j = 0; j < nSyms; j++) {
                int s = row[3 + j];
                bos.write(s & 0xff); bos.write((s >>> 8) & 0xff);
                bos.write((s >>> 16) & 0xff); bos.write((s >>> 24) & 0xff);
            }
        }
        int actPad = X11WireCodec.align4(actCounts.length);
        for (int i = 0; i < actPad; i++) bos.write(i < actCounts.length ? actCounts[i] : 0);
        for (int i = 0; i < totalActs * 8; i++) bos.write(0);
        int modPad = X11WireCodec.align4(modPairs.length * 2);
        for (int i = 0; i < modPairs.length; i++) {
            bos.write(modPairs[i][0]);
            bos.write(modPairs[i][1]);
        }
        for (int i = modPairs.length * 2; i < modPad; i++) bos.write(0);
        return new byte[][]{ hdr, bos.toByteArray() };
    }

    private static void checkX11PacingAndSlotSimulation() {
        final int[] slotKcs = { 248, 247, 246, 245, 244, 243 };
        final int slotCount = slotKcs.length;
        final int[] syms = new int[slotCount];
        final long[] slotUsedMs = new long[slotCount];
        final Map<Integer, Integer> liveKeymap = new HashMap<>();
        liveKeymap.put(36, (int) '\n');
        liveKeymap.put(23, (int) '\t');
        int nextSlot = 0;
        long nowMs = 100L;
        long lastKeyEmitMs = -1L;
        long minInterKeyGapMs = Long.MAX_VALUE;
        long minSlotReuseGapMs = Long.MAX_VALUE;
        StringBuilder received = new StringBuilder();

        String[] commits = {
            "中文",
            "输入",
            "哈哈哈哈",
            "Hello, 世界!\r\n第二行\t测试",
            "一二三四五六七八九十甲乙丙丁"
        };
        for (int cIdx = 0; cIdx < commits.length; cIdx++) {
            if (cIdx == 1) Arrays.fill(syms, 0);
            String text = commits[cIdx];
            int len = text.length();
            int i = 0;
            while (i < len) {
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
                            i += 2; kSlots[kLen] = -1; kcs[kLen++] = 36; continue;
                        }
                        i += step; continue;
                    }
                    if (cp == '\n') { i += step; kSlots[kLen] = -1; kcs[kLen++] = 36; continue; }
                    if (cp == '\t') { i += step; kSlots[kLen] = -1; kcs[kLen++] = 23; continue; }
                    int sym = X11WireCodec.x11KeysymForCodePoint(cp);
                    if (sym == 0) { i += step; continue; }
                    int slot = -1;
                    for (int s = 0; s < slotCount; s++) if (syms[s] == sym) { slot = s; break; }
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

                long reuseWait = 0L;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s] && slotUsedMs[s] != 0L) {
                        long w = X11WireCodec.x11SlotReuseWaitMs(nowMs - slotUsedMs[s], 40L);
                        if (w > reuseWait) reuseWait = w;
                    }
                }
                nowMs += reuseWait;

                boolean remapped = false;
                for (int s = 0; s < slotCount; s++) {
                    if (dirty[s]) {
                        if (slotUsedMs[s] != 0L) {
                            minSlotReuseGapMs = Math.min(minSlotReuseGapMs, nowMs - slotUsedMs[s]);
                        }
                        byte[] pkt = X11WireCodec.x11ChangeKeyboardMappingSingle(slotKcs[s], syms[s]);
                        int spk = pkt[5] & 0xff;
                        int decodedSym = X11WireCodec.getU32(pkt, 8);
                        if (X11WireCodec.x11IsUppercaseLatin1Keysym(decodedSym)) {
                            check(spk == 2, "uppercase remap must use spk=2");
                        }
                        liveKeymap.put(slotKcs[s], decodedSym);
                        remapped = true;
                    }
                }
                if (remapped) nowMs += 15L;

                for (int k = 0; k < kLen; k++) {
                    if (lastKeyEmitMs >= 0L) {
                        nowMs += X11WireCodec.x11KeyStepWaitMs(nowMs - lastKeyEmitMs, 16L);
                        minInterKeyGapMs = Math.min(minInterKeyGapMs, nowMs - lastKeyEmitMs);
                    }
                    int sym = liveKeymap.get(kcs[k]);
                    int cp = (sym & 0xff000000) == 0x01000000 ? (sym & 0x00ffffff) : sym;
                    received.appendCodePoint(cp);
                    lastKeyEmitMs = nowMs;
                    if (kSlots[k] >= 0) slotUsedMs[kSlots[k]] = nowMs;
                }
            }
        }
        String expected = "中文输入哈哈哈哈Hello, 世界!\n第二行\t测试一二三四五六七八九十甲乙丙丁";
        check(expected.equals(received.toString()), "X11 IME simulation exact text order: got=" + received);
        check(minInterKeyGapMs >= 16L, "every XTEST key pair spaced by >= 16ms (min=" + minInterKeyGapMs + "ms)");
        check(minSlotReuseGapMs >= 40L, "every slot remap respects >= 40ms reuse guard (min=" + minSlotReuseGapMs + "ms)");

        long postNotifyWait = X11WireCodec.x11SlotReuseWaitMs(505L - 500L, 40L);
        check(postNotifyWait == 35L, "post-MappingNotify slot reuse waits remaining 35ms: got=" + postNotifyWait);
    }
}
