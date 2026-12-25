package today.honkai.oronix.store;

import android.content.Context;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/**
 * Isolated NixStore preferences (custom package sources, last selected store source, and
 * source-build attribute whitelist), decoupled from core {@link PrefsStore}.
 */
public final class StorePrefs {
    static final String KEY_CUSTOM_SOURCES = "nix_custom_sources";
    static final String KEY_LAST_STORE_SOURCE = "store_last_source";
    static final String KEY_BUILD_WHITELIST = "nix_build_whitelist";
    static final String KEY_FEATURED_LAST_CHECK_MS = "store_featured_last_check_ms";

    private StorePrefs() {}

    static Set<String> getBuildWhitelist(Context ctx) {
        Set<String> raw = PrefsStore.prefs(ctx).getStringSet(KEY_BUILD_WHITELIST, null);
        Set<String> out = new TreeSet<>();
        if (raw != null) {
            for (String s : raw) {
                if (NixStoreLogic.isValidAttr(s)) out.add(s);
            }
        }
        return out;
    }

    static void setBuildWhitelist(Context ctx, Set<String> items) {
        Set<String> clean = new TreeSet<>();
        if (items != null) {
            for (String s : items) {
                if (NixStoreLogic.isValidAttr(s)) clean.add(s);
            }
        }
        PrefsStore.prefs(ctx).edit().putStringSet(KEY_BUILD_WHITELIST, clean).apply();
    }

    public static List<NixStoreLogic.SourceSpec> getCustomSources(Context ctx) {
        String raw = PrefsStore.prefs(ctx).getString(KEY_CUSTOM_SOURCES, "");
        return NixStoreLogic.parseCustomSourcesJson(raw);
    }

    public static void saveCustomSources(Context ctx, List<NixStoreLogic.SourceSpec> list) {
        PrefsStore.prefs(ctx).edit()
            .putString(KEY_CUSTOM_SOURCES, NixStoreLogic.serializeCustomSourcesJson(list)).apply();
    }

    public static void clearSourceCacheRefs(Context ctx, String cacheId) {
        if (cacheId == null || cacheId.isEmpty()) return;
        List<NixStoreLogic.SourceSpec> list = getCustomSources(ctx);
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            NixStoreLogic.SourceSpec s = list.get(i);
            if (cacheId.equals(s.cacheId)) {
                list.set(i, new NixStoreLogic.SourceSpec(
                    s.id, s.name, s.type, s.flakeUrl, s.indexUrl, s.attrStripPrefix, "", s.builtin));
                changed = true;
            }
        }
        if (changed) saveCustomSources(ctx, list);
    }

    static String getLastStoreSource(Context ctx) {
        return PrefsStore.prefs(ctx).getString(KEY_LAST_STORE_SOURCE, NixStoreLogic.DEFAULT_SOURCE_ID);
    }

    static void setLastStoreSource(Context ctx, String sourceId) {
        String sid = NixStoreLogic.isValidSourceId(sourceId) ? sourceId : NixStoreLogic.DEFAULT_SOURCE_ID;
        PrefsStore.prefs(ctx).edit().putString(KEY_LAST_STORE_SOURCE, sid).apply();
    }

    static long getFeaturedLastCheckMs(Context ctx) {
        return PrefsStore.prefs(ctx).getLong(KEY_FEATURED_LAST_CHECK_MS, 0L);
    }

    static void setFeaturedLastCheckMs(Context ctx, long ms) {
        PrefsStore.prefs(ctx).edit().putLong(KEY_FEATURED_LAST_CHECK_MS, Math.max(0L, ms)).apply();
    }

    public static String sourcesSummary(Context ctx) {
        int b = NixStoreLogic.builtinSources().size();
        int n = getCustomSources(ctx).size();
        if (n == 0) {
            StringBuilder sb = new StringBuilder();
            for (NixStoreLogic.SourceSpec s : NixStoreLogic.builtinSources()) {
                if (sb.length() > 0) sb.append(" \u00b7 ");
                sb.append(s.name);
            }
            return sb.toString();
        }
        return I18n.t(S.distro_sources_summary, b, n);
    }
}
