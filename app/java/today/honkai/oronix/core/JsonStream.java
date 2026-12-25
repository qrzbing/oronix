package today.honkai.oronix.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Minimal byte-buffered streaming JSON reader (pure-JVM, zero Android/org.json dependencies). */
public class JsonStream {
    private static final int JSON_MAX_DEPTH = 64;

    private final InputStream in;
    private final byte[] io = new byte[65536];
    private int pos, len;
    private byte[] str = new byte[4096];
    private int strLen;

    public JsonStream(InputStream in) {
        this.in = in;
    }

    private int nextByte() throws IOException {
        if (pos >= len) {
            len = in.read(io, 0, io.length);
            pos = 0;
            if (len <= 0) {
                len = 0;
                return -1;
            }
        }
        return io[pos++] & 0xff;
    }

    public int peekNonWs() throws IOException {
        while (true) {
            while (pos < len) {
                int b = io[pos] & 0xff;
                if (b > ' ' || (b != ' ' && b != '\n' && b != '\r' && b != '\t')) return b;
                pos++;
            }
            len = in.read(io, 0, io.length);
            pos = 0;
            if (len <= 0) {
                len = 0;
                return -1;
            }
        }
    }

    public boolean tryConsume(char expected) throws IOException {
        if (peekNonWs() == expected) {
            pos++;
            return true;
        }
        return false;
    }

    public void expect(char expected) throws IOException {
        int b = peekNonWs();
        if (b != expected) {
            throw new IOException("expected '" + expected + "' got " + (b < 0 ? "EOF" : ("'" + (char) b + "'")));
        }
        pos++;
    }

    private void appendByte(int b) {
        if (strLen >= str.length) str = Arrays.copyOf(str, str.length * 2);
        str[strLen++] = (byte) b;
    }

    private void appendUtf8CodePoint(int cp) {
        if (cp < 0x80) {
            appendByte(cp);
        } else if (cp < 0x800) {
            appendByte(0xc0 | (cp >> 6));
            appendByte(0x80 | (cp & 0x3f));
        } else if (cp < 0x10000) {
            appendByte(0xe0 | (cp >> 12));
            appendByte(0x80 | ((cp >> 6) & 0x3f));
            appendByte(0x80 | (cp & 0x3f));
        } else {
            appendByte(0xf0 | (cp >> 18));
            appendByte(0x80 | ((cp >> 12) & 0x3f));
            appendByte(0x80 | ((cp >> 6) & 0x3f));
            appendByte(0x80 | (cp & 0x3f));
        }
    }

    private int readHex4() throws IOException {
        int v = 0;
        for (int i = 0; i < 4; i++) {
            int c = nextByte();
            if (c < 0) throw new EOFException("truncated \\u escape");
            int d = (c >= '0' && c <= '9') ? (c - '0')
                : (c >= 'a' && c <= 'f') ? (c - 'a' + 10)
                : (c >= 'A' && c <= 'F') ? (c - 'A' + 10) : -1;
            if (d < 0) throw new IOException("invalid hex in \\u escape");
            v = (v << 4) | d;
        }
        return v;
    }

    public int readStringBytes() throws IOException {
        expect('"');
        strLen = 0;
        while (true) {
            int start = pos;
            while (pos < len) {
                int b = io[pos] & 0xff;
                if (b == '"' || b == '\\') break;
                pos++;
            }
            int chunk = pos - start;
            if (chunk > 0) {
                if (strLen + chunk > str.length) {
                    int cap = str.length;
                    while (cap < strLen + chunk) cap *= 2;
                    str = Arrays.copyOf(str, cap);
                }
                System.arraycopy(io, start, str, strLen, chunk);
                strLen += chunk;
            }
            if (pos >= len) {
                if (nextByte() < 0) throw new EOFException("unterminated string");
                pos--;
                continue;
            }
            int b = io[pos++] & 0xff;
            if (b == '"') return strLen;
            int esc = nextByte();
            if (esc < 0) throw new EOFException("unterminated escape");
            switch (esc) {
                case '"': case '\\': case '/': appendByte(esc); break;
                case 'b': appendByte('\b'); break;
                case 'f': appendByte('\f'); break;
                case 'n': appendByte('\n'); break;
                case 'r': appendByte('\r'); break;
                case 't': appendByte('\t'); break;
                case 'u': {
                    int u1 = readHex4();
                    if (u1 >= 0xd800 && u1 <= 0xdbff) {
                        if (nextByte() == '\\' && nextByte() == 'u') {
                            int u2 = readHex4();
                            if (u2 >= 0xdc00 && u2 <= 0xdfff) {
                                appendUtf8CodePoint(0x10000 + ((u1 - 0xd800) << 10) + (u2 - 0xdc00));
                            } else {
                                appendUtf8CodePoint(0xfffd);
                            }
                        } else {
                            throw new IOException("invalid surrogate pair");
                        }
                    } else {
                        appendUtf8CodePoint(u1);
                    }
                    break;
                }
                default: throw new IOException("invalid escape \\" + (char) esc);
            }
        }
    }

    public String readString() throws IOException {
        readStringBytes();
        return bufString();
    }

    public boolean bufEquals(byte[] expected) {
        if (strLen != expected.length) return false;
        for (int i = 0; i < strLen; i++) if (str[i] != expected[i]) return false;
        return true;
    }

    public String bufString() {
        return strLen == 0 ? "" : new String(str, 0, strLen, StandardCharsets.UTF_8);
    }

    public boolean readBooleanOrSkip() throws IOException {
        int b = peekNonWs();
        if (b == 't') {
            expectLiteral("true");
            return true;
        }
        if (b == 'f') {
            expectLiteral("false");
            return false;
        }
        skipValue(0);
        return false;
    }

    public long readLongOrSkip() throws IOException {
        int b = peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            StringBuilder sb = new StringBuilder(20);
            while (true) {
                int c = peekNonWsRaw();
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    sb.append((char) c);
                    pos++;
                } else break;
            }
            try { return Long.parseLong(sb.toString()); } catch (NumberFormatException e) { return 0L; }
        }
        skipValue(0);
        return 0L;
    }

    public double readDoubleOrSkip() throws IOException {
        int b = peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            StringBuilder sb = new StringBuilder(24);
            while (true) {
                int c = peekNonWsRaw();
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    sb.append((char) c);
                    pos++;
                } else break;
            }
            try {
                double d = Double.parseDouble(sb.toString());
                return Double.isFinite(d) ? d : 0.0;
            } catch (NumberFormatException e) {
                return 0.0;
            }
        }
        skipValue(0);
        return 0.0;
    }

    private int peekNonWsRaw() throws IOException {
        if (pos >= len) {
            len = in.read(io, 0, io.length);
            pos = 0;
            if (len <= 0) { len = 0; return -1; }
        }
        return io[pos] & 0xff;
    }

    private void expectLiteral(String lit) throws IOException {
        for (int i = 0; i < lit.length(); i++) {
            if (nextByte() != lit.charAt(i)) throw new IOException("expected " + lit);
        }
    }

    private void skipString() throws IOException {
        pos++; /* consume opening quote */
        while (true) {
            while (pos < len) {
                int b = io[pos++] & 0xff;
                if (b == '"') return;
                if (b == '\\') {
                    if (nextByte() < 0) throw new EOFException("unterminated escape");
                }
            }
            if (nextByte() < 0) throw new EOFException("unterminated string");
            pos--;
        }
    }

    public void skipValue(int depth) throws IOException {
        if (depth > JSON_MAX_DEPTH) throw new IOException("JSON nesting too deep");
        int b = peekNonWs();
        if (b < 0) throw new EOFException("unexpected EOF");
        if (b == '"') {
            skipString();
        } else if (b == '{') {
            pos++;
            while (!tryConsume('}')) {
                if (peekNonWs() != '"') throw new IOException("expected object key");
                skipString();
                expect(':');
                skipValue(depth + 1);
                if (!tryConsume(',')) { expect('}'); break; }
            }
        } else if (b == '[') {
            pos++;
            while (!tryConsume(']')) {
                skipValue(depth + 1);
                if (!tryConsume(',')) { expect(']'); break; }
            }
        } else if (b == 't') {
            expectLiteral("true");
        } else if (b == 'f') {
            expectLiteral("false");
        } else if (b == 'n') {
            expectLiteral("null");
        } else if (b == '-' || (b >= '0' && b <= '9')) {
            while (true) {
                int c = peekNonWsRaw();
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++;
                } else break;
            }
        } else {
            throw new IOException("unexpected JSON byte: " + (char) b);
        }
    }

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    /**
     * Escapes and wraps {@code s} as a RFC 8259 JSON string literal (returns {@code "\"\""} for {@code null}).
     * Escapes {@code "}, {@code \}, {@code \b}, {@code \f}, {@code \n}, {@code \r}, {@code \t},
     * and all other control characters below {@code 0x20}.
     */
    public static String quoteJson(String s) {
        if (s == null || s.isEmpty()) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u00")
                            .append(HEX_DIGITS[(c >> 4) & 0xf])
                            .append(HEX_DIGITS[c & 0xf]);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
