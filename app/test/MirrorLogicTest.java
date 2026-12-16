package today.honkai.lgd;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Standalone host unit test for MirrorLogic (no Android/JUnit dependencies). */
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
        check(MirrorLogic.normalizeUrl("ftp://example.com").isEmpty(), "rejects ftp");
        check(MirrorLogic.normalizeUrl("file:///etc/passwd").isEmpty(), "rejects file");
        check(MirrorLogic.normalizeUrl("https://").isEmpty(), "rejects bare scheme");
        check(MirrorLogic.normalizeUrl("https://a.com/x\nServer = evil").isEmpty(), "rejects newline");
        check(MirrorLogic.normalizeUrl("https://a.com/x #comment").isEmpty(), "rejects space/hash");
        check(MirrorLogic.normalizeUrl("https://a.com/'quote'").isEmpty(), "rejects quotes");

        /* 2. Built-in presets & lookup */
        MirrorLogic.MirrorSpec nju = MirrorLogic.find(null, "nju");
        check(nju.builtin && nju.baseUrl.equals("https://mirrors.nju.edu.cn"), "finds nju");
        check(MirrorLogic.imageDownloadUrl(nju, "archarm", "arm64-v8a")
            .equals("https://mirrors.nju.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"), "nju archarm url");
        check(MirrorLogic.nixSubstituters(nju)
            .equals("https://mirrors.nju.edu.cn/nix-channels/store https://cache.nixos.org"), "nju nix");
        check(MirrorLogic.archarmMirrorlist(nju)
            .startsWith("Server = https://mirrors.nju.edu.cn/archlinuxarm/$arch/$repo\nServer = http://mirror.archlinuxarm.org"),
            "nju mirrorlist fallback");

        MirrorLogic.MirrorSpec ali = MirrorLogic.find(null, "aliyun");
        check(ali.noNix && MirrorLogic.nixSubstituters(ali).equals("https://cache.nixos.org"),
            "aliyun falls back to official nix cache");

        MirrorLogic.MirrorSpec off = MirrorLogic.find(null, "official");
        check(MirrorLogic.imageDownloadUrl(off, "alpine", "arm64-v8a")
            .equals("https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-3.21.3-aarch64.tar.gz"),
            "official alpine");
        check(MirrorLogic.ubuntuPkgBase(off, true).equals("http://ports.ubuntu.com/ubuntu-ports"), "official ubuntu arm");
        check(MirrorLogic.ubuntuPkgBase(off, false).equals("http://archive.ubuntu.com/ubuntu"), "official ubuntu amd64");
        check(MirrorLogic.archarmMirrorlist(off).equals("Server = http://mirror.archlinuxarm.org/$arch/$repo\n"),
            "official mirrorlist single line");

        check(MirrorLogic.find(null, "nonexistent").id.equals("tuna"), "unknown id falls back to tuna");

        /* 3. Custom mirror with per-distro override */
        MirrorLogic.MirrorSpec custom = new MirrorLogic.MirrorSpec(
            "custom-lan", "LAN", "https://lan.local/m/",
            "https://arch.local/arm/", "", "https://ub.local/ports", "", "https://nix.local/store",
            false, false);
        List<MirrorLogic.MirrorSpec> list = Collections.singletonList(custom);
        MirrorLogic.MirrorSpec got = MirrorLogic.find(list, "custom-lan");
        check(!got.builtin && got.name.equals("LAN"), "finds custom mirror");
        check(MirrorLogic.archarmBase(got, true).equals("https://arch.local/arm"), "custom arch override");
        check(MirrorLogic.alpineBase(got).equals("https://lan.local/m/alpine"), "custom alpine uses baseUrl");
        check(MirrorLogic.ubuntuPkgBase(got, true).equals("https://ub.local/ports"), "custom ubuntu pkg override");
        check(MirrorLogic.nixSubstituters(got).equals("https://nix.local/store https://cache.nixos.org"), "custom nix override");

        MirrorLogic.MirrorSpec empty = new MirrorLogic.MirrorSpec("custom-empty", "Empty", "ftp://bad", false, false);
        check(!empty.hasAnyUrl(), "empty custom mirror invalid");

        /* 4. Headers */
        check(MirrorLogic.buildAcceptLanguage(Locale.SIMPLIFIED_CHINESE).equals("zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7"),
            "accept-language zh-CN");
        check(MirrorLogic.buildAcceptLanguage(Locale.US).equals("en-US,en;q=0.9"), "accept-language en-US");
        check(MirrorLogic.sanitizeHeaderValue("Mozilla/5.0\r\nX-Inject: 1").equals("Mozilla/5.0X-Inject: 1"),
            "strips CRLF from header");

        /* 5. Managed block, archlinuxcn, AUR URL */
        check(MirrorLogic.normalizeAurUrl("").equals("https://aur.archlinux.org"), "default aur url");
        check(MirrorLogic.normalizeAurUrl("https://aur.example.com/").equals("https://aur.example.com"), "custom aur url");
        check(MirrorLogic.normalizeAurUrl("ftp://bad").equals("https://aur.archlinux.org"), "invalid aur -> default");
        check(MirrorLogic.archlinuxcnBase(nju).equals("https://mirrors.nju.edu.cn/archlinuxcn"), "nju archlinuxcn");
        check(MirrorLogic.archlinuxcnBase(off).equals("https://repo.archlinuxcn.org"), "official archlinuxcn");
        check(MirrorLogic.normalizeUrl("https://example.com/repo/$arch/$repo")
            .equals("https://example.com/repo/$arch/$repo"), "keeps $arch/$repo vars");

        String blk = MirrorLogic.buildPacmanManagedBlock(nju, true);
        check(blk.equals("[archlinuxcn]\nServer = https://mirrors.nju.edu.cn/archlinuxcn/$arch"), "archlinuxcn block");
        check(MirrorLogic.buildPacmanManagedBlock(nju, false).isEmpty(), "disabled archlinuxcn empty");

        String orig = "[options]\nDisableSandbox\n\n[core]\nInclude = /etc/pacman.d/mirrorlist\n";
        String added = MirrorLogic.applyManagedBlock(orig, blk);
        check(added.startsWith("[options]\n") && added.contains(MirrorLogic.BLOCK_BEGIN) && added.contains(MirrorLogic.BLOCK_END),
            "appends managed block");
        check(MirrorLogic.applyManagedBlock(added, blk).equals(added), "idempotent managed block");
        check(MirrorLogic.hasExactManagedBlock(added, blk), "exact managed block matches");
        check(!MirrorLogic.hasExactManagedBlock(added.replace("mirrors.nju.edu.cn", "example.com"), blk),
            "detects edited managed block");
        check(!MirrorLogic.hasExactManagedBlock(orig, blk), "missing managed block is false");
        String editedBlock = added.replace("mirrors.nju.edu.cn", "example.com");
        String stripped = MirrorLogic.stripManagedMarkers(editedBlock);
        check(!stripped.contains(MirrorLogic.BLOCK_BEGIN) && !stripped.contains(MirrorLogic.BLOCK_END)
            && stripped.contains("Server = https://example.com/archlinuxcn/$arch")
            && stripped.contains("[core]"), "stripManagedMarkers keeps edited content");
        check(MirrorLogic.stripManagedMarkers(MirrorLogic.BLOCK_BEGIN + "\n" + MirrorLogic.BLOCK_END + "\n").isEmpty(),
            "stripManagedMarkers on markers-only returns empty");
        String withTail = added + "\n[user-after]\nServer = https://keep.me/$arch\n";
        String updated = MirrorLogic.applyManagedBlock(withTail, "[only]\nServer = https://o.me/$arch");
        check(updated.contains("[user-after]") && updated.contains("[only]"), "preserves user lines after block");
        String removed = MirrorLogic.applyManagedBlock(added, "");
        check(removed.equals(orig), "removing block restores original");
        String unclosed = "[core]\n" + MirrorLogic.BLOCK_BEGIN + "\n[keep-me]\n";
        check(MirrorLogic.applyManagedBlock(unclosed, "").contains("[keep-me]"), "unclosed block not dropped");

        /* 6. Config file presets, section detection & guest path normalization */
        check(MirrorLogic.hasPacmanSection("[core]\n[ArchLinuxCN]\n", "archlinuxcn"), "section match case-insensitive");
        check(!MirrorLogic.hasPacmanSection("# [archlinuxcn]\n#Server = x\n", "archlinuxcn"), "ignores commented section");
        check(MirrorLogic.normalizeGuestPath("etc/pacman.conf").equals("/etc/pacman.conf"), "prepends slash");
        check(MirrorLogic.normalizeGuestPath("/etc/../etc//pacman.d/mirrorlist").equals("/etc/pacman.d/mirrorlist"), "normalizes path");
        check(MirrorLogic.normalizeGuestPath("/../../etc/hosts").equals("/etc/hosts"), "clamps .. at root");
        check(MirrorLogic.normalizeGuestPath("/etc/").isEmpty(), "rejects trailing slash dir");
        check(MirrorLogic.normalizeGuestPath("/").isEmpty(), "rejects root dir");
        check(MirrorLogic.normalizeGuestPath("/etc/a\nb").isEmpty(), "rejects newline");
        check(MirrorLogic.baseName("/etc/pacman.d/mirrorlist").equals("mirrorlist"), "baseName");
        check(MirrorLogic.isManagedMirrorPath("archarm", "/etc/pacman.d/mirrorlist"), "arch mirrorlist managed");
        check(!MirrorLogic.isManagedMirrorPath("archarm", "/etc/pacman.conf"), "pacman.conf not mirrorlist-managed");
        check(MirrorLogic.isManagedMirrorPath("ubuntu", "/etc/apt/sources.list.d/ubuntu.sources"), "ubuntu managed");
        check(MirrorLogic.isManagedMirrorPath("nix", "/etc/nix/nix.conf"), "nix managed");
        check(MirrorLogic.defaultConfigFiles("archarm", true, false, false).size() == 3, "arch config presets");
        check(MirrorLogic.defaultConfigFiles("nix", false, false, true).size() == 2, "nix config presets before apk");
        check(MirrorLogic.defaultConfigFiles("custom", true, false, false).get(0).path.equals("/etc/pacman.conf"), "custom pacman");

        System.out.println("MirrorLogicTest: ALL PASSED");
    }
}
