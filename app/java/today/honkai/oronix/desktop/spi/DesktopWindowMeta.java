package today.honkai.oronix.desktop.spi;

/**
 * Immutable cold-path window metadata snapshot delivered on window open and metadata updates.
 * Not allocated on the 120Hz {@link DesktopSession#onFrame(long, DesktopFrameOut)} hot path.
 */
public final class DesktopWindowMeta {
    public static final int MODAL_UNKNOWN = 0; /* Matches WaylandServer.MODAL_LEGACY_UNKNOWN */
    public static final int MODAL_FALSE   = 1; /* Matches WaylandServer.MODAL_EXPLICIT_FALSE */
    public static final int MODAL_TRUE    = 2; /* Matches WaylandServer.MODAL_EXPLICIT_TRUE */

    public final int winId;
    public final int parentWinId;
    public final int modalMode;
    public final int clientPid;
    public final boolean isX11;
    public final int clientW;           /* Current Wayland logical width (px) */
    public final int clientH;           /* Current Wayland logical height (px) */
    public final String title;
    public final String appId;
    public final String appKey;
    public final String instanceId;
    public final boolean hasIcon;
    public final int iconGen;           /* Monotonic icon update generation (0 = no custom icon) */
    public final int decoMode;          /* DesktopSession.DECO_MODE_* (0=UNSET, 1=CSD, 2=SSD) */
    public final int minWLog;           /* xdg_toplevel logical min width (0 = unbounded) */
    public final int minHLog;           /* xdg_toplevel logical min height (0 = unbounded) */
    public final int maxWLog;           /* xdg_toplevel logical max width (0 = unbounded) */
    public final int maxHLog;           /* xdg_toplevel logical max height (0 = unbounded) */

    public DesktopWindowMeta(
            int winId, int parentWinId, int modalMode, int clientPid, boolean isX11,
            int clientW, int clientH, String title, String appId, String appKey,
            String instanceId, boolean hasIcon) {
        this(winId, parentWinId, modalMode, clientPid, isX11,
            clientW, clientH, title, appId, appKey, instanceId, hasIcon,
            0, DesktopSession.DECO_MODE_UNSET, 0, 0, 0, 0);
    }

    public DesktopWindowMeta(
            int winId, int parentWinId, int modalMode, int clientPid, boolean isX11,
            int clientW, int clientH, String title, String appId, String appKey,
            String instanceId, boolean hasIcon,
            int iconGen, int decoMode, int minWLog, int minHLog, int maxWLog, int maxHLog) {
        this.winId = winId;
        this.parentWinId = parentWinId;
        this.modalMode = modalMode;
        this.clientPid = clientPid;
        this.isX11 = isX11;
        this.clientW = Math.max(0, clientW);
        this.clientH = Math.max(0, clientH);
        this.title = title != null ? title : "";
        this.appId = appId != null ? appId : "";
        this.appKey = appKey != null ? appKey : "";
        this.instanceId = instanceId != null ? instanceId : "";
        this.hasIcon = hasIcon;
        this.iconGen = Math.max(0, iconGen);
        this.decoMode = decoMode;
        this.minWLog = Math.max(0, minWLog);
        this.minHLog = Math.max(0, minHLog);
        this.maxWLog = Math.max(0, maxWLog);
        this.maxHLog = Math.max(0, maxHLog);
    }
}
