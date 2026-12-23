package today.honkai.oronix.template;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.store.NixStoreLogic;

/** Standalone host unit test for Official Presets Catalog (TemplateLogic & BuiltinTemplates). */
public final class TemplateLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            TemplateLogic.parseCatalogJson(json, false);
            throw new AssertionError("FAIL (expected IOException): " + msg);
        } catch (IOException expected) {
            passed++;
        }
    }

    public static void main(String[] args) throws Exception {
        /* 0. Static minimal ID check BEFORE I18n init (verifies no <clinit> I18n dependency) */
        check(BuiltinTemplates.isMinimalId(BuiltinTemplates.ID_MINIMAL)
            && BuiltinTemplates.isMinimalId(TemplateLogic.BUILTIN_ID_MINIMAL)
            && !BuiltinTemplates.isMinimalId("kde-desktop")
            && !BuiltinTemplates.isMinimalId("")
            && !BuiltinTemplates.isMinimalId(null), "isMinimalId works before I18n init");
        check(TemplateLogic.CATALOG_URL.equals(NixStoreLogic.ORONIX_PACKAGES_RAW_BASE + "/templates/index.json"),
            "CATALOG_URL points to official oronix-packages templates/index.json");

        /* 1. Initialize compiled i18n assets & test Minimal preset across en and zh-CN */
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        TemplateLogic.TemplateSpec minEn = BuiltinTemplates.buildMinimal();
        check(BuiltinTemplates.ID_MINIMAL.equals(minEn.id) && minEn.builtin
            && "Oronix".equals(minEn.author)
            && minEn.packages.isEmpty() && minEn.customApps.isEmpty() && minEn.appOverrides.isEmpty()
            && !minEn.hasAnythingToApply() && !minEn.hasPortableSettings()
            && minEn.suggestedName.isEmpty(), "minimal preset en contract");
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        TemplateLogic.TemplateSpec minZh = BuiltinTemplates.buildMinimal();
        check(!minZh.name.isEmpty() && !minZh.name.equals(minEn.name)
            && !minZh.description.isEmpty() && !minZh.description.equals(minEn.description),
            "minimal preset localizes dynamically in zh-CN");
        I18n.setLanguage(I18n.TAG_EN, Locale.US);

        /* 2. Parse the REAL bundled app/assets/presets-index.json in BOTH en and zh-CN */
        File catalogFile = new File("app/assets/presets-index.json");
        check(catalogFile.isFile() && catalogFile.length() > 1000, "bundled app/assets/presets-index.json exists");
        String catalogJson = new String(Files.readAllBytes(catalogFile.toPath()), StandardCharsets.UTF_8);

        List<TemplateLogic.TemplateSpec> presetsEn = TemplateLogic.parseCatalogJson(catalogJson, false);
        List<TemplateLogic.TemplateSpec> presetsZh = TemplateLogic.parseCatalogJson(catalogJson, true);
        check(presetsEn.size() == 7 && presetsZh.size() == 7, "bundled catalog parses exactly 7 official presets");

        List<String> expectedIds = Arrays.asList(
            "kde-desktop", "gpu-benchmark", "creative-suite",
            "dev-workspace", "local-vulkan-ai", "wps-office", "box64-wine");
        Map<String, TemplateLogic.TemplateSpec> byIdEn = new HashMap<>();
        Map<String, TemplateLogic.TemplateSpec> byIdZh = new HashMap<>();
        for (int i = 0; i < 7; i++) {
            TemplateLogic.TemplateSpec en = presetsEn.get(i);
            TemplateLogic.TemplateSpec zh = presetsZh.get(i);
            check(expectedIds.get(i).equals(en.id) && en.id.equals(zh.id), "preset order & id: " + expectedIds.get(i));
            check(en.builtin && "Oronix".equals(en.author) && en.hasAnythingToApply(), "official preset meta: " + en.id);
            check(!en.name.isEmpty() && !zh.name.isEmpty() && !en.name.equals(zh.name),
                "bilingual name resolved: " + en.id);
            check(!en.description.isEmpty() && !zh.description.isEmpty() && !en.description.equals(zh.description),
                "bilingual description resolved: " + en.id);
            check(!en.suggestedName.isEmpty() && en.suggestedName.equals(zh.suggestedName),
                "suggestedName present: " + en.id);
            check(!en.flakeAttr.isEmpty() && NixStoreLogic.isValidAttr(en.flakeAttr),
                "flakeAttr valid: " + en.id);
            check(!en.packages.isEmpty(), "preset has packages: " + en.id);
            /* Zero inline bash blobs in customApps! */
            for (TemplateLogic.TemplateCustomApp ca : en.customApps) {
                check(ca.isValid(), "valid customApp: " + ca.key);
                check(!ca.exec.contains("sh -c") && ca.exec.length() < 120,
                    "customApp uses packaged wrapper instead of inline shell blob: " + ca.key);
            }
            byIdEn.put(en.id, en);
            byIdZh.put(zh.id, zh);
        }

        /* 2a. Verify each of the 7 official presets in detail */
        List<String> dualSystems = Arrays.asList("aarch64-linux", "x86_64-linux");
        List<String> armOnly = Collections.singletonList("aarch64-linux");

        TemplateLogic.TemplateSpec kde = byIdEn.get("kde-desktop");
        check("KDE Desktop".equals(kde.suggestedName) && dualSystems.equals(kde.systems)
            && "preset-kde".equals(kde.flakeAttr) && kde.packages.size() == 1
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(kde.packages.get(0).sourceId)
            && "preset-kde".equals(kde.packages.get(0).attr)
            && !kde.packages.get(0).allowUnfree && kde.packages.get(0).allowLocalBuild
            && kde.customApps.isEmpty() && kde.appOverrides.isEmpty(),
            "kde-desktop preset contract");

        TemplateLogic.TemplateSpec gpu = byIdEn.get("gpu-benchmark");
        check("GPU Demo".equals(gpu.suggestedName) && dualSystems.equals(gpu.systems)
            && "preset-gpu-benchmark".equals(gpu.flakeAttr) && Boolean.TRUE.equals(gpu.zink)
            && gpu.packages.size() == 1 && gpu.packages.get(0).allowLocalBuild
            && gpu.customApps.size() == 4
            && "oronix-gpu-info".equals(gpu.customApps.get(0).exec) && gpu.customApps.get(0).terminal,
            "gpu-benchmark preset contract");

        TemplateLogic.TemplateSpec creative = byIdEn.get("creative-suite");
        check("Creative".equals(creative.suggestedName) && dualSystems.equals(creative.systems)
            && "preset-creative".equals(creative.flakeAttr) && Boolean.TRUE.equals(creative.zink)
            && creative.packages.size() == 1 && creative.packages.get(0).allowLocalBuild
            && creative.appOverrides.size() == 2
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(creative.appOverrides.get("blender.desktop").orientation)
            && creative.appOverrides.get("blender.desktop").disableAutoIme
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(creative.appOverrides.get("org.kde.krita.desktop").orientation)
            && creative.appOverrides.get("org.kde.krita.desktop").disableAutoIme,
            "creative-suite preset contract");

        TemplateLogic.TemplateSpec dev = byIdEn.get("dev-workspace");
        check("Dev".equals(dev.suggestedName) && dualSystems.equals(dev.systems)
            && "preset-dev".equals(dev.flakeAttr)
            && Boolean.FALSE.equals(dev.fakeRoot) && "dev".equals(dev.username)
            && Boolean.TRUE.equals(dev.zink) && Boolean.TRUE.equals(dev.compatSandbox)
            && dev.packages.size() == 1 && dev.packages.get(0).allowLocalBuild,
            "dev-workspace preset contract");

        TemplateLogic.TemplateSpec ai = byIdEn.get("local-vulkan-ai");
        check("Vulkan AI".equals(ai.suggestedName) && dualSystems.equals(ai.systems)
            && "preset-vulkan-ai".equals(ai.flakeAttr) && Boolean.TRUE.equals(ai.zink)
            && ai.packages.size() == 1 && ai.packages.get(0).allowLocalBuild
            && ai.customApps.size() == 2
            && "oronix-ai-devices".equals(ai.customApps.get(0).exec)
            && "oronix-llama-webui".equals(ai.customApps.get(1).exec),
            "local-vulkan-ai preset contract");

        TemplateLogic.TemplateSpec wps = byIdEn.get("wps-office");
        check("WPS Office".equals(wps.suggestedName) && dualSystems.equals(wps.systems)
            && "preset-office-fonts".equals(wps.flakeAttr)
            && Boolean.FALSE.equals(wps.fakeRoot) && "office".equals(wps.username)
            && Boolean.TRUE.equals(wps.compatSandbox) && wps.zink == null
            && wps.appOverrides.size() == 1 && wps.appOverrides.get("wps-office-diagnostictool.desktop").hidden
            && wps.packages.size() == 2,
            "wps-office preset settings & overrides");
        TemplateLogic.TemplatePkg wpsMain = wps.packages.get(0);
        TemplateLogic.TemplatePkg wpsFonts = wps.packages.get(1);
        check(NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(wpsMain.sourceId)
            && "wpsoffice-365".equals(wpsMain.attr)
            && wpsMain.allowUnfree && !wpsMain.allowLocalBuild
            && dualSystems.equals(wpsMain.systems),
            "wpsoffice-365 uses qrzbing-nur-packages, unfree=true, allowLocalBuild=false");
        check(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(wpsFonts.sourceId)
            && "preset-office-fonts".equals(wpsFonts.attr)
            && !wpsFonts.allowUnfree && wpsFonts.allowLocalBuild
            && dualSystems.equals(wpsFonts.systems),
            "preset-office-fonts uses oronix-packages, unfree=false, allowLocalBuild=true");

        TemplateLogic.TemplateSpec wine = byIdEn.get("box64-wine");
        check("Windows (Box64)".equals(wine.suggestedName) && armOnly.equals(wine.systems)
            && "preset-box64-wine".equals(wine.flakeAttr)
            && Boolean.FALSE.equals(wine.fakeRoot) && "wine".equals(wine.username)
            && Boolean.TRUE.equals(wine.zink) && Boolean.TRUE.equals(wine.compatSandbox)
            && wine.packages.size() == 1
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(wine.packages.get(0).sourceId)
            && "preset-box64-wine".equals(wine.packages.get(0).attr)
            && !wine.packages.get(0).allowUnfree && wine.packages.get(0).allowLocalBuild
            && armOnly.equals(wine.packages.get(0).systems)
            && wine.customApps.size() == 4
            && "oronix-wine-run".equals(wine.customApps.get(0).exec)
            && "oronix-wine winecfg".equals(wine.customApps.get(1).exec)
            && "oronix-wine winefile".equals(wine.customApps.get(2).exec)
            && "oronix-wine-dxvk".equals(wine.customApps.get(3).exec)
            && wine.appOverrides.size() == 1
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(wine.appOverrides.get("builtin:wine-explorer").orientation)
            && wine.appOverrides.get("builtin:wine-explorer").disableAutoIme,
            "box64-wine preset contract");

        /* Verify every preset-* glue derivation name passes NixStoreLogic allowlist */
        for (TemplateLogic.TemplateSpec p : presetsEn) {
            for (TemplateLogic.TemplatePkg pkg : p.packages) {
                if (pkg.allowLocalBuild) {
                    String fakeDrv = "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-" + pkg.attr + ".drv";
                    check(NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(fakeDrv)),
                        "allowLocalBuild glue drv whitelisted: " + pkg.attr);
                }
            }
        }

        /* 3. Hostile / invalid catalog JSON rejection & allowLocalBuild hardening */
        expectParseFail(null, "null json");
        expectParseFail("", "empty json");
        expectParseFail("   ", "whitespace json");
        expectParseFail("not-json", "malformed json");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[]}", "empty presets list");
        expectParseFail("{\"presets\":[{\"id\":\"a\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "missing schemaVersion");
        expectParseFail("{\"schemaVersion\":2,\"presets\":[{\"id\":\"a\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "unsupported schemaVersion=2");
        expectParseFail("{\"schemaVersion\":\"1\",\"presets\":[{\"id\":\"a\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "string schemaVersion rejected");
        expectParseFail("{\"schemaVersion\":1,\"flakeRepo\":\"github:evil/repo\",\"presets\":[{\"id\":\"a\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "non-official flakeRepo rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"a\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]} trailing",
            "trailing garbage rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"evil\",\"packages\":[{\"sourceId\":\"evil-third-party\",\"attr\":\"foo\"}]}]}",
            "preset with only non-builtin sourceId rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"bad-attr\",\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"bad attr#x\"}]}]}",
            "preset with only invalid attr rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"../escape\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "path-traversal preset id rejected");
        expectParseFail("{\"schemaVersion\":1,\"presets\":[{\"id\":\"builtin_minimal\",\"packages\":[{\"sourceId\":\"oronix-packages\",\"attr\":\"preset-a\"}]}]}",
            "builtin_minimal id override rejected");

        /* Oversized JSON (> 2 MiB) rejected */
        StringBuilder huge = new StringBuilder(TemplateLogic.MAX_CATALOG_JSON_BYTES + 64);
        huge.append("{\"schemaVersion\":1,\"presets\":[],\"pad\":\"");
        for (int i = 0; i < TemplateLogic.MAX_CATALOG_JSON_BYTES + 16; i++) huge.append('a');
        huge.append("\"}");
        expectParseFail(huge.toString(), "oversized catalog JSON rejected");

        /* Mixed valid + hostile entries: hostile packages/fields ignored, allowLocalBuild never trusted from JSON */
        String hardeningJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"flakeRepo\": \"github:qrzbing/oronix-packages\",\n"
            + "  \"unknownRoot\": [1, 2, 3],\n"
            + "  \"presets\": [\n"
            + "    {\"id\": \"dup\", \"name\": {\"en\": \"Only English\"}, \"unknownField\": {\"nested\": true},\n"
            + "     \"packages\": [\n"
            + "       {\"sourceId\": \"evil-repo\", \"attr\": \"malware\", \"allowLocalBuild\": true},\n"
            + "       {\"sourceId\": \"nixos-unstable\", \"attr\": \"bad attr\", \"allowLocalBuild\": true},\n"
            + "       {\"sourceId\": \"nixos-unstable\", \"attr\": \"hello\", \"allowLocalBuild\": true},\n"
            + "       {\"sourceId\": \"oronix-packages\", \"attr\": \"untrusted-cpp-build\", \"allowLocalBuild\": true},\n"
            + "       {\"sourceId\": \"oronix-packages\", \"attr\": \"preset-kde\", \"allowLocalBuild\": false}\n"
            + "     ]},\n"
            + "    {\"id\": \"dup\", \"name\": \"Duplicate Ignored\",\n"
            + "     \"packages\": [{\"sourceId\": \"nixos-unstable\", \"attr\": \"git\"}]},\n"
            + "    {\"id\": \"fallback-lang\", \"name\": {\"fr\": \"Bonjour\"}, \"description\": {\"de\": \"Hallo\"},\n"
            + "     \"packages\": [{\"sourceId\": \"qrzbing-nur-packages\", \"attr\": \"wpsoffice-365\", \"allowLocalBuild\": true}]}\n"
            + "  ]\n"
            + "}";
        List<TemplateLogic.TemplateSpec> hardened = TemplateLogic.parseCatalogJson(hardeningJson, true);
        check(hardened.size() == 2, "duplicate id dropped, 2 valid presets kept");
        TemplateLogic.TemplateSpec h0 = hardened.get(0);
        check("dup".equals(h0.id) && "Only English".equals(h0.name), "zh-CN falls back to en when zh-CN absent");
        check(h0.packages.size() == 3, "non-builtin sourceId and invalid attr dropped; 3 valid packages kept");
        check("hello".equals(h0.packages.get(0).attr) && !h0.packages.get(0).allowLocalBuild,
            "injected allowLocalBuild=true ignored for nixos-unstable");
        check("untrusted-cpp-build".equals(h0.packages.get(1).attr) && !h0.packages.get(1).allowLocalBuild,
            "injected allowLocalBuild=true ignored for untrusted oronix-packages attr");
        check("preset-kde".equals(h0.packages.get(2).attr) && h0.packages.get(2).allowLocalBuild,
            "allowLocalBuild auto-enabled for trusted oronix-packages preset-* attr");
        TemplateLogic.TemplateSpec h1 = hardened.get(1);
        check("Bonjour".equals(h1.name) && "Hallo".equals(h1.description),
            "localized text falls back to first non-empty language");
        check(!h1.packages.get(0).allowLocalBuild,
            "injected allowLocalBuild=true ignored for qrzbing-nur-packages");

        /* Direct TemplatePkg constructor also enforces built-in sourceId & glue guard */
        TemplateLogic.TemplatePkg badSrcPkg = new TemplateLogic.TemplatePkg("third-party", "foo", false, true, null);
        check(!badSrcPkg.isValid() && !badSrcPkg.allowLocalBuild, "TemplatePkg rejects non-builtin sourceId");
        TemplateLogic.TemplatePkg untrustedGlue = new TemplateLogic.TemplatePkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "llvm", false, true, null);
        check(untrustedGlue.isValid() && !untrustedGlue.allowLocalBuild,
            "TemplatePkg refuses allowLocalBuild for non-glue attr");

        /* 4. System filtering: aarch64-linux vs x86_64-linux skips box64-wine */
        check(wine.supportsSystem("aarch64-linux") && !wine.supportsSystem("x86_64-linux"),
            "box64-wine preset supports aarch64-linux only");
        TemplateLogic.SystemFilterResult wineArm = TemplateLogic.filterPackagesForSystem(wine.packages, "aarch64-linux");
        TemplateLogic.SystemFilterResult wineX64 = TemplateLogic.filterPackagesForSystem(wine.packages, "x86_64-linux");
        check(wineArm.supported.size() == 1 && wineArm.skippedUnsupported.isEmpty(),
            "box64-wine pkg supported on aarch64-linux");
        check(wineX64.supported.isEmpty() && wineX64.skippedUnsupported.size() == 1,
            "box64-wine pkg skipped on x86_64-linux");

        TemplateLogic.SystemFilterResult wpsX64 = TemplateLogic.filterPackagesForSystem(wps.packages, "x86_64-linux");
        TemplateLogic.SystemFilterResult wpsRiscv = TemplateLogic.filterPackagesForSystem(wps.packages, "riscv64-linux");
        check(wpsX64.supported.size() == 2 && wpsX64.skippedUnsupported.isEmpty(),
            "wps-office supported on x86_64-linux");
        check(wpsRiscv.supported.isEmpty() && wpsRiscv.skippedUnsupported.size() == 2,
            "wps-office skipped on riscv64-linux");

        /* 5. Installed & missing package filtering */
        List<NixStoreLogic.InstalledPkg> installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg(NixStoreLogic.QRZ_NUR_SOURCE_ID, "wpsoffice-365", "rev1",
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-wpsoffice-365",
                Collections.emptyList(), "wpsoffice-365"),
            new NixStoreLogic.InstalledPkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID,
                "packages.aarch64-linux.preset-kde", "rev2",
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-preset-kde",
                Collections.emptyList(), "preset-kde"));
        Set<String> installedAttrs = TemplateLogic.collectInstalledAttrs(installed);
        check(installedAttrs.contains("wpsoffice-365") && installedAttrs.contains("preset-kde"),
            "collectInstalledAttrs strips system prefix");
        TemplateLogic.MissingFilterResult wpsMiss = TemplateLogic.selectMissingPackages(wps.packages, installedAttrs);
        check(wpsMiss.alreadyInstalled.size() == 1 && "wpsoffice-365".equals(wpsMiss.alreadyInstalled.get(0).attr)
            && wpsMiss.missing.size() == 1 && "preset-office-fonts".equals(wpsMiss.missing.get(0).attr),
            "selectMissingPackages detects installed wpsoffice-365 and missing preset-office-fonts");
        TemplateLogic.MissingFilterResult kdeMiss = TemplateLogic.selectMissingPackages(kde.packages, installedAttrs);
        check(kdeMiss.missing.isEmpty() && kdeMiss.alreadyInstalled.size() == 1,
            "selectMissingPackages detects installed preset-kde");

        /* 6. Disabled built-in honkai cache detection */
        List<NixStoreLogic.SourceSpec> builtinSources = NixStoreLogic.builtinSources();
        MirrorLogic.ExtraCacheSpec honkaiEnabled = MirrorLogic.BUILTIN_HONKAI_CACHE;
        MirrorLogic.ExtraCacheSpec honkaiDisabled = new MirrorLogic.ExtraCacheSpec(
            honkaiEnabled.id, honkaiEnabled.name, honkaiEnabled.url,
            honkaiEnabled.publicKey, honkaiEnabled.priority, false, true);

        check(TemplateLogic.collectDisabledLinkedCaches(
                kde, "aarch64-linux", builtinSources, Collections.singletonList(honkaiEnabled)).isEmpty(),
            "enabled honkai cache needs no prompt");
        List<MirrorLogic.ExtraCacheSpec> kdeDisabled = TemplateLogic.collectDisabledLinkedCaches(
            kde, "aarch64-linux", builtinSources, Collections.singletonList(honkaiDisabled));
        check(kdeDisabled.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(kdeDisabled.get(0).id),
            "disabled honkai cache detected for oronix-packages preset");
        List<MirrorLogic.ExtraCacheSpec> wpsDisabled = TemplateLogic.collectDisabledLinkedCaches(
            wps, "aarch64-linux", builtinSources, Collections.singletonList(honkaiDisabled));
        check(wpsDisabled.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(wpsDisabled.get(0).id),
            "disabled honkai cache deduplicated across qrzbing-nur-packages + oronix-packages");
        check(TemplateLogic.collectDisabledLinkedCaches(
                wine, "x86_64-linux", builtinSources, Collections.singletonList(honkaiDisabled)).isEmpty(),
            "box64-wine skipped on x86_64 does not prompt to re-enable honkai cache");

        /* 7. deduplicateInstanceName & formatPackageSummary */
        check("Dev".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Collections.singletonList("Other"))),
            "deduplicateInstanceName keeps unused base");
        check("Dev 2".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("dev", "Other"))),
            "deduplicateInstanceName case-insensitive collision -> Dev 2");
        check("Dev 3".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("Dev", "dev 2"))),
            "deduplicateInstanceName increments to Dev 3");
        check("".equals(BuiltinTemplates.deduplicateInstanceName("  ", Collections.emptyList())),
            "deduplicateInstanceName handles blank");

        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        check(TemplateLogic.formatPackageSummary(minEn).contains("0"), "formatPackageSummary minimal en");
        check(TemplateLogic.formatPackageSummary(kde).contains("preset-kde"), "formatPackageSummary 1 pkg en");
        String wpsSum = TemplateLogic.formatPackageSummary(wps);
        check(wpsSum.contains("2") && wpsSum.contains("wpsoffice-365") && wpsSum.contains("preset-office-fonts"),
            "formatPackageSummary 2 pkgs en");
        TemplateLogic.TemplateSpec many = new TemplateLogic.TemplateSpec();
        for (int i = 1; i <= 5; i++) {
            many.packages.add(new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, "pkg" + i, false, false, null));
        }
        String manySum = TemplateLogic.formatPackageSummary(many);
        check(manySum.contains("5") && manySum.contains("pkg1") && manySum.contains("pkg3") && !manySum.contains("pkg4"),
            "formatPackageSummary truncates after 3 pkgs");

        System.out.println("TemplateLogicTest: " + passed + " checks passed");
    }
}
