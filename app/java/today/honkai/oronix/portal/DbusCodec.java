package today.honkai.oronix.portal;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Pure-Java D-Bus wire protocol v1 codec and xdg-desktop-portal helpers (no Android deps). */
public final class DbusCodec {
    static final int TYPE_METHOD_CALL = 1;
    static final int TYPE_METHOD_RETURN = 2;
    static final int TYPE_ERROR = 3;
    static final int TYPE_SIGNAL = 4;
    static final int FLAG_NO_REPLY_EXPECTED = 1;

    static final int HDR_PATH = 1;
    static final int HDR_INTERFACE = 2;
    static final int HDR_MEMBER = 3;
    static final int HDR_ERROR_NAME = 4;
    static final int HDR_REPLY_SERIAL = 5;
    static final int HDR_DESTINATION = 6;
    static final int HDR_SENDER = 7;
    static final int HDR_SIGNATURE = 8;
    static final int HDR_UNIX_FDS = 9;

    static final int MAX_HEADER_FIELDS = 64 * 1024;
    static final int MAX_BODY = 2 * 1024 * 1024;
    static final int MAX_UNIX_FDS = 16;
    static final int MAX_DEPTH = 64;
    private static final int[] EMPTY_FDS = new int[0];
    static final String PORTAL_PATH = "/org/freedesktop/portal/desktop";
    static final String REQUEST_PREFIX = "/org/freedesktop/portal/desktop/request/";
    static final String IFACE_PEER = "org.freedesktop.DBus.Peer";
    static final String IFACE_INTROSPECT = "org.freedesktop.DBus.Introspectable";
    static final String IFACE_PROPS = "org.freedesktop.DBus.Properties";
    static final String IFACE_OPEN_URI = "org.freedesktop.portal.OpenURI";
    static final String IFACE_FILE_CHOOSER = "org.freedesktop.portal.FileChooser";
    static final String IFACE_SETTINGS = "org.freedesktop.portal.Settings";
    static final String NS_APPEARANCE = "org.freedesktop.appearance";
    static final String NS_GNOME_INTERFACE = "org.gnome.desktop.interface";
    static final String NS_GNOME_A11Y_INTERFACE = "org.gnome.desktop.a11y.interface";
    static final String KEY_COLOR_SCHEME = "color-scheme";
    static final String KEY_CONTRAST = "contrast";
    static final String KEY_REDUCED_MOTION = "reduced-motion";
    static final String KEY_CLOCK_FORMAT = "clock-format";
    static final String KEY_ENABLE_ANIMATIONS = "enable-animations";
    static final String KEY_TEXT_SCALING_FACTOR = "text-scaling-factor";
    static final String KEY_HIGH_CONTRAST = "high-contrast";
    static final int COLOR_SCHEME_NO_PREFERENCE = 0;
    static final int COLOR_SCHEME_PREFER_DARK = 1;
    static final int COLOR_SCHEME_PREFER_LIGHT = 2;
    static final int CONTRAST_NO_PREFERENCE = 0;
    static final int REDUCED_MOTION_NO_PREFERENCE = 0;
    static final int REDUCED_MOTION_REDUCED = 1;
    static final double DEFAULT_TEXT_SCALING_FACTOR = 1.0;

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final String XML_HEAD =
        "<!DOCTYPE node PUBLIC \"-//freedesktop//DTD D-BUS Object Introspection 1.0//EN\" "
        + "\"http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd\">\n";
    private static final String XML_STD =
        "<interface name=\"" + IFACE_PEER + "\">"
        + "<method name=\"Ping\"/>"
        + "<method name=\"GetMachineId\"><arg type=\"s\" name=\"machine_uuid\" direction=\"out\"/></method>"
        + "</interface>"
        + "<interface name=\"" + IFACE_INTROSPECT + "\">"
        + "<method name=\"Introspect\"><arg type=\"s\" name=\"xml_data\" direction=\"out\"/></method>"
        + "</interface>";
    private static final String XML_DESKTOP_PREFIX = XML_HEAD + "<node>" + XML_STD
        + "<interface name=\"" + IFACE_PROPS + "\">"
        + "<method name=\"Get\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"out\"/></method>"
        + "<method name=\"Set\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"in\"/></method>"
        + "<method name=\"GetAll\"><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"out\"/></method>"
        + "</interface>"
        + "<interface name=\"" + IFACE_OPEN_URI + "\">"
        + "<method name=\"OpenURI\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"in\"/><arg type=\"o\" direction=\"out\"/></method>"
        + "<method name=\"OpenFile\"><arg type=\"s\" direction=\"in\"/><arg type=\"h\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"in\"/><arg type=\"o\" direction=\"out\"/></method>"
        + "<method name=\"SchemeSupported\"><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"in\"/><arg type=\"b\" direction=\"out\"/></method>"
        + "<property name=\"version\" type=\"u\" access=\"read\"/>"
        + "</interface>";
    private static final String XML_IFACE_FILE_CHOOSER =
        "<interface name=\"" + IFACE_FILE_CHOOSER + "\">"
        + "<method name=\"OpenFile\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"in\"/><arg type=\"o\" direction=\"out\"/></method>"
        + "<method name=\"SaveFile\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"a{sv}\" direction=\"in\"/><arg type=\"o\" direction=\"out\"/></method>"
        + "<property name=\"version\" type=\"u\" access=\"read\"/>"
        + "</interface>";
    private static final String XML_DESKTOP_SUFFIX =
        "<interface name=\"" + IFACE_SETTINGS + "\">"
        + "<method name=\"ReadAll\"><arg type=\"as\" direction=\"in\"/><arg type=\"a{sa{sv}}\" direction=\"out\"/></method>"
        + "<method name=\"Read\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"out\"/></method>"
        + "<method name=\"ReadOne\"><arg type=\"s\" direction=\"in\"/><arg type=\"s\" direction=\"in\"/><arg type=\"v\" direction=\"out\"/></method>"
        + "<signal name=\"SettingChanged\"><arg type=\"s\"/><arg type=\"s\"/><arg type=\"v\"/></signal>"
        + "<property name=\"version\" type=\"u\" access=\"read\"/>"
        + "</interface>"
        + "<node name=\"request\"/>"
        + "</node>";
    private static final String XML_DESKTOP = XML_DESKTOP_PREFIX + XML_IFACE_FILE_CHOOSER + XML_DESKTOP_SUFFIX;
    private static final String XML_DESKTOP_NO_FILE_CHOOSER = XML_DESKTOP_PREFIX + XML_DESKTOP_SUFFIX;
    private static final String XML_REQUEST = XML_HEAD + "<node>" + XML_STD
        + "<interface name=\"org.freedesktop.portal.Request\">"
        + "<method name=\"Close\"/>"
        + "<signal name=\"Response\"><arg type=\"u\"/><arg type=\"a{sv}\"/></signal>"
        + "</interface></node>";

    interface FdSource {
        int[] takeFds(int count) throws IOException;
    }

    static final class Variant {
        final String sig;
        final Object value;

        Variant(String sig, Object value) {
            this.sig = sig;
            this.value = value;
        }
    }

    static final class Message {
        int type;
        int flags;
        boolean bigEndian;
        int serial;
        int replySerial;
        String path;
        String iface;
        String member;
        String errorName;
        String destination;
        String sender;
        String signature = "";
        int unixFds;
        int[] fds = EMPTY_FDS;
        byte[] body = new byte[0];

        Reader bodyReader() {
            return new Reader(body, bigEndian);
        }

        int fdAt(int index) throws IOException {
            if (index < 0 || index >= fds.length) {
                throw new IOException("Invalid D-Bus UNIX_FD index: " + index + " (count=" + fds.length + ")");
            }
            return fds[index];
        }
    }

    static Message readMessage(InputStream in) throws IOException {
        byte[] hdr = new byte[16];
        int first = in.read(hdr, 0, 16);
        if (first < 0) return null;
        if (first < 16) readFully(in, hdr, first, 16 - first);

        boolean be;
        if (hdr[0] == 'l') be = false;
        else if (hdr[0] == 'B') be = true;
        else throw new IOException("Invalid D-Bus endian byte: " + (hdr[0] & 0xff));

        int version = hdr[3] & 0xff;
        if (version != 1) throw new IOException("Unsupported D-Bus version: " + version);

        int bodyLen = getInt(hdr, 4, be);
        int serial = getInt(hdr, 8, be);
        int fieldsLen = getInt(hdr, 12, be);
        if (serial == 0) throw new IOException("Zero D-Bus serial");
        if (bodyLen < 0 || bodyLen > MAX_BODY) throw new IOException("Invalid D-Bus body length: " + bodyLen);
        if (fieldsLen < 0 || fieldsLen > MAX_HEADER_FIELDS) {
            throw new IOException("Invalid D-Bus header length: " + fieldsLen);
        }

        int pad = (8 - (fieldsLen & 7)) & 7;
        byte[] fieldsBuf = new byte[fieldsLen + pad];
        readFully(in, fieldsBuf, 0, fieldsBuf.length);
        byte[] body = new byte[bodyLen];
        if (bodyLen > 0) readFully(in, body, 0, bodyLen);

        Message m = new Message();
        m.type = hdr[1] & 0xff;
        m.flags = hdr[2] & 0xff;
        m.bigEndian = be;
        m.serial = serial;
        m.body = body;

        /* Offset 16 is 8-byte aligned, so relative alignment matches message alignment. */
        Reader r = new Reader(fieldsBuf, be, fieldsLen);
        while (r.pos < fieldsLen) {
            r.align(8);
            int code = r.readByte();
            Variant v = r.readVariant(1);
            switch (code) {
                case HDR_PATH: if ("o".equals(v.sig)) m.path = (String) v.value; break;
                case HDR_INTERFACE: if ("s".equals(v.sig)) m.iface = (String) v.value; break;
                case HDR_MEMBER: if ("s".equals(v.sig)) m.member = (String) v.value; break;
                case HDR_ERROR_NAME: if ("s".equals(v.sig)) m.errorName = (String) v.value; break;
                case HDR_REPLY_SERIAL: if ("u".equals(v.sig)) m.replySerial = (Integer) v.value; break;
                case HDR_DESTINATION: if ("s".equals(v.sig)) m.destination = (String) v.value; break;
                case HDR_SENDER: if ("s".equals(v.sig)) m.sender = (String) v.value; break;
                case HDR_SIGNATURE: if ("g".equals(v.sig)) m.signature = (String) v.value; break;
                case HDR_UNIX_FDS:
                    if (!"u".equals(v.sig)) throw new IOException("Invalid UNIX_FDS header type: " + v.sig);
                    m.unixFds = (Integer) v.value;
                    break;
                default: break;
            }
        }
        if (m.unixFds < 0 || m.unixFds > MAX_UNIX_FDS) {
            throw new IOException("Invalid D-Bus UNIX_FDS count: " + m.unixFds);
        }
        if (m.unixFds > 0) {
            if (!(in instanceof FdSource)) {
                throw new IOException("D-Bus message carries UNIX_FDS without FD transport");
            }
            int[] taken = ((FdSource) in).takeFds(m.unixFds);
            if (taken == null || taken.length != m.unixFds) {
                throw new IOException("Missing D-Bus UNIX_FDS");
            }
            m.fds = taken;
        }
        return m;
    }

    static byte[] buildMessage(int type, int flags, int serial, String path, String iface,
                               String member, String errorName, int replySerial, String dest,
                               String bodySig, byte[] body) {
        int bodyLen = body != null ? body.length : 0;
        Writer w = new Writer(96 + bodyLen);
        w.writeByte('l');
        w.writeByte(type);
        w.writeByte(flags);
        w.writeByte(1);
        w.writeUint32(bodyLen);
        w.writeUint32(serial);

        int[] arr = w.beginArray(8);
        if (path != null) w.writeHeaderField(HDR_PATH, "o", path);
        if (iface != null) w.writeHeaderField(HDR_INTERFACE, "s", iface);
        if (member != null) w.writeHeaderField(HDR_MEMBER, "s", member);
        if (errorName != null) w.writeHeaderField(HDR_ERROR_NAME, "s", errorName);
        if (replySerial != 0) w.writeHeaderFieldUint32(HDR_REPLY_SERIAL, replySerial);
        if (dest != null) w.writeHeaderField(HDR_DESTINATION, "s", dest);
        if (bodySig != null && !bodySig.isEmpty()) w.writeHeaderField(HDR_SIGNATURE, "g", bodySig);
        w.endArray(arr);
        w.align(8);
        if (bodyLen > 0) w.writeRaw(body);
        return w.toByteArray();
    }

    static byte[] readLineCrlf(InputStream in, int maxLen) throws IOException {
        byte[] buf = new byte[Math.min(maxLen, 256)];
        int n = 0;
        while (n < maxLen) {
            int b = in.read();
            if (b < 0) throw new EOFException("EOF during D-Bus SASL auth");
            if (n == buf.length) buf = Arrays.copyOf(buf, Math.min(maxLen, buf.length * 2));
            buf[n++] = (byte) b;
            if (n >= 2 && buf[n - 2] == '\r' && buf[n - 1] == '\n') {
                return Arrays.copyOf(buf, n - 2);
            }
        }
        throw new IOException("D-Bus SASL line too long");
    }

    private static void readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(dst, off + got, len - got);
            if (n < 0) throw new EOFException("Truncated D-Bus message");
            got += n;
        }
    }

    private static int getInt(byte[] b, int off, boolean be) {
        if (be) {
            return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
        }
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
            | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    static int alignment(char c) throws IOException {
        switch (c) {
            case 'y': case 'g': case 'v': return 1;
            case 'n': case 'q': return 2;
            case 'b': case 'i': case 'u': case 'h': case 's': case 'o': case 'a': return 4;
            case 'x': case 't': case 'd': case '(': case '{': return 8;
            default: throw new IOException("Unknown D-Bus type: " + c);
        }
    }

    static int completeTypeEnd(String sig, int start, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("D-Bus signature too deep");
        if (start < 0 || start >= sig.length()) throw new IOException("Empty D-Bus type in: " + sig);
        char c = sig.charAt(start);
        switch (c) {
            case 'y': case 'b': case 'n': case 'q': case 'i': case 'u':
            case 'x': case 't': case 'd': case 's': case 'o': case 'g':
            case 'v': case 'h':
                return start + 1;
            case 'a':
                if (start + 1 >= sig.length()) throw new IOException("Dangling array in: " + sig);
                return completeTypeEnd(sig, start + 1, depth + 1);
            case '(': {
                int p = start + 1;
                if (p >= sig.length() || sig.charAt(p) == ')') throw new IOException("Empty struct in: " + sig);
                while (p < sig.length() && sig.charAt(p) != ')') p = completeTypeEnd(sig, p, depth + 1);
                if (p >= sig.length()) throw new IOException("Unclosed struct in: " + sig);
                return p + 1;
            }
            case '{': {
                int kEnd = completeTypeEnd(sig, start + 1, depth + 1);
                int vEnd = completeTypeEnd(sig, kEnd, depth + 1);
                if (vEnd >= sig.length() || sig.charAt(vEnd) != '}') {
                    throw new IOException("Invalid dict entry in: " + sig);
                }
                return vEnd + 1;
            }
            default:
                throw new IOException("Invalid D-Bus signature char '" + c + "' in: " + sig);
        }
    }

    static final class Reader {
        private final byte[] buf;
        private final boolean be;
        private final int limit;
        int pos;

        Reader(byte[] buf, boolean be) {
            this(buf, be, buf.length);
        }

        Reader(byte[] buf, boolean be, int limit) {
            this.buf = buf;
            this.be = be;
            this.limit = limit;
        }

        void align(int a) throws IOException {
            int rem = pos & (a - 1);
            if (rem != 0) {
                int next = pos + (a - rem);
                if (next < pos || next > limit) throw new IOException("D-Bus alignment past end");
                pos = next;
            }
        }

        private void need(int n) throws IOException {
            if (n < 0 || n > limit - pos) throw new IOException("D-Bus read past end");
        }

        int readByte() throws IOException {
            need(1);
            return buf[pos++] & 0xff;
        }

        int readUint16() throws IOException {
            align(2);
            need(2);
            int v = be ? (((buf[pos] & 0xff) << 8) | (buf[pos + 1] & 0xff))
                : ((buf[pos] & 0xff) | ((buf[pos + 1] & 0xff) << 8));
            pos += 2;
            return v;
        }

        int readUint32() throws IOException {
            align(4);
            need(4);
            int v = getInt(buf, pos, be);
            pos += 4;
            return v;
        }

        int readUnixFd() throws IOException {
            return readUint32();
        }

        long readUint64() throws IOException {
            align(8);
            need(8);
            long lo, hi;
            if (be) {
                hi = getInt(buf, pos, true) & 0xffffffffL;
                lo = getInt(buf, pos + 4, true) & 0xffffffffL;
            } else {
                lo = getInt(buf, pos, false) & 0xffffffffL;
                hi = getInt(buf, pos + 4, false) & 0xffffffffL;
            }
            pos += 8;
            return (hi << 32) | lo;
        }

        boolean readBool() throws IOException {
            int v = readUint32();
            if (v != 0 && v != 1) throw new IOException("Invalid D-Bus boolean: " + v);
            return v == 1;
        }

        String readString() throws IOException {
            int len = readUint32();
            if (len < 0 || len > limit - pos - 1) throw new IOException("Invalid D-Bus string len: " + len);
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            if (buf[pos + len] != 0) throw new IOException("Missing NUL on D-Bus string");
            pos += len + 1;
            return s;
        }

        String readSignature() throws IOException {
            int len = readByte();
            if (len > limit - pos - 1) throw new IOException("Invalid D-Bus signature len: " + len);
            String s = new String(buf, pos, len, StandardCharsets.US_ASCII);
            if (buf[pos + len] != 0) throw new IOException("Missing NUL on D-Bus signature");
            pos += len + 1;
            return s;
        }

        Variant readVariant(int depth) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("D-Bus variant too deep");
            String sig = readSignature();
            int end = completeTypeEnd(sig, 0, depth);
            if (end != sig.length()) throw new IOException("Variant must hold one type: " + sig);
            return new Variant(sig, readValue(sig, depth + 1));
        }

        List<String> readStringArray() throws IOException {
            int byteLen = readUint32();
            if (byteLen < 0 || byteLen > limit - pos) throw new IOException("Invalid string array len");
            int end = pos + byteLen;
            List<String> out = new ArrayList<>();
            while (pos < end) out.add(readString());
            if (pos != end) throw new IOException("Misaligned string array");
            return out;
        }

        Map<String, Variant> readVarDict() throws IOException {
            int byteLen = readUint32();
            align(8);
            if (byteLen < 0 || byteLen > limit - pos) throw new IOException("Invalid vardict len");
            int end = pos + byteLen;
            Map<String, Variant> out = new LinkedHashMap<>();
            while (pos < end) {
                align(8);
                String k = readString();
                Variant v = readVariant(1);
                out.put(k, v);
            }
            if (pos != end) throw new IOException("Misaligned vardict");
            return out;
        }

        Object readValue(String sig, int depth) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("D-Bus value too deep");
            char c = sig.charAt(0);
            switch (c) {
                case 'y': return (byte) readByte();
                case 'b': return readBool();
                case 'n': return (short) readUint16();
                case 'q': return readUint16();
                case 'i': case 'u': case 'h': return readUint32();
                case 'x': case 't': return readUint64();
                case 'd': return Double.longBitsToDouble(readUint64());
                case 's': case 'o': return readString();
                case 'g': return readSignature();
                case 'v': return readVariant(depth + 1);
                case 'a': {
                    int byteLen = readUint32();
                    String elem = sig.substring(1);
                    if ("y".equals(elem)) {
                        need(byteLen);
                        byte[] out = Arrays.copyOfRange(buf, pos, pos + byteLen);
                        pos += byteLen;
                        return out;
                    }
                    align(alignment(elem.charAt(0)));
                    need(byteLen);
                    int end = pos + byteLen;
                    if (elem.charAt(0) == '{') {
                        int kEnd = completeTypeEnd(elem, 1, depth + 1);
                        String kSig = elem.substring(1, kEnd);
                        String vSig = elem.substring(kEnd, elem.length() - 1);
                        Map<Object, Object> map = new LinkedHashMap<>();
                        while (pos < end) {
                            align(8);
                            Object k = readValue(kSig, depth + 1);
                            Object v = readValue(vSig, depth + 1);
                            map.put(k, v);
                        }
                        if (pos != end) throw new IOException("Dict array overrun");
                        return map;
                    }
                    List<Object> list = new ArrayList<>();
                    while (pos < end) list.add(readValue(elem, depth + 1));
                    if (pos != end) throw new IOException("Array overrun");
                    return list;
                }
                case '(': {
                    align(8);
                    List<Object> fields = new ArrayList<>();
                    int p = 1;
                    while (p < sig.length() - 1) {
                        int next = completeTypeEnd(sig, p, depth + 1);
                        fields.add(readValue(sig.substring(p, next), depth + 1));
                        p = next;
                    }
                    return fields.toArray();
                }
                default:
                    throw new IOException("Unsupported D-Bus type: " + sig);
            }
        }
    }

    static final class Writer {
        private byte[] buf;
        private int len;

        Writer() {
            this(64);
        }

        Writer(int cap) {
            this.buf = new byte[Math.max(16, cap)];
        }

        private void grow(int extra) {
            int need = len + extra;
            if (need <= buf.length) return;
            int ncap = buf.length;
            while (ncap < need) ncap <<= 1;
            buf = Arrays.copyOf(buf, ncap);
        }

        void align(int a) {
            int rem = len & (a - 1);
            if (rem != 0) {
                int pad = a - rem;
                grow(pad);
                Arrays.fill(buf, len, len + pad, (byte) 0);
                len += pad;
            }
        }

        void writeByte(int v) {
            grow(1);
            buf[len++] = (byte) v;
        }

        void writeBool(boolean v) {
            writeUint32(v ? 1 : 0);
        }

        void writeUint32(int v) {
            align(4);
            grow(4);
            putIntLE(len, v);
            len += 4;
        }

        void writeUint64(long v) {
            align(8);
            grow(8);
            putIntLE(len, (int) v);
            putIntLE(len + 4, (int) (v >>> 32));
            len += 8;
        }

        void writeDouble(double v) {
            writeUint64(Double.doubleToRawLongBits(v));
        }

        private void putIntLE(int off, int v) {
            buf[off] = (byte) v;
            buf[off + 1] = (byte) (v >>> 8);
            buf[off + 2] = (byte) (v >>> 16);
            buf[off + 3] = (byte) (v >>> 24);
        }

        void writeRaw(byte[] data) {
            grow(data.length);
            System.arraycopy(data, 0, buf, len, data.length);
            len += data.length;
        }

        void writeString(String s) {
            if (s.indexOf('\0') >= 0) throw new IllegalArgumentException("NUL in D-Bus string");
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            writeUint32(b.length);
            grow(b.length + 1);
            System.arraycopy(b, 0, buf, len, b.length);
            len += b.length;
            buf[len++] = 0;
        }

        void writeSignature(String sig) {
            byte[] b = sig.getBytes(StandardCharsets.US_ASCII);
            if (b.length > 255) throw new IllegalArgumentException("D-Bus signature too long");
            grow(b.length + 2);
            buf[len++] = (byte) b.length;
            System.arraycopy(b, 0, buf, len, b.length);
            len += b.length;
            buf[len++] = 0;
        }

        void writeVariantUint32(int v) {
            writeSignature("u");
            writeUint32(v);
        }

        void writeVariantBool(boolean v) {
            writeSignature("b");
            writeBool(v);
        }

        void writeVariantString(String v) {
            writeSignature("s");
            writeString(v);
        }

        void writeVariantDouble(double v) {
            writeSignature("d");
            writeDouble(v);
        }

        void writeVariant(Variant v) {
            if (v == null || v.sig == null) {
                throw new IllegalArgumentException("Null D-Bus variant");
            }
            switch (v.sig) {
                case "u":
                    writeVariantUint32(((Number) v.value).intValue());
                    break;
                case "b":
                    writeVariantBool(Boolean.TRUE.equals(v.value));
                    break;
                case "s":
                    writeVariantString((String) v.value);
                    break;
                case "d":
                    writeVariantDouble(((Number) v.value).doubleValue());
                    break;
                default:
                    throw new IllegalArgumentException("Unsupported D-Bus variant signature: " + v.sig);
            }
        }

        /* Deprecated org.freedesktop.portal.Settings.Read wraps the value in two variant layers. */
        void writeDoubleWrappedVariant(Variant v) {
            writeSignature("v");
            writeVariant(v);
        }

        /* Deprecated org.freedesktop.portal.Settings.Read wraps the value in two variant layers. */
        void writeVariantDoubleUint32(int v) {
            writeSignature("v");
            writeVariantUint32(v);
        }

        void writeStringArray(List<String> items) {
            int[] arr = beginArray(4);
            for (String s : items) writeString(s);
            endArray(arr);
        }

        void writeVariantStringArray(List<String> items) {
            writeSignature("as");
            writeStringArray(items);
        }

        /* D-Bus aligns to element alignment even when array byte length is 0; padding is excluded from length. */
        int[] beginArray(int elemAlign) {
            align(4);
            int lenPos = len;
            writeUint32(0);
            align(elemAlign);
            return new int[]{ lenPos, len };
        }

        void endArray(int[] mark) {
            putIntLE(mark[0], len - mark[1]);
        }

        void writeHeaderField(int code, String sig, String val) {
            align(8);
            writeByte(code);
            writeSignature(sig);
            if ("g".equals(sig)) writeSignature(val);
            else writeString(val);
        }

        void writeHeaderFieldUint32(int code, int val) {
            align(8);
            writeByte(code);
            writeVariantUint32(val);
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, len);
        }
    }

    static String hexEncode(String ascii) {
        byte[] b = ascii.getBytes(StandardCharsets.US_ASCII);
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0xf];
        }
        return new String(out);
    }

    static String makeRequestHandle(String sender, String handleToken, int fallbackSeq) {
        StringBuilder sb = new StringBuilder(REQUEST_PREFIX);
        String s = sender != null ? sender : "";
        int start = s.startsWith(":") ? 1 : 0;
        if (start >= s.length()) {
            sb.append("anon");
        } else {
            for (int i = start; i < s.length(); i++) {
                char c = s.charAt(i);
                sb.append(isPathChar(c) ? c : '_');
            }
        }
        sb.append('/');
        if (isValidPathElem(handleToken)) sb.append(handleToken);
        else sb.append("oronix_").append(fallbackSeq);
        return sb.toString();
    }

    static boolean isValidPathElem(String s) {
        if (s == null || s.isEmpty() || s.length() > 128) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!isPathChar(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isPathChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
            || (c >= '0' && c <= '9') || c == '_';
    }

    static boolean matchesNamespace(String target, List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) return true;
        for (String p : patterns) {
            if (p == null) continue;
            if (p.isEmpty() || "*".equals(p) || target.equals(p)) return true;
            if (p.endsWith("*") && target.startsWith(p.substring(0, p.length() - 1))) return true;
        }
        return false;
    }

    static boolean isAllowedUriScheme(String scheme) {
        if (scheme == null) return false;
        String s = scheme.toLowerCase(Locale.US);
        return "http".equals(s) || "https".equals(s) || "mailto".equals(s)
            || "tel".equals(s) || "file".equals(s);
    }

    static boolean isAllowedOpenUri(String uri) {
        if (uri == null || uri.isEmpty() || uri.length() > 8192) return false;
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x1f || c == 0x7f) return false;
        }
        int colon = uri.indexOf(':');
        if (colon <= 0) return false;
        for (int i = 0; i < colon; i++) {
            char c = uri.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (i > 0 && ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.'));
            if (!ok) return false;
        }
        String scheme = uri.substring(0, colon).toLowerCase(Locale.US);
        if (!isAllowedUriScheme(scheme)) return false;
        if ("http".equals(scheme) || "https".equals(scheme)) {
            return uri.regionMatches(colon, "://", 0, 3) && uri.length() > colon + 3;
        }
        if ("file".equals(scheme)) {
            if (!uri.regionMatches(colon, "://", 0, 3)) return false;
            int end = uri.length();
            int q = uri.indexOf('?', colon + 3);
            if (q >= 0 && q < end) end = q;
            int h = uri.indexOf('#', colon + 3);
            if (h >= 0 && h < end) end = h;
            String rest = uri.substring(colon + 3, end);
            if (rest.startsWith("/")) return rest.length() > 1;
            int slash = rest.indexOf('/');
            if (slash <= 0) return false;
            String host = rest.substring(0, slash);
            return "localhost".equalsIgnoreCase(host) && rest.length() > slash + 1;
        }
        return uri.length() > colon + 1;
    }

    public static String fileUri(String guestPath) {
        String p = guestPath.startsWith("/") ? guestPath : ("/" + guestPath);
        byte[] bytes = p.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(7 + bytes.length);
        sb.append("file://");
        for (byte raw : bytes) {
            int b = raw & 0xff;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                || b == '-' || b == '.' || b == '_' || b == '~' || b == '/') {
                sb.append((char) b);
            } else {
                sb.append('%').append(HEX[b >>> 4]).append(HEX[b & 0xf]);
            }
        }
        return sb.toString();
    }

    public static String sanitizeFileName(String raw, String fallback) {
        String s = raw != null ? raw : "";
        int sl = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (sl >= 0) s = s.substring(sl + 1);
        StringBuilder sb = new StringBuilder(Math.min(s.length(), 180));
        for (int i = 0; i < s.length() && sb.length() < 180; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        String out = sb.toString().trim();
        if (out.isEmpty() || ".".equals(out) || "..".equals(out)) return fallback;
        return out;
    }

    /** Maps a host path to its guest path using longest matching host prefix in "host:guest" binds. */
    static String mapHostToGuest(String hostPath, String[] binds) {
        if (hostPath == null || hostPath.isEmpty() || binds == null) return null;
        String norm = trimTrailingSlash(hostPath);
        int bestLen = -1;
        String bestGuest = null;
        for (String spec : binds) {
            if (spec == null) continue;
            int c = spec.indexOf(':');
            if (c <= 0 || c >= spec.length() - 1) continue;
            String hp = trimTrailingSlash(spec.substring(0, c));
            String gp = trimTrailingSlash(spec.substring(c + 1));
            if (!gp.startsWith("/")) continue;
            boolean match = norm.equals(hp)
                || ("/".equals(hp) ? norm.startsWith("/") : norm.startsWith(hp + "/"));
            if (match && hp.length() > bestLen) {
                bestLen = hp.length();
                String rest = norm.substring("/".equals(hp) ? 0 : hp.length());
                bestGuest = "/".equals(gp) && !rest.isEmpty() ? rest : (gp + rest);
            }
        }
        return bestGuest;
    }

    private static String trimTrailingSlash(String p) {
        int end = p.length();
        while (end > 1 && p.charAt(end - 1) == '/') end--;
        return end == p.length() ? p : p.substring(0, end);
    }

    static final class FileFilter {
        final String name;
        final List<String> globs;
        final List<String> mimes;

        FileFilter(String name, List<String> globs, List<String> mimes) {
            this.name = name != null ? name : "";
            this.globs = globs != null ? Collections.unmodifiableList(new ArrayList<>(globs)) : Collections.emptyList();
            this.mimes = mimes != null ? Collections.unmodifiableList(new ArrayList<>(mimes)) : Collections.emptyList();
        }
    }

    /** Decodes a D-Bus {@code ay} (NUL-terminated UTF-8 path bytes) option, with defensive {@code s} fallback. */
    static String extractBytePath(Map<String, Variant> options, String key) {
        if (options == null || key == null) return null;
        Variant v = options.get(key);
        if (v == null || v.value == null) return null;
        if ("ay".equals(v.sig) && v.value instanceof byte[]) {
            byte[] raw = (byte[]) v.value;
            int len = 0;
            while (len < raw.length && raw[len] != 0) len++;
            if (len == 0) return null;
            return new String(raw, 0, len, StandardCharsets.UTF_8);
        }
        if ("s".equals(v.sig) && v.value instanceof String) {
            String s = (String) v.value;
            int nul = s.indexOf('\0');
            if (nul >= 0) s = s.substring(0, nul);
            return s.isEmpty() ? null : s;
        }
        return null;
    }

    static final int MAX_FILE_FILTERS = 64;
    static final int MAX_PATTERNS_PER_FILTER = 64;

    /**
     * Extracts structured XDG FileChooser filters ({@code current_filter} first if present,
     * followed by deduplicated {@code filters} entries), bounded to {@link #MAX_FILE_FILTERS}
     * filters and {@link #MAX_PATTERNS_PER_FILTER} patterns per filter.
     */
    static List<FileFilter> extractFileFilters(Map<String, Variant> options) {
        if (options == null) return Collections.emptyList();
        List<FileFilter> out = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        Variant cf = options.get("current_filter");
        if (cf != null && "(sa(us))".equals(cf.sig)) {
            FileFilter parsed = parseFileFilter(cf.value);
            if (parsed != null && seenKeys.add(filterDedupKey(parsed))) out.add(parsed);
        }
        Variant fv = options.get("filters");
        if (fv != null && "a(sa(us))".equals(fv.sig) && fv.value instanceof List) {
            for (Object item : (List<?>) fv.value) {
                if (out.size() >= MAX_FILE_FILTERS) break;
                FileFilter parsed = parseFileFilter(item);
                if (parsed != null && seenKeys.add(filterDedupKey(parsed))) out.add(parsed);
            }
        }
        return out;
    }

    private static FileFilter parseFileFilter(Object filterObj) {
        if (!(filterObj instanceof Object[])) return null;
        Object[] tuple = (Object[]) filterObj;
        if (tuple.length < 2 || !(tuple[0] instanceof String) || !(tuple[1] instanceof List)) return null;
        String name = (String) tuple[0];
        Set<String> globs = new LinkedHashSet<>();
        Set<String> mimes = new LinkedHashSet<>();
        for (Object ruleObj : (List<?>) tuple[1]) {
            if (globs.size() + mimes.size() >= MAX_PATTERNS_PER_FILTER) break;
            if (!(ruleObj instanceof Object[])) continue;
            Object[] rule = (Object[]) ruleObj;
            if (rule.length < 2 || !(rule[0] instanceof Integer) || !(rule[1] instanceof String)) continue;
            int kind = (Integer) rule[0];
            String pat = ((String) rule[1]).trim();
            if (pat.isEmpty()) continue;
            if (kind == 0) globs.add(pat);
            else if (kind == 1) mimes.add(pat);
        }
        if (globs.isEmpty() && mimes.isEmpty()) return null;
        return new FileFilter(name, new ArrayList<>(globs), new ArrayList<>(mimes));
    }

    private static String filterDedupKey(FileFilter f) {
        StringBuilder sb = new StringBuilder();
        sb.append(f.name).append('\0');
        for (String g : f.globs) sb.append("0:").append(g).append('\0');
        for (String m : f.mimes) sb.append("1:").append(m).append('\0');
        return sb.toString();
    }

    /** Returns null when unrestricted (* or wildcard filter present or no recognized MIME types). */
    static String[] extractMimeFilters(Map<String, Variant> options, Function<String, String> extToMime) {
        if (options == null) return null;
        Set<String> mimes = new LinkedHashSet<>();
        boolean[] wildcard = { false };
        Variant fv = options.get("filters");
        if (fv != null && "a(sa(us))".equals(fv.sig) && fv.value instanceof List) {
            for (Object item : (List<?>) fv.value) collectFilter(item, mimes, wildcard, extToMime);
        }
        if (mimes.isEmpty() && !wildcard[0]) {
            Variant cf = options.get("current_filter");
            if (cf != null && "(sa(us))".equals(cf.sig)) collectFilter(cf.value, mimes, wildcard, extToMime);
        }
        return (wildcard[0] || mimes.isEmpty()) ? null : mimes.toArray(new String[0]);
    }

    private static void collectFilter(Object filterObj, Set<String> mimes, boolean[] wildcard,
                                      Function<String, String> extToMime) {
        if (!(filterObj instanceof Object[])) return;
        Object[] tuple = (Object[]) filterObj;
        if (tuple.length < 2 || !(tuple[1] instanceof List)) return;
        for (Object ruleObj : (List<?>) tuple[1]) {
            if (!(ruleObj instanceof Object[])) continue;
            Object[] rule = (Object[]) ruleObj;
            if (rule.length < 2 || !(rule[0] instanceof Integer) || !(rule[1] instanceof String)) continue;
            int kind = (Integer) rule[0];
            String pat = (String) rule[1];
            if (kind == 1) {
                if ("*/*".equals(pat)) wildcard[0] = true;
                else if (pat.indexOf('/') > 0) mimes.add(pat);
            } else if (kind == 0) {
                if ("*".equals(pat) || "*.*".equals(pat)) {
                    wildcard[0] = true;
                } else if (pat.startsWith("*.") && pat.indexOf('*', 2) < 0 && pat.indexOf('[', 2) < 0
                    && pat.indexOf('?', 2) < 0 && extToMime != null) {
                    String mime = extToMime.apply(pat.substring(2).toLowerCase(Locale.US));
                    if (mime != null && !mime.isEmpty()) mimes.add(mime);
                }
            }
        }
    }

    static String introspectXml(String path) {
        return introspectXml(path, true);
    }

    static String introspectXml(String path, boolean includeFileChooser) {
        if ("/".equals(path)) return XML_HEAD + "<node><node name=\"org\"/></node>";
        if ("/org".equals(path)) return XML_HEAD + "<node><node name=\"freedesktop\"/></node>";
        if ("/org/freedesktop".equals(path)) return XML_HEAD + "<node><node name=\"portal\"/></node>";
        if ("/org/freedesktop/portal".equals(path)) return XML_HEAD + "<node><node name=\"desktop\"/></node>";
        if (PORTAL_PATH.equals(path)) return includeFileChooser ? XML_DESKTOP : XML_DESKTOP_NO_FILE_CHOOSER;
        if ("/org/freedesktop/portal/desktop/request".equals(path)) return XML_HEAD + "<node/>";
        if (path != null && path.startsWith(REQUEST_PREFIX)) return XML_REQUEST;
        return XML_HEAD + "<node/>";
    }

    static int portalInterfaceVersion(String iface, boolean includeFileChooser) {
        if (IFACE_OPEN_URI.equals(iface)) return 1;
        if (IFACE_FILE_CHOOSER.equals(iface)) return includeFileChooser ? 3 : -1;
        if (IFACE_SETTINGS.equals(iface)) return 2;
        if (IFACE_PEER.equals(iface) || IFACE_INTROSPECT.equals(iface) || IFACE_PROPS.equals(iface)) return 0;
        return -1;
    }

    /** Host-derived snapshot used by {@code org.freedesktop.portal.Settings}. */
    static final class PortalSettings {
        final int colorScheme;
        final Boolean is24HourClock;
        final boolean animationsEnabled;

        PortalSettings(int colorScheme, Boolean is24HourClock, boolean animationsEnabled) {
            this.colorScheme = normalizeColorScheme(colorScheme);
            this.is24HourClock = is24HourClock;
            this.animationsEnabled = animationsEnabled;
        }
    }

    static int normalizeColorScheme(int colorScheme) {
        if (colorScheme == COLOR_SCHEME_PREFER_DARK || colorScheme == COLOR_SCHEME_PREFER_LIGHT) {
            return colorScheme;
        }
        return COLOR_SCHEME_NO_PREFERENCE;
    }

    static String gnomeColorScheme(int colorScheme) {
        int norm = normalizeColorScheme(colorScheme);
        if (norm == COLOR_SCHEME_PREFER_DARK) return "prefer-dark";
        if (norm == COLOR_SCHEME_PREFER_LIGHT) return "prefer-light";
        return "default";
    }

    /**
     * Builds the deterministic {@code namespace -> (key -> Variant)} table served consistently
     * by {@code Settings.ReadAll}, {@code Settings.Read}, and {@code Settings.ReadOne}.
     *
     * <p>Answers official {@code org.freedesktop.appearance} keys ({@code color-scheme},
     * {@code contrast}=0u, {@code reduced-motion}=0u/1u) plus a conservative host-backed/neutral
     * subset of {@code org.gnome.desktop.interface} and {@code org.gnome.desktop.a11y.interface}
     * ({@code color-scheme}, {@code clock-format} when known from host, {@code enable-animations},
     * {@code text-scaling-factor}=1.0, {@code high-contrast}=false). Intentionally omits
     * {@code accent-color}, {@code font-name}, {@code gtk-theme}, {@code icon-theme},
     * {@code cursor-theme}, and {@code gtk-enable-primary-paste} so guest toolkits keep their own
     * fonts, themes, and {@code settings.ini}.
     */
    static Map<String, Map<String, Variant>> buildPortalSettingsMap(PortalSettings s) {
        PortalSettings eff = s != null
            ? s : new PortalSettings(COLOR_SCHEME_NO_PREFERENCE, null, true);

        Map<String, Map<String, Variant>> out = new LinkedHashMap<>();

        Map<String, Variant> appearance = new LinkedHashMap<>();
        appearance.put(KEY_COLOR_SCHEME, new Variant("u", eff.colorScheme));
        appearance.put(KEY_CONTRAST, new Variant("u", CONTRAST_NO_PREFERENCE));
        appearance.put(KEY_REDUCED_MOTION, new Variant("u",
            eff.animationsEnabled ? REDUCED_MOTION_NO_PREFERENCE : REDUCED_MOTION_REDUCED));
        out.put(NS_APPEARANCE, appearance);

        Map<String, Variant> gnomeInterface = new LinkedHashMap<>();
        gnomeInterface.put(KEY_COLOR_SCHEME, new Variant("s", gnomeColorScheme(eff.colorScheme)));
        if (eff.is24HourClock != null) {
            gnomeInterface.put(KEY_CLOCK_FORMAT, new Variant("s", eff.is24HourClock ? "24h" : "12h"));
        }
        gnomeInterface.put(KEY_ENABLE_ANIMATIONS, new Variant("b", eff.animationsEnabled));
        gnomeInterface.put(KEY_TEXT_SCALING_FACTOR, new Variant("d", DEFAULT_TEXT_SCALING_FACTOR));
        out.put(NS_GNOME_INTERFACE, gnomeInterface);

        Map<String, Variant> gnomeA11y = new LinkedHashMap<>();
        gnomeA11y.put(KEY_HIGH_CONTRAST, new Variant("b", Boolean.FALSE));
        out.put(NS_GNOME_A11Y_INTERFACE, gnomeA11y);

        return out;
    }

    static Variant lookupPortalSetting(PortalSettings s, String ns, String key) {
        if (ns == null || key == null) return null;
        Map<String, Variant> entries = buildPortalSettingsMap(s).get(ns);
        return entries != null ? entries.get(key) : null;
    }

    /** Encodes {@code org.freedesktop.portal.Settings.ReadAll} reply body ({@code a{sa{sv}}}). */
    static byte[] encodeSettingsReadAll(PortalSettings s, List<String> patterns) {
        Map<String, Map<String, Variant>> all = buildPortalSettingsMap(s);
        Writer w = new Writer(256);
        int[] outer = w.beginArray(8);
        for (Map.Entry<String, Map<String, Variant>> nsEntry : all.entrySet()) {
            String ns = nsEntry.getKey();
            Map<String, Variant> keys = nsEntry.getValue();
            if (keys.isEmpty() || !matchesNamespace(ns, patterns)) continue;
            w.align(8);
            w.writeString(ns);
            int[] inner = w.beginArray(8);
            for (Map.Entry<String, Variant> kv : keys.entrySet()) {
                w.align(8);
                w.writeString(kv.getKey());
                w.writeVariant(kv.getValue());
            }
            w.endArray(inner);
        }
        w.endArray(outer);
        return w.toByteArray();
    }

    /**
     * Encodes {@code org.freedesktop.portal.Settings.Read} ({@code doubleWrap=true}, {@code v(v)})
     * or {@code ReadOne} ({@code doubleWrap=false}, {@code v}) reply body, or returns {@code null}
     * when the requested setting is absent.
     */
    static byte[] encodeSettingsValue(PortalSettings s, String ns, String key, boolean doubleWrap) {
        Variant v = lookupPortalSetting(s, ns, key);
        if (v == null) return null;
        Writer w = new Writer(32);
        if (doubleWrap) w.writeDoubleWrappedVariant(v);
        else w.writeVariant(v);
        return w.toByteArray();
    }
}
