import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency Java 11 single-file i18n compiler for Oronix.
 *
 * Usage:
 *   java tools/I18nCompiler.java <inDir> <genJavaDir> <outAssetsDir>
 *
 * Reads <inDir>/<tag>/_meta.json and <inDir>/<tag>/<module>.json (with en/ as
 * canonical reference; legacy single-file <inDir>/<tag>.json is not supported),
 * validates keys and printf-style format specifiers, and generates:
 *   - <genJavaDir>/today/honkai/oronix/S.java       (compile-time int IDs)
 *   - <outAssetsDir>/i18n/index.tsv                 (ordered language catalog)
 *   - <outAssetsDir>/i18n/<tag>.txt                 (line-indexed UTF-8 strings)
 */
public final class I18nCompiler {
    private static final String MISSING_MARKER = "\u0001";
    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z][a-z0-9_.-]{0,127}$");
    private static final Pattern TAG_PATTERN = Pattern.compile("^[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8})*$");
    private static final Pattern MODULE_FILE_PATTERN = Pattern.compile("^[a-z][a-z0-9_-]{0,63}\\.json$");
    private static final Pattern FMT_SPEC = Pattern.compile(
        "%(?:([0-9]+)\\$)?([-+# 0,(<]*)([0-9]*)(?:\\.([0-9]+))?([tT]?[a-zA-Z%])");

    private static final class LangDir {
        String tag;
        String nativeName;
        String englishName;
        int order = 100;
        boolean requireComplete;
        final Map<String, String> entries = new LinkedHashMap<>();
        final Map<String, String> keySources = new LinkedHashMap<>();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: java tools/I18nCompiler.java <inDir> <genJavaDir> <outAssetsDir>");
            System.exit(2);
        }
        Path inDir = Paths.get(args[0]);
        Path genJavaDir = Paths.get(args[1]);
        Path outAssetsDir = Paths.get(args[2]);

        List<Path> langDirs = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(inDir)) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                if (name.startsWith(".")) continue;
                if (Files.isDirectory(p)) {
                    langDirs.add(p);
                } else if (name.endsWith(".json")) {
                    fail("Legacy single-file translation '" + name
                        + "' is not supported; migrate to <tag>/_meta.json and <tag>/<module>.json");
                }
            }
        }
        Collections.sort(langDirs);
        if (langDirs.isEmpty()) {
            fail("No language directories (<tag>/) found in " + inDir);
        }

        List<LangDir> langs = new ArrayList<>();
        LangDir baseEn = null;
        for (Path p : langDirs) {
            LangDir ld = parseLangDir(p);
            langs.add(ld);
            if ("en".equals(ld.tag)) baseEn = ld;
        }
        if (baseEn == null) {
            fail("Missing canonical base directory: " + inDir.resolve("en"));
        }

        // Canonical sorted key order -> stable int IDs
        List<String> keys = new ArrayList<>(baseEn.entries.keySet());
        Collections.sort(keys);
        Map<String, String> javaIdentToKey = new LinkedHashMap<>();
        Map<String, String> keyToJavaIdent = new LinkedHashMap<>();
        for (String key : keys) {
            if (!KEY_PATTERN.matcher(key).matches()) {
                fail("Invalid i18n key in " + baseEn.keySources.get(key) + ": '" + key + "'");
            }
            String ident = toJavaIdent(key);
            String prev = javaIdentToKey.put(ident, key);
            if (prev != null) {
                fail("Key identifier collision: '" + prev + "' and '" + key + "' both map to S." + ident);
            }
            keyToJavaIdent.put(key, ident);
        }

        // Validate every translation directory against en/
        List<String> errors = new ArrayList<>();
        Map<String, Map<Integer, String>> enSpecs = new LinkedHashMap<>();
        for (String key : keys) {
            enSpecs.put(key, extractFormatSpecs(
                baseEn.entries.get(key), baseEn.keySources.get(key), key, errors));
        }

        for (LangDir ld : langs) {
            if (ld == baseEn) continue;
            for (String k : ld.entries.keySet()) {
                if (!baseEn.entries.containsKey(k)) {
                    errors.add(ld.keySources.get(k) + ": unknown key not in en/: '" + k + "'");
                }
            }
            int missing = 0;
            for (String k : keys) {
                String val = ld.entries.get(k);
                if (val == null) {
                    missing++;
                    if (ld.requireComplete) {
                        errors.add(ld.tag + "/: missing required key '" + k
                            + "' (defined in " + baseEn.keySources.get(k) + ")");
                    }
                    continue;
                }
                String src = ld.keySources.get(k);
                Map<Integer, String> trSpecs = extractFormatSpecs(val, src, k, errors);
                Map<Integer, String> refSpecs = enSpecs.get(k);
                if (!refSpecs.equals(trSpecs)) {
                    errors.add(src + ": format specifiers mismatch for key '" + k
                        + "' (en=" + refSpecs + ", " + ld.tag + "=" + trSpecs + ")");
                }
            }
            if (missing > 0 && !ld.requireComplete) {
                System.out.println("i18n: " + ld.tag + "/ has " + missing + " untranslated key(s) (will fall back to en)");
            }
        }

        if (!errors.isEmpty()) {
            for (String e : errors) System.err.println("ERROR [i18n]: " + e);
            System.exit(1);
        }

        // Sort languages for index.tsv
        langs.sort(Comparator.comparingInt((LangDir l) -> l.order).thenComparing(l -> l.tag));

        // 1. Emit S.java
        Path sJavaDir = genJavaDir.resolve("today/honkai/oronix");
        Files.createDirectories(sJavaDir);
        Path sJava = sJavaDir.resolve("S.java");
        StringBuilder sb = new StringBuilder(keys.size() * 48 + 512);
        sb.append("/* AUTO-GENERATED FILE BY tools/I18nCompiler.java. DO NOT MODIFY. */\n");
        sb.append("package today.honkai.oronix;\n\n");
        sb.append("public final class S {\n");
        sb.append("    public static final int COUNT = ").append(keys.size()).append(";\n");
        for (int i = 0; i < keys.size(); i++) {
            sb.append("    public static final int ").append(keyToJavaIdent.get(keys.get(i)))
              .append(" = ").append(i).append(";\n");
        }
        sb.append("    private S() {}\n");
        sb.append("}\n");
        writeIfChanged(sJava, sb.toString());

        // 2. Emit assets/i18n/index.tsv and <tag>.txt
        Path i18nOut = outAssetsDir.resolve("i18n");
        Files.createDirectories(i18nOut);
        // Clean stale .txt files if a language was removed
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(i18nOut, "*.txt")) {
            for (Path p : ds) {
                String stem = p.getFileName().toString();
                stem = stem.substring(0, stem.length() - 4);
                boolean keep = false;
                for (LangDir ld : langs) {
                    if (ld.tag.equals(stem)) { keep = true; break; }
                }
                if (!keep) Files.deleteIfExists(p);
            }
        }

        StringBuilder idx = new StringBuilder();
        for (LangDir ld : langs) {
            idx.append(ld.tag).append('\t')
               .append(sanitizeTsv(ld.nativeName)).append('\t')
               .append(sanitizeTsv(ld.englishName)).append('\n');
        }
        writeIfChanged(i18nOut.resolve("index.tsv"), idx.toString());

        for (LangDir ld : langs) {
            StringBuilder table = new StringBuilder(keys.size() * 40);
            for (String k : keys) {
                String v = ld.entries.get(k);
                if (v == null) {
                    table.append(MISSING_MARKER).append('\n');
                } else {
                    table.append(escapeLine(v)).append('\n');
                }
            }
            writeIfChanged(i18nOut.resolve(ld.tag + ".txt"), table.toString());
        }

        System.out.println("i18n: compiled " + keys.size() + " keys across "
            + langs.size() + " language(s) -> " + i18nOut);
    }

    private static String toJavaIdent(String key) {
        String s = key.replace('.', '_').replace('-', '_');
        if (Character.isDigit(s.charAt(0))) s = "_" + s;
        return s;
    }

    private static String sanitizeTsv(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String escapeLine(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') out.append("\\\\");
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else if (c == '\u0001') out.append("\\u0001");
            else out.append(c);
        }
        return out.toString();
    }

    private static Map<Integer, String> extractFormatSpecs(
            String text, String fname, String key, List<String> errors) {
        Map<Integer, String> specs = new TreeMap<>();
        if (text == null || text.indexOf('%') < 0) return specs;
        Matcher m = FMT_SPEC.matcher(text);
        int autoIdx = 1;
        int lastIdx = 0;
        while (m.find()) {
            String conv = m.group(5);
            if ("%".equals(conv) || "n".equals(conv)) continue;
            String posStr = m.group(1);
            String flags = m.group(2);
            int idx;
            if (flags != null && flags.indexOf('<') >= 0) {
                idx = Math.max(1, lastIdx);
            } else if (posStr != null && !posStr.isEmpty()) {
                idx = Integer.parseInt(posStr);
            } else {
                idx = autoIdx++;
            }
            lastIdx = idx;
            String norm = normalizeConv(conv);
            String prev = specs.put(idx, norm);
            if (prev != null && !prev.equals(norm)) {
                errors.add(fname + ": conflicting conversion types for arg #" + idx
                    + " in key '" + key + "' (" + prev + " vs " + norm + ")");
            }
        }
        return specs;
    }

    private static String normalizeConv(String conv) {
        String lower = conv.toLowerCase(java.util.Locale.ROOT);
        if ("d".equals(lower) || "o".equals(lower) || "x".equals(lower)) return "int";
        if ("f".equals(lower) || "e".equals(lower) || "g".equals(lower) || "a".equals(lower)) return "float";
        if ("s".equals(lower)) return "str";
        if ("c".equals(lower)) return "char";
        if ("b".equals(lower)) return "bool";
        return lower;
    }

    private static void writeIfChanged(Path path, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (Files.isRegularFile(path)) {
            byte[] existing = Files.readAllBytes(path);
            if (java.util.Arrays.equals(existing, bytes)) return;
        }
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            w.write(content);
        }
    }

    private static LangDir parseLangDir(Path dir) throws IOException {
        String tag = dir.getFileName().toString();
        if (!TAG_PATTERN.matcher(tag).matches()) {
            fail("Invalid language directory name (expected BCP-47 tag like en/ or zh-CN/): " + tag);
        }

        Path metaPath = dir.resolve("_meta.json");
        if (!Files.isRegularFile(metaPath)) {
            fail(tag + "/: missing required _meta.json");
        }
        String metaLabel = tag + "/_meta.json";
        Map<String, Object> meta = parseJsonObjectFile(metaPath, metaLabel);

        LangDir ld = new LangDir();
        ld.tag = tag;
        String metaTag = reqStr(metaLabel, meta, "tag");
        if (!tag.equals(metaTag)) {
            fail(metaLabel + ": tag ('" + metaTag + "') must match directory name ('" + tag + "')");
        }
        ld.nativeName = reqStr(metaLabel, meta, "nativeName");
        ld.englishName = reqStr(metaLabel, meta, "englishName");
        Object ord = meta.get("order");
        if (ord instanceof Number) ld.order = ((Number) ord).intValue();
        Object comp = meta.get("complete");
        if (comp instanceof Boolean) ld.requireComplete = (Boolean) comp;

        List<Path> moduleFiles = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String fn = p.getFileName().toString();
                if (fn.startsWith(".")) continue;
                if (Files.isDirectory(p)) {
                    fail(tag + "/" + fn + ": nested subdirectories are not allowed inside a language directory");
                }
                if ("_meta.json".equals(fn)) continue;
                if (!fn.endsWith(".json")) {
                    fail(tag + "/" + fn + ": unexpected non-JSON file inside language directory");
                }
                if (!MODULE_FILE_PATTERN.matcher(fn).matches()) {
                    fail(tag + "/" + fn + ": invalid module filename (expected lowercase [a-z][a-z0-9_-]*.json)");
                }
                moduleFiles.add(p);
            }
        }
        Collections.sort(moduleFiles);
        if (moduleFiles.isEmpty()) {
            fail(tag + "/: no module *.json files found");
        }

        for (Path modPath : moduleFiles) {
            String label = tag + "/" + modPath.getFileName().toString();
            Map<String, Object> root = parseJsonObjectFile(modPath, label);
            for (Map.Entry<String, Object> e : root.entrySet()) {
                String k = e.getKey();
                if ("_meta".equals(k)) {
                    fail(label + ": _meta belongs in _meta.json, not in module files");
                }
                if (!(e.getValue() instanceof String)) {
                    fail(label + ": key '" + k + "' must map to a string value");
                }
                String prevSrc = ld.keySources.put(k, label);
                if (prevSrc != null) {
                    fail(label + ": duplicate key '" + k + "' (already defined in " + prevSrc + ")");
                }
                ld.entries.put(k, (String) e.getValue());
            }
        }
        return ld;
    }

    private static Map<String, Object> parseJsonObjectFile(Path path, String label) throws IOException {
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
        return new JsonParser(label, raw).parseRootObject();
    }

    private static String reqStr(String fn, Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof String) || ((String) v).trim().isEmpty()) {
            fail(fn + ": '" + key + "' must be a non-empty string");
        }
        return ((String) v).trim();
    }

    private static void fail(String msg) {
        System.err.println("ERROR [i18n]: " + msg);
        System.exit(1);
    }

    /** Minimal strict JSON parser with duplicate-key detection. */
    private static final class JsonParser {
        private final String name;
        private final String s;
        private int pos;

        JsonParser(String name, String s) {
            this.name = name;
            this.s = s;
        }

        Map<String, Object> parseRootObject() {
            skipWs();
            Map<String, Object> obj = parseObject();
            skipWs();
            if (pos != s.length()) err("Trailing characters after JSON root object");
            return obj;
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek() == '}') { pos++; return map; }
            while (true) {
                skipWs();
                String key = parseString();
                if (map.containsKey(key)) err("Duplicate key '" + key + "'");
                skipWs();
                expect(':');
                skipWs();
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                char c = peek();
                if (c == ',') { pos++; continue; }
                if (c == '}') { pos++; break; }
                err("Expected ',' or '}' in object");
            }
            return map;
        }

        private Object parseValue() {
            char c = peek();
            if (c == '"') return parseString();
            if (c == '{') return parseObject();
            if (c == 't') { expectLiteral("true"); return Boolean.TRUE; }
            if (c == 'f') { expectLiteral("false"); return Boolean.FALSE; }
            if (c == 'n') { expectLiteral("null"); return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            err("Unexpected token starting with '" + c + "'");
            return null;
        }

        private Number parseNumber() {
            int start = pos;
            if (peek() == '-') pos++;
            while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            return Integer.valueOf(s.substring(start, pos));
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) err("Unescaped control character in string");
                if (c == '\\') {
                    if (pos >= s.length()) err("Unterminated escape sequence");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) err("Truncated \\u escape");
                            String hex = s.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException ex) {
                                err("Invalid \\u escape: " + hex);
                            }
                            break;
                        default: err("Invalid escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            err("Unterminated string");
            return "";
        }

        private void expectLiteral(String lit) {
            if (!s.startsWith(lit, pos)) err("Expected '" + lit + "'");
            pos += lit.length();
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                err("Expected '" + expected + "'");
            }
            pos++;
        }

        private char peek() {
            if (pos >= s.length()) err("Unexpected end of JSON");
            return s.charAt(pos);
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private void err(String msg) {
            int line = 1;
            for (int i = 0; i < pos && i < s.length(); i++) {
                if (s.charAt(i) == '\n') line++;
            }
            fail(name + ":" + line + ": " + msg);
        }
    }
}
