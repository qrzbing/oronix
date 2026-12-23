package today.honkai.oronix;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IllegalFormatException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight, zero-dependency, pure-Java i18n runtime backed by build-compiled
 * DEFLATE-compressed assets (assets/i18n/index.tsv and assets/i18n/<tag>.txt).
 *
 * Keeps zero android.* imports so all host-side unit tests (*LogicTest) run directly
 * under standard javac/java without android.jar.
 */
public final class I18n {
    public static final String TAG_SYSTEM = "";
    public static final String TAG_EN = "en";
    private static final String MISSING_MARKER = "\u0001";

    @FunctionalInterface
    public interface AssetOpener {
        InputStream open(String relativeName) throws IOException;
    }

    public static final class LangInfo {
        public final String tag;
        public final String nativeName;
        public final String englishName;

        public LangInfo(String tag, String nativeName, String englishName) {
            this.tag = tag;
            this.nativeName = nativeName;
            this.englishName = englishName;
        }
    }

    private static final class Snapshot {
        final String configuredTag;
        final String effectiveTag;
        final Locale locale;
        final List<LangInfo> languages;
        final String[] strings;
        final String[] fallbackEn;
        final boolean singlePluralForm;

        Snapshot(String configuredTag, String effectiveTag, List<LangInfo> languages,
                 String[] strings, String[] fallbackEn) {
            this.configuredTag = configuredTag;
            this.effectiveTag = effectiveTag;
            this.locale = Locale.forLanguageTag(effectiveTag);
            this.languages = languages;
            this.strings = strings;
            this.fallbackEn = fallbackEn;
            this.singlePluralForm = isSinglePluralLang(effectiveTag);
        }
    }

    private static final AtomicInteger VERSION = new AtomicInteger(1);
    private static volatile AssetOpener assetOpener;
    private static volatile boolean autoHostTried;
    private static volatile Snapshot snapshot = emptySnapshot();

    private I18n() {}

    private static void ensureLoaded() {
        if (assetOpener != null || autoHostTried) return;
        synchronized (I18n.class) {
            if (assetOpener != null || autoHostTried) return;
            autoHostTried = true;
            File hostDir = new File("build/i18n-assets/i18n");
            if (hostDir.isDirectory()) {
                initFromDirectory(hostDir, TAG_EN, Locale.US);
            }
        }
    }

    private static Snapshot emptySnapshot() {
        List<LangInfo> def = Collections.singletonList(new LangInfo(TAG_EN, "English", "English"));
        String[] empty = new String[S.COUNT];
        return new Snapshot(TAG_SYSTEM, TAG_EN, def, empty, empty);
    }

    public static synchronized void init(AssetOpener opener, String configuredTag, Locale systemLocale) {
        assetOpener = opener;
        reloadLocked(normalizeConfiguredTag(configuredTag), systemLocale);
    }

    /** Host-test helper loading directly from build/i18n-assets/i18n/. */
    public static synchronized void initFromDirectory(File dir, String configuredTag, Locale systemLocale) {
        init(name -> new FileInputStream(new File(dir, name)), configuredTag, systemLocale);
    }

    public static synchronized boolean setLanguage(String configuredTag, Locale systemLocale) {
        String norm = normalizeConfiguredTag(configuredTag);
        Snapshot prev = snapshot;
        reloadLocked(norm, systemLocale);
        Snapshot next = snapshot;
        boolean changed = !prev.configuredTag.equals(next.configuredTag)
            || !prev.effectiveTag.equals(next.effectiveTag);
        if (changed) VERSION.incrementAndGet();
        return changed;
    }

    public static synchronized boolean onSystemLocaleChanged(Locale systemLocale) {
        Snapshot prev = snapshot;
        if (!prev.configuredTag.isEmpty()) return false;
        String resolved = resolveSystemTag(systemLocale, prev.languages);
        if (resolved.equals(prev.effectiveTag)) return false;
        reloadLocked(TAG_SYSTEM, systemLocale);
        VERSION.incrementAndGet();
        return true;
    }

    private static void reloadLocked(String configuredTag, Locale systemLocale) {
        AssetOpener opener = assetOpener;
        if (opener == null) {
            snapshot = emptySnapshot();
            return;
        }
        List<LangInfo> langs = loadIndex(opener);
        String effective = configuredTag.isEmpty()
            ? resolveSystemTag(systemLocale, langs)
            : matchExactTag(configuredTag, langs);
        if (effective == null) effective = resolveSystemTag(systemLocale, langs);

        String[] enTable = loadTable(opener, TAG_EN);
        String[] active;
        if (TAG_EN.equals(effective)) {
            active = enTable;
        } else {
            active = loadTable(opener, effective);
            for (int i = 0; i < S.COUNT; i++) {
                if (active[i] == null) active[i] = enTable[i];
            }
        }
        snapshot = new Snapshot(configuredTag, effective, langs, active, enTable);
    }

    public static int version() { return VERSION.get(); }
    public static String configuredTag() { return snapshot.configuredTag; }
    public static String effectiveTag() { return snapshot.effectiveTag; }
    public static Locale currentLocale() { return snapshot.locale; }
    public static List<LangInfo> availableLanguages() { return snapshot.languages; }

    public static boolean isChinese() {
        String tag = snapshot.effectiveTag;
        return tag.equals("zh") || tag.startsWith("zh-");
    }

    public static LangInfo findLanguage(String tag) {
        if (tag == null || tag.isEmpty()) return null;
        for (LangInfo info : snapshot.languages) {
            if (info.tag.equalsIgnoreCase(tag)) return info;
        }
        return null;
    }

    public static String t(int id) {
        ensureLoaded();
        Snapshot snap = snapshot;
        if (id < 0 || id >= snap.strings.length) return "";
        String s = snap.strings[id];
        if (s != null) return s;
        String fb = snap.fallbackEn[id];
        return fb != null ? fb : "";
    }

    public static String t(int id, Object... args) {
        ensureLoaded();
        Snapshot snap = snapshot;
        String pattern = t(id);
        if (args == null || args.length == 0) return pattern;
        try {
            return String.format(snap.locale, pattern, args);
        } catch (IllegalFormatException e) {
            String fb = (id >= 0 && id < snap.fallbackEn.length) ? snap.fallbackEn[id] : null;
            if (fb != null) {
                try { return String.format(Locale.US, fb, args); } catch (IllegalFormatException ignored) {}
            }
            return pattern;
        }
    }

    /** Formats a countable phrase using English-style one/other plural selection (or single form for CJK). */
    public static String p(int oneId, int otherId, long count) {
        ensureLoaded();
        Snapshot snap = snapshot;
        int id = (!snap.singlePluralForm && count == 1L) ? oneId : otherId;
        return t(id, count);
    }

    public static String p(int oneId, int otherId, long count, Object... args) {
        ensureLoaded();
        Snapshot snap = snapshot;
        int id = (!snap.singlePluralForm && count == 1L) ? oneId : otherId;
        return t(id, args);
    }

    public static String normalizeConfiguredTag(String raw) {
        if (raw == null) return TAG_SYSTEM;
        String s = raw.trim().replace('_', '-');
        if (s.isEmpty() || "system".equalsIgnoreCase(s) || "auto".equalsIgnoreCase(s)) return TAG_SYSTEM;
        return s;
    }

    public static String resolveSystemTag(Locale sysLocale, List<LangInfo> langs) {
        if (langs == null || langs.isEmpty()) return TAG_EN;
        if (sysLocale == null) return TAG_EN;

        String lang = sysLocale.getLanguage() != null ? sysLocale.getLanguage().toLowerCase(Locale.ROOT) : "";
        String script = sysLocale.getScript() != null ? sysLocale.getScript() : "";
        String country = sysLocale.getCountry() != null ? sysLocale.getCountry().toUpperCase(Locale.ROOT) : "";

        // 1. Exact lang-country match (e.g. zh-CN, pt-BR)
        if (!lang.isEmpty() && !country.isEmpty()) {
            String exact = matchExactTag(lang + "-" + country, langs);
            if (exact != null) return exact;
        }
        // 2. Chinese script / region resolution (zh-Hans -> zh-CN, zh-Hant/TW/HK/MO -> zh-TW else zh-CN)
        if ("zh".equals(lang)) {
            boolean hant = "Hant".equalsIgnoreCase(script)
                || "TW".equals(country) || "HK".equals(country) || "MO".equals(country);
            if (hant) {
                String tw = matchExactTag("zh-TW", langs);
                if (tw != null) return tw;
            }
            String cn = matchExactTag("zh-CN", langs);
            if (cn != null) return cn;
        }
        // 3. Exact language-only tag (e.g. ja, ko, de, fr, en)
        if (!lang.isEmpty()) {
            String base = matchExactTag(lang, langs);
            if (base != null) return base;
            // 4. First tag sharing the same primary language subtag (e.g. zh-SG -> zh-CN)
            String prefix = lang + "-";
            for (LangInfo info : langs) {
                if (info.tag.toLowerCase(Locale.ROOT).startsWith(prefix)) return info.tag;
            }
        }
        String en = matchExactTag(TAG_EN, langs);
        return en != null ? en : langs.get(0).tag;
    }

    private static String matchExactTag(String tag, List<LangInfo> langs) {
        if (tag == null || tag.isEmpty() || langs == null) return null;
        for (LangInfo info : langs) {
            if (info.tag.equalsIgnoreCase(tag)) return info.tag;
        }
        return null;
    }

    private static boolean isSinglePluralLang(String tag) {
        if (tag == null) return false;
        String lower = tag.toLowerCase(Locale.ROOT);
        int dash = lower.indexOf('-');
        String lang = dash >= 0 ? lower.substring(0, dash) : lower;
        return "zh".equals(lang) || "ja".equals(lang) || "ko".equals(lang)
            || "vi".equals(lang) || "th".equals(lang) || "id".equals(lang) || "ms".equals(lang);
    }

    private static List<LangInfo> loadIndex(AssetOpener opener) {
        List<LangInfo> list = new ArrayList<>();
        try (InputStream is = opener.open("index.tsv");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length >= 3 && !parts[0].isEmpty()) {
                    list.add(new LangInfo(parts[0], parts[1], parts[2]));
                }
            }
        } catch (IOException ignored) {}
        if (list.isEmpty()) {
            list.add(new LangInfo(TAG_EN, "English", "English"));
        }
        return Collections.unmodifiableList(list);
    }

    private static String[] loadTable(AssetOpener opener, String tag) {
        String[] out = new String[S.COUNT];
        try (InputStream is = opener.open(tag + ".txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            int idx = 0;
            while ((line = br.readLine()) != null && idx < S.COUNT) {
                out[idx++] = MISSING_MARKER.equals(line) ? null : unescapeLine(line);
            }
        } catch (IOException ignored) {}
        return out;
    }

    static String unescapeLine(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case '\\': sb.append('\\'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                                break;
                            } catch (NumberFormatException ignored) {}
                        }
                        sb.append('\\').append(n);
                        break;
                    default: sb.append('\\').append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
