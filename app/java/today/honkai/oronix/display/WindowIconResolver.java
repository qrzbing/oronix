package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.LruCache;
import java.util.Locale;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.AppCatalog;

/**
 * 4-tier zero-main-thread-I/O window icon resolver with a bounded LRU cache and relative propagation.
 *
 * Tier 0: verify existing PendingLaunch bitmap against AppCatalog RAM cache (rejecting cold monograms).
 * Tier 1: walk parent chain (<= 8 hops, cycle-guarded), preferring iconReal.
 * Tier 2: scan live siblings in the same instance: effectiveAppKey > normalized appId > non-X11 clientPid.
 * Tier 3: RAM AppCatalog / bounded LRU fast-path; else deduped async worker resolution with callback dispatch.
 */
final class WindowIconResolver {
    private static final int ICON_CACHE_MAX_ENTRIES = 64;
    private static final int MAX_PARENT_HOPS = 8;

    interface Host {
        WaylandWindowRegistry.WindowEntry getWindow(int winId);
        int windowCount();
        WaylandWindowRegistry.WindowEntry windowAt(int index);
        String resolveInstanceFast(WaylandWindowRegistry.WindowEntry entry);
        void onWindowIconUpdated(WaylandWindowRegistry.WindowEntry entry, boolean notifyListeners);
    }

    private static final class CachedIcon {
        final Bitmap bitmap;
        final String appKey;

        CachedIcon(Bitmap bitmap, String appKey) {
            this.bitmap = bitmap;
            this.appKey = appKey != null ? appKey : "";
        }
    }

    private final Host host;
    private final LruCache<String, CachedIcon> iconCache = new LruCache<>(ICON_CACHE_MAX_ENTRIES);

    WindowIconResolver(Host host) {
        this.host = host;
    }

    void clearCache() {
        iconCache.evictAll();
    }

    static String normalizeAppId(String appId) {
        if (appId == null) return "";
        String s = appId.trim().toLowerCase(Locale.US);
        if (s.length() > 8 && s.endsWith(".desktop")) {
            s = s.substring(0, s.length() - 8).trim();
        }
        return s;
    }

    /** Must be called on the main thread. */
    void resolve(WaylandWindowRegistry.WindowEntry e) {
        if (e == null || (e.icon != null && e.iconReal)) return;

        /* Tier 0: verify existing PendingLaunch bitmap against RAM MEM_ICONS (distinguishing cold monograms). */
        String effInst = WaylandWindowRegistry.effectiveInstanceId(e);
        String effKey = WaylandWindowRegistry.effectiveAppKey(e);
        if (e.icon != null && !e.iconReal && !effInst.isEmpty() && !effKey.isEmpty()) {
            if (AppCatalog.isMemCachedIcon(effInst, effKey, e.icon)) {
                e.iconReal = true;
                putCache(effInst, effKey, e.appId, e.icon, effKey);
                return;
            }
        }

        /* Tier 1: parent chain walk (<= 8 hops, cycle-guarded) preferring p.iconReal. */
        if (resolveFromParentChain(e)) return;

        /* Tier 2: live sibling scan (same instance if both non-empty). */
        if (resolveFromSiblings(e)) return;

        /* Tier 3: RAM SCAN_CACHE + MEM_ICONS / bounded LRU fast-path; else deduped async worker lookup. */
        effInst = WaylandWindowRegistry.effectiveInstanceId(e);
        if (effInst.isEmpty()) effInst = host.resolveInstanceFast(e);
        if (effInst.isEmpty()) return;

        effKey = WaylandWindowRegistry.effectiveAppKey(e);
        if (effKey.isEmpty() && e.appId.isEmpty()) return;

        String lookupKey = makeLookupKey(effInst, effKey, e.appId);
        if (resolveFromRamCatalogOrLru(e, effInst, effKey, lookupKey)) return;

        Context appCtx = WaylandServer.appContext();
        if (appCtx == null) return;
        if (lookupKey.equals(e.iconLookupKey)) return;
        e.iconLookupKey = lookupKey;

        final int wid = e.winId;
        final String reqInst = effInst;
        final String reqKey = effKey;
        final String reqAppId = e.appId;
        AppCatalog.resolveRealIconAsync(appCtx, reqInst, reqKey, reqAppId, bmp -> {
            if (bmp == null || bmp.isRecycled()) return;
            AppCatalog.LinuxApp matched = AppCatalog.findCachedAppByWindow(reqInst, reqKey, reqAppId);
            String matchedKey = (matched != null && matched.key != null) ? matched.key : reqKey;
            iconCache.put(lookupKey, new CachedIcon(bmp, matchedKey));

            WaylandWindowRegistry.WindowEntry latest = host.getWindow(wid);
            if (latest != e || latest.iconReal) return;
            latest.icon = bmp;
            latest.iconReal = true;
            if (latest.appKey.isEmpty() && latest.resolvedAppKey.isEmpty() && !matchedKey.isEmpty()) {
                latest.resolvedAppKey = matchedKey;
            }
            propagateIconToRelatives(latest);
            host.onWindowIconUpdated(latest, true);
        });
    }

    private boolean resolveFromParentChain(WaylandWindowRegistry.WindowEntry e) {
        WaylandWindowRegistry.WindowEntry bestParent = null;
        int curParent = e.parentWinId;
        int[] visited = new int[MAX_PARENT_HOPS];
        int visCount = 0;
        for (int hop = 0; hop < MAX_PARENT_HOPS && curParent > 0; hop++) {
            if (curParent == e.winId) break;
            boolean seen = false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == curParent) { seen = true; break; }
            }
            if (seen) break;
            visited[visCount++] = curParent;
            WaylandWindowRegistry.WindowEntry p = host.getWindow(curParent);
            if (p == null || p == e) break;
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
                String pk = WaylandWindowRegistry.effectiveAppKey(p);
                if (!pk.isEmpty()) e.resolvedAppKey = pk;
            }
            if (p.icon != null) {
                if (p.iconReal) {
                    bestParent = p;
                    break;
                }
                if (bestParent == null) bestParent = p;
            }
            curParent = p.parentWinId;
        }
        if (bestParent == null) return false;
        if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
            String pk = WaylandWindowRegistry.effectiveAppKey(bestParent);
            if (!pk.isEmpty()) e.resolvedAppKey = pk;
        }
        if (bestParent.iconReal) {
            e.icon = bestParent.icon;
            e.iconReal = true;
            host.onWindowIconUpdated(e, false);
            return true;
        }
        if (e.icon == null) {
            e.icon = bestParent.icon;
            host.onWindowIconUpdated(e, false);
        }
        return false;
    }

    private boolean resolveFromSiblings(WaylandWindowRegistry.WindowEntry e) {
        WaylandWindowRegistry.WindowEntry bestSibling = null;
        int bestRank = 0;
        int count = host.windowCount();
        for (int i = 0; i < count; i++) {
            WaylandWindowRegistry.WindowEntry other = host.windowAt(i);
            if (other == null || other == e || other.icon == null) continue;
            int rank = siblingIconMatchRank(e, other);
            if (rank <= 0) continue;
            boolean better = bestSibling == null
                || (other.iconReal != bestSibling.iconReal ? other.iconReal
                    : (rank != bestRank ? rank > bestRank
                        : (other.lastActiveSeq != bestSibling.lastActiveSeq
                            ? other.lastActiveSeq > bestSibling.lastActiveSeq
                            : other.winId > bestSibling.winId)));
            if (better) {
                bestSibling = other;
                bestRank = rank;
            }
        }
        if (bestSibling == null) return false;
        if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
            String ok = WaylandWindowRegistry.effectiveAppKey(bestSibling);
            if (!ok.isEmpty()) e.resolvedAppKey = ok;
        }
        if (bestSibling.iconReal) {
            e.icon = bestSibling.icon;
            e.iconReal = true;
            host.onWindowIconUpdated(e, false);
            return true;
        }
        if (e.icon == null) {
            e.icon = bestSibling.icon;
            host.onWindowIconUpdated(e, false);
        }
        return false;
    }

    private boolean resolveFromRamCatalogOrLru(WaylandWindowRegistry.WindowEntry e,
                                               String effInst, String effKey, String lookupKey) {
        AppCatalog.LinuxApp cachedApp = AppCatalog.findCachedAppByWindow(effInst, effKey, e.appId);
        if (cachedApp != null) {
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()
                    && cachedApp.key != null && !cachedApp.key.isEmpty()) {
                e.resolvedAppKey = cachedApp.key;
                effKey = cachedApp.key;
            }
            if (cachedApp.iconName != null && !cachedApp.iconName.isEmpty()) {
                Bitmap mem = AppCatalog.getMemCachedIcon(effInst, cachedApp.iconName);
                if (mem != null) {
                    iconCache.put(lookupKey, new CachedIcon(mem, effKey));
                    e.icon = mem;
                    e.iconReal = true;
                    propagateIconToRelatives(e);
                    host.onWindowIconUpdated(e, false);
                    return true;
                }
            }
        }

        CachedIcon lru = iconCache.get(lookupKey);
        if (lru != null && lru.bitmap != null && !lru.bitmap.isRecycled()) {
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty() && !lru.appKey.isEmpty()) {
                e.resolvedAppKey = lru.appKey;
            }
            e.icon = lru.bitmap;
            e.iconReal = true;
            propagateIconToRelatives(e);
            host.onWindowIconUpdated(e, false);
            return true;
        }
        return false;
    }

    private void propagateIconToRelatives(WaylandWindowRegistry.WindowEntry src) {
        if (src == null || src.icon == null || !src.iconReal) return;
        String srcKey = WaylandWindowRegistry.effectiveAppKey(src);
        String srcAid = normalizeAppId(src.appId);
        int count = host.windowCount();
        for (int i = 0; i < count; i++) {
            WaylandWindowRegistry.WindowEntry other = host.windowAt(i);
            if (other == null || other == src || other.iconReal) continue;
            boolean match = siblingIconMatchRank(other, src) > 0;
            if (!match && isDescendantOf(other, src.winId)) {
                String oAid = normalizeAppId(other.appId);
                boolean conflict = !srcAid.isEmpty() && !oAid.isEmpty() && !srcAid.equals(oAid);
                if (!conflict) match = true;
            }
            if (!match) continue;
            other.icon = src.icon;
            other.iconReal = true;
            if (other.appKey.isEmpty() && other.resolvedAppKey.isEmpty() && !srcKey.isEmpty()) {
                other.resolvedAppKey = srcKey;
            }
            host.onWindowIconUpdated(other, true);
        }
    }

    private boolean isDescendantOf(WaylandWindowRegistry.WindowEntry node, int ancWinId) {
        if (node == null || ancWinId <= 0 || node.winId == ancWinId) return false;
        int cur = node.parentWinId;
        int[] visited = new int[MAX_PARENT_HOPS];
        int visCount = 0;
        for (int hop = 0; hop < MAX_PARENT_HOPS && cur > 0; hop++) {
            if (cur == ancWinId) return true;
            if (cur == node.winId) return false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == cur) return false;
            }
            visited[visCount++] = cur;
            WaylandWindowRegistry.WindowEntry p = host.getWindow(cur);
            if (p == null) return false;
            cur = p.parentWinId;
        }
        return false;
    }

    private static int siblingIconMatchRank(WaylandWindowRegistry.WindowEntry e,
                                            WaylandWindowRegistry.WindowEntry other) {
        if (e == null || other == null || other == e) return 0;
        String effInst = WaylandWindowRegistry.effectiveInstanceId(e);
        String oInst = WaylandWindowRegistry.effectiveInstanceId(other);
        if (!effInst.isEmpty() && !oInst.isEmpty() && !effInst.equals(oInst)) return 0;

        String effKey = WaylandWindowRegistry.effectiveAppKey(e);
        String oKey = WaylandWindowRegistry.effectiveAppKey(other);
        if (!effKey.isEmpty() && effKey.equalsIgnoreCase(oKey)) return 3;

        String normAid = normalizeAppId(e.appId);
        String oAid = normalizeAppId(other.appId);
        if (!normAid.isEmpty() && normAid.equals(oAid)) return 2;

        if (e.clientPid > 0 && other.clientPid == e.clientPid && !e.isX11 && !other.isX11) {
            boolean conflict = !normAid.isEmpty() && !oAid.isEmpty() && !normAid.equals(oAid);
            if (!conflict) return 1;
        }
        return 0;
    }

    private static String makeLookupKey(String effInst, String effKey, String appId) {
        return effInst + "|" + effKey + "|" + normalizeAppId(appId);
    }

    private void putCache(String effInst, String effKey, String appId, Bitmap bmp, String resolvedKey) {
        if (bmp == null || bmp.isRecycled() || effInst.isEmpty()) return;
        iconCache.put(makeLookupKey(effInst, effKey, appId), new CachedIcon(bmp, resolvedKey));
    }
}
