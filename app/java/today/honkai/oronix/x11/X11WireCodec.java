package today.honkai.oronix.x11;

import java.util.Arrays;

/**
 * Shared pure-JVM X11 little-endian wire primitives and X11 keyboard / XKB / XTEST / XInput
 * request &amp; reply codecs (zero Android dependencies; reusable across X11ImeBridge and DndLogic).
 */
final class X11WireCodec {
    static final int X11_XKB_MAP_INSPECT_MASK = 0x16; /* KeySyms (0x02) | ModifierMap (0x04) | KeyActions (0x10) */

    private X11WireCodec() {}

    /** Returns the number of trailing pad bytes (0..3) required to align {@code n} to a 4-byte X11 boundary. */
    static int pad4(int n) {
        return (4 - (n & 3)) & 3;
    }

    /** Rounds {@code n} up to the next multiple of 4 bytes (X11 32-bit word boundary). */
    static int align4(int n) {
        return (n + 3) & ~3;
    }

    /** Reads an unsigned 16-bit little-endian integer from {@code b[off..off+1]}. */
    static int getU16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    /** Reads a signed 16-bit little-endian integer from {@code b[off..off+1]}. */
    static int getI16(byte[] b, int off) {
        return (short) getU16(b, off);
    }

    /** Reads a 32-bit little-endian integer from {@code b[off..off+3]}. */
    static int getU32(byte[] b, int off) {
        return (b[off] & 0xff)
            | ((b[off + 1] & 0xff) << 8)
            | ((b[off + 2] & 0xff) << 16)
            | ((b[off + 3] & 0xff) << 24);
    }

    /** Writes a 16-bit little-endian integer to {@code b[off..off+1]}. */
    static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    /** Writes a 32-bit little-endian integer to {@code b[off..off+3]}. */
    static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    /** Returns a fresh X11 v11.0 little-endian connection setup packet with no auth data. */
    static byte[] setupRequestLe() {
        return new byte[]{ 'l', 0, 11, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    }

    /** Returns remaining cooldown ms before reusing a recently typed X11 keycode slot, or 0 when safe. */
    static long x11SlotReuseWaitMs(long elapsedMs, long guardMs) {
        if (guardMs <= 0L) return 0L;
        long elapsed = Math.max(0L, elapsedMs);
        return elapsed >= guardMs ? 0L : (guardMs - elapsed);
    }

    /** Returns remaining pacing delay ms before emitting the next XTEST key event, or 0 when ready. */
    static long x11KeyStepWaitMs(long elapsedMs, long stepMs) {
        if (stepMs <= 0L) return 0L;
        long elapsed = Math.max(0L, elapsedMs);
        return elapsed >= stepMs ? 0L : (stepMs - elapsed);
    }

    /** Maps a printable Unicode scalar value to its X11 keysym (Latin-1 direct, else 0x01000000 | cp). */
    static int x11KeysymForCodePoint(int cp) {
        if ((cp >= 0x20 && cp <= 0x7e) || (cp >= 0xa0 && cp <= 0xff)) return cp;
        if (cp >= 0x100 && cp <= 0x10ffff) return 0x01000000 | cp;
        return 0;
    }

    static boolean x11IsUppercaseLatin1Keysym(int sym) {
        return (sym >= 0x41 && sym <= 0x5a) || (sym >= 0xc0 && sym <= 0xde && sym != 0xd7);
    }

    static byte[] x11QueryExtension(String name) {
        int nl = name.length();
        int words = 2 + (nl + pad4(nl)) / 4;
        byte[] b = new byte[words * 4];
        b[0] = 98; /* QueryExtension */
        putU16(b, 2, words);
        putU16(b, 4, nl);
        for (int i = 0; i < nl; i++) b[8 + i] = (byte) name.charAt(i);
        return b;
    }

    static byte[] x11ChangeKeyboardMapping(int firstKeycode, int[] keysyms, int offset, int count) {
        int words = 2 + count;
        byte[] b = new byte[words * 4];
        b[0] = 100; /* ChangeKeyboardMapping */
        b[1] = (byte) count;
        putU16(b, 2, words);
        b[4] = (byte) firstKeycode;
        b[5] = 1; /* keysyms_per_keycode */
        for (int i = 0; i < count; i++) {
            putU32(b, 8 + i * 4, keysyms[offset + i]);
        }
        return b;
    }

    /**
     * Remaps a single keycode to keysym. Uppercase Latin-1 keysyms use keysyms_per_keycode=2
     * ([sym, sym]) because Xwayland's XkbUpdateMapFromCore normalizes spk=1 uppercase letters
     * into ALPHABETIC [lower, upper], which would emit lowercase on unshifted KeyPress.
     */
    static byte[] x11ChangeKeyboardMappingSingle(int keycode, int keysym) {
        int spk = x11IsUppercaseLatin1Keysym(keysym) ? 2 : 1;
        int words = 2 + spk;
        byte[] b = new byte[words * 4];
        b[0] = 100; /* ChangeKeyboardMapping */
        b[1] = 1; /* keycode_count */
        putU16(b, 2, words);
        b[4] = (byte) keycode;
        b[5] = (byte) spk;
        for (int i = 0; i < spk; i++) {
            putU32(b, 8 + i * 4, keysym);
        }
        return b;
    }

    static byte[] x11ListInputDevices(int xinputMajor) {
        return new byte[]{ (byte) xinputMajor, 2, 1, 0 }; /* XI_ListInputDevices */
    }

    /** Extracts unique keyboard device IDs (IsXKeyboard=1, IsXExtensionKeyboard=3) from ListInputDevices reply. */
    static int[] x11ParseKeyboardDeviceIds(byte[] hdr, byte[] body) {
        if (hdr == null || hdr.length < 32 || body == null) return new int[0];
        int nDev = hdr[8] & 0xff;
        int avail = Math.min(nDev, body.length / 8);
        boolean[] seen = new boolean[256];
        int[] tmp = new int[avail];
        int out = 0;
        for (int i = 0; i < avail; i++) {
            int off = i * 8;
            int id = body[off + 4] & 0xff;
            int use = body[off + 6] & 0xff;
            if (id > 0 && (use == 1 || use == 3) && !seen[id]) {
                seen[id] = true;
                tmp[out++] = id;
            }
        }
        return Arrays.copyOf(tmp, out);
    }

    static byte[] x11XkbGetMapRequest(int xkbMajor, int deviceSpec, int fullMask) {
        byte[] b = new byte[28];
        b[0] = (byte) xkbMajor;
        b[1] = 8; /* X_kbGetMap */
        b[2] = 7; /* 7 * 4 = 28 bytes */
        putU16(b, 4, deviceSpec);
        putU16(b, 6, fullMask);
        return b;
    }

    /** Marks occupied and single-Unicode-owned keycodes from a core GetKeyboardMapping reply body. */
    static void x11MarkCoreKeyboardMapping(
            int minKc, int count, int symsPerKeycode, byte[] body,
            boolean[] occupied, boolean[] unicodeOwned) {
        if (body == null || occupied == null || unicodeOwned == null || symsPerKeycode <= 0 || count <= 0) return;
        for (int i = 0; i < count; i++) {
            int kc = minKc + i;
            if (kc < 0 || kc >= 256) continue;
            int base = i * symsPerKeycode * 4;
            boolean anyNonZero = false;
            boolean firstUnicode = false;
            boolean otherNonZero = false;
            for (int j = 0; j < symsPerKeycode && base + j * 4 + 4 <= body.length; j++) {
                int sym = getU32(body, base + j * 4);
                if (sym != 0) {
                    anyNonZero = true;
                    if (j == 0 && (sym & 0xff000000) == 0x01000000) firstUnicode = true;
                    else otherNonZero = true;
                }
            }
            if (anyNonZero) {
                if (firstUnicode && !otherNonZero) unicodeOwned[kc] = true;
                else occupied[kc] = true;
            }
        }
    }

    /**
     * Parses an XkbGetMap reply (without KeyTypes=0x01) and ORs per-keycode safety flags across devices:
     * - hardUnsafe: keycodes carrying XKB KeyActions or ModifierMap bits (e.g. XTEST dev 5 Mod5/Alt/Meta)
     * - softUnsafe: multi-level / non-ONE_LEVEL keycodes (ktIndex[0] != 0 || width > 1 || groups > 1)
     * - occupied: keycodes holding any non-Unicode keysym (e.g. Home/Up/ISO_Level3_Shift on XTEST dev 5)
     * - unicodeOwned: keycodes holding only a single Unicode keysym (0x01000000..0x0110ffff)
     */
    static boolean x11MarkXkbMapKeycodes(
            byte[] hdr, byte[] body,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied, boolean[] unicodeOwned) {
        if (hdr == null || hdr.length < 32 || body == null || body.length < 8
                || hardUnsafe == null || softUnsafe == null || occupied == null || unicodeOwned == null) {
            return false;
        }
        int present = getU16(hdr, 12);
        if ((present & 0x01) != 0) return false; /* KeyTypes variable-length section not parsed */
        int pos = 8;

        if ((present & 0x02) != 0) { /* KeySyms */
            int firstKeySym = hdr[17] & 0xff;
            int nKeySyms = hdr[20] & 0xff;
            for (int i = 0; i < nKeySyms; i++) {
                if (pos + 8 > body.length) return false;
                int kt0 = body[pos] & 0xff;
                int groups = body[pos + 4] & 0x0f;
                int width = body[pos + 5] & 0xff;
                int nSyms = getU16(body, pos + 6);
                pos += 8;
                if (nSyms > (body.length - pos) / 4) return false;
                int kc = firstKeySym + i;
                if (kc >= 0 && kc < 256) {
                    if (kt0 != 0 || width > 1 || groups > 1) softUnsafe[kc] = true;
                    boolean anyNonZero = false;
                    boolean firstUnicode = false;
                    boolean otherNonZero = false;
                    for (int j = 0; j < nSyms; j++) {
                        int sym = getU32(body, pos + j * 4);
                        if (sym != 0) {
                            anyNonZero = true;
                            if (j == 0 && (sym & 0xff000000) == 0x01000000) firstUnicode = true;
                            else otherNonZero = true;
                        }
                    }
                    if (anyNonZero) {
                        if (firstUnicode && !otherNonZero) unicodeOwned[kc] = true;
                        else occupied[kc] = true;
                    }
                }
                pos += nSyms * 4;
            }
        }

        if ((present & 0x10) != 0) { /* KeyActions */
            int firstKeyAct = hdr[21] & 0xff;
            int totalActs = getU16(hdr, 22);
            int nKeyAct = hdr[24] & 0xff;
            int countBytes = align4(nKeyAct);
            if (countBytes > body.length - pos) return false;
            for (int i = 0; i < nKeyAct; i++) {
                int kc = firstKeyAct + i;
                if (kc >= 0 && kc < 256 && (body[pos + i] & 0xff) > 0) hardUnsafe[kc] = true;
            }
            pos += countBytes;
            if (totalActs > (body.length - pos) / 8) return false;
            pos += totalActs * 8;
        }

        if ((present & 0x20) != 0) { /* KeyBehaviors */
            int totalBeh = hdr[27] & 0xff;
            int skip = totalBeh * 4;
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x40) != 0) { /* VirtualMods */
            int vmods = getU16(body, 6);
            int skip = align4(Integer.bitCount(vmods));
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x08) != 0) { /* ExplicitComponents */
            int totalExp = hdr[30] & 0xff;
            int skip = align4(totalExp * 2);
            if (skip > body.length - pos) return false;
            pos += skip;
        }

        if ((present & 0x04) != 0) { /* ModifierMap */
            int totalMod = body[1] & 0xff;
            int bytes = align4(totalMod * 2);
            if (bytes > body.length - pos) return false;
            for (int i = 0; i < totalMod; i++) {
                int kc = body[pos + i * 2] & 0xff;
                int mods = body[pos + i * 2 + 1] & 0xff;
                if (kc > 0 && mods != 0) hardUnsafe[kc] = true;
            }
            pos += bytes;
        }

        return true;
    }

    /**
     * Selects up to maxSlots safe keycodes scanning descending from maxKc to max(minKc + 1, 9).
     * Tier 1 picks action-free, modifier-free, ONE_LEVEL, non-occupied slots (empty or unicode-owned).
     * If fewer than 4 Tier 1 slots exist, Tier 2 also allows softUnsafe slots, never hardUnsafe/occupied.
     */
    static int[] x11SelectKeycodeSlots(
            int minKc, int maxKc,
            boolean[] hardUnsafe, boolean[] softUnsafe, boolean[] occupied,
            int maxSlots) {
        if (maxSlots <= 0 || hardUnsafe == null || softUnsafe == null || occupied == null) return new int[0];
        int hi = Math.min(maxKc, 255);
        int lo = Math.max(minKc + 1, 9);
        if (hi < lo) return new int[0];
        int[] out = new int[maxSlots];
        int n = 0;
        for (int kc = hi; kc >= lo && n < maxSlots; kc--) {
            if (!hardUnsafe[kc] && !softUnsafe[kc] && !occupied[kc]) out[n++] = kc;
        }
        if (n < 4) {
            for (int kc = hi; kc >= lo && n < maxSlots; kc--) {
                if (!hardUnsafe[kc] && softUnsafe[kc] && !occupied[kc]) out[n++] = kc;
            }
        }
        return Arrays.copyOf(out, n);
    }

    static byte[] x11TestKeyEvent(int xtestMajor, boolean press, int keycode) {
        byte[] b = new byte[36];
        b[0] = (byte) xtestMajor;
        b[1] = 2; /* X_XTestFakeInput */
        b[2] = 9; /* 9 * 4 = 36 bytes */
        b[4] = (byte) (press ? 2 : 3); /* KeyPress / KeyRelease */
        b[5] = (byte) keycode;
        return b;
    }

    static byte[] x11SendXkbNewKeyboardNotify(int window, int xkbEventBase, int deviceId, int minKc, int maxKc) {
        byte[] b = new byte[44];
        b[0] = 25; /* SendEvent */
        b[2] = 11; /* 11 * 4 = 44 bytes */
        putU32(b, 4, window);
        /* event-mask = 0 delivers directly to the client that created destination window. */
        int e = 12;
        b[e] = (byte) xkbEventBase;
        b[e + 1] = 0; /* XkbNewKeyboardNotify */
        b[e + 8] = (byte) deviceId;
        b[e + 9] = (byte) deviceId;
        b[e + 10] = (byte) minKc;
        b[e + 11] = (byte) maxKc;
        b[e + 12] = (byte) minKc;
        b[e + 13] = (byte) maxKc;
        b[e + 16] = 7; /* XkbNKN_KeycodesMask | GeometryMask | DeviceIDMask */
        return b;
    }
}
