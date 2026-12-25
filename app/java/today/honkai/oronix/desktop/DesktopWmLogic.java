package today.honkai.oronix.desktop;

import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.core.GuestConfigLogic;

/**
 * Pure-JVM configuration, command builder, protocol constants (mirroring {@code oronix_wm_proto.h}),
 * and crash-backoff policy for per-instance External Linux Desktop WMs. Zero {@code android.*} deps.
 */
public final class DesktopWmLogic {
    /* Per-instance Instance.desktopWm modes & presets */
    public static final String MODE_ROOTLESS     = "";
    public static final String MODE_MANUAL       = "manual";
    public static final String PRESET_NIRI       = "oronix-wm-niri";
    public static final String SOCKET_NAME       = "oronix-wm.sock";
    public static final String GUEST_SOCKET_PATH = "/run/user/0/" + SOCKET_NAME;
    public static final int    MAX_WM_CMD_LEN    = 256;
    public static final int    MAX_TOUCH_POINTERS = 10; /* ORWM_MAX_TOUCH */

    /* H2C output flags (ORWM_OUT_FLAG_*) */
    public static final int OUT_FLAG_IME_VISIBLE = 1 << 0;

    /* H2C window meta flags (ORWM_WIN_FLAG_*) */
    public static final int WIN_FLAG_X11         = 1 << 0;
    public static final int WIN_FLAG_MODAL       = 1 << 1;
    public static final int WIN_FLAG_DECO_BOUND  = 1 << 2;
    public static final int WIN_FLAG_CLIENT_SSD  = 1 << 3;

    /* xdg-decoration modes (WL_DECO_MODE_*) */
    public static final int DECO_MODE_UNSET  = 0;
    public static final int DECO_MODE_CLIENT = 1;
    public static final int DECO_MODE_SERVER = 2;

    /* Touch actions (ORWM_TOUCH_*) */
    public static final int TOUCH_DOWN     = 0;
    public static final int TOUCH_MOVE     = 1;
    public static final int TOUCH_UP       = 2;
    public static final int TOUCH_CANCEL   = 3;
    public static final int TOUCH_PTR_DOWN = 4;
    public static final int TOUCH_PTR_UP   = 5;

    /* Pointer kinds (ORWM_PTR_*) */
    public static final int PTR_MOTION   = 0;
    public static final int PTR_BTN_DOWN = 1;
    public static final int PTR_BTN_UP   = 2;
    public static final int PTR_SCROLL_V = 3;
    public static final int PTR_SCROLL_H = 4;
    public static final int PTR_LEAVE    = 5;

    /* C2H window actions (ORWM_WIN_ACT_*) */
    public static final int WIN_ACT_CLOSE          = 1;
    public static final int WIN_ACT_FOCUS          = 2;
    public static final int WIN_ACT_DISMISS_POPUPS = 3;
    public static final int WIN_ACT_SET_IME_TARGET = 4;
    public static final int WIN_ACT_SHOW_IME       = 5;
    public static final int WIN_ACT_HIDE_IME       = 6;

    /* C2H host actions (ORWM_HOST_ACT_*) */
    public static final int HOST_ACT_OPEN_LAUNCHER     = 1;
    public static final int HOST_ACT_EXIT_DESKTOP      = 2;
    public static final int HOST_ACT_HAPTIC_TAP        = 3;
    public static final int HOST_ACT_HAPTIC_LONG_PRESS = 4;

    /* Supervisor rapid-crash restart backoff */
    public static final int    MAX_RAPID_CRASHES     = 3;
    public static final long   CRASH_UPTIME_RESET_MS = 10_000L;
    public static final long[] RESTART_BACKOFF_MS    = { 300L, 800L, 2000L };

    private DesktopWmLogic() {}

    /** Strips control characters (CR/LF/NUL/etc.), trims, caps to {@link #MAX_WM_CMD_LEN}. */
    public static String normalizeDesktopWm(String raw) {
        if (raw == null) return MODE_ROOTLESS;
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_WM_CMD_LEN));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0' || c == 0x7f) continue;
            if (c < 0x20) {
                if (c == '\t') sb.append(' ');
                continue;
            }
            sb.append(c);
        }
        String s = sb.toString().trim();
        if (s.length() > MAX_WM_CMD_LEN) s = s.substring(0, MAX_WM_CMD_LEN).trim();
        if (MODE_MANUAL.equalsIgnoreCase(s)) return MODE_MANUAL;
        return s;
    }

    public static boolean isEnabled(String wm) {
        return !normalizeDesktopWm(wm).isEmpty();
    }

    public static boolean isManual(String wm) {
        return MODE_MANUAL.equals(normalizeDesktopWm(wm));
    }

    /** True for built-in modes that do not specify an arbitrary custom executable command. */
    public static boolean isSafePreset(String wm) {
        String norm = normalizeDesktopWm(wm);
        return norm.isEmpty() || MODE_MANUAL.equals(norm) || PRESET_NIRI.equals(norm);
    }

    /**
     * Builds a POSIX shell command exporting {@code ORONIX_WM_SOCKET} and {@code WAYLAND_DISPLAY}
     * and {@code exec}-ing the tokenized WM command with every argument single-quoted via
     * {@link GuestConfigLogic#shQuote}. Returns {@code ""} if invalid, manual, or containing newlines/NUL.
     */
    public static String buildLaunchCommand(String wmCmd, String guestSockPath) {
        if (wmCmd == null || containsUnsafeControl(wmCmd)) return "";
        String trimmed = wmCmd.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_WM_CMD_LEN
                || MODE_MANUAL.equalsIgnoreCase(trimmed)) {
            return "";
        }
        String sock = (guestSockPath == null || guestSockPath.trim().isEmpty())
            ? GUEST_SOCKET_PATH : guestSockPath.trim();
        if (containsUnsafeControl(sock) || !sock.startsWith("/")) return "";

        List<String> argv = splitCommandArgs(trimmed);
        if (argv == null || argv.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        sb.append("export PATH=\"$HOME/.nix-profile/bin:/root/.nix-profile/bin:/usr/local/bin:/nix/var/nix/profiles/default/bin:$PATH\" ORONIX_WM_SOCKET=")
          .append(GuestConfigLogic.shQuote(sock))
          .append(" WAYLAND_DISPLAY=wayland-0; exec");
        for (String arg : argv) {
            sb.append(' ').append(GuestConfigLogic.shQuote(arg));
        }
        return sb.toString();
    }

    public static long nextBackoffMs(int consecutiveCrashes) {
        if (consecutiveCrashes <= 0) return 0L;
        int idx = Math.min(consecutiveCrashes - 1, RESTART_BACKOFF_MS.length - 1);
        return RESTART_BACKOFF_MS[idx];
    }

    public static boolean shouldStopRestarting(int consecutiveCrashes) {
        return consecutiveCrashes >= MAX_RAPID_CRASHES;
    }

    public static int updateCrashCount(int prevCrashes, long uptimeMs) {
        if (uptimeMs >= CRASH_UPTIME_RESET_MS) return 1;
        return Math.max(0, prevCrashes) + 1;
    }

    /**
     * Maps {@code MotionEvent.getActionMasked()} values to {@code ORWM_TOUCH_*} constants.
     * Note: Android {@code ACTION_UP=1, ACTION_MOVE=2} are inverted relative to {@code ORWM_TOUCH_MOVE=1, UP=2}.
     */
    public static int mapAndroidTouchAction(int androidActionMasked) {
        switch (androidActionMasked) {
            case 0: return TOUCH_DOWN;     /* MotionEvent.ACTION_DOWN */
            case 2: return TOUCH_MOVE;     /* MotionEvent.ACTION_MOVE */
            case 1: return TOUCH_UP;       /* MotionEvent.ACTION_UP */
            case 3: return TOUCH_CANCEL;   /* MotionEvent.ACTION_CANCEL */
            case 5: return TOUCH_PTR_DOWN; /* MotionEvent.ACTION_POINTER_DOWN */
            case 6: return TOUCH_PTR_UP;   /* MotionEvent.ACTION_POINTER_UP */
            default: return -1;
        }
    }

    public static int buildWinFlags(boolean isX11, boolean isModal, boolean decoBound, boolean clientSsd) {
        int flags = 0;
        if (isX11) flags |= WIN_FLAG_X11;
        if (isModal) flags |= WIN_FLAG_MODAL;
        if (decoBound) flags |= WIN_FLAG_DECO_BOUND;
        if (clientSsd) flags |= WIN_FLAG_CLIENT_SSD;
        return flags;
    }

    private static boolean containsUnsafeControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0' || c == 0x7f) return true;
            if (c < 0x20 && c != '\t') return true;
        }
        return false;
    }

    private static List<String> splitCommandArgs(String cmd) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inToken = false;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (inSingle) {
                if (c == '\'') inSingle = false;
                else cur.append(c);
            } else if (inDouble) {
                if (c == '"') inDouble = false;
                else if (c == '\\' && i + 1 < cmd.length()) {
                    char next = cmd.charAt(i + 1);
                    if (next == '"' || next == '\\' || next == '$' || next == '`') {
                        cur.append(next);
                        i++;
                    } else {
                        cur.append(c);
                    }
                } else {
                    cur.append(c);
                }
            } else {
                if (c == ' ' || c == '\t') {
                    if (inToken) {
                        out.add(cur.toString());
                        cur.setLength(0);
                        inToken = false;
                    }
                } else if (c == '\'') {
                    inSingle = true;
                    inToken = true;
                } else if (c == '"') {
                    inDouble = true;
                    inToken = true;
                } else if (c == '\\' && i + 1 < cmd.length()) {
                    cur.append(cmd.charAt(++i));
                    inToken = true;
                } else {
                    cur.append(c);
                    inToken = true;
                }
            }
        }
        if (inSingle || inDouble) return null;
        if (inToken) out.add(cur.toString());
        return out;
    }
}
