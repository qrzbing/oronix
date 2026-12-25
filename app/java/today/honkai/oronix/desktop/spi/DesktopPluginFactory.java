package today.honkai.oronix.desktop.spi;

/**
 * Sole entry point implemented by an Oronix Desktop plugin APK.
 *
 * <p>Implementations must provide a {@code public} no-arg constructor and declare their
 * fully-qualified class name via {@link DesktopSpiVersion#META_FACTORY_CLASS}. Static
 * initializers must not perform blocking I/O or spawn background threads.</p>
 */
public interface DesktopPluginFactory {
    /** Returns the immutable plugin descriptor and SPI handshake metadata immediately after load. */
    DesktopPluginDescriptor getDescriptor();

    /**
     * Creates an independent desktop window-manager session for the given display output.
     *
     * <p>A single factory may serve multiple concurrent display outputs (e.g. tablet primary
     * display and external/AR secondary display). Returning {@code null} signals that the
     * plugin does not support the given {@code hostInfo}, allowing the host to fall back to
     * rootless 1:1 mode.</p>
     */
    DesktopSession createSession(DesktopHost host, DesktopHostInfo hostInfo);
}
