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

    static final Set<String> BUILTIN_IDS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        ID_MINIMAL,
        ID_KDE_DESKTOP,
        ID_GPU_BENCHMARK,
        ID_CREATIVE_SUITE,
        ID_DEV_WORKSPACE,
        ID_LOCAL_VULKAN_AI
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
            buildLocalVulkanAi()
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
        return ai;
    }
}
