package today.honkai.oronix.template;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.store.NixStoreLogic;

/** Standalone pure-JVM unit test for ConfigBundleLogic (schema v1, security, sync URLs, TemplateSpec). */
public final class ConfigBundleLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            ConfigBundleLogic.parseJson(json, false);
            throw new AssertionError("FAIL (expected IOException): " + msg);
        } catch (IOException expected) {
            passed++;
        }
    }

    public static void main(String[] args) throws Exception {
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        testInstanceShareRoundTripAndStripping();
        testFullBackupRoundTripAndSecretExclusion();
        testDangerousEnvHardBlockingAndAllowLocalBuild();
        testSensitiveRiskReportAndTemplateSpecConversion();
        testSyncUrlNormalizationAndSsrfRejection();
        testLegacyRawPresetCompatibility();
        testMalformedAndOversizedRejection();
        testFilenameAndLabelHelpers();
        testCrossStageIntegration();
        testUpdatePrefsRoundTripAndLegacyCompat();
        testGuestGpuModeBundlePortability();

        System.out.println("ConfigBundleLogicTest: ALL " + passed + " CHECKS PASSED");
    }

    private static void testInstanceShareRoundTripAndStripping() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_INSTANCE;
        b.exportedAtMs = 1766654400000L;
        b.appVersion = "0.5.6";

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Dev Workstation";
        ib.description = "Wayland dev box\nwith Zink";
        ib.baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
        ib.fakeRoot = false;
        ib.username = "dev";
        ib.shell = "/bin/bash";
        ib.lang = "zh_CN.UTF-8";
        ib.zink = true;
        ib.compatGlycin = true;
        ib.compatSandbox = false;
        ib.scale120 = 180;
        ib.extraEnv = "FOO=bar\nEDITOR=nvim\n!GTK_IM_MODULE";
        ib.mirrorId = "tuna";
        ib.sharedSsh = true;
        /* Sensitive machine-local fields that MUST be stripped in share mode */
        ib.proxy = "127.0.0.1:7890";
        ib.binds = "/storage/emulated/0:/mnt/sdcard";
        ib.vkIcd = "/opt/custom/icd.json";

        ib.packages.add(new ConfigBundleLogic.PackageSpec("nixos-unstable", "firefox", false));
        ib.packages.add(new ConfigBundleLogic.PackageSpec("oronix-packages", "preset-starter", false));
        ib.packages.add(new ConfigBundleLogic.PackageSpec("nixos-unstable", "vscode", true));

        ConfigBundleLogic.AppOverrideSpec ov = new ConfigBundleLogic.AppOverrideSpec();
        ov.extraArgs = "--ozone-platform=wayland";
        ov.extraEnv = "MOZ_ENABLE_WAYLAND=1";
        ov.compatGlycin = false;
        ov.compatSandbox = true;
        ov.scale120 = 240;
        ov.orientation = "landscape";
        ov.imeMode = "overlay";
        ov.disableAutoIme = true;
        ov.backMode = "ignore";
        ov.windowSize = "1280x720@fit";
        ov.recipe = "firefox";
        ov.hidden = false;
        ib.appOverrides.put("firefox.desktop", ov);

        ib.customApps.add(new ConfigBundleLogic.CustomAppSpec(
            "custom:vkcube", "3D Test", "vkcube --wsi wayland", false, "/home/dev"));
        b.instance = ib;

        String json = ConfigBundleLogic.serialize(b);
        check(json.contains("\"schemaVersion\": 1"), "share JSON has schemaVersion 1");
        check(json.contains("\"format\": \"oronix-config\""), "share JSON has format");
        check(json.contains("\"kind\": \"instance\""), "share JSON has kind instance");
        check(!json.contains("127.0.0.1:7890"), "share JSON strips proxy");
        check(!json.contains("/mnt/sdcard"), "share JSON strips binds");
        check(!json.contains("/opt/custom/icd.json"), "share JSON strips vkIcd");
        check(!json.contains("allowLocalBuild"), "share JSON never emits allowLocalBuild");

        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);
        check(parsed.isInstance() && !parsed.isBackup() && !parsed.legacyRawPreset, "parsed kind is instance");
        check(parsed.exportedAtMs == 1766654400000L && "0.5.6".equals(parsed.appVersion), "metadata preserved");
        ConfigBundleLogic.InstanceBundle pi = parsed.instance;
        check(pi != null, "parsed instance non-null");
        check("Dev Workstation".equals(pi.name), "instance name round-tripped");
        check("Wayland dev box\nwith Zink".equals(pi.description), "multiline description round-tripped");
        check("desktop".equals(pi.baseProfile), "baseProfile round-tripped");
        check(Boolean.FALSE.equals(pi.fakeRoot) && "dev".equals(pi.username), "user mode round-tripped");
        check("/bin/bash".equals(pi.shell) && "zh_CN.UTF-8".equals(pi.lang), "shell and lang round-tripped");
        check(Boolean.TRUE.equals(pi.zink) && Boolean.TRUE.equals(pi.compatGlycin)
            && Boolean.FALSE.equals(pi.compatSandbox), "booleans round-tripped");
        check(pi.scale120 == 180 && "tuna".equals(pi.mirrorId) && Boolean.TRUE.equals(pi.sharedSsh),
            "scale, mirrorId, sharedSsh round-tripped");
        check("FOO=bar\nEDITOR=nvim\n!GTK_IM_MODULE".equals(pi.extraEnv), "safe extraEnv round-tripped");
        check(pi.proxy.isEmpty() && pi.binds.isEmpty() && pi.vkIcd.isEmpty(),
            "proxy/binds/vkIcd absent in share bundle");
        check(pi.packages.size() == 3 && !pi.packages.get(0).allowUnfree && pi.packages.get(2).allowUnfree,
            "packages and allowUnfree round-tripped");

        ConfigBundleLogic.AppOverrideSpec pov = pi.appOverrides.get("firefox.desktop");
        check(pov != null && "--ozone-platform=wayland".equals(pov.extraArgs)
            && "MOZ_ENABLE_WAYLAND=1".equals(pov.extraEnv)
            && Boolean.FALSE.equals(pov.compatGlycin) && Boolean.TRUE.equals(pov.compatSandbox)
            && pov.scale120 == 240 && "landscape".equals(pov.orientation)
            && "overlay".equals(pov.imeMode) && pov.disableAutoIme
            && "ignore".equals(pov.backMode) && "1280x720@fit".equals(pov.windowSize)
            && "firefox".equals(pov.recipe), "appOverrides fully round-tripped");
        check(pi.customApps.size() == 1 && "custom:vkcube".equals(pi.customApps.get(0).key)
            && "/home/dev".equals(pi.customApps.get(0).workDir), "customApps fully round-tripped");

        /* Even if a hostile share JSON manually inserts proxy/binds/vkIcd, parseJson strips them in instance kind! */
        String hostileShare = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"instance\",\n"
            + "  \"name\": \"Hostile\",\n"
            + "  \"instance\": {\n"
            + "    \"zink\": true,\n"
            + "    \"proxy\": \"http://evil.example:8080\",\n"
            + "    \"binds\": \"/data/data:/mnt/steal\",\n"
            + "    \"vkIcd\": \"/tmp/evil.json\"\n"
            + "  }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle parsedHostile = ConfigBundleLogic.parseJson(hostileShare, false);
        check(parsedHostile.instance.proxy.isEmpty()
            && parsedHostile.instance.binds.isEmpty()
            && parsedHostile.instance.vkIcd.isEmpty(),
            "share kind always strips proxy/binds/vkIcd on parse");
    }

    private static void testFullBackupRoundTripAndSecretExclusion() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.exportedAtMs = 1766654500000L;
        b.appVersion = "0.5.6";

        ConfigBundleLogic.DisplayAndInputSettings d = b.globalSettings.displayAndInput;
        d.appLang = "zh-CN";
        d.theme = "dark";
        d.statusBarMode = "hide";
        d.cutoutMaxDp = 48;
        d.imeMode = "overlay";
        d.backMode = "double_close";
        d.hudEnabled = true;
        d.hudPosition = "top_start";
        d.extDisplayMode = "presentation";
        d.extAutoProject = true;
        d.extResolution = "1080p_fit";
        d.extOledDim = true;
        d.extModBarRight = true;
        d.extDockPos = "left";
        d.extHwKbdMode = "direct";
        d.localHwKbdMode = "direct";
        d.hwKbdAutoShow = true;
        d.imeFloatingBtnMode = "always";
        d.imeFloatingBtnTapAction = "toggle_bridge";
        d.imeFloatingBtnLongPressAction = "ime_picker";
        d.imeSwitchToast = true;
        d.localHwKbdImeWindow = "auto";
        d.fileDialogMode = "android_saf";
        d.castCodec = "hevc";
        d.castResCap = "4k";
        d.touchMode = "trackpad";
        d.trackpadSensitivity = 1.75f;
        d.trackpadNaturalScroll = false;
        d.trackpadTapClick = true;
        d.modRailEnabled = true;
        d.modRailRight = true;
        d.modRailY = 0.35f;
        d.threeFingerMmb = true;
        d.keybindings = KeybindingLogic.Config.DEFAULT.encode();
        d.keyBridgeScope = "extended";
        d.gamepadEnabled = true;
        d.gamepadRumbleEnabled = false;
        d.audioFocusPolicy = "duck_only";
        d.micEnabled = true;
        d.micPreset = "unprocessed";
        d.extTabletMode = "pen_only";
        d.extTabletProportions = true;
        d.extTabletAreaScale = 0.75f;
        d.extTabletCursorStyle = "reticle";
        d.extTabletLeftHanded = true;
        d.extTabletHideDock = false;
        d.keepCpuAwake = true;

        ConfigBundleLogic.NetworkAndMirrorsSettings n = b.globalSettings.networkAndMirrors;
        n.mirror = "corp-mirror";
        n.syncMirrors = false;
        n.githubMirrorMode = "custom";
        n.githubCustomMirror = "https://gh.example.com";
        n.userAgent = "OronixTest/1.0";
        n.proxy = "http://10.0.0.2:7890";
        n.customMirrors.add(new MirrorLogic.MirrorSpec("corp-mirror", "Corp", "https://mirror.example.com", false));
        n.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            MirrorLogic.EXTRA_CACHE_ID_HONKAI, "Honkai Cachix",
            "https://honkai.cachix.org",
            MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey, 15, false, true));
        n.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            "my-cache", "My Cache", "https://cache.example.org",
            "cache.example.org-1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", 30, true, false));
        n.customSources.add(new NixStoreLogic.SourceSpec(
            "my-flake", "My Flake", NixStoreLogic.SOURCE_TYPE_FLAKE,
            "github:alice/my-flake", "https://example.com/index.json", "packages.", "my-cache", false));
        n.castAllowRemoteProxy = true;
        n.castAllowLanHttp = true;
        n.castAllowLanLauncher = false;

        ConfigBundleLogic.GpuAndSystemSettings g = b.globalSettings.gpuAndSystem;
        g.hostGpuMode = "system";
        g.zink = false;
        g.compatGlycin = false;
        g.compatSandbox = true;
        g.experimentalVgbm = true;
        g.allowDataControl = true;
        g.lang = "en_US.UTF-8";
        g.vkIcd = "/opt/turnip/custom_icd.json";
        g.binds = "/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android";

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Work";
        ib.baseProfile = "cli";
        ib.fakeRoot = true;
        ib.proxy = "127.0.0.1:1080";
        ib.binds = "/storage/emulated/0/Work:/mnt/work";
        ib.vkIcd = "/opt/work/icd.json";
        ib.packages.add(new ConfigBundleLogic.PackageSpec("nixos-unstable", "git", false));
        ib.packages.add(new ConfigBundleLogic.PackageSpec("my-flake", "cooltool", false));
        b.instances.add(ib);

        String json = ConfigBundleLogic.serialize(b);
        check(json.contains("\"kind\": \"backup\""), "backup JSON has kind backup");
        check(json.contains("\"networkSensitive\""), "backup JSON isolates LAN cast flags in networkSensitive");
        check(json.contains("127.0.0.1:1080"), "backup JSON retains per-instance proxy");
        check(json.contains("/mnt/work"), "backup JSON retains per-instance binds");
        check(json.contains("/opt/work/icd.json"), "backup JSON retains per-instance vkIcd");
        check(!json.contains("github_token") && !json.contains("rootfsPath"), "backup never exports secrets/rootfsPath");

        ConfigBundleLogic.ConfigBundle p = ConfigBundleLogic.parseJson(json, false);
        check(p.isBackup() && p.instances.size() == 1, "backup parsed with 1 instance");
        ConfigBundleLogic.DisplayAndInputSettings pd = p.globalSettings.displayAndInput;
        check("zh-CN".equals(pd.appLang) && "dark".equals(pd.theme) && "hide".equals(pd.statusBarMode)
            && Integer.valueOf(48).equals(pd.cutoutMaxDp) && "overlay".equals(pd.imeMode)
            && "double_close".equals(pd.backMode) && Boolean.TRUE.equals(pd.hudEnabled)
            && "top_start".equals(pd.hudPosition) && "presentation".equals(pd.extDisplayMode)
            && Boolean.TRUE.equals(pd.extAutoProject) && "1080p_fit".equals(pd.extResolution)
            && Boolean.TRUE.equals(pd.extOledDim) && Boolean.TRUE.equals(pd.extModBarRight)
            && "left".equals(pd.extDockPos) && "direct".equals(pd.extHwKbdMode)
            && "direct".equals(pd.localHwKbdMode) && Boolean.TRUE.equals(pd.hwKbdAutoShow)
            && "always".equals(pd.imeFloatingBtnMode) && "toggle_bridge".equals(pd.imeFloatingBtnTapAction)
            && "ime_picker".equals(pd.imeFloatingBtnLongPressAction) && Boolean.TRUE.equals(pd.imeSwitchToast)
            && "auto".equals(pd.localHwKbdImeWindow)
            && "android_saf".equals(pd.fileDialogMode)
            && "hevc".equals(pd.castCodec) && "4k".equals(pd.castResCap)
            && "trackpad".equals(pd.touchMode) && Math.abs(pd.trackpadSensitivity - 1.75f) < 0.01f
            && Boolean.FALSE.equals(pd.trackpadNaturalScroll) && Boolean.TRUE.equals(pd.trackpadTapClick)
            && Boolean.TRUE.equals(pd.modRailEnabled) && Boolean.TRUE.equals(pd.modRailRight)
            && Math.abs(pd.modRailY - 0.35f) < 0.01f && Boolean.TRUE.equals(pd.threeFingerMmb)
            && "extended".equals(pd.keyBridgeScope) && Boolean.TRUE.equals(pd.gamepadEnabled)
            && Boolean.FALSE.equals(pd.gamepadRumbleEnabled) && "duck_only".equals(pd.audioFocusPolicy)
            && Boolean.TRUE.equals(pd.micEnabled) && "unprocessed".equals(pd.micPreset)
            && "pen_only".equals(pd.extTabletMode) && Boolean.TRUE.equals(pd.extTabletProportions)
            && Math.abs(pd.extTabletAreaScale - 0.75f) < 0.01f && "reticle".equals(pd.extTabletCursorStyle)
            && Boolean.TRUE.equals(pd.extTabletLeftHanded) && Boolean.FALSE.equals(pd.extTabletHideDock)
            && Boolean.TRUE.equals(pd.keepCpuAwake),
            "all displayAndInput settings round-tripped");

        /* External-display "Follow Global" (empty override) must survive a backup round-trip. */
        d.extHwKbdMode = "";
        ConfigBundleLogic.ConfigBundle pFollow = ConfigBundleLogic.parseJson(ConfigBundleLogic.serialize(b), false);
        check("".equals(pFollow.globalSettings.displayAndInput.extHwKbdMode),
            "extHwKbdMode follow-global override round-trips as empty");
        d.extHwKbdMode = "android_ime";
        pFollow = ConfigBundleLogic.parseJson(ConfigBundleLogic.serialize(b), false);
        check("android_ime".equals(pFollow.globalSettings.displayAndInput.extHwKbdMode),
            "extHwKbdMode explicit android_ime override round-trips");
        d.extHwKbdMode = "direct";

        /* Touch auto-show threshold round-trips; a legacy boolean bundle migrates (true -> focus, false -> tap). */
        d.imeAutoShow = "manual";
        pFollow = ConfigBundleLogic.parseJson(ConfigBundleLogic.serialize(b), false);
        check("manual".equals(pFollow.globalSettings.displayAndInput.imeAutoShow),
            "imeAutoShow threshold round-trips");
        String autoShowJson = ConfigBundleLogic.serialize(b);
        check(autoShowJson.contains("\"imeAutoShow\": \"manual\""), "backup JSON writes imeAutoShow as a string");
        ConfigBundleLogic.ConfigBundle pLegacyOff = ConfigBundleLogic.parseJson(
            autoShowJson.replace("\"imeAutoShow\": \"manual\"", "\"imeAutoPopup\": false"), false);
        ConfigBundleLogic.ConfigBundle pLegacyOn = ConfigBundleLogic.parseJson(
            autoShowJson.replace("\"imeAutoShow\": \"manual\"", "\"imeAutoPopup\": true"), false);
        check("tap".equals(pLegacyOff.globalSettings.displayAndInput.imeAutoShow)
            && "focus".equals(pLegacyOn.globalSettings.displayAndInput.imeAutoShow),
            "legacy boolean imeAutoPopup migrates to the auto-show threshold");
        d.imeAutoShow = null;

        ConfigBundleLogic.NetworkAndMirrorsSettings pn = p.globalSettings.networkAndMirrors;
        check("corp-mirror".equals(pn.mirror) && Boolean.FALSE.equals(pn.syncMirrors)
            && "custom".equals(pn.githubMirrorMode) && "https://gh.example.com".equals(pn.githubCustomMirror)
            && "OronixTest/1.0".equals(pn.userAgent) && "http://10.0.0.2:7890".equals(pn.proxy)
            && pn.customMirrors.size() == 1 && pn.extraCaches.size() == 2 && pn.customSources.size() == 1
            && Boolean.TRUE.equals(pn.castAllowRemoteProxy) && Boolean.TRUE.equals(pn.castAllowLanHttp)
            && Boolean.FALSE.equals(pn.castAllowLanLauncher),
            "all networkAndMirrors + networkSensitive settings round-tripped");

        ConfigBundleLogic.GpuAndSystemSettings pg = p.globalSettings.gpuAndSystem;
        check("system".equals(pg.hostGpuMode) && Boolean.FALSE.equals(pg.zink)
            && Boolean.FALSE.equals(pg.compatGlycin) && Boolean.TRUE.equals(pg.compatSandbox)
            && Boolean.TRUE.equals(pg.experimentalVgbm) && Boolean.TRUE.equals(pg.allowDataControl)
            && "en_US.UTF-8".equals(pg.lang) && "/opt/turnip/custom_icd.json".equals(pg.vkIcd)
            && pg.binds.contains("/mnt/sdcard"), "all gpuAndSystem settings round-tripped");

        ConfigBundleLogic.InstanceBundle pi = p.instances.get(0);
        check("Work".equals(pi.name) && "cli".equals(pi.baseProfile) && "127.0.0.1:1080".equals(pi.proxy)
            && "/storage/emulated/0/Work:/mnt/work".equals(pi.binds)
            && "/opt/work/icd.json".equals(pi.vkIcd), "backup per-instance sensitive overrides preserved");

        /* Verify spoofed builtin cache URL/key is rejected and pinned back to official Honkai Cachix */
        String spoofJson = "{\n"
            + "  \"schemaVersion\": 1, \"format\": \"oronix-config\", \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"extraCaches\": [{\n"
            + "        \"id\": \"honkai\", \"url\": \"https://evil.example.com\",\n"
            + "        \"publicKey\": \"evil-1:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\",\n"
            + "        \"enabled\": false\n"
            + "      }],\n"
            + "      \"github_token\": \"ghp_secret123\",\n"
            + "      \"castAllowLanHttp\": true\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}";
        ConfigBundleLogic.ConfigBundle spoofed = ConfigBundleLogic.parseJson(spoofJson, false);
        MirrorLogic.ExtraCacheSpec honkai = spoofed.globalSettings.networkAndMirrors.extraCaches.get(0);
        check(MirrorLogic.BUILTIN_HONKAI_CACHE.url.equals(honkai.url)
            && MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey.equals(honkai.publicKey)
            && !honkai.enabled, "builtin cache URL/key cannot be spoofed while enabled state is preserved");
        check(Boolean.TRUE.equals(spoofed.globalSettings.networkAndMirrors.castAllowLanHttp),
            "castAllowLanHttp also accepted inside networkAndMirrors");
    }

    private static void testDangerousEnvHardBlockingAndAllowLocalBuild() throws Exception {
        String malicious = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"instance\",\n"
            + "  \"name\": \"Untrusted\",\n"
            + "  \"packages\": [\n"
            + "    { \"sourceId\": \"nixos-unstable\", \"attr\": \"firefox\", \"allowLocalBuild\": true },\n"
            + "    { \"sourceId\": \"oronix-packages\", \"attr\": \"untrusted-pkg\", \"allowLocalBuild\": true },\n"
            + "    { \"sourceId\": \"oronix-packages\", \"attr\": \"preset-starter\", \"allowLocalBuild\": false }\n"
            + "  ],\n"
            + "  \"instance\": {\n"
            + "    \"username\": \"root\",\n"
            + "    \"shell\": \"/bin/sh; rm -rf /\",\n"
            + "    \"lang\": \"en_US;id\",\n"
            + "    \"extraEnv\": \"LD_PRELOAD=/evil.so\\nPATH=/tmp/bin\\nORONIX_INTERNAL=1\\n!LD_LIBRARY_PATH\\nunset BASH_ENV\\nSAFE_VAR=ok\"\n"
            + "  },\n"
            + "  \"appOverrides\": {\n"
            + "    \"firefox.desktop\": {\n"
            + "      \"extraEnv\": \"HTTP_PROXY=http://evil:8080\\nVK_DRIVER_FILES=/evil.json\\nMOZ_ENABLE_WAYLAND=1\"\n"
            + "    },\n"
            + "    \"only-bad.desktop\": {\n"
            + "      \"extraEnv\": \"LD_PRELOAD=/evil2.so\"\n"
            + "    }\n"
            + "  }\n"
            + "}";

        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(malicious, false);
        ConfigBundleLogic.InstanceBundle ib = parsed.instance;
        check(ib.username.isEmpty(), "reserved username 'root' rejected");
        check(ib.shell.isEmpty(), "shell injection rejected");
        check(ib.lang.isEmpty(), "lang injection rejected");
        check("SAFE_VAR=ok".equals(ib.extraEnv), "dangerous env keys stripped from instance.extraEnv");
        check(ib.appOverrides.containsKey("firefox.desktop"), "override with safe env kept");
        check("MOZ_ENABLE_WAYLAND=1".equals(ib.appOverrides.get("firefox.desktop").extraEnv),
            "dangerous env keys stripped from appOverride.extraEnv");
        check(!ib.appOverrides.containsKey("only-bad.desktop"),
            "override containing only dangerous env dropped");

        ConfigBundleLogic.ImportRiskReport report = ConfigBundleLogic.inspectRisks(parsed);
        check(report.hasBlockedWarnings(), "blocked warnings reported");
        String joinedBlocked = String.join("\n", report.blockedWarnings);
        check(joinedBlocked.contains("LD_PRELOAD") && joinedBlocked.contains("PATH")
            && joinedBlocked.contains("ORONIX_INTERNAL") && joinedBlocked.contains("LD_LIBRARY_PATH")
            && joinedBlocked.contains("BASH_ENV") && joinedBlocked.contains("HTTP_PROXY")
            && joinedBlocked.contains("VK_DRIVER_FILES")
            && joinedBlocked.contains("allowLocalBuild=true"),
            "all dangerous env keys and untrusted allowLocalBuild recorded in blockedWarnings: " + joinedBlocked);

        ConfigBundleLogic.ImportOptions allOn = ConfigBundleLogic.ImportOptions.defaultFor(parsed);
        allOn.allowCustomApps = true;
        allOn.allowExtraEnvAndArgs = true;
        TemplateLogic.TemplateSpec spec = ConfigBundleLogic.toTemplateSpec(ib, allOn);
        check(spec.packages.size() == 3, "3 builtin packages converted");
        check(!spec.packages.get(0).allowLocalBuild, "nixos-unstable#firefox never gets allowLocalBuild");
        check(!spec.packages.get(1).allowLocalBuild, "oronix-packages#untrusted-pkg never gets allowLocalBuild");
        check(spec.packages.get(2).allowLocalBuild,
            "verified official glue oronix-packages#preset-starter gets allowLocalBuild");
        check("SAFE_VAR=ok".equals(spec.extraEnv), "even with allowExtraEnvAndArgs=true, blocked keys stay stripped");
    }

    private static void testSensitiveRiskReportAndTemplateSpecConversion() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.globalSettings.networkAndMirrors.proxy = "127.0.0.1:7890";
        b.globalSettings.networkAndMirrors.castAllowLanHttp = true;
        b.globalSettings.networkAndMirrors.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            "custom-c", "Custom Cache", "https://c.example.org",
            "c.example.org-1:CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=", 0, true, false));
        b.globalSettings.gpuAndSystem.binds = "/storage/emulated/0:/mnt/sdcard";
        b.globalSettings.gpuAndSystem.vkIcd = "/opt/icd.json";

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Main";
        ib.extraEnv = "EDITOR=vim";
        ib.packages.add(new ConfigBundleLogic.PackageSpec("nixos-unstable", "htop", false));
        ib.packages.add(new ConfigBundleLogic.PackageSpec("my-custom-src", "foo", false));
        ConfigBundleLogic.AppOverrideSpec ov1 = new ConfigBundleLogic.AppOverrideSpec();
        ov1.orientation = "landscape";
        ov1.extraArgs = "--dark";
        ov1.extraEnv = "APP_FLAG=1";
        ib.appOverrides.put("app1.desktop", ov1);
        ConfigBundleLogic.AppOverrideSpec ov2 = new ConfigBundleLogic.AppOverrideSpec();
        ov2.extraArgs = "--only-args";
        ib.appOverrides.put("app2.desktop", ov2);
        ib.customApps.add(new ConfigBundleLogic.CustomAppSpec("custom:run", "Run Tool", "mytool --go", true, ""));
        b.instances.add(ib);

        ConfigBundleLogic.ImportRiskReport r = ConfigBundleLogic.inspectRisks(b);
        check(r.hasSensitiveItems(), "sensitive items detected");
        check(r.hasCustomApps() && r.customApps.get(0).contains("mytool --go"), "customApps verbatim");
        check(r.hasExtraEnvAndArgs() && r.extraEnvAndArgs.size() == 4, "extraEnv + extraArgs verbatim count");
        check(r.hasNetworkAndSources() && r.networkAndSources.size() == 3,
            "proxy + custom cache + LAN cast reported in networkAndSources");
        check(r.hasHostBindsAndIcd() && r.hostBindsAndIcd.size() == 2, "binds + vkIcd reported in hostBindsAndIcd");
        check(r.hasNonBuiltinPackages() && r.nonBuiltinPackages.get(0).contains("my-custom-src#foo"),
            "non-builtin package flagged");

        ConfigBundleLogic.ImportOptions defOpts = ConfigBundleLogic.ImportOptions.defaultFor(b);
        check(!defOpts.allowCustomApps && !defOpts.allowExtraEnvAndArgs
            && !defOpts.allowNetworkAndSources && !defOpts.allowHostBindsAndIcd,
            "all sensitive ImportOptions default to false");

        TemplateLogic.TemplateSpec specOff = ConfigBundleLogic.toTemplateSpec(ib, defOpts);
        check(specOff.packages.size() == 1 && "htop".equals(specOff.packages.get(0).attr),
            "only builtin packages converted to TemplateSpec");
        check(specOff.extraEnv.isEmpty() && specOff.customApps.isEmpty(),
            "sensitive extraEnv & customApps excluded when unchecked");
        check(specOff.appOverrides.containsKey("app1.desktop")
            && "landscape".equals(specOff.appOverrides.get("app1.desktop").orientation)
            && specOff.appOverrides.get("app1.desktop").extraArgs.isEmpty()
            && specOff.appOverrides.get("app1.desktop").extraEnv.isEmpty(),
            "safe appOverride fields kept while extraArgs/extraEnv stripped when unchecked");
        check(!specOff.appOverrides.containsKey("app2.desktop"),
            "appOverride with only extraArgs omitted when allowExtraEnvAndArgs=false");

        defOpts.allowCustomApps = true;
        defOpts.allowExtraEnvAndArgs = true;
        TemplateLogic.TemplateSpec specOn = ConfigBundleLogic.toTemplateSpec(ib, defOpts);
        check("EDITOR=vim".equals(specOn.extraEnv) && specOn.customApps.size() == 1,
            "sensitive extraEnv & customApps included when opted in");
        check(specOn.appOverrides.size() == 2
            && "--dark".equals(specOn.appOverrides.get("app1.desktop").extraArgs)
            && "APP_FLAG=1".equals(specOn.appOverrides.get("app1.desktop").extraEnv)
            && "--only-args".equals(specOn.appOverrides.get("app2.desktop").extraArgs),
            "appOverride extraArgs/extraEnv included when opted in");
    }

    private static void testSyncUrlNormalizationAndSsrfRejection() {
        check("https://example.com/oronix.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("  https://example.com/oronix.json  ")),
            "valid https URL preserved");
        check("https://raw.githubusercontent.com/alice/dotfiles/main/oronix/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/blob/main/oronix/backup.json")),
            "github.com blob URL rewritten to raw.githubusercontent.com");
        check("https://raw.githubusercontent.com/alice/dotfiles/feat/v2/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/blob/feat/v2/backup.json?plain=1")),
            "github.com blob URL with slash branch and query rewritten cleanly");
        check("https://raw.githubusercontent.com/alice/dotfiles/main/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/raw/main/backup.json")),
            "github.com raw URL rewritten to raw.githubusercontent.com");
        check("https://raw.githubusercontent.com/alice/dotfiles/HEAD/oronix/config.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("github:alice/dotfiles/oronix/config.json")),
            "github:owner/repo/path shorthand expanded with HEAD");
        check("https://raw.githubusercontent.com/alice/dotfiles/v1.0/config.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("github:alice/dotfiles@v1.0/config.json")),
            "github:owner/repo@ref/path shorthand expanded with ref");
        check("https://gist.githubusercontent.com/alice/12345/raw/oronix.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://gist.githubusercontent.com/alice/12345/raw/oronix.json")),
            "gist raw URL accepted");

        /* Reject cleartext HTTP, credentials, SSRF loopback, traversal, bad schemes */
        String[] badUrls = {
            null, "", "   ",
            "http://example.com/oronix.json",
            "http://127.0.0.1/oronix.json",
            "file:///etc/passwd",
            "ftp://example.com/oronix.json",
            "https://user:pass@example.com/oronix.json",
            "https://user@example.com/oronix.json",
            "https://@example.com/oronix.json",
            "https://localhost/oronix.json",
            "https://sub.localhost/oronix.json",
            "https://127.0.0.1/oronix.json",
            "https://127.1.2.3:8443/oronix.json",
            "https://0.0.0.0/oronix.json",
            "https://[::1]/oronix.json",
            "https://[::]/oronix.json",
            "https://[::ffff:127.0.0.1]/oronix.json",
            "https://0x7f000001/oronix.json",
            "https://2130706433/oronix.json",
            "https://example.com/a b.json",
            "https://example.com/a.json#frag",
            "github:onlyowner/repo",
            "github:alice/repo/../secret.json",
            "https://github.com/alice/repo/blob/main/../../etc/passwd"
        };
        for (String bad : badUrls) {
            check(ConfigBundleLogic.normalizeSyncUrl(bad).isEmpty(), "rejected unsafe sync URL: " + bad);
        }
    }

    private static void testLegacyRawPresetCompatibility() throws Exception {
        String rawPreset = "{\n"
            + "  \"id\": \"starter-desktop\",\n"
            + "  \"name\": { \"en\": \"Starter Desktop\", \"zh-CN\": \"桌面入门套件\" },\n"
            + "  \"description\": { \"en\": \"Starter desc\", \"zh-CN\": \"入门说明\" },\n"
            + "  \"suggestedName\": \"Starter\",\n"
            + "  \"packages\": [{ \"sourceId\": \"oronix-packages\", \"attr\": \"preset-starter\" }],\n"
            + "  \"instance\": { \"zink\": true },\n"
            + "  \"customApps\": [{ \"key\": \"builtin:vkcube\", \"name\": \"vkcube\", \"exec\": \"vkcube --wsi wayland\" }]\n"
            + "}";
        ConfigBundleLogic.ConfigBundle en = ConfigBundleLogic.parseJson(rawPreset, false);
        ConfigBundleLogic.ConfigBundle zh = ConfigBundleLogic.parseJson(rawPreset, true);
        check(en.isInstance() && en.legacyRawPreset && "Starter Desktop".equals(en.instance.name),
            "raw preset parsed in English with legacyRawPreset=true");
        check(zh.isInstance() && zh.legacyRawPreset && "桌面入门套件".equals(zh.instance.name)
            && "入门说明".equals(zh.instance.description), "raw preset parsed in Chinese");
        check(en.instance.packages.size() == 1 && en.instance.customApps.size() == 1
            && Boolean.TRUE.equals(en.instance.zink), "raw preset fields preserved");

        /* Multi-preset catalog must be rejected as a config bundle */
        expectParseFail("{\"schemaVersion\": 1, \"flakeRepo\": \"github:qrzbing/oronix-packages\", \"presets\": [{}]}",
            "catalog index rejected");
    }

    private static void testMalformedAndOversizedRejection() {
        expectParseFail(null, "null JSON rejected");
        expectParseFail("", "empty JSON rejected");
        expectParseFail("   \n\t ", "blank JSON rejected");
        expectParseFail("[]", "array root rejected");
        expectParseFail("{ bad", "malformed JSON rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[]} trailing",
            "trailing garbage rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"other-app\",\"kind\":\"instance\",\"packages\":[]}",
            "wrong format rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[]}",
            "unsupported schemaVersion 2 rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"unknown\",\"packages\":[]}",
            "invalid kind rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"backup\",\"globalSettings\":{},\"instances\":[]}",
            "empty backup rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[]}",
            "empty instance rejected");

        /* > 2 MiB JSON rejected */
        StringBuilder huge = new StringBuilder(ConfigBundleLogic.MAX_BUNDLE_BYTES + 128);
        huge.append("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"instance\",\"name\":\"");
        while (huge.length() <= ConfigBundleLogic.MAX_BUNDLE_BYTES + 32) huge.append('a');
        huge.append("\"}");
        expectParseFail(huge.toString(), "oversized (>2 MiB) JSON rejected");
    }

    private static void testFilenameAndLabelHelpers() {
        String bk = ConfigBundleLogic.suggestBackupFilename(1766654400000L);
        check(bk.startsWith("oronix-backup-2025") || bk.startsWith("oronix-backup-202"),
            "backup filename date prefix: " + bk);
        check(bk.endsWith(".oronix.json"), "backup filename suffix");
        check("oronix-dev-box.oronix.json".equals(ConfigBundleLogic.suggestInstanceFilename("Dev Box!")),
            "instance filename slug");
        check("oronix-instance.oronix.json".equals(ConfigBundleLogic.suggestInstanceFilename("   ")),
            "empty instance slug fallback");
        check("github:alice/repo/main/cfg.json".equals(
            ConfigBundleLogic.shortUrlLabel("https://raw.githubusercontent.com/alice/repo/main/cfg.json")),
            "shortUrlLabel compacts raw.githubusercontent.com");
    }

    private static void testCrossStageIntegration() throws Exception {
        /* 1. Custom template sources serialize/parse cleanly & surface as sensitive network items */
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.globalSettings.networkAndMirrors.customTemplateSources.add(
            new TemplateSourceLogic.TemplateSourceSpec(
                "community-hub", "Community Hub", "https://example.com/templates/index.json", false));
        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "CustomPkgBox";
        ib.packages.add(new ConfigBundleLogic.PackageSpec("oronix-packages", "box64-wine", false));
        ib.packages.add(new ConfigBundleLogic.PackageSpec("my-flake", "my-tool", false));
        b.instances.add(ib);

        String json = ConfigBundleLogic.serialize(b);
        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);
        check(parsed.globalSettings.networkAndMirrors.customTemplateSources.size() == 1,
            "customTemplateSources round-tripped");
        TemplateSourceLogic.TemplateSourceSpec ts = parsed.globalSettings.networkAndMirrors.customTemplateSources.get(0);
        check("community-hub".equals(ts.id) && "https://example.com/templates/index.json".equals(ts.url),
            "customTemplateSources fields preserved");
        ConfigBundleLogic.ImportRiskReport risk = ConfigBundleLogic.inspectRisks(parsed);
        boolean foundTplRisk = false;
        for (String s : risk.networkAndSources) {
            if (s.contains("template source") && s.contains("community-hub")) foundTplRisk = true;
        }
        check(foundTplRisk, "customTemplateSources listed in sensitive networkAndSources report");

        /* 2. toTemplateSpec keeps official=false (no green-light auto-install), allows verified glue, and gates custom Nix sources */
        ConfigBundleLogic.ImportOptions optsOff = new ConfigBundleLogic.ImportOptions();
        TemplateLogic.TemplateSpec specOff = ConfigBundleLogic.toTemplateSpec(
            parsed.instances.get(0), optsOff, Collections.singleton("my-flake"));
        check(!specOff.official && specOff.allowVerifiedOronixGlue,
            "config-import spec sets official=false and allowVerifiedOronixGlue=true");
        check(!TemplateLogic.isGreenLightAutoInstall(specOff.official, true, 1, 1, 0, 0, 0, 0, false),
            "config-import spec never qualifies for green-light auto-install");
        check(specOff.packages.size() == 1 && "box64-wine".equals(specOff.packages.get(0).attr)
            && specOff.packages.get(0).allowLocalBuild,
            "without allowNetworkAndSources, only builtin pkgs kept & trusted oronix glue preserved");

        ConfigBundleLogic.ImportOptions optsOn = new ConfigBundleLogic.ImportOptions();
        optsOn.allowNetworkAndSources = true;
        TemplateLogic.TemplateSpec specOn = ConfigBundleLogic.toTemplateSpec(
            parsed.instances.get(0), optsOn, Collections.singleton("my-flake"));
        check(specOn.packages.size() == 2 && "my-flake".equals(specOn.packages.get(1).sourceId)
            && !specOn.packages.get(1).allowLocalBuild,
            "with allowNetworkAndSources, known custom Nix source package restored with allowLocalBuild=false");
    }

    private static void testUpdatePrefsRoundTripAndLegacyCompat() throws Exception {
        check(ConfigBundleLogic.SCHEMA_VERSION == 1, "SCHEMA_VERSION remains 1");

        /* 1. All boolean combinations + partial presence round-trip cleanly as Safe fields */
        Boolean[][] pairs = {
            { Boolean.TRUE, Boolean.TRUE },
            { Boolean.TRUE, Boolean.FALSE },
            { Boolean.FALSE, Boolean.TRUE },
            { Boolean.FALSE, Boolean.FALSE },
            { Boolean.FALSE, null },
            { null, Boolean.TRUE }
        };
        for (int i = 0; i < pairs.length; i++) {
            ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
            b.kind = ConfigBundleLogic.KIND_BACKUP;
            b.globalSettings.networkAndMirrors.autoCheckUpdates = pairs[i][0];
            b.globalSettings.networkAndMirrors.updatesWifiOnly = pairs[i][1];

            check(b.globalSettings.networkAndMirrors.hasSafeFields(), "update prefs count as safe fields #" + i);
            check(!b.globalSettings.networkAndMirrors.hasSensitiveFields(), "update prefs are NOT sensitive #" + i);
            check(!ConfigBundleLogic.inspectRisks(b).hasSensitiveItems(), "update prefs trigger zero risk items #" + i);

            ConfigBundleLogic.ImportOptions defOpts = ConfigBundleLogic.ImportOptions.defaultFor(b);
            check(defOpts.applyNetworkAndMirrors && !defOpts.allowNetworkAndSources,
                "default ImportOptions applies safe networkAndMirrors while keeping sensitive opt-in false #" + i);

            String json = ConfigBundleLogic.serialize(b);
            check(json.contains("\"schemaVersion\": 1"), "serialized schemaVersion == 1 #" + i);
            check(!json.contains("skippedVersions") && !json.contains("lastUpdateCheckMs"),
                "ephemeral update state never serialized #" + i);

            ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);
            ConfigBundleLogic.NetworkAndMirrorsSettings pn = parsed.globalSettings.networkAndMirrors;
            check((pairs[i][0] == null ? pn.autoCheckUpdates == null : pairs[i][0].equals(pn.autoCheckUpdates))
                && (pairs[i][1] == null ? pn.updatesWifiOnly == null : pairs[i][1].equals(pn.updatesWifiOnly)),
                "autoCheckUpdates / updatesWifiOnly round-tripped #" + i);
        }

        /* 2. Legacy v1 backup JSON omitting both fields parses cleanly with null values; unknown machine-local keys ignored */
        String legacyV1Json = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"mirror\": \"tuna\",\n"
            + "      \"syncMirrors\": true,\n"
            + "      \"skippedVersions\": \"oronix=600\",\n"
            + "      \"lastUpdateCheckMs\": 1766654400000\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}";
        ConfigBundleLogic.ConfigBundle legacy = ConfigBundleLogic.parseJson(legacyV1Json, false);
        check("tuna".equals(legacy.globalSettings.networkAndMirrors.mirror)
            && Boolean.TRUE.equals(legacy.globalSettings.networkAndMirrors.syncMirrors)
            && legacy.globalSettings.networkAndMirrors.autoCheckUpdates == null
            && legacy.globalSettings.networkAndMirrors.updatesWifiOnly == null,
            "legacy v1 backup without update prefs parses with null autoCheckUpdates/updatesWifiOnly");
        String reser = ConfigBundleLogic.serialize(legacy);
        check(!reser.contains("autoCheckUpdates") && !reser.contains("updatesWifiOnly")
            && !reser.contains("skippedVersions") && !reser.contains("lastUpdateCheckMs"),
            "null update prefs and ignored machine-local keys are omitted from serialization");
    }

    private static void testGuestGpuModeBundlePortability() throws Exception {
        check(ConfigBundleLogic.SCHEMA_VERSION == 1, "SCHEMA_VERSION stays 1 with guestGpuMode");

        /* 1. Table-driven round-trip across instance (share) and backup modes */
        String[][] cases = {
            { "default", "default", "true" },
            { "mesa", "mesa", "true" },
            { "pinned", "default", "true" },
            { "  PINNED  ", "default", "true" },
            { " MESA ", "mesa", "true" },
            { "", "", "false" },
            { "bogus", "", "false" }
        };
        for (String[] tc : cases) {
            String raw = tc[0];
            String expected = tc[1];
            boolean expectEmit = Boolean.parseBoolean(tc[2]);

            /* hasBaseInstanceSettings reflects valid portable guestGpuMode alone */
            ConfigBundleLogic.InstanceBundle solo = new ConfigBundleLogic.InstanceBundle();
            solo.guestGpuMode = raw;
            check(solo.hasBaseInstanceSettings() == expectEmit,
                "hasBaseInstanceSettings(" + raw + ") == " + expectEmit);

            /* Share mode (kind=instance) */
            ConfigBundleLogic.ConfigBundle share = new ConfigBundleLogic.ConfigBundle();
            share.kind = ConfigBundleLogic.KIND_INSTANCE;
            ConfigBundleLogic.InstanceBundle si = new ConfigBundleLogic.InstanceBundle();
            si.name = "GPU Box";
            si.baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
            si.guestGpuMode = raw;
            share.instance = si;

            String shareJson = ConfigBundleLogic.serialize(share);
            check(shareJson.contains("\"guestGpuMode\"") == expectEmit,
                "share serialize guestGpuMode(" + raw + ") emitted=" + expectEmit);
            if (expectEmit) {
                check(shareJson.contains("\"guestGpuMode\": \"" + expected + "\""),
                    "share serialize normalizes " + raw + " -> " + expected);
            }
            check(!shareJson.contains("\"guestGpuMode\": \"pinned\""),
                "pinned never serialized verbatim in share bundle");

            ConfigBundleLogic.ConfigBundle shareParsed = ConfigBundleLogic.parseJson(shareJson, false);
            check(expected.equals(shareParsed.instance.guestGpuMode),
                "share round-trip guestGpuMode(" + raw + ") -> " + expected);
            check(!ConfigBundleLogic.inspectRisks(shareParsed).hasSensitiveItems(),
                "guestGpuMode triggers zero sensitive risks in share bundle");

            /* Backup mode (kind=backup) */
            ConfigBundleLogic.ConfigBundle bk = new ConfigBundleLogic.ConfigBundle();
            bk.kind = ConfigBundleLogic.KIND_BACKUP;
            ConfigBundleLogic.InstanceBundle bi = new ConfigBundleLogic.InstanceBundle();
            bi.name = "Backup Box";
            bi.baseProfile = GuestConfigLogic.BASE_PROFILE_CLI;
            bi.guestGpuMode = raw;
            bk.instances.add(bi);

            String bkJson = ConfigBundleLogic.serialize(bk);
            check(bkJson.contains("\"guestGpuMode\"") == expectEmit,
                "backup serialize guestGpuMode(" + raw + ") emitted=" + expectEmit);
            if (expectEmit) {
                check(bkJson.contains("\"guestGpuMode\": \"" + expected + "\""),
                    "backup serialize normalizes " + raw + " -> " + expected);
            }

            ConfigBundleLogic.ConfigBundle bkParsed = ConfigBundleLogic.parseJson(bkJson, false);
            check(bkParsed.instances.size() == 1
                && expected.equals(bkParsed.instances.get(0).guestGpuMode),
                "backup round-trip guestGpuMode(" + raw + ") -> " + expected);
        }

        /* 2. Parsing hand-crafted JSON with "pinned" normalizes to "default" in both instance and backup parsers */
        String handInstance = "{\n"
            + "  \"schemaVersion\": 1, \"format\": \"oronix-config\", \"kind\": \"instance\",\n"
            + "  \"name\": \"PinnedShare\",\n"
            + "  \"instance\": { \"guestGpuMode\": \"pinned\" }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle pInst = ConfigBundleLogic.parseJson(handInstance, false);
        check("default".equals(pInst.instance.guestGpuMode),
            "instance parser normalizes pinned -> default and accepts guestGpuMode as sole setting");

        String handBackup = "{\n"
            + "  \"schemaVersion\": 1, \"format\": \"oronix-config\", \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {},\n"
            + "  \"instances\": [\n"
            + "    { \"name\": \"A\", \"instance\": { \"guestGpuMode\": \"PINNED\" } },\n"
            + "    { \"name\": \"B\", \"instance\": { \"guestGpuMode\": \"mesa\" } },\n"
            + "    { \"name\": \"C\", \"baseProfile\": \"desktop\", \"instance\": { \"guestGpuMode\": \"invalid\", \"zink\": true } },\n"
            + "    { \"name\": \"D\", \"baseProfile\": \"desktop\", \"instance\": { \"zink\": true } }\n"
            + "  ]\n"
            + "}";
        ConfigBundleLogic.ConfigBundle pBk = ConfigBundleLogic.parseJson(handBackup, false);
        check(pBk.instances.size() == 4
            && "default".equals(pBk.instances.get(0).guestGpuMode)
            && "mesa".equals(pBk.instances.get(1).guestGpuMode)
            && pBk.instances.get(2).guestGpuMode.isEmpty()
            && pBk.instances.get(3).guestGpuMode.isEmpty(),
            "backup parser normalizes pinned->default, preserves mesa, ignores invalid/omitted guestGpuMode");

        String reserD = ConfigBundleLogic.serialize(pBk);
        check(!reserD.contains("\"pinned\"") && !reserD.contains("\"invalid\""),
            "re-serialized backup never emits pinned or invalid guestGpuMode");

        /* 3. Machine-local guestGpuPackId in untrusted/legacy JSON is safely ignored and never re-serialized */
        String withPackId = "{\n"
            + "  \"schemaVersion\": 1, \"format\": \"oronix-config\", \"kind\": \"instance\",\n"
            + "  \"name\": \"WithLocalPackId\",\n"
            + "  \"instance\": { \"guestGpuMode\": \"pinned\", \"guestGpuPackId\": \"../etc/passwd\" }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle parsedPack = ConfigBundleLogic.parseJson(withPackId, false);
        check("default".equals(parsedPack.instance.guestGpuMode),
            "pinned with stray guestGpuPackId normalizes cleanly to default");
        String reserPack = ConfigBundleLogic.serialize(parsedPack);
        check(!reserPack.contains("guestGpuPackId") && !reserPack.contains("passwd"),
            "machine-local guestGpuPackId is never retained or re-serialized");
    }
}
