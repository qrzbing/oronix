package today.honkai.oronix;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class Distro {
    static final String PREFS = "oronix_prefs";
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_BINDS = "binds";
    static final String KEY_LANG = "lang";
    static final String KEY_APP_LANG = "app_lang";
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    static final String KEY_THEME = "theme";
    static final String KEY_COMPAT_GLYCIN = "compat_glycin";
    static final String KEY_COMPAT_SANDBOX = "compat_sandbox";
    static final String KEY_CUSTOM_MIRRORS = "custom_mirrors";
    static final String KEY_EXTRA_CACHES = "nix_extra_caches";
    static final String KEY_CUSTOM_SOURCES = "nix_custom_sources";
    static final String KEY_LAST_STORE_SOURCE = "store_last_source";
    static final String KEY_SYNC_MIRRORS = "sync_mirrors";
    static final String KEY_USER_AGENT = "user_agent";
    static final String KEY_BUILD_WHITELIST = "nix_build_whitelist";
    static final String KEY_HOST_TURNIP_PENDING = "host_turnip_pending_sha";
    static final String KEY_HOST_TURNIP_BLOCKED = "host_turnip_blocked_sha";
    static final String KEY_HOST_TURNIP_ERR = "host_turnip_err";
    static final String KEY_TURNIP_META_PREFIX = "turnip_meta_";
    static final String KEY_GITHUB_MIRROR = "github_mirror";
    static final String KEY_GITHUB_MIRROR_MODE = "github_mirror_mode";
    static final String KEY_STATUS_BAR_MODE = "wayland_status_bar";
    static final String KEY_CUTOUT_MAX_DP = "wayland_cutout_max_dp";
    static final String KEY_IME_MODE = "wayland_ime_mode";
    static final String KEY_BACK_MODE = "wayland_back_mode";
    static final String KEY_TURNIP_HINT_DISMISSED = "turnip_hint_dismissed";
    static final String KEY_STORAGE_HINT_DISMISSED = "storage_hint_dismissed";

    static final String ID_NIX = "nix";
    static final String THEME_SYSTEM = "system";
    static final String THEME_LIGHT = "light";
    static final String THEME_DARK = "dark";

    static final String OPENGL_DRIVER_LINK = "/run/opengl-driver";
    static final String OPENGL_DRIVER_STATE = "/root/.local/state/oronix/opengl-driver";
    static final String RUNTIME_STATE = "/root/.local/state/oronix/runtime";
    static final String NIX_LD_BIN = RUNTIME_STATE + "/libexec/nix-ld";
    static final String NIX_LD_DIR = RUNTIME_STATE + "/share/nix-ld";
    static final String NIX_LD_LINK = "/run/current-system/sw/share/nix-ld";
    static final String DEFAULT_VK_ICD = OPENGL_DRIVER_LINK + "/share/vulkan/icd.d/freedreno_icd.aarch64.json";
    static final String DEFAULT_VK_ICD_MARKER = OPENGL_DRIVER_LINK + "/share/vulkan/icd.d/" + TurnipLogic.ORONIX_TURNIP_MARKER_NAME;
    static final String FALLBACK_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    static final String EGL_MESA_VENDOR = OPENGL_DRIVER_LINK + "/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = OPENGL_DRIVER_LINK + "/lib/dri";
    static final String DEFAULT_FONTS_BIND = "/system/fonts:/usr/share/fonts/android";
    static final String DEFAULT_FONTS_CONF = "/etc/fonts/oronix-fonts.conf";
    static final String STATE_FONTS_CONF = "/root/.local/state/oronix/fonts.conf";
    static final String MIRROR_TUNA = MirrorLogic.ID_TUNA;

    static final Object NIX_LOCK = new Object();
    static final AtomicLong TMP_SEQ = new AtomicLong();

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String defaultMirrorId() {
        return I18n.isChinese() ? MIRROR_TUNA : MirrorLogic.ID_OFFICIAL;
    }
    static String getMirror(Context ctx) { return prefs(ctx).getString(KEY_MIRROR, defaultMirrorId()); }
    static String getProxy(Context ctx) { return prefs(ctx).getString(KEY_PROXY, "").trim(); }
    static String getLang(Context ctx) { return DesktopLogic.sanitizeLang(prefs(ctx).getString(KEY_LANG, "")); }
    static String getAppLang(Context ctx) { return I18n.normalizeConfiguredTag(prefs(ctx).getString(KEY_APP_LANG, "")); }
    static String getVkIcd(Context ctx) { return prefs(ctx).getString(KEY_VK_ICD, "").trim(); }
    static boolean isZinkEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ZINK, true); }
    static String getTheme(Context ctx) { return prefs(ctx).getString(KEY_THEME, THEME_SYSTEM); }
    static boolean isCompatGlycin(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_GLYCIN, true); }
    static boolean isCompatSandbox(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_SANDBOX, true); }
    static boolean isSyncMirrorsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SYNC_MIRRORS, true); }
    static String getCustomUserAgent(Context ctx) {
        return MirrorLogic.sanitizeHeaderValue(prefs(ctx).getString(KEY_USER_AGENT, ""));
    }
    static String getGithubMirrorMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return GithubMirrorPolicy.migrateGithubMirrorMode(
            sp.contains(KEY_GITHUB_MIRROR_MODE),
            sp.getString(KEY_GITHUB_MIRROR_MODE, ""),
            sp.contains(KEY_GITHUB_MIRROR),
            sp.getString(KEY_GITHUB_MIRROR, null));
    }

    static String getGithubCustomMirror(Context ctx) {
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

    static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl, String effectiveProxy) {
        return GithubMirrorPolicy.buildGithubCandidateUrls(
            targetUrl, getGithubMirrorMode(ctx), getGithubCustomMirror(ctx),
            I18n.isChinese(), effectiveProxy,
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
    }

    static String githubMirrorSummaryLabel(Context ctx, String effectiveProxy) {
        String mode = getGithubMirrorMode(ctx);
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) return I18n.t(S.main_net_mirrored);
        if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) return I18n.t(S.main_net_direct);
        return GithubMirrorPolicy.shouldPreferCnMirror(mode, I18n.isChinese(), effectiveProxy)
            ? I18n.t(S.main_net_auto_mirror)
            : I18n.t(S.main_net_auto_direct);
    }
    static String getStatusBarMode(Context ctx) {
        return DesktopLogic.normalizeStatusBarMode(prefs(ctx).getString(KEY_STATUS_BAR_MODE, DesktopLogic.STATUS_BAR_LANDSCAPE));
    }
    static int getCutoutMaxDp(Context ctx) {
        return DesktopLogic.normalizeCutoutMaxDp(prefs(ctx).getInt(KEY_CUTOUT_MAX_DP, 0));
    }
    static String getImeMode(Context ctx) {
        return DesktopLogic.normalizeImeMode(prefs(ctx).getString(KEY_IME_MODE, DesktopLogic.IME_MODE_RESIZE));
    }
    static String getBackMode(Context ctx) {
        return DesktopLogic.normalizeBackMode(prefs(ctx).getString(KEY_BACK_MODE, DesktopLogic.BACK_MODE_ESC));
    }
    static boolean isTurnipHintDismissed(Context ctx) {
        return prefs(ctx).getBoolean(KEY_TURNIP_HINT_DISMISSED, false);
    }
    static boolean isStorageHintDismissed(Context ctx) {
        return prefs(ctx).getBoolean(KEY_STORAGE_HINT_DISMISSED, false);
    }

    static void setMirror(Context ctx, String v) { prefs(ctx).edit().putString(KEY_MIRROR, v).apply(); }
    static void setProxy(Context ctx, String v) { prefs(ctx).edit().putString(KEY_PROXY, v != null ? v.trim() : "").apply(); }
    static void setBindsRaw(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BINDS, v != null ? v : "").apply(); }
    static void setLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_LANG, DesktopLogic.sanitizeLang(v)).apply(); }
    static void setAppLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_APP_LANG, I18n.normalizeConfiguredTag(v)).apply(); }
    static void setVkIcd(Context ctx, String v) { prefs(ctx).edit().putString(KEY_VK_ICD, v != null ? v.trim() : "").apply(); }
    static void setZinkEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_ZINK, v).apply(); }
    static void setTheme(Context ctx, String v) { prefs(ctx).edit().putString(KEY_THEME, v).apply(); }
    static void setCompatGlycin(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_GLYCIN, v).apply(); }
    static void setCompatSandbox(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_SANDBOX, v).apply(); }
    static void setSyncMirrorsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SYNC_MIRRORS, v).apply(); }
    static void setCustomUserAgent(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_USER_AGENT, MirrorLogic.sanitizeHeaderValue(v)).apply();
    }
    static void setGithubMirrorConfig(Context ctx, String mode, String customUrl) {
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
    static void setStatusBarMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_STATUS_BAR_MODE, DesktopLogic.normalizeStatusBarMode(v)).apply();
    }
    static void setCutoutMaxDp(Context ctx, int dp) {
        prefs(ctx).edit().putInt(KEY_CUTOUT_MAX_DP, DesktopLogic.normalizeCutoutMaxDp(dp)).apply();
    }
    static void setImeMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_IME_MODE, DesktopLogic.normalizeImeMode(v)).apply();
    }
    static void setBackMode(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_BACK_MODE, DesktopLogic.normalizeBackMode(v)).apply();
    }
    static void setTurnipHintDismissed(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_TURNIP_HINT_DISMISSED, v).apply();
    }
    static void setStorageHintDismissed(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_STORAGE_HINT_DISMISSED, v).apply();
    }

    /* TOUCH MODE, TRACKPAD, MODIFIER RAIL & MMB */
    static final String TOUCH_MODE_DIRECT = "direct";
    static final String TOUCH_MODE_TRACKPAD = "trackpad";
    static final String KEY_TOUCH_MODE = "wayland_touch_mode";
    static final String KEY_TRACKPAD_SENSITIVITY = "wayland_trackpad_sensitivity";
    static final String KEY_TRACKPAD_NATURAL_SCROLL = "wayland_trackpad_natural_scroll";
    static final String KEY_TRACKPAD_TAP_CLICK = "wayland_trackpad_tap_click";
    static final String KEY_MOD_RAIL_ENABLED = "wayland_mod_rail_enabled";
    static final String KEY_MOD_RAIL_RIGHT = "wayland_mod_rail_right";
    static final String KEY_MOD_RAIL_Y = "wayland_mod_rail_y";
    static final String KEY_THREE_FINGER_MMB = "wayland_three_finger_mmb";

    static String getTouchMode(Context ctx) {
        String raw = prefs(ctx).getString(KEY_TOUCH_MODE, TOUCH_MODE_DIRECT);
        return TOUCH_MODE_TRACKPAD.equals(raw) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
    }
    static void setTouchMode(Context ctx, String mode) {
        String norm = TOUCH_MODE_TRACKPAD.equals(mode) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
        prefs(ctx).edit().putString(KEY_TOUCH_MODE, norm).apply();
    }
    static boolean isTrackpadMode(Context ctx) {
        return TOUCH_MODE_TRACKPAD.equals(getTouchMode(ctx));
    }
    static void setTrackpadMode(Context ctx, boolean trackpad) {
        setTouchMode(ctx, trackpad ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT);
    }
    static float clampTrackpadSensitivity(float v) {
        return Float.isFinite(v) ? Math.max(0.5f, Math.min(2.5f, v)) : 1.0f;
    }
    static float getTrackpadSensitivity(Context ctx) {
        return clampTrackpadSensitivity(prefs(ctx).getFloat(KEY_TRACKPAD_SENSITIVITY, 1.0f));
    }
    static void setTrackpadSensitivity(Context ctx, float v) {
        prefs(ctx).edit().putFloat(KEY_TRACKPAD_SENSITIVITY, clampTrackpadSensitivity(v)).apply();
    }
    static boolean isTrackpadNaturalScroll(Context ctx) {
        return prefs(ctx).getBoolean(KEY_TRACKPAD_NATURAL_SCROLL, true);
    }
    static void setTrackpadNaturalScroll(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_TRACKPAD_NATURAL_SCROLL, v).apply();
    }
    static boolean isTrackpadTapClick(Context ctx) {
        return prefs(ctx).getBoolean(KEY_TRACKPAD_TAP_CLICK, true);
    }
    static void setTrackpadTapClick(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_TRACKPAD_TAP_CLICK, v).apply();
    }
    static String inputControlsSummary(Context ctx) {
        String mode = isTrackpadMode(ctx)
            ? I18n.t(S.distro_touch_mode_trackpad)
            : I18n.t(S.distro_touch_mode_direct);
        if (isModRailEnabled(ctx)) {
            return mode + " · " + I18n.t(S.distro_input_rail_short);
        }
        if (isThreeFingerMmbEnabled(ctx)) {
            return mode + " · " + I18n.t(S.distro_input_3f_mmb_short);
        }
        return mode;
    }

    static boolean isModRailEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_MOD_RAIL_ENABLED, false);
    }
    static void setModRailEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_ENABLED, v).apply();
    }
    static boolean isModRailRight(Context ctx) {
        return prefs(ctx).getBoolean(KEY_MOD_RAIL_RIGHT, false);
    }
    static void setModRailRight(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_RIGHT, v).apply();
    }
    static float getModRailY(Context ctx) {
        float y = prefs(ctx).getFloat(KEY_MOD_RAIL_Y, 0.5f);
        return Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
    }
    static void setModRailY(Context ctx, float y) {
        float clamped = Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
        prefs(ctx).edit().putFloat(KEY_MOD_RAIL_Y, clamped).apply();
    }
    static boolean isThreeFingerMmbEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_THREE_FINGER_MMB, false);
    }
    static void setThreeFingerMmbEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_THREE_FINGER_MMB, v).apply();
    }

    /* GAMEPAD BRIDGE */
    static final String KEY_GAMEPAD_ENABLED = "gamepad_enabled";
    static final String KEY_GAMEPAD_RUMBLE_ENABLED = "gamepad_rumble_enabled";

    static boolean isGamepadEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_GAMEPAD_ENABLED, true);
    }
    static void setGamepadEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_GAMEPAD_ENABLED, v).apply();
    }
    static boolean isGamepadRumbleEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, true);
    }
    static void setGamepadRumbleEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, v).apply();
    }
    static String gamepadSummary(Context ctx) {
        if (!isGamepadEnabled(ctx)) return I18n.t(S.common_disabled);
        int count = GamepadServer.listDevices().size();
        if (count > 0) {
            return I18n.p(S.setsec_gamepad_connected_one, S.setsec_gamepad_connected_other, count);
        }
        return I18n.t(S.common_enabled);
    }

    /* EXTERNAL DISPLAY */
    static final String EXT_RES_AUTO = ExternalDisplayLogic.MODE_AUTO;
    static final String EXT_RES_NATIVE_1X = ExternalDisplayLogic.MODE_NATIVE_1X;
    static final String EXT_RES_NATIVE_2X = ExternalDisplayLogic.MODE_NATIVE_2X;
    static final String EXT_RES_1080P_FIT = ExternalDisplayLogic.MODE_1080P_FIT;
    static final String EXT_RES_720P_FIT = ExternalDisplayLogic.MODE_720P_FIT;
    static final String KEY_EXT_AUTO_PROJECT = "ext_display_auto_project";
    static final String KEY_EXT_RESOLUTION = "ext_display_resolution";
    static final String KEY_EXT_OLED_DIM = "ext_display_oled_dim";
    static final String EXT_DOCK_BOTTOM = ExternalDisplayLogic.DOCK_POS_BOTTOM;
    static final String EXT_DOCK_TOP = ExternalDisplayLogic.DOCK_POS_TOP;
    static final String EXT_DOCK_LEFT = ExternalDisplayLogic.DOCK_POS_LEFT;
    static final String EXT_DOCK_RIGHT = ExternalDisplayLogic.DOCK_POS_RIGHT;
    static final String KEY_EXT_DOCK_POS = "ext_display_dock_pos";
    static final String EXT_HW_KBD_DIRECT = ExternalDisplayLogic.HW_KBD_DIRECT;
    static final String EXT_HW_KBD_ANDROID_IME = ExternalDisplayLogic.HW_KBD_ANDROID_IME;
    static final String KEY_EXT_HW_KBD_MODE = "ext_display_hw_kbd_mode";
    static final String EXT_FILE_DIALOG_LINUX = ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE;
    static final String EXT_FILE_DIALOG_ANDROID = ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF;
    static final String KEY_EXT_FILE_DIALOG = "ext_display_file_dialog";
    static final String KEY_EXT_TABLET_MODE = "ext_tablet_mode";
    static final String KEY_EXT_TABLET_PROPORTIONS = "ext_tablet_proportions";
    static final String KEY_EXT_TABLET_AREA_SCALE = "ext_tablet_area_scale";
    static final String KEY_EXT_TABLET_CURSOR_STYLE = "ext_tablet_cursor_style";
    static final String KEY_EXT_TABLET_LEFT_HANDED = "ext_tablet_left_handed";
    static final String KEY_EXT_TABLET_HIDE_DOCK = "ext_tablet_hide_dock";
    static final String KEY_EXT_STYLUS_SEEN = "ext_stylus_seen";

    static boolean isExtAutoProjectEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_AUTO_PROJECT, false);
    }
    static void setExtAutoProjectEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_AUTO_PROJECT, v).apply();
    }
    static String normalizeExtResolution(String raw) {
        return ExternalDisplayLogic.normalizeResMode(raw);
    }
    static String getExtResolution(Context ctx) {
        return normalizeExtResolution(prefs(ctx).getString(KEY_EXT_RESOLUTION, EXT_RES_AUTO));
    }
    static void setExtResolution(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_RESOLUTION, normalizeExtResolution(mode)).apply();
    }
    static boolean isExtOledDimEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_OLED_DIM, false);
    }
    static void setExtOledDimEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_OLED_DIM, v).apply();
    }
    static String normalizeExtDockPos(String raw) {
        return ExternalDisplayLogic.normalizeDockPos(raw);
    }
    static String getExtDockPos(Context ctx) {
        return normalizeExtDockPos(prefs(ctx).getString(KEY_EXT_DOCK_POS, EXT_DOCK_BOTTOM));
    }
    static void setExtDockPos(Context ctx, String pos) {
        prefs(ctx).edit().putString(KEY_EXT_DOCK_POS, normalizeExtDockPos(pos)).apply();
    }
    static String normalizeExtHwKbdMode(String raw) {
        return ExternalDisplayLogic.normalizeHwKbdMode(raw);
    }
    static String getExtHwKbdMode(Context ctx) {
        return normalizeExtHwKbdMode(prefs(ctx).getString(KEY_EXT_HW_KBD_MODE, EXT_HW_KBD_DIRECT));
    }
    static void setExtHwKbdMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_HW_KBD_MODE, normalizeExtHwKbdMode(mode)).apply();
    }
    static String getExtFileDialogMode(Context ctx) {
        return ExternalDisplayLogic.normalizeFileDialogMode(
            prefs(ctx).getString(KEY_EXT_FILE_DIALOG, EXT_FILE_DIALOG_LINUX));
    }
    static void setExtFileDialogMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_FILE_DIALOG,
            ExternalDisplayLogic.normalizeFileDialogMode(mode)).apply();
    }
    static String getExtTabletMode(Context ctx) {
        return GraphicsTabletLogic.normalizeMode(
            prefs(ctx).getString(KEY_EXT_TABLET_MODE, GraphicsTabletLogic.DEFAULT_MODE));
    }
    static void setExtTabletMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_EXT_TABLET_MODE,
            GraphicsTabletLogic.normalizeMode(mode)).apply();
    }
    static boolean isExtTabletForceProportions(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_PROPORTIONS, GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS);
    }
    static void setExtTabletForceProportions(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_PROPORTIONS, v).apply();
    }
    static float getExtTabletAreaScale(Context ctx) {
        return GraphicsTabletLogic.clampAreaScale(
            prefs(ctx).getFloat(KEY_EXT_TABLET_AREA_SCALE, GraphicsTabletLogic.DEFAULT_AREA_SCALE));
    }
    static void setExtTabletAreaScale(Context ctx, float scale) {
        prefs(ctx).edit().putFloat(KEY_EXT_TABLET_AREA_SCALE,
            GraphicsTabletLogic.clampAreaScale(scale)).apply();
    }
    static String getExtTabletCursorStyle(Context ctx) {
        return GraphicsTabletLogic.normalizeCursorStyle(
            prefs(ctx).getString(KEY_EXT_TABLET_CURSOR_STYLE, GraphicsTabletLogic.DEFAULT_CURSOR_STYLE));
    }
    static void setExtTabletCursorStyle(Context ctx, String style) {
        prefs(ctx).edit().putString(KEY_EXT_TABLET_CURSOR_STYLE,
            GraphicsTabletLogic.normalizeCursorStyle(style)).apply();
    }
    static boolean isExtTabletLeftHanded(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_LEFT_HANDED, GraphicsTabletLogic.DEFAULT_LEFT_HANDED);
    }
    static void setExtTabletLeftHanded(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_LEFT_HANDED, v).apply();
    }
    static boolean isExtTabletHideDockInPenOnly(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_TABLET_HIDE_DOCK, GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY);
    }
    static void setExtTabletHideDockInPenOnly(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_EXT_TABLET_HIDE_DOCK, v).apply();
    }
    static boolean hasExtStylusBeenSeen(Context ctx) {
        return prefs(ctx).getBoolean(KEY_EXT_STYLUS_SEEN, false);
    }
    static void markExtStylusSeen(Context ctx) {
        if (!hasExtStylusBeenSeen(ctx)) {
            prefs(ctx).edit().putBoolean(KEY_EXT_STYLUS_SEEN, true).apply();
        }
    }

    /* AUDIO OUTPUT ROUTING */
    static final String KEY_AUDIO_OUT_MODE = "audio_out_mode";
    static final String KEY_AUDIO_OUT_KEY = "audio_out_key";
    static final String KEY_AUDIO_OUT_TYPE = "audio_out_type";
    static final String KEY_AUDIO_OUT_LABEL = "audio_out_label";

    static AudioOutputLogic.SavedPreference getAudioOutputPref(Context ctx) {
        if (ctx == null) return AudioOutputLogic.SavedPreference.auto();
        SharedPreferences sp = prefs(ctx);
        return AudioOutputLogic.SavedPreference.of(
            sp.getString(KEY_AUDIO_OUT_MODE, AudioOutputLogic.DEFAULT_MODE),
            sp.getString(KEY_AUDIO_OUT_KEY, ""),
            sp.getInt(KEY_AUDIO_OUT_TYPE, AudioOutputLogic.TYPE_UNKNOWN),
            sp.getString(KEY_AUDIO_OUT_LABEL, ""));
    }

    static void setAudioOutputPref(Context ctx, AudioOutputLogic.SavedPreference pref) {
        if (ctx == null) return;
        AudioOutputLogic.SavedPreference p = (pref != null && !pref.isAuto())
            ? pref : AudioOutputLogic.SavedPreference.auto();
        prefs(ctx).edit()
            .putString(KEY_AUDIO_OUT_MODE, p.mode)
            .putString(KEY_AUDIO_OUT_KEY, p.deviceKey)
            .putInt(KEY_AUDIO_OUT_TYPE, p.deviceType)
            .putString(KEY_AUDIO_OUT_LABEL, p.deviceLabel)
            .apply();
    }

    static boolean hasAllFilesAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean usesExternalStorageBinds(Context ctx, Instance instOrNull) {
        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (instOrNull != null) {
            return DesktopLogic.usesExternalStorageBind(instOrNull.effectiveBinds(ctx), extRoot);
        }
        if (DesktopLogic.usesExternalStorageBind(parseBinds(getBindsRaw(ctx)), extRoot)) return true;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (DesktopLogic.usesExternalStorageBind(inst.effectiveBinds(ctx), extRoot)) return true;
        }
        return false;
    }

    static void openAllFilesAccessSettings(Activity act, int legacyReqCode) {
        if (act == null) return;
        String pkg = act.getPackageName();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + pkg)));
                return;
            } catch (Throwable ignored) {}
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                Toast.makeText(act, I18n.t(S.distro_storage_perm_hint), Toast.LENGTH_LONG).show();
                return;
            } catch (Throwable ignored) {}
        } else if (!hasAllFilesAccess(act)) {
            act.requestPermissions(new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, legacyReqCode);
            return;
        }
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg)));
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.distro_storage_perm_open_failed), Toast.LENGTH_LONG).show();
        }
    }

    static Set<String> getBuildWhitelist(Context ctx) {
        Set<String> raw = prefs(ctx).getStringSet(KEY_BUILD_WHITELIST, null);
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
        prefs(ctx).edit().putStringSet(KEY_BUILD_WHITELIST, clean).apply();
    }

    static String defaultUserAgent() {
        return MirrorLogic.DEFAULT_USER_AGENT;
    }

    static String effectiveUserAgent(Context ctx) {
        String custom = ctx != null ? getCustomUserAgent(ctx) : "";
        return !custom.isEmpty() ? custom : defaultUserAgent();
    }

    static List<MirrorLogic.MirrorSpec> getCustomMirrors(Context ctx) {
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

    static void saveCustomMirrors(Context ctx, List<MirrorLogic.MirrorSpec> list) {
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

    static List<MirrorLogic.ExtraCacheSpec> getExtraCaches(Context ctx) {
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

    static void saveExtraCaches(Context ctx, List<MirrorLogic.ExtraCacheSpec> list) {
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

    static List<NixStoreLogic.SourceSpec> getCustomSources(Context ctx) {
        String raw = prefs(ctx).getString(KEY_CUSTOM_SOURCES, "");
        return NixStoreLogic.parseCustomSourcesJson(raw);
    }

    static void saveCustomSources(Context ctx, List<NixStoreLogic.SourceSpec> list) {
        prefs(ctx).edit().putString(KEY_CUSTOM_SOURCES, NixStoreLogic.serializeCustomSourcesJson(list)).apply();
    }

    static void clearSourceCacheRefs(Context ctx, String cacheId) {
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
        return prefs(ctx).getString(KEY_LAST_STORE_SOURCE, NixStoreLogic.DEFAULT_SOURCE_ID);
    }

    static void setLastStoreSource(Context ctx, String sourceId) {
        String sid = NixStoreLogic.isValidSourceId(sourceId) ? sourceId : NixStoreLogic.DEFAULT_SOURCE_ID;
        prefs(ctx).edit().putString(KEY_LAST_STORE_SOURCE, sid).apply();
    }

    static String sourcesSummary(Context ctx) {
        int b = NixStoreLogic.builtinSources().size();
        int n = getCustomSources(ctx).size();
        if (n == 0) {
            StringBuilder sb = new StringBuilder();
            for (NixStoreLogic.SourceSpec s : NixStoreLogic.builtinSources()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(s.name);
            }
            return sb.toString();
        }
        return I18n.t(S.distro_sources_summary, b, n);
    }

    static boolean hasEnabledExtraCache(Context ctx) {
        for (MirrorLogic.ExtraCacheSpec c : getExtraCaches(ctx)) {
            if (c.enabled && !c.url.isEmpty()) return true;
        }
        return false;
    }

    static int countManualMirrorInstances(Context ctx) {
        int n = 0;
        for (Instance inst : InstanceStore.list(ctx)) {
            if (MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) n++;
        }
        return n;
    }

    static MirrorLogic.MirrorSpec activeMirror(Context ctx) {
        return MirrorLogic.find(getCustomMirrors(ctx), getMirror(ctx));
    }

    static MirrorLogic.MirrorSpec effectiveMirror(Context ctx, Instance inst) {
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()
                && !MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) {
            return MirrorLogic.find(getCustomMirrors(ctx), inst.mirrorId);
        }
        return activeMirror(ctx);
    }

    static boolean isManualMirror(Context ctx, Instance inst) {
        if (inst != null && MirrorLogic.MIRROR_MANUAL.equals(inst.mirrorId)) return true;
        if (inst != null && inst.mirrorId != null && !inst.mirrorId.isEmpty()) return false;
        return !isSyncMirrorsEnabled(ctx);
    }

    static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard\n"
            + DEFAULT_FONTS_BIND;
    }

    static String getBindsRaw(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp.contains(KEY_BINDS) ? sp.getString(KEY_BINDS, "") : defaultBinds();
    }

    static String[] parseBinds(String raw) {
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

    static String mirrorLabel(Context ctx) {
        return MirrorLogic.displayName(activeMirror(ctx));
    }

    static String appLangLabel(Context ctx) {
        String cfg = getAppLang(ctx);
        I18n.LangInfo cur = I18n.findLanguage(I18n.effectiveTag());
        String curName = cur != null ? cur.nativeName : I18n.effectiveTag();
        return cfg.isEmpty() ? I18n.t(S.settings_app_lang_system_summary, curName) : curName;
    }

    static String themeLabel(String t) {
        if (THEME_LIGHT.equals(t)) return I18n.t(S.distro_theme_light);
        if (THEME_DARK.equals(t)) return I18n.t(S.distro_theme_dark);
        return I18n.t(S.common_follow_system);
    }

    static String statusBarModeLabel(String mode) {
        String m = DesktopLogic.normalizeStatusBarMode(mode);
        if (DesktopLogic.STATUS_BAR_SHOW.equals(m)) return I18n.t(S.distro_status_bar_show);
        if (DesktopLogic.STATUS_BAR_HIDE.equals(m)) return I18n.t(S.distro_status_bar_hide);
        return I18n.t(S.distro_status_bar_landscape);
    }

    static String cutoutMaxDpLabel(int dp) {
        int v = DesktopLogic.normalizeCutoutMaxDp(dp);
        if (v == DesktopLogic.CUTOUT_IGNORE_ALL) return I18n.t(S.distro_cutout_ignore_all);
        if (v == 0) return I18n.t(S.distro_cutout_avoid);
        return I18n.t(S.distro_cutout_max_dp, v);
    }

    static String imeModeLabel(String mode) {
        return DesktopLogic.isImeOverlay(DesktopLogic.normalizeImeMode(mode))
            ? I18n.t(S.distro_ime_overlay) : I18n.t(S.distro_ime_resize);
    }

    static String backModeLabel(String mode) {
        String m = DesktopLogic.normalizeBackMode(mode);
        if (DesktopLogic.BACK_MODE_NAV_BACK.equals(m)) return I18n.t(S.distro_back_nav_back);
        if (DesktopLogic.BACK_MODE_BACKGROUND.equals(m)) return I18n.t(S.distro_back_background);
        if (DesktopLogic.BACK_MODE_DOUBLE_CLOSE.equals(m)) return I18n.t(S.distro_back_double_close);
        if (DesktopLogic.BACK_MODE_IGNORE.equals(m)) return I18n.t(S.distro_back_ignore);
        return I18n.t(S.distro_back_esc);
    }

    static String deviceAbi() {
        for (String abi : Build.SUPPORTED_64_BIT_ABIS) {
            if ("arm64-v8a".equals(abi) || "x86_64".equals(abi)) return abi;
        }
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown";
    }

    static boolean isSupportedAbi() {
        String abi = deviceAbi();
        return "arm64-v8a".equals(abi) || "x86_64".equals(abi);
    }

    static File imagesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "images");
    }

    /* Stage-0 bootstrap uses the frozen Alpine minirootfs tarball (kept under alpine.tar.gz for cache reuse). */
    static File cachedBootstrapTar(Context ctx) {
        return new File(imagesDir(ctx), "alpine.tar.gz");
    }

    static File sharedNixDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "nix");
        AppCatalog.setSharedNixDir(dir);
        return dir;
    }

    static File sharedSshDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "shared_ssh");
    }

    private static boolean ensurePrivateDirNoFollow(File dir, int mode) {
        if (dir == null) return false;
        try {
            StructStat st = null;
            try {
                st = Os.lstat(dir.getPath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return false;
            }
            if (st == null) {
                File parent = dir.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                try {
                    Os.mkdir(dir.getPath(), mode);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EEXIST) return false;
                }
                st = Os.lstat(dir.getPath());
            }
            if (st == null || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return false;
            }
            Os.chmod(dir.getPath(), mode);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean ensureSafeSubdir(File dir, String rootPrefix, int mode) {
        try {
            StructStat st = null;
            try {
                st = Os.lstat(dir.getPath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return false;
            }
            if (st == null) {
                try {
                    Os.mkdir(dir.getPath(), mode);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EEXIST) return false;
                }
                st = Os.lstat(dir.getPath());
            }
            if (st == null || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return false;
            }
            return dir.getCanonicalPath().startsWith(rootPrefix);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean ensureGuestSshMountpoint(File rootfs, String effHome) {
        if (rootfs == null || !rootfs.isDirectory()) return false;
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return false;
        }
        String[] segs = effHome.substring(1).split("/");
        if (segs.length == 0) return false;
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        try {
            String canonRoot = rootfs.getCanonicalPath();
            String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + "/");
            File cur = rootfs;
            for (String seg : segs) {
                cur = new File(cur, seg);
                if (!ensureSafeSubdir(cur, rootPrefix, 0755)) return false;
            }
            File sshDir = new File(cur, ".ssh");
            if (!ensureSafeSubdir(sshDir, rootPrefix, 0700)) return false;
            Os.chmod(sshDir.getPath(), 0700);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static String sharedSshBindSpec(Context ctx, Instance inst) {
        if (ctx == null || inst == null || !inst.sharedSsh) return null;
        String effHome = inst.effectiveHome();
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return null;
        }
        File dir = sharedSshDir(ctx);
        if (!ensurePrivateDirNoFollow(dir, 0700)) return null;
        if (!ensureGuestSshMountpoint(inst.rootfsDir(), effHome)) return null;
        return dir.getAbsolutePath() + ":" + effHome + "/.ssh";
    }

    static File hostTurnipDir(Context ctx) { return TurnipStore.hostTurnipDir(ctx); }
    static File hostTurnipFile(Context ctx) { return TurnipStore.hostTurnipFile(ctx); }

    static final class TurnipMeta {
        final String repo;
        final String tag;
        final String asset;
        final String variant;
        final String label;
        final String sha;

        TurnipMeta(String repo, String tag, String asset, String variant, String label, String sha) {
            this.repo = repo != null ? repo : "";
            this.tag = tag != null ? tag : "";
            this.asset = asset != null ? asset : "";
            this.variant = variant != null ? variant : "";
            this.label = label != null ? label : "";
            this.sha = sha != null ? sha : "";
        }

        String displayName() {
            if (!tag.isEmpty()) return variant.isEmpty() ? tag : (tag + " · " + variant);
            return label;
        }

        TurnipMeta withSha(String newSha) {
            return new TurnipMeta(repo, tag, asset, variant, label, newSha);
        }
    }

    static TurnipMeta getHostTurnipMeta(Context ctx) { return TurnipStore.getHostTurnipMeta(ctx); }
    static TurnipMeta getHostTurnipMeta(Context ctx, File f) { return TurnipStore.getHostTurnipMeta(ctx, f); }
    static String hostTurnipSummary(File f) { return TurnipStore.hostTurnipSummary(f); }
    static String hostTurnipSummaryWithMeta(Context ctx) { return TurnipStore.hostTurnipSummaryWithMeta(ctx); }
    static void importHostTurnipStream(Context ctx, InputStream in, String fallbackLabel) throws IOException { TurnipStore.importHostTurnipStream(ctx, in, fallbackLabel); }
    static void importHostTurnipZip(Context ctx, File zipFile, TurnipMeta meta) throws IOException { TurnipStore.importHostTurnipZip(ctx, zipFile, meta); }
    static void removeHostTurnip(Context ctx) { TurnipStore.removeHostTurnip(ctx); }
    static void resetHostTurnipBreaker(Context ctx) { TurnipStore.resetHostTurnipBreaker(ctx); }
    static String hostTurnipBlockedError(Context ctx) { return TurnipStore.hostTurnipBlockedError(ctx); }

    static final class HostTurnipAttempt {
        final String path;
        final String sha;
        final boolean justTripped;

        HostTurnipAttempt(String path, String sha, boolean justTripped) {
            this.path = path;
            this.sha = sha;
            this.justTripped = justTripped;
        }
    }

    static HostTurnipAttempt beginHostTurnipLoad(Context ctx) { return TurnipStore.beginHostTurnipLoad(ctx); }
    static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) { TurnipStore.finishHostTurnipLoad(ctx, sha, loaded, err); }

    static boolean usesSharedNix(File rootfs) {
        return rootfs == null || !new File(rootfs, "nix/var/nix/db").isDirectory();
    }

    static String safeNixId(String id) {
        String s = InstanceStore.sanitizeId(id);
        return s.isEmpty() ? Integer.toHexString(id != null ? id.hashCode() : 0) : s;
    }

    static void ensureSharedNix(Context ctx) {
        Context app = ctx.getApplicationContext();
        File shared = sharedNixDir(app);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
            if (!new File(shared, "var/nix/db").isDirectory()) {
                File legacy = findLegacyPrivateNix(app);
                if (legacy != null) {
                    try {
                        if (shared.exists() && isDirEmpty(shared)) shared.delete();
                        if (!shared.exists()) {
                            Os.rename(legacy.getPath(), shared.getPath());
                            legacy.mkdirs();
                        }
                    } catch (Throwable ignored) {}
                }
            }
            new File(shared, "store").mkdirs();
            new File(shared, "var/nix/profiles/oronix").mkdirs();
            new File(shared, "var/nix/gcroots/oronix").mkdirs();
            } finally {
                exitNixLock();
            }
        }
    }

    private static File findLegacyPrivateNix(Context app) {
        File legacy = new File(app.getFilesDir(), "distros/nix/nix");
        if (new File(legacy, "var/nix/db").isDirectory()) return legacy;
        File[] children = InstanceStore.instancesRoot(app).listFiles();
        if (children != null) {
            for (File dir : children) {
                File cand = new File(dir, "nix");
                if (new File(cand, "var/nix/db").isDirectory()) return cand;
            }
        }
        return null;
    }

    static String sharedNixBindSpec(Context ctx, File rootfs) {
        if (!usesSharedNix(rootfs)) return null;
        File shared = sharedNixDir(ctx);
        if (rootfs != null) new File(rootfs, "nix").mkdirs();
        return shared.getAbsolutePath() + ":/nix";
    }

    static String[] withSharedNixBind(Context ctx, File rootfs, String[] base) {
        String nixBind = sharedNixBindSpec(ctx, rootfs);
        return DesktopLogic.mergeBinds(
            nixBind != null ? java.util.Collections.singletonList(nixBind) : null, base);
    }

    static void syncInstanceNixLinks(Context ctx, Instance inst) { GuestFsSync.syncInstanceNixLinks(ctx, inst); }

    static void pinSharedGcRoot(Context ctx, String name, String storePath) {
        if (name == null || name.isEmpty() || !NixStoreLogic.isValidStorePath(storePath)) return;
        File shared = sharedNixDir(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                replaceSymlink(new File(shared, "var/nix/gcroots/oronix/" + name), storePath);
            } finally {
                exitNixLock();
            }
        }
    }

    static void unpinSharedGcRoot(Context ctx, String name) {
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0) return;
        File shared = sharedNixDir(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                new File(shared, "var/nix/gcroots/oronix/" + name).delete();
            } finally {
                exitNixLock();
            }
        }
    }

    static void removeInstanceNixRoots(Context ctx, String instId) {
        if (instId == null || instId.isEmpty()) return;
        File shared = sharedNixDir(ctx);
        String safeId = safeNixId(instId);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                deleteRecursive(new File(shared, "var/nix/profiles/oronix/" + safeId));
                deleteRecursive(new File(shared, "var/nix/gcroots/oronix/" + safeId));
            } finally {
                exitNixLock();
            }
        }
    }

    static long sharedNixSizeBytes(Context ctx) {
        return dirSizeNoFollow(sharedNixDir(ctx));
    }

    static void collectGarbage(Context ctx, InstallListener listener) throws IOException {
        collectGarbageWithResult(ctx, null, listener);
    }

    private static final String FLAKE_TEMPLATE_MARKER = ".template-sha256";
    private static final String FLAKE_LOCK_MARKER = ".lock-sha256";
    private static final String FLAKE_APPLIED_MARKER = ".applied-flake-sha256";
    private static final String FLAKE_DISMISSED_MARKER = ".dismissed-template-sha256";

    static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) { return TurnipStore.hasBuiltInGuestTurnip(ctx, rootfs); }
    static TurnipLogic.InstalledGuestInfo readInstalledGuestTurnip(Context ctx, Instance inst) { return TurnipStore.readInstalledGuestTurnip(ctx, inst); }
    static int countInstancesWithGuestTurnip(Context ctx, List<Instance> instances) { return TurnipStore.countInstancesWithGuestTurnip(ctx, instances); }
    static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) { return TurnipStore.probeHostGpuState(ctx); }
    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) { return TurnipStore.probeGuestTurnipSource(ctx, inst); }
    static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) { return TurnipStore.classifyInstanceGpu(ctx, inst); }
    static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) { return TurnipStore.classifyGlobalGpu(ctx, instances); }

    /** Installs or upgrades an untouched flake.lock while preserving any user-edited lock file. */
    static void syncBundledFlakeLock(Context ctx, File flakeDir) {
        if (ctx == null || flakeDir == null) return;
        byte[] assetBytes = readAssetBytes(ctx, "nix/flake.lock");
        if (assetBytes == null) return;
        String assetSha = sha256Hex(assetBytes);
        if (assetSha.isEmpty()) return;
        File lockFile = new File(flakeDir, "flake.lock");
        File marker = new File(flakeDir, FLAKE_LOCK_MARKER);
        try {
            if (!lockFile.exists()) {
                flakeDir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(lockFile)) { out.write(assetBytes); }
                writeTextIfChanged(marker, assetSha + "\n");
                return;
            }
            if (isSymlink(lockFile)) return;
            String curSha = fileSha256(lockFile);
            String markerSha = readTrimmed(marker);
            if (curSha.equals(assetSha)) {
                writeTextIfChanged(marker, assetSha + "\n");
            } else if (MirrorLogic.isKnownFlakeLockSha(curSha, markerSha)) {
                try (FileOutputStream out = new FileOutputStream(lockFile)) { out.write(assetBytes); }
                writeTextIfChanged(marker, assetSha + "\n");
            }
        } catch (Throwable ignored) {}
    }

    static String readAssetFlakeShaAndSync(Context ctx, File flakeDir, boolean hasRuntime) {
        byte[] assetBytes = readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) return "";
        String assetSha = sha256Hex(assetBytes);
        File flakeFile = new File(flakeDir, "flake.nix");
        File marker = new File(flakeDir, FLAKE_TEMPLATE_MARKER);
        File applied = new File(flakeDir, FLAKE_APPLIED_MARKER);
        try {
            if (!flakeFile.exists()) {
                flakeDir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
                writeTextIfChanged(marker, assetSha + "\n");
                syncBundledFlakeLock(ctx, flakeDir);
                return assetSha;
            }
            String curSha = fileSha256(flakeFile);
            String markerSha = readTrimmed(marker);
            if (curSha.equals(assetSha)) {
                writeTextIfChanged(marker, assetSha + "\n");
            } else if (MirrorLogic.isKnownFlakeTemplateSha(curSha, markerSha)) {
                if (hasRuntime && !applied.exists()) writeTextIfChanged(applied, curSha + "\n");
                try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
                writeTextIfChanged(marker, assetSha + "\n");
            }
        } catch (Throwable ignored) {}
        syncBundledFlakeLock(ctx, flakeDir);
        return assetSha;
    }

    static boolean hasRuntimeGcRoot(Context ctx, String instanceId) {
        File f = new File(sharedNixDir(ctx), "var/nix/gcroots/oronix/" + safeNixId(instanceId) + "/runtime");
        return isSymlink(f) || f.exists();
    }

    static int checkFlakeTemplateStatus(Context ctx, Instance inst) {
        if (inst == null) return MirrorLogic.FLAKE_OK;
        File rootfs = inst.rootfsDir();
        if (!new File(rootfs, "usr/bin/nix").exists()) return MirrorLogic.FLAKE_OK;
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        boolean hasRuntime = hasRuntimeGcRoot(ctx, inst.id);
        String assetSha = readAssetFlakeShaAndSync(ctx, flakeDir, hasRuntime);
        String curSha = fileSha256(new File(flakeDir, "flake.nix"));
        String markerSha = readTrimmed(new File(flakeDir, FLAKE_TEMPLATE_MARKER));
        String appliedSha = readTrimmed(new File(flakeDir, FLAKE_APPLIED_MARKER));
        String dismissedSha = readTrimmed(new File(flakeDir, FLAKE_DISMISSED_MARKER));
        return MirrorLogic.classifyFlakeTemplate(curSha, assetSha, markerSha, appliedSha, dismissedSha, hasRuntime);
    }

    static void applyBundledFlakeTemplate(Context ctx, Instance inst) throws IOException {
        byte[] assetBytes = readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) throw new IOException(I18n.t(S.distro_err_read_flake));
        String assetSha = sha256Hex(assetBytes);
        File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
        flakeDir.mkdirs();
        File flakeFile = new File(flakeDir, "flake.nix");
        File applied = new File(flakeDir, FLAKE_APPLIED_MARKER);
        if (hasRuntimeGcRoot(ctx, inst.id) && !applied.exists() && flakeFile.isFile()) {
            String curSha = fileSha256(flakeFile);
            if (!curSha.isEmpty()) writeTextIfChanged(applied, curSha + "\n");
        }
        try (FileOutputStream out = new FileOutputStream(flakeFile)) { out.write(assetBytes); }
        writeTextIfChanged(new File(flakeDir, FLAKE_TEMPLATE_MARKER), assetSha + "\n");
        new File(flakeDir, FLAKE_DISMISSED_MARKER).delete();
        syncBundledFlakeLock(ctx, flakeDir);
    }

    static void dismissFlakeTemplateUpdate(Context ctx, Instance inst) {
        byte[] assetBytes = readAssetBytes(ctx, "nix/flake.nix");
        if (assetBytes == null) return;
        File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
        try {
            flakeDir.mkdirs();
            writeTextIfChanged(new File(flakeDir, FLAKE_DISMISSED_MARKER), sha256Hex(assetBytes) + "\n");
        } catch (Throwable ignored) {}
    }

    static void ensureBrotli(Context ctx, Instance inst) throws IOException {
        ensureBrotli(ctx, inst, null);
    }

    static void ensureBrotli(Context ctx, Instance inst, CancelToken cancel) throws IOException {
        File rootfs = inst.rootfsDir();
        if (new File(rootfs, "usr/bin/brotli").exists()) return;
        CmdResult r = runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache brotli", 64 * 1024, cancel, null);
        if (r.exitCode != 0) {
            throw guestCommandFailed(ctx, "apk", inst.id, r,
                I18n.t(S.distro_err_install_brotli, NixStoreLogic.extractError(r.exitCode, r.output)));
        }
    }

    static void installRuntimeBase(Context ctx, Instance inst, InstallListener listener) throws IOException {
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                ensureSharedNix(ctx);
                syncRuntimeConfig(ctx, inst);
                if (!new File(inst.rootfsDir(), "usr/bin/brotli").exists()) {
                    if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_brotli), 95);
                    ensureBrotli(ctx, inst);
                }
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_runtime), 96);
                runGuestCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    MirrorLogic.buildRuntimeInstallCmd(safeNixId(inst.id)), listener, 96);
                File flakeDir = new File(inst.rootfsDir(), MirrorLogic.FLAKE_DIR_PATH.substring(1));
                String appliedSha = fileSha256(new File(flakeDir, "flake.nix"));
                if (!appliedSha.isEmpty()) {
                    writeTextIfChanged(new File(flakeDir, FLAKE_APPLIED_MARKER), appliedSha + "\n");
                }
                syncRuntimeConfig(ctx, inst);
            } finally {
                exitNixLock();
            }
        }
    }

    static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            InstallListener listener) throws IOException {
        installGuestTurnipFromFlake(ctx, inst, openglDriverAttr, null, listener);
    }

    /** Installs a Guest Turnip variant directly from github:qrzbing/oronix-packages and pins $GC/opengl-driver. */
    static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            CancelToken cancel, InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (!"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        if (!TurnipLogic.isValidOpenGlDriverAttr(openglDriverAttr)) {
            throw new IOException(I18n.t(S.turnip_op_failed));
        }
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (cancel != null) cancel.check();
                ensureSharedNix(ctx);
                syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_flake_build, openglDriverAttr), 25);
                String cmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
                    safeNixId(inst.id), NixStoreLogic.ORONIX_PACKAGES_FLAKE_URL, openglDriverAttr);
                runGuestCmdWithResult(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 65);
                syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                exitNixLock();
            }
        }
    }

    static void resetGuestTurnipToMesa(Context ctx, Instance inst, InstallListener listener) throws IOException {
        resetGuestTurnipToMesa(ctx, inst, null, listener);
    }

    /** Resets an instance's $GC/opengl-driver back to stock path:/etc/oronix/flake#opengl-driver (Mesa). */
    static void resetGuestTurnipToMesa(Context ctx, Instance inst, CancelToken cancel,
                                       InstallListener listener) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (!new File(inst.rootfsDir(), "usr/bin/nix").exists()) {
            throw new IOException(I18n.t(S.turnip_err_no_nix_instance));
        }
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (cancel != null) cancel.check();
                ensureSharedNix(ctx);
                syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_reset_mesa), 35);
                String cmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd(safeNixId(inst.id));
                runGuestCmdWithResult(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx), cmd, cancel, listener, 70);
                syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.turnip_stage_done), 100);
            } finally {
                exitNixLock();
            }
        }
    }

    static boolean isBootstrapCached(Context ctx) {
        return isValidGzipFile(cachedBootstrapTar(ctx));
    }

    static void deleteBootstrapCache(Context ctx) {
        cachedBootstrapTar(ctx).delete();
    }

    interface InstallListener {
        void onStage(String text, int percent);
    }

    static File ensureBootstrapTar(Context ctx, boolean forceDownload, InstallListener listener) throws IOException {
        File dest = cachedBootstrapTar(ctx);
        if (!forceDownload && isValidGzipFile(dest)) return dest;
        if (!forceDownload && dest.exists()) dest.delete();
        String url = MirrorLogic.bootstrapDownloadUrl(activeMirror(ctx), deviceAbi());
        if (url == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, deviceAbi()));
        imagesDir(ctx).mkdirs();
        File part = new File(imagesDir(ctx), dest.getName() + ".part");
        Proxy proxy = parseProxy(getProxy(ctx));
        listener.onStage(I18n.t(S.distro_stage_dl_bootstrap, mirrorLabel(ctx)), 0);
        try {
            downloadWithRedirects(ctx, url, part, proxy, null, (done, total) -> {
                int pct = total > 0 ? (int) ((done * 58L) / total) : 0;
                String msg = total > 0
                    ? I18n.t(S.distro_stage_dl_progress, done / 1048576.0, total / 1048576.0)
                    : I18n.t(S.distro_stage_dl_progress_unknown, done / 1048576.0);
                listener.onStage(msg, Math.min(58, pct));
            });
            if (!isValidGzipFile(part)) {
                throw new IOException(I18n.t(S.distro_err_invalid_gzip));
            }
            dest.delete();
            if (!part.renameTo(dest)) throw new IOException(I18n.t(S.distro_err_save_cache));
            return dest;
        } catch (IOException e) {
            part.delete();
            throw e;
        }
    }

    static Instance createInstance(Context ctx, String customName, String customUsername, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, false, listener);
    }

    static Instance createInstance(Context ctx, String customName, String customUsername,
                                   boolean sharedSsh, InstallListener listener) throws IOException {
        ensureSharedNix(ctx);
        File tar = ensureBootstrapTar(ctx, false, listener);
        String name = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : "Nix";
        String user = DesktopLogic.sanitizeUsername(customUsername);
        String id = InstanceStore.uniqueId(ctx, name);
        File rootfs = new File(InstanceStore.instancesRoot(ctx), id);
        if (rootfs.exists()) deleteRecursive(rootfs);
        rootfs.mkdirs();

        Instance inst = new Instance();
        inst.id = id;
        inst.name = name;
        inst.distroId = ID_NIX;
        inst.imageId = ID_NIX;
        inst.rootfsPath = rootfs.getAbsolutePath();
        inst.shell = "/bin/bash";
        inst.username = user;
        inst.fakeRoot = user.isEmpty();
        inst.sharedSsh = sharedSsh;

        try {
            extractInto(ctx, tar, inst, listener);
        } catch (IOException e) {
            removeInstanceNixRoots(ctx, inst.id);
            deleteRecursive(rootfs);
            throw e;
        }
        if (!inst.username.isEmpty() && !syncGuestUser(rootfs, inst.username, inst.shell, false)) {
            android.util.Log.w("Oronix.Distro", "Username conflicts with system account, falling back to root: " + inst.username);
            inst.username = "";
            inst.fakeRoot = true;
        }
        InstanceStore.upsert(ctx, inst);
        try {
            installRuntimeBase(ctx, inst, listener);
        } catch (IOException e) {
            throw new IOException(I18n.t(S.distro_err_runtime_after_create, e.getMessage()), e);
        }
        listener.onStage(I18n.t(S.distro_stage_create_done), 100);
        return inst;
    }

    static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                ensureSharedNix(ctx);
                File tar = ensureBootstrapTar(ctx, false, listener);
                File rootfs = inst.rootfsDir();
                listener.onStage(I18n.t(S.distro_stage_clean_old), 60);
                removeInstanceNixRoots(ctx, inst.id);
                deleteRecursive(rootfs);
                rootfs.mkdirs();
                extractInto(ctx, tar, inst, listener);
                inst.cachedAppCount = -1;
                inst.cachedSizeBytes = -1;
                InstanceStore.upsert(ctx, inst);
                installRuntimeBase(ctx, inst, listener);
                listener.onStage(I18n.t(S.distro_stage_reset_done), 100);
            } finally {
                exitNixLock();
            }
        }
    }

    private static void extractInto(Context ctx, File tar, Instance inst, InstallListener listener) throws IOException {
        File rootfs = inst.rootfsDir();
        listener.onStage(I18n.t(S.distro_stage_extracting_name, inst.name), 62);
        TarGzExtractor.extract(tar, rootfs, (done, total, files) -> {
            int pct = total > 0 ? 62 + (int) ((done * 28L) / total) : 76;
            listener.onStage(I18n.t(S.distro_stage_extracting_files, files), Math.min(90, pct));
        });
        try { Os.chmod(rootfs.getPath(), 0755); } catch (Throwable ignored) {}

        listener.onStage(I18n.t(S.distro_stage_write_config), 91);
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "root").mkdirs();
        new File(rootfs, "nix").mkdirs();

        /* Configure Alpine apk repositories once for the frozen Stage-0 bootstrap. */
        File repo = new File(rootfs, "etc/apk/repositories");
        if (repo.getParentFile() != null) repo.getParentFile().mkdirs();
        String base = MirrorLogic.alpineBase(effectiveMirror(ctx, inst));
        writeTextIfChanged(repo, base + "/v3.21/main\n" + base + "/v3.21/community\n");

        inst.shell = InstanceStore.detectShell(rootfs, "/bin/sh");
        syncRuntimeConfig(ctx, inst);

        listener.onStage(I18n.t(S.distro_stage_install_nix_boot), 94);
        runGuestCmd(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache nix ca-certificates bash git coreutils xz tar brotli openssh-client-default && update-ca-certificates",
            listener, 94);
        inst.shell = InstanceStore.detectShell(rootfs, "/bin/bash");
        syncRuntimeConfig(ctx, inst);
    }

    private static final ExecutorService SYNC_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixConfigSync");
        t.setDaemon(true);
        return t;
    });

    static void syncRuntimeConfig(Context ctx, Instance inst) { GuestFsSync.syncRuntimeConfig(ctx, inst); }
    static void syncAllInstalled(Context ctx) { GuestFsSync.syncAllInstalled(ctx); }

    static void syncRuntimeConfigAsync(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return;
        Context app = ctx.getApplicationContext();
        SYNC_EXECUTOR.execute(() -> {
            try { syncRuntimeConfig(app, inst); } catch (Throwable ignored) {}
        });
    }

    static void syncAllInstalledAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        SYNC_EXECUTOR.execute(() -> {
            try { syncAllInstalled(app); } catch (Throwable ignored) {}
        });
    }
    static void syncGlibcLoaderLink(File rootfs) { GuestFsSync.syncGlibcLoaderLink(rootfs); }
    static void syncGlibcToolsLinks(File rootfs) { GuestFsSync.syncGlibcToolsLinks(rootfs); }
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) { return GuestFsSync.syncGuestUser(rootfs, username, shell, write); }
    static void syncPackageMirrors(Context ctx, Instance inst) { GuestFsSync.syncPackageMirrors(ctx, inst); }
    static void syncGuestTimezone(Context ctx, File rootfs) { GuestFsSync.syncGuestTimezone(ctx, rootfs); }

    /** Returns null when unset so URL.openConnection() honors Android's system/Wi-Fi proxy. */
    static Proxy parseProxy(String spec) {
        if (spec == null || spec.trim().isEmpty()) return null;
        String s = spec.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return null;
        try {
            return new Proxy(Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1))));
        } catch (Throwable e) {
            return null;
        }
    }

    static void deleteRecursive(File f) {
        if (f == null) return;
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || !OsConstants.S_ISDIR(mode)) {
                Os.remove(f.getPath());
                return;
            }
            if ((mode & 0700) != 0700) {
                try { Os.chmod(f.getPath(), mode | 0700); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    static final class CancelledException extends IOException {
        CancelledException() { super(I18n.t(S.distro_err_cancelled)); }
    }

    static final class CancelToken {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicInteger pid = new AtomicInteger(-1);
        final AtomicReference<HttpURLConnection> conn = new AtomicReference<>();

        boolean isCancelled() { return cancelled.get(); }

        void check() throws CancelledException {
            if (cancelled.get()) throw new CancelledException();
        }

        void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            int p = pid.getAndSet(-1);
            HttpURLConnection c = conn.getAndSet(null);
            if (p <= 0 && c == null) return;
            Thread t = new Thread(() -> {
                if (p > 0) {
                    ReliabilityMonitor.markUserKilledPid(p);
                    PtyBridge.killGroup(p, false);
                }
                if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
            }, "CancelOronixOp");
            t.setDaemon(true);
            t.start();
        }
    }

    static final class CmdResult {
        final int exitCode;
        final String output;
        final boolean truncated;
        final boolean wasSignaled;

        CmdResult(int exitCode, String output, boolean truncated) {
            this(exitCode, output, truncated, false);
        }

        CmdResult(int exitCode, String output, boolean truncated, boolean wasSignaled) {
            this.exitCode = exitCode;
            this.output = output;
            this.truncated = truncated;
            this.wasSignaled = wasSignaled;
        }
    }

    static final class RateLimitException extends IOException {
        final int httpCode;
        final long waitSeconds;

        RateLimitException(int httpCode, long waitSeconds, String message) {
            super(message);
            this.httpCode = httpCode;
            this.waitSeconds = waitSeconds;
        }
    }

    static final class FetchTextResult {
        final boolean notModified;
        final String body;
        final String etag;

        FetchTextResult(boolean notModified, String body, String etag) {
            this.notModified = notModified;
            this.body = body != null ? body : "";
            this.etag = etag != null ? etag : "";
        }
    }

    interface DlProgress { void onBytes(long done, long total); }
    interface StreamConsumer { void accept(InputStream in) throws IOException; }

    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, CancelToken cancel) throws IOException {
        return openFollowingRedirects(ctx, urlStr, proxy, accept, null, null, 15000, cancel);
    }

    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, CancelToken cancel) throws IOException {
        return openFollowingRedirects(ctx, urlStr, proxy, accept, ifNoneMatch, ifModifiedSince, 15000, cancel);
    }

    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, int connectTimeoutMs,
                                                    CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        String cur = MirrorLogic.normalizeUrl(urlStr);
        if (cur.isEmpty()) throw new IOException(I18n.t(S.distro_err_unsupported_url));
        String ua = effectiveUserAgent(ctx);
        String lang = MirrorLogic.buildAcceptLanguage(I18n.currentLocale());
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(ifNoneMatch);
        String cleanMod = MirrorLogic.sanitizeHeaderValue(ifModifiedSince);
        boolean allow304 = !cleanEtag.isEmpty() || !cleanMod.isEmpty();
        int connTimeout = connectTimeoutMs > 0 ? connectTimeoutMs : 15000;
        for (int hops = 0; hops < 8; hops++) {
            if (cancel != null) cancel.check();
            URL u = new URL(cur);
            HttpURLConnection conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
            conn.setConnectTimeout(connTimeout);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("Accept-Language", lang);
            if (!cleanEtag.isEmpty()) conn.setRequestProperty("If-None-Match", cleanEtag);
            if (!cleanMod.isEmpty()) conn.setRequestProperty("If-Modified-Since", cleanMod);
            if (cancel != null) {
                cancel.conn.set(conn);
                if (cancel.isCancelled()) {
                    cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                    throw new CancelledException();
                }
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (UnknownHostException e) {
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                String hostMsg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : u.getHost();
                throw new IOException(I18n.t(S.distro_err_dns, hostMsg), e);
            } catch (IOException e) {
                conn.disconnect();
                if (cancel != null) {
                    cancel.conn.compareAndSet(conn, null);
                    if (cancel.isCancelled()) throw new CancelledException();
                }
                throw e;
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (loc == null) throw new IOException("Redirect without Location");
                String next = new URL(u, loc).toString();
                if (!next.startsWith("http://") && !next.startsWith("https://")) {
                    throw new IOException("Unsafe redirect scheme");
                }
                cur = next;
                continue;
            }
            if (code == 304 && allow304) {
                return conn;
            }
            if (code != 200) {
                String rateRem = conn.getHeaderField("X-RateLimit-Remaining");
                String rateReset = conn.getHeaderField("X-RateLimit-Reset");
                String retryAfter = conn.getHeaderField("Retry-After");
                conn.disconnect();
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                if (GithubMirrorPolicy.isRateLimitedResponse(code, rateRem, retryAfter)) {
                    long waitSec = GithubMirrorPolicy.parseRateLimitWaitSeconds(
                        retryAfter, rateReset, System.currentTimeMillis() / 1000L);
                    String waitPart = waitSec > 0L
                        ? I18n.t(S.distro_err_rate_limit_wait, GithubMirrorPolicy.formatWaitDuration(waitSec))
                        : "";
                    throw new RateLimitException(code, waitSec,
                        I18n.t(S.distro_err_github_rate_limit, code, waitPart));
                }
                if (code == 403) {
                    throw new IOException(I18n.t(S.distro_err_mirror_403, cur));
                }
                throw new IOException("HTTP " + code + " for " + cur);
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      CancelToken cancel, DlProgress cb) throws IOException {
        downloadWithRedirects(ctx, urlStr, dest, proxy, 15000, cancel, cb);
    }

    static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      int connectTimeoutMs, CancelToken cancel, DlProgress cb) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(
            ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, null, null, connectTimeoutMs, cancel);
        long total = conn.getContentLengthLong();
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            byte[] buf = new byte[65536];
            long done = 0, lastCb = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancel != null) cancel.check();
                out.write(buf, 0, n);
                done += n;
                if (cb != null && done - lastCb >= 65536) {
                    cb.onBytes(done, total);
                    lastCb = done;
                }
            }
            if (cancel != null) cancel.check();
            if (cb != null) cb.onBytes(done, total);
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    static void streamUrl(Context ctx, String urlStr, Proxy proxy, CancelToken cancel,
                          StreamConsumer consumer) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, cancel);
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536)) {
            if (cancel != null) cancel.check();
            consumer.accept(in);
            if (cancel != null) cancel.check();
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, int maxBytes,
                                 CancelToken cancel) throws IOException {
        return fetchSmallText(ctx, urlStr, proxy, MirrorLogic.ACCEPT_ANY, maxBytes, cancel);
    }

    static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, String accept, int maxBytes,
                                 CancelToken cancel) throws IOException {
        return fetchSmallTextConditional(ctx, urlStr, proxy, accept, null, maxBytes, 15000, cancel).body;
    }

    static FetchTextResult fetchSmallTextConditional(Context ctx, String urlStr, Proxy proxy, String accept,
                                                     String ifNoneMatch, int maxBytes, int connectTimeoutMs,
                                                     CancelToken cancel) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(
            ctx, urlStr, proxy, accept, ifNoneMatch, null, connectTimeoutMs, cancel);
        try {
            if (conn.getResponseCode() == 304) {
                return new FetchTextResult(true, "", MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag")));
            }
            String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    if (bos.size() + n > maxBytes) throw new IOException(I18n.t(S.distro_err_response_too_large, urlStr));
                    bos.write(buf, 0, n);
                }
                if (cancel != null) cancel.check();
                return new FetchTextResult(false, bos.toString(StandardCharsets.UTF_8.name()), etag);
            }
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            throw e;
        } finally {
            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
        }
    }

    private static int[] spawnGuestPipe(Context ctx, File rootfs, String proxy, String cmd) throws IOException {
        String lkernel = ctx.getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        String full = (proxy != null && !proxy.isEmpty())
            ? ("export http_proxy=" + DesktopLogic.shQuote(proxy.contains("://") ? proxy : ("http://" + proxy))
                + " https_proxy=\"$http_proxy\" HTTP_PROXY=\"$http_proxy\" HTTPS_PROXY=\"$http_proxy\"; " + cmd)
            : cmd;
        String[] binds = withSharedNixBind(ctx, rootfs, new String[0]);
        int[] pair = PtyBridge.spawnPipe(lkernel, rootfs.getAbsolutePath(), "/bin/sh", full, binds, true, null);
        if (pair == null || pair.length < 2 || pair[0] < 0) throw new IOException(I18n.t(S.distro_err_spawn_guest));
        return pair;
    }

    static CmdResult runGuestCmdFull(Context ctx, File rootfs, String proxy, String cmd, int maxBytes,
                                     CancelToken cancel, Consumer<String> onLine) throws IOException {
        if (cancel != null) cancel.check();
        int cap = Math.max(4096, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cap, 16384));
        boolean[] truncated = { false };
        long detailed = runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, cancel, in -> {
            byte[] buf = new byte[8192];
            StringBuilder tail = onLine != null ? new StringBuilder() : null;
            long lastUi = 0;
            int n;
            while ((n = in.read(buf, 0, buf.length)) > 0) {
                int remain = cap - out.size();
                if (remain > 0) out.write(buf, 0, Math.min(n, remain));
                if (n > remain) truncated[0] = true;
                long now = System.currentTimeMillis();
                if (now - lastUi >= 200) {
                    ReliabilityMonitor.sampleIfStale(ctx);
                    if (tail != null) {
                        tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        if (tail.length() > 1536) tail.delete(0, tail.length() - 768);
                        String line = lastStatusLine(tail);
                        if (!line.isEmpty()) onLine.accept(line);
                    }
                    lastUi = now;
                } else if (tail != null) {
                    tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    if (tail.length() > 1536) tail.delete(0, tail.length() - 768);
                }
            }
        });
        return new CmdResult(PtyBridge.exitCodeOf(detailed),
            out.toString(StandardCharsets.UTF_8.name()), truncated[0], PtyBridge.wasSignaled(detailed));
    }

    static int runGuestCmdStream(Context ctx, File rootfs, String proxy, String cmd,
                                 CancelToken cancel, StreamConsumer consumer) throws IOException {
        return PtyBridge.exitCodeOf(runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, cancel, consumer));
    }

    static long runGuestCmdStreamDetailed(Context ctx, File rootfs, String proxy, String cmd,
                                          CancelToken cancel, StreamConsumer consumer) throws IOException {
        if (cancel != null) cancel.check();
        int[] pair = spawnGuestPipe(ctx, rootfs, proxy, cmd);
        int fd = pair[0], pid = pair[1];
        if (cancel != null) {
            cancel.pid.set(pid);
            if (cancel.isCancelled()) {
                ReliabilityMonitor.markUserKilledPid(pid);
                PtyBridge.killGroup(pid, false);
            }
        }
        boolean aborted = false;
        InputStream pipeIn = new InputStream() {
            private byte[] scratch;
            private long lastSampleUi = 0L;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xff);
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len <= 0) return 0;
                if (cancel != null && cancel.isCancelled()) throw new CancelledException();
                long now = System.currentTimeMillis();
                if (now - lastSampleUi >= 200L) {
                    lastSampleUi = now;
                    ReliabilityMonitor.sampleIfStale(ctx);
                }
                int n;
                if (off == 0 && len == b.length) {
                    n = PtyBridge.readFd(fd, b);
                } else {
                    int want = Math.min(len, 65536);
                    if (scratch == null || scratch.length != want) scratch = new byte[want];
                    n = PtyBridge.readFd(fd, scratch);
                    if (n > 0) System.arraycopy(scratch, 0, b, off, n);
                }
                if (cancel != null && cancel.isCancelled()) throw new CancelledException();
                return n <= 0 ? -1 : n;
            }
        };
        try {
            consumer.accept(pipeIn);
        } catch (Throwable t) {
            aborted = true;
            ReliabilityMonitor.markUserKilledPid(pid);
            PtyBridge.killGroup(pid, false);
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            throw new IOException(t);
        } finally {
            PtyBridge.closeFd(fd);
            if (cancel != null) {
                cancel.pid.compareAndSet(pid, -1);
                if (!aborted && cancel.isCancelled()) {
                    ReliabilityMonitor.markUserKilledPid(pid);
                    PtyBridge.killGroup(pid, false);
                }
            }
            if (aborted) PtyBridge.waitPid(pid);
        }
        long detailed = PtyBridge.waitPidDetailed(pid);
        if (cancel != null && cancel.isCancelled()) throw new CancelledException();
        return detailed;
    }

    private static void runGuestCmd(Context ctx, File rootfs, String proxy, String cmd,
                                    InstallListener listener, int pct) throws IOException {
        runGuestCmdWithResult(ctx, rootfs, proxy, cmd, null, listener, pct);
    }

    private static CmdResult runGuestCmdWithResult(Context ctx, File rootfs, String proxy, String cmd,
                                                   CancelToken cancel, InstallListener listener, int pct) throws IOException {
        Consumer<String> onLine = listener != null ? (line -> listener.onStage(line, pct)) : null;
        CmdResult r = runGuestCmdFull(ctx, rootfs, proxy, cmd, 64 * 1024, cancel, onLine);
        if (r.exitCode != 0) {
            String tail = r.output.length() > 768 ? r.output.substring(r.output.length() - 768) : r.output;
            String msg = "command exit " + r.exitCode + ": " + tail.trim();
            throw guestCommandFailed(ctx, "guest", rootfs != null ? rootfs.getName() : "", r, msg);
        }
        return r;
    }

    private static String lastStatusLine(CharSequence s) {
        String raw = s.toString().replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        String[] parts = raw.split("[\\r\\n]+");
        for (int i = parts.length - 1; i >= 0; i--) {
            String t = parts[i].trim();
            if (!t.isEmpty()) return t.length() > 96 ? t.substring(0, 96) + "..." : t;
        }
        return "";
    }

    private static boolean isValidGzipFile(File f) {
        if (f == null || !f.isFile() || f.length() < 18) return false;
        byte[] head = new byte[2];
        try (FileInputStream in = new FileInputStream(f)) {
            return MirrorLogic.isGzipHeader(head, in.read(head));
        } catch (IOException e) {
            return false;
        }
    }

    static boolean existsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    static String readlinkOrNull(File f) {
        try {
            return Os.readlink(f.getPath());
        } catch (Throwable e) {
            return null;
        }
    }

    static void replaceSymlink(File link, String target) {
        try {
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            if (existsLstat(link)) {
                if (!isSymlink(link)) return;
                Os.remove(link.getPath());
            }
            Os.symlink(target, link.getPath());
        } catch (Throwable ignored) {}
    }

    static void removeIfFileOrSymlink(File f) {
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || OsConstants.S_ISREG(mode)) {
                Os.remove(f.getPath());
            }
        } catch (Throwable ignored) {}
    }

    /** Atomically replaces a symlink or regular file with a symlink (never touches directories). */
    static void replaceFileWithSymlinkAtomic(File link, String target) {
        File parent = link.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, "." + link.getName() + ".oronix."
            + TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        boolean created = false;
        try {
            try {
                int mode = Os.lstat(link.getPath()).st_mode;
                if (!OsConstants.S_ISLNK(mode) && !OsConstants.S_ISREG(mode)) return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            Os.symlink(target, tmp.getPath());
            created = true;
            Os.rename(tmp.getPath(), link.getPath());
        } catch (Throwable ignored) {
            if (created) removeIfFileOrSymlink(tmp);
        }
    }

    private static boolean isDirEmpty(File dir) {
        String[] list = dir.list();
        return list == null || list.length == 0;
    }

    static void copyAssetIfAbsent(Context ctx, String assetPath, File dst) {
        if (dst.exists()) return;
        try {
            if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
            try (InputStream in = ctx.getApplicationContext().getAssets().open(assetPath);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {}
    }

    private static byte[] readAssetBytes(Context ctx, String assetPath) {
        try (InputStream in = ctx.getApplicationContext().getAssets().open(assetPath);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    static String readTrimmed(File f) {
        if (!f.isFile()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Throwable e) {
            return "";
        }
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(data);
            return hexLower(dig);
        } catch (Throwable e) {
            return "";
        }
    }

    private static final class CachedSha {
        final long dev;
        final long ino;
        final long size;
        final long mtimeSec;
        final long lastModMs;
        final String sha;

        CachedSha(long dev, long ino, long size, long mtimeSec, long lastModMs, String sha) {
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.lastModMs = lastModMs;
            this.sha = sha;
        }
    }

    private static final Map<String, CachedSha> SHA_CACHE = new HashMap<>();

    static String fileSha256(File f) {
        if (f == null) return "";
        StructStat st;
        try {
            st = Os.lstat(f.getPath());
            if (!OsConstants.S_ISREG(st.st_mode)) return "";
        } catch (Throwable e) {
            return "";
        }
        String key = f.getPath();
        long lm = f.lastModified();
        synchronized (SHA_CACHE) {
            CachedSha c = SHA_CACHE.get(key);
            if (c != null && c.dev == st.st_dev && c.ino == st.st_ino
                    && c.size == st.st_size && c.mtimeSec == st.st_mtime && c.lastModMs == lm) {
                return c.sha;
            }
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 65536)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            String sha = hexLower(md.digest());
            synchronized (SHA_CACHE) {
                if (SHA_CACHE.size() > 64) SHA_CACHE.clear();
                SHA_CACHE.put(key, new CachedSha(st.st_dev, st.st_ino, st.st_size, st.st_mtime, lm, sha));
            }
            return sha;
        } catch (Throwable e) {
            return "";
        }
    }

    private static String hexLower(byte[] bytes) {
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    static void copyFileIfDiff(File src, File dst) {
        if (dst.isFile() && !isSymlink(dst) && dst.length() == src.length()) {
            String s = fileSha256(src);
            if (!s.isEmpty() && s.equals(fileSha256(dst))) return;
        }
        try {
            if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
            File tmp = new File(dst.getParentFile(), dst.getName() + ".tmp");
            try (InputStream in = new BufferedInputStream(new FileInputStream(src), 65536);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            dst.delete();
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Throwable ignored) {}
    }

    private static long dirSizeNoFollow(File f) {
        if (f == null) return 0L;
        StructStat st;
        try {
            st = Os.lstat(f.getPath());
        } catch (Throwable e) {
            return 0L;
        }
        if (OsConstants.S_ISLNK(st.st_mode)) return 0L;
        if (!OsConstants.S_ISDIR(st.st_mode)) return st.st_size;
        long total = 0L;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) total += dirSizeNoFollow(c);
        }
        return total;
    }

    static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }

    static void writeTextIfChanged(File f, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (f.isFile() && f.length() == bytes.length) {
            byte[] cur = Files.readAllBytes(f.toPath());
            if (java.util.Arrays.equals(cur, bytes)) return;
        }
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, "." + f.getName() + "." + TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            try {
                Os.rename(tmp.getPath(), f.getPath());
            } catch (ErrnoException e) {
                throw new IOException("Atomic replace failed for " + f.getPath() + ": " + e.getMessage(), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    /* ======================== RELIABILITY & GC ======================== */

    static final String KEY_BATTERY_HINT_DISMISSED = "battery_hint_dismissed";
    static final String KEY_KEEP_CPU_AWAKE = "keep_cpu_awake";

    private static final AtomicInteger NIX_LOCK_DEPTH = new AtomicInteger();
    static volatile long cachedSharedNixSizeBytes = -1L;

    static void enterNixLock() {
        NIX_LOCK_DEPTH.incrementAndGet();
    }

    static void exitNixLock() {
        int cur;
        do {
            cur = NIX_LOCK_DEPTH.get();
        } while (cur > 0 && !NIX_LOCK_DEPTH.compareAndSet(cur, cur - 1));
    }

    static boolean isNixBusy() {
        return NIX_LOCK_DEPTH.get() > 0;
    }

    static long getCachedSharedNixSize() {
        return cachedSharedNixSizeBytes;
    }

    static void setCachedSharedNixSize(long bytes) {
        cachedSharedNixSizeBytes = bytes;
    }

    static void clearCachedSharedNixSize() {
        cachedSharedNixSizeBytes = -1L;
    }

    static class GuestCommandException extends IOException {
        final int exitCode;
        final ReliabilityLogic.Diagnosis diagnosis;
        final ReliabilityMonitor.Incident incident;

        GuestCommandException(int exitCode, String message,
                              ReliabilityLogic.Diagnosis diagnosis,
                              ReliabilityMonitor.Incident incident) {
            super(message);
            this.exitCode = exitCode;
            this.diagnosis = diagnosis;
            this.incident = incident;
        }

        GuestCommandException(int exitCode, String message, ReliabilityLogic.Diagnosis diagnosis) {
            this(exitCode, message, diagnosis, null);
        }
    }

    static ReliabilityMonitor.Incident recordGuestSigkill(Context ctx, String sourceLabel,
                                                          String instanceId, CmdResult r) {
        if (r == null || r.exitCode != 137) return null;
        long detailed = (r.wasSignaled ? (1L << 32) : 0L) | (r.exitCode & 0xffffffffL);
        return ReliabilityMonitor.recordSigkill(ctx, sourceLabel, instanceId, detailed, false, false, r.output);
    }

    static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    CmdResult r, String message) {
        int rc = r != null ? r.exitCode : -1;
        boolean signaled = r != null && r.wasSignaled;
        String out = r != null ? r.output : "";
        return guestCommandFailed(ctx, sourceLabel, instanceId, rc, signaled, out, message);
    }

    static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    int exitCode, boolean wasSignaled, String output,
                                                    String message) {
        ReliabilityMonitor.Incident inc = null;
        ReliabilityLogic.Diagnosis diag = null;
        if (exitCode == 137) {
            long detailed = (wasSignaled ? (1L << 32) : 0L) | (exitCode & 0xffffffffL);
            inc = ReliabilityMonitor.recordSigkill(ctx, sourceLabel, instanceId, detailed, false, false, output);
            if (inc != null) diag = inc.diagnosis;
        }
        return new GuestCommandException(exitCode, message, diag, inc);
    }

    static boolean isBatteryHintDismissed(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BATTERY_HINT_DISMISSED, false);
    }

    static void setBatteryHintDismissed(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_BATTERY_HINT_DISMISSED, v).apply();
    }

    static boolean isKeepCpuAwakeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_KEEP_CPU_AWAKE, false);
    }

    static void setKeepCpuAwakeEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        prefs(ctx).edit().putBoolean(KEY_KEEP_CPU_AWAKE, enabled).apply();
        LinuxService.syncWakeLockState();
    }

    static boolean isIgnoringBatteryOptimizations(Context ctx) {
        if (ctx == null) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void openBatteryOptimizationSettings(Activity act) {
        if (act == null) return;
        String pkg = act.getPackageName();
        try {
            act.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + pkg)));
            return;
        } catch (Throwable ignored) {}
        try {
            act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            Toast.makeText(act, I18n.t(S.rel_battery_settings_hint), Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable ignored) {}
        try {
            act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg)));
            Toast.makeText(act, I18n.t(S.rel_battery_app_info_hint), Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(act, I18n.t(S.rel_battery_open_failed), Toast.LENGTH_LONG).show();
        }
    }

    static final class GcResult {
        final int deletedPaths;
        final long freedBytes;
        final String rawOutput;

        GcResult(int deletedPaths, long freedBytes, String rawOutput) {
            this.deletedPaths = deletedPaths;
            this.freedBytes = freedBytes;
            this.rawOutput = rawOutput != null ? rawOutput : "";
        }
    }

    static GcResult collectGarbageWithResult(Context ctx, CancelToken cancel,
                                             InstallListener listener) throws IOException {
        if (cancel != null) cancel.check();
        List<Instance> all = InstanceStore.list(ctx);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (cancel != null) cancel.check();
                ensureSharedNix(ctx);
                Instance runner = null;
                for (Instance i : all) {
                    syncInstanceNixLinks(ctx, i);
                    File rf = i.rootfsDir();
                    if (runner == null && usesSharedNix(rf) && new File(rf, "usr/bin/nix").exists()) {
                        runner = i;
                    }
                }
                if (runner == null) throw new IOException(I18n.t(S.distro_err_gc_no_instance));
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_gc_running), 50);
                CmdResult r = runGuestCmdWithResult(ctx, runner.rootfsDir(), "",
                    "nix-collect-garbage -d", cancel, listener, 50);
                NixStoreRepo.pruneOrphanedIndexes(ctx);
                clearCachedSharedNixSize();
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_gc_done), 100);
                ReliabilityLogic.NixGcSummary sum = ReliabilityLogic.parseNixGcSummary(r.output);
                return new GcResult(sum.parsed ? sum.deletedPaths : 0,
                    sum.parsed ? sum.freedBytes : -1L, r.output);
            } finally {
                exitNixLock();
            }
        }
    }

    static boolean hasSharedNixStoreEntries(Context ctx) {
        if (ctx == null) return false;
        File store = new File(sharedNixDir(ctx), "store");
        if (!store.isDirectory()) return false;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(store.toPath())) {
            return ds.iterator().hasNext();
        } catch (Throwable ignored) {
            String[] names = store.list();
            return names != null && names.length > 0;
        }
    }

    static boolean wipeSharedNixStore(Context ctx) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                if (!InstanceStore.list(app).isEmpty()) return false;
                File shared = sharedNixDir(app);
                deleteRecursive(new File(shared, "store"));
                deleteRecursive(new File(shared, "var"));
                new File(shared, "store").mkdirs();
                new File(shared, "var/nix/profiles/oronix").mkdirs();
                new File(shared, "var/nix/gcroots/oronix").mkdirs();
                NixStoreRepo.deleteAllTsvCaches(app);
                clearCachedSharedNixSize();
                return true;
            } finally {
                exitNixLock();
            }
        }
    }

    /* PERFORMANCE HUD */
    static final String KEY_HUD_ENABLED = "wayland_hud_enabled";
    static final String KEY_HUD_POSITION = "wayland_hud_position";

    static boolean isHudEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_HUD_ENABLED, false);
    }

    static void setHudEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_HUD_ENABLED, enabled).apply();
    }

    static String getHudPosition(Context ctx) {
        return HudLogic.normalizePosition(prefs(ctx).getString(KEY_HUD_POSITION, HudLogic.POS_TOP_END));
    }

    static void setHudPosition(Context ctx, String pos) {
        prefs(ctx).edit().putString(KEY_HUD_POSITION, HudLogic.normalizePosition(pos)).apply();
    }

    static String hudPositionLabel(String pos) {
        return HudLogic.POS_TOP_START.equals(HudLogic.normalizePosition(pos))
            ? I18n.t(S.distro_hud_pos_top_start)
            : I18n.t(S.distro_hud_pos_top_end);
    }
}
