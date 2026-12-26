package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipRepo;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.input.ImePolicyLogic;

public final class Instance {
    public static final class AppOverride {
        public String extraArgs = "";
        public String extraEnv = "";
        public Boolean compatGlycin;   /* null = inherit instance */
        public Boolean compatSandbox;  /* null = inherit instance */
        public int scale120;           /* 0 = inherit instance/system */
        public String orientation = ""; /* "" | landscape | portrait */
        public String imeMode = "";     /* "" = inherit global | resize | overlay */
        public boolean disableAutoIme;  /* legacy flag; upgraded into imeAutoPopup ("tap") */
        public String imeAutoPopup = ""; /* "" = inherit global | focus | tap | manual (legacy on/off accepted) */
        public String hwKbdMode = "";    /* "" = inherit global/display | android_ime | direct */
        public String hwKbdAutoShow = "";   /* "" = inherit global | on | off */
        public String floatingBtnMode = ""; /* "" = inherit global | auto | always | never */
        public String imeDismissPolicy = "";   /* "" = inherit global | latch | auto_reset */
        public String backMode = "";    /* "" = inherit global | esc | nav_back | background | double_close | ignore */
        public String windowSize = "";  /* "" = fullscreen | WxH | WxH@fit | client | client@fit */
        public String recipe = "";      /* "" = auto | none | electron | firefox | zed | x11 */
        public boolean hidden;

        public boolean isEmpty() {
            return (extraArgs == null || extraArgs.trim().isEmpty())
                && (extraEnv == null || extraEnv.trim().isEmpty())
                && compatGlycin == null && compatSandbox == null
                && scale120 <= 0 && (orientation == null || orientation.isEmpty())
                && (imeMode == null || imeMode.isEmpty())
                && !disableAutoIme
                && (imeAutoPopup == null || imeAutoPopup.isEmpty())
                && (hwKbdMode == null || hwKbdMode.isEmpty())
                && (hwKbdAutoShow == null || hwKbdAutoShow.isEmpty())
                && (floatingBtnMode == null || floatingBtnMode.isEmpty())
                && (imeDismissPolicy == null || imeDismissPolicy.isEmpty())
                && (backMode == null || backMode.isEmpty())
                && (windowSize == null || windowSize.isEmpty())
                && (recipe == null || recipe.isEmpty())
                && !hidden;
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            if (extraArgs != null && !extraArgs.isEmpty()) o.put("extraArgs", extraArgs);
            if (extraEnv != null && !extraEnv.isEmpty()) o.put("extraEnv", extraEnv);
            if (compatGlycin != null) o.put("compatGlycin", compatGlycin.booleanValue());
            if (compatSandbox != null) o.put("compatSandbox", compatSandbox.booleanValue());
            if (scale120 > 0) o.put("scale120", ViewportLayoutLogic.clampScale120(scale120));
            if (orientation != null && !orientation.isEmpty()) o.put("orientation", orientation);
            if (imeMode != null && !imeMode.isEmpty()) o.put("imeMode", imeMode);
            if (disableAutoIme) o.put("disableAutoIme", true);
            if (imeAutoPopup != null && !imeAutoPopup.isEmpty()) o.put("imeAutoPopup", imeAutoPopup);
            if (hwKbdMode != null && !hwKbdMode.isEmpty()) o.put("hwKbdMode", hwKbdMode);
            if (hwKbdAutoShow != null && !hwKbdAutoShow.isEmpty()) o.put("hwKbdAutoShow", hwKbdAutoShow);
            if (floatingBtnMode != null && !floatingBtnMode.isEmpty()) o.put("floatingBtnMode", floatingBtnMode);
            if (imeDismissPolicy != null && !imeDismissPolicy.isEmpty()) o.put("imeDismissPolicy", imeDismissPolicy);
            if (backMode != null && !backMode.isEmpty()) o.put("backMode", backMode);
            String ws = ViewportLayoutLogic.normalizeWindowSize(windowSize);
            if (!ws.isEmpty()) o.put("windowSize", ws);
            if (recipe != null && !recipe.isEmpty()) o.put("recipe", recipe);
            if (hidden) o.put("hidden", true);
            return o;
        }

        static AppOverride fromJson(JSONObject o) {
            AppOverride ov = new AppOverride();
            ov.extraArgs = o.optString("extraArgs", "");
            ov.extraEnv = o.optString("extraEnv", "");
            if (o.has("compatGlycin") && !o.isNull("compatGlycin")) ov.compatGlycin = o.optBoolean("compatGlycin");
            if (o.has("compatSandbox") && !o.isNull("compatSandbox")) ov.compatSandbox = o.optBoolean("compatSandbox");
            ov.scale120 = ViewportLayoutLogic.clampScale120(o.optInt("scale120", 0));
            ov.orientation = ViewportLayoutLogic.normalizeOrientation(o.optString("orientation", ""));
            ov.imeMode = ImePolicyLogic.normalizeImeModeOverride(o.optString("imeMode", ""));
            ov.disableAutoIme = o.optBoolean("disableAutoIme", false);
            ov.imeAutoPopup = ImePolicyLogic.normalizeAutoShowOverride(o.optString("imeAutoPopup", ""));
            if (ov.imeAutoPopup.isEmpty() && ov.disableAutoIme) {
                ov.imeAutoPopup = ImePolicyLogic.AUTO_SHOW_TAP;
            }
            ov.hwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(o.optString("hwKbdMode", ""));
            String legacyWin = o.optString("hwKbdImeWindowMode", "");
            ov.hwKbdAutoShow = ImePolicyLogic.migrateLegacyAppHwKbdAutoShow(
                o.optString("hwKbdAutoShow", ""), legacyWin);
            ov.floatingBtnMode = ImePolicyLogic.migrateLegacyAppFloatingBtnMode(
                o.optString("floatingBtnMode", ""), legacyWin);
            ov.imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicyOverride(o.optString("imeDismissPolicy", ""));
            ov.backMode = ViewportLayoutLogic.normalizeBackModeOverride(o.optString("backMode", ""));
            ov.windowSize = ViewportLayoutLogic.normalizeWindowSize(o.optString("windowSize", ""));
            ov.recipe = DesktopEntryLogic.normalizeRecipeOverride(o.optString("recipe", ""));
            ov.hidden = o.optBoolean("hidden", false);
            return ov;
        }
    }

    public static final class CustomApp {
        public String key;
        public String name;
        public String exec;
        public boolean terminal;
        public String workDir = "";

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("key", key);
            o.put("name", name);
            o.put("exec", exec);
            if (terminal) o.put("terminal", true);
            if (workDir != null && !workDir.isEmpty()) o.put("workDir", workDir);
            return o;
        }

        static CustomApp fromJson(JSONObject o) {
            CustomApp c = new CustomApp();
            c.key = o.optString("key", "");
            c.name = o.optString("name", "");
            c.exec = o.optString("exec", "");
            c.terminal = o.optBoolean("terminal", false);
            c.workDir = o.optString("workDir", "");
            return c;
        }
    }

    public String id;
    public String name;
    String distroId = InstanceProvisioner.ID_NIX;
    String imageId = InstanceProvisioner.ID_NIX;
    public String rootfsPath;  /* absolute path inside app files dir */
    public String shell = "/bin/bash";

    /* Nullable overrides: null = inherit global default */
    public String binds;
    public String proxy;
    public String lang;
    public String vkIcd;
    public String mirrorId;    /* null = inherit global; "manual" = do not overwrite /etc/nix/nix.conf */
    public Boolean zink;
    public Boolean compatGlycin;
    public Boolean compatSandbox;
    public int scale120;       /* 0 = inherit system density */
    public boolean fakeRoot = true;
    public String username = ""; /* empty = root; kept empty on legacy JSON load so /root stays intact */
    public boolean sharedSsh;
    public String baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
    public String guestGpuMode = ""; /* "" = legacy/unspecified; "default" | "pinned" | "mesa" */
    public String guestGpuPackId = ""; /* pinned /run/oronix/gpu/packs/<id> (empty when unset/legacy) */
    public String extraEnv = "";

    public volatile long cachedSizeBytes = -1L;
    public int cachedAppCount = -1;

    public final Map<String, AppOverride> appOverrides = new LinkedHashMap<>();
    public final List<CustomApp> customApps = new ArrayList<>();

    public File rootfsDir() {
        return new File(rootfsPath);
    }

    public String distroLabel() {
        return "Nix";
    }

    public String[] effectiveBinds(Context ctx) {
        String raw = binds != null ? binds : PrefsStore.getBindsRaw(ctx);
        return PrefsStore.parseBinds(raw);
    }

    public String effectiveProxy(Context ctx) {
        return (proxy != null ? proxy : PrefsStore.getProxy(ctx)).trim();
    }

    /** Returns the configured LANG override, or "" when left at distro/default (C.UTF-8). */
    String effectiveLang(Context ctx) {
        String raw = (lang != null && !lang.isEmpty()) ? lang : PrefsStore.getLang(ctx);
        return GuestConfigLogic.sanitizeLang(raw);
    }

    static final class EffectiveVkIcd {
        final String path;
        final boolean custom;
        final Map<String, String> guestEnv;

        EffectiveVkIcd(String path, boolean custom) {
            this(path, custom, Collections.emptyMap());
        }

        EffectiveVkIcd(String path, boolean custom, Map<String, String> guestEnv) {
            this.path = path != null ? path : "";
            this.custom = custom;
            this.guestEnv = GpuCatalogLogic.filterSafeGpuEnv(guestEnv);
        }
    }

    EffectiveVkIcd resolveEffectiveVkIcd(Context ctx) {
        String custom = (vkIcd != null ? vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return new EffectiveVkIcd(custom, true, Collections.emptyMap());
        File rf = rootfsDir();
        if (!rf.isDirectory()) return new EffectiveVkIcd("", false, Collections.emptyMap());
        String mode = effectiveGuestGpuMode(ctx);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            return new EffectiveVkIcd(GuestConfigLogic.LVP_VK_ICD, false, Collections.emptyMap());
        }
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
            String pid = guestGpuPackId != null ? guestGpuPackId.trim() : "";
            if (GpuCatalogLogic.isValidPackId(pid)) {
                GuestGpuStore.InstalledPack pack = GuestGpuStore.readPack(ctx, pid);
                if (pack != null) {
                    if (GuestGpuStore.checkInstanceWsiLibs(ctx, this).ready) {
                        return new EffectiveVkIcd(
                            GpuCatalogLogic.guestPackIcdPath(pack.packId),
                            false,
                            resolvePackGuestEnv(ctx, pack));
                    }
                    /* WSI sentinel libs missing: do not activate broken /run/oronix/gpu ICD. */
                    return resolveLegacyManagedVkIcd(ctx, rf);
                }
            }
            return resolveLegacyManagedVkIcd(ctx, rf);
        }
        /* GUEST_GPU_MODE_DEFAULT */
        GuestGpuStore.InstalledPack curPack = GuestGpuStore.readCurrentPack(ctx);
        if (curPack != null) {
            if (GuestGpuStore.checkInstanceWsiLibs(ctx, this).ready) {
                return new EffectiveVkIcd(
                    GpuCatalogLogic.GUEST_GPU_CURRENT_ICD,
                    false,
                    resolvePackGuestEnv(ctx, curPack));
            }
            /* WSI sentinel libs missing: fall back cleanly to legacy Nix ICD if present, else "". */
            return resolveLegacyManagedVkIcd(ctx, rf);
        }
        return resolveLegacyManagedVkIcd(ctx, rf);
    }

    private static EffectiveVkIcd resolveLegacyManagedVkIcd(Context ctx, File rf) {
        TurnipLogic.ResolvedGuestIcd builtIn = TurnipStore.resolveBuiltInGuestIcd(ctx, rf);
        if (builtIn != null && !builtIn.guestPath.isEmpty()) {
            return new EffectiveVkIcd(builtIn.guestPath, false, Collections.emptyMap());
        }
        SharedNixStore.sharedNixDir(ctx);
        File fb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_VK_ICD);
        if (fb != null && fb.isFile()) return new EffectiveVkIcd(InstanceProvisioner.FALLBACK_VK_ICD, false, Collections.emptyMap());
        File panFb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_PANVK_ICD);
        if (panFb != null && panFb.isFile()) return new EffectiveVkIcd(InstanceProvisioner.FALLBACK_PANVK_ICD, false, Collections.emptyMap());
        return new EffectiveVkIcd("", false, Collections.emptyMap());
    }

    private static Map<String, String> resolvePackGuestEnv(Context ctx, GuestGpuStore.InstalledPack pack) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (pack != null && pack.guestEnv != null) {
            merged.putAll(pack.guestEnv);
        }
        GpuCatalogLogic.CatalogV2 cat = ctx != null ? TurnipRepo.readCachedCatalogV2(ctx) : null;
        if (cat != null && pack != null) {
            if (!pack.channel.isEmpty()) {
                GpuCatalogLogic.DeviceMatchResult match =
                    GpuDeviceProbe.probeMatch(ctx, GpuDeviceProbe.cachedGpuRenderer());
                List<String> extraQuirks = (match != null && match.supported && pack.channel.equals(match.channelId))
                    ? match.quirkIds : Collections.emptyList();
                merged.putAll(GpuCatalogLogic.resolveEffectiveGuestEnv(cat, pack.channel, extraQuirks));
            } else if (!pack.family.isEmpty()) {
                GpuCatalogLogic.GpuFamily fam = cat.family(pack.family);
                if (fam != null) merged.putAll(fam.defaultGuestEnv);
            }
        }
        return GpuCatalogLogic.filterSafeGpuEnv(merged);
    }

    String effectiveVkIcd(Context ctx) {
        return resolveEffectiveVkIcd(ctx).path;
    }

    public boolean effectiveZink(Context ctx) {
        return zink != null ? zink : PrefsStore.isZinkEnabled(ctx);
    }

    public boolean effectiveCompatGlycin(Context ctx) {
        return compatGlycin != null ? compatGlycin : PrefsStore.isCompatGlycin(ctx);
    }

    public boolean effectiveCompatSandbox(Context ctx) {
        return compatSandbox != null ? compatSandbox : PrefsStore.isCompatSandbox(ctx);
    }

    boolean effectiveAppGlycin(Context ctx, String appKey) {
        AppOverride ov = appOverrides.get(appKey);
        return (ov != null && ov.compatGlycin != null) ? ov.compatGlycin : effectiveCompatGlycin(ctx);
    }

    boolean effectiveAppSandbox(Context ctx, String appKey) {
        AppOverride ov = appOverrides.get(appKey);
        return (ov != null && ov.compatSandbox != null) ? ov.compatSandbox : effectiveCompatSandbox(ctx);
    }

    public int effectiveAppScale120(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return (ov != null && ov.scale120 > 0) ? ov.scale120 : scale120;
    }

    public int explicitAppScale120(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ViewportLayoutLogic.clampScale120(ov.scale120) : 0;
    }

    public String effectiveAppWindowSize(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ViewportLayoutLogic.normalizeWindowSize(ov.windowSize) : "";
    }

    public String effectiveAppOrientation(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return (ov != null && ov.orientation != null) ? ov.orientation : "";
    }

    public String effectiveAppImeModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ImePolicyLogic.normalizeImeModeOverride(ov.imeMode) : "";
    }

    public boolean isAppAutoImeDisabled(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        if (ov == null) return false;
        String norm = ImePolicyLogic.normalizeAutoShowOverride(ov.imeAutoPopup);
        return norm.isEmpty() ? ov.disableAutoIme : !ImePolicyLogic.AUTO_SHOW_FOCUS.equals(norm);
    }

    public String effectiveAppImeAutoPopupOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        if (ov == null) return "";
        String norm = ImePolicyLogic.normalizeAutoShowOverride(ov.imeAutoPopup);
        return !norm.isEmpty() ? norm : (ov.disableAutoIme ? ImePolicyLogic.AUTO_SHOW_TAP : "");
    }

    public String effectiveAppHwKbdModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ImePolicyLogic.normalizeHwKbdModeOverride(ov.hwKbdMode) : "";
    }

    public String effectiveAppHwKbdAutoShowOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ImePolicyLogic.normalizeAutoPopupOverride(ov.hwKbdAutoShow) : "";
    }

    public String effectiveAppFloatingBtnModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ImePolicyLogic.normalizeFloatingBtnModeOverride(ov.floatingBtnMode) : "";
    }

    public String effectiveAppImeDismissPolicyOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ImePolicyLogic.normalizeDismissPolicyOverride(ov.imeDismissPolicy) : "";
    }

    public String effectiveAppBackModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? ViewportLayoutLogic.normalizeBackModeOverride(ov.backMode) : "";
    }

    public int effectiveAppRecipe(String appKey, int detectedRecipe) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return DesktopEntryLogic.resolveRecipe(detectedRecipe, ov != null ? ov.recipe : "");
    }

    public String effectiveUsername() {
        return fakeRoot ? "" : GuestConfigLogic.sanitizeUsername(username);
    }

    public String effectiveHome() {
        String u = effectiveUsername();
        return u.isEmpty() ? "/root" : ("/home/" + u);
    }

    public String effectiveBaseProfile() {
        return GuestConfigLogic.normalizeBaseProfile(baseProfile);
    }

    public String effectiveGuestGpuMode(Context ctx) {
        String explicit = GuestConfigLogic.normalizeExplicitGuestGpuMode(guestGpuMode);
        if (!explicit.isEmpty()) return explicit;
        boolean hasPinnedPack = guestGpuPackId != null && GpuCatalogLogic.isValidPackId(guestGpuPackId.trim());
        return GuestConfigLogic.resolveLegacyGuestGpuMode(
            guestGpuMode, effectiveBaseProfile(), hasPinnedPack || TurnipStore.hasPerInstanceGuestDriver(ctx, this));
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("distroId", distroId);
        o.put("imageId", imageId != null ? imageId : distroId);
        o.put("rootfsPath", rootfsPath);
        o.put("shell", shell);
        if (binds != null) o.put("binds", binds);
        if (proxy != null) o.put("proxy", proxy);
        if (lang != null && !lang.isEmpty()) o.put("lang", lang);
        if (vkIcd != null) o.put("vkIcd", vkIcd);
        if (mirrorId != null && !mirrorId.isEmpty()) o.put("mirrorId", mirrorId);
        if (zink != null) o.put("zink", zink.booleanValue());
        if (compatGlycin != null) o.put("compatGlycin", compatGlycin.booleanValue());
        if (compatSandbox != null) o.put("compatSandbox", compatSandbox.booleanValue());
        if (scale120 > 0) o.put("scale120", ViewportLayoutLogic.clampScale120(scale120));
        o.put("fakeRoot", fakeRoot);
        if (username != null && !username.isEmpty()) o.put("username", username);
        if (sharedSsh) o.put("sharedSsh", true);
        o.put("baseProfile", effectiveBaseProfile());
        String normGpuMode = GuestConfigLogic.normalizeExplicitGuestGpuMode(guestGpuMode);
        if (!normGpuMode.isEmpty()) o.put("guestGpuMode", normGpuMode);
        if (guestGpuPackId != null) {
            String pid = guestGpuPackId.trim();
            if (GpuCatalogLogic.isValidPackId(pid)) o.put("guestGpuPackId", pid);
        }
        if (extraEnv != null && !extraEnv.isEmpty()) o.put("extraEnv", extraEnv);
        if (cachedSizeBytes >= 0) o.put("cachedSizeBytes", cachedSizeBytes);
        if (cachedAppCount >= 0) o.put("cachedAppCount", cachedAppCount);

        if (!appOverrides.isEmpty()) {
            JSONObject ovs = new JSONObject();
            for (Map.Entry<String, AppOverride> e : appOverrides.entrySet()) {
                if (!e.getValue().isEmpty()) ovs.put(e.getKey(), e.getValue().toJson());
            }
            if (ovs.length() > 0) o.put("appOverrides", ovs);
        }
        if (!customApps.isEmpty()) {
            JSONArray ca = new JSONArray();
            for (CustomApp c : customApps) ca.put(c.toJson());
            o.put("customApps", ca);
        }
        return o;
    }

    static Instance fromJson(JSONObject o) {
        Instance inst = new Instance();
        inst.id = o.optString("id", "");
        inst.name = o.optString("name", inst.id);
        inst.distroId = o.optString("distroId", "custom");
        inst.imageId = o.optString("imageId", inst.distroId);
        inst.rootfsPath = o.optString("rootfsPath", "");
        inst.shell = o.optString("shell", "/bin/sh");
        if (o.has("binds") && !o.isNull("binds")) inst.binds = o.optString("binds");
        if (o.has("proxy") && !o.isNull("proxy")) inst.proxy = o.optString("proxy");
        if (o.has("lang") && !o.isNull("lang")) {
            String lg = GuestConfigLogic.sanitizeLang(o.optString("lang", ""));
            if (!lg.isEmpty()) inst.lang = lg;
        }
        if (o.has("vkIcd") && !o.isNull("vkIcd")) inst.vkIcd = o.optString("vkIcd");
        if (o.has("mirrorId") && !o.isNull("mirrorId")) {
            String mid = o.optString("mirrorId", "").trim();
            if (!mid.isEmpty()) inst.mirrorId = mid;
        }
        if (o.has("zink") && !o.isNull("zink")) inst.zink = o.optBoolean("zink");
        if (o.has("compatGlycin") && !o.isNull("compatGlycin")) inst.compatGlycin = o.optBoolean("compatGlycin");
        if (o.has("compatSandbox") && !o.isNull("compatSandbox")) inst.compatSandbox = o.optBoolean("compatSandbox");
        inst.scale120 = ViewportLayoutLogic.clampScale120(o.optInt("scale120", 0));
        inst.fakeRoot = o.optBoolean("fakeRoot", true);
        if (o.has("username") && !o.isNull("username")) {
            inst.username = GuestConfigLogic.sanitizeUsername(o.optString("username", ""));
        }
        inst.sharedSsh = o.optBoolean("sharedSsh", false);
        inst.baseProfile = GuestConfigLogic.normalizeBaseProfile(
            o.optString("baseProfile", GuestConfigLogic.BASE_PROFILE_DESKTOP));
        if (o.has("guestGpuMode") && !o.isNull("guestGpuMode")) {
            inst.guestGpuMode = GuestConfigLogic.normalizeExplicitGuestGpuMode(o.optString("guestGpuMode", ""));
        }
        if (o.has("guestGpuPackId") && !o.isNull("guestGpuPackId")) {
            String pid = o.optString("guestGpuPackId", "").trim();
            if (GpuCatalogLogic.isValidPackId(pid)) inst.guestGpuPackId = pid;
        }
        if (o.has("extraEnv") && !o.isNull("extraEnv")) inst.extraEnv = o.optString("extraEnv", "");
        inst.cachedSizeBytes = o.optLong("cachedSizeBytes", -1L);
        inst.cachedAppCount = o.optInt("cachedAppCount", -1);

        JSONObject ovs = o.optJSONObject("appOverrides");
        if (ovs != null) {
            Iterator<String> it = ovs.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject vo = ovs.optJSONObject(k);
                if (vo != null) inst.appOverrides.put(k, AppOverride.fromJson(vo));
            }
        }
        JSONArray ca = o.optJSONArray("customApps");
        if (ca != null) {
            for (int i = 0; i < ca.length(); i++) {
                JSONObject co = ca.optJSONObject(i);
                if (co != null) {
                    CustomApp c = CustomApp.fromJson(co);
                    if (!c.key.isEmpty() && !c.exec.isEmpty()) inst.customApps.add(c);
                }
            }
        }
        return inst;
    }
}
