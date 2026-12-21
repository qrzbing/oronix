package today.honkai.oronix;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Standalone host unit test for TemplateLogic (no Android/JUnit dependencies). */
public final class TemplateLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        /* 1. Built-in templates verification */
        List<TemplateLogic.TemplateSpec> builtins = TemplateLogic.builtinTemplates();
        check(builtins.size() == 2, "exactly 2 built-in templates");
        TemplateLogic.TemplateSpec min = builtins.get(0);
        TemplateLogic.TemplateSpec kde = builtins.get(1);
        check(TemplateLogic.BUILTIN_ID_MINIMAL.equals(min.id) && min.builtin && min.packages.isEmpty()
            && !min.hasAnythingToApply(), "minimal builtin template");
        check(TemplateLogic.BUILTIN_ID_KDE_DESKTOP.equals(kde.id) && kde.builtin && kde.packages.size() == 5,
            "KDE builtin template has 5 packages");
        List<String> expectedKde = Arrays.asList(
            "kdePackages.dolphin", "kdePackages.kde-cli-tools", "shared-mime-info",
            "kdePackages.kio-extras", "kdePackages.breeze-icons");
        for (int i = 0; i < expectedKde.size(); i++) {
            check(expectedKde.get(i).equals(kde.packages.get(i).attr)
                && NixStoreLogic.DEFAULT_SOURCE_ID.equals(kde.packages.get(i).sourceId),
                "KDE pkg " + i + " matches " + expectedKde.get(i));
        }
        check(TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_MINIMAL)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_KDE_DESKTOP)
            && !TemplateLogic.isBuiltinId("custom"), "isBuiltinId");

        /* 2. JSON round-trip (Chinese, escapes, nullable fields, unknown field tolerance, security stripping) */
        TemplateLogic.TemplateSpec full = new TemplateLogic.TemplateSpec();
        full.id = "my-dev-env";
        full.name = "开发套件 \"中文\" \\ 测试";
        full.description = "第一行\n第二行\t缩进";
        full.author = "测试者";
        full.updatedAtMs = 1797000000000L;
        full.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "legacyPackages.aarch64-linux.ripgrep", false, false, null));
        full.packages.add(new TemplateLogic.TemplatePkg("my-nur", "packages.x86_64-linux.code-tool", true, true,
            Arrays.asList("aarch64-linux", "x86_64-linux")));
        full.sources.add(new TemplateLogic.TemplateSource("my-nur", "My NUR", "github:alice/nur", "", "nur.", "my-cache"));
        full.extraCaches.add(new TemplateLogic.TemplateCache("my-cache", "Alice Cache", "https://alice.cachix.org/",
            "alice.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=", 41));
        full.fakeRoot = Boolean.FALSE;
        full.username = "devuser";
        full.lang = "zh_CN.UTF-8";
        full.zink = Boolean.TRUE;
        full.compatGlycin = Boolean.FALSE;
        full.compatSandbox = Boolean.TRUE;
        full.shell = "/bin/bash";
        full.scale120 = 240;
        TemplateLogic.TemplateAppOverride ov = new TemplateLogic.TemplateAppOverride();
        ov.extraArgs = "--scale=2";
        ov.extraEnv = "FOO=bar\nBAZ=1";
        ov.scale120 = 180;
        ov.orientation = DesktopLogic.ORIENT_LANDSCAPE;
        ov.imeMode = DesktopLogic.IME_MODE_OVERLAY;
        ov.disableAutoIme = true;
        ov.backMode = DesktopLogic.BACK_MODE_DOUBLE_CLOSE;
        ov.windowSize = "1280x720@fit";
        ov.recipe = DesktopLogic.RECIPE_KEY_ELECTRON;
        ov.compatGlycin = Boolean.TRUE;
        full.appOverrides.put("code.desktop", ov);
        full.customApps.add(new TemplateLogic.TemplateCustomApp("custom:htop", "HTop", "htop", true, "/home/devuser"));

        String json = TemplateLogic.serializeTemplateJson(full, false);
        check(json.contains("\"schemaVersion\": 1") && !json.contains("remoteEtag"), "exported JSON omits local meta");
        TemplateLogic.TemplateSpec parsed = TemplateLogic.parseTemplateJson(json);
        check("my-dev-env".equals(parsed.id) && full.name.equals(parsed.name)
            && full.description.equals(parsed.description) && "测试者".equals(parsed.author)
            && parsed.updatedAtMs == 1797000000000L, "basic fields round-trip");
        check(parsed.packages.size() == 2
            && "ripgrep".equals(parsed.packages.get(0).attr)
            && "code-tool".equals(parsed.packages.get(1).attr)
            && parsed.packages.get(1).allowUnfree && parsed.packages.get(1).allowLocalBuild
            && parsed.packages.get(1).systems.size() == 2, "packages round-trip and strip system prefix");
        check(parsed.sources.size() == 1 && "github:alice/nur".equals(parsed.sources.get(0).flakeUrl)
            && parsed.extraCaches.size() == 1 && "https://alice.cachix.org".equals(parsed.extraCaches.get(0).url)
            && parsed.extraCaches.get(0).priority == 41, "sources & extraCaches round-trip");
        check(Boolean.FALSE.equals(parsed.fakeRoot) && "devuser".equals(parsed.username)
            && "zh_CN.UTF-8".equals(parsed.lang) && Boolean.TRUE.equals(parsed.zink)
            && Boolean.FALSE.equals(parsed.compatGlycin) && parsed.scale120 == 240, "instance settings round-trip");
        check(parsed.appOverrides.size() == 1 && "--scale=2".equals(parsed.appOverrides.get("code.desktop").extraArgs)
            && parsed.appOverrides.get("code.desktop").disableAutoIme
            && "1280x720@fit".equals(parsed.appOverrides.get("code.desktop").windowSize)
            && parsed.customApps.size() == 1 && parsed.customApps.get(0).terminal, "appOverrides & customApps round-trip");

        /* windowSize-only AppOverride is non-empty, copies cleanly, and normalizes on JSON parse */
        TemplateLogic.TemplateAppOverride wsOnly = new TemplateLogic.TemplateAppOverride();
        check(wsOnly.isEmpty(), "fresh override is empty");
        wsOnly.windowSize = "800\u00d7600";
        check(!wsOnly.isEmpty() && "800x600".equals(wsOnly.copy().windowSize), "windowSize-only override non-empty and normalizes on copy");
        TemplateLogic.TemplateSpec wsParsed = TemplateLogic.parseTemplateJson(
            "{\"schemaVersion\":1,\"name\":\"WS\",\"packages\":[],\"appOverrides\":{"
            + "\"a.desktop\":{\"windowSize\":\"800\u00d7600@FIT\"},"
            + "\"b.desktop\":{\"windowSize\":\"invalid\"}}}");
        check(wsParsed.appOverrides.size() == 1
            && "800x600@fit".equals(wsParsed.appOverrides.get("a.desktop").windowSize)
            && !wsParsed.appOverrides.containsKey("b.desktop"),
            "windowSize normalized on parse and invalid-only override dropped");

        /* Unknown/disallowed fields ignored; local path sources rejected; unsupported schemaVersion rejected */
        String hostile = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"name\": \"Hostile\",\n"
            + "  \"builtin\": true,\n"
            + "  \"postInstallScript\": \"rm -rf /\",\n"
            + "  \"flakeNix\": \"{ evil = 1; }\",\n"
            + "  \"packages\": [\"foot\", {\"attr\": \"git\"}],\n"
            + "  \"sources\": [{\"id\": \"local\", \"flakeUrl\": \"path:/etc/passwd\"}],\n"
            + "  \"extraCaches\": [{\"url\": \"file:///etc/shadow\", \"publicKey\": \"bad\"}]\n"
            + "}";
        TemplateLogic.TemplateSpec safeParsed = TemplateLogic.parseTemplateJson(hostile);
        check(!safeParsed.builtin && safeParsed.packages.size() == 2 && "foot".equals(safeParsed.packages.get(0).attr)
            && safeParsed.sources.isEmpty() && safeParsed.extraCaches.isEmpty(),
            "ignores hostile fields, rejects path: source and invalid cache, supports string package shorthand");

        boolean rejected = false;
        try { TemplateLogic.parseTemplateJson("{\"schemaVersion\": 2, \"name\": \"Future\"}"); }
        catch (IOException e) { rejected = true; }
        check(rejected, "rejects unsupported schemaVersion 2");
        rejected = false;
        try { TemplateLogic.parseTemplateJson("{\"name\": \"NoVersion\"}"); }
        catch (IOException e) { rejected = true; }
        check(rejected, "rejects missing schemaVersion");

        /* 3. Remote URL normalization */
        TemplateLogic.ResolvedRemote ghDefault = TemplateLogic.resolveRemoteUrl(
            "https://github.com/alice/oronix-templates", "https://ghproxy.test/");
        check(ghDefault != null && TemplateLogic.REMOTE_KIND_ARCHIVE.equals(ghDefault.kind)
            && "https://ghproxy.test/https://github.com/alice/oronix-templates/archive/HEAD.tar.gz".equals(ghDefault.fetchUrl),
            "GitHub default repo + mirror");

        TemplateLogic.ResolvedRemote ghBranch = TemplateLogic.resolveRemoteUrl(
            "https://github.com/alice/oronix-templates/tree/dev/v2", "https://ghproxy.test");
        check(ghBranch != null && TemplateLogic.REMOTE_KIND_ARCHIVE.equals(ghBranch.kind)
            && "https://ghproxy.test/https://github.com/alice/oronix-templates/archive/dev/v2.tar.gz".equals(ghBranch.fetchUrl),
            "GitHub branch URL + mirror");

        TemplateLogic.ResolvedRemote ghBlob = TemplateLogic.resolveRemoteUrl(
            "https://github.com/alice/repo/blob/main/oronix-template.json", "https://ghproxy.test");
        check(ghBlob != null && TemplateLogic.REMOTE_KIND_JSON.equals(ghBlob.kind)
            && "https://ghproxy.test/https://raw.githubusercontent.com/alice/repo/main/oronix-template.json".equals(ghBlob.fetchUrl),
            "GitHub blob JSON -> raw + mirror");

        TemplateLogic.ResolvedRemote glRepo = TemplateLogic.resolveRemoteUrl(
            "https://gitlab.com/team/sub/my-tpls/-/tree/release", "https://ghproxy.test");
        check(glRepo != null && TemplateLogic.REMOTE_KIND_ARCHIVE.equals(glRepo.kind)
            && "https://gitlab.com/team/sub/my-tpls/-/archive/release/my-tpls-release.tar.gz".equals(glRepo.fetchUrl),
            "GitLab subgroup branch URL (no github mirror applied)");

        TemplateLogic.ResolvedRemote glDef = TemplateLogic.resolveRemoteUrl(
            "https://gitlab.com/alice/my-tpls", "");
        check(glDef != null && TemplateLogic.REMOTE_KIND_ARCHIVE.equals(glDef.kind)
            && "https://gitlab.com/alice/my-tpls/-/archive/HEAD/my-tpls-HEAD.tar.gz".equals(glDef.fetchUrl),
            "GitLab default branch URL");

        TemplateLogic.ResolvedRemote gitea = TemplateLogic.resolveRemoteUrl(
            "https://codeberg.org/alice/tpl/src/branch/main", "");
        check(gitea != null && TemplateLogic.REMOTE_KIND_ARCHIVE.equals(gitea.kind)
            && "https://codeberg.org/alice/tpl/archive/main.tar.gz".equals(gitea.fetchUrl),
            "Gitea/Codeberg branch URL");

        TemplateLogic.ResolvedRemote rawJson = TemplateLogic.resolveRemoteUrl(
            "https://example.com/desktop.json", "");
        check(rawJson != null && TemplateLogic.REMOTE_KIND_JSON.equals(rawJson.kind)
            && "https://example.com/desktop.json".equals(rawJson.fetchUrl), "direct JSON URL");

        check(TemplateLogic.resolveRemoteUrl("file:///etc/passwd", "") == null, "rejects file://");
        check(TemplateLogic.resolveRemoteUrl("ftp://example.com/a.json", "") == null, "rejects ftp://");
        check(TemplateLogic.resolveRemoteUrl("javascript:alert(1)", "") == null, "rejects javascript:");
        check(TemplateLogic.resolveRemoteUrl("https://example.com/../etc/passwd.json", "") == null, "rejects URL traversal");

        /* 4. Safe archive entry path validation */
        check(TemplateLogic.isSafeArchiveTemplateEntry("repo-main/oronix-template.json", TemplateLogic.ENTRY_REGULAR, 512),
            "accepts repo-main/oronix-template.json");
        check(TemplateLogic.isSafeArchiveTemplateEntry("oronix-template.json", TemplateLogic.ENTRY_REGULAR, 100),
            "accepts root oronix-template.json");
        check(TemplateLogic.isSafeArchiveTemplateEntry("repo-main/kde.oronix-template.json", TemplateLogic.ENTRY_REGULAR, 100),
            "accepts *.oronix-template.json");
        check(TemplateLogic.isSafeArchiveTemplateEntry("repo-main/templates/dev.json", TemplateLogic.ENTRY_REGULAR, 100),
            "accepts repo-main/templates/dev.json");
        check(TemplateLogic.isSafeArchiveTemplateEntry("templates/dev.json", TemplateLogic.ENTRY_REGULAR, 100),
            "accepts templates/dev.json");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/oronix-template.json", TemplateLogic.ENTRY_SYMLINK, 100),
            "rejects symlink");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/oronix-template.json", TemplateLogic.ENTRY_HARDLINK, 100),
            "rejects hardlink");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/templates", TemplateLogic.ENTRY_DIR, 0),
            "rejects dir");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/../oronix-template.json", TemplateLogic.ENTRY_REGULAR, 100),
            "rejects .. traversal");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("/etc/oronix-template.json", TemplateLogic.ENTRY_REGULAR, 100),
            "rejects absolute path");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/.git/oronix-template.json", TemplateLogic.ENTRY_REGULAR, 100),
            "rejects hidden dir");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/package.json", TemplateLogic.ENTRY_REGULAR, 100),
            "ignores unrelated package.json");
        check(!TemplateLogic.isSafeArchiveTemplateEntry("repo-main/oronix-template.json", TemplateLogic.ENTRY_REGULAR,
            TemplateLogic.MAX_TEMPLATE_JSON_BYTES + 1L), "rejects oversized file");

        /* 5. In-memory .tar.gz and .zip archive reader tests */
        byte[] sampleTplBytes = "{\"schemaVersion\":1,\"name\":\"From Archive\",\"packages\":[\"ripgrep\"]}"
            .getBytes(StandardCharsets.UTF_8);
        byte[] tarGz = buildTestTarGz(
            new TarTestEntry("repo-main/oronix-template.json", (byte) '2', new byte[0]), /* symlink: must be ignored! */
            new TarTestEntry("../escape/oronix-template.json", (byte) '0', sampleTplBytes), /* traversal: must be ignored! */
            new TarTestEntry("repo-main/templates/dev.json", (byte) '0', sampleTplBytes),
            new TarTestEntry("repo-main/README.md", (byte) '0', "hello".getBytes(StandardCharsets.UTF_8)));
        List<TemplateLogic.TemplateSpec> fromTar = TemplateLogic.readTemplatesFromTarGz(
            new ByteArrayInputStream(tarGz), "https://github.com/a/b", "\"etag1\"", "Mon", 12345L);
        check(fromTar.size() == 1 && "From Archive".equals(fromTar.get(0).name)
            && "repo-main/templates/dev.json".equals(fromTar.get(0).remoteEntryPath)
            && "\"etag1\"".equals(fromTar.get(0).remoteEtag),
            "tar.gz reader extracts only safe regular template JSON");

        byte[] zipBytes = buildTestZip(
            new String[]{ "repo-main/oronix-template.json", "repo-main/package.json", "../bad.oronix-template.json" },
            new byte[][]{ sampleTplBytes, "{\"name\":\"npm\"}".getBytes(StandardCharsets.UTF_8), sampleTplBytes });
        List<TemplateLogic.TemplateSpec> fromZip = TemplateLogic.readTemplatesFromZip(
            new ByteArrayInputStream(zipBytes), "https://example.com/a.zip", "", "", 54321L);
        check(fromZip.size() == 1 && "repo-main/oronix-template.json".equals(fromZip.get(0).remoteEntryPath),
            "zip reader extracts only safe regular template JSON");

        /* 6. Export sanitization & skipping local store paths */
        TemplateLogic.ExportInput exIn = new TemplateLogic.ExportInput();
        exIn.templateName = "我的工作站";
        exIn.fakeRoot = false;
        exIn.username = "alice";
        exIn.lang = "zh_CN.UTF-8";
        exIn.scale120 = 240;
        exIn.nowMs = 9999L;
        NixStoreLogic.SourceSpec customSrc = new NixStoreLogic.SourceSpec(
            "custom-nur", "Custom NUR", NixStoreLogic.SOURCE_TYPE_FLAKE,
            "github:alice/nur", "", "", "alice-cache", false);
        NixStoreLogic.SourceSpec localSrc = new NixStoreLogic.SourceSpec(
            "local-flake", "Local", NixStoreLogic.SOURCE_TYPE_FLAKE,
            "path:/root/my-flake", "", "", "", false);
        exIn.allSources = Arrays.asList(NixStoreLogic.SourceSpec.nixosUnstable(), customSrc, localSrc);
        exIn.allCaches = Collections.singletonList(new MirrorLogic.ExtraCacheSpec(
            "alice-cache", "Alice", "https://alice.cachix.org",
            "alice.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=", 0, true, false));
        exIn.installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg("nixos-unstable", "foot", NixStoreLogic.DEFAULT_REV,
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-foot-1.0", Collections.emptyList(), "foot"),
            new NixStoreLogic.InstalledPkg("custom-nur", "mytool", "1234",
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-mytool-1.0", Collections.emptyList(), "mytool",
                "1.0", "", "", true, Collections.emptyList(), "mytool", "github:alice/nur"),
            new NixStoreLogic.InstalledPkg("local-flake", "locpkg", "lm1",
                "/nix/store/cccccccccccccccccccccccccccccccc-locpkg-1.0", Collections.emptyList(), "locpkg"),
            /* Terminal-installed standard nixpkgs package */
            new NixStoreLogic.InstalledPkg("", "kdePackages.dolphin", "",
                "/nix/store/dddddddddddddddddddddddddddddddd-dolphin-25.0", Collections.emptyList(), "dolphin",
                "", "", "", false, Collections.emptyList(), "kdePackages.dolphin", "flake:nixpkgs"),
            /* Terminal-installed raw /nix/store path (no attrPath) */
            new NixStoreLogic.InstalledPkg("", "local-bin", "",
                "/nix/store/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee-local-bin-1.0", Collections.emptyList(), "local-bin",
                "", "", "", false, Collections.emptyList(), "", ""));

        TemplateLogic.ExportReport rep = TemplateLogic.exportFromInstance(exIn);
        check(rep.exportedPkgCount == 3 && rep.template.packages.size() == 3,
            "exports 3 declarative pkgs (managed + custom + terminal nixpkgs), got " + rep.exportedPkgCount);
        check(rep.skippedItems.size() == 2, "skips local-flake and raw store path pkg, got " + rep.skippedItems);
        check(rep.template.sources.size() == 1 && "custom-nur".equals(rep.template.sources.get(0).id)
            && rep.template.extraCaches.size() == 1 && "https://alice.cachix.org".equals(rep.template.extraCaches.get(0).url),
            "exports referenced custom source & non-builtin cache");

        /* 7. Duplicate, system filter, incremental missing selection */
        TemplateLogic.TemplateSpec dup = TemplateLogic.duplicateTemplate(kde, "kde-custom", "我的 KDE", 7777L);
        check(!dup.builtin && "kde-custom".equals(dup.id) && dup.packages.size() == 5 && dup.remoteUrl.isEmpty(),
            "duplicateTemplate clears builtin/remote metadata");

        List<TemplateLogic.TemplatePkg> mixedSys = Arrays.asList(
            new TemplateLogic.TemplatePkg("nixos-unstable", "foot", false, false, null),
            new TemplateLogic.TemplatePkg("nixos-unstable", "x86-only", false, false, Collections.singletonList("x86_64-linux")),
            new TemplateLogic.TemplatePkg("nixos-unstable", "arm-only", false, false, Collections.singletonList("aarch64-linux")));
        TemplateLogic.SystemFilterResult sf = TemplateLogic.filterPackagesForSystem(mixedSys, "aarch64-linux");
        check(sf.supported.size() == 2 && sf.skippedUnsupported.size() == 1
            && "x86-only".equals(sf.skippedUnsupported.get(0).attr), "filterPackagesForSystem");

        Set<String> installedSet = new HashSet<>(Collections.singletonList("foot"));
        TemplateLogic.MissingFilterResult mf = TemplateLogic.selectMissingPackages(sf.supported, installedSet);
        check(mf.missing.size() == 1 && "arm-only".equals(mf.missing.get(0).attr)
            && mf.alreadyInstalled.size() == 1 && "foot".equals(mf.alreadyInstalled.get(0).attr),
            "selectMissingPackages returns only missing packages");

        /* 8. PAX header with multi-byte UTF-8 filename & ZIP cap early break */
        String paxPathVal = "repo-main/templates/中文模板.json";
        String paxKv = "path=" + paxPathVal + "\n";
        int paxBytes = paxKv.getBytes(StandardCharsets.UTF_8).length;
        int totalLen = paxBytes + 2; /* guess 2 digits + space */
        while (totalLen != Integer.toString(totalLen).length() + 1 + paxBytes) {
            totalLen = Integer.toString(totalLen).length() + 1 + paxBytes;
        }
        byte[] paxPayload = (totalLen + " " + paxKv).getBytes(StandardCharsets.UTF_8);
        byte[] sampleTplJson = TemplateLogic.serializeTemplateJson(
            TemplateLogic.duplicateTemplate(kde, "cn-tpl", "中文模板", 1000L), false).getBytes(StandardCharsets.UTF_8);
        byte[] paxTar = buildTestTarGz(
            new TarTestEntry("PaxHeader", (byte) 'x', paxPayload),
            new TarTestEntry("repo-main/templates/placeholder.json", (byte) '0', sampleTplJson));
        List<TemplateLogic.TemplateSpec> paxRes = TemplateLogic.readTemplatesFromTarGz(
            new ByteArrayInputStream(paxTar), "https://github.com/a/b", "", "", 2000L);
        check(paxRes.size() == 1 && "中文模板".equals(paxRes.get(0).name)
            && paxRes.get(0).remoteEntryPath.endsWith("中文模板.json"),
            "PAX multi-byte UTF-8 path parsed by byte length");

        ByteArrayOutputStream zipMany = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipMany)) {
            for (int i = 0; i < TemplateLogic.MAX_ARCHIVE_TEMPLATES + 5; i++) {
                zos.putNextEntry(new ZipEntry("repo-main/templates/t" + i + ".json"));
                byte[] b = TemplateLogic.serializeTemplateJson(
                    TemplateLogic.duplicateTemplate(kde, "t-" + i, "T" + i, 1000L), false)
                    .getBytes(StandardCharsets.UTF_8);
                zos.write(b);
                zos.closeEntry();
            }
        }
        List<TemplateLogic.TemplateSpec> zipCapRes = TemplateLogic.readTemplatesFromZip(
            new ByteArrayInputStream(zipMany.toByteArray()), "https://example.com/many.zip", "", "", 3000L);
        check(zipCapRes.size() == TemplateLogic.MAX_ARCHIVE_TEMPLATES,
            "ZIP stops immediately at MAX_ARCHIVE_TEMPLATES (" + zipCapRes.size() + ")");

        System.out.println("TemplateLogicTest: ALL PASSED");
    }

    private static final class TarTestEntry {
        final String name;
        final byte type;
        final byte[] data;
        TarTestEntry(String name, byte type, byte[] data) {
            this.name = name; this.type = type; this.data = data;
        }
    }

    private static byte[] buildTestTarGz(TarTestEntry... entries) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(raw)) {
            for (TarTestEntry e : entries) {
                byte[] hdr = new byte[512];
                byte[] nameBytes = e.name.getBytes(StandardCharsets.UTF_8);
                System.arraycopy(nameBytes, 0, hdr, 0, Math.min(nameBytes.length, 100));
                byte[] sizeOct = String.format("%011o", e.data.length).getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(sizeOct, 0, hdr, 124, sizeOct.length);
                hdr[156] = e.type;
                gz.write(hdr);
                if (e.data.length > 0) {
                    gz.write(e.data);
                    int pad = (512 - (e.data.length % 512)) % 512;
                    if (pad > 0) gz.write(new byte[pad]);
                }
            }
            gz.write(new byte[1024]);
        }
        return raw.toByteArray();
    }

    private static byte[] buildTestZip(String[] names, byte[][] contents) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(raw)) {
            for (int i = 0; i < names.length; i++) {
                zos.putNextEntry(new ZipEntry(names[i]));
                zos.write(contents[i]);
                zos.closeEntry();
            }
        }
        return raw.toByteArray();
    }
}
