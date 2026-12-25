package today.honkai.oronix.desktop.spi;

/**
 * Immutable plugin handshake descriptor returned by {@link DesktopPluginFactory#getDescriptor()}.
 */
public final class DesktopPluginDescriptor {
    public final String pluginId;            /* e.g. "today.honkai.oronix.desktop" */
    public final String displayName;         /* e.g. "Oronix Desktop" */
    public final String pluginVersionName;   /* e.g. "0.1.0" */
    public final long pluginVersionCode;     /* Matches PackageInfo.getLongVersionCode() */
    public final int spiVersion;             /* Must fall within [MIN_SUPPORTED_PLUGIN_SPI_VERSION, SPI_VERSION] */
    public final int minHostSpiVersion;      /* Minimum host SPI version required by plugin */
    public final int maxHostSpiVersion;      /* 0 means unbounded upper host SPI version */
    public final long pluginCapabilities;    /* DesktopSpiVersion.PLUGIN_CAP_* */

    public DesktopPluginDescriptor(
            String pluginId, String displayName, String pluginVersionName,
            long pluginVersionCode, int spiVersion,
            int minHostSpiVersion, int maxHostSpiVersion, long pluginCapabilities) {
        this.pluginId = pluginId != null ? pluginId : "";
        this.displayName = displayName != null ? displayName : "";
        this.pluginVersionName = pluginVersionName != null ? pluginVersionName : "";
        this.pluginVersionCode = pluginVersionCode;
        this.spiVersion = spiVersion;
        this.minHostSpiVersion = minHostSpiVersion;
        this.maxHostSpiVersion = maxHostSpiVersion;
        this.pluginCapabilities = pluginCapabilities;
    }
}
