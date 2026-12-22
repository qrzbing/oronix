package today.honkai.oronix;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Instance {
    static final class AppOverride {
        String extraArgs = "";
        String extraEnv = "";
        Boolean compatGlycin;   /* null = inherit instance */
        Boolean compatSandbox;  /* null = inherit instance */
        int scale120;           /* 0 = inherit instance/system */
        String orientation = ""; /* "" | landscape | portrait */
        String imeMode = "";     /* "" = inherit global | resize | overlay */
        boolean disableAutoIme;
        String backMode = "";    /* "" = inherit global | esc | nav_back | background | double_close | ignore */
        String windowSize = "";  /* "" = fullscreen | WxH | WxH@fit | client | client@fit */
        String recipe = "";      /* "" = auto | none | electron | firefox | zed | x11 */
        boolean hidden;

        boolean isEmpty() {
            return (extraArgs == null || extraArgs.trim().isEmpty())
                && (extraEnv == null || extraEnv.trim().isEmpty())
                && compatGlycin == null && compatSandbox == null
                && scale120 <= 0 && (orientation == null || orientation.isEmpty())
                && (imeMode == null || imeMode.isEmpty())
                && !disableAutoIme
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
            if (scale120 > 0) o.put("scale120", DesktopLogic.clampScale120(scale120));
            if (orientation != null && !orientation.isEmpty()) o.put("orientation", orientation);
            if (imeMode != null && !imeMode.isEmpty()) o.put("imeMode", imeMode);
            if (disableAutoIme) o.put("disableAutoIme", true);
            if (backMode != null && !backMode.isEmpty()) o.put("backMode", backMode);
            String ws = DesktopLogic.normalizeWindowSize(windowSize);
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
            ov.scale120 = DesktopLogic.clampScale120(o.optInt("scale120", 0));
            ov.orientation = DesktopLogic.normalizeOrientation(o.optString("orientation", ""));
            ov.imeMode = DesktopLogic.normalizeImeModeOverride(o.optString("imeMode", ""));
            ov.disableAutoIme = o.optBoolean("disableAutoIme", false);
            ov.backMode = DesktopLogic.normalizeBackModeOverride(o.optString("backMode", ""));
            ov.windowSize = DesktopLogic.normalizeWindowSize(o.optString("windowSize", ""));
            ov.recipe = DesktopLogic.normalizeRecipeOverride(o.optString("recipe", ""));
            ov.hidden = o.optBoolean("hidden", false);
            return ov;
        }
    }

    static final class CustomApp {
        String key;
        String name;
        String exec;
        boolean terminal;
        String workDir = "";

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

    String id;
    String name;
    String distroId = Distro.ID_NIX;
    String imageId = Distro.ID_NIX;
    String rootfsPath;  /* absolute path inside app files dir */
    String shell = "/bin/bash";

    /* Nullable overrides: null = inherit global default */
    String binds;
    String proxy;
    String lang;
    String vkIcd;
    String mirrorId;    /* null = inherit global; "manual" = do not overwrite /etc/nix/nix.conf */
    Boolean zink;
    Boolean compatGlycin;
    Boolean compatSandbox;
    int scale120;       /* 0 = inherit system density */
    boolean fakeRoot = true;
    String username = ""; /* empty = root; kept empty on legacy JSON load so /root stays intact */

    long cachedSizeBytes = -1L;
    int cachedAppCount = -1;

    final Map<String, AppOverride> appOverrides = new LinkedHashMap<>();
    final List<CustomApp> customApps = new ArrayList<>();
    final List<String> sshKeyIds = new ArrayList<>();

    File rootfsDir() {
        return new File(rootfsPath);
    }

    String distroLabel() {
        return "Nix";
    }

    String[] effectiveBinds(Context ctx) {
        String raw = binds != null ? binds : Distro.getBindsRaw(ctx);
        return Distro.parseBinds(raw);
    }

    String effectiveProxy(Context ctx) {
        return (proxy != null ? proxy : Distro.getProxy(ctx)).trim();
    }

    /** Returns the configured LANG override, or "" when left at distro/default (C.UTF-8). */
    String effectiveLang(Context ctx) {
        String raw = (lang != null && !lang.isEmpty()) ? lang : Distro.getLang(ctx);
        return DesktopLogic.sanitizeLang(raw);
    }

    String effectiveVkIcd(Context ctx) {
        String custom = (vkIcd != null ? vkIcd : Distro.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return custom;
        File rf = rootfsDir();
        if (!rf.isDirectory()) return "";
        if (Distro.hasBuiltInGuestTurnip(ctx, rf)) return Distro.DEFAULT_VK_ICD;
        Distro.sharedNixDir(ctx);
        File fb = AppCatalog.resolveGuestPath(rf, Distro.FALLBACK_VK_ICD);
        if (fb != null && fb.isFile()) return Distro.FALLBACK_VK_ICD;
        return "";
    }

    boolean effectiveZink(Context ctx) {
        return zink != null ? zink : Distro.isZinkEnabled(ctx);
    }

    boolean effectiveCompatGlycin(Context ctx) {
        return compatGlycin != null ? compatGlycin : Distro.isCompatGlycin(ctx);
    }

    boolean effectiveCompatSandbox(Context ctx) {
        return compatSandbox != null ? compatSandbox : Distro.isCompatSandbox(ctx);
    }

    boolean effectiveAppGlycin(Context ctx, String appKey) {
        AppOverride ov = appOverrides.get(appKey);
        return (ov != null && ov.compatGlycin != null) ? ov.compatGlycin : effectiveCompatGlycin(ctx);
    }

    boolean effectiveAppSandbox(Context ctx, String appKey) {
        AppOverride ov = appOverrides.get(appKey);
        return (ov != null && ov.compatSandbox != null) ? ov.compatSandbox : effectiveCompatSandbox(ctx);
    }

    int effectiveAppScale120(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return (ov != null && ov.scale120 > 0) ? ov.scale120 : scale120;
    }

    int explicitAppScale120(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? DesktopLogic.clampScale120(ov.scale120) : 0;
    }

    String effectiveAppWindowSize(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? DesktopLogic.normalizeWindowSize(ov.windowSize) : "";
    }

    String effectiveAppOrientation(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return (ov != null && ov.orientation != null) ? ov.orientation : "";
    }

    String effectiveAppImeModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? DesktopLogic.normalizeImeModeOverride(ov.imeMode) : "";
    }

    boolean isAppAutoImeDisabled(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null && ov.disableAutoIme;
    }

    String effectiveAppBackModeOverride(String appKey) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return ov != null ? DesktopLogic.normalizeBackModeOverride(ov.backMode) : "";
    }

    int effectiveAppRecipe(String appKey, int detectedRecipe) {
        AppOverride ov = appKey != null ? appOverrides.get(appKey) : null;
        return DesktopLogic.resolveRecipe(detectedRecipe, ov != null ? ov.recipe : "");
    }

    String effectiveUsername() {
        return fakeRoot ? "" : DesktopLogic.sanitizeUsername(username);
    }

    String effectiveHome() {
        String u = effectiveUsername();
        return u.isEmpty() ? "/root" : ("/home/" + u);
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
        if (scale120 > 0) o.put("scale120", DesktopLogic.clampScale120(scale120));
        o.put("fakeRoot", fakeRoot);
        if (username != null && !username.isEmpty()) o.put("username", username);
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
        if (!sshKeyIds.isEmpty()) {
            JSONArray sk = new JSONArray();
            for (String kid : sshKeyIds) {
                if (kid != null && !kid.isEmpty()) sk.put(kid);
            }
            if (sk.length() > 0) o.put("sshKeyIds", sk);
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
            String lg = DesktopLogic.sanitizeLang(o.optString("lang", ""));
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
        inst.scale120 = DesktopLogic.clampScale120(o.optInt("scale120", 0));
        inst.fakeRoot = o.optBoolean("fakeRoot", true);
        if (o.has("username") && !o.isNull("username")) {
            inst.username = DesktopLogic.sanitizeUsername(o.optString("username", ""));
        }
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
        JSONArray sk = o.optJSONArray("sshKeyIds");
        if (sk != null) {
            for (int i = 0; i < sk.length(); i++) {
                String kid = sk.optString(i, "").trim();
                if (!kid.isEmpty() && !inst.sshKeyIds.contains(kid)) inst.sshKeyIds.add(kid);
            }
        }
        return inst;
    }
}
