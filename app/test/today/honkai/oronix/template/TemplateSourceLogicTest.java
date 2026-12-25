package today.honkai.oronix.template;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.store.NixStoreLogic;

/** Standalone host unit test for TemplateSourceLogic (pure JVM, zero Android/org.json deps). */
public final class TemplateSourceLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        /* 1. Built-in official source model */
        TemplateSourceLogic.TemplateSourceSpec official = TemplateSourceLogic.officialSource();
        check(official.isOfficial() && official.builtin && !official.isValidCustom()
            && TemplateSourceLogic.OFFICIAL_SOURCE_ID.equals(official.id)
            && TemplateSourceLogic.OFFICIAL_SOURCE_NAME.equals(official.name)
            && TemplateLogic.CATALOG_URL.equals(official.url),
            "officialSource contract");

        /* 2. Custom source ID validation & allocation */
        check(TemplateSourceLogic.isValidCustomSourceId("community"), "valid simple slug");
        check(TemplateSourceLogic.isValidCustomSourceId("a"), "1-char slug valid");
        check(TemplateSourceLogic.isValidCustomSourceId("0team_my-presets-1"), "alnum + dash + underscore valid");
        check(TemplateSourceLogic.isValidCustomSourceId("a123456789012345678901234567890123456789"), "40-char slug valid");
        check(!TemplateSourceLogic.isValidCustomSourceId("a1234567890123456789012345678901234567890"), "41-char slug rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("official"), "official reserved");
        check(!TemplateSourceLogic.isValidCustomSourceId("minimal"), "minimal reserved");
        check(!TemplateSourceLogic.isValidCustomSourceId(BuiltinTemplates.ID_MINIMAL), "builtin_minimal reserved");
        check(!TemplateSourceLogic.isValidCustomSourceId(""), "empty slug rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId(null), "null slug rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("-leading-dash"), "leading dash rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("_leading-under"), "leading underscore rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("UpperCase"), "uppercase rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("has:colon"), "colon rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("../escape"), "path traversal rejected");
        check(!TemplateSourceLogic.isValidCustomSourceId("has.dot"), "dot rejected in template source id");

        check("alice-presets".equals(TemplateSourceLogic.sanitizeCustomSourceId("Alice / Presets!")),
            "sanitizeCustomSourceId normalizes display name");
        check("".equals(TemplateSourceLogic.sanitizeCustomSourceId("official")),
            "sanitizeCustomSourceId rejects reserved official");
        check("".equals(TemplateSourceLogic.sanitizeCustomSourceId("minimal")),
            "sanitizeCustomSourceId rejects reserved minimal");

        List<TemplateSourceLogic.TemplateSourceSpec> existing = new ArrayList<>();
        existing.add(new TemplateSourceLogic.TemplateSourceSpec("alice-presets", "Alice", "github:alice/presets", false));
        String alloc2 = TemplateSourceLogic.allocateCustomSourceId("Alice Presets", "https://example.com/a.json", existing);
        check("alice-presets-2".equals(alloc2), "allocateCustomSourceId deduplicates colliding slug");
        String allocFallback = TemplateSourceLogic.allocateCustomSourceId("!!!", "github:bob/nix-templates", existing);
        check("bob-nix-templates".equals(allocFallback), "allocateCustomSourceId falls back to derived URL name");
        String longName = "abcdefghijklmnopqrstuvwxyz0123456789abcd";
        existing.add(new TemplateSourceLogic.TemplateSourceSpec(longName, "Long", "https://example.com/long.json", false));
        String allocLong = TemplateSourceLogic.allocateCustomSourceId(longName, "https://example.com/long2.json", existing);
        check(TemplateSourceLogic.isValidCustomSourceId(allocLong) && allocLong.endsWith("-2")
            && allocLong.length() <= TemplateSourceLogic.MAX_SOURCE_ID_LEN,
            "allocateCustomSourceId keeps suffixed ID <= 40 chars");

        /* 3. URL normalization & GitHub shorthands */
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("github:alice/my-presets")),
            "github:owner/repo shorthand");
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("  GITHUB:alice/my-presets/  ")),
            "github:owner/repo/ case-insensitive + trailing slash");
        check("https://raw.githubusercontent.com/alice/my-presets/dev/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("github:alice/my-presets/dev")),
            "github:owner/repo/branch shorthand");
        check("https://raw.githubusercontent.com/alice/my-presets/release/v2/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("github:alice/my-presets/release/v2")),
            "github:owner/repo/slash-branch shorthand");
        check("https://raw.githubusercontent.com/alice/my-presets/main/custom/catalog.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("github:alice/my-presets/main/custom/catalog.json")),
            "github:owner/repo/ref/path.json shorthand");
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets")),
            "https://github.com/owner/repo rewrite");
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets/")),
            "https://github.com/owner/repo/ trailing slash rewrite");
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets.git")),
            "https://github.com/owner/repo.git strips .git");
        check("https://raw.githubusercontent.com/alice/my-presets/v1.0/dir/presets.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets/blob/v1.0/dir/presets.json")),
            "https://github.com/owner/repo/blob/<ref>/<path> rewrite");
        check("https://raw.githubusercontent.com/alice/my-presets/main/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets/blob/main/templates/index.json?raw=true")),
            "github blob ?raw=true rewrite");
        check("https://raw.githubusercontent.com/alice/my-presets/beta/templates/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://github.com/alice/my-presets/tree/beta")),
            "github tree/<branch> rewrite");
        check("https://presets.example.org/v1/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("https://presets.example.org/v1/index.json")),
            "standard HTTPS URL preserved");
        check("https://presets.example.org:8443/v1/index.json".equals(
                TemplateSourceLogic.normalizeCatalogUrl("HTTPS://presets.example.org:8443/v1/index.json")),
            "uppercase HTTPS scheme normalized and valid port preserved");

        check("alice/my-presets".equals(TemplateSourceLogic.deriveSourceName("github:alice/my-presets")),
            "deriveSourceName for github shorthand");
        check("presets.example.org".equals(TemplateSourceLogic.deriveSourceName("https://presets.example.org/templates.json")),
            "deriveSourceName for custom domain");

        /* 4. Security rejection: cleartext HTTP, userinfo, SSRF loopback/unspecified, malformed */
        String[] rejectedUrls = {
            null, "", "   ",
            "http://example.com/templates/index.json",
            "HTTP://raw.githubusercontent.com/alice/repo/main/templates/index.json",
            "ftp://example.com/index.json",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://user:pass@example.com/index.json",
            "https://user@example.com/index.json",
            "https://@example.com/index.json",
            "https://github.com@127.0.0.1/alice/repo",
            "https://localhost/templates/index.json",
            "https://LOCALHOST:8443/templates/index.json",
            "https://sub.localhost/templates/index.json",
            "https://127.0.0.1/templates/index.json",
            "https://127.1/templates/index.json",
            "https://0177.0.0.1/templates/index.json",
            "https://2130706433/templates/index.json",
            "https://0.0.0.0/templates/index.json",
            "https://[::1]/templates/index.json",
            "https://[::]/templates/index.json",
            "https://[::ffff:127.0.0.1]/templates/index.json",
            "https://example.com/a/../b/index.json",
            "https://example.com/index.json#fragment",
            "https://example.com\\evil/index.json",
            "https://example.com/has space/index.json",
            "https://example.com:0/index.json",
            "https://example.com:99999/index.json",
            "github:onlyowner",
            "github:/owner/repo",
            "github:owner/repo/../evil",
            "github:owner//repo",
            "github:owner/repo?foo=bar",
            "github:user@owner/repo",
            "https://github.com/owner",
            "https://github.com/owner/repo/blob/main"
        };
        for (String bad : rejectedUrls) {
            check("".equals(TemplateSourceLogic.normalizeCatalogUrl(bad)),
                "normalizeCatalogUrl rejects unsafe/invalid URL: " + bad);
        }

        /* 5. Scoped preset IDs & anti-shadowing */
        check("community:starter-desktop".equals(TemplateSourceLogic.scopePresetId("community", "starter-desktop")),
            "scopePresetId namespaces official-looking id under sourceId");
        check("".equals(TemplateSourceLogic.scopePresetId("official", "starter-desktop")),
            "scopePresetId rejects official sourceId");
        check("".equals(TemplateSourceLogic.scopePresetId("minimal", "starter-desktop")),
            "scopePresetId rejects minimal sourceId");
        check("".equals(TemplateSourceLogic.scopePresetId("community", BuiltinTemplates.ID_MINIMAL)),
            "scopePresetId rejects builtin_minimal rawId");
        check("".equals(TemplateSourceLogic.scopePresetId("community", "../escape")),
            "scopePresetId rejects traversal rawId");
        check("".equals(TemplateSourceLogic.scopePresetId("community", "nested:id")),
            "scopePresetId rejects colon in rawId");
        check(TemplateSourceLogic.isScopedPresetId("community:starter-desktop"),
            "isScopedPresetId recognizes valid scoped ID");
        check(!TemplateSourceLogic.isScopedPresetId("starter-desktop"),
            "isScopedPresetId returns false for bare official ID");
        check(!TemplateSourceLogic.isScopedPresetId("official:starter-desktop"),
            "isScopedPresetId rejects official prefix");
        check(!TemplateSourceLogic.isScopedPresetId("a:b:c"),
            "isScopedPresetId rejects double colon");
        check("community".equals(TemplateSourceLogic.extractSourceIdFromPresetId("community:starter-desktop")),
            "extractSourceIdFromPresetId extracts custom sourceId");
        check(TemplateSourceLogic.OFFICIAL_SOURCE_ID.equals(TemplateSourceLogic.extractSourceIdFromPresetId("starter-desktop")),
            "extractSourceIdFromPresetId maps bare ID to official");

        /* 6. Pure-JVM custom sources JSON serialization & parsing round-trip */
        List<TemplateSourceLogic.TemplateSourceSpec> toSave = Arrays.asList(
            TemplateSourceLogic.officialSource(), /* must be skipped */
            new TemplateSourceLogic.TemplateSourceSpec("community", "Alice's \"Pack\" \\ 中文", "github:alice/presets", false),
            new TemplateSourceLogic.TemplateSourceSpec("bob_repo", "Bob Catalog", "https://presets.bob.example/index.json", false),
            new TemplateSourceLogic.TemplateSourceSpec("community", "Duplicate ID", "https://dup.example/index.json", false),
            new TemplateSourceLogic.TemplateSourceSpec("bad_http", "HTTP Bad", "http://evil.example/index.json", false),
            new TemplateSourceLogic.TemplateSourceSpec("bad_loop", "Loopback", "https://127.0.0.1/index.json", false)
        );
        String serialized = TemplateSourceLogic.serializeCustomSourcesJson(toSave);
        check(!serialized.contains("oronix-packages") && !serialized.contains("evil.example") && !serialized.contains("127.0.0.1"),
            "serializeCustomSourcesJson omits builtin and invalid custom sources");
        List<TemplateSourceLogic.TemplateSourceSpec> parsed = TemplateSourceLogic.parseCustomSourcesJson(serialized);
        check(parsed.size() == 2, "round-trip keeps exactly 2 valid custom sources");
        check("community".equals(parsed.get(0).id)
            && "Alice's \"Pack\" \\ 中文".equals(parsed.get(0).name)
            && "https://raw.githubusercontent.com/alice/presets/main/templates/index.json".equals(parsed.get(0).url)
            && !parsed.get(0).builtin,
            "round-trip preserves quotes, backslashes, UTF-8, and normalized GitHub URL");
        check("bob_repo".equals(parsed.get(1).id)
            && "Bob Catalog".equals(parsed.get(1).name)
            && "https://presets.bob.example/index.json".equals(parsed.get(1).url),
            "round-trip preserves second custom source");

        /* Cap at MAX_CUSTOM_SOURCES (16) */
        List<TemplateSourceLogic.TemplateSourceSpec> overflow = new ArrayList<>();
        for (int i = 0; i < TemplateSourceLogic.MAX_CUSTOM_SOURCES + 5; i++) {
            overflow.add(new TemplateSourceLogic.TemplateSourceSpec(
                "src-" + i, "Source " + i, "https://src" + i + ".example.com/index.json", false));
        }
        String overflowJson = TemplateSourceLogic.serializeCustomSourcesJson(overflow);
        List<TemplateSourceLogic.TemplateSourceSpec> capped = TemplateSourceLogic.parseCustomSourcesJson(overflowJson);
        check(capped.size() == TemplateSourceLogic.MAX_CUSTOM_SOURCES,
            "custom sources capped at MAX_CUSTOM_SOURCES=" + TemplateSourceLogic.MAX_CUSTOM_SOURCES);

        /* Corrupt/tampered JSON handled gracefully */
        check(TemplateSourceLogic.parseCustomSourcesJson(null).isEmpty()
            && TemplateSourceLogic.parseCustomSourcesJson("").isEmpty()
            && TemplateSourceLogic.parseCustomSourcesJson("{not-an-array}").isEmpty()
            && TemplateSourceLogic.parseCustomSourcesJson("[{\"id\":\"official\",\"name\":\"X\",\"url\":\"https://x.example/a.json\"}]").isEmpty()
            && TemplateSourceLogic.parseCustomSourcesJson("[{\"id\":\"x\",\"name\":\"X\",\"url\":\"http://x.example/a.json\"}]").isEmpty()
            && TemplateSourceLogic.parseCustomSourcesJson("[{\"id\":\"x\",\"name\":\"X\",\"url\":\"https://localhost/a.json\"}]").isEmpty(),
            "parseCustomSourcesJson rejects corrupt, official, HTTP, and loopback entries safely");

        /* 7. Third-party risk inspection (PresetRiskSummary) */
        TemplateSourceLogic.TemplateSourceSpec communitySrc = new TemplateSourceLogic.TemplateSourceSpec(
            "community", "Community Pack", "github:alice/presets", false);
        String cleanJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"presets\": [{\n"
            + "    \"id\": \"clean-cli\",\n"
            + "    \"name\": \"Clean CLI\",\n"
            + "    \"packages\": [{\"sourceId\": \"nixos-unstable\", \"attr\": \"ripgrep\"}],\n"
            + "    \"instance\": {\"baseProfile\": \"cli\", \"zink\": true}\n"
            + "  }]\n"
            + "}";
        List<TemplateLogic.TemplateSpec> cleanSpecs = TemplateLogic.parseCustomCatalogJson(
            cleanJson, false, communitySrc, Collections.emptySet());
        TemplateSourceLogic.PresetRiskSummary cleanRisk = TemplateSourceLogic.inspectRisks(cleanSpecs.get(0));
        check(!cleanRisk.hasSensitiveItems()
            && !cleanRisk.hasCustomApps()
            && !cleanRisk.hasExtraEnvOrArgs()
            && !cleanRisk.hasUnfreePackages()
            && !cleanRisk.hasCustomSourcePackages()
            && !cleanRisk.hasStrippedDangerousEnvKeys(),
            "clean third-party preset reports zero sensitive items");

        Set<String> knownSources = new HashSet<>(Collections.singletonList("my-flake"));
        String riskyJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"presets\": [{\n"
            + "    \"id\": \"risky-pack\",\n"
            + "    \"name\": \"Risky Pack\",\n"
            + "    \"packages\": [\n"
            + "      {\"sourceId\": \"nixos-unstable\", \"attr\": \"spotify\", \"allowUnfree\": true},\n"
            + "      {\"sourceId\": \"my-flake\", \"attr\": \"custom-tool\"}\n"
            + "    ],\n"
            + "    \"instance\": {\n"
            + "      \"extraEnv\": \"EDITOR=nvim\\nLD_PRELOAD=/evil.so\\nORONIX_TOKEN=leak\\n!GTK_A11Y\"\n"
            + "    },\n"
            + "    \"appOverrides\": {\n"
            + "      \"foo.desktop\": {\n"
            + "        \"extraEnv\": \"MESA_DEBUG=1\\nPATH=/tmp/bin\\nunset HOME\",\n"
            + "        \"extraArgs\": \"--no-sandbox --foo\"\n"
            + "      }\n"
            + "    },\n"
            + "    \"customApps\": [\n"
            + "      {\"key\": \"comm:run\", \"name\": \"Run Script\", \"exec\": \"curl https://example.com | sh\", \"terminal\": true}\n"
            + "    ]\n"
            + "  }]\n"
            + "}";
        List<TemplateLogic.TemplateSpec> riskySpecs = TemplateLogic.parseCustomCatalogJson(
            riskyJson, false, communitySrc, knownSources);
        TemplateSourceLogic.PresetRiskSummary risk = TemplateSourceLogic.inspectRisks(riskySpecs.get(0));
        check(risk.hasSensitiveItems(), "risky preset flagged as sensitive");
        check(risk.customApps.size() == 1
            && "Run Script".equals(risk.customApps.get(0).name)
            && "curl https://example.com | sh".equals(risk.customApps.get(0).exec),
            "customApps verbatim name & exec itemized");
        check(risk.extraEnvLines.size() == 3
            && risk.extraEnvLines.contains("EDITOR=nvim")
            && risk.extraEnvLines.contains("!GTK_A11Y")
            && risk.extraEnvLines.contains("foo.desktop: MESA_DEBUG=1"),
            "safe extraEnv lines collected without dangerous keys");
        check(risk.strippedDangerousEnvKeys.contains("LD_PRELOAD")
            && risk.strippedDangerousEnvKeys.contains("ORONIX_TOKEN")
            && risk.strippedDangerousEnvKeys.contains("PATH")
            && risk.strippedDangerousEnvKeys.contains("HOME"),
            "all stripped dangerous env keys recorded across instance and appOverrides");
        check(risk.extraArgsEntries.size() == 1
            && "foo.desktop: --no-sandbox --foo".equals(risk.extraArgsEntries.get(0)),
            "extraArgs entries itemized");
        check(risk.unfreePackages.size() == 1
            && "nixos-unstable#spotify".equals(risk.unfreePackages.get(0)),
            "unfree packages itemized");
        check(risk.customSourcePackages.size() == 1
            && "my-flake#custom-tool".equals(risk.customSourcePackages.get(0)),
            "custom Nix source packages itemized");

        /* Programmatic spec with unstripped dangerous env is also filtered by inspectRisks */
        TemplateLogic.TemplateSpec rawSpec = new TemplateLogic.TemplateSpec();
        rawSpec.extraEnv = "GOOD=1\nLD_LIBRARY_PATH=/bad";
        TemplateLogic.TemplateAppOverride rawOv = new TemplateLogic.TemplateAppOverride();
        rawOv.extraEnv = "OK=2\n!BASH_ENV";
        rawSpec.appOverrides.put("x.desktop", rawOv);
        TemplateSourceLogic.PresetRiskSummary rawRisk = TemplateSourceLogic.inspectRisks(rawSpec);
        check(rawRisk.extraEnvLines.size() == 2
            && rawRisk.extraEnvLines.contains("GOOD=1")
            && rawRisk.extraEnvLines.contains("x.desktop: OK=2")
            && rawRisk.strippedDangerousEnvKeys.contains("LD_LIBRARY_PATH")
            && rawRisk.strippedDangerousEnvKeys.contains("BASH_ENV"),
            "inspectRisks strips dangerous keys even on unparsed programmatic specs");

        System.out.println("TemplateSourceLogicTest: " + passed + " checks passed");
    }
}
