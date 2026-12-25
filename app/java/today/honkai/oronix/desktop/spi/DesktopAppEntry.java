package today.honkai.oronix.desktop.spi;

/**
 * Immutable launchable application catalog entry exposed via {@link DesktopHost#listLaunchableApps()}.
 */
public final class DesktopAppEntry {
    public final String instanceId;
    public final String instanceName;
    public final String appKey;
    public final String name;
    public final String execBase;
    public final String wmClass;
    public final boolean terminal;

    public DesktopAppEntry(
            String instanceId, String instanceName, String appKey,
            String name, String execBase, String wmClass, boolean terminal) {
        this.instanceId = instanceId != null ? instanceId : "";
        this.instanceName = instanceName != null ? instanceName : "";
        this.appKey = appKey != null ? appKey : "";
        this.name = name != null ? name : "";
        this.execBase = execBase != null ? execBase : "";
        this.wmClass = wmClass != null ? wmClass : "";
        this.terminal = terminal;
    }
}
