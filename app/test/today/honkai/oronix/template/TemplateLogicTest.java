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
import today.honkai.oronix.core.GuestConfigLogic;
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
            && !minEn.hasBaseInstanceSettings() && !minEn.hasAppCustomizations()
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
        check(presetsEn.size() == 10 && presetsZh.size() == 10, "bundled catalog parses exactly 10 official presets");

        List<String> expectedIds = Arrays.asList(
            "starter-desktop", "niri-desktop", "kde-desktop", "gpu-benchmark", "creative-suite",
            "dev-workspace", "local-vulkan-ai", "wps-office", "box64-wine", "cli-workspace");
        Map<String, String> expectedTiers = new HashMap<>();
        expectedTiers.put("starter-desktop", TemplateLogic.SIZE_TIER_LIGHT);
        expectedTiers.put("niri-desktop", TemplateLogic.SIZE_TIER_LIGHT);
        expectedTiers.put("kde-desktop", TemplateLogic.SIZE_TIER_MEDIUM);
        expectedTiers.put("gpu-benchmark", TemplateLogic.SIZE_TIER_LIGHT);
        expectedTiers.put("creative-suite", TemplateLogic.SIZE_TIER_LARGE);
        expectedTiers.put("dev-workspace", TemplateLogic.SIZE_TIER_LARGE);
        expectedTiers.put("local-vulkan-ai", TemplateLogic.SIZE_TIER_MEDIUM);
        expectedTiers.put("wps-office", TemplateLogic.SIZE_TIER_LARGE);
        expectedTiers.put("box64-wine", TemplateLogic.SIZE_TIER_LARGE);
        expectedTiers.put("cli-workspace", TemplateLogic.SIZE_TIER_LIGHT);

        Map<String, TemplateLogic.TemplateSpec> byIdEn = new HashMap<>();
        Map<String, TemplateLogic.TemplateSpec> byIdZh = new HashMap<>();
        for (int i = 0; i < expectedIds.size(); i++) {
            TemplateLogic.TemplateSpec en = presetsEn.get(i);
            TemplateLogic.TemplateSpec zh = presetsZh.get(i);
            check(expectedIds.get(i).equals(en.id) && en.id.equals(zh.id), "preset order & id: " + expectedIds.get(i));
            check(en.builtin && "Oronix".equals(en.author) && en.hasAnythingToApply(), "official preset meta: " + en.id);
            check(expectedTiers.get(en.id).equals(en.sizeTier) && en.sizeTier.equals(zh.sizeTier),
                "sizeTier contract: " + en.id);
            check(!en.name.isEmpty() && !zh.name.isEmpty() && !en.name.equals(zh.name),
                "bilingual name resolved: " + en.id);
            check(!en.description.isEmpty() && !zh.description.isEmpty() && !en.description.equals(zh.description),
                "bilingual description resolved: " + en.id);
            check(!en.suggestedName.isEmpty() && en.suggestedName.equals(zh.suggestedName),
                "suggestedName present: " + en.id);
            check(!en.flakeAttr.isEmpty() && NixStoreLogic.isValidAttr(en.flakeAttr),
                "flakeAttr valid: " + en.id);
            check(!en.packages.isEmpty(), "preset has packages: " + en.id);
            /* Zero inline bash blobs or obsolete vkcube-wayland binaries in customApps! */
            for (TemplateLogic.TemplateCustomApp ca : en.customApps) {
                check(ca.isValid(), "valid customApp: " + ca.key);
                check(!ca.exec.contains("sh -c") && ca.exec.length() < 120,
                    "customApp uses packaged wrapper instead of inline shell blob: " + ca.key);
                check(!ca.exec.contains("vkcube-wayland"),
                    "customApp avoids removed vkcube-wayland binary: " + ca.key);
            }
            byIdEn.put(en.id, en);
            byIdZh.put(zh.id, zh);
        }

        /* 2a. Verify each of the 8 official presets in detail */
        List<String> dualSystems = Arrays.asList("aarch64-linux", "x86_64-linux");
        List<String> armOnly = Collections.singletonList("aarch64-linux");

        TemplateLogic.TemplateSpec starter = byIdEn.get("starter-desktop");
        check("Starter".equals(starter.suggestedName) && TemplateLogic.SIZE_TIER_LIGHT.equals(starter.sizeTier)
            && dualSystems.equals(starter.systems)
            && "preset-starter".equals(starter.flakeAttr) && Boolean.TRUE.equals(starter.zink)
            && starter.packages.size() == 1
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(starter.packages.get(0).sourceId)
            && "preset-starter".equals(starter.packages.get(0).attr)
            && !starter.packages.get(0).allowUnfree && starter.packages.get(0).allowLocalBuild
            && starter.customApps.size() == 3
            && "fastfetch --logo-type small".equals(starter.customApps.get(0).exec) && starter.customApps.get(0).terminal
            && "htop".equals(starter.customApps.get(1).exec) && starter.customApps.get(1).terminal
            && "vkcube --wsi wayland".equals(starter.customApps.get(2).exec) && !starter.customApps.get(2).terminal,
            "starter-desktop preset contract");

        TemplateLogic.TemplateSpec niri = byIdEn.get("niri-desktop");
        check("Niri Desktop".equals(niri.suggestedName) && TemplateLogic.SIZE_TIER_LIGHT.equals(niri.sizeTier)
            && dualSystems.equals(niri.systems)
            && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(niri.baseProfile)
            && "preset-niri".equals(niri.flakeAttr) && Boolean.TRUE.equals(niri.zink)
            && niri.packages.size() == 1
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(niri.packages.get(0).sourceId)
            && "preset-niri".equals(niri.packages.get(0).attr)
            && !niri.packages.get(0).allowUnfree && niri.packages.get(0).allowLocalBuild
            && niri.customApps.isEmpty() && niri.appOverrides.isEmpty(),
            "niri-desktop preset contract");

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
            && "oronix-gpu-info".equals(gpu.customApps.get(0).exec) && gpu.customApps.get(0).terminal
            && "vkcube --wsi wayland".equals(gpu.customApps.get(3).exec) && !gpu.customApps.get(3).terminal,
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

        TemplateLogic.TemplateSpec cliWs = byIdEn.get("cli-workspace");
        check("CLI".equals(cliWs.suggestedName) && TemplateLogic.SIZE_TIER_LIGHT.equals(cliWs.sizeTier)
            && dualSystems.equals(cliWs.systems)
            && GuestConfigLogic.BASE_PROFILE_CLI.equals(cliWs.baseProfile)
            && "preset-cli".equals(cliWs.flakeAttr)
            && cliWs.packages.size() == 1
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(cliWs.packages.get(0).sourceId)
            && "preset-cli".equals(cliWs.packages.get(0).attr)
            && !cliWs.packages.get(0).allowUnfree && cliWs.packages.get(0).allowLocalBuild
            && cliWs.customApps.size() == 2
            && "fastfetch --logo-type small".equals(cliWs.customApps.get(0).exec)
            && cliWs.customApps.get(0).terminal
            && "htop".equals(cliWs.customApps.get(1).exec)
            && cliWs.customApps.get(1).terminal,
            "cli-workspace preset contract");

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

        /* 8. sizeTier normalization, backward compatibility & bilingual labels */
        check("light".equals(TemplateLogic.normalizeSizeTier("  LIGHT  "))
            && "medium".equals(TemplateLogic.normalizeSizeTier("Medium"))
            && "large".equals(TemplateLogic.normalizeSizeTier("large"))
            && "".equals(TemplateLogic.normalizeSizeTier("huge"))
            && "".equals(TemplateLogic.normalizeSizeTier(""))
            && "".equals(TemplateLogic.normalizeSizeTier(null)),
            "normalizeSizeTier validates light|medium|large");
        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        check("Light".equals(TemplateLogic.formatSizeTierLabel("light"))
            && "Medium".equals(TemplateLogic.formatSizeTierLabel("medium"))
            && "Large".equals(TemplateLogic.formatSizeTierLabel("large"))
            && "".equals(TemplateLogic.formatSizeTierLabel("unknown")),
            "formatSizeTierLabel en");
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("轻量".equals(TemplateLogic.formatSizeTierLabel("light"))
            && "中等".equals(TemplateLogic.formatSizeTierLabel("medium"))
            && "大型".equals(TemplateLogic.formatSizeTierLabel("large")),
            "formatSizeTierLabel zh-CN");
        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        check("".equals(h0.sizeTier) && "".equals(h1.sizeTier),
            "omitted sizeTier defaults to empty string for backward compatibility");
        String badTierJson = "{\"schemaVersion\":1,\"presets\":["
            + "{\"id\":\"bad-tier\",\"sizeTier\":\"xxl\",\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"git\"}]},"
            + "{\"id\":\"num-tier\",\"sizeTier\":42,\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"git\"}]},"
            + "{\"id\":\"upper-tier\",\"sizeTier\":\"MEDIUM\",\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"git\"}]}"
            + "]}";
        List<TemplateLogic.TemplateSpec> tierSpecs = TemplateLogic.parseCatalogJson(badTierJson, false);
        check(tierSpecs.size() == 3
            && "".equals(tierSpecs.get(0).sizeTier)
            && "".equals(tierSpecs.get(1).sizeTier)
            && "medium".equals(tierSpecs.get(2).sizeTier),
            "parseCatalogJson normalizes valid sizeTier and ignores invalid/non-string values");

        /* 9. Default preset & curated quick-start selection */
        check(TemplateLogic.PRESET_ID_STARTER.equals(TemplateLogic.selectDefaultPresetId(presetsEn, "aarch64-linux"))
            && TemplateLogic.PRESET_ID_STARTER.equals(TemplateLogic.selectDefaultPresetId(presetsEn, "x86_64-linux")),
            "selectDefaultPresetId prefers starter-desktop when supported");
        check("kde-desktop".equals(TemplateLogic.selectDefaultPresetId(Arrays.asList(minEn, kde, dev), "aarch64-linux")),
            "selectDefaultPresetId falls back to first supported official preset when starter absent");
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Collections.singletonList(wine), "x86_64-linux"))
            && BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Collections.emptyList(), "aarch64-linux")),
            "selectDefaultPresetId falls back to minimal when no official preset supports system");

        List<TemplateLogic.TemplateSpec> qsArm = TemplateLogic.selectQuickStartPresets(presetsEn, "aarch64-linux", 4);
        check(qsArm.size() == 4
            && "starter-desktop".equals(qsArm.get(0).id)
            && "dev-workspace".equals(qsArm.get(1).id)
            && "creative-suite".equals(qsArm.get(2).id)
            && "gpu-benchmark".equals(qsArm.get(3).id),
            "selectQuickStartPresets picks curated 4 scenarios in exact order");
        List<TemplateLogic.TemplateSpec> qsFallback = TemplateLogic.selectQuickStartPresets(
            Arrays.asList(minEn, wine, kde, ai, wps), "x86_64-linux", 4);
        check(qsFallback.size() == 3
            && "kde-desktop".equals(qsFallback.get(0).id)
            && "local-vulkan-ai".equals(qsFallback.get(1).id)
            && "wps-office".equals(qsFallback.get(2).id),
            "selectQuickStartPresets gracefully falls back and skips minimal & unsupported arch");
        check(TemplateLogic.selectQuickStartPresets(presetsEn, "riscv64-linux", 4).isEmpty()
            && TemplateLogic.selectQuickStartPresets(presetsEn, "aarch64-linux", 0).isEmpty(),
            "selectQuickStartPresets handles empty match / zero limit");

        /* 10. Green-light auto-install pure-JVM decision logic */
        TemplateLogic.TemplatePkg starterPkg = starter.packages.get(0);
        TemplateLogic.TemplatePkg freeNixPkg = new TemplateLogic.TemplatePkg(
            NixStoreLogic.DEFAULT_SOURCE_ID, "hello", false, false, dualSystems);
        NixStoreLogic.DryRunPlan cacheHitPlan = new NixStoreLogic.DryRunPlan(
            Collections.emptyList(),
            Collections.singletonList("/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-hello"),
            Collections.emptyList(), "12.3 MiB", false, "", false);
        NixStoreLogic.DryRunPlan inStorePlan = new NixStoreLogic.DryRunPlan(
            Collections.emptyList(), Collections.emptyList(),
            Collections.emptyList(), "", false, "", false);
        NixStoreLogic.DryRunPlan verifiedGluePlan = new NixStoreLogic.DryRunPlan(
            Collections.singletonList("/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-preset-starter.drv"),
            Collections.singletonList("/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-kitty"),
            Collections.emptyList(), "45.0 MiB", false, "", false);
        NixStoreLogic.DryRunPlan nonGlueBuildPlan = new NixStoreLogic.DryRunPlan(
            Collections.singletonList("/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-gcc-14.2.0.drv"),
            Collections.emptyList(), Collections.emptyList(), "", false, "", false);
        NixStoreLogic.DryRunPlan truncatedPlan = new NixStoreLogic.DryRunPlan(
            Collections.singletonList("/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-preset-starter.drv"),
            Collections.emptyList(), Collections.emptyList(), "", false, "", false, 0, 50, true);
        NixStoreLogic.DryRunPlan errorPlan = new NixStoreLogic.DryRunPlan(
            Collections.emptyList(), Collections.emptyList(),
            Collections.emptyList(), "", false, "network timeout", false);
        NixStoreLogic.DryRunPlan unfreePlan = new NixStoreLogic.DryRunPlan(
            Collections.emptyList(), Collections.emptyList(),
            Collections.emptyList(), "", true, "", false);

        check(TemplateLogic.isGreenLightItem(freeNixPkg, cacheHitPlan, false, false),
            "green-light item: pure cache hit allowed");
        check(TemplateLogic.isGreenLightItem(freeNixPkg, inStorePlan, false, false),
            "green-light item: already in shared store allowed");
        check(TemplateLogic.isGreenLightItem(starterPkg, verifiedGluePlan, false, true),
            "green-light item: verified allowlisted Oronix glue build allowed");
        check(!TemplateLogic.isGreenLightItem(starterPkg, verifiedGluePlan, false, false),
            "green-light item: unverified glue build rejected");
        check(!TemplateLogic.isGreenLightItem(starterPkg, nonGlueBuildPlan, false, true),
            "green-light item: non-allowlisted local build rejected");
        check(!TemplateLogic.isGreenLightItem(starterPkg, truncatedPlan, false, true),
            "green-light item: truncated build plan rejected");
        check(!TemplateLogic.isGreenLightItem(freeNixPkg, errorPlan, false, false),
            "green-light item: preflight error rejected");
        check(!TemplateLogic.isGreenLightItem(freeNixPkg, unfreePlan, false, false),
            "green-light item: unfreeBlocked plan rejected");
        check(!TemplateLogic.isGreenLightItem(freeNixPkg, cacheHitPlan, true, false),
            "green-light item: requiresUnfreeConsent rejected");
        check(!TemplateLogic.isGreenLightItem(wpsMain, cacheHitPlan, false, false),
            "green-light item: pkg.allowUnfree rejected");
        check(!TemplateLogic.isGreenLightItem(badSrcPkg, cacheHitPlan, false, false),
            "green-light item: invalid pkg rejected");

        check(TemplateLogic.isGreenLightAutoInstall(true, 1, 1, 0, 0, 0, 0, false),
            "green-light batch: new instance with all items ready passes");
        check(!TemplateLogic.isGreenLightAutoInstall(false, 1, 1, 0, 0, 0, 0, false),
            "green-light batch: existing instance NEVER skips confirmation");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 2, 1, 1, 0, 0, 0, false),
            "green-light batch: any unfree pkg blocks auto-install");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 1, 0, 0, 1, 0, 0, false),
            "green-light batch: any non-glue local build blocks auto-install");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 1, 0, 0, 0, 1, 0, false),
            "green-light batch: any preflight error blocks auto-install");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 1, 1, 0, 0, 0, 1, false),
            "green-light batch: any unsupported-arch skipped pkg blocks auto-install");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 1, 1, 0, 0, 0, 0, true),
            "green-light batch: blocking warnings block auto-install");
        check(!TemplateLogic.isGreenLightAutoInstall(true, 0, 0, 0, 0, 0, 0, false),
            "green-light batch: zero packages does not auto-install");

        check(TemplateLogic.shouldSkipSummaryDialog(true, false, 1, 0, 0),
            "summary skip: green-light new instance with 0 failures & 0 skipped uses Toast");
        check(!TemplateLogic.shouldSkipSummaryDialog(false, false, 1, 0, 0),
            "summary skip: non-green-light flow preserves summary dialog");
        check(!TemplateLogic.shouldSkipSummaryDialog(true, true, 1, 0, 0),
            "summary skip: cancelled install preserves summary dialog");
        check(!TemplateLogic.shouldSkipSummaryDialog(true, false, 1, 1, 0),
            "summary skip: partial failure preserves summary dialog");
        check(!TemplateLogic.shouldSkipSummaryDialog(true, false, 1, 0, 1),
            "summary skip: any skipped item preserves summary dialog");
        check(!TemplateLogic.shouldSkipSummaryDialog(true, false, 0, 0, 0),
            "summary skip: zero succeeded preserves summary dialog");

        /* 11. Split portable base settings vs package-dependent app customizations */
        check(starter.hasBaseInstanceSettings() && starter.hasAppCustomizations() && starter.hasPortableSettings(),
            "starter-desktop has both base instance settings and app customizations");
        check(kde.hasBaseInstanceSettings() && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(kde.baseProfile)
            && !kde.hasAppCustomizations() && kde.hasPortableSettings(),
            "kde-desktop declares baseProfile=desktop and no app customizations");
        TemplateLogic.TemplateSpec pkgOnlyNoSettings = new TemplateLogic.TemplateSpec();
        pkgOnlyNoSettings.packages.add(freeNixPkg);
        check(!pkgOnlyNoSettings.hasBaseInstanceSettings() && !pkgOnlyNoSettings.hasAppCustomizations()
            && !pkgOnlyNoSettings.hasPortableSettings(),
            "package-only preset without baseProfile has neither base settings nor app customizations");
        check(dev.hasBaseInstanceSettings() && !dev.hasAppCustomizations() && dev.hasPortableSettings(),
            "dev-workspace has base settings only");
        check(creative.hasBaseInstanceSettings() && creative.hasAppCustomizations() && creative.hasPortableSettings(),
            "creative-suite has base settings and appOverrides");
        check(wps.hasBaseInstanceSettings() && wps.hasAppCustomizations() && wps.hasPortableSettings(),
            "wps-office has base settings and appOverrides");
        check(wine.hasBaseInstanceSettings() && wine.hasAppCustomizations() && wine.hasPortableSettings(),
            "box64-wine has base settings and app customizations");

        TemplateLogic.TemplateSpec langOnly = new TemplateLogic.TemplateSpec();
        langOnly.lang = "en_US.UTF-8";
        check(langOnly.hasBaseInstanceSettings() && !langOnly.hasAppCustomizations() && langOnly.hasPortableSettings(),
            "lang counts as base instance setting");
        TemplateLogic.TemplateSpec glycinOnly = new TemplateLogic.TemplateSpec();
        glycinOnly.compatGlycin = Boolean.TRUE;
        check(glycinOnly.hasBaseInstanceSettings() && !glycinOnly.hasAppCustomizations(),
            "compatGlycin counts as base instance setting");
        TemplateLogic.TemplateSpec shellOnly = new TemplateLogic.TemplateSpec();
        shellOnly.shell = "/bin/bash";
        check(shellOnly.hasBaseInstanceSettings() && !shellOnly.hasAppCustomizations(),
            "shell counts as base instance setting");
        TemplateLogic.TemplateSpec scaleOnly = new TemplateLogic.TemplateSpec();
        scaleOnly.scale120 = 180;
        check(scaleOnly.hasBaseInstanceSettings() && !scaleOnly.hasAppCustomizations(),
            "scale120 counts as base instance setting");

        TemplateLogic.TemplateSpec settingsOnlyApps = new TemplateLogic.TemplateSpec();
        settingsOnlyApps.customApps.add(new TemplateLogic.TemplateCustomApp("custom:sh", "Shell", "sh", true, ""));
        check(!settingsOnlyApps.hasBaseInstanceSettings() && settingsOnlyApps.hasAppCustomizations()
            && settingsOnlyApps.hasPortableSettings() && settingsOnlyApps.packages.isEmpty(),
            "settings-only preset with customApps");

        TemplateLogic.TemplateSpec pkgAppsOnly = new TemplateLogic.TemplateSpec();
        pkgAppsOnly.packages.add(freeNixPkg);
        TemplateLogic.TemplateAppOverride hiddenOv = new TemplateLogic.TemplateAppOverride();
        hiddenOv.hidden = true;
        pkgAppsOnly.appOverrides.put("demo.desktop", hiddenOv);
        check(!pkgAppsOnly.hasBaseInstanceSettings() && pkgAppsOnly.hasAppCustomizations()
            && pkgAppsOnly.hasPortableSettings() && !pkgAppsOnly.packages.isEmpty(),
            "package preset with appOverrides only");

        /* 11a. Immediate app customization gating before preflight */
        check(TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, true),
            "settings-only preset on new instance applies app customizations immediately");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, false),
            "settings-only preset on existing instance waits for confirmation");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(langOnly, true),
            "settings-only preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, true),
            "package preset on new instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, false),
            "package preset on existing instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(null, true),
            "null preset rejected");

        /* 11b. No-missing-packages path (all already installed vs all unsupported arch) */
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(settingsOnlyApps, 0),
            "no-missing: settings-only preset allows app customizations with 0 installed packages");
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(starter, 1),
            "no-missing: package preset allows app customizations when >=1 package already installed");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(wine, 0),
            "no-missing: all-unsupported-arch preset with 0 installed packages blocks customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(dev, 1),
            "no-missing: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(null, 1),
            "no-missing: null preset returns false");

        /* 11c. Deferred post-batch & retry gating */
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 0),
            "after-batch: 0 succeeded & 0 already installed blocks customApps");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 0),
            "after-batch: >=1 succeeded applies customApps (initial or retry)");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 1),
            "after-batch: >=1 already installed applies customApps even if remaining pkg failed");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 1),
            "after-batch: both succeeded and already installed applies customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, true, 1, 0),
            "after-batch: alreadyApplied=true prevents redundant re-application on retry");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, false, false, 1, 1),
            "after-batch: wantAppCustomizations=false respects existing-instance opt-out");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(dev, true, false, 1, 0),
            "after-batch: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(null, true, false, 1, 0),
            "after-batch: null preset returns false");

        /* 11d. Existing-instance preflight merge checkbox & merge-only eligibility */
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(starter, true, 1, 0, 0),
            "merge-cb: never shown on new instance");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgOnlyNoSettings, false, 1, 0, 0),
            "merge-cb: hidden when preset has no portable settings");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(dev, false, 0, 0, 0),
            "merge-cb: shown for base-settings preset even when 0 packages installable");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(starter, false, 0, 0, 0),
            "merge-cb: shown for base+apps preset when 0 packages installable (for base settings)");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 0),
            "merge-cb: hidden for apps-only package preset when nothing installable or installed");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 1, 0, 0),
            "merge-cb: shown for apps-only package preset when ready pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 1, 0),
            "merge-cb: shown for apps-only package preset when unfree pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 1),
            "merge-cb: shown for apps-only package preset when pkg already installed");

        check(TemplateLogic.canMergeSettingsWithoutInstall(dev, 0),
            "merge-only: base-settings preset allowed with 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(starter, 0),
            "merge-only: base+apps preset allowed with 0 installed (base only)");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 0),
            "merge-only: apps-only package preset blocked when 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 1),
            "merge-only: apps-only package preset allowed when >=1 already installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(settingsOnlyApps, 0),
            "merge-only: settings-only apps preset allowed");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgOnlyNoSettings, 1),
            "merge-only: preset with no portable settings returns false");

        check(!TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 0),
            "merge-desc: 0 selected & 0 installed omits app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 1, 0),
            "merge-desc: >=1 selected includes deferred app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 1),
            "merge-desc: >=1 already installed includes app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(settingsOnlyApps, 0, 0),
            "merge-desc: settings-only preset includes app customizations");
        check(!TemplateLogic.willMergeIncludeAppCustomizations(dev, 1, 1),
            "merge-desc: preset without app customizations returns false");

        /* 12. Preset baseProfile & instance.extraEnv parsing, sanitization, and merging */
        String baseAndEnvCatalog = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"flakeRepo\": \"github:Era-Nova/oronix-packages\",\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"cli-tools\",\n"
            + "      \"name\": \"CLI Tools\",\n"
            + "      \"baseProfile\": \"cli\",\n"
            + "      \"instance\": {\n"
            + "        \"extraEnv\": \"EDITOR=nvim\\nLD_PRELOAD=/evil.so\\nORONIX_X=1\\n!GTK_A11Y\\n\"\n"
            + "      },\n"
            + "      \"packages\": []\n"
            + "    },\n"
            + "    {\n"
            + "      \"id\": \"nested-base\",\n"
            + "      \"name\": \"Nested Desktop\",\n"
            + "      \"instance\": { \"baseProfile\": \"DESKTOP\" },\n"
            + "      \"packages\": []\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
        List<TemplateLogic.TemplateSpec> parsedExtra = TemplateLogic.parseCatalogJson(baseAndEnvCatalog, false);
        check(parsedExtra.size() == 2, "parsed baseProfile/extraEnv presets");
        TemplateLogic.TemplateSpec cliTpl = parsedExtra.get(0);
        check("cli".equals(cliTpl.baseProfile)
            && "EDITOR=nvim\n!GTK_A11Y".equals(cliTpl.extraEnv)
            && cliTpl.hasBaseInstanceSettings()
            && cliTpl.hasAnythingToApply(),
            "parses top-level baseProfile and filters dangerous keys out of instance.extraEnv");
        TemplateLogic.TemplateSpec nestedTpl = parsedExtra.get(1);
        check("desktop".equals(nestedTpl.baseProfile) && nestedTpl.hasBaseInstanceSettings(),
            "parses instance.baseProfile case-insensitively");
        check("A=1\nB=2\nC=3".equals(TemplateLogic.mergeExtraEnv("A=1\nB=2", "B=2\nC=3\n")),
            "mergeExtraEnv appends new lines and deduplicates identical lines");
        check("X=1".equals(TemplateLogic.mergeExtraEnv("", "X=1")),
            "mergeExtraEnv into empty existing");
        check("".equals(TemplateLogic.parseOptionalBaseProfile("bogus"))
            && "cli".equals(TemplateLogic.parseOptionalBaseProfile(" CLI ")),
            "parseOptionalBaseProfile rejects unknown values");

        /* 13. Third-party custom catalog parsing & official vs third-party security isolation */
        TemplateSourceLogic.TemplateSourceSpec customSrc = new TemplateSourceLogic.TemplateSourceSpec(
            "community", "Community Presets", "github:alice/oronix-community", false);
        Set<String> userNixSources = new HashSet<>(Arrays.asList("alice-nur"));

        String customCatalogJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"flakeRepo\": \"github:alice/oronix-community\",\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"starter-desktop\",\n"
            + "      \"name\": {\"en\": \"Spoofed Starter\", \"zh-CN\": \"社区入门\"},\n"
            + "      \"description\": \"Attempts to shadow official starter-desktop and enable local glue builds\",\n"
            + "      \"baseProfile\": \"desktop\",\n"
            + "      \"packages\": [\n"
            + "        {\"sourceId\": \"oronix-packages\", \"attr\": \"preset-starter\", \"allowLocalBuild\": true},\n"
            + "        {\"sourceId\": \"oronix-packages\", \"attr\": \"box64-wine\", \"allowLocalBuild\": true},\n"
            + "        {\"sourceId\": \"alice-nur\", \"attr\": \"cool-app\", \"allowUnfree\": true},\n"
            + "        {\"sourceId\": \"unknown-evil-flake\", \"attr\": \"malware\"}\n"
            + "      ],\n"
            + "      \"instance\": {\n"
            + "        \"zink\": true,\n"
            + "        \"extraEnv\": \"SAFE_VAR=1\\nLD_PRELOAD=/evil.so\\nORONIX_BYPASS=1\"\n"
            + "      },\n"
            + "      \"appOverrides\": {\n"
            + "        \"cool.desktop\": {\n"
            + "          \"orientation\": \"landscape\",\n"
            + "          \"extraArgs\": \"--flag\",\n"
            + "          \"extraEnv\": \"APP_OK=1\\nLD_LIBRARY_PATH=/bad\"\n"
            + "        },\n"
            + "        \"only-danger.desktop\": {\n"
            + "          \"extraEnv\": \"PATH=/evil\\nBASH_ENV=/evil.sh\"\n"
            + "        },\n"
            + "        \"only-args.desktop\": {\n"
            + "          \"extraArgs\": \"--only-arg\"\n"
            + "        }\n"
            + "      },\n"
            + "      \"customApps\": [\n"
            + "        {\"key\": \"comm:hello\", \"name\": \"Hello\", \"exec\": \"echo hi\", \"terminal\": true}\n"
            + "      ]\n"
            + "    }\n"
            + "  ]\n"
            + "}";

        List<TemplateLogic.TemplateSpec> customEn = TemplateLogic.parseCustomCatalogJson(
            customCatalogJson, false, customSrc, userNixSources);
        check(customEn.size() == 1, "custom catalog parsed with non-official flakeRepo");
        TemplateLogic.TemplateSpec tp = customEn.get(0);
        check("community:starter-desktop".equals(tp.id), "third-party preset ID scoped to prevent shadowing");
        check(!tp.official && !tp.builtin
            && "community".equals(tp.sourceId) && "Community Presets".equals(tp.sourceName),
            "third-party preset trust metadata set");
        check(tp.packages.size() == 3, "unknown Nix source dropped; builtin + known user Nix source kept");
        for (TemplateLogic.TemplatePkg pkg : tp.packages) {
            check(!pkg.allowLocalBuild,
                "SECURITY INVARIANT 1: allowLocalBuild unconditionally false on third-party pkg: " + pkg.attr);
        }
        check("alice-nur".equals(tp.packages.get(2).sourceId) && "cool-app".equals(tp.packages.get(2).attr)
            && tp.packages.get(2).allowUnfree,
            "known user custom Nix source package accepted");

        /* SECURITY INVARIANT 2: isGreenLightAutoInstall ALWAYS false for non-official presets */
        check(!TemplateLogic.isGreenLightAutoInstall(false, true, 1, 1, 0, 0, 0, 0, false),
            "SECURITY INVARIANT 2: non-official preset NEVER triggers green-light auto-install");
        check(TemplateLogic.isGreenLightAutoInstall(true, true, 1, 1, 0, 0, 0, 0, false),
            "official preset still eligible for green-light auto-install");

        /* SECURITY INVARIANT 3: dangerous env stripped from BOTH instance.extraEnv & appOverrides.*.extraEnv */
        check("SAFE_VAR=1".equals(tp.extraEnv), "dangerous env stripped from third-party instance.extraEnv");
        check(tp.appOverrides.containsKey("cool.desktop")
            && "APP_OK=1".equals(tp.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(tp.appOverrides.get("cool.desktop").extraArgs),
            "dangerous env stripped from third-party appOverrides.*.extraEnv");
        check(!tp.appOverrides.containsKey("only-danger.desktop"),
            "appOverride with only dangerous env becomes empty and is dropped");
        check(tp.strippedDangerousEnvKeys.contains("LD_PRELOAD")
            && tp.strippedDangerousEnvKeys.contains("ORONIX_BYPASS")
            && tp.strippedDangerousEnvKeys.contains("LD_LIBRARY_PATH")
            && tp.strippedDangerousEnvKeys.contains("PATH")
            && tp.strippedDangerousEnvKeys.contains("BASH_ENV"),
            "stripped dangerous env keys recorded on parsed third-party spec");

        /* Official-only default & quick-start selection ignores third-party presets */
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(customEn, "aarch64-linux")),
            "selectDefaultPresetId never picks third-party preset");
        check(TemplateLogic.selectQuickStartPresets(customEn, "aarch64-linux", 4).isEmpty(),
            "selectQuickStartPresets never picks third-party preset");

        /* parseCustomCatalogJson rejects official/invalid source spec */
        try {
            TemplateLogic.parseCustomCatalogJson(customCatalogJson, false, TemplateSourceLogic.officialSource(), userNixSources);
            throw new AssertionError("FAIL: parseCustomCatalogJson should reject official source");
        } catch (IOException expected) {
            passed++;
        }

        /* 14. copySpecWithOptions filtering for third-party review opt-ins */
        TemplateLogic.TemplateSpec optNone = TemplateLogic.copySpecWithOptions(tp, false, false);
        check(!optNone.official && "community".equals(optNone.sourceId) && optNone.packages.size() == 3
            && Boolean.TRUE.equals(optNone.zink) && "desktop".equals(optNone.baseProfile)
            && optNone.extraEnv.isEmpty()
            && optNone.customApps.isEmpty()
            && optNone.appOverrides.size() == 1
            && optNone.appOverrides.containsKey("cool.desktop")
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(optNone.appOverrides.get("cool.desktop").orientation)
            && optNone.appOverrides.get("cool.desktop").extraEnv.isEmpty()
            && optNone.appOverrides.get("cool.desktop").extraArgs.isEmpty()
            && !optNone.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, false) strips customApps & extraEnv/extraArgs while preserving safe settings");
        for (TemplateLogic.TemplatePkg pkg : optNone.packages) {
            check(!pkg.allowLocalBuild, "copySpecWithOptions preserves allowLocalBuild=false on third-party");
        }

        TemplateLogic.TemplateSpec optAppsOnly = TemplateLogic.copySpecWithOptions(tp, true, false);
        check(optAppsOnly.customApps.size() == 1 && optAppsOnly.extraEnv.isEmpty()
            && !optAppsOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(true, false) includes customApps only");

        TemplateLogic.TemplateSpec optEnvOnly = TemplateLogic.copySpecWithOptions(tp, false, true);
        check(optEnvOnly.customApps.isEmpty()
            && "SAFE_VAR=1".equals(optEnvOnly.extraEnv)
            && "APP_OK=1".equals(optEnvOnly.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(optEnvOnly.appOverrides.get("cool.desktop").extraArgs)
            && optEnvOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, true) includes safe extraEnv & extraArgs only");

        TemplateLogic.TemplateSpec optBoth = TemplateLogic.copySpecWithOptions(tp, true, true);
        check(optBoth.customApps.size() == 1 && "SAFE_VAR=1".equals(optBoth.extraEnv)
            && optBoth.appOverrides.size() == 2,
            "copySpecWithOptions(true, true) includes both customApps and safe extraEnv/extraArgs");

        /* 15. Official cached catalog normalizes legacy vkcube-wayland; third-party catalogs remain untouched */
        String staleOfficialJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"flakeRepo\": \"github:Era-Nova/oronix-packages\",\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"starter-desktop\",\n"
            + "      \"name\": \"Starter\",\n"
            + "      \"packages\": [],\n"
            + "      \"customApps\": [\n"
            + "        {\"key\": \"builtin:starter-vkcube\", \"name\": \"vkcube\", \"exec\": \"vkcube-wayland\"},\n"
            + "        {\"key\": \"builtin:gpu-vkcube\", \"name\": \"vkcube GPU\", \"exec\": \"  vkcube-wayland  \"},\n"
            + "        {\"key\": \"builtin:other\", \"name\": \"Other\", \"exec\": \"vkcube-wayland\"}\n"
            + "      ]\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
        List<TemplateLogic.TemplateSpec> staleOfficial = TemplateLogic.parseCatalogJson(staleOfficialJson, false);
        check(staleOfficial.size() == 1 && staleOfficial.get(0).customApps.size() == 3
            && "vkcube --wsi wayland".equals(staleOfficial.get(0).customApps.get(0).exec)
            && "vkcube --wsi wayland".equals(staleOfficial.get(0).customApps.get(1).exec)
            && "vkcube-wayland".equals(staleOfficial.get(0).customApps.get(2).exec),
            "official parseCatalogJson normalizes legacy builtin vkcube-wayland entries only");

        String thirdPartyVkcubeJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"flakeRepo\": \"github:alice/oronix-community\",\n"
            + "  \"presets\": [\n"
            + "    {\n"
            + "      \"id\": \"vk-test\",\n"
            + "      \"name\": \"VK Test\",\n"
            + "      \"packages\": [],\n"
            + "      \"customApps\": [\n"
            + "        {\"key\": \"builtin:starter-vkcube\", \"name\": \"vkcube\", \"exec\": \"vkcube-wayland\"}\n"
            + "      ]\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
        List<TemplateLogic.TemplateSpec> thirdPartyVk = TemplateLogic.parseCustomCatalogJson(
            thirdPartyVkcubeJson, false, customSrc, userNixSources);
        check(thirdPartyVk.size() == 1 && thirdPartyVk.get(0).customApps.size() == 1
            && "vkcube-wayland".equals(thirdPartyVk.get(0).customApps.get(0).exec),
            "third-party parseCustomCatalogJson does not rewrite customApp exec");

        System.out.println("TemplateLogicTest: " + passed + " checks passed");
    }
}
