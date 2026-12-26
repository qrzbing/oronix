package today.honkai.oronix.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.S;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.platform.AudioFocusLogic;
import today.honkai.oronix.platform.CastAtlasLogic;
import today.honkai.oronix.platform.CastProtocolLogic;
import today.honkai.oronix.platform.DiagnosticsLogic;

/**
 * Core {@link SharedPreferences} keys, getters, setters, and display summaries grouped by domain
 * (general/theme/lang, mirror/network/proxy, display/viewport/HUD, input/trackpad/tablet/gamepad,
 * and GPU/Turnip/compat). NixStore-specific preferences are isolated in {@link StorePrefs}.
 */
public final class PrefsStore {
    static final String PREFS = "oronix_prefs";
    private static final String SECRET_PREFS = "oronix_secrets";
    private static final String KEY_GITHUB_TOKEN = "github_token";

    /* --- General / Theme / Language / Storage & Reliability Hints --- */
    static final String KEY_BINDS = "binds";
    static final String KEY_LANG = "lang";
    static final String KEY_APP_LANG = "app_lang";
    static final String KEY_THEME = "theme";
    static final String KEY_TURNIP_HINT_DISMISSED = "turnip_hint_dismissed";
    static final String KEY_STORAGE_HINT_DISMISSED = "storage_hint_dismissed";
    static final String KEY_BATTERY_HINT_DISMISSED = "battery_hint_dismissed";
    static final String KEY_KEEP_CPU_AWAKE = "keep_cpu_awake";

    public static final String THEME_SYSTEM = "system";
    public static final String THEME_LIGHT = "light";
    public static final String THEME_DARK = "dark";
    public static final String DEFAULT_FONTS_BIND = "/system/fonts:/usr/share/fonts/android";

    /* --- Mirror / Network / Proxy / GitHub Mirror --- */
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_CUSTOM_MIRRORS = "custom_mirrors";
    static final String KEY_EXTRA_CACHES = "nix_extra_caches";
    static final String KEY_SYNC_MIRRORS = "sync_mirrors";
    static final String KEY_USER_AGENT = "user_agent";
    static final String KEY_GITHUB_MIRROR = "github_mirror";
    static final String KEY_GITHUB_MIRROR_MODE = "github_mirror_mode";
    static final String MIRROR_TUNA = MirrorLogic.ID_TUNA;

    /* --- Display / Viewport / HUD / External Display --- */
    static final String KEY_STATUS_BAR_MODE = "wayland_status_bar";
    static final String KEY_CUTOUT_MAX_DP = "wayland_cutout_max_dp";
    static final String KEY_IME_MODE = "wayland_ime_mode";
    /** Legacy boolean (pre three-level threshold); migrated by ImePolicyLogic.migrateLegacyAutoShow. */
    static final String KEY_IME_AUTO_POPUP = "wayland_ime_auto_popup";
    static final String KEY_IME_AUTO_SHOW = "wayland_ime_auto_show";
    static final String KEY_IME_DISMISS_POLICY = "wayland_ime_dismiss_policy";
    static final String KEY_BACK_MODE = "wayland_back_mode";
    static final String KEY_HUD_ENABLED = "wayland_hud_enabled";
    static final String KEY_HUD_POSITION = "wayland_hud_position";
    static final String KEY_DEBUG_IME_HUD = "wayland_debug_ime_hud";
    static final String KEY_DEBUG_IME_ANDROID = "wayland_debug_ime_android";
    static final String KEY_DEBUG_IME_BUFFER = "wayland_debug_ime_buffer";
    static final String KEY_DEBUG_IME_EVENTS = "wayland_debug_ime_events";
    static final String KEY_DEBUG_IME_OVERLAY = "wayland_debug_ime_overlay";
    static final String KEY_DEBUG_IME_LOGCAT = "wayland_debug_ime_logcat";
    static final String KEY_DEBUG_IME_API_SIM = "wayland_debug_ime_api_sim";

    public static final String EXT_RES_AUTO = ExternalDisplayLogic.MODE_AUTO;
    public static final String EXT_RES_NATIVE_1X = ExternalDisplayLogic.MODE_NATIVE_1X;
    public static final String EXT_RES_NATIVE_2X = ExternalDisplayLogic.MODE_NATIVE_2X;
    public static final String EXT_RES_1080P_FIT = ExternalDisplayLogic.MODE_1080P_FIT;
    public static final String EXT_RES_720P_FIT = ExternalDisplayLogic.MODE_720P_FIT;
    public static final String EXT_MODE_AUTO = ExternalDisplayLogic.EXT_MODE_AUTO;
    public static final String EXT_MODE_PRESENTATION = ExternalDisplayLogic.EXT_MODE_PRESENTATION;
    public static final String EXT_MODE_NATIVE_DESKTOP = ExternalDisplayLogic.EXT_MODE_NATIVE_DESKTOP;
    static final String KEY_EXT_DISPLAY_MODE = "ext_display_mode";
    static final String KEY_EXT_AUTO_PROJECT = "ext_display_auto_project";
    static final String KEY_EXT_RESOLUTION = "ext_display_resolution";
    static final String KEY_EXT_OLED_DIM = "ext_display_oled_dim";
    static final String KEY_EXT_MOD_BAR_RIGHT = "ext_display_mod_bar_right";
    static final String EXT_DOCK_BOTTOM = ExternalDisplayLogic.DOCK_POS_BOTTOM;
    static final String EXT_DOCK_TOP = ExternalDisplayLogic.DOCK_POS_TOP;
    static final String EXT_DOCK_LEFT = ExternalDisplayLogic.DOCK_POS_LEFT;
    static final String EXT_DOCK_RIGHT = ExternalDisplayLogic.DOCK_POS_RIGHT;
    static final String KEY_EXT_DOCK_POS = "ext_display_dock_pos";
    public static final String EXT_HW_KBD_DIRECT = ExternalDisplayLogic.HW_KBD_DIRECT;
    public static final String EXT_HW_KBD_ANDROID_IME = ExternalDisplayLogic.HW_KBD_ANDROID_IME;
    static final String KEY_EXT_HW_KBD_MODE = "ext_display_hw_kbd_mode";
    static final String KEY_LOCAL_HW_KBD_MODE = "wayland_local_hw_kbd_mode";
    static final String KEY_LOCAL_HW_KBD_IME_WINDOW = "wayland_local_hw_kbd_ime_window";
    static final String KEY_HW_KBD_AUTO_SHOW = "wayland_hw_kbd_auto_show";
    static final String KEY_IME_FLOATING_BTN_MODE = "wayland_ime_floating_btn_mode";
    static final String KEY_IME_FLOATING_BTN_TAP = "wayland_ime_floating_btn_tap";
    static final String KEY_IME_FLOATING_BTN_LONG_PRESS = "wayland_ime_floating_btn_long_press";
    static final String KEY_IME_SWITCH_TOAST = "wayland_ime_switch_toast";
    static final String KEY_IME_NAV_BYPASS_HIDDEN = "wayland_ime_nav_bypass_hidden";
    public static final String FILE_DIALOG_LINUX = ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE;
    public static final String FILE_DIALOG_ANDROID = ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF;
    static final String KEY_FILE_DIALOG_MODE = "file_dialog_mode";
    static final String KEY_EXT_FILE_DIALOG = "ext_display_file_dialog";
    static final String KEY_CAST_CODEC = "aquicast_codec";
    static final String KEY_CAST_RES_CAP = "aquicast_res_cap";
    static final String KEY_CAST_ALLOW_PROXY = "aquicast_allow_proxy";
    static final String KEY_CAST_ALLOW_LAN_HTTP = "aquicast_allow_lan_http";
    static final String KEY_CAST_ALLOW_LAN_LAUNCHER = "aquicast_allow_lan_launcher";

    /* --- Input / Trackpad / Modifier Rail / Tablet / Gamepad --- */
    public static final String TOUCH_MODE_DIRECT = "direct";
    public static final String TOUCH_MODE_TRACKPAD = "trackpad";
    static final String KEY_TOUCH_MODE = "wayland_touch_mode";
    static final String KEY_TRACKPAD_SENSITIVITY = "wayland_trackpad_sensitivity";
    static final String KEY_TRACKPAD_NATURAL_SCROLL = "wayland_trackpad_natural_scroll";
    static final String KEY_TRACKPAD_TAP_CLICK = "wayland_trackpad_tap_click";
    static final String KEY_MOD_RAIL_ENABLED = "wayland_mod_rail_enabled";
    static final String KEY_MOD_RAIL_RIGHT = "wayland_mod_rail_right";
    static final String KEY_MOD_RAIL_Y = "wayland_mod_rail_y";
    static final String KEY_THREE_FINGER_MMB = "wayland_three_finger_mmb";
    public static final String KEY_KEYBINDINGS = "wayland_keybindings";
    static final String KEY_KEYBRIDGE_SCOPE = "keybridge_scope";
    static final String KEY_USB_BRIDGE_ENABLED = "usb_bridge_enabled";
    static final String KEY_USB_STORAGE_MOUNT = "usb_storage_mount";
    static final String KEY_USB_SDL_HID_LIBUSB = "usb_sdl_hid_libusb";
    private static final Object KEYBINDINGS_LOCK = new Object();
    private static volatile KeybindingLogic.Config cachedKeybindings;
    static final String KEY_GAMEPAD_ENABLED = "gamepad_enabled";
    static final String KEY_GAMEPAD_RUMBLE_ENABLED = "gamepad_rumble_enabled";
    static final String KEY_AUDIO_FOCUS_POLICY = "audio_focus_policy";
    static final String KEY_MIC_ENABLED = "audio_mic_enabled";
    static final String KEY_MIC_PRESET = "audio_mic_preset";
    static final String KEY_EXT_TABLET_MODE = "ext_tablet_mode";
    static final String KEY_EXT_TABLET_PROPORTIONS = "ext_tablet_proportions";
    static final String KEY_EXT_TABLET_AREA_SCALE = "ext_tablet_area_scale";
    static final String KEY_EXT_TABLET_CURSOR_STYLE = "ext_tablet_cursor_style";
    static final String KEY_EXT_TABLET_LEFT_HANDED = "ext_tablet_left_handed";
    static final String KEY_EXT_TABLET_HIDE_DOCK = "ext_tablet_hide_dock";
    static final String KEY_EXT_STYLUS_SEEN = "ext_stylus_seen";

    /* --- GPU / Turnip / Compat --- */
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    private static final String KEY_EXPERIMENTAL_VGBM = "experimental_vgbm";
    static final String KEY_COMPAT_GLYCIN = "compat_glycin";
    static final String KEY_COMPAT_SANDBOX = "compat_sandbox";
    static final String KEY_ALLOW_DATA_CONTROL = "allow_data_control";
    public static final String KEY_HOST_TURNIP_PENDING = "host_turnip_pending_sha";
    public static final String KEY_HOST_TURNIP_BLOCKED = "host_turnip_blocked_sha";
    public static final String KEY_HOST_TURNIP_ERR = "host_turnip_err";
    public static final String KEY_TURNIP_META_PREFIX = "turnip_meta_";
    static final String KEY_HOST_GPU_MODE = "host_gpu_mode";
    public static final String KEY_HOST_SYSVK_PENDING = "host_sysvk_pending";
    public static final String KEY_HOST_SYSVK_BLOCKED_FP = "host_sysvk_blocked_fp";
    public static final String KEY_HOST_SYSVK_BLOCKED_ERR = "host_sysvk_blocked_err";
    static final String KEY_DIAG_UPLOAD_URL = "diag_upload_url";
    public static final String DEFAULT_DIAG_UPLOAD_URL = "https://oronix-doctor.honkai.today/diag";

    /* --- Update & Component Hub --- */
    static final String KEY_AUTO_CHECK_UPDATES = "auto_check_updates";
    static final String KEY_UPDATES_WIFI_ONLY = "updates_wifi_only";
    static final String KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms";
    static final String KEY_SKIPPED_UPDATE_VERSIONS = "skipped_update_versions";
    static final String KEY_DISMISSED_HOME_UPDATE_FP = "dismissed_home_update_fp";
    private static final Object SKIP_VERSIONS_LOCK = new Object();

    private PrefsStore() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SharedPreferences secretPrefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE);
    }

    /* ======================== GENERAL / THEME / LANG / BINDS ======================== */

    public static String getLang(Context ctx) { return GuestConfigLogic.sanitizeLang(prefs(ctx).getString(KEY_LANG, "")); }
    public static void setLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_LANG, GuestConfigLogic.sanitizeLang(v)).apply(); }

    public static String getAppLang(Context ctx) { return I18n.normalizeConfiguredTag(prefs(ctx).getString(KEY_APP_LANG, "")); }
    public static void setAppLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_APP_LANG, I18n.normalizeConfiguredTag(v)).apply(); }

    public static String appLangLabel(Context ctx) {
        String cfg = getAppLang(ctx);
        I18n.LangInfo cur = I18n.findLanguage(I18n.effectiveTag());
        String curName = cur != null ? cur.nativeName : I18n.effectiveTag();
        return cfg.isEmpty() ? I18n.t(S.settings_app_lang_system_summary, curName) : curName;
    }

    public static String getTheme(Context ctx) { return prefs(ctx).getString(KEY_THEME, THEME_SYSTEM); }
    public static void setTheme(Context ctx, String v) { prefs(ctx).edit().putString(KEY_THEME, v).apply(); }

    static String themeLabel(String t) {
        if (THEME_LIGHT.equals(t)) return I18n.t(S.distro_theme_light);
        if (THEME_DARK.equals(t)) return I18n.t(S.distro_theme_dark);
        return I18n.t(S.common_follow_system);
    }

    public static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard\n"
            + DEFAULT_FONTS_BIND;
    }

    public static String getBindsRaw(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp.contains(KEY_BINDS) ? sp.getString(KEY_BINDS, "") : defaultBinds();
    }

    public static void setBindsRaw(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BINDS, v != null ? v : "").apply(); }

    public static String[] parseBinds(String raw) {
        if (raw == null || raw.isEmpty()) return new String[0];
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int c = s.indexOf(':');
            if (c <= 0 || c >= s.length() - 1) continue;
            if (!s.substring(c + 1).startsWith("/")) continue;
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    public static boolean usesExternalStorageBinds(Context ctx, Instance instOrNull) {
        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (instOrNull != null) {
            return GuestConfigLogic.usesExternalStorageBind(instOrNull.effectiveBinds(ctx), extRoot);
        }
        if (GuestConfigLogic.usesExternalStorageBind(parseBinds(getBindsRaw(ctx)), extRoot)) return true;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (GuestConfigLogic.usesExternalStorageBind(inst.effectiveBinds(ctx), extRoot)) return true;
        }
        return false;
    }

    public static boolean isTurnipHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_TURNIP_HINT_DISMISSED, false); }
    public static void setTurnipHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TURNIP_HINT_DISMISSED, v).apply(); }
    public static boolean isStorageHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_STORAGE_HINT_DISMISSED, false); }
    public static void setStorageHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_STORAGE_HINT_DISMISSED, v).apply(); }
    public static boolean isBatteryHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_BATTERY_HINT_DISMISSED, false); }
    public static void setBatteryHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_BATTERY_HINT_DISMISSED, v).apply(); }

    public static boolean isKeepCpuAwakeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_KEEP_CPU_AWAKE, false);
    }

    public static void setKeepCpuAwakeEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        prefs(ctx).edit().putBoolean(KEY_KEEP_CPU_AWAKE, enabled).apply();
        LinuxService.syncWakeLockState();
    }

    /* ======================== MIRROR / NETWORK / PROXY ======================== */

    public static String defaultMirrorId() {
        return I18n.isChinese() ? MIRROR_TUNA : MirrorLogic.ID_OFFICIAL;
    }
    public static String getMirror(Context ctx) { return prefs(ctx).getString(KEY_MIRROR, defaultMirrorId()); }
    public static void setMirror(Context ctx, String v) { prefs(ctx).edit().putString(KEY_MIRROR, v).apply(); }
    public static String getProxy(Context ctx) { return prefs(ctx).getString(KEY_PROXY, "").trim(); }
    public static void setProxy(Context ctx, String v) { prefs(ctx).edit().putString(KEY_PROXY, v != null ? v.trim() : "").apply(); }
    public static boolean isSyncMirrorsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SYNC_MIRRORS, true); }
    public static void setSyncMirrorsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SYNC_MIRRORS, v).apply(); }

    public static String getCustomUserAgent(Context ctx) {
        return MirrorLogic.sanitizeHeaderValue(prefs(ctx).getString(KEY_USER_AGENT, ""));
    }
    public static void setCustomUserAgent(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_USER_AGENT, MirrorLogic.sanitizeHeaderValue(v)).apply();
    }
    public static String defaultUserAgent() { return MirrorLogic.DEFAULT_USER_AGENT; }
    public static String effectiveUserAgent(Context ctx) {
        String custom = ctx != null ? getCustomUserAgent(ctx) : "";
        return !custom.isEmpty() ? custom : defaultUserAgent();
    }

    public static String getGithubMirrorMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return GithubMirrorPolicy.migrateGithubMirrorMode(
            sp.contains(KEY_GITHUB_MIRROR_MODE),
            sp.getString(KEY_GITHUB_MIRROR_MODE, ""),
            sp.contains(KEY_GITHUB_MIRROR),
            sp.getString(KEY_GITHUB_MIRROR, null));
    }

    public static String getGithubCustomMirror(Context ctx) {
        return MirrorLogic.normalizeUrl(prefs(ctx).getString(KEY_GITHUB_MIRROR, ""));
    }

    static String getGithubMirror(Context ctx) {
        String mode = getGithubMirrorMode(ctx);
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) {
            return getGithubCustomMirror(ctx);
        }
        if (GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(mode) && I18n.isChinese() && getProxy(ctx).isEmpty()) {
            return GithubMirrorPolicy.firstHealthyPublicMirror(
                GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
        }
        return "";
    }

    public static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl, String effectiveProxy) {
        return githubCandidateUrls(ctx, targetUrl, effectiveProxy, false);
    }

    public static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl,
                                                                          String effectiveProxy, boolean bypassCooldown) {
        return GithubMirrorPolicy.buildGithubCandidateUrls(
            targetUrl, getGithubMirrorMode(ctx), getGithubCustomMirror(ctx),
            I18n.isChinese(), effectiveProxy,
            bypassCooldown ? null : GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN,
            System.currentTimeMillis());
    }

    public static String getGithubToken(Context ctx) {
        if (ctx == null) return "";
        return GithubMirrorPolicy.normalizeGithubToken(secretPrefs(ctx).getString(KEY_GITHUB_TOKEN, ""));
    }

    public static boolean hasGithubToken(Context ctx) {
        return !getGithubToken(ctx).isEmpty();
    }

    public static void setGithubToken(Context ctx, String rawToken) {
        if (ctx == null) return;
        String clean = GithubMirrorPolicy.normalizeGithubToken(rawToken);
        SharedPreferences.Editor ed = secretPrefs(ctx).edit();
        if (clean.isEmpty()) ed.remove(KEY_GITHUB_TOKEN);
        else ed.putString(KEY_GITHUB_TOKEN, clean);
        ed.apply();
    }

    public static String githubMirrorSummaryLabel(Context ctx, String effectiveProxy) {
        String mode = getGithubMirrorMode(ctx);
        String base;
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) base = I18n.t(S.main_net_mirrored);
        else if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) base = I18n.t(S.main_net_direct);
        else base = GithubMirrorPolicy.shouldPreferCnMirror(mode, I18n.isChinese(), effectiveProxy)
            ? I18n.t(S.main_net_auto_mirror)
            : I18n.t(S.main_net_auto_direct);
        return hasGithubToken(ctx) ? I18n.t(S.main_net_with_token, base) : base;
    }

    public static void setGithubMirrorConfig(Context ctx, String mode, String customUrl) {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) {
            String norm = MirrorLogic.normalizeUrl(customUrl);
            if (!norm.isEmpty()) {
                ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM)
                    .putString(KEY_GITHUB_MIRROR, norm);
            } else {
                ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT)
                    .putString(KEY_GITHUB_MIRROR, "");
            }
        } else if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) {
            ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT)
                .putString(KEY_GITHUB_MIRROR, "");
        } else {
            ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO);
        }
        ed.apply();
    }

    static void setGithubMirror(Context ctx, String v) {
        String norm = MirrorLogic.normalizeUrl(v);
        setGithubMirrorConfig(ctx,
            norm.isEmpty() ? GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT : GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM,
            norm);
    }

    public static List<MirrorLogic.MirrorSpec> getCustomMirrors(Context ctx) {
        List<MirrorLogic.MirrorSpec> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_CUSTOM_MIRRORS, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                MirrorLogic.MirrorSpec m = new MirrorLogic.MirrorSpec(
                    o.optString("id", ""), o.optString("name", ""), o.optString("baseUrl", ""),
                    o.optString("alpine", ""), o.optString("nix", ""), false);
                if (!m.id.isEmpty() && !MirrorLogic.isBuiltinId(m.id) && m.hasAnyUrl()) out.add(m);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void saveCustomMirrors(Context ctx, List<MirrorLogic.MirrorSpec> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (MirrorLogic.MirrorSpec m : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    o.put("name", m.name);
                    if (!m.baseUrl.isEmpty()) o.put("baseUrl", m.baseUrl);
                    if (!m.alpine.isEmpty()) o.put("alpine", m.alpine);
                    if (!m.nix.isEmpty()) o.put("nix", m.nix);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(KEY_CUSTOM_MIRRORS, arr.toString()).apply();
    }

    public static List<MirrorLogic.ExtraCacheSpec> getExtraCaches(Context ctx) {
        List<MirrorLogic.ExtraCacheSpec> stored = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_EXTRA_CACHES, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    MirrorLogic.ExtraCacheSpec c = new MirrorLogic.ExtraCacheSpec(
                        o.optString("id", ""), o.optString("name", ""), o.optString("url", ""),
                        o.optString("publicKey", ""), o.optInt("priority", 0), o.optBoolean("enabled", true));
                    if (!c.id.isEmpty() && !c.url.isEmpty()) stored.add(c);
                }
            } catch (Throwable ignored) {}
        }
        return MirrorLogic.mergeExtraCaches(stored);
    }

    public static void saveExtraCaches(Context ctx, List<MirrorLogic.ExtraCacheSpec> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (MirrorLogic.ExtraCacheSpec c : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", c.id);
                    if (!c.name.isEmpty()) o.put("name", c.name);
                    o.put("url", c.url);
                    if (!c.publicKey.isEmpty()) o.put("publicKey", c.publicKey);
                    if (c.priority > 0) o.put("priority", c.priority);
                    o.put("enabled", c.enabled);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(KEY_EXTRA_CACHES, arr.toString()).apply();
    }

    public static boolean hasEnabledExtraCache(Context ctx) {
        for (MirrorLogic.ExtraCacheSpec c : getExtraCaches(ctx)) {
            if (c.enabled && !c.url.isEmpty()) return true;
        }
        return false;
    }

    public static int countManualMirrorInstances(Context ctx) {
        int n = 0;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) n++;
        }
        return n;
    }

    public static MirrorLogic.MirrorSpec activeMirror(Context ctx) {
        return MirrorLogic.find(getCustomMirrors(ctx), getMirror(ctx));
    }

    public static MirrorLogic.MirrorSpec effectiveMirror(Context ctx, Instance inst) {
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()
                && !MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) {
            return MirrorLogic.find(getCustomMirrors(ctx), inst.mirrorId);
        }
        return activeMirror(ctx);
    }

    public static boolean isManualMirror(Context ctx, Instance inst) {
        if (inst != null && MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) return true;
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()) return false;
        return !isSyncMirrorsEnabled(ctx);
    }

    public static String mirrorLabel(Context ctx) {
        return MirrorLogic.displayName(activeMirror(ctx));
    }

    /* ======================== DISPLAY / VIEWPORT / HUD / EXT ======================== */

    public static String getStatusBarMode(Context ctx) {
        return ViewportLayoutLogic.normalizeStatusBarMode(
            prefs(ctx).getString(KEY_STATUS_BAR_MODE, ViewportLayoutLogic.STATUS_BAR_LANDSCAPE));
    }
    public static void setStatusBarMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_STATUS_BAR_MODE, ViewportLayoutLogic.normalizeStatusBarMode(v)).apply();
    }
    public static String statusBarModeLabel(String mode) {
        String m = ViewportLayoutLogic.normalizeStatusBarMode(mode);
        if (ViewportLayoutLogic.STATUS_BAR_SHOW.equals(m)) return I18n.t(S.distro_status_bar_show);
        if (ViewportLayoutLogic.STATUS_BAR_HIDE.equals(m)) return I18n.t(S.distro_status_bar_hide);
        return I18n.t(S.distro_status_bar_landscape);
    }

    public static int getCutoutMaxDp(Context ctx) {
        return ViewportLayoutLogic.normalizeCutoutMaxDp(prefs(ctx).getInt(KEY_CUTOUT_MAX_DP, 0));
    }
    public static void setCutoutMaxDp(Context ctx, int dp) {
        prefs(ctx).edit().putInt(KEY_CUTOUT_MAX_DP, ViewportLayoutLogic.normalizeCutoutMaxDp(dp)).apply();
    }
    public static String cutoutMaxDpLabel(int dp) {
        int v = ViewportLayoutLogic.normalizeCutoutMaxDp(dp);
        if (v == ViewportLayoutLogic.CUTOUT_IGNORE_ALL) return I18n.t(S.distro_cutout_ignore_all);
        if (v == 0) return I18n.t(S.distro_cutout_avoid);
        return I18n.t(S.distro_cutout_max_dp, v);
    }

    public static String getImeMode(Context ctx) {
        return ImePolicyLogic.normalizeImeMode(prefs(ctx).getString(KEY_IME_MODE, ImePolicyLogic.IME_MODE_RESIZE));
    }
    public static void setImeMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_IME_MODE, ImePolicyLogic.normalizeImeMode(v)).apply();
    }
    public static String imeModeLabel(String mode) {
        String m = ImePolicyLogic.normalizeImeMode(mode);
        if (ImePolicyLogic.isImePan(m)) return I18n.t(S.distro_ime_pan);
        return ImePolicyLogic.isImeOverlay(m) ? I18n.t(S.distro_ime_overlay) : I18n.t(S.distro_ime_resize);
    }
    /** Touch soft-keyboard auto-show threshold: focus / tap / manual. */
    public static String getImeAutoShow(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return ImePolicyLogic.migrateLegacyAutoShow(
            sp.contains(KEY_IME_AUTO_SHOW), sp.getString(KEY_IME_AUTO_SHOW, ""),
            sp.contains(KEY_IME_AUTO_POPUP), sp.getBoolean(KEY_IME_AUTO_POPUP, true));
    }
    public static void setImeAutoShow(Context ctx, String autoShow) {
        prefs(ctx).edit().putString(KEY_IME_AUTO_SHOW, ImePolicyLogic.normalizeAutoShow(autoShow)).apply();
    }
    public static String imeAutoShowLabel(String autoShow) {
        String m = ImePolicyLogic.normalizeAutoShow(autoShow);
        if (ImePolicyLogic.AUTO_SHOW_TAP.equals(m)) return I18n.t(S.setsec_ime_auto_show_tap_short);
        if (ImePolicyLogic.AUTO_SHOW_MANUAL.equals(m)) return I18n.t(S.setsec_ime_auto_show_manual_short);
        return I18n.t(S.setsec_ime_auto_show_focus_short);
    }
    public static String getImeDismissPolicy(Context ctx) {
        return ImePolicyLogic.normalizeDismissPolicy(
            prefs(ctx).getString(KEY_IME_DISMISS_POLICY, ImePolicyLogic.DEFAULT_IME_DISMISS_POLICY));
    }
    public static void setImeDismissPolicy(Context ctx, String policy) {
        prefs(ctx).edit().putString(
            KEY_IME_DISMISS_POLICY, ImePolicyLogic.normalizeDismissPolicy(policy)).apply();
    }
    public static String imeDismissPolicyLabel(String policy) {
        return ImePolicyLogic.IME_DISMISS_AUTO_RESET.equals(ImePolicyLogic.normalizeDismissPolicy(policy))
            ? I18n.t(S.setsec_ime_dismiss_reset_short)
            : I18n.t(S.setsec_ime_dismiss_latch_short);
    }
    public static String hwKbdModeLabel(String mode) {
        return ImePolicyLogic.isAndroidImeHwKbdMode(mode)
            ? I18n.t(S.setsec_ime_hw_kbd_android_short)
            : I18n.t(S.setsec_ime_hw_kbd_direct_short);
    }
    public static String imeFloatingBtnModeLabel(String mode) {
        String m = ImePolicyLogic.normalizeFloatingBtnMode(mode);
        if (ImePolicyLogic.FLOATING_BTN_ALWAYS.equals(m)) return I18n.t(S.setsec_ime_btn_always_short);
        if (ImePolicyLogic.FLOATING_BTN_NEVER.equals(m)) return I18n.t(S.setsec_ime_btn_never_short);
        return I18n.t(S.setsec_ime_btn_auto_short);
    }
    public static String imeFloatingBtnActionLabel(String action) {
        String a = ImePolicyLogic.normalizeFloatingBtnAction(action, ImePolicyLogic.ACTION_NONE);
        if (ImePolicyLogic.ACTION_TOGGLE_SOFT_UI.equals(a)) return I18n.t(S.setsec_ime_act_soft_short);
        if (ImePolicyLogic.ACTION_TOGGLE_BRIDGE.equals(a)) return I18n.t(S.setsec_ime_act_bridge_short);
        if (ImePolicyLogic.ACTION_IME_PICKER.equals(a)) return I18n.t(S.setsec_ime_act_picker_short);
        if (ImePolicyLogic.ACTION_MENU.equals(a)) return I18n.t(S.setsec_ime_act_menu_short);
        return I18n.t(S.common_none);
    }
    public static String imeSummary(Context ctx) {
        return imeModeLabel(getImeMode(ctx))
            + " · " + hwKbdModeLabel(getLocalHwKbdMode(ctx))
            + " · " + imeDismissPolicyLabel(getImeDismissPolicy(ctx));
    }
    public static String debugOverlaySummary(Context ctx) {
        StringBuilder sb = new StringBuilder();
        if (isHudEnabled(ctx)) sb.append(I18n.t(S.setsec_hud_short_render));
        if (getDebugImeHudMask(ctx) != 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(I18n.t(S.setsec_hud_short_ime));
        }
        if (isDebugImeOverlayEnabled(ctx)) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(I18n.t(S.setsec_hud_short_overlay));
        }
        int apiSim = getDebugImeApiSim(ctx);
        if (apiSim > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("API ").append(apiSim);
        }
        return sb.length() > 0 ? sb.toString() : I18n.t(S.common_disabled);
    }

    public static String getBackMode(Context ctx) {
        return ViewportLayoutLogic.normalizeBackMode(prefs(ctx).getString(KEY_BACK_MODE, ViewportLayoutLogic.BACK_MODE_ESC));
    }
    public static void setBackMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_BACK_MODE, ViewportLayoutLogic.normalizeBackMode(v)).apply();
    }
    public static String backModeLabel(String mode) {
        String m = ViewportLayoutLogic.normalizeBackMode(mode);
        if (ViewportLayoutLogic.BACK_MODE_NAV_BACK.equals(m)) return I18n.t(S.distro_back_nav_back);
        if (ViewportLayoutLogic.BACK_MODE_BACKGROUND.equals(m)) return I18n.t(S.distro_back_background);
        if (ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE.equals(m)) return I18n.t(S.distro_back_double_close);
        if (ViewportLayoutLogic.BACK_MODE_IGNORE.equals(m)) return I18n.t(S.distro_back_ignore);
        return I18n.t(S.distro_back_esc);
    }

    public static boolean isHudEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_HUD_ENABLED, false); }
    public static void setHudEnabled(Context ctx, boolean enabled) { prefs(ctx).edit().putBoolean(KEY_HUD_ENABLED, enabled).apply(); }
    public static boolean isDebugImeHudEnabled(Context ctx) { return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_HUD, false); }
    public static void setDebugImeHudEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_HUD, enabled).apply();
    }
    public static boolean isDebugImeAndroidEnabled(Context ctx) {
        return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_ANDROID, false);
    }
    public static void setDebugImeAndroidEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_ANDROID, enabled).apply();
    }
    public static boolean isDebugImeBufferEnabled(Context ctx) {
        return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_BUFFER, false);
    }
    public static void setDebugImeBufferEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_BUFFER, enabled).apply();
    }
    public static boolean isDebugImeEventsEnabled(Context ctx) {
        return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_EVENTS, false);
    }
    public static void setDebugImeEventsEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_EVENTS, enabled).apply();
    }
    public static int getDebugImeHudMask(Context ctx) {
        if (!BuildFlags.DEBUG) return 0;
        int m = 0;
        if (prefs(ctx).getBoolean(KEY_DEBUG_IME_HUD, false)) m |= ImePolicyLogic.DEBUG_IME_MOD_FSM;
        if (prefs(ctx).getBoolean(KEY_DEBUG_IME_ANDROID, false)) m |= ImePolicyLogic.DEBUG_IME_MOD_ANDROID;
        if (prefs(ctx).getBoolean(KEY_DEBUG_IME_BUFFER, false)) m |= ImePolicyLogic.DEBUG_IME_MOD_BUFFER;
        if (prefs(ctx).getBoolean(KEY_DEBUG_IME_EVENTS, false)) m |= ImePolicyLogic.DEBUG_IME_MOD_EVENTS;
        return m;
    }
    public static boolean isDebugImeOverlayEnabled(Context ctx) {
        return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_OVERLAY, false);
    }
    public static void setDebugImeOverlayEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_OVERLAY, enabled).apply();
    }
    /** Opt-in logcat trace (tag {@code OronixIme}) of IME state-machine events; Debug builds only. */
    public static boolean isDebugImeLogcatEnabled(Context ctx) {
        return BuildFlags.DEBUG && prefs(ctx).getBoolean(KEY_DEBUG_IME_LOGCAT, false);
    }
    public static void setDebugImeLogcatEnabled(Context ctx, boolean enabled) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putBoolean(KEY_DEBUG_IME_LOGCAT, enabled).apply();
    }
    public static boolean isAnyDebugOverlayEnabled(Context ctx) {
        return isHudEnabled(ctx) || getDebugImeHudMask(ctx) != 0 || isDebugImeOverlayEnabled(ctx);
    }
    public static boolean isAnyImeDebugEnabled(Context ctx) {
        return BuildFlags.DEBUG && (getDebugImeHudMask(ctx) != 0 || isDebugImeOverlayEnabled(ctx));
    }
    public static int getDebugImeApiSim(Context ctx) {
        if (!BuildFlags.DEBUG) return ImePolicyLogic.DEBUG_IME_API_NATIVE;
        return ImePolicyLogic.normalizeDebugImeApiSim(
            prefs(ctx).getInt(KEY_DEBUG_IME_API_SIM, ImePolicyLogic.DEBUG_IME_API_NATIVE));
    }
    public static void setDebugImeApiSim(Context ctx, int apiLevel) {
        if (!BuildFlags.DEBUG) return;
        prefs(ctx).edit().putInt(
            KEY_DEBUG_IME_API_SIM, ImePolicyLogic.normalizeDebugImeApiSim(apiLevel)).apply();
    }
    public static String debugImeApiSimLabel(int apiLevel) {
        int norm = ImePolicyLogic.normalizeDebugImeApiSim(apiLevel);
        if (norm == ImePolicyLogic.DEBUG_IME_API_29) return I18n.t(S.setsec_hud_ime_api_29);
        if (norm == ImePolicyLogic.DEBUG_IME_API_30) return I18n.t(S.setsec_hud_ime_api_30);
        if (norm == ImePolicyLogic.DEBUG_IME_API_32) return I18n.t(S.setsec_hud_ime_api_32);
        return I18n.t(S.setsec_hud_ime_api_native, android.os.Build.VERSION.SDK_INT);
    }
    public static String getHudPosition(Context ctx) {
        return HudLogic.normalizePosition(prefs(ctx).getString(KEY_HUD_POSITION, HudLogic.POS_TOP_END));
    }
    public static void setHudPosition(Context ctx, String pos) {
        prefs(ctx).edit().putString(KEY_HUD_POSITION, HudLogic.normalizePosition(pos)).apply();
    }
    public static String hudPositionLabel(String pos) {
        return HudLogic.POS_TOP_START.equals(HudLogic.normalizePosition(pos))
            ? I18n.t(S.distro_hud_pos_top_start)
            : I18n.t(S.distro_hud_pos_top_end);
    }

    public static String getExtDisplayMode(Context ctx) {
        return ExternalDisplayLogic.normalizeExtDisplayMode(prefs(ctx).getString(KEY_EXT_DISPLAY_MODE, EXT_MODE_AUTO));
    }
    public static void setExtDisplayMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_DISPLAY_MODE, ExternalDisplayLogic.normalizeExtDisplayMode(mode)).apply();
    }
    public static boolean isExtAutoProjectEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_AUTO_PROJECT, false); }
    public static void setExtAutoProjectEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_EXT_AUTO_PROJECT, v).apply(); }
    public static String normalizeExtResolution(String raw) { return ExternalDisplayLogic.normalizeResMode(raw); }
    public static String getExtResolution(Context ctx) { return normalizeExtResolution(prefs(ctx).getString(KEY_EXT_RESOLUTION, EXT_RES_AUTO)); }
    public static void setExtResolution(Context ctx, String mode) { prefs(ctx).edit().putString(KEY_EXT_RESOLUTION, normalizeExtResolution(mode)).apply(); }
    public static boolean isExtOledDimEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_OLED_DIM, false); }
    public static void setExtOledDimEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_EXT_OLED_DIM, v).apply(); }
    public static boolean isExtModBarRight(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_MOD_BAR_RIGHT, false); }
    public static void setExtModBarRight(Context ctx, boolean right) { prefs(ctx).edit().putBoolean(KEY_EXT_MOD_BAR_RIGHT, right).apply(); }
    static String normalizeExtDockPos(String raw) { return ExternalDisplayLogic.normalizeDockPos(raw); }
    public static String getExtDockPos(Context ctx) { return normalizeExtDockPos(prefs(ctx).getString(KEY_EXT_DOCK_POS, EXT_DOCK_BOTTOM)); }
    public static void setExtDockPos(Context ctx, String pos) { prefs(ctx).edit().putString(KEY_EXT_DOCK_POS, normalizeExtDockPos(pos)).apply(); }
    static String normalizeExtHwKbdMode(String raw) { return ExternalDisplayLogic.normalizeHwKbdMode(raw); }
    public static String getExtHwKbdModeOverride(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (!sp.contains(KEY_EXT_HW_KBD_MODE)) return EXT_HW_KBD_DIRECT;
        return ImePolicyLogic.normalizeHwKbdModeOverride(sp.getString(KEY_EXT_HW_KBD_MODE, EXT_HW_KBD_DIRECT));
    }
    public static String getExtHwKbdMode(Context ctx) {
        String ov = getExtHwKbdModeOverride(ctx);
        return ov.isEmpty() ? getLocalHwKbdMode(ctx) : ov;
    }
    public static void setExtHwKbdMode(Context ctx, String mode) {
        String ov = ImePolicyLogic.normalizeHwKbdModeOverride(mode);
        prefs(ctx).edit().putString(KEY_EXT_HW_KBD_MODE, ov).apply();
    }
    public static String getLocalHwKbdMode(Context ctx) {
        return normalizeExtHwKbdMode(prefs(ctx).getString(KEY_LOCAL_HW_KBD_MODE, EXT_HW_KBD_ANDROID_IME));
    }
    public static void setLocalHwKbdMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_LOCAL_HW_KBD_MODE, normalizeExtHwKbdMode(mode)).apply();
    }
    public static boolean isHwKbdAutoShowImeEnabled(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return ImePolicyLogic.migrateLegacyHwKbdAutoShow(
            sp.contains(KEY_HW_KBD_AUTO_SHOW),
            sp.getBoolean(KEY_HW_KBD_AUTO_SHOW, false),
            sp.contains(KEY_LOCAL_HW_KBD_IME_WINDOW),
            sp.getString(KEY_LOCAL_HW_KBD_IME_WINDOW, ImePolicyLogic.DEFAULT_HW_KBD_IME_WIN));
    }
    public static void setHwKbdAutoShowImeEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_HW_KBD_AUTO_SHOW, enabled).apply();
    }
    public static String getImeFloatingBtnMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return ImePolicyLogic.migrateLegacyFloatingBtnMode(
            sp.contains(KEY_IME_FLOATING_BTN_MODE),
            sp.getString(KEY_IME_FLOATING_BTN_MODE, ImePolicyLogic.DEFAULT_FLOATING_BTN_MODE),
            sp.contains(KEY_LOCAL_HW_KBD_IME_WINDOW),
            sp.getString(KEY_LOCAL_HW_KBD_IME_WINDOW, ImePolicyLogic.DEFAULT_HW_KBD_IME_WIN));
    }
    public static void setImeFloatingBtnMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(
            KEY_IME_FLOATING_BTN_MODE, ImePolicyLogic.normalizeFloatingBtnMode(mode)).apply();
    }
    public static String getImeFloatingBtnTapAction(Context ctx) {
        return ImePolicyLogic.normalizeFloatingBtnTapAction(
            prefs(ctx).getString(KEY_IME_FLOATING_BTN_TAP, ImePolicyLogic.DEFAULT_FLOATING_BTN_TAP_ACTION));
    }
    public static void setImeFloatingBtnTapAction(Context ctx, String action) {
        prefs(ctx).edit().putString(
            KEY_IME_FLOATING_BTN_TAP, ImePolicyLogic.normalizeFloatingBtnTapAction(action)).apply();
    }
    public static String getImeFloatingBtnLongPressAction(Context ctx) {
        return ImePolicyLogic.normalizeFloatingBtnLongPressAction(
            prefs(ctx).getString(KEY_IME_FLOATING_BTN_LONG_PRESS, ImePolicyLogic.DEFAULT_FLOATING_BTN_LONG_PRESS_ACTION));
    }
    public static void setImeFloatingBtnLongPressAction(Context ctx, String action) {
        prefs(ctx).edit().putString(
            KEY_IME_FLOATING_BTN_LONG_PRESS, ImePolicyLogic.normalizeFloatingBtnLongPressAction(action)).apply();
    }
    public static boolean isImeSwitchToastEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_IME_SWITCH_TOAST, false);
    }
    public static void setImeSwitchToastEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_IME_SWITCH_TOAST, enabled).apply();
    }
    public static boolean isImeNavBypassHiddenEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_IME_NAV_BYPASS_HIDDEN, false);
    }
    public static void setImeNavBypassHiddenEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_IME_NAV_BYPASS_HIDDEN, enabled).apply();
    }
    public static boolean isImeSettingsDefault(Context ctx) {
        return ImePolicyLogic.IME_MODE_RESIZE.equals(getImeMode(ctx))
            && ImePolicyLogic.DEFAULT_AUTO_SHOW.equals(getImeAutoShow(ctx))
            && EXT_HW_KBD_ANDROID_IME.equals(getLocalHwKbdMode(ctx))
            && !isHwKbdAutoShowImeEnabled(ctx)
            && ImePolicyLogic.DEFAULT_FLOATING_BTN_MODE.equals(getImeFloatingBtnMode(ctx))
            && ImePolicyLogic.DEFAULT_FLOATING_BTN_TAP_ACTION.equals(getImeFloatingBtnTapAction(ctx))
            && ImePolicyLogic.DEFAULT_FLOATING_BTN_LONG_PRESS_ACTION.equals(getImeFloatingBtnLongPressAction(ctx))
            && ImePolicyLogic.DEFAULT_IME_DISMISS_POLICY.equals(getImeDismissPolicy(ctx))
            && !isImeSwitchToastEnabled(ctx)
            && !isImeNavBypassHiddenEnabled(ctx);
    }
    public static void resetImeSettings(Context ctx) {
        prefs(ctx).edit()
            .remove(KEY_IME_MODE)
            .remove(KEY_IME_AUTO_POPUP)
            .remove(KEY_IME_AUTO_SHOW)
            .remove(KEY_LOCAL_HW_KBD_MODE)
            .remove(KEY_LOCAL_HW_KBD_IME_WINDOW)
            .remove(KEY_HW_KBD_AUTO_SHOW)
            .remove(KEY_IME_FLOATING_BTN_MODE)
            .remove(KEY_IME_FLOATING_BTN_TAP)
            .remove(KEY_IME_FLOATING_BTN_LONG_PRESS)
            .remove(KEY_IME_DISMISS_POLICY)
            .remove(KEY_IME_SWITCH_TOAST)
            .remove(KEY_IME_NAV_BYPASS_HIDDEN)
            .apply();
    }
    public static String getFileDialogMode(Context ctx) {
        if (ctx == null) return ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE;
        SharedPreferences sp = prefs(ctx);
        return ExternalDisplayLogic.migrateFileDialogMode(
            sp.contains(KEY_FILE_DIALOG_MODE),
            sp.getString(KEY_FILE_DIALOG_MODE, ""),
            sp.contains(KEY_EXT_FILE_DIALOG),
            sp.getString(KEY_EXT_FILE_DIALOG, ""));
    }
    public static void setFileDialogMode(Context ctx, String mode) {
        if (ctx == null) return;
        String norm = ExternalDisplayLogic.normalizeFileDialogMode(mode);
        prefs(ctx).edit()
            .putString(KEY_FILE_DIALOG_MODE, norm)
            .remove(KEY_EXT_FILE_DIALOG)
            .apply();
    }
    public static String fileDialogModeLabel(String mode) {
        return FILE_DIALOG_ANDROID.equals(ExternalDisplayLogic.normalizeFileDialogMode(mode))
            ? I18n.t(S.setsec_file_dialog_android_short)
            : I18n.t(S.setsec_file_dialog_linux_short);
    }

    public static String getCastCodec(Context ctx) {
        return ctx != null
            ? CastProtocolLogic.normalizeCodecPref(prefs(ctx).getString(KEY_CAST_CODEC, CastProtocolLogic.CODEC_PREF_AUTO))
            : CastProtocolLogic.CODEC_PREF_AUTO;
    }
    public static void setCastCodec(Context ctx, String v) {
        if (ctx != null) prefs(ctx).edit().putString(KEY_CAST_CODEC, CastProtocolLogic.normalizeCodecPref(v)).apply();
    }
    public static String getCastResCap(Context ctx) {
        return ctx != null
            ? CastAtlasLogic.normalizeResCap(prefs(ctx).getString(KEY_CAST_RES_CAP, CastAtlasLogic.RES_CAP_AUTO))
            : CastAtlasLogic.RES_CAP_AUTO;
    }
    public static void setCastResCap(Context ctx, String v) {
        if (ctx != null) prefs(ctx).edit().putString(KEY_CAST_RES_CAP, CastAtlasLogic.normalizeResCap(v)).apply();
    }
    public static boolean isCastAllow4k(Context ctx) {
        return CastAtlasLogic.RES_CAP_4K.equals(getCastResCap(ctx));
    }
    public static boolean isCastAllowRemoteProxy(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_CAST_ALLOW_PROXY, false);
    }
    public static void setCastAllowRemoteProxy(Context ctx, boolean v) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_CAST_ALLOW_PROXY, v).apply();
    }
    public static boolean isCastAllowLanHttp(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_CAST_ALLOW_LAN_HTTP, false);
    }
    public static void setCastAllowLanHttp(Context ctx, boolean v) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_CAST_ALLOW_LAN_HTTP, v).apply();
    }
    public static boolean isCastAllowLanLauncher(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_CAST_ALLOW_LAN_LAUNCHER, false);
    }
    public static void setCastAllowLanLauncher(Context ctx, boolean v) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_CAST_ALLOW_LAN_LAUNCHER, v).apply();
    }

    /* ======================== INPUT / TRACKPAD / TABLET / GAMEPAD / AUDIO ======================== */

    static String getTouchMode(Context ctx) {
        String raw = prefs(ctx).getString(KEY_TOUCH_MODE, TOUCH_MODE_DIRECT);
        return TOUCH_MODE_TRACKPAD.equals(raw) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
    }
    public static void setTouchMode(Context ctx, String mode) {
        String norm = TOUCH_MODE_TRACKPAD.equals(mode) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
        prefs(ctx).edit().putString(KEY_TOUCH_MODE, norm).apply();
    }
    public static boolean isTrackpadMode(Context ctx) { return TOUCH_MODE_TRACKPAD.equals(getTouchMode(ctx)); }
    public static void setTrackpadMode(Context ctx, boolean trackpad) { setTouchMode(ctx, trackpad ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT); }
    static float clampTrackpadSensitivity(float v) { return Float.isFinite(v) ? Math.max(0.5f, Math.min(2.5f, v)) : 1.0f; }
    public static float getTrackpadSensitivity(Context ctx) { return clampTrackpadSensitivity(prefs(ctx).getFloat(KEY_TRACKPAD_SENSITIVITY, 1.0f)); }
    public static void setTrackpadSensitivity(Context ctx, float v) { prefs(ctx).edit().putFloat(KEY_TRACKPAD_SENSITIVITY, clampTrackpadSensitivity(v)).apply(); }
    public static boolean isTrackpadNaturalScroll(Context ctx) { return prefs(ctx).getBoolean(KEY_TRACKPAD_NATURAL_SCROLL, true); }
    public static void setTrackpadNaturalScroll(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TRACKPAD_NATURAL_SCROLL, v).apply(); }
    public static boolean isTrackpadTapClick(Context ctx) { return prefs(ctx).getBoolean(KEY_TRACKPAD_TAP_CLICK, true); }
    public static void setTrackpadTapClick(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TRACKPAD_TAP_CLICK, v).apply(); }

    public static String inputControlsSummary(Context ctx) {
        String mode = isTrackpadMode(ctx)
            ? I18n.t(S.distro_touch_mode_trackpad)
            : I18n.t(S.distro_touch_mode_direct);
        if (isModRailEnabled(ctx)) return mode + " \u00b7 " + I18n.t(S.distro_input_rail_short);
        if (isThreeFingerMmbEnabled(ctx)) return mode + " \u00b7 " + I18n.t(S.distro_input_3f_mmb_short);
        return mode;
    }

    public static boolean isModRailEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_MOD_RAIL_ENABLED, false); }
    public static void setModRailEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_ENABLED, v).apply(); }
    public static boolean isModRailRight(Context ctx) { return prefs(ctx).getBoolean(KEY_MOD_RAIL_RIGHT, false); }
    public static void setModRailRight(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_RIGHT, v).apply(); }
    public static float getModRailY(Context ctx) {
        float y = prefs(ctx).getFloat(KEY_MOD_RAIL_Y, 0.5f);
        return Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
    }
    public static void setModRailY(Context ctx, float y) {
        float clamped = Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
        prefs(ctx).edit().putFloat(KEY_MOD_RAIL_Y, clamped).apply();
    }
    public static boolean isThreeFingerMmbEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_THREE_FINGER_MMB, false); }
    public static void setThreeFingerMmbEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_THREE_FINGER_MMB, v).apply(); }

    public static KeybindingLogic.Config getKeybindings(Context ctx) {
        KeybindingLogic.Config cached = cachedKeybindings;
        if (cached != null) return cached;
        if (ctx == null) return KeybindingLogic.Config.DEFAULT;
        synchronized (KEYBINDINGS_LOCK) {
            cached = cachedKeybindings;
            if (cached != null) return cached;
            KeybindingLogic.Config decoded = KeybindingLogic.Config.decode(prefs(ctx).getString(KEY_KEYBINDINGS, ""));
            cachedKeybindings = decoded;
            return decoded;
        }
    }

    public static void setKeybindings(Context ctx, KeybindingLogic.Config cfg) {
        if (ctx == null) return;
        KeybindingLogic.Config effective = cfg != null ? cfg : KeybindingLogic.Config.DEFAULT;
        synchronized (KEYBINDINGS_LOCK) {
            cachedKeybindings = effective;
            String encoded = effective.encode();
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (encoded.isEmpty()) {
                ed.remove(KEY_KEYBINDINGS);
            } else {
                ed.putString(KEY_KEYBINDINGS, encoded);
            }
            ed.apply();
        }
    }

    public static void resetKeybindings(Context ctx) {
        setKeybindings(ctx, KeybindingLogic.Config.DEFAULT);
    }

    public static String getKeyBridgeScope(Context ctx) {
        return ctx != null
            ? KeyBridgeLogic.normalizeScope(prefs(ctx).getString(KEY_KEYBRIDGE_SCOPE, KeyBridgeLogic.DEFAULT_SCOPE))
            : KeyBridgeLogic.DEFAULT_SCOPE;
    }

    public static void setKeyBridgeScope(Context ctx, String scope) {
        if (ctx != null) {
            prefs(ctx).edit().putString(KEY_KEYBRIDGE_SCOPE, KeyBridgeLogic.normalizeScope(scope)).apply();
        }
    }

    public static boolean isUsbBridgeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_USB_BRIDGE_ENABLED, false);
    }

    public static void setUsbBridgeEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_BRIDGE_ENABLED, enabled).apply();
        }
    }

    public static boolean isUsbStorageMountEnabled(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_USB_STORAGE_MOUNT, true);
    }

    public static void setUsbStorageMountEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_STORAGE_MOUNT, enabled).apply();
        }
    }

    public static boolean isUsbSdlHidLibusbEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_USB_SDL_HID_LIBUSB, false);
    }

    public static void setUsbSdlHidLibusbEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_SDL_HID_LIBUSB, enabled).apply();
        }
    }

    public static boolean isGamepadEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_GAMEPAD_ENABLED, true); }
    public static void setGamepadEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_GAMEPAD_ENABLED, v).apply(); }
    public static boolean isGamepadRumbleEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, true); }
    public static void setGamepadRumbleEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, v).apply(); }
    public static String gamepadSummary(Context ctx) {
        if (!isGamepadEnabled(ctx)) return I18n.t(S.common_disabled);
        int count = GamepadServer.listDevices().size();
        if (count > 0) {
            return I18n.p(S.setsec_gamepad_connected_one, S.setsec_gamepad_connected_other, count);
        }
        return I18n.t(S.common_enabled);
    }

    public static String getAudioFocusPolicy(Context ctx) {
        return ctx != null
            ? AudioFocusLogic.normalizePolicy(prefs(ctx).getString(KEY_AUDIO_FOCUS_POLICY, AudioFocusLogic.POLICY_STANDARD))
            : AudioFocusLogic.POLICY_STANDARD;
    }

    public static void setAudioFocusPolicy(Context ctx, String policy) {
        if (ctx == null) return;
        prefs(ctx).edit().putString(KEY_AUDIO_FOCUS_POLICY, AudioFocusLogic.normalizePolicy(policy)).apply();
        LinuxService.syncAudioFocusPolicy();
    }

    public static String audioFocusPolicyLabel(String policy) {
        String norm = AudioFocusLogic.normalizePolicy(policy);
        if (AudioFocusLogic.POLICY_DUCK_ONLY.equals(norm)) return I18n.t(S.setsec_audio_focus_duck_short);
        if (AudioFocusLogic.POLICY_IGNORE.equals(norm)) return I18n.t(S.setsec_audio_focus_ignore_short);
        return I18n.t(S.setsec_audio_focus_std_short);
    }

    public static boolean isMicEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_MIC_ENABLED, false);
    }

    public static void setMicEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        prefs(ctx).edit().putBoolean(KEY_MIC_ENABLED, enabled).apply();
        LinuxService.syncMicPolicy(ctx);
    }

    public static String getMicPreset(Context ctx) {
        return ctx != null
            ? AudioFocusLogic.normalizeMicPreset(prefs(ctx).getString(KEY_MIC_PRESET, AudioFocusLogic.MIC_PRESET_VOICE_COMM))
            : AudioFocusLogic.MIC_PRESET_VOICE_COMM;
    }

    public static void setMicPreset(Context ctx, String preset) {
        if (ctx == null) return;
        prefs(ctx).edit().putString(KEY_MIC_PRESET, AudioFocusLogic.normalizeMicPreset(preset)).apply();
        LinuxService.syncMicPolicy(ctx);
    }

    public static boolean isMicEffectivelyEnabled(Context ctx) {
        return ctx != null && AudioFocusLogic.isEffectiveMicEnabled(
            isMicEnabled(ctx), SystemSettingsIntents.hasRecordAudioPermission(ctx));
    }

    public static String audioSettingsSummary(Context ctx) {
        String focus = audioFocusPolicyLabel(getAudioFocusPolicy(ctx));
        if (isMicEffectivelyEnabled(ctx)) {
            return focus + " · " + I18n.t(S.setsec_audio_mic_short_on);
        }
        return focus;
    }

    public static String getExtTabletMode(Context ctx) {
        return GraphicsTabletLogic.normalizeMode(prefs(ctx).getString(KEY_EXT_TABLET_MODE, GraphicsTabletLogic.DEFAULT_MODE));
    }
    public static void setExtTabletMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_TABLET_MODE, GraphicsTabletLogic.normalizeMode(mode)).apply();
    }
    public static boolean isExtTabletForceProportions(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_PROPORTIONS, GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS);
    }
    public static void setExtTabletForceProportions(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_PROPORTIONS, v).apply();
    }
    public static float getExtTabletAreaScale(Context ctx) {
        return GraphicsTabletLogic.clampAreaScale(prefs(ctx).getFloat(KEY_EXT_TABLET_AREA_SCALE, GraphicsTabletLogic.DEFAULT_AREA_SCALE));
    }
    public static void setExtTabletAreaScale(Context ctx, float scale) {
        prefs(ctx).edit().putFloat(KEY_EXT_TABLET_AREA_SCALE, GraphicsTabletLogic.clampAreaScale(scale)).apply();
    }
    public static String getExtTabletCursorStyle(Context ctx) {
        return GraphicsTabletLogic.normalizeCursorStyle(
            prefs(ctx).getString(KEY_EXT_TABLET_CURSOR_STYLE, GraphicsTabletLogic.DEFAULT_CURSOR_STYLE));
    }
    public static void setExtTabletCursorStyle(Context ctx, String style) {
        prefs(ctx).edit().putString(KEY_EXT_TABLET_CURSOR_STYLE, GraphicsTabletLogic.normalizeCursorStyle(style)).apply();
    }
    public static boolean isExtTabletLeftHanded(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_LEFT_HANDED, GraphicsTabletLogic.DEFAULT_LEFT_HANDED);
    }
    public static void setExtTabletLeftHanded(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_LEFT_HANDED, v).apply();
    }
    public static boolean isExtTabletHideDockInPenOnly(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_HIDE_DOCK, GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY);
    }
    public static void setExtTabletHideDockInPenOnly(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_HIDE_DOCK, v).apply();
    }
    public static boolean hasExtStylusBeenSeen(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_STYLUS_SEEN, false); }
    public static void markExtStylusSeen(Context ctx) {
        if (!hasExtStylusBeenSeen(ctx)) {
            prefs(ctx).edit().putBoolean(KEY_EXT_STYLUS_SEEN, true).apply();
        }
    }

    /* ======================== GPU / TURNIP / COMPAT ======================== */

    public static String getVkIcd(Context ctx) { return prefs(ctx).getString(KEY_VK_ICD, "").trim(); }
    public static void setVkIcd(Context ctx, String v) { prefs(ctx).edit().putString(KEY_VK_ICD, v != null ? v.trim() : "").apply(); }
    public static boolean isZinkEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ZINK, true); }
    public static void setZinkEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_ZINK, v).apply(); }
    public static boolean isExperimentalVgbmEnabled(Context ctx) { return ctx != null && prefs(ctx).getBoolean(KEY_EXPERIMENTAL_VGBM, false); }
    public static void setExperimentalVgbmEnabled(Context ctx, boolean on) { if (ctx != null) prefs(ctx).edit().putBoolean(KEY_EXPERIMENTAL_VGBM, on).apply(); }
    public static boolean isCompatGlycin(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_GLYCIN, true); }
    public static void setCompatGlycin(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_GLYCIN, v).apply(); }
    public static boolean isCompatSandbox(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_SANDBOX, true); }
    public static void setCompatSandbox(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_SANDBOX, v).apply(); }
    public static boolean isAllowDataControl(Context ctx) { return ctx != null && prefs(ctx).getBoolean(KEY_ALLOW_DATA_CONTROL, false); }
    public static void setAllowDataControl(Context ctx, boolean v) { if (ctx != null) prefs(ctx).edit().putBoolean(KEY_ALLOW_DATA_CONTROL, v).apply(); }

    public static String getHostGpuMode(Context ctx) {
        if (ctx == null) return GuestConfigLogic.HOST_GPU_MODE_AUTO;
        return GuestConfigLogic.normalizeHostGpuMode(
            prefs(ctx).getString(KEY_HOST_GPU_MODE, GuestConfigLogic.HOST_GPU_MODE_AUTO));
    }

    public static void setHostGpuMode(Context ctx, String mode) {
        if (ctx == null) return;
        prefs(ctx).edit().putString(KEY_HOST_GPU_MODE, GuestConfigLogic.normalizeHostGpuMode(mode)).apply();
    }

    public static String hostGpuModeLabel(String mode) {
        String norm = GuestConfigLogic.normalizeHostGpuMode(mode);
        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(norm)) return I18n.t(S.turnip_host_mode_system);
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(norm)) return I18n.t(S.turnip_host_mode_custom);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(norm)) return I18n.t(S.turnip_host_mode_off);
        return I18n.t(S.turnip_host_mode_auto);
    }

    public static String hostGpuModeSubtitle(String mode) {
        String norm = GuestConfigLogic.normalizeHostGpuMode(mode);
        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(norm)) return I18n.t(S.turnip_host_mode_system_sub);
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(norm)) return I18n.t(S.turnip_host_mode_custom_sub);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(norm)) return I18n.t(S.turnip_host_mode_off_sub);
        return I18n.t(S.turnip_host_mode_auto_sub);
    }

    public static String getDiagUploadUrl(Context ctx) {
        String saved = ctx != null ? prefs(ctx).getString(KEY_DIAG_UPLOAD_URL, "") : "";
        String norm = DiagnosticsLogic.resolveDiagEndpointUrl(saved);
        return !norm.isEmpty() ? norm : DiagnosticsLogic.resolveDiagEndpointUrl(DEFAULT_DIAG_UPLOAD_URL);
    }

    public static void setDiagUploadUrl(Context ctx, String url) {
        if (ctx == null) return;
        String norm = DiagnosticsLogic.resolveDiagEndpointUrl(url);
        prefs(ctx).edit().putString(KEY_DIAG_UPLOAD_URL, norm).apply();
    }

    /* ======================== UPDATE & COMPONENT HUB ======================== */

    public static boolean isAutoCheckUpdatesEnabled(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_AUTO_CHECK_UPDATES, true);
    }

    public static void setAutoCheckUpdatesEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_AUTO_CHECK_UPDATES, enabled).apply();
    }

    public static boolean isUpdatesWifiOnly(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_UPDATES_WIFI_ONLY, true);
    }

    public static void setUpdatesWifiOnly(Context ctx, boolean wifiOnly) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_UPDATES_WIFI_ONLY, wifiOnly).apply();
    }

    public static long getLastUpdateCheckMs(Context ctx) {
        return ctx != null ? Math.max(0L, prefs(ctx).getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)) : 0L;
    }

    public static void setLastUpdateCheckMs(Context ctx, long epochMs) {
        if (ctx != null) prefs(ctx).edit().putLong(KEY_LAST_UPDATE_CHECK_MS, Math.max(0L, epochMs)).apply();
    }

    public static Map<String, String> getSkippedUpdateVersions(Context ctx) {
        if (ctx == null) return Collections.emptyMap();
        return ComponentHubLogic.parseSkippedVersions(prefs(ctx).getString(KEY_SKIPPED_UPDATE_VERSIONS, ""));
    }

    public static void setSkippedUpdateVersions(Context ctx, Map<String, String> map) {
        if (ctx == null) return;
        String wire = ComponentHubLogic.serializeSkippedVersions(map);
        synchronized (SKIP_VERSIONS_LOCK) {
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static void skipUpdateVersion(Context ctx, String id, String verKey) {
        if (ctx == null) return;
        synchronized (SKIP_VERSIONS_LOCK) {
            Map<String, String> next = ComponentHubLogic.withSkipped(getSkippedUpdateVersions(ctx), id, verKey);
            String wire = ComponentHubLogic.serializeSkippedVersions(next);
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static void unskipUpdateVersion(Context ctx, String id) {
        if (ctx == null) return;
        synchronized (SKIP_VERSIONS_LOCK) {
            Map<String, String> next = ComponentHubLogic.withoutSkipped(getSkippedUpdateVersions(ctx), id);
            String wire = ComponentHubLogic.serializeSkippedVersions(next);
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static String getDismissedHomeUpdateFingerprint(Context ctx) {
        if (ctx == null) return "";
        String raw = prefs(ctx).getString(KEY_DISMISSED_HOME_UPDATE_FP, "");
        return raw != null ? raw.trim() : "";
    }

    public static void setDismissedHomeUpdateFingerprint(Context ctx, String fp) {
        if (ctx == null) return;
        String clean = fp != null ? fp.trim() : "";
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (clean.isEmpty()) ed.remove(KEY_DISMISSED_HOME_UPDATE_FP);
        else ed.putString(KEY_DISMISSED_HOME_UPDATE_FP, clean);
        ed.apply();
    }
}
