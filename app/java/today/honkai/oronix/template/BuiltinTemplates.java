package today.honkai.oronix.template;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Minimal built-in preset and instance-name deduplication helper (pure JVM, zero Android deps).
 *
 * All full presets (KDE, GPU Benchmark, Creative, Dev, Vulkan AI, WPS Office, Box64 + Wine)
 * live in the official {@code oronix-packages} catalog ({@code presets-index.json}).
 */
public final class BuiltinTemplates {
    static final String ID_MINIMAL = "builtin_minimal";
    private static final String OFFICIAL_AUTHOR = "Oronix";

    private BuiltinTemplates() {}

    static boolean isMinimalId(String id) {
        return ID_MINIMAL.equals(id);
    }

    static TemplateLogic.TemplateSpec buildMinimal() {
        TemplateLogic.TemplateSpec spec = new TemplateLogic.TemplateSpec();
        spec.id = ID_MINIMAL;
        spec.name = I18n.t(S.tpl_builtin_minimal_name);
        spec.description = I18n.t(S.tpl_builtin_minimal_desc);
        spec.author = OFFICIAL_AUTHOR;
        spec.builtin = true;
        spec.official = true;
        spec.sourceId = TemplateSourceLogic.OFFICIAL_SOURCE_ID;
        spec.sourceName = TemplateSourceLogic.OFFICIAL_SOURCE_NAME;
        return spec;
    }

    public static String deduplicateInstanceName(String base, Collection<String> existingNames) {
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
}
