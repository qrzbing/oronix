package today.honkai.oronix.distro;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.NixCommonLogic;

/**
 * Pure-JVM parser and immutable model for externalized app compatibility rules ({@code compat/app-recipes.json}).
 * Enforces schema version, size/entry caps, allowed recipe keys, sanitized lowercase app identifiers,
 * and rejects any {@code appEnvDefaults} key failing {@link GuestConfigLogic#isValidEnvKey(String)} or
 * {@link GuestConfigLogic#isDangerousEnvKey(String)}.
 */
public final class AppCompatLogic {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_JSON_BYTES = 256 * 1024;
    public static final int MAX_RECIPE_APPS_PER_GROUP = 512;
    public static final int MAX_PASEO_APPS = 64;
    public static final int MAX_ENV_DEFAULT_APPS = 256;
    public static final int MAX_ENV_VARS_PER_APP = 32;
    public static final int MAX_APP_NAME_LEN = 128;
    public static final int MAX_ENV_VAL_LEN = 1024;
    public static final String ASSET_PATH = "compat/app-recipes.json";
    public static final String REMOTE_URL = NixCommonLogic.ORONIX_PACKAGES_RAW_BASE + "/" + ASSET_PATH;

    private static final String GROUP_FIREFOX = "firefox";
    private static final String GROUP_ELECTRON = "electron";
    private static final String GROUP_VSCODE = "vscode";
    private static final String GROUP_ZED = "zed";
    private static final String GROUP_X11 = "x11";
    private static final String GROUP_WINE = "wine";

    private static final Rules DEFAULT_RULES = buildDefaultRules();

    private AppCompatLogic() {}

    /** Immutable validated app compatibility rule set. */
    public static final class Rules {
        public final Set<String> firefoxApps;
        public final Set<String> electronApps;
        public final Set<String> vscodeApps;
        public final Set<String> zedApps;
        public final Set<String> x11Apps;
        public final Set<String> wineApps;
        public final Set<String> paseoApps;
        public final Map<String, Map<String, String>> appEnvDefaults;

        public Rules(Set<String> firefoxApps, Set<String> electronApps, Set<String> vscodeApps,
                     Set<String> zedApps, Set<String> x11Apps, Set<String> wineApps,
                     Set<String> paseoApps, Map<String, Map<String, String>> appEnvDefaults) {
            this.firefoxApps = freezeSet(firefoxApps);
            this.electronApps = freezeSet(electronApps);
            this.vscodeApps = freezeSet(vscodeApps);
            this.zedApps = freezeSet(zedApps);
            this.x11Apps = freezeSet(x11Apps);
            this.wineApps = freezeSet(wineApps);
            this.paseoApps = freezeSet(paseoApps);
            this.appEnvDefaults = freezeEnvDefaults(appEnvDefaults);
        }

        /**
         * Resolves safe per-app environment defaults matching {@code execBase} and/or desktop {@code key}
         * (with and without {@code .desktop}). Returns an unmodifiable map (empty if none match).
         */
        public Map<String, String> resolveAppEnvDefaults(String execBase, String key) {
            if (appEnvDefaults.isEmpty()) return Collections.emptyMap();
            String ex = execBase != null ? execBase.trim().toLowerCase(Locale.US) : "";
            String rawKey = key != null ? key.trim().toLowerCase(Locale.US) : "";
            String strippedKey = rawKey.endsWith(".desktop")
                ? rawKey.substring(0, rawKey.length() - 8) : rawKey;

            Map<String, String> m1 = !ex.isEmpty() ? appEnvDefaults.get(ex) : null;
            Map<String, String> m2 = (!strippedKey.isEmpty() && !strippedKey.equals(ex))
                ? appEnvDefaults.get(strippedKey) : null;
            Map<String, String> m3 = (!rawKey.isEmpty() && !rawKey.equals(strippedKey) && !rawKey.equals(ex))
                ? appEnvDefaults.get(rawKey) : null;

            if (m1 == null && m2 == null && m3 == null) return Collections.emptyMap();
            if (m1 != null && m2 == null && m3 == null) return m1;
            if (m1 == null && m2 != null && m3 == null) return m2;
            if (m1 == null && m2 == null) return m3;

            LinkedHashMap<String, String> merged = new LinkedHashMap<>();
            if (m1 != null) merged.putAll(m1);
            if (m2 != null) merged.putAll(m2);
            if (m3 != null) merged.putAll(m3);
            return Collections.unmodifiableMap(merged);
        }

        private static Set<String> freezeSet(Set<String> src) {
            if (src == null || src.isEmpty()) return Collections.emptySet();
            return Collections.unmodifiableSet(new LinkedHashSet<>(src));
        }

        private static Map<String, Map<String, String>> freezeEnvDefaults(Map<String, Map<String, String>> src) {
            if (src == null || src.isEmpty()) return Collections.emptyMap();
            LinkedHashMap<String, Map<String, String>> outer = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> e : src.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                outer.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(e.getValue())));
            }
            return Collections.unmodifiableMap(outer);
        }
    }

    public static Rules defaultRules() {
        return DEFAULT_RULES;
    }

    private static Rules buildDefaultRules() {
        Set<String> firefox = new HashSet<>(Arrays.asList(
            "firefox", "firefox-esr", "firefox-developer-edition", "firefox-nightly",
            "librewolf", "waterfox", "thunderbird", "zen", "zen-bin", "floorp"
        ));
        Set<String> electron = new HashSet<>(Arrays.asList(
            "code", "code-oss", "code-insiders", "codium", "vscodium", "cursor", "windsurf",
            "electron", "chromium", "google-chrome", "google-chrome-stable", "brave",
            "brave-browser", "obsidian", "discord", "slack", "element-desktop",
            "signal-desktop", "spotify", "vesktop", "paseo-desktop"
        ));
        Set<String> vscode = new HashSet<>(Arrays.asList(
            "code", "code-oss", "code-insiders", "codium", "vscodium", "cursor", "windsurf"
        ));
        Set<String> zed = new HashSet<>(Arrays.asList(
            "zed", "zeditor", "zed-editor", "zed-preview", "dev.zed.zed", "dev.zed.zed-preview"
        ));
        Set<String> x11 = new HashSet<>(Arrays.asList(
            "wps", "et", "wpp", "wpspdf", "wpsoffice",
            "wps-office-wps", "wps-office-et", "wps-office-wpp", "wps-office-pdf", "wps-office-prometheus"
        ));
        Set<String> wine = new HashSet<>(Arrays.asList(
            "wine", "wine64", "oronix-wine", "winecfg", "wineboot", "wineconsole",
            "box64", "oronix-box64",
            "explorer.exe", "regedit", "msiexec", "winefile", "notepad"
        ));
        Set<String> paseo = new HashSet<>(Arrays.asList("paseo", "paseo-desktop"));
        LinkedHashMap<String, Map<String, String>> envDefaults = new LinkedHashMap<>();
        LinkedHashMap<String, String> mscore = new LinkedHashMap<>();
        mscore.put("MU_QT_QPA_PLATFORM", "wayland;xcb");
        envDefaults.put("mscore", mscore);
        LinkedHashMap<String, String> wordcraft = new LinkedHashMap<>();
        wordcraft.put("WORDCRAFT_WAYLAND", "1");
        envDefaults.put("wordcraft", wordcraft);
        return new Rules(firefox, electron, vscode, zed, x11, wine, paseo, envDefaults);
    }

    public static Rules parseJson(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) {
            throw new IOException("Empty app-recipes.json");
        }
        return parseJson(json.getBytes(StandardCharsets.UTF_8));
    }

    public static Rules parseJson(byte[] utf8Bytes) throws IOException {
        if (utf8Bytes == null || utf8Bytes.length == 0) {
            throw new IOException("Empty app-recipes.json");
        }
        if (utf8Bytes.length > MAX_JSON_BYTES) {
            throw new IOException("app-recipes.json exceeds " + MAX_JSON_BYTES + " byte limit");
        }
        JsonStream js = new JsonStream(new ByteArrayInputStream(utf8Bytes));
        js.expect('{');

        boolean hasSchemaVersion = false;
        long schemaVersion = -1L;
        boolean hasRecipes = false;
        Set<String> firefox = new LinkedHashSet<>();
        Set<String> electron = new LinkedHashSet<>();
        Set<String> vscode = new LinkedHashSet<>();
        Set<String> zed = new LinkedHashSet<>();
        Set<String> x11 = new LinkedHashSet<>();
        Set<String> wine = new LinkedHashSet<>();
        Set<String> paseo = new LinkedHashSet<>();
        LinkedHashMap<String, Map<String, String>> envDefaults = new LinkedHashMap<>();

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(key)) {
                int b = js.peekNonWs();
                if (b < '0' || b > '9') {
                    throw new IOException("schemaVersion must be an integer");
                }
                schemaVersion = js.readLongOrSkip();
                hasSchemaVersion = true;
            } else if ("recipes".equals(key)) {
                hasRecipes = true;
                parseRecipesObject(js, firefox, electron, vscode, zed, x11, wine);
            } else if ("paseoApps".equals(key)) {
                parseAppTokenArray(js, paseo, MAX_PASEO_APPS, "paseoApps");
            } else if ("appEnvDefaults".equals(key)) {
                parseAppEnvDefaults(js, envDefaults);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (js.peekNonWs() >= 0) {
            throw new IOException("Unexpected trailing JSON content");
        }
        if (!hasSchemaVersion || schemaVersion != SCHEMA_VERSION) {
            throw new IOException("Unsupported app-recipes.json schemaVersion: " + schemaVersion);
        }
        if (!hasRecipes) {
            throw new IOException("Missing required recipes object");
        }
        return new Rules(firefox, electron, vscode, zed, x11, wine, paseo, envDefaults);
    }

    private static void parseRecipesObject(JsonStream js, Set<String> firefox, Set<String> electron,
                                           Set<String> vscode, Set<String> zed,
                                           Set<String> x11, Set<String> wine) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String group = js.readString();
            js.expect(':');
            Set<String> target;
            if (GROUP_FIREFOX.equals(group)) target = firefox;
            else if (GROUP_ELECTRON.equals(group)) target = electron;
            else if (GROUP_VSCODE.equals(group)) target = vscode;
            else if (GROUP_ZED.equals(group)) target = zed;
            else if (GROUP_X11.equals(group)) target = x11;
            else if (GROUP_WINE.equals(group)) target = wine;
            else throw new IOException("Unknown recipe group: " + group);

            parseAppTokenArray(js, target, MAX_RECIPE_APPS_PER_GROUP, "recipes." + group);
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
    }

    private static void parseAppTokenArray(JsonStream js, Set<String> dst, int cap, String field) throws IOException {
        js.expect('[');
        int count = 0;
        while (!js.tryConsume(']')) {
            if (++count > cap) {
                throw new IOException(field + " exceeds max entries (" + cap + ")");
            }
            if (js.peekNonWs() != '"') {
                throw new IOException(field + " entries must be strings");
            }
            String token = sanitizeAppToken(js.readString());
            if (token.isEmpty()) {
                throw new IOException("Invalid app identifier in " + field);
            }
            dst.add(token);
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
    }

    private static void parseAppEnvDefaults(JsonStream js, Map<String, Map<String, String>> dst) throws IOException {
        js.expect('{');
        int appCount = 0;
        while (!js.tryConsume('}')) {
            if (++appCount > MAX_ENV_DEFAULT_APPS) {
                throw new IOException("appEnvDefaults exceeds max apps (" + MAX_ENV_DEFAULT_APPS + ")");
            }
            String appKey = sanitizeAppToken(js.readString());
            if (appKey.isEmpty()) {
                throw new IOException("Invalid app key in appEnvDefaults");
            }
            js.expect(':');
            js.expect('{');
            LinkedHashMap<String, String> vars = new LinkedHashMap<>();
            int varCount = 0;
            while (!js.tryConsume('}')) {
                if (++varCount > MAX_ENV_VARS_PER_APP) {
                    throw new IOException("appEnvDefaults." + appKey + " exceeds max vars (" + MAX_ENV_VARS_PER_APP + ")");
                }
                String envKey = js.readString();
                js.expect(':');
                if (!GuestConfigLogic.isValidEnvKey(envKey)) {
                    throw new IOException("Invalid env key in appEnvDefaults: " + envKey);
                }
                if (GuestConfigLogic.isDangerousEnvKey(envKey)) {
                    throw new IOException("Forbidden dangerous env key in appEnvDefaults: " + envKey);
                }
                if (js.peekNonWs() != '"') {
                    throw new IOException("Env value must be string for " + appKey + "." + envKey);
                }
                String envVal = js.readString();
                if (envVal.length() > MAX_ENV_VAL_LEN
                        || envVal.indexOf('\0') >= 0 || envVal.indexOf('\n') >= 0 || envVal.indexOf('\r') >= 0) {
                    throw new IOException("Invalid env value for " + appKey + "." + envKey);
                }
                vars.put(envKey, envVal);
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }
            if (!vars.isEmpty()) dst.put(appKey, vars);
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
    }

    static String sanitizeAppToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.isEmpty() || s.length() > MAX_APP_NAME_LEN) return "";
        if (".".equals(s) || "..".equals(s)) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-' || c == ':' || c == '+';
            if (!ok) return "";
        }
        return s;
    }
}
