package today.honkai.oronix.store;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-JVM curated Store featured catalog model, strict JSON parser, and system/category/search filters
 * (zero Android dependencies).
 */
public final class StoreFeaturedLogic {
    static final int SCHEMA_VERSION = 1;
    public static final String CATALOG_URL = NixStoreLogic.ORONIX_PACKAGES_RAW_BASE + "/store/featured.json";
    static final int MAX_CATALOG_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_CATEGORIES = 32;
    static final int MAX_ITEMS = 512;
    static final int MAX_TAGS = 16;
    static final int MAX_ITEM_CATEGORIES = 16;
    static final String CATEGORY_ALL = "all";

    private StoreFeaturedLogic() {}

    public static final class LocalizedText {
        public final String en;
        public final String zh;

        public LocalizedText(String en, String zh) {
            this.en = en != null ? en : "";
            this.zh = zh != null ? zh : "";
        }

        public String resolve(boolean preferChinese) {
            if (preferChinese && !zh.isEmpty()) return zh;
            if (!en.isEmpty()) return en;
            return zh;
        }

        public boolean isEmpty() {
            return en.isEmpty() && zh.isEmpty();
        }
    }

    public static final class Category {
        public final String id;
        public final LocalizedText name;

        public Category(String id, LocalizedText name) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : new LocalizedText("", "");
        }

        public String displayName(boolean preferChinese) {
            String s = name.resolve(preferChinese);
            return !s.isEmpty() ? s : id;
        }
    }

    public static final class FeaturedItem {
        public final String sourceId;
        public final String attr;
        public final String pname;
        public final LocalizedText name;
        public final LocalizedText description;
        public final List<String> categories;
        public final boolean unfree;
        public final List<String> systems;
        public final List<String> tags;

        public FeaturedItem(String sourceId, String attr, String pname,
                            LocalizedText name, LocalizedText description,
                            List<String> categories, boolean unfree,
                            List<String> systems, List<String> tags) {
            this.sourceId = sourceId != null ? sourceId : "";
            this.attr = attr != null ? attr : "";
            this.pname = (pname != null && !pname.isEmpty()) ? pname : this.attr;
            this.name = name != null ? name : new LocalizedText("", "");
            this.description = description != null ? description : new LocalizedText("", "");
            this.categories = categories != null
                ? Collections.unmodifiableList(new ArrayList<>(categories)) : Collections.emptyList();
            this.unfree = unfree;
            this.systems = systems != null
                ? Collections.unmodifiableList(new ArrayList<>(systems)) : Collections.emptyList();
            this.tags = tags != null
                ? Collections.unmodifiableList(new ArrayList<>(tags)) : Collections.emptyList();
        }

        public String displayName(boolean preferChinese) {
            String s = name.resolve(preferChinese);
            return !s.isEmpty() ? s : (!pname.isEmpty() ? pname : attr);
        }

        public String displayDescription(boolean preferChinese) {
            return description.resolve(preferChinese);
        }

        public boolean supportsSystem(String nixSystem) {
            if (systems.isEmpty()) return true;
            return nixSystem != null && !nixSystem.isEmpty() && systems.contains(nixSystem);
        }

        public boolean inCategory(String categoryId) {
            if (categoryId == null || categoryId.isEmpty() || CATEGORY_ALL.equals(categoryId)) return true;
            return categories.contains(categoryId);
        }

        public NixStoreLogic.PkgRow toPkgRow(boolean preferChinese) {
            return new NixStoreLogic.PkgRow(attr, pname, "", unfree, displayDescription(preferChinese));
        }
    }

    public static final class Catalog {
        public static final Catalog EMPTY = new Catalog(
            SCHEMA_VERSION, Collections.emptyList(), Collections.emptyList());

        public final int schemaVersion;
        public final List<Category> categories;
        public final List<FeaturedItem> items;

        public Catalog(int schemaVersion, List<Category> categories, List<FeaturedItem> items) {
            this.schemaVersion = schemaVersion;
            this.categories = categories != null
                ? Collections.unmodifiableList(new ArrayList<>(categories)) : Collections.emptyList();
            this.items = items != null
                ? Collections.unmodifiableList(new ArrayList<>(items)) : Collections.emptyList();
        }

        public boolean isEmpty() {
            return items.isEmpty();
        }
    }

    /* ======================== JSON PARSER ======================== */

    public static Catalog parseCatalogJson(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) throw new IOException("empty featured catalog JSON");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CATALOG_JSON_BYTES) {
            throw new IOException("featured catalog JSON exceeds size limit");
        }

        NixStoreLogic.JsonStream js = new NixStoreLogic.JsonStream(new ByteArrayInputStream(bytes));
        js.expect('{');
        int schemaVer = -1;
        boolean hasItems = false;
        List<Category> categories = new ArrayList<>();
        List<FeaturedItem> items = new ArrayList<>();

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(k)) {
                schemaVer = (int) js.readLongOrSkip();
            } else if ("categories".equals(k) && js.peekNonWs() == '[') {
                readCategories(js, categories);
            } else if ("items".equals(k) && js.peekNonWs() == '[') {
                hasItems = true;
                readItems(js, items);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (js.peekNonWs() >= 0) {
            throw new IOException("unexpected trailing content in featured catalog JSON");
        }
        if (schemaVer != SCHEMA_VERSION) {
            throw new IOException(schemaVer < 0
                ? "missing schemaVersion in featured catalog JSON"
                : ("unsupported featured catalog schemaVersion: " + schemaVer));
        }
        if (!hasItems || items.isEmpty()) {
            throw new IOException("featured catalog contains no valid items");
        }
        return new Catalog(schemaVer, categories, items);
    }

    private static void readCategories(NixStoreLogic.JsonStream js, List<Category> out) throws IOException {
        js.expect('[');
        Set<String> seenIds = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CATEGORIES) {
                js.expect('{');
                String id = "";
                LocalizedText name = new LocalizedText("", "");
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') {
                        id = sanitizeCategoryId(js.readString());
                    } else if ("name".equals(k)) {
                        name = readLocalizedText(js, 80);
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (!id.isEmpty() && !CATEGORY_ALL.equals(id) && seenIds.add(id)) {
                    out.add(new Category(id, name));
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readItems(NixStoreLogic.JsonStream js, List<FeaturedItem> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_ITEMS) {
                FeaturedItem item = readItem(js);
                if (item != null && seen.add(item.sourceId + "#" + item.attr)) {
                    out.add(item);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static FeaturedItem readItem(NixStoreLogic.JsonStream js) throws IOException {
        js.expect('{');
        String sourceId = "";
        String attr = "";
        String pname = "";
        LocalizedText name = new LocalizedText("", "");
        LocalizedText description = new LocalizedText("", "");
        List<String> categories = Collections.emptyList();
        boolean unfree = false;
        List<String> systems = Collections.emptyList();
        List<String> tags = Collections.emptyList();

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("sourceId".equals(k) && js.peekNonWs() == '"') {
                sourceId = js.readString().trim();
            } else if ("attr".equals(k) && js.peekNonWs() == '"') {
                attr = NixStoreLogic.stripSystemAttrPrefix(js.readString().trim());
            } else if ("pname".equals(k) && js.peekNonWs() == '"') {
                pname = sanitizeShortText(js.readString(), 128);
            } else if ("name".equals(k)) {
                name = readLocalizedText(js, 120);
            } else if ("description".equals(k)) {
                description = readLocalizedText(js, 400);
            } else if ("categories".equals(k) && js.peekNonWs() == '[') {
                categories = readCategoryIdsArray(js);
            } else if ("unfree".equals(k)) {
                unfree = js.readBooleanOrSkip();
            } else if ("systems".equals(k) && js.peekNonWs() == '[') {
                systems = readSystemsArray(js);
            } else if ("tags".equals(k) && js.peekNonWs() == '[') {
                tags = readTagsArray(js);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }

        if (!NixStoreLogic.isBuiltinSourceId(sourceId) || !NixStoreLogic.isValidAttr(attr)) {
            return null;
        }
        return new FeaturedItem(sourceId, attr, pname, name, description, categories, unfree, systems, tags);
    }

    private static LocalizedText readLocalizedText(NixStoreLogic.JsonStream js, int maxLen) throws IOException {
        int b = js.peekNonWs();
        if (b == '"') {
            String s = sanitizeShortText(js.readString(), maxLen);
            return new LocalizedText(s, "");
        }
        if (b != '{') {
            js.skipValue(0);
            return new LocalizedText("", "");
        }
        js.expect('{');
        String en = "", zhCn = "", zhAny = "", first = "";
        while (!js.tryConsume('}')) {
            String langKey = js.readString().trim();
            js.expect(':');
            if (js.peekNonWs() == '"') {
                String val = sanitizeShortText(js.readString(), maxLen);
                if (!val.isEmpty()) {
                    if (first.isEmpty()) first = val;
                    if ("en".equalsIgnoreCase(langKey)) en = val;
                    else if ("zh-CN".equalsIgnoreCase(langKey)) zhCn = val;
                    else if (zhAny.isEmpty() && ("zh".equalsIgnoreCase(langKey)
                            || langKey.toLowerCase(Locale.ROOT).startsWith("zh-"))) {
                        zhAny = val;
                    }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        String effZh = !zhCn.isEmpty() ? zhCn : zhAny;
        String effEn = !en.isEmpty() ? en : first;
        return new LocalizedText(effEn, effZh);
    }

    private static List<String> readCategoryIdsArray(NixStoreLogic.JsonStream js) throws IOException {
        js.expect('[');
        LinkedHashSet<String> out = new LinkedHashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"' && out.size() < MAX_ITEM_CATEGORIES) {
                String id = sanitizeCategoryId(js.readString());
                if (!id.isEmpty() && !CATEGORY_ALL.equals(id)) out.add(id);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return out.isEmpty() ? Collections.emptyList() : new ArrayList<>(out);
    }

    private static List<String> readSystemsArray(NixStoreLogic.JsonStream js) throws IOException {
        js.expect('[');
        LinkedHashSet<String> out = new LinkedHashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"' && out.size() < 16) {
                String t = js.readString().trim();
                if (isValidSystem(t)) out.add(t);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return out.isEmpty() ? Collections.emptyList() : new ArrayList<>(out);
    }

    private static List<String> readTagsArray(NixStoreLogic.JsonStream js) throws IOException {
        js.expect('[');
        LinkedHashSet<String> out = new LinkedHashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"' && out.size() < MAX_TAGS) {
                String t = sanitizeShortText(js.readString(), 48);
                if (!t.isEmpty()) out.add(t);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return out.isEmpty() ? Collections.emptyList() : new ArrayList<>(out);
    }

    private static String sanitizeCategoryId(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.length() > 48) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || (i > 0 && (c == '-' || c == '_'));
            if (!ok) return "";
        }
        return s;
    }

    private static boolean isValidSystem(String s) {
        if (s == null || s.isEmpty() || s.length() > 64 || !s.contains("-")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeShortText(String raw, int maxLen) {
        if (raw == null) return "";
        String s = raw.trim();
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    /* ======================== FILTERING & SEARCH ======================== */

    public static List<FeaturedItem> filterForSystem(Catalog catalog, String nixSystem) {
        if (catalog == null || catalog.items.isEmpty()) return Collections.emptyList();
        List<FeaturedItem> out = new ArrayList<>();
        for (FeaturedItem it : catalog.items) {
            if (it != null && it.supportsSystem(nixSystem)) out.add(it);
        }
        return out;
    }

    /** Returns catalog categories that have at least one item compatible with {@code nixSystem}. */
    public static List<Category> visibleCategories(Catalog catalog, String nixSystem) {
        if (catalog == null || catalog.categories.isEmpty() || catalog.items.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> present = new HashSet<>();
        for (FeaturedItem it : catalog.items) {
            if (it != null && it.supportsSystem(nixSystem)) {
                present.addAll(it.categories);
            }
        }
        List<Category> out = new ArrayList<>();
        for (Category c : catalog.categories) {
            if (c != null && present.contains(c.id)) out.add(c);
        }
        return out;
    }

    /**
     * Filters curated items by architecture, category ("all" or specific id), and optional multi-token
     * search query across attr, pname, localized names (en + zh-CN), localized descriptions, and tags.
     */
    public static List<FeaturedItem> filter(Catalog catalog, String nixSystem,
                                            String categoryId, String rawQuery) {
        if (catalog == null || catalog.items.isEmpty()) return Collections.emptyList();
        String q = rawQuery != null ? rawQuery.trim().toLowerCase(Locale.ROOT) : "";
        if (q.isEmpty()) {
            List<FeaturedItem> out = new ArrayList<>();
            for (FeaturedItem it : catalog.items) {
                if (it != null && it.supportsSystem(nixSystem) && it.inCategory(categoryId)) {
                    out.add(it);
                }
            }
            return out;
        }
        String[] tokens = q.split("\\s+");
        @SuppressWarnings("unchecked")
        List<FeaturedItem>[] tiers = new List[]{
            new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>()
        };
        for (FeaturedItem it : catalog.items) {
            if (it == null || !it.supportsSystem(nixSystem) || !it.inCategory(categoryId)) continue;
            int tier = matchTier(it, q, tokens);
            if (tier >= 0) tiers[tier].add(it);
        }
        List<FeaturedItem> out = new ArrayList<>();
        for (List<FeaturedItem> bucket : tiers) out.addAll(bucket);
        return out;
    }

    private static int matchTier(FeaturedItem it, String q, String[] tokens) {
        String attr = it.attr.toLowerCase(Locale.ROOT);
        String pname = it.pname.toLowerCase(Locale.ROOT);
        String nameEn = it.name.en.toLowerCase(Locale.ROOT);
        String nameZh = it.name.zh.toLowerCase(Locale.ROOT);
        if (attr.equals(q) || pname.equals(q)) return 0;

        boolean exactTag = false;
        StringBuilder tagHay = new StringBuilder();
        for (String tag : it.tags) {
            String lt = tag.toLowerCase(Locale.ROOT);
            if (lt.equals(q)) exactTag = true;
            if (tagHay.length() > 0) tagHay.append(' ');
            tagHay.append(lt);
        }
        if (attr.startsWith(q) || pname.startsWith(q) || nameEn.startsWith(q)
                || nameZh.startsWith(q) || exactTag) {
            return 1;
        }

        String tagStr = tagHay.toString();
        boolean allInPrimary = true;
        for (String tok : tokens) {
            if (!attr.contains(tok) && !pname.contains(tok) && !nameEn.contains(tok)
                    && !nameZh.contains(tok) && !tagStr.contains(tok)) {
                allInPrimary = false;
                break;
            }
        }
        if (allInPrimary) return 2;

        String descEn = it.description.en.toLowerCase(Locale.ROOT);
        String descZh = it.description.zh.toLowerCase(Locale.ROOT);
        for (String tok : tokens) {
            if (!attr.contains(tok) && !pname.contains(tok) && !nameEn.contains(tok)
                    && !nameZh.contains(tok) && !tagStr.contains(tok)
                    && !descEn.contains(tok) && !descZh.contains(tok)) {
                return -1;
            }
        }
        return 3;
    }
}
