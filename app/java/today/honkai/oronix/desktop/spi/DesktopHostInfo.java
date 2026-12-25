package today.honkai.oronix.desktop.spi;

/**
 * Immutable host environment and physical output description passed on session creation
 * and display reconfiguration.
 */
public final class DesktopHostInfo {
    public final int hostSpiVersion;
    public final long hostVersionCode;
    public final String hostVersionName;
    public final long hostCapabilities;
    public final int displayType;            /* DesktopSpiVersion.DISPLAY_TYPE_* */
    public final int displayId;              /* 0 = default display, >0 = external/AR display */
    public final int widthPx;                /* Physical canvas width (px) */
    public final int heightPx;               /* Physical canvas height (px) */
    public final float density;              /* DisplayMetrics.density */
    public final float xdpi;
    public final float ydpi;
    public final float refreshHz;            /* e.g. 120.0f / 144.0f / 60.0f */
    public final int safeInsetLeftPx;        /* Cutout / system bar safe insets (px) */
    public final int safeInsetTopPx;
    public final int safeInsetRightPx;
    public final int safeInsetBottomPx;
    public final boolean darkTheme;
    public final String localeTag;           /* e.g. "zh-CN", "en" */

    public DesktopHostInfo(
            int hostSpiVersion, long hostVersionCode, String hostVersionName,
            long hostCapabilities, int displayType, int displayId,
            int widthPx, int heightPx, float density, float xdpi, float ydpi,
            float refreshHz, int safeInsetLeftPx, int safeInsetTopPx,
            int safeInsetRightPx, int safeInsetBottomPx,
            boolean darkTheme, String localeTag) {
        this.hostSpiVersion = hostSpiVersion;
        this.hostVersionCode = hostVersionCode;
        this.hostVersionName = hostVersionName != null ? hostVersionName : "";
        this.hostCapabilities = hostCapabilities;
        this.displayType = displayType;
        this.displayId = displayId;
        this.widthPx = Math.max(0, widthPx);
        this.heightPx = Math.max(0, heightPx);
        this.density = (density > 0f && Float.isFinite(density)) ? density : 1f;
        this.xdpi = (xdpi > 0f && Float.isFinite(xdpi)) ? xdpi : (this.density * 160f);
        this.ydpi = (ydpi > 0f && Float.isFinite(ydpi)) ? ydpi : (this.density * 160f);
        this.refreshHz = (refreshHz > 0f && Float.isFinite(refreshHz)) ? refreshHz : 60f;
        this.safeInsetLeftPx = Math.max(0, safeInsetLeftPx);
        this.safeInsetTopPx = Math.max(0, safeInsetTopPx);
        this.safeInsetRightPx = Math.max(0, safeInsetRightPx);
        this.safeInsetBottomPx = Math.max(0, safeInsetBottomPx);
        this.darkTheme = darkTheme;
        this.localeTag = (localeTag != null && !localeTag.isEmpty()) ? localeTag : "en";
    }
}
