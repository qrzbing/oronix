package today.honkai.lgd;

import java.util.List;

/** Standalone host unit test for PackageLogic (no Android/JUnit dependencies). */
public final class PackageLogicTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void checkThrows(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) {
        /* 1. Backend detection */
        PackageLogic.Backend b = PackageLogic.detectBackend("/usr/bin/pacman"::equals);
        check(b != null && "pacman".equals(b.id()), "detects pacman");
        check(PackageLogic.detectBackend(p -> false) == null, "returns null when missing");

        /* 2. Package name validation (injection defense) */
        check(PackageLogic.isValidPkgName("firefox"), "simple name");
        check(PackageLogic.isValidPkgName("gtk+3.0_foo@bar-1"), "allowed alpm chars");
        check(!PackageLogic.isValidPkgName(""), "empty rejected");
        check(!PackageLogic.isValidPkgName(null), "null rejected");
        check(!PackageLogic.isValidPkgName("-Syu"), "leading dash rejected");
        check(!PackageLogic.isValidPkgName(".hidden"), "leading dot rejected");
        check(!PackageLogic.isValidPkgName("foo;id"), "semicolon rejected");
        check(!PackageLogic.isValidPkgName("foo$(id)"), "subshell rejected");
        check(!PackageLogic.isValidPkgName("foo bar"), "space rejected");
        check(!PackageLogic.isValidPkgName("extra/firefox"), "slash rejected");
        checkThrows(() -> b.installCmd("bad;rm", true), "installCmd rejects bad name");
        checkThrows(() -> b.removeCmd("--force"), "removeCmd rejects option");
        checkThrows(() -> b.infoCmd("a|b"), "infoCmd rejects pipe");

        /* 3. Query sanitization and command building */
        check(PackageLogic.sanitizeSearchQuery("  web \t\n browser  ").equals("web browser"), "collapses whitespace");
        check(PackageLogic.sanitizeSearchQuery("\0\r\n").isEmpty(), "strips control-only query");
        check(b.searchCmd("   ").isEmpty(), "blank search returns empty cmd");
        check(b.searchCmd("web browser").equals("pacman --color=never -Ss -- 'web' 'browser'"), "multi-token search");
        check(b.searchCmd("a';id").equals("pacman --color=never -Ss -- 'a'\\'';id'"), "quotes single quote");
        check(b.installCmd("vim", true).equals("pacman -Syu --needed -- 'vim'"), "upgrade install");
        check(b.installCmd("vim", false).equals("pacman -S --needed -- 'vim'"), "plain install");
        check(b.removeCmd("vim").equals("pacman -Rns -- 'vim'"), "remove cmd");
        check(b.syncDbCmd().equals("pacman -Syyu"), "sync cmd forces refresh");

        /* 4. Query marker extraction */
        String raw = "Welcome banner\n" + PackageLogic.QUERY_MARKER + "\nextra/vim 9.1-1\n    Editor\n";
        check(PackageLogic.extractQueryBody(raw).equals("extra/vim 9.1-1\n    Editor\n"), "strips profile banner");
        check(PackageLogic.extractQueryBody("plain").equals("plain"), "passes through without marker");

        /* 5. pacman -Ss parsing */
        String sample = ""
            + "warning: database file for 'custom' does not exist (use '-Sy' to download)\n"
            + "extra/firefox 133.0-1\n"
            + "    Fast, Private & Safe Web Browser\n"
            + "extra/vim 9.1.0-1 (editors base) [installed]\n"
            + "    Vi Improved, a highly configurable\n"
            + "    text editor\n"
            + "archlinuxcn/visual-studio-code-bin 1.95-2 [installed: 1.94-1]\n"
            + "    Visual Studio Code\n"
            + "extra/empty-desc 1.0-1\n"
            + "error: config file /etc/pacman.conf line 1\n"
            + "/usr/bin/ignore 1.0\n"
            + ":: Synchronizing package databases...\n";
        List<PackageLogic.PkgEntry> list = b.parseSearch(sample);
        check(list.size() == 4, "parsed 4 entries, got " + list.size());

        PackageLogic.PkgEntry e0 = list.get(0);
        check(e0.repo.equals("extra") && e0.name.equals("firefox") && e0.version.equals("133.0-1"), "e0 header");
        check(e0.description.equals("Fast, Private & Safe Web Browser"), "e0 desc");
        check(!e0.installed && !e0.isOutdated() && e0.groups.isEmpty(), "e0 flags");

        PackageLogic.PkgEntry e1 = list.get(1);
        check(e1.installed && !e1.isOutdated() && e1.groups.equals("editors base"), "e1 groups+installed");
        check(e1.description.equals("Vi Improved, a highly configurable text editor"), "e1 multiline desc");

        PackageLogic.PkgEntry e2 = list.get(2);
        check(e2.installed && e2.isOutdated() && e2.installedVersion.equals("1.94-1"), "e2 outdated");
        check(e2.repo.equals("archlinuxcn"), "e2 custom repo");

        PackageLogic.PkgEntry e3 = list.get(3);
        check(e3.name.equals("empty-desc") && e3.description.isEmpty(), "e3 empty desc");

        String diag = PackageLogic.extractDiagnostics(sample);
        check(diag.contains("warning:") && diag.contains("error:"), "extracts diagnostics");

        /* 6. pacman -Qe parsing */
        String qSample = "base 3-2\nfirefox 133.0-1\r\nwarning: stray line\n-bad 1.0\n";
        List<PackageLogic.PkgEntry> inst = b.parseInstalled(qSample);
        check(inst.size() == 2, "parsed 2 installed, got " + inst.size());
        check(inst.get(0).name.equals("base") && inst.get(0).installed && !inst.get(0).isOutdated(), "inst 0");
        check(inst.get(1).name.equals("firefox") && inst.get(1).version.equals("133.0-1"), "inst 1");

        /* 7. AUR URL & build script */
        check(PackageLogic.aurSearchUrl("   ").isEmpty(), "blank aur search");
        check(PackageLogic.aurSearchUrl("win compose")
            .equals("https://aur.archlinux.org/rpc/v5/search/win%20compose"), "aur search encodes space as %20");
        check(PackageLogic.aurInfoUrl("gtk+3")
            .equals("https://aur.archlinux.org/rpc/v5/info?arg[]=gtk%2B3"), "aur info encodes plus");
        checkThrows(() -> PackageLogic.aurInfoUrl("bad;id"), "aurInfoUrl rejects bad name");
        checkThrows(() -> PackageLogic.aurInstallCmd("bad;id", "ok"), "aurInstallCmd rejects bad pkg");
        checkThrows(() -> PackageLogic.aurInstallCmd("ok", "../evil"), "aurInstallCmd rejects bad pkgBase");
        String aurScript = PackageLogic.aurInstallCmd("yay-bin", "yay-bin");
        check(aurScript.contains("https://aur.archlinux.org/yay-bin.git"), "clones AUR repo");
        check(aurScript.contains("setpriv --reuid=1000"), "drops to uid 1000 for makepkg");
        check(aurScript.contains("fakeroot -- true"), "probes fakeroot before shim");
        check(aurScript.contains("pacman -U -- \"$@\""), "installs built packages as root");
        check(PackageLogic.aurSearchUrl("https://aur.proxy.local/", "vim")
            .equals("https://aur.proxy.local/rpc/v5/search/vim"), "custom aur search url");
        check(PackageLogic.aurInfoUrl("https://aur.proxy.local", "vim")
            .equals("https://aur.proxy.local/rpc/v5/info?arg[]=vim"), "custom aur info url");
        check(PackageLogic.aurInstallCmd("https://aur.proxy.local", "vim", "vim")
            .contains("https://aur.proxy.local/vim.git"), "custom aur clone url");

        /* 8. Source sync commands */
        check(PackageLogic.syncSourcesCmd("archarm", false).equals("pacman -Syyu"), "arch sync forces refresh");
        String cnSync = PackageLogic.syncSourcesCmd("archarm", true);
        check(cnSync.contains("archlinuxcn-keyring") && cnSync.contains("archlinux-keyring")
            && cnSync.contains("farseerfc@archlinux.org") && cnSync.contains("-Syyu"), "arch sync with archlinuxcn keyring");
        check(aurScript.contains("pacman -Syu --needed base-devel git"), "aur syncs before installing build tools");
        check(PackageLogic.syncSourcesCmd("ubuntu", false).equals("apt-get update"), "ubuntu sync");
        check(PackageLogic.syncSourcesCmd("alpine", false).equals("apk update"), "alpine sync");
        check(PackageLogic.syncSourcesCmd("nix", false).isEmpty(), "nix sync empty");

        System.out.println("PackageLogicTest: ALL PASSED");
    }
}
