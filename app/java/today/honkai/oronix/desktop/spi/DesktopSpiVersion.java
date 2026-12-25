package today.honkai.oronix.desktop.spi;

/**
 * Frozen Oronix Desktop SPI v1 constants: protocol versions, AndroidManifest metadata keys,
 * host/plugin capability bitmasks, normalized XKB modifier masks, and hard resource quotas.
 *
 * <p>All classes in {@code today.honkai.oronix.desktop.spi} are 100% pure JVM with zero
 * {@code android.*} dependencies and zero references to any other {@code today.honkai.oronix.*}
 * package.</p>
 */
public final class DesktopSpiVersion {
    public static final int SPI_VERSION = 1;
    public static final int MIN_SUPPORTED_PLUGIN_SPI_VERSION = 1;

    /* Plugin package and unified AndroidManifest <meta-data> keys */
    public static final String PLUGIN_PACKAGE             = "today.honkai.oronix.desktop";
    public static final String PLUGIN_CLASS_PREFIX        = "today.honkai.oronix.desktop.";
    public static final String META_SPI_VERSION           = "today.honkai.oronix.desktop.SPI_VERSION";
    public static final String META_MIN_HOST_SPI_VERSION  = "today.honkai.oronix.desktop.MIN_HOST_SPI_VERSION";
    public static final String META_MAX_HOST_SPI_VERSION  = "today.honkai.oronix.desktop.MAX_HOST_SPI_VERSION";
    public static final String META_FACTORY_CLASS         = "today.honkai.oronix.desktop.FACTORY_CLASS";
    public static final String META_CAPABILITIES          = "today.honkai.oronix.desktop.CAPABILITIES";

    /* Host capability bitmask (DesktopHostInfo.hostCapabilities) */
    public static final long HOST_CAP_OVERLAY_TEXTURES    = 1L << 0;
    public static final long HOST_CAP_SOLID_GRAD_RECT     = 1L << 1;
    public static final long HOST_CAP_ROUNDED_CORNERS     = 1L << 2;
    public static final long HOST_CAP_DROP_SHADOW_HOLLOW  = 1L << 3;
    public static final long HOST_CAP_POPUP_LAYERING      = 1L << 4;
    public static final long HOST_CAP_FRACTIONAL_SCALE    = 1L << 5;
    public static final long HOST_CAP_EXTERNAL_DISPLAY    = 1L << 6;
    public static final long HOST_CAP_STYLUS_TABLET       = 1L << 7;
    public static final long HOST_CAP_POINTER_LOCK        = 1L << 8;
    public static final long HOST_CAP_POINTER_GESTURES    = 1L << 9;
    public static final long HOST_CAP_KEYBRIDGE           = 1L << 10;
    public static final long HOST_CAP_IME_OVERLAY         = 1L << 11;
    public static final long HOST_CAP_IME_CURSOR_RECT     = 1L << 12;
    public static final long HOST_CAP_DND_ROUTING         = 1L << 13;
    public static final long HOST_CAP_APP_CATALOG         = 1L << 14;
    public static final long HOST_CAP_HW_CURSOR           = 1L << 15;

    /* Plugin capability bitmask (DesktopPluginDescriptor.pluginCapabilities) */
    public static final long PLUGIN_CAP_TABLET_WM         = 1L << 0;
    public static final long PLUGIN_CAP_AR_NIRI_32_9      = 1L << 1;
    public static final long PLUGIN_CAP_MULTI_WORKSPACE   = 1L << 2;
    public static final long PLUGIN_CAP_SERVER_DECO       = 1L << 3;
    public static final long PLUGIN_CAP_SOFT_CURSOR       = 1L << 4;
    public static final long PLUGIN_CAP_INTEGRATED_DOCK   = 1L << 5;

    /* Display types (DesktopHostInfo.displayType) */
    public static final int DISPLAY_TYPE_PHONE            = 1;
    public static final int DISPLAY_TYPE_TABLET           = 2;
    public static final int DISPLAY_TYPE_EXTERNAL_DISPLAY = 3;
    public static final int DISPLAY_TYPE_AR_GLASSES       = 4;

    /* Normalized XKB/Wayland modifier bitmask (aligned with KeybindingLogic.MOD_*, zero Android dependency) */
    public static final int MOD_SHIFT = 0x01;
    public static final int MOD_CTRL  = 0x04;
    public static final int MOD_ALT   = 0x08;
    public static final int MOD_SUPER = 0x40;
    public static final int MOD_MASK  = MOD_SHIFT | MOD_CTRL | MOD_ALT | MOD_SUPER;

    /* Hardware and resource quota hard bounds */
    public static final int  MAX_FRAME_LAYERS         = 128;
    public static final int  MAX_DESKTOP_WINDOWS      = 16;
    public static final int  MAX_TOUCH_POINTERS       = 16;
    public static final int  MAX_OVERLAY_TEXTURES     = 64;
    public static final int  MAX_OVERLAY_TEX_DIM_PX   = 4096;
    public static final long MAX_OVERLAY_SINGLE_BYTES = 16L * 1024L * 1024L;
    public static final long MAX_OVERLAY_VRAM_BYTES   = 32L * 1024L * 1024L; /* CPU staging + GPU dual copy <= 64 MiB */
    public static final int  MAX_PREF_KEYS            = 256;
    public static final int  MAX_PREF_VALUE_BYTES     = 16 * 1024;

    private DesktopSpiVersion() {}
}
