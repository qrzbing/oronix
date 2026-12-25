package today.honkai.oronix.distro;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Pure-JVM unit tests for AppCompatLogic (compat/app-recipes.json parser, caps, security gates). */
public final class AppCompatLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectFail(String json, String msg) {
        boolean threw = false;
        try {
            AppCompatLogic.parseJson(json);
        } catch (IOException e) {
            threw = true;
        }
        check(threw, msg);
    }

    public static void main(String[] args) throws Exception {
        /* 1. Bundled asset app/assets/compat/app-recipes.json parses cleanly and matches expected recipes */
        Path asset = Path.of("app/assets/compat/app-recipes.json");
        check(Files.isRegularFile(asset), "bundled app/assets/compat/app-recipes.json exists");
        byte[] raw = Files.readAllBytes(asset);
        AppCompatLogic.Rules bundled = AppCompatLogic.parseJson(raw);
        check(bundled.firefoxApps.contains("firefox") && bundled.firefoxApps.contains("librewolf"),
            "bundled firefox recipe list");
        check(bundled.electronApps.contains("code") && bundled.electronApps.contains("paseo-desktop"),
            "bundled electron recipe list");
        check(bundled.vscodeApps.contains("code") && bundled.vscodeApps.contains("codium"),
            "bundled vscode recipe list");
        check(bundled.zedApps.contains("zed") && bundled.zedApps.contains("dev.zed.zed"),
            "bundled zed recipe list");
        check(bundled.x11Apps.contains("wps") && bundled.x11Apps.contains("wps-office-prometheus"),
            "bundled x11 recipe list");
        check(bundled.wineApps.contains("wine") && bundled.wineApps.contains("explorer.exe"),
            "bundled wine recipe list");
        check(bundled.paseoApps.contains("paseo") && bundled.paseoApps.contains("paseo-desktop"),
            "bundled paseoApps list");
        Map<String, String> mscoreEnv = bundled.resolveAppEnvDefaults("mscore", "org.musescore.MuseScore.desktop");
        check("wayland;xcb".equals(mscoreEnv.get("MU_QT_QPA_PLATFORM")),
            "bundled mscore appEnvDefaults");
        Map<String, String> wcEnv = bundled.resolveAppEnvDefaults("wordcraft", "com.example.WordCraft.desktop");
        check("1".equals(wcEnv.get("WORDCRAFT_WAYLAND")),
            "bundled wordcraft appEnvDefaults sets WORDCRAFT_WAYLAND=1");
        Map<String, String> wcDefEnv = AppCompatLogic.defaultRules().resolveAppEnvDefaults("wordcraft", "wordcraft.desktop");
        check("1".equals(wcDefEnv.get("WORDCRAFT_WAYLAND")),
            "built-in defaultRules mirrors wordcraft WORDCRAFT_WAYLAND=1");

        /* 2. Case normalization, whitespace trimming, and desktop key resolution */
        String customJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"recipes\": {\n"
            + "    \"firefox\": [\" MyFox \"],\n"
            + "    \"electron\": [\"MyElec\"],\n"
            + "    \"vscode\": [\"MyCode\"],\n"
            + "    \"zed\": [\"MyZed\"],\n"
            + "    \"x11\": [\"LegacyApp\"],\n"
            + "    \"wine\": [\"MyWine\"]\n"
            + "  },\n"
            + "  \"paseoApps\": [\"CustomPaseo\"],\n"
            + "  \"appEnvDefaults\": {\n"
            + "    \"myelec\": { \"FOO_BAR\": \"hello world\" },\n"
            + "    \"org.demo.app\": { \"FOO_BAR\": \"override-by-key\", \"DEMO_FLAG\": \"1\" }\n"
            + "  }\n"
            + "}\n";
        AppCompatLogic.Rules custom = AppCompatLogic.parseJson(customJson);
        check(custom.firefoxApps.contains("myfox")
            && custom.electronApps.contains("myelec")
            && custom.vscodeApps.contains("mycode")
            && custom.zedApps.contains("myzed")
            && custom.x11Apps.contains("legacyapp")
            && custom.wineApps.contains("mywine")
            && custom.paseoApps.contains("custompaseo"),
            "lowercases and trims recipe tokens");
        Map<String, String> merged = custom.resolveAppEnvDefaults("MyElec", "org.demo.app.desktop");
        check("override-by-key".equals(merged.get("FOO_BAR")) && "1".equals(merged.get("DEMO_FLAG")),
            "merges execBase and stripped desktop key appEnvDefaults");
        check(custom.resolveAppEnvDefaults("unknown", "unknown.desktop").isEmpty(),
            "empty map for unmatched app");

        /* 3. DesktopEntryLogic active rules hot-swap & safe fallback */
        try {
            DesktopEntryLogic.setActiveRules(custom);
            check(DesktopEntryLogic.matchRecipe("myfox", "", "") == DesktopEntryLogic.RECIPE_FIREFOX,
                "active rules drive matchRecipe");
            check(DesktopEntryLogic.isPaseoApp("custompaseo", "", ""),
                "active rules drive isPaseoApp");
            String sc = DesktopEntryLogic.buildLaunchScript(
                "mycode", "mycode", "", "mycode.desktop", DesktopEntryLogic.RECIPE_ELECTRON,
                "", true, true, true, "", "");
            check(sc.contains("--user-data-dir=/root/.config/Code"),
                "active rules vscode group adds --user-data-dir under fakeRoot");
        } finally {
            DesktopEntryLogic.setActiveRules(null);
        }
        check(DesktopEntryLogic.matchRecipe("firefox", "", "") == DesktopEntryLogic.RECIPE_FIREFOX,
            "setActiveRules(null) restores built-in defaults");

        /* 4. Schema version & structural validation */
        expectFail("", "rejects empty string");
        expectFail("{\"recipes\":{}}", "rejects missing schemaVersion");
        expectFail("{\"schemaVersion\":2,\"recipes\":{}}", "rejects schemaVersion != 1");
        expectFail("{\"schemaVersion\":\"1\",\"recipes\":{}}", "rejects string schemaVersion");
        expectFail("{\"schemaVersion\":1}", "rejects missing recipes object");
        expectFail("{\"schemaVersion\":1,\"recipes\":{}} trailing", "rejects trailing content");
        expectFail("{\"schemaVersion\":1,\"recipes\":{\"unknown\":[\"foo\"]}}",
            "rejects unknown recipe group key");
        expectFail("{\"schemaVersion\":1,\"recipes\":{\"firefox\":[\"bad app name\"]}}",
            "rejects whitespace in app name");
        expectFail("{\"schemaVersion\":1,\"recipes\":{\"firefox\":[\"../etc/passwd\"]}}",
            "rejects path traversal in app name");
        expectFail("{\"schemaVersion\":1,\"recipes\":{\"firefox\":[123]}}",
            "rejects non-string app entry");

        /* 5. Security gate: rejects EVERY dangerous env key and invalid env key/value in appEnvDefaults */
        String[] dangerousKeys = {
            "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "LD_DEBUG",
            "PATH", "IFS", "SHELL", "ENV", "BASH_ENV", "PROMPT_COMMAND", "ZDOTDIR",
            "HOME", "USER",
            "NIX_CONF_DIR", "NIX_CONFIG", "NIX_USER_CONF_FILES",
            "ELECTRON_RUN_AS_NODE",
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "http_proxy", "https_proxy", "all_proxy",
            "VK_DRIVER_FILES", "VK_ICD_FILENAMES",
            "ORONIX_DISABLE_VGBM", "ORONIX_CUSTOM"
        };
        for (String dk : dangerousKeys) {
            expectFail("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{\"" + dk + "\":\"evil\"}}}",
                "rejects dangerous appEnvDefaults key: " + dk);
        }
        expectFail("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{\"1BAD\":\"x\"}}}",
            "rejects invalid env key starting with digit");
        expectFail("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{\"BAD-KEY\":\"x\"}}}",
            "rejects invalid env key with hyphen");
        expectFail("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{\"OK_KEY\":\"line1\\nline2\"}}}",
            "rejects newline in env value");
        expectFail("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{\"OK_KEY\":123}}}",
            "rejects non-string env value");

        /* 6. Size cap (256 KiB) & entry count caps */
        byte[] huge = new byte[AppCompatLogic.MAX_JSON_BYTES + 1];
        boolean sizeErr = false;
        try {
            AppCompatLogic.parseJson(huge);
        } catch (IOException e) {
            sizeErr = true;
        }
        check(sizeErr, "rejects JSON exceeding 256 KiB cap");

        StringBuilder tooManyApps = new StringBuilder("{\"schemaVersion\":1,\"recipes\":{\"firefox\":[");
        for (int i = 0; i <= AppCompatLogic.MAX_RECIPE_APPS_PER_GROUP; i++) {
            if (i > 0) tooManyApps.append(',');
            tooManyApps.append("\"app").append(i).append('"');
        }
        tooManyApps.append("]}}");
        expectFail(tooManyApps.toString(), "rejects >MAX_RECIPE_APPS_PER_GROUP entries");

        StringBuilder tooManyVars = new StringBuilder("{\"schemaVersion\":1,\"recipes\":{},\"appEnvDefaults\":{\"demo\":{");
        for (int i = 0; i <= AppCompatLogic.MAX_ENV_VARS_PER_APP; i++) {
            if (i > 0) tooManyVars.append(',');
            tooManyVars.append("\"V_").append(i).append("\":\"1\"");
        }
        tooManyVars.append("}}}");
        expectFail(tooManyVars.toString(), "rejects >MAX_ENV_VARS_PER_APP vars per app");

        System.out.println("AppCompatLogicTest: " + passed + " checks passed");
    }
}
