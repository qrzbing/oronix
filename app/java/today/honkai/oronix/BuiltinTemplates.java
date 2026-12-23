package today.honkai.oronix;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-JVM catalog of official APK-bundled install templates (zero Android or org.json dependencies).
 *
 * Built-in IDs are tracked in a static set without touching I18n during class initialization;
 * localized TemplateSpec instances are constructed on demand via {@link #all()} and {@link #find(String)}.
 */
final class BuiltinTemplates {
    static final String ID_MINIMAL = "builtin_minimal";
    static final String ID_KDE_DESKTOP = "builtin_kde_desktop";
    static final String ID_GPU_BENCHMARK = "builtin_gpu_benchmark";
    static final String ID_CREATIVE_SUITE = "builtin_creative_suite";
    static final String ID_DEV_WORKSPACE = "builtin_dev_workspace";
    static final String ID_LOCAL_VULKAN_AI = "builtin_local_vulkan_ai";
    static final String ID_WPS_OFFICE = "builtin_wps_office";
    static final String ID_BOX64_WINE = "builtin_box64_wine";

    static final Set<String> BUILTIN_IDS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        ID_MINIMAL,
        ID_KDE_DESKTOP,
        ID_GPU_BENCHMARK,
        ID_CREATIVE_SUITE,
        ID_DEV_WORKSPACE,
        ID_LOCAL_VULKAN_AI,
        ID_WPS_OFFICE,
        ID_BOX64_WINE
    )));

    private static final String OFFICIAL_AUTHOR = "Oronix";

    private BuiltinTemplates() {}

    static boolean isBuiltinId(String id) {
        return id != null && !id.isEmpty() && BUILTIN_IDS.contains(id);
    }

    static List<TemplateLogic.TemplateSpec> all() {
        return Arrays.asList(
            buildMinimal(),
            buildKdeDesktop(),
            buildGpuBenchmark(),
            buildCreativeSuite(),
            buildDevWorkspace(),
            buildLocalVulkanAi(),
            buildWpsOffice(),
            buildBox64Wine()
        );
    }

    static TemplateLogic.TemplateSpec find(String id) {
        if (!isBuiltinId(id)) return null;
        switch (id) {
            case ID_MINIMAL: return buildMinimal();
            case ID_KDE_DESKTOP: return buildKdeDesktop();
            case ID_GPU_BENCHMARK: return buildGpuBenchmark();
            case ID_CREATIVE_SUITE: return buildCreativeSuite();
            case ID_DEV_WORKSPACE: return buildDevWorkspace();
            case ID_LOCAL_VULKAN_AI: return buildLocalVulkanAi();
            case ID_WPS_OFFICE: return buildWpsOffice();
            case ID_BOX64_WINE: return buildBox64Wine();
            default: return null;
        }
    }

    static String suggestedInstanceName(String templateId) {
        if (templateId == null) return "";
        switch (templateId) {
            case ID_GPU_BENCHMARK: return "GPU Demo";
            case ID_CREATIVE_SUITE: return "Creative";
            case ID_DEV_WORKSPACE: return "Dev";
            case ID_LOCAL_VULKAN_AI: return "Vulkan AI";
            case ID_KDE_DESKTOP: return "KDE Desktop";
            case ID_WPS_OFFICE: return "WPS Office";
            case ID_BOX64_WINE: return "Windows (Box64)";
            default: return "";
        }
    }

    static String deduplicateInstanceName(String base, Collection<String> existingNames) {
        if (base == null || base.trim().isEmpty()) return "";
        String clean = base.trim();
        if (existingNames == null || existingNames.isEmpty()) return clean;
        Set<String> used = new HashSet<>();
        for (String n : existingNames) {
            if (n != null && !n.trim().isEmpty()) used.add(n.trim().toLowerCase(Locale.ROOT));
        }
        if (!used.contains(clean.toLowerCase(Locale.ROOT))) return clean;
        for (int i = 2; i < 1000; i++) {
            String cand = clean + " " + i;
            if (!used.contains(cand.toLowerCase(Locale.ROOT))) return cand;
        }
        return clean;
    }

    private static TemplateLogic.TemplateSpec baseSpec(String id, int nameRes, int descRes) {
        TemplateLogic.TemplateSpec spec = new TemplateLogic.TemplateSpec();
        spec.id = id;
        spec.name = I18n.t(nameRes);
        spec.description = I18n.t(descRes);
        spec.author = OFFICIAL_AUTHOR;
        spec.builtin = true;
        return spec;
    }

    private static TemplateLogic.TemplatePkg officialPkg(String attr) {
        return new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, attr, false, false, null);
    }

    private static TemplateLogic.TemplateSpec buildMinimal() {
        return baseSpec(ID_MINIMAL, S.tpl_builtin_minimal_name, S.tpl_builtin_minimal_desc);
    }

    private static TemplateLogic.TemplateSpec buildKdeDesktop() {
        TemplateLogic.TemplateSpec kde = baseSpec(ID_KDE_DESKTOP, S.tpl_builtin_kde_name, S.tpl_builtin_kde_desc);
        kde.packages.add(officialPkg("kdePackages.dolphin"));
        kde.packages.add(officialPkg("kdePackages.kde-cli-tools"));
        kde.packages.add(officialPkg("shared-mime-info"));
        kde.packages.add(officialPkg("kdePackages.kio-extras"));
        kde.packages.add(officialPkg("kdePackages.breeze-icons"));
        return kde;
    }

    private static TemplateLogic.TemplateSpec buildGpuBenchmark() {
        TemplateLogic.TemplateSpec gpu = baseSpec(ID_GPU_BENCHMARK, S.tpl_builtin_gpu_bench_name, S.tpl_builtin_gpu_bench_desc);
        gpu.packages.add(officialPkg("vkmark"));
        gpu.packages.add(officialPkg("glmark2"));
        gpu.packages.add(officialPkg("mesa-demos"));
        gpu.packages.add(officialPkg("vulkan-tools"));
        gpu.zink = Boolean.TRUE;
        gpu.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:gpu-info",
            "Vulkan & EGL Info",
            "sh -c 'vulkaninfo --summary; echo; eglinfo -p wayland -B'",
            true,
            ""));
        gpu.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:gpu-vkmark",
            "vkmark (Vulkan 1080p)",
            "vkmark --winsys wayland --size 1920x1080",
            true,
            ""));
        gpu.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:gpu-glmark2",
            "glmark2 (OpenGL 1080p)",
            "glmark2-wayland --size 1920x1080",
            true,
            ""));
        gpu.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:gpu-vkcube",
            "vkcube (Wayland)",
            "vkcube-wayland",
            false,
            ""));
        return gpu;
    }

    private static TemplateLogic.TemplateSpec buildCreativeSuite() {
        TemplateLogic.TemplateSpec creative = baseSpec(
            ID_CREATIVE_SUITE, S.tpl_builtin_creative_name, S.tpl_builtin_creative_desc);
        creative.packages.add(officialPkg("blender"));
        creative.packages.add(officialPkg("krita"));
        creative.packages.add(officialPkg("kdePackages.breeze-icons"));
        creative.zink = Boolean.TRUE;

        TemplateLogic.TemplateAppOverride blenderOv = new TemplateLogic.TemplateAppOverride();
        blenderOv.orientation = DesktopLogic.ORIENT_LANDSCAPE;
        blenderOv.disableAutoIme = true;
        creative.appOverrides.put("blender.desktop", blenderOv);

        TemplateLogic.TemplateAppOverride kritaOv = new TemplateLogic.TemplateAppOverride();
        kritaOv.orientation = DesktopLogic.ORIENT_LANDSCAPE;
        kritaOv.disableAutoIme = true;
        creative.appOverrides.put("org.kde.krita.desktop", kritaOv);
        return creative;
    }

    private static TemplateLogic.TemplateSpec buildDevWorkspace() {
        TemplateLogic.TemplateSpec dev = baseSpec(ID_DEV_WORKSPACE, S.tpl_builtin_dev_name, S.tpl_builtin_dev_desc);
        dev.packages.add(officialPkg("vscodium"));
        dev.packages.add(officialPkg("zed-editor"));
        dev.packages.add(officialPkg("git"));
        dev.packages.add(officialPkg("ripgrep"));
        dev.packages.add(officialPkg("fd"));
        dev.packages.add(officialPkg("foot"));
        dev.fakeRoot = Boolean.FALSE;
        dev.username = "dev";
        dev.compatSandbox = Boolean.TRUE;
        dev.zink = Boolean.TRUE;
        return dev;
    }

    private static TemplateLogic.TemplateSpec buildLocalVulkanAi() {
        TemplateLogic.TemplateSpec ai = baseSpec(
            ID_LOCAL_VULKAN_AI, S.tpl_builtin_vulkan_ai_name, S.tpl_builtin_vulkan_ai_desc);
        ai.packages.add(officialPkg("llama-cpp-vulkan"));
        ai.packages.add(officialPkg("vulkan-tools"));
        ai.packages.add(officialPkg("curl"));
        ai.zink = Boolean.TRUE;
        ai.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:ai-devices",
            "Vulkan AI Devices",
            "sh -c 'llama-server --list-devices; echo; vulkaninfo --summary | head -n 30; echo; echo \"Run: llama-server -hf <org/repo-GGUF> --host 127.0.0.1 --port 8080\"'",
            true,
            ""));
        ai.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:ai-webui",
            "Llama.cpp WebUI",
            "sh -c '"
                + "PORT=\"${ORONIX_LLM_PORT:-8080}\"; "
                + "echo \"=== Vulkan AI Devices ===\"; "
                + "llama-server --list-devices 2>&1 || true; "
                + "echo \"=== Memory ===\"; "
                + "grep -E \"^(MemTotal|MemAvailable):\" /proc/meminfo 2>/dev/null || true; "
                + "echo; "
                + "if [ $# -eq 0 ]; then "
                + "if [ -n \"${ORONIX_LLM_MODEL:-}\" ]; then "
                + "set -- -m \"$ORONIX_LLM_MODEL\"; "
                + "else "
                + "FOUND=\"\"; "
                + "for d in \"$HOME/models\" \"$HOME\" /mnt/sdcard/Models /mnt/sdcard/Download; do "
                + "[ -d \"$d\" ] || continue; "
                + "for f in \"$d\"/*.gguf \"$d\"/*/*.gguf; do "
                + "[ -f \"$f\" ] || continue; "
                + "case \"$f\" in *[mM][mM][pP][rR][oO][jJ]*) continue ;; esac; "
                + "FOUND=\"$f\"; break 2; "
                + "done; "
                + "done; "
                + "if [ -n \"$FOUND\" ]; then "
                + "echo \"Using model: $FOUND\"; "
                + "set -- -m \"$FOUND\"; "
                + "else "
                + "echo \"No .gguf model found in ~/models, ~, /mnt/sdcard/Models, or /mnt/sdcard/Download.\"; "
                + "printf \"Enter .gguf path or HuggingFace -hf repo (e.g. org/repo-GGUF), or press Enter to exit: \"; "
                + "IFS= read -r INP || exit 0; "
                + "[ -n \"$INP\" ] || exit 0; "
                + "case \"$INP\" in "
                + "~/*) set -- -m \"$HOME/${INP#~/}\" ;; "
                + "/*|./*|../*|*.gguf|*.GGUF) set -- -m \"$INP\" ;; "
                + "-*) set -- $INP ;; "
                + "*/*) set -- -hf \"$INP\" ;; "
                + "*) set -- -m \"$INP\" ;; "
                + "esac; "
                + "fi; "
                + "fi; "
                + "fi; "
                + "echo \"Starting llama-server on http://127.0.0.1:${PORT} ...\"; "
                + "llama-server --host 127.0.0.1 --port \"${PORT}\" -ngl 99 \"$@\" & "
                + "SRV_PID=$!; "
                + "trap \"kill ${SRV_PID} 2>/dev/null || true; wait ${SRV_PID} 2>/dev/null || true; exit 0\" INT TERM; "
                + "i=0; "
                + "while [ \"$i\" -lt 120 ]; do "
                + "kill -0 \"${SRV_PID}\" 2>/dev/null || break; "
                + "if curl -fsS \"http://127.0.0.1:${PORT}/health\" >/dev/null 2>&1; then "
                + "echo \"WebUI ready: http://127.0.0.1:${PORT}\"; "
                + "if command -v xdg-open >/dev/null 2>&1; then "
                + "xdg-open \"http://127.0.0.1:${PORT}\" >/dev/null 2>&1 & "
                + "fi; "
                + "break; "
                + "fi; "
                + "sleep 1; "
                + "i=$((i + 1)); "
                + "done; "
                + "wait \"${SRV_PID}\""
                + "' oronix-llama",
            true,
            ""));
        return ai;
    }

    private static TemplateLogic.TemplateSpec buildWpsOffice() {
        TemplateLogic.TemplateSpec wps = baseSpec(
            ID_WPS_OFFICE, S.tpl_builtin_wps_office_name, S.tpl_builtin_wps_office_desc);
        wps.packages.add(new TemplateLogic.TemplatePkg(
            NixStoreLogic.QRZ_NUR_SOURCE_ID, "wpsoffice-365", true, false,
            Arrays.asList("aarch64-linux", "x86_64-linux")));
        wps.packages.add(officialPkg("carlito"));
        wps.packages.add(officialPkg("caladea"));
        wps.packages.add(officialPkg("liberation_ttf"));
        wps.packages.add(officialPkg("dejavu_fonts"));
        /* WPS embeds Chromium CEF (promecefpluginhost): run unprivileged with app-sandbox compat; leave lang/zink inherited. */
        wps.fakeRoot = Boolean.FALSE;
        wps.username = "office";
        wps.compatSandbox = Boolean.TRUE;

        TemplateLogic.TemplateAppOverride diagOv = new TemplateLogic.TemplateAppOverride();
        diagOv.hidden = true;
        wps.appOverrides.put("wps-office-diagnostictool.desktop", diagOv);
        return wps;
    }

    private static TemplateLogic.TemplateSpec buildBox64Wine() {
        TemplateLogic.TemplateSpec wine = baseSpec(
            ID_BOX64_WINE, S.tpl_builtin_box64_wine_name, S.tpl_builtin_box64_wine_desc);
        wine.packages.add(new TemplateLogic.TemplatePkg(
            NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID, "box64-wine", false, true,
            Collections.singletonList("aarch64-linux")));
        wine.packages.add(officialPkg("dejavu_fonts"));
        wine.fakeRoot = Boolean.FALSE;
        wine.username = "wine";
        wine.zink = Boolean.TRUE;
        wine.compatSandbox = Boolean.TRUE;

        wine.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:wine-run",
            "Run Windows .exe",
            "sh -c '"
                + "TARGET=\"\"; "
                + "if [ $# -gt 0 ]; then "
                + "TARGET=\"$1\"; shift; "
                + "else "
                + "echo \"=== Run Windows .exe / .msi (Box64 + Wine) ===\"; "
                + "mkdir -p \"$HOME/Windows\" 2>/dev/null || true; "
                + "TMP_LIST=\"$(mktemp /tmp/oronix-wine-list.XXXXXX 2>/dev/null || echo /tmp/oronix-wine-list.$$)\"; "
                + "trap \"rm -f -- \\\"\\$TMP_LIST\\\"\" EXIT; "
                + "trap \"rm -f -- \\\"\\$TMP_LIST\\\"; exit 130\" INT TERM; "
                + ": > \"$TMP_LIST\"; "
                + "N=0; "
                + "for d in \"$HOME/Windows\" /mnt/sdcard/Download; do "
                + "[ -d \"$d\" ] || continue; "
                + "for f in \"$d\"/*.[eE][xX][eE] \"$d\"/*.[mM][sS][iI] "
                + "\"$d\"/*/*.[eE][xX][eE] \"$d\"/*/*.[mM][sS][iI]; do "
                + "[ -f \"$f\" ] || continue; "
                + "N=$((N + 1)); "
                + "printf \"%s\\n\" \"$f\" >> \"$TMP_LIST\"; "
                + "echo \"[$N] $f\"; "
                + "[ \"$N\" -ge 30 ] && break 2; "
                + "done; "
                + "done; "
                + "if [ \"$N\" -eq 0 ]; then "
                + "echo \"No .exe or .msi found in ~/Windows or /mnt/sdcard/Download.\"; "
                + "fi; "
                + "echo; "
                + "printf \"Enter number or path to .exe / .msi (Enter to exit): \"; "
                + "IFS= read -r INP || exit 0; "
                + "if [ -z \"$INP\" ]; then exit 0; fi; "
                + "case \"$INP\" in "
                + "*[!0-9]*) TARGET=\"$INP\" ;; "
                + "*) "
                + "if [ \"$INP\" -ge 1 ] && [ \"$INP\" -le \"$N\" ]; then "
                + "I=0; "
                + "while IFS= read -r LINE; do "
                + "I=$((I + 1)); "
                + "if [ \"$I\" -eq \"$INP\" ]; then TARGET=\"$LINE\"; break; fi; "
                + "done < \"$TMP_LIST\"; "
                + "else TARGET=\"$INP\"; fi ;; "
                + "esac; "
                + "rm -f -- \"$TMP_LIST\"; "
                + "fi; "
                + "case \"$TARGET\" in ~/*) TARGET=\"$HOME/${TARGET#~/}\" ;; esac; "
                + "case \"$TARGET\" in /*) ;; *) TARGET=\"$PWD/$TARGET\" ;; esac; "
                + "if [ ! -f \"$TARGET\" ]; then echo \"File not found: $TARGET\"; exit 1; fi; "
                + "echo \"Launching: $TARGET\"; "
                + "case \"$TARGET\" in "
                + "*.[mM][sS][iI]) exec oronix-wine msiexec /i \"$TARGET\" \"$@\" ;; "
                + "*) cd -- \"$(dirname -- \"$TARGET\")\" 2>/dev/null || true; exec oronix-wine \"$TARGET\" \"$@\" ;; "
                + "esac"
                + "' oronix-wine-run",
            true,
            ""));

        wine.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:wine-cfg",
            "Wine Configuration",
            "oronix-wine winecfg",
            false,
            ""));

        wine.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:wine-explorer",
            "Wine File Explorer",
            "oronix-wine winefile",
            false,
            ""));

        wine.customApps.add(new TemplateLogic.TemplateCustomApp(
            "builtin:wine-dxvk",
            "Wine / DXVK Status & Setup",
            "sh -c '"
                + "while true; do "
                + "PFX=\"${WINEPREFIX:-${XDG_DATA_HOME:-$HOME/.local/share}/oronix-wine/default}\"; "
                + "echo; "
                + "echo \"=== Oronix Wine / DXVK Status & Setup ===\"; "
                + "oronix-dxvk-setup status \"$PFX\" || true; "
                + "echo \"Zink: ${MESA_LOADER_DRIVER_OVERRIDE:-off}\"; "
                + "if command -v oronix-box64 >/dev/null 2>&1; then "
                + "printf \"Box64: \"; oronix-box64 --version 2>/dev/null | head -n 1 || true; "
                + "fi; "
                + "echo; "
                + "echo \"[1] Install DXVK 3.1.1 (64-bit + 32-bit, Default)\"; "
                + "echo \"[2] Revert to WineD3D (OpenGL / Zink)\"; "
                + "echo \"[3] Reset Wine Prefix ($PFX)\"; "
                + "echo \"[4] Run 64-bit + 32-bit WoW64 & DXVK Probe\"; "
                + "echo \"[0] Exit\"; "
                + "printf \"Select [0-4]: \"; "
                + "IFS= read -r CH || exit 0; "
                + "case \"$CH\" in "
                + "1) oronix-dxvk-setup install \"$PFX\" || true ;; "
                + "2) oronix-dxvk-setup uninstall \"$PFX\" || true ;; "
                + "3) "
                + "printf \"Delete and recreate %s? [y/N]: \" \"$PFX\"; "
                + "IFS= read -r ANS || continue; "
                + "case \"$ANS\" in "
                + "y|Y|yes|YES) "
                + "WINEPREFIX=\"$PFX\" wineserver -k >/dev/null 2>&1 || true; "
                + "rm -rf \"$PFX\"; "
                + "echo \"Re-initializing prefix...\"; "
                + "WINEPREFIX=\"$PFX\" oronix-wine wineboot --init || true; "
                + "WINEPREFIX=\"$PFX\" wineserver -w >/dev/null 2>&1 || true; "
                + "echo \"Prefix reset complete.\" ;; "
                + "*) echo \"Cancelled.\" ;; "
                + "esac ;; "
                + "4) "
                + "echo \"--- 64-bit cmd.exe ---\"; "
                + "WINEPREFIX=\"$PFX\" oronix-wine cmd.exe /c \"echo ARCH64=%PROCESSOR_ARCHITECTURE%\" || true; "
                + "echo \"--- 32-bit syswow64 cmd.exe ---\"; "
                + "WINEPREFIX=\"$PFX\" oronix-wine \"C:\\\\windows\\\\syswow64\\\\cmd.exe\" /c \"echo ARCH32=%PROCESSOR_ARCHITECTURE% W6432=%PROCESSOR_ARCHITEW6432%\" || true; "
                + "echo \"--- DXVK / Vulkan Probe (64-bit + 32-bit) ---\"; "
                + "DXVK_LOG_LEVEL=info WINEPREFIX=\"$PFX\" oronix-wine dxdiag /t /tmp/oronix-dxdiag64.txt 2>&1 | grep -E \"DXVK|Found device|Vulkan|Turnip|Adreno|err:\" | head -n 15 || true; "
                + "DXVK_LOG_LEVEL=info WINEPREFIX=\"$PFX\" oronix-wine \"C:\\\\windows\\\\syswow64\\\\dxdiag.exe\" /t /tmp/oronix-dxdiag32.txt 2>&1 | grep -E \"DXVK|Found device|Vulkan|Turnip|Adreno|err:\" | head -n 15 || true; "
                + "rm -f /tmp/oronix-dxdiag64.txt /tmp/oronix-dxdiag32.txt ;; "
                + "0|\"\") exit 0 ;; "
                + "*) echo \"Invalid option: $CH\" ;; "
                + "esac; "
                + "done"
                + "' oronix-wine-dxvk",
            true,
            ""));

        TemplateLogic.TemplateAppOverride explorerOv = new TemplateLogic.TemplateAppOverride();
        explorerOv.orientation = DesktopLogic.ORIENT_LANDSCAPE;
        explorerOv.disableAutoIme = true;
        wine.appOverrides.put("builtin:wine-explorer", explorerOv);
        return wine;
    }
}
