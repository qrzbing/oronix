package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Compatibility facade over {@link PrefsStore}, {@link StorePrefs}, {@link SystemSettingsIntents},
 * {@link HttpClient}, {@link PosixFs}, {@link GuestCommandRunner}, {@link SharedNixStore},
 * {@link FlakeAssetSync}, {@link InstanceProvisioner}, and {@link TurnipStore}.
 */
final class Distro {
    private Distro() {}

    /* ======================== CONSTANTS & SHARED MONITORS ======================== */

    static final String PREFS = PrefsStore.PREFS;
    static final String KEY_MIRROR = PrefsStore.KEY_MIRROR;
    static final String KEY_PROXY = PrefsStore.KEY_PROXY;
    static final String KEY_BINDS = PrefsStore.KEY_BINDS;
    static final String KEY_LANG = PrefsStore.KEY_LANG;
    static final String KEY_APP_LANG = PrefsStore.KEY_APP_LANG;
    static final String KEY_VK_ICD = PrefsStore.KEY_VK_ICD;
    static final String KEY_ZINK = PrefsStore.KEY_ZINK;
    static final String KEY_THEME = PrefsStore.KEY_THEME;
    static final String KEY_COMPAT_GLYCIN = PrefsStore.KEY_COMPAT_GLYCIN;
    static final String KEY_COMPAT_SANDBOX = PrefsStore.KEY_COMPAT_SANDBOX;
    static final String KEY_CUSTOM_MIRRORS = PrefsStore.KEY_CUSTOM_MIRRORS;
    static final String KEY_EXTRA_CACHES = PrefsStore.KEY_EXTRA_CACHES;
    static final String KEY_CUSTOM_SOURCES = StorePrefs.KEY_CUSTOM_SOURCES;
    static final String KEY_LAST_STORE_SOURCE = StorePrefs.KEY_LAST_STORE_SOURCE;
    static final String KEY_SYNC_MIRRORS = PrefsStore.KEY_SYNC_MIRRORS;
    static final String KEY_USER_AGENT = PrefsStore.KEY_USER_AGENT;
    static final String KEY_BUILD_WHITELIST = StorePrefs.KEY_BUILD_WHITELIST;
    static final String KEY_HOST_TURNIP_PENDING = PrefsStore.KEY_HOST_TURNIP_PENDING;
    static final String KEY_HOST_TURNIP_BLOCKED = PrefsStore.KEY_HOST_TURNIP_BLOCKED;
    static final String KEY_HOST_TURNIP_ERR = PrefsStore.KEY_HOST_TURNIP_ERR;
    static final String KEY_TURNIP_META_PREFIX = PrefsStore.KEY_TURNIP_META_PREFIX;
    static final String KEY_GITHUB_MIRROR = PrefsStore.KEY_GITHUB_MIRROR;
    static final String KEY_GITHUB_MIRROR_MODE = PrefsStore.KEY_GITHUB_MIRROR_MODE;
    static final String KEY_STATUS_BAR_MODE = PrefsStore.KEY_STATUS_BAR_MODE;
    static final String KEY_CUTOUT_MAX_DP = PrefsStore.KEY_CUTOUT_MAX_DP;
    static final String KEY_IME_MODE = PrefsStore.KEY_IME_MODE;
    static final String KEY_BACK_MODE = PrefsStore.KEY_BACK_MODE;
    static final String KEY_TURNIP_HINT_DISMISSED = PrefsStore.KEY_TURNIP_HINT_DISMISSED;
    static final String KEY_STORAGE_HINT_DISMISSED = PrefsStore.KEY_STORAGE_HINT_DISMISSED;
    static final String KEY_BATTERY_HINT_DISMISSED = PrefsStore.KEY_BATTERY_HINT_DISMISSED;
    static final String KEY_KEEP_CPU_AWAKE = PrefsStore.KEY_KEEP_CPU_AWAKE;
    static final String KEY_HUD_ENABLED = PrefsStore.KEY_HUD_ENABLED;
    static final String KEY_HUD_POSITION = PrefsStore.KEY_HUD_POSITION;

    static final String ID_NIX = InstanceProvisioner.ID_NIX;
    static final String THEME_SYSTEM = PrefsStore.THEME_SYSTEM;
    static final String THEME_LIGHT = PrefsStore.THEME_LIGHT;
    static final String THEME_DARK = PrefsStore.THEME_DARK;

    static final String OPENGL_DRIVER_LINK = InstanceProvisioner.OPENGL_DRIVER_LINK;
    static final String OPENGL_DRIVER_STATE = InstanceProvisioner.OPENGL_DRIVER_STATE;
    static final String RUNTIME_STATE = InstanceProvisioner.RUNTIME_STATE;
    static final String NIX_LD_BIN = InstanceProvisioner.NIX_LD_BIN;
    static final String NIX_LD_DIR = InstanceProvisioner.NIX_LD_DIR;
    static final String NIX_LD_LINK = InstanceProvisioner.NIX_LD_LINK;
    static final String DEFAULT_VK_ICD = InstanceProvisioner.DEFAULT_VK_ICD;
    static final String DEFAULT_VK_ICD_MARKER = InstanceProvisioner.DEFAULT_VK_ICD_MARKER;
    static final String FALLBACK_VK_ICD = InstanceProvisioner.FALLBACK_VK_ICD;
    static final String EGL_MESA_VENDOR = InstanceProvisioner.EGL_MESA_VENDOR;
    static final String DRI_DRIVERS_DIR = InstanceProvisioner.DRI_DRIVERS_DIR;
    static final String DEFAULT_FONTS_BIND = PrefsStore.DEFAULT_FONTS_BIND;
    static final String DEFAULT_FONTS_CONF = InstanceProvisioner.DEFAULT_FONTS_CONF;
    static final String STATE_FONTS_CONF = InstanceProvisioner.STATE_FONTS_CONF;
    static final String MIRROR_TUNA = PrefsStore.MIRROR_TUNA;

    static final String TOUCH_MODE_DIRECT = PrefsStore.TOUCH_MODE_DIRECT;
    static final String TOUCH_MODE_TRACKPAD = PrefsStore.TOUCH_MODE_TRACKPAD;
    static final String KEY_TOUCH_MODE = PrefsStore.KEY_TOUCH_MODE;
    static final String KEY_TRACKPAD_SENSITIVITY = PrefsStore.KEY_TRACKPAD_SENSITIVITY;
    static final String KEY_TRACKPAD_NATURAL_SCROLL = PrefsStore.KEY_TRACKPAD_NATURAL_SCROLL;
    static final String KEY_TRACKPAD_TAP_CLICK = PrefsStore.KEY_TRACKPAD_TAP_CLICK;
    static final String KEY_MOD_RAIL_ENABLED = PrefsStore.KEY_MOD_RAIL_ENABLED;
    static final String KEY_MOD_RAIL_RIGHT = PrefsStore.KEY_MOD_RAIL_RIGHT;
    static final String KEY_MOD_RAIL_Y = PrefsStore.KEY_MOD_RAIL_Y;
    static final String KEY_THREE_FINGER_MMB = PrefsStore.KEY_THREE_FINGER_MMB;

    static final String KEY_GAMEPAD_ENABLED = PrefsStore.KEY_GAMEPAD_ENABLED;
    static final String KEY_GAMEPAD_RUMBLE_ENABLED = PrefsStore.KEY_GAMEPAD_RUMBLE_ENABLED;

    static final String EXT_RES_AUTO = PrefsStore.EXT_RES_AUTO;
    static final String EXT_RES_NATIVE_1X = PrefsStore.EXT_RES_NATIVE_1X;
    static final String EXT_RES_NATIVE_2X = PrefsStore.EXT_RES_NATIVE_2X;
    static final String EXT_RES_1080P_FIT = PrefsStore.EXT_RES_1080P_FIT;
    static final String EXT_RES_720P_FIT = PrefsStore.EXT_RES_720P_FIT;
    static final String KEY_EXT_AUTO_PROJECT = PrefsStore.KEY_EXT_AUTO_PROJECT;
    static final String KEY_EXT_RESOLUTION = PrefsStore.KEY_EXT_RESOLUTION;
    static final String KEY_EXT_OLED_DIM = PrefsStore.KEY_EXT_OLED_DIM;
    static final String EXT_DOCK_BOTTOM = PrefsStore.EXT_DOCK_BOTTOM;
    static final String EXT_DOCK_TOP = PrefsStore.EXT_DOCK_TOP;
    static final String EXT_DOCK_LEFT = PrefsStore.EXT_DOCK_LEFT;
    static final String EXT_DOCK_RIGHT = PrefsStore.EXT_DOCK_RIGHT;
    static final String KEY_EXT_DOCK_POS = PrefsStore.KEY_EXT_DOCK_POS;
    static final String EXT_HW_KBD_DIRECT = PrefsStore.EXT_HW_KBD_DIRECT;
    static final String EXT_HW_KBD_ANDROID_IME = PrefsStore.EXT_HW_KBD_ANDROID_IME;
    static final String KEY_EXT_HW_KBD_MODE = PrefsStore.KEY_EXT_HW_KBD_MODE;
    static final String EXT_FILE_DIALOG_LINUX = PrefsStore.EXT_FILE_DIALOG_LINUX;
    static final String EXT_FILE_DIALOG_ANDROID = PrefsStore.EXT_FILE_DIALOG_ANDROID;
    static final String KEY_EXT_FILE_DIALOG = PrefsStore.KEY_EXT_FILE_DIALOG;
    static final String KEY_EXT_TABLET_MODE = PrefsStore.KEY_EXT_TABLET_MODE;
    static final String KEY_EXT_TABLET_PROPORTIONS = PrefsStore.KEY_EXT_TABLET_PROPORTIONS;
    static final String KEY_EXT_TABLET_AREA_SCALE = PrefsStore.KEY_EXT_TABLET_AREA_SCALE;
    static final String KEY_EXT_TABLET_CURSOR_STYLE = PrefsStore.KEY_EXT_TABLET_CURSOR_STYLE;
    static final String KEY_EXT_TABLET_LEFT_HANDED = PrefsStore.KEY_EXT_TABLET_LEFT_HANDED;
    static final String KEY_EXT_TABLET_HIDE_DOCK = PrefsStore.KEY_EXT_TABLET_HIDE_DOCK;
    static final String KEY_EXT_STYLUS_SEEN = PrefsStore.KEY_EXT_STYLUS_SEEN;

    static final String KEY_AUDIO_OUT_MODE = PrefsStore.KEY_AUDIO_OUT_MODE;
    static final String KEY_AUDIO_OUT_KEY = PrefsStore.KEY_AUDIO_OUT_KEY;
    static final String KEY_AUDIO_OUT_TYPE = PrefsStore.KEY_AUDIO_OUT_TYPE;
    static final String KEY_AUDIO_OUT_LABEL = PrefsStore.KEY_AUDIO_OUT_LABEL;

    static final Object NIX_LOCK = SharedNixStore.NIX_LOCK;
    static final AtomicLong TMP_SEQ = PosixFs.TMP_SEQ;

    /* ======================== COMPATIBLE NESTED TYPES ======================== */

    interface InstallListener extends InstanceProvisioner.InstallListener {}
    interface DlProgress extends HttpClient.DlProgress {}
    interface StreamConsumer extends HttpClient.StreamConsumer {}

    static final class CancelledException extends HttpClient.CancelledException {
        CancelledException() { super(); }
    }

    static final class CancelToken extends HttpClient.CancelToken {
        @Override HttpClient.CancelledException newCancelledException() {
            return new CancelledException();
        }
    }

    static final class CmdResult extends GuestCommandRunner.CmdResult {
        CmdResult(int exitCode, String output, boolean truncated) { super(exitCode, output, truncated); }
        CmdResult(int exitCode, String output, boolean truncated, boolean wasSignaled) {
            super(exitCode, output, truncated, wasSignaled);
        }
        static CmdResult from(GuestCommandRunner.CmdResult r) {
            return new CmdResult(r.exitCode, r.output, r.truncated, r.wasSignaled);
        }
    }

    static final class RateLimitException extends HttpClient.RateLimitException {
        RateLimitException(int httpCode, long waitSeconds, String message) {
            super(httpCode, waitSeconds, message);
        }
    }

    static final class FetchTextResult extends HttpClient.FetchTextResult {
        FetchTextResult(boolean notModified, String body, String etag) { super(notModified, body, etag); }
        static FetchTextResult from(HttpClient.FetchTextResult r) {
            return new FetchTextResult(r.notModified, r.body, r.etag);
        }
    }

    static class GuestCommandException extends GuestCommandRunner.GuestCommandException {
        GuestCommandException(int exitCode, String message,
                              ReliabilityLogic.Diagnosis diagnosis,
                              ReliabilityMonitor.Incident incident) {
            super(exitCode, message, diagnosis, incident);
        }
        GuestCommandException(int exitCode, String message, ReliabilityLogic.Diagnosis diagnosis) {
            super(exitCode, message, diagnosis);
        }
        static GuestCommandException from(GuestCommandRunner.GuestCommandException e) {
            if (e instanceof GuestCommandException) return (GuestCommandException) e;
            return new GuestCommandException(e.exitCode, e.getMessage(), e.diagnosis, e.incident);
        }
    }

    static final class GcResult extends SharedNixStore.GcResult {
        GcResult(int deletedPaths, long freedBytes, String rawOutput) { super(deletedPaths, freedBytes, rawOutput); }
        static GcResult from(SharedNixStore.GcResult r) {
            return new GcResult(r.deletedPaths, r.freedBytes, r.rawOutput);
        }
    }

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
            if (!tag.isEmpty()) return variant.isEmpty() ? tag : (tag + " \u00b7 " + variant);
            return label;
        }

        TurnipMeta withSha(String newSha) {
            return new TurnipMeta(repo, tag, asset, variant, label, newSha);
        }
    }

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

    private static IOException adaptIo(IOException e) {
        if (e instanceof CancelledException || e instanceof RateLimitException || e instanceof GuestCommandException) {
            return e;
        }
        if (e instanceof HttpClient.CancelledException) {
            return new CancelledException();
        }
        if (e instanceof HttpClient.RateLimitException) {
            HttpClient.RateLimitException r = (HttpClient.RateLimitException) e;
            return new RateLimitException(r.httpCode, r.waitSeconds, r.getMessage());
        }
        if (e instanceof GuestCommandRunner.GuestCommandException) {
            return GuestCommandException.from((GuestCommandRunner.GuestCommandException) e);
        }
        if (e.getCause() instanceof GuestCommandRunner.GuestCommandException
                && !(e.getCause() instanceof GuestCommandException)) {
            return new IOException(e.getMessage(),
                GuestCommandException.from((GuestCommandRunner.GuestCommandException) e.getCause()));
        }
        return e;
    }

    /* ======================== PREFS STORE FACADE ======================== */

    static SharedPreferences prefs(Context ctx) { return PrefsStore.prefs(ctx); }
    static String defaultMirrorId() { return PrefsStore.defaultMirrorId(); }
    static String getMirror(Context ctx) { return PrefsStore.getMirror(ctx); }
    static String getProxy(Context ctx) { return PrefsStore.getProxy(ctx); }
    static String getLang(Context ctx) { return PrefsStore.getLang(ctx); }
    static String getAppLang(Context ctx) { return PrefsStore.getAppLang(ctx); }
    static String getVkIcd(Context ctx) { return PrefsStore.getVkIcd(ctx); }
    static boolean isZinkEnabled(Context ctx) { return PrefsStore.isZinkEnabled(ctx); }
    static String getTheme(Context ctx) { return PrefsStore.getTheme(ctx); }
    static boolean isCompatGlycin(Context ctx) { return PrefsStore.isCompatGlycin(ctx); }
    static boolean isCompatSandbox(Context ctx) { return PrefsStore.isCompatSandbox(ctx); }
    static boolean isSyncMirrorsEnabled(Context ctx) { return PrefsStore.isSyncMirrorsEnabled(ctx); }
    static String getCustomUserAgent(Context ctx) { return PrefsStore.getCustomUserAgent(ctx); }
    static String getGithubMirrorMode(Context ctx) { return PrefsStore.getGithubMirrorMode(ctx); }
    static String getGithubCustomMirror(Context ctx) { return PrefsStore.getGithubCustomMirror(ctx); }
    static String getGithubMirror(Context ctx) { return PrefsStore.getGithubMirror(ctx); }
    static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl, String effectiveProxy) {
        return PrefsStore.githubCandidateUrls(ctx, targetUrl, effectiveProxy);
    }
    static String githubMirrorSummaryLabel(Context ctx, String effectiveProxy) {
        return PrefsStore.githubMirrorSummaryLabel(ctx, effectiveProxy);
    }
    static String getStatusBarMode(Context ctx) { return PrefsStore.getStatusBarMode(ctx); }
    static int getCutoutMaxDp(Context ctx) { return PrefsStore.getCutoutMaxDp(ctx); }
    static String getImeMode(Context ctx) { return PrefsStore.getImeMode(ctx); }
    static String getBackMode(Context ctx) { return PrefsStore.getBackMode(ctx); }
    static boolean isTurnipHintDismissed(Context ctx) { return PrefsStore.isTurnipHintDismissed(ctx); }
    static boolean isStorageHintDismissed(Context ctx) { return PrefsStore.isStorageHintDismissed(ctx); }
    static boolean isBatteryHintDismissed(Context ctx) { return PrefsStore.isBatteryHintDismissed(ctx); }
    static boolean isKeepCpuAwakeEnabled(Context ctx) { return PrefsStore.isKeepCpuAwakeEnabled(ctx); }

    static void setMirror(Context ctx, String v) { PrefsStore.setMirror(ctx, v); }
    static void setProxy(Context ctx, String v) { PrefsStore.setProxy(ctx, v); }
    static void setBindsRaw(Context ctx, String v) { PrefsStore.setBindsRaw(ctx, v); }
    static void setLang(Context ctx, String v) { PrefsStore.setLang(ctx, v); }
    static void setAppLang(Context ctx, String v) { PrefsStore.setAppLang(ctx, v); }
    static void setVkIcd(Context ctx, String v) { PrefsStore.setVkIcd(ctx, v); }
    static void setZinkEnabled(Context ctx, boolean v) { PrefsStore.setZinkEnabled(ctx, v); }
    static void setTheme(Context ctx, String v) { PrefsStore.setTheme(ctx, v); }
    static void setCompatGlycin(Context ctx, boolean v) { PrefsStore.setCompatGlycin(ctx, v); }
    static void setCompatSandbox(Context ctx, boolean v) { PrefsStore.setCompatSandbox(ctx, v); }
    static void setSyncMirrorsEnabled(Context ctx, boolean v) { PrefsStore.setSyncMirrorsEnabled(ctx, v); }
    static void setCustomUserAgent(Context ctx, String v) { PrefsStore.setCustomUserAgent(ctx, v); }
    static void setGithubMirrorConfig(Context ctx, String mode, String customUrl) { PrefsStore.setGithubMirrorConfig(ctx, mode, customUrl); }
    static void setGithubMirror(Context ctx, String v) { PrefsStore.setGithubMirror(ctx, v); }
    static void setStatusBarMode(Context ctx, String v) { PrefsStore.setStatusBarMode(ctx, v); }
    static void setCutoutMaxDp(Context ctx, int dp) { PrefsStore.setCutoutMaxDp(ctx, dp); }
    static void setImeMode(Context ctx, String v) { PrefsStore.setImeMode(ctx, v); }
    static void setBackMode(Context ctx, String v) { PrefsStore.setBackMode(ctx, v); }
    static void setTurnipHintDismissed(Context ctx, boolean v) { PrefsStore.setTurnipHintDismissed(ctx, v); }
    static void setStorageHintDismissed(Context ctx, boolean v) { PrefsStore.setStorageHintDismissed(ctx, v); }
    static void setBatteryHintDismissed(Context ctx, boolean v) { PrefsStore.setBatteryHintDismissed(ctx, v); }
    static void setKeepCpuAwakeEnabled(Context ctx, boolean enabled) { PrefsStore.setKeepCpuAwakeEnabled(ctx, enabled); }

    static String getTouchMode(Context ctx) { return PrefsStore.getTouchMode(ctx); }
    static void setTouchMode(Context ctx, String mode) { PrefsStore.setTouchMode(ctx, mode); }
    static boolean isTrackpadMode(Context ctx) { return PrefsStore.isTrackpadMode(ctx); }
    static void setTrackpadMode(Context ctx, boolean trackpad) { PrefsStore.setTrackpadMode(ctx, trackpad); }
    static float clampTrackpadSensitivity(float v) { return PrefsStore.clampTrackpadSensitivity(v); }
    static float getTrackpadSensitivity(Context ctx) { return PrefsStore.getTrackpadSensitivity(ctx); }
    static void setTrackpadSensitivity(Context ctx, float v) { PrefsStore.setTrackpadSensitivity(ctx, v); }
    static boolean isTrackpadNaturalScroll(Context ctx) { return PrefsStore.isTrackpadNaturalScroll(ctx); }
    static void setTrackpadNaturalScroll(Context ctx, boolean v) { PrefsStore.setTrackpadNaturalScroll(ctx, v); }
    static boolean isTrackpadTapClick(Context ctx) { return PrefsStore.isTrackpadTapClick(ctx); }
    static void setTrackpadTapClick(Context ctx, boolean v) { PrefsStore.setTrackpadTapClick(ctx, v); }
    static String inputControlsSummary(Context ctx) { return PrefsStore.inputControlsSummary(ctx); }
    static boolean isModRailEnabled(Context ctx) { return PrefsStore.isModRailEnabled(ctx); }
    static void setModRailEnabled(Context ctx, boolean v) { PrefsStore.setModRailEnabled(ctx, v); }
    static boolean isModRailRight(Context ctx) { return PrefsStore.isModRailRight(ctx); }
    static void setModRailRight(Context ctx, boolean v) { PrefsStore.setModRailRight(ctx, v); }
    static float getModRailY(Context ctx) { return PrefsStore.getModRailY(ctx); }
    static void setModRailY(Context ctx, float y) { PrefsStore.setModRailY(ctx, y); }
    static boolean isThreeFingerMmbEnabled(Context ctx) { return PrefsStore.isThreeFingerMmbEnabled(ctx); }
    static void setThreeFingerMmbEnabled(Context ctx, boolean v) { PrefsStore.setThreeFingerMmbEnabled(ctx, v); }

    static boolean isGamepadEnabled(Context ctx) { return PrefsStore.isGamepadEnabled(ctx); }
    static void setGamepadEnabled(Context ctx, boolean v) { PrefsStore.setGamepadEnabled(ctx, v); }
    static boolean isGamepadRumbleEnabled(Context ctx) { return PrefsStore.isGamepadRumbleEnabled(ctx); }
    static void setGamepadRumbleEnabled(Context ctx, boolean v) { PrefsStore.setGamepadRumbleEnabled(ctx, v); }
    static String gamepadSummary(Context ctx) { return PrefsStore.gamepadSummary(ctx); }

    static boolean isExtAutoProjectEnabled(Context ctx) { return PrefsStore.isExtAutoProjectEnabled(ctx); }
    static void setExtAutoProjectEnabled(Context ctx, boolean v) { PrefsStore.setExtAutoProjectEnabled(ctx, v); }
    static String normalizeExtResolution(String raw) { return PrefsStore.normalizeExtResolution(raw); }
    static String getExtResolution(Context ctx) { return PrefsStore.getExtResolution(ctx); }
    static void setExtResolution(Context ctx, String mode) { PrefsStore.setExtResolution(ctx, mode); }
    static boolean isExtOledDimEnabled(Context ctx) { return PrefsStore.isExtOledDimEnabled(ctx); }
    static void setExtOledDimEnabled(Context ctx, boolean v) { PrefsStore.setExtOledDimEnabled(ctx, v); }
    static String normalizeExtDockPos(String raw) { return PrefsStore.normalizeExtDockPos(raw); }
    static String getExtDockPos(Context ctx) { return PrefsStore.getExtDockPos(ctx); }
    static void setExtDockPos(Context ctx, String pos) { PrefsStore.setExtDockPos(ctx, pos); }
    static String normalizeExtHwKbdMode(String raw) { return PrefsStore.normalizeExtHwKbdMode(raw); }
    static String getExtHwKbdMode(Context ctx) { return PrefsStore.getExtHwKbdMode(ctx); }
    static void setExtHwKbdMode(Context ctx, String mode) { PrefsStore.setExtHwKbdMode(ctx, mode); }
    static String getExtFileDialogMode(Context ctx) { return PrefsStore.getExtFileDialogMode(ctx); }
    static void setExtFileDialogMode(Context ctx, String mode) { PrefsStore.setExtFileDialogMode(ctx, mode); }

    static String getExtTabletMode(Context ctx) { return PrefsStore.getExtTabletMode(ctx); }
    static void setExtTabletMode(Context ctx, String mode) { PrefsStore.setExtTabletMode(ctx, mode); }
    static boolean isExtTabletForceProportions(Context ctx) { return PrefsStore.isExtTabletForceProportions(ctx); }
    static void setExtTabletForceProportions(Context ctx, boolean v) { PrefsStore.setExtTabletForceProportions(ctx, v); }
    static float getExtTabletAreaScale(Context ctx) { return PrefsStore.getExtTabletAreaScale(ctx); }
    static void setExtTabletAreaScale(Context ctx, float scale) { PrefsStore.setExtTabletAreaScale(ctx, scale); }
    static String getExtTabletCursorStyle(Context ctx) { return PrefsStore.getExtTabletCursorStyle(ctx); }
    static void setExtTabletCursorStyle(Context ctx, String style) { PrefsStore.setExtTabletCursorStyle(ctx, style); }
    static boolean isExtTabletLeftHanded(Context ctx) { return PrefsStore.isExtTabletLeftHanded(ctx); }
    static void setExtTabletLeftHanded(Context ctx, boolean v) { PrefsStore.setExtTabletLeftHanded(ctx, v); }
    static boolean isExtTabletHideDockInPenOnly(Context ctx) { return PrefsStore.isExtTabletHideDockInPenOnly(ctx); }
    static void setExtTabletHideDockInPenOnly(Context ctx, boolean v) { PrefsStore.setExtTabletHideDockInPenOnly(ctx, v); }
    static boolean hasExtStylusBeenSeen(Context ctx) { return PrefsStore.hasExtStylusBeenSeen(ctx); }
    static void markExtStylusSeen(Context ctx) { PrefsStore.markExtStylusSeen(ctx); }

    static AudioOutputLogic.SavedPreference getAudioOutputPref(Context ctx) { return PrefsStore.getAudioOutputPref(ctx); }
    static void setAudioOutputPref(Context ctx, AudioOutputLogic.SavedPreference pref) { PrefsStore.setAudioOutputPref(ctx, pref); }

    static boolean isHudEnabled(Context ctx) { return PrefsStore.isHudEnabled(ctx); }
    static void setHudEnabled(Context ctx, boolean enabled) { PrefsStore.setHudEnabled(ctx, enabled); }
    static String getHudPosition(Context ctx) { return PrefsStore.getHudPosition(ctx); }
    static void setHudPosition(Context ctx, String pos) { PrefsStore.setHudPosition(ctx, pos); }
    static String hudPositionLabel(String pos) { return PrefsStore.hudPositionLabel(pos); }

    static boolean usesExternalStorageBinds(Context ctx, Instance instOrNull) {
        return PrefsStore.usesExternalStorageBinds(ctx, instOrNull);
    }
    static String defaultUserAgent() { return PrefsStore.defaultUserAgent(); }
    static String effectiveUserAgent(Context ctx) { return PrefsStore.effectiveUserAgent(ctx); }
    static List<MirrorLogic.MirrorSpec> getCustomMirrors(Context ctx) { return PrefsStore.getCustomMirrors(ctx); }
    static void saveCustomMirrors(Context ctx, List<MirrorLogic.MirrorSpec> list) { PrefsStore.saveCustomMirrors(ctx, list); }
    static List<MirrorLogic.ExtraCacheSpec> getExtraCaches(Context ctx) { return PrefsStore.getExtraCaches(ctx); }
    static void saveExtraCaches(Context ctx, List<MirrorLogic.ExtraCacheSpec> list) { PrefsStore.saveExtraCaches(ctx, list); }
    static boolean hasEnabledExtraCache(Context ctx) { return PrefsStore.hasEnabledExtraCache(ctx); }
    static int countManualMirrorInstances(Context ctx) { return PrefsStore.countManualMirrorInstances(ctx); }
    static MirrorLogic.MirrorSpec activeMirror(Context ctx) { return PrefsStore.activeMirror(ctx); }
    static MirrorLogic.MirrorSpec effectiveMirror(Context ctx, Instance inst) { return PrefsStore.effectiveMirror(ctx, inst); }
    static boolean isManualMirror(Context ctx, Instance inst) { return PrefsStore.isManualMirror(ctx, inst); }
    static String defaultBinds() { return PrefsStore.defaultBinds(); }
    static String getBindsRaw(Context ctx) { return PrefsStore.getBindsRaw(ctx); }
    static String[] parseBinds(String raw) { return PrefsStore.parseBinds(raw); }
    static String mirrorLabel(Context ctx) { return PrefsStore.mirrorLabel(ctx); }
    static String appLangLabel(Context ctx) { return PrefsStore.appLangLabel(ctx); }
    static String themeLabel(String t) { return PrefsStore.themeLabel(t); }
    static String statusBarModeLabel(String mode) { return PrefsStore.statusBarModeLabel(mode); }
    static String cutoutMaxDpLabel(int dp) { return PrefsStore.cutoutMaxDpLabel(dp); }
    static String imeModeLabel(String mode) { return PrefsStore.imeModeLabel(mode); }
    static String backModeLabel(String mode) { return PrefsStore.backModeLabel(mode); }

    /* ======================== STORE PREFS FACADE ======================== */

    static Set<String> getBuildWhitelist(Context ctx) { return StorePrefs.getBuildWhitelist(ctx); }
    static void setBuildWhitelist(Context ctx, Set<String> items) { StorePrefs.setBuildWhitelist(ctx, items); }
    static List<NixStoreLogic.SourceSpec> getCustomSources(Context ctx) { return StorePrefs.getCustomSources(ctx); }
    static void saveCustomSources(Context ctx, List<NixStoreLogic.SourceSpec> list) { StorePrefs.saveCustomSources(ctx, list); }
    static void clearSourceCacheRefs(Context ctx, String cacheId) { StorePrefs.clearSourceCacheRefs(ctx, cacheId); }
    static String getLastStoreSource(Context ctx) { return StorePrefs.getLastStoreSource(ctx); }
    static void setLastStoreSource(Context ctx, String sourceId) { StorePrefs.setLastStoreSource(ctx, sourceId); }
    static String sourcesSummary(Context ctx) { return StorePrefs.sourcesSummary(ctx); }

    /* ======================== SYSTEM SETTINGS INTENTS FACADE ======================== */

    static boolean hasAllFilesAccess(Context ctx) { return SystemSettingsIntents.hasAllFilesAccess(ctx); }
    static void openAllFilesAccessSettings(Activity act, int legacyReqCode) {
        SystemSettingsIntents.openAllFilesAccessSettings(act, legacyReqCode);
    }
    static boolean isIgnoringBatteryOptimizations(Context ctx) { return SystemSettingsIntents.isIgnoringBatteryOptimizations(ctx); }
    static void openBatteryOptimizationSettings(Activity act) { SystemSettingsIntents.openBatteryOptimizationSettings(act); }

    /* ======================== TURNIP STORE FACADE ======================== */

    static File hostTurnipDir(Context ctx) { return TurnipStore.hostTurnipDir(ctx); }
    static File hostTurnipFile(Context ctx) { return TurnipStore.hostTurnipFile(ctx); }
    static TurnipMeta getHostTurnipMeta(Context ctx) { return TurnipStore.getHostTurnipMeta(ctx); }
    static TurnipMeta getHostTurnipMeta(Context ctx, File f) { return TurnipStore.getHostTurnipMeta(ctx, f); }
    static String hostTurnipSummary(File f) { return TurnipStore.hostTurnipSummary(f); }
    static String hostTurnipSummaryWithMeta(Context ctx) { return TurnipStore.hostTurnipSummaryWithMeta(ctx); }
    static void importHostTurnipStream(Context ctx, InputStream in, String fallbackLabel) throws IOException {
        TurnipStore.importHostTurnipStream(ctx, in, fallbackLabel);
    }
    static void importHostTurnipZip(Context ctx, File zipFile, TurnipMeta meta) throws IOException {
        TurnipStore.importHostTurnipZip(ctx, zipFile, meta);
    }
    static void removeHostTurnip(Context ctx) { TurnipStore.removeHostTurnip(ctx); }
    static void resetHostTurnipBreaker(Context ctx) { TurnipStore.resetHostTurnipBreaker(ctx); }
    static String hostTurnipBlockedError(Context ctx) { return TurnipStore.hostTurnipBlockedError(ctx); }
    static HostTurnipAttempt beginHostTurnipLoad(Context ctx) { return TurnipStore.beginHostTurnipLoad(ctx); }
    static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) {
        TurnipStore.finishHostTurnipLoad(ctx, sha, loaded, err);
    }
    static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) { return TurnipStore.hasBuiltInGuestTurnip(ctx, rootfs); }
    static TurnipLogic.InstalledGuestInfo readInstalledGuestTurnip(Context ctx, Instance inst) {
        return TurnipStore.readInstalledGuestTurnip(ctx, inst);
    }
    static int countInstancesWithGuestTurnip(Context ctx, List<Instance> instances) {
        return TurnipStore.countInstancesWithGuestTurnip(ctx, instances);
    }
    static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) { return TurnipStore.probeHostGpuState(ctx); }
    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        return TurnipStore.probeGuestTurnipSource(ctx, inst);
    }
    static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) { return TurnipStore.classifyInstanceGpu(ctx, inst); }
    static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        return TurnipStore.classifyGlobalGpu(ctx, instances);
    }

    /* ======================== SHARED NIX STORE FACADE ======================== */

    static File sharedNixDir(Context ctx) { return SharedNixStore.sharedNixDir(ctx); }
    static boolean usesSharedNix(File rootfs) { return SharedNixStore.usesSharedNix(rootfs); }
    static String safeNixId(String id) { return SharedNixStore.safeNixId(id); }
    static void ensureSharedNix(Context ctx) { SharedNixStore.ensureSharedNix(ctx); }
    static String sharedNixBindSpec(Context ctx, File rootfs) { return SharedNixStore.sharedNixBindSpec(ctx, rootfs); }
    static String[] withSharedNixBind(Context ctx, File rootfs, String[] base) {
        return SharedNixStore.withSharedNixBind(ctx, rootfs, base);
    }
    static void syncInstanceNixLinks(Context ctx, Instance inst) { SharedNixStore.syncInstanceNixLinks(ctx, inst); }
    static void pinSharedGcRoot(Context ctx, String name, String storePath) { SharedNixStore.pinSharedGcRoot(ctx, name, storePath); }
    static void unpinSharedGcRoot(Context ctx, String name) { SharedNixStore.unpinSharedGcRoot(ctx, name); }
    static void removeInstanceNixRoots(Context ctx, String instId) { SharedNixStore.removeInstanceNixRoots(ctx, instId); }
    static boolean hasRuntimeGcRoot(Context ctx, String instanceId) { return SharedNixStore.hasRuntimeGcRoot(ctx, instanceId); }
    static long sharedNixSizeBytes(Context ctx) { return SharedNixStore.sharedNixSizeBytes(ctx); }
    static void enterNixLock() { SharedNixStore.enterNixLock(); }
    static void exitNixLock() { SharedNixStore.exitNixLock(); }
    static boolean isNixBusy() { return SharedNixStore.isNixBusy(); }
    static long getCachedSharedNixSize() { return SharedNixStore.getCachedSharedNixSize(); }
    static void setCachedSharedNixSize(long bytes) { SharedNixStore.setCachedSharedNixSize(bytes); }
    static void clearCachedSharedNixSize() { SharedNixStore.clearCachedSharedNixSize(); }
    static boolean hasSharedNixStoreEntries(Context ctx) { return SharedNixStore.hasSharedNixStoreEntries(ctx); }
    static boolean wipeSharedNixStore(Context ctx) { return SharedNixStore.wipeSharedNixStore(ctx); }

    static void collectGarbage(Context ctx, InstallListener listener) throws IOException {
        try { SharedNixStore.collectGarbage(ctx, listener); } catch (IOException e) { throw adaptIo(e); }
    }
    static GcResult collectGarbageWithResult(Context ctx, CancelToken cancel, InstallListener listener) throws IOException {
        try {
            return GcResult.from(SharedNixStore.collectGarbageWithResult(ctx, cancel, listener));
        } catch (IOException e) {
            throw adaptIo(e);
        }
    }

    /* ======================== FLAKE & RUNTIME CONFIG SYNC FACADE ======================== */

    static void syncBundledFlakeLock(Context ctx, File flakeDir) { FlakeAssetSync.syncBundledFlakeLock(ctx, flakeDir); }
    static String readAssetFlakeShaAndSync(Context ctx, File flakeDir, boolean hasRuntime) {
        return FlakeAssetSync.readAssetFlakeShaAndSync(ctx, flakeDir, hasRuntime);
    }
    static int checkFlakeTemplateStatus(Context ctx, Instance inst) { return FlakeAssetSync.checkFlakeTemplateStatus(ctx, inst); }
    static void applyBundledFlakeTemplate(Context ctx, Instance inst) throws IOException {
        FlakeAssetSync.applyBundledFlakeTemplate(ctx, inst);
    }
    static void dismissFlakeTemplateUpdate(Context ctx, Instance inst) { FlakeAssetSync.dismissFlakeTemplateUpdate(ctx, inst); }
    static void syncRuntimeConfig(Context ctx, Instance inst) { FlakeAssetSync.syncRuntimeConfig(ctx, inst); }
    static void syncAllInstalled(Context ctx) { FlakeAssetSync.syncAllInstalled(ctx); }
    static void syncRuntimeConfigAsync(Context ctx, Instance inst) { FlakeAssetSync.syncRuntimeConfigAsync(ctx, inst); }
    static void syncAllInstalledAsync(Context ctx) { FlakeAssetSync.syncAllInstalledAsync(ctx); }
    static void syncGlibcLoaderLink(File rootfs) { FlakeAssetSync.syncGlibcLoaderLink(rootfs); }
    static void syncGlibcToolsLinks(File rootfs) { FlakeAssetSync.syncGlibcToolsLinks(rootfs); }
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        return FlakeAssetSync.syncGuestUser(rootfs, username, shell, write);
    }
    static void syncPackageMirrors(Context ctx, Instance inst) { FlakeAssetSync.syncPackageMirrors(ctx, inst); }
    static void syncGuestTimezone(Context ctx, File rootfs) { FlakeAssetSync.syncGuestTimezone(ctx, rootfs); }

    /* ======================== INSTANCE PROVISIONER FACADE ======================== */

    static String deviceAbi() { return InstanceProvisioner.deviceAbi(); }
    static boolean isSupportedAbi() { return InstanceProvisioner.isSupportedAbi(); }
    static File imagesDir(Context ctx) { return InstanceProvisioner.imagesDir(ctx); }
    static File cachedBootstrapTar(Context ctx) { return InstanceProvisioner.cachedBootstrapTar(ctx); }
    static boolean isBootstrapCached(Context ctx) { return InstanceProvisioner.isBootstrapCached(ctx); }
    static void deleteBootstrapCache(Context ctx) { InstanceProvisioner.deleteBootstrapCache(ctx); }
    static File sharedSshDir(Context ctx) { return InstanceProvisioner.sharedSshDir(ctx); }
    static boolean ensureGuestSshMountpoint(File rootfs, String effHome) {
        return InstanceProvisioner.ensureGuestSshMountpoint(rootfs, effHome);
    }
    static String sharedSshBindSpec(Context ctx, Instance inst) { return InstanceProvisioner.sharedSshBindSpec(ctx, inst); }

    static File ensureBootstrapTar(Context ctx, boolean forceDownload, InstallListener listener) throws IOException {
        try { return InstanceProvisioner.ensureBootstrapTar(ctx, forceDownload, listener); } catch (IOException e) { throw adaptIo(e); }
    }
    static void ensureBrotli(Context ctx, Instance inst) throws IOException {
        try { InstanceProvisioner.ensureBrotli(ctx, inst); } catch (IOException e) { throw adaptIo(e); }
    }
    static void ensureBrotli(Context ctx, Instance inst, CancelToken cancel) throws IOException {
        try { InstanceProvisioner.ensureBrotli(ctx, inst, cancel); } catch (IOException e) { throw adaptIo(e); }
    }
    static void installRuntimeBase(Context ctx, Instance inst, InstallListener listener) throws IOException {
        try { InstanceProvisioner.installRuntimeBase(ctx, inst, listener); } catch (IOException e) { throw adaptIo(e); }
    }
    static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            InstallListener listener) throws IOException {
        try { InstanceProvisioner.installGuestTurnipFromFlake(ctx, inst, openglDriverAttr, listener); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static void installGuestTurnipFromFlake(Context ctx, Instance inst, String openglDriverAttr,
                                            CancelToken cancel, InstallListener listener) throws IOException {
        try { InstanceProvisioner.installGuestTurnipFromFlake(ctx, inst, openglDriverAttr, cancel, listener); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static void resetGuestTurnipToMesa(Context ctx, Instance inst, InstallListener listener) throws IOException {
        try { InstanceProvisioner.resetGuestTurnipToMesa(ctx, inst, listener); } catch (IOException e) { throw adaptIo(e); }
    }
    static void resetGuestTurnipToMesa(Context ctx, Instance inst, CancelToken cancel,
                                       InstallListener listener) throws IOException {
        try { InstanceProvisioner.resetGuestTurnipToMesa(ctx, inst, cancel, listener); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static Instance createInstance(Context ctx, String customName, String customUsername,
                                   InstallListener listener) throws IOException {
        try { return InstanceProvisioner.createInstance(ctx, customName, customUsername, listener); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static Instance createInstance(Context ctx, String customName, String customUsername,
                                   boolean sharedSsh, InstallListener listener) throws IOException {
        try { return InstanceProvisioner.createInstance(ctx, customName, customUsername, sharedSsh, listener); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        try { InstanceProvisioner.reinstallInstance(ctx, inst, listener); } catch (IOException e) { throw adaptIo(e); }
    }

    /* ======================== HTTP CLIENT FACADE ======================== */

    static Proxy parseProxy(String spec) { return HttpClient.parseProxy(spec); }
    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, CancelToken cancel) throws IOException {
        try { return HttpClient.openFollowingRedirects(ctx, urlStr, proxy, accept, cancel); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, CancelToken cancel) throws IOException {
        try { return HttpClient.openFollowingRedirects(ctx, urlStr, proxy, accept, ifNoneMatch, ifModifiedSince, cancel); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static HttpURLConnection openFollowingRedirects(Context ctx, String urlStr, Proxy proxy,
                                                    String accept, String ifNoneMatch,
                                                    String ifModifiedSince, int connectTimeoutMs,
                                                    CancelToken cancel) throws IOException {
        try {
            return HttpClient.openFollowingRedirects(ctx, urlStr, proxy, accept, ifNoneMatch, ifModifiedSince, connectTimeoutMs, cancel);
        } catch (IOException e) {
            throw adaptIo(e);
        }
    }
    static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      CancelToken cancel, DlProgress cb) throws IOException {
        try { HttpClient.downloadWithRedirects(ctx, urlStr, dest, proxy, cancel, cb); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static void downloadWithRedirects(Context ctx, String urlStr, File dest, Proxy proxy,
                                      int connectTimeoutMs, CancelToken cancel, DlProgress cb) throws IOException {
        try { HttpClient.downloadWithRedirects(ctx, urlStr, dest, proxy, connectTimeoutMs, cancel, cb); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static void streamUrl(Context ctx, String urlStr, Proxy proxy, CancelToken cancel,
                          StreamConsumer consumer) throws IOException {
        try { HttpClient.streamUrl(ctx, urlStr, proxy, cancel, consumer); } catch (IOException e) { throw adaptIo(e); }
    }
    static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, int maxBytes,
                                 CancelToken cancel) throws IOException {
        try { return HttpClient.fetchSmallText(ctx, urlStr, proxy, maxBytes, cancel); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static String fetchSmallText(Context ctx, String urlStr, Proxy proxy, String accept, int maxBytes,
                                 CancelToken cancel) throws IOException {
        try { return HttpClient.fetchSmallText(ctx, urlStr, proxy, accept, maxBytes, cancel); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static FetchTextResult fetchSmallTextConditional(Context ctx, String urlStr, Proxy proxy, String accept,
                                                     String ifNoneMatch, int maxBytes, int connectTimeoutMs,
                                                     CancelToken cancel) throws IOException {
        try {
            return FetchTextResult.from(HttpClient.fetchSmallTextConditional(
                ctx, urlStr, proxy, accept, ifNoneMatch, maxBytes, connectTimeoutMs, cancel));
        } catch (IOException e) {
            throw adaptIo(e);
        }
    }

    /* ======================== GUEST COMMAND RUNNER FACADE ======================== */

    static CmdResult runGuestCmdFull(Context ctx, File rootfs, String proxy, String cmd, int maxBytes,
                                     CancelToken cancel, Consumer<String> onLine) throws IOException {
        try {
            return CmdResult.from(GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy, cmd, maxBytes, cancel, onLine));
        } catch (IOException e) {
            throw adaptIo(e);
        }
    }
    static int runGuestCmdStream(Context ctx, File rootfs, String proxy, String cmd,
                                 CancelToken cancel, StreamConsumer consumer) throws IOException {
        try { return GuestCommandRunner.runGuestCmdStream(ctx, rootfs, proxy, cmd, cancel, consumer); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static long runGuestCmdStreamDetailed(Context ctx, File rootfs, String proxy, String cmd,
                                          CancelToken cancel, StreamConsumer consumer) throws IOException {
        try { return GuestCommandRunner.runGuestCmdStreamDetailed(ctx, rootfs, proxy, cmd, cancel, consumer); }
        catch (IOException e) { throw adaptIo(e); }
    }
    static ReliabilityMonitor.Incident recordGuestSigkill(Context ctx, String sourceLabel,
                                                          String instanceId, CmdResult r) {
        return GuestCommandRunner.recordGuestSigkill(ctx, sourceLabel, instanceId, r);
    }
    static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    CmdResult r, String message) {
        return GuestCommandException.from(GuestCommandRunner.guestCommandFailed(ctx, sourceLabel, instanceId, r, message));
    }
    static GuestCommandException guestCommandFailed(Context ctx, String sourceLabel, String instanceId,
                                                    int exitCode, boolean wasSignaled, String output,
                                                    String message) {
        return GuestCommandException.from(
            GuestCommandRunner.guestCommandFailed(ctx, sourceLabel, instanceId, exitCode, wasSignaled, output, message));
    }

    /* ======================== POSIX FS FACADE ======================== */

    static void deleteRecursive(File f) { PosixFs.deleteRecursive(f); }
    static boolean existsLstat(File f) { return PosixFs.existsLstat(f); }
    static String readlinkOrNull(File f) { return PosixFs.readlinkOrNull(f); }
    static void replaceSymlink(File link, String target) { PosixFs.replaceSymlink(link, target); }
    static void removeIfFileOrSymlink(File f) { PosixFs.removeIfFileOrSymlink(f); }
    static void replaceFileWithSymlinkAtomic(File link, String target) { PosixFs.replaceFileWithSymlinkAtomic(link, target); }
    static void copyAssetIfAbsent(Context ctx, String assetPath, File dst) { PosixFs.copyAssetIfAbsent(ctx, assetPath, dst); }
    static String readTrimmed(File f) { return PosixFs.readTrimmed(f); }
    static String sha256Hex(byte[] data) { return PosixFs.sha256Hex(data); }
    static String fileSha256(File f) { return PosixFs.fileSha256(f); }
    static void copyFileIfDiff(File src, File dst) { PosixFs.copyFileIfDiff(src, dst); }
    static boolean isSymlink(File f) { return PosixFs.isSymlink(f); }
    static void writeTextIfChanged(File f, String content) throws IOException { PosixFs.writeTextIfChanged(f, content); }
}
