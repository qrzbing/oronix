package today.honkai.oronix;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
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
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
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
    private static final AtomicLong TMP_SEQ = new AtomicLong();
    private static final String[][] STATE_GC_LINKS = {
        { "runtime", "runtime" },
        { "opengl-driver", "opengl-driver" },
        { "fonts.conf", "fonts-conf" }
    };

    private static final String[] DBUS_CONF_CANDIDATES = {
        "/root/.nix-profile/share/dbus-1/session.conf",
        RUNTIME_STATE + "/share/dbus-1/session.conf",
        "/nix/var/nix/profiles/default/share/dbus-1/session.conf"
    };

    private static final String[] ALSA_PLUGIN_DIR_CANDIDATES = {
        RUNTIME_STATE + "/lib/alsa-lib",
        "/root/.nix-profile/lib/alsa-lib",
        "/nix/var/nix/profiles/default/lib/alsa-lib"
    };

    private static final String[] ZONEINFO_DIR_CANDIDATES = {
        RUNTIME_STATE + "/share/zoneinfo",
        "/root/.nix-profile/share/zoneinfo",
        "/nix/var/nix/profiles/default/share/zoneinfo",
        "/usr/share/zoneinfo"
    };

    private static final String DEFAULT_FONTS_CONF_XML =
        "<?xml version=\"1.0\"?>\n"
        + "<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n"
        + "<fontconfig>\n"
        + "  <dir>/usr/share/fonts/android</dir>\n"
        + "  <dir>/root/.nix-profile/share/fonts</dir>\n"
        + "  <dir>" + RUNTIME_STATE + "/share/fonts</dir>\n"
        + "  <dir>/usr/share/fonts</dir>\n"
        + "  <dir>/root/.local/share/fonts</dir>\n"
        + "  <dir prefix=\"xdg\">fonts</dir>\n"
        + "  <cachedir prefix=\"xdg\">fontconfig</cachedir>\n"
        + "  <cachedir>/root/.cache/fontconfig</cachedir>\n"
        + "  <include ignore_missing=\"yes\">/root/.nix-profile/etc/fonts/conf.d</include>\n"
        + "  <include ignore_missing=\"yes\">" + RUNTIME_STATE + "/etc/fonts/conf.d</include>\n"
        /* Strong-bind generic families so fontconfig picks Latin + SC instead of defaulting to CJK KR. */
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>sans-serif</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>Noto Sans</string><string>Roboto</string><string>Noto Sans CJK SC</string></edit></match>\n"
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>serif</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>Noto Serif</string><string>Noto Serif CJK SC</string></edit></match>\n"
        /* Strong-bind monospace families so LANG=zh_CN does not promote proportional Noto Sans CJK SC ahead of them. */
        + "  <match target=\"pattern\"><test qual=\"any\" name=\"family\"><string>monospace</string></test>"
        + "<edit name=\"family\" mode=\"prepend\" binding=\"strong\">"
        + "<string>JetBrains Mono</string><string>Droid Sans Mono</string>"
        + "<string>Noto Sans Mono</string><string>Noto Sans Mono CJK SC</string></edit></match>\n"
        + "  <alias><family>monospace</family><prefer><family>Noto Sans CJK SC</family></prefer></alias>\n"
        + "</fontconfig>\n";

    private static final String NIX_PROFILE_SH =
        "export NIX_REMOTE=\n"
        + "export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
        + "export GC_NPROCS=\"${GC_NPROCS:-$(nproc 2>/dev/null || echo 1)}\"\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:" + RUNTIME_STATE + "/bin:*) ;;\n"
        + "  *) export PATH=\"" + RUNTIME_STATE + "/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "esac\n"
        + "case \":${PATH:-}:\" in\n"
        + "  *:/root/.nix-profile/bin:*) ;;\n"
        + "  *) export PATH=\"/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "esac\n"
        + "case \":${XDG_DATA_DIRS:-}:\" in\n"
        + "  *:/root/.local/share:*) ;;\n"
        + "  *)\n"
        /* Resolve profile symlink once so Qt/GTK icon scans hit immutable /nix/store directly. */
        + "    _oronix_np_share=/root/.nix-profile/share\n"
        + "    if _oronix_np_real=\"$(readlink -f /root/.nix-profile 2>/dev/null)\" && [ -n \"$_oronix_np_real\" ]; then\n"
        + "      _oronix_np_share=\"${_oronix_np_real}/share\"\n"
        + "    fi\n"
        + "    export XDG_DATA_DIRS=\"/root/.local/share:${_oronix_np_share}:" + RUNTIME_STATE + "/share:/nix/var/nix/profiles/default/share:/usr/local/share:/usr/share${XDG_DATA_DIRS:+:$XDG_DATA_DIRS}\"\n"
        + "    unset _oronix_np_share _oronix_np_real\n"
        + "    ;;\n"
        + "esac\n"
        + DesktopLogic.buildXdgConfigDirsProfile(RUNTIME_STATE)
        + "if [ -n \"${HOME:-}\" ] && [ \"$HOME\" != /root ]; then\n"
        + "  case \":${PATH:-}:\" in\n"
        + "    *:\"$HOME/.local/bin\":*) ;;\n"
        + "    *) export PATH=\"$HOME/.local/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
        + "  esac\n"
        + "  case \":${XDG_DATA_DIRS:-}:\" in\n"
        + "    *:\"$HOME/.local/share\":*) ;;\n"
        + "    *) export XDG_DATA_DIRS=\"$HOME/.local/share:$XDG_DATA_DIRS\" ;;\n"
        + "  esac\n"
        + "fi\n"
        + "for _oronix_gs in /root/.nix-profile/share/gsettings-schemas/*/glib-2.0/schemas " + RUNTIME_STATE + "/share/gsettings-schemas/*/glib-2.0/schemas; do\n"
        + "  if [ -d \"$_oronix_gs\" ]; then\n"
        + "    _oronix_gd=\"${_oronix_gs%/glib-2.0/schemas}\"\n"
        + "    case \":${XDG_DATA_DIRS}:\" in\n"
        + "      *:\"$_oronix_gd\":*) ;;\n"
        + "      *) export XDG_DATA_DIRS=\"$_oronix_gd:$XDG_DATA_DIRS\" ;;\n"
        + "    esac\n"
        + "  fi\n"
        + "done\n"
        + "unset _oronix_gs _oronix_gd\n"
        + "if [ -z \"${FONTCONFIG_FILE:-}\" ]; then\n"
        + "  if [ -r " + STATE_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + STATE_FONTS_CONF + "\n"
        + "  elif [ -r " + DEFAULT_FONTS_CONF + " ]; then\n"
        + "    export FONTCONFIG_FILE=" + DEFAULT_FONTS_CONF + "\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -z \"${LOCALE_ARCHIVE:-}\" ]; then\n"
        + "  if [ -r /root/.nix-profile/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=/root/.nix-profile/lib/locale/locale-archive\n"
        + "  elif [ -r " + RUNTIME_STATE + "/lib/locale/locale-archive ]; then\n"
        + "    export LOCALE_ARCHIVE=" + RUNTIME_STATE + "/lib/locale/locale-archive\n"
        + "  fi\n"
        + "fi\n"
        + "if [ -x /root/.nix-profile/bin/bash ]; then\n"
        + "  export SHELL=/root/.nix-profile/bin/bash\n"
        + "elif [ -x " + RUNTIME_STATE + "/bin/bash ]; then\n"
        + "  export SHELL=" + RUNTIME_STATE + "/bin/bash\n"
        + "fi\n"
        + "if [ -r " + NIX_LD_DIR + "/lib/ld.so ]; then\n"
        + "  export NIX_LD=\"${NIX_LD:-" + NIX_LD_DIR + "/lib/ld.so}\"\n"
        + "  export NIX_LD_LIBRARY_PATH=\"${NIX_LD_LIBRARY_PATH:-" + NIX_LD_DIR + "/lib}\"\n"
        + "fi\n";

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
        return TurnipLogic.migrateGithubMirrorMode(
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
        if (TurnipLogic.GH_MIRROR_MODE_CUSTOM.equals(mode)) {
            return getGithubCustomMirror(ctx);
        }
        if (TurnipLogic.GH_MIRROR_MODE_AUTO.equals(mode) && I18n.isChinese() && getProxy(ctx).isEmpty()) {
            return TurnipLogic.firstHealthyPublicMirror(TurnipLogic.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
        }
        return "";
    }

    static List<TurnipLogic.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl, String effectiveProxy) {
        return TurnipLogic.buildGithubCandidateUrls(
            targetUrl, getGithubMirrorMode(ctx), getGithubCustomMirror(ctx),
            I18n.isChinese(), effectiveProxy,
            TurnipLogic.SHARED_MIRROR_COOLDOWN, System.currentTimeMillis());
    }

    static String githubMirrorSummaryLabel(Context ctx, String effectiveProxy) {
        String mode = getGithubMirrorMode(ctx);
        if (TurnipLogic.GH_MIRROR_MODE_CUSTOM.equals(mode)) return I18n.t(S.main_net_mirrored);
        if (TurnipLogic.GH_MIRROR_MODE_DIRECT.equals(mode)) return I18n.t(S.main_net_direct);
        return TurnipLogic.shouldPreferCnAtomListing(mode, I18n.isChinese(), effectiveProxy)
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
        if (TurnipLogic.GH_MIRROR_MODE_CUSTOM.equals(mode)) {
            String norm = MirrorLogic.normalizeUrl(customUrl);
            if (!norm.isEmpty()) {
                ed.putString(KEY_GITHUB_MIRROR_MODE, TurnipLogic.GH_MIRROR_MODE_CUSTOM)
                    .putString(KEY_GITHUB_MIRROR, norm);
            } else {
                ed.putString(KEY_GITHUB_MIRROR_MODE, TurnipLogic.GH_MIRROR_MODE_DIRECT)
                    .putString(KEY_GITHUB_MIRROR, "");
            }
        } else if (TurnipLogic.GH_MIRROR_MODE_DIRECT.equals(mode)) {
            ed.putString(KEY_GITHUB_MIRROR_MODE, TurnipLogic.GH_MIRROR_MODE_DIRECT)
                .putString(KEY_GITHUB_MIRROR, "");
        } else {
            ed.putString(KEY_GITHUB_MIRROR_MODE, TurnipLogic.GH_MIRROR_MODE_AUTO);
        }
        ed.apply();
    }

    static void setGithubMirror(Context ctx, String v) {
        String norm = MirrorLogic.normalizeUrl(v);
        setGithubMirrorConfig(ctx,
            norm.isEmpty() ? TurnipLogic.GH_MIRROR_MODE_DIRECT : TurnipLogic.GH_MIRROR_MODE_CUSTOM,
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

    static File sharedTurnipFile(Context ctx) {
        return new File(new File(ctx.getApplicationContext().getFilesDir(), "turnip"), "libvulkan_freedreno.so");
    }

    private static final String HOST_TURNIP_ACTIVE_FILE = "active-host-turnip.txt";
    private static final Object HOST_TURNIP_LOCK = new Object();

    static File hostTurnipDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "turnip-host");
    }

    static File hostTurnipFile(Context ctx) {
        File dir = hostTurnipDir(ctx);
        synchronized (HOST_TURNIP_LOCK) {
            String activeName = readTrimmed(new File(dir, HOST_TURNIP_ACTIVE_FILE));
            if (TurnipLogic.isSafeHostTurnipFileName(activeName)) {
                File active = new File(dir, activeName);
                if (active.isFile() && !isSymlink(active)) return active;
            }
            File legacy = new File(dir, "libvulkan_freedreno.so");
            if (legacy.isFile() && !isSymlink(legacy)) {
                String sha = fileSha256(legacy);
                String hashedName = TurnipLogic.hostTurnipFileName(sha);
                if (!hashedName.equals("libvulkan_freedreno.so")) {
                    File hashed = new File(dir, hashedName);
                    try {
                        if (hashed.isFile() && !isSymlink(hashed) && sha.equals(fileSha256(hashed))) {
                            legacy.delete();
                        } else {
                            Os.rename(legacy.getPath(), hashed.getPath());
                        }
                        writeActiveHostTurnipName(dir, hashedName);
                        return hashed;
                    } catch (Throwable ignored) {}
                }
                return legacy;
            }
            return legacy;
        }
    }

    private static void writeActiveHostTurnipName(File dir, String fileName) throws IOException {
        File target = new File(dir, HOST_TURNIP_ACTIVE_FILE);
        File tmp = new File(dir, "." + HOST_TURNIP_ACTIVE_FILE + "." + TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((fileName + "\n").getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            try {
                Os.rename(tmp.getPath(), target.getPath());
            } catch (ErrnoException e) {
                throw new IOException(e.getMessage(), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static File commitHostTurnipStaged(Context app, File stage) throws IOException {
        File dir = hostTurnipDir(app);
        String sha = fileSha256(stage);
        if (sha.isEmpty()) throw new IOException(I18n.t(S.distro_err_write_driver, "sha256 failed"));
        String hashedName = TurnipLogic.hostTurnipFileName(sha);
        File dst = new File(dir, hashedName);
        synchronized (HOST_TURNIP_LOCK) {
            try {
                Os.rename(stage.getPath(), dst.getPath());
            } catch (ErrnoException e) {
                throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
            }
            writeActiveHostTurnipName(dir, hashedName);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f == null) continue;
                    String fn = f.getName();
                    if (!fn.equals(hashedName) && fn.startsWith("libvulkan_freedreno") && fn.endsWith(".so")) {
                        f.delete();
                    }
                }
            }
            return dst;
        }
    }

    static File instanceTurnipFile(Instance inst) {
        return new File(inst.rootfsDir(), "opt/turnip/libvulkan_freedreno.so");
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
            if (!tag.isEmpty()) return variant.isEmpty() ? tag : (tag + " · " + variant);
            return label;
        }

        TurnipMeta withSha(String newSha) {
            return new TurnipMeta(repo, tag, asset, variant, label, newSha);
        }
    }

    static String turnipSlot(boolean host, Instance instOrNull) {
        if (host) return "host";
        return instOrNull != null ? ("guest_" + safeNixId(instOrNull.id)) : "guest_shared";
    }

    static TurnipMeta getTurnipMeta(Context ctx, File f, String slot) {
        if (f == null || !f.isFile() || isSymlink(f)) return null;
        return getTurnipMetaForSha(ctx, fileSha256(f), slot);
    }

    private static TurnipMeta getTurnipMetaForSha(Context ctx, String fileSha, String slot) {
        if (fileSha == null || fileSha.isEmpty()) return null;
        String raw = prefs(ctx).getString(KEY_TURNIP_META_PREFIX + slot, "");
        if (raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            if (!fileSha.equals(o.optString("sha", ""))) return null;
            return new TurnipMeta(o.optString("repo", ""), o.optString("tag", ""),
                o.optString("asset", ""), o.optString("variant", ""), o.optString("label", ""), fileSha);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void saveTurnipMeta(Context ctx, String slot, TurnipMeta meta) {
        if (meta == null || meta.sha.isEmpty()) return;
        try {
            JSONObject o = new JSONObject()
                .put("repo", meta.repo).put("tag", meta.tag).put("asset", meta.asset)
                .put("variant", meta.variant).put("label", meta.label).put("sha", meta.sha);
            prefs(ctx).edit().putString(KEY_TURNIP_META_PREFIX + slot, o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static void clearTurnipMeta(Context ctx, String slot) {
        prefs(ctx).edit().remove(KEY_TURNIP_META_PREFIX + slot).apply();
    }

    static String turnipSummary(File f) {
        if (f == null || !f.isFile() || isSymlink(f)) return "";
        String sha = fileSha256(f);
        return InstanceStore.formatBytes(f.length())
            + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
    }

    static String turnipSummaryWithMeta(Context ctx, File f, String slot) {
        if (f == null || !f.isFile() || isSymlink(f)) return "";
        String sha = fileSha256(f);
        String base = InstanceStore.formatBytes(f.length())
            + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
        TurnipMeta meta = getTurnipMetaForSha(ctx, sha, slot);
        String name = meta != null ? meta.displayName() : "";
        return name.isEmpty() ? base : (name + " · " + base);
    }

    private static void importTurnipFile(InputStream in, File dst, boolean host) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        File tmp = new File(parent, dst.getName() + ".tmp");
        byte[] head = new byte[MirrorLogic.TURNIP_PROBE_BYTES];
        int headLen = 0;
        long total = 0;
        boolean committed = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MirrorLogic.TURNIP_MAX_BYTES) {
                        throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                    }
                    if (headLen < head.length) {
                        int take = Math.min(n, head.length - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (total == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            String err = host
                ? MirrorLogic.validateHostTurnipElf(head, headLen)
                : MirrorLogic.validateGuestTurnipElf(head, headLen);
            if (err != null) throw new IOException(err);
            if (host) {
                try { Os.chmod(tmp.getPath(), 0444); } catch (Throwable ignored) {}
            }
            try {
                Os.rename(tmp.getPath(), dst.getPath());
            } catch (ErrnoException e) {
                throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static String readZipEntryTextCapped(ZipFile zf, ZipEntry entry, int maxBytes) throws IOException {
        try (InputStream in = zf.getInputStream(entry)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) return "";
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String importTurnipZipFile(File zipFile, File dst, boolean host) throws IOException {
        try (ZipFile zf = new ZipFile(zipFile)) {
            List<String> names = new ArrayList<>();
            ZipEntry metaEntry = null;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                names.add(name);
                if (!e.isDirectory() && metaEntry == null && "meta.json".equalsIgnoreCase(MirrorLogic.baseName(name.replace('\\', '/')))) {
                    metaEntry = e;
                }
            }
            String metaLib = "";
            String metaName = "";
            if (metaEntry != null) {
                try {
                    String txt = readZipEntryTextCapped(zf, metaEntry, 64 * 1024);
                    if (!txt.isEmpty()) {
                        JSONObject o = new JSONObject(txt);
                        metaLib = o.optString("libraryName", "").trim();
                        metaName = o.optString("name", "").trim();
                    }
                } catch (Throwable ignored) {}
            }
            String chosen = MirrorLogic.chooseTurnipZipEntry(names, metaLib);
            ZipEntry soEntry = chosen != null ? zf.getEntry(chosen) : null;
            if (soEntry == null || soEntry.isDirectory()) {
                throw new IOException(I18n.t(S.distro_err_zip_no_so));
            }
            try (InputStream in = zf.getInputStream(soEntry)) {
                importTurnipFile(in, dst, host);
            }
            return metaName;
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        }
    }

    private static File prepareTurnipDest(Context app, boolean host, Instance instOrNull) throws IOException {
        if (host && !"arm64-v8a".equals(deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, deviceAbi()));
        }
        if (!host) ensureSharedNix(app);
        File dst;
        if (host) {
            dst = new File(hostTurnipDir(app), "libvulkan_freedreno.stage." + TMP_SEQ.incrementAndGet() + ".tmp");
        } else {
            dst = instOrNull != null ? instanceTurnipFile(instOrNull) : sharedTurnipFile(app);
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        return dst;
    }

    private static void finalizeTurnipInstall(Context app, boolean host, Instance instOrNull, File dst, TurnipMeta meta) {
        String slot = turnipSlot(host, instOrNull);
        String sha = fileSha256(dst);
        if (meta != null && !sha.isEmpty()) saveTurnipMeta(app, slot, meta.withSha(sha));
        else clearTurnipMeta(app, slot);
        if (host) resetHostTurnipBreaker(app);
        else if (instOrNull != null) syncRuntimeConfig(app, instOrNull);
        else syncAllInstalled(app);
    }

    /** Imports either a raw .so or a Turnip .zip archive (auto-detected by magic bytes). */
    static void importTurnipStream(Context ctx, boolean host, Instance instOrNull,
                                   InputStream in, String fallbackLabel) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        Context app = ctx.getApplicationContext();
        File dst = prepareTurnipDest(app, host, instOrNull);
        boolean committed = false;
        try {
            PushbackInputStream pb = new PushbackInputStream(in, 4);
            byte[] magic = new byte[4];
            int got = 0;
            while (got < 4) {
                int r = pb.read(magic, got, 4 - got);
                if (r <= 0) break;
                got += r;
            }
            if (got == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            pb.unread(magic, 0, got);
            String label = fallbackLabel != null ? fallbackLabel.trim() : "";
            if (MirrorLogic.isZipHeader(magic, got)) {
                File tmpZip = new File(dst.getParentFile(), dst.getName() + ".zip.tmp");
                try {
                    try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpZip), 65536)) {
                        byte[] buf = new byte[65536];
                        long total = 0;
                        int n;
                        while ((n = pb.read(buf)) > 0) {
                            total += n;
                            if (total > MirrorLogic.TURNIP_MAX_BYTES) {
                                throw new IOException(I18n.t(S.distro_err_zip_too_large));
                            }
                            out.write(buf, 0, n);
                        }
                    }
                    String metaName = importTurnipZipFile(tmpZip, dst, host);
                    if (!metaName.isEmpty()) label = metaName;
                } finally {
                    tmpZip.delete();
                }
            } else {
                importTurnipFile(pb, dst, host);
            }
            File finalDst = host ? commitHostTurnipStaged(app, dst) : dst;
            committed = true;
            TurnipMeta meta = label.isEmpty() ? null : new TurnipMeta("", "", "", "", label, "");
            finalizeTurnipInstall(app, host, instOrNull, finalDst, meta);
        } finally {
            if (host && !committed) dst.delete();
        }
    }

    static void importTurnipZip(Context ctx, boolean host, Instance instOrNull,
                                File zipFile, TurnipMeta meta) throws IOException {
        Context app = ctx.getApplicationContext();
        File dst = prepareTurnipDest(app, host, instOrNull);
        boolean committed = false;
        try {
            importTurnipZipFile(zipFile, dst, host);
            File finalDst = host ? commitHostTurnipStaged(app, dst) : dst;
            committed = true;
            finalizeTurnipInstall(app, host, instOrNull, finalDst, meta);
        } finally {
            if (host && !committed) dst.delete();
        }
    }

    static void removeHostTurnip(Context ctx) {
        Context app = ctx.getApplicationContext();
        File dir = hostTurnipDir(app);
        synchronized (HOST_TURNIP_LOCK) {
            new File(dir, HOST_TURNIP_ACTIVE_FILE).delete();
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && f.getName().startsWith("libvulkan_freedreno") && f.getName().endsWith(".so")) {
                        f.delete();
                    }
                }
            }
        }
        clearTurnipMeta(app, turnipSlot(true, null));
        resetHostTurnipBreaker(app);
    }

    static void resetHostTurnipBreaker(Context ctx) {
        prefs(ctx).edit()
            .remove(KEY_HOST_TURNIP_PENDING)
            .remove(KEY_HOST_TURNIP_BLOCKED)
            .remove(KEY_HOST_TURNIP_ERR)
            .commit();
    }

    static String hostTurnipBlockedError(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || isSymlink(f)) return "";
        String sha = fileSha256(f);
        if (sha.isEmpty()) return "";
        SharedPreferences sp = prefs(ctx);
        if (sha.equals(sp.getString(KEY_HOST_TURNIP_BLOCKED, ""))) {
            String raw = sp.getString(KEY_HOST_TURNIP_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        if (sha.equals(sp.getString(KEY_HOST_TURNIP_PENDING, ""))) {
            return I18n.t(S.distro_turnip_blocked_crash);
        }
        return "";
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

    /** Persists a synchronous pending marker before dlopen so a native crash trips the circuit breaker next launch. */
    static HostTurnipAttempt beginHostTurnipLoad(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || isSymlink(f)) {
            if (prefs(ctx).contains(KEY_HOST_TURNIP_PENDING)) {
                prefs(ctx).edit().remove(KEY_HOST_TURNIP_PENDING).commit();
            }
            return null;
        }
        String sha = fileSha256(f);
        if (sha.isEmpty()) return null;
        SharedPreferences sp = prefs(ctx);
        if (sha.equals(sp.getString(KEY_HOST_TURNIP_PENDING, ""))) {
            sp.edit()
                .remove(KEY_HOST_TURNIP_PENDING)
                .putString(KEY_HOST_TURNIP_BLOCKED, sha)
                .putString(KEY_HOST_TURNIP_ERR, "__CRASH__")
                .commit();
            return new HostTurnipAttempt(null, sha, true);
        }
        if (sha.equals(sp.getString(KEY_HOST_TURNIP_BLOCKED, ""))) {
            return new HostTurnipAttempt(null, sha, false);
        }
        sp.edit().putString(KEY_HOST_TURNIP_PENDING, sha).commit();
        return new HostTurnipAttempt(f.getAbsolutePath(), sha, false);
    }

    static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) {
        if (sha == null || sha.isEmpty()) return;
        SharedPreferences.Editor ed = prefs(ctx).edit().remove(KEY_HOST_TURNIP_PENDING);
        if (loaded) {
            ed.remove(KEY_HOST_TURNIP_BLOCKED).remove(KEY_HOST_TURNIP_ERR);
        } else {
            String msg = (err != null && !err.trim().isEmpty()) ? err.trim() : "__LOAD__";
            ed.putString(KEY_HOST_TURNIP_BLOCKED, sha).putString(KEY_HOST_TURNIP_ERR, msg);
        }
        ed.commit();
    }

    static void removeGuestTurnip(Context ctx, Instance instOrNull) {
        Context app = ctx.getApplicationContext();
        clearTurnipMeta(app, turnipSlot(false, instOrNull));
        if (instOrNull != null) {
            instanceTurnipFile(instOrNull).delete();
            new File(instOrNull.rootfsDir(),
                MirrorLogic.FLAKE_DIR_PATH.substring(1) + "/turnip/libvulkan_freedreno.so").delete();
            syncRuntimeConfig(app, instOrNull);
        } else {
            File shared = sharedTurnipFile(app);
            File dir = shared.getParentFile();
            if (dir != null) dir.mkdirs();
            shared.delete();
            syncAllInstalled(app);
        }
    }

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
            File dstTurnip = sharedTurnipFile(app);
            File turnipDir = dstTurnip.getParentFile();
            if (turnipDir != null && !turnipDir.exists()) {
                File legacyTurnip = new File(app.getFilesDir(), "distros/nix/opt/turnip/libvulkan_freedreno.so");
                if (legacyTurnip.isFile() && !isSymlink(legacyTurnip)) {
                    copyFileIfDiff(legacyTurnip, dstTurnip);
                } else {
                    turnipDir.mkdirs();
                }
            }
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

    /** Pins per-instance profile and runtime GC roots directly inside shared /nix so cross-instance GC cannot drop them. */
    static void syncInstanceNixLinks(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory() || !usesSharedNix(rootfs)) return;
        File shared = sharedNixDir(ctx);
        String safeId = safeNixId(inst.id);
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
            File profDirHost = new File(shared, "var/nix/profiles/oronix/" + safeId);
            File gcDirHost = new File(shared, "var/nix/gcroots/oronix/" + safeId);
            profDirHost.mkdirs();
            gcDirHost.mkdirs();

            boolean prunedLegacyAuto = false;
            String profGuest = MirrorLogic.nixInstanceProfilePath(safeId);
            File rootProf = new File(rootfs, "root/.nix-profile");
            String curProf = readlinkOrNull(rootProf);
            if (MirrorLogic.LEGACY_NIX_PROFILE.equals(curProf)
                    && !existsLstat(new File(profDirHost, "profile"))) {
                File oldDir = new File(shared, "var/nix/profiles/per-user/root");
                File[] entries = oldDir.listFiles();
                if (entries != null) {
                    for (File e : entries) {
                        String n = e.getName();
                        if ("profile".equals(n) || n.startsWith("profile-")) {
                            e.renameTo(new File(profDirHost, n));
                        }
                    }
                    prunedLegacyAuto = true;
                }
            }
            if (needsProfileLink(rootProf, curProf, profGuest)) {
                replaceSymlink(rootProf, profGuest);
            }
            String user = inst.effectiveUsername();
            if (!user.isEmpty()) {
                File userHome = new File(rootfs, "home/" + user);
                if (userHome.isDirectory()) {
                    File userProf = new File(userHome, ".nix-profile");
                    if (needsProfileLink(userProf, readlinkOrNull(userProf), profGuest)) {
                        replaceSymlink(userProf, profGuest);
                    }
                }
            }

            File stateDir = new File(rootfs, "root/.local/state/oronix");
            for (String[] pair : STATE_GC_LINKS) {
                File stateLink = new File(stateDir, pair[0]);
                File gcLink = new File(gcDirHost, pair[1]);
                String gcGuest = MirrorLogic.nixInstanceGcRootPath(safeId, pair[1]);
                String cur = readlinkOrNull(stateLink);
                if (cur != null && cur.startsWith("/nix/store/")) {
                    if (!existsLstat(gcLink)) replaceSymlink(gcLink, cur);
                    replaceSymlink(stateLink, gcGuest);
                    prunedLegacyAuto = true;
                } else if (existsLstat(gcLink) && !gcGuest.equals(cur)) {
                    replaceSymlink(stateLink, gcGuest);
                }
            }
            if (prunedLegacyAuto) pruneLegacyAutoGcRoots(shared);
            } finally {
                exitNixLock();
            }
        }
    }

    private static boolean needsProfileLink(File link, String cur, String target) {
        return !existsLstat(link)
            || MirrorLogic.LEGACY_NIX_PROFILE.equals(cur)
            || (cur != null && cur.startsWith(MirrorLogic.NIX_PROFILES_ROOT + "/") && !target.equals(cur));
    }

    private static void pruneLegacyAutoGcRoots(File shared) {
        File autoDir = new File(shared, "var/nix/gcroots/auto");
        File[] entries = autoDir.listFiles();
        if (entries == null) return;
        for (File e : entries) {
            String t = readlinkOrNull(e);
            if (t != null && (t.startsWith("/root/.local/state/oronix/")
                    || t.startsWith("/nix/var/nix/profiles/per-user/root/"))) {
                e.delete();
            }
        }
    }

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
    private static final String FLAKE_APPLIED_MARKER = ".applied-flake-sha256";
    private static final String FLAKE_DISMISSED_MARKER = ".dismissed-template-sha256";
    private static final String TURNIP_APPLIED_MARKER = ".applied-turnip-sha256";

    static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return false;
        if (ctx != null) sharedNixDir(ctx);
        File icd = AppCatalog.resolveGuestPath(rootfs, DEFAULT_VK_ICD);
        if (icd == null || !icd.isFile()) return false;
        File siblingMarker = icd.getParentFile() != null
            ? new File(icd.getParentFile(), TurnipLogic.ORONIX_TURNIP_MARKER_NAME) : null;
        File guestMarker = AppCatalog.resolveGuestPath(rootfs, DEFAULT_VK_ICD_MARKER);
        boolean hasMarker = (siblingMarker != null && siblingMarker.exists())
            || (guestMarker != null && guestMarker.exists());
        if (TurnipLogic.isOronixTurnipIcd(hasMarker, icd.getPath(), null)) return true;
        String json = "";
        if (icd.length() > 0 && icd.length() <= 8192) {
            json = readTrimmed(icd);
        }
        return TurnipLogic.isOronixTurnipIcd(false, icd.getPath(), json);
    }

    static TurnipLogic.HostGpuState probeHostGpuState(Context ctx, boolean hasGuestTurnip) {
        File hostFile = hostTurnipFile(ctx);
        boolean hasHost = hostFile.isFile() && !isSymlink(hostFile) && hostFile.length() > 0;
        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (Build.VERSION.SDK_INT < 29) {
                return (hasHost || hasGuestTurnip)
                    ? TurnipLogic.HostGpuState.API_UNSUPPORTED
                    : TurnipLogic.HostGpuState.MISSING;
            }
            if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
            if (!hostTurnipBlockedError(ctx).isEmpty()) return TurnipLogic.HostGpuState.BLOCKED;
            return TurnipLogic.HostGpuState.RUNTIME_FAILED;
        }
        if (Build.VERSION.SDK_INT < 29 && (hasHost || hasGuestTurnip)) {
            return TurnipLogic.HostGpuState.API_UNSUPPORTED;
        }
        if (!hasHost) return TurnipLogic.HostGpuState.MISSING;
        if (!hostTurnipBlockedError(ctx).isEmpty()) return TurnipLogic.HostGpuState.BLOCKED;
        return TurnipLogic.HostGpuState.READY_IDLE;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GuestTurnipSource.NONE;
        String custom = (inst.vkIcd != null ? inst.vkIcd : getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        File instFile = instanceTurnipFile(inst);
        if (instFile.isFile() && !isSymlink(instFile)) return TurnipLogic.GuestTurnipSource.INSTANCE_OVERRIDE;
        File sharedFile = sharedTurnipFile(ctx);
        if (sharedFile.isFile() && !isSymlink(sharedFile)) return TurnipLogic.GuestTurnipSource.SHARED;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            sharedNixDir(ctx);
            File fb = AppCatalog.resolveGuestPath(rf, FALLBACK_VK_ICD);
            if (fb != null && fb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        }
        return TurnipLogic.GuestTurnipSource.NONE;
    }

    static String desiredGuestTurnipSha(Context ctx, Instance inst) {
        if (inst == null) return "";
        File instFile = instanceTurnipFile(inst);
        if (instFile.isFile() && !isSymlink(instFile)) return fileSha256(instFile);
        File sharedFile = sharedTurnipFile(ctx);
        if (sharedFile.isFile() && !isSymlink(sharedFile)) return fileSha256(sharedFile);
        return "";
    }

    static TurnipLogic.TurnipSyncState checkGuestTurnipSyncState(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.TurnipSyncState.CLEAN;
        if (probeGuestTurnipSource(ctx, inst) == TurnipLogic.GuestTurnipSource.CUSTOM_ICD) {
            return TurnipLogic.TurnipSyncState.CLEAN;
        }
        File rootfs = inst.rootfsDir();
        if (!new File(rootfs, "usr/bin/nix").exists()) return TurnipLogic.TurnipSyncState.CLEAN;
        boolean hasRuntime = hasRuntimeGcRoot(ctx, inst.id);
        if (!hasRuntime) return TurnipLogic.TurnipSyncState.CLEAN;
        boolean builtIn = hasBuiltInGuestTurnip(ctx, rootfs);
        String desired = desiredGuestTurnipSha(ctx, inst);
        File appliedFile = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1) + "/" + TURNIP_APPLIED_MARKER);
        String applied = readTrimmed(appliedFile);
        return TurnipLogic.classifyGuestTurnipSync(desired, applied, builtIn, hasRuntime);
    }

    static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GpuState.SW_SHM;
        TurnipLogic.GuestTurnipSource guest = probeGuestTurnipSource(ctx, inst);
        boolean builtIn = hasBuiltInGuestTurnip(ctx, inst.rootfsDir());
        TurnipLogic.TurnipSyncState sync = (guest == TurnipLogic.GuestTurnipSource.CUSTOM_ICD)
            ? TurnipLogic.TurnipSyncState.CLEAN
            : checkGuestTurnipSyncState(ctx, inst);
        boolean hasAnyGuest = guest != TurnipLogic.GuestTurnipSource.NONE || builtIn;
        TurnipLogic.HostGpuState host = probeHostGpuState(ctx, hasAnyGuest);
        return TurnipLogic.classifyInstanceGpu(host, guest, builtIn, sync.isDirty(), inst.effectiveZink(ctx));
    }

    static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        File shared = sharedTurnipFile(ctx);
        boolean hasShared = shared.isFile() && !isSymlink(shared);
        boolean hasGlobalCustom = !getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        boolean anyDirty = false;
        boolean anyInstGuest = false;
        if (instances != null) {
            for (Instance inst : instances) {
                TurnipLogic.GuestTurnipSource src = probeGuestTurnipSource(ctx, inst);
                boolean builtIn = hasBuiltInGuestTurnip(ctx, inst.rootfsDir());
                if (src == TurnipLogic.GuestTurnipSource.CUSTOM_ICD) {
                    anyReady = true;
                    anyInstGuest = true;
                } else {
                    TurnipLogic.TurnipSyncState sync = checkGuestTurnipSyncState(ctx, inst);
                    if (sync.isDirty()) {
                        anyDirty = true;
                        anyInstGuest = true;
                    } else if (builtIn) {
                        anyReady = true;
                        anyInstGuest = true;
                    } else if (src != TurnipLogic.GuestTurnipSource.NONE) {
                        anyInstGuest = true;
                    }
                }
            }
        }
        TurnipLogic.HostGpuState host = probeHostGpuState(ctx, hasShared || hasGlobalCustom || anyInstGuest);
        return TurnipLogic.classifyGlobalGpu(host, hasShared, hasGlobalCustom, anyReady, anyDirty, isZinkEnabled(ctx));
    }

    private static void writeAppliedTurnipMarker(File rootfs) {
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        File flakeTurnip = new File(flakeDir, "turnip/libvulkan_freedreno.so");
        String sha = (flakeTurnip.isFile() && !isSymlink(flakeTurnip)) ? fileSha256(flakeTurnip) : "";
        String norm = TurnipLogic.normalizeTurnipSha(sha);
        try {
            flakeDir.mkdirs();
            writeTextIfChanged(new File(flakeDir, TURNIP_APPLIED_MARKER),
                (norm.isEmpty() ? TurnipLogic.TURNIP_SHA_NONE : norm) + "\n");
        } catch (Throwable ignored) {}
    }

    private static String readAssetFlakeShaAndSync(Context ctx, File flakeDir, boolean hasRuntime) {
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

    private static void syncInstanceFlake(Context ctx, File rootfs, boolean hasRuntime) {
        File flakeDir = new File(rootfs, MirrorLogic.FLAKE_DIR_PATH.substring(1));
        flakeDir.mkdirs();
        readAssetFlakeShaAndSync(ctx, flakeDir, hasRuntime);
        copyAssetIfAbsent(ctx, "nix/flake.lock", new File(flakeDir, "flake.lock"));

        File instTurnip = new File(rootfs, "opt/turnip/libvulkan_freedreno.so");
        File sharedTurnip = sharedTurnipFile(ctx);
        File srcTurnip = (instTurnip.isFile() && !isSymlink(instTurnip)) ? instTurnip
            : (sharedTurnip.isFile() && !isSymlink(sharedTurnip) ? sharedTurnip : null);
        File flakeTurnip = new File(flakeDir, "turnip/libvulkan_freedreno.so");
        File appliedTurnip = new File(flakeDir, TURNIP_APPLIED_MARKER);
        /* Seed legacy instances before modifying flake/turnip so adding/upgrading/removing flags dirty accurately. */
        if (hasRuntime && !appliedTurnip.exists()) {
            try {
                if (!hasBuiltInGuestTurnip(ctx, rootfs)) {
                    writeTextIfChanged(appliedTurnip, TurnipLogic.TURNIP_SHA_NONE + "\n");
                } else if (flakeTurnip.isFile() && !isSymlink(flakeTurnip)) {
                    String prevSha = TurnipLogic.normalizeTurnipSha(fileSha256(flakeTurnip));
                    if (!prevSha.isEmpty()) writeTextIfChanged(appliedTurnip, prevSha + "\n");
                }
            } catch (Throwable ignored) {}
        }
        if (srcTurnip != null) {
            copyFileIfDiff(srcTurnip, flakeTurnip);
        } else if (flakeTurnip.exists() || isSymlink(flakeTurnip)) {
            flakeTurnip.delete();
        }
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

    static boolean hasOpensshClient(Instance inst) {
        if (inst == null) return false;
        File rf = inst.rootfsDir();
        if (!rf.isDirectory()) return false;
        String[] cands = {
            "/usr/bin/ssh",
            "/bin/ssh",
            inst.effectiveHome() + "/.nix-profile/bin/ssh",
            "/root/.nix-profile/bin/ssh",
            RUNTIME_STATE + "/bin/ssh",
            "/nix/var/nix/profiles/default/bin/ssh"
        };
        for (String p : cands) {
            File f = AppCatalog.resolveGuestPath(rf, p);
            if (f != null && f.isFile()) return true;
        }
        return false;
    }

    static void ensureOpensshClient(Context ctx, Instance inst, Consumer<String> onLine) throws IOException {
        if (hasOpensshClient(inst)) return;
        File rootfs = inst.rootfsDir();
        CmdResult r = runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
            "apk update && apk add --no-cache openssh-client-default", 64 * 1024, null, onLine);
        if (r.exitCode != 0) {
            throw guestCommandFailed(ctx, "apk", inst.id, r,
                I18n.t(S.distro_err_install_openssh, NixStoreLogic.extractError(r.exitCode, r.output)));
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
                writeAppliedTurnipMarker(inst.rootfsDir());
                syncRuntimeConfig(ctx, inst);
            } finally {
                exitNixLock();
            }
        }
    }

    /** Lightweight sync rebuilding ONLY #opengl-driver (add, upgrade, or remove guest Turnip). */
    static void syncOpenGlDriver(Context ctx, Instance inst, InstallListener listener) throws IOException {
        synchronized (NIX_LOCK) {
            enterNixLock();
            try {
                ensureSharedNix(ctx);
                syncRuntimeConfig(ctx, inst);
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_sync_opengl), 45);
                runGuestCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    TurnipLogic.buildOpenGlDriverInstallCmd(safeNixId(inst.id)), listener, 50);
                writeAppliedTurnipMarker(inst.rootfsDir());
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
        return createInstance(ctx, customName, customUsername, null, listener);
    }

    static Instance createInstance(Context ctx, String customName, String customUsername,
                                   List<String> sshKeyIds, InstallListener listener) throws IOException {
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
        if (sshKeyIds != null) {
            for (String kid : sshKeyIds) {
                if (kid != null && !kid.isEmpty() && !inst.sshKeyIds.contains(kid)) {
                    inst.sshKeyIds.add(kid);
                }
            }
        }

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
        if (!inst.sshKeyIds.isEmpty()) {
            try {
                SshKeyStore.syncInstanceSshKeys(ctx, inst);
            } catch (IOException e) {
                android.util.Log.w("Oronix.Distro", "Failed to sync SSH keys on create: " + e.getMessage());
            }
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
            if (!inst.sshKeyIds.isEmpty()) {
                try {
                    SshKeyStore.syncInstanceSshKeys(ctx, inst);
                } catch (IOException e) {
                    android.util.Log.w("Oronix.Distro", "Failed to sync SSH keys on reinstall: " + e.getMessage());
                }
            }
            inst.cachedAppCount = -1;
            inst.cachedSizeBytes = -1;
            InstanceStore.upsert(ctx, inst);
            installRuntimeBase(ctx, inst, listener);
            listener.onStage(I18n.t(S.distro_stage_reset_done), 100);
        } finally {
            exitNixLock();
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

    static void syncRuntimeConfig(Context ctx, Instance inst) {
        File rootfs = inst.rootfsDir();
        if (!rootfs.isDirectory()) return;
        ensureSharedNix(ctx);
        syncGuestUser(rootfs, inst.effectiveUsername(), inst.shell, true);
        syncInstanceNixLinks(ctx, inst);
        syncInstanceFlake(ctx, rootfs, hasRuntimeGcRoot(ctx, inst.id));
        syncResolvConf(ctx, rootfs);
        syncOpenGlDriverLink(rootfs);
        syncGlibcLoaderLink(rootfs);
        syncGlibcToolsLinks(rootfs);
        syncGuestBaseFiles(rootfs);
        syncPackageMirrors(ctx, inst);
        syncGuestProxy(inst.effectiveProxy(ctx), rootfs);
        syncGuestLocale(inst.effectiveLang(ctx), rootfs);
        syncGuestTimezone(ctx, rootfs);
        syncGuestGpu(inst.effectiveVkIcd(ctx), inst.effectiveZink(ctx), rootfs);
        syncGuestCompat(inst.effectiveCompatGlycin(ctx), inst.effectiveCompatSandbox(ctx), rootfs);
        for (String spec : inst.effectiveBinds(ctx)) {
            String guest = spec.substring(spec.indexOf(':') + 1);
            if (guest.equals("/proc") || guest.startsWith("/proc/")
                || guest.equals("/sys") || guest.startsWith("/sys/")
                || guest.equals("/dev") || guest.startsWith("/dev/")) continue;
            File mp = new File(rootfs, guest.substring(1));
            if (!mp.exists()) mp.mkdirs();
        }
    }

    static void syncAllInstalled(Context ctx) {
        for (Instance inst : InstanceStore.list(ctx)) {
            syncRuntimeConfig(ctx, inst);
        }
    }

    private static final String[] GLIBC_PROBE_BINS = {
        RUNTIME_STATE + "/bin/bash",
        RUNTIME_STATE + "/bin/dbus-daemon",
        "/root/.nix-profile/bin/bash",
        "/nix/var/nix/profiles/default/bin/bash"
    };

    /** Points the FHS glibc loader at runtime's nix-ld (plus /run/current-system fallback), or glibc ld.so before flake rebuild. */
    static void syncGlibcLoaderLink(File rootfs) {
        String abi = deviceAbi();
        String linkGuest = "arm64-v8a".equals(abi) ? "/lib/ld-linux-aarch64.so.1"
            : ("x86_64".equals(abi) ? "/lib64/ld-linux-x86-64.so.2" : null);
        if (linkGuest == null) return;
        File link = new File(rootfs, linkGuest.substring(1));
        File nixLdBin = AppCatalog.resolveGuestPath(rootfs, NIX_LD_BIN);
        File nixLdSo = AppCatalog.resolveGuestPath(rootfs, NIX_LD_DIR + "/lib/ld.so");
        if (nixLdBin != null && nixLdBin.isFile() && nixLdSo != null && nixLdSo.isFile()) {
            if (!NIX_LD_BIN.equals(readlinkOrNull(link))) replaceSymlink(link, NIX_LD_BIN);
            File fallback = new File(rootfs, NIX_LD_LINK.substring(1));
            if (!NIX_LD_DIR.equals(readlinkOrNull(fallback))) replaceSymlink(fallback, NIX_LD_DIR);
            return;
        }
        String base = linkGuest.substring(linkGuest.lastIndexOf('/') + 1);
        byte[] buf = new byte[8192];
        for (String cand : GLIBC_PROBE_BINS) {
            File bin = AppCatalog.resolveGuestPath(rootfs, cand);
            if (bin == null || !bin.isFile()) continue;
            int n = 0;
            try (InputStream in = new FileInputStream(bin)) {
                int r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            } catch (Throwable ignored) {
                continue;
            }
            String interp = MirrorLogic.readElf64Interp(buf, n);
            if (!interp.startsWith("/nix/store/") || !interp.endsWith("/" + base)) continue;
            File target = AppCatalog.resolveGuestPath(rootfs, interp);
            if (target == null || !target.isFile()) continue;
            if (interp.equals(readlinkOrNull(link))) return;
            replaceSymlink(link, interp);
            return;
        }
    }

    /** Aligns /usr/bin/ldd and /bin/sh to Nix glibc runtime tools with automatic Stage-0 Alpine fallbacks. */
    static void syncGlibcToolsLinks(File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        syncRuntimeToolLink(rootfs, "/usr/bin/ldd", RUNTIME_STATE + "/bin/ldd",
            MirrorLogic.muslLoaderForAbi(deviceAbi()));
        syncRuntimeToolLink(rootfs, "/bin/sh", RUNTIME_STATE + "/bin/bash", "/bin/busybox");
    }

    private static void syncRuntimeToolLink(File rootfs, String guestLinkPath,
                                            String runtimeTarget, String fallbackTarget) {
        File link = new File(rootfs, guestLinkPath.substring(1));
        boolean linkExists = false;
        String currentTarget = null;
        try {
            int mode = Os.lstat(link.getPath()).st_mode;
            linkExists = true;
            if (OsConstants.S_ISLNK(mode)) {
                currentTarget = readlinkOrNull(link);
            } else if (!OsConstants.S_ISREG(mode)) {
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        } catch (Throwable t) {
            return;
        }
        File rtFile = AppCatalog.resolveGuestPath(rootfs, runtimeTarget);
        boolean hasRuntimeTool = rtFile != null && rtFile.isFile();
        boolean currentBroken = false;
        if (!hasRuntimeTool && currentTarget != null) {
            File curResolved = AppCatalog.resolveGuestPath(rootfs, guestLinkPath);
            currentBroken = curResolved == null || !curResolved.isFile();
        }
        boolean hasFallback = false;
        if (!hasRuntimeTool && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            File fbFile = AppCatalog.resolveGuestPath(rootfs, fallbackTarget);
            hasFallback = fbFile != null && fbFile.isFile();
        }
        String action = MirrorLogic.chooseRuntimeToolLink(
            hasRuntimeTool, runtimeTarget, RUNTIME_STATE + "/",
            linkExists, currentTarget, currentBroken,
            hasFallback, fallbackTarget);
        if (action == null) return;
        if (action.isEmpty()) {
            removeIfFileOrSymlink(link);
        } else {
            replaceFileWithSymlinkAtomic(link, action);
        }
    }

    private static void syncOpenGlDriverLink(File rootfs) {
        try {
            File target = AppCatalog.resolveGuestPath(rootfs, OPENGL_DRIVER_STATE);
            if (target == null || !target.exists()) return;
            File link = new File(rootfs, OPENGL_DRIVER_LINK.substring(1));
            try {
                Os.lstat(link.getPath());
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            Os.symlink(OPENGL_DRIVER_STATE, link.getPath());
        } catch (Throwable ignored) {}
    }

    /**
     * Validates or creates the single non-root user entry mapped to the host Android UID/GID
     * (no password; returns {@code false} if {@code username} is invalid or collides in passwd/group).
     */
    static boolean syncGuestUser(File rootfs, String username, String shell, boolean write) {
        if (username == null || username.isEmpty()) return true;
        String clean = DesktopLogic.sanitizeUsername(username);
        if (clean.isEmpty()) return false;
        try {
            File etc = new File(rootfs, "etc");
            File passwdFile = new File(etc, "passwd");
            File groupFile = new File(etc, "group");
            String curPasswd = passwdFile.isFile()
                ? new String(Files.readAllBytes(passwdFile.toPath()), StandardCharsets.UTF_8) : "";
            String curGroup = groupFile.isFile()
                ? new String(Files.readAllBytes(groupFile.toPath()), StandardCharsets.UTF_8) : "";
            int uid = Os.getuid();
            int gid = Os.getgid();
            String safeShell = (shell != null && shell.startsWith("/") && shell.indexOf(':') < 0
                && shell.indexOf('\n') < 0 && shell.indexOf('\r') < 0) ? shell : "/bin/sh";
            String newPasswd = DesktopLogic.upsertIdEntry(curPasswd, clean, uid,
                clean + ":x:" + uid + ":" + gid + "::/home/" + clean + ":" + safeShell);
            String newGroup = DesktopLogic.upsertIdEntry(curGroup, clean, gid,
                clean + ":x:" + gid + ":");
            if (newPasswd == null || newGroup == null) return false;
            if (!write) return true;
            etc.mkdirs();
            writeTextIfChanged(passwdFile, newPasswd);
            writeTextIfChanged(groupFile, newGroup);
            try {
                Os.chmod(passwdFile.getPath(), 0644);
                Os.chmod(groupFile.getPath(), 0644);
            } catch (Throwable ignored) {}
            /* Keep /root traversable so non-root tools reading /root/.local/state/oronix ignore Alpine's 0700 mode. */
            File rootDir = new File(rootfs, "root");
            if (rootDir.isDirectory()) {
                try { Os.chmod(rootDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            File homeBase = new File(rootfs, "home");
            File home = new File(homeBase, clean);
            home.mkdirs();
            try {
                Os.chmod(homeBase.getPath(), 0755);
                Os.chmod(home.getPath(), 0755);
            } catch (Throwable ignored) {}
            File bashrc = new File(home, ".bashrc");
            if (!bashrc.exists()) {
                writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[\\u@nix \\w]$ '\n");
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void syncGuestBaseFiles(File rootfs) {
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File mid = new File(etc, "machine-id");
            String curMid = mid.isFile() ? new String(Files.readAllBytes(mid.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (curMid.length() != 32) {
                writeTextIfChanged(mid, UUID.randomUUID().toString().replace("-", "") + "\n");
                try { Os.chmod(mid.getPath(), 0644); } catch (Throwable ignored) {}
            }
            File fontsDir = new File(etc, "fonts");
            if (!isSymlink(fontsDir)) {
                fontsDir.mkdirs();
                writeTextIfChanged(new File(fontsDir, "oronix-fonts.conf"), DEFAULT_FONTS_CONF_XML);
            }
            syncGuestOsRelease(rootfs, etc);
            syncApplicationsMenu(rootfs, etc);
            syncDbusSessionConf(rootfs, etc);
            syncAlsaConf(rootfs, etc);
        } catch (Throwable ignored) {}
    }

    private static void syncGuestOsRelease(File rootfs, File etc) {
        try {
            File osRelease = new File(etc, "os-release");
            byte[] want = MirrorLogic.GUEST_OS_RELEASE.getBytes(StandardCharsets.UTF_8);
            boolean existsReg = false;
            boolean skipWrite = false;
            int existingMode = -1;
            long existingSize = -1L;
            try {
                StructStat st = Os.lstat(osRelease.getPath());
                if (OsConstants.S_ISREG(st.st_mode)) {
                    existsReg = true;
                    existingMode = st.st_mode & 0777;
                    existingSize = st.st_size;
                } else if (!OsConstants.S_ISLNK(st.st_mode)) {
                    skipWrite = true;
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) skipWrite = true;
            }
            if (!skipWrite) {
                boolean unchanged = false;
                if (existsReg && existingSize == want.length) {
                    byte[] cur = Files.readAllBytes(osRelease.toPath());
                    unchanged = java.util.Arrays.equals(cur, want);
                }
                if (unchanged) {
                    if (existingMode != 0644) {
                        try { Os.chmod(osRelease.getPath(), 0644); } catch (Throwable ignored) {}
                    }
                } else {
                    File tmp = new File(etc, ".os-release.oronix."
                        + TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
                    boolean created = false;
                    try {
                        try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                            created = true;
                            out.write(want);
                        }
                        try { Os.chmod(tmp.getPath(), 0644); } catch (Throwable ignored) {}
                        Os.rename(tmp.getPath(), osRelease.getPath());
                    } catch (Throwable ignored) {
                        if (created) removeIfFileOrSymlink(tmp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        removeIfFileOrSymlink(new File(etc, "alpine-release"));
        File usr = new File(rootfs, "usr");
        File usrLib = new File(usr, "lib");
        if (!isSymlink(usr) && !isSymlink(usrLib)) {
            removeIfFileOrSymlink(new File(usrLib, "os-release"));
        }
    }

    private static void syncApplicationsMenu(File rootfs, File etc) {
        try {
            File xdgDir = new File(etc, "xdg");
            if (isSymlink(xdgDir) || (xdgDir.exists() && !xdgDir.isDirectory())) return;
            File menusDir = new File(xdgDir, "menus");
            if (isSymlink(menusDir) || (menusDir.exists() && !menusDir.isDirectory())) return;
            File menuFile = new File(menusDir, "applications.menu");
            String existing = null;
            if (existsLstat(menuFile)) {
                if (isSymlink(menuFile) || !menuFile.isFile() || menuFile.length() > 65536) return;
                existing = new String(Files.readAllBytes(menuFile.toPath()), StandardCharsets.UTF_8);
            }
            if (!DesktopLogic.shouldWriteManagedFile(
                    existing, DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML, DesktopLogic.MANAGED_MENU_MARKER)) {
                return;
            }
            if (!xdgDir.exists()) {
                xdgDir.mkdirs();
                try { Os.chmod(xdgDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            if (!menusDir.exists()) {
                menusDir.mkdirs();
                try { Os.chmod(menusDir.getPath(), 0755); } catch (Throwable ignored) {}
            }
            writeTextIfChanged(menuFile, DesktopLogic.DEFAULT_APPLICATIONS_MENU_XML);
            try { Os.chmod(menuFile.getPath(), 0644); } catch (Throwable ignored) {}
            /* KSycocaPrivate::needsRebuild() does not notice newly added menus, so drop stale caches. */
            invalidateKsycocaCaches(rootfs);
        } catch (Throwable ignored) {}
    }

    private static void invalidateKsycocaCaches(File rootfs) {
        File rootDir = new File(rootfs, "root");
        if (!isSymlink(rootDir) && rootDir.isDirectory()) {
            deleteKsycocaInCacheDir(new File(rootDir, ".cache"));
        }
        File homeDir = new File(rootfs, "home");
        if (isSymlink(homeDir) || !homeDir.isDirectory()) return;
        File[] users = homeDir.listFiles();
        if (users == null) return;
        for (File userDir : users) {
            if (userDir == null || isSymlink(userDir) || !userDir.isDirectory()) continue;
            deleteKsycocaInCacheDir(new File(userDir, ".cache"));
        }
    }

    private static void deleteKsycocaInCacheDir(File cacheDir) {
        try {
            if (cacheDir == null || isSymlink(cacheDir) || !cacheDir.isDirectory()) return;
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File f : entries) {
                try {
                    if (f != null && f.getName().startsWith("ksycoca6_") && !isSymlink(f) && f.isFile()) {
                        f.delete();
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void syncAlsaConf(File rootfs, File etc) throws IOException {
        String pcmLib = null;
        String ctlLib = null;
        for (String dir : ALSA_PLUGIN_DIR_CANDIDATES) {
            String pcmCand = dir + "/libasound_module_pcm_pulse.so";
            File f = AppCatalog.resolveGuestPath(rootfs, pcmCand);
            if (f != null && f.isFile()) {
                pcmLib = pcmCand;
                String ctlCand = dir + "/libasound_module_ctl_pulse.so";
                File cf = AppCatalog.resolveGuestPath(rootfs, ctlCand);
                if (cf != null && cf.isFile()) ctlLib = ctlCand;
                break;
            }
        }
        if (pcmLib == null) return;
        String conf = MirrorLogic.buildAlsaConf(pcmLib, ctlLib);
        if (conf.isEmpty()) return;
        File dst = new File(etc, "asound.conf");
        if (isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        writeTextIfChanged(dst, conf);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncDbusSessionConf(File rootfs, File etc) throws IOException {
        File src = null;
        for (String cand : DBUS_CONF_CANDIDATES) {
            File f = AppCatalog.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) { src = f; break; }
        }
        if (src == null) return;
        String raw = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        String stripped = MirrorLogic.stripDbusSelfInclude(raw);
        if (stripped.isEmpty()) return;
        File dbusDir = new File(etc, "dbus-1");
        if (isSymlink(dbusDir)) {
            try { Os.remove(dbusDir.getPath()); } catch (Throwable ignored) {}
        }
        dbusDir.mkdirs();
        File dst = new File(dbusDir, "session.conf");
        if (isSymlink(dst)) {
            try { Os.remove(dst.getPath()); } catch (Throwable ignored) {}
        }
        writeTextIfChanged(dst, stripped);
        try { Os.chmod(dst.getPath(), 0644); } catch (Throwable ignored) {}
    }

    private static void syncGuestCompat(boolean disableGlycinSandbox, boolean disableAppSandbox, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            File pf = new File(profDir, "oronix-compat.sh");
            String body = DesktopLogic.buildCompatProfile(disableGlycinSandbox, disableAppSandbox);
            if (!body.isEmpty()) writeTextIfChanged(pf, body);
            else pf.delete();
            /* Only activates when PortalBridge placed /run/user/0/bin/xdg-open for an instance with dbus-daemon. */
            writeTextIfChanged(new File(profDir, "oronix-portal.sh"),
                "if [ -x /run/user/0/bin/xdg-open ]; then\n"
                + "  case \":${PATH:-}:\" in\n"
                + "    *:/run/user/0/bin:*) ;;\n"
                + "    *) export PATH=\"/run/user/0/bin:${PATH:-/usr/bin:/bin}\" ;;\n"
                + "  esac\n"
                + "  export BROWSER=\"${BROWSER:-/run/user/0/bin/xdg-open}\"\n"
                + "  export GTK_USE_PORTAL=\"${GTK_USE_PORTAL:-1}\"\n"
                + "fi\n");
        } catch (Throwable ignored) {}
    }

    static void syncPackageMirrors(Context ctx, Instance inst) {
        if (inst == null) return;
        File rootfs = inst.rootfsDir();
        boolean manual = isManualMirror(ctx, inst);
        MirrorLogic.MirrorSpec m = effectiveMirror(ctx, inst);
        try {
            if (!manual) {
                File nixDir = new File(rootfs, "etc/nix");
                nixDir.mkdirs();
                writeTextIfChanged(new File(nixDir, "nix.conf"), MirrorLogic.buildNixConf(m, getExtraCaches(ctx)));
            }
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            writeTextIfChanged(new File(profDir, "zz-oronix-nix.sh"), NIX_PROFILE_SH);
            File bashrc = new File(rootfs, "root/.bashrc");
            if (!bashrc.exists()) {
                writeTextIfChanged(bashrc, "[ -f /etc/profile ] && . /etc/profile\nexport PS1='[nix:\\w]# '\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestProxy(String p, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "oronix-proxy.sh");
        try {
            if (p == null || p.isEmpty()) {
                pf.delete();
            } else {
                String url = DesktopLogic.shQuote(p.contains("://") ? p : ("http://" + p));
                writeTextIfChanged(pf,
                    "export http_proxy=" + url + "\n"
                    + "export https_proxy=" + url + "\n"
                    + "export HTTP_PROXY=" + url + "\n"
                    + "export HTTPS_PROXY=" + url + "\n"
                    + "export NO_PROXY='127.0.0.1,localhost'\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestLocale(String lang, File rootfs) {
        try {
            File profDir = new File(rootfs, "etc/profile.d");
            profDir.mkdirs();
            /* Sorts after Alpine's 20locale.sh so LANG overrides the default C.UTF-8. */
            File pf = new File(profDir, "oronix-locale.sh");
            String body = DesktopLogic.buildLocaleProfile(lang);
            if (body.isEmpty()) {
                body = DesktopLogic.buildDefaultLocaleProfile(RUNTIME_STATE);
            }
            writeTextIfChanged(pf, body);
            try { Os.chmod(pf.getPath(), 0644); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** Aligns guest /usr/share/zoneinfo, /etc/localtime, /etc/timezone, and TZ with Android's current timezone. */
    static void syncGuestTimezone(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return;
        try {
            if (ctx != null) sharedNixDir(ctx);
            TimeZone tz = TimeZone.getDefault();
            String tzId = DesktopLogic.sanitizeTimezone(tz.getID());
            String zoneinfoGuest = null;
            for (String cand : ZONEINFO_DIR_CANDIDATES) {
                File d = AppCatalog.resolveGuestPath(rootfs, cand);
                if (d != null && d.isDirectory()) {
                    zoneinfoGuest = cand;
                    break;
                }
            }
            File etc = new File(rootfs, "etc");
            File profDir = new File(etc, "profile.d");
            profDir.mkdirs();
            File localtime = new File(etc, "localtime");
            File timezoneFile = new File(etc, "timezone");
            File profFile = new File(profDir, "oronix-tz.sh");

            String effectiveZoneDir = zoneinfoGuest;
            boolean hasZoneFile = false;
            if (zoneinfoGuest != null) {
                if (!"/usr/share/zoneinfo".equals(zoneinfoGuest)) {
                    File usrZone = new File(rootfs, "usr/share/zoneinfo");
                    if (!existsLstat(usrZone) || isSymlink(usrZone)) {
                        if (!zoneinfoGuest.equals(readlinkOrNull(usrZone))) {
                            replaceSymlink(usrZone, zoneinfoGuest);
                        }
                        effectiveZoneDir = "/usr/share/zoneinfo";
                    }
                }
                if (!tzId.isEmpty()) {
                    File zf = AppCatalog.resolveGuestPath(rootfs, zoneinfoGuest + "/" + tzId);
                    hasZoneFile = zf != null && zf.isFile();
                }
            }

            if (hasZoneFile) {
                String ltTarget = effectiveZoneDir + "/" + tzId;
                if (!ltTarget.equals(readlinkOrNull(localtime))) {
                    replaceSymlink(localtime, ltTarget);
                }
                writeTextIfChanged(timezoneFile, tzId + "\n");
                try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                String body = DesktopLogic.buildTimezoneProfile(tzId, effectiveZoneDir);
                if (!body.isEmpty()) {
                    writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            } else {
                if (isSymlink(localtime)) {
                    try { Os.remove(localtime.getPath()); } catch (Throwable ignored) {}
                }
                if (!tzId.isEmpty()) {
                    writeTextIfChanged(timezoneFile, tzId + "\n");
                    try { Os.chmod(timezoneFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
                String posix = DesktopLogic.posixTzForOffsetMs(tz.getOffset(System.currentTimeMillis()));
                String body = DesktopLogic.buildTimezoneProfile(posix, "");
                if (!body.isEmpty()) {
                    writeTextIfChanged(profFile, body);
                    try { Os.chmod(profFile.getPath(), 0644); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncGuestGpu(String icd, boolean zink, File rootfs) {
        File profDir = new File(rootfs, "etc/profile.d");
        profDir.mkdirs();
        File pf = new File(profDir, "oronix-gpu.sh");
        try {
            if (icd == null || icd.isEmpty()) {
                pf.delete();
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("export VK_DRIVER_FILES=").append(DesktopLogic.shQuote(icd)).append('\n');
            if (zink) {
                File eglVendor = AppCatalog.resolveGuestPath(rootfs, EGL_MESA_VENDOR);
                if (eglVendor != null && eglVendor.isFile()) {
                    sb.append("export __EGL_VENDOR_LIBRARY_FILENAMES=\"${__EGL_VENDOR_LIBRARY_FILENAMES:-")
                        .append(EGL_MESA_VENDOR).append("}\"\n");
                }
                File driDir = AppCatalog.resolveGuestPath(rootfs, DRI_DRIVERS_DIR);
                if (driDir != null && driDir.isDirectory()) {
                    sb.append("export LIBGL_DRIVERS_PATH=\"${LIBGL_DRIVERS_PATH:-")
                        .append(DRI_DRIVERS_DIR).append("}\"\n");
                }
                sb.append("export MESA_LOADER_DRIVER_OVERRIDE=zink\n");
                sb.append("export GALLIUM_DRIVER=zink\n");
            }
            /* libzinkkopper.so handles both Zink/Kopper EGL and KGSL Turnip VK_KHR_display filtering,
             * and passes through transparently on musl, so it is safe to export whenever a Vulkan ICD is active. */
            sb.append("if [ -r ").append(DesktopLogic.ZINK_SHIM_GUEST).append(" ]; then\n")
                .append("  case \":${LD_PRELOAD:-}:\" in\n")
                .append("    *:").append(DesktopLogic.ZINK_SHIM_GUEST).append(":*) ;;\n")
                .append("    *) export LD_PRELOAD=\"").append(DesktopLogic.ZINK_SHIM_GUEST).append("${LD_PRELOAD:+:$LD_PRELOAD}\" ;;\n")
                .append("  esac\n")
                .append("fi\n");
            writeTextIfChanged(pf, sb.toString());
        } catch (Throwable ignored) {}
    }

    private static void syncResolvConf(Context ctx, File rootfs) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                LinkProperties lp = net != null ? cm.getLinkProperties(net) : null;
                if (lp != null) {
                    for (InetAddress addr : lp.getDnsServers()) {
                        if (addr instanceof Inet4Address) {
                            sb.append("nameserver ").append(addr.getHostAddress()).append('\n');
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (sb.length() == 0) sb.append("nameserver 223.5.5.5\nnameserver 8.8.8.8\n");
        try {
            File etc = new File(rootfs, "etc");
            etc.mkdirs();
            File rc = new File(etc, "resolv.conf");
            if (isSymlink(rc)) {
                try { Os.remove(rc.getPath()); } catch (Throwable ignored) {}
            }
            writeTextIfChanged(rc, sb.toString());
        } catch (Throwable ignored) {}
    }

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
                if (TurnipLogic.isRateLimitedResponse(code, rateRem, retryAfter)) {
                    long waitSec = TurnipLogic.parseRateLimitWaitSeconds(
                        retryAfter, rateReset, System.currentTimeMillis() / 1000L);
                    String waitPart = waitSec > 0L
                        ? I18n.t(S.distro_err_rate_limit_wait, TurnipLogic.formatWaitDuration(waitSec))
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

    private static boolean existsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String readlinkOrNull(File f) {
        try {
            return Os.readlink(f.getPath());
        } catch (Throwable e) {
            return null;
        }
    }

    private static void replaceSymlink(File link, String target) {
        try {
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            if (existsLstat(link)) {
                if (!isSymlink(link)) return;
                Os.remove(link.getPath());
            }
            Os.symlink(target, link.getPath());
        } catch (Throwable ignored) {}
    }

    private static void removeIfFileOrSymlink(File f) {
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || OsConstants.S_ISREG(mode)) {
                Os.remove(f.getPath());
            }
        } catch (Throwable ignored) {}
    }

    /** Atomically replaces a symlink or regular file with a symlink (never touches directories). */
    private static void replaceFileWithSymlinkAtomic(File link, String target) {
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

    private static void copyAssetIfAbsent(Context ctx, String assetPath, File dst) {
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

    private static String readTrimmed(File f) {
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

    private static void copyFileIfDiff(File src, File dst) {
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

    private static boolean isSymlink(File f) {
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
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        }
    }

    /* ======================== RELIABILITY & GC ======================== */

    static final String KEY_BATTERY_HINT_DISMISSED = "battery_hint_dismissed";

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
        SettingsSectionActivity.lastSharedNixSizeBytes = bytes;
    }

    static void clearCachedSharedNixSize() {
        cachedSharedNixSizeBytes = -1L;
        SettingsSectionActivity.lastSharedNixSizeBytes = -1L;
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
}
