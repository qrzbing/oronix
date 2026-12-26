package today.honkai.oronix.store;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;

/** Standalone host unit test for NixStoreLogic (no Android/JUnit dependencies). */
public final class NixStoreLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static ByteArrayInputStream bytes(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        /* 1. Default rev/narHash/storePath consistency & removal of legacy bundled per-instance flake assets */
        check(!Files.exists(Path.of("app/assets/nix/flake.nix"))
            && !Files.exists(Path.of("app/assets/nix/flake.lock")),
            "legacy app/assets/nix/flake.{nix,lock} removed");
        check("39b5f66b5e5b20ccd09f8bb68dfb44126068fe94".equals(NixStoreLogic.DEFAULT_REV),
            "DEFAULT_REV matches pinned oronix-packages nixpkgs");
        check("sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=".equals(NixStoreLogic.DEFAULT_NAR_HASH),
            "DEFAULT_NAR_HASH matches pinned oronix-packages nixpkgs");
        check(NixCommonLogic.fixedOutputSourceStorePath(NixStoreLogic.DEFAULT_NAR_HASH, "source")
                .equals(NixStoreLogic.DEFAULT_STORE_PATH),
            "DEFAULT_STORE_PATH matches fixedOutputSourceStorePath(DEFAULT_NAR_HASH, source)");

        /* 2. Validation & SourceState flakeRef encoding */
        check(NixStoreLogic.isValidSourceId("nixos-unstable"), "valid sourceId");
        check(!NixStoreLogic.isValidSourceId("../bad"), "rejects traversal sourceId");
        check(!NixStoreLogic.isValidSourceId("Bad"), "rejects uppercase sourceId");
        check(NixStoreLogic.parseGitRevision("  39B5F66B5E5B20CCD09F8BB68DFB44126068FE94\n")
            .equals(NixStoreLogic.DEFAULT_REV), "normalizes git-revision");
        check(NixStoreLogic.parseGitRevision("<html>error</html>").isEmpty(), "rejects html rev");
        check(NixStoreLogic.isValidNarHash(NixStoreLogic.DEFAULT_NAR_HASH), "valid narHash");
        check(NixStoreLogic.isValidNarHash("sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc="), "valid narHash with +");
        check(!NixStoreLogic.isValidNarHash("md5-abc"), "rejects non-sha256");
        check(NixStoreLogic.isValidStorePath(NixStoreLogic.DEFAULT_STORE_PATH), "valid storePath");
        check(!NixStoreLogic.isValidStorePath("/nix/store/abc/sub"), "rejects nested storePath");
        check(NixStoreLogic.isValidAttr("aroccPackages.\"0-unstable-2026-04-02\""), "allows quoted attr segment");
        check(!NixStoreLogic.isValidAttr("foo#bar"), "rejects # in attr");
        check(!NixStoreLogic.isValidAttr("foo bar"), "rejects space in attr");
        check(!NixStoreLogic.isValidAttr("foo\nbar"), "rejects newline in attr");

        NixStoreLogic.SourceState def = NixStoreLogic.SourceState.defaultFor("nixos-unstable");
        check(def.flakeRef(true).equals(
            "path:/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source?narHash=sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A%3D"),
            "default flakeRef prefers local path when present");
        check(def.flakeRef(false).equals(
            "github:NixOS/nixpkgs/39b5f66b5e5b20ccd09f8bb68dfb44126068fe94?narHash=sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A%3D"),
            "default flakeRef falls back to github when absent");
        NixStoreLogic.SourceState unpacked = new NixStoreLogic.SourceState(
            "nixos-unstable", "0bb827230bb827230bb827230bb827230bb82723",
            "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=",
            "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-nixpkgs-0bb82723", 1234L);
        check(unpacked.flakeRef(true).contains("narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D"),
            "encodes + and = in narHash");
        check(unpacked.flakeRef(false).isEmpty(), "non-default missing storePath requires refresh");

        /* 3. Streaming packages.json trimmer */
        String sampleJson = "{\n"
            + "  \"version\": 2,\n"
            + "  \"ignored\": [1, {\"nested\": \"a\\\"b\\\\c\"}, true, null],\n"
            + "  \"packages\": {\n"
            + "    \"foot\": {\"pname\":\"foot\",\"version\":\"1.28.0\",\"meta\":{\"description\":\"Fast\\tWayland\\nterminal \\u2014 \\ud83d\\ude80\",\"unfree\":false,\"broken\":false,\"platforms\":[\"x86_64-linux\",\"aarch64-linux\"]}},\n"
            + "    \"vscode\": {\"pname\":\"vscode\",\"version\":\"1.150.0\",\"meta\":{\"description\":\"Code editor 中文\",\"unfree\":true,\"available\":false,\"unsupported\":true,\"platforms\":[\"aarch64-linux\"]}},\n"
            + "    \"wpsoffice\": {\"pname\":\"wpsoffice\",\"version\":\"11.1\",\"meta\":{\"description\":\"Office\",\"unfree\":true,\"platforms\":[\"x86_64-linux\"]}},\n"
            + "    \"noplat\": {\"pname\":\"noplat\",\"version\":\"1.0\",\"meta\":{\"description\":\"No platforms\"}},\n"
            + "    \"emptyplat\": {\"pname\":\"emptyplat\",\"version\":\"1.0\",\"meta\":{\"platforms\":[]}},\n"
            + "    \"objplat\": {\"pname\":\"objplat\",\"version\":\"1.0\",\"meta\":{\"platforms\":[{\"kernel\":{\"name\":\"linux\"}}]}},\n"
            + "    \"qemu\": {\"pname\":\"qemu\",\"version\":\"9\",\"meta\":{\"platforms\":[{\"cpu\":{\"bits\":64},\"kernel\":{\"execFormat\":{\"name\":\"elf\"},\"families\":{},\"name\":\"linux\"}}]}},\n"
            + "    \"x86obj\": {\"pname\":\"x86obj\",\"version\":\"1\",\"meta\":{\"platforms\":[{\"cpu\":{\"family\":\"x86\"},\"kernel\":{\"name\":\"linux\"}}]}},\n"
            + "    \"armobj\": {\"pname\":\"armobj\",\"version\":\"1\",\"meta\":{\"platforms\":[{\"cpu\":{\"family\":\"arm\"},\"kernel\":{\"name\":\"linux\"}}]}},\n"
            + "    \"bsdobj\": {\"pname\":\"bsdobj\",\"version\":\"1\",\"meta\":{\"platforms\":[{\"cpu\":{\"bits\":64},\"kernel\":{\"families\":{\"bsd\":{\"name\":\"bsd\"}}}}]}},\n"
            + "    \"gnuabi\": {\"pname\":\"gnuabi\",\"version\":\"1\",\"meta\":{\"platforms\":[{\"abi\":{\"name\":\"gnueabihf\"}},{\"abi\":{\"name\":\"gnu\"}}]}},\n"
            + "    \"unknownobj\": {\"pname\":\"unknownobj\",\"version\":\"1\",\"meta\":{\"platforms\":[{\"vendor\":{\"name\":\"unknown\"}}]}},\n"
            + "    \"brokenpkg\": {\"pname\":\"brokenpkg\",\"version\":\"1.0\",\"meta\":{\"broken\":true,\"platforms\":[\"aarch64-linux\"]}},\n"
            + "    \"aroccPackages.\\\"0-dev\\\"\": {\"pname\":\"arocc\",\"version\":\"0\",\"meta\":{\"platforms\":[\"aarch64-linux\"]}}\n"
            + "  }\n"
            + "}\n";
        ByteArrayOutputStream tsvOut = new ByteArrayOutputStream();
        int[] lastProg = { -1 };
        int written = NixStoreLogic.trimPackagesJson(bytes(sampleJson), tsvOut, "aarch64-linux", n -> lastProg[0] = n);
        String tsv = tsvOut.toString(StandardCharsets.UTF_8);
        check(written == 8 && lastProg[0] == 8, "writes 8 matching aarch64 packages, got " + written + ":\n" + tsv);
        check(tsv.contains("foot\tfoot\t1.28.0\t0\tFast Wayland terminal \u2014 \uD83D\uDE80\n"),
            "escapes, surrogate pair, and TSV sanitization");
        check(tsv.contains("vscode\tvscode\t1.150.0\t1\tCode editor 中文\n"),
            "keeps unfree even when available=false/unsupported=true");
        check(tsv.contains("noplat\tnoplat\t1.0\t0\tNo platforms\n"), "keeps missing platforms");
        check(tsv.contains("aroccPackages.\"0-dev\"\tarocc\t0\t0\t\n"), "keeps quoted attr");
        check(tsv.contains("objplat\t") && tsv.contains("qemu\t") && tsv.contains("armobj\t") && tsv.contains("gnuabi\t"),
            "matches compatible structured meta.platforms objects on aarch64-linux");
        check(!tsv.contains("wpsoffice") && !tsv.contains("emptyplat") && !tsv.contains("x86obj")
            && !tsv.contains("bsdobj") && !tsv.contains("unknownobj") && !tsv.contains("brokenpkg"),
            "filters x86-only, empty, incompatible object platforms, and broken");
        ByteArrayOutputStream x86Out = new ByteArrayOutputStream();
        NixStoreLogic.trimPackagesJson(bytes(sampleJson), x86Out, "x86_64-linux", null);
        String x86Tsv = x86Out.toString(StandardCharsets.UTF_8);
        check(x86Tsv.contains("x86obj\t") && x86Tsv.contains("qemu\t") && !x86Tsv.contains("armobj\t"),
            "matches x86 structured object platforms on x86_64-linux");

        boolean failed = false;
        try {
            NixStoreLogic.trimPackagesJson(bytes("{\"version\":2}"), new ByteArrayOutputStream(), "aarch64-linux", null);
        } catch (IOException e) { failed = true; }
        check(failed, "rejects JSON without packages");
        failed = false;
        try {
            NixStoreLogic.trimPackagesJson(bytes("{\"packages\":{\"a\":{\"pname\":\"a"), new ByteArrayOutputStream(), "aarch64-linux", null);
        } catch (IOException e) { failed = true; }
        check(failed, "rejects truncated JSON");

        /* 4. TSV search & ranking */
        String idx = ""
            + "desc-hit\tdesc-hit\t1\t0\tA super foot terminal helper\n"
            + "libfoot\tlibfoot\t1\t0\tLibrary\n"
            + "foot-themes\tfoot-themes\t1\t0\tThemes\n"
            + "python3Packages.foot\tfoot\t0.1\t0\tPython wrapper\n"
            + "foot\tfoot\t1.28.0\t0\tFast Wayland terminal\n"
            + "kitty\tkitty\t0.51\t0\tGPU terminal emulator\n";
        check(NixStoreLogic.countLines(bytes(idx)) == 6, "countLines");
        NixStoreLogic.SearchResult sr = NixStoreLogic.searchIndex(bytes(idx), "FOOT", 20);
        check(sr.totalMatches == 5 && sr.rows.size() == 5, "matches 5");
        check(sr.rows.get(0).attr.equals("foot"), "tier 0 exact attr first");
        check(sr.rows.get(1).attr.equals("python3Packages.foot"), "tier 1 exact pname second");
        check(sr.rows.get(2).attr.equals("foot-themes"), "tier 2 prefix third");
        check(sr.rows.get(3).attr.equals("libfoot"), "tier 3 substring fourth");
        check(sr.rows.get(4).attr.equals("desc-hit"), "tier 4 desc fifth");

        NixStoreLogic.SearchResult capped = NixStoreLogic.searchIndex(bytes(idx), "foot", 2);
        check(capped.totalMatches == 5 && capped.rows.size() == 2 && capped.rows.get(0).attr.equals("foot"),
            "cap preserves highest tiers and totalMatches");
        NixStoreLogic.SearchResult multi = NixStoreLogic.searchIndex(bytes(idx), "wayland terminal", 10);
        check(multi.rows.size() == 1 && multi.rows.get(0).attr.equals("foot"), "multi-token search");
        check(NixStoreLogic.searchIndex(bytes(idx), "   ", 10).rows.isEmpty(), "empty query returns empty");

        /* 5. CLI builders & dry-run parser */
        String dryCmd = NixStoreLogic.buildDryRunCmd(def.flakeRef(true), "foot",
            "https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10", false);
        check(dryCmd.contains("--dry-run --no-link --option flake-registry ''")
            && dryCmd.contains("--option always-allow-substitutes true")
            && dryCmd.contains("--option connect-timeout 5 --option download-attempts 1")
            && dryCmd.contains("--option substituters 'https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10'")
            && !dryCmd.contains("ALLOW_UNFREE"), "primary dry-run cmd keeps snappy 5s timeout");
        String dryUnfree = NixStoreLogic.buildDryRunCmd(def.flakeRef(true), "unrar", null, true);
        check(dryUnfree.contains("NIXPKGS_ALLOW_UNFREE=1") && dryUnfree.contains("--impure")
            && dryUnfree.contains("--option always-allow-substitutes true")
            && dryUnfree.contains("--option connect-timeout 8 --option download-attempts 2")
            && !dryUnfree.contains("--option substituters"), "stage-2 fallback dry-run cmd relaxes timeout to 8s/2 attempts");

        String inst0 = NixStoreLogic.buildInstallCmd("nix", def.flakeRef(true), "hello", false, false,
            "https://m.local/store?priority=10", false, "", "");
        check(inst0.contains("nix build --max-jobs 0")
            && inst0.contains("--option always-allow-substitutes true")
            && inst0.contains("nix profile install --max-jobs 0 --offline --option flake-registry '' --profile \"$PROF\" '" + def.flakeRef(true) + "#hello'")
            && !inst0.contains("--option fallback true")
            && !inst0.contains("--option substituters")
            && !inst0.contains("--option extra-substituters")
            && inst0.contains("/nix/var/nix/profiles/oronix/nix/profile")
            && inst0.contains("ORONIX_STORE_PATH="), "zero-build install cmd never strips fallback substituters");
        String inst0Fb = NixStoreLogic.buildInstallCmd("nix", def.flakeRef(true), "hello", false, false,
            "https://m.local/store?priority=10", true, "", "");
        check(inst0Fb.contains("nix build --max-jobs 0")
            && inst0Fb.contains("--option fallback true --option connect-timeout 8 --option download-attempts 2")
            && !inst0Fb.contains("--option substituters")
            && !inst0Fb.contains("--option extra-substituters"), "zero-build fallback install preserves nix.conf substituters with 8s/2 attempts");
        String inst1 = NixStoreLogic.buildInstallCmd("nix", def.flakeRef(true), "unrar", true, true,
            null, true, "unrar", "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-unrar-7.0");
        check(inst1.contains("nix build --max-jobs 1") && inst1.contains("NIXPKGS_ALLOW_UNFREE=1")
            && inst1.contains("--option always-allow-substitutes true")
            && !inst1.contains("--option fallback true")
            && !inst1.contains("--option substituters")
            && inst1.contains("NIXPKGS_ALLOW_UNFREE=1 nix profile install --max-jobs 0 --offline --option flake-registry '' --impure")
            && inst1.contains("nix profile remove --profile \"$PROF\" 'unrar'"),
            "local-build upgrade cmd never combines --max-jobs 1 with --option fallback true");

        String instGlue = NixStoreLogic.buildInstallCmd("nix", NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL, "box64-wine",
            true, true, Arrays.asList(
                "/nix/store/11111111111111111111111111111111-wine-wow64-11.0",
                "/nix/store/22222222222222222222222222222222-should-ignore.drv",
                "bad/path"),
            false, "https://m.local/store?priority=10", true, "", "");
        int fetchIdx = instGlue.indexOf("nix-store -r --option max-jobs 0");
        int glueBuildIdx = instGlue.indexOf("nix build --max-jobs 1 --offline");
        check(fetchIdx > 0 && glueBuildIdx > fetchIdx
            && instGlue.contains("/nix/store/11111111111111111111111111111111-wine-wow64-11.0")
            && !instGlue.contains("should-ignore.drv") && !instGlue.contains("bad/path")
            && instGlue.substring(fetchIdx, glueBuildIdx).contains("--option fallback true --option connect-timeout 8 --option download-attempts 2")
            && !instGlue.substring(fetchIdx, glueBuildIdx).contains("--option substituters")
            && !instGlue.substring(glueBuildIdx).contains("--option fallback true"),
            "two-phase oronix-glue install pre-realizes upstream with --max-jobs 0 + full fallback chain then builds glue --offline");

        String instGlueNoFetch = NixStoreLogic.buildInstallCmd("nix", NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL, "box64-wine",
            true, true, Collections.emptyList(), false, null, true, "", "");
        check(!instGlueNoFetch.contains("nix-store -r")
            && instGlueNoFetch.contains("nix build --max-jobs 1 --offline")
            && !instGlueNoFetch.contains("--option fallback true"),
            "two-phase oronix-glue install skips nix-store -r when toFetch is empty");

        String pluralOut = "these 4 paths will be fetched (0.46 MiB download, 1.52 MiB unpacked):\n"
            + "  /nix/store/7sqwgvr7lqp57k9nq6jkzynvydhdxrjp-fcft-3.3.3\n"
            + "  /nix/store/n1145q4ch7vz5g6s1s8wgkz2b0r8z231-foot-1.28.0\n";
        NixStoreLogic.DryRunPlan pPlural = NixStoreLogic.parseDryRun(0, pluralOut, false);
        check(pPlural.isCacheHit() && !pPlural.isAlreadyInStore() && pPlural.toFetch.size() == 2
            && pPlural.fetchSummary.equals("0.46 MiB download, 1.52 MiB unpacked"), "plural fetch parse");

        String mixedOut = "disabling binary cache 'https://cache.nixos.org' for 60 seconds\n"
            + "error: unable to download 'https://cache.nixos.org/x.narinfo': Timeout was reached (28)\n"
            + "this derivation will be built:\n"
            + "  /nix/store/y337g6cfjdm2sdzy84qhhb9664hlkyzs-unrar-7.3.2.drv\n"
            + "this path will be fetched (0.06 MiB download, 0.28 MiB unpacked):\n"
            + "  /nix/store/b318wvblm7d6g1w0srl85di4jx9w2an3-hello-2.12.3\n";
        NixStoreLogic.DryRunPlan pMixed = NixStoreLogic.parseDryRun(0, mixedOut, true);
        check(!pMixed.isCacheHit() && !pMixed.truncated && pMixed.declaredBuildCount == 1
            && pMixed.toBuild.size() == 1 && pMixed.toFetch.size() == 1
            && pMixed.skippedCaches.size() == 1 && pMixed.skippedCaches.get(0).equals("cache.nixos.org")
            && pMixed.usedFallback && NixStoreLogic.drvDisplayName(pMixed.toBuild.get(0)).equals("unrar-7.3.2"),
            "singular mixed parse, skipped cache & drvDisplayName");

        String glueCompleteOut = "these 2 derivations will be built:\n"
            + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-0.4.4.drv\n"
            + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine.drv\n"
            + "this path will be fetched (1.00 MiB download, 2.00 MiB unpacked):\n"
            + "  /nix/store/cccccccccccccccccccccccccccccccc-box64-0.4.4\n";
        NixStoreLogic.DryRunPlan pGlueOk = NixStoreLogic.parseDryRun(0, glueCompleteOut, false);
        check(!pGlueOk.truncated && pGlueOk.declaredBuildCount == 2
            && !pGlueOk.isCacheHit() && pGlueOk.isOnlyOronixGlueBuilds(),
            "complete glue dry-run passes declared count & isOnlyOronixGlueBuilds");

        String glueTruncOut = "these 3 derivations will be built:\n"
            + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-0.4.4.drv\n"
            + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine.drv\n";
        NixStoreLogic.DryRunPlan pGlueTrunc = NixStoreLogic.parseDryRun(0, glueTruncOut, false);
        check(pGlueTrunc.truncated && pGlueTrunc.declaredBuildCount == 3
            && !pGlueTrunc.isCacheHit() && !pGlueTrunc.isOnlyOronixGlueBuilds()
            && !NixStoreLogic.isOnlyOronixGlueBuilds(pGlueTrunc),
            "truncated build list fails closed for both isCacheHit and isOnlyOronixGlueBuilds");

        String interleavedWarnOut = "these 2 derivations will be built:\n"
            + "warning: interrupted cache probe\n"
            + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-wine.drv\n";
        NixStoreLogic.DryRunPlan pInterleaved = NixStoreLogic.parseDryRun(0, interleavedWarnOut, false);
        check(pInterleaved.truncated && pInterleaved.declaredBuildCount == 2 && pInterleaved.toBuild.isEmpty()
            && !pInterleaved.isCacheHit() && !pInterleaved.isOnlyOronixGlueBuilds(),
            "interleaved warning causing 0 parsed builds fails closed");

        String malformedHdrOut = "these ??? derivations will be built:\n"
            + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-wine.drv\n";
        NixStoreLogic.DryRunPlan pMalformedHdr = NixStoreLogic.parseDryRun(0, malformedHdrOut, false);
        check(pMalformedHdr.truncated && !pMalformedHdr.isCacheHit() && !pMalformedHdr.isOnlyOronixGlueBuilds(),
            "malformed build count header fails closed");

        NixStoreLogic.DryRunPlan pCached = NixStoreLogic.parseDryRun(0, "\n", false);
        check(pCached.isCacheHit() && pCached.isAlreadyInStore(), "empty dry-run means already in store");

        NixStoreLogic.DryRunPlan pUnfree = NixStoreLogic.parseDryRun(1,
            "error:\n  error: Refusing to evaluate package 'discord' because it has an unfree license (‘unfree’)\n", false);
        check(pUnfree.unfreeBlocked && !pUnfree.isCacheHit(), "detects unfree refusal");

        NixStoreLogic.DryRunPlan pErr = NixStoreLogic.parseDryRun(1,
            "\u001b[31;1merror:\u001b[0m flake does not provide attribute 'nope'\n", false);
        check(!pErr.unfreeBlocked && pErr.error.contains("does not provide attribute") && pErr.exitCode == 1,
            "extracts error stripping ANSI");

        NixStoreLogic.DryRunPlan pKill = NixStoreLogic.parseDryRun(137, "copying path '/nix/store/abc-foo'\n", false);
        check(pKill.exitCode == 137 && pKill.error.contains("137") && pKill.error.contains("copying path"),
            "dry-run rc=137 preserves exitCode and SIGKILL marker");
        String err137 = NixStoreLogic.extractError(137, "building something...\n");
        check(err137.contains("137") && err137.contains("SIGKILL") && err137.contains("building something"),
            "extractError(137) preserves SIGKILL marker with stdout");
        String err137Empty = NixStoreLogic.extractError(137, "");
        check(err137Empty.contains("137") && err137Empty.contains("SIGKILL"),
            "extractError(137) on empty output");

        /* 6. Prefetch JSON & marker */
        NixStoreLogic.PrefetchResult pr = NixStoreLogic.parsePrefetchJson(
            "warning: Missing type keyword in mtree specification\n"
            + "{\"hash\":\"sha256-hTJPMh9Bwky2TlaWmLrkBHdUBmpxSCPRK+bmnFNpNQE=\",\"storePath\":\"/nix/store/qgfhldaiv3991n5cfswcvchrjgdsv1yi-nixpkgs-0bb82723\"}\n");
        check(pr.narHash.equals("sha256-hTJPMh9Bwky2TlaWmLrkBHdUBmpxSCPRK+bmnFNpNQE=")
            && pr.storePath.endsWith("-nixpkgs-0bb82723"), "parses prefetch JSON after warnings");
        check(NixStoreLogic.extractStorePathMarker("copying...\nORONIX_STORE_PATH=/nix/store/b318wvblm7d6g1w0srl85di4jx9w2an3-hello-2.12.3\n")
            .equals("/nix/store/b318wvblm7d6g1w0srl85di4jx9w2an3-hello-2.12.3"), "extracts storePath marker");
        String multiOut = "ORONIX_STORE_PATH=/nix/store/yilkgskvd9kqzpqjr4664l2bi29i1sdh-fastfetch-2.72.0-man\n"
            + "ORONIX_STORE_PATH=/nix/store/ha6cv9625py6wyhvdg9yrkzs4bqpi5jw-fastfetch-2.72.0\n";
        check(NixStoreLogic.extractStorePathMarkers(multiOut).size() == 2
            && NixStoreLogic.extractStorePathMarker(multiOut).endsWith("-fastfetch-2.72.0"),
            "picks primary non-man output from multi-output build");
        check(NixStoreLogic.pickPrimaryStorePath(java.util.Collections.singletonList(
            "/nix/store/yilkgskvd9kqzpqjr4664l2bi29i1sdh-fastfetch-2.72.0-man")).endsWith("-man"),
            "falls back to first output when only -man exists");

        /* 7. Sources, manifest v3, installed.json & merge */
        Map<String, NixStoreLogic.SourceState> sm = new LinkedHashMap<>();
        sm.put(unpacked.sourceId, unpacked);
        Map<String, NixStoreLogic.SourceState> sm2 = NixStoreLogic.parseSourcesJson(NixStoreLogic.serializeSourcesJson(sm));
        check(sm2.size() == 1 && sm2.get("nixos-unstable").narHash.equals(unpacked.narHash)
            && sm2.get("nixos-unstable").updatedAtMs == 1234L, "sources JSON round-trip");

        String manifestJson = "{\"elements\":{"
            + "\"kitty\":{\"active\":true,\"attrPath\":\"packages.aarch64-linux.kitty\",\"storePaths\":[\"/nix/store/yypipq3pxpl72pnw5mcnvqw1l8a6fybr-kitty-0.51.1-oronix\"]},"
            + "\"hello-1\":{\"active\":true,\"storePaths\":[\"/nix/store/b318wvblm7d6g1w0srl85di4jx9w2an3-hello-2.12.3\"]},"
            + "\"inactive\":{\"active\":false,\"storePaths\":[\"/nix/store/zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz-old\"]}"
            + "},\"version\":3}";
        Map<String, NixStoreLogic.ProfileElem> mf = NixStoreLogic.parseManifestJson(manifestJson);
        check(mf.size() == 2 && mf.containsKey("kitty") && mf.containsKey("hello-1"), "parses active manifest v3 elements");

        List<NixStoreLogic.InstalledPkg> saved = Arrays.asList(
            new NixStoreLogic.InstalledPkg("nixos-unstable", "hello", NixStoreLogic.DEFAULT_REV,
                "/nix/store/b318wvblm7d6g1w0srl85di4jx9w2an3-hello-2.12.3", Collections.singletonList("hello.desktop"), "hello"),
            new NixStoreLogic.InstalledPkg("nixos-unstable", "gone", NixStoreLogic.DEFAULT_REV,
                "/nix/store/00000000000000000000000000000000-gone-1.0", Collections.emptyList(), "gone"));
        List<NixStoreLogic.InstalledPkg> round = NixStoreLogic.parseInstalledJson(NixStoreLogic.serializeInstalledJson(saved));
        check(round.size() == 2 && round.get(0).desktopKeys.equals(Collections.singletonList("hello.desktop")),
            "installed JSON round-trip");

        List<NixStoreLogic.InstalledPkg> merged = NixStoreLogic.mergeInstalled(round, mf);
        check(merged.size() == 2, "merged drops gone and keeps external");
        check(merged.get(0).isManaged() && merged.get(0).attr.equals("hello") && merged.get(0).profileKey.equals("hello-1"),
            "reconciles managed entry by storePath when profileKey differs");
        check(!merged.get(1).isManaged() && merged.get(1).profileKey.equals("kitty")
            && merged.get(1).manifestAttrPath.equals("kitty"),
            "appends external manifest entry and preserves stripped attrPath");

        Map<String, NixStoreLogic.ProfileElem> mfCli = NixStoreLogic.parseManifestJson(
            "{\"elements\":{\"dolphin\":{\"active\":true,\"attrPath\":\"legacyPackages.aarch64-linux.kdePackages.dolphin\","
            + "\"originalUrl\":\"flake:nixpkgs\",\"storePaths\":[\"/nix/store/11111111111111111111111111111111-dolphin-25.0\"]},"
            + "\"raw\":{\"active\":true,\"storePaths\":[\"/nix/store/22222222222222222222222222222222-raw-1.0\"]}},\"version\":3}");
        List<NixStoreLogic.InstalledPkg> mergedCli = NixStoreLogic.mergeInstalled(Collections.emptyList(), mfCli);
        check(mergedCli.size() == 2
            && "kdePackages.dolphin".equals(mergedCli.get(0).attr)
            && "kdePackages.dolphin".equals(mergedCli.get(0).manifestAttrPath)
            && "flake:nixpkgs".equals(mergedCli.get(0).manifestUrl)
            && "dolphin".equals(mergedCli.get(0).profileKey)
            && "raw".equals(mergedCli.get(1).attr)
            && mergedCli.get(1).manifestAttrPath.isEmpty(),
            "mergeInstalled preserves stripped attrPath & url for CLI-installed pkgs");

        /* 8. Custom flake / NUR sources, flat/search index trimming, flake metadata & extra-substituters */
        check(dryCmd.contains("--option extra-substituters ''"), "stage-1 dry-run isolates primary mirror from extra-substituters");
        check(!dryUnfree.contains("extra-substituters"), "stage-2 dry-run preserves extra-substituters");
        check(!inst0.contains("extra-substituters"), "install never strips extra-substituters even if primary arg passed");
        check(!inst1.contains("extra-substituters"), "fallback install preserves extra-substituters");

        /* 8a. Stage-1 probe error short-circuit classification */
        check(NixStoreLogic.isFatalOrEvalProbeError(pKill), "SIGKILL (137) short-circuits stage-1 probe");
        check(NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(139, "segfault", false)),
            "signal exitCode > 128 short-circuits stage-1 probe");
        check(NixStoreLogic.isFatalOrEvalProbeError(pErr), "missing flake attr short-circuits stage-1 probe");
        check(NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(1,
            "error: Package 'foo' is marked as broken, refusing to evaluate.", false)),
            "broken package eval error short-circuits stage-1 probe");
        check(NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(1,
            "error: Package 'wps' is not available on the requested hostPlatform", false)),
            "unsupported hostPlatform short-circuits stage-1 probe");
        check(!NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(1,
            "error: unable to download 'https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store/abc.narinfo': HTTP error 503", false)),
            "HTTP 503 cache error falls through to stage-2 fallback");
        check(!NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(1,
            "error: unable to download 'https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store/nar/xyz.nar.xz': HTTP error 404", false)),
            "HTTP 404 missing nar error falls through to stage-2 fallback");
        check(!NixStoreLogic.isFatalOrEvalProbeError(NixStoreLogic.parseDryRun(1,
            "error: Timeout was reached (28)", false)),
            "network timeout falls through to stage-2 fallback");
        check(!NixStoreLogic.isFatalOrEvalProbeError(pPlural), "successful probe does not short-circuit as error");

        check(NixStoreLogic.normalizeFlakeUrl("github:nix-community/NUR").equals("github:nix-community/NUR"), "github flake url");
        check(NixStoreLogic.normalizeFlakeUrl("path:/root/oronix-nix").equals("path:/root/oronix-nix"), "path flake url");
        check(NixStoreLogic.normalizeFlakeUrl("github:a/b#foo").isEmpty()
            && NixStoreLogic.normalizeFlakeUrl("file:///etc/passwd").isEmpty()
            && NixStoreLogic.normalizeFlakeUrl("github:a/b;id").isEmpty(), "rejects unsafe flake urls");
        NixStoreLogic.SourceSpec nurLegacy = new NixStoreLogic.SourceSpec(
            "nur", "NUR", NixStoreLogic.SOURCE_TYPE_FLAKE,
            "github:nix-community/NUR", "https://example.com/packages.json", "nur.", "cache-1", false);
        NixStoreLogic.SourceSpec local = new NixStoreLogic.SourceSpec(
            "local", "Local", NixStoreLogic.SOURCE_TYPE_FLAKE, "path:/root/oronix-nix", "", "", "cache-1", false);
        NixStoreLogic.SourceSpec localRenamed = new NixStoreLogic.SourceSpec(
            "local", "Local 2", NixStoreLogic.SOURCE_TYPE_FLAKE, "path:/root/oronix-nix", "", "", "cache-2", false);
        NixStoreLogic.SourceSpec localMoved = new NixStoreLogic.SourceSpec(
            "local", "Local", NixStoreLogic.SOURCE_TYPE_FLAKE, "path:/root/other", "", "", "cache-1", false);
        check(!local.indexConfigChanged(localRenamed), "rename/relink cache keeps index state");
        check(local.indexConfigChanged(localMoved), "flakeUrl change invalidates index state");
        List<NixStoreLogic.SourceSpec> cs = Arrays.asList(nurLegacy, local);
        check(NixStoreLogic.countSourcesUsingCache(cs, "cache-1", "") == 2
            && NixStoreLogic.countSourcesUsingCache(cs, "cache-1", "local") == 1
            && NixStoreLogic.countSourcesUsingCache(cs, "missing", "") == 0, "countSourcesUsingCache");
        List<NixStoreLogic.SourceSpec> cs2 = NixStoreLogic.parseCustomSourcesJson(NixStoreLogic.serializeCustomSourcesJson(cs));
        check(cs2.size() == 2 && "nur".equals(cs2.get(0).id) && "nur.".equals(cs2.get(0).attrStripPrefix)
            && "cache-1".equals(cs2.get(0).cacheId) && "path:/root/oronix-nix".equals(cs2.get(1).flakeUrl),
            "custom sources JSON round-trip with cacheId");
        List<NixStoreLogic.SourceSpec> csOld = NixStoreLogic.parseCustomSourcesJson(
            "[{\"id\":\"legacy\",\"name\":\"Old\",\"flakeUrl\":\"github:a/b\"}]");
        check(csOld.size() == 1 && csOld.get(0).cacheId.isEmpty(), "parses legacy custom source without cacheId");

        /* 8b. Built-in sources (nixos-unstable + oronix-packages + qrzbing/nur-packages) */
        List<NixStoreLogic.SourceSpec> builtins = NixStoreLogic.builtinSources();
        check(builtins.size() == 3
            && NixStoreLogic.DEFAULT_SOURCE_ID.equals(builtins.get(0).id) && builtins.get(0).isChannel()
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(builtins.get(1).id)
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_NAME.equals(builtins.get(1).name)
            && NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL.equals(builtins.get(1).flakeUrl)
            && NixStoreLogic.ORONIX_PACKAGES_INDEX_URL.equals(builtins.get(1).indexUrl)
            && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(builtins.get(1).cacheId)
            && builtins.get(1).isFlake() && builtins.get(1).builtin
            && NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(builtins.get(2).id)
            && "qrzbing/nur-packages".equals(builtins.get(2).name)
            && "github:qrzbing/nur-packages".equals(builtins.get(2).flakeUrl)
            && NixStoreLogic.QRZ_NUR_INDEX_URL.equals(builtins.get(2).indexUrl)
            && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(builtins.get(2).cacheId)
            && builtins.get(2).isFlake() && builtins.get(2).builtin,
            "built-in sources include nixos-unstable, oronix-packages, and qrzbing/nur-packages with prebuilt indexUrls");
        check("https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/store/index.json".equals(
                NixStoreLogic.ORONIX_PACKAGES_INDEX_URL)
            && "https://raw.githubusercontent.com/qrzbing/nur-packages/main/store/index.json".equals(
                NixStoreLogic.QRZ_NUR_INDEX_URL),
            "prebuilt flake indexUrl constants match expected GitHub raw URLs");
        check("https://raw.githubusercontent.com/Era-Nova/oronix-packages/master".equals(
                NixStoreLogic.ORONIX_PACKAGES_RAW_BASE),
            "ORONIX_PACKAGES_RAW_BASE points to master raw base");
        check(NixStoreLogic.isValidSourceId(NixStoreLogic.QRZ_NUR_SOURCE_ID)
            && NixStoreLogic.isValidSourceId(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID)
            && NixStoreLogic.isBuiltinSourceId(NixStoreLogic.DEFAULT_SOURCE_ID)
            && NixStoreLogic.isBuiltinSourceId(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID)
            && NixStoreLogic.isBuiltinSourceId(NixStoreLogic.QRZ_NUR_SOURCE_ID)
            && !NixStoreLogic.isBuiltinSourceId("custom-nur"),
            "isBuiltinSourceId guards built-in source IDs");
        check(NixStoreLogic.isBuiltinOronixPackagesSource(builtins.get(1))
            && NixStoreLogic.isBuiltinOronixPackagesSource(new NixStoreLogic.SourceSpec(
                NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "LegacyBuiltin", NixStoreLogic.SOURCE_TYPE_FLAKE,
                NixCommonLogic.LEGACY_ORONIX_PACKAGES_FLAKE_URL, "", "", "", true))
            && !NixStoreLogic.isBuiltinOronixPackagesSource(builtins.get(0))
            && !NixStoreLogic.isBuiltinOronixPackagesSource(builtins.get(2))
            && !NixStoreLogic.isBuiltinOronixPackagesSource(new NixStoreLogic.SourceSpec(
                NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "Spoof", NixStoreLogic.SOURCE_TYPE_FLAKE,
                NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL, "", "", "", false))
            && !NixStoreLogic.isBuiltinOronixPackagesSource(new NixStoreLogic.SourceSpec(
                NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "EvilUrl", NixStoreLogic.SOURCE_TYPE_FLAKE,
                "github:evil/oronix-packages", "", "", "", true)),
            "isBuiltinOronixPackagesSource requires builtin oronix-packages Era-Nova or legacy qrzbing flake");
        String longPreset = "preset-" + "a".repeat(58);
        check(NixStoreLogic.isTrustedOronixGlueAttr("box64-wine")
            && NixStoreLogic.isTrustedOronixGlueAttr("packages.aarch64-linux.box64-wine")
            && NixStoreLogic.isTrustedOronixGlueAttr("fonts-conf")
            && NixStoreLogic.isTrustedOronixGlueAttr("gpu-tools")
            && NixStoreLogic.isTrustedOronixGlueAttr("ai-tools")
            && NixStoreLogic.isTrustedOronixGlueAttr("preset-kde")
            && NixStoreLogic.isTrustedOronixGlueAttr("preset-niri")
            && NixStoreLogic.isTrustedOronixGlueAttr("packages.x86_64-linux.preset-gpu-benchmark")
            && NixStoreLogic.isTrustedOronixGlueAttr("preset-box64-wine")
            && !NixStoreLogic.isTrustedOronixGlueAttr("wm-niri")
            && !NixStoreLogic.isTrustedOronixGlueAttr("opengl-driver-turnip-standard")
            && !NixStoreLogic.isTrustedOronixGlueAttr("opengl-driver-panvk-universal")
            && !NixStoreLogic.isTrustedOronixGlueAttr("packages.aarch64-linux.opengl-driver-panvk-universal")
            && !NixStoreLogic.isTrustedOronixGlueAttr("preset-")
            && !NixStoreLogic.isTrustedOronixGlueAttr("preset-Bad")
            && !NixStoreLogic.isTrustedOronixGlueAttr("preset-foo_bar")
            && !NixStoreLogic.isTrustedOronixGlueAttr(longPreset)
            && !NixStoreLogic.isTrustedOronixGlueAttr("turnip-standard")
            && !NixStoreLogic.isTrustedOronixGlueAttr("panvk-universal")
            && !NixStoreLogic.isTrustedOronixGlueAttr("opengl-driver-turnip-")
            && !NixStoreLogic.isTrustedOronixGlueAttr("opengl-driver-other-foo")
            && !NixStoreLogic.isTrustedOronixGlueAttr("firefox")
            && !NixStoreLogic.isTrustedOronixGlueAttr("runtime")
            && !NixStoreLogic.isTrustedOronixGlueAttr("")
            && !NixStoreLogic.isTrustedOronixGlueAttr(null),
            "isTrustedOronixGlueAttr allows only audited zero-compile Oronix glue and preset-* attrs");
        check(NixStoreLogic.isOnlyOronixGlueBuilds(Arrays.asList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-0.4.4.drv",
                "/nix/store/11111111111111111111111111111111-oronix-box64.drv",
                "/nix/store/22222222222222222222222222222222-oronix-box64-a64-libs.drv",
                "/nix/store/33333333333333333333333333333333-oronix-box64-x64-libs.drv",
                "/nix/store/44444444444444444444444444444444-oronix-wine.drv",
                "/nix/store/55555555555555555555555555555555-oronix-dxvk-setup.drv",
                "/nix/store/66666666666666666666666666666666-oronix-wine-aliases.drv",
                "/nix/store/77777777777777777777777777777777-oronix-wine-run.drv",
                "/nix/store/88888888888888888888888888888888-oronix-wine-dxvk.drv",
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine.drv",
                "/nix/store/99999999999999999999999999999999-oronix-gpu-tools.drv",
                "/nix/store/99999999999999999999999999999998-oronix-gpu-smoke.drv",
                "/nix/store/99999999999999999999999999999997-oronix-doctor.drv",
                "/nix/store/dddddddddddddddddddddddddddddddd-oronix-gpu-info.drv",
                "/nix/store/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee-oronix-ai-tools.drv",
                "/nix/store/ffffffffffffffffffffffffffffffff-oronix-ai-devices.drv",
                "/nix/store/00000000000000000000000000000001-oronix-llama-webui.drv",
                "/nix/store/00000000000000000000000000000002-oronix-fonts.conf.drv",
                "/nix/store/00000000000000000000000000000003-oronix-preset-kde.drv",
                "/nix/store/00000000000000000000000000000004-oronix-preset-box64-wine.drv",
                "/nix/store/00000000000000000000000000000005-oronix-opengl-driver.drv",
                "/nix/store/cccccccccccccccccccccccccccccccc-builder.pl.drv"))
            && NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/00000000000000000000000000000008-oronix-preset-niri.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/00000000000000000000000000000006-oronix-opengl-driver-turnip-standard-v27.0.0.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/00000000000000000000000000000007-oronix-opengl-driver-panvk-universal-panvk-kbase-v26.3.1.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.emptyList())
            && !NixStoreLogic.isOnlyOronixGlueBuilds((List<String>) null)
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Arrays.asList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-wine.drv",
                "/nix/store/dddddddddddddddddddddddddddddddd-wine-wow64-11.0.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-evil-compiler.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-wm-niri-0.1.0.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-evil.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-preset-.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-preset-Bad.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-turnip-oronix-standard-v27.0.0.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-panvk-oronix-universal-panvk-kbase-v26.3.1.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-opengl-driver-other-x.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-box64-wine"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/tmp/oronix-box64-wine.drv"))
            && !NixStoreLogic.isOnlyOronixGlueBuilds(Collections.singletonList(
                "/nix/store/short-oronix-box64-wine.drv")),
            "isOnlyOronixGlueBuilds enforces strict store-path .drv validation and closed glue allowlist");
        List<NixStoreLogic.SourceSpec> csBuiltin = NixStoreLogic.parseCustomSourcesJson(
            "[{\"id\":\"" + NixStoreLogic.QRZ_NUR_SOURCE_ID + "\",\"name\":\"Shadow\",\"flakeUrl\":\"github:evil/repo\"},"
            + "{\"id\":\"" + NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID + "\",\"name\":\"ShadowOronix\",\"flakeUrl\":\"github:evil/oronix-packages\"},"
            + "{\"id\":\"ok\",\"name\":\"OK\",\"flakeUrl\":\"github:a/b\"}]");
        check(csBuiltin.size() == 1 && "ok".equals(csBuiltin.get(0).id),
            "parseCustomSourcesJson rejects built-in flake source IDs");
        check(NixStoreLogic.serializeCustomSourcesJson(builtins).equals("[]"),
            "serializeCustomSourcesJson skips built-in sources");

        String nurJson = "{\"nur.repos.foo.bar\":{\"pname\":\"bar\",\"version\":\"1.0\","
            + "\"meta\":{\"description\":\"NUR tool\",\"unfree\":false,\"broken\":false,\"platforms\":[\"aarch64-linux\"]}},"
            + "\"nur.repos.foo.x86only\":{\"pname\":\"x\",\"version\":\"1\",\"meta\":{\"platforms\":[\"x86_64-linux\"]}}}";
        ByteArrayOutputStream nurOut = new ByteArrayOutputStream();
        int nurN = NixStoreLogic.trimPackagesJson(bytes(nurJson), nurOut, "aarch64-linux", "nur.", true, null);
        String nurTsv = nurOut.toString(StandardCharsets.UTF_8);
        check(nurN == 1 && nurTsv.equals("repos.foo.bar\tbar\t1.0\t0\tNUR tool\n"),
            "trims flat NUR packages.json and strips nur. prefix, got: " + nurTsv);

        String searchJson = "{\"legacyPackages.aarch64-linux.winc\":{\"description\":\"from legacy\",\"pname\":\"winc\",\"version\":\"0.1\"},"
            + "\"legacyPackages.aarch64-linux.qrzAi.tool\":{\"description\":\"Nested\",\"pname\":\"tool\",\"version\":\"1.0\"},"
            + "\"packages.aarch64-linux.winc\":{\"description\":\"from packages\",\"pname\":\"winc\",\"version\":\"0.3\"},"
            + "\"packages.aarch64-linux.wps\":{\"description\":\"WPS Office\",\"pname\":\"wps\",\"version\":\"12.1\"},"
            + "\"legacyPackages.aarch64-linux.wps\":{\"description\":\"WPS legacy\",\"pname\":\"wps\",\"version\":\"11.0\"},"
            + "\"packages.x86_64-linux.other\":{\"description\":\"Other\",\"pname\":\"other\",\"version\":\"1\"},"
            + "\"legacyPackages.x86_64-linux.other2\":{\"description\":\"Other2\",\"pname\":\"other2\",\"version\":\"1\"}}";
        ByteArrayOutputStream sOut = new ByteArrayOutputStream();
        int sN = NixStoreLogic.trimPackagesJson(bytes(searchJson), sOut, "aarch64-linux", "", true, null);
        String sTsv = sOut.toString(StandardCharsets.UTF_8);
        check(sN == 3
            && sTsv.contains("winc\twinc\t0.3\t0\tfrom packages\n")
            && !sTsv.contains("from legacy")
            && sTsv.contains("wps\twps\t12.1\t0\tWPS Office\n")
            && !sTsv.contains("WPS legacy")
            && sTsv.contains("qrzAi.tool\ttool\t1.0\t0\tNested\n"),
            "deduplicates nix search output preferring packages over legacyPackages and keeps nested attrs, got: " + sTsv);

        NixStoreLogic.FlakeMeta fm = NixStoreLogic.parseFlakeMetadataJson(
            "warning: Git tree is dirty\n"
            + "{\"path\":\"/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source\",\"revision\":\"1234567890abcdef1234567890abcdef12345678\","
            + "\"url\":\"github:qrzbing/nur-packages/1234567890abcdef1234567890abcdef12345678?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D\","
            + "\"locked\":{\"narHash\":\"sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=\",\"lastModified\":1700000000},"
            + "\"locks\":{\"nodes\":{"
            + "\"root\":{\"inputs\":{\"nixpkgs\":\"nixpkgs\",\"local\":\"local\"}},"
            + "\"nixpkgs\":{\"locked\":{\"type\":\"github\",\"owner\":\"NixOS\",\"repo\":\"nixpkgs\",\"narHash\":\"sha256-NxW4dvb9hbBje56jymYsBWiG0ychvcbDJknuLDnO7zE=\"}},"
            + "\"local\":{\"locked\":{\"type\":\"path\",\"path\":\"/tmp/x\",\"narHash\":\"sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=\"}}"
            + "},\"root\":\"root\",\"version\":7}}\n");
        check(fm.rev.equals("1234567890abcdef1234567890abcdef12345678") && fm.storePath.endsWith("-source")
            && fm.narHash.startsWith("sha256-")
            && fm.lockedUrl.startsWith("github:qrzbing/nur-packages/12345678"), "parses flake metadata JSON with rev and lockedUrl");
        check(fm.inputStorePaths.size() == 1
            && "/nix/store/5q9z4gxizaxcifgzyvg7nzccqi2chxm5-source".equals(fm.inputStorePaths.get(0)),
            "extracts non-path locked input store paths from metadata locks: " + fm.inputStorePaths);
        check("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source".equals(
                NixStoreLogic.fixedOutputSourceStorePath(NixStoreLogic.DEFAULT_NAR_HASH, "source"))
            && NixStoreLogic.fixedOutputSourceStorePath("sha256-invalid", "source").isEmpty()
            && NixStoreLogic.fixedOutputSourceStorePath(NixStoreLogic.DEFAULT_NAR_HASH, "../evil").isEmpty(),
            "fixedOutputSourceStorePath matches Nix store path hash and rejects invalid inputs");
        List<String> lockPaths = NixStoreLogic.parseFlakeLockInputStorePaths(
            "{\"nodes\":{\"nixpkgs\":{\"locked\":{\"type\":\"github\",\"narHash\":\"" + NixStoreLogic.DEFAULT_NAR_HASH + "\"}},"
            + "\"dup\":{\"locked\":{\"type\":\"github\",\"narHash\":\"" + NixStoreLogic.DEFAULT_NAR_HASH + "\"}}}}");
        check(lockPaths.size() == 1 && NixStoreLogic.DEFAULT_STORE_PATH.equals(lockPaths.get(0)),
            "parseFlakeLockInputStorePaths deduplicates locked store paths");
        String prePrimary = NixStoreLogic.buildPrefetchStorePathsCmd(
            Arrays.asList(NixStoreLogic.DEFAULT_STORE_PATH, "bad/path"), "https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10");
        check(prePrimary.contains("nix-store -r --ignore-unknown")
            && prePrimary.contains("--option substituters 'https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10'")
            && prePrimary.contains("--option extra-substituters ''")
            && prePrimary.contains(NixStoreLogic.DEFAULT_STORE_PATH) && !prePrimary.contains("bad/path"),
            "buildPrefetchStorePathsCmd isolates primary mirror and drops invalid paths");
        String preAll = NixStoreLogic.buildPrefetchStorePathsCmd(Collections.singletonList(NixStoreLogic.DEFAULT_STORE_PATH), "");
        check(preAll.contains("nix-store -r --ignore-unknown") && !preAll.contains("--option substituters"),
            "buildPrefetchStorePathsCmd uses nix.conf substituters when primary is empty");
        String searchCmd = NixStoreLogic.buildFlakeSearchCmd("path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source", "/tmp/s.json");
        check(searchCmd.contains("nix search --json ") && searchCmd.contains("> '/tmp/s.json'") && !searchCmd.contains("2>/dev/null"),
            "buildFlakeSearchCmd writes JSON to file without silencing stderr progress");
        NixStoreLogic.FlakeMeta fmLocal = NixStoreLogic.parseFlakeMetadataJson(
            "{\"path\":\"/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-source\","
            + "\"locked\":{\"narHash\":\"sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=\",\"lastModified\":1797402201}}\n");
        check(fmLocal.rev.equals("lm1797402201") && fmLocal.inputStorePaths.isEmpty(),
            "derives lastModified rev for local path flake");

        /* Refresh flag, offline metadata cmd, rev-diff suppression, source history, package history, batch TSV lookup, and restore commands */
        String metaCmd = NixStoreLogic.buildFlakeMetadataCmd("github:qrzbing/nur-packages");
        check(metaCmd.contains("nix flake metadata --refresh ")
            && metaCmd.contains("--option connect-timeout 15 --option stalled-download-timeout 30")
            && metaCmd.contains("'github:qrzbing/nur-packages'"),
            "buildFlakeMetadataCmd passes --refresh and relaxed 15s/30s timeouts");
        String offMetaCmd = NixStoreLogic.buildOfflineFlakeMetadataCmd(
            "path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source");
        check(offMetaCmd.contains("nix flake metadata --offline --json ")
            && offMetaCmd.contains("'path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source'"),
            "buildOfflineFlakeMetadataCmd passes --offline");
        NixStoreLogic.SourceSpec oronixSpec = NixStoreLogic.SourceSpec.oronixPackages();
        NixStoreLogic.SourceState oronixState = new NixStoreLogic.SourceState(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "1234567890abcdef1234567890abcdef12345678",
            "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=",
            "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source", 100L);
        NixStoreLogic.InstalledPkg oronixSameRev = new NixStoreLogic.InstalledPkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", "1234567890abcdef1234567890abcdef12345678",
            "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine",
            Collections.emptyList(), "box64-wine");
        NixStoreLogic.InstalledPkg oronixSameSourceSp = new NixStoreLogic.InstalledPkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", "0000000000000000000000000000000000000001",
            "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine",
            Collections.emptyList(), "box64-wine", "",
            "path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D",
            "", false, Collections.emptyList());
        NixStoreLogic.InstalledPkg oronixOldSourceSp = new NixStoreLogic.InstalledPkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", "0000000000000000000000000000000000000001",
            "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-box64-wine",
            Collections.emptyList(), "box64-wine", "",
            "path:/nix/store/cccccccccccccccccccccccccccccccc-source?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D",
            "", false, Collections.emptyList());
        check(NixStoreLogic.shouldSkipRevDiffUpdate(oronixSameRev, oronixSpec, oronixState)
            && NixStoreLogic.shouldSkipRevDiffUpdate(oronixSameSourceSp, oronixSpec, oronixState)
            && !NixStoreLogic.shouldSkipRevDiffUpdate(oronixOldSourceSp, oronixSpec, oronixState),
            "shouldSkipRevDiffUpdate suppresses spurious rev-diff when rev or source storePath matches");
        check(!NixStoreLogic.normalizeFlakeUrl("tarball+https://example.com/a.tar.gz?narHash=sha256-abc").isEmpty(),
            "accepts tarball+https lockedUrl");

        String h1 = "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=";
        NixStoreLogic.SourceState st = new NixStoreLogic.SourceState("qrz", "e53d8ffa", h1,
            "/nix/store/11111111111111111111111111111111-source", "github:qrzbing/nur-packages/e53d8ffa", 100L,
            Collections.emptyList());
        for (int i = 0; i < 12; i++) {
            String rv = String.format("rev%02d", i);
            String sp = "/nix/store/" + String.format("%032d", i + 2) + "-source";
            st = NixStoreLogic.pushSourceRev(st, new NixStoreLogic.SourceRev(rv, h1, sp, "github:q/n/" + rv, 200L + i));
        }
        check("rev11".equals(st.rev) && st.history.size() == NixStoreLogic.MAX_SOURCE_HISTORY
            && "rev10".equals(st.history.get(0).rev) && st.historyIndexOf("rev01") == 9
            && st.historyIndexOf("e53d8ffa") == -1, "pushSourceRev caps history at MAX_SOURCE_HISTORY");
        Map<String, NixStoreLogic.SourceState> hm = new java.util.LinkedHashMap<>();
        hm.put("qrz", st);
        Map<String, NixStoreLogic.SourceState> hm2 = NixStoreLogic.parseSourcesJson(NixStoreLogic.serializeSourcesJson(hm));
        check(hm2.get("qrz").history.size() == NixStoreLogic.MAX_SOURCE_HISTORY
            && "github:q/n/rev11".equals(hm2.get("qrz").lockedUrl)
            && "github:q/n/rev10".equals(hm2.get("qrz").history.get(0).lockedUrl),
            "sources.json round-trips lockedUrl and history");
        NixStoreLogic.SourceState stBack = NixStoreLogic.pushSourceRev(st, st.history.get(0));
        check("rev10".equals(stBack.rev) && "rev11".equals(stBack.history.get(0).rev)
            && stBack.historyIndexOf("rev10") == -1, "switching source swaps active rev into history without duplicate");

        NixStoreLogic.InstalledPkg ip = new NixStoreLogic.InstalledPkg("qrz", "winc", "e53d8ffa",
            "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-winc-0.3.600", Collections.emptyList(), "winc",
            "0.3.600", "path:/nix/store/11111111111111111111111111111111-source?narHash=sha256-x",
            "github:qrzbing/nur-packages/e53d8ffa", false, Collections.emptyList());
        for (int i = 1; i <= 7; i++) {
            String nsp = "/nix/store/" + String.format("%032d", i) + "-winc-0.3." + (600 + i);
            List<NixStoreLogic.PkgVersion> ph = NixStoreLogic.pushPkgHistory(ip, nsp, 1000L + i);
            ip = new NixStoreLogic.InstalledPkg("qrz", "winc", "r" + i, nsp, Collections.emptyList(), "winc",
                "0.3." + (600 + i), "", "github:q/n/r" + i, i % 2 == 1, ph);
        }
        check(ip.history.size() == NixStoreLogic.MAX_PKG_HISTORY
            && ip.history.get(0).storePath.endsWith("-winc-0.3.606"), "pushPkgHistory caps at MAX_PKG_HISTORY");
        List<NixStoreLogic.InstalledPkg> ip2 = NixStoreLogic.parseInstalledJson(
            NixStoreLogic.serializeInstalledJson(Collections.singletonList(ip)));
        check(ip2.size() == 1 && "0.3.607".equals(ip2.get(0).version) && ip2.get(0).unfree
            && ip2.get(0).history.size() == NixStoreLogic.MAX_PKG_HISTORY
            && "github:q/n/r6".equals(ip2.get(0).history.get(0).lockedUrl),
            "installed.json round-trips version, unfree, lockedUrl, and history");
        List<NixStoreLogic.PkgVersion> mergedHist = NixStoreLogic.mergePkgHistory(ip, Arrays.asList(
            new NixStoreLogic.PkgVersion("qrz", "winc", "", "", "", ip.storePath, "", false, 0L),
            new NixStoreLogic.PkgVersion("qrz", "winc", "", "", "", ip.history.get(0).storePath, "", false, 0L),
            new NixStoreLogic.PkgVersion("qrz", "winc", "", "", "", "/nix/store/cccccccccccccccccccccccccccccccc-winc-0.2.0", "", false, 50L)
        ), 10);
        check(mergedHist.size() == NixStoreLogic.MAX_PKG_HISTORY + 1
            && mergedHist.get(mergedHist.size() - 1).storePath.endsWith("-winc-0.2.0"),
            "mergePkgHistory deduplicates active and saved paths and appends profile gens");

        NixStoreLogic.InstalledPkg legacyIp = new NixStoreLogic.InstalledPkg("nixos-unstable", "firefox", "old",
            "/nix/store/dddddddddddddddddddddddddddddddd-firefox-162.0", Collections.emptyList(), "firefox");
        check(NixStoreLogic.isSameVersion(legacyIp, new NixStoreLogic.PkgRow("firefox", "firefox", "162.0", false, ""))
            && !NixStoreLogic.isSameVersion(legacyIp, new NixStoreLogic.PkgRow("firefox", "firefox", "163.0", false, ""))
            && NixStoreLogic.isSameVersion(ip, new NixStoreLogic.PkgRow("winc", "winc", "0.3.607", false, "")),
            "isSameVersion handles stored version and legacy storePath fallback");

        Map<String, NixStoreLogic.PkgRow> looked = NixStoreLogic.lookupAttrsInIndex(
            bytes("a\ta\t1\t0\td1\nfirefox\tfirefox\t163.0\t0\tbrowser\nz\tz\t9\t0\td2\n"),
            new java.util.HashSet<>(Arrays.asList("firefox", "missing")));
        check(looked.size() == 1 && "163.0".equals(looked.get("firefox").version), "lookupAttrsInIndex batch lookup");

        Map<String, NixStoreLogic.ProfileElem> mf2 = NixStoreLogic.parseManifestJson(
            "{\"elements\":{\"htop\":{\"active\":true,\"attrPath\":\"legacyPackages.aarch64-linux.htop\","
            + "\"url\":\"path:/nix/store/11111111111111111111111111111111-source?narHash=sha256-x\","
            + "\"storePaths\":[\"/nix/store/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee-htop-3.5.3-man\","
            + "\"/nix/store/ffffffffffffffffffffffffffffffff-htop-3.5.3\"]}},\"version\":3}");
        check(mf2.get("htop").url.startsWith("path:/nix/store/")
            && mf2.get("htop").primaryStorePath().endsWith("-htop-3.5.3"),
            "parseManifestJson captures url and primaryStorePath");

        String rfCmd = NixStoreLogic.buildRestoreFlakeCmd("nix", "path:/nix/store/11111111111111111111111111111111-source",
            "htop", true, "htop");
        check(rfCmd.contains("--offline") && rfCmd.contains("NIXPKGS_ALLOW_UNFREE=1")
            && rfCmd.indexOf("nix build") < rfCmd.indexOf("nix profile remove"),
            "buildRestoreFlakeCmd builds offline before removing old profile element");
        String spCmd = NixStoreLogic.buildInstallStorePathCmd("nix",
            "/nix/store/ffffffffffffffffffffffffffffffff-htop-3.5.3", "htop");
        check(spCmd.contains("--offline") && spCmd.contains("htop-3.5.3"), "buildInstallStorePathCmd offline");

        check("vscode".equals(NixStoreLogic.fhsBaseAttr("vscode-fhs")), "fhsBaseAttr strips -fhs");
        check("antigravity-ide".equals(NixStoreLogic.fhsBaseAttr("antigravity-ide-fhs")), "fhsBaseAttr antigravity");
        check("steam".equals(NixStoreLogic.fhsBaseAttr("steam-fhsenv")), "fhsBaseAttr strips -fhsenv");
        check(NixStoreLogic.fhsBaseAttr("typstPackages.unofficial-fhs-thesis").isEmpty(), "fhsBaseAttr ignores mid-name");
        check(NixStoreLogic.fhsBaseAttr("-fhs").isEmpty() && NixStoreLogic.fhsBaseAttr("").isEmpty(),
            "fhsBaseAttr ignores empty base");

        /* 9. Batch update classification & download size helpers */
        NixStoreLogic.SourceSpec nixosSpec = NixStoreLogic.SourceSpec.nixosUnstable();
        NixStoreLogic.SourceState nixosState = NixStoreLogic.SourceState.defaultFor("nixos-unstable");
        NixStoreLogic.InstalledPkg pkgZed = new NixStoreLogic.InstalledPkg("nixos-unstable", "zed-editor", "old1",
            "/nix/store/11111111111111111111111111111111-zed-0.180", Collections.emptyList(), "zed-editor",
            "0.180", "", "", false, Collections.emptyList());
        NixStoreLogic.InstalledPkg pkgKitty = new NixStoreLogic.InstalledPkg("nixos-unstable", "kitty", "old1",
            "/nix/store/22222222222222222222222222222222-kitty-0.40", Collections.emptyList(), "kitty",
            "0.40", "", "", false, Collections.emptyList());
        NixStoreLogic.InstalledPkg pkgGit = new NixStoreLogic.InstalledPkg("nixos-unstable", "git", "old1",
            "/nix/store/33333333333333333333333333333333-git-2.49", Collections.emptyList(), "git",
            "2.49", "", "", false, Collections.emptyList());
        NixStoreLogic.InstalledPkg pkgDowngrade = new NixStoreLogic.InstalledPkg("nixos-unstable", "firefox", "newer",
            "/nix/store/44444444444444444444444444444444-firefox-140", Collections.emptyList(), "firefox",
            "140.0", "", "", false, Collections.emptyList());
        NixStoreLogic.InstalledPkg pkgExternal = new NixStoreLogic.InstalledPkg("", "manual-pkg", "",
            "/nix/store/55555555555555555555555555555555-manual-1.0", Collections.emptyList(), "manual-pkg");

        NixStoreLogic.UpdateSummary us = NixStoreLogic.classifyUpdates(Arrays.asList(
            new NixStoreLogic.UpdateCandidate(pkgZed, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("zed-editor", "zed-editor", "0.185", false, ""), false, true),
            new NixStoreLogic.UpdateCandidate(pkgKitty, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("kitty", "kitty", "0.41", false, ""), false, true),
            new NixStoreLogic.UpdateCandidate(pkgKitty, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("kitty", "kitty", "0.41", false, ""), false, true), /* dup */
            new NixStoreLogic.UpdateCandidate(pkgGit, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("git", "git", "2.49", false, ""), true, true),
            new NixStoreLogic.UpdateCandidate(pkgDowngrade, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("firefox", "firefox", "139.0", false, ""), false, false),
            new NixStoreLogic.UpdateCandidate(pkgExternal, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("manual-pkg", "manual-pkg", "2.0", false, ""), false, true),
            null
        ));
        check(us.forwardCount() == 2
            && "kitty".equals(us.forwardUpgrades.get(0).pkg.attr)
            && "zed-editor".equals(us.forwardUpgrades.get(1).pkg.attr),
            "classifyUpdates sorts forwardUpgrades and deduplicates");
        check(us.rebuildCount() == 1 && "git".equals(us.sameVersionRebuilds.get(0).pkg.attr),
            "classifyUpdates isolates sameVersionRebuilds");
        check(us.downgradeCount() == 1 && "firefox".equals(us.downgrades.get(0).pkg.attr),
            "classifyUpdates separates downgrades and ignores unmanaged/null entries");
        check(us.hasAnyForward(), "hasAnyForward true when forward or rebuilds exist");
        NixStoreLogic.UpdateSummary onlyDown = NixStoreLogic.classifyUpdates(Collections.singletonList(
            new NixStoreLogic.UpdateCandidate(pkgDowngrade, nixosSpec, nixosState,
                new NixStoreLogic.PkgRow("firefox", "firefox", "139.0", false, ""), false, false)));
        check(!onlyDown.hasAnyForward() && onlyDown.downgradeCount() == 1,
            "hasAnyForward false when only downgrades exist");

        check(NixStoreLogic.parseFetchDownloadBytes("0.46 MiB download, 1.52 MiB unpacked") == Math.round(0.46 * 1024 * 1024),
            "parses MiB fetch summary");
        check(NixStoreLogic.parseFetchDownloadBytes("512.00 KiB download, 1.00 MiB unpacked") == 512L * 1024L,
            "parses KiB fetch summary");
        check(NixStoreLogic.parseFetchDownloadBytes("1.50 GiB download, 4.00 GiB unpacked") == Math.round(1.5 * 1024 * 1024 * 1024),
            "parses GiB fetch summary");
        check(NixStoreLogic.parseFetchDownloadBytes("256 B download") == 256L, "parses B fetch summary");
        check(NixStoreLogic.parseFetchDownloadBytes("") == -1L
            && NixStoreLogic.parseFetchDownloadBytes("not a size") == -1L
            && NixStoreLogic.parseFetchDownloadBytes(null) == -1L,
            "rejects invalid fetch summaries");
        check("0 B".equals(NixStoreLogic.formatBinaryBytes(0L))
            && "512 B".equals(NixStoreLogic.formatBinaryBytes(512L))
            && "2.5 KiB".equals(NixStoreLogic.formatBinaryBytes(2560L))
            && "10.0 MiB".equals(NixStoreLogic.formatBinaryBytes(10L * 1024L * 1024L))
            && "1.50 GiB".equals(NixStoreLogic.formatBinaryBytes(1610612736L)),
            "formatBinaryBytes formats binary units cleanly");

        /* 10. Profile priority parsing, coexistence calculation, and --priority + safe rollback commands */
        String prioManifestJson = "{\"elements\":{"
            + "\"dart\":{\"active\":true,\"attrPath\":\"legacyPackages.aarch64-linux.dart\",\"priority\":5,"
            + "\"storePaths\":[\"/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-dart-3.10.0\"]},"
            + "\"flutter347\":{\"active\":true,\"attrPath\":\"legacyPackages.aarch64-linux.flutter347\",\"priority\":4,"
            + "\"storePaths\":[\"/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.47.0\"]},"
            + "\"neg\":{\"active\":true,\"priority\":-2,"
            + "\"storePaths\":[\"/nix/store/cccccccccccccccccccccccccccccccc-neg-1.0\"]},"
            + "\"badprio\":{\"active\":true,\"priority\":null,"
            + "\"storePaths\":[\"/nix/store/dddddddddddddddddddddddddddddddd-badprio-1.0\"]}"
            + "},\"version\":3}";
        Map<String, NixStoreLogic.ProfileElem> prioMf = NixStoreLogic.parseManifestJson(prioManifestJson);
        check(prioMf.size() == 4
            && prioMf.get("dart").priority == 5
            && prioMf.get("flutter347").priority == 4
            && prioMf.get("neg").priority == -2
            && prioMf.get("badprio").priority == NixStoreLogic.DEFAULT_PROFILE_PRIORITY,
            "parseManifestJson parses signed integer priorities and defaults invalid/null to 5");

        List<NixStoreLogic.InstalledPkg> savedWithPrio = Collections.singletonList(
            new NixStoreLogic.InstalledPkg("nixos-unstable", "flutter347", NixStoreLogic.DEFAULT_REV,
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.47.0", Collections.emptyList(), "flutter347"));
        List<NixStoreLogic.InstalledPkg> mergedPrio = NixStoreLogic.mergeInstalled(savedWithPrio, prioMf);
        NixStoreLogic.InstalledPkg mFlutter347 = null, mNeg = null;
        for (NixStoreLogic.InstalledPkg p : mergedPrio) {
            if ("flutter347".equals(p.profileKey)) mFlutter347 = p;
            if ("neg".equals(p.profileKey)) mNeg = p;
        }
        check(mFlutter347 != null && mFlutter347.priority == 4
            && mNeg != null && mNeg.priority == -2,
            "mergeInstalled propagates live manifest priority to managed and external packages");

        NixCommonLogic.ProfileConflict sampleConflict = NixCommonLogic.parseProfileConflict(
            "error: An existing package already provides the following file:\n"
            + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-dart-3.10.0/bin/dart\n"
            + "This is the conflicting file from the new package:\n"
            + "  /nix/store/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee-flutter-3.50.3/bin/dart\n"
            + "To remove the existing package:\n"
            + "  nix profile remove dart\n"
            + "The conflicting packages have a priority of 5.\n"
            + "To prioritise the new package:\n"
            + "  nix profile install nixpkgs#flutter --priority 4\n"
            + "To prioritise the existing package:\n"
            + "  nix profile install nixpkgs#flutter --priority 6\n");
        check(sampleConflict != null, "sample conflict parsed");
        NixStoreLogic.ProfileElem foundElem = NixStoreLogic.findConflictingElem(sampleConflict, prioMf);
        check(foundElem != null && "dart".equals(foundElem.key), "findConflictingElem matches existing element");

        Map<String, NixStoreLogic.ProfileElem> simpleMf = new LinkedHashMap<>();
        simpleMf.put("dart", prioMf.get("dart"));
        int[] simplePrios = NixStoreLogic.computeCoexistPriorities(sampleConflict, simpleMf, "");
        check(simplePrios[0] == 4 && simplePrios[1] == 6,
            "computeCoexistPriorities matches Nix 4/6 on default-priority profile");

        Map<String, NixStoreLogic.ProfileElem> stackedMf = new LinkedHashMap<>();
        stackedMf.put("dart", prioMf.get("dart"));
        stackedMf.put("flutter347", prioMf.get("flutter347"));
        int[] stackedPrios = NixStoreLogic.computeCoexistPriorities(sampleConflict, stackedMf, "");
        check(stackedPrios[0] == 3 && stackedPrios[1] == 6,
            "computeCoexistPriorities avoids existing priority 4 by picking 3/6");

        int[] excludedPrios = NixStoreLogic.computeCoexistPriorities(sampleConflict, prioMf, "neg");
        check(excludedPrios[0] == 3 && excludedPrios[1] == 6,
            "computeCoexistPriorities excludes replaceProfileKey when computing bounds");

        String prioInst = NixStoreLogic.buildInstallCmd("nix", def.flakeRef(true), "flutter",
            false, false, null, false, null, false, "", "", 4);
        check(prioInst.contains("nix profile install --max-jobs 0 --offline --option flake-registry '' --priority 4 --profile \"$PROF\"")
            && !prioInst.contains("--priority=4"),
            "buildInstallCmd emits space-separated --priority 4");

        String negPrioInst = NixStoreLogic.buildInstallCmd("nix", def.flakeRef(true), "flutter",
            false, false, null, false, null, false, "flutter",
            "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-flutter-3.49.0", -1);
        check(negPrioInst.contains("--priority -1 --profile \"$PROF\"")
            && negPrioInst.contains("OLD_PROF=$(readlink \"$PROF\" 2>/dev/null || true)")
            && negPrioInst.contains("nix profile rollback --profile \"$PROF\""),
            "buildInstallCmd supports negative priority and rollback guard on failed replacement");

        String prioRestore = NixStoreLogic.buildRestoreFlakeCmd("nix", def.flakeRef(true), "flutter",
            false, "flutter", 6);
        check(prioRestore.contains("--priority 6 --profile \"$PROF\"")
            && prioRestore.contains("nix profile rollback --profile \"$PROF\""),
            "buildRestoreFlakeCmd emits --priority and rollback guard");

        String prioStorePath = NixStoreLogic.buildInstallStorePathCmd("nix",
            "/nix/store/ffffffffffffffffffffffffffffffff-flutter-3.50.3", "flutter", 6);
        check(prioStorePath.contains("--priority 6 --profile \"$PROF\"")
            && prioStorePath.contains("nix profile rollback --profile \"$PROF\""),
            "buildInstallStorePathCmd emits --priority and rollback guard");

        if (Files.isExecutable(Path.of("/bin/sh"))) {
            verifyReplaceRollbackShell(negPrioInst);
        }

        System.out.println("NixStoreLogicTest: ALL PASSED");
    }

    private static void verifyReplaceRollbackShell(String cmdTemplate) throws Exception {
        Path tmp = Files.createTempDirectory("oronix-profile-rb-");
        try {
            Path bin = Files.createDirectory(tmp.resolve("bin"));
            Path prof = tmp.resolve("profile");
            Path log = tmp.resolve("nix.log");
            String cmd = cmdTemplate.replace("/nix/var/nix/profiles/oronix/nix/profile", prof.toString());

            Path stub = bin.resolve("nix");
            String stubScript = "#!/bin/sh\n"
                + "echo \"$*\" >> " + log + "\n"
                + "if [ \"$1\" = \"build\" ]; then\n"
                + "  echo /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.50.3\n"
                + "  exit 0\n"
                + "fi\n"
                + "if [ \"$1\" = \"profile\" ] && [ \"$2\" = \"remove\" ]; then\n"
                + "  if [ \"${SIM_REMOVE_NOOP:-0}\" != \"1\" ]; then\n"
                + "    ln -sfn profile-2-link " + prof + "\n"
                + "  fi\n"
                + "  exit 0\n"
                + "fi\n"
                + "if [ \"$1\" = \"profile\" ] && [ \"$2\" = \"install\" ]; then\n"
                + "  exit \"${SIM_INSTALL_RC:-0}\"\n"
                + "fi\n"
                + "if [ \"$1\" = \"profile\" ] && [ \"$2\" = \"rollback\" ]; then\n"
                + "  ln -sfn profile-1-link " + prof + "\n"
                + "  exit 0\n"
                + "fi\n"
                + "exit 0\n";
            Files.write(stub, stubScript.getBytes(StandardCharsets.UTF_8));
            stub.toFile().setExecutable(true);

            /* Case A: remove advances profile, install fails with rc=42 -> rollback runs and exits 42 */
            Files.deleteIfExists(prof);
            Files.createSymbolicLink(prof, Path.of("profile-1-link"));
            Files.deleteIfExists(log);
            ProcessBuilder pbA = new ProcessBuilder("/bin/sh", "-c", cmd);
            pbA.environment().put("PATH", bin + ":" + pbA.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            pbA.environment().put("SIM_INSTALL_RC", "42");
            pbA.redirectErrorStream(true);
            Process pA = pbA.start();
            pA.getInputStream().readAllBytes();
            int rcA = pA.waitFor();
            String logA = Files.readString(log);
            check(rcA == 42 && logA.contains("profile rollback --profile " + prof)
                && "profile-1-link".equals(Files.readSymbolicLink(prof).toString()),
                "failed replace rolls back changed profile and preserves exact exit code (rc=" + rcA + ")");

            /* Case B: remove is no-op, install fails with rc=1 -> rollback MUST NOT run */
            Files.deleteIfExists(prof);
            Files.createSymbolicLink(prof, Path.of("profile-1-link"));
            Files.deleteIfExists(log);
            ProcessBuilder pbB = new ProcessBuilder("/bin/sh", "-c", cmd);
            pbB.environment().put("PATH", bin + ":" + pbB.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            pbB.environment().put("SIM_REMOVE_NOOP", "1");
            pbB.environment().put("SIM_INSTALL_RC", "1");
            pbB.redirectErrorStream(true);
            Process pB = pbB.start();
            pB.getInputStream().readAllBytes();
            int rcB = pB.waitFor();
            String logB = Files.readString(log);
            check(rcB == 1 && !logB.contains("profile rollback"),
                "failed replace skips rollback when remove did not change profile");

            /* Case C: install succeeds -> no rollback, passes --priority -1, prints storePath marker */
            Files.deleteIfExists(prof);
            Files.createSymbolicLink(prof, Path.of("profile-1-link"));
            Files.deleteIfExists(log);
            ProcessBuilder pbC = new ProcessBuilder("/bin/sh", "-c", cmd);
            pbC.environment().put("PATH", bin + ":" + pbC.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            pbC.environment().put("SIM_INSTALL_RC", "0");
            pbC.redirectErrorStream(true);
            Process pC = pbC.start();
            String outC = new String(pC.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int rcC = pC.waitFor();
            String logC = Files.readString(log);
            check(rcC == 0 && !logC.contains("profile rollback")
                && logC.contains("--priority -1")
                && outC.contains("ORONIX_STORE_PATH=/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.50.3"),
                "successful replace passes --priority -1, skips rollback, and prints store path");
        } finally {
            Files.deleteIfExists(tmp.resolve("nix.log"));
            Files.deleteIfExists(tmp.resolve("profile"));
            Files.deleteIfExists(tmp.resolve("bin/nix"));
            Files.deleteIfExists(tmp.resolve("bin"));
            Files.deleteIfExists(tmp);
        }
    }
}
