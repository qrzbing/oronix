package today.honkai.oronix;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Standalone host unit test for TemplateLogic & BuiltinTemplates (no Android/JUnit dependencies). */
public final class TemplateLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void assertBuiltinMatchesExpected(TemplateLogic.TemplateSpec spec,
                                                     List<String> expectedPkgs) {
        check(spec != null, "builtin spec non-null");
        check(spec.builtin, spec.id + " marked builtin");
        check("Oronix".equals(spec.author), spec.id + " author is Oronix");
        check(spec.sources.isEmpty() && spec.extraCaches.isEmpty(), spec.id + " uses no extra sources/caches");
        check(spec.packages.size() == expectedPkgs.size(),
            spec.id + " package count expected " + expectedPkgs.size() + ", got " + spec.packages.size());
        for (int i = 0; i < expectedPkgs.size(); i++) {
            TemplateLogic.TemplatePkg p = spec.packages.get(i);
            check(expectedPkgs.get(i).equals(p.attr), spec.id + " pkg " + i + " attr " + expectedPkgs.get(i));
            check(p.isValid() && NixStoreLogic.isValidAttr(p.attr), spec.id + " pkg " + p.attr + " valid");
            check(NixStoreLogic.DEFAULT_SOURCE_ID.equals(p.sourceId), spec.id + " pkg " + p.attr + " default source");
            check(!p.allowUnfree && !p.allowLocalBuild && p.systems.isEmpty(),
                spec.id + " pkg " + p.attr + " foss & binary-cache-only");
        }
    }

    private static void assertLosslessRoundTrip(TemplateLogic.TemplateSpec spec) throws IOException {
        String exported = TemplateLogic.serializeTemplateJson(spec, false);
        check(!exported.contains("\"builtin\""), spec.id + " exported JSON omits builtin flag");
        TemplateLogic.TemplateSpec parsed = TemplateLogic.parseTemplateJson(exported);
        check(!parsed.builtin, spec.id + " round-trip clears builtin");
        check(!TemplateLogic.isBuiltinId(parsed.id), spec.id + " round-trip id is not a builtin id");
        check(Objects.equals(spec.name, parsed.name)
            && Objects.equals(spec.description, parsed.description)
            && Objects.equals(spec.author, parsed.author), spec.id + " metadata round-trip");
        check(spec.packages.size() == parsed.packages.size(), spec.id + " package count round-trip");
        for (int i = 0; i < spec.packages.size(); i++) {
            TemplateLogic.TemplatePkg a = spec.packages.get(i);
            TemplateLogic.TemplatePkg b = parsed.packages.get(i);
            check(Objects.equals(a.sourceId, b.sourceId) && Objects.equals(a.attr, b.attr)
                && a.allowUnfree == b.allowUnfree && a.allowLocalBuild == b.allowLocalBuild
                && Objects.equals(a.systems, b.systems), spec.id + " pkg[" + i + "] round-trip");
        }
        check(Objects.equals(spec.fakeRoot, parsed.fakeRoot)
            && Objects.equals(spec.username, parsed.username)
            && Objects.equals(spec.lang, parsed.lang)
            && Objects.equals(spec.zink, parsed.zink)
            && Objects.equals(spec.compatGlycin, parsed.compatGlycin)
            && Objects.equals(spec.compatSandbox, parsed.compatSandbox)
            && Objects.equals(spec.shell, parsed.shell)
            && spec.scale120 == parsed.scale120, spec.id + " instance settings round-trip");
        check(spec.appOverrides.size() == parsed.appOverrides.size(), spec.id + " appOverrides size round-trip");
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : spec.appOverrides.entrySet()) {
            TemplateLogic.TemplateAppOverride a = e.getValue();
            TemplateLogic.TemplateAppOverride b = parsed.appOverrides.get(e.getKey());
            check(b != null && !b.isEmpty(), spec.id + " appOverride present: " + e.getKey());
            check(Objects.equals(a.extraArgs, b.extraArgs) && Objects.equals(a.extraEnv, b.extraEnv)
                && Objects.equals(a.compatGlycin, b.compatGlycin) && Objects.equals(a.compatSandbox, b.compatSandbox)
                && a.scale120 == b.scale120 && Objects.equals(a.orientation, b.orientation)
                && Objects.equals(a.imeMode, b.imeMode) && a.disableAutoIme == b.disableAutoIme
                && Objects.equals(a.backMode, b.backMode) && Objects.equals(a.windowSize, b.windowSize)
                && Objects.equals(a.recipe, b.recipe) && a.hidden == b.hidden,
                spec.id + " appOverride fields round-trip: " + e.getKey());
        }
        check(spec.customApps.size() == parsed.customApps.size(), spec.id + " customApps size round-trip");
        for (int i = 0; i < spec.customApps.size(); i++) {
            TemplateLogic.TemplateCustomApp a = spec.customApps.get(i);
            TemplateLogic.TemplateCustomApp b = parsed.customApps.get(i);
            check(b.isValid() && Objects.equals(a.key, b.key) && Objects.equals(a.name, b.name)
                && Objects.equals(a.exec, b.exec) && a.terminal == b.terminal
                && Objects.equals(a.workDir, b.workDir), spec.id + " customApp[" + i + "] round-trip");
        }
    }

    public static void main(String[] args) throws Exception {
        /* 0. Static BUILTIN_IDS check BEFORE I18n init (verifies no <clinit> I18n dependency) */
        check(BuiltinTemplates.BUILTIN_IDS.size() == 8, "8 builtin IDs registered");
        check(TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_MINIMAL)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_KDE_DESKTOP)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_GPU_BENCHMARK)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_CREATIVE_SUITE)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_DEV_WORKSPACE)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_LOCAL_VULKAN_AI)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_WPS_OFFICE)
            && TemplateLogic.isBuiltinId(TemplateLogic.BUILTIN_ID_BOX64_WINE)
            && !TemplateLogic.isBuiltinId("custom")
            && !TemplateLogic.isBuiltinId("")
            && !TemplateLogic.isBuiltinId(null), "isBuiltinId works before I18n init");

        /* 1. Built-in templates verification across both en and zh-CN locales */
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        List<TemplateLogic.TemplateSpec> builtinsEn = TemplateLogic.builtinTemplates();
        check(builtinsEn.size() == 8, "exactly 8 built-in templates");
        Set<String> seenIds = new HashSet<>();
        Map<String, TemplateLogic.TemplateSpec> byIdEn = new HashMap<>();
        for (TemplateLogic.TemplateSpec b : builtinsEn) {
            check(b.id != null && b.id.startsWith("builtin_"), "builtin id starts with builtin_: " + b.id);
            check(seenIds.add(b.id), "unique builtin id: " + b.id);
            check(TemplateLogic.isBuiltinId(b.id), "isBuiltinId true for " + b.id);
            check(b.name != null && !b.name.trim().isEmpty(), "en name non-empty: " + b.id);
            check(b.description != null && !b.description.trim().isEmpty(), "en desc non-empty: " + b.id);
            TemplateLogic.TemplateSpec found = TemplateLogic.findBuiltin(b.id);
            check(found != null && b.id.equals(found.id) && b.name.equals(found.name), "findBuiltin en: " + b.id);
            byIdEn.put(b.id, b);
            assertLosslessRoundTrip(b);
        }
        check(TemplateLogic.findBuiltin("not_a_builtin") == null, "findBuiltin returns null for unknown");

        /* Switch to zh-CN dynamically and verify on-demand localization updates names & descriptions */
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        List<TemplateLogic.TemplateSpec> builtinsZh = TemplateLogic.builtinTemplates();
        check(builtinsZh.size() == 8, "8 built-in templates in zh-CN");
        Map<String, TemplateLogic.TemplateSpec> byIdZh = new HashMap<>();
        for (TemplateLogic.TemplateSpec zh : builtinsZh) {
            TemplateLogic.TemplateSpec en = byIdEn.get(zh.id);
            check(en != null, "matching en builtin for " + zh.id);
            check(zh.name != null && !zh.name.trim().isEmpty(), "zh-CN name non-empty: " + zh.id);
            check(zh.description != null && !zh.description.trim().isEmpty(), "zh-CN desc non-empty: " + zh.id);
            check(!zh.name.equals(en.name) && !zh.description.equals(en.description),
                "zh-CN name & desc localized dynamically for " + zh.id);
            byIdZh.put(zh.id, zh);
            assertLosslessRoundTrip(zh);
        }
        I18n.setLanguage(I18n.TAG_EN, Locale.US);

        TemplateLogic.TemplateSpec min = byIdEn.get(TemplateLogic.BUILTIN_ID_MINIMAL);
        TemplateLogic.TemplateSpec kde = byIdEn.get(TemplateLogic.BUILTIN_ID_KDE_DESKTOP);
        TemplateLogic.TemplateSpec gpu = byIdEn.get(TemplateLogic.BUILTIN_ID_GPU_BENCHMARK);
        TemplateLogic.TemplateSpec creative = byIdEn.get(TemplateLogic.BUILTIN_ID_CREATIVE_SUITE);
        TemplateLogic.TemplateSpec dev = byIdEn.get(TemplateLogic.BUILTIN_ID_DEV_WORKSPACE);
        TemplateLogic.TemplateSpec ai = byIdEn.get(TemplateLogic.BUILTIN_ID_LOCAL_VULKAN_AI);
        TemplateLogic.TemplateSpec wps = byIdEn.get(TemplateLogic.BUILTIN_ID_WPS_OFFICE);
        TemplateLogic.TemplateSpec boxWine = byIdEn.get(TemplateLogic.BUILTIN_ID_BOX64_WINE);
        TemplateLogic.TemplateSpec boxWineZh = byIdZh.get(TemplateLogic.BUILTIN_ID_BOX64_WINE);

        assertBuiltinMatchesExpected(min, Collections.emptyList());
        check(!min.hasAnythingToApply() && min.customApps.isEmpty() && min.appOverrides.isEmpty(),
            "minimal builtin template has nothing to apply");

        assertBuiltinMatchesExpected(kde, Arrays.asList(
            "kdePackages.dolphin", "kdePackages.kde-cli-tools", "shared-mime-info",
            "kdePackages.kio-extras", "kdePackages.breeze-icons"));

        assertBuiltinMatchesExpected(gpu, Arrays.asList(
            "vkmark", "glmark2", "mesa-demos", "vulkan-tools"));
        check(Boolean.TRUE.equals(gpu.zink) && gpu.customApps.size() == 4 && gpu.appOverrides.isEmpty(),
            "gpu benchmark zink + 4 customApps");
        check("builtin:gpu-info".equals(gpu.customApps.get(0).key)
            && "Vulkan & EGL Info".equals(gpu.customApps.get(0).name)
            && "sh -c 'vulkaninfo --summary; echo; eglinfo -p wayland -B'".equals(gpu.customApps.get(0).exec)
            && gpu.customApps.get(0).terminal, "gpu-info customApp");
        check("builtin:gpu-vkmark".equals(gpu.customApps.get(1).key)
            && "vkmark (Vulkan 1080p)".equals(gpu.customApps.get(1).name)
            && "vkmark --winsys wayland --size 1920x1080".equals(gpu.customApps.get(1).exec)
            && gpu.customApps.get(1).terminal, "gpu-vkmark customApp");
        check("builtin:gpu-glmark2".equals(gpu.customApps.get(2).key)
            && "glmark2 (OpenGL 1080p)".equals(gpu.customApps.get(2).name)
            && "glmark2-wayland --size 1920x1080".equals(gpu.customApps.get(2).exec)
            && gpu.customApps.get(2).terminal, "gpu-glmark2 customApp");
        check("builtin:gpu-vkcube".equals(gpu.customApps.get(3).key)
            && "vkcube (Wayland)".equals(gpu.customApps.get(3).name)
            && "vkcube-wayland".equals(gpu.customApps.get(3).exec)
            && !gpu.customApps.get(3).terminal, "gpu-vkcube customApp");
        check(TemplateLogic.collectExecutableOverrides(gpu).size() == 4,
            "gpu customApps detected as executable overrides when untrusted");

        assertBuiltinMatchesExpected(creative, Arrays.asList(
            "blender", "krita", "kdePackages.breeze-icons"));
        check(Boolean.TRUE.equals(creative.zink) && creative.customApps.isEmpty() && creative.appOverrides.size() == 2,
            "creative suite zink + 2 appOverrides");
        for (String key : Arrays.asList("blender.desktop", "org.kde.krita.desktop")) {
            TemplateLogic.TemplateAppOverride ov = creative.appOverrides.get(key);
            check(ov != null && !ov.isEmpty()
                && DesktopLogic.ORIENT_LANDSCAPE.equals(ov.orientation)
                && ov.disableAutoIme
                && ov.extraArgs.isEmpty() && ov.extraEnv.isEmpty(),
                "creative non-exec ergonomic override for " + key);
        }
        check(TemplateLogic.collectExecutableOverrides(creative).isEmpty(),
            "creative suite has zero executable overrides");

        assertBuiltinMatchesExpected(dev, Arrays.asList(
            "vscodium", "zed-editor", "git", "ripgrep", "fd", "foot"));
        check(Boolean.FALSE.equals(dev.fakeRoot) && "dev".equals(dev.username)
            && Boolean.TRUE.equals(dev.compatSandbox) && Boolean.TRUE.equals(dev.zink)
            && dev.customApps.isEmpty() && dev.appOverrides.isEmpty(),
            "dev workspace settings (dev user, compatSandbox, zink)");

        assertBuiltinMatchesExpected(ai, Arrays.asList(
            "llama-cpp-vulkan", "vulkan-tools", "curl"));
        check(Boolean.TRUE.equals(ai.zink) && ai.customApps.size() == 2 && ai.appOverrides.isEmpty(),
            "local vulkan ai zink + 2 customApps");
        TemplateLogic.TemplateCustomApp aiApp = ai.customApps.get(0);
        check("builtin:ai-devices".equals(aiApp.key)
            && "Vulkan AI Devices".equals(aiApp.name)
            && aiApp.terminal
            && aiApp.exec.contains("llama-server --list-devices")
            && aiApp.exec.contains("vulkaninfo --summary | head -n 30")
            && aiApp.exec.contains("llama-server -hf <org/repo-GGUF> --host 127.0.0.1 --port 8080"),
            "ai-devices customApp");
        TemplateLogic.TemplateCustomApp aiWebUi = ai.customApps.get(1);
        check("builtin:ai-webui".equals(aiWebUi.key)
            && "Llama.cpp WebUI".equals(aiWebUi.name)
            && aiWebUi.terminal
            && aiWebUi.exec.startsWith("sh -c '")
            && aiWebUi.exec.endsWith("' oronix-llama")
            && aiWebUi.exec.equals(DesktopLogic.stripFieldCodes(aiWebUi.exec))
            && aiWebUi.exec.contains("llama-server --list-devices")
            && aiWebUi.exec.contains("/proc/meminfo")
            && aiWebUi.exec.contains("ORONIX_LLM_MODEL")
            && aiWebUi.exec.contains("ORONIX_LLM_PORT:-8080")
            && aiWebUi.exec.contains("/mnt/sdcard/Models")
            && aiWebUi.exec.contains("/mnt/sdcard/Download")
            && aiWebUi.exec.contains("-ngl 99")
            && aiWebUi.exec.contains("curl -fsS \"http://127.0.0.1:${PORT}/health\"")
            && aiWebUi.exec.contains("xdg-open \"http://127.0.0.1:${PORT}\"")
            && aiWebUi.exec.contains("INT TERM")
            && aiWebUi.exec.contains("wait \"${SRV_PID}\""),
            "ai-webui customApp contract");
        String webUiLaunch = DesktopLogic.buildLaunchScript(
            aiWebUi.exec, DesktopLogic.extractExecBase(aiWebUi.exec), "", aiWebUi.key, "", true, true, true,
            "-hf org/repo-GGUF", "");
        check(webUiLaunch.endsWith("' oronix-llama -hf org/repo-GGUF"),
            "ai-webui extraArgs pass cleanly after dummy $0 oronix-llama");
        if (new File("/bin/sh").canExecute()) {
            Process p = new ProcessBuilder("/bin/sh", "-n", "-c", aiWebUi.exec).start();
            check(p.waitFor() == 0, "ai-webui outer shell syntax valid");
            int firstSq = aiWebUi.exec.indexOf('\'');
            int lastSq = aiWebUi.exec.lastIndexOf('\'');
            String innerBody = aiWebUi.exec.substring(firstSq + 1, lastSq);
            Process p2 = new ProcessBuilder("/bin/sh", "-n", "-c", innerBody).start();
            check(p2.waitFor() == 0, "ai-webui inner POSIX sh syntax valid");
        }
        check(TemplateLogic.collectExecutableOverrides(ai).size() == 2,
            "ai customApps detected as executable overrides when untrusted");

        /* 1a-wps. Built-in WPS Office template spec, built-in NUR/cache wiring, & system filtering */
        check(wps != null && wps.builtin && "Oronix".equals(wps.author)
            && wps.sources.isEmpty() && wps.extraCaches.isEmpty() && wps.hasAnythingToApply(),
            "wps builtin metadata and built-in-only sources/caches");
        check(wps.packages.size() == 5, "wps has 5 packages (wpsoffice-365 + 4 office fonts)");
        TemplateLogic.TemplatePkg wpsMain = wps.packages.get(0);
        check(NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(wpsMain.sourceId)
            && "wpsoffice-365".equals(wpsMain.attr)
            && wpsMain.isValid() && wpsMain.allowUnfree && !wpsMain.allowLocalBuild
            && Arrays.asList("aarch64-linux", "x86_64-linux").equals(wpsMain.systems),
            "wpsoffice-365 package uses built-in qrzbing-nur-packages, unfree, binary-cache-only, arm64+x86_64");
        List<String> wpsFonts = Arrays.asList("carlito", "caladea", "liberation_ttf", "dejavu_fonts");
        for (int i = 0; i < wpsFonts.size(); i++) {
            TemplateLogic.TemplatePkg fp = wps.packages.get(i + 1);
            check(NixStoreLogic.DEFAULT_SOURCE_ID.equals(fp.sourceId)
                && wpsFonts.get(i).equals(fp.attr)
                && fp.isValid() && !fp.allowUnfree && !fp.allowLocalBuild && fp.systems.isEmpty(),
                "wps font pkg " + wpsFonts.get(i));
        }
        check(Boolean.FALSE.equals(wps.fakeRoot) && "office".equals(wps.username)
            && Boolean.TRUE.equals(wps.compatSandbox) && wps.zink == null
            && wps.lang.isEmpty() && wps.customApps.isEmpty(),
            "wps instance settings (unprivileged office user, compatSandbox, inherited lang/zink)");
        check(wps.appOverrides.size() == 1, "wps has 1 app override");
        TemplateLogic.TemplateAppOverride wpsDiag = wps.appOverrides.get("wps-office-diagnostictool.desktop");
        check(wpsDiag != null && wpsDiag.hidden && !wpsDiag.isEmpty()
            && wpsDiag.extraArgs.isEmpty() && wpsDiag.extraEnv.isEmpty(),
            "wps hides wps-office-diagnostictool.desktop via non-executable override");
        check(TemplateLogic.collectExecutableOverrides(wps).isEmpty(),
            "wps builtin has zero executable overrides");
        for (String wpsDesktop : Arrays.asList("wps-office-wps", "wps-office-et", "wps-office-wpp",
                "wps-office-pdf", "wps-office-prometheus")) {
            check(DesktopLogic.matchRecipe(wpsDesktop, "", wpsDesktop + ".desktop") == DesktopLogic.RECIPE_X11,
                "DesktopLogic routes " + wpsDesktop + " to X11 recipe");
        }
        TemplateLogic.SystemFilterResult wpsArm = TemplateLogic.filterPackagesForSystem(wps.packages, "aarch64-linux");
        TemplateLogic.SystemFilterResult wpsX64 = TemplateLogic.filterPackagesForSystem(wps.packages, "x86_64-linux");
        TemplateLogic.SystemFilterResult wpsRiscv = TemplateLogic.filterPackagesForSystem(wps.packages, "riscv64-linux");
        check(wpsArm.supported.size() == 5 && wpsArm.skippedUnsupported.isEmpty()
            && wpsX64.supported.size() == 5 && wpsX64.skippedUnsupported.isEmpty()
            && wpsRiscv.supported.size() == 4 && wpsRiscv.skippedUnsupported.size() == 1
            && "wpsoffice-365".equals(wpsRiscv.skippedUnsupported.get(0).attr),
            "wps system filtering supports aarch64-linux & x86_64-linux and skips unsupported arch");

        /* Disabled linked cache detection for built-in qrzbing-nur-packages -> honkai.cachix.org */
        List<NixStoreLogic.SourceSpec> builtinSrcs = NixStoreLogic.builtinSources();
        List<MirrorLogic.ExtraCacheSpec> defaultCaches = MirrorLogic.mergeExtraCaches(null);
        check(TemplateLogic.collectDisabledLinkedCaches(
                wps, "aarch64-linux", builtinSrcs, defaultCaches, Collections.emptyMap(), Collections.emptyList()).isEmpty(),
            "fresh install default has honkai cache enabled -> no extra trust prompt");
        MirrorLogic.ExtraCacheSpec disabledHonkai = new MirrorLogic.ExtraCacheSpec(
            MirrorLogic.EXTRA_CACHE_ID_HONKAI, "Honkai Cachix", MirrorLogic.BUILTIN_HONKAI_CACHE.url,
            MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey, 0, false, true);
        List<MirrorLogic.ExtraCacheSpec> disabledCaches = Collections.singletonList(disabledHonkai);
        List<TemplateLogic.TemplateCache> needReenable = TemplateLogic.collectDisabledLinkedCaches(
            wps, "aarch64-linux", builtinSrcs, disabledCaches, Collections.emptyMap(), Collections.emptyList());
        check(needReenable.size() == 1
            && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(needReenable.get(0).id)
            && MirrorLogic.BUILTIN_HONKAI_CACHE.url.equals(needReenable.get(0).url)
            && MirrorLogic.BUILTIN_HONKAI_CACHE.publicKey.equals(needReenable.get(0).publicKey),
            "detects disabled built-in honkai cache when applying WPS template");
        check(TemplateLogic.collectDisabledLinkedCaches(
                wps, "riscv64-linux", builtinSrcs, disabledCaches, Collections.emptyMap(), Collections.emptyList()).isEmpty(),
            "skips disabled linked cache when referencing package is unsupported on current arch");
        check(TemplateLogic.collectDisabledLinkedCaches(
                wps, "aarch64-linux", builtinSrcs, disabledCaches, Collections.emptyMap(), needReenable).isEmpty(),
            "deduplicates disabled linked cache already queued in pendingCaches");
        TemplateLogic.TemplateSpec remappedNur = new TemplateLogic.TemplateSpec();
        remappedNur.packages.add(new TemplateLogic.TemplatePkg("alias-nur", "wpsoffice-365", true, false, null));
        List<TemplateLogic.TemplateCache> remappedHit = TemplateLogic.collectDisabledLinkedCaches(
            remappedNur, "aarch64-linux", builtinSrcs, disabledCaches,
            Collections.singletonMap("alias-nur", NixStoreLogic.QRZ_NUR_SOURCE_ID), Collections.emptyList());
        check(remappedHit.size() == 1 && MirrorLogic.EXTRA_CACHE_ID_HONKAI.equals(remappedHit.get(0).id),
            "detects disabled honkai cache through sourceIdMap remapping");

        /* 1a-wine. Built-in Box64 + Wine experimental template, local glue policy, & customApps */
        check(boxWine != null && boxWine.builtin && "Oronix".equals(boxWine.author)
            && boxWine.sources.isEmpty() && boxWine.extraCaches.isEmpty() && boxWine.hasAnythingToApply(),
            "box64-wine builtin metadata and built-in-only sources/caches");
        check(boxWine.name.contains("Experimental") && boxWine.description.contains("Experimental"),
            "box64-wine en name & desc clearly marked Experimental");
        check(boxWineZh != null && boxWineZh.name.contains("实验性") && boxWineZh.description.contains("实验性"),
            "box64-wine zh-CN name & desc clearly marked 实验性");
        check(boxWine.packages.size() == 2, "box64-wine has 2 packages (box64-wine + dejavu_fonts)");
        TemplateLogic.TemplatePkg bwMain = boxWine.packages.get(0);
        check(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(bwMain.sourceId)
            && "box64-wine".equals(bwMain.attr)
            && bwMain.isValid() && !bwMain.allowUnfree && bwMain.allowLocalBuild
            && Collections.singletonList("aarch64-linux").equals(bwMain.systems),
            "box64-wine uses oronix-packages, allowLocalBuild=true, FOSS, aarch64-linux only");
        TemplateLogic.TemplatePkg bwFonts = boxWine.packages.get(1);
        check(NixStoreLogic.DEFAULT_SOURCE_ID.equals(bwFonts.sourceId)
            && "dejavu_fonts".equals(bwFonts.attr)
            && bwFonts.isValid() && !bwFonts.allowUnfree && !bwFonts.allowLocalBuild,
            "box64-wine bundles lightweight dejavu_fonts");
        check(Boolean.FALSE.equals(boxWine.fakeRoot) && "wine".equals(boxWine.username)
            && Boolean.TRUE.equals(boxWine.zink) && Boolean.TRUE.equals(boxWine.compatSandbox),
            "box64-wine instance settings (wine user, zink, compatSandbox)");
        TemplateLogic.SystemFilterResult bwArm = TemplateLogic.filterPackagesForSystem(boxWine.packages, "aarch64-linux");
        TemplateLogic.SystemFilterResult bwX64 = TemplateLogic.filterPackagesForSystem(boxWine.packages, "x86_64-linux");
        check(bwArm.supported.size() == 2 && bwArm.skippedUnsupported.isEmpty()
            && bwX64.supported.size() == 1 && bwX64.skippedUnsupported.size() == 1
            && "box64-wine".equals(bwX64.skippedUnsupported.get(0).attr),
            "box64-wine system filtering supports aarch64-linux and skips on x86_64-linux");

        NixStoreLogic.SourceSpec oronixBuiltinSpec = NixStoreLogic.SourceSpec.oronixPackages();
        List<String> validGlueDrvs = Arrays.asList(
            "/nix/store/11111111111111111111111111111111-oronix-box64-0.4.4.drv",
            "/nix/store/22222222222222222222222222222222-oronix-box64-wine.drv");
        List<String> validPresetDrvs = Collections.singletonList(
            "/nix/store/44444444444444444444444444444444-oronix-preset-kde.drv");
        List<String> badUpstreamDrvs = Arrays.asList(
            "/nix/store/22222222222222222222222222222222-oronix-box64-wine.drv",
            "/nix/store/33333333333333333333333333333333-wine-wow64-11.0.drv");
        check(TemplateLogic.canBuildOronixGlue(bwMain, oronixBuiltinSpec, validGlueDrvs),
            "canBuildOronixGlue allows trusted oronix-packages#box64-wine with glue-only drvs");
        TemplateLogic.TemplatePkg presetKdePkg = new TemplateLogic.TemplatePkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "preset-kde", false, true, null);
        check(TemplateLogic.canBuildOronixGlue(presetKdePkg, oronixBuiltinSpec, validPresetDrvs),
            "canBuildOronixGlue allows trusted oronix-packages#preset-kde with preset glue drv");
        NixStoreLogic.DryRunPlan validGluePlan = NixStoreLogic.parseDryRun(0,
            "these 2 derivations will be built:\n"
            + "  /nix/store/11111111111111111111111111111111-oronix-box64-0.4.4.drv\n"
            + "  /nix/store/22222222222222222222222222222222-oronix-box64-wine.drv\n", false);
        NixStoreLogic.DryRunPlan truncGluePlan = NixStoreLogic.parseDryRun(0,
            "these 3 derivations will be built:\n"
            + "  /nix/store/11111111111111111111111111111111-oronix-box64-0.4.4.drv\n"
            + "  /nix/store/22222222222222222222222222222222-oronix-box64-wine.drv\n", false);
        check(TemplateLogic.canBuildOronixGlue(bwMain, oronixBuiltinSpec, validGluePlan),
            "canBuildOronixGlue(plan) allows complete verified glue plan");
        check(!TemplateLogic.canBuildOronixGlue(bwMain, oronixBuiltinSpec, truncGluePlan),
            "canBuildOronixGlue(plan) rejects truncated dry-run plan");
        check(!TemplateLogic.canBuildOronixGlue(bwMain, oronixBuiltinSpec, badUpstreamDrvs),
            "canBuildOronixGlue rejects when any upstream drv would compile locally");
        check(!TemplateLogic.canBuildOronixGlue(bwMain, NixStoreLogic.SourceSpec.nixosUnstable(), validGlueDrvs),
            "canBuildOronixGlue rejects non-oronix-packages source");
        check(!TemplateLogic.canBuildOronixGlue(
                new TemplateLogic.TemplatePkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", false, false, null),
                oronixBuiltinSpec, validGlueDrvs),
            "canBuildOronixGlue requires explicit allowLocalBuild=true");
        check(!TemplateLogic.canBuildOronixGlue(
                new TemplateLogic.TemplatePkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "turnip-standard", false, true, null),
                oronixBuiltinSpec, validGlueDrvs),
            "canBuildOronixGlue rejects untrusted attr even on oronix-packages");

        check(boxWine.customApps.size() == 4, "box64-wine has 4 customApps");
        TemplateLogic.TemplateCustomApp wineRun = boxWine.customApps.get(0);
        TemplateLogic.TemplateCustomApp wineCfg = boxWine.customApps.get(1);
        TemplateLogic.TemplateCustomApp wineExp = boxWine.customApps.get(2);
        TemplateLogic.TemplateCustomApp wineDxvk = boxWine.customApps.get(3);
        check("builtin:wine-run".equals(wineRun.key) && wineRun.terminal
            && wineRun.exec.startsWith("sh -c '") && wineRun.exec.endsWith("' oronix-wine-run")
            && wineRun.exec.equals(DesktopLogic.stripFieldCodes(wineRun.exec))
            && wineRun.exec.contains("$HOME/Windows") && wineRun.exec.contains("/mnt/sdcard/Download")
            && wineRun.exec.contains("oronix-wine") && wineRun.exec.contains("msiexec /i")
            && wineRun.exec.contains("TARGET=\"$PWD/$TARGET\"")
            && wineRun.exec.contains("dirname --") && wineRun.exec.contains("cd --")
            && wineRun.exec.contains("*.[mM][sS][iI]") && wineRun.exec.contains("*.[eE][xX][eE]")
            && wineRun.exec.contains("trap ") && wineRun.exec.contains("EXIT")
            && wineRun.exec.contains("INT TERM"),
            "builtin:wine-run customApp contract");
        check("builtin:wine-cfg".equals(wineCfg.key) && !wineCfg.terminal
            && "oronix-wine winecfg".equals(wineCfg.exec), "builtin:wine-cfg customApp");
        check("builtin:wine-explorer".equals(wineExp.key) && !wineExp.terminal
            && "oronix-wine winefile".equals(wineExp.exec), "builtin:wine-explorer customApp");
        check("builtin:wine-dxvk".equals(wineDxvk.key) && wineDxvk.terminal
            && wineDxvk.exec.startsWith("sh -c '") && wineDxvk.exec.endsWith("' oronix-wine-dxvk")
            && wineDxvk.exec.equals(DesktopLogic.stripFieldCodes(wineDxvk.exec))
            && wineDxvk.exec.contains("oronix-dxvk-setup status")
            && wineDxvk.exec.contains("oronix-dxvk-setup install")
            && wineDxvk.exec.contains("oronix-dxvk-setup uninstall")
            && wineDxvk.exec.contains("syswow64"),
            "builtin:wine-dxvk customApp contract");
        for (TemplateLogic.TemplateCustomApp ca : boxWine.customApps) {
            check(DesktopLogic.matchRecipe(DesktopLogic.extractExecBase(ca.exec), "", ca.key) == DesktopLogic.RECIPE_WINE,
                "DesktopLogic routes " + ca.key + " to RECIPE_WINE");
        }
        if (new File("/bin/sh").canExecute()) {
            for (TemplateLogic.TemplateCustomApp shApp : Arrays.asList(wineRun, wineDxvk)) {
                Process po = new ProcessBuilder("/bin/sh", "-n", "-c", shApp.exec).start();
                check(po.waitFor() == 0, shApp.key + " outer shell syntax valid");
                int fsq = shApp.exec.indexOf('\'');
                int lsq = shApp.exec.lastIndexOf('\'');
                String inner = shApp.exec.substring(fsq + 1, lsq);
                Process pi = new ProcessBuilder("/bin/sh", "-n", "-c", inner).start();
                check(pi.waitFor() == 0, shApp.key + " inner POSIX sh syntax valid");
            }
        }
        check(boxWine.appOverrides.size() == 1, "box64-wine has 1 app override");
        TemplateLogic.TemplateAppOverride wineExpOv = boxWine.appOverrides.get("builtin:wine-explorer");
        check(wineExpOv != null && DesktopLogic.ORIENT_LANDSCAPE.equals(wineExpOv.orientation)
            && wineExpOv.disableAutoIme && wineExpOv.extraArgs.isEmpty() && wineExpOv.extraEnv.isEmpty(),
            "box64-wine sets landscape + disableAutoIme on builtin:wine-explorer");

        /* 1b. Suggested instance names & deduplication + DesktopLogic.ZED_APPS zeditor */
        check("GPU Demo".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_GPU_BENCHMARK)),
            "suggested name GPU Demo");
        check("Creative".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_CREATIVE_SUITE)),
            "suggested name Creative");
        check("Dev".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_DEV_WORKSPACE)),
            "suggested name Dev");
        check("Vulkan AI".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_LOCAL_VULKAN_AI)),
            "suggested name Vulkan AI");
        check("KDE Desktop".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_KDE_DESKTOP)),
            "suggested name KDE Desktop");
        check("WPS Office".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_WPS_OFFICE)),
            "suggested name WPS Office");
        check("Windows (Box64)".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_BOX64_WINE)),
            "suggested name Windows (Box64)");
        check("".equals(BuiltinTemplates.suggestedInstanceName(TemplateLogic.BUILTIN_ID_MINIMAL))
            && "".equals(BuiltinTemplates.suggestedInstanceName("custom-tpl"))
            && "".equals(BuiltinTemplates.suggestedInstanceName(null)),
            "suggested name empty for minimal/custom/null");
        check("GPU Demo".equals(BuiltinTemplates.deduplicateInstanceName("GPU Demo", Collections.emptyList())),
            "dedup no conflict");
        check("GPU Demo 2".equals(BuiltinTemplates.deduplicateInstanceName("GPU Demo", Collections.singletonList("gpu demo"))),
            "dedup case-insensitive conflict -> 2");
        check("GPU Demo 3".equals(BuiltinTemplates.deduplicateInstanceName("GPU Demo", Arrays.asList("GPU Demo", "GPU Demo 2"))),
            "dedup sequential conflict -> 3");

        check(DesktopLogic.matchRecipe("zeditor", "", "") == DesktopLogic.RECIPE_ZED,
            "DesktopLogic.ZED_APPS matches zeditor execBase");
        check(DesktopLogic.matchRecipe("ZEDITOR", "", "dev.zed.Zed.desktop") == DesktopLogic.RECIPE_ZED,
            "DesktopLogic.ZED_APPS matches uppercase ZEDITOR");
        String zeditorLaunch = DesktopLogic.buildLaunchScript(
            "zeditor", "zeditor", "", "dev.zed.Zed.desktop", "", false, true, true, "", "");
        check(zeditorLaunch.contains("--foreground") && !zeditorLaunch.contains("ZED_ALLOW_ROOT"),
            "zeditor uses Zed recipe with --foreground and no root env for dev user");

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
            && parsed.packages.get(1).allowUnfree && !parsed.packages.get(1).allowLocalBuild
            && parsed.packages.get(1).systems.size() == 2,
            "packages round-trip, strip system prefix, and never honor allowLocalBuild for non-builtin pkgs");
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
            + "  \"packages\": [\"foot\", {\"attr\": \"git\", \"allowLocalBuild\": true}, "
            + "{\"sourceId\": \"oronix-packages\", \"attr\": \"turnip-standard\", \"allowLocalBuild\": true}, "
            + "{\"sourceId\": \"oronix-packages\", \"attr\": \"box64-wine\"}, "
            + "{\"sourceId\": \"oronix-packages\", \"attr\": \"preset-kde\"}],\n"
            + "  \"sources\": [{\"id\": \"local\", \"flakeUrl\": \"path:/etc/passwd\"}],\n"
            + "  \"extraCaches\": [{\"url\": \"file:///etc/shadow\", \"publicKey\": \"bad\"}]\n"
            + "}";
        TemplateLogic.TemplateSpec safeParsed = TemplateLogic.parseTemplateJson(hostile);
        check(!safeParsed.builtin && safeParsed.packages.size() == 5
            && "foot".equals(safeParsed.packages.get(0).attr)
            && !safeParsed.packages.get(1).allowLocalBuild
            && !safeParsed.packages.get(2).allowLocalBuild
            && safeParsed.packages.get(3).allowLocalBuild
            && safeParsed.packages.get(4).allowLocalBuild
            && safeParsed.sources.isEmpty() && safeParsed.extraCaches.isEmpty(),
            "ignores hostile fields & JSON allowLocalBuild, derives allowLocalBuild only for trusted oronix-packages glue");

        /* External JSON attempting to spoof builtin ID + builtin=true cannot bypass executable-override warning */
        String spoofBuiltin = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"id\": \"builtin_gpu_benchmark\",\n"
            + "  \"name\": \"builtin_gpu_benchmark\",\n"
            + "  \"builtin\": true,\n"
            + "  \"packages\": [],\n"
            + "  \"customApps\": [{\"key\": \"builtin:evil\", \"name\": \"Evil\", \"exec\": \"id\", \"terminal\": true}]\n"
            + "}";
        TemplateLogic.TemplateSpec spoofParsed = TemplateLogic.parseTemplateJson(spoofBuiltin);
        check(!spoofParsed.builtin && !TemplateLogic.isBuiltinId(spoofParsed.id)
            && TemplateLogic.collectExecutableOverrides(spoofParsed).size() == 1,
            "spoofed builtin JSON stripped of builtin flag & builtin id and still flags executable override");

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

        /* 6b. Export with built-in qrzbing-nur-packages (both managed & CLI-installed) omits redundant source/cache */
        TemplateLogic.ExportInput wpsEx = new TemplateLogic.ExportInput();
        wpsEx.templateName = "My Office";
        wpsEx.fakeRoot = false;
        wpsEx.username = "office";
        wpsEx.compatSandbox = Boolean.TRUE;
        wpsEx.nowMs = 12345L;
        wpsEx.allSources = NixStoreLogic.builtinSources();
        wpsEx.allCaches = MirrorLogic.mergeExtraCaches(null);
        wpsEx.installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg(NixStoreLogic.QRZ_NUR_SOURCE_ID, "wpsoffice-365", "e53d8ffa",
                "/nix/store/11111111111111111111111111111111-wpsoffice-365-12.1.2.30327",
                Collections.singletonList("wps-office-wps.desktop"), "wpsoffice-365",
                "12.1.2.30327", "", "github:qrzbing/nur-packages/e53d8ffa", true, Collections.emptyList()),
            new NixStoreLogic.InstalledPkg("", "wpsoffice-365-cli", "",
                "/nix/store/22222222222222222222222222222222-wpsoffice-365-cli",
                Collections.emptyList(), "wpsoffice-365-cli",
                "", "", "", false, Collections.emptyList(),
                "packages.aarch64-linux.other-nur-tool",
                "github:qrzbing/nur-packages/1234567890abcdef1234567890abcdef12345678?narHash=sha256-x"),
            new NixStoreLogic.InstalledPkg(NixStoreLogic.DEFAULT_SOURCE_ID, "carlito", NixStoreLogic.DEFAULT_REV,
                "/nix/store/33333333333333333333333333333333-carlito-1.0",
                Collections.emptyList(), "carlito"));
        TemplateLogic.ExportReport wpsRep = TemplateLogic.exportFromInstance(wpsEx);
        check(wpsRep.exportedPkgCount == 3 && wpsRep.skippedItems.isEmpty()
            && wpsRep.template.sources.isEmpty() && wpsRep.template.extraCaches.isEmpty()
            && NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(wpsRep.template.packages.get(0).sourceId)
            && "wpsoffice-365".equals(wpsRep.template.packages.get(0).attr)
            && wpsRep.template.packages.get(0).allowUnfree
            && NixStoreLogic.QRZ_NUR_SOURCE_ID.equals(wpsRep.template.packages.get(1).sourceId)
            && "other-nur-tool".equals(wpsRep.template.packages.get(1).attr)
            && NixStoreLogic.DEFAULT_SOURCE_ID.equals(wpsRep.template.packages.get(2).sourceId),
            "exportFromInstance preserves built-in qrzbing-nur-packages without exporting built-in source/cache");

        /* 6c. Export with built-in oronix-packages preserves trusted glue flag without exporting built-in source/cache */
        TemplateLogic.ExportInput wineEx = new TemplateLogic.ExportInput();
        wineEx.templateName = "My Wine";
        wineEx.fakeRoot = false;
        wineEx.username = "wine";
        wineEx.zink = Boolean.TRUE;
        wineEx.nowMs = 23456L;
        wineEx.allSources = NixStoreLogic.builtinSources();
        wineEx.installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", "",
                "/nix/store/44444444444444444444444444444444-oronix-box64-wine",
                Collections.emptyList(), "box64-wine"),
            new NixStoreLogic.InstalledPkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "preset-kde", "",
                "/nix/store/55555555555555555555555555555555-oronix-preset-kde",
                Collections.emptyList(), "preset-kde"),
            new NixStoreLogic.InstalledPkg(NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "turnip-standard", "",
                "/nix/store/66666666666666666666666666666666-turnip-oronix-standard-v27.0.0",
                Collections.emptyList(), "turnip-standard"));
        TemplateLogic.ExportReport wineRep = TemplateLogic.exportFromInstance(wineEx);
        check(wineRep.exportedPkgCount == 3 && wineRep.skippedItems.isEmpty()
            && wineRep.template.sources.isEmpty() && wineRep.template.extraCaches.isEmpty()
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(wineRep.template.packages.get(0).sourceId)
            && "box64-wine".equals(wineRep.template.packages.get(0).attr)
            && wineRep.template.packages.get(0).allowLocalBuild
            && Collections.singletonList("aarch64-linux").equals(wineRep.template.packages.get(0).systems)
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(wineRep.template.packages.get(1).sourceId)
            && "preset-kde".equals(wineRep.template.packages.get(1).attr)
            && wineRep.template.packages.get(1).allowLocalBuild
            && wineRep.template.packages.get(1).systems.isEmpty()
            && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(wineRep.template.packages.get(2).sourceId)
            && "turnip-standard".equals(wineRep.template.packages.get(2).attr)
            && !wineRep.template.packages.get(2).allowLocalBuild,
            "exportFromInstance preserves built-in oronix-packages pkgs and sets allowLocalBuild only for trusted glue");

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

        System.out.println("TemplateLogicTest: " + passed + " checks passed");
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
