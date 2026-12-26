package today.honkai.oronix.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import today.honkai.oronix.I18n;

public final class GuestConfigLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        I18n.initFromDirectory(new File("build/i18n-assets/i18n"), "en", Locale.US);

        /* 1. Compat profile builder */
        String profBoth = GuestConfigLogic.buildCompatProfile(true, true);
        check(profBoth.contains("export GLYCIN_DISABLE_SANDBOX=i-know-the-risks"), "profile glycin");
        check(profBoth.contains("export MOZ_DISABLE_CONTENT_SANDBOX=1"), "profile moz content");
        check(profBoth.contains("export MOZ_DISABLE_GPU_SANDBOX=1"), "profile moz gpu");
        check(profBoth.contains("export ELECTRON_DISABLE_SANDBOX=1"), "profile electron sandbox");
        check(profBoth.contains("export QTWEBENGINE_DISABLE_SANDBOX=1"), "profile qtwebengine sandbox");
        check(profBoth.contains("export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1"), "profile webkit sandbox");
        check(profBoth.contains("export ORONIX_NO_SANDBOX=1"), "profile oronix no-sandbox");
        check(GuestConfigLogic.buildCompatProfile(false, false).isEmpty(), "profile empty when both off");
        check(!GuestConfigLogic.buildCompatProfile(true, false).contains("MOZ_DISABLE"), "profile glycin only");
        check(!GuestConfigLogic.buildCompatProfile(true, false).contains("ELECTRON_DISABLE_SANDBOX"), "profile no electron when off");
        check(!GuestConfigLogic.buildCompatProfile(true, false).contains("ORONIX_NO_SANDBOX"), "profile no oronix no-sandbox when off");
        check(!profBoth.contains("APPIMAGE_EXTRACT_AND_RUN"), "compat profile does not tie APPIMAGE_EXTRACT_AND_RUN to sandbox toggles");

        /* 2. Symlink resolution clamped inside rootfs & loop protection */
        Map<String, String> links = new HashMap<>();
        links.put("/root/.nix-profile", "/nix/var/nix/profiles/per-user/root/profile");
        links.put("/nix/var/nix/profiles/per-user/root/profile/share/applications/a.desktop",
            "../../../../../../../../../nix/store/hash-a/share/applications/a.desktop");
        links.put("/nix/store/hash-a/share/applications/b.desktop",
            "/nix/store/hash-b/share/applications/b.desktop");
        links.put("/loop-a", "/loop-b");
        links.put("/loop-b", "/loop-a");
        links.put("/escape", "../../../../etc/passwd");

        String r1 = GuestConfigLogic.resolveVirtualPath("/root/.nix-profile/share/applications/a.desktop", links::get);
        check("/nix/store/hash-a/share/applications/a.desktop".equals(r1), "nix symlink: " + r1);
        String r1b = GuestConfigLogic.resolveVirtualPath("/nix/store/hash-a/share/applications/b.desktop", links::get);
        check("/nix/store/hash-b/share/applications/b.desktop".equals(r1b), "nix abs symlink: " + r1b);
        check(GuestConfigLogic.resolveVirtualPath("/loop-a", links::get) == null, "loop detected");
        String r3 = GuestConfigLogic.resolveVirtualPath("/escape", links::get);
        check("/etc/passwd".equals(r3), "clamped to virtual root: " + r3);

        /* Multi-hop guest symlink resolution for aligned /bin/sh and /usr/bin/ldd */
        Map<String, String> guestLinks = new HashMap<>();
        guestLinks.put("/bin/sh", "/root/.local/state/oronix/runtime/bin/bash");
        guestLinks.put("/usr/bin/ldd", "/root/.local/state/oronix/runtime/bin/ldd");
        guestLinks.put("/root/.local/state/oronix/runtime", "/nix/var/nix/gcroots/oronix/nix/runtime");
        guestLinks.put("/nix/var/nix/gcroots/oronix/nix/runtime", "/nix/store/aaa-oronix-runtime");
        guestLinks.put("/nix/store/aaa-oronix-runtime/bin/bash", "/nix/store/bbb-bash/bin/bash");
        guestLinks.put("/nix/store/aaa-oronix-runtime/bin/ldd", "/nix/store/ccc-glibc-bin/bin/ldd");
        check("/nix/store/bbb-bash/bin/bash".equals(GuestConfigLogic.resolveVirtualPath("/bin/sh", guestLinks::get)),
            "resolves multi-hop /bin/sh symlink into /nix/store");
        check("/nix/store/ccc-glibc-bin/bin/ldd".equals(GuestConfigLogic.resolveVirtualPath("/usr/bin/ldd", guestLinks::get)),
            "resolves multi-hop /usr/bin/ldd symlink into /nix/store");
        guestLinks.put("/bin/sh", "busybox");
        guestLinks.put("/usr/bin/ldd", "../../lib/ld-musl-aarch64.so.1");
        check("/bin/busybox".equals(GuestConfigLogic.resolveVirtualPath("/bin/sh", guestLinks::get)),
            "resolves relative Stage-0 /bin/sh -> busybox");
        check("/lib/ld-musl-aarch64.so.1".equals(GuestConfigLogic.resolveVirtualPath("/usr/bin/ldd", guestLinks::get)),
            "resolves relative Stage-0 /usr/bin/ldd -> musl loader");

        /* 3. Locale (LANG) sanitization and profile builder */
        check(GuestConfigLogic.sanitizeLang("zh_CN.UTF-8").equals("zh_CN.UTF-8"), "valid zh_CN.UTF-8");
        check(GuestConfigLogic.sanitizeLang("  LANG=C.UTF-8 ").equals("C.UTF-8"), "strips LANG= prefix");
        check(GuestConfigLogic.sanitizeLang("sr_RS@latin").equals("sr_RS@latin"), "allows @modifier");
        check(GuestConfigLogic.sanitizeLang("").isEmpty() && GuestConfigLogic.sanitizeLang(null).isEmpty(), "empty lang");
        check(GuestConfigLogic.sanitizeLang("zh_CN;id").isEmpty() && GuestConfigLogic.sanitizeLang("a b").isEmpty()
            && GuestConfigLogic.sanitizeLang("1bad").isEmpty() && GuestConfigLogic.sanitizeLang("a'b").isEmpty(),
            "rejects unsafe lang values");
        check(GuestConfigLogic.buildLocaleProfile("zh_CN.UTF-8").equals("export LANG='zh_CN.UTF-8'\n"), "locale profile");
        check(GuestConfigLogic.buildLocaleProfile("bad;cmd").isEmpty(), "invalid locale profile empty");
        String defLoc = GuestConfigLogic.buildDefaultLocaleProfile("/root/.local/state/oronix/runtime");
        check(defLoc.contains("export LANG='en_US.UTF-8'") && defLoc.contains("export LANG='C.UTF-8'")
            && defLoc.contains("locale-archive"), "default locale profile uses en_US.UTF-8 with C.UTF-8 fallback");

        /* 4. Username sanitization and passwd/group entry upsert */
        check("user".equals(GuestConfigLogic.sanitizeUsername("user")), "default user valid");
        check("alice_1-2".equals(GuestConfigLogic.sanitizeUsername("  alice_1-2 ")), "trims valid username");
        check("_dev".equals(GuestConfigLogic.sanitizeUsername("_dev")), "leading underscore valid");
        check(GuestConfigLogic.sanitizeUsername("root").isEmpty()
            && GuestConfigLogic.sanitizeUsername("nobody").isEmpty()
            && GuestConfigLogic.sanitizeUsername("users").isEmpty()
            && GuestConfigLogic.sanitizeUsername("1bad").isEmpty()
            && GuestConfigLogic.sanitizeUsername("Alice").isEmpty()
            && GuestConfigLogic.sanitizeUsername("a/b").isEmpty()
            && GuestConfigLogic.sanitizeUsername("a:b").isEmpty()
            && GuestConfigLogic.sanitizeUsername("").isEmpty()
            && GuestConfigLogic.sanitizeUsername(null).isEmpty()
            && GuestConfigLogic.sanitizeUsername("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").isEmpty(),
            "rejects reserved, empty, malformed, and >32-char usernames");
        String pw0 = "root:x:0:0:root:/root:/bin/sh\nnobody:x:65534:65534:nobody:/:/sbin/nologin\n";
        String pw1 = GuestConfigLogic.upsertIdEntry(pw0, "user", 10234, "user:x:10234:10234::/home/user:/bin/bash");
        check(pw1 != null && pw1.equals(pw0 + "user:x:10234:10234::/home/user:/bin/bash\n"), "append new user");
        String pw2 = GuestConfigLogic.upsertIdEntry(pw1, "alice", 10234, "alice:x:10234:10234::/home/alice:/bin/bash");
        check(pw2 != null && pw2.equals(pw0 + "alice:x:10234:10234::/home/alice:/bin/bash\n"), "rename replaces matching UID");
        String pw3 = GuestConfigLogic.upsertIdEntry(pw2, "alice", 10287, "alice:x:10287:10287::/home/alice:/bin/zsh");
        check(pw3 != null && pw3.equals(pw0 + "alice:x:10287:10287::/home/alice:/bin/zsh\n"), "updates app-UID after reinstall");
        check(GuestConfigLogic.upsertIdEntry(pw3, "nobody", 10287, "nobody:x:10287:10287::/home/nobody:/bin/sh") == null,
            "rejects conflict with system UID even after replacing UID line");
        String pwCustom = "user:x:10234:10234::/home/user:/bin/sh\nmyservice:x:500:500::/:/sbin/nologin\n";
        check(GuestConfigLogic.upsertIdEntry(pwCustom, "myservice", 10234, "myservice:x:10234:10234::/home/myservice:/bin/sh") == null,
            "rejects conflict with custom low-UID entry");
        check(GuestConfigLogic.upsertIdEntry("", "user", 0, "user:x:0:0::/home/user:/bin/sh") == null, "rejects uid 0");
        check("user:x:10234:\n".equals(GuestConfigLogic.upsertIdEntry("", "user", 10234, "user:x:10234:")), "append on empty group");

        /* 5. Timezone sync helpers */
        check("Asia/Shanghai".equals(GuestConfigLogic.sanitizeTimezone("  Asia/Shanghai "))
            && "UTC".equals(GuestConfigLogic.sanitizeTimezone("UTC"))
            && "Etc/GMT+8".equals(GuestConfigLogic.sanitizeTimezone("Etc/GMT+8"))
            && "America/Argentina/Buenos_Aires".equals(GuestConfigLogic.sanitizeTimezone("America/Argentina/Buenos_Aires")),
            "valid IANA timezone IDs");
        check(GuestConfigLogic.sanitizeTimezone("").isEmpty()
            && GuestConfigLogic.sanitizeTimezone(null).isEmpty()
            && GuestConfigLogic.sanitizeTimezone("../etc/passwd").isEmpty()
            && GuestConfigLogic.sanitizeTimezone("Asia/..").isEmpty()
            && GuestConfigLogic.sanitizeTimezone("/Asia/Shanghai").isEmpty()
            && GuestConfigLogic.sanitizeTimezone("Asia/Shanghai;id").isEmpty()
            && GuestConfigLogic.sanitizeTimezone("GMT+08:00").isEmpty(),
            "rejects unsafe or non-IANA timezone IDs");
        check("UTC0".equals(GuestConfigLogic.posixTzForOffsetMs(0)), "UTC offset");
        check("<+08>-8".equals(GuestConfigLogic.posixTzForOffsetMs(8 * 3600 * 1000)), "UTC+8 posix tz");
        check("<-05>5".equals(GuestConfigLogic.posixTzForOffsetMs(-5 * 3600 * 1000)), "UTC-5 posix tz");
        check("<+0530>-5:30".equals(GuestConfigLogic.posixTzForOffsetMs((5 * 60 + 30) * 60 * 1000)), "UTC+5:30 posix tz");
        check("<-0330>3:30".equals(GuestConfigLogic.posixTzForOffsetMs(-(3 * 60 + 30) * 60 * 1000)), "UTC-3:30 posix tz");
        check("<+0545>-5:45".equals(GuestConfigLogic.posixTzForOffsetMs((5 * 60 + 45) * 60 * 1000)), "UTC+5:45 posix tz");
        check("UTC0".equals(GuestConfigLogic.posixTzForOffsetMs(30 * 3600 * 1000)), "out-of-range offset -> UTC0");
        check("export TZ='Asia/Shanghai'\nexport TZDIR='/usr/share/zoneinfo'\n".equals(
            GuestConfigLogic.buildTimezoneProfile("Asia/Shanghai", "/usr/share/zoneinfo")), "iana tz profile");
        check("export TZ='<+08>-8'\n".equals(GuestConfigLogic.buildTimezoneProfile("<+08>-8", "")), "posix tz profile");
        check(GuestConfigLogic.buildTimezoneProfile("bad\nline", "").isEmpty(), "rejects newline tz");

        /* 6. External storage bind detection */
        check(GuestConfigLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/0:/mnt/sdcard", "/system/fonts:/usr/share/fonts/android" },
            "/storage/emulated/0"), "default sdcard bind detected");
        check(GuestConfigLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/0/Download:/mnt/dl" },
            "/storage/emulated/0"), "external storage subdir detected");
        check(GuestConfigLogic.usesExternalStorageBind(
            new String[]{ "/sdcard/Documents:/mnt/docs" },
            "/storage/emulated/0"), "/sdcard alias detected");
        check(!GuestConfigLogic.usesExternalStorageBind(
            new String[]{ "/system/fonts:/usr/share/fonts/android" },
            "/storage/emulated/0"), "fonts-only bind does not need all-files access");
        check(!GuestConfigLogic.usesExternalStorageBind(
            new String[]{ "/storage/emulated/00:/mnt/other" },
            "/storage/emulated/0"), "prefix boundary respected");

        /* 7. Managed XDG applications.menu & XDG_CONFIG_DIRS profile helpers */
        String menuXml = GuestConfigLogic.DEFAULT_APPLICATIONS_MENU_XML;
        String marker = GuestConfigLogic.MANAGED_MENU_MARKER;
        check(GuestConfigLogic.shouldWriteManagedFile(null, menuXml, marker),
            "missing applications.menu should be written");
        check(GuestConfigLogic.shouldWriteManagedFile(marker + "\n<Menu/>", menuXml, marker),
            "outdated Oronix-managed menu should be updated");
        check(!GuestConfigLogic.shouldWriteManagedFile(menuXml, menuXml, marker),
            "unchanged Oronix-managed menu must not rewrite or drop cache");
        check(!GuestConfigLogic.shouldWriteManagedFile("<Menu><Name>Custom</Name></Menu>", menuXml, marker),
            "user or distro menu without marker must never be overwritten");
        check(!GuestConfigLogic.shouldWriteManagedFile("", menuXml, marker),
            "empty unmanaged menu must not be overwritten");
        check(menuXml.contains("<!DOCTYPE Menu PUBLIC \"-//freedesktop//DTD Menu 1.0//EN\"")
            && menuXml.contains(marker)
            && menuXml.contains("<Name>Applications</Name>")
            && menuXml.contains("<DefaultAppDirs/>")
            && menuXml.contains("<DefaultDirectoryDirs/>")
            && menuXml.contains("<DefaultMergeDirs/>")
            && menuXml.contains("<Category>Development</Category>")
            && menuXml.contains("<Category>Game</Category>")
            && menuXml.contains("<Category>Graphics</Category>")
            && menuXml.contains("<Category>Network</Category>")
            && menuXml.contains("<Category>AudioVideo</Category>")
            && menuXml.contains("<Category>Office</Category>")
            && menuXml.contains("<Category>System</Category>")
            && menuXml.contains("<Category>Utility</Category>")
            && menuXml.contains("<OnlyUnallocated/>")
            && menuXml.contains("<All/>"),
            "applications.menu has Freedesktop 1.0 structure and catch-all");
        check(countSubstr(menuXml, "<Menu>") == countSubstr(menuXml, "</Menu>"),
            "applications.menu <Menu> tags balanced");

        String xdgCfgProf = GuestConfigLogic.buildXdgConfigDirsProfile("/root/.local/state/oronix/runtime");
        check(xdgCfgProf.contains("/root/.nix-profile/etc/xdg")
            && xdgCfgProf.contains("/root/.local/state/oronix/runtime/etc/xdg")
            && xdgCfgProf.contains("/nix/var/nix/profiles/default/etc/xdg")
            && xdgCfgProf.contains("/etc/xdg")
            && xdgCfgProf.contains("export XDG_CONFIG_DIRS="),
            "XDG_CONFIG_DIRS profile exports Nix and /etc/xdg paths");
        if (new File("/bin/sh").canExecute()) {
            String expectedDefault = "/root/.nix-profile/etc/xdg:/root/.local/state/oronix/runtime/etc/xdg"
                + ":/nix/var/nix/profiles/default/etc/xdg:/etc/xdg";
            check(expectedDefault.equals(evalXdgConfigDirs(null, xdgCfgProf)),
                "unset XDG_CONFIG_DIRS gets full default list");
            check(("/custom/xdg:" + expectedDefault).equals(evalXdgConfigDirs("/custom/xdg", xdgCfgProf)),
                "existing XDG_CONFIG_DIRS preserved before defaults");
            check(expectedDefault.equals(evalXdgConfigDirs(null, xdgCfgProf + xdgCfgProf)),
                "sourcing twice does not duplicate XDG_CONFIG_DIRS entries");
            String keptEtc = evalXdgConfigDirs("/custom/xdg:/etc/xdg", xdgCfgProf);
            check(keptEtc.startsWith("/custom/xdg:/etc/xdg:")
                && countSubstr(":" + keptEtc + ":", ":/etc/xdg:") == 1,
                "pre-existing /etc/xdg preserved without duplication: " + keptEtc);
        }

        /* 8. Structured bind mounts, proxy spec, and VK_DRIVER_FILES validation */
        List<GuestConfigLogic.BindEntry> binds = GuestConfigLogic.parseBindEntries(
            "# comment\n\n/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android\nbadline\n/a:relative\n");
        check(binds.size() == 2, "parsed 2 valid bind entries: " + binds.size());
        check("/storage/emulated/0".equals(binds.get(0).host) && "/mnt/sdcard".equals(binds.get(0).guest), "bind 0");
        check("/system/fonts".equals(binds.get(1).host) && "/usr/share/fonts/android".equals(binds.get(1).guest), "bind 1");
        check("/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android".equals(
            GuestConfigLogic.formatBindEntries(binds)), "format binds");
        check(GuestConfigLogic.containsBind(binds, "/storage/emulated/0/", "/mnt/sdcard/"), "containsBind ignores trailing slash");
        check(!GuestConfigLogic.containsBind(binds, "/storage/emulated/0/Download", "/mnt/downloads"), "containsBind false");
        check(GuestConfigLogic.validateBindPair("/storage/emulated/0/Download", "/mnt/downloads") == null, "valid bind pair");
        check(GuestConfigLogic.validateBindPair("", "/mnt/a") != null, "empty host rejected");
        check(GuestConfigLogic.validateBindPair("relative", "/mnt/a") != null, "relative host rejected");
        check(GuestConfigLogic.validateBindPair("/a:b", "/mnt/a") != null, "colon in host rejected");
        check(GuestConfigLogic.validateBindPair("/a", "mnt/a") != null, "relative guest rejected");
        check(GuestConfigLogic.validateBindPair("/a", "/") != null, "root guest rejected");
        GuestConfigLogic.BindValidationError hostErr = GuestConfigLogic.validateBindPairDetailed("", "/mnt/a");
        check(hostErr != null && hostErr.hostField, "host error sets hostField=true");
        GuestConfigLogic.BindValidationError guestErr = GuestConfigLogic.validateBindPairDetailed("/a", "/");
        check(guestErr != null && !guestErr.hostField, "guest error sets hostField=false");
        check(GuestConfigLogic.MAX_BINDS == 128 && GuestConfigLogic.RESERVED_SYSTEM_BINDS == 24
            && GuestConfigLogic.MAX_USER_BINDS == 104, "bind limits 128/24/104");

        List<String> sysBinds = Arrays.asList(
            "/data/nix:/nix",
            "/cache/rt:/run/user/0",
            "/cache/wl/wayland-0:/run/user/0/wayland-0",
            "/cache/wl/pulse-cookie:/run/user/0/pulse-cookie",
            "/lib/libzinkkopper.so:" + GuestConfigLogic.ZINK_SHIM_GUEST
        );
        List<String> manyUser = new ArrayList<>();
        manyUser.add("/dup/nix:/nix/");
        manyUser.add("/dup/rt:/run/user/0");
        manyUser.add("/bad/root:/");
        for (int i = 0; i < 140; i++) manyUser.add("/host/d" + i + ":/mnt/d" + i);
        String[] merged = GuestConfigLogic.mergeBinds(sysBinds, manyUser.toArray(new String[0]));
        check(merged.length == GuestConfigLogic.MAX_BINDS, "merged binds capped at 128: " + merged.length);
        for (int i = 0; i < sysBinds.size(); i++) {
            check(sysBinds.get(i).equals(merged[i]), "system bind preserved at index " + i);
        }
        check("/host/d0:/mnt/d0".equals(merged[5]), "first non-conflicting user bind after system binds");
        check("/host/d122:/mnt/d122".equals(merged[127]), "123rd user bind fills slot 127");

        /* Shared ~/.ssh bind deduplication and user-bind preservation */
        List<String> sshSysBinds = Arrays.asList(
            "/data/nix:/nix",
            "/data/files/shared_ssh:/home/user/.ssh",
            "/cache/rt:/run/user/0"
        );
        String[] sshUserBinds = {
            "/sdcard/my_ssh:/home/user/.ssh",
            "/sdcard/my_ssh2:/home/user/.ssh/",
            "/storage/emulated/0:/mnt/sdcard",
            "/host/sub:/home/user/.ssh/extra"
        };
        String[] sshMerged = GuestConfigLogic.mergeBinds(sshSysBinds, sshUserBinds);
        check(sshMerged.length == 5, "shared ~/.ssh deduplicates exact & trailing-slash user binds: " + sshMerged.length);
        check("/data/files/shared_ssh:/home/user/.ssh".equals(sshMerged[1]), "shared ~/.ssh system bind kept");
        check("/storage/emulated/0:/mnt/sdcard".equals(sshMerged[3]), "unrelated user bind preserved");
        check("/host/sub:/home/user/.ssh/extra".equals(sshMerged[4]), "child ~/.ssh subpath user bind preserved");

        String[] noSharedSshMerged = GuestConfigLogic.mergeBinds(
            Collections.singletonList("/data/nix:/nix"),
            new String[]{ "/sdcard/my_ssh:/home/user/.ssh", "/storage/emulated/0:/mnt/sdcard" });
        check(noSharedSshMerged.length == 3
            && "/sdcard/my_ssh:/home/user/.ssh".equals(noSharedSshMerged[1]),
            "explicit user ~/.ssh bind preserved when shared ~/.ssh is disabled");

        List<String> fullSysBinds = Arrays.asList(
            "/data/nix:/nix",
            "/data/files/shared_ssh:/root/.ssh",
            "/data/files/gpu-guest:/run/oronix/gpu:ro",
            "/cache/rt:/run/user/0",
            "/cache/wl/wayland-0:/run/user/0/wayland-0",
            "/cache/wl/pulse-cookie:/run/user/0/pulse-cookie",
            "/lib/libzinkkopper.so:" + GuestConfigLogic.ZINK_SHIM_GUEST,
            "/lib/libvgbm.so:" + GuestConfigLogic.VGBM_SHIM_GUEST,
            "/in/dev:/dev/input",
            "/in/sci:/sys/class/input",
            "/in/sdi:/sys/devices/virtual/input",
            "/in/sdc:/sys/dev/char",
            "/in/ud:/run/udev/data",
            "/usb/dev:/dev/bus/usb",
            "/usb/sdu:/sys/devices/virtual/usb",
            "/usb/sbu:/sys/bus/usb/devices",
            "/usb/ctl:/run/user/0/usb.sock",
            "/storage:/mnt/.android-storage",
            "/usb-storage/rt:/mnt/usb"
        );
        check(fullSysBinds.size() == 19 && fullSysBinds.size() <= GuestConfigLogic.RESERVED_SYSTEM_BINDS,
            "full system bind set (19 incl. :ro /run/oronix/gpu, vinput, vusb, usb-storage, libvgbm.so & shared ~/.ssh) fits within RESERVED_SYSTEM_BINDS (24)");

        /* :ro system bind deduplicates user binds attempting to shadow the same guest path */
        String[] roMerged = GuestConfigLogic.mergeBinds(
            Collections.singletonList("/data/files/gpu-guest:/run/oronix/gpu:ro"),
            new String[]{
                "/evil/gpu:/run/oronix/gpu",
                "/evil/gpu2:/run/oronix/gpu/",
                "/evil/gpu3:/run/oronix/gpu:rw",
                "/storage/emulated/0:/mnt/sdcard"
            });
        check(roMerged.length == 2
            && "/data/files/gpu-guest:/run/oronix/gpu:ro".equals(roMerged[0])
            && "/storage/emulated/0:/mnt/sdcard".equals(roMerged[1]),
            ":ro system bind prevents user binds from shadowing /run/oronix/gpu");

        check("".equals(GuestConfigLogic.normalizeProxySpec("")) && "".equals(GuestConfigLogic.normalizeProxySpec("   ")), "empty proxy");
        check("127.0.0.1:7890".equals(GuestConfigLogic.normalizeProxySpec(" 127.0.0.1:7890 ")), "bare host:port proxy");
        check("http://127.0.0.1:7890".equals(GuestConfigLogic.normalizeProxySpec("HTTP://127.0.0.1:7890/")), "http scheme normalized");
        check("https://proxy.local:8443".equals(GuestConfigLogic.normalizeProxySpec("https://proxy.local:8443")), "https proxy");
        check("[::1]:7890".equals(GuestConfigLogic.normalizeProxySpec("[::1]:7890")), "ipv6 proxy");
        check(GuestConfigLogic.normalizeProxySpec("127.0.0.1") == null, "missing port rejected");
        check(GuestConfigLogic.normalizeProxySpec("127.0.0.1:0") == null && GuestConfigLogic.normalizeProxySpec("127.0.0.1:70000") == null,
            "out-of-range port rejected");
        check(GuestConfigLogic.normalizeProxySpec("socks5://127.0.0.1:1080") == null, "unsupported scheme rejected");
        check(GuestConfigLogic.normalizeProxySpec("127.0.0.1:7890/path") == null, "path in proxy rejected");
        check(GuestConfigLogic.normalizeProxySpec("127.0.0.1:7890 bad") == null, "space in proxy rejected");

        check("".equals(GuestConfigLogic.normalizeVkIcdSpec("  ")), "empty vk icd");
        check("/opt/turnip/freedreno_icd.aarch64.json".equals(
            GuestConfigLogic.normalizeVkIcdSpec(" /opt/turnip/freedreno_icd.aarch64.json ")), "valid single vk icd");
        check("/a/x.json:/b/y.json".equals(GuestConfigLogic.normalizeVkIcdSpec("/a/x.json:/b/y.json")), "valid multi vk icd");
        check(GuestConfigLogic.normalizeVkIcdSpec("relative/icd.json") == null, "relative vk icd rejected");
        check(GuestConfigLogic.normalizeVkIcdSpec("/dir/") == null && GuestConfigLogic.normalizeVkIcdSpec("/") == null, "dir vk icd rejected");
        check(GuestConfigLogic.normalizeVkIcdSpec("/a/x.json::/b/y.json") == null, "empty colon segment rejected");
        check(GuestConfigLogic.normalizeVkIcdSpec("/a/my icd.json") == null, "space in vk icd rejected");

        /* 9. GPU environment parity builders (profile.d, sshd_config.d, /etc/environment) */
        String sampleIcd = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        check(GuestConfigLogic.buildGpuProfile("", true, true, true).isEmpty()
            && GuestConfigLogic.buildGpuProfile(null, true, true, true).isEmpty()
            && GuestConfigLogic.buildGpuProfile("", true, true, true, true).isEmpty(),
            "empty icd -> empty gpu profile");
        String gpFull = GuestConfigLogic.buildGpuProfile(sampleIcd, true, true, true);
        check(gpFull.contains("if [ -e /run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER + " ]; then\n")
            && gpFull.contains("export VK_DRIVER_FILES='" + sampleIcd + "'\n")
            && gpFull.contains("export VK_ICD_FILENAMES='" + sampleIcd + "'\n")
            && gpFull.contains("unset VK_DRIVER_FILES VK_ICD_FILENAMES\n")
            && gpFull.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && gpFull.contains("LIBGL_DRIVERS_PATH")
            && gpFull.contains("export MESA_LOADER_DRIVER_OVERRIDE=zink\n")
            && gpFull.contains("export GALLIUM_DRIVER=zink\n")
            && gpFull.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n")
            && gpFull.contains("if [ -r " + GuestConfigLogic.ZINK_SHIM_GUEST + " ]; then")
            && gpFull.contains("export LD_PRELOAD=\"" + GuestConfigLogic.ZINK_SHIM_GUEST),
            "buildGpuProfile managed zink gates VK vars and zink on wl-dmabuf + gated LD_PRELOAD");
        String gpNoZink = GuestConfigLogic.buildGpuProfile(sampleIcd, false, true, true);
        check(gpNoZink.contains("if [ -e /run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER + " ]; then\n")
            && gpNoZink.contains("export VK_DRIVER_FILES='" + sampleIcd + "'\n")
            && gpNoZink.contains("export VK_ICD_FILENAMES='" + sampleIcd + "'\n")
            && gpNoZink.contains("unset VK_DRIVER_FILES VK_ICD_FILENAMES\n")
            && !gpNoZink.contains("MESA_LOADER_DRIVER_OVERRIDE")
            && !gpNoZink.contains("GALLIUM_DRIVER")
            && !gpNoZink.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && !gpNoZink.contains("LIBGL_DRIVERS_PATH")
            && gpNoZink.contains("if [ -r " + GuestConfigLogic.ZINK_SHIM_GUEST + " ]; then"),
            "buildGpuProfile zink=false omits zink/EGL/DRI while gating managed VK vars on wl-dmabuf");
        String gpZinkNoDirs = GuestConfigLogic.buildGpuProfile(sampleIcd, true, false, false);
        check(!gpZinkNoDirs.contains("__EGL_VENDOR_LIBRARY_FILENAMES")
            && !gpZinkNoDirs.contains("LIBGL_DRIVERS_PATH")
            && gpZinkNoDirs.contains("export MESA_LOADER_DRIVER_OVERRIDE=zink\n")
            && !gpZinkNoDirs.contains("PANVK_KBASE_DRI3"),
            "buildGpuProfile gates EGL/DRI exports on existence flags and omits PANVK_KBASE_DRI3 for Turnip");
        String gpCustomZink = GuestConfigLogic.buildGpuProfile("/opt/custom/icd.json", true, true, true, true);
        check(gpCustomZink.indexOf("export VK_DRIVER_FILES='/opt/custom/icd.json'\n") >= 0
            && gpCustomZink.indexOf("export VK_DRIVER_FILES='/opt/custom/icd.json'\n")
                < gpCustomZink.indexOf("if [ -e /run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER + " ]; then\n")
            && !gpCustomZink.contains("unset VK_DRIVER_FILES")
            && gpCustomZink.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER\n"),
            "buildGpuProfile customIcd keeps VK vars unconditional while gating zink on wl-dmabuf");
        String gpCustomNoZink = GuestConfigLogic.buildGpuProfile("/opt/custom/icd.json", false, true, true, true);
        check(gpCustomNoZink.contains("export VK_DRIVER_FILES='/opt/custom/icd.json'\n")
            && gpCustomNoZink.contains("export VK_ICD_FILENAMES='/opt/custom/icd.json'\n")
            && !gpCustomNoZink.contains(GuestConfigLogic.WL_DMABUF_MARKER)
            && !gpCustomNoZink.contains("MESA_LOADER_DRIVER_OVERRIDE"),
            "buildGpuProfile customIcd non-PanVK zink=false needs no wl-dmabuf gate");

        /* 9b. Host GPU mode normalization, PanVK dynamic wl-dmabuf, vGBM profile stripping & CLI wrapper */
        check("wl-dmabuf".equals(GuestConfigLogic.WL_DMABUF_MARKER)
            && "wl-dmabuf-nosync".equals(GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER)
            && "wl-dmabuf-heap".equals(GuestConfigLogic.WL_DMABUF_HEAP_MARKER)
            && "/run/user/0/libvgbm.so".equals(GuestConfigLogic.VGBM_SHIM_GUEST),
            "wl-dmabuf and vGBM constants match native shim contract");
        check(!gpFull.contains("export LD_PRELOAD=\"" + GuestConfigLogic.VGBM_SHIM_GUEST),
            "buildGpuProfile never adds libvgbm.so to global LD_PRELOAD");
        if (new File("/bin/sh").canExecute()) {
            File tmpRt = java.nio.file.Files.createTempDirectory("oronix-vgbm-prof-").toFile();
            try {
                /* 9b-1. buildGpuProfile Layer 1 LD_PRELOAD stripping (without libzinkkopper.so present) */
                String rewrittenNoZink = gpFull.replace("/run/user/0", tmpRt.getAbsolutePath());
                String vgbmPath = tmpRt.getAbsolutePath() + "/libvgbm.so";
                String zinkPath = tmpRt.getAbsolutePath() + "/libzinkkopper.so";
                check("UNSET".equals(evalGpuProfilePreload(null, rewrittenNoZink)),
                    "unset LD_PRELOAD never gets libvgbm.so");
                check("UNSET".equals(evalGpuProfilePreload(vgbmPath, rewrittenNoZink)),
                    "sole libvgbm.so entry stripped cleanly to unset");
                check("/opt/a.so".equals(evalGpuProfilePreload(vgbmPath + ":/opt/a.so", rewrittenNoZink)),
                    "leading libvgbm.so stripped");
                check("/opt/a.so:/opt/b.so".equals(evalGpuProfilePreload("/opt/a.so:" + vgbmPath + ":/opt/b.so", rewrittenNoZink)),
                    "middle libvgbm.so stripped");
                check("/opt/a.so".equals(evalGpuProfilePreload("/opt/a.so:" + vgbmPath, rewrittenNoZink)),
                    "trailing libvgbm.so stripped");
                check("/opt/a.so".equals(evalGpuProfilePreload(vgbmPath + ":/opt/a.so:" + vgbmPath, rewrittenNoZink)),
                    "duplicate libvgbm.so occurrences all stripped");
                check((vgbmPath + ".bak:/opt/a.so").equals(
                        evalGpuProfilePreload(vgbmPath + ".bak:/opt/a.so", rewrittenNoZink)),
                    "similar-prefix library name is not stripped");
                check("/opt/a.so".equals(evalGpuProfilePreload(vgbmPath + " /opt/a.so", rewrittenNoZink)),
                    "space-delimited leading libvgbm.so stripped");
                check("/opt/a.so".equals(evalGpuProfilePreload("/opt/a.so " + vgbmPath, rewrittenNoZink)),
                    "space-delimited trailing libvgbm.so stripped");
                check("/opt/a.so:/opt/b.so".equals(
                        evalGpuProfilePreload("/opt/a.so " + vgbmPath + ":/opt/b.so", rewrittenNoZink)),
                    "mixed space and colon delimited libvgbm.so stripped");
                check("UNSET".equals(evalGpuProfilePreload(":" + vgbmPath + ":", rewrittenNoZink)),
                    "colon-padded sole libvgbm.so stripped cleanly to unset without bare colon");
                check("UNSET".equals(evalGpuProfilePreload(" " + vgbmPath + " ", rewrittenNoZink)),
                    "space-padded sole libvgbm.so stripped cleanly to unset");
                check("/opt/a*.so".equals(evalGpuProfilePreload("/opt/a*.so " + vgbmPath, rewrittenNoZink)),
                    "glob characters in LD_PRELOAD are not expanded while stripping libvgbm.so");

                /* Verify IFS and noglob state are preserved and temporary vars are unset */
                ProcessBuilder pbState = new ProcessBuilder("/bin/sh", "-c",
                    "unset IFS; set +f; " + rewrittenNoZink
                        + "case \"$-\" in *f*) ng=1 ;; *) ng=0 ;; esac; "
                        + "printf 'LP=%s|IFS=%s|NG=%s|TMP=%s%s%s%s%s' "
                        + "\"${LD_PRELOAD-UNSET}\" \"${IFS-UNSET}\" \"$ng\" "
                        + "\"${_oronix_lp-}\" \"${_oronix_e-}\" \"${_oronix_ifs-}\" \"${_oronix_has_ifs-}\" \"${_oronix_noglob-}\"");
                pbState.environment().put("LD_PRELOAD", "/opt/a.so " + vgbmPath + ":/opt/b.so");
                Process pState = pbState.start();
                String stateOut = new String(pState.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                check(pState.waitFor() == 0 && "LP=/opt/a.so:/opt/b.so|IFS=UNSET|NG=0|TMP=".equals(stateOut),
                    "buildGpuProfile restores unset IFS, globbing, and cleans temp vars: " + stateOut);

                /* 9b-2. With libzinkkopper.so readable, libvgbm.so is stripped and libzinkkopper.so is preserved/added */
                java.nio.file.Files.write(new File(zinkPath).toPath(), new byte[] { 0x7f, 'E', 'L', 'F' });
                check(zinkPath.equals(evalGpuProfilePreload(vgbmPath + ":" + zinkPath, rewrittenNoZink)),
                    "libvgbm.so stripped while preserving libzinkkopper.so");
                check((zinkPath + ":/opt/user.so").equals(
                        evalGpuProfilePreload("/opt/user.so:" + vgbmPath, rewrittenNoZink)),
                    "libvgbm.so stripped, user entry kept, libzinkkopper.so prepended");
                check(zinkPath.equals(evalGpuProfilePreload(":" + vgbmPath + ":", rewrittenNoZink)),
                    "colon-padded sole libvgbm.so leaves only libzinkkopper.so when readable");

                /* 9b-3. buildVgbmWrapperScript end-to-end /bin/sh verification */
                File fakeDev = new File(tmpRt, "dev");
                File fakeDri = new File(fakeDev, "dri");
                File fakeHeapDir = new File(fakeDev, "dma_heap");
                fakeDri.mkdirs();
                fakeHeapDir.mkdirs();
                File fakeBin = new File(tmpRt, "fake-app.sh");
                java.nio.file.Files.write(fakeBin.toPath(),
                    ("#!/bin/sh\nprintf 'LD=%s|ARGS=' \"${LD_PRELOAD:-}\"\n"
                        + "for a in \"$@\"; do printf '[%s]' \"$a\"; done\n").getBytes(StandardCharsets.UTF_8));
                fakeBin.setExecutable(true);

                String rawWrap = GuestConfigLogic.buildVgbmWrapperScript();
                check(rawWrap.startsWith("#!/bin/sh\n"), "vgbm wrapper has POSIX shebang");
                String testWrap = rawWrap
                    .replace("/run/user/0", tmpRt.getAbsolutePath())
                    .replace("/dev/dri/renderD128", new File(fakeDri, "renderD128").getAbsolutePath())
                    .replace("/dev/kgsl-3d0", new File(fakeDev, "kgsl-3d0").getAbsolutePath())
                    .replace("/dev/mali0", new File(fakeDev, "mali0").getAbsolutePath())
                    .replace("/dev/dma_heap/system", new File(fakeHeapDir, "system").getAbsolutePath());
                File wrapFile = new File(tmpRt, "oronix-vgbm");
                java.nio.file.Files.write(wrapFile.toPath(), testWrap.getBytes(StandardCharsets.UTF_8));
                wrapFile.setExecutable(true);

                /* No args -> exit 2 + usage on stderr */
                ProcessBuilder pbUsage = new ProcessBuilder("/bin/sh", wrapFile.getAbsolutePath());
                Process pUsage = pbUsage.start();
                String usageErr = new String(pUsage.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                check(pUsage.waitFor() == 2 && usageErr.contains("Usage: oronix-vgbm"),
                    "vgbm wrapper exits 2 with usage on empty args: " + usageErr);

                /* Populate all readiness markers + KGSL + dma_heap + libvgbm.so */
                java.nio.file.Files.write(new File(tmpRt, GuestConfigLogic.WL_DMABUF_MARKER).toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
                java.nio.file.Files.write(new File(tmpRt, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
                java.nio.file.Files.write(new File(fakeDev, "kgsl-3d0").toPath(), new byte[0]);
                java.nio.file.Files.write(new File(fakeHeapDir, "system").toPath(), new byte[0]);
                java.nio.file.Files.write(new File(vgbmPath).toPath(), new byte[] { 0x7f, 'E', 'L', 'F' });

                String readyOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "my file.html");
                check(("LD=" + vgbmPath + ":" + zinkPath
                        + "|ARGS=[--ozone-platform=wayland][--use-gl=angle][--use-angle=vulkan]"
                        + "[--render-node-override=/dev/dri/renderD191][my file.html]").equals(readyOut),
                    "vgbm wrapper injects LD_PRELOAD + flags and preserves spaced args: " + readyOut);

                String dedupOut = runVgbmWrapper(wrapFile, fakeBin, vgbmPath + ":" + zinkPath, sampleIcd, null);
                check(dedupOut.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|"),
                    "vgbm wrapper dedups existing libvgbm.so in LD_PRELOAD: " + dedupOut);

                String disOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, "1", "--foo");
                check(("LD=" + zinkPath + "|ARGS=[--foo]").equals(disOut),
                    "vgbm wrapper respects ORONIX_DISABLE_VGBM=1: " + disOut);

                String disGpuOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--disable-gpu");
                check(("LD=" + zinkPath + "|ARGS=[--disable-gpu]").equals(disGpuOut),
                    "vgbm wrapper respects --disable-gpu: " + disGpuOut);

                String customNodeOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--render-node-override=/dev/dri/renderD129");
                check(("LD=" + zinkPath + "|ARGS=[--render-node-override=/dev/dri/renderD129]").equals(customNodeOut),
                    "vgbm wrapper respects explicit --render-node-override: " + customNodeOut);

                String x11Out = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--ozone-platform=x11");
                check(("LD=" + zinkPath + "|ARGS=[--ozone-platform=x11]").equals(x11Out),
                    "vgbm wrapper respects --ozone-platform=x11: " + x11Out);

                String explicitOzoneOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--ozone-platform=wayland");
                check(explicitOzoneOut.equals("LD=" + vgbmPath + ":" + zinkPath
                        + "|ARGS=[--use-gl=angle][--use-angle=vulkan][--render-node-override=/dev/dri/renderD191][--ozone-platform=wayland]"),
                    "vgbm wrapper avoids duplicating user --ozone-platform: " + explicitOzoneOut);

                /* Software Lavapipe / swrast ICDs must keep vGBM inert even when all markers exist */
                String lvpWrapOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, GuestConfigLogic.LVP_VK_ICD, null, "--lvp");
                check(("LD=" + zinkPath + "|ARGS=[--lvp]").equals(lvpWrapOut),
                    "vgbm wrapper stays inert for software Lavapipe ICD: " + lvpWrapOut);
                String multiSwWrapOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath,
                    GuestConfigLogic.LVP_VK_ICD + ":/usr/share/vulkan/icd.d/swrast_icd.json", null, "--sw");
                check(("LD=" + zinkPath + "|ARGS=[--sw]").equals(multiSwWrapOut),
                    "vgbm wrapper stays inert for colon-separated software ICDs: " + multiSwWrapOut);
                String mixedWrapOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath,
                    GuestConfigLogic.LVP_VK_ICD + ":" + sampleIcd, null, "--mix");
                check(mixedWrapOut.startsWith("LD=" + vgbmPath + ":" + zinkPath + "|")
                        && mixedWrapOut.contains("[--render-node-override=/dev/dri/renderD191]"),
                    "vgbm wrapper still activates when hardware ICD accompanies Lavapipe: " + mixedWrapOut);

                /* Missing wl-dmabuf-heap marker suppresses injection */
                new File(tmpRt, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).delete();
                String noHeapOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--bar");
                check(("LD=" + zinkPath + "|ARGS=[--bar]").equals(noHeapOut),
                    "vgbm wrapper stays inert without wl-dmabuf-heap marker: " + noHeapOut);

                /* Restore wl-dmabuf-heap, create readable renderD128 -> suppresses injection */
                java.nio.file.Files.write(new File(tmpRt, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
                java.nio.file.Files.write(new File(fakeDri, "renderD128").toPath(), new byte[0]);
                String realDrmOut = runVgbmWrapper(wrapFile, fakeBin, zinkPath, sampleIcd, null, "--baz");
                check(("LD=" + zinkPath + "|ARGS=[--baz]").equals(realDrmOut),
                    "vgbm wrapper stays inert when /dev/dri/renderD128 is readable: " + realDrmOut);
            } finally {
                deleteRec(tmpRt);
            }
        }
        check(GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(GuestConfigLogic.normalizeHostGpuMode(null))
            && GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(GuestConfigLogic.normalizeHostGpuMode("bogus"))
            && GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(GuestConfigLogic.normalizeHostGpuMode(" SYSTEM "))
            && GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(GuestConfigLogic.normalizeHostGpuMode("custom"))
            && GuestConfigLogic.HOST_GPU_MODE_OFF.equals(GuestConfigLogic.normalizeHostGpuMode("off")),
            "normalizeHostGpuMode validates 4-state host_gpu_mode");
        String panvkIcd = "/run/opengl-driver/share/vulkan/icd.d/panfrost_icd.aarch64.json";
        check(GuestConfigLogic.isPanvkIcdSpec(panvkIcd)
            && GuestConfigLogic.isPanvkIcdSpec("/opt/panvk/custom.json")
            && !GuestConfigLogic.isPanvkIcdSpec(sampleIcd), "isPanvkIcdSpec detects PanVK ICDs");
        String gpPanvk = GuestConfigLogic.buildGpuProfile(panvkIcd, true, true, true);
        check(gpPanvk.contains("/run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER)
            && gpPanvk.contains("export PANVK_KBASE_DRI3=\"${PANVK_KBASE_DRI3:-1}\"")
            && gpPanvk.contains("unset PANVK_KBASE_DRI3")
            && !gpPanvk.contains("PAN_I_WANT_A_BROKEN_VULKAN_DRIVER"),
            "F3: PanVK profile gates PANVK_KBASE_DRI3 on wl-dmabuf marker and never exports PAN_I_WANT_A_BROKEN_VULKAN_DRIVER");
        if (new File("/bin/sh").canExecute()) {
            File tmpRt = java.nio.file.Files.createTempDirectory("oronix-panvk-prof-").toFile();
            try {
                String rwPanvk = gpPanvk.replace("/run/user/0", tmpRt.getAbsolutePath());
                String rwManaged = gpFull.replace("/run/user/0", tmpRt.getAbsolutePath());
                String rwManagedNoZink = gpNoZink.replace("/run/user/0", tmpRt.getAbsolutePath());
                String rwCustomZink = gpCustomZink.replace("/run/user/0", tmpRt.getAbsolutePath());
                String rwCustomPanvkNoZink = GuestConfigLogic.buildGpuProfile(panvkIcd, false, true, true, true)
                    .replace("/run/user/0", tmpRt.getAbsolutePath());

                /* Absent wl-dmabuf marker: managed ICD + Zink + PANVK_KBASE_DRI3 are all unset */
                check("VK=unset|ICD=unset|DRI3=unset|MESA=unset|GAL=unset".equals(evalGpuEnv(rwPanvk)),
                    "absent wl-dmabuf unsets managed PanVK VK/DRI3/Zink vars: " + evalGpuEnv(rwPanvk));
                check("VK=unset|ICD=unset|DRI3=stale|MESA=unset|GAL=unset".equals(evalGpuEnv(rwManaged)),
                    "absent wl-dmabuf unsets managed Turnip VK and Zink vars: " + evalGpuEnv(rwManaged));
                check("VK=unset|ICD=unset|DRI3=stale|MESA=stale|GAL=stale".equals(evalGpuEnv(rwManagedNoZink)),
                    "absent wl-dmabuf unsets managed VK vars when zink=false without touching MESA/GALLIUM: "
                        + evalGpuEnv(rwManagedNoZink));
                /* Explicit custom ICD: VK vars stay exported without wl-dmabuf while Zink & PANVK_KBASE_DRI3 unset */
                check("VK=/opt/custom/icd.json|ICD=/opt/custom/icd.json|DRI3=stale|MESA=unset|GAL=unset".equals(
                        evalGpuEnv(rwCustomZink)),
                    "absent wl-dmabuf preserves custom vkIcd while unsetting Zink: " + evalGpuEnv(rwCustomZink));
                check(("VK=" + panvkIcd + "|ICD=" + panvkIcd + "|DRI3=unset|MESA=stale|GAL=stale").equals(
                        evalGpuEnv(rwCustomPanvkNoZink)),
                    "absent wl-dmabuf preserves custom PanVK vkIcd while unsetting PANVK_KBASE_DRI3: "
                        + evalGpuEnv(rwCustomPanvkNoZink));

                /* Present wl-dmabuf marker: managed ICD + Zink + PANVK_KBASE_DRI3 all export cleanly */
                java.nio.file.Files.write(new File(tmpRt, GuestConfigLogic.WL_DMABUF_MARKER).toPath(),
                    "1\n".getBytes(StandardCharsets.UTF_8));
                check(("VK=" + panvkIcd + "|ICD=" + panvkIcd + "|DRI3=1|MESA=zink|GAL=zink").equals(
                        evalGpuEnv(rwPanvk, false)),
                    "present wl-dmabuf exports managed PanVK VK/DRI3/Zink vars: " + evalGpuEnv(rwPanvk, false));
                check(("VK=" + sampleIcd + "|ICD=" + sampleIcd + "|DRI3=unset|MESA=zink|GAL=zink").equals(
                        evalGpuEnv(rwManaged, false)),
                    "present wl-dmabuf exports managed Turnip VK/Zink vars: " + evalGpuEnv(rwManaged, false));
                check(("VK=" + sampleIcd + "|ICD=" + sampleIcd + "|DRI3=unset|MESA=unset|GAL=unset").equals(
                        evalGpuEnv(rwManagedNoZink, false)),
                    "present wl-dmabuf exports managed Turnip VK vars only when zink=false: "
                        + evalGpuEnv(rwManagedNoZink, false));
                check("VK=/opt/custom/icd.json|ICD=/opt/custom/icd.json|DRI3=unset|MESA=zink|GAL=zink".equals(
                        evalGpuEnv(rwCustomZink, false)),
                    "present wl-dmabuf exports custom vkIcd and Zink vars: " + evalGpuEnv(rwCustomZink, false));
            } finally {
                deleteRec(tmpRt);
            }
        }

        String sshRoot = GuestConfigLogic.buildSshdGpuConf(sampleIcd, "/root");
        check(sshRoot.startsWith(GuestConfigLogic.MANAGED_SH_MARKER + "\n")
            && sshRoot.contains("SetEnv PATH=/root/.nix-profile/bin:/root/.local/state/oronix/runtime/bin:"
                + "/nix/var/nix/profiles/default/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            && sshRoot.contains("VK_DRIVER_FILES=" + sampleIcd + " VK_ICD_FILENAMES=" + sampleIcd)
            && !sshRoot.contains("LD_PRELOAD")
            && !sshRoot.contains("MESA_LOADER_DRIVER_OVERRIDE")
            && !sshRoot.contains("GALLIUM_DRIVER"),
            "buildSshdGpuConf root with icd and zero LD_PRELOAD/Zink");
        String sshDevNoIcd = GuestConfigLogic.buildSshdGpuConf("", "/home/dev/");
        check(sshDevNoIcd.startsWith(GuestConfigLogic.MANAGED_SH_MARKER + "\n")
            && sshDevNoIcd.contains("SetEnv PATH=/home/dev/.nix-profile/bin:/home/dev/.local/state/oronix/runtime/bin:")
            && !sshDevNoIcd.contains("VK_DRIVER_FILES")
            && !sshDevNoIcd.contains("VK_ICD_FILENAMES")
            && !sshDevNoIcd.contains("LD_PRELOAD"),
            "buildSshdGpuConf non-root without icd");
        check(GuestConfigLogic.buildSshdGpuConf(sampleIcd, "bad home").contains("SetEnv PATH=/root/.nix-profile/bin:"),
            "buildSshdGpuConf sanitizes invalid home to /root");
        check(GuestConfigLogic.shouldWriteManagedFile(null, sshRoot, GuestConfigLogic.MANAGED_SH_MARKER)
            && GuestConfigLogic.shouldWriteManagedFile(sshDevNoIcd, sshRoot, GuestConfigLogic.MANAGED_SH_MARKER)
            && !GuestConfigLogic.shouldWriteManagedFile(sshRoot, sshRoot, GuestConfigLogic.MANAGED_SH_MARKER)
            && !GuestConfigLogic.shouldWriteManagedFile("SetEnv FOO=bar\n", sshRoot, GuestConfigLogic.MANAGED_SH_MARKER),
            "buildSshdGpuConf integrates with shouldWriteManagedFile guard");

        String envFresh = GuestConfigLogic.updateManagedEnvBlock(null, sampleIcd);
        check(envFresh.equals(GuestConfigLogic.ENV_GPU_BLOCK_START + "\n"
                + "VK_DRIVER_FILES=" + sampleIcd + "\n"
                + "VK_ICD_FILENAMES=" + sampleIcd + "\n"
                + GuestConfigLogic.ENV_GPU_BLOCK_END + "\n")
            && !envFresh.contains("LD_PRELOAD")
            && !envFresh.contains("zink"),
            "updateManagedEnvBlock creates fresh block with zero LD_PRELOAD/Zink");
        String userEnv = "# custom env\nFOO=bar\n";
        String envWithUser = GuestConfigLogic.updateManagedEnvBlock(userEnv, sampleIcd);
        check(envWithUser.startsWith(userEnv)
            && envWithUser.contains("VK_DRIVER_FILES=" + sampleIcd + "\nVK_ICD_FILENAMES=" + sampleIcd + "\n")
            && envWithUser.equals(GuestConfigLogic.updateManagedEnvBlock(envWithUser, sampleIcd)),
            "updateManagedEnvBlock preserves user lines and is idempotent");
        String envUpdated = GuestConfigLogic.updateManagedEnvBlock(
            "TOP=1\n" + envFresh + "BOT=2\n", "/opt/turnip/freedreno_icd.aarch64.json");
        check(envUpdated.equals("TOP=1\n"
            + GuestConfigLogic.ENV_GPU_BLOCK_START + "\n"
            + "VK_DRIVER_FILES=/opt/turnip/freedreno_icd.aarch64.json\n"
            + "VK_ICD_FILENAMES=/opt/turnip/freedreno_icd.aarch64.json\n"
            + GuestConfigLogic.ENV_GPU_BLOCK_END + "\n"
            + "BOT=2\n"),
            "updateManagedEnvBlock replaces middle block in-place");
        check("TOP=1\nBOT=2\n".equals(GuestConfigLogic.updateManagedEnvBlock(envUpdated, "")),
            "updateManagedEnvBlock removes block cleanly when icd cleared");
        check("".equals(GuestConfigLogic.updateManagedEnvBlock(envFresh, "")),
            "updateManagedEnvBlock yields empty when only managed block existed");
        check(userEnv.equals(GuestConfigLogic.updateManagedEnvBlock(userEnv, "")),
            "updateManagedEnvBlock leaves unmanaged file untouched when icd empty");

        check("''".equals(GuestConfigLogic.shQuote(null))
            && "'a'\\''b'".equals(GuestConfigLogic.shQuote("a'b")), "shQuote");

        /* 10. Portal profile: GTK_USE_PORTAL=1 and GDK_DEBUG=portals are opt-in via marker */
        String portalProf = GuestConfigLogic.buildPortalProfile();
        check(portalProf.contains("/run/user/0/bin/xdg-open")
            && portalProf.contains("/run/user/0/" + GuestConfigLogic.PORTAL_USE_ANDROID_MARKER)
            && !portalProf.contains("portal-no-filechooser")
            && portalProf.contains("export GTK_USE_PORTAL=\"${GTK_USE_PORTAL:-1}\"")
            && portalProf.contains("export GDK_DEBUG=\"${GDK_DEBUG:+${GDK_DEBUG},}portals\""),
            "buildPortalProfile gates GTK_USE_PORTAL and GDK_DEBUG=portals on positive opt-in marker");
        if (new File("/bin/sh").canExecute()) {
            File tmpRt = java.nio.file.Files.createTempDirectory("oronix-portal-prof-").toFile();
            try {
                File binDir = new File(tmpRt, "bin");
                binDir.mkdirs();
                File xdgOpen = new File(binDir, "xdg-open");
                java.nio.file.Files.write(xdgOpen.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
                xdgOpen.setExecutable(true);
                String rewritten = portalProf.replace("/run/user/0", tmpRt.getAbsolutePath());

                /* Marker absent (linux_native default): neither GTK_USE_PORTAL nor GDK_DEBUG modified */
                String noMarker = evalPortalEnv(null, null, rewritten);
                check("GTK=|GDK=".equals(noMarker), "no marker leaves GTK_USE_PORTAL and GDK_DEBUG unset: " + noMarker);
                String noMarkerKeep = evalPortalEnv(null, "opengl", rewritten);
                check("GTK=|GDK=opengl".equals(noMarkerKeep), "no marker preserves existing GDK_DEBUG: " + noMarkerKeep);

                /* Marker present (android_saf opt-in): sets GTK_USE_PORTAL=1 and appends portals to GDK_DEBUG */
                File portalMarker = new File(tmpRt, GuestConfigLogic.PORTAL_USE_ANDROID_MARKER);
                java.nio.file.Files.write(portalMarker.toPath(), new byte[0]);
                check("GTK=1|GDK=portals".equals(evalPortalEnv(null, null, rewritten)),
                    "marker sets GTK_USE_PORTAL=1 and GDK_DEBUG=portals");
                check("GTK=1|GDK=opengl,portals".equals(evalPortalEnv(null, "opengl", rewritten)),
                    "marker appends ,portals to existing GDK_DEBUG");
                check("GTK=1|GDK=portals".equals(evalPortalEnv(null, "portals", rewritten)),
                    "marker does not duplicate portals");
                check("GTK=1|GDK=opengl,portals".equals(evalPortalEnv(null, "opengl,portals", rewritten)),
                    "marker does not duplicate comma-separated portals");
                check("GTK=1|GDK=opengl:portals".equals(evalPortalEnv(null, "opengl:portals", rewritten)),
                    "marker does not duplicate colon-separated portals");
                check("GTK=1|GDK=no-portals".equals(evalPortalEnv(null, "no-portals", rewritten)),
                    "marker respects explicit GDK_DEBUG=no-portals");
                check("GTK=1|GDK=opengl,no-portals".equals(evalPortalEnv(null, "opengl,no-portals", rewritten)),
                    "marker respects comma-separated no-portals");
                check("GTK=0|GDK=portals".equals(evalPortalEnv("0", null, rewritten)),
                    "explicit GTK_USE_PORTAL=0 preserved");

                /* Only oronix-vgbm present (no xdg-open): PATH gets /run/user/0/bin, BROWSER/GTK_USE_PORTAL/GDK_DEBUG stay unset */
                check(xdgOpen.delete(), "removed xdg-open for vgbm-only PATH check");
                String neitherOut = evalPortalFullEnv("/usr/bin:/bin", rewritten);
                check("PATH=/usr/bin:/bin|BROWSER=|GTK=|GDK=".equals(neitherOut),
                    "neither xdg-open nor oronix-vgbm leaves PATH/BROWSER/GTK/GDK untouched: " + neitherOut);

                File vgbmWrap = new File(binDir, GuestConfigLogic.VGBM_WRAPPER_NAME);
                java.nio.file.Files.write(vgbmWrap.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
                vgbmWrap.setExecutable(true);
                String vgbmOnlyOut = evalPortalFullEnv("/usr/bin:/bin", rewritten);
                String expectedBin = binDir.getAbsolutePath();
                check(("PATH=" + expectedBin + ":/usr/bin:/bin|BROWSER=|GTK=|GDK=").equals(vgbmOnlyOut),
                    "oronix-vgbm alone adds bin dir to PATH while keeping BROWSER and GTK_USE_PORTAL unset: " + vgbmOnlyOut);
                String vgbmDedupOut = evalPortalFullEnv(expectedBin + ":/usr/bin:/bin", rewritten);
                check(("PATH=" + expectedBin + ":/usr/bin:/bin|BROWSER=|GTK=|GDK=").equals(vgbmDedupOut),
                    "oronix-vgbm does not duplicate bin dir already on PATH: " + vgbmDedupOut);
            } finally {
                deleteRec(tmpRt);
            }
        }

        /* 11. Base profile normalization, dangerous env denylist, and instance-env.sh rendering */
        check(GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(GuestConfigLogic.normalizeBaseProfile(null))
            && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(GuestConfigLogic.normalizeBaseProfile(""))
            && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(GuestConfigLogic.normalizeBaseProfile("DESKTOP"))
            && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(GuestConfigLogic.normalizeBaseProfile("unknown"))
            && GuestConfigLogic.BASE_PROFILE_CLI.equals(GuestConfigLogic.normalizeBaseProfile("cli"))
            && GuestConfigLogic.BASE_PROFILE_CLI.equals(GuestConfigLogic.normalizeBaseProfile(" CLI ")),
            "normalizeBaseProfile handles cli/desktop/case/fallback");

        String[] dangerous = {
            "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "LD_DEBUG",
            "PATH", "IFS", "SHELL", "ENV", "BASH_ENV", "PROMPT_COMMAND", "ZDOTDIR",
            "HOME", "USER", "NIX_CONF_DIR", "NIX_CONFIG", "NIX_USER_CONF_FILES",
            "ELECTRON_RUN_AS_NODE", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "http_proxy", "https_proxy", "all_proxy", "VK_DRIVER_FILES", "VK_ICD_FILENAMES",
            "ORONIX_", "ORONIX_DISABLE_VGBM"
        };
        for (String dk : dangerous) {
            check(GuestConfigLogic.isDangerousEnvKey(dk), "isDangerousEnvKey blocks " + dk);
        }
        check(!GuestConfigLogic.isDangerousEnvKey("EDITOR")
            && !GuestConfigLogic.isDangerousEnvKey("GTK_A11Y")
            && !GuestConfigLogic.isDangerousEnvKey("MU_QT_QPA_PLATFORM")
            && !GuestConfigLogic.isDangerousEnvKey(null)
            && !GuestConfigLogic.isDangerousEnvKey(""),
            "isDangerousEnvKey allows safe env keys");

        check(GuestConfigLogic.renderInstanceEnvScript(null).isEmpty()
            && GuestConfigLogic.renderInstanceEnvScript("   \n# comment only\n1BAD=x\n!2BAD\nunset 3BAD\n").isEmpty(),
            "renderInstanceEnvScript returns empty for empty/comment/invalid input");
        String renderedEnv = GuestConfigLogic.renderInstanceEnvScript(
            "# comment\n"
            + "EDITOR=nvim\n"
            + "MSG=it's a=b\n"
            + "!GTK_A11Y\n"
            + "unset NO_AT_BRIDGE\n"
            + "1INVALID=nope\n"
            + "BAD-KEY=nope\n");
        check(renderedEnv.startsWith(GuestConfigLogic.MANAGED_SH_MARKER + "\n")
            && renderedEnv.contains("export EDITOR='nvim'\n")
            && renderedEnv.contains("export MSG='it'\\''s a=b'\n")
            && renderedEnv.contains("unset GTK_A11Y\n")
            && renderedEnv.contains("unset NO_AT_BRIDGE\n")
            && !renderedEnv.contains("1INVALID")
            && !renderedEnv.contains("BAD-KEY"),
            "renderInstanceEnvScript renders exports, unsets, quotes safely, and drops invalid keys");
        if (new File("/bin/sh").canExecute()) {
            ProcessBuilder pbEnv = new ProcessBuilder("/bin/sh", "-c",
                renderedEnv + "printf 'E=%s|M=%s|G=%s|N=%s' \"$EDITOR\" \"$MSG\" \"${GTK_A11Y-UNSET}\" \"${NO_AT_BRIDGE-UNSET}\"");
            pbEnv.environment().put("GTK_A11Y", "none");
            pbEnv.environment().put("NO_AT_BRIDGE", "1");
            Process pEnv = pbEnv.start();
            String outEnv = new String(pEnv.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            check(pEnv.waitFor() == 0 && "E=nvim|M=it's a=b|G=UNSET|N=UNSET".equals(outEnv),
                "renderInstanceEnvScript executes cleanly under /bin/sh: " + outEnv);
        }

        String filteredEnv = GuestConfigLogic.filterSafeExtraEnv(
            "EDITOR=nvim\nLD_PRELOAD=/evil.so\nORONIX_X=1\n!GTK_A11Y\n!PATH\nunset FOO\n");
        check("EDITOR=nvim\n!GTK_A11Y\n!FOO".equals(filteredEnv),
            "filterSafeExtraEnv strips dangerous keys while keeping safe exports and unsets: " + filteredEnv);
        check("/root".equals(GuestConfigLogic.normalizeHomePath(null))
            && "/root".equals(GuestConfigLogic.normalizeHomePath("/"))
            && "/root".equals(GuestConfigLogic.normalizeHomePath("relative"))
            && "/home/dev".equals(GuestConfigLogic.normalizeHomePath("/home/dev/")),
            "normalizeHomePath normalizes guest home paths");

        /* 10. 3-state per-instance guest GPU mode helpers */
        check("default".equals(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT)
            && "pinned".equals(GuestConfigLogic.GUEST_GPU_MODE_PINNED)
            && "mesa".equals(GuestConfigLogic.GUEST_GPU_MODE_MESA),
            "guest GPU mode constants match contract");

        String[][] explicitCases = {
            { "default", "default" },
            { "  DEFAULT  ", "default" },
            { "pinned", "pinned" },
            { " PiNnEd ", "pinned" },
            { "mesa", "mesa" },
            { "\tMESA\n", "mesa" },
            { null, "" },
            { "", "" },
            { "   ", "" },
            { "auto", "" },
            { "custom", "" },
            { "turnip", "" }
        };
        for (String[] tc : explicitCases) {
            String got = GuestConfigLogic.normalizeExplicitGuestGpuMode(tc[0]);
            check(tc[1].equals(got), "normalizeExplicitGuestGpuMode(" + tc[0] + ") -> " + tc[1] + " (got " + got + ")");
        }

        String[][] effectiveCases = {
            { "default", "cli", "default" },
            { "pinned", "desktop", "pinned" },
            { "PINNED", "cli", "pinned" },
            { "mesa", "desktop", "mesa" },
            { "", "desktop", "default" },
            { null, "desktop", "default" },
            { "unknown", "desktop", "default" },
            { "", "cli", "mesa" },
            { null, "CLI", "mesa" },
            { "bogus", "cli", "mesa" },
            { null, null, "default" },
            { "", "", "default" }
        };
        for (String[] tc : effectiveCases) {
            String got = GuestConfigLogic.normalizeGuestGpuMode(tc[0], tc[1]);
            check(tc[2].equals(got),
                "normalizeGuestGpuMode(" + tc[0] + ", " + tc[1] + ") -> " + tc[2] + " (got " + got + ")");
        }

        String[][] bundleCases = {
            { "mesa", "mesa" },
            { " MESA ", "mesa" },
            { "default", "default" },
            { "DEFAULT", "default" },
            { "pinned", "default" },
            { "  PINNED  ", "default" },
            { "", "" },
            { null, "" },
            { "unknown", "" }
        };
        for (String[] tc : bundleCases) {
            String got = GuestConfigLogic.normalizeBundleGuestGpuMode(tc[0]);
            check(tc[1].equals(got), "normalizeBundleGuestGpuMode(" + tc[0] + ") -> " + tc[1] + " (got " + got + ")");
        }

        Object[][] legacyCases = {
            { "default", "desktop", Boolean.TRUE, "default" },
            { "mesa", "desktop", Boolean.TRUE, "mesa" },
            { "pinned", "cli", Boolean.FALSE, "pinned" },
            { "", "desktop", Boolean.TRUE, "pinned" },
            { null, "cli", Boolean.TRUE, "pinned" },
            { "unknown", "desktop", Boolean.TRUE, "pinned" },
            { "", "desktop", Boolean.FALSE, "default" },
            { null, "desktop", Boolean.FALSE, "default" },
            { "", "cli", Boolean.FALSE, "mesa" },
            { null, "cli", Boolean.FALSE, "mesa" }
        };
        for (Object[] tc : legacyCases) {
            String got = GuestConfigLogic.resolveLegacyGuestGpuMode(
                (String) tc[0], (String) tc[1], (Boolean) tc[2]);
            check(tc[3].equals(got),
                "resolveLegacyGuestGpuMode(" + tc[0] + ", " + tc[1] + ", " + tc[2] + ") -> " + tc[3] + " (got " + got + ")");
        }

        /* 13. Multi-hop /run/opengl-driver resolution through shared default-opengl-driver GC root */
        final String glBuildEnv = "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-standard-v27.0.0";
        final String glPkgIcd = "/nix/store/fedcba9876543210fedcba9876543210-turnip-oronix-standard-v27.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        java.util.function.Function<String, String> glLinks = vp -> {
            if ("/run/opengl-driver".equals(vp)) return "/root/.local/state/oronix/opengl-driver";
            if ("/root/.local/state/oronix/opengl-driver".equals(vp)) {
                return "/nix/var/nix/gcroots/oronix/default-opengl-driver";
            }
            if ("/nix/var/nix/gcroots/oronix/default-opengl-driver".equals(vp)) return glBuildEnv;
            if ((glBuildEnv + "/share/vulkan/icd.d/freedreno_icd.aarch64.json").equals(vp)) return glPkgIcd;
            return null;
        };
        check((glBuildEnv + "/share/vulkan/icd.d").equals(
                GuestConfigLogic.resolveVirtualPath("/run/opengl-driver/share/vulkan/icd.d", glLinks)),
            "resolves /run/opengl-driver/share/vulkan/icd.d through shared default-opengl-driver GC root");
        check(glPkgIcd.equals(
                GuestConfigLogic.resolveVirtualPath("/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json", glLinks)),
            "resolves ICD JSON leaf through 4-hop default-opengl-driver + buildEnv symlink chain");

        /* 14. 6-arg buildGpuProfile with closed safe GPU quirk env allowlist & wl-dmabuf gating */
        check(GuestConfigLogic.isSafeGpuEnvKey("TU_DEBUG")
            && GuestConfigLogic.isSafeGpuEnvKey("PANVK_KBASE_DRI3")
            && GuestConfigLogic.isSafeGpuEnvKey("MESA_VK_WSI_PRESENT_MODE")
            && GuestConfigLogic.isSafeGpuEnvKey("VK_LOADER_DEBUG")
            && GuestConfigLogic.isSafeGpuEnvKey("DRI_PRIME"),
            "isSafeGpuEnvKey accepts closed GPU quirk allowlist keys");
        check(!GuestConfigLogic.isSafeGpuEnvKey("LD_PRELOAD")
            && !GuestConfigLogic.isSafeGpuEnvKey("PATH")
            && !GuestConfigLogic.isSafeGpuEnvKey("ORONIX_DISABLE_VGBM")
            && !GuestConfigLogic.isSafeGpuEnvKey("VK_DRIVER_FILES")
            && !GuestConfigLogic.isSafeGpuEnvKey("tu_debug")
            && !GuestConfigLogic.isSafeGpuEnvKey(null),
            "isSafeGpuEnvKey rejects dangerous/non-allowlisted keys");
        check(GuestConfigLogic.isSafeGpuEnvValue("1")
            && GuestConfigLogic.isSafeGpuEnvValue("sysmem,noconform")
            && !GuestConfigLogic.isSafeGpuEnvValue("1;id")
            && !GuestConfigLogic.isSafeGpuEnvValue("$(whoami)")
            && !GuestConfigLogic.isSafeGpuEnvValue("a b")
            && !GuestConfigLogic.isSafeGpuEnvValue("a'b")
            && !GuestConfigLogic.isSafeGpuEnvValue("a\nb")
            && !GuestConfigLogic.isSafeGpuEnvValue(""),
            "isSafeGpuEnvValue rejects shell metacharacters and whitespace");

        Map<String, String> mixedQuirkEnv = new java.util.LinkedHashMap<>();
        mixedQuirkEnv.put("PANVK_KBASE_DRI3", "1");
        mixedQuirkEnv.put("TU_DEBUG", "sysmem,noconform");
        mixedQuirkEnv.put("LD_PRELOAD", "/evil.so");
        mixedQuirkEnv.put("PATH", "/evil/bin");
        mixedQuirkEnv.put("ORONIX_TOKEN", "leak");
        mixedQuirkEnv.put("TU_INJECT", "1;rm -rf /");
        mixedQuirkEnv.put("MESA_VK_BAD", "$(id)");

        String packIcd = "/run/oronix/gpu/current/icd.json";
        String gpPackQuirks = GuestConfigLogic.buildGpuProfile(packIcd, true, true, true, false, mixedQuirkEnv);
        int gateIdx = gpPackQuirks.indexOf("if [ -e /run/user/0/" + GuestConfigLogic.WL_DMABUF_MARKER + " ]; then\n");
        int elseIdx = gpPackQuirks.indexOf("else\n");
        int panvkExpIdx = gpPackQuirks.indexOf("  export PANVK_KBASE_DRI3='1'\n");
        int tuExpIdx = gpPackQuirks.indexOf("  export TU_DEBUG='sysmem,noconform'\n");
        check(gateIdx >= 0 && elseIdx > gateIdx
            && panvkExpIdx > gateIdx && panvkExpIdx < elseIdx
            && tuExpIdx > gateIdx && tuExpIdx < elseIdx
            && gpPackQuirks.contains("  unset PANVK_KBASE_DRI3 TU_DEBUG\n")
            && !gpPackQuirks.contains("/evil.so")
            && !gpPackQuirks.contains("/evil/bin")
            && !gpPackQuirks.contains("ORONIX_TOKEN")
            && !gpPackQuirks.contains("TU_INJECT")
            && !gpPackQuirks.contains("MESA_VK_BAD"),
            "buildGpuProfile(6-arg) exports only safe GPU quirk vars inside wl-dmabuf gate and unsets in else");

        String gpCustomQuirks = GuestConfigLogic.buildGpuProfile("/opt/custom/icd.json", false, false, false, true, mixedQuirkEnv);
        check(gpCustomQuirks.contains("export PANVK_KBASE_DRI3='1'\n")
            && gpCustomQuirks.contains("export TU_DEBUG='sysmem,noconform'\n")
            && !gpCustomQuirks.contains(GuestConfigLogic.WL_DMABUF_MARKER)
            && !gpCustomQuirks.contains("/evil.so")
            && !gpCustomQuirks.contains("TU_INJECT"),
            "buildGpuProfile(6-arg) customIcd exports safe quirk vars unconditionally and drops unsafe entries");

        String gpLegacyPanvkDedup = GuestConfigLogic.buildGpuProfile(
            panvkIcd, false, false, false, false, Collections.singletonMap("PANVK_KBASE_DRI3", "1"));
        check(countSubstr(gpLegacyPanvkDedup, "PANVK_KBASE_DRI3=") == 1
            && countSubstr(gpLegacyPanvkDedup, "unset PANVK_KBASE_DRI3") == 1,
            "buildGpuProfile(6-arg) does not duplicate PANVK_KBASE_DRI3 for legacy PanVK ICD");

        if (new File("/bin/sh").canExecute()) {
            File tmpRt = java.nio.file.Files.createTempDirectory("oronix-pack-quirk-").toFile();
            try {
                String rwPack = gpPackQuirks.replace("/run/user/0", tmpRt.getAbsolutePath());
                ProcessBuilder pbOff = new ProcessBuilder("/bin/sh", "-c",
                    rwPack + "printf 'VK=%s|DRI3=%s|TU=%s' \"${VK_DRIVER_FILES:-unset}\" \"${PANVK_KBASE_DRI3:-unset}\" \"${TU_DEBUG:-unset}\"");
                pbOff.environment().put("VK_DRIVER_FILES", "/stale");
                pbOff.environment().put("PANVK_KBASE_DRI3", "stale");
                pbOff.environment().put("TU_DEBUG", "stale");
                Process pOff = pbOff.start();
                String outOff = new String(pOff.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                check(pOff.waitFor() == 0 && "VK=unset|DRI3=unset|TU=unset".equals(outOff),
                    "absent wl-dmabuf unsets managed pack ICD and quirk vars: " + outOff);

                java.nio.file.Files.write(new File(tmpRt, GuestConfigLogic.WL_DMABUF_MARKER).toPath(),
                    "1\n".getBytes(StandardCharsets.UTF_8));
                ProcessBuilder pbOn = new ProcessBuilder("/bin/sh", "-c",
                    rwPack + "printf 'VK=%s|DRI3=%s|TU=%s' \"${VK_DRIVER_FILES:-unset}\" \"${PANVK_KBASE_DRI3:-unset}\" \"${TU_DEBUG:-unset}\"");
                pbOn.environment().remove("VK_DRIVER_FILES");
                pbOn.environment().remove("PANVK_KBASE_DRI3");
                pbOn.environment().remove("TU_DEBUG");
                Process pOn = pbOn.start();
                String outOn = new String(pOn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                check(pOn.waitFor() == 0 && ("VK=" + packIcd + "|DRI3=1|TU=sysmem,noconform").equals(outOn),
                    "present wl-dmabuf exports managed pack ICD and safe quirk vars: " + outOn);
            } finally {
                deleteRec(tmpRt);
            }
        }

        /* 15. Software Lavapipe Vulkan ICD detection & profile isolation (never Zink / zinkkopper / vGBM) */
        check(GuestConfigLogic.isSoftwareVkIcdSpec(GuestConfigLogic.LVP_VK_ICD)
            && GuestConfigLogic.isSoftwareVkIcdSpec("/etc/vulkan/LVP_icd.json")
            && GuestConfigLogic.isSoftwareVkIcdSpec("/etc/vulkan/lvp.json")
            && GuestConfigLogic.isSoftwareVkIcdSpec("/usr/share/vulkan/icd.d/swrast_icd.json")
            && GuestConfigLogic.isSoftwareVkIcdSpec(GuestConfigLogic.LVP_VK_ICD + ":/tmp/swrast_icd.json")
            && !GuestConfigLogic.isSoftwareVkIcdSpec(sampleIcd)
            && !GuestConfigLogic.isSoftwareVkIcdSpec(GuestConfigLogic.LVP_VK_ICD + ":" + sampleIcd)
            && !GuestConfigLogic.isSoftwareVkIcdSpec(sampleIcd + ":" + GuestConfigLogic.LVP_VK_ICD)
            && !GuestConfigLogic.isSoftwareVkIcdSpec(null)
            && !GuestConfigLogic.isSoftwareVkIcdSpec("")
            && !GuestConfigLogic.isSoftwareVkIcdSpec(":"),
            "isSoftwareVkIcdSpec accurately distinguishes software-only vs hardware/mixed ICD specs");

        String gpLvp = GuestConfigLogic.buildGpuProfile(GuestConfigLogic.LVP_VK_ICD, true, true, true, false, mixedQuirkEnv);
        check(!gpLvp.contains(GuestConfigLogic.WL_DMABUF_MARKER)
            && !gpLvp.contains("MESA_LOADER_DRIVER_OVERRIDE=zink")
            && !gpLvp.contains("GALLIUM_DRIVER=zink")
            && !gpLvp.contains(GuestConfigLogic.ZINK_SHIM_GUEST)
            && gpLvp.contains("unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER")
            && gpLvp.contains(GuestConfigLogic.VGBM_SHIM_GUEST)
            && !gpLvp.contains("TU_DEBUG"),
            "managed software Lavapipe profile omits wl-dmabuf gate, Zink, zinkkopper, and HW quirks while stripping vGBM");

        String gpCustomLvp = GuestConfigLogic.buildGpuProfile(GuestConfigLogic.LVP_VK_ICD, true, true, true, true, null);
        check(gpCustomLvp.contains("export VK_DRIVER_FILES=")
            && gpCustomLvp.contains(GuestConfigLogic.WL_DMABUF_MARKER),
            "explicit customIcd=true retains explicit user semantics");

        if (new File("/bin/sh").canExecute()) {
            File tmpLvp = java.nio.file.Files.createTempDirectory("oronix-lvp-prof-").toFile();
            try {
                File fakeLvp = new File(tmpLvp, "lvp_icd.aarch64.json");
                String vgbmPath = tmpLvp.getAbsolutePath() + "/libvgbm.so";
                String rwLvp = GuestConfigLogic.buildGpuProfile(fakeLvp.getAbsolutePath(), true, true, true)
                    .replace(GuestConfigLogic.VGBM_SHIM_GUEST, vgbmPath);

                /* Missing lvp_icd file: unsets VK vars and stale Zink vars */
                check("VK=unset|ICD=unset|DRI3=stale|MESA=unset|GAL=unset".equals(evalGpuEnv(rwLvp, true)),
                    "managed Lavapipe profile unsets VK/Zink when lvp_icd file is missing: " + evalGpuEnv(rwLvp, true));

                /* Readable lvp_icd file: exports VK vars even without wl-dmabuf, unsets Zink, strips libvgbm.so */
                java.nio.file.Files.write(fakeLvp.toPath(), "{}\n".getBytes(StandardCharsets.UTF_8));
                check(("VK=" + fakeLvp.getAbsolutePath() + "|ICD=" + fakeLvp.getAbsolutePath()
                        + "|DRI3=stale|MESA=unset|GAL=unset").equals(evalGpuEnv(rwLvp, true)),
                    "managed Lavapipe profile exports VK vars and clears Zink when readable: " + evalGpuEnv(rwLvp, true));
                check("/opt/keep.so".equals(evalGpuProfilePreload(vgbmPath + ":/opt/keep.so", rwLvp)),
                    "managed Lavapipe profile strips inherited libvgbm.so without injecting zinkkopper");
            } finally {
                deleteRec(tmpLvp);
            }

            /* 16. Fallback user-dirs.dirs initialization snippet (pre-v0.5.7 instances) */
            String fallbackUserDirs = GuestConfigLogic.buildFallbackUserDirsProfile();
            File tmpHome = java.nio.file.Files.createTempDirectory("oronix-udirs-").toFile();
            try {
                File homeDir = new File(tmpHome, "home");
                check(homeDir.mkdirs(), "created temp home");

                /* First run under set -eu creates standard XDG folders and user-dirs.dirs */
                ProcessBuilder pbUd1 = new ProcessBuilder("/bin/sh", "-eu", "-c", fallbackUserDirs);
                pbUd1.environment().put("HOME", homeDir.getAbsolutePath());
                pbUd1.environment().remove("XDG_CONFIG_HOME");
                check(pbUd1.start().waitFor() == 0, "fallback user-dirs exits 0 on fresh HOME under set -eu");
                File udFile = new File(homeDir, ".config/user-dirs.dirs");
                check(udFile.isFile() && new File(homeDir, "Downloads").isDirectory()
                    && new File(homeDir, "Documents").isDirectory(),
                    "fallback user-dirs creates user-dirs.dirs and XDG directories");
                String udContent = new String(java.nio.file.Files.readAllBytes(udFile.toPath()), StandardCharsets.UTF_8);
                check(udContent.contains("XDG_DOWNLOAD_DIR=\"$HOME/Downloads\"\n")
                    && udContent.contains("XDG_DOCUMENTS_DIR=\"$HOME/Documents\"\n")
                    && udContent.contains("XDG_DESKTOP_DIR=\"$HOME/Desktop\"\n"),
                    "fallback user-dirs writes literal $HOME XDG entries");

                /* Second run preserves existing customized user-dirs.dirs */
                String customUd = "XDG_DOWNLOAD_DIR=\"$HOME/CustomDl\"\n";
                java.nio.file.Files.write(udFile.toPath(), customUd.getBytes(StandardCharsets.UTF_8));
                ProcessBuilder pbUd2 = new ProcessBuilder("/bin/sh", "-eu", "-c", fallbackUserDirs);
                pbUd2.environment().put("HOME", homeDir.getAbsolutePath());
                pbUd2.environment().remove("XDG_CONFIG_HOME");
                check(pbUd2.start().waitFor() == 0, "fallback user-dirs idempotent under set -eu");
                check(customUd.equals(new String(java.nio.file.Files.readAllBytes(udFile.toPath()), StandardCharsets.UTF_8)),
                    "fallback user-dirs never overwrites existing user-dirs.dirs");

                /* Missing/unset HOME exits 0 cleanly under set -eu */
                ProcessBuilder pbUdMissing = new ProcessBuilder("/bin/sh", "-eu", "-c", fallbackUserDirs);
                pbUdMissing.environment().put("HOME", new File(tmpHome, "nonexistent").getAbsolutePath());
                check(pbUdMissing.start().waitFor() == 0, "fallback user-dirs handles missing HOME under set -eu");
                ProcessBuilder pbUdUnset = new ProcessBuilder("/bin/sh", "-eu", "-c", fallbackUserDirs);
                pbUdUnset.environment().remove("HOME");
                check(pbUdUnset.start().waitFor() == 0, "fallback user-dirs handles unset HOME under set -eu");
            } finally {
                deleteRec(tmpHome);
            }
        }

        System.out.println("GuestConfigLogicTest: " + passed + " checks passed");
    }

    private static int countSubstr(String text, String sub) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static String evalPortalEnv(String initGtkPortal, String initGdkDebug, String snippet) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                snippet + "printf 'GTK=%s|GDK=%s' \"${GTK_USE_PORTAL:-}\" \"${GDK_DEBUG:-}\"");
            if (initGtkPortal == null) pb.environment().remove("GTK_USE_PORTAL");
            else pb.environment().put("GTK_USE_PORTAL", initGtkPortal);
            if (initGdkDebug == null) pb.environment().remove("GDK_DEBUG");
            else pb.environment().put("GDK_DEBUG", initGdkDebug);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "portal sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("portal sh eval failed: " + e.getMessage(), e);
        }
    }

    private static String evalPortalFullEnv(String initPath, String snippet) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                snippet + "printf 'PATH=%s|BROWSER=%s|GTK=%s|GDK=%s' \"${PATH:-}\" \"${BROWSER:-}\" \"${GTK_USE_PORTAL:-}\" \"${GDK_DEBUG:-}\"");
            if (initPath == null) pb.environment().remove("PATH");
            else pb.environment().put("PATH", initPath);
            pb.environment().remove("BROWSER");
            pb.environment().remove("GTK_USE_PORTAL");
            pb.environment().remove("GDK_DEBUG");
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "portal full sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("portal full sh eval failed: " + e.getMessage(), e);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private static String evalGpuEnv(String snippet) {
        return evalGpuEnv(snippet, true);
    }

    private static String evalGpuEnv(String snippet, boolean seedStale) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                snippet + "printf 'VK=%s|ICD=%s|DRI3=%s|MESA=%s|GAL=%s' "
                    + "\"${VK_DRIVER_FILES:-unset}\" \"${VK_ICD_FILENAMES:-unset}\" "
                    + "\"${PANVK_KBASE_DRI3:-unset}\" \"${MESA_LOADER_DRIVER_OVERRIDE:-unset}\" "
                    + "\"${GALLIUM_DRIVER:-unset}\"");
            if (seedStale) {
                pb.environment().put("VK_DRIVER_FILES", "/stale/icd.json");
                pb.environment().put("VK_ICD_FILENAMES", "/stale/icd.json");
                pb.environment().put("PANVK_KBASE_DRI3", "stale");
                pb.environment().put("MESA_LOADER_DRIVER_OVERRIDE", "stale");
                pb.environment().put("GALLIUM_DRIVER", "stale");
            } else {
                pb.environment().remove("VK_DRIVER_FILES");
                pb.environment().remove("VK_ICD_FILENAMES");
                pb.environment().remove("PANVK_KBASE_DRI3");
                pb.environment().remove("MESA_LOADER_DRIVER_OVERRIDE");
                pb.environment().remove("GALLIUM_DRIVER");
            }
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "gpu env sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("gpu env sh eval failed: " + e.getMessage(), e);
        }
    }

    private static String evalGpuProfilePreload(String initialPreload, String snippet) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                snippet + "printf '%s' \"${LD_PRELOAD-UNSET}\"");
            if (initialPreload == null) pb.environment().remove("LD_PRELOAD");
            else pb.environment().put("LD_PRELOAD", initialPreload);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "gpu profile sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("gpu profile sh eval failed: " + e.getMessage(), e);
        }
    }

    private static String runVgbmWrapper(File wrapFile, File fakeBin, String initPreload,
                                         String vkIcd, String disableVgbm, String... extraArgs) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("/bin/sh");
            cmd.add(wrapFile.getAbsolutePath());
            cmd.add(fakeBin.getAbsolutePath());
            cmd.addAll(Arrays.asList(extraArgs));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (initPreload == null) pb.environment().remove("LD_PRELOAD");
            else pb.environment().put("LD_PRELOAD", initPreload);
            if (vkIcd == null) pb.environment().remove("VK_DRIVER_FILES");
            else pb.environment().put("VK_DRIVER_FILES", vkIcd);
            pb.environment().remove("VK_ICD_FILENAMES");
            if (disableVgbm == null) pb.environment().remove("ORONIX_DISABLE_VGBM");
            else pb.environment().put("ORONIX_DISABLE_VGBM", disableVgbm);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "vgbm wrapper exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("vgbm wrapper eval failed: " + e.getMessage(), e);
        }
    }

    private static String evalXdgConfigDirs(String initial, String snippet) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", snippet + "printf '%s' \"$XDG_CONFIG_DIRS\"");
            if (initial == null) pb.environment().remove("XDG_CONFIG_DIRS");
            else pb.environment().put("XDG_CONFIG_DIRS", initial);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            check(rc == 0, "sh exit " + rc);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("sh eval failed: " + e.getMessage(), e);
        }
    }
}
