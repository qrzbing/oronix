package today.honkai.oronix.core;

import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/** Pure-JVM Nix constants and validation/error helpers shared across core, distro, gpu, and store. */
public final class NixCommonLogic {
    private NixCommonLogic() {}

    public static final String ORONIX_PACKAGES_FLAKE_URL = "github:qrzbing/oronix-packages";
    public static final String ORONIX_PACKAGES_RAW_BASE =
        "https://raw.githubusercontent.com/qrzbing/oronix-packages/master";
    public static final String NIX_ENV_PREFIX =
        "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
        + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt";

    public static boolean isValidStorePath(String s) {
        if (s == null || !s.startsWith("/nix/store/") || s.length() <= 44 || s.length() > 512) return false;
        if (s.charAt(43) != '-') return false;
        for (int i = 11; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '/') return false;
        }
        return true;
    }

    public static String normalizeFlakeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 512) return "";
        boolean okPrefix = s.startsWith("github:") || s.startsWith("gitlab:") || s.startsWith("sourcehut:")
            || s.startsWith("git+https://") || s.startsWith("git+http://")
            || s.startsWith("tarball+https://") || s.startsWith("tarball+http://")
            || s.startsWith("https://") || s.startsWith("http://") || s.startsWith("path:/");
        if (!okPrefix) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\''
                || c == '$' || c == '`' || c == ';' || c == '|' || c == '<' || c == '>') {
                return "";
            }
        }
        return s;
    }

    public static String stripAnsi(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replaceAll("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)", "");
        s = s.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        return s.replace("\r", "");
    }

    public static String extractError(int exitCode, String rawOutput) {
        String clean = stripAnsi(rawOutput);
        String lastErr = "";
        for (String line : clean.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("error:")) {
                String m = t.substring(6).trim();
                if (!m.isEmpty()) lastErr = m;
            }
        }
        String base = !lastErr.isEmpty() ? lastErr : tailNonEmpty(clean, 320);
        if (exitCode == 137) {
            String marker = "exit 137 (SIGKILL)";
            if (base.isEmpty()) return marker;
            if (!base.contains("137") && !base.toLowerCase(Locale.ROOT).contains("sigkill")) {
                return marker + ": " + base;
            }
            return base;
        }
        return !base.isEmpty() ? base : I18n.t(S.nix_err_cmd_failed, exitCode);
    }

    private static String tailNonEmpty(String s, int maxLen) {
        String t = s != null ? s.trim() : "";
        return t.length() <= maxLen ? t : t.substring(t.length() - maxLen);
    }
}
