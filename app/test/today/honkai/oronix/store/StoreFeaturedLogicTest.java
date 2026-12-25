package today.honkai.oronix.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Standalone host unit test for pure-JVM StoreFeaturedLogic (no Android/JUnit dependencies). */
public final class StoreFeaturedLogicTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectFail(String json, String label) {
        boolean failed = false;
        try {
            StoreFeaturedLogic.parseCatalogJson(json);
        } catch (IOException e) {
            failed = true;
        }
        check(failed, label);
    }

    public static void main(String[] args) throws Exception {
        /* 1. Valid catalog parsing: bilingual fields, source validation, dedup, prefix strip */
        String sample = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"categories\": [\n"
            + "    {\"id\": \"recommended\", \"name\": {\"en\": \"Recommended\", \"zh-CN\": \"推荐\"}},\n"
            + "    {\"id\": \"all\", \"name\": {\"en\": \"Reserved\", \"zh-CN\": \"保留\"}},\n"
            + "    {\"id\": \"recommended\", \"name\": {\"en\": \"Duplicate\"}},\n"
            + "    {\"id\": \"tools\", \"name\": {\"en\": \"Tools\", \"zh\": \"工具\"}},\n"
            + "    {\"id\": \"arm-only\", \"name\": \"ARM Exclusive\"},\n"
            + "    {\"id\": \"empty-cat\", \"name\": {\"en\": \"Empty\"}}\n"
            + "  ],\n"
            + "  \"items\": [\n"
            + "    {\n"
            + "      \"sourceId\": \"nixos-unstable\",\n"
            + "      \"attr\": \"packages.aarch64-linux.kitty\",\n"
            + "      \"pname\": \"kitty\",\n"
            + "      \"name\": {\"en\": \"Kitty Terminal\", \"zh-CN\": \"Kitty 终端\"},\n"
            + "      \"description\": {\"en\": \"GPU terminal emulator\", \"zh-CN\": \"GPU 加速终端\"},\n"
            + "      \"categories\": [\"recommended\", \"tools\", \"tools\", \"all\"],\n"
            + "      \"unfree\": false,\n"
            + "      \"systems\": [\"aarch64-linux\", \"x86_64-linux\"],\n"
            + "      \"tags\": [\"gpu\", \"terminal\"]\n"
            + "    },\n"
            + "    {\n"
            + "      \"sourceId\": \"nixos-unstable\",\n"
            + "      \"attr\": \"kitty\",\n"
            + "      \"pname\": \"kitty-dup\",\n"
            + "      \"name\": {\"en\": \"Duplicate Kitty\"}\n"
            + "    },\n"
            + "    {\n"
            + "      \"sourceId\": \"qrzbing-nur-packages\",\n"
            + "      \"attr\": \"wpsoffice-365\",\n"
            + "      \"pname\": \"wpsoffice-365\",\n"
            + "      \"name\": {\"en\": \"WPS Office 365\", \"zh-CN\": \"WPS 办公套件\"},\n"
            + "      \"description\": {\"en\": \"Office suite\", \"zh-CN\": \"全能文档表格演示\"},\n"
            + "      \"categories\": [\"recommended\"],\n"
            + "      \"unfree\": true,\n"
            + "      \"systems\": [\"aarch64-linux\", \"x86_64-linux\"],\n"
            + "      \"tags\": [\"office\", \"word\"]\n"
            + "    },\n"
            + "    {\n"
            + "      \"sourceId\": \"oronix-packages\",\n"
            + "      \"attr\": \"box64-wine\",\n"
            + "      \"pname\": \"oronix-box64-wine\",\n"
            + "      \"name\": {\"en\": \"Box64 + Wine\", \"zh-CN\": \"Box64 + Wine\"},\n"
            + "      \"description\": {\"en\": \"Run x64 Windows apps on ARM64\"},\n"
            + "      \"categories\": [\"arm-only\"],\n"
            + "      \"unfree\": false,\n"
            + "      \"systems\": [\"aarch64-linux\"],\n"
            + "      \"tags\": [\"wine\", \"exe\"]\n"
            + "    },\n"
            + "    {\n"
            + "      \"sourceId\": \"evil-custom-source\",\n"
            + "      \"attr\": \"badpkg\",\n"
            + "      \"name\": {\"en\": \"Should Be Rejected\"}\n"
            + "    },\n"
            + "    {\n"
            + "      \"sourceId\": \"nixos-unstable\",\n"
            + "      \"attr\": \"bad#attr\",\n"
            + "      \"name\": {\"en\": \"Invalid Attr\"}\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";

        StoreFeaturedLogic.Catalog cat = StoreFeaturedLogic.parseCatalogJson(sample);
        check(cat.schemaVersion == 1, "schemaVersion is 1");
        check(cat.categories.size() == 4, "skips reserved 'all' and duplicate categories, got " + cat.categories.size());
        check("推荐".equals(cat.categories.get(0).displayName(true))
            && "Recommended".equals(cat.categories.get(0).displayName(false)),
            "category bilingual displayName");
        check("工具".equals(cat.categories.get(1).displayName(true)), "zh fallback matches 'zh'");
        check("ARM Exclusive".equals(cat.categories.get(2).displayName(true)), "plain string name works in both locales");

        check(cat.items.size() == 3, "drops invalid sourceId, invalid attr, and duplicate sourceId#attr");
        StoreFeaturedLogic.FeaturedItem kitty = cat.items.get(0);
        check("nixos-unstable".equals(kitty.sourceId) && "kitty".equals(kitty.attr)
            && "Kitty Terminal".equals(kitty.displayName(false))
            && "Kitty 终端".equals(kitty.displayName(true))
            && kitty.categories.size() == 2 && !kitty.categories.contains("all")
            && !kitty.unfree,
            "strips packages.<sys> prefix, deduplicates categories, parses bilingual fields");
        NixStoreLogic.PkgRow kittyRowZh = kitty.toPkgRow(true);
        check("kitty".equals(kittyRowZh.attr) && "kitty".equals(kittyRowZh.pname)
            && "GPU 加速终端".equals(kittyRowZh.description) && !kittyRowZh.unfree,
            "toPkgRow carries localized description and metadata");

        StoreFeaturedLogic.FeaturedItem wps = cat.items.get(1);
        check("qrzbing-nur-packages".equals(wps.sourceId) && "wpsoffice-365".equals(wps.attr) && wps.unfree,
            "preserves qrzbing-nur-packages sourceId and unfree flag");

        /* 2. System & category filtering */
        check(StoreFeaturedLogic.filterForSystem(cat, "aarch64-linux").size() == 3, "arm64 sees all 3 items");
        check(StoreFeaturedLogic.filterForSystem(cat, "x86_64-linux").size() == 2, "x86_64 excludes arm64-only box64-wine");
        List<StoreFeaturedLogic.Category> armCats = StoreFeaturedLogic.visibleCategories(cat, "aarch64-linux");
        check(armCats.size() == 3, "arm64 visibleCategories drops empty-cat");
        List<StoreFeaturedLogic.Category> x86Cats = StoreFeaturedLogic.visibleCategories(cat, "x86_64-linux");
        check(x86Cats.size() == 2 && "recommended".equals(x86Cats.get(0).id) && "tools".equals(x86Cats.get(1).id),
            "x86_64 visibleCategories drops arm-only and empty-cat");

        check(StoreFeaturedLogic.filter(cat, "aarch64-linux", "all", "").size() == 3, "category 'all' returns all");
        check(StoreFeaturedLogic.filter(cat, "aarch64-linux", "tools", "").size() == 1, "category 'tools' returns kitty");
        check(StoreFeaturedLogic.filter(cat, "aarch64-linux", "recommended", "").size() == 2,
            "category 'recommended' returns kitty and wps");

        /* 3. Search across attr, pname, bilingual name/description, tags & ranking */
        List<StoreFeaturedLogic.FeaturedItem> byAttr = StoreFeaturedLogic.filter(cat, "aarch64-linux", "all", "kitty");
        check(byAttr.size() == 1 && "kitty".equals(byAttr.get(0).attr), "search by exact attr");
        List<StoreFeaturedLogic.FeaturedItem> byZh = StoreFeaturedLogic.filter(cat, "aarch64-linux", "all", "文档 演示");
        check(byZh.size() == 1 && "wpsoffice-365".equals(byZh.get(0).attr), "multi-token Chinese description search");
        List<StoreFeaturedLogic.FeaturedItem> byTag = StoreFeaturedLogic.filter(cat, "aarch64-linux", "all", "EXE");
        check(byTag.size() == 1 && "box64-wine".equals(byTag.get(0).attr), "case-insensitive tag search");
        List<StoreFeaturedLogic.FeaturedItem> byCatAndQuery = StoreFeaturedLogic.filter(cat, "aarch64-linux", "tools", "wps");
        check(byCatAndQuery.isEmpty(), "category filter scopes search when non-all");
        List<StoreFeaturedLogic.FeaturedItem> ranked = StoreFeaturedLogic.filter(cat, "aarch64-linux", "all", "office");
        check(ranked.size() == 1 && "wpsoffice-365".equals(ranked.get(0).attr), "search matches tag/name/desc");

        /* 4. Strict error rejection */
        expectFail(null, "rejects null JSON");
        expectFail("", "rejects empty JSON");
        expectFail("{\"items\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"kitty\"}]}", "rejects missing schemaVersion");
        expectFail("{\"schemaVersion\":2,\"items\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"kitty\"}]}",
            "rejects unsupported schemaVersion");
        expectFail("{\"schemaVersion\":1,\"items\":[]}", "rejects empty items array");
        expectFail("{\"schemaVersion\":1,\"items\":[{\"sourceId\":\"custom\",\"attr\":\"foo\"}]}",
            "rejects catalog whose items all fail validation");
        expectFail("{\"schemaVersion\":1,\"items\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"kitty\"}]} trailing",
            "rejects trailing content");
        StringBuilder huge = new StringBuilder(StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES + 64);
        huge.append("{\"schemaVersion\":1,\"items\":[\"");
        for (int i = 0; i < StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES; i++) huge.append('a');
        huge.append("\"]}");
        expectFail(huge.toString(), "rejects oversized JSON");

        /* 5. Validate bundled starter asset app/assets/store-featured.json */
        Path assetPath = Path.of("app/assets/store-featured.json");
        check(Files.isRegularFile(assetPath), "app/assets/store-featured.json exists");
        String assetJson = Files.readString(assetPath, StandardCharsets.UTF_8);
        StoreFeaturedLogic.Catalog bundled = StoreFeaturedLogic.parseCatalogJson(assetJson);
        check(bundled.categories.size() == 6, "bundled catalog has 6 categories, got " + bundled.categories.size());
        check(bundled.items.size() >= 20, "bundled catalog has >= 20 items, got " + bundled.items.size());
        boolean hasNixpkgs = false, hasOronix = false, hasNur = false;
        boolean hasWmNiri = false, hasPresetNiri = false;
        for (StoreFeaturedLogic.FeaturedItem it : bundled.items) {
            check(!it.name.en.isEmpty() && !it.name.zh.isEmpty(), "bundled item " + it.attr + " has bilingual name");
            check(!it.description.en.isEmpty() && !it.description.zh.isEmpty(),
                "bundled item " + it.attr + " has bilingual description");
            check(!it.categories.isEmpty(), "bundled item " + it.attr + " has category");
            if (NixStoreLogic.DEFAULT_SOURCE_ID.equals(it.sourceId)) hasNixpkgs = true;
            if (NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(it.sourceId)) {
                hasOronix = true;
                if ("wm-niri".equals(it.attr)) {
                    hasWmNiri = true;
                    check("oronix-wm-niri".equals(it.pname) && !it.unfree
                        && it.categories.contains("recommended") && it.categories.contains("oronix"),
                        "bundled wm-niri metadata contract");
                }
                if ("preset-niri".equals(it.attr)) {
                    hasPresetNiri = true;
                    check("oronix-preset-niri".equals(it.pname) && !it.unfree
                        && it.categories.contains("oronix"),
                        "bundled preset-niri metadata contract");
                }
            }
            if (NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(it.sourceId)) hasNur = true;
        }
        check(hasNixpkgs && hasOronix && hasNur, "bundled catalog includes nixos-unstable, oronix-packages, and qrzbing-nur-packages");
        check(hasWmNiri && hasPresetNiri, "bundled catalog includes wm-niri and preset-niri");
        check(StoreFeaturedLogic.visibleCategories(bundled, "aarch64-linux").size() == 6,
            "bundled catalog has all 6 categories visible on aarch64-linux");

        System.out.println("StoreFeaturedLogicTest: " + passed + " checks passed");
    }
}
