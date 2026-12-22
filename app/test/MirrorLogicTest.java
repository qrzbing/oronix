package today.honkai.oronix;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Standalone host unit test for Nix-only MirrorLogic (no Android/JUnit dependencies). */
public final class MirrorLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        /* 1. URL normalization & injection safety */
        check(MirrorLogic.normalizeUrl("https://mirrors.nju.edu.cn///").equals("https://mirrors.nju.edu.cn"),
            "strips trailing slashes");
        check(MirrorLogic.normalizeUrl("  http://10.0.0.2:8080/mirror/ ").equals("http://10.0.0.2:8080/mirror"),
            "trims and keeps path/port");
        check(MirrorLogic.normalizeUrl("https://cache.example.com/store?priority=5")
            .equals("https://cache.example.com/store?priority=5"), "keeps query params");
        check(MirrorLogic.normalizeUrl("ftp://example.com").isEmpty(), "rejects ftp");
        check(MirrorLogic.normalizeUrl("file:///etc/passwd").isEmpty(), "rejects file");
        check(MirrorLogic.normalizeUrl("https://").isEmpty(), "rejects bare scheme");
        check(MirrorLogic.normalizeUrl("https://a.com/x\nServer = evil").isEmpty(), "rejects newline");
        check(MirrorLogic.normalizeUrl("https://a.com/x #comment").isEmpty(), "rejects space/hash");
        check(MirrorLogic.normalizeUrl("https://a.com/'quote'").isEmpty(), "rejects quotes");

        /* 2. Built-in presets & priority-tagged substituters */
        MirrorLogic.MirrorSpec nju = MirrorLogic.find(null, "nju");
        check(nju.builtin && nju.baseUrl.equals("https://mirrors.nju.edu.cn"), "finds nju");
        check(MirrorLogic.nixSubstituters(nju)
            .equals("https://mirrors.nju.edu.cn/nix-channels/store?priority=10 https://cache.nixos.org?priority=40"),
            "nju nix with priority");
        check(MirrorLogic.bootstrapDownloadUrl(nju, "arm64-v8a")
            .equals("https://mirrors.nju.edu.cn/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.3-aarch64.tar.gz"),
            "nju bootstrap arm64");
        check(MirrorLogic.bootstrapDownloadUrl(nju, "x86_64")
            .equals("https://mirrors.nju.edu.cn/alpine/v3.21/releases/x86_64/alpine-minirootfs-3.21.3-x86_64.tar.gz"),
            "nju bootstrap x86_64");
        check(MirrorLogic.bootstrapDownloadUrl(nju, "armeabi-v7a") == null, "rejects 32-bit abi");

        MirrorLogic.MirrorSpec off = MirrorLogic.find(null, "official");
        check(MirrorLogic.nixSubstituters(off).equals("https://cache.nixos.org?priority=40"), "official nix");
        check(MirrorLogic.bootstrapDownloadUrl(off, "arm64-v8a")
            .equals("https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.3-aarch64.tar.gz"),
            "official bootstrap");

        check(MirrorLogic.find(null, "nonexistent").id.equals("tuna"), "unknown id falls back to tuna");
        check(MirrorLogic.find(null, "aliyun").id.equals("tuna"), "removed aliyun falls back to tuna");

        /* 3. Custom mirror & existing priority preservation */
        MirrorLogic.MirrorSpec custom = new MirrorLogic.MirrorSpec(
            "custom-lan", "LAN", "https://lan.local/m/", "", "https://nix.local/store?priority=5", false);
        List<MirrorLogic.MirrorSpec> list = Collections.singletonList(custom);
        MirrorLogic.MirrorSpec got = MirrorLogic.find(list, "custom-lan");
        check(!got.builtin && got.name.equals("LAN"), "finds custom mirror");
        check(MirrorLogic.alpineBase(got).equals("https://lan.local/m/alpine"), "custom alpine uses baseUrl");
        check(MirrorLogic.nixSubstituters(got)
            .equals("https://nix.local/store?priority=5 https://cache.nixos.org?priority=40"),
            "preserves explicit priority");
        check(MirrorLogic.withPriority("https://x.local/s?foo=1", 10).equals("https://x.local/s?foo=1&priority=10"),
            "appends priority with &");
        MirrorLogic.MirrorSpec offDup = new MirrorLogic.MirrorSpec("custom-off", "Off", "", "", "https://cache.nixos.org", false);
        check(MirrorLogic.nixSubstituters(offDup).equals("https://cache.nixos.org?priority=40"),
            "does not duplicate official cache");

        MirrorLogic.MirrorSpec empty = new MirrorLogic.MirrorSpec("custom-empty", "Empty", "ftp://bad", false);
        check(!empty.hasAnyUrl(), "empty custom mirror invalid");

        /* 4. nix.conf generation & D-Bus self-include stripping */
        String conf = MirrorLogic.buildNixConf(nju);
        check(conf.contains("experimental-features = nix-command flakes\n"), "enables flakes");
        check(conf.contains("stalled-download-timeout = 20\n"), "sets stalled timeout");
        check(conf.contains("download-attempts = 3\n"), "sets download attempts");
        check(conf.contains("narinfo-cache-negative-ttl = 60\n"), "sets negative ttl");
        check(conf.contains("substituters = https://mirrors.nju.edu.cn/nix-channels/store?priority=10 https://cache.nixos.org?priority=40\n"),
            "sets prioritized substituters");
        check(conf.contains("!include /etc/nix/nix.local.conf\n"), "includes nix.local.conf");

        String dbusIn = "<busconfig>\n  <type>session</type>\n  <include ignore_missing=\"yes\">/etc/dbus-1/session.conf</include>\n</busconfig>\n";
        String dbusOut = MirrorLogic.stripDbusSelfInclude(dbusIn);
        check(!dbusOut.contains("/etc/dbus-1/session.conf") && dbusOut.contains("<type>session</type>")
            && dbusOut.endsWith("</busconfig>\n"), "strips dbus self-include");
        check(MirrorLogic.stripDbusSelfInclude("a\r\n/etc/dbus-1/session.conf\r\nb").equals("a\nb"),
            "strips CRLF self-include without trailing newline");

        /* 5. Headers */
        check(MirrorLogic.buildAcceptLanguage(Locale.SIMPLIFIED_CHINESE).equals("zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7"),
            "accept-language zh-CN");
        check(MirrorLogic.buildAcceptLanguage(Locale.US).equals("en-US,en;q=0.9"), "accept-language en-US");
        check(MirrorLogic.sanitizeHeaderValue("Mozilla/5.0\r\nX-Inject: 1").equals("Mozilla/5.0X-Inject: 1"),
            "strips CRLF from header");

        /* 6. Config file presets & guest path normalization */
        check(MirrorLogic.normalizeGuestPath("etc/nix/nix.conf").equals("/etc/nix/nix.conf"), "prepends slash");
        check(MirrorLogic.normalizeGuestPath("/etc/../etc//nix/nix.conf").equals("/etc/nix/nix.conf"), "normalizes path");
        check(MirrorLogic.normalizeGuestPath("/../../etc/hosts").equals("/etc/hosts"), "clamps .. at root");
        check(MirrorLogic.normalizeGuestPath("/etc/").isEmpty(), "rejects trailing slash dir");
        check(MirrorLogic.normalizeGuestPath("/").isEmpty(), "rejects root dir");
        check(MirrorLogic.normalizeGuestPath("/etc/a\nb").isEmpty(), "rejects newline");
        check(MirrorLogic.baseName("/etc/nix/nix.conf").equals("nix.conf"), "baseName");
        check(MirrorLogic.isManagedMirrorPath("/etc/nix/nix.conf"), "nix.conf managed");
        check(!MirrorLogic.isManagedMirrorPath("/etc/nix/nix.local.conf"), "nix.local.conf not managed");
        List<MirrorLogic.ConfigFileSpec> presets = MirrorLogic.defaultConfigFiles();
        check(presets.size() == 3 && presets.get(0).path.equals("/etc/nix/nix.conf")
            && presets.get(1).path.equals("/etc/nix/nix.local.conf")
            && presets.get(2).path.equals("/etc/oronix/flake/flake.nix"), "nix config presets");

        /* 7. GZIP magic check, default UA, shared /nix mapping, and runtime install command */
        check(MirrorLogic.isGzipHeader(new byte[]{ 0x1f, (byte) 0x8b, 0x08 }, 3), "accepts gzip magic");
        check(!MirrorLogic.isGzipHeader("<!DOCTYPE html>".getBytes(), 15), "rejects html");
        check(!MirrorLogic.isGzipHeader(new byte[]{ 0x1f }, 1), "rejects short header");
        check(!MirrorLogic.isGzipHeader(null, 0), "rejects null header");
        check(!MirrorLogic.DEFAULT_USER_AGENT.contains("Chrome") && !MirrorLogic.DEFAULT_USER_AGENT.contains("Mozilla"),
            "default UA is non-browser");
        check("".equals(MirrorLogic.mapGuestNixSubpath("/nix")), "maps /nix root");
        check("store/abc".equals(MirrorLogic.mapGuestNixSubpath("/nix/store/abc")), "maps /nix subpath");
        check(MirrorLogic.mapGuestNixSubpath("/nix2/abc") == null, "does not match /nix2");
        check(MirrorLogic.mapGuestNixSubpath("/etc/nix/nix.conf") == null, "does not match /etc/nix");
        check(MirrorLogic.nixInstanceProfilePath("nix-2").equals("/nix/var/nix/profiles/oronix/nix-2/profile"),
            "instance profile path");
        check(MirrorLogic.nixInstanceGcRootPath("nix-2", "runtime").equals("/nix/var/nix/gcroots/oronix/nix-2/runtime"),
            "instance gcroot path");
        String rtCmd = MirrorLogic.buildRuntimeInstallCmd("nix-2");
        check(rtCmd.contains("--max-jobs 1") && rtCmd.contains("path:/etc/oronix/flake#runtime")
            && rtCmd.contains("path:/etc/oronix/flake#opengl-driver")
            && rtCmd.contains("path:/etc/oronix/flake#fonts-conf")
            && rtCmd.contains("/nix/var/nix/gcroots/oronix/nix-2"), "runtime install command");

        /* 8. Nix channel URL, primary substituter, and ABI->system mapping */
        check(MirrorLogic.nixChannelUrl(nju, "nixos-unstable")
            .equals("https://mirrors.nju.edu.cn/nix-channels/nixos-unstable"), "nju channel url");
        check(MirrorLogic.nixChannelUrl(off, "nixos-unstable")
            .equals("https://channels.nixos.org/nixos-unstable"), "official channel url");
        MirrorLogic.MirrorSpec storeOnly = new MirrorLogic.MirrorSpec(
            "custom-s", "S", "", "", "https://mirror.example.org/nix-channels/store?priority=7", false);
        check(MirrorLogic.nixChannelUrl(storeOnly, "nixos-unstable")
            .equals("https://mirror.example.org/nix-channels/nixos-unstable"), "derives channel from /store");
        MirrorLogic.MirrorSpec cacheOnly = new MirrorLogic.MirrorSpec(
            "custom-c", "C", "", "", "https://attic.example.org/main", false);
        check(MirrorLogic.nixChannelUrl(cacheOnly, "nixos-unstable")
            .equals("https://channels.nixos.org/nixos-unstable"), "falls back to official channel");
        check(MirrorLogic.nixPrimarySubstituter(nju)
            .equals("https://mirrors.nju.edu.cn/nix-channels/store?priority=10"), "nju primary substituter");
        check(MirrorLogic.nixPrimarySubstituter(off).isEmpty(), "official has no separate primary");
        check(MirrorLogic.nixPrimarySubstituter(offDup).isEmpty(), "official custom has no separate primary");
        check("aarch64-linux".equals(MirrorLogic.nixSystemForAbi("arm64-v8a")), "arm64 abi");
        check("x86_64-linux".equals(MirrorLogic.nixSystemForAbi("x86_64")), "x86_64 abi");
        check(MirrorLogic.nixSystemForAbi("armeabi-v7a") == null, "32-bit abi rejected");

        /* 9. Flake template classification */
        String leg1 = "9810bf9dfd92a9f9af4364be1f41cde70f902ca5570cd8461efd3bf072f22793";
        String leg2 = "7d01361ba10407e8d467cfde641780adbb221d24c635ea083609f1c4f58d2e32";
        String curNew = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String customSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        check(MirrorLogic.isKnownFlakeTemplateSha(leg1, "") && MirrorLogic.isKnownFlakeTemplateSha(leg2, ""),
            "recognizes legacy shipped flake templates");
        check(MirrorLogic.isKnownFlakeTemplateSha(curNew, curNew), "recognizes marker-matched flake template");
        check(!MirrorLogic.isKnownFlakeTemplateSha(customSha, curNew), "does not treat custom flake as untouched");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, curNew, "", true) == MirrorLogic.FLAKE_OK,
            "matching applied flake is ok");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, "", "", true) == MirrorLogic.FLAKE_OK,
            "matching flake without applied marker avoids false positive");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, leg2, "", true) == MirrorLogic.FLAKE_NEED_REFRESH,
            "auto-updated flake with older applied marker prompts refresh");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, leg2, "", false) == MirrorLogic.FLAKE_OK,
            "no refresh prompt before runtime is installed");
        check(MirrorLogic.classifyFlakeTemplate(customSha, curNew, leg2, leg2, "", true) == MirrorLogic.FLAKE_CUSTOM_AVAILABLE,
            "custom flake with newer bundled template shows notice");
        check(MirrorLogic.classifyFlakeTemplate(customSha, curNew, curNew, leg2, "", true) == MirrorLogic.FLAKE_OK,
            "custom flake edited on current template does not nag");
        check(MirrorLogic.classifyFlakeTemplate(customSha, curNew, leg2, leg2, curNew, true) == MirrorLogic.FLAKE_OK,
            "dismissed custom template notice stays quiet");

        /* 10. Extra binary caches (Attic / Cachix) */
        check(MirrorLogic.isValidPublicKey("nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs="),
            "accepts valid cachix key");
        check(!MirrorLogic.isValidPublicKey("no-colon-key") && !MirrorLogic.isValidPublicKey("a:short")
            && !MirrorLogic.isValidPublicKey(":mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=")
            && !MirrorLogic.isValidPublicKey("bad name:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs="),
            "rejects malformed public keys");
        List<MirrorLogic.ExtraCacheSpec> extras = java.util.Arrays.asList(
            new MirrorLogic.ExtraCacheSpec("c1", "NC", "https://nix-community.cachix.org/",
                "nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=", 41, true),
            new MirrorLogic.ExtraCacheSpec("c2", "Off", "https://attic.example.org/main",
                "main:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa=", 50, false)
        );
        String ncExtra = MirrorLogic.buildNixConf(nju, extras);
        check(ncExtra.contains("extra-substituters = https://nix-community.cachix.org?priority=41\n"),
            "emits enabled extra-substituters with priority");
        check(ncExtra.contains("extra-trusted-public-keys = nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=\n"),
            "emits enabled extra-trusted-public-keys");
        check(!ncExtra.contains("attic.example.org"), "omits disabled extra cache");
        check(ncExtra.indexOf("extra-substituters") < ncExtra.indexOf("!include /etc/nix/nix.local.conf"),
            "extra caches appear before nix.local.conf include");
        check(MirrorLogic.findExtraCacheById(extras, "c1") != null
            && MirrorLogic.findExtraCacheById(extras, "none") == null, "findExtraCacheById");
        check(MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org", null) != null
            && MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org///", "c2") != null
            && MirrorLogic.findExtraCacheByUrl(extras, "https://nix-community.cachix.org", "c1") == null,
            "findExtraCacheByUrl normalizes trailing slash and honors excludeId");

        /* 10b. Built-in Honkai Cachix merge, toggle override & legacy URL deduplication */
        check(MirrorLogic.isValidPublicKey(MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey)
            && MirrorLogic.BUILTIN_HONKAI_CACHE.builtin
            && MirrorLogic.BUILTIN_HONKAI_CACHE.enabled
            && MirrorLogic.isBuiltinExtraCacheId(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && !MirrorLogic.isBuiltinExtraCacheId("c1"),
            "built-in honkai extra cache metadata");
        List<MirrorLogic.ExtraCacheSpec> mergedDefault = MirrorLogic.mergeExtraCaches(null);
        check(mergedDefault.size() == 1 && mergedDefault.get(0).id.equals(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && mergedDefault.get(0).enabled && mergedDefault.get(0).builtin,
            "empty stored caches yields enabled built-in honkai cache");
        String ncHonkai = MirrorLogic.buildNixConf(nju, mergedDefault);
        check(ncHonkai.contains("extra-substituters = https://honkai.cachix.org\n")
            && ncHonkai.contains("extra-trusted-public-keys = " + MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey + "\n"),
            "buildNixConf emits built-in honkai cache when enabled");
        List<MirrorLogic.ExtraCacheSpec> storedOv = java.util.Arrays.asList(
            new MirrorLogic.ExtraCacheSpec("legacy-id", "My Honkai", "https://honkai.cachix.org/",
                MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey, 45, false),
            new MirrorLogic.ExtraCacheSpec("c1", "NC", "https://nix-community.cachix.org",
                "nix-community.cachix.org-1:mB9FSh9qf2dCimDSUo8Zy7bkq5CX+/rkCWyvRCYg3Fs=", 41, true));
        List<MirrorLogic.ExtraCacheSpec> mergedOv = MirrorLogic.mergeExtraCaches(storedOv);
        check(mergedOv.size() == 2
            && mergedOv.get(0).id.equals(MirrorLogic.EXTRA_CACHE_ID_HONKAI)
            && mergedOv.get(0).builtin && !mergedOv.get(0).enabled && mergedOv.get(0).priority == 45
            && mergedOv.get(1).id.equals("c1") && !mergedOv.get(1).builtin,
            "mergeExtraCaches deduplicates by URL, preserves disabled toggle/priority, and appends custom caches");
        check(!MirrorLogic.buildNixConf(nju, mergedOv).contains("honkai.cachix.org"),
            "buildNixConf omits built-in honkai cache when disabled by user");

        /* 11. Guest Turnip ELF validation */
        check(MirrorLogic.validateGuestTurnipElf(new byte[]{ 'P', 'K', 3, 4 }, 4) != null,
            "rejects zip/short file");
        byte[] elf = new byte[128];
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; elf[5] = 1; elf[16] = 3; elf[18] = (byte) 183;
        byte[] glibcTag = "libc.so.6\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(glibcTag, 0, elf, 80, glibcTag.length);
        check(MirrorLogic.validateGuestTurnipElf(elf, elf.length) == null,
            "accepts aarch64 ET_DYN glibc .so");
        byte[] x86 = elf.clone(); x86[18] = 62;
        check(MirrorLogic.validateGuestTurnipElf(x86, x86.length) != null, "rejects x86_64 ELF");
        byte[] exec = elf.clone(); exec[16] = 2;
        check(MirrorLogic.validateGuestTurnipElf(exec, exec.length) != null, "rejects ET_EXEC ELF");
        byte[] bionic = new byte[128];
        System.arraycopy(elf, 0, bionic, 0, 64);
        byte[] libcTag = "libc.so\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(libcTag, 0, bionic, 70, libcTag.length);
        String bErr = MirrorLogic.validateGuestTurnipElf(bionic, bionic.length);
        check(bErr != null && bErr.contains("Android"), "rejects Android bionic libc.so");
        byte[] liblog = new byte[128];
        System.arraycopy(elf, 0, liblog, 0, 100);
        byte[] logTag = "liblog.so\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(logTag, 0, liblog, 102, logTag.length);
        check(MirrorLogic.validateGuestTurnipElf(liblog, liblog.length) != null, "rejects liblog.so");

        /* 11b. Host Android Turnip ELF validation */
        check(MirrorLogic.validateHostTurnipElf(elf, elf.length) != null, "host rejects glibc .so");
        check(MirrorLogic.validateHostTurnipElf(bionic, bionic.length) != null,
            "host rejects bionic .so without Vulkan entry symbol");
        byte[] hostOk = bionic.clone();
        byte[] hmiTag = "HMI\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(hmiTag, 0, hostOk, 90, hmiTag.length);
        check(MirrorLogic.validateHostTurnipElf(hostOk, hostOk.length) == null,
            "host accepts bionic aarch64 .so with HMI");
        byte[] hostIcd = bionic.clone();
        byte[] icdTag = "vk_icdGetInstanceProcAddr\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(icdTag, 0, hostIcd, 90, icdTag.length);
        check(MirrorLogic.validateHostTurnipElf(hostIcd, hostIcd.length) == null,
            "host accepts bionic aarch64 .so with vk_icdGetInstanceProcAddr");
        byte[] hostX86 = hostOk.clone(); hostX86[18] = 62;
        check(MirrorLogic.validateHostTurnipElf(hostX86, hostX86.length) != null, "host rejects x86_64 .so");

        /* 12. ELF64 PT_INTERP extraction */
        byte[] ie = new byte[256];
        ie[0] = 0x7f; ie[1] = 'E'; ie[2] = 'L'; ie[3] = 'F';
        ie[4] = 2; ie[5] = 1; ie[32] = 64; ie[54] = 56; ie[56] = 2;
        ie[64] = 1; /* PT_LOAD */
        ie[120] = 3; /* PT_INTERP */
        ie[128] = (byte) 176; /* p_offset */
        byte[] ip = "/nix/store/abc-glibc/lib/ld-linux-aarch64.so.1\0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ie[152] = (byte) ip.length; /* p_filesz */
        System.arraycopy(ip, 0, ie, 176, ip.length);
        check("/nix/store/abc-glibc/lib/ld-linux-aarch64.so.1".equals(MirrorLogic.readElf64Interp(ie, ie.length)),
            "reads PT_INTERP after PT_LOAD");
        check(MirrorLogic.readElf64Interp(ie, 180).isEmpty(), "rejects truncated PT_INTERP");
        check(MirrorLogic.readElf64Interp(elf, elf.length).isEmpty(), "returns empty when no phdrs");
        byte[] rel = ie.clone();
        rel[176] = 'r';
        check(MirrorLogic.readElf64Interp(rel, rel.length).isEmpty(), "rejects non-absolute PT_INTERP");

        check(MirrorLogic.readElf64Interp(rel, rel.length).isEmpty(), "rejects non-absolute PT_INTERP");

        /* 13. Turnip release asset classification, zip entry selection, digest & update checks */
        check(MirrorLogic.isZipHeader(new byte[]{ 'P', 'K', 3, 4, 0 }, 5), "zip magic");
        check(!MirrorLogic.isZipHeader(new byte[]{ 0x7f, 'E', 'L', 'F' }, 4), "elf is not zip");
        String tag = "v27.0.0-20261217";
        check("Standard".equals(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + ".zip", tag, true)), "host standard");
        check("A8xx".equals(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-A8xx.zip", tag, true)), "host A8xx");
        check(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-A8xx-Linux.zip", tag, true) == null, "host ignores linux");
        check(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-A8xx-Wayland.zip", tag, true) == null, "host ignores wayland");
        check(MirrorLogic.classifyTurnipVariant("symbols-abc.tsv.gz", tag, true) == null, "ignores symbols");
        check("Standard".equals(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-Linux.zip", tag, false)), "guest standard");
        check("8G2-OneUI".equals(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-8G2-OneUI-Linux.zip", tag, false)), "guest 8G2");
        check(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-A8xx.zip", tag, false) == null, "guest ignores host");
        check(MirrorLogic.classifyTurnipVariant("Turnip-" + tag + "-Wayland.zip", tag, false) == null, "guest ignores wayland");
        check("vulkan.ad07xx.so".equals(MirrorLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "vulkan.ad07xx.so", "other.so"), "vulkan.ad07xx.so")), "prefers meta.json libraryName");
        check("libvulkan_freedreno.so".equals(MirrorLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "")), "picks freedreno so");
        check(MirrorLogic.chooseTurnipZipEntry(Arrays.asList("../libvulkan_freedreno.so", "meta.json"), "") == null,
            "rejects zip traversal");
        check(MirrorLogic.chooseTurnipZipEntry(Arrays.asList("a.so", "b.so"), "") == null,
            "rejects ambiguous non-vulkan so pair");
        check("a".repeat(64).equals(MirrorLogic.normalizeSha256Digest("sha256:" + "A".repeat(64))), "normalizes sha256 digest");
        check(MirrorLogic.normalizeSha256Digest("sha256:short").isEmpty(), "rejects short digest");
        check("v27.0.0-20261217".equals(MirrorLogic.pickTurnipUpdateTag(
            MirrorLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261216", "A8xx", "v27.0.0-20261217", Arrays.asList("Standard", "A8xx"))),
            "detects matching variant update");
        check(MirrorLogic.pickTurnipUpdateTag(
            MirrorLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261217", "A8xx", "v27.0.0-20261217", Arrays.asList("A8xx")).isEmpty(),
            "same tag has no update");
        check(MirrorLogic.pickTurnipUpdateTag(
            MirrorLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261216", "Missing", "v27.0.0-20261217", Arrays.asList("A8xx")).isEmpty(),
            "missing variant suppresses update");
        check(MirrorLogic.pickTurnipUpdateTag(
            "", "v27.0.0-20261216", "A8xx", "v27.0.0-20261217", Arrays.asList("A8xx")).isEmpty(),
            "custom import does not auto-flag update");

        /* 14. GitHub mirror rewriting and Turnip variant recommendation */
        String ghDl = "https://github.com/The412Banner/Banners-Turnip/releases/download/v1/Turnip-v1.zip";
        check(ghDl.equals(MirrorLogic.applyGithubMirror(ghDl, "")), "empty mirror keeps url");
        check(ghDl.equals(MirrorLogic.applyGithubMirror(ghDl, "not-a-url")), "invalid mirror keeps url");
        check(("https://gh.example.com/" + ghDl).equals(MirrorLogic.applyGithubMirror(ghDl, "https://gh.example.com/")),
            "ghproxy mirror strips trailing slash");
        check(("https://gh.example.com/p/" + MirrorLogic.TURNIP_RELEASES_URL).equals(
            MirrorLogic.applyGithubMirror(MirrorLogic.TURNIP_RELEASES_URL, "https://gh.example.com/p/")),
            "ghproxy applies to api.github.com");
        check("https://example.org/a.zip".equals(MirrorLogic.applyGithubMirror("https://example.org/a.zip", "https://gh.example.com")),
            "mirror ignores non-github hosts");
        check("A8xx".equals(MirrorLogic.recommendTurnipVariant("Adreno (TM) 830", "")), "adreno 830 -> A8xx");
        check("A8xx".equals(MirrorLogic.recommendTurnipVariant("Adreno830v2", "")), "kgsl adreno 830 -> A8xx");
        check("Standard".equals(MirrorLogic.recommendTurnipVariant("Adreno (TM) 750", "")), "adreno 750 -> Standard");
        check("Standard".equals(MirrorLogic.recommendTurnipVariant("ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)", "")),
            "angle-wrapped adreno -> Standard");
        check("710-720-Test".equals(MirrorLogic.recommendTurnipVariant("Adreno (TM) 720", "")), "adreno 720 -> 710-720-Test");
        check(MirrorLogic.recommendTurnipVariant("Mali-G720-Immortalis MC12", "SM8750").isEmpty(), "mali overrides soc to empty");
        check(MirrorLogic.recommendTurnipVariant("Adreno (TM) 540", "").isEmpty(), "adreno 5xx unsupported");
        check("A8xx".equals(MirrorLogic.recommendTurnipVariant("", "SM8750P")), "soc SM8750P -> A8xx");
        check("Standard".equals(MirrorLogic.recommendTurnipVariant("", "SM8650-AB")), "soc SM8650 -> Standard");
        check("710-720-Test".equals(MirrorLogic.recommendTurnipVariant("", "SM7550")), "soc SM7550 -> 710-720-Test");
        check(MirrorLogic.recommendTurnipVariant("", "MT6991").isEmpty(), "mediatek soc -> empty");

        /* 15. ALSA PulseAudio config builder & latest legacy flake template digest */
        String alsaBoth = MirrorLogic.buildAlsaConf(
            "/root/.local/state/oronix/runtime/lib/alsa-lib/libasound_module_pcm_pulse.so",
            "/root/.local/state/oronix/runtime/lib/alsa-lib/libasound_module_ctl_pulse.so");
        check(alsaBoth.contains("pcm_type.pulse") && alsaBoth.contains("ctl_type.pulse")
            && alsaBoth.contains("pcm.!default") && alsaBoth.contains("ctl.!default")
            && alsaBoth.contains("libasound_module_pcm_pulse.so")
            && alsaBoth.contains("libasound_module_ctl_pulse.so"), "buildAlsaConf pcm+ctl");
        String alsaPcmOnly = MirrorLogic.buildAlsaConf("/path/pcm.so", "");
        check(alsaPcmOnly.contains("pcm_type.pulse") && alsaPcmOnly.contains("pcm.!default")
            && !alsaPcmOnly.contains("ctl_type.pulse") && !alsaPcmOnly.contains("ctl.!default"), "buildAlsaConf pcm only");
        check(MirrorLogic.buildAlsaConf("", "/path/ctl.so").isEmpty()
            && MirrorLogic.buildAlsaConf("/bad\"quote.so", "").isEmpty()
            && MirrorLogic.buildAlsaConf("/bad\nline.so", "").isEmpty(), "buildAlsaConf rejects invalid paths");
        check(MirrorLogic.isKnownFlakeTemplateSha("519192c37b2996e9712233f02f1cef45bb4eb43cdd5b53e14d58a14526231a33", ""),
            "recognizes previous shipped flake template");

        /* 16. Guest OS release identity, musl loader mapping, runtime tool symlink decisions & legacy flake digest */
        String prevFlakeSha = "e70fa1b31fef6d1f1e8fff3713d914ad0ba5eabc13a5ee0cdcb6050fd59f387e";
        String preMarkerFlakeSha = "f10201ecd63846840bc39c6994d6cd18db3f1611a86e2fcc791eb0bd8ff831db";
        check(MirrorLogic.isKnownFlakeTemplateSha(prevFlakeSha, ""),
            "recognizes pre-glibc.bin flake template sha");
        check(MirrorLogic.isKnownFlakeTemplateSha(preMarkerFlakeSha, ""),
            "recognizes pre-turnip-marker flake template sha");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, preMarkerFlakeSha, "", true)
            == MirrorLogic.FLAKE_NEED_REFRESH,
            "prompts runtime refresh after pre-turnip-marker flake auto-upgrade");
        check(MirrorLogic.classifyFlakeTemplate(curNew, curNew, curNew, prevFlakeSha, "", true)
            == MirrorLogic.FLAKE_NEED_REFRESH,
            "prompts runtime refresh after pre-glibc.bin flake auto-upgrade");

        String osRel = MirrorLogic.GUEST_OS_RELEASE;
        check(osRel.contains("ID=oronix\n")
            && osRel.contains("NAME=\"Oronix Linux\"\n")
            && osRel.contains("PRETTY_NAME=\"Oronix Linux\"\n")
            && osRel.contains("HOME_URL=\"https://github.com/qrzbing/oronix\"\n")
            && osRel.contains("BUG_REPORT_URL=\"https://github.com/qrzbing/oronix/issues\"\n")
            && osRel.endsWith("\n"),
            "GUEST_OS_RELEASE has Oronix identity fields");
        check(!osRel.toLowerCase(Locale.US).contains("alpine"),
            "GUEST_OS_RELEASE must not mention alpine");

        check("/lib/ld-musl-aarch64.so.1".equals(MirrorLogic.muslLoaderForAbi("arm64-v8a")), "musl loader arm64");
        check("/lib/ld-musl-x86_64.so.1".equals(MirrorLogic.muslLoaderForAbi("x86_64")), "musl loader x86_64");
        check(MirrorLogic.muslLoaderForAbi("armeabi-v7a") == null && MirrorLogic.muslLoaderForAbi(null) == null,
            "musl loader unsupported abi");

        String rtPrefix = "/root/.local/state/oronix/runtime/";
        String rtLdd = rtPrefix + "bin/ldd";
        String rtBash = rtPrefix + "bin/bash";
        String muslA64 = "/lib/ld-musl-aarch64.so.1";
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, false, null, false, true, muslA64)),
            "ldd creates symlink when runtime ldd present and missing");
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, "../../lib/ld-musl-aarch64.so.1", false, true, muslA64)),
            "ldd replaces musl symlink when runtime ldd present");
        check(rtLdd.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, null, false, true, muslA64)),
            "ldd replaces Alpine wrapper script when runtime ldd present");
        check(MirrorLogic.chooseRuntimeToolLink(
            true, rtLdd, rtPrefix, true, rtLdd, false, true, muslA64) == null,
            "ldd no-op when already pointing to runtime ldd");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, "../../lib/ld-musl-aarch64.so.1", false, true, muslA64) == null,
            "ldd keeps valid Stage-0 musl symlink before Stage-1");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, null, false, true, muslA64) == null,
            "ldd keeps Stage-0 regular script before Stage-1");
        check(muslA64.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, rtLdd, true, true, muslA64)),
            "ldd restores musl loader when runtime ldd disappears");
        check("".equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, true, rtLdd, true, false, muslA64)),
            "ldd removes dangling runtime symlink when no musl loader");
        check(muslA64.equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, false, null, false, true, muslA64)),
            "ldd restores musl loader when missing and musl loader exists");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtLdd, rtPrefix, false, null, false, false, muslA64) == null,
            "ldd no-op when missing and no fallback exists");

        check(rtBash.equals(MirrorLogic.chooseRuntimeToolLink(
            true, rtBash, rtPrefix, true, "/bin/busybox", false, true, "/bin/busybox")),
            "sh points to runtime bash when present");
        check(MirrorLogic.chooseRuntimeToolLink(
            true, rtBash, rtPrefix, true, rtBash, false, true, "/bin/busybox") == null,
            "sh no-op when already pointing to runtime bash");
        check("/bin/busybox".equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, true, rtBash, true, true, "/bin/busybox")),
            "sh falls back to busybox when runtime bash disappears");
        check("/bin/busybox".equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, false, null, false, true, "/bin/busybox")),
            "sh falls back to busybox when missing");
        check("/bin/busybox".equals(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, true, "/usr/bin/deleted-sh", true, true, "/bin/busybox")),
            "sh falls back to busybox when dangling non-runtime symlink");
        check(MirrorLogic.chooseRuntimeToolLink(
            false, rtBash, rtPrefix, true, "busybox", false, true, "/bin/busybox") == null,
            "sh keeps valid Stage-0 busybox symlink before Stage-1");

        System.out.println("MirrorLogicTest: ALL PASSED");
    }
}
